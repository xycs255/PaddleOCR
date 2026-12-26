/*
 * bounce_test.c - erofs.bounce: fs/erofs/decompressor.c's LZ4 part as it is, with and without the switch, on pclusters of
 * all shapes: any offset in the first page, gaps, pages that lie together or not, compressed data in one or more pages, in
 * place at the end of the output, only a part wanted, damaged. Both must give what was compressed, touch no page that is not
 * theirs, and say the same of what is damaged. Counts what it is for: mappings of scattered pages.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
typedef uint8_t u8; typedef uint32_t u32; typedef unsigned gfp_t;
int LZ4_compress_HC(const char *, char *, int, int, int); int LZ4_compress_default(const char *, char *, int, int);
int LZ4_decompress_safe(const char *, char *, int, int); int LZ4_decompress_safe_partial(const char *, char *, int, int, int);
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define PAGE_ALIGN(a) (((a) + PAGE_SIZE - 1) & ~(PAGE_SIZE - 1))
#define BITS_PER_LONG 64
#define DIV_ROUND_UP(a, b) (((a) + (b) - 1) / (b))
#define LZ4_MAX_DISTANCE_PAGES 17
#define LZ4_DECOMPRESS_INPLACE_MARGIN(n) (((n) >> 8) + 32)
#define min_t(t, a, b) ((t) (a) < (t) (b) ? (t) (a) : (t) (b))
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define unlikely(x) (x)
static void die(const char *m) { printf("FAIL: %s\n", m); fflush(stdout); _exit(1); }
#define DBG_BUGON(x) do { if (x) die("BUG " #x); } while (0)
struct page { unsigned long private; };
#define NP 2048
static struct page all_pages[NP]; static u8 (*mem)[PAGE_SIZE]; static int mfd;
#define page_address(p) ((void *) mem[(p) - all_pages])
#define PageHighMem(p) 0
#define kmap_local_page(p) page_address(p)
#define kunmap_local(p) ((void) (p))
#define memcpy_from_page(to, p, o, n) memcpy(to, (u8 *) page_address(p) + (o), n)
#define memcpy_to_page(p, o, from, n) memcpy((u8 *) page_address(p) + (o), from, n)
struct sbi { struct { unsigned max_distance_pages; } lz4; } sbi_ = { { 17 } }; struct super_block { unsigned s_blocksize; } sb = { 4096 };
#define EROFS_SB(s) (&sbi_)
#define Z_EROFS_SHORTLIVED_PAGE (-1UL << 2)
#define set_page_private(p, v) ((p)->private = (v))
struct z_erofs_decompress_req { struct super_block *sb; struct page **in, **out; unsigned inpages, outpages; unsigned short pageofs_in, pageofs_out; unsigned inputsize, outputsize, alg; bool inplace_io, partial_decoding, fillgaps; gfp_t gfp; };
static __thread unsigned long seed = 88172645463325252UL;
static unsigned long rnd(unsigned long n) { seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17; return (seed >> 11) % n; }
static __thread int next_page, page_lo, page_hi;
static struct page *page_new(void) { if (next_page == page_hi) die("test: no page"); return &all_pages[next_page++]; }
static struct page *__erofs_allocpage(struct page **pool, gfp_t g, bool t) { return page_new(); }
/* the kernel's mapping of scattered pages: a real one, of the same memory */
static long maps; static long mapped_pages;
static void *erofs_vm_map_ram(struct page **p, unsigned n)
{
	char *a = mmap(0, n * PAGE_SIZE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);

	for (unsigned i = 0; i < n; i++) if (mmap(a + i * PAGE_SIZE, PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, mfd, (p[i] - all_pages) * PAGE_SIZE) == MAP_FAILED) die("test: mmap");
	__sync_fetch_and_add(&maps, 1); __sync_fetch_and_add(&mapped_pages, n);
	return a;
}
static void vm_unmap_ram(void *a, unsigned n) { munmap(a, n * PAGE_SIZE); }
#define NCPU 2
typedef pthread_mutex_t spinlock_t;
#define __SPIN_LOCK_UNLOCKED(x) PTHREAD_MUTEX_INITIALIZER
#define spin_lock(l) pthread_mutex_lock(l)
#define spin_unlock(l) pthread_mutex_unlock(l)
#define DEFINE_PER_CPU(t, n) t n[NCPU]
static __thread int cpu;
#define migrate_disable()
#define migrate_enable()
#define this_cpu_ptr(p) (&(*(p))[cpu])
static unsigned long jiffies; static int no_memory; static long asked;
#define time_after(a, b) ((long) ((b) - (a)) < 0)
#define HZ 250
#define GFP_NOWAIT 1
#define __GFP_NOWARN 2
/* right behind the buffer is no memory: who writes there is caught */
static void *alloc_pages_exact(size_t n, gfp_t g)
{
	u8 *a;

	asked++;
	if (no_memory) return NULL;
	a = mmap(0, n + PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); mprotect(a + n, PAGE_SIZE, PROT_NONE);
	return a;
}
static u8 gbuf[NCPU][64 * PAGE_SIZE]; static pthread_mutex_t gl[NCPU] = { PTHREAD_MUTEX_INITIALIZER, PTHREAD_MUTEX_INITIALIZER };
static void *z_erofs_get_gbuf(unsigned n) { if (n > 64) return NULL; pthread_mutex_lock(&gl[cpu]); return gbuf[cpu]; }
static void z_erofs_put_gbuf(void *p) { pthread_mutex_unlock(&gl[cpu]); }
static const void *memchr_inv(const void *p, int c, size_t n) { for (const u8 *b = p; n--; b++) if (*b != c) return b; return NULL; }
static bool IS_ERR(const void *p) { return (unsigned long) p >= -4095UL; }
#define ERR_PTR(e) ((void *) (long) (e))
#define ERR_CAST(p) ((void *) (p))
#define module_param_named(...)
#define module_param_cb(...)
struct kernel_param; struct kernel_param_ops { int (*get)(char *, const struct kernel_param *); };
#define sysfs_emit(b, ...) sprintf(b, __VA_ARGS__)
#define per_cpu(v, c) (v[c])
#define for_each_possible_cpu(c) for (c = 0; c < NCPU; c++)
#define __set_bit(n, a) ((a)[(n) / 64] |= 1UL << (n) % 64)
#define __clear_bit(n, a) ((a)[(n) / 64] &= ~(1UL << (n) % 64))
#define test_bit(n, a) ((a)[(n) / 64] >> (n) % 64 & 1)
#define __percpu
#include "erofs.inc"

