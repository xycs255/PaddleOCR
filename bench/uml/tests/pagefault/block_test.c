/*
 * 真代码（cut.py 剪出来的）：fault_block.c、fault_stat.c，trap.c 的 handle_page_fault() 和预先填页，
 * tlb.c 的 update_pte_range()，cohost.c 的 cohost_exec_fault()，os-Linux/populate.c。
 * 周围是假的：页分配器、handle_mm_fault()（照 do_anonymous_page()、do_wp_page() 写，挑剔得多）、VMA。
 * 客户机内存是 memfd，客户机地址是真的 mmap()：读写真的发生，权限由宿主说了算。
 *
 *   block_test fuzz <毫秒> <contig> <around> [种子] [calm]
 *       随便做事，每一步都对账；calm：没有别的线程，也不缺内存，拿来的整块就得一页不剩地用掉
 *       每次要页、还页、缺页的时候都可能再来一次不许缺页的（中断）
 *   block_test stream
 *       几个线程轮流各写各的一段：缺页次数和一个线程自己写时一样（um_stream_task=1），关着时和原来一样
 *   block_test bench                                   新进程里连续写、零散写，每页多少 ns、几次 mmap()
 */
#include "mock.h"
#include "pgt_types.h"
#include "os.inc"
struct page; struct mm_struct; struct vm_area_struct;
#include "hdr.inc"

/* ---- 页 */
#define NP 16384
struct page { int refs, order, split; };
struct folio { struct page page; };
static struct page pages[NP];
static char *lin;		/* 线性映射 */
static int memfd, nfree, hiorder, may_fail = 1, quick, scatter;
#define ZERO_PFN 1
#define is_zero_pfn(p) ((p) == ZERO_PFN)
#define page_folio(p) ((struct folio *) (p))
#define page_address(p) ((void *) (lin + ((p) - pages) * PAGE_SIZE))
#define __GFP_RECLAIM 1
#define __GFP_NOWARN 2
#define GFP_HIGHUSER_MOVABLE (4 | __GFP_RECLAIM)
#define user_alloc_needs_zeroing() 1
#define clear_user_highpage(p, a) memset(page_address(p), 0, PAGE_SIZE)
static struct page *alloc_pages(int gfp, unsigned int order)
{
	static unsigned int next = 2;
	unsigned int n = 1U << order, tries, i, p;

	if (order) {
		if (gfp & __GFP_RECLAIM)
			die("a block that may reclaim");
		hiorder++;
		if (may_fail && !rnd(12))
			return NULL;
	}
	for (tries = 0; tries < 2 * NP / n; tries++) {
		p = ((next + n - 1) & ~(n - 1)) % NP;
		next = p + n;
		for (i = 0; i < n && p + i >= 2 && !pages[p + i].refs; i++)
			;
		if (i < n)
			continue;
		pages[p].refs = 1;
		pages[p].order = order;
		if (!quick)
			memset(lin + p * PAGE_SIZE, 0x5a, n * PAGE_SIZE);	/* 别人留下的 */
		nfree -= n;
		if (scatter || (!order && !quick && !rnd(3)))
			next = 2 + rnd(NP - 2);
		return &pages[p];
	}
	if (!order)
		die("test: no page");
	return NULL;
}
static void split_page(struct page *p, unsigned int order)
{
	if (p->order != (int) order || p->refs != 1)
		die("split_page");
	for (unsigned int i = 0; i < 1U << order; i++)
		p[i].refs = 1, p[i].order = 0;
}
static void nest(void);
static void put(struct page *p)
{
	if (p - pages == ZERO_PFN)
		return;
	if (p->refs < 1 || p->order)
		die("a page is freed twice, or a block was not split");
	if (!--p->refs)
		nfree++;
}
#define __free_page(p) (nest(), put(p), nest())

/* ---- 客户机的 mm：地址连续的 NT 张页表，没有的表也有 */
#define NMM 3
#define NT 3
#define NPG (NT * 512)
#define VM_READ 1UL
#define VM_WRITE 2UL
#define VM_EXEC 4UL
#define VM_SHARED 8UL
enum { ANON, ARMED, FILEP };
#define NV 40
struct vm_area_struct { struct mm_struct *vm_mm; unsigned long vm_start, vm_end, vm_flags; int type; };
struct mm_id { int pid; };
#include "ranges.inc"
static struct mm_struct {
	unsigned long base;
	struct { int cohost; struct mm_id id; unsigned long prefault_next; unsigned int prefault_level;
		 int cohost_home, sync_fine, sync_tlb_lock; struct um_sync_ranges sync_ranges; } context;
	pte_t *pt;			/* 每张表一页，后面跟着一页不许碰的 */
	int table[NT], locked, nv, alive;
	struct vm_area_struct v[NV];
	unsigned char want[NPG];	/* 客户机该看到的 */
	unsigned char mapped[NPG];	/* 上次同步以后这一页在宿主那里：1 读，2 写 */
	unsigned char fresh[NPG];	/* 上次同步以后内核才清零的 */
} mms[NMM], init_mm;
#define SLOT(i) ((i) / 512 * 1024 + (i) % 512)
#define vma_is_anonymous(v) ((v)->type != FILEP)
#define userfaultfd_armed(v) ((v)->type == ARMED)
#define FILE_BYTE 0xf1
static struct task { struct mm_struct *mm; struct { struct um_fault_task flt; } thread; } me, sibling, *current = &me;

