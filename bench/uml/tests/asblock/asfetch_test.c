// See check-asblock.sh. The real gfpiped, sender, worker and host I/O of the driver on a non-blocking socket; this side
// is the renderer. vmalloc memory is as in UML: pages of one memfd, mapped only when somebody touched them, so the
// host's read() and send() fail with EFAULT on the others. The memfd as a whole is the memory that is always mapped.
// Two threads play the SIGIO interrupts.
#define _GNU_SOURCE
#define UM_VMALLOC
static void *vmalloc_user(unsigned long n);
static void vfree(void *p);
#include "kern.h"
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <sys/epoll.h>
#include <sys/mman.h>
#include <sys/uio.h>
#include <time.h>

#define PG 4096ul
#define VPAGES 262144ul	/* 1 GiB of vmalloc space, never used twice */
#define PPAGES 32768ul	/* 128 MiB of memory */
static int memfd;
static char *vm, *lin;
static unsigned pte[VPAGES], asz[VPAGES], pfree[PPAGES], pn, vnext;
static unsigned long faults;
static int dropper;	// pages go away again, as after a replay of the unmap log
static pthread_mutex_t vm_lock = PTHREAD_MUTEX_INITIALIZER;
#ifdef __SANITIZE_THREAD__
__attribute__((no_sanitize("thread")))
#endif
static void segv(int s, siginfo_t *i, void *c)
{
	unsigned long a = (unsigned long)i->si_addr, v = (a - (unsigned long)vm) / PG;

	(void)s, (void)c;
	if (a < (unsigned long)vm || v >= VPAGES || !pte[v]) {
		static const char m[] = "FAIL: a bad kernel fault\n";
		if (write(2, m, sizeof(m) - 1)) _exit(9);
	}
	if (mmap(vm + v * PG, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, memfd, (off_t)(pte[v] - 1) * PG) == MAP_FAILED)
		_exit(8);
	if (__atomic_add_fetch(&faults, 1, __ATOMIC_RELAXED) % 97 == 0 && __atomic_load_n(&dropper, __ATOMIC_RELAXED) && v % 32)
		mmap(vm + (v & ~31ul) * PG, (v & 31) * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED | MAP_NORESERVE, -1, 0);
}
static void vm_init(void)
{
	struct sigaction sa = { .sa_sigaction = segv, .sa_flags = SA_SIGINFO | SA_NODEFER };

	memfd = memfd_create("phys", 0);
	if (ftruncate(memfd, PPAGES * PG)) abort();
	vm = mmap(NULL, VPAGES * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	lin = mmap(NULL, PPAGES * PG, PROT_READ, MAP_SHARED, memfd, 0);
	for (pn = 0; pn < PPAGES; pn++) pfree[pn] = pn;
	srand(1);
	for (unsigned i = PPAGES - 1; i; i--) {
		unsigned j = rand() % (i + 1), t = pfree[i];
		pfree[i] = pfree[j], pfree[j] = t;
	}
	sigaction(SIGSEGV, &sa, NULL), sigaction(SIGBUS, &sa, NULL);
}
static void *vmalloc_user(unsigned long n)
{
	unsigned c = PAGE_ALIGN(n) / PG, v;

	pthread_mutex_lock(&vm_lock);
	v = vnext, vnext += c + 1;
	if (vnext > VPAGES || c > pn) abort();
	for (unsigned i = 0; i < c; i++) {
		static const char zero[PG];
		pte[v + i] = pfree[--pn] + 1;
		if (pwrite(memfd, zero, PG, (off_t)(pte[v + i] - 1) * PG) != (ssize_t)PG) abort();
	}
	asz[v] = c;
	pthread_mutex_unlock(&vm_lock);
	return vm + v * PG;
}
static void vfree(void *p)
{
	unsigned v = ((char *)p - vm) / PG;

	pthread_mutex_lock(&vm_lock);
	for (unsigned i = 0; i < asz[v]; i++) pfree[pn++] = pte[v + i] - 1, pte[v + i] = 0;
	mmap(p, asz[v] * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED | MAP_NORESERVE, -1, 0);
	pthread_mutex_unlock(&vm_lock);
}
#define PAGE_SIZE PG
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define offset_in_page(p) ((unsigned long)(p) & (PG - 1))
#define is_vmalloc_addr(p) ((const char *)(p) >= vm && (const char *)(p) < vm + VPAGES * PG)
struct page { char c[PG]; };
static struct page *vmalloc_to_page(const void *p)
{
	unsigned n = pte[((const char *)p - vm) / PG];

	if (!n) fprintf(stderr, "FAIL: no such page\n"), _exit(6);
	return (struct page *)(void *)lin + n - 1;
}
#define page_address(p) ((p)->c)
static unsigned pages_free(void)
{
	pthread_mutex_lock(&vm_lock);
	unsigned n = pn;
	pthread_mutex_unlock(&vm_lock);
	return n;
}
// the guest process's own mapping of a block
static char *user_map(void *p, size_t n)
{
	unsigned v = ((char *)p - vm) / PG, c = PAGE_ALIGN(n) / PG;
	char *u = mmap(NULL, c * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);

	for (unsigned i = 0; i < c; i++)
		if (mmap(u + i * PG, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, memfd, (off_t)(pte[v + i] - 1) * PG) == MAP_FAILED) abort();
	return u;
}

typedef struct { int v; } atomic_t;
#define atomic_read(a) __atomic_load_n(&(a)->v, __ATOMIC_SEQ_CST)
#define atomic64_set(a, b) ((void)(a))
#define atomic64_xchg(a, b) ((void)(a), 0)
#define gf_hist_add(a, b, c) ((void)(b), (void)(c), (void)((a) == &gf_h_tx && __atomic_add_fetch(&tx_hist, 1, __ATOMIC_SEQ_CST)))
typedef struct { pthread_mutex_t m; pthread_cond_t c; } waitq;
#define WAITQ { PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER }
#define wait_event(q, cond) do { \
	pthread_mutex_lock(&(q).m); \
	while (!(cond)) pthread_cond_wait(&(q).c, &(q).m); \
	pthread_mutex_unlock(&(q).m); \
} while (0)
#define wait_event_interruptible wait_event
static void wake_up(waitq *q)
{
	pthread_mutex_lock(&q->m), pthread_cond_broadcast(&q->c), pthread_mutex_unlock(&q->m);
}
static int gf_irq_ns, gf_h_rx, gf_h_tx, gf_fine;
static atomic_t rx_gen, tx_gen;
static waitq rx_wq = WAITQ, tx_wq = WAITQ;
static struct mutex tx_lock = { PTHREAD_MUTEX_INITIALIZER }, conn_lock = { PTHREAD_MUTEX_INITIALIZER };
static _Atomic bool gf_dead;
static int gf_fd = -1, sv[2], tx_waits, tx_hist;
static const char *gf_addr = "x";
static void gf_mark_dead(void) { gf_dead = true; wake_up(&tx_wq); }

