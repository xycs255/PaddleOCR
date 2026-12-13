/*
 * kgslprobe_host_test.c - 云端自检：把 kgslprobe.c 当普通 C 文件编进来（-DKP_SELFTEST -DKP_FAKE_KGSL），
 * 提供一个「假 kgsl / 假 dma-heap」：KP_OPEN / KP_IOCTL / KP_MMAP 三个宏走这里，于是 host 上能把
 * G0B 的 kgsl.svm（窗口 / 对齐 / 错误码 / 二分）、kgsl.sync、kgsl.wait（含 SA_RESTART 语义）、kgsl.mem.matrix、
 * heap.matrix、mem.ramp 的逻辑真的跑一遍，并配合 KP_FAULT / FK_* 环境变量做故障注入。
 * 假驱动只模拟「驱动规则」（SVM 窗口 [64G,256G)、按对象大小对齐、len==mmapsize、EBUSY 再映射、导入对象不可 CPU mmap、
 * TIMELINE_WAIT 的 EBUSY / ETIMEDOUT / 重启语义），不碰任何真设备。只由 check-gpuprobe.sh 使用，不进 APK。
 *
 * 环境变量（都只在本文件里读）：
 *   FK_NO_KGSL=1         打开 /dev/kgsl-3d0 -> ENOENT
 *   FK_DENY_SYNC=1       SYNCSOURCE_CREATE / TIMELINE_CREATE -> EACCES（SELinux xperm 没放行的样子）
 *   FK_NO_VK=1           VK 类型 DRAWCTXT_CREATE -> EINVAL
 *   FK_ALLOC_LIMIT_MB=N  GPUMEM_ALLOC_ID 累计超过 N MB -> ENOMEM
 *   FK_HEAP_DENY=<节点>  打开该 dma-heap 节点 -> EACCES
 *   FK_ION=1             /dev/ion 可打开
 *   FK_NO_SVM=1          不支持 USE_CPU_MAP（分配时清掉该位）
 */
#define _GNU_SOURCE
#define KP_SELFTEST
#define KP_FAKE_KGSL
#include "kgslprobe.c"

#include <sys/eventfd.h>

#define FK_MAXOBJ 600
struct fk_obj {
	int used, cpumap, mapped, imported;
	unsigned id;
	unsigned long long size, flags, gpuaddr;
};
static struct fk_obj fk_obj[FK_MAXOBJ];
static unsigned fk_next = 1;
static int fk_kfd = -1;
static int fk_dma[64], fk_ndma;
static int fk_heap[16], fk_nheap;
static int fk_bad_heap[16], fk_nbad_heap; /* 不在 allowlist 里的节点：任何 alloc ioctl 都是违规 */
static unsigned long long fk_alloc_total;
static unsigned long long fk_bump = 0x1000000000ULL;
static pthread_mutex_t fk_mu = PTHREAD_MUTEX_INITIALIZER;

#define FK_MAXTL 8
static struct {
	int used;
	unsigned id;
	unsigned long long seqno;
} fk_tl[FK_MAXTL];
static unsigned fk_tl_next = 1, fk_src_next = 1;
#define FK_MAXFENCE 1024
static struct {
	int used, fd, is_src;
	unsigned tl, src;
	unsigned long long seqno;
} fk_fence[FK_MAXFENCE];

static int fk_has(const int *a, int n, int fd)
{
	int i;
	for (i = 0; i < n; i++)
		if (a[i] == fd)
			return 1;
	return 0;
}

static struct fk_obj *fk_find(unsigned id)
{
	int i;
	for (i = 0; i < FK_MAXOBJ; i++)
		if (fk_obj[i].used && fk_obj[i].id == id)
			return &fk_obj[i];
	return NULL;
}

static struct fk_obj *fk_new(unsigned long long size, unsigned long long flags)
{
	int i;
	for (i = 0; i < FK_MAXOBJ; i++)
		if (!fk_obj[i].used) {
			memset(&fk_obj[i], 0, sizeof(fk_obj[i]));
			fk_obj[i].used = 1;
			fk_obj[i].id = fk_next++;
			fk_obj[i].size = size;
			fk_obj[i].flags = flags;
			fk_obj[i].cpumap = (flags & KGSL_MEMFLAGS_USE_CPU_MAP) != 0;
			return &fk_obj[i];
		}
	return NULL;
}

