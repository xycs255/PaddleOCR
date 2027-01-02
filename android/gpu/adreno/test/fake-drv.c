// 包装驱动（hal.c）的云端替身：一份源码编成「高通的驱动」、「Turnip」和几个依赖库的空壳。环境变量 AD_FAKE = 要注入的错误。
#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <vulkan/vulkan.h>

#define API __attribute__((visibility("default")))
#ifdef SHELL
API int SHELL;
API int vmstub_none, vmshim_hidl; /* 真的只在 mapper@2.0.so 和 mapper@4.0.so 里 */
__attribute__((constructor)) static void shell(void)
{
	const char *e = getenv("AD_FAKE");

	vmstub_none = e && !strcmp(e, "nomapper");
	vmshim_hidl = e && !strcmp(e, "hidl") ? 4 : 0;
}
#elif defined(WINDOW) /* libnativewindow.so：说缓冲是什么格式 */
API void AHardwareBuffer_describe(const void *b, uint32_t *o) { const uint32_t f = *(const uint32_t *)b; o[0] = f & 0x100 ? 384 : 1440, o[1] = f & 0x100 ? 384 : 3168, o[3] = f > 0xfff ? f : f & 0xff; }
API const void *AHardwareBuffer_getNativeHandle(const void *b) { return b; }
#else
static int is(const char *n) { const char *e = getenv("AD_FAKE"); return e && !strcmp(e, n); }

struct hw_device { uint32_t tag, version; void *module; uint64_t reserved[12]; int (*close)(struct hw_device *); };
struct hw_methods { int (*open)(const void *, const char *, struct hw_device **); };
struct hw_module { uint32_t tag; uint16_t api, hal; const char *id, *name, *author; struct hw_methods *methods; void *dso; uint64_t reserved[25]; };
struct native_buffer { VkStructureType sType; const void *pNext; const void *handle; int stride, format, usage; uint64_t usage2[2], usage3; void *ahb; };

/* 测试程序看这些 */
API int drv_instances, drv_devices, drv_stride, drv_busy;
/* 最近一次建的图、视图是什么格式（图带着外部格式的加 1000），视图的 a 取什么；转换到没到过驱动手里 */
API int drv_image, drv_view, drv_alpha, drv_conv;
static const void *chain(const void *p, VkStructureType t)
{
	for (const VkBaseInStructure *s = p; s; s = s->pNext)
		if (s->sType == t)
			return s;
	return NULL;
}
static uintptr_t obj[8], inst[8], devs[8];
/* 一张图：行距，和要画的话往哪个 fd 里画（试画的那块，句柄第一个数就是 fd） */
static struct img { uint32_t pitch, w, h; int fd; } img[64];
static int nimg;

