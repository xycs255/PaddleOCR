// 包装的 Vulkan 驱动：盖在 /vendor/lib64/hw/vulkan.ranchu.so 上，先用手机自带的高通驱动，不行就在这个进程里当场换成 Turnip。设计见 ../../docs/gpu-adreno.md 第 4 节。
//
// 打开模块时（zygote 里也会发生）只加载库，不碰显卡。第一次建 VkInstance 时才决定用谁：高通的实例、设备都建得起来，名字也对，这个进程从此就用它；
// 哪一步不成就写一行原因，改用 Turnip，应用看不出来。定下以后不再换：已经在用的时候出错（device lost）只记下来，由 App 决定下次开机用谁。
//
// 写给 App 的行（/dev/kgsl-3d0 的 write，内核印成「kgslpt: note of pid …: …」，一次打开 4 行、总共 10 秒 8 行，所以只写要紧的；App 的 GpuAdreno.java 认它们）：
//   vmadreno: <进程> ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830     只有 surfaceflinger 写
//   vmadreno: <进程> ok=cxx,gsl,… fail=<步骤> r=<VkResult> why=…            这个进程改用 Turnip 了
//   vmadreno: <进程> buf 1440x3168 fmt=1 stride=1472                        surfaceflinger 的第一块缓冲
//   vmadreno: <进程> firstframe                                             surfaceflinger 拿到缓冲以后第一次提交成功
//   vmadreno: <进程> lost at=QueueSubmit                                    device lost，每个进程一次
//   vmadreno: <进程> submit r=-3                                            提交（或交出画面时的那次）没成，每个进程最多 4 行
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include "shim.h"

#ifndef KGSL
#define KGSL "/dev/kgsl-3d0"
#endif
/* vinit 把库放进其中一个（vinit.c 的 ADRENO_DIRS，同样的次序） */
#ifndef DIRS
#define DIRS "/vendor/lib64/soundfx", "/vendor/lib64/mediadrm", "/vendor/lib64/mediacas"
#endif
#define TURNIP_SO "libvulkan_vm.so"
#ifndef WINDOW_SO
#define WINDOW_SO "libnativewindow.so"
#endif
#define API_MAX VK_API_VERSION_1_1 /* ANGLE 和 hwui 要的是 1.1；往上就要时间线信号量，kgslpt 还不放行 */

/* ---- 安卓的 hardware.h、hwvulkan.h、vk_android_native_buffer.h 里用到的几样 ---- */
struct hw_module;
struct hw_device { uint32_t tag, version; struct hw_module *module; uint64_t reserved[12]; int (*close)(struct hw_device *); };
struct hw_methods { int (*open)(const struct hw_module *, const char *, struct hw_device **); };
struct hw_module { uint32_t tag; uint16_t api, hal; const char *id, *name, *author; struct hw_methods *methods; void *dso; uint64_t reserved[32 - 7]; };
struct vk_hal { struct hw_device common; PFN_vkEnumerateInstanceExtensionProperties extensions; PFN_vkCreateInstance create; PFN_vkGetInstanceProcAddr gipa; };
_Static_assert(sizeof(struct hw_device) == 120 && offsetof(struct hw_module, methods) == 32 && offsetof(struct vk_hal, gipa) == 136, "HAL 的布局");
#define TAG4(a, b, c, d) ((uint32_t)(a) << 24 | (b) << 16 | (c) << 8 | (d))

#define ST_NATIVE_BUFFER ((VkStructureType)1000010000)
struct native_buffer { VkStructureType sType; const void *pNext; const void *handle; int stride, format, usage; uint64_t usage2[2], usage3; void *ahb; };
typedef VkResult (VKAPI_PTR *PFN_vkGetSwapchainGrallocUsageANDROID)(VkDevice, VkFormat, VkImageUsageFlags, int *);
typedef VkResult (VKAPI_PTR *PFN_vkGetSwapchainGrallocUsage2ANDROID)(VkDevice, VkFormat, VkImageUsageFlags, VkFlags, uint64_t *, uint64_t *);
typedef VkResult (VKAPI_PTR *PFN_vkGetSwapchainGrallocUsage3ANDROID)(VkDevice, const void *, uint64_t *);
typedef PFN_vkGetSwapchainGrallocUsage3ANDROID PFN_vkGetSwapchainGrallocUsage4ANDROID;
typedef VkResult (VKAPI_PTR *PFN_vkAcquireImageANDROID)(VkDevice, VkImage, int, VkSemaphore, VkFence);
typedef VkResult (VKAPI_PTR *PFN_vkQueueSignalReleaseImageANDROID)(VkQueue, uint32_t, const VkSemaphore *, VkImage, int *);
/* gralloc 用途里归厂商自己定的位（高通的 UBWC 在里面），ranchu 不认 */
#define VENDOR_USAGE 0xffff0000f0000000ull

