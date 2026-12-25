// M0 基准：同一个程序分别在手机（宿主）和虚拟机里跑，比较各类操作的开销。
// 每项输出一行：PERF <名字> <数值> <单位>。单位是 ns（每次操作耗时，越小越好）、MB/s（越大越好），
// 以及 count（个数，越小越好）、ratio（无量纲，越小越好）。
// 百分位用后缀键：<名字>_p50 / _p95 / _p99 / _max（ns，只对「一批 N 次的平均」取，不对单次取，
// 因为虚拟机里 clock_gettime 是真系统调用，单次计时会被计时开销污染；fork/exec、sleep 这类本身 >= 100us 的项才单次计时）。
//
// v120 新增：getpid（直接 syscall）、page_fault_sparse（稀疏首触）、futex_pingpong（两线程 futex 往返）、
// sleep_jitter_*（60Hz 定时器迟到量，调度 / 定时器抖动的代理，不是真渲染帧时间；真帧时间要 dumpsys gfxinfo）、frame_miss、frame_sigma。
//
// v146 新增：thread_create_join（建一个线程并等它结束），和只在虚拟机里用的三种单独用法（脚本 assets/m0perf.sh 按顺序叫）：
//   vmperf --quiet <秒> [内核参数文件]   什么都不做地等，前后打 PERF-QUIET begin / end（App 按这两行量虚拟机空着时用多少手机 CPU），
//                                再打 PERF-IDLE：这期间空闲核为什么醒（内核补丁 0131）、客户机自己忙了多少。
//                                给了参数文件、那个开关又开着时，关、开、开、关各等一半的时间，行尾多一个 off / on，PERF-IDLE 只算开着的（就是平时的样子）
//   vmperf --ab <内核参数文件> [项…]   那个开关开着（不是 0）时，关、开、开、关各测一小遍，打 PERF-AB <开关> <项> <关> <开>；关着就什么都不做
//   vmperf --counters            打 PERF-CNT：几项同址加速从开机到现在的计数
//
// v152 新增：vmperf --disk <原来的盘> <合并读写的盘> <加密盘> 、vmperf --drop <文件…> 和 vmperf --cached <文件…>，见 vmperf_disk.h
//
//   vmperf <可写目录>
//
// 用 NDK 静态编译（bionic），同一个文件在手机和虚拟机里都能直接跑。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <math.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

static void report(const char *name, double v, const char *unit) {
  // ratio 是 0.0x 量级的无量纲数，多留几位小数
  printf(!strcmp(unit, "ratio") ? "PERF %s %.5f %s\n" : "PERF %s %.1f %s\n", name, v, unit);
  fflush(stdout);
}

static int g_short = 1;     // --ab 时每项只测几分之一的时间
static uint64_t last_ops;  // 上一项测了多少次操作（PERF-CH 行里用）

// ---- 百分位：每批的平均 ns 进样本池（超过容量用蓄水池抽样，不偏向开头）----
#define SAMP_CAP 4096
static double g_samp[SAMP_CAP];
static size_t g_nsamp;           // 池里有几个
static uint64_t g_seen, g_rng = 88172645463325252ull;  // 一共见过几个样本、抽样用的随机数

static void samp_reset(void) {
  g_nsamp = 0;
  g_seen = 0;
}

static void samp_add(double v) {
  g_seen++;
  if (g_nsamp < SAMP_CAP) {
    g_samp[g_nsamp++] = v;
    return;
  }
  g_rng ^= g_rng << 13;
  g_rng ^= g_rng >> 7;
  g_rng ^= g_rng << 17;
  uint64_t j = g_rng % g_seen;
  if (j < SAMP_CAP) g_samp[j] = v;
}

static int cmp_dbl(const void *a, const void *b) {
  double x = *(const double *)a, y = *(const double *)b;
  return x < y ? -1 : x > y;
}

// 最近一项的样本 -> NAME_p50 / _p95 / _p99 / _max + tail（ns）；样本少于 3 个不报（百分位没意义）。
// 样本少于 100 个时 p95 / p99 的下标会挤到同一两个样本上（三个键同值，不是真百分位），只报 p50 和 max。
// tail 用于安全模式第 1 遍策略：键名 NAME_p99_p1，和均值的 NAME_p1 一样让 PerfCompare.secBest 自动认
static void report_pct_t(const char *name, double *s, size_t n, const char *tail) {
  if (n < 3) return;
  qsort(s, n, sizeof(double), cmp_dbl);
  static const struct { const char *suf; double p; } P[] = {{"_p50", 50}, {"_p95", 95}, {"_p99", 99}};
  char key[96];
  for (size_t i = 0; i < sizeof P / sizeof P[0]; i++) {
    if (n < 100 && P[i].p > 50) continue;
    size_t idx = (size_t)(P[i].p / 100.0 * (double)(n - 1) + 0.5);
    snprintf(key, sizeof key, "%s%s%s", name, P[i].suf, tail);
    report(key, s[idx], "ns");
  }
  snprintf(key, sizeof key, "%s_max%s", name, tail);
  report(key, s[n - 1], "ns");
}

