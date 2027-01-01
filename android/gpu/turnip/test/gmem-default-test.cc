// 补丁 0004、0008、0009、0016、0017、0018、0019 合起来的规矩：哪种芯片、哪些 TU_DEBUG 词走分块渲染，每块写不写 RB_RESOLVE_GMEM_BUFFER_CNTL（0x88e6）、
// RB_RESOLVE_CR_CNTL（0x8816）和 RB_RESOLVE_CNTL_4（0x88f0），写回之前三个再写一次；哪种芯片在命令缓冲开头和被抢占以后回来时也写；TU_RB_POKE 认哪些写法。
// 被测的几个函数由 ../check.sh 从打好补丁的 tu_cmd_buffer.cc 里原样剪出来（gmem-default.inc），这里只补它们用到的类型。
// 只看驱动写出的命令对不对；画面对不对只有手机知道。

#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include <vector>

#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#include "tu_debug.inc" /* enum tu_debug_flags，从 tu_util.h 剪出来 */
static uint64_t dbg;
#define TU_DEBUG(name) ((dbg & TU_DEBUG_##name) != 0)
#define MAX_HW_SCALED_VIEWS 6

enum chip { A6XX = 6, A7XX = 7, A8XX = 8 };
struct fd_dev_info { uint8_t chip; uint32_t tile_align_w; };
struct fd_dev_id { uint64_t gpu_id, chip_id; };
struct tu_physical_device { struct fd_dev_id dev_id; const struct fd_dev_info *info; };

/* 驱动挑模式时看的东西。都是「没有妨碍分块的事」；autotune 恒答 sysmem，被问到就记下来 */
struct extent { uint32_t width, height; };
struct tu_vsc_config { bool binning_possible, binning_useful; };
struct tu_tiling_config { bool possible; struct tu_vsc_config vsc; };
struct tu_autotune {
	enum class render_mode { SYSMEM, GMEM };
	typedef void *rp_ctx_t;
	typedef int rp_key_opt;
	int asked;
	render_mode get_optimal_mode(struct tu_cmd_buffer *, rp_ctx_t *, rp_key_opt) { asked++; return render_mode::SYSMEM; }
};
struct tu_device { struct tu_physical_device *physical_device; struct tu_autotune *autotune; };
struct tu_cmd_buffer {
	struct tu_device *device;
	struct {
		const struct tu_tiling_config *tiling;
		bool per_layer_render_area, prim_generated_query_running_before_rp;
		struct { struct extent extent; } render_areas[1];
		struct { bool has_tess, disable_gmem, xfb_used, has_prim_generated_query_in_rp; const char *gmem_disable_reason; } rp;
	} state;
};
static unsigned tu_fdm_num_layers(struct tu_cmd_buffer *) { return 1; }
static const struct tu_vsc_config *tu_vsc_config(struct tu_cmd_buffer *, const struct tu_tiling_config *t) { return &t->vsc; }

struct tu_cs { struct tu_device *device; std::vector<uint32_t> regs, vals; };
static void tu_cs_emit_pkt4(struct tu_cs *cs, uint32_t reg, uint32_t n) { for (uint32_t i = 0; i < n; i++) cs->regs.push_back(reg + i); }
static void tu_cs_emit(struct tu_cs *cs, uint32_t v) { cs->vals.push_back(v); }
static void tu_cs_emit_write_reg(struct tu_cs *cs, uint16_t reg, uint32_t v) { tu_cs_emit_pkt4(cs, reg, 1), tu_cs_emit(cs, v); }

/* 条件执行：三个字的包头，里面的照写 */
#define CP_COND_REG_EXEC_0_MODE(m) 0
#define CP_COND_REG_EXEC_0_BR 1u
static int cond_open;
static void tu_cond_exec_start(struct tu_cs *, uint32_t flags) { cond_open += flags == CP_COND_REG_EXEC_0_BR ? 1 : 100; }
static void tu_cond_exec_end(struct tu_cs *) { cond_open--; }

#include "rb-poke.inc" /* TU_RB_POKE：结构从 tu_util.h、解析从 tu_util.cc 剪出来 */

#include "gmem-default.inc"

static int bad, checks;
#define CHECK(c, ...) do { checks++; if (!(c)) { bad++; printf("不对：" __VA_ARGS__); printf("（%s）\n", #c); } } while (0)

