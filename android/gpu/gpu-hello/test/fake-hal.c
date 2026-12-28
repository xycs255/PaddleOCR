// gpu-hello 的云端替身，一个 .so 两个角色（见 ../../turnip/check.sh）：
//  - 当「驱动」：导出安卓的 HAL 模块 HMI（用 Mesa 带的安卓头，顺便核对 gpu-hello 自己写的那份布局），转给真的 lavapipe；
//    lavapipe 在这里没有 sync fd，用 eventfd 补一层：导出时先等干完，所以拿到的 fd 恒已信号。
//  - LD_PRELOAD：假的 /dev/vmbuf（memfd 当 dma-buf，宿主侧 CRC 用 zlib 的算法重新写一遍）、DMA_BUF_IOCTL_SYNC、SYNC_IOC_MERGE。
// 环境变量 GH_FAKE = 要注入的错误名（可以几个，逗号隔开），用来看 gpu-hello 会不会真的报 FAIL。

#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>
#include <linux/dma-buf.h>
#include <linux/sync_file.h>

#include <vulkan/vulkan.h>
#include <hardware/hardware.h>
#include <hardware/hwvulkan.h>

#include "../../include/vmbuf_uapi.h"

/* 逗号隔开的一串词里有没有这个 */
static int word(const char *e, const char *n)
{
	const size_t k = strlen(n);
	for (const char *p = e; p && (p = strstr(p, n)); p += k)
		if ((p == e || p[-1] == ',') && (!p[k] || p[k] == ','))
			return 1;
	return 0;
}
static int fault(const char *n) { return word(getenv("GH_FAKE"), n); }

/* ---- Vulkan 一侧 ---- */
static PFN_vkGetInstanceProcAddr gipa;
static PFN_vkGetDeviceProcAddr gdpa;
static VkInstance inst;
static VkDevice dev;
static VkQueue queue;
#define NEXT(n) ((PFN_vk##n)(gdpa ? gdpa(dev, "vk" #n) : NULL))
#define NEXT_I(n) ((PFN_vk##n)gipa(inst, "vk" #n))

/* 最后一个 lavapipe 认得但在没有 /dev/udmabuf 的机器上不报，线性图照样能导入 */
static const char *const extra[] = { "VK_KHR_external_semaphore_fd", "VK_KHR_external_fence_fd", "VK_AMD_buffer_marker", "VK_EXT_image_drm_format_modifier" };
enum { ALL_EXTRA = sizeof(extra) / sizeof(*extra) };
#define NEXTRA (fault("nomodifier") ? ALL_EXTRA - 1u : ALL_EXTRA + 0u)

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
	const char *e = getenv("TU_DEBUG");
	if (fault("speedenv") && (getenv("TU_RB_POKE") || !e || (strcmp(e, "gmem,rplog") && strcmp(e, "sysmem,rplog"))))
		abort();
	c.enabledExtensionCount = 0;
	for (uint32_t i = 0; i < ci->enabledExtensionCount; i++) {
		unsigned k = 0;
		while (k < ALL_EXTRA && strcmp(ci->ppEnabledExtensionNames[i], extra[k]))
			k++;
		if (k == ALL_EXTRA)
			on[c.enabledExtensionCount++] = ci->ppEnabledExtensionNames[i];
	}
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
/* 分块渲染画错地方：第 2、5、8… 条 32 像素宽的显示左边 3 条的内容；608 行往下的内容整个高了 1216 行。
   strips = 恒有；gmemstrips = 只在 TU_DEBUG 里有 gmem 时有，并且自称 Turnip。只动线性图 */
static VkImage lin;
static VkDeviceMemory lin_mem;
static uint32_t *lin_px, lin_w, lin_h;
static int tu(const char *w) { return word(getenv("TU_DEBUG"), w); }
/* 装作 A830 的驱动：只有写了 gmem 才分块（补丁 0004）；defgmem = 装作默认就分块的芯片，对照表里不写 gmem 也分块。
   对照表以外的步骤只有写了 gmem 才画错，不然每次都停在 tiles 那步 */
static int gmem(void) { return !fault("nogmem") && (tu("gmem") || (tu("rplog") && fault("defgmem"))); }
/* 最近开始的渲染通道是什么样的。n = 分几块，th = 一块多高：A830 上带深度模板分三块、四倍采样分五块（照驱动的算法算的，没在手机上看过） */
static struct pass { VkRenderPass rp; VkAttachmentLoadOp load; VkAttachmentStoreOp store; int stencil, ms; uint32_t n, th; VkRect2D part; } passes[32], *now;
static VkRenderPassBeginInfo rp_now; /* 正在画的通道，后面借它再开一次 */
static VkRect2D in_layer; /* 正在画一张矮的离屏图：它的范围 */
/* 哪些图是线性的、每个 framebuffer 多大：日志里要说 */
static struct { VkImage i; int linear; } imgs[64];
static struct { VkImageView v; VkImage i; int linear; } views[64];
static struct { VkFramebuffer f; uint32_t w, h; int linear; } fbs[64];
static unsigned nimgs, nviews, nfbs;
/* 从最新的往回找：句柄会重复用 */
#define NEWEST(k, n) for (unsigned k = (n); k-- > 0 && k + 64 >= (n);)
/* 手机照片上的样子：每一块都写回到第 0 行，最后一块盖在上面，第一块以下的内存没人写；32 像素一条按第 0 行的分片次序打乱。
   store0 = 恒有；row0 = 同上，但竖条不乱；dcstore0 = 只在颜色的 loadOp 是 DONT_CARE 时；binsstore0 = 只在分三块以上时；
   texstore0 = 只有离屏的（不是线性的）图这样；fullstore0 = 平时好的，TU_DEBUG 里有 resolvefull 才坏；oldstore0 = 有 noresolvecntl 才坏；
   uistore0 = 只在一块 1440 高时（真界面的大小）；partstore0 = 只在只重画一条时；
   mixstore0 = 只在又带模板、loadOp 又是 DONT_CARE 时（对照表里只有 mixed）；
   latestore0 = 对照表开跑 GH_LATE_MS 毫秒以后才坏，不管哪一格。每格是另外的进程，开跑的时刻记在 GH_LATE 这个文件的修改时间里。
   GH_FIX = TU_DEBUG 里有这个词就好了；GH_CURE = 再加一个文件名：好过一次就一直好（寄存器里留着的值改掉了）；
   GH_SLOW = 每次等画完都再慢这么多毫秒 */
