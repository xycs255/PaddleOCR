/*
 * idlewake_test.c - um_idle_sig (patch 0197) on the machine's own signals: see check-idlewake.sh.
 *
 * Eight host threads are the CPUs of a kernel process and go round an idle loop with the kernel's own code:
 * interrupts off, os_idle_sleep(), interrupts on. Checked are:
 *  - one alone: what comes in the gap between the last look for work and the sleep, came before, or is
 *    still on its way, ends the sleep, is said to be what it was, and is worked off once interrupts are on;
 *  - who else wakes: signals for one CPU and the host's count of the other seven's sleeps, both ways;
 *  - N signals each in that very gap and at any time, also while the switches are turned: none is lost;
 *  - what the profile's line says.
 * Whatever is asked for has two seconds to be done. guard() ends the test if it is not.
 */
#include "shim.h"

#define LIMIT_NS 2000000000ULL
enum { IPI, TICK, IO, CHLD, KINDS };
static const char *const kind_name[KINDS] = { "IPI", "timer", "SIGIO", "SIGCHLD" };

static struct cpu {
	pthread_t th;
	timer_t timer;
	int tid;
	unsigned int asked[KINDS], done[KINDS];
	unsigned long long since;		/* what was asked last is waited for since then; 0: nothing */
	int need, count[4];
} __attribute__((aligned(128))) cpus[NCPU];
static __thread int in_sleep;
static __thread unsigned int seed;
static int stop_all, stop_senders;
static const char *phase = "start";

static void fail(const char *what, int cpu, long n)
{
	printf("FAIL: %s: %s (CPU %d, %ld; um_idle_sig %d, um_soft_ipi %d)\n", phase, what, cpu, n, um_idle_sig, um_soft_ipi);
	fflush(stdout);
	_exit(1);
}
static unsigned int rnd(void)
{
	seed = seed * 1103515245 + 12345;
	return seed >> 16;
}
static void spin_ns(unsigned int ns)
{
	unsigned long long t = now_ns();

	while (now_ns() - t < ns)
		os_spin_relax();
}

/* ---- the kernel's side ---- */

static void did(int cpu, int kind)
{
	__atomic_store_n(&cpus[cpu].done[kind], __atomic_load_n(&cpus[cpu].asked[kind], __ATOMIC_ACQUIRE), __ATOMIC_RELEASE);
}
static void not_asleep(const char *what)
{
	if (in_sleep || signals_enabled)
		fail(what, __curr_cpu, in_sleep);
}
void uml_ipi_handler(int vector)
{
	not_asleep("an IPI's work is done in the idle sleep, or with interrupts on");
	did(__curr_cpu, IPI);
}
int uml_ipi_idle(unsigned int vectors)		/* the end of the poll: a reschedule is what the loop does anyway */
{
	if (vectors != 1)
		return 0;
	did(__curr_cpu, IPI);
	return 1;
}
int uml_need_resched(void) { return __atomic_load_n(&cpus[__curr_cpu].need, __ATOMIC_ACQUIRE); }
void timer_handler(int sig, void *si, void *regs)
{
	not_asleep("a tick is worked off in the idle sleep, or with interrupts on");
	did(__curr_cpu, TICK);
}
void sig_handler_common(int sig, void *si, void *mc, int en)
{
	not_asleep("a SIGIO is worked off in the idle sleep, or with interrupts on");
	if (__curr_cpu)
		fail("SIGIO on another CPU than 0", __curr_cpu, sig);
	did(0, sig == SIGIO ? IO : CHLD);
}
void sigchld_handler(int sig, void *si, void *regs, void *mc) { sig_handler_common(SIGCHLD, si, mc, 0); }

static void cpu_setup(int cpu)
{
	static char alt[NCPU + 1][64 << 10];
	stack_t ss = { .ss_sp = alt[cpu], .ss_size = sizeof(alt[cpu]) };
	struct sigevent ev = { .sigev_notify = SIGEV_THREAD_ID, .sigev_signo = SIGALRM };
	sigset_t s;

	seed = 1 + cpu * 7919;
	__curr_cpu = cpu;
	sigaltstack(&ss, NULL);
	os_signals_thread_reset();
	ev._sigev_un._tid = gettid();
	if (timer_create(CLOCK_MONOTONIC, &ev, &cpus[cpu].timer))
		fail("timer_create()", cpu, errno);
	os_idle_prepare();
	sigfillset(&s);
	sigdelset(&s, SIGALRM);
	sigdelset(&s, SIGSEGV);
	if (!cpu) {
		sigdelset(&s, SIGIO);
		sigdelset(&s, SIGCHLD);
	}
	pthread_sigmask(SIG_SETMASK, &s, NULL);
	__atomic_store_n(&cpu_tids[cpu], gettid(), __ATOMIC_SEQ_CST);
	__atomic_store_n(&cpus[cpu].tid, gettid(), __ATOMIC_SEQ_CST);
}

