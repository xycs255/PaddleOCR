// The whole of arch/um/drivers/ubd_kern.c, unchanged, with its real I/O thread, pipe and host calls, under made-up
// requests: against a model of the disk's contents, with host calls cut short and failing, and on files that try to look
// like something else. What the encrypted disk leaves in its file is decrypted by OpenSSL.
//
// ubd_test <dir>                                  the tests, files in <dir>
// ubd_test --trace <flags> <dir>                  a fixed load on a disk with these flags, and every host call it makes, on
//                                                 stdout. Built from the source before our patches as well (-DOLD)
// ubd_test --serve <kernel command line...>       as linux_main() and the initcalls do it: key, disks, some I/O, then a
//                                                 clone like a co-hosted guest process. For keyframe.py
#include "kshim.h"
#include "ubd_kern.c"
#include <openssl/evp.h>
#include <sched.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>

int irq_fd = -1, flush_irq_fd = -1;
irqreturn_t (*irq_handler)(int, void *), (*flush_irq_handler)(int, void *);
extern int klog_on;
#ifdef OLD
#define ubd_crypt_boot(c, v) (void)(v)
#endif

static int bad, checks;
#define OK(c, ...) do { checks++; if (!(c)) { if (bad++ < 12) { printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } if (getenv("FIRST")) { fflush(stdout); _exit(1); } } } while (0)
static uint64_t seed;
static uint64_t rnd(void) { seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17; return seed; }
static void fill(void *p, size_t n) { for (uint8_t *b = p; n--; ) *b++ = rnd() >> 24; }
#define MB (1024 * 1024)

static uint8_t KEY[64];

static void ossl(uint8_t *d, const uint8_t *s, uint64_t unit, int dec)	// one unit, after the format's rules
{
	static EVP_CIPHER_CTX *c;
	uint8_t iv[16] = { 0 };
	int o;
	if (!c) c = EVP_CIPHER_CTX_new();
	memcpy(iv, &unit, 8);
	if (!EVP_CipherInit_ex(c, EVP_aes_256_xts(), 0, KEY, iv, !dec) || !EVP_CipherUpdate(c, d, &o, s, 4096)) abort();
	for (int i = 0; dec && i < 8; i++) {
		int z = 1;
		for (int j = 0; j < 512; j++) z &= !s[i * 512 + j];
		if (z) memset(d + i * 512, 0, 512);
	}
}
static void frame(uint8_t f[96])
{
	uint8_t z[4096] = { 0 }, e[4096];
	ossl(e, z, ~0ull, 0);
	memcpy(f, "VMUBDK1\n\x60\0\0\0\0\0\0\0", 16); memcpy(f + 16, KEY, 64); memcpy(f + 80, e, 16);
}

// ---- disks
static struct gendisk *attach(const char *fmt, ...)
{
	char *s, *err = NULL;
	va_list a;
	int n = -1;
	va_start(a, fmt); if (vasprintf(&s, fmt, a) < 0) abort(); va_end(a);
	if (ubd_setup_common(s, &n, &err) || n < 0) { if (klog_on) printf("setup: %s\n", err); return NULL; }
	if (ubd_add(n, &err)) { if (klog_on) printf("add: %s\n", err); ubd_devs[n].file = NULL; return NULL; }
	return ubd_devs[n].disk;
}
static void detach(struct gendisk *d)
{
	char *err;
	if (ubd_remove(d->first_minor >> UBD_SHIFT, &err)) abort();
}
static void submit(struct gendisk *d, struct request *r)
{
	struct blk_mq_hw_ctx h = { d->q };
	struct blk_mq_queue_data q = { r };
	int s;
	r->q = d->q; r->done = 0; r->status = -1;
	r->bytes = r->bytes ? r->bytes : 0;
	if (r->nr) { r->bytes = 0; for (int i = 0; i < r->nr; i++) r->bytes += r->bv[i].bv_len; }
	s = ubd_queue_rq(&h, &q);
	if (s) { printf("queue_rq: %d\n", s); abort(); }
}
static void wait_for(struct request *r)
{
	for (int i = 0; !*(volatile int *)&r->done; i++) {
		struct pollfd p[2] = { { irq_fd, POLLIN }, { flush_irq_fd, POLLIN } };
		poll(p, 2, 1000); irq_handler(0, NULL); if (flush_irq_handler) flush_irq_handler(0, NULL);
		if (i > 20000) { printf("FAIL: a request never came back\n"); exit(1); }
	}
	OK(r->done == 1, "a request came back %d times", r->done);
}
static int one(struct gendisk *d, int op, uint64_t off, void *p, unsigned len)	// in whole pages where it can be
{
	struct request r = { .op = op, .pos = off / 512 };
	if (p) for (; len; r.nr++) { unsigned n = len < 4096 ? len : 4096; r.bv[r.nr] = (struct bio_vec){ p, n }; p = (char *)p + n; len -= n; }
	else r.bytes = len;
	submit(d, &r); wait_for(&r);
	return r.status;
}
static uint8_t *slurp(const char *path, size_t *n)
{
	struct stat st; int fd = open(path, O_RDONLY, 0);
	if (fd < 0 || fstat(fd, &st)) abort();
	uint8_t *b = calloc(1, st.st_size + 4096);
	size_t l = 0; ssize_t k;
	while ((k = read(fd, b + l, st.st_size - l)) > 0) l += k;
	close(fd); *n = st.st_size; return b;
}
static void make_file(const char *path, size_t size) { unlink(path); int fd = open(path, O_RDWR | O_CREAT, 0600); if (fd < 0 || ftruncate(fd, size)) abort(); close(fd); }

