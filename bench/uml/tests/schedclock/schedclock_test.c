/*
 * um_sched_clock=1 (patch 0200): sched_clock() from the counter, all as it is in the kernel tree. cut.inc comes from check-schedclock.sh.
 * What must hold: never back, also between threads; not behind the time that the host was awake; not ahead of the counter; nobody waits.
 */
#include "shim.h"
#include "cut.inc"

static atomic_int fail;
#define CHECK(c, ...) do { if (!(c) && atomic_fetch_add(&fail, 1) < 20) { printf("FAIL %s:%d %s: ", __func__, __LINE__, #c); printf("" __VA_ARGS__); puts(""); if (atomic_load(&fail) >= 20) _exit(1); } } while (0)
#define SEC NSEC_PER_SEC

/* what um_cntvct_init() does before the clocksource */
static void boot(u64 hz, unsigned int dilate, int on, u64 jns)
{
	sim_hz = cntvct_hz = check_gap = hz;
	um_time_dilate = dilate;
	um_sched_clock = on;
	atomic_store(&check_lock.v, 0);
	memset(&sc, 0, sizeof(sc));
	sc_on = NULL;
	cs_off = 0;
	jiffies = INITIAL_JIFFIES + jns / TICK_NSEC;
	check_cnt = cntvct();
	check_host = os_nsecs();
	sc_start();
}

static void off(void)
{
	step = 1;
	boot(19200000, 1, 0, 5 * SEC);
	for (int i = 0; i < 100000; i++) {
		CHECK(sched_clock() == (u64)(jiffies - INITIAL_JIFFIES) * 4000000);
		jiffies += rand() % 5;
		atomic_fetch_add(&awake, rand() % 40000000);
	}
	CHECK(!sc_on && !sc.seq.sequence);
	boot(19200000, 1, 2, 5 * SEC);		/* only 1 is on */
	CHECK(!sc_on);
}

static void rate(void)
{
	static const u64 hz[] = { 1000000, 19200000, 24576000, 54000000, 1000000000 };
	step = 0;
	for (int i = 0; i < 5; i++) for (unsigned int dil = 1; dil <= 40; dil += 39) {
		boot(hz[i], dil, 1, 3 * SEC);
		u64 from = sched_clock(), was = from, a0 = atomic_load(&awake);
		CHECK(from >= 3 * SEC && from <= 3 * SEC + SEC / 10, "starts at %llu", (unsigned long long)from);
		for (int n = 0; n < 200000; n++) {
			atomic_fetch_add(&awake, rand() % (hz[i] / 500));
			u64 v = sched_clock(), want = ns_of(atomic_load(&awake) - a0) / dil;
			CHECK(v >= was);
			CHECK(llabs((s64)(v - from - want)) < 2000, "%lld off after %llu", (long long)(v - from - want), (unsigned long long)want);
			was = v;
		}
	}
	/* less than a tick can be seen, that is what it is for */
	boot(19200000, 1, 1, 0);
	u64 a = sched_clock();
	atomic_fetch_add(&awake, 192);		/* 10 us */
	CHECK(sched_clock() - a > 9900 && sched_clock() - a < 10100);
}