static void report_pct(const char *name, double *s, size_t n) { report_pct_t(name, s, n, ""); }

static void report_pct_last(const char *name) { report_pct(name, g_samp, g_nsamp); }

// 反复执行 fn，直到总时长超过 budget_ms，返回每次的平均 ns；每批的平均进样本池（report_pct_last 用）。
// batch > 1 时第一批之后按目标批时长（约 1ms）自适应批大小：手机上一次 syscall 约 100ns、虚拟机里约几十 us，
// 固定批 1000 会让两边的「批窗口」差两个数量级（虚拟机 500ms 只有十来个样本），百分位就不是同一种统计量了
static double per_op(void (*fn)(void), int batch, int budget_ms) {
  uint64_t t0 = now_ns(), n = 0, end = t0 + (uint64_t)budget_ms * 1000000ull;
  uint64_t t, tb = t0;
  int adapt = batch > 1;
  samp_reset();
  do {
    for (int i = 0; i < batch; i++) fn();
    n += (uint64_t)batch;
    t = now_ns();
    double per = (double)(t - tb) / (double)batch;
    samp_add(per);
    tb = t;
    if (adapt) {
      adapt = 0;
      double nb = per > 0 ? 1e6 / per : 100000.0;
      batch = nb < 1 ? 1 : nb > 100000 ? 100000 : (int)nb;
    }
  } while (t < end);
  last_ops = n;
  return (double)(t - t0) / (double)n;
}

static void op_syscall(void) { syscall(SYS_getppid); }
// bionic 的 getpid() 可能被缓存，要直接 syscall 才是真的进内核
static void op_getpid(void) { syscall(SYS_getpid); }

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

static void *thread_noop(void *arg) { return arg; }
static void op_thread(void) {
  pthread_t t;
  if (!pthread_create(&t, NULL, thread_noop, NULL)) pthread_join(t, NULL);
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
  last_ops = 3 * (sz / 4096);
  return best;
}

// 两个进程用管道来回传 1 字节：一次往返包含两次唤醒和进程切换（binder 调用的基本代价）
static double bench_pingpong(void) {
  int a[2], b[2];
  samp_reset();  // 早退（pipe 失败）时别让调用方的 report_pct_last 用到上一项的样本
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
  uint64_t t0 = now_ns(), n = 0, end = t0 + 1000000000ull / g_short, t, tb = t0;
  samp_reset();
  do {
    for (int i = 0; i < 100; i++) {
      write(a[1], &c, 1);
      read(b[0], &c, 1);
    }
    n += 100;
    t = now_ns();
    samp_add((double)(t - tb) / 100.0);
    tb = t;
  } while (t < end);
  c = 'q';
  write(a[1], &c, 1);
  waitpid(p, NULL, 0);
  close(a[0]); close(a[1]); close(b[0]); close(b[1]);
  last_ops = n;
  return (double)(t - t0) / (double)n;
}

// 稀疏首触：映射一大块匿名内存，每 2MB（大页边界）只摸一页。每次首触除了缺页本身还要新建一页页表，
// 和稠密的 page_fault（连续摸满 64MB）是两个口径。3 轮取最小，和 bench_fault 同口径。
static double bench_fault_sparse(void) {
  size_t sz = 1u << 30;  // 虚拟地址空间 1GB，只摸 512 页；映射失败就减半
  char *p = MAP_FAILED;
  while (sz >= (64u << 20)) {
    p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p != MAP_FAILED) break;
    sz >>= 1;
  }
  if (p == MAP_FAILED) return -1;
  munmap(p, sz);
  const size_t step = 2u << 20;
  double best = 1e18;
  for (int r = 0; r < 3; r++) {
    p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) return -1;
#ifdef MADV_NOHUGEPAGE
    madvise(p, sz, MADV_NOHUGEPAGE);  // 手机和虚拟机内核的 THP 配置不同，大页清零（~百 us）会盖过 4KB 缺页，倍数没法解释
#endif
    uint64_t t0 = now_ns();
    for (size_t i = 0; i < sz; i += step) p[i] = 1;
    uint64_t t = now_ns() - t0;
    munmap(p, sz);
    double v = (double)t / (double)(sz / step);
    if (v < best) best = v;
  }
  last_ops = 3 * (sz / step);
  return best;
}

