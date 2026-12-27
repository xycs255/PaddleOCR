/*
 * kvmlog_test.c - how the host processes keep their views of vmalloc space together (cohost_kvm=, patches 0193 to 0195).
 * The code is the kernel's (cut.py), the page tables are real, so are mmap(), munmap(), and, for "procs", the processes.
 *
 *   resync	um_kvm_resync() over random page tables, with random old pages mapped: page by page what the PTEs say, as a
 *		plain walk that maps each page by itself would have it; and how many calls it took
 *   resync_race	the same while the PTEs change between the calls, by the rules that vmalloc has
 *   sync	random marked PTEs: what a sync of init_mm unmaps and logs is each cleared page and no other
 *   log	random logs, replayed: page by page what one munmap() for each entry of others leaves; too far behind, and lapped
 *   torn	a writer goes round the log while it is read: no munmap() of anything but whole entries
 *   procs	CPUs that allocate, use, free and purge, and lend themselves to forked borrowers with shootdowns between them.
 *		Each reads its pages where they are: never another's. The kernel process gives the host pointers to pages that
 *		it uses, as if to a stack: never EFAULT
 *   wait	who comes back from kvm_catch_up(), having waited for another thread's replay or not: all that was logged when it
 *		came is unmapped, at once
 *   cost	what one purge costs: 5000 stacks in use, 6500 that are gone; by the kernel process and by a borrower
 *   threads	the same without processes, for -fsanitize=thread
 * usage: kvmlog_test <test> <cohost_kvm> [seconds] [seed]
 */
#define KVM_TEST
#define REAL_HOST
#define HOST_H "kvmhost.h"
#ifndef CPUS
#define CPUS 6
#endif
#include <signal.h>
#include <fcntl.h>
#include <sys/wait.h>
#include <sys/prctl.h>
#include <sys/mman.h>
#define READ_ONCE(x) ({ __typeof__(x) v_; __atomic_load(&(x), &v_, __ATOMIC_RELAXED); v_; })
#define WRITE_ONCE(x, v) do { __typeof__(x) v_ = (v); __atomic_store(&(x), &v_, __ATOMIC_RELAXED); } while (0)
#define pte_copy(t, f) WRITE_ONCE((t).pte, (f).pte)
#define UM_KERN_PAGE_SIZE 4096
#include "stat.inc"
#include "mock.h"
#undef os_prof_clock
static unsigned long long os_prof_clock(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ULL + t.tv_nsec; }
static void cohost_prof_kvm(int what, unsigned long long ticks, unsigned long e, unsigned long p, unsigned long c) { }
#include "body.inc"
#include "resync.inc"

static const char *what = "";
static void die(const char *m) { printf("FAIL (%s): %s\n", what, m); fflush(stdout); _exit(1); }
#define dief(...) do { char b_[300]; snprintf(b_, sizeof(b_), __VA_ARGS__); die(b_); } while (0)
static void hold_end(void) { }
static void hook(unsigned long a, unsigned long s) { }

/* ---- CPUs, their interrupts and IPIs. One comes where the code looks for it: with interrupts on, and somebody waits */
static __thread int cpu_;
static __thread unsigned long kvm_tag;
static struct { int req, ack, online; } cpus[CPUS];
static long n_nested;
static void kvm_shoot(void *unused);
static void poll_(int waiting)
{
	int r;

	if (irqs_off) return;
	r = __atomic_load_n(&cpus[cpu_].req, __ATOMIC_ACQUIRE);
	if (r == cpus[cpu_].ack) return;
	irqs_off = 1; if (waiting) __atomic_add_fetch(&n_nested, 1, __ATOMIC_RELAXED);
	kvm_shoot(NULL);
	irqs_off = 0;
	__atomic_store_n(&cpus[cpu_].ack, r, __ATOMIC_RELEASE);
}
static int um_set_signals_trace(int on) { int was = !irqs_off; irqs_off = !on; if (on) poll_(0); return was; }
static void pause_(void) { poll_(1); if (!rnd(4)) sched_yield(); }
static int ipi_ = 0;	/* one sender at a time is enough */
static void smp_call_function(void (*f)(void *), void *a, int wait)
{
	int want[CPUS], i;

	if (irqs_off) die("smp_call_function() with interrupts off");
	while (__atomic_exchange_n(&ipi_, 1, __ATOMIC_ACQUIRE)) pause_();
	for (i = 0; i < CPUS; i++) if (i != cpu_ && __atomic_load_n(&cpus[i].online, __ATOMIC_ACQUIRE)) want[i] = __atomic_add_fetch(&cpus[i].req, 1, __ATOMIC_ACQ_REL); else want[i] = 0;
	for (i = 0; i < CPUS; i++) while (want[i] && __atomic_load_n(&cpus[i].ack, __ATOMIC_ACQUIRE) < want[i]) pause_();
	__atomic_store_n(&ipi_, 0, __ATOMIC_RELEASE);
}
#define try_cmpxchg(p, o, n) __atomic_compare_exchange_n(p, o, n, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST)

