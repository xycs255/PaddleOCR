/*
 * kern_test.c - what a sync makes of a host that refuses a mapping, with the real limit (vm.max_map_count):
 *  user: a guest with more pages than the host maps: um_sync_break, cohost_drop_part
 *  kern: init_mm's own mappings in a borrower and in the kernel process: cohost_kern_retry
 *  flags: cohost_spurious_flush, cohost_young_flush
 * The code is tlb.c's (cut.py), the page tables are real, what the host maps in the end is read from /proc/self/maps.
 */
#define REAL_HOST
#define HOST_H "realhost.h"
#include <signal.h>
#include "mock.h"
#include "body.inc"
static __thread const char *what = "";
static void die(const char *m) { printf("FAIL (%s): %s\n", what, m); fflush(stdout); _exit(1); }
static void hold_end(void) { hold_max = max(hold_max, hold_n); hold_n = 0; }
static void hook(unsigned long a, unsigned long s) { }
#define PG (_PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY)
#define KV (1UL << 42)		/* the kernel's addresses here */
#define NKV 512
#define NTAB 160		/* the guest's tables: 81920 pages */
#define UV 0x10000000UL
#define FPAGES (1UL << 19)
static int nt = 1;
static long nkept;		/* logged, and still mapped here */
static void *talloc(void) { if (nt == TPAGES) die("test: no table"); return tmem[nt++]; }
static pte_t *walk(struct mm_struct *mm, unsigned long a)
{
	p4d_t *p4 = p4d_offset(pgd_offset(mm, a), a); if (p4d_none(*p4)) p4d_populate(mm, p4, (pud_t *)talloc());
	pud_t *pu = pud_offset(p4, a); if (pud_none(*pu)) pud_populate(mm, pu, (pmd_t *)talloc());
	pmd_t *pm = pmd_offset(pu, a); if (pmd_none(*pm)) pmd_populate(mm, pm, talloc());
	return pte_offset_kernel(pm, a);
}
/* page n of the file; no two neighbours are neighbours there, so each is a mapping of its own */
static pte_t scattered(unsigned long i) { return __pte(DATA + (i * 2 % FPAGES) * PAGE_SIZE | PG); }
/*
 * Two processes beside this one, as the log leaves them: other[] was there all along, kid[] was forked off this one and
 * has what this one had mapped then. What each maps of the kernel's pages: 0, or the page.
 */
