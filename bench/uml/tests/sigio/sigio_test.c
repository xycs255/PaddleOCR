/*
 * sigio_test.c - one SIGIO with events of several devices, and what a softirq in between does to
 * them (see check-sigio.sh). From arch/um/kernel/irq.c, cut out as they are: irq_io_loop() to
 * sigio_handler(), and do_IRQ(); arch/um/os-Linux/irq.c is there as a whole. The host's epoll is the
 * real one, the devices are eventfds, and an interrupt handler reads its device empty.
 *
 * The other half is patch 0232: another CPU takes a fd away (activate_fd() to deactivate_fd(), cut out, too) while this one
 * still has its event from epoll. The address sanitizer sees whether the entry was given back to the allocator.
 *
 * What matters is as in the kernel: the last irq_exit() runs the softirq that a handler raised, with
 * interrupts on, and what is on its way comes in right then.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <unistd.h>
#include <irq_user.h>
#include <os.h>

static int fails, checks;
#define T(c, ...) do { \
	checks++; \
	if (!(c)) { \
		fails++; \
		printf("  FAIL %s:%d %s: ", __func__, __LINE__, #c); \
		printf(__VA_ARGS__); \
		printf("\n"); \
	} \
} while (0)

/* ---- the kernel around it ---- */

struct list_head { struct list_head *next, *prev; };
struct uml_pt_regs { int x; };
struct pt_regs { struct uml_pt_regs regs; };
#define DEFINE_RAW_SPINLOCK(n) pthread_mutex_t n __attribute__((unused)) = PTHREAD_MUTEX_INITIALIZER
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define smp_store_release(p, v) __atomic_store_n(p, v, __ATOMIC_RELEASE)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), v, __ATOMIC_RELAXED)
#define LIST_HEAD(n) struct list_head n __attribute__((unused)) = { &(n), &(n) }
#define UM_LAST_SIGNAL_IRQ 64
#define DECLARE_BITMAP(n, b) unsigned long n[(b) / 64] __attribute__((unused))
#define um_irq_timetravel_handler_used() false
#define mark_sigio_pending() ((void)0)
static void free_irqs(void) {}

static int preempts, hardirqs;
static void (*softirq)(void);		/* raised */
#define preempt_disable() (preempts++)
#define preempt_enable() (preempts--)
static struct pt_regs *cur_regs;
static struct pt_regs *set_irq_regs(struct pt_regs *r)
{
	struct pt_regs *old = cur_regs;

	cur_regs = r;
	return old;
}
static void irq_enter(void) { hardirqs++; }
static void irq_exit(void)
{
	static bool in_softirq;
	void (*fn)(void);

	if (--hardirqs || in_softirq)
		return;
	in_softirq = true;
	while ((fn = softirq)) {
		softirq = NULL;
		fn();
	}
	in_softirq = false;
}
static void generic_handle_irq(int irq);
unsigned int do_IRQ(int irq, struct uml_pt_regs *regs);

#include "irq_part.inc"

/* ---- where entries come and go ---- */

#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define list_empty(h) ((h)->next == (h))
#define list_first_entry_or_null(h, t, m) (list_empty(h) ? NULL : container_of((h)->next, t, m))
#define list_for_each_entry(p, h, m) for (p = container_of((h)->next, __typeof__(*p), m); &p->m != (h); p = container_of(p->m.next, __typeof__(*p), m))
static void list_add(struct list_head *n, struct list_head *h) { n->next = h->next; n->prev = h; h->next->prev = n; h->next = n; }
static void list_add_tail(struct list_head *n, struct list_head *h) { list_add(n, h->prev); }
static void list_del(struct list_head *n) { n->prev->next = n->next; n->next->prev = n->prev; n->next = n->prev = NULL; }
static inline void list_move(struct list_head *n, struct list_head *h) { list_del(n); list_add(n, h); }
#define lockdep_assert_held(l) ((void)0)
#define raw_spin_lock(l) pthread_mutex_lock(l)
#define raw_spin_unlock(l) pthread_mutex_unlock(l)
#define raw_spin_lock_irqsave(l, f) ((f) = 0, pthread_mutex_lock(l))
#define raw_spin_unlock_irqrestore(l, f) ((void)(f), pthread_mutex_unlock(l))
#define local_irq_restore(f) ((void)(f))
#define GFP_ATOMIC 0
static int allocs;
#define kzalloc_obj(x, f) (allocs++, (__typeof__(x) *)calloc(1, sizeof(x)))
static inline void kfree(void *p) { free(p); }
#define WARN_ON(c) ({ bool c_ = c; T(!c_, "a warning"); c_; })
#define EXPORT_SYMBOL(x)
#define os_set_fd_async(fd) 0
#define maybe_sigio_broken(fd) ((void)0)
#define ignore_sigio_fd(fd) ((void)0)
struct time_travel_event;
void free_irq_by_fd(int fd);
void deactivate_fd(int fd, int irqnum);
#include "irq_act.inc"

/* ---- devices ---- */

