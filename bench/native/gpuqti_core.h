/*
 * gpuqti_core.h - G0C (d) QTI mapper 句柄试验的纯 C 核心（host 可测，无 Android 依赖）。
 *
 * 内容：GraphicBuffer::flatten 头（13 个 int32 + numInts 个整数区）解析、整数分类（M I P G S s o）、
 * 确定性试验计划（<=150）、变异应用、试验文件（P / B / E 行）格式与解析、崩溃续跑规则、
 * 计数 -> 判决（权威实现在 Java 的 GpuVerdict.G0c；这里的 C 版只给 host 测试对拍，共享向量 tools/qti-vectors.txt）。
 * 契约：android/docs/gpu-passthrough.md §14.9（G0C）。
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
	char verdict[24], reason[40], rejects[64];
	int strong, crash;
};

GQ_U static void gq_verdict(const struct gq_vin *in, struct gq_vout *o)
{
	memset(o, 0, sizeof(*o));
	snprintf(o->rejects, sizeof(o->rejects), "none");
	snprintf(o->reason, sizeof(o->reason), "none");
	snprintf(o->verdict, sizeof(o->verdict), "INCONCLUSIVE");
	if (!in->prod_ok) {
		snprintf(o->reason, sizeof(o->reason), "produce_failed");
		return;
	}
	if (in->ctrl1 != GQ_R_OK) {
		if (!in->ctrl1)
			snprintf(o->reason, sizeof(o->reason), "ctrl_missing");
		else if (in->ctrl1 == GQ_R_REJ && in->xproc)
			snprintf(o->reason, sizeof(o->reason), "ctrl_rejected_xproc");
		else if (in->ctrl1 == GQ_R_NOUSE || in->ctrl1 == GQ_R_BADC)
			snprintf(o->reason, sizeof(o->reason), "ctrl_no_gpu_use");
		else
			snprintf(o->reason, sizeof(o->reason), "ctrl_fail:%s", GQ_RN[in->ctrl1]);
		return;
	}
	if (in->ctrl2 && in->ctrl2 != in->ctrl1) {
		snprintf(o->reason, sizeof(o->reason), "ctrl_drift");
		return;
	}
	if (in->r_stable_bad > 0) {
		snprintf(o->verdict, sizeof(o->verdict), "REJECTS_REWRITE");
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
		snprintf(o->reason, sizeof(o->reason), "no_id_ints");
		return;
	}
	if (in->rel_done >= 6 && in->r_ok == in->rel_done) {
		int pos_ctrl = in->mag_done > 0 && in->mag_ok < in->mag_done; /* 正对照：至少有一个魔数改写被拒 */
		snprintf(o->verdict, sizeof(o->verdict), "ACCEPTS_REWRITE");
		o->strong = (in->gpi == 1 && pos_ctrl);
		if (!pos_ctrl)
			snprintf(o->reason, sizeof(o->reason), "no_pos_control");
		else if (in->gpi == 0)
			snprintf(o->reason, sizeof(o->reason), "group_untested");
		return;
	}
	snprintf(o->reason, sizeof(o->reason), "too_few");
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
	in->ctrl1 = tf->res[1].r[1];
	in->ctrl2 = nplan > 1 ? tf->res[nplan].r[1] : 0;
	for (i = 1; i <= nplan; i++) {
		const struct gq_trial *t = &plan[i - 1];
		const struct gq_tr *r = &tf->res[i];
		int c = t->cls, r1 = r->r[1], r2 = r->r[2], bad = r1 > GQ_R_OK, stable;
		int reject_like = r1 == GQ_R_REJ || r1 == GQ_R_CRASH || r1 == GQ_R_TMO;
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
			in->mag_done++;
			if (!bad)
				in->mag_ok++;
		}
		if ((c == GQ_C_SMALL || c == GQ_C_OTHER) && bad && reject_like && (!r2 || r2 == r1))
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
		stable = !r2 || r2 == r1;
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
GQ_U static int gq_fmt_trial_line(char *o, size_t cap, int idx, const struct gq_trial *t, const struct gq_tr *r)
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
			r2 ? GQ_RN[r2] : "-", e, ms, gq_cls_gl_use(t->cls) ? "gl" : "skip");
}
GQ_U static int gq_fmt_cls_line(char *o, size_t cap, int c, int ints, const struct gq_clsum *s)
{
	return snprintf(o, cap, "G0 INFO qti.cls.%s ints=%d trials=%d ok=%d rej=%d desc=%d nouse=%d badc=%d crash=%d tmo=%d", GQ_CLS[c], ints, s->trials, s->n[GQ_R_OK],
			s->n[GQ_R_REJ], s->n[GQ_R_DESC], s->n[GQ_R_NOUSE], s->n[GQ_R_BADC], s->n[GQ_R_CRASH], s->n[GQ_R_TMO]);
}
GQ_U static int gq_fmt_verdict_line(char *o, size_t cap, const struct gq_vout *v, const struct gq_vin *in, int heuristic)
{
	return snprintf(o, cap, "G0 INFO qti.verdict verdict=%s strong=%d rejects=%s reason=%s n_pid=%d n_id=%d basis=%s rej_so=%d mag=%d/%d", v->verdict, v->strong, v->rejects, v->reason,
			in->n_pid, in->n_id, heuristic ? "heuristic" : "use", in->rej_so, in->mag_ok, in->mag_done);
}

#endif /* GPUQTI_CORE_H */
