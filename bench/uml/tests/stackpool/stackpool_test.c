// stackpool_test.c - the stacks of new co-hosted threads and processes (check-stackpool.sh): the kernel's code, cut out as it is,
// between a page allocator that can run short, a host whose clone() can refuse, and a clock that runs SPEED times faster.
#include "shim.h"
#include "cut.inc"

#define OK(c, ...) do { if (!(c)) test_fail(__VA_ARGS__); } while (0)

void test_fail(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	printf("FAIL: ");
	vprintf(fmt, ap);
	printf("\n");
	fflush(stdout);
	_exit(1);
}

static char log_buf[1 << 16];
static int log_len;
static pthread_mutex_t log_lock = PTHREAD_MUTEX_INITIALIZER;
void test_log(const char *fmt, ...)
{
	va_list ap;

	pthread_mutex_lock(&log_lock);
	va_start(ap, fmt);
	if (log_len < (int)sizeof(log_buf) - 1024)
		log_len += vsnprintf(log_buf + log_len, 1024, fmt, ap);
	va_end(ap);
	pthread_mutex_unlock(&log_lock);
}
static void log_clear(void) { log_len = 0; log_buf[0] = 0; }

/* ---- pages: a buddy-aligned first fit; what is freed is overwritten ---- */
#define PAGES (96UL << 8)		/* 96 MiB */
static char *arena;
static struct page pages[PAGES];
static unsigned char taken[PAGES];	/* order + 1 at the first page of a run, 0xff behind it */
static pthread_mutex_t mem_lock = PTHREAD_MUTEX_INITIALIZER;
static int mem_short;			/* orders from this on fail; 0: none do */
static int refill_short;		/* the refill's do, as if it came too late */
static int need_reclaim;		/* the refill's do that do not reclaim; 2: those that do as well, and all of them count */
static unsigned long lights, heavies;	/* the refill's: without reclaim, with; by order: the least and the most the pool had then */
static int light_least[NR_PAGE_ORDERS], heavy_most[NR_PAGE_ORDERS], light_bad;
static unsigned long virt_us;		/* not 0: time is what virt_run() says, nobody sleeps, and a round of reclaim takes a while */
static void virt_reclaim(void);
static unsigned long mem_total = 4608UL << 8, mem_used, drains, no_retry_tries, zeroed_refills;

unsigned long totalram_pages(void) { return mem_total; }
void *page_address(struct page *p) { return arena + ((p - pages) << PAGE_SHIFT); }
struct page *virt_to_page(void *p)
{
	OK((char *)p >= arena && (char *)p < arena + (PAGES << PAGE_SHIFT), "%p has no struct page", p);
	return &pages[((char *)p - arena) >> PAGE_SHIFT];
}
void drain_all_pages(void *zone) { might_sleep(); __atomic_add_fetch(&drains, 1, __ATOMIC_SEQ_CST); }

/* only the refill's worker is here, or the boot */
static void refill_seen(gfp_t gfp, unsigned int order)
{
	int free = READ_ONCE((order == COHOST_ENTRY_ORDER ? &cohost_entries : &cohost_tlses)->free);

	if (gfp & __GFP_DIRECT_RECLAIM) {
		__atomic_add_fetch(&heavies, 1, __ATOMIC_SEQ_CST);
		heavy_most[order] = max(heavy_most[order], free);
		if (need_reclaim)
			um_stall_note(order);
		if (need_reclaim && virt_us)
			virt_reclaim();
		if (gfp != (GFP_KERNEL | __GFP_NORETRY | __GFP_NOWARN))
			light_bad = 1;
	} else {
		__atomic_add_fetch(&lights, 1, __ATOMIC_SEQ_CST);
		light_least[order] = min(light_least[order], free);
		if (gfp != ((GFP_KERNEL & ~__GFP_DIRECT_RECLAIM) | __GFP_NORETRY | __GFP_NOWARN | __GFP_NOMEMALLOC))
			light_bad = 1;
	}
}
static void refill_seen_clear(void)
{
	int o;

	for (o = 0; o < NR_PAGE_ORDERS; o++)
		light_least[o] = 9999, heavy_most[o] = -1;
	lights = heavies = light_bad = 0;
	for (o = 0; o < UM_STALLS; o++)
		um_stalls[o].v = 0;
	cohost_pool_short.v = 0;
}

struct page *alloc_pages(gfp_t gfp, unsigned int order)
{
	static unsigned long hint;
	unsigned long n = 1UL << order, i, k, j;
	struct page *p = NULL;

	might_sleep();
	if (gfp & __GFP_NORETRY) {
		__atomic_add_fetch(&no_retry_tries, 1, __ATOMIC_SEQ_CST);
		if (gfp & __GFP_ZERO)
			__atomic_add_fetch(&zeroed_refills, 1, __ATOMIC_SEQ_CST);
		refill_seen(gfp, order);
		if ((gfp & __GFP_DIRECT_RECLAIM) ? need_reclaim == 2 : need_reclaim)
			return NULL;
	}
	pthread_mutex_lock(&mem_lock);
	if ((!mem_short || order < (unsigned)mem_short) && !(refill_short && (gfp & __GFP_NORETRY)))
		for (k = 0; k < PAGES && !p; k += n) {
			i = (hint + k) % PAGES & ~(n - 1);
			for (j = 0; j < n && !taken[i + j]; j++)
				;
			if (j < n)
				continue;
			memset(&taken[i], 0xff, n);
			taken[i] = order + 1;
			mem_used += n;
			hint = i + n;
			p = &pages[i];
			p->private = 0;
		}
	pthread_mutex_unlock(&mem_lock);
	if (p && (gfp & __GFP_ZERO))
		memset(page_address(p), 0, PAGE_SIZE << order);
	return p;
}

