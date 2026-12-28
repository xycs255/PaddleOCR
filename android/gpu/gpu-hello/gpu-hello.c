// gpu-hello：Vulkan 驱动自检程序。手机上由 App 直接跑，虚拟机里由 vinit 用 bootstrap linker64 跑，两边同一个文件
// （设计和输出格式：android/docs/gpu-turnip.md §6）。
//
//   gpu-hello <libvulkan.so 路径> [--vmbuf] [--frames N] [--size 宽x高] [--tu-debug 选项] [--timeout 秒] [--no-gmem] [--matrix-ms 毫秒] [--other 库]
//             [--glyph-ms 毫秒] [--glyph-only] [--speed-only] [--speed-ms 毫秒]
//
// 不经过 Vulkan 加载器：直接 dlopen 给的那个驱动。入口依次认安卓 HAL 模块 HMI、ICD 的 vk_icdGetInstanceProcAddr、
// 加载器的 vkGetInstanceProcAddr（给系统的 libvulkan.so 也能跑，可以拿来跟原厂驱动对比）。
//
// 输出：每步一行 ASCII，一次 write 写出，不超过 200 字节
//   GPU <步骤> PASS|FAIL|SKIP <键=值…>
//   GPU done pass=<n> fail=<n> skip=<n>        （最后一行，缺它 = 被杀）
// 驱动自己的日志走 stderr。每一步都核对真实的像素 / 内存内容，不只看返回值。
// 卡死或崩溃：看门狗线程 / 信号处理器替当前步骤打 FAIL（hang=1 或 signal=N）和 done 行再退出。
// 分块渲染（GMEM）另外强制打开测一遍，见 st_gmem：只报情况（tiles.gmem 和 matrix.h、texels.h 的 tiles.* 恒为 PASS 或 SKIP），--no-gmem 不测。
// 图里的内容会不会坏（字形图、离屏层，见 texels.h）：--glyph-ms 是它的总时间，0 = 不测；--glyph-only 只测它，用来长时间跑。--matrix-ms 0 = 不跑对照表。
// 分块和不分块谁快（speed.h）：--speed-only 只量这个，别的都不做，--speed-ms 是总时间；屏幕当成 1440x3168，不是的话把 --size 写在它后面。
// 退出码：没有 FAIL → 0；有 → 1；卡死或崩溃 → 2；参数不对 → 64。
//
// 构建见 ../turnip/build.sh，云端测试（lavapipe）见 ../turnip/check.sh

#define _GNU_SOURCE
#include <dlfcn.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <linux/dma-buf.h>
#include <linux/sync_file.h>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include "../include/vmbuf_uapi.h"
#include "shaders.h"

#define ARRAY(a) (sizeof(a) / sizeof((a)[0]))
#define DRM_ABGR8888 0x34324241u /* 'AB24'：内存里依次是 R G B A */
#define MOD_LINEAR 0ull

/* ------------------------------------------------------------------ */
/* 输出、看门狗                                                          */
/* ------------------------------------------------------------------ */
static const char *const steps[] = { "load", "instance", "device", "info", "clear", "triangle", "compute", "fence", "syncmerge",
				     "stress", "tiles", "cb.import", "cb.render", "cb.check", "tiles.gmem", "tiles.matrix", "tiles.texels" };
enum { S_LOAD, S_INSTANCE, S_DEVICE, S_INFO, S_CLEAR, S_TRIANGLE, S_COMPUTE, S_FENCE, S_SYNCMERGE, S_STRESS, S_TILES, S_IMPORT,
       S_RENDER, S_CHECK, S_GMEM, S_MATRIX, S_TEXELS, S_COUNT };

static int opt_vmbuf, opt_frames = 300, opt_timeout = 20, opt_gmem = 1;
static unsigned opt_w = 1080, opt_h = 2400;

static atomic_int cur_step;          /* 正在跑的步骤，-1 = 没有 */
static _Atomic int64_t deadline_ns;  /* 看门狗：过了这个时刻就算卡死，0 = 不看 */
static atomic_flag finished = ATOMIC_FLAG_INIT; /* 谁先拿到谁打 done 行 */
static atomic_int n_pass, n_fail, n_skip;

static int out_fd = 1; /* 强制分块的子进程把它换成管道 */

static int opt_glyph_ms = 2000, opt_glyph_only;
/* 下一步：没有 --vmbuf 就跳过 cb.*；--glyph-only 有了设备就只剩最后一步 */
static int after(int s) { return opt_glyph_only && s >= S_INFO && s < S_TEXELS ? S_TEXELS : ++s == S_IMPORT && !opt_vmbuf ? S_GMEM : s; }

static int64_t now_ns(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}
static double ms_since(int64_t t0) { return (double)(now_ns() - t0) / 1e6; }

static void emit(char *s, size_t n)
{
	ssize_t r;
	if (n > 199)
		n = 199;
	s[n++] = '\n';
	do
		r = write(out_fd, s, n);
	while (r < 0 && errno == EINTR);
}

static void say(const char *name, const char *st, const char *fmt, ...) __attribute__((format(printf, 3, 4)));
static void say(const char *name, const char *st, const char *fmt, ...)
{
	char b[256];
	int n = snprintf(b, sizeof(b), "GPU %s %s ", name, st), m;
	va_list ap;
	va_start(ap, fmt);
	m = vsnprintf(b + n, sizeof(b) - (size_t)n, fmt, ap);
	va_end(ap);
	n = m < 0 ? n : n + m;
	if (n > 255)
		n = 255;
	while (n > 0 && b[n - 1] == ' ')
		n--;
	atomic_fetch_add(*st == 'P' ? &n_pass : *st == 'F' ? &n_fail : &n_skip, 1);
	emit(b, (size_t)n);
}
#define report(step, ...) say(steps[step], __VA_ARGS__)

static void done_line(void)
{
	char b[96];
	int n = snprintf(b, sizeof(b), "GPU done pass=%d fail=%d skip=%d", atomic_load(&n_pass), atomic_load(&n_fail), atomic_load(&n_skip));
	emit(b, (size_t)n);
}

/* 从看门狗线程或信号处理器里收尾。snprintf 在 bionic / glibc 里对 %d %s 不分配内存，崩溃时用它风险可以接受 */
static void die_line(const char *why, int v)
{
	int s = atomic_load(&cur_step);
	if (atomic_flag_test_and_set(&finished))
		return;
	report(s < 0 ? S_LOAD : s, "FAIL", "%s=%d", why, v);
	for (int i = after(s); i < S_COUNT; i = after(i))
		report(i, "SKIP", "reason=aborted");
	done_line();
	_exit(2);
}

static void on_signal(int sig)
{
	die_line("signal", sig);
	/* 走到这里 = 收尾行别处已经在打了；返回会原地再崩一次 */
	usleep(200000);
	_exit(atomic_load(&n_fail) ? 1 : 0);
}

/* 用线程不用 alarm()：主线程卡在内核里不可中断的等待时，信号处理器跑不起来，线程还能把行打出来 */
static void *watchdog(void *arg)
{
	(void)arg;
	for (;;) {
		int64_t d = atomic_load(&deadline_ns);
		if (d && now_ns() > d)
			die_line("hang", 1);
		usleep(50000);
	}
	return NULL;
}

static void step_begin(int s, int extra_s)
{
	atomic_store(&deadline_ns, 0);
	atomic_store(&cur_step, s);
	atomic_store(&deadline_ns, now_ns() + (int64_t)(opt_timeout + extra_s) * 1000000000);
}

/* 值里不许有空格和怪字符 */
static const char *clean(const char *s, char *out, size_t n)
{
	size_t i = 0;
	for (; s[i] && i + 1 < n; i++) {
		char c = s[i];
		out[i] = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || strchr("._:+-", c) ? c : '_';
	}
	out[i] = 0;
	return i ? out : (snprintf(out, n, "none"), out);
}

static uint32_t crc32z(uint32_t crc, const uint8_t *p, size_t n)
{
	static uint32_t t[256];
	if (!t[1])
		for (uint32_t i = 0; i < 256; i++) {
			uint32_t c = i;
			for (int k = 0; k < 8; k++)
				c = c & 1 ? 0xEDB88320u ^ (c >> 1) : c >> 1;
			t[i] = c;
		}
	crc = ~crc;
	while (n--)
		crc = t[(crc ^ *p++) & 255] ^ (crc >> 8);
	return ~crc;
}

static int count_fds(void)
{
	DIR *d = opendir("/proc/self/fd");
	int n = 0;
	if (!d)
		return -1;
	while (readdir(d))
		n++;
	closedir(d);
	return n;
}

/* ------------------------------------------------------------------ */
/* Vulkan 入口                                                          */
/* ------------------------------------------------------------------ */
#define INST_FNS(X) X(DestroyInstance) X(EnumeratePhysicalDevices) X(GetPhysicalDeviceProperties2) X(GetPhysicalDeviceMemoryProperties) \
	X(GetPhysicalDeviceQueueFamilyProperties) X(EnumerateDeviceExtensionProperties) X(CreateDevice) X(GetDeviceProcAddr) \
	X(GetPhysicalDeviceImageFormatProperties2) X(GetPhysicalDeviceExternalSemaphoreProperties)
#define DEV_FNS(X) X(DestroyDevice) X(GetDeviceQueue) X(DeviceWaitIdle) X(CreateCommandPool) X(DestroyCommandPool) X(AllocateCommandBuffers) \
	X(BeginCommandBuffer) X(EndCommandBuffer) X(QueueSubmit) X(QueueWaitIdle) X(CreateFence) X(DestroyFence) X(ResetFences) \
	X(WaitForFences) X(GetFenceStatus) X(CreateSemaphore) X(DestroySemaphore) X(CreateBuffer) X(DestroyBuffer) \
	X(GetBufferMemoryRequirements) X(BindBufferMemory) X(CreateImage) X(DestroyImage) X(GetImageMemoryRequirements) X(BindImageMemory) \
	X(AllocateMemory) X(FreeMemory) X(MapMemory) X(UnmapMemory) X(InvalidateMappedMemoryRanges) X(CreateImageView) X(DestroyImageView) \
	X(CreateRenderPass) X(DestroyRenderPass) X(CreateFramebuffer) X(DestroyFramebuffer) X(CreateShaderModule) X(DestroyShaderModule) \
	X(CreatePipelineLayout) X(DestroyPipelineLayout) X(CreateGraphicsPipelines) X(CreateComputePipelines) X(DestroyPipeline) \
	X(CreateDescriptorSetLayout) X(DestroyDescriptorSetLayout) X(CreateDescriptorPool) X(DestroyDescriptorPool) \
	X(AllocateDescriptorSets) X(UpdateDescriptorSets) X(CreateSampler) X(DestroySampler) X(CmdPipelineBarrier) X(CmdClearColorImage) \
	X(CmdCopyImageToBuffer) X(CmdBeginRenderPass) X(CmdEndRenderPass) X(CmdBindPipeline) X(CmdBindDescriptorSets) X(CmdPushConstants) \
	X(CmdSetViewport) X(CmdSetScissor) X(CmdDraw) X(CmdDispatch) X(GetImageSubresourceLayout) X(CmdClearAttachments) X(CmdExecuteCommands) \
	X(CmdCopyBufferToImage) X(FlushMappedMemoryRanges) X(ResetDescriptorPool)
/* 有扩展才取，没有就是 NULL */
#define EXT_FNS(X) X(GetSemaphoreFdKHR) X(ImportSemaphoreFdKHR) X(GetFenceFdKHR) X(ImportFenceFdKHR) X(GetMemoryFdPropertiesKHR) X(CmdWriteBufferMarkerAMD)

#define DECL(n) static PFN_vk##n vk##n;
INST_FNS(DECL)
DEV_FNS(DECL)
EXT_FNS(DECL)
#undef DECL

/* 安卓 hardware/hardware.h、hwvulkan.h 里的布局（LP64），NDK 不带这两个头 */
struct hw_device;
struct hw_module {
	uint32_t tag; /* 'HWMT' */
	uint16_t module_api_version, hal_api_version;
	const char *id, *name, *author;
	struct { int (*open)(const struct hw_module *, const char *, struct hw_device **); } *methods;
	void *dso;
	uint64_t reserved[32 - 7];
};
struct hw_device {
	uint32_t tag, version;
	struct hw_module *module;
	uint64_t reserved[12];
	int (*close)(struct hw_device *);
};
struct hwvulkan_device {
	struct hw_device common;
	PFN_vkEnumerateInstanceExtensionProperties EnumerateInstanceExtensionProperties;
	PFN_vkCreateInstance CreateInstance;
	PFN_vkGetInstanceProcAddr GetInstanceProcAddr;
};

static PFN_vkGetInstanceProcAddr gipa;
static PFN_vkCreateInstance create_instance;

