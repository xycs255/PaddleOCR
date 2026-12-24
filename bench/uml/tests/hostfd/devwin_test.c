/*
 * 冲刷客户机内存时绕开设备地址窗口（内核 arch/um/include/shared/devwin.h）的主机侧测试。
 *
 * 用一个小模型代替宿主的地址空间：每页记着属于哪块映射，unmap() 按宿主的规矩办事——到了映射数上限时，
 * 不肯在一块映射中间挖洞，切掉一头或整块可以。随机铺映射（没有一块跨窗口两端，和真的一样）、随机冲刷，检查：
 *   窗口里的一页都不少；要冲的页（窗口外）一页不剩；窗口外没到上限时一页不多拆。
 * 没有窗口（kgslpt=0）时，和原来那段循环逐次比对：调用次数、每次的地址和长度、返回值都要一样。
 * 最后拿本机真的 mmap/munmap 在真实地址上（64 GB..128 GB）走一遍。
 */
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <devwin.h>

unsigned long um_devwin_start, um_devwin_end;

#define PAGES 256
#define CHECK(c) do { if (!(c)) { printf("FAIL %s:%d: %s (轮 %ld)\n", __FILE__, __LINE__, #c, round_); exit(1); } } while (0)

static long round_;
static int map[PAGES];		/* 0 = 没有映射，其余是映射的编号 */
static int at_limit;
static struct call { unsigned long s, n; } calls[64];
static int ncalls;

static long model_unmap(unsigned long s, unsigned long n)
{
	unsigned long e = s + n, i;

	CHECK(ncalls < 64);
	calls[ncalls++] = (struct call) { s, n };
	if (!n || e < s || e > PAGES)
		return -EINVAL;
	if (at_limit && s && e < PAGES && map[s] && map[s] == map[s - 1] && map[e - 1] == map[e] &&
	    map[s] == map[e])
		return -ENOMEM;
	for (i = s; i < e; i++)
		map[i] = 0;
	return 0;
}

/* 加窗口之前 os_cohost_drop_wide() 的原样 */
static long old_wide(unsigned long addr, unsigned long len, unsigned long top)
{
	long err;

	while ((err = model_unmap(addr, len))) {
		if (addr >= top || len >= top - addr)
			return err;
		len = 2 * len < top - addr ? 2 * len : top - addr;
	}
	return 0;
}

static unsigned long rnd(unsigned long n) { return (unsigned long) random() % n; }

static void fill(unsigned long from, unsigned long to, int *id)
{
	while (from < to) {
		unsigned long n = 1 + rnd(rnd(4) ? 6 : 60);
		int v = rnd(4) ? ++*id : 0;

		while (n-- && from < to)
			map[from++] = v;
	}
}

static void random_rounds(long rounds)
{
	long hits = 0, widened = 0, clean = 0;

	for (round_ = 0; round_ < rounds; round_++) {
		unsigned long lo = 1 + rnd(PAGES - 2), hi = lo + 1 + rnd(PAGES - lo - 1), s, n, i, end;
		unsigned long top = rnd(8) ? PAGES : 0;
		int before[PAGES], after[PAGES], id = 0, nc;
		struct call c[64];
		long ret, ret2;

		fill(0, lo, &id);
		fill(lo, hi, &id);
		fill(hi, PAGES, &id);
		memcpy(before, map, sizeof(map));
		at_limit = rnd(2);
		s = rnd(PAGES);
		n = 1 + rnd(PAGES - s);
		if (!rnd(8)) {
			s = 0;
			n = PAGES;
		}
		end = s + n;

		/* 有窗口 */
		ncalls = 0;
		ret = um_devwin_drop(s, n, top, lo, hi, model_unmap);
		for (i = 0; i < PAGES; i++) {
			if (i >= lo && i < hi)
				CHECK(map[i] == before[i]);
			else if (i >= s && i < end && !ret)
				CHECK(!map[i]);
			else if ((i < s || i >= end) && (!at_limit || !top))
				CHECK(map[i] == before[i]);
		}
		for (i = 0; i < (unsigned long) ncalls; i++)
			CHECK(calls[i].n && (calls[i].s + calls[i].n <= lo || calls[i].s >= hi));
		/* 允许往后多拆时，总能拆干净 */
		if (top)
			CHECK(!ret);
		if (s >= lo && end <= hi)
			CHECK(!ncalls && !ret);
		hits += s < hi && end > lo;
		widened += ncalls > 2;
		clean += !ret;

		/* 没有窗口：和原来一模一样 */
		memcpy(map, before, sizeof(map));
		ncalls = 0;
		ret = old_wide(s, n, top);
		nc = ncalls;
		memcpy(c, calls, sizeof(c));
		memcpy(after, map, sizeof(map));
		memcpy(map, before, sizeof(map));
		ncalls = 0;
		ret2 = um_devwin_drop(s, n, top, 0, 0, model_unmap);
		CHECK(ret == ret2 && nc == ncalls && !memcmp(c, calls, nc * sizeof(c[0])));
		CHECK(!memcmp(after, map, sizeof(map)));
	}
	CHECK(hits > rounds / 10 && widened > rounds / 100 && clean < rounds);
	printf("ok: 随机冲刷 %ld 轮（碰到窗口 %ld，扩大过 %ld，不许扩大而被拒 %ld）\n", rounds, hits,
	       widened, rounds - clean);
}

