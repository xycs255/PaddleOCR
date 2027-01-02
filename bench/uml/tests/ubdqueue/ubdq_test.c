// arch/um/drivers/ubd_kern.c as a whole, with its real threads and pipes, when things take long: the pipe is full (patch 0233), and FLUSH
// (patch 0235). The host's fdatasync(), sync_file_range(), reads and writes go through the wrappers below, which can hold one back,
// let it fail, and look at what is in the file at that moment.
//
// ubdq_test <dir>          files in <dir>
// ubdq_test <dir> off      with ubd.flush=0: nothing is done for a FLUSH, as ever
#include "kshim.h"
#include "ubd_kern.c"
#include <sys/syscall.h>
#include <dirent.h>
#include <pthread.h>
#include <stdarg.h>
#include <time.h>

int irq_fd = -1, flush_irq_fd = -1;
irqreturn_t (*irq_handler)(int, void *), (*flush_irq_handler)(int, void *);
static int bad, checks;
#define OK(c, ...) do { checks++; if (!(c)) { bad++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); fflush(stdout); _exit(1); } } while (0)
#define MB (1024 * 1024)

// ---- what it needs from the rest. The real encryption is ubdcrypt's; here it is an XOR, so that one can tell
int ubd_crypt_ready(void) { return 1; }
int ubd_crypt_stack(void **b, unsigned long *n) { return 0; }
void ubd_crypt_thread(void) { }
int ubd_crypt_rw_iov(int fd, const struct iovec *v, int n, unsigned long long off, int w)
{
	static char b[4096];

	for (; n; n--, v++) {
		OK(v->iov_len == sizeof(b), "a piece of %zu", v->iov_len);
		if (w) for (int i = 0; i < 4096; i++) b[i] = ((char *)v->iov_base)[i] ^ 0x5a;
		if ((w ? pwrite(fd, b, 4096, off) : pread(fd, b, 4096, off)) != 4096) return -EIO;
		if (!w) for (int i = 0; i < 4096; i++) ((char *)v->iov_base)[i] = b[i] ^ 0x5a;
		off += 4096;
	}
	return 0;
}
void os_crash_thread(const char *name, int keep) { }

// ---- the host
static int hold_write, hold_sync, n_sync, n_range, sync_err, sync_eintr, range_err, in_sync;
static ino_t sync_ino, range_ino;
static unsigned range_flags;
static char want_in_file[16], saw[16];
static off_t want_at;
static ino_t ino(int fd) { struct stat st; if (fstat(fd, &st)) return 0; return st.st_ino; }
static void held(int *g) { while (__atomic_load_n(g, __ATOMIC_SEQ_CST)) usleep(200); }
ssize_t __real_pwrite(int, const void *, size_t, off_t);
ssize_t __real_pwritev(int, const struct iovec *, int, off_t);
ssize_t __real_pread(int, void *, size_t, off_t);
int __real_fdatasync(int);
ssize_t __wrap_pwrite(int fd, const void *p, size_t n, off_t o) { held(&hold_write); return __real_pwrite(fd, p, n, o); }
ssize_t __wrap_pwritev(int fd, const struct iovec *v, int n, off_t o) { held(&hold_write); return __real_pwritev(fd, v, n, o); }
// a disk with power that can go: what fdatasync() has found in the file when it began is on it once it has returned 0
#define PDISKS 4
#define PSIZE (256 * 1024)
#define PFILE (PSIZE + 65536)		// a COW file has a header and a bitmap, too
static int power;
static ino_t p_ino[PDISKS];
static char p_safe[PDISKS][PFILE], p_try[PFILE];
static int p_syncs[PDISKS], p_err[PDISKS];
static int power_sync(int fd)
{
	static unsigned d = 5;
	int i = 0;

	while (i < PDISKS && p_ino[i] != ino(fd)) i++;
	OK(i < PDISKS, "fdatasync() of a file that is no disk");
	memset(p_try, 0, PFILE);
	OK(__real_pread(fd, p_try, PFILE, 0) >= 0, "pread");
	d = d * 1103515245 + 12345;
	usleep((d >> 16) % 400);
	p_syncs[i]++;
	p_err[i] = (d >> 8) % 16 ? 0 : EIO;
	if (p_err[i]) { errno = EIO; return -1; }
	memcpy(p_safe[i], p_try, PFILE);
	return 0;
}
int __wrap_fdatasync(int fd)
{
	if (power) return power_sync(fd);
	sync_ino = ino(fd);
	if (__real_pread(fd, saw, sizeof(saw), want_at) < 0) memset(saw, 0, sizeof(saw));
	__atomic_add_fetch(&n_sync, 1, __ATOMIC_SEQ_CST);
	__atomic_store_n(&in_sync, 1, __ATOMIC_SEQ_CST);
	held(&hold_sync);
	__atomic_store_n(&in_sync, 0, __ATOMIC_SEQ_CST);
	if (sync_eintr) { sync_eintr--; errno = EINTR; return -1; }
	if (sync_err) { errno = sync_err; return -1; }
	return 0;
}
long __wrap_syscall(long nr, int fd, off_t o, off_t n, unsigned f)	/* the only one that these files make */
{
	OK(nr == __NR_sync_file_range, "another system call");
	range_ino = ino(fd); range_flags = f; OK(!o && !n, "only a part of the file");
	__atomic_add_fetch(&n_range, 1, __ATOMIC_SEQ_CST);
	errno = range_err;
	return range_err ? -1 : 0;
}

