// vmgap：同一个程序在手机上和虚拟机里各跑一遍，量「和真机差多少」。补 vmperf（M0）没量的：多核、内存延迟和多线程带宽、
// 一帧的线程接力掉不掉帧（空着 / 有后台时）、应用冷启动的代理、4K 读写、小文件、网络。
//
//   vmgap [--dir 目录] [--only 前缀,前缀] [--quick]     每项一行：GAP <键> <数值> <单位>，结束打 GAP-DONE
//   vmgap --serve                                       在 127.0.0.1 上等连接，打 GAP-PORT <端口>；标准输入关闭就退出（App 在手机上起它）
//   vmgap --ledger <秒> <进程名>…                       帧账：每秒一行，这几个进程的主线程和画图线程在干什么（要 root，只在虚拟机里用）
//   vmgap --net <地址> <端口>                           连上面那个：往返、下载、上传。手机连 127.0.0.1，虚拟机连 192.168.127.254
//
// ns、ms、pct 越小越好，MB/s、Mops 越大越好。工作量固定（不按时间标定），两边做的是同一件事。
// 单独一次的数没有意义：先在虚拟机关着时跑几遍手机，再开着虚拟机两边轮流跑，由 GapScore.java 判。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/futex.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <dirent.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define MB (1u << 20)
#define NS 1000000000ull

static const char *g_dir = ".", *g_only;
static int g_quick;

static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * NS + (uint64_t)t.tv_nsec;
}

static void out(const char *k, double v, const char *u) {
  printf("GAP %s %.3f %s\n", k, v, u);
  fflush(stdout);
}

// 漏帧这类：后面跟「几次 总共多少帧」，GapScore 把几轮的加在一起数，不拿一轮里的一两帧当差距
static void out_count(const char *k, int bad, int n) {
  printf("GAP %s %.3f pct %d %d\n", k, 100.0 * bad / n, bad, n);
  fflush(stdout);
}

static void err(const char *k, const char *what) {
  printf("GAP-ERR %s %s: %s\n", k, what, strerror(errno));
  fflush(stdout);
}

static int want(const char *k) {
  if (!g_only) return 1;
  for (const char *p = g_only; *p;) {
    size_t n = strcspn(p, ",");
    if (n && !strncmp(p, k, n)) return 1;
    p += n;
    if (*p) p++;
  }
  return 0;
}

static int cmp_d(const void *a, const void *b) {
  double x = *(const double *)a, y = *(const double *)b;
  return x < y ? -1 : x > y;
}

// 排好序以后取；n = 0 返回 -1
static double pct(double *s, int n, double p) {
  if (n <= 0) return -1;
  qsort(s, (size_t)n, sizeof *s, cmp_d);
  return s[(int)(p / 100 * (n - 1) + 0.5)];
}

// ---- 纯计算 ----

static uint64_t spin(uint64_t n, uint64_t x) {
  for (uint64_t i = 0; i < n; i++) {
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
  }
  return x;
}

static volatile uint64_t sink;

struct cpu_arg {
  uint64_t end, done, x;
};

static void *cpu_thread(void *p) {
  struct cpu_arg *a = p;
  while (now_ns() < a->end) {
    a->x = spin(100000, a->x);
    a->done += 100000;
  }
  return NULL;
}

static void bench_cpu(void) {
  int n = (int)sysconf(_SC_NPROCESSORS_ONLN), ms = g_quick ? 500 : 2000;
  if (n > 8) n = 8;
  printf("GAP-INFO cpus %d\n", n);
  for (int pass = 0; pass < 2; pass++) {
    int k = pass ? n : 1, up = 0;
    pthread_t t[8];
    struct cpu_arg a[8];
    uint64_t t0 = now_ns();
    for (int i = 0; i < k; i++) {
      a[i] = (struct cpu_arg){t0 + (uint64_t)ms * 1000000, 0, 88172645463325252ull + (uint64_t)i};
      if (pthread_create(&t[i], NULL, cpu_thread, &a[i])) break;
      up++;
    }
    uint64_t sum = 0;
    for (int i = 0; i < up; i++) {
      pthread_join(t[i], NULL);
      sum += a[i].done;
      sink ^= a[i].x;
    }
    if (up < k) {
      printf("GAP-ERR cpu 只起了 %d/%d 个线程\n", up, k);
      return;
    }
    out(pass ? "cpu_all" : "cpu_one", (double)sum / ((double)(now_ns() - t0) / 1e3), "Mops");
  }
}

