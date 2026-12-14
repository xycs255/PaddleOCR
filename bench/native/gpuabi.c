/*
 * gpuabi.c - GPU 直通 G0C (a)：`lib.abi`，厂商库 ELF / ABI 事实（可执行文件，装成 libgpuabi.so）。
 *
 * 干什么：对 G0A 的闭包（约 104 个 /vendor /odm /system_ext 库）逐个只用 pread 解析 ELF64/aarch64：
 *   PT_LOAD 对齐、PT_TLS、.note.android.ident 的 api、DT_RELR / ANDROID_RELR / packed relocs、BIND_NOW、
 *   动态符号（未定义强 / 弱、已定义）、verneed 版本；再把「未定义符号」对「系统提供库」（libc / libc++ / libm / libdl / 其它）
 *   做 FNV-1a 64 的符号集合，和 NDK 的 LL-NDK 「首次可用 API」表（abi_intro.h）比，给出 ll_max / ll_by、
 *   对手机自己未解析的符号数（unres_phone，并集近似，不是对 A14 的结论）、按提供方的符号哈希 B 层（sh.*）。
 *   行契约：android/docs/gpu-passthrough.md §14.9（G0C）。
 *
 * 用法：libgpuabi.so <maps文件|-> [总预算毫秒，默认 15000，夹到 [3000,20000]] [--ref=<文件>]
 *   stdout 只有 G0 行（纯可见 ASCII，单行 <= 200 字节，<= 520 行，<= 64 KB），末行
 *   `G0 done checks=<n> pass=<p> fail=<f> skip=<s>`；永远退出 0。
 *   --selftest-hash：打印 FNV-1a 64 测试向量并校验（退出码 0 = 全对）。
 *
 * 安全：只 pread，不 mmap / dlopen / 执行任何库；每库读入上限 8 MB；每库解析包在 sigsetjmp + SIGSEGV/SIGBUS 守卫里；
 *   alarm 做硬截止：先让当前库放弃并把已有结果写完，2 秒后还没完就写一行 FAIL 和 done 后 _exit(0)。
 *   隐私：只输出库的 basename、大小、API 号、有限几个符号名与哈希；不输出库内容 / 路径。
 *
 * 编译：NDK  aarch64-linux-android23-clang -O2 -fPIE -pie -s -o libgpuabi.so gpuabi.c
 *       host  gcc -std=gnu11 -DGA_SELFTEST [-DGA_P2] ...（GA_ROOT 映射 /vendor 等；GA_FAULT 注入；只做云端自检）
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <sys/system_properties.h>
#endif

#include "abi_intro.h"

typedef uint64_t u64;
typedef uint32_t u32;
typedef unsigned long long ull;

#define GA_NM 64
#define GA_MAXF 200
#define GA_MAXSYS 120
#define GA_MAXUND 400000u
#define GA_NAMEPOOL (8u << 20)
#define GA_DOM_BITS 19
#define GA_USED_BITS 16
#define GA_FILECAP (8u << 20)
#define GA_MAXSYM 60000u
#define GA_MAXSTR (4u << 20)
#define GA_LINES_MAX 520
#define GA_BYTES_MAX 65000
#define GA_LINE_MAX 200
#define GA_LIBLINES 160
#define GA_BLINES 120
#define GA_PERLINE 11 /* plan 写 12，但 12 条的行会到 205 字节，超 200，所以用 11 */

/* ---------------- ELF 常量（自己写，避免不同 libc 的 <elf.h> 缺 RELR） ---------------- */
#define PT_LOAD_ 1
#define PT_DYNAMIC_ 2
#define PT_NOTE_ 4
#define PT_TLS_ 7
#define DT_NEEDED_ 1
#define DT_HASH_ 4
#define DT_STRTAB_ 5
#define DT_SYMTAB_ 6
#define DT_STRSZ_ 10
#define DT_SONAME_ 14
#define DT_FLAGS_ 30
#define DT_RELRSZ_ 35
#define DT_RELR_ 36
#define DT_GNU_HASH_ 0x6ffffef5
#define DT_FLAGS_1_ 0x6ffffffb
#define DT_VERSYM_ 0x6ffffff0
#define DT_VERNEED_ 0x6ffffffe
#define DT_VERNEEDNUM_ 0x6fffffff
#define DT_ANDROID_REL_ 0x6000000f
#define DT_ANDROID_RELA_ 0x60000011
#define DT_ANDROID_RELR_ 0x6fffe000
#define SHT_DYNSYM_ 11

struct ehdr {
	uint8_t ident[16];
	uint16_t type, machine;
	u32 version;
	u64 entry, phoff, shoff;
	u32 flags;
	uint16_t ehsize, phentsize, phnum, shentsize, shnum, shstrndx;
};
struct phdr {
	u32 type, flags;
	u64 offset, vaddr, paddr, filesz, memsz, align;
};
struct shdr {
	u32 name, type;
	u64 flags, addr, offset, size;
	u32 link, info;
	u64 addralign, entsize;
};
struct esym {
	u32 name;
	uint8_t info, other;
	uint16_t shndx;
	u64 value, size;
};
struct edyn {
	int64_t tag;
	u64 val;
};
_Static_assert(sizeof(struct ehdr) == 64, "ehdr");
_Static_assert(sizeof(struct phdr) == 56, "phdr");
_Static_assert(sizeof(struct shdr) == 64, "shdr");
_Static_assert(sizeof(struct esym) == 24, "esym");
_Static_assert(sizeof(struct edyn) == 16, "edyn");

/* ---------------- 工具 ---------------- */
static u64 ga_fnv(const char *s, size_t n)
{
	u64 h = 0xcbf29ce484222325ULL;
	size_t i;
	for (i = 0; i < n; i++) {
		h ^= (unsigned char)s[i];
		h *= 0x100000001b3ULL;
	}
	return h;
}

static u64 ga_now_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (u64)ts.tv_sec * 1000u + (u64)ts.tv_nsec / 1000000u;
}

static u64 g_t0;
static volatile sig_atomic_t g_hit; /* alarm 触发次数 */
static volatile sig_atomic_t g_guard;
static sigjmp_buf g_jb;
static u64 g_soft_ms = 12000;

static int ga_late(void)
{
	return g_hit || ga_now_ms() - g_t0 > g_soft_ms;
}

#ifdef GA_SELFTEST
static const char *ga_real(const char *p, char *b, size_t cap)
{
	const char *root = getenv("GA_ROOT");
	if (root && *root) {
		snprintf(b, cap, "%s%s", root, p);
		return b;
	}
	return p;
}
#else
static const char *ga_real(const char *p, char *b, size_t cap)
{
	(void)b;
	(void)cap;
	return p;
}
#endif

static const char *ga_base(const char *p)
{
	const char *s = strrchr(p, '/');
	return s ? s + 1 : p;
}

/* 可见 ASCII、无空格：不合格的字节换成 '?'；截到 max 个字符，截断且 tilde 为真时末尾加 '~' */
static void ga_san(char *dst, size_t cap, const char *src, size_t max, int tilde)
{
	size_t n = 0, i;
	if (cap == 0)
		return;
	for (i = 0; src[i] && n + 1 < cap && n < max; i++) {
		unsigned char c = (unsigned char)src[i];
		dst[n++] = (c > 0x20 && c < 0x7f) ? (char)c : '?';
	}
	if (src[i] && tilde && n > 0 && n < cap)
		dst[n - 1] = '~';
	dst[n] = 0;
}

/* ---------------- 输出队列：FAIL / SKIP / PASS 行先于 INFO 行 ---------------- */
static char g_qa[16384], g_qi[GA_BYTES_MAX];
static size_t g_qan, g_qin;
static int g_lna, g_lni, g_dropped;
static int g_checks, g_pass, g_fail, g_skip;

static void ga_line(int status /* 0 PASS 1 FAIL 2 INFO 3 SKIP */, const char *id, const char *fmt, ...)
{
	static const char *const ST[] = { "PASS", "FAIL", "INFO", "SKIP" };
	char t[320];
	int n;
	va_list ap;
	n = snprintf(t, sizeof(t), "G0 %s %s", ST[status], id);
	if (n < 0)
		return;
	if (fmt && *fmt) {
		va_list ap2;
		(void)ap2;
		t[n++] = ' ';
		va_start(ap, fmt);
		n += vsnprintf(t + n, sizeof(t) - (size_t)n, fmt, ap);
		va_end(ap);
	}
	if (n > GA_LINE_MAX) {
		n = GA_LINE_MAX;
		t[n - 1] = '~';
	}
	t[n++] = '\n';
	if (status != 2) {
		if (g_qan + (size_t)n >= sizeof(g_qa) || g_lna + g_lni >= GA_LINES_MAX - 4) {
			g_dropped++;
			return;
		}
		memcpy(g_qa + g_qan, t, (size_t)n);
		g_qan += (size_t)n;
		g_lna++;
		g_checks++;
		if (status == 0)
			g_pass++;
		else if (status == 1)
			g_fail++;
		else
			g_skip++;
	} else {
		if (g_qin + (size_t)n >= sizeof(g_qi) - 2048 || g_lna + g_lni >= GA_LINES_MAX - 12 || g_qin + g_qan + (size_t)n > GA_BYTES_MAX - 600) {
			g_dropped++;
			return;
		}
		memcpy(g_qi + g_qin, t, (size_t)n);
		g_qin += (size_t)n;
		g_lni++;
	}
}