// ---- disks and requests
static char dir[300];
static char *at(const char *f) { static char b[4][400]; static int i; char *p = b[i++ % 4]; snprintf(p, 400, "%s/%s", dir, f); return p; }
static ino_t ino_of(const char *f) { struct stat st; if (stat(at(f), &st)) abort(); return st.st_ino; }
static void make_file(const char *f, size_t size) { unlink(at(f)); int fd = open(at(f), O_RDWR | O_CREAT, 0600); if (fd < 0 || ftruncate(fd, size)) abort(); close(fd); }
static struct gendisk *attach(const char *fmt, ...)
{
	char *s, *err = NULL; va_list a; int n = -1;
	va_start(a, fmt); if (vasprintf(&s, fmt, a) < 0) abort(); va_end(a);
	if (ubd_setup_common(s, &n, &err) || n < 0 || ubd_add(n, &err)) { printf("FAIL: no disk %s: %s\n", s, err); exit(1); }
	return ubd_devs[n].disk;
}
static void detach(struct gendisk *d) { char *err; if (ubd_remove(d->first_minor >> UBD_SHIFT, &err)) abort(); }
static int give(struct gendisk *d, struct request *r)
{
	struct blk_mq_hw_ctx h = { d->q };
	struct blk_mq_queue_data q = { r };
	r->q = d->q; r->done = 0; r->status = -1;
	for (int i = 0; i < r->nr; i++) r->bytes += r->bv[i].bv_len;
	return ubd_queue_rq(&h, &q);
}
static int come(struct request *r, int ms)	// is it back after so many
{
	for (int i = 0; i <= ms && !*(volatile int *)&r->done; i++) {
		struct pollfd p[2] = { { irq_fd, POLLIN }, { flush_irq_fd, POLLIN } };
		poll(p, 2, 1);
		irq_handler(0, NULL);
		if (flush_irq_handler) flush_irq_handler(0, NULL);
	}
	OK(r->done <= 1, "a request came back %d times", r->done);
	return r->done;
}
static int did(struct request *r) { if (!come(r, 5000)) OK(0, "a request never came back"); return r->status; }
static char page[64 * 4096] __attribute__((aligned(4096)));
static struct request rw(int op, off_t off, int pages)
{
	struct request r = { .op = op, .pos = off / 512, .nr = pages };
	for (int i = 0; i < pages; i++) r.bv[i] = (struct bio_vec){ page + i * 4096, 4096 };
	return r;
}
static int one(struct gendisk *d, int op, off_t off, int pages) { struct request r = rw(op, off, pages); OK(!give(d, &r), "not taken"); return did(&r); }
static struct request FLUSH = { .op = REQ_OP_FLUSH };
static int flush(struct gendisk *d) { struct request r = FLUSH; OK(!give(d, &r), "FLUSH not taken"); return did(&r); }

