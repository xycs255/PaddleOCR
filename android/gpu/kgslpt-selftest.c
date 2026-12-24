// kgslpt-selftest：GPU（kgsl）直通 G2「内核转发最小闭环」的客户机端自检程序。
//
// 它跑在虚拟安卓的客户机里（vinit 在内核命令行有 vm.gpu.selftest=1|only 时起它），经客户机内核驱动 kgslpt 的
// /dev/kgsl-3d0 把 open / ioctl / mmap / release 转给宿主真的 /dev/kgsl-3d0（只在同址模式下通；设计见
// android/docs/gpu-passthrough.md §13.1，步骤清单与输出格式的契约见同文档 §13.2）。
// 只做：读 GPU 属性、建一个 GL 上下文再销毁、申请一块 4 KB 内存映射读写再释放、几个故意发错的 ioctl、1000 次 GETPROPERTY 计时；
// 以及 Turnip 要用、又不用让 GPU 干活就能测的那些（android/docs/gpu-turnip.md §3）：dma-buf 堆的申请 / 映射 / 导入、
// 时间戳的 fence（导出、合并、一直不到的）和等待、上限、多线程 + fork + mprotect 冲刷下设备映射还在不在；
// 以及安卓里才有的用法：几个进程、每个好几条线程一起用，缓冲和 fence 用 SCM_RIGHTS 传给别的进程、由别的进程最后关掉，用到一半被杀。
// 不提交任何 GPU 命令。
//
// 输出：每步一行 ASCII（0x20-0x7e，每行含换行不超过 200 字节，一次 write(1,…) 写出）
//   G2 <步骤> <PASS|FAIL|SKIP> [key=value ...]
//   G2 done pass=<n> fail=<n> skip=<n>            （最后一行，缺它 = 被杀或超时）
// 退出码：fail==0 且 open 通过 → 0；fail>0 → 1；open 得 ENODEV（没开同址）→ 3。
//
// 内核侧自检行（/proc/kgslpt-test 里以 "G2 k." 开头的行）原样转出，也计入 pass/fail/skip。
//
// 构建：
//   NDK 静态：aarch64-linux-android30-clang -static -O2 -Wall -Wextra -Werror -s -I<repo>/bench/native -o kgslpt-selftest kgslpt-selftest.c
//   云端自检：gcc -DKS_HOST（环境变量 KS_DEV / KS_PROC_STAT / KS_PROC_TEST 可改设备和两个 /proc 文件的路径；host 上没有 kgsl，默认 open 会失败）+ ASan/UBSan，见 check-kgslpt-selftest.sh
//   --format-test：不开设备，每个步骤各打一行 PASS 和一行 FAIL 的样例（给格式回归用）
//
// 主进程单线程；acl.fork、map.flush、multi.* 开子进程，后两类的子进程里有线程，子进程都不打印 G2 行。静态缓冲，无 VLA、无递归。

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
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

/* 云端自检（-DKS_HOST）可以用环境变量把设备和两个 /proc 文件换成别的路径；手机上的构建没有这些 */
#ifdef KS_HOST
static const char *env_or(const char *name, const char *dflt)
{
	const char *e = getenv(name);
	return e && *e ? e : dflt;
}
#define dev_path() env_or("KS_DEV", "/dev/kgsl-3d0")
#define heap_path() env_or("KS_HEAP", "/dev/dma_heap/system")
#define PROC_STAT env_or("KS_PROC_STAT", "/proc/kgslpt")
#define PROC_TEST env_or("KS_PROC_TEST", "/proc/kgslpt-test")
#else
#define dev_path() "/dev/kgsl-3d0"
#define heap_path() "/dev/dma_heap/system"
#define PROC_STAT "/proc/kgslpt"
#define PROC_TEST "/proc/kgslpt-test"
#endif
#define LINE_MAX_BYTES 200 /* 含换行 */
#define GUARD 0xA5u
#define SVM_BASE 0x1000000000ULL
#define SVM_END 0x4000000000ULL
#define MEM_HINT 0x2000000000ULL

/* 转发层没规则的一个 cmd（查所有计数器，Turnip 不用），和一个 (type,nr) 有规则但整个 cmd 对不上的 */
#define CMD_NO_RULE IOCTL_KGSL_PERFCOUNTER_QUERY
#define CMD_GETPROP_NOIN 0x80180902u /* GETPROPERTY 去掉 IOC_IN：(type,nr) 命中但 cmd 不全等 */

/* TIMESTAMP_EVENT：「给我一个这个时间戳到了就响的 fence」（kgsl_uapi_min.h 里没有，照 msm_kgsl.h） */
struct ts_event {
	int type;
	unsigned int timestamp;
	unsigned int context_id;
	void *priv; /* int *：fence 的 fd 写到这里 */
	size_t len;
};
#define TS_EVENT_FENCE 2
#define IOCTL_TS_EVENT _IOWR(KGSL_IOC_TYPE, 0x33, struct ts_event)
_Static_assert(IOCTL_TS_EVENT == 0xc0200933u, "TIMESTAMP_EVENT");
#define CTX_USER_GENERATED_TS 0x80u /* 时间戳由用户自己给：还没提交过的也能等 */

/* 内核 kgslpt_fence.h / kgslpt_kern.c 里的上限（gpu-turnip.md §3.8） */
#define MAX_OPEN_PROC 16
#define MAX_CTX 16
#define HEAP_SIZE 65536u

/* ------------------------------------------------------------------ */
/* 输出：每行一次 write                                                  */
/* ------------------------------------------------------------------ */
static int g_pass, g_fail, g_skip;

static void count_status(const char *st)
{
	if (!strcmp(st, "PASS"))
		g_pass++;
	else if (!strcmp(st, "FAIL"))
		g_fail++;
	else if (!strcmp(st, "SKIP"))
		g_skip++;
}

/* 清洗成可见 ASCII（其余换成 _）、截到 199 字节、补换行，一次 write 出去 */
static void emit_buf(char *buf, size_t len)
{
	size_t i;
	ssize_t w, done = 0;
	if (len > LINE_MAX_BYTES - 1)
		len = LINE_MAX_BYTES - 1;
	for (i = 0; i < len; i++)
		if ((unsigned char)buf[i] < 0x20 || (unsigned char)buf[i] > 0x7e)
			buf[i] = '_';
	buf[len++] = '\n';
	while ((size_t)done < len) {
		w = write(1, buf + done, len - (size_t)done);
		if (w < 0) {
			if (errno == EINTR)
				continue;
			return;
		}
		done += w;
	}
}

static void vline(const char *step, const char *st, const char *fmt, va_list ap)
{
	char buf[256];
	int n = snprintf(buf, sizeof(buf), "G2 %s %s", step, st);
	if (n < 0)
		return;
	if ((size_t)n >= sizeof(buf))
		n = (int)sizeof(buf) - 1;
	if (fmt && (size_t)n + 2 < sizeof(buf)) {
		int m;
		buf[n++] = ' ';
		m = vsnprintf(buf + n, sizeof(buf) - (size_t)n, fmt, ap);
		if (m < 0)
			m = 0;
		n += m;
		if ((size_t)n >= sizeof(buf))
			n = (int)sizeof(buf) - 1;
	}
	count_status(st);
	emit_buf(buf, (size_t)n);
}

static void line(const char *step, const char *st, const char *fmt, ...) __attribute__((format(printf, 3, 4)));
static void line(const char *step, const char *st, const char *fmt, ...)
{
	va_list ap;
	va_start(ap, fmt);
	vline(step, st, fmt, ap);
	va_end(ap);
}

/* 没有键值的一行 */
static void line0(const char *step, const char *st)
{
	char buf[96];
	int n = snprintf(buf, sizeof(buf), "G2 %s %s", step, st);
	if (n < 0)
		return;
	if ((size_t)n >= sizeof(buf))
		n = (int)sizeof(buf) - 1;
	count_status(st);
	emit_buf(buf, (size_t)n);
}

/* 内核自检行原样转出：只校验前缀 / 状态词 / 字符集 / 长度，再按状态重新计数；不合格的行不转，另记一条 FAIL */
static int raw_line(const char *s, size_t len)
{
	char buf[256];
	const char *p, *e;
	char st[8];
	size_t i, k;
	if (len == 0 || len > LINE_MAX_BYTES - 1 || len >= sizeof(buf) || strncmp(s, "G2 ", 3) != 0)
		return -1;
	for (i = 0; i < len; i++)
		if ((unsigned char)s[i] < 0x20 || (unsigned char)s[i] > 0x7e)
			return -1;
	p = memchr(s + 3, ' ', len - 3); /* 步骤名后的空格 */
	if (!p)
		return -1;
	p++;
	e = memchr(p, ' ', (size_t)(s + len - p));
	k = e ? (size_t)(e - p) : (size_t)(s + len - p);
	if (k == 0 || k >= sizeof(st))
		return -1;
	memcpy(st, p, k);
	st[k] = 0;
	if (strcmp(st, "PASS") && strcmp(st, "FAIL") && strcmp(st, "SKIP"))
		return -1;
	memcpy(buf, s, len);
	count_status(st);
	emit_buf(buf, len);
	return 0;
}

static const char *ename(int e)
{
	static char ring[4][16];
	static unsigned ri;
	char *b;
	switch (e) {
	case 0: return "none";
	case EACCES: return "EACCES";
	case EPERM: return "EPERM";
	case ENOENT: return "ENOENT";
	case EINVAL: return "EINVAL";
	case EBUSY: return "EBUSY";
	case ENOTTY: return "ENOTTY";
	case EFAULT: return "EFAULT";
	case ENOMEM: return "ENOMEM";
	case EEXIST: return "EEXIST";
	case EINTR: return "EINTR";
	case EAGAIN: return "EAGAIN";
	case ENODEV: return "ENODEV";
	case EIO: return "EIO";
	case E2BIG: return "E2BIG";
	case ENOSYS: return "ENOSYS";
	case EBADF: return "EBADF";
	case EMFILE: return "EMFILE";
	case ENFILE: return "ENFILE";
	case ETIMEDOUT: return "ETIMEDOUT";
	case EPROTO: return "EPROTO";
	case EDEADLK: return "EDEADLK";
	default: break;
	}
	b = ring[ri++ & 3u];
	snprintf(b, 16, "E%d", e);
	return b;
}

/* ------------------------------------------------------------------ */
/* /proc/kgslpt 读取                                                     */
/* ------------------------------------------------------------------ */
enum { C_OPENS, C_RELEASES, C_LIVE, C_HOSTFDS, C_HOSTMAPS, C_UNKNOWN, C_MISMATCH, C_E2BIG, C_EINVAL, C_EFAULT_PRE, C_EFAULT_POST,
       C_ACL, C_SIGBUS, C_FENCES, C_USED, C_DMABUFS, C_OBJS, C_FDMAX, NCTR };

struct pt {
	int gate_ok;
	int gate_disabled; /* state gate=disabled：内核没带 kgslpt=1 */
	int has_cmd; /* 有 cmd GETPROPERTY 行 */
	int has_mem, has_fence; /* 有 mem / fence 行 */
	unsigned long long c[NCTR];
	unsigned long long host_p50_ns, ovh_p50_ns, ovh_p99_ns;
};

static char pbuf[16384];

/* 在一行里找 key=<十进制数>；找到返回 1 */
static int kv_u64(const char *ln, const char *key, unsigned long long *out)
{
	size_t kl = strlen(key);
	const char *p = ln;
	while (*p) {
		if ((p == ln || p[-1] == ' ') && strncmp(p, key, kl) == 0 && p[kl] == '=') {
			char *end;
			unsigned long long v = strtoull(p + kl + 1, &end, 10);
			if (end == p + kl + 1)
				return 0;
			*out = v;
			return 1;
		}
		p++;
	}
	return 0;
}

