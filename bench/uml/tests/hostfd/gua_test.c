/*
 * 设备地址窗口的另一半：普通 mmap 永远选不进窗口（内核 arch/um/kernel/hostdev.c）的主机侧测试。
 *
 * check-hostfd.sh 把 hostdev.c 里 CONFIG_UML_KGSLPT 那一段原样抠出来放进 hostdev_window.inc，这里给它垫上
 * 一个小地址空间（256 页，一页算 1）和照 mm/mmap.c 写的通用查找，随机铺映射、随机要地址，和逐格搜的答案对：
 *   返回的地方是空的、不碰窗口；通用查找的答案本来就在窗口外时一字不改；窗口外真的没地方才许说 -ENOMEM；
 *   MAP_FIXED 碰到窗口一律 -ENOMEM；设备自己的查找只落在窗口里。窗口关着时和通用查找完全一样。
 */
#include <errno.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <devwin.h>

unsigned long um_devwin_start, um_devwin_end;

#define PAGE_SIZE		1UL
#define PAGE_ALIGN(x)		(x)
static unsigned long task_size = 256;
#define TASK_SIZE		task_size
#define TASK_UNMAPPED_BASE	8UL
#define UM_DEVWIN_START		64ULL
#define UM_DEVWIN_END		100ULL
#define UM_HOSTDEV_MAX		20UL
#define MAP_FIXED		0x10
#define VM_UNMAPPED_AREA_TOPDOWN 1
#define IS_ERR_VALUE(x)		((unsigned long) (x) >= (unsigned long) -4095)
#define min(a, b)		((a) < (b) ? (a) : (b))
#define max(a, b)		((a) > (b) ? (a) : (b))
#define likely(x)		(x)
#define __init
#define pr_info(...)		do { } while (0)
#define pr_warn(...)		(warned++)
#define early_param(n, f)	static int (*early_##f)(char *) = f; static const char *early_name = n
typedef unsigned long vm_flags_t;

static int warned, layout_on = 1;
static bool cohost_layout_is_on(void) { return layout_on; }

/* 和内核的 kstrtobool 一样的几种写法 */
static int kstrtobool(const char *s, bool *r)
{
	switch (s[0]) {
	case 'y': case 'Y': case 't': case 'T': case '1': *r = true; return 0;
	case 'n': case 'N': case 'f': case 'F': case '0': *r = false; return 0;
	case 'o': case 'O':
		if (s[1] == 'n' || s[1] == 'N') { *r = true; return 0; }
		if (s[1] == 'f' || s[1] == 'F') { *r = false; return 0; }
	}
	return -EINVAL;
}

struct file { int dummy; };
struct vm_area_struct { int dummy; };
static struct mm_struct { unsigned long mmap_base; } the_mm;
static struct { struct mm_struct *mm; } the_task = { &the_mm }, *current = &the_task;

#define PAGES 256
static char used[PAGES];

static bool is_free(unsigned long a, unsigned long n)
{
	if (a + n < a || a + n > PAGES)
		return false;
	while (n--)
		if (used[a++])
			return false;
	return true;
}

static struct vm_area_struct *find_vma_intersection(struct mm_struct *mm, unsigned long a, unsigned long e)
{
	static struct vm_area_struct v;

	(void) mm;
	return is_free(a, e - a) ? NULL : &v;
}

struct vm_unmapped_area_info { unsigned long flags, length, low_limit, high_limit; };

static unsigned long vm_unmapped_area(struct vm_unmapped_area_info *i)
{
	unsigned long a;

	if (i->high_limit < i->length)
		return -ENOMEM;
	if (i->flags) {
		for (a = i->high_limit - i->length + 1; a-- > i->low_limit;)
			if (is_free(a, i->length))
				return a;
	} else {
		for (a = i->low_limit; a + i->length <= i->high_limit; a++)
			if (is_free(a, i->length))
				return a;
	}
	return -ENOMEM;
}

/* mm/mmap.c 的两个通用查找，去掉这里没有的（大页、影子栈） */
static unsigned long generic(unsigned long addr, unsigned long len, unsigned long flags, bool down)
{
	struct vm_unmapped_area_info info = { .length = len };

	if (len > TASK_SIZE)
		return -ENOMEM;
	if (flags & MAP_FIXED)
		return addr;
	if (addr && TASK_SIZE - len >= addr && is_free(addr, len))
		return addr;
	if (down) {
		info.flags = VM_UNMAPPED_AREA_TOPDOWN;
		info.low_limit = PAGE_SIZE;
		info.high_limit = current->mm->mmap_base;
		addr = vm_unmapped_area(&info);
		if (!IS_ERR_VALUE(addr))
			return addr;
		info.flags = 0;
		info.low_limit = TASK_UNMAPPED_BASE;
	} else {
		info.low_limit = current->mm->mmap_base;
	}
	info.high_limit = TASK_SIZE;
	return vm_unmapped_area(&info);
}
#define generic_get_unmapped_area(f, a, l, p, fl, vf)		((void) (f), (void) (p), (void) (vf), generic(a, l, fl, false))
#define generic_get_unmapped_area_topdown(f, a, l, p, fl, vf)	((void) (f), (void) (p), (void) (vf), generic(a, l, fl, true))

#pragma GCC diagnostic ignored "-Wunused-parameter"
#pragma GCC diagnostic ignored "-Wsign-compare"
#include "hostdev_window.inc"

