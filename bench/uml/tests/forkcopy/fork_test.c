/*
 * fork_test.c - um_fork_copy: kernel/fork_copy.c and mm/memory.c's copy_pte_range() as they are, in a zygote that forks apps.
 * Pages have references, a mapcount, a charge and contents; page tables are real; the allocator, the memory cgroup and the
 * copy fail as asked. After each fork everything is counted: who has which page, what is in it, rss, charges, marks, ranges.
 * um_fork_copy=2: the zygote's pages are swapped out, some of them are in memory; the work after a fork maps those, and no others.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
static void die(const char *f, ...) { va_list ap; va_start(ap, f); fputs("FAIL: ", stderr); vfprintf(stderr, f, ap); fputs("\n", stderr); _exit(1); }
#define CONFIG_UML 1
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define PAGE_MASK (~(PAGE_SIZE - 1))
#define PFN_PTE_SHIFT PAGE_SHIFT
#define PMD_SIZE (1UL << 21)
#define likely(x) (x)
#define unlikely(x) (x)
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *) &(x) = (v))
#define min(a, b) ({ __typeof__((a) + (b)) a_ = (a), b_ = (b); a_ < b_ ? a_ : b_; })
#define max(a, b) ({ __typeof__((a) + (b)) a_ = (a), b_ = (b); a_ > b_ ? a_ : b_; })
#define min_t(t, a, b) min((t) (a), (t) (b))
#define cmpxchg_relaxed(p, o, n) __sync_val_compare_and_swap(p, o, n)
#undef __always_inline
#define __always_inline inline
#define core_param(...)
#define WARN_ON_ONCE(x) ({ if (x) die("WARN " #x); 0; })
#define VM_WARN_ON_ONCE(x) WARN_ON_ONCE(x)
#define VM_WARN_ON_FOLIO(x, f) WARN_ON_ONCE(x)
#define ZERO_OR_NULL_PTR(p) (!(p))
typedef struct { long c; } atomic_long_t; typedef struct { int c; } atomic_t, refcount_t;
#define atomic_long_inc(a) ((void) (a)->c++)
#define atomic_read(a) __atomic_load_n(&(a)->c, 5)
#define atomic_inc_return(a) __sync_add_and_fetch(&(a)->c, 1)
#define refcount_set(r, n) ((r)->c = (n))
static bool refcount_dec_and_test(refcount_t *r) { if (r->c < 1) die("a reference is given back twice"); return !--r->c; }
static unsigned long rs = 88172645463325252UL;
static unsigned long rnd(unsigned long n) { rs ^= rs << 13; rs ^= rs >> 7; rs ^= rs << 17; return (rs >> 11) % n; }
/* ---- memory */
static int locks, kallocs, fail_k;
#define GFP_KERNEL 1
#define __GFP_RECLAIM 1
#define __GFP_NOWARN 2
#define __GFP_NOMEMALLOC 8
#define GFP_HIGHUSER_MOVABLE (4 | __GFP_RECLAIM)
static void *kzalloc(size_t n, int g) { if (locks) die("sleeps with a lock"); if (fail_k && !rnd(fail_k)) return NULL; kallocs++; return calloc(1, n); }
#define kmalloc_array(n, s, g) kzalloc((n) * (s), g)
static void kfree(const void *p) { if (p) kallocs--; free((void *) p); }
static void *kmemdup_array(const void *p, size_t n, size_t s, int g) { void *q = n ? kzalloc(n * s, g) : NULL; if (q) memcpy(q, p, n * s); return q; }
#define sort(b, n, s, c, x) qsort(b, n, s, c)
typedef struct { unsigned long pte; } pte_t; typedef struct { unsigned long pgprot; } pgprot_t; typedef struct { int x; } pmd_t; typedef struct { int val; } softleaf_t; typedef int gfp_t;
static int order_base_2(unsigned int n) { int o = 0; while (1U << o < n) o++; return o; }
struct page { int refs, map, rmap_anon, excl, charged, pinned, block, file, head, nr; unsigned long data; };
struct folio { struct page page; };
#define NP 60000
#define BLOCKS 20000	/* from here on alloc_pages() */
static struct page mem[NP]; static int zero_used = 1;	/* page 1 is the zero page */
#define pte_pfn(p) ((p).pte >> PAGE_SHIFT)
#define pfn_to_page(n) (&mem[n])
#define page_address(p) (p)
static struct folio *page_folio(struct page *p) { return (struct folio *) &mem[p->head ? p->head : p - mem]; }
#define folio_test_large(f) ((f)->page.nr > 1)
#define folio_test_anon(f) ((f)->page.rmap_anon)
#define PageAnonExclusive(p) ((p)->excl)
static int fail_page, fail_charge, fail_copy, low, max_order = 10; static long nfree_, blocks;
static struct page *alloc_pages(int gfp, int order)
{
	static int at = BLOCKS; int i, n = 1 << order, t;
	if (locks) die("allocates with a page table lock");
	if (gfp & __GFP_RECLAIM) die("would reclaim in the middle of a fork");
	if (gfp && !(gfp & __GFP_NOMEMALLOC)) die("takes what is kept for interrupts");
	if (low) die("takes the last memory");
	if (order > max_order || (fail_page && !rnd(fail_page))) return NULL;
	for (t = 0; t < 2 * NP; t += n, at += n) {
		if (at + n > NP) at = BLOCKS;
		at = (at + n - 1) / n * n;
		if (at + n > NP) { at = NP; continue; }
		for (i = 0; i < n && !mem[at + i].refs; i++) ;
		if (i == n) { memset(&mem[at], 0, n * sizeof(mem[0])); mem[at].refs = 1; mem[at].block = order + 1; mem[at].data = 0xbad; blocks++; at += n; return &mem[at - n]; }
	}
	die("test: no page"); return NULL;
}
static void split_page(struct page *p, int order) { if (p->block != order + 1) die("split"); for (int i = 0; i < 1 << order; i++) p[i].refs = 1, p[i].block = 0, p[i].data = 0xbad; }
static void put_page_(struct page *p, int uncharge) { if (p->refs < 1 || p->block) die("a page is freed twice"); if (!--p->refs) { if (p->map) die("a page is freed and still mapped"); if (p->charged && !uncharge) die("freed with its charge"); p->charged = 0; } }
#define __free_page(p) put_page_(p, 0)
static void folio_put(struct folio *f) { put_page_(&f->page, 1); }
#define folio_get(f) ((f)->page.refs++)
#define folio_ref_add(f, n) ((f)->page.refs += (n))
#define folio_ref_sub(f, n) ((f)->page.refs -= (n))
static void os_populate(unsigned long a, unsigned long n) { if (locks || !n) die("populate"); }
/* ---- the mm */
#include "ranges.inc"
#define NT 4
#define NPG (NT * 512)
#define VM_READ 1UL
#define VM_WRITE 2UL
#define VM_SHARED 8UL
#define VM_MAYWRITE 0x20UL
#define VM_PFNMAP 0x400UL
#define VM_IO 0x4000UL
#define VM_MIXEDMAP 0x10000000UL
#define is_cow_mapping(f) (((f) & (VM_SHARED | VM_MAYWRITE)) == VM_MAYWRITE)
enum { MM_FILEPAGES, MM_ANONPAGES, MM_SWAPENTS, NR_MM_COUNTERS };
struct um_zygote; struct um_fork_kid;
struct mm_struct { atomic_t mm_users; int mm_count; long rss[NR_MM_COUNTERS]; pte_t *pt;
	struct { int cohost, sync_fine, sync_tlb_lock; void *svc; struct um_sync_ranges sync_ranges; struct um_zygote *zygote; struct um_fork_kid *fork_kid; unsigned int fork_early; } context; };