/* 芯片：编号照 freedreno_devices.py。a830drm 是桌面内核报的那种写法，a830old、a830next 是编的，都没试过。gmem = 默认就分块 */
static const struct { const char *name; uint64_t id; struct fd_dev_info info; bool gmem; } gpus[] = {
	{ "a830", 0x44050001, { 8, 96 }, true }, { "a830drm", 0xffff44050000, { 8, 96 }, false }, { "a830old", 0x44050000, { 8, 96 }, false },
	{ "a830next", 0x44050002, { 8, 96 }, false }, { "a829", 0x44030a20, { 8, 64 }, false }, { "a840", 0xffff44050A31, { 8, 96 }, false },
	{ "a810", 0xffff44010000, { 8, 32 }, false }, { "a750", 0x43051401, { 7, 96 }, false }, { "a740", 0x43050a01, { 7, 96 }, false },
};

enum { SYS, GM, TUNE };
/* 画的东西：平常的；四种分不了块的；分得了、但块太多又没有硬件分拣，驱动自己挑时会嫌慢的 */
enum { PLAIN, NO_FIT, EMPTY, TESS, STOPPED, MANY_BINS, SHAPES };
struct result { int mode; std::vector<uint32_t> bin, direct, cr, c4, store, store_e6, store_cr; bool resume; };
/* bin / direct：一块之前、直接画进内存的通道之前，往 0x88e6 写了什么；cr、c4：一块之前往 0x8816、0x88f0 写了什么；store、store_e6、store_cr：写回之前往 0x88f0、0x88e6、0x8816 写了什么；resume：命令缓冲开头、抢占回来时写不写 */
static struct result ask(unsigned g, uint64_t flags, int shape = PLAIN)
{
	struct tu_physical_device p = { { 0, gpus[g].id }, &gpus[g].info };
	struct tu_autotune at = {};
	struct tu_device d = { &p, &at };
	const struct tu_tiling_config t = { shape != NO_FIT, { shape != MANY_BINS, true } };
	struct tu_cmd_buffer cmd = {};
	struct tu_cs a = { &d, {}, {} }, b = { &d, {}, {} }, s = { &d, {}, {} }, m = { &d, {}, {} };
	tu_autotune::rp_ctx_t ctx = NULL;
	struct result r;
	cmd.device = &d, cmd.state.tiling = &t;
	cmd.state.render_areas[0].extent = { 1296, shape == EMPTY ? 0u : 2852u };
	cmd.state.rp.has_tess = shape == TESS, cmd.state.rp.disable_gmem = shape == STOPPED;
	dbg = flags;
	r.mode = use_sysmem_rendering(&cmd, &ctx, 0) ? SYS : GM;
	if (at.asked)
		r.mode = TUNE;
	tu8_emit_leftover_regs(&a, 1344, 1440);
	tu8_emit_leftover_regs(&b, 0, 0);
	tu8_emit_resolve_regs(&s);
	/* 抢占回来时跑的那一段：写的和写回之前一模一样，只在画的那条线上跑，不超过留的地方（3 + 2 × (3 + TU_RB_POKES) 个字） */
	r.resume = tu8_restores_resolve_regs(&p);
	tu8_emit_resolve_amble(&m);
	CHECK(m.regs == s.regs && m.vals == s.vals && !cond_open && m.regs.size() <= 3 + TU_RB_POKES, "%s：抢占回来时写的不对", gpus[g].name);
	CHECK(a.regs.size() == a.vals.size() && b.regs.size() == b.vals.size() && s.regs.size() == s.vals.size(), "%s：包头和内容对不上", gpus[g].name);
	for (size_t i = 0; i < a.regs.size(); i++)
		if (a.regs[i] == 0x88e6)
			r.bin.push_back(a.vals[i]);
		else if (a.regs[i] == 0x8816)
			r.cr.push_back(a.vals[i]);
		else if (a.regs[i] == 0x88f0)
			r.c4.push_back(a.vals[i]);
		else
			CHECK(flags & (TU_DEBUG_RESOLVE_DIM | TU_DEBUG_FOVEAT0), "%s：没要求就写了 %x", gpus[g].name, a.regs[i]);
	for (size_t i = 0; i < b.regs.size(); i++) {
		if (b.regs[i] == 0x88e6)
			r.direct.push_back(b.vals[i]);
		CHECK(b.regs[i] != 0x8816 && b.regs[i] != 0x88f0, "%s：直接画到内存的通道里写了 %x", gpus[g].name, b.regs[i]);
	}
	for (size_t i = 0; i < s.regs.size(); i++)
		if (s.regs[i] == 0x88f0)
			r.store.push_back(s.vals[i]);
		else if (s.regs[i] == 0x88e6)
			r.store_e6.push_back(s.vals[i]);
		else if (s.regs[i] == 0x8816)
			r.store_cr.push_back(s.vals[i]);
		else
			CHECK(tu_rb_poke_count, "%s：写回之前没要求就写了 %x", gpus[g].name, s.regs[i]);
	return r;
}