/* ---- 日志 ---- */
static char proc[64];
static bool is_sf;

static void who(void)
{
	char b[256];
	int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
	ssize_t n = fd < 0 ? -1 : read(fd, b, sizeof(b) - 1);
	const char *s;

	if (fd >= 0)
		close(fd);
	b[n < 0 ? 0 : n] = 0;
	s = strrchr(b, '/') ? strrchr(b, '/') + 1 : b;
	snprintf(proc, sizeof(proc), "%.60s", *s ? s : "?");
	for (char *p = proc; *p; p++)
		if (*p == ' ')
			*p = '_';
	is_sf = !strcmp(proc, "surfaceflinger");
}

__attribute__((format(printf, 1, 2))) static void say(const char *f, ...)
{
	char b[300];
	int n = snprintf(b, sizeof(b), "vmadreno: %s ", proc), fd;
	va_list a;

	va_start(a, f);
	vsnprintf(b + n, sizeof(b) - (size_t)n, f, a);
	va_end(a);
	__android_log_write(ANDROID_LOG_WARN, "vmadreno", b);
	fd = open(KGSL, O_RDWR | O_CLOEXEC);
	if (fd < 0)
		return;
	if (write(fd, b, strlen(b)) < 0) { /* 内核不认就只在 logcat 里 */ }
	close(fd);
}

static void lost(const char *at, VkResult r)
{
	static atomic_flag said = ATOMIC_FLAG_INIT;

	if (r == VK_ERROR_DEVICE_LOST && !atomic_flag_test_and_set(&said))
		say("lost at=%s", at);
}

/* 提交不成：画面会停住或缺一块，可是应用多半不说。r 就是驱动的回答 */
static void submitted(VkResult r)
{
	static atomic_int n;

	if (r && atomic_fetch_add(&n, 1) < 4)
		say("submit r=%d", r);
}

/* ---- 加载 ---- */
/* 先后有讲究：后面的按 soname 找前面的（它们都不在链接器会去找的目录里），gsl 是其余几个的底 */
static const struct lib { const char *step, *file; } libs[] = {
	{ "cxx", "libvmqcxx.so" }, { "gsl", "libgsl.so" }, { "utils", "libadreno_utils.so" }, { "glnext", "libllvm-glnext.so" }, { "qgl", "libllvm-qgl.so" },
	{ "stub", "libmapperutils.so" }, { "stub", "vendor.qti.hardware.display.mapperextensions@1.1.so" }, { "stub", "vendor.qti.hardware.display.mapper@2.0.so" },
	{ "stub", "vendor.qti.hardware.display.mapper@3.0.so" }, { "stub", "vendor.qti.hardware.display.mapper@4.0.so" },
	{ "mapper", "mapper.qti.so" }, { "adreno", "vulkan.adreno.so" },
};
static struct vk_hal *ad, *tu;
static char done[128], bad[32], why[192]; /* 做完的步骤；没成的那一步和原因 */
static VkResult bad_r;
static int (*shim_info)(const void *, struct vmshim_buf *);
static void (*shim_end)(void);

static void did(const char *step)
{
	size_t n = strlen(done), k = strlen(step);

	if (n >= k && !strcmp(done + n - k, step))
		return; /* 几个空壳算一步 */
	snprintf(done + n, sizeof(done) - n, "%s%s", n ? "," : "", step);
}

static bool fail(const char *step, VkResult r, const char *text)
{
	snprintf(bad, sizeof(bad), "%s", step);
	snprintf(why, sizeof(why), "%s", text ? text : "");
	bad_r = r;
	return false;
}

static struct vk_hal *hal_of(void *h)
{
	struct hw_module *m = h ? dlsym(h, "HMI") : NULL;
	struct hw_device *d = NULL;