int kp_fake_open(const char *path, int flags)
{
	if (strcmp(path, "/dev/kgsl-3d0") == 0) {
		int fd;
		if (getenv("FK_NO_KGSL")) {
			errno = ENOENT;
			return -1;
		}
		fd = memfd_create("fk-kgsl", MFD_CLOEXEC);
		if (fd < 0)
			return -1;
		if (ftruncate(fd, 1LL << 30) != 0) {
			close(fd);
			return -1;
		}
		fk_kfd = fd;
		return fd;
	}
	if (strncmp(path, "/dev/dma_heap/", 14) == 0) {
		const char *deny = getenv("FK_HEAP_DENY");
		int fd;
		if (deny && strcmp(deny, path + 14) == 0) {
			errno = EACCES;
			return -1;
		}
		fd = memfd_create("fk-heap", MFD_CLOEXEC);
		if (fd >= 0) { /* fd 号会被复用：先把旧的登记抹掉，免得新旧两个数组都命中 */
			int q;
			for (q = 0; q < fk_nheap; q++)
				if (fk_heap[q] == fd)
					fk_heap[q] = -1;
			for (q = 0; q < fk_nbad_heap; q++)
				if (fk_bad_heap[q] == fd)
					fk_bad_heap[q] = -1;
		}
		if (fd >= 0 && (strcmp(path + 14, "system") == 0 || strcmp(path + 14, "system-uncached") == 0 || strcmp(path + 14, "qcom,system") == 0 ||
				strcmp(path + 14, "qcom,system-uncached") == 0 || strstr(path + 14, "secure") != NULL)) {
			if (fk_nheap < 16)
				fk_heap[fk_nheap++] = fd;
		} else if (fd >= 0 && fk_nbad_heap < 16)
			fk_bad_heap[fk_nbad_heap++] = fd;
		return fd;
	}
	if (strcmp(path, "/dev/ion") == 0) {
		if (getenv("FK_ION"))
			return memfd_create("fk-ion", MFD_CLOEXEC);
		errno = ENOENT;
		return -1;
	}
	return open(path, flags);
}

static void fk_fence_signal(int idx)
{
	unsigned long long one = 1;
	if (write(fk_fence[idx].fd, &one, sizeof(one)) < 0)
		return;
}

static int fk_tl_ready(unsigned id, unsigned long long seqno)
{
	int i;
	for (i = 0; i < FK_MAXTL; i++)
		if (fk_tl[i].used && fk_tl[i].id == id)
			return fk_tl[i].seqno >= seqno;
	return 0;
}

static unsigned long long fk_now_ns(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (unsigned long long)ts.tv_sec * 1000000000ULL + (unsigned long long)ts.tv_nsec;
}

static int fk_prop(struct kgsl_device_getproperty *gp)
{
	size_t sz = gp->sizebytes;
	unsigned long long v64 = 0;
	unsigned v32 = 0;
	size_t want = 4;
	if (!gp->value) {
		errno = EFAULT;
		return -1;
	}
	switch (gp->type) {
	case KGSL_PROP_DEVICE_INFO: {
		struct kgsl_devinfo di;
		memset(&di, 0, sizeof(di));
		di.chip_id = 0x44050a01;
		di.gpu_id = 830;
		if (sz < sizeof(di)) {
			errno = EINVAL;
			return -1;
		}
		memcpy(gp->value, &di, sizeof(di));
		return 0;
	}
	case KGSL_PROP_GPU_MODEL:
		if (sz < 12) {
			errno = EINVAL;
			return -1;
		}
		memset(gp->value, 0, sz);
		memcpy(gp->value, "Adreno830v2", 12);
		return 0;
	case KGSL_PROP_GPU_VA64_SIZE:
		want = 8;
		v64 = 0x4000000000ULL;
		break;
	case KGSL_PROP_UCHE_TRAP_BASE:
	case KGSL_PROP_GPU_SECURE_VA_SIZE:
		want = 8;
		v64 = 0x1000000ULL;
		break;
	case KGSL_PROP_GPU_SECURE_VA_INUSE:
		want = 8;
		break;
	case KGSL_PROP_IS_RAYTRACING_ENABLED:
	case KGSL_PROP_IS_AQE_ENABLED:
		v32 = 1;
		break;
	case KGSL_PROP_IS_FASTBLEND_ENABLED:
		break;
	default:
		errno = EINVAL;
		return -1;
	}
	if (sz != want) {
		errno = EINVAL;
		return -1;
	}
	if (want == 8)
		memcpy(gp->value, &v64, 8);
	else
		memcpy(gp->value, &v32, 4);
	return 0;
}

