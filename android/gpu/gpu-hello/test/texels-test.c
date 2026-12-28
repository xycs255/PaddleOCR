/* texels.h 的结论说得对不对（plant_of、other_of）：不画画，直接填好「各格看到了什么」，看它怎么说。check.sh 编了就跑。
   画出来的那一头由 fake-hal.c 管；这里管的是碰巧才有、画起来等不到的那些情形。 */
#define main gpu_hello_main
#include "../gpu-hello.c"
#undef main

static int bad_n;
static struct txrun *cell(const char *name, int frames, int bad)
{
	struct txrun *r = tx_add(name, K_GLYPH, 1, "");
	r->many = true, r->runs = 3, r->hits = bad > 0, r->bad_frames = r->skips = bad;
	r->frames = r->due = frames, r->m.bw = 1, r->m.bh = 2;
	atomic_store(&r->m.verdict, bad ? V_CORRUPT : V_CLEAN);
	r->read = RD_OK, r->cmp = bad;
	return r;
}
static struct txrun *raw, *fix;
/* 故意留 1 的两格：没改过的、改过的各有 60 帧，开头都读到 1，漏了几帧 */
static void plant2(int a, int b)
{
	raw = cell("plant.raw", 60, a), fix = cell("plant.fix", 60, b);
	raw->held = fix->held = 60, raw->held_skip = a, fix->held_skip = b;
}
static void want(const char *what, const char *plant, const char *cause, const char *cure, const char *other)
{
	char b[24];
	const char *w = NULL, *o = other_of(b, sizeof(b));
	const int p = plant_of(&w);
	if (strcmp(plants[p], plant) || strcmp(causes[p], cause) || strcmp(cures[p], cure) || strcmp(o, other) || (p == PL_SKIP && raw && !w))
		bad_n++, printf("FAIL %s：%s cause=%s fix=%s other=%s，应为 %s %s %s %s\n", what, plants[p], causes[p], cures[p], o, plant, cause, cure, other);
	memset(tx, 0, sizeof(*tx)), raw = fix = NULL;
}
#define SKIPPED "skip", "untested", "untested"