/* ---- the log */
#define panic(...) dief("panic: " __VA_ARGS__)
static int fence__;
#define fence_() ((void) __atomic_fetch_add(&fence__, 1, __ATOMIC_SEQ_CST))	/* -fsanitize=thread knows no fences */
unsigned long start_vm, end_vm, um_modwin_start, um_modwin_end;
#ifdef TORN
static void torn_look(unsigned long a, unsigned long l);	/* every munmap() of a replay is looked at first */
#else
#define torn_look(a, l) between()
#endif
static long sys_(long n, unsigned long a, unsigned long l) { if (n == __NR_munmap) torn_look(a, l); return syscall(n, a, l); }
#define ARG3_(n, a, l, ...) n, (unsigned long) (a), (unsigned long) (l)
#define syscall(...) sys_(ARG3_(__VA_ARGS__, 0, 0))
#undef os_cohost_kvm_tracking
long os_cohost_kvm_find(unsigned long, unsigned long *, unsigned long *);
static void kvm_catch_up(void);
#include "log.inc"
#undef syscall
#include "shoot.inc"

/* ---- vmalloc space: some page tables of init_mm, at an address that is nobody else's */
#define KV 0x7b0000000000UL
#ifndef NTAB
#define NTAB 8
#endif
#define NPG (NTAB * 512L)
#define MODPG 512L
#define NPHYS 12000L
static int nt = 1;
static pte_t *walk(unsigned long a)
{
	struct mm_struct *mm = &init_mm;
	p4d_t *p4 = p4d_offset(pgd_offset(mm, a), a); if (p4d_none(*p4)) p4d_populate(mm, p4, (pud_t *)tmem[nt++]);
	pud_t *pu = pud_offset(p4, a); if (pud_none(*pu)) pud_populate(mm, pu, (pmd_t *)tmem[nt++]);
	pmd_t *pm = pmd_offset(pu, a); if (pmd_none(*pm)) pmd_populate(mm, pm, tmem[nt++]);
	if (nt >= TPAGES) die("test: no table");
	return pte_offset_kernel(pm, a);
}
static pte_t *ptes_[NPG + MODPG];
#define ADDR(i) (KV + (i) * PAGE_SIZE)
#define PTE(i) ptes_[i]
#define KRW (_PAGE_PRESENT | _PAGE_ACCESSED | _PAGE_RW | _PAGE_DIRTY)
#define KRO (_PAGE_PRESENT | _PAGE_ACCESSED)
static unsigned long *lin;		/* the pages, where all may write them */
#define LIN(p) (lin + (p) * 512)

/* what this process has there: the page + 1, and 1 << 32 if it may be written to; from /proc/self/maps */
static unsigned long have[NPG + MODPG];
static void look(void)
{
	static char buf[1 << 16]; int fd = open("/proc/self/maps", O_RDONLY); long n, k = 0; char *p, *e;

	memset(have, 0, sizeof(have));
	while ((n = read(fd, buf + k, sizeof(buf) - 1 - k)) > 0) {
		k += n; buf[k] = 0;
		for (p = buf; (e = strchr(p, '\n')); p = e + 1) {
			unsigned long a, b, off; char prot[5];

			if (sscanf(p, "%lx-%lx %4s %lx", &a, &b, prot, &off) != 4 || b <= KV || a >= ADDR(NPG + MODPG)) continue;
			for (; a < b; a += PAGE_SIZE, off += PAGE_SIZE) have[(a - KV) / PAGE_SIZE] = off / PAGE_SIZE + 1 + (prot[1] == 'w' ? 1UL << 32 : 0);
		}
		k -= p - buf; memmove(buf, p, k);
	}
	close(fd);
}
static unsigned long says(pte_t v) { return pte_present(v) ? ((pte_val(v) & PAGE_MASK) - DATA) / PAGE_SIZE + 1 + (pte_write(v) ? 1UL << 32 : 0) : 0; }
static void put(long i, unsigned long w)	/* what look() says, made so */
{
	if (!w) munmap((void *) ADDR(i), PAGE_SIZE);
	else if (mmap((void *) ADDR(i), PAGE_SIZE, PROT_READ | (w >> 32 ? PROT_WRITE : 0), MAP_SHARED | MAP_FIXED, memfd_, ((w & 0xffffffff) - 1) * PAGE_SIZE) == MAP_FAILED) die("test: mmap");
}
static void set(long i, unsigned long page, int rw, int marked)
{
	WRITE_ONCE(PTE(i)->pte, (DATA + page * PAGE_SIZE) | (rw ? KRW : KRO) | (marked ? _PAGE_NEEDSYNC : 0));
}
/* random page tables: runs of pages, contiguous or not, that go through rights and marks */
static void fill(int marks)
{
	long i = 0, n, k, p; int how;

	while (i < NPG + MODPG) {
		n = 1 + rnd(rnd(3) ? 9 : 700); p = rnd(NPHYS - 1000); how = rnd(6);
		int rw = rnd(3) > 0, m = marks && !rnd(3);
		for (k = 0; k < n && i < NPG + MODPG; k++, i++)
			if (how == 0) WRITE_ONCE(PTE(i)->pte, m ? _PAGE_NEEDSYNC : 0);
			else if (how == 1) set(i, rnd(NPHYS), rnd(2), m);
			else set(i, p + k, rnd(40) ? rw : !rw, rnd(20) ? m : marks);
		if (rnd(2) && i < NPG + MODPG) WRITE_ONCE(PTE(i++)->pte, 0);
	}
}
/* and random pages mapped: what the PTEs say, or some other page, or nothing */
static void mess(unsigned long *w)
{
	long i, n, k; int how;

	for (i = 0; i < NPG + MODPG; ) {
		how = rnd(4); n = 1 + rnd(30);
		for (k = 0; k < n && i < NPG + MODPG; k++, i++) { w[i] = how == 0 ? 0 : how < 3 ? says(READ_ONCE(*PTE(i))) : rnd(NPHYS) + 1 + ((unsigned long) rnd(2) << 32); put(i, w[i]); }
	}
}
static void setup(int kvm)
{
	long i;

	cohost_kvm = kvm; init_mm.pgd = (pgd_t *)tmem[nt++];
	for (i = 0; i < NPG + MODPG; i++) PTE(i) = walk(ADDR(i));
	start_vm = KV; end_vm = ADDR(NPG); um_modwin_start = end_vm; um_modwin_end = ADDR(NPG + MODPG);
	if (kvm_setup()) die("kvm_setup");
}
static void (*between_)(void);
static void between(void) { if (between_) between_(); }