// ---- 内存：先全部写过一遍（缺页不算在里面）----

struct cp_arg {
  char *a, *b;
  size_t sz;
  int rounds;
};

static void *cp_thread(void *p) {
  struct cp_arg *a = p;
  for (int r = 0; r < a->rounds; r++) {
    memcpy(a->b, a->a, a->sz);
    __asm__ volatile("" : : "r"(a->b) : "memory");
  }
  return NULL;
}

static void *mem(size_t sz) {
  void *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (p == MAP_FAILED) return NULL;
  memset(p, 1, sz);
  return p;
}

static void bench_mem(void) {
  const size_t part = 32u * MB, tot = part * 4;
  char *a = mem(tot), *b = mem(tot);
  if (!a || !b) {
    err("mem", "mmap");
    return;
  }
  for (int pass = 0; pass < 2; pass++) {
    int k = pass ? 4 : 1, rounds = g_quick ? 4 : 12;
    double best = 0;
    for (int rep = 0; rep < 3; rep++) {
      pthread_t t[4];
      struct cp_arg c[4];
      int up = 0;
      uint64_t t0 = now_ns();
      for (int i = 0; i < k; i++) {
        c[i] = (struct cp_arg){a + part * (size_t)i, b + part * (size_t)i, part, rounds};
        if (pthread_create(&t[i], NULL, cp_thread, &c[i])) break;
        up++;
      }
      for (int i = 0; i < up; i++) pthread_join(t[i], NULL);
      double v = (double)part * up * rounds / MB / ((double)(now_ns() - t0) / 1e9);
      if (up == k && v > best) best = v;
    }
    out(pass ? "mem_copy4" : "mem_copy1", best, "MB/s");
  }
  // 随机跳：64 字节一格串成一个大圈，每步都等上一步的结果
  size_t n = tot / 64;
  uint32_t *ord = malloc(n * sizeof *ord);
  if (ord) {
    for (size_t i = 0; i < n; i++) ord[i] = (uint32_t)i;
    uint64_t r = 88172645463325252ull;
    for (size_t i = n - 1; i > 0; i--) {
      r = spin(1, r);
      size_t j = r % (i + 1);
      uint32_t x = ord[i];
      ord[i] = ord[j];
      ord[j] = x;
    }
    for (size_t i = 0; i < n; i++) *(void **)(a + (size_t)ord[i] * 64) = a + (size_t)ord[(i + 1) % n] * 64;
    size_t steps = g_quick ? 1000000 : 4000000;
    void **p = (void **)a;
    for (size_t i = 0; i < steps / 10; i++) p = *p;
    uint64_t t0 = now_ns();
    for (size_t i = 0; i < steps; i++) p = *p;
    uint64_t t = now_ns() - t0;
    sink ^= (uint64_t)(uintptr_t)p;
    out("mem_lat", (double)t / (double)steps, "ns");
    free(ord);
  }
  munmap(a, tot);
  munmap(b, tot);
}

// ---- 一帧的线程接力 ----
// 每 8.33 ms 定时醒来（vsync），主线程算 1.0 ms 左右 → 叫醒渲染线程算 1.0 ms → 叫醒合成线程算 0.5 ms → 完。
// 一次迟到 = 完成得比下一次 vsync 还晚。load = 旁边 6 个线程半忙半睡、不停要内存（装作有后台应用）。

#define FR_NS 8333333ull
#define W_UI 600000ull
#define W_RT 600000ull
#define W_SF 300000ull

static atomic_uint fr_rt, fr_sf, fr_done;
static atomic_int fr_stop, ld_stop;
static uint64_t fr_end_ns;

static void fwait(atomic_uint *f, unsigned old) {
  struct timespec ts = {0, 100000000};
  while (atomic_load(f) == old && !atomic_load(&fr_stop)) syscall(SYS_futex, f, FUTEX_WAIT_PRIVATE, old, &ts, NULL, 0);
}