static void edges(void)
{
	const unsigned long lo = 64, hi = 128;

	round_ = -1;
	um_devwin_start = um_devwin_end = 0;
	CHECK(!um_in_devwin(0, 1) && !um_in_devwin(0, 0) && !um_hits_devwin(0, ~0UL));
	um_devwin_start = lo;
	um_devwin_end = hi;
	CHECK(um_in_devwin(64, 128) && um_in_devwin(64, 65) && um_in_devwin(127, 128));
	CHECK(!um_in_devwin(63, 65) && !um_in_devwin(127, 129) && !um_in_devwin(100, 100) &&
	      !um_in_devwin(100, 90));
	CHECK(um_hits_devwin(0, 65) && um_hits_devwin(127, 200) && um_hits_devwin(0, 200));
	CHECK(!um_hits_devwin(0, 64) && !um_hits_devwin(128, 200));

	/* 一整块大映射挨着窗口下沿，到了上限，从中间冲一页：拆到窗口边上为止 */
	at_limit = 1;
	for (int i = 0; i < PAGES; i++)
		map[i] = i < 64 ? 1 : i < 128 ? 2 : 3;
	ncalls = 0;
	CHECK(!um_devwin_drop(50, 1, PAGES, lo, hi, model_unmap));
	CHECK(map[49] == 1 && !map[50] && !map[63] && map[64] == 2);
	CHECK(calls[ncalls - 1].s + calls[ncalls - 1].n == 64);
	printf("ok: 边界\n");
}

static long real_unmap(unsigned long s, unsigned long n)
{
	return munmap((void *) s, n) ? -errno : 0;
}

static int mapped(unsigned long a)
{
	unsigned char v;

	return !mincore((void *) a, 4096, &v);
}

static void put(unsigned long a, unsigned long n)
{
	CHECK(mmap((void *) a, n, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE |
		   MAP_FIXED_NOREPLACE, -1, 0) == (void *) a);
}

/* fork 时父进程的整段冲刷，在真的地址上 */
static void real_range(void)
{
	const unsigned long lo = 64UL << 30, hi = 128UL << 30, low = 8UL << 30, high = 200UL << 30;

	round_ = -2;
	put(low, 1 << 20);
	put(lo - 4096, 4096);
	put(lo, 1 << 20);
	put(hi - 4096, 4096);
	put(hi, 4096);
	put(high, 1 << 20);
	CHECK(!um_devwin_drop(low, high + (1 << 20) - low, 319UL << 30, lo, hi, real_unmap));
	CHECK(!mapped(low) && !mapped(lo - 4096) && !mapped(hi) && !mapped(high));
	CHECK(mapped(lo) && mapped(lo + (1 << 20) - 4096) && mapped(hi - 4096));
	CHECK(!real_unmap(lo, 1 << 20) && !real_unmap(hi - 4096, 4096));
	printf("ok: 真的 mmap/munmap，窗口 [%#lx, %#lx)\n", lo, hi);
}

int main(int argc, char **argv)
{
	unsigned int seed = argc > 1 ? strtoul(argv[1], NULL, 0) : 1;

	srandom(seed);
	random_rounds(argc > 2 ? atol(argv[2]) : 500000);
	edges();
#ifdef __SANITIZE_ADDRESS__
	(void) real_range;	/* ASan 自己占着这段地址，这一项由不带 ASan 的那份跑 */
#else
	real_range();
#endif
	return 0;
}
