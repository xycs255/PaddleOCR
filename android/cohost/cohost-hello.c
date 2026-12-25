/* Test program for the co-hosted run (cohost_test, steps C1.9a, C1.10, C1.8b, C2, C1.9, C2.2, C2.3; 0048-0055; T3). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <signal.h>
#include <setjmp.h>
#include <time.h>
#include <pthread.h>
#include <spawn.h>
#include <sys/syscall.h>
#include <sys/ptrace.h>
#include <sys/user.h>
#include <sys/uio.h>
#include <sys/ucontext.h>
#include <fcntl.h>
#include <poll.h>
#include <elf.h>
#include <stddef.h>
#include <linux/sched.h>	/* CLONE_*: <sched.h> has them only with _GNU_SOURCE */
#include <sys/prctl.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

/*
 * C1.8b: fork, exec, exit. Every child is a task the kernel moves into a
 * host process of its own; exits, faults and kills end there.
 */
static int child_status(pid_t pid)
{
	int st = -1;

	if (waitpid(pid, &st, 0) != pid)
		return -2;
	return st;
}

static void on_segv(int sig)
{
	_exit(11);			/* the guest's own handler ran */
}

static int fork_tests(void)
{
	static char page[4096] = "parent";
	struct timespec t0, t1;
	int bad = 0, fd[2], st, k;
	char buf[8];
	pid_t pid;

	/* 1. copy-on-write both ways, a pipe across processes, exit status */
	if (pipe(fd))
		return 1;
	pid = fork();
	if (pid == 0) {
		strcpy(page, "child");
		if (read(fd[0], buf, 4) != 4 || memcmp(buf, "ping", 4))
			_exit(2);
		_exit(strcmp(page, "child") ? 3 : 5);
	}
	strcpy(page + 100, "parent wrote after fork");
	write(fd[1], "ping", 4);
	st = child_status(pid);
	if (!WIFEXITED(st) || WEXITSTATUS(st) != 5 || strcmp(page, "parent"))
		bad |= 1;
	printf("cohost-hello: fork: child %d exited %d, pipe ok, parent page \"%s\" (%s)\n",
	       pid, WIFEXITED(st) ? WEXITSTATUS(st) : -1, page, bad & 1 ? "WRONG" : "ok");

	/* 2. exec in the child: this program again, in another mode */
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		execl("/cohost-hello", "/cohost-hello", "exec-child", (char *) NULL);
		_exit(4);
	}
	st = child_status(pid);
	if (!WIFEXITED(st) || WEXITSTATUS(st) != 7)
		bad |= 2;
	printf("cohost-hello: exec: child %d exited %d (%s)\n", pid,
	       WIFEXITED(st) ? WEXITSTATUS(st) : -1, bad & 2 ? "WRONG" : "ok");

	/* 3. signals from the guest's own faults: killed, then caught */
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		*(volatile int *) 16 = 1;
		_exit(6);
	}
	st = child_status(pid);
	if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGSEGV)
		bad |= 4;
	k = WIFSIGNALED(st) ? WTERMSIG(st) : -1;
	pid = fork();
	if (pid == 0) {
		signal(SIGSEGV, on_segv);
		*(volatile int *) 16 = 1;
		_exit(6);
	}
	st = child_status(pid);
	if (!WIFEXITED(st) || WEXITSTATUS(st) != 11)
		bad |= 8;
	printf("cohost-hello: segfault: killed by signal %d, with a handler exited %d (%s)\n",
	       k, WIFEXITED(st) ? WEXITSTATUS(st) : -1, bad & 12 ? "WRONG" : "ok");
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		asm volatile(".inst 0x00000000");	/* udf #0 */
		_exit(6);
	}
	st = child_status(pid);
	if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGILL)
		bad |= 16;
	k = WIFSIGNALED(st) ? WTERMSIG(st) : -1;
	pid = fork();
	if (pid == 0) {
		pause();
		_exit(6);
	}
	kill(pid, SIGKILL);
	st = child_status(pid);
	if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGKILL)
		bad |= 32;
	printf("cohost-hello: undefined instruction: signal %d; kill -9 while blocked: signal %d (%s)\n",
	       k, WIFSIGNALED(st) ? WTERMSIG(st) : -1, bad & 48 ? "WRONG" : "ok");

	/* 4. what a fork + exit + wait round costs */
	fflush(stdout);
	clock_gettime(CLOCK_MONOTONIC, &t0);
	for (k = 0; k < 10; k++) {
		pid = fork();
		if (pid == 0)
			_exit(k);
		st = child_status(pid);
		if (!WIFEXITED(st) || WEXITSTATUS(st) != k)
			bad |= 64;
	}
	clock_gettime(CLOCK_MONOTONIC, &t1);
	printf("cohost-hello: 10 x fork + exit + wait, %ld us each (%s)\n",
	       (long) (((t1.tv_sec - t0.tv_sec) * 1000000000L + (t1.tv_nsec - t0.tv_nsec)) / 10000),
	       bad & 64 ? "WRONG" : "ok");
	fflush(stdout);
	return bad;
}

/*
 * C2: threads. Every thread is a host thread of its own in this process's
 * borrower; locks and condition variables are futexes on guest memory,
 * join is the kernel clearing the thread's tid word.
 */
#define NTHREADS 4
#define ROUNDS 20000

static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
static long counter;
static __thread long mine = -1;
static int turn, pings;
static volatile int sig_tid;

static long now_us(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000L + t.tv_nsec / 1000;
}

static void *adder(void *arg)
{
	long id = (long) arg, i;

	if (mine != -1)
		return (void *) 1;	/* TLS must start fresh in every thread */
	mine = id;
	for (i = 0; i < ROUNDS; i++) {
		pthread_mutex_lock(&mu);
		counter++;
		pthread_mutex_unlock(&mu);
		if (!(i % 4096))
			sched_yield();
	}
	return (void *) (mine == id ? 0L : 2L);
}

static void *ponger(void *arg)
{
	int i, n = (int) (long) arg;

	for (i = 0; i < n; i++) {
		pthread_mutex_lock(&mu);
		while (turn != 1)
			pthread_cond_wait(&cv, &mu);
		turn = 0;
		pings++;
		pthread_cond_signal(&cv);
		pthread_mutex_unlock(&mu);
	}
	return NULL;
}

static volatile int spin_go;

static void *spinner(void *arg)
{
	long loops = 0, until;

	while (!__atomic_load_n(&spin_go, __ATOMIC_ACQUIRE))
		;
	until = now_us() + 100000;
	while (now_us() < until)
		loops++;
	*(long *) arg = loops;
	return NULL;
}

static void on_usr1(int sig)
{
	sig_tid = syscall(SYS_gettid);
}

static void *waiter(void *arg)
{
	*(int *) arg = syscall(SYS_gettid);
	while (!sig_tid)
		usleep(1000);
	return NULL;
}

static void *forker(void *arg)
{
	pid_t pid = fork();
	int st = -1;

	if (pid == 0)
		_exit(counter == NTHREADS * ROUNDS ? 9 : 8);
	if (pid < 0 || waitpid(pid, &st, 0) != pid)
		return (void *) 1L;
	return (void *) (long) (WIFEXITED(st) && WEXITSTATUS(st) == 9 ? 0 : 2);
}

/* exec from a thread that is not the main one: the other threads go */
static void *execer(void *arg)
{
	char *argv[] = { "/cohost-hello", "exec-child", NULL };

	execv(argv[0], argv);
	return (void *) 1L;
}

static int thread_tests(void)
{
	pthread_t t[NTHREADS];
	void *ret;
	long t0, loops1 = 0, loops2[2] = { 0, 0 };
	int bad = 0, i, n, tid = 0, st;
	char *argv[] = { "/cohost-hello", "exec-child", NULL };
	pid_t pid;

	/* 1. a mutex shared by 4 threads, each with its own TLS */
	t0 = now_us();
	for (i = 0; i < NTHREADS; i++)
		if (pthread_create(&t[i], NULL, adder, (void *) (long) i))
			bad |= 1;
	for (i = 0; i < NTHREADS; i++)
		if (pthread_join(t[i], &ret) || ret)
			bad |= 1;
	if (counter != NTHREADS * ROUNDS || mine != -1)
		bad |= 1;
	printf("cohost-hello: threads: %d x %d mutex increments -> %ld, own TLS each, %ld ms (%s)\n",
	       NTHREADS, ROUNDS, counter, (now_us() - t0) / 1000, bad & 1 ? "WRONG" : "ok");
	fflush(stdout);

	/* 2. condition variable ping-pong: every round wakes the other thread */
	n = 300;
	t0 = now_us();
	if (pthread_create(&t[0], NULL, ponger, (void *) (long) n))
		bad |= 2;
	for (i = 0; i < n && !(bad & 2); i++) {
		pthread_mutex_lock(&mu);
		turn = 1;
		pthread_cond_signal(&cv);
		while (turn != 0)
			pthread_cond_wait(&cv, &mu);
		pthread_mutex_unlock(&mu);
	}
	if (!(bad & 2) && pthread_join(t[0], NULL))
		bad |= 2;
	if (pings != n)
		bad |= 2;
	printf("cohost-hello: threads: %d condvar ping-pongs, %ld us each (%s)\n", pings,
	       pings ? (now_us() - t0) / pings : 0, bad & 2 ? "WRONG" : "ok");
	fflush(stdout);

	/* 3. two threads spinning at once: on 2+ CPUs both run in parallel */
	{
		long until;

		spin_go = 1;
		spinner(&loops1);
		spin_go = 0;
		for (i = 0; i < 2; i++)
			if (pthread_create(&t[i], NULL, spinner, &loops2[i]))
				bad |= 4;
		usleep(20000);	/* both started and spinning on the flag */
		__atomic_store_n(&spin_go, 1, __ATOMIC_RELEASE);
		for (i = 0; i < 2; i++)
			pthread_join(t[i], NULL);
		until = loops1 ? (loops2[0] + loops2[1]) * 100 / loops1 : 0;
		printf("cohost-hello: threads: 2 spinning 100 ms at once did %ld%% of one alone "
		       "(%ld + %ld vs %ld loops; ~200%% on 2+ CPUs, ~100%% on one)\n", until,
		       loops2[0], loops2[1], loops1);
		fflush(stdout);
	}

	/* 4. a signal for one thread runs its handler in that thread */
	signal(SIGUSR1, on_usr1);
	if (pthread_create(&t[0], NULL, waiter, &tid))
		bad |= 8;
	while (!(bad & 8) && !__atomic_load_n(&tid, __ATOMIC_ACQUIRE))
		usleep(1000);
	if (!(bad & 8)) {
		pthread_kill(t[0], SIGUSR1);
		pthread_join(t[0], NULL);
	}
	if (sig_tid != tid || tid == syscall(SYS_gettid))
		bad |= 8;
	printf("cohost-hello: threads: pthread_kill ran the handler in thread %d (target %d, main %ld) (%s)\n",
	       sig_tid, tid, (long) syscall(SYS_gettid), bad & 8 ? "WRONG" : "ok");
	fflush(stdout);

	/* 5. fork from a thread; posix_spawn (vfork-style) of a new program */
	if (pthread_create(&t[0], NULL, forker, NULL) || pthread_join(t[0], &ret) || ret)
		bad |= 16;
	st = -1;
	if (posix_spawn(&pid, argv[0], NULL, NULL, argv, NULL) || waitpid(pid, &st, 0) != pid ||
	    !WIFEXITED(st) || WEXITSTATUS(st) != 7)
		bad |= 32;
	printf("cohost-hello: threads: fork in a thread %s, posix_spawn exited %d (%s)\n",
	       bad & 16 ? "WRONG" : "ok", WIFEXITED(st) ? WEXITSTATUS(st) : -1,
	       bad & 48 ? "WRONG" : "ok");
	fflush(stdout);

	/*
	 * 6. execve in a second thread of a forked child: the main thread is
	 * killed, the new program takes over the process and its pid, and
	 * the parent waits for that pid as usual (no ECHILD). The kernel
	 * side counts the child's borrower reaped once (C1.8b line).
	 */
	pid = fork();
	if (pid == 0) {
		if (pthread_create(&t[0], NULL, execer, NULL) == 0)
			pthread_join(t[0], &ret);	/* the exec kills this thread */
		_exit(6);
	}
	st = -1;
	i = pid > 0 ? waitpid(pid, &st, 0) : -1;
	n = i < 0 ? errno : 0;
	if (i != pid || !WIFEXITED(st) || WEXITSTATUS(st) != 7)
		bad |= 64;
	printf("cohost-hello: threads: exec in a second thread: child %d exited %d, wait %s (%s)\n",
	       pid, WIFEXITED(st) ? WEXITSTATUS(st) : -1, n ? strerror(n) : "ok",
	       bad & 64 ? "WRONG" : "ok");
	fflush(stdout);
	return bad;
}

/*
 * C2.3: a sibling thread running on another CPU must see mprotect and
 * munmap at once, as a TLB shootdown makes it on real hardware -- not on
 * its next way into the kernel. One thread writes (or reads) a page in a
 * loop without syscalls; the main thread takes the page away; after the
 * call returns, at most the one access already under way may succeed.
 */
static char *volatile sd_page;
static volatile long sd_hits;
static volatile int sd_faulted, sd_stop;
static __thread sigjmp_buf sd_jb;

static void sd_segv(int sig)
{
	sd_faulted = 1;
	siglongjmp(sd_jb, 1);
}

static void *sd_loop(void *arg)
{
	if (sigsetjmp(sd_jb, 1))
		return NULL;
	while (!sd_stop) {
		if (arg)
			(void) *(volatile char *) sd_page;
		else
			*(volatile char *) sd_page = 1;
		sd_hits++;
	}
	return NULL;
}

static unsigned long cnt_now(void)
{
	unsigned long c;

	asm volatile("isb; mrs %0, cntvct_el0" : "=r" (c));
	return c;
}

/* spin (no syscalls) for up to ms milliseconds or until the loop has done n more accesses */
static int sd_watch(long n, int ms)
{
	unsigned long f, c0 = cnt_now();
	long h0 = sd_hits;

	asm volatile("mrs %0, cntfrq_el0" : "=r" (f));
	while (cnt_now() - c0 < f / 1000 * ms)
		if (n && sd_hits - h0 >= n)
			return 1;
	return 0;
}

/* -1: the two never ran at the same time (one CPU), so nothing was tested */
static int shootdown_one(int unmap, long *stale)
{
	struct sigaction sa = { .sa_handler = sd_segv }, old;
	struct timespec d = { 0, 1000000 };
	pthread_t th;
	long h0;
	int k, ok, together = 0;

	sigaction(SIGSEGV, &sa, &old);
	sd_page = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	sd_page[0] = 0;
	sd_hits = 0;
	sd_faulted = sd_stop = 0;
	pthread_create(&th, NULL, sd_loop, unmap ? (void *) 1 : NULL);
	for (k = 0; k < 3000 && sd_hits < 1000; k++)		/* it has started */
		nanosleep(&d, NULL);
	/* both running right now: it counts on while this thread spins */
	for (k = 0; k < 200 && !together; k++) {
		together = sd_watch(1000, 20);
		if (!together)
			nanosleep(&d, NULL);
	}
	if (unmap)
		munmap(sd_page, 4096);
	else
		mprotect(sd_page, 4096, PROT_READ);
	/*
	 * Spin (so it keeps its CPU too) until it has either faulted or gone
	 * on using the page; a busy machine may not run it for a while.
	 */
	h0 = sd_hits;
	for (k = 0; k < 250 && !sd_faulted && sd_hits - h0 < 2; k++)
		sd_watch(2, 20);
	*stale = sd_hits - h0;
	if (!together || (!sd_faulted && *stale < 2))
		ok = -1;			/* it never ran again: nothing tested */
	else
		ok = sd_faulted && *stale <= 1;
	sd_stop = 1;
	pthread_join(th, NULL);
	sigaction(SIGSEGV, &old, NULL);
	if (!unmap)
		munmap(sd_page, 4096);
	return ok;
}