static int kv_is(const char *ln, const char *key, const char *val)
{
	size_t kl = strlen(key), vl = strlen(val);
	const char *p = ln;
	while (*p) {
		if ((p == ln || p[-1] == ' ') && strncmp(p, key, kl) == 0 && p[kl] == '=')
			return strncmp(p + kl + 1, val, vl) == 0 && (p[kl + 1 + vl] == ' ' || p[kl + 1 + vl] == 0);
		p++;
	}
	return 0;
}

/* 读文件到 pbuf（NUL 结尾）；返回读到的字节数，失败 -1 */
static ssize_t slurp(const char *path)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	size_t n = 0;
	if (fd < 0)
		return -1;
	for (;;) {
		ssize_t r;
		if (n >= sizeof(pbuf) - 1)
			break;
		r = read(fd, pbuf + n, sizeof(pbuf) - 1 - n);
		if (r < 0) {
			if (errno == EINTR)
				continue;
			close(fd);
			return -1;
		}
		if (r == 0)
			break;
		n += (size_t)r;
	}
	close(fd);
	pbuf[n] = 0;
	return (ssize_t)n;
}

static void set_u64(const char *ln, const char *key, unsigned long long *dst)
{
	unsigned long long v;
	if (kv_u64(ln, key, &v))
		*dst = v;
}

/* 读 /proc/kgslpt 并解析；缺键 = 0；读不到文件返回 -1 */
static int read_pt(struct pt *p)
{
	char *s, *nl;
	memset(p, 0, sizeof(*p));
	if (slurp(PROC_STAT) < 0)
		return -1;
	for (s = pbuf; *s; s = nl ? nl + 1 : s + strlen(s)) {
		nl = strchr(s, '\n');
		if (nl)
			*nl = 0;
		if (!strncmp(s, "state ", 6)) {
			p->gate_ok = kv_is(s, "gate", "ok");
			p->gate_disabled = kv_is(s, "gate", "disabled");
			set_u64(s, "opens", &p->c[C_OPENS]);
			set_u64(s, "releases", &p->c[C_RELEASES]);
			set_u64(s, "live", &p->c[C_LIVE]);
			set_u64(s, "hostfds", &p->c[C_HOSTFDS]);
			set_u64(s, "hostmaps", &p->c[C_HOSTMAPS]);
			set_u64(s, "fault_sigbus", &p->c[C_SIGBUS]);
		} else if (!strncmp(s, "calls ", 6)) {
			set_u64(s, "unknown", &p->c[C_UNKNOWN]);
			set_u64(s, "mismatch", &p->c[C_MISMATCH]);
			set_u64(s, "e2big", &p->c[C_E2BIG]);
			set_u64(s, "einval", &p->c[C_EINVAL]);
			set_u64(s, "efault_pre", &p->c[C_EFAULT_PRE]);
			set_u64(s, "efault_post", &p->c[C_EFAULT_POST]);
			set_u64(s, "acl_denied", &p->c[C_ACL]);
		} else if (!strncmp(s, "fence ", 6)) {
			p->has_fence = 1;
			set_u64(s, "live", &p->c[C_FENCES]);
		} else if (!strncmp(s, "mem ", 4)) {
			p->has_mem = 1;
			set_u64(s, "used", &p->c[C_USED]);
			set_u64(s, "dmabufs", &p->c[C_DMABUFS]);
			set_u64(s, "objs", &p->c[C_OBJS]);
			set_u64(s, "host_fd_max", &p->c[C_FDMAX]);
		} else if (!strncmp(s, "cmd GETPROPERTY ", 16)) {
			p->has_cmd = 1;
			set_u64(s, "host_p50_ns", &p->host_p50_ns);
			set_u64(s, "ovh_p50_ns", &p->ovh_p50_ns);
			set_u64(s, "ovh_p99_ns", &p->ovh_p99_ns);
		}
		if (!nl)
			break;
	}
	return 0;
}

/* ------------------------------------------------------------------ */
/* 小工具                                                                */
/* ------------------------------------------------------------------ */
static int guard_ok(const unsigned char *p, size_t n)
{
	size_t i;
	for (i = 0; i < n; i++)
		if (p[i] != GUARD)
			return 0;
	return 1;
}

/* 发一次 GETPROPERTY；成功 0，失败 -errno */
static int getprop(int fd, unsigned type, void *value, unsigned long long sizebytes)
{
	struct kgsl_device_getproperty gp;
	memset(&gp, 0, sizeof(gp));
	gp.type = type;
	gp.value = value;
	gp.sizebytes = (__kernel_size_t)sizebytes;
	if (ioctl(fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &gp) == 0)
		return 0;
	return -errno;
}

static double now_us(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (double)ts.tv_sec * 1e6 + (double)ts.tv_nsec / 1e3;
}

static int in_window(unsigned long long a)
{
	return a >= SVM_BASE && a < SVM_END;
}

/* ioctl，EINTR 重来（客户机的时钟节拍会打断宿主调用，Turnip 也是这样重来的）；成功 0（或返回值），失败 -errno */
static int xioctl(int fd, unsigned long cmd, void *arg)
{
	int r, n = 0;
	do {
		r = ioctl(fd, cmd, arg);
	} while (r < 0 && errno == EINTR && ++n < 1000);
	return r < 0 ? -errno : r;
}

static void fill(void *m, size_t n, unsigned seed)
{
	volatile unsigned char *p = m;
	size_t i;
	for (i = 0; i < n; i++)
		p[i] = (unsigned char)(i * 131 + (i >> 8) + seed);
}

static int filled(const void *m, size_t n, unsigned seed)
{
	const volatile unsigned char *p = m;
	size_t i;
	for (i = 0; i < n; i++)
		if (p[i] != (unsigned char)(i * 131 + (i >> 8) + seed))
			return 0;
	return 1;
}

/* 建上下文；成功 0，失败 -errno */
static int ctx_new(int fd, unsigned extra, unsigned *id)
{
	struct kgsl_drawctxt_create c;
	int r;
	memset(&c, 0, sizeof(c));
	c.flags = (unsigned)((KGSL_CONTEXT_TYPE_GL << KGSL_CONTEXT_TYPE_SHIFT) | KGSL_CONTEXT_NO_GMEM_ALLOC | KGSL_CONTEXT_PREAMBLE) | extra;
	r = xioctl(fd, IOCTL_KGSL_DRAWCTXT_CREATE, &c);
	*id = c.drawctxt_id;
	return r;
}

static int ctx_del(int fd, unsigned id)
{
	struct kgsl_drawctxt_destroy d;
	memset(&d, 0, sizeof(d));
	d.drawctxt_id = id;
	return xioctl(fd, IOCTL_KGSL_DRAWCTXT_DESTROY, &d);
}

/* 时间戳 ts 的 fence；返回 fd，失败 -errno */
static int ts_fence(int fd, unsigned ctx, unsigned ts)
{
	struct ts_event ev;
	int fence = -1, r;
	memset(&ev, 0, sizeof(ev));
	ev.type = TS_EVENT_FENCE;
	ev.timestamp = ts;
	ev.context_id = ctx;
	ev.priv = &fence;
	ev.len = sizeof(fence);
	r = xioctl(fd, IOCTL_TS_EVENT, &ev);
	if (r < 0)
		return r;
	return fence >= 0 ? fence : -EIO;
}

/* 等 fence 最多 ms 毫秒：1 到了，0 没到，<0 出错。kgsl 对已经到了的时间戳也要过一会儿（工作队列）才让 fence 响 */
static int fence_wait(int fd, int ms)
{
	struct pollfd p = {.fd = fd, .events = POLLIN, .revents = 0};
	double end = now_us() + ms * 1000.0;
	int r;
	for (;;) {
		r = poll(&p, 1, ms);
		if (r >= 0 || errno != EINTR)
			break;
		ms = (int)((end - now_us()) / 1000.0);
		if (ms < 0)
			ms = 0;
	}
	if (r < 0)
		return -errno;
	if (r > 0 && !(p.revents & POLLIN))
		return -EIO;
	return r;
}

/* SYNC_IOC_FILE_INFO 的 status：1 到了，0 没到，<0 出错 */
static int fence_status(int fd)
{
	struct sync_file_info fi;
	int r;
	memset(&fi, 0, sizeof(fi));
	r = xioctl(fd, SYNC_IOC_FILE_INFO, &fi);
	return r < 0 ? r : fi.status;
}

static int ts_wait(int fd, unsigned ctx, unsigned ts, unsigned ms)
{
	struct kgsl_device_waittimestamp_ctxtid w;
	memset(&w, 0, sizeof(w));
	w.context_id = ctx;
	w.timestamp = ts;
	w.timeout = ms;
	return xioctl(fd, IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID, &w);
}

/* 从堆里申请 n 字节；返回 dma-buf 的 fd，失败 -errno */
static int heap_alloc(size_t n)
{
	struct dma_heap_allocation_data a;
	int h = open(heap_path(), O_RDWR | O_CLOEXEC), r;
	if (h < 0)
		return -errno;
	memset(&a, 0, sizeof(a));
	a.len = n;
	a.fd_flags = O_RDWR | O_CLOEXEC;
	r = xioctl(h, DMA_HEAP_IOCTL_ALLOC, &a);
	close(h);
	return r < 0 ? r : (int)a.fd;
}

static int buf_sync(int fd, unsigned long long flags)
{
	struct dma_buf_sync sy;
	memset(&sy, 0, sizeof(sy));
	sy.flags = flags;
	return xioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
}

/* ------------------------------------------------------------------ */
/* 步骤名表（顺序 = 输出顺序）                                             */
/* ------------------------------------------------------------------ */
/* open 之后、k.* 之前的步骤；open 没过时全部输出 SKIP reason=no_open */
static const char *const STEPS_AFTER_OPEN[] = {
	"getprop.devinfo", "getprop.model", "getprop.repeat", "ctx", "mem.alloc", "mem.mmap", "mem.identity", "mem.rw",
	"mem.getinfo", "mem.munmap", "mem.remap", "mem.free", "neg.unknown", "neg.mismatch", "neg.e2big", "neg.sizebytes",
	"neg.badptr", "neg.tagged", "perf.loop", "heap.alloc", "heap.mmap", "heap.import", "heap.free", "fence.export",
	"fence.merge", "fence.future", "fence.pending", "quota", "map.flush", "multi.share", "multi.kill", "close", "proc.reconcile", "mem.reconcile", "acl.fork",
};
#define N_AFTER_OPEN ((int)(sizeof(STEPS_AFTER_OPEN) / sizeof(STEPS_AFTER_OPEN[0])))

/* ------------------------------------------------------------------ */
/* 步骤                                                                  */
/* ------------------------------------------------------------------ */
struct S {
	int fd;
	/* getprop.devinfo 的结果，getprop.repeat 对比用 */
	struct kgsl_devinfo di;
	int have_di;
	/* 内存 */
	unsigned id;
	int have_obj;
	unsigned long long size, mmapsize;
	size_t maplen;
	void *map;
	unsigned long long addr;
	int map_ok;
	/* 开始时的账，mem.reconcile 要回到这里（这时候可能还有别的进程在用 GPU） */
	struct pt base;
	int have_base;
	/* 堆 */
	int buf, heap_ok;
	void *bmap;
	unsigned bid;
};

static struct S s;

static void st_begin(void)
{
	struct pt p;
	int cohost;
	s.have_base = read_pt(&p) == 0;
	s.base = p;
	cohost = s.have_base && p.gate_ok;
	line("begin", "PASS", "ver=1 pid=%d uid=%d page=%ld cohost=%d", (int)getpid(), (int)getuid(), (long)sysconf(_SC_PAGESIZE), cohost);
}

/*
 * 返回 1 = 通过。没过的三种：
 *   - 内核没带 kgslpt=1：设备节点根本不存在（ENOENT），/proc/kgslpt 的 state 行写 gate=disabled -> SKIP reason=disabled
 *   - 没开同址：驱动对 open 回 ENODEV -> SKIP reason=not_cohost
 *   - 其余 FAIL
 * 前两种都当「没开」处理（*enodev = 1，退出码 3）：开关不是默认开的，不是故障。
 */