static void ga_raw(const char *line)
{
	size_t n = strlen(line);
	if (n > GA_LINE_MAX)
		n = GA_LINE_MAX;
	if (g_qin + n + 1 >= sizeof(g_qi) - 2048 || g_lna + g_lni >= GA_LINES_MAX - 12 || g_qin + g_qan + n + 1 > GA_BYTES_MAX - 600) {
		g_dropped++;
		return;
	}
	memcpy(g_qi + g_qin, line, n);
	g_qi[g_qin + n] = '\n';
	g_qin += n + 1;
	g_lni++;
}

static void ga_wr(const char *p, size_t n)
{
	while (n) {
		ssize_t r = write(1, p, n);
		if (r <= 0)
			return;
		p += r;
		n -= (size_t)r;
	}
}

static void ga_flush(void)
{
	char t[160];
	int n;
	if (g_dropped) {
		n = snprintf(t, sizeof(t), "G0 INFO truncated lines=%d part=abi\n", g_dropped);
		if (g_qin + (size_t)n < sizeof(g_qi)) {
			memcpy(g_qi + g_qin, t, (size_t)n);
			g_qin += (size_t)n;
		}
	}
	ga_wr(g_qa, g_qan);
	ga_wr(g_qi, g_qin);
	n = snprintf(t, sizeof(t), "G0 done checks=%d pass=%d fail=%d skip=%d\n", g_checks, g_pass, g_fail, g_skip);
	ga_wr(t, (size_t)n);
}

/* ---------------- 数据结构 ---------------- */
struct seg {
	u64 va, off, fsz;
};

struct lib {
	char path[128];
	const char *name;
	uint8_t src, depth, exist, parsed, elf_err, bad;
	char reason[20];
	u64 size;
	int note;
	char relr;
	uint8_t tls, bindnow;
	u64 align;
	u32 ndef, und, sys, unres, weak, bad_sym, ll;
	char ll_by[48];
	u32 ubeg, ucnt;
	u64 hset;
	int rank;
	u32 miss;
};
static struct lib g_lib[GA_MAXF];
static int g_nlib, g_dropped_files;

struct slib {
	char name[40];
	char path[128];
	char cls; /* c x m d o */
	uint8_t ll, dir, parsed;
	u32 ndef, users, uniq, stamp, lla;
	char llby[48];
};
static struct slib g_sl[GA_MAXSYS];
static int g_nsl, g_sys_bad;

#define MAXUNRESNAMES 128
static char g_unresnm[MAXUNRESNAMES][GA_NM];
static int g_nunresnm;

struct und {
	u64 h;
	u32 noff;
	uint16_t ver;
	uint8_t weak, pad;
};
static struct und g_und[GA_MAXUND];
static u32 g_nund;
static int g_und_over;
static char g_names[GA_NAMEPOOL];
static u32 g_nnames = 1;

struct dom {
	u64 h;
	uint8_t pidx; /* 1 = 闭包（vendor）；2+i = g_sl[i] */
};
static struct dom g_dom[1u << GA_DOM_BITS];
static u32 g_dom_n;
static int g_dom_over;

struct used {
	u64 h;
	uint8_t pidx, users;
	uint16_t first;
	u32 last;
};
static struct used g_used[1u << GA_USED_BITS];
static u32 g_used_n;
static int g_used_over;

struct vers {
	char name[24];
	u32 n;
};
static struct vers g_vers[16];
static int g_nvers;

static const char *const LF_STATIC[] = {
	"/vendor/lib64/egl/libEGL_adreno.so", "/vendor/lib64/egl/libGLESv2_adreno.so", "/vendor/lib64/egl/libGLESv1_CM_adreno.so",
	"/vendor/lib64/egl/eglSubDriverAndroid.so", "/vendor/lib64/egl/libq3dtools_adreno.so", "/vendor/lib64/libgsl.so",
	"/vendor/lib64/libadreno_utils.so", "/vendor/lib64/libCB.so", "/vendor/lib64/libqdMetaData.so",
	"/vendor/lib64/libgralloc.qti.so", "/vendor/lib64/libdmabufheap.so", "/vendor/lib64/hw/vulkan.adreno.so",
	"/vendor/lib64/hw/mapper.qti.so", "/vendor/lib64/hw/gralloc.qcom.so",
};
static const char *const LF_DIRS[] = { "/vendor/lib64", "/vendor/lib64/egl", "/vendor/lib64/hw", "/odm/lib64", "/system/lib64",
				       "/system_ext/lib64", "/apex/com.android.runtime/lib64/bionic", "/apex/com.android.runtime/lib64",
				       "/apex/com.android.art/lib64" };

static int lf_add(const char *path, int src, int depth)
{
	int i;
	size_t n = strlen(path);
	if (n == 0 || n >= sizeof(g_lib[0].path))
		return -1;
	for (i = 0; i < g_nlib; i++)
		if (strcmp(g_lib[i].path, path) == 0)
			return i;
	if (g_nlib >= GA_MAXF) {
		g_dropped_files++;
		return -1;
	}
	memset(&g_lib[g_nlib], 0, sizeof(g_lib[0]));
	memcpy(g_lib[g_nlib].path, path, n + 1);
	g_lib[g_nlib].name = ga_base(g_lib[g_nlib].path);
	g_lib[g_nlib].src = (uint8_t)src;
	g_lib[g_nlib].depth = (uint8_t)depth;
	g_lib[g_nlib].note = -1;
	g_lib[g_nlib].relr = '-';
	g_lib[g_nlib].ll = 21;
	return g_nlib++;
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
		if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '+' || c == '-' ||
		      c == '/' || c == ','))
			return 0;
	}
	return strstr(s, "..") == NULL;
}

static int ga_readfile(const char *path, char *buf, size_t cap)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	size_t got = 0;
	if (fd < 0)
		return -1;
	while (got + 1 < cap) {
		ssize_t r = read(fd, buf + got, cap - 1 - got);
		if (r <= 0)
			break;
		got += (size_t)r;
	}
	close(fd);
	buf[got] = 0;
	return (int)got;
}

static void lf_load_maps(const char *path)
{
	static char buf[40000];
	char *p, *e;
	int lines = 0;
	if (!path || !strcmp(path, "-") || ga_readfile(path, buf, sizeof(buf)) <= 0)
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
		if (len < sizeof(g_lib[0].path)) {
			char t[128];
			memcpy(t, p, len);
			t[len] = 0;
			if (lf_valid_path(t, len))
				lf_add(t, 0, 0);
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
		snprintf(out, cap, "%s/%s", LF_DIRS[i], name);
		if (stat(ga_real(out, rb, sizeof(rb)), &st) == 0)
			return 1;
	}
	return 0;
}

static int sl_class(const char *nm)
{
	if (!strcmp(nm, "libc.so"))
		return 'c';
	if (!strcmp(nm, "libc++.so"))
		return 'x';
	if (!strcmp(nm, "libm.so"))
		return 'm';
	if (!strcmp(nm, "libdl.so"))
		return 'd';
	return 'o';
}

static int sl_ll(const char *nm)
{
	size_t i;
	for (i = 0; i < sizeof(GA_LLNAMES) / sizeof(GA_LLNAMES[0]); i++)
		if (!strcmp(nm, GA_LLNAMES[i]))
			return (int)i;
	return 0xff;
}

static void sl_note(const char *name, const char *path)
{
	int i;
	struct slib *s;
	for (i = 0; i < g_nsl; i++)
		if (!strcmp(g_sl[i].name, name))
			return;
	if (g_nsl >= GA_MAXSYS || strlen(name) >= sizeof(g_sl[0].name) || strlen(path) >= sizeof(g_sl[0].path))
		return;
	s = &g_sl[g_nsl++];
	memset(s, 0, sizeof(*s));
	memcpy(s->name, name, strlen(name) + 1);
	memcpy(s->path, path, strlen(path) + 1);
	s->cls = (char)sl_class(name);
	s->ll = (uint8_t)sl_ll(name);
	s->dir = !strncmp(path, "/apex/", 6) ? 1 : 0;
}

static void unres_note(const char *name)
{
	int i;
	for (i = 0; i < g_nunresnm; i++)
		if (!strcmp(g_unresnm[i], name))
			return;
	if (g_nunresnm < MAXUNRESNAMES)
		memcpy(g_unresnm[g_nunresnm], name, strlen(name) + 1);
	g_nunresnm++;
}

