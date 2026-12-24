// kgslpt-selftest-fake：只给云端自检用（check-kgslpt-selftest.sh），不进客户机镜像。
// 在 host 上把 open / close / ioctl / mmap / munmap 换成「假的 kgslpt 转发层 + 假的宿主 kgsl + 假的 dma-buf 堆」，再把 kgslpt-selftest.c
// 整个包含进来跑一遍，验证自检程序自己的逻辑（护栏、「恰好 +1」判据、acl.fork、对账……）。假的只实现契约（android/docs/gpu-passthrough.md §13.2、
// gpu-turnip.md §3）里的语义，数值全是编的。poll / mprotect / 线程 / fork / socket 是 host 内核真的。
// 用法：KS_DEV / KS_HEAP 随便设两个路径（假的 open 认它们），KS_PROC_STAT 指向一个可写的临时文件（本文件每次调用后重写它）。
// KS_FAKE_BUG=<名字>：故意弄坏一处，看自检报不报得出来（名字见 bug() 的各处用法）。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <linux/dma-buf.h>
#include <linux/dma-heap.h>
#include <linux/sync_file.h>

#include <kgsl_uapi_min.h>

#define KS_HOST 1

#define F_NFD 1024
#define F_NQ 64
#define F_NOBJ 32
#define F_NCTX 32
#define F_NMAP 16
#define F_IOC_TS_EVENT 0xc0200933u

/* 「内核」的计数：fork 之后父子共享 */
struct f_kernel {
	unsigned long long opens, releases, unknown, mismatch, e2big, einval, efault_pre, efault_post, gp_n, refused, acl, quota, maps, closes, sigbus;
	unsigned long long used;
	int dmabufs, fences, objs;
	/* 传给别的进程的 fd 是什么；只有一个收的 */
	int q_in, q_out;
	struct { int kind; unsigned ctx; size_t size; } q[F_NQ * 2];
	int high;	/* highclose：开过 128 个以上 */
	pid_t maker;	/* highclose：第一个关的进程，只有它有那张表 */
};
static struct f_kernel *K;

/* 一个 fd 是什么。fd 表各进程各有一份，这些跟着 fork 走 */
enum { F_NONE, F_KGSL, F_HEAP, F_BUF, F_FENCE, F_GONE /* 关了的 fence，别的进程可能还有它：等它的上下文没了才真关 */ };
struct f_buf { /* dma-buf 的内存：fd、对象、映射里最后一个走了才还 */
	int refs, memfd;
	size_t size;
};
static struct {
	int kind;
	pid_t opener;
	struct f_buf *buf;
	unsigned ctx; /* fence：等哪个上下文，0 = 不等了 */
} F[F_NFD];
static struct {
	int live, mapped_once;
	unsigned long long addr;
	size_t size;
	struct f_buf *buf;
} O[F_NOBJ];
static int f_ctx[F_NCTX]; /* 0 没有，1 普通，2 时间戳自己给 */
static struct {
	void *p;
	size_t len;
	struct f_buf *buf;
	int obj; /* 被它占着的 GPU 对象（编号），0 没有 */
} M[F_NMAP];

/* 一个进程里几条线程一起进来 */
static pthread_mutex_t f_lock = PTHREAD_MUTEX_INITIALIZER;
static void f_enter(void) { pthread_mutex_lock(&f_lock); }
static int f_leave(int r)
{
	int e = errno;
	pthread_mutex_unlock(&f_lock);
	errno = e;
	return r;
}

static int bug(const char *name)
{
	const char *b = getenv("KS_FAKE_BUG");
	return b && !strcmp(b, name);
}