// ---- futex 往返：两个线程 A/B 各一个 futex 字，A 叫醒 B、等 B 叫回来，一来一回算一次 ----
// 线程创建、futex 失败都不致命：打 PERF-ERR 跳过，后面的项照常。A 等 B 最多等 FUTEX_TMO_MS，B 等 A 也带超时、看停止标志，
// 所以哪怕虚拟机里 futex 唤醒丢了也不会把整个测速卡死。
#define FUTEX_TMO_MS 2000
static uint32_t f_a, f_b, f_stop;

static long futex_op(uint32_t *w, int op, uint32_t val, const struct timespec *ts) {
  return syscall(SYS_futex, w, op, val, ts, NULL, 0);
}

// *w 还是 0 就睡，最多 tmo_ms；睡满超时返回 1，其余（被叫醒 / 值已变 / 被信号打断）返回 0。
// 超时判定靠 futex 自己的返回值，不再每次往返额外调 clock_gettime（虚拟机里那是真系统调用，会把往返时间抬高 30% 以上）
static int futex_wait_zero(uint32_t *w, int tmo_ms) {
  struct timespec ts = {tmo_ms / 1000, (long)(tmo_ms % 1000) * 1000000L};
  if (__atomic_load_n(w, __ATOMIC_ACQUIRE) == 0)
    return futex_op(w, FUTEX_WAIT_PRIVATE, 0, &ts) < 0 && errno == ETIMEDOUT;
  return 0;
}

static void *futex_peer(void *arg) {
  (void)arg;
  for (;;) {
    while (__atomic_load_n(&f_b, __ATOMIC_ACQUIRE) == 0) {
      if (__atomic_load_n(&f_stop, __ATOMIC_ACQUIRE)) return NULL;
      futex_wait_zero(&f_b, 200);
    }
    __atomic_store_n(&f_b, 0, __ATOMIC_RELEASE);
    if (__atomic_load_n(&f_stop, __ATOMIC_ACQUIRE)) return NULL;
    __atomic_store_n(&f_a, 1, __ATOMIC_RELEASE);
    futex_op(&f_a, FUTEX_WAKE_PRIVATE, 1, NULL);
  }
}

// 返回每次往返的平均 ns；失败 -1（已打 PERF-ERR）。每 100 次往返一个样本进样本池
static double bench_futex_pingpong(void) {
  pthread_t th;
  f_a = f_b = f_stop = 0;
  int rc = pthread_create(&th, NULL, futex_peer, NULL);
  if (rc) {
    printf("PERF-ERR futex pthread_create: %s\n", strerror(rc));
    fflush(stdout);
    return -1;
  }
  uint64_t t0 = now_ns(), n = 0, end = t0 + 1000000000ull / g_short, t, tb = t0;
  int bad = 0;
  samp_reset();
  do {
    for (int i = 0; i < 100 && !bad; i++) {
      __atomic_store_n(&f_b, 1, __ATOMIC_RELEASE);
      futex_op(&f_b, FUTEX_WAKE_PRIVATE, 1, NULL);
      int tmo = 0;  // 这一次往返里连续睡满 200ms 的次数；够 FUTEX_TMO_MS 就判对端没回应
      while (__atomic_load_n(&f_a, __ATOMIC_ACQUIRE) == 0) {
        if (futex_wait_zero(&f_a, 200) && ++tmo >= FUTEX_TMO_MS / 200) {
          bad = 1;
          break;
        }
      }
      __atomic_store_n(&f_a, 0, __ATOMIC_RELEASE);
    }
    if (bad) break;
    n += 100;
    t = now_ns();
    samp_add((double)(t - tb) / 100.0);
    tb = t;
  } while (t < end);
  __atomic_store_n(&f_stop, 1, __ATOMIC_RELEASE);
  __atomic_store_n(&f_b, 1, __ATOMIC_RELEASE);
  futex_op(&f_b, FUTEX_WAKE_PRIVATE, 1, NULL);
  if (bad) {
    printf("PERF-ERR futex 对端 %d ms 没回应，跳过\n", FUTEX_TMO_MS);
    fflush(stdout);
    pthread_detach(th);  // 不 join：对端要是真卡死，别把自己也拖住
    return -1;
  }
  pthread_join(th, NULL);
  last_ops = n;
  return (double)(t - t0) / (double)n;
}