static const char *vkerr(VkResult r)
{
	static char b[4][24];
	static unsigned i;
	char *s;
	switch (r) {
	case VK_SUCCESS: return "ok";
	case VK_NOT_READY: return "not_ready";
	case VK_TIMEOUT: return "timeout";
	case VK_ERROR_OUT_OF_HOST_MEMORY: return "host_oom";
	case VK_ERROR_OUT_OF_DEVICE_MEMORY: return "device_oom";
	case VK_ERROR_INITIALIZATION_FAILED: return "init_failed";
	case VK_ERROR_DEVICE_LOST: return "device_lost";
	case VK_ERROR_INCOMPATIBLE_DRIVER: return "incompatible_driver";
	case VK_ERROR_TOO_MANY_OBJECTS: return "too_many_objects";
	case VK_ERROR_INVALID_EXTERNAL_HANDLE: return "invalid_external_handle";
	case VK_ERROR_INVALID_DRM_FORMAT_MODIFIER_PLANE_LAYOUT_EXT: return "bad_plane_layout";
	default: break;
	}
	s = b[i++ & 3];
	snprintf(s, 24, "vk%d", (int)r);
	return s;
}

/* ------------------------------------------------------------------ */
/* 设备和小工具                                                          */
/* ------------------------------------------------------------------ */
static struct {
	VkInstance inst;
	VkPhysicalDevice pdev;
	VkDevice dev;
	VkQueue q;
	uint32_t qfam;
	VkPhysicalDeviceProperties2 props;
	VkPhysicalDeviceDriverProperties drv;
	VkPhysicalDeviceMemoryProperties mem;
	uint32_t n_ext;
	bool dmabuf, modifier, semfd, fencefd, foreign, marker, api11;
	VkCommandPool pool;
	VkRenderPass rp; /* 清屏 → 画 → GENERAL */
	VkRenderPass rp_load; /* 同上，但留着原来的内容（GENERAL）接着画 */
	VkDescriptorSetLayout dsl_tex, dsl_buf;
	VkPipelineLayout pl_draw, pl_copy, pl_comp;
	VkPipeline p_tri, p_tile, p_copy, p_fill;
	VkDescriptorPool dpool;
	VkSampler sampler;
	bool lost;
} g;

/* 当前步骤的失败原因，TRY / WANT 填，步骤函数负责打出来 */
static char why[200];
#define FAILF(...) do { if (!why[0]) snprintf(why, sizeof(why), __VA_ARGS__); goto out; } while (0)
#define TRY(call) do { VkResult r_ = (call); if (r_ != VK_SUCCESS) { if (r_ == VK_ERROR_DEVICE_LOST) g.lost = true; \
	FAILF("at=%s:%d err=%s", __func__, __LINE__, vkerr(r_)); } } while (0)

struct push { float w, h, side; uint32_t seed; };
struct cpush { uint32_t first, count, seed, rounds; };

struct buf { VkBuffer b; VkDeviceMemory m; void *p; VkDeviceSize size; bool coherent, cached; };
struct img { VkImage i; VkDeviceMemory m; VkImageView v; VkFramebuffer fb; uint32_t w, h; };

/* CPU 侧的标准答案：跟 shaders/tri.frag、fill.comp 同一条公式 */
#define CLEAR_BYTES(seed) { (uint8_t)(0x11 + (seed)), (uint8_t)(0x52 + (seed) * 3), (uint8_t)(0xA3 - (seed)), 0xFF }
static uint32_t expect_px(uint32_t x, uint32_t y, float side, uint32_t seed)
{
	/* 斜边落在像素中心之间（side 都带 .5），哪些像素在里面没有争议 */
	if (side > 0 && !((float)(x + y) + 1.0f < side)) {
		uint8_t c[4] = CLEAR_BYTES(seed);
		return c[0] | (uint32_t)c[1] << 8 | (uint32_t)c[2] << 16 | (uint32_t)c[3] << 24;
	}
	return ((x ^ seed) & 255) | ((y + seed) & 255) << 8 | (((x >> 4) + (y >> 4) * 3 + seed) & 255) << 16 | 0xFF000000u;
}
static uint32_t rotate_px(uint32_t p) { return (p & 0xFF000000u) | ((p >> 8) & 0xFFFF) | (p & 255) << 16; }
static uint32_t expect_word(uint32_t i, uint32_t seed, uint32_t rounds)
{
	uint32_t v = i * 2654435761u + seed;
	for (uint32_t r = 0; r < rounds; r++)
		v = (v ^ (v >> 15)) * 2246822519u + r;
	return v;
}

/* 返回 0 = 全对；否则 why 里写坏了几个、第一个在哪、是什么 */
static int check_px(const char *what, const uint8_t *p, uint32_t stride, uint32_t w, uint32_t h, float side, uint32_t seed, int rot)
{
	uint32_t bad = 0, bx = 0, by = 0, got = 0, want = 0;
	for (uint32_t y = 0; y < h; y++) {
		for (uint32_t x = 0; x < w; x++) {
			uint32_t e = expect_px(x, y, side, seed), v;
			if (rot)
				e = rotate_px(e);
			memcpy(&v, p + (size_t)y * stride + x * 4, 4);
			if (v != e && !bad++)
				bx = x, by = y, got = v, want = e;
		}
	}
	if (bad && !why[0])
		snprintf(why, sizeof(why), "bad=%u/%u what=%s first=%u:%u got=%08x want=%08x", bad, w * h, what, bx, by, got, want);
	return bad != 0;
}

static int mem_type(uint32_t bits, VkMemoryPropertyFlags want, VkMemoryPropertyFlags avoid)
{
	for (uint32_t i = 0; i < g.mem.memoryTypeCount; i++)
		if ((bits >> i & 1) && (g.mem.memoryTypes[i].propertyFlags & want) == want && !(g.mem.memoryTypes[i].propertyFlags & avoid))
			return (int)i;
	return -1;
}

static void free_buf(struct buf *b)
{
	if (b->p)
		vkUnmapMemory(g.dev, b->m);
	if (b->b)
		vkDestroyBuffer(g.dev, b->b, NULL);
	if (b->m)
		vkFreeMemory(g.dev, b->m, NULL);
	memset(b, 0, sizeof(*b));
}

/* 给 CPU 读的缓冲：优先带缓存的内存，不一致就读前作废 */
/* CPU 要读的内存：带缓存的快。plain_mem：偏要 CPU 不缓存、自己就一致的（texels.h 的标记），没有再退回来 */
static bool plain_mem;
static int host_type(uint32_t bits)
{
	int t = plain_mem ? mem_type(bits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_MEMORY_PROPERTY_HOST_CACHED_BIT) : -1;
	if (t < 0)
		t = mem_type(bits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_CACHED_BIT, 0);
	return t < 0 ? mem_type(bits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, 0) : t;
}

static int new_buf(struct buf *b, VkDeviceSize size, VkBufferUsageFlags usage)
{
	VkBufferCreateInfo bi = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = size, .usage = usage };
	VkMemoryRequirements mr;
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	int t;
	memset(b, 0, sizeof(*b));
	TRY(vkCreateBuffer(g.dev, &bi, NULL, &b->b));
	vkGetBufferMemoryRequirements(g.dev, b->b, &mr);
	t = host_type(mr.memoryTypeBits);
	if (t < 0)
		FAILF("err=no_host_visible_memory");
	b->coherent = g.mem.memoryTypes[t].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
	b->cached = g.mem.memoryTypes[t].propertyFlags & VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
	b->size = ai.allocationSize = mr.size;
	ai.memoryTypeIndex = (uint32_t)t;
	TRY(vkAllocateMemory(g.dev, &ai, NULL, &b->m));
	TRY(vkBindBufferMemory(g.dev, b->b, b->m, 0));
	TRY(vkMapMemory(g.dev, b->m, 0, VK_WHOLE_SIZE, 0, &b->p));
	return 0;
out:
	free_buf(b);
	return -1;
}

static int for_cpu(struct buf *b)
{
	VkMappedMemoryRange r = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = b->m, .size = VK_WHOLE_SIZE };
	if (!b->coherent)
		TRY(vkInvalidateMappedMemoryRanges(g.dev, 1, &r));
	return 0;
out:
	return -1;
}

static void free_img(struct img *i)
{
	if (i->fb)
		vkDestroyFramebuffer(g.dev, i->fb, NULL);
	if (i->v)
		vkDestroyImageView(g.dev, i->v, NULL);
	if (i->i)
		vkDestroyImage(g.dev, i->i, NULL);
	if (i->m)
		vkFreeMemory(g.dev, i->m, NULL);
	memset(i, 0, sizeof(*i));
}

static int img_views(struct img *im)
{
	VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = im->i, .viewType = VK_IMAGE_VIEW_TYPE_2D,
		.format = VK_FORMAT_R8G8B8A8_UNORM, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
	VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = g.rp, .attachmentCount = 1,
		.pAttachments = &im->v, .width = im->w, .height = im->h, .layers = 1 };
	TRY(vkCreateImageView(g.dev, &vi, NULL, &im->v));
	TRY(vkCreateFramebuffer(g.dev, &fi, NULL, &im->fb));
	return 0;
out:
	return -1;
}

#define IMG_USAGE (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)

static int new_img(struct img *im, uint32_t w, uint32_t h)
{
	VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
		.extent = { w, h, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = IMG_USAGE };
	VkMemoryRequirements mr;
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	int t;
	memset(im, 0, sizeof(*im));
	im->w = w, im->h = h;
	TRY(vkCreateImage(g.dev, &ci, NULL, &im->i));
	vkGetImageMemoryRequirements(g.dev, im->i, &mr);
	t = mem_type(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT);
	if (t < 0)
		FAILF("err=no_device_local_memory");
	ai.allocationSize = mr.size, ai.memoryTypeIndex = (uint32_t)t;
	TRY(vkAllocateMemory(g.dev, &ai, NULL, &im->m));
	TRY(vkBindImageMemory(g.dev, im->i, im->m, 0));
	if (img_views(im))
		goto out;
	return 0;
out:
	free_img(im);
	return -1;
}

static int new_cmds(VkCommandBuffer *cb, uint32_t n)
{
	VkCommandBufferAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = g.pool, .commandBufferCount = n };
	TRY(vkAllocateCommandBuffers(g.dev, &ai, cb));
	return 0;
out:
	return -1;
}

static int begin(VkCommandBuffer cb)
{
	VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
	TRY(vkBeginCommandBuffer(cb, &bi));
	return 0;
out:
	return -1;
}

static void img_barrier(VkCommandBuffer cb, VkImage i, VkImageLayout from, VkImageLayout to, VkPipelineStageFlags ss, VkAccessFlags sa,
			VkPipelineStageFlags ds, VkAccessFlags da)
{
	VkImageMemoryBarrier b = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = sa, .dstAccessMask = da, .oldLayout = from,
		.newLayout = to, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = i,
		.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
	vkCmdPipelineBarrier(cb, ss, ds, 0, 0, NULL, 0, NULL, 1, &b);
}

static void to_host(VkCommandBuffer cb, VkPipelineStageFlags ss, VkAccessFlags sa)
{
	VkMemoryBarrier b = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = sa, .dstAccessMask = VK_ACCESS_HOST_READ_BIT };
	vkCmdPipelineBarrier(cb, ss, VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &b, 0, NULL, 0, NULL);
}

/* 图（GENERAL）→ 缓冲，row = 每行像素数，0 = 紧挨着 */
static void copy_out(VkCommandBuffer cb, struct img *im, VkBuffer b, uint32_t row)
{
	VkBufferImageCopy c = { .bufferRowLength = row, .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { im->w, im->h, 1 } };
	img_barrier(cb, im->i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
		    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
		    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
	vkCmdCopyImageToBuffer(cb, im->i, VK_IMAGE_LAYOUT_GENERAL, b, 1, &c);
	to_host(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
}

/* 清屏再画一个图元；ds = NULL 画计算色，否则取那张图 */
static void draw(VkCommandBuffer cb, struct img *im, float side, uint32_t seed, VkDescriptorSet ds)
{
	uint8_t c[4] = CLEAR_BYTES(seed);
	VkClearValue cv = { .color.float32 = { c[0] / 255.0f, c[1] / 255.0f, c[2] / 255.0f, c[3] / 255.0f } };
	VkRenderPassBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = g.rp, .framebuffer = im->fb,
		.renderArea = { { 0, 0 }, { im->w, im->h } }, .clearValueCount = 1, .pClearValues = &cv };
	VkViewport vp = { 0, 0, (float)im->w, (float)im->h, 0, 1 };
	VkRect2D sc = { { 0, 0 }, { im->w, im->h } };
	struct push pc = { (float)im->w, (float)im->h, side, seed };
	vkCmdBeginRenderPass(cb, &bi, VK_SUBPASS_CONTENTS_INLINE);
	vkCmdSetViewport(cb, 0, 1, &vp);
	vkCmdSetScissor(cb, 0, 1, &sc);
	vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, ds ? g.p_copy : g.p_tri);
	if (ds)
		vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, g.pl_copy, 0, 1, &ds, 0, NULL);
	vkCmdPushConstants(cb, ds ? g.pl_copy : g.pl_draw, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(pc), &pc);
	vkCmdDraw(cb, 3, 1, 0, 0);
	vkCmdEndRenderPass(cb);
}