static int shootdown_tests(void)
{
	long s1 = -1, s2 = -1;
	int ok1 = shootdown_one(0, &s1), ok2 = shootdown_one(1, &s2);

	printf("cohost-hello: threads: a sibling running at the same time saw mprotect after %ld "
	       "stale writes, munmap after %ld stale reads (%s)\n", s1, s2,
	       ok1 < 0 || ok2 < 0 ? "not run at the same time, one CPU or busy?" :
	       ok1 && ok2 ? "ok" : "WRONG");
	fflush(stdout);
	return !ok1 || !ok2;
}

/*
 * C2.2: ptrace between co-hosted processes. Tracer and tracee each run in
 * a borrower of their own; everything the tracer asks for goes through the
 * kernel, which has to see (and change) what the tracee's borrower has in
 * its registers and its own mappings of the tracee's memory.
 */
asm(".text\n.balign 16\n.globl cx_ret5\n.type cx_ret5, %function\n"
    "cx_ret5:\n\tmov w0, #5\n\tret\n.size cx_ret5, 8\n");
int cx_ret5(void);
extern char __executable_start[], etext[];
static volatile long cx_var = 0x1111;
static volatile unsigned long cx_spins;

static int in_text(unsigned long pc)
{
	return pc >= (unsigned long) __executable_start && pc < (unsigned long) etext;
}

static int get_regs(pid_t pid, struct user_regs_struct *r)
{
	struct iovec iov = { r, sizeof(*r) };

	return ptrace(PTRACE_GETREGSET, pid, (void *) NT_PRSTATUS, &iov) || iov.iov_len != sizeof(*r);
}

static void ms_sleep(int ms)
{
	struct timespec d = { 0, ms * 1000000L };

	nanosleep(&d, NULL);
}

#define PFAIL(what) do { if (nf < 8) fails[nf] = (what); nf++; } while (0)

static int ptrace_tests(void)
{
	const char *fails[8];
	int nf = 0, st, k, nr, stops = 0, found = 0;
	struct user_regs_struct r;
	struct __ptrace_syscall_info si;
	struct iovec iov;
	unsigned long c1 = 0, c2 = 0, c3 = 0, gpid = 0;
	long v, old;
	pid_t pid, w, g = -1;
	int saw_fork = 0, saw_gstop = 0, gexit = -1, saw_exec = 0, cexit = -1;
	struct timespec t0, t1;

	clock_gettime(CLOCK_MONOTONIC, &t0);
	/* A: TRACEME, peek/poke data and text, registers, syscall stops, redirect */
	pid = fork();
	if (pid == 0) {
		long ret;
		int f;

		ptrace(PTRACE_TRACEME, 0, 0, 0);
		raise(SIGSTOP);
		ret = syscall(__NR_getpgid, 0x4242L);	/* the tracer makes it getpid */
		f = cx_ret5();				/* the tracer patched it to 9 */
		_exit((cx_var == 0x1234) + 2 * (ret == getpid()) + 4 * (f == 9));
	}
	if (waitpid(pid, &st, 0) != pid || !WIFSTOPPED(st) || WSTOPSIG(st) != SIGSTOP) {
		PFAIL("traceme-stop");
		kill(pid, SIGKILL);
		waitpid(pid, &st, 0);
		goto attach;
	}
	ptrace(PTRACE_SETOPTIONS, pid, 0, PTRACE_O_TRACESYSGOOD | PTRACE_O_EXITKILL);
	errno = 0;
	v = ptrace(PTRACE_PEEKDATA, pid, (void *) &cx_var, 0);
	if (errno || v != 0x1111)
		PFAIL("peekdata");
	if (ptrace(PTRACE_POKEDATA, pid, (void *) &cx_var, (void *) 0x1234L))
		PFAIL("pokedata");
	if (get_regs(pid, &r) || !in_text(r.pc) || !r.sp)
		PFAIL("getregset");
	errno = 0;
	old = ptrace(PTRACE_PEEKTEXT, pid, (void *) cx_ret5, 0);
	if (errno || (old & 0xffffffffUL) != 0x528000a0UL ||		/* mov w0, #5 */
	    ptrace(PTRACE_POKETEXT, pid, (void *) cx_ret5,
		   (void *) 0xd65f03c052800120UL))			/* mov w0, #9; ret */
		PFAIL("poketext");
	for (k = 0; k < 24 && !found; k++) {
		if (ptrace(PTRACE_SYSCALL, pid, 0, 0) || waitpid(pid, &st, 0) != pid ||
		    !WIFSTOPPED(st) || WSTOPSIG(st) != (SIGTRAP | 0x80))
			break;
		stops++;
		if (ptrace(PTRACE_GET_SYSCALL_INFO, pid, (void *) sizeof(si), &si) <= 0)
			break;
		if (si.op != PTRACE_SYSCALL_INFO_ENTRY || si.entry.nr != __NR_getpgid)
			continue;
		found = 1;
		nr = -1;
		iov.iov_base = &nr;
		iov.iov_len = sizeof(nr);
		if (ptrace(PTRACE_GETREGSET, pid, (void *) NT_ARM_SYSTEM_CALL, &iov) ||
		    nr != __NR_getpgid || si.entry.args[0] != 0x4242 ||
		    get_regs(pid, &r) || r.regs[0] != 0x4242)
			PFAIL("syscall-entry");
		nr = __NR_getpid;
		if (ptrace(PTRACE_SETREGSET, pid, (void *) NT_ARM_SYSTEM_CALL, &iov))
			PFAIL("set-syscall");
	}
	if (!found) {
		PFAIL("syscall-stops");
	} else if (ptrace(PTRACE_SYSCALL, pid, 0, 0) || waitpid(pid, &st, 0) != pid ||
		   !WIFSTOPPED(st) ||
		   ptrace(PTRACE_GET_SYSCALL_INFO, pid, (void *) sizeof(si), &si) <= 0 ||
		   si.op != PTRACE_SYSCALL_INFO_EXIT || si.exit.rval != pid ||
		   get_regs(pid, &r) || r.regs[0] != (unsigned long) pid) {
		PFAIL("syscall-exit");
	}
	ptrace(PTRACE_CONT, pid, 0, 0);
	st = child_status(pid);
	if (!WIFEXITED(st) || WEXITSTATUS(st) != 7)
		PFAIL(!WIFEXITED(st) ? "tracee-died" : WEXITSTATUS(st) & 1 ? WEXITSTATUS(st) & 2 ?
		      "tracee-saw-old-text" : "tracee-redirect" : "tracee-saw-old-data");
	if (cx_ret5() != 5)
		PFAIL("tracer-text-changed");

attach:
	/* B: SEIZE + INTERRUPT a child that only spins in its own code */
	{
		int rd[2];
		char c;

		if (pipe(rd))
			rd[0] = rd[1] = -1;
		pid = fork();
		if (pid == 0) {
			cx_spins = 1;
			if (write(rd[1], "r", 1) != 1)
				_exit(1);
			for (;;)		/* from here on, no syscalls */
				cx_spins++;
		}
		close(rd[1]);
		if (read(rd[0], &c, 1) != 1)	/* it runs: a fresh borrower can take a while on QEMU */
			PFAIL("spinner-start");
		close(rd[0]);
	}
	ms_sleep(5);
	if (ptrace(PTRACE_SEIZE, pid, 0, (void *) PTRACE_O_EXITKILL) ||
	    ptrace(PTRACE_INTERRUPT, pid, 0, 0) || waitpid(pid, &st, 0) != pid ||
	    !WIFSTOPPED(st) || st >> 16 != PTRACE_EVENT_STOP) {
		PFAIL("seize-interrupt");
	} else {
		c1 = ptrace(PTRACE_PEEKDATA, pid, (void *) &cx_spins, 0);
		if (get_regs(pid, &r) || !in_text(r.pc))
			PFAIL("spinner-regs");
		ms_sleep(10);
		c2 = ptrace(PTRACE_PEEKDATA, pid, (void *) &cx_spins, 0);
		/* let it run again until it has counted on (up to ~1 s on a slow emulator) */
		for (k = 0, c3 = c2; k < 50 && c3 == c2; k++) {
			ptrace(PTRACE_CONT, pid, 0, 0);
			ms_sleep(20);
			if (ptrace(PTRACE_INTERRUPT, pid, 0, 0) || waitpid(pid, &st, 0) != pid ||
			    !WIFSTOPPED(st)) {
				PFAIL("interrupt-again");
				break;
			}
			c3 = ptrace(PTRACE_PEEKDATA, pid, (void *) &cx_spins, 0);
		}
		if (c1 != c2)
			PFAIL("ran-while-stopped");
		if (c3 <= c2)
			PFAIL("did-not-run-after-cont");
	}
	kill(pid, SIGKILL);
	st = child_status(pid);
	if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGKILL)
		PFAIL("kill-traced");

	/* C: fork and exec events, the new child traced from its first instruction */
	pid = fork();
	if (pid == 0) {
		ptrace(PTRACE_TRACEME, 0, 0, 0);
		raise(SIGSTOP);
		g = fork();
		if (g == 0)
			_exit(3);
		if (child_status(g) != (3 << 8))
			_exit(50);
		execl("/cohost/busybox", "true", (char *) NULL);
		_exit(access("/cohost/busybox", X_OK) ? 0 : 51);	/* no busybox: no exec event */
	}
	if (waitpid(pid, &st, 0) != pid || !WIFSTOPPED(st)) {
		PFAIL("event-stop");
	} else {
		ptrace(PTRACE_SETOPTIONS, pid, 0,
		       PTRACE_O_TRACEFORK | PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL);
		ptrace(PTRACE_CONT, pid, 0, 0);
		for (k = 0; k < 40 && cexit < 0; k++) {
			w = waitpid(-1, &st, __WALL);
			if (w < 0)
				break;
			if (w == pid) {
				if (WIFEXITED(st) || WIFSIGNALED(st)) {
					cexit = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
					continue;
				}
				if (st >> 16 == PTRACE_EVENT_FORK) {
					saw_fork++;
					ptrace(PTRACE_GETEVENTMSG, pid, 0, &gpid);
				} else if (st >> 16 == PTRACE_EVENT_EXEC) {
					saw_exec++;
				}
				ptrace(PTRACE_CONT, pid, 0, (void *) (long)
				       (st >> 16 || WSTOPSIG(st) == SIGTRAP ? 0 : WSTOPSIG(st)));
			} else {
				g = w;
				if (WIFEXITED(st)) {
					gexit = WEXITSTATUS(st);
				} else if (WIFSTOPPED(st)) {
					saw_gstop += WSTOPSIG(st) == SIGSTOP;
					ptrace(PTRACE_CONT, w, 0, 0);
				}
			}
		}
		if (saw_fork != 1 || (unsigned long) g != gpid || saw_gstop != 1 || gexit != 3)
			PFAIL("fork-event");
		if (cexit != 0 || saw_exec != (access("/cohost/busybox", X_OK) ? 0 : 1))
			PFAIL("exec-event");
	}
	if (cexit < 0) {
		kill(pid, SIGKILL);
		waitpid(pid, &st, __WALL);
	}

	/* D: a fault in the tracee is a signal stop first; passing it on kills it */
	pid = fork();
	if (pid == 0) {
		ptrace(PTRACE_TRACEME, 0, 0, 0);
		raise(SIGSTOP);
		*(volatile int *) 8 = 1;
		_exit(1);
	}
	{
		siginfo_t inf = { 0 };

		if (waitpid(pid, &st, 0) != pid || !WIFSTOPPED(st) ||
		    ptrace(PTRACE_CONT, pid, 0, 0) || waitpid(pid, &st, 0) != pid ||
		    !WIFSTOPPED(st) || WSTOPSIG(st) != SIGSEGV ||
		    ptrace(PTRACE_GETSIGINFO, pid, 0, &inf) || inf.si_addr != (void *) 8)
			PFAIL("fault-stop");
		ptrace(PTRACE_CONT, pid, 0, (void *) SIGSEGV);
		st = child_status(pid);
		if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGSEGV)
			PFAIL("fault-kill");
	}
	clock_gettime(CLOCK_MONOTONIC, &t1);

	printf("cohost-hello: ptrace: traceme, peek/poke data+text, regs, %d syscall stops, "
	       "redirect; seize/interrupt a spinner (%lu -> %lu -> %lu); fork/exec events; "
	       "fault stop; %ld ms (%s)\n", stops, c1, c2, c3,
	       (long) ((t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_nsec - t0.tv_nsec) / 1000000),
	       nf ? "WRONG" : "ok");
	for (k = 0; k < nf && k < 8; k++)
		printf("cohost-hello: ptrace: FAIL %s\n", fails[k]);
	fflush(stdout);
	return nf;
}

/*
 * 0048: the FP/SIMD registers across every way into and out of the kernel.
 * While a co-hosted entry runs, the guest's V0-V31, FPSR and FPCR are in the
 * host's signal frame; the kernel's copy is what it builds a guest signal
 * frame from and what rt_sigreturn, ptrace, fork and exec change. Each item
 * loads known values in assembly, does one thing there (a syscall, a load
 * that faults) and stores what it finds, so no compiled code runs between
 * the load and the check.
 */
struct fpr {
	__uint128_t v[32];
	unsigned long fpsr, fpcr;
};

/*
 * long fp_do(const struct fpr *in, struct fpr *out, long nr, long a0, long a1, long a2)
 * Loads *in, then: nr >= 0, syscall nr(a0, a1, a2); nr == -1, a load from
 * a0; nr == -2, a0 rounds of getpid() each followed by a1 spins. Stores the
 * registers in *out and returns x0, with d8-d15, FPSR and FPCR as they were.
 * fp_set(in) only loads *in, for a signal handler to clobber everything.
 */
