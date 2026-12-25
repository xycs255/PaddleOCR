/*
 * __get_kernel_nofault() and __put_kernel_nofault() of arch/um, one inside the
 * other. The SIGSEGV handler here does what segv() in arch/um/kernel/trap.c
 * does, and can first play an interrupt that reads memory itself.
 */
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <ucontext.h>

static struct { struct { void *segv_continue; } thread; } task, *current = &task;

#define barrier()		__asm__ volatile("" ::: "memory")
#define get_unaligned(p)	(*(volatile __typeof__(*(p)) *)(p))
#define put_unaligned(v, p)	(*(volatile __typeof__(*(p)) *)(p) = (v))
#include "nofault.inc"

static sigjmp_buf dead;
static void (*volatile irq)(void);	/* runs once, on top of the next fault */
static char *bad;			/* a page that is not there */
static uint64_t good[4] = { 0x1111, 0x2222, 0x3333, 0x4444 };
static int fails, irqs;

static void on_segv(int sig, siginfo_t *si, void *uc)
{
	void (*f)(void) = irq;

	if (f) {
		irq = NULL;
		irqs++;
		f();
	}
	if (!task.thread.segv_continue)
		siglongjmp(dead, 1);
	((ucontext_t *)uc)->uc_mcontext.gregs[REG_RIP] = (greg_t)task.thread.segv_continue;
	task.thread.segv_continue = NULL;
}

/* like copy_from_kernel_nofault(): several words, any of which may fault */
static __attribute__((noinline)) int rd(uint64_t *dst, const void *from, int n)
{
	const uint64_t *src = from;

	while (n--) {
		__get_kernel_nofault(dst, src, uint64_t, Efault);
		dst++;
		src++;
	}
	return 0;
Efault:
	return -14;
}

static __attribute__((noinline)) int wr(void *to, const uint64_t *src)
{
	__put_kernel_nofault(to, src, uint64_t, Efault);
	return 0;
Efault:
	return -14;
}

static void expect(const char *what, int got, int want)
{
	if (got != want || task.thread.segv_continue) {
		printf("FAIL: %s: %d, not %d, landing pad left %p\n", what, got, want, task.thread.segv_continue);
		fails++;
	}
}

static void irq_good(void)
{
	uint64_t v[4];

	if (rd(v, good, 4) || v[3] != 0x4444)
		fails++;
}

static void irq_bad(void)
{
	uint64_t v;

	if (rd(&v, bad, 1) != -14 || v)
		fails++;
}

static void irq_twice(void)	/* an interrupt on top of the interrupt's own fault */
{
	irq = irq_bad;
	irq_bad();
}

static void irq_write(void)
{
	uint64_t to = 0;

	if (wr(&to, good) || to != 0x1111 || wr(bad, good) != -14)
		fails++;
}

int main(void)
{
	static const struct { const char *name; void (*f)(void); } I[] = {
		{ "no interrupt", NULL }, { "one that reads", irq_good }, { "one whose read faults", irq_bad },
		{ "two, both fault", irq_twice }, { "one that writes", irq_write },
	};
	struct sigaction sa = { .sa_sigaction = on_segv, .sa_flags = SA_SIGINFO | SA_NODEFER };
	uint64_t v[4], *edge;
	unsigned int i;

	/* a page that is there, then one that is not */
	bad = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (bad == MAP_FAILED || mprotect(bad + 4096, 4096, PROT_NONE))
		return 2;
	bad += 4096;
	edge = (uint64_t *)bad - 2;
	edge[0] = 7, edge[1] = 8;
	sigaction(SIGSEGV, &sa, NULL);
	if (sigsetjmp(dead, 1)) {
		printf("panic: a fault without a landing pad\n");
		return 1;
	}
	for (i = 0; i < sizeof(I) / sizeof(*I); i++) {
		expect(I[i].name, rd(v, good, 4), 0);
		irq = I[i].f;
		expect(I[i].name, rd(v, bad, 1), -14);
		irq = I[i].f;
		memset(v, 0xff, sizeof(v));
		expect(I[i].name, rd(v, edge, 3), -14);
		if (v[0] != 7 || v[1] != 8 || v[2] != 0)
			fails++, printf("FAIL: %s: wrong data\n", I[i].name);
		irq = I[i].f;
		expect(I[i].name, wr(bad, good), -14);
	}
	if (irqs != 3 * 4 + 3)
		fails++, printf("FAIL: %d interrupts played\n", irqs);
	if (!fails)
		printf("nofault: ok\n");
	return fails != 0;
}
