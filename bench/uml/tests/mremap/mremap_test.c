/*
 * mremap_test.c - um_mremap_lazy: threads read and write memory that another thread moves with mremap(), as ART's collector
 * does it: the whole heap to the place where the last one went, which is unmapped first, and the heap begins anew.
 * The code that moves (mm/mremap.c), that maps and unmaps (kernel/tlb.c) and that reads and writes for system calls
 * (skas/uaccess.c) is the kernel's (../tlbsync/cut.py). The host is this one: real mmap(), munmap() and SIGSEGV, a memfd
 * for the guest's memory. usage: mremap_test <mode> <threads, 0: the process has only one> <ms> [<one in so many munmap()s fails>]
 * Said to be right only if
 *  - every page of the heap, where it is and where it went, has its own number in it or was never written
 *  - each increment by a guest's atomic instruction is in exactly one page, counted until that page is freed
 *  - nothing is written to a page that is free, nor through the old address after mremap() has returned
 */
#define _GNU_SOURCE
#define REAL_HOST
#define HOST_H "realhost.h"
#include <signal.h>
#include <ucontext.h>
#include <sys/mman.h>
#define NT 12
static const unsigned long tbase[NT] = { 0x40000000UL, 0x40200000UL, 0x40400000UL, 0x40600000UL, 0x40800000UL, 0x40a00000UL,	/* the heap */
	0x90000000UL, 0x90200000UL, 0x90400000UL, 0x90600000UL, 0x90800000UL, 0x90a00000UL };				/* where it goes */
#define NH (NT / 2)
#include "mock.h"
#include "body.inc"
#define H tbase[0]
#define F tbase[NH]
#define NPAGES (NH * 512L)
static void die(const char *m) { printf("FAIL: %s\n", m); fflush(stdout); _exit(1); }
static void hold_end(void) { hold_max = max(hold_max, hold_n); hold_n = 0; }
static void hook(unsigned long a, unsigned long s) { }
static void unmapped_logged(unsigned long a, unsigned long l) { }
static struct mm_struct *const mm = &themm;
#define PG (_PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY)
#define MAXT 7
/* RCU: a table is used again only after every reader that was there has gone */
static spinlock_t *readers[MAXT + 1]; static __thread int rcu_nest; static __thread long rcu_n; static long *reads[MAXT + 1];
#define rcu_read_lock() do { if (!rcu_nest++) spin_lock(&rcul); } while (0)
#define rcu_read_unlock() do { if (!--rcu_nest) { spin_unlock(&rcul); __atomic_store_n(&rcu_n, rcu_n + 1, 5); } } while (0)
static spinlock_t alloc_l; static int nt = 1, nfreet, freet[TPAGES], nlate, late[TPAGES];
static void *talloc(void)
{
	guard(spinlock)(&alloc_l); void *p;
	if (!nfreet && nt == TPAGES) die("test: no table");
	p = tmem[nfreet ? freet[--nfreet] : nt++];
	memset(p, 0, PAGE_SIZE);
	return p;
}
static void tables_free(void)
{
	for (int i = 0; i <= MAXT; i++) { long n = readers[i] ? __atomic_load_n(reads[i], 5) : 0; while (readers[i] && __atomic_load_n(&readers[i]->x, 5) && __atomic_load_n(reads[i], 5) == n) sched_yield(); }
	guard(spinlock)(&alloc_l);
	while (nlate) freet[nfreet++] = late[--nlate];
}
/* data pages: their memory, as the kernel sees it, and a count. A free one is full of POISON */
#define DPAGES 32768L
#define POISON 0xdeadbeefdeadbeefUL
static unsigned long (*dmem)[512]; struct folio { int ref; }; static struct folio folios[DPAGES]; static int freed[DPAGES], nfreed;
static long total, summed;	/* increments that were made; found in pages that are gone */
static unsigned long page_alloc(void)
{
	int n;

	scoped_guard(spinlock, &alloc_l) { if (!nfreed) die("test: no page"); n = rnd(min(nfreed, 64)); int t = freed[n]; freed[n] = freed[--nfreed]; n = t; }
	for (int i = 0; i < 512; i++) if (dmem[n][i] != POISON) die("somebody wrote to a page that is free");
	memset(dmem[n], 0, PAGE_SIZE);
	folios[n].ref = 1;
	return DATA + n * PAGE_SIZE;
}
static void folio_put(struct folio *f)
{
	int n = f - folios;

	if (__sync_sub_and_fetch(&f->ref, 1)) return;
	__sync_fetch_and_add(&summed, dmem[n][1]);
	for (int i = 0; i < 512; i++) dmem[n][i] = POISON;
	guard(spinlock)(&alloc_l);
	freed[nfreed++] = n;
}
static struct folio *get_pfn_folio(unsigned long pfn)
{
	struct folio *f = &folios[pfn - (DATA >> PAGE_SHIFT)]; int r = READ_ONCE(f->ref);

