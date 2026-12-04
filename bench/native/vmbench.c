// vmbench：在普通 App 里测量「用户态内核」方案要用到的几种内核机制各要多少时间。
//
// 设计里，虚拟机的内核是一个普通进程，虚拟机里的程序也是普通进程，后者每做一次系统调用，
// 都要被拦下来交给前者处理。拦截的办法有好几种（seccomp 陷入、seccomp 通知、ptrace），
// 交接的办法也有好几种（futex 睡眠唤醒、忙等、两者混合）。这个程序把每一种都实际测一遍，
// 在同一台手机、同一次运行里交替测（不是一种测完再测下一种），取中位数，避免手机升降频干扰。
//
// 用法：vmbench [轮数] [-v] [-q]   默认 7 轮；-v 显示正在测哪一项；-q 每项只测 1/20 的次数（调试用）。
// 输出前半是给人看的表，后半是 TSV（方便汇总）。
// 只用 Linux 系统调用，安卓（bionic）和普通 Linux（glibc）都能编；arm64 和 x86_64 都能跑。

#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/seccomp.h>
#include <linux/userfaultfd.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/user.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <sys/system_properties.h>
#define PROP_VALUE_MAX_COMPAT PROP_VALUE_MAX
#else
#define PROP_VALUE_MAX_COMPAT 92
#endif

#if defined(__aarch64__)
#define ARCH_NAME "arm64"
#define AUDIT_ARCH_CUR AUDIT_ARCH_AARCH64
struct regs { uint64_t regs[31], sp, pc, pstate; };
#define REG_NR(r) ((r).regs[8])
#define REG_RET(r) ((r).regs[0])
#define UC_RET(uc) ((uc)->uc_mcontext.regs[0])
static inline void cpu_relax(void) { __asm__ volatile("yield" ::: "memory"); }
#elif defined(__x86_64__)
#define ARCH_NAME "x86_64"
#define AUDIT_ARCH_CUR AUDIT_ARCH_X86_64
struct regs { struct user_regs_struct u; };
#define REG_NR(r) ((r).u.orig_rax)
#define REG_RET(r) ((r).u.rax)
#define UC_RET(uc) ((uc)->uc_mcontext.gregs[REG_RAX])
static inline void cpu_relax(void) { __asm__ volatile("pause" ::: "memory"); }
#else
#error "只支持 arm64 和 x86_64"
#endif

#ifndef PTRACE_SYSEMU
#define PTRACE_SYSEMU 31
#endif
#ifndef SECCOMP_IOCTL_NOTIF_SET_FLAGS
#define SECCOMP_IOCTL_NOTIF_SET_FLAGS SECCOMP_IOW(4, __u64)
#endif
#ifndef SECCOMP_USER_NOTIF_FD_SYNC_WAKE_UP
#define SECCOMP_USER_NOTIF_FD_SYNC_WAKE_UP (1UL << 0)
#endif
#ifndef UFFD_USER_MODE_ONLY
#define UFFD_USER_MODE_ONLY 1
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 1U
#endif

// 被拦的系统调用：getppid，并且第一个参数是这个数（其他 getppid 照常放行，方便对比「过滤器放行」的开销）
#define MAGIC 0x5eed
#define EMULATED_RET 42

static long page_size;

static inline uint64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

static inline long sys_getppid(long a0) { return syscall(__NR_getppid, a0); }

// ---------- 子进程把结果写在这块共享内存里 ----------

struct shared {
    // 交接用的两个字（各占一条缓存行，避免互相干扰）
    uint32_t req __attribute__((aligned(128)));
    uint32_t req_waiters;
    uint32_t resp __attribute__((aligned(128)));
    uint32_t resp_waiters;
    uint32_t value __attribute__((aligned(128)));  // 「内核」算出的返回值
    uint64_t spin_ns;                              // 等待时先忙等多久（纳秒）再睡
    double ns __attribute__((aligned(128)));       // 结果：每次多少纳秒
    int err;                                       // 失败时的 errno
    char why[120];                                 // 失败原因
};
static struct shared *sh;

static void reset_shared(void) {
    memset(sh, 0, sizeof *sh);
    sh->ns = -1;
}

static void fail(const char *why, int err) {
    snprintf(sh->why, sizeof sh->why, "%s", why);
    sh->err = err;
    sh->ns = -1;
}

// ---------- 绑核：两个进程分到频率最高的两个核上 ----------

static int cpu_a = -1, cpu_b = -1;
static long cpu_a_khz, cpu_b_khz;

static long read_long(const char *path) {
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    long v = -1;
    if (fscanf(f, "%ld", &v) != 1) v = -1;
    fclose(f);
    return v;
}

static void pick_cpus(void) {
    long n = sysconf(_SC_NPROCESSORS_CONF);
    cpu_set_t allowed;
    CPU_ZERO(&allowed);
    sched_getaffinity(0, sizeof allowed, &allowed);
    for (int i = (int)n - 1; i >= 0; i--) {
        if (!CPU_ISSET(i, &allowed)) continue;
        char p[96];
        snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        long f = read_long(p);
        if (f < 0) f = 0;
        if (cpu_a < 0 || f > cpu_a_khz) {
            cpu_b = cpu_a; cpu_b_khz = cpu_a_khz;
            cpu_a = i; cpu_a_khz = f;
        } else if (cpu_b < 0 || f > cpu_b_khz) {
            cpu_b = i; cpu_b_khz = f;
        }
    }
    if (cpu_b < 0) cpu_b = cpu_a;
}

static void pin(int cpu) {
    if (cpu < 0) return;
    cpu_set_t s;
    CPU_ZERO(&s);
    CPU_SET(cpu, &s);
    sched_setaffinity(0, sizeof s, &s);
}

