// SPDX-License-Identifier: GPL-2.0
/*
 * check-crash.sh: what becomes of a co-hosted task whose kernel code failed (kernel/cohost.c:
 * cohost_oops()), and the way back when its exit fails as well (os-Linux/cohost.c:
 * os_cohost_guard(), os_cohost_leave()). The kernel around them is made up.
 */
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <longjmp.h>
#include <errno.h>

#undef _NSIG
#define _NSIG 64
#define __noreturn __attribute__((noreturn))
typedef _Bool bool;
#define true 1
#define false 0
#define PF_EXITING 4
#define PREEMPT_ENABLED 0

struct cohost_perproc { jmp_buf leave; unsigned long leave_mask; long leave_code; int kdepth; };
static struct cohost_perproc pp0, *self_pp = &pp0;
static struct task { unsigned int flags; const char *comm; } task, *current = &task;
static int irq, irqs_off, preempt, exit_fails, fail_early;
static int lost, exits, dead;
static char said[256];
static jmp_buf out;

#define in_interrupt() irq
#define in_atomic() (preempt != 0)
#define irqs_disabled() irqs_off
static void local_irq_enable(void) { irqs_off = 0; }
static void preempt_count_set(int n) { preempt = n; }
static int task_pid_nr(struct task *t) { return 433; }
static int os_cohost_crash_no(void) { return 7; }
static void cohost_lost(const char *step, long err)
{
	lost++;
	snprintf(said + strlen(said), sizeof(said) - strlen(said), "%s:%ld ", step, err);
}
static void __noreturn panic(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(said, sizeof(said), fmt, ap);
	va_end(ap);
	longjmp(out, 2);
}
static void __noreturn make_task_dead(int sig)
{
	dead++;
	longjmp(out, 1);
}
static void __noreturn do_group_exit(int sig);
void os_cohost_leave(long code) __noreturn;

static __thread int ipi_open;	/* 0130, tests/softipi */
#define barrier() __asm__ volatile("" ::: "memory")
#include "oops_part.inc"

/* as much stack as the real one uses: whatever os_cohost_run_guest() had there is overwritten */
static __attribute__((noinline)) void scribble(void)
{
	volatile char b[8192];

	memset((void *) b, 0x5a, sizeof(b));
}

static void __noreturn do_group_exit(int sig)
{
	exits++;
	scribble();
	if (!fail_early)
		current->flags |= PF_EXITING;
	if (exit_fails)
		os_cohost_leave(-1011);
	longjmp(out, 3);
}

#define CHECK(x) do { if (!(x)) { printf("FAIL %s:%d: %s (%s)\n", __FILE__, __LINE__, #x, said); exit(1); } } while (0)

static int run(const char *step, long err)
{
	int how;

	lost = exits = dead = 0;
	said[0] = 0;
	how = setjmp(out);
	if (!how)
		cohost_oops(step, err);
	return how;
}

int main(void)
{
	sigset_t usr, now;

	/* the plain case: one exit, all that was off is on again */
	irqs_off = preempt = 1;
	CHECK(run("run", -1011) == 3);
	CHECK(exits == 1 && !dead && lost == 1 && !irqs_off && !preempt);

	/* its exit fails too: back to a frame that is there, no second exit */
	exit_fails = 1;
	task.flags = 0;
	sigemptyset(&usr);
	sigaddset(&usr, SIGUSR1);
	sigprocmask(SIG_BLOCK, &usr, NULL);
	CHECK(run("thread", -1011) == 1);
	CHECK(exits == 1 && dead == 1 && !strcmp(said, "thread:-1011 exit:-1011 "));
	sigprocmask(SIG_BLOCK, NULL, &now);
	CHECK(sigismember(&now, SIGUSR1) == 1 && sigismember(&now, SIGUSR2) == 0);

	/* before it was marked as exiting: not again either */
	task.flags = 0;
	fail_early = 1;
	CHECK(run("run", -1007) == 1);
	CHECK(exits == 1 && dead == 1 && (task.flags & PF_EXITING));

	/* it was on its way out when it failed, by a system call of the guest's */
	fail_early = 0;
	task.flags = PF_EXITING;
	CHECK(run("run", -1011) == 1);
	CHECK(!exits && dead == 1 && lost == 1);

	/* an interrupt is not the task's to give up */
	task.flags = 0;
	irq = 1;
	CHECK(run("run", -1011) == 2);
	CHECK(!exits && !dead && strstr(said, "in an interrupt: step=run err=-1011, fault #7"));
	printf("ok: a failed task exits once, or is left alone; an interrupt that fails ends the kernel\n");
	return 0;
}
