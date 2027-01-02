// The size of the guest and what is squeezed (mm/um_mem_hold.c, included unchanged); see check-memflow.sh.
#include "um_mem_hold.c"

static int bad;
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define OK(c) EQ(!!(c), 1)
#define MB *256ul

unsigned long jiffies = 1000, refault, inactive;
long total_swap_pages, swap_free;
unsigned long long physmem_size = 6144ull << 20;
struct zone zone0;
struct task_struct self;
unsigned cpus;
int drains;

/* free blocks of each order; what each squeeze gives, how long it takes */
static unsigned long blocks[MAX_PAGE_ORDER + 1], pfns, punched, cache = 2000 MB, cold = 1ul << 30, asked_most;
static int allocs, frees, hole_err, sq_calls, drop_calls;
static unsigned sq_took = 2, sq_looks = 2;	/* ms of a squeeze; pages it looks at for each that it gives */
static unsigned long by_kswapd;		/* pages that went to the swap without our doing */
void all_vm_events(unsigned long *ev) { ev[PSWPOUT] = sum.squeezed + by_kswapd; }
unsigned long long gpu_mem_used(void) { return 500ull << 20; }
static unsigned long fresh, looked_sum;	/* so many pages still have the mark of their first use: looked at, but not given */

unsigned long nr_free_pages(void) { unsigned long n = 0; for (int i = 0; i <= MAX_PAGE_ORDER; i++) n += blocks[i] << i; return n; }
struct page *alloc_pages(gfp_t gfp, unsigned order)
{
	unsigned o = order;

	OK(!(gfp & __GFP_RECLAIM)); OK(gfp & __GFP_NOMEMALLOC);
	while (o <= MAX_PAGE_ORDER && !blocks[o])
		o++;
	if (o > MAX_PAGE_ORDER || nr_free_pages() < (132 MB) + (1ul << order))
		return NULL;
	blocks[o]--;
	while (o > order)
		blocks[--o]++;
	struct page *p = calloc(1, sizeof(*p));
	p->order = order;
	p->pfn = pfns += 1024;
	allocs++;
	return p;
}
void __free_pages(struct page *p, unsigned order) { EQ(p->order, order); EQ(p->private, 0); blocks[order]++; frees++; free(p); }
int um_gb_hole(unsigned long pfn, unsigned long nr, unsigned long *given) { *given = hole_err ? 0 : nr / 2; punched += *given; return hole_err; }
void um_gb_now(unsigned long *b, unsigned long *f, unsigned long *c) { *b = *f = 0; *c = cache; }
unsigned long um_drop_file_cache(unsigned long nr, unsigned ms, bool little) { OK(little); drop_calls++; cache -= nr; blocks[0] += nr; return nr; }
unsigned long um_squeeze_anon(unsigned long nr, unsigned ms, unsigned long *looked)
{
	sq_calls++;
	asked_most = max(asked_most, nr);
	if (fresh) {
		*looked = min(fresh, 2000ul);
		fresh -= *looked;
		looked_sum += *looked;
		jiffies += sq_took;
		return 0;
	}
	*looked = nr * sq_looks;
	looked_sum += *looked;
	nr = min(nr, cold);
	cold -= nr;
	jiffies += sq_took;
	blocks[0] += nr;
	return nr;
}
static void fill(unsigned long big, unsigned long small) { memset(blocks, 0, sizeof(blocks)); blocks[MAX_PAGE_ORDER] = big / 1024; blocks[0] = small; }
static void ask(unsigned hold, unsigned squeeze, unsigned want, unsigned floor, unsigned order)
{
	struct um_hold_ask a = { .hold = hold, .squeeze = squeeze, .want = want, .order = order, .floor = floor, .duty = 20 };

	um_hold_set(&a);
}
static long say(const char *k)
{
	static char b[256];

	b[0] = 0;
	EQ(um_hold_say(b, sizeof(b)) < 256, 1);
	const char *p = strstr(b, k);
	return p ? atol(p + strlen(k)) : -1;
}
/* a second of both threads */
static unsigned long second(void)
{
	unsigned long was = sum.squeezed, end = jiffies + 1000, step = jiffies, sq = jiffies;

	while (time_before(jiffies, end)) {
		if (!time_before(jiffies, step)) { um_hold_step(500); step += 500; }
		if (!time_before(jiffies, sq)) sq = jiffies + squeeze_tick();
		jiffies++;
	}
	return sum.squeezed - was;
}

