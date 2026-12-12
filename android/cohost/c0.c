// 同址模式 C0 探路（见 docs/cohost.md 第 11 节）：在真手机的 App 进程环境里，先证明设计依赖的几件事行得通。
//
// 每项在单独的子进程里跑（有的会装 seccomp、换掉数据段，去不掉），崩了也只算这一项失败。输出：
//   C0 PASS <项> <说明>     这一项通过
//   C0 FAIL <项> <原因>     没通过
//   C0 <键> <数> ns         耗时
//   C0 info <键> <值>        记录的数值（地址布局等）
//
// 各项：
//   shared   数据段和 bss 换成 memfd 共享映射后 clone(CLONE_FILES)：父子互相看到全局变量的改动、共用文件句柄；
//            memfd 里的代码可执行，经可写别名改代码后另一个进程立即生效（KPM 改内核代码就是这样）
//   seccomp  按发起地址放行的 seccomp：本程序代码段和宿主 vDSO 里发起的放行，别处的变 SIGSYS，在本进程里处理
//   thread   不经 pthread 的裸线程 + 自制 TLS：bionic 的系统调用包装、errno、clock_gettime、信号栈都能用
//   layout   宿主地址空间：地址宽度、各段位置、最大空闲区（内核区放不放得下）
//   fault    本进程内处理缺页：PROT_NONE 区访问 → SIGSEGV → mmap memfd 页 → 返回（单页 / 一次 16 页）
//   spawn    在映射了 1 GB 共享内存的进程里新建宿主进程：clone(CLONE_FILES) 和 fork 各多少
//   tramp    改写跳板放在 ±127 MB 边上：b 指令编码、经共享 memfd 页执行
#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/filter.h>
#include <linux/sched.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#define PG 4096UL
#define say(...) dprintf(1, __VA_ARGS__)

static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + t.tv_nsec;
}

