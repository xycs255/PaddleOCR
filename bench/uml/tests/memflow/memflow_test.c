// The thread behind um_mem_flow=: when it works, how much of the time, and what it answers; see check-memflow.sh.
// um_mem_flow.c is included unchanged; what a step does to the memory is giveback_test.c's business and faked here.
#include "um_mem_flow.c"

static int bad;
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define OK(c) EQ(!!(c), 1)

unsigned long stat[NR_STATS];
unsigned long long physmem_size = 6144ull << 20;
long long now;
int flushes;
static char path[64], opath[72];
static jmp_buf over;
static long rounds, slept_ms, worked_ms, longest;
static int steps, sfd;
/* what a step gives: pages, or an end; and how long it takes */
static struct { unsigned long left, each, cache; int ms, err; bool lru_gen; struct um_gb_step last; } fake;

int um_gb_step(struct um_gb_step *s)
{
	steps++;
	fake.last = *s;
	if (fake.err)
		return fake.err;
	s->given = min(min(fake.each, fake.left), s->want);
	fake.left -= s->given;
	s->dropped = 0;
	s->end = s->given == s->want ? "enough" : fake.left ? "time" : "all";
	s->dry = false;
	if (!fake.left && s->given < s->want && s->floor < 1200 << 8) {	/* the cache, 1200 MB: gives fake.cache */
		s->dropped = min(fake.cache, s->want - s->given);
		fake.cache -= s->dropped;
		s->dry = !s->dropped;
		if (fake.lru_gen)
			s->end = "lru_gen";
	}
	now += fake.ms * 1000000ll;
	worked_ms += fake.ms;
	return 0;
}
void um_gb_now(unsigned long *b, unsigned long *f, unsigned long *c) { *b = 6133ul << 8; *f = 70ul << 8; *c = 1200ul << 8; }
/* um_mem_hold.c, which hold_test.c is about: what it was told, how long it took */
static struct { int starts, sets, calls; unsigned ms; bool hand; struct um_hold_ask last; } hold;
int um_hold_start(void) { hold.starts++; return 0; }
void um_hold_set(const struct um_hold_ask *a) { hold.sets++; hold.last = *a; }
unsigned int um_hold_step(unsigned int tick) { hold.calls++; now += hold.ms * 1000000ll; worked_ms += hold.ms; return hold.ms; }
bool um_hold_hand(void) { return hold.hand; }
int um_hold_say(char *b, int n) { return snprintf(b, n, "hold=1792 aim=1800 htaken=900 squeezed=812 sqms=4100 swapped=700 swapout=2900 swapin=40 yields=3 hot=1 valve=2 gpu=500 "); }
void schedule_timeout_idle(long ms)
{
	now += ms * 1000000ll;
	slept_ms += ms;
	longest = max(longest, ms);
	if (--rounds <= 0)
		longjmp(over, 1);
}
/* the thread starts over each time, but what it keeps is static, as is a request on its way */
static void run(long n)
{
	rounds = n;
	steps = 0;
	slept_ms = worked_ms = longest = 0;
	if (!setjmp(over))
		flow_thread(NULL);
}
static void put(const char *l) { char b[FLOW_LINE]; memset(b, ' ', sizeof(b)); memcpy(b, l, strlen(l)); EQ(pwrite(sfd, b, sizeof(b), 0), sizeof(b)); }
static const char *answer(void)
{
	static char b[4 * FLOW_LINE + 1];
	int fd = open(opath, O_RDONLY), n = fd < 0 ? 0 : read(fd, b, sizeof(b) - 1);

	b[max(n, 0)] = 0;
	close(fd);
	return b;
}
static long num(const char *k) { const char *p = strstr(answer(), k); return p ? atol(p + strlen(k)) : -1; }

