// SPDX-License-Identifier: GPL-2.0
/* check-crash.sh: what becomes of a fault at a pc of the kernel's, in a borrower */
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <crash.h>

#define COHOST_ENTRY_SIZE 0x10000UL
#define TOP 0x4fc0000000UL	/* guest_top */

struct uml_pt_regs;
typedef struct { unsigned long sp, pc; } kmc_t;
#define mcontext_t kmc_t
struct cohost_perproc {
	unsigned long host_tp, entries;
	int (*kfault)(unsigned long addr, unsigned long ip);
	void (*user_exit)(struct uml_pt_regs *r);
	void (*relay)(int sig, int code, unsigned long addr, struct uml_pt_regs *r);
	int kdepth, kf_n;
	unsigned long kf_addr, kf_pc, kf_entries;
	int crash;
};
static int cohost_svc_on;
static char stub[64];
#define cohost_svc_lo stub
#define cohost_svc_restart (stub + 40)

static unsigned long nofault;
static unsigned long cohost_nofault_target(void) { unsigned long t = nofault; nofault = 0; return t; }

/* no JIT in this test; bpfjit has the cases with one */
static int cohost_bpf_fixup(unsigned long addr, unsigned long pc, void *mc, int mapped) { return 0; }

static int reports;
static long last_err;
int os_crash_mc(int kind, const char *what, int sig, int code, long err, const void *mc)
{
	last_err = err;
	return ++reports;
}

static int ipi_open;		/* 0130, tests/softipi */
#include "cohost_part.inc"

#define CHECK(x) do { if (!(x)) { printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #x); exit(1); } } while (0)

static int answer, calls;
static struct cohost_perproc *nest;
static int kfault(unsigned long addr, unsigned long ip)
{
	calls++;
	if (nest) {		/* the handler itself faults, for ever */
		siginfo_t si = { .si_addr = (void *) (addr + 1) };
		kmc_t mc = { 1, TOP + 4 };

		return cohost_kernel_fault(nest, SIGSEGV, &si, &mc);
	}
	return answer;
}
static void user_exit(struct uml_pt_regs *r) { }
static void relay(int sig, int code, unsigned long addr, struct uml_pt_regs *r) { }

int main(void)
{
	static struct cohost_perproc stack[2 * COHOST_ENTRY_SIZE / sizeof(struct cohost_perproc)];
	struct cohost_perproc *pp = stack;
	siginfo_t si = { .si_addr = (void *) 0x5f00001000UL };
	kmc_t mc = { (unsigned long) pp + 0x8000, TOP + 0x1000 };
	int i, n;

	pp->host_tp = 7;
	pp->kfault = kfault;
	pp->user_exit = user_exit;
	pp->relay = relay;

	/* whose pc is it? */
	mc.sp = 0x7ff0000000UL;
	CHECK(!cohost_guest_jumped(pp, &mc, 7));	/* the host's TLS: kernel code */
	CHECK(cohost_guest_jumped(pp, &mc, 8));
	mc.sp = (unsigned long) pp + 0x8000;
	CHECK(!cohost_guest_jumped(pp, &mc, 8));	/* the first instructions of a handler */
	mc.sp = (unsigned long) pp + COHOST_ENTRY_SIZE;
	CHECK(cohost_guest_jumped(pp, &mc, 8));
	mc.pc = (unsigned long) stub + 8;
	CHECK(cohost_guest_jumped(pp, &mc, 8));
	cohost_svc_on = 1;
	CHECK(!cohost_guest_jumped(pp, &mc, 8));	/* the stub of cohost_svc= has the guest's TLS */
	mc.pc = (unsigned long) stub + 60;
	CHECK(cohost_guest_jumped(pp, &mc, 8));
	cohost_svc_on = 0;
	pp->relay = NULL;
	CHECK(!cohost_guest_jumped(pp, &mc, 8));	/* the prototypes: nobody to give it to */
	pp->relay = relay;

	/* resolved: no report; the same fault may come again, in another syscall */
	mc.pc = TOP + 0x1000;
	for (i = 0; i < 3 * KF_AGAIN; i++) {
		pp->entries = i / 1000;
		CHECK(!cohost_kernel_fault(pp, SIGSEGV, &si, &mc));
	}
	CHECK(!reports && calls == 3 * KF_AGAIN && mc.pc == TOP + 0x1000);
	/* or in turns with another one */
	for (i = 0; i < 3 * KF_AGAIN; i++) {
		si.si_addr = (void *) (0x5f00001000UL + (i & 1) * 4096);
		CHECK(!cohost_kernel_fault(pp, SIGSEGV, &si, &mc));
	}
	CHECK(!reports);
	/* but not for ever */
	for (n = 0; !cohost_kernel_fault(pp, SIGSEGV, &si, &mc); n++)
		CHECK(n < 2 * KF_AGAIN);
	CHECK(reports == 1 && last_err == -ELOOP && pp->crash == 1);

	/* not resolved */
	answer = -EFAULT;
	CHECK(cohost_kernel_fault(pp, SIGSEGV, &si, &mc) == -EFAULT);
	CHECK(reports == 2 && last_err == -EFAULT && pp->crash == 2);
	/* the code asked: it goes on at its landing pad, once */
	nofault = 0x1234;
	CHECK(!cohost_kernel_fault(pp, SIGSEGV, &si, &mc) && mc.pc == 0x1234 && reports == 2);
	CHECK(cohost_kernel_fault(pp, SIGSEGV, &si, &mc) && reports == 3);
	/* the host's own failure is no answer for it, nor is a SIGBUS */
	answer = -ENOMEM;
	nofault = 0x1234;
	CHECK(cohost_kernel_fault(pp, SIGSEGV, &si, &mc) == -ENOMEM && nofault);
	answer = -EFAULT;
	CHECK(cohost_kernel_fault(pp, SIGBUS, &si, &mc) && nofault);
	nofault = 0;

	/* a handler that faults in itself is stopped; each depth is counted back */
	answer = 0;
	nest = pp;
	calls = reports = 0;
	CHECK(cohost_kernel_fault(pp, SIGSEGV, &si, &mc));
	CHECK(calls == KF_DEEP && reports >= 1 && !pp->kdepth);
	nest = NULL;
	pp->kfault = NULL;
	CHECK(cohost_kernel_fault(pp, SIGSEGV, &si, &mc) == -ENOSYS);
	printf("decisions ok\n");
	return 0;
}
