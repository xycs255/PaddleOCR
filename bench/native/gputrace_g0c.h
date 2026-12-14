/*
 * gputrace_g0c.h - G0C 的场景与枚举（只被 gputrace_jni.c 包含；依赖那里的 G / E / g_rep / wl_fail / set_str / tok / nowns / fnv）。
 *
 *   - Vulkan 枚举（g0c_vk_enum）：在协调线程里、过滤器装上之前跑；只用实例级函数，建一个实例、不建设备；
 *     产出 vk.dev / vk.ext.* / vk.chk.* / vk.feat.* 行（排进 gt_q 行队列）。
 *   - GL 60+60 帧场景（gputrace_g0c_gl.h）与 Vulkan 60+60 帧场景（gputrace_g0c_vk.h），在被追踪的工作线程里跑。
 *
 * 安全：每个 API 有墙钟截止（GL 12 s / VK 15 s）；所有对象在场景结束时销毁；BO 活字节超过 192 MB 即停（mem_cap）；
 * 没有死循环着色器、没有 compute；每帧 22 次 draw、每帧 16 KB（每 10 帧 64 KB）字形上传，写死，保证可比。
 */
#ifndef GPUTRACE_G0C_H
#define GPUTRACE_G0C_H

#include "gputrace_spv.h"

#define G0C_W 1080
#define G0C_H 2376
#define G0C_LW 540
#define G0C_LH 1188
#define G0C_NFR 60 /* 每套帧数 */
#define G0C_GL_DEADLINE_NS 12000000000ULL
#define G0C_VK_DEADLINE_NS 15000000000ULL
#define G0C_ENUM_NS 3000000000ULL

static struct gt_g0c_rep g_g0c;
static uint64_t g0c_dl_gl = G0C_GL_DEADLINE_NS, g0c_dl_vk = G0C_VK_DEADLINE_NS;

/* ------------------------------------------------------------------ */
/* 小工具                                                                  */
/* ------------------------------------------------------------------ */
static uint32_t g0c_rng(uint32_t *s)
{
	uint32_t x = *s ? *s : 0x9e3779b9u;
	x ^= x << 13;
	x ^= x >> 17;
	x ^= x << 5;
	*s = x;
	return x;
}
static void g0c_fill(uint8_t *p, size_t n, uint32_t seed)
{
	uint32_t s = seed * 2654435761u + 12345u;
	size_t i;
	for (i = 0; i + 4 <= n; i += 4) {
		uint32_t v = g0c_rng(&s);
		memcpy(p + i, &v, 4);
	}
	for (; i < n; i++)
		p[i] = (uint8_t)g0c_rng(&s);
}
/* 状态栏像素 (10,10) 应为 (26,51,77,255) ±2 */
static int g0c_px_ok(const uint8_t *px)
{
	static const int want[4] = { 26, 51, 77, 255 };
	int k;
	for (k = 0; k < 4; k++) {
		int d = (int)px[k] - want[k];
		if (d < -2 || d > 2)
			return 0;
	}
	return 1;
}
static void g0c_bg(int i, float *c)
{
	static const float B[3][3] = { { 0.05f, 0.05f, 0.08f }, { 0.08f, 0.05f, 0.05f }, { 0.05f, 0.08f, 0.05f } };
	c[0] = B[i % 3][0];
	c[1] = B[i % 3][1];
	c[2] = B[i % 3][2];
	c[3] = 1.0f;
}
/* 文字批：600 字 x 4 顶点 x (x,y,u,v) 浮点 = 38400 字节；位置随帧号平移 */
#define G0C_NCH 600
#define G0C_TEXT_BYTES (G0C_NCH * 4 * 16)
static void g0c_text_verts(int i, float *v)
{
	int c;
	for (c = 0; c < G0C_NCH; c++) {
		float x = 20.0f + (float)(c % 40) * 26.0f + (float)(i % 20);
		float y = 660.0f + (float)(c / 40) * 28.0f;
		float u = (float)(c % 32) * (1.0f / 32.0f), w = 1.0f / 32.0f;
		float t = (float)((c / 32) % 32) * (1.0f / 32.0f);
		float *q = v + c * 16;
		q[0] = x;
		q[1] = y;
		q[2] = u;
		q[3] = t;
		q[4] = x + 22.0f;
		q[5] = y;
		q[6] = u + w;
		q[7] = t;
		q[8] = x;
		q[9] = y + 24.0f;
		q[10] = u;
		q[11] = t + w;
		q[12] = x + 22.0f;
		q[13] = y + 24.0f;
		q[14] = u + w;
		q[15] = t + w;
	}
}
static void g0c_text_idx(uint16_t *ix)
{
	int c;
	for (c = 0; c < G0C_NCH; c++) {
		uint16_t b = (uint16_t)(c * 4);
		ix[c * 6 + 0] = b;
		ix[c * 6 + 1] = (uint16_t)(b + 1);
		ix[c * 6 + 2] = (uint16_t)(b + 2);
		ix[c * 6 + 3] = (uint16_t)(b + 2);
		ix[c * 6 + 4] = (uint16_t)(b + 1);
		ix[c * 6 + 5] = (uint16_t)(b + 3);
	}
}

/* 22 次 draw 的静态描述（GL / VK 共用）：kind 0 = tex 方块，1 = sdf 圆角矩形
 * 主通道 19 次（不含文字批 1 次，文字批单独画）：照片 1 + 图标 7 + sdf 卡片 6 + 遮罩 3 + 层合成 1 + 状态栏 1 = 19，加文字批 = 20，加 layer 通道 2 个 sdf = 22 */
