/* shim.h - what the pieces of arch/um in cut.inc need around them (idlewake_test.c) */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/signalfd.h>
#include <sys/syscall.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#define NCPU 8
#define CONFIG_NR_CPUS NCPU
#define NR_CPUS NCPU
#define NSEC_PER_MSEC 1000000L
#define IPI_SIGNAL SIGRTMIN
#define UM_KERN_ERR ""
#define barrier() __asm__ volatile("" ::: "memory")
#define IS_ENABLED(x) 0			/* no time travel; irq_defer()'s way for a CPU that is lent: tests/softipi */
#define panic(...) do { fprintf(stderr, "FAIL: panic: " __VA_ARGS__); fprintf(stderr, "\n"); _exit(1); } while (0)

struct uml_pt_regs { int is_user; };

/* the kernel's side, idlewake_test.c */
void uml_ipi_handler(int vector);
int uml_ipi_idle(unsigned int vectors);
int uml_need_resched(void);
void timer_handler(int sig, void *si, void *regs);
void sig_handler_common(int sig, void *si, void *mc, int en);
void sigchld_handler(int sig, void *si, void *regs, void *mc);
static void timer_real_alarm_handler(mcontext_t *mc);
static void os_ipi_check_open(void);
static void os_ipi_run_noted(void);
static void os_local_ipi_enable(void);
static void os_local_ipi_disable(void);
int os_ipi_waiting(int cpu);
int os_cpu_tid(int cpu);

static __thread int __curr_cpu;
static inline int uml_curr_cpu(void) { return __curr_cpu; }
static inline int os_kernel_pid(void) { return getpid(); }
static pthread_t cpu_threads[NCPU];
static inline void os_cohost_holder(int cpu, int *pid, int *tid) { }	/* it is its own */

/* the watchdog is only here for its place in idle_block(): after the last look for work, before the sleep */
static int cohost_wd_on = 1, cohost_prof_on;
static __thread void (*before_sleep)(void);
static inline void cohost_wd_let_in(void *uc) { }
static inline void cohost_wd_idle(int i)
{
	if (i && before_sleep)
		before_sleep();
}
static inline void cohost_wd_irqoff(unsigned long s) { }
static inline void cohost_wd_tick(void) { }
static int cohost_pin, os_pin_used;
static inline void os_cohost_pin_tick(void) { }
static inline void os_cohost_pin_idle(int i) { }
static inline void os_prof_tick(siginfo_t *si, void *mc, int off) { }
static inline void cohost_prof_replay(int cpu) { }
static inline void cohost_prof_idle(int cpu, int i) { }
static int cohost_irq_watch;
static inline int os_cohost_is_borrower(void) { return 0; }
static inline int os_cohost_cpu_lent(int cpu) { return 0; }
static inline unsigned long long irq_now(void) { return 0; }
enum { TT_MODE_OFF, TT_MODE_EXTERNAL } time_travel_mode;
static inline void sigio_run_timetravel_handlers(void) { }
static inline void irq_deferred_done(void) { }
#define get_regs_from_mc(r, mc) ((void)(r))
#define um_trace_signals_off() ((void)0)
#define um_trace_signals_on() ((void)0)
#define block_signals_trace() block_signals()
#define unblock_signals_trace() unblock_signals()
static int cohost_dead_borrower;
static inline void cohost_death_panic(void) { }
static inline void os_crash_hard(int sig, int code, void *mc) { }

/* the poll of 0084 (os-Linux/cohost.c): always worth it, never too many */
struct os_spin_hist { int x; };
static inline unsigned long long now_ns(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000000000ULL + ts.tv_nsec;
}
#define os_spin_now() now_ns()
#define os_spin_ticks(us) ((us) * 1000ULL)
#define os_spin_relax() __builtin_ia32_pause()
#define os_spin_worth(h) ((void)(h), 1)
#define os_spin_lease(a, b) 0
#define os_spin_unlease(l, u) ((void)(l))
#define os_spin_learn(h, s, w, n) ((void)(s), (void)(w))
#define os_idle_polled(c, w, t) ((void)0)

static void alarm_(int sig, siginfo_t *si, mcontext_t *mc);
static void irq_(int sig, siginfo_t *si, mcontext_t *mc);
static void (*handlers[_NSIG])(int sig, siginfo_t *si, mcontext_t *mc) = {
	[SIGALRM] = alarm_, [SIGIO] = irq_, [SIGCHLD] = irq_,
};

/* the report's line */
struct prof_text { char line[2048]; int len, sections; };
static void prof_section(struct prof_text *t, const char *what, int lines)
{
	t->sections++;
	t->len = snprintf(t->line, sizeof(t->line), "%s", what);
}
static __attribute__((format(printf, 2, 3))) int prof_item(struct prof_text *t, const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	t->len += vsnprintf(t->line + t->len, sizeof(t->line) - t->len, fmt, ap);
	va_end(ap);
	return 1;
}
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define for_each_online_cpu(c) for ((c) = 0; (c) < NCPU; (c)++)
#define div_u64(a, b) ((unsigned long long) (a) / (b))

#include "cut.inc"

static void alarm_(int sig, siginfo_t *si, mcontext_t *mc) { timer_alarm_handler(sig, si, mc); }
static void irq_(int sig, siginfo_t *si, mcontext_t *mc) { sig_handler(sig, si, mc); }