static void handlers_in(void)
{
	struct sigaction a = { .sa_sigaction = hard_handler, .sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART };

	sigaddset(&a.sa_mask, SIGIO);
	sigaddset(&a.sa_mask, SIGWINCH);
	sigaddset(&a.sa_mask, SIGALRM);
	sigaddset(&a.sa_mask, SIGCHLD);
	sigaction(SIGALRM, &a, NULL);
	sigaction(SIGIO, &a, NULL);
	sigaction(SIGCHLD, &a, NULL);
	a.sa_sigaction = ipi_sig_handler;
	sigfillset(&a.sa_mask);
	sigaction(IPI_SIGNAL, &a, NULL);
}

/* ---- asking ---- */

static void want(int cpu, int kind) { __atomic_add_fetch(&cpus[cpu].asked[kind], 1, __ATOMIC_ACQ_REL); }
static void ask_ipi(int cpu, int vector)
{
	want(cpu, IPI);
	if (!vector)
		__atomic_store_n(&cpus[cpu].need, 1, __ATOMIC_RELEASE);
	if (os_send_ipi(cpu, vector))
		fail("os_send_ipi()", cpu, errno);
}
static void ask_tick(int cpu, long ns)
{
	struct itimerspec its = { .it_value.tv_nsec = ns };

	want(cpu, TICK);
	timer_settime(cpus[cpu].timer, 0, &its, NULL);
}
static void ask_io(int kind)
{
	want(0, kind);
	kill(getpid(), kind == IO ? SIGIO : SIGCHLD);
}
static int all_done(int cpu)
{
	int k;

	for (k = 0; k < KINDS; k++)
		if (__atomic_load_n(&cpus[cpu].done[k], __ATOMIC_ACQUIRE) != __atomic_load_n(&cpus[cpu].asked[k], __ATOMIC_ACQUIRE))
			return 0;
	return 1;
}
static void clock_on(int cpu) { __atomic_store_n(&cpus[cpu].since, now_ns(), __ATOMIC_RELEASE); }
static void clock_off(int cpu) { __atomic_store_n(&cpus[cpu].since, 0, __ATOMIC_RELEASE); }
static void await(int cpu, int kind)
{
	int n = 0;

	while (__atomic_load_n(&cpus[cpu].done[kind], __ATOMIC_ACQUIRE) != __atomic_load_n(&cpus[cpu].asked[kind], __ATOMIC_ACQUIRE)) {
		if (++n > 200)
			sched_yield();
		os_spin_relax();
	}
}
static void *guard(void *arg)
{
	int c;

	for (;;) {
		usleep(50000);
		for (c = 0; c < NCPU; c++) {
			unsigned long long t = __atomic_load_n(&cpus[c].since, __ATOMIC_ACQUIRE);

			if (t && now_ns() - t > LIMIT_NS)
				fail("nothing for two seconds: a signal is lost, or slept through", c, all_done(c));
		}
	}
	return NULL;
}

/* ---- one CPU alone ---- */

static void gap_ipi(void) { ask_ipi(0, 1); }
static void gap_tick(void) { want(0, TICK); syscall(__NR_tgkill, getpid(), gettid(), SIGALRM); }
static void gap_timer(void) { ask_tick(0, 1); spin_ns(20000); }
static void gap_io(void) { want(0, IO); syscall(__NR_tgkill, getpid(), gettid(), SIGIO); }
static void gap_chld(void) { want(0, CHLD); syscall(__NR_tgkill, getpid(), gettid(), SIGCHLD); }
static void gap_ipi_tick(void) { gap_tick(); gap_ipi(); }
static void gap_two_ipis(void) { ask_ipi(0, 1); ask_ipi(0, 2); }
static void gap_tick_io(void) { gap_io(); gap_tick(); }
static void gap_resched(void) { ask_ipi(0, 0); }
static void gap_later(void) { ask_tick(0, 3000000); }
static void gap_stale(void) { ipi_signal(getpid(), gettid(), 0); }
static void nothing(void) { }