	while (r && !__atomic_compare_exchange_n(&f->ref, &r, r + 1, 0, 5, 5)) ;
	return r ? f : NULL;
}
static void *pfn_kaddr(unsigned long pfn, unsigned long addr) { return (char *) dmem[pfn - (DATA >> PAGE_SHIFT)] + addr % PAGE_SIZE; }
static int do_fault(unsigned long a, int is_write);
/*
 * Between the last look at the PTE and the store a page can move away in any case, as under gup_fast(). That window
 * is not what this is about: a move waits for those in it, as real hardware waits for a store that is under way.
 */
static __thread int in_window; static int *windows[MAXT + 1];
static void walked(void) { if (!rnd(60)) usleep(rnd(20000)); __atomic_store_n(&in_window, 1, 5); }
static void window_end(void) { __atomic_store_n(&in_window, 0, 5); }
static void windows_wait(void) { for (int i = 0; i <= MAXT; i++) while (windows[i] && __atomic_load_n(windows[i], 5)) sched_yield(); }
#define handle_page_fault(a, ip, w, u, c) (window_end(), do_fault(a, w))
#define fatal_signal_pending(t) 0
#define faulthandler_disabled() 0
#define schedule_timeout_killable(n) usleep(100)
#define pagefault_disable()
#define pagefault_enable()
#define is_zero_pfn(p) 0
#define is_power_of_2(n) (!((n) & ((n) - 1)))
#define pte_pfn(p) (pte_val(p) >> PAGE_SHIFT)
#include "uaccess.inc"
/* ---- mm/mremap.c */
#define CONFIG_HAVE_MOVE_PMD
#define CONFIG_HAVE_MOVE_PUD_ 0
#define IS_ENABLED(x) IS_##x
#define IS_CONFIG_HAVE_MOVE_PUD 0
#define IS_CONFIG_HAVE_MOVE_PMD 1
#define __always_inline inline
#define pgd_none_or_clear_bad(p) 0
#define p4d_none_or_clear_bad(p) p4d_none(*(p))
#define pud_none_or_clear_bad(p) pud_none(*(p))
#define VM_BUG_ON(x) WARN_ON_ONCE(x)
#define VM_WARN_ON_ONCE(x) WARN_ON_ONCE(x)
#define BUILD_BUG() die("extent")
#define pmd_trans_huge(p) 0
#define pud_trans_huge(p) 0
#define pmd_is_huge(p) 0
#define pmd_leaf(p) 0
#define PUD_MASK (~(PUD_SIZE - 1))
#define HPAGE_PMD_SIZE PMD_SIZE
#define HPAGE_PUD_SIZE PUD_SIZE
#define split_huge_pmd(v, p, a)
#define cond_resched() jitter()
#define uffd_supports_page_table_move(p) 1
#define arch_supports_page_table_move() 1
#define vma_has_uffd_without_event_remap(v) 0
#define pte_is_uffd_wp_marker(p) 0
#define pte_clear_uffd_wp(p) (p)
#define pte_swp_clear_uffd_wp(p) (p)
#define move_pte(p, o, n) (p)
#define move_soft_dirty_pte(p) (p)
#define mremap_folio_pte_batch(...) 1
#define get_and_clear_ptes(m, a, p, n) ptep_get_and_clear(m, a, p)
#define flush_tlb_batched_pending(m)
#define lazy_mmu_mode_enable()
#define lazy_mmu_mode_disable()
#define flush_cache_range(...)
#define take_rmap_locks(v)
#define drop_rmap_locks(v)
#define SINGLE_DEPTH_NESTING 1
#define spin_lock_nested(l, n) spin_lock(l)
#define pmd_lockptr(m, p) (&(m)->page_table_lock)
static spinlock_t *pmd_lock(struct mm_struct *m, pmd_t *p) { spin_lock(&m->page_table_lock); return &m->page_table_lock; }
#define pte_offset_map_rw_nolock(m, pm, a, v, l) (*(l) = &(m)->page_table_lock, (void) (v), pmd_present(*(pm)) ? pte_offset_kernel(pm, a) : NULL)
#define pte_unmap(p) ((void) (p))
#define pmd_pgtable(p) ((void *) pmd_page_vaddr(p))
#define is_vm_hugetlb_page(v) 0
#define move_hugetlb_page_tables(...) 0
#define try_realign_addr(p, m)
struct mmu_notifier_range { int x; };
#define mmu_notifier_range_init(...)
#define mmu_notifier_invalidate_range_start(r) ((void) (r))
#define mmu_notifier_invalidate_range_end(r)
static p4d_t *p4d_alloc(struct mm_struct *m, pgd_t *g, unsigned long a) { return p4d_offset(g, a); }
static pud_t *pud_alloc(struct mm_struct *m, p4d_t *p, unsigned long a) { if (p4d_none(*p)) p4d_populate(m, p, (pud_t *) talloc()); return pud_offset(p, a); }
static pmd_t *pmd_alloc(struct mm_struct *m, pud_t *p, unsigned long a) { if (pud_none(*p)) pud_populate(m, p, (pmd_t *) talloc()); return pmd_offset(p, a); }
static int pte_alloc(struct mm_struct *m, pmd_t *p)
{
	void *t = pmd_none(*p) ? talloc() : NULL;

	if (!t) return 0;
	spin_lock(&m->page_table_lock);
	if (pmd_none(*p)) { pmd_populate(m, p, t); t = NULL; }
	spin_unlock(&m->page_table_lock);
	if (t) { guard(spinlock)(&alloc_l); freet[nfreet++] = __pa(t) >> PAGE_SHIFT; }
	return 0;
}
#include "mremap.inc"
static bool move_pgt_entry(struct pagetable_move_control *pmc, enum pgt_entry e, void *o, void *n) { return e == NORMAL_PMD ? move_normal_pmd(pmc, o, n) : false; }
/* ---- the guest's faults: cohost_exec_fault() */
static int do_fault(unsigned long a, int is_write)
{
	spinlock_t *l; pte_t *p; unsigned long d; pmd_t *pm;

	mmap_read_lock(mm);
	pm = alloc_new_pmd(mm, a);
	pte_alloc(mm, pm);
	while (!(p = pte_offset_map_lock(mm, pm, a, &l))) pte_alloc(mm, pm);
	if (pte_none(*p)) { d = page_alloc(); set_pte_at(mm, a & PAGE_MASK, p, __pte(d | PG)); }
	pte_unmap_unlock(p, l);
	mmap_read_unlock(mm);
	return 0;
}
static __thread struct { unsigned long a; int n; } again;
static void segv(int s, siginfo_t *si, void *uc)
{
	unsigned long a = (unsigned long) si->si_addr; int e = errno, w = !!(((ucontext_t *) uc)->uc_mcontext.gregs[REG_ERR] & 2);

	if (a - H >= NPAGES * PAGE_SIZE && a - F >= NPAGES * PAGE_SIZE) { signal(SIGSEGV, SIG_DFL); return; }
	if (again.a != a) { again.a = a; again.n = 0; }
	if (again.n++ > 20000) die("a fault that never ends");
	if (!um_cohost_map_fault(mm, a & PAGE_MASK, w)) {
		do_fault(a, w);
		if (!um_cohost_map_fault(mm, a & PAGE_MASK, w)) cohost_resync_page(mm, a);
		if (um_tlb_sync_back(mm)) die("a sync failed");
	}
	cohost_sync_user(mm);
	errno = e;
}
/* ---- a page: [0] its number, [1] counted, [8 + 2 t] thread t's own by a system call: the number and how often */
#define MAGIC 0x5a5a000000000000UL
static void check_no(unsigned long v, long i, const char *m) { if (v && v != (MAGIC | i)) { printf("(page %ld has %lx) ", i, v); die(m); } }
static void check_page(unsigned long base, long i, const char *m)
{
	volatile unsigned long *p = (void *) (base + i * PAGE_SIZE);

	check_no(p[0], i, m);
	for (int t = 0; t <= MAXT; t++) check_no(p[8 + 2 * t], i, m);
}
static int put16(void *k, unsigned long len, unsigned long off, void *arg) { memcpy(k, arg, len); return 0; }
static int get8(void *k, unsigned long len, unsigned long off, void *arg) { *(unsigned long *) arg = READ_ONCE(*(unsigned long *) k); return 0; }
static void work(int t, long *seq)
{
	long i = rnd(4) ? rnd(NPAGES) : rnd(16) * 191 % NPAGES; unsigned long *p = (void *) (H + i * PAGE_SIZE), v[2];

	switch (rnd(7)) {
	case 0: case 1:
		v[0] = __sync_val_compare_and_swap(&p[0], 0, MAGIC | i); check_no(v[0], i, "the heap: not this page's number");
		break;
	case 2: case 3:
		__sync_fetch_and_add(&p[1], 1); __sync_fetch_and_add(&total, 1);
		break;
	case 4:
		v[0] = MAGIC | i; v[1] = ++*seq;
		if (do_op_one_page((unsigned long) &p[8 + 2 * t], 16, 1, put16, 0, v)) die("copy_to_user");
		window_end();
		break;
	case 6:
		p[9 + 2 * t] = ++*seq;
		break;
	case 5:
		v[0] = 0;
		if (do_op_one_page((unsigned long) p, 8, 0, get8, 0, v)) die("copy_from_user");
		window_end(); check_no(v[0], i, "a system call reads another page");
	}
	if (rnd(2)) check_page(F, rnd(NPAGES), "where the heap went: not this page's number");
	cohost_sync_user(mm);
}
static int threads; static volatile int stop; static long moves, tmoves;
static void begin(int t) { rngs = 88172645463325252UL * (t + 3) ^ time(NULL) << 20 ^ getpid(); me_.mm = mm; reads[t] = &rcu_n; readers[t] = &rcul; windows[t] = &in_window; }
static void *mutator(void *x) { long n = 0; int t = (long) x; begin(t); while (!stop) work(t, &n); return NULL; }
/* munmap() of pages [from, to) of where the heap went: what is there goes, and tables that are empty then */
static void zap(unsigned long a, unsigned long e)
{
	static unsigned long gone[NPAGES]; long n = 0; struct mmu_gather tlb = { mm, a, e }; pmd_t *pm; pte_t *p;

	atomic_inc(&mm->tlb_flush_pending);
	for (unsigned long at = a; at < e; at += PAGE_SIZE) {
		pm = alloc_new_pmd(mm, at);
		if (!pmd_present(*pm)) { at = (at & PMD_MASK) + PMD_SIZE - PAGE_SIZE; continue; }
		spin_lock(&mm->page_table_lock);
		p = pte_offset_kernel(pm, at);
		if (pte_present(*p)) gone[n++] = pte_val(ptep_get_and_clear(mm, at, p)) & PAGE_MASK;
		spin_unlock(&mm->page_table_lock);
	}
	for (unsigned long at = a & PMD_MASK; at < e; at += PMD_SIZE) {
		pm = alloc_new_pmd(mm, at);
		if (at < a || at + PMD_SIZE > e || !pmd_present(*pm)) continue;
		spin_lock(&mm->page_table_lock);
		late[nlate++] = pmd_val(*pm) >> PAGE_SHIFT;
		pmd_clear(pm);
		spin_unlock(&mm->page_table_lock);
	}
	tlb_flush(&tlb);
	__sync_fetch_and_sub(&mm->tlb_flush_pending.c, 1);
	while (n) folio_put(&folios[(gone[--n] - DATA) >> PAGE_SHIFT]);
}
static int one_in;
static double pause_ms;
static double ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
static void collect(int mode, long from, long to, bool look)
{
	static unsigned long seal[NPAGES][MAXT + 1]; static unsigned long *sealed[NPAGES]; /* its memory */ struct vm_area_struct v = { mm, H, H + NPAGES * PAGE_SIZE, VM_READ | VM_WRITE };
	long i, len = (to - from) * PAGE_SIZE;

	/* nothing that was moved has changed since mremap() came back: the threads only read there */
	for (i = 0; look && i < NPAGES; i++) for (int t = 0; sealed[i] && t <= MAXT; t++)
		if (seal[i][t] != sealed[i][9 + 2 * t]) die("a write to the old address, after mremap(), is at the new one");
	um_mremap_lazy = mode;
	tables_free();		/* those of the last round: nobody waits for RCU with the mmap lock held */
	mmap_write_lock(mm);
	zap(F + from * PAGE_SIZE, F + to * PAGE_SIZE);
	{
		PAGETABLE_MOVE(pmc, &v, &v, H + from * PAGE_SIZE, F + from * PAGE_SIZE, len);

		refuse = mode && one_in && !rnd(one_in);
		pause_ms = ms();
		if (move_page_tables(&pmc) != len) die("not all was moved");
	}
	mmap_write_unlock(mm);
	windows_wait();
	cohost_sync_user(mm);
	pause_ms = ms() - pause_ms;
	moves++;
	for (i = 0; look && i < NPAGES; i++) {
		pmd_t *pm = alloc_new_pmd(mm, F + i * PAGE_SIZE); pte_t p = pmd_present(*pm) ? *pte_offset_kernel(pm, F + i * PAGE_SIZE) : __pte(0);

		sealed[i] = pte_present(p) ? pfn_kaddr(pte_pfn(p), 0) : NULL;
		for (int t = 0; sealed[i] && t <= MAXT; t++) seal[i][t] = sealed[i][9 + 2 * t];
	}
	for (i = 0; look && i < NPAGES; i++) if (!rnd(3) || i == from || i == to - 1) check_page(F, i, "where the heap went: not this page's number");
}
int main(int c, char **v)
{
	static char stack[NSIG]; struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO | SA_NODEFER }; pthread_t th[MAXT + 1];
	int mode = atoi(v[1]); double end; long i, n = 0, left = 0, calls;

	threads = atoi(v[2]); (void) stack;
	memfd_ = memfd_create("phys", 0);
	if (memfd_ < 0 || ftruncate(memfd_, DPAGES * PAGE_SIZE)) die("test: memfd");
	dmem = mmap(0, DPAGES * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memfd_, 0);
	for (i = 0; i < DPAGES; i++) { for (int k = 0; k < 512; k++) dmem[i][k] = POISON; freed[nfreed++] = i; }
	tmem = aligned_alloc(PAGE_SIZE, TPAGES * PAGE_SIZE); memset(tmem, 0, TPAGES * PAGE_SIZE);
	for (i = 0; i < NT; i++) { vmas[i] = (struct vm_area_struct) { mm, tbase[i], tbase[i] + PMD_SIZE, VM_READ | VM_WRITE }; vma_on[i] = 1; }
	mm->pgd = talloc(); init_mm.pgd = talloc();
	pthread_mutex_init(&mm->mx, 0); pthread_cond_init(&mm->cv, 0);
	mm->mm_users.c = 1 + threads; mm->context.cohost = 1; mm->context.sync_fine = cohost_sync = 1; cohost_lazy = 1; cohost_around = 16; um_tlb_batch = 1;
	begin(0);
	if (um_tlb_sync(mm)) die("test: setup");
	for (i = 0; i < NT; i++) alloc_new_pmd(mm, tbase[i]);	/* no lock here: before the threads */
	mm->context.cohost_home = os_cohost_host_pid();
	sigaction(SIGSEGV, &sa, 0);
	for (i = 1; i <= threads; i++) pthread_create(&th[i], 0, mutator, (void *) i);
	one_in = c > 4 ? atoi(v[4]) : 0;
	for (end = ms() + atoi(v[3]); ms() < end;) {
		long a = 0, b = NPAGES;

		if (!rnd(3)) { a = rnd(NPAGES); b = a + 1 + rnd(NPAGES - a); }
		for (i = threads ? 0 : 1500; i > 0; i--) work(0, &n);
		collect(mode < 0 ? rnd(3) : mode, a, b, true);
		if (threads) usleep(rnd(3000));
	}
	stop = 1;
	for (i = 1; i <= threads; i++) pthread_join(th[i], 0);
	one_in = 0;
	for (i = 0; i < NPAGES; i++) left += ((unsigned long *) (H + i * PAGE_SIZE))[1] + ((unsigned long *) (F + i * PAGE_SIZE))[1];
	if (left + summed != total) { printf("(%ld made, %ld found) ", total, left + summed); die("increments are lost"); }
	/* the pause: a heap whose pages lie anywhere, all of them in use */
	for (i = 0; i < NPAGES; i++) *(volatile char *) (H + i * PAGE_SIZE) = 1;
	mm->mm_users.c = max(mm->mm_users.c, 2);
	/* nobody maps the neighbours: each page would be a fault and an mmap() of its own, so the old way */
	i = um_move_stats.calls.c; cohost_around = 1; collect(2, 0, NPAGES, false); collect(1, 0, NPAGES, false); cohost_around = 16;
	if (um_move_stats.calls.c != i) die("lazy, with cohost_around off");
	calls = nmap; n = nunmap;
	collect(mode < 0 ? 2 : mode, 0, NPAGES, false);
	printf("ok: mode %2d threads %d: %ld moves (%ld without mapping, %ld tables whole), %ld increments; a full heap of %ld pages: %ld mmap()s, %ld munmap()s, %.2f ms for it here\n",
	       mode, threads, moves, um_move_stats.calls.c, um_move_stats.tables.c, total, NPAGES, nmap - calls, nunmap - n, pause_ms);
	return 0;
}
