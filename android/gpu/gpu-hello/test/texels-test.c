/* texels.h 的结论说得对不对（cause_of、fix_of）：不画画，直接填好「各格看到了什么」，看它怎么说。check.sh 编了就跑。
   画出来的那一头由 fake-hal.c 管；这里管的是碰巧才有、画起来等不到的那些情形。 */
#define main gpu_hello_main
#include "../gpu-hello.c"
#undef main

static int bad_n;
static struct txrun *cell(const char *name, bool many, int runs, int bad_runs, int frames, int ms)
{
	struct txrun *r = tx_add(name, K_GLYPH, 1, "");
	r->many = many, r->runs = runs, r->bad_runs = r->hits = r->bad_frames = r->skips = bad_runs;
	r->frames = r->due = r->upto = frames, r->upto_ms = ms, r->m.bw = 1, r->m.bh = 2;
	atomic_store(&r->m.ms, ms);
	r->read = RD_OK, r->cmp = bad_runs;
	return r;
}
static void cr(struct txrun *r, uint32_t v, int bad, int good)
{
	tally(r->cr, ARRAY(r->cr), v, true, bad), tally(r->cr, ARRAY(r->cr), v, false, good);
	if (good)
		add_val(&r->good[W_8816], v);
}
/* 故意写 0、写 1：各坏了几帧（共 60 帧），是不是那种坏法 */
static void flip(int zero, int one, bool same)
{
	for (int i = 0; i < 2; i++) {
		struct txrun *r = &tx->flip[i];
		const int n = i ? one : zero;
		r->due = r->frames = 60, r->bad_frames = n, r->m.bw = 1, r->read = RD_OK;
		*(same ? &r->skips : &r->odd) = n;
	}
}
static void want(const char *what, const char *cause, const char *fix)
{
	char b[24];
	const char *c = cause_of(b, sizeof(b)), *f = "";
	for (int i = 0; i < atomic_load(&tx->n); i++)
		if (!strcmp(tx->r[i].m.name, "mix.fix"))
			f = fix_of(&tx->r[i], c);
	if (strcmp(c, cause) || strcmp(f, fix))
		bad_n++, printf("FAIL %s：cause=%s fix=%s，应为 %s、%s\n", what, c, f, cause, fix);
	memset(tx, 0, sizeof(*tx));
}
/* 原样六个进程坏了 bad 个，坏的读到 v，好的读到 good；改过的四个，画了 fix 帧没坏 */
static struct txrun *usual(int bad, uint32_t v, uint32_t good, int fix)
{
	struct txrun *r = cell("mix.raw", true, 6, bad, 800, 60000);
	if (v != good)
		cr(r, v, bad, 0);
	cr(r, good, v == good ? bad : 0, 800 - bad);
	if (v != good)
		add_diff(r, 0x8816, v, good, bad);
	cell("mix.fix", true, 4, 0, fix, fix * 75);
	return r;
}

