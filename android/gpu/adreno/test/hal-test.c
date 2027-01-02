// 包装驱动的云端自检：hal-test <目录> <期望用谁 adreno|turnip> <日志里该有的，| 隔开> [日志里不该有的]
// 由 check.sh 用 exec -a 起成 surfaceflinger、别的进程或者 zygote；错误由 AD_FAKE 注入到 fake-drv.c。/dev/kgsl-3d0 换成一个 FIFO。
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>

/* 试画的内存在这里是 memfd，不认缓存同步那一句 */
static int fake_sync(int fd, unsigned long cmd, const void *a)
{
	(void)fd, (void)cmd, (void)a;
	return getenv("AD_FAKE") && !strcmp(getenv("AD_FAKE"), "sync") ? errno = EACCES, -1 : 0;
}
#define ioctl fake_sync
#include "../hal.c"
#undef ioctl

static const char *dir;
static int failed;
int __android_log_write(int p, const char *t, const char *s) { (void)p, (void)t, (void)s; return 0; }
int android_get_device_api_level(void) { return getenv("AD_SDK") ? atoi(getenv("AD_SDK")) : 36; }
#define CK(c) do { if (!(c)) { printf("FAIL hal-test.c:%d %s\n", __LINE__, #c); failed = 1; } } while (0)
static int *var(const char *so, const char *name)
{
	char p[300];
	void *h;

	snprintf(p, sizeof(p), "./%s", so);
	h = dlopen(p, RTLD_NOW | RTLD_NOLOAD);
	return h ? dlsym(h, name) : NULL;
}

/* 老系统的 Skia 放视频的那一路，一步不差（GrAHardwareBufferUtils、GrVkImageView、GrVkSampler）。old = 该不该换成我们编的外部格式 */
static void old_video(struct vk_hal *hal, VkInstance in, bool yes, const char *name)
{
	static const struct { uint32_t hal; bool yuv; } fmt[] = { { 1, false }, { 0x23, true }, { 0x32315659, true }, { 0x13, true }, { 0x36, true }, { 0x22, true } };
	const VkApplicationInfo ai = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .pEngineName = name };
	const VkInstanceCreateInfo ic = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &ai };
	const VkDeviceCreateInfo dc = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO };
	int *seen[3], *conv = var("vulkan.adreno.so", "drv_conv");
	VkInstance ui;
	VkPhysicalDevice pd;
	VkDevice dev;

	seen[0] = var("vulkan.adreno.so", "drv_image"), seen[1] = var("vulkan.adreno.so", "drv_view"), seen[2] = var("vulkan.adreno.so", "drv_alpha");