// ---- a load, and a model of what the disk has to hold
enum { ARENA = 512 };
static uint8_t *arena;		// pages for the requests, each segment in a page of its own
struct flight { struct request r; uint8_t *want; size_t len; };
static void check_file(const char *path, const uint8_t *model, size_t size, int crypt)
{
	size_t n; uint8_t *f = slurp(path, &n), u[4096]; int wrong = 0, open_ = 0;
	OK(n >= size, "the file has %zu bytes", n);
	for (size_t o = 0; o < size; o += 4096) {
		if (crypt) ossl(u, f + o, o / 4096, 1);
		wrong += !!memcmp(crypt ? u : f + o, model + o, 4096);
		for (int i = 0; crypt && i < 8; i++) { int z = 1; for (int j = 0; j < 512; j++) z &= !model[o + i * 512 + j]; open_ += !z && !memcmp(f + o + i * 512, model + o + i * 512, 512); }
	}
	OK(!wrong, "%d of %zu blocks of the file are wrong", wrong, size / 4096);
	OK(!open_, "%d sectors are in the file as they are", open_);
	free(f);
}
static void make_request(struct flight *f, uint8_t **page, uint8_t *model, size_t size, int max_segs)
{
	struct request *r = &f->r;
	int k = rnd() % 20, whole = rnd() % 3;
	memset(r, 0, sizeof(*r)); f->want = NULL;
	r->op = k < 9 ? REQ_OP_WRITE : k < 17 ? REQ_OP_READ : k == 17 ? REQ_OP_DISCARD : k == 18 ? REQ_OP_WRITE_ZEROES : REQ_OP_FLUSH;
	if (r->op == REQ_OP_FLUSH) return;
	r->pos = rnd() % (size / 512);
	if (!whole) r->pos &= ~7ull;
	size_t room = size - r->pos * 512;
	if (r->op == REQ_OP_DISCARD || r->op == REQ_OP_WRITE_ZEROES) {
		r->bytes = (1 + rnd() % 64) * 512; if (r->bytes > room) r->bytes = room;
		memset(model + r->pos * 512, 0, r->bytes); return;
	}
	int segs = rnd() % 4 ? 1 + rnd() % 8 : max_segs;
	for (f->len = 0; r->nr < segs && f->len < room; r->nr++) {
		unsigned at = whole ? rnd() % 8 * 512 : 0, l = whole ? (1 + rnd() % (8 - at / 512)) * 512 : 4096;
		if (l > room - f->len) l = room - f->len;
		uint8_t *p = *page + at; *page += 4096;
		if (r->op == REQ_OP_WRITE) { if (rnd() % 8) fill(p, l); else memset(p, 0, l); memcpy(model + r->pos * 512 + f->len, p, l); }
		else memset(p, 0x5a, l);
		r->bv[r->nr] = (struct bio_vec){ (char *)p, l }; f->len += l;
	}
	f->want = malloc(f->len); memcpy(f->want, model + r->pos * 512, f->len);
}
static void check_request(struct flight *f, int nr)
{
	size_t o = 0; int same = 1;
	OK(f->r.status == BLK_STS_OK, "request %d (op %d): status %d", nr, f->r.op, f->r.status);
	for (int i = 0; f->want && i < f->r.nr; o += f->r.bv[i].bv_len, i++) same &= !memcmp(f->r.bv[i].p, f->want + o, f->r.bv[i].bv_len);
	OK(same, f->r.op == REQ_OP_READ ? "request %d read something else" : "request %d: writing changed the data in memory", nr);
	free(f->want);
}
static uint8_t *load(struct gendisk *d, size_t size, int rounds, int cuts)
{
	static struct flight f[8];
	uint8_t *model = calloc(1, size);
	for (int r = 0; r < rounds; r++) {
		uint8_t *page = arena; int n = 1 + rnd() % 8;
		if (cuts && rnd() % 2) plan_rw = (struct host_plan){ .cut = 1 + rnd() % (rnd() % 2 ? 6000 : 200000), .eintr = rnd() % 3 };
		for (int i = 0; i < n; i++) { make_request(&f[i], &page, model, size, 64); submit(d, &f[i].r); }
		for (int i = 0; i < n; i++) wait_for(&f[i].r);
		for (int i = 0; i < n; i++) check_request(&f[i], r * 8 + i);
		plan_rw = (struct host_plan){ 0 };
	}
	return model;
}