/* The host sleeps: its clock stands and the counter goes on. A second forward for each is what it may cost. */
static void sleeps(void)
{
	step = 0;
	boot(19200000, 1, 1, 0);
	u64 was = sched_clock();
	atomic_fetch_add(&awake, sim_hz / 10);
	was = sched_clock();
	atomic_fetch_add(&slept, 5 * sim_hz);
	u64 v = sched_clock();
	CHECK(v >= was && v - was <= SEC, "5 s of sleep are %llu ns", (unsigned long long)(v - was));
	atomic_fetch_add(&awake, sim_hz / 100);
	CHECK(llabs((s64)(sched_clock() - v - SEC / 100)) < 1000, "goes on at once");

	for (int r = 0; r < 300; r++) {
		boot(r & 1 ? 1000000000 : 19200000, 1, 1, 0);
		u64 from = sched_clock(), a0 = atomic_load(&awake), s0 = atomic_load(&slept);
		int naps = 0;
		was = from;
		for (int n = 0; n < 3000; n++) {
			atomic_fetch_add(&awake, rand() % (sim_hz / (rand() % 50 ? 1000 : 3)));
			if (!(rand() % 40)) {
				/* mostly shorter than the second that nobody looks */
				atomic_fetch_add(&slept, rand() % (rand() % 4 ? sim_hz : 3000 * sim_hz));
				naps++;
			}
			v = sched_clock();
			CHECK(v >= was, "back by %llu", (unsigned long long)(was - v));
			was = v;
			u64 up = ns_of(atomic_load(&awake) - a0), all = up + ns_of(atomic_load(&slept) - s0);
			CHECK(v - from + 2000 >= up, "behind by %llu", (unsigned long long)(up - (v - from)));
			CHECK(v - from <= all + 5000, "ahead of the counter");
			CHECK(v - from <= up + (naps + 1) * SEC, "%d naps cost %llu", naps, (unsigned long long)(v - from - up));
		}
	}
}

/* Android froze the App; the phone was awake or not. No timer ran for us in between. */
static void frozen(void)
{
	step = 0;
	for (int h = 1; h < 24 * 60; h += 7) {
		boot(1000000000, 1, 1, 0);
		u64 a = sched_clock();
		atomic_fetch_add(&awake, h * 3600ull * sim_hz);
		u64 b = sched_clock();
		CHECK(llabs((s64)(b - a - h * 3600ull * SEC)) < 1000000, "%d h are %llu ns", h, (unsigned long long)(b - a));
		atomic_fetch_add(&awake, 1000);
		CHECK(sched_clock() - b < 10000);
	}
}

/* Another CPU checks and is not on its host CPU: the clock stands at the end of the second, then goes on. */
static void lock_taken(void)
{
	step = 0;
	boot(19200000, 1, 1, 0);
	u64 a = sched_clock(), was = a;
	atomic_store(&check_lock.v, 1);
	for (int i = 0; i < 300; i++) {
		atomic_fetch_add(&awake, sim_hz / 100);
		u64 v = sched_clock();			/* hangs if it waits */
		CHECK(v >= was && v <= a + SEC + 1000);
		was = v;
	}
	CHECK(was + 1000 >= a + SEC);
	atomic_store(&check_lock.v, 0);
	CHECK(llabs((s64)(sched_clock() - a - 3 * SEC)) < 1000);
}

/*
 * arm64 may read the counter before the map (cntvct()'s ISB should prevent it, a fence of the seqcount does not): the value is then from before a
 * check that another CPU has just told, and that one still has the lock. The clock stands at that check, it does not jump to the end of the second.
 */
static void older_than_the_check(void)
{
	step = 0;
	for (int by = 1; by <= 19200; by *= 10) {
		boot(19200000, 1, 1, 0);
		u64 a = sched_clock(), c = check_cnt + sim_hz + by;

		atomic_store(&check_lock.v, 1);
		sc_checked(c, sim_hz + by);
		atomic_fetch_add(&awake, sim_hz);
		u64 b = sched_clock();
		CHECK(b >= a && b - a <= SEC + ns_of(by) + 1000, "%d cycles older: %llu ns", by, (unsigned long long)(b - a));
		check_cnt = c;
		atomic_fetch_add(&awake, 2 * by);
		atomic_store(&check_lock.v, 0);
		u64 d = sched_clock();
		CHECK(d >= b && d - b <= ns_of(by) + 1000, "%d cycles older, then %lld ns", by, (long long)(d - b));
	}
}

/* --- threads */
static atomic_ullong seen;		/* the largest that any thread has got */
static atomic_int run, ready;
static atomic_ullong reads;
static int with_clocksource;

