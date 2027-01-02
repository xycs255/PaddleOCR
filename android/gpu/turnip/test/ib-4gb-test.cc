// 补丁 0025：命令流的缓冲跨了 4 GB 的边，就先占着它再要一块，然后还掉它；要不到就用原来的。
// 被测的两个函数由 ../check.sh 从 tu_knl_kgsl.cc 里原样剪出来（ib-4gb.inc），ioctl 是假的。

#include <stdint.h>
#include <stdio.h>

#include <vector>

#include "msm_kgsl.h"

static std::vector<uint64_t> give; /* 假内核下一次给的地址；空了就是没有内存 */
static std::vector<unsigned> held;  /* 还没还的编号 */
static unsigned next_id, last_flags;
static uint64_t last_size;
static int safe_ioctl(int, unsigned long req, void *arg)
{
	if (req == IOCTL_KGSL_GPUMEM_ALLOC_ID) {
		struct kgsl_gpumem_alloc_id *a = (struct kgsl_gpumem_alloc_id *) arg;
		if (give.empty())
			return -1;
		last_flags = a->flags, last_size = a->size;
		a->id = ++next_id, a->gpuaddr = give.front(), a->mmapsize = a->size, a->flags |= 0x80000000u; /* 内核会改写 flags */
		give.erase(give.begin()), held.push_back(a->id);
		return 0;
	}
	if (req == IOCTL_KGSL_GPUMEM_FREE_ID) {
		const unsigned id = ((struct kgsl_gpumem_free_id *) arg)->id;
		std::erase(held, id);
		return 0;
	}
	return -1;
}

#include "ib-4gb.inc"

static int bad, checks;
#define CHECK(c, ...) do { checks++; if (!(c)) { bad++; printf("不对：" __VA_ARGS__); printf("（%s）\n", #c); } } while (0)

int main(void)
{
	const uint64_t G4 = 1ull << 32, SIZE = 0x4000;
	static const struct { const char *what; uint64_t first; std::vector<uint64_t> more; uint64_t want; } cases[] = {
		{ "没跨", 5 * G4 + 0x10000, { 1 }, 5 * G4 + 0x10000 },
		{ "末尾正好到边上", 5 * G4 - SIZE, { 1 }, 5 * G4 - SIZE },
		{ "从边上开始", 5 * G4, { 1 }, 5 * G4 },
		{ "跨了", 5 * G4 - 0x1000, { 5 * G4 + 0x3000 }, 5 * G4 + 0x3000 },
		{ "跨了，要不到第二块", 5 * G4 - 0x1000, {}, 5 * G4 - 0x1000 },
	};
	for (const auto &c : cases) {
		struct kgsl_gpumem_alloc_id req = {};
		held.clear(), give = { c.first };
		req.flags = 7, req.size = SIZE;
		safe_ioctl(3, IOCTL_KGSL_GPUMEM_ALLOC_ID, &req);
		give = c.more;
		kgsl_stay_within_4gb(3, SIZE, 7, &req);
		CHECK(req.gpuaddr == c.want && req.mmapsize == SIZE, "%s：地址 %llx", c.what, (unsigned long long) req.gpuaddr);
		CHECK(held.size() == 1 && held[0] == req.id, "%s：占着 %zu 块", c.what, held.size());
		CHECK(last_flags == 7 && last_size == SIZE, "%s：第二块要的和第一块不一样", c.what);
	}
	printf("ib-4gb-test: %d 项检查，%d 项不对\n", checks, bad);
	return bad != 0;
}
