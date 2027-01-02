// mapper.qti.so：手机自带的高通 Vulkan 驱动要的「内存组件」（AIMapper 第 5 版），只回答虚拟机里的图形缓冲。设计见 ../../docs/gpu-adreno.md 第 4 节。
//
// 客户机的图形缓冲（ranchu 的句柄）里没有 dma-buf，只有宿主 ColorBuffer 的编号；/dev/vmbuf 按编号给一个 dma-buf。这里把这两样接起来，别的都答「不支持」。
// 没有用到高通的任何头文件：要哪些字段、多长，来自驱动自己的调用（反汇编查实，没在手机上跑过）。全都报成线性、不压缩。
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include "../include/vmbuf_uapi.h"
#include "shim.h"

#define BGRA 0x40000000u /* 加在编号上：客户机当 BGRA 用。和 turnip/patches/0001 里的 VMBUF_CB_BGRA 是同一个 */

struct handle { int version, numFds, numInts, data[]; };
/* ranchu 的 cb_handle_30_t：data[] 里的位置，和 turnip/patches/0001 一样 */
enum { W_MAGIC = 2, W_CB = 3, W_FORMAT = 4, W_WIDTH = 10, W_HEIGHT = 11, WORDS = 23 };

/* 驱动来问的字段（名字是 "QTI"） */
enum { Q_BUFFER_ID = 1, Q_USAGE = 9, Q_ALLOCATION_SIZE = 10, Q_COMPRESSION = 12, Q_PLANE_LAYOUTS = 15, Q_STRIDE = 23, Q_INTERLACED = 10002, Q_FD = 10012,
       Q_ALIGNED_HEIGHT = 10015, Q_CUSTOM_STRIDE = 10021, Q_CUSTOM_HEIGHT = 10022, Q_RGB_ADDR = 10023, Q_BASE_ADDRESS = 10039, Q_IS_UBWC = 10040, Q_IS_TILE = 10041,
       Q_FORMAT_ALLOCATED = 10044 };
/* 驱动会来问、我们特意答「不支持」的。只有 YUV 或压缩的缓冲才问前两样（色彩空间），我们没有这两种；第三样是高通自己分配器才有的整块描述，
 * 答了它就只信那一块，不再问行宽，所以绝不能答 */
enum { Q_DATASPACE = 17, Q_COLOR_SPACE = 10037, Q_GRAPHICS_METADATA = 10004 };
enum { E_BAD_BUFFER = 2, E_UNSUPPORTED = 7 }; /* AIMapper_Error */

/* 平面表：8 个平面，一个 92 字节，末尾是个数。RGB 的缓冲驱动读这几处（三个版本反汇编查实）：平面的起点、行距（都是字节）、个数。
 * 每像素位数和里面的分量表只有 YUV 才读；别的字段没有核实过，留 0 */
struct planes {
	struct { int32_t offset, bits, unknown[16], pitch, unknown2[4]; } p[8];
	uint32_t n;
	uint32_t pad[4];
};
_Static_assert(sizeof(struct planes) == 756 && offsetof(struct planes, p[0].pitch) == 72 && offsetof(struct planes, p[1]) == 92 && offsetof(struct planes, n) == 736, "QTI 的平面表");

struct info { uint32_t cb, height, pitch, bpp; uint64_t size; int fmt; };

/* 编号只增不重用，同一个编号的大小和行宽不变，所以可以记着。只记数字，不记 fd */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static struct info seen[1024];
static int dev = -1;
/* 借给驱动的 fd：它自己再复制一份，不关我们的。下一次来要、或者外层那次调用完了，由我们关 */
static _Thread_local int lent = -1;

SHIM_API void vmshim_end(void)
{
	int e = errno;

	if (lent >= 0)
		close(lent);
	lent = -1;
	errno = e;
}

static uint32_t bpp_of(int f)
{
	switch (f) {
	case 1: case 2: case 5: case 0x2b: return 4; /* RGBA、RGBX、BGRA、1010102 */
	case 4: return 2;                            /* 565 */
	case 0x16: return 8;                         /* 半精度浮点 */
	}
	return 0;
}