/* 页表的层级：上面三级总在，pmd 就是 table[] */
typedef struct { int x; } pgd_t, p4d_t, pud_t, pmd_t;
static pgd_t top;
#define pgd_offset(mm, a) ((void) (mm), &top)
#define p4d_offset(p, a) ((p4d_t *) (p))
#define pud_offset(p, a) ((pud_t *) (p))
#define pmd_offset(p, a) ((pmd_t *) &current->mm->table[((a) - current->mm->base) / PMD_SIZE])
#define pgd_none(x) 0
#define pgd_bad(x) 0
#define p4d_none(x) 0
#define p4d_bad(x) 0
#define pud_none(x) 0
#define pud_bad(x) 0
#define pmd_none(p) (!(p).x)
#define pmd_bad(x) 0
#define pgd_addr_end(a, e) (e)
#define p4d_addr_end(a, e) (e)
#define pud_addr_end(a, e) (e)
#define pmd_addr_end(a, e) min(((a) + PMD_SIZE) & PMD_MASK, e)
#define pte_offset_kernel(p, a) (&current->mm->pt[SLOT(((a) - current->mm->base) >> PAGE_SHIFT)])
#define pte_offset_map(p, a) pte_offset_kernel(p, a)
#define pte_unmap(p) do { } while (0)
#define ptep_get(p) READ_ONCE(*(p))
#define pte_pfn(p) (pte_val(p) >> PAGE_SHIFT)
static pte_t *virt_to_pte(struct mm_struct *mm, unsigned long a)
{
	unsigned long i = (a - mm->base) >> PAGE_SHIFT;

	if (!rcu)
		die("virt_to_pte() without RCU");
	return i < NPG && mm->table[i / 512] ? &mm->pt[SLOT(i)] : NULL;
}
static unsigned long idx(struct mm_struct *mm, unsigned long a) { return (a - mm->base) >> PAGE_SHIFT; }
#define SWAPPED(v) __pte(((unsigned long) (v) << 12) | 0x200)
#define GUARD __pte(0xfff00200UL)

static void set(struct mm_struct *mm, unsigned long i, pte_t v)
{
	mm->table[i / 512] = 1;
	set_pte(&mm->pt[SLOT(i)], v);
}
static struct vm_area_struct *find(struct mm_struct *mm, unsigned long a)
{
	for (int k = 0; k < mm->nv; k++)
		if (a >= mm->v[k].vm_start && a < mm->v[k].vm_end)
			return &mm->v[k];
	return NULL;
}
static void mmap_read_unlock(struct mm_struct *mm)
{
	if (mm->locked-- != 1)
		die("mmap lock");
}

/* ---- 上面这些的操作：也在 handle_mm_fault() 放掉锁的时候来 */
static void zap(struct mm_struct *mm, unsigned long i)
{
	pte_t v = mm->pt[SLOT(i)];

	if (pte_present(v))
		put(&pages[pte_pfn(v)]);
	if (!pte_none(v))
		set(mm, i, __pte(0));
}
static void split(struct mm_struct *mm, unsigned long a)
{
	struct vm_area_struct *v = find(mm, a), *n;

	if (!v || v->vm_start == a)
		return;
	n = &mm->v[mm->nv++];
	*n = *v;
	v->vm_end = n->vm_start = a;
}
static bool room(struct mm_struct *mm) { return mm->nv + 3 < NV; }
/* 起止都在 VMA 数组里换过的，旧指针不能再用：um_block_begin() 记下的也是 */
static void range(struct mm_struct *mm, unsigned long *a, unsigned long *e)
{
	unsigned long i = rnd(NPG), n = 1 + rnd(rnd(4) ? 40 : 700);

	*a = mm->base + i * PAGE_SIZE;
	*e = mm->base + min(i + n, (unsigned long) NPG) * PAGE_SIZE;
}
static void op_munmap(struct mm_struct *mm, unsigned long a, unsigned long e)
{
	split(mm, a);
	split(mm, e);
	for (int k = 0; k < mm->nv; k++)
		if (mm->v[k].vm_start >= a && mm->v[k].vm_end <= e)
			mm->v[k--] = mm->v[--mm->nv];
	for (; a < e; a += PAGE_SIZE)
		zap(mm, idx(mm, a));
}
static void op_mmap(struct mm_struct *mm, unsigned long a, unsigned long e)
{
	unsigned long i;
	int t = rnd(5);

	op_munmap(mm, a, e);
	mm->v[mm->nv++] = (struct vm_area_struct) { mm, a, e, VM_READ | VM_WRITE, t < 3 ? ANON : t == 3 ? ARMED : FILEP };
	for (i = idx(mm, a); i < idx(mm, e); i++)
		mm->want[i] = t == 4 ? FILE_BYTE : 0;
}
static void op_protect(struct mm_struct *mm, unsigned long a, unsigned long e)
{
	unsigned long fl[] = { 0, VM_READ, VM_READ | VM_WRITE }, f = fl[rnd(3)], i;

	split(mm, a);
	split(mm, e);
	for (int k = 0; k < mm->nv; k++)
		if (mm->v[k].vm_start >= a && mm->v[k].vm_end <= e)
			mm->v[k].vm_flags = f;
	for (i = idx(mm, a); i < idx(mm, e); i++) {
		pte_t v = mm->pt[SLOT(i)];

		if (!pte_present(v))
			continue;
		pte_clear_bits(v, _PAGE_RW | _PAGE_PRESENT | _PAGE_PROTNONE);
		pte_set_bits(v, f ? _PAGE_PRESENT : _PAGE_PROTNONE);
		set(mm, i, v);
	}
}
static void op_zap(struct mm_struct *mm, unsigned long a, unsigned long e, int how)
{
	struct vm_area_struct *v;
	pte_t p;

	for (; a < e; a += PAGE_SIZE) {
		unsigned long i = idx(mm, a);

		v = find(mm, a);
		p = mm->pt[SLOT(i)];
		if (!v || v->type == ARMED)
			continue;
		if (how == 0) {			/* MADV_DONTNEED，去掉保护页 */
			zap(mm, i);
			mm->want[i] = v->type == FILEP ? FILE_BYTE : 0;
		} else if (how == 1) {		/* 换出 */
			if (!pte_present(p) || pte_pfn(p) == ZERO_PFN || pages[pte_pfn(p)].refs != 1 || v->type == FILEP)
				continue;
			zap(mm, i);
			set(mm, i, SWAPPED(mm->want[i]));
		} else if (v->type == ANON) {	/* MADV_GUARD_INSTALL */
			zap(mm, i);
			mm->want[i] = 0;
			set(mm, i, GUARD);
		}
	}
}
static void op_fork(struct mm_struct *mm, struct mm_struct *to)
{
	unsigned long i, d = to->base - mm->base;

	op_munmap(to, to->base, to->base + NPG * PAGE_SIZE);
	memcpy(to->v, mm->v, sizeof(mm->v));
	to->nv = mm->nv;
	for (int k = 0; k < to->nv; k++) {
		to->v[k].vm_start += d;
		to->v[k].vm_end += d;
		to->v[k].vm_mm = to;
	}
	memcpy(to->want, mm->want, sizeof(to->want));
	memset(to->table, 0, sizeof(to->table));
	to->context.prefault_next = mm->context.prefault_next + d;
	to->context.prefault_level = mm->context.prefault_level;
	for (i = 0; i < NPG; i++) {
		pte_t v = mm->pt[SLOT(i)];

		to->pt[SLOT(i)] = __pte(_PAGE_NEEDSYNC);
		if (pte_none(v))
			continue;
		if (pte_present(v)) {
			if (pte_pfn(v) != ZERO_PFN)
				pages[pte_pfn(v)].refs++;
			v = pte_wrprotect(v);
			set(mm, i, v);
			v = pte_mkold(v);
		}
		set(to, i, v);
	}
}
static void random_op(struct mm_struct *mm)
{
	unsigned long a, e;

	range(mm, &a, &e);
	if (!room(mm))
		a = mm->base, e = a + NPG * PAGE_SIZE;
	switch (rnd(9)) {
	case 0: op_munmap(mm, a, e); break;
	case 1: case 2: op_mmap(mm, a, e); break;
	case 3: op_protect(mm, a, e); break;
	case 4: case 5: op_zap(mm, a, e, 0); break;
	case 6: op_zap(mm, a, e, 1); break;
	case 7: op_zap(mm, a, min(e, a + 3 * PAGE_SIZE), 2); break;
	}
}