#define G(n) PFN_vk##n n = (PFN_vk##n)hal->gipa(ui, "vk" #n)
	CK(((PFN_vkCreateInstance)hal->gipa(NULL, "vkCreateInstance"))(&ic, NULL, &ui) == 0);
	G(EnumeratePhysicalDevices);
	G(CreateDevice);
	G(GetDeviceProcAddr);
	G(DestroyDevice);
	G(DestroyInstance);
	for (int turn = 0; turn < 2; turn++) { /* 头一回：界面问完设备，别的实例也问到同一个，那个设备就不是界面的 */
		const bool old = yes && turn;
		uint32_t n = 1;

		CK(EnumeratePhysicalDevices(ui, &n, &pd) == 0 && n == 1);
		if (!turn)
			CK(EnumeratePhysicalDevices(in, &n, &pd) == 0);
		CK(CreateDevice(pd, &dc, NULL, &dev) == 0);
#define H(n) PFN_vk##n n = (PFN_vk##n)GetDeviceProcAddr(dev, "vk" #n)
		if (turn) { /* 安卓 10、11：传图片的那个设备建了又拆，界面的照旧算；拆掉的编号给了别人，不算 */
			VkAndroidHardwareBufferFormatPropertiesANDROID f = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID };
			VkAndroidHardwareBufferPropertiesANDROID p = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, .pNext = &f };
			const uint32_t b = 0x23;
			VkPhysicalDevice pd2;
			VkDevice d2, d3;
			PFN_vkGetAndroidHardwareBufferPropertiesANDROID ask = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)GetDeviceProcAddr(dev, "vkGetAndroidHardwareBufferPropertiesANDROID");

			CK(CreateDevice(pd, &dc, NULL, &d2) == 0 && d2 != dev);
			CK(ask(d2, (const void *)&b, &p) == 0 && !f.format == old);
			DestroyDevice(d2, NULL);
			CK(EnumeratePhysicalDevices(in, &n, &pd2) == 0);
			CK(CreateDevice(pd2, &dc, NULL, &d3) == 0 && d3 == d2);
			CK(ask(d3, (const void *)&b, &p) == 0 && f.format);
			DestroyDevice(d3, NULL);
		}
		H(GetAndroidHardwareBufferPropertiesANDROID);
		H(CreateImage);
		H(CreateImageView);
		H(CreateSampler);
		H(CreateSamplerYcbcrConversionKHR);
		H(DestroySamplerYcbcrConversionKHR);
		for (size_t k = 0; k < sizeof(fmt) / sizeof(fmt[0]); k++) {
			const bool ext = old && fmt[k].yuv;
			VkAndroidHardwareBufferFormatPropertiesANDROID f = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID };
			VkAndroidHardwareBufferPropertiesANDROID p = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, .pNext = &f };
			const uint32_t b = fmt[k].hal;

			CK(GetAndroidHardwareBufferPropertiesANDROID(dev, (const void *)&b, &p) == 0);
			CK((f.format == VK_FORMAT_UNDEFINED) == ext && (f.externalFormat != 37) == ext && (f.suggestedYcbcrModel != 0) == ext);
			CK(!(f.formatFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_YCBCR_CONVERSION_LINEAR_FILTER_BIT) == !ext);
			if (!ext)
				continue;
			VkExternalMemoryImageCreateInfo em = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO };
			VkExternalFormatANDROID x = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID, .pNext = &em, .externalFormat = f.externalFormat };
			const VkImageCreateInfo ii = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &x, .extent = { 64, 64, 1 } };
			VkImage im;
			CK(CreateImage(dev, &ii, NULL, &im) == 0 && *seen[0] == VK_FORMAT_R8G8B8A8_UNORM && x.externalFormat == f.externalFormat);
			VkExternalFormatANDROID xc = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID, .externalFormat = f.externalFormat };
			const VkSamplerYcbcrConversionCreateInfo yc = { .sType = VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_CREATE_INFO, .pNext = &xc, .ycbcrModel = f.suggestedYcbcrModel };
			VkSamplerYcbcrConversion c = VK_NULL_HANDLE;
			CK(CreateSamplerYcbcrConversionKHR(dev, &yc, NULL, &c) == 0 && c);
			/* 排在链的头上，和排在后面 */
			for (int j = 0; j < 2; j++) {
				VkSamplerYcbcrConversionInfo ci = { .sType = VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_INFO, .conversion = c };
				VkImageViewUsageCreateInfo us = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_USAGE_CREATE_INFO, .pNext = &ci };
				const VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .pNext = j ? (void *)&us : (void *)&ci, .image = im };
				const VkSamplerCreateInfo si = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .pNext = vi.pNext };
				VkImageView v;
				VkSampler s;
				CK(CreateImageView(dev, &vi, NULL, &v) == 0 && *seen[1] == VK_FORMAT_R8G8B8A8_UNORM && *seen[2] == VK_COMPONENT_SWIZZLE_ONE);
				CK(CreateSampler(dev, &si, NULL, &s) == 0 && us.pNext == &ci);
			}
			DestroySamplerYcbcrConversionKHR(dev, c, NULL);
			CK(*conv == 0);
		}
		if (turn) { /* 真的转换原样给驱动 */
			const VkSamplerYcbcrConversionCreateInfo yc = { .sType = VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_CREATE_INFO };
			VkSamplerYcbcrConversion c;
			VkSamplerYcbcrConversionInfo ci = { .sType = VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_INFO };
			const VkSamplerCreateInfo si = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .pNext = &ci };
			const VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .pNext = &ci, .format = VK_FORMAT_G8_B8R8_2PLANE_420_UNORM };
			VkImageView v;
			VkSampler s;
			CK(CreateSamplerYcbcrConversionKHR(dev, &yc, NULL, &c) == 0);
			ci.conversion = c;
			CK(CreateSampler(dev, &si, NULL, &s) == 0 && CreateImageView(dev, &vi, NULL, &v) == 0 && *seen[1] == (int)vi.format && !*seen[2]);
			DestroySamplerYcbcrConversionKHR(dev, c, NULL);
			CK(*conv == 4);
		}
		DestroyDevice(dev, NULL);
	}
	DestroyInstance(ui, NULL);
