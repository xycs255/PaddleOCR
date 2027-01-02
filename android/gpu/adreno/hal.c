// 包装的 Vulkan 驱动：盖在 /vendor/lib64/hw/vulkan.ranchu.so 上，先用手机自带的高通驱动，不行就在这个进程里当场换成 Turnip。设计见 ../../docs/gpu-adreno.md 第 4 节。
//
// 打开模块时（zygote 里也会发生）只加载库，不碰显卡。第一次建 VkInstance 时才决定用谁：高通的实例、设备都建得起来，名字也对，这个进程从此就用它；
// 图形服务还多一步：在一块和画面缓冲一样的内存里真的画一次，再用 CPU 读回来（try_draw）。画错了，到桌面以前就换成 Turnip，不用等人看到黑屏。
// 哪一步不成就写一行原因，改用 Turnip，应用看不出来。定下以后不再换：已经在用的时候出错（device lost）只记下来，由 App 决定下次开机用谁。
//
// 写给 App 的行（/dev/kgsl-3d0 的 write，内核印成「kgslpt: note of pid …: …」，一次打开 4 行、总共 10 秒 8 行，所以只写要紧的；App 的 GpuAdreno.java 认它们）：
//   vmadreno: <进程> ok=all v=512.800.67 api=1.3 draw=ok device=Adreno (TM) 830
//                                                只有 surfaceflinger 写。draw=ok（后面有 :layout: 的：画得对，但驱动报的行距不可信）、bad:<错的像素>/<一共>（不多，照用）、skip:<哪一步>:<错误号>（没试成，照用）
//   vmadreno: <进程> ok=cxx,gsl,… fail=<步骤> r=<VkResult> why=…            这个进程改用 Turnip 了
//                                                两种行里的 map=4.0:<cast|ext|width|fd>：驱动走的是上一代的 mapper 接口（hidl.c），做到哪一步。主力机那一代不走，没有这一段
//                                                步骤 pitch、draw 只有 surfaceflinger 有：驱动定的行距不对、试画的一块不对。别的程序不试，所以 App 马上重启，都用 Turnip
//   vmadreno: <进程> buf 1440x3168 fmt=1 stride=1472 pitch=5888/5888 off=0 size=18653184
//                                                surfaceflinger 的第一块缓冲。行距：驱动问完 mapper 以后自己定的 / 缓冲真正的，字节；后两个也是驱动定的
//   vmadreno: <进程> shape …                     同上，后来格式没见过的、或者大得多的（整屏那块），加上第一块最多 6 行
//   vmadreno: <进程> badshape …                  驱动定的和真的不一样：会画歪、画黑。每个进程最多 2 行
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
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#include <linux/dma-buf.h>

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
	{ "stub", "vendor.qti.hardware.display.mapper@3.0.so" },
	{ "mapper", "mapper.qti.so" }, { "mapper4", "vendor.qti.hardware.display.mapper@4.0.so" }, { "adreno", "vulkan.adreno.so" },
};
static struct vk_hal *ad, *tu;
static char done[128], bad[32], why[192]; /* 做完的步骤；没成的那一步和原因 */
static VkResult bad_r;
static int (*shim_info)(const void *, struct vmshim_buf *);
static void (*shim_end)(void);
static int (*shim_test_new)(uint32_t, uint32_t, struct vmshim_test *);
static void (*shim_test_free)(struct vmshim_test *);
static const int *none_left, *hidl; /* vmstub_none、vmshim_hidl；没有就是空 */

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