static int new_set(VkDescriptorSet *ds, VkDescriptorSetLayout l, VkImageView v, VkBuffer b)
{
	VkDescriptorSetAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, .descriptorPool = g.dpool, .descriptorSetCount = 1, .pSetLayouts = &l };
	VkDescriptorImageInfo ii = { g.sampler, v, VK_IMAGE_LAYOUT_GENERAL };
	VkDescriptorBufferInfo bi = { b, 0, VK_WHOLE_SIZE };
	VkWriteDescriptorSet w = { .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .descriptorCount = 1,
		.descriptorType = v ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pImageInfo = &ii, .pBufferInfo = &bi };
	TRY(vkAllocateDescriptorSets(g.dev, &ai, ds));
	w.dstSet = *ds;
	vkUpdateDescriptorSets(g.dev, 1, &w, 0, NULL);
	return 0;
out:
	return -1;
}

static void fill(VkCommandBuffer cb, VkDescriptorSet ds, struct cpush pc)
{
	/* 前一次提交可能写了同一块：信号量只管等的那一次，同队列靠这个屏障 */
	VkMemoryBarrier b = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT, .dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT };
	vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &b, 0, NULL, 0, NULL);
	vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g.p_fill);
	vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g.pl_comp, 0, 1, &ds, 0, NULL);
	vkCmdPushConstants(cb, g.pl_comp, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
	vkCmdDispatch(cb, (pc.count + 63) / 64, 1, 1);
	to_host(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
}

static int new_fence(VkFence *f)
{
	VkFenceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
	TRY(vkCreateFence(g.dev, &ci, NULL, f));
	return 0;
out:
	return -1;
}

/* 结束录制、提交、等完 */
static int run(VkCommandBuffer cb, double *ms)
{
	VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cb };
	VkFence f = VK_NULL_HANDLE;
	int64_t t0;
	int ret = -1;
	if (new_fence(&f))
		return -1;
	TRY(vkEndCommandBuffer(cb));
	t0 = now_ns();
	TRY(vkQueueSubmit(g.q, 1, &si, f));
	TRY(vkWaitForFences(g.dev, 1, &f, VK_TRUE, UINT64_MAX));
	if (ms)
		*ms = ms_since(t0);
	ret = 0;
out:
	vkDestroyFence(g.dev, f, NULL);
	return ret;
}

/* ------------------------------------------------------------------ */
/* 步骤                                                                  */
/* ------------------------------------------------------------------ */
#define PASS(s, ...) do { report(s, "PASS", __VA_ARGS__); return 0; } while (0)

static int st_load(const char *path)
{
	int64_t t0 = now_ns();
	void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
	const char *entry;
	struct hw_module *m;
	if (!h) {
		char b[150];
		const char *e = dlerror();
		size_t n = e ? strlen(e) : 0; /* 要紧的是后半句（缺哪个库 / 符号） */
		report(S_LOAD, "FAIL", "err=%s", clean(e ? e + (n > 140 ? n - 140 : 0) : "dlopen", b, sizeof(b)));
		return -1;
	}
	if ((m = dlsym(h, "HMI"))) {
		struct hw_device *d = NULL;
		int r;
		entry = "HMI";
		if (m->tag != 0x48574D54u || !m->methods || !m->methods->open) {
			report(S_LOAD, "FAIL", "err=bad_module tag=%08x", m->tag);
			return -1;
		}
		r = m->methods->open(m, "vk0", &d);
		if (r || !d) {
			report(S_LOAD, "FAIL", "err=module_open ret=%d", r);
			return -1;
		}
		gipa = ((struct hwvulkan_device *)d)->GetInstanceProcAddr;
		create_instance = ((struct hwvulkan_device *)d)->CreateInstance;
	} else if ((gipa = (PFN_vkGetInstanceProcAddr)dlsym(h, "vk_icdGetInstanceProcAddr"))) {
		VkResult (*neg)(uint32_t *) = (VkResult (*)(uint32_t *))dlsym(h, "vk_icdNegotiateLoaderICDInterfaceVersion");
		uint32_t v = 5;
		if (neg)
			neg(&v);
		entry = "icd";
	} else if ((gipa = (PFN_vkGetInstanceProcAddr)dlsym(h, "vkGetInstanceProcAddr"))) {
		entry = "loader";
	} else {
		report(S_LOAD, "FAIL", "err=no_entry_point");
		return -1;
	}
	if (gipa && !create_instance)
		create_instance = (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance");
	if (!gipa || !create_instance) {
		report(S_LOAD, "FAIL", "err=no_create_instance entry=%s", entry);
		return -1;
	}
	PASS(S_LOAD, "entry=%s ms=%.1f", entry, ms_since(t0));
}

static int st_instance(void)
{
	int64_t t0 = now_ns();
	PFN_vkEnumerateInstanceVersion ev = (PFN_vkEnumerateInstanceVersion)gipa(NULL, "vkEnumerateInstanceVersion");
	uint32_t ver = VK_API_VERSION_1_0;
	VkApplicationInfo ai = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .pApplicationName = "gpu-hello", .apiVersion = VK_API_VERSION_1_1 };
	VkInstanceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &ai };
	if (ev)
		ev(&ver);
	TRY(create_instance(&ci, NULL, &g.inst));
#define LOAD_I(n) if (!(vk##n = (PFN_vk##n)gipa(g.inst, "vk" #n))) FAILF("err=missing_vk" #n);
	INST_FNS(LOAD_I)
#undef LOAD_I
	report(S_INSTANCE, "PASS", "api=%u.%u.%u ms=%.1f", VK_API_VERSION_MAJOR(ver), VK_API_VERSION_MINOR(ver), VK_API_VERSION_PATCH(ver), ms_since(t0));
	return 0;
out:
	report(S_INSTANCE, "FAIL", "%s", why);
	return -1;
}

static VkShaderModule shader(const uint32_t *code, size_t n)
{
	VkShaderModuleCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = n, .pCode = code };
	VkShaderModule m = VK_NULL_HANDLE;
	TRY(vkCreateShaderModule(g.dev, &ci, NULL, &m));
out:
	return m;
}

struct pipe_opt { VkSampleCountFlagBits samples; bool stencil, blend, over; };
static int gfx_pipe(VkRenderPass rp, VkPipelineLayout l, VkShaderModule vs, VkShaderModule fs, const struct pipe_opt *o, VkPipeline *p)
{
	VkPipelineShaderStageCreateInfo ss[2] = {
		{ .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs, .pName = "main" },
		{ .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs, .pName = "main" },
	};
	VkPipelineVertexInputStateCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO };
	VkPipelineInputAssemblyStateCreateInfo ia = { .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
	VkPipelineViewportStateCreateInfo vp = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, .viewportCount = 1, .scissorCount = 1 };
	VkPipelineRasterizationStateCreateInfo rs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO, .cullMode = VK_CULL_MODE_NONE, .lineWidth = 1 };
	VkPipelineMultisampleStateCreateInfo ms = { .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO, .rasterizationSamples = o->samples };
	/* 混合：源乘 0、底下的乘 1 */
	VkPipelineColorBlendAttachmentState ba = { .blendEnable = o->blend, .dstColorBlendFactor = VK_BLEND_FACTOR_ONE, .dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE, .colorWriteMask = 15 };
	const VkPipelineColorBlendAttachmentState over = { .blendEnable = VK_TRUE, .srcColorBlendFactor = VK_BLEND_FACTOR_ONE, .dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
		.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE, .dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, .colorWriteMask = 15 };
	VkStencilOpState so = { VK_STENCIL_OP_REPLACE, VK_STENCIL_OP_REPLACE, VK_STENCIL_OP_REPLACE, VK_COMPARE_OP_ALWAYS, 255, 255, 1 };
	VkPipelineDepthStencilStateCreateInfo zs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO, .stencilTestEnable = VK_TRUE, .front = so, .back = so };
	VkPipelineColorBlendStateCreateInfo bs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, .attachmentCount = 1, .pAttachments = o->over ? &over : &ba };
	VkDynamicState dy[2] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
	VkPipelineDynamicStateCreateInfo ds = { .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO, .dynamicStateCount = 2, .pDynamicStates = dy };
	VkGraphicsPipelineCreateInfo gi = { .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 2, .pStages = ss, .pVertexInputState = &vi,
		.pInputAssemblyState = &ia, .pViewportState = &vp, .pRasterizationState = &rs, .pMultisampleState = &ms, .pColorBlendState = &bs,
		.pDepthStencilState = o->stencil ? &zs : NULL, .pDynamicState = &ds, .layout = l, .renderPass = rp };
	TRY(vkCreateGraphicsPipelines(g.dev, VK_NULL_HANDLE, 1, &gi, NULL, p));
	return 0;
out:
	return -1;
}

static int make_pipelines(void)
{
	VkShaderModule vs = shader(spv_tri_vert, sizeof(spv_tri_vert)), fs = shader(spv_tri_frag, sizeof(spv_tri_frag)),
		       ft = shader(spv_tile_frag, sizeof(spv_tile_frag)),
		       fc = shader(spv_copy_frag, sizeof(spv_copy_frag)), cs = shader(spv_fill_comp, sizeof(spv_fill_comp));
	int ret = -1;
	if (!vs || !fs || !ft || !fc || !cs)
		goto out;
	{
		VkAttachmentDescription ad = { .format = VK_FORMAT_R8G8B8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT, .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
			.storeOp = VK_ATTACHMENT_STORE_OP_STORE, .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
			.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED, .finalLayout = VK_IMAGE_LAYOUT_GENERAL };
		VkAttachmentReference ar = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
		VkSubpassDescription sd = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &ar };
		/* 上一帧对这张图的读写要先完；画完要能被采样、复制 */
		VkSubpassDependency dep[2] = {
			{ VK_SUBPASS_EXTERNAL, 0, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
			  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT, 0 }, /* 几种通道写成一样，才能混着用同一批管线 */
			{ 0, VK_SUBPASS_EXTERNAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
			  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT, 0 },
		};
		VkRenderPassCreateInfo ri = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, .attachmentCount = 1, .pAttachments = &ad, .subpassCount = 1,
			.pSubpasses = &sd, .dependencyCount = 2, .pDependencies = dep };
		VkDescriptorSetLayoutBinding bt = { 0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_FRAGMENT_BIT, NULL };
		VkDescriptorSetLayoutBinding bb = { 0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL };
		VkDescriptorSetLayoutCreateInfo di = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .bindingCount = 1, .pBindings = &bt };
		VkPushConstantRange pr = { VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(struct push) };
		VkPipelineLayoutCreateInfo pi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .pushConstantRangeCount = 1, .pPushConstantRanges = &pr };
		VkSamplerCreateInfo si = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO };
		VkDescriptorPoolSize ps[2] = { { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 16 }, { VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 16 } };
		VkDescriptorPoolCreateInfo dp = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, .maxSets = 32, .poolSizeCount = 2, .pPoolSizes = ps };
		TRY(vkCreateRenderPass(g.dev, &ri, NULL, &g.rp));
		ad.loadOp = VK_ATTACHMENT_LOAD_OP_LOAD, ad.initialLayout = VK_IMAGE_LAYOUT_GENERAL;
		TRY(vkCreateRenderPass(g.dev, &ri, NULL, &g.rp_load));
		TRY(vkCreateDescriptorSetLayout(g.dev, &di, NULL, &g.dsl_tex));
		di.pBindings = &bb;
		TRY(vkCreateDescriptorSetLayout(g.dev, &di, NULL, &g.dsl_buf));
		TRY(vkCreatePipelineLayout(g.dev, &pi, NULL, &g.pl_draw));
		pi.setLayoutCount = 1, pi.pSetLayouts = &g.dsl_tex;
		TRY(vkCreatePipelineLayout(g.dev, &pi, NULL, &g.pl_copy));
		pi.pSetLayouts = &g.dsl_buf;
		pr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
		TRY(vkCreatePipelineLayout(g.dev, &pi, NULL, &g.pl_comp));
		TRY(vkCreateSampler(g.dev, &si, NULL, &g.sampler));
		TRY(vkCreateDescriptorPool(g.dev, &dp, NULL, &g.dpool));
	}
	{
		const struct pipe_opt po = { .samples = VK_SAMPLE_COUNT_1_BIT };
		VkComputePipelineCreateInfo co = { .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO, .layout = g.pl_comp,
			.stage = { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_COMPUTE_BIT, .module = cs, .pName = "main" } };
		if (gfx_pipe(g.rp, g.pl_draw, vs, fs, &po, &g.p_tri) || gfx_pipe(g.rp, g.pl_draw, vs, ft, &po, &g.p_tile) ||
		    gfx_pipe(g.rp, g.pl_copy, vs, fc, &po, &g.p_copy))
			goto out;
		TRY(vkCreateComputePipelines(g.dev, VK_NULL_HANDLE, 1, &co, NULL, &g.p_fill));
	}
	ret = 0;