// ---- 帧时间抖动的代理：60Hz 周期（16.667ms）的绝对时间睡眠，量醒来时迟到了多少 ----
// 这是调度 / 定时器抖动，不是真渲染帧时间（真帧时间要 dumpsys gfxinfo）。醒来后取时间要调一次 clock_gettime
// （虚拟机安全模式里是约 30us 的真系统调用），所以开头先测一次它的单次成本（批平均），从迟到量里减掉（最小到 0）。
#define JIT_FRAMES 300
#define JIT_PERIOD_NS 16666667ll
#define JIT_MISS_NS 4000000.0
static int bench_sleep_jitter(void) {
  static double late[JIT_FRAMES], ln_iv[JIT_FRAMES];
  int n = 0, miss = 0, niv = 0;
  uint64_t prev = 0;
  struct timespec nx;
  uint64_t c0 = now_ns();
  for (int i = 0; i < 200; i++) (void)now_ns();
  double clk_cost = (double)(now_ns() - c0) / 201.0;  // 单次 clock_gettime 的成本（ns）
  clock_gettime(CLOCK_MONOTONIC, &nx);
  for (int f = 0; f <= JIT_FRAMES; f++) {  // 第 0 帧是预热，丢掉
    nx.tv_nsec += JIT_PERIOD_NS;
    while (nx.tv_nsec >= 1000000000L) {
      nx.tv_nsec -= 1000000000L;
      nx.tv_sec++;
    }
    int r;
    while ((r = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &nx, NULL)) == EINTR) {
    }
    if (r) {
      printf("PERF-ERR sleep_jitter clock_nanosleep: %s\n", strerror(r));
      fflush(stdout);
      return -1;
    }
    uint64_t t = now_ns();
    uint64_t want = (uint64_t)nx.tv_sec * 1000000000ull + (uint64_t)nx.tv_nsec;
    double l = t > want ? (double)(t - want) : 0.0;
    l = l > clk_cost ? l - clk_cost : 0.0;
    if (f > 0) {
      late[n++] = l;
      if (l > JIT_MISS_NS) miss++;
      if (f > 1 && t > prev) ln_iv[niv++] = log((double)(t - prev));
    }
    prev = t;
    if (l > (double)JIT_PERIOD_NS) {  // 落后一整帧以上：以现在为准重新对齐，别让后面的睡眠立刻返回、把迟到量量成 0
      nx.tv_sec = (time_t)(t / 1000000000ull);
      nx.tv_nsec = (long)(t % 1000000000ull);
    }
  }
  report_pct("sleep_jitter", late, (size_t)n);
  report("frame_miss", (double)miss, "count");
  double mean = 0, var = 0;
  for (int i = 0; i < niv; i++) mean += ln_iv[i];
  if (niv > 1) {
    mean /= niv;
    for (int i = 0; i < niv; i++) var += (ln_iv[i] - mean) * (ln_iv[i] - mean);
    report("frame_sigma", sqrt(var / (niv - 1)), "ratio");
  }
  last_ops = (uint64_t)n;
  return 0;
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

// ---- 同址模式（cohost）里的自检：/proc/cohost（内核补丁 0044，root 才读得了）----
// 在同址虚拟机里：本进程出现在 task 行里 = 测速程序自己是同址的；每项前后读 syscalls/faults 计数，
// 差值写进 PERF-CH 行，看这一项有没有真的走同址入口。读不了（手机宿主、经典虚拟机）就都不打。
static int g_cohost = -1;  // 1 本进程同址，0 /proc/cohost 能读但没有本进程，-1 读不了

static int ch_read(uint64_t *sys, uint64_t *flt, int *self) {
  FILE *f = fopen("/proc/cohost", "re");
  if (!f) return -1;
  char l[512], key[32];
  snprintf(key, sizeof key, "task %d ", (int)getpid());
  *sys = *flt = 0;
  *self = 0;
  while (fgets(l, sizeof l, f)) {
    unsigned long long a = 0, b = 0;
    if (!strncmp(l, "syscalls", 8)) {
      if (sscanf(l, "syscalls %llu faults %llu", &a, &b) >= 1) { *sys = a; *flt = b; }
    } else if (!strncmp(l, key, strlen(key))) {
      *self = 1;
    }
  }
  fclose(f);
  return 0;
}

static uint64_t ch_s0, ch_f0;
static void ch_begin(void) {
  int self;
  if (g_cohost >= 0) ch_read(&ch_s0, &ch_f0, &self);
}
static void ch_end(const char *name) {
  uint64_t s, f;
  int self;
  if (g_cohost < 0 || ch_read(&s, &f, &self)) return;
  printf("PERF-CH %s %llu %llu %llu\n", name, (unsigned long long)(s - ch_s0), (unsigned long long)(f - ch_f0),
         (unsigned long long)last_ops);
  fflush(stdout);
}

