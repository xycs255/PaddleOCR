/* Test program for the co-hosted run (cohost_test, steps C1.9a, C1.10, C1.8b, C2, C1.9). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/mman.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <signal.h>
#include <time.h>
#include <pthread.h>
#include <spawn.h>
#include <sys/syscall.h>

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
	return bad;
}

/*
 * C1.9: busybox sh, co-hosted, runs the test suite (cohost-sh.sh): pipes,
 * subshells, jobs, signals, files, exec -- every command a co-hosted
 * process of its own. Its output goes to the same stdout.
 */
static int busybox_tests(void)
{
	struct timespec t0, t1;
	pid_t pid;
	int st;

	if (access("/cohost/busybox", X_OK) || access("/cohost/cohost-sh.sh", R_OK)) {
		printf("cohost-hello: busybox sh: no /cohost/busybox or /cohost/cohost-sh.sh, skipped\n");
		fflush(stdout);
		return 0;
	}
	fflush(stdout);
	clock_gettime(CLOCK_MONOTONIC, &t0);
	pid = fork();
	if (pid == 0) {
		execl("/cohost/busybox", "sh", "/cohost/cohost-sh.sh", (char *) NULL);
		_exit(127);
	}
	st = pid > 0 ? child_status(pid) : -1;
	clock_gettime(CLOCK_MONOTONIC, &t1);
	printf("cohost-hello: busybox sh: test suite exited %d after %ld ms (%s)\n",
	       WIFEXITED(st) ? WEXITSTATUS(st) : -1,
	       (long) ((t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_nsec - t0.tv_nsec) / 1000000),
	       WIFEXITED(st) && !WEXITSTATUS(st) ? "ok" : "WRONG");
	fflush(stdout);
	return !WIFEXITED(st) || WEXITSTATUS(st);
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
		int f = fork_tests(), t = thread_tests(), b = busybox_tests();

		return f || t || b ? 43 : 42;
	}
}