static void fpost(atomic_uint *f) {
  atomic_fetch_add(f, 1);
  syscall(SYS_futex, f, FUTEX_WAKE_PRIVATE, 1, NULL, NULL, 0);
}

static void *rt_thread(void *u) {
  (void)u;
  uint64_t x = 3;
  for (unsigned n = 0;; n++) {
    fwait(&fr_rt, n);
    if (atomic_load(&fr_stop)) break;
    x = spin(W_RT, x);
    fpost(&fr_sf);
  }
  sink ^= x;
  return NULL;
}

static void *sf_thread(void *u) {
  (void)u;
  uint64_t x = 5;
  for (unsigned n = 0;; n++) {
    fwait(&fr_sf, n);
    if (atomic_load(&fr_stop)) break;
    x = spin(W_SF, x);
    fr_end_ns = now_ns();
    fpost(&fr_done);
  }
  sink ^= x;
  return NULL;
}

static void *load_thread(void *u) {
  uint64_t x = 7 + (uint64_t)(uintptr_t)u;
  while (!atomic_load(&ld_stop)) {
    size_t sz = 1u * MB;
    char *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p != MAP_FAILED) {
      for (size_t i = 0; i < sz; i += 4096) p[i] = 1;
      munmap(p, sz);
    }
    x = spin(1500000, x);
    usleep(3000);
  }
  sink ^= x;
  return NULL;
}

static void bench_frame(int load) {
  int frames = g_quick ? load ? 1500 : 240 : load ? 3600 : 1200, nl = 0, n = 0, miss = 0, big = 0;
  double *cost = malloc((size_t)frames * sizeof *cost), *woke = malloc((size_t)frames * sizeof *woke);
  pthread_t rt, sf, ld[6];
  if (!cost || !woke) goto done;
  atomic_store(&fr_rt, 0);
  atomic_store(&fr_sf, 0);
  atomic_store(&fr_done, 0);
  atomic_store(&fr_stop, 0);
  atomic_store(&ld_stop, 0);
  if (pthread_create(&rt, NULL, rt_thread, NULL)) goto done;
  if (pthread_create(&sf, NULL, sf_thread, NULL)) {
    atomic_store(&fr_stop, 1);
    fpost(&fr_rt);
    pthread_join(rt, NULL);
    goto done;
  }
  if (load)
    while (nl < 6 && !pthread_create(&ld[nl], NULL, load_thread, (void *)(uintptr_t)nl)) nl++;
  uint64_t x = 1, due = now_ns() + 50000000;
  for (int i = -20; i < frames; i++) {  // 前 20 帧热身，不算
    struct timespec ts = {(time_t)(due / NS), (long)(due % NS)};
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL) == EINTR) {
    }
    uint64_t t = now_ns();
    unsigned d = atomic_load(&fr_done);
    x = spin(W_UI, x);
    fpost(&fr_rt);
    fwait(&fr_done, d);
    double c = (double)(fr_end_ns - due);
    if (i >= 0) {
      woke[n] = (double)(t - due);
      cost[n++] = c;
      if (c > FR_NS) miss++;
      if (c > 3 * FR_NS) big++;
    }
    due += FR_NS;
    uint64_t e = now_ns();
    if (due < e) due += (e - due + FR_NS - 1) / FR_NS * FR_NS;  // 赶不上就跳到下一个 vsync，和安卓一样
  }
  atomic_store(&fr_stop, 1);
  atomic_store(&ld_stop, 1);
  fpost(&fr_rt);
  fpost(&fr_sf);
  pthread_join(rt, NULL);
  pthread_join(sf, NULL);
  for (int i = 0; i < nl; i++) pthread_join(ld[i], NULL);
  sink ^= x;
  const char *p = load ? "frame_load" : "frame_idle";
  char k[64];
  snprintf(k, sizeof k, "%s_p50", p);
  out(k, pct(cost, n, 50) / 1e6, "ms");
  snprintf(k, sizeof k, "%s_p99", p);
  out(k, pct(cost, n, 99) / 1e6, "ms");
  snprintf(k, sizeof k, "%s_miss", p);
  out_count(k, miss, n);
  snprintf(k, sizeof k, "%s_big", p);
  out_count(k, big, n);
  snprintf(k, sizeof k, "%s_wake_p99", p);
  out(k, pct(woke, n, 99) / 1e6, "ms");