/* ---------------- 域 / 使用表 ---------------- */
static void dom_add(u64 h, int pidx)
{
	u32 mask = (1u << GA_DOM_BITS) - 1, i;
	if (!h)
		h = 1;
	i = (u32)(h ^ (h >> 29)) & mask;
	for (;;) {
		if (g_dom[i].h == 0) {
			if (g_dom_n >= (mask + 1) / 4 * 3) {
				g_dom_over = 1;
				return;
			}
			g_dom[i].h = h;
			g_dom[i].pidx = (uint8_t)pidx;
			g_dom_n++;
			return;
		}
		if (g_dom[i].h == h)
			return; /* 先加载的赢 */
		i = (i + 1) & mask;
	}
}

static const struct dom *dom_find(u64 h)
{
	u32 mask = (1u << GA_DOM_BITS) - 1, i;
	if (!h)
		h = 1;
	i = (u32)(h ^ (h >> 29)) & mask;
	for (;;) {
		if (g_dom[i].h == 0)
			return NULL;
		if (g_dom[i].h == h)
			return &g_dom[i];
		i = (i + 1) & mask;
	}
}

static struct used *used_up(u64 h, int pidx, int rank)
{
	u32 mask = (1u << GA_USED_BITS) - 1, i;
	if (!h)
		h = 1;
	i = (u32)(h ^ (h >> 29)) & mask;
	for (;;) {
		if (g_used[i].h == 0) {
			if (g_used_n >= (mask + 1) / 4 * 3) {
				g_used_over = 1;
				return NULL;
			}
			g_used[i].h = h;
			g_used[i].pidx = (uint8_t)pidx;
			g_used[i].first = (uint16_t)(rank > 0xfff ? 0xfff : rank);
			g_used_n++;
			return &g_used[i];
		}
		if (g_used[i].h == h)
			return &g_used[i];
		i = (i + 1) & mask;
	}
}

/* ---------------- ELF 解析 ---------------- */
static int ga_rd(int fd, u64 fsize, u64 *tot, u64 off, void *buf, size_t n)
{
	size_t got = 0;
	if (off > fsize || (u64)n > fsize - off || *tot + n > GA_FILECAP)
		return -1;
	while (got < n) {
		ssize_t r = pread(fd, (char *)buf + got, n - got, (off_t)(off + got));
		if (r <= 0)
			return -1;
		got += (size_t)r;
	}
	*tot += n;
	return 0;
}

static int64_t v2o(const struct seg *s, int n, u64 va, u64 len, u64 fsize)
{
	int i;
	for (i = 0; i < n; i++) {
		u64 d;
		if (va < s[i].va)
			continue;
		d = va - s[i].va;
		if (d <= s[i].fsz && len <= s[i].fsz - d && s[i].off <= fsize) {
			u64 o = s[i].off + d;
			if (o <= fsize && len <= fsize - o)
				return (int64_t)o;
		}
	}
	return -1;
}

static u32 le32(const unsigned char *p)
{
	u32 v;
	memcpy(&v, p, 4);
	return v;
}

/* 解析现场（全局，被 siglongjmp 打断后由 ga_parse_guarded 释放） */
static char *g_bstr;
static unsigned char *g_bsym, *g_bver;
#ifdef GA_SELFTEST
static const char *g_fault_kind, *g_fault_lib;
#endif

struct pstate {
	char needed[48][GA_NM];
	int nneeded;
};
static struct pstate g_ps;

static void vers_count(const char *nm)
{
	int i;
	for (i = 0; i < g_nvers; i++)
		if (!strcmp(g_vers[i].name, nm)) {
			g_vers[i].n++;
			return;
		}
	if (g_nvers < 16) {
		ga_san(g_vers[g_nvers].name, sizeof(g_vers[0].name), nm, 23, 0);
		g_vers[g_nvers].n = 1;
		g_nvers++;
	}
}

static int ga_name_ok(const char *s, size_t len)
{
	size_t j;
	if (len == 0 || len >= GA_NM)
		return 0;
	for (j = 0; j < len; j++) {
		char c = s[j];
		if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '+' || c == '-'))
			return 0;
	}
	return 1;
}

/* mode 0 = 闭包库（收集 und、记已定义进域，pidx=1）；mode 1 = 系统提供库（只把已定义记进域，pidx 给定）。
 * 返回 NULL = ok；否则失败理由（ASCII 单词）。elf_err 通过 *eerr 报告。*/