/* 驱动走了上一代的 mapper 接口（hidl.c）的话，走到哪一步；没走是空串，那几行就和以前一样 */
static const char *via(void)
{
	static const char *const at[] = { "", " map=4.0:cast", " map=4.0:ext", " map=4.0:width", " map=4.0:fd" };
	const int k = hidl ? __atomic_load_n(hidl, __ATOMIC_RELAXED) : 0;

	return at[k < 0 || k > 4 ? 0 : k];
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
		if (strstr(libs[i].file, "mapper@2.0"))
			none_left = dlsym(h, "vmstub_none");
		if (!strcmp(libs[i].step, "mapper4"))
			hidl = dlsym(h, "vmshim_hidl");
		if (!strcmp(libs[i].step, "mapper")) {
			shim_info = (int (*)(const void *, struct vmshim_buf *))dlsym(h, "vmshim_info");
			shim_end = (void (*)(void))dlsym(h, "vmshim_end");
			shim_test_new = (int (*)(uint32_t, uint32_t, struct vmshim_test *))dlsym(h, "vmshim_test_new");
			shim_test_free = (void (*)(struct vmshim_test *))dlsym(h, "vmshim_test_free");
			if (!shim_info || !shim_end || !shim_test_new || !shim_test_free)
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
	X(EnumeratePhysicalDevices) X(DestroyDevice) X(CreateSamplerYcbcrConversion) X(DestroySamplerYcbcrConversion) X(CreateSampler) X(CreateImageView) \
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

/*
 * 安卓 14 和更早的系统画应用里的视频（TextureView）。这些缓冲在宿主上已经是 RGBA，驱动照实答「普通 RGBA」；那时候的 Skia 见到不认识的缓冲格式，
 * 只收「VK_FORMAT_UNDEFINED + 外部格式」的，别的当成不能用（m112 的源码和安卓 14 的 libhwui.so 反汇编查实）。结果：安卓 14 的 hwui 当场 abort，
 * 整个应用闪退（AutoBackendTextureRelease.cpp，崩溃记录里有「Invalid GrBackendFormat」）；11 到 13 没有这一句检查，那一块不画。安卓 15 起的 Skia 没有这一条。
 * 所以只对老系统里界面自己的那个设备（实例的引擎名是 android framework；ANGLE、图形服务、应用自己的都不是）答一个我们编的外部格式，
 * 等它拿着这个号来建转换、图、视图、采样器，再换回不用转换的 RGBA。号里带着驱动原来答的格式。
 */
#define OLD_YUV 0x5955560000000000ull
#define IS_OLD_YUV(v) ((uint64_t)(v) >> 32 == OLD_YUV >> 32)
int android_get_device_api_level(void);
/* hwui 建实例、问设备、建设备是同一个线程里接着做的 */
static _Thread_local VkInstance old_in;
static _Thread_local VkPhysicalDevice old_pd;
/* 安卓 10、11 的一个应用里有两个：画界面的一个，传图片的那个用完就拆、要用再建。以后的版本只有一个 */
static _Atomic(VkDevice) old_dev[8];

static void old_ui(const VkInstanceCreateInfo *ci, VkInstance in)
{
	const VkApplicationInfo *a = ci->pApplicationInfo;

	old_in = NULL;
	old_pd = VK_NULL_HANDLE;
	if (!is_sf && a && a->pEngineName && !strcmp(a->pEngineName, "android framework") && android_get_device_api_level() <= 34)
		old_in = in;
}

/* 设备是拿这里答的去建的。别的实例要是拿到同一个，就不算界面的了 */
HOOK(VkResult, EnumeratePhysicalDevices)(VkInstance in, uint32_t *n, VkPhysicalDevice *o)
{
	VkResult r = REAL(EnumeratePhysicalDevices)(in, n, o);

	if (r >= 0 && o && *n)
		old_pd = in == old_in ? o[0] : VK_NULL_HANDLE;
	return r;
}

/* 记着的设备里的 was 换成 to：一个是空的，就是记上、划掉。没有 was 就什么也不做 */
static bool old_swap(VkDevice was, VkDevice to)
{
	for (size_t k = 0; k < sizeof(old_dev) / sizeof(old_dev[0]); k++) {
		VkDevice v = was;

		if (atomic_compare_exchange_strong(&old_dev[k], &v, to))
			return true;
	}
	return false;
}

/* 拆了就划掉：编号会给后来别人的设备用 */
HOOK(void, DestroyDevice)(VkDevice d, const VkAllocationCallbacks *al)
{
	if (d)
		old_swap(d, VK_NULL_HANDLE);
	REAL(DestroyDevice)(d, al);
}

static void old_answer(VkDevice d, uint32_t hal, VkAndroidHardwareBufferPropertiesANDROID *o)
{
	/* mapper.c 当成 RGBA 的那几种，加上「由系统挑」的 0x22（相机预览）：缓冲自己写的还是 0x22，老 Skia 一样不认识 */
	if ((hal != 0x13 && hal != 0x22 && hal != 0x23 && hal != 0x36 && hal != 0x32315659) || !old_swap(d, d))
		return;
	for (VkBaseOutStructure *s = o->pNext; s; s = s->pNext) {
		VkAndroidHardwareBufferFormatPropertiesANDROID *f = (VkAndroidHardwareBufferFormatPropertiesANDROID *)s;

		if (s->sType != VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID || !f->format)
			continue;
		f->externalFormat = OLD_YUV | (uint32_t)f->format;
		f->format = VK_FORMAT_UNDEFINED;
		/* 没有这一位它就不做平滑 */
		if (f->formatFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT)
			f->formatFeatures |= VK_FORMAT_FEATURE_SAMPLED_IMAGE_YCBCR_CONVERSION_LINEAR_FILTER_BIT;
		f->formatFeatures |= VK_FORMAT_FEATURE_MIDPOINT_CHROMA_SAMPLES_BIT;
		f->samplerYcbcrConversionComponents = (VkComponentMapping){ 0 };
		f->suggestedYcbcrModel = VK_SAMPLER_YCBCR_MODEL_CONVERSION_YCBCR_601; /* 答「不用转换」的话它也不收 */
		f->suggestedYcbcrRange = VK_SAMPLER_YCBCR_RANGE_ITU_NARROW;
		f->suggestedXChromaOffset = f->suggestedYChromaOffset = VK_CHROMA_LOCATION_MIDPOINT;
	}
}

/* 链上我们编的外部格式，没有是 NULL */
static VkExternalFormatANDROID *old_format(const void *next)
{
	for (VkBaseOutStructure *s = (VkBaseOutStructure *)(uintptr_t)next; s; s = s->pNext)
		if (s->sType == VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID && IS_OLD_YUV(((VkExternalFormatANDROID *)s)->externalFormat))
			return (VkExternalFormatANDROID *)s;
	return NULL;
}

HOOK(VkResult, CreateSamplerYcbcrConversion)(VkDevice d, const VkSamplerYcbcrConversionCreateInfo *ci, const VkAllocationCallbacks *al, VkSamplerYcbcrConversion *o)
{
	const VkExternalFormatANDROID *e = old_format(ci->pNext);

	if (!e)
		return REAL(CreateSamplerYcbcrConversion)(d, ci, al, o);
	*o = (VkSamplerYcbcrConversion)(uintptr_t)e->externalFormat;
	return VK_SUCCESS;
}

HOOK(void, DestroySamplerYcbcrConversion)(VkDevice d, VkSamplerYcbcrConversion c, const VkAllocationCallbacks *al)
{
	if (!IS_OLD_YUV((uintptr_t)c))
		REAL(DestroySamplerYcbcrConversion)(d, c, al);
}

/* 假的转换从链上摘掉：*next 改成摘掉以后的头。在中间就改前一个，cut 是改过的地方，用完照 old_back 还回去。返回原来的格式，没有是 0 */
struct cut { VkBaseOutStructure *at, *was; };
static VkFormat old_strip(const void **next, struct cut *c)
{
	VkBaseOutStructure *before = NULL;

	*c = (struct cut){ NULL, NULL };
	for (VkBaseOutStructure *s = (VkBaseOutStructure *)(uintptr_t)*next; s; before = s, s = s->pNext) {
		const uint64_t v = s->sType == VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_INFO ? (uintptr_t)((VkSamplerYcbcrConversionInfo *)s)->conversion : 0;

		if (!IS_OLD_YUV(v))
			continue;
		if (before)
			*c = (struct cut){ before, s }, before->pNext = s->pNext;
		else
			*next = s->pNext;
		return (VkFormat)(uint32_t)v;
	}
	return VK_FORMAT_UNDEFINED;
}
static VkResult old_back(const struct cut *c, VkResult r)
{
	if (c->at)
		c->at->pNext = c->was;
	return r;
}

HOOK(VkResult, CreateSampler)(VkDevice d, const VkSamplerCreateInfo *ci, const VkAllocationCallbacks *al, VkSampler *o)
{
	VkSamplerCreateInfo i = *ci;
	struct cut c;

	old_strip(&i.pNext, &c);
	return old_back(&c, REAL(CreateSampler)(d, &i, al, o));
}

HOOK(VkResult, CreateImageView)(VkDevice d, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *al, VkImageView *o)
{
	VkImageViewCreateInfo i = *ci;
	struct cut c;
	const VkFormat f = old_strip(&i.pNext, &c);

	if (f) {
		i.format = f;
		i.components.a = VK_COMPONENT_SWIZZLE_ONE; /* 视频没有透明度 */
	}
	return old_back(&c, REAL(CreateImageView)(d, &i, al, o));
}

HOOK(VkResult, CreateDevice)(VkPhysicalDevice p, const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *al, VkDevice *out)
{
	static atomic_flag said = ATOMIC_FLAG_INIT;
	VkResult r = REAL(CreateDevice)(p, ci, al, out);

	if (r && !atomic_flag_test_and_set(&said))
		say("device r=%d", r);
	if (!r && p && p == old_pd)
		old_swap(VK_NULL_HANDLE, *out);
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
/* 驱动最后把一张图摆成什么样。排列（线性、分块、压缩）没有哪个函数说得出来，所以线性是 try_draw 照线性读回来证实的 */
static PFN_vkGetImageSubresourceLayout get_layout;

/* 这种缓冲要不要写下来：格式没见过的，或者比写过的都大一倍以上的。第一块往往是 384x384 的小图（v182 的日志），整屏那块也得写到 */
static bool new_kind(int format, uint64_t area)
{
	static pthread_mutex_t m = PTHREAD_MUTEX_INITIALIZER;
	static uint64_t formats, biggest;
	static int lines;
	const uint64_t bit = 1ull << (format & 63);
	bool yes;

	pthread_mutex_lock(&m);
	yes = lines < 6 && (!(formats & bit) || area >= 2 * biggest);
	if (yes) {
		lines++;
		formats |= bit;
		if (area > biggest)
			biggest = area;
	}
	pthread_mutex_unlock(&m);
	return yes;
}

/* 缓冲绑上以后看一眼。v = 缓冲真正的样子 */
static void shape(VkDevice d, VkImage im, uint32_t w, uint32_t h, const struct vmshim_buf *v)
{
	static atomic_int wrong;
	const VkImageSubresource color = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT };
	VkSubresourceLayout l = { .rowPitch = 0 };
	const char *what = NULL;

	if (!get_layout)
		return;
	get_layout(d, im, &color, &l);
	if (l.rowPitch != v->pitch || l.offset) {
		if (atomic_fetch_add(&wrong, 1) < 2)
			what = "badshape";
	} else if (is_sf && new_kind(v->format, (uint64_t)w * h)) {
		what = atomic_exchange(&have_buf, true) ? "shape" : "buf";
	}
	if (what)
		say("%s %ux%u fmt=%d stride=%u pitch=%llu/%u off=%llu size=%llu", what, w, h, v->format, v->stride, (unsigned long long)l.rowPitch, v->pitch,
		    (unsigned long long)l.offset, (unsigned long long)l.size);
}

/* 缓冲用不了。r = 驱动的回答，e = mapper.qti.so 的。已经有能用的了、或者只是格式不认（-7），就是「ahb」：只写进摘要，不算它不行 */
static void unusable(uint32_t w, uint32_t h, int fmt, VkResult r, int e)
{
	static atomic_flag said_odd = ATOMIC_FLAG_INIT, said_bad = ATOMIC_FLAG_INIT;
	const bool odd = atomic_load(&have_buf) || e == -7;

	if (!atomic_flag_test_and_set(odd ? &said_odd : &said_bad))
		say("%s %ux%u r=%d mapper=%d fmt=%d", odd ? "ahb" : "image", w, h, r, e, fmt);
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

/* 导入了、还没绑上的图：绑上以后才看得到驱动定的行距。键是图，满了就盖掉最早的 */
static struct waiting { VkImage im; uint32_t w, h; struct vmshim_buf v; } waiting[32];
static pthread_mutex_t waiting_mu = PTHREAD_MUTEX_INITIALIZER;

/* 一块 AHardwareBuffer，r = 驱动导入它的回答，im = 给哪张图用的（可以不知道） */
static void ahb_said(const struct AHardwareBuffer *b, VkImage im, VkResult r)
{
	static unsigned next;
	const struct ahb a = ahb_desc(b);
	const void *h = ahb_handle ? ahb_handle(b) : NULL;
	struct waiting w = { .im = im, .w = a.width, .h = a.height };
	int e = h ? shim_info(h, &w.v) : 0;
	unsigned k = 0;

	if (r || e) {
		unusable(a.width, a.height, (int)a.format, r, e);
		return;
	}
	if (!h)
		return;
	if (!im) { /* 不知道给哪张图用，就问不出驱动定的 */
		if (is_sf && !atomic_exchange(&have_buf, true))
			say("buf %ux%u fmt=%d stride=%u pitch=?/%u", w.w, w.h, w.v.format, w.v.stride, w.v.pitch);
		return;
	}
	pthread_mutex_lock(&waiting_mu);
	while (k < 32 && waiting[k].im != im)
		k++;
	waiting[k < 32 ? k : next++ % 32] = w;
	pthread_mutex_unlock(&waiting_mu);
}

/* 记着的取出来、划掉。没有的 im 是空的 */
static struct waiting take(VkImage im)
{
	struct waiting w = { .im = VK_NULL_HANDLE };

	pthread_mutex_lock(&waiting_mu);
	for (int k = 0; im && k < 32; k++)
		if (waiting[k].im == im) {
			w = waiting[k];
			waiting[k].im = VK_NULL_HANDLE;
		}
	pthread_mutex_unlock(&waiting_mu);
	return w;
}

static void bound(VkDevice d, VkImage im)
{
	const struct waiting w = take(im);

	if (w.im)
		shape(d, im, w.w, w.h, &w.v);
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
	if (!b || !b->handle) { /* handle 是空的：只是先问问，真的那块绑定时才来 */
		VkExternalFormatANDROID *x = old_format(ci->pNext);
		VkImageCreateInfo i = *ci;
		const uint64_t xf = x ? x->externalFormat : 0;

		if (x)
			i.format = (VkFormat)(uint32_t)xf, x->externalFormat = 0; /* 0 = 没有外部格式 */
		r = back(REAL(CreateImage)(d, &i, al, out));
		if (x)
			x->externalFormat = xf;
		if (!r)
			take(*out); /* 没绑就扔掉的图，编号可能又给了这张新的 */
		return r;
	}
	e = shim_info(b->handle, &v);
	was = b->stride;
	if (!e)
		b->stride = (int)v.stride;
	r = REAL(CreateImage)(d, ci, al, out);
	b->stride = was;
	if (r || e)
		unusable(ci->extent.width, ci->extent.height, b->format, r, e);
	else
		shape(d, *out, ci->extent.width, ci->extent.height, &v); /* 这一条路建图的时候就绑上了 */
	return back(r);
}

HOOK(VkResult, AllocateMemory)(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *al, VkDeviceMemory *o)
{
	VkResult r = back(REAL(AllocateMemory)(d, i, al, o));
	const struct AHardwareBuffer *b = NULL;
	VkImage im = VK_NULL_HANDLE;

	for (const VkBaseInStructure *s = i->pNext; s; s = s->pNext) {
		if (s->sType == VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID)
			b = ((const VkImportAndroidHardwareBufferInfoANDROID *)s)->buffer;
		if (s->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
			im = ((const VkMemoryDedicatedAllocateInfo *)s)->image;
	}
	if (b)
		ahb_said(b, im, r);
	return r;
}

HOOK(VkResult, BindImageMemory)(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o)
{
	VkResult r = back(REAL(BindImageMemory)(d, i, m, o));

	if (!r)
		bound(d, i);
	return r;
}

HOOK(VkResult, BindImageMemory2)(VkDevice d, uint32_t n, const VkBindImageMemoryInfo *i)
{
	VkResult r = back(REAL(BindImageMemory2)(d, n, i));

	for (uint32_t k = 0; !r && k < n; k++)
		bound(d, i[k].image);
	return r;
}

HOOK(VkResult, GetMemoryAndroidHardwareBufferANDROID)(VkDevice d, const VkMemoryGetAndroidHardwareBufferInfoANDROID *i, struct AHardwareBuffer **o) { return back(REAL(GetMemoryAndroidHardwareBufferANDROID)(d, i, o)); }

HOOK(VkResult, GetAndroidHardwareBufferPropertiesANDROID)(VkDevice d, const struct AHardwareBuffer *b, VkAndroidHardwareBufferPropertiesANDROID *o)
{
	VkResult r;

	if (ahb_desc(b).format == 0x21) /* BLOB */
		return VK_ERROR_INVALID_EXTERNAL_HANDLE;
	r = back(REAL(GetAndroidHardwareBufferPropertiesANDROID)(d, b, o));
	if (!r)
		old_answer(d, ahb_desc(b).format, o);
	else
		ahb_said(b, VK_NULL_HANDLE, r);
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

/*
 * 真的画一次：一块和画面缓冲同样来路的内存，走交换链的那条路变成图，清成一种颜色，中间再画一个不对齐任何边界的方块，等显卡画完，照线性、照真正的行距读回来。
 * 行距、排列、位置有一样不对，这里就看得出来（v182 在真机上整屏画进了第 0 行，前面每一步却都说成功）。只有图形服务做，几毫秒。
 * 画错了才返回 false；试不成（缺哪样、分不到）不怪驱动，写进 how，照用。
 */
enum { DRAW_W = 600, DRAW_H = 400, BOX_X = 37, BOX_Y = 21, BOX_W = 401, BOX_H = 299 };
#define DRAW_BACK 0xffff00ffu /* 内存里 R、G、B、A = ff 00 ff ff */
#define DRAW_BOX 0xff00ff00u
#ifndef DRAW_WAIT
#define DRAW_WAIT 3000000000ull
#endif

static uint32_t draw_wrong(const uint8_t *m, uint32_t pitch)
{
	uint32_t bad = 0;

	for (uint32_t y = 0; y < DRAW_H; y++)
		for (uint32_t x = 0; x < DRAW_W; x++)
			bad += ((const uint32_t *)(const void *)(m + (size_t)y * pitch))[x] !=
			       (x - BOX_X < BOX_W && y - BOX_Y < BOX_H ? DRAW_BOX : DRAW_BACK);
	return bad;
}

static int cpu_access(int fd, uint64_t flags)
{
	const struct dma_buf_sync s = { flags };
	int r;

	do
		r = ioctl(fd, DMA_BUF_IOCTL_SYNC, &s);
	while (r < 0 && errno == EINTR);
	return r < 0 ? errno : 0;
}

static bool hung; /* 试画的没等到画完 */
static bool try_draw(VkInstance in, VkPhysicalDevice pd, char *how, size_t n)
{
	static const char *const ext[] = { "VK_ANDROID_native_buffer" };
	const float one = 1;
	const VkDeviceQueueCreateInfo qi = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1, .pQueuePriorities = &one };
	const VkDeviceCreateInfo di = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1, .pQueueCreateInfos = &qi,
		.enabledExtensionCount = 1, .ppEnabledExtensionNames = ext };
	const VkImageSubresource color = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT };
	struct vmshim_test t = { .fd = -1, .dev = -1 };
	struct native_buffer nb = { .sType = ST_NATIVE_BUFFER, .handle = t.handle, .format = 1, .usage = 0x300, .usage2 = { 0x300, 0x300 }, .usage3 = 0x300 };
	const VkImageCreateInfo ii = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &nb, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
		.extent = { DRAW_W, DRAW_H, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT };
	const VkAttachmentDescription ad0 = { .format = VK_FORMAT_R8G8B8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT, .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
		.storeOp = VK_ATTACHMENT_STORE_OP_STORE, .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
		.finalLayout = VK_IMAGE_LAYOUT_GENERAL };
	const VkAttachmentReference ar = { .layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
	const VkSubpassDescription sp = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &ar };
	const VkRenderPassCreateInfo ri = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, .attachmentCount = 1, .pAttachments = &ad0, .subpassCount = 1, .pSubpasses = &sp };
	VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
		.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
	VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .attachmentCount = 1, .width = DRAW_W, .height = DRAW_H, .layers = 1 };
	const VkCommandPoolCreateInfo pi = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO };
	VkCommandBufferAllocateInfo ci = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandBufferCount = 1 };
	const VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
	const VkFenceCreateInfo ei = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
	const VkClearValue back_color = { .color.float32 = { 1, 0, 1, 1 } };
	const VkClearAttachment box = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .clearValue.color.float32 = { 0, 1, 0, 1 } };
	const VkClearRect rect = { { { BOX_X, BOX_Y }, { BOX_W, BOX_H } }, 0, 1 };
	VkRenderPassBeginInfo rb = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderArea.extent = { DRAW_W, DRAW_H }, .clearValueCount = 1, .pClearValues = &back_color };
	/* 交给设备外面的人读：显卡的缓存该写回的写回 */
	VkImageMemoryBarrier out = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
		.newLayout = VK_IMAGE_LAYOUT_GENERAL, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL, .subresourceRange = vi.subresourceRange };
	VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1 };
	VkDevice d = VK_NULL_HANDLE;
	VkQueue q = VK_NULL_HANDLE;
	VkImage im = VK_NULL_HANDLE;
	VkImageView view = VK_NULL_HANDLE;
	VkRenderPass rp = VK_NULL_HANDLE;
	VkFramebuffer fb = VK_NULL_HANDLE;
	VkCommandPool pool = VK_NULL_HANDLE;
	VkCommandBuffer cb = VK_NULL_HANDLE;
	VkFence fence = VK_NULL_HANDLE;
	VkSubresourceLayout l = { .rowPitch = 0 };
	VkResult r = VK_SUCCESS;
	uint8_t *m = MAP_FAILED;
	bool good = true, odd;
	uint32_t bad_px;
	char text[96];

