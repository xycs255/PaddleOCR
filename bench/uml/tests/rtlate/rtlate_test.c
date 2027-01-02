/*
 * rtlate_test.c - um_rt_take() of kernel/sched/rt.c (um_fifo_ui=1), cut out as it is: run queues with real-time tasks in any state,
 * and a CPU that is about to pick a task, or has a tick. Right only if
 *  - every lock it took is given back and its own stays taken; one that somebody has is not waited for;
 *  - a task moves whole, once, only under both locks, and only if it may run here, is on no CPU, is not tied to its own, has a higher
 *    priority than what is here, and has waited for 100 us or there is nothing else to run here;
 *  - a tick (look) moves nothing, and says yes exactly when a pick would find one;
 *  - it says no only if there is none, but for run queues whose lock is taken.
 * usage: rtlate_test <rounds>
 */
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
typedef unsigned long long u64; typedef long long s64;
#define NC 8
#define NT 12
#define NSEC_PER_USEC 1000ULL
#define likely(x) (x)
#define READ_ONCE(x) (x)
#define smp_rmb() do { } while (0)
static void die(const char *m) { printf("FAIL: %s\n", m); exit(1); }
struct rd { unsigned long rto_mask[1]; };
struct task_struct { int prio, on_cpu, migration_disabled, cpu, queued; unsigned long cpus_mask; struct { u64 last_queued; } sched_info; struct task_struct *next; };
struct rq { int cpu, online, lock; u64 clock; struct rd *rd; struct { int dl_nr_running; } dl; struct { unsigned h_nr_runnable; } cfs; int stop;
	struct { unsigned rt_nr_running; struct { int curr, next; } highest_prio; struct task_struct *pushable_tasks; } rt; };