static void f_write_stat(void)
{
	const char *path = getenv("KS_PROC_STAT");
	FILE *f;
	if (!K)
		K = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	if (!path)
		return;
	f = fopen(path, "w");
	if (!f)
		return;
	fprintf(f, "kgslpt v1\n");
	fprintf(f, "state gate=%s opens=%llu releases=%llu live=%llu hostfds=%llu hostmaps=%llu hostmaps_total=%llu hostmap_closes=%llu mmap_err=0 "
		   "fault_sigbus=%llu enabled=%d open_refused=0 fault_uaccess=0 closes_dead=0 protect_refused=0\n",
		getenv("KS_FAKE_DISABLED") ? "disabled" : "ok", K->opens, K->releases, K->opens - K->releases, K->opens - K->releases,
		K->maps - K->closes, K->maps, K->closes, K->sigbus, getenv("KS_FAKE_DISABLED") ? 0 : 1);
	fprintf(f, "calls total=1 ok=1 host_err=0 unknown=%llu mismatch=%llu e2big=%llu einval=%llu enomem=0 efault_pre=%llu efault_post=%llu "
		   "rollback=0 rollback_fail=0 acl_denied=%llu bounce_max=40 refused=%llu quota_refused=%llu\n",
		K->unknown, K->mismatch, K->e2big, K->einval, K->efault_pre, K->efault_post, K->acl, K->refused, K->quota);
	if (!bug("oldkernel")) {
		fprintf(f, "fence live=%d made=1 refused=0 irqs=1 signaled=1 slow=0 merges=0 foreign_waits=0 sync_drop=0 fd_err=0 late=0\n", K->fences);
		fprintf(f, "mem used=%llu limit=2147483648 kgsl_bytes=0 objs=%d imports=0 imports_total=0 procs=1 opens=1 dmabufs=%d host_fd_max=231\n", K->used,
			K->objs, K->dmabufs);
	}
	if (K->gp_n)
		fprintf(f, "cmd GETPROPERTY cmd=0xc0180902 n=%llu err=0 ovh_p50_ns=3000 ovh_p99_ns=7500 host_p50_ns=2500 host_p99_ns=4000\n", K->gp_n);
	fprintf(f, "end\n");
	fclose(f);
}

/* 内核里 /proc/kgslpt 一开机就在 */
__attribute__((constructor)) static void f_boot(void)
{
	f_write_stat();
}

static void f_buf_put(struct f_buf *b)
{
	if (!b || --b->refs)
		return;
	if (!bug("memleak"))
		K->used -= b->size;
	close(b->memfd);
	free(b);
}

static void f_obj_free(int id)
{
	if (!O[id].buf)
		K->used -= O[id].size;
	f_buf_put(O[id].buf);
	memset(&O[id], 0, sizeof(O[id]));
	K->objs--;
}

/* 新的 fd 登记进表；放不下就是测试自己的错 */
static int f_track(int fd, int kind)
{
	if (fd < 0 || fd >= F_NFD)
		abort();
	memset(&F[fd], 0, sizeof(F[fd]));
	F[fd].kind = kind;
	F[fd].opener = getpid();
	return fd;
}

static int f_live_opens(void)
{
	int i, n = 0;
	for (i = 0; i < F_NFD; i++)
		n += F[i].kind == F_KGSL && F[i].opener == getpid();
	return n;
}

static int f_open1(const char *path, int flags)
{
	const char *dev = getenv("KS_DEV"), *heap = getenv("KS_HEAP");
	int fd;
	if (dev && !strcmp(path, dev)) {
		if (getenv("KS_FAKE_DISABLED")) { /* 内核没带 kgslpt=1：节点不存在，/proc/kgslpt 的 state 写 gate=disabled */
			f_write_stat();
			errno = ENOENT;
			return -1;
		}
		if (getenv("KS_FAKE_ENODEV")) { /* 没开同址：驱动对 open 回 ENODEV */
			errno = ENODEV;
			return -1;
		}
		f_write_stat();
		if (f_live_opens() >= 16 && !bug("noquota")) {
			errno = EMFILE;
			return -1;
		}
		fd = f_track(open("/dev/null", O_RDWR | O_CLOEXEC), F_KGSL);
		K->opens++;
		f_write_stat();
		return fd;
	}
	if (heap && !strcmp(path, heap)) {
		if (bug("noheap")) { /* 宿主的 SELinux 不让碰堆 */
			errno = EACCES;
			return -1;
		}
		return f_track(open("/dev/null", O_RDWR | O_CLOEXEC), F_HEAP);
	}
	return open(path, flags);
}

static int f_open(const char *path, int flags, ...)
{
	f_enter();
	return f_leave(f_open1(path, flags));
}