void __free_pages(struct page *p, unsigned int order)
{
	unsigned long i = p - pages;

	OK(taken[i] == order + 1, "run %lu freed with order %u, it has %d", i, order, taken[i] - 1);
	memset(page_address(p), 0xa5, PAGE_SIZE << order);
	pthread_mutex_lock(&mem_lock);
	memset(&taken[i], 0, 1UL << order);
	mem_used -= 1UL << order;
	pthread_mutex_unlock(&mem_lock);
}

/* ---- time, the one delayed work ---- */
static unsigned long now_ms(void)	/* the kernel's */
{
	struct timespec ts;

	if (virt_us)
		return virt_us / 1000;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000UL * SPEED + ts.tv_nsec * SPEED / 1000000;
}
unsigned long now_jiffies(void) { return now_ms() * HZ / 1000; }
static void sleep_ms(unsigned long ms) { usleep(ms * 1000 / SPEED); }

long schedule_timeout_killable(long t)
{
	unsigned long end = jiffies + t;

	might_sleep();
	while (jiffies < end && !fatal_signal_pending(current))
		usleep(500);
	return 0;
}

static pthread_mutex_t wq_lock = PTHREAD_MUTEX_INITIALIZER;
static struct delayed_work *wq_work;
static unsigned long wq_at;
static int wq_busy;
bool queue_delayed_work(void *wq, struct delayed_work *w, unsigned long delay)
{
	bool queued = false;

	pthread_mutex_lock(&wq_lock);
	if (!wq_work) {
		wq_work = w;
		wq_at = jiffies + delay;
		queued = true;
	}
	pthread_mutex_unlock(&wq_lock);
	return queued;
}

bool mod_delayed_work(void *wq, struct delayed_work *w, unsigned long delay)
{
	bool was;

	pthread_mutex_lock(&wq_lock);
	was = wq_work;
	wq_work = w;
	wq_at = jiffies + delay;
	pthread_mutex_unlock(&wq_lock);
	return was;
}

static struct signal_struct system_sig = { -900 }, app_sig = { 100 };
static struct task_struct first_task = { .signal = &system_sig, .comm = "system", .pid = 1 };
__thread struct task_struct *current = &first_task;

static void *wq_main(void *unused)
{
	for (;;) {
		struct delayed_work *w = NULL;

		pthread_mutex_lock(&wq_lock);
		if (!READ_ONCE(virt_us) && wq_work && jiffies >= wq_at) {
			w = wq_work;
			wq_work = NULL;
			wq_busy = 1;
		}
		pthread_mutex_unlock(&wq_lock);
		if (w)
			w->fn(&w->work);
		pthread_mutex_lock(&wq_lock);
		wq_busy = 0;
		pthread_mutex_unlock(&wq_lock);
		if (!w)
			usleep(300);
	}
	return NULL;
}
static void wq_flush(void)		/* waits for what is queued or running */
{
	for (int idle = 0; !idle; usleep(300)) {
		pthread_mutex_lock(&wq_lock);
		idle = !wq_work && !wq_busy;
		pthread_mutex_unlock(&wq_lock);
	}
}

/* ---- the host ---- */
/* um_stackwin: a few slots, no threads */
#define SLOTS 4
static char slot_mem[SLOTS][128 << 10] __attribute__((aligned(128 << 10)));
static int slots, slot_used[SLOTS];

bool um_stackwin_on(void) { return slots; }
void *um_stackwin_tls(int i) { return slot_mem[i]; }
void *um_stackwin_entry(int i) { return slot_mem[i] + (64 << 10); }
long um_stackwin_used(int i) { return os_cohost_entry_used(um_stackwin_entry(i)); }
int um_stackwin_get(void)
{
	int i;

	for (i = 0; i < slots; i++)
		if (!slot_used[i])
			return slot_used[i] = 1, i;
	return -1;
}
void um_stackwin_put(int i)
{
	OK(i >= 0 && i < slots && slot_used[i], "slot %d is put back, and was not given", i);
	slot_used[i] = 0;
	memset(slot_mem[i], 0, sizeof(slot_mem[i]));
}
static bool is_slot(void *p) { return (char *)p >= slot_mem[0] && (char *)p < slot_mem[SLOTS]; }

static int host_err, host_err_n;	/* the next n clones fail with it (-1: all) */
static unsigned long tls_size = 32UL << 10;
static unsigned char in_use[PAGES];	/* by a thread, at the first page of the run */
static __thread unsigned int seed;
static __thread void *seen_entry;	/* a clone's second try has its own words in the entry stack */

unsigned long os_cohost_thread_tls_size(void) { return tls_size; }
int os_cohost_spawner_tid(void) { return 1; }

static void take(void *p, const char *what)
{
	if (is_slot(p))
		return;
	OK(!__atomic_exchange_n(&in_use[((char *)p - arena) >> PAGE_SHIFT], 1, __ATOMIC_SEQ_CST), "%s is another thread's already", what);
}
static void check_zero(void *entry)
{
	unsigned long *w = entry, i;

	for (i = 0; i < COHOST_ENTRY_SIZE / 8; i++)
		OK(!w[i], "an entry stack is handed out with %#lx at %#lx", w[i], i * 8);
}
static void use_entry(void *entry, long depth)
{
	struct cohost_perproc *pp = entry;

	memset(pp, 0x5a, sizeof(*pp));
	pp->host_tp = 1;
	cohost_canary(pp) = COHOST_CANARY;
	if (depth)
		memset((char *)entry + COHOST_ENTRY_SIZE - depth, 0x5a, depth);
}