static int late(void)
{
	const char *f = getenv("GH_LATE"), *ms = getenv("GH_LATE_MS");
	struct stat st;
	struct timespec t;
	if (!f || !ms || !tu("rplog"))
		return 0;
	if (stat(f, &st)) {
		close((int)syscall(SYS_openat, AT_FDCWD, f, O_CREAT | O_CLOEXEC, 0600));
		return 0;
	}
	clock_gettime(CLOCK_REALTIME, &t);
	return (t.tv_sec - st.st_mtim.tv_sec) * 1000 + (t.tv_nsec - st.st_mtim.tv_nsec) / 1000000 >= atoi(ms);
}
static int store0(int tex)
{
	const char *fix = getenv("GH_FIX"), *cure = getenv("GH_CURE");
	if (!gmem())
		return 0;
	if (fix && tu(fix)) {
		if (cure)
			close((int)syscall(SYS_openat, AT_FDCWD, cure, O_CREAT | O_CLOEXEC, 0600));
		return 0;
	}
	if (cure && !access(cure, F_OK))
		return 0;
	return fault("store0") || fault("row0") || (tex && fault("texstore0")) || (fault("dcstore0") && now && now->load == VK_ATTACHMENT_LOAD_OP_DONT_CARE) ||
	       (fault("mixstore0") && now && now->stencil && now->load == VK_ATTACHMENT_LOAD_OP_DONT_CARE) || (fault("latestore0") && late()) ||
	       (fault("binsstore0") && now && now->th < 1216) || (fault("fullstore0") && tu("resolvefull")) ||
	       (fault("oldstore0") && tu("noresolvecntl")) || (fault("uistore0") && now && now->th == 1440) ||
	       (fault("partstore0") && now && now->part.extent.width);
}
static int strips(void) { return fault("strips") || (fault("gmemstrips") && tu("gmem")) || store0(0); }
/* 离屏的图抄进了哪个缓冲：不是线性的，改不了它的内存，改抄出来的那份 */
static struct { VkBuffer b; VkDeviceMemory m; uint32_t *p; } bufs[64];
static unsigned nbufs;
static uint32_t *grab, grab_w, grab_h;
/* 第一次画之前内存里的样子（没人写的地方就还是它） */
static uint32_t *before;
/* texels.h 的「大半屏坏」：每 7 次提交有一次，屏幕那张图的上面那一块（1440 行）变成 0。只在 TU_DEBUG 里有 gmem 时：
     bigwrote = 就这样了，重画才好；biglate = 40 毫秒以后自己好；bigcache = 刷 CPU 缓存才好（刷到哪好到哪）；
     bigevict = 同 bigcache，另外测试自己抄整张图也会好（十几 MB，把 CPU 缓存里旧的挤掉了）；bigidle = 等到设备空了才好；
     bigmap = GPU 抄出来是好的，CPU 一直看着坏；bigflush = GPU 一抄，CPU 看着也好了；bigbare = 只有没写标记的那些提交坏；
     bigpics = 同 bigwrote，坏的那一帧字形图也传错了；bighang = 同 bigwrote，坏了以后一等设备空就卡死；bigcut = 尾标记也没到；bigdraw = 第 7 次以后每次都坏；bigonce = 只有头一个进程（不算没改过的）的头一次；
     bigearly = 没画完就说画完了；bigref = 图是对的，底稿被改了（每 7 次）；bigtail = 图是对的，尾标记没到；bigsys = 同 bigwrote，分不分块都坏 */
static int big(const char *f) { return fault(f) && tu("rplog") && (tu("gmem") || !strcmp(f, "bigsys")); }
static int any_big(void)
{
	static const char *const all[] = { "bigwrote", "biglate", "bigcache", "bigidle", "bigmap", "bigcut", "bigdraw", "bigonce", "bigsys",
						  "bigevict", "bigflush", "bigbare", "bigpics", "bighang" };
	for (unsigned i = 0; i < sizeof(all) / sizeof(*all); i++)
		if (big(all[i]))
			return 1;
	return 0;
}
static unsigned nth(void);
static struct lins { VkImage i; VkFramebuffer fb; VkDeviceMemory m; uint32_t *px; size_t pitch; uint32_t w, h; } lins[4], *hurt;
static unsigned nlins, shots; /* 交过几次画屏幕那张图的 */
static VkCommandBuffer cut_cb;
static struct { VkCommandBuffer c; VkFence f; struct lins *l; unsigned n; int bare; } subs[8];
static struct { VkCommandBuffer c; int now; } marks[8]; /* 写过标记的命令缓冲，这一次写没写 */
static struct lins *peek; /* bigmap：抄的时候是好的，抄完接着坏 */
static uint32_t *saved, *refs[8];
static unsigned nrefs;
static pthread_mutex_t heal_lock = PTHREAD_MUTEX_INITIALIZER;
enum { TILE = 1440 };
static void heal(void)
{
	pthread_mutex_lock(&heal_lock);
	if (hurt)
		memcpy(hurt->px, saved, hurt->pitch * TILE);
	hurt = NULL;
	pthread_mutex_unlock(&heal_lock);
}
/* 只有 off 起的 size 个字节变好 */
static void heal_part(VkDeviceMemory m, size_t off, size_t size)
{
	pthread_mutex_lock(&heal_lock);
	if (hurt && hurt->m == m && off < hurt->pitch * TILE)
		memmove((char *)hurt->px + off, (char *)saved + off, size < hurt->pitch * TILE - off ? size : hurt->pitch * TILE - off);
	pthread_mutex_unlock(&heal_lock);
}
static void *heal_later(void *x)
{
	usleep(40000);
	heal();
	return x;
}
static void harm(struct lins *l)
{
	pthread_t t;
	if (!saved)
		saved = malloc(l->pitch * TILE);
	pthread_mutex_lock(&heal_lock);
	memcpy(saved, l->px, l->pitch * TILE);
	memset(l->px, 0, l->pitch * TILE);
	hurt = l;
	pthread_mutex_unlock(&heal_lock);
	if (fault("biglate") && !pthread_create(&t, NULL, heal_later, NULL))
		pthread_detach(t);
}
void *memcpy(void *d, const void *s, size_t n)
{
	memmove(d, s, n);
	if (n >= 1296u * 4 * 2852 && hurt && s == (void *)hurt->px && big("bigevict"))
		heal();
	return d;
}
/* 底稿是主程序 calloc 的，从大小认出来 */
extern void *__libc_calloc(size_t, size_t);
void *calloc(size_t n, size_t m)
{
	void *p = __libc_calloc(n, m);
	if (n == 1296 * 4 && m == 2852 && nrefs < 8)
		refs[nrefs++] = p;
	return p;
}
/* ---- 分块写回漏掉没画到的小块（texels.h 的 tx_plan 查的那种）----
   GH_REG = 一个文件：假的寄存器，0x8800 起 512 个，后面是交过几次。跨进程一直留着，像真的 GPU。有它才有下面这些：
     GH_BAD = 寄存器:值（十六进制，可以有几个，逗号分开）。写回一块的时候哪个是这个值，清屏以后没画到过的 32x8 小块就不写回，内存里留着以前的内容；
     GH_LEAK = 每这么多次提交，开头三次之前有「别人」把 GH_BAD 的头一个改成坏的值，过后改回 0；GH_ALSO = 寄存器:值，那个「别人」顺手也改了它，
       过后改回 0：和毛病没关系，只是碰巧一起变；GH_SKIP = 每这么多次提交漏三次，和寄存器没关系。
       这两样都要等故意留 1 的那个程序停了 0.3 秒以后才有：不然前面那几轮就先碰上了；
     驱动照补丁 0016、0017 做：分块时每块开头写 8816 = 1（nocrcntl 不写）、88f0 = 0（nocntl4 不写），再写 TU_RB_POKE；写回之前 88f0、TU_RB_POKE
       又写一遍；rbnote 抄寄存器，写回前那份在第二遍以前。
   GH_FAKE 里：nonote = 驱动不认得抄寄存器的编号；badnote = 抄来的全是 0；skipodd = 漏的时候还弄坏一块画过的；
     nopatch = 驱动里没有补丁 0017；headonly = 只在每块开头写，写回之前没写；midbin = 每五次提交有一次，块画到一半时有「别人」把 88f0 改成 1；
     late = 每五次提交有一次，最后一次写 0 以后、写回以前又被改成 1，只在旁边有高优先级的（hiprio）在画的时候；
     GH_IDLE = 微秒：显卡空下来超过这么久就断电，寄存器全清零（公开的内核里约 300）；
     heals = 留下的 1 等不到下一次提交就变回 0；heals3 = 只留得住三分之一；
     notemask = 分块里抄寄存器就不漏（多等的那一下把毛病盖住了）；
     planthang = 往 88f0 写 1 的那个程序自己卡死；rawhang = nocntl4 的程序画到第四次卡死；pokestuck = 写回 0 的那个卡死 */