static int vmbuf(void)
{
	int d = __atomic_load_n(&dev, __ATOMIC_ACQUIRE), none = -1;

	if (d >= 0)
		return d;
	d = open("/dev/vmbuf", O_RDWR | O_CLOEXEC);
	if (d < 0 || __atomic_compare_exchange_n(&dev, &none, d, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE))
		return d;
	close(d);
	return none;
}

/* 宿主那块里真正存的排法，要和句柄上写的是同一种；有没有透明度不影响排法 */
static int same_order(int f, uint32_t fourcc)
{
#define CC(s) ((uint32_t)(s)[0] | (uint32_t)(s)[1] << 8 | (uint32_t)(s)[2] << 16 | (uint32_t)(s)[3] << 24)
	switch (f) {
	case 1: case 2: return fourcc == CC("AB24") || fourcc == CC("XB24");
	case 5: return fourcc == CC("AR24") || fourcc == CC("XR24");
	case 4: return fourcc == CC("RG16");
	case 0x2b: return fourcc == CC("AB30") || fourcc == CC("XB30");
	case 0x16: return fourcc == CC("AB4H") || fourcc == CC("XB4H");
	}
#undef CC
	return 0;
}

/* fd 不是 NULL：也要一个 dma-buf，归调用的人 */
static int ask(const struct handle *h, struct info *o, int *fd)
{
	struct vmbuf_buf b;
	uint32_t cb, bpp;
	int f, r;

	if (!h || h->version != 12 || h->numFds < 0 || h->numFds > 2 || h->numFds + h->numInts != WORDS || (uint32_t)h->data[W_MAGIC] != 0xABFABFA2u || !h->data[W_CB])
		return -E_BAD_BUFFER;
	f = h->data[W_FORMAT];
	cb = (uint32_t)h->data[W_CB];
	if (f == 0x13 || f == 0x23 || f == 0x36 || f == 0x32315659)
		f = 1; /* 视频和相机的格式在宿主上已经是 RGBA */
	bpp = bpp_of(f);
	if (!bpp)
		return -E_UNSUPPORTED;
	pthread_mutex_lock(&mu);
	*o = seen[cb % 1024];
	pthread_mutex_unlock(&mu);
	if (o->cb == cb && !fd)
		return 0;
	b = (struct vmbuf_buf){ .cb = cb | (f == 5 ? BGRA : 0), .fd = -1 };
	do
		r = ioctl(vmbuf(), VMBUF_GET, &b);
	while (r < 0 && errno == EINTR);
	if (r < 0 || b.fd < 0)
		return -E_BAD_BUFFER;
	/* 显卡的行宽按 64 字节、至少 16 个像素对齐：每像素 8 字节的是 128 */
	if (b.modifier || b.stride % (bpp == 8 ? 128 : 64) || b.stride < (uint64_t)b.width * bpp || b.size < (uint64_t)b.stride * b.height || b.size > UINT32_MAX ||
	    !same_order(f, b.fourcc) || b.width < (uint32_t)h->data[W_WIDTH] || b.height < (uint32_t)h->data[W_HEIGHT]) {
		close(b.fd);
		return -E_BAD_BUFFER;
	}
	*o = (struct info){ cb, b.height, b.stride, bpp, b.size, f };
	pthread_mutex_lock(&mu);
	seen[cb % 1024] = *o;
	pthread_mutex_unlock(&mu);
	if (fd)
		*fd = b.fd;
	else
		close(b.fd);
	return 0;
}

SHIM_API int vmshim_info(const void *handle, struct vmshim_buf *o)
{
	struct info i;
	int r = ask(handle, &i, NULL);

	if (r)
		return r;
	*o = (struct vmshim_buf){ i.pitch / i.bpp, i.height, i.fmt, i.pitch };
	return 0;
}

SHIM_API void vmshim_test_free(struct vmshim_test *t)
{
	if (t->fd >= 0)
		close(t->fd);
	if (t->dev >= 0)
		close(t->dev); /* 测试缓冲跟着它没了 */
	t->fd = t->dev = -1;
}