static const char *ga_parse(struct lib *L, struct slib *S, const char *rpath, int mode, int pidx, int *eerr)
{
	int fd, i, nseg = 0, nsym_src = 0;
	struct stat st;
	u64 fsize, tot = 0;
	struct ehdr eh;
	struct phdr ph[64];
	struct seg sg[32];
	struct edyn dy[512];
	int ndyn = 0;
	u64 dyn_off = 0, dyn_sz = 0;
	u64 d_strtab = 0, d_symtab = 0, d_strsz = 0, d_hash = 0, d_gnu = 0, d_versym = 0, d_verneed = 0, d_vernum = 0;
	int has_relr = 0, has_arelr = 0, has_apacked = 0;
	u64 flags = 0, flags1 = 0;
	int64_t o;
	u64 nsyms = 0;
	u32 ndef = 0;
	u64 amax = 0;
	int tls = 0;
	struct { u64 off, sz; } notes[4];
	int nnotes = 0;
	struct { unsigned other; char name[24]; } vn[64];
	int nvn = 0;
	u32 und_beg = g_nund, und_cnt = 0, bad_sym = 0, nund_s = 0, nweak_s = 0;
	size_t k;

	*eerr = 0;
	g_ps.nneeded = 0;
#ifdef GA_SELFTEST
	if (g_fault_kind && g_fault_lib && mode == 0 && L && !strcmp(L->name, g_fault_lib)) {
		if (!strcmp(g_fault_kind, "segv"))
			raise(SIGSEGV);
		else if (!strcmp(g_fault_kind, "hang")) {
			/* 协作式卡住：闹钟只置标志，解析循环自己看 ga_late 退出 */
			while (!g_hit)
				sleep(1);
			return "deadline";
		} else if (!strcmp(g_fault_kind, "hardhang"))
			for (;;) /* 完全不看标志：只能靠第二次闹钟硬退出并给最小输出 */
				sleep(1);
	}
#endif
	fd = open(rpath, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return errno == EACCES ? "eacces" : "open";
	if (fstat(fd, &st) < 0 || !S_ISREG(st.st_mode)) {
		close(fd);
		return "notreg";
	}
	fsize = (u64)st.st_size;
	if (fsize < sizeof(eh) || ga_rd(fd, fsize, &tot, 0, &eh, sizeof(eh)) < 0) {
		close(fd);
		*eerr = 1;
		return "short";
	}
	if (memcmp(eh.ident, "\177ELF", 4) || eh.ident[4] != 2 || eh.ident[5] != 1 || eh.machine != 183) {
		close(fd);
		*eerr = 1;
		return (memcmp(eh.ident, "\177ELF", 4) ? "notelf" : "arch");
	}
	if (eh.phentsize != 56 || eh.phnum == 0 || eh.phnum > 64 || eh.phoff > fsize || (u64)eh.phnum * 56 > fsize - eh.phoff ||
	    ga_rd(fd, fsize, &tot, eh.phoff, ph, (size_t)eh.phnum * 56) < 0) {
		close(fd);
		*eerr = 1;
		return "phdr";
	}
	for (i = 0; i < eh.phnum; i++) {
		if (ph[i].type == PT_LOAD_) {
			if (nseg >= 32) {
				close(fd);
				return "many_load";
			}
			sg[nseg].va = ph[i].vaddr;
			sg[nseg].off = ph[i].offset;
			sg[nseg].fsz = ph[i].filesz;
			nseg++;
			if (ph[i].align > amax)
				amax = ph[i].align;
		} else if (ph[i].type == PT_TLS_)
			tls = 1;
		else if (ph[i].type == PT_NOTE_ && nnotes < 4) {
			notes[nnotes].off = ph[i].offset;
			notes[nnotes].sz = ph[i].filesz > 4096 ? 4096 : ph[i].filesz;
			nnotes++;
		} else if (ph[i].type == PT_DYNAMIC_) {
			dyn_off = ph[i].offset;
			dyn_sz = ph[i].filesz;
		}
	}
	if (dyn_sz == 0 || nseg == 0) {
		close(fd);
		return "no_dynamic";
	}
	ndyn = (int)(dyn_sz / 16 > 512 ? 512 : dyn_sz / 16);
	if (ga_rd(fd, fsize, &tot, dyn_off, dy, (size_t)ndyn * 16) < 0) {
		close(fd);
		return "dyn_range";
	}
	for (i = 0; i < ndyn; i++) {
		u64 v = dy[i].val;
		if (dy[i].tag == 0)
			break;
		switch (dy[i].tag) {
		case DT_STRTAB_: d_strtab = v; break;
		case DT_SYMTAB_: d_symtab = v; break;
		case DT_STRSZ_: d_strsz = v; break;
		case DT_HASH_: d_hash = v; break;
		case DT_GNU_HASH_: d_gnu = v; break;
		case DT_VERSYM_: d_versym = v; break;
		case DT_VERNEED_: d_verneed = v; break;
		case DT_VERNEEDNUM_: d_vernum = v; break;
		case DT_RELR_: case DT_RELRSZ_: has_relr = 1; break;
		case DT_ANDROID_RELR_: has_arelr = 1; break;
		case DT_ANDROID_REL_: case DT_ANDROID_RELA_: has_apacked = 1; break;
		case DT_FLAGS_: flags = v; break;
		case DT_FLAGS_1_: flags1 = v; break;
		default: break;
		}
	}
	if (!d_strtab || !d_strsz || d_strsz > GA_MAXSTR) {
		close(fd);
		return "no_dynstr";
	}
	if (!d_symtab) {
		close(fd);
		return "no_dynsym";
	}
	o = v2o(sg, nseg, d_strtab, d_strsz, fsize);
	if (o < 0) {
		close(fd);
		return "dynstr_range";
	}
	g_bstr = malloc((size_t)d_strsz + 1);
	if (!g_bstr || ga_rd(fd, fsize, &tot, (u64)o, g_bstr, (size_t)d_strsz) < 0) {
		close(fd);
		return "dynstr_read";
	}
	g_bstr[d_strsz] = 0;

	/* 动态符号个数：节头 -> DT_HASH -> DT_GNU_HASH */
	if (eh.shoff && eh.shentsize == 64 && eh.shnum > 0 && eh.shnum <= 128 && eh.shoff <= fsize && (u64)eh.shnum * 64 <= fsize - eh.shoff) {
		struct shdr sh[128];
		if (ga_rd(fd, fsize, &tot, eh.shoff, sh, (size_t)eh.shnum * 64) == 0)
			for (i = 0; i < eh.shnum; i++)
				if (sh[i].type == SHT_DYNSYM_ && sh[i].entsize == 24) {
					nsyms = sh[i].size / 24;
					nsym_src = 1;
					break;
				}
	}
	if (!nsym_src && d_hash) {
		o = v2o(sg, nseg, d_hash, 8, fsize);
		if (o >= 0) {
			u32 hh[2];
			if (ga_rd(fd, fsize, &tot, (u64)o, hh, 8) == 0) {
				nsyms = hh[1];
				nsym_src = 2;
			}
		}
	}
	if (!nsym_src && d_gnu) {
		o = v2o(sg, nseg, d_gnu, 16, fsize);
		if (o >= 0) {
			u32 hh[4];
			if (ga_rd(fd, fsize, &tot, (u64)o, hh, 16) == 0 && hh[0] > 0 && hh[0] <= 65536 && hh[2] <= 65536) {
				u32 nb = hh[0], so = hh[1], bl = hh[2], maxb = 0, j;
				u64 bo = (u64)o + 16 + (u64)bl * 8;
				u32 *bk = malloc((size_t)nb * 4);
				if (bk && ga_rd(fd, fsize, &tot, bo, bk, (size_t)nb * 4) == 0) {
					for (j = 0; j < nb; j++)
						if (bk[j] > maxb)
							maxb = bk[j];
					if (maxb < so)
						nsyms = so;
					else {
						u64 co = bo + (u64)nb * 4;
						u32 idx = maxb, w;
						int ok = 0;
						while (idx - so < GA_MAXSYM + 1) {
							if (ga_rd(fd, fsize, &tot, co + (u64)(idx - so) * 4, &w, 4) < 0)
								break;
							if (w & 1) {
								ok = 1;
								break;
							}
							idx++;
						}
						if (ok)
							nsyms = (u64)idx + 1;
					}
					if (nsyms)
						nsym_src = 3;
				}
				free(bk);
			}
		}
	}
	if (!nsym_src || nsyms == 0) {
		close(fd);
		return "no_dynsym";
	}
	if (nsyms > GA_MAXSYM) {
		close(fd);
		return "dynsym_big";
	}
	o = v2o(sg, nseg, d_symtab, nsyms * 24, fsize);
	if (o < 0) {
		close(fd);
		return "dynsym_range";
	}
	g_bsym = malloc((size_t)nsyms * 24);
	if (!g_bsym || ga_rd(fd, fsize, &tot, (u64)o, g_bsym, (size_t)nsyms * 24) < 0) {
		close(fd);
		return "dynsym_read";
	}
	/* 版本 */
	if (mode == 0 && d_verneed && d_vernum) {
		u64 off = d_verneed;
		u64 nn = d_vernum > 64 ? 64 : d_vernum;
		u64 j;
		o = v2o(sg, nseg, d_verneed, 16, fsize);
		(void)off;
		if (o >= 0) {
			u64 cur = (u64)o;
			for (j = 0; j < nn; j++) {
				unsigned char vb[16];
				u32 cnt, aux, next, a;
				if (ga_rd(fd, fsize, &tot, cur, vb, 16) < 0)
					break;
				cnt = (u32)(vb[2] | (vb[3] << 8));
				aux = le32(vb + 8);
				next = le32(vb + 12);
				{
					u64 ac = cur + aux;
					for (a = 0; a < cnt && a < 16 && nvn < 64; a++) {
						unsigned char ab[16];
						u32 nm, anext;
						if (ga_rd(fd, fsize, &tot, ac, ab, 16) < 0)
							break;
						nm = le32(ab + 8);
						anext = le32(ab + 12);
						vn[nvn].other = (unsigned)(ab[6] | (ab[7] << 8));
						if (nm < d_strsz)
							ga_san(vn[nvn].name, sizeof(vn[0].name), g_bstr + nm, 23, 0);
						else
							memcpy(vn[nvn].name, "?", 2);
						nvn++;
						if (!anext)
							break;
						ac += anext;
					}
				}
				if (!next)
					break;
				cur += next;
			}
		}
		if (nvn && d_versym) {
			o = v2o(sg, nseg, d_versym, nsyms * 2, fsize);
			if (o >= 0) {
				g_bver = malloc((size_t)nsyms * 2);
				if (g_bver && ga_rd(fd, fsize, &tot, (u64)o, g_bver, (size_t)nsyms * 2) < 0) {
					free(g_bver);
					g_bver = NULL;
				}
			}
		}
	}
	/* 符号 */
	for (k = 1; k < (size_t)nsyms; k++) {
		struct esym s;
		const char *nm;
		size_t len;
		unsigned bind, type;
		memcpy(&s, g_bsym + k * 24, 24);
		bind = s.info >> 4;
		type = s.info & 15;
		if (s.name == 0 || (bind != 1 && bind != 2))
			continue;
		if (s.name >= d_strsz) {
			bad_sym++;
			continue;
		}
		nm = g_bstr + s.name;
		len = strlen(nm);
		if (len == 0 || len > 256) {
			bad_sym++;
			continue;
		}
		if (s.shndx == 0) { /* 未定义 */
			u64 h;
			u32 off;
			if (mode != 0)
				continue;
			if (g_nund >= GA_MAXUND || g_nnames + len + 1 > GA_NAMEPOOL) {
				if (g_nund >= GA_MAXUND)
					g_und_over = 1;
				if (g_nund >= GA_MAXUND) {
					bad_sym++;
					continue;
				}
				off = 0;
			} else {
				off = g_nnames;
				memcpy(g_names + g_nnames, nm, len + 1);
				g_nnames += (u32)(len + 1);
			}
			h = ga_fnv(nm, len);
			g_und[g_nund].h = h;
			g_und[g_nund].noff = off;
			g_und[g_nund].weak = (uint8_t)(bind == 2);
			g_und[g_nund].ver = 0;
			if (g_bver && bind == 1) {
				unsigned vi = (unsigned)(g_bver[k * 2] | (g_bver[k * 2 + 1] << 8)) & 0x7fff;
				int q;
				if (vi >= 2)
					for (q = 0; q < nvn; q++)
						if (vn[q].other == vi) {
							vers_count(vn[q].name);
							g_und[g_nund].ver = (uint16_t)(q + 1);
							break;
						}
			}
			g_nund++;
			und_cnt++;
			if (bind == 1)
				nund_s++;
			else
				nweak_s++;
		} else if (type == 0 || type == 1 || type == 2 || type == 6 || type == 10) {
			dom_add(ga_fnv(nm, len), pidx);
			ndef++;
		}
	}
	/* DT_NEEDED（只闭包库要） */
	if (mode == 0)
		for (i = 0; i < ndyn; i++) {
			if (dy[i].tag == 0)
				break;
			if (dy[i].tag == DT_NEEDED_ && dy[i].val < d_strsz && g_ps.nneeded < 48) {
				const char *nm = g_bstr + dy[i].val;
				size_t len = strlen(nm);
				if (ga_name_ok(nm, len)) {
					memcpy(g_ps.needed[g_ps.nneeded], nm, len + 1);
					g_ps.nneeded++;
				}
			}
		}
	/* .note.android.ident */
	for (i = 0; i < nnotes && mode == 0; i++) {
		unsigned char nb[4096];
		size_t n = (size_t)notes[i].sz, p = 0;
		if (n < 12 || ga_rd(fd, fsize, &tot, notes[i].off, nb, n) < 0)
			continue;
		while (p + 12 <= n) {
			u32 namesz = le32(nb + p), descsz = le32(nb + p + 4), type = le32(nb + p + 8);
			size_t np, dp;
			p += 12;
			if (namesz > n || descsz > n)
				break;
			np = p;
			p += ((size_t)namesz + 3) & ~(size_t)3;
			dp = p;
			p += ((size_t)descsz + 3) & ~(size_t)3;
			if (p > n)
				break;
			if (namesz == 8 && memcmp(nb + np, "Android\0", 8) == 0 && type == 1 && descsz >= 4) {
				L->note = (int)le32(nb + dp);
				break;
			}
		}
	}
	close(fd);
	if (mode == 0) {
		L->parsed = 1;
		L->tls = (uint8_t)tls;
		L->align = amax;
		L->bindnow = (uint8_t)((flags & 8) || (flags1 & 1));
		L->relr = has_relr ? 's' : has_arelr ? 'a' : has_apacked ? 'p' : '-';
		L->ndef = ndef;
		L->und = nund_s;
		L->weak = nweak_s;
		L->bad_sym = bad_sym;
		L->ubeg = und_beg;
		L->ucnt = und_cnt;
	} else if (S) {
		S->ndef = ndef;
		S->parsed = 1;
	}
	return NULL;
}

static void ga_free_bufs(void)
{
	free(g_bstr);
	free(g_bsym);
	free(g_bver);
	g_bstr = NULL;
	g_bsym = g_bver = NULL;
}

static const char *ga_parse_guarded(struct lib *L, struct slib *S, const char *rpath, int mode, int pidx, int *eerr)
{
	const char *r;
	u32 und0 = g_nund;
	if (sigsetjmp(g_jb, 1) == 0) {
		g_guard = 1;
		r = ga_parse(L, S, rpath, mode, pidx, eerr);
		g_guard = 0;
	} else {
		g_guard = 0;
		g_nund = und0;
		*eerr = 0;
		r = g_hit ? "deadline" : "fault";
	}
	ga_free_bufs();
	if (r && mode == 0)
		g_nund = und0;
	return r;
}

/* ---------------- 信号 ---------------- */
static void ga_wr_min(void)
{
	char t[200];
	char *p = t;
	static const char a[] = "G0 FAIL lib.abi.sum reason=deadline\nG0 done checks=1 pass=0 fail=1 skip=0\n";
	memcpy(p, a, sizeof(a) - 1);
	ga_wr(t, sizeof(a) - 1);
}

/* 闹钟只置标志（解析循环 / 库之间用 ga_late 轮询，协作退出）；不能在信号处理里 siglongjmp：打断 malloc / free 时锁可能没放，之后的分配会死锁。
 * 第二次闹钟（+2 秒）才硬退出并给最小输出 */
static void ga_on_alarm(int sig)
{
	(void)sig;
	g_hit++;
	if (g_hit >= 2) {
		ga_wr_min();
		_exit(0);
	}
	alarm(2);
}

static void ga_on_segv(int sig)
{
	(void)sig;
	if (g_guard)
		siglongjmp(g_jb, 1);
	ga_wr_min();
	_exit(0);
}

/* ---------------- 汇总 ---------------- */
static int cmp_lib(const void *a, const void *b)
{
	const struct lib *x = &g_lib[*(const int *)a], *y = &g_lib[*(const int *)b];
	int c = strcmp(x->name, y->name);
	return c ? c : strcmp(x->path, y->path);
}

static int sl_prio(const struct slib *s)
{
	switch (s->cls) {
	case 'c': return 0;
	case 'm': return 1;
	case 'd': return 2;
	case 'x': return 3;
	default: return 4;
	}
}
static int cmp_sl(const void *a, const void *b)
{
	const struct slib *x = a, *y = b;
	int px = sl_prio(x), py = sl_prio(y);
	if (px != py)
		return px - py;
	return strcmp(x->name, y->name);
}

static int cmp_u64(const void *a, const void *b)
{
	u64 x = *(const u64 *)a, y = *(const u64 *)b;
	return x < y ? -1 : x > y;
}

static int g_intro_miss; /* 最近一次 intro_api 没在表里找到（退回 21） */
static int intro_api(const char *name, int ll)
{
	int lo = 0, hi = GA_INTRO_N;
	while (lo < hi) {
		int mid = (lo + hi) / 2;
		if (strcmp(GA_INTRO[mid].name, name) < 0)
			lo = mid + 1;
		else
			hi = mid;
	}
	for (; lo < GA_INTRO_N && !strcmp(GA_INTRO[lo].name, name); lo++)
		if (GA_INTRO[lo].lib == ll)
			return GA_INTRO[lo].api;
	g_intro_miss = 1;
	return 21;
}

static int better(int api, const char *nm, int cur, const char *curnm)
{
	return api > cur || (api == cur && (!curnm[0] || strcmp(nm, curnm) < 0));
}

/* 简单计数表 */
struct kv {
	long long k;
	u32 n;
};
static void kv_add(struct kv *t, int *nt, int cap, long long k)
{
	int i;
	for (i = 0; i < *nt; i++)
		if (t[i].k == k) {
			t[i].n++;
			return;
		}
	if (*nt < cap) {
		t[*nt].k = k;
		t[*nt].n = 1;
		(*nt)++;
	}
}
static int cmp_kv(const void *a, const void *b)
{
	const struct kv *x = a, *y = b;
	if (x->n != y->n)
		return x->n > y->n ? -1 : 1;
	return x->k > y->k ? -1 : x->k < y->k;
}
static void kv_fmt(char *out, size_t cap, struct kv *t, int nt, int none_key)
{
	int i;
	size_t n = 0;
	out[0] = 0;
	qsort(t, (size_t)nt, sizeof(t[0]), cmp_kv);
	for (i = 0; i < nt && i < 8 && n + 24 < cap; i++) {
		if (t[i].k == none_key)
			n += (size_t)snprintf(out + n, cap - n, "%snone:%u", n ? "," : "", t[i].n);
		else
			n += (size_t)snprintf(out + n, cap - n, "%s%lld:%u", n ? "," : "", t[i].k, t[i].n);
	}
	if (!n)
		memcpy(out, "-", 2);
}

struct be {
	u64 h;
	u32 users, first;
};
static int cmp_be(const void *a, const void *b)
{
	const struct be *x = a, *y = b;
	return x->h < y->h ? -1 : x->h > y->h;
}
static u64 hset48(u64 *a, size_t n, int bits40)
{
	/* a 已升序去重；每个 40 位值按 5 字节大端拼接再 FNV-1a 64 */
	u64 h = 0xcbf29ce484222325ULL;
	size_t i;
	int b;
	for (i = 0; i < n; i++)
		for (b = 4; b >= 0; b--) {
			h ^= (a[i] >> (8 * b)) & 0xff;
			h *= 0x100000001b3ULL;
		}
	return bits40 ? (h & 0xFFFFFFFFFFULL) : (h & 0xFFFFFFFFFFFFULL);
}

#ifdef GA_P2
static u64 *g_ref;
static u32 g_nref;
static int ga_load_ref(const char *path)
{
	unsigned char hd[8];
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	u32 n;
	if (fd < 0)
		return -1;
	if (read(fd, hd, 8) != 8 || memcmp(hd, "ABIR", 4)) {
		close(fd);
		return -1;
	}
	n = le32(hd + 4);
	if (n == 0 || n > 4000000u) {
		close(fd);
		return -1;
	}
	g_ref = malloc((size_t)n * 8);
	if (!g_ref || read(fd, g_ref, (size_t)n * 8) != (ssize_t)n * 8) {
		close(fd);
		free(g_ref);
		g_ref = NULL;
		return -1;
	}
	close(fd);
	g_nref = n;
	return (int)n;
}
static int ref_has(u64 h10)
{
	u32 lo = 0, hi = g_nref;
	while (lo < hi) {
		u32 m = (lo + hi) / 2;
		if (g_ref[m] < h10)
			lo = m + 1;
		else
			hi = m;
	}
	return lo < g_nref && g_ref[lo] == h10;
}
#endif

static char g_lnbuf[GA_LIBLINES][560];
static char g_f5buf[60][560];
static char g_unbuf[40][560];
#ifdef GA_P2
static char g_missbuf[40][560];
static int g_nmiss;
#endif
static int g_nf5, g_nun;

static void fmt_lib_line(int idx /* 在排序里的 0 起序号 */, struct lib *L, char *out, size_t cap)
{
	char nm[48];
	ga_san(nm, sizeof(nm), L->name, 40, 0);
	if (!L->parsed) {
		snprintf(out, cap, "G0 INFO lib.abi.lib.%03d n=%s sz=%llu bad=%s", idx + 1, nm, (ull)L->size, L->reason[0] ? L->reason : "unknown");
		return;
	}
	{
		char note[12];
		if (L->note >= 0)
			snprintf(note, sizeof(note), "%d", L->note);
		else
			memcpy(note, "-", 2);
		snprintf(out, cap, "G0 INFO lib.abi.lib.%03d n=%s sz=%llu note=%s ll=%u relr=%c tls=%d al=%llu und=%u sys=%u unres=%u weak=%u h=%012llx", idx + 1,
			 nm, (ull)L->size, note, L->ll, L->relr, L->tls, (ull)L->align, L->und, L->sys, L->unres, L->weak, (ull)L->hset);
#ifdef GA_P2
		if (g_nref) {
			size_t n = strlen(out);
			snprintf(out + n, cap - n, " miss=%u", L->miss);
		}
#endif
	}
}

int main(int argc, char **argv)
{
	const char *maps = NULL, *refp = NULL;
	u64 budget = 15000;
	int i, j, nord = 0, ord[GA_MAXF];
	u32 u;
	char rb[300];
	struct sigaction sa;
	static char altstk[65536];
	stack_t ss;
	int ntotal = 0, nparsed = 0, nbad = 0, nelf = 0;
	int src_n[3] = { 0, 0, 0 };
	u64 bytes = 0;
	u32 sys_und_total = 0, tot_unres = 0, unres_libs = 0, tot_weak = 0, sys_und_unique = 0, tot_bad_sym = 0;
	int ll_max = 21;
	u32 ll_unk_n = 0; /* LL-NDK 提供者的符号里不在 NDK 公开表（abi_intro.h）里的个数：这些按 21 记，ll_max 因此只是下界 */
	char ll_by[48] = "";
	int relr_s = 0, relr_a = 0, relr_p = 0, tls_n = 0, bindnow_n = 0;
	struct kv notes[16], als[16];
	int nnotes = 0, nals = 0;
	u32 uniq_cls[5] = { 0, 0, 0, 0, 0 };
	int ntrunc_libs = 0;
	u32 stamp = 0;
	const char *reason = NULL;

#ifdef GA_SELFTEST
	if (argc >= 2 && !strcmp(argv[1], "--selftest-hash")) {
		static const struct { const char *s, *h; } V[] = { { "", "cbf29ce484222325" }, { "a", "af63dc4c8601ec8c" }, { "foobar", "85944171f73967e8" } };
		int bad = 0;
		for (i = 0; i < 3; i++) {
			char t[24];
			snprintf(t, sizeof(t), "%016llx", (ull)ga_fnv(V[i].s, strlen(V[i].s)));
			printf("%s %s %s\n", V[i].s, t, strcmp(t, V[i].h) ? "BAD" : "ok");
			bad |= strcmp(t, V[i].h) != 0;
		}
		printf("intro=%d ndk=%s\n", (int)GA_INTRO_N, GA_INTRO_NDK);
		return bad;
	}
	g_fault_kind = getenv("GA_FAULT");
	if (g_fault_kind) {
		static char fb[96];
		char *c;
		snprintf(fb, sizeof(fb), "%s", g_fault_kind);
		c = strchr(fb, ':');
		if (c) {
			*c = 0;
			g_fault_lib = c + 1;
			g_fault_kind = fb;
		} else
			g_fault_kind = NULL;
	}
#endif
	if (argc >= 2)
		maps = argv[1];
	for (i = 2; i < argc; i++) {
		if (!strncmp(argv[i], "--ref=", 6))
			refp = argv[i] + 6;
		else if (argv[i][0] >= '0' && argv[i][0] <= '9')
			budget = (u64)strtoull(argv[i], NULL, 10);
	}
	{
		u64 lo = 3000;
#ifdef GA_SELFTEST
		lo = 1000;
#endif
		if (budget < lo)
			budget = lo;
		if (budget > 20000)
			budget = 20000;
	}
	g_t0 = ga_now_ms();
	g_soft_ms = budget * 85 / 100;
	ss.ss_sp = altstk;
	ss.ss_size = sizeof(altstk);
	ss.ss_flags = 0;
	sigaltstack(&ss, NULL);
	memset(&sa, 0, sizeof(sa));
	sa.sa_handler = ga_on_segv;
	sa.sa_flags = SA_ONSTACK | SA_NODEFER;
	sigemptyset(&sa.sa_mask);
	sigaction(SIGSEGV, &sa, NULL);
	sigaction(SIGBUS, &sa, NULL);
	sa.sa_handler = ga_on_alarm;
	sigaction(SIGALRM, &sa, NULL);
	alarm((unsigned)((budget + 999) / 1000));

	if (argc < 2) {
		ga_line(1, "lib.abi.sum", "reason=args");
		ga_flush();
		return 0;
	}
#ifdef GA_P2
	if (refp && ga_load_ref(refp) < 0) {
		ga_line(1, "lib.abi.ref", "reason=bad_ref");
		refp = NULL;
	}
#else
	(void)refp;
#endif

	/* ---- 闭包 ---- */
	lf_load_maps(maps);
	for (i = 0; i < (int)(sizeof(LF_STATIC) / sizeof(LF_STATIC[0])); i++)
		lf_add(LF_STATIC[i], 1, 0);
#ifdef __ANDROID__
	{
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
				snprintf(path, sizeof(path), "/vendor/lib64/egl/libEGL_%s.so", v);
				lf_add(path, 1, 0);
				snprintf(path, sizeof(path), "/vendor/lib64/egl/libGLESv2_%s.so", v);
				lf_add(path, 1, 0);
			} else {
				snprintf(path, sizeof(path), "/vendor/lib64/hw/vulkan.%s.so", v);
				lf_add(path, 1, 0);
			}
		}
	}