static int f_close1(int fd)
{
	int kind = fd >= 0 && fd < F_NFD ? F[fd].kind : F_NONE, i;
	if (kind == F_KGSL && F[fd].opener == getpid()) {
		K->releases++;
		if (f_live_opens() == 1) /* 最后一个：宿主把这个进程的东西都收了 */
			for (i = 1; i < F_NOBJ; i++)
				if (O[i].live)
					f_obj_free(i);
	} else if (kind == F_BUF) {
		if (bug("highclose") && K->high) { /* v134：表只在第一个关的进程里有 */
			if (!K->maker)
				K->maker = getpid();
			else if (K->maker != getpid())
				raise(SIGKILL);
		}
		K->dmabufs--;
		f_buf_put(F[fd].buf);
	} else if (kind == F_FENCE && !bug("fenceleak")) {
		K->fences--;
	}
	if (kind == F_FENCE && F[fd].ctx) {
		F[fd].kind = F_GONE;
		f_write_stat();
		return 0;
	}
	if (kind != F_NONE) {
		F[fd].kind = F_NONE;
		f_write_stat();
	}
	return close(fd);
}

static int f_close(int fd)
{
	f_enter();
	return f_leave(f_close1(fd));
}

static int f_fence_new(unsigned ctx)
{
	int fd = f_track(eventfd(ctx ? 0 : 1, EFD_CLOEXEC | EFD_NONBLOCK), F_FENCE);
	F[fd].ctx = ctx;
	K->fences++;
	return fd;
}

static void f_nap(unsigned ms)
{
	struct timespec ts = {ms / 1000, (long)(ms % 1000) * 1000000};
	nanosleep(&ts, NULL);
}