static int memfd(const char *name, size_t len) {
  int fd = (int)syscall(SYS_memfd_create, name, 0);
  if (fd >= 0 && ftruncate(fd, (off_t)len) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

static void flush_icache(void *p, size_t n) {
  __builtin___clear_cache((char *)p, (char *)p + n);
}

// 本程序自己的某类 PT_LOAD 段（flag 含 PF_W 或 PF_X），返回页对齐的范围
static int own_segment(uint32_t flag, uintptr_t *lo, uintptr_t *hi) {
  const Elf64_Phdr *ph = (const Elf64_Phdr *)getauxval(AT_PHDR);
  size_t n = getauxval(AT_PHNUM);
  uintptr_t bias = 0;
  for (size_t i = 0; i < n; i++)
    if (ph[i].p_type == PT_PHDR) bias = (uintptr_t)ph - ph[i].p_vaddr;
  for (size_t i = 0; i < n; i++)
    if (ph[i].p_type == PT_LOAD && (ph[i].p_flags & flag)) {
      *lo = (bias + ph[i].p_vaddr) & ~(PG - 1);
      *hi = (bias + ph[i].p_vaddr + ph[i].p_memsz + PG - 1) & ~(PG - 1);
      return 0;
    }
  return -1;
}

static int own_relro(uintptr_t *lo, uintptr_t *hi) {
  const Elf64_Phdr *ph = (const Elf64_Phdr *)getauxval(AT_PHDR);
  size_t n = getauxval(AT_PHNUM);
  uintptr_t bias = 0;
  for (size_t i = 0; i < n; i++)
    if (ph[i].p_type == PT_PHDR) bias = (uintptr_t)ph - ph[i].p_vaddr;
  for (size_t i = 0; i < n; i++)
    if (ph[i].p_type == PT_GNU_RELRO) {
      *lo = (bias + ph[i].p_vaddr) & ~(PG - 1);
      *hi = (bias + ph[i].p_vaddr + ph[i].p_memsz) & ~(PG - 1);
      return 0;
    }
  return -1;
}

// ---- 裸 clone：新线程或新进程从 fn(arg) 开始，在给定的栈上 ----
long raw_clone(unsigned long flags, void *stack, void *tls, void (*fn)(void *), void *arg);
__asm__(
    ".text\n.global raw_clone\n.type raw_clone,%function\nraw_clone:\n"
    "  sub x1, x1, #16\n"
    "  stp x3, x4, [x1]\n"
    "  mov x3, x2\n"   // tls
    "  mov x2, xzr\n"  // parent_tid
    "  mov x4, xzr\n"  // child_tid
    "  mov x8, #220\n" // clone
    "  svc #0\n"
    "  cbz x0, 1f\n"
    "  ret\n"
    "1:ldp x3, x0, [sp]\n"
    "  add sp, sp, #16\n"
    "  blr x3\n"
    "  mov x0, #0\n"
    "  mov x8, #93\n" // exit（只结束这个线程）
    "  svc #0\n"
    ".size raw_clone, .-raw_clone\n");

static void *new_stack(size_t n) {
  char *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  return p == MAP_FAILED ? NULL : p + n;
}

static int wait_flag(volatile int *f, int want, int ms) {
  uint64_t end = now_ns() + (uint64_t)ms * 1000000;
  while (*f != want)
    if (now_ns() > end) return -1;
  return 0;
}

// ======================= shared =======================
static volatile int g_data = 1;  // .data
static volatile int g_bss;       // .bss
static volatile int g_fd = -1;
static volatile int g_call1, g_call2;
static int (*volatile g_fn)(void);

// 把可写段（可能有两段：RELRO 和 .data/.bss）换成 memfd 共享映射：
// 先把现在的内容写进 memfd，再一次 MAP_FIXED 原地替换（中间不碰全局变量）
static int share_one(uintptr_t lo, uintptr_t hi) {
  size_t len = hi - lo;
  int fd = memfd("c0-data", len);
  if (fd < 0) return -2;
  for (size_t off = 0; off < len;) {
    ssize_t w = pwrite(fd, (char *)lo + off, len - off, (off_t)off);
    if (w <= 0) return -3;
    off += (size_t)w;
  }
  void *p = (void *)syscall(SYS_mmap, lo, len, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, 0);
  close(fd);
  return p == (void *)lo ? 0 : -4;
}

static int share_data_segment(void) {
  const Elf64_Phdr *ph = (const Elf64_Phdr *)getauxval(AT_PHDR);
  size_t n = getauxval(AT_PHNUM), total = 0;
  uintptr_t bias = 0, rlo = 0, rhi = 0;
  for (size_t i = 0; i < n; i++)
    if (ph[i].p_type == PT_PHDR) bias = (uintptr_t)ph - ph[i].p_vaddr;
  int have_relro = own_relro(&rlo, &rhi) == 0 && rhi > rlo;
  for (size_t i = 0; i < n; i++) {
    if (ph[i].p_type != PT_LOAD || !(ph[i].p_flags & PF_W)) continue;
    uintptr_t lo = (bias + ph[i].p_vaddr) & ~(PG - 1);
    uintptr_t hi = (bias + ph[i].p_vaddr + ph[i].p_memsz + PG - 1) & ~(PG - 1);
    int r = share_one(lo, hi);
    if (r) return r;
    if (have_relro && rlo < hi && rhi > lo) {
      uintptr_t a = rlo > lo ? rlo : lo, b = rhi < hi ? rhi : hi;
      mprotect((void *)a, b - a, PROT_READ);
    }
    total += hi - lo;
  }
  if (!total) return -1;
  say("C0 info shared_bytes %zu\n", total);
  return 0;
}

static void shared_child(void *arg) {
  (void)arg;
  if (wait_flag(&g_data, 2, 3000)) syscall(SYS_exit_group, 10);
  g_bss = 42;  // 父进程要看到
  int p[2];
  if (pipe(p)) syscall(SYS_exit_group, 11);
  g_fd = p[0];  // 共用句柄表：父进程应能用这个号
  g_call1 = g_fn();  // memfd 里的代码：返回 42
  if (wait_flag(&g_data, 3, 3000)) syscall(SYS_exit_group, 12);
  g_call2 = g_fn();  // 父进程经可写别名改过：返回 43
  g_bss = 43;
  syscall(SYS_exit_group, 0);
}

static int t_shared(void) {
  int r = share_data_segment();
  if (r) {
    say("C0 FAIL shared 换数据段失败（%d）：%s\n", r, strerror(errno));
    return 1;
  }
  int cfd = memfd("c0-code", PG);
  uint32_t *rw = mmap(NULL, PG, PROT_READ | PROT_WRITE, MAP_SHARED, cfd, 0);
  void *rx = mmap(NULL, PG, PROT_READ | PROT_EXEC, MAP_SHARED, cfd, 0);
  if (rw == MAP_FAILED || rx == MAP_FAILED) {
    say("C0 FAIL shared memfd 代码页映射不了（可执行）：%s\n", strerror(errno));
    return 1;
  }
  rw[0] = 0x52800540;  // mov w0, #42
  rw[1] = 0xd65f03c0;  // ret
  flush_icache(rx, 8);
  g_fn = (int (*)(void))rx;

  void *stk = new_stack(64 * 1024);
  long pid = raw_clone(CLONE_FILES | SIGCHLD, stk, NULL, shared_child, NULL);
  if (pid < 0) {
    say("C0 FAIL shared clone(CLONE_FILES) 失败：%s\n", strerror(errno));
    return 1;
  }
  g_data = 2;
  int ok = wait_flag(&g_bss, 42, 3000) == 0;
  if (!ok) say("C0 FAIL shared 子进程写的全局变量父进程看不到\n");
  // 等子进程开好管道
  uint64_t end = now_ns() + 3000000000ull;
  while (g_fd < 0 && now_ns() < end) {
  }
  if (ok && (g_fd < 0 || fcntl(g_fd, F_GETFD) < 0)) {
    say("C0 FAIL shared 子进程开的句柄父进程用不了\n");
    ok = 0;
  }
  rw[0] = 0x52800560;  // mov w0, #43
  flush_icache(rw, 8);
  g_data = 3;
  int st = 0;
  waitpid((pid_t)pid, &st, __WALL);
  if (ok && (!WIFEXITED(st) || WEXITSTATUS(st) != 0)) {
    say("C0 FAIL shared 子进程状态 %#x\n", st);
    ok = 0;
  }
  if (ok && g_call1 != 42) {
    say("C0 FAIL shared 子进程执行 memfd 代码得到 %d\n", g_call1);
    ok = 0;
  }
  if (ok && g_call2 != 43) {
    say("C0 FAIL shared 改代码后子进程得到 %d（应为 43）\n", g_call2);
    ok = 0;
  }
  if (ok) say("C0 PASS shared 全局变量双向可见、共用句柄、memfd 代码可执行且改了立即生效\n");
  return !ok;
}

// ======================= seccomp =======================
static volatile long g_sigsys_count;
static void on_sigsys(int sig, siginfo_t *si, void *ctx) {
  (void)sig;
  (void)si;
  ucontext_t *uc = ctx;
  uint64_t *x = (uint64_t *)uc->uc_mcontext.regs;
  // 内核已经跳过 svc，pc 在下一条；在这里（放行区）代做
  x[0] = (uint64_t)syscall((long)x[8], x[0], x[1], x[2], x[3], x[4], x[5]);
  g_sigsys_count++;
}

static int vdso_range(uintptr_t *lo, uintptr_t *hi) {
  FILE *f = fopen("/proc/self/maps", "r");
  char line[512];
  int found = -1;
  while (f && fgets(line, sizeof line, f)) {
    unsigned long a, b;
    if (strstr(line, "[vdso]") && sscanf(line, "%lx-%lx", &a, &b) == 2) {
      *lo = a;
      *hi = b;
      found = 0;
    }
  }
  if (f) fclose(f);
  return found;
}

// 允许 [lo1,hi1) 和 [lo2,hi2) 发起的系统调用，别处 SIGSYS。两段各自的高 32 位必须相同。
static int install_ip_filter(uintptr_t lo1, uintptr_t hi1, uintptr_t lo2, uintptr_t hi2) {
  if ((lo1 >> 32) != ((hi1 - 1) >> 32) || (lo2 >> 32) != ((hi2 - 1) >> 32)) return -2;
  enum { IPLO = offsetof(struct seccomp_data, instruction_pointer), IPHI = IPLO + 4 };
  struct sock_filter f[] = {
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, IPHI),
      BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)(lo1 >> 32), 0, 4),
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, IPLO),
      BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, (uint32_t)lo1, 0, 2),
      BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, (uint32_t)hi1, 1, 0),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, IPHI),
      BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)(lo2 >> 32), 0, 4),
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, IPLO),
      BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, (uint32_t)lo2, 0, 2),
      BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, (uint32_t)hi2, 1, 0),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
  };
  struct sock_fprog prog = {sizeof f / sizeof f[0], f};
  if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) return -3;
  return (int)syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog);
}