enum { GQ_PHOTO = 0, GQ_ATLAS, GQ_WHITE, GQ_LAYER };
struct g0c_qd {
	int kind, img;
	float r[4], tint[4], uv[4], rad;
};
static int g0c_layer_draws(int i, struct g0c_qd *q)
{
	int k;
	for (k = 0; k < 2; k++) {
		q[k].kind = 1;
		q[k].img = GQ_WHITE;
		q[k].r[0] = 30.0f + 20.0f * (float)k;
		q[k].r[1] = 60.0f + 120.0f * (float)k;
		q[k].r[2] = 480.0f;
		q[k].r[3] = 140.0f;
		q[k].tint[0] = q[k].tint[1] = q[k].tint[2] = 0.0f;
		q[k].tint[3] = k ? 0.2f : 0.35f;
		q[k].uv[0] = q[k].uv[1] = 0.0f;
		q[k].uv[2] = q[k].uv[3] = 1.0f;
		q[k].rad = 20.0f;
	}
	(void)i;
	return 2;
}
/* 文字批之前的 14 个（照片 + 7 图标 + 6 卡片），文字批之后的 5 个（3 遮罩 + 层合成 + 状态栏）。part 0 = 前，1 = 后 */
static int g0c_main_draws(int i, int part, struct g0c_qd *q)
{
	int n = 0, k;
	if (part == 0) {
		q[n].kind = 0;
		q[n].img = GQ_PHOTO;
		q[n].r[0] = 0;
		q[n].r[1] = 96;
		q[n].r[2] = 1080;
		q[n].r[3] = 540;
		q[n].tint[0] = q[n].tint[1] = q[n].tint[2] = q[n].tint[3] = 1.0f;
		q[n].uv[0] = q[n].uv[1] = 0.0f;
		q[n].uv[2] = q[n].uv[3] = 1.0f;
		n++;
		for (k = 0; k < 7; k++) {
			q[n].kind = 0;
			q[n].img = GQ_ATLAS;
			q[n].r[0] = 40.0f + 140.0f * (float)k;
			q[n].r[1] = 660.0f;
			q[n].r[2] = q[n].r[3] = 120.0f;
			q[n].tint[0] = q[n].tint[1] = q[n].tint[2] = 1.0f;
			q[n].tint[3] = 1.0f - 0.05f * (float)k;
			q[n].uv[0] = (float)(k * 256) / 2048.0f;
			q[n].uv[1] = 0.0f;
			q[n].uv[2] = q[n].uv[3] = 0.125f;
			n++;
		}
		for (k = 0; k < 6; k++) {
			q[n].kind = 1;
			q[n].img = GQ_WHITE;
			q[n].r[0] = 40.0f;
			q[n].r[1] = 820.0f + 190.0f * (float)k;
			q[n].r[2] = 1000.0f;
			q[n].r[3] = 180.0f;
			q[n].tint[0] = 0.20f + 0.02f * (float)((i + k) % 5);
			q[n].tint[1] = 0.30f + 0.01f * (float)k;
			q[n].tint[2] = 0.45f;
			q[n].tint[3] = 0.92f;
			q[n].uv[0] = q[n].uv[1] = 0.0f;
			q[n].uv[2] = q[n].uv[3] = 1.0f;
			q[n].rad = 24.0f;
			n++;
		}
	} else {
		static const float MA[3] = { 0.12f, 0.2f, 0.3f };
		for (k = 0; k < 3; k++) {
			q[n].kind = 0;
			q[n].img = GQ_WHITE;
			q[n].r[0] = 0;
			q[n].r[1] = 0;
			q[n].r[2] = 1080;
			q[n].r[3] = 2376;
			q[n].tint[0] = 0.5f;
			q[n].tint[1] = 0.5f;
			q[n].tint[2] = 0.6f;
			q[n].tint[3] = MA[k];
			q[n].uv[0] = q[n].uv[1] = 0.0f;
			q[n].uv[2] = q[n].uv[3] = 8.0f / 2048.0f;
			n++;
		}
		q[n].kind = 0;
		q[n].img = GQ_LAYER;
		q[n].r[0] = 0;
		q[n].r[1] = 0;
		q[n].r[2] = 1080;
		q[n].r[3] = 2376;
		q[n].tint[0] = q[n].tint[1] = q[n].tint[2] = 1.0f;
		q[n].tint[3] = 0.6f;
		q[n].uv[0] = q[n].uv[1] = 0.0f;
		q[n].uv[2] = q[n].uv[3] = 1.0f;
		n++;
		q[n].kind = 0;
		q[n].img = GQ_WHITE;
		q[n].r[0] = 0;
		q[n].r[1] = 0;
		q[n].r[2] = 1080;
		q[n].r[3] = 96;
		q[n].tint[0] = 0.10f;
		q[n].tint[1] = 0.20f;
		q[n].tint[2] = 0.30f;
		q[n].tint[3] = 1.0f;
		q[n].uv[0] = q[n].uv[1] = 0.0f;
		q[n].uv[2] = q[n].uv[3] = 8.0f / 2048.0f;
		n++;
	}
	return n;
}
#define G0C_DRAWS_PER_FRAME 22 /* 2 + 14 + 1 + 5 */

static int g0c_poll_fd(int fd, int ms)
{
	struct pollfd pf;
	int r;
	if (fd < 0)
		return 1;
	pf.fd = fd;
	pf.events = POLLIN;
	pf.revents = 0;
	r = poll(&pf, 1, ms);
	return r == 1 ? 1 : 0;
}

static uint32_t g0c_rss_hwm_mb(void)
{
	char b[2048];
	int fd = open("/proc/self/status", O_RDONLY);
	ssize_t n;
	const char *p;
	if (fd < 0)
		return 0;
	n = read(fd, b, sizeof(b) - 1);
	close(fd);
	if (n <= 0)
		return 0;
	b[n] = 0;
	p = strstr(b, "VmHWM:");
	return p ? (uint32_t)(strtoul(p + 6, NULL, 10) / 1024) : 0;
}

/* ------------------------------------------------------------------ */
/* Vulkan 加载（和 G0B 的 V 表分开；全部走 vkGetInstanceProcAddr / vkGetDeviceProcAddr）                       */
/* ------------------------------------------------------------------ */
#define KG_LIST(X) X(vkEnumerateInstanceVersion) X(vkEnumerateInstanceExtensionProperties) X(vkEnumerateInstanceLayerProperties) X(vkCreateInstance)
#define KI_LIST(X) \
	X(vkDestroyInstance) X(vkEnumeratePhysicalDevices) X(vkGetPhysicalDeviceProperties) X(vkGetPhysicalDeviceQueueFamilyProperties) \
	X(vkGetPhysicalDeviceMemoryProperties) X(vkGetPhysicalDeviceFormatProperties) X(vkGetPhysicalDeviceFeatures) X(vkCreateDevice) X(vkGetDeviceProcAddr) \
	X(vkEnumerateDeviceExtensionProperties)
#define KI11_LIST(X) \
	X(vkGetPhysicalDeviceProperties2) X(vkGetPhysicalDeviceFeatures2) X(vkGetPhysicalDeviceFormatProperties2) X(vkGetPhysicalDeviceImageFormatProperties2) \
	X(vkGetPhysicalDeviceExternalBufferProperties) X(vkGetPhysicalDeviceExternalSemaphoreProperties) X(vkGetPhysicalDeviceExternalFenceProperties)
