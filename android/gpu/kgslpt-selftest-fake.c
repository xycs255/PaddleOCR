// kgslpt-selftest-fake：只给云端自检用（check-kgslpt-selftest.sh），不进客户机镜像。
// 在 host 上把 open / close / ioctl / mmap 换成「假的 kgslpt 转发层 + 假的宿主 kgsl」，再把 kgslpt-selftest.c 整个包含进来跑一遍，
// 验证自检程序自己的逻辑（护栏、「恰好 +1」判据、acl.fork、对账……）。假的只实现契约（android/docs/gpu-passthrough.md §13.2）里的语义，数值全是编的。
// 用法：KS_DEV 随便设一个路径（假的 open 认它），KS_PROC_STAT 指向一个可写的临时文件（本文件每次调用后重写它）。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/types.h>
#include <unistd.h>

#include <kgsl_uapi_min.h>

#define KS_HOST 1

static pid_t f_opener[64];
static unsigned long long f_opens, f_releases, f_unknown, f_mismatch, f_e2big, f_einval, f_efault_pre, f_efault_post, f_gp_n, f_refused;
/* acl_denied 要在 fork 之后父子共享（子进程里计数，父进程读） */
static unsigned long long *f_acl_p;
#define f_acl (*f_acl_p)
static int f_mapped_once, f_alloc_live;
static unsigned long long f_addr;

static void f_write_stat(void)
{
	if (!f_acl_p)
		f_acl_p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	const char *path = getenv("KS_PROC_STAT");
	FILE *f;
	if (!path)
		return;
	f = fopen(path, "w");
	if (!f)
		return;
	fprintf(f, "kgslpt v1\n");
	fprintf(f, "state enabled=%d gate=%s opens=%llu releases=%llu live=%llu hostfds=%llu hostmaps=0 hostmaps_total=%d hostmap_closes=%d mmap_err=0 "
		   "fault_sigbus=0 open_refused=0 fault_uaccess=0 closes_dead=0 protect_refused=0\n",
		getenv("KS_FAKE_DISABLED") ? 0 : 1, getenv("KS_FAKE_DISABLED") ? "disabled" : "ok", f_opens, f_releases, f_opens - f_releases,
		f_opens - f_releases, f_mapped_once, f_mapped_once);
	fprintf(f, "calls total=1 ok=1 host_err=0 unknown=%llu mismatch=%llu e2big=%llu einval=%llu enomem=0 efault_pre=%llu efault_post=%llu "
		   "rollback=0 rollback_fail=0 refused=%llu quota_refused=0 acl_denied=%llu bounce_max=40\n",
		f_unknown, f_mismatch, f_e2big, f_einval, f_efault_pre, f_efault_post, f_refused, f_acl);
	if (f_gp_n)
		fprintf(f, "cmd GETPROPERTY cmd=0xc0180902 n=%llu err=0 ovh_p50_ns=3000 ovh_p99_ns=7500 host_p50_ns=2500 host_p99_ns=4000\n", f_gp_n);
	fprintf(f, "end\n");
	fclose(f);
}

static int f_open(const char *path, int flags, ...)
{
	const char *dev = getenv("KS_DEV");
	if (dev && !strcmp(path, dev)) {
		int fd;
		if (getenv("KS_FAKE_DISABLED")) { /* 内核没带 kgslpt=1：节点不存在，/proc/kgslpt 的 state 写 gate=disabled */
			f_write_stat();
			errno = ENOENT;
			return -1;
		}
		if (getenv("KS_FAKE_ENODEV")) { /* 没开同址：驱动对 open 回 ENODEV */
			errno = ENODEV;
			return -1;
		}
		fd = open("/dev/null", O_RDWR | O_CLOEXEC);
		if (fd >= 0 && fd < 64) {
			f_opener[fd] = getpid();
			f_opens++;
			f_write_stat();
		}
		(void)flags;
		return fd;
	}
	return open(path, flags);
}

static int f_close(int fd)
{
	if (fd >= 0 && fd < 64 && f_opener[fd]) {
		f_opener[fd] = 0;
		f_releases++;
		f_write_stat();
	}
	return close(fd);
}