int main(void)
{
	struct flow_ask a;

	/* lines that are half written, old or nonsense do nothing */
	EQ(flow_parse("v1 seq=7 give=256 keep=128 floor=512 order=4 duty=15 end=7\n", &a), 0);
	EQ(a.give, 256); EQ(a.keep, 128); EQ(a.floor, 512); EQ(a.order, 4); EQ(a.duty, 15);
	EQ(flow_parse("v1 seq=8 give=256 keep=128 floor=512 order=4 duty=15 end=7\n", &a), -EINVAL);
	EQ(flow_parse("v1 seq=8 give=256 keep=128 floor=512 order=4 duty=15 ", &a), -EINVAL);
	EQ(flow_parse("v1 seq=0 give=256 keep=128 floor=512 order=4 duty=15 end=0", &a), -EINVAL);
	EQ(flow_parse("", &a), -EINVAL);
	EQ(flow_parse("v1 seq=7 give=99999 keep=99999 floor=99999 order=9 duty=0 end=7", &a), 0);
	EQ(a.give, 6144); EQ(a.keep, 6144); EQ(a.order, 4); EQ(a.duty, 1);

	/* the time it takes, whatever a step took */
	EQ(flow_pause(75, 15), 425);
	EQ(flow_pause(300, 15), 1700);
	EQ(flow_pause(0, 90), 500);
	OK(flow_pause(5000, 90) >= 1);

	snprintf(path, sizeof(path), "/tmp/memflow.%d", getpid());
	snprintf(opath, sizeof(opath), "%s.out", path);
	um_mem_flow = path;
	sfd = open(path, O_CREAT | O_RDWR | O_TRUNC, 0600);
	stat[NR_ACTIVE_FILE] = 1000 << 8; stat[NR_INACTIVE_FILE] = 1540 << 8; stat[NR_FILE_MAPPED] = 800 << 8; stat[NR_ANON_MAPPED] = 1500 << 8;
	stat[NR_FILE_DIRTY] = 10 << 8; stat[NR_KERNEL_STACK_KB] = 60 << 10; stat[NR_PAGETABLE] = 100 << 8; stat[NR_ZSPAGES] = 375 << 8; stat[WORKINGSET_REFAULT_FILE] = 33 << 8;

	/* nobody asked: no step, no answer */
	run(10);
	EQ(steps, 0); EQ(strlen(answer()), 0); EQ(slept_ms, 5000);

	/* only a question */
	put("v1 seq=1 give=0 keep=256 floor=0 order=4 duty=15 end=1\n");
	run(3);
	EQ(steps, 0); EQ(num(" seq="), 1); EQ(num("end="), 1); EQ(num("busy="), 0);
	EQ(num(" file="), 2540); EQ(num("anon="), 1500); EQ(num("kern="), 160); EQ(num("refault="), 33); EQ(num("zcache="), 120);
	printf("LINE %.*s\n", (int)strcspn(answer(), "\n "), "");
	printf("ANSWER %s", answer());

	/* 100 MB, 10 MB a step: ten steps, within its share of the time, and an answer at the end */
	fake.left = 1000000; fake.each = 10 << 8; fake.ms = 100;
	put("v1 seq=2 give=100 keep=256 floor=512 order=2 duty=20 end=2\n");
	run(40);
	EQ(steps, 10); EQ(num("given="), 100); EQ(num("busy="), 0); EQ(num(" ms="), 1000); EQ(num("steps="), 10);
	EQ(fake.last.want, 10 << 8); EQ(fake.last.keep, 256 << 8); EQ(fake.last.floor, 512 << 8); EQ(fake.last.order, 2); EQ(fake.last.ms, 100);
	OK(strstr(answer(), "why=enough"));
	run(10);
	EQ(steps, 0);		/* once is once */

	/* slow steps: the share stays */
	fake.ms = 700;
	put("v1 seq=3 give=100 keep=256 floor=512 order=4 duty=20 end=3\n");
	run(9);
	EQ(steps, 9);
	OK(worked_ms * 100 <= 21 * (worked_ms + slept_ms));

	/* a new request drops the old one */
	put("v1 seq=4 give=0 keep=256 floor=512 order=4 duty=20 end=4\n");
	run(5);
	EQ(steps, 0); EQ(num(" seq="), 4);

	/* less than wanted: it ends, and writes back what is dirty */
	fake.left = 25 << 8; fake.ms = 10;
	put("v1 seq=5 give=100 keep=0 floor=0 order=4 duty=50 end=5\n");
	flushes = 0;
	run(20);
	EQ(steps, 4); EQ(num("given="), 25); EQ(flushes, 0);
	stat[NR_FILE_DIRTY] = 300 << 8;
	put("v1 seq=6 give=100 keep=0 floor=0 order=4 duty=50 end=6\n");
	run(5);
	EQ(flushes, 1);

	/* the sums go on, with the two steps of a request that is cut short */
	EQ(num("allgiven="), 100 + 90 + 25);
	EQ(num("allms="), 1000 + 9 * 700 + 4 * 10 + 1 * 10);

	/* somebody else is at it: again next time; an error: not again; and it does not go on for ever */
	fake.err = -EBUSY;
	put("v1 seq=7 give=100 keep=0 floor=0 order=4 duty=50 end=7\n");
	run(5);
	EQ(steps, 5);
	fake.err = -EPERM;
	run(5);
	EQ(steps, 1); EQ(num("busy="), 0);
	fake.err = 0; fake.left = 1ul << 40; fake.each = 0;
	put("v1 seq=8 give=100 keep=0 floor=0 order=4 duty=50 end=8\n");
	run(1000);
	EQ(steps, FLOW_STEPS);

	/* the cache gives nothing: it is not asked again, what is free still goes, and that is the end of it */
	fake.left = 60 << 8; fake.each = 20 << 8; fake.cache = 0;
	put("v1 seq=9 give=100 keep=0 floor=512 order=4 duty=50 end=9\n");
	run(1);
	EQ(steps, 1); EQ(fake.last.floor, 512 << 8);
	run(20);
	EQ(steps, 3); OK(fake.last.floor > physmem_size >> PAGE_SHIFT); EQ(num("given="), 60); EQ(num("busy="), 0);
	OK(strstr(answer(), "why=all"));
	/* the next request asks it again */
	fake.left = 0; fake.cache = 30 << 8;
	put("v1 seq=10 give=100 keep=0 floor=512 order=4 duty=50 end=10\n");
	run(20);
	EQ(num(" dropped="), 30); EQ(steps, 2);
	/* the multi-gen LRU: the App must hear it, however the rest ends */
	fake.left = 60 << 8; fake.cache = 0; fake.lru_gen = true;
	put("v1 seq=11 give=100 keep=0 floor=512 order=4 duty=50 end=11\n");
	run(20);
	EQ(num("given="), 60); OK(strstr(answer(), "why=lru_gen"));
	fake.lru_gen = false;
	put("v1 seq=12 give=100 keep=0 floor=512 order=4 duty=50 end=12\n");
	run(20);
	OK(strstr(answer(), "why=all"));

	/* the longer line: the size, with or without a request; a short one leaves the size alone */
	EQ(hold.sets, 0); OK(hold.starts > 0);
	EQ(flow_parse("v2 seq=7 give=0 keep=384 floor=1048576 order=2 duty=15 hold=1792 squeeze=64 want=384 end=7\n", &a), 0);
	EQ(a.sized, 1); EQ(a.hold, 1792); EQ(a.squeeze, 64); EQ(a.want, 384); EQ(a.floor, 6144);
	EQ(flow_parse("v2 seq=7 give=0 keep=384 floor=1048576 order=2 duty=15 hold=1792 squeeze=64 want=384 end=6\n", &a), -EINVAL);
	EQ(flow_parse("v2 seq=7 give=0 keep=384 floor=1048576 order=2 duty=15 end=7\n", &a), -EINVAL);
	fake.each = 10 << 8; fake.left = 1000000; fake.ms = 10;
	put("v2 seq=20 give=0 keep=384 floor=900 order=2 duty=15 hold=1792 squeeze=64 want=384 end=20\n");
	run(4);
	EQ(steps, 0); EQ(hold.sets, 1); EQ(hold.last.hold, 1792); EQ(hold.last.squeeze, 64); EQ(hold.last.want, 384); EQ(hold.last.order, 2); EQ(hold.last.floor, 900); EQ(hold.last.duty, 15);
	EQ(num(" hold="), 1792); EQ(num("squeezed="), 812); EQ(num("end="), 20); OK(strlen(answer()) == 4 * FLOW_LINE);
	put("v1 seq=21 give=20 keep=0 floor=512 order=4 duty=50 end=21\n");
	run(5);
	EQ(steps, 2); EQ(hold.sets, 1);
	/* the steps of the size keep to their share, too */
	hold.ms = 400; run(20);
	OK(worked_ms * 100 <= 51 * (worked_ms + slept_ms)); hold.ms = 0;
	/* a finger on the screen: a request waits, but not for ever */
	hold.hand = true;
	put("v1 seq=22 give=20 keep=0 floor=512 order=4 duty=50 end=22\n");
	run(FLOW_WAIT_MS / 500);
	EQ(steps, 0);
	run(5);
	EQ(steps, 2); EQ(num("busy="), 0);

	unlink(path); unlink(opath);
	printf("%s\n", bad ? "FAIL" : "ok");
	return !!bad;
}