out:
	vkDestroyShaderModule(g.dev, vs, NULL);
	vkDestroyShaderModule(g.dev, fs, NULL);
	vkDestroyShaderModule(g.dev, ft, NULL);
	vkDestroyShaderModule(g.dev, fc, NULL);
	vkDestroyShaderModule(g.dev, cs, NULL);
	return ret;
}

static bool sync_fd_ok(VkExternalSemaphoreFeatureFlags want)
{
	VkPhysicalDeviceExternalSemaphoreInfo i = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO, .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
	VkExternalSemaphoreProperties p = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES };
	vkGetPhysicalDeviceExternalSemaphoreProperties(g.pdev, &i, &p);
	return (p.externalSemaphoreFeatures & want) == want;
}

static int st_device(void)
{
	int64_t t0 = now_ns();
	uint32_t n = 1, nq = 16, ne = 0;
	VkQueueFamilyProperties qf[16];
	VkExtensionProperties *ex = NULL;
	const char *on[12];
	uint32_t non = 0;
	double t_dev;
	VkResult r = vkEnumeratePhysicalDevices(g.inst, &n, &g.pdev);
	if (r != VK_SUCCESS && r != VK_INCOMPLETE)
		TRY(r);
	if (!n)
		FAILF("err=no_physical_device");
	vkGetPhysicalDeviceQueueFamilyProperties(g.pdev, &nq, qf);
	for (g.qfam = 0; g.qfam < nq; g.qfam++)
		if ((qf[g.qfam].queueFlags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) == (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT))
			break;
	if (g.qfam == nq)
		FAILF("err=no_graphics_queue families=%u", nq);
	vkGetPhysicalDeviceMemoryProperties(g.pdev, &g.mem);
	TRY(vkEnumerateDeviceExtensionProperties(g.pdev, NULL, &ne, NULL));
	if (!(ex = calloc(ne + 1, sizeof(*ex))))
		FAILF("err=host_oom");
	TRY(vkEnumerateDeviceExtensionProperties(g.pdev, NULL, &ne, ex));
	g.n_ext = ne;
	{
		bool memfd = false, drv = false, fmtlist = false, dmabuf = false, mod = false;
		for (uint32_t i = 0; i < ne; i++) {
			const char *e = ex[i].extensionName;
			memfd |= !strcmp(e, "VK_KHR_external_memory_fd");
			dmabuf |= !strcmp(e, "VK_EXT_external_memory_dma_buf");
			mod |= !strcmp(e, "VK_EXT_image_drm_format_modifier");
			fmtlist |= !strcmp(e, "VK_KHR_image_format_list");
			g.semfd |= !strcmp(e, "VK_KHR_external_semaphore_fd");
			g.fencefd |= !strcmp(e, "VK_KHR_external_fence_fd");
			g.foreign |= !strcmp(e, "VK_EXT_queue_family_foreign");
			g.marker |= !strcmp(e, "VK_AMD_buffer_marker");
			drv |= !strcmp(e, "VK_KHR_driver_properties");
		}
		g.dmabuf = memfd && dmabuf;
		g.modifier = g.dmabuf && mod && fmtlist;
		if (g.dmabuf)
			on[non++] = "VK_KHR_external_memory_fd", on[non++] = "VK_EXT_external_memory_dma_buf";
		if (g.modifier)
			on[non++] = "VK_KHR_image_format_list", on[non++] = "VK_EXT_image_drm_format_modifier";
		if (g.semfd)
			on[non++] = "VK_KHR_external_semaphore_fd";
		if (g.fencefd)
			on[non++] = "VK_KHR_external_fence_fd";
		if (g.foreign)
			on[non++] = "VK_EXT_queue_family_foreign";
		if (g.marker)
			on[non++] = "VK_AMD_buffer_marker";
		g.props = (VkPhysicalDeviceProperties2){ .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = drv ? &g.drv : NULL };
		g.drv.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
		vkGetPhysicalDeviceProperties2(g.pdev, &g.props);
	}
	if (g.props.properties.apiVersion < VK_API_VERSION_1_1)
		FAILF("err=api_below_1.1");
	{
		float prio = 1;
		VkDeviceQueueCreateInfo qi = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = g.qfam, .queueCount = 1, .pQueuePriorities = &prio };
		VkDeviceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1, .pQueueCreateInfos = &qi,
			.enabledExtensionCount = non, .ppEnabledExtensionNames = on };
		TRY(vkCreateDevice(g.pdev, &ci, NULL, &g.dev));
	}
	t_dev = ms_since(t0);
#define LOAD_D(n) if (!(vk##n = (PFN_vk##n)vkGetDeviceProcAddr(g.dev, "vk" #n))) FAILF("err=missing_vk" #n);
	DEV_FNS(LOAD_D)
#undef LOAD_D
#define LOAD_E(n) vk##n = (PFN_vk##n)vkGetDeviceProcAddr(g.dev, "vk" #n);
	EXT_FNS(LOAD_E)
#undef LOAD_E
	g.semfd = g.semfd && vkGetSemaphoreFdKHR && vkImportSemaphoreFdKHR &&
		  sync_fd_ok(VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT | VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT);
	g.fencefd = g.fencefd && vkGetFenceFdKHR && vkImportFenceFdKHR;
	g.marker = g.marker && vkCmdWriteBufferMarkerAMD;
	vkGetDeviceQueue(g.dev, g.qfam, 0, &g.q);
	{
		VkCommandPoolCreateInfo pi = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = g.qfam };
		TRY(vkCreateCommandPool(g.dev, &pi, NULL, &g.pool));
	}
	if (make_pipelines())
		goto out;
	{
		char nm[80];
		report(S_DEVICE, "PASS", "name=%s count=%u ms=%.1f pipeline_ms=%.1f", clean(g.props.properties.deviceName, nm, sizeof(nm)), n, t_dev, ms_since(t0) - t_dev);
	}
	free(ex);
	return 0;
out:
	free(ex);
	report(S_DEVICE, "FAIL", "%s", why);
	return -1;
}

static int st_info(void)
{
	const VkPhysicalDeviceProperties *p = &g.props.properties;
	char a[64];
	uint64_t heap = 0;
	unsigned cached = 0;
	for (uint32_t i = 0; i < g.mem.memoryHeapCount; i++)
		if (g.mem.memoryHeaps[i].size > heap)
			heap = g.mem.memoryHeaps[i].size;
	for (uint32_t i = 0; i < g.mem.memoryTypeCount; i++)
		if ((g.mem.memoryTypes[i].propertyFlags & 14) == 14) /* 可见、一致、带缓存 */
			cached = 1;
	report(S_INFO, p->limits.maxImageDimension2D >= 4096 && heap ? "PASS" : "FAIL",
	       "api=%u.%u.%u driver=%s id=%x:%x heap_mb=%llu types=%u cached=%u ext=%u dmabuf=%d mod=%d semfd=%d fencefd=%d foreign=%d marker=%d",
	       VK_API_VERSION_MAJOR(p->apiVersion), VK_API_VERSION_MINOR(p->apiVersion), VK_API_VERSION_PATCH(p->apiVersion),
	       clean(g.drv.driverInfo[0] ? g.drv.driverInfo : "none", a, 40), p->vendorID, p->deviceID, (unsigned long long)(heap >> 20),
	       g.mem.memoryTypeCount, cached, g.n_ext, g.dmabuf, g.modifier, g.semfd, g.fencefd, g.foreign, g.marker);
	return 0;
}

static int st_clear(void)
{
	struct img im = { 0 };
	struct buf b = { 0 };
	VkCommandBuffer cb;
	double ms = 0, sum = 0;
	int ok = 0;
	const uint32_t w = 257, h = 129; /* 不是 2 的幂：铺块和行距算错会露馅 */
	if (new_img(&im, w, h) || new_buf(&b, w * h * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT) || new_cmds(&cb, 1))
		goto out;
	for (uint32_t s = 1; s <= 4; s++) {
		uint8_t c[4] = CLEAR_BYTES(s);
		VkClearColorValue cv = { .float32 = { c[0] / 255.0f, c[1] / 255.0f, c[2] / 255.0f, c[3] / 255.0f } };
		VkImageSubresourceRange r = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
		memset(b.p, 0xCD, (size_t)w * h * 4);
		if (begin(cb))
			goto out;
		img_barrier(cb, im.i, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT,
			    VK_ACCESS_TRANSFER_WRITE_BIT);
		vkCmdClearColorImage(cb, im.i, VK_IMAGE_LAYOUT_GENERAL, &cv, 1, &r);
		copy_out(cb, &im, b.b, 0);
		if (run(cb, &ms) || for_cpu(&b))
			goto out;
		sum += ms;
		/* side 极小 = 整张都是清屏色 */
		if (check_px("clear", b.p, w * 4, w, h, 0.5f, s, 0))
			goto out;
	}
	ok = 1;
out:
	free_buf(&b);
	free_img(&im);
	if (ok)
		PASS(S_CLEAR, "size=%ux%u rounds=4 ms=%.2f", w, h, sum / 4);
	report(S_CLEAR, "FAIL", "%s", why);
	return -1;
}

static int st_triangle(void)
{
	struct img a = { 0 }, c = { 0 };
	struct buf b = { 0 };
	VkCommandBuffer cb;
	VkDescriptorSet ds;
	double ms = 0, ms2 = 0;
	int ok = 0;
	const uint32_t w = 700, h = 531;
	const float side = 300.5f;
	if (new_img(&a, w, h) || new_img(&c, w, h) || new_buf(&b, w * h * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT) || new_cmds(&cb, 1) ||
	    new_set(&ds, g.dsl_tex, a.v, VK_NULL_HANDLE))
		goto out;
	/* 1. 清屏 + 三角形，直接读回 */
	if (begin(cb))
		goto out;
	draw(cb, &a, side, 9, VK_NULL_HANDLE);
	copy_out(cb, &a, b.b, 0);
	if (run(cb, &ms) || for_cpu(&b) || check_px("draw", b.p, w * 4, w, h, side, 9, 0))
		goto out;
	/* 2. 同一次提交里画完马上采样到另一张（压缩格式最容易在这里坏） */
	if (begin(cb))
		goto out;
	draw(cb, &a, side, 77, VK_NULL_HANDLE);
	draw(cb, &c, 0, 0, ds);
	copy_out(cb, &c, b.b, 0);
	if (run(cb, &ms2) || for_cpu(&b) || check_px("sample", b.p, w * 4, w, h, side, 77, 1))
		goto out;
	ok = 1;
out:
	free_buf(&b);
	free_img(&a);
	free_img(&c);
	if (ok)
		PASS(S_TRIANGLE, "size=%ux%u draw_ms=%.2f sample_ms=%.2f", w, h, ms, ms2);
	report(S_TRIANGLE, "FAIL", "%s", why);
	return -1;
}

static int check_words(const char *what, const uint32_t *d, struct cpush p)
{
	uint32_t bad = 0, first = 0;
	/* 轮数多时逐个算太慢：头尾全查，中间抽样 */
	uint32_t stepn = p.rounds > 256 ? 4093 : 1;
	for (uint32_t i = 0; i < p.count; i += i < 16 || i + 16 >= p.count ? 1 : stepn)
		if (d[p.first + i] != expect_word(i, p.seed, p.rounds) && !bad++)
			first = i;
	if (bad && !why[0])
		snprintf(why, sizeof(why), "bad=%u what=%s first=%u got=%08x want=%08x", bad, what, first, d[p.first + first], expect_word(first, p.seed, p.rounds));
	return bad != 0;
}

static int st_compute(void)
{
	struct buf b = { 0 };
	VkCommandBuffer cb;
	VkDescriptorSet ds;
	double ms = 0;
	int ok = 0;
	struct cpush pc = { 5, 1000003, 12345, 4 };
	if (new_buf(&b, (pc.first + pc.count + 1) * 4ull, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) || new_cmds(&cb, 1) || new_set(&ds, g.dsl_buf, VK_NULL_HANDLE, b.b))
		goto out;
	memset(b.p, 0xEE, (size_t)b.size);
	if (begin(cb))
		goto out;
	fill(cb, ds, pc);
	if (run(cb, &ms) || for_cpu(&b) || check_words("compute", b.p, pc))
		goto out;
	if (((uint32_t *)b.p)[pc.first - 1] != 0xEEEEEEEEu || ((uint32_t *)b.p)[pc.first + pc.count] != 0xEEEEEEEEu)
		FAILF("bad=1 what=wrote_out_of_range");
	ok = 1;
out:
	free_buf(&b);
	if (ok)
		PASS(S_COMPUTE, "words=%u ms=%.2f", pc.count, ms);
	report(S_COMPUTE, "FAIL", "%s", why);
	return -1;
}

/* 重活：一块缓冲分 4 份，每份一次计算；rounds 由 st_fence 量出来（目标 40 ms 左右），syncmerge 接着用 */
#define PART 65536u
static uint32_t heavy_rounds = 64;

