// See check-gfmedia.sh. Threads of guest programs on one end of the socket, the App (app()) on the other. A second of the
// driver is HZ milliseconds here.
//
//   quiet     without a HELLO, or one that is wrong: gralloc's pings get the answer they always got and nothing is sent; a decoder gets an error
//   calls     every operation, streams of 0 bytes to 16 MiB, the picture of version 100, the 64 bytes back, what the App is told
//   nonsense  metadata, offsets, lengths, slots that cannot be: an error, and the App hears nothing of it
//   lies      answers of the App that nobody waits for, twice, of a wrong length or kind
//   many      decoders of several programs at once, gralloc and another pipe beside them
//   killed    while waiting for an answer, for another ping of the slot, for room, in the middle of a stream
//   silent    the App does not answer: no picture, and after three in a row no more waiting, until a new decoder begins
//   busy      no more than 64 MiB on their way
//   files     eight and no more; the block given back in the middle of a call
//   gone      the App goes away: everybody wakes up and goes on
#define _GNU_SOURCE
#define GF_MEDIA
#include "../asblock/kern.h"
#include <fcntl.h>
#include <poll.h>
#include <time.h>
typedef uint32_t __u32;
typedef uint8_t u8;
#include "goldfish_media.h"

/* ---- the kernel, as far as this needs it ---- */
typedef struct { int v; } atomic_t;
#define ATOMIC_INIT(x) { x }
#define atomic_read(a) __atomic_load_n(&(a)->v, __ATOMIC_SEQ_CST)
#define atomic_inc_return(a) __atomic_add_fetch(&(a)->v, 1, __ATOMIC_SEQ_CST)
#define atomic_dec(a) ((void)__atomic_sub_fetch(&(a)->v, 1, __ATOMIC_SEQ_CST))
#define atomic64_set(a, n) __atomic_store_n(&(a)->v, n, __ATOMIC_SEQ_CST)
#define atomic64_xchg(a, n) __atomic_exchange_n(&(a)->v, n, __ATOMIC_SEQ_CST)
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), v, __ATOMIC_RELAXED)
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define smp_store_release(p, v) __atomic_store_n(p, v, __ATOMIC_RELEASE)
#define set_bit(n, p) ((void)__atomic_fetch_or(p, 1ul << (n), __ATOMIC_SEQ_CST))
#define clear_bit(n, p) ((void)__atomic_fetch_and(p, ~(1ul << (n)), __ATOMIC_SEQ_CST))
#define INIT_LIST_HEAD(l) ((l)->next = (l)->prev = (l))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define mutex_init(l) pthread_mutex_init(&(l)->m, NULL)
#define pr_warn_ratelimited(...) ((void)0)
#undef ktime_get_ns
static u64 ktime_get_ns(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000ull + t.tv_nsec;
}
#define ms() (ktime_get_ns() / 1000000)
#define nap(n) usleep((n) * 1000)
#ifndef HZ
#define HZ 100
#endif
#define ERESTARTSYS 512

struct task { int killed; };
static __thread struct task *current;
#define fatal_signal_pending(t) ((t) && __atomic_load_n(&(t)->killed, __ATOMIC_SEQ_CST))
/* whoever waits looks every millisecond; who forgets to wake somebody is found by the tests that count (wakes) */
#define DECLARE_WAIT_QUEUE_HEAD(n) int n
#define wake_up_all(q) __atomic_add_fetch(q, 1, __ATOMIC_SEQ_CST)
#define wake_up wake_up_all
#define waiting(q, cond, killable, limit) ({	/* as in the kernel, |cond| is not looked at again once it was true */ \
	long __left = (limit); \
	for (;;) { \
		int __q = __atomic_load_n(&(q), __ATOMIC_SEQ_CST); \
		if (cond) { __left = __left ?: 1; break; } \
		if ((killable) && fatal_signal_pending(current)) { __left = -ERESTARTSYS; break; } \
		if (!__left) break; \
		while (__atomic_load_n(&(q), __ATOMIC_SEQ_CST) == __q && __left && !((killable) && fatal_signal_pending(current))) nap(1), __left--; \
	} \
	__left; })
#define FOREVER 60000
#define stuck(what) (fprintf(stderr, "FAIL: nobody woke it up: %s\n", what), _exit(3))
#define wait_event_killable_timeout(q, cond, t) waiting(q, cond, 1, t)
#define wait_event_killable(q, cond) ({ long __l = waiting(q, cond, 1, FOREVER); if (!__l) stuck(#cond); __l < 0 ? (int)__l : 0; })
#define wait_event(q, cond) ((void)waiting(q, cond, 0, FOREVER))
#define wait_event_interruptible wait_event
struct completion { int n; };
#define init_completion(c) ((c)->n = 0)
#define complete(c) ((void)__atomic_add_fetch(&(c)->n, 1, __ATOMIC_SEQ_CST))
static long wait_for_completion_killable_timeout(struct completion *c, long t)
{
	for (; t > 0; t--, nap(1)) {
		if (__atomic_load_n(&c->n, __ATOMIC_SEQ_CST)) return t;
		if (fatal_signal_pending(current)) return -ERESTARTSYS;
	}
	return 0;
}
static int mutex_lock_killable(struct mutex *l)
{
	while (pthread_mutex_trylock(&l->m)) {
		if (fatal_signal_pending(current)) return -EINTR;
		usleep(100);
	}
	return 0;
}