static unsigned long other[NKV], kid[NKV];
static int in_kern;
static void unmapped_logged(unsigned long a, unsigned long l)
{
	unsigned char v;

	for (; l; a += PAGE_SIZE, l -= PAGE_SIZE) {
		pte_t p = *walk(&init_mm, a);

		/* gone, or refused and still marked, or a new page is there */
		if (cohost_kern_retry && !mincore((void *)a, PAGE_SIZE, &v) && !pte_needsync(p) && !pte_present(p))
			die("the log says that a page is gone, and it is not");
		if (!mincore((void *)a, PAGE_SIZE, &v) && !pte_present(p))
			nkept++;
		if (in_kern)
			other[(a - KV) / PAGE_SIZE] = kid[(a - KV) / PAGE_SIZE] = 0;
	}
}
/* does the host map [from, to) as the tables say? all: and all of it. Returns the pages mapped */
static FILE *maps_;		/* opened early: at the limit malloc() may not work */
static unsigned long f_off[NTAB * 512], f_on[NTAB * 512];
static long compare(struct mm_struct *mm, unsigned long from, unsigned long n, int all)
{
	FILE *f = maps_;
	unsigned long a, b, off, i; char l[512], p[5]; long got = 0;

	memset(f_on, 0, n * sizeof(f_on[0]));
	rewind(f);
	while (fgets(l, sizeof(l), f)) {
		if (sscanf(l, "%lx-%lx %4s %lx", &a, &b, p, &off) != 4 || b <= from || a >= from + n * PAGE_SIZE)
			continue;
		for (; a < b; a += PAGE_SIZE, off += PAGE_SIZE) {
			i = (a - from) / PAGE_SIZE;
			f_on[i] = 1;
			f_off[i] = off;
			got++;
		}
	}
	for (i = 0; i < n; i++) {
		pte_t v = *walk(mm, from + i * PAGE_SIZE);

		if (f_on[i] && !pte_needsync(v) && (!pte_present(v) || (pte_val(v) & PAGE_MASK) != DATA + f_off[i]))
			die("mapped, not marked, and not what the PTE says");
		if (all && pte_needsync(v))
			die("a sync that worked left a mark");
		if (all > 1 && pte_present(v) && !f_on[i])
			die("a sync that worked left a page unmapped");
	}
	return got;
}
static double ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
static struct mm_struct *const mm = &themm;
static void user_mark(int tables)
{
	guard(spinlock_irqsave)(&mm->page_table_lock);
	for (long i = 0; i < tables * 512L; i++)
		set_pte_at(mm, UV + i * PAGE_SIZE, walk(mm, UV + i * PAGE_SIZE), scattered(i));
}
static void user(void)
{
	int ret; double t; long got;

	what = "a guest larger than the limit";
	cohost_drop_part = 1;
	um_sync_break = 64;
	user_mark(NTAB);
	hold_max = 0;
	t = ms();
	ret = um_tlb_sync(mm);
	t = ms() - t;
	if (ret || mm->context.sync_ranges.nr) die("not synced");
	got = compare(mm, UV, NTAB * 512, 1);
	if (um_tlb_mm_drops.c) die("all of it was unmapped");
	if (hold_max > 256) die("too many host calls with the lock held");
	if (got < 20000) die("hardly anything is mapped");
	printf("ok: %d pages in %.0f ms, %ld mapped, %ld rounds for room took %ld tables, at most %d host calls per lock\n",
	       NTAB * 512, t, got, um_sync_stats.rooms.c, um_sync_stats.room_tables.c, hold_max);

	what = "one more page at the limit";
	/* fill up: map what is missing until the host says no */
	for (long i = 0; i < NTAB * 512L; i++)
		if (!f_on[i] && cohost_map(0, UV + i * PAGE_SIZE, PAGE_SIZE, 3, 3, pte_val(scattered(i)) & PAGE_MASK))
			break;
	got = compare(mm, UV, NTAB * 512, 1);
	{
		unsigned long a = UV + NTAB * PMD_SIZE + PAGE_SIZE;
		long r0 = um_sync_stats.room_tables.c;

		scoped_guard(spinlock_irqsave, &mm->page_table_lock)
			set_pte_at(mm, a, walk(mm, a), scattered(200001));
		if (um_tlb_sync(mm)) die("not synced");
		compare(mm, a, 1, 2);
		r0 = um_sync_stats.room_tables.c - r0;
		if (r0 < 1 || r0 > ROOM_TABLES) die("not a few tables");
		if (got - compare(mm, UV, NTAB * 512, 1) > ROOM_TABLES * 512) die("more than that is gone");
		printf("ok: one page more at the limit cost %ld tables of %d\n", r0, NTAB);
	}

	what = "each call takes others";
	{
		long left = compare(mm, UV, NTAB * 512, 1);

		for (int i = 0; i < NTAB / 8 + 2 && left; i++) cohost_make_room(mm, 8);
		if (compare(mm, UV, NTAB * 512, 1)) die("some are never taken");
	}

	what = "cohost_drop_part=0, um_sync_break=0";
	cohost_drop_part = um_sync_break = 0;
	user_mark(NTAB);
	hold_max = 0;
	ret = um_tlb_sync(mm);
	if (ret != -ENOMEM || mm->context.sync_ranges.nr || um_tlb_mm_drops.c != 1) die("not as it was before");
	if (compare(mm, UV, NTAB * 512, 1)) die("not all of it was unmapped");
	printf("ok: as before: all unmapped, %d host calls with the lock held\n", hold_max);
	cohost_drop_part = 1;
	um_sync_break = 64;
}

