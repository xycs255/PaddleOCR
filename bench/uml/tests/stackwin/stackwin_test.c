/* stackwin_test.c - arch/um/kernel/stackwin.c (cut.inc, without its #includes) over the real arch/um/os-Linux/stackwin.c: check-stackwin.sh */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

#define OK(c, ...) do { if (!(c)) { printf("FAIL: " __VA_ARGS__); printf(" (line %d)\n", __LINE__); fflush(stdout); _exit(1); } } while (0)

/* ---- the kernel around it ---- */
#define PAGE_SIZE 4096UL
#define SZ_1K 0x400
#define SZ_4K 0x1000
#define SZ_32K 0x8000
#define SZ_64K 0x10000
#define SZ_128K 0x20000
#define SZ_1M 0x100000
#define SZ_2M 0x200000
#define SZ_4M 0x400000
#define SZ_128M 0x08000000
#define SZ_1G 0x40000000
#define SZ_4G 0x100000000ULL
#define COHOST_ENTRY_ORDER 4
#define ALIGN_DOWN(x, a) ((x) & ~((unsigned long)(a) - 1))
#define __init
#define __initdata
#define __read_mostly
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), (v), __ATOMIC_RELAXED)
#define min(a, b) ((a) < (b) ? (a) : (b))
#define BUILD_BUG_ON(c) _Static_assert(!(c), #c)
#define __uml_setup(...) struct unused_
#define late_initcall(f) struct unused_
#define os_warn(...) OK(0, __VA_ARGS__)
static char said[512];
#define pr_info(...) snprintf(said, sizeof(said), __VA_ARGS__)
#define pr_warn pr_info
#define kstrtoint(s, b, p) (*(p) = atoi(s), 0)
static __thread int locked;
#define DEFINE_SPINLOCK(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
#define spin_lock(l) (pthread_mutex_lock(l), locked++)
#define spin_unlock(l) (locked--, pthread_mutex_unlock(l))
#define DEFINE_MUTEX(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
#define mutex_lock pthread_mutex_lock
#define mutex_unlock pthread_mutex_unlock
#define cond_resched() OK(!locked, "sleeps under a spinlock")
#define DECLARE_BITMAP(n, bits) unsigned char n[bits]		/* a byte each */
#define __set_bit(i, m) ((m)[i] = 1)
#define bitmap_clear(m, i, n) memset((m) + (i), 0, n)
static unsigned long next_is(unsigned char *m, unsigned long n, unsigned long i, int v) { while (i < n && m[i] != v) i++; return i; }
#define find_next_zero_bit(m, n, i) next_is(m, n, i, 0)
#define find_first_bit(m, n) next_is(m, n, 0, 1)
static char __binary_start[1] __attribute__((aligned(4096)));
static unsigned long um_vmalloc_end;
static unsigned long long physmem_size = 4608ULL << 20;
static int layout_on = 1, punch_err;
static long tls_need = 32 << 10;
static bool cohost_layout_is_on(void) { return layout_on; }
static int os_cohost_spawner_tid(void) { return 1; }
static unsigned long os_cohost_thread_tls_size(void) { return tls_need; }
#define CANARY 0x1234567890abcdefUL
static unsigned long *canary(void *e) { return (unsigned long *)((char *)e + 4096) - 1; }
static int os_cohost_entry_alive(void *e) { return !*canary(e) ? 0 : *canary(e) == CANARY ? 1 : -1; }
static unsigned long punches, punched;
static void nobody_s(unsigned long off, unsigned long len);
static int os_falloc_punch(int fd, unsigned long long off, int len)
{
	OK(!locked, "punches under a spinlock");
	nobody_s(off, len);
	if (punch_err)
		return punch_err;
	__atomic_add_fetch(&punches, 1, __ATOMIC_RELAXED);
	__atomic_add_fetch(&punched, len, __ATOMIC_RELAXED);
	return fallocate(fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, off, len) ? -errno : 0;
}
#include "um_stackwin.h"	/* arch/um/include/asm, without its #include */
#include "stackwin_host.h"
#include "cut.inc"

/* ---- */
static unsigned char owner[SW_SLOTS];

/* what is punched cannot be given to anybody meanwhile */
static void nobody_s(unsigned long off, unsigned long len)
{
	unsigned long i;

	for (i = off / SZ_128K; i < (off + len) / SZ_128K; i++)
		OK(READ_ONCE(sw_taken[i]) && !READ_ONCE(owner[i]), "slot %lu is punched, and free", i);
}

