/*
 * kgslprobe.c - GPU 直通 G0A 探路：子进程探针（可执行文件，装成 libkgslprobe.so）。
 *
 * 干什么：和 UML 内核 / 借用进程同一个 uid、同一个 SELinux 域、同一个 seccomp 过滤器，
 * 所以它在手机上测出来的「kgsl 能不能用 / 厂商库读不读得到」= 将来 UML 能做到的。
 * 详见 android/docs/gpu-passthrough.md 第 14 节（行格式契约在 14.7）。
 *
 * 用法：libkgslprobe.so [maps文件路径|-] [总预算毫秒，默认 25000，上限 40000]
 * 输出（stdout，纯 ASCII，<=16 KiB、<=260 行、单行 <=200 字节，超限丢弃并报 truncated）：
 *     G0 <PASS|FAIL|INFO|SKIP> <id> [key=value ...]
 *     G0 done checks=<n> pass=<p> fail=<f> skip=<s>
 *
 * 安全（G0A 的硬性要求，不是建议）：
 *   - kgsl 的写类操作总共只有：一次 4 KB GPUMEM_ALLOC_ID（+mmap/munmap/FREE_ID）、
 *     一次 GL 类型 DRAWCTXT_CREATE（+DESTROY）。其余全是只读 GETPROPERTY，和对「必然被处理函数
 *     拒绝」的参数发的放行探测（kgsl.xperm）。
 *   - 不发 GPU_COMMAND / GPU_AUX_COMMAND / SUBMIT_COMMANDS / SETPROPERTY / TIMESTAMP_EVENT /
 *     SYNCSOURCE_CREATE / PERFCOUNTER_GET / GPUOBJ_ALLOC / sparse / bind（见 kgsl_uapi_min.h 的
 *     KP_FORBIDDEN_NRS；kp_ioctl() 发之前强制检查，命中就输出 "G0 FAIL guard" 并 _exit(98)）。
 *   - 每项检查在自己 fork 出来的子进程里跑，崩溃 / 挂起 / SIGSYS（seccomp）都只丢这一项。
 *   - 隐私：不取 nodename / uname.version / 序列号，SELinux 上下文去掉类别后缀，库只给文件名、
 *     大小和前 64 KiB 的 FNV 值，不复制任何厂商文件内容。
 *
 * 编译：NDK clang  aarch64-linux-android23-clang -O2 -fPIE -pie -s -o libkgslprobe.so kgslprobe.c
 *       host gcc    gcc -std=c11 -DKP_SELFTEST ... （只做云端自检：故障注入 + ELF 解析）
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <sys/system_properties.h>
#endif

#ifdef KP_SELFTEST
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#endif

#include "kgsl_uapi_min.h"

#ifdef MAP_FIXED_NOREPLACE
#define KP_MAP_FIXED_NOREPLACE MAP_FIXED_NOREPLACE
#else
#define KP_MAP_FIXED_NOREPLACE 0x100000
#endif

#define KP_MAX_BYTES 16384
#define KP_MAX_LINES 260
#define KP_MAX_LINE  200
#define KP_DEFAULT_BUDGET_MS 25000
#define KP_MAX_BUDGET_MS     40000

/* ------------------------------------------------------------------ */
/* 小格式化器：自己实现，只用于子进程里（不依赖 stdio / malloc，信号处理函数里也能用）        */
/* 支持 %s %c %d %u %x %o %%，修饰 0、宽度、l / ll / z                                    */
/* ------------------------------------------------------------------ */
static size_t kp_vfmt(char *b, size_t cap, const char *f, va_list ap)
{
	size_t n = 0;
	if (cap == 0)
		return 0;
#define PUT(c) do { if (n + 1 < cap) b[n++] = (char)(c); } while (0)
	for (; *f; f++) {
		int zero = 0, width = 0, lng = 0;
		char tmp[32];
		int tl = 0, neg = 0;
		unsigned long long u = 0;
		if (*f != '%') {
			PUT(*f);
			continue;
		}
		f++;
		if (*f == '0') {
			zero = 1;
			f++;
		}
		while (*f >= '0' && *f <= '9') {
			width = width * 10 + (*f - '0');
			f++;
		}
		while (*f == 'l' || *f == 'z') {
			lng++;
			f++;
		}
		switch (*f) {
		case 'd': {
			long long v = lng ? va_arg(ap, long long) : (long long)va_arg(ap, int);
			if (v < 0) {
				neg = 1;
				u = (unsigned long long)(-(v + 1)) + 1ULL;
			} else {
				u = (unsigned long long)v;
			}
			goto num10;
		}
		case 'u':
			u = lng ? va_arg(ap, unsigned long long) : (unsigned long long)va_arg(ap, unsigned int);
		num10:
			do {
				tmp[tl++] = (char)('0' + (u % 10));
				u /= 10;
			} while (u && tl < 30);
			goto emit_num;
		case 'x':
		case 'o': {
			unsigned base = (*f == 'x') ? 16 : 8;
			u = lng ? va_arg(ap, unsigned long long) : (unsigned long long)va_arg(ap, unsigned int);
			do {
				tmp[tl++] = "0123456789abcdef"[u % base];
				u /= base;
			} while (u && tl < 30);
			goto emit_num;
		}
		emit_num: {
			int total = tl + neg;
			if (neg && zero) {
				PUT('-');
				neg = 0;
			}
			while (total < width) {
				PUT(zero ? '0' : ' ');
				total++;
			}
			if (neg)
				PUT('-');
			while (tl)
				PUT(tmp[--tl]);
			break;
		}
		case 's': {
			const char *s = va_arg(ap, const char *);
			if (!s)
				s = "(null)";
			while (*s)
				PUT(*s++);
			break;
		}
		case 'c':
			PUT(va_arg(ap, int));
			break;
		case '%':
			PUT('%');
			break;
		case 0:
			f--;
			break;
		default:
			PUT('?');
			break;
		}
	}
#undef PUT
	b[n] = 0;
	return n;
}

static size_t kp_fmt(char *b, size_t cap, const char *f, ...)
{
	va_list ap;
	size_t n;
	va_start(ap, f);
	n = kp_vfmt(b, cap, f, ap);
	va_end(ap);
	return n;
}

static const char *kp_errname(int e)
{
	static char ring[4][16];
	static unsigned ri;
	char *b;
	switch (e) {
	case 0: return "ok";
	case EACCES: return "EACCES";
	case EPERM: return "EPERM";
	case ENOENT: return "ENOENT";
	case EINVAL: return "EINVAL";
	case EBUSY: return "EBUSY";
	case ENOTTY: return "ENOTTY";
	case EFAULT: return "EFAULT";
	case ENOMEM: return "ENOMEM";
	case ERANGE: return "ERANGE";
	case EEXIST: return "EEXIST";
	case EINTR: return "EINTR";
	case EAGAIN: return "EAGAIN";
	case ENODEV: return "ENODEV";
	case EIO: return "EIO";
	default: break;
	}
	b = ring[ri++ & 3];
	kp_fmt(b, 16, "E%d", e);
	return b;
}

/* 把字符串里的空白换成 _、不可见字符换成 . ；去掉尾部换行 */
static void kp_tok(char *s)
{
	size_t n = strlen(s);
	while (n && (s[n - 1] == '\n' || s[n - 1] == '\r' || s[n - 1] == ' ' || s[n - 1] == 0))
		s[--n] = 0;
	for (; *s; s++) {
		unsigned char c = (unsigned char)*s;
		if (c == ' ')
			*s = '_';
		else if (c < 0x21 || c > 0x7e)
			*s = '.';
	}
}

static long long kp_now_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* ------------------------------------------------------------------ */
/* 子进程侧：写一行到管道                                                                   */
/* ------------------------------------------------------------------ */
static int g_out = -1;
static const char *g_id = "?";

static void kp_write_all(int fd, const char *s, size_t n)
{
	while (n) {
		ssize_t r = write(fd, s, n);
		if (r < 0) {
			if (errno == EINTR)
				continue;
			return;
		}
		s += r;
		n -= (size_t)r;
	}
}

static void L(const char *status, const char *id, const char *fmt, ...)
{
	char b[320];
	size_t n = kp_fmt(b, sizeof(b) - 2, "G0 %s %s", status, id);
	if (fmt && *fmt) {
		va_list ap;
		b[n++] = ' ';
		va_start(ap, fmt);
		n += kp_vfmt(b + n, sizeof(b) - 2 - n, fmt, ap);
		va_end(ap);
	}
	while (n && b[n - 1] == ' ')
		n--;
	b[n++] = '\n';
	kp_write_all(g_out, b, n);
}

/* 读小文件；返回字节数，失败返回 -errno。buf 一定以 NUL 结尾 */
static int kp_readfile(const char *path, char *buf, size_t cap)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	size_t n = 0;
	if (fd < 0)
		return -errno;
	while (n + 1 < cap) {
		ssize_t r = read(fd, buf + n, cap - 1 - n);
		if (r < 0) {
			if (errno == EINTR)
				continue;
			int e = errno;
			close(fd);
			buf[n] = 0;
			return -e;
		}
		if (r == 0)
			break;
		n += (size_t)r;
	}
	close(fd);
	buf[n] = 0;
	return (int)n;
}

/* ------------------------------------------------------------------ */
/* kgsl ioctl 封装：发之前强制过禁止清单                                                    */
/* ------------------------------------------------------------------ */
static int kp_ioctl(int fd, unsigned long cmd, void *arg)
{
	if (_IOC_TYPE(cmd) == KGSL_IOC_TYPE && kp_nr_forbidden(_IOC_NR(cmd))) {
		L("FAIL", "guard", "nr=0x%02x", (unsigned)_IOC_NR(cmd));
		_exit(98);
	}
	return ioctl(fd, cmd, arg);
}

static int kp_kgsl_open(void)
{
	int fd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
	return fd < 0 ? -errno : fd;
}

