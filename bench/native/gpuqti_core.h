/*
 * gpuqti_core.h - G0C (d) QTI mapper 句柄试验的纯 C 核心（host 可测，无 Android 依赖）。
 *
 * 内容：GraphicBuffer::flatten 头（13 个 int32 + numInts 个整数区）解析、整数分类（M I P G S s o）、
 * 确定性试验计划（<=150）、变异应用、试验文件（P / B / E 行）格式与解析、崩溃续跑规则、
 * 计数 -> 判决（权威实现在 Java 的 GpuVerdict.G0c；这里的 C 版只给 host 测试对拍，共享向量 tools/qti-vectors.txt）。
 * v118（g0cf）：使用级别分层（import / lock / gl）、GL 分阶段错误码、控制梯子（rung）行格式、可锁缓冲 Q 的固定图案、两遍（A / Q）判决合并、诊断规则。
 * 契约：android/docs/gpu-passthrough.md §14.9（G0C）与 §14.10（g0cf）。
 */
#ifndef GPUQTI_CORE_H
#define GPUQTI_CORE_H

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define GQ_U __attribute__((unused))
#define GQ_MAGIC 0x47423031u /* 'GB01' */
#define GQ_MAXINTS 4000
#define GQ_MAXPLAN 150
#define GQ_C0_R 64
#define GQ_C0_G 128
#define GQ_C0_B 191
#define GQ_C0_A 255
#define GQ_C0_RGBA ((uint32_t)(GQ_C0_R | (GQ_C0_G << 8) | (GQ_C0_B << 16) | ((uint32_t)GQ_C0_A << 24)))

/* ---------------- 使用级别（一次消费者运行里「导入之后」做什么） ----------------
 * IMPORT：只做 recv + describe + id（不碰 GL / lock）；LOCK：再对可锁缓冲 Q 做 CPU lock 读 8 个固定像素；
 * GLR / GLW：EGLImage + FBO 读回 C0（GLR 非对照试验只读、期望之前写进去的 C0；GLW 每个试验先自己清成 C0 再读）。 */
enum { GQ_UM_NONE, GQ_UM_IMPORT, GQ_UM_LOCK, GQ_UM_GLR, GQ_UM_GLW };
#define GQ_MODE_MASK 0xfu
#define GQ_MODE_VAR_SHIFT 4 /* 4..7 位：GL 变体（0 默认，1 MIN_FILTER=NEAREST，2 renderbuffer） */
#define GQ_MODE_QPLAN (1u << 8) /* 用 Q 的精简计划（只有 ctrl / magic / pid / id / 组） */
/* 判决里的「级别」：1 import 2 lock 3 gl */
enum { GQ_L_NONE, GQ_L_IMPORT, GQ_L_LOCK, GQ_L_GL };
static const char *const GQ_LV[] = { "-", "import", "lock", "gl" };
GQ_U static int gq_mode_level(int mode)
{
	switch (mode) {
	case GQ_UM_IMPORT: return GQ_L_IMPORT;
	case GQ_UM_LOCK: return GQ_L_LOCK;
	case GQ_UM_GLR:
	case GQ_UM_GLW: return GQ_L_GL;
	default: return GQ_L_NONE;
	}
}
GQ_U static const char *gq_mode_name(int mode)
{
	return mode == GQ_UM_IMPORT ? "imp" : mode == GQ_UM_LOCK ? "lock" : (mode == GQ_UM_GLR || mode == GQ_UM_GLW) ? "gl" : "-";
}

/* ---------------- GL / lock 使用的分阶段结果 ---------------- */
enum { GQ_S_OK, GQ_S_NOGL, GQ_S_IMG, GQ_S_TEX, GQ_S_FBO, GQ_S_CLEAR, GQ_S_READ, GQ_S_MISM, GQ_S_LOCK, GQ_NST };
static const char *const GQ_ST[GQ_NST] = { "ok", "nogl", "img", "tex", "fbo", "clear", "read", "mism", "lock" };
struct gq_glr {
	int st;            /* GQ_S_* */
	uint32_t egl, gl;  /* eglGetError() / glGetError()；fbo 阶段 gl 放 glCheckFramebufferStatus 的值；lock 阶段 gl 放 |rc| */
	uint32_t px[3];    /* 读回：中心 / 左上 / 右下（RGBA 字节小端打包）；没读到的是 0 且 npx 小于 3 */
	int npx;
	int ms;
};

/* 对 C0 的像素比较：每个通道容差 2（浮点清屏 -> 8 位量化 / 驱动取整差异），4 个通道都要在容差内 */
GQ_U static int gq_px_match(uint32_t a, uint32_t b)
{
	int k;
	for (k = 0; k < 4; k++) {
		int x = (int)((a >> (8 * k)) & 0xff), y = (int)((b >> (8 * k)) & 0xff);
		if (x - y > 2 || y - x > 2)
			return 0;
	}
	return 1;
}

/* E 行 err 字段：<阶段>.<egl 十六进制>.<gl 十六进制>，<= 15 字符（Java 解析器只认 6 个 token、err 截 15 字符，不能多一个 token） */
GQ_U static void gq_pack_err(char *o, size_t cap, int st, uint32_t egl, uint32_t gl)
{
	snprintf(o, cap, "%s.%x.%x", st >= 0 && st < GQ_NST ? GQ_ST[st] : "x", (unsigned)(egl & 0xffff), (unsigned)(gl & 0xffff));
}

/* ---------------- 可锁缓冲 Q 的固定图案 ---------------- */
#define GQ_QW 256
#define GQ_QH 256
#define GQ_QN 8
GQ_U static void gq_qpos(int i, int *x, int *y)
{
	static const int px[GQ_QN] = { 3, 127, 255, 64, 200, 17, 250, 100 };
	static const int py[GQ_QN] = { 5, 1, 255, 200, 64, 130, 2, 100 };
	*x = px[i % GQ_QN];
	*y = py[i % GQ_QN];
}
/* 固定伪随机像素值（alpha 也随机，直接按 4 字节比较；CPU 写 / 读不经过任何色彩转换） */
GQ_U static uint32_t gq_qval(int i)
{
	uint32_t v = 0x9e3779b1u * (uint32_t)(i + 1);
	v ^= v >> 15;
	v *= 0x85ebca6bu;
	v ^= v >> 13;
	return v | 0x01000000u;
}

/* ---------------- 头解析 ---------------- */
struct gq_hdr {
	uint32_t h[13];
	uint32_t len;      /* 载荷字节数 */
	int nints;         /* 整数区个数（layout=ok 时 = numInts；否则 = (len-52)/4） */
	int layout_ok;
	int nfds_scm;      /* SCM_RIGHTS 实际 fd 数（调用方给） */
	uint32_t ints[GQ_MAXINTS];
};

/* 0 = ok；-1 = bad_payload（len<52 或魔数不是 GB01） */
GQ_U static int gq_parse(const uint8_t *p, size_t len, int nfds_scm, struct gq_hdr *o)
{
	size_t i, n;
	memset(o, 0, sizeof(*o));
	if (!p || len < 52)
		return -1;
	memcpy(o->h, p, 52);
	if (o->h[0] != GQ_MAGIC)
		return -1;
	o->len = (uint32_t)len;
	o->nfds_scm = nfds_scm;
	o->layout_ok = (o->h[11] <= GQ_MAXINTS && len == 4 * ((size_t)13 + o->h[11]) && (int)o->h[10] == nfds_scm);
	n = o->layout_ok ? (size_t)o->h[11] : (len - 52) / 4;
	if (n > GQ_MAXINTS)
		n = GQ_MAXINTS;
	for (i = 0; i < n; i++)
		memcpy(&o->ints[i], p + 52 + i * 4, 4);
	o->nints = (int)n;
	return 0;
}

