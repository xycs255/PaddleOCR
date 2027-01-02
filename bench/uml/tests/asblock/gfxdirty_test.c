// See check-gfxdirty.sh. um_gfas_dirty= (patch 0198): the PTEs of a graphics buffer that is mapped to be written are dirty
// from the start, so the host maps the pages writable at once and no write to them faults.
// Real, cut out by gfxdirty_cut.py: gfas_mmap() and the rest of the driver's blocks, remap_vmalloc_range(), vm_insert_page()
// and insert_page(), UML's PTEs, protection_map, update_pte_range() and pte_host_prot(), the copy of a PTE for fork(), its
// unmapping, and what the page allocator does not want to see on a freed page. Also gfpipe_stats.
// Not real: the page allocator, page tables above the PTEs, the VMA tree, the fault path around "set the bit, map the page".
// Memory is a memfd and guest addresses are real mmap()s with the rights that the kernel's code asks for: a write that
// needs a fault gets SIGSEGV.
//
//   gfxdirty_test cases | fuzz <ms> <seed>
#define _GNU_SOURCE
#define UM_VMALLOC
static void *vmalloc_user(unsigned long n);
static void vfree(void *p);
#include "kern.h"
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <sys/mman.h>
#include <time.h>
#include <ucontext.h>
#include "../direct/none.h"

static void die(const char *f, ...)
{
	va_list a;

	va_start(a, f), printf("FAIL: "), vprintf(f, a), printf("\n"), va_end(a), fflush(stdout), _exit(1);
}
#define OK(c, ...) ((c) ? (void)0 : die(__VA_ARGS__))
static u64 rs = 88172645463325252ull;
static unsigned long rnd(unsigned long n) { rs ^= rs << 13, rs ^= rs >> 7, rs ^= rs << 17; return (rs >> 11) % n; }

typedef unsigned long long phys_t;
typedef int64_t s64;
typedef unsigned long vm_flags_t;
#define likely(x) (x)
#define unlikely(x) (x)
#undef __always_inline
#define __always_inline inline
#define mutex_init(l) pthread_mutex_init(&(l)->m, NULL)
#define INIT_LIST_HEAD(h) ((void)((h)->next = (h)->prev = (h)))
#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *)&(x) = (v))
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096ul
#define PAGE_MASK (~(PAGE_SIZE - 1))
#define PAGE_ALIGNED(x) (!((unsigned long)(x) & (PAGE_SIZE - 1)))
#define EXPORT_SYMBOL(x) struct mm_struct
#define core_param(...) struct mm_struct
#define check_shl_overflow(a, s, d) (*(d) = (unsigned long)(a) << (s), *(d) >> (s) != (unsigned long)(a))
#define check_add_overflow(a, b, d) __builtin_add_overflow(a, b, d)
#define BUG_ON(x) OK(!(x), "BUG_ON(%s)", #x)
#define WARN_ON_ONCE(x) ({ OK(!(x), "WARN_ON_ONCE(%s)", #x); 0; })
#define min(a, b) ((a) < (b) ? (a) : (b))
#define cmpxchg(p, o, n) __sync_val_compare_and_swap(p, o, n)
typedef struct { long c; } atomic_long_t;
#define atomic_long_add(n, a) ((void)((a)->c += (n)))
#define atomic_long_inc(a) atomic_long_add(1, a)
#define atomic64_set(a, n) ((void)((a)->v = (n)))

/* ---- PTEs */
typedef struct { unsigned long pte; } pte_t;
typedef struct { unsigned long pgprot; } pgprot_t;
#define pte_val(x) ((x).pte)
#define __pte(x) ((pte_t){ x })
#define pgprot_val(x) ((x).pgprot)
#define __pgprot(x) ((pgprot_t){ x })
#define pte_get_bits(p, b) ((p).pte & (b))
#define pte_set_bits(p, b) ((p).pte |= (b))
#define pte_clear_bits(p, b) ((p).pte &= ~(b))
#define pte_copy(t, f) ((t).pte = (f).pte)
#define pte_is_zero(p) (!((p).pte & ~_PAGE_NEEDSYNC))
#define pte_set_val(p, phys, prot) ((p).pte = (phys) | pgprot_val(prot))
#define pfn_to_phys(pfn) ((unsigned long)(pfn) << PAGE_SHIFT)
#define pte_pfn(p) (pte_val(p) >> PAGE_SHIFT)
#define ptep_get(p) READ_ONCE(*(p))
#define PMD_SIZE (1ul << 21)

#define NMM 4
#define NT 3			/* tables of 512 PTEs */
#define NPG (NT * 512)
#define GAP 8			/* the first pages of an mm stay free, so mappings lie across tables */
struct vm_operations_struct;
struct vm_area_struct {
	struct mm_struct *vm_mm;
	unsigned long vm_start, vm_end, vm_flags, vm_pgoff;
	pgprot_t vm_page_prot;
	int bl;			/* which of the test's blocks, -1: free */
};
struct mm_id { int i; };
#define NV 24
static struct mm_struct {
	struct { struct mm_id id; int sync_fine; } context;
	char *base;		/* guest address 0 of it, in this process */
	pte_t pt[NPG];
	unsigned long from, to;	/* to sync */
	struct { long pfn; int prot; } host[NPG];	/* what is mapped there now */
	long rss;
	int alive;
	struct vm_area_struct v[NV];
} mms[NMM], init_mm, *smm;
#define VA(mm, page) ((unsigned long)(mm)->base + (page) * PAGE_SIZE)
#define PG(mm, a) (((a) - (unsigned long)(mm)->base) >> PAGE_SHIFT)
static void um_tlb_mark_cleared(struct mm_struct *mm, unsigned long addr);
#include "pgt.inc"
void um_tlb_mark_sync(struct mm_struct *mm, unsigned long start, unsigned long end)
{
	if (!mm->to || start < mm->from) mm->from = start;
	if (end > mm->to) mm->to = end;
}
static void um_tlb_mark_cleared(struct mm_struct *mm, unsigned long addr) { um_tlb_mark_sync(mm, addr, addr + PAGE_SIZE); }