struct gf_hist { u64 n; };
static struct gf_hist gf_h_rx, gf_h_tx;
static const u64 gf_fine[5], gf_coarse[5];
static const char *const gf_coarse_names[6];
#define gf_hist_add(h, e, t) ((void)(e), (void)(t), (void)__atomic_add_fetch(&(h)->n, 1, __ATOMIC_SEQ_CST))
#define gf_hist_zero(h) ((h)->n = 0)
struct seq_file;
#define seq_printf(m, ...) ((void)(m), (void)printf(__VA_ARGS__))
#define gf_hist_show(m, name, h, names) ((void)(m), (void)(names), (void)printf("%s: %llu\n", name, (unsigned long long)(h)->n))

static atomic64_t gf_irq_ns;
static atomic_t rx_gen, tx_gen;
static DECLARE_WAIT_QUEUE_HEAD(rx_wq);
static DECLARE_WAIT_QUEUE_HEAD(tx_wq);
static struct mutex tx_lock = { PTHREAD_MUTEX_INITIALIZER };
static int gf_fd = -1, app_fd, connects;
static _Atomic bool gf_dead;
static int gf_connect(void) { __atomic_add_fetch(&connects, 1, __ATOMIC_SEQ_CST); return gf_dead ? -EIO : 0; }
static void gf_media_dead(void);
static void gf_mark_dead(void) { gf_dead = true; wake_up(&tx_wq); gf_media_dead(); }
#define is_vmalloc_addr(p) false	/* ../asblock has those */
#define gf_write_vmalloc(b, n) -1
static int gfpipe_rw(ssize_t n) { return n < 0 ? -errno : (int)n; }
#define gfpipe_user_read(fd, b, n) gfpipe_rw(read(fd, b, n))
#define gfpipe_user_write(fd, b, n) gfpipe_rw(send(fd, b, n, MSG_NOSIGNAL))
#define _IOWR(m, n, t) ((unsigned)((m) << 8 | (n)))
struct gf_as_block;
static struct gf_as_block *gf_as_get(u64 offset, u64 len, void **vaddr);
static void gf_as_put(struct gf_as_block *b);
struct gf_as_file;
struct goldfish_address_space_ping;
static int gf_media_rx(u32 id, u32 len);
static int gf_media_ping(struct gf_as_file *f, const struct goldfish_address_space_ping *req);
static void gf_media_close(struct gf_as_file *f);
#include "cut.inc"
static void gf_fetch_work(struct work_struct *w) { (void)w; }

static void *irqs(void *unused)	/* the SIGIO of the socket */
{
	while (!gf_dead) {
		struct pollfd p = { .fd = gf_fd, .events = POLLIN };
		poll(&p, 1, 1);
		if (p.revents) __atomic_add_fetch(&rx_gen.v, 1, __ATOMIC_SEQ_CST), wake_up(&rx_wq);
		p.events = POLLOUT, p.revents = 0;
		poll(&p, 1, 0);
		if (p.revents) __atomic_add_fetch(&tx_gen.v, 1, __ATOMIC_SEQ_CST), wake_up(&tx_wq);
		nap(1);
	}
	return unused;
}
static void *gfpiped(void *unused) { gf_rx_thread(NULL); return unused; }