static int fk_kgsl_ioctl(unsigned long cmd, void *arg)
{
	int i;
	switch (cmd) {
	case IOCTL_KGSL_DEVICE_GETPROPERTY:
		return fk_prop((struct kgsl_device_getproperty *)arg);
	case IOCTL_KGSL_GPUMEM_ALLOC_ID: {
		struct kgsl_gpumem_alloc_id *a = (struct kgsl_gpumem_alloc_id *)arg;
		struct fk_obj *o;
		const char *lim = getenv("FK_ALLOC_LIMIT_MB");
		unsigned cache = (a->flags >> KGSL_CACHEMODE_SHIFT) & 3;
		if (a->size == 0 || a->size > (64ULL << 20)) {
			errno = EINVAL;
			return -1;
		}
		if ((a->flags & KGSL_MEMFLAGS_USE_CPU_MAP) && cache == KGSL_CACHEMODE_UNCACHED) { /* 假规则：CPU_MAP + UNCACHED 不支持 */
			errno = EINVAL;
			return -1;
		}
		if (lim && fk_alloc_total + a->size > (unsigned long long)atol(lim) * (1ULL << 20)) {
			errno = ENOMEM;
			return -1;
		}
		o = fk_new(a->size, a->flags);
		if (!o) {
			errno = ENOMEM;
			return -1;
		}
		if (getenv("FK_NO_SVM")) {
			o->cpumap = 0;
			a->flags &= ~(unsigned)KGSL_MEMFLAGS_USE_CPU_MAP;
		}
		fk_alloc_total += a->size;
		a->id = o->id;
		a->mmapsize = a->size;
		return 0;
	}
	case IOCTL_KGSL_GPUMEM_FREE_ID: {
		struct kgsl_gpumem_free_id *f = (struct kgsl_gpumem_free_id *)arg;
		struct fk_obj *o = fk_find(f->id);
		if (!o) {
			errno = EINVAL;
			return -1;
		}
		fk_alloc_total -= o->size > fk_alloc_total ? fk_alloc_total : o->size;
		o->used = 0;
		return 0;
	}
	case IOCTL_KGSL_GPUOBJ_FREE: {
		struct kgsl_gpuobj_free *f = (struct kgsl_gpuobj_free *)arg;
		struct fk_obj *o = fk_find(f->id);
		if (!o) {
			errno = EINVAL;
			return -1;
		}
		o->used = 0;
		return 0;
	}
	case IOCTL_KGSL_GPUOBJ_INFO: {
		struct kgsl_gpuobj_info *gi = (struct kgsl_gpuobj_info *)arg;
		struct fk_obj *o = fk_find(gi->id);
		if (!o) {
			errno = EINVAL;
			return -1;
		}
		gi->flags = o->flags;
		gi->size = o->size;
		gi->va_len = o->size;
		if (o->cpumap)
			gi->gpuaddr = o->mapped ? o->gpuaddr : 0;
		else
			gi->gpuaddr = 0x4000000000ULL + (unsigned long long)o->id * 0x100000ULL;
		gi->va_addr = gi->gpuaddr;
		return 0;
	}
	case IOCTL_KGSL_GPUOBJ_IMPORT: {
		struct kgsl_gpuobj_import *im = (struct kgsl_gpuobj_import *)arg;
		struct kgsl_gpuobj_import_dma_buf pb;
		struct fk_obj *o;
		if (im->type != KGSL_USER_MEM_TYPE_DMABUF || im->priv_len < sizeof(pb)) {
			errno = EINVAL;
			return -1;
		}
		memcpy(&pb, (void *)(uintptr_t)im->priv, sizeof(pb));
		if (!fk_has(fk_dma, fk_ndma, pb.fd)) {
			errno = EINVAL;
			return -1;
		}
		o = fk_new(1u << 20, 0);
		if (!o) {
			errno = ENOMEM;
			return -1;
		}
		o->imported = 1;
		im->id = o->id;
		return 0;
	}
	case IOCTL_KGSL_DRAWCTXT_CREATE: {
		struct kgsl_drawctxt_create *c = (struct kgsl_drawctxt_create *)arg;
		unsigned type = (c->flags >> KGSL_CONTEXT_TYPE_SHIFT) & 0x1f;
		if (type == KGSL_CONTEXT_TYPE_VK && getenv("FK_NO_VK")) {
			errno = EINVAL;
			return -1;
		}
		c->drawctxt_id = 14;
		return 0;
	}
	case IOCTL_KGSL_DRAWCTXT_DESTROY:
		return 0;
	case IOCTL_KGSL_READ_CALIBRATED_TIMESTAMPS:
		errno = EINVAL;
		return -1;
	case IOCTL_KGSL_SYNCSOURCE_CREATE: {
		struct kgsl_syncsource_create *c = (struct kgsl_syncsource_create *)arg;
		if (getenv("FK_DENY_SYNC")) {
			errno = EACCES;
			return -1;
		}
		c->id = fk_src_next++;
		return 0;
	}
	case IOCTL_KGSL_SYNCSOURCE_DESTROY:
		return 0;
	case IOCTL_KGSL_SYNCSOURCE_CREATE_FENCE: {
		struct kgsl_syncsource_create_fence *c = (struct kgsl_syncsource_create_fence *)arg;
		int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
		pthread_mutex_lock(&fk_mu);
		for (i = 0; i < FK_MAXFENCE; i++)
			if (!fk_fence[i].used)
				break;
		if (fd < 0 || i == FK_MAXFENCE) {
			pthread_mutex_unlock(&fk_mu);
			if (fd >= 0)
				close(fd);
			errno = ENOMEM;
			return -1;
		}
		fk_fence[i].used = 1;
		fk_fence[i].fd = fd;
		fk_fence[i].is_src = 1;
		fk_fence[i].src = c->id;
		c->fence_fd = fd;
		pthread_mutex_unlock(&fk_mu);
		return 0;
	}
	case IOCTL_KGSL_SYNCSOURCE_SIGNAL_FENCE: {
		struct kgsl_syncsource_signal_fence *s = (struct kgsl_syncsource_signal_fence *)arg;
		int found = 0;
		pthread_mutex_lock(&fk_mu);
		for (i = 0; i < FK_MAXFENCE; i++)
			if (fk_fence[i].used && fk_fence[i].is_src && fk_fence[i].fd == s->fence_fd && fk_fence[i].src == s->id) {
				fk_fence_signal(i);
				found = 1;
			}
		pthread_mutex_unlock(&fk_mu);
		if (!found) {
			errno = EINVAL;
			return -1;
		}
		return 0;
	}
	case IOCTL_KGSL_TIMELINE_CREATE: {
		struct kgsl_timeline_create *c = (struct kgsl_timeline_create *)arg;
		if (getenv("FK_DENY_SYNC")) {
			errno = EACCES;
			return -1;
		}
		pthread_mutex_lock(&fk_mu);
		for (i = 0; i < FK_MAXTL; i++)
			if (!fk_tl[i].used)
				break;
		if (i == FK_MAXTL) {
			pthread_mutex_unlock(&fk_mu);
			errno = ENOMEM;
			return -1;
		}
		fk_tl[i].used = 1;
		fk_tl[i].id = fk_tl_next++;
		fk_tl[i].seqno = c->seqno;
		c->id = fk_tl[i].id;
		pthread_mutex_unlock(&fk_mu);
		return 0;
	}
	case IOCTL_KGSL_TIMELINE_FENCE_GET: {
		struct kgsl_timeline_fence_get *g = (struct kgsl_timeline_fence_get *)arg;
		int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
		pthread_mutex_lock(&fk_mu);
		for (i = 0; i < FK_MAXFENCE; i++)
			if (!fk_fence[i].used)
				break;
		if (fd < 0 || i == FK_MAXFENCE) {
			pthread_mutex_unlock(&fk_mu);
			if (fd >= 0)
				close(fd);
			errno = ENOMEM;
			return -1;
		}
		fk_fence[i].used = 1;
		fk_fence[i].fd = fd;
		fk_fence[i].is_src = 0;
		fk_fence[i].tl = g->timeline;
		fk_fence[i].seqno = g->seqno;
		if (fk_tl_ready(g->timeline, g->seqno))
			fk_fence_signal(i);
		g->handle = fd;
		pthread_mutex_unlock(&fk_mu);
		return 0;
	}
	case IOCTL_KGSL_TIMELINE_SIGNAL: {
		struct kgsl_timeline_signal *s = (struct kgsl_timeline_signal *)arg;
		struct kgsl_timeline_val *v = (struct kgsl_timeline_val *)(uintptr_t)s->timelines;
		unsigned k;
		if (s->timelines_size != sizeof(*v)) {
			errno = EINVAL;
			return -1;
		}
		pthread_mutex_lock(&fk_mu);
		for (k = 0; k < s->count; k++) {
			for (i = 0; i < FK_MAXTL; i++)
				if (fk_tl[i].used && fk_tl[i].id == v[k].timeline && v[k].seqno > fk_tl[i].seqno)
					fk_tl[i].seqno = v[k].seqno;
			for (i = 0; i < FK_MAXFENCE; i++)
				if (fk_fence[i].used && !fk_fence[i].is_src && fk_fence[i].tl == v[k].timeline && fk_fence[i].seqno <= v[k].seqno)
					fk_fence_signal(i);
		}
		pthread_mutex_unlock(&fk_mu);
		return 0;
	}
	case IOCTL_KGSL_TIMELINE_DESTROY:
		return 0;
	case IOCTL_KGSL_TIMELINE_WAIT: {
		struct kgsl_timeline_wait *w = (struct kgsl_timeline_wait *)arg;
		struct kgsl_timeline_val *v = (struct kgsl_timeline_val *)(uintptr_t)w->timelines;
		long long tmo = w->tv_sec * 1000000000LL + w->tv_nsec;
		unsigned long long deadline;
		int rdy;
		if (w->timelines_size != sizeof(*v) || w->count != 1) {
			errno = EINVAL;
			return -1;
		}
		pthread_mutex_lock(&fk_mu);
		rdy = fk_tl_ready(v->timeline, v->seqno);
		pthread_mutex_unlock(&fk_mu);
		if (rdy)
			return 0;
		if (tmo == 0) {
			errno = EBUSY;
			return -1;
		}
		deadline = fk_now_ns() + (unsigned long long)tmo;
		for (;;) {
			struct timespec ts = { 0, 200 * 1000 };
			if (nanosleep(&ts, NULL) != 0 && errno == EINTR) {
				struct sigaction cur;
				sigaction(SIGALRM, NULL, &cur);
				if (cur.sa_flags & SA_RESTART) { /* 假「-ERESTARTSYS 重启」：相对超时重新计时 */
					deadline = fk_now_ns() + (unsigned long long)tmo;
					continue;
				}
				errno = EINTR;
				return -1;
			}
			pthread_mutex_lock(&fk_mu);
			rdy = fk_tl_ready(v->timeline, v->seqno);
			pthread_mutex_unlock(&fk_mu);
			if (rdy)
				return 0;
			if (fk_now_ns() >= deadline) {
				errno = ETIMEDOUT;
				return -1;
			}
		}
	}
	default:
		errno = EINVAL; /* 其余（xperm 里的无效参数探测）：kgsl 自己的错误 */
		return -1;
	}
}