/* ---- resync */
static unsigned long want_[NPG + MODPG];
static void compare(const char *of)
{
	look();
	for (long i = 0; i < NPG + MODPG; i++) if (have[i] != want_[i]) dief("%s: page %ld: %#lx is mapped, not %#lx", of, i, have[i], want_[i]);
}
static void resync(void)
{
	static unsigned long old[NPG + MODPG]; unsigned long calls, pages, n; long i, runs, present, holes;

	fill(1); mess(old);
	for (i = runs = present = holes = 0; i < NPG; i++) {
		unsigned long w = want_[i] = says(READ_ONCE(*PTE(i)));

		present += !!w;
		if (w) runs += i % 512 == 0 || want_[i - 1] + 1 != w;
		else holes += i == 0 || want_[i - 1];
	}
	memcpy(want_ + NPG, old + NPG, MODPG * sizeof(long));	/* not in the range */
	refuse_ = rnd(4) ? 0 : 2 + rnd(20);
	calls = 0; nmap = nunmap = 0;
	pages = um_kvm_resync(start_vm, end_vm, &calls);
	if (os_kern_sync_depth(0)) die("resync: every fault after this would map its page without a sync");
	if ((long) pages != present) dief("%lu pages, not %ld", pages, present);
	n = refuse_; refuse_ = 0;
	if (n) {	/* the host refused some: a page may be missing, but no wrong one may be there */
		look();
		for (i = 0; i < NPG; i++) if (have[i] && have[i] != want_[i]) { if (!(cohost_kvm & 8)) return; dief("refused: page %ld: %#lx is mapped, not %#lx", i, have[i], want_[i]); }
		return;
	}
	compare("resync");
	if ((long) calls != nmap + nunmap) dief("%lu calls, and it was %ld", calls, nmap + nunmap);
	/* holes in vmalloc space are one munmap() each here: none is larger than the step of kvm_resync_unmap() */
	if (nmap != (cohost_kvm & 8 ? runs : present) || nunmap != holes) dief("%ld mmap() and %ld munmap(), not %ld and %ld", nmap, nunmap, cohost_kvm & 8 ? runs : present, holes);
}

/* while it runs, another CPU: clears a page, unmaps it and logs that; or has a new page for an address that is free, and maps it */
static int dying[NPG];		/* cleared a while ago */
static long nchanged, ntaken, late[NPG]; static int changes, nlate;	/* late: unmapped, and logged only a while after */
static void change(void)
{
	long i = rnd(NPG), k, n = 1 + rnd(5); int held = spin_is_locked(&init_mm.context.sync_tlb_lock);

	/* a page of the stack that this runs on may be missing here: segv() then maps it, or waits for the lock, for good */
	if (held && !os_kern_sync_depth(0)) die("a kernel fault here would wait for init_mm's sync lock, which this CPU holds");
	if (!changes || rnd(8)) return;
	changes--; nchanged++;
	for (k = 0; k < n && i < NPG; k++, i++) {
		if (pte_present(READ_ONCE(*PTE(i)))) {
			WRITE_ONCE(PTE(i)->pte, _PAGE_NEEDSYNC);
			dying[i] = 1;	/* nobody is given the address before this CPU has replayed that */
			if (rnd(2) && !held) { munmap((void *) ADDR(i), PAGE_SIZE); if (rnd(2)) kvm_log_as(ADDR(i), PAGE_SIZE, kvm_tag); else late[nlate++] = i; WRITE_ONCE(PTE(i)->pte, 0); }	/* else a sync of it comes later */
		} else if (!dying[i]) {
			set(i, rnd(NPHYS), rnd(2), 1);
			/* with the lock held its sync waits: the mark stays */
			if (!held) { put(i, says(READ_ONCE(*PTE(i)))); WRITE_ONCE(PTE(i)->pte, pte_val(*PTE(i)) & ~_PAGE_NEEDSYNC); }
		}
	}
}
static void resync_race(void)
{
	static unsigned long old[NPG + MODPG]; struct kvm_work w = { 0, 0, 0, 0 }; long i;

	fill(0); mess(old); memset(dying, 0, sizeof(dying));
	__atomic_store_n(kvm_seen, kvm_head, __ATOMIC_RELEASE);
	between_ = change; changes = rnd(600);
	i = kvm_drop_all(kvm_head, &w);
	between_ = NULL;
	__atomic_store_n(kvm_seen, i, __ATOMIC_RELEASE);
	while (nlate) kvm_log_as(ADDR(late[--nlate]), PAGE_SIZE, kvm_tag);
	kvm_catch_up();		/* which leaves out what this process has logged itself */
	look();
	for (i = 0; i < NPG; i++) {
		pte_t v = READ_ONCE(*PTE(i));

		if (have[i] && have[i] != says(v) && !(dying[i] && pte_needsync(v))) dief("page %ld: %#lx is mapped, not %#lx", i, have[i], says(v));
		if (!have[i] && pte_present(v) && !pte_needsync(v)) { if (cohost_kvm & 8) dief("page %ld was there and is gone", i); ntaken++; }	/* the walk of old does that */
	}
}

