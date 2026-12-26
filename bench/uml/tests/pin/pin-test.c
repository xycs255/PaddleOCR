// SPDX-License-Identifier: GPL-2.0
/*
 * 用户态检验：把补丁后的 cohost_hand()/cohost_park()/cohost_pin 那一段原样抠出来（extract.py），在电脑上真的跑起来。
 * 任务各是一个进程（self_home 非空），每个「虚拟核」另有一个线程当主进程的虚拟核线程（self_home 为空，管空闲）。
 * 程序的数据段换成共享映射，和内核映像一样，所以里面的静态变量各进程看到的是同一份。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/seccomp.h>
#include <pthread.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <fcntl.h>

#include "x-os.h"
#define UML_LONGJMP(b, v) __builtin_longjmp_(b, v)
#define __builtin_longjmp_(b, v) longjmp(*(jmp_buf *)(b), v)
#define UML_SETJMP(b) setjmp(*(jmp_buf *)(b))
static __thread unsigned long clocks_n, sys_n;	/* what the code under test asks the host */
static inline unsigned long long os_spin_now(void) { clocks_n++; struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ULL + t.tv_nsec; }
static inline unsigned long long os_spin_freq(void) { return 1000000000ULL; }
static inline void os_spin_relax(void) { __asm__ volatile("" ::: "memory"); }
static __thread int curr_cpu;
int uml_curr_cpu(void) { return curr_cpu; }
void os_set_curr_cpu(int cpu) { curr_cpu = cpu; }
int cohost_prof_on;
static void cohost_prof_hand(int cpu, unsigned long long t) { }
static void cohost_prof_replay(int cpu) { }
static void os_ipi_recheck(int cpu) { }
static void os_cohost_svc_drop(void) { }
static int cpu_tid[64];
int os_cpu_tid(int cpu) { return cpu_tid[cpu]; }
static unsigned long long ttat[64];
unsigned long long os_timer_due(int cpu) { return 0; }
static void os_timer_hand_off(int cpu, unsigned long long *at, unsigned long long *iv) { *at = ttat[cpu]; *iv = 0; }
static void os_timer_take(int cpu, unsigned long long v, unsigned long long iv) { ttat[cpu] = os_spin_now() + v; }
static __thread volatile int irq_off = 1, tick_pending;
int os_alarm_take_pending(void)
{
	int had = tick_pending; tick_pending = 0;
	struct timespec zero = { 0, 0 }; sigset_t set;
	sigemptyset(&set); sigaddset(&set, SIGALRM);
	return syscall(SYS_rt_sigtimedwait, &set, NULL, &zero, _NSIG / 8) == SIGALRM ? 2 : had;
}
static int reaper_tid, reaper_ncpus;
static struct { int tasks; } reg[256];
static __thread int self_reg = -1;
unsigned long long os_spin_ticks(long us);
int os_spin_limit(void);
int os_spin_lease(unsigned long long now, unsigned long long until);
void os_spin_unlease(int lease, unsigned long long until);
int os_spin_worth(struct os_spin_hist *h);
void os_spin_learn(struct os_spin_hist *h, int spun, long long waited, long long limit);
static void __attribute__((noreturn)) park_kernel_thread(struct os_cohost_home *to, void *resume, int cpu);
#define syscall(...) (sys_n++, syscall(__VA_ARGS__))
#include "x-cohost.c"
#undef syscall
static void kvm_catch_up(void) { }
static void __attribute__((noreturn)) cohost_thread_exit(void) { syscall(SYS_exit_group, 0); __builtin_unreachable(); }
static void __attribute__((noreturn)) reaper_take_cpu(void) { abort(); }
static void __attribute__((noreturn)) park_kernel_thread(struct os_cohost_home *to, void *resume, int cpu)
{
	if (to) cohost_hand(to, resume, cpu);
	cohost_park(&cpu_home[cpu]);
}