#endif
	for (i = 0; i < g_nlib; i++) {
		struct lib *L = &g_lib[i];
		struct stat stt;
		const char *rp = ga_real(L->path, rb, sizeof(rb)), *why;
		int eerr = 0;
		if (stat(rp, &stt) < 0) {
			L->exist = (errno != ENOENT && errno != ENOTDIR);
			if (L->exist) {
				L->bad = 1;
				snprintf(L->reason, sizeof(L->reason), "stat_%s", errno == EACCES ? "eacces" : "err");
			}
			continue;
		}
		L->exist = 1;
		L->size = (u64)stt.st_size;
		if (ga_late()) {
			L->bad = 1;
			snprintf(L->reason, sizeof(L->reason), "deadline");
			continue;
		}
		why = ga_parse_guarded(L, NULL, rp, 0, 1, &eerr);
		if (why) {
			L->bad = 1;
			L->elf_err = (uint8_t)eerr;
			snprintf(L->reason, sizeof(L->reason), "%s", why);
			continue;
		}
		if (L->depth >= 3)
			continue;
		for (j = 0; j < g_ps.nneeded; j++) {
			char path[160];
			if (!lf_resolve(g_ps.needed[j], path, sizeof(path))) {
				unres_note(g_ps.needed[j]);
				continue;
			}
			if (!strncmp(path, "/vendor/", 8) || !strncmp(path, "/odm/", 5))
				lf_add(path, 2, L->depth + 1);
			else
				sl_note(g_ps.needed[j], path);
		}
	}
	/* libc / libm / libdl 总是系统提供方（链接器隐式依赖） */
	{
		static const char *const IMPL[] = { "libc.so", "libm.so", "libdl.so" };
		for (j = 0; j < 3; j++) {
			char path[160];
			if (lf_resolve(IMPL[j], path, sizeof(path)) && strncmp(path, "/vendor/", 8) && strncmp(path, "/odm/", 5))
				sl_note(IMPL[j], path);
		}
	}
	qsort(g_sl, (size_t)g_nsl, sizeof(g_sl[0]), cmp_sl);
	for (i = 0; i < g_nsl; i++) {
		int eerr = 0;
		const char *why;
		if (ga_late()) {
			g_sys_bad++;
			continue;
		}
		why = ga_parse_guarded(NULL, &g_sl[i], ga_real(g_sl[i].path, rb, sizeof(rb)), 1, 2 + i, &eerr);
		if (why)
			g_sys_bad++;
	}

	/* ---- 排序 ---- */
	for (i = 0; i < g_nlib; i++)
		if (g_lib[i].exist)
			ord[nord++] = i;
	qsort(ord, (size_t)nord, sizeof(ord[0]), cmp_lib);
	for (i = 0; i < nord; i++)
		g_lib[ord[i]].rank = i + 1;

	/* ---- 第二遍：对域 / 系统提供库逐库统计 ---- */
	for (i = 0; i < nord; i++) {
		struct lib *L = &g_lib[ord[i]];
		u64 *hs = NULL;
		size_t nhs = 0;
		u32 un_names[256], nun_names = 0;
		struct { int api; u32 noff; } top[5];
		int ntop = 0;
		if (!L->parsed)
			continue;
		if (L->src < 3)
			src_n[L->src]++;
		hs = malloc((size_t)(L->ucnt + 1) * sizeof(u64));
		stamp++;
		for (u = 0; u < L->ucnt; u++) {
			struct und *e = &g_und[L->ubeg + u];
			const struct dom *d;
			const char *nm = e->noff ? g_names + e->noff : "?";
			struct slib *S;
			int api = 21, ll;
			struct used *us;
			if (e->weak)
				continue;
			d = dom_find(e->h);
			if (!d) {
				L->unres++;
				if (nun_names < 256)
					un_names[nun_names++] = e->noff;
				if (g_nun < 40) {
					char sn[72], ln[48];
					ga_san(sn, sizeof(sn), nm, 60, 1);
					ga_san(ln, sizeof(ln), L->name, 40, 0);
					snprintf(g_unbuf[g_nun], sizeof(g_unbuf[0]), "G0 INFO lib.abi.un.%03d lib=%s sym=%s", g_nun + 1, ln, sn);
					g_nun++;
				}
				continue;
			}
			if (d->pidx < 2)
				continue;
			S = &g_sl[d->pidx - 2];
			L->sys++;
			sys_und_total++;
			ll = S->ll;
			if (ll != 0xff) {
				g_intro_miss = 0;
				api = intro_api(nm, ll);
				ll_unk_n += g_intro_miss;
				if (better(api, nm, (int)L->ll, L->ll_by)) {
					L->ll = (u32)api;
					ga_san(L->ll_by, sizeof(L->ll_by), nm, 40, 0);
				}
				if (api > 21 && better(api, nm, (int)S->lla ? (int)S->lla : 21, S->llby)) {
					S->lla = (u32)api;
					ga_san(S->llby, sizeof(S->llby), nm, 40, 0);
				}
				if (api >= 22) {
					int q;
					for (q = 0; q < ntop; q++)
						if (top[q].noff == e->noff)
							break;
					if (q == ntop) {
						int pos = ntop < 5 ? ntop : 5;
						while (pos > 0 && (top[pos - 1].api < api || (top[pos - 1].api == api && strcmp(g_names + top[pos - 1].noff, nm) > 0)))
							pos--;
						if (pos < 5) {
							int m;
							for (m = (ntop < 5 ? ntop : 4); m > pos; m--)
								top[m] = top[m - 1];
							top[pos].api = api;
							top[pos].noff = e->noff;
							if (ntop < 5)
								ntop++;
						}
					}
				}
			}
			if (S->stamp != stamp) {
				S->stamp = stamp;
				S->users++;
			}
			us = used_up(e->h, d->pidx, L->rank);
			if (us) {
				if (us->last != stamp) {
					us->last = stamp;
					if (us->users < 255)
						us->users++;
				}
			}
			hs[nhs++] = e->h & 0xFFFFFFFFFFULL;
#ifdef GA_P2
			if (g_nref && !ref_has(e->h & 0xFFFFFFFFFFULL)) {
				L->miss++;
				if (g_nmiss < 40) {
					char sn[72], ln[48];
					ga_san(sn, sizeof(sn), nm, 60, 1);
					ga_san(ln, sizeof(ln), L->name, 40, 0);
					snprintf(g_missbuf[g_nmiss], sizeof(g_missbuf[0]), "G0 INFO lib.abi.miss.%03d lib=%s sym=%s", g_nmiss + 1, ln, sn);
					g_nmiss++;
				}
			}
#endif
		}
		qsort(hs, nhs, sizeof(u64), cmp_u64);
		{
			size_t w = 0, r;
			for (r = 0; r < nhs; r++)
				if (r == 0 || hs[r] != hs[r - 1])
					hs[w++] = hs[r];
			L->hset = hset48(hs, w, 0);
		}
		free(hs);
		/* 汇总 */
		nparsed++;
		bytes += L->size;
		if (L->note >= 0)
			kv_add(notes, &nnotes, 16, L->note);
		else
			kv_add(notes, &nnotes, 16, -1);
		kv_add(als, &nals, 16, (long long)L->align);
		if (L->relr == 's')
			relr_s++;
		else if (L->relr == 'a')
			relr_a++;
		else if (L->relr == 'p')
			relr_p++;
		tls_n += L->tls;
		bindnow_n += L->bindnow;
		tot_unres += L->unres;
		unres_libs += L->unres > 0;
		tot_weak += L->weak;
		tot_bad_sym += L->bad_sym;
		if (better((int)L->ll, L->ll_by, ll_max, ll_by) && L->ll_by[0]) {
			ll_max = (int)L->ll;
			memcpy(ll_by, L->ll_by, sizeof(ll_by));
		}
		/* f5 */
		if ((L->unres > 0 || L->ll >= 29) && g_nf5 < 60) {
			char u5[200] = "", s5[200] = "", ln[48];
			size_t un = 0, sn = 0;
			int q;
			/* u5：字典序前 5 个（去重） */
			{
				const char *arr[256];
				u32 m, na = 0;
				int pass_;
				for (m = 0; m < nun_names; m++)
					arr[na++] = un_names[m] ? g_names + un_names[m] : "?";
				for (pass_ = 0; pass_ < 5 && (u32)pass_ < na; pass_++) {
					u32 b = (u32)pass_;
					for (m = (u32)pass_ + 1; m < na; m++)
						if (strcmp(arr[m], arr[b]) < 0)
							b = m;
					{
						const char *t = arr[pass_];
						arr[pass_] = arr[b];
						arr[b] = t;
					}
					if (pass_ == 0 || strcmp(arr[pass_], arr[pass_ - 1]) != 0) {
						char t[40];
						ga_san(t, sizeof(t), arr[pass_], 28, 1);
						un += (size_t)snprintf(u5 + un, sizeof(u5) - un, "%s%s", un ? "," : "", t);
					}
				}
			}
			for (q = 0; q < ntop; q++) {
				char t[40];
				ga_san(t, sizeof(t), g_names + top[q].noff, 28, 1);
				sn += (size_t)snprintf(s5 + sn, sizeof(s5) - sn, "%s%s", sn ? "," : "", t);
			}
			ga_san(ln, sizeof(ln), L->name, 40, 0);
			snprintf(g_f5buf[g_nf5], sizeof(g_f5buf[0]), "G0 INFO lib.abi.f5.%03d n=%s u5=%s s5=%s", L->rank, ln, un ? u5 : "-", sn ? s5 : "-");
			if (strlen(g_f5buf[g_nf5]) > GA_LINE_MAX) { /* 先缩 s5，再缩 u5 */
				if (ntop > 3) {
					char t[40];
					size_t m2 = 0;
					int q2;
					s5[0] = 0;
					for (q2 = 0; q2 < 3; q2++) {
						ga_san(t, sizeof(t), g_names + top[q2].noff, 28, 1);
						m2 += (size_t)snprintf(s5 + m2, sizeof(s5) - m2, "%s%s", m2 ? "," : "", t);
					}
					snprintf(g_f5buf[g_nf5], sizeof(g_f5buf[0]), "G0 INFO lib.abi.f5.%03d n=%s u5=%s s5=%s", L->rank, ln, un ? u5 : "-", m2 ? s5 : "-");
				}
			}
			g_nf5++;
		}
		(void)sys_und_unique;
	}
	for (i = 0; i < nord; i++) {
		struct lib *L = &g_lib[ord[i]];
		ntotal++;
		if (L->bad) {
			nbad++;
			if (L->elf_err)
				nelf++;
		}
	}
	/* 汇总：used 表 */
	for (u = 0; u < (1u << GA_USED_BITS); u++) {
		const struct used *us = &g_used[u];
		int k;
		if (!us->h)
			continue;
		sys_und_unique++;
		switch (g_sl[us->pidx - 2].cls) {
		case 'c': k = 0; break;
		case 'x': k = 1; break;
		case 'm': k = 2; break;
		case 'd': k = 3; break;
		default: k = 4; break;
		}
		uniq_cls[k]++;
		g_sl[us->pidx - 2].uniq++;
	}
	if (nord > GA_LIBLINES)
		ntrunc_libs = nord - GA_LIBLINES;

	/* ---- 判决行 ---- */
	if (g_hit)
		reason = "deadline";
	else if (ntotal == 0)
		reason = "no_closure";
	else if (nparsed < 1)
		reason = "none_parsed";
	else if (nbad > 0)
		reason = "bad_libs";
	else if (g_dropped_files > 0 || ntrunc_libs > 0)
		reason = "truncated";
	{
		char sb[160];
		int n;
#ifdef GA_P2
		char rf[16];
		if (g_nref)
			snprintf(rf, sizeof(rf), "%u", g_nref);
		else
			memcpy(rf, "none", 5);
#else
		const char *rf = "none";
#endif
		n = snprintf(sb, sizeof(sb), "total=%d parsed=%d bad=%d elf_err=%d bytes=%llu src_maps=%d src_static=%d src_needed=%d sys_libs=%d sys_unres_libs=%d ms=%llu intro=%d ref=%s", ntotal,
			     nparsed, nbad, nelf, (ull)bytes, src_n[0], src_n[1], src_n[2], g_nsl, g_nunresnm, (ull)(ga_now_ms() - g_t0), (int)GA_INTRO_N, rf);
		(void)n;
		if (reason)
			ga_line(1, "lib.abi.sum", "%s reason=%s", sb, reason);
		else
			ga_line(0, "lib.abi.sum", "%s", sb);
	}
	ga_line(2, "lib.abi.sum", "bad_sym=%u dom_n=%u dom_over=%d und_n=%u und_over=%d used_over=%d sys_bad=%d truncated_libs=%d dropped_files=%d", tot_bad_sym, g_dom_n,
		g_dom_over, g_nund, g_und_over, g_used_over, g_sys_bad, ntrunc_libs, g_dropped_files);
	{
		char nh[96], ah[96];
		kv_fmt(nh, sizeof(nh), notes, nnotes, -1);
		kv_fmt(ah, sizeof(ah), als, nals, -2);
		/* ll_max 只是下界：表里只有 NDK 公开的 LL-NDK 符号（api>=22 才有区别）；不在表里的 / 私有 bionic 符号按 21 记。ll_max=21 时 ll_by 没有意义（只是字典序最小的符号），写 - */
		ga_line(2, "lib.abi.sum2", "note_hist=%s ll_max=%d ll_by=%s relr_std=%d relr_android=%d apacked=%d tls=%d", nh, ll_max,
			(ll_max > 21 && ll_by[0]) ? ll_by : "-", relr_s, relr_a, relr_p, tls_n);
		ga_line(2, "lib.abi.sum2", "ll_basis=ndk_public_only ll_unk=%u", ll_unk_n);
		ga_line(2, "lib.abi.sum2", "al_hist=%s bind_now=%d unres_phone=%u unres_libs=%u weak_und=%u", ah, bindnow_n, tot_unres, unres_libs, tot_weak);
	}
	{
		char vb[160];
		size_t n = 0;
		int q;
		struct vers tv[16];
		memcpy(tv, g_vers, sizeof(tv));
		for (q = 0; q < g_nvers; q++) { /* 选择排序：按 n 降序 */
			int b = q, z;
			for (z = q + 1; z < g_nvers; z++)
				if (tv[z].n > tv[b].n)
					b = z;
			if (b != q) {
				struct vers t = tv[q];
				tv[q] = tv[b];
				tv[b] = t;
			}
		}
		vb[0] = 0;
		for (q = 0; q < g_nvers && q < 6; q++)
			n += (size_t)snprintf(vb + n, sizeof(vb) - n, "%s%s:%u", n ? "," : "", tv[q].name, tv[q].n);
		if (!n)
			memcpy(vb, "-", 2);
		ga_line(2, "lib.abi.sum3", "sys_und_total=%u sys_und_unique=%u by_prov=c:%u,x:%u,m:%u,d:%u,o:%u vers=%s", sys_und_total, sys_und_unique, uniq_cls[0],
			uniq_cls[1], uniq_cls[2], uniq_cls[3], uniq_cls[4], vb);
	}
	/* prov.NN */
	{
		int pord[GA_MAXSYS], np = 0, q;
		for (i = 0; i < g_nsl; i++)
			if (g_sl[i].uniq > 0)
				pord[np++] = i;
		for (q = 0; q < np; q++) { /* uniq 降序，同值按名字 */
			int b = q, z;
			for (z = q + 1; z < np; z++)
				if (g_sl[pord[z]].uniq > g_sl[pord[b]].uniq || (g_sl[pord[z]].uniq == g_sl[pord[b]].uniq && strcmp(g_sl[pord[z]].name, g_sl[pord[b]].name) < 0))
					b = z;
			if (b != q) {
				int t = pord[q];
				pord[q] = pord[b];
				pord[b] = t;
			}
		}
		for (q = 0; q < np && q < 24; q++) {
			struct slib *S = &g_sl[pord[q]];
			char nm[48], lla[16];
			ga_san(nm, sizeof(nm), S->name, 40, 0);
			if (S->ll != 0xff)
				snprintf(lla, sizeof(lla), "%u", S->lla ? S->lla : 21);
			else
				memcpy(lla, "-", 2);
			char pid[40];
			snprintf(pid, sizeof(pid), "lib.abi.prov.%02d", q + 1);
			ga_line(2, pid, "lib=%s dir=%s uniq=%u users=%u ll=%s ll_by=%s defined=%u", nm, S->dir ? "apex" : "sys", S->uniq, S->users, lla,
				(S->ll != 0xff && S->llby[0]) ? S->llby : "-", S->ndef);
		}
	}
	/* lib.NNN */
	for (i = 0; i < nord && i < GA_LIBLINES; i++)
		fmt_lib_line(i, &g_lib[ord[i]], g_lnbuf[i], sizeof(g_lnbuf[0]));
	for (i = 0; i < nord && i < GA_LIBLINES; i++)
		ga_raw(g_lnbuf[i]);
	for (i = 0; i < g_nf5; i++)
		ga_raw(g_f5buf[i]);
	for (i = 0; i < g_nun; i++)
		ga_raw(g_unbuf[i]);
