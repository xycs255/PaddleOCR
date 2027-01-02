// 补丁 0026：只上传、只采样的图怎么认；上传以后第一次读之前、平常的屏障、渲染通道里面、命令缓冲里没人读，各发了哪些清缓存和等待的命令，先后对不对；
// 别的芯片和填了 olduploads 的，要和上游一模一样。
// 被测的几个函数由 ../check.sh 从打好补丁的源码里原样剪出来（careful.inc、usage.inc），发命令的那几个换成记名字。
// 只看驱动写出的命令对不对；画面对不对只有手机知道。

#include <assert.h>
#include <stdint.h>
#include <stdio.h>

#include <string>

#include "vulkan/vulkan_core.h"

#include "tu_debug.inc" /* enum tu_debug_flags，从 tu_util.h 剪出来 */
static uint64_t dbg;
#define TU_DEBUG(name) ((dbg & TU_DEBUG_##name) != 0)
#define BITMASK_ENUM(e) uint32_t

enum chip { A6XX = 6, A7XX = 7, A8XX = 8 };
struct fd_dev_info { struct { bool has_rt_workaround, has_gmem_vpc_attr_buf; } props; };
struct tu_physical_device { struct { uint64_t gpu_id, chip_id; } dev_id; const struct fd_dev_info *info; };
struct tu_device { struct tu_physical_device *physical_device; };
struct tu_cs { std::string out; int cond_stack_depth; };
#include "flush-bits.inc" /* enum tu_cmd_flush_bits、enum tu_cmd_ccu_state、struct tu_cache_state，从 tu_cmd_buffer.h 剪出来 */
struct tu_cmd_buffer { struct tu_device *device; struct tu_cs cs, draw_cs; struct { struct tu_cache_state cache, renderpass_cache; bool unread_uploads; enum tu_cmd_ccu_state ccu_state; } state; };

enum ev { FD_CCU_CLEAN_COLOR, FD_CCU_CLEAN_DEPTH, FD_CCU_INVALIDATE_COLOR, FD_CCU_INVALIDATE_DEPTH, FD_CACHE_CLEAN, FD_CACHE_INVALIDATE, FD_CCU_CLEAN_BLIT_CACHE };
static const char *const ev_name[] = { "写回颜色 ", "写回深度 ", "作废颜色 ", "作废深度 ", "写回UCHE ", "作废UCHE ", "写回解析 " };
template <chip CHIP> static void tu_emit_event_write(struct tu_cmd_buffer *, struct tu_cs *cs, enum ev e) { cs->out += ev_name[e]; }
static void tu_cs_emit_wfi(struct tu_cs *cs) { cs->out += "等 "; }
#define CP_CCHE_INVALIDATE "作废CCHE "
#define CP_WAIT_MEM_WRITES "等写 "
#define CP_WAIT_FOR_ME "等我 "
static void tu_cs_emit_pkt7(struct tu_cs *cs, const char *op, int) { cs->out += op; }
#define tu_cs_emit_regs(cs, ...) ((cs)->out += "描述符 ")
template <chip CHIP> static void tu_emit_rt_workaround(struct tu_cmd_buffer *, struct tu_cs *) {}

#include "careful.inc"
template <chip CHIP> static void tu_emit_cache_flush(struct tu_cmd_buffer *cmd) { tu6_emit_flushes<CHIP>(cmd, &cmd->cs, &cmd->state.cache); }
template <chip CHIP> static void emit_rb_ccu_cntl(struct tu_cs *cs, struct tu_device *, bool gmem) { cs->out += gmem ? "换到分块 " : "换到不分块 "; }
template <chip CHIP> static void emit_vpc_attr_buf(struct tu_cs *, struct tu_device *, bool) {}
enum { CP_SET_THREAD_BOTH };
static void tu7_thread_control(struct tu_cs *, int) {}
static void tu7_set_thread_br_patchpoint(struct tu_cmd_buffer *, struct tu_cs *, bool) {}
#include "ccu.inc"
#include "usage.inc"

static int bad, checks;
#define CHECK(c, ...) do { checks++; if (!(c)) { bad++; printf("不对：" __VA_ARGS__); printf("（%s）\n", #c); } } while (0)