static void mask_is_right(int cpu)
{
	sigset_t cur;

	pthread_sigmask(SIG_SETMASK, NULL, &cur);
	if (ipi_open && sigismember(&cur, IPI_SIGNAL))
		fail("after a sleep the IPI is blocked, and ipi_open says it is not", cpu, 0);
	if (sigismember(&cur, SIGALRM) || sigismember(&cur, SIGIO) != !!cpu || sigismember(&cur, SIGCHLD) != !!cpu)
		fail("after a sleep the mask is another one", cpu, 0);
}

/* gap 0: before it is called, 1: after the last look, 2: with no signal, only the bit */
static void once(const char *name, void (*f)(void), int gap, int why, int empties)
{
	unsigned long a[3], b[3];
	int got;

	phase = name;
	block_signals();
	os_idle_stats(&a[0], &a[1], &a[2]);
	if (gap)
		before_sleep = f;
	else
		f();
	if (gap == 2) {
		before_sleep = NULL;
		want(0, IPI);
		__atomic_fetch_or(&ipi_pending[0], 2, __ATOMIC_SEQ_CST);
	}
	clock_on(0);
	in_sleep = 1;
	got = os_idle_sleep();
	in_sleep = 0;
	before_sleep = NULL;
	mask_is_right(0);
	unblock_signals();
	if (gap == 2 && !all_done(0))
		fail("an IPI's bit was seen, and nothing will come of it", 0, got);
	while (!all_done(0))
		;
	clock_off(0);
	cpus[0].need = 0;
	os_idle_stats(&b[0], &b[1], &b[2]);
	if (got != why)
		fail("ended for another reason (NONE, TIMER, IPI, IO)", why, got);
	if (b[2] - a[2] != empties)
		fail("sleeps that ended for nothing", empties, b[2] - a[2]);
	if (b[0] - a[0] != (gap == 1 && um_soft_ipi && um_idle_sig) || b[1] - a[1] != (gap == 1 && !(um_soft_ipi && um_idle_sig)))
		fail("sleeps counted, by signal or by signalfd", b[0] - a[0], b[1] - a[1]);
}

static void *alone(void *arg)
{
	int soft, sig, i;

	cpu_setup(0);
	for (soft = 0; soft < 3; soft++)
		for (sig = 0; sig < 2; sig++) {
			um_soft_ipi = soft;
			um_idle_sig = sig;
			unblock_signals();
			for (i = 0; i < 50; i++) {
				once("an IPI in the gap", gap_ipi, 1, OS_IDLE_IPI, 0);
				once("a reschedule in the gap", gap_resched, 1, OS_IDLE_IPI, 0);
				once("two IPIs in the gap", gap_two_ipis, 1, OS_IDLE_IPI, 0);
				once("a tick in the gap", gap_tick, 1, OS_IDLE_TIMER, 0);
				once("the timer in the gap", gap_timer, 1, OS_IDLE_TIMER, 0);
				once("a SIGIO in the gap", gap_io, 1, OS_IDLE_IO, 0);
				once("a SIGCHLD in the gap", gap_chld, 1, OS_IDLE_IO, 0);
				once("an IPI and a tick in the gap", gap_ipi_tick, 1, OS_IDLE_IPI, 0);
				once("a tick and a SIGIO in the gap", gap_tick_io, 1, OS_IDLE_TIMER, 0);
				once("the timer, later", gap_later, 1, OS_IDLE_TIMER, 0);
				once("a tick before", gap_tick, 0, OS_IDLE_NONE, 0);
				once("a SIGIO before", gap_io, 0, OS_IDLE_NONE, 0);
				once("a reschedule before", gap_resched, 0, OS_IDLE_NONE, 0);
				/* with interrupts off for real it is only the signalfd that sees this one */
				if (soft)
					once("an IPI before", gap_ipi, 0, OS_IDLE_NONE, 0);
				if (soft && sig) {
					once("an IPI's signal is yet to come", nothing, 2, OS_IDLE_NONE, 0);
					once("an IPI that is worked off already", gap_stale, 1, OS_IDLE_IO, 1);
				}
			}
			block_signals();
		}
	timer_delete(cpus[0].timer);
	close(wake_signals);
	return NULL;
}