static void spin_for_ms(int ms) {
    uint64_t end = now_ns() + (uint64_t)ms * 1000000ull;
    volatile uint64_t x = 1;
    while (now_ns() < end)
        for (int i = 0; i < 1000; i++) x = x * 6364136223846793005ull + 1;
}

// ---------- 交接：一个进程把请求交给另一个进程，等它回话 ----------
// 等的一方先忙等 spin_ns 纳秒，还没等到就 futex 睡下；叫醒的一方只在对方真的睡了时才做 futex 唤醒
// （「有人在睡」的标记，省掉大多数唤醒系统调用）。0 是纯睡眠唤醒，很大是纯忙等。
// 忙等预算按时间算，不按次数：不同 CPU 上一次 yield 的耗时差好几倍（骁龙 8 至尊版上 4000 次只要约 1 µs）。

static inline long futex(uint32_t *a, int op, uint32_t v) {
    return syscall(__NR_futex, a, op, v, NULL, NULL, 0);
}

static inline void wait_ne(uint32_t *word, uint32_t *waiters, uint32_t old, uint64_t spin_ns) {
    if (spin_ns) {
        uint64_t end = now_ns() + spin_ns;
        do {
            for (int i = 0; i < 64; i++) {
                if (__atomic_load_n(word, __ATOMIC_ACQUIRE) != old) return;
                cpu_relax();
            }
        } while (now_ns() < end);
    }
    while (__atomic_load_n(word, __ATOMIC_SEQ_CST) == old) {
        __atomic_add_fetch(waiters, 1, __ATOMIC_SEQ_CST);
        if (__atomic_load_n(word, __ATOMIC_SEQ_CST) == old) futex(word, FUTEX_WAIT, old);
        __atomic_sub_fetch(waiters, 1, __ATOMIC_SEQ_CST);
    }
}

static inline void post(uint32_t *word, uint32_t *waiters, uint32_t v) {
    __atomic_store_n(word, v, __ATOMIC_SEQ_CST);
    if (__atomic_load_n(waiters, __ATOMIC_SEQ_CST)) futex(word, FUTEX_WAKE, 1);
}

#define STOP 0xffffffffu

// 「内核」进程：等请求，回一个返回值
static void server_loop(void) {
    uint32_t last = 0;
    for (;;) {
        wait_ne(&sh->req, &sh->req_waiters, last, sh->spin_ns);
        last = __atomic_load_n(&sh->req, __ATOMIC_ACQUIRE);
        if (last == STOP) return;
        sh->value = EMULATED_RET;
        post(&sh->resp, &sh->resp_waiters, last);
    }
}

static uint32_t client_seq;
static inline uint32_t client_call(void) {
    uint32_t s = ++client_seq;
    if (s == STOP) s = ++client_seq;
    uint32_t old = __atomic_load_n(&sh->resp, __ATOMIC_ACQUIRE);
    post(&sh->req, &sh->req_waiters, s);
    wait_ne(&sh->resp, &sh->resp_waiters, old, sh->spin_ns);
    return sh->value;
}

static pid_t start_server(uint64_t spin_ns) {
    sh->spin_ns = spin_ns;
    client_seq = 0;
    pid_t p = fork();
    if (p == 0) {
        pin(cpu_b);
        server_loop();
        _exit(0);
    }
    return p;
}

static void stop_server(pid_t p) {
    post(&sh->req, &sh->req_waiters, STOP);
    waitpid(p, NULL, 0);
}

// ---------- 在子进程里跑一项测试（seccomp 过滤器装上就卸不掉，所以都在子进程里装） ----------

static double run_child(void (*fn)(long), long n) {
    reset_shared();
    pid_t p = fork();
    if (p < 0) return -1;
    if (p == 0) {
        pin(cpu_a);
        fn(n);
        _exit(0);
    }
    int st;
    waitpid(p, &st, 0);
    if (!WIFEXITED(st) && sh->ns < 0 && !sh->why[0]) {
        snprintf(sh->why, sizeof sh->why, "子进程异常退出（信号 %d）", WIFSIGNALED(st) ? WTERMSIG(st) : 0);
    }
    return sh->ns;
}

// ---------- seccomp ----------

static int install_filter(uint32_t action, unsigned flags) {
    struct sock_filter f[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_CUR, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getppid, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, MAGIC, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, action),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {.len = sizeof f / sizeof f[0], .filter = f};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) return -1;
    return (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, flags, &prog);
}

static void on_sigsys_local(int sig, siginfo_t *si, void *ctx) {
    (void)sig; (void)si;
    UC_RET((ucontext_t *)ctx) = EMULATED_RET;
}

// 陷入后把请求交给另一个进程（「内核」），等它算好返回值：这就是 seccomp 方案里一次系统调用的完整路径
static void on_sigsys_handoff(int sig, siginfo_t *si, void *ctx) {
    (void)sig; (void)si;
    UC_RET((ucontext_t *)ctx) = client_call();
}

static int set_sigsys(void (*h)(int, siginfo_t *, void *)) {
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = h;
    sa.sa_flags = SA_SIGINFO;
    return sigaction(SIGSYS, &sa, NULL);
}

static void loop_getppid(long n, long arg, long expect) {
    for (int i = 0; i < 100; i++)
        if (sys_getppid(arg) != expect && expect >= 0) {
            fail("返回值不对：拦截没有生效", 0);
            return;
        }
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) sys_getppid(arg);
    sh->ns = (double)(now_ns() - t0) / (double)n;
}

static void c_native(long n) { loop_getppid(n, 0, -1); }

static void c_filter_allow(long n) {
    if (install_filter(SECCOMP_RET_TRAP, 0) < 0) { fail("装不上 seccomp 过滤器", errno); return; }
    loop_getppid(n, 0, -1);
}