/* ---------------- 分类 ---------------- */
struct gq_ctx {
	uint32_t pid, tid, fid_hi, fid_lo, other_pid, self_pid;
};

struct gq_counts {
	int n, magic, pid, id, geom, size, small, other, idhi_eq_pid;
};

GQ_U static int gq_is_magic(uint32_t v)
{
	int b;
	for (b = 0; b < 4; b++) {
		unsigned c = (v >> (8 * b)) & 0xff;
		if (c < 0x20 || c > 0x7e)
			return 0;
	}
	return 1;
}

/* cls[k] ∈ M I P G S s o（优先级 M>I>P>G>S>s>o）；0 值不归 I / P / G。format / layers 的小值不当几何（>64 才算） */
GQ_U static void gq_classify(const struct gq_hdr *h, const struct gq_ctx *c, char *cls, struct gq_counts *cnt)
{
	int k;
	memset(cnt, 0, sizeof(*cnt));
	cnt->n = h->nints;
	cnt->idhi_eq_pid = (c->pid != 0 && h->h[7] == c->pid);
	for (k = 0; k < h->nints; k++) {
		uint32_t v = h->ints[k];
		char t;
		int is_pid = v != 0 && (v == c->pid || v == c->tid);
		if (gq_is_magic(v))
			t = 'M';
		else if (v != 0 && (v == h->h[7] || v == h->h[8]))
			t = 'I';
		else if (is_pid)
			t = 'P';
		else if (v != 0 && (v == h->h[1] || v == h->h[2] || v == h->h[3] || v == h->h[6] || (v > 64 && (v == h->h[4] || v == h->h[5]))))
			t = 'G';
		else if (v >= 4096 && v <= (128u << 20) && (v % 4096) == 0)
			t = 'S';
		else if (v <= 64)
			t = 's';
		else
			t = 'o';
		cls[k] = t;
		switch (t) {
		case 'M': cnt->magic++; break;
		case 'I': cnt->id++; if (is_pid) cnt->pid++; break;
		case 'P': cnt->pid++; break;
		case 'G': cnt->geom++; break;
		case 'S': cnt->size++; break;
		case 's': cnt->small++; break;
		default: cnt->other++; break;
		}
	}
}

/* ---------------- 计划 ---------------- */
enum { GQ_C_CTRL, GQ_C_MAGIC, GQ_C_PID, GQ_C_ID, GQ_C_HID, GQ_C_GEOM, GQ_C_SIZE, GQ_C_SMALL, GQ_C_OTHER, GQ_C_HDR, GQ_C_GPID, GQ_C_GID, GQ_C_GPI, GQ_C_GMIN, GQ_NCLS };
static const char *const GQ_CLS[GQ_NCLS] = { "ctrl", "magic", "pid", "id", "hid", "geom", "size", "small", "other", "hdr", "gpid", "gid", "gpi", "gmin" };
enum { GQ_M_NONE, GQ_M_ZERO, GQ_M_INC, GQ_M_DEC, GQ_M_XOR1, GQ_M_ONES, GQ_M_MAX, GQ_M_ONE, GQ_M_OTHER_PID, GQ_M_FID_HI, GQ_M_FID_LO, GQ_M_SWAPB, GQ_M_ALL0, GQ_M_SELF_PID, GQ_NMUT };
static const char *const GQ_MUT[GQ_NMUT] = { "none", "zero", "inc", "dec", "xor1", "ones", "max", "one", "other_pid", "fid_hi", "fid_lo", "swapb", "all0", "self_pid" };

struct gq_trial {
	uint8_t cls, mut;
	char kind; /* 'c' 对照 'i' 整数区 'h' 头 'g' 组 */
	uint16_t target;
	uint32_t newv;
	uint8_t has_newv;
};

/* 进裁决的类：只有「手机 mapper 层面」的身份整数（pid / id 单项和整组）。hid（libui GraphicBuffer 自己的 id）只测了 GraphicBuffer 解析器、
 * gmin（整组归零）已取消、几何 / 大小 / 头字段 / 小值 / 其它只做 recv + describe（见 gq_cls_gl_use），都只作信息 */
GQ_U static int gq_cls_relevant(int c)
{
	return c == GQ_C_PID || c == GQ_C_ID || c == GQ_C_GPID || c == GQ_C_GID || c == GQ_C_GPI;
}

/* 哪些类的接受者还要真的拿去 EGL 导入 + 读回（GPU 使用）。几何 / 大小 / 头字段 / 小值 / 其它整数可能和真实 dma-buf 对不上，
 * 交给 Adreno 驱动读写可能触发 IOMMU 缺页 / GPU 复位，所以这些类到 describe 为止（use=skip） */
GQ_U static int gq_cls_gl_use(int c)
{
	return c == GQ_C_CTRL || c == GQ_C_MAGIC || c == GQ_C_PID || c == GQ_C_ID || c == GQ_C_HID || c == GQ_C_GPID || c == GQ_C_GID || c == GQ_C_GPI;
}

GQ_U static uint32_t gq_bswap(uint32_t v)
{
	return (v >> 24) | ((v >> 8) & 0xff00u) | ((v << 8) & 0xff0000u) | (v << 24);
}

/* 单整数变异的新值；cls 决定 inc / dec / xor1 的含义 */
GQ_U static uint32_t gq_newval(int cls, int mut, uint32_t v, const struct gq_ctx *c)
{
	switch (mut) {
	case GQ_M_ZERO: return 0;
	case GQ_M_ONE: return 1;
	case GQ_M_ONES: return 0xffffffffu;
	case GQ_M_MAX: return 0x7fffffffu;
	case GQ_M_OTHER_PID: return c->other_pid;
	case GQ_M_SELF_PID: return c->self_pid;
	case GQ_M_FID_HI: return c->fid_hi;
	case GQ_M_FID_LO: return c->fid_lo;
	case GQ_M_SWAPB: return gq_bswap(v);
	case GQ_M_INC: return cls == GQ_C_SIZE ? v + 4096u : v + 1u;
	case GQ_M_DEC: return v - 4096u;
	case GQ_M_XOR1: return (cls == GQ_C_ID || cls == GQ_C_HID) ? (v ^ 0x5a5a5a5au) : (v ^ 1u);
	default: return v;
	}
}

GQ_U static int gq_add(struct gq_trial *t, int *n, int max, int cls, int mut, char kind, int target, uint32_t newv, int has)
{
	if (*n >= max)
		return 0;
	t[*n].cls = (uint8_t)cls;
	t[*n].mut = (uint8_t)mut;
	t[*n].kind = kind;
	t[*n].target = (uint16_t)target;
	t[*n].newv = newv;
	t[*n].has_newv = (uint8_t)has;
	(*n)++;
	return 1;
}