/* ---- sync */
static void sync_(void)
{
	static unsigned long old[NPG + MODPG]; static unsigned char logged[NPG + MODPG], cleared[NPG + MODPG]; long i, head = kvm_head, runs = 0;

	fill(1);
	/* what is mapped without a mark is what the PTE says; what is none without a mark may have anything: it is not init_mm's any more */
	for (i = 0; i < NPG + MODPG; i++) {
		pte_t v = READ_ONCE(*PTE(i));

		old[i] = pte_needsync(v) || !pte_present(v) ? rnd(3) ? rnd(NPHYS) + 1 : 0 : says(v); put(i, old[i]);
		want_[i] = pte_needsync(v) ? says(v) : old[i]; cleared[i] = pte_none(v) && pte_needsync(v); logged[i] = 0;
		runs += cleared[i] && (i % 512 == 0 || !cleared[i - 1]);
	}
	um_tlb_mark_sync(&init_mm, KV, ADDR(NPG + MODPG));
	if (um_tlb_sync(&init_mm)) die("refused");
	compare("sync");
	for (; head != (long) kvm_head; head++) {
		struct kvm_entry *e = kvm_slot(head);

		runs--;
		for (unsigned long a = e->start; a < e->end; a += PAGE_SIZE) logged[(a - KV) / PAGE_SIZE]++;
	}
	for (i = 0; i < NPG + MODPG; i++) { if (logged[i] != cleared[i]) dief("page %ld: cleared %d, logged %d times", i, cleared[i], logged[i]); if (pte_needsync(READ_ONCE(*PTE(i)))) die("a mark is left"); }
	if ((cohost_kvm & 1) && runs) dief("%ld entries too few", runs);
	__atomic_store_n(kvm_seen, kvm_head, __ATOMIC_RELEASE);
}

/* ---- log */
static void log_(void)
{
	static unsigned long old[NPG + MODPG]; long n, i, k, e, far = 0; unsigned long tag, was; int lap = 0, cut_ = 0; struct cohost_kvm_stat s0 = cohost_kvm_stat[0], *s = &cohost_kvm_stat[0];

	is_borrower = !rnd(4); if (is_borrower) s = &cohost_kvm_stat[1], s0 = *s;
	fill(0); mess(old); memcpy(want_, old, sizeof(want_));
	was = kvm_head;
	n = rnd(20) ? rnd(KVM_NEAR + 1) : kvm_log_n + rnd(100);
	if (n >= (long) kvm_log_n) far = 1;
	for (i = rnd(NPG), k = 0; k < n; k++) {		/* neighbours, up and down, and anywhere */
		e = 1 + rnd(rnd(3) ? 2 : 8);
		switch (rnd(8)) { case 0: i = rnd(NPG); break; case 1: i = max(i - e, 0L); break; case 2: i += 1 + rnd(4); }
		if (i + e > NPG) i = 0;
		tag = rnd(3) ? kvm_tag + 1 : kvm_tag;
		kvm_log_as(ADDR(i), e * PAGE_SIZE, tag);
		if (tag != kvm_tag) for (long j = i; j < i + e; j++) want_[j] = 0;
		if (rnd(8)) i += e;
	}
	if (!far && n && !rnd(8)) {	/* and somebody goes round it while it is replayed */
		lap = 1; kvm_test_tid = syscall(SYS_gettid); kvm_test_addr = (unsigned long) lin; kvm_test_lap_at = ADDR(0); kvm_test_lap_to = was + kvm_log_n + rnd(3);
	}
	kvm_catch_up();
	kvm_test_lap_at = 0;
	if (kvm_test_tid) die("the test's lap did not happen");
	if (*kvm_seen != kvm_head) die("not all of it");
	if (kvm_seen[1] || irqs_off) die("a lock is left");
	if (far || lap) for (i = 0; i < NPG + MODPG; i++) want_[i] = is_borrower ? 0 : says(READ_ONCE(*PTE(i)));
	if (s->cnt[KVS_FULLS] - s0.cnt[KVS_FULLS] != far || s->cnt[KVS_LAPS] - s0.cnt[KVS_LAPS] != lap) die("not counted, or for no reason");
	compare("log");
	is_borrower = 0; (void) cut_;
}
/* the host has no room to cut a mapping in two: what others unmapped has to go all the same, as far as it can */
static void log_refused(void)
{
	long i, n = 0;

	for (i = 0; i < NPG + MODPG; i++) { WRITE_ONCE(PTE(i)->pte, 0); }
	munmap((void *) KV, (NPG + MODPG) * PAGE_SIZE);
	if (mmap((void *) KV, NPG * PAGE_SIZE, PROT_READ, MAP_SHARED | MAP_FIXED, memfd_, 0) == MAP_FAILED) die("test: mmap");
	for (; mmap(NULL, 4096, n++ & 1 ? PROT_READ : PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0) != MAP_FAILED; ) if (n > 2000000) { puts("skipped: no limit of mappings here"); return; }
	/* at the end of it: pages 0 and 1 go, at the start, and 10 to 13 cannot */
	kvm_log_as(ADDR(10), 4 * PAGE_SIZE, kvm_tag + 1); kvm_log_as(ADDR(0), 2 * PAGE_SIZE, kvm_tag + 1); kvm_log_as(ADDR(NPG - 1), PAGE_SIZE * 3, kvm_tag + 1);
	kvm_catch_up();
	unsigned char v; 
	if (!mincore((void *) ADDR(0), 4096, &v) || !mincore((void *) ADDR(NPG - 1), 4096, &v)) die("it could have gone");
	if (!cohost_kvm_stat[0].cnt[KVS_FAILS]) die("not counted");
	printf("ok: refused: %ld times\n", cohost_kvm_stat[0].cnt[KVS_FAILS]);
}