#define VM_NONE 0ul
#define VM_READ 1ul
#define VM_WRITE 2ul
#define VM_EXEC 4ul
#define VM_SHARED 8ul
#define VM_MAYWRITE 0x20ul
#define VM_PFNMAP 0x400ul
#define VM_DONTEXPAND 0x40000ul
#define VM_DONTDUMP 0x04000000ul
#define VM_MIXEDMAP 0x10000000ul
#include "prot.inc"

/* ---- pages */
#define CONFIG_MMU 1
#define __PG_MLOCKED (1ul << PG_mlocked)
#define LRU_GEN_MASK 0
#include "flags.inc"
#define NP 16384
#define PFN0 16			/* so that no pfn is 0 */
struct page { unsigned long flags; int refs, maps; };
struct folio { struct page page; };
struct address_space;
static struct page pages[NP];
static int memfd, nfree = NP, fail_at;	/* fail_at: the n-th page table lock from now is not to be had */
static char *lin;
#define page_folio(p) ((struct folio *)(p))
#define page_to_pfn(p) ((unsigned long)((p) - pages) + PFN0)
#define pfn_to_page(n) (&pages[(n) - PFN0])
#define mk_pte(p, prot) pfn_pte(page_to_pfn(p), prot)
#define is_zero_folio(f) false
#define is_zero_pfn(n) false
#define vm_mixed_zeropage_allowed(v) (die("the zero page"), false)
#define pte_mkspecial(p) (die("a special PTE"), p)
#define folio_test_anon(f) false
#define page_has_type(p) false
#define folio_test_dirty(f) ((f)->page.flags >> PG_dirty & 1)
#define folio_test_set_dirty(f) ({ int d_ = folio_test_dirty(f); (f)->page.flags |= 1ul << PG_dirty; d_; })
#define folio_mark_dirty(f) noop_dirty_folio(NULL, f)	/* folio_mark_dirty() of a page without a mapping */
#define folio_ref_count(f) ((f)->page.refs)
#define folio_get(f) ((void)(OK((f)->page.refs > 0, "a reference to a free page"), (f)->page.refs++))
#define folio_add_file_rmap_pte(f, p, v) ((void)(p)->maps++)
#define folio_remove_rmap_ptes(f, p, n, v) ((void)((p)->maps -= (n)))
#define folio_mapcount(f) ((f)->page.maps)
#define print_bad_pte(...) die("a bad PTE")
#define flush_dcache_folio(f) ((void)0)
#define folio_mark_accessed(f) ((void)0)
#define vma_has_recency(v) true
#define mm_counter_file(f) 0
#define mm_counter(f) 0
#define MM_ANONPAGES 1
#define inc_mm_counter(mm, i) ((void)(mm)->rss++)
#define maybe_mkwrite(p, v) ((v)->vm_flags & VM_WRITE ? pte_mkwrite_novma(p) : (p))
#define ptep_set_access_flags(...) (die("ptep_set_access_flags"), 0)
#define update_mmu_cache(...) ((void)0)
#define set_pte_at(mm, a, p, v) set_ptes(mm, a, p, v, 1)
#define vm_flags_set(v, f) ((void)((v)->vm_flags |= (f)))
#define mmap_read_trylock(mm) 0	/* it is held for writing */
#define spinlock_t int
#define get_locked_pte(mm, a, l) ((void)(l), fail_at && !--fail_at ? NULL : &(mm)->pt[PG(mm, a)])
#define pte_unmap_unlock(p, l) ((void)(l))
#define is_cow_mapping(f) (((f) & (VM_SHARED | VM_MAYWRITE)) == VM_MAYWRITE)
#define userfaultfd_wp(v) false
#define userfaultfd_pte_wp(v, p) false
#define zap_install_uffd_wp_if_needed(...) false
#define pte_clear_uffd_wp(p) (p)
static void wrprotect_ptes(struct mm_struct *mm, unsigned long a, pte_t *p, int n) { while (n--) set_ptes(mm, a, p, pte_wrprotect(*p), 1), a += PAGE_SIZE, p++; }
static void put_page(struct page *p)
{
	OK(p->refs > 0, "a page is given back twice");
	if (--p->refs) return;
	OK(!p->maps, "a page is freed and still mapped");
	OK(!(p->flags & PAGE_FLAGS_CHECK_AT_FREE), "Bad page state: flags %lx", p->flags);
	p->flags = 0;		/* PAGE_FLAGS_CHECK_AT_PREP */
	for (int m = 0; m < NMM; m++) for (int i = 0; i < NPG; i++)
		OK(mms[m].host[i].pfn != (long)page_to_pfn(p), "a page is freed and the host still has it at page %d of mm %d", i, m);
	memset(lin + (p - pages) * PAGE_SIZE, 0x5a, PAGE_SIZE);
	nfree++;
}