struct vm_area_struct { struct mm_struct *vm_mm; unsigned long vm_start, vm_end, vm_flags; pgprot_t vm_page_prot; void *anon_vma; };
struct task_struct { struct mm_struct *mm; char comm[16]; } me, *current = &me;
#define HZ 250
static unsigned long jiffies = -300UL;	/* goes past 0 */
#define time_before(a, b) ((long) ((a) - (b)) < 0)
#define pte_val(x) ((x).pte)
#define __pte(x) ((pte_t) { (x) })
#define pgprot_val(x) ((x).pgprot)
#define __pgprot(x) ((pgprot_t) { (x) })
#define pte_get_bits(p, b) ((p).pte & (b))
#define pte_set_bits(p, b) ((p).pte |= (b))
#define pte_clear_bits(p, b) ((p).pte &= ~(b))
#define pte_copy(t, f) ((t).pte = (f).pte)
#define pte_is_zero(p) (!((p).pte & ~_PAGE_NEEDSYNC))
#define pte_set_val(p, phys, prot) (p).pte = ((phys) | pgprot_val(prot))
static void um_tlb_mark_sync(struct mm_struct *mm, unsigned long a, unsigned long b) { if (!locks) die("a PTE without the lock"); um_sync_ranges_add(&mm->context.sync_ranges, a, b); }
#include "pgt.inc"
#define ptep_get(p) READ_ONCE(*(p))
#define set_pte_at(mm, a, p, v) set_ptes(mm, a, p, v, 1)
#define BASE 0x7000000000UL
#define PTEP(mm, a) (&(mm)->pt[((a) - BASE) >> PAGE_SHIFT])
typedef struct { int n; } spinlock_t; static spinlock_t ptl;
static pte_t *pte_alloc_map_lock(struct mm_struct *mm, pmd_t *pmd, unsigned long a, spinlock_t **l) { *l = &ptl; locks++; return PTEP(mm, a); }
static pte_t *pte_offset_map_rw_nolock(struct mm_struct *mm, pmd_t *pmd, unsigned long a, pmd_t *v, spinlock_t **l) { *l = &ptl; return PTEP(mm, a); }
#define SINGLE_DEPTH_NESTING 1
#define spin_lock_nested(l, n) ((void) locks++)
#define pte_unmap_unlock(p, l) ((void) locks--)
#define lazy_mmu_mode_enable() ((void) 0)
#define lazy_mmu_mode_disable() ((void) 0)
#define need_resched() (!rnd(4))
#define spin_needbreak(l) 0
#define cond_resched() ((void) 0)
#define init_rss_vec(r) memset(r, 0, sizeof(r))
static void add_mm_rss_vec(struct mm_struct *mm, int *r) { for (int i = 0; i < NR_MM_COUNTERS; i++) mm->rss[i] += r[i]; }
#define mm_counter_file(f) MM_FILEPAGES
/* ---- mm/'s own, as far as copy_pte_range() sees them */
#define DIRECT_PFN (1UL << 28)
#define um_direct_pte(p) (pte_pfn(p) >= DIRECT_PFN)
#define userfaultfd_pte_wp(v, p) 0
#define userfaultfd_wp(v) 0
#define pte_clear_uffd_wp(p) (p)
#define pte_mkuffd_wp(p) (p)
#define vma_soft_dirty_enabled(v) 0
static struct page *vm_normal_page(struct vm_area_struct *v, unsigned long a, pte_t p) { return pte_pfn(p) == 1 || (v->vm_flags & VM_PFNMAP) ? NULL : pfn_to_page(pte_pfn(p)); }
static int copy_mc_user_highpage(struct page *d, struct page *s, unsigned long a, struct vm_area_struct *v) { if (fail_copy && !rnd(fail_copy)) return 1; d->data = s->data; return 0; }
#define __folio_mark_uptodate(f) ((void) 0)
#define RMAP_EXCLUSIVE 1
static void folio_add_new_anon_rmap(struct folio *f, struct vm_area_struct *v, unsigned long a, int how) { if (!v->anon_vma) die("no anon_vma"); if (f->page.map || f->page.refs != 1 || f->page.rmap_anon) die("not a new page"); if (!f->page.charged) die("no charge"); f->page.map = 1; f->page.rmap_anon = f->page.excl = 1; }
#define folio_add_lru_vma(f, v) ((void) 0)
#define folio_mk_pte(f, prot) __pte((unsigned long) (&(f)->page - mem) << PAGE_SHIFT | pgprot_val(prot))
static pte_t maybe_mkwrite(pte_t p, struct vm_area_struct *v) { return v->vm_flags & VM_WRITE ? pte_mkwrite_novma(p) : p; }
static void wrprotect_ptes(struct mm_struct *mm, unsigned long a, pte_t *p, int nr) { for (; nr--; p++, a += PAGE_SIZE) set_pte_at(mm, a, p, pte_wrprotect(*p)); }
typedef int fpb_t;
#define FPB_MERGE_WRITE 1
#define FPB_RESPECT_DIRTY 2
#define FPB_RESPECT_SOFT_DIRTY 4
static int folio_pte_batch_flags(struct folio *f, struct vm_area_struct *v, pte_t *p, pte_t *val, int max, fpb_t fl)
{
	int n = 1, end = &f->page - mem + f->page.nr;
	while (n < max && (int) pte_pfn(*val) + n < end && pte_present(p[n]) && pte_pfn(p[n]) == pte_pfn(*val) + n && (!(fl & FPB_RESPECT_DIRTY) || !pte_dirty(p[n]) == !pte_dirty(*val))) { if (pte_write(p[n])) *val = pte_mkwrite_novma(*val); n++; }
	return n;
}
static int folio_try_dup_anon_rmap_ptes(struct folio *f, struct page *p, int nr, struct vm_area_struct *d, struct vm_area_struct *s) { int i; if (f->page.pinned) for (i = 0; i < nr; i++) if (p[i].excl) return -EBUSY; for (i = 0; i < nr; i++) p[i].excl = 0, p[i].map++; return 0; }
#define folio_try_dup_anon_rmap_pte(f, p, d, s) folio_try_dup_anon_rmap_ptes(f, p, 1, d, s)
#define folio_dup_file_rmap_ptes(f, p, n, v) ({ for (int i_ = 0; i_ < (n); i_++) (p)[i_].map++; })
#define folio_dup_file_rmap_pte(f, p, v) folio_dup_file_rmap_ptes(f, p, 1, v)
static int mem_cgroup_charge(struct folio *f, struct mm_struct *mm, int gfp) { if (locks || !mm) die("charge"); if (fail_charge && !(gfp & __GFP_RECLAIM) && !rnd(fail_charge)) return -ENOMEM; f->page.charged = 1; return 0; }
static int fail_small;
static struct folio *vma_alloc_folio(int gfp, int order, struct vm_area_struct *v, unsigned long a) { int l = low, m = max_order, f = fail_page; struct page *p; if (fail_small && !rnd(fail_small)) return NULL; low = fail_page = 0; max_order = 10; p = alloc_pages(0, 0); low = l; max_order = m; fail_page = f; p->block = 0; return page_folio(p); }
#define vma_alloc_zeroed_movable_folio(v, a) vma_alloc_folio(GFP_HIGHUSER_MOVABLE, 0, v, a)
#define folio_throttle_swaprate(f, g) ((void) 0)
#define softleaf_mk_none() ((softleaf_t) { 0 })
#define swap_retry_table_alloc(e, g) 0
#undef VM_WARN_ON_ONCE
#define VM_WARN_ON_ONCE(x) ((void) 0)
#define SWAP(n) __pte((unsigned long) (n) << 11 | 0x4)
static int copy_nonpresent_pte(struct mm_struct *d, struct mm_struct *s, pte_t *dp, pte_t *sp, struct vm_area_struct *dv, struct vm_area_struct *sv, unsigned long a, int *rss) { if (!rnd(6)) return -EIO; rss[MM_SWAPENTS]++; set_pte_at(d, a, dp, *sp); return 0; }
static bool um_free_is_low(void) { return low; }
/* ---- the swap cache, the mmap lock, the work after a fork */
#define softleaf_from_pte(p) ((softleaf_t) { pte_present(p) || pte_none(p) ? 0 : (int) (pte_val(p) >> 11) & 0xffff })
#define softleaf_is_swap(e) ((e).val > 0)
#define NSW 8192
static int sc[NSW], sc_busy[NSW], sc_bad[NSW]; static unsigned long sc_data[NSW];	/* an entry's page, if there is one; locked; not read yet; what was in it */
static int rlock, writer, writer_at = -1, writer_has, over, tries_ok = -1, nfault, hold_faults, walked; static long nattach;
static void writer_maybe(void) { if (!writer && writer_at >= 0 && !writer_at--) writer = 1; }
#define mmap_read_trylock(mm) ({ bool ok_ = !writer && tries_ok; if (rlock) die("locked twice"); if (over) die("switched off, or memory is low, and it goes on"); if (ok_) { rlock = 1; hold_faults = walked = 0; if (tries_ok > 0) tries_ok--; } ok_; })
static void mmap_read_unlock(struct mm_struct *mm) { if (!rlock--) die("not locked"); if (writer) { writer_has = 1; if (mm->mm_users.c > 1) die("the fork that waited finds another user of the mm"); } }
#define mmap_lock_is_contended(mm) writer
static bool mmget_not_zero(struct mm_struct *mm) { if (!mm->mm_users.c) return false; mm->mm_users.c++; return true; }
static int gone; static void mmput_async(struct mm_struct *mm) { if (!--mm->mm_users.c) gone = 1; }
static void mmgrab(struct mm_struct *mm) { mm->mm_count++; }
static void um_fork_copy_free(struct mm_struct *mm);
static void mmdrop(struct mm_struct *mm) { if (mm->mm_count < 1) die("the zygote's mm is freed twice"); if (!--mm->mm_count) um_fork_copy_free(mm); }
struct work_struct { int x; }; struct delayed_work { struct work_struct work; void (*fn)(struct work_struct *); };
#define container_of(p, t, m) ((t *) ((char *) (p) - offsetof(t, m)))
#define to_delayed_work(w) container_of(w, struct delayed_work, work)
#define INIT_DELAYED_WORK(w, f) ((w)->fn = (f))
static struct delayed_work *queued; static unsigned long queued_for; static int system_dfl_wq;
static bool queue_delayed_work(int wq, struct delayed_work *w, unsigned long d) { if (queued) return false; queued = w; queued_for = jiffies + d; return true; }
#define get_mm_counter(mm, w) (mm)->rss[w]
#define folio_test_uptodate(f) (!sc_bad[(f)->page.nr - 1000])
/* for the work the folio is only a name: which entry's, and it is held */
static struct folio sc_f[NSW]; static int sc_held;
static struct folio *swap_cache_get_folio(softleaf_t e) { if (!locks || !rlock) die("the entry may go"); if (!sc[e.val]) return NULL; sc_held++; sc_f[e.val].page.nr = 1000 + e.val; sc_f[e.val].page.refs = 2; return &sc_f[e.val]; }
struct vm_fault; struct pt_regs;
#define FAULT_FLAG_WRITE 1
#define FAULT_FLAG_ALLOW_RETRY 4
#define FAULT_FLAG_RETRY_NOWAIT 8
#define FAULT_FLAG_REMOTE 0x80
#define is_vm_hugetlb_page(v) 0
#define PGWALK_RDLOCK 0
#define TASK_SIZE (1UL << 47)
struct mm_walk; struct mm_walk_ops { int (*pmd_entry)(pmd_t *, unsigned long, unsigned long, struct mm_walk *); int (*test_walk)(unsigned long, unsigned long, struct mm_walk *); int walk_lock; };
struct mm_walk { struct mm_struct *mm; struct vm_area_struct *vma; void *private; };
static int walk_page_range(struct mm_struct *mm, unsigned long start, unsigned long end, const struct mm_walk_ops *ops, void *private);
static struct vm_area_struct *vma_lookup(struct mm_struct *mm, unsigned long a);
static int handle_mm_fault(struct vm_area_struct *v, unsigned long a, unsigned int fl, struct pt_regs *regs);
static pte_t *pte_offset_map_lock(struct mm_struct *mm, pmd_t *pmd, unsigned long a, spinlock_t **l) { *l = &ptl; if (pmd->x) return NULL; locks++; return PTEP(mm, a); }
#include "fork.inc"
#include "mem.inc"
#include "forget.inc"