static void *irqs(void *unused)
{
	struct epoll_event e = { .events = EPOLLIN | EPOLLOUT | EPOLLET };
	int ep = epoll_create1(0);

	if (epoll_ctl(ep, EPOLL_CTL_ADD, gf_fd, &e)) abort();
	while (!gf_dead && epoll_wait(ep, &e, 1, 100) >= 0) {
		if (e.events & (EPOLLIN | EPOLLHUP)) __atomic_add_fetch(&rx_gen.v, 1, __ATOMIC_SEQ_CST), wake_up(&rx_wq);
		if (e.events & (EPOLLOUT | EPOLLHUP)) __atomic_add_fetch(&tx_gen.v, 1, __ATOMIC_SEQ_CST), wake_up(&tx_wq);
	}
	close(ep);
	return unused;
}
struct task_struct { pthread_t t; int (*fn)(void *); };
static struct task_struct gfpiped;
static void *task(void *x) { ((struct task_struct *)x)->fn(NULL); return NULL; }
static pthread_t irq_thread;
#define UM_IRQ_ALLOC 0
#define IRQ_READ 1
#define IRQ_WRITE 2
static int gf_rx_irq, gf_tx_irq, gf_rt = 1;
static int um_request_irq(int irq, int fd, int type, int fn, int flags, const char *name, void *dev)
{
	(void)irq, (void)fd, (void)fn, (void)flags, (void)name, (void)dev;
	return type == IRQ_WRITE ? pthread_create(&irq_thread, NULL, irqs, NULL) : 0;
}
static struct task_struct *kthread_run(int (*fn)(void *), void *arg, const char *name)
{
	(void)arg, (void)name;
	gfpiped.fn = fn;
	if (pthread_create(&gfpiped.t, NULL, task, &gfpiped)) abort();
	return &gfpiped;
}
#define IS_ERR(p) (!(p))
#define PTR_ERR(p) (-12)
#define sched_set_fifo(t) ((void)(t))
static int fake_connect(const char *a) { (void)a; return sv[0]; }
#define gfpipe_user_connect fake_connect

