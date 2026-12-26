// kperf：手机上的「性能探针」。不开虚拟机，直接在 App 里量几件决定内核下一步怎么改的事（E2–E9，见各节开头的注释）。
//
// 用法：kperf <目录> [--only=e7,e5,…] [--budget=秒] [--up=App 已经开了几秒] [--few] [--quick] [--tied]
//   目录：App 自己的目录，E2 在里面写一个 64 MB 的临时文件（一建好就删掉名字，程序怎么死都不会留下）
//   --only：做哪几个、按什么顺序（同一个可以写几遍）；--budget：全部加起来最多多久，剩下的时间不够就跳过后面的
//   --few：同时开着的进程少一点（安卓默认只许 32 个子进程）；--quick：每项都短，电脑上检查用；--tied：标准输入关了就停
//   虚拟机开着时另有一种：kperf <目录> --only=e9vm --exe=<虚拟机内核的路径> [--secs=300]
//
// 输出每行以 kperf-probe: 开头，后面是「实验名 键=值 …」，只有 ASCII。App 里的 KPerf.java 认这些键，改名要一起改。
// 每个实验在自己的进程组里跑：崩了、超时了、手机不让用某个系统调用（SIGSYS），都只丢这一个，后面的照常。
// 只动自己的内存、文件、进程和线程；读几个 /proc、/sys 里的数，读不到就写 errno。不改手机的设置。
// 安卓（bionic，API 29 起）和普通 Linux（glibc）都能编；arm64 和 x86_64 都能跑。电脑上的数只能看程序对不对，不能当手机的数。

#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <linux/userfaultfd.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define VER 1
#define PG 4096UL
#define MB (1UL << 20)
#define HUGE (2 * MB)
#define MAXCPU 64
#define MAXTHR 8

#ifndef MADV_POPULATE_WRITE
#define MADV_POPULATE_WRITE 23
#endif
#ifndef MADV_COLLAPSE
#define MADV_COLLAPSE 25
#endif
#ifndef UFFD_USER_MODE_ONLY
#define UFFD_USER_MODE_ONLY 1
#endif

#if defined(__aarch64__)
#define ARCH "arm64"
static inline void relax(void) { __asm__ volatile("yield" ::: "memory"); }
#elif defined(__x86_64__)
#define ARCH "x86_64"
static inline void relax(void) { __asm__ volatile("" ::: "memory"); }  // pause 在电脑上一次就要几十纳秒，2000 次就不是「看一眼」了
#else
#error "只支持 arm64 和 x86_64"
#endif

static int quick, few;
static const char *dir = ".", *vm_exe;
static int vm_secs = 300;
static double app_up = -1;      // 开始时 App 已经开了几秒；-1 = 不知道
static uint64_t t_main;         // 本程序开始的时刻
static char cur[8] = "main";    // 正在做的实验，行首用

static inline uint64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

// 一行一次 write：几个进程一起写也不会串行
static void say(const char *fmt, ...) {
    char b[700];
    int n = snprintf(b, sizeof b, "kperf-probe: %s ", cur);
    va_list ap;
    va_start(ap, fmt);
    int k = vsnprintf(b + n, sizeof b - (size_t)n - 1, fmt, ap);
    va_end(ap);
    if (k < 0) return;
    n += k;
    if (n > (int)sizeof b - 2) n = (int)sizeof b - 2;
    b[n++] = '\n';
    if (write(1, b, (size_t)n) < 0) _exit(3);  // 没人看了
}

static int cmp_d(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return x < y ? -1 : x > y;
}
static double med(double *v, int n) {
    if (n <= 0) return -1;
    qsort(v, (size_t)n, sizeof *v, cmp_d);
    return n & 1 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
}

static long read_long(const char *path) {
    char b[32];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -errno;
    ssize_t n = read(fd, b, sizeof b - 1);
    int e = errno;
    close(fd);
    if (n <= 0) return n < 0 ? -e : -ENODATA;
    b[n] = 0;
    return atol(b);
}

// 第一行，去掉控制字符和空格；读不到是 "?errno"
static void read_word(const char *path, char *out, size_t sz) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n = fd < 0 ? -1 : read(fd, out, sz - 1);
    if (n < 0) {
        snprintf(out, sz, "?%d", errno);
    } else {
        out[n] = 0;
        out[strcspn(out, "\n")] = 0;
        for (char *p = out; *p; p++)
            if (*p <= ' ' || *p > '~') *p = '_';
    }
    if (fd >= 0) close(fd);
}

static long meminfo_mb(const char *key) {
    FILE *f = fopen("/proc/meminfo", "r");
    char l[128];
    long v = -1;
    size_t k = strlen(key);
    while (f && fgets(l, sizeof l, f))
        if (!strncmp(l, key, k) && l[k] == ':') v = atol(l + k + 1) / 1024;
    if (f) fclose(f);
    return v;
}

// ---------- 核 ----------

static int acpu[MAXCPU], ncpu;       // 允许用的核
static long hw_khz[MAXCPU];          // 每个核的硬件上限，下标是核号
static int fast_cpu, slow_cpu;

static long freq(int cpu, const char *what) {
    char p[96];
    snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%d/cpufreq/%s", cpu, what);
    return read_long(p);
}

static void find_cpus(void) {
    cpu_set_t s;
    CPU_ZERO(&s);
    sched_getaffinity(0, sizeof s, &s);
    for (int i = 0; i < MAXCPU; i++)
        if (CPU_ISSET(i, &s)) {
            acpu[ncpu++] = i;
            hw_khz[i] = freq(i, "cpuinfo_max_freq");
            if (hw_khz[i] < 0) hw_khz[i] = 0;
        }
    if (!ncpu) acpu[ncpu++] = 0;
    fast_cpu = slow_cpu = acpu[0];
    for (int i = 1; i < ncpu; i++) {
        if (hw_khz[acpu[i]] > hw_khz[fast_cpu]) fast_cpu = acpu[i];
        if (hw_khz[acpu[i]] < hw_khz[slow_cpu]) slow_cpu = acpu[i];
    }
}

static int set_cpu(pid_t p, int cpu) {
    cpu_set_t s;
    CPU_ZERO(&s);
    CPU_SET(cpu, &s);
    return sched_setaffinity(p, sizeof s, &s) ? errno : 0;
}

static void all_cpus(void) {
    cpu_set_t s;
    CPU_ZERO(&s);
    for (int i = 0; i < ncpu; i++) CPU_SET(acpu[i], &s);
    sched_setaffinity(0, sizeof s, &s);
}

// ---------- 进程和线程 ----------

// 父进程一没，自己也没：主程序被 App 杀掉时不会留下还在转的
static pid_t spawn(void) {
    pid_t me = getpid(), p = fork();
    if (p == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() != me) _exit(0);
    }
    return p;
}

static uint32_t go_in, go_flag;
static uint64_t t_ns[MAXTHR];
struct thr { int i; void (*fn)(int); };

static void *thr_main(void *a) {
    struct thr *t = a;
    __atomic_add_fetch(&go_in, 1, __ATOMIC_SEQ_CST);
    while (!__atomic_load_n(&go_flag, __ATOMIC_ACQUIRE)) sched_yield();
    t->fn(t->i);
    return NULL;
}

// n 个线程同时开始做 fn，都做完才回来；返回从开始到全做完多少纳秒，0 = 线程建不起来
static uint64_t par(int n, void (*fn)(int)) {
    pthread_t th[MAXTHR];
    struct thr a[MAXTHR];
    int up = 0;
    go_in = go_flag = 0;
    memset(t_ns, 0, sizeof t_ns);
    for (; up < n; up++) {
        a[up] = (struct thr){up, fn};
        if (pthread_create(&th[up], NULL, thr_main, &a[up])) break;
    }
    while (__atomic_load_n(&go_in, __ATOMIC_SEQ_CST) < (uint32_t)up) sched_yield();
    uint64_t t = now_ns();
    __atomic_store_n(&go_flag, 1, __ATOMIC_RELEASE);
    for (int i = 0; i < up; i++) pthread_join(th[i], NULL);
    return up == n ? now_ns() - t : 0;
}

static double thr_avg(int n) {
    double s = 0;
    for (int i = 0; i < n; i++) s += (double)t_ns[i];
    return s / n;
}

static void *shared(size_t n) {
    void *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) {
        say("err=mmap errno=%d", errno);
        _exit(4);
    }
    return p;
}

static long fut(uint32_t *a, int op, uint32_t v) { return syscall(__NR_futex, a, op, v, NULL, NULL, 0); }

static int memfd(const char *name, size_t len) {
    int fd = (int)syscall(__NR_memfd_create, name, 1U /* MFD_CLOEXEC */);
    if (fd >= 0 && ftruncate(fd, (off_t)len)) {
        close(fd);
        fd = -1;
    }
    return fd;
}

static uint32_t rnd_s = 0x2545f491;
static uint32_t rnd(void) {
    rnd_s ^= rnd_s << 13;
    rnd_s ^= rnd_s >> 17;
    rnd_s ^= rnd_s << 5;
    return rnd_s;
}
static void shuffle(uint32_t *v, uint32_t n) {
    for (uint32_t i = 0; i < n; i++) v[i] = i;
    for (uint32_t i = n - 1; i; i--) {
        uint32_t j = rnd() % (i + 1), t = v[i];
        v[i] = v[j];
        v[j] = t;
    }
}

// ---------- E2、E3 共用：假的「客户机内存」（memfd）、它的线性映射、客户机地址 ----------

#define GPAGES 16384UL            // 64 MB
static char *lin, *g;             // 线性映射；客户机地址（2 MB 对齐）
static int mfd = -1, ufd = -1, gprot;
static uint32_t *perm;            // 客户机第 i 页在 memfd 的哪一页（打散了的）
static uint32_t *perm32;          // 同上，每 32 页一块
static uint8_t *scat;             // 三成散页
enum { M_READ, M_ONE, M_BLK, M_HOLE, M_UF1, M_UF16, M_UZ, M_MIX, M_KEEP };
static volatile int fmode;
static size_t fblk = 16;          // 一次给几页，2 的幂
static int fpop;                  // 映射完让宿主马上填好页表；M_BLK 里还表示线性映射那边也要先填
static volatile sig_atomic_t fault_err;
static __thread volatile unsigned long sigs;  // 信号处理函数会改，不加 volatile 编译器会以为没变

static void blank(void) {  // 客户机地址全部回到「没有映射」
    mmap(g, GPAGES * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED, -1, 0);
}

static int uf_continue(char *a, size_t n) {
    struct uffdio_continue c = {.range = {(uintptr_t)a, n * PG}};
    if (!ioctl(ufd, UFFDIO_CONTINUE, &c) || errno == EEXIST) return 0;
    return errno;
}

// 窗口里从文件的洞要 n 页零页
static int uf_zero(char *a, size_t n) {
    struct uffdio_zeropage z = {.range = {(uintptr_t)a, n * PG}};
    if (!ioctl(ufd, UFFDIO_ZEROPAGE, &z) || errno == EEXIST) return 0;
    return errno;
}