struct regs { uint32_t v[512], n; int64_t planted; /* 上次有人故意往 88f0 写 1 是什么时候（毫秒） */ int busy; /* 一次只做一个提交，像真的 GPU */
	int64_t hi, end; int fly; /* 上次有高优先级的在画（毫秒）；上次画完一次（纳秒）；交了还没等到的有几次 */ };
static struct regs *regs(void)
{
	static struct regs *m;
	const char *f = getenv("GH_REG");
	struct stat st;
	int fd;
	if (m || !f)
		return m;
	fd = (int)syscall(SYS_openat, AT_FDCWD, f, O_CREAT | O_RDWR | O_CLOEXEC, 0600);
	if (fd < 0 || fstat(fd, &st) || (st.st_size < (off_t)sizeof(*m) && ftruncate(fd, sizeof(*m))))
		abort();
	m = mmap(NULL, sizeof(*m), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	close(fd);
	return m;
}
struct box { int x0, y0, x1, y1, pass; };
static struct rec {
	VkCommandBuffer c;
	VkFence f;
	struct lins *l;             /* 画的是哪张屏幕那样的图 */
	struct box clear, q[700];   /* 清的范围；画了哪些方块，pass：画屏幕的第几个通道 */
	int nq, passes, on, skip;
	int bins[64], nb;           /* 每个通道分几块 */
	uint32_t *note, cap;        /* 抄到哪，最多几份 */
} recs[8];
static uint32_t *was[4]; /* 每张屏幕那样的图，上一次画完是什么样 */
static struct rec *rec_of(VkCommandBuffer c)
{
	for (unsigned k = 0; k < 8 && regs(); k++)
		if (!recs[k].c || recs[k].c == c) {
			recs[k].c = c;
			return &recs[k];
		}
	return NULL;
}
static VkResult VKAPI_CALL f_BeginCommandBuffer(VkCommandBuffer c, const VkCommandBufferBeginInfo *i)
{
	struct rec *r = rec_of(c);
	if (r)
		*r = (struct rec){ .c = c };
	return NEXT(BeginCommandBuffer)(c, i);
}
static void rec_pass(VkCommandBuffer c, struct lins *l, const VkRenderPassBeginInfo *bi, int clears, int bins)
{
	struct rec *r = rec_of(c);
	const VkRect2D a = bi->renderArea;
	if (!r)
		return;
	r->on = l != NULL;
	if (r->nb < 64)
		r->bins[r->nb++] = bins;
	if (!l)
		return;
	if (!r->passes++ && clears)
		r->clear = (struct box){ a.offset.x, a.offset.y, a.offset.x + (int)a.extent.width, a.offset.y + (int)a.extent.height, 0 };
	r->l = l;
}
static void rec_quad(VkCommandBuffer c, const void *p, uint32_t n)
{
	struct rec *r = rec_of(c);
	const float *d = p;
	if (r && r->on && n == 52 && r->nq < 700)
		r->q[r->nq++] = (struct box){ (int)d[0], (int)d[1], (int)(d[0] + d[2]), (int)(d[1] + d[3]), r->passes };
}
static int covers(const struct box *b, int x0, int y0, int x1, int y1) { return b->x0 < x1 && b->x1 > x0 && b->y0 < y1 && b->y1 > y0; }
static void put_note(struct rec *r, const struct regs *m, uint32_t *n, uint32_t what)
{
	static const struct { uint16_t reg, count; } list[] = { { 0x8810, 7 }, { 0x88d0, 23 }, { 0x88e8, 3 }, { 0x88f0, 2 }, { 0x8927, 2 } };
	uint32_t *o = r->note + *n * 64, k = 1;
	if (!r->note || *n >= r->cap)
		return;
	++*n;
	for (unsigned i = 0; i < 5; i++)
		for (unsigned j = 0; j < list[i].count; j++)
			o[k++] = fault("badnote") ? 0 : m->v[list[i].reg - 0x8800 + j];
	__atomic_store_n(o, what, __ATOMIC_RELEASE);
}
static void poke_regs(struct regs *m)
{
	const char *p = getenv("TU_RB_POKE");
	unsigned a, v;
	int used;
	for (; p && sscanf(p, "%x:%x%n", &a, &v, &used) == 2; p++) {
		m->v[a - 0x8800] = v;
		if (*(p += used) != ',')
			break;
	}
}
static int64_t ns_now(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000ll + t.tv_nsec;
}
static int64_t ms_now(void) { return ns_now() / 1000000; }
static VkFence flying[8]; /* 这个进程交了、还没等到的 */
static void landed(VkFence f)
{
	for (unsigned k = 0; k < 8; k++)
		if (flying[k] == f && regs())
			flying[k] = VK_NULL_HANDLE, regs()->end = ns_now(), __atomic_fetch_sub(&regs()->fly, 1, __ATOMIC_RELEASE);
}
/* 交出去的时候按次序把这一次过一遍：开头的寄存器、每块写了什么、写回时该不该漏 */
static void rec_submit(VkCommandBuffer c, VkFence f)
{
	struct regs *m = regs();
	struct rec *r = m ? rec_of(c) : NULL;
	const char *leak = getenv("GH_LEAK"), *bad = getenv("GH_BAD"), *poke = getenv("TU_RB_POKE"), *also = getenv("GH_ALSO"), *any = getenv("GH_SKIP");
	const int ours = !tu("nocntl4") && !fault("nopatch"), alone = m && ms_now() - m->planted > 300;
	unsigned reg = 0, val = 0, reg3 = 0, val3 = 0, a, v;
	uint32_t n = 0;
	int mid, after;
	if (!r)
		return;
	if (bad)
		sscanf(bad, "%x:%x", &reg, &val);
	if (also)
		sscanf(also, "%x:%x", &reg3, &val3);
	r->f = f;
	for (int k = 0; __atomic_exchange_n(&m->busy, 1, __ATOMIC_ACQUIRE) && k < 20000; k++) /* 拿着它的进程被杀了：等两秒就不等了 */
		usleep(100);
	if (getenv("GH_IDLE") && !m->fly && ns_now() - m->end > atoi(getenv("GH_IDLE")) * 1000ll)
		memset(m->v, 0, sizeof(m->v));
	for (unsigned k = 0; k < 8 && f; k++)
		if (!flying[k]) {
			flying[k] = f, __atomic_fetch_add(&m->fly, 1, __ATOMIC_RELAXED);
			break;
		}
	if (r->l) {
		const long k = r->l - lins;
		const unsigned every = leak ? (unsigned)atoi(leak) : any ? (unsigned)atoi(any) : 0;
		if (!was[k])
			was[k] = malloc(r->l->pitch * r->l->h), memcpy(was[k], r->l->px, r->l->pitch * r->l->h);
		if (leak && reg && alone && m->n % every == every - 3)
			m->v[reg - 0x8800] = val, m->v[reg3 ? reg3 - 0x8800 : 0] = val3;
		if (leak && reg && alone && m->n % every == 0)
			m->v[reg - 0x8800] = 0, m->v[reg3 ? reg3 - 0x8800 : 0] = 0;
		r->skip = any && alone && m->n % every >= every - 3;
		if (fault("heals") || (fault("heals3") && m->n % 3))
			m->v[0xf0] = 0;
		m->n++;
	}
	mid = r->l && fault("midbin") && m->n % 5 == 4;
	after = r->l && fault("late") && m->n % 5 == 4 && ms_now() - m->hi < 100;
	put_note(r, m, &n, 1 << 16);
	for (int i = 0; i < r->nb && gmem(); i++)
		for (int b = 0; b < r->bins[i]; b++) {
			m->v[0xf1] = 1, m->v[0xd8]++;
			if (!tu("nocrcntl"))
				m->v[0x16] = 1;
			if (ours)
				m->v[0xf0] = 0;
			poke_regs(m);
			if (mid)
				m->v[0xf0] = 1;
			put_note(r, m, &n, 2 << 16 | (uint32_t)b);
			if (ours && !fault("headonly"))
				m->v[0xf0] = 0;
			poke_regs(m);
			if (after)
				m->v[0xf0] = 1;
			for (const char *p = bad; p && !r->skip; p = strchr(p, ',') ? strchr(p, ',') + 1 : NULL)
				r->skip = sscanf(p, "%x:%x", &a, &v) == 2 && m->v[a - 0x8800] == v;
			put_note(r, m, &n, 3 << 16 | (uint32_t)b);
		}
	if (poke && !strcmp(poke, "88f0:1"))
		m->planted = ms_now(), m->hi = tu("hiprio") ? m->planted : m->hi;
	__atomic_store_n(&m->busy, 0, __ATOMIC_RELEASE);
	r->skip &= gmem() && r->l && r->clear.x1;
	if (r->note && fault("notemask") && r->cap > 1)
		r->skip = 0;
}
/* 等到了：该漏的小块换回以前的内容 */
static void rec_done(VkFence f)
{
	for (unsigned k = 0; k < 8 && regs(); k++) {
		struct rec *r = &recs[k];
		const size_t pitch = r->l ? r->l->pitch / 4 : 0;
		uint32_t *old;
		if (r->f != f || !r->l)
			continue;
		old = was[r->l - lins];
		for (int y = 0; y < (int)r->l->h && r->skip; y += 8)
			for (int x = 0; x < (int)r->l->w; x += 32) {
				int drawn = !covers(&r->clear, x, y, x + 32, y + 8);
				for (int i = 0; i < r->nq && !drawn; i++)
					drawn = r->q[i].pass == 1 && covers(&r->q[i], x, y, x + 32, y + 8);
				for (int j = y; j < y + 8 && j < (int)r->l->h && !drawn; j++)
					for (int i = x; i < x + 32 && i < (int)r->l->w; i++) {
						int later = 0;
						for (int q = 0; q < r->nq && r->passes > 1 && !later; q++)
							later = r->q[q].pass > 1 && covers(&r->q[q], i, j, i + 1, j + 1);
						if (!later)
							r->l->px[(size_t)j * pitch + (size_t)i] = old[(size_t)j * pitch + (size_t)i];
					}
			}
		if (r->skip && fault("skipodd") && r->nq)
			for (size_t j = 0; j < 200; j++)
				memset(&r->l->px[((size_t)r->q[0].y0 + j) * pitch], 0x33, 1200 * 4);
		memcpy(old, r->l->px, r->l->pitch * r->l->h);
		r->f = VK_NULL_HANDLE;
	}
}
/* 头尾标记 */
static void VKAPI_CALL f_CmdWriteBufferMarkerAMD(VkCommandBuffer c, VkPipelineStageFlagBits st, VkBuffer b, VkDeviceSize o, uint32_t v)
{
	static unsigned count;
	struct rec *r = v >> 8 == 0x524e4f && tu("rbnote") && !fault("nonote") ? rec_of(c) : NULL;
	for (unsigned k = 0; k < 64 && r; k++)
		if (bufs[k].b == b && bufs[k].p) {
			r->note = bufs[k].p + o / 4, r->cap = v & 255;
			return;
		}
	for (unsigned k = 0; k < 8; k++)
		if (!marks[k].c || marks[k].c == c) {
			marks[k].c = c, marks[k].now = 1;
			break;
		}
	if (st == VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT && (big("bigcut") || big("bigtail")) && ++count % 5 == 4) {
		cut_cb = c;
		return;
	}
	NEXT(CmdUpdateBuffer)(c, b, o, 4, &v); /* lavapipe 没有这个扩展。它按录的次序一条条做，写在哪就是到哪 */
}
static VkResult VKAPI_CALL f_DeviceWaitIdle(VkDevice d)
{
	VkResult r = NEXT(DeviceWaitIdle)(d);
	if (big("bighang") && hurt)
		for (;;)
			pause();
	if (big("bigidle"))
		heal();
	return r;
}
static VkResult VKAPI_CALL f_InvalidateMappedMemoryRanges(VkDevice d, uint32_t n, const VkMappedMemoryRange *r)
{
	if ((big("bigcache") || big("bigevict")) && r->size == VK_WHOLE_SIZE)
		heal();
	else if (big("bigcache") || big("bigevict"))
		heal_part(r->memory, r->offset, r->size);
	return NEXT(InvalidateMappedMemoryRanges)(d, n, r);
}
/* 等到了 f：该不该弄坏它画的那张 */
static void big_done(VkFence f)
{
	const unsigned every = getenv("GH_BIG") ? (unsigned)atoi(getenv("GH_BIG")) : 7; /* GH_BIG：改成每这么多次有一次 */
	for (unsigned k = 0; k < 8; k++) {
		if (subs[k].f != f || !subs[k].l)
			continue;
		if (big("bigref") && subs[k].n % 7 == 6)
			for (unsigned i = 0; i < nrefs; i++)
				for (unsigned p = 0; p < 1296 * 1440; p++)
					refs[i][p] ^= 0x00010101;
		if (any_big() && (big("bigcut") ? subs[k].c == cut_cb : big("bigdraw") ? subs[k].n >= 6 : big("bigonce") ? subs[k].n == 6 && !tu("nocntl4") && !nth() : big("bigbare") ? subs[k].bare : subs[k].n % every == every - 1))
			harm(subs[k].l);
		if (subs[k].c == cut_cb)
			cut_cb = VK_NULL_HANDLE;
		subs[k].l = NULL;
	}
}
static VkResult VKAPI_CALL f_QueueSubmit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f)
{
	static int count;
	count++;
	if ((tu("rplog") || getenv("TU_RB_POKE")) && n && s->commandBufferCount)
		rec_submit(s->pCommandBuffers[0], f);
	if (tu("rplog") && n && s->commandBufferCount && f)
		for (unsigned k = 0; k < 8; k++)
			if (subs[k].c == s->pCommandBuffers[0] && subs[k].l) {
				subs[k].f = f, subs[k].n = shots++, subs[k].bare = 0;
				for (unsigned j = 0; j < 8; j++)
					if (marks[j].c == subs[k].c)
						subs[k].bare = !marks[j].now, marks[j].now = 0;
			}
	if (lin_px && !before && tu("rplog")) {
		VkSubresourceLayout l;
		VkImageSubresource sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0 };
		NEXT(GetImageSubresourceLayout)(dev, lin, &sr, &l);
		before = malloc(l.rowPitch * lin_h);
		memcpy(before, lin_px, l.rowPitch * lin_h);
	}
	if (fault("hang") && count == 7)
		for (;;)
			pause();
	if (fault("lost") && count == 7)
		return VK_ERROR_DEVICE_LOST;
	return NEXT(QueueSubmit)(q, n, s, f);
}
static VkResult VKAPI_CALL f_CreateRenderPass(VkDevice d, const VkRenderPassCreateInfo *ci, const VkAllocationCallbacks *a, VkRenderPass *rp)
{
	VkResult r = NEXT(CreateRenderPass)(d, ci, a, rp);
	const VkAttachmentReference *zs = ci->pSubpasses[0].pDepthStencilAttachment;
	const int ms = ci->pAttachments[0].samples > 1;
	for (unsigned i = 0; i < 32; i++)
		if (!passes[i].rp) {
			passes[i] = (struct pass){ .rp = *rp, .load = ci->pAttachments[0].loadOp, .store = ci->pAttachments[0].storeOp, .stencil = zs != NULL, .ms = ms,
						   .n = ms ? 5 : zs && ci->pAttachments[zs->attachment].format == VK_FORMAT_D24_UNORM_S8_UINT ? 3 : 2 };
			break;
		}
	return r;
}
static void VKAPI_CALL f_CmdBeginRenderPass(VkCommandBuffer c, const VkRenderPassBeginInfo *bi, VkSubpassContents sc)
{
	const VkRect2D a = bi->renderArea;
	uint32_t w = a.extent.width, h = a.extent.height, n;
	int linear = 1;
	struct lins *screen = NULL;
	for (unsigned i = 0; i < 32; i++)
		if (passes[i].rp == bi->renderPass)
			now = &passes[i];
	NEWEST(i, nfbs)
		if (fbs[i % 64].f == bi->framebuffer) {
			w = fbs[i % 64].w, h = fbs[i % 64].h, linear = fbs[i % 64].linear;
			break;
		}
	for (unsigned l = 0, k; l < nlins && tu("rplog"); l++)
		if (lins[l].fb == bi->framebuffer) {
			for (k = 0; k < 7 && subs[k].c && subs[k].c != c; k++)
				;
			subs[k].c = c, subs[k].l = &lins[l], subs[k].f = VK_NULL_HANDLE;
			screen = &lins[l];
		}
	/* 驱动的算法：宽按 96 对齐，高平分，按 32 对齐；小图一块就够 */
	n = h < 1216 ? 1 : now->n;
	now->th = ((h + n - 1) / n + 31) / 32 * 32;
	rec_pass(c, screen, bi, now->load == VK_ATTACHMENT_LOAD_OP_CLEAR, (int)n);
	now->part = a.extent.width == w && a.extent.height == h ? (VkRect2D){ 0 } : a;
	if (tu("rplog"))
		fprintf(stderr, "MESA: warning: rp mode=%s bins=1x%u tile=%ux%u layout=full fb=%ux%u area=%d:%d+%ux%u hwbin=0 sub=1 att=37x1%ccs\n",
			gmem() && !(fault("speedmixed") && w < 100) ? "gmem" : "sysmem", n, (w + 95) / 96 * 96, now->th, w, h, a.offset.x, a.offset.y, a.extent.width, a.extent.height,
			linear ? 'l' : fault("noubwc") ? 't' : 'u');
	in_layer = !linear && h < 256 && !now->part.extent.width ? bi->renderArea : (VkRect2D){ 0 };
	rp_now = linear && tu("rplog") && now->load == VK_ATTACHMENT_LOAD_OP_LOAD ? *bi : (VkRenderPassBeginInfo){ 0 };
	if (fault("stcrash") && tu("rplog") && now->stencil)
		*(volatile int *)(uintptr_t)16 = 1;
	NEXT(CmdBeginRenderPass)(c, bi, sc);
}
static void VKAPI_CALL f_CmdClearAttachments(VkCommandBuffer c, uint32_t n, const VkClearAttachment *a, uint32_t m, const VkClearRect *r)
{
	if (fault("mxcrash"))
		*(volatile int *)(uintptr_t)16 = 1;
	NEXT(CmdClearAttachments)(c, n, a, m, r);
}
/* texels.h 的错。前面几种能用 GH_FIX 治好（TU_DEBUG 里有那个词就不错）：
     updrop = 隔一阵漏传一块；upshift = 有的块起点错开 3 列；junkshift = 同上，只在 TU_DEBUG 里有 a2djunk 时；
     uplate = 有的块画完才传到（采样读到上一次的）；layer4、layer16 = 离屏层里有 16x4、16x16 的坏块；layergm = 同 layer4，只在分块时。
   GH_FIX 管不着的：uprand = 每次上传有 1/GH_RAND 的机会漏掉（每个进程的运气不同，按 GH_SEED 那个文件里数到第几个进程定，好重做）；
     uponce = 前 GH_ONCE 个进程同 updrop，之后自己好了；spill = 只重画一条时，条的正下方 24x8 也被写了；half = 画到一半再上传的那种，
     后一半才传的格子里有 16x4 的坏块 */