static void limits(const char *how, struct gendisk *d)
{
	struct queue_limits *l = &d->q->lim;
	printf("%s: cap %llu ro %d segs %u boundary %lx hw %u pbs %u lbs %u discard %u zeroes %u features %lx\n", how, (unsigned long long)d->cap, d->ro, l->max_segments,
	       l->seg_boundary_mask, l->max_hw_sectors, l->physical_block_size, l->logical_block_size, l->max_hw_discard_sectors, l->max_write_zeroes_sectors, l->features);
}

static void start(void) { if (ubd_driver_init() || irq_fd < 0 || !(irq_req_buffer = malloc(64 * sizeof(void *))) || !(io_req_buffer = malloc(64 * sizeof(void *)))) abort(); }

static int trace(const char *flags, const char *dir)
{
	char a[300], b[300];
	struct gendisk *d;
	uint8_t *m;
	klog_on = 1; setvbuf(stdout, NULL, _IOFBF, 1 << 20); host_log = stdout;
	snprintf(a, sizeof(a), "%s/trace.img", dir); snprintf(b, sizeof(b), "%s/trace.back", dir);
	int cow = !strcmp(flags, "cow");
	unlink(a); make_file(b, MB); if (!cow) make_file(a, MB + 100);
	if (chdir(dir)) return 2;
#ifndef OLD
	ubd_flush = false;	// ubd.flush=0 is how it was; FLUSH itself: ../ubdqueue
#endif
	seed = 99; start();
	d = cow ? attach("5=trace.img,trace.back") : attach("5%s=trace.img,,number", flags);
	if (!d) { printf("no disk\n"); return 1; }
	limits(flags, d);
	if (strchr(flags, 'r')) { for (int i = 0; i < 40; i++) { memset(arena, 1, 65536); printf("read: %d %02x\n", one(d, REQ_OP_READ, i * 512, arena, 65536), arena[7]); } }
	else if (cow) {		// requests of at most 32 KB there
		m = calloc(1, MB);
		for (int i = 0; i < 300; i++) { struct flight f; uint8_t *p = arena; do { p = arena; make_request(&f, &p, m, MB, 8); if (f.len <= 32768 || !f.want) break; free(f.want); memset(&f, 0, sizeof(f)); } while (1);
			if (f.r.op == REQ_OP_DISCARD || f.r.op == REQ_OP_WRITE_ZEROES) continue;
			submit(d, &f.r); wait_for(&f.r); printf("op %d status %d\n", f.r.op, f.r.status); }
	} else load(d, MB, 150, 0);
	plan_rw = (struct host_plan){ .err = ENOSPC }; printf("ENOSPC: %d\n", one(d, REQ_OP_WRITE, 4096, arena, 8192));
	plan_rw = (struct host_plan){ .err = EIO, .skip = 1 }; printf("EIO: %d\n", one(d, REQ_OP_READ, 4096, arena, 8192));
	plan_rw = (struct host_plan){ 0 };
	plan_falloc = (struct host_plan){ .err = EOPNOTSUPP }; printf("no fallocate: %d", one(d, REQ_OP_WRITE_ZEROES, 0, NULL, 4096)); printf(" %d off\n", d->q->no_zeroes);
	plan_falloc = (struct host_plan){ 0 };
	detach(d);
	host_log = NULL; fflush(stdout);
	return bad != 0;
}

#ifndef OLD
// block/blk-merge.c's own arithmetic, cut out of it
#define REQ_ATOMIC 0
struct bio { unsigned int bi_opf; struct { u64 bi_sector; } bi_iter; };
struct split_limits { unsigned int physical_block_size, logical_block_size, max_sectors, max_write_zeroes_sectors, atomic_write_max_sectors; };
#define bio_op(b) REQ_OP_WRITE
#define blk_boundary_sectors(l, a) 0
#define blk_boundary_sectors_left(a, b) 0
#ifndef min
#define min(a, b) ((a) < (b) ? (a) : (b))
#endif
#define queue_limits split_limits
#include "split.inc"
#undef queue_limits
static struct split_limits split_limits(struct gendisk *d)
{
	struct queue_limits *l = &d->q->lim;
	return (struct split_limits){ .physical_block_size = l->physical_block_size ? l->physical_block_size : 512, .logical_block_size = 512,
		.max_sectors = l->max_hw_sectors ? l->max_hw_sectors : 255 };
}

