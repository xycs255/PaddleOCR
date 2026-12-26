/*
 * entry_test.c - cohost_shoot_skip: a flush from another process sends no signal when no CPU runs guest code of the mm.
 * Four processes with a few threads each share NCPU - 1 CPUs, a reclaimer has the last one: it takes a page out of a
 * page table, flushes it with the kernel's own flush_tlb_page() and gives the page to somebody else. A thread that
 * touches a page in the guest which is not its own any more is the failure.
 * The kernel's: __switch_to(), switch_mm(), the flush, the syncs, the way out to the guest and a new thread's first one.
 * The test's: the scheduler (sched()), the guest, the fault, execve().
 */
#define NCPU 4
#define HOST_H "entryhost.h"
#define raw_smp_processor_id() (current->cpu)
#include "mock.h"
#undef interrupt_end
static void interrupt_end(void);
#include "body.inc"
#define UV 0x10000000UL
#define NTASK 14
#define TASK_DEAD 0x80
#define PG (_PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY)
#define __noreturn
static struct task_struct tasks[NTASK];
static struct mm_struct mms[NMM][2];		/* two each: execve() goes from one to the other */
static int nth[NMM];				/* threads there are */
static int execs[NMM];
static volatile int stop_;
static long n_touch, n_fault, n_switch, n_exec, n_new, n_reclaim;
static __thread const char *what = "";
static void die(const char *m) { printf("FAIL (%s): %s\n", what, m); fflush(stdout); _exit(1); }
static void hold_end(void) { }
static void hook(unsigned long a, unsigned long s) { jitter(); }
static int slot(unsigned long a) { return (a - UV) / PAGE_SIZE; }

/* ---- the pages: who has one, and since when */
static spinlock_t pl;
static int pfree[NDATA], npfree;
static struct { struct mm_struct *mm; int slot; } owner[NDATA];
static int page_get(struct mm_struct *mm, int s)
{
	int d;

	spin_lock(&pl);
	d = pfree[--npfree];			/* the last one freed: at once in use again */
	owner[d].mm = mm; owner[d].slot = s;
	spin_unlock(&pl);
	return d;
}
static void page_put(int d) { spin_lock(&pl); owner[d].mm = 0; pfree[npfree++] = d; spin_unlock(&pl); }

static int nt = 1;
static void *talloc(void) { if (nt == TPAGES) die("test: no table"); return tmem[nt++]; }
static pte_t *walk(struct mm_struct *mm, unsigned long a)	/* made before anybody runs, and kept */
{
	p4d_t *p4 = p4d_offset(pgd_offset(mm, a), a); if (p4d_none(*p4)) p4d_populate(mm, p4, (pud_t *)talloc());
	pud_t *pu = pud_offset(p4, a); if (pud_none(*pu)) pud_populate(mm, pu, (pmd_t *)talloc());
	pmd_t *pm = pmd_offset(pu, a); if (pmd_none(*pm)) pmd_populate(mm, pm, talloc());
	return pte_offset_kernel(pm, a);
}

/* ---- the scheduler */
#define set_current(t) do { } while (0)
#define task_thread_info(t) (t)
#define arch_switch_to(t) do { } while (0)
#define os_cohost_self() (&current->home)
#define switch_threads(a, b) die("test: the same home")
static void os_cohost_switch(long *me, struct os_cohost_home *to, long *you, int cpu, int dead)
{
	struct os_cohost_home *mine = &self_->home;

	jitter();
	__atomic_store_n(&to->wake, 1, __ATOMIC_RELEASE);
	if (dead) pthread_exit(0);
	for (int n = 0; !__atomic_load_n(&mine->wake, __ATOMIC_ACQUIRE); n++)
		if (n < 300) sched_yield(); else usleep(1);
	mine->wake = 0;
}
static struct task_struct *__switch_to(struct task_struct *from, struct task_struct *to);
static spinlock_t rql;
static void switched(void) { __atomic_store_n(&self_->thread.prev_sched->on_cpu, 0, __ATOMIC_RELEASE); }
static void sched(void)
{
	struct task_struct *me = self_, *to = 0;
	int i, k = rnd(NTASK);

again:
	spin_lock(&rql);
	for (i = 0; i < NTASK && !to; i++, k = (k + 1) % NTASK)
		if (tasks[k].on_rq && !__atomic_load_n(&tasks[k].on_cpu, __ATOMIC_ACQUIRE))
			to = &tasks[k];
	if (!to) {
		spin_unlock(&rql);
		if (me->__state != TASK_DEAD) return;
		sched_yield();		/* more tasks than CPUs: one is about to be there */
		goto again;
	}
	to->on_rq = 0; to->on_cpu = 1; to->cpu = me->cpu;
	if (me->__state != TASK_DEAD) me->on_rq = 1;
	spin_unlock(&rql);
	__sync_fetch_and_add(&n_switch, 1);
	switch_mm(me->mm, to->mm, to);		/* context_switch() */
	__switch_to(me, to);
	switched();
}
static void interrupt_end(void) { if (!rnd(4)) sched(); }

