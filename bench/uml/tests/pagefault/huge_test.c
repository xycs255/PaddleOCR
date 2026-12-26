/*
 * 真代码：os_collapse()、os_mapping_of()（os-Linux/mem.c），host_huge.c（选哪些 2 MB、什么时候停），os-Linux/populate.c。
 *   huge_test pick       哪些要、哪些不要，出错时停在哪；宿主是假的
 *   huge_test image      真的宿主，映像照 arm64 的 vmlinux 摆，权限也一样：说合并了几块，就真的有几块
 *   huge_test collapse   真的 memfd：几个进程一边读写一边合并，一个字节都不能错
 *   huge_test populate   填页表：内容不变，权限不变，出错没有影响
 *   huge_test bench      合并前后，新进程碰内核内存的缺页数和时间
 */
#include "mock.h"
#include <fcntl.h>
#define CATCH_EINTR(expr) while ((errno = 0, ((expr) < 0)) && (errno == EINTR))
#include "os.inc"
struct vm_area_struct; struct mm_struct;
#include "pop.inc"
static void die(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	fprintf(stderr, "FAIL: ");
	vfprintf(stderr, fmt, ap);
	fprintf(stderr, "\n");
	_exit(1);
}

/* ---- pick */
#define NBIG 40
#define HZ 100
#define NSEC_PER_MSEC 1000000ULL
struct page { int reserved; };
static struct page pg[NBIG * 512];
static char *_end;
/* RAM ends at ram_end. Behind it are sparse frames, up to high_physmem: um_frames=1 */
static unsigned long uml_physmem, high_physmem, ram_end;
static unsigned long long physmem_size;
static int shared_image = 1, err_at = -1, err_no, err_times, sleeps, calls;
static unsigned long long clk, slow_ns;
static unsigned long cut_at[2];		/* 假的宿主：映射在这里断开 */
static bool real_host;
int os_collapse(unsigned long addr, unsigned long len);
int os_mapping_of(unsigned long addr, unsigned long *from, unsigned long *to);
static unsigned char did[NBIG]; static int all_err[NBIG], asked[NBIG];
#define PHYS_PFN(a) ((a) >> PAGE_SHIFT)
#define __pa(a) ((unsigned long) (a) - uml_physmem)
#define pfn_to_page(n) (&pg[ram_page(n)])
static unsigned long ram_page(unsigned long n)
{
	if (n >= physmem_size >> PAGE_SHIFT)
		die("the struct page of a frame is looked at: %#lx", n);
	return n;
}
#define PageReserved(p) ((p)->reserved)
#define cond_resched() do { } while (0)
#define schedule_timeout_uninterruptible(n) (sleeps++)
#define kimage_is_shared() shared_image
static unsigned long long os_nsecs(void) { return clk; }
static int fake_collapse(unsigned long a, unsigned long len)
{
	unsigned long k = (a - uml_physmem) / SZ_2M, n = len / SZ_2M, i;

	if (real_host)
		return os_collapse(a, len);
	calls++;
	asked[k]++;
	if (all_err[k])
		return clk += 1000000, all_err[k];
	clk += slow_ns ? slow_ns : 1000000;
	if (a % SZ_2M || len % SZ_2M || n != 1 || a + len > ram_end)
		die("collapse of %#lx+%#lx", a, len);
	for (i = k; i < k + n; i++)
		if ((int) i == err_at && err_times) {
			err_times--;
			return err_no;
		}
	for (i = k; i < k + n; i++)
		did[i]++;
	return 0;
}
static int fake_mapping_of(unsigned long a, unsigned long *from, unsigned long *to)
{
	if (real_host)
		return os_mapping_of(a, from, to);
	*from = uml_physmem;
	*to = ram_end;
	for (int i = 0; i < 2; i++) {
		if (cut_at[i] && cut_at[i] <= a)
			*from = max(*from, cut_at[i]);
		else if (cut_at[i])
			*to = min(*to, cut_at[i]);
	}
	return 0;
}
#define os_collapse fake_collapse
#define os_mapping_of fake_mapping_of
#include "huge.inc"
#undef os_collapse
#undef os_mapping_of
#include "collapse.inc"
static void expect(int err, const char *what)
{
	unsigned long i, j, n = 0;

	for (i = 0; i < NBIG; i++) {
		bool want = uml_physmem + (i + 1) * SZ_2M <= (unsigned long) _end;

		if (!want)
			for (want = true, j = 0; j < 512; j++)
				want = want && pg[i * 512 + j].reserved;
		want = want && uml_physmem + (i + 1) * SZ_2M <= ram_end;
		for (j = 0; j < 2; j++)		/* 断在中间的不要，断在边上的照样要 */
			if (cut_at[j] > uml_physmem + i * SZ_2M && cut_at[j] < uml_physmem + (i + 1) * SZ_2M)
				want = false;
		if (did[i] > want)
			die("%s: piece %lu, which must not be, or twice", what, i);
		if (!err && !did[i] && want && err_at < 0)
			die("%s: piece %lu is missing", what, i);
		n += did[i];
	}
	if (n != huge.done || huge.err != err)
		die("%s: %lu done, %lu counted; err %d", what, n, huge.done, huge.err);
}
static void again(int at, int no, int times)
{
	memset(did, 0, sizeof(did));
	memset(&huge, 0, sizeof(huge));
	err_at = at; err_no = no; err_times = times;
	sleeps = calls = 0;
	slow_ns = 0;
	huge_work_fn(NULL);
}
/* um_host_huge=2：几轮，每轮之间宿主不一样了 */
static void run_round(void)
{
	if (!dw_next)
		die("no more rounds");
	jiffies += dw_in;
	dw_next = NULL;
	calls = 0;
	huge_rounds_fn(&huge_rounds.work);
}
static void rounds(void)
{
	static const int when[] = { 0, 60, 180, 600 };
	int i, n;

	/* 一整轮只有第 4 块不行：跳过它，别的照做；第二轮只再问它一次 */
	err_at = 4; err_no = -ENOMEM; err_times = 1;
	memset(did, 0, sizeof(did)); memset(&huge, 0, sizeof(huge)); jiffies = INITIAL_JIFFIES + 2 * HZ;
	um_host_huge = 2; dw_next = &huge_rounds; dw_in = 0;
	run_round();
	if (huge.done != 17 || huge.want != 18 || calls != 18 || !dw_next || jiffies + dw_in != INITIAL_JIFFIES + 60 * HZ)
		die("rounds: the first: %lu of %lu, %d calls", huge.done, huge.want, calls);
	run_round();
	if (huge.done != 18 || calls != 1 || dw_next || huge.state != 2 || huge.got[0] != 17 || huge.got[1] != 1)
		die("rounds: the second: %lu, %d calls", huge.done, calls);
	expect(0, "rounds");
	/* 总也不行：四轮就完，每轮连着 16 次就停；总共 18 块，下一轮从停下的地方接着 */
	for (i = 0; i < NBIG; i++) all_err[i] = -ENOMEM;
	memset(asked, 0, sizeof(asked));
	memset(did, 0, sizeof(did)); memset(&huge, 0, sizeof(huge)); jiffies = INITIAL_JIFFIES + 2 * HZ; err_at = -1;
	dw_next = &huge_rounds; dw_in = 0;
	for (n = 0; dw_next; n++) {
		run_round();
		if (n && jiffies != INITIAL_JIFFIES + when[n] * HZ)
			die("rounds: %d at %lu", n, jiffies - INITIAL_JIFFIES);
		if (calls != HUGE_ROW || huge.done || huge.want != 18)
			die("rounds: %d calls in a round that is refused all, %lu of %lu", calls, huge.done, huge.want);
	}
	if (n != 4 || asked[32] < 3 || asked[0] > 4)
		die("rounds: %d of them; the last piece was asked for %d times", n, asked[32]);
	/* 宿主根本不会：一轮一问就算 */
	for (i = 0; i < NBIG; i++) all_err[i] = -EINVAL;
	memset(&huge, 0, sizeof(huge)); dw_next = &huge_rounds; dw_in = 0;
	run_round();
	if (calls != 1 || dw_next)
		die("rounds: a host that cannot is asked %d times", calls);
	/* 太慢：这一轮到此为止，下一轮从后面接着 */
	memset(all_err, 0, sizeof(all_err)); memset(did, 0, sizeof(did)); memset(&huge, 0, sizeof(huge));
	slow_ns = 60000000; dw_next = &huge_rounds; dw_in = 0;
	run_round();
	if (calls != 1 || huge.done != 1 || !dw_next || !dw_in)
		die("rounds: a slow host is asked %d times", calls);
	slow_ns = 0;
	run_round();
	if (huge.done != 18 || dw_next)
		die("rounds: after the slow one %lu", huge.done);
	expect(0, "rounds, slow");
	/* 关掉以后不再有下一轮 */
	for (i = 0; i < NBIG; i++) all_err[i] = -ENOMEM;
	memset(&huge, 0, sizeof(huge)); dw_next = &huge_rounds; dw_in = 0; um_host_huge = 0;
	run_round();
	if (dw_next)
		die("rounds: goes on though it is off");
	memset(all_err, 0, sizeof(all_err));
	/* 开机早的时候只有 2 才开始 */
	calls = 0; um_host_huge = 1; huge_init_early();
	if (calls)
		die("1 starts early");
	memset(&huge, 0, sizeof(huge)); memset(did, 0, sizeof(did));
	um_host_huge = 0;
	printf("ok: rounds\n");
}
static void pick(void)
{
	unsigned long i;
	struct seq_file out = { stdout };

	uml_physmem = 0x5000000000UL;
	physmem_size = sizeof(pg) / sizeof(pg[0]) * PAGE_SIZE - PAGE_SIZE;	/* 最后一块不全 */
	ram_end = uml_physmem + physmem_size;
	high_physmem = ram_end + (32UL << 30);
	_end = (char *) uml_physmem + 5 * SZ_2M + 12345;
	for (i = 0; i < 6 * 512 + 100; i++)	/* 映像和紧跟着的：第 7 块只有一部分 */
		pg[i].reserved = i % 7 != 3 || i >= 5 * 512;	/* 映像里不看这个 */
	for (i = 20 * 512; i < 33 * 512; i++)
		pg[i].reserved = i != 25 * 512 + 511;	/* 一页不是保留的：整块不要 */
	for (i = 39 * 512; i < 40 * 512; i++)
		pg[i].reserved = 1;		/* 超出内存 */
	again(-1, 0, 0);
	if (huge.want != 6 + 12 || huge.done != 18)
		die("%lu of %lu pieces", huge.done, huge.want);
	expect(0, "all");
	again(0, -EINVAL, 99);		/* 宿主不会：问一次就算 */
	if (calls != 1 || huge.done)
		die("EINVAL: %d calls", calls);
	expect(-EINVAL, "EINVAL");
	again(4, -ENOMEM, 99);		/* 没有整块内存了：停 */
	expect(-ENOMEM, "ENOMEM");
	if (did[20])
		die("goes on without memory");
	again(4, -EAGAIN, 2);		/* 有一页正被人拿着：等一下再来 */
	if (huge.done != 18 || sleeps != 2)
		die("EAGAIN: %lu done, %d sleeps", huge.done, sleeps);
	expect(0, "EAGAIN");
	again(4, -EBUSY, 99);		/* 一直拿着：放过它，别的照做 */
	if (huge.done != 17 || huge.failed != 1 || huge.fail_err != -EBUSY)
		die("EBUSY: %lu done, %lu refused (%d)", huge.done, huge.failed, huge.fail_err);
	again(4, -EINVAL, 99);		/* 只有这一块不行：旁边的照做，也要说出来 */
	if (huge.done != 17 || huge.failed != 1 || huge.fail_err != -EINVAL || did[3] != 1 || did[5] != 1)
		die("EINVAL in one piece: %lu done, %lu refused (%d)", huge.done, huge.failed, huge.fail_err);
	cut_at[0] = uml_physmem + 2 * SZ_2M + PAGE_SIZE;
	cut_at[1] = uml_physmem + 21 * SZ_2M;
	again(-1, 0, 0);
	if (huge.want != 17 || huge.done != 17 || huge.split != 1 || huge.failed)
		die("two host mappings: %lu of %lu, %lu not whole", huge.done, huge.want, huge.split);
	expect(0, "two host mappings");
	cut_at[0] = cut_at[1] = 0;
	memset(did, 0, sizeof(did));
	memset(&huge, 0, sizeof(huge));
	err_at = -1; calls = 0;
	slow_ns = 60000000;		/* 宿主找内存找得太久：停 */
	huge_work_fn(NULL);
	if (calls != 1 || huge.err != -ETIME)
		die("slow: %d calls, %d", calls, huge.err);
	slow_ns = 0;
	rounds();
	/* 开关：关着不做，开了做一次，再开不做 */
	slow_ns = 0; calls = 0;
	huge_init();
	um_host_huge_param.ops->set("0", &um_host_huge_param);
	shared_image = 0;
	um_host_huge_param.ops->set("1", &um_host_huge_param);
	if (calls)
		die("done while it is off, or without co-hosted mode");
	shared_image = 1;
	um_host_huge_param.ops->set("1", &um_host_huge_param);
	i = calls;
	um_host_huge_param.ops->set("1", &um_host_huge_param);
	if (!i || calls != (int) i)
		die("the switch: %lu, then %d calls", i, calls);
	um_host_huge_show(&out, "  ");
	printf("ok: pick\n");
}