/* the guest takes all the mappings there are */
static void fill(void)
{
	static long next;
	long n = 0;

	for (long i = 0; i < 2 * NTAB * 512L; i++, next = (next + 1) % (NTAB * 512L))
		if (!cohost_map(0, UV + next * PAGE_SIZE, PAGE_SIZE, 3, 3, pte_val(scattered(next)) & PAGE_MASK)) n++;
		else return;
	die("test: no limit found");
}
static void waits(int s) { die("it waits for a lock that its own thread has"); }
static long kern_n, kseq, last;
/* change some of the kernel's PTEs: maps come, go and move */
static void kern_change(int from, int n, int kind)
{
	for (int i = from; i < from + n; i++) {
		pte_t *p = walk(&init_mm, KV + i * PAGE_SIZE);

		if (kind == 0) set_pte(p, __pte(DATA + (FPAGES - 5000 + i) * PAGE_SIZE | PG));		/* one mapping for all */
		else if (kind == 1) pte_clear(&init_mm, KV + i * PAGE_SIZE, p);
		else set_pte(p, scattered(300000 + kseq++ % 9000));
	}
	um_tlb_mark_sync(&init_mm, KV + from * PAGE_SIZE, KV + (from + n) * PAGE_SIZE);
}
static long marked(int from, int n) { long c = 0; for (int i = from; i < from + n; i++) c += !!pte_needsync(*walk(&init_mm, KV + i * PAGE_SIZE)); return c; }
/* the others touch all there is */
static void others_touch(void)
{
	for (int i = 0; i < NKV; i++) {
		pte_t p = *walk(&init_mm, KV + i * PAGE_SIZE);

		if (pte_present(p)) {
			if (!other[i]) other[i] = pte_val(p) & PAGE_MASK;
			if (!kid[i]) kid[i] = pte_val(p) & PAGE_MASK;
		}
	}
}
/* after a flush of all that changed: does anybody have a page that is not the one of today? */
static void others_check(void)
{
	for (int i = 0; i < NKV; i++) {
		pte_t p = *walk(&init_mm, KV + i * PAGE_SIZE);
		unsigned long now = pte_present(p) ? pte_val(p) & PAGE_MASK : 0;

		if (other[i] && other[i] != now) die("another process has a page that was given back");
		if (kid[i] && kid[i] != now) die("a process that was forked meanwhile has a page that was given back");
	}
}
static void fork_kid(void)
{
	compare(&init_mm, KV, NKV, 0);
	for (int i = 0; i < NKV; i++) kid[i] = f_on[i] ? DATA + f_off[i] : 0;
}
static int is_mapped(int i) { unsigned char v; return !mincore((void *)(KV + i * PAGE_SIZE), PAGE_SIZE, &v); }
/*
 * The kernel process has nothing to make room with. In its range there is a page that cannot be unmapped, and what comes
 * behind it in the tables.
 */