/* 生成计划（确定性）。返回计划条数 N（<= max，<= GQ_MAXPLAN）；第 1 条和第 N 条是 ctrl */
GQ_U static int gq_plan(const struct gq_hdr *h, const struct gq_ctx *c, const char *cls, struct gq_trial *t, int max)
{
	int n = 0, k, cap, nso = 0;
	static const int pidm[] = { GQ_M_ZERO, GQ_M_ONE, GQ_M_INC, GQ_M_MAX, GQ_M_OTHER_PID, GQ_M_SELF_PID };
	static const int pidm_i[] = { GQ_M_ONE, GQ_M_MAX, GQ_M_OTHER_PID, GQ_M_SELF_PID }; /* 同时是 I 的 pid 位置：zero / inc 已由 id 类覆盖 */
	static const int idm[] = { GQ_M_ZERO, GQ_M_INC, GQ_M_XOR1 };
	static const int magm[] = { GQ_M_XOR1, GQ_M_ZERO, GQ_M_SWAPB };
	int i;
	if (max > GQ_MAXPLAN)
		max = GQ_MAXPLAN;
	cap = max - 1; /* 留 1 个给末尾的 ctrl */
#define ADDI(cl, mu, k_) gq_add(t, &n, cap, (cl), (mu), 'i', (k_), gq_newval((cl), (mu), h->ints[k_], c), 1)
	gq_add(t, &n, max, GQ_C_CTRL, GQ_M_NONE, 'c', 0, 0, 0);
	/* 2. 相关单项：pid、id（含 fid）、hid */
	for (k = 0; k < h->nints; k++) {
		int is_pid_pos = cls[k] == 'P' || (cls[k] == 'I' && h->ints[k] != 0 && (h->ints[k] == c->pid || h->ints[k] == c->tid));
		if (!is_pid_pos)
			continue;
		if (cls[k] == 'P')
			for (i = 0; i < 6; i++)
				ADDI(GQ_C_PID, pidm[i], k);
		else
			for (i = 0; i < 4; i++)
				ADDI(GQ_C_PID, pidm_i[i], k);
	}
	for (k = 0; k < h->nints; k++) {
		if (cls[k] != 'I')
			continue;
		for (i = 0; i < 3; i++)
			ADDI(GQ_C_ID, idm[i], k);
		if (h->ints[k] == h->h[7])
			ADDI(GQ_C_ID, GQ_M_FID_HI, k);
		if (h->ints[k] == h->h[8])
			ADDI(GQ_C_ID, GQ_M_FID_LO, k);
	}
	for (k = 7; k <= 8; k++) {
		gq_add(t, &n, cap, GQ_C_HID, GQ_M_ZERO, 'h', k, 0, 1);
		gq_add(t, &n, cap, GQ_C_HID, GQ_M_INC, 'h', k, h->h[k] + 1u, 1);
	}
	/* 3. 组 */
	{
		int np = 0, ni = 0;
		for (k = 0; k < h->nints; k++) {
			if (cls[k] == 'P' || (cls[k] == 'I' && h->ints[k] != 0 && (h->ints[k] == c->pid || h->ints[k] == c->tid)))
				np++;
			if (cls[k] == 'I')
				ni++;
		}
		if (np)
			gq_add(t, &n, cap, GQ_C_GPID, GQ_M_ZERO, 'g', 0, 0, 0);
		if (ni)
			gq_add(t, &n, cap, GQ_C_GID, GQ_M_ZERO, 'g', 1, 0, 0);
		if (np || ni)
			gq_add(t, &n, cap, GQ_C_GPI, GQ_M_ZERO, 'g', 2, 0, 0);
		/* 不再有 gmin（整组最小重建）：它把小值 / 其它整数也清零，且会被拿去 GPU 使用 */
	}
	/* 4. magic */
	for (k = 0; k < h->nints; k++)
		if (cls[k] == 'M')
			for (i = 0; i < 3; i++)
				ADDI(GQ_C_MAGIC, magm[i], k);
	/* 5. geom / size / hdr */
	for (k = 0; k < h->nints; k++)
		if (cls[k] == 'G')
			ADDI(GQ_C_GEOM, GQ_M_INC, k);
	for (k = 0; k < h->nints; k++)
		if (cls[k] == 'S') {
			ADDI(GQ_C_SIZE, GQ_M_DEC, k);
			ADDI(GQ_C_SIZE, GQ_M_INC, k);
		}
	for (k = 1; k <= 6; k++)
		gq_add(t, &n, cap, GQ_C_HDR, GQ_M_INC, 'h', k, h->h[k] + 1u, 1);
	/* 6. small / other（合计 <= 64） */
	for (k = 0; k < h->nints && nso < 64; k++)
		if (cls[k] == 's') {
			if (ADDI(GQ_C_SMALL, GQ_M_XOR1, k))
				nso++;
		}
	for (k = 0; k < h->nints && nso < 64; k++)
		if (cls[k] == 'o') {
			if (ADDI(GQ_C_OTHER, GQ_M_INC, k))
				nso++;
		}
#undef ADDI
	gq_add(t, &n, max, GQ_C_CTRL, GQ_M_NONE, 'c', 0, 0, 0);
	return n;
}

GQ_U static void gq_target_str(const struct gq_trial *t, char *o, size_t cap)
{
	static const char *const G[] = { "pid", "id", "pi", "min" };
	if (t->kind == 'g')
		snprintf(o, cap, "g:%s", G[t->target & 3]);
	else if (t->kind == 'c')
		snprintf(o, cap, "-");
	else
		snprintf(o, cap, "%c%d", t->kind, t->target);
}

/* 把试验作用到 payload 副本 dst（len 同 src）。只改整数区 / 头里的 id 或几何字段；numFds / numInts（h[10] h[11]）与魔数永不改（magic 类改的是整数区里的魔数样整数） */
GQ_U static void gq_apply(const struct gq_trial *t, const uint8_t *src, size_t len, uint8_t *dst, const struct gq_hdr *h, const char *cls, const struct gq_ctx *c)
{
	int k;
	memcpy(dst, src, len);
	if (t->kind == 'i') {
		size_t off = 52 + (size_t)t->target * 4;
		if (off + 4 <= len)
			memcpy(dst + off, &t->newv, 4);
	} else if (t->kind == 'h') {
		size_t off = (size_t)t->target * 4;
		if (t->target >= 1 && t->target <= 8 && off + 4 <= len)
			memcpy(dst + off, &t->newv, 4);
	} else if (t->kind == 'g') {
		for (k = 0; k < h->nints; k++) {
			int hit = 0;
			uint32_t v = h->ints[k];
			int pidpos = cls[k] == 'P' || (cls[k] == 'I' && v != 0 && (v == c->pid || v == c->tid));
			switch (t->cls) {
			case GQ_C_GPID: hit = pidpos; break;
			case GQ_C_GID: hit = cls[k] == 'I'; break;
			case GQ_C_GPI: hit = pidpos || cls[k] == 'I'; break;
			default: break;
			}
			if (hit) {
				uint32_t z = 0;
				size_t off = 52 + (size_t)k * 4;
				if (off + 4 <= len)
					memcpy(dst + off, &z, 4);
			}
		}
	}
}

GQ_U static int gq_is_relevant_trial(const struct gq_trial *t)
{
	return gq_cls_relevant(t->cls);
}