static int bad_tex(const char *f)
{
	const char *fix = getenv("GH_FIX");
	return fault(f) && tu("rplog") && !(fix && tu(fix));
}
/* 自己是第几个跑 texels.h 的进程，从 0 数 */
static unsigned nth(void)
{
	static int n = -1;
	const char *f = getenv("GH_SEED");
	struct stat st;
	int fd;
	if (n >= 0 || !f)
		return n < 0 ? 0 : (unsigned)n;
	fd = (int)syscall(SYS_openat, AT_FDCWD, f, O_CREAT | O_APPEND | O_WRONLY | O_CLOEXEC, 0600);
	n = fstat(fd, &st) ? 0 : (int)st.st_size;
	if (write(fd, "x", 1) < 0)
		n = 0;
	close(fd);
	return (unsigned)n;
}
/* 1/GH_RAND 的机会 */
static int unlucky(void)
{
	static uint32_t s;
	const char *e = getenv("GH_RAND");
	if (!s)
		s = (nth() + 1) * 2654435761u | 1;
	s ^= s << 13, s ^= s >> 17, s ^= s << 5;
	return e && s % (uint32_t)atoi(e) == 0;
}
static struct { VkCommandBuffer c; VkBuffer b; VkImage i; VkBufferImageCopy r; } tardy[3];
static void VKAPI_CALL f_CmdCopyBufferToImage(VkCommandBuffer c, VkBuffer b, VkImage i, VkImageLayout l, uint32_t n, const VkBufferImageCopy *r)
{
	static unsigned count;
	VkBufferImageCopy x[8];
	memcpy(x, r, n * sizeof(*r));
	if (fault("uprand") && tu("rplog") && unlucky() && !--n)
		return;
	if (big("bigpics") && shots % 7 == 6 && n && r->imageExtent.width <= 64)
		x[0].bufferOffset += 4;
	if (++count % 701 == 700) {
		if ((bad_tex("updrop") || (fault("uponce") && tu("rplog") && getenv("GH_ONCE") && nth() < (unsigned)atoi(getenv("GH_ONCE")))) && !--n)
			return;
		if (bad_tex("upshift") || (fault("junkshift") && tu("a2djunk")))
			x[0].bufferOffset += r->imageExtent.width > 64 ? 0 : 3;
		if (bad_tex("uplate") && n)
			for (unsigned k = 0; k < 3; k++)
				if (!tardy[k].c) {
					tardy[k].c = c, tardy[k].b = b, tardy[k].i = i, tardy[k].r = x[--n];
					break;
				}
		if (!n)
			return;
	}
	NEXT(CmdCopyBufferToImage)(c, b, i, l, n, x);
}
static VkResult VKAPI_CALL f_EndCommandBuffer(VkCommandBuffer c)
{
	for (unsigned k = 0; k < 3; k++)
		if (tardy[k].c == c) {
			NEXT(CmdCopyBufferToImage)(c, tardy[k].b, tardy[k].i, VK_IMAGE_LAYOUT_GENERAL, 1, &tardy[k].r);
			tardy[k].c = VK_NULL_HANDLE;
		}
	return NEXT(EndCommandBuffer)(c);
}
static void VKAPI_CALL f_CmdEndRenderPass(VkCommandBuffer c)
{
	static unsigned count;
	const uint32_t bh = bad_tex("layer16") ? 16 : 4;
	if (in_layer.extent.width && (bad_tex("layer4") || bad_tex("layer16") || (bad_tex("layergm") && gmem())) && ++count % 20 == 19)
		for (uint32_t k = 0; k < 12; k++) {
			static const float col[3][4] = { { 0, 0, 0, 1 }, { 1, 1, 1, 1 }, { 1, 0, 0.5f, 1 } };
			VkClearAttachment a = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT };
			VkClearRect q = { { { (int32_t)(5 + k * k) * 16 % 1100 / 16 * 16, (int32_t)(16 + k % 3 * bh) }, { 16, bh } }, 0, 1 };
			memcpy(a.clearValue.color.float32, col[k % 3], 16);
			if (q.rect.offset.y + bh <= in_layer.extent.height)
				NEXT(CmdClearAttachments)(c, 1, &a, 1, &q);
		}
	in_layer.extent.width = 0;
	if (rp_now.renderPass && (fault("spill") || fault("half"))) {
		const VkRect2D a = rp_now.renderArea;
		const int strip = a.offset.x || a.offset.y;
		VkClearAttachment v = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .clearValue.color.float32 = { 0.2f, 0.4f, 0.6f, 1 } };
		/* 整张字形图贴在 (3,1826)，第 1、3、5、7… 格后一半才传 */
		VkClearRect q = { { { 3 + 64 * 7 + 24, 1826 + 24 }, { 16, 4 } }, 0, 1 };
		if (!strip && fault("half"))
			NEXT(CmdClearAttachments)(c, 1, &v, 1, &q);
		NEXT(CmdEndRenderPass)(c);
		/* 条的下边落在那张字形图上：盖住的地方这一帧「画过」，只是被裁掉了 */
		if (strip && fault("spill") && a.offset.y + a.extent.height >= 1840 && a.offset.y + a.extent.height < 2800) {
			q.rect = rp_now.renderArea = (VkRect2D){ { a.offset.x + 100, a.offset.y + (int32_t)a.extent.height }, { 24, 8 } };
			NEXT(CmdBeginRenderPass)(c, &rp_now, VK_SUBPASS_CONTENTS_INLINE);
			NEXT(CmdClearAttachments)(c, 1, &v, 1, &q);
			NEXT(CmdEndRenderPass)(c);
		}
		return;
	}
	NEXT(CmdEndRenderPass)(c);
}
static VkResult VKAPI_CALL f_CreateImage(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *i)
{
	VkResult r = NEXT(CreateImage)(d, ci, a, i);
	imgs[nimgs % 64].i = *i, imgs[nimgs++ % 64].linear = ci->tiling == VK_IMAGE_TILING_LINEAR;
	if (ci->tiling == VK_IMAGE_TILING_LINEAR)
		lin = *i, lin_w = ci->extent.width, lin_h = ci->extent.height;
	if (ci->tiling == VK_IMAGE_TILING_LINEAR && lin_w == 1296 && lin_h == 2852 && nlins < 4)
		lins[nlins++] = (struct lins){ .i = *i, .w = lin_w, .h = lin_h };
	return r;
}
static VkResult VKAPI_CALL f_CreateImageView(VkDevice d, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *a, VkImageView *v)
{
	VkResult r = NEXT(CreateImageView)(d, ci, a, v);
	views[nviews % 64].v = *v, views[nviews % 64].i = ci->image, views[nviews % 64].linear = 0;
	NEWEST(k, nimgs)
		if (imgs[k % 64].i == ci->image) {
			views[nviews % 64].linear = imgs[k % 64].linear;
			break;
		}
	nviews++;
	return r;
}
static VkResult VKAPI_CALL f_CreateFramebuffer(VkDevice d, const VkFramebufferCreateInfo *ci, const VkAllocationCallbacks *a, VkFramebuffer *f)
{
	VkResult r = NEXT(CreateFramebuffer)(d, ci, a, f);
	fbs[nfbs % 64].f = *f, fbs[nfbs % 64].w = ci->width, fbs[nfbs % 64].h = ci->height, fbs[nfbs % 64].linear = 0;
	NEWEST(k, nviews)
		if (views[k % 64].v == ci->pAttachments[0]) {
			fbs[nfbs % 64].linear = views[k % 64].linear;
			for (unsigned l = 0; l < nlins; l++)
				if (lins[l].i == views[k % 64].i)
					lins[l].fb = *f;
			break;
		}
	nfbs++;
	return r;
}
static VkResult VKAPI_CALL f_BindImageMemory(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o)
{
	if (i == lin)
		lin_mem = m;
	for (unsigned k = 0; k < nlins; k++)
		if (lins[k].i == i)
			lins[k].m = m;
	return NEXT(BindImageMemory)(d, i, m, o);
}
static VkResult VKAPI_CALL f_MapMemory(VkDevice d, VkDeviceMemory m, VkDeviceSize o, VkDeviceSize n, VkMemoryMapFlags f, void **p)
{
	VkResult r = NEXT(MapMemory)(d, m, o, n, f, p);
	if (lin_mem && m == lin_mem)
		lin_px = *p;
	for (unsigned k = 0; k < nlins; k++)
		if (lins[k].m == m) {
			VkImageSubresource sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0 };
			VkSubresourceLayout l;
			NEXT(GetImageSubresourceLayout)(d, lins[k].i, &sr, &l);
			lins[k].px = *p, lins[k].pitch = l.rowPitch;
		}
	for (unsigned i = 0; i < 64; i++)
		if (bufs[i].m == m)
			bufs[i].p = *p;
	return r;
}
static VkResult VKAPI_CALL f_BindBufferMemory(VkDevice d, VkBuffer b, VkDeviceMemory m, VkDeviceSize o)
{
	bufs[nbufs % 64].b = b, bufs[nbufs % 64].p = NULL, bufs[nbufs++ % 64].m = m;
	return NEXT(BindBufferMemory)(d, b, m, o);
}
static void VKAPI_CALL f_CmdCopyImageToBuffer(VkCommandBuffer c, VkImage i, VkImageLayout l, VkBuffer b, uint32_t n, const VkBufferImageCopy *r)
{
	for (unsigned k = 0; k < 64 && tu("rplog"); k++)
		if (bufs[k].b == b)
			grab = any_big() ? NULL : bufs[k].p, grab_w = r->imageExtent.width, grab_h = r->imageExtent.height;
	if (big("bigmap") && hurt)
		peek = hurt;
	if (big("bigmap") || big("bigflush"))
		heal();
	NEXT(CmdCopyImageToBuffer)(c, i, l, b, n, r);
}
static void VKAPI_CALL f_DestroyImage(VkDevice d, VkImage i, const VkAllocationCallbacks *a)
{
	if (i == lin) {
		lin = VK_NULL_HANDLE, lin_mem = VK_NULL_HANDLE, lin_px = NULL;
		free(before);
		before = NULL;
	}
	NEXT(DestroyImage)(d, i, a);
}
static void VKAPI_CALL f_GetPhysicalDeviceProperties2(VkPhysicalDevice p, VkPhysicalDeviceProperties2 *o)
{
	NEXT_I(GetPhysicalDeviceProperties2)(p, o);
	for (VkBaseOutStructure *x = o->pNext; x; x = x->pNext)
		if (x->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES && getenv("GH_TURNIP"))
			((VkPhysicalDeviceDriverProperties *)x)->driverID = VK_DRIVER_ID_MESA_TURNIP;
}
/* 按 store0 的样子改一张图。was = 画之前的内容，NULL = 全 0。已经改过的（左上角不是自己的坐标）不再改 */
static void misplace(uint32_t *px, size_t pitch, uint32_t w, uint32_t h, uint32_t th, const uint32_t *was)
{
	const size_t size = pitch * h * 4;
	uint32_t *old;
	if (px[0] & 0xFFFFFF)
		return;
	old = malloc(size);
	memcpy(old, px, size);
	for (size_t y = th; y < h; y++)
		for (size_t x = 0; x < w; x++)
			px[y * pitch + x] = was ? was[y * pitch + x] : 0;
	for (size_t y0 = th; y0 < h; y0 += th)
		for (size_t y = 0; y < th && y0 + y < h; y++)
			for (size_t x = 0; x < w; x++) {
				/* 片 = (x/32 + y/32) % 3，片里的列号不变 */
				const size_t k = x / 32, from = fault("row0") ? k : k / 3 * 3 + (k % 3 + 3 - y0 / 32 % 3) % 3;
				if (from * 32 + x % 32 < w)
					px[y * pitch + x] = old[(y0 + y) * pitch + from * 32 + x % 32];
			}
	free(old);
}
/* 只重画了第二块里的一条：那一条写到了第一块里同样的位置（低一整块 = 1440 行，是 96 的倍数，竖条不乱），它自己的地方没人写 */
static void misplace_part(uint32_t *px, size_t pitch, VkRect2D a, uint32_t th, const uint32_t *was)
{
	const size_t x = (size_t)a.offset.x, y0 = (size_t)a.offset.y;
	if (y0 < th || (px[(y0 - th) * pitch + x] & 0xFFFFFF) == (x | y0 << 12))
		return;
	for (size_t y = y0; y < y0 + a.extent.height; y++) {
		memcpy(&px[(y - th) * pitch + x], &px[y * pitch + x], a.extent.width * 4);
		memcpy(&px[y * pitch + x], &was[y * pitch + x], a.extent.width * 4);
	}
}
static void spoil(void)
{
	VkImageSubresource sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0 };
	VkSubresourceLayout l;
	uint32_t *old;
	size_t pitch;
	NEXT(GetImageSubresourceLayout)(dev, lin, &sr, &l);
	pitch = l.rowPitch / 4;
	if (store0(0) && now && now->part.extent.width) {
		misplace_part(lin_px, pitch, now->part, now->th, before);
		return;
	}
	if (store0(0)) {
		misplace(lin_px, pitch, lin_w, lin_h, now ? now->th : 1216, before);
		return;
	}
	old = malloc(l.rowPitch * lin_h);
	memcpy(old, lin_px, l.rowPitch * lin_h);
	for (size_t y = 0; y < lin_h; y++)
		for (size_t x = 0; x < lin_w; x++) {
			size_t sx = x / 32 % 3 == 2 && x >= 96 ? x - 96 : x, sy = y >= 608 && y + 1216 < lin_h ? y + 1216 : y;
			if (sx >= lin_w)
				continue;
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
	late(); /* 第一次等画完就记下开跑的时刻 */
	if (getenv("GH_SLOW") && tu("rplog"))
		usleep((useconds_t)atoi(getenv("GH_SLOW")) * 1000);
	{
		static int waits;
		const char *poke = getenv("TU_RB_POKE");
		waits += tu("rplog");
		if ((fault("planthang") && poke && !strcmp(poke, "88f0:1")) || (fault("pokestuck") && poke && !strcmp(poke, "88f0:0")) || (fault("rawhang") && tu("nocntl4") && !poke && waits == 4))
			for (;;)
				pause();
	}
	if (n == 1 && regs()) {
		VkResult r = NEXT(WaitForFences)(d, n, f, all, t);
		if (r == VK_SUCCESS)
			landed(*f);
		if (tu("rplog"))
			rec_done(*f);
		return r;
	}
	if (n == 1 && (any_big() || big("bigref") || big("bigtail"))) {
		VkResult r = NEXT(WaitForFences)(d, n, f, all, t);
		if (peek)
			memset(peek->px, 0, peek->pitch * TILE), peek = NULL;
		big_done(*f);
		return r;
	}
	if (n == 1 && big("bigearly"))
		for (unsigned k = 0; k < 8; k++)
			if (subs[k].f == *f && subs[k].l) {
				subs[k].l = NULL;
				if (subs[k].n % 7 == 6)
					return VK_SUCCESS;
			}
	if (grab) {
		VkResult r = NEXT(WaitForFences)(d, n, f, all, t);
		if (store0(1))
			misplace(grab, grab_w, grab_w, grab_h, now ? now->th : 1216, NULL);
		grab = NULL;
		return r;
	}
	if (lin_px && fault("mxhang") && tu("rplog") && now && now->stencil)
		for (;;)
			pause();
	if (fault("mxtimeout") && tu("rplog") && now && now->ms)
		return VK_TIMEOUT;
	/* 不写回的通道：分块内存里画的，内存看不出来 */
	if (lin_px && tu("rplog") && gmem() && now && now->store == VK_ATTACHMENT_STORE_OP_DONT_CARE && !now->ms) {
		VkResult r = NEXT(WaitForFences)(d, n, f, all, t);
		memset(lin_px, 0x5A, lin_w * 4 * lin_h);
		return r;
	}
	if (fault("anytimeout") && !all)
		return VK_TIMEOUT;
	if (fault("earlywait") && t == UINT64_MAX)
		return VK_SUCCESS; /* 谎报完成 */
	if (lin_px && strips()) {
		VkResult r = NEXT(WaitForFences)(d, n, f, all, t);
		if (tu("rplog"))
			NEXT(QueueWaitIdle)(queue); /* 几张图轮着提交时，别的可能还在画 */
		spoil();
		return r;
	}
	if (lin_px && fault("gmemhang") && tu("gmem"))
		for (;;)
			pause();
	return NEXT(WaitForFences)(d, n, f, all, t);
}
/* ---- 分块快不快（speed.h）----
   GH_SPEED = 三样各要几微秒，「分块:不分块,…」，照 speed.h 的次序：时间戳里读出来的就是这么多（每帧再晃百分之二）；没写就是真的软件渲染那么久。
   GH_SWING = 百分之几：分块的那个进程一轮慢这么多、一轮快这么多；GH_HEAT = 百分之几：两边每轮都比上一轮多慢这么多。
   GH_FAKE 里：speednots = 没有时间戳；speedmixed = 小的图不照着分块；speedenv = 带了两种画法以外的词就崩；speedhang、speedcrash = 分块的画到第 200 帧卡死、崩溃；speedlost = 同上，丢了设备 */