	if (!m || m->tag != TAG4('H', 'W', 'M', 'T') || !m->methods || !m->methods->open || m->methods->open(m, "vk0", &d) || !d)
		return NULL;
	return (struct vk_hal *)d;
}

static bool load_adreno(const char *dir)
{
	char p[256];
	void *h = NULL;

	for (size_t i = 0; i < sizeof(libs) / sizeof(libs[0]); i++) {
		snprintf(p, sizeof(p), "%s/%s", dir, libs[i].file);
		h = dlopen(p, RTLD_NOW | RTLD_LOCAL);
		if (!h)
			return fail(libs[i].step, 0, dlerror());
		if (!strcmp(libs[i].step, "mapper")) {
			shim_info = (int (*)(const void *, struct vmshim_buf *))dlsym(h, "vmshim_info");
			shim_end = (void (*)(void))dlsym(h, "vmshim_end");
			if (!shim_info || !shim_end)
				return fail("mapper", 0, "not ours");
		}
		did(libs[i].step);
	}
	ad = hal_of(h);
	if (!ad)
		return fail("hmi", 0, NULL);
	did("hmi");
	return true;
}

static void load(void)
{
	static const char *const dirs[] = { DIRS };
	char p[256];

	who();
	for (size_t i = 0; i < sizeof(dirs) / sizeof(dirs[0]) && !tu; i++) {
		snprintf(p, sizeof(p), "%s/%s", dirs[i], TURNIP_SO);
		if (access(p, F_OK))
			continue;
		tu = hal_of(dlopen(p, RTLD_NOW | RTLD_LOCAL));
		load_adreno(dirs[i]);
		return;
	}
	fail("dir", 0, NULL);
}

static pthread_once_t once = PTHREAD_ONCE_INIT;

/* ---- 高通驱动的入口里要改一改的 ---- */
#define HOOKS(X) \
	X(GetDeviceProcAddr) X(CreateDevice) X(GetPhysicalDeviceProperties) X(GetPhysicalDeviceProperties2) X(GetPhysicalDeviceFeatures2) \
	X(GetPhysicalDeviceQueueFamilyProperties) X(GetPhysicalDeviceQueueFamilyProperties2) \
	X(EnumerateDeviceExtensionProperties) X(GetPhysicalDeviceExternalBufferProperties) X(GetPhysicalDeviceImageFormatProperties2) \
	X(CreateImage) X(AllocateMemory) X(BindImageMemory) X(BindImageMemory2) X(GetAndroidHardwareBufferPropertiesANDROID) X(GetMemoryAndroidHardwareBufferANDROID) \
	X(GetSwapchainGrallocUsageANDROID) X(GetSwapchainGrallocUsage2ANDROID) X(GetSwapchainGrallocUsage3ANDROID) X(GetSwapchainGrallocUsage4ANDROID) \
	X(AcquireImageANDROID) X(QueueSignalReleaseImageANDROID) X(QueueSubmit) X(QueueSubmit2) X(QueueWaitIdle) X(DeviceWaitIdle) X(WaitForFences) X(GetFenceStatus)
#define X(n) static _Atomic(PFN_vk##n) r_##n;
HOOKS(X)
#undef X
#define REAL(n) atomic_load_explicit(&r_##n, memory_order_acquire)
#define HOOK(ret, n) static VKAPI_ATTR ret VKAPI_CALL h_##n

static PFN_vkVoidFunction hook(const char *name, PFN_vkVoidFunction real);

HOOK(PFN_vkVoidFunction, GetDeviceProcAddr)(VkDevice d, const char *name)
{
	return hook(name, REAL(GetDeviceProcAddr)(d, name));
}

HOOK(VkResult, CreateDevice)(VkPhysicalDevice p, const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *al, VkDevice *out)
{
	static atomic_flag said = ATOMIC_FLAG_INIT;
	VkResult r = REAL(CreateDevice)(p, ci, al, out);

	if (r && !atomic_flag_test_and_set(&said))
		say("device r=%d", r);
	return r;
}

static void cap(VkPhysicalDeviceProperties *p)
{
	if (p->apiVersion >= VK_API_VERSION_1_2)
		p->apiVersion = API_MAX | VK_API_VERSION_PATCH(p->apiVersion);
}