static int st_open(int *enodev)
{
	int fd = open(dev_path(), O_RDWR | O_CLOEXEC);
	if (fd >= 0) {
		s.fd = fd;
		line("open", "PASS", "fd=%d", fd);
		return 1;
	}
	if (errno == ENODEV || errno == ENOENT) {
		struct pt p;
		int e = errno;
		if (read_pt(&p) == 0 && p.gate_disabled) {
			*enodev = 1;
			line("open", "SKIP", "reason=disabled");
			return 0;
		}
		if (e == ENODEV) {
			*enodev = 1;
			line("open", "SKIP", "reason=not_cohost");
			return 0;
		}
		errno = e;
	}
	line("open", "FAIL", "errno=%s", ename(errno));
	return 0;
}

static void st_getprop_devinfo(void)
{
	unsigned char b[16 + sizeof(struct kgsl_devinfo) + 16];
	int r;
	memset(b, GUARD, sizeof(b));
	memset(b + 16, 0, sizeof(struct kgsl_devinfo));
	r = getprop(s.fd, KGSL_PROP_DEVICE_INFO, b + 16, sizeof(struct kgsl_devinfo));
	if (r != 0) {
		line("getprop.devinfo", "FAIL", "errno=%s", ename(-r));
		return;
	}
	memcpy(&s.di, b + 16, sizeof(s.di));
	s.have_di = 1;
	if (!guard_ok(b, 16) || !guard_ok(b + 16 + sizeof(struct kgsl_devinfo), 16)) {
		line("getprop.devinfo", "FAIL", "reason=guard chip_id=0x%x", s.di.chip_id);
		return;
	}
	if (s.di.chip_id == 0) {
		line("getprop.devinfo", "FAIL", "reason=chip_id_zero size=%zu", sizeof(struct kgsl_devinfo));
		return;
	}
	line("getprop.devinfo", "PASS", "size=%zu chip_id=0x%x gpu_id=%u gmem_kb=%llu device_id=%u", sizeof(struct kgsl_devinfo), s.di.chip_id,
	     s.di.gpu_id, (unsigned long long)s.di.gmem_sizebytes / 1024ULL, s.di.device_id);
}

static void st_getprop_model(void)
{
	unsigned char b[16 + 32 + 16];
	char m[33];
	size_t i;
	int r;
	memset(b, GUARD, sizeof(b));
	memset(b + 16, 0, 32);
	r = getprop(s.fd, KGSL_PROP_GPU_MODEL, b + 16, 32);
	if (r != 0) {
		line("getprop.model", "FAIL", "errno=%s", ename(-r));
		return;
	}
	memcpy(m, b + 16, 32);
	m[32] = 0;
	for (i = 0; m[i]; i++)
		if (!((m[i] >= '0' && m[i] <= '9') || (m[i] >= 'A' && m[i] <= 'Z') || (m[i] >= 'a' && m[i] <= 'z')))
			m[i] = '_';
	if (!guard_ok(b, 16) || !guard_ok(b + 48, 16)) {
		line("getprop.model", "FAIL", "reason=guard model=%s", m);
		return;
	}
	if (strncmp(m, "Adreno", 6) != 0) {
		line("getprop.model", "FAIL", "reason=not_adreno model=%s", m);
		return;
	}
	line("getprop.model", "PASS", "size=32 model=%s", m);
}

static void st_getprop_repeat(void)
{
	unsigned char b[sizeof(struct kgsl_devinfo) + 8];
	struct kgsl_devinfo d;
	int r, same, guard;
	if (!s.have_di) {
		line("getprop.repeat", "SKIP", "reason=no_devinfo");
		return;
	}
	memset(b, GUARD, sizeof(b));
	r = getprop(s.fd, KGSL_PROP_DEVICE_INFO, b, sizeof(struct kgsl_devinfo));
	if (r != 0) {
		line("getprop.repeat", "FAIL", "errno=%s", ename(-r));
		return;
	}
	memcpy(&d, b, sizeof(d));
	/* 逐字段比（结构里的填充字节内核可以不写） */
	same = d.device_id == s.di.device_id && d.chip_id == s.di.chip_id && d.mmu_enabled == s.di.mmu_enabled &&
	       d.gmem_gpubaseaddr == s.di.gmem_gpubaseaddr && d.gpu_id == s.di.gpu_id && d.gmem_sizebytes == s.di.gmem_sizebytes;
	guard = guard_ok(b + sizeof(struct kgsl_devinfo), 8);
	line("getprop.repeat", same && guard ? "PASS" : "FAIL", "same=%d guard=%d", same, guard);
}

static void st_ctx(void)
{
	struct kgsl_drawctxt_create c;
	struct kgsl_drawctxt_destroy d;
	unsigned flags = (unsigned)((KGSL_CONTEXT_TYPE_GL << KGSL_CONTEXT_TYPE_SHIFT) | KGSL_CONTEXT_NO_GMEM_ALLOC | KGSL_CONTEXT_PREAMBLE);
	int e;
	memset(&c, 0, sizeof(c));
	c.flags = flags;
	if (ioctl(s.fd, IOCTL_KGSL_DRAWCTXT_CREATE, &c) != 0) {
		line("ctx", "FAIL", "stage=create errno=%s flags=0x%08x", ename(errno), flags);
		return;
	}
	if (c.drawctxt_id == 0) {
		memset(&d, 0, sizeof(d));
		line("ctx", "FAIL", "reason=id_zero");
		return;
	}
	memset(&d, 0, sizeof(d));
	d.drawctxt_id = c.drawctxt_id;
	e = ioctl(s.fd, IOCTL_KGSL_DRAWCTXT_DESTROY, &d) == 0 ? 0 : errno;
	if (e)
		line("ctx", "FAIL", "id=%u stage=destroy errno=%s", c.drawctxt_id, ename(e));
	else
		line("ctx", "PASS", "id=%u destroy=ok", c.drawctxt_id);
}

static void st_mem_alloc(void)
{
	struct kgsl_gpumem_alloc_id a;
	int ret;
	memset(&a, 0, sizeof(a));
	a.size = 4096;
	a.flags = (unsigned)(KGSL_MEMFLAGS_USE_CPU_MAP | ((unsigned long long)KGSL_CACHEMODE_WRITEBACK << KGSL_CACHEMODE_SHIFT) |
			     ((unsigned long long)KGSL_MEMTYPE_OBJECTANY << KGSL_MEMTYPE_SHIFT));
	ret = ioctl(s.fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &a);
	if (ret != 0 && errno == EINVAL) {
		/* 照抄 G0A：最多再试一次，去掉 WRITEBACK（默认 WRITECOMBINE） */
		memset(&a, 0, sizeof(a));
		a.size = 4096;
		a.flags = (unsigned)(KGSL_MEMFLAGS_USE_CPU_MAP | ((unsigned long long)KGSL_MEMTYPE_OBJECTANY << KGSL_MEMTYPE_SHIFT));
		ret = ioctl(s.fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &a);
	}
	if (ret != 0) {
		line("mem.alloc", "FAIL", "errno=%s", ename(errno));
		return;
	}
	if (a.id == 0) {
		/* 宿主说成功但 id 是 0：当失败（没法释放一个 id 0 的对象） */
		line("mem.alloc", "FAIL", "reason=id_zero");
		return;
	}
	s.have_obj = 1;
	s.id = a.id;
	s.size = a.size;
	s.mmapsize = a.mmapsize;
	s.maplen = a.mmapsize ? (size_t)a.mmapsize : (size_t)a.size;
	if (s.maplen > (1u << 20))
		s.maplen = 1u << 20; /* 防御：4 KB 申请不会发生 */
	line("mem.alloc", "PASS", "id=%u size=%llu mmapsize=%llu flags=0x%x", a.id, (unsigned long long)a.size, (unsigned long long)a.mmapsize,
	     a.flags);
}

static void st_mem_mmap(void)
{
	void *m = mmap((void *)(uintptr_t)MEM_HINT, s.maplen, PROT_READ | PROT_WRITE, MAP_SHARED, s.fd, (off_t)((unsigned long long)s.id << 12));
	if (m == MAP_FAILED) {
		line("mem.mmap", "FAIL", "errno=%s", ename(errno));
		return;
	}
	s.map = m;
	s.addr = (unsigned long long)(uintptr_t)m;
	s.map_ok = 1;
	line("mem.mmap", "PASS", "addr=0x%llx in_window=%d hint=%d", s.addr, in_window(s.addr), s.addr == MEM_HINT);
}

static void st_mem_identity(void)
{
	struct kgsl_gpuobj_info gi;
	int same;
	memset(&gi, 0, sizeof(gi));
	gi.id = s.id;
	if (ioctl(s.fd, IOCTL_KGSL_GPUOBJ_INFO, &gi) != 0) {
		line("mem.identity", "FAIL", "errno=%s", ename(errno));
		return;
	}
	same = (unsigned long long)gi.gpuaddr == s.addr;
	line("mem.identity", same && in_window(s.addr) ? "PASS" : "FAIL", "gpuaddr=0x%llx addr=0x%llx same=%d", (unsigned long long)gi.gpuaddr, s.addr,
	     same);
}

static void st_mem_rw(void)
{
	volatile unsigned char *p = (volatile unsigned char *)s.map;
	size_t i, n = s.maplen < 4096 ? s.maplen : 4096;
	int ok = 1;
	for (i = 0; i < n; i++)
		p[i] = (unsigned char)(i * 131 + 7);
	for (i = 0; i < n; i++)
		if (p[i] != (unsigned char)(i * 131 + 7)) {
			ok = 0;
			break;
		}
	line("mem.rw", ok && n == 4096 ? "PASS" : "FAIL", "n=%zu", n);
}

static void st_mem_getinfo(void)
{
	struct kgsl_gpumem_get_info g;
	int same;
	memset(&g, 0, sizeof(g));
	g.id = s.id;
	if (ioctl(s.fd, IOCTL_KGSL_GPUMEM_GET_INFO, &g) != 0) {
		line("mem.getinfo", "FAIL", "errno=%s", ename(errno));
		return;
	}
	same = (unsigned long long)g.gpuaddr == s.addr;
	line("mem.getinfo", same && g.size == 4096 ? "PASS" : "FAIL", "gpuaddr=0x%llx size=%llu same=%d", (unsigned long long)g.gpuaddr,
	     (unsigned long long)g.size, same);
}

static void st_mem_munmap(void)
{
	if (munmap(s.map, s.maplen) == 0) {
		s.map_ok = 0;
		s.map = NULL;
		line0("mem.munmap", "PASS");
	} else {
		line("mem.munmap", "FAIL", "errno=%s", ename(errno));
	}
}

static void st_mem_remap(void)
{
	/* V1：SVM 对象 munmap 后不可重映射，预期宿主给 EBUSY（经转发层原样透出） */
	void *m = mmap((void *)(uintptr_t)s.addr, s.maplen, PROT_READ | PROT_WRITE, MAP_SHARED, s.fd, (off_t)((unsigned long long)s.id << 12));
	if (m == MAP_FAILED) {
		int e = errno;
		line("mem.remap", e == EBUSY ? "PASS" : "FAIL", "errno=%s", ename(e));
		return;
	}
	munmap(m, s.maplen);
	line("mem.remap", "FAIL", "errno=none addr=0x%llx", (unsigned long long)(uintptr_t)m);
}

static void st_mem_free(void)
{
	struct kgsl_gpumem_free_id f;
	memset(&f, 0, sizeof(f));
	f.id = s.id;
	if (ioctl(s.fd, IOCTL_KGSL_GPUMEM_FREE_ID, &f) == 0)
		line0("mem.free", "PASS");
	else
		line("mem.free", "FAIL", "errno=%s", ename(errno));
	s.have_obj = 0;
}

