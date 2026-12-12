// 同址内核 M1 原型：测「系统调用直接进同一个进程里的内核」这套入口机制要多久。
//
// 背景（见 docs/roadmap.md 阶段 2）：现在的 UML 是 seccomp 模式——客户程序每次系统调用，宿主内核先发 SIGSYS，
// 处理函数用 futex 叫醒另一个进程里的 UML 内核，等它处理完再叫醒回来，一次几微秒。
// 同址内核的想法：内核映射进每个客户进程，把客户程序里的 `svc #0` 改写成跳转，直接调用内核入口，
// 不经过宿主内核。改写不到的（静态程序、JIT 生成的代码、加壳）由本进程内的 seccomp SIGSYS 兜底。
//
// M1 门槛：单线程、不 fork，同址入口的 getppid 往返 < 1 µs。
//
// 这个程序在手机上直接跑（不用开虚拟机），每项输出一行 `M1 <名字> <每次 ns>`：
//   native      原生系统调用（宿主内核，下限参照）
//   cohost      同址入口：改写后的 bionic 系统调用桩 → 跳板 → 入口（存全部寄存器、切栈、切 TLS、软关中断、
//               查表、出口检查待处理工作、全部恢复）。完全不进宿主内核
//   cohost_sigmask  同一个入口，但用真的 rt_sigprocmask 屏蔽信号（对照）
//   seccomp_local   seccomp 兜底：本进程内 SIGSYS 处理
//   seccomp_remote  现在 UML 的方式：SIGSYS → futex 叫醒另一个进程里的「内核」→ 等回复
//   seccomp_remote_spin  同上，但两边先自旋一会儿再睡（看跨进程往返里有多少是睡下再叫醒的代价）
// 还会扫描手机上的 libc.so，数一数要改写的 svc 指令有多少处。
//
// 用 NDK 静态编译（bionic）。云端可以用 qemu-aarch64 跑正确性（时间没有参考价值）。
#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/seccomp.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#include "m1_layout.h"

#define FAKE_PPID 4242  // 「虚拟机内核」里 getppid 的结果，和宿主的区分开

// ---- 「内核」的数据：真设计里是映射进每个客户进程的共享页，这里是一个全局变量 ----
struct kregs {
  uint64_t x[31];
  uint64_t sp;
  uint64_t pc;
};
struct kstate {
  struct kregs regs;
  uint64_t ret;        // 回跳板的地址
  uint64_t guest_tls;  // 客户的 tpidr_el0
  uint64_t kern_tls;   // 内核自己的 TLS
  uint64_t kstack;     // 内核栈顶
  uint32_t in_kernel;  // 软关中断：宿主信号来了，处理函数看这个标志决定是马上处理还是记下来
  uint32_t pending;    // 出口要处理的工作（信号递送、调度）
  uint64_t allmask, oldmask;
};
_Static_assert(offsetof(struct kstate, regs) == KS_REGS, "layout");
_Static_assert(offsetof(struct kstate, ret) == KS_RET, "layout");
_Static_assert(offsetof(struct kstate, guest_tls) == KS_GUEST_TLS, "layout");
_Static_assert(offsetof(struct kstate, kern_tls) == KS_KERN_TLS, "layout");
_Static_assert(offsetof(struct kstate, kstack) == KS_KSTACK, "layout");
_Static_assert(offsetof(struct kstate, in_kernel) == KS_IN_KERNEL, "layout");
_Static_assert(offsetof(struct kstate, pending) == KS_PENDING, "layout");
_Static_assert(offsetof(struct kstate, allmask) == KS_ALLMASK, "layout");
_Static_assert(offsetof(struct kstate, oldmask) == KS_OLDMASK, "layout");

struct kstate kstate;
static uint8_t kernel_stack[64 * 1024] __attribute__((aligned(16)));
static uint64_t kernel_tls[16] __attribute__((aligned(16)));

// 「当前进程」：真内核里是 current
struct task {
  int pid, tgid;
  struct task *parent;
};
static struct task init_task = {1, 1, NULL};
static struct task guest_task = {FAKE_PPID + 1, FAKE_PPID + 1, NULL};
static struct task parent_task = {FAKE_PPID, FAKE_PPID, &init_task};
static struct task *current_task = &guest_task;

