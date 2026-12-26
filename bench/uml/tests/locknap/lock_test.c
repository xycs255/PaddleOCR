/*
 * lock_test.c - um_lock_nap_us=: the slow path of the queued spinlock with and without it, by threads that are CPUs.
 *
 *   excl <us> [threads] [ms]	only one at a time has the lock, trylock joins in, signals interrupt the naps; prints how
 *				often it was taken, the CPU time for it and the longest wait
 *   off	0: nobody naps, nobody gets past the queue, the lock goes to who came first
 *   short	a wait shorter than <us> does not nap
 *   long	a long one naps, costs little CPU, ends soon after the unlock, leaves errno alone
 *   again	between two naps it looks at the lock for a while
 *   slack	each thread's naps are short, also after somebody has set its timer slack to 40 ms
 */
#include "mock.h"
#include <asm/qspinlock.h>
int yields = 1; __thread int cpu_; long prof[2];
static void die(const char *m) { fprintf(stderr, "FAIL: %s\n", m); _exit(1); }
#include "os.inc"
#include "nap.inc"
#include "slow.inc"

static struct qspinlock lock;
static volatile int stop_;
static __thread unsigned long long rng = 88172645463325252ULL;
static unsigned int rnd(unsigned int n) { rng ^= rng << 13; rng ^= rng >> 7; rng ^= rng << 17; return (rng >> 11) % n; }
static void spin(unsigned long long ns) { unsigned long long t = vnow(); while (vnow() - t < ns) cpu_relax(); }
static unsigned long long cpu_ns(clockid_t c) { struct timespec t; clock_gettime(c, &t); return t.tv_sec * 1000000000ULL + t.tv_nsec; }

/* ---- excl */
static int hold_ns = 3000, out_ns = 6000;
static volatile long a_, b_; static int inside;
static struct th { pthread_t t; long n, tries; unsigned long long most; } th[64];
static volatile long handled;
static void on_sig(int s) { handled++; }
static void *excl_fn(void *arg)
{
	struct th *t = arg; unsigned long long t0;

	cpu_ = t - th; rng += cpu_ * 7919;
	while (!stop_) {
		if (!rnd(16)) {
			if (!queued_spin_trylock(&lock)) { t->tries++; continue; }
		} else {
			t0 = vnow();
			queued_spin_lock(&lock);
			t0 = vnow() - t0;
			if (t0 > t->most) t->most = t0;
		}
		if (__atomic_fetch_add(&inside, 1, __ATOMIC_SEQ_CST)) die("two have the lock");
		if (a_ != b_) die("the last one was not done");
		a_ = a_ + 1;
		spin(rnd(hold_ns));
		b_ = b_ + 1;
		__atomic_fetch_sub(&inside, 1, __ATOMIC_SEQ_CST);
		queued_spin_unlock(&lock);
		t->n++;
		spin(rnd(out_ns));
	}
	return NULL;
}
static void excl(int us, int nt, int ms)
{
	struct sigaction sa = { .sa_handler = on_sig, .sa_flags = SA_RESTART };
	unsigned long long c, t, most = 0; long n = 0; int i, k;

	um_lock_nap_us = us;
	sigaction(SIGUSR1, &sa, NULL);
	c = cpu_ns(CLOCK_PROCESS_CPUTIME_ID); t = vnow();
	for (i = 0; i < nt; i++) pthread_create(&th[i].t, NULL, excl_fn, &th[i]);
	for (k = 0; vnow() - t < ms * 1000000ULL; k++) { usleep(200); pthread_kill(th[k % nt].t, SIGUSR1); }
	stop_ = 1;
	for (i = 0; i < nt; i++) { pthread_join(th[i].t, NULL); n += th[i].n; if (th[i].most > most) most = th[i].most; }
	c = cpu_ns(CLOCK_PROCESS_CPUTIME_ID) - c; t = vnow() - t;
	if (a_ != n || b_ != n) die("some were lost");
	if (atomic_read(&lock.val)) die("the lock is not free at the end");
	for (i = 0; i < nt; i++) if (!th[i].n) die("one never had the lock");
	if (!us && prof[UM_NAPS]) die("naps without the switch");
	/* no bound is promised; a second would mean that a waiter is lost, not unlucky */
	if (us && most > 1000000000ULL) die("a wait of a second");
	printf("excl %3d us, %2d threads: %7ld/s, %6.1f us of CPU each, longest wait %7llu us, naps %ld of %ld us, signals %ld\n", us, nt,
	       (long) (n * 1000000000ULL / t), c / 1e3 / n, most / 1000, prof[0], prof[0] ? prof[1] / prof[0] / 1000 : 0, handled);
}