// ---- v121：同址 fork 的拆分（内核补丁 0075，/proc/umlstat 里 "cohost spawn_*" 等行，普通用户也读得了）----
// 每个 spawn 的时间（合计 ns 和最大值）分成：wait 总等待、lock 抢锁、wake 叫醒 spawner、clone 宿主 clone 内核进程、ack 叫醒回来、
// child clone 开始到新进程第一条指令、binit borrower 初始化、setup 入口准备、sync 首次整份同步。
// fork_exit_wait / fork_exec_wait 前后各读一次，差值写成 PERF-SPAWN 和 PERF-KPROC 行（内核没有这些行、或这一项没有 spawn 就不打）。
#define SP_NK 9
static const char *const SP_KEYS[SP_NK] = {"wait", "lock", "wake", "clone", "ack", "child", "binit", "setup", "sync"};
struct spawn_snap {
  int ok;
  unsigned long long n, child_n, binit_n, sync_n;
  unsigned long long sum[SP_NK], max[SP_NK];
  long long vmas, pte_kb, held;
  unsigned long long mm_total, mm_old, mm_batched, mm_saved;
};
static struct spawn_snap g_sp0;

// 把一行按空白切成词；返回词数（最多 max 个）
static int split_words(char *l, char **w, int max) {
  int n = 0;
  char *sv = NULL;
  for (char *p = strtok_r(l, " \t\r\n", &sv); p && n < max; p = strtok_r(NULL, " \t\r\n", &sv)) w[n++] = p;
  return n;
}

static int word_u64(char **w, int n, const char *key, int off, unsigned long long *out) {
  for (int i = 0; i + off < n; i++)
    if (!strcmp(w[i], key)) {
      *out = strtoull(w[i + off], NULL, 0);
      return 1;
    }
  return 0;
}

static int spawn_read(struct spawn_snap *s) {
  memset(s, 0, sizeof *s);
  FILE *f = fopen("/proc/umlstat", "re");
  if (!f) return -1;
  char line[640], *w[48];
  while (fgets(line, sizeof line, f)) {
    int n = split_words(line, w, 48);
    if (n < 3 || strcmp(w[0], "cohost")) continue;
    unsigned long long v;
    if (!strcmp(w[1], "spawn_n")) {
      word_u64(w, n, "spawn_n", 1, &s->n);
      word_u64(w, n, "child_n", 1, &s->child_n);
      word_u64(w, n, "binit_n", 1, &s->binit_n);
      word_u64(w, n, "sync_n", 1, &s->sync_n);
    } else if (!strcmp(w[1], "spawn_ns")) {
      for (int k = 0; k < SP_NK; k++)
        for (int i = 2; i + 2 < n; i++)
          if (!strcmp(w[i], SP_KEYS[k])) {
            s->sum[k] = strtoull(w[i + 1], NULL, 0);
            s->max[k] = strtoull(w[i + 2], NULL, 0);
            s->ok = 1;
          }
    } else if (!strcmp(w[1], "kproc")) {
      if (word_u64(w, n, "vmas", 1, &v)) s->vmas = (long long)v;
      if (word_u64(w, n, "pte_kb", 1, &v)) s->pte_kb = (long long)v;
      if (word_u64(w, n, "held_pages", 1, &v)) s->held = (long long)v;
    } else if (!strcmp(w[1], "tlb_mmaps")) {
      word_u64(w, n, "total", 1, &s->mm_total);
      word_u64(w, n, "old", 1, &s->mm_old);
      word_u64(w, n, "batched", 1, &s->mm_batched);
      word_u64(w, n, "saved", 1, &s->mm_saved);
    }
  }
  fclose(f);
  return s->ok ? 0 : -1;
}

static void spawn_begin(void) {
  ustat_cmd("spawnmax");  // 最大值重新算（老内核没有这条命令：写失败，最大值就是开机以来的）
  spawn_read(&g_sp0);
}

static void spawn_end(const char *name) {
  struct spawn_snap s;
  if (!g_sp0.ok || spawn_read(&s) || s.n <= g_sp0.n) return;
  printf("PERF-SPAWN %s %llu %llu %llu %llu", name, s.n - g_sp0.n, s.child_n - g_sp0.child_n, s.binit_n - g_sp0.binit_n,
         s.sync_n - g_sp0.sync_n);
  for (int k = 0; k < SP_NK; k++) printf(" %llu %llu", s.sum[k] - g_sp0.sum[k], s.max[k]);
  printf("\nPERF-KPROC %s %lld %lld %lld %llu %llu %llu %llu\n", name, s.vmas, s.pte_kb, s.held, s.mm_total - g_sp0.mm_total,
         s.mm_old - g_sp0.mm_old, s.mm_batched - g_sp0.mm_batched, s.mm_saved - g_sp0.mm_saved);
  fflush(stdout);
}