int main(void)
{
	char b[8];

	/* not asked for: nothing, whatever the App writes */
	fill(5800 MB, 10 MB);
	EQ(um_hold_start(), 0);
	ask(1000, 64, 384, 1 << 20, 4);
	EQ(um_hold_step(500), 0); EQ(um_hold_say(b, sizeof(b)), 0); EQ(um_hold_pages, 0); EQ(squeeze_tick(), SQ_IDLE_MS);
	um_hand_at = jiffies; OK(!um_hold_hand()); um_hand_at = 0;

	/* the start: whole blocks of 4 MB, off the guest at once; the thread on half of the CPUs */
	um_mem_hold = 1792;
	EQ(um_hold_start(), 1);
	EQ(um_hold_pages, 1792 MB); EQ(allocs, 448); EQ(nr_free_pages(), 5810 MB - 1792 MB); EQ(cpus, 0x0f); EQ(say("hold="), 1792); EQ(say("htaken="), 896);

	/* less: at most 64 MB a step, and then no more coming and going */
	ask(1600, 0, 384, 1 << 20, 4);
	um_hold_step(500); EQ(um_hold_pages, (1792 - 64) MB);
	um_hold_step(500); um_hold_step(500); EQ(um_hold_pages, 1600 MB);
	frees = allocs = 0;
	um_hold_step(500); EQ(frees + allocs, 0);
	ask(1598, 0, 384, 1 << 20, 4); um_hold_step(500); EQ(frees + allocs, 0);

	/* more: what is free beyond what is wanted free, never below; small blocks only if allowed; not for ever */
	fill(500 MB, 0);
	ask(1800, 0, 384, 1 << 20, 4);
	um_hold_step(500); EQ(um_hold_pages, 1716 MB); EQ(nr_free_pages(), 384 MB);
	fill(0, 600 MB);
	hold_dry = 0;
	um_hold_step(500); EQ(um_hold_pages, 1716 MB);
	drains = 0;
	for (int i = 0; i < HOLD_DRY; i++) um_hold_step(500);
	EQ(drains, 0); um_hold_step(500); EQ(drains, 1);	/* it found nothing: rests, tries again */
	ask(1800, 0, 384, 1 << 20, 0);
	um_hold_step(500); EQ(um_hold_pages, 1800 MB); EQ(nr_free_pages(), 516 MB);
	/* the host refuses: the block stays with the guest */
	hole_err = -EPERM; ask(1900, 0, 384, 1 << 20, 0);
	um_hold_step(500); EQ(um_hold_pages, 1800 MB); EQ(nr_free_pages(), 516 MB); hole_err = 0;
	/* never more than three quarters */
	ask(99999, 0, 384, 1 << 20, 0); EQ(hold_aim, 4608 MB);

	/* no page cache unless the App says how far down, 16 MB a step, and never below */
	fill(0, 384 MB); drop_calls = 0;
	ask(1900, 0, 384, 1 << 20, 0);
	um_hold_step(500); EQ(drop_calls, 0);
	ask(1900, 0, 384, 1990, 0);
	um_hold_step(500); EQ(drop_calls, 1); EQ(cache, 1990 MB);
	hold_dry = 0; um_hold_step(500); EQ(drop_calls, 1);
	cache = 2000 MB;

	/* squeezing: needs a swap; the more is gone, the faster; the rate is a limit */
	ask(1800, 64, 384, 1 << 20, 4);
	fill(0, 100 MB);
	EQ(second(), 0); OK(!um_fair_scan);
	total_swap_pages = swap_free = 3072 MB;
	fill(0, 380 MB); EQ(second() < 20 MB, 1); OK(um_fair_scan);
	fill(0, 300 MB); unsigned long some = second(); OK(some > 16 MB && some < 64 MB);
	sq_took = 1; fill(0, 80 MB); EQ(squeeze_tick(), SQ_TICK_MS); EQ(nr_free_pages(), 96 MB);
	asked_most = 0; squeeze_tick(); OK(asked_most <= 1 MB);
	fill(0, 400 MB); EQ(second(), 0);			/* enough is free */
	/* slow pages: it stays within its share of the time */
	sq_took = 30; fill(0, 80 MB); unsigned long t = jiffies; squeeze_tick(); OK(jiffies - t <= 105);
	/* new pages: looked at before the memory is needed, once; then the first tick that needs some has it */
	sq_took = 10; sq_seen = 0; inactive = fresh = 100000; fill(0, 900 MB); second(); EQ(fresh, 100000);	/* plenty */
	fill(0, 700 MB); second(); OK(fresh > 0 && fresh < 60000); second(); second(); EQ(fresh, 0);
	looked_sum = 0; fill(0, 700 MB); second(); EQ(looked_sum, 0);
	fill(0, 190 MB); squeeze_tick(); OK(nr_free_pages() > 195 MB);
	/* more new ones than can be given at once: it goes on looking within the tick */
	fresh = 12000; fill(0, 190 MB); squeeze_tick(); EQ(fresh, 0); OK(nr_free_pages() > 190 MB);
	/* nothing but pages in use, for a round and a half: a small look a tick, until it finds enough again */
	inactive = 20000; fresh = 1ul << 30; fill(0, 190 MB); for (int i = 0; i < 20; i++) squeeze_tick();
	looked_sum = 0; squeeze_tick(); EQ(looked_sum, 2000);
	fresh = 0; fill(0, 190 MB); squeeze_tick(); EQ(nr_free_pages(), 191 MB);
	for (int i = 0; i < 10; i++) { fill(0, 190 MB); squeeze_tick(); } OK(nr_free_pages() > 195 MB);
	sq_took = 1; inactive = sq_barren = 0;
	/* something is still to be held: it makes room for that, too */
	ask(1900, 64, 384, 1 << 20, 4); fill(0, 390 MB); OK(second() > 0);
	ask(1800, 64, 384, 1 << 20, 4);
	hold_less(um_hold_pages - 1800 MB);

	/* a finger on the screen: it waits, but not when kswapd would start */
	fill(0, 300 MB); um_hand_at = jiffies; OK(um_hold_hand()); unsigned y = sum.yields;
	EQ(squeeze_tick(), SQ_TICK_MS); EQ(nr_free_pages(), 300 MB); EQ(sum.yields, y + 1);
	ask(1900, 64, 100, 1 << 20, 0); EQ(um_hold_step(500), 0); EQ(um_hold_pages, 1800 MB);
	ask(1800, 64, 384, 1 << 20, 4);
	fill(0, 140 MB); squeeze_tick(); OK(nr_free_pages() > 140 MB);
	jiffies += HAND_MS + 1; fill(0, 300 MB); squeeze_tick(); OK(nr_free_pages() > 300 MB); OK(!um_hold_hand());

	/* most of the swap is used: no more */
	swap_free = 1200 MB; fill(0, 100 MB); EQ(second(), 0); swap_free = 3072 MB;

	/* what was squeezed comes back: it rests, then goes on at half the rate */
	jiffies += HOT_LOOK_MS; fill(0, 100 MB); squeeze_tick();
	for (int i = 0; i < 4; i++) { fill(0, 100 MB); second(); }
	refault += 100 MB; jiffies += HOT_LOOK_MS;
	EQ(sum.hot, 0); fill(0, 100 MB); EQ(second(), 0); EQ(sum.hot, 1); EQ(say("swapin="), 100);
	jiffies += HOT_REST_MS; fill(0, 80 MB); squeeze_tick(); EQ(nr_free_pages(), 88 MB);
	/* nothing came back: the full rate again */
	jiffies += HOT_LOOK_MS; fill(0, 80 MB); squeeze_tick(); EQ(hot.slow, 0); EQ(nr_free_pages(), 96 MB);
	/* what kswapd sent there counts as well: 100 MB of 500 is not too much, 200 of 500 is */
	jiffies += HOT_LOOK_MS; squeeze_tick(); unsigned h = sum.hot;
	by_kswapd += 500 MB; refault += 100 MB; jiffies += HOT_LOOK_MS; fill(0, 380 MB); squeeze_tick(); EQ(sum.hot, h);
	by_kswapd += 500 MB; refault += 200 MB; jiffies += HOT_LOOK_MS; squeeze_tick(); EQ(sum.hot, h + 1);
	jiffies += HOT_REST_MS + HOT_LOOK_MS; by_kswapd += 1 MB; fill(0, 380 MB); squeeze_tick();
	EQ(say("swapout="), PAGES_TO_MB(sum.squeezed + by_kswapd)); EQ(say("gpu="), 500);

	/* the valve: nearly nothing free, 32 MB at once, sooner again, and not without end */
	ask(1800, 0, 384, 1 << 20, 4);
	fill(0, 60 MB); EQ(um_hold_pages, 1800 MB);
	EQ(squeeze_tick(), 20); OK(nr_free_pages() >= 92 MB);
	for (int i = 0; i < 100; i++) { fill(0, 60 MB); squeeze_tick(); }
	OK(um_hold_pages >= (1800 - 300) MB);	/* the App counts: too much of it, and the phone closes the App */
	OK(um_hold_pages + VALVE_MOST <= 1800 MB && um_hold_pages + VALVE_MOST + (36 MB) > 1800 MB);
	fill(0, 60 MB); EQ(squeeze_tick(), SQ_IDLE_MS);

	/* before something is killed */
	unsigned long freed = 0, was = um_hold_pages;
	hold_oom(NULL, 0, &freed); EQ(freed, was - um_hold_pages); OK(freed >= 64 MB);
	hold_lock.held = 1; hold_oom(NULL, 0, &freed); EQ(freed, was - um_hold_pages); hold_lock.held = 0;

	/* all of it back: as if it had never been */
	ask(0, 0, 384, 1 << 20, 4);
	for (int i = 0; i < 60; i++) um_hold_step(500);
	EQ(um_hold_pages, 0); OK(list_empty(&hold_list));
	printf("hold: %s\n", bad ? "FAIL" : "ok");
	return !!bad;
}