/* ---- mm/memory.c */
typedef unsigned int vm_fault_t;
#define VM_FAULT_OOM 1
#define VM_FAULT_SIGBUS 2
#define VM_FAULT_SIGSEGV 0x40
#define VM_FAULT_RETRY 0x400
#define VM_FAULT_COMPLETED 0x4000
#define VM_FAULT_ERROR (VM_FAULT_OOM | VM_FAULT_SIGBUS | VM_FAULT_SIGSEGV)
#define FAULT_FLAG_WRITE 1
#define FAULT_FLAG_ALLOW_RETRY 4
#define FAULT_FLAG_KILLABLE 0x10
#define FAULT_FLAG_TRIED 0x20
#define FAULT_FLAG_USER 0x40
#define FAULT_FLAG_INTERRUPTIBLE 0x200
#define FAULT_FLAG_DEFAULT (FAULT_FLAG_ALLOW_RETRY | FAULT_FLAG_KILLABLE | FAULT_FLAG_INTERRUPTIBLE)
#undef SEGV_MAPERR
#undef SEGV_ACCERR
#define SEGV_MAPERR 1
#define SEGV_ACCERR 2
static unsigned long fault_at;		/* 客户机自己碰的那一页 */
static int primaries, want_kind[UM_FLT_KINDS], extra;
static struct folio *vma_alloc_folio(int gfp, int order, struct vm_area_struct *v, unsigned long a)
{
	(void) v; (void) a;
	return (struct folio *) alloc_pages(gfp, order);
}
struct folio *vma_alloc_zeroed_movable_folio(struct vm_area_struct *vma, unsigned long vaddr);
static struct page *zeroed(struct vm_area_struct *v, unsigned long a)
{
	struct page *p = &vma_alloc_zeroed_movable_folio(v, a)->page;
	char *m = page_address(p);