/* ---- vmalloc: addresses in a row, pages from anywhere */
#define VMP 65536u		/* 256 MB, round and round */
struct vm_struct { void *addr; unsigned long size, flags; };
#define VM_USERMAP 8
#define VM_DMA_COHERENT 16
#define NA 64
static struct vm_struct areas[NA];
static char *vmem;
static long vpfn[VMP];
#define get_vm_area_size(a) ((a)->size)
static struct vm_struct *find_vm_area(const void *k)
{
	for (int i = 0; i < NA; i++) if (areas[i].addr == k) return &areas[i];
	return NULL;
}
static struct page *vmalloc_to_page(const void *k) { long n = vpfn[((char *)k - vmem) / PAGE_SIZE]; OK(n, "no page at that vmalloc address"); return pfn_to_page(n); }
static int scatter = 1;
static void *vmalloc_user(unsigned long n)
{
	static unsigned next, at;
	unsigned c = PAGE_ALIGN(n) / PAGE_SIZE, i;
	struct vm_struct *a = NULL;

	for (i = 0; i < NA; i++) if (!areas[i].addr) a = &areas[i];
	if (next + c + 1 > VMP) next = 0;
	for (i = 0; i < c; i++) if (vpfn[next + i]) { next += i + 1, i = -1; if (next + c + 1 > VMP) next = 0; }
	if (!a || (int)c > nfree) return NULL;
	*a = (struct vm_struct){ vmem + next * PAGE_SIZE, c * PAGE_SIZE, VM_USERMAP };
	for (i = 0; i < c; i++) {
		if (scatter && rnd(4)) at = rnd(NP);
		for (; pages[at % NP].refs; at++);
		pages[at % NP] = (struct page){ .refs = 1 };
		vpfn[next + i] = page_to_pfn(&pages[at % NP]);
		memset(lin + (at % NP) * PAGE_SIZE, 0, PAGE_SIZE);
		if (mmap(vmem + (next + i) * PAGE_SIZE, PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, memfd, (off_t)vpfn[next + i] * PAGE_SIZE) == MAP_FAILED) die("mmap");
	}
	nfree -= c, next += c + 1;
	return a->addr;
}
static void vfree(void *p)
{
	struct vm_struct *a = find_vm_area(p);
	unsigned v = ((char *)p - vmem) / PAGE_SIZE;

	OK(a, "vfree() of something else");
	mmap(p, a->size, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED | MAP_NORESERVE, -1, 0);
	for (unsigned i = 0; i < a->size / PAGE_SIZE; i++) { struct page *g = pfn_to_page(vpfn[v + i]); vpfn[v + i] = 0; put_page(g); }
	a->addr = NULL;
}

/* ---- unmapping */
struct zap_details;
struct mmu_gather { struct mm_struct *mm; int fullmm, delayed_rmap, n; struct page *p[NPG]; bool delayed[NPG]; };
#define tlb_delay_rmap(t) (((t)->delayed_rmap = 1), true)
#define get_and_clear_full_ptes(mm, a, p, n, full) ((void)(n), ptep_get_and_clear(mm, a, p))
#define clear_full_ptes(...) die("an anonymous page")
#define arch_check_zapped_pte(v, p) ((void)0)
#define tlb_remove_tlb_entries(t, p, n, a) ((void)0)
static bool __tlb_remove_folio_pages(struct mmu_gather *t, struct page *p, unsigned n, bool delay) { (void)n; t->delayed[t->n] = delay; t->p[t->n++] = p; return false; }
#include "mm.inc"

/* ---- gfpipe_stats, into a string */
struct seq_file { char s[4096]; int n; };
struct proc_ops;
#define seq_printf(m, ...) ((void)((m)->n += snprintf((m)->s + (m)->n, sizeof((m)->s) - (m)->n, __VA_ARGS__)))
#define seq_putc(m, c) seq_printf(m, "%c", c)
#define single_open(f, show, x) ((void)(show), 0)
#define gfpipe_user_efaults() 0ul
#define NSEC_PER_USEC 1000ull
static bool gf_nb_wait, gf_rt;
/* the video decoders have a test of their own, ../gfmedia */
static inline void gf_media_stats(struct seq_file *m) { (void)m; }
static inline void gf_media_stats_zero(void) { }
#include "stats.inc"
#include "pipe.inc"