#define MAXT 40
/* um_lock_nap_us=: the wait for a lock, as the kernel has it, and a nap as os_spin_nap()'s */
int um_lock_nap_us = 100;
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define __always_inline inline __attribute__((always_inline))
#define cpu_relax() __asm__ volatile("pause" ::: "memory")
#define NSEC_PER_USEC 1000L
#define min(a, b) ((a) < (b) ? (a) : (b))
#define os_prof_clock() os_spin_now()
#define os_prof_ns(t) (t)
#define _Q_LOCKED_VAL 1
struct qspinlock { int val; };
#define atomic_read(p) __atomic_load_n(p, __ATOMIC_RELAXED)
#define atomic_set(p, v) __atomic_store_n(p, v, __ATOMIC_RELAXED)
#define atomic_try_cmpxchg_acquire(p, o, n) __atomic_compare_exchange_n(p, o, n, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)
static unsigned long naps, locks, bad_lock;
enum { UM_NAPS, UM_NAP_TICKS };
#define um_prof_add(i, n) ((i) == UM_NAPS ? (void) __atomic_fetch_add(&naps, 1, 0) : (void) 0)
static void os_spin_nap(void) { struct timespec t = { 0, 40000 }; nanosleep(&t, NULL); }
#include "x-nap.c"
static struct qspinlock biglock; static int lock_owner;
static struct { struct os_cohost_home home; jmp_buf jb; int cpu_back; } task[MAXT];
static jmp_buf idle_jb[8];
static struct { int list[16], n; unsigned rnd; unsigned long hops; int owner, lock; unsigned long idles; } vc[8];
static int G = 3, P = 6, W = 20, spare[3], go, stop_dead, idle_pm = 100;
static int quiet;	/* only the first two of each CPU get it, the others wait on */
static unsigned long bad_owner, bad_mask, bad_wide, bad_stay, checks, ticks_n, work_n, deaths;
static double loops_us;
static int all_cpus;