done:
  free(cost);
  free(woke);
}

// ---- 应用冷启动的代理：开进程、散着读文件页、散着写新内存、起线程、开小文件 ----

static void *launch_thread(void *u) {
  char s[8192];
  memset(s, (int)(uintptr_t)u, sizeof s);
  __asm__ volatile("" : : "r"(s) : "memory");
  return NULL;
}

static int launch_child(const char *file, size_t fsz) {
  int fd = open(file, O_RDONLY);
  if (fd < 0) return 2;
  char *f = mmap(NULL, fsz, PROT_READ, MAP_PRIVATE, fd, 0);
  if (f == MAP_FAILED) return 3;
  unsigned sum = 0;
  uint64_t r = 99;
  for (int i = 0; i < 3000; i++) {  // 32 MB 里随机碰 3000 页
    r = spin(1, r);
    sum += (unsigned char)f[r % (fsz / 4096) * 4096];
  }
  size_t asz = 64u * MB;
  char *a = mmap(NULL, asz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (a == MAP_FAILED) return 4;
  for (int i = 0; i < 1500; i++) {  // 6000 页：每处连着 4 页
    r = spin(1, r);
    char *p = a + r % (asz / 16384) * 16384;
    for (int j = 0; j < 4; j++) p[j * 4096] = 1;
  }
  pthread_t t[12];
  int n = 0;
  while (n < 12 && !pthread_create(&t[n], NULL, launch_thread, (void *)(uintptr_t)n)) n++;
  for (int i = 0; i < n; i++) pthread_join(t[i], NULL);
  for (int i = 0; i < 200; i++) {
    char b[4096];
    int q = open(file, O_RDONLY | O_CLOEXEC);
    if (q < 0 || pread(q, b, sizeof b, (off_t)i * 4096) < 0) return 5;
    close(q);
  }
  sink ^= spin(20000000, r) ^ sum;  // 约 30 ms 的计算
  return n == 12 ? 0 : 6;
}

static void bench_launch(void) {
  char path[PATH_MAX];
  const size_t fsz = 32u * MB;
  snprintf(path, sizeof path, "%s/vmgap.lib", g_dir);
  int fd = open(path, O_CREAT | O_TRUNC | O_RDWR, 0600);
  char *b = malloc(MB);
  if (fd < 0 || !b) {
    err("launch", path);
    if (fd >= 0) close(fd);
    free(b);
    return;
  }
  memset(b, 0x5a, MB);
  int bad = 0;
  for (size_t i = 0; i < fsz; i += MB) bad |= write(fd, b, MB) != (ssize_t)MB;
  close(fd);
  free(b);
  double s[12];
  int rounds = g_quick ? 5 : 12, n = 0;
  for (int i = 0; i < rounds && !bad; i++) {
    uint64_t t0 = now_ns();
    pid_t p = fork();
    if (!p) _exit(launch_child(path, fsz));
    int st = -1;
    if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st)) {
      printf("GAP-ERR launch 子进程 pid=%d status=0x%x\n", (int)p, st);
      break;
    }
    s[n++] = (double)(now_ns() - t0) / 1e6;
  }
  unlink(path);
  if (n >= 3) {
    out("launch_p50", pct(s, n, 50), "ms");
    out("launch_max", s[n - 1], "ms");
  }
}

// ---- 文件：4K 随机读（在缓存里）、4K 写加落盘、小文件 ----