	if (p->refs != 1 || p->order)
		die("a new page that is somebody else's too");
	if (!quick && (m[0] || memcmp(m, m + 1, PAGE_SIZE - 1)))
		die("a new page is not empty");
	return p;
}
static enum um_fault_kind kind_of(struct vm_area_struct *v, pte_t p, int w)
{
	if (pte_none(p))
		return v->type == FILEP ? UM_FLT_FILE : w ? UM_FLT_ANON : UM_FLT_ZERO;
	if (!pte_present(p))
		return UM_FLT_SWAP;
	if (!w || pte_write(p))
		return UM_FLT_AGAIN;
	return pte_pfn(p) == ZERO_PFN ? UM_FLT_COWZ : UM_FLT_COW;
}
static vm_fault_t handle_mm_fault(struct vm_area_struct *v, unsigned long a, unsigned int flags, void *regs)
{
	struct mm_struct *mm = v->vm_mm;
	int w = flags & FAULT_FLAG_WRITE, mine;
	unsigned long i;
	struct page *n;
	pte_t p;

	(void) regs;
	a &= PAGE_MASK;
	nest();
	if (mm->locked != 1 || mm != me.mm || rcu)
		die("handle_mm_fault() without the lock, or in RCU");
	if (v < mm->v || v >= mm->v + mm->nv || a < v->vm_start || a >= v->vm_end)
		die("handle_mm_fault() outside of the VMA");
	if (w && !(v->vm_flags & VM_WRITE))
		die("a write fault without the permission");
	i = idx(mm, a);
	p = mm->pt[SLOT(i)];
	mine = a == fault_at;
	if (mine && !(flags & FAULT_FLAG_TRIED) && !primaries++) {
		want_kind[kind_of(v, p, w)]++;
		if (me.thread.flt.kind != kind_of(v, p, w))
			die("kind %d, not %d", me.thread.flt.kind, kind_of(v, p, w));
	}
	if (!mine) {
		extra++;
		if (v->type != ANON)
			die("a page nobody asked for, in a VMA with userfaultfd or a file");
		if (!pte_none(p))
			die("a page nobody asked for, where there is something");
		if (flags & (FAULT_FLAG_ALLOW_RETRY | FAULT_FLAG_TRIED | FAULT_FLAG_KILLABLE | FAULT_FLAG_INTERRUPTIBLE))
			die("a page nobody asked for may drop the lock");
	}
	if (may_fail && (flags & FAULT_FLAG_ALLOW_RETRY) && !(flags & FAULT_FLAG_TRIED) && !rnd(8)) {
		mm->locked--;
		random_op(mm);			/* 别的线程 */
		return VM_FAULT_RETRY;
	}
	if (may_fail && !rnd(60))
		return VM_FAULT_OOM;
	mm->table[i / 512] = 1;
	if (mine && may_fail && !rnd(10)) {	/* 另一个线程，在旁边的一页 */
		unsigned long j = min(i + 1 + rnd(5), NPG - 1UL);
		struct vm_area_struct *u = find(mm, mm->base + j * PAGE_SIZE);

		if (j != i && u && u->type == ANON && (u->vm_flags & VM_WRITE) && pte_none(mm->pt[SLOT(j)])) {
			n = alloc_pages(GFP_HIGHUSER_MOVABLE, 0);
			memset(page_address(n), 0, PAGE_SIZE);
			set(mm, j, __pte((unsigned long) (n - pages) << PAGE_SHIFT | _PAGE_PRESENT | _PAGE_USER |
					 _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY));
			mm->fresh[j] = 1;
		}
	}
	if (pte_none(p)) {
		if (v->type != FILEP && !w) {
			set(mm, i, __pte(ZERO_PFN << PAGE_SHIFT | _PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED));
			return 0;
		}
		n = v->type == FILEP ? &vma_alloc_folio(GFP_HIGHUSER_MOVABLE, 0, v, a)->page : zeroed(v, a);
		if (v->type == FILEP)
			memset(page_address(n), FILE_BYTE, PAGE_SIZE);
		if (may_fail && !rnd(40)) {	/* mem_cgroup_charge() 不让 */
			put(n);
			return VM_FAULT_OOM;
		}
		mm->fresh[i] = 1;
		if (may_fail && !rnd(30) && v->type != FILEP) {	/* 另一个线程先到 */
			struct page *o = alloc_pages(GFP_HIGHUSER_MOVABLE, 0);

			memset(page_address(o), 0, PAGE_SIZE);
			put(n);
			n = o;
		}
	} else if (!pte_present(p)) {
		if (pte_val(p) >> 12 == pte_val(GUARD) >> 12)
			return VM_FAULT_SIGSEGV;
		n = alloc_pages(GFP_HIGHUSER_MOVABLE, 0);
		memset(page_address(n), pte_val(p) >> 12, PAGE_SIZE);
	} else if (w && !pte_write(p)) {
		if (pte_pfn(p) == ZERO_PFN) {
			n = zeroed(v, a);
		} else if (pages[pte_pfn(p)].refs > 1) {
			n = alloc_pages(GFP_HIGHUSER_MOVABLE, 0);
			memcpy(page_address(n), page_address(&pages[pte_pfn(p)]), PAGE_SIZE);
			put(&pages[pte_pfn(p)]);
		} else {
			n = &pages[pte_pfn(p)];
		}
	} else {
		set(mm, i, pte_mkyoung(w ? pte_mkdirty(p) : p));
		return 0;
	}
	set(mm, i, __pte((unsigned long) (n - pages) << PAGE_SHIFT | _PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED |
			 (w ? _PAGE_RW | _PAGE_DIRTY : 0)));
	return 0;
}

/* ---- trap.c 要的 */
struct zone { unsigned long low; };
static struct zone zones[2] = { { 100 }, { 300 } };
static unsigned long free_pages_ = 1000;
#define for_each_populated_zone(z) for (z = zones; z < zones + 2; z++)
#define low_wmark_pages(z) ((z)->low)
#define NR_FREE_PAGES 0
#define global_zone_page_state(i) free_pages_
static int nofault;
#define faulthandler_disabled() nofault
#define fatal_signal_pending(t) 0
static int sig;
#define signal_pending(t) sig
static int ooms;
static void pagefault_out_of_memory(void) { ooms++; }
static struct vm_area_struct *um_lock_mm_and_find_vma(struct mm_struct *mm, unsigned long a, int user)
{
	struct vm_area_struct *v = find(mm, a);

	(void) user;
	if (mm->locked)
		die("locked twice");
	mm->locked = !!v;
	return v;
}
static int syscall_stub_free_slots(struct mm_id *id) { (void) id; return 80; }