static unsigned rnd(int g) { vc[g].rnd = vc[g].rnd * 1103515245u + 12345u; return vc[g].rnd >> 8; }
static void burn(long n) { while (n-- > 0) __asm__ volatile("" ::: "memory"); }
static void check(struct os_cohost_home *h, int g, int id)
{
	cpu_set_t c; int n, pin = h->pin;
	if (__atomic_exchange_n(&vc[g].owner, id, __ATOMIC_ACQ_REL) != 0) __atomic_fetch_add(&bad_owner, 1, 0);
	if (rnd(g) % 16) return;
	__atomic_fetch_add(&checks, 1, 0);
	sched_getaffinity(0, sizeof c, &c); n = CPU_COUNT(&c);
	if (pin != h->pin) return;		/* 时钟刚好放宽了 */
	if (pin > 0 ? n != 1 || !CPU_ISSET(pin - 1, &c) : pin || n != all_cpus) __atomic_fetch_add(&bad_mask, 1, 0);
	if (cohost_pin <= 0 && n != all_cpus) __atomic_fetch_add(&bad_wide, 1, 0);
}
static void irq_on(void) { irq_off = 0; if (tick_pending) { tick_pending = 0; os_cohost_timer_set(4000000, 0); } }
static int use_lock;
/* a task's work under a lock that all of them want: at times it is longer than the wait before a nap */
static void with_lock(int me)
{
	int zero = 0;

	if (!use_lock) return;
	if (!__atomic_compare_exchange_n(&biglock.val, &zero, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) um_virt_spin_lock(&biglock);
	if (__atomic_exchange_n(&lock_owner, me, __ATOMIC_RELAXED)) __atomic_fetch_add(&bad_lock, 1, 0);
	burn((long) ((me * 7 + locks % 97 == 0 ? 400 : 4) * loops_us)); locks++;
	if (__atomic_exchange_n(&lock_owner, 0, __ATOMIC_RELAXED) != me) __atomic_fetch_add(&bad_lock, 1, 0);
	__atomic_store_n(&biglock.val, 0, __ATOMIC_RELEASE);
}
static void let_go(int g) { irq_off = 1; __atomic_store_n(&vc[g].owner, 0, __ATOMIC_RELEASE); }
static void on_tick(int s, siginfo_t *si, void *u)
{
	int e = errno;
	if (si->si_code != SI_TIMER) return;
	__atomic_fetch_add(&ticks_n, 1, 0);
	if (cohost_pin | os_pin_used) os_cohost_pin_tick();
	/* 和内核一样：关着中断时只记下，开中断才重设时钟 */
	if (irq_off) tick_pending = 1; else os_cohost_timer_set(4000000, 0);
	errno = e;
}
static void task_main(int me)
{
	struct sigaction sa = { .sa_sigaction = on_tick, .sa_flags = SA_SIGINFO | SA_RESTART };
	volatile int g;
	prctl(PR_SET_PDEATHSIG, SIGKILL);
	sigaction(SIGALRM, &sa, NULL);
	self_home = &task[me].home; self_reg = me; own_timer = -1; own_timer_create();
	self_home->pid = getpid(); self_home->tid = gettid();
	__atomic_fetch_add(&go, 1, __ATOMIC_ACQ_REL);
	if (setjmp(task[me].jb) == 0) cohost_park(self_home);
	for (;;) {
		int k, to;
		g = self_cpu; check(self_home, g, me + 1); irq_on();
		burn((long)((rnd(g) % 400 == 0 ? 9000 : W / 4 + rnd(g) % (W * 3 / 2)) * loops_us)); with_lock(me + 1);	/* 偶尔跑 9 毫秒，让时钟来 */
		__atomic_fetch_add(&work_n, 1, 0); vc[g].hops++;
		k = rnd(g) % (quiet ? 2 : vc[g].n);
		if (!quiet && rnd(g) % 100 < 5) vc[g].list[k] = __atomic_exchange_n(&spare[rnd(g) % 3], vc[g].list[k], __ATOMIC_ACQ_REL);
		if (stop_dead && vc[g].n > 2) {		/* 任务死了：交出去，退出 */
			to = vc[g].list[k]; vc[g].list[k] = vc[g].list[--vc[g].n];
			__atomic_fetch_add(&deaths, 1, 0); let_go(g);
			os_cohost_switch(NULL, &task[to].home, &task[to].jb, g, 1);
		}
		if (rnd(g) % 1000 < (unsigned)idle_pm) {	/* 没活了：给主进程的虚拟核线程，它睡一下再挑一个 */
			vc[g].list[vc[g].n++] = me; let_go(g);
			os_cohost_switch(&task[me].jb, NULL, &idle_jb[g], g, 0);
			continue;
		}
		to = vc[g].list[k]; vc[g].list[k] = me; let_go(g);
		os_cohost_switch(&task[me].jb, &task[to].home, &task[to].jb, g, 0);
	}
}
static void *cpu_main(void *p)
{
	int g = (long)p, to, k;
	curr_cpu = self_cpu = g; cpu_tid[g] = gettid(); prctl(PR_SET_TIMERSLACK, 1000);
	while (__atomic_load_n(&go, __ATOMIC_ACQUIRE) < 1000) usleep(200);
	ttat[g] = os_spin_now() + 4000000;
	for (;;) {
		struct timespec ts = { 0, 200000 };
		check(&cpu_home[g], g, 1000 + g);
		os_cohost_pin_idle(1); nanosleep(&ts, NULL); os_cohost_pin_idle(0);
		vc[g].idles++; k = rnd(g) % (quiet ? 2 : vc[g].n); to = vc[g].list[k];
		if (quiet && k < vc[g].n - 1) memmove(&vc[g].list[k], &vc[g].list[k + 1], (vc[g].n - 1 - k) * sizeof(int)), vc[g].n--;
		else vc[g].list[k] = vc[g].list[--vc[g].n];
		let_go(g);
		os_cohost_switch(&idle_jb[g], &task[to].home, &task[to].jb, g, 0);
	}
	return NULL;
}
extern char __data_start[], _end[];
static void share_data(void)
{
	unsigned long a = (unsigned long)__data_start & ~4095UL, e = ((unsigned long)_end + 4095) & ~4095UL;
	int fd = memfd_create("d", 0);
	if (fd < 0 || ftruncate(fd, e - a) || pwrite(fd, (void *)a, e - a, 0) != (long)(e - a) ||
	    mmap((void *)a, e - a, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, 0) == MAP_FAILED) { perror("share"); exit(2); }
}
/* on, and off again: like never on. The tick and the idle loop ask the host nothing, and nothing is counted */
static void off_again(void)
{
	struct os_pin_core c;
	unsigned long ticks0, sys0;
	unsigned long long gap0;
	cpu_set_t use;
	int at, i;
#define TELL(...) do { printf("BAD: " __VA_ARGS__); fflush(stdout); _exit(1); } while (0)
	cpu_tid[0] = gettid(); reaper_tid = gettid(); reaper_ncpus = 1;
	sched_getaffinity(0, sizeof use, &use); all_cpus = CPU_COUNT(&use);
	cohost_pin = 1;
	for (i = 0; i < 5; i++) { os_cohost_pin_tick(); usleep(1000); }
	at = pin_getcpu();
	pin_set(&pin_cpu[0], &cpu_home[0], 0, at);
	sched_getaffinity(0, sizeof use, &use);
	if (CPU_COUNT(&use) != 1 || !os_pin_used) TELL("test: not bound\n");
#define SUM() for (ticks0 = gap0 = i = 0; i < 64; i++) { os_cohost_pin_core(i, &c); ticks0 += c.ticks; gap0 += c.gap_ns; }
	SUM(); if (!ticks0) TELL("test: no ticks counted\n");
	for (int how = 0; how < 2; how++) {	/* the tick, or the idle loop, is what lets go */
		unsigned long t1 = ticks0; unsigned long long g1 = gap0;

		cohost_pin = 1; pin_set(&pin_cpu[0], &cpu_home[0], 0, at); cohost_pin = 0;
		if (how) os_cohost_pin_idle(1), os_cohost_pin_idle(0); else os_cohost_pin_tick();
		sched_getaffinity(0, sizeof use, &use);
		if (CPU_COUNT(&use) != all_cpus || cpu_home[0].pin) TELL("off, and still bound\n");
		usleep(30000);
		sys_n = clocks_n = 0;
		for (i = 0; i < 100; i++) os_cohost_pin_tick();
		if (sys_n + clocks_n) TELL("off, and 100 ticks make %lu system calls and look at the clock %lu times\n", sys_n, clocks_n);
		for (i = 0; i < 100; i++) os_cohost_pin_idle(1), os_cohost_pin_idle(0);
		if (sys_n + clocks_n) TELL("off, and 100 idle waits make %lu system calls and look at the clock %lu times\n", sys_n, clocks_n);
		/* on again: what went by meanwhile is not a wait */
		cohost_pin = 1; os_cohost_pin_tick(); SUM();
		if (ticks0 != t1 || gap0 != g1) TELL("off, and %lu ticks were counted, %llu ns\n", ticks0 - t1, gap0 - g1);
	}
	printf("off again: 200 ticks and 200 idle waits without a system call\n"); fflush(stdout);
	_exit(0);
}
int main(int argc, char **argv)
{
	if (argc > 1 && !strcmp(argv[1], "off")) off_again();
	int noise = argc > 2 ? atoi(argv[2]) : 0, ms = argc > 3 ? atoi(argv[3]) : 1200, i, g, pids[MAXT + 2], np = 0; pthread_t t;
	struct os_pin_stats s; struct os_pin_core c; unsigned long long n = 0, sum = 0, st = 0, gap = 0, slow = 0; cpu_set_t use;
	int toggle = argc > 4 && !strcmp(argv[4], "toggle"), dead = argc > 4 && !strcmp(argv[4], "dead");
	setvbuf(stdout, NULL, _IONBF, 0);
	share_data(); use_lock = getenv("LOCK") ? atoi(getenv("LOCK")) : 0;
	cohost_pin = argc > 1 ? atoi(argv[1]) : 0;
	if (getenv("PARK")) { cohost_park_us = atoi(getenv("PARK")); cohost_prewake = 1; }
	sched_getaffinity(0, sizeof use, &use); all_cpus = CPU_COUNT(&use);
	reaper_tid = gettid(); reaper_ncpus = G;
	if (getenv("FAIL")) {			/* 手机不许设绑核：EPERM，应当自己关掉、照旧能跑 */
		struct sock_filter f[] = { BPF_STMT(BPF_LD | BPF_W | BPF_ABS, 0), BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sched_setaffinity, 0, 1),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | atoi(getenv("FAIL"))), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW) };
		struct sock_fprog p = { 4, f };
		prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0); prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &p);
	}
	for (i = 0; i < 20; i++) { unsigned long long a = os_spin_now(); burn(200000); double x = 2e8 / (os_spin_now() - a); if (x > loops_us) loops_us = x; }
	for (i = 0; i < G * P + 3; i++) reg[i].tasks = 1;
	for (g = 0; g < G; g++) { vc[g].rnd = 7 + g * 991; for (i = 0; i < P; i++) vc[g].list[vc[g].n++] = g * P + i; }
	for (i = 0; i < 3; i++) spare[i] = G * P + i;
	for (i = 0; i < G * P + 3; i++) if (!(pids[np++] = fork())) task_main(i);
	for (i = 0; i < noise; i++) if (!(pids[np++] = fork())) { prctl(PR_SET_PDEATHSIG, SIGKILL); for (;;) { unsigned long long e = os_spin_now() + 2000000; while (os_spin_now() < e); usleep(3000); } }
	while (__atomic_load_n(&go, __ATOMIC_ACQUIRE) < G * P + 3) usleep(1000);
	for (g = 0; g < G; g++) pthread_create(&t, NULL, cpu_main, (void *)(long)g);
	usleep(20000); __atomic_store_n(&go, 1000, __ATOMIC_RELEASE);
	if (toggle) for (i = 0; i < 8; i++) { usleep(ms * 125); cohost_pin = (int[]){ 0, 2, -1, 1, 0, 1, 2, 0 }[i]; }
	usleep(ms * 1000);
	if (dead) { stop_dead = 1; usleep(300000); }
	if (argc > 4 && !strcmp(argv[4], "quiet")) {
		/* whoever gave its CPU away after a short turn, and then waits: loose before long */
		unsigned long was = 0;

		idle_pm = 0; quiet = 1; usleep(30000);
		for (int wait = 0; ; wait += 20) {
			for (bad_stay = 0, i = 0; i < G * P + 3; i++) {
				if (task[i].home.wake != 2) continue;
				sched_getaffinity(pids[i], sizeof use, &use);
				/* asleep, bound, and not one of those that go on */
				bad_stay += CPU_COUNT(&use) != all_cpus && task[i].home.wake == 2;
				was += pin_parked != 0;
			}
			if (bad_stay <= (cohost_pin > 0 ? 2 * G : 0) && was) break;
			if (wait > 1500) { printf("BAD: %lu threads that wait are bound for good, %lu were let loose\n", bad_stay, pin_parked); break; }
			usleep(20000);
		}
		if (bad_stay <= 2 * G) bad_stay = 0;
		if (!pin_parked) bad_stay = 1;
	}
	os_cohost_pin_stats(&s);
	for (i = 0; i < 64; i++) { os_cohost_pin_core(i, &c); n += c.hands; sum += c.hand_ns; st += c.stolen_ns; gap += c.gap_ns; slow += c.slow; }
	printf("pin %2d park %3ld noise %d switches %6llu avg_us %6.1f slow%% %5.2f hist %lu %lu %lu %lu %lu sets %lu miss %lu aside %lu relax %lu nobetter %lu fails %lu err %d stolen_ms %llu gap_ms %llu | work %lu ticks %lu deaths %lu checks %lu | locks %lu naps %lu | parked %lu | BAD owner %lu mask %lu wide %lu lock %lu stay %lu\n",
	       cohost_pin, cohost_park_us, noise, n, n ? sum / 1000.0 / n : 0, n ? 100.0 * slow / n : 0, s.hist[0], s.hist[1], s.hist[2], s.hist[3], s.hist[4], s.sets, s.misses, s.asides, s.relaxes, s.no_better, s.fails, s.err, st / 1000000, gap / 1000000, work_n, ticks_n, deaths, checks, locks, naps, pin_parked, bad_owner, bad_mask, bad_wide, bad_lock, bad_stay);

	for (i = 0; i < np; i++) kill(pids[i], SIGKILL);
	_exit(bad_owner || bad_mask || bad_wide || bad_lock || bad_stay);
}
