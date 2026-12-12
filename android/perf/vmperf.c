// M0 基准：同一个程序分别在手机（宿主）和虚拟机里跑，比较各类操作的开销。
// 每项输出一行：PERF <名字> <数值> <单位>。单位是 ns（每次操作耗时，越小越好）或 MB/s（越大越好）。
//
//   vmperf <可写目录>
//
// 用 NDK 静态编译（bionic），同一个文件在手机和虚拟机里都能直接跑。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

static void report(const char *name, double v, const char *unit) {
  printf("PERF %s %.1f %s\n", name, v, unit);
  fflush(stdout);
}

// 反复执行 fn，直到总时长超过 budget_ms，返回每次的平均 ns
static double per_op(void (*fn)(void), int batch, int budget_ms) {
  uint64_t t0 = now_ns(), n = 0, end = t0 + (uint64_t)budget_ms * 1000000ull;
  uint64_t t;
  do {
    for (int i = 0; i < batch; i++) fn();
    n += (uint64_t)batch;
    t = now_ns();
  } while (t < end);
  return (double)(t - t0) / (double)n;
}

static void op_syscall(void) { syscall(SYS_getppid); }

static void op_clock(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
}

static void op_mmap(void) {
  void *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (p != MAP_FAILED) munmap(p, 4096);
}

static void op_fork(void) {
  pid_t p = fork();
  if (p == 0) _exit(0);
  if (p > 0) waitpid(p, NULL, 0);
}

static const char *self_path;
static void op_exec(void) {
  pid_t p = fork();
  if (p == 0) {
    execl(self_path, self_path, "--noop", (char *)NULL);
    _exit(127);
  }
  if (p > 0) waitpid(p, NULL, 0);
}

// 缺页：映射一块匿名内存，逐页写一次，返回每页 ns
static double bench_fault(void) {
  const size_t sz = 64u << 20;
  double best = 1e18;
  for (int r = 0; r < 3; r++) {
    char *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return -1;
    uint64_t t0 = now_ns();
    for (size_t i = 0; i < sz; i += 4096) p[i] = 1;
    uint64_t t = now_ns() - t0;
    munmap(p, sz);
    double v = (double)t / (double)(sz / 4096);
    if (v < best) best = v;
  }
  return best;
}

// 两个进程用管道来回传 1 字节：一次往返包含两次唤醒和进程切换（binder 调用的基本代价）
static double bench_pingpong(void) {
  int a[2], b[2];
  if (pipe(a) || pipe(b)) return -1;
  pid_t p = fork();
  if (p == 0) {
    char c;
    while (read(a[0], &c, 1) == 1) {
      if (c == 'q') _exit(0);
      write(b[1], &c, 1);
    }
    _exit(0);
  }
  char c = 'x';
  uint64_t t0 = now_ns(), n = 0, end = t0 + 1000000000ull, t;
  do {
    for (int i = 0; i < 100; i++) {
      write(a[1], &c, 1);
      read(b[0], &c, 1);
    }
    n += 100;
    t = now_ns();
  } while (t < end);
  c = 'q';
  write(a[1], &c, 1);
  waitpid(p, NULL, 0);
  close(a[0]); close(a[1]); close(b[0]); close(b[1]);
  return (double)(t - t0) / (double)n;
}

static void bench_file(const char *dir) {
  char path[512];
  snprintf(path, sizeof path, "%s/vmperf.tmp", dir);
  const size_t chunk = 64u << 10, total = 64u << 20;
  char *buf = malloc(chunk);
  if (!buf) return;
  memset(buf, 0x5a, chunk);
  int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0600);
  if (fd < 0) {
    printf("PERF-ERR file %s: %s\n", path, strerror(errno));
    free(buf);
    return;
  }
  uint64_t t0 = now_ns();
  for (size_t done = 0; done < total; done += chunk) write(fd, buf, chunk);
  fsync(fd);
  uint64_t t = now_ns() - t0;
  close(fd);
  report("file_write_fsync", (double)total / 1048576.0 / ((double)t / 1e9), "MB/s");
  // 读回（页缓存里有，测的是读路径本身）
  double best = 0;
  for (int r = 0; r < 3; r++) {
    fd = open(path, O_RDONLY);
    t0 = now_ns();
    while (read(fd, buf, chunk) > 0) {
    }
    t = now_ns() - t0;
    close(fd);
    double v = (double)total / 1048576.0 / ((double)t / 1e9);
    if (v > best) best = v;
  }
  report("file_read_cached", best, "MB/s");
  unlink(path);
  free(buf);
}