static int f_ioctl1(int fd, unsigned long cmd, void *arg)
{
	unsigned c = (unsigned)cmd, i;
	if (fd < 0 || fd >= F_NFD || !F[fd].kind) {
		errno = EBADF;
		return -1;
	}
	if (getpid() != F[fd].opener && F[fd].kind == F_KGSL) {
		K->acl++;
		f_write_stat();
		errno = EACCES;
		return -1;
	}
	errno = 0;
#define RET(e) do { int e_ = (e); f_write_stat(); if (e_) { errno = e_; return -1; } return 0; } while (0)
	if (F[fd].kind == F_HEAP && c == DMA_HEAP_IOCTL_ALLOC) {
		struct dma_heap_allocation_data *a = arg;
		struct f_buf *b = calloc(1, sizeof(*b));
		b->size = a->len;
		b->memfd = memfd_create("buf", MFD_CLOEXEC);
		b->refs = 1;
		if (b->memfd < 0 || ftruncate(b->memfd, (off_t)b->size))
			abort();
		a->fd = (unsigned)f_track(dup(b->memfd), F_BUF);
		F[a->fd].buf = b;
		if (++K->dmabufs >= 128)
			K->high = 1;
		K->used += b->size;
		RET(0);
	}
	if (F[fd].kind == F_BUF)
		RET(c == DMA_BUF_IOCTL_SYNC ? 0 : ENOTTY);
	if (F[fd].kind == F_FENCE && c == SYNC_IOC_MERGE) {
		struct sync_merge_data *m = arg;
		int o = m->fd2;
		if (o < 0 || o >= F_NFD || F[o].kind != F_FENCE)
			RET(ENOENT);
		m->fence = f_fence_new(bug("badmerge") ? F_NCTX : F[fd].ctx ? F[fd].ctx : F[o].ctx);
		RET(0);
	}
	if (F[fd].kind == F_FENCE && c == SYNC_IOC_FILE_INFO) {
		((struct sync_file_info *)arg)->status = !F[fd].ctx;
		RET(0);
	}
	if (F[fd].kind != F_KGSL)
		RET(ENOTTY);

	if (_IOC_SIZE(c) > 4096) {
		K->e2big++;
		RET(E2BIG);
	}
	switch (_IOC_NR(c)) {
	case 0x02: case 0x07: case 0x13: case 0x14: case 0x33: case 0x34: case 0x35: case 0x36: case 0x46: case 0x47: case 0x48:
		if (_IOC_TYPE(c) == 0x09)
			break;
		/* fallthrough */
	default:
		K->unknown++;
		RET(ENOTTY);
	}
	if (c == IOCTL_KGSL_DEVICE_GETPROPERTY) {
		struct kgsl_device_getproperty *gp = arg;
		unsigned char tmp[4096];
		size_t n = gp->sizebytes;
		/* 白名单：不在表里的类型（指针类、未知类）不转发，计 refused */
		if (gp->type == 0x27 || gp->type == 0x28 || gp->type == 0x7777) {
			K->refused++;
			RET(ENOTTY);
		}
		if (n == 0 || n > 4096) {
			K->einval++;
			RET(EINVAL);
		}
		/* IN | OUT：先把用户缓冲区读进来；读不了 = efault_pre，宿主一次都不调 */
		if (!gp->value || (uintptr_t)gp->value < 0x1000 || ((uintptr_t)gp->value >> 56)) {
			K->efault_pre++;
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
		K->gp_n++;
		memcpy(gp->value, tmp, n);
		RET(0);
	}
	if (c == IOCTL_KGSL_DRAWCTXT_CREATE) {
		struct kgsl_drawctxt_create *x = arg;
		int n = 0;
		if ((x->flags & 0x80) && bug("nouserts"))
			RET(EINVAL);
		for (i = 1; i < F_NCTX; i++)
			n += !!f_ctx[i];
		if (n >= 16 && !bug("noquota")) {
			K->quota++;
			RET(ENOMEM);
		}
		for (i = 1; i < F_NCTX && f_ctx[i]; i++)
			;
		f_ctx[i] = x->flags & 0x80 ? 2 : 1;
		x->drawctxt_id = i;
		RET(0);
	}
	if (c == IOCTL_KGSL_DRAWCTXT_DESTROY) {
		unsigned id = ((struct kgsl_drawctxt_destroy *)arg)->drawctxt_id;
		if (id >= F_NCTX || !f_ctx[id])
			RET(EINVAL);
		f_ctx[id] = 0;
		for (i = 0; i < F_NFD; i++) /* 等它的都响 */
			if ((F[i].kind == F_FENCE || F[i].kind == F_GONE) && F[i].ctx == id && !bug("deadfence")) {
				unsigned long long one = 1;
				if (write((int)i, &one, sizeof(one)) != sizeof(one))
					abort();
				F[i].ctx = 0;
				if (F[i].kind == F_GONE) {
					F[i].kind = F_NONE;
					close((int)i);
				}
			}
		RET(0);
	}
	if (c == F_IOC_TS_EVENT) {
		struct { int type; unsigned ts, ctx; int *fd; size_t len; } *x = arg;
		if (x->type != 2 || x->ctx >= F_NCTX || !f_ctx[x->ctx])
			RET(EINVAL);
		if (x->ts && f_ctx[x->ctx] != 2 && !bug("futurefence"))
			RET(EINVAL);
		*x->fd = f_fence_new(x->ts && !bug("earlyfence") ? x->ctx : 0);
		RET(0);
	}
	if (c == IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID) {
		struct kgsl_device_waittimestamp_ctxtid *x = arg;
		static int ticks;
		if (++ticks % 2) /* 时钟节拍打断宿主调用：调用方得重来 */
			RET(EINTR);
		if (x->context_id >= F_NCTX || !f_ctx[x->context_id])
			RET(EINVAL);
		if (!x->timestamp || bug("earlywait"))
			RET(0);
		if (f_ctx[x->context_id] != 2 && !bug("futurefence"))
			RET(EINVAL);
		pthread_mutex_unlock(&f_lock);
		f_nap(x->timeout);
		f_enter();
		RET(ETIMEDOUT);
	}
	if (c == IOCTL_KGSL_GPUMEM_ALLOC_ID || c == IOCTL_KGSL_GPUOBJ_IMPORT) {
		struct kgsl_gpumem_alloc_id *a = arg;
		struct kgsl_gpuobj_import *im = arg;
		for (i = 2; i < F_NOBJ && O[i].live; i++)
			;
		if (i == F_NOBJ)
			RET(ENOMEM);
		if (c == IOCTL_KGSL_GPUOBJ_IMPORT) {
			int b = ((struct kgsl_gpuobj_import_dma_buf *)(uintptr_t)im->priv)->fd;
			if (im->type != KGSL_USER_MEM_TYPE_DMABUF || im->priv_len != 4 || b < 0 || b >= F_NFD || F[b].kind != F_BUF || bug("noimport"))
				RET(EINVAL);
			O[i].buf = F[b].buf;
			O[i].buf->refs++;
			O[i].size = O[i].buf->size;
			O[i].addr = 0x500000000ull;
			im->id = i;
		} else {
			O[i].size = (a->size + 4095) & ~4095ull;
			K->used += O[i].size;
			a->id = i;
			a->mmapsize = O[i].size;
		}
		O[i].live = 1;
		K->objs++;
		RET(0);
	}
	/* 剩下的都是一个对象的事 */
	i = c == IOCTL_KGSL_GPUMEM_FREE_ID ? ((struct kgsl_gpumem_free_id *)arg)->id :
	    c == IOCTL_KGSL_GPUOBJ_FREE ? ((struct kgsl_gpuobj_free *)arg)->id :
	    c == IOCTL_KGSL_GPUOBJ_INFO ? ((struct kgsl_gpuobj_info *)arg)->id :
	    c == IOCTL_KGSL_GPUMEM_GET_INFO ? ((struct kgsl_gpumem_get_info *)arg)->id : ~0u;
	if (i == ~0u) { /* (type,nr) 命中但 cmd 不全等 */
		K->mismatch++;
		RET(ENOTTY);
	}
	if (i >= F_NOBJ || !O[i].live)
		RET(EINVAL);
	if (c == IOCTL_KGSL_GPUOBJ_INFO) {
		((struct kgsl_gpuobj_info *)arg)->gpuaddr = O[i].addr;
		((struct kgsl_gpuobj_info *)arg)->size = O[i].size;
	} else if (c == IOCTL_KGSL_GPUMEM_GET_INFO) {
		((struct kgsl_gpumem_get_info *)arg)->gpuaddr = O[i].addr;
		((struct kgsl_gpumem_get_info *)arg)->size = O[i].size;
		((struct kgsl_gpumem_get_info *)arg)->mmapsize = O[i].size;
	} else {
		f_obj_free((int)i);
	}
	RET(0);
#undef RET
}

static int f_ioctl(int fd, unsigned long cmd, ...)
{
	va_list ap;
	void *arg;
	va_start(ap, cmd);
	arg = va_arg(ap, void *);
	va_end(ap);
	f_enter();
	return f_leave(f_ioctl1(fd, cmd, arg));
}

/* fd 传给别的进程：是什么也得告诉它（共享内存里排队，收的只有一个进程）；没人收的那条 socket 里头一个 fd 不是假的，不排 */
static ssize_t f_sendmsg(int sock, const struct msghdr *m, int flags)
{
	struct cmsghdr *h = CMSG_FIRSTHDR(m);
	int fd[F_NQ], n = (int)((h->cmsg_len - CMSG_LEN(0)) / sizeof(int)), i;
	if (n > F_NQ)
		abort();
	memcpy(fd, CMSG_DATA(h), (size_t)n * sizeof(int));
	f_enter();
	for (i = 0; i < n && F[fd[0]].kind; i++) {
		if (K->q_in >= F_NQ * 2)
			abort();
		K->q[K->q_in].kind = F[fd[i]].kind;
		K->q[K->q_in].ctx = F[fd[i]].ctx;
		K->q[K->q_in].size = F[fd[i]].buf ? F[fd[i]].buf->size : 0;
		K->q_in++;
	}
	f_leave(0);
	return sendmsg(sock, m, flags);
}

static ssize_t f_recvmsg(int sock, struct msghdr *m, int flags)
{
	ssize_t r = recvmsg(sock, m, flags);
	struct cmsghdr *h = r > 0 ? CMSG_FIRSTHDR(m) : NULL;
	int fd[F_NQ], n, i;
	if (!h)
		return r;
	n = (int)((h->cmsg_len - CMSG_LEN(0)) / sizeof(int));
	memcpy(fd, CMSG_DATA(h), (size_t)n * sizeof(int));
	for (i = 0; i < n; i++, K->q_out++) {
		f_track(fd[i], K->q[K->q_out].kind);
		F[fd[i]].ctx = K->q[K->q_out].ctx;
		if (K->q[K->q_out].kind == F_BUF) {
			F[fd[i]].buf = calloc(1, sizeof(struct f_buf));
			F[fd[i]].buf->refs = 1;
			F[fd[i]].buf->memfd = -1;
			F[fd[i]].buf->size = K->q[K->q_out].size;
		}
	}
	return r;
}

static void *f_mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off)
{
	int kind = fd >= 0 && fd < F_NFD ? F[fd].kind : F_NONE, i;
	unsigned id = (unsigned)(off >> 12);
	void *m;
	if (kind != F_KGSL && kind != F_BUF)
		return mmap(addr, len, prot, flags, fd, off);
	if (kind == F_KGSL && getpid() != F[fd].opener) {
		K->acl++;
		f_write_stat();
		errno = EACCES;
		return MAP_FAILED;
	}
	if (kind == F_KGSL && (id >= F_NOBJ || !O[id].live)) {
		errno = EINVAL;
		return MAP_FAILED;
	}
	if (kind == F_KGSL && O[id].mapped_once) {
		errno = EBUSY; /* V1：SVM 对象 munmap 后不可重映射 */
		return MAP_FAILED;
	}
	for (i = 0; i < F_NMAP && M[i].p; i++)
		;
	if (i == F_NMAP)
		abort();
	if (!addr && !bug("nowindow")) /* 设备映射都在窗口里；每个进程自己挑，隔开 1 GB */
		addr = (void *)(uintptr_t)(0x3000000000ull + ((unsigned long long)i << 30));
	flags = kind == F_KGSL ? MAP_PRIVATE | MAP_ANONYMOUS : MAP_SHARED;
	if (kind == F_KGSL)
		fd = -1;
	m = mmap(addr, len, prot, flags | MAP_FIXED_NOREPLACE, fd, 0);
	if (m == MAP_FAILED)
		m = mmap(NULL, len, prot, flags, fd, 0);
	if (m == MAP_FAILED)
		return m;
	M[i].p = m;
	M[i].len = len;
	if (kind == F_KGSL) {
		O[id].mapped_once = 1;
		O[id].addr = (uintptr_t)m;
	} else {
		M[i].buf = F[fd].buf;
		M[i].buf->refs++;
	}
	K->maps++;
	f_write_stat();
	return m;
}