static void kern_alone(void)
{
	long logged, fails, said, kept;

	what = "the kernel process, at the limit";
	in_kern = 1;
	kern_change(0, NKV, 0);
	if (um_tlb_sync(&init_mm)) die("test: setup");
	compare(&init_mm, KV, NKV, 2);
	memset(other, 0, sizeof(other)); memset(kid, 0, sizeof(kid));
	others_touch();
	fill();
	borrower = 0;
	logged = nlogged; fails = um_sync_stats.kern_fails.c; kept = nkept;
	kern_change(200, 1, 1);		/* cuts one: refused */
	kern_change(NKV - 1, 1, 1);	/* is at the end of one, and behind it */
	if (um_tlb_sync(&init_mm) != -ENOMEM) die("test: worked");
	if (!init_mm.context.sync_ranges.nr || !marked(200, 1) || !is_mapped(200)) die("what was not done is forgotten");
	if (is_mapped(NKV - 1) || marked(NKV - 1, 1)) die("what comes behind it is not done");
	if (nlogged != logged + 2 || nkept != kept + 1) die("not logged");
	if (um_sync_stats.kern_fails.c != fails + 1) die("not counted");
	compare(&init_mm, KV, NKV, 0);
	others_check();
	/* um_flush_tlb_kernel_range() has given both addresses back. Who is forked now has the old page, and is past the log */
	fork_kid();
	if (kid[200] != (pte_val(__pte(DATA + (FPAGES - 5000 + 200) * PAGE_SIZE)))) die("test: the page is not here");
	others_touch();
	kern_change(200, 1, 2);		/* a new page at that address */
	kern_change(NKV - 1, 1, 2);
	(void)um_tlb_sync(&init_mm);	/* over a mapping that is there it may work, or not */
	munmap((void *)UV, NTAB * PMD_SIZE);	/* and once there is room, it does */
	if (um_tlb_sync(&init_mm) || init_mm.context.sync_ranges.nr) die("the next sync does not do it");
	compare(&init_mm, KV, NKV, 2);
	others_check();
	/* and from then on, nothing is logged that is only mapped */
	kern_change(40, 1, 1);
	if (um_tlb_sync(&init_mm)) die("not synced");
	logged = nlogged;
	kern_change(40, 1, 2);
	if (um_tlb_sync(&init_mm)) die("not synced");
	if (nlogged != logged) die("a sync that worked, and still all is logged");
	printf("ok: what the kernel process could not do is done by its next sync, and the others know at once\n");

	what = "a fault of the kernel process, at the limit";
	kern_change(0, NKV, 0);
	kern_change(60, 1, 1);
	if (um_tlb_sync(&init_mm)) die("test: setup");
	fill();
	munmap((void *)(UV + 3 * PMD_SIZE), PMD_SIZE);
	/* right at the limit: one more can be mapped, none cut */
	for (long i = 0; !cohost_map(0, UV + 3 * PMD_SIZE + i * PAGE_SIZE, PAGE_SIZE, 3, 3, pte_val(scattered(i)) & PAGE_MASK); i++)
		last = i;
	munmap((void *)(UV + 3 * PMD_SIZE + last * PAGE_SIZE), PAGE_SIZE);
	fails = um_sync_stats.kern_fails.c; said = nsaid;
	kern_change(300, 1, 1);		/* refused, now and for good */
	if (!um_tlb_sync(&init_mm)) die("test: worked");
	/* a page that some other process has synced: no mark here, and not mapped */
	*walk(&init_mm, KV + 60 * PAGE_SIZE) = scattered(300000 + 77);
	if (is_mapped(60)) die("test: it is there");
	if (um_tlb_kernel_fault(KV + 60 * PAGE_SIZE)) die("the kernel is stopped for a page that can be mapped");
	if (!is_mapped(60)) die("said to be mapped");
	if (!marked(300, 1) || !init_mm.context.sync_ranges.nr) die("what was not done is forgotten");
	if (nsaid != said + 1) die("nobody hears of it");
	/* no such page: for segv() to say, if there are borrowers; else nothing would ever come of it */
	if (um_tlb_kernel_fault(KV + 300 * PAGE_SIZE)) die("the kernel is stopped where a probe asked for it");
	tracking_ = 0;
	if (um_tlb_kernel_fault(KV + 300 * PAGE_SIZE) != -ENOMEM) die("the fault comes back for ever");
	tracking_ = 1;
	/* and if not even that page can be mapped */
	cohost_fail_kmap = 1; borrower = 1; me_.mm = 0;
	if (um_tlb_kernel_fault(KV + 60 * PAGE_SIZE) != -ENOMEM) die("an error is lost");
	cohost_fail_kmap = 0; me_.mm = mm;
	munmap((void *)UV, NTAB * PMD_SIZE);
	if (um_tlb_kernel_fault(KV + 60 * PAGE_SIZE) || init_mm.context.sync_ranges.nr) die("not synced");
	compare(&init_mm, KV, NKV, 1);
	in_kern = 0;
	printf("ok: a fault gets its page, though the sync fails\n");
}
static void kern(void)
{
	long lost, rooms, logged;

	user_mark(NTAB);
	if (um_tlb_sync(mm)) die("test: setup");
	what = "new kernel mappings at the limit";
	kern_change(0, NKV, 0);
	if (um_tlb_sync(&init_mm)) die("not synced");
	fill();
	lost = compare(mm, UV, NTAB * 512, 0); rooms = nwhole;
	kern_change(100, 100, 2);
	if (um_tlb_sync(&init_mm) || init_mm.context.sync_ranges.nr) die("not synced");
	compare(&init_mm, KV, NKV, 2);
	lost -= compare(mm, UV, NTAB * 512, 0);
	if (nwhole != rooms) die("all of the guest's went for it");
	if (lost < 1 || lost > KERN_ROUNDS * KERN_TABLES * 512) die("not a few tables' pages");
	printf("ok: 100 kernel pages at the limit cost the guest %ld\n", lost);

	what = "a munmap that cuts a mapping in two, at the limit";
	fill();
	logged = nlogged;
	kern_change(300, 1, 1);
	kern_change(400, 1, 1);
	if (um_tlb_sync(&init_mm)) die("not synced");
	if (compare(&init_mm, KV, NKV, 2) != NKV - 2) die("wrong pages");
	if (nlogged < logged + 2) die("not logged");
	printf("ok: %ld logged for 2\n", nlogged - logged);

	what = "a sync of the guest holds its lock, and interrupts are off";
	fill();
	{
		guard(spinlock_irqsave)(&mm->page_table_lock);
		kern_change(300, 1, 0);
		kern_change(10, 1, 1);
		signal(SIGALRM, waits);
		alarm(5);
		if (um_tlb_sync(&init_mm)) die("not synced");
		alarm(0);
	}
	if (irqs_off) die("interrupts left off");
	compare(&init_mm, KV, NKV, 2);

	what = "no mm of its own";
	fill();
	me_.mm = 0; rooms = nwhole;
	kern_change(20, 3, 2);
	if (um_tlb_sync(&init_mm)) die("not synced");
	if (nwhole != rooms + 1) die("the guest was not unmapped");
	compare(&init_mm, KV, NKV, 2);
	me_.mm = mm;

	kern_alone();

	what = "cohost_fail_kmap";
	for (int n = 2; n < 60; n++) {
		cohost_fail_kmap = 1 + n % 7;
		for (int j = 0; j < 40; j++) {
			int from = rnd(NKV - 20), k = 1 + rnd(8), r;

			kern_change(from, k, rnd(3));
			r = um_tlb_sync(&init_mm);
			if (r) {
				if (cohost_fail_kmap > 5) die("one in 6 failed four times running");
				if (!init_mm.context.sync_ranges.nr) die("what was not done is forgotten");
				cohost_fail_kmap = 0;
				if (um_tlb_sync(&init_mm)) die("not synced");
				cohost_fail_kmap = 1 + n % 7;
			}
			kern_n++;
			if (j % 8 == 0)
				compare(&init_mm, KV, NKV, r ? 1 : 2);
		}
	}
	cohost_fail_kmap = 0;
	printf("ok: cohost_fail_kmap: %ld syncs, %ld more tries, %ld given up\n", kern_n, um_sync_stats.kern_retries.c, um_sync_stats.kern_fails.c);

	what = "cohost_kern_retry=0";
	cohost_kern_retry = 0;
	fill();
	kern_change(200, 100, 0);
	if (um_tlb_sync(&init_mm)) { /* at the limit even that may need one */
		munmap((void *)UV, NTAB * PMD_SIZE);
		kern_change(200, 100, 0);
		if (um_tlb_sync(&init_mm)) die("test: setup");
	}
	fill();
	cohost_fail_kmap = 1;
	kern_change(250, 1, 1);
	if (!um_tlb_sync(&init_mm) || init_mm.context.sync_ranges.nr || marked(250, 1)) die("not as it was before");
	printf("ok: as before: the page stays mapped, and nothing knows\n");
}
/* cohost_spurious_flush, cohost_young_flush: what is flushed, and what a sync makes of it */
#define tlb_flush_pte_range(t, a, n) ((t)->start = min((t)->start, (a)), (t)->end = max((t)->end, (a) + (n)))
#define tlb_flush_mmu_tlbonly(t) ((t)->end ? tlb_flush(t), (t)->start = TASK_SIZE, (t)->end = 0 : 0)
#include "mprot.inc"
static void flags(void)
{
	struct vm_area_struct v = { mm };
	unsigned long a = UV + 5 * PAGE_SIZE, ro = pte_val(scattered(5)) & ~(unsigned long)(_PAGE_RW | _PAGE_DIRTY);
	pte_t *p = walk(mm, a);
	int k;

	/* 0: gets writable; 1: as 0, with a shadow; 2: only young, with a shadow; 3: as 0, with the flush */
	for (k = 0; k < 4; k++) {
		static const char *const n[] = { "more rights", "more rights, but it was a shadow", "only young", "cohost_spurious_flush=1" };
		long un, sent = um_flush_stats.spurious_sent.c;

		what = n[k];
		cohost_spurious_flush = k == 3;
		shadow_ = 0;
		set_pte_at(mm, a, p, __pte(ro));
		if (um_tlb_sync(mm) || compare(mm, a, 1, 2) != 1) die("test: setup");
		shadow_ = k == 1 || k == 2 ? DATA : 0;
		set_pte_at(mm, a, p, k == 2 ? __pte(ro) : scattered(5));
		un = nunmap;
		um_flush_spurious_fault(&v, a, p);
		if (nunmap - un != (k & 1) || um_flush_stats.spurious_sent.c - sent != (k & 1)) die(k & 1 ? "no flush" : "a flush");
		shadow_ = 0;
		if (um_tlb_sync(mm) || compare(mm, a, 1, 2) != 1) die("not mapped in the end");
		if (k != 2) *(volatile char *)a = 1;	/* writable, or this is the end */
	}
#ifndef OLD_MPROT
	/* um_mprot_keep: 0: as it was; 1: as it was, still marked; 2: writable; 3: writable, with a shadow; 4: read-only; 5: the switch is off */
	for (k = 0; k < 6; k++) {
		static const char *const n[] = { "mprotect() of nothing", "mprotect() of nothing, marked", "mprotect() to writable",
			"mprotect() of a shadow to writable", "mprotect() to read-only", "um_mprot_keep=0" };
		unsigned long from = k == 4 || k == 5 ? pte_val(scattered(5)) : ro | _PAGE_DIRTY;
		pgprot_t to = k == 2 || k == 3 || k == 5 ? PAGE_SHARED : PAGE_READONLY;
		pte_t old, new;
		long un;

		what = n[k];
		um_mprot_keep = k != 5;
		set_pte_at(mm, a, p, __pte(from));
		if (um_tlb_sync(mm) || compare(mm, a, 1, 2) != 1) die("test: setup");
		if (k == 1) set_pte_at(mm, a, p, __pte(from));
		shadow_ = k == 3 ? DATA : 0;
		un = nunmap;
		old = ptep_modify_prot_start(&v, a, p);
		if (k != 5 && !pte_same(old, *p)) die("cleared");
		new = pte_modify(old, to);
		ptep_modify_prot_commit(&v, a, p, old, new);
		if (pte_needs_flush(old, new)) flush_tlb_page(&v, a);
		if (nunmap - un != (k > 2)) die(k > 2 ? "no flush" : "a flush");
		if (!pte_same(*p, new) || !!pte_needsync(*p) != (k > 0)) die("not the PTE it should be");
		if (k && !um_sync_ranges_cover(&mm->context.sync_ranges, a)) die("no sync will see to it");
		shadow_ = 0;
		if (um_tlb_sync(mm) || compare(mm, a, 1, 2) != 1) die("not mapped in the end");
		if (pte_write(new)) *(volatile char *)a = 1;
	}
	/* read-only for 80 pages, of which it takes something from two in ten: what lies between stays. 1: the switch is off */
	for (k = 0; k < 2; k++) {
		struct mmu_gather tlb = { .mm = mm, .start = TASK_SIZE };
		long un, left;
		int i;

		what = k ? "mprotect() of a range, um_mprot_keep=0" : "mprotect() of a range";
		um_mprot_keep = !k;
		for (i = 0; i < 80; i++)
			set_pte_at(mm, UV + i * PAGE_SIZE, walk(mm, UV + i * PAGE_SIZE),
				   __pte(pte_val(scattered(i)) & ~(i % 10 < 2 ? 0UL : _PAGE_RW | _PAGE_DIRTY)));
		if (um_tlb_sync(mm) || compare(mm, UV, 80, 1) != 80) die("test: setup");
		un = nunmap;
		for (i = 0; i < 80; i++) {
			pte_t *q = walk(mm, UV + i * PAGE_SIZE), old = ptep_modify_prot_start(&v, UV + i * PAGE_SIZE, q);

			prot_commit_flush_ptes(&v, UV + i * PAGE_SIZE, q, old, pte_modify(old, PAGE_READONLY), 1, 0, false, &tlb);
		}
		tlb_flush_mmu_tlbonly(&tlb);
		left = compare(mm, UV, 80, 0);
		if (left != (k ? 0 : 64) || nunmap - un != (k ? 1 : 8)) {
			fprintf(stderr, "%ld left, %ld munmap()s\n", left, nunmap - un);
			die("not what lost something, and only that");
		}
		if (um_tlb_sync(mm) || compare(mm, UV, 80, 1) != 80) die("not mapped in the end");
	}
#endif
	for (k = 0; k < 2; k++) {
		long un = nunmap;

		what = k ? "cohost_young_flush=1" : "a page made old";
		cohost_young_flush = k;
		set_pte_at(mm, a, p, scattered(5));
		if (um_tlb_sync(mm)) die("test: setup");
		un = nunmap;
		if (!ptep_clear_flush_young(&v, a, p) || pte_young(*p)) die("still young");
		if (nunmap - un != k) die(k ? "no flush" : "a flush");
		if (ptep_clear_flush_young(&v, a, p) || nunmap - un != k) die("made old twice");
		if (!mm->context.sync_ranges.nr || !pte_needsync(*p)) die("no sync will see to it");
		cohost_lazy = 1;
		if (um_tlb_sync(mm) || compare(mm, a, 1, 1)) die("old, synced, and still mapped");
		cohost_lazy = 0;
	}
	printf("ok: flushes of pages that got more rights, or old\n");
}
int main(int c, char **v)
{
	rngs = 88172645463325252UL;
	memfd_ = memfd_create("phys", 0);
	if (memfd_ < 0 || ftruncate(memfd_, FPAGES * PAGE_SIZE)) die("test: memfd");
	tmem = aligned_alloc(PAGE_SIZE, TPAGES * PAGE_SIZE);
	memset(tmem, 0, TPAGES * PAGE_SIZE);
	maps_ = fopen("/proc/self/maps", "r");
	if (!maps_ || !fgetc(maps_)) die("test: maps");
	mm->pgd = talloc(); init_mm.pgd = talloc();
	mm->mm_users.c = 2; mm->context.cohost = 1; me_.mm = mm;
	if (um_tlb_sync(mm)) die("test: setup");
	if (c > 1 && !strcmp(v[1], "kern")) kern();
	else if (c > 1 && !strcmp(v[1], "flags")) flags();
	else user();
	return 0;
}