static double bench_memcpy(void) {
  const size_t sz = 64u << 20;
  char *a = malloc(sz), *b = malloc(sz);
  if (!a || !b) return -1;
  memset(a, 1, sz);
  memset(b, 2, sz);
  double best = 0;
  for (int r = 0; r < 5; r++) {
    uint64_t t0 = now_ns();
    memcpy(b, a, sz);
    __asm__ volatile("" : : "r"(b) : "memory");  // 不让编译器把没人读的拷贝优化掉
    uint64_t t = now_ns() - t0;
    double v = (double)sz / 1048576.0 / ((double)t / 1e9);
    if (v > best) best = v;
  }
  free(a);
  free(b);
  return best;
}

// 纯计算：xorshift，不碰内存也不进内核，虚拟机里应该和手机上一样快
static volatile uint64_t sink;
static double bench_cpu(void) {
  uint64_t x = 88172645463325252ull;
  const uint64_t n = 200000000ull;
  uint64_t t0 = now_ns();
  for (uint64_t i = 0; i < n; i++) {
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
  }
  uint64_t t = now_ns() - t0;
  sink = x;
  return (double)t / (double)n;
}

// 虚拟机里有 /proc/umlstat（内核补丁 0019）时：几项和系统调用交接有关的测试在两种自旋策略下各跑一遍，
// 每遍之后把交接计数打印成 STAT 行（自旋命中、睡下、叫醒、各段平均耗时），找出慢在哪
static int ustat_cmd(const char *c) {
  int fd = open("/proc/umlstat", O_WRONLY | O_CLOEXEC);
  if (fd < 0) return -1;
  ssize_t n = write(fd, c, strlen(c));
  close(fd);
  return n == (ssize_t)strlen(c) ? 0 : -1;
}

static void ustat_dump(const char *tag) {
  FILE *f = fopen("/proc/umlstat", "re");
  if (!f) return;
  char line[256];
  while (fgets(line, sizeof line, f)) printf("STAT %s %s", tag, line);
  fclose(f);
  fflush(stdout);
}

static void with_policies(const char *name, double (*run)(void)) {
  char tag[64], cmd[32];
  for (int pol = 0; pol <= 1; pol++) {
    snprintf(cmd, sizeof cmd, "policy %d", pol);
    ustat_cmd(cmd);
    ustat_cmd("reset");
    double v = run();
    snprintf(tag, sizeof tag, "%s_p%d", name, pol);
    ustat_dump(tag);
    report(pol ? tag : name, v, "ns");
  }
  ustat_cmd("policy 0");
}

static double run_syscall(void) { return per_op(op_syscall, 1000, 500); }
static double run_clock(void) { return per_op(op_clock, 1000, 300); }
static double run_mmap(void) { return per_op(op_mmap, 100, 500); }
static double bench_pingpong(void);
static double run_pingpong(void) { return bench_pingpong(); }

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "--noop")) return 0;
  const char *dir = argc > 1 ? argv[1] : ".";
  self_path = argv[0];
  report("cpu_loop", bench_cpu(), "ns");
  report("memcpy", bench_memcpy(), "MB/s");
  int ustat = access("/proc/umlstat", W_OK) == 0 && ustat_cmd("reset") == 0;
  if (ustat) {
    with_policies("syscall", run_syscall);
    with_policies("clock_gettime", run_clock);
  } else {
    report("syscall", run_syscall(), "ns");
    report("clock_gettime", run_clock(), "ns");
  }
  report("page_fault", bench_fault(), "ns");
  if (ustat) {
    with_policies("mmap_munmap", run_mmap);
    with_policies("pipe_pingpong", run_pingpong);
  } else {
    report("mmap_munmap", run_mmap(), "ns");
    report("pipe_pingpong", bench_pingpong(), "ns");
  }
  report("fork_exit_wait", per_op(op_fork, 10, 1500), "ns");
  report("fork_exec_wait", per_op(op_exec, 5, 1500), "ns");
  bench_file(dir);
  printf("PERF-DONE\n");
  return 0;
}