/* ---- the sync, and the host */
#define UM_TLB_BATCH_MAX 32
#define UM_PROT_READ 1
#define UM_PROT_WRITE 2
#define UM_PROT_EXEC 4
static atomic_long_t um_tlb_batched, um_tlb_batched_saved, um_tlb_mmaps, um_tlb_old_mmaps;
static struct { atomic_long_t unmap_saved; } um_lazy;
static struct { struct { struct { unsigned long mmaps, pages; } flt; } thread; } me, *current = &me;
typedef int pmd_t;
#define pte_offset_kernel(p, a) (&smm->pt[PG(smm, a)])
#define cohost_phys_of(m, a, v) (pte_val(v) & PAGE_MASK)
#define direct_run(p, a, e, v) 1
#define phys_mapping(p, o) (*(o) = (p), memfd)
#define lazy_unmaps(o, v) 0
#define none_run(p, a, e, v) 1
#define unmap_run(o, p, a, e, s) 1
#define forget_pte_range(...) die("forget")
#define um_populate_run(...) die("the host is to fill in a buffer")
#define os_prof_clock() 0ull
#define os_prof_ns(t) (t)
#include "tlb.inc"
static unsigned long mmaps, faults;
static int batch = -1;	/* um_tlb_batch */
static int t_mmap(struct mm_id *id, unsigned long a, unsigned long len, int prot, int fd, unsigned long long off)
{
	struct mm_struct *mm = &mms[id->i];

	mmaps++;
	if (mmap((void *)a, len, (prot & 1 ? PROT_READ : 0) | (prot & 2 ? PROT_WRITE : 0), MAP_SHARED | MAP_FIXED, fd, off) == MAP_FAILED) die("mmap");
	for (unsigned long i = 0; i < len / PAGE_SIZE; i++) mm->host[PG(mm, a) + i].pfn = off / PAGE_SIZE + i, mm->host[PG(mm, a) + i].prot = prot;
	return 0;
}
static int t_unmap(struct mm_id *id, unsigned long a, unsigned long len)
{
	struct mm_struct *mm = &mms[id->i];

	mmap((void *)a, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED, -1, 0);
	memset(&mm->host[PG(mm, a)], 0, len / PAGE_SIZE * sizeof(mm->host[0]));
	return 0;
}
static void sync_mm(struct mm_struct *mm)
{
	struct vm_ops ops = { .mm_idp = &mm->context.id, .user = mm, .batch = batch < 0 ? rnd(2) : batch, .keep = 1, .pause = rnd(2) * 64, .pause_ns = 1000, .mmap = t_mmap, .unmap = t_unmap };
	unsigned long a = mm->from, next;

	smm = mm;
	for (; a < mm->to; a = next) {
		next = min(a - (unsigned long)mm->base + PMD_SIZE, mm->to - (unsigned long)mm->base) & ~(PMD_SIZE - 1);
		next = next && (unsigned long)mm->base + next > a ? (unsigned long)mm->base + next : mm->to;
		ops.calls = 0;
		if (update_pte_range(NULL, a, next, &ops) == SYNC_PAUSE) next = ops.resume;
	}
	mm->from = mm->to = 0;
}

/* ---- a guest */
#define NB 12
static struct block {
	u64 offset;
	int f, pages, pg[NP / 8];	/* f: whose, -1: given back, -2: nothing here; pg: its pages */
	u64 val[NP / 8];		/* what the guest has written there */
	int users;
} bl[NB];
static struct gf_as_file *files[2];
static struct file file[2];
static long mirror[3];		/* what the counters must say */

static struct vm_area_struct *vma_of(struct mm_struct *mm, unsigned long a)
{
	for (int i = 0; i < NV; i++) if (mm->v[i].bl >= 0 && a >= mm->v[i].vm_start && a < mm->v[i].vm_end) return &mm->v[i];
	return NULL;
}
static void check(void)
{
	static int refs[NP];

	memset(refs, 0, sizeof(refs));
	for (int m = 0; m < NMM; m++) {
		struct mm_struct *mm = &mms[m];
		long n = 0;

		for (int i = 0; i < NPG; i++) {
			pte_t p = mm->pt[i];
			struct vm_area_struct *v;

			if (mm->host[i].pfn && !pte_needsync(p))
				OK(pte_present(p) && mm->host[i].pfn == (long)pte_pfn(p) && !(mm->host[i].prot & ~pte_host_prot(p)), "mm %d page %d: the host allows more (%d) than its PTE %lx", m, i, mm->host[i].prot, pte_val(p));
			if (!pte_present(p)) continue;
			v = vma_of(mm, VA(mm, i));
			OK(v, "mm %d page %d: a PTE outside of a mapping", m, i);
			OK(!pte_write(p) || (v->vm_flags & (VM_SHARED | VM_WRITE)) == (VM_SHARED | VM_WRITE), "mm %d page %d: writable, the mapping (%lx) is not", m, i, v->vm_flags);
			OK((int)pte_pfn(p) - PFN0 == bl[v->bl].pg[v->vm_pgoff - (bl[v->bl].offset >> PAGE_SHIFT) + ((VA(mm, i) - v->vm_start) >> PAGE_SHIFT)], "mm %d page %d: another page", m, i);
			refs[pte_pfn(p) - PFN0]++, n++;
		}
		OK(n == mm->rss, "mm %d: rss %ld, %ld pages", m, mm->rss, n);
	}
	for (int i = 0; i < NP; i++) OK(pages[i].maps == refs[i], "page %d: mapped %d times, counted %d", i, refs[i], pages[i].maps);
	for (int b = 0; b < NB; b++) for (int i = 0; bl[b].f >= 0 && i < bl[b].pages; i++) refs[bl[b].pg[i]]++;
	for (int i = 0; i < NP; i++) OK(pages[i].refs == refs[i], "page %d: %d references, counted %d", i, refs[i], pages[i].refs);
	long c[3];
	um_gfas_counts(c);
	OK(!memcmp(c, mirror, sizeof(c)), "counters %ld %ld %ld, not %ld %ld %ld", c[0], c[1], c[2], mirror[0], mirror[1], mirror[2]);
}