int kp_fake_ioctl(int fd, unsigned long cmd, void *arg)
{
	if (fd == fk_kfd && fd >= 0 && _IOC_TYPE(cmd) == KGSL_IOC_TYPE)
		return fk_kgsl_ioctl(cmd, arg);
	if (_IOC_TYPE(cmd) == 'H' && fk_has(fk_bad_heap, fk_nbad_heap, fd)) {
		/* 探测不该对非 allowlist 节点发 alloc：写到 stderr 让 check-gpuprobe.sh 能抓 */
		ssize_t wr = write(2, "FK_FORBIDDEN_HEAP_ALLOC\n", 24);
		(void)wr;
		errno = EPERM;
		return -1;
	}
	if (_IOC_TYPE(cmd) == 'H' && fk_has(fk_heap, fk_nheap, fd)) {
		struct dma_heap_allocation_data *d = (struct dma_heap_allocation_data *)arg;
		int nfd = memfd_create("fk-dmabuf", MFD_CLOEXEC);
		if (nfd < 0 || ftruncate(nfd, (off_t)d->len) != 0) {
			errno = ENOMEM;
			return -1;
		}
		if (fk_ndma < 64)
			fk_dma[fk_ndma++] = nfd;
		d->fd = (unsigned)nfd;
		return 0;
	}
	if (_IOC_TYPE(cmd) == 'b' && fk_has(fk_dma, fk_ndma, fd))
		return 0;
	errno = ENOTTY;
	return -1;
}