asm(".text\n.balign 16\n.globl fp_do\n.type fp_do, %function\nfp_do:\n"
    "\tstp x29, x30, [sp, #-96]!\n\tmov x29, sp\n"
    "\tstp d8, d9, [sp, #16]\n\tstp d10, d11, [sp, #32]\n"
    "\tstp d12, d13, [sp, #48]\n\tstp d14, d15, [sp, #64]\n"
    "\tmrs x9, fpsr\n\tmrs x10, fpcr\n\tstp x9, x10, [sp, #80]\n"
    "\tmov x9, x0\n\tmov x10, x1\n"
    "\t.irp n, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, "
    "21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31\n"
    "\tldr q\\n, [x9, #(\\n * 16)]\n\t.endr\n"
    "\tadd x15, x9, #512\n\tldp x11, x12, [x15]\n\tmsr fpsr, x11\n\tmsr fpcr, x12\n"
    "\tcmn x2, #1\n\tb.eq 2f\n\tcmn x2, #2\n\tb.eq 3f\n"
    "\tmov x8, x2\n\tmov x0, x3\n\tmov x1, x4\n\tmov x2, x5\n"
    "\tmov x3, xzr\n\tmov x4, xzr\n\tmov x5, xzr\n\tsvc #0\n\tb 5f\n"
    "2:\tldr x11, [x3]\n\tb 5f\n"
    "3:\tmov x13, x3\n"
    "4:\tmov x8, #172\n\tsvc #0\n\tmov x14, x4\n"
    "6:\tsubs x14, x14, #1\n\tb.hi 6b\n\tsubs x13, x13, #1\n\tb.hi 4b\n"
    "5:\n"
    "\t.irp n, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, "
    "21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31\n"
    "\tstr q\\n, [x10, #(\\n * 16)]\n\t.endr\n"
    "\tmrs x11, fpsr\n\tmrs x12, fpcr\n\tadd x15, x10, #512\n\tstp x11, x12, [x15]\n"
    "\tldp x9, x10, [sp, #80]\n\tmsr fpsr, x9\n\tmsr fpcr, x10\n"
    "\tldp d8, d9, [sp, #16]\n\tldp d10, d11, [sp, #32]\n"
    "\tldp d12, d13, [sp, #48]\n\tldp d14, d15, [sp, #64]\n"
    "\tldp x29, x30, [sp], #96\n\tret\n.size fp_do, .-fp_do\n"
    ".globl fp_set\n.type fp_set, %function\nfp_set:\n"
    "\t.irp n, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, "
    "21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31\n"
    "\tldr q\\n, [x0, #(\\n * 16)]\n\t.endr\n"
    "\tadd x15, x0, #512\n\tldp x11, x12, [x15]\n\tmsr fpsr, x11\n\tmsr fpcr, x12\n\tret\n"
    ".size fp_set, .-fp_set\n");
long fp_do(const struct fpr *in, struct fpr *out, long nr, long a0, long a1, long a2);
void fp_set(const struct fpr *in);

/*
 * The whole of a program exec'd by item (d): ORs V0-V31 together and exits
 * with bit 0 if that is not zero, bit 1 for FPSR, bit 2 for FPCR. Position
 * independent, so fp_exec_test() copies it into a minimal ELF file.
 */
asm(".pushsection .rodata\n.balign 4\n.globl fpz_code\nfpz_code:\n"
    "\t.irp n, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, "
    "21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31\n"
    "\torr v0.16b, v0.16b, v\\n\\().16b\n\t.endr\n"
    "\tmov x1, v0.d[0]\n\tmov x2, v0.d[1]\n\torr x1, x1, x2\n\tcmp x1, #0\n\tcset x0, ne\n"
    "\tmrs x1, fpsr\n\tcmp x1, #0\n\tcset x2, ne\n\torr x0, x0, x2, lsl #1\n"
    "\tmrs x1, fpcr\n\tcmp x1, #0\n\tcset x2, ne\n\torr x0, x0, x2, lsl #2\n"
    "\tmov x8, #94\n\tsvc #0\n"		/* exit_group */
    ".globl fpz_end\nfpz_end:\n.popsection\n");
extern const unsigned char fpz_code[], fpz_end[];

#define FPCR_RZ_FZ	0x01c00000UL	/* round toward zero, flush to zero */
#define FPCR_RP_DN	0x02400000UL	/* round toward +inf, default NaN */
#define FPCR_RM		0x00800000UL	/* round toward -inf */

static void fp_fill(struct fpr *f, unsigned int tag, unsigned long fpsr, unsigned long fpcr)
{
	int i;

	for (i = 0; i < 32; i++)
		f->v[i] = ((__uint128_t) (0x5a00000000000000UL | (unsigned long) tag << 40 | i) << 64) |
			  (0xa5000000UL | (unsigned long) tag << 8 | i);
	f->fpsr = fpsr;
	f->fpcr = fpcr;
}

static int fp_eq(const struct fpr *a, const struct fpr *b)
{
	return !memcmp(a->v, b->v, sizeof(a->v)) && a->fpsr == b->fpsr && a->fpcr == b->fpcr;
}

/* the fpsimd_context record in a guest signal frame (asm/sigcontext.h) */
struct fp_rec {
	unsigned int magic, size, fpsr, fpcr;
	__uint128_t v[32];
};

static const struct fp_rec *fp_find(const mcontext_t *mc)
{
	const unsigned char *p = (const unsigned char *) mc->__reserved;
	unsigned long off = 0;

	while (off + 8 <= sizeof(mc->__reserved)) {
		const struct fp_rec *r = (const void *) (p + off);

		if (!r->magic || r->size < 8 || r->size > sizeof(mc->__reserved) - off)
			return NULL;
		if (r->magic == 0x46508001 && r->size >= sizeof(*r))	/* FPSIMD_MAGIC */
			return r;
		off += r->size;
	}
	return NULL;
}

static const struct fpr *fph_want, *fph_clobber;
static char *fph_page;
static volatile int fph_ran, fph_frame;

/*
 * Checks the frame against what the interrupted code had, then loads other
 * values into every register: rt_sigreturn has to put the old ones back.
 */
static void fp_handler(int sig, siginfo_t *si, void *ucv)
{
	const struct fp_rec *r = fp_find(&((ucontext_t *) ucv)->uc_mcontext);

	if (sig == SIGSEGV && si->si_addr != fph_page) {
		signal(SIGSEGV, SIG_DFL);	/* not ours: dies on the way back */
		return;
	}
	fph_ran++;
	fph_frame = r && !memcmp(r->v, fph_want->v, sizeof(r->v)) &&
		    r->fpsr == fph_want->fpsr && r->fpcr == fph_want->fpcr;
	if (sig == SIGSEGV)
		mprotect(fph_page, 4096, PROT_READ | PROT_WRITE);
	fp_set(fph_clobber);
}

static void *fp_thread(void *arg)
{
	unsigned long v;

	asm volatile("mrs %0, fpcr" : "=r" (v));
	*(unsigned long *) arg = v;
	return NULL;
}

/* (d): a minimal static ELF around fpz_code, exec'd with V and FPCR loaded */
static int fp_exec_test(const struct fpr *a)
{
	static const char path[] = "/cohost-fpz";
	unsigned long base = 0x400000, hdr = sizeof(Elf64_Ehdr) + sizeof(Elf64_Phdr);
	unsigned long len = fpz_end - fpz_code;
	unsigned char buf[1024] = { 0 };
	Elf64_Ehdr *eh = (void *) buf;
	Elf64_Phdr *ph = (void *) (buf + sizeof(*eh));
	char *argv[] = { (char *) path, NULL }, *envp[] = { NULL };
	struct fpr got;
	int fd, st;
	pid_t pid;

	if (hdr + len > sizeof(buf))
		return -1;
	memcpy(eh->e_ident, ELFMAG, SELFMAG);
	eh->e_ident[EI_CLASS] = ELFCLASS64;
	eh->e_ident[EI_DATA] = ELFDATA2LSB;
	eh->e_ident[EI_VERSION] = EV_CURRENT;
	eh->e_type = ET_EXEC;
	eh->e_machine = EM_AARCH64;
	eh->e_version = EV_CURRENT;
	eh->e_entry = base + hdr;
	eh->e_phoff = sizeof(*eh);
	eh->e_ehsize = sizeof(*eh);
	eh->e_phentsize = sizeof(*ph);
	eh->e_phnum = 1;
	ph->p_type = PT_LOAD;
	ph->p_flags = PF_R | PF_X;
	ph->p_vaddr = ph->p_paddr = base;
	ph->p_filesz = ph->p_memsz = hdr + len;
	ph->p_align = 0x10000;
	memcpy(buf + hdr, fpz_code, len);
	fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0755);
	if (fd < 0)
		return -1;
	if (write(fd, buf, hdr + len) != (ssize_t) (hdr + len)) {
		close(fd);
		return -1;
	}
	close(fd);
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		fp_do(a, &got, __NR_execve, (long) path, (long) argv, (long) envp);
		_exit(100);
	}
	st = child_status(pid);
	unlink(path);
	return WIFEXITED(st) ? WEXITSTATUS(st) : 200;
}

static int fp_items(void)
{
	struct fpr a, b, c, got;
	struct sigaction sa = { 0 }, old_usr1, old_segv;
	struct { __uint128_t v[32]; unsigned int fpsr, fpcr; } u;
	struct iovec iov = { &u, sizeof(u) };
	int frame1, ret1, frame2, ret2, kid = -1, par, thr, ex, pget = 0, pset = -1, ctl = 0;
	unsigned long tfpcr = 0, saved;
	pthread_t th;
	pid_t pid, kids[3];
	int st, k;

	fp_fill(&a, 0xa1, 0x08000001UL, FPCR_RZ_FZ);
	fp_fill(&b, 0xb2, 0x00000008UL, FPCR_RM);
	fp_fill(&c, 0xc3, 0x00000016UL, FPCR_RP_DN);

	/* (a) a signal: the handler's frame has them; after its return they are back */
	sa.sa_sigaction = fp_handler;
	sa.sa_flags = SA_SIGINFO;
	sigaction(SIGUSR1, &sa, &old_usr1);
	sigaction(SIGSEGV, &sa, &old_segv);
	fph_want = &a;
	fph_clobber = &c;
	fph_ran = fph_frame = 0;
	fp_do(&a, &got, __NR_kill, getpid(), SIGUSR1, 0);
	frame1 = fph_ran == 1 && fph_frame;
	ret1 = fp_eq(&got, &a);

	/* (b) the same across a fault the handler fixes */
	fph_page = mmap(NULL, 4096, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	fph_ran = fph_frame = 0;
	if (fph_page != MAP_FAILED)
		fp_do(&a, &got, -1, (long) fph_page, 0, 0);
	frame2 = fph_ran == 1 && fph_frame;
	ret2 = fph_ran == 1 && fp_eq(&got, &a);
	if (fph_page != MAP_FAILED)
		munmap(fph_page, 4096);
	sigaction(SIGSEGV, &old_segv, NULL);
	sigaction(SIGUSR1, &old_usr1, NULL);

	/* (c) fork: the child starts with the parent's registers, all of them */
	fflush(stdout);
	pid = fp_do(&a, &got, __NR_clone, SIGCHLD, 0, 0);
	if (pid == 0)
		_exit(fp_eq(&got, &a) ? 0 : 1);
	par = fp_eq(&got, &a);
	if (pid > 0) {
		st = child_status(pid);
		kid = WIFEXITED(st) ? WEXITSTATUS(st) : -1;
	}
	/* ... and a new thread its creator's FPCR */
	asm volatile("mrs %0, fpcr" : "=r" (saved));
	asm volatile("msr fpcr, %0" : : "r" (FPCR_RZ_FZ));
	if (!pthread_create(&th, NULL, fp_thread, &tfpcr))
		pthread_join(th, NULL);
	asm volatile("msr fpcr, %0" : : "r" (saved));
	thr = tfpcr == FPCR_RZ_FZ;

	/* (d) exec: the new program starts with all of it zero */
	ex = fp_exec_test(&a);

	/* (e) ptrace: NT_PRFPREG reads what the stopped tracee has, and writes it */
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		if (ptrace(PTRACE_TRACEME, 0, 0, 0))
			_exit(3);
		fp_do(&a, &got, __NR_kill, getpid(), SIGSTOP, 0);
		_exit(fp_eq(&got, &b) ? 0 : fp_eq(&got, &a) ? 1 : 2);
	}
	if (pid > 0 && waitpid(pid, &st, 0) == pid && WIFSTOPPED(st) && WSTOPSIG(st) == SIGSTOP) {
		if (!ptrace(PTRACE_GETREGSET, pid, (void *) NT_PRFPREG, &iov) && iov.iov_len >= 520)
			pget = !memcmp(u.v, a.v, sizeof(u.v)) && u.fpsr == a.fpsr && u.fpcr == a.fpcr;
		memcpy(u.v, b.v, sizeof(u.v));
		u.fpsr = b.fpsr;
		u.fpcr = b.fpcr;
		iov.iov_len = 520;
		ptrace(PTRACE_SETREGSET, pid, (void *) NT_PRFPREG, &iov);
		ptrace(PTRACE_CONT, pid, 0, 0);
		st = child_status(pid);
		pset = WIFEXITED(st) ? WEXITSTATUS(st) : -1;
	} else if (pid > 0) {
		kill(pid, SIGKILL);
		waitpid(pid, &st, 0);
	}

	/* control: syscalls and preemption, three processes at once, nothing else */
	fflush(stdout);
	for (k = 0; k < 3; k++) {
		kids[k] = fork();
		if (kids[k] == 0) {
			struct fpr mine;

			fp_fill(&mine, 0xd0 + k, 0x00000010UL, FPCR_RP_DN);
			fp_do(&mine, &got, -2, 3000, 2000, 0);
			_exit(fp_eq(&got, &mine) ? 0 : 1);
		}
	}
	for (k = 0; k < 3; k++) {
		st = kids[k] > 0 ? child_status(kids[k]) : -1;
		ctl += WIFEXITED(st) && WEXITSTATUS(st) == 0;
	}

	k = frame1 && ret1 && frame2 && ret2 && kid == 0 && par && thr && ex == 0 &&
	    pget && pset == 0 && ctl == 3;
	printf("cohost-hello: fp: signal frame %s, sigreturn %s; segv frame %s, return %s; "
	       "fork child %s, parent %s, thread fpcr %s; exec %s (%d); ptrace get %s, set %s (%d); "
	       "control %d/3 (%s)\n",
	       frame1 ? "ok" : "bad", ret1 ? "ok" : "bad", frame2 ? "ok" : "bad",
	       ret2 ? "ok" : "bad", kid == 0 ? "ok" : "bad", par ? "ok" : "bad",
	       thr ? "ok" : "bad", ex == 0 ? "ok" : "bad", ex, pget ? "ok" : "bad",
	       pset == 0 ? "ok" : "bad", pset, ctl, k ? "ok" : "WRONG");
	fflush(stdout);
	return !k;
}

/*
 * In a child: under cohost_test, a fault the first task cannot resolve
 * ends the test (cx_fault), and item (b) needs the SIGSEGV delivered.
 */
static int fp_tests(void)
{
	int st;
	pid_t pid;

	fflush(stdout);
	pid = fork();
	if (pid == 0)
		_exit(fp_items());
	st = child_status(pid);
	if (WIFEXITED(st) && WEXITSTATUS(st) <= 1)
		return WEXITSTATUS(st);
	printf("cohost-hello: fp: the test process ended with status %#x (WRONG)\n", st);
	fflush(stdout);
	return 1;
}

/*
 * 0049: entry hygiene. An interrupt, a fault or a relayed signal is not a
 * syscall: the kernel's restart handling (do_signal) must not look at the
 * number of the task's last real one. Thread A spins in assembly with
 * x0 = -ERESTARTSYS right after a getpid(), while signals keep reaching
 * it: x0 must stay, and no instruction may run twice (a restart steps the
 * pc back by one). Every instruction of the loop but the load and the
 * branch moves a counter of its own, and the one before the loop runs once.
 */
struct rs {
	volatile int stop, ready, tid, pad;
	long x0, x1, x2, x3, x7;
	volatile long hits, sent, stops;
};

asm(".text\n.balign 16\n.globl rs_spin\n.type rs_spin, %function\nrs_spin:\n"
    "\tmov x9, x0\n\tmov x8, #172\n\tsvc #0\n"		/* getpid: a syscall nr >= 0 */
    "\tmov x0, #-512\n"					/* -ERESTARTSYS */
    "\tmov x1, xzr\n\tmov x2, xzr\n\tmov x3, xzr\n\tmov x7, xzr\n"
    "\tmov w10, #1\n\tstr w10, [x9, #4]\n"
    "\tadd x7, x7, #1\n"				/* once: again only if pc - 4 */
    "1:\tadd x1, x1, #1\n\tadd x2, x2, #1\n\tldr w10, [x9]\n\tadd x3, x3, #1\n"
    "\tcbz w10, 1b\n"
    "\tstp x0, x1, [x9, #16]\n\tstp x2, x3, [x9, #32]\n\tstr x7, [x9, #48]\n\tret\n"
    ".size rs_spin, .-rs_spin\n");
