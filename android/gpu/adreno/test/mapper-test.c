// mapper.qti.so 的云端自检：假的 /dev/vmbuf，好的和坏的句柄、坏的回答；每个字段的长度和值；fd 不漏、不重复关
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#include "../../include/vmbuf_uapi.h"

static struct vmbuf_buf ans;
static int asked, refuse;
static uint32_t last_cb;
static int no_test, tests;
static int fake_ioctl(int fd, unsigned long cmd, void *arg)
{
	struct vmbuf_buf *b = arg;
	(void)fd;
	if (cmd == VMBUF_TEST_ALLOC) {
		struct vmbuf_test *t = arg;

		if (no_test)
			return errno = ENOSPC, -1;
		ans = (struct vmbuf_buf){ .width = t->width, .height = t->height, .stride = 2560, .fourcc = t->fourcc, .size = 2560ull * t->height };
		tests++;
		t->cb = 0xffff0001u;
		return 0;
	}
	if (cmd != VMBUF_GET)
		abort();
	asked++;
	last_cb = b->cb;
	if (refuse)
		return errno = refuse, -1;
	*b = ans;
	b->fd = memfd_create("buf", MFD_CLOEXEC);
	return 0;
}
static int fake_open(const char *p, int f)
{
	if (strcmp(p, "/dev/vmbuf"))
		abort();
	return open("/dev/null", f);
}
#define ioctl fake_ioctl
#define open fake_open
#include "../mapper.c"
#undef ioctl
#undef open

static int failed;
#define CK(c) do { if (!(c)) { printf("FAIL mapper-test.c:%d %s\n", __LINE__, #c); failed = 1; } } while (0)

static int fds(void)
{
	DIR *d = opendir("/proc/self/fd");
	int n = 0;
	while (readdir(d))
		n++;
	closedir(d);
	return n;
}

static struct mapper *im;
static int raw[3 + WORDS];
static const struct handle *h = (const struct handle *)raw;
static uint32_t next_cb = 8;
#define CC(a, b, c, d) ((uint32_t)(a) | (uint32_t)(b) << 8 | (uint32_t)(c) << 16 | (uint32_t)(d) << 24)
static uint32_t stored(int f) /* 宿主真正存的排法 */
{
	return f == 5 ? CC('A', 'R', '2', '4') : f == 4 ? CC('R', 'G', '1', '6') : f == 0x2b ? CC('A', 'B', '3', '0') : f == 0x16 ? CC('A', 'B', '4', 'H') : CC('A', 'B', '2', '4');
}
static void buf(int fmt, int w, int ht, int stride, uint64_t size) /* 一个新的缓冲，宿主答 stride、size */
{
	memset(raw, 0, sizeof(raw));
	raw[0] = 12, raw[1] = 1, raw[2] = WORDS - 1;
	raw[3 + W_MAGIC] = (int)0xABFABFA2, raw[3 + W_CB] = (int)++next_cb, raw[3 + W_FORMAT] = fmt, raw[3 + W_WIDTH] = w, raw[3 + W_HEIGHT] = ht;
	ans = (struct vmbuf_buf){ .width = (uint32_t)w, .height = (uint32_t)ht, .stride = (uint32_t)stride, .fourcc = stored(fmt), .size = size };
}
static int get(int64_t t, void *o, size_t n) { return im->get_metadata(h, (struct type){ "QTI", t }, o, n); }
static uint32_t g4(int64_t t) { uint32_t v = ~0u; CK(get(t, &v, 4) == 4); return v; }
/* 平面表要和真的一样：一个平面，从 0 开始，行距是字节；驱动读的就是这几处（三个版本反汇编查实的位置） */
static void planes(int fmt, int w, int stride, int bits)
{
	int32_t b[190];

	buf(fmt, w, 64, stride, (uint64_t)stride * 64);
	memset(b, 0x5a, sizeof(b));
	CK(get(Q_PLANE_LAYOUTS, b, 756) == 756);
	CK(b[736 / 4] == 1 && b[0] == 0 && b[1] == bits && b[72 / 4] == stride);
	for (int i = 2; i < 189; i++)
		CK(i == 72 / 4 || i == 736 / 4 || !b[i]);
	CK(b[189] == 0x5a5a5a5a);
}
static uint64_t g8(int64_t t) { uint64_t v = ~0ull; CK(get(t, &v, 8) == 8); return v; }

