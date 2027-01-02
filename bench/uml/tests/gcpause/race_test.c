/*
 * race_test.c - a collection as ART does it, with everybody else at work: threads that read and write the heap, stopped only
 * for the mremap() and then faulting into pages that are not copied yet, which they copy themselves (UFFD_FEATURE_SIGBUS);
 * a thread that swaps pages out, one that forks, and the collector, which copies in large pieces, upwards or downwards.
 * The code that moves, copies, maps, unmaps and hands out the pages is the kernel's (cut.py, ../tlbsync/cut.py). The host is
 * this one: real mmap(), munmap(), madvise(MADV_POPULATE_WRITE) and SIGSEGV, a memfd for the guest's memory.
 * usage: race_test <um_uffd_contig> <um_mremap_lazy, -1: changes> <threads> <ms> <seed>. Said to be right only if
 *  - each thread finds in each page of the heap, all the time, what it has written there itself, and the page's own number;
 *  - where the heap went it finds what was there when the threads were stopped, until that is given back;
 *  - each increment of a counter that all share is there at the end: a thread that wrote to a page that somebody had just
 *    swapped out, copied or given away has lost one;
 *  - what a child has from its fork never changes;
 *  - a page that is free is not written to, and in the end none is missing.
 */
#define _GNU_SOURCE
#define REAL_HOST
#define HOST_H "realhost.h"
#include <signal.h>
#include <ucontext.h>
#include <sys/mman.h>
#define NT 8
static const unsigned long tbase[NT] = { 0x40000000UL, 0x40200000UL, 0x40400000UL, 0x40600000UL, 0x90000000UL, 0x90200000UL, 0x90400000UL, 0x90600000UL };
#define NH (NT / 2)
#include "mock.h"
/* the real ones here, kernel/fault_block.c: the host fills in its page tables */
#undef um_block_sync
#undef um_populate_run
static void um_block_sync(unsigned long *from, unsigned long *to); static void um_populate_run(unsigned long addr, unsigned long end, unsigned long from, unsigned long to);
#include "body.inc"
#define H tbase[0]
#define F tbase[NH]
#define NPAGES (NH * 512L)
static void die(const char *m) { printf("FAIL: %s\n", m); fflush(stdout); _exit(1); }
static void hold_end(void) { } static void hook(unsigned long a, unsigned long s) { } static void unmapped_logged(unsigned long a, unsigned long l) { }
static struct mm_struct *const mm = &themm;
#define PG (_PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY)
#define MAXT 6
/* RCU: a table is used again only after every reader that was there has gone */
static spinlock_t *readers[MAXT + 4]; static __thread int rcu_nest; static __thread long rcu_n; static long *reads[MAXT + 4];
#define rcu_read_lock() do { if (!rcu_nest++) spin_lock(&rcul); } while (0)
#define rcu_read_unlock() do { if (!--rcu_nest) { spin_unlock(&rcul); __atomic_store_n(&rcu_n, rcu_n + 1, 5); } } while (0)
static spinlock_t alloc_l; static int nt = 1, nfreet, freet[TPAGES], nlate, late[TPAGES];
static void *talloc(void) { guard(spinlock)(&alloc_l); if (!nfreet && nt == TPAGES) die("test: no table"); void *p = tmem[nfreet ? freet[--nfreet] : nt++]; memset(p, 0, PAGE_SIZE); return p; }
static void tables_free(void)
{
	for (int i = 0; i < MAXT + 4; i++) { long n = readers[i] ? __atomic_load_n(reads[i], 5) : 0; while (readers[i] && __atomic_load_n(&readers[i]->x, 5) && __atomic_load_n(reads[i], 5) == n) sched_yield(); }
	guard(spinlock)(&alloc_l);
	while (nlate) freet[nfreet++] = late[--nlate];
}
/* ---- pages and their allocator. A free one is full of POISON; of a block only the first has a count until it is split */
#define DPAGES 24576L
#define POISON 0xdeadbeefdeadbeefUL
struct page { int ref, order; }; struct folio { struct page page; }; static struct page pages[DPAGES]; static long nused, lost;
static unsigned long (*dmem)[512]; static volatile int refuse_block;
#define page_address(p) ((void *) dmem[(p) - pages])
#define page_folio(p) ((struct folio *) (p))
#define PAGEF(f) ((struct page *) (f))
#define page_pa(p) (DATA + ((p) - pages) * PAGE_SIZE)
#define pte_page_(v) (&pages[((pte_val(v) & PAGE_MASK) - DATA) >> PAGE_SHIFT])
#define GFP_HIGHUSER_MOVABLE 3
#define GFP_KERNEL 0
#define __GFP_RECLAIM 1
#define __GFP_NOWARN 0
static struct page *alloc_pages(int gfp, int order)
{
	/* a single page is from where the single ones are, the lowest 40 MiB */
	long n = 1L << order, R = order ? DPAGES / n : 10240, i, k, at = rnd(R);