static VKAPI_ATTR VkResult VKAPI_CALL exts(const char *l, uint32_t *n, VkExtensionProperties *o)
{
#ifdef ADRENO
	static const char *const e[] = { "VK_KHR_surface", "VK_KHR_only_adreno", "VK_KHR_get_physical_device_properties2" };
#else
	static const char *const e[] = { "VK_KHR_get_physical_device_properties2", "VK_KHR_only_turnip", "VK_KHR_surface" };
#endif
	(void)l;
	for (uint32_t i = 0; o && i < 3; i++)
		o[i] = (VkExtensionProperties){ .specVersion = 2 }, strcpy(o[i].extensionName, e[i]);
	*n = 3;
	return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL create(const VkInstanceCreateInfo *c, const VkAllocationCallbacks *a, VkInstance *o)
{
	(void)c, (void)a;
	drv_busy = 1;
#ifdef ADRENO
	if (is("instance"))
		return VK_ERROR_INITIALIZATION_FAILED;
#endif
	drv_instances++;
	*o = (VkInstance)&inst[drv_instances % 8];
	return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL destroy(VkInstance i, const VkAllocationCallbacks *a) { (void)i, (void)a; drv_instances--; }
static VKAPI_ATTR VkResult VKAPI_CALL phys(VkInstance i, uint32_t *n, VkPhysicalDevice *o)
{
	(void)i;
	*n = is("device") ? 0 : 1;
	if (o && *n)
		*o = (VkPhysicalDevice)&obj[1];
	return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL props(VkPhysicalDevice p, VkPhysicalDeviceProperties *o)
{
	(void)p;
	memset(o, 0, sizeof(*o));
	o->apiVersion = VK_MAKE_API_VERSION(0, 1, 3, 128);
	o->driverVersion = 512u << 22 | 800u << 12 | 67;
#ifdef ADRENO
	strcpy(o->deviceName, is("name") ? "Null device" : is("turnip") ? "Turnip Adreno (TM) 830" : "Adreno (TM) 830");
#else
	strcpy(o->deviceName, "Turnip Adreno (TM) 830");
#endif
}
static VKAPI_ATTR void VKAPI_CALL props2(VkPhysicalDevice p, VkPhysicalDeviceProperties2 *o) { props(p, &o->properties); }
static VKAPI_ATTR void VKAPI_CALL feats2(VkPhysicalDevice p, VkPhysicalDeviceFeatures2 *o)
{
	(void)p;
	for (VkBaseOutStructure *s = o->pNext; s; s = s->pNext) {
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES)
			((VkPhysicalDeviceTimelineSemaphoreFeatures *)s)->timelineSemaphore = 1;
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROTECTED_MEMORY_FEATURES)
			((VkPhysicalDeviceProtectedMemoryFeatures *)s)->protectedMemory = 1;
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES)
			((VkPhysicalDeviceVulkan11Features *)s)->protectedMemory = 1, ((VkPhysicalDeviceVulkan11Features *)s)->multiview = 1;
	}
}
#define QF (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_PROTECTED_BIT)
static VKAPI_ATTR void VKAPI_CALL qfam(VkPhysicalDevice p, uint32_t *n, VkQueueFamilyProperties *o)
{
	(void)p;
	*n = 2;
	if (o)
		o[0].queueFlags = o[1].queueFlags = QF;
}
static VKAPI_ATTR void VKAPI_CALL qfam2(VkPhysicalDevice p, uint32_t *n, VkQueueFamilyProperties2 *o)
{
	(void)p;
	*n = 2;
	if (o)
		o[0].queueFamilyProperties.queueFlags = o[1].queueFamilyProperties.queueFlags = QF;
}
static VKAPI_ATTR VkResult VKAPI_CALL dexts(VkPhysicalDevice p, const char *l, uint32_t *n, VkExtensionProperties *o)
{
	static const char *const e[] = { "VK_KHR_swapchain", "VK_KHR_timeline_semaphore", "VK_KHR_last" };
	const uint32_t cap = *n;

	(void)p, (void)l;
	for (uint32_t i = 0; o && i < 3 && i < cap; i++)
		strcpy(o[i].extensionName, e[i]);
	if (o && cap < 3)
		return VK_INCOMPLETE;
	*n = 3;
	return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL mkdev(VkPhysicalDevice p, const VkDeviceCreateInfo *c, const VkAllocationCallbacks *a, VkDevice *o)
{
	(void)p, (void)a;
	if (is("create"))
		return VK_ERROR_DEVICE_LOST;
	if (is("noext") && c->enabledExtensionCount)
		return VK_ERROR_EXTENSION_NOT_PRESENT;
	drv_devices++;
	*o = (VkDevice)&devs[drv_devices % 8]; /* 拆了的编号马上给下一个用 */
	return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL rmdev(VkDevice d, const VkAllocationCallbacks *a) { (void)d, (void)a; drv_devices--; }
static VKAPI_ATTR VkResult VKAPI_CALL image(VkDevice d, const VkImageCreateInfo *c, const VkAllocationCallbacks *a, VkImage *o)
{
	const struct native_buffer *b = c->pNext;
	struct img *m = &img[nimg++ % 64];

	(void)d, (void)a;
	const VkExternalFormatANDROID *x = chain(b, VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID);

	if (b && b->sType != (VkStructureType)1000010000)
		b = NULL;
	drv_image = (int)c->format + (x && x->externalFormat ? 1000 : 0);
	drv_stride = b ? b->stride : 0;
	*m = (struct img){ .w = c->extent.width, .h = c->extent.height, .fd = -1 };
	if (b)
		m->pitch = is("pitch0") || (is("badshape") && m->w == 1440) ? 0 : (uint32_t)b->stride * 4;
	if (b && m->w == 600)
		m->fd = ((const int *)b->handle)[25]; /* check.sh 的假 mapper 放在这里 */
	*o = (VkImage)(uintptr_t)m;
	return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL layout(VkDevice d, VkImage i, const VkImageSubresource *s, VkSubresourceLayout *o)
{
	const struct img *m = (const struct img *)(uintptr_t)i;
	(void)d, (void)s;
	*o = (VkSubresourceLayout){ .rowPitch = is("liar") ? 640 : is("huge") ? 99999 : m->pitch, .size = (uint64_t)m->pitch * m->h };
}
static VKAPI_ATTR VkResult VKAPI_CALL bind(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o)
{
	(void)d, (void)m, (void)o;
	((struct img *)(uintptr_t)i)->pitch = is("badbind") ? 5760 : 5888;
	return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL bind2(VkDevice d, uint32_t n, const VkBindImageMemoryInfo *i)
{
	for (uint32_t k = 0; k < n; k++)
		bind(d, i[k].image, i[k].memory, 0);
	return VK_SUCCESS;
}

/* 试画：记下清成什么、方块在哪，提交时真画进那块内存。画坏的几种样子由 AD_FAKE 定 */
static struct img *on;
static uint32_t c_back, c_box;
static VkRect2D r_box;
static uint32_t rgba(const float *f) { return (uint32_t)(f[0] * 255) | (uint32_t)(f[1] * 255) << 8 | (uint32_t)(f[2] * 255) << 16 | (uint32_t)(f[3] * 255) << 24; }
static void draw(void)
{
	const size_t size = (size_t)on->pitch * on->h;
	uint8_t *m = is("nodraw") ? MAP_FAILED : mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, on->fd, 0);

	if (m == MAP_FAILED)
		return;
	for (uint32_t y = 0; y < on->h; y++)
		for (uint32_t x = 0; x < on->w; x++) {
			const bool in = x >= (uint32_t)r_box.offset.x && x < r_box.offset.x + r_box.extent.width && y >= (uint32_t)r_box.offset.y && y < r_box.offset.y + r_box.extent.height;
			size_t at = (size_t)y * on->pitch + x * 4;

			if (is("row0")) /* v182：行距当成 0 */
				at = x * 4;
			if (is("tiled")) /* 16×16 的小块 */
				at = (size_t)(y / 16 * 16) * on->pitch + (x / 16 * 256 + y % 16 * 16 + x % 16) * 4 % ((size_t)16 * on->pitch);
			if (is("speck") && y == 100 && x < 5)
				continue;
			*(uint32_t *)(void *)(m + at) = in ? c_box : c_back;
		}
	munmap(m, size);
}
static VKAPI_ATTR VkResult VKAPI_CALL any_make(VkDevice d, const void *c, const void *a, uint64_t *o) { (void)d, (void)c, (void)a; *o = 7; return VK_SUCCESS; }
static VKAPI_ATTR void VKAPI_CALL any_free(VkDevice d, uint64_t h, const void *a) { (void)d, (void)h, (void)a; }
static VKAPI_ATTR VkResult VKAPI_CALL view(VkDevice d, const VkImageViewCreateInfo *c, const void *a, VkImageView *o) { drv_view = c->format, drv_alpha = c->components.a, drv_conv += !!chain(c->pNext, VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_INFO); on = (struct img *)(uintptr_t)c->image; (void)d, (void)a; *o = (VkImageView)7; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL cmds(VkDevice d, const VkCommandBufferAllocateInfo *c, VkCommandBuffer *o) { (void)d, (void)c; *o = (VkCommandBuffer)&obj[3]; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL begin(VkCommandBuffer c, const VkCommandBufferBeginInfo *i) { (void)c, (void)i; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL end(VkCommandBuffer c) { (void)c; return VK_SUCCESS; }
static VKAPI_ATTR void VKAPI_CALL pass(VkCommandBuffer c, const VkRenderPassBeginInfo *i, VkSubpassContents s) { (void)c, (void)s; c_back = rgba(i->pClearValues[0].color.float32); }
static VKAPI_ATTR void VKAPI_CALL clear(VkCommandBuffer c, uint32_t n, const VkClearAttachment *a, uint32_t k, const VkClearRect *r) { (void)c, (void)n, (void)k; c_box = rgba(a->clearValue.color.float32), r_box = r->rect; }
static VKAPI_ATTR void VKAPI_CALL pass_end(VkCommandBuffer c) { (void)c; }
static VKAPI_ATTR void VKAPI_CALL barrier(VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags t, VkDependencyFlags f, uint32_t a, const void *b, uint32_t e, const void *g, uint32_t h, const void *i)
{
	(void)c, (void)s, (void)t, (void)f, (void)a, (void)b, (void)e, (void)g, (void)h, (void)i;
}
static VKAPI_ATTR VkResult VKAPI_CALL wait(VkDevice d, uint32_t n, const VkFence *f, VkBool32 a, uint64_t t) { (void)d, (void)n, (void)f, (void)a, (void)t; return is("hang") ? VK_TIMEOUT : VK_SUCCESS; }
static VKAPI_ATTR void VKAPI_CALL queue(VkDevice d, uint32_t f, uint32_t i, VkQueue *q) { (void)d, (void)f, (void)i; *q = (VkQueue)&obj[4]; }
static VKAPI_ATTR VkResult VKAPI_CALL ahb(VkDevice d, const void *b, VkAndroidHardwareBufferPropertiesANDROID *o)
{
	VkAndroidHardwareBufferFormatPropertiesANDROID *f = (void *)(uintptr_t)chain(o ? o->pNext : NULL, VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID);

	(void)d, (void)b;
	if (f)
		f->format = VK_FORMAT_R8G8B8A8_UNORM, f->externalFormat = 37, f->formatFeatures = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
	return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL conv(VkDevice d, const void *c, const void *a, uint64_t *o) { drv_conv++; return any_make(d, c, a, o); }
static VKAPI_ATTR void VKAPI_CALL unconv(VkDevice d, uint64_t h, const void *a) { drv_conv++; any_free(d, h, a); }
static VKAPI_ATTR VkResult VKAPI_CALL sampler(VkDevice d, const VkSamplerCreateInfo *c, const void *a, uint64_t *o) { drv_conv += !!chain(c->pNext, VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_INFO); return any_make(d, c, a, o); }
static VKAPI_ATTR VkResult VKAPI_CALL alloc(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *o) { (void)d, (void)i, (void)a; *o = (VkDeviceMemory)1; return is("import") ? VK_ERROR_INVALID_EXTERNAL_HANDLE : VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL usage(VkDevice d, VkFormat f, VkImageUsageFlags u, int *o) { (void)d, (void)f, (void)u; *o = 0x10000b00; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL usage4(VkDevice d, const void *i, uint64_t *o) { (void)d, (void)i; *o = 0x0001000010000b00ull; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL release(VkQueue q, uint32_t n, const VkSemaphore *s, VkImage i, int *fd) { (void)q, (void)n, (void)s, (void)i; *fd = -1; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL submit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f) {
	(void)q, (void)s;
	if (n && f) { /* 试画的那一次；lost、submit 是以后才坏 */
		draw();
		return VK_SUCCESS;
	}
	return is("lost") ? VK_ERROR_DEVICE_LOST : is("submit") ? VK_ERROR_INITIALIZATION_FAILED : VK_SUCCESS;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gdpa(VkDevice d, const char *n);
static const struct { const char *n; PFN_vkVoidFunction f; } fn[] = {
#define F(n, f) { "vk" #n, (PFN_vkVoidFunction)f }
	F(CreateInstance, create), F(EnumerateInstanceExtensionProperties, exts), F(DestroyInstance, destroy), F(EnumeratePhysicalDevices, phys),
	F(GetPhysicalDeviceProperties, props), F(GetPhysicalDeviceProperties2KHR, props2), F(GetPhysicalDeviceFeatures2, feats2), F(GetPhysicalDeviceQueueFamilyProperties, qfam), F(GetPhysicalDeviceQueueFamilyProperties2KHR, qfam2), F(EnumerateDeviceExtensionProperties, dexts),
	F(CreateDevice, mkdev), F(DestroyDevice, rmdev), F(GetDeviceProcAddr, gdpa), F(CreateImage, image), F(GetSwapchainGrallocUsageANDROID, usage),
	F(GetSwapchainGrallocUsage4ANDROID, usage4), F(QueueSignalReleaseImageANDROID, release), F(QueueSubmit, submit), F(GetAndroidHardwareBufferPropertiesANDROID, ahb), F(AllocateMemory, alloc),
	F(GetImageSubresourceLayout, layout), F(BindImageMemory, bind), F(BindImageMemory2, bind2), F(GetDeviceQueue, queue), F(DestroyImage, any_free),
	F(CreateImageView, view), F(DestroyImageView, any_free), F(CreateRenderPass, any_make), F(DestroyRenderPass, any_free), F(CreateFramebuffer, any_make),
	F(DestroyFramebuffer, any_free), F(CreateCommandPool, any_make), F(DestroyCommandPool, any_free), F(AllocateCommandBuffers, cmds), F(BeginCommandBuffer, begin),
	F(EndCommandBuffer, end), F(CmdBeginRenderPass, pass), F(CmdClearAttachments, clear), F(CmdEndRenderPass, pass_end), F(CmdPipelineBarrier, barrier),
	F(CreateSamplerYcbcrConversionKHR, conv), F(DestroySamplerYcbcrConversionKHR, unconv), F(CreateSampler, sampler),
	F(CreateFence, any_make), F(DestroyFence, any_free), F(WaitForFences, wait),
};
static PFN_vkVoidFunction find(const char *n)
{
	for (size_t i = 0; i < sizeof(fn) / sizeof(fn[0]); i++)
		if (!strcmp(fn[i].n, n) && !(is("nofence") && strstr(n, "WaitForFences")))
			return fn[i].f;
	return NULL;
}
static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gdpa(VkDevice d, const char *n) { (void)d; return find(n); }
static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gipa(VkInstance i, const char *n) { (void)i; return find(n); }

static int hopen(const void *m, const char *id, struct hw_device **o)
{
	static struct { struct hw_device d; void *a, *b, *c; } v;
	(void)m;
	v.d.tag = 0x48574454, v.a = (void *)exts, v.b = (void *)create, v.c = (void *)gipa;
	if (strcmp(id, "vk0"))
		return -1;
#ifdef ADRENO
	if (is("hmi"))
		return -1;
#endif
	*o = &v.d;
	return 0;
}
static struct hw_methods me = { hopen };
API struct hw_module HMI = { .tag = 0x48574d54, .methods = &me };
#endif