static char dir[200], path[300], other[300];
static pid_t io_tid;
static char *alt_lo, *io_sp;
static size_t alt_len;
static int taps;
static void seen(int write, const char *p, size_t n)
{
	stack_t ss;
	io_sp = __builtin_frame_address(0);		// where its stack really is
	io_tid = syscall(SYS_gettid);
	if (!sigaltstack(NULL, &ss) && !(ss.ss_flags & SS_DISABLE)) { alt_lo = ss.ss_sp; alt_len = ss.ss_size; }
}
static void tap(int sig) { char *here = __builtin_frame_address(0); if (syscall(SYS_gettid) == io_tid && here >= alt_lo && here < alt_lo + alt_len) __atomic_add_fetch(&taps, 1, __ATOMIC_RELAXED); }

static void t_model(void)
{
	static const struct { const char *flags; int crypt, cuts, rounds; } t[] = { { "", 0, 0, 200 }, { "d", 0, 0, 200 }, { "dm", 0, 0, 300 }, { "dm", 0, 1, 500 }, { "m", 0, 1, 100 },
		{ "de", 1, 0, 300 }, { "de", 1, 1, 500 }, { "e", 1, 1, 100 }, { "sme", 1, 1, 100 } };
	for (unsigned i = 0; i < sizeof(t) / sizeof(*t); i++) {
		make_file(path, 4 * MB);
		struct gendisk *d = attach("5%s=%s", t[i].flags, path);
		OK(d && d->cap == 4 * MB / 512, "no disk with '%s'", t[i].flags); if (!d) continue;
		seed = 1000 + i;
		uint8_t *m = load(d, 4 * MB, t[i].rounds, t[i].cuts);
		check_file(path, m, 4 * MB, t[i].crypt);
		// and once more from the front, as after a new start
		detach(d); d = attach("5%s=%s", t[i].flags, path);
		int wrong = 0;
		for (size_t o = 0; o < 4 * MB; o += 256 * 1024) { memset(arena, 1, 256 * 1024); wrong += one(d, REQ_OP_READ, o, arena, 256 * 1024) || memcmp(arena, m + o, 256 * 1024); }
		OK(!wrong, "'%s': %d large reads are wrong", t[i].flags, wrong);
		detach(d); free(m);
	}
	printf("loads against a model: 9 disks, with and without host calls cut short\n");
}

// the same requests, one disk with 'm', one without: the same file
static void t_same(void)
{
	size_t n, k;
	uint8_t *a, *b;
	for (int i = 0; i < 2; i++) {
		make_file(i ? other : path, 2 * MB); struct gendisk *d = attach("5%s=%s", i ? "dm" : "d", i ? other : path);
		seed = 4242; int c0 = host_calls; free(load(d, 2 * MB, 200, 0)); printf("%s: %d reads and writes of the host for the same load\n", i ? "merged" : "as before", host_calls - c0); detach(d);
	}
	a = slurp(path, &n); b = slurp(other, &k); OK(n == k && !memcmp(a, b, n), "merged and not merged differ"); free(a); free(b);
}

static void t_cuts(void)
{
	static const char *how[] = { "dm", "de" };
	for (int h = 0; h < 2; h++) {
		uint8_t want[6144], pad[8192];
		make_file(path, 65536); struct gendisk *d = attach("5%s=%s", how[h], path);
		uint64_t off = 4096 + 1536;		// over a unit's border, starting inside one
		seed = 7;
		for (int cut = 1; cut < 6144; cut += cut % 512 > 2 && cut % 512 < 509 ? 3 : 1) for (int w = 0; w < 2; w++) {
			struct request r = { .op = w ? REQ_OP_WRITE : REQ_OP_READ, .pos = off / 512, .nr = 3, .bv = { { (char *)arena + 512, 2048 }, { (char *)arena + 4096, 3072 }, { (char *)arena + 8192 + 1024, 1024 } } };
			if (w) { fill(want, sizeof(want)); memcpy(r.bv[0].p, want, 2048); memcpy(r.bv[1].p, want + 2048, 3072); memcpy(r.bv[2].p, want + 5120, 1024); }
			else if (cut == 1) continue;
			else memset(arena, 0, 3 * 4096);
			plan_rw = (struct host_plan){ .cut = cut, .once = 1 };
			int c0 = host_calls; submit(d, &r); wait_for(&r); plan_rw = (struct host_plan){ 0 };
			OK(!r.status && host_calls == c0 + 2, "cut at %d: status %d, %d calls", cut, r.status, host_calls - c0);
			OK(!memcmp(r.bv[0].p, want, 2048) && !memcmp(r.bv[1].p, want + 2048, 3072) && !memcmp(r.bv[2].p, want + 5120, 1024), "'%s' %s cut at byte %d", how[h], w ? "write" : "read", cut);
			if (w) { memset(pad, 0, 8192); one(d, REQ_OP_READ, off, pad, 6144); OK(!memcmp(pad, want, 6144), "'%s' after a write cut at %d", how[h], cut); }
		}
		// one byte at a time
		plan_rw = (struct host_plan){ .cut = 1 }; memset(pad, 0, 8192); OK(!one(d, REQ_OP_READ, off, pad, 2048) && !memcmp(pad, want, 2048), "byte by byte"); plan_rw = (struct host_plan){ 0 };
		detach(d);
	}
	printf("host calls cut short at every place\n");
}