#define KD_LIST(X) \
	X(vkDestroyDevice) X(vkGetDeviceQueue) X(vkCreateImage) X(vkDestroyImage) X(vkGetImageMemoryRequirements) X(vkAllocateMemory) X(vkFreeMemory) \
	X(vkBindImageMemory) X(vkCreateBuffer) X(vkDestroyBuffer) X(vkGetBufferMemoryRequirements) X(vkBindBufferMemory) X(vkMapMemory) X(vkUnmapMemory) \
	X(vkCreateImageView) X(vkDestroyImageView) X(vkCreateSampler) X(vkDestroySampler) X(vkCreateRenderPass) X(vkDestroyRenderPass) X(vkCreateFramebuffer) \
	X(vkDestroyFramebuffer) X(vkCreateShaderModule) X(vkDestroyShaderModule) X(vkCreatePipelineLayout) X(vkDestroyPipelineLayout) \
	X(vkCreateGraphicsPipelines) X(vkDestroyPipeline) X(vkCreateDescriptorSetLayout) X(vkDestroyDescriptorSetLayout) X(vkCreateDescriptorPool) \
	X(vkDestroyDescriptorPool) X(vkAllocateDescriptorSets) X(vkUpdateDescriptorSets) X(vkCreateCommandPool) X(vkDestroyCommandPool) \
	X(vkAllocateCommandBuffers) X(vkBeginCommandBuffer) X(vkEndCommandBuffer) X(vkResetCommandBuffer) X(vkCmdPipelineBarrier) X(vkCmdBeginRenderPass) \
	X(vkCmdEndRenderPass) X(vkCmdBindPipeline) X(vkCmdBindDescriptorSets) X(vkCmdBindVertexBuffers) X(vkCmdBindIndexBuffer) X(vkCmdPushConstants) \
	X(vkCmdSetViewport) X(vkCmdSetScissor) X(vkCmdDraw) X(vkCmdDrawIndexed) X(vkCmdCopyBufferToImage) X(vkCmdCopyImage) X(vkCmdCopyImageToBuffer) \
	X(vkCmdClearColorImage) X(vkQueueSubmit) X(vkQueueWaitIdle) X(vkDeviceWaitIdle) X(vkCreateFence) X(vkDestroyFence) X(vkWaitForFences) \
	X(vkResetFences) X(vkCreateSemaphore) X(vkDestroySemaphore)
#define KDECL_(n) PFN_##n n;

static struct {
	KG_LIST(KDECL_)
	KI_LIST(KDECL_)
	KI11_LIST(KDECL_)
	KD_LIST(KDECL_)
	PFN_vkGetSemaphoreFdKHR vkGetSemaphoreFdKHR;
	PFN_vkGetAndroidHardwareBufferPropertiesANDROID vkGetAndroidHardwareBufferPropertiesANDROID;
	PFN_vkGetMemoryAndroidHardwareBufferANDROID vkGetMemoryAndroidHardwareBufferANDROID;
	VkInstance inst;
	VkPhysicalDevice pd;
	VkDevice dev;
	VkQueue q;
	uint32_t qf, inst_ver, dev_api;
	VkPhysicalDeviceMemoryProperties mp;
	int ready;           /* 枚举成功、可建设备 */
	int e_ahb, e_dma, e_memfd, e_semfd, e_fencefd, e_foreign, e_extmem, e_extsem, e_extfence, e_bind2, e_memreq2, e_ded, e_ycbcr, e_maint1; /* 设备扩展是否存在 */
	char name[56];
	char devext[96];
	char vkapi[16];
	char err[32];
} K;

static VkExtensionProperties g0c_dext[512], g0c_iext[128];
static uint32_t g0c_dext_n, g0c_iext_n;
static int g0c_incomplete; /* bit0 = 实例扩展清单不完整，bit1 = 设备扩展清单不完整 */

static int g0c_has(const VkExtensionProperties *a, uint32_t n, const char *name)
{
	uint32_t i;
	for (i = 0; i < n; i++)
		if (strcmp(a[i].extensionName, name) == 0)
			return 1;
	return 0;
}
static int g0c_cmp_name(const void *x, const void *y)
{
	return strcmp(*(const char *const *)x, *(const char *const *)y);
}

static uint64_t g0c_fnv64(uint64_t h, const char *s, size_t n)
{
	size_t i;
	for (i = 0; i < n; i++)
		h = (h ^ (uint8_t)s[i]) * 1099511628211ULL;
	return h;
}

/* 把排序后的名字装进若干行：每行 l=a,b,c 总长 <= 185 字节；最多 maxlines 行；返回丢掉的名字数 */
static uint32_t g0c_name_lines(const char *idfmt, const char **names, uint32_t n, int maxlines, int prio)
{
	char line[200], id[40];
	size_t l = 0;
	uint32_t i = 0, dropped = 0;
	int ln = 0;
	line[0] = 0;
	for (i = 0; i < n; i++) {
		size_t nl = strlen(names[i]);
		if (l && l + 1 + nl > 185) {
			if (ln < maxlines) {
				snprintf(id, sizeof(id), idfmt, ln + 1);
				gt_q(prio, "INFO", id, "l=%s", line);
			}
			ln++;
			l = 0;
			line[0] = 0;
		}
		if (ln >= maxlines) {
			dropped++;
			continue;
		}
		if (nl > 185)
			nl = 185;
		if (l)
			line[l++] = ',';
		memcpy(line + l, names[i], nl);
		l += nl;
		line[l] = 0;
	}
	if (l && ln < maxlines) {
		snprintf(id, sizeof(id), idfmt, ln + 1);
		gt_q(prio, "INFO", id, "l=%s", line);
	}
	return dropped;
}

static const char *g0c_vk_typename(int t)
{
	switch (t) {
	case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "integrated";
	case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return "discrete";
	case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return "virtual";
	case VK_PHYSICAL_DEVICE_TYPE_CPU: return "cpu";
	default: return "other";
	}
}
static void g0c_fmt_ver(char *out, size_t cap, uint32_t v)
{
	snprintf(out, cap, "%u.%u.%u", VK_API_VERSION_MAJOR(v), VK_API_VERSION_MINOR(v), VK_API_VERSION_PATCH(v));
}

