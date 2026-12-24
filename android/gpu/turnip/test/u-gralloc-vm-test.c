// u_gralloc_vm.c（补丁新加的 gralloc 后端）的主机测试：句柄校验、存储校验、fd 归属。
// /dev/vmbuf 是假的：VMBUF_GET 每次给一个新的 memfd，跟真驱动一样。编译和运行见 ../check.sh

#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#include "util/log.h"
#include "util/u_gralloc/u_gralloc_internal.h"

static int fake_open(const char *path, int flags);
static int fake_ioctl(int fd, unsigned long req, void *arg);
static int fake_close(int fd);
#define open fake_open
#define ioctl fake_ioctl
#define close fake_close
#include "util/u_gralloc/u_gralloc_vm.c"
#undef open
#undef ioctl
#undef close

void mesa_log(enum mesa_log_level l, const char *tag, const char *fmt, ...) {}

static bool have_dev = true;
static int live, gets, ioctl_errno, eintr;
static struct vmbuf_buf st; /* 假驱动的回答（cb 用来核对） */
static uint32_t want_flag;  /* 编号里该带的记号 */

static int fake_open(const char *path, int flags)
{
	assert(!strcmp(path, "/dev/vmbuf") && (flags & O_CLOEXEC));
	if (!have_dev)
		return errno = ENOENT, -1;
	live++;
	return open("/dev/null", O_RDWR | O_CLOEXEC);
}
static int fake_ioctl(int fd, unsigned long req, void *arg)
{
	struct vmbuf_buf *b = arg;
	assert(req == VMBUF_GET);
	gets++;
	if (eintr && eintr-- > 0)
		return errno = EINTR, -1;
	if (ioctl_errno)
		return errno = ioctl_errno, -1;
	assert(b->cb == (st.cb | want_flag) && b->fd == -1);
	*b = st;
	b->fd = memfd_create("cb", MFD_CLOEXEC);
	live++;
	return 0;
}
static int fake_close(int fd)
{
	assert(close(fd) == 0);
	live--;
	return 0;
}

/* 跟安卓 14 ranchu 分配服务写出来的一样：fd 个数 + 整数个数 = 23 */
struct handle { native_handle_t h; int data[23]; };
static struct handle mk(int fds, uint32_t cb, int fmt, uint32_t w, uint32_t h)
{
	struct handle x = { .h = { .version = 12, .numFds = fds, .numInts = 23 - fds } };
	int *d = x.data;
	d[0] = fds > 0 ? 1000 : -1;
	d[1] = fds > 1 ? 1001 : -1;
	d[2] = (int)0xABFABFA2u, d[3] = cb, d[4] = fmt, d[6] = w, d[10] = w, d[11] = h;
	return x;
}

static int fails, checks;
#define CHECK(x) do { checks++; if (!(x)) { fails++; fprintf(stderr, "第 %d 行不对：%s\n", __LINE__, #x); } } while (0)

static struct u_gralloc *g;
static int info(struct handle *x, struct u_gralloc_buffer_basic_info *out)
{
	struct u_gralloc_buffer_handle h = { .handle = &x->h, .hal_format = 0, .pixel_stride = 0 };
	memset(out, 0, sizeof(*out));
	int before = live, r = g->ops.get_buffer_basic_info(g, &h, out);
	CHECK(live == before); /* 不管成败都不许留 fd */
	return r;
}
static int dupfd(struct handle *x)
{
	int before = live, fd = g->ops.dup_dmabuf_fd(g, &x->h);
	CHECK(live == before + (fd >= 0));
	return fd;
}
static void storage(uint32_t cb, uint32_t w, uint32_t h, uint32_t stride, uint32_t fourcc)
{
	st = (struct vmbuf_buf){ .cb = cb, .width = w, .height = h, .stride = stride, .fourcc = fourcc, .size = (uint64_t)stride * h };
}

