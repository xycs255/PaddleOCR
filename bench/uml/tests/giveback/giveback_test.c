// What /proc/um_give_back may and may not do to the guest's memory; see check-giveback.sh. um_give_back.c is included
// unchanged, against a small buddy allocator over a real memfd (kshim.h).
#include "um_give_back.c"

int bad, checks, drained, fail_punch, punches, late, sig;
long punch_max;
bool poisoning, mglru;
int um_file_order, um_file_order_rw;
unsigned long vmstat[5], drop_asked;
long long slept;
/* the "page cache": blocks that the drop frees, how long that takes, and what was given back when it began */
static struct { long pfn[64]; int n, ms, calls; unsigned long given; } cache = { .given = -1ul };
unsigned long long physmem_size = NPAGES * PAGE_SIZE;
struct shared *sh;
static int memfd;
static char *ram;

int phys_mapping(unsigned long phys, unsigned long long *off) { *off = phys; return memfd; }
#ifdef HAVE_HOLD
unsigned long um_hold_pages;
#endif
#ifdef HAVE_STEP
static bool little_;
unsigned long um_drop_file_cache(unsigned long nr, unsigned int max_ms, bool little)
#else
unsigned long um_drop_file_cache(unsigned long nr, unsigned int max_ms)
#endif
{
	unsigned long n = 0;

#ifdef HAVE_STEP
	little_ = little;
#endif
	OK(max_ms > 0 && max_ms <= GB_FREE_MS);
	drop_asked = nr;
	cache.calls++;
	cache.given = gb.given;
	slept += cache.ms * 1000000ll;
	for (; cache.n && n < nr; n += 1 << 8)
		free_block(cache.pfn[--cache.n], 8);
	return n;
}
int os_stat_fd(const int fd, struct uml_stat *u)
{
	struct stat st;

	if (fstat(fd, &st))
		return -errno;
	u->ust_blocks = st.st_blocks;
	return 0;
}
int test_fallocate(int fd, int mode, off_t off, off_t len)
{
	punches++;
	punch_max = max(punch_max, (long)len);
	if (fail_punch && !--fail_punch) {
		errno = EPERM;
		return -1;
	}
	return fallocate(fd, mode, off, len);
}

// ---- the buddy allocator ----

static void add(struct zone *z, int pfn, unsigned o, bool tail)
{
	struct page *p = &sh->page[pfn];

	p->buddy = true;
	p->order = o;
	p->next = tail ? -1 : z->head[o];
	p->prev = tail ? z->tail[o] : -1;
	*(p->prev < 0 ? &z->head[o] : &sh->page[p->prev].next) = pfn;
	*(p->next < 0 ? &z->tail[o] : &sh->page[p->next].prev) = pfn;
	z->nr_free += 1ul << o;
}
static void del(struct zone *z, int pfn)
{
	struct page *p = &sh->page[pfn];

	*(p->prev < 0 ? &z->head[p->order] : &sh->page[p->prev].next) = p->next;
	*(p->next < 0 ? &z->tail[p->order] : &sh->page[p->next].prev) = p->prev;
	p->buddy = false;
	z->nr_free -= 1ul << p->order;
}
static void put(struct zone *z, unsigned long pfn, unsigned o, bool tail)
{
	for (; o < MAX_PAGE_ORDER; o++) {
		unsigned long b = pfn ^ (1ul << o);

		if (b >= NPAGES || !sh->page[b].buddy || sh->page[b].order != o)
			break;
		del(z, b);
		pfn &= ~(1ul << o);
	}
	add(z, pfn, o, tail);
}
long alloc_block(unsigned order)
{
	struct zone *z = &sh->zone;
	long pfn = -1;

	pthread_mutex_lock(&z->lock);
	for (unsigned o = order; o <= MAX_PAGE_ORDER; o++) {
		if (z->head[o] < 0)
			continue;
		pfn = z->head[o];
		del(z, pfn);
		while (o > order)
			o--, add(z, pfn + (1l << o), o, false);
		break;
	}
	pthread_mutex_unlock(&z->lock);
	return pfn;
}
void free_block(unsigned long pfn, unsigned order)
{
	pthread_mutex_lock(&sh->zone.lock);
	put(&sh->zone, pfn, order, false);
	pthread_mutex_unlock(&sh->zone.lock);
}
int __isolate_free_page(struct page *page, unsigned int order)
{
	if (sh->zone.nr_free < sh->zone.min + (1ul << order))
		return 0;
#ifndef BROKEN_ISOLATE		// the self-check of this test: blocks that stay allocatable while they are punched
	del(&sh->zone, page_to_pfn(page));
#endif
	sh->held += 1 << order;
	return 1 << order;
}
void __putback_isolated_page(struct page *page, unsigned int order, int mt)
{
	(void)mt;
	sh->held -= 1 << order;
#ifndef BROKEN_ISOLATE
	put(&sh->zone, page_to_pfn(page), order, true);
#endif
}