/* ---- tlb.c 要的：同步真的映射 */
#define UM_TLB_BATCH_MAX 32
#define UM_PROT_READ 1
#define UM_PROT_WRITE 2
#define UM_PROT_EXEC 4
static atomic_long_t um_tlb_batched, um_tlb_batched_saved, um_tlb_mmaps, um_tlb_old_mmaps;
static struct { atomic_long_t unmap_saved; } um_lazy;
struct vm_ops;
#define cohost_phys_of(m, a, v) (pte_val(v) & PAGE_MASK)
static int phys_mapping(unsigned long p, unsigned long long *o) { *o = p; return memfd; }
#define lazy_unmaps(o, v) 0
#define none_run(p, a, e, v) 1
#define unmap_run(o, p, a, e, s) 1
#define forget_pte_range(...) do { } while (0)
static unsigned long mmaps;
static int t_mmap(struct mm_id *id, unsigned long a, unsigned long len, int prot, int fd, unsigned long long off)
{
	(void) id;
	mmaps++;
	if (mmap((void *) a, len, (prot & 1 ? PROT_READ : 0) | (prot & 2 ? PROT_WRITE : 0), MAP_SHARED | MAP_FIXED, fd, off) == MAP_FAILED)
		die("test: mmap");
	memset(me.mm->mapped + idx(me.mm, a), prot & 3, len / PAGE_SIZE);
	return 0;
}
static int t_unmap(struct mm_id *id, unsigned long a, unsigned long len)
{
	(void) id;
	mmap((void *) a, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED, -1, 0);
	memset(me.mm->mapped + idx(me.mm, a), 0, len / PAGE_SIZE);
	return 0;
}
/* cohost.c 要的 */
static unsigned long long os_prof_clock(void) { return now_ns(); }
#define os_prof_ns(t) ((unsigned long long) (t))
static void os_cohost_fork_steps(struct os_fork_steps *o) { memset(o, 0, sizeof(*o)); }
extern void os_populate(unsigned long, unsigned long);
extern void os_populate_prepare(void);
extern void os_populate_stats(struct os_populate_stats *);
static int cohost_exec_fault_do(unsigned long addr, unsigned long ip, int is_write);
extern int handle_page_fault(unsigned long, unsigned long, int, int, int *);
#include "pop.inc"
/* __um_tlb_sync_locked()、cohost_exec_user_exit() 要的 */
#define guard(kind) (void)
#define smp_store_release(p, v) WRITE_ONCE(*(p), v)
#define smp_load_acquire(p) READ_ONCE(*(p))
#define um_prof_add(k, n) do { } while (0)
#define um_prof_note_max(k, n) do { } while (0)
/* 补丁 0193–0195 的（init_mm 的同步，这里不测）：tests/kvmlog */
#define COHOST_KVM_RUNS 1
#define KVO_SYNC 0
static int cohost_kvm;
#define cohost_prof_kvm(what, t, e, p, c) do { } while (0)
#define os_cohost_is_borrower() 1
#define os_cohost_host_pid() 1
#define cohost_map t_mmap
#define cohost_unmap t_unmap
#define kern_map t_mmap
#define kern_unmap_logged t_unmap
static __typeof__(t_mmap) *const map = t_mmap;
static __typeof__(t_unmap) *const unmap = t_unmap;
#define cohost_drop_mm(mm, ops, ret) (die("the host refused"), ret)
#define sync_mode(mm) do { } while (0)
#define report_enomem() die("no memory")
#define clamp(v, a, b) min(max(v, a), b)
#define kern_sync_map kern_map
#define core_param(...)
static int um_tlb_batch, cohost_lazy, cohost_svc_on;
struct uml_pt_regs;
static const struct cohost_test_ops { void (*user_exit)(void); } *cohost_test_ops;
static void cohost_sync_user(struct mm_struct *mm);
static void interrupt_end(void) { }
/* 同步里只许给刚清零的页填宿主页表：别的可能早被手机换出去了 */
static unsigned long populated;
static void chk_populate(unsigned long a, unsigned long len)
{
	unsigned long i;

	if (a < (unsigned long) lin || a >= (unsigned long) lin + NP * PAGE_SIZE) {
		populated++;
		for (i = idx(me.mm, a); !quick && i < idx(me.mm, a + len); i++)
			if (!me.mm->fresh[i])
				die("the host fills in page %lu, which is of no block", i);
	}
	os_populate(a, len);
}
#define os_populate chk_populate
static struct { atomic_long_t pauses, capped, rooms, room_tables, kern_retries, kern_drops, kern_fails, kfault_drops; } um_sync_stats;
static struct { atomic_long_t young, young_sent, spurious, spurious_sent, unmap, unmap_idle; } um_flush_stats;
#define um_fork_note_cow(m, a) ((void) (a))	/* tests/forkcopy */
#include "kern.inc"
/* __um_tlb_sync() 的循环：锁放开又拿回来 */
static int sync_all(struct mm_struct *mm)
{
	struct sync_run run = { };
	int ret;

	while ((ret = __um_tlb_sync_locked(mm, &run)) == SYNC_PAUSE)
		run.pauses++;
	return ret;
}
#undef os_populate

static int update_range(struct mm_struct *mm, unsigned long a, unsigned long e, struct vm_ops *ops)
{
	unsigned long next;
	int ret = 0;

	/* 停过一次以后（um_sync_break）从一张表的中间接着来 */
	for (; a < e && !ret; a = next) {
		next = (a | (PMD_SIZE - 1)) + 1;
		ret = update_pte_range((pmd_t *) &mm->table[(a - mm->base) / PMD_SIZE], a, next, ops);
	}
	return ret;
}
/* 缺页当中来一次中断，里面读客户机的内存（copy_from_user_nofault()）：不许缺页，外面那一次什么都不能变 */
static void nest(void)
{
	static int in;
	struct um_fault_task was = me.thread.flt;
	int c = 0, err, n = nfree;

	if (quick || in || rnd(4))
		return;
	in = nofault = 1;
	err = handle_page_fault(me.mm->base + rnd(NPG * PAGE_SIZE), 0, rnd(2), 1, &c);
	in = nofault = 0;
	if (err != -EFAULT || c != SEGV_MAPERR || nfree != n || memcmp(&was, &me.thread.flt, sizeof(was)))
		die("a fault that is refused changes the one below it");
}
static void sync_mm(struct mm_struct *mm)
{
	/* 哪里有标记，这里不记：整个看一遍 */
	mm->context.sync_ranges.r[0] = (struct um_sync_range) { mm->base, mm->base + NT * PMD_SIZE };
	mm->context.sync_ranges.nr = 1;
	if (sync_all(mm) || mm->context.sync_ranges.nr)
		die("the sync failed");
	memset(mm->fresh, 0, sizeof(mm->fresh));
}
static void cohost_sync_user(struct mm_struct *mm) { sync_mm(mm); }
/* 别的线程的 mprotect()：早就映射着的一段又要同步 */
static void remark(struct mm_struct *mm)
{
	unsigned long i = rnd(NPG), e = min(i + rnd(200), (unsigned long) NPG);

	for (; i < e; i++)
		if (pte_present(mm->pt[SLOT(i)]))
			set(mm, i, mm->pt[SLOT(i)]);
}
static int code;
static int cohost_exec_fault_do(unsigned long addr, unsigned long ip, int is_write)
{
	int err = handle_page_fault(addr, ip, is_write, 1, &code);

	if (me.mm->locked || rcu)
		die("a lock is left");
	if (me.thread.flt.blk_nr)
		die("a block is left");
	if (!err)
		me.thread.flt.mid = os_prof_clock();
	if (!rnd(4))
		remark(me.mm);
	sync_mm(me.mm);
	return err;
}