static int f_ioctl(int fd, unsigned long cmd, ...)
{
	va_list ap;
	void *arg;
	unsigned c = (unsigned)cmd;
	va_start(ap, cmd);
	arg = va_arg(ap, void *);
	va_end(ap);
	if (fd < 0 || fd >= 64 || !f_opener[fd]) {
		errno = EBADF;
		return -1;
	}
	if (getpid() != f_opener[fd]) {
		f_acl++;
		f_write_stat();
		errno = EACCES;
		return -1;
	}
	errno = 0;
#define RET(e) do { f_write_stat(); if (e) { errno = (e); return -1; } return 0; } while (0)
	if (_IOC_TYPE(c) != 0x09 || (_IOC_NR(c) != 0x02 && _IOC_NR(c) != 0x13 && _IOC_NR(c) != 0x14 && _IOC_NR(c) != 0x34 && _IOC_NR(c) != 0x35 &&
				   _IOC_NR(c) != 0x36 && _IOC_NR(c) != 0x47)) {
		if (_IOC_SIZE(c) > 4096) {
			f_e2big++;
			RET(E2BIG);
		}
		f_unknown++;
		RET(ENOTTY);
	}
	if (_IOC_SIZE(c) > 4096) {
		f_e2big++;
		RET(E2BIG);
	}
	if (c == IOCTL_KGSL_DEVICE_GETPROPERTY) {
		struct kgsl_device_getproperty *gp = arg;
		unsigned char tmp[4096];
		size_t n = gp->sizebytes;
		/* 白名单：不在表里的类型（指针类、未知类）不转发，计 refused */
		if (gp->type == 0x27 || gp->type == 0x28 || gp->type == 0x7777) {
			f_refused++;
			RET(ENOTTY);
		}
		if (n == 0 || n > 4096) {
			f_einval++;
			RET(EINVAL);
		}
		/* IN | OUT：先把用户缓冲区读进来；读不了 = efault_pre，宿主一次都不调 */
		if (!gp->value || (uintptr_t)gp->value < 0x1000 || ((uintptr_t)gp->value >> 56)) {
			f_efault_pre++;
			RET(EFAULT);
		}
		memset(tmp, 0, sizeof(tmp));
		if (gp->type == KGSL_PROP_DEVICE_INFO) {
			struct kgsl_devinfo di;
			memset(&di, 0, sizeof(di));
			di.device_id = 1;
			di.chip_id = 0x1234;
			di.gpu_id = 999;
			di.gmem_sizebytes = 3072 * 1024;
			memcpy(tmp, &di, sizeof(di) < n ? sizeof(di) : n);
		} else if (gp->type == KGSL_PROP_GPU_MODEL) {
			strncpy((char *)tmp, "Adreno830v2", 31);
		}
		f_gp_n++;
		memcpy(gp->value, tmp, n);
		RET(0);
	}
	if (c == IOCTL_KGSL_DRAWCTXT_CREATE) {
		struct kgsl_drawctxt_create *x = arg;
		x->drawctxt_id = 1;
		RET(0);
	}
	if (c == IOCTL_KGSL_DRAWCTXT_DESTROY)
		RET(0);
	if (c == IOCTL_KGSL_GPUMEM_ALLOC_ID) {
		struct kgsl_gpumem_alloc_id *x = arg;
		x->id = 2;
		x->mmapsize = 4096;
		x->flags |= 0;
		f_alloc_live = 1;
		RET(0);
	}
	if (c == IOCTL_KGSL_GPUMEM_FREE_ID) {
		f_alloc_live = 0;
		RET(0);
	}
	if (c == IOCTL_KGSL_GPUOBJ_INFO) {
		struct kgsl_gpuobj_info *x = arg;
		x->gpuaddr = f_addr;
		x->size = 4096;
		RET(0);
	}
	if (c == IOCTL_KGSL_GPUMEM_GET_INFO) {
		struct kgsl_gpumem_get_info *x = arg;
		x->gpuaddr = f_addr;
		x->size = 4096;
		x->mmapsize = 4096;
		RET(0);
	}
	/* (type,nr) 命中但 cmd 不全等 */
	f_mismatch++;
	RET(ENOTTY);
#undef RET
}

static void *f_mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off)
{
	void *m;
	(void)off;
	if (fd >= 0 && fd < 64 && f_opener[fd]) {
		if (getpid() != f_opener[fd]) {
			f_acl++;
			f_write_stat();
			errno = EACCES;
			return MAP_FAILED;
		}
		if (f_mapped_once) {
			errno = EBUSY; /* V1：SVM 对象 munmap 后不可重映射 */
			return MAP_FAILED;
		}
		m = mmap(addr, len, prot, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
		if (m == MAP_FAILED)
			m = mmap(NULL, len, prot, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		if (m != MAP_FAILED) {
			f_mapped_once = 1;
			f_addr = (unsigned long long)(uintptr_t)m;
			f_write_stat();
		}
		(void)flags;
		return m;
	}
	return mmap(addr, len, prot, flags, fd, off);
}

#define open f_open
#define close f_close
#define ioctl f_ioctl
#define mmap f_mmap
#include "kgslpt-selftest.c"