/* 负面用例：读读前读后的计数，判「恰好 +1」 */
#define NEG_BEFORE(step, p) \
	do { \
		if (read_pt(&(p)) != 0) { \
			line(step, "FAIL", "reason=no_proc"); \
			return; \
		} \
	} while (0)

static void st_neg_unknown(void)
{
	struct pt b, a;
	unsigned char buf[32];
	int r, e;
	NEG_BEFORE("neg.unknown", b);
	memset(buf, 0, sizeof(buf));
	r = ioctl(s.fd, CMD_NO_RULE, buf);
	e = errno;
	if (read_pt(&a) != 0) {
		line("neg.unknown", "FAIL", "reason=no_proc");
		return;
	}
	if (r == -1 && e == ENOTTY && a.c[C_UNKNOWN] == b.c[C_UNKNOWN] + 1)
		line("neg.unknown", "PASS", "errno=ENOTTY counter=%llu", a.c[C_UNKNOWN]);
	else
		line("neg.unknown", "FAIL", "ret=%d errno=%s before=%llu counter=%llu", r, ename(r == -1 ? e : 0), b.c[C_UNKNOWN], a.c[C_UNKNOWN]);
}

static void st_neg_mismatch(void)
{
	struct pt b, a;
	unsigned char buf[64];
	struct kgsl_device_getproperty gp;
	int r, e, guard;
	NEG_BEFORE("neg.mismatch", b);
	memset(buf, GUARD, sizeof(buf));
	memset(&gp, 0, sizeof(gp));
	gp.type = KGSL_PROP_DEVICE_INFO;
	gp.value = buf;
	gp.sizebytes = sizeof(struct kgsl_devinfo);
	r = ioctl(s.fd, CMD_GETPROP_NOIN, &gp);
	e = errno;
	guard = guard_ok(buf, sizeof(buf));
	if (read_pt(&a) != 0) {
		line("neg.mismatch", "FAIL", "reason=no_proc");
		return;
	}
	if (r == -1 && e == ENOTTY && guard && a.c[C_MISMATCH] == b.c[C_MISMATCH] + 1)
		line("neg.mismatch", "PASS", "errno=ENOTTY guard=1 counter=%llu", a.c[C_MISMATCH]);
	else
		line("neg.mismatch", "FAIL", "ret=%d errno=%s guard=%d before=%llu counter=%llu", r, ename(r == -1 ? e : 0), guard, b.c[C_MISMATCH],
		     a.c[C_MISMATCH]);
}

static void st_neg_e2big(void)
{
	static unsigned char big[5000];
	struct pt b, a;
	int r, e;
	NEG_BEFORE("neg.e2big", b);
	memset(big, 0, sizeof(big));
	r = ioctl(s.fd, _IOC(_IOC_READ | _IOC_WRITE, KGSL_IOC_TYPE, 0x02, 5000), big);
	e = errno;
	if (read_pt(&a) != 0) {
		line("neg.e2big", "FAIL", "reason=no_proc");
		return;
	}
	if (r == -1 && e == E2BIG && a.c[C_E2BIG] == b.c[C_E2BIG] + 1)
		line("neg.e2big", "PASS", "errno=E2BIG");
	else
		line("neg.e2big", "FAIL", "ret=%d errno=%s before=%llu counter=%llu", r, ename(r == -1 ? e : 0), b.c[C_E2BIG], a.c[C_E2BIG]);
}

static void st_neg_sizebytes(void)
{
	unsigned char buf[64];
	struct pt b, a;
	int r;
	NEG_BEFORE("neg.sizebytes", b);
	memset(buf, 0, sizeof(buf));
	r = getprop(s.fd, KGSL_PROP_DEVICE_INFO, buf, 4097);
	if (read_pt(&a) != 0) {
		line("neg.sizebytes", "FAIL", "reason=no_proc");
		return;
	}
	if (r == -EINVAL && a.c[C_EINVAL] == b.c[C_EINVAL] + 1)
		line("neg.sizebytes", "PASS", "errno=EINVAL");
	else
		line("neg.sizebytes", "FAIL", "errno=%s before=%llu counter=%llu", ename(r < 0 ? -r : 0), b.c[C_EINVAL], a.c[C_EINVAL]);
}

static void st_neg_badptr(void)
{
	struct pt b, a;
	int r;
	NEG_BEFORE("neg.badptr", b);
	r = getprop(s.fd, KGSL_PROP_DEVICE_INFO, (void *)(uintptr_t)0x10, sizeof(struct kgsl_devinfo));
	if (read_pt(&a) != 0) {
		line("neg.badptr", "FAIL", "reason=no_proc");
		return;
	}
	/* GETPROPERTY 的缓冲区双向（IN | OUT），所以先读：读不了 = efault_pre 恰好 +1，宿主一次都没调（post 不动） */
	if (r == -EFAULT && a.c[C_EFAULT_PRE] == b.c[C_EFAULT_PRE] + 1 && a.c[C_EFAULT_POST] == b.c[C_EFAULT_POST])
		line("neg.badptr", "PASS", "errno=EFAULT efault_pre=%llu", a.c[C_EFAULT_PRE]);
	else
		line("neg.badptr", "FAIL", "errno=%s before=%llu efault_pre=%llu efault_post=%llu", ename(r < 0 ? -r : 0), b.c[C_EFAULT_PRE],
		     a.c[C_EFAULT_PRE], a.c[C_EFAULT_POST]);
}

static void st_neg_tagged(void)
{
	unsigned char buf[64];
	int r;
	memset(buf, 0, sizeof(buf));
	r = getprop(s.fd, KGSL_PROP_DEVICE_INFO, (void *)((uintptr_t)buf | ((uintptr_t)0x2a << 56)), sizeof(struct kgsl_devinfo));
	/* 不崩即 PASS；UML 里 untagged_addr 是恒等，带标签的指针预期 EFAULT */
	if (r == 0)
		line("neg.tagged", "PASS", "rc=0 tag=ok");
	else if (r == -EFAULT)
		line("neg.tagged", "PASS", "rc=-%d tag=efault", EFAULT);
	else
		line("neg.tagged", "FAIL", "rc=%d tag=other", r);
}

static void st_perf_loop(void)
{
	unsigned char b[sizeof(struct kgsl_devinfo) + 8];
	struct pt p;
	double t0, t1, total_us;
	int i, bad = 0, have;
	int wfd = open(PROC_STAT, O_WRONLY | O_CLOEXEC);
	if (wfd >= 0) {
		ssize_t w = write(wfd, "reset\n", 6);
		(void)w;
		close(wfd);
	}
	t0 = now_us();
	for (i = 0; i < 1000; i++)
		if (getprop(s.fd, KGSL_PROP_DEVICE_INFO, b, sizeof(struct kgsl_devinfo)) != 0)
			bad++;
	t1 = now_us();
	if (bad) {
		line("perf.loop", "FAIL", "n=1000 failed=%d", bad);
		return;
	}
	total_us = (t1 - t0) / 1000.0; /* 整批平均：客户机里 clock_gettime 本身要 ~30 us，不能逐次计时 */
	have = read_pt(&p) == 0 && p.has_cmd;
	if (have) {
		double host = (double)p.host_p50_ns / 1000.0, fwd = total_us - host;
		line("perf.loop", "PASS", "n=1000 total_us=%.1f host_p50_us=%.1f ovh_p50_us=%.1f ovh_p99_us=%.1f fwd_us=%.1f review=%d", total_us, host,
		     (double)p.ovh_p50_ns / 1000.0, (double)p.ovh_p99_ns / 1000.0, fwd, fwd > 10.0);
	} else {
		/* 没有 /proc/kgslpt 的分位数：只有整批平均，review 按它判 */
		line("perf.loop", "PASS", "n=1000 total_us=%.1f host_p50_us=na ovh_p50_us=na ovh_p99_us=na fwd_us=na review=%d", total_us, total_us > 10.0);
	}
}

/* 申请一块 dma-buf，大小从 lseek 看（Mesa 就是这么问的） */
static void st_heap_alloc(void)
{
	off_t end;
	int fd = heap_alloc(HEAP_SIZE);
	if (fd < 0) {
		line("heap.alloc", "FAIL", "errno=%s", ename(-fd));
		return;
	}
	end = lseek(fd, 0, SEEK_END);
	if (end != (off_t)HEAP_SIZE) {
		line("heap.alloc", "FAIL", "reason=size size=%lld want=%u", (long long)end, HEAP_SIZE);
		close(fd);
		return;
	}
	s.buf = fd;
	s.heap_ok = 1;
	line("heap.alloc", "PASS", "size=%u", HEAP_SIZE);
}

static void st_heap_mmap(void)
{
	int e1, e2, ok;
	void *m = mmap(NULL, HEAP_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, s.buf, 0);
	if (m == MAP_FAILED) {
		line("heap.mmap", "FAIL", "errno=%s", ename(errno));
		return;
	}
	s.bmap = m;
	e1 = buf_sync(s.buf, DMA_BUF_SYNC_START | DMA_BUF_SYNC_RW);
	fill(m, HEAP_SIZE, 1);
	ok = filled(m, HEAP_SIZE, 1);
	e2 = buf_sync(s.buf, DMA_BUF_SYNC_END | DMA_BUF_SYNC_RW);
	line("heap.mmap", ok && !e1 && !e2 && in_window((uintptr_t)m) ? "PASS" : "FAIL", "addr=0x%llx in_window=%d rw=%d sync=%s sync_end=%s",
	     (unsigned long long)(uintptr_t)m, in_window((uintptr_t)m), ok, ename(-e1), ename(-e2));
}

/* 导入成 GPU 对象，关掉 fd：映射和对象都还要在，那块内存也还要算在账上 */
static void st_heap_import(void)
{
	struct kgsl_gpuobj_import im;
	struct kgsl_gpuobj_import_dma_buf db = {.fd = s.buf};
	struct kgsl_gpuobj_info gi;
	struct pt p;
	int r, ok;
	memset(&im, 0, sizeof(im));
	im.priv = (uintptr_t)&db;
	im.priv_len = sizeof(db);
	im.type = KGSL_USER_MEM_TYPE_DMABUF;
	r = xioctl(s.fd, IOCTL_KGSL_GPUOBJ_IMPORT, &im);
	if (r < 0 || im.id == 0) {
		line("heap.import", "FAIL", "stage=import errno=%s id=%u", ename(r < 0 ? -r : 0), im.id);
		return;
	}
	s.bid = im.id;
	memset(&gi, 0, sizeof(gi));
	gi.id = im.id;
	r = xioctl(s.fd, IOCTL_KGSL_GPUOBJ_INFO, &gi);
	if (r < 0) {
		line("heap.import", "FAIL", "stage=info errno=%s id=%u", ename(-r), im.id);
		return;
	}
	close(s.buf);
	s.buf = -1;
	ok = filled(s.bmap, HEAP_SIZE, 1);
	if (read_pt(&p) != 0 || !p.has_mem) {
		line("heap.import", "FAIL", "reason=no_proc");
		return;
	}
	line("heap.import",
	     ok && gi.gpuaddr != 0 && gi.size >= HEAP_SIZE && p.c[C_USED] >= s.base.c[C_USED] + HEAP_SIZE ? "PASS" : "FAIL",
	     "id=%u gpuaddr=0x%llx size=%llu kept=%d used=%llu base=%llu", im.id, (unsigned long long)gi.gpuaddr, (unsigned long long)gi.size, ok,
	     p.c[C_USED], s.base.c[C_USED]);
}

/* 等 /proc/kgslpt 的账回到 b 那时（fput 可能晚一点）；返回 1 = 平了，0 = 没平，-1 = 读不到 */
static int settled_to(const struct pt *b, struct pt *p, int objs_too)
{
	int i;
	for (i = 0; i < 20; i++) {
		struct timespec ts = {0, 10 * 1000 * 1000};
		if (read_pt(p) != 0 || !p->has_mem || !p->has_fence)
			return -1;
		if (p->c[C_USED] <= b->c[C_USED] && p->c[C_DMABUFS] <= b->c[C_DMABUFS] && p->c[C_FENCES] <= b->c[C_FENCES] &&
		    (!objs_too || p->c[C_OBJS] <= b->c[C_OBJS]))
			return 1;
		nanosleep(&ts, NULL);
	}
	return 0;
}