HOOK(void, GetPhysicalDeviceProperties)(VkPhysicalDevice p, VkPhysicalDeviceProperties *o)
{
	REAL(GetPhysicalDeviceProperties)(p, o);
	cap(o);
}

HOOK(void, GetPhysicalDeviceProperties2)(VkPhysicalDevice p, VkPhysicalDeviceProperties2 *o)
{
	REAL(GetPhysicalDeviceProperties2)(p, o);
	cap(&o->properties);
}

HOOK(void, GetPhysicalDeviceFeatures2)(VkPhysicalDevice p, VkPhysicalDeviceFeatures2 *o)
{
	REAL(GetPhysicalDeviceFeatures2)(p, o);
	for (VkBaseOutStructure *s = o->pNext; s; s = s->pNext) {
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES)
			((VkPhysicalDeviceTimelineSemaphoreFeatures *)s)->timelineSemaphore = VK_FALSE;
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
			((VkPhysicalDeviceVulkan12Features *)s)->timelineSemaphore = VK_FALSE;
		/* 受保护的内存 kgslpt 不给。ANGLE 见到有就建受保护的队列，那样设备都建不起来 */
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROTECTED_MEMORY_FEATURES)
			((VkPhysicalDeviceProtectedMemoryFeatures *)s)->protectedMemory = VK_FALSE;
		if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES)
			((VkPhysicalDeviceVulkan11Features *)s)->protectedMemory = VK_FALSE;
	}
}

HOOK(void, GetPhysicalDeviceQueueFamilyProperties)(VkPhysicalDevice p, uint32_t *n, VkQueueFamilyProperties *o)
{
	REAL(GetPhysicalDeviceQueueFamilyProperties)(p, n, o);
	for (uint32_t i = 0; o && i < *n; i++)
		o[i].queueFlags &= ~(VkQueueFlags)VK_QUEUE_PROTECTED_BIT;
}

HOOK(void, GetPhysicalDeviceQueueFamilyProperties2)(VkPhysicalDevice p, uint32_t *n, VkQueueFamilyProperties2 *o)
{
	REAL(GetPhysicalDeviceQueueFamilyProperties2)(p, n, o);
	for (uint32_t i = 0; o && i < *n; i++)
		o[i].queueFamilyProperties.queueFlags &= ~(VkQueueFlags)VK_QUEUE_PROTECTED_BIT;
}

/* 时间线信号量在内核里是另外一套命令，kgslpt 不放行：藏起来，大家就走老办法 */
static bool hidden(const char *ext)
{
	return !strcmp(ext, VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME);
}

HOOK(VkResult, EnumerateDeviceExtensionProperties)(VkPhysicalDevice p, const char *layer, uint32_t *n, VkExtensionProperties *o)
{
	VkExtensionProperties e[512];
	uint32_t k = 512, got = 0;
	VkResult r;

	if (layer)
		return REAL(EnumerateDeviceExtensionProperties)(p, layer, n, o);
	r = REAL(EnumerateDeviceExtensionProperties)(p, NULL, &k, e);
	if (r < 0)
		return r;
	r = VK_SUCCESS;
	for (uint32_t i = 0; i < k; i++) {
		if (hidden(e[i].extensionName))
			continue;
		if (o && got == *n)
			return VK_INCOMPLETE;
		if (o)
			o[got] = e[i];
		got++;
	}
	*n = got;
	return r;
}

/* 当缓冲用（不是当图片）的 AHardwareBuffer 没有 ColorBuffer，/dev/vmbuf 给不出来 */
HOOK(void, GetPhysicalDeviceExternalBufferProperties)(VkPhysicalDevice p, const VkPhysicalDeviceExternalBufferInfo *i, VkExternalBufferProperties *o)
{
	REAL(GetPhysicalDeviceExternalBufferProperties)(p, i, o);
	if (i->handleType == VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID)
		memset(&o->externalMemoryProperties, 0, sizeof(o->externalMemoryProperties));
}

HOOK(VkResult, GetPhysicalDeviceImageFormatProperties2)(VkPhysicalDevice p, const VkPhysicalDeviceImageFormatInfo2 *i, VkImageFormatProperties2 *o)
{
	VkResult r = REAL(GetPhysicalDeviceImageFormatProperties2)(p, i, o);

	for (VkBaseOutStructure *s = r ? NULL : o->pNext; s; s = s->pNext)
		if (s->sType == VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_USAGE_ANDROID)
			((VkAndroidHardwareBufferUsageANDROID *)s)->androidHardwareBufferUsage &= ~VENDOR_USAGE;
	return r;
}