/* ---- torn: entries say what they are, start / PAGE_SIZE % 64 is their length */
static int stop_; static long nlooked;
#ifdef TORN
static void torn_look(unsigned long a, unsigned long l)
{
	if (l == end_vm - start_vm || l == um_modwin_end - um_modwin_start) return;
	nlooked++; if (!rnd(50)) usleep(rnd(60));
	if ((a - KV) / PAGE_SIZE % 64 != l / PAGE_SIZE) dief("munmap() of %ld pages at page %ld", l / PAGE_SIZE, (a - KV) / PAGE_SIZE);
}
static void *writer(void *arg)
{
	rngs = 77 + (long) arg;
	while (!READ_ONCE(stop_)) { for (int k = rnd(1500); k; k--) { long n = 1 + rnd(20), i = rnd(NPG / 64 - 1) * 64 + n; kvm_log_as(ADDR(i), n * PAGE_SIZE, 1000); } if (!rnd(3)) usleep(rnd(100)); }
	return NULL;
}
static void torn(double secs)
{
	pthread_t t[2]; long i; unsigned long long end = os_prof_clock() + secs * 1e9;

	is_borrower = 1; cohost_kvm &= ~1;
	for (i = 0; i < 2; i++) pthread_create(&t[i], NULL, writer, (void *) i);
	while (os_prof_clock() < end) kvm_catch_up();
	WRITE_ONCE(stop_, 1); for (i = 0; i < 2; i++) pthread_join(t[i], NULL);
	printf("ok: torn: %ld munmap() looked at, %ld laps, %ld too far behind\n", nlooked, cohost_kvm_stat[1].cnt[KVS_LAPS], cohost_kvm_stat[1].cnt[KVS_FULLS]);
	if (!cohost_kvm_stat[1].cnt[KVS_LAPS]) die("the log never went round");
}
#endif

/* ---- procs: vmalloc() and the CPUs that use it */
enum { FREE, BUSY, LIVE, LAZY };
#define NAREA 700
static struct area { int state, users, first, n, phys[16], rw; unsigned long id; } areas[NAREA];
static int space[NPG], pused[NPHYS], alock, plock, lazy_pages;
static unsigned long ids; static long n_ops, n_reads, n_faults, n_purges, n_lent, n_gone, n_syscalls;
#define COUNT(x) __atomic_add_fetch(&(x), 1, __ATOMIC_RELAXED)
static int may_go;		/* cohost_kvm without 8: the walk of old takes a page away now and then */
static void lock_(int *l) { while (__atomic_exchange_n(l, 1, __ATOMIC_ACQUIRE)) pause_(); }
static void unlock_(int *l) { __atomic_store_n(l, 0, __ATOMIC_RELEASE); }