static long round_;
#define CHECK(c) do { if (!(c)) { printf("FAIL %s:%d: %s (轮 %ld)\n", __FILE__, __LINE__, #c, round_); exit(1); } } while (0)
static unsigned long rnd(unsigned long n) { return (unsigned long) random() % n; }

/* 窗口外、普通映射可以去的地方（自下而上只从 mmap_base 起）还有没有 */
static bool any_place(unsigned long len, bool down)
{
	unsigned long a;

	for (a = down ? PAGE_SIZE : current->mm->mmap_base; a + len <= TASK_SIZE; a++) {
		if (um_hits_devwin(a, a + len) || !is_free(a, len))
			continue;
		/* 自上而下时，跨着 mmap_base 又够到 TASK_UNMAPPED_BASE 以下的空档，通用查找也不要 */
		if (down && a < TASK_UNMAPPED_BASE && a + len > current->mm->mmap_base)
			continue;
		return true;
	}
	return false;
}

static void rounds(long n)
{
	long moved = 0, full = 0, dev = 0, devfull = 0;

	for (round_ = 0; round_ < n; round_++) {
		unsigned long len = 1 + rnd(rnd(3) ? 12 : 120), hint = rnd(3) ? 0 : 1 + rnd(255), a, g, r;
		int dens = rnd(12), down = rnd(2), fixed = !rnd(6);
		unsigned long flags = fixed ? MAP_FIXED : 0;

		memset(used, 0, sizeof(used));
		for (a = 0; a < PAGES;) {
			unsigned long k = 1 + rnd(20), u = (int) rnd(12) < dens;

			while (k-- && a < PAGES)
				used[a++] = u;
		}
		the_mm.mmap_base = down ? (rnd(3) ? 200 : 2 + rnd(250)) : TASK_UNMAPPED_BASE + rnd(4);

		um_devwin_start = um_devwin_end = 0;
		g = generic(hint, len, flags, down);
		r = down ? arch_get_unmapped_area_topdown(NULL, hint, len, 0, flags, 0) :
			   arch_get_unmapped_area(NULL, hint, len, 0, flags, 0);
		CHECK(r == g);
		CHECK((long) um_hostdev_get_unmapped_area(NULL, hint, len, 0, flags) == -ENODEV);

		CHECK(!early_devwin_setup(NULL));
		CHECK(um_devwin_start == 64 && um_devwin_end == 100);
		r = down ? arch_get_unmapped_area_topdown(NULL, hint, len, 0, flags, 0) :
			   arch_get_unmapped_area(NULL, hint, len, 0, flags, 0);
		if (IS_ERR_VALUE(g) || !um_hits_devwin(g, g + len)) {
			CHECK(r == g);
		} else if (fixed) {
			CHECK((long) r == -ENOMEM);
		} else if (IS_ERR_VALUE(r)) {
			CHECK((long) r == -ENOMEM && !any_place(len, down));
			full++;
		} else {
			CHECK(r && is_free(r, len) && r + len <= TASK_SIZE && !um_hits_devwin(r, r + len));
			moved++;
		}

		/* 设备的 */
		r = um_hostdev_get_unmapped_area(NULL, hint, len, 0, flags);
		if (fixed && len <= UM_HOSTDEV_MAX) {
			CHECK(um_in_devwin(hint, hint + len) ? r == hint : (long) r == -ENOMEM);
		} else if (IS_ERR_VALUE(r)) {
			CHECK((long) r == -ENOMEM);
			for (a = 64; len <= UM_HOSTDEV_MAX && a + len <= 100; a++)
				CHECK(!is_free(a, len));
			devfull++;
		} else {
			CHECK(um_in_devwin(r, r + len) && is_free(r, len));
			if (um_in_devwin(hint, hint + len) && is_free(hint, len))
				CHECK(r == hint);
			dev++;
		}
	}
	CHECK(moved > n / 50 && full > n / 1000 && dev > n / 20 && devfull > n / 20);
	printf("ok: 找地址 %ld 轮（让开窗口 %ld，窗口外没地方 %ld；设备：放下 %ld，放不下 %ld）\n", n, moved,
	       full, dev, devfull);
}

static void setup(void)
{
	static const struct { const char *arg; int on; } t[] = {
		{ "1", 1 }, { "0", 0 }, { NULL, 1 }, { "on", 1 }, { "off", 0 }, { "y", 1 }, { "n", 0 },
	};
	char b[8];

	round_ = -1;
	CHECK(!strcmp(early_name, "kgslpt"));
	for (size_t i = 0; i < sizeof(t) / sizeof(t[0]); i++) {
		if (t[i].arg)
			strcpy(b, t[i].arg);
		CHECK(!early_devwin_setup(t[i].arg ? b : NULL));
		CHECK((um_devwin_end == 100) == t[i].on && !um_devwin_start == !t[i].on);
	}
	/* 后一个参数说了算 */
	early_devwin_setup(strcpy(b, "1"));
	early_devwin_setup(strcpy(b, "0"));
	CHECK(!um_devwin_start && !um_devwin_end && !warned);
	layout_on = 0;
	early_devwin_setup(NULL);
	CHECK(!um_devwin_end && warned == 1);
	layout_on = 1;
	task_size = 199;
	early_devwin_setup(NULL);
	CHECK(!um_devwin_end && warned == 2);
	task_size = 256;
	printf("ok: kgslpt= 的各种写法\n");
}

int main(int argc, char **argv)
{
	srandom(argc > 1 ? strtoul(argv[1], NULL, 0) : 1);
	setup();
	rounds(argc > 2 ? atol(argv[2]) : 300000);
	return 0;
}