int os_cohost_thread_create(struct os_cohost_home *home, void *entry, void *tls, unsigned long size, int clear, int *ctid)
{
	long depth;

	OK(!((unsigned long)entry & (COHOST_ENTRY_SIZE - 1)), "an entry stack that is not aligned");
	OK(is_slot(tls) == is_slot(entry) && clear == !is_slot(tls), "a slot, or pages, and whether its TLS is to be cleared");
	OK(size >= tls_size, "a host TLS block of %lu bytes", size);
	if (entry != seen_entry)
		check_zero(entry);
	seen_entry = entry;
	if (__atomic_load_n(&host_err_n, __ATOMIC_SEQ_CST)) {
		if (host_err_n > 0)
			host_err_n--;
		use_entry(entry, 16);
		return host_err;
	}
	seen_entry = NULL;
	take(entry, "an entry stack");
	take(tls, "a host TLS block");
	/* deep ones are rare: 20 KiB of 60 is the most a phone has shown */
	depth = 16 + (rand_r(&seed) % (rand_r(&seed) % 16 ? 20 << 10 : (60 << 10) - 24)) / 8 * 8;
	use_entry(entry, depth);
	memset(tls, 0xc3, size);
	home->pid = 1000;
	return 0;
}

/* ---- */
/* cohost_reap(), once the host thread is gone */
static void reap(struct cohost_child *c)
{
	if (!is_slot(c->entry))
		in_use[virt_to_page(c->entry) - pages] = 0;
	if (c->tls && !is_slot(c->tls))
		in_use[virt_to_page(c->tls) - pages] = 0;
	cohost_child_free(c);
}
static struct cohost_child *new_thread(int *err)
{
	struct task_struct p = { 0 };

	*err = cohost_thread_create(&p);
	OK(!*err == !!p.thread.cohost_child, "error %d and a child %p", *err, p.thread.cohost_child);
	return p.thread.cohost_child;
}
static struct cohost_child *new_fork(int *err)
{
	struct task_struct p = { 0 };

	*err = cohost_fork_prepare(&p);
	if (p.thread.cohost_child) {
		take(p.thread.cohost_child->entry, "an entry stack");
		check_zero(p.thread.cohost_child->entry);
		if (rand_r(&seed) % 8)		/* else: killed before it ever ran */
			use_entry(p.thread.cohost_child->entry, 16 + rand_r(&seed) % 2048 * 8);
	}
	return p.thread.cohost_child;
}

static unsigned long pool_pages(void)
{
	return ((unsigned long)cohost_entries.free << COHOST_ENTRY_ORDER) + ((unsigned long)cohost_tlses.free << cohost_tlses.order);
}
static void check_balance(const char *when)
{
	wq_flush();
	OK(mem_used == pool_pages(), "%s: %lu pages in use, %lu of them in the pools", when, mem_used, pool_pages());
	OK(!cohost_stat_held.v, "%s: held_bytes %ld", when, cohost_stat_held.v);
	OK(cohost_entries.free <= cohost_pool_want && cohost_tlses.free <= cohost_pool_want, "%s: more in a pool than it may have", when);
}
static void pool_empty(void)		/* as at a boot with other parameters */
{
	int o;

	wq_flush();
	for (o = 0; o < 2; o++) {
		struct cohost_stack_pool *p = o ? &cohost_tlses : &cohost_entries;

		while (p->free) {
			struct page *pg = list_first_entry(&p->pages, struct page, lru);

			list_del(&pg->lru);
			p->free--;
			__free_pages(pg, p->order);
		}
		p->low = 0;
		p->taken.v = p->missed.v = 0;
		p->light = false;
	}
	cohost_pool_want = 0;
	cohost_tlses.order = 0;
	cohost_stack_allocs.v = cohost_stack_retries.v = cohost_stack_fails.v = 0;
	cohost_clone_waits.v = cohost_clone_gave_up.v = cohost_clone_host_fails.v = cohost_clone_briefs.v = 0;
	cohost_clone_vain = 0;
	drains = 0;
	OK(!mem_used, "%lu pages lost", mem_used);
}

/* threads that come and go at random; what each has at most, how many rounds */
static int storm_have, storm_rounds, storm_eagain;
static void *storm(void *arg)
{
	struct task_struct me = { .signal = (long)arg % 2 ? &app_sig : &system_sig, .comm = "storm", .pid = 100 + (long)arg };
	struct cohost_child *c[64] = { NULL };
	int i, k, err;

	current = &me;
	seed = 77 + (long)arg;
	for (i = 0; i < storm_rounds + storm_have; i++) {
		k = i < storm_rounds ? rand_r(&seed) % storm_have : i - storm_rounds;
		if (c[k]) {
			reap(c[k]);
			c[k] = NULL;
		} else if (i < storm_rounds) {
			c[k] = rand_r(&seed) % 4 ? new_thread(&err) : new_fork(&err);
			if (!c[k]) {
				OK(err == -EAGAIN, "a clone fails with %d", err);
				__atomic_add_fetch(&storm_eagain, 1, __ATOMIC_SEQ_CST);
			}
		}
		OK(READ_ONCE(cohost_entries.free) <= max(cohost_pool_want, 0) && READ_ONCE(cohost_tlses.free) <= max(cohost_pool_want, 0),
		   "a pool has %d and %d, %d is the most", cohost_entries.free, cohost_tlses.free, cohost_pool_want);
	}
	current = &first_task;
	return NULL;
}
static void storms(int threads, int have, int rounds)
{
	pthread_t t[16];
	long i;

	storm_have = have, storm_rounds = rounds, storm_eagain = 0;
	for (i = 0; i < threads; i++)
		pthread_create(&t[i], NULL, storm, (void *)i);
	for (i = 0; i < threads; i++)
		pthread_join(t[i], NULL);
}

