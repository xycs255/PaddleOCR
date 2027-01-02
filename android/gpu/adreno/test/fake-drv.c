// 包装驱动（hal.c）的云端替身：一份源码编成「高通的驱动」、「Turnip」和几个依赖库的空壳。环境变量 AD_FAKE = 要注入的错误。
#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#define API __attribute__((visibility("default")))
#ifdef SHELL
API int SHELL;
#elif defined(WINDOW) /* libnativewindow.so：说缓冲是什么格式 */
API void AHardwareBuffer_describe(const void *b, uint32_t *o) { o[0] = 1440, o[1] = 3168, o[3] = *(const uint32_t *)b; }
API const void *AHardwareBuffer_getNativeHandle(const void *b) { return b; }
#else
static int is(const char *n) { const char *e = getenv("AD_FAKE"); return e && !strcmp(e, n); }

struct hw_device { uint32_t tag, version; void *module; uint64_t reserved[12]; int (*close)(struct hw_device *); };
struct hw_methods { int (*open)(const void *, const char *, struct hw_device **); };
struct hw_module { uint32_t tag; uint16_t api, hal; const char *id, *name, *author; struct hw_methods *methods; void *dso; uint64_t reserved[25]; };
struct native_buffer { VkStructureType sType; const void *pNext; const void *handle; int stride, format, usage; uint64_t usage2[2], usage3; void *ahb; };

/* 测试程序看这些 */
API int drv_instances, drv_devices, drv_stride, drv_busy;
static uintptr_t obj[8];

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
	*o = (VkInstance)&obj[0];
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
	o->driverVersion = 512u << 22 | 800u << 12 | 72;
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
	(void)p, (void)c, (void)a;
	if (is("create"))
		return VK_ERROR_DEVICE_LOST;
	drv_devices++;
	*o = (VkDevice)&obj[2];
	return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL rmdev(VkDevice d, const VkAllocationCallbacks *a) { (void)d, (void)a; drv_devices--; }
static VKAPI_ATTR VkResult VKAPI_CALL image(VkDevice d, const VkImageCreateInfo *c, const VkAllocationCallbacks *a, VkImage *o)
{
	const struct native_buffer *b = c->pNext;
	(void)d, (void)a;
	drv_stride = b ? b->stride : 0;
	*o = (VkImage)1;
	return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL ahb(VkDevice d, const void *b, void *o) { (void)d, (void)b, (void)o; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL alloc(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *o) { (void)d, (void)i, (void)a; *o = (VkDeviceMemory)1; return is("import") ? VK_ERROR_INVALID_EXTERNAL_HANDLE : VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL usage(VkDevice d, VkFormat f, VkImageUsageFlags u, int *o) { (void)d, (void)f, (void)u; *o = 0x10000b00; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL usage4(VkDevice d, const void *i, uint64_t *o) { (void)d, (void)i; *o = 0x0001000010000b00ull; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL release(VkQueue q, uint32_t n, const VkSemaphore *s, VkImage i, int *fd) { (void)q, (void)n, (void)s, (void)i; *fd = -1; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL submit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f) { (void)q, (void)n, (void)s, (void)f; return is("lost") ? VK_ERROR_DEVICE_LOST : is("submit") ? VK_ERROR_INITIALIZATION_FAILED : VK_SUCCESS; }

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gdpa(VkDevice d, const char *n);
static const struct { const char *n; PFN_vkVoidFunction f; } fn[] = {
#define F(n, f) { "vk" #n, (PFN_vkVoidFunction)f }
	F(CreateInstance, create), F(EnumerateInstanceExtensionProperties, exts), F(DestroyInstance, destroy), F(EnumeratePhysicalDevices, phys),
	F(GetPhysicalDeviceProperties, props), F(GetPhysicalDeviceProperties2KHR, props2), F(GetPhysicalDeviceFeatures2, feats2), F(GetPhysicalDeviceQueueFamilyProperties, qfam), F(GetPhysicalDeviceQueueFamilyProperties2KHR, qfam2), F(EnumerateDeviceExtensionProperties, dexts),
	F(CreateDevice, mkdev), F(DestroyDevice, rmdev), F(GetDeviceProcAddr, gdpa), F(CreateImage, image), F(GetSwapchainGrallocUsageANDROID, usage),
	F(GetSwapchainGrallocUsage4ANDROID, usage4), F(QueueSignalReleaseImageANDROID, release), F(QueueSubmit, submit), F(GetAndroidHardwareBufferPropertiesANDROID, ahb), F(AllocateMemory, alloc),
};
static PFN_vkVoidFunction find(const char *n)
{
	for (size_t i = 0; i < sizeof(fn) / sizeof(fn[0]); i++)
		if (!strcmp(fn[i].n, n))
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