typedef long (*sys_fn)(struct kregs *);
static long sys_getppid(struct kregs *r) {
  (void)r;
  return current_task->parent->tgid;
}
static long sys_ni(struct kregs *r) {
  (void)r;
  return -ENOSYS;
}
#define NR_SYSCALLS 512
static sys_fn sys_table[NR_SYSCALLS];

// 入口调的 C 函数：运行在内核栈上、内核 TLS 下（不能用 libc 里碰 TLS 的东西）
long cohost_syscall(struct kregs *r) __attribute__((used));
long cohost_syscall(struct kregs *r) {
  uint64_t nr = r->x[8];
  long ret = nr < NR_SYSCALLS ? sys_table[nr](r) : -ENOSYS;
  r->x[0] = (uint64_t)ret;
  return ret;
}
void cohost_exit_work(struct kregs *r) __attribute__((used));
void cohost_exit_work(struct kregs *r) {
  (void)r;
  kstate.pending = 0;  // 原型里没有信号和调度
}

extern void cohost_entry(void);
extern void cohost_entry_sigmask(void);
extern const uint32_t stub_template[], stub_template_end[];
extern const uint32_t tramp_template[], tramp_template_end[];

// ---- 计时 ----
static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

typedef long (*stub_fn)(void);

// 每轮跑 budget_ms，跑 5 轮取中位数（每次 ns）
static double measure(stub_fn f, int budget_ms) {
  double r[5];
  for (int k = 0; k < 5; k++) {
    uint64_t t0 = now_ns(), n = 0, end = t0 + (uint64_t)budget_ms * 1000000ull, t;
    do {
      for (int i = 0; i < 256; i++) f();
      n += 256;
      t = now_ns();
    } while (t < end);
    r[k] = (double)(t - t0) / (double)n;
  }
  for (int i = 0; i < 5; i++)
    for (int j = i + 1; j < 5; j++)
      if (r[j] < r[i]) {
        double x = r[i];
        r[i] = r[j];
        r[j] = x;
      }
  return r[2];
}

static void report(const char *name, double ns, const char *what) {
  printf("M1 %s %.1f ns  # %s\n", name, ns, what);
  fflush(stdout);
}

// ---- 代码改写 ----
static uint32_t enc_b(uint64_t from, uint64_t to) {
  int64_t off = (int64_t)(to - from) / 4;
  return 0x14000000u | ((uint32_t)off & 0x03FFFFFFu);
}
static uint32_t enc_adr(uint32_t rd, uint64_t from, uint64_t to) {
  int64_t off = (int64_t)(to - from);
  uint32_t immlo = (uint32_t)off & 3, immhi = ((uint32_t)(off >> 2)) & 0x7FFFF;
  return 0x10000000u | (immlo << 29) | (immhi << 5) | rd;
}
static int in_range_b(uint64_t from, uint64_t to) {
  int64_t off = (int64_t)(to - from);
  return off >= -(1ll << 27) && off < (1ll << 27);
}

#define SVC0 0xD4000001u

// 在 code[0..n) 里找 svc #0，逐个改写成 b 到跳板；跳板放在 tramp 区。返回改写了几处
static int rewrite_svc(uint32_t *code, size_t n, uint32_t *tramp, void (*entry)(void)) {
  size_t tn = (size_t)(tramp_template_end - tramp_template);
  int done = 0;
  for (size_t i = 0; i < n; i++) {
    if (code[i] != SVC0) continue;
    uint64_t site = (uint64_t)&code[i];
    uint32_t *t = tramp + (size_t)done * 8;
    memcpy(t, tramp_template, tn * 4);
    if (!in_range_b(site, (uint64_t)t)) return -1;
    t[2] = enc_adr(29, (uint64_t)&t[2], site);
    t[5] = enc_b((uint64_t)&t[5], site + 4);
    uint64_t e = (uint64_t)entry;
    memcpy(&t[6], &e, 8);
    code[i] = enc_b(site, (uint64_t)t);
    done++;
  }
  return done;
}

// 可执行页：先可写，写完改成只读可执行（W^X），刷指令缓存
static uint32_t *code_page(void) {
  void *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (p == MAP_FAILED) {
    perror("mmap");
    exit(1);
  }
  return p;
}
static void seal(void *p) {
  __builtin___clear_cache((char *)p, (char *)p + 4096);
  if (mprotect(p, 4096, PROT_READ | PROT_EXEC) != 0) {
    perror("mprotect PROT_EXEC");
    exit(1);
  }
}