/* ------------------------------------------------------------------ */
/* 1. env.page                                                          */
/* ------------------------------------------------------------------ */
static const char *kp_va_test(unsigned long long addr)
{
	void *r = mmap((void *)(uintptr_t)addr, 4096, PROT_NONE,
		       MAP_PRIVATE | MAP_ANONYMOUS | KP_MAP_FIXED_NOREPLACE, -1, 0);
	if (r == MAP_FAILED)
		return kp_errname(errno);
	/* 老内核不认 MAP_FIXED_NOREPLACE 会当成 hint：地址不对就算 hint_ignored */
	if ((uintptr_t)r != (uintptr_t)addr) {
		munmap(r, 4096);
		return "hint_ignored";
	}
	munmap(r, 4096);
	return "ok";
}

static void chk_env(void)
{
	static char st[4096], ctx[192], mm[48], mi[2048];
	struct utsname un;
	struct rlimit rl;
	int page = (int)getpagesize();
	int seccomp = -1;
	char *p, rel[96] = "?", mach[32] = "?", memt[32] = "?";
	int n;

	if (uname(&un) == 0) {
		kp_fmt(rel, sizeof(rel), "%s", un.release);   /* 只取 release / machine，不取 nodename / version */
		kp_fmt(mach, sizeof(mach), "%s", un.machine);
		kp_tok(rel);
		kp_tok(mach);
	}
	if (kp_readfile("/proc/self/status", st, sizeof(st)) > 0) {
		p = strstr(st, "Seccomp:");
		if (p)
			seccomp = atoi(p + 8);
	}
	ctx[0] = 0;
	n = kp_readfile("/proc/self/attr/current", ctx, sizeof(ctx));
	if (n <= 0)
		kp_fmt(ctx, sizeof(ctx), "%s", n < 0 ? kp_errname(-n) : "?");
	else {
		/* 去掉 :cNNN,cNNN 类别后缀（含按设备 / 应用变化的随机类别） */
		for (p = ctx; *p; p++)
			if (p[0] == ':' && p[1] == 'c' && p[2] >= '0' && p[2] <= '9') {
				*p = 0;
				break;
			}
		kp_tok(ctx);
	}
	n = kp_readfile("/proc/sys/vm/max_map_count", mm, sizeof(mm));
	if (n > 0)
		kp_tok(mm);
	else
		kp_fmt(mm, sizeof(mm), "%s", kp_errname(-n));
	if (kp_readfile("/proc/meminfo", mi, sizeof(mi)) > 0) {
		p = strstr(mi, "MemTotal:");
		if (p)
			kp_fmt(memt, sizeof(memt), "%llu", (unsigned long long)strtoull(p + 9, NULL, 10));
	}
	L(page == 4096 ? "PASS" : "FAIL", "env.page", "page=%d kernel=%s selinux=%s seccomp=%d", page, rel, ctx, seccomp);
	if (getrlimit(RLIMIT_NOFILE, &rl) != 0)
		rl.rlim_cur = rl.rlim_max = 0;
	{
		char a2[16];
		kp_fmt(a2, sizeof(a2), "%s", kp_va_test(1ULL << 38));   /* 256 GB；kp_errname 用环形缓冲，所以先拷出来 */
		L("INFO", "env.page", "arch=%s maps_max=%s nofile=%llu/%llu memtotal_kb=%s va_256g=%s va_64t=%s",
		  mach, mm, (unsigned long long)rl.rlim_cur, (unsigned long long)rl.rlim_max, memt, a2, kp_va_test(1ULL << 46));
	}
}

/* ------------------------------------------------------------------ */
/* 2. kgsl.open                                                         */
/* ------------------------------------------------------------------ */
static void chk_open(void)
{
	struct stat st;
	char sinfo[48] = "";
	int se = 0, fd;
	if (stat("/dev/kgsl-3d0", &st) == 0)
		kp_fmt(sinfo, sizeof(sinfo), "rdev=%u:%u mode=%04o", major(st.st_rdev), minor(st.st_rdev),
		       (unsigned)(st.st_mode & 07777));
	else
		se = errno;
	fd = kp_kgsl_open();
	if (fd >= 0) {
		close(fd);
		L("PASS", "kgsl.open", "%s", sinfo);
	} else {
		L("FAIL", "kgsl.open", "err=%s stat=%s %s", kp_errname(-fd), kp_errname(se), sinfo);
	}
}

/* ------------------------------------------------------------------ */
/* 3. kgsl.prop：只读 GETPROPERTY                                          */
/* ------------------------------------------------------------------ */
struct prop_def { const char *name; unsigned type; unsigned exp; };
static const struct prop_def PROPS[] = {
	{ "device_info", KGSL_PROP_DEVICE_INFO, sizeof(struct kgsl_devinfo) },
	{ "version", KGSL_PROP_VERSION, sizeof(struct kgsl_version) },
	{ "gpu_model", KGSL_PROP_GPU_MODEL, 32 },
	{ "ubwc_mode", KGSL_PROP_UBWC_MODE, 4 },
	{ "highest_bank_bit", KGSL_PROP_HIGHEST_BANK_BIT, 4 },
	{ "uche_gmem_vaddr", KGSL_PROP_UCHE_GMEM_VADDR, 8 },
	{ "device_bitness", KGSL_PROP_DEVICE_BITNESS, 4 },
	{ "vk_device_id", KGSL_PROP_VK_DEVICE_ID, 4 },
	{ "speed_bin", KGSL_PROP_SPEED_BIN, 4 },
	{ "gaming_bin", KGSL_PROP_GAMING_BIN, 4 },
	{ "secure_ctxt", KGSL_PROP_SECURE_CTXT_SUPPORT, 4 },
	{ "secure_align", KGSL_PROP_SECURE_BUFFER_ALIGNMENT, 4 },
	{ "min_access_len", KGSL_PROP_MIN_ACCESS_LENGTH, 4 },
	{ "qtimer", KGSL_PROP_DEVICE_QTIMER, 4 },
	{ "mmu_enable", KGSL_PROP_MMU_ENABLE, 4 },
};

/* 依次试 expected -> 4 -> 8 -> 16 -> 32 -> 64，第一个成功就停；返回 0 成功（*osz=成功的大小），否则 -errno（最后一次） */
static int kp_getprop(int fd, unsigned type, unsigned exp, unsigned char *buf, size_t bufcap, unsigned *osz, char *tried, size_t tcap)
{
	static const unsigned alt[] = { 4, 8, 16, 32, 64 };
	unsigned sizes[6];
	int ns = 0, i, last = 0;
	size_t tl = 0;
	sizes[ns++] = exp;
	for (i = 0; i < 5; i++)
		if (alt[i] != exp)
			sizes[ns++] = alt[i];
	tried[0] = 0;
	for (i = 0; i < ns; i++) {
		struct kgsl_device_getproperty gp;
		memset(buf, 0, bufcap);
		memset(&gp, 0, sizeof(gp));
		gp.type = type;
		gp.value = buf;
		gp.sizebytes = sizes[i];
		tl += kp_fmt(tried + tl, tcap - tl, "%s%u", i ? "," : "", sizes[i]);
		if (kp_ioctl(fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &gp) == 0) {
			*osz = sizes[i];
			return 0;
		}
		last = errno;
	}
	*osz = 0;
	return -last;
}

static void chk_prop(void)
{
	static unsigned char buf[256];
	int fd = kp_kgsl_open();
	int devinfo_e = -1, model_e = -1;
	size_t i;
	if (fd < 0) {
		L("FAIL", "kgsl.prop", "open=%s", kp_errname(-fd));
		return;
	}
	for (i = 0; i < sizeof(PROPS) / sizeof(PROPS[0]); i++) {
		char name[40], tried[40];
		unsigned sz = 0;
		int r = kp_getprop(fd, PROPS[i].type, PROPS[i].exp, buf, sizeof(buf), &sz, tried, sizeof(tried));
		kp_fmt(name, sizeof(name), "kgsl.prop.%s", PROPS[i].name);
		if (PROPS[i].type == KGSL_PROP_DEVICE_INFO)
			devinfo_e = -r;
		if (PROPS[i].type == KGSL_PROP_GPU_MODEL)
			model_e = -r;
		if (r != 0) {
			L("INFO", name, "err=%s tried=%s", kp_errname(-r), tried);
			continue;
		}
		if (PROPS[i].type == KGSL_PROP_DEVICE_INFO && sz >= sizeof(struct kgsl_devinfo)) {
			struct kgsl_devinfo di;
			memcpy(&di, buf, sizeof(di));
			L("INFO", name, "ok=1 size=%u chip_id=0x%x gpu_id=%u gmem_kb=%llu device_id=%u", sz, di.chip_id, di.gpu_id,
			  (unsigned long long)di.gmem_sizebytes / 1024ULL, di.device_id);
		} else if (PROPS[i].type == KGSL_PROP_VERSION && sz >= sizeof(struct kgsl_version)) {
			struct kgsl_version v;
			memcpy(&v, buf, sizeof(v));
			L("INFO", name, "ok=1 size=%u drv=%u.%u dev=%u.%u", sz, v.drv_major, v.drv_minor, v.dev_major, v.dev_minor);
		} else if (PROPS[i].type == KGSL_PROP_GPU_MODEL) {
			char m[40];
			size_t k = 0;
			while (k < sizeof(m) - 1 && k < sz && buf[k])
				m[k] = (char)buf[k], k++;
			m[k] = 0;
			kp_tok(m);
			L("INFO", name, "ok=1 size=%u model=%s", sz, m);
		} else if (PROPS[i].type == KGSL_PROP_UCHE_GMEM_VADDR && sz >= 8) {
			unsigned long long v;
			memcpy(&v, buf, 8);
			L("INFO", name, "ok=1 size=%u val=0x%llx", sz, v);
		} else if (sz == 4) {
			unsigned v;
			memcpy(&v, buf, 4);
			L("INFO", name, "ok=1 size=%u val=%u", sz, v);
		} else {
			char hx[40];
			unsigned k, m = sz < 16 ? sz : 16;
			for (k = 0; k < m; k++)
				kp_fmt(hx + 2 * k, sizeof(hx) - 2 * k, "%02x", (unsigned)buf[k]);
			hx[2 * m] = 0;
			L("INFO", name, "ok=1 size=%u hex=%s", sz, hx);
		}
	}
	close(fd);
	{
		char da[16], mb[16];
		kp_fmt(da, sizeof(da), "%s", kp_errname(devinfo_e));
		kp_fmt(mb, sizeof(mb), "%s", kp_errname(model_e));
		L(devinfo_e == 0 && model_e == 0 ? "PASS" : "FAIL", "kgsl.prop", "devinfo=%s model=%s", da, mb);
	}
}

