// gpu-hello 的云端替身，一个 .so 两个角色（见 ../../turnip/check.sh）：
//  - 当「驱动」：导出安卓的 HAL 模块 HMI（用 Mesa 带的安卓头，顺便核对 gpu-hello 自己写的那份布局），转给真的 lavapipe；
//    lavapipe 在这里没有 sync fd，用 eventfd 补一层：导出时先等干完，所以拿到的 fd 恒已信号。
//  - LD_PRELOAD：假的 /dev/vmbuf（memfd 当 dma-buf，宿主侧 CRC 用 zlib 的算法重新写一遍）、DMA_BUF_IOCTL_SYNC、SYNC_IOC_MERGE。
// 环境变量 GH_FAKE = 要注入的错误名（一次一个），用来看 gpu-hello 会不会真的报 FAIL。

#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <linux/dma-buf.h>
#include <linux/sync_file.h>

#include <vulkan/vulkan.h>
#include <hardware/hardware.h>
#include <hardware/hwvulkan.h>

#include "../../include/vmbuf_uapi.h"

static int fault(const char *n)
{
	const char *e = getenv("GH_FAKE");
	return e && !strcmp(e, n);
}

/* ---- Vulkan 一侧 ---- */
static PFN_vkGetInstanceProcAddr gipa;
static PFN_vkGetDeviceProcAddr gdpa;
static VkInstance inst;
static VkDevice dev;
static VkQueue queue;
#define NEXT(n) ((PFN_vk##n)(gdpa ? gdpa(dev, "vk" #n) : NULL))
#define NEXT_I(n) ((PFN_vk##n)gipa(inst, "vk" #n))

/* 第三个 lavapipe 认得但在没有 /dev/udmabuf 的机器上不报，线性图照样能导入 */
static const char *const extra[] = { "VK_KHR_external_semaphore_fd", "VK_KHR_external_fence_fd", "VK_EXT_image_drm_format_modifier" };
#define NEXTRA (fault("nomodifier") ? 2u : 3u)

static VkResult VKAPI_CALL f_EnumerateDeviceExtensionProperties(VkPhysicalDevice p, const char *l, uint32_t *n, VkExtensionProperties *e)
{
	uint32_t cap = *n, k = 0;
	VkResult r;
	if (!e) {
		r = NEXT_I(EnumerateDeviceExtensionProperties)(p, l, n, NULL);
		*n += NEXTRA;
		return r;
	}
	r = NEXT_I(EnumerateDeviceExtensionProperties)(p, l, n, e);
	for (; k < NEXTRA && *n < cap; k++) {
		memset(&e[*n], 0, sizeof(*e));
		strcpy(e[(*n)++].extensionName, extra[k]);
	}
	return r;
}
static void VKAPI_CALL f_GetPhysicalDeviceExternalSemaphoreProperties(VkPhysicalDevice p, const VkPhysicalDeviceExternalSemaphoreInfo *i, VkExternalSemaphoreProperties *o)
{
	(void)p, (void)i;
	o->externalSemaphoreFeatures = VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT | VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT;
}
static VkResult VKAPI_CALL f_CreateDevice(VkPhysicalDevice p, const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *a, VkDevice *d)
{
	const char *on[16];
	VkDeviceCreateInfo c = *ci;
	VkResult r;
	c.enabledExtensionCount = 0;
	for (uint32_t i = 0; i < ci->enabledExtensionCount; i++)
		if (strcmp(ci->ppEnabledExtensionNames[i], extra[0]) && strcmp(ci->ppEnabledExtensionNames[i], extra[1]) &&
		    strcmp(ci->ppEnabledExtensionNames[i], extra[2]))
			on[c.enabledExtensionCount++] = ci->ppEnabledExtensionNames[i];
	c.ppEnabledExtensionNames = on;
	if (fault("nodevice"))
		return VK_ERROR_INITIALIZATION_FAILED;
	r = NEXT_I(CreateDevice)(p, &c, a, d);
	dev = *d;
	gdpa = NEXT_I(GetDeviceProcAddr);
	return r;
}
static void VKAPI_CALL f_GetDeviceQueue(VkDevice d, uint32_t f, uint32_t i, VkQueue *q)
{
	NEXT(GetDeviceQueue)(d, f, i, q);
	queue = *q;
}
static VkResult VKAPI_CALL f_CreateSemaphore(VkDevice d, const VkSemaphoreCreateInfo *ci, const VkAllocationCallbacks *a, VkSemaphore *s)
{
	VkSemaphoreCreateInfo c = { .sType = ci->sType };
	return NEXT(CreateSemaphore)(d, &c, a, s);
}
static VkResult VKAPI_CALL f_GetSemaphoreFdKHR(VkDevice d, const VkSemaphoreGetFdInfoKHR *i, int *fd)
{
	/* 导出 = 拿走负载：替它等掉。返回时一定已经完了 */
	VkPipelineStageFlags st = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
	VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .waitSemaphoreCount = 1, .pWaitSemaphores = &i->semaphore, .pWaitDstStageMask = &st };
	VkResult r = NEXT(QueueSubmit)(queue, 1, &si, VK_NULL_HANDLE);
	(void)d;
	NEXT(QueueWaitIdle)(queue);
	*fd = eventfd(fault("deadsync") ? 0 : 1, EFD_CLOEXEC);
	return r;
}
static VkResult VKAPI_CALL f_ImportSemaphoreFdKHR(VkDevice d, const VkImportSemaphoreFdInfoKHR *i)
{
	VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .signalSemaphoreCount = 1, .pSignalSemaphores = &i->semaphore };
	(void)d;
	if (i->fd >= 0)
		close(i->fd);
	return NEXT(QueueSubmit)(queue, 1, &si, VK_NULL_HANDLE);
}
static VkResult VKAPI_CALL f_GetFenceFdKHR(VkDevice d, const VkFenceGetFdInfoKHR *i, int *fd)
{
	(void)d, (void)i, (void)fd;
	return VK_ERROR_TOO_MANY_OBJECTS;
}
static VkResult VKAPI_CALL f_ImportFenceFdKHR(VkDevice d, const VkImportFenceFdInfoKHR *i)
{
	(void)d;
	if (i->fd >= 0)
		close(i->fd);
	return NEXT(QueueSubmit)(queue, 0, NULL, i->fence);
}
static VkResult VKAPI_CALL f_QueueSubmit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f)
{
	static int count;
	count++;
	if (fault("hang") && count == 7)
		for (;;)
			pause();
	if (fault("lost") && count == 7)
		return VK_ERROR_DEVICE_LOST;
	return NEXT(QueueSubmit)(q, n, s, f);
}
/* 分块渲染画错地方（照手机截图的样子）：第 2、5、8… 条 32 像素宽的显示左边 3 条的内容；608 行往下的内容整个高了 1216 行。
   strips = 恒有；gmemstrips = 只在 TU_DEBUG 里有 gmem 时有，并且自称 Turnip。只动线性图 */