#define DRAW_FNS(X) \
	X(CreateDevice) X(DestroyDevice) X(GetDeviceQueue) X(CreateImage) X(DestroyImage) X(CreateImageView) X(DestroyImageView) X(CreateRenderPass) X(DestroyRenderPass) \
	X(CreateFramebuffer) X(DestroyFramebuffer) X(CreateCommandPool) X(DestroyCommandPool) X(AllocateCommandBuffers) X(BeginCommandBuffer) X(EndCommandBuffer) \
	X(CmdBeginRenderPass) X(CmdClearAttachments) X(CmdEndRenderPass) X(CmdPipelineBarrier) X(CreateFence) X(DestroyFence) X(QueueSubmit) X(WaitForFences)
#define X(f) PFN_vk##f f = (PFN_vk##f)ad->gipa(in, "vk" #f);
	DRAW_FNS(X)
#undef X
#define SKIP(what, v) do { snprintf(how, n, "skip:%s:%d", what, v); goto done; } while (0)
#define TRY(f, ...) do { r = f(__VA_ARGS__); if (r) SKIP(#f, r); } while (0)
#define X(f) if (!f) { snprintf(how, n, "skip:no-%s:0", #f); return true; }
	DRAW_FNS(X)
#undef X
	if (!get_layout) {
		snprintf(how, n, "skip:no-layout:0");
		return true;
	}
	r = shim_test_new(DRAW_W, DRAW_H, &t);
	if (r)
		SKIP("buffer", r);
	m = mmap(NULL, t.size, PROT_READ | PROT_WRITE, MAP_SHARED, t.fd, 0);
	if (m == MAP_FAILED)
		SKIP("map", errno);
	/* 缓存要是同步不了，读到的可能是旧的，就不能怪驱动 */
	r = cpu_access(t.fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE);
	if (!r) {
		memset(m, 0x5a, t.size); /* 先写满别的：后面看到的只能是显卡画的 */
		r = cpu_access(t.fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE);
	}
	if (r)
		SKIP("sync", r);
	TRY(CreateDevice, pd, &di, NULL, &d);
	GetDeviceQueue(d, 0, 0, &q);
	nb.stride = (int)(t.pitch / 4);
	TRY(CreateImage, d, &ii, NULL, &im);
	get_layout(d, im, &color, &l);
	odd = l.rowPitch != t.pitch || l.offset;
	snprintf(text, sizeof(text), "%dx%d pitch=%llu/%u off=%llu", DRAW_W, DRAW_H, (unsigned long long)l.rowPitch, t.pitch, (unsigned long long)l.offset);
	if (odd && l.offset + l.rowPitch * DRAW_H > t.size) { /* 照这样画会画到外面去 */
		good = fail("pitch", 0, text);
		goto done;
	}
	vi.image = im;
	TRY(CreateImageView, d, &vi, NULL, &view);
	TRY(CreateRenderPass, d, &ri, NULL, &rp);
	fi.renderPass = rp, fi.pAttachments = &view;
	TRY(CreateFramebuffer, d, &fi, NULL, &fb);
	TRY(CreateCommandPool, d, &pi, NULL, &pool);
	ci.commandPool = pool;
	TRY(AllocateCommandBuffers, d, &ci, &cb);
	TRY(CreateFence, d, &ei, NULL, &fence);
	TRY(BeginCommandBuffer, cb, &bi);
	rb.renderPass = rp, rb.framebuffer = fb;
	CmdBeginRenderPass(cb, &rb, VK_SUBPASS_CONTENTS_INLINE);
	CmdClearAttachments(cb, 1, &box, 1, &rect);
	CmdEndRenderPass(cb);
	out.image = im;
	CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &out);
	TRY(EndCommandBuffer, cb);
	si.pCommandBuffers = &cb;
	r = QueueSubmit(q, 1, &si, fence);
	if (!r)
		r = WaitForFences(d, 1, &fence, VK_TRUE, DRAW_WAIT);
	if (r) {
		/* 显卡可能还在用：一样也不拆，实例也留着，反正这个进程这就不用它了 */
		hung = true;
		munmap(m, t.size);
		shim_end();
		return fail("draw", r, r == VK_TIMEOUT ? "timeout" : "submit");
	}
	r = cpu_access(t.fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ);
	if (r)
		SKIP("sync", r);
	bad_px = draw_wrong(m, t.pitch);
	cpu_access(t.fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ);
	snprintf(how, n, bad_px ? "bad:%u/%u" : "ok", bad_px, DRAW_W * DRAW_H);
	if (bad_px > DRAW_W * DRAW_H / 16) { /* 错几个点不值得整个不用；行距、排列错了，错的是一大半 */
		if (!odd)
			snprintf(text, sizeof(text), "%u of %u pixels wrong, pitch=%u", bad_px, DRAW_W * DRAW_H, t.pitch);
		good = fail(odd ? "pitch" : "draw", 0, text);
	} else if (odd) { /* 画得对：是它报的数不可信，以后也不拿来核对 */
		snprintf(how + strlen(how), n - strlen(how), ":layout:%llu", (unsigned long long)l.rowPitch);
		get_layout = NULL;
	}