static void *reader(void *arg)
{
	u64 n = 0;

	seed = (long)arg * 7919 + 1;
	atomic_fetch_add(&ready, 1);
	while (atomic_load(&run)) {
		u64 lo = atomic_load(&seen), v = sched_clock();

		CHECK(v >= lo, "back by %llu", (unsigned long long)(lo - v));
		while (v > lo && !atomic_compare_exchange_weak(&seen, &lo, v))
			;
		if (with_clocksource && !(n % 7))
			cntvct_read(NULL);	/* shares the check */
		if (!(++n % 4096))
			sched_yield();
	}
	atomic_fetch_add(&reads, n);
	return NULL;
}

static void start(pthread_t *t, int n)
{
	atomic_store(&run, 1);
	atomic_store(&ready, 0);
	for (long i = 0; i < n; i++)
		pthread_create(&t[i], NULL, reader, (void *)i);
	while (atomic_load(&ready) < n)
		sched_yield();
}

static void stop(pthread_t *t, int n)
{
	atomic_store(&run, 0);
	for (int i = 0; i < n; i++)
		pthread_join(t[i], NULL);
}

/* Threads that cross the second together, thousands of times, with naps in between and writers that stop halfway. */
static void threads(int secs)
{
	pthread_t t[4];

	for (int r = 0; r < 4; r++) {
		step = 0;
		boot(1000000, 1, 1, 0);		/* a second is some 2000 reads */
		step = 500;
		atomic_store(&seen, 0);
		atomic_store(&reads, 0);
		pauses = r & 1 ? 5 : 0;
		with_clocksource = r & 2;
		u64 a0 = atomic_load(&awake), s0 = atomic_load(&slept);
		start(t, 4);
		for (int i = 0; i < secs * 250; i++) {
			usleep(1000);
			atomic_fetch_add(&slept, rand() % (i % 10 ? sim_hz : 100 * sim_hz));
		}
		stop(t, 4);
		pauses = 0;
		u64 up = ns_of(atomic_load(&awake) - a0), all = up + ns_of(atomic_load(&slept) - s0), v = sched_clock();
		CHECK(v >= up && v <= all + SEC, "%llu %llu %llu", (unsigned long long)up, (unsigned long long)v, (unsigned long long)all);
		CHECK(sc.seq.sequence > 1000, "only %u checks", sc.seq.sequence / 2);
		printf("  %llu reads, %u checks%s%s\n", (unsigned long long)atomic_load(&reads), sc.seq.sequence / 2,
		       r & 1 ? ", writers stop halfway" : "", r & 2 ? ", with the clocksource" : "");
	}
}

/* The moment of the switch: other CPUs read, jiffies are up to 8 ticks late and catch up. */
static void switching(int rounds)
{
	pthread_t t[3];

	for (int r = 0; r < rounds; r++) {
		step = 0;
		sc_on = NULL;
		memset(&sc, 0, sizeof(sc));
		atomic_store(&seen, 0);
		u64 j = INITIAL_JIFFIES + 1000 + rand() % 1000;
		WRITE_ONCE(jiffies, j);
		with_clocksource = 0;
		start(t, 3);
		um_sched_clock = 1;
		um_time_dilate = 1;
		sim_hz = cntvct_hz = check_gap = 19200000;
		check_cnt = cntvct();
		check_host = os_nsecs();
		if (r & 1)
			sc_start();
		WRITE_ONCE(jiffies, j + rand() % 9);	/* forward only, or the old clock itself goes back */
		if (!(r & 1))
			sc_start();
		WRITE_ONCE(jiffies, j + 8);
		for (int i = 0; i < 20; i++) {
			atomic_fetch_add(&awake, 19200);
			sched_yield();
		}
		stop(t, 3);
	}
}

int main(int argc, char **argv)
{
	int secs = argc > 1 ? atoi(argv[1]) : 3;

	srand(1);
	setvbuf(stdout, NULL, _IOLBF, 0);
	off();
	rate();
	sleeps();
	frozen();
	lock_taken();
	older_than_the_check();
	switching(300 * secs);
	threads(secs);
	if (atomic_load(&fail)) { printf("%d failed\n", atomic_load(&fail)); return 1; }
	puts("ok: sched_clock");
	return 0;
}