static int submit(VkCommandBuffer cb, uint32_t nw, const VkSemaphore *w, uint32_t ns, const VkSemaphore *s, VkFence f)
{
	VkPipelineStageFlags st[8];
	VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .waitSemaphoreCount = nw, .pWaitSemaphores = w, .pWaitDstStageMask = st,
		.commandBufferCount = cb ? 1 : 0, .pCommandBuffers = &cb, .signalSemaphoreCount = ns, .pSignalSemaphores = s };
	for (uint32_t i = 0; i < nw && i < ARRAY(st); i++)
		st[i] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
	TRY(vkQueueSubmit(g.q, 1, &si, f));
	return 0;
out:
	return -1;
}

static int new_sem(VkSemaphore *s, bool exportable)
{
	VkExportSemaphoreCreateInfo ei = { .sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO, .handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
	VkSemaphoreCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = exportable ? &ei : NULL };
	TRY(vkCreateSemaphore(g.dev, &ci, NULL, s));
	return 0;
out:
	return -1;
}

static int sem_to_fd(VkSemaphore s, int *fd)
{
	VkSemaphoreGetFdInfoKHR gi = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, .semaphore = s, .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
	TRY(vkGetSemaphoreFdKHR(g.dev, &gi, fd));
	return 0;
out:
	return -1;
}

/* 成功后 fd 归驱动 */
static int fd_to_sem(int fd, VkSemaphore s)
{
	VkImportSemaphoreFdInfoKHR ii = { .sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR, .semaphore = s, .flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT,
		.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT, .fd = fd };
	TRY(vkImportSemaphoreFdKHR(g.dev, &ii));
	return 0;
out:
	return -1;
}

static int record_heavy(VkCommandBuffer cb, VkDescriptorSet ds, uint32_t part, uint32_t seed, struct cpush *pc)
{
	*pc = (struct cpush){ part * PART, PART, seed, heavy_rounds };
	if (begin(cb))
		return -1;
	fill(cb, ds, *pc);
	TRY(vkEndCommandBuffer(cb));
	return 0;
out:
	return -1;
}

static int st_fence(void)
{
	struct buf b = { 0 };
	VkCommandBuffer cb;
	VkDescriptorSet ds;
	VkFence f = VK_NULL_HANDLE;
	VkSemaphore s = VK_NULL_HANDLE;
	struct cpush pc;
	double job = 0, poll_ms = 0, zero_ms, lat = 0, exp_ms = -1;
	int ok = 0, fd = -1;
	VkResult r;
	int64_t t0;
	if (new_buf(&b, PART * 4ull * 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) || new_cmds(&cb, 1) || new_set(&ds, g.dsl_buf, VK_NULL_HANDLE, b.b) || new_fence(&f))
		goto out;
	for (;; heavy_rounds *= 2) {
		if (record_heavy(cb, ds, 0, 1, &pc))
			goto out;
		t0 = now_ns();
		if (submit(cb, 0, NULL, 0, NULL, f))
			goto out;
		TRY(vkWaitForFences(g.dev, 1, &f, VK_TRUE, UINT64_MAX));
		job = ms_since(t0);
		TRY(vkResetFences(g.dev, 1, &f));
		if (job >= 40 || heavy_rounds >= 1u << 20)
			break;
	}
	/* 查一下状态、零超时的等都必须马上回来，不能等到干完（kgsl 把超时 0 当无限等） */
	if (record_heavy(cb, ds, 0, 2, &pc) || submit(cb, 0, NULL, 0, NULL, f))
		goto out;
	t0 = now_ns();
	r = vkGetFenceStatus(g.dev, f);
	poll_ms = ms_since(t0);
	if (r != VK_SUCCESS && r != VK_NOT_READY)
		TRY(r);
	t0 = now_ns();
	r = vkWaitForFences(g.dev, 1, &f, VK_TRUE, 0);
	zero_ms = ms_since(t0);
	if (r != VK_SUCCESS && r != VK_TIMEOUT)
		TRY(r);
	TRY(vkWaitForFences(g.dev, 1, &f, VK_TRUE, UINT64_MAX));
	if (for_cpu(&b) || check_words("after_wait", b.p, pc))
		goto out;
	if (job >= 20 && (poll_ms > job * 0.6 || zero_ms > job * 0.6))
		FAILF("err=poll_blocks job_ms=%.1f status_ms=%.2f zero_wait_ms=%.2f", job, poll_ms, zero_ms);
	TRY(vkResetFences(g.dev, 1, &f));
	/* 小提交的来回时间 */
	t0 = now_ns();
	for (int i = 0; i < 50; i++) {
		if (submit(VK_NULL_HANDLE, 0, NULL, 0, NULL, f))
			goto out;
		TRY(vkWaitForFences(g.dev, 1, &f, VK_TRUE, UINT64_MAX));
		TRY(vkResetFences(g.dev, 1, &f));
	}
	lat = ms_since(t0) / 50;
	/* 导出的 sync fd：poll 说完了，内容就必须真的在 */
	if (g.semfd) {
		if (new_sem(&s, true) || record_heavy(cb, ds, 1, 3, &pc) || submit(cb, 0, NULL, 1, &s, f) || sem_to_fd(s, &fd))
			goto out;
		t0 = now_ns();
		if (fd >= 0) {
			struct pollfd p = { fd, POLLIN, 0 };
			int n;
			do
				n = poll(&p, 1, 20000);
			while (n < 0 && errno == EINTR);
			if (n != 1 || !(p.revents & POLLIN))
				FAILF("err=sync_fd_poll ret=%d revents=%x", n, p.revents);
		}
		exp_ms = ms_since(t0);
		if (for_cpu(&b) || check_words("after_sync_fd", b.p, pc))
			goto out;
		TRY(vkWaitForFences(g.dev, 1, &f, VK_TRUE, UINT64_MAX));
	}
	ok = 1;
out:
	if (g.dev && !ok)
		vkDeviceWaitIdle(g.dev);
	if (fd >= 0)
		close(fd);
	vkDestroySemaphore(g.dev, s, NULL);
	vkDestroyFence(g.dev, f, NULL);
	free_buf(&b);
	if (ok)
		PASS(S_FENCE, "job_ms=%.1f rounds=%u status_ms=%.3f zero_wait_ms=%.3f empty_submit_us=%.0f sync_fd_ms=%.1f", job, heavy_rounds, poll_ms, zero_ms, lat * 1000, exp_ms);
	report(S_FENCE, "FAIL", "%s", why);
	return -1;
}

/* 同一次提交等几种来源不同的信号量：驱动里的时间戳、导入的 sync fd、两者交错的顺序。
 * 每一种都先放两个重活，再放一个等它们的提交，然后对内容。最后测「等任意一个」和内核的 SYNC_IOC_MERGE。 */
static int st_syncmerge(void)
{
	static const char *const mix[] = { "ts+fd", "fd+ts", "fd+fd", "ts+ts" };
	struct buf b = { 0 };
	VkCommandBuffer cb[3];
	VkDescriptorSet ds;
	VkFence f[3] = { 0 };
	VkSemaphore sig[2] = { 0 }, imp[2] = { 0 };
	struct cpush pc[3];
	int ok = 0, fds[2] = { -1, -1 }, merged = -1;
	double sum = 0, any_ms = -1;
	int64_t t0;
	if (!g.semfd) {
		report(S_SYNCMERGE, "SKIP", "reason=no_sync_fd");
		return 0;
	}
	if (new_buf(&b, PART * 4ull * 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) || new_cmds(cb, 3) || new_set(&ds, g.dsl_buf, VK_NULL_HANDLE, b.b))
		goto out;
	for (int i = 0; i < 3; i++)
		if (new_fence(&f[i]))
			goto out;
	for (int i = 0; i < 2; i++)
		if (new_sem(&sig[i], true) || new_sem(&imp[i], false))
			goto out;
	for (uint32_t m = 0; m < ARRAY(mix); m++) {
		VkSemaphore w[2];
		t0 = now_ns();
		for (uint32_t i = 0; i < 2; i++) {
			bool use_fd = m == 2 || (m == 0 && i == 1) || (m == 1 && i == 0);
			if (record_heavy(cb[i], ds, i, 100 + m * 4 + i, &pc[i]) || submit(cb[i], 0, NULL, 1, &sig[i], f[i]))
				goto out;
			w[i] = sig[i];
			if (use_fd) {
				if (sem_to_fd(sig[i], &fds[i]) || fd_to_sem(fds[i], imp[i]))
					goto out;
				fds[i] = -1; /* 归驱动了 */
				w[i] = imp[i];
			}
		}
		if (record_heavy(cb[2], ds, 2, 100 + m * 4 + 2, &pc[2]) || submit(cb[2], 2, w, 0, NULL, f[2]))
			goto out;
		TRY(vkWaitForFences(g.dev, 1, &f[2], VK_TRUE, UINT64_MAX));
		if (for_cpu(&b))
			goto out;
		for (int i = 0; i < 3; i++)
			if (check_words(mix[m], b.p, pc[i]))
				goto out;
		TRY(vkWaitForFences(g.dev, 2, f, VK_TRUE, 0)); /* 被等的两个这时必须已经完了 */
		TRY(vkResetFences(g.dev, 3, f));
		sum += ms_since(t0);
	}
	/* 等任意一个：f[2] 换成从 sync fd 导入的，跟两个时间戳混着等。应该在第一个完成时就回来 */
	for (uint32_t i = 0; i < 2; i++)
		if (record_heavy(cb[i], ds, i, 200 + i, &pc[i]) || submit(cb[i], 0, NULL, 1, &sig[i], f[i]) || sem_to_fd(sig[i], &fds[i]))
			goto out;
	if (g.fencefd && fds[1] >= 0) {
		VkImportFenceFdInfoKHR ii = { .sType = VK_STRUCTURE_TYPE_IMPORT_FENCE_FD_INFO_KHR, .fence = f[2], .flags = VK_FENCE_IMPORT_TEMPORARY_BIT,
			.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT, .fd = dup(fds[1]) };
		VkFence order[3] = { f[2], f[1], f[0] };
		VkResult r;
		if (ii.fd < 0)
			FAILF("err=dup errno=%d", errno);
		r = vkImportFenceFdKHR(g.dev, &ii);
		if (r != VK_SUCCESS)
			close(ii.fd);
		TRY(r);
		t0 = now_ns();
		TRY(vkWaitForFences(g.dev, 3, order, VK_FALSE, 20000000000ull));
		any_ms = ms_since(t0);
		TRY(vkGetFenceStatus(g.dev, f[0])); /* 同一队列按顺序跑，先完的只能是第一个 */
		if (for_cpu(&b) || check_words("wait_any", b.p, pc[0]))
			goto out;
	}
	if (fds[0] >= 0 && fds[1] >= 0) {
		struct sync_merge_data md = { .name = "gpu-hello", .fd2 = fds[1] };
		struct pollfd p = { -1, POLLIN, 0 };
		int n;
		if (ioctl(fds[0], SYNC_IOC_MERGE, &md))
			FAILF("err=SYNC_IOC_MERGE errno=%d", errno);
		p.fd = merged = md.fence;
		do
			n = poll(&p, 1, 20000);
		while (n < 0 && errno == EINTR);
		if (n != 1 || !(p.revents & POLLIN))
			FAILF("err=merged_poll ret=%d revents=%x", n, p.revents);
		if (for_cpu(&b) || check_words("ioctl_merge", b.p, pc[0]) || check_words("ioctl_merge", b.p, pc[1]))
			goto out;
	}
	TRY(vkWaitForFences(g.dev, 2, f, VK_TRUE, UINT64_MAX));
	ok = 1;
out:
	vkDeviceWaitIdle(g.dev);
	for (int i = 0; i < 2; i++) {
		if (fds[i] >= 0)
			close(fds[i]);
		vkDestroySemaphore(g.dev, sig[i], NULL);
		vkDestroySemaphore(g.dev, imp[i], NULL);
	}
	if (merged >= 0)
		close(merged);
	for (int i = 0; i < 3; i++)
		vkDestroyFence(g.dev, f[i], NULL);
	free_buf(&b);
	if (ok)
		PASS(S_SYNCMERGE, "mixes=%u avg_ms=%.1f any_ms=%.1f kernel_merge=%d", (unsigned)ARRAY(mix), sum / ARRAY(mix), any_ms, merged >= 0);
	report(S_SYNCMERGE, "FAIL", "%s", why);
	return -1;
}