/* what segv() does with a fault there: trap.c */
static void segv(int sig, siginfo_t *si, void *ctx)
{
	unsigned long a = (unsigned long) si->si_addr; int e = errno, err; static __thread int again; static __thread unsigned long last;

	if (a - KV >= (NPG + MODPG) * PAGE_SIZE) { signal(SIGSEGV, SIG_DFL); return; }
	if (irqs_off) die("a fault with interrupts off");
	COUNT(n_faults);
	if (um_tlb_kernel_fault(a)) die("um_tlb_kernel_fault");
	os_cohost_kvm_catch_up();
	err = um_tlb_map_kernel_page(a);
	if (err) dief("a page in use has no PTE: %d", err);
	again = last == a ? again + 1 : 0; last = a;
	if (again > 1000) die("faults for ever");
	errno = e;
}
static struct area *get_live(void)
{
	for (int t = 0; t < 40; t++) {
		struct area *a = &areas[rnd(NAREA)]; int s;

		if (__atomic_load_n(&a->state, __ATOMIC_ACQUIRE) != LIVE) continue;
		__atomic_add_fetch(&a->users, 1, __ATOMIC_SEQ_CST);
		s = __atomic_load_n(&a->state, __ATOMIC_SEQ_CST);
		if (s == LIVE) return a;
		__atomic_sub_fetch(&a->users, 1, __ATOMIC_SEQ_CST);
	}
	return NULL;
}
static void put_area(struct area *a) { __atomic_sub_fetch(&a->users, 1, __ATOMIC_SEQ_CST); }
static void read_area(struct area *a, const char *who)
{
	for (int k = 0; k < a->n; k++) {
		unsigned long v = *(volatile unsigned long *) ADDR(a->first + k);

		if (v != a->id + k) dief("%s cpu %d%s reads %#lx at page %d, not %#lx: another's page", who, cpu_, is_borrower ? ", a borrower," : "", v, a->first + k, a->id + k);
		COUNT(n_reads);
	}
}
/* a stack of this CPU's task: it was touched, and goes into the host's system calls, which do not fault it in */
static void as_stack(struct area *a)
{
	int k, i;

	for (k = 0; k < a->n; k++) *(volatile unsigned long *) (ADDR(a->first + k) + 64) = k;
	for (i = rnd(30); i >= 0; i--) {
		k = rnd(a->n); COUNT(n_syscalls);
		if (syscall(SYS_clock_gettime, CLOCK_MONOTONIC, ADDR(a->first + k) + 128 + rnd(100) * 16)) {
			if (errno != EFAULT || !may_go) dief("the host says %s for page %d of a stack in use", strerror(errno), a->first + k);
			COUNT(n_gone); *(volatile unsigned long *) (ADDR(a->first + k) + 64) = k;
		}
		poll_(0);
	}
}
static void purge(void);
static void alloc_(int stack)
{
	struct area *a = NULL; int i, k, n = rnd(2) ? 4 : 1 + rnd(16), at, tries;

	if (stack) n = 4;
	for (i = 0; i < 50 && !a; i++) { int s = FREE; k = rnd(NAREA); if (__atomic_compare_exchange_n(&areas[k].state, &s, BUSY, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) a = &areas[k]; }
	if (!a) return;
	lock_(&alock);
	for (tries = 0, at = -1; tries < 30 && at < 0; tries++) { i = rnd(NPG - n - 1); for (k = 0; k <= n && !space[i + k]; k++) ; if (k > n) at = i; }
	if (at >= 0) for (k = 0; k <= n; k++) space[at + k] = 1;	/* and a guard page */
	unlock_(&alock);
	if (at < 0) { __atomic_store_n(&a->state, FREE, __ATOMIC_RELEASE); purge(); return; }
	lock_(&plock);
	i = rnd(NPHYS - 20);
	for (k = 0; k < n; k++) { if (!rnd(6)) i = rnd(NPHYS); while (__atomic_load_n(&pused[i], __ATOMIC_ACQUIRE)) i = (i + 1) % NPHYS; __atomic_store_n(&pused[i], 1, __ATOMIC_RELAXED); a->phys[k] = i; }
	unlock_(&plock);
	a->first = at; a->n = n; a->rw = stack || rnd(3); a->id = __atomic_add_fetch(&ids, 1, __ATOMIC_RELAXED) << 8;
	for (k = 0; k < n; k++) __atomic_store_n(LIN(a->phys[k]), a->id + k, __ATOMIC_RELAXED);
	for (k = 0; k < n; k++) set_pte_at(&init_mm, ADDR(at + k), PTE(at + k), __pte((DATA + a->phys[k] * PAGE_SIZE) | (a->rw ? KRW : KRO)));
	if (rnd(2)) um_tlb_sync(&init_mm);
	if (stack) { as_stack(a); if (rnd(2)) as_stack(a); }
	__atomic_store_n(&a->users, 0, __ATOMIC_RELAXED);
	__atomic_store_n(&a->state, LIVE, __ATOMIC_SEQ_CST);
}
static void free_(void)
{
	struct area *a = get_live(); int k, s = LIVE;

	if (!a) return;
	if (!__atomic_compare_exchange_n(&a->state, &s, BUSY, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST)) { put_area(a); return; }
	put_area(a);
	while (__atomic_load_n(&a->users, __ATOMIC_SEQ_CST)) pause_();
	for (k = 0; k < a->n; k++) WRITE_ONCE(PTE(a->first + k)->pte, _PAGE_NEEDSYNC);
	/* the pages are somebody else's at once, the addresses are not */
	for (k = 0; k < a->n; k++) __atomic_store_n(&pused[a->phys[k]], 0, __ATOMIC_RELEASE);
	__atomic_add_fetch(&lazy_pages, a->n, __ATOMIC_RELAXED);
	__atomic_store_n(&a->state, LAZY, __ATOMIC_RELEASE);
}
static void purge(void)
{
	static int busy; short mine[NAREA]; int n = 0, i, k, lo = NPG, hi = 0;

	lock_(&busy); COUNT(n_purges); __atomic_store_n(&lazy_pages, 0, __ATOMIC_RELAXED);
	for (i = 0; i < NAREA; i++) if (__atomic_load_n(&areas[i].state, __ATOMIC_ACQUIRE) == LAZY) { mine[n++] = i; lo = min(lo, areas[i].first); hi = max(hi, areas[i].first + areas[i].n); }
	if (n) um_flush_tlb_kernel_range(ADDR(lo), ADDR(hi));
	lock_(&alock);
	for (i = 0; i < n; i++) { struct area *a = &areas[mine[i]]; for (k = 0; k <= a->n; k++) space[a->first + k] = 0; __atomic_store_n(&a->state, FREE, __ATOMIC_RELEASE); }
	unlock_(&alock);
	unlock_(&busy);
}
static void work(int n)
{
	struct area *a;

	while (n--) {
		poll_(0); COUNT(n_ops);
		switch (rnd(10)) {
		case 0: case 1: alloc_(!is_borrower && rnd(2)); break;
		case 2: case 3: free_(); break;
		case 4: if (READ_ONCE(lazy_pages) > (rnd(4) ? 900 : 60)) purge(); break;
		default: if ((a = get_live())) { read_area(a, "a use:"); put_area(a); }
		}
	}
}
/* a host that takes its time, now and then */
static void slow(void) { if (!rnd(60)) usleep(rnd(300)); }
static int use_fork; static double secs_; static unsigned long long end_; static unsigned long seed_;
static void lend(void)
{
	int st; pid_t p; unsigned long tag, seed = rnd(1UL << 40) + 1;

	COUNT(n_lent);
	if (!use_fork) { tag = kvm_tag; kvm_new_tag(); work(rnd(300)); kvm_tag = tag; os_cohost_kvm_catch_up(); return; }
	irqs_off = 1;	/* as in os_cohost_lend_home() */
	p = fork();
	if (!p) {
		prctl(PR_SET_PDEATHSIG, SIGKILL);
		kvm_seen[1] = 0; is_borrower = 1; rngs = seed; kvm_new_tag(); irqs_off = 0;
		work(rnd(rnd(4) ? 300 : 3000));
		_exit(0);
	}
	if (p < 0 || waitpid(p, &st, 0) != p) die("test: fork");
	if (st) dief("a borrower died: %#x", st);
	kvm_catch_up();		/* what the borrower unmapped */
	irqs_off = 0;
}
static void *cpu(void *arg)
{
	cpu_ = (long) arg; rngs = (seed_ + cpu_ + 1) * 0x9E3779B97F4A7C15UL; irqs_off = 0;
	while (os_prof_clock() < end_) { work(rnd(400)); if (cpu_ && !rnd(3)) lend(); }
	/* the others may still want something of it */
	static int left = CPUS;
	__atomic_sub_fetch(&left, 1, __ATOMIC_SEQ_CST);
	while (__atomic_load_n(&left, __ATOMIC_SEQ_CST)) { poll_(0); sched_yield(); }
	return NULL;
}
static void procs(double secs)
{
	pthread_t t[CPUS]; long i, k; struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO | SA_NODEFER }; unsigned long calls = 0;

	sigaction(SIGSEGV, &sa, NULL);
	may_go = !(cohost_kvm & 8); end_ = os_prof_clock() + secs * 1e9;
	for (i = 0; i < CPUS; i++) cpus[i].online = 1;
	if (seed_ & 1) between_ = slow;
	for (i = 0; i < CPUS; i++) pthread_create(&t[i], NULL, cpu, (void *) i);
	for (i = 0; i < CPUS; i++) pthread_join(t[i], NULL);
	for (i = 1; i < CPUS; i++) cpus[i].online = 0;
	/* all is quiet: page by page */
	between_ = NULL; purge();
	for (k = 0; k < 2; k++) {
		look();
		for (i = 0; i < NPG; i++) {
			unsigned long w = says(READ_ONCE(*PTE(i)));

			if (have[i] != w && (have[i] || k)) dief("in the end page %ld: %#lx is mapped, not %#lx", i, have[i], w);
		}
		if (!k) um_kvm_resync(start_vm, end_vm, &calls);
	}
	for (i = 0; i < NAREA; i++) if (areas[i].state == LIVE) read_area(&areas[i], "in the end:");
	struct cohost_kvm_stat *s = cohost_kvm_stat;
	printf("ok: %s: %ld ops, %ld reads, %ld faults, %ld purges, %ld lent; %lu logged of %lu pages; the kernel process: replays %ld full %ld laps %ld waits %ld, resyncs raced %lu; borrowers: replays %ld full %ld laps %ld waits %ld; %ld IPIs while it waited; %ld host calls with a stack, %ld refused\n",
	       use_fork ? "procs" : "threads", n_ops, n_reads, n_faults, n_purges, n_lent, kvm_head, cohost_kvm_logged_pages, s[0].cnt[KVS_REPLAYS], s[0].cnt[KVS_FULLS], s[0].cnt[KVS_LAPS], s[0].cnt[KVS_WAITS],
	       um_kvm_resync_races, s[1].cnt[KVS_REPLAYS], s[1].cnt[KVS_FULLS], s[1].cnt[KVS_LAPS], s[1].cnt[KVS_WAITS], n_nested, n_syscalls, n_gone);
}