/* ---- 对账 */
static const char *step = "";
static void die(const char *fmt, ...)
{
	va_list ap;

	fprintf(stderr, "FAIL (%s): ", step);
	va_start(ap, fmt);
	vfprintf(stderr, fmt, ap);
	fprintf(stderr, "\n");
	_exit(1);
}
static void check(bool all)
{
	static int refs[NP];
	int k, used = 0;
	unsigned long i;

	memset(refs, 0, sizeof(refs));
	for (k = 0; k < NMM; k++) {
		struct mm_struct *mm = &mms[k];

		for (i = 0; i < NPG; i++) {
			pte_t p = mm->pt[SLOT(i)];
			struct vm_area_struct *v;
			char *m;

			if (pte_none(p))
				continue;
			v = find(mm, mm->base + i * PAGE_SIZE);
			if (!v)
				die("a PTE without a VMA");
			if (!pte_present(p))
				continue;
			refs[pte_pfn(p)]++;
			if (pte_write(p) && !(v->vm_flags & VM_WRITE))
				die("a PTE that may be written, the VMA not");
			if (pte_write(p) && pages[pte_pfn(p)].refs != 1)
				die("a shared page may be written");
			m = lin + pte_pfn(p) * PAGE_SIZE;
			if ((unsigned char) m[0] != mm->want[i] || (all && memcmp(m, m + 1, PAGE_SIZE - 1)))
				die("page %lu of mm %d: %02x, not %02x", i, k, (unsigned char) m[0], mm->want[i]);
		}
	}
	for (i = 2; i < NP; i++) {
		if (refs[i] != pages[i].refs)
			die("page %lu: %d PTEs, %d references", i, refs[i], pages[i].refs);
		used += !!refs[i];
	}
	if (used != NP - 2 - nfree)
		die("%d pages used, %d counted", used, NP - 2 - nfree);
}
/* 宿主那里的权限：不会比 PTE 多（同步以后） */
static void check_host(struct mm_struct *mm, unsigned long i)
{
	char c, *a = (char *) mm->base + i * PAGE_SIZE;
	struct iovec l = { &c, 1 }, r = { a, 1 };
	pte_t p = mm->pt[SLOT(i)];
	bool rd = pte_present(p) && pte_read(p) && pte_young(p), wr = rd && pte_write(p) && pte_dirty(p);

	if (pte_needsync(p) && !pte_none(p))
		die("a PTE was not synced");
	if ((process_vm_readv(getpid(), &l, 1, &r, 1, 0) == 1) != rd)
		die("page %lu: the host lets the guest read: %d, the PTE: %d", i, !rd, rd);
	if (rd && (unsigned char) c != mm->want[i])
		die("page %lu: the guest reads %02x, not %02x", i, (unsigned char) c, mm->want[i]);
	if (rd && (process_vm_writev(getpid(), &l, 1, &r, 1, 0) == 1) != wr)
		die("page %lu: the host lets the guest write: %d, the PTE: %d", i, !wr, wr);
}
/* 客户机碰一页；回来时 0：碰到了，1：SIGSEGV，2：再来 */
static int touch(struct mm_struct *mm, unsigned long i, int w, unsigned char val)
{
	unsigned long a = mm->base + i * PAGE_SIZE;
	int tries, err;

	me.mm = mm;
	sync_mm(mm);
	for (tries = 0; tries < 50; tries++) {
		if (mm->mapped[i] & (w ? 2 : 1)) {
			if (w) {
				memset((void *) a, val, PAGE_SIZE);
				mm->want[i] = val;
			} else if (*(unsigned char *) a != mm->want[i]) {
				die("page %lu: read %02x, not %02x", i, *(unsigned char *) a, mm->want[i]);
			}
			return 0;
		}
		fault_at = a;
		primaries = 0;
		sig = may_fail && !rnd(3);
		err = cohost_exec_fault(a + rnd(PAGE_SIZE), 0, w);
		if (me.thread.flt.pop_to)
			die("the next sync still thinks of a block");
		if (err)
			return 1;
	}
	die("no end of faults");
	return 2;
}
static int may(struct mm_struct *mm, unsigned long i, int w)
{
	struct vm_area_struct *v = find(mm, mm->base + i * PAGE_SIZE);

	return v && (v->vm_flags & (w ? VM_WRITE : VM_READ)) && pte_val(mm->pt[SLOT(i)]) >> 12 != pte_val(GUARD) >> 12;
}
/*
 * read() 往客户机的 n 页里写：内核自己缺页（uaccess_fault()，不经过 cohost_exec_fault()），从线性映射写，
 * 回客户机时才同步一次。有时别的线程先替它同步了：那时没有要同步的，直接回去。
 */