// 原生桩、改写后的桩（入口 = cohost_entry 或 cohost_entry_sigmask），都放在 mmap 出来的同一种页里，公平
static stub_fn make_stub(void (*entry)(void), int *rewritten) {
  uint32_t *pg = code_page();
  size_t n = (size_t)(stub_template_end - stub_template);
  memcpy(pg, stub_template, n * 4);
  *rewritten = entry ? rewrite_svc(pg, n, pg + 64, entry) : 0;
  seal(pg);
  return (stub_fn)(void *)pg;
}

// ---- seccomp ----
static int install_trap(int nr) {
  struct sock_filter f[] = {
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
      BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)nr, 0, 1),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
  };
  struct sock_fprog prog = {(unsigned short)(sizeof f / sizeof f[0]), f};
  if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
  return (int)syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog);
}

// 本进程内兜底：从 ucontext 取寄存器，交给同一个内核处理函数，结果写回 x0
static void sigsys_local(int sig, siginfo_t *si, void *ctx) {
  (void)sig;
  (void)si;
  ucontext_t *uc = ctx;
  struct kregs r;
  memcpy(r.x, uc->uc_mcontext.regs, sizeof r.x);
  r.sp = uc->uc_mcontext.sp;
  r.pc = uc->uc_mcontext.pc;
  cohost_syscall(&r);
  uc->uc_mcontext.regs[0] = r.x[0];
}

// 跨进程（现在 UML 的方式）：共享页里一问一答，futex 等和叫醒
// spin_ns > 0 时是「自适应自旋」：等回复（或等请求）先忙等 spin_ns 纳秒再睡；对方没睡就不发叫醒的系统调用。
// 跨进程往返的大头是睡下再被叫醒（调度、核降频/深度休眠），自旋能省掉它，代价是等待时占着一个核。
struct mailbox {
  volatile uint32_t req, resp;
  volatile uint32_t req_sleeping, resp_sleeping;  // 对方正睡在这个字上（要 FUTEX_WAKE）
  volatile uint64_t nr, ret;
};
static struct mailbox *mb;
static uint64_t spin_ns;
static long futex(volatile uint32_t *a, int op, uint32_t v) {
  return syscall(SYS_futex, a, op, v, NULL, NULL, 0);
}
static inline uint64_t ticks(void) {
  uint64_t v;
  __asm__ volatile("isb; mrs %0, cntvct_el0" : "=r"(v));
  return v;
}
static uint64_t spin_ticks(void) {
  uint64_t f;
  __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(f));
  return spin_ns * f / 1000000000ull;
}
// 等 *w 不再等于 old：先自旋，超时再睡（睡之前置 sleeping，让对方知道要叫醒）
static void wait_change(volatile uint32_t *w, uint32_t old, volatile uint32_t *sleeping) {
  if (spin_ns) {
    uint64_t end = ticks() + spin_ticks();
    do {
      if (__atomic_load_n(w, __ATOMIC_ACQUIRE) != old) return;
      __asm__ volatile("yield");
    } while (ticks() < end);
  }
  while (__atomic_load_n(w, __ATOMIC_SEQ_CST) == old) {
    __atomic_store_n(sleeping, 1, __ATOMIC_SEQ_CST);
    if (__atomic_load_n(w, __ATOMIC_SEQ_CST) == old) futex(w, FUTEX_WAIT, old);
    __atomic_store_n(sleeping, 0, __ATOMIC_SEQ_CST);
  }
}
static void bump_and_wake(volatile uint32_t *w, volatile uint32_t *sleeping) {
  __atomic_store_n(w, *w + 1, __ATOMIC_SEQ_CST);
  if (!spin_ns || __atomic_load_n(sleeping, __ATOMIC_SEQ_CST)) futex(w, FUTEX_WAKE, 1);
}
static void sigsys_remote(int sig, siginfo_t *si, void *ctx) {
  (void)sig;
  (void)si;
  ucontext_t *uc = ctx;
  uint32_t seq = mb->resp;
  mb->nr = uc->uc_mcontext.regs[8];
  bump_and_wake(&mb->req, &mb->req_sleeping);
  wait_change(&mb->resp, seq, &mb->resp_sleeping);
  uc->uc_mcontext.regs[0] = mb->ret;
}

static long raw_getppid(void) {
  return syscall(SYS_getppid);
}

