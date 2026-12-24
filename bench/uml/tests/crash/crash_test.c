// SPDX-License-Identifier: GPL-2.0
/*
 * check-crash.sh: os-Linux/crash.c reports real faults, in children of this
 * process, whose stderr is a file that is read afterwards. The kernel's part
 * (kernel/crash.c) is played here, and faults itself if told to.
 */
#include <fcntl.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <ucontext.h>
#include <unistd.h>
#include <crash.h>

#define CHECK(x) do { if (!(x)) { printf("FAIL line %d: %s\n--- log\n%s---\n", __LINE__, #x, text); exit(1); } } while (0)

static const char *path;
static char text[1 << 20];

/* ---- the kernel's part ---- */
static int peek = 1, fault_in_state, kind = OS_CRASH_LOST;
static unsigned long room = 1 << 20;
static char *hole;		/* a page nobody can touch */

int os_prof_can_peek(void) { return peek; }

static __thread sigjmp_buf back;
/* a call before and after: with a frame of its own */
static __attribute__((noinline)) void nothing(void) { __asm__ volatile(""); }
static __attribute__((noinline)) void culprit(char *p) { nothing(); *(volatile char *) p = 1; nothing(); __asm__ volatile(""); }
static __attribute__((noinline)) void caller(char *p) { culprit(p); __asm__ volatile(""); }
static void hit(char *p)
{
	if (!sigsetjmp(back, 1))
		caller(p);
}

int um_crash_is_text(unsigned long a)
{
	return a - (unsigned long) culprit < 256 || a - (unsigned long) caller < 256;
}
int um_crash_symbol(char *b, int len, unsigned long a)
{
	if (a - (unsigned long) caller < 40)
		return snprintf(b, len, "caller");
	if (a - (unsigned long) culprit < 40)
		return snprintf(b, len, "culprit");
	return snprintf(b, len, "%#lx", a);
}
int um_crash_addr(char *b, int len, unsigned long a) { return snprintf(b, len, "ADDR %#lx", a); }
int um_crash_task(char *b, int len) { return snprintf(b, len, "TASK"); }
int um_crash_state(char *b, int len)
{
	int n = snprintf(b, len, "half a line");

	if (fault_in_state)
		*(volatile char *) (hole + 5) = 1;
	return n;
}
const char *um_crash_stack(unsigned long sp, unsigned long *lo)
{
	*lo = sp - room;
	return "STACK";
}

/* ---- the kernel's handler ---- */
static volatile int number, handled;
static int hard;
static void handler(int sig, siginfo_t *si, void *p)
{
	ucontext_t *uc = p;

	if (hard)
		os_crash_hard(sig, si->si_code, &uc->uc_mcontext);
	number = os_crash_mc(kind, "lost", sig, si->si_code, -14, &uc->uc_mcontext);
	handled++;
	siglongjmp(back, 1);
}
static void handlers(void)
{
	static char alt[1 << 16];
	stack_t ss = { .ss_sp = alt, .ss_size = sizeof(alt) };
	struct sigaction sa = { .sa_sigaction = handler, .sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER };

	sigaltstack(&ss, NULL);
	sigaction(SIGSEGV, &sa, NULL);
}

/* run fn in a child with its stderr in the file; its wait status, and text[] */
static int run(void (*fn)(void))
{
	int status, fd, n;
	pid_t pid;

	fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
	fflush(stdout);
	pid = fork();
	if (!pid) {
		dup2(fd, 2);
		alarm(60);
		fn();
		_exit(0);
	}
	waitpid(pid, &status, 0);
	n = pread(fd, text, sizeof(text) - 1, 0);
	text[n > 0 ? n : 0] = 0;
	close(fd);
	return status;
}

static int count(const char *what)
{
	const char *p = text;
	int n = 0;

	while ((p = strstr(p, what))) {
		p += strlen(what);
		n++;
	}
	return n;
}

static void t_plain(void)
{
	handlers();
	hit(hole + 0x123);
	_exit(handled == 1 && number == 1 ? 0 : 1);
}
static void t_second(void)
{
	fault_in_state = 1;
	t_plain();
}
static void t_short(void)
{
	room = 4096;
	t_plain();
}
static void t_no_peek(void)
{
	peek = 0;
	t_plain();
}
static void t_many(void)
{
	int i, said = 0;

	handlers();
	for (i = 0; i < 40; i++) {
		hit(hole);
		said += !!number;
	}
	kind = OS_CRASH_JUMP;	/* counted for itself */
	hit(hole);
	said += 100 * !!number;
	kind = OS_CRASH_DEAD;	/* and these are never left out */
	for (i = 0; i < 20; i++) {
		hit(hole);
		said += 1000 * !!number;
	}
	_exit(said == 20116 ? 0 : 1);
}

/* a wild frame pointer, and a stack that has the caller on it */
static void t_scan(void)
{
	unsigned long stack[300], r[34] = { [29] = (unsigned long) hole, [30] = 1 };
	struct os_crash c = { .kind = OS_CRASH_LOST, .sig = 7, .what = "made up", .addr = 16, .r = r };

	memset(stack, 0, sizeof(stack));
	stack[17] = (unsigned long) caller + 1;
	r[31] = (unsigned long) stack;
	r[32] = (unsigned long) hole;
	_exit(os_crash_report(&c) == 1 ? 0 : 1);
}

static void *many_threads(void *x)
{
	unsigned long r[34] = { };
	struct os_crash c = { .kind = OS_CRASH_DEAD, .sig = 11, .what = "threads", .addr = 16, .r = r };
	int i;

	for (i = 0; i < 20; i++)
		os_crash_report(&c);
	return NULL;
}
static void t_threads(void)
{
	pthread_t t[8];
	int i;

	for (i = 0; i < 8; i++)
		pthread_create(&t[i], NULL, many_threads, NULL);
	for (i = 0; i < 8; i++)
		pthread_join(t[i], NULL);
}