/* ------------------------------------------------------------------ */
/* 4. kgsl.xperm：SELinux 对各 ioctl 的放行探测（全部用「必然被处理函数拒绝」的参数）          */
/* ------------------------------------------------------------------ */
#define BADID 0xFFFFFFFFu
struct xp_def {
	const char *name;
	unsigned long cmd;
	unsigned nf;
	unsigned off[3];
	unsigned val[3];
	int optional;
};
static const struct xp_def XP[] = {
	{ "GPUMEM_FREE_ID", IOCTL_KGSL_GPUMEM_FREE_ID, 1, { 0 }, { BADID }, 0 },
	{ "GPUOBJ_FREE", IOCTL_KGSL_GPUOBJ_FREE, 1, { 16 }, { BADID }, 0 },
	{ "GPUOBJ_INFO", IOCTL_KGSL_GPUOBJ_INFO, 1, { 40 }, { BADID }, 0 },
	{ "GPUMEM_GET_INFO", IOCTL_KGSL_GPUMEM_GET_INFO, 1, { 8 }, { BADID }, 0 },
	{ "DRAWCTXT_DESTROY", IOCTL_KGSL_DRAWCTXT_DESTROY, 1, { 0 }, { BADID }, 0 },
	{ "READTIMESTAMP_CTXTID", IOCTL_KGSL_CMDSTREAM_READTIMESTAMP_CTXTID, 1, { 0 }, { BADID }, 0 },
	{ "GPUOBJ_SYNC", IOCTL_KGSL_GPUOBJ_SYNC, 1, { 8 }, { sizeof(struct kgsl_gpuobj_sync_obj) }, 0 },
	{ "GPUMEM_SYNC_CACHE", IOCTL_KGSL_GPUMEM_SYNC_CACHE, 2, { 8, 12 }, { BADID, KGSL_GPUMEM_CACHE_CLEAN }, 0 },
	{ "PERFCOUNTER_QUERY", IOCTL_KGSL_PERFCOUNTER_QUERY, 1, { 0 }, { BADID }, 1 },
	{ "SYNCSOURCE_DESTROY", IOCTL_KGSL_SYNCSOURCE_DESTROY, 1, { 0 }, { BADID }, 0 },
	{ "TIMELINE_DESTROY", IOCTL_KGSL_TIMELINE_DESTROY, 1, { 0 }, { BADID }, 0 },
	{ "GET_FAULT_REPORT", IOCTL_KGSL_GET_FAULT_REPORT, 1, { 16 }, { BADID }, 0 },
};
#define XP_N (sizeof(XP) / sizeof(XP[0]))

static void chk_xperm(void)
{
	int fd = kp_kgsl_open();
	size_t i, k;
	char line[200];
	int perline = 0, linenr = 1;
	size_t ll = 0;
	char denied[120] = "", notty[120] = "", unexp[120] = "";
	size_t dl = 0, nl = 0, ul = 0;
	int allowed = 0, bad_denied = 0;
	if (fd < 0) {
		L("FAIL", "kgsl.xperm", "open=%s", kp_errname(-fd));
		return;
	}
	for (i = 0; i < XP_N; i++) {
		const struct xp_def *x = &XP[i];
		static unsigned char arg[96];
		int r, e;
		memset(arg, 0, sizeof(arg));
		for (k = 0; k < x->nf; k++)
			memcpy(arg + x->off[k], &x->val[k], 4);
		r = kp_ioctl(fd, x->cmd, arg);
		e = r == 0 ? 0 : errno;
		if (perline == 0) {
			ll = kp_fmt(line, sizeof(line), "kgsl.xperm.%d", linenr);
		}
		ll += kp_fmt(line + ll, sizeof(line) - ll, " %s=%s", x->name, r == 0 ? "ok" : kp_errname(e));
		if (++perline == 3) {
			L("INFO", line, NULL);
			perline = 0;
			linenr++;
		}
		if (r == 0) {
			allowed++;
			ul += kp_fmt(unexp + ul, sizeof(unexp) - ul, "%s%s", ul ? "," : "", x->name);
		} else if (e == EACCES || e == EPERM) {
			dl += kp_fmt(denied + dl, sizeof(denied) - dl, "%s%s%s", dl ? "," : "", x->name, x->optional ? "(optional)" : "");
			if (!x->optional)
				bad_denied++;
		} else if (e == ENOTTY) {
			nl += kp_fmt(notty + nl, sizeof(notty) - nl, "%s%s", nl ? "," : "", x->name);
		} else {
			allowed++;
		}
	}
	if (perline)
		L("INFO", line, NULL);
	close(fd);
	if (ul)
		L("INFO", "kgsl.xperm", "unexpected_ok=%s", unexp);
	/* 只覆盖了 destroy / query 类；真正要紧的提交 / 申请 / 同步对象创建不能用无效参数探，没测 */
	L("INFO", "kgsl.xperm", "covered=%d untested=GPU_COMMAND,GPUOBJ_ALLOC,SYNCSOURCE_CREATE,TIMESTAMP_EVENT,TIMELINE_CREATE,WAITTIMESTAMP",
	  (int)XP_N);
	L(bad_denied == 0 && ul == 0 ? "PASS" : "FAIL", "kgsl.xperm", "denied=%s notty=%s allowed=%d",
	  dl ? denied : "none", nl ? notty : "none", allowed);
}

/* ------------------------------------------------------------------ */
/* 5. kgsl.mem：唯一的一次 GPU 内存申请（4 KB）                                         */
/* ------------------------------------------------------------------ */
#define SVM_BASE 0x1000000000ULL
#define SVM_END  0x4000000000ULL
#define MEM_HINT 0x2000000000ULL

static void chk_mem(void)
{
	struct kgsl_gpumem_alloc_id a;
	struct kgsl_gpuobj_info gi;
	struct kgsl_gpumem_free_id fr;
	int fd, have_obj = 0, ret, ae = 0, me = 0, fe = 0;
	void *m = MAP_FAILED;
	unsigned long long addr = 0, gpuaddr = 0, hint = MEM_HINT;
	size_t maplen = 0;
	int rw = 0, in_window = 0, hint_honored = 0;
	/* svm_identity：-1=na（INFO 失败或 mmap 后 gpuaddr 仍为 0）、0、1。必须在 mmap 之后查：USE_CPU_MAP 的对象 mmap 前 gpuaddr=0 */
	int svm_identity = -1, info_after = 0, cpumap_kept = -1;
	unsigned long long va_addr = 0;
	const char *remap_same = "na", *remap_any = "na";
	char rs[16] = "na", ra[16] = "na";
	unsigned flags_try;

	fd = kp_kgsl_open();
	if (fd < 0) {
		L("FAIL", "kgsl.mem", "stage=open alloc=%s", kp_errname(-fd));
		return;
	}
	memset(&a, 0, sizeof(a));
	a.size = 4096;
	flags_try = (unsigned)(KGSL_MEMFLAGS_USE_CPU_MAP | ((unsigned long long)KGSL_CACHEMODE_WRITEBACK << KGSL_CACHEMODE_SHIFT) |
			       ((unsigned long long)KGSL_MEMTYPE_OBJECTANY << KGSL_MEMTYPE_SHIFT));
	a.flags = flags_try;
	ret = kp_ioctl(fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &a);
	if (ret != 0 && errno == EINVAL) {
		/* 最多再试一次（不叠加）：去掉 WRITEBACK，用默认 WRITECOMBINE */
		memset(&a, 0, sizeof(a));
		a.size = 4096;
		a.flags = (unsigned)(KGSL_MEMFLAGS_USE_CPU_MAP | ((unsigned long long)KGSL_MEMTYPE_OBJECTANY << KGSL_MEMTYPE_SHIFT));
		ret = kp_ioctl(fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &a);
	}
	if (ret != 0) {
		ae = errno;
		L("FAIL", "kgsl.mem", "stage=alloc alloc=%s", kp_errname(ae));
		close(fd);
		return;
	}
	have_obj = 1;
	maplen = a.mmapsize ? (size_t)a.mmapsize : (size_t)a.size;
	if (maplen > (1u << 20))
		maplen = 1u << 20; /* 防御：不会发生，4 KB 申请 */
	cpumap_kept = (a.flags & KGSL_MEMFLAGS_USE_CPU_MAP) ? 1 : 0;
	/* 先试 hint（不带 MAP_FIXED，内核无视也没关系） */
	m = mmap((void *)(uintptr_t)hint, maplen, PROT_READ | PROT_WRITE, MAP_SHARED, fd, (off_t)((unsigned long long)a.id << 12));
	if (m == MAP_FAILED) {
		me = errno;
	} else {
		addr = (unsigned long long)(uintptr_t)m;
		hint_honored = addr == hint;
		/* mmap 之后、munmap 之前再问一次 GPU 地址 */
		memset(&gi, 0, sizeof(gi));
		gi.id = a.id;
		if (kp_ioctl(fd, IOCTL_KGSL_GPUOBJ_INFO, &gi) == 0) {
			info_after = 1;
			gpuaddr = gi.gpuaddr;
			va_addr = gi.va_addr;
			if (gpuaddr != 0)
				svm_identity = addr == gpuaddr;
		}
		in_window = addr >= SVM_BASE && addr < SVM_END;
		{
			volatile unsigned char *p = (volatile unsigned char *)m;
			size_t i, n = maplen < 4096 ? maplen : 4096;
			int ok = 1;
			for (i = 0; i < n; i++)
				p[i] = (unsigned char)(i * 131 + 7);
			for (i = 0; i < n; i++)
				if (p[i] != (unsigned char)(i * 131 + 7)) {
					ok = 0;
					break;
				}
			rw = ok;
		}
		munmap(m, maplen);
		/* V1 手机实证：munmap 后同址 / 异址再映射，预期 EBUSY（SVM 对象 GPU 地址不可重做） */
		{
			unsigned long long want = gpuaddr ? gpuaddr : addr;
			void *m2 = mmap((void *)(uintptr_t)want, maplen, PROT_READ | PROT_WRITE,
					MAP_SHARED | KP_MAP_FIXED_NOREPLACE, fd, (off_t)((unsigned long long)a.id << 12));
			if (m2 == MAP_FAILED) {
				kp_fmt(rs, sizeof(rs), "%s", kp_errname(errno));
			} else {
				kp_fmt(rs, sizeof(rs), "%s", (unsigned long long)(uintptr_t)m2 == want ? "ok" : "moved");
				munmap(m2, maplen);
			}
			m2 = mmap(NULL, maplen, PROT_READ | PROT_WRITE, MAP_SHARED, fd, (off_t)((unsigned long long)a.id << 12));
			if (m2 == MAP_FAILED) {
				kp_fmt(ra, sizeof(ra), "%s", kp_errname(errno));
			} else {
				kp_fmt(ra, sizeof(ra), "%s", "ok");
				munmap(m2, maplen);
			}
			remap_same = rs;
			remap_any = ra;
		}
	}
	/* 无论成败都释放 */
	memset(&fr, 0, sizeof(fr));
	fr.id = a.id;
	if (have_obj && kp_ioctl(fd, IOCTL_KGSL_GPUMEM_FREE_ID, &fr) != 0)
		fe = errno;
	close(fd);

	{
		char sv[12];
		if (m != MAP_FAILED && cpumap_kept == 0)
			kp_fmt(sv, sizeof(sv), "unsupp"); /* 内核清掉了 USE_CPU_MAP：不支持 SVM */
		else if (svm_identity < 0)
			kp_fmt(sv, sizeof(sv), "na");
		else
			kp_fmt(sv, sizeof(sv), "%d", svm_identity);
		L("INFO", "kgsl.mem", "flags_out=0x%x cpumap_kept=%d gpuaddr=0x%llx va_addr=0x%llx addr=0x%llx info_after_map=%d svm_identity=%s in_window=%d hint_honored=%d",
		  a.flags, cpumap_kept, gpuaddr, va_addr, addr, info_after, sv, in_window, hint_honored);
	}
	L("INFO", "kgsl.mem", "remap_same_addr=%s remap_any=%s", remap_same, remap_any);
	if (m == MAP_FAILED)
		L("FAIL", "kgsl.mem", "stage=map alloc=ok map=%s id=%u size=%llu mmapsize=%llu free=%s", kp_errname(me), a.id,
		  (unsigned long long)a.size, (unsigned long long)a.mmapsize, kp_errname(fe));
	else if (!rw)
		L("FAIL", "kgsl.mem", "stage=rw alloc=ok map=ok rw=bad id=%u size=%llu mmapsize=%llu free=%s", a.id,
		  (unsigned long long)a.size, (unsigned long long)a.mmapsize, kp_errname(fe));
	else if (fe)
		L("FAIL", "kgsl.mem", "stage=free alloc=ok map=ok rw=ok id=%u size=%llu mmapsize=%llu free=%s", a.id,
		  (unsigned long long)a.size, (unsigned long long)a.mmapsize, kp_errname(fe));
	else
		L("PASS", "kgsl.mem", "alloc=ok map=ok rw=ok id=%u size=%llu mmapsize=%llu free=ok", a.id,
		  (unsigned long long)a.size, (unsigned long long)a.mmapsize);
}