static int st_stress(void)
{
	enum { RING = 3 };
	struct img a[RING] = { 0 }, c[RING] = { 0 };
	struct buf b = { 0 };
	VkCommandBuffer cb[RING], rb;
	VkDescriptorSet ds[RING];
	VkFence f[RING] = { 0 };
	int fd0, fd1, ok = 0, last[RING];
	double worst = 0, total, churn;
	int64_t t0, t1;
	const float side = (float)(opt_w < opt_h ? opt_w : opt_h) - 0.5f;
	if (new_buf(&b, (VkDeviceSize)opt_w * opt_h * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT) || new_cmds(cb, RING) || new_cmds(&rb, 1))
		goto out;
	for (int i = 0; i < RING; i++) {
		last[i] = -1;
		if (new_img(&a[i], opt_w, opt_h) || new_img(&c[i], opt_w, opt_h) || new_set(&ds[i], g.dsl_tex, a[i].v, VK_NULL_HANDLE) || new_fence(&f[i]))
			goto out;
	}
	fd0 = count_fds();
	t0 = t1 = now_ns();
	/* 每帧两遍：1080x2400 清屏加三角形，再整屏采样到另一张。最多三帧在飞 */
	for (int n = 0; n < opt_frames; n++) {
		int i = n % RING;
		double d;
		if (last[i] >= 0) {
			TRY(vkWaitForFences(g.dev, 1, &f[i], VK_TRUE, UINT64_MAX));
			TRY(vkResetFences(g.dev, 1, &f[i]));
		}
		if (begin(cb[i]))
			goto out;
		draw(cb[i], &a[i], side, (uint32_t)n, VK_NULL_HANDLE);
		draw(cb[i], &c[i], 0, 0, ds[i]);
		TRY(vkEndCommandBuffer(cb[i]));
		if (submit(cb[i], 0, NULL, 0, NULL, f[i]))
			goto out;
		last[i] = n;
		d = (double)(now_ns() - t1) / 1e6;
		if (d > worst)
			worst = d;
		t1 = now_ns();
	}
	for (int i = 0; i < RING; i++)
		if (last[i] >= 0)
			TRY(vkWaitForFences(g.dev, 1, &f[i], VK_TRUE, UINT64_MAX));
	total = ms_since(t0);
	/* 还在环里的最后三帧整张核对，带帧号的颜色能认出「少画了一帧」 */
	for (int i = 0; i < RING; i++) {
		if (last[i] < 0)
			continue;
		if (begin(rb))
			goto out;
		copy_out(rb, &c[i], b.b, 0);
		if (run(rb, NULL) || for_cpu(&b) || check_px("frame", b.p, opt_w * 4, opt_w, opt_h, side, (uint32_t)last[i], 1))
			goto out;
	}
	/* 显存反复申请、映射、写、释放：映射窗口或句柄漏了会在这里堆起来 */
	t0 = now_ns();
	for (uint32_t i = 0; i < 200; i++) {
		struct buf x;
		uint32_t *p;
		if (new_buf(&x, 1u << 20, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT))
			goto out;
		p = x.p;
		for (uint32_t k = 0; k < 1u << 18; k += 1024)
			p[k] = k ^ i;
		for (uint32_t k = 0; k < 1u << 18; k += 1024)
			if (p[k] != (k ^ i) && !why[0])
				snprintf(why, sizeof(why), "bad=1 what=mapped_memory round=%u word=%u got=%08x", i, k, p[k]);
		free_buf(&x);
		if (why[0])
			goto out;
	}
	churn = ms_since(t0) / 200;
	fd1 = count_fds();
	if (fd0 >= 0 && fd1 > fd0 + 2)
		FAILF("err=fd_leak before=%d after=%d", fd0, fd1);
	ok = 1;
out:
	vkDeviceWaitIdle(g.dev);
	for (int i = 0; i < RING; i++) {
		vkDestroyFence(g.dev, f[i], NULL);
		free_img(&a[i]);
		free_img(&c[i]);
	}
	free_buf(&b);
	if (ok)
		PASS(S_STRESS, "frames=%d size=%ux%u fps=%.1f ms=%.2f worst_ms=%.1f alloc_us=%.0f fds=%d", opt_frames, opt_w, opt_h, opt_frames * 1000.0 / total,
		     total / opt_frames, worst, churn * 1000, fd1);
	report(S_STRESS, "FAIL", "%s", why);
	return -1;
}

/* ------------------------------------------------------------------ */
/* 宿主的缓冲                                                            */
/* ------------------------------------------------------------------ */
static struct {
	int dev; /* /dev/vmbuf */
	uint32_t cb;
	struct vmbuf_buf i;
	struct img im;  /* 能当线性图导入时 */
	struct buf b;   /* 不能时：当缓冲导入，画完复制进去 */
	bool as_buffer;
	struct img tmp;
	uint8_t *map;
	uint32_t crc;   /* 最后一轮从客户机映射里算出来的 */
} v = { .dev = -1 };

/* 线性图能不能导入 dma-buf、能不能当渲染目标，问驱动 */
static bool can_import_image(void)
{
	VkPhysicalDeviceExternalImageFormatInfo ei = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO, .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT };
	VkPhysicalDeviceImageDrmFormatModifierInfoEXT mi = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT, .pNext = &ei, .drmFormatModifier = MOD_LINEAR };
	VkPhysicalDeviceImageFormatInfo2 fi = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, .pNext = &mi, .format = VK_FORMAT_R8G8B8A8_UNORM,
		.type = VK_IMAGE_TYPE_2D, .tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT, .usage = IMG_USAGE };
	VkExternalImageFormatProperties ep = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES };
	VkImageFormatProperties2 fp = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2, .pNext = &ep };
	return g.modifier && vkGetPhysicalDeviceImageFormatProperties2(g.pdev, &fi, &fp) == VK_SUCCESS &&
	       (ep.externalMemoryProperties.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT);
}

static int import_mem(uint32_t type_bits, VkDeviceSize need, const VkMemoryDedicatedAllocateInfo *ded, VkDeviceMemory *m)
{
	VkMemoryFdPropertiesKHR fp = { .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR, .memoryTypeBits = ~0u };
	VkImportMemoryFdInfoKHR ii = { .sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR, .pNext = ded, .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT };
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &ii, .allocationSize = v.i.size };
	VkResult r;
	if (vkGetMemoryFdPropertiesKHR)
		TRY(vkGetMemoryFdPropertiesKHR(g.dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, v.i.fd, &fp));
	if (need > v.i.size)
		FAILF("err=buffer_too_small need=%llu size=%llu", (unsigned long long)need, (unsigned long long)v.i.size);
	if (!(type_bits & fp.memoryTypeBits))
		FAILF("err=no_memory_type image=%x fd=%x", type_bits, fp.memoryTypeBits);
	ai.memoryTypeIndex = (uint32_t)__builtin_ctz(type_bits & fp.memoryTypeBits);
	if ((ii.fd = fcntl(v.i.fd, F_DUPFD_CLOEXEC, 0)) < 0)
		FAILF("err=dup errno=%d", errno);
	r = vkAllocateMemory(g.dev, &ai, NULL, m);
	if (r != VK_SUCCESS)
		close(ii.fd);
	TRY(r);
	return 0;
out:
	return -1;
}

static int st_import(void)
{
	struct vmbuf_test t = { .width = opt_w, .height = opt_h, .fourcc = DRM_ABGR8888 };
	struct stat st;
	off_t end;
	int64_t t0 = now_ns();
	v.dev = open("/dev/vmbuf", O_RDWR | O_CLOEXEC);
	if (v.dev < 0)
		FAILF("err=open_vmbuf errno=%d", errno);
	if (ioctl(v.dev, VMBUF_TEST_ALLOC, &t))
		FAILF("err=TEST_ALLOC errno=%d", errno);
	v.cb = t.cb;
	v.i = (struct vmbuf_buf){ .cb = 0xFFFFFFF0u, .fd = -1 };
	if (ioctl(v.dev, VMBUF_GET, &v.i) == 0 || errno != ENOENT)
		FAILF("err=GET_of_unknown_cb errno=%d", errno);
	v.i = (struct vmbuf_buf){ .cb = v.cb, .fd = -1 };
	if (ioctl(v.dev, VMBUF_GET, &v.i)) {
		v.i.fd = -1;
		FAILF("err=GET errno=%d", errno);
	}
	end = lseek(v.i.fd, 0, SEEK_END);
	if (v.i.fd < 0 || fstat(v.i.fd, &st) || v.i.width != opt_w || v.i.height != opt_h || v.i.fourcc != DRM_ABGR8888 || v.i.modifier != MOD_LINEAR ||
	    v.i.stride < opt_w * 4 || v.i.size < (uint64_t)v.i.stride * opt_h || end < 0 || (uint64_t)end < v.i.size)
		FAILF("err=bad_reply fd=%d w=%u h=%u stride=%u fourcc=%08x mod=%llx size=%llu end=%lld", v.i.fd, v.i.width, v.i.height, v.i.stride, v.i.fourcc,
		      (unsigned long long)v.i.modifier, (unsigned long long)v.i.size, (long long)end);
	if (!g.dmabuf)
		FAILF("err=driver_has_no_dma_buf_import");
	if (can_import_image()) {
		VkSubresourceLayout pl = { .rowPitch = v.i.stride };
		VkImageDrmFormatModifierExplicitCreateInfoEXT mi = { .sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT,
			.drmFormatModifier = MOD_LINEAR, .drmFormatModifierPlaneCount = 1, .pPlaneLayouts = &pl };
		VkExternalMemoryImageCreateInfo xi = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, .pNext = &mi, .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT };
		VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &xi, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
			.extent = { opt_w, opt_h, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
			.tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT, .usage = IMG_USAGE };
		VkMemoryDedicatedAllocateInfo di = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO };
		VkMemoryRequirements mr;
		v.im.w = opt_w, v.im.h = opt_h;
		TRY(vkCreateImage(g.dev, &ci, NULL, &v.im.i));
		vkGetImageMemoryRequirements(g.dev, v.im.i, &mr);
		di.image = v.im.i;
		if (import_mem(mr.memoryTypeBits, mr.size, &di, &v.im.m))
			goto out;
		TRY(vkBindImageMemory(g.dev, v.im.i, v.im.m, 0));
		if (img_views(&v.im))
			goto out;
	} else {
		VkExternalMemoryBufferCreateInfo xi = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO, .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT };
		VkBufferCreateInfo bi = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .pNext = &xi, .size = (VkDeviceSize)v.i.stride * opt_h, .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT };
		VkMemoryDedicatedAllocateInfo di = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO };
		VkMemoryRequirements mr;
		if (v.i.stride % 4)
			FAILF("err=stride_not_whole_pixels stride=%u", v.i.stride);
		v.as_buffer = true;
		TRY(vkCreateBuffer(g.dev, &bi, NULL, &v.b.b));
		vkGetBufferMemoryRequirements(g.dev, v.b.b, &mr);
		di.buffer = v.b.b;
		if (import_mem(mr.memoryTypeBits, bi.size, &di, &v.b.m))
			goto out;
		TRY(vkBindBufferMemory(g.dev, v.b.b, v.b.m, 0));
		if (new_img(&v.tmp, opt_w, opt_h))
			goto out;
	}
	PASS(S_IMPORT, "cb=%u size=%ux%u stride=%u bytes=%llu as=%s ms=%.1f", v.cb, opt_w, opt_h, v.i.stride, (unsigned long long)v.i.size,
	     v.as_buffer ? "buffer" : "image", ms_since(t0));
out:
	report(S_IMPORT, "FAIL", "%s", why);
	return -1;
}

#define CB_SIDE ((float)(opt_w < opt_h ? opt_w : opt_h) - 100.5f)

static int render_cb(uint32_t seed, double *ms)
{
	VkCommandBuffer cb;
	struct img *im = v.as_buffer ? &v.tmp : &v.im;
	if (new_cmds(&cb, 1) || begin(cb))
		return -1;
	draw(cb, im, CB_SIDE, seed, VK_NULL_HANDLE);
	if (v.as_buffer) {
		copy_out(cb, im, v.b.b, v.i.stride / 4);
	} else {
		/* 交给设备外面的读者（渲染器、送显）：放弃所有权，缓存该写回的写回 */
		VkImageMemoryBarrier b = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
			.oldLayout = VK_IMAGE_LAYOUT_GENERAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = g.qfam,
			.dstQueueFamilyIndex = g.foreign ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_EXTERNAL, .image = im->i,
			.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &b);
	}
	return run(cb, ms);
}

static int sync_buf(uint64_t flags)
{
	struct dma_buf_sync s = { flags };
	int r;
	do
		r = ioctl(v.i.fd, DMA_BUF_IOCTL_SYNC, &s);
	while (r < 0 && errno == EINTR);
	return r;
}

/* 从客户机自己的映射看一遍内容，顺便算 CRC */
static int look(uint32_t seed)
{
	if (sync_buf(DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ))
		FAILF("err=DMA_BUF_SYNC errno=%d", errno);
	v.crc = 0;
	for (uint32_t y = 0; y < opt_h; y++)
		v.crc = crc32z(v.crc, v.map + (size_t)y * v.i.stride, (size_t)opt_w * 4);
	if (check_px("guest_map", v.map, v.i.stride, opt_w, opt_h, CB_SIDE, seed, 0)) {
		sync_buf(DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ);
		goto out;
	}
	if (sync_buf(DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ))
		FAILF("err=DMA_BUF_SYNC_END errno=%d", errno);
	return 0;
out:
	return -1;
}