#define NDEV 80			/* more than one epoll_wait() has room for */
static struct irq_entry dev[NDEV];
static int handled[NDEV], got[NDEV], n_irq;
static void (*on_irq)(int d);

static void generic_handle_irq(int irq)
{
	uint64_t v;

	T(hardirqs > 0, "irq %d not in an interrupt", irq);
	handled[irq]++;
	n_irq++;
	if (read(dev[irq].fd, &v, 8) == 8)
		got[irq] += v;
	if (on_irq)
		on_irq(irq);
}

static void ring(int d)
{
	uint64_t one = 1;

	if (write(dev[d].fd, &one, 8) != 8)
		abort();
}

static void start(void (*fn)(int))
{
	memset(handled, 0, sizeof(handled));
	memset(got, 0, sizeof(got));
	n_irq = 0;
	on_irq = fn;
	softirq = NULL;
}

static void sigio(void)
{
	struct uml_pt_regs r = { 0 };

	sigio_handler(0, NULL, &r, NULL);
}

static void end(void)
{
	T(!hardirqs && !preempts && !softirq, "%d %d", hardirqs, preempts);
	on_irq = NULL;
}

/* a SIGIO for two other devices comes in the softirq of the first one's interrupt */
static int softirqs;
static void soft_two(void)
{
	T(!hardirqs, "a softirq inside an interrupt");
	softirqs++;
	ring(2);
	ring(3);
	sigio();
}
static void raise_two(int d) { if (!d) softirq = soft_two; }

static void t_nested(void)
{
	int i;

	start(raise_two);
	softirqs = 0;
	ring(0);
	ring(1);
	sigio();
	for (i = 0; i < 4; i++)
		T(got[i] == 1 && handled[i] == 1, "device %d: handled %d times, got %d of 1", i, handled[i], got[i]);
	T(softirqs == 1, "%d", softirqs);
	end();
}

/* the same with as many devices as the array has room for, and more, and always another SIGIO */
static void soft_all(void)
{
	int i;

	if (++softirqs > 3)
		return;
	for (i = 0; i < NDEV; i++)
		ring(i);
	sigio();
}
static void raise_all(int d) { (void)d; softirq = soft_all; }

static void t_full(void)
{
	int i;

	start(raise_all);
	softirqs = 0;
	for (i = 0; i < NDEV; i++)
		ring(i);
	sigio();
	for (i = 0; i < NDEV; i++)
		T(got[i] == 4, "device %d got %d of 4", i, got[i]);
	end();
}

/* a device that rings again in each of its interrupts must not keep the softirqs away */
static int rings, rung_at_softirq;
static void soft_note(void) { if (!rung_at_softirq) rung_at_softirq = rings; }
static void ring_again(int d)
{
	softirq = soft_note;
	if (++rings < 1000)
		ring(d);
}

static void t_flood(void)
{
	start(ring_again);
	rings = rung_at_softirq = 0;
	ring(5);
	sigio();
	T(rings == 1000 && got[5] == 1000, "%d %d", rings, got[5]);
	T(rung_at_softirq == 1, "the first softirq after %d interrupts", rung_at_softirq);
	end();
}

/* CPU 0 is lent: the borrower's IPI handler calls sigio_handler() in an interrupt of its own */
static void t_forwarded(void)
{
	int i;

	start(raise_two);
	softirqs = 0;
	ring(0);
	ring(1);
	irq_enter();
	sigio();
	T(!softirqs, "a softirq inside the IPI");
	irq_exit();
	for (i = 0; i < 4; i++)
		T(got[i] == 1, "device %d got %d of 1", i, got[i]);
	end();
}

/* suspended: nothing is looked at, and it is all there afterwards */
static void t_suspended(void)
{
	start(NULL);
	irqs_suspended = true;
	ring(1);
	sigio();
	T(!n_irq, "%d", n_irq);
	irqs_suspended = false;
	sigio();
	T(got[1] == 1, "%d", got[1]);
	end();
}

/* ---- patch 0232: a fd goes away while its event is being looked at ---- */