void rs_spin(struct rs *s);

static struct rs *rs_s;

static void rs_on_usr1(int sig)
{
	rs_s->hits++;
}

static void *rs_thread(void *arg)
{
	struct rs *s = arg;

	s->tid = syscall(SYS_gettid);
	rs_spin(s);
	return NULL;
}

/* variant 0: a handler without SA_RESTART, 1: with it, 2: SIG_IGN (the parent stops and continues us) */
static void rs_child(struct rs *s, int variant)
{
	struct sigaction sa = { 0 };
	long t0 = now_us(), h;
	pthread_t th;
	int k;

	alarm(60);
	rs_s = s;
	sa.sa_handler = variant == 2 ? SIG_IGN : rs_on_usr1;
	sa.sa_flags = variant == 1 ? SA_RESTART : 0;
	sigaction(SIGUSR1, &sa, NULL);
	if (pthread_create(&th, NULL, rs_thread, s))
		_exit(2);
	while (!s->ready && now_us() - t0 < 10000000)
		sched_yield();
	for (k = 0; k < 2000 && now_us() - t0 < 10000000; k++) {
		long t1 = now_us();

		h = s->hits;
		syscall(SYS_tgkill, getpid(), s->tid, SIGUSR1);
		s->sent++;
		do
			sched_yield();
		while (variant != 2 && s->hits == h && now_us() - t1 < 50000);
	}
	if (variant != 2)
		s->stop = 1;
	pthread_join(th, NULL);
	_exit(0);
}

static const char *rs_run(struct rs *s, int variant, long *n)
{
	long t0;
	pid_t pid;
	int st;

	memset(s, 0, sizeof(*s));
	fflush(stdout);
	pid = fork();
	if (pid == 0)
		rs_child(s, variant);
	if (pid < 0)
		return "no fork";
	if (variant == 2) {
		t0 = now_us();
		while (!s->ready && now_us() - t0 < 10000000)
			sched_yield();
		while (s->stops < 100 && now_us() - t0 < 10000000) {
			if (kill(pid, SIGSTOP) || waitpid(pid, &st, WUNTRACED) != pid || !WIFSTOPPED(st))
				break;
			if (kill(pid, SIGCONT) || waitpid(pid, &st, WCONTINUED) != pid)
				break;
			s->stops++;
		}
		s->stop = 1;
	}
	st = child_status(pid);
	*n = variant == 2 ? s->stops : s->hits;
	if (!WIFEXITED(st) || WEXITSTATUS(st))
		return "died";
	if (s->x0 != -512)
		return "x0 changed";
	if (s->x7 != 1 || s->x1 != s->x2 || s->x2 != s->x3)
		return "repeated";
	return *n > 0 ? "ok" : "none";
}

static volatile char *fa_want;

/* the frame's fault_address is the faulting address, as si_addr */
static void fa_handler(int sig, siginfo_t *si, void *ucv)
{
	ucontext_t *uc = ucv;
	int code = sig == SIGBUS ? BUS_ADRALN : SEGV_ACCERR;

	_exit((si->si_addr == (void *) fa_want ? 0 : 1) |
	      (uc->uc_mcontext.fault_address == (unsigned long) fa_want ? 0 : 2) |
	      (si->si_code == code ? 0 : 4));
}

/* a forked child: under cohost_test the first task's unresolved fault ends the test */
static int fa_run(int sig, long *ms)
{
	long t0 = now_us();
	pid_t pid;
	int st;

	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		struct sigaction sa = { 0 };
		char *p = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		unsigned long v;

		if (p == MAP_FAILED)
			_exit(8);
		sa.sa_sigaction = fa_handler;
		sa.sa_flags = SA_SIGINFO;
		sigaction(sig, &sa, NULL);
		alarm(2);
		if (sig == SIGBUS) {
			/*
			 * An exclusive load must be aligned: the host says SIGBUS,
			 * BUS_ADRALN. Off by 4 and across a 16-byte boundary, which
			 * FEAT_LSE2 does not excuse either.
			 */
			p[12] = 1;
			fa_want = p + 12;
			asm volatile("ldxr %0, [%1]" : "=r" (v) : "r" (fa_want) : "memory");
		} else {
			mprotect(p + 4096, 4096, PROT_READ);
			fa_want = p + 4096 + 0x124;
			*fa_want = 1;
		}
		_exit(9);
	}
	st = child_status(pid);
	*ms = (now_us() - t0) / 1000;
	return WIFEXITED(st) ? WEXITSTATUS(st) : 100 + (WIFSIGNALED(st) ? WTERMSIG(st) : 0);
}

static int hyg_tests(void)
{
	struct rs *s = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	const char *r[3];
	long n[3], segv_ms, bus_ms;
	int segv, bus, k, ok;

	if (s == MAP_FAILED)
		return 1;
	for (k = 0; k < 3; k++)
		r[k] = rs_run(s, k, &n[k]);
	munmap(s, 4096);
	segv = fa_run(SIGSEGV, &segv_ms);
	bus = fa_run(SIGBUS, &bus_ms);
	ok = !strcmp(r[0], "ok") && !strcmp(r[1], "ok") && !strcmp(r[2], "ok") && !segv && !bus;
	printf("cohost-hello: restart: x0=-512 spin, %ld signals to a handler %s, %ld with SA_RESTART %s, "
	       "%ld stops with SIG_IGN %s; segv fault_address %s (%d); misaligned ldxr %s (%d) in %ld ms (%s)\n",
	       n[0], r[0], n[1], r[1], n[2], r[2], segv ? "bad" : "ok", segv,
	       bus ? "bad" : "ok", bus, bus_ms, ok ? "ok" : "WRONG");
	fflush(stdout);
	return !ok;
}

/*
 * 0050: a shootdown sent with the page-table lock held. Q, another
 * process, pages out (A) or breaks copy-on-write in (B) P's memory: the
 * kernel clears P's PTE under P's page_table_lock and sends an IPI to
 * every CPU, the one running P's host process drops the page. P meanwhile
 * keeps going through the way back to user mode (getppid(), faults),
 * which syncs P's mm under that same lock. Before 0050 P's CPU waited for
 * the lock with IPIs blocked and Q's CPU for P's: both stopped for good.
 * The kernel's cohost_shoot_delay_us=200 holds the lock longer before
 * each IPI, which makes that a certainty rather than a matter of time.
 */
#ifndef SYS_pidfd_open
#define SYS_pidfd_open 434
#endif
#ifndef SYS_process_madvise
#define SYS_process_madvise 440
#endif
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif
#define PO_PAGES	64
#define PO_WORDS	(4096 / sizeof(unsigned long))

struct po {
	volatile int ready, stop, round, done;
	volatile unsigned long base;
	volatile long iters, touches, bad, err;
};

/* A, P's thread: every page holds its index and how often it was written */
static void *po_touch(void *arg)
{
	struct po *c = arg;
	long k = 0;

	while (!c->stop) {
		volatile unsigned long *w = (unsigned long *) (c->base + (k % PO_PAGES) * 4096);

		getppid();
		if (w[0] != (unsigned long) (k % PO_PAGES))
			c->bad++;
		w[1]++;
		k++;
	}
	c->touches = k;
	return NULL;
}