/* an access that faults */
static struct { bool on, write; sigjmp_buf no; } acc;
static void segv(int s, siginfo_t *si, void *x)
{
	unsigned long a = (unsigned long)si->si_addr;
	struct vm_area_struct *v = NULL;
	struct mm_struct *mm = NULL;
	pte_t *p, n;

	(void)s, (void)x;
	for (int m = 0; m < NMM; m++) if (a - (unsigned long)mms[m].base < NPG * PAGE_SIZE) mm = &mms[m];
	if (!mm || !acc.on) die("a fault at %lx that nobody asked for", a);
	v = vma_of(mm, a);
	p = &mm->pt[PG(mm, a)];
	/* what the VMA allows; the first write to a private page makes a copy, which is not done here */
	if (!v || !(v->vm_flags & (acc.write ? VM_WRITE : VM_READ | VM_WRITE)) || (acc.write && !(v->vm_flags & VM_SHARED))) siglongjmp(acc.no, 1);
	OK(pte_present(*p) && (!acc.write || pte_write(*p)), "a fault at a PTE of %lx", pte_val(*p));
	faults++;
	n = pte_mkuptodate(pte_mkyoung(*p));
	if (acc.write) n = pte_mkdirty(n);
	OK(!pte_needsync(*p), "back in the guest without a sync");
	OK(mm->host[PG(mm, a)].prot != pte_host_prot(n) || !mm->host[PG(mm, a)].pfn, "a fault for nothing, PTE %lx", pte_val(*p));
	*p = n;
	t_mmap(&mm->context.id, a & PAGE_MASK, PAGE_SIZE, pte_host_prot(n), memfd, pte_val(n) & PAGE_MASK);
}
/* the first and last word of a page; false: not allowed */
static bool poke(struct mm_struct *mm, unsigned long page, bool write, u64 *v)
{
	volatile u64 *w = (u64 *)VA(mm, page);

	acc.write = write, acc.on = true;
	if (sigsetjmp(acc.no, 1)) return acc.on = false;
	if (write) w[0] = *v, w[511] = *v;
	else { *v = w[0]; if (w[511] != *v) die("half a page"); }
	acc.on = false;
	return true;
}
static int alloc(int f, u64 size)
{
	struct goldfish_address_space_allocate_block r = { .size = size };
	struct gf_as_block *b;
	int i;

	for (i = 0; i < NB && !(bl[i].f == -2 || (bl[i].f == -1 && !bl[i].users)); i++);
	if (i == NB || (int)(PAGE_ALIGN(size) >> PAGE_SHIFT) > nfree - 8) return -1;
	OK(!gfas_allocate(files[f], &r), "no block");
	bl[i] = (struct block){ .offset = r.offset, .f = f, .pages = PAGE_ALIGN(size) >> PAGE_SHIFT };
	list_for_each_entry(b, &files[f]->blocks, link) if (b->offset == r.offset)
		for (int k = 0; k < bl[i].pages; k++) bl[i].pg[k] = vmalloc_to_page(b->vaddr + k * PAGE_SIZE) - pages;
	return i;
}
static void dealloc(int b) { OK(!gfas_deallocate(files[bl[b].f], &bl[b].offset), "dealloc"); bl[b].f = -1; }
/* the kernel's own view of it, which GFPIPE_FETCH and GFPIPE_BLOCK use */
static u64 *kernel_at(int b, int page)
{
	struct gf_as_block *k;

	list_for_each_entry(k, &files[bl[b].f]->blocks, link) if (k->offset == bl[b].offset) return k->vaddr + page * PAGE_SIZE;
	die("no such block");
	return NULL;
}
static struct mmu_gather tlb;
static void zap(struct mm_struct *mm, struct vm_area_struct *v, unsigned long from, unsigned long to)
{
	bool flush = false, brk = false, skip = false;
	int rss[2] = { };

	tlb = (struct mmu_gather){ .mm = mm };
	for (unsigned long a = from; a < to; a += PAGE_SIZE) {
		pte_t *p = &mm->pt[PG(mm, a)], pte = *p;
		struct page *g;

		if (!pte_present(pte)) continue;
		g = pfn_to_page(pte_pfn(pte));
		zap_present_folio_ptes(&tlb, v, page_folio(g), g, p, pte, 1, a, NULL, rss, &flush, &brk, &skip);
	}
	mm->rss += rss[0];
	sync_mm(mm);		/* the flush, before a page goes */
	for (int i = 0; i < tlb.n; i++) if (tlb.delayed[i]) folio_remove_rmap_ptes(0, tlb.p[i], 1, v);
	for (int i = 0; i < tlb.n; i++) put_page(tlb.p[i]);
}
/* mmap(): pages of block b from its page first on; NULL: an error, in *err */
static struct vm_area_struct *map(struct mm_struct *mm, int f, int b, long first, unsigned long n, unsigned long flags, int *err)
{
	bool rw = (flags & (VM_SHARED | VM_WRITE)) == (VM_SHARED | VM_WRITE), d = rw && um_gfas_dirty;
	unsigned long at = GAP + rnd(NPG - GAP - n + 1), i;
	struct vm_area_struct *v = NULL;
	pgprot_t prot = protection_map[flags & 15];
	u64 pgoff = (bl[b].offset >> PAGE_SHIFT) + first;