/* each thread has pages of its own, which another process unmaps */
static long nwaits;
static void *waiter(void *arg)
{
	long base = (cpu_ = (long) arg) * (NPG / CPUS), i, k, n; unsigned char v;

	rngs = (seed_ + cpu_ + 1) * 0x9E3779B97F4A7C15UL; irqs_off = 0;
	while (os_prof_clock() < end_) {
		n = 1 + rnd(4); i = base + rnd(NPG / CPUS - n);
		for (k = 0; k < n; k++) put(i + k, 1);
		irqs_off = rnd(2);	/* an IPI's handler, or not */
		for (k = 0; k < n; k++) kvm_log_as(ADDR(i + k), PAGE_SIZE, 1000);
		kvm_catch_up();
		for (k = 0; k < n; k++) if (!mincore((void *) ADDR(i + k), PAGE_SIZE, &v)) dief("cpu %d went on with page %ld, interrupts %s", cpu_, i + k, irqs_off ? "off" : "on");
		irqs_off = 0;
		COUNT(nwaits);
	}
	return NULL;
}
static void wait_(double secs)
{
	pthread_t t[CPUS]; long i;

	end_ = os_prof_clock() + secs * 1e9; between_ = slow;
	for (i = 0; i < CPUS; i++) pthread_create(&t[i], NULL, waiter, (void *) i);
	for (i = 0; i < CPUS; i++) pthread_join(t[i], NULL);
	printf("ok: wait: %ld times, %ld waited, all over again %ld times\n", nwaits, cohost_kvm_stat[0].cnt[KVS_WAITS], cohost_kvm_stat[0].cnt[KVS_FULLS]);
	if (!cohost_kvm_stat[0].cnt[KVS_WAITS]) die("nobody waited");
}