/* ---- off: first come, first served */
static int order[16], norder; static volatile int waiting;
static void *fifo_fn(void *arg)
{
	cpu_ = (long) arg;
	waiting = cpu_;
	queued_spin_lock(&lock);
	order[norder++] = cpu_;
	queued_spin_unlock(&lock);
	return NULL;
}
static void off(void)
{
	pthread_t t[8]; int i, round;

	for (round = 0; round < 20; round++) {
		norder = 0;
		queued_spin_lock(&lock);
		for (i = 1; i < 8; i++) {
			int was = atomic_read(&lock.val);

			pthread_create(&t[i], NULL, fifo_fn, (void *) (long) i);
			while (waiting != i) sched_yield();
			usleep(3000);
			/* the first one sets the pending bit, the others the tail: it is the queue, not um_virt_spin_lock() */
			if (atomic_read(&lock.val) == was) die("a waiter that does not queue");
		}
		/* and a trylock fails for a queue alone, as ever */
		queued_spin_unlock(&lock);
		for (i = 1; i < 8; i++) pthread_join(t[i], NULL);
		for (i = 1; i < 8; i++) if (order[i - 1] != i) die("not in the order they came");
	}
	if (prof[UM_NAPS]) die("naps without the switch");
	puts("off: the queue, in order, no naps");
}

/* ---- one waiter, one holder */
static volatile unsigned long long free_at; static unsigned long long hold;
static void *holder_fn(void *arg)
{
	cpu_ = 1;
	queued_spin_lock(&lock);
	waiting = 1;
	spin(hold);
	free_at = vnow();
	queued_spin_unlock(&lock);
	return NULL;
}
/* returns how long after the unlock the lock was ours; *cpu: what of the wait was this thread's CPU time, in per cent */
static unsigned long long wait_for(unsigned long long ns, int *cpu)
{
	unsigned long long c, t; pthread_t h;

	hold = ns; waiting = 0; prof[0] = prof[1] = 0;
	pthread_create(&h, NULL, holder_fn, NULL);
	while (!waiting) sched_yield();
	c = cpu_ns(CLOCK_THREAD_CPUTIME_ID); t = vnow();
	queued_spin_lock(&lock);
	c = cpu_ns(CLOCK_THREAD_CPUTIME_ID) - c;
	t = vnow() - t;
	if (cpu) *cpu = c * 100 / t;
	t = vnow() - free_at;
	queued_spin_unlock(&lock);
	pthread_join(h, NULL);
	return t;
}
static int cmp(const void *a, const void *b) { unsigned long long x = *(unsigned long long *) a, y = *(unsigned long long *) b; return x < y ? -1 : x > y; }
static void short_(void)
{
	int i; long naps = 0;

	um_lock_nap_us = 2000;
	for (i = 0; i < 200; i++) { wait_for(100000 + rnd(400000), NULL); naps += prof[0] > 0; }
	/* a holder that lost its CPU makes a short wait a long one, now and then */
	if (naps > 20) die("short waits nap");
	puts("short: spins");
}
static void long_(void)
{
	unsigned long long late[100]; int i, c, cpu = 0; long naps = 0;

	um_lock_nap_us = 100;
	for (i = 0; i < 100; i++) { errno = 7; late[i] = wait_for(5000000, &c); if (errno != 7) die("errno"); cpu += c; naps += prof[0]; }
	qsort(late, 100, sizeof(*late), cmp);
	if (naps < 1000) die("long waits do not nap");
	if (cpu / 100 > 65) die("the wait costs as much as spinning");
	if (late[50] > 1000000) die("free, and slept on");
	printf("long: 5 ms cost %d%% CPU, %ld naps each, %llu us after the unlock (9 of 10 below %llu)\n", cpu / 100, naps / 100, late[50] / 1000, late[90] / 1000);
}
static void again(void)
{
	unsigned long long looked[100], t; int i;

	um_lock_nap_us = 100;
	for (i = 0; i < 100; i++) { t = vnow(); wait_for(5000000, NULL); looked[i] = (vnow() - t - prof[1]) / (prof[0] + 1); }
	/* the shortest but five: a thread that lost its CPU, on a busy machine, seems to have looked for long */
	qsort(looked, 100, sizeof(*looked), cmp);
	if (looked[5] < 20000) die("no time to look between the naps");
	printf("again: %llu us between two naps\n", looked[5] / 1000);
}
static void slack(void)
{
	unsigned long long t; int i, longs = 0;

	um_lock_nap_us = 100;
	os_spin_nap();
	if (prctl(PR_GET_TIMERSLACK) != 1) die("the timer slack is not 1 ns");
	prctl(PR_SET_TIMERSLACK, 40000000);
	for (i = 0; i < 100; i++) { t = vnow(); os_spin_nap(); longs += vnow() - t > 20000000; }
	if (longs > 10) die("long naps for good");
	if (prctl(PR_GET_TIMERSLACK) != 1) die("the timer slack is not 1 ns again");
	printf("slack: %d long nap(s) after it was set to 40 ms\n", longs);
}
int main(int argc, char **argv)
{
	const char *t = argc > 1 ? argv[1] : "";

	if (!strcmp(t, "excl")) excl(atoi(argv[2]), argc > 3 ? atoi(argv[3]) : 8, argc > 4 ? atoi(argv[4]) : 1500);
	else if (!strcmp(t, "off")) off();
	else if (!strcmp(t, "short")) short_();
	else if (!strcmp(t, "long")) long_();
	else if (!strcmp(t, "again")) again();
	else if (!strcmp(t, "slack")) slack();
	else return 2;
	return 0;
}