static void bench_file(void) {
  char path[PATH_MAX];
  static char b[4096] __attribute__((aligned(4096)));
  const int pages = 8192, reads = g_quick ? 50000 : 200000, syncs = g_quick ? 60 : 300, files = g_quick ? 200 : 1000;
  snprintf(path, sizeof path, "%s/vmgap.dat", g_dir);
  int fd = open(path, O_CREAT | O_TRUNC | O_RDWR, 0600);
  if (fd < 0) {
    err("file", path);
    return;
  }
  memset(b, 7, sizeof b);
  for (int i = 0; i < pages; i++)
    if (pwrite(fd, b, 4096, (off_t)i * 4096) != 4096) {
      err("file", "pwrite");
      goto end;
    }
  fsync(fd);
  uint64_t r = 5, t0 = now_ns();
  for (int i = 0; i < reads; i++) {
    r = spin(1, r);
    if (pread(fd, b, 4096, (off_t)(r % (uint64_t)pages) * 4096) != 4096) goto end;
  }
  out("file_rand4k", (double)(now_ns() - t0) / reads, "ns");
  double *s = malloc((size_t)syncs * sizeof *s);
  if (s) {
    for (int i = 0; i < syncs; i++) {
      r = spin(1, r);
      t0 = now_ns();
      if (pwrite(fd, b, 4096, (off_t)(r % (uint64_t)pages) * 4096) != 4096 || fdatasync(fd)) {
        err("file", "fdatasync");
        free(s);
        goto end;
      }
      s[i] = (double)(now_ns() - t0) / 1e6;
    }
    out("file_sync4k_p50", pct(s, syncs, 50), "ms");
    out("file_sync4k_p99", pct(s, syncs, 99), "ms");
    free(s);
  }
  t0 = now_ns();
  int made = 0;
  for (; made < files; made++) {
    char q[PATH_MAX + 32];
    struct stat st;
    snprintf(q, sizeof q, "%s/vmgap-%d.t", g_dir, made);
    int k = open(q, O_CREAT | O_TRUNC | O_WRONLY, 0600);
    if (k < 0 || write(k, b, 512) != 512 || close(k) || stat(q, &st) || unlink(q)) {
      err("file", "small");
      unlink(q);
      break;
    }
  }
  if (made == files) out("file_small", (double)(now_ns() - t0) / files / 1e3, "us");
end:
  close(fd);
  unlink(path);
}

// ---- 网络 ----
// 客户端先发一个字节说要什么：'P' 你发一字节我回一字节，'D' 服务端一直发，'U' 服务端只收、我关了写以后回 8 字节收到的总数

static int full(int fd, void *p, size_t n, int wr) {
  for (char *c = p; n;) {
    ssize_t r = wr ? send(fd, c, n, MSG_NOSIGNAL) : recv(fd, c, n, 0);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return -1;
    c += r;
    n -= (size_t)r;
  }
  return 0;
}

static void *serve_one(void *u) {
  int fd = (int)(intptr_t)u, one = 1;
  char op = 0, *b = calloc(1, 256u << 10);
  struct timeval tv = {20, 0};
  setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
  setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
  setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
  if (b && !full(fd, &op, 1, 0)) {
    if (op == 'P')
      while (!full(fd, b, 1, 0) && !full(fd, b, 1, 1)) {
      }
    if (op == 'D')
      while (!full(fd, b, 256u << 10, 1)) {
      }
    if (op == 'U') {
      uint64_t n = 0;
      ssize_t r;
      while ((r = recv(fd, b, 256u << 10, 0)) > 0) n += (uint64_t)r;
      full(fd, &n, sizeof n, 1);
    }
  }
  free(b);
  close(fd);
  return NULL;
}

static int serve(void) {
  struct sockaddr_in a = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  socklen_t l = sizeof a;
  int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (s < 0 || bind(s, (struct sockaddr *)&a, sizeof a) || listen(s, 8) || getsockname(s, (struct sockaddr *)&a, &l)) {
    err("serve", "listen");
    return 1;
  }
  printf("GAP-PORT %d\n", ntohs(a.sin_port));
  fflush(stdout);
  for (;;) {
    struct pollfd p[2] = {{s, POLLIN, 0}, {0, POLLIN, 0}};
    if (poll(p, 2, -1) < 0) {
      if (errno == EINTR) continue;
      return 1;
    }
    char c[64];
    if (p[1].revents && read(0, c, sizeof c) <= 0) return 0;
    if (!(p[0].revents & POLLIN)) continue;
    int fd = accept4(s, NULL, NULL, SOCK_CLOEXEC);
    pthread_t t;
    if (fd < 0) continue;
    if (pthread_create(&t, NULL, serve_one, (void *)(intptr_t)fd)) close(fd);
    else pthread_detach(t);
  }
}