#undef G
#undef H
}

int main(int argc, char **argv)
{
	static char text[8192];
	struct hw_device *d = NULL;
	struct vk_hal *hal;
	VkInstance in = NULL, in2 = NULL;
	VkPhysicalDevice pd = NULL;
	VkDevice dev = NULL;
	VkExtensionProperties e[8];
	uint32_t n;
	const bool adreno = argc > 3 && !strcmp(argv[2], "adreno"), zy = strstr(argv[0], "zygote");
	int log;

	if (argc < 4)
		return 2;
	dir = argv[1];
	if (chdir(dir))
		return 2;
	if (mkfifo("kgsl", 0600) || (log = open("kgsl", O_RDWR | O_NONBLOCK)) < 0)
		return 2;
	CK(HMI.methods->open(&HMI, "vk1", &d) < 0);
	CK(HMI.methods->open(&HMI, "vk0", &d) == 0 && d);
	if (failed)
		return 1;
	hal = (struct vk_hal *)d;
	/* 打开模块时谁都没碰显卡 */
	CK(!*var("libvulkan_vm.so", "drv_busy"));
	CK(!var("vulkan.adreno.so", "drv_busy") || !*var("vulkan.adreno.so", "drv_busy"));

	n = 8;
	CK(hal->extensions(NULL, &n, e) == 0);
	if (!ad || zy)
		CK(n == 3);
	else
		CK(n == 2 && !strcmp(e[0].extensionName, "VK_KHR_get_physical_device_properties2") && !strcmp(e[1].extensionName, "VK_KHR_surface"));
	n = 1;
	CK(!ad || zy || hal->extensions(NULL, &n, e) == VK_INCOMPLETE);

	/* 应用看到的：不管用谁，实例、设备都建得起来 */
#define I(n) PFN_vk##n n = (PFN_vk##n)hal->gipa(in, "vk" #n)
	PFN_vkCreateInstance CreateInstance = (PFN_vkCreateInstance)hal->gipa(NULL, "vkCreateInstance");
	VkInstanceCreateInfo ic = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
	CK(CreateInstance(&ic, NULL, &in) == 0 && in);
	CK(CreateInstance(&ic, NULL, &in2) == 0 && in2);
	if (!adreno)
		unsetenv("AD_FAKE"); /* 错误只给高通那份 */
	I(EnumeratePhysicalDevices);
	I(GetPhysicalDeviceProperties);
	I(GetPhysicalDeviceProperties2KHR);
	I(GetPhysicalDeviceFeatures2);
	I(EnumerateDeviceExtensionProperties);
	I(CreateDevice);
	I(GetDeviceProcAddr);
	VkPhysicalDeviceProperties p;
	VkPhysicalDeviceProperties2 p2 = { 0 };
	n = 1;
	CK(EnumeratePhysicalDevices(in, &n, &pd) == 0 && n == 1);
	GetPhysicalDeviceProperties(pd, &p);
	GetPhysicalDeviceProperties2KHR(pd, &p2);
	CK(!strstr(p.deviceName, "Turnip") == adreno);
	CK(p.apiVersion == (adreno ? VK_MAKE_API_VERSION(0, 1, 1, 128) : VK_MAKE_API_VERSION(0, 1, 3, 128)) && p2.properties.apiVersion == p.apiVersion);
	VkPhysicalDeviceTimelineSemaphoreFeatures tl = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES };
	VkPhysicalDeviceVulkan11Features v11 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES };
	VkPhysicalDeviceProtectedMemoryFeatures pm = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROTECTED_MEMORY_FEATURES, .pNext = &v11 };
	tl.pNext = &pm;
	VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &tl };
	GetPhysicalDeviceFeatures2(pd, &f2);
	CK(tl.timelineSemaphore == !adreno);
	/* 受保护的内存和队列：高通的藏掉，别的位不动 */
	CK(pm.protectedMemory == !adreno && v11.protectedMemory == !adreno && v11.multiview);
	I(GetPhysicalDeviceQueueFamilyProperties);
	I(GetPhysicalDeviceQueueFamilyProperties2KHR);
	VkQueueFamilyProperties qf[2] = { 0 };
	VkQueueFamilyProperties2 qf2[2] = { 0 };
	const VkQueueFlags want = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | (adreno ? 0 : VK_QUEUE_PROTECTED_BIT);
	GetPhysicalDeviceQueueFamilyProperties(pd, &n, NULL);
	CK(n == 2);
	GetPhysicalDeviceQueueFamilyProperties(pd, &n, qf);
	GetPhysicalDeviceQueueFamilyProperties2KHR(pd, &n, qf2);
	CK(n == 2 && qf[0].queueFlags == want && qf[1].queueFlags == want);
	CK(qf2[0].queueFamilyProperties.queueFlags == want && qf2[1].queueFamilyProperties.queueFlags == want);
	n = 0;
	CK(EnumerateDeviceExtensionProperties(pd, NULL, &n, NULL) == 0 && n == (adreno ? 2 : 3));
	CK(EnumerateDeviceExtensionProperties(pd, NULL, &n, e) == 0 && !strcmp(e[n - 1].extensionName, "VK_KHR_last"));
	n = 1;
	CK(EnumerateDeviceExtensionProperties(pd, NULL, &n, e) == VK_INCOMPLETE && n == 1);

	VkDeviceCreateInfo dc = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO };
	CK(CreateDevice(pd, &dc, NULL, &dev) == 0);
	CK(!GetDeviceProcAddr(dev, "vkQueueWaitIdle")); /* 驱动没有的不冒出来 */