static void t_end(void)			// a file whose last sector is not whole: what is behind it is zero
{
	make_file(path, 4096 + 700); int fd = open(path, O_RDWR, 0); memset(arena, 7, 8192); if (pwrite(fd, arena, 4096 + 700, 0) < 0) abort();
	struct gendisk *d = attach("5dm=%s", path);
	OK(d && d->cap == 10, "size %d", d ? (int)d->cap : -1);
	memset(arena, 1, 8192); OK(!one(d, REQ_OP_READ, 4096, arena, 1024), "reading the end");
	int z = 1; for (int i = 0; i < 1024; i++) z &= arena[i] == (i < 700 ? 7 : 0); OK(z, "the end of the file");
	detach(d);
	OK(!attach("5de=%s", path), "an encrypted disk with a part of a sector");
	if (ftruncate(fd, 5120)) abort(); close(fd);
	d = attach("5de=%s", path); OK(d, "whole sectors, no whole unit"); fill(arena, 1024); memcpy(arena + 4096, arena, 1024);
	OK(!one(d, REQ_OP_WRITE, 4096, arena, 1024) && !one(d, REQ_OP_READ, 4096, arena, 1024) && !memcmp(arena, arena + 4096, 1024), "a unit that is not whole");
	truncate(path, 4096); memset(arena, 1, 1024); OK(!one(d, REQ_OP_READ, 4096, arena, 1024) && !arena[0] && !arena[1023], "a file that became shorter"); detach(d);
}

static void t_errors(void)
{
	static const char *how[] = { "dm", "de" };
	static const struct { int err, status; } e[] = { { ENOSPC, BLK_STS_NOSPC }, { EIO, BLK_STS_IOERR }, { EFAULT, BLK_STS_IOERR }, { EOPNOTSUPP, BLK_STS_NOTSUPP } };
	for (int h = 0; h < 2; h++) {
		make_file(path, 65536); struct gendisk *d = attach("5%s=%s", how[h], path);
		for (int i = 0; i < 4; i++) for (int w = 0; w < 2; w++) for (int late = 0; late < 2; late++) {
			plan_rw = (struct host_plan){ .err = e[i].err, .skip = late, .cut = late ? 1000 : 0 };
			int s = one(d, w ? REQ_OP_WRITE : REQ_OP_READ, 0, arena, 16384); plan_rw = (struct host_plan){ 0 };
			OK(s == e[i].status, "'%s' errno %d, %s, %s: status %d", how[h], e[i].err, w ? "write" : "read", late ? "after a part" : "at once", s);
		}
		plan_rw = (struct host_plan){ .zero = 1 }; OK(one(d, REQ_OP_WRITE, 0, arena, 4096) == BLK_STS_IOERR, "a write that writes nothing"); plan_rw = (struct host_plan){ 0 };
		for (int i = 0; i < 4; i++) { plan_falloc = (struct host_plan){ .err = e[i].err }; OK(one(d, REQ_OP_DISCARD, 0, NULL, 4096) == e[i].status && one(d, REQ_OP_WRITE_ZEROES, 0, NULL, 4096) == e[i].status, "fallocate, errno %d", e[i].err); }
		plan_falloc = (struct host_plan){ .eintr = 3 }; OK(!one(d, REQ_OP_DISCARD, 0, NULL, 4096), "EINTR"); plan_falloc = (struct host_plan){ 0 };
		OK(d->q->no_discard == 1 && d->q->no_zeroes == 1, "the block layer is told once each: %d %d", d->q->no_discard, d->q->no_zeroes);
		OK(!one(d, REQ_OP_FLUSH, 0, NULL, 0), "FLUSH"); detach(d);
	}
	printf("errors reach the guest as the right status\n");
}