// ---- helpers ----

static void setup(void)
{
	memfd = memfd_create("uml-physmem", MFD_CLOEXEC);
	OK(!ftruncate(memfd, physmem_size));
	ram = mmap(NULL, physmem_size, PROT_READ | PROT_WRITE, MAP_SHARED, memfd, 0);
	sh = mmap(NULL, sizeof(*sh), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	OK(ram != MAP_FAILED && sh != MAP_FAILED);
	pthread_mutexattr_t a;
	pthread_mutexattr_init(&a);
	pthread_mutexattr_setpshared(&a, PTHREAD_PROCESS_SHARED);
	pthread_mutex_init(&sh->zone.lock, &a);
	sh->zone.end = NPAGES;
	memset(sh->zone.head, 0xff, sizeof(sh->zone.head));
	memset(sh->zone.tail, 0xff, sizeof(sh->zone.tail));
	for (unsigned long p = RESERVED; p < NPAGES; p++)
		free_block(p, 0);
}
static void fill(unsigned long pfn, unsigned long n, uint64_t tag)
{
	uint64_t *w = (uint64_t *)(ram + pfn * PAGE_SIZE);

	for (unsigned long i = 0; i < n * PAGE_SIZE / 8; i += 64)
		w[i] = tag + i;
}
static bool same(unsigned long pfn, unsigned long n, uint64_t tag)
{
	uint64_t *w = (uint64_t *)(ram + pfn * PAGE_SIZE);

	for (unsigned long i = 0; i < n * PAGE_SIZE / 8; i += 64)
		if (w[i] != tag + i)
			return false;
	return true;
}
static bool zero(unsigned long pfn)
{
	char *p = ram + pfn * PAGE_SIZE;

	return !*p && !memcmp(p, p + 1, PAGE_SIZE - 1);
}
static long ask(const char *s) { return gb_ops.proc_write(NULL, s, strlen(s), NULL); }
static const char *show(void)
{
	static struct seq_file m;

	m.len = 0;
	gb_show(&m, NULL);
	return m.buf;
}
/* the mappings of the memfd in this process (the sanitizer makes others) */
static int vmas(void)
{
	FILE *f = fopen("/proc/self/maps", "r");
	char line[500];
	int n = 0;

	while (fgets(line, sizeof(line), f))
		n += strstr(line, "uml-physmem") != NULL;
	fclose(f);
	return n;
}

// ---- the tests ----

/* a random picture of blocks in use and free ones, then everything free is given back */
static void contents(void)
{
	enum { N = 1500 };
	static long pfn[N];
	static unsigned order[N];
	unsigned long small = 0, large = 0;
	int v0, v1, n0;

	setup();
	fill(0, NPAGES, 7ull << 40);			/* everything was used once */
	for (int i = 0; i < N; i++) {
		order[i] = rand() % 100 < 70 ? rand() % 3 : rand() % 9;
		pfn[i] = alloc_block(order[i]);
	}
	for (int i = 0; i < N; i++) {
		if (pfn[i] < 0)
			continue;
		if (rand() % 3) {
			free_block(pfn[i], order[i]);
			pfn[i] = -1;
		} else {
			fill(pfn[i], 1ul << order[i], (uint64_t)(i + 1) << 32);
		}
	}
	unsigned long free = nr_free_pages();
	v0 = vmas();
	n0 = gb_backed(memfd);
	EQ(n0, NPAGES);
	OK(ask("free=9999 keep=0\n") > 0);
	v1 = vmas();
	EQ(v0, 1);
	EQ(v1, 1);
	EQ(nr_free_pages(), free);
	EQ(sh->held, 0);
	EQ(n0 - gb_backed(memfd), gb.given);
	OK(gb.given > 0);
	OK(punch_max <= 1 << 20);
	OK(!strcmp(gb.end, "all"));

	/* another process sees the same, and so does a mapping that was there before (the parent's) */
	fflush(stdout);
	for (int who = 0; who < 2; who++) {
		pid_t p = who ? 0 : fork();

		if (!p) {
			OK(same(0, RESERVED, 7ull << 40));	/* the kernel image */
			for (int i = 0; i < N; i++)
				if (pfn[i] >= 0)
					OK(same(pfn[i], 1ul << order[i], (uint64_t)(i + 1) << 32));
			for (unsigned long q = RESERVED; q < NPAGES; ) {
				struct page *pg = &sh->page[q];
				unsigned long n = pg->buddy ? 1ul << pg->order : 1;

				if (pg->buddy && pg->order >= GB_ORDER)
					for (unsigned long i = 0; i < n; i++, large++)
						OK(zero(q + i));
				else if (pg->buddy)
					small += n;		/* too small: left alone */
				q += n;
			}
			EQ(large + small, free);
			if (!who)
				_exit(!!bad);
		} else {
			int st;

			waitpid(p, &st, 0);
			EQ(st, 0);
		}
	}
	EQ(large, gb.given + gb.empty);
	/* reading made them pages again (that is the host's business); once more, then there is nothing to do */
	OK(ask("free=9999 keep=0") > 0);
	EQ(gb.given, large);
	punches = 0;
	OK(ask("free=9999 keep=0") > 0);
	EQ(punches, 0);
	EQ(gb.given, 0);
	/* and the freed memory is good memory */
	long b = alloc_block(9);
	if (b >= 0) {
		fill(b, 512, 99);
		OK(same(b, 512, 99));
	}
	printf("contents: %lu MB in holes, %lu KB free in small pieces left alone, %d mapping of the memory before and after\n", large >> 8, small << 2, v0);
}

/* how much, how long, and what is refused */
static void limits(void)
{
	char line[100];
	unsigned long before;

	setup();
	fill(0, NPAGES, 5);
	punches = 0;
	for (int i = 0; i < 5; i++) {
		static const char *const NO[] = {"x", "free=", "free=-", "drop=5", "free=1 y"};
		EQ(ask(NO[i]), -EINVAL);
	}
	memset(line, '1', sizeof(line) - 1);
	line[99] = 0;
	EQ(ask(line), -EINVAL);
	EQ(gb_write(NULL, "", 0, NULL), -EINVAL);
	poisoning = true;
	EQ(ask("free=8"), -EOPNOTSUPP);
	poisoning = false;
	mutex_lock(&gb_lock);
	EQ(ask("free=8"), -EBUSY);
	mutex_unlock(&gb_lock);
	EQ(punches, 0);
	EQ(gb.runs, 0);
	EQ(gb_backed(memfd), NPAGES);

	/* as much as asked, each time from where the last one ended */
	for (int i = 1; i <= 4; i++) {
		OK(ask("free=10 keep=0") > 0);
		EQ(gb.given, 10 << 8);
		EQ(gb.err, 0);
		OK(!strcmp(gb.end, "enough"));
		EQ(gb_backed(memfd), NPAGES - i * (10 << 8));
	}
	OK(strstr(show(), "given=10 ") && strstr(show(), "all runs=4 given=40\n"));
	/* keep: of what is free and still there */
	before = gb_backed_free(memfd);
	OK(ask("free=9999 keep=30") > 0);
	EQ(gb_backed_free(memfd), 30 << 8);
	EQ(gb.given, before - (30 << 8));
	punches = 0;
	OK(ask("free=9999 keep=30") > 0);
	OK(ask("free=9999") > 0);		/* 128 by default */
	OK(!strcmp(gb.end, "nothing"));
	EQ(punches, 0);

	/* the host refuses: nothing is lost, everything is back on the lists */
	fill(0, NPAGES, 5);
	before = nr_free_pages();
	fail_punch = 3;
	EQ(ask("free=9999 keep=0"), -EPERM);
	EQ(nr_free_pages(), before);
	EQ(sh->held, 0);
	OK(strstr(show(), "end=error err=-1"));
	EQ(gb.given, 2 << 8);
	/* stops: time, a signal, too little free memory left */
	late = 1;
	OK(ask("free=9999 keep=0") > 0);
	late = 0;
	OK(!strcmp(gb.end, "time") && gb.given <= MAX_ORDER_NR_PAGES);
	sig = 1;
	OK(ask("free=9999 keep=0") > 0);
	sig = 0;
	OK(!strcmp(gb.end, "signal"));
	sh->zone.min = nr_free_pages() - 700;
	OK(ask("free=9999 keep=0") > 0);
	OK(!strcmp(gb.end, "low"));
	EQ(nr_free_pages(), before);
	sh->zone.min = 0;

	/* cache: half of what is clean and not mapped, and no punching when only that is asked */
	vmstat[NR_ACTIVE_FILE] = 40 << 8;
	vmstat[NR_INACTIVE_FILE] = 60 << 8;
	vmstat[NR_FILE_MAPPED] = 30 << 8;
	vmstat[NR_FILE_DIRTY] = 10 << 8;
	punches = 0;
	OK(ask("cache=5") > 0);
	EQ(drop_asked, 5 << 8);
	OK(ask("cache=500") > 0);
	EQ(drop_asked, 30 << 8);
	vmstat[NR_FILE_MAPPED] = 200 << 8;	/* shmem is mapped too, and on no file list */
	OK(ask("cache=500") > 0);
	EQ(drop_asked, 0);
	EQ(punches, 0);
	OK(drained > 0);
	printf("limits: ok\n");
}

/* what is free goes first, and nobody uses up the time of the others */
static void steps(void)
{
	unsigned long have;

	setup();
	fill(0, NPAGES, 5);
	for (cache.n = 0; cache.n < 40; cache.n++)
		OK((cache.pfn[cache.n] = alloc_block(8)) >= 0);
	vmstat[NR_INACTIVE_FILE] = 80 << 8;
	have = nr_free_pages();
	OK(have > 40 << 8);

	/* enough is free already: the cache stays */
	OK(ask("cache=30 free=10 keep=0") > 0);
	EQ(cache.calls, 0);
	EQ(gb.given, 10 << 8);
	/* no time for all that is free: the cache stays, too */
	late = 1;
	OK(ask("cache=30 free=9999 keep=0") > 0);
	late = 0;
	EQ(cache.calls, 0);
	OK(!strcmp(gb.end, "time"));
	have = gb_backed_free(memfd);

	/* a drop that takes longer than everything else may: what was free has gone before, what it frees goes after */
	cache.ms = 3100;
	OK(ask("cache=16 free=9999 keep=4") > 0);
	EQ(cache.calls, 1);
#ifdef HAVE_STEP
	EQ(little_, 0);				/* the old way is as it was, slab and all */
#endif
	EQ(cache.n, 24);
	OK(cache.given + 64 > have - (4 << 8) && cache.given <= have - (4 << 8));
	EQ(gb.dropped, 16 << 8);
	OK(gb.given + 64 > have + (12 << 8) && gb.given <= have + (12 << 8));
	OK(!strcmp(gb.end, "time"));		/* there may be more to get */
	OK(gb.cache_ms >= 3100 && gb.ms >= gb.cache_ms);
	OK(strstr(show(), " cache_ms=31"));
	EQ(sh->held, 0);

	/* a fast one: at most free=N in all */
	cache.ms = 0;
	OK(ask("cache=20 free=10 keep=0") > 0);
	EQ(cache.calls, 2);
	OK(cache.given + 64 > 4 << 8 && cache.given <= 4 << 8);	/* less what lies in small pieces */
	EQ(gb.given, 10 << 8);
	OK(!strcmp(gb.end, "enough"));
	/* the drop finds nothing: no second walk */
	cache.n = 0;
	OK(ask("free=9999 keep=0") > 0);
	drained = punches = 0;
	OK(ask("cache=20 free=9999 keep=0") > 0);
	EQ(cache.calls, 3);
	EQ(drained, 1);
	EQ(punches, 0);
	EQ(gb.dropped, 0);
	OK(!strcmp(gb.end, "all"));
	/* an error of the host ends it */
	fill(0, RESERVED, 5);
	have = alloc_block(10);
	fill(have, 1024, 5);
	free_block(have, 10);
	fail_punch = 1;
	EQ(ask("cache=20 free=9999 keep=0"), -EPERM);
	EQ(cache.calls, 3);
	printf("steps: ok\n");
}

/* allocates, checks for zeroes after clearing, writes, looks again, frees */
static void user(int me, unsigned seed)
{
	enum { N = 64 };
	struct { long pfn; unsigned order; uint64_t tag; } b[N];
	uint64_t n = 0;

	for (int i = 0; i < N; i++)
		b[i].pfn = -1;
	while (!__atomic_load_n(&sh->stop, __ATOMIC_RELAXED)) {
		int i = rand_r(&seed) % N;

		if (b[i].pfn >= 0) {
			if (!same(b[i].pfn, 1ul << b[i].order, b[i].tag))
				__atomic_add_fetch(&sh->lost, 1, __ATOMIC_RELAXED);
			free_block(b[i].pfn, b[i].order);
			b[i].pfn = -1;
			__atomic_add_fetch(&sh->rounds, 1, __ATOMIC_RELAXED);
			continue;
		}
		b[i].order = rand_r(&seed) % 9;
		b[i].pfn = alloc_block(b[i].order);
		if (b[i].pfn < 0)
			continue;
		memset(ram + b[i].pfn * PAGE_SIZE, 0, PAGE_SIZE << b[i].order);	/* __GFP_ZERO */
		for (unsigned long q = 0; q < 1ul << b[i].order; q += 7)
			if (!zero(b[i].pfn + q))
				__atomic_add_fetch(&sh->dirty, 1, __ATOMIC_RELAXED);
		b[i].tag = (uint64_t)(me + 1) << 56 | ++n << 24;
		fill(b[i].pfn, 1ul << b[i].order, b[i].tag);
	}
	for (int i = 0; i < N; i++) {
		if (b[i].pfn >= 0 && !same(b[i].pfn, 1ul << b[i].order, b[i].tag))
			__atomic_add_fetch(&sh->lost, 1, __ATOMIC_RELAXED);
		if (b[i].pfn >= 0)
			free_block(b[i].pfn, b[i].order);
	}
}

#ifdef HAVE_STEP
/* um_gb_step(): small blocks only on request, the floor of the cache, no more than asked, busy, and nothing left behind */
static void flow(void)
{
	static long used[NPAGES];
	struct um_gb_step s = { .want = 512, .keep = 0, .floor = 0, .order = 4, .ms = 100 };
	long n = 0, before, pfn;

	setup();
	memset(vmstat, 0, sizeof(vmstat));
	fill(0, NPAGES, 9ull << 40);
	/* every second page is free: no block of 64 KB */
	while ((pfn = alloc_block(0)) >= 0)
		used[n++] = pfn;
	for (long i = 0; i < n; i++)
		if (used[i] & 1)
			free_block(used[i], 0);
	EQ(um_gb_step(&s), 0);
	EQ(s.given, 0);
	EQ(s.dropped, 0);
	s.order = 0;
	EQ(um_gb_step(&s), 0);
	EQ(s.given, 512);			/* that many and no more */
	OK(!strcmp(s.end, "enough"));
	s.want = NPAGES;
	s.keep = 1024;				/* these stay for the next allocations */
	s.ms = 20000;				/* 10000 holes: not out of time where the machine is busy */
	EQ(um_gb_step(&s), 0);
	EQ(s.given, nr_free_pages() - 512 - 1024);
	EQ(ask("free=9 keep=0"), 13);		/* the old way still wants 64 KB */
	EQ(gb.given, 0);
	before = nr_free_pages();
	for (long i = 0; i < n; i++)
		if (!(used[i] & 1))
			OK(same(used[i], 1, (9ull << 40) + used[i] * (PAGE_SIZE / 8)));
	EQ(before, nr_free_pages());

	/* the cache: down to the floor, only as much as is missing, and it is asked for once */
	cache.calls = 0;
	vmstat[NR_INACTIVE_FILE] = 5000;
	vmstat[NR_FILE_MAPPED] = 1000;
	s = (struct um_gb_step){ .want = 100000, .keep = 1024, .floor = 3000, .order = 4, .ms = 100 };
	EQ(um_gb_step(&s), 0);
	EQ(cache.calls, 1);
	EQ(drop_asked, 1000);
	EQ(little_, 1);
	EQ(s.dropped, 0);
	EQ(s.dry, 1);				/* there was none, whatever the counters said */
	s.floor = 4000;
	EQ(um_gb_step(&s), 0);
	EQ(cache.calls, 1);
	EQ(s.dry, 0);				/* nobody asked it */
	s.floor = 0;
	s.want = 300;
	EQ(um_gb_step(&s), 0);
	EQ(drop_asked, 300);
	/* some comes: not dry */
	pfn = 0;
	for (long i = 0; i < n; i++)
		if (!(used[i] & 1))
			free_block(used[i], 0);
	cache.pfn[0] = alloc_block(8);
	cache.n = 1;
	OK(cache.pfn[0] >= 0);
	s = (struct um_gb_step){ .want = 100000, .keep = NPAGES, .floor = 0, .order = 4, .ms = 100 };
	EQ(um_gb_step(&s), 0);
	EQ(s.dropped, 256);
	EQ(s.dry, 0);
	/* the multi-gen LRU takes no such orders: say so, and do not try */
	cache.calls = 0;
	mglru = true;
	s = (struct um_gb_step){ .want = 100000, .keep = 1024, .floor = 0, .order = 4, .ms = 100 };
	EQ(um_gb_step(&s), 0);
	EQ(cache.calls, 0);
	OK(s.given > 0 && s.dry && !strcmp(s.end, "lru_gen"));
	s.floor = NPAGES;
	EQ(um_gb_step(&s), 0);
	OK(!s.dry && strcmp(s.end, "lru_gen"));
	EQ(ask("cache=9 free=9 keep=0"), 21);
	EQ(cache.calls, 0);
	OK(!strcmp(gb.end, "lru_gen"));
	mglru = false;
#ifdef HAVE_HOLD
	/* a block that is held (um_mem_hold.c): a hole, and neither in use nor there; the last request's numbers stay */
	unsigned long gave, sum = gb.total;
	before = gb_backed_free(memfd);
	pfn = alloc_block(MAX_PAGE_ORDER);
	OK(pfn >= 0);
	fill(pfn, 1ul << MAX_PAGE_ORDER, 5);
	n = gb_backed(memfd);
	before = gb_backed_free(memfd);
	gb.given = 77;
	EQ(um_gb_hole(pfn, 1ul << MAX_PAGE_ORDER, &gave), 0);
	EQ(gave, 1ul << MAX_PAGE_ORDER);
	EQ(gb_backed(memfd), n - gave);
	EQ(gb.given, 77);
	EQ(gb.total, sum + gave);
	OK(zero(pfn));
	n = gb_backed(memfd);			/* zero() looked, so there is one page again */
	um_hold_pages = 1ul << MAX_PAGE_ORDER;
	EQ(gb_backed_free(memfd), max(n - (long)(NPAGES - um_hold_pages - nr_free_pages()), 0l));
	EQ(um_gb_hole(pfn, 1ul << MAX_PAGE_ORDER, &gave), 0);
	EQ(gave, 1);
	EQ(um_gb_hole(pfn, 1ul << MAX_PAGE_ORDER, &gave), 0);
	EQ(gave, 0);				/* not there already: that is as good */
	um_hold_pages = 0;
	mutex_lock(&gb_lock);
	EQ(um_gb_hole(pfn, 1, &gave), -EBUSY);
	mutex_unlock(&gb_lock);
	fail_punch = 1;
	fill(pfn, 1, 5);
	EQ(um_gb_hole(pfn, 1, &gave), -EPERM);
	fail_punch = 0;
	free_block(pfn, MAX_PAGE_ORDER);
#endif
	mutex_lock(&gb_lock);
	EQ(um_gb_step(&s), -EBUSY);
	mutex_unlock(&gb_lock);
	poisoning = true;
	EQ(um_gb_step(&s), -EOPNOTSUPP);
	poisoning = false;
	printf("flow: %s\n", bad ? "FAIL" : "ok");
}

/* large folios: a page that is mapped keeps its folio, and what can go is less than the counters say */
static void large(void)
{
#ifdef UM_FILE_ORDER_MAX
	struct um_gb_step s = { .want = 100000, .keep = NPAGES, .floor = 0, .order = 4, .ms = 100 };
	unsigned long mapped = 0, loose = 0, file = 0;

	setup();
	memset(vmstat, 0, sizeof(vmstat));
	/* every folio of 16 pages has one that is mapped */
	for (unsigned long p = 0; p < NPAGES; p++) {
		sh->page[p].head = p & ~15;
		sh->page[p].fl = F_LRU | F_MAPPED;
	}
	vmstat[NR_INACTIVE_FILE] = NPAGES;
	vmstat[NR_FILE_MAPPED] = NPAGES / 16;
	EQ(gb_cache(), NPAGES - NPAGES / 16);	/* without um_file_order= the counters, as ever */
	cache.calls = 0;
	um_file_order = 4;
	EQ(gb_cache(), 0);
	EQ(um_gb_step(&s), 0);
	EQ(cache.calls, 0);
	um_file_order = 0;
	um_file_order_rw = 4;
	EQ(gb_cache(), 0);
	/* a mixture: folios of all sizes, some in no state to go, and pages that are no cache */
	for (unsigned long p = 0; p < NPAGES; ) {
		static const int fl[] = { F_LRU, F_LRU, F_LRU, F_LRU | F_MAPPED, F_LRU | F_ANON, F_LRU | F_DIRTY, F_LRU | F_WB, F_LRU | F_UNEVICTABLE, 0 };
		int f = fl[rand() % 9], n = 1 << rand() % 6;

		for (int i = 0; i < n && p < NPAGES; i++, p++) {
			sh->page[p].head = p - i;
			sh->page[p].fl = i ? 0 : f;	/* the flags are the head's */
			loose += f == F_LRU;
			file += (f & F_LRU) && !(f & (F_ANON | F_UNEVICTABLE));
			mapped += !i && (f & F_MAPPED);
		}
	}
	vmstat[NR_INACTIVE_FILE] = file;
	vmstat[NR_FILE_MAPPED] = mapped;
	OK(gb_cache() > loose * 8 / 10 && gb_cache() < loose * 12 / 10);
	OK(file - mapped > loose * 15 / 10);
	/* never more than the counters say */
	vmstat[NR_FILE_MAPPED] = file - 100;
	EQ(gb_cache(), 100);
	printf("large: %lu pages could go, %lu found, the counters say %lu: %s\n", loose, gb_loose(), file - mapped, bad ? "FAIL" : "ok");
#endif
}
#else
static void flow(void) { }
static void large(void) { }
#endif

/* processes like borrowers allocate and free while holes are punched */
static void race(int ms)
{
	enum { PROCS = 6 };
	if (!ms)	/* a short race has too few rounds and fails by itself, which would hide what is looked for */
		return;
	pid_t p[PROCS];
	unsigned long given = 0, runs = 0;
	ktime_t end = ktime_get() + ms * 1000000ll;

	setup();
	fill(0, NPAGES, 7ull << 40);
	fflush(stdout);
	for (int i = 0; i < PROCS; i++)
		if (!(p[i] = fork())) {
			user(i, 1000 + i);
			_exit(0);
		}
	for (; ktime_get() < end; runs++) {
#ifdef HAVE_STEP
		if (runs % 3 == 2) {	/* single pages, too */
			struct um_gb_step s = { .want = NPAGES, .order = runs % 5, .ms = 20 };

			EQ(um_gb_step(&s), 0);
			given += s.given;
			continue;
		}
#endif
		OK(ask(runs % 2 ? "free=9999 keep=0" : "free=6 keep=0") > 0);
		given += gb.given;
	}
	sh->stop = 1;
	for (int i = 0; i < PROCS; i++) {
		int st;

		waitpid(p[i], &st, 0);
		EQ(st, 0);
	}
	EQ(sh->lost, 0);
	EQ(sh->dirty, 0);
	EQ(sh->held, 0);
	EQ(nr_free_pages(), NPAGES - RESERVED);	/* and all blocks merge again */
	OK(same(0, RESERVED, 7ull << 40));
	OK(given > NPAGES);
	OK(sh->rounds > 1000);
	printf("race: %lu requests, %lu MB punched, %ld blocks used by %d processes meanwhile, %ld lost\n", runs, given >> 8, sh->rounds, PROCS, sh->lost);
}

int main(int argc, char **argv)
{
	int ms = argc > 1 ? atoi(argv[1]) : 3000, failed = 0;

	for (int i = 0; i < 10; i++) {
		pid_t p;
		int st;

		fflush(stdout);
		if (!(p = fork())) {
			srand(i);
			i < 5 ? contents() : i < 6 ? limits() : i < 7 ? steps() : i < 8 ? race(ms) : i < 9 ? flow() : large();
			fflush(stdout);
			_exit(!!bad);
		}
		waitpid(p, &st, 0);
		failed += st != 0;
	}
	printf("%s: %d of 10 failed\n", failed ? "FAIL" : "ok", failed);
	return !!failed;
}