void *kp_fake_mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off)
{
	struct fk_obj *o;
	unsigned long long a = (unsigned long long)(uintptr_t)addr, align;
	if (fd < 0 || fd != fk_kfd)
		return mmap(addr, len, prot, flags, fd, off);
	o = fk_find((unsigned)((unsigned long long)off >> 12));
	if (!o || o->imported) {
		errno = EINVAL; /* 导入对象经 kgsl fd 的 CPU mmap 永远 EINVAL（V10） */
		return MAP_FAILED;
	}
	if (len != o->size) {
		errno = ERANGE;
		return MAP_FAILED;
	}
	if (!o->cpumap)
		return mmap(NULL, len, prot, MAP_SHARED, fk_kfd, off);
	if (o->mapped) {
		errno = EBUSY; /* _gpu_set_svm_region：gpuaddr 已非零 */
		return MAP_FAILED;
	}
	align = o->size >= (2ULL << 20) ? (2ULL << 20) : (o->size >= (1ULL << 20) ? (1ULL << 20) : (o->size >= 65536 ? 65536ULL : 4096ULL));
	if (flags & (MAP_FIXED | KP_MAP_FIXED_NOREPLACE)) {
		void *r;
		if (a % align) {
			errno = EINVAL;
			return MAP_FAILED;
		}
		if (a < 0x1000000000ULL || a + len > 0x4000000000ULL) {
			errno = ENOMEM;
			return MAP_FAILED;
		}
		r = mmap(addr, len, prot, MAP_SHARED | KP_MAP_FIXED_NOREPLACE, fk_kfd, off);
		if (r == MAP_FAILED)
			return r;
		if ((unsigned long long)(uintptr_t)r != a) { /* 老内核把 NOREPLACE 当 hint */
			munmap(r, len);
			errno = EEXIST;
			return MAP_FAILED;
		}
		o->mapped = 1;
		o->gpuaddr = a;
		return r;
	}
	{
		int tries;
		for (tries = 0; tries < 64; tries++) {
			unsigned long long cand = ((fk_bump + align - 1) / align) * align;
			void *r;
			fk_bump = cand + (len > align ? len : align);
			if (cand + len > 0x4000000000ULL)
				break;
			r = mmap((void *)(uintptr_t)cand, len, prot, MAP_SHARED | KP_MAP_FIXED_NOREPLACE, fk_kfd, off);
			if (r == MAP_FAILED)
				continue;
			if ((unsigned long long)(uintptr_t)r != cand) {
				munmap(r, len);
				continue;
			}
			o->mapped = 1;
			o->gpuaddr = cand;
			return r;
		}
	}
	errno = ENOMEM;
	return MAP_FAILED;
}