typedef long (*stub_fn)(void);

static stub_fn guest_getpid_stub(void) {
  uint32_t *p = mmap(NULL, PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (p == MAP_FAILED) return NULL;
  p[0] = 0xd2801588;  // mov x8, #172（getpid）
  p[1] = 0xd4000001;  // svc #0
  p[2] = 0xd65f03c0;  // ret
  mprotect(p, PG, PROT_READ | PROT_EXEC);
  flush_icache(p, 12);
  return (stub_fn)p;
}

static int t_seccomp(void) {
  uintptr_t tlo, thi, vlo = 0, vhi = 0;
  if (own_segment(PF_X, &tlo, &thi)) {
    say("C0 FAIL seccomp 找不到代码段\n");
    return 1;
  }
  if (vdso_range(&vlo, &vhi)) vlo = tlo, vhi = thi;  // 没有 vDSO 就两段都用代码段
  stub_fn guest = guest_getpid_stub();
  struct sigaction sa = {0};
  sa.sa_sigaction = on_sigsys;
  sa.sa_flags = SA_SIGINFO;
  sigaction(SIGSYS, &sa, NULL);
  long want = syscall(SYS_getpid);
  int r = install_ip_filter(tlo, thi, vlo, vhi);
  if (r) {
    say("C0 FAIL seccomp 装不上过滤器（%d）：%s\n", r, strerror(errno));
    return 1;
  }
  // 放行区：本程序里的系统调用照常（这一行能输出本身就说明放行了），宿主 vDSO 的时钟照常
  uint64_t t0 = now_ns();
  long n0 = g_sigsys_count;
  long got = guest();
  if (got != want || g_sigsys_count != n0 + 1) {
    say("C0 FAIL seccomp 别处发起的系统调用没有变成 SIGSYS（结果 %ld，SIGSYS %ld 次）\n", got, g_sigsys_count - n0);
    return 1;
  }
  int iters = 20000;
  t0 = now_ns();
  for (int i = 0; i < iters; i++) guest();
  uint64_t t1 = now_ns();
  for (int i = 0; i < iters; i++) syscall(SYS_getpid);
  uint64_t t2 = now_ns();
  say("C0 seccomp_trap %.0f ns\n", (double)(t1 - t0) / iters);
  say("C0 seccomp_allowed %.0f ns\n", (double)(t2 - t1) / iters);
  if (g_sigsys_count != n0 + 1 + iters) {
    say("C0 FAIL seccomp 放行区的调用也被拦了（SIGSYS %ld 次）\n", g_sigsys_count - n0);
    return 1;
  }
  say("C0 PASS seccomp 放行区直通，别处变 SIGSYS 并在本进程代做\n");
  return 0;
}

// ======================= thread =======================
// 裸线程用自己的 TLS 块：槽位照抄主线程，slot[-1]（bionic_tls）和 slot[1]（pthread_internal_t）换成清零的新块。
// bionic 的 errno 在 pthread_internal_t 里，所以每个裸线程的 errno 自然是自己的。
struct ktls {
  uint64_t pre[8];     // slot[-8..-1]
  uint64_t slot[16];   // tpidr_el0 指向 slot[0]
};

static volatile uintptr_t g_thr_errno_at;
static volatile int g_thr_step, g_thr_sig, g_thr_errno, g_thr_clock_ok, g_thr_done;
static void on_usr1(int s) {
  (void)s;
  stack_t ss;
  sigaltstack(NULL, &ss);
  int on_alt = (ss.ss_flags & SS_ONSTACK) != 0;
  g_thr_sig = on_alt ? 2 : 1;
}

static void thread_body(void *arg) {
  (void)arg;
  g_thr_step = 1;
  int fd = open("/c0-does-not-exist", O_RDONLY);
  if (fd < 0) g_thr_errno = errno;
  g_thr_errno_at = (uintptr_t)&errno;
  g_thr_step = 2;
  struct timespec a, b, d = {0, 1000000};
  clock_gettime(CLOCK_MONOTONIC, &a);
  nanosleep(&d, NULL);
  clock_gettime(CLOCK_MONOTONIC, &b);
  int64_t dt = (b.tv_sec - a.tv_sec) * 1000000000ll + (b.tv_nsec - a.tv_nsec);
  g_thr_clock_ok = dt >= 900000 && dt < 1000000000;
  g_thr_step = 3;
  stack_t ss = {0};
  ss.ss_size = 64 * 1024;
  ss.ss_sp = mmap(NULL, ss.ss_size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  sigaltstack(&ss, NULL);
  syscall(SYS_tgkill, getpid(), syscall(SYS_gettid), SIGUSR1);
  g_thr_step = 4;
  g_thr_done = 1;
}

static int t_thread(void) {
  struct sigaction sa = {0};
  sa.sa_handler = on_usr1;
  sa.sa_flags = SA_ONSTACK;
  sigaction(SIGUSR1, &sa, NULL);
  uint64_t *tp;
  __asm__ volatile("mrs %0, tpidr_el0" : "=r"(tp));
  struct ktls *k = mmap(NULL, 3 * 64 * 1024, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  char *zero_a = (char *)k + 64 * 1024, *zero_b = (char *)k + 128 * 1024;
  for (int i = -8; i < 15; i++) {
    if (i < 0) k->pre[8 + i] = tp[i];
    else k->slot[i] = tp[i];
  }
  k->pre[7] = (uint64_t)zero_a;  // slot[-1]：bionic_tls
  k->slot[1] = (uint64_t)zero_b; // slot[1]：pthread_internal_t
  void *stk = new_stack(256 * 1024);
  unsigned long fl = CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SIGHAND | CLONE_THREAD | CLONE_SYSVSEM | CLONE_SETTLS;
  long tid = raw_clone(fl, stk, &k->slot[0], thread_body, NULL);
  if (tid < 0) {
    say("C0 FAIL thread 裸线程建不了：%s\n", strerror(errno));
    return 1;
  }
  if (wait_flag(&g_thr_done, 1, 5000)) {
    say("C0 FAIL thread 裸线程卡在第 %d 步\n", g_thr_step);
    return 1;
  }
  int ok = 1;
  if (g_thr_errno != ENOENT) {
    say("C0 FAIL thread errno 不对（读到 %d）\n", g_thr_errno);
    ok = 0;
  } else if (g_thr_errno_at < (uintptr_t)zero_b || g_thr_errno_at >= (uintptr_t)zero_b + 64 * 1024) {
    say("C0 FAIL thread errno 不在这个线程自己的块里（%#lx）\n", (unsigned long)g_thr_errno_at);
    ok = 0;
  }
  if (!g_thr_clock_ok) {
    say("C0 FAIL thread clock_gettime / nanosleep 不对\n");
    ok = 0;
  }
  if (g_thr_sig != 2) {
    say("C0 FAIL thread 信号%s\n", g_thr_sig == 1 ? "没在信号栈上处理" : "没处理");
    ok = 0;
  }
  if (ok) say("C0 PASS thread 裸线程：系统调用包装、errno（在线程自己的块里）、时钟、信号栈都正常\n");
  return !ok;
}

// ======================= layout =======================
static int t_layout(void) {
  FILE *f = fopen("/proc/self/maps", "r");
  char line[512];
  unsigned long prev_end = 0x10000, best = 0, best_at = 0, top = 0;
  while (f && fgets(line, sizeof line, f)) {
    unsigned long a, b;
    if (sscanf(line, "%lx-%lx", &a, &b) != 2) continue;
    if (a > prev_end && a - prev_end > best) best = a - prev_end, best_at = prev_end;
    if (b > prev_end) prev_end = b;
    if (b > top) top = b;
    const char *name = strrchr(line, ' ');
    if (strstr(line, "[vdso]") || strstr(line, "[stack]")) say("C0 info map %s", name ? name + 1 : line);
  }
  if (f) fclose(f);
  uintptr_t tlo, thi;
  own_segment(PF_X, &tlo, &thi);
  say("C0 info text %#lx\n", (unsigned long)tlo);
  say("C0 info top %#lx\n", top);
  int bits = 0;
  for (int b = 56; b >= 36; b--) {
    void *want = (void *)((1ul << b) - 16 * PG);
    void *p = mmap(want, PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    if (p == want) {
      munmap(p, PG);
      bits = b;
      break;
    }
    if (p != MAP_FAILED) munmap(p, PG);
  }
  say("C0 info va_bits %d\n", bits);
  say("C0 info largest_gap_gb %.1f at %#lx\n", best / 1073741824.0, best_at);
  // 内核区：在最高处下面试占 64 GB（只占地址，不占内存）
  size_t kreg = 64ul << 30;
  int ok = bits >= 39;
  if (ok) {
    void *p = mmap(NULL, kreg, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) ok = 0;
    else {
      say("C0 info kernel_region %p\n", p);
      munmap(p, kreg);
    }
  }
  if (ok) say("C0 PASS layout 地址宽度 %d 位，能留出 64 GB 内核区\n", bits);
  else say("C0 FAIL layout 地址宽度 %d 位，留不出 64 GB 内核区\n", bits);
  return !ok;
}

// ======================= fault =======================
static char *g_fault_base;
static int g_fault_fd;
static size_t g_fault_len, g_fault_around;
static volatile long g_faults;

static void on_segv(int sig, siginfo_t *si, void *ctx) {
  (void)sig;
  (void)ctx;
  uintptr_t a = (uintptr_t)si->si_addr & ~(PG - 1);
  uintptr_t base = (uintptr_t)g_fault_base;
  if (a < base || a >= base + g_fault_len) {
    signal(SIGSEGV, SIG_DFL);
    return;
  }
  size_t n = g_fault_around * PG;
  uintptr_t start = a - ((a - base) % n);
  if (start + n > base + g_fault_len) n = base + g_fault_len - start;
  syscall(SYS_mmap, start, n, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, g_fault_fd, start - base);
  g_faults++;
}

static double fault_run(size_t around) {
  g_fault_around = around;
  g_fault_base = mmap(NULL, g_fault_len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  long f0 = g_faults;
  uint64_t t0 = now_ns();
  for (size_t off = 0; off < g_fault_len; off += PG) g_fault_base[off] = 1;
  uint64_t t1 = now_ns();
  munmap(g_fault_base, g_fault_len);
  if (g_faults - f0 != (long)((g_fault_len / PG + around - 1) / around)) return -1;
  return (double)(t1 - t0) / (g_fault_len / PG);
}

static int t_fault(void) {
  g_fault_len = 16ul << 20;
  g_fault_fd = memfd("c0-phys", g_fault_len);
  struct sigaction sa = {0};
  sa.sa_sigaction = on_segv;
  sa.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &sa, NULL);
  // 原生对照：新的匿名内存每页第一次写
  char *anon = mmap(NULL, g_fault_len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  uint64_t t0 = now_ns();
  for (size_t off = 0; off < g_fault_len; off += PG) anon[off] = 1;
  uint64_t t1 = now_ns();
  munmap(anon, g_fault_len);
  say("C0 fault_native %.0f ns\n", (double)(t1 - t0) / (g_fault_len / PG));
  double one = fault_run(1), many = fault_run(16);
  // memfd 页已经在内存里了（上面写过），再测一次「已在内存」的情况，更接近客户机页早已分配好的常见情形
  double one_warm = fault_run(1);
  if (one < 0 || many < 0 || one_warm < 0) {
    say("C0 FAIL fault 缺页次数对不上\n");
    return 1;
  }
  say("C0 fault_1page %.0f ns\n", one);
  say("C0 fault_1page_warm %.0f ns\n", one_warm);
  say("C0 fault_16page %.0f ns\n", many);
  say("C0 PASS fault 本进程内处理缺页（每页单位耗时见上）\n");
  return 0;
}

// ======================= spawn =======================
static void spawn_child(void *arg) {
  (void)arg;
  syscall(SYS_exit_group, 0);
}

static int t_spawn(void) {
  size_t len = 1ul << 30;
  int fd = memfd("c0-big", len);
  char *big = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (fd < 0 || big == MAP_FAILED) {
    say("C0 FAIL spawn 映射不了 1 GB 共享内存：%s\n", strerror(errno));
    return 1;
  }
  for (size_t off = 0; off < (64ul << 20); off += PG) big[off] = 1;
  void *stk = new_stack(64 * 1024);
  int n = 50;
  uint64_t t0 = now_ns();
  for (int i = 0; i < n; i++) {
    long pid = raw_clone(CLONE_FILES | SIGCHLD, stk, NULL, spawn_child, NULL);
    if (pid < 0) {
      say("C0 FAIL spawn clone 失败：%s\n", strerror(errno));
      return 1;
    }
    waitpid((pid_t)pid, NULL, __WALL);
  }
  uint64_t t1 = now_ns();
  for (int i = 0; i < n; i++) {
    pid_t pid = fork();
    if (pid == 0) syscall(SYS_exit_group, 0);
    waitpid(pid, NULL, 0);
  }
  uint64_t t2 = now_ns();
  say("C0 spawn_clone_files %.0f ns\n", (double)(t1 - t0) / n);
  say("C0 spawn_fork %.0f ns\n", (double)(t2 - t1) / n);
  say("C0 PASS spawn 新建宿主进程（含等它退出）的耗时见上\n");
  return 0;
}

// ======================= tramp =======================
static uint32_t enc_b(uintptr_t from, uintptr_t to) {
  return 0x14000000 | (((to - from) >> 2) & 0x03ffffff);
}

static int tramp_one(long dist) {
  // 预留 256 MB 地址，代码页和跳板页按 dist 放在里面
  size_t span = 256ul << 20;
  char *res = mmap(NULL, span, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  if (res == MAP_FAILED) return -1;
  uintptr_t code = (uintptr_t)res + (dist > 0 ? 0 : span - PG);
  uintptr_t tramp = code + dist;
  int fd = memfd("c0-tramp", 2 * PG);
  uint32_t *rw = mmap(NULL, 2 * PG, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (rw == MAP_FAILED) return -2;
  // 代码页：mov x8,#172; b 跳板; ret（跳板回到 ret）
  rw[0] = 0xd2801588;
  rw[1] = enc_b(code + 4, tramp);
  rw[2] = 0xd65f03c0;
  // 跳板：svc #0; b 代码+8
  uint32_t *t = rw + PG / 4;
  t[0] = 0xd4000001;
  t[1] = enc_b(tramp + 4, code + 8);
  if (mmap((void *)code, PG, PROT_READ | PROT_EXEC, MAP_SHARED | MAP_FIXED, fd, 0) == MAP_FAILED) return -3;
  if (mmap((void *)tramp, PG, PROT_READ | PROT_EXEC, MAP_SHARED | MAP_FIXED, fd, PG) == MAP_FAILED) return -4;
  flush_icache((void *)code, 12);
  flush_icache((void *)tramp, 8);
  long got = ((stub_fn)code)();
  munmap(res, span);
  munmap(rw, 2 * PG);
  close(fd);
  return got == syscall(SYS_getpid) ? 0 : -5;
}

static int t_tramp(void) {
  long d = (127l << 20);
  int a = tramp_one(d), b = tramp_one(-d);
  if (a || b) {
    say("C0 FAIL tramp 跳板 +127MB:%d -127MB:%d\n", a, b);
    return 1;
  }
  say("C0 PASS tramp 跳板放在 ±127 MB 处，经共享 memfd 页执行，结果正确\n");
  return 0;
}

// ======================= main =======================
struct test {
  const char *name;
  int (*fn)(void);
};

int main(int argc, char **argv) {
  (void)argc;
  (void)argv;
  struct test tests[] = {
      {"layout", t_layout}, {"shared", t_shared}, {"seccomp", t_seccomp}, {"thread", t_thread},
      {"fault", t_fault},   {"spawn", t_spawn},   {"tramp", t_tramp},
  };
  int fails = 0;
  for (size_t i = 0; i < sizeof tests / sizeof tests[0]; i++) {
    pid_t pid = fork();
    if (pid == 0) _exit(tests[i].fn());
    int st = 0;
    waitpid(pid, &st, 0);
    if (WIFSIGNALED(st)) {
      say("C0 FAIL %s 崩溃（信号 %d）\n", tests[i].name, WTERMSIG(st));
      fails++;
    } else if (!WIFEXITED(st) || WEXITSTATUS(st) != 0) {
      fails++;
    }
  }
  say("C0 done %d\n", fails);
  return 0;
}