// 调参开关当前值（补丁 0076 / 0077）：PERF-ENV spawn_tune <spawn_tune 行后面的词>，PERF-ENV tlb_batch 0|1
static void tune_report(void) {
  FILE *f = fopen("/proc/umlstat", "re");
  if (f) {
    char line[640];
    while (fgets(line, sizeof line, f))
      if (!strncmp(line, "cohost spawn_tune ", 18)) {
        line[strcspn(line, "\r\n")] = 0;
        printf("PERF-ENV spawn_tune %s\n", line + 18);
      }
    fclose(f);
  }
  f = fopen("/sys/module/kernel/parameters/um_tlb_batch", "re");
  if (f) {
    char v[16] = "";
    if (fgets(v, sizeof v, f)) {
      v[strcspn(v, "\r\n")] = 0;
      printf("PERF-ENV tlb_batch %s\n", v);
    }
    fclose(f);
  }
  fflush(stdout);
}

static void env_report(void) {
  struct utsname u;
  if (!uname(&u)) printf("PERF-ENV kernel %s %s\n", u.release, u.version);
  printf("PERF-ENV ncpu %ld\n", sysconf(_SC_NPROCESSORS_ONLN));
  FILE *th = fopen("/sys/kernel/mm/transparent_hugepage/enabled", "re");  // 透明大页配置，缺页项倍数解释时要看
  if (th) {
    char tl[96] = "";
    if (fgets(tl, sizeof tl, th)) {
      tl[strcspn(tl, "\r\n")] = 0;
      printf("PERF-ENV thp %s\n", tl);
    }
    fclose(th);
  }
  uint64_t s, f;
  int self = 0;
  if (ch_read(&s, &f, &self) == 0) g_cohost = self;
  printf("PERF-ENV cohost %s\n", g_cohost < 0 ? "na" : g_cohost ? "1" : "0");
  fflush(stdout);
  tune_report();
}