/* 回到程序开始时 */
static int settled(struct pt *p, int objs_too)
{
	return s.have_base ? settled_to(&s.base, p, objs_too) : -1;
}

static void st_heap_free(void)
{
	struct kgsl_gpuobj_free f;
	struct pt p;
	int r, e = 0, ok;
	memset(&f, 0, sizeof(f));
	f.id = s.bid;
	r = xioctl(s.fd, IOCTL_KGSL_GPUOBJ_FREE, &f);
	if (munmap(s.bmap, HEAP_SIZE) != 0)
		e = errno;
	s.bmap = NULL;
	ok = settled(&p, 0);
	if (ok < 0) {
		line("heap.free", "FAIL", "reason=no_proc");
		return;
	}
	line("heap.free", r == 0 && e == 0 && ok ? "PASS" : "FAIL", "free=%s munmap=%s used=%llu dmabufs=%llu", ename(-r), ename(e), p.c[C_USED],
	     p.c[C_DMABUFS]);
}

/* 新上下文的时间戳 0 已经到了：导出的 fence 马上响，直接等也马上回 0 */
static void st_fence_export(void)
{
	unsigned ctx;
	int r, f, got = 0, stat = 0, w;
	r = ctx_new(s.fd, 0, &ctx);
	if (r < 0) {
		line("fence.export", "FAIL", "stage=ctx errno=%s", ename(-r));
		return;
	}
	f = ts_fence(s.fd, ctx, 0);
	if (f >= 0) {
		got = fence_wait(f, 1000);
		stat = fence_status(f);
		close(f);
	}
	w = ts_wait(s.fd, ctx, 0, 1000);
	ctx_del(s.fd, ctx);
	if (f < 0)
		line("fence.export", "FAIL", "stage=export errno=%s", ename(-f));
	else
		line("fence.export", got == 1 && stat == 1 && w == 0 ? "PASS" : "FAIL", "poll=%d status=%d wait=%s", got, stat, ename(-w));
}

static void st_fence_merge(void)
{
	struct sync_merge_data m;
	unsigned ctx;
	int r, a, b, got = 0;
	r = ctx_new(s.fd, 0, &ctx);
	if (r < 0) {
		line("fence.merge", "FAIL", "stage=ctx errno=%s", ename(-r));
		return;
	}
	a = ts_fence(s.fd, ctx, 0);
	b = ts_fence(s.fd, ctx, 0);
	memset(&m, 0, sizeof(m));
	snprintf(m.name, sizeof(m.name), "selftest");
	m.fd2 = b;
	m.fence = -1;
	r = a < 0 ? a : b < 0 ? b : xioctl(a, SYNC_IOC_MERGE, &m);
	/* 合并出来的自己站得住：先关掉原来两个 */
	if (a >= 0)
		close(a);
	if (b >= 0)
		close(b);
	ctx_del(s.fd, ctx);
	if (r < 0 || m.fence < 0) {
		line("fence.merge", "FAIL", "errno=%s", ename(r < 0 ? -r : 0));
		return;
	}
	got = fence_wait(m.fence, 1000);
	r = fence_status(m.fence);
	close(m.fence);
	line("fence.merge", got == 1 && r == 1 ? "PASS" : "FAIL", "poll=%d status=%d", got, r);
}

/* 从没提交过的时间戳：导出和等待都要马上报错，不能睡在那里（宿主 kgsl 的回答应该是 EINVAL，打出来看） */
static void st_fence_future(void)
{
	unsigned ctx;
	double t0;
	int r, f, w;
	r = ctx_new(s.fd, 0, &ctx);
	if (r < 0) {
		line("fence.future", "FAIL", "stage=ctx errno=%s", ename(-r));
		return;
	}
	f = ts_fence(s.fd, ctx, 1000);
	if (f >= 0)
		close(f);
	t0 = now_us();
	w = ts_wait(s.fd, ctx, 1000, 2000);
	t0 = (now_us() - t0) / 1000.0;
	ctx_del(s.fd, ctx);
	line("fence.future", f < 0 && w < 0 && w != -ETIMEDOUT && t0 < 1000.0 ? "PASS" : "FAIL", "fence=%s wait=%s ms=%.1f", ename(f < 0 ? -f : 0),
	     ename(w < 0 ? -w : 0), t0);
}

/*
 * 一直不到的 fence：poll 和 WAITTIMESTAMP 都要按时超时（ETIMEDOUT，早不得也晚不得），上下文一销毁就响。
 * 上下文得是「时间戳由用户自己给」的，宿主才肯为没提交过的时间戳给 fence；宿主不肯就跳过，不是错。
 */
static void st_fence_pending(void)
{
	unsigned ctx;
	double t0, ms;
	int r, f, early, stat, w, late;
	r = ctx_new(s.fd, CTX_USER_GENERATED_TS, &ctx);
	if (r < 0) {
		line("fence.pending", "SKIP", "reason=no_user_ts stage=ctx errno=%s", ename(-r));
		return;
	}
	f = ts_fence(s.fd, ctx, 5);
	if (f < 0) {
		ctx_del(s.fd, ctx);
		line("fence.pending", "SKIP", "reason=no_user_ts stage=export errno=%s", ename(-f));
		return;
	}
	early = fence_wait(f, 20);
	stat = fence_status(f);
	t0 = now_us();
	w = ts_wait(s.fd, ctx, 5, 40);
	ms = (now_us() - t0) / 1000.0;
	r = ctx_del(s.fd, ctx);
	late = fence_wait(f, 2000);
	close(f);
	line("fence.pending", early == 0 && stat == 0 && w == -ETIMEDOUT && ms >= 35.0 && ms < 2000.0 && r == 0 && late == 1 ? "PASS" : "FAIL",
	     "poll=%d status=%d wait=%s ms=%.1f destroy=%s after=%d", early, stat, ename(-w), ms, ename(-r), late);
}

/* 上限：每次 open 16 个上下文（ENOMEM），每个进程 16 次 open（EMFILE），多的那个不许成，前面的都要还得掉 */
static void st_quota(void)
{
	unsigned ctx[MAX_CTX + 1];
	int fds[MAX_OPEN_PROC + 1];
	int nc, nf, ec = 0, ef = 0, i, bad = 0;
	for (nc = 0; nc < MAX_CTX + 1; nc++) {
		ec = ctx_new(s.fd, 0, &ctx[nc]);
		if (ec < 0)
			break;
	}
	for (i = 0; i < nc; i++)
		if (ctx_del(s.fd, ctx[i]) != 0)
			bad++;
	for (nf = 0; nf < MAX_OPEN_PROC + 1; nf++) {
		fds[nf] = open(dev_path(), O_RDWR | O_CLOEXEC);
		if (fds[nf] < 0) {
			ef = -errno;
			break;
		}
	}
	for (i = 0; i < nf; i++)
		if (close(fds[i]) != 0)
			bad++;
	line("quota", nc == MAX_CTX && ec == -ENOMEM && nf == MAX_OPEN_PROC - 1 && ef == -EMFILE && !bad ? "PASS" : "FAIL",
	     "ctx=%d errno=%s opens=%d errno2=%s bad=%d", nc, ename(-ec), nf + 1, ename(-ef), bad);
}

/*
 * 设备映射（GPU 对象、dma-buf）要经得起客户机内核的冲刷：fork 会把整个地址空间改成写时复制，mprotect / munmap 一段段地冲，
 * 多线程时还冲到别的虚拟 CPU 上。冲刷要是把设备映射也收走，下次访问就是 SIGBUS。
 * 在子进程里做：它自己开设备，被信号杀了，主进程照样能报出来。
 */
#define FL_PAGES 32
#define FL_FORKS 25
#define FL_MIN_US 300000.0

struct flush_shared { /* 子进程写，主进程读 */
	volatile int stage; /* 走到哪一步，见 flush_child */
	volatile int err;
	volatile unsigned rounds, forks, prots;
};

static struct flush_shared *fl;
static volatile int fl_stop;

static void *flush_prot(void *arg)
{
	size_t pg = (size_t)sysconf(_SC_PAGESIZE), n = FL_PAGES * pg;
	int fail = 0;
	(void)arg;
	while (!fl_stop && !fail) {
		unsigned char *m = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		size_t i;
		if (m == MAP_FAILED)
			return (void *)1;
		for (i = 0; i < n; i += pg)
			m[i] = (unsigned char)i;
		if (mprotect(m, n, PROT_READ) || mprotect(m + pg, pg, PROT_READ | PROT_WRITE) || mprotect(m, n, PROT_READ | PROT_WRITE) ||
		    madvise(m, n / 2, MADV_DONTNEED))
			fail = 1;
		for (i = 0; i < n; i += pg)
			m[i]++;
		if (munmap(m, n))
			fail = 1;
		fl->prots++;
	}
	return fail ? (void *)1 : NULL;
}