/* ---- the App ---- */
enum { ANSWER, SILENT };
static _Atomic int mode, app_stop, app_slow;	/* app_stop: reads nothing at all */
static _Atomic unsigned n_call, n_cancel, n_close, n_other, n_whole;
static struct call { struct gfmedia_call c; u32 id, sum; _Atomic u32 have; _Atomic bool open, cancelled; } calls[4096];
static _Atomic unsigned ncalls;
static pthread_mutex_t app_tx = PTHREAD_MUTEX_INITIALIZER;
static u32 mix(u32 h, const unsigned char *b, u32 n) { while (n--) h = h * 31 + *b++; return h; }
static void app_send(u32 id, u32 type, const void *a, u32 n, const void *b, u32 m)
{
	struct gfpipe_hdr h = { id, type, n + m };

	pthread_mutex_lock(&app_tx);
	if (send(app_fd, &h, sizeof(h), MSG_NOSIGNAL) != sizeof(h) || send(app_fd, a, n, MSG_NOSIGNAL) != (ssize_t)n) goto out;
	while (m) {
		ssize_t k = send(app_fd, b, m, MSG_NOSIGNAL);
		if (k <= 0) break;
		b = (const char *)b + k, m -= k;
	}
out:
	pthread_mutex_unlock(&app_tx);
}
static bool app_read(void *b, size_t n)
{
	while (app_stop) nap(1);
	return recv(app_fd, b, n, MSG_WAITALL) == (ssize_t)n;
}
static void app_reply(const struct call *k)
{
	struct gfmedia_reply r = { .kind = GFMEDIA_REPLY };
	u64 v[8] = { k->sum, k->c.size, k->c.p[0], k->c.p[3], k->c.op, k->c.slot, k->c.room, k->c.file };

	if (k->c.op == GFMEDIA_GET && k->c.p[2] == 777) {	/* version 100: a picture as large as the slot can hold, in pieces */
		char *px = malloc(65536);
		for (u32 at = 0, n; at < k->c.room; at += n) {
			u64 off = k->c.out + at;
			n = min_t(u32, k->c.room - at, 65528);
			memset(px, k->c.slot + 1, n);
			app_send(0, GFPIPE_BLOCK, &off, 8, px, n);
		}
		free(px);
	}
	memcpy(r.ret, v, 64);
	app_send(k->id, GFPIPE_MEDIA, &r, sizeof(r), NULL, 0);
}
static void *app(void *unused)
{
	unsigned char *b = malloc(GFPIPE_MAX_PAYLOAD);
	struct gfpipe_hdr h;

	while (app_read(&h, sizeof(h))) {
		struct call *k = NULL;
		u32 kind;

		if (h.len > GFPIPE_MAX_PAYLOAD || (h.len && !app_read(b, h.len))) break;
		if (h.type != GFPIPE_MEDIA) { n_other++; continue; }
		CHECK(h.len >= 4);
		memcpy(&kind, b, 4);
		for (unsigned i = 0; i < ncalls; i++) if (calls[i].id == h.id && calls[i].open) k = &calls[i];
		switch (kind) {
		case GFMEDIA_CALL:
			CHECK(h.len == sizeof(k->c) && h.id && !k && ncalls < 4096);
			k = &calls[ncalls];
			memcpy(&k->c, b, sizeof(k->c));
			k->id = h.id, k->have = k->sum = 0, k->cancelled = false, k->open = true;
			CHECK(k->c.file && k->c.codec < 4 && k->c.slot < 32 && k->c.op < 7 && !k->c.zero && (k->c.op == GFMEDIA_DECODE) == !!k->c.size);
			ncalls++, n_call++;
			break;
		case GFMEDIA_DATA: {
			struct gfmedia_data d;
			CHECK(k && h.len > sizeof(d) && h.len <= 65536);
			if (!k) break;
			memcpy(&d, b, sizeof(d));
			CHECK(d.at == k->have && h.len - sizeof(d) <= k->c.size - k->have);
			k->sum = mix(k->sum, b + sizeof(d), h.len - sizeof(d)), k->have += h.len - sizeof(d);
			break;
		}
		case GFMEDIA_CANCEL:
			CHECK(h.len == 4);
			if (k) k->cancelled = true, k->open = false;
			k = NULL;
			n_cancel++;
			break;
		case GFMEDIA_CLOSE:
			CHECK(h.len == 8 && !h.id);
			n_close++;
			k = NULL;
			break;
		default: CHECK(!"a kind the App knows");
		}
		if (k && k->have == k->c.size) {
			n_whole++;
			if (app_slow) nap(app_slow);
			if (mode == ANSWER) k->open = false, app_reply(k);
		}
	}
	free(b);
	return unused;
}
static void hello(u32 version, u32 codecs)
{
	struct gfmedia_hello h = { GFMEDIA_HELLO, version, codecs, 0 };
	app_send(0, GFPIPE_MEDIA, &h, sizeof(h), NULL, 0);
}