static void VKAPI_CALL f_GetPhysicalDeviceQueueFamilyProperties(VkPhysicalDevice p, uint32_t *n, VkQueueFamilyProperties *q)
{
	NEXT_I(GetPhysicalDeviceQueueFamilyProperties)(p, n, q);
	for (uint32_t i = 0; q && i < *n && fault("speednots"); i++)
		q[i].timestampValidBits = 0;
}
static VkResult VKAPI_CALL f_GetQueryPoolResults(VkDevice d, VkQueryPool q, uint32_t first, uint32_t n, size_t size, void *data, VkDeviceSize stride, VkQueryResultFlags f)
{
	static int last = -1, visit[3];
	static unsigned count;
	const VkResult r = NEXT(GetQueryPoolResults)(d, q, first, n, size, data, stride, f);
	const char *e = getenv("GH_SPEED"), *swing = getenv("GH_SWING"), *heat = getenv("GH_HEAT");
	const int scene = (int)(first / 12);
	uint64_t *t = data;
	double us[2] = { 0, 0 };
	if (++count == 200 && tu("gmem")) {
		if (fault("speedhang"))
			for (;;)
				pause();
		if (fault("speedcrash"))
			*(volatile int *)(uintptr_t)16 = 1;
		if (fault("speedlost"))
			return VK_ERROR_DEVICE_LOST;
	}
	for (int k = 0; e && k < scene; k++)
		e = strchr(e, ',') ? strchr(e, ',') + 1 : NULL;
	if (!e || n != 2 || sscanf(e, "%lf:%lf", &us[0], &us[1]) != 2)
		return r;
	if (scene != last)
		visit[last = scene]++;
	us[0] *= 1 + (swing ? atoi(swing) : 0) * (visit[scene] % 2 ? 0.01 : -0.01);
	t[1] = t[0] + (uint64_t)(us[!gmem()] * (1 + (heat ? atoi(heat) : 0) * 0.01 * (visit[scene] - 1)) * (1 + (double)(count % 5) * 0.005) * 1000);
	return r;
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
	uint32_t w[32];
	memcpy(w, p, n);
	if (regs() && tu("rplog"))
		rec_quad(c, p, n);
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
	H(CreateImageView) H(CreateFramebuffer) H(CreateRenderPass) H(CmdBeginRenderPass) H(CmdClearAttachments) H(BindBufferMemory) H(CmdCopyImageToBuffer)
	H(CmdCopyBufferToImage) H(EndCommandBuffer) H(CmdEndRenderPass) H(CmdWriteBufferMarkerAMD) H(DeviceWaitIdle) H(InvalidateMappedMemoryRanges) H(BeginCommandBuffer)
	H(GetPhysicalDeviceQueueFamilyProperties) H(GetQueryPoolResults)
#undef H
	return NULL;
}
static PFN_vkVoidFunction VKAPI_CALL f_GetDeviceProcAddr(VkDevice d, const char *n)
{
	PFN_vkVoidFunction p = fault("nomarker") && !strcmp(n, "vkCmdWriteBufferMarkerAMD") ? NULL : hook(n);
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
	/* 显卡频率：GH_MHZ=分块:不分块。没写就跟手机上的 App 一样，不给读 */
	if (!strncmp(path, "/sys/class/kgsl/", 16)) {
		const char *e = getenv("GH_MHZ");
		char b[32];
		int fd, hz[2];
		if (!e || strcmp(path + 16, "kgsl-3d0/clock_mhz") || sscanf(e, "%d:%d", &hz[0], &hz[1]) != 2)
			return errno = EACCES, -1;
		fd = memfd_create("mhz", MFD_CLOEXEC);
		return write(fd, b, (size_t)snprintf(b, sizeof(b), "%d\n", hz[!gmem()])) > 0 ? fd : -1;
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