/* as a thread: gets a slot, finds it zero, writes to it where one does */
static int born(unsigned int *seed, bool thread)
{
	int slot = um_stackwin_get();
	unsigned char *t, *e, *p;

	OK(slot >= 0, "no slot");
	OK(!__atomic_exchange_n(&owner[slot], 1, __ATOMIC_SEQ_CST), "slot %d has an owner", slot);
	t = um_stackwin_tls(slot), e = um_stackwin_entry(slot);
	OK(!((unsigned long)e & 0xffff), "an entry stack at %p", e);
	for (p = e; p < e + 4096; p++)
		OK(!*p, "slot %d: the state is not zero", slot);
	if (rand_r(seed) % 4 == 0) {		/* not always: it makes pages */
		for (p = t; p < t + (32 << 10); p++)
			OK(!*p, "slot %d: the host TLS is not zero at %#lx", slot, (long)(p - t));
	}
	if (thread) {
		memset(t, 0xc3, 1024);
		if (rand_r(seed) % 8 == 0)
			memset(t + 4096 * (1 + rand_r(seed) % 7), 0xc3, 4096);
	}
	*canary(e) = CANARY;
	memset(e + (64 << 10) - 9000, 0x5a, 9000);
	return slot;
}
static void dies(int slot)
{
	__atomic_store_n(&owner[slot], 0, __ATOMIC_SEQ_CST);
	um_stackwin_put(slot);
}
static void *storm(void *arg)
{
	unsigned int seed = (long)arg + 5, i, k;
	int have[300];

	memset(have, -1, sizeof(have));
	for (i = 0; i < 6000; i++) {
		k = rand_r(&seed) % 300;
		if (have[k] >= 0)
			dies(have[k]), have[k] = -1;
		else
			have[k] = born(&seed, rand_r(&seed) % 8);
		if (i % 64 == 0)
			um_stackwin_flush();
	}
	for (k = 0; k < 300; k++)
		if (have[k] >= 0)
			dies(have[k]);
	return NULL;
}