static VkImage lin;
static VkDeviceMemory lin_mem;
static uint32_t *lin_px, lin_w, lin_h;
static int strips(void) { return fault("strips") || (fault("gmemstrips") && strstr(getenv("TU_DEBUG") ? getenv("TU_DEBUG") : "", "gmem")); }
static VkResult VKAPI_CALL f_CreateImage(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *i)
{
	VkResult r = NEXT(CreateImage)(d, ci, a, i);
	if (ci->tiling == VK_IMAGE_TILING_LINEAR)
		lin = *i, lin_w = ci->extent.width, lin_h = ci->extent.height;
	return r;
}
static VkResult VKAPI_CALL f_BindImageMemory(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o)
{
	if (i == lin)
		lin_mem = m;
	return NEXT(BindImageMemory)(d, i, m, o);
}
static VkResult VKAPI_CALL f_MapMemory(VkDevice d, VkDeviceMemory m, VkDeviceSize o, VkDeviceSize n, VkMemoryMapFlags f, void **p)
{
	VkResult r = NEXT(MapMemory)(d, m, o, n, f, p);
	if (lin_mem && m == lin_mem)
		lin_px = *p;
	return r;
}
static void VKAPI_CALL f_DestroyImage(VkDevice d, VkImage i, const VkAllocationCallbacks *a)
{
	if (i == lin)
		lin = VK_NULL_HANDLE, lin_mem = VK_NULL_HANDLE, lin_px = NULL;
	NEXT(DestroyImage)(d, i, a);
}
static void VKAPI_CALL f_GetPhysicalDeviceProperties2(VkPhysicalDevice p, VkPhysicalDeviceProperties2 *o)
{
	NEXT_I(GetPhysicalDeviceProperties2)(p, o);
	for (VkBaseOutStructure *x = o->pNext; x; x = x->pNext)
		if (x->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES && getenv("GH_TURNIP"))
			((VkPhysicalDeviceDriverProperties *)x)->driverID = VK_DRIVER_ID_MESA_TURNIP;
}
static void spoil(void)
{
	VkImageSubresource sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0 };
	VkSubresourceLayout l;
	uint32_t *old;
	size_t pitch;
	NEXT(GetImageSubresourceLayout)(dev, lin, &sr, &l);
	pitch = l.rowPitch / 4;
	old = malloc(l.rowPitch * lin_h);
	memcpy(old, lin_px, l.rowPitch * lin_h);
	for (size_t y = 0; y < lin_h; y++)
		for (size_t x = 0; x < lin_w; x++) {
			size_t sx = x / 32 % 3 == 2 && x >= 96 ? x - 96 : x, sy = y >= 608 && y + 1216 < lin_h ? y + 1216 : y;
			lin_px[y * pitch + x] = old[sy * pitch + sx];
		}
	free(old);
}
static VkResult VKAPI_CALL f_GetFenceStatus(VkDevice d, VkFence f)
{
	if (fault("pollblocks"))
		return NEXT(WaitForFences)(d, 1, &f, VK_TRUE, UINT64_MAX);
	return NEXT(GetFenceStatus)(d, f);
}
static VkResult VKAPI_CALL f_WaitForFences(VkDevice d, uint32_t n, const VkFence *f, VkBool32 all, uint64_t t)
{
	if (fault("anytimeout") && !all)
		return VK_TIMEOUT;
	if (fault("earlywait") && t == UINT64_MAX)
		return VK_SUCCESS; /* 谎报完成 */
	if (lin_px && strips()) {
		VkResult r = NEXT(WaitForFences)(d, n, f, all, t);
		spoil();
		return r;
	}
	if (lin_px && fault("gmemhang") && strstr(getenv("TU_DEBUG") ? getenv("TU_DEBUG") : "", "gmem"))
		for (;;)
			pause();
	return NEXT(WaitForFences)(d, n, f, all, t);
}
static void VKAPI_CALL f_CmdClearColorImage(VkCommandBuffer c, VkImage i, VkImageLayout l, const VkClearColorValue *v, uint32_t n, const VkImageSubresourceRange *r)
{
	VkClearColorValue x = *v;
	if (fault("badclear"))
		x.float32[1] += 1 / 255.0f;
	NEXT(CmdClearColorImage)(c, i, l, &x, n, r);
}
static void VKAPI_CALL f_CmdPushConstants(VkCommandBuffer c, VkPipelineLayout l, VkShaderStageFlags s, uint32_t o, uint32_t n, const void *p)
{
	uint32_t w[4];
	memcpy(w, p, 16);
	if (fault("badpush") && w[3] == 77)
		w[3] = 9; /* 像是采样到了旧内容 */
	if (fault("badcompute") && (s & VK_SHADER_STAGE_COMPUTE_BIT))
		w[1] -= 100;
	if (fault("staleframe") && w[3] == 28)
		w[3] = 25;
	NEXT(CmdPushConstants)(c, l, s, o, n, w);
}
static void VKAPI_CALL f_CmdDispatch(VkCommandBuffer c, uint32_t x, uint32_t y, uint32_t z)
{
	if (fault("crash"))
		*(volatile int *)(uintptr_t)16 = 1;
	NEXT(CmdDispatch)(c, x, y, z);
}
static VkResult VKAPI_CALL f_AllocateMemory(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *m)
{
	if (fault("fdleak"))
		(void)!dup(1);
	return NEXT(AllocateMemory)(d, i, a, m);
}