static int st_render(void)
{
	double ms = 0;
	v.map = mmap(NULL, v.i.size, PROT_READ | PROT_WRITE, MAP_SHARED, v.i.fd, 0);
	if (v.map == MAP_FAILED) {
		v.map = NULL;
		FAILF("err=mmap errno=%d", errno);
	}
	/* 先让 CPU 写满别的内容：后面看到的只能是 GPU 画的 */
	if (sync_buf(DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE))
		FAILF("err=DMA_BUF_SYNC errno=%d", errno);
	memset(v.map, 0x5A, v.i.size);
	if (sync_buf(DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE))
		FAILF("err=DMA_BUF_SYNC_END errno=%d", errno);
	if (render_cb(40, &ms) || look(40))
		goto out;
	PASS(S_RENDER, "ms=%.2f guest_crc=%08x", ms, v.crc);
out:
	report(S_RENDER, "FAIL", "%s", why);
	return -1;
}

/* 宿主那边用 CPU 读同一块缓冲算 CRC。换着内容来几轮：只对第一轮说明不了缓存有没有写回 */
static int st_check(void)
{
	struct vmbuf_test t = { .cb = v.cb };
	double ms = 0, sum = 0, host = 0;
	enum { ROUNDS = 4 };
	for (uint32_t i = 0; i < ROUNDS; i++) {
		int64_t t0;
		if (render_cb(41 + i, &ms))
			goto out;
		sum += ms;
		/* 先问宿主再看自己的映射：自己先读可能顺手把缓存冲了，盖住问题 */
		t0 = now_ns();
		if (ioctl(v.dev, VMBUF_TEST_CHECK, &t))
			FAILF("err=TEST_CHECK errno=%d", errno);
		host += ms_since(t0);
		if (look(41 + i))
			goto out;
		if (t.crc != v.crc)
			FAILF("bad=crc round=%u host=%08x guest=%08x", i, t.crc, v.crc);
	}
	PASS(S_CHECK, "rounds=%d crc=%08x ms=%.2f host_ms=%.1f", ROUNDS, v.crc, sum / ROUNDS, host / ROUNDS);
out:
	report(S_CHECK, "FAIL", "%s", why);
	return -1;
}

static void vmbuf_done(void)
{
	if (v.map)
		munmap(v.map, v.i.size);
	if (g.dev && !g.lost) {
		vkDeviceWaitIdle(g.dev);
		free_img(&v.im);
		free_img(&v.tmp);
		free_buf(&v.b);
	}
	if (v.i.fd >= 0 && v.dev >= 0)
		close(v.i.fd);
	if (v.dev >= 0) {
		struct vmbuf_test t = { .cb = v.cb };
		if (v.cb)
			ioctl(v.dev, VMBUF_TEST_FREE, &t);
		close(v.dev);
	}
}

/* ------------------------------------------------------------------ */
/* 分块渲染画错地方：整屏的线性图，每个像素带着自己的坐标                       */
/* ------------------------------------------------------------------ */
/* 三层。0：清屏，几遍整屏；1：留着原内容（整张读回分块内存），画 8 块；2：同样，但渲染区域只是中间一块，不对齐任何边界。
   1、2 层每块重复画几遍：Turnip 按上几帧的重复绘制量挑分块还是直接画，少了它不挑分块，这一步就测不到 */
enum { TILE_FRAMES = 4, TILE_FULL = 6, TILE_RECTS = 8, TILE_REP = 6, TILE_JUNK = 3 };
#define TILE_TAG(frame, layer) (0x40u + (unsigned)(frame) * 4 + (unsigned)(layer))

/* 第 l 层的渲染区域 / 其中第 i 块 */
static VkRect2D tile_area(uint32_t w, uint32_t h, int l)
{
	if (l < 2)
		return (VkRect2D){ { 0, 0 }, { w, h } };
	return (VkRect2D){ { (int32_t)(w / 7 | 1), (int32_t)(h / 4 | 1) }, { w / 2 | 1, h / 2 | 1 } };
}
static VkRect2D tile_rect(uint32_t w, uint32_t h, int l, uint32_t i)
{
	VkRect2D a = tile_area(w, h, l);
	uint32_t rw = a.extent.width / 3, rh = a.extent.height / 3, k = l == 1 ? i : TILE_RECTS - 1 - i; /* 两层的对角线方向相反 */
	a.offset.x += (int32_t)((a.extent.width - rw) * k / (TILE_RECTS - 1));
	a.offset.y += (int32_t)((a.extent.height - rh) * i / (TILE_RECTS - 1));
	a.extent = (VkExtent2D){ rw, rh };
	return a;
}

static void tile_pass(VkCommandBuffer cb, struct img *im, int frame, int l)
{
	VkClearValue cv = { .color.float32 = { 0, 0, 0, 0 } };
	VkRenderPassBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = l ? g.rp_load : g.rp, .framebuffer = im->fb,
		.renderArea = tile_area(im->w, im->h, l), .clearValueCount = 1, .pClearValues = &cv };
	VkViewport vp = { 0, 0, (float)im->w, (float)im->h, 0, 1 };
	struct push pc = { (float)im->w, (float)im->h, 0, 0 };
	vkCmdBeginRenderPass(cb, &bi, VK_SUBPASS_CONTENTS_INLINE);
	vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, g.p_tile);
	vkCmdSetViewport(cb, 0, 1, &vp);
	for (uint32_t i = 0; i < (l ? TILE_RECTS * TILE_REP : TILE_FULL); i++) {
		VkRect2D sc = l ? tile_rect(im->w, im->h, l, i % TILE_RECTS) : bi.renderArea;
		/* 最后一遍才是对的层号：绘制顺序乱了也看得出来 */
		pc.seed = TILE_TAG(frame, l ? (i / TILE_RECTS == TILE_REP - 1 ? l : TILE_JUNK) : (i == TILE_FULL - 1 ? 0 : TILE_JUNK));
		vkCmdSetScissor(cb, 0, 1, &sc);
		vkCmdPushConstants(cb, g.pl_draw, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(pc), &pc);
		vkCmdDraw(cb, 3, 1, 0, 0);
	}
	vkCmdEndRenderPass(cb);
}

static int gcd_ish(const uint32_t *b, uint32_t n, uint32_t w)
{
	/* 条宽：至少 7/8 的交界处都是它的倍数的最大宽度。交界太少说明不了什么 */
	if (n >= 4)
		for (uint32_t s = w / 3; s >= 2; s--) {
			uint32_t k = 0;
			for (uint32_t i = 0; i < n; i++)
				k += b[i] % s == 0;
			if (k * 8 >= n * 7)
				return (int)s;
		}
	return 0;
}

/* 核对一帧。对 → 0；不对 → why 里写：条宽、隔几条重复一次、错位最多的三种（dx:dy = 这里显示的内容本来在 x+dx, y+dy）、
   坏的行范围、认不出来的（blank：没画到、别的帧）、位置对但层不对的（layer） */
static int look_tiles(const uint8_t *p, size_t pitch, uint32_t w, uint32_t h, int frame, const uint8_t *want)
{
	enum { NMOVE = 32, NONE = 0x7fff };
	struct { int dx, dy; uint32_t n; } mv[NMOVE], t;
	uint32_t nmv = 0, bad = 0, blank = 0, layer = 0, y0 = 0, y1 = 0, fx = 0, best = 0, nb = 0;
	uint32_t *row = malloc(w * 4), *edge = malloc(w * 4);
	int *mx = malloc(w * sizeof(int)), *my = malloc(w * sizeof(int)), *bmx = malloc(w * sizeof(int)), *bmy = malloc(w * sizeof(int));
	int strip, period = 0, ret = -1, n;
	if (!row || !edge || !mx || !my || !bmx || !bmy)
		FAILF("err=host_oom");
	for (uint32_t y = 0; y < h; y++) {
		uint32_t ch = 0;
		memcpy(row, p + y * pitch, w * 4); /* 这块内存可能不带缓存，一次搬一行 */
		for (uint32_t x = 0; x < w; x++) {
			uint32_t v = row[x], vx = v & 4095, vy = v >> 12 & 4095, tag = v >> 24;
			bool ok = tag - TILE_TAG(frame, 0) < 4 && vx < w && vy < h;
			mx[x] = ok ? (int)vx - (int)x : NONE, my[x] = ok ? (int)vy - (int)y : NONE;
			ch += x && (mx[x] != mx[x - 1] || my[x] != my[x - 1]);
			if (ok && !mx[x] && !my[x] && tag == TILE_TAG(frame, want[(size_t)y * w + x]))
				continue;
			if (!bad++)
				y0 = y, fx = x;
			y1 = y;
			if (!ok) {
				blank++;
			} else if (!mx[x] && !my[x]) {
				layer++;
			} else {
				uint32_t i = 0;
				while (i < nmv && (mv[i].dx != mx[x] || mv[i].dy != my[x]))
					i++;
				if (i == nmv && nmv < NMOVE)
					mv[nmv].dx = mx[x], mv[nmv].dy = my[x], mv[nmv++].n = 0;
				if (i < nmv)
					mv[i].n++;
			}
		}
		if (ch > best) {
			best = ch;
			memcpy(bmx, mx, w * sizeof(int));
			memcpy(bmy, my, w * sizeof(int));
		}
	}
	ret = 0;
	if (!bad)
		goto out;
	ret = -1;
	/* 变化最多的那一行：交界在哪、隔几条重复 */
	for (uint32_t x = 1; x < w; x++)
		if (bmx[x] != bmx[x - 1] || bmy[x] != bmy[x - 1])
			edge[nb++] = x;
	strip = gcd_ish(edge, nb, w);
	for (int k = 1; strip && k <= 16 && !period; k++) {
		uint32_t same = 0, all = 0;
		for (uint32_t x = (uint32_t)strip / 2; x + (uint32_t)(k * strip) < w; x += (uint32_t)strip, all++)
			same += bmx[x] == bmx[x + (uint32_t)(k * strip)] && bmy[x] == bmy[x + (uint32_t)(k * strip)];
		if (all >= 4 && same * 8 >= all * 7)
			period = k;
	}
	for (uint32_t i = 0; i < nmv && i < 3; i++)
		for (uint32_t j = i + 1; j < nmv; j++)
			if (mv[j].n > mv[i].n)
				t = mv[i], mv[i] = mv[j], mv[j] = t;
	n = snprintf(why, sizeof(why), "bad=%u/%u frame=%d strip=%d period=%d", bad, w * h, frame, strip, period);
	/* 每个数最多十来位，三种写完也到不了 200 */
	for (uint32_t i = 0; i < nmv && i < 3; i++)
		n += snprintf(why + n, sizeof(why) - (size_t)n, " move%u=%+d:%+d n%u=%u", i + 1, mv[i].dx, mv[i].dy, i + 1, mv[i].n);
	snprintf(why + n, sizeof(why) - (size_t)n, " rows=%u-%u first=%u blank=%u layer=%u", y0, y1, fx, blank, layer);
out:
	free(row), free(edge), free(mx), free(my), free(bmx), free(bmy);
	return ret;
}

/* 屏幕缓冲就是线性图，所以测线性图，直接看它的内存，不经过另一次复制。b 只借它的映射和作废 */
#define LINEAR_USAGE (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
static bool linear_ok(uint32_t w, uint32_t h)
{
	VkPhysicalDeviceImageFormatInfo2 fi = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, .format = VK_FORMAT_R8G8B8A8_UNORM, .type = VK_IMAGE_TYPE_2D,
		.tiling = VK_IMAGE_TILING_LINEAR, .usage = LINEAR_USAGE };
	VkImageFormatProperties2 fp = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2 };
	return vkGetPhysicalDeviceImageFormatProperties2(g.pdev, &fi, &fp) == VK_SUCCESS && fp.imageFormatProperties.maxExtent.width >= w &&
	       fp.imageFormatProperties.maxExtent.height >= h;
}
static int new_linear(struct img *im, struct buf *b, VkSubresourceLayout *sl, uint32_t w, uint32_t h, VkImageLayout first)
{
	VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
		.extent = { w, h, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_LINEAR,
		.usage = LINEAR_USAGE, .initialLayout = first };
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	VkImageSubresource sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0 };
	VkMemoryRequirements mr;
	int t;
	im->w = w, im->h = h;
	TRY(vkCreateImage(g.dev, &ci, NULL, &im->i));
	vkGetImageMemoryRequirements(g.dev, im->i, &mr);
	t = host_type(mr.memoryTypeBits);
	if (t < 0)
		FAILF("err=no_host_visible_memory");
	b->coherent = g.mem.memoryTypes[t].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
	b->cached = g.mem.memoryTypes[t].propertyFlags & VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
	b->size = ai.allocationSize = mr.size, ai.memoryTypeIndex = (uint32_t)t;
	TRY(vkAllocateMemory(g.dev, &ai, NULL, &im->m));
	TRY(vkBindImageMemory(g.dev, im->i, im->m, 0));
	TRY(vkMapMemory(g.dev, im->m, 0, VK_WHOLE_SIZE, 0, &b->p));
	b->m = im->m;
	vkGetImageSubresourceLayout(g.dev, im->i, &sr, sl);
	return img_views(im);