int main(void)
{
	struct um_stackwin_stat st;
	unsigned int i, n;
	static int s[SW_SLOTS];
	unsigned long room, off;
	pthread_t th[4];
	pid_t kid[50];
	void *hole;
	int a, b, p[2];
	char c;

	setbuf(stdout, NULL);
	/* 1. not asked for; no room; then on, and 4 GB or more give 128 MB, less do not */
	hole = mmap(NULL, 80UL << 30, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	OK(hole != MAP_FAILED, "no address space");
	munmap(hole, 80UL << 30);
	um_vmalloc_end = (unsigned long)hole + (80UL << 30);
	room = um_vmalloc_end;
	um_stackwin_early();
	sw_init();
	OK(!sw_base && !um_stackwin_on() && um_stackwin_get() == -1 && !said[0] && um_vmalloc_end == room, "on without um_stackwin=1");
	OK(um_stackwin_find(0, &off) == -1 && um_stackwin_find(room - 1, &off) == -1, "finds a slot without a window");
	a = 0;
	sw_setup("1", &a);
	um_vmalloc_end = (unsigned long)__binary_start + physmem_size + (5UL << 30);
	um_stackwin_early();
	sw_init();
	OK(!sw_base && !um_stackwin_on() && strstr(said, "no room") && strstr(said, ", 0 MB less RAM") && physmem_size == 4608ULL << 20, "without room: %s", said);
	um_vmalloc_end = room;
	um_stackwin_early();
	OK(sw_base && um_vmalloc_end < sw_base && sw_base + SW_SIZE <= room && !(sw_base % SZ_2M), "window at %#lx, vmalloc to %#lx", sw_base, um_vmalloc_end);
	OK(physmem_size == 4480ULL << 20, "RAM %llu MB", physmem_size >> 20);
	OK(um_stackwin_get() == -1, "a slot before sw_init()");
	tls_need = 36 << 10;
	sw_init();
	OK(!um_stackwin_on() && strstr(said, "another size") && strstr(said, ", 128 MB less RAM"), "TLS of 36 kB: %s", said);
	tls_need = 32 << 10, sw_off = NULL;
	sw_init();
	OK(um_stackwin_on() && os_stackwin_held(sw_fd) == 0, "on: %s", said);
	OK(os_stackwin_map(sw_base, SW_SIZE) == -EEXIST, "maps over what is there");

	/* a report of a fault names the slot */
	OK(um_stackwin_find(sw_base - 1, &off) == -1 && um_stackwin_find(sw_base + SW_SIZE, &off) == -1, "finds a slot outside");
	OK(um_stackwin_find(sw_base, &off) == 0 && off == 0, "the first byte");
	OK(um_stackwin_find(sw_base + SW_SIZE - 1, &off) == SW_SLOTS - 1 && off == SZ_128K - 1, "the last byte");
	OK(um_stackwin_find((unsigned long)um_stackwin_entry(77) + 5, &off) == 77 && off == SZ_64K + 5, "slot 77");

	/* 2. what a slot costs, and how deep its stack was; looking costs nothing */
	a = um_stackwin_get();
	um_stackwin_stat(&st);
	OK(a == 0 && st.slots == 1 && st.held == 5 * 4096, "slot %d of %d has %lu bytes", a, st.slots, st.held);
	OK(um_stackwin_used(a) == 0, "a stack that was never set up: %ld", um_stackwin_used(a));
	*canary(um_stackwin_entry(a)) = CANARY;
	OK(um_stackwin_used(a) == 16 << 10, "the top of a stack: %ld", um_stackwin_used(a));
	((char *)um_stackwin_entry(a))[(64 << 10) - 24700] = 1;
	OK(um_stackwin_used(a) == 28 << 10, "24700 bytes deep: %ld", um_stackwin_used(a));
	OK(os_stackwin_held(sw_fd) == 6 * 4096, "looking made pages: %lu", os_stackwin_held(sw_fd));
	*canary(um_stackwin_entry(a)) = 1;
	OK(um_stackwin_used(a) == -1, "a dead canary: %ld", um_stackwin_used(a));
	um_stackwin_put(a);
	OK(os_stackwin_held(sw_fd) == 6 * 4096, "clearing the TLS made pages: %lu", os_stackwin_held(sw_fd));
	b = um_stackwin_get();
	OK(a == b, "the one that came back is not the next: %d", b);
	um_stackwin_put(b);

	/* 3. all of them, then none */
	for (i = 0; i < SW_SLOTS; i++)
		OK((s[i] = um_stackwin_get()) >= 0, "%u slots and no more", i);
	OK(um_stackwin_get() == -1, "one slot too many");
	for (i = 0; i < SW_SLOTS; i++)
		um_stackwin_put(s[i]);
	punches = 0;
	um_stackwin_flush();
	um_stackwin_stat(&st);
	OK(!st.slots && st.kept == 256 && st.held <= 256 * 6UL * 4096 && punches == 1, "after all: %d kept, %lu kB, %lu punches", st.kept, st.held >> 10, punches);
	printf("ok: a slot costs 20 kB and what is used, %lu of them, %d kept\n", (unsigned long)SW_SLOTS, st.kept);

	/* 4. other processes have the window; a child's stack is the parent's memory */
	OK(!pipe(p), "pipe");
	a = um_stackwin_get();
	for (i = 0; i < 50; i++)
		if (!(kid[i] = fork())) {
			close(p[1]);
			if (i == 7) {
				stack_t ss = { .ss_sp = (char *)um_stackwin_entry(a) + 4096, .ss_size = 60 << 10 };
				struct sigaction sa = { .sa_handler = SIG_IGN };

				sigaction(SIGPIPE, &sa, NULL);
				sigaltstack(&ss, NULL);
				*canary(um_stackwin_entry(a)) = CANARY;
			}
			_exit(read(p[0], &c, 1) < 0);
		}
	for (i = 0; i < 100000 && !*(volatile unsigned long *)canary(um_stackwin_entry(a)); i++)
		usleep(100);
	OK(um_stackwin_used(a) == 16 << 10, "a child's stack: %ld", um_stackwin_used(a));
	um_stackwin_put(a);

	/* 5. threads come and go, mapped by 50 processes; the host keeps no more than the free ones that are kept */
	for (n = 0; n < 2; n++) {
		punch_err = n ? -EOPNOTSUPP : 0;	/* a host that cannot: they are cleared by hand */
		for (i = 0; i < 4; i++)
			pthread_create(&th[i], NULL, storm, (void *)(long)(i + 10 * n));
		for (i = 0; i < 4; i++)
			pthread_join(th[i], NULL);
		um_stackwin_flush();
		um_stackwin_stat(&st);
		OK(!st.slots && st.kept == SW_KEEP && !sw_nfull, "after the storm: %d in use, %d kept, %d to punch", st.slots, st.kept, sw_nfull);
		OK(n || st.held <= SW_KEEP * 76UL << 10, "%lu kB are left", st.held >> 10);
		for (i = a = 0; i < SW_SLOTS; i++)
			a += sw_taken[i];
		OK(a == SW_KEEP, "%d slots are taken, %d kept", a, SW_KEEP);
		if (!n)
			printf("ok: 24000 comings and goings, %lu kB left, %lu slots punched with %lu calls\n", st.held >> 10, punched / SZ_128K, punches);
	}
	/* and the last word on zero: each of them, as the next thread finds it */
	for (i = 0; i < SW_SLOTS; i++) {
		char *t = um_stackwin_tls(s[i] = um_stackwin_get());

		if (i >= 2000)
			continue;
		for (n = 0; n < (32 << 10); n++)
			OK(!t[n], "slot %d is not zero at %#x in the end", s[i], n);
	}
	close(p[1]);
	for (i = 0; i < 50; i++)
		waitpid(kid[i], NULL, 0);
	printf("ok: a host that cannot punch\n");
	return 0;
}