/* A, P: a file of its own, MAP_SHARED (no swap here: anonymous memory is not paged out) */
static int po_a_p(struct po *c)
{
	struct timespec d = { 0, 10000000 };
	unsigned long sum = 0;
	pthread_t th;
	char *p;
	int fd = syscall(SYS_memfd_create, "po", 0), i;

	if (fd < 0 || ftruncate(fd, PO_PAGES * 4096))
		return 2;
	p = mmap(NULL, PO_PAGES * 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	if (p == MAP_FAILED)
		return 3;
	for (i = 0; i < PO_PAGES; i++)
		((unsigned long *) (p + i * 4096))[0] = i;
	c->base = (unsigned long) p;
	if (pthread_create(&th, NULL, po_touch, c))
		return 4;
	c->ready = 1;
	while (!c->stop)
		nanosleep(&d, NULL);
	pthread_join(th, NULL);
	for (i = 0; i < PO_PAGES; i++)
		sum += ((unsigned long *) (p + i * 4096))[1];
	return c->bad || sum != (unsigned long) c->touches ? 1 : 0;
}

/* A, Q: process_madvise(MADV_PAGEOUT) over all of P's file, again and again */
static int po_a_q(struct po *c, pid_t p)
{
	long t0 = now_us();
	struct iovec iov;
	int fd;

	while (!c->ready && now_us() - t0 < 10000000)
		sched_yield();
	iov.iov_base = (void *) c->base;
	iov.iov_len = PO_PAGES * 4096;
	t0 = now_us();
	while (c->ready && c->iters < 10000 && now_us() - t0 < 20000000) {
		fd = syscall(SYS_pidfd_open, p, 0);
		if (fd < 0 || syscall(SYS_process_madvise, fd, &iov, 1, MADV_PAGEOUT, 0) < 0) {
			c->err = errno;
			break;
		}
		close(fd);
		c->iters++;
	}
	c->stop = 1;
	return 0;
}

/*
 * B, P (one thread): forks C each round, so its pages are copy-on-write,
 * and spins on getppid() and reads while Q writes them all: each write
 * copies the page for P. After it P must read Q's values -- not C's,
 * still in the host mapping if the shootdown had missed -- and C its own.
 */
static int po_b_p(struct po *c)
{
	unsigned long *p = mmap(NULL, PO_PAGES * 4096, PROT_READ | PROT_WRITE,
				MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	volatile unsigned long *v;
	unsigned long s = 0;
	int r, i, st;
	pid_t ch;

	if (p == MAP_FAILED)
		return 3;
	memset(p, 0, PO_PAGES * 4096);
	v = p;
	c->base = (unsigned long) p;
	c->ready = 1;
	for (r = 0; !c->stop; r++) {
		fflush(stdout);
		ch = fork();
		if (ch == 0) {
			struct timespec d = { 0, 1000000 };

			while (c->done != r && !c->stop)
				nanosleep(&d, NULL);
			for (i = 0; i < PO_PAGES; i++)
				if (v[i * PO_WORDS] != (unsigned long) r ||
				    v[i * PO_WORDS + PO_WORDS - 1] != (unsigned long) r)
					_exit(1);
			_exit(0);
		}
		if (ch < 0)
			return 5;
		__atomic_store_n(&c->round, r, __ATOMIC_RELEASE);
		while (__atomic_load_n(&c->done, __ATOMIC_ACQUIRE) != r && !c->stop) {
			getppid();
			for (i = 0; i < PO_PAGES; i++)
				s += v[i * PO_WORDS];
		}
		if (__atomic_load_n(&c->done, __ATOMIC_ACQUIRE) == r)
			for (i = 0; i < PO_PAGES; i++)
				if (v[i * PO_WORDS] != (unsigned long) r + 1 ||
				    v[i * PO_WORDS + PO_WORDS - 1] != (unsigned long) r + 1)
					c->bad++;
		st = child_status(ch);
		if (!WIFEXITED(st) || WEXITSTATUS(st))
			c->bad++;
	}
	c->touches = s;		/* keep the reads */
	return c->bad ? 1 : 0;
}

/* B, Q: process_vm_writev() of round r + 1 over all of P's pages */
static int po_b_q(struct po *c, pid_t p)
{
	static unsigned long buf[PO_PAGES * PO_WORDS];
	long t0 = now_us();
	struct iovec l = { buf, sizeof(buf) }, rv;
	int r;
	size_t i;

	while (!c->ready && now_us() - t0 < 10000000)
		sched_yield();
	rv.iov_base = (void *) c->base;
	rv.iov_len = sizeof(buf);
	t0 = now_us();
	for (r = 0; c->ready && r < 300 && now_us() - t0 < 15000000; r++) {
		while (__atomic_load_n(&c->round, __ATOMIC_ACQUIRE) != r && now_us() - t0 < 15000000)
			sched_yield();
		if (c->round != r)
			break;
		for (i = 0; i < PO_PAGES * PO_WORDS; i++)
			buf[i] = r + 1;
		if (syscall(SYS_process_vm_writev, p, &l, 1, &rv, 1, 0) != (long) sizeof(buf)) {
			c->err = errno ? errno : -1;
			break;
		}
		c->iters++;
		__atomic_store_n(&c->done, r, __ATOMIC_RELEASE);
	}
	c->stop = 1;
	return 0;
}

/*
 * "shootdowns S shot H irqoff I" from /proc/cohost, mounting proc if need
 * be; 1 if found, 3 if this process is listed there too (co-hosted)
 */
static int po_stat(long v[3])
{
	const char *dir = "/cohost-po-proc";
	char path[64], line[160];
	int mounted = 0, found = 0;
	FILE *f;

	f = fopen("/proc/cohost", "r");
	if (!f) {
		mkdir(dir, 0755);
		if (mount("proc", dir, "proc", 0, NULL) == 0)
			mounted = 1;
		snprintf(path, sizeof(path), "%s/cohost", dir);
		f = fopen(path, "r");
	}
	while (f && fgets(line, sizeof(line), f)) {
		int pid;

		if (sscanf(line, "user_drops %*d shootdowns %ld shot %ld irqoff %ld",
			   &v[0], &v[1], &v[2]) == 3)
			found |= 1;
		if (sscanf(line, "task %d ", &pid) == 1 && pid == getpid())
			found |= 2;
	}
	if (f)
		fclose(f);
	if (mounted)
		umount(dir);
	rmdir(dir);
	return found;
}

/* P, then Q; Q stops P. The status of each: 0 ok, 1 data wrong, more: no test */
static void po_pair(int variant, struct po *c, int *sp, int *sq)
{
	pid_t p, q;

	memset(c, 0, sizeof(*c));
	c->round = c->done = -1;
	fflush(stdout);
	p = fork();
	if (p == 0) {
		alarm(120);
		_exit(variant ? po_b_p(c) : po_a_p(c));
	}
	q = p > 0 ? fork() : -1;
	if (q == 0) {
		alarm(120);
		_exit(variant ? po_b_q(c, p) : po_a_q(c, p));
	}
	if (q < 0)
		c->stop = 1;
	*sp = p > 0 ? child_status(p) : -1;
	*sq = q > 0 ? child_status(q) : -1;
}

static int po_tests(void)
{
	struct po *c = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	long v0[3] = { 0 }, v1[3] = { 0 }, a_it, a_err, a_bad, b_it, b_err, b_bad;
	int pa, qa, pb, qb, st0, st1, ncpu = sysconf(_SC_NPROCESSORS_ONLN), ok;

	if (c == MAP_FAILED)
		return 1;
	st0 = po_stat(v0);
	po_pair(0, c, &pa, &qa);
	a_it = c->iters, a_err = c->err, a_bad = c->bad;
	po_pair(1, c, &pb, &qb);
	b_it = c->iters, b_err = c->err, b_bad = c->bad;
	st1 = po_stat(v1);
	munmap(c, 4096);
	ok = WIFEXITED(pa) && !WEXITSTATUS(pa) && WIFEXITED(qa) && !WEXITSTATUS(qa) &&
	     WIFEXITED(pb) && !WEXITSTATUS(pb) && WIFEXITED(qb) && !WEXITSTATUS(qb) &&
	     !a_err && !b_err && a_it > 0 && b_it > 0;
	/* co-hosted on more than one CPU: P's CPU must have been shot at least once */
	if (ok && (st0 & st1 & 3) == 3 && ncpu > 1 && v1[1] == v0[1])
		ok = 0;
	printf("cohost-hello: pageout: A %ld pageouts by another process, P %s (%#x/%#x, err %ld, bad %ld); "
	       "B %ld copy-on-write rounds, P %s (%#x/%#x, err %ld, bad %ld); %d cpus, "
	       "shootdowns +%ld shot +%ld irqoff +%ld (%s)\n",
	       a_it, WIFEXITED(pa) && !WEXITSTATUS(pa) ? "ok" : "bad", pa, qa, a_err, a_bad,
	       b_it, WIFEXITED(pb) && !WEXITSTATUS(pb) ? "ok" : "bad", pb, qb, b_err, b_bad, ncpu,
	       v1[0] - v0[0], v1[1] - v0[1], v1[2] - v0[2], ok ? "ok" : "WRONG");
	fflush(stdout);
	return !ok;
}

/*
 * 0051: the kernel's vmalloc unmap log, driven from here through
 * /proc/cohost-kvm-test (kernel/cohost_test.c, there with cohost_test or
 * cohost_kvm_test=1). This process's host process maps a kernel test
 * page, sleeps while the kernel unmaps it and maps a new generation
 * there, and must read the new one once it runs again. "lap": the log
 * goes round inside its replay, before the slot is read. "tag": the
 * unmap was logged by a gone borrower that had this host pid. "kproc":
 * the kernel process drops all of vmalloc space, a log behind or lapped,
 * and must keep what init_mm maps mapped (its CPU threads' stacks). "ipi"
 * (0063): another CPU, in the kernel process, reads a vmalloc page this
 * process's borrower just allocated, inside its IPI handler. "hostbuf"
 * (0065): the kernel hands the host a vmalloc buffer this process's
 * borrower does not map, for a write and a read on a socket. Each
 * in a child of its own. Not co-hosted (or no such file): skipped.
 */
static int kv_one(const char *path, const char *cmd, char *line, int len)
{
	int fd, r, e;

	fd = open(path, O_RDWR);
	if (fd < 0)
		return -errno;
	r = write(fd, cmd, strlen(cmd));
	e = r < 0 ? errno : 0;
	lseek(fd, 0, SEEK_SET);
	r = read(fd, line, len - 1);
	line[r > 0 ? r : 0] = 0;
	if (r > 0 && line[r - 1] == '\n')
		line[r - 1] = 0;
	close(fd);
	return -e;
}

/*
 * 0057, "irqoff": a thread T of this process writes a counter into a page
 * of its own, with no syscalls, while the kernel write-protects that page
 * and flushes it with interrupts off from the kernel process; T must fault
 * before its next write (ks_run() in kernel/cohost_test.c). Needs T and
 * the kernel thread on two CPUs at once.
 */
static volatile unsigned long *ks_page;
static volatile int ks_stop, ks_tid;

static void *ks_loop(void *unused)
{
	ks_tid = syscall(SYS_gettid);
	while (!ks_stop)
		(*ks_page)++;
	return NULL;
}

static int ks_child(const char *path, char *line, int len)
{
	char cmd[48];
	pthread_t th;
	unsigned long v;
	int e, k;

	ks_page = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (ks_page == MAP_FAILED)
		return -ENOMEM;
	*ks_page = 1;
	if (pthread_create(&th, NULL, ks_loop, NULL))
		return -EAGAIN;
	for (k = 0, v = *ks_page; k < 1000 && (!ks_tid || *ks_page == v); k++)
		ms_sleep(1);		/* it has started writing */
	snprintf(cmd, sizeof(cmd), "irqoff %lx %d", (unsigned long) ks_page, ks_tid);
	e = kv_one(path, cmd, line, len);
	ks_stop = 1;
	pthread_join(th, NULL);
	return e;
}

/*
 * 0064: a new host thread the host is slow to run ("tstart N": it sleeps
 * N ms before its first instruction). Its task is given a CPU meanwhile
 * (this thread sleeps in the join), and the other thread's membarrier
 * sends that CPU an IPI, which goes to the sleeping host thread. It must
 * stay pending until the thread has set itself up.
 */
static volatile int ts_stop;

static void *ts_ipis(void *unused)
{
	while (!ts_stop)
		syscall(SYS_membarrier, 8 /* PRIVATE_EXPEDITED */, 0, 0);
	return NULL;
}

static void *ts_nop(void *unused)
{
	return NULL;
}

static int ts_child(const char *path, char *line, int len)
{
	pthread_t th, t;
	int e, k, made = 0;

	if (syscall(SYS_membarrier, 16 /* REGISTER_PRIVATE_EXPEDITED */, 0, 0))
		return -errno;
	e = kv_one(path, "tstart 20", line, len);
	if (e)
		return e;
	if (pthread_create(&th, NULL, ts_ipis, NULL))
		e = -EAGAIN;
	for (k = 0; !e && k < 12; k++) {
		if (pthread_create(&t, NULL, ts_nop, NULL))
			e = -EAGAIN;
		else if (!pthread_join(t, NULL))
			made++;
	}
	ts_stop = 1;
	if (e != -EAGAIN || made)
		pthread_join(th, NULL);
	k = kv_one(path, "tstart 0", line, len);
	if (!e && !k && made < 12)
		e = -EAGAIN;
	return e ? e : k;
}

static int kv_tests(void)
{
	static const char *const cmd[7] = { "lap", "tag", "kproc", "irqoff", "ipi", "tstart", "hostbuf" };
	const char *dir = "/cohost-kv-proc";
	char *res = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	char path[64];
	int i, mounted = 0, bad = 0, ran = 0;

	if (res == MAP_FAILED)
		return 1;
	snprintf(path, sizeof(path), "/proc/cohost-kvm-test");
	if (access("/proc/self", F_OK)) {
		mkdir(dir, 0755);
		if (mount("proc", dir, "proc", 0, NULL) == 0)
			mounted = 1;
		snprintf(path, sizeof(path), "%s/cohost-kvm-test", dir);
	}
	printf("cohost-hello: kvm:");
	for (i = 0; i < 7; i++) {
		char *line = res + i * 768;
		int st, e;
		pid_t p;

		if (i >= 3 && i <= 5 && sysconf(_SC_NPROCESSORS_ONLN) < 2) {
			printf(" %s: one CPU, skipped;", cmd[i]);
			continue;
		}
		fflush(stdout);
		memset(line, 0, 768);
		p = fork();
		if (p == 0) {
			alarm(60);
			e = i == 3 ? ks_child(path, line + 4, 764) :
			    i == 5 ? ts_child(path, line + 4, 764) :
				     kv_one(path, cmd[i], line + 4, 764);
			memcpy(line, &e, sizeof(e));
			_exit(0);
		}
		st = p > 0 ? child_status(p) : -1;
		memcpy(&e, line, sizeof(e));
		if (!WIFEXITED(st) || WEXITSTATUS(st)) {
			printf(" %s: child %#x (WRONG);", cmd[i], st);
			bad = 1;
		} else if (e == -ENOENT || e == -ENXIO) {
			printf(" %s: %s, skipped;", cmd[i], e == -ENOENT ? "no /proc/cohost-kvm-test" :
			       "not co-hosted");
		} else {
			ran++;
			if (e)
				bad = 1;
			printf(" %s%s%s;", line + 4, e ? " " : "",
			       e == -ESTALE ? "(WRONG)" : e ? strerror(-e) : "");
		}
	}
	printf(" %d run (%s)\n", ran, bad ? "WRONG" : "ok");
	fflush(stdout);
	if (mounted)
		umount(dir);
	rmdir(dir);
	munmap(res, 8192);
	return bad;
}

/*
 * 0052: one host fd table for the kernel process and every borrower, and
 * SIGIO to the kernel process, driven through /proc/cohost-fd-test
 * (kernel/cohost_test.c, there with cohost_test or cohost_fd_test=1).
 * This process's borrower opens a file and a pipe with an IRQ on it; a
 * kworker in the kernel process must find both under the same numbers,
 * see itself as the SIGIO owner, get the IRQ when it writes the pipe, and
 * close the file for both. In a child of its own. Not co-hosted (or no
 * such file): skipped.
 */
static int fd_tests(void)
{
	const char *dir = "/cohost-fd-proc";
	char *res = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	char path[64];
	int mounted = 0, bad = 0, st, e;
	pid_t p;

	if (res == MAP_FAILED)
		return 1;
	snprintf(path, sizeof(path), "/proc/cohost-fd-test");
	if (access("/proc/self", F_OK)) {
		mkdir(dir, 0755);
		if (mount("proc", dir, "proc", 0, NULL) == 0)
			mounted = 1;
		snprintf(path, sizeof(path), "%s/cohost-fd-test", dir);
	}
	fflush(stdout);
	p = fork();
	if (p == 0) {
		alarm(60);
		e = kv_one(path, "fd", res + 4, 1020);
		memcpy(res, &e, sizeof(e));
		_exit(0);
	}
	st = p > 0 ? child_status(p) : -1;
	memcpy(&e, res, sizeof(e));
	if (!WIFEXITED(st) || WEXITSTATUS(st)) {
		printf("cohost-hello: C3.fd: child %#x (WRONG)\n", st);
		bad = 1;
	} else if (e == -ENOENT || e == -ENXIO) {
		printf("cohost-hello: C3.fd: %s, skipped (ok)\n", e == -ENOENT ? "no /proc/cohost-fd-test" :
		       "not co-hosted");
	} else {
		bad = e != 0;
		printf("cohost-hello: %s", res[4] ? res + 4 : "C3.fd: no result");
		if (e && !strstr(res + 4, "(WRONG)"))
			printf(" %s (WRONG)", strerror(-e));	/* the test could not run */
		printf("\n");
	}
	fflush(stdout);
	if (mounted)
		umount(dir);
	rmdir(dir);
	munmap(res, 4096);
	return bad;
}

/*
 * 0055: device interrupts while a co-hosted task spins on CPU 0 in guest
 * code. SIGIO reaches only the kernel process's CPU 0 thread; while a
 * borrower holds CPU 0 that thread is parked, and the interrupt waited
 * until CPU 0 came back to it -- which the spinner never gives up on its
 * own, since the reader the interrupt would wake is not runnable to take
 * it. 0055 forwards the signal to CPU 0's holder by an IPI.
 *
 * Both this process and a spinner child are pinned to CPU 0. This one
 * reads the first disk (ubda) with O_DIRECT: single 4 KiB reads, then a
 * sequential 1 MiB "dd", each without and with the spinner. Co-hosted
 * with the forward on, it must take IPIs (/proc/cohost "sigio ...
 * forwarded"), the forwarded interrupts must have waited less than about
 * a tick on average, and the spinner must not slow the dd by more than
 * half (run alone: "irq"; in the full suite other tests' tasks can share
 * CPU 0). No single read may take a second, in either mode. With "echo" it also writes
 * "cohost-echo-mark <n>" lines to the console and waits for the host side
 * (qemu-test.sh CONSOLE_ECHO=1) to type "cohost-echo-back <n>" back:
 * each must come back in under a second while the spinner runs. Classic
 * (not listed in /proc/cohost): the same numbers, for comparison.
 */
#ifndef O_DIRECT
#define O_DIRECT	0200000		/* arm64 */
#endif
#define IRQ_TEST_DEV	"/cohost-irq-ubda"

struct irqt {
	volatile int stop, spinning;
	volatile unsigned long loops;
};

/* "sigio lent L forwarded F max_us M total_us T off O max_us X forward D" */
static int sio_stat(long v[7])
{
	const char *dir = "/cohost-irq-proc";
	char path[64], line[200];
	int mounted = 0, found = 0;
	FILE *f;

	f = fopen("/proc/cohost", "r");
	if (!f) {
		mkdir(dir, 0755);
		if (mount("proc", dir, "proc", 0, NULL) == 0)
			mounted = 1;
		snprintf(path, sizeof(path), "%s/cohost", dir);
		f = fopen(path, "r");
	}
	while (f && fgets(line, sizeof(line), f)) {
		int pid;

		if (sscanf(line, "sigio lent %ld forwarded %ld max_us %ld total_us %ld off %ld "
			   "max_us %ld forward %ld", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5],
			   &v[6]) == 7)
			found |= 1;
		if (sscanf(line, "task %d ", &pid) == 1 && pid == getpid())
			found |= 2;
	}
	if (f)
		fclose(f);
	if (mounted)
		umount(dir);
	rmdir(dir);
	return found;
}

static long irq_us(const struct timespec *a, const struct timespec *b)
{
	return (b->tv_sec - a->tv_sec) * 1000000L + (b->tv_nsec - a->tv_nsec) / 1000;
}

static void pin_cpu0(void)
{
	unsigned long mask = 1;

	syscall(__NR_sched_setaffinity, 0, sizeof(mask), &mask);
}

/* the spinner: no syscalls until told to stop (or 5 minutes went by) */
static void irq_spin(struct irqt *c)
{
	unsigned long f, c0, t;

	asm volatile("mrs %0, cntfrq_el0" : "=r" (f));
	asm volatile("isb; mrs %0, cntvct_el0" : "=r" (c0));
	c->spinning = 1;
	while (!c->stop) {
		asm volatile("isb; mrs %0, cntvct_el0" : "=r" (t));
		if (t - c0 > f * 300)
			break;
		c->loops++;
	}
	_exit(0);
}

/* n single 4 KiB reads spread over the disk: max and mean latency (us) */
static int irq_reads(int fd, char *buf, long size, int n, long *max, long *mean)
{
	struct timespec a, b;
	long total = 0, d;
	int k;

	*max = 0;
	for (k = 0; k < n; k++) {
		off_t off = ((size / 4096) * k / n) * 4096;

		clock_gettime(CLOCK_MONOTONIC, &a);
		if (pread(fd, buf, 4096, off) != 4096)
			return -1;
		clock_gettime(CLOCK_MONOTONIC, &b);
		d = irq_us(&a, &b);
		total += d;
		if (d > *max)
			*max = d;
	}
	*mean = total / n;
	return 0;
}

/* "dd bs=1M count=mib" from offset 0: elapsed us */
static long irq_dd(int fd, char *buf, int mib)
{
	struct timespec a, b;
	int k;

	clock_gettime(CLOCK_MONOTONIC, &a);
	for (k = 0; k < mib; k++)
		if (pread(fd, buf, 1 << 20, (off_t) k << 20) != 1 << 20)
			return -1;
	clock_gettime(CLOCK_MONOTONIC, &b);
	return irq_us(&a, &b);
}

/* marks out on the console, echoes back from the host: the slowest (us) */
static long irq_echo(int n, int *got)
{
	char line[128];
	long worst = 0;
	int k;

	*got = 0;
	for (k = 1; k <= n; k++) {
		struct timespec a, b;
		struct pollfd p = { .fd = 0, .events = POLLIN };
		int m = -1;

		clock_gettime(CLOCK_MONOTONIC, &a);
		printf("cohost-echo-mark %d\n", k);
		fflush(stdout);
		for (;;) {
			ssize_t r;

			if (poll(&p, 1, 5000) <= 0)
				break;
			r = read(0, line, sizeof(line) - 1);
			if (r <= 0)
				break;
			line[r] = 0;
			if (sscanf(line, "cohost-echo-back %d", &m) == 1 && m == k)
				break;
		}
		clock_gettime(CLOCK_MONOTONIC, &b);
		if (m != k)
			return -1;
		(*got)++;
		if (irq_us(&a, &b) > worst)
			worst = irq_us(&a, &b);
	}
	return worst;
}

static int irq_tests(int echo, int mib, int alone)
{
	struct irqt *c = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	char *buf = mmap(NULL, 1 << 20, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	long v0[7] = { 0 }, v1[7] = { 0 }, size, m0, a0, m1, a1, dd0, dd1, ew = 0, lent, avg = 0;
	int fd, st, found, cohosted, ok = 1, got = 0;
	pid_t sp;

	if (c == MAP_FAILED || buf == MAP_FAILED)
		return 1;
	unlink(IRQ_TEST_DEV);
	if (mknod(IRQ_TEST_DEV, S_IFBLK | 0600, makedev(98, 0)) ||
	    (fd = open(IRQ_TEST_DEV, O_RDONLY | O_DIRECT)) < 0) {
		printf("cohost-hello: irq: no ubda (%s), skipped (ok)\n", strerror(errno));
		unlink(IRQ_TEST_DEV);
		fflush(stdout);
		return 0;
	}
	unlink(IRQ_TEST_DEV);
	size = lseek(fd, 0, SEEK_END);
	if (size > (long) mib << 20 && mib > 0)
		size = (long) mib << 20;
	mib = size >> 20;
	pin_cpu0();
	/* alone on CPU 0 */
	if (irq_reads(fd, buf, size, 40, &m0, &a0) || (dd0 = irq_dd(fd, buf, mib)) < 0) {
		printf("cohost-hello: irq: reading ubda: %s (WRONG)\n", strerror(errno));
		close(fd);
		return 1;
	}
	/* with the spinner */
	fflush(stdout);
	sp = fork();
	if (sp == 0) {
		pin_cpu0();
		irq_spin(c);
	}
	while (sp > 0 && !c->spinning)
		sched_yield();
	found = sio_stat(v0);
	if (irq_reads(fd, buf, size, 40, &m1, &a1) || (dd1 = irq_dd(fd, buf, mib)) < 0) {
		ok = 0;
		m1 = a1 = dd1 = -1;
	}
	if (echo && ok && (ew = irq_echo(5, &got)) < 0)
		ok = 0;
	found &= sio_stat(v1);
	c->stop = 1;
	st = sp > 0 ? child_status(sp) : -1;
	close(fd);
	cohosted = (found & 3) == 3;
	lent = v1[0] - v0[0];
	if (lent > 0)
		avg = (v1[3] - v0[3]) / lent;
	if (!WIFEXITED(st) || WEXITSTATUS(st) || !c->loops)
		ok = 0;
	/* no read waits a second, in either mode */
	if (m1 > 1000000)
		ok = 0;
	if (cohosted) {
		/* the forward (on unless cohost_irq_forward=0) took them to the spinner */
		if (!v1[6] || v1[1] == v0[1] || avg > 8000)
			ok = 0;
		/* run alone: in the full suite other tests' tasks share CPU 0 */
		if (alone && dd1 > dd0 * 3 / 2)
			ok = 0;
	}
	if (echo && got != 5)
		ok = 0;
	if (echo && ew > 1000000)
		ok = 0;
	printf("cohost-hello: irq: %s, ubda %ld MiB; alone: 4k read max %ld us mean %ld us, dd %d MiB %ld ms; "
	       "spinner on cpu 0 (%lu loops): 4k read max %ld us mean %ld us, dd %ld ms (x%ld.%02ld)",
	       cohosted ? "co-hosted" : "classic", size >> 20, m0, a0, mib, dd0 / 1000,
	       c->loops, m1, a1, dd1 / 1000, dd0 > 0 ? dd1 / dd0 : 0,
	       dd0 > 0 ? (dd1 * 100 / dd0) % 100 : 0);
	if (echo)
		printf("; echo %d of 5, slowest %ld ms", got, ew / 1000);
	if (found & 1)
		printf("; sigio lent +%ld forwarded +%ld wait mean %ld us (max %ld us all boot), forward %ld",
		       lent, v1[1] - v0[1], avg, v1[2], v1[6]);
	printf(" (%s)\n", ok ? "ok" : "WRONG");
	fflush(stdout);
	munmap(c, 4096);
	munmap(buf, 1 << 20);
	return !ok;
}

/*
 * 0058: clone flags. In co-hosted mode a child that shares the mm without
 * being a thread is made a fork (cohost_clone_flags(), kernel/cohost.c),
 * inside clone and clone3 since 0058: the syscall-entry stop and seccomp
 * see the flags the guest passed. Each in a child of its own:
 *  - seccomp: a traced child with a filter that returns SECCOMP_RET_TRACE
 *    for clone calls vfork(); its tracer must see CLONE_VM|CLONE_VFORK at
 *    the syscall-entry stop and at the seccomp stop, and the vfork child
 *    exits 5 (the parent waited for it).
 *  - clone3: CLONE_VM|CLONE_VFORK with no stack returns a pid (ENOSYS
 *    before 0058); the child exits 7 at once.
 *  - spawn: bionic's posix_spawn (libc/bionic/spawn.cpp: vfork, exec,
 *    _exit(127) when the exec fails; posix_spawn itself returns 0) of a
 *    path that does not exist: status 127, and the child saw ENOENT.
 * The same in classic mode, where vfork is real.
 */
#define CL_VM_VFORK	(CLONE_VM | CLONE_VFORK)

struct cl_args {		/* struct clone_args up to tls: CLONE_ARGS_SIZE_VER0 */
	unsigned long long flags, pidfd, child_tid, parent_tid, exit_signal;
	unsigned long long stack, stack_size, tls;
};

static int cl_seccomp(unsigned long *entry, unsigned long *sc)
{
	struct user_regs_struct r;
	int st, seen = 0;
	pid_t c;

	fflush(stdout);
	c = fork();
	if (c == 0) {
		struct sock_filter f[] = {
			BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
			BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 1),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
		};
		struct sock_fprog prog = { sizeof(f) / sizeof(f[0]), f };
		pid_t v;

		alarm(60);
		if (ptrace(PTRACE_TRACEME, 0, NULL, NULL))
			_exit(2);
		raise(SIGSTOP);
		if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) ||
		    syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog))
			_exit(3);
		v = vfork();
		if (v == 0)
			_exit(5);
		if (v < 0)
			_exit(4);
		st = child_status(v);
		_exit(WIFEXITED(st) && WEXITSTATUS(st) == 5 ? 0 : 1);
	}
	if (c < 0 || waitpid(c, &st, 0) != c || !WIFSTOPPED(st))
		return -1;
	ptrace(PTRACE_SETOPTIONS, c, NULL,
	       (void *) (PTRACE_O_TRACESECCOMP | PTRACE_O_TRACESYSGOOD | PTRACE_O_EXITKILL));
	ptrace(PTRACE_SYSCALL, c, NULL, NULL);
	while (waitpid(c, &st, 0) == c && WIFSTOPPED(st)) {
		int sig = WSTOPSIG(st), ev = st >> 16;

		if (sig == (SIGTRAP | 0x80) || (sig == SIGTRAP && ev == PTRACE_EVENT_SECCOMP)) {
			if (!get_regs(c, &r) && r.regs[8] == __NR_clone) {
				if (ev == PTRACE_EVENT_SECCOMP)
					*sc = r.regs[0];
				else if (!seen++)
					*entry = r.regs[0];	/* the entry stop, not the exit */
			}
			sig = 0;
		}
		ptrace(PTRACE_SYSCALL, c, NULL, (void *) (long) sig);
	}
	return st;
}