/* 一个试验在使用级别 mode 下「导入之后」做什么：0 不做（只到 describe）、GQ_UM_LOCK、GQ_UM_GLR（只读期望的 C0）、GQ_UM_GLW（先清成 C0 再读）。
 * GLR 模式里只有对照试验自己写 C0（它是第一个试验，也是最后一个）；非对照试验只读：读到 C0 才说明「改写后的句柄指向同一块内存」 */
GQ_U static int gq_trial_use(int mode, int cls)
{
	if (mode == GQ_UM_IMPORT || mode == GQ_UM_NONE || !gq_cls_gl_use(cls))
		return 0;
	if (mode == GQ_UM_GLR)
		return cls == GQ_C_CTRL ? GQ_UM_GLW : GQ_UM_GLR;
	return mode;
}

/* Q（可锁缓冲）的精简计划：只留 ctrl / magic / pid / id / 组 pid / 组 id / 组 pid+id。hid / 几何 / 大小 / 头字段 / 小值 / 其它不跑（对 mapper 层面的身份整数问题没有信息，省时间也省崩溃） */
GQ_U static int gq_plan_q(const struct gq_hdr *h, const struct gq_ctx *c, const char *cls, struct gq_trial *t, int max)
{
	int n = gq_plan(h, c, cls, t, max), i, w = 0;
	for (i = 0; i < n; i++) {
		int k = t[i].cls;
		if (k == GQ_C_CTRL || k == GQ_C_MAGIC || k == GQ_C_PID || k == GQ_C_ID || k == GQ_C_GPID || k == GQ_C_GID || k == GQ_C_GPI)
			t[w++] = t[i];
	}
	return w;
}

/* ---------------- 结果码 / 试验文件 ---------------- */
enum { GQ_R_NONE, GQ_R_OK, GQ_R_REJ, GQ_R_DESC, GQ_R_NOUSE, GQ_R_BADC, GQ_R_CRASH, GQ_R_TMO, GQ_NR };
static const char *const GQ_RN[GQ_NR] = { "-", "OK", "REJ", "DESC", "NOUSE", "BADC", "CRASH", "TMO" };

GQ_U static int gq_rcode(const char *s)
{
	int i;
	for (i = 1; i < GQ_NR; i++)
		if (!strcmp(s, GQ_RN[i]))
			return i;
	return 0;
}

GQ_U static int gq_fmt_P(char *o, size_t cap, int idx, const struct gq_trial *t)
{
	char tg[16];
	gq_target_str(t, tg, sizeof(tg));
	if (t->has_newv)
		return snprintf(o, cap, "P %d %s %s %s %08x\n", idx, GQ_CLS[t->cls], tg, GQ_MUT[t->mut], (unsigned)t->newv);
	return snprintf(o, cap, "P %d %s %s %s -\n", idx, GQ_CLS[t->cls], tg, GQ_MUT[t->mut]);
}
GQ_U static int gq_fmt_B(char *o, size_t cap, int idx, int rep)
{
	return snprintf(o, cap, "B %d %d\n", idx, rep);
}
GQ_U static int gq_fmt_E(char *o, size_t cap, int idx, int rep, int code, const char *err, int ms)
{
	return snprintf(o, cap, "E %d %d %s %s %d\n", idx, rep, GQ_RN[code], err && err[0] ? err : "-", ms);
}

struct gq_tr { /* 一个计划序号的结果 */
	uint8_t r[3];  /* [1] [2] 的结果码，0 = 没有 */
	char err[3][16];
	int ms[3];
	uint8_t started[3];
};
struct gq_tf {
	int nplan;
	struct {
		uint8_t cls, mut;
		char target[16];
		char newhex[16];
	} plan[GQ_MAXPLAN + 1];
	struct gq_tr res[GQ_MAXPLAN + 1];
	int pend_idx, pend_rep; /* 最后一个只有 B 没有 E 的试验；没有则 0 */
	int bad_lines;
};

GQ_U static int gq_cls_id(const char *s)
{
	int i;
	for (i = 0; i < GQ_NCLS; i++)
		if (!strcmp(s, GQ_CLS[i]))
			return i;
	return -1;
}
GQ_U static int gq_mut_id(const char *s)
{
	int i;
	for (i = 0; i < GQ_NMUT; i++)
		if (!strcmp(s, GQ_MUT[i]))
			return i;
	return -1;
}

/* 容错解析：丢弃没有换行结尾的最后半行、乱码行、越界序号；B 之后没有 E 的 -> pend */
GQ_U static void gq_tf_parse(const char *text, size_t len, struct gq_tf *tf)
{
	size_t p = 0;
	memset(tf, 0, sizeof(*tf));
	while (p < len) {
		const char *e = memchr(text + p, '\n', len - p);
		char ln[200];
		size_t l;
		char a[16], b[16], c2[16], d[16], f[16];
		int idx, rep, ms, got;
		if (!e)
			break; /* 半行 */
		l = (size_t)(e - (text + p));
		if (l >= sizeof(ln)) {
			tf->bad_lines++;
			p += l + 1;
			continue;
		}
		memcpy(ln, text + p, l);
		ln[l] = 0;
		p += l + 1;
		if (ln[0] == 'P' && ln[1] == ' ') {
			got = sscanf(ln, "P %d %15s %15s %15s %15s", &idx, a, b, c2, d);
			if (got == 5 && idx >= 1 && idx <= GQ_MAXPLAN && gq_cls_id(a) >= 0 && gq_mut_id(c2) >= 0) {
				tf->plan[idx].cls = (uint8_t)gq_cls_id(a);
				tf->plan[idx].mut = (uint8_t)gq_mut_id(c2);
				snprintf(tf->plan[idx].target, sizeof(tf->plan[idx].target), "%s", b);
				snprintf(tf->plan[idx].newhex, sizeof(tf->plan[idx].newhex), "%s", d);
				if (idx > tf->nplan)
					tf->nplan = idx;
			} else
				tf->bad_lines++;
		} else if (ln[0] == 'B' && ln[1] == ' ') {
			got = sscanf(ln, "B %d %d", &idx, &rep);
			if (got == 2 && idx >= 1 && idx <= GQ_MAXPLAN && (rep == 1 || rep == 2)) {
				tf->res[idx].started[rep] = 1;
				tf->pend_idx = idx;
				tf->pend_rep = rep;
			} else
				tf->bad_lines++;
		} else if (ln[0] == 'E' && ln[1] == ' ') {
			got = sscanf(ln, "E %d %d %15s %15s %d", &idx, &rep, a, f, &ms);
			if (got == 5 && idx >= 1 && idx <= GQ_MAXPLAN && (rep == 1 || rep == 2) && gq_rcode(a) > 0 && gq_rcode(a) <= GQ_R_BADC) {
				tf->res[idx].r[rep] = (uint8_t)gq_rcode(a);
				snprintf(tf->res[idx].err[rep], sizeof(tf->res[idx].err[rep]), "%s", f);
				tf->res[idx].ms[rep] = ms;
				tf->res[idx].started[rep] = 1;
				if (tf->pend_idx == idx && tf->pend_rep == rep)
					tf->pend_idx = tf->pend_rep = 0;
			} else
				tf->bad_lines++;
		} else if (ln[0])
			tf->bad_lines++;
	}
}