done:
	shim_end();
	if (d) {
		DestroyFence(d, fence, NULL);
		DestroyCommandPool(d, pool, NULL);
		DestroyFramebuffer(d, fb, NULL);
		DestroyRenderPass(d, rp, NULL);
		DestroyImageView(d, view, NULL);
		DestroyImage(d, im, NULL);
		DestroyDevice(d, NULL);
	}
	if (m != MAP_FAILED)
		munmap(m, t.size);
	shim_test_free(&t);
	return good;
#undef TRY
#undef SKIP
#undef DRAW_FNS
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
	char how[64] = "";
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
	get_layout = (PFN_vkGetImageSubresourceLayout)ad->gipa(in, "vkGetImageSubresourceLayout");
	if (is_sf && !try_draw(in, pd, how, sizeof(how)))
		return false;
	if (is_sf)
		say("ok=all v=%u.%u.%u api=%u.%u draw=%s%s device=%.64s", p.driverVersion >> 22, VK_API_VERSION_MINOR(p.driverVersion), VK_API_VERSION_PATCH(p.driverVersion),
		    VK_API_VERSION_MAJOR(p.apiVersion), VK_API_VERSION_MINOR(p.apiVersion), how, via(), p.deviceName);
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
	/* 几代接口都没要到 mapper，实例却建成了（客户机碰巧有 gralloc 模块）：导入第一块缓冲时它会去读空指针，趁现在换 */
	if (none_left && __atomic_load_n(none_left, __ATOMIC_RELAXED))
		fail("mapper", 0, "only wants HIDL 3.0 or older");
	else if (try_device(*out))
		return true;
	destroy = (PFN_vkDestroyInstance)ad->gipa(*out, "vkDestroyInstance");
	if (destroy && !hung)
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
			old_ui(ci, *out);
			atomic_store(&side_now, side);
			pthread_mutex_unlock(&mu);
			return VK_SUCCESS;
		}
		s = side = TURNIP;
		atomic_store(&side_now, side);
		say("ok=%s fail=%s r=%d why=%.160s%s", done, bad, bad_r, why, via());
	}
	pthread_mutex_unlock(&mu);
	if (s == ADRENO) {
		r = ad->create(ci, al, out);
		if (!r)
			old_ui(ci, *out);
		return r;
	}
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