static struct rd rd; static struct rq rqs[NC]; static struct task_struct ts[NT]; static int active, moved;
#define cpu_rq(c) (&rqs[c])
#define cpu_active(c) (active >> (c) & 1)
#define rt_overloaded(rq) ((rq)->rd->rto_mask[0] != 0)
#define sched_stop_runnable(rq) ((rq)->stop)
#define rq_clock(rq) ((rq)->clock)
#define is_migration_disabled(p) ((p)->migration_disabled)
#define task_is_pushable(rq, p, c) (!(p)->on_cpu && (p)->cpus_mask >> (c) & 1)
#define lockdep_assert_rq_held(rq) do { if ((rq)->lock != 1) die("the run queue is not locked"); } while (0)
#define for_each_cpu_wrap(c, m, s) for (int i_ = 0; i_ < NC; i_++) if (c = (s + i_) % NC, *(m) >> c & 1)
#define plist_for_each_entry(p, head, m) for (p = *(head); p; p = p->next)
static bool raw_spin_rq_trylock(struct rq *rq) { if (rq->lock) return false; rq->lock = 1; return true; }
static void raw_spin_rq_unlock(struct rq *rq) { if (rq->lock != 1) die("gives back a lock it has not got"); rq->lock = 0; }
static void fix(struct rq *rq)	/* what dequeue and enqueue keep right */
{
	struct task_struct **at = &rq->rt.pushable_tasks; int prio;

	*at = NULL; rq->rt.rt_nr_running = 0; rq->rt.highest_prio.curr = 99;
	for (prio = 0; prio < 99; prio++)
		for (int i = 0; i < NT; i++) if (ts[i].queued && ts[i].cpu == rq->cpu && ts[i].prio == prio) {
			rq->rt.rt_nr_running++; if (rq->rt.highest_prio.curr == 99) rq->rt.highest_prio.curr = prio;
			if (!ts[i].on_cpu) { *at = &ts[i]; at = &ts[i].next; *at = NULL; }
		}
	rq->rt.highest_prio.next = rq->rt.pushable_tasks ? rq->rt.pushable_tasks->prio : 99;
	if (rq->rt.pushable_tasks) rd.rto_mask[0] |= 1UL << rq->cpu; else rd.rto_mask[0] &= ~(1UL << rq->cpu);
}
static void deactivate_task(struct rq *rq, struct task_struct *p, int f) { lockdep_assert_rq_held(rq); if (!p->queued || p->cpu != rq->cpu || f) die("not a task of that run queue"); p->queued = 0; fix(rq); }
static void set_task_cpu(struct task_struct *p, int cpu) { if (p->queued) die("changes its CPU while it is queued"); p->cpu = cpu; }
static void activate_task(struct rq *rq, struct task_struct *p, int f) { lockdep_assert_rq_held(rq); if (p->queued || p->cpu != rq->cpu || f) die("queued on another CPU than it is on"); p->queued = 1; moved++; fix(rq); }
#include "take.inc"
static unsigned long rs = 88172645463325252UL; static unsigned long rnd(unsigned long n) { rs ^= rs << 13; rs ^= rs >> 7; rs ^= rs << 17; return (rs >> 11) % n; }
int main(int c, char **v)
{
	long took = 0, none = 0;

	for (long n = atol(v[1]); n--;) {
		struct rq *me = &rqs[rnd(NC)], was_me; struct task_struct was[NT]; int held[NC], want = 0, best; bool idle, got, look;

		memset(ts, 0, sizeof(ts)); rd.rto_mask[0] = 0; active = rnd(20) ? 255 : rnd(256);
		for (int i = 0; i < NC; i++) rqs[i] = (struct rq) { .cpu = i, .online = !!rnd(40), .rd = &rd, .clock = 1000000 + rnd(200000), .cfs.h_nr_runnable = rnd(3), .dl.dl_nr_running = !rnd(20), .stop = !rnd(30) };
		for (int i = rnd(NT); i--;) ts[i] = (struct task_struct) { .prio = 95 + rnd(4), .queued = 1, .cpu = rnd(NC), .cpus_mask = rnd(4) ? 255 : rnd(256), .migration_disabled = !rnd(10), .sched_info.last_queued = 1000000 + rnd(200000) };
		for (int i = 0; i < NT; i++) if (ts[i].queued && !rnd(4)) { int k; for (k = 0; k < NT && !(ts[k].on_cpu && ts[k].cpu == ts[i].cpu); k++) ; ts[i].on_cpu = k == NT; }
		for (int i = 0; i < NC; i++) { rqs[i].lock = &rqs[i] != me && !rnd(6); held[i] = rqs[i].lock; fix(&rqs[i]); }
		me->lock = 1; best = me->rt.highest_prio.curr; look = rnd(2); idle = !look && !me->cfs.h_nr_runnable && !me->rt.rt_nr_running;
		for (int i = 0; i < NT; i++) want |= ts[i].queued && ts[i].cpu != me->cpu && !held[ts[i].cpu] && !ts[i].on_cpu && !ts[i].migration_disabled && ts[i].cpus_mask >> me->cpu & 1 &&
			ts[i].prio < best && (idle || (s64) (me->clock - ts[i].sched_info.last_queued) >= 100000);
		want = want && me->online && cpu_active(me->cpu) && !me->dl.dl_nr_running && !me->stop;
		memcpy(was, ts, sizeof(ts)); was_me = *me; moved = 0;
		got = um_rt_take(me, look);
		if (got != want) die(got ? "takes one that it must not" : "leaves one that waits");
		if (moved != (got && !look)) die("moves more or less than it says");
		for (int i = 0; i < NC; i++) if (rqs[i].lock != (&rqs[i] == me ? 1 : held[i])) die("a lock is not as it was");
		for (int i = 0; i < NT; i++) {
			if (ts[i].queued != was[i].queued) die("a task is lost");
			if (ts[i].cpu == was[i].cpu) continue;
			if (ts[i].cpu != me->cpu || was[i].on_cpu || was[i].migration_disabled || !(was[i].cpus_mask >> me->cpu & 1) || was[i].prio >= best ||
			    !(idle || (s64) (was_me.clock - was[i].sched_info.last_queued) >= 100000)) die("the wrong one");
			if (me->rt.highest_prio.curr != ts[i].prio) die("what it took is not what comes next");
		}
		if (got) took++; else none++;
	}
	printf("ok: %ld with one, %ld without\n", took, none);
	return 0;
}