static void t_full(void)
{
	static struct request r[4096];
	struct request other;
	make_file("a", MB); make_file("b", MB);
	struct gendisk *a = attach("0d=%s", at("a")), *b = attach("1d=%s", at("b"));
	int n = 0, s = 0;
	hold_write = 1;
	for (; n < 4096; n++) { r[n] = rw(REQ_OP_WRITE, 0, 1); if ((s = give(a, &r[n]))) break; }
	OK(n > 64 && n < 4096, "the pipe took %d", n);
	OK(s == BLK_STS_RESOURCE, "the pipe is full: status %d", s);
	other = rw(REQ_OP_READ, 0, 1);
	s = give(b, &other);		// it has nothing on its way: nothing would ever run its queue again
	OK(s == BLK_STS_RESOURCE, "the pipe is full of another disk's requests: status %d", s);
	hold_write = 0;
	for (int i = 0; i < n; i++) OK(!did(&r[i]), "request %d: %d", i, r[i].status);
	OK(!other.done, "done, and not taken");
	OK(!one(b, REQ_OP_READ, 0, 1), "the same again");
	detach(a); detach(b);
	printf("the pipe is full after %d requests, and the block layer is told to come again by itself\n", n);
}

static void t_slow(void)		// an fdatasync() that takes long: everything else goes on, and the FLUSH waits for it
{
	struct timespec t0, t1;
	static const char *how[] = { "d", "dm", "" };
	for (int h = 0; h < 3; h++) {
		make_file("a", MB); make_file("b", MB);
		struct gendisk *a = attach("0%s=%s", how[h], at("a")), *b = attach("1d=%s", at("b"));
		struct request f = FLUSH, g = FLUSH;
		n_sync = 0;
		memset(page, 'x', 4096); want_at = 8192;
		OK(!one(a, REQ_OP_WRITE, 8192, 1), "write");
		hold_sync = 1;
		OK(!give(a, &f), "FLUSH");
		clock_gettime(CLOCK_MONOTONIC, &t0);
		for (int i = 0; i < 100; i++) OK(!one(a, i % 2 ? REQ_OP_READ : REQ_OP_WRITE, 65536, 16), "goes on");
		OK(!give(b, &g), "the other disk's FLUSH");
		OK(!one(b, REQ_OP_WRITE, 0, 1), "the other disk goes on");
		OK(!come(&f, h ? 20 : 2000), "'%s': the FLUSH is done before the host is", how[h]);
		clock_gettime(CLOCK_MONOTONIC, &t1);
		OK(in_sync && n_sync == 1 && sync_ino == ino_of("a"), "fdatasync() of another file");
		OK(saw[0] == 'x' && saw[15] == 'x', "the write before it is not in the file yet");
		OK(!g.done, "the other one");
		hold_sync = 0;
		OK(!did(&f) && !did(&g) && n_sync == 2 && sync_ino == ino_of("b"), "both done");
		if (!h) OK(t1.tv_sec - t0.tv_sec >= 1, "was not slow");
		detach(a); detach(b);
	}
	printf("reads, writes and other disks go on while the host is busy for two seconds, and the FLUSH waits\n");
}

static void t_errors(void)
{
	static const struct { int err, status; } e[] = { { EIO, BLK_STS_IOERR }, { ENOSPC, BLK_STS_NOSPC }, { EDQUOT, BLK_STS_IOERR } };
	make_file("a", MB);
	struct gendisk *a = attach("0d=%s", at("a"));
	for (int i = 0; i < 3; i++) { sync_err = e[i].err; int s = flush(a); OK(s == e[i].status, "errno %d: status %d", e[i].err, s); }
	sync_err = 0; sync_eintr = 3; n_sync = 0;
	OK(!flush(a) && n_sync == 4, "EINTR");
	detach(a);
	printf("the guest is told when it is not on the disk\n");
}

static void t_cow(void)		// the file that is written, not the one behind it
{
	make_file("back", MB); unlink(at("cow"));
	struct gendisk *d = attach("2=%s,%s", at("cow"), at("back"));
	OK(!one(d, REQ_OP_WRITE, 0, 1) && !flush(d), "I/O");
	OK(sync_ino == ino_of("cow") && ino_of("cow") != ino_of("back"), "fdatasync() of the backing file");
	detach(d);
}