/* 每次驱动可能去问过缓冲以后：借出去的 fd 收回来 */
static VkResult back(VkResult r)
{
	shim_end();
	return r;
}

/* 第一块缓冲、第一帧。图形服务那边没有交换链：ANGLE 把每块缓冲当 AHardwareBuffer 导入再提交，所以两条路都要看 */
static atomic_bool have_buf;

/* r = 驱动的回答，e = mapper.qti.so 的。已经有能用的了、或者只是格式不认（-7），就是「ahb」：只写进摘要，不算它不行 */
static void buffer(uint32_t w, uint32_t h, int fmt, VkResult r, int e, uint32_t stride)
{
	static atomic_flag said_odd = ATOMIC_FLAG_INIT, said_bad = ATOMIC_FLAG_INIT;
	const bool odd = atomic_load(&have_buf) || e == -7;

	if (!r && !e) {
		if (is_sf && !atomic_exchange(&have_buf, true))
			say("buf %ux%u fmt=%d stride=%u", w, h, fmt, stride);
	} else if (!atomic_flag_test_and_set(odd ? &said_odd : &said_bad)) {
		say("%s %ux%u r=%d mapper=%d fmt=%d", odd ? "ahb" : "image", w, h, r, e, fmt);
	}
}

static void frame(void)
{
	static atomic_flag said = ATOMIC_FLAG_INIT;

	if (atomic_load(&have_buf) && !atomic_flag_test_and_set(&said))
		say("firstframe");
}

struct ahb { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, r0; uint64_t r1; }; /* AHardwareBuffer_Desc */
static void (*ahb_describe)(const struct AHardwareBuffer *, struct ahb *);
static const void *(*ahb_handle)(const struct AHardwareBuffer *);

/* 不能用 RTLD_DEFAULT 找：链接器只看带 RTLD_GLOBAL 的和我们自己依赖的，两样里都没有它们。驱动本来就要这个库，已经在了 */
static void ahb_find(void)
{
	void *nw = dlopen(WINDOW_SO, RTLD_NOW | RTLD_LOCAL);

	if (!nw)
		return;
	ahb_describe = (void (*)(const struct AHardwareBuffer *, struct ahb *))dlsym(nw, "AHardwareBuffer_describe");
	ahb_handle = (const void *(*)(const struct AHardwareBuffer *))dlsym(nw, "AHardwareBuffer_getNativeHandle");
}

static struct ahb ahb_desc(const struct AHardwareBuffer *b)
{
	static pthread_once_t found = PTHREAD_ONCE_INIT;
	struct ahb d = { .format = 0 };

	pthread_once(&found, ahb_find);
	if (ahb_describe)
		ahb_describe(b, &d);
	return d;
}

static void ahb_said(const struct AHardwareBuffer *b, const struct ahb *d, VkResult r)
{
	const void *h = ahb_handle ? ahb_handle(b) : NULL;
	struct vmshim_buf v = { .stride = d->stride };
	int e = h ? shim_info(h, &v) : 0;

	buffer(d->width, d->height, (int)d->format, r, e, v.stride);
}

/*
 * 交换链的图片。分配时说的行宽是图片的宽（1440），宿主那块真正的是 1472：驱动拿到的要是真的。
 * 那一节里有运行时才有的句柄，所以一定在可写的内存里，又只有调用的人自己用：改一下，用完改回去。
 */
HOOK(VkResult, CreateImage)(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *al, VkImage *out)
{
	struct native_buffer *b = NULL;
	struct vmshim_buf v;
	int was = 0, e = 0;
	VkResult r;

	for (const VkBaseInStructure *s = ci->pNext; s && !b; s = s->pNext)
		if (s->sType == ST_NATIVE_BUFFER)
			b = (struct native_buffer *)(uintptr_t)s;
	if (!b || !b->handle) /* handle 是空的：只是先问问，真的那块绑定时才来 */
		return back(REAL(CreateImage)(d, ci, al, out));
	e = shim_info(b->handle, &v);
	was = b->stride;
	if (!e)
		b->stride = (int)v.stride;
	r = REAL(CreateImage)(d, ci, al, out);
	b->stride = was;
	buffer(ci->extent.width, ci->extent.height, b->format, r, e, e ? 0 : v.stride);
	return back(r);
}