static double run_seccomp_local(stub_fn native) {
  struct sigaction sa;
  memset(&sa, 0, sizeof sa);
  sa.sa_sigaction = sigsys_local;
  sa.sa_flags = SA_SIGINFO;
  sigaction(SIGSYS, &sa, NULL);
  if (install_trap(__NR_getppid) != 0) {
    printf("M1 note seccomp_local 装不上过滤器：%s\n", strerror(errno));
    return -1;
  }
  long v = native();
  if (v != FAKE_PPID) printf("M1 FAIL seccomp_local 结果 %ld（应为 %d）\n", v, FAKE_PPID);
  return measure(native, 300);
}

// 在子进程里测（装了 seccomp 过滤器就去不掉，所以每种都开新子进程），结果经管道传回
static double in_child(double (*fn)(stub_fn), stub_fn native) {
  int p[2];
  if (pipe(p) != 0) return -1;
  pid_t pid = fork();
  if (pid == 0) {
    close(p[0]);
    double r = fn(native);
    if (write(p[1], &r, sizeof r) != sizeof r) _exit(1);
    _exit(0);
  }
  close(p[1]);
  double r = -1;
  if (read(p[0], &r, sizeof r) != sizeof r) r = -1;
  close(p[0]);
  waitpid(pid, NULL, 0);
  return r;
}

static double run_seccomp_remote(stub_fn native);
static double run_seccomp_remote_spin(stub_fn native) {
  spin_ns = 50000;
  return run_seccomp_remote(native);
}

static double run_seccomp_remote(stub_fn native) {
  mb = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  if (mb == MAP_FAILED) return -1;
  memset((void *)mb, 0, sizeof *mb);
  pid_t kern = fork();
  if (kern == 0) {  // 「内核」进程：等请求、处理、回复
    uint32_t seen = 0;
    for (;;) {
      wait_change(&mb->req, seen, &mb->req_sleeping);
      seen = mb->req;
      if (mb->nr == (uint64_t)-1) _exit(0);
      struct kregs r;
      memset(&r, 0, sizeof r);
      r.x[8] = mb->nr;
      cohost_syscall(&r);
      mb->ret = r.x[0];
      bump_and_wake(&mb->resp, &mb->resp_sleeping);
    }
  }
  struct sigaction sa;
  memset(&sa, 0, sizeof sa);
  sa.sa_sigaction = sigsys_remote;
  sa.sa_flags = SA_SIGINFO;
  sigaction(SIGSYS, &sa, NULL);
  double r = -1;
  if (install_trap(__NR_getppid) != 0) {
    printf("M1 note seccomp_remote 装不上过滤器：%s\n", strerror(errno));
  } else {
    long v = native();
    if (v != FAKE_PPID) printf("M1 FAIL seccomp_remote 结果 %ld（应为 %d）\n", v, FAKE_PPID);
    r = measure(native, 300);
  }
  mb->nr = (uint64_t)-1;
  __atomic_store_n(&mb->req, mb->req + 1, __ATOMIC_SEQ_CST);
  futex(&mb->req, FUTEX_WAKE, 1);
  waitpid(kern, NULL, 0);
  return r;
}

// ---- 扫描真实 libc：可执行段里有多少条 svc #0 ----
static void scan_libc(const char *extra) {
  const char *paths[] = {extra ? extra : "/apex/com.android.runtime/lib64/bionic/libc.so", "/system/lib64/libc.so"};
  for (size_t k = 0; k < sizeof paths / sizeof paths[0]; k++) {
    int fd = open(paths[k], O_RDONLY | O_CLOEXEC);
    if (fd < 0) continue;
    struct stat st;
    if (fstat(fd, &st) != 0) {
      close(fd);
      continue;
    }
    uint8_t *m = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (m == MAP_FAILED) continue;
    Elf64_Ehdr *eh = (Elf64_Ehdr *)m;
    int svc = 0, stub = 0, near_entry = 0;
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) == 0 && eh->e_machine == EM_AARCH64) {
      Elf64_Phdr *ph = (Elf64_Phdr *)(m + eh->e_phoff);
      for (int i = 0; i < eh->e_phnum; i++) {
        if (ph[i].p_type != PT_LOAD || !(ph[i].p_flags & PF_X)) continue;
        uint32_t *w = (uint32_t *)(m + ph[i].p_offset);
        size_t n = ph[i].p_filesz / 4;
        for (size_t j = 0; j < n; j++) {
          if (w[j] != SVC0) continue;
          svc++;
          // 标准桩：前一条是 mov x8, #imm（movz x8）
          if (j > 0 && (w[j - 1] & 0xFFE0001Fu) == 0xD2800008u) stub++;
          near_entry++;
        }
      }
      (void)near_entry;
      printf("M1 libc %s：可执行段里 svc #0 共 %d 处，其中标准桩（mov x8,#号; svc）%d 处\n", paths[k], svc, stub);
    }
    munmap(m, (size_t)st.st_size);
    return;
  }
  printf("M1 libc 没找到 libc.so\n");
}