static void syscall_write(struct mm_struct *mm, unsigned long i, unsigned long n, unsigned char val)
{
	int tries;

	me.mm = mm;
	sync_mm(mm);
	for (; n-- && i < NPG; i += rnd(8) ? 1 : 1 + rnd(60)) {
		pte_t p;

		if (i >= NPG)
			break;
		for (tries = 0; tries < 100; tries++) {
			p = mm->pt[SLOT(i)];
			if (pte_present(p) && pte_write(p) && pte_dirty(p))
				break;
			fault_at = mm->base + i * PAGE_SIZE;
			primaries = 1;		/* 种类只给客户机的缺页记 */
			sig = 0;
			if (handle_page_fault(fault_at, 0, 1, 1, &code))
				goto out;
			if (me.thread.flt.blk_nr)
				die("a block is left");
		}
		if (tries == 100)
			die("no end of faults in a system call");
		memset(page_address(&pages[pte_pfn(p)]), val, PAGE_SIZE);
		mm->want[i] = val;
	}
out:
	if (!rnd(2))
		remark(mm);
	mm->context.sync_ranges.nr = 1;
	if (!rnd(3)) {
		sibling.mm = mm;
		current = &sibling;
		sync_mm(mm);
		current = &me;
		if (rnd(2)) {
			sync_all(mm);	/* 看的时候还有，拿到锁已经没有了 */
			if (me.thread.flt.pop_to)
				die("a sync with nothing to do leaves the block for the next one");
		}
	}
	cohost_exec_user_exit(NULL);
	if (me.thread.flt.pop_to)
		die("the next sync still thinks of a system call's block");
}
static void on_segv(int s)
{
	(void) s;
	die("SIGSEGV: beyond a page table, or the host has not mapped what the PTE says");
}
static void setup(void)
{
	int k, t;

	signal(SIGSEGV, on_segv);

	memfd = memfd_create("ram", 0);
	if (ftruncate(memfd, NP * PAGE_SIZE))
		die("test: memfd");
	lin = mmap(NULL, NP * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memfd, 0);
	memset(lin + 2 * PAGE_SIZE, 0x5a, (NP - 2) * PAGE_SIZE);
	nfree = NP - 2;
	for (k = 0; k < NMM; k++) {
		mms[k].base = 0x10000000UL + k * 0x10000000UL;
		mms[k].context.cohost = mms[k].context.cohost_home = mms[k].context.sync_fine = 1;
		mms[k].pt = mmap(NULL, NT * 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		for (t = 0; t < NT; t++)
			mprotect((char *) mms[k].pt + t * 8192 + 4096, 4096, PROT_NONE);
		if (mmap((void *) mms[k].base, NPG * PAGE_SIZE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE |
			 MAP_FIXED_NOREPLACE, -1, 0) == MAP_FAILED)
			die("test: addresses");
	}
}
static int fuzz(int ms, int contig, int around)
{
	unsigned long long end = now_ns() + ms * 1000000ULL;
	unsigned long cur[NMM] = { 0 }, n = 0, faults = 0;
	char s[8];
	int k;
	struct seq_file out = { stdout };

	sprintf(s, "%d", contig);
	um_anon_contig_param.ops->set(s, &um_anon_contig_param);
	sprintf(s, "%d", around);
	um_anon_around_param.ops->set(s, &um_anon_around_param);
	block_init();
	op_mmap(&mms[0], mms[0].base, mms[0].base + NPG * PAGE_SIZE);
	while (now_ns() < end) {
		struct mm_struct *mm = &mms[k = rnd(NMM)];
		unsigned long i, j;
		int w, r;

		um_tlb_batch = !rnd(3);
		um_stream_task = !rnd(2);
		free_pages_ = rnd(3) ? 1000 : 399;
		switch (rnd(12)) {
		case 0:
			step = "op";
			me.mm = mm;
			random_op(mm);
			break;
		case 1:
			if (rnd(4))
				break;
			step = "fork";
			me.mm = &mms[(k + 1) % NMM];
			op_fork(mm, me.mm);
			break;
		case 2:
			step = "system call";
			i = rnd(3) ? cur[k] : rnd(NPG);
			syscall_write(mm, i, 1 + rnd(80), 1 + rnd(200));
			for (j = 0; j < 20; j++)
				check_host(mm, min(i + rnd(100), NPG - 1UL));
			break;
		default:
			step = "touch";
			for (j = 1 + rnd(20); j; j--) {
				w = !!rnd(4);
				if (rnd(6))
					i = cur[k] = (cur[k] + 1) % NPG;	/* 一路写过去 */
				else
					i = cur[k] = rnd(NPG);
				r = touch(mm, i, w, 1 + rnd(200));
				faults++;
				/* 换过 VMA 以后（重试时）才知道该不该 */
				if (r == 1 && may(mm, i, w))
					die("SIGSEGV where the guest may");
				if (!r && !may(mm, i, w))
					die("the guest could where it may not");
				check_host(mm, i);
				check_host(mm, min(i + rnd(33), NPG - 1UL));
				check_host(mm, i - min(i, rnd(17)));
			}
		}
		check(!(n++ & 63));
	}
	for (k = 0; k < NMM; k++)
		op_munmap(&mms[k], mms[k].base, mms[k].base + NPG * PAGE_SIZE);
	check(true);
	if (nfree != NP - 2)
		die("%d pages lost", NP - 2 - nfree);
	if (!may_fail && atomic_long_read(&blk_unused))
		die("%ld pages taken for nothing", atomic_long_read(&blk_unused));
	if (contig > 0 ? !populated : around < 2 && populated)
		die("switches %d %d: %lu runs filled in", contig, around, populated);
	/* 开关都关着：一整块都不许要 */
	if (contig <= 0 && around < 2 ? hiorder : !atomic_long_read(&blk_pages))
		die("switches %d %d, %d blocks asked for", contig, around, hiorder);
	for (k = 0; k < UM_FLT_KINDS; k++)
		if (k != UM_FLT_BAD && atomic_long_read(&flt_cnt[k].n) != want_kind[k])
			die("fault_%s: %ld, not %d", flt_name[k], atomic_long_read(&flt_cnt[k].n), want_kind[k]);
	printf("ok: contig %d around %d: %lu rounds, %lu touches, %d pages added, %lu runs filled in, %d out of memory\n", contig, around, n, faults, extra, populated, ooms);
	um_block_show(&out, "  ");
	if (getenv("SHOW"))
		um_fault_stat_show(&out, "  ");
	return 0;
}
/* 线程 0…nt-1 轮流写自己的一段，每段 len 页；一共缺了几次页 */
#define STREAM_LEN 160
static int streams(int nt, int task, int cohost, int contig, int free)
{
	struct mm_struct *mm = &mms[0];
	struct um_fault_task flt[8] = { };	/* 新线程：INIT_THREAD */
	unsigned long i, n = 0;
	int t;

	um_stream_task = task;
	um_anon_contig = contig;
	free_pages_ = free;
	mm->context.cohost = cohost;
	mm->context.prefault_next = mm->context.prefault_level = 0;
	me.mm = mm;
	op_mmap(mm, mm->base, mm->base + NPG * PAGE_SIZE);
	mm->v[0].type = ANON;
	for (i = 0; i < STREAM_LEN; i++)
		for (t = 0; t < nt; t++) {
			unsigned long k = t * (STREAM_LEN + 20) + i;
			pte_t p = mm->pt[SLOT(k)];

			if (pte_present(p) && pte_write(p))
				continue;
			me.thread.flt = flt[t];
			fault_at = mm->base + k * PAGE_SIZE;
			primaries = 1;
			if (handle_page_fault(fault_at, 0, 1, 1, &code))
				die("a fault failed");
			me.thread.flt.pop_to = 0;
			flt[t] = me.thread.flt;
			n++;
		}
	op_munmap(mm, mm->base, mm->base + NPG * PAGE_SIZE);
	mm->context.cohost = 1;
	return n;
}
static void stream(void)
{
	int c, one, low, n;

	may_fail = 0;
	step = "stream";
	block_init();
	for (c = 0; c < 2; c++) {
		one = streams(1, 0, 1, c, 1000);
		if (one > 12)
			die("one thread alone: %d faults", one);
		if ((n = streams(1, 1, 1, c, 1000)) != one)
			die("one thread alone, the switch on: %d faults, not %d", n, one);
		/* 一块不跨页表：谁的一段正好跨着，多一次 */
		if ((n = streams(4, 1, 1, c, 1000)) < 4 * one || n > 4 * one + 4)
			die("four threads, the switch on: %d faults, not 4 x %d", n, one);
		if ((n = streams(4, 0, 1, c, 1000)) != 4 * STREAM_LEN)
			die("four threads, the switch off: %d faults, not one for each page", n);
		if ((n = streams(4, 1, 0, c, 1000)) != 4 * STREAM_LEN)
			die("four threads, not co-hosted: %d faults, not one for each page", n);
		/* 空闲内存少：每次最多多给 4 页；关着时不管 */
		low = streams(4, 1, 1, c, 399);
		if (low < 4 * (STREAM_LEN / 5) || low > 4 * (STREAM_LEN / 4 + 2))
			die("little memory: %d faults", low);
		if ((n = streams(4, 1, 1, c, 400)) < 4 * one || n > 4 * one + 4)
			die("enough memory: %d faults", n);
		if ((n = streams(1, 0, 1, c, 399)) != one)
			die("little memory, the switch off: %d faults, not %d", n, one);
		printf("ok: stream, contig %d: %d pages by one thread %d faults; by each of 4 threads %d, little memory %d, switch off %d\n",
		       c, STREAM_LEN, one, one, low / 4, STREAM_LEN);
	}
}
/*
 * 像借用进程那样：fork 出来的进程，线性映射还没有宿主页表。scatter：要来的页（和整块）东一处西一处，跑久了的分配器就是这样；
 * 不然一页挨一页，原来的代码也能几页一次 mmap()。populate：整块要不要一次填好宿主页表。
 */
static void bench(void)
{
	static const struct { int scatter, contig, around, populate, step; const char *what; } b[] = {
		{ 0, 0, 0, 1, 1, "dense, off, pages side by side" },
		{ 1, 0, 0, 1, 1, "dense, off, pages scattered" },
		{ 1, 1, 0, 0, 1, "dense, contig=1 without populate" },
		{ 1, 1, 0, 1, 1, "dense, contig=1" },
		{ 1, 0, 0, 1, 16, "every 16th page, off" }, { 1, 0, 4, 1, 16, "every 16th page, around=4" },
		{ 1, 0, 0, 1, 4, "every 4th page, off" }, { 1, 0, 16, 1, 4, "every 4th page, around=16" },
	};
	unsigned int k, r;

	may_fail = 0;
	quick = 1;
	os_populate_prepare();
	for (k = 0; k < ARRAY_SIZE(b); k++) {
		unsigned long best = ~0UL, v[2];

		for (r = 0; r < 25; r++) {
			int p[2];

			if (pipe(p))
				die("test: pipe");
			if (!fork()) {
				unsigned long long t;
				unsigned long i, n = 0;

				um_anon_contig = b[k].contig;
				um_anon_around = b[k].around;
				scatter = b[k].scatter;
				if (!b[k].populate)
					pop.mode = 0;
				me.mm = &mms[0];
				mms[0].v[mms[0].nv++] = (struct vm_area_struct) { &mms[0], mms[0].base, mms[0].base + NPG * PAGE_SIZE, VM_READ | VM_WRITE, ANON };
				mmaps = 0;
				t = now_ns();
				for (i = 0; i < 1024; i += b[k].step, n++) {
					unsigned long a = mms[0].base + i * PAGE_SIZE, s;

					if (!(mms[0].mapped[i] & 2)) {
						struct vm_ops ops = { .mmap = t_mmap, .unmap = t_unmap, .user = &mms[0], .batch = 1 };

						fault_at = a;
						primaries = 0;
						if (handle_page_fault(a, 0, 1, 1, &code))
							die("bench");
						/* 只看这张页表里的这一段：真的内核有标记，不用找 */
						s = max(a & PMD_MASK, a < mms[0].base + 64 * PAGE_SIZE ? 0 : a - 64 * PAGE_SIZE);
						um_block_sync(&ops.pop_from, &ops.pop_to);
						update_pte_range(NULL, s, min(a + 64 * PAGE_SIZE, (a & PMD_MASK) + PMD_SIZE), &ops);
					}
					*(volatile char *) a = 1;
				}
				v[0] = (now_ns() - t) / n;
				v[1] = mmaps;
				_exit(write(p[1], v, sizeof(v)) != sizeof(v));
			}
			close(p[1]);
			if (read(p[0], v, sizeof(v)) != sizeof(v))
				die("bench child");
			close(p[0]);
			wait(NULL);
			best = min(best, v[0]);
		}
		printf("bench: %-34s %5lu ns per page touched, %4lu mmap() for %u pages (no signals in this)\n", b[k].what, best, v[1], 1024 / b[k].step);
	}
	struct seq_file out = { stdout };
	um_block_show(&out, "  ");
}
int main(int c, char **v)
{
	setvbuf(stdout, NULL, _IONBF, 0);
	setup();
	if (c > 4 && !strcmp(v[1], "fuzz")) {
		if (c > 5)
			rngs += atol(v[5]) * 7919;
		may_fail = c <= 6;
		return fuzz(atoi(v[2]), atoi(v[3]), atoi(v[4]));
	}
	if (c > 1 && !strcmp(v[1], "stream"))
		stream();
	else
		bench();
	return 0;
}