static long cl_clone3_exit7(void)
{
	struct cl_args a = { .flags = CL_VM_VFORK, .exit_signal = SIGCHLD };
	register long x0 asm("x0") = (long) &a;
	register long x1 asm("x1") = sizeof(a);
	register long x8 asm("x8") = 435;		/* clone3 */

	/* the child, on the parent's stack if the VM is shared: exit_group(7) at once */
	asm volatile("svc #0\n\tcbnz x0, 1f\n\tmov x0, #7\n\tmov x8, #94\n\tsvc #0\n1:"
		     : "+r" (x0) : "r" (x1), "r" (x8) : "memory", "cc");
	return x0;
}

static int clone_tests(void)
{
	unsigned long entry = 0, sc = 0;
	int st1, st2 = -1, st3 = -1, ok1, ok2, ok3;
	long p3;
	pid_t v;

	st1 = cl_seccomp(&entry, &sc);
	ok1 = WIFEXITED(st1) && !WEXITSTATUS(st1) && (entry & CL_VM_VFORK) == CL_VM_VFORK &&
	      (sc & CL_VM_VFORK) == CL_VM_VFORK;
	fflush(stdout);
	p3 = cl_clone3_exit7();
	if (p3 > 0)
		st2 = child_status(p3);
	ok2 = p3 > 0 && WIFEXITED(st2) && WEXITSTATUS(st2) == 7;
	v = vfork();
	if (v == 0) {
		char *argv[] = { "/cohost-no-such-program", NULL };

		execve(argv[0], argv, __environ);
		_exit(errno == ENOENT ? 127 : 126);
	}
	if (v > 0)
		st3 = child_status(v);
	ok3 = v > 0 && WIFEXITED(st3) && WEXITSTATUS(st3) == 127;
	printf("cohost-hello: clone: vfork under ptrace and seccomp: flags %#lx at the entry stop, "
	       "%#lx at the seccomp stop, child %#x (%s); clone3 CLONE_VM|CLONE_VFORK: %ld, "
	       "status %#x (%s); bionic posix_spawn of a missing path: status %#x (%s) (%s)\n",
	       entry, sc, st1, ok1 ? "ok" : "WRONG", p3, st2, ok2 ? "ok" : "WRONG", st3,
	       ok3 ? "ok" : "WRONG", ok1 && ok2 && ok3 ? "ok" : "WRONG");
	fflush(stdout);
	return !(ok1 && ok2 && ok3);
}

/*
 * 0059: many co-hosted tasks at once, with memory fragmented. Every
 * co-hosted process holds a 16 KiB kernel stack and a 64 KiB entry stack
 * in the kernel, every thread a 64 KiB entry stack and its host TLS: runs
 * of pages the kernel may not find once free memory is in single pages.
 * It must then say EAGAIN to the fork or the pthread_create -- not kill
 * the child after its parent has the pid, not ENOMEM, no task "lost".
 *
 * Fragmenting: a tmpfs file of <MiB> (unreclaimable without swap, and
 * never mapped, so the host sees none of it), then a hole punched in every
 * other page: half of it is free again, one page at a time. /proc/buddyinfo
 * says what is left in runs of 16 pages and more. Then <procs> processes
 * of <threads> threads each, all alive at once and asleep in the kernel
 * (on their entry stacks), where /proc/cohost says what they hold.
 * After they are gone: nothing lost, every failure an EAGAIN and counted
 * by the kernel as a failed allocation ("stacks ... fails"), the deepest
 * use of an entry stack under 48 KiB of its 60, no stack run over.
 *
 * Alone, as vm.cohost_selftest=/cohost-hello,mass[,MiB[,procs[,threads]]]
 * with mem=1024M: it is not part of the full run.
 * cohost_fail_stack=N makes every Nth allocation fail whatever is free.
 */
#include <linux/futex.h>
#include <linux/falloc.h>

struct ms {
	int go;				/* a futex: 0 until all may go */
	int ready, started;		/* processes done creating, threads running */
	int thr_ok, thr_eagain, thr_other, thr_errno, join_bad;
};

struct ms_stat {
	long live_b, live_t, held, lost;
	long allocs, retries, fails, freed, hwm, room, overflows;
	long live, live_deepest, live_over;	/* the entry stacks in use */
	int found;			/* 1: counters, 2: the stacks line, 4: this task is listed */
};

static void ms_stat(struct ms_stat *v)
{
	const char *dir = "/cohost-ms-proc";
	char path[64], line[200];
	int mounted = 0;
	FILE *f;

	memset(v, 0, sizeof(*v));
	f = fopen("/proc/cohost", "r");
	if (!f) {
		mkdir(dir, 0755);
		if (mount("proc", dir, "proc", 0, NULL) == 0)
			mounted = 1;
		snprintf(path, sizeof(path), "%s/cohost", dir);
		f = fopen(path, "r");
	}
	while (f && fgets(line, sizeof(line), f)) {
		long a, b;
		int pid;

		if (sscanf(line, "borrowers live %ld total %ld", &a, &b) == 2)
			v->live_b = a, v->found |= 1;
		if (sscanf(line, "threads live %ld total %ld", &a, &b) == 2)
			v->live_t = a;
		sscanf(line, "held_bytes %ld", &v->held);
		sscanf(line, "lost %ld early", &v->lost);
		if (sscanf(line, "stacks allocs %ld retries %ld fails %ld entry_freed %ld "
			   "entry_hwm %ld of %ld overflows %ld", &v->allocs, &v->retries,
			   &v->fails, &v->freed, &v->hwm, &v->room, &v->overflows) == 7)
			v->found |= 2;
		sscanf(line, "entry_live %ld deepest %ld pid %*d overflows %ld", &v->live,
		       &v->live_deepest, &v->live_over);
		if (sscanf(line, "task %d ", &pid) == 1 && pid == getpid())
			v->found |= 4;
	}
	if (f)
		fclose(f);
	if (mounted)
		umount(dir);
	rmdir(dir);
}

/* free memory in runs of 16 pages and more, in MiB; *all: all of it */
static long ms_buddy(long *all)
{
	char line[400], *q;
	long big = 0, sum = 0;
	FILE *f = fopen("/proc/buddyinfo", "r");
	int mounted = 0;

	if (!f) {
		mkdir("/cohost-ms-proc", 0755);
		if (mount("proc", "/cohost-ms-proc", "proc", 0, NULL) == 0)
			mounted = 1;
		f = fopen("/cohost-ms-proc/buddyinfo", "r");
	}
	while (f && fgets(line, sizeof(line), f)) {
		int order = 0;

		q = strstr(line, "zone");
		if (!q)
			continue;
		q += 4;
		while (*q == ' ')
			q++;
		while (*q && *q != ' ')
			q++;			/* the zone's name */
		for (;; order++) {
			char *e;
			long n = strtol(q, &e, 10);

			if (e == q)
				break;
			q = e;
			sum += n << order;
			if (order >= 4)
				big += n << order;
		}
	}
	if (f)
		fclose(f);
	if (mounted)
		umount("/cohost-ms-proc");
	rmdir("/cohost-ms-proc");
	*all = sum >> 8;
	return big >> 8;
}

static void *ms_thread(void *arg)
{
	struct ms *m = arg;

	__atomic_add_fetch(&m->started, 1, __ATOMIC_ACQ_REL);
	while (!__atomic_load_n(&m->go, __ATOMIC_ACQUIRE))
		syscall(SYS_futex, &m->go, FUTEX_WAIT, 0, NULL, NULL, 0);
	return NULL;
}