int main(int argc, char **argv) {
  setvbuf(stdout, NULL, _IOLBF, 0);
  for (int i = 0; i < NR_SYSCALLS; i++) sys_table[i] = sys_ni;
  sys_table[__NR_getppid] = sys_getppid;
  guest_task.parent = &parent_task;
  kstate.kstack = (uint64_t)(kernel_stack + sizeof kernel_stack);
  kstate.kern_tls = (uint64_t)kernel_tls;
  kstate.allmask = ~0ull;

  printf("M1 开始：同址内核入口原型（getppid 往返，单线程）\n");
  int rw = 0;
  stub_fn native = make_stub(NULL, &rw);
  stub_fn co = make_stub(cohost_entry, &rw);
  if (rw != 1) {
    printf("M1 FAIL 改写失败（%d 处）\n", rw);
    return 1;
  }
  stub_fn co_mask = make_stub(cohost_entry_sigmask, &rw);

  // 正确性：原生返回真的父进程号，改写后返回「虚拟机内核」里的；寄存器、栈、TLS 都要原样回来
  long a = native(), b = co(), c = co_mask();
  uint64_t tls0;
  __asm__ volatile("mrs %0, tpidr_el0" : "=r"(tls0));
  long real = raw_getppid();
  int ok = a == real && b == FAKE_PPID && c == FAKE_PPID;
  {
    // 改写后的调用前后，callee-saved 寄存器和 sp 不变（编译器靠这个）；另外 x0 以外的参数寄存器也该原样回来
    uint64_t before[4], after[4];
    register uint64_t r19 __asm__("x19") = 0x1919191919191919ull;
    register uint64_t r28 __asm__("x28") = 0x2828282828282828ull;
    register uint64_t r1 __asm__("x1") = 0x1111;
    register uint64_t r7 __asm__("x7") = 0x7777;
    __asm__ volatile("mov %0, sp" : "=r"(before[0]));
    before[1] = r19, before[2] = r28, before[3] = r1 ^ r7;
    __asm__ volatile("blr %4" : "+r"(r1), "+r"(r7), "+r"(r19), "+r"(r28) : "r"(co)
                     : "x0", "x2", "x3", "x4", "x5", "x6", "x8", "x9", "x10", "x11", "x12", "x13", "x14", "x15", "x16",
                       "x17", "x30", "memory");
    __asm__ volatile("mov %0, sp" : "=r"(after[0]));
    after[1] = r19, after[2] = r28, after[3] = r1 ^ r7;
    uint64_t tls1;
    __asm__ volatile("mrs %0, tpidr_el0" : "=r"(tls1));
    if (memcmp(before, after, sizeof before) != 0 || tls0 != tls1) ok = 0;
  }
  printf("M1 check %s（原生 %ld，宿主父进程 %ld；同址 %ld，应为 %d）\n", ok ? "ok" : "FAIL", a, real, b, FAKE_PPID);
  if (!ok) return 1;

  double t_native = measure(native, 300);
  report("native", t_native, "原生系统调用（进宿主内核，参照）");
  double t_co = measure(co, 300);
  report("cohost", t_co, "同址入口：改写 svc → 跳板 → 入口，不进宿主内核");
  report("cohost_sigmask", measure(co_mask, 300), "同址入口 + 真的屏蔽信号（多两次系统调用）");
  report("seccomp_local", in_child(run_seccomp_local, native), "兜底：本进程 SIGSYS");
  report("seccomp_remote", in_child(run_seccomp_remote, native), "现在 UML 的方式：SIGSYS + 跨进程 futex 往返");
  report("seccomp_remote_spin", in_child(run_seccomp_remote_spin, native), "同上，两边先自旋 50 µs 再睡");
  scan_libc(argc > 1 ? argv[1] : NULL);
  printf("M1 结论 %s：同址入口 %.1f ns，门槛 1000 ns\n", t_co < 1000 ? "通过" : "未通过", t_co);
  printf("M1 结束\n");
  return 0;
}