/* 4 pages and a gap, as task stacks are; every other one has pages that are next to each other */
static void cost(void)
{
	struct { const char *who; double ms; long maps, unmaps, logged; } r[2] = { { "the kernel process" }, { "a borrower" } }; int k; long i, n, slots = NPG / 5, j, live, head; unsigned long long t;

	for (k = 0; k < 2; k++) {
		munmap((void *) KV, NPG * PAGE_SIZE);
		for (i = live = 0; i < slots; i++) {
			int dead = i * 13 % 23 >= 10; long p = rnd(NPHYS - 4);

			for (j = 0; j < 4; j++) { set(i * 5 + j, i & 1 ? p + j : rnd(NPHYS), 1, 0); put(i * 5 + j, says(*PTE(i * 5 + j))); if (dead) WRITE_ONCE(PTE(i * 5 + j)->pte, _PAGE_NEEDSYNC); }
			live += !dead;
		}
		n = slots - live; head = kvm_head; nmap = nunmap = 0; memset(cohost_kvm_stat, 0, sizeof(cohost_kvm_stat));
		__atomic_store_n(kvm_seen, head, __ATOMIC_RELEASE);
		if (k) kvm_tag = 1000;
		t = os_prof_clock();
		if (k) { um_tlb_mark_sync(&init_mm, KV, ADDR(NPG)); if (um_tlb_sync(&init_mm)) die("sync"); kvm_tag = 0; nmap = nunmap = 0; t = os_prof_clock(); kvm_catch_up(); }	/* only the replay */
		else um_flush_tlb_kernel_range(KV, ADDR(NPG));
		r[k].ms = (os_prof_clock() - t) / 1e6; r[k].logged = kvm_head - head;
		printf("%s%s of %ld stacks, %ld in use: %.1f ms here, %ld entries, the kernel process: %ld host calls, all over again %ld times\n", k ? "ok: cost: " : "   ", k ? "a replay of a borrower's purge" : "a purge by the kernel process", n, live, r[k].ms, r[k].logged,
		       cohost_kvm_stat[0].cnt[KVS_CALLS] + (k ? 0 : nunmap - 0), cohost_kvm_stat[0].cnt[KVS_FULLS]);
		look(); for (i = 0; i < NPG; i++) if (have[i] != says(READ_ONCE(*PTE(i)))) dief("page %ld", i);
	}
}

/* the kernel's data is one for all host processes, but for what is __thread, and what is mapped private */
extern char __data_start, _end;
static void share_data(void)
{
	unsigned long a = (unsigned long) &__data_start & PAGE_MASK, e = PAGE_ALIGN((unsigned long) &_end); int fd = memfd_create("data", 0);

	if (write(fd, (void *) a, e - a) != (long) (e - a) || mmap((void *) a, e - a, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, 0) == MAP_FAILED) { puts("FAIL: test: data"); _exit(1); }
	close(fd);
}
int main(int c, char **v)
{
	const char *t = c > 1 ? v[1] : ""; int kvm = c > 2 ? atoi(v[2]) : 15; double secs = c > 3 ? atof(v[3]) : 2; unsigned long long end; long n = 0;

	use_fork = !strcmp(t, "procs");
	if (use_fork) share_data();
	setvbuf(stdout, NULL, _IONBF, 0);
	what = strdup(t); seed_ = c > 4 ? atol(v[4]) : 1; rngs = seed_ * 0x9E3779B97F4A7C15UL; secs_ = secs;
	memfd_ = memfd_create("phys", 0); if (ftruncate(memfd_, NPHYS * PAGE_SIZE)) return 1;
	lin = mmap(NULL, NPHYS * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memfd_, 0);
	tmem = mmap(NULL, TPAGES * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	if (mmap((void *) KV, (NPG + MODPG) * PAGE_SIZE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0) != (void *) KV) { puts("FAIL: test: the address is taken"); return 1; }
	munmap((void *) KV, (NPG + MODPG) * PAGE_SIZE);
	setup(kvm);
	if (!strcmp(t, "wait")) { wait_(secs); return 0; }
	if (!strcmp(t, "cost")) { cost(); return 0; }
	if (!strcmp(t, "procs") || !strcmp(t, "threads")) { procs(secs); return 0; }
#ifdef TORN
	if (!strcmp(t, "torn")) { torn(secs); return 0; }
#endif
	void (*f)(void) = !strcmp(t, "resync") ? resync : !strcmp(t, "resync_race") ? resync_race : !strcmp(t, "sync") ? sync_ : !strcmp(t, "log") ? log_ : NULL;
	if (!f) { printf("no such test: %s\n", t); return 2; }
	for (end = os_prof_clock() + secs * 1e9; os_prof_clock() < end; n++) f();
	printf("ok: %s, cohost_kvm=%d: %ld rounds", t, kvm, n);
	if (f == resync_race) printf(", %ld changes, seen %lu; pages taken away %ld", nchanged, um_kvm_resync_races, ntaken);
	if (f == log_) printf(", too far behind %ld, lapped %ld", cohost_kvm_stat[0].cnt[KVS_FULLS] + cohost_kvm_stat[1].cnt[KVS_FULLS], cohost_kvm_stat[0].cnt[KVS_LAPS] + cohost_kvm_stat[1].cnt[KVS_LAPS]);
	puts("");
	if (f == log_ && !getenv("NO_REFUSED")) log_refused();	/* the address checker needs mappings of its own to say goodbye */
	return 0;
}
