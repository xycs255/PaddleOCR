/*
 * gfvsync_next(), what the kernel makes of GFPIPE_VSYNC, and the ages of touch samples, all as they are in the kernel tree.
 * cut.inc comes from check-gfvsync.sh.
 */
#include "shim.h"
#include "cut.inc"

static int fail;
#define CHECK(c, ...) do { if (!(c) && fail++ < 20) { printf("FAIL %s:%d %s: ", __func__, __LINE__, #c); printf("" __VA_ARGS__); puts(""); } } while (0)
#define MS 1000000LL
static s64 mod(s64 a, s64 m) { a %= m; return a < 0 ? a + m : a; }

static void unknown_screen(void)
{
	/* the same as the composer's own six instructions */
	for (int i = 0; i < 200000; i++) {
		s64 p = 4 * MS + rand() % (30 * MS), prev = 1000000 * MS + rand(), now = prev + rand() % (100 * MS);
		CHECK(gfvsync_next(now, prev, p, 5, 0) == prev + (now - prev) / p * p + p);
	}
}

static void on_the_grid(void)
{
	static const struct { double guest, host; int k; } c[] = {
		{60, 60.3, 1}, {60, 60, 1}, {60, 59.9, 1}, {60, 120.6, 2}, {120, 120.6, 1},
		{90, 90.2, 1}, {60, 240, 4}, {90, 120, 0}, {120, 60.3, 0}, {60, 90, 0} };
	for (int i = 0; i < 10; i++) for (int r = 0; r < 200; r++) {
		s64 p = 1e9 / c[i].guest, hp = 1e9 / c[i].host, base = 5000000 * MS + rand() % hp;
		s64 prev = base - 300 * MS + rand() % (20 * MS), now = prev, big = 0, small = 1LL << 60;
		for (int n = 0; n < 2000; n++) {
			s64 t = gfvsync_next(now, prev, p, base, hp);
			CHECK(t > now);
			if (c[i].k) CHECK(mod(t - base, hp) == 0, "%.0f on %.1f", c[i].guest, c[i].host);
			else CHECK(mod(t - prev, p) == 0);
			if (n > 2 && t - prev > big && now - prev < p - MS) big = t - prev;
			if (n > 2 && t - prev < small) small = t - prev;
			prev = t;
			now = t + rand() % (n % 97 == 5 ? 60 * MS : MS);	/* wakes a bit late, sometimes a lot */
			if (n % 60 == 59) base += 60 * hp + (rand() % 100 - 50) * 100;
		}
		if (c[i].k) CHECK(small > c[i].k * hp - hp / 2 - 10000 && big < c[i].k * hp + hp / 2 + 10000, "%lld %lld", (long long)small, (long long)big);
	}
}

static void nonsense(void)
{
	for (int i = 0; i < 1000000; i++) {
		s64 now = (((s64)rand() << 20) ^ rand()) & 0xffffffffffffLL;
		s64 t = gfvsync_next(now, ((s64)rand() << 31) ^ rand(), ((s64)rand() << 20) * (rand() % 3 - 1), (s64)rand() << 16, rand() % (100 * MS));
		CHECK(t > now && t - now <= 1100 * MS);
	}
}

/* the message, the two clocks, and the way back when the host goes quiet */
static void from_the_host(void)
{
	struct gfpipe_vsync v = { 0 };
	const s64 P = 16666667, HP = 8291874;
	for (int r = 0; r < 200; r++) {
		host_off = ((s64)rand() << 20) - ((s64)rand() << 20);
		guest_ns = 100 * NSEC_PER_SEC * (r + 1);
		s64 prev = guest_ns - 3 * MS;
		v.when = os_nsecs() + rand() % (2 * HP) - HP;
		v.period = HP;
		s64 base = v.when - host_off;
		gf_vsync_host(&v);
		s64 t = gfvsync_prctl(prev, P);
		CHECK(mod(t - base + 100, HP) <= 200, "off the grid by %lld", (long long)mod(t - base, HP));
		guest_ns += 4900 * MS;
		prev = guest_ns - 3 * MS;
		t = gfvsync_prctl(prev, P);
		CHECK(mod(t - base + 100, HP) <= 200, "4.9 s: still on the grid");
		guest_ns += 200 * MS;
		prev = guest_ns - 3 * MS;
		CHECK(gfvsync_prctl(prev, P) == prev + P, "5.1 s: its own time again");
		/* heard again; then what makes no sense or says 0 is forgotten at once */
		static const u32 bad[] = { 0, 999999, 100000001, ~0u };
		for (int i = 0; i < 6; i++) {
			v.when = os_nsecs(), v.period = HP, gf_vsync_host(&v);
			if (i < 4) v.period = bad[i];
			else v.when += i == 4 ? 2 * NSEC_PER_SEC : -2 * NSEC_PER_SEC;
			gf_vsync_host(&v);
			prev = guest_ns - 3 * MS;
			CHECK(gfvsync_prctl(prev, P) == prev + P, "nonsense %d", i);
		}
	}
	CHECK(held == 0);
}

static struct input_dev dev;
static void ev(int type, int code, int value) { struct gfinput_event e = { type, code, value }; gf_input_one(&e); }

static void ages(void)
{
	gf_input = &dev;
	host_off = 0;
	guest_ns = 1000 * NSEC_PER_SEC;
	/* four samples 4 ms apart, sent together: they keep their distance */
	for (int i = 3; i >= 0; i--) ev(GFINPUT_AGE, 0, i * 4000), ev(EV_ABS, ABS_MT_POSITION_X, i), ev(EV_SYN, SYN_REPORT, 0);
	CHECK(nframes == 4 && !bad_type, "%d frames, %d", nframes, bad_type);
	for (int i = 1; i < 4; i++) CHECK(llabs(frames[i].t - frames[i - 1].t - 4 * MS) < 1000 && frames[i].events == 2);
	CHECK(guest_ns - frames[3].t < 1000);
	/* no age: now, like before. An older one after it does not go back */
	guest_ns += 10 * MS;
	ev(EV_KEY, 1, 1), ev(EV_SYN, SYN_REPORT, 0);
	CHECK(guest_ns - frames[4].t < 1000);
	ev(GFINPUT_AGE, 0, 5000), ev(EV_SYN, SYN_REPORT, 0);
	CHECK(frames[5].t >= frames[4].t && frames[5].t <= guest_ns, "went back %lld", (long long)(frames[4].t - frames[5].t));
	/* an age belongs to one frame */
	guest_ns += 10 * MS;
	ev(EV_SYN, SYN_REPORT, 0);
	CHECK(guest_ns - frames[6].t < 1000);
	/* nonsense: never in the future, never older than 100 ms, never back */
	for (int i = 7; i < 4000; i++) {
		guest_ns += rand() % 50 ? rand() % (3 * MS) : 500 * MS;
		if (rand() % 4) ev(GFINPUT_AGE, 0, rand() % 3 ? rand() % 20000 : rand() - rand());
		ev(EV_SYN, SYN_REPORT, 0);
		CHECK(frames[i].t >= frames[i - 1].t && frames[i].t <= guest_ns && guest_ns - frames[i].t < 101 * MS);
	}
}

int main(void)
{
	srand(1);
	unknown_screen(), on_the_grid(), nonsense(), from_the_host(), ages();
	if (fail) printf("FAIL: %d\n", fail);
	else puts("gfvsync: ok");
	return !!fail;
}