/* ---- all of them ---- */

static int hook_left[NCPU];		/* signals this CPU still sends to itself, each in the gap */
static int gap_noise;
static __thread int skipped;		/* the poll looks first: the same signal must also come behind it */
static void gap_any(void)
{
	int c = __curr_cpu;

	if (gap_noise) {
		if (rnd() & 1)
			spin_ns(rnd() % 3000);
		return;
	}
	if (um_idle_poll_us && !skipped && (rnd() & 1)) {
		skipped = 1;
		return;
	}
	switch (rnd() % (c ? 5 : 7)) {
	case 0: ask_ipi(c, 0); break;
	case 1: ask_ipi(c, 1 + rnd() % 5); break;
	case 2: want(c, TICK); syscall(__NR_tgkill, getpid(), gettid(), SIGALRM); break;
	case 3: ask_tick(c, 1 + rnd() % 2000); break;
	case 4: ask_tick(c, 1); ask_ipi(c, 1); break;
	case 5: gap_io(); break;
	default: gap_chld();
	}
}

static void *cpu_main(void *arg)
{
	int c = (struct cpu *) arg - cpus;
	unsigned int n = 0;

	cpu_setup(c);
	unblock_signals();
	while (!__atomic_load_n(&stop_all, __ATOMIC_ACQUIRE)) {
		if (hook_left[c]) {
			before_sleep = gap_any;
			skipped = 0;
			clock_on(c);
		} else {
			before_sleep = gap_noise ? gap_any : NULL;
		}
		block_signals();
		if (!uml_need_resched()) {
			in_sleep = 1;
			cpus[c].count[os_idle_sleep()]++;
			in_sleep = 0;
			if (!(++n & 15))
				mask_is_right(c);
		}
		unblock_signals();
		__atomic_store_n(&cpus[c].need, 0, __ATOMIC_RELEASE);
		if (hook_left[c]) {
			while (!all_done(c))	/* the timer's delay */
				;
			clock_off(c);
			__atomic_store_n(&hook_left[c], hook_left[c] - 1, __ATOMIC_RELEASE);
		}
	}
	block_signals();
	timer_delete(cpus[c].timer);
	close(wake_signals);
	return NULL;
}

static void start(int soft, int sig, long poll)
{
	int c;

	um_soft_ipi = soft;
	um_idle_sig = sig;
	um_idle_poll_us = poll;
	stop_all = stop_senders = 0;
	for (c = 0; c < NCPU; c++) {
		cpus[c].tid = 0;
		pthread_create(&cpus[c].th, NULL, cpu_main, &cpus[c]);
		while (!__atomic_load_n(&cpus[c].tid, __ATOMIC_ACQUIRE))
			usleep(100);
	}
}
static void finish(void)
{
	unsigned long noted, bad, at;
	int c, k, sum[4] = { };

	__atomic_store_n(&stop_all, 1, __ATOMIC_RELEASE);
	for (c = 0; c < NCPU; c++) {
		clock_on(c);
		while (pthread_tryjoin_np(cpus[c].th, NULL)) {
			syscall(__NR_tgkill, getpid(), cpus[c].tid, SIGALRM);
			usleep(500);
		}
		clock_off(c);
		if (!all_done(c))
			fail("asked for and not done", c, 0);
		for (k = 0; k < 4; k++) {
			sum[k] += cpus[c].count[k];
			cpus[c].count[k] = 0;
		}
	}
	os_soft_ipi_stats(&noted, &bad, &at);
	if (bad)
		fail("um_soft_ipi=2 found the IPI blocked", -1, bad);
	printf("ok: %-46s none %d timer %d ipi %d io %d\n", phase, sum[OS_IDLE_NONE], sum[OS_IDLE_TIMER], sum[OS_IDLE_IPI], sum[OS_IDLE_IO]);
}

