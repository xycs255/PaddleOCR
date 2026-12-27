/*
 * softipi_test.c - um_soft_ipi (patch 0130) on the machine's own signals: see check-softipi.sh.
 *
 * From arch/um/os-Linux, cut out as they are: how interrupts go off and on and the timer's handler
 * (signal.c), sending and taking an IPI (smp.c), the idle sleep (time.c), and a borrower's entries for
 * a system call by a trap and by a branch, an interrupt, a fault, a trap and the first way in, and its
 * ways out (cohost.c; there only the reads and writes of TPIDR_EL0 and the pc are replaced; the guest
 * is a section of its own, and is entered and left through the registers in the signal frame). Around them a small kernel: CPUs that are host threads, a
 * timer of the host for each, softirqs with interrupts on, calls on other CPUs that are waited for, a lock
 * that a softirq waits for while its holder waits for that CPU's answer, idle CPUs that must be
 * woken, and CPUs that go from one host thread to another.
 *
 * What would go wrong shows as a call that is never answered: a stuck run ends with FAIL. And
 * wherever ipi_open says something, the host is asked whether it is so (check_mark()).
 * It runs on x86: the order of memory between CPUs on arm64 is not tested here. The patch adds no
 * such order, all it adds is between a thread and its own signal handlers.
 */
#include "shim.h"

/* ---- the kernel around it ---- */

static int stop_all, failed;
static unsigned long n_calls, n_ipis, n_ticks, n_soft, n_idle, n_sys, n_faults, n_moves, n_guest_irq,
	n_svc, n_gfaults, n_relays, n_leaves, n_lost;
static __thread int hardirq, in_soft, bh_off, raised;
static __thread int borrower;		/* handlers of a co-hosted process */
static int need_resched_[NCPU];

/* one call slot per pair: from asks, to answers */
static unsigned int ask[NCPU][NCPU], answer[NCPU][NCPU];
static unsigned int self_ask[NCPU], self_done[NCPU];	/* arch_irq_work_raise(), patch 0144 */
static unsigned long n_self;
static int soft_lock;			/* see task_locked_call() */
static int holder_tid[NCPU];
static int alone;			/* a directed test: there are no other CPUs to call */

static unsigned int rnd(void)
{
	static __thread unsigned int x;

	if (!x)
		x = 2463534242u ^ (unsigned int) gettid() * 2654435761u;
	x ^= x << 13; x ^= x >> 17; x ^= x << 5;
	return x;
}