static PFN_vkVoidFunction VKAPI_CALL f_GetDeviceProcAddr(VkDevice d, const char *n);
static PFN_vkVoidFunction hook(const char *n)
{
#define H(x) if (!strcmp(n, "vk" #x)) return (PFN_vkVoidFunction)f_##x;
	H(EnumerateDeviceExtensionProperties) H(GetPhysicalDeviceExternalSemaphoreProperties) H(CreateDevice) H(GetDeviceProcAddr) H(GetDeviceQueue)
	H(CreateSemaphore) H(GetSemaphoreFdKHR) H(ImportSemaphoreFdKHR) H(GetFenceFdKHR) H(ImportFenceFdKHR) H(QueueSubmit) H(GetFenceStatus)
	H(CreateImage) H(DestroyImage) H(BindImageMemory) H(MapMemory) H(GetPhysicalDeviceProperties2) H(WaitForFences) H(CmdClearColorImage) H(CmdPushConstants) H(CmdDispatch) H(AllocateMemory)
#undef H
	return NULL;
}
static PFN_vkVoidFunction VKAPI_CALL f_GetDeviceProcAddr(VkDevice d, const char *n)
{
	PFN_vkVoidFunction p = hook(n);
	return p ? p : gdpa(d, n);
}
static PFN_vkVoidFunction VKAPI_CALL f_GetInstanceProcAddr(VkInstance i, const char *n)
{
	PFN_vkVoidFunction p = hook(n);
	return p ? p : gipa(i, n);
}
static VkResult VKAPI_CALL f_CreateInstance(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *a, VkInstance *i)
{
	VkResult r = ((PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance"))(ci, a, i);
	inst = *i;
	return r;
}

static int hal_open(const struct hw_module_t *m, const char *id, struct hw_device_t **d)
{
	static hwvulkan_device_t v;
	void *h = dlopen(getenv("GH_REAL"), RTLD_NOW | RTLD_LOCAL);
	if (!h || strcmp(id, HWVULKAN_DEVICE_0))
		return -ENOENT;
	gipa = (PFN_vkGetInstanceProcAddr)dlsym(h, "vk_icdGetInstanceProcAddr");
	v.common.tag = HARDWARE_DEVICE_TAG;
	v.common.version = HWVULKAN_DEVICE_API_VERSION_0_1;
	v.common.module = (struct hw_module_t *)m;
	v.EnumerateInstanceExtensionProperties = (PFN_vkEnumerateInstanceExtensionProperties)gipa(NULL, "vkEnumerateInstanceExtensionProperties");
	v.CreateInstance = f_CreateInstance;
	v.GetInstanceProcAddr = f_GetInstanceProcAddr;
	*d = &v.common;
	return 0;
}
static struct hw_module_methods_t methods = { .open = hal_open };
struct hwvulkan_module_t HMI = { .common = { .tag = HARDWARE_MODULE_TAG, .module_api_version = HWVULKAN_MODULE_API_VERSION_0_1,
					     .hal_api_version = HARDWARE_HAL_API_VERSION, .id = HWVULKAN_HARDWARE_MODULE_ID, .methods = &methods } };

/* ---- 内核一侧 ---- */
static int vm_fd = -1, mem_fd = -1;
static struct vmbuf_buf cur;

int open(const char *path, int flags, ...)
{
	va_list ap;
	mode_t mode;
	va_start(ap, flags);
	mode = flags & (O_CREAT | O_TMPFILE) ? va_arg(ap, mode_t) : 0;
	va_end(ap);
	if (!strcmp(path, "/dev/vmbuf")) {
		if (fault("novmbuf"))
			return errno = ENOENT, -1;
		return vm_fd = memfd_create("vmbuf", MFD_CLOEXEC);
	}
	return (int)syscall(SYS_openat, AT_FDCWD, path, flags, mode);
}

static uint32_t host_crc(void)
{
	uint32_t c = ~0u;
	uint8_t *p = mmap(NULL, cur.size, PROT_READ, MAP_SHARED, mem_fd, 0);
	for (uint32_t y = 0; y < cur.height; y++)
		for (uint32_t x = 0; x < cur.width * 4; x++) {
			c ^= p[(size_t)y * cur.stride + x];
			for (int k = 0; k < 8; k++)
				c = (c >> 1) ^ (0xEDB88320u & -(c & 1));
		}
	munmap(p, cur.size);
	return ~c;
}

static int vm_ioctl(unsigned long req, void *arg)
{
	struct vmbuf_test *t = arg;
	struct vmbuf_buf *b = arg;
	static uint32_t old_crc;
	switch (req) {
	case VMBUF_TEST_ALLOC:
		if (fault("noalloc"))
			return errno = EIO, -1;
		cur = (struct vmbuf_buf){ .cb = 0x40000001, .width = t->width, .height = t->height, .fourcc = t->fourcc };
		cur.stride = ((t->width + 63) & ~63u) * 4;
		cur.size = (uint64_t)cur.stride * t->height;
		cur.size = (cur.size + 4095) & ~4095ull;
		mem_fd = memfd_create("cb", MFD_CLOEXEC);
		if (ftruncate(mem_fd, (off_t)cur.size))
			return -1;
		t->cb = cur.cb;
		return 0;
	case VMBUF_GET:
		if (b->cb != cur.cb)
			return errno = ENOENT, -1;
		*b = cur;
		if (fault("smallbuf"))
			b->size = 4096;
		b->fd = fcntl(mem_fd, F_DUPFD_CLOEXEC, 0);
		return 0;
	case VMBUF_TEST_CHECK: {
		uint32_t c = host_crc();
		t->crc = fault("stalehost") && old_crc ? old_crc : c;
		old_crc = c;
		return 0;
	}
	case VMBUF_TEST_FREE:
		return close(mem_fd);
	}
	return errno = ENOTTY, -1;
}

int ioctl(int fd, unsigned long req, ...)
{
	va_list ap;
	void *arg;
	va_start(ap, req);
	arg = va_arg(ap, void *);
	va_end(ap);
	if (vm_fd >= 0 && fd == vm_fd)
		return vm_ioctl(req, arg);
	if (req == DMA_BUF_IOCTL_SYNC && cur.cb)
		return 0;
	if (req == SYNC_IOC_MERGE) {
		((struct sync_merge_data *)arg)->fence = eventfd(1, EFD_CLOEXEC);
		return 0;
	}
	return (int)syscall(SYS_ioctl, fd, req, arg);
}