	if (order && gfp & __GFP_RECLAIM) die("it waits for a block");
	if (order && refuse_block && !rnd(refuse_block)) return NULL;
	guard(spinlock)(&alloc_l);
	for (i = 0; i < DPAGES / n; i++) {
		struct page *p = &pages[(i / R * R + (at + i) % R) % (DPAGES / n) * n];

		for (k = 0; k < n && !p[k].order; k++) ;
		if (k < n) continue;
		for (k = 0; k < n; k++) { unsigned long *w = page_address(p + k); for (int j = 0; j < 512; j++) if (w[j] != POISON) die("somebody wrote to a page that is free"); p[k].order = order + 1; }
		p->ref = 1;
		nused += n;
		return p;
	}
	return order ? NULL : (die("test: no page"), NULL);
}
static void split_page(struct page *p, int order) { if (p->ref != 1 || p->order != order + 1) die("split of what is no block"); for (long k = 0; k < 1L << order; k++) { p[k].ref = 1; p[k].order = 1; } }
static void __free_page(struct page *p)
{
	int r = __sync_sub_and_fetch(&p->ref, 1);

	if (r < 0 || (!r && p->order != 1)) die("given back twice, or a block that is whole");
	if (r) return;
	for (int i = 0; i < 512; i++) dmem[p - pages][i] = POISON;
	guard(spinlock)(&alloc_l);
	p->order = 0; nused--;
}
#define folio_put(f) __free_page(PAGEF(f))
static struct folio *vma_alloc_folio(int gfp, int order, struct vm_area_struct *v, unsigned long a) { return page_folio(alloc_pages(0, 0)); }
static int mem_cgroup_charge(struct folio *f, struct mm_struct *m, int gfp) { return rnd(700) ? 0 : -ENOMEM; }
/* ---- mm/mremap.c */
#define pte_pfn(p) (pte_val(p) >> PAGE_SHIFT)
#include "moveshim.inc"
/* ---- kernel/fault_block.c and mm/userfaultfd.c */
#define PMD_SHIFT 21
#define MAX_PAGE_ORDER 10
#define NR_PAGE_ORDERS 11
#define min_t(t, a, b) min((t) (a), (t) (b))
#define ilog2(n) (63 - __builtin_clzl(n))
struct um_uffd_stats { atomic_long_t pages, blocks, large, singles, unused; };
static int um_uffd_contig; static volatile int low_; static long npop, npopfail;
static bool um_free_is_low(void) { return low_; }
static void os_populate(unsigned long a, unsigned long l) { npop++; if (madvise((void *) a, l, 23 /* MADV_POPULATE_WRITE */)) npopfail++; }
#define um_gc_pause_end() do { } while (0)
#include "uffd.inc"
#include "popsync.inc"
typedef unsigned int uffd_flags_t; struct vm_uffd_ops { struct folio *(*alloc_folio)(struct vm_area_struct *, unsigned long); int (*filemap_add)(struct folio *, struct vm_area_struct *, unsigned long); void (*filemap_remove)(struct folio *, struct vm_area_struct *); };
struct userfaultfd_ctx { struct mm_struct *mm; };
enum { MFILL_ATOMIC_COPY, MFILL_ATOMIC_ZEROPAGE, MFILL_ATOMIC_WP = 4 };
#define uffd_flags_mode_is(f, m) ((f) == (m))
#define __user
#define VM_SHARED 8
#define pmd_bad(p) 0
#define pmdp_get_lockless(p) READ_ONCE(*(p))
#define mm_alloc_pmd(m, a) alloc_new_pmd(m, a)
#define __pte_alloc(m, p) pte_alloc(m, p)
#define folio_mapping(f) 0
#define pte_mkuffd_wp(p) (p)
#undef mk_pte
#define mk_pte(pg, prot) __pte(page_pa(pg) | _PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED)
#define vm_page_prot vm_flags
#undef pte_mkwrite
#define pte_mkwrite(p, v) __pte(pte_val(p) | _PAGE_RW)
#define mfill_file_over_size(v, a) 0
#define pte_is_uffd_marker(p) 0
#define folio_add_file_rmap_pte(...) do { } while (0)
#define folio_add_new_anon_rmap(...) do { } while (0)
#define folio_add_lru_vma(...) do { } while (0)
#define inc_mm_counter(...) do { } while (0)
#define folio_unlock(f) do { } while (0)
#define update_mmu_cache(...) do { } while (0)
#define kmap_local_folio(f, n) page_address(PAGEF(f))
#define kunmap_local(k) ((void) (k))
#define clear_user_highpage(p, a) memset(page_address(p), 0, PAGE_SIZE)
#define flush_dcache_folio(f) do { } while (0)
#define __folio_mark_uptodate(f) do { } while (0)
#define VM_WARN_ONCE(x, ...) WARN_ON_ONCE(x)
#define fatal_signal_pending(t) 0
#define RMAP_EXCLUSIVE 0
#define IS_ERR(p) 0
static __thread int nofault;
#define pagefault_disable() (nofault++)
#define pagefault_enable() (nofault--)
static int do_fault(unsigned long a, int w);
/* under the page table lock: uaccess.c takes a reference instead, ../mremap has it as it is */
static int copy_from_user(void *k, const void *u, unsigned long n)
{
	for (;;) {
		pmd_t *pm = alloc_new_pmd(mm, (unsigned long) u); pte_t *p;

		spin_lock(&mm->page_table_lock);
		p = pmd_present(*pm) ? pte_offset_kernel(pm, (unsigned long) u) : NULL;
		if (p && pte_present(*p)) { memcpy(k, page_address(pte_page_(*p)), n); spin_unlock(&mm->page_table_lock); return 0; }
		spin_unlock(&mm->page_table_lock);
		if (nofault) return n;
		do_fault((unsigned long) u, 0);
	}
}
#include "mfill.inc"
static int mfill_get_vma(struct mfill_state *s) { mmap_read_lock(mm); s->vma = vma_lookup(mm, s->dst_start); s->pmd = NULL; return 0; }
static void mfill_put_vma(struct mfill_state *s) { if (s->vma) mmap_read_unlock(mm); s->vma = NULL; }
static int mfill_copy_folio_retry(struct mfill_state *s, struct folio *f)
{
	mfill_put_vma(s);
	if (copy_from_user(page_address(PAGEF(f)), (void *) s->src_addr, PAGE_SIZE)) return -EFAULT;
	mfill_get_vma(s);
	return mfill_establish_pmd(s);
}
#define ADDR(i) ((i) < NPAGES ? H + (i) * PAGE_SIZE : F + ((i) - NPAGES) * PAGE_SIZE)
/* ---- the guest's faults. SIGBUS: the heap is registered with userfaultfd, and there is nothing yet */
#define NSWAP 8192
static unsigned long *swap[NSWAP]; static int swfree[NSWAP], nswfree; static long nin, nout, ncow, nbus, nforks;
static volatile int armed; enum { DONE, SIGBUS_ };
static int do_fault(unsigned long a, int w)
{
	struct page *fresh = alloc_pages(0, 0), *put = NULL; spinlock_t *l; pte_t *p, v; pmd_t *pm; int r = DONE;

	a &= PAGE_MASK;
	memset(page_address(fresh), 0, PAGE_SIZE);
	mmap_read_lock(mm);
	pm = alloc_new_pmd(mm, a);
	do pte_alloc(mm, pm); while (!(p = pte_offset_map_lock(mm, pm, a, &l)));
	v = *p;
	if (pte_none(v)) {
		if (armed && a < F) r = SIGBUS_;
		else { set_pte_at(mm, a, p, __pte(page_pa(fresh) | PG)); fresh = NULL; }
	} else if (!pte_present(v)) {
		unsigned long n = __swp_offset(__pte_to_swp_entry(v));

		if (n >= NSWAP || !swap[n]) die("a swap entry that is none");
		memcpy(page_address(fresh), swap[n], PAGE_SIZE); free(swap[n]); swap[n] = NULL; swfree[nswfree++] = n; nin++;
		set_pte_at(mm, a, p, __pte(page_pa(fresh) | PG)); fresh = NULL;
	} else if (w && !pte_write(v)) {
		struct page *old = pte_page_(v);

		/* ptep_clear_flush(), then the new one: do_wp_page() */
		if (__atomic_load_n(&old->ref, 5) > 1) {
			memcpy(page_address(fresh), page_address(old), PAGE_SIZE); ncow++;
			ptep_get_and_clear(mm, a, p); um_cohost_flush_range(mm, a, a + PAGE_SIZE);
			set_pte_at(mm, a, p, __pte(page_pa(fresh) | PG)); fresh = NULL; put = old;
		} else set_pte_at(mm, a, p, __pte(pte_val(v) | PG));
	}
	pte_unmap_unlock(p, l);
	mmap_read_unlock(mm);
	if (fresh) __free_page(fresh);
	if (put) __free_page(put);
	return r;
}
static long copy(long i, long n) { struct userfaultfd_ctx ctx = { mm }; return mfill_atomic(&ctx, H + i * PAGE_SIZE, F + i * PAGE_SIZE, n * PAGE_SIZE, 0); }
static __thread struct { unsigned long a; int n; } again;
static void segv(int s, siginfo_t *si, void *uc)
{
	unsigned long a = (unsigned long) si->si_addr; int e = errno, w = !!(((ucontext_t *) uc)->uc_mcontext.gregs[REG_ERR] & 2); long r;

	if (a - H >= NPAGES * PAGE_SIZE && a - F >= NPAGES * PAGE_SIZE) { signal(SIGSEGV, SIG_DFL); return; }
	if (again.a != a) { again.a = a; again.n = 0; }
	if (again.n++ > 20000) die("a fault that never ends");
	if (!um_cohost_map_fault(mm, a & PAGE_MASK, w)) {
		if (do_fault(a, w) == SIGBUS_) {
			r = copy((a - H) >> PAGE_SHIFT, 1); __sync_fetch_and_add(&nbus, 1);
			if (r != PAGE_SIZE && r != -EEXIST && r != -ENOMEM) die("UFFDIO_COPY of one page");
		} else if (!um_cohost_map_fault(mm, a & PAGE_MASK, w)) cohost_resync_page(mm, a);
		if (um_tlb_sync_back(mm)) die("a sync failed");
	}
	cohost_sync_user(mm);
	errno = e;
}
/* ---- a page: [0] its number, [1] counted by all, [8 + t] thread t's own */
#define MAGIC 0x5a5a000000000000UL
static unsigned long mine[MAXT + 1][NPAGES], then[MAXT + 1][NPAGES]; static long total;
static pthread_rwlock_t world; static volatile int from_ok, stop;
static void begin(int t, long seed) { rngs = 88172645463325252UL * (2 * seed + 1) ^ 7919UL * (t + 1); me_.mm = mm; reads[t] = &rcu_n; readers[t] = &rcul; }
static void *mutator(void *x)
{
	long t = (long) x; begin(t, rngs + t * 31);
	while (!stop) {
		pthread_rwlock_rdlock(&world);
		for (int k = 1 + rnd(30); k--;) {
			long i = rnd(3) ? rnd(NPAGES) : rnd(8) * 251 % NPAGES; volatile unsigned long *p = (void *) (H + i * PAGE_SIZE); unsigned long v = p[8 + t];

			if (v != mine[t][i]) { printf("(page %ld: %lx, and %lx was written) ", i, v, mine[t][i]); die("a thread's own words in the heap"); }
			if (rnd(3)) {
				v = __sync_val_compare_and_swap(&p[0], 0, MAGIC | i);
				if (v && v != (MAGIC | i)) die("the heap has another page");
				p[8 + t] = ++mine[t][i];
				__sync_fetch_and_add(&p[1], 1); __sync_fetch_and_add(&total, 1);
			}
			if (from_ok && !rnd(3)) { i = rnd(NPAGES); p = (void *) (F + i * PAGE_SIZE); if (p[8 + t] != then[t][i]) die("where the heap went, it is not what it was"); }
			if (!rnd(8)) cohost_sync_user(mm);
		}
		pthread_rwlock_unlock(&world);
		if (!rnd(40)) usleep(rnd(300));
	}
	return NULL;
}
/*
 * reclaim: a page that nobody else has goes to swap, all under the page table lock, the flush too. flush false: another
 * process does it while no CPU runs this one's guest code (cohost_shoot_skip): only the mark and the range say so
 */
