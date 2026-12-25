// See check-asblock.sh. A little kernel around the cut-out functions: blocks are malloc()ed, the host is a socket.
#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

typedef uint64_t u64, __u64;
typedef uint32_t u32;
typedef struct { long v; } atomic64_t;
#define ATOMIC64_INIT(x) { x }
#define atomic64_fetch_add(n, a) __atomic_fetch_add(&(a)->v, n, __ATOMIC_SEQ_CST)
#define __user
#define GFP_KERNEL 0
#define SZ_1G (1u << 30)
#define PAGE_ALIGN(x) (((x) + 4095) & ~4095ull)
#define min_t(t, a, b) ((t)(a) < (t)(b) ? (t)(a) : (t)(b))
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define pr_err(...) ((void)0)
#define copy_from_user(d, s, n) (memcpy(d, s, n), 0)
#define copy_to_user(d, s, n) (memcpy(d, s, n), 0)
#define kzalloc(n, f) calloc(1, n)
#define vmalloc_user(n) calloc(1, n)
#define kfree free
#define vfree free

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD(n) struct list_head n = { &(n), &(n) }
static void list_add(struct list_head *e, struct list_head *h) { e->next = h->next, e->prev = h; h->next->prev = e, h->next = e; }
static void list_del(struct list_head *e) { e->next->prev = e->prev, e->prev->next = e->next; e->next = e->prev = NULL; }
#define list_entry(p, t, m) container_of(p, t, m)
#define list_for_each_entry(p, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m); &p->m != (h); p = list_entry(p->m.next, __typeof__(*p), m))
#define list_for_each_entry_safe(p, n, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m), n = list_entry(p->m.next, __typeof__(*p), m); &p->m != (h); \
	     p = n, n = list_entry(n->m.next, __typeof__(*n), m))
#define DEFINE_SPINLOCK(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
#define spin_lock pthread_mutex_lock
#define spin_unlock pthread_mutex_unlock
struct mutex { pthread_mutex_t m; };
#define mutex_lock(l) pthread_mutex_lock(&(l)->m)
#define mutex_unlock(l) pthread_mutex_unlock(&(l)->m)
struct kref { int n; };
#define kref_init(k) ((k)->n = 1)
#define kref_get(k) __atomic_add_fetch(&(k)->n, 1, __ATOMIC_SEQ_CST)
#define kref_put(k, f) (__atomic_sub_fetch(&(k)->n, 1, __ATOMIC_SEQ_CST) ? 0 : (f(k), 1))
struct inode;
struct file { void *private_data; };

// what the other messages need; none of them is sent here except a close
#include "goldfish_pipe.h"
#define RX_PIECE 4096u
struct gf_chunk { struct list_head list; u32 len; char data[]; };
struct gf_pipe { struct list_head rxq; u64 wake_ns; bool host_closed; int wq; };
static struct gf_pipe the_pipe;
static pthread_mutex_t pipes_lock = PTHREAD_MUTEX_INITIALIZER;
static int pipes;
static struct gf_chunk *gf_rx_alloc(u32 n) { return calloc(1, sizeof(struct gf_chunk) + n); }
static void gf_rx_free(struct list_head *l) { (void)l; }
static void gfsync_host_inc(u64 t, u32 n) { (void)t, (void)n; }
static void gf_mark_dead(void) { }
#define idr_find(i, n) ((void)(i), (n) == 5 ? &the_pipe : NULL)
#define list_splice_tail_init(a, b) ((void)(a), (void)(b))
#define list_add_tail(a, b) list_add(a, (b)->prev)
#define ktime_get_ns() 1
#define wake_up_interruptible(w) ((void)(w))
#define kthread_should_stop() false

static int sv[2];
static int in_read, slow;	// slow: a pause after each piece of a read
static int gf_rx_full(void *buf, size_t len)
{
	size_t done = 0;

	while (done < len) {
		ssize_t n = read(sv[0], (char *)buf + done, min_t(size_t, len - done, 65536));

		if (n <= 0)
			return -EIO;
		done += n;
		if (done < len && __atomic_load_n(&slow, __ATOMIC_SEQ_CST)) {
			__atomic_store_n(&in_read, 1, __ATOMIC_SEQ_CST);
			usleep(300);
		}
	}
	return 0;
}
#include "cut.inc"

static int fails;
#define CHECK(c) do { if (!(c)) fails++, fprintf(stderr, "FAIL line %d: %s\n", __LINE__, #c); } while (0)

