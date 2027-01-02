/*
 * pause_test.c - kernel/gc_pause.c (um_gc_pause): which mremap() puts a thread ahead of others, and that it is what it was
 * again after the first futex() that wakes somebody, the first UFFDIO_COPY, or 20 ms after the first mremap(), however many
 * more there are, and not again for 20 ms; whatever else happens, in any order.
 * usage: pause_test <seeds>
 */
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
static void die(const char *m) { printf("FAIL: %s\n", m); fflush(stdout); _exit(1); }
#define likely(x) (x)
#define unlikely(x) (x)
#define READ_ONCE(x) (x)
#define WRITE_ONCE(x, v) ((x) = (v))
#define core_param(...)
#define PAGE_SHIFT 12
#define SZ_1M 0x100000UL
#define MREMAP_MAYMOVE 1
#define MREMAP_FIXED 2
#define MREMAP_DONTUNMAP 4
enum { SCHED_NORMAL, SCHED_FIFO, SCHED_RR, SCHED_BATCH, SCHED_IDLE = 5, SCHED_RESET_ON_FORK = 0x40000000 };
typedef struct { long c; } atomic_long_t;
#define atomic_long_inc(a) ((a)->c++)
#define atomic_long_add(n, a) ((a)->c += (n))
static unsigned long jiffies = -3UL;	/* it wraps */
#define time_before(a, b) ((long) ((a) - (b)) < 0)
#define time_after_eq(a, b) (!time_before(a, b))
#define msecs_to_jiffies(m) (((m) + 3) / 4)
struct callback_head { void (*func)(struct callback_head *); };
struct um_gc_stats { atomic_long_t moves, pages, ticks, ahead, late; unsigned long long max; };
static unsigned long long clock_; static unsigned long long os_prof_clock(void) { return clock_ += 2; }
struct sched_param { int sched_priority; };
#include "pause.inc"
struct signal_struct { int oom_score_adj; }; struct mm_struct { struct { int cohost; } context; };
struct task_struct { int policy, rt_priority, nice, threads, exiting; unsigned int sched_reset_on_fork:1; struct signal_struct *signal; struct mm_struct *mm; struct { struct um_gc_task gc; } thread; };
static struct task_struct *current; static struct callback_head *work; static int nset;
#define thread_group_empty(p) ((p)->threads == 1)
static int sched_setscheduler_nocheck(struct task_struct *p, int policy, const struct sched_param *sp)
{
	nset++; p->sched_reset_on_fork = !!(policy & SCHED_RESET_ON_FORK); p->policy = policy & ~SCHED_RESET_ON_FORK; p->rt_priority = sp->sched_priority;
	return 0;
}
#define init_task_work(w, f) ((w)->func = (f))
enum { TWA_RESUME };
static int task_work_add(struct task_struct *p, struct callback_head *w, int how) { if (p->exiting) return -1; if (work) die("queued twice"); work = w; return 0; }
#include "pause_body.inc"
#define HEAP (MREMAP_MAYMOVE | MREMAP_FIXED | MREMAP_DONTUNMAP)
static unsigned long rs; static unsigned long rnd(unsigned long n) { rs ^= rs << 13; rs ^= rs >> 7; rs ^= rs << 17; return (rs >> 11) % n; }
int main(int c, char **v)
{
	static const int pol[] = { SCHED_NORMAL, SCHED_NORMAL, SCHED_BATCH, SCHED_IDLE, SCHED_FIFO, SCHED_RR }; long ahead = 0, woken = 0, late = 0;

	for (long seed = 1; seed <= atol(v[1]); seed++) {
		struct signal_struct sig = { 0 }; struct mm_struct m = { { 1 } }; struct task_struct t = { .signal = &sig, .mm = &m }; int base, prio, reset; bool on = false, before = false; unsigned long end = 0, over = 0;

		rs = seed * 88172645463325252UL | 1; current = &t; work = NULL; um_gc_pause = !!rnd(8); m.context.cohost = !!rnd(8);
		sig.oom_score_adj = (int[]) { -900, 0, 100, 101, 900 }[rnd(5)]; t.threads = rnd(8) ? 30 : 1; t.nice = 4;
		base = t.policy = pol[rnd(6)]; prio = t.rt_priority = base == SCHED_FIFO || base == SCHED_RR ? 1 + rnd(3) : 0; reset = t.sched_reset_on_fork = rnd(2);
		for (int k = 0; k < 60; k++) {
			unsigned long flags = HEAP, len = SZ_1M << rnd(9), to = len; unsigned long long t0; bool heap, fresh = false; struct callback_head *was;

			switch (rnd(6)) {
			case 0:
				if (!rnd(4)) flags = rnd(8); if (!rnd(6)) len = to = SZ_1M - 4096; if (!rnd(6)) to += 4096;
				heap = (flags & 6) == 6 && len == to && len >= SZ_1M && m.context.cohost;
				t0 = um_gc_move_begin(flags, len, to);
				if (!!t0 != heap) die("what a heap is");
				if (heap && !on && um_gc_pause && !(before && time_before(jiffies, over + 5)) && t.threads > 1 && sig.oom_score_adj <= 100 && (base == SCHED_NORMAL || base == SCHED_BATCH)) { on = fresh = true; ahead++; }
				if (on && (t.policy != SCHED_FIFO || t.rt_priority != 1 || !t.sched_reset_on_fork)) die("not ahead in its mremap()");
				was = work;	/* of a pause before this one: gc_pause_late() looks again */
				for (int j = rnd(12); j--;) { jiffies++; um_gc_pause_tick(); if (work != was && heap) die("the tick ends it in the middle of its mremap()"); }
				um_gc_pause_tick();
				um_gc_move_end(t0, to);
				if (fresh) end = jiffies + 5;
				fresh = false;
				break;
			case 1:
				um_gc_pause_end();	/* futex(), UFFDIO_COPY */
				woken += on; if (on) { before = true; over = jiffies; } on = false;
				break;
			case 2: case 3: case 4:
				jiffies += rnd(3);
				if (rnd(3)) um_gc_pause_tick();
				if (rnd(3) && work) { struct callback_head *w = work; work = NULL; w->func(w); if (on && time_after_eq(jiffies, end)) { on = false; late++; before = true; over = jiffies; } }
				break;
			case 5:				/* somebody else, or it itself, asks for something */
				if (rnd(6)) break;
				nset = 0;
				if (on) { t.policy = SCHED_FIFO; t.rt_priority = 2; t.sched_reset_on_fork = 0; um_gc_pause_end(); on = false; before = true; over = jiffies; if (nset) die("another's policy is undone"); }
				else break;
				base = SCHED_FIFO; prio = 2; reset = 0;
				break;
			}
			if (!!t.thread.gc.on != on) die(on ? "it is over too early" : "it does not end");
			if (!on && (t.policy != base || t.rt_priority != prio || t.sched_reset_on_fork != reset)) die("it is not what it was");
			if (t.nice != 4) die("its nice value");
		}
		/* and with nothing more from it, by the ticks alone */
		for (int k = 0; k < 8; k++) { jiffies++; um_gc_pause_tick(); if (work) { struct callback_head *w = work; work = NULL; w->func(w); } }
		if (t.thread.gc.on || t.policy != base) die("it does not end by itself");
	}
	/* nothing but mremap()s, each just before the time is up: half of the time at most */
	{
		struct signal_struct sig = { 0 }; struct mm_struct m = { { 1 } }; struct task_struct t = { .signal = &sig, .mm = &m, .threads = 2 }; long fifo = 0;

		current = &t; work = NULL; um_gc_pause = 1;
		for (int k = 0; k < 5000; k++) {
			um_gc_move_end(um_gc_move_begin(HEAP, SZ_1M, SZ_1M), SZ_1M); jiffies++; um_gc_pause_tick(); if (work) { struct callback_head *w = work; work = NULL; w->func(w); }
			fifo += t.policy == SCHED_FIFO;
		}
		if (fifo > 2600 || fifo < 1000) { printf("(%ld of 5000 ticks) ", fifo); die("mremap() in a loop keeps it ahead"); }
	}
	if (ahead < atol(v[1]) / 4 || !woken || !late) die("test: too little of it");
	printf("ok: %ld times ahead, %ld ended by a wake or a copy, %ld by the tick\n", ahead, woken, late);
	return 0;
}