HOOK(VkResult, AllocateMemory)(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *al, VkDeviceMemory *o)
{
	VkResult r = back(REAL(AllocateMemory)(d, i, al, o));

	for (const VkBaseInStructure *s = i->pNext; s; s = s->pNext)
		if (s->sType == VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID && (r || (is_sf && !atomic_load(&have_buf)))) {
			const struct AHardwareBuffer *b = ((const VkImportAndroidHardwareBufferInfoANDROID *)s)->buffer;
			const struct ahb desc = ahb_desc(b);

			ahb_said(b, &desc, r);
		}
	return r;
}
HOOK(VkResult, BindImageMemory)(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o) { return back(REAL(BindImageMemory)(d, i, m, o)); }
HOOK(VkResult, BindImageMemory2)(VkDevice d, uint32_t n, const VkBindImageMemoryInfo *i) { return back(REAL(BindImageMemory2)(d, n, i)); }
HOOK(VkResult, GetMemoryAndroidHardwareBufferANDROID)(VkDevice d, const VkMemoryGetAndroidHardwareBufferInfoANDROID *i, struct AHardwareBuffer **o) { return back(REAL(GetMemoryAndroidHardwareBufferANDROID)(d, i, o)); }

HOOK(VkResult, GetAndroidHardwareBufferPropertiesANDROID)(VkDevice d, const struct AHardwareBuffer *b, VkAndroidHardwareBufferPropertiesANDROID *o)
{
	const struct ahb desc = ahb_desc(b);
	VkResult r;

	if (desc.format == 0x21) /* BLOB */
		return VK_ERROR_INVALID_EXTERNAL_HANDLE;
	r = back(REAL(GetAndroidHardwareBufferPropertiesANDROID)(d, b, o));
	if (r)
		ahb_said(b, &desc, r);
	return r;
}

HOOK(VkResult, GetSwapchainGrallocUsageANDROID)(VkDevice d, VkFormat f, VkImageUsageFlags u, int *o)
{
	VkResult r = REAL(GetSwapchainGrallocUsageANDROID)(d, f, u, o);

	if (!r)
		*o &= (int)~(uint32_t)VENDOR_USAGE;
	return r;
}
HOOK(VkResult, GetSwapchainGrallocUsage2ANDROID)(VkDevice d, VkFormat f, VkImageUsageFlags u, VkFlags s, uint64_t *c, uint64_t *p)
{
	VkResult r = REAL(GetSwapchainGrallocUsage2ANDROID)(d, f, u, s, c, p);

	if (!r)
		*c &= ~VENDOR_USAGE, *p &= ~VENDOR_USAGE;
	return r;
}
HOOK(VkResult, GetSwapchainGrallocUsage3ANDROID)(VkDevice d, const void *i, uint64_t *o)
{
	VkResult r = REAL(GetSwapchainGrallocUsage3ANDROID)(d, i, o);

	if (!r)
		*o &= ~VENDOR_USAGE;
	return r;
}
HOOK(VkResult, GetSwapchainGrallocUsage4ANDROID)(VkDevice d, const void *i, uint64_t *o)
{
	VkResult r = REAL(GetSwapchainGrallocUsage4ANDROID)(d, i, o);

	if (!r)
		*o &= ~VENDOR_USAGE;
	return r;
}

static VkResult watch(const char *at, VkResult r)
{
	lost(at, r);
	return r;
}

static VkResult watch_submit(const char *at, VkResult r)
{
	lost(at, r);
	submitted(r);
	if (!r)
		frame();
	return r;
}

