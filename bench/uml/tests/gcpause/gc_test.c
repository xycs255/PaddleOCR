/*
 * gc_test.c - what an app's collector does to its memory, in any order, with one thread: mremap() of the heap and of parts of
 * it (um_mremap_lazy), UFFDIO_COPY back into it (um_uffd_contig), and in between writes, fork, copy on write, pages swapped out
 * and in, MADV_DONTNEED. The code that moves, copies, maps and hands out the pages is the kernel's (cut.py, ../tlbsync/cut.py),
 * the host is this one: real mmap(), munmap(), SIGSEGV, a memfd for the guest's memory; an allocator with blocks is here.
 * usage: gc_test <um_uffd_contig> <um_mremap_lazy> <seed> <steps> [<one in so many blocks is refused>]: prints a sum of all that
 * the guest has seen; it has to be the same for the same seed whatever the switches are. Said to be right only if
 *  - after each step what the guest reads, at its own addresses and as the kernel would, is byte for byte what it should be;
 *    the same for what a fork's child still has, when it goes
 *  - each page is somebody's: none is lost, none handed out or given back twice, none written to while it is free
 *  - a call says it has copied what it has, and nothing more
 *  - it takes no block while memory is short before it has asked for a page the ordinary way, which wakes kswapd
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
#include "body.inc"
#define H tbase[0]
#define F tbase[NH]
#define NPAGES (NH * 512L)
static void die(const char *m) { printf("FAIL: %s\n", m); fflush(stdout); _exit(1); }
static void hold_end(void) { } static void hook(unsigned long a, unsigned long s) { } static void unmapped_logged(unsigned long a, unsigned long l) { }
static struct mm_struct *const mm = &themm;
#define PG (_PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY)
/* this test's own choices: nothing that differs with the switches may draw from it */
static unsigned long orng; static unsigned long ornd(unsigned long n) { orng ^= orng << 13; orng ^= orng >> 7; orng ^= orng << 17; return (orng >> 11) % n; }
/* ---- page tables */
static spinlock_t alloc_l; static int nt = 1, nfreet, freet[TPAGES], nlate, late[TPAGES];
static void *talloc(void) { if (!nfreet && nt == TPAGES) die("test: no table"); void *p = tmem[nfreet ? freet[--nfreet] : nt++]; memset(p, 0, PAGE_SIZE); return p; }
#define rcu_read_lock() do { } while (0)
#define rcu_read_unlock() do { } while (0)
/* ---- the pages and their allocator. A free one is full of POISON; of a block only the first has a count until it is split */
#define DPAGES 32768L
#define POISON 0xdeadbeefdeadbeefUL
struct page { int ref, order, charged; }; struct folio { struct page page; }; static struct page pages[DPAGES]; static long nused, ncharged;
static unsigned long (*dmem)[512]; static int refuse_block, low_, woken;	/* low_: memory is short, and the call is not for a single page */
static bool um_free_is_low(void) { return low_; }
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
	/* a single page is from where the single ones are, the lowest 16 MiB that have one; anywhere in it */
	long n = 1L << order, R = order ? DPAGES / n : 4096, i, k, at = rnd(R);

	if (order && gfp & __GFP_RECLAIM) die("it waits for a block");
	if (!order) woken = 1; else if (low_ && !woken) die("short of memory, a block, and nobody has woken kswapd");
	if (order && refuse_block && !rnd(refuse_block)) return NULL;
	for (i = 0; i < DPAGES / n; i++) {
		struct page *p = &pages[(i / R * R + (at + i) % R) * n];

		for (k = 0; k < n && !p[k].ref && !p[k].order; k++) ;
		if (k < n) continue;
		for (k = 0; k < n; k++) { unsigned long *w = page_address(p + k); for (int j = 0; j < 512; j++) if (w[j] != POISON) die("somebody wrote to a page that is free"); p[k].order = order + 1; p[k].charged = 0; }
		p->ref = 1;
		nused += n;
		return p;
	}
	return order ? NULL : (die("test: no page"), NULL);
}
static void split_page(struct page *p, int order) { if (p->ref != 1 || p->order != order + 1) die("split of what is no block"); for (long k = 0; k < 1L << order; k++) { p[k].ref = 1; p[k].order = 1; } }
static void __free_page(struct page *p)
{
	if (p->order != 1) die("a page of a block that is whole, or a free one, is given back");
	if (p->ref < 1) die("given back twice");
	if (--p->ref) return;
	ncharged -= p->charged; p->order = 0; nused--;
	for (int i = 0; i < 512; i++) dmem[p - pages][i] = POISON;
}
#define folio_put(f) __free_page(PAGEF(f))
static struct folio *vma_alloc_folio(int gfp, int order, struct vm_area_struct *v, unsigned long a) { return page_folio(alloc_pages(0, 0)); }
/* what goes wrong in a call, and with which page of it */
enum { OK, CHARGE, COPY_ONCE, COPY_EFAULT, COPY_CHANGED }; static int bad_how; static unsigned long bad_at;
static int mem_cgroup_charge(struct folio *f, struct mm_struct *m, int gfp) { if (PAGEF(f)->charged || PAGEF(f)->order != 1) die("charged twice, or not a page"); if (bad_how == CHARGE && !bad_at--) return -ENOMEM; PAGEF(f)->charged = 1; ncharged++; return 0; }
/* ---- kernel/skas/uaccess.c and mm/mremap.c */
#define pte_pfn(p) (pte_val(p) >> PAGE_SHIFT)
#include "moveshim.inc"
/* ---- kernel/fault_block.c and mm/userfaultfd.c */
#define PMD_SHIFT 21
#define MAX_PAGE_ORDER 10
#define NR_PAGE_ORDERS 11
#define min_t(t, a, b) min((t) (a), (t) (b))
#define ilog2(n) (63 - __builtin_clzl(n))
struct um_uffd_stats { atomic_long_t pages, blocks, large, singles, unused; };
static int um_uffd_contig; static long npop; static void os_populate(unsigned long a, unsigned long l) { npop++; if (a & ~PAGE_MASK || a < (unsigned long) dmem || a + l > (unsigned long) (dmem + DPAGES)) die("populate"); }
#define um_gc_pause_end() do { } while (0)
#include "uffd.inc"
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
static int nofault;
#define pagefault_disable() (nofault++)
#define pagefault_enable() (nofault--)
static void do_fault(unsigned long a, int w);
static int copy_from_user(void *k, const void *u, unsigned long n)
{
	pte_t *p = virt_to_pte(mm, (unsigned long) u);

	if (nofault && bad_how >= COPY_ONCE && !bad_at--) return n;	/* and once more, without the lock: mfill_copy_folio_retry() */
	if (!p || !pte_present(*p)) { if (nofault) return n; do_fault((unsigned long) u, 0); p = virt_to_pte(mm, (unsigned long) u); }
	memcpy(k, page_address(pte_page_(*p)), n);
	return 0;
}
#include "mfill.inc"
static int mfill_get_vma(struct mfill_state *s) { mmap_read_lock(mm); s->vma = vma_lookup(mm, s->dst_start); s->pmd = NULL; return 0; }
static void mfill_put_vma(struct mfill_state *s) { if (s->vma) mmap_read_unlock(mm); s->vma = NULL; }
static int mfill_copy_folio_retry(struct mfill_state *s, struct folio *f)
{
	bool mine = bad_at == -1UL; int how = mine ? bad_how : OK;

	mfill_put_vma(s);
	if (mine) bad_how = OK;
	if (how == COPY_EFAULT) return -EFAULT;
	if (copy_from_user(page_address(PAGEF(f)), (void *) s->src_addr, PAGE_SIZE)) return -EFAULT;
	mfill_get_vma(s);
	return how == COPY_CHANGED ? -EAGAIN : mfill_establish_pmd(s);
}
/* ---- what should be in each page: of the heap, and of where it goes */
struct want { bool has; unsigned char *b; }; static struct want want[2 * NPAGES];
#define ADDR(i) ((i) < NPAGES ? H + (i) * PAGE_SIZE : F + ((i) - NPAGES) * PAGE_SIZE)
/* ---- swap: the page's bytes, by number */
#define NSWAP 65536
static unsigned long *swap[NSWAP]; static long nswap, nswapped;
static pte_t *pte_at(unsigned long a) { return virt_to_pte(mm, a); }
static void do_fault(unsigned long a, int w)
{
	pmd_t *pm = alloc_new_pmd(mm, a); pte_t *p, v; struct page *pg, *old;

	pte_alloc(mm, pm);
	p = pte_offset_kernel(pm, a); v = *p; a &= PAGE_MASK;
	if (pte_none(v)) {
		pg = alloc_pages(0, 0); memset(page_address(pg), 0, PAGE_SIZE);
		set_pte_at(mm, a, p, __pte(page_pa(pg) | PG));
	} else if (!pte_present(v)) {
		unsigned long n = __swp_offset(__pte_to_swp_entry(v));

		if (n >= nswap || !swap[n]) die("a swap entry that is none");
		pg = alloc_pages(0, 0); memcpy(page_address(pg), swap[n], PAGE_SIZE); free(swap[n]); swap[n] = NULL; nswapped--;
		set_pte_at(mm, a, p, __pte(page_pa(pg) | PG));
	} else if (w && !pte_write(v)) {
		old = pte_page_(v); pg = old;
		if (old->ref > 1) { pg = alloc_pages(0, 0); memcpy(page_address(pg), page_address(old), PAGE_SIZE); }
		ptep_get_and_clear(mm, a, p); um_cohost_flush_range(mm, a, a + PAGE_SIZE);
		set_pte_at(mm, a, p, __pte(page_pa(pg) | PG));
		if (pg != old) __free_page(old);
	}
}
static unsigned long again_a; static int again_n;
static void segv(int s, siginfo_t *si, void *uc)
{
	unsigned long a = (unsigned long) si->si_addr; int w = !!(((ucontext_t *) uc)->uc_mcontext.gregs[REG_ERR] & 2);

	if (a - H >= NPAGES * PAGE_SIZE && a - F >= NPAGES * PAGE_SIZE) { signal(SIGSEGV, SIG_DFL); return; }
	if (again_a != a) { again_a = a; again_n = 0; }
	if (again_n++ > 2000) die("a fault that never ends");
	if (!um_cohost_map_fault(mm, a & PAGE_MASK, w)) { do_fault(a, w); if (!um_cohost_map_fault(mm, a & PAGE_MASK, w)) cohost_resync_page(mm, a); }
	cohost_sync_user(mm);
}
/* ---- a child has the pages of its fork until it goes */
struct kid { bool on; struct page *pg[2 * NPAGES]; unsigned char *b[2 * NPAGES]; }; static struct kid kids[2];
static unsigned long sum = 14695981039346656037UL; static void add(const void *d, long n) { const unsigned long *w = d; for (n /= 8; n--;) sum = (sum ^ *w++) * 1099511628211UL; }
static void addn(long v) { add(&v, 8); }
static void kid_go(struct kid *k)
{
	for (long i = 0; i < 2 * NPAGES; i++) {
		if (!k->b[i]) continue;
		if (k->pg[i]) { if (memcmp(page_address(k->pg[i]), k->b[i], PAGE_SIZE)) die("a child's page has changed"); __free_page(k->pg[i]); }
		free(k->b[i]); k->b[i] = NULL; k->pg[i] = NULL;
	}
	k->on = false;
}
static void fork_(struct kid *k)
{
	spin_lock(&mm->page_table_lock);
	for (long i = 0; i < 2 * NPAGES; i++) {
		pte_t *p = pte_at(ADDR(i));

		if (!want[i].has) continue;
		k->b[i] = memcpy(malloc(PAGE_SIZE), want[i].b, PAGE_SIZE);
		if (!pte_present(*p)) continue;
		k->pg[i] = pte_page_(*p); k->pg[i]->ref++;
		if (pte_write(*p)) set_pte_at(mm, ADDR(i), p, __pte(pte_val(*p) & ~(unsigned long) _PAGE_RW));
	}
	um_cohost_flush_range(mm, H, H + NPAGES * PAGE_SIZE); um_cohost_flush_range(mm, F, F + NPAGES * PAGE_SIZE);
	spin_unlock(&mm->page_table_lock);
	k->on = true;
}
static void forget(long i) { if (want[i].has) { free(want[i].b); want[i].b = NULL; want[i].has = false; } }
static void have(long i) { if (!want[i].has) { want[i].b = calloc(1, PAGE_SIZE); want[i].has = true; } }
static void check(long i)
{
	unsigned long a = ADDR(i); pte_t *p = pte_at(a);

	if (!want[i].has) { if (p && !pte_none(*p)) die("a page that should not be there"); return; }
	if (!p || pte_none(*p)) die("a page is gone");
	if (pte_present(*p) && memcmp(page_address(pte_page_(*p)), want[i].b, PAGE_SIZE)) die("the kernel sees another page");
	if (memcmp((void *) a, want[i].b, PAGE_SIZE)) die("the guest sees another page");
	p = pte_at(a);
	if (memcmp(page_address(pte_page_(*p)), want[i].b, PAGE_SIZE)) die("the kernel sees another page than the guest");
}
/* the pages that are used are those with a PTE, those of the children, and what waits for the next call */
static void count(void)
{
	static char seen[DPAGES]; long n = current->thread.flt.uf_nr, sw = 0;

	if (n > 15) die("too much waits for the next call");
	memset(seen, 0, sizeof(seen));
	for (long i = 0; i < 2 * NPAGES; i++) {
		pte_t *p = pte_at(ADDR(i)); struct page *pg;

		if (p && !pte_none(*p) && !pte_present(*p)) sw++;
		if (!p || !pte_present(*p)) continue;
		pg = pte_page_(*p);
		if (pg->ref < 1 || pg->order != 1) die("a page with a PTE is free");
		if (!seen[pg - pages]++) n++; else die("a page is in two places");
	}
	for (int k = 0; k < 2; k++) for (long i = 0; i < 2 * NPAGES; i++) if (kids[k].pg[i] && !seen[kids[k].pg[i] - pages]++) n++;
	if (n != nused) { printf("(%ld used, %ld known) ", nused, n); die("pages are lost"); }
	if (sw != nswapped) die("swap entries are lost");
}
/* munmap(), MADV_DONTNEED: pages [i, e) of want[] */
static void zap(long i, long e)
{
	static struct page *gone[2 * NPAGES]; long n = 0, s = i;

	if (i >= e) return;
	spin_lock(&mm->page_table_lock);
	for (; i < e; i++) {
		pte_t *p = pte_at(ADDR(i)), v;

		forget(i);
		if (!p || pte_none(*p)) continue;
		v = ptep_get_and_clear(mm, ADDR(i), p);
		if (pte_present(v)) gone[n++] = pte_page_(v);
		else { unsigned long o = __swp_offset(__pte_to_swp_entry(v)); free(swap[o]); swap[o] = NULL; nswapped--; }
	}
	spin_unlock(&mm->page_table_lock);
	um_cohost_flush_range(mm, ADDR(s), ADDR(e - 1) + PAGE_SIZE);
	while (n) __free_page(gone[--n]);
}
/* free_pgtables(): mremap() may want to put its own there */
static void tables_go(unsigned long a, unsigned long e)
{
	for (a = PAGE_ALIGN(a) + (PMD_SIZE - 1) & PMD_MASK; a + PMD_SIZE <= e; a += PMD_SIZE) {
		pmd_t *pm = alloc_new_pmd(mm, a);

		if (!pmd_present(*pm)) continue;
		freet[nfreet++] = pmd_val(*pm) >> PAGE_SHIFT;
		spin_lock(&mm->page_table_lock); pmd_clear(pm); um_tlb_mark_sync(mm, a, a + PMD_SIZE); spin_unlock(&mm->page_table_lock);
	}
}
static void move(long from, long n, bool back)
{
	struct vm_area_struct v = { mm, back ? F : H, (back ? F : H) + NPAGES * PAGE_SIZE, VM_READ | VM_WRITE };
	long s = from + (back ? NPAGES : 0), d = from + (back ? 0 : NPAGES), i;
	PAGETABLE_MOVE(pmc, &v, &v, ADDR(s), ADDR(d), n * PAGE_SIZE);

	mmap_write_lock(mm);
	zap(d, d + n);
	tables_go(ADDR(d), ADDR(d) + n * PAGE_SIZE);
	if (move_page_tables(&pmc) != n * PAGE_SIZE) die("not all was moved");
	mmap_write_unlock(mm);
	for (i = 0; i < n; i++) { want[d + i] = want[s + i]; want[s + i] = (struct want) { }; }
}
static long nlow = 1L << 40;	/* so many more calls can find memory short */
static long copy(long d, long s, long n)
{
	struct userfaultfd_ctx ctx = { mm }; long r, good, stop = n, err = 0; int how = bad_how; struct um_fault_task *t = &current->thread.flt;

	for (good = 0; good < n && !want[d + good].has; good++) ;
	if (good < n) { stop = good; err = -EEXIST; }
	/* a charge, or a copy, comes before the look at the PTE */
	if ((how == CHARGE || how >= COPY_EFAULT) && bad_at <= stop && bad_at < n) { stop = bad_at; err = how == CHARGE ? -ENOMEM : how == COPY_EFAULT ? -EFAULT : -EAGAIN; }
	for (good = 0; good < n; good++) have(s + good);		/* the source is read: a page that was not there is now */
	for (good = 0; good < n; good++) (void) *(volatile char *) ADDR(s + good);
	t->pop_to = 0; woken = 0; low_ = n > 1 && nlow-- > 0 && !rnd(3);
	r = mfill_atomic(&ctx, ADDR(d), ADDR(s), n * PAGE_SIZE, 0);
	bad_how = OK; low_ = 0;
	if (r != (stop ? stop * PAGE_SIZE : err)) { printf("(%ld pages, said %ld, expected %ld or %ld) ", n, r, stop * PAGE_SIZE, err); die("what a call has copied"); }
	if (t->pop_to && (t->pop_from != ADDR(d) || t->pop_to != ADDR(d) + stop * PAGE_SIZE)) die("the host is to fill in what was not copied");
	for (good = 0; good < stop; good++) { have(d + good); memcpy(want[d + good].b, want[s + good].b, PAGE_SIZE); }
	return r;
}
static void step(void)
{
	long i = ornd(2 * NPAGES), n, k; pte_t *p;

	switch (ornd(12)) {
	case 0: case 1: case 2:		/* writes, a few pages in a row */
		for (n = 1 + ornd(40); n-- && i < 2 * NPAGES; i++) {
			unsigned long at = ornd(512), v = ornd(-1UL >> 12);

			have(i); ((unsigned long *) want[i].b)[at] = v; ((volatile unsigned long *) ADDR(i))[at] = v;
		}
		break;
	case 3:				/* the collector: the heap goes, and comes back in pieces */
	case 4:
		i = ornd(3) ? 0 : ornd(NPAGES); n = i ? 1 + ornd(NPAGES - i) : NPAGES;
		move(i, n, !ornd(6));
		cohost_sync_user(mm);
		break;
	case 5: case 6: case 7:		/* UFFDIO_COPY, up or down, into what is empty for the most part */
		n = ornd(3) ? 1 + ornd(NPAGES) : 1 + ornd(20); i = ornd(NPAGES - n + 1); k = NPAGES + ornd(NPAGES - n + 1);
		if (ornd(4)) zap(i, i + n);
		if (!ornd(3)) { bad_how = 1 + ornd(4); bad_at = ornd(n); }
		addn(copy(i, k, n));
		break;
	case 8:
		n = 1 + ornd(200); i = n - 1 + ornd(NPAGES - n + 1);
		if (ornd(4)) zap(i - n + 1, i + 1);
		for (; n--; i--) { if (!ornd(60)) { bad_how = 1 + ornd(4); bad_at = 0; } addn(copy(i, NPAGES + i, 1)); if (!ornd(20)) cohost_sync_user(mm); }
		if (ornd(2)) um_uffd_release(&current->thread.flt);
		break;
	case 9:				/* reclaim */
		for (n = 1 + ornd(300); n--; i = (i + 1 + ornd(3)) % (2 * NPAGES)) {
			p = pte_at(ADDR(i));
			if (!p || !pte_present(*p) || pte_page_(*p)->ref > 1 || nswap == NSWAP) continue;
			struct page *pg = pte_page_(*p);
			spin_lock(&mm->page_table_lock);
			ptep_get_and_clear(mm, ADDR(i), p); um_cohost_flush_range(mm, ADDR(i), ADDR(i) + PAGE_SIZE);
			swap[nswap] = memcpy(malloc(PAGE_SIZE), page_address(pg), PAGE_SIZE); nswapped++;
			set_pte_at(mm, ADDR(i), p, __swp_entry_to_pte(__swp_entry(1, nswap))); nswap++;
			spin_unlock(&mm->page_table_lock);
			__free_page(pg);
		}
		break;
	case 10:
		k = ornd(2);
		if (kids[k].on) kid_go(&kids[k]); else fork_(&kids[k]);
		break;
	case 11:
		n = 1 + ornd(300);
		mmap_read_lock(mm); zap(i, min(i < NPAGES ? NPAGES : 2 * NPAGES, i + n)); mmap_read_unlock(mm);
		break;
	}
	cohost_sync_user(mm);
}
/* the host's mappings of the heap */
static int nmaps(void)
{
	unsigned long a, e; int n = 0; char l[512]; FILE *f = fopen("/proc/self/maps", "r");

	while (fgets(l, sizeof(l), f)) if (sscanf(l, "%lx-%lx", &a, &e) == 2 && a < H + NPAGES * PAGE_SIZE && e > H) n++;
	fclose(f);
	return n;
}
static double ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
int main(int c, char **v)
{
	struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO | SA_NODEFER }; long i, k, steps = atol(v[4]), n; double t[9]; int maps;

	um_uffd_contig = atoi(v[1]); um_mremap_lazy = atoi(v[2]); orng = 88172645463325252UL * (2 * atol(v[3]) + 1); refuse_block = c > 5 ? atoi(v[5]) : 0;
	rngs = orng ^ 0x1234567; me_.mm = mm;
	memfd_ = memfd_create("phys", 0);
	if (memfd_ < 0 || ftruncate(memfd_, DPAGES * PAGE_SIZE)) die("test: memfd");
	dmem = mmap(0, DPAGES * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memfd_, 0);
	for (i = 0; i < DPAGES; i++) for (k = 0; k < 512; k++) dmem[i][k] = POISON;
	tmem = aligned_alloc(PAGE_SIZE, TPAGES * PAGE_SIZE); memset(tmem, 0, TPAGES * PAGE_SIZE);
	for (i = 0; i < NT; i++) { vmas[i] = (struct vm_area_struct) { mm, tbase[i], tbase[i] + PMD_SIZE, VM_READ | VM_WRITE }; vma_on[i] = 1; }
	mm->pgd = talloc(); init_mm.pgd = talloc();
	pthread_mutex_init(&mm->mx, 0); pthread_cond_init(&mm->cv, 0);
	mm->mm_users.c = 1 + atoi(v[3]) % 2; mm->context.cohost = 1; mm->context.sync_fine = cohost_sync = 1; cohost_lazy = 1; cohost_around = 16; um_tlb_batch = 1;
	if (um_tlb_sync(mm)) die("test: setup");
	mm->context.cohost_home = os_cohost_host_pid();
	sigaction(SIGSEGV, &sa, 0);
	for (n = 0; n < steps; n++) {
		step();
		count();
		for (k = 0; k < 40; k++) check(ornd(2 * NPAGES));
		if (n % 25 == 24 || n == steps - 1) for (i = 0; i < 2 * NPAGES; i++) { check(i); addn(want[i].has); if (want[i].has) add(want[i].b, PAGE_SIZE); }
	}
	for (k = 0; k < 2; k++) kid_go(&kids[k]);
	/*
	 * Every other page of a heap is swapped out: a move without marks has nothing to unmap for each of them. (The whole
	 * target at first, and the old place by 2 MiB, now and at the end of the call.)
	 */
	refuse_block = 0; nlow = 0; mm->mm_users.c = 2; zap(0, 2 * NPAGES); cohost_sync_user(mm);
	for (i = 0; i < NPAGES; i++) { have(i); *(volatile char *) ADDR(i) = 0; }
	for (i = 0; i < NPAGES; i += 2) {
		pte_t *p = pte_at(ADDR(i)); struct page *pg = pte_page_(*p);

		ptep_get_and_clear(mm, ADDR(i), p); um_cohost_flush_range(mm, ADDR(i), ADDR(i) + PAGE_SIZE);
		swap[nswap] = calloc(1, PAGE_SIZE); nswapped++; set_pte_at(mm, ADDR(i), p, __swp_entry_to_pte(__swp_entry(1, nswap))); nswap++; __free_page(pg);
	}
	cohost_sync_user(mm);
	n = nunmap; k = nmap; move(0, NPAGES, false); cohost_sync_user(mm);
	if (um_mremap_lazy && (nmap != k || nunmap - n > 4 * NH + 4)) { printf("(%ld mmap()s, %ld munmap()s) ", nmap - k, nunmap - n); die("a move unmaps what is swapped out"); }
	/* the pause: a heap as a collection leaves it, all of it in use */
	for (i = 0; i < 2 * NPAGES; i++) check(i);
	n = nunmap; copy(0, NPAGES, NPAGES); cohost_sync_user(mm);
	for (i = 0; i < NPAGES; i++) check(i);
	maps = nmaps();
	for (k = 0; k < 9; k++) { t[k] = ms(); move(0, NPAGES, false); cohost_sync_user(mm); t[k] = ms() - t[k]; copy(0, NPAGES, NPAGES); cohost_sync_user(mm); for (i = 0; i < NPAGES; i++) (void) *(volatile char *) ADDR(i); }
	for (i = 0; i < 9; i++) for (k = i; k < 9; k++) if (t[k] < t[i]) { double x = t[i]; t[i] = t[k]; t[k] = x; }
	if (um_uffd_contig && maps > NH + 2) die("blocks, and the host's mappings are many");
	/* one page to a call, downwards */
	zap(0, NPAGES); cohost_sync_user(mm);
	for (i = NPAGES; i--;) { copy(i, NPAGES + i, 1); cohost_sync_user(mm); }
	k = nmaps();
	if (um_uffd_contig && k > NPAGES / 8) die("one page to a call, downwards: no blocks");
	um_uffd_release(&current->thread.flt); count();
	zap(0, 2 * NPAGES); cohost_sync_user(mm);
	if (nused || ncharged) { printf("(%ld pages, %ld charged) ", nused, ncharged); die("pages are left"); }
	printf("sum %016lx\n", sum);
	fprintf(stderr, "ok: contig %d lazy %d seed %s: after a collection %ld pages in %d host mappings (%ld if they came one by one), and the move of it %.2f ms here; %ld pages from %ld blocks, %ld without\n",
		um_uffd_contig, um_mremap_lazy, v[3], NPAGES, maps, k, t[4], um_uffd_stats.pages.c, um_uffd_stats.blocks.c, um_uffd_stats.singles.c);
	return 0;
}