static int dial(const char *ip, int port, char op) {
  struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons((uint16_t)port)};
  struct timeval tv = {10, 0};
  int one = 1, fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return -1;
  setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
  setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
  setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
  if (inet_pton(AF_INET, ip, &a.sin_addr) != 1 || connect(fd, (struct sockaddr *)&a, sizeof a) || full(fd, &op, 1, 1)) {
    close(fd);
    return -1;
  }
  return fd;
}

static int net(const char *ip, int port) {
  enum { N = 1000 };
  static double s[N];
  char *b = calloc(1, 256u << 10), c = 1;
  uint64_t span = (g_quick ? 1ull : 3ull) * NS;
  int fd = dial(ip, port, 'P'), n = 0;
  if (fd < 0 || !b) {
    err("net", "connect");
    free(b);
    return 1;
  }
  for (int i = -50; i < N; i++) {
    uint64_t t0 = now_ns();
    if (full(fd, &c, 1, 1) || full(fd, &c, 1, 0)) break;
    if (i >= 0) s[n++] = (double)(now_ns() - t0) / 1e3;
  }
  close(fd);
  if (n == N) {
    out("net_rtt_p50", pct(s, n, 50), "us");
    out("net_rtt_p99", pct(s, n, 99), "us");
  } else {
    err("net", "往返断了");
  }
  if ((fd = dial(ip, port, 'D')) >= 0) {
    uint64_t t0 = now_ns(), sum = 0;
    ssize_t r;
    while (now_ns() - t0 < span && (r = recv(fd, b, 256u << 10, 0)) > 0) sum += (uint64_t)r;
    out("net_down", (double)sum / MB / ((double)(now_ns() - t0) / 1e9), "MB/s");
    close(fd);
  }
  if ((fd = dial(ip, port, 'U')) >= 0) {
    uint64_t t0 = now_ns(), sum = 0;
    ssize_t r;
    while (now_ns() - t0 < span && (r = send(fd, b, 256u << 10, MSG_NOSIGNAL)) > 0) {
    }
    shutdown(fd, SHUT_WR);  // 数对面收到的，不数交给内核的：那里面有缓冲
    if (!full(fd, &sum, sizeof sum, 0)) out("net_up", (double)sum / MB / ((double)(now_ns() - t0) / 1e9), "MB/s");
    else err("net", "上传没回数");
    close(fd);
  }
  free(b);
  printf("GAP-DONE\n");
  return 0;
}

// ---- 帧账 ----
// 一个线程一秒里的时间去了哪：在跑、等核是内核自己记的（schedstat，准）；剩下的是睡着的，每 20 毫秒看一眼它停在哪个系统调用里，按次数分。
// 页表锁和缺页这两样只有内核自己分得开：这里看到的是「不在系统调用里却睡着」，算在 kern。

#define LED_MAX 12
#define LED_STEP 20000000ull
enum { K_BINDER, K_FUTEX, K_IDLE, K_DISK, K_KERN, K_OTHER, K_N };
static const char *k_name[K_N] = {"binder", "futex", "idle", "disk", "kern", "other"};
static const char *g_proc = "/proc";

struct led {
  int pid, tid, stat, sched, sys;
  uint64_t run, wait, minflt, majflt;
  int hit[K_N], looks;
  const char *proc;
  char comm[17];
};

static int slurp_fd(int fd, char *b, size_t n) {
  ssize_t r = pread(fd, b, n - 1, 0);
  b[r > 0 ? r : 0] = 0;
  return r > 0 ? 0 : -1;
}

static int slurp(const char *path, char *b, size_t n) {
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    b[0] = 0;
    return -1;
  }
  int r = slurp_fd(fd, b, n);
  close(fd);
  return r;
}