HOOK(VkResult, AcquireImageANDROID)(VkDevice d, VkImage i, int fd, VkSemaphore s, VkFence f) { return watch("AcquireImage", REAL(AcquireImageANDROID)(d, i, fd, s, f)); }
HOOK(VkResult, QueueSignalReleaseImageANDROID)(VkQueue q, uint32_t n, const VkSemaphore *s, VkImage i, int *fd)
{
	return watch_submit("SignalRelease", REAL(QueueSignalReleaseImageANDROID)(q, n, s, i, fd));
}
HOOK(VkResult, QueueSubmit)(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f)
{
	return watch_submit("QueueSubmit", REAL(QueueSubmit)(q, n, s, f));
}
HOOK(VkResult, QueueSubmit2)(VkQueue q, uint32_t n, const VkSubmitInfo2 *s, VkFence f)
{
	return watch_submit("QueueSubmit2", REAL(QueueSubmit2)(q, n, s, f));
}
HOOK(VkResult, QueueWaitIdle)(VkQueue q) { return watch("QueueWaitIdle", REAL(QueueWaitIdle)(q)); }
HOOK(VkResult, DeviceWaitIdle)(VkDevice d) { return watch("DeviceWaitIdle", REAL(DeviceWaitIdle)(d)); }
HOOK(VkResult, WaitForFences)(VkDevice d, uint32_t n, const VkFence *f, VkBool32 all, uint64_t t) { return watch("WaitForFences", REAL(WaitForFences)(d, n, f, all, t)); }
HOOK(VkResult, GetFenceStatus)(VkDevice d, VkFence f) { return watch("GetFenceStatus", REAL(GetFenceStatus)(d, f)); }

/* 驱动没有这个函数就还是没有。带 KHR 后缀的是同一个 */
static PFN_vkVoidFunction hook(const char *name, PFN_vkVoidFunction real)
{
	size_t n = strlen(name);

	if (!real)
		return NULL;
	if (n > 3 && !strcmp(name + n - 3, "KHR"))
		n -= 3;
#define X(f) \
	if (n == sizeof("vk" #f) - 1 && !memcmp(name, "vk" #f, n)) { \
		atomic_store_explicit(&r_##f, (PFN_vk##f)real, memory_order_release); \
		return (PFN_vkVoidFunction)h_##f; \
	}
	HOOKS(X)
#undef X
	return real;
}

/* ---- 用谁 ---- */
enum { UNKNOWN, ADRENO, TURNIP };
static int side;             /* mu 管 */
static atomic_int side_now;  /* 给 GetInstanceProcAddr：不拿锁 */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;

static bool zygote(void)
{
	who(); /* 应用是从 zygote 分出来以后才改名的 */
	return strstr(proc, "zygote") != NULL;
}

/* 高通的实例建好了：认一认设备，再建一个设备试试 */
static bool try_device(VkInstance in)
{
#define GET(n) PFN_vk##n n = (PFN_vk##n)ad->gipa(in, "vk" #n)
	GET(EnumeratePhysicalDevices);
	GET(GetPhysicalDeviceProperties);
	GET(CreateDevice);
	GET(DestroyDevice);
#undef GET
	VkPhysicalDevice pd = VK_NULL_HANDLE;
	VkPhysicalDeviceProperties p;
	VkDevice d = VK_NULL_HANDLE;
	uint32_t n = 1;
	const float one = 1;
	const VkDeviceQueueCreateInfo q = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1, .pQueuePriorities = &one };
	const VkDeviceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1, .pQueueCreateInfos = &q };
	VkResult r;

	if (!EnumeratePhysicalDevices || !GetPhysicalDeviceProperties || !CreateDevice || !DestroyDevice)
		return fail("entry", 0, NULL);
	r = EnumeratePhysicalDevices(in, &n, &pd);
	if (r < 0 || !n || !pd)
		return fail("device", r, n ? NULL : "none");
	GetPhysicalDeviceProperties(pd, &p);
	/* libgsl 找不到设备节点时会悄悄换一个空的，什么都说成功 */
	if (!strstr(p.deviceName, "Adreno") || strstr(p.deviceName, "Turnip"))
		return fail("name", 0, p.deviceName);
	r = CreateDevice(pd, &ci, NULL, &d);
	if (r || !d)
		return fail("create", r, NULL);
	DestroyDevice(d, NULL);
	if (is_sf)
		say("ok=all v=%u.%u.%u api=%u.%u device=%.64s", p.driverVersion >> 22, VK_API_VERSION_MINOR(p.driverVersion), VK_API_VERSION_PATCH(p.driverVersion),
		    VK_API_VERSION_MAJOR(p.apiVersion), VK_API_VERSION_MINOR(p.apiVersion), p.deviceName);
	return true;
}

