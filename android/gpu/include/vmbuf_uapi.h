/* SPDX-License-Identifier: GPL-2.0 WITH Linux-syscall-note */
/*
 * /dev/vmbuf: the host memory behind a frame buffer (a ColorBuffer of the
 * renderer) as a dma-buf, for a GPU driver in the guest
 * (android/docs/gpu-turnip.md, section 3.5).
 *
 * This file is in two places, android/gpu/include/ and, in the kernel,
 * arch/um/drivers/vmbuf_uapi.h: bench/uml/tests/hostfd/check-hostfd.sh wants
 * them to be the same.
 */
#ifndef _VMBUF_UAPI_H
#define _VMBUF_UAPI_H

#include <linux/ioctl.h>
#include <linux/types.h>

struct vmbuf_buf {
	__u32 cb;		/* in: number of the ColorBuffer */
	__s32 fd;		/* out: a dma-buf, close-on-exec */
	__u32 width, height;
	__u32 stride;		/* in bytes */
	__u32 fourcc;		/* DRM_FORMAT_*, what is really stored */
	__u64 modifier;		/* 0 so far: linear */
	__u64 size;		/* in bytes */
};

/*
 * A buffer to test with: one like a ColorBuffer, but without a ColorBuffer. It
 * goes with TEST_FREE, or with the last close of the open file that made it;
 * CHECK and FREE want the same open file. A few at a time per open file.
 */
struct vmbuf_test {
	__u32 width, height, fourcc;	/* ALLOC in */
	__u32 cb;			/* ALLOC out, CHECK and FREE in; good for VMBUF_GET too */
	__u32 crc;			/* CHECK out: CRC-32 (zlib's) of the rows, width * bpp bytes each */
	__u32 pad;
};

/*
 * Errors: ENOENT no buffer of that number, EOPNOTSUPP it has no dma-buf (it is
 * an ordinary texture of the renderer), EIO the renderer did not answer, or
 * not as it should, EINVAL.
 */
#define VMBUF_GET		_IOWR('V', 0x01, struct vmbuf_buf)
#define VMBUF_TEST_ALLOC	_IOWR('V', 0x10, struct vmbuf_test)
#define VMBUF_TEST_CHECK	_IOWR('V', 0x11, struct vmbuf_test)
#define VMBUF_TEST_FREE		_IOWR('V', 0x12, struct vmbuf_test)

#endif