int main(void)
{
	typedef std::vector<uint32_t> V;
	const V none, zero = { 0 }, one = { 1 };
	for (unsigned g = 0; g < ARRAY_SIZE(gpus); g++) {
		const char *n = gpus[g].name;
		const bool a8 = gpus[g].info.chip == 8, sliced = a8 && gpus[g].info.tile_align_w > 32;
		struct result r = ask(g, 0);
		/* 多片的 A8xx 只放开了 0x44050001 这一个编号（补丁 0018），别的编号，同是 830 的也算，仍直接画到内存 */
		CHECK(r.mode == (gpus[g].gmem ? GM : sliced ? SYS : TUNE), "%s：默认的模式是 %d", n, r.mode);
		CHECK(r.bin == (sliced ? zero : none) && r.direct == none, "%s：默认写的不对", n);
		/* 放开的那个，留空和填 gmem 一样：能分块的都分，分不了的才不分，都不去问 autotune；写的寄存器也一样 */
		for (int s = 0; s < SHAPES; s++) {
			const struct result def = ask(g, 0, s), gm = ask(g, TU_DEBUG_GMEM, s);
			const bool can = s == PLAIN || s == MANY_BINS;
			CHECK(gm.mode == (can ? GM : SYS), "%s：gmem 画第 %d 种", n, s);
			CHECK(!gpus[g].gmem || (def.mode == gm.mode && def.bin == gm.bin && def.direct == gm.direct && def.cr == gm.cr && def.c4 == gm.c4 && def.store == gm.store),
			      "%s：第 %d 种，留空和 gmem 不一样", n, s);
			CHECK(gpus[g].gmem || !sliced || def.mode == SYS, "%s：第 %d 种，没放开的分了块", n, s);
			CHECK(ask(g, TU_DEBUG_SYSMEM, s).mode == SYS, "%s：sysmem 画第 %d 种", n, s);
		}
		/* 退路：和没有 0009 时一样，什么都不多写 */
		r = ask(g, TU_DEBUG_SYSMEM);
		CHECK(r.mode == SYS && r.direct == none, "%s：sysmem", n);
		CHECK(ask(g, TU_DEBUG_SYSMEM | TU_DEBUG_GMEM).mode == SYS, "%s：sysmem 该比 gmem 优先", n);
		r = ask(g, TU_DEBUG_GMEM);
		CHECK(r.mode == GM && r.bin == (sliced ? zero : none) && r.direct == none, "%s：gmem", n);
		/* 含义不变：哪种通道都写 */
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_RESOLVE_CNTL);
		CHECK(r.mode == GM && r.bin == zero && r.direct == zero, "%s：gmem,resolvecntl", n);
		/* 对照：模式不变，只是不写 */
		r = ask(g, TU_DEBUG_NO_RESOLVE_CNTL);
		CHECK(r.mode == ask(g, 0).mode && r.bin == none && r.direct == none, "%s：noresolvecntl", n);
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_RESOLVE_CNTL | TU_DEBUG_NO_RESOLVE_CNTL);
		CHECK(r.mode == GM && r.bin == none && r.direct == none, "%s：两个都写了，noresolvecntl 优先", n);
		/* 故意弄错的那个照旧弄错；通道完了（宽高 0）要改回 0 */
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_RESOLVE_FULL);
		CHECK(r.bin == one && r.direct == zero, "%s：resolvefull", n);
		r = ask(g, TU_DEBUG_RESOLVE_FULL | TU_DEBUG_RESOLVE_CNTL);
		CHECK(r.bin == zero && r.direct == zero, "%s：resolvefull,resolvecntl", n);
		/* 0016：分块时每一块之前写 0x8816 = 1，只管多片的 A8xx；nocrcntl 不写，和以前一样 */
		CHECK(ask(g, TU_DEBUG_GMEM).cr == (sliced ? one : none), "%s：8816", n);
		CHECK(ask(g, TU_DEBUG_GMEM | TU_DEBUG_NO_CR_CNTL).cr == none, "%s：nocrcntl", n);
		/* 0017：每一块之前、写回之前都写 0x88f0 = 0，也只管多片的 A8xx；nocntl4 两处都不写，和以前一样。两个词各管各的 */
		r = ask(g, TU_DEBUG_GMEM);
		CHECK(r.c4 == (sliced ? zero : none) && r.store == r.c4, "%s：88f0", n);
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_NO_CNTL4);
		CHECK(r.c4 == none && r.store == none && r.cr == (sliced ? one : none), "%s：nocntl4", n);
		CHECK(ask(g, TU_DEBUG_GMEM | TU_DEBUG_NO_CR_CNTL).c4 == (sliced ? zero : none), "%s：nocrcntl 不该管 88f0", n);
		/* 0019：写回之前三个都再写一次，和每块开头写的一样；故意弄错的（resolvefull）那时不能被改回去 */
		for (const uint64_t f : { (uint64_t) 0, (uint64_t) TU_DEBUG_NO_RESOLVE_CNTL, (uint64_t) TU_DEBUG_NO_CR_CNTL, (uint64_t) TU_DEBUG_NO_CNTL4 }) {
			r = ask(g, TU_DEBUG_GMEM | f);
			CHECK(r.store_e6 == r.bin && r.store_cr == r.cr && r.store == r.c4, "%s：写回之前写的和每块开头不一样（%llx）", n, (unsigned long long) f);
		}
		CHECK(ask(g, TU_DEBUG_GMEM | TU_DEBUG_RESOLVE_FULL).store_e6 == none, "%s：resolvefull 写回之前被改了", n);
		/* noresume：和 0017 时一样，只有 0x88f0 */
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_NO_RESUME);
		CHECK(r.store_e6 == none && r.store_cr == none && r.store == (sliced ? zero : none) && r.bin == (sliced ? zero : none) && r.cr == (sliced ? one : none) && !r.resume, "%s：noresume", n);
		/* 命令缓冲开头、抢占回来：只管分块画的那些。直接画到内存的（默认的别的型号、填了 sysmem 的）不多写 */
		CHECK(ask(g, 0).resume == gpus[g].gmem, "%s：默认时抢占回来写不写", n);
		CHECK(ask(g, TU_DEBUG_GMEM).resume == sliced, "%s：gmem 时抢占回来写不写", n);
		CHECK(!ask(g, TU_DEBUG_SYSMEM).resume && !ask(g, TU_DEBUG_SYSMEM | TU_DEBUG_GMEM).resume, "%s：sysmem 时抢占回来不该写", n);
		/* 抄寄存器的那个词自己不多写 */
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_RBNOTE);
		CHECK(r.cr == (sliced ? one : none) && r.c4 == (sliced ? zero : none), "%s：rbnote", n);
		/* 故意写的排在最后，压得过驱动自己写的；直接画到内存的通道里不写（ask 里查了） */
		tu_rb_poke_count = 0, tu_rb_poke_init("8816:0");
		CHECK(ask(g, TU_DEBUG_GMEM).cr == (sliced ? V{ 1, 0 } : zero), "%s：TU_RB_POKE", n);
		CHECK(ask(g, TU_DEBUG_GMEM | TU_DEBUG_NO_CR_CNTL).cr == zero, "%s：nocrcntl 加 TU_RB_POKE", n);
		/* 写回之前那一次也要压得过，不然故意弄坏的对照弄不坏 */
		tu_rb_poke_count = 0, tu_rb_poke_init("88f0:1");
		r = ask(g, TU_DEBUG_GMEM);
		CHECK(r.c4 == (sliced ? V{ 0, 1 } : one) && r.store == r.c4, "%s：TU_RB_POKE=88f0:1", n);
		r = ask(g, TU_DEBUG_GMEM | TU_DEBUG_NO_CNTL4);
		CHECK(r.c4 == one && r.store == one, "%s：nocntl4 加 TU_RB_POKE", n);
		tu_rb_poke_count = 0;
	}
	/* 只认名单里的寄存器，最多 6 个；写坏了就停在那里 */
	static const struct { const char *in; unsigned n; uint32_t reg, value; } pokes[] = {
		{ NULL, 0, 0, 0 }, { "", 0, 0, 0 }, { "8816:1", 1, 0x8816, 1 }, { "88f0:1,8816:ff", 2, 0x8816, 0xff }, { "8811:1,8815:2", 1, 0x8815, 2 }, { "18816:1", 0, 0, 0 },
		{ "8816", 0, 0, 0 }, { "8816:1;8815:2", 1, 0x8816, 1 }, { "8816:1,", 1, 0x8816, 1 }, { "8816:1,8816:2,8816:3,8816:4,8816:5,8816:6,8816:7", 6, 0x8816, 6 } };
	for (unsigned i = 0; i < ARRAY_SIZE(pokes); i++) {
		tu_rb_poke_count = 0, tu_rb_poke_init(pokes[i].in);
		CHECK(tu_rb_poke_count == pokes[i].n, "TU_RB_POKE「%s」：认出 %u 个", pokes[i].in ? pokes[i].in : "没有", tu_rb_poke_count);
		if (tu_rb_poke_count && tu_rb_poke_count == pokes[i].n)
			CHECK(tu_rb_poke[pokes[i].n - 1].reg == pokes[i].reg && tu_rb_poke[pokes[i].n - 1].value == pokes[i].value, "TU_RB_POKE「%s」", pokes[i].in);
	}
	printf("gmem-default-test: %d 项检查，%d 项不对\n", checks, bad);
	return bad != 0;
}