/* ---- a zygote, its apps */
#define NV 24
static struct vm_area_struct zv[NV], cv[NV]; static int nv;
static struct mm_struct zyg; static long nearly, nforks, nfailed, nlists; static unsigned long stamp = 100;
static int next_mem;	/* the zygote's pages: below BLOCKS */
static struct page *own(int nr, int anon) { int i, h; if (next_mem + nr > BLOCKS) die("test: too many"); h = next_mem; next_mem += nr; for (i = 0; i < nr; i++) mem[h + i] = (struct page) { .rmap_anon = anon, .charged = 1, .head = i ? h : 0, .nr = i ? 0 : nr, .data = ++stamp }; return &mem[h]; }
static void mm_init(struct mm_struct *mm) { mm->pt = calloc(NPG, sizeof(pte_t)); mm->mm_users.c = mm->mm_count = 1; memset(mm->rss, 0, sizeof(mm->rss)); }
static void zygote_make(void)
{
	unsigned long a = BASE, e; int i, n, k;
	memset(&zyg, 0, sizeof(zyg)); mm_init(&zyg); zyg.context.cohost = zyg.context.sync_fine = 1; nv = 0; next_mem = 2; locks = 1;
	while (a < BASE + NPG * PAGE_SIZE && nv < NV) {
		static const unsigned long fl[] = { VM_READ | VM_WRITE | VM_MAYWRITE, VM_READ | VM_WRITE | VM_MAYWRITE, VM_READ | VM_WRITE | VM_MAYWRITE, VM_READ | VM_MAYWRITE,
			VM_READ | VM_WRITE | VM_MAYWRITE | VM_SHARED, VM_READ | VM_WRITE | VM_MAYWRITE | VM_PFNMAP, VM_MAYWRITE, VM_READ | VM_WRITE | VM_MAYWRITE };
		unsigned long f = fl[k = rnd(8)];
		e = min(a + (1 + rnd(300)) * PAGE_SIZE, BASE + NPG * PAGE_SIZE);
		zv[nv++] = (struct vm_area_struct) { &zyg, a, e, f, f & VM_SHARED ? PAGE_SHARED : f & VM_READ ? PAGE_COPY : PAGE_NONE, k == 7 || ((f & VM_SHARED) && rnd(2)) ? NULL : &zyg };
		for (; a < e; a += n * PAGE_SIZE) {
			int r = rnd(20), anon = k != 7 && !(f & VM_SHARED) && rnd(3); struct page *p;
			n = 1;
			if (r < 2) continue;
			if (r == 2 && !(f & VM_PFNMAP)) { zyg.rss[MM_SWAPENTS]++; set_pte_at(&zyg, a, PTEP(&zyg, a), SWAP(1 + rnd(1000))); continue; }
			if (r == 3) { set_pte_at(&zyg, a, PTEP(&zyg, a), __pte((DIRECT_PFN + rnd(99)) << PAGE_SHIFT | pgprot_val(PAGE_COPY))); continue; }
			if (r == 4 && !(f & VM_SHARED)) { set_pte_at(&zyg, a, PTEP(&zyg, a), __pte(1UL << PAGE_SHIFT | pgprot_val(PAGE_COPY))); continue; }
			if (r == 5) n = min(8UL, (e - a) / PAGE_SIZE);
			p = own(n, anon); p->refs = 0; p->pinned = anon && !rnd(40); p->file = !anon;
			for (i = 0; i < n; i++) {
				bool w = (f & VM_WRITE) && ((f & VM_SHARED) || (anon && rnd(2)));
				pte_t v = __pte((unsigned long) (p + i - mem) << PAGE_SHIFT | pgprot_val(zv[nv - 1].vm_page_prot));
				if (w) v = pte_mkwrite_novma(pte_mkdirty(v));
				if (anon) p[i].excl = w || p->pinned;
				p->refs++; p[i].map++; if (!(f & VM_PFNMAP)) zyg.rss[anon ? MM_ANONPAGES : MM_FILEPAGES]++;
				set_pte_at(&zyg, a + i * PAGE_SIZE, PTEP(&zyg, a + i * PAGE_SIZE), v);
			}
		}
	}
	locks = 0; zyg.context.sync_ranges.nr = 0;
}
/* as the exit of a process */
static void mm_drop(struct mm_struct *mm)
{
	struct vm_area_struct *w = zv;
	for (int i = 0; i < NPG; i++) { pte_t v = mm->pt[i]; struct page *p; while (BASE + i * PAGE_SIZE >= w->vm_end) w++; if (mm != &zyg && (w->vm_flags & VM_PFNMAP)) continue; if (!pte_present(v) || um_direct_pte(v) || pte_pfn(v) == 1) continue; p = pfn_to_page(pte_pfn(v)); p->map--; if (!--page_folio(p)->page.refs) page_folio(p)->page.charged = 0; }
	free(mm->pt); mm->pt = NULL; if (mm->context.zygote || mm->context.fork_kid) um_fork_copy_free(mm);
}
/* dup_mm(): init_new_context(), dup_mmap() */
static struct mm_struct *do_fork(struct mm_struct *old)
{
	struct mm_struct *mm = malloc(sizeof(*mm)); int i, err = 0; unsigned long a, n;
	*mm = *old; mm_init(mm); mm->context.sync_ranges.nr = 0;
#include "ctx.inc"
	for (i = 0; i < nv && !err; i++) {
		cv[i] = zv[i]; cv[i].vm_mm = mm; if (cv[i].anon_vma) cv[i].anon_vma = mm;
		if (!zv[i].anon_vma && !(zv[i].vm_flags & (VM_SHARED | VM_PFNMAP)) && rnd(2)) continue;	/* vma_needs_copy() */
		for (a = zv[i].vm_start; a < zv[i].vm_end && !err; a = n) { pmd_t d, s; n = min((a | (PMD_SIZE - 1)) + 1, zv[i].vm_end); err = copy_pte_range(&cv[i], &zv[i], &d, &s, a, n); if (locks) die("a lock is left"); }
	}
	nforks++;
	if (err) { nfailed++; mm_drop(mm); free(mm); return NULL; }
	if (old->context.zygote) um_fork_copy_dup(old, mm);
	return mm;
}
static unsigned long want[FORK_LIST]; static int nwant;
static bool wanted(unsigned long a) { for (int i = 0; i < nwant; i++) if (want[i] == a) return true; return false; }
static unsigned long see(struct mm_struct *mm, unsigned long a) { pte_t v = *PTEP(mm, a); return !pte_present(v) ? pte_val(v) & ~(unsigned long) _PAGE_NEEDSYNC : um_direct_pte(v) || pte_pfn(v) == 1 ? 7 : pfn_to_page(pte_pfn(v))->data; }
/* every page: references, mapcount, charge; rss of both */
static void audit(struct mm_struct *k)
{
	static int refs[NP], maps[NP]; struct mm_struct *m[2] = { &zyg, k }; int i, j; memset(refs, 0, sizeof(refs)); memset(maps, 0, sizeof(maps));
	for (j = 0; j < 2; j++) { long rss[NR_MM_COUNTERS] = { }; struct vm_area_struct *v = j ? cv : zv; if (!m[j]) continue;
		for (i = 0; i < NPG; i++) { pte_t p = m[j]->pt[i]; unsigned long a = BASE + i * PAGE_SIZE; struct page *g; while (a >= v->vm_end) v++; if (pte_none(p)) continue; if (!pte_present(p)) { rss[MM_SWAPENTS]++; continue; } if (um_direct_pte(p) || pte_pfn(p) == 1) continue;
			g = pfn_to_page(pte_pfn(p)); if (v->vm_flags & VM_PFNMAP) { if (!j) refs[page_folio(g) - (struct folio *) mem]++, maps[g - mem]++; continue; }
			refs[page_folio(g) - (struct folio *) mem]++; maps[g - mem]++; rss[g->rmap_anon || page_folio(g)->page.rmap_anon ? MM_ANONPAGES : MM_FILEPAGES]++;
			if (g->excl && g->map != 1) die("exclusive, and mapped twice"); if (pte_write(p) && !(v->vm_flags & VM_SHARED) && !g->excl) die("writable, and not exclusive"); }
		for (i = 0; i < NR_MM_COUNTERS; i++) if (rss[i] != m[j]->rss[i]) die("rss %d of the %s: %ld, and it is %ld", i, j ? "child" : "zygote", m[j]->rss[i], rss[i]); }
	for (i = 0; i < NSW; i++) if (sc[i]) refs[sc[i]]++;
	for (i = 2; i < NP; i++) { if (mem[i].refs != refs[i]) die("page %d: %d references, %d are known", i, mem[i].refs, refs[i]); if (mem[i].map != maps[i] && mem[i].refs) die("page %d: mapcount %d, not %d", i, mem[i].map, maps[i]); if (i >= BLOCKS && !mem[i].refs != !mem[i].charged) die("page %d: charge", i); }
}
static void check_fork(bool on, bool sure)
{
	static unsigned long before[NPG]; static pte_t bp[NPG]; struct mm_struct *k; struct vm_area_struct *v = zv; int i, early = 0; long present = 0; bool kept[NPG] = { };
	for (i = 0; i < NPG; i++) before[i] = see(&zyg, BASE + i * PAGE_SIZE), bp[i] = zyg.pt[i];
	k = do_fork(&zyg);
	if (!k) { if (!fail_small && sure) die("the fork failed"); for (i = 0; i < NPG; i++) if (see(&zyg, BASE + i * PAGE_SIZE) != before[i]) die("the zygote lost something"); audit(NULL); return; }
	for (i = 0; i < NPG; i++) {
		unsigned long a = BASE + i * PAGE_SIZE; pte_t z = zyg.pt[i], c = k->pt[i]; bool can;
		while (a >= v->vm_end) v++;
		if (see(&zyg, a) != before[i] || pte_pfn(z) != pte_pfn(bp[i])) die("the zygote's page changed");
		if (pte_none(c)) continue;	/* direct, or faulted in later */
		if (see(k, a) != before[i]) die("the child reads something else at page %d", i);
		if (!pte_present(c)) continue;
		can = on && wanted(a >> PAGE_SHIFT) && is_cow_mapping(v->vm_flags) && v->anon_vma && !(v->vm_flags & VM_PFNMAP) && pte_pfn(c) != 1;
		if (pte_pfn(c) != pte_pfn(z) && (!can || !kept[i])) {
			struct page *p = pfn_to_page(pte_pfn(c)); bool pin = page_folio(pfn_to_page(pte_pfn(z)))->page.pinned;
			if (!can && !pin) die("page %d is copied, and nobody wanted it", i);
			if (!p->excl || !pte_young(c) || !pte_dirty(c) || !pte_needsync(c) || (!pte_write(c) != !(v->vm_flags & VM_WRITE))) die("a copied page's PTE");
			if (can && !pin && !pte_same(z, bp[i])) die("the zygote's PTE changed for a page that was copied");
			kept[i] = true; early++;
		} else if (can && sure && !pte_none(c)) die("page %d was wanted, and is shared", i);
		else if (pte_young(c)) die("a shared page is young");
	}
	audit(k); nearly += k->context.fork_early; if (k->context.fork_early > early) die("counted wrong");
	/* um_cohost_lazy_start() */
	k->context.sync_ranges.nr = 0;
	for (i = 0; i < NT; i++) forget_pte_range(&k->pt[i * 512], BASE + i * PMD_SIZE, BASE + (i + 1) * PMD_SIZE, &present, k->context.fork_early ? k : NULL);
	for (i = 0; i < NPG; i++) { bool m = pte_needsync(k->pt[i]), c = um_sync_ranges_cover(&k->context.sync_ranges, BASE + i * PAGE_SIZE); if (k->context.fork_early && kept[i] && (!m || !c)) die("a copied page that no sync will map"); if (m && !kept[i]) die("a shared page is mapped ahead"); }
	/* both write: nobody sees the other's */
	for (i = 0; i < NPG; i++) if (kept[i] && pte_write(zyg.pt[i])) { struct page *p = pfn_to_page(pte_pfn(zyg.pt[i])); unsigned long o = p->data; p->data = ++stamp; if (see(k, BASE + i * PAGE_SIZE) != o) die("the child sees the zygote's write"); p->data = o; }
	mm_drop(k); free(k); audit(NULL);
}
static struct { unsigned long a[FORK_LIST + 50]; int n; } said[FORK_KIDS];
static void learn(void)	/* the first forks, until there is a list; the same counted here */
{
	int got = 0, i, j, k, l, tries;
	static unsigned char hit[FORK_KIDS][NPG + 8];
	memset(hit, 0, sizeof(hit)); nwant = 0;
	for (tries = 0; got < FORK_KIDS; tries++) {
		struct mm_struct *m; int kind = tries ? rnd(4) : 3, n = kind == 1 ? rnd(64) : 64 + rnd(1100); unsigned long keep = jiffies;
		if (tries > 200) die("never a list");
		if (!(m = do_fork(&zyg))) die("a fork failed");
		if (zyg.context.zygote->vpn) die("a list too early: %d apps", got);
		if (m->context.zygote) die("the child is a zygote too");
		if (!tries && m->context.fork_kid) die("system_server is asked");
		if (tries && !m->context.fork_kid) { if (!fail_k) die("not asked"); mm_drop(m); free(m); continue; }
		if (kind == 2) n = 700;
		for (i = 0; i < n; i++) { unsigned long a = BASE + (rnd(3) ? rnd(NPG / 3) : rnd(NPG)) * PAGE_SIZE; if (i == n - 1 || i % 300 == 299) jiffies += HZ / 3; um_fork_note_cow(m, a + 123); if (tries && (kind == 0 || kind == 3) && i < (int) FORK_LIST) hit[got][(a - BASE) >> PAGE_SHIFT] = 1; }
		jiffies = keep;
		if (kind == 2) jiffies += HZ;	/* gone too early */
		else { jiffies += 2 * HZ + rnd(99); for (i = 0; i < 9; i++) um_fork_note_cow(m, BASE + rnd(NPG) * PAGE_SIZE); }
		if (tries && (kind == 0 || kind == 3)) got++;
		mm_drop(m); free(m); audit(NULL);
	}
	for (i = 0; i < NPG; i++) { for (j = k = 0; j < FORK_KIDS; j++) k += hit[j][i]; if (k >= 2 && nwant < (int) FORK_LIST) want[nwant++] = (BASE >> PAGE_SHIFT) + i; }
	for (i = 0; i < 50 && !zyg.context.zygote->vpn; i++) { struct mm_struct *m = do_fork(&zyg); if (m) { mm_drop(m); free(m); } if (!fail_k) break; }
	if (!zyg.context.zygote->vpn) { if (!fail_k) die("no list after three apps"); nwant = 0; return; }
	if ((int) zyg.context.zygote->nr != nwant) die("the list has %d pages, not %d", zyg.context.zygote->nr, nwant);
	for (l = 0; l < nwant; l++) if (zyg.context.zygote->vpn[l] != want[l]) die("another list");
	nlists++;
}
/* three apps with nothing in common: no list, they are let go, and the next three make one */
static void strangers(void)
{
	struct mm_struct *m; int i, n, had;
	zygote_make(); strcpy(me.comm, "app_process64"); me.mm = &zyg; um_fork_copy = 1; um_fork_copy_exec(); if (!(m = do_fork(&zyg))) die("a fork failed"); mm_drop(m); free(m);
	had = kallocs;
	for (n = 0; n < 7; n++) {
		if (!(m = do_fork(&zyg))) die("a fork failed");
		if (zyg.context.zygote->vpn) die("a list of nothing");
		if (!m->context.fork_kid != (n == 3)) die(n == 3 ? "asked too early" : "not asked");
		for (i = 0; i < 100; i++) um_fork_note_cow(m, BASE + (n < 3 ? 100 * n + i : i) * PAGE_SIZE);
		jiffies += 3 * HZ; mm_drop(m); free(m);
		if (n == 3 && kallocs != had) die("what they said is kept: %d", kallocs - had);
	}
	if (!(m = do_fork(&zyg))) die("a fork failed");
	if (!zyg.context.zygote->vpn || zyg.context.zygote->nr != 100) die("no list of the next three");
	mm_drop(m); free(m); mm_drop(&zyg); if (kallocs) die("%d allocations are left", kallocs);
}
/* ---- um_fork_copy=2 */
static int null_pmd;
static int walk_page_range(struct mm_struct *mm, unsigned long start, unsigned long end, const struct mm_walk_ops *ops, void *private)
{
	struct mm_walk w = { mm, NULL, private }; int i, ret;
	if (!rlock) die("walks without the lock"); if (ops->walk_lock != PGWALK_RDLOCK) die("another lock"); if (start >= end) return -EINVAL;
	for (i = 0; i < nv; i++) {
		unsigned long a = max(start, zv[i].vm_start), n;
		if (a >= zv[i].vm_end) continue;
		w.vma = &zv[i]; if (ops->test_walk(a, zv[i].vm_end, &w)) continue;
		if (!zv[i].anon_vma) die("looks where nothing anonymous is");
		for (; a < zv[i].vm_end; a = n) { pmd_t d = { null_pmd && !rnd(null_pmd) }; n = min((a | (PMD_SIZE - 1)) + 1, zv[i].vm_end); if (writer && walked++) die("a fork waits, and the walk goes on"); writer_maybe(); ret = ops->pmd_entry(&d, a, n, &w); if (locks) die("a lock is left"); if (ret) return ret; }
	}
	return 0;
}
static struct vm_area_struct *vma_lookup(struct mm_struct *mm, unsigned long a) { for (int i = 0; i < nv; i++) if (a >= zv[i].vm_start && a < zv[i].vm_end) return &zv[i]; die("no vma"); return NULL; }
static int stop_at = -1, exit_at = -1, low_at = -1;
static int handle_mm_fault(struct vm_area_struct *v, unsigned long a, unsigned int fl, struct pt_regs *regs)
{
	pte_t *p = PTEP(v->vm_mm, a); int n = softleaf_from_pte(*p).val; struct page *g;
	if (!rlock || locks) die("a fault without the lock, or with too many"); if (writer) die("a fork waits, and the faults go on"); if (++hold_faults > 64) die("the lock is kept for more than 64 pages");
	if (v->vm_mm->mm_users.c < 1) die("a fault in an mm that may go"); if (fl & FAULT_FLAG_WRITE || regs || !(fl & FAULT_FLAG_REMOTE)) die("the wrong fault");
	writer_maybe(); if (exit_at >= 0 && !exit_at--) v->vm_mm->mm_users.c--; if (stop_at >= 0 && !stop_at--) um_fork_copy = 1, over = 1; if (low_at >= 0 && !low_at--) low = over = 1;
	nfault++;
	if (pte_present(*p)) die("a fault for nothing"); if (!n || !sc[n]) die("reads from swap"); if (sc_bad[n]) die("a page that is not read yet");
	if (sc_busy[n]) { if (!(fl & FAULT_FLAG_RETRY_NOWAIT) || !(fl & FAULT_FLAG_ALLOW_RETRY)) die("waits for a page with the zygote's lock"); return 1; }
	g = &mem[sc[n]]; g->refs++; g->map++; v->vm_mm->rss[MM_SWAPENTS]--; v->vm_mm->rss[MM_ANONPAGES]++; locks++;
	set_pte_at(v->vm_mm, a, p, __pte((unsigned long) sc[n] << PAGE_SHIFT | pgprot_val(v->vm_page_prot))); locks--; nattach++;
	return 0;
}
static pte_t was[NPG];
/* the zygote's own pages go to swap; every few of them a child has read again */
static int swap_out(int in_cache)
{
	struct vm_area_struct *v = zv; int i, n = 2000, cached = 0;
	for (i = 0; i < NPG; i++) {
		pte_t p = zyg.pt[i]; struct page *g; unsigned long a = BASE + i * PAGE_SIZE; while (a >= v->vm_end) v++;
		if (!pte_present(p) || um_direct_pte(p) || pte_pfn(p) == 1 || (v->vm_flags & (VM_PFNMAP | VM_SHARED)) || !v->anon_vma) continue;
		g = pfn_to_page(pte_pfn(p)); if (!g->rmap_anon || g->pinned || g->map != 1 || g->refs != 1 || g->head || g->nr > 1 || !rnd(5)) continue;
		if (n >= NSW) die("test: too many"); g->map = g->excl = 0; zyg.rss[MM_ANONPAGES]--; zyg.rss[MM_SWAPENTS]++; locks++; set_pte_at(&zyg, a, PTEP(&zyg, a), SWAP(n)); locks--;
		sc_busy[n] = !rnd(9); sc_bad[n] = !rnd(9);
		if ((int) rnd(10) < in_cache) { sc[n] = g - mem; if (!sc_busy[n] && !sc_bad[n]) cached++; } else folio_put(page_folio(g));
		n++;
	}
	memcpy(was, zyg.pt, sizeof(was)); return cached;
}
static void swap_gone(void) { for (int i = 0; i < NSW; i++) if (sc[i]) { folio_put(page_folio(&mem[sc[i]])); sc[i] = 0; } }
static int run_work(void) { struct delayed_work *w = queued; if (!w) die("nothing is queued"); queued = NULL; jiffies = queued_for; nfault = 0; w->fn(&w->work); if (rlock || locks) die("a lock is left"); return nfault; }
/* each page of the zygote's is what it was, or the one that is in memory; how many of those are not mapped */
static int attached(void)
{
	int i, left = 0;
	for (i = 0; i < NPG; i++) { int n = softleaf_from_pte(was[i]).val; if ((was[i].pte ^ zyg.pt[i].pte) & ~(unsigned long) _PAGE_NEEDSYNC) { if (!n || !sc[n] || (int) pte_pfn(zyg.pt[i]) != sc[n] || pte_write(zyg.pt[i])) die("another page at %d", i); } else if (n && sc[n] && !sc_busy[n] && !sc_bad[n]) left++; }
	return left;
}
static void fork_one(bool sure) { struct mm_struct *m = do_fork(&zyg); if (!m) die("a fork failed"); mm_drop(m); free(m); if (sure != !!queued) die(sure ? "nothing is queued" : "queued, and it should not be"); }
static void attach(void)
{
	int round, n, k;
	for (round = 0; round < 120; round++) {
		int kind = round % 12;
		fail_k = 0; um_fork_copy = 2; zygote_make(); me.mm = &zyg; strcpy(me.comm, "app_process64"); um_fork_copy_exec();
		k = zyg.rss[MM_SWAPENTS]; zyg.rss[MM_SWAPENTS] = 0;
		{ struct mm_struct *m; um_fork_copy_dup(&zyg, m = calloc(1, sizeof(*m))); free(m); zyg.context.zygote->forks = 0; if (queued) die("queued, and nothing is swapped out"); } zyg.rss[MM_SWAPENTS] = k;
		um_fork_copy = 1; learn(); um_fork_copy = 2; if (queued) die("um_fork_copy=1, and it is queued"); jiffies += 10 * HZ;
		null_pmd = kind == 9 ? 4 : 0; n = swap_out(kind == 1 ? 10 : kind == 2 ? 0 : round % 24 == 4 ? 1 : 5); audit(NULL);
		if (kind == 11) { um_fork_copy = 1; fork_one(false); um_fork_copy = 2; }
		fork_one(true); if (queued_for != jiffies + HZ) die("queued for another time"); if (zyg.mm_count != 2) die("the mm may go before the work");
		fork_one(true); jiffies += 6 * HZ; fork_one(true); jiffies -= 6 * HZ; if (zyg.mm_count != 2) die("a reference too many: %d", zyg.mm_count);
		if (kind == 3) { tries_ok = 0; run_work(); if (nfault) die("without the lock"); tries_ok = -1; }
		else if (kind == 4) { writer_at = rnd(round % 24 == 4 ? 4 : n + 1); run_work(); if (writer && !writer_has) die("the fork still waits"); writer = writer_has = 0; writer_at = -1; }
		else if (kind == 5) { stop_at = rnd(n / 3); run_work(); if (um_fork_copy != 1) die("test: not switched off"); stop_at = -1; over = 0; }
		else if (kind == 6) { low = 1; if (run_work()) die("takes the last memory"); low = 0; }
		else if (kind == 10) { low_at = 3; run_work(); low = over = 0; low_at = -1; }
		else if (kind == 7) { zyg.mm_users.c--; gone = 0; mmdrop(&zyg); if (run_work()) die("the zygote is gone"); if (gone) die("ended twice"); goto end; }	/* exit before it */
		else if (kind == 8 && n) { exit_at = rnd(n); gone = 0; mmdrop(&zyg); run_work(); if (!gone || nfault > n + 64) die("the zygote did not go"); exit_at = -1; goto end; }	/* exit in the middle */
		else { run_work(); if (null_pmd ? attached() > n : attached()) die("%d pages are in memory, and not mapped", attached()); if (kind == 2 && nfault) die("reads from swap"); }
		attached(); audit(NULL); um_fork_copy = 2; if (zyg.mm_count != 1) die("the work keeps the mm"); null_pmd = 0;
		/* the next app has them, those of the list as its own */
		um_fork_copy = 2; check_fork(zyg.context.zygote->vpn, true); if (queued) die("more often than every five seconds");
		jiffies += 10 * HZ - 1; fork_one(false); jiffies++; fork_one(zyg.rss[MM_SWAPENTS] > 0); if (queued) { run_work(); if (attached()) die("the second time leaves some"); audit(NULL); }
		k = zyg.mm_count; mm_drop(&zyg); goto out;
end:		if (zyg.mm_count) die("the work keeps the mm"); null_pmd = 0;
		zyg.context.zygote = NULL; mm_drop(&zyg);
out:		swap_gone(); if (kallocs) die("%d allocations are left", kallocs); for (k = 2; k < NP; k++) if (mem[k].refs) die("page %d is left", k);
	}
	if (nattach < 5000) die("test: nothing was attached");
}
/* an app's threads all fault at once */
static void *noter(void *x) { struct mm_struct *m = x; for (int i = 0; i < 3000; i++) um_fork_note_cow(m, BASE + i * PAGE_SIZE); return NULL; }
int main(int argc, char **argv)
{
	int round, i, rounds = argc > 1 ? atoi(argv[1]) : 60;
	for (round = 0; round < rounds; round++) {
		fail_page = fail_charge = fail_copy = fail_small = low = fail_k = 0; max_order = 10; um_fork_copy = round % 9 != 8;
		zygote_make(); audit(NULL);
		me.mm = &zyg; strcpy(me.comm, round % 10 == 5 ? "init" : "app_process64"); fail_k = round % 4 == 3 ? 3 : 0;
		um_fork_copy_exec();
		if (!zyg.context.zygote != (!um_fork_copy || round % 10 == 5) && !fail_k) die("who is a zygote");
		if (!zyg.context.zygote) nwant = 0; else learn();
		for (i = 0; i < 12; i++) {
			bool on = zyg.context.zygote && zyg.context.zygote->vpn, sure = true;
			fail_page = i % 6 == 1 ? 2 : 0; max_order = i % 6 == 2 ? (int) rnd(5) : i == 9 ? -1 : 10; fail_charge = i % 6 == 3 ? 8 : 0; fail_copy = i % 6 == 4 ? 4 : 0; fail_small = i == 2 ? 2 : 0;
			low = i == 6; zyg.mm_users.c = i == 7 ? 2 : 1; um_fork_copy = i == 8 ? 0 : 1;
			if (low || zyg.mm_users.c > 1 || !um_fork_copy) on = false;
			sure = !fail_page && !fail_charge && !fail_copy && max_order >= 0;
			if (fail_copy) for (int j = 2; j < next_mem; j++) mem[j].pinned = 0;	/* a pinned page that is poisoned ends the fork: not ours */
			check_fork(on, sure);
		}
		low = 0; zyg.mm_users.c = 1;
		if (zyg.context.zygote && !zyg.context.zygote->vpn) die("the list is gone");
		mm_drop(&zyg); for (i = 2; i < NP; i++) if (mem[i].refs) die("page %d is left", i); if (kallocs) die("%d allocations are left", kallocs);
	}
	fail_k = 0; strangers(); attach();
	/* the limit, and threads */
	for (round = 0; round < 300; round++) { struct mm_struct m = { }; pthread_t t[4]; struct um_fork_kid *k = kzalloc(sizeof(*k), 0); k->until = jiffies + 9; refcount_set(&k->ref, 1); m.context.fork_kid = k;
	  for (i = 0; i < 4; i++) pthread_create(&t[i], NULL, noter, &m); for (i = 0; i < 4; i++) pthread_join(t[i], NULL);
	  for (i = 0; i < (int) FORK_LIST; i++) if (!k->vpn[i]) die("a hole"); um_fork_copy_free(&m); if (kallocs) die("the record is left"); }
	if (!nearly || !nlists || !nfailed) die("test: nothing was tested: %ld %ld %ld", nearly, nlists, nfailed);
	printf("ok: %d zygotes, %ld lists, %ld forks (%ld failed as they should), %ld pages copied ahead from %ld blocks, %ld back in the zygote\n", rounds, nlists, nforks, nfailed, nearly, blocks, nattach);
	return 0;
}
