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
static int fake_ioctl(int fd, unsigned long cmd, struct vmbuf_buf *b)
{
	(void)fd;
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
static void buf(int fmt, int w, int ht, int stride, uint64_t size) /* 一个新的缓冲，宿主答 stride、size */
{
	memset(raw, 0, sizeof(raw));
	raw[0] = 12, raw[1] = 1, raw[2] = WORDS - 1;
	raw[3 + W_MAGIC] = (int)0xABFABFA2, raw[3 + W_CB] = (int)++next_cb, raw[3 + W_FORMAT] = fmt, raw[3 + W_WIDTH] = w, raw[3 + W_HEIGHT] = ht;
	ans = (struct vmbuf_buf){ .width = (uint32_t)w, .height = (uint32_t)ht, .stride = (uint32_t)stride, .size = size };
}
static int get(int64_t t, void *o, size_t n) { return im->get_metadata(h, (struct type){ "QTI", t }, o, n); }
static uint32_t g4(int64_t t) { uint32_t v = ~0u; CK(get(t, &v, 4) == 4); return v; }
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
	memset(big, 1, sizeof(big));
	CK(get(Q_PLANE_LAYOUTS, big, 756) == 756 && !big[0] && !big[755]);
	CK(get(Q_BUFFER_ID, &x, 4) == 8 && x == 5); /* 地方不够：只说要多大 */
	CK(get(Q_STRIDE, NULL, 0) == 4);
	CK(get(10004, big, 756) == -E_UNSUPPORTED);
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
	if (!failed)
		puts("mapper-test：全部通过");
	return failed;
}