static double others_vol[2][2];
static void count_vol(unsigned long *v)
{
	struct os_cpu_thread t;
	int c;

	for (c = 0; c < NCPU; c++) {
		if (os_prof_cpu_thread(c, &t))
			fail("the host's counts of a CPU's thread", c, errno);
		v[c] = t.vol;
	}
}
static void bystanders(int sig, int kind)
{
	enum { ROUNDS = 600 };
	unsigned long a[NCPU], b[NCPU], sum = 0, max = 0;
	unsigned long long t, wait = 0;
	struct rusage r0, r1;
	int c, i;

	phase = sig ? "who else wakes, um_idle_sig=1" : "who else wakes, the signalfd";
	usleep(20000);
	count_vol(a);
	getrusage(RUSAGE_SELF, &r0);
	for (i = 0; i < ROUNDS; i++) {
		clock_on(0);
		t = now_ns();
		if (kind == IPI)
			ask_ipi(0, 1);
		else
			ask_tick(0, 1);
		await(0, kind);
		wait += now_ns() - t;
		clock_off(0);
		usleep(200);
	}
	getrusage(RUSAGE_SELF, &r1);
	count_vol(b);
	for (c = 1; c < NCPU; c++) {
		sum += b[c] - a[c];
		if (b[c] - a[c] > max)
			max = b[c] - a[c];
	}
	others_vol[sig][kind] = (double) sum / ROUNDS;
	printf("%-8s %s: others woken %.2f, answered in %.1f us, CPU %.1f us (of each signal)\n", kind_name[kind],
	       sig ? "um_idle_sig=1" : "signalfd     ", (double) sum / ROUNDS, wait / 1000.0 / ROUNDS,
	       ((r1.ru_utime.tv_sec - r0.ru_utime.tv_sec + r1.ru_stime.tv_sec - r0.ru_stime.tv_sec) * 1e6 +
		r1.ru_utime.tv_usec - r0.ru_utime.tv_usec + r1.ru_stime.tv_usec - r0.ru_stime.tv_usec) / ROUNDS);
	if (sig && sum)
		fail("a signal to one CPU woke others", (int) max, sum);
	if (!sig && sum < ROUNDS * (NCPU - 1) / 2)
		fail("the signalfd should wake about seven others: is it measured at all", (int) max, sum);
}

/* CPUs 2 * n and 2 * n + 1 */
struct sender { pthread_t th; int n; long left, sent[KINDS]; };
static void *sender(void *arg)
{
	struct sender *s = arg;

	seed = 77 + s->n;
	while (s->left > 0) {
		int c = 2 * s->n + (rnd() & 1), k = rnd() % 8;

		clock_on(c);
		if (k < 5) {
			ask_ipi(c, k);
			s->sent[IPI]++;
			s->left--;
			if (!k) {		/* one more, that may find the first's bit */
				ask_ipi(c, rnd() % 5);
				s->sent[IPI]++;
				s->left--;
			}
		}
		if (k >= 4) {
			ask_tick(c, 1 + rnd() % 30000);
			s->sent[TICK]++;
			s->left--;
		}
		await(c, IPI);
		await(c, TICK);
		if (!s->n && !(rnd() % 4)) {	/* to the process: CPU 0's */
			clock_on(0);
			k = rnd() & 1 ? IO : CHLD;
			ask_io(k);
			s->sent[k]++;
			s->left--;
			await(0, k);
		}
		clock_off(c);
		if (!s->n)
			clock_off(0);
		if (rnd() & 3)
			spin_ns(rnd() % 20000);
	}
	return NULL;
}
static void *flipper(void *arg)
{
	seed = 4711;
	while (!__atomic_load_n(&stop_senders, __ATOMIC_ACQUIRE)) {
		usleep(50 + rnd() % 400);
		switch (rnd() % 4) {
		case 0: __atomic_store_n(&um_soft_ipi, rnd() % 3, __ATOMIC_RELAXED); break;
		case 1: __atomic_store_n(&um_idle_poll_us, rnd() & 1 ? 20 : 0, __ATOMIC_RELAXED); break;
		default: __atomic_store_n(&um_idle_sig, !um_idle_sig, __ATOMIC_RELAXED);
		}
	}
	return NULL;
}
static void at_any_time(const char *name, long n, int soft, int sig, long poll, int flip)
{
	struct sender s[NCPU / 2] = { };
	unsigned long a[3], b[3];
	long sent[KINDS] = { };
	pthread_t f;
	int i, k;

	phase = name;
	gap_noise = 1;
	os_idle_stats(&a[0], &a[1], &a[2]);
	start(soft, sig, poll);
	if (flip)
		pthread_create(&f, NULL, flipper, NULL);
	for (i = 0; i < NCPU / 2; i++) {
		s[i].n = i;
		s[i].left = n / (NCPU / 2);
		pthread_create(&s[i].th, NULL, sender, &s[i]);
	}
	for (i = 0; i < NCPU / 2; i++) {
		pthread_join(s[i].th, NULL);
		for (k = 0; k < KINDS; k++)
			sent[k] += s[i].sent[k];
	}
	__atomic_store_n(&stop_senders, 1, __ATOMIC_RELEASE);
	if (flip)
		pthread_join(f, NULL);
	finish();
	os_idle_stats(&b[0], &b[1], &b[2]);
	printf("    sent IPIs %ld timers %ld SIGIO %ld SIGCHLD %ld; slept sig %lu fd %lu, for nothing %lu\n", sent[IPI], sent[TICK],
	       sent[IO], sent[CHLD], b[0] - a[0], b[1] - a[1], b[2] - a[2]);
	if (flip ? b[0] == a[0] || b[1] == a[1] : sig ? b[1] != a[1] || b[0] == a[0] : b[0] != a[0])
		fail("slept another way than it should", b[0] - a[0], b[1] - a[1]);
	gap_noise = 0;
}
static void in_the_gap(const char *name, int n, int soft, int sig, long poll)
{
	int c;

	phase = name;
	gap_noise = 0;
	for (c = 0; c < NCPU; c++)
		hook_left[c] = n / NCPU;
	start(soft, sig, poll);
	for (c = 0; c < NCPU; c++)
		while (__atomic_load_n(&hook_left[c], __ATOMIC_ACQUIRE))
			usleep(1000);
	finish();
}

