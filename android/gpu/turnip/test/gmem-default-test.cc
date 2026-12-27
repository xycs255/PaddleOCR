// 补丁 0004、0008、0009 合起来的规矩：哪种芯片、哪些 TU_DEBUG 词走分块渲染，每块写不写 RB_RESOLVE_GMEM_BUFFER_CNTL。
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

#include "gmem-default.inc"

static int bad, checks;
#define CHECK(c, ...) do { checks++; if (!(c)) { bad++; printf("不对：" __VA_ARGS__); printf("（%s）\n", #c); } } while (0)

/* 芯片：编号照 freedreno_devices.py。a830drm 是桌面内核报的那种写法，没试过 */
static const struct { const char *name; uint64_t id; struct fd_dev_info info; } gpus[] = {
	{ "a830", 0x44050001, { 8, 96 } }, { "a830drm", 0xffff44050000, { 8, 96 } }, { "a830next", 0x44050002, { 8, 96 } }, { "a829", 0x44030a20, { 8, 64 } },
	{ "a840", 0xffff44050A31, { 8, 96 } }, { "a810", 0xffff44010000, { 8, 32 } }, { "a750", 0x43051401, { 7, 96 } }, { "a740", 0x43050a01, { 7, 96 } },
};

enum { SYS, GM, TUNE };
struct result { int mode; std::vector<uint32_t> bin, direct; };
/* bin / direct：一块之前、直接画进内存的通道之前，往 0x88e6 写了什么 */
static struct result ask(unsigned g, uint64_t flags)
{
	struct tu_physical_device p = { { 0, gpus[g].id }, &gpus[g].info };
	struct tu_autotune at = {};
	struct tu_device d = { &p, &at };
	static const struct tu_tiling_config t = { true, { true, true } };
	struct tu_cmd_buffer cmd = {};
	struct tu_cs a = { &d, {}, {} }, b = { &d, {}, {} };
	tu_autotune::rp_ctx_t ctx = NULL;
	struct result r;
	cmd.device = &d, cmd.state.tiling = &t;
	cmd.state.render_areas[0].extent = { 1296, 2852 };
	dbg = flags;
	r.mode = use_sysmem_rendering(&cmd, &ctx, 0) ? SYS : GM;
	if (at.asked)
		r.mode = TUNE;
	tu8_emit_leftover_regs(&a, 1344, 1440);
	tu8_emit_leftover_regs(&b, 0, 0);
	CHECK(a.regs.size() == a.vals.size() && b.regs.size() == b.vals.size(), "%s：包头和内容对不上", gpus[g].name);
	for (size_t i = 0; i < a.regs.size(); i++)
		if (a.regs[i] == 0x88e6)
			r.bin.push_back(a.vals[i]);
		else
			CHECK(flags & (TU_DEBUG_RESOLVE_DIM | TU_DEBUG_FOVEAT0), "%s：没要求就写了 %x", gpus[g].name, a.regs[i]);
	for (size_t i = 0; i < b.regs.size(); i++)
		if (b.regs[i] == 0x88e6)
			r.direct.push_back(b.vals[i]);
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
		/* 多片的 A8xx 一个都没放开，Adreno 830 也没有：填 gmem,resolvecntl 时有人看到花字，原因没查到 */
		CHECK(r.mode == (sliced ? SYS : TUNE), "%s：默认的模式是 %d", n, r.mode);
		CHECK(r.bin == (sliced ? zero : none) && r.direct == none, "%s：默认写的不对", n);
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
	}
	printf("gmem-default-test: %d 项检查，%d 项不对\n", checks, bad);
	return bad != 0;
}
