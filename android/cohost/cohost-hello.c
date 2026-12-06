/* Test program for the co-hosted run (cohost_test, steps C1.9a and C1.10). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/mman.h>
#include <sys/utsname.h>
#include <time.h>

int main(int argc, char **argv)
{
	struct utsname u;
	size_t n = 1 << 20, i;
	unsigned long sum = 0;
	char *heap, *m;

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
	return 42;
}