#define MAXOUT 56
static __thread long done, bad;
static void fill(u8 *d, long n) { long i = 0; while (i < n) { long k = 1 + rnd(200), r = rnd(3); if (k > n - i) k = n - i; if (r && i > 300) { long o = 1 + rnd(i < 60000 ? i - 1 : 60000); while (k--) { d[i] = d[i - o]; i++; } } else while (k--) d[i++] = r ? 'x' : rnd(256); } }
static void one(void)
{
	static __thread u8 text[(MAXOUT + 1) * PAGE_SIZE], z[(MAXOUT + 20) * PAGE_SIZE], *want; static __thread struct page *in[64], *out[MAXOUT + 1];
	int on, ofs = rnd(3) ? 0 : rnd(4096), size, zlen, inpages, outpages, i, pad, part, inplace, gaps = rnd(3) == 0, damage = rnd(12) == 0, fillg, layout = rnd(3), partial; const char *said[2]; unsigned long s0;
	bool ok[2];

	do {
		size = 1 + rnd((rnd(4) ? rnd(3) ? 33 : 55 : 2) * PAGE_SIZE);
		if (!rnd(3)) size = PAGE_ALIGN(ofs + size) - ofs - rnd(40);	/* in place there is no room to spare */
		if (size < 1) size = 1;
		fill(text, size); want = text; if (!rnd(3)) { int k = rnd(size); memset(text, 0, k); for (; k < size; k++) text[k] = rnd(256); }
		zlen = rnd(2) ? LZ4_compress_HC((char *) text, (char *) z, size, sizeof(z), 9) : LZ4_compress_default((char *) text, (char *) z, size, sizeof(z));
		if (zlen <= 0) die("test: compress");
		outpages = DIV_ROUND_UP(ofs + size, PAGE_SIZE); inpages = DIV_ROUND_UP(zlen, PAGE_SIZE);
	} while (inpages > 60 || outpages > MAXOUT || inpages > outpages);
	pad = inpages * PAGE_SIZE - zlen;		/* zeroes come first, the data end with a page */
	partial = rnd(4) == 0 && !damage; part = partial ? 1 + rnd(size) : size;
	outpages = DIV_ROUND_UP(ofs + part, PAGE_SIZE);
	inplace = rnd(2) && outpages >= inpages && !partial; fillg = !inplace && rnd(8) == 0;
	if (damage) for (i = 0; i < 3; i++) z[rnd(zlen)] ^= 1 << rnd(8);
	if (damage && !z[0]) z[0] = 0x11;
	s0 = seed;
	for (on = 0; on < 2; on++) {
		struct z_erofs_decompress_req rq; int guard_ = page_lo;

		seed = s0;
		z_erofs_bounce = on;
		memset(mem[page_lo], 0xa5, (page_hi - page_lo) * PAGE_SIZE);
		next_page = page_lo + 1;
		for (i = 0; i < outpages; i++) {
			out[i] = &all_pages[next_page]; next_page += layout == 0 ? 1 : layout == 1 ? 2 : 1 + rnd(2);	/* one piece, none together, some */
		}
		next_page++;
		for (i = 0; i < inpages; i++) {
			if (inplace && i >= inpages - (int) (1 + s0 % inpages)) { in[i] = out[outpages - inpages + i]; continue; }	/* all of them, or the last ones */
			in[i] = &all_pages[next_page]; next_page += layout == 0 ? 1 : 2;
		}
		if (gaps && !inplace) for (i = 0; i < outpages; i++) if (rnd(3) == 0 && outpages > 1) { out[i] = NULL; }
		for (i = 0; i < inpages; i++) memset(page_address(in[i]), 0, PAGE_SIZE);
		for (i = 0; i < zlen; i++) ((u8 *) page_address(in[(pad + i) / PAGE_SIZE]))[(pad + i) % PAGE_SIZE] = z[i];
		struct page *had[MAXOUT + 1]; memcpy(had, out, sizeof(had));
		int first_free = next_page;
		rq = (struct z_erofs_decompress_req) { .sb = &sb, .in = in, .out = out, .inpages = inpages, .outpages = outpages, .pageofs_out = ofs, .inputsize = inpages * PAGE_SIZE, .outputsize = part, .inplace_io = inplace, .partial_decoding = partial, .fillgaps = fillg };
		said[on] = z_erofs_lz4_decompress(&rq, NULL);
		if (IS_ERR(said[on])) die("an error of the test's");
		for (i = 0, ok[on] = true; i < part; i++) {
			struct page *p = fillg ? out[(ofs + i) / PAGE_SIZE] : had[(ofs + i) / PAGE_SIZE];

			if (p) ok[on] &= ((u8 *) page_address(p))[(ofs + i) % PAGE_SIZE] == want[i];
			else if (fillg) die("a gap that is wanted has no page");
		}
		if (!damage && said[on]) { printf("%s: ", said[on]); die(on ? "bounce: says it is damaged" : "test: the old way does not work"); }
		if (!damage && !ok[on]) die(on ? "bounce: wrong data" : "test: the old way: wrong data");
		/* the pages in between and around are nobody's; before and behind the data in the first and last page nothing is written (unless compressed data were there) */
		for (i = page_lo; on && i < first_free; i++) {
			int k, mine = 0; for (k = 0; k < outpages; k++) mine |= had[k] == &all_pages[i]; for (k = 0; k < inpages; k++) mine |= in[k] == &all_pages[i];
			if (!mine) for (k = 0; k < 4096; k++) if (mem[i][k] != 0xa5) die("bounce: a page is written that is not its own");
		}
		if (on && !inplace && had[0]) for (i = 0; i < ofs; i++) if (((u8 *) page_address(had[0]))[i] != 0xa5) die("bounce: writes before the data");
		if (on && !inplace && had[outpages - 1]) for (i = ofs + part; i < outpages * 4096L; i++) if (((u8 *) page_address(had[outpages - 1]))[i % 4096] != 0xa5) die("bounce: writes behind the data");
		(void) guard_;
	}
	if (damage) { bad++; if (!said[0] != !said[1]) die("the two do not agree on whether it is damaged"); }
	done++;
}
static void *thread(void *x) { long t = (long) x; cpu = t % NCPU; seed ^= (t + 1) * 0x9e3779b97f4a7c15UL; page_lo = t * (NP / 4); page_hi = page_lo + NP / 4; return NULL; }
static double ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e9 + t.tv_nsec; }
int main(int c, char **v)
{
	long n = c > 1 ? atol(v[1]) : 6000, i; long m[2];

	mfd = memfd_create("pages", 0); if (ftruncate(mfd, NP * PAGE_SIZE)) die("test");
	mem = mmap(0, NP * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, mfd, 0);
	/* no memory: the old way, and it does not ask each time */
	thread((void *) 0); no_memory = 1; for (i = 0; i < 200; i++) one(); if (asked != 1) die("asks for memory all the time");
	/* there is memory again, and never ten seconds without a pcluster: after those it has its buffer all the same */
	{
		unsigned long used, none; char b[100];

		z_erofs_bounced_get(b, NULL); if (sscanf(b, "used %lu nobuf %lu", &used, &none) != 2 || used || none < 20) die("not counted: no buffer");
		no_memory = 0;
		for (i = 0; i < 12; i++) { jiffies += HZ; for (int k = 0; k < 5; k++) one(); if (i == 5 && asked != 1) die("asks again too soon"); }
		if (asked != 2) die("asks for memory once and never again");
		z_erofs_bounced_get(b, NULL); if (sscanf(b, "used %lu nobuf", &used) != 1 || !used) die("not counted: the buffer");
	}
	jiffies += 11 * HZ; done = 0;
	for (i = 0; i < n; i++) one();
	if (asked != 2) die("asks again with a buffer");
	/* what it saves: 16 scattered pages from 2 */
	{
		static u8 t[65536], z[70000]; struct page *in[3], *out[16]; double t0[2]; int zl, k, r;

		do { fill(t, 65536); for (i = 0; i < 65536; i += 2) if (rnd(9)) t[i] = 'a'; zl = LZ4_compress_HC((char *) t, (char *) z, 65536, sizeof(z), 9); } while (zl > 16 * 4096);
		int ip = DIV_ROUND_UP(zl, 4096); struct page *inn[16];
		for (k = 0; k < 2; k++) {
			z_erofs_bounce = k; m[k] = maps; t0[k] = ns();
			for (r = 0; r < 300; r++) {
				for (i = 0; i < 16; i++) out[i] = &all_pages[2 * i];
				for (i = 0; i < ip; i++) { inn[i] = &all_pages[100 + 2 * i]; memset(page_address(inn[i]), 0, 4096); }
				for (i = 0; i < zl; i++) ((u8 *) page_address(inn[(ip * 4096 - zl + i) / 4096]))[(ip * 4096 - zl + i) % 4096] = z[i];
				struct z_erofs_decompress_req rq = { .sb = &sb, .in = inn, .out = out, .inpages = ip, .outpages = 16, .inputsize = ip * 4096, .outputsize = 65536 };
				if (z_erofs_lz4_decompress(&rq, NULL)) die("speed");
			}
			m[k] = maps - m[k]; t0[k] = (ns() - t0[k]) / 300 / 1000;
		}
		(void) in;
		printf("ok: %ld pclusters both ways, %ld damaged; 64 KiB from %d pages: %ld mappings each, %.0f us; with bounce %ld, %.0f us\n", done, bad, ip, m[0] / 300, t0[0], m[1] / 300, t0[1]);
		if (m[1]) die("it still maps");
	}
	return 0;
}