static long long ms(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static void fail(const char *what, int cpu, int other)
{
	if (__atomic_exchange_n(&failed, 1, __ATOMIC_SEQ_CST))
		return;
	fprintf(stderr, "FAIL: %s: cpu %d, other %d, borrower %d, irqs %d, open %d, noted %d, softirq %d\n",
		what, cpu, other, borrower, signals_enabled, ipi_open, ipi_noted, in_soft);
	__atomic_store_n(&stop_all, 1, __ATOMIC_SEQ_CST);
}
#define CHECK(c, what) do { if (!(c)) fail(what, uml_curr_cpu(), -1); } while (0)

/* the host's word on whether this thread has the IPI let in */
static int really_blocked(void)
{
	unsigned long m = 0;

	syscall(__NR_rt_sigprocmask, SIG_SETMASK, NULL, &m, _NSIG / 8);
	return m >> (IPI_SIGNAL - 1) & 1;
}
static void check_mark(const char *where)
{
	int open = ipi_open;

	if (open && really_blocked()) {
		fprintf(stderr, "ipi_open is 1 and the signal is blocked, in %s\n", where);
		fail("ipi_open is wrong", uml_curr_cpu(), -1);
	}
}

int uml_need_resched(void) { return __atomic_load_n(&need_resched_[uml_curr_cpu()], __ATOMIC_ACQUIRE); }
void os_cohost_holder(int cpu, int *pid, int *tid)
{
	*pid = getpid();
	*tid = __atomic_load_n(&holder_tid[cpu], __ATOMIC_ACQUIRE);
}

/* a CPU's IPI to itself; interrupts are off. What must be done by the time they are on */
static unsigned int self_raise(void)
{
	int me = uml_curr_cpu();
	unsigned int n = __atomic_add_fetch(&self_ask[me], 1, __ATOMIC_RELAXED);

	__atomic_add_fetch(&n_self, 1, __ATOMIC_RELAXED);
	os_ipi_self(me, 5);
	return n;
}

/* an ordinary critical section, and now and then a kernel fault in it */
static void irqs_off_for_a_while(int depth)
{
	int was = um_set_signals(0), i, me = uml_curr_cpu();
	unsigned int n = rnd() & 7 ? 0 : self_raise();

	for (i = rnd() & 63; i; i--)
		__asm__ volatile("" ::: "memory");
	CHECK(!um_get_signals(), "interrupts came on by themselves");
	if (depth && !(rnd() & 7))
		irqs_off_for_a_while(depth - 1);
	if (!(rnd() & 255))
		kernel_fault();
	CHECK(!um_get_signals(), "interrupts came on by themselves");
	um_set_signals(was);
	/* in whatever handler this is: with interrupts on, an IPI must come through */
	if (was) {
		CHECK(!really_blocked(), "interrupts are on and the IPI is blocked");
		CHECK(!n || (int) (__atomic_load_n(&self_done[me], __ATOMIC_ACQUIRE) - n) >= 0,
		      "interrupts are on and a CPU's IPI to itself is not done");
		check_mark("some kernel code");
	}
}

static void (*soft_only)(void);		/* a directed test's softirq */
static void softirq(void)
{
	if (soft_only) {
		soft_only();
		return;
	}
	__atomic_add_fetch(&n_soft, 1, __ATOMIC_RELAXED);
	/* with interrupts on, as __do_softirq() has them */
	unblock_signals();
	irqs_off_for_a_while(1);
	if (!(rnd() & 3)) {
		long long t = ms();

		/* the holder may be waiting for this CPU to take an IPI */
		while (__atomic_exchange_n(&soft_lock, 1, __ATOMIC_ACQUIRE)) {
			if (__atomic_load_n(&stop_all, __ATOMIC_RELAXED))
				goto out;
			if (ms() - t > STUCK_MS) {
				fail("a softirq waits for a lock for good", uml_curr_cpu(), -1);
				goto out;
			}
			sched_yield();
		}
		__atomic_store_n(&soft_lock, 0, __ATOMIC_RELEASE);
	}
out:
	block_signals();
}

static void irq_exit_(void)
{
	int i;

	hardirq--;
	if (hardirq || in_soft || bh_off)
		return;
	in_soft = 1;
	while (raised) {
		raised = 0;
		softirq();
		for (i = rnd() & 4095; i; i--)	/* the rest of irq_exit(), interrupts off */
			__asm__ volatile("" ::: "memory");
	}
	in_soft = 0;
}

void uml_ipi_handler(int vector)
{
	int from, me = uml_curr_cpu();

	CHECK(!signals_enabled, "an IPI's work with interrupts on");
	hardirq++;
	__atomic_add_fetch(&n_ipis, 1, __ATOMIC_RELAXED);
	if (vector == 1)
		for (from = 0; from < NCPU; from++)
			__atomic_store_n(&answer[from][me],
					 __atomic_load_n(&ask[from][me], __ATOMIC_ACQUIRE), __ATOMIC_RELEASE);
	if (vector == 5)
		__atomic_store_n(&self_done[me], __atomic_load_n(&self_ask[me], __ATOMIC_ACQUIRE), __ATOMIC_RELEASE);
	if (soft_only ? vector == 0 : !(rnd() & 3))
		raised = 1;
	irq_exit_();
}

int uml_ipi_idle(unsigned int m) { return !(m & ~1u); }		/* only a wake-up: nothing to run */

void timer_handler(int sig, void *si, void *regs)
{
	CHECK(!signals_enabled, "a tick's work with interrupts on");
	hardirq++;
	__atomic_add_fetch(&n_ticks, 1, __ATOMIC_RELAXED);
	if (!(rnd() & 1))
		raised = 1;
	irq_exit_();
}

/* smp_call_function_single(): interrupts are on */
static void call_and_wait(int to)
{
	int me = uml_curr_cpu();
	unsigned int n;
	long long t = ms();

	if (alone)
		return;
	n = ++ask[me][to];
	CHECK(signals_enabled, "a call with interrupts off");
	__atomic_add_fetch(&n_calls, 1, __ATOMIC_RELAXED);
	if (os_send_ipi(to, 1) && !__atomic_load_n(&stop_all, __ATOMIC_SEQ_CST))
		fail("os_send_ipi", me, to);
	while (__atomic_load_n(&answer[me][to], __ATOMIC_ACQUIRE) != n) {
		/* every handler has seen to it before it returned: a tick may be far away */
		CHECK(!__atomic_load_n(&ipi_noted, __ATOMIC_RELAXED), "an IPI is noted, interrupts are on, and nobody looks");
		if (__atomic_load_n(&stop_all, __ATOMIC_RELAXED))
			return;
		if (ms() - t > STUCK_MS) {
			fail("a call to another CPU is never answered", me, to);
			return;
		}
		sched_yield();
	}
}

/* spin_lock_bh(), and a call to the CPU whose softirq waits for that lock */
static void task_locked_call(int to)
{
	long long t = ms();

	bh_off++;
	while (__atomic_exchange_n(&soft_lock, 1, __ATOMIC_ACQUIRE)) {
		if (__atomic_load_n(&stop_all, __ATOMIC_RELAXED))
			goto out;
		if (ms() - t > STUCK_MS) {
			fail("a task waits for a lock for good", uml_curr_cpu(), to);
			goto out;
		}
		sched_yield();
	}
	call_and_wait(to);
	__atomic_store_n(&soft_lock, 0, __ATOMIC_RELEASE);
out:
	bh_off--;
}

static __thread timer_t my_timer;
static void cpu_timer(timer_t *t)
{
	struct sigevent sev = { .sigev_notify = SIGEV_THREAD_ID, .sigev_signo = SIGALRM };

	sev._sigev_un._tid = gettid();
	if (timer_create(CLOCK_MONOTONIC, &sev, t))
		abort();
}
static void cpu_timer_set(timer_t t, int on)
{
	struct itimerspec its = { { 0, on ? 1300000 : 0 }, { 0, on ? 700000 : 0 } };

	timer_settime(t, 0, &its, NULL);
}

static void idle(void)
{
	int me = uml_curr_cpu();

	static int nohz_cpu;
	/* one CPU at a time has its tick stopped: only an IPI of the others ends that sleep */
	int nohz = !__atomic_exchange_n(&nohz_cpu, 1, __ATOMIC_ACQ_REL);

	block_signals();
	if (nohz)
		cpu_timer_set(my_timer, 0);
	if (!__atomic_load_n(&stop_all, __ATOMIC_SEQ_CST))
		os_idle_sleep();
	if (nohz) {
		cpu_timer_set(my_timer, 1);
		__atomic_store_n(&nohz_cpu, 0, __ATOMIC_RELEASE);
	}
	__atomic_store_n(&need_resched_[me], 0, __ATOMIC_RELEASE);
	unblock_signals();
	__atomic_add_fetch(&n_idle, 1, __ATOMIC_RELAXED);
}

static void some_kernel_code(void)
{
	int me = uml_curr_cpu(), to = (me + 1 + rnd() % (NCPU - 1)) % NCPU;

	irqs_off_for_a_while(2);
	if (!(rnd() & 15))
		kernel_fault();			/* with interrupts on */
	switch (rnd() & 15) {
	case 0: case 1: case 2:
		call_and_wait(to);
		break;
	case 3:
		task_locked_call(to);
		break;
	case 4:
		if (alone)
			break;
		__atomic_store_n(&need_resched_[to], 1, __ATOMIC_RELEASE);
		os_send_ipi(to, 0);
		break;
	}
}

/* ---- a borrower: the kernel's side ---- */

#define LEFT 7				/* the leave code of a guest that is done */
static __thread int want_exit, want_lost;

/* a fault that nothing can resolve: os_cohost_leave() from inside the fault handler */
static void lost_fault(void)
{
	want_lost = 1;
	kernel_fault();
	fail("a lost fault came back", uml_curr_cpu(), -1);
}

static void body_syscall(struct uml_pt_regs *r)
{
	check_mark("a system call");
	CHECK(signals_enabled, "a system call with interrupts off");
	__atomic_add_fetch(&n_sys, 1, __ATOMIC_RELAXED);
	some_kernel_code();
	if (want_exit) {
		want_exit = 0;
		os_cohost_leave(LEFT);
	}
	if (!(rnd() & 127))
		lost_fault();
}

static void body_user_exit(struct uml_pt_regs *r)
{
	check_mark("the way back to the guest");
	CHECK(signals_enabled, "the way back to the guest with interrupts off");
	__atomic_add_fetch(&n_guest_irq, 1, __ATOMIC_RELAXED);
	irqs_off_for_a_while(1);
	if (!(rnd() & 7))
		call_and_wait((uml_curr_cpu() + 1) % NCPU);
}

static int body_kfault(unsigned long addr, unsigned long ip)
{
	int was = signals_enabled;

	check_mark("a kernel fault");
	if (want_lost && !hardirq && !in_soft) {
		want_lost = 0;
		__atomic_add_fetch(&n_lost, 1, __ATOMIC_RELAXED);
		return -EFAULT;
	}
	__atomic_add_fetch(&n_faults, 1, __ATOMIC_RELAXED);
	irqs_off_for_a_while(0);
	if (was && !hardirq && !in_soft && !bh_off && !(rnd() & 3))
		call_and_wait((uml_curr_cpu() + 1) % NCPU);
	CHECK(was == signals_enabled, "a fault changed the interrupt flag");
	return 0;
}

static int body_fault(unsigned long addr, unsigned long ip, int is_write)
{
	check_mark("a guest's fault");
	CHECK(signals_enabled, "a guest's fault with interrupts off");
	__atomic_add_fetch(&n_gfaults, 1, __ATOMIC_RELAXED);
	some_kernel_code();
	return 0;
}

static void body_relay(int sig, int code, unsigned long addr, struct uml_pt_regs *r)
{
	check_mark("a guest's trap");
	CHECK(signals_enabled, "a guest's trap with interrupts off");
	__atomic_add_fetch(&n_relays, 1, __ATOMIC_RELAXED);
	some_kernel_code();
}

/* 1: load the registers in the stub; 2: by SIGUSR2; 0: there is something to do first */
static int cohost_svc_ready(struct uml_pt_regs *r, unsigned long ret, unsigned long slot, unsigned long *resume)
{
	unsigned int x = rnd() & 7;

	return x == 0 ? 0 : x < 3 ? 2 : 1;
}

static void borrower_setup(void)
{
	struct cohost_perproc *pp = calloc(1, sizeof(*pp));

	my_pp = self_pp = pp;
	pp->host_tp = 1;
	pp->regs = my_regs;
	pp->syscall = body_syscall;
	pp->user_exit = body_user_exit;
	pp->fault = body_fault;
	pp->kfault = body_kfault;
	pp->relay = body_relay;
	pp->svc.regs = my_regs();
	pp->async = 1;
	fake_tp = 1;
	borrower = 1;
}

/* ---- the guest: on its own TLS and stack; it only has what is inlined into its section ---- */

static __thread char guest_stack[64 << 10] __attribute__((aligned(16)));
static __thread char guest_stack2[16 << 10] __attribute__((aligned(16)));
static __thread jmp_buf stub_back;
static __thread siginfo_t guest_si;
static __thread int my_pid, my_tid, guest_turns;
static __thread unsigned int guest_seed;

static inline __attribute__((always_inline)) long guest_sys(long nr, long a, long b, long c, void *d)
{
	register void *r10 __asm__("r10") = d;
	long ret;

	__asm__ volatile("syscall" : "=a" (ret) : "a" (nr), "D" (a), "S" (b), "d" (c), "r" (r10)
			 : "rcx", "r11", "memory");
	return ret;
}

/*
 * What a guest finds after each entry. The mark must be 1: with 0 the next system call by a branch
 * would work, but its first local_irq_enable() would make the host call that this is all about.
 */
static inline __attribute__((always_inline)) void guest_look(const char *after)
{
	unsigned long m = 0;

	guest_sys(__NR_rt_sigprocmask, SIG_SETMASK, 0, (long) &m, (void *) (_NSIG / 8));
	if (fake_tp != GUEST_TP || !ipi_open || (m >> (IPI_SIGNAL - 1) & 1)) {
		fprintf(stderr, "the guest after %s: tls %lu, ipi_open %d, IPI blocked %d\n", after, fake_tp,
			ipi_open, (int) (m >> (IPI_SIGNAL - 1) & 1));
		fail("the guest is not as it should be", uml_curr_cpu(), -1);
	}
}

static void guest_resumed(void) { longjmp(stub_back, 1); }

/* the stub of cohost_svc=: a system call without a signal, all in the C code of cohost.c but for the branch */
static GUEST void guest_svc(void)
{
	struct uml_pt_regs *r = my_regs();

	if (setjmp(stub_back))
		return;				/* by SIGUSR2 */
	fake_tp = 1;
	barrier();
	r->g[REG_RIP] = (greg_t) guest_resumed;
	r->g[REG_RSP] = (greg_t) (guest_stack2 + sizeof(guest_stack2) - 8);
	r->g[REG_EFL] = 0x202;
	__atomic_add_fetch(&n_svc, 1, __ATOMIC_RELAXED);
	cohost_svc_enter(svc_of(my_pp), 0);
	fake_tp = GUEST_TP;
	barrier();
}

static GUEST void guest_main(void)
{
	unsigned int x = guest_seed, i;

	guest_look("its first entry");
	for (;;) {
		x ^= x << 13; x ^= x >> 17; x ^= x << 5;
		for (i = x >> 8 & (x >> 4 & 7 ? 1023 : 262143); i; i--)
			__asm__ volatile("" ::: "memory");
		if (--guest_turns <= 0 || __atomic_load_n(&stop_all, __ATOMIC_RELAXED)) {
			want_exit = 1;
			guest_sys(__NR_rt_tgsigqueueinfo, my_pid, my_tid, SIGSYS, &guest_si);
			fail("a guest that is done goes on", uml_curr_cpu(), -1);
		}
		switch (x & 7) {
		case 0: case 1:
			guest_sys(__NR_rt_tgsigqueueinfo, my_pid, my_tid, SIGSYS, &guest_si);
			guest_look("a system call");
			break;
		case 2: case 3: case 4:
			guest_svc();
			guest_look("a system call by a branch");
			break;
		case 5:
			guest_sys(__NR_tgkill, my_pid, my_tid, SIGSEGV, NULL);
			guest_look("a fault");
			break;
		case 6:
			guest_sys(__NR_tgkill, my_pid, my_tid, SIGTRAP, NULL);
			guest_look("a trap");
			break;
		default:
			guest_look("interrupts");
		}
	}
}

static void body_guard(void)
{
	check_mark("os_cohost_guard()");
	some_kernel_code();
	lost_fault();
}

/* the registers of a new program */
static void guest_ready(int turns)
{
	struct uml_pt_regs *r = my_regs();

	memset(r, 0, sizeof(*r));
	r->g[REG_RIP] = (greg_t) guest_main;
	r->g[REG_RSP] = (greg_t) (guest_stack + sizeof(guest_stack) - 8);
	r->g[REG_EFL] = 0x202;
	r->gp[0] = GUEST_TP;
	memset(&guest_si, 0, sizeof(guest_si));
	guest_si.si_signo = SIGSYS;
	guest_si.si_code = SYS_SECCOMP;
	guest_si.si_arch = AUDIT_ARCH_AARCH64;
	my_pid = getpid();
	my_tid = gettid();
	guest_seed = rnd() | 1;
	guest_turns = turns;
}

/* a program from its first entry to its end, by exit or by a fault in the kernel */
static void run_a_guest(int turns)
{
	long code;

	guest_ready(turns);
	code = os_cohost_run_guest();
	check_mark("after the guest");
	CHECK(fake_tp == 1, "left with the guest's TLS");
	__atomic_add_fetch(&n_leaves, 1, __ATOMIC_RELAXED);
	if (code == -1000 - SIGSEGV) {
		code = os_cohost_guard(body_guard);	/* as cohost_oops() */
		check_mark("after os_cohost_guard()");
		CHECK(code == -1000 - SIGSEGV, "os_cohost_guard() came back otherwise");
	} else {
		CHECK(code == LEFT, "the guest was left otherwise");
	}
	some_kernel_code();
}

/* ---- host threads and their CPUs ---- */

struct home { int cpu, go, tid, borrower; pthread_t th; };
static struct home homes[NCPU][2];

static void *host_thread(void *p)
{
	struct home *h = p, *other = &homes[h->cpu][h == &homes[h->cpu][0]];
	static __thread char alt[256 << 10];
	stack_t ss = { .ss_sp = alt, .ss_size = sizeof(alt) };
	int turns;

	sigaltstack(&ss, NULL);
	h->tid = gettid();
	/* it starts with everything blocked, as a new thread or borrower does, but for faults and traps */
	os_signals_thread_reset();
	if (h->borrower)
		borrower_setup();
	else
		os_idle_prepare();
	cpu_timer(&my_timer);
	os_set_curr_cpu(h->cpu);
	{
		sigset_t s;

		sigemptyset(&s);
		sigaddset(&s, SIGSEGV); sigaddset(&s, SIGSYS); sigaddset(&s, SIGALRM);
		sigaddset(&s, SIGUSR2); sigaddset(&s, SIGTRAP);
		sigprocmask(SIG_UNBLOCK, &s, NULL);
	}
	while (!__atomic_load_n(&stop_all, __ATOMIC_RELAXED)) {
		/* cohost_park(): wait for the CPU, interrupts off */
		while (!__atomic_load_n(&h->go, __ATOMIC_ACQUIRE)) {
			if (__atomic_load_n(&stop_all, __ATOMIC_RELAXED))
				goto out;
			syscall(__NR_futex, &h->go, FUTEX_WAIT, 0, &(struct timespec) { 0, 50000000 }, NULL, 0);
		}
		h->go = 0;
		cpu_timer_set(my_timer, 1);
		os_ipi_recheck(h->cpu);
		unblock_signals();
		turns = 1 + rnd() % 40;
		if (h->borrower) {
			run_a_guest(turns);
			turns = 0;
		}
		for (; turns && !__atomic_load_n(&stop_all, __ATOMIC_RELAXED); turns--) {
			if (rnd() & 1)
				idle();
			else
				some_kernel_code();
		}
		if (HANDOFF) {
			/* os_cohost_switch(): the CPU goes to the other host thread */
			block_signals();
			cpu_timer_set(my_timer, 0);
			__atomic_add_fetch(&n_moves, 1, __ATOMIC_RELAXED);
			__atomic_store_n(&holder_tid[h->cpu], other->tid, __ATOMIC_SEQ_CST);
			__atomic_store_n(&other->go, 1, __ATOMIC_SEQ_CST);
			syscall(__NR_futex, &other->go, FUTEX_WAKE, 1, NULL, NULL, 0);
		} else {
			block_signals();
			h->go = 1;
		}
	}
out:
	timer_delete(my_timer);
	return NULL;
}

/*
 * A borrower's host threads have other handlers than the kernel process's, with a mask that blocks
 * all but faults (cohost_handler_mask()). The handlers are this process's, so that is the mask of
 * all of them, and the kernel process's threads begin by taking theirs, set_handler()'s: the IPI is
 * not in that.
 */
static void own_mask(ucontext_t *uc)
{
	unsigned long m;

	memcpy(&m, &uc->uc_sigmask, sizeof(m));
	m |= 1UL << (SIGIO - 1) | 1UL << (SIGALRM - 1);
	syscall(__NR_rt_sigprocmask, SIG_SETMASK, &m, NULL, _NSIG / 8);
}
static void on_ipi(int sig, siginfo_t *si, void *uc)
{
	if (borrower)
		cohost_async_handler(sig, si, uc);
	else
		ipi_sig_handler(sig, si, uc);
}
static void on_alrm(int sig, siginfo_t *si, void *uc)
{
	if (borrower) {
		cohost_async_handler(sig, si, uc);
		return;
	}
	own_mask(uc);
	hard_handler(sig, si, uc);
}
static void on_segv(int sig, siginfo_t *si, void *uc)
{
	if (borrower) {
		cohost_fault_entry(sig, si, uc);
		return;
	}
	own_mask(uc);
	hard_handler(sig, si, uc);
}
void kernel_segv(void)
{
	body_kfault(0, 0);
}

static void handlers_in(void)
{
	struct sigaction a = { .sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART };

	cohost_chain[SIGALRM].sa_sigaction = hard_handler;
	cohost_chain[IPI_SIGNAL].sa_sigaction = ipi_sig_handler;
	sigfillset(&a.sa_mask);
	sigdelset(&a.sa_mask, SIGSEGV);
	a.sa_sigaction = on_ipi;
	sigaction(IPI_SIGNAL, &a, NULL);
	a.sa_sigaction = on_alrm;
	sigaction(SIGALRM, &a, NULL);
	a.sa_sigaction = cohost_entry_handler;
	sigaction(SIGSYS, &a, NULL);
	a.sa_sigaction = cohost_relay_entry;
	sigaction(SIGTRAP, &a, NULL);
	a.sa_sigaction = cohost_enter_handler;
	sigaction(SIGUSR2, &a, NULL);
	a.sa_sigaction = on_segv;
	a.sa_flags |= SA_NODEFER;
	sigaction(SIGSEGV, &a, NULL);
}

static void run(const char *name, int mode, int borrowers, int poll_us, int run_ms, int flip)
{
	unsigned long noted, bad, at;
	sigset_t all, old;
	int c, k;

	memset(ask, 0, sizeof(ask));
	memset(answer, 0, sizeof(answer));
	memset(homes, 0, sizeof(homes));
	memset(ipi_pending, 0, sizeof(ipi_pending));
	n_calls = n_ipis = n_ticks = n_soft = n_idle = n_sys = n_faults = n_moves = n_guest_irq = 0;
	n_svc = n_gfaults = n_relays = n_leaves = n_lost = 0;
	stop_all = soft_lock = 0;
	um_soft_ipi = mode;
	um_idle_poll_us = poll_us;
	sigfillset(&all);
	pthread_sigmask(SIG_SETMASK, &all, &old);
	for (c = 0; c < NCPU; c++)
		for (k = 0; k < 2; k++) {
			homes[c][k].cpu = c;
			homes[c][k].borrower = borrowers == 2 || (borrowers == 1 && k);
			pthread_create(&homes[c][k].th, NULL, host_thread, &homes[c][k]);
		}
	for (c = 0; c < NCPU; c++)
		for (k = 0; k < 2; k++)
			while (!__atomic_load_n(&homes[c][k].tid, __ATOMIC_ACQUIRE))
				usleep(100);
	for (c = 0; c < NCPU; c++) {
		cpu_tids[c] = homes[c][0].tid;
		__atomic_store_n(&holder_tid[c], homes[c][0].tid, __ATOMIC_SEQ_CST);
	}
	for (c = 0; c < NCPU; c++)
		__atomic_store_n(&homes[c][0].go, 1, __ATOMIC_SEQ_CST);
	for (k = 0; k < run_ms && !__atomic_load_n(&stop_all, __ATOMIC_RELAXED); k += 5) {
		usleep(5000);
		if (flip) {	/* /sys/module/kernel/parameters/um_soft_ipi and um_idle_sig, at run time */
			__atomic_store_n(&um_soft_ipi, um_soft_ipi ? 0 : mode, __ATOMIC_RELAXED);
			if (k % 3)
				__atomic_store_n(&um_idle_sig, !um_idle_sig, __ATOMIC_RELAXED);
		}
	}
	__atomic_store_n(&stop_all, 1, __ATOMIC_SEQ_CST);
	for (c = 0; c < NCPU; c++)
		for (k = 0; k < 2; k++) {
			struct timespec ts;

			do {	/* asleep without a tick: any signal of its own ends that */
				tgkill(getpid(), homes[c][k].tid, IPI_SIGNAL);
				clock_gettime(CLOCK_REALTIME, &ts);
				if ((ts.tv_nsec += 5000000) >= 1000000000) {
					ts.tv_nsec -= 1000000000;
					ts.tv_sec++;
				}
			} while (pthread_timedjoin_np(homes[c][k].th, NULL, &ts));
		}
	pthread_sigmask(SIG_SETMASK, &old, NULL);
	os_soft_ipi_stats(&noted, &bad, &at);
	printf("%-34s calls %lu ipis %lu ticks %lu softirqs %lu idle %lu syscalls %lu ways back %lu faults %lu moves %lu; by branch %lu guest faults %lu traps %lu ends %lu lost %lu; noted %lu bad %lu\n",
	       name, n_calls, n_ipis, n_ticks, n_soft, n_idle, n_sys, n_guest_irq, n_faults, n_moves,
	       n_svc, n_gfaults, n_relays, n_leaves, n_lost, noted, bad);
	if (bad)
		fail("um_soft_ipi=2 found the signal blocked", -1, (int) bad);
	if (!failed && (!n_calls || !n_ticks || !n_soft || !n_faults || !n_moves ||
			(borrowers < 2 && !n_idle) || (borrowers && (!n_sys || !n_guest_irq || !n_svc || !n_gfaults || !n_relays || !n_leaves || !n_lost))))
		fail("something was not tried at all", -1, -1);
	if (!failed && mode && !flip && !noted)
		fail("no IPI ever found interrupts off", -1, -1);
	memset(soft_noted, 0, sizeof(soft_noted));
	if (failed)
		exit(1);
}

/*
 * A tick that comes just when a thread turns interrupts on for the first time: its softirq lets the
 * IPI in, its return blocks it again. unblock_signals() must still ask the host after that.
 */
static void tick_before_open(void)
{
	sigset_t s, old, cur;

	um_soft_ipi = 1;
	os_set_curr_cpu(0);
	sigemptyset(&s);
	sigaddset(&s, IPI_SIGNAL);
	pthread_sigmask(SIG_BLOCK, &s, &old);
	signals_enabled = 1;
	ipi_open = 0;
	raised = 1;
	tgkill(getpid(), gettid(), SIGALRM);
	pthread_sigmask(SIG_SETMASK, NULL, &cur);
	if (!sigismember(&cur, IPI_SIGNAL) || ipi_open) {
		printf("FAIL: a tick's return: blocked %d, open %d\n", sigismember(&cur, IPI_SIGNAL), ipi_open);
		exit(1);
	}
	pthread_sigmask(SIG_SETMASK, &old, NULL);
	signals_enabled = 0;
}

/*
 * The switch is turned on while a thread is turning interrupts off, and a tick comes between the
 * host call that blocks the IPI and signals_enabled = 0: its softirq must not take the IPI for let in.
 */
static int half_bad;
static void half_softirq(void)
{
	sigset_t cur;

	unblock_signals();
	pthread_sigmask(SIG_SETMASK, NULL, &cur);
	half_bad |= sigismember(&cur, IPI_SIGNAL);
	block_signals();
}
static void half_way(int how)
{
	after_mask = NULL;
	if (how != SIG_BLOCK)
		return;
	um_soft_ipi = 1;
	raised = 1;
	tgkill(getpid(), gettid(), SIGALRM);
}
static void switched_half_way(void)
{
	soft_only = half_softirq;
	um_soft_ipi = 0;
	block_signals();
	unblock_signals();
	after_mask = half_way;
	block_signals();
	soft_only = NULL;
	if (half_bad || um_soft_ipi != 1) {
		printf("FAIL: turned on while interrupts go off: a tick's softirq runs with the IPI blocked\n");
		exit(1);
	}
	unblock_signals();
	block_signals();
}

/*
 * A wake-up and a call come together. The wake-up's softirq waits for a lock whose holder waits for
 * the call: once that softirq has turned interrupts on, the call must be answered.
 */
static int two_bad;
static void two_softirq(void)
{
	unblock_signals();
	two_bad |= answer[1][0] != ask[1][0];
	block_signals();
}
static void two_at_once(void)
{
	int mode, how;

	soft_only = two_softirq;
	os_set_curr_cpu(0);
	cpu_tids[0] = holder_tid[0] = gettid();
	for (mode = 0; mode < 2; mode++)
		for (how = 0; how < 2; how++) {
			signals_enabled = 1;
			um_soft_ipi = mode;
			block_signals();
			ask[1][0]++;
			ipi_pending[0] = 0;
			if (how) {		/* two signals, or one for both */
				os_send_ipi(0, 0);
				os_send_ipi(0, 1);
			} else {
				ipi_pending[0] = 3;
				os_ipi_recheck(0);
			}
			unblock_signals();
			if (two_bad || answer[1][0] != ask[1][0]) {
				printf("FAIL: two IPIs at once: the second waits for the first one's softirq (mode %d, way %d)\n",
				       mode, how);
				exit(1);
			}
		}
	soft_only = NULL;
	block_signals();
}

/*
 * An IPI's softirq has had interrupts on and off again, so the next IPI finds the signal let in and
 * interrupts off: a note. The first one's handler must see to it before it returns.
 */
static void late_softirq(void)
{
	static int once;

	unblock_signals();
	block_signals();
	if (once++)
		return;
	ask[1][0]++;
	os_send_ipi(0, 1);
}
static void noted_in_a_handler(void)
{
	soft_only = late_softirq;
	um_soft_ipi = 1;
	unblock_signals();
	os_send_ipi(0, 0);
	if (ipi_noted || answer[1][0] != ask[1][0]) {
		printf("FAIL: an IPI is noted, and the handler it came to returns without it\n");
		exit(1);
	}
	block_signals();
	soft_only = NULL;
}

/* an IPI after the last look for work, before the sleep: the sleep must end at once */
static void ipi_to_self(void) { os_send_ipi(0, 0); }
static void io_to_self(void) { tgkill(getpid(), gettid(), SIGIO); }
static void on_io(int sig) { }
static void ipi_before_sleep(int sig)
{
	int mode;

	um_idle_sig = sig;

	signal(SIGIO, on_io);
	os_idle_prepare();
	cpu_timer(&my_timer);
	os_set_curr_cpu(0);
	cpu_tids[0] = holder_tid[0] = gettid();
	before_sleep = ipi_to_self;
	for (mode = 0; mode < 3; mode++) {
		struct itimerspec its = { { 0, 0 }, { 0, 300000000 } };
		long long t = ms();

		um_soft_ipi = mode;
		block_signals();
		unblock_signals();
		block_signals();
		timer_settime(my_timer, 0, &its, NULL);
		if (os_idle_sleep() != OS_IDLE_IPI) {
			printf("FAIL: that it was an IPI is not seen (mode %d)\n", mode);
			exit(1);
		}
		cpu_timer_set(my_timer, 0);
		unblock_signals();
		if (ms() - t > 200) {
			printf("FAIL: an IPI just before the sleep is slept through (mode %d)\n", mode);
			exit(1);
		}
	}
	before_sleep = NULL;
	/* the other reasons (0131) */
	{
		struct itimerspec its = { { 0, 0 }, { 0, 20000000 } };
		int a, b, c;

		block_signals();
		timer_settime(my_timer, 0, &its, NULL);
		a = os_idle_sleep();
		unblock_signals();
		block_signals();
		timer_settime(my_timer, 0, &its, NULL);
		before_sleep = io_to_self;
		b = os_idle_sleep();
		before_sleep = NULL;
		cpu_timer_set(my_timer, 0);
		need_resched_[0] = 1;
		c = os_idle_sleep();
		need_resched_[0] = 0;
		unblock_signals();
		if (a != OS_IDLE_TIMER || b != OS_IDLE_IO || c != OS_IDLE_NONE) {
			printf("FAIL: why the sleep ended: timer %d, io %d, none %d\n", a, b, c);
			exit(1);
		}
	}
	timer_delete(my_timer);
	block_signals();
}

/*
 * A guest is started, and a guarded function called, where the IPI is still blocked in the host (a
 * new thread's first interrupts, a tick's handler): the way out goes back to that mask, so whatever
 * the guest had, the mark must be 0 again, and the next local_irq_enable() must open it. A fault of
 * kernel code there, likewise.
 */
static void left_for_good(void)
{
	irqs_off_for_a_while(0);		/* lets it in */
	lost_fault();
}
static void *leave_with_it_blocked(void *p)
{
	static __thread char alt[256 << 10];
	stack_t ss = { .ss_sp = alt, .ss_size = sizeof(alt) };
	sigset_t s;
	int way;

	sigaltstack(&ss, NULL);
	os_signals_thread_reset();
	borrower_setup();
	os_set_curr_cpu(0);
	cpu_tids[0] = holder_tid[0] = gettid();
	soft_only = two_softirq;		/* no work of its own */
	alone = 1;
	um_soft_ipi = 1;
	for (way = 0; way < 2; way++) {
		long code;

		sigfillset(&s);
		pthread_sigmask(SIG_SETMASK, &s, NULL);
		sigemptyset(&s);
		sigaddset(&s, SIGSEGV); sigaddset(&s, SIGSYS); sigaddset(&s, SIGUSR2); sigaddset(&s, SIGTRAP);
		pthread_sigmask(SIG_UNBLOCK, &s, NULL);
		signals_enabled = 1;
		ipi_open = 0;
		kernel_fault();			/* lets it in, and its return blocks it again */
		if (failed || !really_blocked() || ipi_open) {
			printf("FAIL: a kernel fault's return: blocked %d, open %d\n", really_blocked(), ipi_open);
			exit(1);
		}
		if (way == 0) {
			guest_ready(1);
			code = os_cohost_run_guest();
		} else {
			code = os_cohost_guard(left_for_good);
		}
		if (failed || !really_blocked() || ipi_open) {
			printf("FAIL: left by %s: blocked %d, open %d, code %ld\n", way ? "os_cohost_guard()" : "os_cohost_run_guest()",
			       really_blocked(), ipi_open, code);
			exit(1);
		}
		block_signals();
		unblock_signals();
		if (really_blocked()) {
			printf("FAIL: the IPI stays blocked after the way out\n");
			exit(1);
		}
	}
	block_signals();
	soft_only = NULL;
	alone = 0;
	return NULL;
}

/* what it is about: host calls of the two, and their time on this machine */
static void cost(void)
{
	const int n = 300000;
	long long t0, t1;
	int i, mode;

	for (mode = 0; mode < 2; mode++) {
		um_soft_ipi = mode;
		block_signals();
		unblock_signals();
		calls_made = 0;
		t0 = os_cohost_now_ns();
		for (i = 0; i < n; i++) {
			block_signals();
			unblock_signals();
		}
		t1 = os_cohost_now_ns();
		printf("um_soft_ipi=%d: off and on %.1f ns, %.2f host calls\n", mode,
		       (double) (t1 - t0) / n, (double) calls_made / n);
		if (calls_made != (mode ? 0UL : 2UL * n)) {
			printf("FAIL: %lu host calls\n", calls_made);
			exit(1);
		}
	}
}

int main(int argc, char **argv)
{
	int t = argc > 1 ? atoi(argv[1]) : 1500;

	setvbuf(stdout, NULL, _IOLBF, 0);
	handlers_in();
	cost();
	tick_before_open();
	switched_half_way();
	two_at_once();
	noted_in_a_handler();
	{
		pthread_t t;

		pthread_create(&t, NULL, leave_with_it_blocked, NULL);
		pthread_join(t, NULL);
	}
	ipi_before_sleep(0);
	ipi_before_sleep(1);
	run("off, kernel and borrowers", 0, 1, 0, t, 0);
	run("on (2), the kernel's threads", 2, 0, 0, t, 0);
	run("on (2), idle poll", 2, 0, 150, t, 0);
	run("on (2), borrowers", 2, 2, 0, t, 0);
	run("on (2), kernel and borrowers", 2, 1, 150, t, 0);
	run("on (1), kernel and borrowers", 1, 1, 0, t, 0);
	um_idle_sig = 0;
	run("on (2), idle on the signalfd", 2, 1, 0, t, 0);
	um_idle_sig = 1;
	run("switched all the time", 2, 1, 150, t, 1);
	printf("ok\n");
	return 0;
}