static void with_policies(const char *name, double (*run)(void)) {
  char tag[64], cmd[32];
  // 同址模式下自旋策略不起作用，只跑第 0 遍（省一半时间，也不会有两个数）
  for (int pol = 0; pol <= (g_cohost == 1 ? 0 : 1); pol++) {
    snprintf(cmd, sizeof cmd, "policy %d", pol);
    ustat_cmd(cmd);
    ustat_cmd("reset");
    if (pol == 0) ch_begin();
    samp_reset();
    double v = run();
    if (pol == 0) ch_end(name);
    // clock_gettime 一批才 20us，样本太多又没意义，不取。两遍策略都报，pol 1 的键带 _p1 后缀（secBest 取快的那遍，和均值同口径）
    if (strcmp(name, "clock_gettime")) report_pct_t(name, g_samp, g_nsamp, pol ? "_p1" : "");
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

// ---- v146：空着的时候、加速开关的对照、计数 ----

// /proc/cohost 里 profile_total 那几行的「idle timer A kept B ipi C io D none E」（内核补丁 0131）；没有返回 -1
static int idle_read(unsigned long long v[5]) {
  FILE *f = fopen("/proc/cohost", "re");
  if (!f) return -1;
  char l[1024];
  int ok = -1;
  while (ok && fgets(l, sizeof l, f)) {
    char *p = strncmp(l, "profile_total", 13) ? NULL : strstr(l, "idle timer ");
    if (p && sscanf(p, "idle timer %llu kept %llu ipi %llu io %llu none %llu", v, v + 1, v + 2, v + 3, v + 4) == 5) ok = 0;
  }
  fclose(f);
  return ok;
}

// /proc/stat 第一行里不是空闲的那几项（用户、nice、系统、中断、软中断），毫秒
static unsigned long long busy_ms(void) {
  unsigned long long u = 0, n = 0, s = 0, id = 0, io = 0, q = 0, sq = 0;
  FILE *f = fopen("/proc/stat", "re");
  if (!f) return 0;
  if (fscanf(f, "cpu %llu %llu %llu %llu %llu %llu %llu", &u, &n, &s, &id, &io, &q, &sq) < 3) u = n = s = q = sq = 0;
  fclose(f);
  return (u + n + s + q + sq) * 1000 / (unsigned long long)sysconf(_SC_CLK_TCK);
}

static void wait_ms(uint64_t ms) {
  uint64_t end = now_ns() + ms * 1000000ull;
  for (uint64_t t = now_ns(); t < end; t = now_ns()) {
    struct timespec ts = {(time_t)((end - t) / 1000000000ull), (long)((end - t) % 1000000000ull)};
    nanosleep(&ts, NULL);
  }
}

static struct {
  double ms;
  unsigned long long guest_ms, why[5];
  int have;
} idle_sum = {.have = 1};

// 等一段，前后各打一行（tag 是空串，或者 " off" / " on"）；count：算进 PERF-IDLE
static void quiet_window(uint64_t ms, const char *tag, int count) {
  unsigned long long a[5] = {0}, b[5] = {0}, m0;
  int have = !idle_read(a);
  m0 = busy_ms();
  uint64_t t0 = now_ns();
  printf("PERF-QUIET begin%s\n", tag);
  fflush(stdout);
  wait_ms(ms);
  printf("PERF-QUIET end%s\n", tag);
  fflush(stdout);
  if (!count) return;
  idle_sum.ms += (double)(now_ns() - t0) / 1e6;
  idle_sum.guest_ms += busy_ms() - m0;
  if (!have || idle_read(b)) idle_sum.have = 0;
  for (int i = 0; i < 5; i++) idle_sum.why[i] += b[i] - a[i];
}

static int knob_read(const char *path) {
  int v = 0;
  FILE *f = fopen(path, "re");
  if (!f) return -1;
  if (fscanf(f, "%d", &v) != 1) v = -1;
  fclose(f);
  return v;
}

static int knob_write(const char *path, int v) {
  char b[16];
  int n = snprintf(b, sizeof b, "%d", v), fd = open(path, O_WRONLY | O_TRUNC | O_CLOEXEC);
  if (fd < 0) return -1;
  ssize_t w = write(fd, b, (size_t)n);
  close(fd);
  return w == n && knob_read(path) == v ? 0 : -1;
}

static const char *ab_path;
static int ab_on;
static void ab_restore(int sig) {  // 被叫停（timeout、关终端）也要改回去
  knob_write(ab_path, ab_on);
  _exit(128 + sig);
}

// 记住开关现在的值，被叫停时改回去；关着、读不到返回 -1
static int ab_begin(const char *path) {
  ab_on = knob_read(path);
  if (ab_on <= 0) return -1;
  ab_path = path;
  signal(SIGTERM, ab_restore);
  signal(SIGHUP, ab_restore);
  signal(SIGINT, ab_restore);
  return 0;
}

static int quiet(int sec, const char *knob) {
  static const int order[4] = {0, 1, 1, 0};
  int bad = 0;
  if (sec < 1 || sec > 120) return 1;
  if (!knob || ab_begin(knob)) {
    quiet_window((uint64_t)sec * 1000, "", 1);
  } else {
    for (int k = 0; k < 4 && !bad; k++) {
      // 前后各歇一下：App 听到一行才去读，读一遍全部进程要几十毫秒，那时开关不能已经变了
      wait_ms(200);
      if (knob_write(knob, order[k] ? ab_on : 0)) bad = 1;
      wait_ms(200);
      if (!bad) quiet_window((uint64_t)sec * 500, order[k] ? " on" : " off", order[k]);
    }
    if (knob_write(knob, ab_on)) bad = 1;
    if (bad) printf("PERF-ERR quiet %s 改不动\n", knob);
  }
  if (idle_sum.ms <= 0) return 1;
  printf("PERF-IDLE ms %.0f guest_ms %llu", idle_sum.ms, idle_sum.guest_ms);
  const unsigned long long *w = idle_sum.why;
  if (idle_sum.have) printf(" timer %llu kept %llu ipi %llu io %llu none %llu", w[0], w[1], w[2], w[3], w[4]);
  printf("\n");
  return bad;
}

static double ab_fork(void) { return per_op(op_fork, 1, 500); }
static double ab_thread(void) { return per_op(op_thread, 1, 250); }
static double ab_syscall(void) { return per_op(op_syscall, 1000, 150); }
static double ab_mmap(void) { return per_op(op_mmap, 100, 150); }

// 同一次开机里比：每次开机的数字本来就差 15-25%，分两次开机测看不出一成的差别
static int ab(const char *path, char **only) {
  static const struct { const char *name; double (*run)(void); } T[] = {
    {"fork_exit_wait", ab_fork}, {"thread_create_join", ab_thread}, {"pipe_pingpong", bench_pingpong},
    {"futex_pingpong", bench_futex_pingpong}, {"syscall", ab_syscall}, {"mmap_munmap", ab_mmap},
    {"page_fault", bench_fault}};
  enum { N = sizeof T / sizeof T[0] };
  static const int order[4] = {0, 1, 1, 0};
  double sum[N][2] = {{0}};
  const char *name = strrchr(path, '/') ? strrchr(path, '/') + 1 : path;
  int bad = 0;
  if (ab_begin(path)) return 0;
  g_short = 4;
  for (int k = 0; k < 4 && !bad; k++) {
    if (knob_write(path, order[k] ? ab_on : 0)) bad = 1;
    for (int i = 0; i < N && !bad; i++) {
      int want = !only[0];
      for (char **o = only; *o; o++) want |= !strcmp(*o, T[i].name);
      if (!want) continue;
      double v = T[i].run();
      sum[i][order[k]] += v > 0 ? v / 2 : -1e18;
    }
  }
  if (knob_write(path, ab_on)) bad = 1;
  if (bad) printf("PERF-ERR ab %s 改不动\n", name);
  for (int i = 0; i < N && !bad; i++)
    if (sum[i][0] > 0 && sum[i][1] > 0) printf("PERF-AB %s %s %.1f %.1f\n", name, T[i].name, sum[i][0], sum[i][1]);
  return bad;
}

static int counters(void) {
  static const char *const K[] = {"svc ", "lazy ", "tmpl ", "park ", "soft_ipi ", "anon_block ", "host_huge ", "fault_", "fork_"};
  FILE *f = fopen("/proc/cohost", "re");
  if (!f) return 0;
  char l[1024];
  while (fgets(l, sizeof l, f))
    for (size_t i = 0; i < sizeof K / sizeof K[0]; i++)
      if (!strncmp(l, K[i], strlen(K[i]))) {
        l[strcspn(l, "\r\n")] = 0;
        printf("PERF-CNT %.400s\n", l);
      }
  fclose(f);
  return 0;
}

#include "vmperf_disk.h"

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "--noop")) return 0;
  if (argc == 5 && !strcmp(argv[1], "--disk")) return disk_main(argv + 2);
  if (argc > 2 && !strcmp(argv[1], "--drop")) return drop_main(argv + 2);
  if (argc > 2 && !strcmp(argv[1], "--cached")) return cached_main(argv + 2);
  if (argc > 2 && !strcmp(argv[1], "--quiet")) return quiet(atoi(argv[2]), argc > 3 ? argv[3] : NULL);
  if (argc > 2 && !strcmp(argv[1], "--ab")) return ab(argv[2], argv + 3);
  if (argc > 1 && !strcmp(argv[1], "--counters")) return counters();
  const char *dir = argc > 1 ? argv[1] : ".";
  self_path = argv[0];
  env_report();
  report("cpu_loop", bench_cpu(), "ns");
  report("memcpy", bench_memcpy(), "MB/s");
  int ustat = access("/proc/umlstat", W_OK) == 0 && ustat_cmd("reset") == 0;
  if (ustat) {
    with_policies("syscall", run_syscall);
    with_policies("clock_gettime", run_clock);
  } else {
    ch_begin();
    report("syscall", run_syscall(), "ns");
    ch_end("syscall");
    report_pct_last("syscall");
    ch_begin();
    report("clock_gettime", run_clock(), "ns");
    ch_end("clock_gettime");
  }
  ch_begin();
  report("page_fault", bench_fault(), "ns");
  ch_end("page_fault");
  if (ustat) {
    with_policies("mmap_munmap", run_mmap);
    with_policies("pipe_pingpong", run_pingpong);
  } else {
    ch_begin();
    report("mmap_munmap", run_mmap(), "ns");
    ch_end("mmap_munmap");
    report_pct_last("mmap_munmap");
    ch_begin();
    report("pipe_pingpong", bench_pingpong(), "ns");
    ch_end("pipe_pingpong");
    report_pct_last("pipe_pingpong");
  }
  // fork / exec 每次本身 >= 100us，batch=1 单次计时，计时开销可忽略
  ch_begin();
  spawn_begin();
  report("fork_exit_wait", per_op(op_fork, 1, 1500), "ns");
  spawn_end("fork_exit_wait");
  ch_end("fork_exit_wait");
  report_pct_last("fork_exit_wait");
  ch_begin();
  spawn_begin();
  report("fork_exec_wait", per_op(op_exec, 1, 1500), "ns");
  spawn_end("fork_exec_wait");
  ch_end("fork_exec_wait");
  report_pct_last("fork_exec_wait");
  ch_begin();
  report("thread_create_join", per_op(op_thread, 1, 500), "ns");
  ch_end("thread_create_join");
  report_pct_last("thread_create_join");
  // ---- v120 新增项：getpid、稀疏首触、futex 往返、睡眠抖动（任何一项失败都只打 PERF-ERR，不影响后面）----
  ch_begin();
  report("getpid", per_op(op_getpid, 1000, 500), "ns");
  ch_end("getpid");
  report_pct_last("getpid");
  ch_begin();
  double sp = bench_fault_sparse();
  if (sp > 0) report("page_fault_sparse", sp, "ns");
  else printf("PERF-ERR page_fault_sparse mmap\n");
  ch_end("page_fault_sparse");
  ch_begin();
  double fx = bench_futex_pingpong();
  if (fx > 0) {
    report("futex_pingpong", fx, "ns");
    report_pct_last("futex_pingpong");
  }
  ch_end("futex_pingpong");
  ch_begin();
  bench_sleep_jitter();
  ch_end("sleep_jitter");
  bench_file(dir);
  printf("PERF-DONE\n");
  return 0;
}