static int f_munmap(void *p, size_t len)
{
	int i, r = munmap(p, len);
	for (i = 0; i < F_NMAP; i++)
		if (M[i].p && M[i].p == p) {
			f_buf_put(M[i].buf);
			memset(&M[i], 0, sizeof(M[i]));
			K->closes++;
			f_write_stat();
		}
	return r;
}

/* lostmap / staledata：客户机内核的一次冲刷把设备映射收走了 / 换成了别的页（主线程正在读写它的时候） */
static int f_mprotect(void *p, size_t len, int prot)
{
	static int n;
	int i;
	if ((bug("lostmap") || bug("staledata")) && __atomic_add_fetch(&n, 1, __ATOMIC_SEQ_CST) % 20 == 0) {
		for (i = 0; i < F_NMAP; i++) {
			if (M[i].p && bug("lostmap"))
				munmap(M[i].p, M[i].len);
			else if (M[i].p)
				mmap(M[i].p, M[i].len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
		}
	}
	return mprotect(p, len, prot);
}

/* 子进程死了，内核替它关掉所有东西：宿主 fd、映射、内存的账都回到它出生时（主进程自己开着的除外） */
static struct f_kernel f_before;
static int f_kids;

static pid_t f_fork(void)
{
	static pid_t main_pid;
	pid_t pid;
	if (!main_pid)
		main_pid = getpid();
	if (getpid() != main_pid) { /* 别让孩子继承一把别的线程锁着的锁 */
		f_enter();
		pid = fork();
		return f_leave(pid);
	}
	if (!f_kids)
		f_before = *K;
	pid = fork();
	if (pid > 0)
		f_kids++;
	return pid;
}

static pid_t f_waitpid(pid_t pid, int *st, int opt)
{
	pid_t r = waitpid(pid, st, opt);
	int i, maps = 0;
	if (r > 0 && f_kids && !--f_kids) {
		for (i = 0; i < F_NMAP; i++)
			maps += !!M[i].p;
		K->releases = K->opens - (unsigned)f_live_opens();
		K->closes = K->maps - (unsigned)maps;
		K->used = f_before.used;
		if (!bug("killleak") || !WIFSIGNALED(*st))
			K->dmabufs = f_before.dmabufs;
		K->fences = f_before.fences;
		K->objs = f_before.objs;
		if (WIFSIGNALED(*st) && WTERMSIG(*st) != SIGKILL)
			K->sigbus++;
		f_write_stat();
	}
	return r;
}

#define fork f_fork
#define waitpid f_waitpid
#define open f_open
#define close f_close
#define ioctl f_ioctl
#define mmap f_mmap
#define munmap f_munmap
#define mprotect f_mprotect
#define sendmsg f_sendmsg
#define recvmsg f_recvmsg
#include "kgslpt-selftest.c"