int main(void)
{
	struct txrun *r;
	static struct tx one;
	tx = &one;
	opt_glyph_only = true;

	want("一格也没跑", SKIPPED, "untested");
	plant2(60, 0), cell("long.busy", 500, 0), cell("long", 3000, 0);
	want("改好了，后面也没坏", "proven", "cntl4", "cntl4 proof=planted", "none");
	plant2(55, 0);
	want("没改过的有几帧没坏", "proven", "cntl4", "cntl4 proof=planted", "untested");
	plant2(60, 60), cell("long", 3000, 9);
	want("改过的照样坏", "useless", "cntl4", "none", "unknown");
	plant2(60, 1);
	want("改过的坏了一帧", "partly", "cntl4", "partly", "untested");
	/* 坏的那一帧开头读到的不是 1：不进 held，可是改过的坏了就是坏了 */
	plant2(60, 0), fix->bad_frames = 1;
	want("改过的在别的帧里坏了", "partly", "cntl4", "partly", "untested");
	plant2(60, 0), fix->bad_frames = fix->held_odd = 1;
	want("改过的坏成别的样子", "partly", "cntl4", "partly", "untested");

	/* 对照不成立：改过的没坏也不能算 */
	plant2(0, 0);
	want("留着 1 也不坏", "harmless", "not_cntl4", "untested", "untested");
	plant2(30, 0);
	want("时坏时不坏", "mixed", "mixed", "untested", "untested");
	plant2(0, 0), raw->held_odd = raw->bad_frames = 60;
	want("坏的样子不对", "mixed", "mixed", "untested", "untested");
	plant2(11, 0), raw->held = 11, raw->lost = 49;
	want("留的 1 多半变回去了", "healed", "healed", "untested", "untested");
	plant2(60, 0), fix->held = 0, fix->lost = 60;
	want("只有改过的那边变回去了：画对了不算", "healed", "healed", "untested", "untested");
	plant2(20, 0), raw->held = 20, raw->lost = 40;
	want("变回去过，可是读到 1 的也够多了", "proven", "cntl4", "cntl4 proof=planted", "untested");
	plant2(5, 0), raw->held = 5;
	want("画得太少", SKIPPED, "untested");
	plant2(60, 0), raw->runs = 1;
	want("没改过的只跑了一轮", SKIPPED, "untested");
	plant2(60, 0), raw->read = RD_BAD;
	want("寄存器不可信", "unread", "unknown", "untested", "untested");
	plant2(0, 0), raw->held = fix->held = 0, raw->blind = fix->blind = 60, raw->read = fix->read = RD_NONE;
	want("寄存器读不到", "unread", "unknown", "untested", "untested");
	plant2(60, 0), raw->m.bw = -1;
	want("没有分块", SKIPPED, "untested");
	plant2(60, 0), atomic_store(&fix->m.verdict, V_HANG);
	want("改过的卡死了", SKIPPED, "untested");
	plant2(60, 0), fix->cut = true;
	want("改过的画到一半停了", SKIPPED, "untested");
	plant2(60, 0), raw->cut = true;
	want("没改过的到第三轮才卡死，前面够了", "proven", "cntl4", "cntl4 proof=planted", "untested");
	plant2(10, 0), raw->held = 10, raw->runs = 1, raw->cut = true;
	want("没改过的头一轮就卡死", SKIPPED, "untested");

	/* 后面自己画的那一段坏了，是什么引起的 */
#define LONG(n) (plant2(60, 0), r = cell("long", 3000, n), add_val(&r->good[note_word(0x8815)], 0))
#define PROVEN "proven", "cntl4", "cntl4 proof=planted"
	LONG(3), add_diff(r, 0x8815, 5, 0, 3);
	want("次次都是这个寄存器不同", PROVEN, "reg:8815");
	LONG(3), add_diff(r, 0x8815, 5, 0, 2);
	want("有一次不是它", PROVEN, "unknown");
	LONG(3), add_diff(r, 0x8815, 5, 0, 3), add_val(&r->good[note_word(0x8815)], 5);
	want("好帧里也读到过这个值", PROVEN, "unknown");
	LONG(3), add_diff(r, 0x8815, 5, 0, 3), add_diff(r, 0x88ea, 1, 0, 3);
	want("两个寄存器都不同", PROVEN, "unknown");
	LONG(3), add_diff(r, 0x8815, 5, 0, 3), r->read = RD_BAD;
	want("寄存器不可信，说不出是哪个", PROVEN, "unknown");
	LONG(3), r->skips = 1;
	want("坏的样子不是这一种", PROVEN, "odd");
	LONG(3), r->cmp = 0;
	want("坏的正好没抄", PROVEN, "unknown");
	LONG(3), add_diff(r, 0x8815, 5, 0, 3);
	for (int k = 0; k < 5; k++)
		add_val(&r->good[note_word(0x8815)], (uint32_t)k + 10);
	want("好帧里的值多得记不下", PROVEN, "unknown");
	LONG(0), cell("long.busy", 100, 2);
	want("只有旁边在画的时候坏", PROVEN, "gap");
	LONG(0), r = cell("long.busy", 100, 2), add_val(&r->good[note_word(0x8815)], 0), add_diff(r, 0x8815, 5, 0, 2);
	want("只有旁边在画的时候坏，可是看得出是另一个寄存器", PROVEN, "reg:8815");
	LONG(0), r = cell("long.busy", 100, 2), r->skips = 0;
	want("只有旁边在画的时候坏，坏的样子不是这一种", PROVEN, "odd");
	LONG(3), cell("long.busy", 100, 2);
	want("自己画也坏：不能赖那一点空当", PROVEN, "unknown");
	LONG(3), r->late = r->late_bad = 1;
	want("坏的那帧，写回后那份读到了 1", PROVEN, "gap");
	LONG(3), r->late = 1;
	want("读到了 1 的那帧没坏", PROVEN, "unknown");
	raw = NULL, cell("long", 3000, 0), cell("long.busy", 100, 2);
	want("改没改好都没比出来，不说空当", SKIPPED, "unknown");

	printf("%s\n", bad_n ? "有失败" : "ok");
	return bad_n != 0;
}