/* ------------------------------------------------------------------ */
/* 6. kgsl.ctx：一个 GL 类型上下文，建完立刻销毁                                        */
/* ------------------------------------------------------------------ */
static void chk_ctx(void)
{
	struct kgsl_drawctxt_create c;
	struct kgsl_drawctxt_destroy d;
	int fd = kp_kgsl_open(), ret, e = 0;
	unsigned flags = KGSL_CONTEXT_TYPE_GL << KGSL_CONTEXT_TYPE_SHIFT;
	if (fd < 0) {
		L("FAIL", "kgsl.ctx", "err=%s stage=open", kp_errname(-fd));
		return;
	}
	memset(&c, 0, sizeof(c));
	c.flags = flags;
	ret = kp_ioctl(fd, IOCTL_KGSL_DRAWCTXT_CREATE, &c);
	if (ret != 0 && errno == EINVAL) {
		flags = KGSL_CONTEXT_PREAMBLE | KGSL_CONTEXT_NO_GMEM_ALLOC | (KGSL_CONTEXT_TYPE_GL << KGSL_CONTEXT_TYPE_SHIFT);
		memset(&c, 0, sizeof(c));
		c.flags = flags;
		ret = kp_ioctl(fd, IOCTL_KGSL_DRAWCTXT_CREATE, &c);
	}
	if (ret != 0) {
		e = errno;
		L("FAIL", "kgsl.ctx", "err=%s flags=0x%08x", kp_errname(e), flags);
		close(fd);
		return;
	}
	memset(&d, 0, sizeof(d));
	d.drawctxt_id = c.drawctxt_id;
	ret = kp_ioctl(fd, IOCTL_KGSL_DRAWCTXT_DESTROY, &d);
	e = ret == 0 ? 0 : errno;
	close(fd);
	L(e == 0 ? "PASS" : "FAIL", "kgsl.ctx", "flags=0x%08x ctx_id=%u destroy=%s", flags, c.drawctxt_id, kp_errname(e));
}

/* ------------------------------------------------------------------ */
/* 7. lib.*：厂商库可读性与 DT_NEEDED 闭包（只读，不复制内容）                              */
/* ------------------------------------------------------------------ */
struct kp_ehdr {
	unsigned char e_ident[16];
	uint16_t e_type, e_machine;
	uint32_t e_version;
	uint64_t e_entry, e_phoff, e_shoff;
	uint32_t e_flags;
	uint16_t e_ehsize, e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx;
};
struct kp_phdr {
	uint32_t p_type, p_flags;
	uint64_t p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align;
};
#define KP_NM 84
#define KP_MAXNEEDED 64

/*
 * 只读 ELF 头 -> 程序头 -> PT_DYNAMIC -> DT_NEEDED。所有偏移 + 长度在读之前都对文件大小检查，
 * 任何不合规的输入都返回 0 个名字，不越界、不崩。*is_elf / *machine 给调用方。
 */
static int kp_elf_needed(int fd, uint64_t fsize, char (*names)[KP_NM], int max, int *is_elf, int *machine)
{
	static unsigned char dynbuf[16384];
	struct kp_ehdr eh;
	struct kp_phdr ph[32];
	uint64_t phsz, dyn_off = 0, dyn_sz = 0, strtab = 0, strsz = 0, stroff = 0;
	uint64_t need[KP_MAXNEEDED];
	int nneed = 0, have_dyn = 0, have_strtab = 0, have_strsz = 0, i, nn = 0;
	size_t k;
	ssize_t r;

	*is_elf = 0;
	*machine = 0;
	r = pread(fd, &eh, sizeof(eh), 0);
	if (r < (ssize_t)sizeof(eh) || memcmp(eh.e_ident, "\177ELF", 4) != 0)
		return 0;
	*is_elf = 1;
	*machine = eh.e_machine;
	if (eh.e_ident[4] != 2 || eh.e_ident[5] != 1) /* 只认 64 位小端 */
		return 0;
	if (eh.e_phentsize != sizeof(struct kp_phdr) || eh.e_phnum == 0 || eh.e_phnum > 32)
		return 0;
	phsz = (uint64_t)eh.e_phnum * sizeof(struct kp_phdr);
	if (eh.e_phoff > fsize || phsz > fsize - eh.e_phoff)
		return 0;
	if (pread(fd, ph, (size_t)phsz, (off_t)eh.e_phoff) != (ssize_t)phsz)
		return 0;
	for (i = 0; i < eh.e_phnum; i++)
		if (ph[i].p_type == 2 /* PT_DYNAMIC */) {
			dyn_off = ph[i].p_offset;
			dyn_sz = ph[i].p_filesz;
			have_dyn = 1;
			break;
		}
	if (!have_dyn || dyn_sz > sizeof(dynbuf) || dyn_off > fsize || dyn_sz > fsize - dyn_off)
		return 0;
	if (dyn_sz && pread(fd, dynbuf, (size_t)dyn_sz, (off_t)dyn_off) != (ssize_t)dyn_sz)
		return 0;
	for (k = 0; k + 16 <= dyn_sz; k += 16) {
		int64_t tag;
		uint64_t val;
		memcpy(&tag, dynbuf + k, 8);
		memcpy(&val, dynbuf + k + 8, 8);
		if (tag == 0)
			break;
		if (tag == 1 && nneed < KP_MAXNEEDED)
			need[nneed++] = val;
		else if (tag == 5) {
			strtab = val;
			have_strtab = 1;
		} else if (tag == 10) {
			strsz = val;
			have_strsz = 1;
		}
	}
	if (!nneed || !have_strtab || !have_strsz || strsz == 0 || strsz > 262144)
		return 0;
	/* DT_STRTAB 是虚拟地址：用 PT_LOAD 换成文件偏移 */
	{
		int found = 0;
		for (i = 0; i < eh.e_phnum; i++)
			if (ph[i].p_type == 1 /* PT_LOAD */ && strtab >= ph[i].p_vaddr && strtab - ph[i].p_vaddr < ph[i].p_filesz &&
			    ph[i].p_offset <= fsize) {
				stroff = ph[i].p_offset + (strtab - ph[i].p_vaddr);
				found = 1;
				break;
			}
		if (!found || stroff > fsize || strsz > fsize - stroff)
			return 0;
	}
	for (i = 0; i < nneed && nn < max; i++) {
		char tmp[KP_NM];
		uint64_t want;
		size_t j, len;
		if (need[i] >= strsz)
			continue;
		want = strsz - need[i];
		if (want > KP_NM)
			want = KP_NM;
		r = pread(fd, tmp, (size_t)want, (off_t)(stroff + need[i]));
		if (r <= 0)
			continue;
		len = 0;
		while (len < (size_t)r && tmp[len])
			len++;
		if (len == (size_t)r || len == 0 || len > 80) /* 没有 NUL / 空 / 过长 */
			continue;
		for (j = 0; j < len; j++) {
			char c = tmp[j];
			if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' ||
			      c == '+' || c == '-'))
				break;
		}
		if (j != len)
			continue;
		memcpy(names[nn], tmp, len + 1);
		nn++;
	}
	return nn;
}