static void on_fault(int sig, siginfo_t *si, void *uc) {
    (void)uc;
    char *a = (char *)((uintptr_t)si->si_addr & ~(PG - 1));
    if (!g || a < g || a >= g + GPAGES * PG) {  // 不是我们等着的：照常崩，外面会写 signal=
        signal(sig, SIG_DFL);
        return;
    }
    size_t i = (size_t)(a - g) / PG, n = fblk, b = i & ~(n - 1);
    int e = errno;
    char *b_a = g + b * PG;
    sigs++;
    int m = fmode;
    if (m == M_MIX) m = scat[i] ? M_ONE : M_UF1;
    void *r = NULL;
    int bad = 0;
    switch (m) {
    case M_READ:  // 文件页：内容早就有，不用清
        r = mmap(a, PG, gprot, MAP_SHARED | MAP_FIXED, mfd, (off_t)(perm[i] * PG));
        break;
    case M_ONE:  // 现在的做法：经线性映射清零，再映射这一页
        memset(lin + perm[i] * PG, 0, PG);
        r = mmap(a, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, mfd, (off_t)(perm[i] * PG));
        break;
    case M_BLK: {  // v160 的连续流：伙伴系统的一整块，经线性映射清零，一次映射、一次填好
        off_t o = (off_t)(perm32[b / 32] * 32 * PG);
        if (fpop) madvise(lin + o, n * PG, MADV_POPULATE_WRITE);
        memset(lin + o, 0, n * PG);
        r = mmap(b_a, n * PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, mfd, o);
        if (r != MAP_FAILED) madvise(b_a, n * PG, MADV_POPULATE_WRITE);
        break;
    }
    case M_HOLE:  // 稀疏帧：文件里还是洞，不用清零；第几页就在文件的第几页，所以段合得到一起
        r = mmap(b_a, n * PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, mfd, (off_t)(b * PG));
        if (r != MAP_FAILED && fpop) madvise(b_a, n * PG, MADV_POPULATE_WRITE);
        break;
    case M_KEEP:  // 只填页表，内容不动
        bad = uf_continue(a, 1);
        break;
    case M_UF1:
        memset(lin + i * PG, 0, PG);
        bad = uf_continue(a, 1);
        break;
    case M_UF16:
        memset(lin + b * PG, 0, n * PG);
        bad = uf_continue(b_a, n);
        break;
    case M_UZ:
        bad = uf_zero(b_a, n);
        break;
    }
    if (r == MAP_FAILED) bad = errno;
    if (bad) {
        fault_err = bad;
        signal(sig, SIG_DFL);  // 再碰就崩，不会原地转圈；原因先记下来
        say("err=fault mode=%d errno=%d", m, bad);
    }
    errno = e;
}

static void catch_faults(void) {
    struct sigaction s;
    memset(&s, 0, sizeof s);
    s.sa_sigaction = on_fault;
    s.sa_flags = SA_SIGINFO;
    sigaction(SIGSEGV, &s, NULL);
    sigaction(SIGBUS, &s, NULL);
}