static void ms_child(struct ms *m, int nthr)
{
	pthread_t *t = calloc(nthr, sizeof(*t));
	char *made = calloc(nthr, 1);
	pthread_attr_t attr;
	int k, bad = 0;

	alarm(1800);
	pthread_attr_init(&attr);
	pthread_attr_setstacksize(&attr, 256 << 10);
	for (k = 0; t && made && k < nthr; k++) {
		int err = pthread_create(&t[k], &attr, ms_thread, m);

		if (!err) {
			made[k] = 1;
			__atomic_add_fetch(&m->thr_ok, 1, __ATOMIC_ACQ_REL);
		} else if (err == EAGAIN) {
			__atomic_add_fetch(&m->thr_eagain, 1, __ATOMIC_ACQ_REL);
		} else {
			__atomic_add_fetch(&m->thr_other, 1, __ATOMIC_ACQ_REL);
			__atomic_store_n(&m->thr_errno, err, __ATOMIC_RELEASE);
		}
	}
	__atomic_add_fetch(&m->ready, 1, __ATOMIC_ACQ_REL);
	while (!__atomic_load_n(&m->go, __ATOMIC_ACQUIRE))
		syscall(SYS_futex, &m->go, FUTEX_WAIT, 0, NULL, NULL, 0);
	for (k = 0; t && made && k < nthr; k++)
		if (made[k] && pthread_join(t[k], NULL))
			bad = 1;
	if (bad)
		__atomic_add_fetch(&m->join_bad, 1, __ATOMIC_ACQ_REL);
	_exit(bad || !t || !made ? 3 : 0);
}

static int mass_tests(int mib, int nproc, int nthr)
{
	struct ms *m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	const char *dir = "/cohost-ms-tmp";
	struct ms_stat v0, v1, v2;
	long big0, big1, big2, all0, all1, all2, i, pages, t0, punched = 0, wrote = 0;
	int fd = -1, k, forks = 0, fork_eagain = 0, fork_other = 0, fork_errno = 0;
	int st_bad = 0, eagain, ok, cohosted, waited;
	char opt[32], path[64], *buf;
	pid_t *pid;

	if (m == MAP_FAILED || nproc < 1 || nthr < 0)
		return 1;
	pid = calloc(nproc, sizeof(*pid));
	buf = malloc(1 << 20);
	if (!pid || !buf)
		return 1;
	memset(buf, 0x6d, 1 << 20);
	ms_stat(&v0);
	big0 = ms_buddy(&all0);

	/* 1. fragment */
	t0 = now_us();
	pages = (long) mib << 8;
	mkdir(dir, 0700);
	snprintf(opt, sizeof(opt), "size=%dm", mib + 16);
	snprintf(path, sizeof(path), "%s/fill", dir);
	if (mib > 0 && mount("tmpfs", dir, "tmpfs", 0, opt) == 0)
		fd = open(path, O_CREAT | O_RDWR | O_TRUNC, 0600);
	for (i = 0; fd >= 0 && i < mib; i++) {
		if (write(fd, buf, 1 << 20) != 1 << 20)
			break;
		wrote++;
	}
	for (i = 0; fd >= 0 && i < wrote << 8; i += 2)
		if (!syscall(SYS_fallocate, fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE,
			     i << 12, 4096L))
			punched++;
	big1 = ms_buddy(&all1);
	printf("cohost-hello: mass: %ld of %d MiB in tmpfs, %ld of %ld pages punched out in %ld ms; "
	       "free in runs of 16 pages and more: %ld of %ld MiB before, %ld of %ld MiB now\n",
	       wrote, mib, punched, pages, (now_us() - t0) / 1000, big0, all0, big1, all1);
	fflush(stdout);

	/* 2. the processes and their threads, all at once */
	t0 = now_us();
	for (k = 0; k < nproc; k++) {
		pid[k] = fork();
		if (pid[k] == 0)
			ms_child(m, nthr);
		if (pid[k] > 0) {
			forks++;
		} else if (errno == EAGAIN) {
			fork_eagain++;
		} else {
			fork_other++;
			fork_errno = errno;
		}
	}
	/* every child done creating, every thread it made running (and asleep soon) */
	for (waited = 0; waited < 18000; waited++) {
		if (__atomic_load_n(&m->ready, __ATOMIC_ACQUIRE) == forks &&
		    __atomic_load_n(&m->started, __ATOMIC_ACQUIRE) ==
		    __atomic_load_n(&m->thr_ok, __ATOMIC_ACQUIRE))
			break;
		/* a child that died (lost, killed) never gets ready: do not wait for it */
		for (k = 0; k < nproc; k++) {
			int st;

			if (pid[k] > 0 && waitpid(pid[k], &st, WNOHANG) == pid[k]) {
				pid[k] = -1;
				forks--;
				st_bad++;
				printf("cohost-hello: mass: child %d ended early, status %#x\n", k, st);
			}
		}
		ms_sleep(100);
	}
	ms_sleep(200);
	ms_stat(&v1);
	big2 = ms_buddy(&all2);
	printf("cohost-hello: mass: %d of %d processes (fork: %d EAGAIN, %d other, errno %d), "
	       "%d of %d threads running (pthread_create: %d EAGAIN, %d other, error %d) after %ld ms; "
	       "the kernel holds %ld bytes more for %ld more processes and %ld more threads, "
	       "%ld entry stacks in use, the deepest at %ld bytes; "
	       "free in runs of 16 pages and more: %ld of %ld MiB\n",
	       forks, nproc, fork_eagain, fork_other, fork_errno,
	       m->started, nproc * nthr, m->thr_eagain, m->thr_other, m->thr_errno,
	       (now_us() - t0) / 1000, v1.held - v0.held, v1.live_b - v0.live_b,
	       v1.live_t - v0.live_t, v1.live, v1.live_deepest, big2, all2);
	fflush(stdout);

	/* 3. let them go; then what the kernel made of their stacks */
	__atomic_store_n(&m->go, 1, __ATOMIC_RELEASE);
	syscall(SYS_futex, &m->go, FUTEX_WAKE, 0x7fffffff, NULL, NULL, 0);
	for (k = 0; k < nproc; k++) {
		int st;

		if (pid[k] <= 0)
			continue;
		st = child_status(pid[k]);
		if (!WIFEXITED(st) || WEXITSTATUS(st)) {
			st_bad++;
			printf("cohost-hello: mass: child %d: status %#x\n", k, st);
		}
	}
	/* the stacks are freed (and measured) by a worker after each task is */
	for (waited = 0; waited < 600; waited++) {
		ms_stat(&v2);
		if (v2.live_b <= v0.live_b && v2.live_t <= v0.live_t)
			break;
		ms_sleep(100);
	}
	if (fd >= 0)
		close(fd);
	unlink(path);
	umount(dir);
	rmdir(dir);

	cohosted = v0.found & 4;
	eagain = fork_eagain + m->thr_eagain;
	ok = !st_bad && !fork_other && !m->thr_other && !m->join_bad && forks > 0 &&
	     m->started == m->thr_ok && (m->thr_ok > 0 || !nthr) &&
	     forks + fork_eagain == nproc && m->thr_ok + m->thr_eagain == forks * nthr;
	if (cohosted)
		ok = ok && (v2.found & 2) && v2.lost == v0.lost && !v2.overflows && !v1.live_over &&
		     v1.live >= forks + m->thr_ok && v1.live_deepest < (48 << 10) &&
		     v2.fails - v0.fails == eagain && v2.freed > v0.freed &&
		     v2.hwm > 0 && v2.hwm < (48 << 10) &&
		     v2.live_b <= v0.live_b && v2.live_t <= v0.live_t;
	printf("cohost-hello: mass: %d processes x %d threads %s: %d clones said EAGAIN, the kernel "
	       "counts %ld failed stack allocations (%ld retried, %ld made); lost +%ld; "
	       "entry stacks: %ld freed, deepest %ld of %ld bytes, %ld run over; "
	       "held now %ld bytes (%ld before), %d bad exits (%s)\n",
	       nproc, nthr, cohosted ? "co-hosted" : "classic", eagain,
	       v2.fails - v0.fails, v2.retries - v0.retries, v2.allocs - v0.allocs,
	       v2.lost - v0.lost, v2.freed - v0.freed, v2.hwm, v2.room, v2.overflows,
	       v2.held, v0.held, st_bad,
	       !ok ? "WRONG" : cohosted ? "ok" : "ok, nothing to count");
	fflush(stdout);
	munmap(m, 4096);
	free(pid);
	free(buf);
	return !ok;
}

/*
 * 0053: leave co-hosted processes behind and exit -- one asleep, one asleep
 * in two threads. For vinit (vm.cohost_selftest=/cohost-hello,linger with
 * vm.cohost_selftest_poweroff): the power-off that follows must take their
 * borrowers down with the kernel, so that the host has nothing left that
 * maps UML's memory (qemu-test.sh's leftovers line: 0). The kernel used to
 * leave every such borrower running, for good.
 */
static void *linger_thread(void *p)
{
	sleep(1000);
	return NULL;
}

static int linger_tests(void)
{
	pid_t p[2];
	int fd[2], k, n = 0;
	char c;

	if (pipe(fd))
		return 1;
	for (k = 0; k < 2; k++) {
		fflush(stdout);
		p[k] = fork();
		if (p[k] == 0) {
			pthread_t t;

			close(fd[0]);
			if (k == 1 && pthread_create(&t, NULL, linger_thread, NULL))
				_exit(1);
			if (write(fd[1], "x", 1) != 1)
				_exit(1);
			sleep(1000);
			_exit(0);
		}
	}
	close(fd[1]);
	while (n < 2 && read(fd[0], &c, 1) == 1)
		n++;
	printf("cohost-hello: linger: pids %d and %d (two threads) left asleep, %d of 2 started (%s)\n",
	       p[0], p[1], n, n == 2 ? "ok" : "WRONG");
	fflush(stdout);
	return n != 2;
}

/*
 * 0054: reboot(2) from a co-hosted process, "reboot restart|poweroff|halt"
 * (vm.cohost_selftest=/cohost-hello,reboot,restart with cohost=/cohost-hello).
 * The linger children first, so that the reboot also has their borrowers
 * to take down; then the call, which does not return. The host must see
 * UML exit 99 (restart: qemu-test.sh passes reboot_exit) or 0, the next
 * boot with BOOTS=2, and nothing left mapping UML's memory (the leftovers
 * line). Before 0054 the borrower ran the kernel's exit path itself, and
 * the kernel booted on.
 */
static int reboot_test(const char *how)
{
	int cmd = !strcmp(how, "restart") ? RB_AUTOBOOT :
		  !strcmp(how, "poweroff") ? RB_POWER_OFF :
		  !strcmp(how, "halt") ? RB_HALT_SYSTEM : 0;

	if (!cmd) {
		printf("cohost-hello: reboot: restart, poweroff or halt, not %s (WRONG)\n", how);
		return 1;
	}
	if (linger_tests())
		return 1;
	printf("cohost-hello: reboot: %s from pid %d\n", how, getpid());
	fflush(stdout);
	sync();
	reboot(cmd);
	printf("cohost-hello: reboot: %s returned: %s (WRONG)\n", how, strerror(errno));
	return 1;
}

/*
 * C1.9: busybox sh, co-hosted, runs the test suite (cohost-sh.sh): pipes,
 * subshells, jobs, signals, files, exec -- every command a co-hosted
 * process of its own. Its output goes to the same stdout.
 */
/*
 * T3: /cohost-android (the Android primitives, static then dynamic) as one
 * more item, so the R1-gate rotation runs it under cohost_test and R1 (a)
 * too. Its own lines say what failed; a missing binary is a skip.
 */
static int android_tests(void)
{
	pid_t pid;
	int st;

	if (access("/cohost-android", X_OK)) {
		printf("cohost-hello: T3: no /cohost-android, skipped (ok)\n");
		fflush(stdout);
		return 0;
	}
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		execl("/cohost-android", "/cohost-android", (char *) NULL);
		_exit(127);
	}
	st = child_status(pid);
	printf("cohost-hello: T3: cohost-android %s %d (%s)\n",
	       WIFEXITED(st) ? "exit" : "signal", WIFEXITED(st) ? WEXITSTATUS(st) : WTERMSIG(st),
	       WIFEXITED(st) && WEXITSTATUS(st) == 42 ? "ok" : "WRONG");
	fflush(stdout);
	return !(WIFEXITED(st) && WEXITSTATUS(st) == 42);
}

static int busybox_tests(void)
{
	struct timespec t0, t1;
	pid_t pid[8];
	int st, i, n = 1, bad = 0, made_null = 0;
	char codes[64] = "", t[32];
	FILE *f;

	if (access("/cohost/busybox", X_OK) || access("/cohost/cohost-sh.sh", R_OK)) {
		printf("cohost-hello: busybox sh: no /cohost/busybox or /cohost/cohost-sh.sh, skipped\n");
		fflush(stdout);
		return 0;
	}
	/* stress runs (tools/qemu-test.sh STRESS=<n>): n suites at once, each in a directory of its own */
	f = fopen("/cohost/stress", "r");
	if (f) {
		if (fscanf(f, "%d", &n) != 1 || n < 1 || n > 8)
			n = 1;
		fclose(f);
	}
	/* the suites would race to make and remove /dev/null: make it once here */
	if (n > 1 && access("/dev/null", F_OK)) {
		mkdir("/dev", 0755);
		made_null = !mknod("/dev/null", S_IFCHR | 0666, makedev(1, 3));
	}
	fflush(stdout);
	clock_gettime(CLOCK_MONOTONIC, &t0);
	for (i = 0; i < n; i++) {
		pid[i] = fork();
		if (pid[i] == 0) {
			if (n > 1) {
				snprintf(t, sizeof(t), "/cohost-t%d", i);
				setenv("COHOST_T", t, 1);
			}
			execl("/cohost/busybox", "sh", "/cohost/cohost-sh.sh", (char *) NULL);
			_exit(127);
		}
	}
	for (i = 0; i < n; i++) {
		st = pid[i] > 0 ? child_status(pid[i]) : -1;
		bad += !WIFEXITED(st) || WEXITSTATUS(st);
		snprintf(codes + strlen(codes), sizeof(codes) - strlen(codes), "%s%d", i ? "," : "",
			 WIFEXITED(st) ? WEXITSTATUS(st) : -1);
	}
	clock_gettime(CLOCK_MONOTONIC, &t1);
	if (made_null)
		unlink("/dev/null");
	if (n > 1)
		snprintf(t, sizeof(t), "%d test suites at once", n);
	printf("cohost-hello: busybox sh: %s exited %s after %ld ms (%s)\n",
	       n > 1 ? t : "test suite", codes, (long) ((t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_nsec - t0.tv_nsec) / 1000000),
	       bad ? "WRONG" : "ok");
	fflush(stdout);
	return bad;
}

/*
 * C3 (0044): this task's syscalls so far, from its line in /proc/cohost
 * (proc mounted at the given place: nothing mounts /proc this early);
 * -1 if it is not listed.
 */
static long cohost_syscalls(const char *path)
{
	char line[256];
	long n = -1, v;
	int pid;
	FILE *f = fopen(path, "r");

	if (!f)
		return -1;
	while (n < 0 && fgets(line, sizeof(line), f))
		if (sscanf(line, "task %d %*d %*d %*d %*d %ld", &pid, &v) == 2 && pid == getpid())
			n = v;
	fclose(f);
	return n;
}

/*
 * C3 (0044), run by cohost-sh.sh: clock_gettime() comes from the vDSO and
 * does not enter the kernel, co-hosted as in classic -- 10,000 calls are
 * fewer than 100 syscalls (reading the file is a few).
 */
static int vdso_test(const char *path)
{
	struct timespec ts;
	long n0 = cohost_syscalls(path), n1;
	int i;

	for (i = 0; i < 10000; i++)
		clock_gettime(CLOCK_MONOTONIC, &ts);
	n1 = cohost_syscalls(path);
	if (n0 < 0 || n1 < 0) {
		printf("not listed in %s\n", path);
		return 1;
	}
	if (n1 - n0 >= 100) {
		printf("%ld syscalls for 10000 clock_gettime\n", n1 - n0);
		return 1;
	}
	printf("ok\n");
	return 0;
}