#define KLOAD_G_(n) K.n = (PFN_##n)G.vkGetInstanceProcAddr(VK_NULL_HANDLE, #n);
#define KLOAD_I_(n) \
	K.n = (PFN_##n)G.vkGetInstanceProcAddr(K.inst, #n); \
	if (!K.n) \
		kmiss = #n;
#define KLOAD_I11_(n) K.n = (PFN_##n)G.vkGetInstanceProcAddr(K.inst, #n);
#define KLOAD_D_(n) \
	K.n = (PFN_##n)K.vkGetDeviceProcAddr(K.dev, #n); \
	if (!K.n) \
		kmiss = #n;

static void g0c_vk_fail(const char *stage, int r)
{
	gt_q(0, "FAIL", "vk.dev", "stage=%s vkresult=%d", stage, r);
	set_str(K.err, sizeof(K.err), stage);
}

static void g0c_ext_pair(char *out, size_t cap, uint32_t f, int e_bit, int i_bit, int d_bit)
{
	size_t l = 0;
	if (f & (uint32_t)e_bit)
		l += (size_t)snprintf(out + l, cap - l, "E");
	if (f & (uint32_t)i_bit)
		l += (size_t)snprintf(out + l, cap - l, "I");
	if (d_bit && (f & (uint32_t)d_bit))
		l += (size_t)snprintf(out + l, cap - l, "d");
	if (!l)
		snprintf(out, cap, "-");
}

/* 查某个外部句柄类型下 RGBA8 图像的外部内存特性；返回 features 或 0（不支持） */
static uint32_t g0c_q_extmem_img(VkExternalMemoryHandleTypeFlagBits ht, VkImageTiling tiling)
{
	VkPhysicalDeviceImageDrmFormatModifierInfoEXT mi;
	VkPhysicalDeviceExternalImageFormatInfo ei;
	VkPhysicalDeviceImageFormatInfo2 fi;
	VkExternalImageFormatProperties eo;
	VkImageFormatProperties2 fo;
	VkResult r;
	memset(&ei, 0, sizeof(ei));
	ei.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO;
	ei.handleType = ht;
	memset(&fi, 0, sizeof(fi));
	fi.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2;
	fi.pNext = &ei;
	if (tiling == VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT) { /* 带修饰符的平铺：用 LINEAR 修饰符（0）、独占共享模式查 */
		memset(&mi, 0, sizeof(mi));
		mi.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT;
		mi.drmFormatModifier = 0;
		mi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
		ei.pNext = &mi;
	}
	fi.format = VK_FORMAT_R8G8B8A8_UNORM;
	fi.type = VK_IMAGE_TYPE_2D;
	fi.tiling = tiling;
	fi.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
	memset(&eo, 0, sizeof(eo));
	eo.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES;
	memset(&fo, 0, sizeof(fo));
	fo.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2;
	fo.pNext = &eo;
	r = K.vkGetPhysicalDeviceImageFormatProperties2(K.pd, &fi, &fo);
	if (r != VK_SUCCESS)
		return 0;
	return eo.externalMemoryProperties.externalMemoryFeatures;
}
static uint32_t g0c_q_extmem_buf(VkExternalMemoryHandleTypeFlagBits ht)
{
	VkPhysicalDeviceExternalBufferInfo bi;
	VkExternalBufferProperties bo;
	memset(&bi, 0, sizeof(bi));
	bi.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_BUFFER_INFO;
	bi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
	bi.handleType = ht;
	memset(&bo, 0, sizeof(bo));
	bo.sType = VK_STRUCTURE_TYPE_EXTERNAL_BUFFER_PROPERTIES;
	K.vkGetPhysicalDeviceExternalBufferProperties(K.pd, &bi, &bo);
	return bo.externalMemoryProperties.externalMemoryFeatures;
}

static void g0c_vk_feats(const VkPhysicalDeviceProperties *pp, int have_drm)
{
	char b1[40], b2[40], b3[40], b4[40], b5[40], b6[40];
	VkPhysicalDeviceFeatures2 f2;
	VkPhysicalDeviceVulkan11Features f11;
	VkPhysicalDeviceVulkan12Features f12;
	VkPhysicalDeviceVulkan13Features f13;
	VkPhysicalDeviceRobustness2FeaturesEXT rb2;
	VkPhysicalDeviceMaintenance3Properties m3;
	VkPhysicalDeviceProperties2 p2;
	const VkPhysicalDeviceLimits *L = &pp->limits;
	uint32_t nq = 0, i, tsbits = 0;
	VkQueueFamilyProperties qp[8];
	int has12 = K.dev_api >= VK_API_VERSION_1_2, has13 = K.dev_api >= VK_API_VERSION_1_3;
	const char *tl = "na", *yc = "na", *s2 = "na", *dr = "na", *ba = "na", *di = "na", *m4 = "na", *r2 = "na";
	char srcs[24] = "";
	VkFormatProperties fp;
	memset(&f11, 0, sizeof(f11));
	memset(&f12, 0, sizeof(f12));
	memset(&f13, 0, sizeof(f13));
	memset(&rb2, 0, sizeof(rb2));
	f11.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES;
	f12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
	f13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
	rb2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
	memset(&f2, 0, sizeof(f2));
	f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
	{
		void **tail = &f2.pNext;
		if (has12) {
			*tail = &f11;
			tail = &f11.pNext;
			*tail = &f12;
			tail = &f12.pNext;
		}
		if (has13) {
			*tail = &f13;
			tail = &f13.pNext;
		}
		if (g0c_has(g0c_dext, g0c_dext_n, "VK_EXT_robustness2")) {
			*tail = &rb2;
			tail = &rb2.pNext;
		}
	}
	K.vkGetPhysicalDeviceFeatures2(K.pd, &f2);
	if (has12) {
		tl = f12.timelineSemaphore ? "1" : "0";
		yc = f11.samplerYcbcrConversion ? "1" : "0";
		ba = f12.bufferDeviceAddress ? "1" : "0";
		di = f12.descriptorIndexing ? "1" : "0";
		snprintf(srcs, sizeof(srcs), "vk12");
	}
	if (has13) {
		s2 = f13.synchronization2 ? "1" : "0";
		dr = f13.dynamicRendering ? "1" : "0";
		m4 = f13.maintenance4 ? "1" : "0";
		snprintf(srcs, sizeof(srcs), "vk12:vk13");
	}
	if (g0c_has(g0c_dext, g0c_dext_n, "VK_EXT_robustness2"))
		r2 = (rb2.robustBufferAccess2 || rb2.robustImageAccess2 || rb2.nullDescriptor) ? "1" : "0";
	g0c_fmt_ver(b1, sizeof(b1), K.dev_api);
	gt_q(1, "INFO", "vk.feat.core", "api=%s timeline_sem=%s sampler_ycbcr=%s sync2=%s dyn_render=%s buffer_addr=%s desc_idx=%s maint4=%s shader_int64=%d sparse_binding=%d robust2=%s src=%s", b1, tl, yc, s2, dr,
	     ba, di, m4, (int)f2.features.shaderInt64, (int)f2.features.sparseBinding, r2, srcs[0] ? srcs : "na");
	K.vkGetPhysicalDeviceQueueFamilyProperties(K.pd, &nq, NULL);
	if (nq > 8)
		nq = 8;
	K.vkGetPhysicalDeviceQueueFamilyProperties(K.pd, &nq, qp);
	if (nq && K.qf < nq)
		tsbits = qp[K.qf].timestampValidBits;
	memset(&m3, 0, sizeof(m3));
	m3.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES;
	memset(&p2, 0, sizeof(p2));
	p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
	p2.pNext = &m3;
	K.vkGetPhysicalDeviceProperties2(K.pd, &p2);
	snprintf(b2, sizeof(b2), "%.1f", (double)L->timestampPeriod);
	snprintf(b3, sizeof(b3), "%llu", (unsigned long long)(m3.maxMemoryAllocationSize >> 20));
	gt_q(1, "INFO", "vk.feat.limits",
	     "max_alloc_count=%u buf_img_gran=%llu nc_atom=%llu min_map_align=%zu max_img_2d=%u max_push=%u max_bound_sets=%u max_color_att=%u ts_period_ns=%s ts_valid_bits=%u max_mem_alloc_mb=%s",
	     L->maxMemoryAllocationCount, (unsigned long long)L->bufferImageGranularity, (unsigned long long)L->nonCoherentAtomSize, L->minMemoryMapAlignment, L->maxImageDimension2D,
	     L->maxPushConstantsSize, L->maxBoundDescriptorSets, L->maxColorAttachments, b2, tsbits, m3.maxMemoryAllocationSize ? b3 : "na");
	/* 外部内存 / 信号量 / 栅栏 */
	{
		static const struct {
			const char *n;
			VkExternalMemoryHandleTypeFlagBits h;
		} HT[5] = { { "opaque_fd", VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT },
			    { "dma_buf", VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT },
			    { "ahb", VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID },
			    { "host_ptr", VK_EXTERNAL_MEMORY_HANDLE_TYPE_HOST_ALLOCATION_BIT_EXT },
			    { "host_foreign", VK_EXTERNAL_MEMORY_HANDLE_TYPE_HOST_MAPPED_FOREIGN_MEMORY_BIT_EXT } };
		static const struct {
			const char *id, *tag;
			VkImageTiling t;
		} TL[3] = { { "vk.feat.extmem.img", "optimal", VK_IMAGE_TILING_OPTIMAL },
			    { "vk.feat.extmem.img.lin", "linear", VK_IMAGE_TILING_LINEAR },
			    { "vk.feat.extmem.img.drm", "drm_mod_linear", VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT } };
		char s[5][8];
		int k, tl;
		/* dma_buf / ahb 导入只在 OPTIMAL 下查会漏掉 LINEAR 或带修饰符平铺能用的情况：三种平铺各查一遍 */
		for (tl = 0; tl < 3; tl++) {
			if (tl == 2 && !have_drm) {
				gt_q(1, "INFO", TL[tl].id, "tiling=%s na=no_drm_modifier_ext", TL[tl].tag);
				continue;
			}
			for (k = 0; k < 5; k++)
				g0c_ext_pair(s[k], sizeof(s[k]), g0c_q_extmem_img(HT[k].h, TL[tl].t), VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT, VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT,
					     VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT);
			gt_q(1, "INFO", TL[tl].id, "tiling=%s opaque_fd=%s dma_buf=%s ahb=%s host_ptr=%s host_foreign=%s fmt=rgba8_color_sampled", TL[tl].tag, s[0], s[1], s[2], s[3], s[4]);
		}
		for (k = 0; k < 5; k++)
			g0c_ext_pair(s[k], sizeof(s[k]), g0c_q_extmem_buf(HT[k].h), VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT, VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT,
				     VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT);
		gt_q(1, "INFO", "vk.feat.extmem.buf", "opaque_fd=%s dma_buf=%s ahb=%s host_ptr=%s host_foreign=%s", s[0], s[1], s[2], s[3], s[4]);
	}
	{
		VkPhysicalDeviceExternalSemaphoreInfo si;
		VkExternalSemaphoreProperties so;
		VkPhysicalDeviceExternalFenceInfo fi;
		VkExternalFenceProperties fo;
		uint32_t f_sync, f_opq;
		memset(&si, 0, sizeof(si));
		si.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO;
		memset(&so, 0, sizeof(so));
		so.sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES;
		si.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
		K.vkGetPhysicalDeviceExternalSemaphoreProperties(K.pd, &si, &so);
		f_sync = so.externalSemaphoreFeatures;
		si.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT;
		memset(&so, 0, sizeof(so));
		so.sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES;
		K.vkGetPhysicalDeviceExternalSemaphoreProperties(K.pd, &si, &so);
		f_opq = so.externalSemaphoreFeatures;
		g0c_ext_pair(b1, sizeof(b1), f_sync, VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT, VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT, 0);
		g0c_ext_pair(b2, sizeof(b2), f_opq, VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT, VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT, 0);
		gt_q(1, "INFO", "vk.feat.extsem", "sync_fd=%s opaque_fd=%s", b1, b2);
		memset(&fi, 0, sizeof(fi));
		fi.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_FENCE_INFO;
		memset(&fo, 0, sizeof(fo));
		fo.sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES;
		fi.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
		K.vkGetPhysicalDeviceExternalFenceProperties(K.pd, &fi, &fo);
		f_sync = fo.externalFenceFeatures;
		fi.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_OPAQUE_FD_BIT;
		memset(&fo, 0, sizeof(fo));
		fo.sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES;
		K.vkGetPhysicalDeviceExternalFenceProperties(K.pd, &fi, &fo);
		f_opq = fo.externalFenceFeatures;
		g0c_ext_pair(b1, sizeof(b1), f_sync, VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT, VK_EXTERNAL_FENCE_FEATURE_IMPORTABLE_BIT, 0);
		g0c_ext_pair(b2, sizeof(b2), f_opq, VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT, VK_EXTERNAL_FENCE_FEATURE_IMPORTABLE_BIT, 0);
		gt_q(1, "INFO", "vk.feat.extfence", "sync_fd=%s opaque_fd=%s", b1, b2);
	}
	/* drm 修饰符 */
	if (have_drm) {
		VkDrmFormatModifierPropertiesListEXT dl;
		VkDrmFormatModifierPropertiesEXT mods[16];
		VkFormatProperties2 fp2;
		char mb[120];
		size_t l = 0;
		uint32_t k, nm;
		memset(&dl, 0, sizeof(dl));
		dl.sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT;
		memset(&fp2, 0, sizeof(fp2));
		fp2.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2;
		fp2.pNext = &dl;
		K.vkGetPhysicalDeviceFormatProperties2(K.pd, VK_FORMAT_R8G8B8A8_UNORM, &fp2);
		nm = dl.drmFormatModifierCount;
		if (nm > 16) {
			dl.drmFormatModifierCount = 16;
		}
		if (nm) {
			memset(mods, 0, sizeof(mods));
			dl.pDrmFormatModifierProperties = mods;
			K.vkGetPhysicalDeviceFormatProperties2(K.pd, VK_FORMAT_R8G8B8A8_UNORM, &fp2);
		}
		mb[0] = 0;
		for (k = 0; k < nm && k < 4 && k < dl.drmFormatModifierCount; k++)
			l += (size_t)snprintf(mb + l, sizeof(mb) - l, "%s0x%016llx:p%u", k ? "," : "", (unsigned long long)mods[k].drmFormatModifier, mods[k].drmFormatModifierPlaneCount);
		gt_q(1, "INFO", "vk.feat.drm", "modifier_ext=1 fmt=rgba8 n=%u mods=%s", nm, mb[0] ? mb : "-");
	} else {
		gt_q(1, "INFO", "vk.feat.drm", "modifier_ext=0 fmt=rgba8 n=0 mods=-");
	}
	/* 队列族 */
	{
		char qs[150];
		size_t l = 0;
		for (i = 0; i < nq && i < 4; i++) {
			char fl[8];
			size_t fn = 0;
			if (qp[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)
				fl[fn++] = 'G';
			if (qp[i].queueFlags & VK_QUEUE_COMPUTE_BIT)
				fl[fn++] = 'C';
			if (qp[i].queueFlags & VK_QUEUE_TRANSFER_BIT)
				fl[fn++] = 'T';
			if (qp[i].queueFlags & VK_QUEUE_SPARSE_BINDING_BIT)
				fl[fn++] = 'S';
			fl[fn] = 0;
			l += (size_t)snprintf(qs + l, sizeof(qs) - l, " qf%u=%s:%u:ts%u", i, fl, qp[i].queueCount, qp[i].timestampValidBits);
		}
		qs[l < sizeof(qs) ? l : sizeof(qs) - 1] = 0;
		gt_q(1, "INFO", "vk.feat.qf", "n=%u foreign_ext=%d%s", nq, K.e_foreign, qs);
	}
	/* 内存堆 / 类型 */
	{
		char hs[160];
		size_t l = 0;
		uint32_t h;
		for (h = 0; h < K.mp.memoryHeapCount && h < 4; h++)
			l += (size_t)snprintf(hs + l, sizeof(hs) - l, " h%u_mb=%llu h%u_f=%s", h, (unsigned long long)(K.mp.memoryHeaps[h].size >> 20), h,
					      (K.mp.memoryHeaps[h].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) ? "D" : "-");
		hs[l < sizeof(hs) ? l : sizeof(hs) - 1] = 0;
		gt_q(1, "INFO", "vk.feat.mem", "heaps=%u types=%u%s", K.mp.memoryHeapCount, K.mp.memoryTypeCount, hs);
		for (i = 0; i < K.mp.memoryTypeCount && i < 16; i++) {
			char id[32], f[12];
			size_t fn = 0;
			VkMemoryPropertyFlags pf = K.mp.memoryTypes[i].propertyFlags;
			if (pf & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
				f[fn++] = 'D';
			if (pf & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)
				f[fn++] = 'H';
			if (pf & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)
				f[fn++] = 'C';
			if (pf & VK_MEMORY_PROPERTY_HOST_CACHED_BIT)
				f[fn++] = 'c';
			if (pf & VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT)
				f[fn++] = 'L';
			if (pf & VK_MEMORY_PROPERTY_PROTECTED_BIT)
				f[fn++] = 'P';
			if (!fn)
				f[fn++] = '-';
			f[fn] = 0;
			snprintf(id, sizeof(id), "vk.feat.mem.t.%02u", i + 1);
			gt_q(2, "INFO", id, "heap=%u f=%s", K.mp.memoryTypes[i].heapIndex, f);
		}
	}
	K.vkGetPhysicalDeviceFormatProperties(K.pd, VK_FORMAT_R8G8B8A8_UNORM, &fp);
	snprintf(b4, sizeof(b4), "0x%08x", fp.optimalTilingFeatures);
	K.vkGetPhysicalDeviceFormatProperties(K.pd, VK_FORMAT_B8G8R8A8_UNORM, &fp);
	snprintf(b5, sizeof(b5), "0x%08x", fp.optimalTilingFeatures);
	K.vkGetPhysicalDeviceFormatProperties(K.pd, VK_FORMAT_R8_UNORM, &fp);
	snprintf(b6, sizeof(b6), "0x%08x", fp.optimalTilingFeatures);
	gt_q(1, "INFO", "vk.feat.fmt", "rgba8_opt=%s bgra8_opt=%s r8_opt=%s", b4, b5, b6);
}

/* E0 / 额外 / 实例清单 */
static const char *const G0C_E0[8] = { "VK_ANDROID_external_memory_android_hardware_buffer", "VK_EXT_external_memory_dma_buf", "VK_KHR_external_memory_fd", "VK_EXT_queue_family_foreign",
				       "VK_EXT_image_drm_format_modifier", "VK_EXT_external_memory_host", "VK_KHR_timeline_semaphore", "VK_KHR_external_semaphore_fd" };
static const char *const G0C_X[18] = { "VK_KHR_external_fence_fd", "VK_KHR_external_memory", "VK_KHR_external_semaphore", "VK_KHR_external_fence", "VK_KHR_dedicated_allocation",
				       "VK_KHR_get_memory_requirements2", "VK_KHR_bind_memory2", "VK_KHR_sampler_ycbcr_conversion", "VK_KHR_synchronization2", "VK_KHR_maintenance1",
				       "VK_KHR_maintenance2", "VK_KHR_maintenance3", "VK_KHR_create_renderpass2", "VK_KHR_dynamic_rendering", "VK_KHR_image_format_list",
				       "VK_KHR_driver_properties", "VK_EXT_global_priority", "VK_EXT_physical_device_drm" };
static const char *const G0C_I[6] = { "VK_KHR_get_physical_device_properties2", "VK_KHR_external_memory_capabilities", "VK_KHR_external_semaphore_capabilities",
				      "VK_KHR_external_fence_capabilities", "VK_KHR_surface", "VK_KHR_android_surface" };

static void g0c_vk_close_instance(void)
{
	if (K.inst && K.vkDestroyInstance)
		K.vkDestroyInstance(K.inst, NULL);
	K.inst = VK_NULL_HANDLE;
	K.pd = VK_NULL_HANDLE;
	K.ready = 0;
}

/* 枚举：成功后 K.inst / K.pd 保留（给场景用）；失败时全部清掉。flags：keep = 是否保留实例 */
static void g0c_vk_enum(int keep)
{
	VkApplicationInfo ai;
	VkInstanceCreateInfo ici;
	VkResult r;
	VkPhysicalDevice pds[8];
	VkPhysicalDeviceProperties pp;
	VkQueueFamilyProperties qp[16];
	uint32_t n = 0, i, nlay = 0, ver = VK_API_VERSION_1_0;
	const char *kmiss = NULL;
	const char *inm[128], *dnm[512];
	uint64_t h = 1469598103934665603ULL;
	char b1[24], b2[24], missb[130], hs[24];
	int present = 0, k, have_drm;
	size_t ml = 0;
	memset(&K.inst, 0, sizeof(K.inst));
	K.ready = 0;
	K.err[0] = 0;
	if (!G.have_vk) {
		g0c_vk_fail("dlopen", 0);
		return;
	}
	{
		KG_LIST(KLOAD_G_)
	}
	if (!K.vkEnumerateInstanceExtensionProperties || !K.vkCreateInstance) {
		g0c_vk_fail("dlopen", 0);
		return;
	}
	if (K.vkEnumerateInstanceVersion)
		K.vkEnumerateInstanceVersion(&ver);
	K.inst_ver = ver;
	if (K.vkEnumerateInstanceLayerProperties && K.vkEnumerateInstanceLayerProperties(&nlay, NULL) != VK_SUCCESS)
		nlay = 0;
	/* 先问个数再取（两次调用）；个数超过缓冲就只取缓冲能放的并记 incomplete=1，不让截断的清单看起来是完整的 */
	g0c_incomplete = 0;
	g0c_iext_n = 0;
	r = K.vkEnumerateInstanceExtensionProperties(NULL, &g0c_iext_n, NULL);
	if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
		g0c_vk_fail("enumext", (int)r);
		return;
	}
	if (g0c_iext_n > 128) {
		g0c_iext_n = 128;
		g0c_incomplete |= 1;
	}
	r = K.vkEnumerateInstanceExtensionProperties(NULL, &g0c_iext_n, g0c_iext);
	if (r == VK_INCOMPLETE)
		g0c_incomplete |= 1;
	if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
		g0c_vk_fail("enumext", (int)r);
		return;
	}
	memset(&ai, 0, sizeof(ai));
	ai.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
	ai.pApplicationName = "vmbench-g0c";
	ai.apiVersion = ver >= VK_API_VERSION_1_3 ? VK_API_VERSION_1_3 : (ver >= VK_API_VERSION_1_1 ? ver : VK_API_VERSION_1_0);
	memset(&ici, 0, sizeof(ici));
	ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
	ici.pApplicationInfo = &ai;
	r = K.vkCreateInstance(&ici, NULL, &K.inst);
	if (r != VK_SUCCESS) {
		K.inst = VK_NULL_HANDLE;
		g0c_vk_fail("createinst", (int)r);
		return;
	}
	{
		KI_LIST(KLOAD_I_)
	}
	if (kmiss) {
		g0c_vk_fail("dlopen", 0);
		set_str(K.err, sizeof(K.err), kmiss);
		g0c_vk_close_instance();
		return;
	}
	{
		KI11_LIST(KLOAD_I11_)
	}
	r = K.vkEnumeratePhysicalDevices(K.inst, &n, NULL);
	if (r != VK_SUCCESS || n == 0) {
		g0c_vk_fail("enumpd", (int)r);
		g0c_vk_close_instance();
		return;
	}
	if (n > 8)
		n = 8;
	r = K.vkEnumeratePhysicalDevices(K.inst, &n, pds);
	if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
		g0c_vk_fail("enumpd", (int)r);
		g0c_vk_close_instance();
		return;
	}
	/* 选第一个带图形队列的物理设备 */
	K.pd = VK_NULL_HANDLE;
	for (i = 0; i < n && !K.pd; i++) {
		uint32_t c = 16, j;
		K.vkGetPhysicalDeviceQueueFamilyProperties(pds[i], &c, qp);
		for (j = 0; j < c; j++)
			if (qp[j].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
				K.pd = pds[i];
				K.qf = j;
				break;
			}
	}
	if (!K.pd) {
		g0c_vk_fail("nogfx", 0);
		g0c_vk_close_instance();
		return;
	}
	K.vkGetPhysicalDeviceProperties(K.pd, &pp);
	K.dev_api = pp.apiVersion;
	K.vkGetPhysicalDeviceMemoryProperties(K.pd, &K.mp);
	g0c_dext_n = 0;
	r = K.vkEnumerateDeviceExtensionProperties(K.pd, NULL, &g0c_dext_n, NULL);
	if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
		g0c_vk_fail("enumext", (int)r);
		g0c_vk_close_instance();
		return;
	}
	if (g0c_dext_n > 512) {
		g0c_dext_n = 512;
		g0c_incomplete |= 2;
	}
	r = K.vkEnumerateDeviceExtensionProperties(K.pd, NULL, &g0c_dext_n, g0c_dext);
	if (r == VK_INCOMPLETE)
		g0c_incomplete |= 2;
	if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
		g0c_vk_fail("enumext", (int)r);
		g0c_vk_close_instance();
		return;
	}
	tok(K.name, sizeof(K.name), pp.deviceName);
	g0c_fmt_ver(K.vkapi, sizeof(K.vkapi), pp.apiVersion);
	g0c_fmt_ver(b1, sizeof(b1), ver);
	snprintf(b2, sizeof(b2), "%u", nlay);
	gt_q(0, "PASS", "vk.dev", "inst=%s api=%s dev=%s drv=0x%x vendor=0x%x devid=0x%x type=%s ndev=%u layers=%s inst_ext_n=%u dev_ext_n=%u", b1, K.vkapi, K.name, pp.driverVersion, pp.vendorID,
	     pp.deviceID, g0c_vk_typename((int)pp.deviceType), n, b2, g0c_iext_n, g0c_dext_n);
	/* 设备扩展存在位（场景用） */
	K.e_ahb = g0c_has(g0c_dext, g0c_dext_n, "VK_ANDROID_external_memory_android_hardware_buffer");
	K.e_dma = g0c_has(g0c_dext, g0c_dext_n, "VK_EXT_external_memory_dma_buf");
	K.e_memfd = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_external_memory_fd");
	K.e_semfd = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_external_semaphore_fd");
	K.e_fencefd = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_external_fence_fd");
	K.e_foreign = g0c_has(g0c_dext, g0c_dext_n, "VK_EXT_queue_family_foreign");
	K.e_extmem = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_external_memory");
	K.e_extsem = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_external_semaphore");
	K.e_extfence = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_external_fence");
	K.e_bind2 = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_bind_memory2");
	K.e_memreq2 = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_get_memory_requirements2");
	K.e_ded = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_dedicated_allocation");
	K.e_ycbcr = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_sampler_ycbcr_conversion");
	K.e_maint1 = g0c_has(g0c_dext, g0c_dext_n, "VK_KHR_maintenance1");
	/* 排序后的名字 + 哈希 */
	for (i = 0; i < g0c_iext_n; i++)
		inm[i] = g0c_iext[i].extensionName;
	for (i = 0; i < g0c_dext_n; i++)
		dnm[i] = g0c_dext[i].extensionName;
	qsort(inm, g0c_iext_n, sizeof(inm[0]), g0c_cmp_name);
	qsort(dnm, g0c_dext_n, sizeof(dnm[0]), g0c_cmp_name);
	for (i = 0; i < g0c_dext_n; i++) {
		h = g0c_fnv64(h, dnm[i], strlen(dnm[i]));
		h = g0c_fnv64(h, "\n", 1);
	}
	snprintf(hs, sizeof(hs), "%012llx", (unsigned long long)(h & 0xffffffffffffULL));
	gt_q(1, "INFO", "vk.ext.n", "dev_n=%u inst_n=%u h=%s incomplete=%d", g0c_dext_n, g0c_iext_n, hs, g0c_incomplete);
	g0c_name_lines("vk.inst.ext.%02d", inm, g0c_iext_n, 6, 3);
	{
		uint32_t dr = g0c_name_lines("vk.ext.%02d", dnm, g0c_dext_n, 40, 3);
		if (dr)
			gt_q(3, "INFO", "vk.ext.trunc", "dropped=%u", dr);
	}
	/* E0 清单 */
	missb[0] = 0;
	for (k = 0; k < 8; k++) {
		int has = g0c_has(g0c_dext, g0c_dext_n, G0C_E0[k]);
		present += has;
		if (!has && ml < 100) {
			ml += (size_t)snprintf(missb + ml, sizeof(missb) - ml, "%s%s", ml ? "," : "", G0C_E0[k] + 3);
		}
	}
	gt_q(0, present == 8 ? "PASS" : "FAIL", "vk.chk.e0", "present=%d missing=%d miss=%s", present, 8 - present, missb[0] ? missb : "-");
	for (k = 0; k < 8; k++) {
		char id[24];
		snprintf(id, sizeof(id), "vk.chk.e0.%02d", k + 1);
		gt_q(1, "INFO", id, "name=%s ok=%d", G0C_E0[k], g0c_has(g0c_dext, g0c_dext_n, G0C_E0[k]));
	}
	for (k = 0; k < 18; k++) {
		char id[24];
		snprintf(id, sizeof(id), "vk.chk.x.%02d", k + 1);
		gt_q(2, "INFO", id, "name=%s ok=%d tier=x", G0C_X[k], g0c_has(g0c_dext, g0c_dext_n, G0C_X[k]));
	}
	for (k = 0; k < 6; k++) {
		char id[24];
		snprintf(id, sizeof(id), "vk.chk.i.%02d", k + 1);
		gt_q(2, "INFO", id, "name=%s ok=%d", G0C_I[k], g0c_has(g0c_iext, g0c_iext_n, G0C_I[k]));
	}
	have_drm = g0c_has(g0c_dext, g0c_dext_n, "VK_EXT_image_drm_format_modifier");
	if (K.vkGetPhysicalDeviceProperties2 && K.vkGetPhysicalDeviceFeatures2 && K.vkGetPhysicalDeviceImageFormatProperties2 && K.vkGetPhysicalDeviceExternalBufferProperties &&
	    K.vkGetPhysicalDeviceExternalSemaphoreProperties && K.vkGetPhysicalDeviceExternalFenceProperties && K.vkGetPhysicalDeviceFormatProperties2 && K.dev_api >= VK_API_VERSION_1_1 &&
	    K.inst_ver >= VK_API_VERSION_1_1)
		g0c_vk_feats(&pp, have_drm);
	else
		gt_q(1, "SKIP", "vk.feat.core", "reason=vk10 api=%s", K.vkapi);
	/* 设备扩展的缩写（给 trace.g0c.vk 的 devext=） */
	{
		size_t l = 0;
		K.devext[0] = 0;
#define DX_(flag, nm) \
	if (flag) \
		l += (size_t)snprintf(K.devext + l, sizeof(K.devext) - l, "%s%s", l ? "," : "", nm);
		DX_(K.e_ahb, "ahb") DX_(K.e_dma, "dma_buf") DX_(K.e_memfd, "mem_fd") DX_(K.e_semfd, "sem_fd") DX_(K.e_fencefd, "fence_fd") DX_(K.e_foreign, "foreign")
#undef DX_
	}
	K.ready = 1;
	if (!keep)
		g0c_vk_close_instance();
}

#include "gputrace_g0c_gl.h"
#include "gputrace_g0c_vk.h"

#endif /* GPUTRACE_G0C_H */