/* ---- 真的宿主 */
static char *map_fd(int fd, unsigned long len, char *at, int prot)
{
	char *p = mmap(at, len, prot, MAP_SHARED | MAP_FIXED, fd, 0);

	if (p == MAP_FAILED)
		die("test: mmap");
	return p;
}
static char *room(unsigned long len)
{
	char *p = mmap(NULL, len + SZ_2M, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);

	return (char *) ALIGN((unsigned long) p, SZ_2M);
}
/* smaps：[from, to) 里宿主真的用 2 MB 映射着的，KB */
static unsigned long pmd_kb(unsigned long from, unsigned long to)
{
	unsigned long lo, hi, kb = 0, v;
	bool in = false;
	char s[512];
	FILE *f = fopen("/proc/self/smaps", "r");

	while (f && fgets(s, sizeof(s), f)) {
		if (sscanf(s, "%lx-%lx ", &lo, &hi) == 2)
			in = lo >= from && hi <= to;
		else if (in && sscanf(s, "ShmemPmdMapped: %lu", &v) == 1)
			kb += v;
	}
	if (!f)
		die("test: smaps");
	fclose(f);
	return kb;
}
/*
 * 地址照两次编出来的 vmlinux（nm；每次编都会挪）：.rodata 只读，8 个 CPU 的中断栈和映像后面的 brk 不能执行；
 * 0x1800000 起是 setup_physmem() 映射的，又能执行。跨着边的：第 4、6、8、9 块，另一次是 4、6、7、9。
 */