/* ---- guest programs ---- */
struct dec { struct file f; u64 off; char *mem; };
static long ping(struct dec *d, u64 offset, u64 metadata)
{
	struct goldfish_address_space_ping p = { .offset = offset, .metadata = metadata };
	long err = gfas_ioctl(&d->f, GOLDFISH_ADDRESS_SPACE_IOCTL_PING, (unsigned long)&p);

	if (!err) CHECK(p.metadata == 0 && p.offset == offset);
	return err;
}
static u64 alloc(struct dec *d, u64 size)
{
	struct goldfish_address_space_allocate_block a = { .size = size };
	void *at;
	struct gf_as_block *b;

	CHECK(!gfas_ioctl(&d->f, GOLDFISH_ADDRESS_SPACE_IOCTL_ALLOCATE_BLOCK, (unsigned long)&a));
	b = gf_as_get(a.offset, size, &at);
	CHECK(b);
	gf_as_put(b);
	d->off = a.offset, d->mem = at;
	return a.offset;
}
static void dopen(struct dec *d) { CHECK(!gfas_open(NULL, &d->f)); }
static void dclose(struct dec *d) { gfas_release(NULL, &d->f); }
static long media(struct dec *d)	/* as the decoders do it */
{
	dopen(d);
	alloc(d, GFMEDIA_BLOCK);
	return ping(d, d->off, 1);
}
#define META(codec, slot, op) ((u64)(codec) << 56 | (u64)(slot) << 8 | (op))
#define P(d, slot) ((u64 *)((d)->mem + ((u64)(slot) << 20)))
static long op4(struct dec *d, int codec, int slot, int op, u64 p0, u64 p1, u64 p2, u64 p3)
{
	u64 *p = P(d, slot);

	p[0] = p0, p[1] = p1, p[2] = p2, p[3] = p3;
	memset(p + 32, 0x5a, 64);	/* the answer of the last time */
	return ping(d, d->off, META(codec, slot, op));
}
static bool none(struct dec *d, int codec, int slot, int op, u64 size)
{
	u64 *r = P(d, slot) + 32;
	u64 first = op == GFMEDIA_DECODE && codec >= 2 ? size : op != GFMEDIA_GET ? 0 : codec < 2 ? 1 : 0xffffffffu;

	for (int i = 1; i < 8; i++) if (r[i]) return false;
	return r[0] == first;
}
static u32 fill(struct dec *d, int slot, u32 n, u32 seed)
{
	unsigned char *b = (unsigned char *)P(d, slot) + 4096;

	for (u32 i = 0; i < n; i++) b[i] = seed = seed * 1103515245 + 12345 + (seed >> 16);
	return mix(0, b, n);
}
static void until(const char *what, bool (*f)(unsigned), unsigned n)
{
	for (int i = 0; i < 20000; i++, nap(1)) if (f(n)) return;
	stuck(what);
}
static bool saw_calls(unsigned n) { return n_call >= n; }
static bool saw_whole(unsigned n) { return n_whole >= n; }
static bool saw_cancels(unsigned n) { return n_cancel >= n; }
static bool saw_closes(unsigned n) { return n_close >= n; }

/* an operation in a thread of its own, which can be killed */
struct job { struct dec *d; int codec, slot, op; u64 size; struct task t; pthread_t th; long ret; _Atomic bool over; };
static void *job_run(void *x)
{
	struct job *j = x;

	current = &j->t;
	j->ret = j->op == GFMEDIA_DECODE ? op4(j->d, j->codec, j->slot, j->op, 9, 4096, j->size, 1) : op4(j->d, j->codec, j->slot, j->op, 9, 4096, 5, 0);
	j->over = true;
	return NULL;
}
static void go(struct job *j) { j->over = false, j->t.killed = 0; if (pthread_create(&j->th, NULL, job_run, j)) abort(); }
static void kill_job(struct job *j) { __atomic_store_n(&j->t.killed, 1, __ATOMIC_SEQ_CST); }
#define TOOK(from, max) CHECK(ms() - (from) < (max))