static void c_trap(long n) {
    if (set_sigsys(on_sigsys_local) < 0) { fail("sigaction 失败", errno); return; }
    if (install_filter(SECCOMP_RET_TRAP, 0) < 0) { fail("装不上 seccomp 过滤器", errno); return; }
    loop_getppid(n, MAGIC, EMULATED_RET);
}

#define SPIN_HYBRID_NS 50000ull      // 先忙等 50 µs
#define SPIN_FOREVER_NS (1ull << 62)

static void c_trap_handoff(long n, uint64_t spin_ns) {
    pid_t srv = start_server(spin_ns);  // 「内核」进程，在装过滤器之前分出去
    if (set_sigsys(on_sigsys_handoff) < 0) { fail("sigaction 失败", errno); stop_server(srv); return; }
    if (install_filter(SECCOMP_RET_TRAP, 0) < 0) { fail("装不上 seccomp 过滤器", errno); stop_server(srv); return; }
    loop_getppid(n, MAGIC, EMULATED_RET);
    stop_server(srv);
}
static void c_trap_handoff_futex(long n) { c_trap_handoff(n, 0); }
static void c_trap_handoff_hybrid(long n) { c_trap_handoff(n, SPIN_HYBRID_NS); }

// seccomp 通知：被拦的进程睡下，监管进程从 fd 里收请求、回结果（内核替我们做交接）
static int send_fd(int sock, int fd) {
    char buf[CMSG_SPACE(sizeof(int))];
    memset(buf, 0, sizeof buf);
    char c = 'f';
    struct iovec io = {.iov_base = &c, .iov_len = 1};
    struct msghdr m = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = buf, .msg_controllen = sizeof buf};
    struct cmsghdr *cm = CMSG_FIRSTHDR(&m);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd, sizeof(int));
    return sendmsg(sock, &m, 0) == 1 ? 0 : -1;
}

static int recv_fd(int sock) {
    char buf[CMSG_SPACE(sizeof(int))];
    char c;
    struct iovec io = {.iov_base = &c, .iov_len = 1};
    struct msghdr m = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = buf, .msg_controllen = sizeof buf};
    if (recvmsg(sock, &m, 0) != 1) return -1;
    struct cmsghdr *cm = CMSG_FIRSTHDR(&m);
    if (!cm || cm->cmsg_type != SCM_RIGHTS) return -1;
    int fd;
    memcpy(&fd, CMSG_DATA(cm), sizeof(int));
    return fd;
}

static volatile sig_atomic_t alarm_fired;
static void on_alarm(int sig) { (void)sig; alarm_fired = 1; }

static double t_user_notif(long n, int sync_wake) {
    reset_shared();
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv)) { fail("socketpair 失败", errno); return -1; }
    pid_t p = fork();
    if (p == 0) {
        close(sv[0]);
        pin(cpu_a);
        int fd = install_filter(SECCOMP_RET_USER_NOTIF, SECCOMP_FILTER_FLAG_NEW_LISTENER);
        if (fd < 0) {
            fail("不支持 seccomp 通知（要 Linux 5.0+）", errno);
            if (write(sv[1], "x", 1) < 0) {}  // 不带 fd，让父进程别干等
            _exit(0);
        }
        send_fd(sv[1], fd);
        close(fd);
        char go;
        if (read(sv[1], &go, 1) != 1) _exit(0);
        if (go != 'g') _exit(0);
        loop_getppid(n, MAGIC, EMULATED_RET);
        _exit(0);
    }
    close(sv[1]);
    pin(cpu_b);
    int fd = recv_fd(sv[0]);
    char go = 'g';
    if (fd < 0) {
        waitpid(p, NULL, 0);
        close(sv[0]);
        pin(cpu_a);
        if (!sh->why[0]) fail("没收到通知 fd", 0);
        return -1;
    }
    if (sync_wake && ioctl(fd, SECCOMP_IOCTL_NOTIF_SET_FLAGS, (uint64_t)SECCOMP_USER_NOTIF_FD_SYNC_WAKE_UP) < 0) {
        int e = errno;
        go = 'n';
        if (write(sv[0], &go, 1) < 0) {}
        waitpid(p, NULL, 0);
        close(fd); close(sv[0]);
        pin(cpu_a);
        fail("不支持同步唤醒（要 Linux 6.6+）", e);
        return -1;
    }
    if (write(sv[0], &go, 1) != 1) {}
    long total = n + 100;  // 子进程先做 100 次热身
    struct seccomp_notif req;
    struct seccomp_notif_resp resp;
    // 看门狗：子进程万一中途死掉，RECV 会一直等；连续 5 秒没有进展就被闹钟打断
    struct sigaction sa, old;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_alarm;
    sigaction(SIGALRM, &sa, &old);
    alarm_fired = 0;
    alarm(5);
    for (long i = 0; i < total; i++) {
        if ((i & 1023) == 1023) alarm(5);
        memset(&req, 0, sizeof req);
        if (ioctl(fd, SECCOMP_IOCTL_NOTIF_RECV, &req) < 0) {
            if (errno == EINTR && !alarm_fired) { i--; continue; }
            if (alarm_fired) kill(p, SIGKILL);
            break;
        }
        memset(&resp, 0, sizeof resp);
        resp.id = req.id;
        resp.val = EMULATED_RET;
        if (ioctl(fd, SECCOMP_IOCTL_NOTIF_SEND, &resp) < 0 && errno != ENOENT) break;
    }
    alarm(0);
    sigaction(SIGALRM, &old, NULL);
    close(fd);
    close(sv[0]);
    waitpid(p, NULL, 0);
    pin(cpu_a);
    if (alarm_fired && !sh->why[0]) fail("超时：被拦的进程没有按时完成", 0);
    return alarm_fired ? -1 : sh->ns;
}

// ---------- ptrace ----------