static int guest_setup(void) {
    mfd = memfd("kperf", GPAGES * PG);
    if (mfd < 0) {
        say("err=memfd errno=%d", errno);
        return -1;
    }
    lin = mmap(NULL, GPAGES * PG, PROT_READ | PROT_WRITE, MAP_SHARED, mfd, 0);
    char *r = mmap(NULL, GPAGES * PG + HUGE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    perm = malloc(GPAGES * 4);
    perm32 = malloc(GPAGES / 32 * 4);
    scat = malloc(GPAGES);
    if (lin == MAP_FAILED || r == MAP_FAILED || !perm || !perm32 || !scat) {
        say("err=setup errno=%d", errno);
        return -1;
    }
    g = (char *)(((uintptr_t)r + HUGE - 1) & ~(HUGE - 1));
    memset(lin, 1, GPAGES * PG);
    shuffle(perm, GPAGES);
    shuffle(perm32, GPAGES / 32);
    for (size_t i = 0; i < GPAGES; i++) scat[i] = rnd() % 10 < 3;
    catch_faults();
    return 0;
}

// ---------- E2：只读文件由宿主直接映射 ----------
// App 私有目录里的文件能不能映射成可执行；每页多少钱（和现在「散页逐页映射」比）；4 个线程；不在内存里时读一页要多久

#define E2_MAGIC 0x6b706572665f3032ull
static uint32_t *order;       // 要碰的页，打散
static uint32_t e2_touch;     // 一共碰多少页
static int e2_nt;
static char *e2_base;
static uint32_t e2_bad;

static void e2_walk(int t) {
    uint32_t a = e2_touch / (uint32_t)e2_nt * (uint32_t)t, b = a + e2_touch / (uint32_t)e2_nt, bad = 0;
    uint64_t t0 = now_ns();
    for (uint32_t k = a; k < b; k++) {
        uint32_t i = order[k];
        // 直接映射的文件页内容就是第 i 页；散页的在 perm[i]
        uint64_t want = (e2_base == g ? perm[i] : i) ^ E2_MAGIC;
        bad += *(volatile uint64_t *)(e2_base + i * PG) != want;
    }
    t_ns[t] = now_ns() - t0;
    if (bad) __atomic_add_fetch(&e2_bad, bad, __ATOMIC_RELAXED);
}

static void e2_page(char *p, uint32_t i) {
    memset(p, 0, 256);
    for (size_t k = 256; k < PG; k += 4) *(uint32_t *)(p + k) = rnd();  // 压不动的内容，省得存储骗人
    *(uint64_t *)p = i ^ E2_MAGIC;
#if defined(__aarch64__)
    ((uint32_t *)p)[16] = 0x52800000u | ((i & 0xffff) << 5);  // mov w0, #i
    ((uint32_t *)p)[17] = 0xd65f03c0u;                          // ret
#else
    p[64] = (char)0xb8;  // mov eax, i
    uint32_t v = i & 0xffff;
    memcpy(p + 65, &v, 4);
    p[69] = (char)0xc3;  // ret
#endif
}

// 在单独的进程里跳进去执行：厂商要是不许，只死它自己
static void e2_exec(char *m, const char *how) {
    fflush(NULL);
    pid_t p = spawn();
    if (p == 0) {
        signal(SIGSEGV, SIG_DFL);
        signal(SIGBUS, SIG_DFL);
        int bad = 0;
        for (uint32_t k = 0; k < 256; k++) {
            uint32_t i = order[k];
            int (*fn)(void) = (int (*)(void))(uintptr_t)(m + i * PG + 64);
            bad += fn() != (int)(i & 0xffff);
        }
        _exit(bad ? 1 : 0);
    }
    int st = 0;
    if (p > 0) waitpid(p, &st, 0);
    if (p < 0) say("exec=%s run=nofork errno=%d", how, errno);
    else if (WIFSIGNALED(st)) say("exec=%s run=signal sig=%d", how, WTERMSIG(st));
    else say("exec=%s run=%s", how, WEXITSTATUS(st) ? "wrong" : "ok");
}

static void e2_cold(int fd, int from, const char *how, int advice) {
    enum { N = 300 };
    static double v[N];
    char *m = mmap(NULL, GPAGES * PG, PROT_READ, MAP_PRIVATE, fd, 0);
    if (m == MAP_FAILED) return;
    madvise(m, GPAGES * PG, advice);
    uint64_t end = now_ns() + 2500000000ull;
    int n = 0;
    double sum = 0;
    for (; n < (quick ? 40 : N) && now_ns() < end; n++) {
        uint32_t i = order[from + n];
        uint64_t t = now_ns();
        (void)*(volatile uint64_t *)(m + i * PG);
        v[n] = (double)(now_ns() - t) / 1e3;
        sum += v[n];
    }
    qsort(v, (size_t)n, sizeof *v, cmp_d);
    say("cold=%s n=%d avg_us=%.0f p50_us=%.0f p90_us=%.0f p99_us=%.0f max_us=%.0f", how, n, sum / n, v[n / 2], v[n * 9 / 10], v[n * 99 / 100], v[n - 1]);
    munmap(m, GPAGES * PG);
}

static void e2(void) {
    struct statvfs vf;
    char path[512];
    snprintf(path, sizeof path, "%s/kperf-%d.tmp", dir, getpid());
    if (!statvfs(dir, &vf) && (uint64_t)vf.f_bavail * vf.f_frsize < 1024 * MB) {
        say("skip reason=space free_mb=%llu", (unsigned long long)((uint64_t)vf.f_bavail * vf.f_frsize >> 20));
        return;
    }
    int w = open(path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600), fd = w < 0 ? -1 : open(path, O_RDONLY | O_CLOEXEC);
    int e = errno;
    if (w >= 0) unlink(path);
    if (fd < 0) {
        say("err=open errno=%d", e);
        return;
    }
    char *buf = malloc(MB);
    order = malloc(GPAGES * 4);
    if (!buf || !order) return;
    uint64_t t = now_ns();
    for (uint32_t i = 0; i < GPAGES; i += 256) {
        for (uint32_t k = 0; k < 256; k++) e2_page(buf + k * PG, i + k);
        if (write(w, buf, MB) != (ssize_t)MB) {
            say("err=write errno=%d", errno);
            return;
        }
    }
    int fe = fsync(w) ? errno : 0;
    double wr = (double)(now_ns() - t) / 1e9;
    close(w);
    shuffle(order, GPAGES);
    say("file mb=64 write_mb_s=%.0f fsync_err=%d", 64 / wr, fe);

    // 三种映射法
    char *px = mmap(NULL, GPAGES * PG, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
    int epx = px == MAP_FAILED ? errno : 0;
    char *sx = mmap(NULL, GPAGES * PG, PROT_READ | PROT_EXEC, MAP_SHARED, fd, 0);
    int esx = sx == MAP_FAILED ? errno : 0;
    char *lx = mmap(NULL, GPAGES * PG, PROT_READ, MAP_PRIVATE, fd, 0);
    int elx = lx == MAP_FAILED ? errno : mprotect(lx, GPAGES * PG, PROT_READ | PROT_EXEC) ? errno : 0;
    say("map private_rx=%d shared_rx=%d mprotect_rx=%d", epx, esx, elx);
    if (!epx) e2_exec(px, "private");
    if (!esx) e2_exec(sx, "shared");
    if (px != MAP_FAILED) munmap(px, GPAGES * PG);
    if (sx != MAP_FAILED) munmap(sx, GPAGES * PG);
    if (lx != MAP_FAILED) munmap(lx, GPAGES * PG);

    // 每页多少钱：随机碰 35% 的页
    if (guest_setup()) return;
    for (uint32_t i = 0; i < GPAGES; i++) *(uint64_t *)(lin + i * PG) = i ^ E2_MAGIC;
    int prot = epx ? PROT_READ : PROT_READ | PROT_EXEC;
    gprot = prot;
    char *probe = mmap(NULL, PG, gprot, MAP_SHARED, mfd, 0);
    if (probe == MAP_FAILED) gprot = PROT_READ;
    else munmap(probe, PG);
    fmode = M_READ;
    e2_touch = GPAGES * 35 / 100;
    int rounds = quick ? 1 : 5;
    for (e2_nt = 1; e2_nt <= 4; e2_nt += 3) {
        double v[2][5], th[2][5];
        for (int r = 0; r < rounds; r++)
            for (int k = 0; k < 2; k++) {
                if (k == 0) {
                    blank();
                    e2_base = g;
                } else {
                    e2_base = mmap(NULL, GPAGES * PG, prot, MAP_PRIVATE, fd, 0);
                    if (e2_base == MAP_FAILED) return;
                }
                uint64_t wall = par(e2_nt, e2_walk);
                v[k][r] = thr_avg(e2_nt) * e2_nt / e2_touch;
                th[k][r] = wall ? e2_touch * 1e3 / (double)wall : -1;
                if (k) munmap(e2_base, GPAGES * PG);
            }
        double a = med(v[0], rounds), b = med(v[1], rounds);
        say("touch thr=%d pages=%u scatter_ns=%.0f direct_ns=%.0f ratio=%.1f scatter_mpps=%.2f direct_mpps=%.2f bad=%u", e2_nt, e2_touch, a, b, a / b, med(th[0], rounds), med(th[1], rounds), e2_bad);
    }
    blank();

    // 先看在不在内存里要多少钱
    char *m = mmap(NULL, GPAGES * PG, PROT_READ, MAP_PRIVATE, fd, 0);
    static unsigned char vec[GPAGES];
    if (m != MAP_FAILED) {
        int n = quick ? 200 : 5000, bad = 0;
        t = now_ns();
        for (int i = 0; i < n; i++) bad |= mincore(m + (size_t)(i & 8191) * PG, PG, vec);
        double a = (double)(now_ns() - t) / n;
        t = now_ns();
        for (int i = 0; i < 200; i++) bad |= mincore(m + (size_t)(i & 15) * HUGE, HUGE, vec);
        say("mincore page_ns=%.0f mb2_ns=%.0f err=%d", a, (double)(now_ns() - t) / 200, bad ? errno : 0);
        munmap(m, GPAGES * PG);
    }

    // 从内存里清掉，再冷读：前一段关掉预读，后一段照平常
    int de = posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    m = mmap(NULL, GPAGES * PG, PROT_READ, MAP_PRIVATE, fd, 0);
    if (m == MAP_FAILED) return;
    int left = 0;
    if (mincore(m, GPAGES * PG, vec)) left = -1;
    else
        for (size_t i = 0; i < GPAGES; i++) left += vec[i] & 1;
    munmap(m, GPAGES * PG);
    say("drop err=%d left_pages=%d", de, left);
    if (left > (int)GPAGES / 2) return;  // 没清掉，冷读没有意义
    e2_cold(fd, 0, "random", MADV_RANDOM);
    posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    e2_cold(fd, 4096, "normal", MADV_NORMAL);
}

// ---------- E3：匿名内存换一种映射法 ----------
// 都是每页第一次写，含清零。每种在 1/2/4/8 个线程下各量一遍，一个线程 8 MB。
//   base    一次信号映射一页，页是散的（0137 以前的样子，也是现在零散页最坏的情形）
//   block32 v160 的连续流：一整块 32 页，页是刚从手机要的；warm32 同上，页是刚释放、还没还给手机的
//   hole16/32（p）稀疏帧整簇授权：文件的洞直接映射，由宿主缺页；带 p 的映射完马上让宿主填好
//   uf、uf16 窗口（userfaultfd，SIGBUS 回到本线程）：旧页清零再填页表，一次 1 页、16 页；uz16 窗口：从洞里要 16 页零页
//   mix30   窗口里三成是散页；anon、anon16 完全交给宿主
//   r35…    随机碰 35% 的页，每碰一页的价：现在 / 窗口一次 1 页 / 稀疏帧一次 16 页
// 窗口值不值得做，看它比稀疏帧快多少（都从洞开始才公平），不是比 base 快多少。

#define E3_PER 2048UL  // 每个线程 8 MB
static uint32_t ord3[MAXTHR][E3_PER];  // 碰的次序，一页一页地打散
static const struct e3_mode {
    const char *name;
    int f, blk, pop, hole, some;  // 怎么补页；一次几页；填不填；先打成洞；只碰 35%
} e3s[] = {
    {"base", M_ONE, 1, 0, 0, 0}, {"warm32", M_BLK, 32, 0, 0, 0}, {"uf", M_UF1, 1, 0, 0, 0}, {"uf16", M_UF16, 16, 0, 0, 0},
    {"mix30", M_MIX, 1, 0, 0, 0}, {"r35base", M_ONE, 1, 0, 0, 1}, {"block32", M_BLK, 32, 1, 1, 0}, {"hole16", M_HOLE, 16, 0, 1, 0},
    {"hole16p", M_HOLE, 16, 1, 1, 0}, {"hole32", M_HOLE, 32, 0, 1, 0}, {"hole32p", M_HOLE, 32, 1, 1, 0}, {"uz16", M_UZ, 16, 0, 1, 0},
    {"r35uz", M_UZ, 1, 0, 1, 1}, {"r35hole16", M_HOLE, 16, 0, 1, 1}, {"anon", -1, 1, 0, 0, 0}, {"anon16", -1, 16, 1, 0, 0},
};
#define E3_M (sizeof e3s / sizeof *e3s)
static const struct e3_mode *e3_m;
static char *anon;
static uint64_t win_ns[MAXTHR];
static int real_pages = 1;  // 假的客户机内存现在页页都有；0 = 有洞

static uint32_t e3_pages(void) { return e3_m->some ? E3_PER * 35 / 100 : E3_PER; }
static int e3_window(void) { return e3_m->f == M_UF1 || e3_m->f == M_UF16 || e3_m->f == M_UZ || e3_m->f == M_MIX; }

// 不算在时间里
static void e3_prep(int hole) {
    if (hole && !fallocate(mfd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, 0, GPAGES * PG)) real_pages = 0;
    if (!hole && !real_pages) memset(lin, 1, GPAGES * PG), real_pages = 1;
}

static int uf_open(uint64_t features, uint64_t *got) {
    int fd = (int)syscall(__NR_userfaultfd, O_CLOEXEC | UFFD_USER_MODE_ONLY);
    if (fd < 0) return -errno;
    struct uffdio_api a = {.api = UFFD_API, .features = features};
    if (ioctl(fd, UFFDIO_API, &a)) {
        int e = errno;
        close(fd);
        return -e;
    }
    if (got) *got = a.features;
    return fd;
}

static int uf_register(char *a, size_t len, uint64_t mode, uint64_t *ioctls) {
    struct uffdio_register r = {.range = {(uintptr_t)a, len}, .mode = mode};
    if (ioctl(ufd, UFFDIO_REGISTER, &r)) return errno;
    if (ioctls) *ioctls = r.ioctls;
    return 0;
}

// 一个窗口：先映射成碰不得的，登记好再放开，中间没有空子
static int window(size_t page, uint64_t mode) {
    char *a = g + page * PG;
    if (mmap(a, HUGE, PROT_NONE, MAP_SHARED | MAP_FIXED, mfd, (off_t)(page * PG)) == MAP_FAILED) return errno;
    int e = uf_register(a, HUGE, mode, NULL);
    if (!e && mprotect(a, HUGE, PROT_READ | PROT_WRITE)) e = errno;
    return e;
}
#define UF_BOTH (UFFDIO_REGISTER_MODE_MISSING | UFFDIO_REGISTER_MODE_MINOR)

static void e3_windows(int t) {
    uint64_t t0 = now_ns();
    for (size_t i = 0; i < E3_PER; i += HUGE / PG) {
        int e = window((size_t)t * E3_PER + i, UF_BOTH);
        if (e) fault_err = e;
    }
    win_ns[t] = (now_ns() - t0) / (E3_PER / (HUGE / PG));
}

static void e3_touch(int t) {
    char *base = (e3_m->f < 0 ? anon : g) + (size_t)t * E3_PER * PG;
    size_t blk = (size_t)e3_m->blk, nb = E3_PER / blk, n = e3_pages();
    uint64_t t0 = now_ns();
    if (blk > 1 && !e3_m->some) {  // 一块一块：块打散（乘奇数），块里按顺序
        for (size_t k = 0; k < nb; k++) {
            char *b = base + ((k * 37 + (size_t)t) & (nb - 1)) * blk * PG;
            if (e3_m->f < 0) madvise(b, blk * PG, MADV_POPULATE_WRITE);
            for (size_t i = 0; i < blk; i++) *(volatile char *)(b + i * PG) = 1;
        }
    } else {
        for (size_t k = 0; k < n; k++) *(volatile char *)(base + (size_t)ord3[t][k] * PG) = 1;
    }
    t_ns[t] = now_ns() - t0;
}

// 0 = 没读到预期的
static int peek(size_t page, int want) { return *(volatile char *)(g + page * PG) == want; }

static void e3_checks(void) {
    // CONTINUE 以后看到的是客户机内存里的那一页
    int cont = 0, again = 0, hole = 0, e;
    blank();
    fmode = M_UF1;
    if ((e = window(0, UF_BOTH))) {
        say("check window_err=%d", e);
        return;
    }
    *(volatile char *)g = 7;
    cont = peek(0, 7) && lin[0] == 7;
    // 整段丢掉宿主的页表，数据还在，再碰又回到我们手里（而不是读到旧的、也不是读到零）
    (void)*(volatile char *)(g + PG);  // 清过零了
    lin[PG] = 9;
    e = madvise(g, HUGE, MADV_DONTNEED) ? errno : 0;
    fmode = M_KEEP;
    unsigned long s0 = sigs;
    again = !e && peek(1, 9) && sigs == s0 + 1;
    fmode = M_UF1;
    // memfd 里的空洞：登记了 MISSING 才拦得住
    if (fallocate(mfd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, 5 * PG, PG)) hole = -1;
    s0 = sigs;
    *(volatile char *)(g + 5 * PG) = 3;
    if (!hole) hole = sigs > s0;
    // 只登记 MINOR：空洞会被宿主悄悄填上吗
    int silent = -1;
    if (!window(HUGE / PG, UFFDIO_REGISTER_MODE_MINOR) && !fallocate(mfd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, (off_t)(HUGE + 5 * PG), PG)) {
        s0 = sigs;
        *(volatile char *)(g + HUGE + 5 * PG) = 3;
        silent = sigs == s0;
    }
    say("check cont=%d dontneed_refault=%d hole_caught=%d minor_only_hole_silent=%d", cont, again, hole, silent);
    memset(lin, 1, 2 * HUGE);
}

static void e3_mremap(void) {
    int n = quick ? 2 : 9;
    double a[9], b[9], c[9];
    int ue = 0, ok = 1;
    for (int r = 0; r < n; r++) {
        // 现在：新地址逐页映射一遍（旧地址一次卸掉）
        blank();
        for (size_t i = 0; i < 512; i++) mmap(g + i * PG, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, mfd, (off_t)(perm[i] * PG));
        uint64_t t = now_ns();
        munmap(g, HUGE);
        for (size_t i = 0; i < 512; i++) mmap(g + 2 * HUGE + i * PG, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, mfd, (off_t)(perm[i] * PG));
        a[r] = (double)(now_ns() - t) / 1e3;
        // 窗口：整段搬，再登记一次（搬家会丢掉登记）
        b[r] = -1;
        if (ufd >= 0) {
            blank();
            fmode = M_UF16;
            int e = window(0, UF_BOTH);
            for (size_t i = 0; !e && i < 512; i++) g[i * PG] = (char)i;
            t = now_ns();
            if (!e && mremap(g, HUGE, HUGE, MREMAP_MAYMOVE | MREMAP_FIXED, g + 2 * HUGE) == MAP_FAILED) e = errno;
            if (!e) e = uf_register(g + 2 * HUGE, HUGE, UF_BOTH, NULL);
            b[r] = (double)(now_ns() - t) / 1e3;
            for (size_t i = 0; !e && i < 512; i++) ok &= *(volatile char *)(g + 2 * HUGE + i * PG) == (char)i;
            if (e) ue = e;
        }
        // 宿主的匿名内存
        char *p = mmap(NULL, 4 * HUGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) return;
        madvise(p, 4 * HUGE, MADV_NOHUGEPAGE);
        char *q = (char *)(((uintptr_t)p + HUGE - 1) & ~(HUGE - 1));
        for (size_t i = 0; i < 512; i++) q[i * PG] = (char)i;
        t = now_ns();
        void *to = mremap(q, HUGE, HUGE, MREMAP_MAYMOVE | MREMAP_FIXED, q + HUGE);
        c[r] = (double)(now_ns() - t) / 1e3;
        ok &= to != MAP_FAILED && q[HUGE + 77 * PG] == 77;
        munmap(p, 4 * HUGE);
    }
    double A = med(a, n), B = med(b, n), C = med(c, n);
    say("mremap2m base_us=%.1f uf_us=%.1f anon_us=%.1f base_over_anon=%.0f uf_err=%d data_ok=%d", A, ue ? -1 : B, C, A / C, ue, ok);
}

// 匿名内存交给宿主以后，内核要写别的进程的内存只剩这条路
static void e3_xwrite(void) {
    char *p = mmap(NULL, 64 * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return;
    memset(p, 1, 64 * PG);
    pid_t c = spawn();
    if (c == 0) {
        memset(p, 2, 64 * PG);
        for (;;) pause();
    }
    usleep(20000);
    double v[3];
    int err = 0, n = quick ? 100 : 3000;
    size_t len[2] = {PG, 64};
    for (int k = 0; k < 2; k++) {
        uint64_t t = now_ns();
        for (int i = 0; i < n && !err; i++) {
            struct iovec l = {p, len[k]}, r = {p + (size_t)(i & 63) * PG, len[k]};
            if (syscall(__NR_process_vm_writev, c, &l, 1UL, &r, 1UL, 0UL) != (long)len[k]) err = errno ? errno : -1;
        }
        v[k] = (double)(now_ns() - t) / n;
    }
    uint64_t t = now_ns();
    for (int i = 0; i < n; i++) memcpy(lin + (size_t)(i & 1023) * PG, p, PG);
    v[2] = (double)(now_ns() - t) / n;
    kill(c, SIGKILL);
    waitpid(c, NULL, 0);
    say("xwrite err=%d page_ns=%.0f b64_ns=%.0f linear_page_ns=%.0f", err, err ? -1 : v[0], err ? -1 : v[1], v[2]);
}

// 稀疏帧每一页都要还给手机一次（打洞），还要先从伙伴系统拿一页出来打洞抵数。多少个进程一起映射着客户机内存，价钱不一样
static void e3_punch(void) {
    int want[3] = {1, few ? 17 : 33, few ? 0 : 129}, up = 1;
    pid_t c[128];
    for (int k = 0; k < 3 && want[k]; k++) {
        for (; up < want[k]; up++) {
            c[up - 1] = spawn();
            if (c[up - 1] == 0) {
                for (size_t i = 0; i < 1024; i += 16) (void)*(volatile char *)(lin + i * PG);  // 也有自己的页表
                for (;;) pause();
            }
            if (c[up - 1] < 0) break;
        }
        usleep(20000);
        double v[2], fill;
        size_t len[2] = {1, 16}, n = quick ? 64 : 1024;
        int err = 0;
        for (int j = 0; j < 2; j++) {
            for (size_t i = 0; i < n * 2 && i < 2048; i++) lin[i * PG] = 1;
            uint64_t t = now_ns();
            for (size_t i = 0; i < n; i += len[j])  // 隔一段打一段：和真的零散归还一样，不让宿主并在一起
                if (fallocate(mfd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, (off_t)((i * 2 % (n * 2)) * PG), (off_t)(len[j] * PG))) err = errno;
            v[j] = (double)(now_ns() - t) / (double)n;
        }
        for (size_t i = 0; i < n; i++) lin[i * PG] = 1;  // 上面留下的洞填回来
        fallocate(mfd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, 0, (off_t)(n * PG));
        uint64_t t = now_ns();
        for (size_t i = 0; i < n; i++) lin[i * PG] = 1;
        fill = (double)(now_ns() - t) / (double)n;
        say("punch procs=%d page_ns=%.0f page16_ns=%.0f fill_ns=%.0f err=%d", up, v[0], v[1], fill, err);
        if (up < want[k]) break;
    }
    for (int i = 0; i < up - 1; i++) kill(c[i], SIGKILL);
    for (int i = 0; i < up - 1; i++) waitpid(c[i], NULL, 0);
}

static void e3(void) {
    static const int nts[] = {1, 2, 4, 8};
    if (guest_setup()) return;
    for (int t = 0; t < MAXTHR; t++) shuffle(ord3[t], E3_PER);

    uint64_t feat = 0, io = 0;
    int f = uf_open(0, &feat);
    int fe = f < 0 ? -f : 0;
    if (f >= 0) close(f);
    ufd = uf_open(UFFD_FEATURE_SIGBUS | UFFD_FEATURE_MINOR_SHMEM | UFFD_FEATURE_MISSING_SHMEM, NULL);
    int ue = ufd < 0 ? -ufd : 0;
    if (ufd >= 0) {
        mmap(g, HUGE, PROT_NONE, MAP_SHARED | MAP_FIXED, mfd, 0);
        int re = uf_register(g, HUGE, UF_BOTH, &io);
        if (re) {
            close(ufd);
            ufd = -1;
            ue = re;
        }
    }
    say("uffd open_err=%d use_err=%d features=0x%llx ioctls=0x%llx", fe, ue, (unsigned long long)feat, (unsigned long long)io);
    if (ufd >= 0) e3_checks();

    int rounds = quick ? 1 : 3;
    static double v[E3_M][4][3], w[E3_M][4][3];
    double win = 0;
    int nwin = 0;
    for (int r = 0; r < rounds; r++)
        for (int n = 0; n < 4; n++)
            for (size_t m = 0; m < E3_M; m++) {
                e3_m = &e3s[m];
                fmode = e3_m->f;
                fblk = (size_t)e3_m->blk;
                fpop = e3_m->pop;
                v[m][n][r] = w[m][n][r] = -1;
                if (e3_window() && ufd < 0) continue;
                blank();
                e3_prep(e3_m->hole);
                if (e3_window()) {
                    par(nts[n], e3_windows);
                    for (int t = 0; t < nts[n]; t++) win += (double)win_ns[t], nwin++;
                } else if (e3_m->f < 0) {
                    size_t len = GPAGES * PG;
                    anon = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
                    if (anon == MAP_FAILED) continue;
                    madvise(anon, len, MADV_NOHUGEPAGE);
                }
                uint64_t wall = par(nts[n], e3_touch);
                v[m][n][r] = thr_avg(nts[n]) / e3_pages();
                w[m][n][r] = wall ? (double)nts[n] * e3_pages() * 1e3 / (double)wall : -1;
                if (e3_m->f < 0) munmap(anon, GPAGES * PG);
            }
    for (size_t m = 0; m < E3_M; m++) {
        double a[4], b[4];
        for (int n = 0; n < 4; n++) a[n] = med(v[m][n], rounds), b[n] = med(w[m][n], rounds);
        if (a[0] < 0) continue;
        say("mode=%s ns1=%.0f ns4=%.0f ns8=%.0f mpps1=%.3f mpps2=%.3f mpps4=%.3f mpps8=%.3f", e3s[m].name, a[0], a[2], a[3], b[0], b[1], b[2], b[3]);
    }
    if (nwin) say("window setup_us=%.1f", win / nwin / 1e3);
    blank();
    fblk = 16;
    fpop = 0;
    e3_prep(0);
    e3_mremap();
    e3_xwrite();
    e3_punch();
}

// ---------- E4：换人（虚拟核从一个宿主线程交到另一个） ----------
// 8 个「虚拟核」，48 个进程（--few 是 24 个）。谁拿着虚拟核谁干活，平均约 20 微秒，偶尔一次 5 毫秒；干完随便挑一个交出去，自己等。
// 每 4 毫秒有一次「时钟滴答」，每 32 次换人里空闲一次（睡 0.3 毫秒），二十次里有一次换到别的虚拟核名下，都和真的差不多。
// 五种放法：
//   now    现在手机上的配置（cohost_park_us=150）：最近 8 次里有 3 次等得短，才先转 150 微秒再睡；同时最多一半的核在转
//   short  只看 2000 下就睡（cohost_park_us=0）；nospin 一下都不看。这两个分得清是「不转」的功劳还是绑核的功劳
//   here   补丁的 cohost_pin=1：对方已经睡了就先绑到交出者脚下的核；滴答来了、要空闲了、落在别处了就松开
//   table  补丁的 cohost_pin=2：第几个虚拟核就固定在第几个核，不松
// here、table 等的时候照 now 转，只有对方正等着自己脚下这个核时不转。没有模仿预唤醒和「排队太多就放宽」的保险。
// load=2：另有两个一直在转的进程抢核。sets = 真的改了几次绑核；很少的话 here 就成了「整组钉在一个核上」，那不是要量的东西。

#define E4_G 8
#define E4_K 6
#define E4_B 640
enum { P_NOW, P_SHORT, P_NOSPIN, P_HERE, P_TABLE, E4_P };
struct e4_mem {
    uint32_t w __attribute__((aligned(64)));  // 0 在跑，2 睡了，1 给你了
    int g, pin;                               // 拿到的是几号虚拟核；绑在哪个核 + 1，0 = 没绑
    pid_t pid;
    uint32_t past;                            // 最近的几次等得短不短
    uint64_t handed;
};
struct e4_vc {  // 只有拿着它的那个进程写
    int list[E4_K] __attribute__((aligned(64)));
    int n, from, aff_err;
    uint32_t rnd;
    uint64_t tick;
    uint64_t sum, max, hops, same, over200, sets, miss, aff_ns, aff_n, idle_ns, idle_n;
    uint32_t hist[E4_B];
};
struct e4_sh {
    uint32_t rec;  // 1 = 开始记
    int nspare, spare[3];
    uint64_t spin_until[MAXCPU];  // 正在转的，转到什么时候；过了时候的格子谁都能用
    struct e4_mem m[E4_G * E4_K];
    struct e4_vc v[E4_G];
};
struct e4_sum {
    double sum, n, same, over200, sets, miss, aff_ns, aff_n, idle_ns, idle_n, sec, hist[E4_B];
    int aff_err;
    uint64_t max;
};

// 对数分档：每翻一倍分 16 档
static int bucket(uint64_t ns) {
    if (ns < 16) return (int)ns;
    int e = 63 - __builtin_clzll(ns);
    int b = (e - 3) * 16 + (int)((ns >> (e - 4)) & 15);
    return b < E4_B ? b : E4_B - 1;
}
static double bucket_ns(int b) {
    if (b < 16) return b;
    int e = b / 16 + 3;
    return (double)((16ull + (unsigned)(b & 15)) << (e - 4)) * 1.03;
}

static uint64_t work_us;  // 一微秒是多少圈
static void work(uint64_t n) {
    uint64_t x = n;
    for (uint64_t i = 0; i < n; i++) __asm__ volatile("" : "+r"(x));
}

static uint32_t e4_rnd(struct e4_vc *v) {
    v->rnd = v->rnd * 1664525u + 1013904223u;
    return v->rnd >> 10;
}

static int e4_core(int g) { return acpu[g % ncpu]; }

// 把第 to 个进程绑到 cpu，-1 = 放回全部核。to 是自己，或者已经睡下的
static void e4_bind(struct e4_sh *s, struct e4_vc *v, int to, int cpu) {
    struct e4_mem *t = &s->m[to];
    cpu_set_t c;
    CPU_ZERO(&c);
    if (cpu >= 0) CPU_SET(cpu, &c);
    else
        for (int i = 0; i < ncpu; i++) CPU_SET(acpu[i], &c);
    uint64_t a = now_ns();
    if (sched_setaffinity(t->pid, sizeof c, &c)) v->aff_err = errno;
    else t->pin = cpu + 1;
    if (__atomic_load_n(&s->rec, __ATOMIC_RELAXED)) v->sets++, v->aff_n++, v->aff_ns += now_ns() - a;
}

// 交出去。返回 1：对方等的就是我脚下这个核，我不能再转
static int e4_hand(struct e4_sh *s, int g, int me, int to, int place) {
    struct e4_vc *v = &s->v[g];
    struct e4_mem *t = &s->m[to];
    int cpu = sched_getcpu(), want = place == P_HERE ? cpu : place == P_TABLE ? e4_core(g) : -1, same;
    v->from = cpu;
    t->g = g;
    t->handed = now_ns();  // 绑核的钱也算在交接里
    // 还没睡下的不动它：它马上就看得见
    if (want >= 0 && t->pin != want + 1 && __atomic_load_n(&t->w, __ATOMIC_ACQUIRE) == 2) e4_bind(s, v, to, want);
    same = want >= 0 && t->pin == want + 1 && (place == P_HERE || s->m[me].pin == t->pin);
    if (__atomic_exchange_n(&t->w, 1, __ATOMIC_ACQ_REL) == 2) fut(&t->w, FUTEX_WAKE, 1);
    return same;
}

// 占一个「可以转」的格子，最多一半的核；没有空的是 -1
static int e4_seat(struct e4_sh *s, uint64_t now, uint64_t until) {
    for (int i = 0; i < ncpu / 2; i++) {
        uint64_t old = __atomic_load_n(&s->spin_until[i], __ATOMIC_RELAXED);
        if (old <= now && __atomic_compare_exchange_n(&s->spin_until[i], &old, until, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) return i;
    }
    return -1;
}

static void e4_wait(struct e4_sh *s, struct e4_mem *h, int quiet, int place) {
    uint64_t t0 = now_ns(), until = t0 + 150000;
    int looks = quiet || place == P_NOSPIN ? 0 : 2000, seat = -1;
    if (looks && place != P_SHORT && __builtin_popcount(h->past & 255) >= 3 && (seat = e4_seat(s, t0, until)) >= 0) {
        while (__atomic_load_n(&h->w, __ATOMIC_ACQUIRE) != 1 && now_ns() < until) relax();
        __atomic_compare_exchange_n(&s->spin_until[seat], &until, 0, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED);
        looks = 0;
    }
    for (;;) {
        uint32_t w = __atomic_load_n(&h->w, __ATOMIC_ACQUIRE);
        if (w == 1) break;
        if (looks > 0) {
            looks--;
            relax();
            continue;
        }
        if (w == 0 && !__atomic_compare_exchange_n(&h->w, &w, 2, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) continue;
        fut(&h->w, FUTEX_WAIT, 2);
    }
    h->past = h->past << 1 | (h->handed < t0 + 150000);
    h->w = 0;
}

static void e4_member(struct e4_sh *s, int me, int place) {
    struct e4_mem *h = &s->m[me];
    int quiet = 1;
    prctl(PR_SET_TIMERSLACK, 1000UL);
    for (;;) {
        e4_wait(s, h, quiet, place);
        uint64_t t = now_ns(), d = t - h->handed;
        int g = h->g, cpu = sched_getcpu(), rec = __atomic_load_n(&s->rec, __ATOMIC_RELAXED) != 0;
        struct e4_vc *v = &s->v[g];
        if (rec) {
            v->hops++;
            v->sum += d;
            if (d > v->max) v->max = d;
            v->same += cpu == v->from;
            v->over200 += d > 200000;
            v->hist[bucket(d)]++;
        }
        if (h->pin && h->pin != (place == P_TABLE ? e4_core(g) : cpu) + 1) {  // 绑在别处：原来那个虚拟核的，或者手机没照做
            if (rec) v->miss++;
            e4_bind(s, v, me, -1);
        }
        uint64_t us = e4_rnd(v) % 512 ? 5 + e4_rnd(v) % 30 : 5000;
        while (us) {
            uint64_t k = us < 100 ? us : 100;
            work(k * work_us);
            us -= k;
            if ((t = now_ns()) < v->tick) continue;
            v->tick = t + 4000000;
            if (place == P_HERE && h->pin) e4_bind(s, v, me, -1);
        }
        if (e4_rnd(v) % 32 == 0) {
            struct timespec z = {0, 300000};
            if (place == P_HERE && h->pin) e4_bind(s, v, me, -1);
            t = now_ns();
            nanosleep(&z, NULL);
            d = now_ns() - t;
            if (rec) v->idle_n++, v->idle_ns += d > 300000 ? d - 300000 : 0;
        }
        int k = (int)(e4_rnd(v) % (uint32_t)v->n);
        if (e4_rnd(v) % 20 == 0) v->list[k] = __atomic_exchange_n(&s->spare[e4_rnd(v) % (uint32_t)s->nspare], v->list[k], __ATOMIC_ACQ_REL);
        int to = v->list[k];
        v->list[k] = me;
        quiet = e4_hand(s, g, me, to, place);
    }
}

static int e4_run(struct e4_sh *s, int place, int load, int kk, int ms, struct e4_sum *out) {
    pid_t p[E4_G * E4_K + 2];
    int np = 0, bad = 0, all = E4_G * kk, first[E4_G];
    memset(s, 0, sizeof *s);
    s->nspare = few ? 1 : 3;
    for (int j = 0; j < E4_G; j++) s->v[j].rnd = 77u + (uint32_t)j * 991u, first[j] = -1;
    for (int i = 0; i < all; i++) {
        struct e4_vc *v = &s->v[i % E4_G];
        if (i >= all - s->nspare) s->spare[i - (all - s->nspare)] = i;
        else if (first[i % E4_G] < 0) first[i % E4_G] = i;
        else v->list[v->n++] = i;
    }
    for (int i = 0; i < load && !bad; i++) {
        pid_t c = spawn();
        if (c == 0)
            for (;;) work(1000000);
        if (c < 0) bad = errno;
        else p[np++] = c;
    }
    for (int i = 0; i < all && !bad; i++) {
        pid_t c = spawn();
        if (c == 0) {
            e4_member(s, i, place);
            _exit(0);
        }
        if (c < 0) bad = errno;
        else s->m[i].pid = p[np++] = c;
    }
    if (!bad) {
        usleep(30000);
        for (int j = 0; j < E4_G; j++) {
            struct e4_mem *t = &s->m[first[j]];
            t->g = j;
            t->handed = now_ns();
            s->v[j].tick = t->handed + 4000000 + (uint64_t)j * 500000;
            if (__atomic_exchange_n(&t->w, 1, __ATOMIC_ACQ_REL) == 2) fut(&t->w, FUTEX_WAKE, 1);
        }
        usleep(quick ? 20000 : 80000);
        __atomic_store_n(&s->rec, 1, __ATOMIC_SEQ_CST);
        uint64_t t = now_ns();
        usleep((useconds_t)ms * 1000);
        __atomic_store_n(&s->rec, 0, __ATOMIC_SEQ_CST);
        out->sec += (double)(now_ns() - t) / 1e9;
    }
    for (int i = 0; i < np; i++) kill(p[i], SIGKILL);
    for (int i = 0; i < np; i++) waitpid(p[i], NULL, 0);
    if (bad) return bad;
    for (int j = 0; j < E4_G; j++) {
        struct e4_vc *q = &s->v[j];
        out->sum += (double)q->sum;
        out->n += (double)q->hops;
        out->same += (double)q->same;
        out->over200 += (double)q->over200;
        out->sets += (double)q->sets;
        out->miss += (double)q->miss;
        out->aff_ns += (double)q->aff_ns;
        out->aff_n += (double)q->aff_n;
        out->idle_ns += (double)q->idle_ns;
        out->idle_n += (double)q->idle_n;
        if (q->aff_err) out->aff_err = q->aff_err;
        if (q->max > out->max) out->max = q->max;
        for (int b = 0; b < E4_B; b++) out->hist[b] += q->hist[b];
    }
    return 0;
}

static double e4_pct(const struct e4_sum *s, double p) {
    double want = s->n * p, k = 0;
    for (int b = 0; b < E4_B; b++)
        if ((k += s->hist[b]) >= want) return bucket_ns(b) / 1e3;
    return -1;
}

static void e4(void) {
    static const char *name[] = {"now", "short", "nospin", "here", "table"};
    static struct e4_sum r[2][E4_P];
    struct e4_sh *s = shared(sizeof *s);
    int kk = few ? 3 : E4_K, ms = quick ? 60 : 800;
    // 在最快的核上量出 1 微秒是多少圈
    set_cpu(0, fast_cpu);
    work(20000000);
    uint64_t t = now_ns();
    work(20000000);
    work_us = (uint64_t)(20000000.0 * 1000 / (double)(now_ns() - t)) + 1;
    all_cpus();
    say("setup vcpus=%d procs=%d work_us=20 cpus=%d", E4_G, E4_G * kk, ncpu);
    // 两遍，第二遍倒着来：越往后手机越热，别都算在排在后面的头上
    for (int pass = 0; pass < (quick ? 1 : 2); pass++)
        for (int i = 0; i < 2 * E4_P; i++) {
            int x = pass ? 2 * E4_P - 1 - i : i;
            int e = e4_run(s, x % E4_P, x / E4_P ? 2 : 0, kk, ms, &r[x / E4_P][x % E4_P]);
            if (e) {
                say("err=fork errno=%d", e);
                return;
            }
        }
    for (int l = 0; l < 2; l++)
        for (int p = 0; p < E4_P; p++) {
            struct e4_sum *q = &r[l][p];
            if (!q->n) {
                say("place=%s load=%d n=0", name[p], l * 2);
                continue;
            }
            say("place=%s load=%d n=%.0f per_s=%.0f avg_us=%.1f p50_us=%.1f p90_us=%.1f p99_us=%.1f max_us=%.0f over200=%.2f%% same_cpu=%.0f%% sets=%.0f miss=%.0f aff_err=%d aff_us=%.2f idle_late_us=%.0f", name[p], l * 2, q->n, q->n / q->sec,
                q->sum / q->n / 1e3, e4_pct(q, .5), e4_pct(q, .9), e4_pct(q, .99), (double)q->max / 1e3, q->over200 * 100 / q->n, q->same * 100 / q->n, q->sets, q->miss, q->aff_err, q->aff_n ? q->aff_ns / q->aff_n / 1e3 : 0,
                q->idle_n ? q->idle_ns / q->idle_n / 1e3 : 0);
        }
}

// ---------- E5：满载时手机把核频压到多少 ----------
// 每个核上一个线程做一串前后相连的加法，一次正好一个周期，所以每微秒做了几次就是真的 MHz，不靠 /sys。

static uint32_t e5_stop;
static uint32_t e5_mhz[MAXCPU][400];  // 每 100 毫秒一格里最快的那一小段
static uint64_t e5_t0;
static double e5_giga[MAXCPU];

static void e5_burn(int cpu) {
    uint64_t x = 1, total = 0;
    while (!__atomic_load_n(&e5_stop, __ATOMIC_RELAXED)) {
        uint64_t t = now_ns();
        for (int i = 0; i < 1500; i++) {  // 1500 × 32 次加法，约 10–20 微秒
#if defined(__aarch64__)
            __asm__ volatile(".rept 32\n add %0, %0, %1\n .endr" : "+r"(x) : "r"(t));
#else
            __asm__ volatile(".rept 32\n add %1, %0\n .endr" : "+r"(x) : "r"(t));
#endif
        }
        uint64_t e = now_ns(), slot = (t - e5_t0) / 100000000ull;
        total += 1500 * 32;
        uint32_t mhz = (uint32_t)(1500 * 32 * 1000ull / (e - t));
        if (slot < 400 && mhz > e5_mhz[cpu][slot]) e5_mhz[cpu][slot] = mhz;
    }
    e5_giga[cpu] = (double)total / 1e9;
}
static void *e5_thread(void *a) {
    int cpu = (int)(intptr_t)a;
    set_cpu(0, cpu);
    e5_burn(cpu);
    return NULL;
}

static void cpu_list(char *out, size_t sz, const int *in, int n) {  // 0-5,7
    size_t k = 0;
    out[0] = 0;
    for (int i = 0; i < n && k < sz - 12; i++) {
        int a = in[i];
        while (i + 1 < n && in[i + 1] == in[i] + 1) i++;
        k += (size_t)snprintf(out + k, sz - k, a == in[i] ? "%s%d" : "%s%d-%d", k ? "," : "", a, in[i]);
    }
}

static void e5(void) {
    enum { S = 200 };
    static long cap[MAXCPU][S], seen[MAXCPU][S];
    pthread_t th[MAXCPU];
    int n = quick ? 5 : 100, up = 0;
    e5_t0 = now_ns();
    for (; up < ncpu; up++)
        if (pthread_create(&th[up], NULL, e5_thread, (void *)(intptr_t)acpu[up])) break;
    for (int k = 0; k < n; k++) {
        usleep(100000);
        for (int i = 0; i < ncpu; i++) {
            cap[i][k] = freq(acpu[i], "scaling_max_freq");
            seen[i][k] = freq(acpu[i], "scaling_cur_freq");
        }
    }
    __atomic_store_n(&e5_stop, 1, __ATOMIC_SEQ_CST);
    for (int i = 0; i < up; i++) pthread_join(th[i], NULL);
    int done[MAXCPU] = {0};
    for (int i = 0; i < ncpu; i++) {  // 硬件上限一样的算一组
        if (done[i]) continue;
        int grp[MAXCPU], ng = 0;
        for (int j = i; j < ncpu; j++)
            if (hw_khz[acpu[j]] == hw_khz[acpu[i]]) grp[ng++] = acpu[j], done[j] = 1;
        char l[64];
        cpu_list(l, sizeof l, grp, ng);
        double hw = (double)hw_khz[acpu[i]] / 1e3, v[S], u[S];
        int above = 0, full = 0, ok = 0;
        // 骁龙 8 至尊版上日志里见过的两档；别的手机不知道平时压到多少，只看离硬件上限多近
        double base = hw > 3500 && hw < 3560 ? 2400 : hw > 4300 && hw < 4500 ? 2438 : 0;
        for (int k = 0; k < n; k++) {
            if (cap[i][k] <= 0) continue;
            v[ok] = (double)cap[i][k] / 1e3;
            u[ok] = (double)seen[i][k] / 1e3;
            above += base > 0 && v[ok] > base + 5;
            full += hw > 0 && v[ok] >= hw * .95;
            ok++;
        }
        // 真的频率：这组核里每 100 毫秒最快的一段；开头 2 秒和最后 2 秒
        double first = 0, last = 0, giga = 0;
        int edge = quick ? 2 : 20;
        for (int q = 0; q < 2; q++) {
            double z[S];
            int nz = 0;
            for (int k = q ? n - edge : 0; k < (q ? n : edge); k++) {
                uint32_t b = 0;
                for (int j = 0; j < ng; j++)
                    if (e5_mhz[grp[j]][k] > b) b = e5_mhz[grp[j]][k];
                z[nz++] = b;
            }
            *(q ? &last : &first) = med(z, nz);
        }
        for (int j = 0; j < ng; j++) giga += e5_giga[grp[j]];
        if (ok) {
            double cm = med(v, ok), um = med(u, ok);
            say("cpus=%s hw=%.0f base=%.0f cap_min=%.0f cap_med=%.0f cap_max=%.0f cur_med=%.0f above=%.0f%% full=%.0f%% real_first=%.0f real_last=%.0f gops=%.2f", l, hw, base, v[0], cm, v[ok - 1], um, above * 100.0 / ok, full * 100.0 / ok, first, last, giga / ((double)n / 10));
        } else {
            say("cpus=%s hw=%.0f cap_err=%ld real_first=%.0f real_last=%.0f gops=%.2f", l, hw, -cap[i][0], first, last, giga / ((double)n / 10));
        }
    }
}

// ---------- E6：很多进程映射同一个文件，会不会互相挡 ----------

struct e6_sh {
    uint32_t in[2], go[2];
    struct {
        double map, touch, unmap, clone;
        int err;
    } r[MAXTHR] __attribute__((aligned(64)));
};

static void e6_meet(struct e6_sh *s, int k, int n) {
    __atomic_add_fetch(&s->in[k], 1, __ATOMIC_SEQ_CST);
    while (__atomic_load_n(&s->in[k], __ATOMIC_SEQ_CST) < (uint32_t)n) sched_yield();
}

#define E6_VMA 1024UL
static void e6_child(struct e6_sh *s, int me, int n, int fd) {
    size_t span = E6_VMA * 2 * PG;
    if (fd < 0) {
        fd = memfd("kperf-own", 64 * MB);
        if (fd < 0) {
            s->r[me].err = errno;
            e6_meet(s, 0, n);
            e6_meet(s, 1, n);
            return;
        }
    }
    // 先有 1024 段散的映射，和同址进程差不多的样子；隔一页放一段，合不到一起
    char *a = mmap(NULL, span + PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    off_t base = (off_t)((size_t)me * 8 * MB);
    for (size_t i = 0; i < E6_VMA; i++)
        if (mmap(a + i * 2 * PG, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, base + (off_t)(((i * 7) % 1024) * 2 * PG)) == MAP_FAILED) s->r[me].err = errno;
    char *x = a + PG;  // 空着的那一页
    e6_meet(s, 0, n);
    uint64_t t0 = now_ns(), end = t0 + (quick ? 5 : 80) * 1000000ull, m = 0, u = 0, o = 0, k = 0;
    while (now_ns() < end) {
        size_t i = (size_t)(k * 13 % 1024) * 2 * PG;
        x = a + PG + i;
        uint64_t p = now_ns();
        void *r = mmap(x, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, base + (off_t)(i + PG));
        uint64_t q = now_ns();
        if (r == MAP_FAILED) {
            s->r[me].err = errno;
            break;
        }
        *(volatile char *)x = 1;
        uint64_t v = now_ns();
        mmap(x, PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED, -1, 0);
        uint64_t w = now_ns();
        m += q - p;
        o += v - q;
        u += w - v;
        k++;
    }
    if (k) {
        s->r[me].map = (double)m / (double)k;
        s->r[me].touch = (double)o / (double)k;
        s->r[me].unmap = (double)u / (double)k;
    }
    e6_meet(s, 1, n);
    end = now_ns() + (quick ? 5 : 120) * 1000000ull;
    uint64_t sum = 0;
    int c = 0;
    while (now_ns() < end) {
        uint64_t p = now_ns();
        pid_t f = fork();
        if (f == 0) _exit(0);
        sum += now_ns() - p;
        if (f < 0) {
            s->r[me].err = errno;
            break;
        }
        waitpid(f, NULL, 0);
        c++;
    }
    s->r[me].clone = c ? (double)sum / c : -1;
}

static void e6(void) {
    static const int nps[] = {1, 2, 4, 8};
    struct e6_sh *s = shared(sizeof *s);
    int one = memfd("kperf-one", 64 * MB), rounds = quick ? 1 : 3;
    if (one < 0) {
        say("err=memfd errno=%d", errno);
        return;
    }
    for (int n = 0; n < 4; n++) {
        double v[2][4][3];
        int err = 0;
        for (int r = 0; r < rounds; r++)
            for (int z = 0; z < 2; z++) {
                int same = z ^ (r & 1);  // 轮流先后
                memset(s, 0, sizeof *s);
                pid_t p[MAXTHR];
                int up = 0;
                for (; up < nps[n]; up++) {
                    p[up] = spawn();
                    if (p[up] == 0) {
                        e6_child(s, up, nps[n], same ? one : -1);
                        _exit(0);
                    }
                    if (p[up] < 0) break;
                }
                if (up < nps[n]) {
                    say("err=fork errno=%d", errno);
                    return;  // 已经起来的会随着这个实验的进程组一起收掉
                }
                double q[4] = {0};
                for (int i = 0; i < up; i++) {
                    waitpid(p[i], NULL, 0);
                    q[0] += s->r[i].map / up;
                    q[1] += s->r[i].touch / up;
                    q[2] += s->r[i].unmap / up;
                    q[3] += s->r[i].clone / up;
                    if (s->r[i].err) err = s->r[i].err;
                }
                for (int i = 0; i < 4; i++) v[same][i][r] = q[i];
            }
        double o[4], m[4];
        for (int i = 0; i < 4; i++) o[i] = med(v[0][i], rounds), m[i] = med(v[1][i], rounds);
        say("procs=%d own_mmap_ns=%.0f one_mmap_ns=%.0f own_touch_ns=%.0f one_touch_ns=%.0f own_unmap_ns=%.0f one_unmap_ns=%.0f own_clone_us=%.0f one_clone_us=%.0f mmap_ratio=%.2f unmap_ratio=%.2f clone_ratio=%.2f err=%d", nps[n], o[0], m[0], o[1], m[1], o[2], m[2], o[3] / 1e3, m[3] / 1e3, m[0] / o[0], m[2] / o[2], m[3] / o[3], err);
    }
}

// ---------- E7：手机给不给 2 MB 的整块 ----------

static long smaps_kb(const char *key) {
    FILE *f = fopen("/proc/self/smaps_rollup", "r");
    char l[160];
    long v = -1;
    size_t k = strlen(key);
    while (f && fgets(l, sizeof l, f))
        if (!strncmp(l, key, k) && l[k] == ':') v = atol(l + k + 1);
    if (f) fclose(f);
    return v;
}

static void e7(void) {
    enum { N = 12 };
    char a[64], b[96];
    read_word("/sys/kernel/mm/transparent_hugepage/enabled", a, sizeof a);
    read_word("/sys/kernel/mm/transparent_hugepage/shmem_enabled", b, sizeof b);
    double up = app_up < 0 ? -1 : app_up + (double)(now_ns() - t_main) / 1e9;
    say("app_up_s=%.0f avail_mb=%ld thp=%s shmem=%s", up, meminfo_mb("MemAvailable"), a, b);
    for (int k = 0; k < 2; k++) {
        size_t len = N * HUGE;
        int fd = k ? -1 : memfd("kperf-huge", len);
        char *r = mmap(NULL, len + HUGE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
        if ((!k && fd < 0) || r == MAP_FAILED) {
            say("kind=%s err=setup errno=%d", k ? "anon" : "memfd", errno);
            continue;
        }
        char *p = (char *)(((uintptr_t)r + HUGE - 1) & ~(HUGE - 1));
        p = mmap(p, len, PROT_READ | PROT_WRITE, (k ? MAP_PRIVATE | MAP_ANONYMOUS : MAP_SHARED) | MAP_FIXED, fd, 0);
        if (p == MAP_FAILED) continue;
        if (k) madvise(p, len, MADV_NOHUGEPAGE);
        for (size_t i = 0; i < len; i += PG) p[i] = (char)(i >> 12);
        if (k) madvise(p, len, MADV_HUGEPAGE);
        int done = 0, tries = 0, err = 0, streak = 0;
        double ms = 0, worst = 0;
        for (int i = 0; i < N && streak < 4 && ms < 1500; i++) {
            uint64_t t = now_ns();
            int e = madvise(p + (size_t)i * HUGE, HUGE, MADV_COLLAPSE) ? errno : 0;
            double d = (double)(now_ns() - t) / 1e6;
            tries++;
            ms += d;
            if (d > worst) worst = d;
            if (e) err = e, streak++;
            else done++, streak = 0;
        }
        int bad = 0;
        for (size_t i = 0; i < len; i += PG) bad += p[i] != (char)(i >> 12);
        say("kind=%s done=%d tried=%d errno=%d avg_ms=%.2f max_ms=%.2f mapped_huge_kb=%ld bad=%d", k ? "anon" : "memfd", done, tries, err, ms / tries, worst, smaps_kb(k ? "AnonHugePages" : "ShmemPmdMapped"), bad);
        munmap(r, len + HUGE);
        if (fd >= 0) close(fd);
    }
}

// ---------- E8：最热的几条指令 ----------
// pair：「关中断加锁、解锁开中断」一对。old = 现在的样子（取状态、关、开都是函数调用，解锁前一条整屏障，LL/SC 加锁）；
// inl = 关开内联；inl_rel = 再把解锁换成 stlr；inl_lse = 再换 LSE 加锁。x86 上对应 mfence / 普通写、cmpxchg / xchg，只为看程序对不对。

struct pcpu {  // 每线程一份，占开几条缓存行
    int on, open, noted, pending;
    uint32_t lock __attribute__((aligned(128)));
    uint32_t word __attribute__((aligned(128)));
    char pad[128];
} __attribute__((aligned(128)));
static struct pcpu pc[MAXTHR];
static __thread struct pcpu *my;
static volatile int wd_on, soft = 1, nap;  // 内核里是运行时能改的开关，不让编译器当常数
static int has_lse;
static uint32_t shared_word[64] __attribute__((aligned(128)));

#define barrier() __asm__ volatile("" ::: "memory")
#if defined(__aarch64__)
static inline void full_mb(void) { __asm__ volatile("dmb ish" ::: "memory"); }
static inline uint32_t cas_llsc(uint32_t *p, uint32_t o, uint32_t n) {
    uint32_t v, f;
    __asm__ volatile("1: ldaxr %w0, %2\n cmp %w0, %w3\n b.ne 2f\n stxr %w1, %w4, %2\n cbnz %w1, 1b\n2:" : "=&r"(v), "=&r"(f), "+Q"(*p) : "r"(o), "r"(n) : "cc", "memory");
    return v;
}
static inline uint32_t cas_lse(uint32_t *p, uint32_t o, uint32_t n) {
    __asm__ volatile(".arch_extension lse\n casa %w0, %w2, %1" : "+r"(o), "+Q"(*p) : "r"(n) : "memory");
    return o;
}
static inline void add_llsc(uint32_t *p) {  // 内核 atomic_add_return() 的样子：带整屏障
    uint32_t v, f;
    __asm__ volatile("1: ldxr %w0, %2\n add %w0, %w0, #1\n stlxr %w1, %w0, %2\n cbnz %w1, 1b\n dmb ish" : "=&r"(v), "=&r"(f), "+Q"(*p)::"memory");
}
static inline void add_lse(uint32_t *p) {
    uint32_t v = 1;
    __asm__ volatile(".arch_extension lse\n ldaddal %w0, %w0, %1" : "+r"(v), "+Q"(*p)::"memory");
}
#else
static inline void full_mb(void) { __asm__ volatile("mfence" ::: "memory"); }
static inline uint32_t cas_llsc(uint32_t *p, uint32_t o, uint32_t n) {
    __atomic_compare_exchange_n(p, &o, n, 0, __ATOMIC_ACQUIRE, __ATOMIC_ACQUIRE);
    return o;
}
static inline uint32_t cas_lse(uint32_t *p, uint32_t o, uint32_t n) { return cas_llsc(p, o, n); }
static inline void add_llsc(uint32_t *p) {
    uint32_t v = __atomic_load_n(p, __ATOMIC_RELAXED);
    while (!__atomic_compare_exchange_n(p, &v, v + 1, 1, __ATOMIC_SEQ_CST, __ATOMIC_RELAXED)) {}
}
static inline void add_lse(uint32_t *p) { __atomic_add_fetch(p, 1, __ATOMIC_SEQ_CST); }
#endif

__attribute__((noinline)) static void slow_path(void) { sched_yield(); }

// 现在：每一步都是函数，状态在线程变量里
__attribute__((noinline)) static int o_get(void) { return *(volatile int *)&my->on; }
__attribute__((noinline)) static void o_off(void) {
    if (__atomic_load_n(&wd_on, __ATOMIC_RELAXED) && my->on) slow_path();
    if (*(volatile int *)&my->on) {
        if (!__atomic_load_n(&soft, __ATOMIC_RELAXED)) slow_path();
        barrier();
        *(volatile int *)&my->on = 0;
    }
    barrier();
}
__attribute__((noinline)) static void o_on(void) {
    if (*(volatile int *)&my->on == 1) return;
    *(volatile int *)&my->on = 1;
    barrier();
    if (!*(volatile int *)&my->open) slow_path();
    else if (__atomic_load_n(&soft, __ATOMIC_RELAXED) > 1) slow_path();
    for (;;) {
        barrier();
        if (__atomic_load_n(&my->noted, __ATOMIC_RELAXED)) slow_path();
        if (*(volatile int *)&my->pending == 0) return;
        slow_path();
    }
}
__attribute__((noinline)) static int o_set(int on) {
    int was = *(volatile int *)&my->on;
    if (was == on) return on;
    if (on) o_on();
    else o_off();
    return was;
}
static inline int i_off(void) {
    int was = *(volatile int *)&my->on;
    *(volatile int *)&my->on = 0;
    barrier();
    return was;
}
static inline void i_on(int was) {
    barrier();
    *(volatile int *)&my->on = was;
    barrier();
    if (__builtin_expect(was && (*(volatile int *)&my->noted | *(volatile int *)&my->pending), 0)) slow_path();
}

#define PAIR(name, OFF, CAS, REL, ON)                                                \
    __attribute__((noinline)) static int name##_lock(uint32_t *l) {                  \
        int f = OFF;                                                                 \
        if (__builtin_expect(CAS(l, 0, 1) != 0, 0))                                  \
            while (CAS(l, 0, 1)) slow_path();                                        \
        return f;                                                                    \
    }                                                                                \
    __attribute__((noinline)) static void name##_unlock(uint32_t *l, int f) {        \
        REL;                                                                         \
        ON;                                                                          \
    }
static inline int o_save(void) {
    int f = o_get();
    o_off();
    if (__atomic_load_n(&nap, __ATOMIC_RELAXED) > 0) slow_path();
    return f;
}
#define REL_MB (full_mb(), __atomic_store_n((uint8_t *)l, 0, __ATOMIC_RELAXED))
#define REL_RL __atomic_store_n((uint8_t *)l, 0, __ATOMIC_RELEASE)
PAIR(p_old, o_save(), cas_llsc, REL_MB, (void)o_set(f))
PAIR(p_inl, i_off(), cas_llsc, REL_MB, i_on(f))
PAIR(p_rel, i_off(), cas_llsc, REL_RL, i_on(f))
PAIR(p_lse, i_off(), cas_lse, REL_RL, i_on(f))

enum { K_OLD, K_INL, K_REL, K_LSE, K_MB, K_STLR, K_ADD, K_ADDL, K_ADDS, K_ADDSL, K_N };
static int e8_k, e8_pin;
static double e8_ns[MAXTHR];

static void e8_loop(int t) {
    my = &pc[t];
    memset(my, 0, sizeof *my);
    my->on = my->open = 1;
    if (e8_pin >= 0) set_cpu(0, e8_pin);
    uint64_t t0 = now_ns(), end = t0 + (quick ? 2 : 30) * 1000000ull, n = 0, e;
    uint32_t *l = &my->lock, *w = &my->word;
    do {
        switch (e8_k) {
#define RUN(k, X) case k: for (int i = 0; i < 500; i++) { X; } break
            RUN(K_OLD, int f = p_old_lock(l); p_old_unlock(l, f));
            RUN(K_INL, int f = p_inl_lock(l); p_inl_unlock(l, f));
            RUN(K_REL, int f = p_rel_lock(l); p_rel_unlock(l, f));
            RUN(K_LSE, int f = p_lse_lock(l); p_lse_unlock(l, f));
            RUN(K_MB, *(volatile uint32_t *)w = 1; full_mb(); __atomic_store_n(l, 0, __ATOMIC_RELAXED));
            RUN(K_STLR, *(volatile uint32_t *)w = 1; __atomic_store_n(l, 0, __ATOMIC_RELEASE));
            RUN(K_ADD, add_llsc(w));
            RUN(K_ADDL, add_lse(w));
            RUN(K_ADDS, add_llsc(shared_word));
            RUN(K_ADDSL, add_lse(shared_word));
        }
        n += 500;
        e = now_ns();
    } while (e < end);
    e8_ns[t] = (double)(e - t0) / (double)n;
}

static double e8_one(int k, int nt, int pin) {
    double v[5];
    int rounds = quick ? 1 : 3;
    e8_k = k;
    e8_pin = pin;
    for (int r = 0; r < rounds; r++) {
        par(nt, e8_loop);
        double s = 0;
        for (int i = 0; i < nt; i++) s += e8_ns[i];
        v[r] = s / nt;
    }
    return med(v, rounds);
}

static void e8(void) {
#if defined(__aarch64__)
    has_lse = (getauxval(AT_HWCAP) & (1UL << 8)) != 0;  // HWCAP_ATOMICS
#else
    has_lse = 1;
#endif
    struct { const char *name; int nt, pin; } c[] = {{"fast", 1, fast_cpu}, {"slow", 1, slow_cpu}, {"all8", 8, -1}};
    for (int i = 0; i < 3; i++) {
        if (i == 1 && slow_cpu == fast_cpu) continue;
        double r[K_ADDS];
        for (int k = 0; k < K_ADDS; k++) r[k] = !has_lse && (k == K_LSE || k == K_ADDL) ? -1 : e8_one(k, c[i].nt, c[i].pin);
        say("pair on=%s old_ns=%.1f inl_ns=%.1f inl_rel_ns=%.1f inl_lse_ns=%.1f", c[i].name, r[K_OLD], r[K_INL], r[K_REL], r[K_LSE]);
        say("insn on=%s store_mb_ns=%.1f store_rel_ns=%.1f add_llsc_ns=%.1f add_lse_ns=%.1f", c[i].name, r[K_MB], r[K_STLR], r[K_ADD], r[K_ADDL]);
    }
    for (int nt = 1; nt <= 8; nt *= 2) say("contend thr=%d llsc_ns=%.1f lse_ns=%.1f", nt, e8_one(K_ADDS, nt, -1), has_lse ? e8_one(K_ADDSL, nt, -1) : -1);
}

// ---------- E9：手机有没有给我们的线程设频率上限 ----------
// sched_getattr 给的是这个线程自己被要求的上限；整组的（cgroup）和厂商自己的办法不在里面，所以没看到不等于没有。
// 旧一点的安卓不让 App 用这个调用：会收到 SIGSYS，只丢这一项。

struct sattr {
    uint32_t size, policy;
    uint64_t flags;
    int32_t nice;
    uint32_t prio;
    uint64_t runtime, deadline, period;
    uint32_t util_min, util_max;
};

static int getattr(pid_t t, struct sattr *a) {
    memset(a, 0, sizeof *a);
    return syscall(__NR_sched_getattr, t, a, (unsigned)sizeof *a, 0U) ? errno : 0;
}

static uint32_t e9_stop, e9_up;
static pid_t e9_tid[MAXTHR];
static void *e9_thread(void *a) {
    e9_tid[(intptr_t)a] = (pid_t)syscall(__NR_gettid);
    __atomic_add_fetch(&e9_up, 1, __ATOMIC_SEQ_CST);
    while (!__atomic_load_n(&e9_stop, __ATOMIC_RELAXED)) work(10000);
    return NULL;
}

static void e9(void) {
    char cg[96] = "?", p[160], v[2][32];
    FILE *f = fopen("/proc/self/cgroup", "r");
    char l[200];
    while (f && fgets(l, sizeof l, f)) {
        char *c = strstr(l, ":cpu:");
        if (c) {
            snprintf(cg, sizeof cg, "%s", c + 5);
            cg[strcspn(cg, "\n")] = 0;
        }
    }
    if (f) fclose(f);
    for (int i = 0; i < 2; i++) {
        snprintf(p, sizeof p, "/dev/cpuctl%s/cpu.uclamp.%s", cg[0] == '/' && cg[1] ? cg : "", i ? "max" : "min");
        read_word(p, v[i], sizeof v[i]);
    }
    say("cgroup cpu=%s uclamp_min=%s uclamp_max=%s", cg, v[0], v[1]);
    struct sattr a;
    int e = getattr(0, &a);
    if (e) {
        say("getattr_err=%d", e);
        return;
    }
    pthread_t th[MAXTHR];
    int up = 0;
    for (; up < MAXTHR; up++)
        if (pthread_create(&th[up], NULL, e9_thread, (void *)(intptr_t)up)) break;
    while (__atomic_load_n(&e9_up, __ATOMIC_SEQ_CST) < (uint32_t)up) usleep(1000);
    uint32_t mn = 0, mx = 1024;
    int low = 0, n = 0, err = 0;
    for (int k = 0; k < (quick ? 2 : 10); k++) {
        usleep(200000);
        for (int i = 0; i < up; i++) {
            if ((e = getattr(e9_tid[i], &a))) err = e;
            else {
                n++;
                low += a.util_max < 1024;
                if (a.util_max < mx) mx = a.util_max;
                if (a.util_min > mn) mn = a.util_min;
            }
        }
    }
    __atomic_store_n(&e9_stop, 1, __ATOMIC_SEQ_CST);
    for (int i = 0; i < up; i++) pthread_join(th[i], NULL);
    if (n && !mx && low == n) {  // 没有这个功能的内核两个数都是 0；有的话，没设过是 1024
        say("load=8 samples=%d uclamp=none", n);
        return;
    }
    say("load=8 samples=%d size=%u util_min_max=%u util_max_min=%u below1024=%d nice=%d err=%d", n, a.size, mn, mx, low, a.nice, err);
}

// 虚拟机开着时：每 5 秒看它最忙的 30 个线程。只看跑着同一个内核程序的进程，也就是我们自己的虚拟机
#define TMAP 16384
static struct { pid_t tid; uint64_t ticks; uint32_t round; } tmap[TMAP];
static struct { pid_t tid; uint64_t d; } top[30];

static void e9vm(void) {
    int some = 0, round = 0, low_rounds = 0, looked = 0, low = 0, err = 0, procs = 0, threads = 0;
    uint32_t mx = 1024, mn = 0;
    uint64_t t0 = now_ns(), end = t0 + (uint64_t)vm_secs * 1000000000ull, tell = t0 + 10000000000ull;
    if (!vm_exe) {
        say("err=no_exe");
        return;
    }
    for (;;) {
        DIR *d = opendir("/proc");
        struct dirent *x, *y;
        char p[128], b[512];
        round++;
        procs = threads = 0;
        memset(top, 0, sizeof top);
        while (d && (x = readdir(d))) {
            int pid = atoi(x->d_name);
            if (pid <= 0) continue;
            snprintf(p, sizeof p, "/proc/%d/exe", pid);
            ssize_t n = readlink(p, b, sizeof b - 1);
            if (n <= 0) continue;
            b[n] = 0;
            if (strcmp(b, vm_exe)) continue;
            procs++;
            snprintf(p, sizeof p, "/proc/%d/task", pid);
            DIR *q = opendir(p);
            while (q && (y = readdir(q))) {
                int tid = atoi(y->d_name);
                if (tid <= 0) continue;
                snprintf(p, sizeof p, "/proc/%d/task/%d/stat", pid, tid);
                int fd = open(p, O_RDONLY | O_CLOEXEC);
                if (fd < 0) continue;
                n = read(fd, b, sizeof b - 1);
                close(fd);
                if (n <= 0) continue;
                b[n] = 0;
                char *c = strrchr(b, ')');
                unsigned long long u = 0, s = 0;
                if (!c || sscanf(c + 1, " %*c %*d %*d %*d %*d %*d %*u %*u %*u %*u %*u %llu %llu", &u, &s) != 2) continue;
                threads++;
                uint32_t h = (uint32_t)tid * 2654435761u >> 18, k = 0;
                while (k < 64 && tmap[(h + k) % TMAP].tid && tmap[(h + k) % TMAP].tid != tid && tmap[(h + k) % TMAP].round + 1 >= (uint32_t)round) k++;
                h = (h + k) % TMAP;
                uint64_t was = tmap[h].tid == tid ? tmap[h].ticks : u + s;
                tmap[h].tid = tid;
                tmap[h].ticks = u + s;
                tmap[h].round = (uint32_t)round;
                uint64_t df = u + s > was ? u + s - was : 0;
                if (!df) continue;
                int at = 0;
                for (int i = 1; i < 30; i++)
                    if (top[i].d < top[at].d) at = i;
                if (df > top[at].d) top[at].tid = tid, top[at].d = df;
            }
            if (q) closedir(q);
        }
        if (d) closedir(d);
        int l = 0;
        for (int i = 0; i < 30; i++) {
            struct sattr a;
            if (!top[i].d) continue;
            int e = getattr(top[i].tid, &a);
            if (e) {
                if (e != ESRCH) err = e;
                continue;
            }
            looked++;
            some |= a.util_max > 0;  // 内核没有这个功能时全是 0
            l += a.util_max < 1024;
            if (a.util_max < mx) mx = a.util_max;
            if (a.util_min > mn) mn = a.util_min;
        }
        low += l;
        low_rounds += l > 0;
        uint64_t t = now_ns();
        int last = t >= end || (round > 1 && !procs);
        if (last || t >= tell) {
            say("secs=%.0f rounds=%d procs=%d threads=%d looked=%d util_max_min=%u util_min_max=%u below1024=%d low_rounds=%d err=%d%s", (double)(t - t0) / 1e9, round, procs, threads, looked, mx, mn, low, low_rounds, err,
                looked && !some ? " uclamp=none" : "");
            tell = t + 60000000000ull;
        }
        if (last) return;
        usleep(quick ? 300000 : 5000000);
    }
}

// ---------- 主程序：一个一个地跑 ----------

static void on_sigsys(int sig, siginfo_t *si, void *uc) {
    (void)sig;
    (void)uc;
    say("err=seccomp nr=%d", si->si_syscall);
    _exit(31);
}

// 检查用：故意崩、故意卡、故意用不许用的。wait 还给 App 用：问手机肯不肯给别的进程的线程建性能提示
static void x_crash(void) { raise(SIGSEGV); }
static void x_hang(void) { for (;;) pause(); }
static void x_sys(void) { raise(SIGSYS); }

static const struct { const char *name; void (*fn)(void); int limit, typical; } exps[] = {
    {"e2", e2, 25, 6}, {"e3", e3, 35, 10}, {"e4", e4, 40, 21}, {"e5", e5, 15, 11}, {"e6", e6, 20, 7},
    {"e7", e7, 6, 1}, {"e8", e8, 15, 6}, {"e9", e9, 6, 3}, {"e9vm", e9vm, 0, 0},
    {"xcrash", x_crash, 5, 0}, {"wait", x_hang, 2, 0}, {"xsys", x_sys, 5, 0},
};

static volatile sig_atomic_t asked;
static void on_term(int s) { asked = s; }

// 停下的理由；NULL = 接着做
static const char *stopped(int tied) {
    if (asked) return "asked";
    if (tied) {
        struct pollfd p = {0, POLLIN, 0};
        char c;
        if (poll(&p, 1, 0) > 0 && ((p.revents & (POLLHUP | POLLERR | POLLNVAL)) || read(0, &c, 1) <= 0)) return "closed";
    }
    return NULL;
}

int main(int argc, char **argv) {
    const char *only = "e7,e5,e9,e4,e3,e7,e2,e6,e8,e7";
    int budget = 170, tied = 0;
    if (argc > 1) dir = argv[1];
    for (int i = 2; i < argc; i++) {
        const char *a = argv[i];
        if (!strncmp(a, "--only=", 7)) only = a + 7;
        else if (!strncmp(a, "--budget=", 9)) budget = atoi(a + 9);
        else if (!strncmp(a, "--up=", 5)) app_up = atof(a + 5);
        else if (!strncmp(a, "--exe=", 6)) vm_exe = a + 6;
        else if (!strncmp(a, "--secs=", 7)) vm_secs = atoi(a + 7);
        else if (!strcmp(a, "--few")) few = 1;
        else if (!strcmp(a, "--quick")) quick = 1;
        else if (!strcmp(a, "--tied")) tied = 1;
        else {
            say("err=usage arg=%d", i);
            return 2;
        }
    }
    t_main = now_ns();
    signal(SIGTERM, on_term);
    signal(SIGINT, on_term);
    prctl(PR_SET_CHILD_SUBREAPER, 1);  // 实验里的孙进程也归这里收
    find_cpus();
    struct utsname un;
    char set[64], who[64], part[64];
    uname(&un);
    for (char *q = un.release; *q; q++)
        if (*q <= ' ' || *q > '~') *q = '_';
    cpu_list(set, sizeof set, acpu, ncpu);
    read_word("/proc/self/cpuset", who, sizeof who);
    snprintf(cur, sizeof cur, "env");
    snprintf(part, sizeof part, "%ld/%ld", hw_khz[slow_cpu] / 1000, hw_khz[fast_cpu] / 1000);
    say("ver=%d arch=%s kernel=%s cpus=%s hw_mhz=%s cpuset=%s nice=%d avail_mb=%ld page=%ld quick=%d", VER, ARCH, un.release, set, part, who, getpriority(PRIO_PROCESS, 0), meminfo_mb("MemAvailable"), sysconf(_SC_PAGESIZE), quick);
    if (sysconf(_SC_PAGESIZE) != (long)PG) {
        say("err=page_size");
        return 2;
    }
    const char *why = NULL;
    for (const char *s = only; *s && !why;) {
        size_t n = strcspn(s, ",");
        int k = -1;
        for (size_t i = 0; i < sizeof exps / sizeof *exps; i++)
            if (strlen(exps[i].name) == n && !strncmp(exps[i].name, s, n)) k = (int)i;
        snprintf(cur, sizeof cur, "%.*s", (int)(n < 7 ? n : 7), s);
        s += n + (s[n] == ',');
        if (k < 0) {
            say("skip reason=unknown");
            continue;
        }
        double used = (double)(now_ns() - t_main) / 1e9, left = budget - used;
        double limit = exps[k].limit ? exps[k].limit : vm_secs + 15;
        if (left < exps[k].typical + 1) {
            say("skip reason=budget left_s=%.0f", left);
            continue;
        }
        if (limit > left) limit = left;
        say("begin limit_s=%.0f", limit);
        uint64_t t = now_ns();
        pid_t p = fork();
        if (p == 0) {
            setpgid(0, 0);
            prctl(PR_SET_PDEATHSIG, SIGKILL);
            signal(SIGTERM, SIG_DFL);
            signal(SIGINT, SIG_DFL);
            struct sigaction sa;
            memset(&sa, 0, sizeof sa);
            sa.sa_sigaction = on_sigsys;
            sa.sa_flags = SA_SIGINFO;
            sigaction(SIGSYS, &sa, NULL);
            exps[k].fn();
            _exit(0);
        }
        if (p < 0) {
            say("end=nofork errno=%d", errno);
            continue;
        }
        setpgid(p, p);  // 两边都设，谁先都行
        int st = 0, over = 0;
        while (waitpid(p, &st, WNOHANG) != p) {
            if (!over && ((why = stopped(tied)) || (double)(now_ns() - t) / 1e9 > limit)) {
                over = 1;
                kill(-p, SIGKILL);
            }
            usleep(20000);
        }
        kill(-p, SIGKILL);  // 它留下的（正常做完时没有）
        for (int i = 0; i < 100; i++) {  // 收干净再做下一个，不然还占着核
            pid_t c = waitpid(-1, NULL, WNOHANG);
            if (c < 0) break;
            if (c == 0) usleep(10000);
        }
        double ms = (double)(now_ns() - t) / 1e6;
        if (why) say("end=stopped ms=%.0f", ms);
        else if (over) say("end=timeout ms=%.0f", ms);
        else if (WIFSIGNALED(st)) say("end=signal sig=%d ms=%.0f", WTERMSIG(st), ms);
        else say("end=%s ms=%.0f", WEXITSTATUS(st) == 0 ? "ok" : WEXITSTATUS(st) == 31 ? "seccomp" : "error", ms);
    }
    snprintf(cur, sizeof cur, "done");
    say("%s ms=%.0f", why ? why : "all", (double)(now_ns() - t_main) / 1e6);
    return 0;
}