static void t_gralloc(const char *when)
{
	unsigned calls0 = n_call, other = n_other, conn = (unsigned)connects;
	struct dec g, h;

	dopen(&g);
	CHECK(ping(&g, 0, 5) == 0);			/* the allocator */
	u64 o = alloc(&g, GFMEDIA_BLOCK);		/* even one of this size */
	CHECK(ping(&g, o, 1) == 0 && ping(&g, o, 2) == 0 && ping(&g, o, META(2, 3, 2)) == 0 && ping(&g, 1, ~0ull) == 0);
	dopen(&h);					/* somebody whose first is a 1, with a block of another size */
	o = alloc(&h, GFMEDIA_BLOCK + 4096);
	CHECK(ping(&h, o, 1) == 0 && ping(&h, o, META(2, 0, 2)) == 0);
	dclose(&g), dclose(&h);
	dopen(&h);					/* and without one */
	CHECK(ping(&h, 0, 1) == 0 && ping(&h, 0, 1) == 0);
	dclose(&h);
	nap(5);
	if (n_call != calls0 || n_other != other || (unsigned)connects != conn || n_close) fprintf(stderr, "FAIL: gralloc is not as it was (%s)\n", when), fails++;
}
static void t_quiet(void)
{
	struct dec d;
	u64 t = ms();

	t_gralloc("no HELLO");
	CHECK(media(&d) == -ENODEV);		/* waits for the HELLO, not forever */
	CHECK(ms() - t >= HZ * 3 / 2), TOOK(t, HZ * 20);
	hello(2, 0xe);				/* a version that is not ours */
	CHECK(ping(&d, d.off, 1) == -ENODEV && !gf_media_codecs);
	dclose(&d);
	CHECK(!n_call && !n_cancel && !n_close);
}
static void t_calls(void)
{
	static const u32 sizes[] = { 0, 1, 7, 65527, 65528, 65529, 131056, 300001, 1 << 20, 15 << 20, 16 << 20 };
	struct dec d;
	u32 sum;

	hello(1, 0xfe);		/* one bit that is no codec we know, and no VP8 */
	CHECK(media(&d) == 0 && gf_media_codecs == 0xe);
	CHECK(op4(&d, 2, 0, GFMEDIA_INIT, 200, 1920, 1080, 0) == 0);
	u64 *r = P(&d, 0) + 32;
	CHECK(r[4] == GFMEDIA_INIT && r[6] == GFMEDIA_BLOCK - 4096 && r[7] == 1);
	for (unsigned i = 0; i < ARRAY_SIZE(sizes); i++) {
		unsigned before = n_call;
		sum = fill(&d, 0, sizes[i], i + 1);
		CHECK(op4(&d, 3, 0, GFMEDIA_DECODE, 11, 4096, sizes[i], 1234567 + i) == 0);
		if (!sizes[i]) CHECK(none(&d, 3, 0, GFMEDIA_DECODE, 0) && n_call == before);
		else CHECK(r[0] == sum && r[1] == sizes[i] && r[2] == 11 && r[3] == 1234567 + i && n_call == before + 1);
	}
	for (int o = GFMEDIA_GET; o < GFMEDIA_OPS; o++) CHECK(op4(&d, 1, 5, o, 3, 4, 5, 6) == 0 && P(&d, 5)[32 + 4] == (u64)o && P(&d, 5)[32 + 5] == 5);
	/* a codec the App does not have: no picture, nobody asked */
	unsigned before = n_call;
	for (int o = 0; o < GFMEDIA_OPS; o++) CHECK(op4(&d, 0, 1, o, 3, 4096, 77, 6) == 0 && none(&d, 0, 1, o, 77));
	CHECK(n_call == before && op4(&d, 0, 1, GFMEDIA_DESTROY, 0, 0, 0, 0) == 0);

	/* pictures in memory: up to the next slot, and the neighbours keep what they have */
	CHECK(op4(&d, 2, 8, GFMEDIA_INIT, 100, 64, 64, 0) == 0);
	memset((char *)P(&d, 8) + 4096, 0x77, 4096);
	CHECK(op4(&d, 2, 0, GFMEDIA_GET, 1, 4096, 777, 0) == 0);
	char *px = (char *)P(&d, 0) + 4096;
	CHECK(r[6] == (8u << 20) - 4096 && px[0] == 1 && px[r[6] - 1] == 1 && P(&d, 8)[0] == 100 && px[(8 << 20) + 5] == 0x77);
	CHECK(op4(&d, 2, 8, GFMEDIA_GET, 1, 4096, 777, 0) == 0);
	CHECK(P(&d, 8)[32 + 6] == GFMEDIA_BLOCK - (8u << 20) - 4096 && d.mem[GFMEDIA_BLOCK - 1] == 9);
	CHECK(op4(&d, 2, 8, GFMEDIA_DESTROY, 1, 0, 0, 0) == 0 && op4(&d, 2, 0, GFMEDIA_GET, 1, 4096, 5, 0) == 0 && r[6] == GFMEDIA_BLOCK - 4096);
	dclose(&d);
	until("CLOSE", saw_closes, 1);
	n_close = 0;
	t_gralloc("with decoders");
}
static void t_nonsense(void)
{
	static const u64 metas[] = { META(4, 0, 0), META(0xff, 0, 0), META(2, 32, 2), META(2, 255, 2), META(2, 0, 7), META(2, 0, 255),
				     META(2, 0, 2) | 1 << 16, META(2, 0, 2) | 1ull << 55, 1ull << 40, ~0ull };
	struct dec d, e;
	unsigned before;

	CHECK(media(&d) == 0 && media(&e) == 0);
	before = n_call;
	for (unsigned i = 0; i < ARRAY_SIZE(metas); i++) CHECK(ping(&d, d.off, metas[i]) == -EINVAL);
	CHECK(ping(&d, e.off, META(2, 0, 3)) == -EINVAL && ping(&d, d.off + 4096, META(2, 0, 3)) == -EINVAL && ping(&d, 0 - 1ull, META(2, 0, 3)) == -EINVAL);
	static const u64 lens[] = { (16 << 20) + 1, 1ull << 32, (1ull << 32) + 5, 1ull << 63, ~0ull };
	for (unsigned i = 0; i < ARRAY_SIZE(lens); i++) CHECK(op4(&d, 2, 0, GFMEDIA_DECODE, 1, 4096, lens[i], 0) == -EINVAL);
	static const u64 ats[] = { 0, 4095, 4097, 1 << 20, 1ull << 32, ~0ull };
	for (unsigned i = 0; i < ARRAY_SIZE(ats); i++) CHECK(op4(&d, 2, 0, GFMEDIA_DECODE, 1, ats[i], 10, 0) == -EINVAL);
	CHECK(op4(&d, 2, 31, GFMEDIA_DECODE, 1, 4096, (1 << 20) + 1, 0) == -EINVAL);
	CHECK(op4(&d, 2, 17, GFMEDIA_DECODE, 1, 4096, (15 << 20) + 1, 0) == -EINVAL);
	CHECK(n_call == before && ((unsigned char *)P(&d, 0))[256] == 0x5a);	/* and no answer */
	u32 sum = fill(&d, 31, 1 << 20, 3);					/* to the last byte */
	CHECK(op4(&d, 2, 31, GFMEDIA_DECODE, 1, 4096, 1 << 20, 0) == 0 && P(&d, 31)[32] == sum);
	CHECK(op4(&d, 2, 31, GFMEDIA_GET, 1, 4096, 777, 0) == 0 && d.mem[GFMEDIA_BLOCK - 1] == 32 && P(&d, 31)[32 + 6] == 1 << 20);
	dclose(&d), dclose(&e);
}
static void t_lies(void)
{
	struct gfmedia_reply r = { .kind = GFMEDIA_REPLY };
	struct dec d;
	struct job j = { .d = &d, .codec = 2, .slot = 4, .op = GFMEDIA_GET };
	u64 junk[40] = { 0 };
	u32 id;

	CHECK(media(&d) == 0);
	mode = SILENT;
	unsigned want = n_call + 1;
	go(&j), until("CALL", saw_calls, want);
	id = calls[ncalls - 1].id;
	memset(r.ret, 7, 64);
	app_send(id + 1, GFPIPE_MEDIA, &r, sizeof(r), NULL, 0);
	app_send(0, GFPIPE_MEDIA, &r, sizeof(r), NULL, 0);
	r.kind = 9, app_send(id, GFPIPE_MEDIA, &r, sizeof(r), NULL, 0), r.kind = GFMEDIA_REPLY;
	app_send(id, GFPIPE_MEDIA, &r, sizeof(r) - 1, NULL, 0);
	app_send(id, GFPIPE_MEDIA, junk, sizeof(junk), NULL, 0);
	app_send(id, GFPIPE_MEDIA, junk, 0, NULL, 0);
	hello(1, 0);			/* one is enough */
	nap(20);
	CHECK(!j.over && gf_media_codecs == 0xe);
	memset(r.ret, 6, 64);
	app_send(id, GFPIPE_MEDIA, &r, sizeof(r), NULL, 0);
	memset(r.ret, 8, 64);
	for (int i = 0; i < 20; i++) app_send(id, GFPIPE_MEDIA, &r, sizeof(r), NULL, 0);
	pthread_join(j.th, NULL);
	CHECK(j.ret == 0 && ((char *)P(&d, 4))[256] == 6 && ((char *)P(&d, 4))[256 + 63] == 6);
	calls[ncalls - 1].open = false;
	mode = ANSWER;
	dclose(&d);
}
static u32 busy(void)
{
	spin_lock(&gf_media_lock);
	u32 n = gf_media_busy;
	spin_unlock(&gf_media_lock);
	return n;
}
static _Atomic bool many_over;
struct prog { struct dec d; int codec, slot; pthread_t th; struct dec *shared; };
static void *player(void *x)
{
	struct prog *p = x;
	struct dec *d = p->shared;
	u64 *r = P(d, p->slot) + 32;

	CHECK(op4(d, p->codec, p->slot, GFMEDIA_INIT, 200, 1, 1, 0) == 0);
	for (unsigned i = 0; i < 60; i++) {
		u32 n = 1 + (i * 7919 + p->slot * 100003) % 200000, sum = fill(d, p->slot, n, i * 77 + p->slot);
		CHECK(op4(d, p->codec, p->slot, GFMEDIA_DECODE, p->slot, 4096, n, i) == 0);
		CHECK(r[0] == sum && r[1] == n && r[2] == (u64)p->slot && r[3] == i && r[5] == (u64)p->slot);
		CHECK(op4(d, p->codec, p->slot, GFMEDIA_GET, i, 4096, i % 20 == 5 ? 777 : 3, i + 9) == 0);
		CHECK(r[2] == i && r[3] == i + 9 && r[4] == GFMEDIA_GET && r[5] == (u64)p->slot);
	}
	CHECK(op4(d, p->codec, p->slot, GFMEDIA_DESTROY, 1, 0, 0, 0) == 0);
	return NULL;
}
static void *beside(void *unused)	/* gralloc, and a pipe that talks all the time */
{
	while (!many_over) {
		struct dec g;
		dopen(&g);
		CHECK(ping(&g, 0, 5) == 0);
		u64 o = alloc(&g, 8192);
		CHECK(ping(&g, o, 1) == 0);
		CHECK(!gf_tx(5, GFPIPE_DATA, g.mem, 8192));
		CHECK(!gfas_ioctl(&g.f, GOLDFISH_ADDRESS_SPACE_IOCTL_DEALLOCATE_BLOCK, (unsigned long)&o));
		dclose(&g);
	}
	return unused;
}
static void t_many(void)
{
	static const int slots[4] = { 0, 16, 8, 24 };
	struct prog p[9] = { 0 };
	struct dec d[3];
	pthread_t side;

	ncalls = 0;
	for (int i = 0; i < 3; i++) CHECK(media(&d[i]) == 0);
	pthread_create(&side, NULL, beside, NULL);
	for (int i = 0; i < 9; i++) {
		p[i].shared = &d[i % 3], p[i].slot = slots[i / 3], p[i].codec = 1 + i % 3;
		pthread_create(&p[i].th, NULL, player, &p[i]);
	}
	for (int i = 0; i < 9; i++) pthread_join(p[i].th, NULL);
	many_over = true, pthread_join(side, NULL);
	for (int i = 0; i < 3; i++) dclose(&d[i]);
	CHECK(!gf_media_lates.v && !busy() && gf_media_reqs.next == &gf_media_reqs);
	ncalls = 0;
}
static void t_killed(void)
{
	struct dec d;
	struct job a = { .d = &d, .codec = 2, .slot = 2, .op = GFMEDIA_GET }, b = a, c = { .d = &d, .codec = 3, .slot = 0, .op = GFMEDIA_DECODE, .size = 8 << 20 };
	unsigned want = n_call + 1, gone = n_cancel + 1;
	u64 t;

	CHECK(media(&d) == 0);
	mode = SILENT;
	go(&a), until("CALL", saw_calls, want);
	go(&b), nap(10);			/* the same slot: waits for a */
	CHECK(n_call == want && !b.over);
	t = ms();
	kill_job(&b), pthread_join(b.th, NULL);
	CHECK(b.ret == -EINTR && !a.over);
	kill_job(&a), pthread_join(a.th, NULL);
	TOOK(t, 200);
	CHECK(a.ret == -EINTR);
	until("CANCEL", saw_cancels, gone);
	CHECK(calls[ncalls - 1].cancelled);
	app_reply(&calls[ncalls - 1]);		/* too late */

	app_stop = 1;				/* the socket fills up in the middle of a stream */
	go(&c), nap(50);
	CHECK(!c.over);
	kill_job(&c), nap(20);
	app_stop = 0;				/* that message it finishes, and no other */
	t = ms();
	pthread_join(c.th, NULL);
	TOOK(t, 1000);
	CHECK(c.ret == -EINTR);
	until("CANCEL", saw_cancels, gone + 1);
	CHECK(calls[ncalls - 1].cancelled && calls[ncalls - 1].have < 8 << 20);
	mode = ANSWER;
	CHECK(op4(&d, 3, 0, GFMEDIA_GET, 1, 4096, 5, 0) == 0 && P(&d, 0)[32 + 4] == GFMEDIA_GET);
	CHECK(!busy());
	gone = n_close + 1;
	dclose(&d);				/* what is left of the process */
	until("CLOSE", saw_closes, gone);
}
static void t_silent(void)
{
	struct dec d;
	u64 t;

	CHECK(media(&d) == 0);
	mode = SILENT;
	unsigned before = n_call, gone = n_cancel;
	for (int i = 0; i < 3; i++) {
		int o = i == 1 ? GFMEDIA_GET : GFMEDIA_DECODE;
		t = ms();
		CHECK(op4(&d, 2, 3, o, 1, 4096, 1000, 0) == 0 && none(&d, 2, 3, o, 1000));
		CHECK(ms() - t >= HZ * 5 / 2), TOOK(t, HZ * 15);
	}
	until("CANCEL", saw_cancels, gone + 3);
	CHECK(n_call == before + 3);
	t = ms();
	for (int i = 0; i < 100; i++) CHECK(op4(&d, 2, 3, GFMEDIA_GET, 1, 4096, 5, 0) == 0 && none(&d, 2, 3, GFMEDIA_GET, 0));
	TOOK(t, 200);
	CHECK(n_call == before + 3);
	mode = ANSWER;
	CHECK(op4(&d, 2, 4, GFMEDIA_GET, 1, 4096, 5, 0) == 0 && P(&d, 4)[32 + 4] == GFMEDIA_GET);	/* the others are not concerned */
	CHECK(op4(&d, 2, 3, GFMEDIA_GET, 1, 4096, 5, 0) == 0 && none(&d, 2, 3, GFMEDIA_GET, 0));
	CHECK(op4(&d, 2, 3, GFMEDIA_INIT, 200, 2, 2, 0) == 0 && P(&d, 3)[32 + 5] == 3);		/* a new one asks again */
	CHECK(op4(&d, 2, 3, GFMEDIA_GET, 1, 4096, 5, 0) == 0 && P(&d, 3)[32 + 4] == GFMEDIA_GET);
	dclose(&d);
}
static void t_busy(void)
{
	struct dec d[6];
	struct job j[6] = { 0 };
	unsigned want = n_whole + 4, over = 0;

	mode = SILENT;
	for (int i = 0; i < 6; i++) {
		CHECK(media(&d[i]) == 0);
		j[i].d = &d[i], j[i].codec = 2, j[i].op = GFMEDIA_DECODE, j[i].size = 16 << 20;
		go(&j[i]);
	}
	until("four streams", saw_whole, want);
	CHECK(busy() == 64 << 20 && n_whole == want);
	mode = ANSWER;
	for (int i = 0; i < 6; i++) pthread_join(j[i].th, NULL), over += j[i].ret == 0;
	CHECK(over == 6 && !busy());
	for (int i = 0; i < 6; i++) dclose(&d[i]);
	for (unsigned i = 0; i < ncalls; i++) calls[i].open = false;
}
static void t_files(void)
{
	struct dec d[9], x;
	struct job j = { .d = &x, .codec = 2, .slot = 9, .op = GFMEDIA_GET };

	for (int i = 0; i < 8; i++) CHECK(media(&d[i]) == 0);
	CHECK(media(&d[8]) == -EBUSY);
	dclose(&d[3]);
	CHECK(ping(&d[8], d[8].off, 1) == 0 && atomic_read(&gf_media_files) == 8);
	for (int i = 0; i < 9; i++) if (i != 3) dclose(&d[i]);
	CHECK(atomic_read(&gf_media_files) == 0);

	/* given back while the App works for it: nothing is written to anybody else */
	CHECK(media(&x) == 0);
	app_slow = 30;
	unsigned want = n_call + 1;
	go(&j), until("CALL", saw_calls, want);
	u64 o = x.off;
	CHECK(!gfas_ioctl(&x.f, GOLDFISH_ADDRESS_SPACE_IOCTL_DEALLOCATE_BLOCK, (unsigned long)&o));
	pthread_join(j.th, NULL);
	app_slow = 0;
	CHECK(j.ret == 0 && op4(&x, 2, 0, GFMEDIA_GET, 1, 4096, 777, 0) == 0);	/* the picture has nowhere to go */
	dclose(&x);
}
static void t_gone(void)
{
	struct dec d;
	struct job j[3] = { { .codec = 2, .op = GFMEDIA_GET }, { .codec = 1, .slot = 1, .op = GFMEDIA_GET }, { .codec = 3, .slot = 2, .op = GFMEDIA_DECODE, .size = 99 } };
	unsigned want = n_call + 3;
	u64 t;

	CHECK(media(&d) == 0);
	mode = SILENT;
	for (int i = 0; i < 3; i++) j[i].d = &d, go(&j[i]);
	until("CALL", saw_calls, want);
	t = ms();
	shutdown(app_fd, SHUT_RDWR);
	for (int i = 0; i < 3; i++) pthread_join(j[i].th, NULL), CHECK(j[i].ret == 0 && none(&d, j[i].codec, j[i].slot, j[i].op, 99));
	TOOK(t, 200);
	t = ms();
	for (int i = 0; i < 100; i++) CHECK(op4(&d, 3, 0, GFMEDIA_DECODE, 1, 4096, 50, 0) == 0 && none(&d, 3, 0, GFMEDIA_DECODE, 50));
	TOOK(t, 200);
	dclose(&d);
	CHECK(media(&d) == -EIO);
	dclose(&d);
}