#define D(n) PFN_vk##n n = (PFN_vk##n)GetDeviceProcAddr(dev, "vk" #n)
	D(CreateImage);
	CK(hal->gipa(in, "vkGetImageSubresourceLayout") != NULL);
	D(GetSwapchainGrallocUsageANDROID);
	D(GetSwapchainGrallocUsage4ANDROID);
	D(QueueSubmit);
	D(QueueSignalReleaseImageANDROID);
	D(GetAndroidHardwareBufferPropertiesANDROID);
	uint32_t rgba = 1, blob = 0x21, small = 1 | 0x100; /* 0x100：384x384 的小图 */
	CK(GetAndroidHardwareBufferPropertiesANDROID(dev, (void *)&rgba, NULL) == 0);
	CK(GetAndroidHardwareBufferPropertiesANDROID(dev, (void *)&blob, NULL) == (adreno ? VK_ERROR_INVALID_EXTERNAL_HANDLE : 0)); /* 不是图片的那种，高通的不许碰 */
	/* 图形服务（ANGLE）的路：导入，提交，没有交换链。缓冲和第一帧这时就该说了，要在下面那条路之前 */
	D(AllocateMemory);
	VkImportAndroidHardwareBufferInfoANDROID im_b = { .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .buffer = (void *)&rgba };
	VkMemoryAllocateInfo plain = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO }, ma = plain;
	VkDeviceMemory mem;
	const bool good = adreno && is_sf && !getenv("AD_FAKE");
	size_t at;
	VkImage ahb_im[3];
	VkImageCreateInfo ac = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .extent = { 1440, 3168, 1 } };
	VkMemoryDedicatedAllocateInfo de = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO };
	D(BindImageMemory);
	D(BindImageMemory2);
	im_b.pNext = &de;
	ma.pNext = &im_b;
	AllocateMemory(dev, &plain, NULL, &mem);
	QueueSubmit(NULL, 0, NULL, VK_NULL_HANDLE);
	at = (size_t)read(log, text, sizeof(text) - 1) + 1 ? strlen(text) : 0;
	CK(!strstr(text, " buf ") && !strstr(text, "firstframe"));
	for (int j = 0; j < 3; j++) {
		im_b.buffer = (void *)(j ? &rgba : &small);
		CK(CreateImage(dev, &ac, NULL, &ahb_im[j]) == 0);
		de.image = ahb_im[j];
		VkBindImageMemoryInfo bi = { .sType = VK_STRUCTURE_TYPE_BIND_IMAGE_MEMORY_INFO, .image = ahb_im[j] };
		AllocateMemory(dev, &ma, NULL, &mem);
		CK(j ? BindImageMemory2(dev, 1, &bi) == 0 : BindImageMemory(dev, ahb_im[j], mem, 0) == 0);
		for (int k = 0; k < 32; k++)
			CK(!waiting[k].im); /* 绑上就看，看过就划掉：两种绑法都是 */
	}
	QueueSubmit(NULL, 0, NULL, VK_NULL_HANDLE);
	if (read(log, text + at, sizeof(text) - 1 - at) > 0)
		at = strlen(text);
	CK(!good || (strstr(text, "buf 384x384 fmt=1 stride=1472 pitch=5888/5888 off=0 size=18653184") && strstr(text, "shape 1440x3168 fmt=1 stride=1472 pitch=5888/5888 off=0 size=18653184") && strstr(text, "firstframe")));
	struct native_buffer nb = { .sType = ST_NATIVE_BUFFER, .handle = &nb, .stride = 1440, .format = 1 };
	VkImageCreateInfo mc = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &nb, .extent = { 1440, 3168, 1 } };
	VkImage im;
	int u = 0, fd;
	uint64_t u4 = 0;
	CK(CreateImage(dev, &mc, NULL, &im) == 0 && nb.stride == 1440);
	CK(*var(adreno ? "vulkan.adreno.so" : "libvulkan_vm.so", "drv_stride") == (adreno ? 1472 : 1440));
	CK(GetSwapchainGrallocUsageANDROID(dev, VK_FORMAT_R8G8B8A8_UNORM, 0, &u) == 0 && u == (adreno ? 0xb00 : 0x10000b00));
	CK(GetSwapchainGrallocUsage4ANDROID(dev, NULL, &u4) == 0 && u4 == (adreno ? 0xb00u : 0x0001000010000b00ull));
	const char *inj = adreno && getenv("AD_FAKE") ? getenv("AD_FAKE") : "";
	const VkResult sr = !strcmp(inj, "lost") ? VK_ERROR_DEVICE_LOST : !strcmp(inj, "submit") ? VK_ERROR_INITIALIZATION_FAILED : 0;
	for (int k = 0; k < 6; k++)
		CK(QueueSubmit(NULL, 0, NULL, VK_NULL_HANDLE) == sr);
	CK(QueueSignalReleaseImageANDROID(NULL, 0, NULL, im, &fd) == 0);

	if (getenv("AD_SDK"))
		old_video(hal, in, strstr(argv[0], "com.app") && atoi(getenv("AD_SDK")) <= 34, getenv("AD_ENGINE"));

	/* 没用上的那一份不许留着实例、设备 */
	int *i = var("vulkan.adreno.so", "drv_instances"), *k = var("vulkan.adreno.so", "drv_devices");
	const int stuck = !adreno && strstr(argv[3], "why=timeout") ? 1 : 0; /* 显卡没画完的，一样也不拆 */
	CK(!i || *i == (adreno ? 2 : stuck));
	CK(!k || *k == (adreno ? 1 : stuck));

	if (read(log, text + at, sizeof(text) - 1 - at) < 0) { /* 没有新的 */ }
	n = 0;
	for (const char *w = text; (w = strstr(w, " submit r=")); w++)
		n++;
	CK(n == (sr ? 4 : 0)); /* 每个进程最多 4 行 */
	n = 0;
	for (const char *w = text; (w = strstr(w, " badshape ")); w++)
		n++;
	CK(n == (!strcmp(inj, "badbind") ? 2 : !strcmp(inj, "badshape") ? 1 : 0));
	for (char *w = strtok(argv[3], "|"); w; w = strtok(NULL, "|"))
		if (!strstr(text, w))
			printf("FAIL 日志里没有「%s」：%s\n", w, text), failed = 1;
	for (char *w = argc > 4 ? strtok(argv[4], "|") : NULL; w; w = strtok(NULL, "|"))
		if (strstr(text, w))
			printf("FAIL 日志里不该有「%s」：%s\n", w, text), failed = 1;
	return failed;
}