int main(void)
{
	struct txrun *r;
	static struct tx one;
	tx = &one;
	opt_glyph_only = true;

	usual(5, 0, 1, 3000), flip(60, 0, true);
	want("就是它，改法也画够了", "cr_cntl", "crcntl proof=flip");
	usual(5, 0, 1, 100), flip(60, 0, true);
	want("就是它，改过的画得太少", "cr_cntl", "untested");
	usual(5, 1, 0, 3000), flip(0, 60, true);
	want("反过来，1 才会坏", "cr_cntl", "untested");
	/* 审查时举的几种：乱写能弄坏，不等于平时就是它 */
	usual(5, 5, 5, 3000), flip(60, 0, false);
	want("写坏的坏法不一样，坏帧好帧读到一样的", "unread", "untested");
	usual(5, 0, 1, 3000), flip(60, 0, false);
	want("坏帧读到 0，写 0 坏成别的样子", "mixed", "untested");
	usual(5, 5, 5, 3000), flip(60, 0, true);
	want("坏帧好帧读到一样的", "mixed", "untested");
	usual(5, 1, 0, 3000), flip(60, 0, true);
	want("坏帧读到的是不会坏的那个值", "mixed", "untested");
	usual(3, 0, 1, 3000)->read = RD_BAD, flip(60, 0, true);
	want("寄存器不可信", "can_break:8816", "untested");
	usual(6, 0, 1, 3000)->read = RD_NONE, flip(60, 0, true);
	want("寄存器读不到，六个进程全坏、改过的四个全不坏", "can_break:8816", "crcntl proof=frames");
	r = usual(4, 5, 5, 3000), add_diff(r, 0x88f0, 7, 0, 4), add_val(&r->good[note_word(0x88f0)], 0), flip(60, 0, true);
	want("次次不同的是别的寄存器", "reg:88f0", "untested");
	r = usual(4, 0, 1, 3000), r->skips = 1, flip(60, 0, true);
	want("平时的坏法不是这一种", "other", "untested");
	r = cell("mix.raw", true, 6, 0, 800, 60000), cr(r, 1, 0, 800), cell("mix.fix", true, 4, 0, 3000, 200000), flip(60, 0, true);
	want("平时一次没坏", "can_break:8816", "untested");
	r = cell("mix.raw", true, 6, 2, 800, 60000), r->cmp = 0, cr(r, 1, 0, 500), cell("mix.fix", true, 4, 0, 100, 7500), flip(60, 0, true);
	want("坏的正好没抄，能弄坏", "can_break:8816", "untested");
	r = cell("mix.raw", true, 6, 2, 800, 60000), r->cmp = 0, cr(r, 1, 0, 500), flip(0, 0, true);
	want("坏的正好没抄", "not_caught", "");

	/* 写 0、写 1 都不坏 */
	usual(5, 5, 5, 9000), flip(0, 0, true);
	want("读到的都一样", "unread", "untested");
	usual(6, 0, 1, 9000), flip(0, 0, true);
	want("读到 0 才坏，写 0 却不坏", "mixed", "untested");
	usual(6, 3, 1, 9000), flip(0, 0, true);
	want("第三个值，坏的进程不像碰巧", "cr_cntl", "crcntl proof=frames");
	usual(3, 3, 1, 9000), flip(0, 0, true);
	want("第三个值，坏的进程可能是碰巧", "cr_cntl", "untested");
	usual(1, 3, 1, 9000), flip(0, 0, true);
	want("第三个值，只坏过一次", "once", "untested");

	/* 别的寄存器 */
#define F0(n, was) (r = usual(n, 1, 1, 9000), add_diff(r, 0x88f0, 5, 0, n), add_val(&r->good[note_word(0x88f0)], was), flip(0, 0, true))
	F0(1, 0);
	want("别的寄存器，只有一次", "once", "untested");
	F0(2, 0);
	want("别的寄存器，两次都是", "reg:88f0", "untested");
	F0(2, 5);
	want("好帧里也读到过这个值", "mixed", "untested");
	F0(3, 0), r = cell("probe.88f0", true, 1, 0, 60, 1000), snprintf(r->poke, sizeof(r->poke), "88f0:5");
	want("拿坏帧的值写了不坏", "mixed", "untested");
	F0(1, 0), r = cell("probe.88f0", true, 1, 60, 60, 1000), snprintf(r->poke, sizeof(r->poke), "88f0:5");
	want("只有一次，写了也坏", "reg:88f0", "untested");
	usual(3, 1, 1, 9000), flip(0, 0, true), r = cell("probe.88e8", true, 1, 60, 60, 1000), snprintf(r->poke, sizeof(r->poke), "88e8:1");
	want("碰巧能弄坏的别的寄存器", "mixed", "untested");
	F0(2, 0), add_diff(&tx->r[0], 0x88ea, 1, 0, 2);
	want("两个寄存器都不同", "mixed", "untested");
	F0(5, 1);
	for (int k = 2; k < 5; k++)
		add_val(&tx->r[0].good[note_word(0x88f0)], (uint32_t)k + 10), add_val(&tx->r[0].good[note_word(0x88f0)], (uint32_t)k + 20);
	want("好帧里的值多得记不下", "mixed", "untested");

	/* 同一个进程里坏很多次只算一次：审查时算的「十个进程碰巧两个坏」是三分之一的机会 */
	r = usual(2, 0, 1, 100000), r->hits = r->bad_frames = r->skips = 40, r->read = RD_NONE, flip(60, 0, true);
	want("两个进程里坏了四十次", "can_break:8816", "untested");
	/* 一个进程算到头一次坏 */
	r = cell("glyph.raw", false, 0, 1, 1000, 15000), r->first_at = 90, r->first_ms = 1200, one_run(r);
	if (r->upto != 90 || r->upto_ms != 1200 || r->runs != 1)
		bad_n++, printf("FAIL one_run\n");
	memset(tx, 0, sizeof(*tx));
	/* 最多那么长的六项，一个字也不能少 */
	r = cell("probe.8815", true, 1, 0, 1, 1);
	for (int k = 0; k < 6; k++)
		snprintf(r->poke + strlen(r->poke), sizeof(r->poke) - strlen(r->poke), "%s88f0:%x", k ? "," : "", 0xfedcba90u + (unsigned)k);
	if (strlen(r->poke) != 6 * 14 - 1 || strcmp(r->poke + strlen(r->poke) - 8, "fedcba95"))
		bad_n++, printf("FAIL poke 放不下六项\n");
	printf("%s\n", bad_n ? "有失败" : "ok");
	return bad_n != 0;
}