static const uint64_t A830 = 0x44050001;
static const struct fd_dev_info info = {};
static bool left; /* 发完以后还记不记着「上传了没人读」 */
template <chip CHIP> static std::string ask(uint64_t id, uint64_t flags, uint32_t bits, bool uploaded, bool in_pass = false)
{
	struct tu_physical_device p = { { 0, id }, &info };
	struct tu_device d = { &p };
	struct tu_cmd_buffer cmd = {};
	struct tu_cache_state *c = in_pass ? &cmd.state.renderpass_cache : &cmd.state.cache;
	dbg = flags, cmd.device = &d, cmd.state.unread_uploads = uploaded;
	c->flush_bits = bits;
	tu6_emit_flushes<CHIP>(&cmd, in_pass ? &cmd.draw_cs : &cmd.cs, c);
	CHECK(!c->flush_bits, "发完没有清掉");
	left = cmd.state.unread_uploads;
	return in_pass ? cmd.draw_cs.out : cmd.cs.out;
}
/* 颜色缓存换地方：从 from 到 to，中间发了什么 */
template <chip CHIP> static std::string turn(uint64_t id, uint64_t flags, enum tu_cmd_ccu_state from, enum tu_cmd_ccu_state to, uint32_t bits, bool uploaded)
{
	struct tu_physical_device p = { { 0, id }, &info };
	struct tu_device d = { &p };
	struct tu_cmd_buffer cmd = {};
	dbg = flags, cmd.device = &d, cmd.state.unread_uploads = uploaded, cmd.state.ccu_state = from, cmd.state.cache.flush_bits = bits;
	tu_emit_cache_flush_ccu<CHIP>(&cmd, &cmd.cs, to);
	CHECK(cmd.state.ccu_state == to && !cmd.state.cache.flush_bits, "换完没记");
	left = cmd.state.unread_uploads;
	return cmd.cs.out;
}
#define IS(got, want, ...) do { const std::string g = got, w = want; checks++; if (g != w) { bad++; printf("不对：" __VA_ARGS__); printf("\n  发了：%s\n  应为：%s\n", g.c_str(), w.c_str()); } } while (0)