int main(void)
{
	struct u_gralloc_buffer_basic_info b;
	struct handle x;

	have_dev = false;
	CHECK(u_gralloc_vm_create() == NULL && live == 0);
	have_dev = true;
	g = u_gralloc_vm_create();
	assert(g);

	/* 正常：一个 fd 和两个 fd 的句柄都收，data[0] 从来不当 dma-buf 用 */
	for (int fds = 0; fds <= 2; fds++) {
		x = mk(fds, 42, 1, 1080, 2400);
		storage(42, 1080, 2400, 4352, DRM_FORMAT_ABGR8888);
		CHECK(info(&x, &b) == 0);
		CHECK(b.num_planes == 1 && b.strides[0] == 4352 && b.offsets[0] == 0 && b.modifier == DRM_FORMAT_MOD_LINEAR);
		CHECK(b.drm_fourcc == DRM_FORMAT_ABGR8888 && b.fds[0] == -1);
		int f1 = dupfd(&x), f2 = dupfd(&x);
		CHECK(f1 >= 0 && f2 >= 0 && f1 != f2);
		fake_close(f1), fake_close(f2);
	}
	/* 各种格式 */
	static const struct { int hal; uint32_t bpp, store, want; } ok[] = {
		{ 2, 4, DRM_FORMAT_ABGR8888, DRM_FORMAT_XBGR8888 },
		{ 2, 4, DRM_FORMAT_XBGR8888, DRM_FORMAT_XBGR8888 },
		{ 5, 4, DRM_FORMAT_ARGB8888, DRM_FORMAT_ARGB8888 },
		{ 4, 2, DRM_FORMAT_RGB565, DRM_FORMAT_RGB565 },
		{ 0x16, 8, DRM_FORMAT_ABGR16161616F, DRM_FORMAT_ABGR16161616F },
		{ 0x2b, 4, DRM_FORMAT_ABGR2101010, DRM_FORMAT_ABGR2101010 },
		{ 0x32315659, 4, DRM_FORMAT_ABGR8888, DRM_FORMAT_XBGR8888 },
		{ 0x23, 4, DRM_FORMAT_ABGR8888, DRM_FORMAT_XBGR8888 },
		{ 0x36, 4, DRM_FORMAT_ABGR8888, DRM_FORMAT_XBGR8888 },
		{ 0x13, 4, DRM_FORMAT_ABGR8888, DRM_FORMAT_XBGR8888 },
	};
	for (unsigned i = 0; i < sizeof(ok) / sizeof(*ok); i++) {
		x = mk(1, 7, ok[i].hal, 640, 480);
		want_flag = ok[i].hal == 5 ? 0x40000000u : 0; /* 只有 BGRA 要告诉渲染器 */
		storage(7, 640, 480, 640 * ok[i].bpp, ok[i].store);
		CHECK(info(&x, &b) == 0 && b.drm_fourcc == ok[i].want && b.num_planes == 1);
	}
	/* 每像素字节数一样、通道顺序或位数不一样：不能当成对得上，不然红蓝颠倒也没人知道 */
	static const struct { int hal; uint32_t store; } swapped[] = {
		{ 5, DRM_FORMAT_ABGR8888 }, { 5, DRM_FORMAT_XBGR8888 },
		{ 1, DRM_FORMAT_ARGB8888 }, { 2, DRM_FORMAT_XRGB8888 }, { 0x23, DRM_FORMAT_ARGB8888 },
		{ 1, DRM_FORMAT_ABGR2101010 }, { 0x2b, DRM_FORMAT_ABGR8888 }, { 4, DRM_FORMAT_BGR565 },
	};
	for (unsigned i = 0; i < sizeof(swapped) / sizeof(*swapped); i++) {
		x = mk(1, 7, swapped[i].hal, 640, 480);
		want_flag = swapped[i].hal == 5 ? 0x40000000u : 0;
		storage(7, 640, 480, 640 * 4, swapped[i].store);
		CHECK(info(&x, &b) == -EINVAL && dupfd(&x) == -EINVAL);
	}
	want_flag = 0;

	/* 不是我们的句柄：一次都不许问驱动 */
	gets = 0;
	x = mk(1, 42, 1, 64, 64), x.h.version = 11;
	CHECK(info(&x, &b) == -EINVAL);
	x = mk(1, 42, 1, 64, 64), x.h.numInts = 21;
	CHECK(info(&x, &b) == -EINVAL);
	x = mk(1, 42, 1, 64, 64), x.h.numFds = 3, x.h.numInts = 20;
	CHECK(info(&x, &b) == -EINVAL);
	x = mk(1, 42, 1, 64, 64), x.h.numFds = -1, x.h.numInts = 24;
	CHECK(info(&x, &b) == -EINVAL);
	x = mk(1, 42, 1, 64, 64), x.data[2] = (int)0xABFABF05u;
	CHECK(dupfd(&x) == -EINVAL);
	CHECK(g->ops.dup_dmabuf_fd(g, NULL) == -EINVAL);
	x = mk(1, 0, 0x21, 4096, 1); /* BLOB：没有 ColorBuffer */
	CHECK(dupfd(&x) == -EOPNOTSUPP && info(&x, &b) == -EOPNOTSUPP);
	CHECK(gets == 0);

	/* 驱动报错原样带出来；EINTR 重试 */
	x = mk(1, 42, 1, 1080, 2400);
	storage(42, 1080, 2400, 4352, DRM_FORMAT_ABGR8888);
	static const int errs[] = { ENOENT, EOPNOTSUPP, EIO, EMFILE };
	for (unsigned i = 0; i < 4; i++) {
		ioctl_errno = errs[i];
		CHECK(dupfd(&x) == -errs[i] && info(&x, &b) == -errs[i]);
	}
	ioctl_errno = 0, eintr = 2;
	int fd = dupfd(&x);
	CHECK(fd >= 0);
	fake_close(fd);

	/* 存储对不上：拒绝，并且还掉已经到手的 fd */
#define BAD(...) do { struct vmbuf_buf keep = st; __VA_ARGS__; CHECK(dupfd(&x) == -EINVAL); CHECK(info(&x, &b) == -EINVAL); st = keep; } while (0)
	BAD(st.modifier = 1);
	BAD(st.fourcc = DRM_FORMAT_NV12);
	BAD(st.fourcc = DRM_FORMAT_RGB565);
	BAD(st.width = 1079);
	BAD(st.height = 2399);
	BAD(st.stride = 4320);        /* 装得下但没按 64 字节对齐 */
	BAD(st.stride = 4288);        /* 对齐但装不下一行 */
	BAD(st.stride = 0x80000000u); /* 不许在乘法或符号上翻车 */
	BAD(st.size = 4352ull * 2400 - 1);
	x = mk(1, 42, 0x16, 100, 10); /* FP16 要 128 字节对齐 */
	storage(42, 100, 10, 832, DRM_FORMAT_ABGR16161616F);
	CHECK(info(&x, &b) == -EINVAL);
	storage(42, 100, 10, 896, DRM_FORMAT_ABGR16161616F);
	CHECK(info(&x, &b) == 0);
	x = mk(1, 42, 3, 64, 64); /* RGB888：GPU 用不了 */
	storage(42, 64, 64, 256, DRM_FORMAT_ABGR8888);
	CHECK(info(&x, &b) == -EINVAL);

	g->ops.destroy(g);
	CHECK(live == 0);
	printf("u-gralloc-vm-test: %d 项检查，%d 项不对\n", checks, fails);
	return fails != 0;
}
