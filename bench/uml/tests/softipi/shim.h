/* shim.h - what the pieces of arch/um/os-Linux in cut.inc need around them (softipi_test.c) */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <linux/audit.h>
#include <linux/futex.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/signalfd.h>
#include <sys/syscall.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#define NCPU 4
#define CONFIG_NR_CPUS NCPU
#define STUCK_MS 4000
#define HANDOFF 1
#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif
#define IPI_SIGNAL SIGRTMIN
#define UM_KERN_ERR ""
#define __init
#define noinline __attribute__((__noinline__))
#define barrier() __asm__ volatile("" ::: "memory")
#define IS_ENABLED(x) 0			/* no time travel here */
#define panic(...) do { fprintf(stderr, "FAIL: panic: " __VA_ARGS__); fprintf(stderr, "\n"); abort(); } while (0)

/* host calls that turning interrupts off and on made */
static unsigned long calls_made;
static void (*after_mask)(int how);	/* right after such a call: what a signal finds there */
static int counted_sigprocmask(int how, const sigset_t *set, sigset_t *old)
{
	int r;

	__atomic_add_fetch(&calls_made, 1, __ATOMIC_RELAXED);
	r = syscall(__NR_rt_sigprocmask, how, set, old, _NSIG / 8);
	if (after_mask)
		after_mask(how);
	return r;
}
#define sigprocmask counted_sigprocmask

/* g: what a signal frame has of them, R8 to EFLAGS */
#define N_GREGS (REG_EFL + 1)
struct uml_pt_regs { int is_user; long gp[2], syscall; int faultinfo; greg_t g[N_GREGS]; };
typedef mcontext_t test_mcontext;

/* the kernel's side, softipi_test.c */
void uml_ipi_handler(int vector);
int uml_ipi_idle(unsigned int vectors);
int uml_need_resched(void);
void timer_handler(int sig, void *si, void *regs);
void os_cohost_holder(int cpu, int *pid, int *tid);
void kernel_segv(void);
static void os_ipi_check_open(void);
static void os_ipi_run_noted(void);
static void os_local_ipi_enable(void);
static void os_local_ipi_disable(void);

static __thread int __curr_cpu;
static inline int uml_curr_cpu(void) { return __curr_cpu; }
static inline void os_set_curr_cpu(int cpu) { __curr_cpu = cpu; }
static inline int os_kernel_pid(void) { return getpid(); }
static pthread_t cpu_threads[NCPU];

/* off in this test: the profile, traces; the watchdog only for its place in idle_block() */
static int cohost_wd_on = 1, cohost_prof_on;
static inline void cohost_wd_let_in(void *uc) { }
/* 1: between the last look for work and the sleep: what comes now must not be slept through */
static void (*before_sleep)(void);
static inline void cohost_wd_idle(int i)
{
	if (i && before_sleep)
		before_sleep();
}
static inline void cohost_wd_irqoff(unsigned long s) { }
static inline void cohost_wd_tick(void) { }
/* nor is cohost_pin: tests/pin */
static int cohost_pin, os_pin_used;
static inline void os_cohost_pin_tick(void) { }
static inline void os_cohost_pin_idle(int i) { }
static inline void os_prof_tick(siginfo_t *si, void *mc, int off) { }
static inline void cohost_prof_replay(int cpu) { }
static inline void cohost_prof_idle(int cpu, int i) { }
#define um_trace_signals_off() ((void)0)
#define um_trace_signals_on() ((void)0)
#define block_signals_trace() block_signals()
#define unblock_signals_trace() unblock_signals()
static int cohost_dead_borrower;
static inline void cohost_death_panic(void) { }
static inline void os_crash_hard(int sig, int code, void *mc) { }
static inline void irq_deferred_done(void) { }
static inline void sigchld_handler(int sig, void *si, void *regs, void *mc) { }
static inline void sig_handler_common(int sig, void *si, void *mc, int en) { }

/* the waits of 0084 (os-Linux/cohost.c): always worth it, never too many */
struct os_spin_hist { int x; };
static inline unsigned long long os_cohost_now_ns(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000000000ULL + ts.tv_nsec;
}
#define os_spin_now() os_cohost_now_ns()
#define os_spin_ticks(us) ((us) * 1000ULL)
#define os_spin_relax() __builtin_ia32_pause()
#define os_spin_worth(h) ((void)(h), 1)
#define os_spin_lease(a, b) 0
#define os_spin_unlease(l, u) ((void)(l))
#define os_spin_learn(h, s, w, n) ((void)(s), (void)(w))
#define os_idle_polled(c, w, t) ((void)0)