static void *flush_fork(void *arg)
{
	static unsigned char page[4096];
	int i;
	(void)arg;
	for (i = 0; i < FL_FORKS; i++) {
		int st = 0;
		pid_t pid = fork(), r;
		if (pid < 0)
			return (void *)1;
		if (pid == 0) {
			page[0]++;
			_exit(page[0] == (unsigned char)(i + 1) ? 0 : 1);
		}
		page[0]++;
		while ((r = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
			;
		if (r != pid || !WIFEXITED(st) || WEXITSTATUS(st) != 0)
			return (void *)1;
		fl->forks++;
	}
	return NULL;
}

/* 返回 0 = 好；否则 fl->stage / fl->err 说明在哪里坏的 */
static int flush_child(void)
{
	struct kgsl_gpumem_alloc_id a;
	struct kgsl_gpumem_free_id fr;
	pthread_t t[3];
	void *ret, *dm, *gm;
	double end;
	unsigned seed = 0;
	int fd, buf, i, nt = 0, bad = 0;

#define STAGE(n, cond, e) do { fl->stage = (n); if (!(cond)) { fl->err = (e); return 1; } } while (0)
	fd = open(dev_path(), O_RDWR | O_CLOEXEC);
	STAGE(1, fd >= 0, errno);
	buf = heap_alloc(HEAP_SIZE);
	STAGE(2, buf >= 0, -buf);
	dm = mmap(NULL, HEAP_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, buf, 0);
	STAGE(3, dm != MAP_FAILED, errno);
	memset(&a, 0, sizeof(a));
	a.size = HEAP_SIZE;
	a.flags = (unsigned)(KGSL_MEMFLAGS_USE_CPU_MAP | ((unsigned long long)KGSL_MEMTYPE_OBJECTANY << KGSL_MEMTYPE_SHIFT));
	i = xioctl(fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &a);
	STAGE(4, i == 0 && a.id != 0, -i);
	gm = mmap(NULL, HEAP_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, (off_t)((unsigned long long)a.id << 12));
	STAGE(5, gm != MAP_FAILED, errno);
	fill(dm, HEAP_SIZE, 200);
	fill(gm, HEAP_SIZE, 100);

	fl->stage = 6;
	for (nt = 0; nt < 3; nt++) {
		i = pthread_create(&t[nt], NULL, nt < 2 ? flush_prot : flush_fork, NULL);
		if (i) {
			fl->err = i;
			fl_stop = 1;
			bad = 1;
			break;
		}
	}
	end = now_us() + FL_MIN_US;
	while (!bad && (now_us() < end || fl->forks < FL_FORKS)) {
		/* 先看上一轮写的还在，再写新的 */
		if (!filled(dm, HEAP_SIZE, seed + 200) || !filled(gm, HEAP_SIZE, seed + 100)) {
			bad = 1;
			break;
		}
		seed++;
		fill(dm, HEAP_SIZE, seed + 200);
		fill(gm, HEAP_SIZE, seed + 100);
		fl->rounds++;
		if (now_us() > end + 20e6) /* fork 的线程早退了，下面的 join 会说 */
			break;
	}
	fl_stop = 1;
	for (i = 0; i < nt; i++)
		if (pthread_join(t[i], &ret) != 0 || ret != NULL)
			bad = 1;
	if (bad)
		return 1;

	/* 设备映射自己的 mprotect（整段才行，拆不开） */
	STAGE(7, mprotect(dm, HEAP_SIZE, PROT_READ) == 0 && mprotect(gm, HEAP_SIZE, PROT_READ) == 0, errno);
	STAGE(8, filled(dm, HEAP_SIZE, seed + 200) && filled(gm, HEAP_SIZE, seed + 100), 0);
	STAGE(9, mprotect(dm, HEAP_SIZE, PROT_READ | PROT_WRITE) == 0 && mprotect(gm, HEAP_SIZE, PROT_READ | PROT_WRITE) == 0, errno);
	fill(dm, HEAP_SIZE, 7);
	fill(gm, HEAP_SIZE, 9);
	STAGE(10, filled(dm, HEAP_SIZE, 7) && filled(gm, HEAP_SIZE, 9), 0);
	STAGE(11, munmap(dm, HEAP_SIZE) == 0 && munmap(gm, HEAP_SIZE) == 0, errno);
	memset(&fr, 0, sizeof(fr));
	fr.id = a.id;
	i = xioctl(fd, IOCTL_KGSL_GPUMEM_FREE_ID, &fr);
	STAGE(12, i == 0, -i);
	STAGE(13, close(buf) == 0 && close(fd) == 0, errno);
#undef STAGE
	return 0;
}

static void st_map_flush(void)
{
	struct pt b, a;
	pid_t pid, r;
	int st = 0;
	void *m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	if (m == MAP_FAILED) {
		line("map.flush", "FAIL", "reason=shared errno=%s", ename(errno));
		return;
	}
	fl = m;
	if (read_pt(&b) != 0) {
		line("map.flush", "FAIL", "reason=no_proc");
		return;
	}
	pid = fork();
	if (pid < 0) {
		line("map.flush", "FAIL", "reason=fork errno=%s", ename(errno));
		return;
	}
	if (pid == 0) {
		alarm(30);
		_exit(flush_child());
	}
	while ((r = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
		;
	if (read_pt(&a) != 0) {
		line("map.flush", "FAIL", "reason=no_proc");
		return;
	}
	line("map.flush", r == pid && WIFEXITED(st) && WEXITSTATUS(st) == 0 && a.c[C_SIGBUS] == b.c[C_SIGBUS] ? "PASS" : "FAIL",
	     "%s=%d stage=%d errno=%s rounds=%u forks=%u prots=%u sigbus=%llu", r == pid && WIFEXITED(st) ? "exit" : "sig",
	     r == pid ? (WIFEXITED(st) ? WEXITSTATUS(st) : WTERMSIG(st)) : -1, fl->stage, ename(fl->err), fl->rounds, fl->forks, fl->prots,
	     a.c[C_SIGBUS] - b.c[C_SIGBUS]);
}

/*
 * 安卓里的用法：几个进程、每个好几条线程同时用 GPU，缓冲和 fence 用 SCM_RIGHTS 传来传去，最后一个引用常常不在申请它的进程里关掉。
 * 同址模式下所有客户机进程共用一张宿主 fd 表，每个 dma-buf 和 fence 占一个宿主 fd：一次开 MU_BUFS 个，号就一定过了 128。
 * v134 正是死在这里：bionic 的 close() 对 128 号以上的 fd 要查一张只在第一个用它的进程里才有的表，
 * 别的进程一关就是内核代码里的段错误（日志里 "cohost: lost … err=-1011"，这里是子进程被 9 号信号杀掉）。
 */
#define MU_THREADS 4
#define MU_BUFS 160
#define MU_FENCES 16
#define MU_SEND 64 /* 传给另一个进程的缓冲；fence 全传 */
#define MU_GC 4 /* 留在没人收的 socket 里的缓冲：由内核自己的线程关掉 */
#define MU_SIZE 4096u
#define MU_ROUNDS 3
#define MU_BATCH 16

enum { MU_MAKER, MU_TAKER, MU_LEFT, MU_NPROC };

struct multi_shared { /* 几个子进程写，主进程读 */
	volatile int stage[MU_NPROC], err[MU_NPROC];
	volatile int left_st; /* maker 收的 left 的结局 */
	volatile int dropped, closed, over, taken, ready; /* 走到哪了：left 放手 / maker 关完 / 上下文没了 / taker 关完 / 可以杀了 */
	volatile unsigned churns;
};

static struct multi_shared *mu;
static int mu_dev, mu_buf[MU_BUFS], mu_fence[MU_FENCES];
static unsigned mu_ctx;
static int mu_pending; /* 1 = fence 是一直不到的那种，0 = 宿主不给，用已经到了的 */
static volatile int mu_stop, mu_made, mu_bad;

static void nap_ms(unsigned ms)
{
	struct timespec ts = {ms / 1000, (long)(ms % 1000) * 1000000};
	nanosleep(&ts, NULL);
}

/* 等另一个进程走到；最多 ms 毫秒 */
static int mu_wait(volatile int *flag, int ms)
{
	double end = now_us() + ms * 1000.0;
	while (!__atomic_load_n(flag, __ATOMIC_ACQUIRE)) {
		if (now_us() > end)
			return 0;
		nap_ms(1);
	}
	return 1;
}

static void mu_set(volatile int *flag)
{
	__atomic_store_n(flag, 1, __ATOMIC_RELEASE);
}

static int send_fds(int sock, const int *fds, int n)
{
	union {
		struct cmsghdr h;
		char b[CMSG_SPACE(MU_BATCH * sizeof(int))];
	} c;
	char one = 'f';
	struct iovec io = {.iov_base = &one, .iov_len = 1};
	struct msghdr m;
	struct cmsghdr *h;
	ssize_t r;
	memset(&m, 0, sizeof(m));
	memset(&c, 0, sizeof(c));
	m.msg_iov = &io;
	m.msg_iovlen = 1;
	m.msg_control = c.b;
	m.msg_controllen = CMSG_SPACE((size_t)n * sizeof(int));
	h = CMSG_FIRSTHDR(&m);
	h->cmsg_level = SOL_SOCKET;
	h->cmsg_type = SCM_RIGHTS;
	h->cmsg_len = CMSG_LEN((size_t)n * sizeof(int));
	memcpy(CMSG_DATA(h), fds, (size_t)n * sizeof(int));
	do
		r = sendmsg(sock, &m, MSG_NOSIGNAL);
	while (r < 0 && errno == EINTR);
	return r == 1 ? 0 : r < 0 ? -errno : -EIO;
}

/* 收一批；返回收到几个，失败 -errno */
static int recv_fds(int sock, int *fds, int max)
{
	union {
		struct cmsghdr h;
		char b[CMSG_SPACE(MU_BATCH * sizeof(int))];
	} c;
	char one;
	struct iovec io = {.iov_base = &one, .iov_len = 1};
	struct msghdr m;
	struct cmsghdr *h;
	ssize_t r;
	int n;
	memset(&m, 0, sizeof(m));
	memset(&c, 0, sizeof(c));
	m.msg_iov = &io;
	m.msg_iovlen = 1;
	m.msg_control = c.b;
	m.msg_controllen = sizeof(c.b);
	do
		r = recvmsg(sock, &m, MSG_CMSG_CLOEXEC);
	while (r < 0 && errno == EINTR);
	if (r != 1)
		return r < 0 ? -errno : -EIO;
	h = CMSG_FIRSTHDR(&m);
	if (!h || h->cmsg_level != SOL_SOCKET || h->cmsg_type != SCM_RIGHTS || (m.msg_flags & MSG_CTRUNC))
		return -EPROTO;
	n = (int)((h->cmsg_len - CMSG_LEN(0)) / sizeof(int));
	if (n > max)
		return -EPROTO;
	memcpy(fds, CMSG_DATA(h), (size_t)n * sizeof(int));
	return n;
}

/* 一条线程：先做自己那一份缓冲和 fence，再不停地做 fence、合并、等、关 */
static void *mu_thread(void *arg)
{
	int me = (int)(intptr_t)arg, i;
	for (i = me; i < MU_BUFS; i += MU_THREADS)
		if ((mu_buf[i] = heap_alloc(MU_SIZE)) < 0)
			mu_bad = -mu_buf[i];
	for (i = me; i < MU_FENCES; i += MU_THREADS)
		if ((mu_fence[i] = ts_fence(mu_dev, mu_ctx, mu_pending ? 5 : 0)) < 0)
			mu_bad = -mu_fence[i];
	__atomic_add_fetch(&mu_made, 1, __ATOMIC_SEQ_CST);
	while (!mu_stop && !mu_bad) {
		struct sync_merge_data md;
		int a = ts_fence(mu_dev, mu_ctx, 0), b = ts_fence(mu_dev, mu_ctx, 0), r = -EBADF;
		memset(&md, 0, sizeof(md));
		memcpy(md.name, "multi", 6);
		md.fd2 = b;
		if (a >= 0 && b >= 0)
			r = xioctl(a, SYNC_IOC_MERGE, &md);
		if (r < 0 || fence_wait(md.fence, 2000) != 1)
			mu_bad = r < 0 ? -r : ETIMEDOUT;
		if (r >= 0)
			close(md.fence);
		if (a >= 0)
			close(a);
		if (b >= 0)
			close(b);
		__atomic_add_fetch(&mu->churns, 1, __ATOMIC_RELAXED);
	}
	return NULL;
}

/* 睡在 GPU 上的两条线程（multi.kill）：等 fence、等时间戳 */
static void *mu_poller(void *arg)
{
	(void)arg;
	fence_wait(mu_fence[0], 60000);
	return NULL;
}

static void *mu_waiter(void *arg)
{
	(void)arg;
	ts_wait(mu_dev, mu_ctx, 5, 60000);
	return NULL;
}

#define STAGE(n, cond, e) do { mu->stage[role] = (n); if (!(cond)) { mu->err[role] = (e); return 1; } } while (0)

/* 开设备、上下文、线程，等它们把缓冲和 fence 都做好 */
static int mu_start(int role, pthread_t *t)
{
	int i, r;
	mu_dev = open(dev_path(), O_RDWR | O_CLOEXEC);
	STAGE(1, mu_dev >= 0, errno);
	r = ctx_new(mu_dev, CTX_USER_GENERATED_TS, &mu_ctx);
	if (r == 0) {
		int f = ts_fence(mu_dev, mu_ctx, 5);
		mu_pending = f >= 0;
		if (f >= 0)
			close(f);
		else
			ctx_del(mu_dev, mu_ctx);
	}
	if (!mu_pending)
		r = ctx_new(mu_dev, 0, &mu_ctx);
	STAGE(2, r == 0, -r);
	for (i = 0; i < MU_THREADS; i++) {
		r = pthread_create(&t[i], NULL, mu_thread, (void *)(intptr_t)i);
		STAGE(3, r == 0, r);
	}
	for (i = 0; i < 10000 && mu_made < MU_THREADS; i++)
		nap_ms(1);
	STAGE(4, mu_made == MU_THREADS && !mu_bad, mu_bad);
	return 0;
}

/* 从有线程的 maker fork 出来的：手里有它全部的 fd。传给 taker 的先放手，其余的在 maker 和 taker 之后、退出时由内核关 */
static int mu_left(void)
{
	const int role = MU_LEFT;
	int i, bad = 0;
	for (i = 0; i < MU_SEND; i++)
		bad |= close(mu_buf[i]);
	for (i = 0; i < MU_FENCES; i++)
		bad |= close(mu_fence[i]);
	STAGE(1, !bad, errno);
	mu_set(&mu->dropped);
	mu_wait(&mu->closed, 10000);
	mu_wait(&mu->taken, 3000);
	mu->stage[role] = 2;
	return 0;
}

static int mu_maker(int sock)
{
	const int role = MU_MAKER;
	pthread_t t[MU_THREADS];
	int more[8], pair[2], all[2 + MU_GC], i, r, st = -1, bad = 0;
	pid_t pid, w;
	if (mu_start(role, t))
		return 1;
	/* 线程还在跑的时候 fork */
	pid = fork();
	STAGE(5, pid >= 0, errno);
	if (pid == 0)
		_exit(mu_left());
	/* 号最大的几个，自己开自己关：第一个关高号 fd 的就是这个进程 */
	for (i = 0; i < 8; i++)
		if ((more[i] = heap_alloc(MU_SIZE)) < 0)
			bad = -more[i];
	STAGE(6, !bad, bad);
	for (i = 7; i >= 0; i--)
		bad |= close(more[i]);
	STAGE(7, !bad, errno);
	for (i = 0, r = 0; i < MU_SEND && !r; i += MU_BATCH)
		r = send_fds(sock, mu_buf + i, MU_BATCH);
	if (!r)
		r = send_fds(sock, mu_fence, MU_FENCES);
	STAGE(8, r == 0, -r);
	/* 自己传给自己、两头都关掉的 socket：里面的 fd 由内核的回收线程关 */
	STAGE(9, socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair) == 0, errno);
	all[0] = pair[0];
	all[1] = pair[1];
	memcpy(all + 2, mu_buf + MU_SEND, MU_GC * sizeof(int));
	r = send_fds(pair[0], all, 2 + MU_GC);
	bad = close(pair[0]) | close(pair[1]);
	STAGE(10, r == 0 && !bad, r ? -r : errno);
	STAGE(11, mu_wait(&mu->dropped, 10000), ETIMEDOUT);
	for (i = 0; i < MU_BUFS; i++)
		bad |= close(mu_buf[i]);
	for (i = 0; i < MU_FENCES; i++)
		bad |= close(mu_fence[i]);
	STAGE(12, !bad, errno);
	mu_set(&mu->closed);
	mu_stop = 1;
	for (i = 0; i < MU_THREADS; i++)
		bad |= pthread_join(t[i], NULL);
	STAGE(13, !bad && !mu_bad, mu_bad);
	r = ctx_del(mu_dev, mu_ctx); /* taker 手里的 fence 这时要响 */
	STAGE(14, r == 0, -r);
	mu_set(&mu->over);
	while ((w = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
		;
	mu->left_st = st;
	STAGE(15, w == pid && st == 0, 0);
	STAGE(16, close(mu_dev) == 0, errno);
	return 0;
}

/* 另一个进程：收下来，等别人都放手，看缓冲还在、fence 在上下文没了以后会响，再关：每个都是最后一个引用 */
static int mu_taker(int sock)
{
	const int role = MU_TAKER;
	int fd[MU_SEND + MU_FENCES], n = 0, i, r = 0, bad = 0;
	while (n < MU_SEND + MU_FENCES && r >= 0) {
		r = recv_fds(sock, fd + n, MU_SEND + MU_FENCES - n);
		if (r > 0)
			n += r;
		else if (r == 0)
			r = -EPROTO;
	}
	STAGE(1, r > 0 && n == MU_SEND + MU_FENCES, -r);
	STAGE(2, mu_wait(&mu->closed, 15000), ETIMEDOUT);
	for (i = 0; i < MU_SEND; i++)
		bad += lseek(fd[i], 0, SEEK_END) != (off_t)MU_SIZE;
	STAGE(3, !bad, bad);
	STAGE(4, mu_wait(&mu->over, 10000), ETIMEDOUT);
	for (i = 0; i < MU_FENCES; i++)
		bad += fence_wait(fd[MU_SEND + i], 2000) != 1;
	STAGE(5, !bad, bad);
	for (i = 0; i < n; i++)
		bad |= close(fd[i]);
	STAGE(6, !bad, errno);
	mu_set(&mu->taken);
	return 0;
}

/* 等着被杀的：fence 没到、缓冲开着、映射着，两条线程睡在 GPU 上，四条在忙 */
static int mu_victim(void)
{
	const int role = MU_MAKER;
	pthread_t t[MU_THREADS + 2];
	void *m;
	if (mu_start(role, t))
		return 1;
	m = mmap(NULL, MU_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, mu_buf[0], 0);
	STAGE(5, m != MAP_FAILED, errno);
	fill(m, MU_SIZE, 3);
	if (mu_pending) {
		int r = pthread_create(&t[MU_THREADS], NULL, mu_poller, NULL);
		if (!r)
			r = pthread_create(&t[MU_THREADS + 1], NULL, mu_waiter, NULL);
		STAGE(6, r == 0, r);
	}
	nap_ms(20);
	mu->stage[role] = 7;
	mu_set(&mu->ready);
	for (;;)
		pause();
}
#undef STAGE

/* 子进程的结局写成一个数：退出码，或者 -信号 */
static int how(int st)
{
	return st == -1 ? 999 : WIFEXITED(st) ? WEXITSTATUS(st) : WIFSIGNALED(st) ? -WTERMSIG(st) : 998;
}

static pid_t mu_fork(int (*fn)(int), int arg, int other)
{
	pid_t pid = fork();
	if (pid == 0) {
		alarm(40);
		close(other);
		_exit(fn(arg));
	}
	return pid;
}

static int mu_shared(void)
{
	if (!mu) {
		void *m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
		if (m == MAP_FAILED)
			return 0;
		mu = m;
	}
	memset(mu, 0, sizeof(*mu));
	mu->left_st = -1;
	return 1;
}

static void st_multi_share(void)
{
	struct pt b, p;
	int sv[2], st[2] = {-1, -1}, i, ok;
	pid_t pid[2];
	if (!mu_shared() || socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) != 0) {
		line("multi.share", "FAIL", "reason=setup errno=%s", ename(errno));
		return;
	}
	if (read_pt(&b) != 0) {
		line("multi.share", "FAIL", "reason=no_proc");
		return;
	}
	pid[1] = mu_fork(mu_taker, sv[1], sv[0]);
	pid[0] = mu_fork(mu_maker, sv[0], sv[1]);
	close(sv[0]);
	close(sv[1]);
	for (i = 0; i < 2; i++)
		while (pid[i] > 0 && waitpid(pid[i], &st[i], 0) < 0 && errno == EINTR)
			;
	ok = settled_to(&b, &p, 1);
	if (ok < 0) {
		line("multi.share", "FAIL", "reason=no_proc");
		return;
	}
	line("multi.share", ok && !st[0] && !st[1] && !mu->left_st ? "PASS" : "FAIL",
	     "maker=%d taker=%d left=%d stage=%d:%d:%d errno=%s:%s:%s churns=%u dmabufs=%llu fences=%llu used=%llu host_fd_max=%llu", how(st[0]), how(st[1]),
	     how(mu->left_st), mu->stage[0], mu->stage[1], mu->stage[2], ename(mu->err[0]), ename(mu->err[1]), ename(mu->err[2]), mu->churns,
	     p.c[C_DMABUFS], p.c[C_FENCES], p.c[C_USED], p.c[C_FDMAX]);
}

static int mu_victim_main(int unused)
{
	(void)unused;
	return mu_victim();
}

static void st_multi_kill(void)
{
	struct pt b, p;
	int i, st = 0, ok = 0, ready = 0;
	unsigned churns = 0;
	if (read_pt(&b) != 0) {
		line("multi.kill", "FAIL", "reason=no_proc");
		return;
	}
	for (i = 0; i < MU_ROUNDS; i++) {
		pid_t pid;
		if (!mu_shared()) {
			line("multi.kill", "FAIL", "reason=setup errno=%s", ename(errno));
			return;
		}
		st = -1;
		pid = mu_fork(mu_victim_main, 0, -1);
		if (pid < 0)
			break;
		ready = mu_wait(&mu->ready, 15000);
		nap_ms((unsigned)(3 * i)); /* 每轮杀在不同的时候 */
		kill(pid, SIGKILL);
		while (waitpid(pid, &st, 0) < 0 && errno == EINTR)
			;
		churns += mu->churns;
		ok = settled_to(&b, &p, 1);
		if (ok <= 0 || !ready || how(st) != -SIGKILL)
			break;
	}
	if (ok < 0) {
		line("multi.kill", "FAIL", "reason=no_proc");
		return;
	}
	if (i == 0 && st == -1) {
		line("multi.kill", "FAIL", "reason=fork");
		return;
	}
	line("multi.kill", i == MU_ROUNDS ? "PASS" : "FAIL",
	     "rounds=%d ready=%d end=%d stage=%d errno=%s churns=%u dmabufs=%llu fences=%llu objs=%llu used=%llu", i, ready, how(st), mu->stage[0],
	     ename(mu->err[0]), churns, p.c[C_DMABUFS], p.c[C_FENCES], p.c[C_OBJS], p.c[C_USED]);
}

/* 都关掉以后，内存、dma-buf、fence、对象的账都要回到开始时 */
static void st_mem_reconcile(void)
{
	struct pt p;
	int ok = settled(&p, 1);
	if (ok < 0) {
		line("mem.reconcile", "FAIL", "reason=no_proc");
		return;
	}
	line("mem.reconcile", ok ? "PASS" : "FAIL", "used=%llu objs=%llu dmabufs=%llu fences=%llu base=%llu", p.c[C_USED], p.c[C_OBJS],
	     p.c[C_DMABUFS], p.c[C_FENCES], s.base.c[C_USED]);
}

static void st_close(void)
{
	if (close(s.fd) == 0)
		line0("close", "PASS");
	else
		line("close", "FAIL", "errno=%s", ename(errno));
	s.fd = -1;
}

static void st_reconcile(void)
{
	struct pt p;
	int i, rc = -1;
	for (i = 0; i < 5; i++) {
		struct timespec ts = {0, 10 * 1000 * 1000};
		rc = read_pt(&p);
		if (rc != 0)
			break;
		if (p.c[C_HOSTFDS] == 0 && p.c[C_HOSTMAPS] == 0 && p.c[C_OPENS] == p.c[C_RELEASES] && p.c[C_LIVE] == 0)
			break;
		nanosleep(&ts, NULL); /* 等 fput 完成 */
	}
	if (rc != 0) {
		line("proc.reconcile", "FAIL", "reason=no_proc");
		return;
	}
	line("proc.reconcile",
	     p.c[C_HOSTFDS] == 0 && p.c[C_HOSTMAPS] == 0 && p.c[C_OPENS] == p.c[C_RELEASES] && p.c[C_LIVE] == 0 ? "PASS" : "FAIL",
	     "opens=%llu releases=%llu hostfds=%llu hostmaps=%llu efault_pre=%llu efault_post=%llu", p.c[C_OPENS], p.c[C_RELEASES], p.c[C_HOSTFDS],
	     p.c[C_HOSTMAPS], p.c[C_EFAULT_PRE], p.c[C_EFAULT_POST]);
}

static void st_acl_fork(void)
{
	struct pt b, a;
	int fd, st = 0;
	pid_t pid, r;
	if (read_pt(&b) != 0) {
		line("acl.fork", "FAIL", "reason=no_proc");
		return;
	}
	fd = open(dev_path(), O_RDWR | O_CLOEXEC);
	if (fd < 0) {
		line("acl.fork", "FAIL", "reason=open errno=%s", ename(errno));
		return;
	}
	pid = fork();
	if (pid < 0) {
		line("acl.fork", "FAIL", "reason=fork errno=%s", ename(errno));
		close(fd);
		return;
	}
	if (pid == 0) {
		/* 子进程：继承来的 fd 的 ioctl / mmap 都应该是 EACCES（宿主 pid 不是 open 时记下的那个）；不打印 G2 行 */
		struct kgsl_devinfo di;
		struct kgsl_device_getproperty gp;
		int e1, e2;
		void *m;
		memset(&gp, 0, sizeof(gp));
		gp.type = KGSL_PROP_DEVICE_INFO;
		gp.value = &di;
		gp.sizebytes = sizeof(di);
		e1 = ioctl(fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &gp) == 0 ? 0 : errno;
		m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
		e2 = m == MAP_FAILED ? errno : 0;
		if (m != MAP_FAILED)
			munmap(m, 4096);
		_exit(e1 == EACCES && e2 == EACCES ? 0 : 1);
	}
	while ((r = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
		;
	close(fd);
	/* 子进程退出 + 父进程 close 之后，这次 open 的宿主 fd 必须全还了：再对一次账（这条路径正是共用 fd 表的风险所在） */
	{
		int i, rc = -1;
		for (i = 0; i < 5; i++) {
			struct timespec ts = {0, 10 * 1000 * 1000};
			rc = read_pt(&a);
			if (rc != 0 || (a.c[C_HOSTFDS] == 0 && a.c[C_HOSTMAPS] == 0 && a.c[C_OPENS] == a.c[C_RELEASES] && a.c[C_LIVE] == 0))
				break;
			nanosleep(&ts, NULL);
		}
		if (rc != 0) {
			line("acl.fork", "FAIL", "reason=no_proc");
			return;
		}
	}
	if (r == pid && WIFEXITED(st) && WEXITSTATUS(st) == 0 && a.c[C_ACL] > b.c[C_ACL] && a.c[C_HOSTFDS] == 0 && a.c[C_HOSTMAPS] == 0 &&
	    a.c[C_OPENS] == a.c[C_RELEASES] && a.c[C_LIVE] == 0)
		line("acl.fork", "PASS", "errno=EACCES acl_denied=%llu hostfds=%llu live=%llu", a.c[C_ACL], a.c[C_HOSTFDS], a.c[C_LIVE]);
	else
		line("acl.fork", "FAIL", "child=%s%d acl_denied_before=%llu acl_denied=%llu hostfds=%llu hostmaps=%llu opens=%llu releases=%llu",
		     r == pid && WIFEXITED(st) ? "exit" : "sig", r == pid ? (WIFEXITED(st) ? WEXITSTATUS(st) : WTERMSIG(st)) : -1, b.c[C_ACL],
		     a.c[C_ACL], a.c[C_HOSTFDS], a.c[C_HOSTMAPS], a.c[C_OPENS], a.c[C_RELEASES]);
}

/* 读 /proc/kgslpt-test，把以 "G2 k." 开头的行原样转出；读不到 = 一行 SKIP */
static void st_kernel_lines(void)
{
	char *p, *nl;
	int seen_done = 0, bad = 0;
	if (slurp(PROC_TEST) < 0) {
		line("k.done", "SKIP", "reason=no_proc");
		return;
	}
	for (p = pbuf; *p; p = nl ? nl + 1 : p + strlen(p)) {
		size_t len;
		nl = strchr(p, '\n');
		len = nl ? (size_t)(nl - p) : strlen(p);
		if (len > 0 && p[len - 1] == '\r')
			len--;
		if (len >= 5 && !strncmp(p, "G2 k.", 5)) {
			if (raw_line(p, len) != 0)
				bad++;
			else if (len >= 10 && !strncmp(p, "G2 k.done ", 10))
				seen_done = 1;
		}
		if (!nl)
			break;
	}
	if (bad)
		line("k.format", "FAIL", "bad_lines=%d", bad);
	if (!seen_done)
		line("k.done", "FAIL", "reason=missing");
}

/* ------------------------------------------------------------------ */
/* --format-test                                                         */
/* ------------------------------------------------------------------ */
struct sample {
	const char *name;
	const char *kv; /* PASS 样例的键值；FAIL 一律 "reason=sample" */
};

static const struct sample SAMPLES[] = {
	{"begin", "ver=1 pid=37 uid=0 page=4096 cohost=1"},
	{"open", "fd=3"},
	{"getprop.devinfo", "size=40 chip_id=0x1234 gpu_id=999 gmem_kb=3072 device_id=0"},
	{"getprop.model", "size=32 model=AdrenoTEST"},
	{"getprop.repeat", "same=1 guard=1"},
	{"ctx", "id=1 destroy=ok"},
	{"mem.alloc", "id=2 size=4096 mmapsize=4096 flags=0x1c000000"},
	{"mem.mmap", "addr=0x2000000000 in_window=1 hint=1"},
	{"mem.identity", "gpuaddr=0x2000000000 addr=0x2000000000 same=1"},
	{"mem.rw", "n=4096"},
	{"mem.getinfo", "gpuaddr=0x2000000000 size=4096 same=1"},
	{"mem.munmap", NULL},
	{"mem.remap", "errno=EBUSY"},
	{"mem.free", NULL},
	{"neg.unknown", "errno=ENOTTY counter=1"},
	{"neg.mismatch", "errno=ENOTTY guard=1 counter=1"},
	{"neg.e2big", "errno=E2BIG"},
	{"neg.sizebytes", "errno=EINVAL"},
	{"neg.badptr", "errno=EFAULT efault_pre=1"},
	{"neg.tagged", "rc=-14 tag=efault"},
	{"perf.loop", "n=1000 total_us=6.8 host_p50_us=2.5 ovh_p50_us=3.0 ovh_p99_us=7.5 fwd_us=4.3 review=0"},
	{"heap.alloc", "size=65536"},
	{"heap.mmap", "addr=0x1000000000 in_window=1 rw=1 sync=none sync_end=none"},
	{"heap.import", "id=3 gpuaddr=0x500000000 size=65536 kept=1 used=65536 base=0"},
	{"heap.free", "free=none munmap=none used=0 dmabufs=0"},
	{"fence.export", "poll=1 status=1 wait=none"},
	{"fence.merge", "poll=1 status=1"},
	{"fence.future", "fence=EINVAL wait=EINVAL ms=0.3"},
	{"fence.pending", "poll=0 status=0 wait=ETIMEDOUT ms=41.2 destroy=none after=1"},
	{"quota", "ctx=16 errno=ENOMEM opens=16 errno2=EMFILE bad=0"},
	{"map.flush", "exit=0 stage=13 errno=none rounds=900 forks=25 prots=1200 sigbus=0"},
	{"multi.share", "maker=0 taker=0 left=0 stage=16:6:2 errno=none:none:none churns=200 dmabufs=0 fences=0 used=0 host_fd_max=231"},
	{"multi.kill", "rounds=3 ready=1 end=-9 stage=7 errno=none churns=90 dmabufs=0 fences=0 objs=0 used=0"},
	{"close", NULL},
	{"proc.reconcile", "opens=17 releases=17 hostfds=0 hostmaps=0 efault_pre=1 efault_post=0"},
	{"mem.reconcile", "used=0 objs=0 dmabufs=0 fences=0 base=0"},
	{"acl.fork", "errno=EACCES acl_denied=2 hostfds=0 live=0"},
	{"k.gate", "borrower=1 cohost=1"},
	{"k.rules", "rules=19"},
	{"k.unknown", NULL},
	{"k.mismatch", NULL},
	{"k.e2big", NULL},
	{"k.getprop", NULL},
	{"k.efault", NULL},
	{"k.rollback", NULL},
	{"k.import", NULL},
	{"k.submit", NULL},
	{"k.fence", NULL},
	{"k.hist", NULL},
	{"k.timing", "ns_per_call=180 distinct=900"},
	{"k.done", "pass=13 fail=0"},
};

static void done_line(void)
{
	char buf[96];
	int n = snprintf(buf, sizeof(buf), "G2 done pass=%d fail=%d skip=%d", g_pass, g_fail, g_skip);
	if (n > 0)
		emit_buf(buf, (size_t)n);
}

static int format_test(void)
{
	size_t i;
	for (i = 0; i < sizeof(SAMPLES) / sizeof(SAMPLES[0]); i++) {
		if (SAMPLES[i].kv)
			line(SAMPLES[i].name, "PASS", "%s", SAMPLES[i].kv);
		else
			line0(SAMPLES[i].name, "PASS");
		line(SAMPLES[i].name, "FAIL", "reason=sample errno=ENOENT");
	}
	line("open", "SKIP", "reason=not_cohost");
	line("getprop.devinfo", "SKIP", "reason=no_open");
	/* 超长 / 脏字符的值：清洗后仍合格（每行 <= 200 字节、只含可见 ASCII） */
	line("begin", "PASS", "v=%s", "a\x01\x7f\xc3\xa9 b\tc"
	     "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
	     "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx");
	done_line();
	return 0;
}

/* ------------------------------------------------------------------ */
/* main                                                                  */
/* ------------------------------------------------------------------ */
/* open 没过：其余步骤（含 k.*）全部 SKIP，直接 done */
static void skip_range(const char *const *names, int from, int to, const char *reason)
{
	int i;
	for (i = from; i < to; i++)
		line(names[i], "SKIP", "reason=%s", reason);
}

static int step_idx(const char *name)
{
	int i;
	for (i = 0; i < N_AFTER_OPEN; i++)
		if (!strcmp(STEPS_AFTER_OPEN[i], name))
			return i;
	return 0;
}

int main(int argc, char **argv)
{
	int enodev = 0;
	if (argc > 1 && !strcmp(argv[1], "--format-test"))
		return format_test();
	alarm(120); /* 兜底：默认 SIGALRM 杀掉，没有 done 行 = 摘要「不完整」 */
	s.fd = s.buf = -1;
	st_begin();
	if (!st_open(&enodev)) {
		skip_range(STEPS_AFTER_OPEN, 0, N_AFTER_OPEN, "no_open");
		line("k.done", "SKIP", "reason=no_open");
		done_line();
		return g_fail > 0 ? 1 : 3;
	}
	st_getprop_devinfo();
	st_getprop_model();
	st_getprop_repeat();
	st_ctx();
	st_mem_alloc();
	if (s.have_obj) {
		st_mem_mmap();
		if (s.map_ok) {
			st_mem_identity();
			st_mem_rw();
			st_mem_getinfo();
			st_mem_munmap();
			st_mem_remap();
		} else {
			skip_range(STEPS_AFTER_OPEN, step_idx("mem.identity"), step_idx("mem.free"), "no_map");
		}
		st_mem_free();
	} else {
		skip_range(STEPS_AFTER_OPEN, step_idx("mem.mmap"), step_idx("neg.unknown"), "no_alloc");
	}
	st_neg_unknown();
	st_neg_mismatch();
	st_neg_e2big();
	st_neg_sizebytes();
	st_neg_badptr();
	st_neg_tagged();
	st_perf_loop();
	st_heap_alloc();
	if (s.buf >= 0)
		st_heap_mmap();
	else
		skip_range(STEPS_AFTER_OPEN, step_idx("heap.mmap"), step_idx("heap.import"), "no_buf");
	if (s.bmap)
		st_heap_import();
	else
		skip_range(STEPS_AFTER_OPEN, step_idx("heap.import"), step_idx("heap.free"), "no_map");
	if (s.buf >= 0) { /* 前面有哪步没过：别让它把后面的对账也带坏 */
		close(s.buf);
		s.buf = -1;
	}
	if (s.bid)
		st_heap_free();
	else
		skip_range(STEPS_AFTER_OPEN, step_idx("heap.free"), step_idx("fence.export"), "no_obj");
	if (s.bmap)
		munmap(s.bmap, HEAP_SIZE);
	st_fence_export();
	st_fence_merge();
	st_fence_future();
	st_fence_pending();
	st_quota();
	st_map_flush();
	if (s.heap_ok) {
		st_multi_share();
		st_multi_kill();
	} else {
		skip_range(STEPS_AFTER_OPEN, step_idx("multi.share"), step_idx("close"), "no_heap");
	}
	st_close();
	st_reconcile();
	st_mem_reconcile();
	st_acl_fork(); /* 放最后（fork 子进程）：前面所有结果都已经打印 */
	st_kernel_lines();
	done_line();
	return g_fail > 0 ? 1 : 0;
}