	/* what is behind the end of a block is the beginning of the next one, which may be ours as well */
	for (b = 0; b < NB && !(bl[b].f == f && pgoff >= bl[b].offset >> PAGE_SHIFT && pgoff + n <= (bl[b].offset >> PAGE_SHIFT) + bl[b].pages); b++);
	for (int t = 0; t < 40; t++, at = GAP + rnd(NPG - GAP - n + 1)) {
		for (i = 0; i < n && !vma_of(mm, VA(mm, at + i)); i++);
		if (i == n) break;
	}
	for (i = 0; i < n; i++) if (vma_of(mm, VA(mm, at + i))) return *err = 1, NULL;
	for (int k = 0; k < NV; k++) if (mm->v[k].bl < 0) v = &mm->v[k];
	if (!v) return *err = 1, NULL;
	*v = (struct vm_area_struct){ .vm_mm = mm, .vm_start = VA(mm, at), .vm_end = VA(mm, at + n), .vm_flags = flags, .vm_page_prot = prot, .vm_pgoff = pgoff, .bl = b };
	*err = gfas_mmap(&file[f], v);
	OK(pgprot_val(v->vm_page_prot) == pgprot_val(prot), "vm_page_prot is %lx after mmap(), was %lx (%d)", pgprot_val(v->vm_page_prot), pgprot_val(prot), *err);
	fail_at = 0;
	if (b == NB) OK(*err == -ENXIO, "a mapping that is in no block: %d", *err);
	if (*err) {
		zap(mm, v, v->vm_start, v->vm_end);
		v->bl = -1;
		return NULL;
	}
	bl[b].users++;
	mirror[0] += rw, mirror[1] += rw * n, mirror[2] += d * n;
	for (i = 0; i < n; i++) {
		pte_t p = mm->pt[at + i];

		OK(pte_present(p) && pte_young(p) && !!pte_write(p) == rw && !!pte_dirty(p) == d && pte_needsync(p), "page %lu of a mapping %lx, um_gfas_dirty=%d: PTE %lx", i, flags, um_gfas_dirty, pte_val(p));
		OK(!!(pte_host_prot(p) & UM_PROT_WRITE) == d, "page %lu: rights in the host %d", i, pte_host_prot(p));
	}
	return v;
}
static void unmap(struct mm_struct *mm, struct vm_area_struct *v, unsigned long from)
{
	zap(mm, v, from, v->vm_end);
	v->vm_end = from;
	if (from == v->vm_start) bl[v->bl].users--, v->bl = -1;
}
static void fork_mm(struct mm_struct *mm, struct mm_struct *kid)
{
	for (int k = 0; k < NV; k++) {
		struct vm_area_struct *v = &mm->v[k], *w = &kid->v[k];

		if (v->bl < 0) continue;
		*w = *v, w->vm_mm = kid;
		w->vm_start = VA(kid, PG(mm, v->vm_start)), w->vm_end = VA(kid, PG(mm, v->vm_end));
		bl[v->bl].users++;
		for (unsigned long i = PG(mm, v->vm_start); i < PG(mm, v->vm_end); i++) {
			struct page *g = pfn_to_page(pte_pfn(mm->pt[i]));

			if (!pte_present(mm->pt[i])) continue;
			folio_get(page_folio(g)), g->maps++, kid->rss++;
			__copy_present_ptes(w, v, &kid->pt[i], &mm->pt[i], mm->pt[i], VA(kid, i), 1);
			OK(!(v->vm_flags & VM_SHARED) || !pte_dirty(kid->pt[i]), "a child begins with a dirty page");
		}
	}
	kid->alive = 1;
	sync_mm(mm), sync_mm(kid);
}
static void exit_mm(struct mm_struct *mm) { for (int k = 0; k < NV; k++) if (mm->v[k].bl >= 0) unmap(mm, &mm->v[k], mm->v[k].vm_start); mm->alive = 0; }
static void protect(struct mm_struct *mm, struct vm_area_struct *v, unsigned long bits)
{
	v->vm_flags = (v->vm_flags & ~(VM_READ | VM_WRITE)) | bits;
	v->vm_page_prot = protection_map[v->vm_flags & 15];
	for (unsigned long a = v->vm_start; a < v->vm_end; a += PAGE_SIZE) {
		pte_t *p = &mm->pt[PG(mm, a)];

		if (pte_present(*p)) set_ptes(mm, a, p, pte_modify(*p, v->vm_page_prot), 1);
	}
	sync_mm(mm);
}
static void init(void)
{
	struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO | SA_NODEFER };

	memfd = memfd_create("phys", 0);
	if (ftruncate(memfd, (NP + PFN0) * PAGE_SIZE)) abort();
	lin = mmap(NULL, NP * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memfd, PFN0 * PAGE_SIZE);
	vmem = mmap(NULL, VMP * PAGE_SIZE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	for (int m = 0; m < NMM; m++) {
		char *p = mmap(NULL, (NT + 1) * PMD_SIZE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);

		mms[m].base = (char *)(((unsigned long)p + PMD_SIZE - 1) & ~(PMD_SIZE - 1));
		mms[m].context.id.i = m, mms[m].context.sync_fine = 1;
		for (int k = 0; k < NV; k++) mms[m].v[k].bl = -1;
	}
	mms[0].alive = 1;
	for (int b = 0; b < NB; b++) bl[b].f = -2;
	for (int f = 0; f < 2; f++) { gfas_open(NULL, &file[f]); files[f] = file[f].private_data; }
	sigaction(SIGSEGV, &sa, NULL), sigaction(SIGBUS, &sa, NULL);
}
static void finish(void)
{
	for (int m = 0; m < NMM; m++) exit_mm(&mms[m]);
	check();
	for (int f = 0; f < 2; f++) OK(!gfas_release(NULL, &file[f]), "release");
	OK(gf_as_all.next == &gf_as_all, "a block stays");
	OK(nfree == NP, "%d pages are lost", NP - nfree);
	for (int i = 0; i < NP; i++) OK(!pages[i].refs && !pages[i].maps, "page %d stays", i);
}