static const struct layout { unsigned long rodata, rodata_end, stacks, end; } vmlinux[] = {
	{ 0x971000, 0xd13000, 0x1018000, 0x13c6678 }, { 0x8dd000, 0xc50000, 0xf20000, 0x12ca678 },
};
static void image(const struct layout *v)
{
	const struct { unsigned long from, to; int prot; } r[] = {
		{ v->rodata, v->rodata_end, PROT_READ }, { v->stacks, v->stacks + 0x20000, PROT_READ | PROT_WRITE },
		{ ALIGN(v->end, PAGE_SIZE), 0x1800000, PROT_READ | PROT_WRITE },
	};
	unsigned long len = 20 * SZ_2M, i, k, lo, hi;
	int fd = memfd_create("ram", 0);
	char *p = map_fd(ftruncate(fd, len) ? -1 : fd, len, room(len), PROT_READ | PROT_WRITE | PROT_EXEC), c;
	struct iovec l = { &c, 1 }, q;
	struct seq_file out = { stdout };

	for (i = 0; i < len / 8; i++)
		((unsigned long *) p)[i] = i * 0x9e3779b97f4a7c15UL;
	for (k = 0; k < ARRAY_SIZE(r); k++)
		if (mprotect(p + r[k].from, r[k].to - r[k].from, r[k].prot))
			die("test: mprotect");
	uml_physmem = (unsigned long) p;
	physmem_size = len;
	high_physmem = ram_end = uml_physmem + len;
	_end = p + v->end;
	memset(&huge, 0, sizeof(huge));
	for (i = 9 * 512; i < 16 * 512; i++)
		pg[i].reserved = 1;		/* 9 到 15 块 */
	if (os_mapping_of(uml_physmem + r[0].from - 1, &lo, &hi) || lo > uml_physmem || hi != uml_physmem + r[0].from ||
	    os_mapping_of(uml_physmem + r[0].from, &lo, &hi) || lo != uml_physmem + r[0].from || hi != uml_physmem + r[0].to ||
	    os_mapping_of(uml_physmem + r[1].to - 1, &lo, &hi) || lo != uml_physmem + r[1].from || hi != uml_physmem + r[1].to ||
	    os_mapping_of(0, &lo, &hi) != -ENOENT)
		die("os_mapping_of()");
	real_host = true;
	huge_work_fn(NULL);
	real_host = false;
	um_host_huge_show(&out, "  ");
	if (!huge.done && huge.err == -EINVAL) {
		printf("skipped, this host cannot: image\n");
		return;
	}
	if (huge.split != 4 || huge.want != 12 || huge.done + huge.failed != huge.want)
		die("%lu of %lu pieces, %lu refused, %lu not whole", huge.done, huge.want, huge.failed, huge.split);
	for (i = 0; i < len; i += PAGE_SIZE)
		(void) *(volatile char *) (p + i);
	if (pmd_kb(uml_physmem, ram_end) != huge.done * 2048)
		die("%lu pieces done, but %lu KB in 2 MB pages", huge.done, pmd_kb(uml_physmem, ram_end));
	for (i = 0; i < len / 8; i++)
		if (((unsigned long *) p)[i] != i * 0x9e3779b97f4a7c15UL)
			die("changed at %#lx", i * 8);
	q = (struct iovec) { p + 0xa00000, 1 };
	if (process_vm_writev(getpid(), &l, 1, &q, 1, 0) == 1)
		die(".rodata may be written");
	printf("ok: image\n");
}
#define CB 16
static void collapse(void)
{
	unsigned long len = CB * SZ_2M, i, r = 0;
	int fd = memfd_create("ram", 0), w, err = 0, st;
	char *p = map_fd(ftruncate(fd, len) ? -1 : fd, len, room(len), PROT_READ | PROT_WRITE);
	volatile int *stop = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	pid_t pid[4];

	for (i = 0; i < len / 8; i++)
		((unsigned long *) p)[i] = i * 0x9e3779b97f4a7c15UL;
	for (w = 0; w < 4; w++)
		if (!(pid[w] = fork())) {
			/* 每页第 w 个 64 字节归这个进程：加一，读回来，别的地方不许变 */
			unsigned int n[CB * 512] = { 0 };
			unsigned long k = 0;

			rngs += w * 7919;
			while (!*stop) {
				unsigned long q = rnd(CB * 512);
				unsigned int *c = (unsigned int *) (p + q * PAGE_SIZE + w * 64);
				unsigned long o = q * 512 + 256 + rnd(256);

				if (!n[q])
					*c = 0;
				if (__atomic_load_n(c, __ATOMIC_SEQ_CST) != n[q])
					die("a write is lost: page %lu", q);
				__atomic_store_n(c, ++n[q], __ATOMIC_SEQ_CST);
				if (((unsigned long *) p)[o] != o * 0x9e3779b97f4a7c15UL)
					die("page %lu has changed", q);
				k++;
			}
			_exit(k < 1000);
		}
	usleep(100000);
	for (i = 0; i < CB; i++) {
		int e, t = 0;

		while ((e = os_collapse((unsigned long) p + i * SZ_2M, SZ_2M)) == -EAGAIN && t++ < 20)
			usleep(1000);
		if (e)
			err = e;
		else
			r++;
		usleep(10000);
	}
	usleep(100000);
	*stop = 1;
	for (w = 0; w < 4; w++) {
		waitpid(pid[w], &st, 0);
		if (st)
			die("a process beside it: %#x", st);
	}
	for (i = 0; i < len / 8; i++)
		if (i % 512 >= 256 && ((unsigned long *) p)[i] != i * 0x9e3779b97f4a7c15UL)
			die("changed at %#lx", i * 8);
	if (os_collapse((unsigned long) room(SZ_2M), SZ_2M) >= 0)
		die("no error for what is no memory of a file");
	printf("%s: collapse: %lu of %d pieces with 4 processes writing (%d)\n", r ? "ok" : "skipped, this host cannot", r, CB, err);
}
static unsigned long faults(void) { struct rusage u; getrusage(RUSAGE_SELF, &u); return u.ru_minflt; }
static void bench(void)
{
	unsigned long len = 144UL << 20, v[2];
	int fd = memfd_create("ram", 0), k, e;
	char *p = map_fd(ftruncate(fd, len) ? -1 : fd, len, room(len), PROT_READ | PROT_WRITE);
	unsigned long long t;

	memset(p, 1, len);
	for (k = 0; k < 2; k++) {
		int q[2];

		if (pipe(q))
			die("test: pipe");
		if (!fork()) {
			unsigned long f = faults(), i;

			t = now_ns();
			for (i = 0; i < 300; i++)
				((volatile char *) p)[rnd(len)]++;
			v[0] = (now_ns() - t) / 300;
			v[1] = faults() - f;
			_exit(write(q[1], v, sizeof(v)) != sizeof(v));
		}
		if (read(q[0], v, sizeof(v)) != sizeof(v))
			die("bench child");
		wait(NULL);
		printf("bench: a new process, 300 random writes in 144 MB, %s: %lu ns each, %lu host faults\n", k ? "2 MB pages" : "4 KB pages", v[0], v[1]);
		if (!k) {
			t = now_ns();
			for (unsigned long i = e = 0; i < len && !e; i += SZ_2M)
				e = os_collapse((unsigned long) p + i, SZ_2M);
			printf("bench: collapse of 144 MB: %llu us (%d)\n", (now_ns() - t) / 1000, e);
			if (e)
				return;
		}
	}
}
static void populate(void)
{
	unsigned long len = 64 * PAGE_SIZE, i, f;
	int fd = memfd_create("ram", 0), k;
	char *p = map_fd(ftruncate(fd, len) ? -1 : fd, len, room(len), PROT_READ | PROT_WRITE), *q = room(len), c = 7;
	struct iovec l = { &c, 1 }, r;
	struct os_populate_stats s;

	for (i = 0; i < len; i++)
		p[i] = i * 31 >> 3;
	os_populate((unsigned long) p, len);	/* 还没试过：什么都不做 */
	os_populate_stats(&s);
	if (s.calls || s.mode != -1)
		die("populate before it was tried");
	os_populate_prepare();
	os_populate_prepare();
	os_populate_stats(&s);
	for (k = 0; k < 3; k++) {
		static const int how[] = { 0, MADV_POPULATE_READ, MADV_POPULATE_WRITE };

		pop.mode = how[k];
		map_fd(fd, len, q, PROT_READ | PROT_WRITE);
		os_populate((unsigned long) q, len);
		f = faults();
		for (i = 0; i < len; i++)
			if (q[i] != (char) (i * 31 >> 3))
				die("populate changes the contents");
		f = faults() - f;
		if (k && f > 2)
			die("populate %d leaves %lu faults", how[k], f);
		/* 只读的还是只读的，没有权限的还是没有 */
		map_fd(fd, len, q, PROT_READ);
		os_populate((unsigned long) q, len);
		r = (struct iovec) { q, 1 };
		if (process_vm_writev(getpid(), &l, 1, &r, 1, 0) == 1)
			die("populate makes it writable");
		map_fd(fd, len, q, PROT_NONE);
		os_populate((unsigned long) q, len);
		if (process_vm_readv(getpid(), &l, 1, &r, 1, 0) == 1)
			die("populate makes it readable");
		munmap(q, len);
		os_populate((unsigned long) q, len);	/* 别的线程刚拆掉 */
	}
	printf("ok: populate: this host: mode %d, %lu %lu %lu ns a page\n", s.mode, s.ns[0], s.ns[1], s.ns[2]);
}
int main(int c, char **v)
{
	const char *w = c > 1 ? v[1] : "";

	setvbuf(stdout, NULL, _IONBF, 0);
	if (!strcmp(w, "pick")) pick();
	else if (!strcmp(w, "image")) image(&vmlinux[0]), image(&vmlinux[1]);
	else if (!strcmp(w, "collapse")) collapse();
	else if (!strcmp(w, "populate")) populate();
	else if (!strcmp(w, "bench")) bench();
	else return 2;
	return 0;
}
