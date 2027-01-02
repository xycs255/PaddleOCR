// 补丁 0027：分块写回按 4 行取整，会不会写到别人给的缓冲外面；写得出去的才改走准确的路，别的尺寸、别的芯片、填了 oldstores 的和上游一样。
// 被测的两个函数由 ../check.sh 从打好补丁的源码里原样剪出来（store.inc）。画面对不对只有手机知道。

#include <stdint.h>
#include <stdio.h>

#include "vulkan/vulkan_core.h"

#include "tu_debug.inc" /* enum tu_debug_flags，从 tu_util.h 剪出来 */
static uint64_t dbg;
#define TU_DEBUG(name) ((dbg & TU_DEBUG_##name) != 0)
#define ALIGN_POT(x, a) (((x) + (a) - 1) & ~((a) - 1))

struct fd_dev_info { uint32_t gmem_align_w, gmem_align_h; };
struct tu_physical_device { struct { uint64_t chip_id; } dev_id; const struct fd_dev_info *info; };
struct tu_device { struct tu_physical_device *physical_device; };
struct tu_bo { uint64_t iova, size; };
struct tu_device_memory { struct tu_bo *bo; };
struct tu_image { struct { uint32_t create_flags; } vk; struct tu_device_memory *mem; };
struct tu_image_view {
	struct { uint32_t layer_count; } vk;
	struct tu_image *image;
	struct { uint64_t base_addr; uint32_t layer_size, width, height, pitch; bool need_y2_align; } view;
};
struct tu_render_pass { uint32_t num_views; };
struct tu_cmd_buffer {
	struct tu_device *device;
	struct { const struct tu_image_view **attachments; bool per_layer_render_area, fdm_subsampled; struct tu_render_pass *pass; VkRect2D render_areas[2]; } state;
};

#include "store.inc"

static int bad, checks;
#define CHECK(c, ...) do { checks++; if (!(c)) { bad++; printf("不对：" __VA_ARGS__); printf("（%s）\n", #c); } } while (0)

static const uint64_t A830 = 0x44050001, IOVA = 0x4000000000;
static const struct fd_dev_info info = { 16, 4 };
static uint64_t over;
static uint32_t flags, layers = 1, layer_size;
static bool lazy;
/* 一张 w×h 的图，一行 pitch 字节，从 BO 的 off 处开始，BO 有 size 字节；画 y..y+rows。返回写回是不是走准确的路 */
static bool exact(uint64_t chip, uint64_t f, uint32_t w, uint32_t h, uint32_t pitch, uint64_t off, uint64_t size, uint32_t y, uint32_t rows)
{
	struct tu_physical_device p = { { chip }, &info };
	struct tu_device d = { &p };
	struct tu_bo bo = { IOVA, size };
	struct tu_device_memory mem = { lazy ? nullptr : &bo };
	struct tu_image img = { { flags }, &mem };
	struct tu_image_view v = { { layers }, &img, { IOVA + off, layer_size, w, h, pitch, false } };
	const struct tu_image_view *att[] = { &v };
	struct tu_render_pass pass = { 1 };
	struct tu_cmd_buffer cmd = { &d, { att, false, false, &pass, { { { 0, (int32_t)y }, { w, rows } } } } };
	dbg = f, over = tu8_store_overrun(&p, &v);
	return tu_attachment_store_unaligned(&cmd, 0);
}
/* 手机给的缓冲：行数乘行距，凑到整页 */
static uint64_t page(uint64_t n) { return (n + 4095) & ~4095ull; }

int main(void)
{
	const uint64_t corner = page(330 * 5376);

	CHECK(corner == 1777664, "圆角窗口的大小算错了");
	CHECK(exact(A830, 0, 1296, 330, 5376, 0, corner, 0, 330), "圆角窗口 1296x330 还是会写出去");
	CHECK(over == 6976 + 192, "圆角窗口写出去 %llu 字节", (unsigned long long)over);
	CHECK(exact(A830, 0, 1296, 2625, 5376, 0, page(2625 * 5376), 0, 2625), "1296x2625 还是会写出去");
	CHECK(exact(A830, 0, 1296, 330, 5376, 0, corner, 4, 326), "只重画下半截的也碰得到末尾");

	/* 不会写出去的照走快的路：全屏、4 的倍数、凑整页时正好有地方、没画到最后一行、自己排的图（已经多留了几行） */
	CHECK(!exact(A830, 0, 1296, 2852, 5376, 0, page(2852 * 5376), 0, 2852) && !over, "全屏变慢了");
	CHECK(!exact(A830, 0, 1296, 332, 5376, 0, page(332 * 5376), 0, 332) && !over, "高是 4 的倍数的变慢了");
	CHECK(!exact(A830, 0, 64, 15, 256, 0, page(15 * 256), 0, 15) && !over, "整页里有地方的变慢了");
	CHECK(!exact(A830, 0, 1296, 330, 5376, 0, corner, 0, 328), "没画到最后一行的变慢了");
	CHECK(!exact(A830, 0, 1296, 330, 5376, 0, 332 * 5376, 0, 330), "自己排的图变慢了");
	CHECK(!exact(A830, 0, 1296, 330, 5376, 8192, 8192 + 332 * 5376, 0, 330), "不从头开始的图算错了");
	CHECK(exact(A830, 0, 1296, 330, 5376, 8192, 8192 + corner, 0, 330), "不从头开始的图算漏了");
	layers = 3, layer_size = page(332 * 5376);
	CHECK(!exact(A830, 0, 1296, 330, 5376, 0, 3ull * layer_size, 0, 330) && !over, "三层的图算错了");
	CHECK(exact(A830, 0, 1296, 330, 5376, 0, 2ull * layer_size + corner, 0, 330), "三层的图最后一层算漏了");
	layers = 1, layer_size = 0;

	/* 没有自己的显存的不看，更不能崩 */
	flags = VK_IMAGE_CREATE_SPARSE_BINDING_BIT;
	CHECK(!exact(A830, 0, 1296, 330, 5376, 0, corner, 0, 330), "稀疏的图不该看");
	flags = 0, lazy = true;
	CHECK(!exact(A830, 0, 1296, 330, 5376, 0, corner, 0, 330), "还没有显存的图不该看");
	lazy = false;

	/* 退回、别的芯片：和上游一样 */
	CHECK(!exact(A830, TU_DEBUG_OLD_STORES, 1296, 330, 5376, 0, corner, 0, 330), "不认 oldstores");
	CHECK(!exact(0x44050000, 0, 1296, 330, 5376, 0, corner, 0, 330) && !exact(0x43050a01, 0, 1296, 330, 5376, 0, corner, 0, 330), "别的芯片也变了");
	/* 上游本来就走准确的路的，一样不少 */
	CHECK(exact(A830, TU_DEBUG_OLD_STORES, 1296, 2852, 5376, 0, page(2852 * 5376), 2, 100), "起点不对齐的");
	CHECK(exact(0x43050a01, 0, 1296, 2852, 5376, 0, page(2852 * 5376), 0, 101), "终点不对齐的");

	printf("store-overrun-test：%d 项，%d 项不对\n", checks, bad);
	return bad != 0;
}
