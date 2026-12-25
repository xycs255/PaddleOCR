// See check-asblock.sh. A little kernel around the cut-out functions: blocks are malloc()ed, the host is a socket.
#include "kern.h"

static void gf_mark_dead(void) { }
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
// fetches have their own test, asfetch_test.c
#define FETCH_CHUNK 65536
static int gf_tx(u32 id, u32 type, const void *data, u32 len) { (void)id, (void)type, (void)data, (void)len; return -EIO; }
#include "cut.inc"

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