/* threads that run with every signal blocked, as the watchdog, the reaper and the spawner do */
static int keep, told;
static void *masked(void *x)
{
	if (told)
		os_crash_thread("a host thread", keep);
	hit(hole);
	return NULL;
}
static void t_masked(void)
{
	sigset_t all;
	pthread_t t;

	hard = 1;
	handlers();
	sigfillset(&all);
	pthread_sigmask(SIG_SETMASK, &all, NULL);
	pthread_create(&t, NULL, masked, NULL);
	usleep(300000);
	_exit(42);		/* the process has lived on */
}

/* a child of such a thread is not the thread: its faults go their usual way */
static void *forks(void *x)
{
	int status;
	pid_t pid;

	os_crash_thread("a host thread", 0);
	pid = syscall(SYS_fork);
	if (!pid) {
		hit(hole);
		_exit(handled == 1 ? 9 : 1);
	}
	waitpid(pid, &status, 0);
	_exit(WIFEXITED(status) ? WEXITSTATUS(status) : 99);
}
static void t_child(void)
{
	pthread_t t;

	hard = 1;
	handlers();
	pthread_create(&t, NULL, forks, NULL);
	pause();
}

/* the handler finds itself below the CPU's signal stack */
static void t_overflow(void)
{
	hard = 1;
	handlers();
	/* this machine's handler runs on handlers()' stack; say the CPU's is right above that */
	{
		stack_t ss;

		sigaltstack(NULL, &ss);
		os_crash_sigstack((char *) ss.ss_sp + ss.ss_size, 1 << 17);
	}
	hit(hole);
}

/* each line: "cohost: fault #N: something" */
static void check_lines(void)
{
	char *p = text, *e;
	int no, n;

	for (; *p; p = e + 1) {
		e = strchr(p, '\n');
		CHECK(e);
		if (!strncmp(p, "cohost: fault: ", 15))
			continue;
		n = 0;
		CHECK(sscanf(p, "cohost: fault #%d: %n", &no, &n) == 1 && n && no > 0 && p + n < e);
		CHECK(e - p < 768);
	}
}

int main(int argc, char **argv)
{
	char want[128];
	int st;

	path = argv[1];
	hole = mmap(NULL, 3 * 4096, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	munmap(hole, 4096);
	munmap(hole + 8192, 4096);
	hole += 4096;

	CHECK(run(t_plain) == 0);
	check_lines();
	snprintf(want, sizeof(want), "cohost: fault #1: lost: signal 11 code 2 addr %#lx pc 0x", (long) hole + 0x123);
	CHECK(!strncmp(text, want, strlen(want)));
	CHECK(count(" err -14 host ") == 1);
	CHECK(count("TASK\n") == 1 && count("half a line\n") == 1 && count("ADDR") == 1);
	CHECK(count(": pc culprit lr ") == 1 && count("on STACK, 1048576 bytes left") == 1);
	CHECK(count("called from caller") == 1);
	snprintf(want, sizeof(want), "host map at the address: %lx-%lx ---p", (long) hole, (long) hole + 4096);
	CHECK(count(want) == 1);
	CHECK(count(" pstate 0x") == 1 && count("second fault") == 0);
	printf("one fault, all lines ok\n%s", getenv("SHOW") ? text : "");

	CHECK(run(t_second) == 0);
	check_lines();
	CHECK(count("a second fault, making line 5 of this: signal 11 addr 0x") == 1);
	CHECK(count("half a line") == 0 && count("called from caller") == 1 && count(" pstate 0x") == 1);
	CHECK(run(t_short) == 0);
	check_lines();
	CHECK(count("culprit") == 0 && count(": pc 0x") == 1 && count("called from 0x") == 1);
	CHECK(run(t_no_peek) == 0);
	CHECK(count("called from nobody known") + count("called from (perhaps") <= 1 && count(" pstate 0x") == 1);
	CHECK(run(t_scan) == 0);
	check_lines();
	CHECK(count("called from (perhaps, words on the stack) caller\n") == 1);
	CHECK(count("host map at the pc: ") == 1 && count("host map at the address: none, a hole from 0x0 to 0x") == 1);
	printf("a second fault, a short stack, no frames: ok\n");

	CHECK(run(t_many) == 0);
	check_lines();
	CHECK(count(": lost: signal 11") == 16 + 1 + 20);
	CHECK(run(t_threads) == 0);
	check_lines();
	CHECK(count("threads: signal 11") + count("no room for one more") == 160 && count("fault #160: ") >= !count("no room"));
	printf("many at a time, and too many: ok\n");

	/* the hole that was there: a masked fault ends the process, and not a word */
	st = run(t_masked);
	CHECK(WIFSIGNALED(st) && WTERMSIG(st) == SIGSEGV && !*text);
	told = 1;
	st = run(t_masked);
	CHECK(WIFSIGNALED(st) && WTERMSIG(st) == SIGSEGV);
	CHECK(count("fault #1: a host thread: signal 11") == 1 && count("called from caller") == 1);
	keep = 1;
	st = run(t_masked);
	CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 42);
	CHECK(count("fault #1: a host thread: signal 11") == 1 && count("that thread has stopped") == 1);
	keep = 0;
	st = run(t_child);
	CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 9);
	CHECK(count("a host thread") == 0 && count(": lost: signal 11") == 1);
	st = run(t_overflow);
	CHECK(WIFSIGNALED(st) && WTERMSIG(st) == SIGSEGV && count("its stack is full: signal 11") == 1);
	printf("threads with every signal blocked: silent death without, a report with os_crash_thread(): ok\n");
	return 0;
}