static void t_limits(void)
{
	static const char *how[] = { "d", "dm", "de" };
	for (int h = 0; h < 3; h++) {
		make_file(path, 4 * MB); struct gendisk *d = attach("5%s=%s", how[h], path);
		struct queue_limits *l = &d->q->lim; struct split_limits sl = split_limits(d);
		OK(l->max_segments == 64 && l->seg_boundary_mask == 4095 && l->max_hw_discard_sectors == 64 && l->max_write_zeroes_sectors == 64 && l->features == BLK_FEAT_WRITE_CACHE && !l->logical_block_size, "limits every disk has");
		if (!h) OK(!l->physical_block_size && !l->max_hw_sectors, "a disk without 'm' has its old limits");
		else OK(l->physical_block_size == 4096 && l->max_hw_sectors == 512, "limits with '%s'", how[h]);
		int odd = 0; seed = 5;
		uint8_t *big = malloc(MB), *back = malloc(MB); fill(big, MB);
		// 1 MB from the page cache, split as the block layer does it
		for (int from = 0; from < 16; from += 8) for (size_t o = 0; o < MB; ) {
			struct bio b = { .bi_iter = { from + o / 512 } }; size_t n = get_max_io_size(&b, &sl) * 512;
			if (n > MB - o) n = MB - o;
			odd += (from * 512 + o + n) % 4096 != 0;
			OK(n <= 256 * 1024, "a request of %zu", n);
			OK(!one(d, REQ_OP_WRITE, from * 512 + o, big + o, n), "write"); o += n;
		}
		OK(h ? !odd : odd, "'%s': %d requests end inside a page", how[h], odd);
		// the old pieces, 127.5 KB and 0.5 KB, have to work as well
		for (size_t o = 0, i = 0; o < MB; i++) { size_t n = i % 2 ? 512 : 255 * 512; OK(!one(d, REQ_OP_WRITE, 2 * MB + o, big + o, n), "write"); o += n; }
		for (int b = 0; b < 2; b++) { for (size_t o = 0; o < MB; o += 128 * 1024) one(d, REQ_OP_READ, (b ? 2 * MB : 4096) + o, back + o, 128 * 1024); OK(!memcmp(big, back, MB), "'%s': read back", how[h]); }
		free(big); free(back); detach(d);
	}
	printf("queue limits, and requests as the block layer splits them\n");
}

static void t_iov(void)			// ubd_crypt_rw_iov() with what the block layer never sends today
{
	int fd = (make_file(path, MB), open(path, O_RDWR, 0));
	uint8_t *a = malloc(MB), *b = malloc(MB); struct iovec v[64];
	seed = 11; fill(a, MB);
	for (int i = 0; i < 64; i++) v[i] = (struct iovec){ a + i * 12288, 12288 };
	OK(!ubd_crypt_rw_iov(fd, v, 64, 8192, 1), "768 KB, more than the bounce buffer");
	for (int i = 0; i < 64; i++) v[i].iov_base = b + i * 12288;
	OK(!ubd_crypt_rw_iov(fd, v, 64, 8192, 0) && !memcmp(a, b, 64 * 12288), "768 KB back");
	for (int t = 0; t < 200; t++) {		// pieces of any length that are whole sectors only together
		int n = 0; size_t l = 0, off = rnd() % 100 * 512;
		memset(b, 0, MB); fill(a, 70000);
		for (; n < 20; n++) { size_t k = rnd() % 3000; if (!(rnd() % 5)) k = 0; v[n] = (struct iovec){ a + l, k }; l += k; }
		size_t k = (512 - l % 512) % 512; v[n++] = (struct iovec){ a + l, k }; l += k;
		OK(!ubd_crypt_rw_iov(fd, v, n, off, 1), "odd pieces, writing");
		struct iovec one_ = { b, l }; OK(!ubd_crypt_rw_iov(fd, &one_, 1, off, 0) && !memcmp(a, b, l), "odd pieces, written right");
		memset(b, 0, MB); for (int i = 0; i < n; i++) v[i].iov_base = b + ((uint8_t *)v[i].iov_base - a);
		OK(!ubd_crypt_rw_iov(fd, v, n, off, 0) && !memcmp(a, b, l), "odd pieces, reading");
	}
	v[0] = (struct iovec){ a, 100 }; OK(ubd_crypt_rw_iov(fd, v, 1, 0, 1) == -EIO && ubd_crypt_rw_iov(fd, v, 1, 0, 0) == -EIO, "a part of a sector");
	v[0].iov_len = 512; OK(ubd_crypt_rw_iov(fd, v, 1, 100, 1) == -EIO, "a place inside a sector");
	OK(ubd_rw_iov(fd, v, 65, 0, 0) == -EINVAL && ubd_rw_iov(fd, v, 0, 0, 0) == 0, "too many pieces, none");
	OK(ubd_crypt_count[0].bytes && ubd_crypt_count[1].bytes && ubd_crypt_count[0].ns && ubd_crypt_count[1].ns && ubd_crypt_count[0].runs, "the counters");
	close(fd); free(a); free(b);
}