static int get_regs(pid_t p, struct regs *r) {
    struct iovec io = {.iov_base = r, .iov_len = sizeof *r};
    return (int)ptrace(PTRACE_GETREGSET, p, (void *)NT_PRSTATUS, &io);
}
static int set_regs(pid_t p, struct regs *r) {
    struct iovec io = {.iov_base = r, .iov_len = sizeof *r};
    return (int)ptrace(PTRACE_SETREGSET, p, (void *)NT_PRSTATUS, &io);
}

// mode 0 = SYSEMU（拦下不执行），1 = SYSCALL（进出各停一次，旧内核的退路）
static double t_ptrace(long n, int mode) {
    reset_shared();
    pid_t p = fork();
    if (p == 0) {
        pin(cpu_a);
        if (ptrace(PTRACE_TRACEME, 0, 0, 0) < 0) { fail("PTRACE_TRACEME 被拒绝", errno); _exit(0); }
        // 直接用 kill 系统调用停下（glibc 的 raise 停下后还会再做系统调用，SYSEMU 下会被吞掉）
        syscall(__NR_kill, syscall(__NR_getpid), SIGSTOP);
        loop_getppid(n, MAGIC, mode == 0 ? EMULATED_RET : -1);
        syscall(__NR_getuid);  // 告诉跟踪者：测完了
        _exit(0);
    }
    pin(cpu_b);
    int st;
    double result = -1;
    if (waitpid(p, &st, 0) < 0 || !WIFSTOPPED(st)) goto out;
    ptrace(PTRACE_SETOPTIONS, p, 0, (void *)(long)(PTRACE_O_EXITKILL | PTRACE_O_TRACESYSGOOD));
    int req = mode == 0 ? PTRACE_SYSEMU : PTRACE_SYSCALL;
    for (;;) {
        if (ptrace(req, p, 0, 0) < 0) {
            fail(mode == 0 ? "不支持 PTRACE_SYSEMU（arm64 要 Linux 5.3+）" : "PTRACE_SYSCALL 失败", errno);
            break;
        }
        if (waitpid(p, &st, 0) < 0) break;
        if (WIFEXITED(st) || WIFSIGNALED(st)) { p = -1; break; }
        if (!(WIFSTOPPED(st) && WSTOPSIG(st) == (SIGTRAP | 0x80))) continue;
        struct regs r;
        if (get_regs(p, &r) < 0) { fail("读寄存器失败", errno); break; }
        long nr = (long)REG_NR(r);
        if (nr == __NR_getuid) { result = sh->ns; break; }
        if (mode == 0) {
            if (nr != __NR_getppid) {
                snprintf(sh->why, sizeof sh->why, "测试中途出现了意外的系统调用（%ld 号）", nr);
                break;
            }
            REG_RET(r) = EMULATED_RET;
            if (set_regs(p, &r) < 0) { fail("写寄存器失败", errno); break; }
        }  // SYSCALL 模式：进、出各停一次，照常执行，不用改

    }
    if (p > 0) { kill(p, SIGKILL); waitpid(p, NULL, 0); }
out:
    pin(cpu_a);
    if (result < 0 && sh->ns >= 0 && !sh->why[0]) result = sh->ns;
    return result;
}

// ---------- 两个进程之间来回交接（不经过拦截），看交接本身多快 ----------

static double t_pingpong(long n, uint64_t spin_ns) {
    reset_shared();
    pid_t srv = start_server(spin_ns);
    pin(cpu_a);
    for (int i = 0; i < 100; i++) client_call();
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) client_call();
    double ns = (double)(now_ns() - t0) / (double)n;
    stop_server(srv);
    return ns;
}

// ---------- 缺页 ----------

static double t_fault_native(long pages) {
    size_t len = (size_t)pages * (size_t)page_size;
    char *m = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) { fail("mmap 失败", errno); return -1; }
    uint64_t t0 = now_ns();
    for (long i = 0; i < pages; i++) m[i * page_size] = 1;
    double ns = (double)(now_ns() - t0) / (double)pages;
    munmap(m, len);
    return ns;
}

static int memfd(size_t len) {
    int fd = (int)syscall(__NR_memfd_create, "vmbench", MFD_CLOEXEC);
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)len) < 0) { close(fd); return -1; }
    return fd;
}

static double t_fault_memfd(long pages) {
    size_t len = (size_t)pages * (size_t)page_size;
    int fd = memfd(len);
    if (fd < 0) { fail("memfd_create 失败", errno); return -1; }
    char *m = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) { fail("mmap 失败", errno); return -1; }
    uint64_t t0 = now_ns();
    for (long i = 0; i < pages; i++) m[i * page_size] = 1;
    double ns = (double)(now_ns() - t0) / (double)pages;
    munmap(m, len);
    return ns;
}

static void on_segv(int sig, siginfo_t *si, void *ctx) {
    (void)sig; (void)ctx;
    uintptr_t a = (uintptr_t)si->si_addr & ~(uintptr_t)(page_size - 1);
    if (mprotect((void *)a, (size_t)page_size, PROT_READ | PROT_WRITE) < 0) _exit(3);
}

static double t_fault_sigsegv(long pages) {
    size_t len = (size_t)pages * (size_t)page_size;
    char *m = mmap(NULL, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) { fail("mmap 失败", errno); return -1; }
    struct sigaction sa, old;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = on_segv;
    sa.sa_flags = SA_SIGINFO;
    sigaction(SIGSEGV, &sa, &old);
    uint64_t t0 = now_ns();
    for (long i = 0; i < pages; i++) m[i * page_size] = 1;
    double ns = (double)(now_ns() - t0) / (double)pages;
    sigaction(SIGSEGV, &old, NULL);
    munmap(m, len);
    return ns;
}