static void put(const void *p, size_t n)
{
	while (n) {
		ssize_t k = write(sv[1], p, n);

		if (k <= 0) abort();
		p = (const char *)p + k, n -= k;
	}
}
static void block(u64 offset, char fill, u32 len)
{
	struct gfpipe_hdr h = { .id = 0, .type = GFPIPE_BLOCK, .len = len + 8 };
	char *b = malloc(len + 1);

	memset(b, fill, len);
	put(&h, sizeof(h)), put(&offset, 8), put(b, len);
	free(b);
}
static void done(void)
{
	struct gfpipe_hdr h = { .id = 5, .type = GFPIPE_CLOSE };

	put(&h, sizeof(h));
	for (bool ok = false; !ok; usleep(100)) {
		spin_lock(&pipes_lock);
		ok = the_pipe.host_closed;
		the_pipe.host_closed = false;
		spin_unlock(&pipes_lock);
	}
}
static void *rx(void *x) { gf_rx_thread(NULL); return x; }
static void lock_init(struct gf_as_file *f)
{
	pthread_mutex_init(&f->lock.m, NULL);
	f->blocks.next = f->blocks.prev = &f->blocks;
}
static u64 alloc(struct gf_as_file *f, u64 size)
{
	struct goldfish_address_space_allocate_block r = { .size = size };

	CHECK(gfas_allocate(f, &r) == 0);
	return r.offset;
}
static char *mem(struct gf_as_file *f, u64 offset)
{
	struct gf_as_block *b;

	list_for_each_entry(b, &f->blocks, link)
		if (b->offset == offset) return b->vaddr;
	return NULL;
}
static bool is(const char *p, char c, size_t n)
{
	for (size_t i = 0; i < n; i++) if (p[i] != c) return false;
	return true;
}

int main(void)
{
	struct gf_as_file *f = calloc(1, sizeof(*f)), *g = calloc(1, sizeof(*g));
	struct file file = { .private_data = f };
	pthread_t t;
	u64 a, b, c;

	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv)) return 1;
	lock_init(f), lock_init(g);
	pthread_create(&t, NULL, rx, NULL);
	a = alloc(f, 8192), b = alloc(g, 100000), c = alloc(f, 4096);
	CHECK(a != b && b != c);
	block(b, 'b', 100000), done();
	CHECK(is(mem(g, b), 'b', 100000) && is(mem(g, b) + 100000, 0, PAGE_ALIGN(100000) - 100000));
	CHECK(is(mem(f, a), 0, 8192) && is(mem(f, c), 0, 4096));
	block(a + 4096, 'x', 4096), done();
	CHECK(is(mem(f, a), 0, 4096) && is(mem(f, a) + 4096, 'x', 4096));
	// too long, past the end, never handed out, an offset that wraps: skipped, and the message after it is read
	block(a + 4096, 'y', 4097), block(a + 8191, 'y', 2), block(1ull << 60, 'y', 70000), block(~0ull, 'y', 5), block(c, 'c', 1), done();
	CHECK(is(mem(f, a), 0, 4096) && is(mem(f, a) + 4096, 'x', 4096) && is(mem(g, b), 'b', 100000));
	CHECK(mem(f, c)[0] == 'c' && mem(f, c)[1] == 0);
	CHECK(gfas_deallocate(g, &a) == -ENXIO && gfas_deallocate(g, &b) == 0 && gfas_deallocate(g, &b) == -ENXIO);
	block(b, 'y', 1000), done();
	// given back while it is being filled
	__atomic_store_n(&slow, 1, __ATOMIC_SEQ_CST);
	for (int i = 0; i < 40; i++) {
		u64 o = alloc(g, 1 << 20);

		__atomic_store_n(&in_read, 0, __ATOMIC_SEQ_CST);
		block(o, 'r', (1 << 20) - 8);
		while (!__atomic_load_n(&in_read, __ATOMIC_SEQ_CST)) usleep(50);
		CHECK(gfas_deallocate(g, &o) == 0);
		done();
	}
	CHECK(gfas_release(NULL, &file) == 0);
	CHECK(gf_as_all.next == &gf_as_all);
	block(a, 'y', 100), done();
	close(sv[1]);
	pthread_join(t, NULL);
	free(g);
	fprintf(stderr, fails ? "asblock: %d failed\n" : "asblock: ok\n", fails);
	return fails != 0;
}