static void t_cow(void)
{
	char cow[300], secret_[300]; size_t n;
	snprintf(cow, sizeof(cow), "%s/userdata.img", dir); snprintf(secret_, sizeof(secret_), "%s/other-file", dir);
	unlink(cow); make_file(secret_, MB); int fd = open(secret_, O_RDWR, 0); seed = 3; fill(arena, 4096); if (pwrite(fd, arena, 4096, 0) < 0) abort(); close(fd);
	struct gendisk *d = attach("4=%s,%s", cow, secret_); OK(d, "UML makes the COW file itself"); detach(d);
	uint8_t *f = slurp(cow, &n); OK(n != MB && !memcmp(f, "OOOM", 4), "it begins with a COW header"); int had = host_opened(secret_);
	// the header is a good one: without 'd' it is believed, and the other file is what the guest reads
	d = attach("5=%s", cow); OK(d && d->cap == MB / 512 && host_opened(secret_) == had + 1, "without 'd'");
	one(d, REQ_OP_READ, 0, arena + 8192, 4096); OK(!memcmp(arena, arena + 8192, 4096), "without 'd' the other file is read"); detach(d); had = host_opened(secret_);
	static const char *how[] = { "d", "rd", "m", "dm", "de", "e", "rde" };
	for (int i = 0; i < 7; i++) {
		d = attach("5%s=%s", how[i], cow);
		if (n % 512 && strchr(how[i], 'e')) { OK(!d, "part of a sector"); if (truncate(cow, n = (n + 511) / 512 * 512)) abort(); d = attach("5%s=%s", how[i], cow); }
		OK(d && d->cap == (n + 511) / 512, "'%s': size %d instead of the file's own %zu", how[i], d ? (int)d->cap : -1, n / 512);
		if (!d) continue;
		OK(d->ro == !!strchr(how[i], 'r'), "read-only"); OK(!one(d, REQ_OP_READ, 0, arena + 8192, 4096), "reading");
		if (!strchr(how[i], 'e')) OK(!memcmp(arena + 8192, f, 4096), "'%s': the header is data", how[i]);
		OK(host_opened(secret_) == had, "'%s' opened the other file", how[i]);
		detach(d);
	}
	OK(!attach("5de=%s,%s", cow, secret_) && !attach("5m=%s,%s", cow, secret_) && host_opened(secret_) == had, "'d', 'm', 'e' with a backing file");
	free(f); printf("a disk that begins with a COW header is only data with 'd', 'm' or 'e'\n");
}

static void t_sticky(void)		// a line with an error in it leaves nothing behind
{
	make_file(path, 65536);
	OK(!attach("5ex=%s", path) && !attach("5mz=%s", path), "a flag that does not exist");
	struct gendisk *d = attach("5=%s", path); OK(!d->q->lim.max_hw_sectors && !d->q->lim.physical_block_size, "limits of 'm' left over"); memset(arena, 0x77, 4096); one(d, REQ_OP_WRITE, 0, arena, 4096); detach(d);
	size_t n; uint8_t *f = slurp(path, &n); OK(f[0] == 0x77 && f[4095] == 0x77, "a plain disk stays plain"); free(f);
	d = attach("5de=%s", path); one(d, REQ_OP_READ, 0, arena, 4096); OK(arena[0] != 0x77 || arena[1] != 0x77, "an encrypted one never shows plain data"); detach(d);
	d = attach("e=%s", path); OK(d && !d->q->lim.max_hw_sectors && d->first_minor == 4 << UBD_SHIFT, "ubde= is disk 4 and not encrypted"); if (d) detach(d);
}