SHIM_API int vmshim_test_new(uint32_t w, uint32_t h, struct vmshim_test *t)
{
	struct vmbuf_test b = { .width = w, .height = h, .fourcc = 0x34324241 /* AB24 */ };
	struct info i;
	int r;

	*t = (struct vmshim_test){ .fd = -1, .dev = open("/dev/vmbuf", O_RDWR | O_CLOEXEC) };
	_Static_assert(sizeof(t->handle) == sizeof(struct handle) + WORDS * sizeof(int), "句柄的大小");
	if (t->dev < 0 || ioctl(t->dev, VMBUF_TEST_ALLOC, &b)) {
		r = -errno;
		vmshim_test_free(t);
		return r;
	}
	t->handle[0] = 12, t->handle[2] = WORDS;
	t->handle[3 + W_MAGIC] = (int)0xABFABFA2u, t->handle[3 + W_CB] = (int)b.cb, t->handle[3 + W_FORMAT] = 1;
	t->handle[3 + W_WIDTH] = (int)w, t->handle[3 + W_HEIGHT] = (int)h;
	r = ask((const struct handle *)t->handle, &i, &t->fd);
	if (r) {
		vmshim_test_free(t);
		return r;
	}
	t->pitch = i.pitch, t->size = i.size;
	return 0;
}

struct type { const char *name; int64_t value; };

/* 回的是这一项有多长；给的地方刚好这么大才写 */
static int32_t get_metadata(const struct handle *h, struct type t, void *out, size_t n)
{
	struct info i;
	uint64_t v = 0;
	int32_t need = 4;
	int fd = -1, r;

	if (!t.name || strcmp(t.name, "QTI"))
		return -E_UNSUPPORTED;
	r = ask(h, &i, t.value == Q_FD && out && n == 4 ? &fd : NULL);
	if (r)
		return r;
	switch (t.value) {
	case Q_BUFFER_ID: v = i.cb; need = 8; break;
	case Q_USAGE: v = 0x300; need = 8; break; /* 显卡读、写 */
	case Q_ALLOCATION_SIZE: v = i.size; break;
	case Q_STRIDE: case Q_CUSTOM_STRIDE: v = i.pitch / i.bpp; break;
	case Q_ALIGNED_HEIGHT: case Q_CUSTOM_HEIGHT: v = i.height; break;
	case Q_FORMAT_ALLOCATED: v = (uint32_t)i.fmt; break;
	case Q_INTERLACED: break;
	case Q_FD:
		if (fd >= 0) {
			vmshim_end();
			lent = fd;
		}
		v = (uint32_t)fd;
		break;
	case Q_COMPRESSION: case Q_IS_UBWC: case Q_IS_TILE: case Q_BASE_ADDRESS: case Q_RGB_ADDR: need = 8; break;
	case Q_PLANE_LAYOUTS:
		/* 答「成功，0 个平面」的话，驱动不再用它自己按 Q_STRIDE 算的行距，行距就成了 0：整屏画在第 0 行上（v182 的真机） */
		need = sizeof(struct planes);
		if (out && n == sizeof(struct planes)) {
			struct planes *p = memset(out, 0, n);

			p->p[0].bits = (int32_t)i.bpp * 8;
			p->p[0].pitch = (int32_t)i.pitch;
			p->n = 1;
		}
		return need;
	case Q_DATASPACE: case Q_COLOR_SPACE: case Q_GRAPHICS_METADATA:
	default: return -E_UNSUPPORTED; /* 驱动自己有退路 */
	}
	if (out && n == (size_t)need)
		memcpy(out, &v, n);
	return need;
}

static int no(void) { return E_UNSUPPORTED; }

typedef int (*fn)(void);
struct mapper { uint32_t version; fn a[7]; int32_t (*get_metadata)(const struct handle *, struct type, void *, size_t); fn b[7]; };
_Static_assert(offsetof(struct mapper, get_metadata) == 0x40 && sizeof(struct mapper) == 0x80, "AIMapperV5");
static struct mapper m = { 5, { no, no, no, no, no, no, no }, get_metadata, { no, no, no, no, no, no, no } };

SHIM_API const uint32_t ANDROID_HAL_MAPPER_VERSION = 5;
SHIM_API int AIMapper_loadIMapper(struct mapper **o)
{
	*o = &m;
	return 0;
}