int main(void)
{
	pthread_t a, b, c;
	int sv[2];

	setvbuf(stdout, NULL, _IONBF, 0);
	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv)) return 2;
	gf_fd = sv[0], app_fd = sv[1];
	fcntl(gf_fd, F_SETFL, O_NONBLOCK);
	INIT_LIST_HEAD(&the_pipe.rxq);
	pthread_create(&a, NULL, irqs, NULL), pthread_create(&b, NULL, gfpiped, NULL), pthread_create(&c, NULL, app, NULL);
	struct { const char *n; void (*f)(void); } t[] = { { "quiet", t_quiet }, { "calls", t_calls }, { "nonsense", t_nonsense }, { "lies", t_lies },
		{ "many", t_many }, { "killed", t_killed }, { "silent", t_silent }, { "busy", t_busy }, { "files", t_files }, { "gone", t_gone } };
	for (unsigned i = 0; i < ARRAY_SIZE(t); i++) {
		u64 t0 = ms();
		t[i].f();
		printf("%s %s %llu ms\n", fails ? "FAIL" : "ok  ", t[i].n, (unsigned long long)(ms() - t0));
		if (fails) return 1;
	}
	pthread_join(b, NULL), pthread_join(c, NULL), pthread_join(a, NULL);
	gf_media_stats(NULL);
	CHECK(gf_as_all.next == &gf_as_all && gf_media_reqs.next == &gf_media_reqs && !busy());
	return !!fails;
}