static int readable(const char *p, int fd[2]) { char c; int r = write(fd[1], p, 1) == 1; if (r && read(fd[0], &c, 1) != 1) abort(); return r; }
static volatile int hammer_on;
static int copies, copies_bad;
static void *hammer(void *unused)
{
	void *base; unsigned long size; int fd[2]; if (pipe(fd)) abort();
	ubd_crypt_stack(&base, &size);
	while (hammer_on) {
		if (io_tid) for (int i = 0; i < 20; i++) syscall(SYS_tgkill, getpid(), io_tid, SIGUSR2);
		pid_t p = syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);	// like a borrower: no CLONE_VM
		if (!p) { int b = readable((char *)base + size - 64, fd) || readable((char *)base, fd) || readable((char *)base + size + 4096, fd) || readable((char *)base + size + 4096 + 70000, fd) || (alt_lo && readable(alt_lo + alt_len - 64, fd)) || (io_sp && readable(io_sp, fd));
			_exit(b ? 1 : readable((char *)&copies, fd) ? 0 : 2); }
		int st; waitpid(p, &st, 0); copies++; copies_bad += st != 0;
	}
	return NULL;
}
static void t_private(void)
{
	void *base; unsigned long size; int fd[2]; if (pipe(fd)) abort();
	struct sigaction sa = { .sa_handler = tap, .sa_flags = SA_ONSTACK }; sigaction(SIGUSR2, &sa, NULL);
	OK(ubd_crypt_stack(&base, &size) && readable((char *)base + size + 4096, fd), "the key is there"); OK(!readable((char *)base - 1, fd) && !readable((char *)base + size, fd), "guard pages");
	host_seen = seen; make_file(path, 4 * MB); struct gendisk *d = attach("5de=%s", path); one(d, REQ_OP_READ, 0, arena, 4096);
	pthread_t t; hammer_on = 1; pthread_create(&t, NULL, hammer, NULL);
	seed = 77; uint8_t *m; int i = 0; do { detach(d); make_file(path, 4 * MB); d = attach("5de=%s", path); m = load(d, 4 * MB, 60, 1); check_file(path, m, 4 * MB, 1); free(m); } while (++i < 40 && (copies < 200 || taps < 200));
	hammer_on = 0; pthread_join(t, NULL); detach(d); host_seen = NULL;
	OK(io_sp && alt_lo, "where the I/O thread's stacks are");
	OK(copies >= 50 && !copies_bad, "%d of %d copies of the process have the key, the thread's stack or its signal stack", copies_bad, copies);
	OK(taps >= 50, "only %d signals on the thread's signal stack", taps);
	printf("%d copies of the process without the key's memory, and %d signals to the I/O thread, during a load\n", copies, taps);
}

// ---- --serve: the order of linux_main() and the initcalls
#include "checksetup.inc"
static int serve(int ac, char **av)
{
	char *err, left[4096]; int n;
	for (int i = 1; i < ac; i++) { int add = 1; uml_checksetup(av[i], &add); if (add) printf("guest sees %s\n", av[i]); }
	fflush(stdout);
	ubd_crypt_boot(ac, av);
	printf("guest started\n");
	start();
	for (int i = 1; i < ac; i++) if (!strncmp(av[i], "ubd", 3)) { n = -1; if (ubd_setup_common(av[i] + 3, &n, &err) || ubd_add(n, &err)) { printf("no disk: %s\n", err); continue; }
		struct gendisk *d = ubd_devs[n].disk; seed = 1; fill(arena, 65536); for (int j = 0; j < 20; j++) if (one(d, REQ_OP_WRITE, j * 65536, arena, 65536) || one(d, REQ_OP_READ, j * 65536, arena, 65536)) printf("I/O error\n"); printf("disk %d works\n", n); }
	host_seen = seen;
	fcntl(0, F_SETFL, O_NONBLOCK); n = read(0, left, sizeof(left)); printf("for the console: %.*s\n", n > 0 ? n : 0, left);
	pid_t me = getpid(), p = syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);
	if (!p) { prctl(PR_SET_PDEATHSIG, SIGKILL); if (getppid() != me) _exit(0); for (;;) pause(); }
	printf("copy %d\n", p); fflush(stdout);
	fcntl(0, F_SETFL, 0); while (read(0, left, 1) > 0) ;
	return 0;
}
#endif

int main(int ac, char **av)
{
	arena = mmap(NULL, ARENA * 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (ac == 4 && !strcmp(av[1], "--trace")) return trace(av[2], av[3]);
#ifndef OLD
	if (ac > 1 && !strcmp(av[1], "--serve")) return serve(ac - 1, av + 1);
	if (ac != 2) return 2;
	char *abs_ = realpath(av[1], NULL); if (!abs_) return 2;	// a COW header has whole paths
	snprintf(dir, sizeof(dir), "%s", abs_); snprintf(path, sizeof(path), "%s/disk.img", dir); snprintf(other, sizeof(other), "%s/disk2.img", dir);
	setvbuf(stdout, NULL, _IOLBF, 0);
	// no key yet: an encrypted disk must not come up, nor be opened at all
	make_file(path, 65536); int had = host_opened(path);
	OK(!attach("5de=%s", path) && !attach("5e=%s", path) && host_opened(path) == had, "an encrypted disk without a key");
	uint8_t f[96]; int p[2]; char *arg[] = { "linux", "ubd_key=stdin" };
	seed = 12345; fill(KEY, 64); frame(f); if (pipe(p) || write(p[1], f, 96) != 96) abort(); dup2(p[0], 0);
	{ int add = 1; uml_checksetup(arg[1], &add); OK(!add, "ubd_key= is on the guest's command line"); }
	ubd_crypt_boot(2, arg); OK(ubd_crypt_ready(), "no key");
	start();
	t_model(); t_same(); t_cuts(); t_end(); t_errors(); t_limits(); t_iov(); t_cow(); t_sticky(); t_private();
	unlink(path); unlink(other);
	printf("%d checks, %d wrong\n", checks, bad);
#endif
	return !!bad;
}