int main(void)
{
	char big[756];
	struct vmshim_buf v;
	int f, g, n;
	uint64_t x = 5;

	CK(AIMapper_loadIMapper(&im) == 0 && im->version == 5 && ANDROID_HAL_MAPPER_VERSION == 5);
	CK(im->a[0]() == E_UNSUPPORTED && im->b[6]() == E_UNSUPPORTED);
	buf(1, 1440, 3168, 5888, 5888ull * 3168);
	g4(Q_STRIDE);
	n = fds();
	asked = 0;
	CK(g4(Q_STRIDE) == 1472 && g4(Q_CUSTOM_STRIDE) == 1472 && g4(Q_ALIGNED_HEIGHT) == 3168 && g4(Q_CUSTOM_HEIGHT) == 3168);
	CK(g4(Q_ALLOCATION_SIZE) == 5888u * 3168 && g4(Q_FORMAT_ALLOCATED) == 1 && g4(Q_INTERLACED) == 0);
	CK(g8(Q_BUFFER_ID) == next_cb && g8(Q_COMPRESSION) == 0 && g8(Q_IS_UBWC) == 0 && g8(Q_IS_TILE) == 0 && g8(Q_BASE_ADDRESS) == 0 && g8(Q_RGB_ADDR) == 0 && g8(Q_USAGE) == 0x300);
	CK(!asked); /* 记着，不再问内核 */
	CK(get(Q_PLANE_LAYOUTS, NULL, 0) == 756);
	planes(1, 1440, 5888, 32);
	planes(2, 1440, 5888, 32);
	planes(5, 1440, 5888, 32);
	planes(0x2b, 1440, 5888, 32);
	planes(4, 1440, 2944, 16);
	planes(0x16, 1440, 11520, 64);
	buf(1, 1440, 3168, 5888, 5888ull * 3168);
	g4(Q_STRIDE);
	CK(get(Q_BUFFER_ID, &x, 4) == 8 && x == 5); /* 地方不够：只说要多大 */
	CK(get(Q_STRIDE, NULL, 0) == 4);
	/* 高通自己的整块描述、色彩空间：说不支持，驱动才会来问上面那些 */
	CK(get(10004, big, 756) == -E_UNSUPPORTED && get(17, big, 12) == -E_UNSUPPORTED && get(10037, big, 4) == -E_UNSUPPORTED);
	CK(im->get_metadata(h, (struct type){ "android.hardware.graphics.common.StandardMetadataType", Q_STRIDE }, &x, 4) == -E_UNSUPPORTED);
	CK(im->get_metadata(h, (struct type){ NULL, Q_STRIDE }, &x, 4) == -E_UNSUPPORTED);

	/* fd：借出去的到下一次要、或者 vmshim_end 为止；只问长度不给 */
	CK(get(Q_FD, NULL, 0) == 4 && fds() == n);
	f = (int)g4(Q_FD);
	CK(fcntl(f, F_GETFD) >= 0);
	g = (int)g4(Q_FD);
	CK(fcntl(g, F_GETFD) >= 0 && fds() == n + 1);
	vmshim_end();
	vmshim_end();
	CK(fds() == n);

	/* BGRA 的编号要带记号，和 Turnip 同一个 */
	buf(5, 64, 64, 256, 256 * 64);
	CK(g4(Q_STRIDE) == 64 && last_cb == (next_cb | 0x40000000u));
	buf(0x23, 64, 64, 256, 256 * 64); /* 视频：宿主上是 RGBA */
	CK(g4(Q_FORMAT_ALLOCATED) == 1);
	buf(0x16, 64, 64, 512, 512 * 64);
	CK(vmshim_info(h, &v) == 0 && v.stride == 64 && v.height == 64 && v.format == 0x16);

	/* 坏的：一律说不支持或者坏缓冲，不给 fd */
	n = fds();
	buf(0x16, 24, 64, 192, 192 * 64); /* 每像素 8 字节：要按 128 对齐 */
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	buf(1, 24, 64, 100, 100 * 64);
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	buf(1, 128, 64, 256, 256 * 64); /* 行宽比图还窄 */
	CK(get(Q_FD, &x, 4) == -E_BAD_BUFFER);
	buf(1, 64, 64, 256, 256 * 63); /* 装不下 */
	CK(get(Q_FD, &x, 4) == -E_BAD_BUFFER);
	buf(1, 64, 64, 256, 256 * 64);
	ans.modifier = 1;
	CK(get(Q_FD, &x, 4) == -E_BAD_BUFFER);
	buf(1, 64, 64, 256, 256 * 64);
	ans.width = 32;
	CK(get(Q_FD, &x, 4) == -E_BAD_BUFFER);
	/* 宿主存的排法和句柄上写的不是一种 */
	static const struct { int f, bytes; uint32_t cc; } odd[] = { { 1, 4, CC('A', 'R', '2', '4') }, { 5, 4, CC('A', 'B', '2', '4') }, { 0x2b, 4, CC('A', 'B', '2', '4') }, { 1, 4, 0 },
		{ 1, 4, CC('A', 'B', '3', '0') }, { 4, 2, CC('A', 'B', '2', '4') }, { 0x16, 8, CC('A', 'R', '2', '4') } };
	for (size_t i = 0; i < sizeof(odd) / sizeof(odd[0]); i++) {
		buf(odd[i].f, 64, 64, 64 * odd[i].bytes, 64ull * 64 * (uint64_t)odd[i].bytes);
		ans.fourcc = odd[i].cc;
		CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	}
	buf(1, 64, 64, 256, 256 * 64);
	ans.fourcc = CC('X', 'B', '2', '4'); /* 没有透明度的，排法一样 */
	CK(get(Q_STRIDE, &x, 4) == 4);
	buf(3, 64, 64, 192, 192 * 64); /* 888：显卡没有 */
	CK(get(Q_STRIDE, &x, 4) == -E_UNSUPPORTED);
	buf(1, 64, 64, 256, 256 * 64);
	refuse = ENOENT;
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	refuse = 0;
	asked = 0;
	raw[3 + W_CB] = 0;
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	raw[3 + W_CB] = 9, raw[3 + W_MAGIC] = 0;
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	buf(1, 64, 64, 256, 256 * 64);
	raw[1] = 2; /* 多了一个数 */
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER);
	h = NULL;
	CK(get(Q_STRIDE, &x, 4) == -E_BAD_BUFFER && vmshim_info(NULL, &v) == -E_BAD_BUFFER && !asked);
	CK(fds() == n);
	/* 试画的缓冲：句柄自己也认，行距是真的；没给成、用完了都不漏 */
	struct vmshim_test t;
	CK(vmshim_test_new(600, 400, &t) == 0 && tests == 1 && t.pitch == 2560 && t.size == 2560u * 400 && t.fd >= 0 && fds() == n + 2);
	CK(vmshim_info(t.handle, &v) == 0 && v.stride == 640 && v.pitch == 2560 && v.format == 1);
	vmshim_test_free(&t);
	vmshim_test_free(&t);
	CK(fds() == n);
	no_test = 1;
	CK(vmshim_test_new(600, 400, &t) == -ENOSPC && t.fd == -1 && fds() == n);
	if (!failed)
		puts("mapper-test：全部通过");
	return failed;
}