// 处理线程一直阻塞在 read 上（关 fd 叫不醒它），所以多留一页「停止页」：处理到这一页就退出
struct uffd_ctx { int fd; long served; uint64_t stop_page; };

static void *uffd_thread(void *arg) {
    struct uffd_ctx *c = arg;
    struct uffd_msg msg;
    for (;;) {
        ssize_t r = read(c->fd, &msg, sizeof msg);
        if (r != sizeof msg) return NULL;
        if (msg.event != UFFD_EVENT_PAGEFAULT) continue;
        struct uffdio_zeropage z;
        z.range.start = msg.arg.pagefault.address & ~(uint64_t)(page_size - 1);
        z.range.len = (uint64_t)page_size;
        z.mode = 0;
        ioctl(c->fd, UFFDIO_ZEROPAGE, &z);
        c->served++;
        if (z.range.start == c->stop_page) return NULL;
    }
}

static double t_fault_uffd(long pages) {
    int fd = (int)syscall(__NR_userfaultfd, O_CLOEXEC | UFFD_USER_MODE_ONLY);
    if (fd < 0) fd = (int)syscall(__NR_userfaultfd, O_CLOEXEC);
    if (fd < 0) { fail("不能用 userfaultfd", errno); return -1; }
    struct uffdio_api api = {.api = UFFD_API, .features = 0};
    if (ioctl(fd, UFFDIO_API, &api) < 0) { fail("UFFDIO_API 失败", errno); close(fd); return -1; }
    size_t len = (size_t)(pages + 1) * (size_t)page_size;
    char *m = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) { fail("mmap 失败", errno); close(fd); return -1; }
    struct uffdio_register reg = {.range = {.start = (uintptr_t)m, .len = len}, .mode = UFFDIO_REGISTER_MODE_MISSING};
    if (ioctl(fd, UFFDIO_REGISTER, &reg) < 0) { fail("UFFDIO_REGISTER 失败", errno); munmap(m, len); close(fd); return -1; }
    struct uffd_ctx c = {.fd = fd, .stop_page = (uintptr_t)m + (uint64_t)pages * (uint64_t)page_size};
    pthread_t th;
    pthread_create(&th, NULL, uffd_thread, &c);
    volatile char sink = 0;
    uint64_t t0 = now_ns();
    for (long i = 0; i < pages; i++) sink += m[i * page_size];  // 读缺页 → 处理线程填零页
    double ns = (double)(now_ns() - t0) / (double)pages;
    sink += m[pages * page_size];  // 停止页
    (void)sink;
    pthread_join(th, NULL);
    struct uffdio_range rg = {.start = (uintptr_t)m, .len = len};
    ioctl(fd, UFFDIO_UNREGISTER, &rg);
    munmap(m, len);
    close(fd);
    return ns;
}

// ---------- 映射 ----------

static double t_mmap_munmap(long n) {
    size_t len = 4 * (size_t)page_size;
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) {
        void *m = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (m == MAP_FAILED) { fail("mmap 失败", errno); return -1; }
        munmap(m, len);
    }
    return (double)(now_ns() - t0) / (double)n;
}

static double t_mprotect(long n) {
    size_t len = 4 * (size_t)page_size;
    char *m = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) { fail("mmap 失败", errno); return -1; }
    for (size_t i = 0; i < len; i += (size_t)page_size) m[i] = 1;
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) mprotect(m, len, (i & 1) ? PROT_READ | PROT_WRITE : PROT_READ);
    double ns = (double)(now_ns() - t0) / (double)n;
    munmap(m, len);
    return ns;
}

// 用户态内核管理虚拟机内存的办法：把一块共享内存（memfd）的某一页映射到固定地址上
static double t_mmap_fixed(long n) {
    size_t slots = 64;
    int fd = memfd(slots * (size_t)page_size);
    if (fd < 0) { fail("memfd_create 失败", errno); return -1; }
    char *win = mmap(NULL, (size_t)page_size, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (win == MAP_FAILED) { fail("mmap 失败", errno); close(fd); return -1; }
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) {
        off_t off = (off_t)((size_t)(i % (long)slots) * (size_t)page_size);
        if (mmap(win, (size_t)page_size, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, off) == MAP_FAILED) {
            fail("MAP_FIXED 失败", errno);
            close(fd);
            return -1;
        }
    }
    double ns = (double)(now_ns() - t0) / (double)n;
    munmap(win, (size_t)page_size);
    close(fd);
    return ns;
}

// ---------- 进程：fork、fork+exec（安卓启动时 zygote 要分出大量进程） ----------

static char self_exe[512];

static double t_fork(long n) {
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) {
        pid_t p = fork();
        if (p < 0) { fail("fork 失败", errno); return -1; }
        if (p == 0) _exit(0);
        waitpid(p, NULL, 0);
    }
    return (double)(now_ns() - t0) / (double)n;
}

static double t_forkexec(long n) {
    if (!self_exe[0]) { fail("找不到自己的路径", 0); return -1; }
    char *argv[] = {self_exe, "--noop", NULL};
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) {
        pid_t p = fork();
        if (p < 0) { fail("fork 失败", errno); return -1; }
        if (p == 0) { execv(self_exe, argv); _exit(127); }
        int st;
        waitpid(p, &st, 0);
        if (!WIFEXITED(st) || WEXITSTATUS(st) != 0) { fail("exec 失败", 0); return -1; }
    }
    return (double)(now_ns() - t0) / (double)n;
}

// ---------- 纯计算（校验用：各轮应几乎一样，差得多说明手机在降频，这次数据不可信） ----------

static double t_compute(long n) {
    volatile uint64_t seed = 1;
    uint64_t x = seed;
    uint64_t t0 = now_ns();
    for (long i = 0; i < n; i++) x = x * 6364136223846793005ull + 1442695040888963407ull;
    double ns = (double)(now_ns() - t0) / (double)n;
    seed = x;
    return ns;
}

