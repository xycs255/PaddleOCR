/* Test program for the co-hosted run (cohost_test, steps C1.9a, C1.10, C1.8b). */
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
	return fork_tests() ? 43 : 42;
}
