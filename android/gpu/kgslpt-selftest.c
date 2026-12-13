// kgslpt-selftest：GPU（kgsl）直通 G2「内核转发最小闭环」的客户机端自检程序。
//
// 它跑在虚拟安卓的客户机里（vinit 在内核命令行有 vm.gpu.selftest=1|only 时起它），经客户机内核驱动 kgslpt 的
// /dev/kgsl-3d0 把 open / ioctl / mmap / release 转给宿主真的 /dev/kgsl-3d0（只在同址模式下通；设计见
// android/docs/gpu-passthrough.md §13.1，步骤清单与输出格式的契约见同文档 §13.2）。
// 只做：读 GPU 属性、建一个 GL 上下文再销毁、申请一块 4 KB 内存映射读写再释放、几个故意发错的 ioctl、1000 次 GETPROPERTY 计时。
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
// 单线程（acl.fork 的子进程除外，子进程不打印 G2 行），静态缓冲，无 VLA、无递归。

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <kgsl_uapi_min.h>

/* 云端自检（-DKS_HOST）可以用环境变量把设备和两个 /proc 文件换成别的路径；手机上的构建没有这些 */
#ifdef KS_HOST
static const char *env_or(const char *name, const char *dflt)
{
	const char *e = getenv(name);
	return e && *e ? e : dflt;
}
#define dev_path() env_or("KS_DEV", "/dev/kgsl-3d0")
#define PROC_STAT env_or("KS_PROC_STAT", "/proc/kgslpt")
#define PROC_TEST env_or("KS_PROC_TEST", "/proc/kgslpt-test")
#else
#define dev_path() "/dev/kgsl-3d0"
#define PROC_STAT "/proc/kgslpt"
#define PROC_TEST "/proc/kgslpt-test"
#endif
#define LINE_MAX_BYTES 200 /* 含换行 */
#define GUARD 0xA5u
#define SVM_BASE 0x1000000000ULL
#define SVM_END 0x4000000000ULL
#define MEM_HINT 0x2000000000ULL

/* 契约里「未知」的两个 cmd（G0B 追踪见到、转发层没规则）和一个 5000 字节的超大 cmd */
#define CMD_PERFCOUNTER_GET 0xc0140938u
#define CMD_GETPROP_NOIN 0x80180902u /* GETPROPERTY 去掉 IOC_IN：(type,nr) 命中但 cmd 不全等 */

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
       C_ACL, NCTR };

struct pt {
	int gate_ok;
	int gate_disabled; /* state gate=disabled：内核没带 kgslpt=1 */
	int has_cmd; /* 有 cmd GETPROPERTY 行 */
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
		} else if (!strncmp(s, "calls ", 6)) {
			set_u64(s, "unknown", &p->c[C_UNKNOWN]);
			set_u64(s, "mismatch", &p->c[C_MISMATCH]);
			set_u64(s, "e2big", &p->c[C_E2BIG]);
			set_u64(s, "einval", &p->c[C_EINVAL]);
			set_u64(s, "efault_pre", &p->c[C_EFAULT_PRE]);
			set_u64(s, "efault_post", &p->c[C_EFAULT_POST]);
			set_u64(s, "acl_denied", &p->c[C_ACL]);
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

/* ------------------------------------------------------------------ */
/* 步骤名表（顺序 = 输出顺序）                                             */
/* ------------------------------------------------------------------ */
/* open 之后、k.* 之前的步骤；open 没过时全部输出 SKIP reason=no_open */
static const char *const STEPS_AFTER_OPEN[] = {
	"getprop.devinfo", "getprop.model", "getprop.repeat", "ctx", "mem.alloc", "mem.mmap", "mem.identity", "mem.rw",
	"mem.getinfo", "mem.munmap", "mem.remap", "mem.free", "neg.unknown", "neg.mismatch", "neg.e2big", "neg.sizebytes",
	"neg.badptr", "neg.tagged", "perf.loop", "close", "proc.reconcile", "acl.fork",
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
};

static struct S s;

static void st_begin(void)
{
	struct pt p;
	int cohost = read_pt(&p) == 0 && p.gate_ok;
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
	r = ioctl(s.fd, CMD_PERFCOUNTER_GET, buf);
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
	{"close", NULL},
	{"proc.reconcile", "opens=1 releases=1 hostfds=0 hostmaps=0 efault_pre=1 efault_post=0"},
	{"acl.fork", "errno=EACCES acl_denied=2 hostfds=0 live=0"},
	{"k.gate", "borrower=1 cohost=1"},
	{"k.rules", "rules=7"},
	{"k.unknown", NULL},
	{"k.mismatch", NULL},
	{"k.e2big", NULL},
	{"k.getprop", NULL},
	{"k.efault", NULL},
	{"k.rollback", NULL},
	{"k.hist", NULL},
	{"k.timing", "ns_per_call=180 distinct=900"},
	{"k.done", "pass=10 fail=0"},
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
	s.fd = -1;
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
	st_close();
	st_reconcile();
	st_acl_fork(); /* 放最后（fork 子进程）：前面所有结果都已经打印 */
	st_kernel_lines();
	done_line();
	return g_fail > 0 ? 1 : 0;
}