// ---------- 测试表 ----------

static double w_compute(long n) { reset_shared(); return t_compute(n); }
static double w_native(long n) { return run_child(c_native, n); }
static double w_filter_allow(long n) { return run_child(c_filter_allow, n); }
static double w_trap(long n) { return run_child(c_trap, n); }
static double w_trap_handoff_futex(long n) { return run_child(c_trap_handoff_futex, n); }
static double w_trap_handoff_hybrid(long n) { return run_child(c_trap_handoff_hybrid, n); }
static double w_notif(long n) { return t_user_notif(n, 0); }
static double w_notif_sync(long n) { return t_user_notif(n, 1); }
static double w_sysemu(long n) { return t_ptrace(n, 0); }
static double w_ptrace_syscall(long n) { return t_ptrace(n, 1); }
static double w_pp_futex(long n) { return t_pingpong(n, 0); }
static double w_pp_hybrid(long n) { return t_pingpong(n, SPIN_HYBRID_NS); }
static double w_pp_spin(long n) { return t_pingpong(n, SPIN_FOREVER_NS); }
static double w_fault_native(long n) { reset_shared(); return t_fault_native(n); }
static double w_fault_memfd(long n) { reset_shared(); return t_fault_memfd(n); }
static double w_fault_sigsegv(long n) { reset_shared(); return t_fault_sigsegv(n); }
static double w_fault_uffd(long n) { reset_shared(); return t_fault_uffd(n); }
static double w_mmap(long n) { reset_shared(); return t_mmap_munmap(n); }
static double w_mprotect(long n) { reset_shared(); return t_mprotect(n); }
static double w_mmap_fixed(long n) { reset_shared(); return t_mmap_fixed(n); }
static double w_fork(long n) { reset_shared(); return t_fork(n); }
static double w_forkexec(long n) { reset_shared(); return t_forkexec(n); }

struct test {
    int needs_2cpu;  // 忙等类：只有一个 CPU 时（比如在 UML 虚拟机里）没有意义，跳过
    const char *key;
    const char *name;
    double (*fn)(long);
    long n;
    const char *note;
    double v[32];
    int ok;
    char why[160];
};

static struct test tests[] = {
    {0, "compute", "纯计算（校验）", w_compute, 5000000, "每次一步乘加；各轮应几乎一样"},
    {0, "syscall", "系统调用·原生", w_native, 200000, "getppid，手机本身的速度，作为基准"},
    {0, "filter_allow", "系统调用·过滤器放行", w_filter_allow, 200000, "装了 seccomp 过滤器但这个调用不拦"},
    {0, "seccomp_trap", "seccomp 陷入", w_trap, 50000, "拦下 → 本进程信号处理 → 返回"},
    {0, "trap_futex", "陷入+交给内核进程·睡眠唤醒", w_trap_handoff_futex, 20000, "完整路径：拦下→交给另一个进程→等回话"},
    {1, "trap_hybrid", "陷入+交给内核进程·先忙等", w_trap_handoff_hybrid, 20000, "同上，等的时候先忙等 50 µs 再睡"},
    {0, "user_notif", "seccomp 通知", w_notif, 20000, "内核把调用转给监管进程（5.0+）"},
    {0, "user_notif_sync", "seccomp 通知·同步唤醒", w_notif_sync, 20000, "同上，加同步唤醒标志（6.6+）"},
    {0, "ptrace_sysemu", "ptrace 拦截", w_sysemu, 10000, "PTRACE_SYSEMU，UML 的老办法（5.3+）"},
    {0, "ptrace_syscall", "ptrace 进出各停一次", w_ptrace_syscall, 10000, "旧内核没有 SYSEMU 时的退路"},
    {0, "pp_futex", "进程交接·睡眠唤醒", w_pp_futex, 20000, "两个进程来回一次，futex"},
    {1, "pp_hybrid", "进程交接·先忙等", w_pp_hybrid, 50000, "先忙等 50 µs 再睡"},
    {1, "pp_spin", "进程交接·纯忙等", w_pp_spin, 100000, "两个核都一直转，最快但费电"},
    {0, "fault_native", "缺页·原生", w_fault_native, 4096, "新内存第一次写，每页"},
    {0, "fault_memfd", "缺页·共享内存", w_fault_memfd, 4096, "memfd 共享映射第一次写，每页"},
    {0, "fault_sigsegv", "缺页·信号处理", w_fault_sigsegv, 4096, "无权限页 → SIGSEGV → mprotect，每页"},
    {0, "fault_uffd", "缺页·userfaultfd", w_fault_uffd, 4096, "另一个线程填页，每页"},
    {0, "mmap", "mmap+munmap", w_mmap, 20000, "4 页"},
    {0, "mprotect", "mprotect", w_mprotect, 50000, "4 页，改一次权限"},
    {0, "mmap_fixed", "固定地址映射共享页", w_mmap_fixed, 50000, "虚拟机内存换页的基本动作"},
    {0, "fork", "fork+退出", w_fork, 1000, "分出一个进程，等它退出"},
    {0, "forkexec", "fork+exec+退出", w_forkexec, 400, "分出进程并运行一个新程序"},
};
#define NTESTS (int)(sizeof tests / sizeof tests[0])

static int cmp_double(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return x < y ? -1 : x > y;
}

static double median(const double *v, int n) {
    double t[32];
    memcpy(t, v, sizeof(double) * (size_t)n);
    qsort(t, (size_t)n, sizeof(double), cmp_double);
    return n % 2 ? t[n / 2] : (t[n / 2 - 1] + t[n / 2]) / 2;
}

static double minimum(const double *v, int n) {
    double m = v[0];
    for (int i = 1; i < n; i++) if (v[i] < m) m = v[i];
    return m;
}