/* 「Java 看到消费者死了」：把挂起的 (idx, rep) 记成 CRASH / TMO（err 是信号名或 "-"）；返回下一步 (idx, rep)。无挂起时返回 -1 */
GQ_U static int gq_tf_death(struct gq_tf *tf, int code, const char *err, int *next_idx, int *next_rep)
{
	int i = tf->pend_idx, r = tf->pend_rep;
	if (!i)
		return -1;
	tf->res[i].r[r] = (uint8_t)code;
	snprintf(tf->res[i].err[r], sizeof(tf->res[i].err[r]), "%s", err && err[0] ? err : "-");
	tf->res[i].ms[r] = -1;
	tf->pend_idx = tf->pend_rep = 0;
	if (r == 1) {
		*next_idx = i;
		*next_rep = 2;
	} else {
		*next_idx = i + 1;
		*next_rep = 1;
	}
	return 0;
}

/* 无挂起时从哪继续：第一个没有任何结果的序号（第一次非 OK 且只跑了一次的，续跑 rep 2） */
GQ_U static void gq_tf_next(const struct gq_tf *tf, int nplan, int *idx, int *rep)
{
	int i;
	for (i = 1; i <= nplan; i++) {
		const struct gq_tr *t = &tf->res[i];
		if (!t->r[1]) {
			*idx = i;
			*rep = 1;
			return;
		}
		if (t->r[1] != GQ_R_OK && !t->r[2]) {
			*idx = i;
			*rep = 2;
			return;
		}
	}
	*idx = nplan + 1;
	*rep = 1;
}

/* ---------------- 汇总 / 判决（Java 权威的 C 参考实现） ---------------- */
struct gq_clsum {
	int planned, trials, n[GQ_NR];
};

struct gq_vin {
	int prod_ok;
	int ctrl1, ctrl2; /* 结果码，0 = 没有 */
	int xproc;
	int use_mode;     /* 这一遍请求的使用级别 GQ_UM_*；0 = 没给（按 GL 算，旧输入） */
	int rel_planned, rel_done;
	int n_pid, n_id;
	int r_ok;
	int r_stable_bad; /* 第一次是「拒绝类」(REJ / CRASH / TMO) 且稳定 */
	int r_odd;        /* 第一次是「接受了但不对」(DESC / NOUSE / BADC) 且稳定：recv 接受了，不算 REJECTS */
	int r_flaky_bad;  /* 两次结果不同 */
	int crash;        /* stable bad 里有 CRASH / TMO */
	int gpi;          /* 组试验 gpi 的第一次结果：0 没有 1 OK 2 bad */
	int mag_done, mag_ok; /* magic 类（正对照：改魔数应该被拒）：做了几个 / 其中 OK（被接受）几个 */
	int rej_so;       /* 信息：small / other 类里稳定拒绝类的个数（pid 样整数多半落在 other 类里） */
	char rejects[64];
};
struct gq_vout {
	char verdict[24], reason[40], rejects[64], strength[12];
	int strong, crash;
	int level;        /* GQ_L_*：判决依据的使用级别（对照原样导入读回失败时降成 import）；没走到这一步是 0 */
	int use_unavail;  /* 对照的 GPU / lock 使用失败（NOUSE / BADC），后面按 import 级判 */
};

/* import 级比较对照用：OK / NOUSE / BADC 都是「导入通过」 */
GQ_U static int gq_ctrl_class(int c)
{
	return (c == GQ_R_NOUSE || c == GQ_R_BADC) ? GQ_R_OK : c;
}

/* 规则（Java 的 GpuVerdict.G0c.qtiVerdict 是权威，这里只给 host 对拍，共享向量 tools/qti-vectors.txt）：
 *  对照 OK -> level = 请求的使用级别；对照 NOUSE / BADC（导入通过、GPU / lock 使用失败）-> level = import、use_unavail=1，后面照常判；
 *  import 级的「拒绝」是确凿的（strength=conclusive）；import 级的「接受」只是必要条件（strength=weak，strong 恒 0）；strong 只可能在 level=gl。
 *  v120：对照通过、没有拒绝 / 抖动 / 不可用、预算做完而句柄里没有 pid / id 样整数 -> NO_ID_INTS（reason=no_id_ints，强度恒 weak、strong 恒 0：证据只有「对照通过」，相关试验可以一个都没做；顺序在 budget 之后、ACCEPTS 之前）。 */
GQ_U static void gq_verdict(const struct gq_vin *in, struct gq_vout *o)
{
	int lv;
	memset(o, 0, sizeof(*o));
	snprintf(o->rejects, sizeof(o->rejects), "none");
	snprintf(o->reason, sizeof(o->reason), "none");
	snprintf(o->verdict, sizeof(o->verdict), "INCONCLUSIVE");
	snprintf(o->strength, sizeof(o->strength), "none");
	if (!in->prod_ok) {
		snprintf(o->reason, sizeof(o->reason), "produce_failed");
		return;
	}
	lv = in->use_mode ? gq_mode_level(in->use_mode) : GQ_L_GL;
	if (in->ctrl1 == GQ_R_NOUSE || in->ctrl1 == GQ_R_BADC) {
		lv = GQ_L_IMPORT;
		o->use_unavail = 1;
	} else if (in->ctrl1 != GQ_R_OK) {
		if (!in->ctrl1)
			snprintf(o->reason, sizeof(o->reason), "ctrl_missing");
		else if (in->ctrl1 == GQ_R_REJ && in->xproc)
			snprintf(o->reason, sizeof(o->reason), "ctrl_rejected_xproc");
		else
			snprintf(o->reason, sizeof(o->reason), "ctrl_fail:%s", GQ_RN[in->ctrl1]);
		return;
	}
	o->level = lv;
	if (in->ctrl2 && (lv == GQ_L_IMPORT ? gq_ctrl_class(in->ctrl2) != gq_ctrl_class(in->ctrl1) : in->ctrl2 != in->ctrl1)) {
		snprintf(o->reason, sizeof(o->reason), "ctrl_drift");
		return;
	}
	if (in->r_stable_bad > 0) {
		snprintf(o->verdict, sizeof(o->verdict), "REJECTS_REWRITE");
		snprintf(o->strength, sizeof(o->strength), "conclusive");
		snprintf(o->rejects, sizeof(o->rejects), "%s", in->rejects[0] ? in->rejects : "none");
		o->crash = in->crash;
		if (in->crash)
			snprintf(o->reason, sizeof(o->reason), "unsafe");
		return;
	}
	if (in->r_flaky_bad > 0) {
		snprintf(o->reason, sizeof(o->reason), "flaky");
		return;
	}
	if (in->r_odd > 0) { /* 接受了但描述 / 读回不对：不是拒绝，也不是干净的接受 */
		snprintf(o->rejects, sizeof(o->rejects), "%s", in->rejects[0] ? in->rejects : "none");
		snprintf(o->reason, sizeof(o->reason), "accepted_unusable");
		return;
	}
	if (in->rel_done < in->rel_planned) {
		snprintf(o->reason, sizeof(o->reason), "budget");
		return;
	}
	if (in->n_pid + in->n_id == 0) { /* hid 不算：它只测 GraphicBuffer 自己的解析器 */
		/* v120：正面标签 NO_ID_INTS（启发式；reason 仍写 no_id_ints，强度恒 weak，strong 恒 0） */
		snprintf(o->verdict, sizeof(o->verdict), "NO_ID_INTS");
		snprintf(o->reason, sizeof(o->reason), "no_id_ints");
		snprintf(o->strength, sizeof(o->strength), "weak");
		return;
	}
	if (in->rel_done >= 6 && in->r_ok == in->rel_done) {
		int pos_ctrl = in->mag_done > 0 && in->mag_ok < in->mag_done; /* 正对照：至少有一个魔数改写被拒 */
		snprintf(o->verdict, sizeof(o->verdict), "ACCEPTS_REWRITE");
		o->strong = (lv == GQ_L_GL && in->gpi == 1 && pos_ctrl);
		snprintf(o->strength, sizeof(o->strength), "%s",
			 o->strong ? "strong" : (lv == GQ_L_LOCK && in->gpi == 1 && pos_ctrl) ? "medium" : "weak");
		if (!pos_ctrl)
			snprintf(o->reason, sizeof(o->reason), "no_pos_control");
		else if (in->gpi == 0)
			snprintf(o->reason, sizeof(o->reason), "group_untested");
		return;
	}
	snprintf(o->reason, sizeof(o->reason), "too_few");
}