/*
 * An app that makes threads while the refill has to reclaim each run it gets, on a clock of its own: how fast this computer is
 * changes nothing. Both go on at the same time, but for one that finds a pool at its end: it reclaims, too, before it goes on.
 */
static struct cohost_child *crowd[400];
static int crowd_n, crowd_left, crowd_gap, crowd_cost, crowd_before;	/* the last: reclaims of the refill before the many come */
static unsigned long crowd_next;
static struct task_struct crowd_app = { .signal = &app_sig, .comm = "crowd", .pid = 8 };

static void crowd_until(unsigned long us)
{
	struct task_struct *was = current;
	int err, missed;

	current = &crowd_app;
	for (; crowd_left && crowd_next <= us; crowd_left--) {
		missed = cohost_entries.missed.v + cohost_tlses.missed.v;
		OK((crowd[crowd_n++] = new_thread(&err)), "no thread: %d", err);
		crowd_next += crowd_gap + crowd_cost * (cohost_entries.missed.v + cohost_tlses.missed.v - missed);
	}
	current = was;
}
static void virt_reclaim(void)
{
	crowd_until(virt_us + crowd_cost);
	virt_us += crowd_cost;
}
static void virt_run(unsigned long us)
{
	unsigned long end = virt_us + us, at;

	for (;;) {
		struct delayed_work *w = wq_work;

		at = w ? max(wq_at * 1000 / HZ * 1000, virt_us) : end;
		if (crowd_left && crowd_next < at)
			at = max(crowd_next, virt_us), w = NULL;
		if (at >= end)
			break;
		virt_us = at;
		if (w) {
			wq_work = NULL;
			w->fn(&w->work);
		} else
			crowd_until(at);
	}
	virt_us = max(virt_us, end);
}
/* `before` threads that stay, 4 s, then `more` of them, one each gap us; a round of reclaim takes cost us */
static void crowd_make(int before, int more, int gap, int cost)
{
	pool_empty();
	cohost_pool_init();
	need_reclaim = 1;
	refill_seen_clear();
	crowd_n = 0, crowd_gap = gap, crowd_cost = cost;
	WRITE_ONCE(virt_us, now_ms() * 1000);
	usleep(1000);		/* the worker's last look */
	crowd_left = before, crowd_next = virt_us;
	virt_run(4000000);
	OK(!crowd_left && !cohost_entries.missed.v && !cohost_tlses.missed.v, "%d of %d threads are not there, or missed a pool", crowd_left, before);
	crowd_before = heavies;
	refill_seen_clear();
	crowd_left = more, crowd_next = virt_us;
	virt_run(2000000);
	OK(!crowd_left, "%d of %d threads are not there", crowd_left, more);
}
static void crowd_gone(void)
{
	need_reclaim = 0;
	WRITE_ONCE(virt_us, 0);
	wq_at = 0;
	while (crowd_n)
		reap(crowd[--crowd_n]);
	check_balance("after a crowd");
}

static void *later(void *arg)		/* memory is back, or the clone is killed, after a while */
{
	sleep_ms(300);
	if (arg)
		__atomic_store_n((int *)arg, 1, __ATOMIC_SEQ_CST);
	else
		__atomic_store_n(&mem_short, 0, __ATOMIC_SEQ_CST);
	return NULL;
}