#define KP_MAXF 200
struct lf {
	char path[128];
	const char *name; /* path 内的 basename */
	unsigned char src; /* 0 maps 1 static 2 needed */
	unsigned char depth;
	unsigned char exist, opened, elf;
	int rd; /* errno，0 = ok */
	int exec; /* errno，-1 = 没 fd，无法测 */
	unsigned long long size, sum;
};
static struct lf g_lf[KP_MAXF];
static int g_nlf, g_dropped_files;
static const char *g_maps; /* 来自 argv[1] */

static const char *const LF_STATIC[] = {
	"/vendor/lib64/egl/libEGL_adreno.so", "/vendor/lib64/egl/libGLESv2_adreno.so", "/vendor/lib64/egl/libGLESv1_CM_adreno.so",
	"/vendor/lib64/egl/eglSubDriverAndroid.so", "/vendor/lib64/egl/libq3dtools_adreno.so", "/vendor/lib64/libgsl.so",
	"/vendor/lib64/libadreno_utils.so", "/vendor/lib64/libCB.so", "/vendor/lib64/libqdMetaData.so",
	"/vendor/lib64/libgralloc.qti.so", "/vendor/lib64/libdmabufheap.so", "/vendor/lib64/hw/vulkan.adreno.so",
	"/vendor/lib64/hw/mapper.qti.so", "/vendor/lib64/hw/gralloc.qcom.so",
};
static const char *const LF_DIRS[] = { "/vendor/lib64", "/vendor/lib64/egl", "/vendor/lib64/hw", "/odm/lib64",
				       "/system/lib64", "/system_ext/lib64" };

static const char *kp_basename(const char *p)
{
	const char *s = strrchr(p, '/');
	return s ? s + 1 : p;
}

/* 云端自检用：KP_ROOT=<目录> 把 /vendor 等映射到目录下（只在 -DKP_SELFTEST 里生效，产品里恒等） */
static const char *lf_real(const char *p, char *b, size_t cap)
{
#ifdef KP_SELFTEST
	const char *root = getenv("KP_ROOT");
	if (root && *root) {
		kp_fmt(b, cap, "%s%s", root, p);
		return b;
	}
#endif
	(void)b;
	(void)cap;
	return p;
}

static int lf_add(const char *path, int src, int depth)
{
	int i;
	size_t n = strlen(path);
	if (n == 0 || n >= sizeof(g_lf[0].path))
		return -1;
	for (i = 0; i < g_nlf; i++)
		if (strcmp(g_lf[i].path, path) == 0)
			return i;
	if (g_nlf >= KP_MAXF) {
		g_dropped_files++;
		return -1;
	}
	memset(&g_lf[g_nlf], 0, sizeof(g_lf[0]));
	memcpy(g_lf[g_nlf].path, path, n + 1);
	g_lf[g_nlf].name = kp_basename(g_lf[g_nlf].path);
	g_lf[g_nlf].src = (unsigned char)src;
	g_lf[g_nlf].depth = (unsigned char)depth;
	g_lf[g_nlf].exec = -1;
	return g_nlf++;
}

static int lf_valid_path(const char *s, size_t n)
{
	size_t i;
	if (n < 8 || n > 120)
		return 0;
	if (strncmp(s, "/vendor/", 8) && strncmp(s, "/odm/", 5) && strncmp(s, "/system_ext/", 12))
		return 0;
	for (i = 0; i < n; i++) {
		char c = s[i];
		if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' ||
		      c == '+' || c == '-' || c == '/' || c == ','))
			return 0;
	}
	return strstr(s, "..") == NULL;
}

static void lf_load_maps(const char *path, int *given)
{
	static char buf[40000];
	int n;
	char *p, *e;
	int lines = 0;
	*given = 0;
	if (!path)
		return;
	n = kp_readfile(path, buf, sizeof(buf));
	if (n <= 0)
		return;
	for (p = buf; *p && lines < 400; p = e + 1) {
		size_t len;
		e = strchr(p, '\n');
		if (!e)
			e = p + strlen(p);
		len = (size_t)(e - p);
		if (len && p[len - 1] == '\r')
			len--;
		lines++;
		if (len < sizeof(g_lf[0].path)) {
			char t[128];
			memcpy(t, p, len);
			t[len] = 0;
			if (lf_valid_path(t, len) && lf_add(t, 0, 0) >= 0)
				(*given)++;
		}
		if (!*e)
			break;
	}
}

static int lf_resolve(const char *name, char *out, size_t cap)
{
	size_t i;
	for (i = 0; i < sizeof(LF_DIRS) / sizeof(LF_DIRS[0]); i++) {
		struct stat st;
		char rb[300];
		kp_fmt(out, cap, "%s/%s", LF_DIRS[i], name);
		if (stat(lf_real(out, rb, sizeof(rb)), &st) == 0)
			return 1;
	}
	return 0;
}

static int g_sysdeps, g_unresolved, g_maxdepth;
static char g_sysnames[128][KP_NM];

static void lf_note_sys(const char *name)
{
	int i;
	for (i = 0; i < g_sysdeps && i < 128; i++)
		if (strcmp(g_sysnames[i], name) == 0)
			return;
	if (g_sysdeps < 128)
		memcpy(g_sysnames[g_sysdeps], name, strlen(name) + 1);
	g_sysdeps++;
}

/* mmap(PROT_EXEC) 会在 SELinux 拒绝时留 avc 审计行：只对核心库 + 前 20 个别的文件做，其余 exec=na */
static int g_exec_probed;
static int lf_is_core(const char *nm)
{
	return strstr(nm, "libEGL_") == nm || strstr(nm, "libGLESv2_") == nm || strstr(nm, "vulkan.") == nm || strcmp(nm, "libgsl.so") == 0 ||
	       strstr(nm, "mapper") != NULL;
}