/* 两遍（A = GPU 缓冲，Q = 可锁缓冲）合并。A 是 D1 真正要用的那类缓冲，所以 A 决定级别；Q 是额外证据（只到 lock 级）：
 *  1 任一遍稳定拒绝 -> REJECTS（pass 标出是哪一遍，确凿）；2 A 接受 -> ACCEPTS（Q 也接受则 pass=aq），级别 / 强度取 A 的；
 *  3 A 没结论（但不是 accepted_unusable / flaky 这类反面证据）而 Q 接受 -> ACCEPTS pass=q，级别 Q 的、强度 <= medium；4 其它 -> INCONCLUSIVE，理由取 A 的（A 没做取 Q 的）。 */
GQ_U static void gq_list_add(char *list, size_t cap, const char *w);
struct gq_comb {
	char verdict[24], reason[40], rejects[64], strength[12], pass[4];
	int strong, crash, level, lvl_a, lvl_q;
};
/* A 遍有反面证据 / 自己的前提没成立（对照失败 / 漂移、prime_fail、事后分配失败）：不能靠 Q 翻成接受 */
GQ_U static int gq_a_evidence_against(const char *r)
{
	return !strcmp(r, "accepted_unusable") || !strcmp(r, "flaky") || !strncmp(r, "ctrl_", 5) || !strcmp(r, "prime_fail") || !strcmp(r, "post_alloc_failed");
}
GQ_U static void gq_combine(const struct gq_vout *a, const struct gq_vout *q, struct gq_comb *o)
{
	int ra = a && !strcmp(a->verdict, "REJECTS_REWRITE"), rq = q && !strcmp(q->verdict, "REJECTS_REWRITE");
	int aa = a && !strcmp(a->verdict, "ACCEPTS_REWRITE"), aq = q && !strcmp(q->verdict, "ACCEPTS_REWRITE");
	int na = a && !strcmp(a->verdict, "NO_ID_INTS"), nq = q && !strcmp(q->verdict, "NO_ID_INTS");
	memset(o, 0, sizeof(*o));
	snprintf(o->verdict, sizeof(o->verdict), "INCONCLUSIVE");
	snprintf(o->reason, sizeof(o->reason), "none");
	snprintf(o->rejects, sizeof(o->rejects), "none");
	snprintf(o->strength, sizeof(o->strength), "none");
	snprintf(o->pass, sizeof(o->pass), "-");
	o->lvl_a = a ? a->level : 0;
	o->lvl_q = q ? q->level : 0;
	if (!a && !q) {
		snprintf(o->reason, sizeof(o->reason), "no_pass");
		return;
	}
	if (ra || rq) {
		char rj[64] = "";
		const struct gq_vout *f = ra ? a : q;
		snprintf(o->verdict, sizeof(o->verdict), "REJECTS_REWRITE");
		snprintf(o->strength, sizeof(o->strength), "conclusive");
		snprintf(o->pass, sizeof(o->pass), "%s", ra && rq ? "aq" : ra ? "a" : "q");
		if (ra) {
			char t[64];
			char *w, *sv = NULL;
			snprintf(t, sizeof(t), "%s", a->rejects);
			for (w = strtok_r(t, ",", &sv); w; w = strtok_r(NULL, ",", &sv))
				if (strcmp(w, "none"))
					gq_list_add(rj, sizeof(rj), w);
		}
		if (rq) {
			char t[64];
			char *w, *sv = NULL;
			snprintf(t, sizeof(t), "%s", q->rejects);
			for (w = strtok_r(t, ",", &sv); w; w = strtok_r(NULL, ",", &sv))
				if (strcmp(w, "none"))
					gq_list_add(rj, sizeof(rj), w);
		}
		if (rj[0])
			snprintf(o->rejects, sizeof(o->rejects), "%s", rj);
		o->crash = (ra && a->crash) || (rq && q->crash);
		if (o->crash)
			snprintf(o->reason, sizeof(o->reason), "unsafe");
		o->level = f->level;
		return;
	}
	if (aa) {
		snprintf(o->verdict, sizeof(o->verdict), "ACCEPTS_REWRITE");
		snprintf(o->reason, sizeof(o->reason), "%s", a->reason);
		snprintf(o->strength, sizeof(o->strength), "%s", a->strength);
		snprintf(o->pass, sizeof(o->pass), "%s", aq ? "aq" : "a");
		o->level = a->level;
		o->strong = a->strong;
		return;
	}
	if (aq && !(a && gq_a_evidence_against(a->reason))) { /* A 有「接受但不可用 / 不稳定」的反面证据时，不能靠 Q 翻成接受 */
		snprintf(o->verdict, sizeof(o->verdict), "ACCEPTS_REWRITE");
		snprintf(o->reason, sizeof(o->reason), "%s", q->reason);
		snprintf(o->strength, sizeof(o->strength), "%s", !strcmp(q->strength, "medium") ? "medium" : "weak");
		snprintf(o->pass, sizeof(o->pass), "q");
		o->level = q->level;
		o->strong = 0;
		return;
	}
	if (na) { /* NO_ID_INTS 低于 ACCEPTS、高于 INCONCLUSIVE；级别 / 强度取 A 的 */
		snprintf(o->verdict, sizeof(o->verdict), "NO_ID_INTS");
		snprintf(o->reason, sizeof(o->reason), "%s", a->reason);
		snprintf(o->strength, sizeof(o->strength), "%s", a->strength);
		snprintf(o->pass, sizeof(o->pass), "%s", nq ? "aq" : "a");
		o->level = a->level;
		return;
	}
	/* NO_ID_INTS 的 Q 回退只在 A 这一遍没做时成立：A 做了但没结论（budget / too_few / produce_failed / layout…）时，
	 * A 的句柄里可能有整数而没测完，Q 的「没找到」不能把它翻成正面（A 才是 D1 要用的缓冲）。强度恒 weak */
	if (nq && !a) {
		snprintf(o->verdict, sizeof(o->verdict), "NO_ID_INTS");
		snprintf(o->reason, sizeof(o->reason), "%s", q->reason);
		snprintf(o->strength, sizeof(o->strength), "weak");
		snprintf(o->pass, sizeof(o->pass), "q");
		o->level = q->level;
		return;
	}
	{
		const struct gq_vout *f = a ? a : q;
		snprintf(o->reason, sizeof(o->reason), "%s", f->reason);
		snprintf(o->rejects, sizeof(o->rejects), "%s", f->rejects);
		snprintf(o->pass, sizeof(o->pass), "%s", a && q ? "aq" : a ? "a" : "q");
		o->level = f->level;
	}
}