static void t_writeback(void)
{
	static const char *how[] = { "d", "dm" };
	for (int h = 0; h < 2; h++) for (range_err = 0; range_err <= ENOSYS; range_err += ENOSYS) {
		make_file("a", 64 * MB); make_file("b", 64 * MB);
		struct gendisk *a = attach("0%s=%s", how[h], at("a")), *b = attach("1d=%s", at("b"));
		n_range = 0; range_ino = 0;
		for (int i = 0; i < 63; i++) OK(!one(a, REQ_OP_WRITE, i * 256 * 1024, 64) && !one(b, REQ_OP_WRITE, i * 256 * 1024, 32) && !one(a, REQ_OP_READ, 0, 64), "I/O");
		sync_err = 0; OK(!flush(b), "FLUSH");		// behind whatever was in the pipe
		OK(!n_range, "told after less than 16 MB");
		OK(!one(a, REQ_OP_WRITE, 63 * 256 * 1024, 64) && !flush(b), "I/O");
		OK(n_range == 1 && range_ino == ino_of("a") && range_flags == 2, "'%s': after 16 MB: %d times, flags %u", how[h], n_range, range_flags);
		for (int i = 64; i < 128; i++) OK(!one(a, REQ_OP_WRITE, i * 256 * 1024, 64), "write");
		OK(!flush(b) && n_range == 2, "after 32 MB: %d times", n_range);
		// and while the thread is busy with something else, nobody waits for it
		struct request f = FLUSH; hold_sync = 1; OK(!give(b, &f), "FLUSH");
		for (int i = 0; i < 64; i++) OK(!one(a, REQ_OP_WRITE, i * 256 * 1024, 64), "write");
		OK(!f.done && n_range == 2, "%d times", n_range); hold_sync = 0; OK(!did(&f) && !flush(b) && n_range == 3, "then: %d times", n_range);
		detach(a); detach(b);
	}
	range_err = 0;
	printf("after each 16 MB of a disk the host is told to begin to write\n");
}