// 停在哪：/proc/…/syscall 的一行。arm64 的号
static int led_kind(char state, const char *l) {
  if (state == 'D') return K_DISK;
  if (!*l) return K_OTHER;
  char *e;
  long nr = strtol(l, &e, 10);
  if (e == l) return K_OTHER;  // running：看的那一下它刚好醒了
  if (nr < 0) return K_KERN;
  strtoull(e, &e, 16);
  unsigned long cmd = strtoul(e, &e, 16);
  switch (nr) {
    case 98: case 449: return K_FUTEX;
    case 29: return (cmd >> 8 & 0xff) == 'b' ? K_BINDER : K_OTHER;
    case 22: case 441: case 72: case 73: case 101: case 115: case 133: case 137: return K_IDLE;  // epoll、select、poll、sleep、sigsuspend、sigtimedwait
    default: return K_OTHER;
  }
}

static int led_stat(struct led *l, char *state) {
  char b[1024];
  if (slurp_fd(l->stat, b, sizeof b)) return -1;
  char *p = strrchr(b, ')');
  unsigned long long mn, mj;
  if (!p || sscanf(p + 2, "%c %*d %*d %*d %*d %*d %*u %llu %*u %llu", state, &mn, &mj) != 3) return -1;
  l->minflt = mn;
  l->majflt = mj;
  return 0;
}

static int led_sched(struct led *l) {
  char b[128];
  unsigned long long r, w;
  if (slurp_fd(l->sched, b, sizeof b) || sscanf(b, "%llu %llu", &r, &w) != 2) return -1;
  l->run = r;
  l->wait = w;
  return 0;
}

static int led_open(struct led *l, const char *f) {
  char q[128];
  snprintf(q, sizeof q, "%s/%d/task/%d/%s", g_proc, l->pid, l->tid, f);
  return open(q, O_RDONLY | O_CLOEXEC);
}

static void led_close(struct led *l) {
  if (l->stat >= 0) close(l->stat);
  if (l->sched >= 0) close(l->sched);
  if (l->sys >= 0) close(l->sys);
}

// 主线程，和名字是 RenderThread / RenderEngine 的
static int led_find(struct led *t, int n, const char *name) {
  DIR *d = opendir(g_proc);
  if (!d) return n;
  int pid = 0;
  for (struct dirent *e; !pid && (e = readdir(d));) {
    char q[300], b[256];
    if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
    snprintf(q, sizeof q, "%s/%s/cmdline", g_proc, e->d_name);
    if (slurp(q, b, sizeof b)) continue;
    char *s = strrchr(b, '/');  // 合成器的是 /system/bin/surfaceflinger
    if (!strcmp(s ? s + 1 : b, name)) pid = atoi(e->d_name);
  }
  closedir(d);
  if (!pid) return n;
  char q[64];
  snprintf(q, sizeof q, "%s/%d/task", g_proc, pid);
  if (!(d = opendir(q))) return n;
  for (struct dirent *e; n < LED_MAX && (e = readdir(d));) {
    char f[400], c[17];
    int tid = atoi(e->d_name);
    if (tid <= 0) continue;
    snprintf(f, sizeof f, "%s/%s/comm", q, e->d_name);
    if (slurp(f, c, sizeof c)) continue;
    c[strcspn(c, "\n")] = 0;
    if (tid != pid && strcmp(c, "RenderThread") && strcmp(c, "RenderEngine")) continue;
    struct led *l = &t[n];
    memset(l, 0, sizeof *l);
    l->pid = pid;
    l->tid = tid;
    l->proc = name;
    for (char *p = c; *p; p++) if (*p == ' ') *p = '_';
    strcpy(l->comm, tid == pid ? "main" : c);
    l->stat = led_open(l, "stat");
    l->sched = led_open(l, "schedstat");
    l->sys = led_open(l, "syscall");
    char st;
    if (l->stat < 0 || l->sched < 0 || led_stat(l, &st) || led_sched(l)) {
      led_close(l);
      continue;
    }
    n++;
  }
  closedir(d);
  return n;
}