#ifdef GA_P2
	for (i = 0; i < g_nmiss; i++)
		ga_raw(g_missbuf[i]);
#endif

	/* B 层 */
	{
		static const char CLS[4] = { 'c', 'x', 'm', 'd' };
		struct be *arr[4];
		size_t na[4] = { 0, 0, 0, 0 };
		int q;
		char hdr[4][128];
		int nl = 0;
		for (q = 0; q < 4; q++)
			arr[q] = malloc(((size_t)uniq_cls[q] + 1) * sizeof(struct be));
		for (u = 0; u < (1u << GA_USED_BITS); u++) {
			const struct used *us = &g_used[u];
			int k = -1;
			if (!us->h)
				continue;
			for (q = 0; q < 4; q++)
				if (g_sl[us->pidx - 2].cls == CLS[q])
					k = q;
			if (k < 0 || !arr[k])
				continue;
			arr[k][na[k]].h = us->h & 0xFFFFFFFFFFULL;
			arr[k][na[k]].users = us->users;
			arr[k][na[k]].first = us->first;
			na[k]++;
		}
		for (q = 0; q < 4; q++) {
			size_t w = 0, r;
			u64 *hv;
			if (!arr[q]) {
				na[q] = 0;
				continue;
			}
			qsort(arr[q], na[q], sizeof(struct be), cmp_be);
			for (r = 0; r < na[q]; r++) {
				if (w && arr[q][w - 1].h == arr[q][r].h) {
					arr[q][w - 1].users += arr[q][r].users;
					if (arr[q][r].first < arr[q][w - 1].first)
						arr[q][w - 1].first = arr[q][r].first;
				} else
					arr[q][w++] = arr[q][r];
			}
			na[q] = w;
			hv = malloc((w + 1) * sizeof(u64));
			for (r = 0; r < w; r++)
				hv[r] = arr[q][r].h;
			snprintf(hdr[q], sizeof(hdr[q]), "n=%zu h=%010llx chunks=%zu", w, (ull)hset48(hv, w, 1), (w + GA_PERLINE - 1) / GA_PERLINE);
			free(hv);
		}
		for (q = 0; q < 4; q++)
			if (na[q] || arr[q]) {
				char sid[32];
				snprintf(sid, sizeof(sid), "lib.abi.shs.%c", CLS[q]);
				ga_line(2, sid, "%s", hdr[q]);
			}
		(void)nl;
		/* 实际写出：此处生成 sh 行 */
		{
			int emitted = 0, dropped = 0;
			for (q = 0; q < 4; q++) {
				size_t r;
				int ln_no = 0;
				for (r = 0; r < na[q]; r += GA_PERLINE) {
					char e[GA_PERLINE * 16 + 8];
					size_t n = 0, z;
					for (z = r; z < r + GA_PERLINE && z < na[q]; z++)
						n += (size_t)snprintf(e + n, sizeof(e) - n, "%s%010llx%x%03x", z > r ? "," : "", (ull)arr[q][z].h, arr[q][z].users > 15 ? 15u : arr[q][z].users,
								      arr[q][z].first);
					ln_no++;
					if (emitted >= GA_BLINES) {
						dropped++;
						continue;
					}
					{
						char id[40];
						snprintf(id, sizeof(id), "lib.abi.sh.%c.%02d", CLS[q], ln_no);
						ga_line(2, id, "e=%s", e);
					}
					emitted++;
				}
			}
			if (dropped)
				ga_line(2, "lib.abi.sh.trunc", "dropped=%d", dropped);
		}
		for (q = 0; q < 4; q++)
			free(arr[q]);
	}
	ga_flush();
	return 0;
}