static ssize_t counted_send(int fd, const void *b, size_t n, int fl)
{
	ssize_t k = send(fd, b, n, fl);

	if (k < 0 && errno == EAGAIN) __atomic_add_fetch(&tx_waits, 1, __ATOMIC_SEQ_CST);
	return k;
}
static ssize_t counted_sendmsg(int fd, const struct msghdr *m, int fl)
{
	ssize_t k = sendmsg(fd, m, fl);

	if (k < 0 && errno == EAGAIN) __atomic_add_fetch(&tx_waits, 1, __ATOMIC_SEQ_CST);
	return k;
}
#define send counted_send
#define sendmsg counted_sendmsg
#include "user.inc"
#undef send
#undef sendmsg
#include "txdef.inc"
#include "cut.inc"

// ---- the renderer ----
static double now(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}
static void put(const void *p, size_t n)
{
	while (n) {
		ssize_t k = send(sv[1], p, n, MSG_NOSIGNAL);

		if (k <= 0) { fprintf(stderr, "FAIL: the guest does not read\n"); _exit(7); }
		p = (const char *)p + k, n -= k;
	}
}
static void ask(u32 id, u64 offset, u32 len)
{
	struct { struct gfpipe_hdr h; struct gfpipe_fetch f; } __attribute__((packed)) m = {
		{ .id = id, .type = GFPIPE_FETCH, .len = sizeof(struct gfpipe_fetch) }, { .offset = offset, .len = len } };

	put(&m, sizeof(m));
}
static bool get(void *p, size_t n)
{
	return !n || recv(sv[1], p, n, MSG_WAITALL) == (ssize_t)n;
}
enum { FRAME = 1920 * 1080 * 4 };
static char *in[9];	// what came for fetch 1..8
static size_t got[9];
static int refused[9], others, biggest;
// one message; false when the connection is gone
static bool one(void)
{
	struct gfpipe_hdr h;

	if (!get(&h, sizeof(h))) return false;
	if (h.type == GFPIPE_FETCH && h.id >= 1 && h.id <= 8) {
		CHECK(got[h.id] + h.len <= FRAME);
		if (!get(in[h.id] + got[h.id], h.len)) return false;
		got[h.id] += h.len, refused[h.id] += !h.len;
		if ((int)h.len > biggest) biggest = h.len;
	} else {	// a pipe: as many bytes as it says, all of them its number
		static unsigned char b[1 << 20];

		CHECK(h.type == GFPIPE_DATA && h.id >= 100 && h.id < 104 && h.len == (h.id - 99) * 1000);
		if (!get(b, h.len)) return false;
		for (u32 i = 0; i < h.len; i++) if (b[i] != h.id) { CHECK(!"a mixed up message"); break; }
		others++;
	}
	return true;
}
static void clear(void) { memset(got, 0, sizeof(got)), memset(refused, 0, sizeof(refused)); }
static void fill(char *p, size_t n, unsigned seed)
{
	for (size_t i = 0; i < n / 4; i++) ((unsigned *)(void *)p)[i] = (unsigned)i * 2654435761u + seed;
}