int main(void)
{
	const uint32_t UCHE = TU_CMD_FLAG_CACHE_INVALIDATE, CCHE = TU_CMD_FLAG_CCHE_INVALIDATE, CC = TU_CMD_FLAG_CCU_CLEAN_COLOR, WFI = TU_CMD_FLAG_WAIT_FOR_IDLE;

	/* 上传 → 采样：四样写回都发了，等完才作废，CCHE 也作废，最后再等 */
	const char *full = "写回解析 写回颜色 写回UCHE 等 作废UCHE 等 作废CCHE 等 ";
	IS(ask<A8XX>(A830, 0, CC | UCHE | CCHE | WFI, true), full, "上传以后采样");
	CHECK(!left, "读过了还记着");
	IS(ask<A8XX>(A830, 0, CCHE, true), full, "上传以后采样，屏障没说要写回");
	/* 离屏层画完 → 采样，没有上传 */
	IS(ask<A8XX>(A830, 0, UCHE | CCHE | WFI, false), "等 作废UCHE 等 作废CCHE 等 ", "离屏层画完采样");
	IS(ask<A8XX>(A830, 0, CC | UCHE | CCHE | WFI, false), "写回颜色 等 作废UCHE 等 作废CCHE 等 ", "不分块画完采样");
	IS(ask<A8XX>(A830, 0, CCHE | WFI, false), "等 作废CCHE 等 ", "只作废 CCHE");
	/* 没有人读的不动，也还记着 */
	IS(ask<A8XX>(A830, 0, CC | WFI, true), "写回颜色 等 ", "接着上传下一张");
	CHECK(left, "没人读就忘了");
	IS(ask<A8XX>(A830, 0, 0, true), "", "没有要清的");

	/* 上传了还没人读就开始画别的：换地方以前要等写完；有屏障的已经等过；没上传的和不用换的和上游一样 */
	const enum tu_cmd_ccu_state SYS = TU_CMD_CCU_SYSMEM, BIN = TU_CMD_CCU_GMEM;
	const char *old = "写回颜色 写回深度 作废颜色 作废深度 换到分块 ";
	IS(turn<A8XX>(A830, 0, SYS, BIN, 0, true), "写回颜色 写回深度 作废颜色 作废深度 等 换到分块 ", "上传了没人读就分块画");
	CHECK(left, "没人读就忘了");
	IS(turn<A8XX>(A830, 0, SYS, BIN, CC | UCHE | CCHE | WFI, true), "写回解析 写回颜色 写回深度 作废颜色 作废深度 写回UCHE 等 作废UCHE 等 作废CCHE 等 换到分块 ", "上传、屏障、分块画");
	IS(turn<A8XX>(A830, 0, SYS, BIN, 0, false), old, "没上传就分块画");
	IS(turn<A7XX>(0x43050a01, 0, SYS, BIN, 0, false), old, "别的芯片分块画");
	IS(turn<A8XX>(A830, 0, SYS, SYS, 0, true), "", "接着上传，不用换");

	/* 渲染通道里面、olduploads、别的芯片：和上游一样 */
	static const uint32_t sets[] = { 0, WFI, CC, UCHE, CCHE, UCHE | CCHE | WFI, CC | UCHE | CCHE | WFI, CC | CCHE, TU_CMD_FLAG_ALL_INVALIDATE, TU_CMD_FLAG_ALL_CLEAN | TU_CMD_FLAG_ALL_INVALIDATE | WFI };
	for (uint32_t s : sets)
		for (int up = 0; up < 2; up++) {
			std::string want;
			/* 上游的先后，照原来的源码写的 */
			if (s & (CC | TU_CMD_FLAG_CCU_INVALIDATE_COLOR)) want += "写回颜色 ";
			if (s & (TU_CMD_FLAG_CCU_CLEAN_DEPTH | TU_CMD_FLAG_CCU_INVALIDATE_DEPTH)) want += "写回深度 ";
			if (s & TU_CMD_FLAG_CCU_INVALIDATE_COLOR) want += "作废颜色 ";
			if (s & TU_CMD_FLAG_CCU_INVALIDATE_DEPTH) want += "作废深度 ";
			if (s & TU_CMD_FLAG_CACHE_CLEAN) want += "写回UCHE ";
			if (s & UCHE) want += "作废UCHE ";
			if (s & TU_CMD_FLAG_BINDLESS_DESCRIPTOR_INVALIDATE) want += "描述符 描述符 ";
			if ((s & CCHE) && !(s & UCHE)) want += "等 作废CCHE ";
			if (s & TU_CMD_FLAG_WAIT_MEM_WRITES) want += "等写 ";
			if (s & WFI) want += "等 ";
			if (s & TU_CMD_FLAG_WAIT_FOR_ME) want += "等我 ";
			IS(ask<A8XX>(A830, 0, s, up, true), want, "渲染通道里 %x", s);
			CHECK(left == up, "渲染通道里不该改记的");
			IS(ask<A8XX>(A830, TU_DEBUG_OLD_UPLOADS, s, up), want, "olduploads %x", s);
			for (uint64_t id : { 0xffff44050000ull, 0x44050000ull, 0x44030a20ull, 0xffff44050A31ull, 0xffff44010000ull })
				IS(ask<A8XX>(id, 0, s, up), want, "芯片 %llx %x", (unsigned long long) id, s);
		}

	/* 只上传、只采样的图 */
	const VkImageUsageFlags SRC = VK_IMAGE_USAGE_TRANSFER_SRC_BIT, DST = VK_IMAGE_USAGE_TRANSFER_DST_BIT, TEX = VK_IMAGE_USAGE_SAMPLED_BIT;
	CHECK(tu_usage_is_upload_only(SRC | DST | TEX), "Skia 放图标、图片、字的图（GrVkImage::MakeTexture）");
	CHECK(tu_usage_is_upload_only(DST | TEX), "只写只读");
	CHECK(!tu_usage_is_upload_only(SRC | TEX) && !tu_usage_is_upload_only(SRC | DST) && !tu_usage_is_upload_only(0), "缺一样的");
	for (int i = 0; i < 32; i++)
		if (!((SRC | DST | TEX) >> i & 1))
			CHECK(!tu_usage_is_upload_only(SRC | DST | TEX | 1u << i), "多一样用途 %x", 1u << i);

	printf("careful-uploads-test: %d 项检查，%d 项不对\n", checks, bad);
	return bad != 0;
}