static void lf_probe(int i)
{
	struct lf *f = &g_lf[i];
	struct stat st;
	int fd, machine = 0, is_elf = 0, nn, j;
	unsigned char chunk[4096];
	unsigned long long h = 1469598103934665603ULL;
	uint64_t done = 0;
	char needed[KP_MAXNEEDED][KP_NM];
	char rb[300];
	const char *rp = lf_real(f->path, rb, sizeof(rb));

	if (stat(rp, &st) < 0) {
		f->rd = errno;
		f->exist = (errno != ENOENT && errno != ENOTDIR);
		return;
	}
	f->exist = 1;
	f->size = (unsigned long long)st.st_size;
	fd = open(rp, O_RDONLY | O_CLOEXEC);
	if (fd < 0) {
		f->rd = errno;
		return;
	}
	f->opened = 1;
	f->rd = 0;
	nn = kp_elf_needed(fd, (uint64_t)st.st_size, needed, KP_MAXNEEDED, &is_elf, &machine);
	f->elf = is_elf && machine == 183 /* EM_AARCH64 */;
	if (lf_is_core(f->name) || g_exec_probed < 20) {
		void *m;
		if (!lf_is_core(f->name))
			g_exec_probed++;
		m = mmap(NULL, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
		if (m == MAP_FAILED)
			f->exec = errno;
		else {
			f->exec = 0;
			munmap(m, 4096);
		}
	}
	while (done < 65536) {
		ssize_t r = pread(fd, chunk, sizeof(chunk), (off_t)done);
		ssize_t k;
		if (r <= 0)
			break;
		for (k = 0; k < r; k++) {
			h ^= chunk[k];
			h *= 1099511628211ULL;
		}
		done += (uint64_t)r;
	}
	f->sum = h;
	close(fd);
	if (f->depth >= 3)
		return;
	for (j = 0; j < nn; j++) {
		char path[160];
		if (!lf_resolve(needed[j], path, sizeof(path))) {
			g_unresolved++;
			continue;
		}
		if (strncmp(path, "/vendor/", 8) == 0 || strncmp(path, "/odm/", 5) == 0) {
			int idx = lf_add(path, 2, f->depth + 1);
			if (idx >= 0 && f->depth + 1 > g_maxdepth)
				g_maxdepth = f->depth + 1;
		} else
			lf_note_sys(needed[j]);
	}
}

static int lf_find(const char *name)
{
	int i;
	for (i = 0; i < g_nlf; i++)
		if (g_lf[i].exist && strcmp(g_lf[i].name, name) == 0)
			return i;
	return -1;
}

static void lf_list_add(char *list, size_t cap, size_t *len, const char *name)
{
	size_t room = cap - *len;
	if (room < 8)
		return;
	*len += kp_fmt(list + *len, room, "%s%s", *len ? "," : "", name);
}

static void chk_lib(void)
{
	int given = 0, i, ord[KP_MAXF], n = 0, readable = 0, unreadable = 0, printed = 0, more = 0;
	unsigned long long bytes = 0, morebytes = 0;
	static const char *const CORE[] = { "libEGL_adreno.so", "libGLESv2_adreno.so", "vulkan.adreno.so", "libgsl.so" };
	char unread[120] = "", absent[120] = "", mapper[56] = "none";
	size_t ul = 0, al = 0;

	lf_load_maps(g_maps, &given);
	for (i = 0; i < (int)(sizeof(LF_STATIC) / sizeof(LF_STATIC[0])); i++)
		lf_add(LF_STATIC[i], 1, 0);
#ifdef __ANDROID__
	{ /* 按 ro.hardware.egl / ro.hardware.vulkan 的真实后缀补名字（不是 adreno 的机型也能找到） */
		static const char *const PK[] = { "ro.hardware.egl", "ro.hardware.vulkan" };
		for (i = 0; i < 2; i++) {
			char v[PROP_VALUE_MAX + 4], path[120];
			size_t k;
			int okc = 1;
			if (__system_property_get(PK[i], v) <= 0 || v[0] == 0 || strlen(v) > 24)
				continue;
			for (k = 0; v[k]; k++) {
				char c = v[k];
				if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-'))
					okc = 0;
			}
			if (!okc)
				continue;
			if (i == 0) {
				kp_fmt(path, sizeof(path), "/vendor/lib64/egl/libEGL_%s.so", v);
				lf_add(path, 1, 0);
				kp_fmt(path, sizeof(path), "/vendor/lib64/egl/libGLESv2_%s.so", v);
				lf_add(path, 1, 0);
			} else {
				kp_fmt(path, sizeof(path), "/vendor/lib64/hw/vulkan.%s.so", v);
				lf_add(path, 1, 0);
			}
		}
	}
#endif
	for (i = 0; i < g_nlf; i++) /* 闭包会在循环里往后追加 */
		lf_probe(i);

	for (i = 0; i < g_nlf; i++) {
		if (!g_lf[i].exist)
			continue;
		if (g_lf[i].opened) {
			readable++;
			bytes += g_lf[i].size;
		} else
			unreadable++;
	}

	/* lib.core：必须读得到的核心库。PASS 需要正面证据：EGL、GLES 各找到一个且读得开，再加 Vulkan 或 mapper 之一 */
	{
		int egl_ok = 0, gles_ok = 0, vk_ok = 0, mapper_ok = 0;
		for (i = 0; i < (int)(sizeof(CORE) / sizeof(CORE[0])); i++) {
			int idx = lf_find(CORE[i]);
			if (idx < 0)
				lf_list_add(absent, sizeof(absent), &al, CORE[i]);
			else if (!g_lf[idx].opened)
				lf_list_add(unread, sizeof(unread), &ul, CORE[i]);
		}
		for (i = 0; i < g_nlf; i++) {
			const char *nm = g_lf[i].name;
			if (!g_lf[i].exist)
				continue;
			if (strstr(nm, "libEGL_") == nm && g_lf[i].opened)
				egl_ok = 1;
			if (strstr(nm, "libGLESv2_") == nm && g_lf[i].opened)
				gles_ok = 1;
			if (strstr(nm, "vulkan.") == nm && g_lf[i].opened)
				vk_ok = 1;
			if (strstr(nm, "mapper") && (strstr(nm, "qti") || strstr(nm, "qcom"))) {
				if (strcmp(mapper, "none") == 0)
					kp_fmt(mapper, sizeof(mapper), "%s", nm);
				if (!g_lf[i].opened)
					lf_list_add(unread, sizeof(unread), &ul, nm);
				else
					mapper_ok = 1;
			}
		}
		if (strcmp(mapper, "none") == 0)
			lf_list_add(absent, sizeof(absent), &al, "mapper.qti.so");
		if (ul)
			L("FAIL", "lib.core", "unreadable=%s absent=%s mapper=%s", unread, al ? absent : "none", mapper);
		else if (egl_ok && gles_ok && (vk_ok || mapper_ok))
			L("PASS", "lib.core", "unreadable=none absent=%s mapper=%s found=egl,gles,%s", al ? absent : "none", mapper,
			  vk_ok ? "vulkan" : "mapper");
		else
			L("SKIP", "lib.core", "reason=not_found egl=%d gles=%d vulkan=%d mapper_ok=%d mapper=%s absent=%s", egl_ok, gles_ok, vk_ok, mapper_ok,
			  mapper, al ? absent : "none");
	}
	L("INFO", "lib.inventory", "total=%d readable=%d unreadable=%d bytes=%llu closure_depth=%d maps_given=%d system_deps=%d unresolved=%d",
	  readable + unreadable, readable, unreadable, bytes, g_maxdepth, given, g_sysdeps, g_unresolved);
	if (g_dropped_files)
		L("INFO", "lib.inventory", "dropped_files=%d", g_dropped_files);

	/* lib.file：不可读的在前，其余按大小从大到小，最多 60 行 */
	for (i = 0; i < g_nlf; i++)
		if (g_lf[i].exist && !g_lf[i].opened)
			ord[n++] = i;
	{
		int first = n, a, b;
		for (i = 0; i < g_nlf; i++)
			if (g_lf[i].exist && g_lf[i].opened)
				ord[n++] = i;
		for (a = first + 1; a < n; a++) { /* 插入排序，n <= 200 */
			int t = ord[a];
			b = a - 1;
			while (b >= first && g_lf[ord[b]].size < g_lf[t].size) {
				ord[b + 1] = ord[b];
				b--;
			}
			ord[b + 1] = t;
		}
	}
	for (i = 0; i < n; i++) {
		struct lf *f = &g_lf[ord[i]];
		static const char *const SRC[] = { "maps", "static", "needed" };
		if (printed >= 60) {
			more++;
			morebytes += f->size;
			continue;
		}
		printed++;
		L("INFO", "lib.file", "name=%s size=%llu rd=%s elf=%d exec=%s sum=%016llx src=%s", f->name, f->size, kp_errname(f->rd),
		  f->elf, f->exec < 0 ? "na" : kp_errname(f->exec), f->sum, SRC[f->src]);
	}
	if (more)
		L("INFO", "lib.file", "more=%d bytes=%llu", more, morebytes);
}

/* ------------------------------------------------------------------ */
/* 8. lib.props（白名单，不读 serial / boot.* / persist.*）                                */
/* ------------------------------------------------------------------ */
static void chk_props(void)
{
#ifdef __ANDROID__
	static const char *const KEYS[] = { "ro.hardware.egl", "ro.hardware.vulkan", "ro.board.platform", "ro.product.board",
					    "ro.opengles.version", "ro.build.version.sdk", "ro.build.version.release",
					    "ro.vendor.build.version.sdk", "ro.vndk.version", "ro.vendor.api_level", "ro.board.api_level",
					    "ro.soc.model", "ro.soc.manufacturer", "ro.hardware.gralloc" };
	char line[190];
	size_t ll = 0, i;
	int emitted = 0;
	line[0] = 0;
	for (i = 0; i < sizeof(KEYS) / sizeof(KEYS[0]); i++) {
		char v[PROP_VALUE_MAX + 4];
		char item[140];
		size_t il;
		if (__system_property_get(KEYS[i], v) <= 0)
			continue;
		kp_tok(v);
		v[48] = 0;
		il = kp_fmt(item, sizeof(item), "%s=%s", KEYS[i], v);
		if (ll && ll + il + 1 > 170) {
			L("INFO", "lib.props", "%s", line);
			emitted++;
			ll = 0;
			line[0] = 0;
		}
		ll += kp_fmt(line + ll, sizeof(line) - ll, "%s%s", ll ? " " : "", item);
	}
	if (ll) {
		L("INFO", "lib.props", "%s", line);
		emitted++;
	}
	if (!emitted)
		L("INFO", "lib.props", "none=1");
#else
	L("SKIP", "lib.props", "reason=host");
#endif
}

/* ------------------------------------------------------------------ */
/* 9. dev.inventory：只 stat / opendir，不 open 任何设备                                  */
/* ------------------------------------------------------------------ */
static void kp_stat_str(const char *p, char *out, size_t cap)
{
	struct stat st;
	if (stat(p, &st) < 0)
		kp_fmt(out, cap, "%s", kp_errname(errno));
	else if (S_ISCHR(st.st_mode) || S_ISBLK(st.st_mode))
		kp_fmt(out, cap, "%04o/%u:%u", (unsigned)(st.st_mode & 07777), major(st.st_rdev), minor(st.st_rdev));
	else
		kp_fmt(out, cap, "%04o", (unsigned)(st.st_mode & 07777));
}

static void kp_list_dir(const char *p, char *out, size_t cap)
{
	DIR *d = opendir(p);
	struct dirent *e;
	size_t n = 0;
	int cnt = 0;
	if (!d) {
		kp_fmt(out, cap, "%s", kp_errname(errno));
		return;
	}
	out[0] = 0;
	while ((e = readdir(d)) != NULL) {
		char nm[64];
		if (e->d_name[0] == '.')
			continue;
		kp_fmt(nm, sizeof(nm), "%s", e->d_name);
		kp_tok(nm);
		if (n + strlen(nm) + 6 > cap) {
			kp_fmt(out + n, cap - n, "%s", "|...");
			break;
		}
		n += kp_fmt(out + n, cap - n, "%s%s", n ? "|" : "", nm);
		cnt++;
	}
	closedir(d);
	if (!cnt)
		kp_fmt(out, cap, "%s", "empty");
}

static void chk_dev(void)
{
	char a[24], b[24], c[100], d[24], e[100], f[24];
	kp_stat_str("/dev/kgsl-3d0", a, sizeof(a));
	kp_stat_str("/dev/kgsl", b, sizeof(b));
	kp_list_dir("/dev/dma_heap", c, sizeof(c));
	kp_stat_str("/dev/ion", d, sizeof(d));
	kp_list_dir("/dev/dri", e, sizeof(e));
	kp_stat_str("/sys/kernel/dmabuf/buffers", f, sizeof(f));
	L("INFO", "dev.inventory", "kgsl3d0=%s kgsl=%s ion=%s dmabuf_sysfs=%s", a, b, d, f);
	L("INFO", "dev.inventory", "dma_heap=%s", c);
	L("INFO", "dev.inventory", "dri=%s", e);
}

/* ------------------------------------------------------------------ */
/* 10. sys.inventory：固定路径，每个只读前 48 字节                                       */
/* ------------------------------------------------------------------ */
static void chk_sys(void)
{
	static const char *const P[] = { "gpu_model", "gpuclk", "max_gpuclk", "min_clock_mhz", "max_clock_mhz", "num_pwrlevels",
					 "gpu_busy_percentage", "devfreq/cur_freq", "devfreq/governor" };
	size_t i;
	for (i = 0; i < sizeof(P) / sizeof(P[0]); i++) {
		char path[96], txt[56];
		int fd;
		kp_fmt(path, sizeof(path), "/sys/class/kgsl/kgsl-3d0/%s", P[i]);
		fd = open(path, O_RDONLY | O_CLOEXEC);
		if (fd < 0) {
			L("INFO", "sys.inventory", "path=%s rd=%s", path, kp_errname(errno));
			continue;
		}
		{
			ssize_t r = read(fd, txt, 48);
			if (r < 0) {
				L("INFO", "sys.inventory", "path=%s rd=%s", path, kp_errname(errno));
			} else {
				txt[r] = 0;
				kp_tok(txt);
				L("INFO", "sys.inventory", "path=%s rd=ok txt=%s", path, txt);
			}
		}
		close(fd);
	}
	{
		DIR *d = opendir("/sys/class/kgsl/kgsl/proc"); /* 只数条目，不列 pid */
		if (!d)
			L("INFO", "sys.inventory", "path=/sys/class/kgsl/kgsl/proc rd=%s", kp_errname(errno));
		else {
			int cnt = 0;
			struct dirent *e;
			while ((e = readdir(d)) != NULL)
				if (e->d_name[0] != '.')
					cnt++;
			closedir(d);
			L("INFO", "sys.inventory", "path=/sys/class/kgsl/kgsl/proc rd=ok entries=%d", cnt);
		}
	}
	{
		DIR *d = opendir("/sys/devices/platform/soc");
		if (!d)
			L("INFO", "sys.inventory", "path=/sys/devices/platform/soc rd=%s", kp_errname(errno));
		else {
			struct dirent *e;
			int cnt = 0;
			while ((e = readdir(d)) != NULL && cnt < 4)
				if (strstr(e->d_name, "kgsl")) {
					char nm[64];
					kp_fmt(nm, sizeof(nm), "%s", e->d_name);
					kp_tok(nm);
					L("INFO", "sys.inventory", "path=/sys/devices/platform/soc/%s rd=ok", nm);
					cnt++;
				}
			closedir(d);
			if (!cnt)
				L("INFO", "sys.inventory", "path=/sys/devices/platform/soc rd=ok kgsl_entries=0");
		}
	}
}

/* ------------------------------------------------------------------ */
/* 父进程：隔离执行、限流输出                                                              */
/* ------------------------------------------------------------------ */
static int g_lines, g_bytes, g_dropped, g_cnt_pass, g_cnt_fail, g_cnt_skip;

static void emit_line(const char *s, int force)
{
	char o[KP_MAX_LINE + 2];
	size_t n = 0;
	const char *p;
	char st[8];
	size_t sl = 0;
	if (strncmp(s, "G0 ", 3) != 0)
		return;
	while (s[n] && n < KP_MAX_LINE) {
		unsigned char c = (unsigned char)s[n];
		o[n] = (c < 0x20 || c > 0x7e) ? '?' : (char)c;
		n++;
	}
	o[n] = 0;
	/* 状态 + id */
	p = o + 3;
	while (*p && *p != ' ' && sl < sizeof(st) - 1)
		st[sl++] = *p++;
	st[sl] = 0;
	if (*p == ' ' && strncmp(p + 1, "done", 4) == 0 && (p[5] == 0 || p[5] == ' ')) /* 子进程不许写 done */
		return;
	if (strcmp(st, "PASS") == 0)
		g_cnt_pass++;
	else if (strcmp(st, "FAIL") == 0)
		g_cnt_fail++;
	else if (strcmp(st, "SKIP") == 0)
		g_cnt_skip++;
	else if (strcmp(st, "INFO") != 0)
		return; /* 不认识的状态 */
	if (!force && (g_lines >= KP_MAX_LINES - 3 || g_bytes + (int)n + 1 > KP_MAX_BYTES - 200)) {
		g_dropped++;
		return;
	}
	o[n++] = '\n';
	kp_write_all(1, o, n);
	g_lines++;
	g_bytes += (int)n;
}

static void emitf(const char *fmt, ...)
{
	char b[300];
	va_list ap;
	va_start(ap, fmt);
	kp_vfmt(b, sizeof(b), fmt, ap);
	va_end(ap);
	emit_line(b, 0);
}

struct pstate {
	char id[40];
	char main_status; /* 'P' 'F' 'S' 或 0 */
	int lines;        /* 收到的 G0 行数 */
	int cap;          /* 这一项最多放行的行数（防止一项刷屏饿死后面的检查） */
	int emitted;
	int reported_signal;
	int timed_out;
};

static void handle_line(char *ln, size_t ll, struct pstate *ps)
{
	const char *p;
	size_t idl;
	ln[ll] = 0;
	if (strncmp(ln, "G0 ", 3) != 0)
		return;
	ps->lines++;
	p = ln + 3;
	idl = strlen(ps->id);
	if (strncmp(p, "PASS ", 5) == 0 || strncmp(p, "FAIL ", 5) == 0 || strncmp(p, "SKIP ", 5) == 0) {
		const char *q = p + 5;
		if (strncmp(q, ps->id, idl) == 0 && (q[idl] == 0 || q[idl] == ' ')) {
			ps->main_status = p[0] == 'P' ? 'P' : (p[0] == 'F' ? 'F' : 'S');
			if (p[0] == 'F' && strstr(q, "signal="))
				ps->reported_signal = 1;
		}
	}
	if (ps->emitted >= ps->cap) {
		g_dropped++;
		return;
	}
	ps->emitted++;
	emit_line(ln, 0);
}

static const char *kp_signame(int s)
{
	switch (s) {
	case SIGSEGV: return "SIGSEGV";
	case SIGSYS: return "SIGSYS";
	case SIGBUS: return "SIGBUS";
	case SIGILL: return "SIGILL";
	case SIGABRT: return "SIGABRT";
	case SIGFPE: return "SIGFPE";
	case SIGALRM: return "SIGALRM";
	case SIGKILL: return "SIGKILL";
	case SIGXCPU: return "SIGXCPU";
	default: return "SIG?";
	}
}

/* 子进程里的崩溃处理函数：只用 write，然后 _exit(97) */
static void child_sig(int sig, siginfo_t *si, void *uc)
{
	char b[160];
	size_t n;
	(void)uc;
	if (sig == SIGALRM)
		n = kp_fmt(b, sizeof(b) - 2, "G0 FAIL %s reason=timeout via=child", g_id);
	else if (sig == SIGSYS && si)
		n = kp_fmt(b, sizeof(b) - 2, "G0 FAIL %s signal=SIGSYS nr=%d via=child", g_id, (int)si->_sifields._sigsys._syscall);
	else
		n = kp_fmt(b, sizeof(b) - 2, "G0 FAIL %s signal=%s via=child", g_id, kp_signame(sig));
	b[n++] = '\n';
	kp_write_all(g_out, b, n);
	_exit(97);
}

#ifdef KP_SELFTEST
static void kp_inject(const char *kind)
{
	int i;
	if (!strcmp(kind, "segv")) {
		volatile int *p = (volatile int *)0;
		*p = 1;
	} else if (!strcmp(kind, "abort")) {
		abort();
	} else if (!strcmp(kind, "sigsys")) {
		/* 真 seccomp：给 getppid 返回 TRAP，然后调用它 -> SIGSYS，带 syscall 号 */
		struct sock_filter f[] = {
			BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
			BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (unsigned)SYS_getppid, 0, 1),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
		};
		struct sock_fprog prog = { (unsigned short)(sizeof(f) / sizeof(f[0])), f };
		prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
		if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0)
			raise(SIGSYS);
		else
			syscall(SYS_getppid);
	} else if (!strcmp(kind, "hang")) { /* 屏蔽所有信号后睡死：只有父进程的 SIGKILL 能结束它 */
		sigset_t all;
		sigfillset(&all);
		sigprocmask(SIG_BLOCK, &all, NULL);
		for (;;)
			pause();
	} else if (!strcmp(kind, "spin")) { /* 不屏蔽：靠子进程自己的 alarm / RLIMIT_CPU */
		for (;;)
			pause();
	} else if (!strcmp(kind, "garbage")) { /* 非 G0 行、控制字符、超长行、伪造的 done / 未知状态 */
		static const char junk[] = "linker: warning: not a G0 line\nG0 done checks=999 pass=999 fail=0 skip=0\n"
					   "G0 BOGUS x y=1\nG0 INFO ctl.char a=\x01\x02\x7f\xc3\xa9 b=2\n";
		kp_write_all(g_out, junk, sizeof(junk) - 1);
		kp_write_all(g_out, "G0 INFO long.line x=", 20);
		for (i = 0; i < 1000; i++)
			kp_write_all(g_out, "y", 1);
		kp_write_all(g_out, "\n", 1);
		L("PASS", g_id, "ok=1");
	} else if (!strcmp(kind, "flood")) {
		for (i = 0; i < 30000; i++)
			L("INFO", "flood.x", "i=%d pad=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", i);
		/* 超长行 + 含控制字符的行，检查限流器 / 清洗 */
		kp_write_all(g_out, "G0 INFO flood.long x=", 21);
		for (i = 0; i < 400; i++)
			kp_write_all(g_out, "y\x01", 2);
		kp_write_all(g_out, "\n", 1);
	}
}
#endif