static double maximum(const double *v, int n) {
    double m = v[0];
    for (int i = 1; i < n; i++) if (v[i] > m) m = v[i];
    return m;
}

// 按显示宽度补空格（汉字占两格），让表格对齐
static void put_cell(const char *s, int width, int right) {
    int w = 0;
    for (const unsigned char *p = (const unsigned char *)s; *p;) {
        unsigned cp;
        int len;
        if (*p < 0x80) { cp = *p; len = 1; }
        else if ((*p & 0xe0) == 0xc0) { cp = *p & 0x1f; len = 2; }
        else if ((*p & 0xf0) == 0xe0) { cp = *p & 0x0f; len = 3; }
        else { cp = *p & 0x07; len = 4; }
        for (int i = 1; i < len && p[i]; i++) cp = (cp << 6) | (p[i] & 0x3f);
        w += cp >= 0x1100 ? 2 : 1;
        p += len;
    }
    int pad = width > w ? width - w : 0;
    if (right) printf("%*s%s", pad, "", s);
    else printf("%s%*s", s, pad, "");
}

static void fmt_ns(char *out, size_t sz, double ns) {
    if (ns < 1000) snprintf(out, sz, "%.1f ns", ns);
    else if (ns < 1e6) snprintf(out, sz, "%.2f µs", ns / 1000);
    else snprintf(out, sz, "%.2f ms", ns / 1e6);
}

static struct test *find(const char *key) {
    for (int i = 0; i < NTESTS; i++) if (!strcmp(tests[i].key, key)) return &tests[i];
    return NULL;
}

// ---------- 设备和内核环境 ----------

static void prop(const char *k, char *out) {
    out[0] = 0;
#ifdef __ANDROID__
    __system_property_get(k, out);
#else
    (void)k;
#endif
}

static void grep_line(const char *path, const char *prefix, char *out, size_t sz) {
    out[0] = 0;
    FILE *f = fopen(path, "r");
    if (!f) return;
    char line[256];
    while (fgets(line, sizeof line, f)) {
        if (!strncmp(line, prefix, strlen(prefix))) {
            char *v = line + strlen(prefix);
            while (*v == ' ' || *v == '\t') v++;
            v[strcspn(v, "\n")] = 0;
            snprintf(out, sz, "%s", v);
            break;
        }
    }
    fclose(f);
}

static const char *yesno_errno(int ok, int e, char *buf, size_t sz) {
    if (ok) return "可以";
    snprintf(buf, sz, "不行（%s）", strerror(e));
    return buf;
}

static void print_env(void) {
    struct utsname u;
    uname(&u);
    char model[PROP_VALUE_MAX_COMPAT], brand[PROP_VALUE_MAX_COMPAT], rel[PROP_VALUE_MAX_COMPAT], sdk[PROP_VALUE_MAX_COMPAT],
        soc[PROP_VALUE_MAX_COMPAT], abi[PROP_VALUE_MAX_COMPAT];
    prop("ro.product.model", model);
    prop("ro.product.manufacturer", brand);
    prop("ro.build.version.release", rel);
    prop("ro.build.version.sdk", sdk);
    prop("ro.soc.model", soc);
    prop("ro.product.cpu.abi", abi);
    if (model[0]) printf("手机：%s %s（%s）  Android %s（API %s）\n", brand, model, soc[0] ? soc : "未知芯片", rel, sdk);
    printf("内核：%s %s  %s\n", u.release, u.machine, u.version);
    printf("页大小：%ld 字节  CPU：%ld 个  测试用核：%d（%ld MHz）+ %d（%ld MHz）\n", page_size,
           sysconf(_SC_NPROCESSORS_CONF), cpu_a, cpu_a_khz / 1000, cpu_b, cpu_b_khz / 1000);

    char buf[128], eb[96];
    grep_line("/proc/self/status", "Seccomp:", buf, sizeof buf);
    printf("本进程 seccomp 模式：%s（2 = 已有过滤器，安卓 App 都是 2）\n", buf[0] ? buf : "未知");
    long yama = read_long("/proc/sys/kernel/yama/ptrace_scope");
    printf("ptrace_scope：%ld\n", yama);
    long uffd = read_long("/proc/sys/vm/unprivileged_userfaultfd");
    printf("unprivileged_userfaultfd：%ld\n", uffd);

#if defined(__aarch64__)
    unsigned long hw = getauxval(AT_HWCAP), hw2 = getauxval(AT_HWCAP2);
    printf("CPU 特性：%s%s%s%s\n", (hw & (1UL << 30)) ? "PAC " : "", (hw & (1UL << 22)) ? "SVE " : "",
           (hw2 & (1UL << 18)) ? "MTE " : "", (hw & (1UL << 8)) ? "LSE原子 " : "");
#endif

    struct stat st;
    int has = stat("/dev/kvm", &st) == 0;
    int kfd = open("/dev/kvm", O_RDWR | O_CLOEXEC);
    int ke = errno;
    if (kfd >= 0) close(kfd);
    printf("/dev/kvm：%s，%s\n", has ? "存在" : "不存在", has ? yesno_errno(kfd >= 0, ke, eb, sizeof eb) : "—");

    int mfd = (int)syscall(__NR_memfd_create, "probe", MFD_CLOEXEC);
    int me = errno;
    if (mfd >= 0) close(mfd);
    printf("memfd_create：%s\n", yesno_errno(mfd >= 0, me, eb, sizeof eb));

    // 无特权用户命名空间（安卓 App 一般不行）
    pid_t p = fork();
    if (p == 0) _exit(unshare(CLONE_NEWUSER) == 0 ? 0 : (errno & 0x7f));
    int s = 0;
    waitpid(p, &s, 0);
    int ue = WIFEXITED(s) ? WEXITSTATUS(s) : -1;
    printf("用户命名空间：%s\n", yesno_errno(ue == 0, ue, eb, sizeof eb));
}