static bool try_adreno(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *al, VkInstance *out)
{
	PFN_vkDestroyInstance destroy;
	VkResult r;

	if (bad[0] || !ad)
		return false;
	r = ad->create(ci, al, out);
	if (r)
		return fail("instance", r, NULL);
	did("instance");
	if (try_device(*out))
		return true;
	destroy = (PFN_vkDestroyInstance)ad->gipa(*out, "vkDestroyInstance");
	if (destroy)
		destroy(*out, al);
	*out = VK_NULL_HANDLE;
	return false;
}

static VKAPI_ATTR VkResult VKAPI_CALL create_instance(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *al, VkInstance *out)
{
	VkResult r;
	int s;

	pthread_mutex_lock(&mu);
	/* zygote 里不决定：不在那儿打开显卡，也不替以后的应用定 */
	s = side ? side : zygote() ? TURNIP : UNKNOWN;
	if (!s) {
		if (try_adreno(ci, al, out)) {
			side = ADRENO;
			atomic_store(&side_now, side);
			pthread_mutex_unlock(&mu);
			return VK_SUCCESS;
		}
		s = side = TURNIP;
		atomic_store(&side_now, side);
		say("ok=%s fail=%s r=%d why=%.160s", done, bad, bad_r, why);
	}
	pthread_mutex_unlock(&mu);
	if (s == ADRENO)
		return ad->create(ci, al, out);
	r = tu ? tu->create(ci, al, out) : VK_ERROR_INITIALIZATION_FAILED;
	return r;
}

/* 还没决定用谁的时候就有人来问：两边都有的才算有，这样后来换成谁都不会少。已经决定了的也一样答，前后才一致 */
static VKAPI_ATTR VkResult VKAPI_CALL extensions(const char *layer, uint32_t *n, VkExtensionProperties *o)
{
	VkExtensionProperties a[128], t[128];
	uint32_t na = 128, nt = 128, got = 0;

	if (!tu)
		return VK_ERROR_INITIALIZATION_FAILED;
	if (layer || !ad || zygote())
		return tu->extensions(layer, n, o);
	if (tu->extensions(NULL, &nt, t) < 0 || ad->extensions(NULL, &na, a) < 0)
		return tu->extensions(NULL, n, o);
	for (uint32_t i = 0; i < nt; i++) {
		uint32_t k = 0;

		while (k < na && strcmp(t[i].extensionName, a[k].extensionName))
			k++;
		if (k == na)
			continue;
		if (o && got == *n)
			return VK_INCOMPLETE;
		if (o) {
			o[got] = t[i];
			if (a[k].specVersion < o[got].specVersion)
				o[got].specVersion = a[k].specVersion;
		}
		got++;
	}
	*n = got;
	return VK_SUCCESS;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gipa(VkInstance in, const char *name)
{
	if (!name)
		return NULL;
	if (!strcmp(name, "vkCreateInstance"))
		return (PFN_vkVoidFunction)create_instance;
	if (!strcmp(name, "vkEnumerateInstanceExtensionProperties"))
		return (PFN_vkVoidFunction)extensions;
	if (!strcmp(name, "vkGetInstanceProcAddr"))
		return (PFN_vkVoidFunction)gipa;
	if (in && atomic_load(&side_now) == ADRENO)
		return hook(name, ad->gipa(in, name));
	return tu ? tu->gipa(in, name) : NULL;
}

/* ---- 安卓的 HAL 模块 ---- */
static int hal_close(struct hw_device *d)
{
	(void)d;
	return 0;
}

static struct hw_methods methods;
SHIM_API struct hw_module HMI = { .tag = TAG4('H', 'W', 'M', 'T'), .api = 1, .id = "vulkan", .name = "vm: the phone's Adreno driver, or Turnip", .author = "vm", .methods = &methods };

static int hal_open(const struct hw_module *m, const char *id, struct hw_device **out)
{
	static struct vk_hal hal;

	(void)m;
	if (strcmp(id, "vk0"))
		return -ENODEV;
	pthread_once(&once, load);
	if (!tu && !ad)
		return -ENODEV;
	hal = (struct vk_hal){ { TAG4('H', 'W', 'D', 'T'), 1u << 16, &HMI, { 0 }, hal_close }, extensions, create_instance, gipa };
	*out = &hal.common;
	return 0;
}
static struct hw_methods methods = { hal_open };