/* a borrower's entries: its TPIDR_EL0 is a variable here, 1 the host's */
#define GUEST_TP 77UL
static __thread unsigned long fake_tp;
static inline unsigned long read_tp(void) { return __atomic_load_n(&fake_tp, __ATOMIC_RELAXED); }
static inline void write_tp(unsigned long v) { __atomic_store_n(&fake_tp, v, __ATOMIC_RELAXED); barrier(); }
struct os_cohost_svc {
	unsigned long tp, kirqs, slot, ret, resume;
	struct uml_pt_regs *regs;
	unsigned int in;
};
struct cohost_perproc {
	unsigned long host_tp, guest_top, entries, irqs, faults;
	struct uml_pt_regs *(*regs)(void);
	void (*syscall)(struct uml_pt_regs *r);
	void (*user_exit)(struct uml_pt_regs *r);
	int (*fault)(unsigned long addr, unsigned long ip, int is_write);
	int (*kfault)(unsigned long addr, unsigned long ip);
	void (*relay)(int sig, int code, unsigned long addr, struct uml_pt_regs *r);
	int async, kdepth, crash;
	unsigned long kf_addr, kf_pc, kf_entries, kf_n;
	long leave_code;
	jmp_buf leave;
	sigset_t leave_mask;
	struct os_cohost_svc svc;
};
static __thread struct cohost_perproc *my_pp, *self_pp;
static inline struct cohost_perproc *entry_pp(void) { return my_pp; }
static struct uml_pt_regs *my_regs(void)
{
	static __thread struct uml_pt_regs r;

	return &r;
}
/* The guest's code is one section (softipi_test.c): below guest_top there, all else is the kernel's */
#define GUEST __attribute__((section("guest"), __noinline__, __noclone__))
extern char __start_guest[], __stop_guest[];
static inline int in_guest(unsigned long pc)
{
	return pc >= (unsigned long) __start_guest && pc < (unsigned long) __stop_guest;
}
/* ipi_open says the IPI is let in: is it? In every entry, once it is on the host's TLS */
static void check_mark(const char *where);

/* cohost_svc=, a system call by a branch. Its assembly is not here, guest_svc() stands for it */
#define COHOST_SVC_OFF offsetof(struct cohost_perproc, svc)
#define svc_of(pp) (&(pp)->svc)
#define cohost_svc_on 1
static int cohost_svc_ready(struct uml_pt_regs *r, unsigned long ret, unsigned long slot, unsigned long *resume);
#define cohost_svc_begin(r, slot) ((void)(r), 0UL)
#define cohost_svc_drop() ((void)0)
#define cohost_svc_slow(r) ((void)0)
#define cohost_svc_redo(pp, mc) ((void)0)
#define cohost_svc_undo(s, mc) ((void)0)
#define cohost_bad_sigsys(si, uc, top) panic("a SIGSYS that is none: code %d", (si)->si_code)
#define cohost_guest_jumped(pp, mc, tp) 0
#define get_regs_from_mc(r, mc) (check_mark("an entry"), (void) memcpy((r)->g, (mc)->gregs, sizeof((r)->g)))
#define get_fp_from_mc(r, mc) ((void)(r))
#define put_fp_to_mc(r, mc) ((void)(r))
#define get_mc_from_regs(r, mc, x) ((void) memcpy((mc)->gregs, (r)->g, sizeof((r)->g)))
#define GET_FAULTINFO_FROM_MC(f, mc) ((void)(f))
#define um_mc_find_esr(mc) 0UL
#define UM_ESR_IS_WRITE(esr) 0
#define REGS_TLS(gp) ((gp)[0])
#define UPT_SYSCALL_NR(r) ((r)->syscall)
#define cohost_canary_check(pp) ((void)0)
#define cohost_bpf_fixup(a, pc, mc, e) 0
#define cohost_nofault_target() 0UL
#define OS_CRASH_LOST 0
#define OS_CRASH_JUMP 1
#define os_crash_mc(...) 1
#define KF_AGAIN 1000000000
#define KF_DEEP 8
void os_cohost_leave(long code) __attribute__((noreturn));
static unsigned long early_irqs;

static void kernel_fault(void) { syscall(__NR_tgkill, getpid(), gettid(), SIGSEGV); }

static void timer_alarm_handler(int sig, siginfo_t *si, mcontext_t *mc);
static void timer_real_alarm_handler(mcontext_t *mc);
static void segv_(int sig, siginfo_t *si, mcontext_t *mc) { kernel_segv(); }
static void (*handlers[_NSIG])(int sig, siginfo_t *si, mcontext_t *mc) = {
	[SIGSEGV] = segv_, [SIGALRM] = timer_alarm_handler,
};

#include "cut.inc"