/* ---- the guest */
static void touch(int s)
{
	struct mm_struct *mm = self_->mm;
	unsigned long h;

	guard(spinlock)(&hostl[home_]);
	h = host[home_][s];
	if (h && (owner[h - 1].mm != mm || owner[h - 1].slot != s))
		die("the guest uses a page that is somebody else's by now");
	__sync_fetch_and_add(&n_touch, 1);
	if (!h) s = -1;
	if (s >= 0) return;
	self_->nr = 1;				/* it faults */
}
static void fault(int s)
{
	struct mm_struct *mm = self_->mm;
	unsigned long a = UV + s * PAGE_SIZE;
	pte_t *p = walk(mm, a);

	__sync_fetch_and_add(&n_fault, 1);
	scoped_guard(spinlock, &mm->page_table_lock)
		if (!pte_present(READ_ONCE(*p)))
			set_pte_at(mm, a, p, __pte(DATA + page_get(mm, s) * PAGE_SIZE | PG));
	cohost_resync_page(mm, a);
	if (um_tlb_sync(mm)) die("the sync failed");
}
static void execve_(void)
{
	int h = home_;
	struct mm_struct *old = self_->mm, *mm = &mms[h][++execs[h] & 1];

	if (old->context.cohost_home != 100 + h) die("test: home");
	what = "execve";
	mm->context.cohost_home = 0; mm->context.sync_ranges.nr = 0; mm->context.sync_cleared.to = 0;
	mm->mm_users.c = 1;
	for (int s = 0; s < NSLOT; s++)		/* the pages the exec wrote */
		if (rnd(2)) {
			guard(spinlock)(&mm->page_table_lock);
			set_pte_at(mm, UV + s * PAGE_SIZE, walk(mm, UV + s * PAGE_SIZE), __pte(DATA + page_get(mm, s) * PAGE_SIZE | PG));
		}
	/* exec_mmap() */
	self_->mm = mm;
	switch_mm(old, mm, self_);
	/* mmput(): only a mark, the process is this one */
	old->mm_users.c = 0;
	for (int s = 0; s < NSLOT; s++) {
		unsigned long a = UV + s * PAGE_SIZE;
		pte_t v = __pte(0);

		scoped_guard(spinlock, &old->page_table_lock)
			if (pte_present(*walk(old, a))) v = ptep_get_and_clear(old, a, walk(old, a));
		if (pte_present(v)) page_put((pte_val(v) & PAGE_MASK) - DATA >> PAGE_SHIFT);
		jitter();
	}
	/* cohost_exec_flush() */
	host_drop(h, 0, TASK_SIZE);
	um_tlb_mark_sync(mm, UV, UV + NSLOT * PAGE_SIZE);
	if (!rnd(4)) sched();
	__sync_fetch_and_add(&n_exec, 1);
}
static void *thread_main(void *);
static void clone_(void)
{
	int i;

	spin_lock(&rql);
	for (i = 0; i < NTASK; i++)
		if (tasks[i].__state == TASK_DEAD && !tasks[i].on_cpu) break;
	if (i < NTASK) {
		struct task_struct *t = &tasks[i];
		pthread_t th;

		memset(t, 0, sizeof(*t));
		t->mm = self_->mm; t->thread.cohost_home = &t->home; t->nr = home_ << 8;
		__sync_fetch_and_add(&nth[home_], 1);
		if (pthread_create(&th, 0, thread_main, t)) die("test: thread");
		pthread_detach(th);
		t->on_rq = 1;
	}
	spin_unlock(&rql);
}
static long os_cohost_run_guest(void)
{
	struct uml_pt_regs r;

	while (!stop_) {
		int h = home_, n = rnd(8) ? 1 + rnd(6) : 400, s = rnd(NSLOT);	/* at times long in the guest */
		unsigned x;

		what = "guest";
		for (; n--; s = (s + 1) % NSLOT) {
			for (int k = rnd(3); k--;) jitter();
			self_->nr = 0;
			touch(s);
			if (self_->nr && (n < 6 || !rnd(40))) { fault(s); break; }
		}
		what = "syscall";
		x = rnd(400);
		if (x < 3) clone_();
		else if (x < 7 && nth[h] > 1) {
			int left;

			spin_lock(&rql); left = nth[h] > 1; if (left) nth[h]--; spin_unlock(&rql);
			if (left) { self_->__state = TASK_DEAD; sched(); }
		} else if (x < 40 && h == 0 && nth[h] == 1) execve_();
		cohost_exec_user_exit(&r);
	}
	pthread_exit(0);
}
static void cohost_svc_new_thread(void) { }
static atomic_t cohost_stat_thread_runs;
#define cohost_oops(a, b) die("oops")
#include "entry.inc"
static void *thread_main(void *x)
{
	struct task_struct *t = x;

	rngs = (unsigned long)&rngs ^ time(0) * 7919 ^ (t - tasks) * 104729 ^ 0x5555; for (int i = 0; i < 20; i++) rnd(2);
	self_ = t; home_ = t->nr >> 8;
	while (!__atomic_load_n(&t->home.wake, __ATOMIC_ACQUIRE)) { usleep(1); }
	t->home.wake = 0;
	switched();				/* schedule_tail() */
	what = "a new thread";
	__sync_fetch_and_add(&n_new, 1);
	if (rnd(2)) cohost_thread_start();
	/* as one that has been here before */
	{ struct uml_pt_regs r; cohost_exec_user_exit(&r); os_cohost_run_guest(); }
	return 0;
}
/* shrink_folio_list() of the last CPU, with no mm */
static void *reclaim(void *x)
{
	struct task_struct me = { .cpu = NCPU - 1 };

	rngs = 4711 + time(0); for (int i = 0; i < 20; i++) rnd(2);
	self_ = &me; what = "reclaim";
	while (!stop_) {
		int h = rnd(NMM), s = rnd(NSLOT), m = READ_ONCE(execs[h]) & 1;
		struct mm_struct *mm = &mms[h][m];
		struct vm_area_struct v = { mm };
		unsigned long a = UV + s * PAGE_SIZE;
		pte_t o = __pte(0);

		scoped_guard(spinlock, &mm->page_table_lock) {
			pte_t *p = walk(mm, a);

			if (atomic_read(&mm->mm_users) && pte_present(*p)) {
				if (rnd(2) && ptep_clear_flush_young(&v, a, p)) continue;
				o = ptep_get_and_clear(mm, a, p);
				flush_tlb_page(&v, a);
				set_pte_at(mm, a, p, __pte(0x400));
			}
		}
		if (pte_present(o)) { page_put((pte_val(o) & PAGE_MASK) - DATA >> PAGE_SHIFT); __sync_fetch_and_add(&n_reclaim, 1); }
		if (!rnd(20)) usleep(rnd(30));
	}
	return 0;
}
/* 0: idle; its CPU goes to whoever is there */
static void *cpu_main(void *x)
{
	struct task_struct *me = x;

	rngs = 991 * (me->cpu + 1) + time(0); for (int i = 0; i < 20; i++) rnd(2);
	self_ = me; what = "idle";
	while (!stop_) { sched(); usleep(1); }
	return 0;
}
int main(int c, char **v)
{
	double secs = c > 1 ? atof(v[1]) : 2; int i, k = 0;
	pthread_t th; static struct task_struct idle[NCPU];

	cohost_shoot_skip = c > 2 ? atoi(v[2]) : 1;
	rngs = 1234567;
	tmem = aligned_alloc(PAGE_SIZE, TPAGES * PAGE_SIZE); memset(tmem, 0, TPAGES * PAGE_SIZE);
	for (i = 0; i < NDATA; i++) pfree[npfree++] = i;
	for (i = 0; i < 2 * NMM; i++) {
		struct mm_struct *mm = &mms[i / 2][i & 1];

		mm->pgd = talloc(); walk(mm, UV); mm->context.cohost = 1; mm->mm_users.c = i & 1 ? 0 : 5; mm->context.sync_fine = 1;
	}
	for (i = 0; i < NTASK; i++) {
		if (i >= NMM + 3) { tasks[i].__state = TASK_DEAD; continue; }
		tasks[i].mm = &mms[i % NMM][0]; tasks[i].thread.cohost_home = &tasks[i].home; tasks[i].nr = (i % NMM) << 8; nth[i % NMM]++;
		tasks[i].on_rq = 1;
		pthread_create(&th, 0, thread_main, &tasks[i]);
	}
	for (i = 0; i < NCPU - 1; i++) {	/* the idle tasks: they give the CPU away and come back as the others do */
		idle[i].cpu = i; idle[i].on_cpu = 1; idle[i].thread.cohost_home = &idle[i].home;
		pthread_create(&th, 0, cpu_main, &idle[i]);
	}
	pthread_create(&th, 0, reclaim, 0);
	usleep(secs * 1e6);
	stop_ = 1; usleep(20000);
	printf("ok: skip %d: %ld touches, %ld faults, %ld switches, %ld new threads, %ld execs, %ld pages reclaimed; flushes %ld, not sent %ld, sent %ld; young %ld\n",
	       cohost_shoot_skip, n_touch, n_fault, n_switch, n_new, n_exec, n_reclaim, um_flush_stats.unmap.c, um_flush_stats.unmap_idle.c, nshoot, um_flush_stats.young.c);
	fflush(stdout);
	_exit(n_new && n_touch ? 0 : 1);
}