struct blk { u64 off; char *user; };
static struct gf_as_file *F;
static struct blk alloc(size_t n, unsigned seed)
{
	struct goldfish_address_space_allocate_block r = { .size = n };
	struct gf_as_block *b;
	struct blk x = { 0 };

	CHECK(gfas_allocate(F, &r) == 0);
	x.off = r.offset;
	list_for_each_entry(b, &F->blocks, link)
		if (b->offset == r.offset) x.user = user_map(b->vaddr, n);
	fill(x.user, n, seed);
	return x;
}
static void drop(struct blk *b, size_t n)
{
	CHECK(gfas_deallocate(F, &b->off) == 0);
	munmap(b->user, PAGE_ALIGN(n));
}
static void *pipe_thread(void *x)	// a guest program on its own pipe
{
	u32 id = 100 + (u32)(uintptr_t)x;
	char b[4000];

	memset(b, id, sizeof(b));
	for (int i = 0; i < 200; i++) CHECK(gf_tx(id, GFPIPE_DATA, b, (id - 99) * 1000) == 0);
	return NULL;
}
static void quiet(void) { while (__atomic_load_n(&works, __ATOMIC_SEQ_CST)) usleep(100); }

int main(void)
{
	struct gfpipe_hdr h;
	struct timeval tv = { getenv("ASFETCH_WAIT") ? atoi(getenv("ASFETCH_WAIT")) : 20, 0 };
	struct blk b[8], c;
	char *want = malloc(FRAME);
	unsigned free0;
	double t0;

	alarm(300);
	vm_init();
	F = calloc(1, sizeof(*F));
	pthread_mutex_init(&F->lock.m, NULL), F->blocks.next = F->blocks.prev = &F->blocks;
	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv)) return 1;
	fcntl(sv[0], F_SETFL, O_NONBLOCK);
	setsockopt(sv[1], SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)), setsockopt(sv[1], SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
	for (int i = 1; i <= 8; i++) in[i] = malloc(FRAME);
	free0 = pages_free();

	// said once, and before anything else
	CHECK(gf_connect() == 0 && gf_connect() == 0);
	CHECK(gf_tx(100, GFPIPE_DATA, "d", 1) == 0);
	CHECK(get(&h, sizeof(h)) && h.id == 0 && h.type == GFPIPE_FETCH && h.len == 0);
	CHECK(get(&h, sizeof(h)) && h.id == 100 && get(want, 1));

	// what is asked for, wherever it starts and ends
	c = alloc(FRAME, 7);
	fill(want, FRAME, 7);
	struct { u32 at, len; } ok[] = { { 0, FRAME }, { 0, 1 }, { FRAME - 1, 1 }, { 4095, 2 }, { 0, FETCH_CHUNK }, { 5, FETCH_CHUNK + 1 },
					 { 4096, FETCH_CHUNK - 1 }, { 1234567, 3000001 }, { PAGE_ALIGN(FRAME) - 4096, 4096 - (PAGE_ALIGN(FRAME) - FRAME) } };
	for (size_t i = 0; i < sizeof(ok) / sizeof(ok[0]); i++) {
		clear(), ask(3, c.off + ok[i].at, ok[i].len);
		while (got[3] < ok[i].len && !refused[3] && one()) {}
		CHECK(got[3] == ok[i].len && !memcmp(in[3], want + ok[i].at, ok[i].len));
	}
	CHECK(biggest == FETCH_CHUNK && atomic64_read(&gf_fetches) >= 8);
	// a block nobody touched in this process: not one fault, and waiting for the host is not a program's waiting
	double sum = 0, worst = 0;
	for (int k = 0; k < 10; k++) {
		struct blk d = alloc(FRAME, k);

		clear(), t0 = now(), ask(1, d.off, FRAME);
		while (!k && !__atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST)) usleep(50);	// the socket is full
		while (got[1] < FRAME && one()) {}
		sum += k ? now() - t0 : 0;
		fill(want, FRAME, k), CHECK(!memcmp(in[1], want, FRAME));
		quiet(), drop(&d, FRAME);
	}
	fprintf(stderr, "1920x1080 RGBA out of a new block: %.2f ms\n", sum / 9);
	CHECK(!__atomic_load_n(&faults, __ATOMIC_SEQ_CST) && !gfpipe_user_efaults());
	CHECK(!__atomic_load_n(&tx_hist, __ATOMIC_SEQ_CST));
	fill(want, FRAME, 7);

	// what no block has: one empty answer, and the next message is still understood
	struct { u64 at; u32 len; } bad[] = { { c.off, 0 }, { c.off, PAGE_ALIGN(FRAME) + 1 }, { c.off + 4096, PAGE_ALIGN(FRAME) }, { c.off, ~0u },
					      { 1ull << 60, 1 }, { ~0ull, 2 }, { c.off + PAGE_ALIGN(FRAME), 1 }, { (1ull << 40) + c.off, 16 } };
	for (size_t i = 0; i < sizeof(bad) / sizeof(bad[0]); i++) {
		clear(), ask(1, bad[i].at, bad[i].len);
		while (!refused[1] && !got[1] && one()) {}
		CHECK(refused[1] == 1 && !got[1]);
	}
	h = (struct gfpipe_hdr){ .id = 2, .type = GFPIPE_FETCH, .len = 8 };	// not a request: skipped
	clear(), put(&h, sizeof(h)), put(&c.off, 8), ask(4, c.off, 100);
	while (!got[4] && one()) {}
	CHECK(got[4] == 100 && !refused[2] && !got[2]);
	drop(&c, FRAME);
	clear(), ask(1, c.off, 16);
	while (!refused[1] && !got[1] && one()) {}
	CHECK(refused[1] == 1);

	// 8 at once, with four programs sending on their pipes, pages coming and going, and a host that is slow at times
	__atomic_store_n(&dropper, 1, __ATOMIC_SEQ_CST);
	pthread_t t[4];
	for (int i = 0; i < 8; i++) b[i] = alloc(1 << 21, i);
	for (int round = 0; round < 6; round++) {
		clear(), others = 0;
		for (int i = 0; i < 4; i++) pthread_create(&t[i], NULL, pipe_thread, (void *)(uintptr_t)i);
		for (int i = 0; i < 8; i++) ask(i + 1, b[i].off + 1000 * i, (1 << 21) - 7000);
		for (size_t left = 1; left && one();) {
			left = 800 - others;
			for (int i = 1; i <= 8; i++) left += (1 << 21) - 7000 - got[i];
			if (round & 1 && rand() % 50 == 0) usleep(2000);
		}
		for (int i = 0; i < 4; i++) pthread_join(t[i], NULL);
		for (int i = 0; i < 8; i++) fill(want, 1 << 21, i), CHECK(!memcmp(in[i + 1], want + 1000 * i, (1 << 21) - 7000));
	}
	for (int i = 0; i < 8; i++) drop(&b[i], 1 << 21);
	quiet();
	CHECK(pages_free() == free0);

	// given back while it is being read: the answer is still what was in it, and then the memory is free
	for (int i = 0; i < 10; i++) {
		int before = __atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST);

		c = alloc(1 << 22, 50 + i), clear(), ask(1, c.off, 1 << 22);
		while (__atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST) == before) usleep(50);	// the socket is full
		drop(&c, 1 << 22);
		c = alloc(1 << 22, 99);
		while (got[1] < 1 << 22 && one()) {}
		fill(want, 1 << 22, 50 + i);
		CHECK(got[1] == 1 << 22 && !memcmp(in[1], want, 1 << 22));
		quiet(), drop(&c, 1 << 22);
		CHECK(pages_free() == free0);
	}

	// both directions full: the guest cannot send, and must take all the host sends without reading a byte
	c = alloc(FRAME, 1);
	struct blk d = alloc(FRAME, 2);
	int before = __atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST);
	clear(), ask(1, c.off, FRAME), ask(2, d.off, FRAME);
	while (__atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST) == before) usleep(50);
	struct blk e = alloc(FRAME, 0);
	fill(want, FRAME, 1234);
	for (size_t p = 0; p < FRAME;) {
		size_t n = FRAME - p < 1000000 ? FRAME - p : 1000000;
		u64 at = e.off + p;

		h = (struct gfpipe_hdr){ .id = 0, .type = GFPIPE_BLOCK, .len = n + 8 };
		put(&h, sizeof(h)), put(&at, 8), put(want + p, n), p += n;
	}
	ask(3, e.off, FRAME);
	while (got[1] + got[2] + got[3] < 3ul * FRAME && one()) {}
	CHECK(!memcmp(in[3], want, FRAME) && !memcmp(e.user, want, FRAME));
	fill(want, FRAME, 1), CHECK(!memcmp(in[1], want, FRAME));
	fill(want, FRAME, 2), CHECK(!memcmp(in[2], want, FRAME));

	// camera frames the other way, into pages that are not mapped
	sum = 0;
	for (int k = 0; k < 30; k++) {
		enum { L = 1280 * 960 * 4 };

		fill(want, L, k), t0 = now();
		for (size_t p = 0; p < L; p += 131072) {
			size_t n = L - p < 131072 ? L - p : 131072;
			u64 at = d.off + p;

			h = (struct gfpipe_hdr){ .id = 0, .type = GFPIPE_BLOCK, .len = n + 8 };
			put(&h, sizeof(h)), put(&at, 8), put(want + p, n);
		}
		h = (struct gfpipe_hdr){ .id = 5, .type = GFPIPE_CLOSE };
		put(&h, sizeof(h));
		for (bool ok = false; !ok && now() - t0 < 5000;) {
			spin_lock(&pipes_lock), ok = the_pipe.host_closed, the_pipe.host_closed = false, spin_unlock(&pipes_lock);
		}
		sum += now() - t0;
		CHECK(!memcmp(d.user, want, L));
	}
	fprintf(stderr, "1280x960 RGBA into the guest: %.2f ms\n", sum / 30);
	__atomic_store_n(&dropper, 0, __ATOMIC_SEQ_CST);
	sum = 0;
	for (int k = 0; k < 60; k++) {
		clear(), t0 = now(), ask(1, c.off, FRAME);
		while (got[1] < FRAME && one()) {}
		double x = now() - t0;
		sum += x, worst = x > worst ? x : worst;
	}
	fprintf(stderr, "1920x1080 RGBA out of the guest: %.2f ms, worst %.2f ms; EFAULT retries %lu, waits for room %d\n", sum / 60, worst,
		gfpipe_user_efaults(), __atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST));
	CHECK(gfpipe_user_efaults() > 0 && __atomic_load_n(&tx_hist, __ATOMIC_SEQ_CST));	// the camera's pages; the pipes

	// the host goes away in the middle: everybody comes back, nothing is kept
	before = __atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST);
	clear(), ask(1, c.off, FRAME), ask(2, d.off, FRAME), ask(3, e.off, FRAME);
	while (__atomic_load_n(&tx_waits, __ATOMIC_SEQ_CST) == before) usleep(50);
	CHECK(one());
	close(sv[1]);
	pthread_join(gfpiped.t, NULL), pthread_join(irq_thread, NULL);
	quiet();
	CHECK(gf_dead && gf_tx(100, GFPIPE_DATA, "d", 1) == -EIO && gf_connect() == -EIO);
	drop(&c, FRAME);
	struct file file = { .private_data = F };
	CHECK(gfas_release(NULL, &file) == 0);
	CHECK(pages_free() == free0 && gf_as_all.next == &gf_as_all);
	for (int i = 1; i <= 8; i++) free(in[i]);
	free(want);
	fprintf(stderr, fails ? "asfetch: %d failed\n" : "asfetch: ok\n", fails);
	return fails != 0;
}