/* 逗号列表按整词去重追加（"id" 不会被 "gid" 吞掉） */
GQ_U static void gq_list_add(char *list, size_t cap, const char *w)
{
	const char *p = list;
	size_t wl = strlen(w), L = strlen(list);
	while (*p) {
		const char *q = strchr(p, ',');
		size_t n = q ? (size_t)(q - p) : strlen(p);
		if (n == wl && !strncmp(p, w, n))
			return;
		if (!q)
			break;
		p = q + 1;
	}
	if (L + wl + 2 < cap)
		snprintf(list + L, cap - L, "%s%s", L ? "," : "", w);
}

GQ_U static int gq_plumbing_err(const char *e)
{
	return !strncmp(e, "socketpair", 10) || !strncmp(e, "send_", 5);
}
/* 序号 i 第一次的结果码；本地管道失败的 REJ 当 TMO（基础设施失败） */
GQ_U static int gq_ctrl_code(const struct gq_tf *tf, int i)
{
	int r = tf->res[i].r[1];
	return r == GQ_R_REJ && gq_plumbing_err(tf->res[i].err[1]) ? GQ_R_TMO : r;
}

/* 从计划 + 结果文件算出判决输入与逐类汇总。ctrl1 = 序号 1 的第一次结果；ctrl2 = 末位 ctrl 的第一次结果（仅当 nplan>1 且它有结果） */
GQ_U static void gq_summarize(const struct gq_trial *plan, int nplan, const struct gq_tf *tf, const struct gq_counts *cnt, int prod_ok, int xproc, struct gq_vin *in,
			 struct gq_clsum *cs, int *done_out, int *reps_out)
{
	int i, done = 0, reps = 0;
	memset(in, 0, sizeof(*in));
	memset(cs, 0, sizeof(struct gq_clsum) * GQ_NCLS);
	in->prod_ok = prod_ok;
	in->xproc = xproc;
	in->n_pid = cnt ? cnt->pid : 0;
	in->n_id = cnt ? cnt->id : 0;
	in->ctrl1 = gq_ctrl_code(tf, 1);
	in->ctrl2 = nplan > 1 ? gq_ctrl_code(tf, nplan) : 0;
	for (i = 1; i <= nplan; i++) {
		const struct gq_trial *t = &plan[i - 1];
		const struct gq_tr *r = &tf->res[i];
		int c = t->cls, r1 = r->r[1], r2 = r->r[2], bad = r1 > GQ_R_OK, stable;
		int reject_like = r1 == GQ_R_REJ || r1 == GQ_R_CRASH || r1 == GQ_R_TMO;
		/* 本地管道失败（socketpair / send_*）是基础设施失败，不是 mapper 的拒绝：永远不稳定；死亡（CRASH / TMO）必须有第二次同样的结果才算稳定 */
		int infra = (r1 == GQ_R_REJ && gq_plumbing_err(r->err[1])) || (r2 == GQ_R_REJ && gq_plumbing_err(r->err[2]));
		stable = !infra && ((r1 == GQ_R_CRASH || r1 == GQ_R_TMO) ? (r2 != 0 && r2 == r1) : (!r2 || r2 == r1));
		cs[c].planned++;
		if (r1)
			done++;
		if (r2)
			reps++;
		if (r1) {
			cs[c].trials++;
			cs[c].n[r1]++;
		}
		if (c == GQ_C_MAGIC && r1) {
			/* 正对照只认确认过的拒绝：干净的 REJ，或第二次同样的 DESC / CRASH（mag_ok = 没有被确认拒绝的个数） */
			int pos = bad && !infra && (r1 == GQ_R_REJ ? stable : ((r1 == GQ_R_DESC || r1 == GQ_R_CRASH) && r2 == r1));
			in->mag_done++;
			if (!pos)
				in->mag_ok++;
		}
		if ((c == GQ_C_SMALL || c == GQ_C_OTHER) && bad && reject_like && stable)
			in->rej_so++;
		if (!gq_cls_relevant(c))
			continue;
		in->rel_planned++;
		if (!r1)
			continue;
		in->rel_done++;
		if (c == GQ_C_GPI)
			in->gpi = bad ? 2 : 1;
		if (!bad) {
			in->r_ok++;
			continue;
		}
		if (!stable) {
			in->r_flaky_bad++;
			continue;
		}
		if (!reject_like) {
			in->r_odd++;
			gq_list_add(in->rejects, sizeof(in->rejects), GQ_CLS[c]);
			continue;
		}
		in->r_stable_bad++;
		if (r1 == GQ_R_CRASH || r1 == GQ_R_TMO)
			in->crash = 1;
		gq_list_add(in->rejects, sizeof(in->rejects), GQ_CLS[c]);
	}
	if (done_out)
		*done_out = done;
	if (reps_out)
		*reps_out = reps;
}

/* ---------------- 行格式 ---------------- */
GQ_U static int gq_fmt_hdr_line(char *o, size_t cap, const struct gq_hdr *h)
{
	int n = snprintf(o, cap, "G0 INFO qti.hdr n=13 v=");
	int i;
	for (i = 0; i < 13; i++)
		n += snprintf(o + n, cap - (size_t)n, "%s%08x", i ? "," : "", (unsigned)h->h[i]);
	return n;
}
GQ_U static int gq_fmt_ints_line(char *o, size_t cap, const struct gq_counts *c)
{
	return snprintf(o, cap, "G0 INFO qti.ints n=%d magic=%d pid=%d id=%d geom=%d size=%d small=%d other=%d idhi_eq_pid=%d", c->n, c->magic, c->pid, c->id, c->geom, c->size,
			c->small, c->other, c->idhi_eq_pid);
}
/* qti.map.NN：每行 11 个 <序号>:<hex8>/<类>（比计划的 16 个少，才能保证单行 <= 200 字节）。返回行数 */
#define GQ_MAP_PER 11
GQ_U static int gq_fmt_map_line(char *o, size_t cap, const struct gq_hdr *h, const char *cls, int line /* 0 起 */)
{
	int n = snprintf(o, cap, "G0 INFO qti.map.%02d", line + 1), k;
	for (k = line * GQ_MAP_PER; k < h->nints && k < (line + 1) * GQ_MAP_PER; k++)
		n += snprintf(o + n, cap - (size_t)n, " %d:%08x/%c", k, (unsigned)h->ints[k], cls[k]);
	return n;
}
GQ_U static int gq_map_lines(const struct gq_hdr *h)
{
	int n = (h->nints + GQ_MAP_PER - 1) / GQ_MAP_PER;
	return n > 8 ? 8 : n;
}
GQ_U static int gq_fmt_trial_line(char *o, size_t cap, int idx, const struct gq_trial *t, const struct gq_tr *r, int use_mode)
{
	char tg[16], v[12], e[24], ms[16];
	int r1 = r->r[1], r2 = r->r[2];
	gq_target_str(t, tg, sizeof(tg));
	if (t->has_newv)
		snprintf(v, sizeof(v), "%08x", (unsigned)t->newv);
	else
		snprintf(v, sizeof(v), "-");
	snprintf(e, sizeof(e), "%s", (r1 > 1 ? r->err[1] : (r2 > 1 ? r->err[2] : "-")));
	if (!e[0])
		snprintf(e, sizeof(e), "-");
	if (r1 && r->ms[1] >= 0)
		snprintf(ms, sizeof(ms), "%d", r->ms[1]);
	else
		snprintf(ms, sizeof(ms), "-");
	return snprintf(o, cap, "G0 INFO qti.t.%03d c=%s t=%s m=%s v=%s r=%s r2=%s e=%s ms=%s u=%s", idx, GQ_CLS[t->cls], tg, GQ_MUT[t->mut], v, r1 ? GQ_RN[r1] : "-",
			r2 ? GQ_RN[r2] : "-", e, ms, gq_cls_gl_use(t->cls) ? gq_mode_name(use_mode) : "skip");
}
GQ_U static int gq_fmt_cls_line(char *o, size_t cap, int c, int ints, const struct gq_clsum *s)
{
	return snprintf(o, cap, "G0 INFO qti.cls.%s ints=%d trials=%d ok=%d rej=%d desc=%d nouse=%d badc=%d crash=%d tmo=%d", GQ_CLS[c], ints, s->trials, s->n[GQ_R_OK],
			s->n[GQ_R_REJ], s->n[GQ_R_DESC], s->n[GQ_R_NOUSE], s->n[GQ_R_BADC], s->n[GQ_R_CRASH], s->n[GQ_R_TMO]);
}
/* qti.verdict：一遍的判决行（pass = a / q）；<= 200 字节 */
GQ_U static int gq_fmt_verdict_line(char *o, size_t cap, const struct gq_vout *v, const struct gq_vin *in, int heuristic, const char *pass)
{
	return snprintf(o, cap, "G0 INFO qti.verdict verdict=%s strong=%d level=%s strength=%s pass=%s rejects=%s reason=%s n_pid=%d n_id=%d basis=%s rej_so=%d mag=%d/%d", v->verdict, v->strong,
			GQ_LV[v->level & 3], v->strength, pass, v->rejects, v->reason, in->n_pid, in->n_id, heuristic ? "heuristic" : "use", in->rej_so, in->mag_ok, in->mag_done);
}

