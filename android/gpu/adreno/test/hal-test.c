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
#define CK(c) do { if (!(c)) { printf("FAIL hal-test.c:%d %s\n", __LINE__, #c); failed = 1; } } while (0)
static int *var(const char *so, const char *name)
{
	char p[300];
	void *h;

	snprintf(p, sizeof(p), "./%s", so);
	h = dlopen(p, RTLD_NOW | RTLD_NOLOAD);
	return h ? dlsym(h, name) : NULL;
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
