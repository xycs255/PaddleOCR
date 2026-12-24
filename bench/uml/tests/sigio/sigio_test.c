/*
 * sigio_test.c - one SIGIO with events of several devices, and what a softirq in between does to
 * them (see check-sigio.sh). From arch/um/kernel/irq.c, cut out as they are: irq_io_loop() to
 * sigio_handler(), and do_IRQ(); arch/um/os-Linux/irq.c is there as a whole. The host's epoll is the
 * real one, the devices are eventfds, and an interrupt handler reads its device empty.
 *
 * What matters is as in the kernel: the last irq_exit() runs the softirq that a handler raised, with
 * interrupts on, and what is on its way comes in right then.
 */
#define _GNU_SOURCE
#include <errno.h>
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
#define DEFINE_RAW_SPINLOCK(n) int n __attribute__((unused))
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
	printf("sigio_test: %d checks, %d failed\n", checks, fails);
	return fails ? 1 : 0;
}