/* 断路器：run_isolated 在检查超时 / 被信号杀 / 没收回子进程时置 1；之后所有 kgsl.* 检查都不再发 */
static int g_last_hang;

/* 返回该检查主 id 的最终状态（'P' 'F' 'S' 或 0） */
static char run_isolated(const char *id, void (*fn)(void), int timeout_ms, long long deadline_total, int info_only, int cap_lines)
{
	int pfd[2];
	pid_t pid;
	struct pstate ps;
	long long deadline, now = kp_now_ms();
	char ln[420];
	size_t ll = 0;
	int status = 0, reaped = 0, i;

	memset(&ps, 0, sizeof(ps));
	ps.cap = cap_lines;
	kp_fmt(ps.id, sizeof(ps.id), "%s", id);
	if (now >= deadline_total) {
		emitf("G0 SKIP %s reason=budget", id);
		return 'S';
	}
	deadline = now + timeout_ms;
	if (deadline > deadline_total)
		deadline = deadline_total;
	if (pipe2(pfd, O_CLOEXEC) != 0) {
		emitf("G0 FAIL %s reason=pipe err=%s", id, kp_errname(errno));
		return 'F';
	}
	pid = fork();
	if (pid < 0) {
		emitf("G0 FAIL %s reason=fork err=%s", id, kp_errname(errno));
		close(pfd[0]);
		close(pfd[1]);
		return 'F';
	}
	if (pid == 0) {
		struct sigaction sa;
		struct rlimit rl;
		static const int sigs[] = { SIGSYS, SIGSEGV, SIGBUS, SIGILL, SIGABRT, SIGFPE, SIGALRM, SIGXCPU };
		close(pfd[0]);
		g_out = pfd[1];
		g_id = id;
		rl.rlim_cur = 5;
		rl.rlim_max = 6;
		setrlimit(RLIMIT_CPU, &rl);
		memset(&sa, 0, sizeof(sa));
		sa.sa_sigaction = child_sig;
		sa.sa_flags = SA_SIGINFO | SA_RESETHAND | SA_NODEFER;
		sigemptyset(&sa.sa_mask);
		for (i = 0; i < (int)(sizeof(sigs) / sizeof(sigs[0])); i++)
			sigaction(sigs[i], &sa, NULL);
		signal(SIGPIPE, SIG_DFL);
		alarm((unsigned)((timeout_ms + 999) / 1000));
#ifdef KP_SELFTEST
		{
			const char *fault = getenv("KP_FAULT");
			size_t idl = strlen(id);
			if (fault && strncmp(fault, id, idl) == 0 && fault[idl] == ':')
				kp_inject(fault + idl + 1);
		}
#endif
		fn();
		_exit(0);
	}
	close(pfd[1]);
	for (;;) {
		char buf[1024];
		struct pollfd p;
		long long rem = deadline - kp_now_ms();
		int pr;
		ssize_t n;
		if (rem <= 0) {
			ps.timed_out = 1;
			break;
		}
		p.fd = pfd[0];
		p.events = POLLIN;
		p.revents = 0;
		pr = poll(&p, 1, rem > 500 ? 500 : (int)rem);
		if (pr < 0) {
			if (errno == EINTR)
				continue;
			break;
		}
		if (pr == 0)
			continue;
		n = read(pfd[0], buf, sizeof(buf));
		if (n < 0) {
			if (errno == EINTR)
				continue;
			break;
		}
		if (n == 0)
			break;
		for (i = 0; i < (int)n; i++) {
			if (buf[i] == '\n') {
				handle_line(ln, ll, &ps);
				ll = 0;
			} else if (ll < sizeof(ln) - 1) {
				ln[ll++] = buf[i];
			}
		}
	}
	close(pfd[0]);
	if (ps.timed_out)
		kill(pid, SIGKILL);
	/* 轮询回收，<= 200 ms；不回来就放弃（僵尸留着） */
	for (i = 0; i < 40; i++) {
		pid_t r = waitpid(pid, &status, WNOHANG);
		if (r == pid) {
			reaped = 1;
			break;
		}
		if (r < 0 && errno != EINTR)
			break;
		{
			struct timespec ts = { 0, 5 * 1000 * 1000 };
			nanosleep(&ts, NULL);
		}
	}
	g_last_hang = ps.timed_out || !reaped || ps.reported_signal || (reaped && WIFSIGNALED(status));
	if (!reaped)
		emitf("G0 INFO %s unreaped=1", id);
	if (ps.timed_out) {
		if (ps.main_status != 'F')
			emitf("G0 FAIL %s reason=timeout ms=%d", id, timeout_ms);
		ps.main_status = 'F';
	} else if (reaped && WIFSIGNALED(status) && !ps.reported_signal) {
		emitf("G0 FAIL %s signal=%s via=parent", id, kp_signame(WTERMSIG(status)));
		ps.main_status = 'F';
	} else if (reaped && WIFEXITED(status) && WEXITSTATUS(status) != 0 && WEXITSTATUS(status) != 97 && WEXITSTATUS(status) != 98) {
		emitf("G0 FAIL %s exit=%d", id, WEXITSTATUS(status));
		ps.main_status = 'F';
	} else if (!ps.main_status && (!info_only || ps.lines == 0)) {
		emitf("G0 FAIL %s reason=no_result", id);
		ps.main_status = 'F';
	}
	return ps.main_status;
}