/* ---------------- 梯子（rung）：互相独立的观测，一级失败不影响后面 ----------------
 * p.* 在生产者（主进程）、c.* / imp.chg 在消费者（:gpuqti）。文件 qti-ladder.txt（O_APPEND，崩溃后仍可读）里的记录：
 *   L <rung> B                                                开始
 *   L <rung> E <st> <egl> <gl> <px> <ms> <det>                结束（st 见 gq_rung_st；egl / gl 十六进制；px = 中心读回 hex8 或 -；det 无空格 <= 23 字符 或 -）
 * 以及可直接转进 G0 日志的 G0 行（qti.gl.open / qti.gl.use.*）。 */
enum { GQ_RG_PSELF, GQ_RG_PREIMP, GQ_RG_CSELF, GQ_RG_CIMP, GQ_RG_CNOCL, GQ_RG_CLOCK, GQ_RG_CDMA, GQ_RG_CVK, GQ_RG_IMPCHG, GQ_NRG };
static const char *const GQ_RG[GQ_NRG] = { "p.self", "p.reimp", "c.self", "c.imp", "c.nocl", "c.lock", "c.dma", "c.vk", "imp.chg" };
/* 消费者进程里梯子的执行顺序（下标 = 原生 ladder() 的 startRung）：imp.chg、c.dma、c.lock、c.self、c.nocl、c.imp。
 * c.nocl 必须排在 c.imp 前面：c.imp 会往缓冲里写 C0，之后 c.nocl 读到 C0 就分不清是生产者写的还是消费者自己写的 */
#define GQ_NCRUNG 6
static const int GQ_CRUNG[GQ_NCRUNG] = { GQ_RG_IMPCHG, GQ_RG_CDMA, GQ_RG_CLOCK, GQ_RG_CSELF, GQ_RG_CNOCL, GQ_RG_CIMP };

GQ_U static int gq_rung_id(const char *s)
{
	int i;
	for (i = 0; i < GQ_NRG; i++)
		if (!strcmp(s, GQ_RG[i]))
			return i;
	return -1;
}
GQ_U static int gq_fmt_L_B(char *o, size_t cap, int rung)
{
	return snprintf(o, cap, "L %s B\n", GQ_RG[rung]);
}
GQ_U static int gq_fmt_L_E(char *o, size_t cap, int rung, const char *st, uint32_t egl, uint32_t gl, int has_px, uint32_t px, int ms, const char *det)
{
	char p[12];
	if (has_px)
		snprintf(p, sizeof(p), "%08x", (unsigned)px);
	else
		snprintf(p, sizeof(p), "-");
	return snprintf(o, cap, "L %s E %s %x %x %s %d %s\n", GQ_RG[rung], st, (unsigned)(egl & 0xffff), (unsigned)(gl & 0xffff), p, ms, det && det[0] ? det : "-");
}

/* 诊断：把梯子的状态读成「NOUSE 的原因在哪一类」（g0cf-qti §2 的 A / B / C / D）。只是推断，不是证明。
 * st[rung] = 梯子状态字（ok / okv1 / okv2 = 某个变体才通 / img tex fbo clear read mism nogl rej desc lock / na / crash / tmo / ""=没有）。
 * 返回 cause（ASCII 词）和 hint（A 到 E，没有写 -）。 */
GQ_U static int gq_st_ok(const char *s)
{
	return s[0] == 'o' && s[1] == 'k';
}
GQ_U static int gq_st_na(const char *s)
{
	return !s[0] || !strcmp(s, "na");
}
GQ_U static void gq_diag(char st[GQ_NRG][8], char *cause, size_t ccap, char *hint, size_t hcap)
{
	const char *ps = st[GQ_RG_PSELF], *cs = st[GQ_RG_CSELF], *ci = st[GQ_RG_CIMP];
	const char *hi = "-", *ca;
	if (gq_st_ok(ci)) {
		ca = !strcmp(ci, "ok") ? "gl_use_ok" : "gl_variant_needed";
		hi = !strcmp(ci, "ok") ? "-" : "B";
	} else if (gq_st_na(ci) && gq_st_na(cs) && gq_st_na(ps)) {
		ca = "no_gl_rungs";
	} else if (!strcmp(cs, "nogl") || !strcmp(ps, "nogl")) {
		ca = "gl_open_failed";
		hi = "A";
	} else if (gq_st_ok(cs)) { /* 消费者自己分配的缓冲能用，recv 导入的不能 */
		ca = gq_st_na(ci) ? "import_gl_not_run" : "imported_handle_gpu_use";
		hi = gq_st_na(ci) ? "-" : "C";
	} else if (gq_st_ok(ps) && !gq_st_na(cs)) { /* 生产者自用能用，消费者自分配不能 */
		ca = "consumer_env";
		hi = "A";
	} else if (!gq_st_na(cs) && !gq_st_na(ps)) { /* 两个进程里同一函数在自己分配的缓冲上都不通 */
		ca = "recipe_or_platform";
		hi = "B";
	} else {
		ca = "unknown";
	}
	snprintf(cause, ccap, "%s", ca);
	snprintf(hint, hcap, "%s", hi);
}

#endif /* GPUQTI_CORE_H */