#define NAFD 6
static int afd[NAFD];		/* irq 0 ..: the devices above lend their numbers */
static void add_(int i) { T(!activate_fd(i, afd[i], IRQ_READ, &afd[i], NULL), "activate %d", i); }
static void take(int i, int way)
{
	if (way == 0)
		free_irq_by_irq_and_dev(i, &afd[i]);
	else if (way == 1)
		deactivate_fd(afd[i], i);
	else
		free_irq_by_fd(afd[i]);
}
static int count(struct list_head *h)
{
	struct list_head *p;
	int n = 0;

	for (p = h->next; p != h; p = p->next)
		n++;
	return n;
}
static int way, reuse, killer;
/* the first of them to be handled: meanwhile another CPU takes the other two away, and perhaps opens something else */
static void take_others(int d)
{
	if (killer >= 0 || d > 2)
		return;
	killer = d;
	for (int i = 0; i < 3; i++)
		if (i != d)
			take(i, way);
	if (reuse) {
		add_(3);
		add_(4);
	}
}
static void t_taken(void)
{
	for (int i = 0; i < 3; i++)
		dev[i].fd = afd[i];
	for (way = 0; way < 3; way++)
		for (reuse = 0; reuse < 2; reuse++) {
			int other = 0;

			for (int i = 0; i < 3; i++)
				add_(i);
			start(take_others);
			killer = -1;
			for (int i = 0; i < 3; i++)
				ring(i);
			sigio();
			T(killer >= 0 && handled[killer] == 1, "%d", killer);
			for (int i = 0; i < 3; i++)
				other += i == killer ? 0 : handled[i];
			T(!other, "way %d: %d interrupts of fds that are gone", way, other);
			T(handled[3] <= 1 && handled[4] <= 1, "way %d: %d %d interrupts for nothing", way, handled[3], handled[4]);
			if (reuse) {	/* and the new ones work */
				int was = handled[3];

				T(count(&active_fds) == 3, "%d", count(&active_fds));
				ring(3);
				sigio();
				T(handled[3] == was + 1 && got[3] == 1, "%d %d", handled[3], got[3]);
				take(3, way);
				take(4, way);
				ring(3);
				sigio();
				T(handled[3] == was + 1, "handled after it was taken away");
			}
			take(killer, way);
			T(!count(&active_fds) && count(&free_entries) == 3, "%d %d", count(&active_fds), count(&free_entries));
			end();
			for (int i = 0; i < 5; i++) {	/* read them empty */
				uint64_t v;

				T(read(afd[i], &v, 8) == 8 || errno == EAGAIN, "%d", i);
			}
		}
	T(allocs == 3, "%d entries for 3 fds at a time", allocs);
}

/* a fd for reading and writing is one entry: it stays until both are gone, and comes back clean */
static void t_two_types(void)
{
	struct irq_entry *e;

	add_(0);
	T(!activate_fd(1, afd[0], IRQ_WRITE, &afd[1], NULL), "write");
	T(count(&active_fds) == 1, "%d", count(&active_fds));
	free_irq_by_irq_and_dev(0, &afd[0]);
	T(count(&active_fds) == 1, "%d", count(&active_fds));
	free_irq_by_irq_and_dev(1, &afd[1]);
	T(count(&active_fds) == 0, "%d", count(&active_fds));
	e = container_of(free_entries.next, struct irq_entry, list);
	e->suspended = e->sigio_workaround = e->reg[IRQ_READ].wakeup = true;	/* as suspend leaves it */
	add_(5);
	T(container_of(active_fds.next, struct irq_entry, list) == e, "not the same");
	T(!e->suspended && !e->sigio_workaround && !e->reg[IRQ_READ].wakeup && !e->reg[IRQ_WRITE].events && e->fd == afd[5], "not clean");
	take(5, 0);
	free_irq_by_fd(afd[5]);		/* not there any more */
	deactivate_fd(afd[5], 5);
	T(!count(&active_fds) && count(&free_entries) == 3, "%d", count(&free_entries));
}

static bool stop;
static void *other_cpu(void *x)
{
	unsigned int r = 1;

	(void)x;
	while (!__atomic_load_n(&stop, __ATOMIC_RELAXED)) {
		int i = (r = r * 1103515245 + 12345) >> 16 & 1, w = (r >> 20) % 3;

		take(i, w);
		if (r >> 31)
			sched_yield();
		add_(i);
	}
	return NULL;
}
static void t_race(void)
{
	pthread_t t;

	start(NULL);
	dev[1].fd = afd[1];
	add_(0);
	add_(1);
	add_(2);
	stop = false;
	pthread_create(&t, NULL, other_cpu, NULL);
	for (int i = 0; i < 60000; i++) {
		ring(0);
		ring(1);
		ring(2);
		sigio();
	}
	__atomic_store_n(&stop, true, __ATOMIC_RELAXED);
	pthread_join(t, NULL);
	sigio();
	T(got[2] == 60000, "the one that stayed: %d of 60000", got[2]);
	T(handled[0] > 100 && handled[1] > 100, "%d %d", handled[0], handled[1]);
	T(allocs == 3, "%d", allocs);
	end();
}

int main(void)
{
	int i;

	setvbuf(stdout, NULL, _IOLBF, 0);
	T(os_setup_epoll() >= 0, "epoll");
	for (i = 0; i < NDEV; i++) {
		dev[i].fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
		dev[i].reg[IRQ_READ] = (struct irq_reg) { .irq = i, .events = os_event_mask(IRQ_READ), .active = true };
		T(!os_add_epoll_fd(dev[i].reg[IRQ_READ].events, dev[i].fd, &dev[i]), "add %d", i);
	}
	t_nested();
	t_full();
	t_flood();
	t_forwarded();
	t_suspended();
	for (i = 0; i < NDEV; i++)
		close(dev[i].fd);	/* gone from epoll, too */
	for (i = 0; i < NAFD; i++)
		dev[i].fd = afd[i] = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
	t_taken();
	t_two_types();
	t_race();
	printf("sigio_test: %d checks, %d failed\n", checks, fails);
	return fails ? 1 : 0;
}