static void t_race(void)		// both threads poll at the same time, each for its own
{
	make_file("a", MB);
	struct gendisk *a = attach("0dm=%s", at("a"));
	n_sync = 0;
	for (int i = 0; i < 3000; i++) {
		struct request f = FLUSH, r = rw(i % 2 ? REQ_OP_READ : REQ_OP_WRITE, 4096 * (i % 64), 1);
		if (i % 3) usleep(i % 50);
		if (i % 2) OK(!give(a, &f) && !give(a, &r), "taken"); else OK(!give(a, &r) && !give(a, &f), "taken");
		OK(!did(&f) && !did(&r), "I/O");
	}
	OK(n_sync == 3000, "%d fdatasync()", n_sync);
	detach(a);
}
// Many requests of four kinds of disks at once, in any order, FLUSH among them. Each write that was done when a FLUSH was
// asked for has to be there after a power cut, once the FLUSH is done; and if the host could not, the FLUSH has to say so.
#define PBLK (PSIZE / 4096)
static void t_power(void)
{
	static const char *how[PDISKS] = { "0d=%s", "1dm=%s", "2de=%s", "3=%s,%s" };
	static struct { struct request r; char buf[4096] __attribute__((aligned(4096))); int blk; unsigned stamp; } w[PDISKS][6];
	static struct request f[PDISKS];
	static unsigned done[PDISKS][PBLK], must[PDISKS][PBLK], stamp;
	static bool busy[PDISKS][PBLK];
	struct gendisk *d[PDISKS];
	unsigned dice = 77, flushes = 0, failed = 0, looked = 0;
	char name[8] = "p0";

	make_file("back", PSIZE);
	for (int i = 0; i < PDISKS; i++) {
		name[1] = '0' + i;
		if (i == 3) unlink(at(name)); else make_file(name, PSIZE);
		d[i] = attach(how[i], at(name), at("back"));
		p_ino[i] = ino_of(name);
		f[i].done = 1;
		for (int j = 0; j < 6; j++) w[i][j].r.done = 1, w[i][j].blk = -1;
	}
	power = 1;
	for (int turn = 0; flushes < 2000 && turn < 4000000; turn++) {
		int i = (dice = dice * 1103515245 + 12345) >> 30, j = (dice >> 20) % 6, b = (dice >> 8) % PBLK;

		if ((dice >> 5) % 4 == 0) { usleep(1); irq_handler(0, NULL); flush_irq_handler(0, NULL); }
		if (w[i][j].r.done && w[i][j].blk >= 0) {
			OK(!w[i][j].r.status, "a write failed");
			done[i][w[i][j].blk] = w[i][j].stamp; busy[i][w[i][j].blk] = false; w[i][j].blk = -1;
		}
		if (w[i][j].r.done && !busy[i][b]) {
			w[i][j].r = (struct request){ .op = REQ_OP_WRITE, .pos = b * 8, .nr = 1, .bv = { { w[i][j].buf, 4096 } } };
			w[i][j].stamp = ++stamp; w[i][j].blk = b; busy[i][b] = true;
			for (int k = 0; k < 1024; k++) ((unsigned *)w[i][j].buf)[k] = stamp;
			OK(!give(d[i], &w[i][j].r), "not taken");
		}
		if (!f[i].done) continue;
		if (f[i].op == REQ_OP_FLUSH && f[i].q) {
			struct cow *c = &ubd_devs[i].cow;
			int n = p_syncs[i];

			flushes++; failed += !!p_err[i];
			OK(n == 1 && f[i].status == (p_err[i] ? BLK_STS_IOERR : BLK_STS_OK), "disk %d: %d fdatasync(), errno %d, status %d", i, n, p_err[i], f[i].status);
			for (int k = 0; k < PBLK && !p_err[i]; k++) for (int m = 0; m < 4096 && must[i][k]; m += 512) {
				unsigned v;
				int sec = k * 8 + m / 512;

				memcpy(&v, p_safe[i] + k * 4096 + m + (i == 3 ? c->data_offset : 0), 4);
				if (i == 2) v ^= 0x5a5a5a5a;
				if (i == 3) OK(p_safe[i][c->bitmap_offset + sec / 8] >> sec % 8 & 1, "COW: sector %d would be read from the old file", sec);
				OK(v >= must[i][k], "disk %d block %d: after a power cut there is %u, and %u was promised", i, k, v, must[i][k]);
				looked++;
			}
		}
		if ((dice >> 12) % 3 == 0) {
			memcpy(must[i], done[i], sizeof(must[i]));
			p_syncs[i] = 0; f[i] = FLUSH;
			OK(!give(d[i], &f[i]), "FLUSH not taken");
		} else f[i].q = NULL;
	}
	for (int i = 0; i < PDISKS; i++) { OK(come(&f[i], 5000), "lost"); for (int j = 0; j < 6; j++) OK(come(&w[i][j].r, 5000), "lost"); }
	power = 0;
	OK(flushes == 2000 && failed > 20 && looked > 100000, "too little: %u %u %u", flushes, failed, looked);
	for (int i = 0; i < PDISKS; i++) detach(d[i]);
	printf("plain, merged, encrypted and COW: %u FLUSHes, %u of them failed, and a power cut after each loses nothing that was promised\n", flushes, failed);
}
static int threads(void) { int n = 0; DIR *d = opendir("/proc/self/task"); struct dirent *e; while ((e = readdir(d))) n += e->d_name[0] != '.'; closedir(d); return n; }

int main(int ac, char **av)
{
	int off = ac > 2, n0 = threads();

	char *p = realpath(av[1], NULL); snprintf(dir, sizeof(dir), "%s", p);
	setvbuf(stdout, NULL, _IOLBF, 0);
	ubd_flush = !off;
	irq_req_buffer = malloc(64 * sizeof(void *)); io_req_buffer = malloc(64 * sizeof(void *));
	OK(!ubd_driver_init() && irq_fd >= 0, "no thread");
	OK(threads() == n0 + (off ? 1 : 2), "%d threads", threads());
	t_full();
	if (off) {
		make_file("a", 64 * MB);
		struct gendisk *a = attach("0dm=%s", at("a")), *b = attach("1d=%s", at("a"));
		hold_sync = 1; sync_err = EIO;
		for (int i = 0; i < 100; i++) OK(!one(a, REQ_OP_WRITE, i * 256 * 1024, 64) && !flush(a) && !one(b, REQ_OP_WRITE, i * 256 * 1024, 64) && !flush(b), "I/O");
		OK(!n_sync && !n_range, "ubd.flush=0: %d %d", n_sync, n_range);
		printf("ubd.flush=0: as ever, nothing is done for a FLUSH\n");
	} else {
		t_slow(); t_errors(); t_cow(); t_writeback(); t_race(); t_power();
	}
	kill_io_thread();
	for (int i = 0; threads() > n0 && i < 1000; i++) usleep(1000);
	OK(threads() == n0, "a thread is left: %d", threads());
	printf("ok: %d checks\n", checks);
	return !!bad;
}
