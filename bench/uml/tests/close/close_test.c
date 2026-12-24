// SPDX-License-Identifier: GPL-2.0
/*
 * check-close.sh: the host processes of a co-hosted kernel, without a kernel. A static bionic
 * program that maps its own image MAP_SHARED over itself (kimage=shared), a "spawner" child that
 * shares the fd table (CLONE_FILES) and not the memory, "borrowers" cloned from there, and a
 * thread with every signal blocked (the watchdog). Each of them in turn closes a host fd, with
 * plain close(), fclose() and closedir(), of a number below or above fdsan's 128 inline entries.
 *
 * close_test <lowest fd>     exit status 0: everybody lived
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

extern char __ehdr_start[], _end[];
static int lowest;
static volatile int fire;

/* The kernel has libc's malloc() wrapped as well, and gives it memory every process has */
void *__wrap_malloc(size_t n);
void *__wrap_calloc(size_t n, size_t size);
void __wrap_free(void *p);
static char pool[1 << 20] __attribute__((aligned(16)));
static size_t used;

void *__wrap_malloc(size_t n)
{
	size_t at = __atomic_fetch_add(&used, (n + 15) & ~15UL, __ATOMIC_SEQ_CST);

	return at + n <= sizeof(pool) ? pool + at : NULL;
}

void *__wrap_calloc(size_t n, size_t size)
{
	return __wrap_malloc(n * size);		/* never given out twice, so zero */
}

void __wrap_free(void *p)
{
}

static void say(const char *who, const char *what, long v)
{
	char s[160];
	int n = snprintf(s, sizeof(s), "  %s: %s %ld\n", who, what, v);

	syscall(__NR_write, 1, s, n);
}

static int high(int fd)
{
	int n = fcntl(fd, F_DUPFD_CLOEXEC, lowest);

	syscall(__NR_close, fd);
	return n;
}

/* 0: closed, and really: the number is free again */
static int gone(int fd)
{
	return fcntl(fd, F_GETFD) < 0 && errno == EBADF ? 0 : 1;
}

/* closes three fds, each in another way */
static int closes(const char *who)
{
	int fd = high(open("/dev/null", O_RDONLY | O_CLOEXEC)), bad = 0;
	DIR *d;
	FILE *f;

	say(who, "close() of fd", fd);
	bad += close(fd) != 0 || gone(fd);
	bad += !(close(fd) < 0 && errno == EBADF);
	fd = high(open("/dev/null", O_RDONLY | O_CLOEXEC));
	f = fdopen(fd, "r");
	bad += !f || fclose(f) != 0 || gone(fd);
	fd = high(open("/", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
	d = fdopendir(fd);
	bad += !d || !readdir(d) || closedir(d) != 0 || gone(fd);
	say(who, "alive, wrong:", bad);
	return bad;
}

static void segv(int sig, siginfo_t *si, void *uc)
{
	say("SIGSEGV", "in host pid", syscall(__NR_getpid));
	syscall(__NR_exit_group, 11);
}

static void *watchdog(void *unused)
{
	while (!fire)
		usleep(1000);
	return (void *) (long) closes("kernel process, every signal blocked");
}

static int share_image(void)
{
	unsigned long s = (unsigned long) __ehdr_start & ~4095UL, o = 0;
	unsigned long len = ((unsigned long) _end - s + 4095) & ~4095UL;
	int fd = syscall(__NR_memfd_create, "image", 0);

	if (fd < 0 || ftruncate(fd, len))
		return -1;
	while (o < len) {
		ssize_t n = pwrite(fd, (void *) (s + o), len - o, o);

		if (n > 0)
			o += n;
		else if (errno == EFAULT)
			o = (o + 4096) & ~4095UL;	/* a hole between segments */
		else
			return -1;
	}
	return mmap((void *) s, len, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_SHARED | MAP_FIXED,
		    fd, 0) == MAP_FAILED ? -1 : 0;
}

int main(int argc, char **argv)
{
	struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO };
	int k, st, bad = 0;
	sigset_t all, old;
	pthread_t t;
	void *ret;

	lowest = argc > 1 ? atoi(argv[1]) : 200;
	setvbuf(stdout, NULL, _IONBF, 0);
	if (share_image()) {
		perror("share_image");
		return 2;
	}
	sigaction(SIGSEGV, &sa, NULL);
	sigfillset(&all);
	pthread_sigmask(SIG_SETMASK, &all, &old);
	if (pthread_create(&t, NULL, watchdog, NULL))
		return 2;
	pthread_sigmask(SIG_SETMASK, &old, NULL);
	for (k = 1; k <= 3; k++) {
		pid_t pid = syscall(__NR_clone, CLONE_FILES | SIGCHLD, 0, 0, 0, 0);

		if (!pid) {
			char who[24];

			snprintf(who, sizeof(who), "borrower %d", k);
			syscall(__NR_exit_group, closes(who));
		}
		if (pid < 0 || waitpid(pid, &st, 0) != pid)
			return 2;
		if (st)
			say("borrower", "lost, wait status", st);
		bad += !!st;
	}
	fire = 1;
	pthread_join(t, &ret);
	bad += ret != NULL;
	return bad ? 1 : 0;
}