static void the_line(void)
{
	static struct prof_text t;
	unsigned long a[3], b[3], sig, fd, empty, vol, nonvol;
	unsigned long long run, wait;
	int i, mode, unread, off;

	phase = "the profile's line";
	usleep(20000);
	prof_put_idle(&t);
	os_idle_stats(&a[0], &a[1], &a[2]);
	for (i = 0; i < 300; i++) {
		clock_on(3);
		ask_ipi(3, 1);
		await(3, IPI);
		clock_off(3);
		usleep(100);
	}
	usleep(20000);
	os_idle_stats(&b[0], &b[1], &b[2]);
	prof_put_idle(&t);
	printf("%s\n", t.line);
	if (sscanf(t.line, "idle sig %d sleeps sig %lu fd %lu empty %lu; threads vol %lu nonvol %lu run_ms %llu wait_ms %llu unread %d; cpu 0 %n",
		   &mode, &sig, &fd, &empty, &vol, &nonvol, &run, &wait, &unread, &off) != 9)
		fail("it reads in another way", -1, 0);
	if (t.sections != 2 || mode != 1 || unread || fd || sig != b[0] - a[0] || empty != b[2] - a[2])
		fail("it says something else than what was", (int) (b[0] - a[0]), sig);
	if (vol < 250 || vol > sig + 5)
		fail("sleeps of the threads", (int) sig, vol);
}

int main(int argc, char **argv)
{
	int n = argc > 1 ? atoi(argv[1]) : 200000, sig;
	pthread_t t;
	sigset_t all;

	setvbuf(stdout, NULL, _IOLBF, 0);
	sigfillset(&all);
	pthread_sigmask(SIG_SETMASK, &all, NULL);
	handlers_in();
	pthread_create(&t, NULL, guard, NULL);
	if (argc > 2) {
		at_any_time("at any time, um_idle_sig=1", n, 1, 1, 0, 0);
		return 0;
	}
	pthread_create(&t, NULL, alone, NULL);
	pthread_join(t, NULL);
	printf("ok: one CPU alone\n");
	for (sig = 1; sig >= 0; sig--) {
		start(1, sig, 0);
		bystanders(sig, IPI);
		bystanders(sig, TICK);
		if (sig)
			the_line();
		finish();
	}
	in_the_gap("in the gap, um_idle_sig=1", n, 1, 1, 0);
	in_the_gap("in the gap, um_idle_sig=1, checked, poll", n / 4, 2, 1, 20);
	in_the_gap("in the gap, the signalfd", n / 4, 1, 0, 0);
	at_any_time("at any time, um_idle_sig=1", n, 1, 1, 0, 0);
	at_any_time("at any time, um_idle_sig=1, checked, poll", n / 4, 2, 1, 20, 0);
	at_any_time("at any time, the signalfd", n / 4, 1, 0, 0, 0);
	at_any_time("at any time, the switches turned all the while", n, 1, 1, 0, 1);
	printf("ok: %d signals and more in each race, none lost\n", n);
	return 0;
}