int main(void)
{
	struct cohost_child *held[256], *c;
	struct os_cohost_host_usage u;
	struct task_struct app = { .signal = &app_sig, .comm = "app", .pid = 7 };
	unsigned long t0, ms;
	unsigned char *core = calloc(1, PAGES);
	pthread_t t, w;
	int i, n, err, most_missed = 0;

	setvbuf(stdout, NULL, _IOLBF, 0);
	arena = mmap(NULL, (PAGES << PAGE_SHIFT) + COHOST_ENTRY_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	arena = (char *)(((unsigned long)arena + COHOST_ENTRY_SIZE - 1) & ~(COHOST_ENTRY_SIZE - 1));
	madvise(arena, PAGES << PAGE_SHIFT, MADV_NOHUGEPAGE);
	pthread_create(&w, NULL, wq_main, NULL);

	/* 1. at boot: how many, and not touched */
	cohost_pool_init();
	OK(cohost_pool_want == 256 && cohost_entries.free == 256 && cohost_tlses.free == 256 && cohost_entries.low == 256,
	   "with 4608 MiB: want %d, %d and %d there", cohost_pool_want, cohost_entries.free, cohost_tlses.free);
	OK(!mincore(arena, PAGES << PAGE_SHIFT, core), "mincore");
	for (i = n = 0; i < (int)PAGES; i++)
		n += core[i] & 1;
	OK(!n && !zeroed_refills, "filling the pools touched %d pages", n);
	pool_empty();
	mem_total = 1024UL << 8;
	cohost_pool_init();
	OK(pool_pages() <= mem_total / 128 && pool_pages() > mem_total / 150, "with 1024 MiB: %lu pages in the pools", pool_pages());
	pool_empty();
	mem_total = 4608UL << 8;
	printf("ok: 256 of each, less with less memory, none of it touched\n");

	/* 2. many at once, all kinds of depth: zero, nobody else's, never too many, none lost */
	cohost_pool_init();
	storms(8, 60, 1500);
	check_balance("after the storm");
	OK(cohost_entries.taken.v > 1000 && cohost_tlses.taken.v > 1000, "the pools were hardly used");
	OK(!storm_eagain && !cohost_stack_fails.v && !cohost_entry_overflows.v, "%d clones failed", storm_eagain);
	n = cohost_entries.taken.v;
	/* and with pools that are too small for them, and only what comes back to fill them */
	pool_empty();
	cohost_entry_pool = 100;
	cohost_pool_init();
	refill_short = 1;
	storms(8, 60, 1500);
	refill_short = 0;
	check_balance("after the storm on small pools");
	OK(cohost_entries.taken.v > 500 && cohost_entries.missed.v > 20 && cohost_tlses.missed.v > 0, "small pools: %d taken, %d missed", cohost_entries.taken.v, cohost_entries.missed.v);
	OK(!storm_eagain && !cohost_stack_fails.v && !cohost_entry_overflows.v, "%d clones failed", storm_eagain);
	printf("ok: 8 threads, %d stacks from the pools; %d and %d not, from small ones\n", n, cohost_entries.taken.v, cohost_entries.missed.v);
	pool_empty();
	cohost_entry_pool = 256;
	cohost_pool_init();

	/* 3. a stack that was run over is as clean as the rest the next time; so is one that was used to its end */
	for (i = 0; i < 2; i++) {
		c = new_thread(&err);
		use_entry(c->entry, i ? (60 << 10) - 8 : 60 << 10);
		memset(c->entry, 0x77, 4096);
		if (i)
			cohost_canary((struct cohost_perproc *)c->entry) = COHOST_CANARY;
		n = virt_to_page(c->entry) - pages;
		reap(c);
		c = new_thread(&err);
		OK(virt_to_page(c->entry) - pages == n, "what came back last does not go out first");
		reap(c);
	}
	OK(cohost_entry_overflows.v == 1, "%d stacks run over", cohost_entry_overflows.v);

	/* 4. nothing in the buddy lists, nothing comes: apps leave the system its part; and what each is told */
	wq_flush();
	cohost_entries.low = cohost_entries.free;
	mem_short = 3;
	cohost_clone_wait_ms = 0;
	current = &app;
	for (n = 0; n < 256 && (held[n] = new_thread(&err)); n++)
		;
	OK(err == -EAGAIN && n == cohost_pool_want - 64, "an app got %d stacks, then %d", n, err);
	OK(cohost_entries.low == 64 && cohost_stack_fails.v == 1, "lowest %d, fails %d", cohost_entries.low, cohost_stack_fails.v);
	OK(strstr(log_buf, "a clone of pid 7 (app) fails: no guest memory for its entry stack"), "the report says: %s", log_buf);
	current = &first_task;
	for (; n < 256 && (held[n] = new_thread(&err)); n++)
		;
	OK(n == cohost_pool_want && !cohost_entries.free && !cohost_entries.low, "the system got %d", n);
	/* the refill tries on, but not all the time */
	no_retry_tries = 0;
	sleep_ms(4000);
	OK(no_retry_tries >= 4 && no_retry_tries <= 28, "%lu tries to fill the pools in 4 s without memory", no_retry_tries);
	/* no waiting, no fork either */
	log_clear();
	OK(!new_fork(&err) && err == -EAGAIN && strstr(log_buf, "its entry stack") && strstr(log_buf, "no stacks for a fork child"), "a fork says %s", log_buf);
	mem_short = 1;
	log_clear();
	OK(!new_fork(&err) && err == -EAGAIN && strstr(log_buf, "its kernel stack"), "a fork says %s", log_buf);
	mem_short = 3;
	/* an entry stack is there, no TLS */
	reap(held[--n]);
	c = page_address(cohost_pool_get(&cohost_tlses));
	log_clear();
	OK(!new_thread(&err) && err == -EAGAIN && strstr(log_buf, "its host TLS"), "without TLS: %s", log_buf);
	cohost_free_tls(&pages[((char *)c - arena) >> PAGE_SHIFT], cohost_tlses.order);

	/* 5. wait for it: memory that comes in time; then not at all, for 3 s and no more; then a kill */
	OK(cohost_entries.free == 1, "%d left", cohost_entries.free);
	held[n++] = new_thread(&err);
	cohost_clone_wait_ms = 60000;
	drains = cohost_clone_waits.v = cohost_stack_fails.v = 0;
	log_clear();
	pthread_create(&t, NULL, later, NULL);
	c = new_thread(&err);
	OK(c && !err && cohost_clone_waits.v == 1 && !cohost_stack_fails.v && !cohost_clone_gave_up.v, "waiting for memory: %d", err);
	OK(strstr(log_buf, "waits: no guest memory for its entry stack"), "waiting says %s", log_buf);
	pthread_join(t, NULL);
	reap(c);
	for (i = 0; i < n; i++)
		reap(held[i]);
	check_balance("with memory again");
	printf("ok: 64 are the system's, what is short is named, memory that comes back is found\n");

	for (i = 0; i < 2; i++) {
		pool_empty();
		cohost_entry_pool = 0;
		mem_short = 3;
		drains = 0;
		t0 = now_ms();
		c = i ? new_fork(&err) : new_thread(&err);
		ms = now_ms() - t0;
		OK(!c && err == -EAGAIN && ms >= 2900 && ms < 4500, "%s without memory: %d after %lu ms", i ? "a fork" : "a thread", err, ms);
		OK(drains == 1, "%lu times all CPUs were made to drain their lists", drains);
		OK(cohost_clone_waits.v == 1 && cohost_clone_gave_up.v == 1 && cohost_stack_fails.v == 1 && !cohost_clone_host_fails.v, "waits %d gave up %d fails %d",
		   cohost_clone_waits.v, cohost_clone_gave_up.v, cohost_stack_fails.v);
		OK(cohost_clone_longest_ms >= 2900 && cohost_clone_longest_ms < 4500, "longest %u ms", cohost_clone_longest_ms);
	}
	for (i = 0; i < 2; i++) {
		app.killed = 0;
		cohost_clone_vain = 0;
		current = &app;
		log_clear();
		pthread_create(&t, NULL, later, &app.killed);
		t0 = now_ms();
		c = i ? new_fork(&err) : new_thread(&err);
		ms = now_ms() - t0;
		OK(!c && err == -EAGAIN && ms < 1200, "a killed %s waits %lu ms", i ? "fork" : "thread", ms);
		OK(strstr(log_buf, "was killed: no guest"), "killed: %s", log_buf);
		pthread_join(t, NULL);
		current = &first_task;
	}
	OK(!cohost_clone_vain, "a clone that was killed says that waiting is no use");
	mem_short = 0;
	OK(!mem_used, "%lu pages lost by clones that failed", mem_used);
	printf("ok: 3 s and no more, a kill ends it at once, one drain\n");

	/* 5a. the refill leaves the last quarter to kswapd, and reclaims at once when there is less than the rest */
	cohost_clone_wait_ms = 0;
	for (i = 0; i < 3; i++) {	/* small runs are there for the asking; they are not; they are not, and cohost_pool_reclaim=1 */
		static struct cohost_child *many[400];
		int most = i ? 400 : 100;

		pool_empty();
		cohost_pool_reclaim = i == 2;
		cohost_entry_pool = 256;
		cohost_pool_init();
		refill_seen_clear();
		current = &app;
		if (i) {	/* the naps grow to a second */
			need_reclaim = 1;
			for (n = 0; n < 70; n++)
				many[n] = new_thread(&err);
			sleep_ms(3000);
		} else
			n = 0;
		if (i == 1)	/* one nap is just beginning */
			for (unsigned long was = lights; lights < was + 2; )
				usleep(200);
		OK(i != 1 || (heavies == 2 * (70 - 64) && lights > 2 && lights <= 2 * 32 && cohost_entries.free == 192 && cohost_tlses.free == 192 && cohost_pool_short.v == (long)lights),
		   "70 threads and no memory without reclaim: %d there, %lu tries with it, %lu without, %ld in vain", cohost_entries.free, heavies, lights, cohost_pool_short.v);
		for (; n < most; n++) {
			many[n] = new_thread(&err);
			usleep(50);
		}
		OK(!light_bad, "round %d: the refill asks with other flags", i);
		if (i == 0)
			OK(lights && !cohost_pool_short.v, "with memory %lu tries of the refill may not reclaim, %ld in vain", lights, cohost_pool_short.v);
		if (i == 1)
			OK(heavies && heavy_most[4] == 191 && heavy_most[3] == 191 && light_least[4] > 150 && light_least[3] > 150,
			   "it reclaims with %d and %d in the pools at most; without it goes on down to %d and %d", heavy_most[4], heavy_most[3], light_least[4], light_least[3]);
		if (i == 2)
			OK(heavies && !lights && heavy_most[4] == 255, "cohost_pool_reclaim=1: %lu tries without", lights);
		OK(um_stalls[UM_STALL_POOL].v == (i ? (long)heavies : 0) && um_stalls[UM_STALL_RUN].v == um_stalls[UM_STALL_POOL].v &&
		   (!i || (um_stalls[UM_STALL_BIG].v > 0 && um_stalls[UM_STALL_BIG].v < um_stalls[UM_STALL_RUN].v)),
		   "%lu tries that reclaimed, counted: pool %ld, runs %ld, big %ld", heavies, um_stalls[UM_STALL_POOL].v, um_stalls[UM_STALL_RUN].v, um_stalls[UM_STALL_BIG].v);
		if (i == 1) {	/* nor is there any with it: naps, however many threads come and go */
			struct cohost_child *back;

			need_reclaim = 2;
			OK((back = new_thread(&err)), "no thread: %d", err);
			sleep_ms(3000);
			heavies = 0;
			for (n = 0; n < 200; n++) {
				reap(back);
				back = new_thread(&err);
				usleep(1000);
			}
			OK(heavies <= 2 * 10, "%lu tries to reclaim while 200 threads come and go in 2 s", heavies);
			reap(back);
		}
		need_reclaim = 0;
		/* once the refill is done its worker may be anybody's; a single page is not a run */
		wq_flush();
		current = &first_task;
		refill_seen_clear();
		um_stall_note(0);
		OK(!um_stalls[UM_STALL_POOL].v && !um_stalls[UM_STALL_RUN].v, "a stall of another work counts as the pool's, or one page as a run");
		for (n = 0; n < most; n++)
			reap(many[n]);
		check_balance("after reclaim only below three quarters");
	}
	cohost_pool_reclaim = false;
	printf("ok: no reclaim for the last quarter of the pools, for the rest at once; cohost_pool_reclaim=1: always\n");

	/*
	 * And whether an app has to reclaim itself, with rounds of reclaim that take their time: a cold start of 100 threads never
	 * does, whatever was taken before; of 150 not if it is no faster than one each 300 us; what is more is short of both alike.
	 */
	for (i = 0; i < 2 * 3 * 6; i++) {
		static const int gaps[] = { 50, 100, 300 }, before[] = { 0, 40, 60, 70, 100, 128 };
		int cost = i % 2 ? 1000 : 300, gap = gaps[i / 2 % 3], had = before[i / 6];

		crowd_make(had, 100, gap, cost);
		OK(crowd_before == 2 * max(had - 64, 0), "%d threads, one by one: %d rounds of reclaim", had, crowd_before);
		OK(!cohost_entries.missed.v && !cohost_tlses.missed.v, "100 after %d, one each %d us, %d us a round: not in the pools %d and %d", had, gap, cost, cohost_entries.missed.v, cohost_tlses.missed.v);
		crowd_gone();
		crowd_make(had, gap == 300 ? 150 : 180, gap, cost);
		OK(gap < 300 || (!cohost_entries.missed.v && !cohost_tlses.missed.v), "150 after %d, one each %d us, %d us a round: not in the pools %d and %d", had, gap, cost, cohost_entries.missed.v, cohost_tlses.missed.v);
		OK(abs(cohost_entries.missed.v - cohost_tlses.missed.v) <= 4, "180 after %d: not in the pools %d and %d", had, cohost_entries.missed.v, cohost_tlses.missed.v);
		if (gap < 300 && had >= 64)
			most_missed = max(most_missed, cohost_entries.missed.v + cohost_tlses.missed.v);
		crowd_gone();
	}
	OK(most_missed > 20, "180 at once and at most %d not in the pools: there is no hurry in this test", most_missed);
	/* the old way: always full again, and all the entry stacks first */
	cohost_pool_reclaim = true;
	crowd_make(70, 150, 300, 300);
	OK(crowd_before == 140 && !cohost_entries.missed.v && !cohost_tlses.missed.v, "cohost_pool_reclaim=1: 70 threads, %d rounds of reclaim", crowd_before);
	crowd_gone();
	crowd_make(64, 150, 100, 300);
	OK(!crowd_before && !cohost_entries.missed.v && cohost_tlses.missed.v == 22, "cohost_pool_reclaim=1: not in the pools %d and %d", cohost_entries.missed.v, cohost_tlses.missed.v);
	crowd_gone();
	cohost_pool_reclaim = false;
	/* no runs of 16 pages, but of 8 there are: the TLS are filled for all that */
	pool_empty();
	cohost_pool_init();
	mem_short = 4;
	for (n = 0; n < 100; n++)
		crowd[n] = new_thread(&err);
	sleep_ms(1500);
	OK(cohost_entries.free == 156 && cohost_tlses.free >= 250, "without runs of 16 the pools have %d and %d", cohost_entries.free, cohost_tlses.free);
	mem_short = 0;
	while (n)
		reap(crowd[--n]);
	check_balance("after a time without runs of 16");
	printf("ok: 100 threads at once are always in the pools, 150 in 45 ms, too; with 180 in 9 ms at most %d stacks are not\n", most_missed);

	/* 5b. many in a row, threads and forks, for want of memory and of host threads: 3 s once, not each time */
	cohost_clone_wait_ms = 3000;
	for (i = 0; i < 2; i++) {
		pool_empty();
		cohost_entry_pool = i ? 256 : 0;
		cohost_pool_init();
		mem_short = i ? 0 : 3;
		host_err = -EAGAIN, host_err_n = i ? -1 : 0;
		t0 = now_ms();
		for (n = 0; n < 12; n++) {
			c = !i && n % 3 == 2 ? new_fork(&err) : new_thread(&err);
			OK(!c && err == -EAGAIN, "clone %d without what it needs: %d", n, err);
			OK(n || !cohost_clone_briefs.v, "the first one did not wait");
		}
		ms = now_ms() - t0;
		OK(ms >= 3900 && ms < 4950, "12 clones in a row, none of them worked, took %lu ms", ms);
		OK(cohost_clone_waits.v == 12 && cohost_clone_briefs.v == 11 && cohost_clone_gave_up.v == 12, "waits %d brief %d gave up %d",
		   cohost_clone_waits.v, cohost_clone_briefs.v, cohost_clone_gave_up.v);
		/* one that waits a moment and gets it: the next waits as ever, and finds what comes after 300 ms */
		if (i) {
			host_err_n = 2;
			c = new_thread(&err);
			OK(c && cohost_clone_briefs.v == 12 && !cohost_clone_vain, "a short wait that was worth it: %d", err);
			reap(c);
			host_err_n = 6;		/* 10 20 40 80 160 200 */
			c = new_thread(&err);
			OK(c && cohost_clone_briefs.v == 12, "the next one does not wait: %d", err);
			reap(c);
		} else {
			/* or just later */
			sleep_ms(COHOST_CLONE_VAIN_S * 1000 + 200);
			pthread_create(&t, NULL, later, NULL);
			c = new_thread(&err);
			OK(c && cohost_clone_briefs.v == 11, "10 s later it does not wait: %d", err);
			pthread_join(t, NULL);
			reap(c);
		}
	}
	cohost_entry_pool = 0;
	check_balance("after many in a row");
	printf("ok: 12 clones in a row wait %lu ms in all\n", ms);

	/* 6. the host has no thread: the same, but told apart */
	cohost_entry_pool = 256;
	pool_empty();
	cohost_pool_init();
	host_err = -EAGAIN, host_err_n = 3;
	log_clear();
	c = new_thread(&err);
	OK(c && !host_err_n && cohost_clone_waits.v == 1 && !cohost_clone_host_fails.v && !drains, "a host that recovers: %d", err);
	OK(strstr(log_buf, "waits: the host's clone() returned -11"), "the host's says %s", log_buf);
	reap(c);
	cohost_clone_wait_ms = 100;
	host_err = -ENOMEM, host_err_n = -1;
	log_clear();
	c = new_thread(&err);
	OK(!c && err == -ENOMEM && cohost_clone_host_fails.v == 1 && !cohost_stack_fails.v && strstr(log_buf, "fails: the host's clone() returned -12"),
	   "a host that does not: %d, %s", err, log_buf);
	host_err = -EINVAL;
	i = cohost_clone_waits.v;
	OK(!new_thread(&err) && err == -EINVAL && cohost_clone_waits.v == i, "an error that waiting does not mend: %d", err);
	host_err_n = 0;
	check_balance("after the host's refusals");

	/* 7. cohost_fail_stack=N, pools or not: nobody fails who may wait, and without waiting each failure is one EAGAIN */
	for (n = 0; n < 2; n++) {
		pool_empty();
		cohost_entry_pool = n ? 0 : 256;
		cohost_pool_init();
		cohost_fail_stack = 3;
		cohost_clone_wait_ms = 3000;
		ratelimit_on = 1;
		storms(4, 16, 60);
		OK(!storm_eagain && !cohost_stack_fails.v && cohost_clone_waits.v > 20, "every third fails: %d clones failed, %d waited", storm_eagain, cohost_clone_waits.v);
		cohost_clone_wait_ms = 0;
		storms(4, 16, 400);
		OK(storm_eagain > 100 && storm_eagain == cohost_stack_fails.v, "%d clones said EAGAIN, %d failed stack allocations are counted", storm_eagain, cohost_stack_fails.v);
		cohost_fail_stack = 0;
		check_balance("after every third failed");
	}
	printf("ok: the host's refusals, cohost_fail_stack\n");

	/* 8. off: straight from and to the buddy lists */
	pool_empty();
	cohost_pool_init();
	storms(4, 16, 500);
	OK(!cohost_pool_want && !cohost_entries.taken.v && !cohost_entries.missed.v && !cohost_tlses.taken.v && !mem_used && !storm_eagain, "cohost_entry_pool=0 uses the pools");
	/* and a libc that needs more than 32 KiB: pools of that size */
	cohost_entry_pool = 256;
	tls_size = 40 << 10;
	cohost_pool_init();
	OK(cohost_tlses.order == 4 && cohost_tlses.free == 256, "TLS of 40 KiB: order %u, %d", cohost_tlses.order, cohost_tlses.free);
	storms(4, 16, 300);
	check_balance("with a larger TLS");
	pool_empty();
	printf("ok: off is off; larger TLS blocks\n");

	/* 9. um_stackwin: slots while there are any, then pages; a clone that fails gives its slot back */
	tls_size = 32 << 10;
	slots = SLOTS;
	cohost_pool_init();
	OK(!cohost_pool_want && !cohost_entries.free, "um_stackwin, and pools of %d", cohost_pool_want);
	for (i = 0; i < SLOTS + 2; i++)
		OK((held[i] = i == 1 ? new_fork(&err) : new_thread(&err)) && is_slot(held[i]->entry) == (i < SLOTS), "thread %d: %d", i, err);
	OK(cohost_stat_held.v == (16 << 10) + 2 * (96 << 10), "held_bytes %ld with four slots", cohost_stat_held.v);
	OK(mem_used == 4 + 2 * 24, "%lu pages with four slots", mem_used);
	reap(held[2]);
	host_err = -EINVAL, host_err_n = 1;
	OK(!new_thread(&err) && err == -EINVAL && !slot_used[2], "a clone that failed: %d, its slot %d", err, slot_used[2]);
	mem_short = 1;
	OK(!new_fork(&err) && err == -EAGAIN && !slot_used[2], "a fork without a kernel stack: %d, its slot %d", err, slot_used[2]);
	mem_short = 0;
	seen_entry = NULL;
	OK((held[2] = new_thread(&err)) && held[2]->slot == 2, "the slot that is free is not taken");
	for (i = 0; i < SLOTS + 2; i++)
		reap(held[i]);
	for (i = 0; i < SLOTS; i++)
		OK(!slot_used[i], "slot %d is lost", i);
	check_balance("with slots");
	slots = 0;
	printf("ok: um_stackwin's slots, and pages when they are used up\n");

	/* 10. the host's numbers; what bionic_measure() makes of a thread's layout */
	os_cohost_host_usage(&u);
	OK(u.here == 2 && u.all > 2 && (u.nproc > 0 || u.nproc == -1), "the host: %ld threads, %ld here, limit %ld", u.all, u.here, u.nproc);
	{
		unsigned long *m = calloc(1, 1 << 20), *tp = m + (512 << 10) / 8;

		fake_tp = (unsigned long)tp;
		tp[-1] = fake_tp - 12256, tp[1] = tp[-1] - 832;
		bionic_measure();
		OK(bionic_tls_space == 16 << 10 && bionic_thread_space == 8 << 10, "today's bionic: %lu %lu", bionic_tls_space, bionic_thread_space);
		tp[1] = (unsigned long)&u, tp[-1] = fake_tp + 4096;	/* the main thread; a borrower's thread */
		bionic_measure();
		OK(bionic_tls_space == 16 << 10 && bionic_thread_space == 8 << 10, "a layout that tells nothing: %lu %lu", bionic_tls_space, bionic_thread_space);
		tp[-1] = fake_tp - 17000, tp[1] = tp[-1] - 8208;
		bionic_measure();
		OK(bionic_tls_space == 20 << 10 && bionic_thread_space == 12 << 10, "a larger bionic: %lu %lu", bionic_tls_space, bionic_thread_space);
	}
	printf("ok: the host's numbers, bionic's layout\n");
	return 0;
}