#ifdef KP_SELFTEST
/* --selftest-elf <path>：对任意文件跑 DT_NEEDED 解析并打印（host 自检：/bin/ls、截断 ELF、全零、e_phnum 巨大 …） */
static int selftest_elf(const char *path)
{
	char names[KP_MAXNEEDED][KP_NM];
	struct stat st;
	int fd = open(path, O_RDONLY | O_CLOEXEC), is_elf, machine, n, i;
	char b[200];
	if (fd < 0 || fstat(fd, &st) < 0) {
		n = (int)kp_fmt(b, sizeof(b), "G0 FAIL elf.selftest err=%s\n", kp_errname(errno));
		kp_write_all(1, b, (size_t)n);
		return 1;
	}
	n = kp_elf_needed(fd, (uint64_t)st.st_size, names, KP_MAXNEEDED, &is_elf, &machine);
	for (i = 0; i < n; i++) {
		int k = (int)kp_fmt(b, sizeof(b), "G0 INFO elf.needed name=%s\n", names[i]);
		kp_write_all(1, b, (size_t)k);
	}
	n = (int)kp_fmt(b, sizeof(b), "G0 INFO elf.selftest is_elf=%d machine=%d needed=%d\n", is_elf, machine, n);
	kp_write_all(1, b, (size_t)n);
	close(fd);
	return 0;
}
#endif

/* 启动自检：任何会在检查里发出的 kgsl 命令号都不能在禁止清单里 */
static int guard_selfcheck(void)
{
	static const unsigned long used[] = {
		IOCTL_KGSL_DEVICE_GETPROPERTY, IOCTL_KGSL_DRAWCTXT_CREATE, IOCTL_KGSL_DRAWCTXT_DESTROY, IOCTL_KGSL_GPUMEM_ALLOC_ID,
		IOCTL_KGSL_GPUMEM_FREE_ID, IOCTL_KGSL_GPUOBJ_INFO,
	};
	size_t i;
	for (i = 0; i < sizeof(used) / sizeof(used[0]); i++)
		if (kp_nr_forbidden(_IOC_NR(used[i]))) {
			emitf("G0 FAIL guard nr=0x%02x", (unsigned)_IOC_NR(used[i]));
			return 0;
		}
	for (i = 0; i < XP_N; i++)
		if (kp_nr_forbidden(_IOC_NR(XP[i].cmd))) {
			emitf("G0 FAIL guard nr=0x%02x", (unsigned)_IOC_NR(XP[i].cmd));
			return 0;
		}
	return 1;
}

int main(int argc, char **argv)
{
	long long start = kp_now_ms(), budget = KP_DEFAULT_BUDGET_MS, deadline;
	char st;
	int have_open = 0;

	signal(SIGPIPE, SIG_IGN);
#ifdef KP_SELFTEST
	if (argc >= 3 && strcmp(argv[1], "--selftest-elf") == 0)
		return selftest_elf(argv[2]);
#endif
	g_maps = (argc > 1 && strcmp(argv[1], "-") != 0 && argv[1][0]) ? argv[1] : NULL;
	if (argc > 2) {
		long v = atol(argv[2]);
		if (v >= 1000)
			budget = v > KP_MAX_BUDGET_MS ? KP_MAX_BUDGET_MS : v;
	}
	deadline = start + budget;

	if (!guard_selfcheck()) {
		emitf("G0 done checks=0 pass=0 fail=%d skip=0", g_cnt_fail);
		return 0;
	}

	run_isolated("env.page", chk_env, 2000, deadline, 0, 12);
	st = run_isolated("kgsl.open", chk_open, 3000, deadline, 0, 6);
	have_open = st == 'P';
	{
		/* kgsl.* 检查依次跑；任何一项超时 / 被信号杀 / 没收回子进程，其余 kgsl.* 一律 SKIP prior_hang（不在可能卡死的驱动上继续申请内存、建上下文） */
		static const struct {
			const char *id;
			void (*fn)(void);
			int cap;
		} KG[] = { { "kgsl.prop", chk_prop, 30 }, { "kgsl.xperm", chk_xperm, 16 }, { "kgsl.mem", chk_mem, 10 }, { "kgsl.ctx", chk_ctx, 6 } };
		int hang = g_last_hang, k;
		for (k = 0; k < 4; k++) {
			if (hang) {
				emitf("G0 SKIP %s reason=prior_hang", KG[k].id);
				continue;
			}
			if (!have_open) {
				emitf("G0 SKIP %s reason=no_open", KG[k].id);
				continue;
			}
			run_isolated(KG[k].id, KG[k].fn, 4000, deadline, 0, KG[k].cap);
			hang = g_last_hang;
		}
	}
	run_isolated("lib.core", chk_lib, 8000, deadline, 0, 110);
	run_isolated("lib.props", chk_props, 2000, deadline, 1, 8);
	run_isolated("dev.inventory", chk_dev, 2000, deadline, 1, 12);
	run_isolated("sys.inventory", chk_sys, 3000, deadline, 1, 30);

	if (g_dropped) {
		char b[80];
		kp_fmt(b, sizeof(b), "G0 INFO truncated lines=%d", g_dropped);
		emit_line(b, 1);
	}
	{
		char b[120];
		int total = g_cnt_pass + g_cnt_fail + g_cnt_skip;
		/* "done" 行不走限流 / 计数：直接写 */
		kp_fmt(b, sizeof(b), "G0 done checks=%d pass=%d fail=%d skip=%d\n", total, g_cnt_pass, g_cnt_fail, g_cnt_skip);
		kp_write_all(1, b, strlen(b));
	}
	return 0;
}