static int verbose, quick;

int main(int argc, char **argv) {
    if (argc > 1 && !strcmp(argv[1], "--noop")) return 0;  // fork+exec 测试里被执行的「新程序」
    // --run-pinned 程序 参数…：绑定到频率最高的两个核后运行别的程序（App 用它启动虚拟机内核；
    // 不绑的话虚拟机进程会被调度到低频核上、频率也升不上去，测出来忽快忽慢）
    if (argc > 2 && !strcmp(argv[1], "--run-pinned")) {
        pick_cpus();
        cpu_set_t set;
        CPU_ZERO(&set);
        CPU_SET(cpu_a, &set);
        CPU_SET(cpu_b, &set);
        if (sched_setaffinity(0, sizeof set, &set) == 0)
            printf("虚拟机绑定到核 %d（%ld MHz）和 %d（%ld MHz）\n", cpu_a, cpu_a_khz / 1000, cpu_b, cpu_b_khz / 1000);
        else
            printf("绑核失败：%s（继续，不绑核）\n", strerror(errno));
        fflush(stdout);
        execv(argv[2], argv + 2);
        printf("启动失败：%s\n", strerror(errno));
        return 127;
    }
    ssize_t len = readlink("/proc/self/exe", self_exe, sizeof self_exe - 1);
    if (len > 0) self_exe[len] = 0;
    int rounds = 7;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-v")) verbose = 1;
        else if (!strcmp(argv[i], "-q")) quick = 1;
        else rounds = atoi(argv[i]);
    }
    if (rounds < 1) rounds = 1;
    if (rounds > 32) rounds = 32;
    setvbuf(stdout, NULL, _IOLBF, 0);
    page_size = sysconf(_SC_PAGESIZE);
    sh = mmap(NULL, sizeof *sh, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (sh == MAP_FAILED) { perror("mmap"); return 1; }
    signal(SIGPIPE, SIG_IGN);
    pick_cpus();
    pin(cpu_a);

    printf("== vmbench 3：用户态内核方案的机制测试（%s） ==\n", ARCH_NAME);
    print_env();
    printf("\n预热中……\n");
    spin_for_ms(400);

    for (int r = 0; r < rounds; r++) {
        printf("第 %d/%d 轮\n", r + 1, rounds);
        for (int i = 0; i < NTESTS; i++) {
            struct test *t = &tests[i];
            if (verbose) fprintf(stderr, "  %s…\n", t->key);
            if (t->needs_2cpu && sysconf(_SC_NPROCESSORS_ONLN) < 2) {
                snprintf(t->why, sizeof t->why, "只有 1 个 CPU，忙等没有意义，跳过");
                continue;
            }
            long n = quick ? (t->n / 20 > 50 ? t->n / 20 : 50) : t->n;
            double v = t->fn(n);
            if (v >= 0) {
                t->v[t->ok++] = v;
            } else if (!t->why[0]) {
                if (sh->err) snprintf(t->why, sizeof t->why, "%s：%s", sh->why[0] ? sh->why : "失败", strerror(sh->err));
                else snprintf(t->why, sizeof t->why, "%s", sh->why[0] ? sh->why : "失败");
            }
        }
    }

    printf("\n");
    put_cell("项目", 30, 0); put_cell("中位数", 11, 1); put_cell("最快", 11, 1); printf("  说明\n");
    for (int i = 0; i < NTESTS; i++) {
        struct test *t = &tests[i];
        char a[32] = "-", b[32] = "-";
        if (t->ok) {
            fmt_ns(a, sizeof a, median(t->v, t->ok));
            fmt_ns(b, sizeof b, minimum(t->v, t->ok));
        }
        put_cell(t->name, 30, 0); put_cell(a, 11, 1); put_cell(b, 11, 1);
        printf("  %s\n", t->ok ? t->note : t->why);
    }

    struct test *c = find("compute");
    if (c->ok > 1) {
        double m = median(c->v, c->ok);
        double jitter = (maximum(c->v, c->ok) - minimum(c->v, c->ok)) / m * 100;
        printf("\n校验：纯计算各轮相差 %.1f%%%s\n", jitter,
               jitter > 8 ? "（超过 8%，手机在这次运行中升降频了，数据仅供参考，建议插电、冷却后重测）" : "（稳定，数据可信）");
    }

    struct test *nat = find("syscall");
    const char *paths[] = {"trap_hybrid", "trap_futex", "user_notif_sync", "user_notif", "ptrace_sysemu"};
    if (nat->ok) {
        double base = median(nat->v, nat->ok);
        printf("\n虚拟机里一次系统调用的额外代价（相对原生 %.0f ns）：\n", base);
        for (size_t i = 0; i < sizeof paths / sizeof paths[0]; i++) {
            struct test *t = find(paths[i]);
            if (!t->ok) continue;
            double m = median(t->v, t->ok);
            char a[32];
            fmt_ns(a, sizeof a, m);
            printf("  ");
            put_cell(t->name, 30, 0); put_cell(a, 11, 1);
            printf("  约原生的 %.0f 倍\n", m / base);
        }
    }

    printf("\nTSV\tkey\tmedian_ns\tmin_ns\tmax_ns\trounds\terror\n");
    for (int i = 0; i < NTESTS; i++) {
        struct test *t = &tests[i];
        if (t->ok)
            printf("TSV\t%s\t%.2f\t%.2f\t%.2f\t%d\t\n", t->key, median(t->v, t->ok), minimum(t->v, t->ok),
                   maximum(t->v, t->ok), t->ok);
        else
            printf("TSV\t%s\t\t\t\t0\t%s\n", t->key, t->why);
    }
    printf("== 结束 ==\n");
    return 0;
}