#define RW (VM_READ | VM_WRITE | VM_SHARED | VM_MAYWRITE)
#define WO (VM_WRITE | VM_SHARED | VM_MAYWRITE)		/* the graphics HALs: mmap(PROT_WRITE, MAP_SHARED) */
#define RO (VM_READ | VM_SHARED | VM_MAYWRITE)
#define PRIV (VM_READ | VM_WRITE | VM_MAYWRITE)
#define FRAME (1920 * 1080 * 3 / 2)			/* 760 pages */
static bool says(const char *want)
{
	struct seq_file m = { };

	gf_stats_show(&m, NULL);
	return strstr(m.s, want);
}
static void cases(void)
{
	struct mm_struct *mm = &mms[0], *kid = &mms[1];
	struct vm_area_struct *v, *w;
	u64 x = 7, y;
	int b, c, err;

	/* one frame of a software decoder */
	for (int k = 0; k < 8; k++) {
		unsigned long m0 = mmaps, m1, f0 = faults, n, flags = k & 2 ? WO : RW;

		um_gfas_dirty = !(k & 1), scatter = !(k & 4), batch = !scatter;
		b = alloc(0, FRAME), n = bl[b].pages;
		OK(n == 760, "a frame has %lu pages", n);
		OK((v = map(mm, 0, b, 0, n, flags, &err)), "no mapping: %d", err);
		sync_mm(mm), m1 = mmaps - m0;
		for (unsigned long i = 0; i < n; i++) x++, OK(poke(mm, PG(mm, v->vm_start) + i, true, &x) && kernel_at(b, i)[0] == x && kernel_at(b, i)[511] == x, "page %lu", i);
		OK(faults - f0 == (um_gfas_dirty ? 0 : n) && mmaps - m0 == m1 + (um_gfas_dirty ? 0 : n), "%lu faults, %lu mmaps for a frame, um_gfas_dirty=%d", faults - f0, mmaps - m0, um_gfas_dirty);
		OK(m1 <= n, "%lu mmaps to begin with", m1);
		if (flags == WO) printf("a frame, um_gfas_dirty=%d, pages %s: %lu host mmaps, %lu faults\n", um_gfas_dirty, scatter ? "from anywhere" : "in a row", mmaps - m0, faults - f0);
		/* and again: all is there */
		f0 = faults;
		for (unsigned long i = 0; i < n; i++) OK(poke(mm, PG(mm, v->vm_start) + i, true, &x), "page %lu", i);
		OK(faults == f0, "faults the second time");
		check();
		/* half of the time the block goes first: its pages stay until they are unmapped */
		if (k & 1) { int was = nfree; dealloc(b); OK(nfree == was, "pages go that are mapped"); check(); unmap(mm, v, v->vm_start); }
		else { unmap(mm, v, v->vm_start); check(); dealloc(b); }
		OK(nfree == NP, "%d pages are lost", NP - nfree);
		check();
	}
	scatter = 1, batch = -1;

	/* read-only, private: as ever */
	um_gfas_dirty = 1, b = alloc(0, 50 * PAGE_SIZE);
	kernel_at(b, 3)[0] = kernel_at(b, 3)[511] = 33;
	OK((v = map(mm, 0, b, 0, 50, RO, &err)) && (w = map(mm, 0, b, 0, 50, PRIV, &err)), "no mapping: %d", err);
	sync_mm(mm);
	OK(poke(mm, PG(mm, v->vm_start) + 3, false, &y) && y == 33 && poke(mm, PG(mm, w->vm_start) + 3, false, &y) && y == 33, "reads %llu", (unsigned long long)y);
	OK(!poke(mm, PG(mm, v->vm_start) + 3, true, &x), "a write to a read-only mapping");
	OK(!poke(mm, PG(mm, w->vm_start) + 3, true, &x), "a write to a private mapping goes to the buffer");
	OK(kernel_at(b, 3)[0] == 33, "the buffer has changed");
	/* made writable later: a fault for each page, as before */
	y = faults, protect(mm, v, VM_READ | VM_WRITE);
	for (int i = 0; i < 50; i++) OK(poke(mm, PG(mm, v->vm_start) + i, true, &x), "after mprotect()");
	OK(faults - y == 50, "%llu faults after mprotect()", (unsigned long long)(faults - y));
	/* and one that was writable is not once it is made read-only */
	alloc(1, PAGE_SIZE);	/* so that there is nothing for file 0 behind b */
	OK((c = alloc(0, 20 * PAGE_SIZE)) >= 0, "no block");
	v = map(mm, 0, c, 0, 20, WO, &err), sync_mm(mm), protect(mm, v, VM_READ);
	OK(!poke(mm, PG(mm, v->vm_start), true, &x) && poke(mm, PG(mm, v->vm_start), false, &y) && !y, "after mprotect() to read-only");
	check();
	exit_mm(mm), mm->alive = 1;

	/* some way into the block; past its end; another file's; the page tables run out */
	OK((v = map(mm, 0, b, 13, 29, RW, &err)), "no mapping: %d", err);
	sync_mm(mm);
	for (int i = 0; i < 29; i++) x++, OK(poke(mm, PG(mm, v->vm_start) + i, true, &x) && kernel_at(b, 13 + i)[0] == x, "page %d is another one", i);
	OK(!map(mm, 0, b, 13, 38, RW, &err) && err == -ENXIO && !map(mm, 0, b, 0, 51, RW, &err) && err == -ENXIO && !map(mm, 0, b, 50, 1, RW, &err) && err == -ENXIO, "past the end: %d", err);
	OK(!map(mm, 1, b, 0, 50, RW, &err) && err == -ENXIO, "another file's block: %d", err);
	check();
	for (int i = 1; i <= 50; i += 7) { fail_at = i; OK(!map(mm, 0, b, 0, 50, i & 1 ? RW : WO, &err) && err == -ENOMEM, "no page table: %d", err); check(); }

	/* fork(): the child's PTEs are clean and old, both see the same */
	fork_mm(mm, kid), check();
	y = faults;
	OK(poke(kid, PG(mm, v->vm_start) + 5, true, &x) && faults == y + 1 && poke(mm, PG(mm, v->vm_start) + 5, false, &y) && y == x, "the child's write");
	exit_mm(kid), check();
	exit_mm(mm), mm->alive = 1, dealloc(b), dealloc(c);

	/* /proc/gfpipe_stats: since the last write to it; the profile's counters go on */
	char want[200];
	snprintf(want, sizeof(want), "blocks mapped writable: %ld, %ld pages, dirty from the start: %ld\n", mirror[0], mirror[1], mirror[2]);
	OK(mirror[1] > 760 * 8 && mirror[2] < mirror[1] && says(want), "gfpipe_stats does not say: %s", want);
	OK(gf_stats_write(NULL, "0", 1, NULL) == 1 && says("blocks mapped writable: 0, 0 pages, dirty from the start: 0\n"), "gfpipe_stats after a write");
	check();
	b = alloc(1, 5 * PAGE_SIZE), map(mm, 1, b, 0, 3, WO, &err), um_gfas_dirty = 0, map(mm, 1, b, 0, 2, WO, &err);
	OK(says("blocks mapped writable: 2, 5 pages, dirty from the start: 3\n"), "gfpipe_stats");
	check();
}
static void fuzz(int ms, unsigned long seed)
{
	struct timespec t0, t;
	unsigned long steps = 0, maps = 0;

	rs ^= seed * 0x9e3779b97f4a7c15ull;
	clock_gettime(CLOCK_MONOTONIC, &t0);
	do {
		struct mm_struct *mm = &mms[rnd(NMM)];
		struct vm_area_struct *v = &mm->v[rnd(NV)];
		int b = rnd(NB), err;
		unsigned long op = rnd(100);

		steps++;
		if (!mm->alive) mm = &mms[0], v = &mm->v[rnd(NV)];
		if (!mm->alive) mm->alive = 1;
		if (op < 8) alloc(rnd(2), 1 + rnd(rnd(4) ? 40 * PAGE_SIZE : FRAME));
		else if (op < 12) { if (bl[b].f >= 0) dealloc(b); }
		else if (op < 14) um_gfas_dirty = rnd(3);
		else if (op < 34 && bl[b].f >= 0) {
			static const unsigned long flags[] = { RW, WO, WO, RO, PRIV };
			long first = rnd(3) ? 0 : (long)rnd(bl[b].pages + 2);
			unsigned long n = rnd(4) ? bl[b].pages - min(first, bl[b].pages - 1) : 1 + rnd(bl[b].pages + 2);

			if (!rnd(8)) fail_at = 1 + rnd(n);
			if (n <= NPG / 2 && map(mm, rnd(12) ? bl[b].f : !bl[b].f, b, first, n, flags[rnd(5)], &err)) maps++;
			fail_at = 0;
			sync_mm(mm);
		} else if (op < 48) { if (v->bl >= 0) unmap(mm, v, rnd(4) ? v->vm_start : v->vm_start + rnd((v->vm_end - v->vm_start) / PAGE_SIZE) * PAGE_SIZE); }
		else if (op < 50) { if (mm != &mms[0]) exit_mm(mm); }
		else if (op < 52) { for (int m = 1; m < NMM; m++) if (!mms[m].alive) { fork_mm(mm, &mms[m]); break; } }
		else if (op < 55) { if (v->bl >= 0) protect(mm, v, rnd(2) ? VM_READ : VM_READ | VM_WRITE); }
		else if (op < 58) {	/* a flush that takes mappings and leaves no marks */
			unsigned long i = rnd(NPG), n = 1 + rnd(min(64, NPG - i));
			t_unmap(&mm->context.id, VA(mm, i), n * PAGE_SIZE);
		} else if (op < 62 && bl[b].f >= 0) {	/* the host fills in a page: GFPIPE_BLOCK */
			int p = rnd(bl[b].pages);
			kernel_at(b, p)[0] = kernel_at(b, p)[511] = bl[b].val[p] = rnd(1ul << 40);
		} else if (v->bl >= 0) for (int k = 0; k < 30; k++) {
			unsigned long n = rnd((v->vm_end - v->vm_start) / PAGE_SIZE), p = v->vm_pgoff - (bl[v->bl].offset >> PAGE_SHIFT) + n;
			u64 x = rnd(1ul << 40), *val = &bl[v->bl].val[p];

			if (rnd(2)) {
				bool may = (v->vm_flags & (VM_SHARED | VM_WRITE)) == (VM_SHARED | VM_WRITE);
				OK(poke(mm, PG(mm, v->vm_start) + n, true, &x) == may, "a write, the mapping is %lx", v->vm_flags);
				if (may) *val = x;
				if (bl[v->bl].f >= 0) OK(kernel_at(v->bl, p)[0] == *val, "the renderer gets another page");
			} else OK(poke(mm, PG(mm, v->vm_start) + n, false, &x) && x == *val, "reads %llx, not %llx", (unsigned long long)x, (unsigned long long)*val);
		}
		if (!rnd(16)) check();
		clock_gettime(CLOCK_MONOTONIC, &t);
	} while ((t.tv_sec - t0.tv_sec) * 1000 + (t.tv_nsec - t0.tv_nsec) / 1000000 < ms);
	printf("seed %lu: %lu steps, %lu mappings, %ld pages writable, %ld dirty from the start, %lu faults: ok\n", seed, steps, maps, mirror[1], mirror[2], faults);
}
int main(int n, char **a)
{
	init();
	if (n > 3 && !strcmp(a[1], "fuzz")) fuzz(atoi(a[2]), atol(a[3])); else cases();
	finish();
	if (n < 2 || strcmp(a[1], "fuzz")) printf("cases: ok\n");
	return 0;
}