static void swap_out(unsigned long a, bool flush)
{
	pmd_t *pm = alloc_new_pmd(mm, a); pte_t *p; struct page *pg = NULL;

	guard(rcu)();
	spin_lock(&mm->page_table_lock);
	p = pmd_present(*pm) ? pte_offset_kernel(pm, a) : NULL;
	if (p && pte_present(*p) && __atomic_load_n(&pte_page_(*p)->ref, 5) == 1 && nswfree) {
		int n = swfree[--nswfree];

		pg = pte_page_(*p); ptep_get_and_clear(mm, a, p); if (flush) um_cohost_flush_range(mm, a, a + PAGE_SIZE);
		swap[n] = memcpy(malloc(PAGE_SIZE), page_address(pg), PAGE_SIZE); nout++;
		set_pte_at(mm, a, p, __swp_entry_to_pte(__swp_entry(1, n)));
	}
	spin_unlock(&mm->page_table_lock);
	if (pg) __free_page(pg);
}
static void *reclaim(void *x)
{
	begin(MAXT + 1, rngs + 777);
	while (!stop) {
		for (int k = rnd(60); k--;) swap_out(ADDR(rnd(2 * NPAGES)), true);
		refuse_block = rnd(4); low_ = !rnd(4); usleep(rnd(1500));
	}
	return NULL;
}
static void *forker(void *x)
{
	static struct page *pg[2 * NPAGES]; static unsigned char (*was)[PAGE_SIZE]; was = malloc(2 * NPAGES * PAGE_SIZE); begin(MAXT + 2, rngs + 999);
	while (!stop) {
		mmap_write_lock(mm);
		spin_lock(&mm->page_table_lock);
		for (long i = 0; i < 2 * NPAGES; i++) {
			pmd_t *pm = alloc_new_pmd(mm, ADDR(i)); pte_t *p = pmd_present(*pm) ? pte_offset_kernel(pm, ADDR(i)) : NULL;

			if (!p || !pte_present(*p) || rnd(3)) continue;
			pg[i] = pte_page_(*p); __sync_fetch_and_add(&pg[i]->ref, 1);
			if (pte_write(*p)) set_pte_at(mm, ADDR(i), p, __pte(pte_val(*p) & ~(unsigned long) _PAGE_RW));
		}
		spin_unlock(&mm->page_table_lock);
		um_cohost_flush_range(mm, H, H + NPAGES * PAGE_SIZE); um_cohost_flush_range(mm, F, F + NPAGES * PAGE_SIZE);
		for (long i = 0; i < 2 * NPAGES; i++) if (pg[i]) memcpy(was[i], page_address(pg[i]), PAGE_SIZE);
		mmap_write_unlock(mm);
		cohost_sync_user(mm); nforks++;
		usleep(rnd(15000));
		for (long i = 0; i < 2 * NPAGES; i++) if (pg[i]) { if (memcmp(was[i], page_address(pg[i]), PAGE_SIZE)) die("a child's page has changed"); __free_page(pg[i]); pg[i] = NULL; }
		usleep(rnd(15000));
	}
	return NULL;
}
/* MADV_DONTNEED, or the munmap() at the start of an mremap() to there: then the tables, too */
static void zap(unsigned long a, unsigned long e, bool tables)
{
	static struct page *gone[NPAGES]; long n = 0; struct mmu_gather tlb = { mm, a, e };

	atomic_inc(&mm->tlb_flush_pending);
	for (unsigned long at = a; at < e; at += PAGE_SIZE) {
		pmd_t *pm = alloc_new_pmd(mm, at); pte_t *p, v;

		if (!pmd_present(*pm)) { at = (at & PMD_MASK) + PMD_SIZE - PAGE_SIZE; continue; }
		spin_lock(&mm->page_table_lock);
		p = pte_offset_kernel(pm, at); v = pte_none(*p) ? __pte(0) : ptep_get_and_clear(mm, at, p);
		if (pte_present(v)) gone[n++] = pte_page_(v);
		else if (!pte_none(v)) { int o = __swp_offset(__pte_to_swp_entry(v)); free(swap[o]); swap[o] = NULL; swfree[nswfree++] = o; }
		spin_unlock(&mm->page_table_lock);
	}
	for (unsigned long at = a; tables && at < e; at += PMD_SIZE) {
		pmd_t *pm = alloc_new_pmd(mm, at);

		if (!pmd_present(*pm)) continue;
		spin_lock(&mm->page_table_lock); late[nlate++] = pmd_val(*pm) >> PAGE_SHIFT; pmd_clear(pm); spin_unlock(&mm->page_table_lock);
	}
	tlb_flush(&tlb);
	__sync_fetch_and_sub(&mm->tlb_flush_pending.c, 1);
	while (n) __free_page(gone[--n]);
}
static long nwhole_;
static void collect(int mode, int contig)
{
	struct vm_area_struct v = { mm, H, H + NPAGES * PAGE_SIZE, VM_READ | VM_WRITE }; long i, n, r; bool down = !rnd(3);

	tables_free();
	pthread_rwlock_wrlock(&world);			/* SuspendAll() */
	if (rnd(2)) for (i = rnd(NPAGES), n = rnd(300); n--; i = (i + 1) % NPAGES) swap_out(H + i * PAGE_SIZE, false);
	um_mremap_lazy = mode < 0 ? rnd(2) : mode; um_uffd_contig = contig < 0 ? rnd(2) : contig;
	mmap_write_lock(mm);
	zap(F, F + NPAGES * PAGE_SIZE, true);
	{ PAGETABLE_MOVE(pmc, &v, &v, H, F, NPAGES * PAGE_SIZE); if (move_page_tables(&pmc) != NPAGES * PAGE_SIZE) die("not all was moved"); }
	armed = 1;
	mmap_write_unlock(mm);
	cohost_sync_user(mm);
	memcpy(then, mine, sizeof(mine)); from_ok = 1;
	pthread_rwlock_unlock(&world);			/* ResumeAll() */
	for (i = 0; i < NPAGES; ) {
		n = down ? 1 : min(NPAGES - i, rnd(4) ? 1 + rnd(NPAGES) : 1 + rnd(20));
		r = copy(down ? NPAGES - 1 - i : i, n);
		if (rnd(3)) cohost_sync_user(mm);
		if (r > n * (long) PAGE_SIZE || (r < 0 && r != -EEXIST && r != -ENOMEM)) die("what a call has copied");
		if (r == -ENOMEM) continue;
		i += r > 0 ? r >> PAGE_SHIFT : 1;		/* -EEXIST: a thread was here */
		if (!rnd(200)) usleep(rnd(200));
	}
	cohost_sync_user(mm);
	um_uffd_release(&current->thread.flt);		/* unregister */
	pthread_rwlock_wrlock(&world); armed = 0; from_ok = 0; pthread_rwlock_unlock(&world);
	if (rnd(2)) { mmap_read_lock(mm); zap(F, F + NPAGES * PAGE_SIZE, false); mmap_read_unlock(mm); cohost_sync_user(mm); }
	nwhole_++;
}
static double ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
int main(int c, char **v)
{
	struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO | SA_NODEFER }; pthread_t th[MAXT + 2]; pthread_rwlockattr_t at;
	int contig = atoi(v[1]), mode = atoi(v[2]), nth = atoi(v[3]); long i, sum = 0; double end;

	pthread_rwlockattr_init(&at); pthread_rwlockattr_setkind_np(&at, PTHREAD_RWLOCK_PREFER_WRITER_NONRECURSIVE_NP); pthread_rwlock_init(&world, &at);
	memfd_ = memfd_create("phys", 0);
	if (memfd_ < 0 || ftruncate(memfd_, DPAGES * PAGE_SIZE)) die("test: memfd");
	dmem = mmap(0, DPAGES * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memfd_, 0);
	for (i = 0; i < DPAGES; i++) for (int k = 0; k < 512; k++) dmem[i][k] = POISON;
	for (i = 1; i < NSWAP; i++) swfree[nswfree++] = i;
	tmem = aligned_alloc(PAGE_SIZE, TPAGES * PAGE_SIZE); memset(tmem, 0, TPAGES * PAGE_SIZE);
	for (i = 0; i < NT; i++) { vmas[i] = (struct vm_area_struct) { mm, tbase[i], tbase[i] + PMD_SIZE, VM_READ | VM_WRITE }; vma_on[i] = 1; }
	mm->pgd = talloc(); init_mm.pgd = talloc();
	pthread_mutex_init(&mm->mx, 0); pthread_cond_init(&mm->cv, 0);
	mm->mm_users.c = 2 + nth; mm->context.cohost = 1; mm->context.sync_fine = cohost_sync = 1; cohost_lazy = 1; cohost_around = 16; um_tlb_batch = 1;
	begin(0, atol(v[5])); um_lock_nap_us = 100 * (atol(v[5]) % 2);
	if (um_tlb_sync(mm)) die("test: setup");
	for (i = 0; i < NT; i++) alloc_new_pmd(mm, tbase[i]);
	mm->context.cohost_home = os_cohost_host_pid();
	sigaction(SIGSEGV, &sa, 0);
	for (i = 1; i <= nth; i++) pthread_create(&th[i - 1], 0, mutator, (void *) i);
	pthread_create(&th[nth], 0, reclaim, 0); pthread_create(&th[nth + 1], 0, forker, 0);
	for (end = ms() + atoi(v[4]); ms() < end;) { collect(mode, contig); usleep(rnd(3000)); }
	stop = 1;
	for (i = 0; i < nth + 2; i++) pthread_join(th[i], 0);
	for (i = 0; i < NPAGES; i++) { unsigned long *p = (void *) (H + i * PAGE_SIZE); sum += p[1]; for (int t = 1; t <= nth; t++) if (p[8 + t] != mine[t][i]) die("in the end a thread's words are not there"); }
	if (sum != total) { printf("(%ld made, %ld found) ", total, sum); die("increments are lost"); }
	zap(H, H + NPAGES * PAGE_SIZE, false); zap(F, F + NPAGES * PAGE_SIZE, false); cohost_sync_user(mm);
	if (nused || nswfree != NSWAP - 1) { printf("(%ld pages, %d swap slots) ", nused, NSWAP - 1 - nswfree); die("pages are left"); }
	printf("ok: contig %d lazy %d threads %d: %ld collections, %ld increments, %ld pages copied by who touched them, %ld out %ld in, %ld forks, %ld copies on write; %ld pages from %ld blocks, %ld without; filled in %ld times (%ld not)\n",
	       contig, mode, nth, nwhole_, total, nbus, nout, nin, nforks, ncow, um_uffd_stats.pages.c, um_uffd_stats.blocks.c, um_uffd_stats.singles.c, npop, npopfail);
	return 0;
}