out:
	return -1;
}

static int st_tiles(void)
{
	VkSubresourceLayout sl;
	struct img im = { 0 };
	struct buf b = { 0 };
	VkCommandBuffer cb;
	uint8_t *want = NULL;
	double ms = 0, sum = 0;
	int ok = 0;
	if (!linear_ok(opt_w, opt_h)) {
		report(S_TILES, "SKIP", "reason=no_linear_target");
		return 0;
	}
	if (!(want = calloc(opt_w, opt_h)))
		FAILF("err=host_oom");
	for (int l = 1; l <= 2; l++)
		for (uint32_t i = 0; i < TILE_RECTS; i++) {
			VkRect2D r = tile_rect(opt_w, opt_h, l, i);
			for (uint32_t y = 0; y < r.extent.height; y++)
				memset(want + ((size_t)r.offset.y + y) * opt_w + r.offset.x, l, r.extent.width);
		}
	if (new_linear(&im, &b, &sl, opt_w, opt_h, VK_IMAGE_LAYOUT_UNDEFINED) || new_cmds(&cb, 1))
		goto out;
	for (int f = 0; f < TILE_FRAMES; f++) {
		if (begin(cb))
			goto out;
		for (int l = 0; l < 3; l++)
			tile_pass(cb, &im, f, l);
		to_host(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
		if (run(cb, &ms) || for_cpu(&b))
			goto out;
		sum += ms;
		if (look_tiles((const uint8_t *)b.p + sl.offset, (size_t)sl.rowPitch, opt_w, opt_h, f, want))
			goto out;
	}
	ok = 1;
out:
	free(want);
	if (!g.lost)
		free_img(&im);
	if (ok)
		PASS(S_TILES, "size=%ux%u stride=%u frames=%d ms=%.2f", opt_w, opt_h, (unsigned)sl.rowPitch, TILE_FRAMES, sum / TILE_FRAMES);
	report(S_TILES, "FAIL", "%s", why);
	return -1;
}

/* ------------------------------------------------------------------ */
/* 强制分块再测一遍                                                      */
/* ------------------------------------------------------------------ */
/* TU_DEBUG 驱动只读一次，所以要另一个进程；在加载驱动、开线程之前 fork 好，让它等着，别的步骤都完了才放行：
   分块在有的芯片上会让 GPU 报错，放最后就碰不到前面的结果。不用 exec：虚拟机里 /proc/self/exe 是链接器 */
static struct { pid_t pid; int go, out; } kid = { -1, -1, -1 };

static void guard(void)
{
	static char stack[65536];
	stack_t ss = { .ss_sp = stack, .ss_size = sizeof(stack) };
	struct sigaction sa = { .sa_handler = on_signal, .sa_flags = SA_ONSTACK };
	const int sigs[] = { SIGSEGV, SIGBUS, SIGABRT, SIGILL, SIGFPE, SIGSYS, SIGTERM };
	pthread_t th;
	sigaltstack(&ss, NULL);
	for (size_t i = 0; i < ARRAY(sigs); i++)
		sigaction(sigs[i], &sa, NULL);
	signal(SIGPIPE, SIG_IGN);
	step_begin(S_LOAD, 0);
	if (pthread_create(&th, NULL, watchdog, NULL) == 0)
		pthread_detach(th);
}

/* TU_DEBUG 改成 first 打头，原来的词跟在后面，drop 里有的去掉（前后都有空格的一串） */
static void set_tu(const char *first, const char *drop)
{
	char in[256], out[300], k[260], *p = in, *w;
	snprintf(in, sizeof(in), "%s", getenv("TU_DEBUG") ? getenv("TU_DEBUG") : "");
	snprintf(out, sizeof(out), "%s", first);
	while ((w = strsep(&p, ", "))) {
		snprintf(k, sizeof(k), " %s ", w);
		if (*w && !strstr(drop, k))
			strcat(strcat(out, ","), w);
	}
	setenv("TU_DEBUG", out, 1);
}
/* sysmem 比 gmem 优先，要去掉 */
static void force_gmem(void) { set_tu("gmem", " gmem sysmem "); }

static void kid_main(const char *path, int go, int out) __attribute__((noreturn));
static void kid_main(const char *path, int go, int out)
{
	char c;
	ssize_t r;
	prctl(PR_SET_PDEATHSIG, SIGKILL);
	do
		r = read(go, &c, 1);
	while (r < 0 && errno == EINTR);
	if (r != 1)
		_exit(0); /* 父进程不测了 */
	out_fd = out, opt_vmbuf = 0;
	force_gmem();
	guard();
	if (!st_load(path)) {
		step_begin(S_INSTANCE, 0);
		if (!st_instance()) {
			step_begin(S_DEVICE, 0);
			if (!st_device()) {
				step_begin(S_TILES, 0);
				st_tiles();
			}
		}
	}
	_exit(0);
}

static void kid_fork(const char *path)
{
	int a[2], b[2];
	if (pipe2(a, O_CLOEXEC))
		return;
	if (pipe2(b, O_CLOEXEC)) {
		close(a[0]), close(a[1]);
		return;
	}
	kid.pid = fork();
	if (!kid.pid) {
		close(a[1]), close(b[0]);
		kid_main(path, a[0], b[1]);
	}
	close(a[0]), close(b[1]);
	kid.go = a[1], kid.out = b[0];
}

/* 不管结果怎样都不算失败：驱动平时可以不走分块，这里只是说这块 GPU 上分块好不好用 */
static int st_gmem(void)
{
	static char t[4096];
	size_t n = 0;
	int64_t end = now_ns() + (int64_t)(opt_timeout + 5) * 1000000000;
	char *f, *e, step[24] = "?";
	bool eof = false;
	if (!opt_gmem || kid.pid < 0) {
		report(S_GMEM, "SKIP", "reason=%s", opt_gmem ? "no_fork" : "not_asked");
		return 0;
	}
	if (g.drv.driverID != VK_DRIVER_ID_MESA_TURNIP) {
		report(S_GMEM, "SKIP", "reason=not_turnip");
		return 0;
	}
	(void)!write(kid.go, "g", 1);
	while (n < sizeof(t) - 1 && !eof && now_ns() < end) {
		struct pollfd p = { kid.out, POLLIN, 0 };
		ssize_t r;
		if (poll(&p, 1, 100) <= 0)
			continue;
		r = read(kid.out, t + n, sizeof(t) - 1 - n);
		if (r > 0)
			n += (size_t)r;
		else
			eof = !r || errno != EINTR;
	}
	t[n] = 0;
	kill(kid.pid, SIGKILL);
	waitpid(kid.pid, NULL, WNOHANG); /* 可能卡在内核里，不等 */
	if ((f = strstr(t, " FAIL ")) || (f = strstr(t, "GPU tiles PASS ")) || (f = strstr(t, "GPU tiles SKIP "))) {
		char *l = f;
		while (l > t && l[-1] != '\n')
			l--;
		if ((e = strchr(l, '\n')))
			*e = 0;
		sscanf(l, "GPU %23s", step);
		f = strchr(strchr(l + 4, ' ') + 1, ' ');
		f = f ? f + 1 : t + n;
		if (strstr(l, " PASS "))
			report(S_GMEM, "PASS", "info=clean %s", f);
		else if (!strncmp(f, "bad=", 4) && !strcmp(step, "tiles"))
			report(S_GMEM, "SKIP", "info=corrupt %s", f);
		else
			report(S_GMEM, "SKIP", "info=failed step=%s %s", step, f);
	} else {
		report(S_GMEM, "SKIP", "info=%s", eof ? "no_answer" : "hang");
	}
	return 0;
}

/* ------------------------------------------------------------------ */
#include "matrix.h"
#include "texels.h"
#include "speed.h"

/* ------------------------------------------------------------------ */
static int usage(void)
{
	fprintf(stderr, "用法：gpu-hello <libvulkan.so 路径> [--vmbuf] [--frames N] [--size 宽x高] [--tu-debug 选项] [--timeout 秒] [--no-gmem] [--matrix-ms 毫秒] [--other 库] [--glyph-ms 毫秒] [--glyph-only] [--speed-only] [--speed-ms 毫秒]\n");
	return 64;
}

int main(int argc, char **argv)
{
	const char *path = NULL;
	int (*const fn[S_COUNT])(void) = { NULL, st_instance, st_device, st_info, st_clear, st_triangle, st_compute, st_fence, st_syncmerge, st_stress, st_tiles, st_import,
					   st_render, st_check, st_gmem, st_matrix, st_texels };
	const char *skip = NULL;
	for (int i = 1; i < argc; i++) {
		const char *a = argv[i], *val = i + 1 < argc ? argv[i + 1] : NULL;
		char *e;
		if (!strcmp(a, "--vmbuf")) {
			opt_vmbuf = 1;
		} else if (!strcmp(a, "--no-gmem")) {
			opt_gmem = 0;
		} else if (!strcmp(a, "--frames") && val) {
			opt_frames = (int)strtol(val, &e, 10), i++;
			if (*e || e == val || opt_frames < 1 || opt_frames > 1000000)
				return usage();
		} else if (!strcmp(a, "--timeout") && val) {
			opt_timeout = (int)strtol(val, &e, 10), i++;
			if (*e || e == val || opt_timeout < 1 || opt_timeout > 3600)
				return usage();
		} else if (!strcmp(a, "--matrix-ms") && val) {
			opt_matrix_ms = (int)strtol(val, &e, 10), i++;
			if (*e || e == val || (opt_matrix_ms && opt_matrix_ms < 100) || opt_matrix_ms > 600000)
				return usage();
		} else if (!strcmp(a, "--glyph-ms") && val) {
			opt_glyph_ms = (int)strtol(val, &e, 10), i++;
			if (*e || e == val || opt_glyph_ms < 0 || opt_glyph_ms > 600000)
				return usage();
		} else if (!strcmp(a, "--glyph-only")) {
			opt_glyph_only = 1;
		} else if (!strcmp(a, "--speed-only")) {
			opt_speed = 1, opt_w = 1440, opt_h = 3168;
		} else if (!strcmp(a, "--speed-ms") && val) {
			opt_speed_ms = (int)strtol(val, &e, 10), i++;
			if (*e || e == val || opt_speed_ms < 100 || opt_speed_ms > 600000)
				return usage();
		} else if (!strcmp(a, "--other") && val) {
			opt_other = val, i++;
		} else if (!strcmp(a, "--size") && val) {
			char end;
			i++;
			if (sscanf(val, "%ux%u%c", &opt_w, &opt_h, &end) != 2 || opt_w < 128 || opt_h < 128 || opt_w > 4096 || opt_h > 4096)
				return usage();
		} else if (!strcmp(a, "--tu-debug") && val) {
			setenv("TU_DEBUG", val, 1), i++;
		} else if (*a == '-' || path) {
			return usage();
		} else {
			path = a;
		}
	}
	if (!path)
		return usage();
	setenv("MESA_LOG", "file", 0); /* 驱动报错写到 stderr，跟结果一起收走；安卓上默认只进 logcat */
	v.i.fd = -1;
	if (opt_speed)
		return speed_main(path);
	if (opt_gmem && !opt_glyph_only)
		kid_fork(path);
	if (opt_gmem && !opt_glyph_only && opt_matrix_ms)
		mx_fork(path);
	if (opt_gmem && opt_glyph_ms)
		tx_fork(path);
	guard();
	if (st_load(path))
		skip = "load_failed";
	for (int s = S_INSTANCE; s < S_COUNT; s = after(s)) {
		why[0] = 0;
		if (skip && !(s >= S_GMEM && !strcmp(skip, "cb_failed"))) {
			report(s, "SKIP", "reason=%s", skip);
			continue;
		}
		step_begin(s, s == S_STRESS ? opt_frames / 20 : s == S_GMEM ? 10 : s == S_MATRIX ? opt_matrix_ms / 1000 + 1 : s == S_TEXELS ? opt_glyph_ms / 1000 + 1 : 0);
		if (fn[s]()) {
			/* 没设备、丢了设备，后面都没法做；别的步骤互不依赖，接着跑 */
			if (s <= S_DEVICE)
				skip = s == S_INSTANCE ? "no_instance" : "no_device";
			else if (g.lost)
				skip = "device_lost";
			else if (s >= S_IMPORT)
				skip = "cb_failed";
		}
	}
	/* 收尾也可能卡住（驱动在等栅栏）：结果已经齐了，只再给 10 秒 */
	if (!atomic_flag_test_and_set(&finished)) {
		int r = atomic_load(&n_fail) ? 1 : 0;
		done_line();
		atomic_store(&deadline_ns, 0);
		alarm(10);
		signal(SIGALRM, SIG_DFL);
		if (opt_vmbuf)
			vmbuf_done();
		_exit(r); /* 不走驱动的析构：进程退出内核会收干净 */
	}
	pause(); /* 看门狗正在打收尾行 */
	return 2;
}