static int ledger(int secs, char **names, int nn) {
  static struct led t[LED_MAX];
  int n = 0, gone = 1;
  uint64_t due = now_ns(), sec = due;
  for (int s = 0; s < secs;) {
    if (gone) {  // 第一次，或者有线程没了（应用重开过）：重新找
      for (int i = 0; i < n; i++) led_close(&t[i]);
      n = 0;
      for (int i = 0; i < nn; i++) n = led_find(t, n, names[i]);
      for (int i = 0; i < n; i++) printf("LED-TH %d %s %s %d %d%s\n", i, t[i].proc, t[i].comm, t[i].pid, t[i].tid, t[i].sys < 0 ? " nosys" : "");
      fflush(stdout);
      gone = 0;
      sec = now_ns();
    }
    due += LED_STEP;
    uint64_t now = now_ns();
    if (due < now) due = now + LED_STEP;
    struct timespec ts = {(time_t)(due / NS), (long)(due % NS)};
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL) == EINTR) {
    }
    for (int i = 0; i < n; i++) {
      uint64_t mn = t[i].minflt, mj = t[i].majflt;
      char st, b[256] = "";
      if (led_stat(&t[i], &st)) {
        gone = 1;
        continue;
      }
      t[i].minflt = mn;  // 一秒算一次差，这里只要状态
      t[i].majflt = mj;
      t[i].looks++;
      if (st == 'R') continue;
      if (t[i].sys >= 0) slurp_fd(t[i].sys, b, sizeof b);
      t[i].hit[led_kind(st, b)]++;
    }
    now = now_ns();
    if (now - sec < NS) continue;
    struct timespec w;
    clock_gettime(CLOCK_REALTIME, &w);
    double ms = (double)(now - sec) / 1e6;
    for (int i = 0; i < n; i++) {
      struct led o = t[i];
      char st;
      if (led_stat(&t[i], &st) || led_sched(&t[i])) {
        gone = 1;
        continue;
      }
      double run = (double)(t[i].run - o.run) / 1e6, wait = (double)(t[i].wait - o.wait) / 1e6, rest = ms - run - wait;
      int all = 0;
      for (int k = 0; k < K_N; k++) all += o.hit[k];
      printf("LED %lld %d ms=%.0f run=%.0f wait=%.0f", (long long)w.tv_sec, i, ms, run, wait);
      for (int k = 0; k < K_N; k++) {
        printf(" %s=%.0f", k_name[k], all && rest > 0 ? rest * o.hit[k] / all : 0);
        t[i].hit[k] = 0;
      }
      printf(" minflt=%llu majflt=%llu looks=%d\n", (unsigned long long)(t[i].minflt - o.minflt), (unsigned long long)(t[i].majflt - o.majflt), o.looks);
      t[i].looks = 0;
    }
    fflush(stdout);
    sec = now;
    s++;
  }
  printf("LED-DONE\n");
  return 0;
}

int main(int argc, char **argv) {
  const char *ip = NULL;
  int port = 0;
  signal(SIGPIPE, SIG_IGN);
  for (int i = 1; i < argc; i++) {
    if (!strcmp(argv[i], "--serve")) return serve();
    if (!strcmp(argv[i], "--proc") && i + 1 < argc) {  // 只给电脑上的测试用：假的 /proc
      g_proc = argv[++i];
      continue;
    }
    if (!strcmp(argv[i], "--ledger") && i + 2 < argc) {
      int s = atoi(argv[i + 1]);
      if (s < 1 || s > 600) return 2;
      alarm((unsigned)s + 30);
      return ledger(s, argv + i + 2, argc - i - 2);
    }
    if (!strcmp(argv[i], "--quick")) g_quick = 1;
    else if (!strcmp(argv[i], "--dir") && i + 1 < argc) g_dir = argv[++i];
    else if (!strcmp(argv[i], "--only") && i + 1 < argc) g_only = argv[++i];
    else if (!strcmp(argv[i], "--net") && i + 2 < argc) {
      ip = argv[++i];
      port = atoi(argv[++i]);
    } else {
      fprintf(stderr, "vmgap：不认识的参数 %s\n", argv[i]);
      return 2;
    }
  }
  alarm(180);  // 起它的人没了，也别一直占着处理器；平时一分钟以内
  if (ip) return net(ip, port);
  if (want("cpu")) bench_cpu();
  if (want("mem")) bench_mem();
  if (want("frame_idle")) bench_frame(0);
  if (want("frame_load")) bench_frame(1);
  if (want("launch")) bench_launch();
  if (want("file")) bench_file();
  printf("GAP-DONE\n");
  return 0;
}