/*
 * R5 (0066): the host renderer sends a reply to a guest read in one message of
 * up to 1 MiB (a screen readback). The guest driver must take it whatever the
 * guest's free memory looks like. "gfpipe" needs a renderer (qemu-test.sh GFX=1
 * and vmgfx's test service "pipe:gfpipe-test", which answers a 4-byte count N
 * with N bytes, byte i being (i * 7 + 3) & 255) and is not part of the
 * cohost_test run. With gfpipe_rx_limit=65536 on the kernel command line a
 * driver that asks for the whole message at once loses every pipe here.
 */
static int gfpipe_tests(void)
{
	static const unsigned int sizes[] = { 100, 70000, 1 << 20, (3 << 20) + 5 };
	static const char *const dev[] = { "/dev/goldfish_pipe_dprctd", "/dev/goldfish_pipe", "/dev/qemu_pipe" };
	static const char name[] = "pipe:gfpipe-test";
	unsigned int k, i;
	int fd = -1, bad = 0;
	unsigned char *buf = malloc(sizes[3]);

	for (k = 0; k < 3 && fd < 0; k++)
		fd = open(dev[k], O_RDWR);
	if (fd < 0 || !buf || write(fd, name, sizeof(name)) != (ssize_t) sizeof(name)) {
		printf("cohost-hello: gfpipe: cannot open the test pipe (%s)\n", strerror(errno));
		return 1;
	}
	for (k = 0; k < sizeof(sizes) / sizeof(sizes[0]); k++) {
		unsigned int n = sizes[k], got = 0, wrong = 0;
		ssize_t r = 0;

		if (write(fd, &n, 4) != 4) {
			printf("cohost-hello: gfpipe: write of the request %u failed (%s)\n", n, strerror(errno));
			bad++;
			break;
		}
		while (got < n && (r = read(fd, buf + got, n - got)) > 0)
			got += r;
		for (i = 0; i < got; i++)
			wrong += buf[i] != ((i * 7 + 3) & 0xff);
		printf("cohost-hello: gfpipe: %u bytes: got %u, %u wrong%s%s\n", n, got, wrong,
		       got < n ? ", read failed: " : "", got < n ? strerror(errno) : "");
		if (got != n || wrong) {
			bad++;
			break;
		}
	}
	printf("cohost-hello: gfpipe %s\n", bad ? "WRONG" : "ok");
	fflush(stdout);
	return bad;
}

/*
 * 0079: cache maintenance on a page the host has not mapped yet. DC CVAU and
 * IC IVAU report WnR = 1 when they fault, but they are not writes; taking them
 * for writes gives SIGSEGV on a read-only or executable mapping. That is what
 * a JIT does all the time: write through one mapping of a memfd, then
 * __clear_cache() the executable one, which nothing has touched before.
 * The instructions are spelled out: __clear_cache() skips them on a CPU whose
 * CTR_EL0 has IDC and DIC, and would test nothing there.
 */
static sigjmp_buf ic_jmp;
static volatile int ic_code;

static void ic_segv(int sig, siginfo_t *si, void *uc)
{
	ic_code = si->si_code;
	siglongjmp(ic_jmp, 1);
}

enum { IC_CVAU, IC_IVAU, IC_CLEAR, IC_STORE };

/* 0: went through; else the SIGSEGV's si_code */
static int ic_try(int op, char *p)
{
	ic_code = 0;
	if (sigsetjmp(ic_jmp, 1))
		return ic_code ? ic_code : -1;
	switch (op) {
	case IC_CVAU:
		asm volatile("dc cvau, %0; dsb ish" : : "r" (p) : "memory");
		break;
	case IC_IVAU:
		asm volatile("ic ivau, %0; dsb ish; isb" : : "r" (p) : "memory");
		break;
	case IC_CLEAR:
		__builtin___clear_cache(p, p + 8);
		break;
	case IC_STORE:
		*(volatile int *) p = 0;
		break;
	}
	return 0;
}

static int icache_tests(void)
{
	static const unsigned int code[2] = { 0x528000e0, 0xd65f03c0 };	/* mov w0, #7; ret */
	static const char *const op[] = { "dc cvau", "ic ivau", "clear_cache", "store" };
	struct sigaction sa, old;
	unsigned long ctr;
	int bad = 0, fd, k, r, v;
	char *rw, *rx[3] = { NULL, NULL, NULL };

	asm volatile("mrs %0, ctr_el0" : "=r" (ctr));
	printf("cohost-hello: icache: CTR_EL0 %#lx, IDC %lu, DIC %lu (0 = the CPU needs that maintenance)\n",
	       ctr, (ctr >> 28) & 1, (ctr >> 29) & 1);

	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = ic_segv;
	sa.sa_flags = SA_SIGINFO;
	sigaction(SIGSEGV, &sa, &old);

	/*
	 * A memfd per item: with one for all, the fault-around of the first
	 * item's fault would map the others' pages too.
	 */
	for (k = IC_CVAU; k <= IC_CLEAR; k++) {
		fd = syscall(__NR_memfd_create, "icache", 0);
		if (fd < 0 || ftruncate(fd, 4096)) {
			printf("cohost-hello: icache: memfd: %s\n", strerror(errno));
			bad = 1;
			goto out;
		}
		rw = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
		rx[k] = mmap(NULL, 4096, PROT_READ | PROT_EXEC, MAP_SHARED, fd, 0);
		close(fd);
		if (rw == MAP_FAILED || rx[k] == MAP_FAILED) {
			printf("cohost-hello: icache: mmap: %s\n", strerror(errno));
			bad = 1;
			goto out;
		}
		memcpy(rw, code, sizeof(code));
		r = ic_try(k, rx[k]);
		v = 0;
		if (!r) {
			/* whichever item this is, make the code visible before running it */
			__builtin___clear_cache(rx[k], rx[k] + 8);
			v = ((int (*)(void)) rx[k])();
		}
		printf("cohost-hello: icache: %s on an untouched r-x page: %s (si_code %d), code returns %d: %s\n",
		       op[k], r ? "SIGSEGV" : "ok", r, v, !r && v == 7 ? "ok" : "WRONG");
		bad |= r || v != 7;
		munmap(rw, 4096);
	}
	/* a page that was mapped and then aged: the host has it execute-only */
	madvise(rx[0], 4096, 20 /* MADV_COLD */);
	r = ic_try(IC_CVAU, rx[0]);
	printf("cohost-hello: icache: dc cvau on an aged r-x page: %s (si_code %d)\n",
	       r ? "SIGSEGV, WRONG" : "ok", r);
	bad |= !!r;
	/* and what must still fault: a real store, and no access at all */
	r = ic_try(IC_STORE, rx[0]);
	printf("cohost-hello: icache: store to an r-x page: si_code %d: %s\n", r,
	       r == SEGV_ACCERR ? "ok" : "WRONG");
	bad |= r != SEGV_ACCERR;
	mprotect(rx[1], 4096, PROT_NONE);
	r = ic_try(IC_CVAU, rx[1]);
	printf("cohost-hello: icache: dc cvau on a PROT_NONE page: si_code %d: %s\n", r,
	       r == SEGV_ACCERR ? "ok" : "WRONG");
	bad |= r != SEGV_ACCERR;
out:
	for (k = IC_CVAU; k <= IC_CLEAR; k++)
		if (rx[k] && rx[k] != MAP_FAILED)
			munmap(rx[k], 4096);
	sigaction(SIGSEGV, &old, NULL);
	printf("cohost-hello: icache: %s\n", bad ? "FAILED" : "all ok");
	fflush(stdout);
	return bad;
}

/*
 * 0130: um_soft_ipi=2 asks the host at every turn whether the kernel's note "the
 * IPI is let in" is true, and counts the times it was not. After all the tests
 * above, on whatever ways in and out they took, that must be none.
 */
static int soft_ipi_test(void)
{
	const char *dir = "/cohost-ipi-proc";
	char path[64], line[200];
	int mounted = 0, mode = -1, bad = 0;
	unsigned long wrong = 0, noted = 0;
	FILE *f;

	f = fopen("/proc/cohost", "r");
	if (!f) {
		mkdir(dir, 0755);
		if (mount("proc", dir, "proc", 0, NULL) == 0)
			mounted = 1;
		snprintf(path, sizeof(path), "%s/cohost", dir);
		f = fopen(path, "r");
	}
	while (f && fgets(line, sizeof(line), f)) {
		if (strncmp(line, "soft_ipi ", 9))
			continue;
		line[strcspn(line, "\n")] = 0;
		if (sscanf(line, "soft_ipi mode %d noted %lu bad %lu", &mode, &noted, &wrong) == 3)
			bad = wrong != 0;
		if (mode > 0)
			printf("SPEED-STAT %s\n", line);	/* the App reads these */
	}
	if (f)
		fclose(f);
	if (mounted)
		umount(dir);
	rmdir(dir);
	if (mode > 1)
		printf("cohost-hello: soft_ipi: %lu IPIs waited for interrupts, the note was wrong %lu times (%s)\n",
		       noted, wrong, bad ? "WRONG" : "ok");
	fflush(stdout);
	return bad;
}

int main(int argc, char **argv)
{
	struct utsname u;
	size_t n = 1 << 20, i;
	unsigned long sum = 0;
	char *heap, *m;

	if (argc > 1 && !strcmp(argv[1], "exec-child")) {
		/* C1.8b: exec'd by a forked child; a new program, a new mm */
		heap = malloc(256 << 10);
		memset(heap, 1, 256 << 10);
		printf("cohost-hello: exec'd child pid %d, parent %d, heap %s\n", getpid(),
		       getppid(), heap[(256 << 10) - 1] == 1 ? "ok" : "WRONG");
		fflush(stdout);
		return 7;
	}
	if (argc > 1 && !strcmp(argv[1], "fp"))
		return fp_tests() ? 43 : 42;	/* 0048's items alone */
	if (argc > 1 && !strcmp(argv[1], "hyg"))
		return hyg_tests() ? 43 : 42;	/* 0049's items alone */
	if (argc > 1 && !strcmp(argv[1], "pageout"))
		return po_tests() ? 43 : 42;	/* 0050's items alone */
	if (argc > 1 && !strcmp(argv[1], "kvm"))
		return kv_tests() ? 43 : 42;	/* 0051's items alone */
	if (argc > 1 && !strcmp(argv[1], "fd"))
		return fd_tests() ? 43 : 42;	/* 0052's item alone */
	if (argc > 1 && !strcmp(argv[1], "clone"))
		return clone_tests() ? 43 : 42;	/* 0058's item alone */
	if (argc > 1 && !strcmp(argv[1], "mass"))	/* 0059's; "mass [MiB [procs [threads]]]" */
		return mass_tests(argc > 2 ? atoi(argv[2]) : 600, argc > 3 ? atoi(argv[3]) : 50,
				  argc > 4 ? atoi(argv[4]) : 20) ? 43 : 42;
	if (argc > 1 && !strcmp(argv[1], "irq"))	/* 0055's item alone; "irq echo [MiB]" */
		return irq_tests(argc > 2 && !strcmp(argv[2], "echo"),
				 argc > 3 ? atoi(argv[3]) : 200, 1) ? 43 : 42;
	if (argc > 1 && !strcmp(argv[1], "icache"))
		return icache_tests() ? 43 : 42;	/* 0079's item alone */
	if (argc > 1 && !strcmp(argv[1], "gfpipe"))
		return gfpipe_tests() ? 43 : 42;	/* 0066's item alone, needs the renderer */
	if (argc > 1 && !strcmp(argv[1], "android"))
		return android_tests() ? 43 : 42;	/* T3's suite */
	if (argc > 1 && !strcmp(argv[1], "linger"))
		return linger_tests() ? 43 : 42;	/* 0053's, for a power-off */
	if (argc > 2 && !strcmp(argv[1], "reboot"))
		return reboot_test(argv[2]) ? 43 : 42;	/* 0054's; returns only if wrong */
	if (argc > 2 && !strcmp(argv[1], "vdso"))
		return vdso_test(argv[2]);
	if (argc > 1 && !strcmp(argv[1], "segv")) {
		/* C1.9: exec'd by busybox sh, which should see 128 + SIGSEGV */
		*(volatile int *) 0 = 1;
		return 1;
	}
	uname(&u);
	heap = malloc(n);		/* a few hundred page faults */
	memset(heap, 0x5a, n);
	for (i = 0; i < n; i += 4096)
		sum += heap[i];
	m = mmap(NULL, 1 << 16, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	m[100] = 7;
	munmap(m, 1 << 16);
	printf("cohost-hello: pid %d, %s %s, argv[1] %s, env COHOST=%s, heap %s, errno at %p\n",
	       getpid(), u.sysname, u.release, argc > 1 ? argv[1] : "-",
	       getenv("COHOST") ? getenv("COHOST") : "-",
	       sum == 0x5aUL * (n / 4096) ? "ok" : "WRONG", (void *) &errno);
	fflush(stdout);

	/* C1.10: block in the kernel; the CPU goes to the kernel process and back */
	{
		struct timespec t0, t1, d = { 0, 2000000 };
		int k;

		clock_gettime(CLOCK_MONOTONIC, &t0);
		for (k = 0; k < 5; k++)
			nanosleep(&d, NULL);
		clock_gettime(CLOCK_MONOTONIC, &t1);
		printf("cohost-hello: slept 5 x 2 ms in %ld us\n",
		       (long) ((t1.tv_sec - t0.tv_sec) * 1000000 + (t1.tv_nsec - t0.tv_nsec) / 1000));
		/* short sleeps: what each costs beyond 50 us is two cross-process
		 * switches (away and back) plus the timer's own slack */
		d.tv_nsec = 50000;
		clock_gettime(CLOCK_MONOTONIC, &t0);
		for (k = 0; k < 200; k++)
			nanosleep(&d, NULL);
		clock_gettime(CLOCK_MONOTONIC, &t1);
		printf("cohost-hello: slept 200 x 50 us, %ld us each\n",
		       (long) (((t1.tv_sec - t0.tv_sec) * 1000000000L + (t1.tv_nsec - t0.tv_nsec)) / 200000));
		fflush(stdout);
	}

	/* C1.10b: 30 ms on the CPU without a syscall -- only the timer can
	 * take it away. The two getppid() calls mark the stretch for the
	 * kernel side, which counts what else ran on this CPU meanwhile. */
	{
		unsigned long f, c0, c, loops = 0;

		asm volatile("mrs %0, cntfrq_el0" : "=r" (f));
		getppid();
		asm volatile("isb; mrs %0, cntvct_el0" : "=r" (c0));
		do {
			asm volatile("isb; mrs %0, cntvct_el0" : "=r" (c));
			loops++;
		} while (c - c0 < f * 3 / 100);
		getppid();
		printf("cohost-hello: spun 30 ms without a syscall (%lu loops)\n", loops);
		fflush(stdout);
	}
	{
		int f = fork_tests(), t = thread_tests(), sd = shootdown_tests(), p = ptrace_tests(),
		    fp = fp_tests(), hy = hyg_tests(), po = po_tests(), kv = kv_tests(),
		    fd = fd_tests(), iq = irq_tests(0, 32, 0), cl = clone_tests(),
		    an = android_tests(), ic = icache_tests(), b = busybox_tests(),
		    si = soft_ipi_test();

		return f || t || sd || p || fp || hy || po || kv || fd || iq || cl || an || ic || b || si ? 43 : 42;
	}
}
