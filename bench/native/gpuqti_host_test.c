/*
 * gpuqti_host_test.c - gpuqti_core.h / gpuqti_jni.c 的 host 自检（-DGQ_SELFTEST：AHB / EGL 由假实现代替）。
 * 用法：gq-host <工作目录> <qti-vectors.txt> [<qti-combine-vectors.txt>]      跑全部；成功打印 "qti ok" 退出 0。
 * 假实现按环境变量 GQ_FAKE 选策略（见 policy 函数旁的表）。
 * 「Java 的角色」由 drive() 扮演：selfCheck -> 梯子（fork 消费者、B 无 E 判崩溃、续下一级）-> 按梯子结果选使用级别 -> A 遍 -> Q 遍 -> 合并 -> 诊断。
 * 每个策略都对「v117 实机症状」（对照原样导入读回失败 = control NOUSE）或某个梯子结局做断言；判定向量（两个文件）与 Java 共享。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/wait.h>

#define GQ_SELFTEST 1
#include "gpuqti_jni.c"

static int g_fail;
#define CHECK(c, ...)                                                 \
	do {                                                          \
		if (!(c)) {                                           \
			g_fail++;                                     \
			fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); \
			fprintf(stderr, __VA_ARGS__);                 \
			fprintf(stderr, "\n");                        \
		}                                                     \
	} while (0)

/* ------------------------------------------------------------------ */
/* 假 AHB                                                               */
/* ------------------------------------------------------------------ */
/* 策略（GQ_FAKE）：
 *  recv 侧：lenient 全接受；strict_pid / strict_id / magic_only 按身份整数拒；crash_on_zero / hang_on_inc 崩溃 / 卡死；slow 每次 recv 慢 10 ms；prime_bad 第一个进程正常，之后的新进程里 recv 全拒
 *  GL 侧：bad_color 被改过的载荷读回的颜色不对；no_gl 所有进程 gl_open 失败；cons_nogl 只有消费者进程 gl_open 失败；
 *         imp_nouse（v117 症状）recv 导入的缓冲 GL 使用在 img 阶段失败（egl 300c），自己分配的缓冲正常；imp_nouse_strict_pid = imp_nouse + strict_pid；
 *         imp_nouse_v2 = 导入的缓冲只有变体 2（renderbuffer）能用；ctrl_nouse = 梯子里导入缓冲能用，进 A 遍（GQ_PHASE=pass）后导入的缓冲读回失败（逼出「A 遍降级到 import」）；
 *         own_bad = 自己分配的缓冲 GL 失败而导入的正常；gl_dead = 所有 GL 使用都在 tex 阶段失败（recipe_or_platform）；ladder_crash = 梯子里导入缓冲的 GL 使用崩溃（进程死在某一级）
 *  lock 侧：q_lock_bad 导入的 Q 做 CPU lock 失败（EINVAL）；其它策略 lock 正常（lock_read 从 memfd 读固定像素）
 */
struct fbuf {
	uint32_t w, h, stride, format, layers;
	uint64_t usage, id;
	int memfd, imported;
};
static uint32_t g_counter = 0x10;
static uint32_t g_fake_prod_pid;
static pid_t g_main_pid;
static uint8_t g_orig_pay[GQ_PAYMAX];
static int g_orig_len;
static const char *policy(void)
{
	const char *p = getenv("GQ_FAKE");
	return p ? p : "lenient";
}
static int pol_is(const char *a)
{
	return !strcmp(policy(), a);
}
static int phase_pass(void)
{
	const char *p = getenv("GQ_PHASE");
	return p && !strcmp(p, "pass");
}

static int f_allocate(const struct gq_desc *d, void **out)
{
	struct fbuf *b = calloc(1, sizeof(*b));
	off_t sz = 4096;
	if (!b)
		return -12;
	b->w = d->width;
	b->h = d->height;
	b->layers = d->layers;
	b->format = d->format;
	b->usage = d->usage;
	b->stride = (d->width + 63) & ~63u;
	b->id = ((uint64_t)0x2674 << 32) | ++g_counter;
	if (d->usage & 0xf0ull) /* CPU 写位：要装得下 Q 的固定像素 */
		sz = (off_t)b->stride * (off_t)d->height * 4;
	b->memfd = memfd_create("fake-ahb", MFD_CLOEXEC);
	if (b->memfd < 0 || ftruncate(b->memfd, sz) != 0) {
		free(b);
		return -12;
	}
	if (getpid() == g_main_pid)
		g_fake_prod_pid = (uint32_t)getpid(); /* 只记生产者进程的 pid（消费者自己分配缓冲不改它） */
	*out = b;
	return 0;
}
static void f_release(void *p)
{
	struct fbuf *b = p;
	if (b) {
		close(b->memfd);
		free(b);
	}
}
static void f_describe(const void *p, struct gq_desc *d)
{
	const struct fbuf *b = p;
	memset(d, 0, sizeof(*d));
	d->width = b->w;
	d->height = b->h;
	d->stride = b->stride;
	d->format = b->format;
	d->layers = b->layers;
	d->usage = b->usage;
}
static int f_lock_try(void *p)
{
	const struct fbuf *b = p;
	return (b->usage & 0xfull) ? 0 : -EINVAL; /* 没有 CPU 读位：必然失败 */
}
static int f_getid(const void *p, uint64_t *id)
{
	*id = ((const struct fbuf *)p)->id;
	return 0;
}
static int f_lock_fill(void *p, const struct gq_desc *d)
{
	const struct fbuf *b = p;
	int i;
	for (i = 0; i < GQ_QN; i++) {
		int x, y;
		uint32_t v = gq_qval(i);
		gq_qpos(i, &x, &y);
		if (pwrite(b->memfd, &v, 4, ((off_t)y * d->stride + x) * 4) != 4)
			return -EIO;
	}
	return 0;
}
static int f_lock_read(void *p, const struct gq_desc *d, uint32_t *px)
{
	const struct fbuf *b = p;
	int i;
	if (pol_is("q_lock_bad") && b->imported)
		return -EINVAL;
	if (!(b->usage & 0xfull))
		return -EINVAL;
	for (i = 0; i < GQ_QN; i++) {
		int x, y;
		gq_qpos(i, &x, &y);
		if (pread(b->memfd, &px[i], 4, ((off_t)y * d->stride + x) * 4) != 4)
			return -EIO;
	}
	return 0;
}
static int f_handle_ints(const void *p, int *nfds, uint32_t *ints, int cap)
{
	int i, n = 47;
	(void)p;
	if (nfds)
		*nfds = 2;
	if (n > cap)
		n = cap;
	for (i = 0; i < n; i++)
		ints[i] = (uint32_t)i;
	return n;
}

/* 句柄整数区的固定布局（47 个）：0 魔数 'gmsm'(M) 1 小值 2 usage_lo(G) 3 pid(P) 4 id_hi(I) 5 id_lo(I) 6 w 7 h 8 stride(G) 9 大小 10 大小(S) 11..19 小值(s) 20..46 其它(o) */
#define F_NINTS 47
static int f_send(const void *p, int sock)
{
	const struct fbuf *b = p;
	uint32_t pay[13 + F_NINTS];
	char ctl[CMSG_SPACE(2 * sizeof(int))];
	struct iovec iov = { pay, sizeof(pay) };
	struct msghdr mh;
	struct cmsghdr *cm;
	int fds[2], i;
	memset(pay, 0, sizeof(pay));
	pay[0] = GQ_MAGIC;
	pay[1] = b->w;
	pay[2] = b->h;
	pay[3] = b->stride;
	pay[4] = b->format;
	pay[5] = b->layers;
	pay[6] = (uint32_t)b->usage;
	pay[7] = (uint32_t)(b->id >> 32);
	pay[8] = (uint32_t)b->id;
	pay[9] = 0;
	pay[10] = 2;
	pay[11] = F_NINTS;
	pay[12] = (uint32_t)(b->usage >> 32);
	{
		uint32_t *in = pay + 13;
		in[0] = 0x6d736d67u;
		in[1] = 12;
		in[2] = (uint32_t)b->usage;
		in[3] = (uint32_t)getpid();
		in[4] = (uint32_t)(b->id >> 32);
		in[5] = (uint32_t)b->id;
		in[6] = b->w;
		in[7] = b->h;
		in[8] = b->stride;
		in[9] = 0x00a00000u;
		in[10] = 0x1000u;
		for (i = 11; i < 20; i++)
			in[i] = (uint32_t)(i - 9); /* 2..10 */
		for (i = 20; i < F_NINTS; i++)
			in[i] = 100000u + (uint32_t)i * 7u;
	}
	if (g_orig_len == 0) {
		memcpy(g_orig_pay, pay, sizeof(pay));
		g_orig_len = (int)sizeof(pay);
	}
	fds[0] = dup(b->memfd);
	fds[1] = dup(b->memfd);
	memset(&mh, 0, sizeof(mh));
	memset(ctl, 0, sizeof(ctl));
	mh.msg_iov = &iov;
	mh.msg_iovlen = 1;
	mh.msg_control = ctl;
	mh.msg_controllen = sizeof(ctl);
	cm = CMSG_FIRSTHDR(&mh);
	cm->cmsg_level = SOL_SOCKET;
	cm->cmsg_type = SCM_RIGHTS;
	cm->cmsg_len = CMSG_LEN(2 * sizeof(int));
	memcpy(CMSG_DATA(cm), fds, 2 * sizeof(int));
	i = (int)sendmsg(sock, &mh, 0);
	close(fds[0]);
	close(fds[1]);
	return i < 0 ? -EIO : 0;
}
static int g_last_mutated; /* 最近一次 recv 的载荷是否和（A 的）原始载荷不同；bad_color 用 */
static int g_prime_bad_active, g_recv_calls;
static int f_recv(int sock, void **out)
{
	uint8_t pay[GQ_PAYMAX];
	char ctl[CMSG_SPACE(8 * sizeof(int))];
	struct iovec iov = { pay, sizeof(pay) };
	struct msghdr mh;
	struct cmsghdr *cm;
	int fds[8], nf = 0, i;
	ssize_t n;
	struct gq_hdr h;
	struct fbuf *b;
	memset(&mh, 0, sizeof(mh));
	mh.msg_iov = &iov;
	mh.msg_iovlen = 1;
	mh.msg_control = ctl;
	mh.msg_controllen = sizeof(ctl);
	n = recvmsg(sock, &mh, MSG_CMSG_CLOEXEC);
	if (n < 0)
		return -EIO;
	for (cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm))
		if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
			size_t k, cnt = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
			for (k = 0; k < cnt && nf < 8; k++)
				memcpy(&fds[nf++], CMSG_DATA(cm) + k * sizeof(int), sizeof(int));
		}
	if (gq_parse(pay, (size_t)n, nf, &h) != 0 || h.nints != F_NINTS || nf < 1) {
		for (i = 0; i < nf; i++)
			close(fds[i]);
		return -EINVAL;
	}
	g_last_mutated = (n != g_orig_len || memcmp(pay, g_orig_pay, (size_t)n) != 0);
	if (pol_is("prime_bad") && getenv("GQ_MARK") && g_recv_calls++ == 0) { /* 第一个消费者进程正常；之后的新进程里一切 recv 都失败 */
		if (access(getenv("GQ_MARK"), F_OK) == 0)
			g_prime_bad_active = 1;
		else {
			FILE *mf = fopen(getenv("GQ_MARK"), "w");
			if (mf)
				fclose(mf);
		}
	}
	if (g_prime_bad_active)
		goto rej;
	if (pol_is("slow"))
		usleep(10 * 1000);
	if ((pol_is("strict_pid") || pol_is("imp_nouse_strict_pid")) && h.ints[3] != g_fake_prod_pid)
		goto rej;
	if (pol_is("strict_id") && (h.ints[4] != h.h[7] || h.ints[5] != h.h[8]))
		goto rej;
	if (pol_is("magic_only") && h.ints[0] != 0x6d736d67u)
		goto rej;
	if (pol_is("crash_on_zero") && h.ints[3] == 0)
		abort();
	if (pol_is("hang_on_inc") && h.ints[3] == g_fake_prod_pid + 1)
		for (;;)
			pause();
	b = calloc(1, sizeof(*b));
	b->w = h.h[1];
	b->h = h.h[2];
	b->stride = h.h[3];
	b->format = h.h[4];
	b->layers = h.h[5];
	b->usage = (uint64_t)h.h[6] | ((uint64_t)h.h[12] << 32);
	b->id = ((uint64_t)h.h[7] << 32) | h.h[8];
	b->memfd = fds[0];
	b->imported = 1;
	for (i = 1; i < nf; i++)
		close(fds[i]);
	*out = b;
	return 0;
rej:
	for (i = 0; i < nf; i++)
		close(fds[i]);
	return -EINVAL;
}
static int f_gl_open(struct gq_glo *o)
{
	memset(o, 0, sizeof(*o));
	snprintf(o->ext, sizeof(o->ext), "nb1,ib1,gnc1,oei1");
	snprintf(o->gles, sizeof(o->gles), "3.2");
	snprintf(o->rend, sizeof(o->rend), "Fake");
	if (pol_is("no_gl") || (pol_is("cons_nogl") && getpid() != g_main_pid)) {
		o->egl_e = 0x3001;
		return -3;
	}
	return 0;
}
static int f_gl_use(void *p, int w, int h, int clear, uint32_t rgba, int variant, struct gq_glr *r)
{
	struct fbuf *b = p;
	uint32_t v = 0;
	(void)w;
	(void)h;
	memset(r, 0, sizeof(*r));
	if (b->imported && (pol_is("imp_nouse") || pol_is("imp_nouse_strict_pid") || (pol_is("ctrl_nouse") && phase_pass()) || (pol_is("imp_nouse_v2") && variant < 2))) {
		r->st = GQ_S_IMG;
		r->egl = 0x300c;
		return r->st;
	}
	if (b->imported && pol_is("ladder_crash") && getpid() != g_main_pid && !phase_pass())
		abort();
	if (pol_is("gl_dead")) {
		r->st = GQ_S_TEX;
		r->gl = 0x502;
		return r->st;
	}
	if (!b->imported && pol_is("own_bad")) {
		r->st = GQ_S_FBO;
		r->gl = 0x8cd6;
		return r->st;
	}
	if (clear && pwrite(b->memfd, &rgba, 4, 0) != 4) {
		r->st = GQ_S_CLEAR;
		return r->st;
	}
	if (pread(b->memfd, &v, 4, 0) != 4) {
		r->st = GQ_S_READ;
		return r->st;
	}
	if (pol_is("bad_color") && b->imported && g_last_mutated)
		v ^= 0x00ffffffu;
	r->st = GQ_S_OK;
	r->npx = 3;
	r->px[0] = r->px[1] = r->px[2] = v;
	return r->st;
}
static void gq_test_load(struct gq_ops *o)
{
	o->allocate = f_allocate;
	o->release = f_release;
	o->describe = f_describe;
	o->lock_try = f_lock_try;
	o->send = f_send;
	o->recv = f_recv;
	o->getid = f_getid;
	o->gl_open = f_gl_open;
	o->gl_use = f_gl_use;
	o->gl_close = NULL;
	o->lock_fill = f_lock_fill;
	o->lock_read = f_lock_read;
	o->handle_ints = f_handle_ints;
}

/* ------------------------------------------------------------------ */
/* 小工具                                                               */
/* ------------------------------------------------------------------ */
static char *slurp(const char *path, size_t *n)
{
	FILE *f = fopen(path, "rb");
	char *b;
	long l;
	if (!f)
		return NULL;
	fseek(f, 0, SEEK_END);
	l = ftell(f);
	fseek(f, 0, SEEK_SET);
	b = malloc((size_t)l + 1);
	if (fread(b, 1, (size_t)l, f) != (size_t)l)
		l = 0;
	b[l] = 0;
	fclose(f);
	*n = (size_t)l;
	return b;
}
static void rmf(const char *dir, const char *name)
{
	char p[400];
	snprintf(p, sizeof(p), "%s/%s", dir, name);
	unlink(p);
}
static void fpath(char *o, size_t cap, const char *dir, const char *name)
{
	snprintf(o, cap, "%s/%s", dir, name);
}

/* ------------------------------------------------------------------ */
/* 1. 头解析 / 分类 / 计划 / 变异                                          */
/* ------------------------------------------------------------------ */
static void test_core(const char *dir)
{
	uint8_t pay[GQ_PAYMAX];
	uint32_t w[13 + 5];
	struct gq_hdr h;
	struct gq_ctx cx;
	char cls[GQ_MAXINTS];
	struct gq_counts cnt;
	struct gq_trial pl[GQ_MAXPLAN], pl2[GQ_MAXPLAN];
	int i, n, n2;
	void *a;
	struct gq_desc d;
	int fds[8], nf = 0, len = 0;

	gq_load_ops();
	memset(&d, 0, sizeof(d));
	d.width = 1080;
	d.height = 2376;
	d.layers = 1;
	d.format = 1;
	d.usage = GQ_USAGE_FB | GQ_USAGE_OVERLAY | GQ_USAGE_SAMPLED;
	CHECK(OPS.allocate(&d, &a) == 0, "allocate");
	CHECK(gq_serialize(a, pay, &len, fds, &nf) == 0 && len == 4 * (13 + F_NINTS) && nf == 2, "serialize len=%d nf=%d", len, nf);
	CHECK(gq_parse(pay, (size_t)len, nf, &h) == 0 && h.layout_ok && h.nints == F_NINTS && h.h[0] == GQ_MAGIC, "parse layout ok");
	/* layout=unknown：fd 数不对 / numInts 不对 / 长度不是 4*(13+n) */
	CHECK(gq_parse(pay, (size_t)len, 1, &h) == 0 && !h.layout_ok && h.nints == F_NINTS, "fd 数不符 -> layout unknown 但整数区仍按 (len-52)/4");
	CHECK(gq_parse(pay, (size_t)len - 4, nf, &h) == 0 && !h.layout_ok && h.nints == F_NINTS - 1, "长度少 4 字节 -> unknown, n-1");
	CHECK(gq_parse(pay, (size_t)len - 2, nf, &h) == 0 && !h.layout_ok && h.nints == F_NINTS - 1, "长度不是 4 的倍数 -> 取整");
	CHECK(gq_parse(pay, 51, nf, &h) == -1, "len<52 -> bad_payload");
	CHECK(gq_parse(pay, 52, nf, &h) == 0 && !h.layout_ok && h.nints == 0, "len==52 numInts!=0 -> unknown, 0 个整数");
	{
		uint8_t bad[64];
		memcpy(bad, pay, 64);
		bad[0] ^= 1;
		CHECK(gq_parse(bad, 64, nf, &h) == -1, "魔数不对 -> bad_payload");
		memcpy(bad, pay, 64);
		bad[44] = 0xff;
		bad[45] = 0xff;
		bad[46] = 0xff;
		bad[47] = 0x7f; /* numInts = 0x7fffffff */
		CHECK(gq_parse(bad, 64, nf, &h) == 0 && !h.layout_ok && h.nints == 3, "巨大 numInts 不越界：按 (64-52)/4=3");
	}
	{
		uint8_t big[GQ_PAYMAX];
		memset(big, 0, sizeof(big));
		memcpy(big, pay, 52);
		CHECK(gq_parse(big, sizeof(big), nf, &h) == 0 && h.nints <= GQ_MAXINTS, "4096 字节载荷 nints 封顶");
	}
	(void)w;
	/* 分类（固定布局 -> 固定计数） */
	CHECK(gq_parse(pay, (size_t)len, nf, &h) == 0, "reparse");
	memset(&cx, 0, sizeof(cx));
	cx.pid = (uint32_t)getpid();
	cx.tid = (uint32_t)getpid();
	cx.fid_hi = 0x2674;
	cx.fid_lo = 0x99;
	cx.other_pid = 7777;
	cx.self_pid = 4242;
	gq_classify(&h, &cx, cls, &cnt);
	CHECK(cnt.n == 47 && cnt.magic == 1 && cnt.pid == 1 && cnt.id == 2 && cnt.geom == 4 && cnt.size == 2 && cnt.small == 10 && cnt.other == 27 && cnt.idhi_eq_pid == 0,
	      "分类计数 n=%d magic=%d pid=%d id=%d geom=%d size=%d small=%d other=%d", cnt.n, cnt.magic, cnt.pid, cnt.id, cnt.geom, cnt.size, cnt.small, cnt.other);
	CHECK(cls[0] == 'M' && cls[1] == 's' && cls[2] == 'G' && cls[3] == 'P' && cls[4] == 'I' && cls[5] == 'I' && cls[9] == 'S' && cls[10] == 'S' && cls[11] == 's' &&
		      cls[20] == 'o',
	      "分类字母 %.24s", cls);
	/* 优先级：id_hi == pid -> I 优先于 P，计数两者都记 */
	{
		struct gq_hdr h2 = h;
		struct gq_ctx c2 = cx;
		char cl2[GQ_MAXINTS];
		struct gq_counts k2;
		c2.pid = h2.h[7];
		gq_classify(&h2, &c2, cl2, &k2);
		CHECK(k2.idhi_eq_pid == 1 && cl2[4] == 'I' && k2.pid >= 1 && k2.id == 2, "idhi==pid：位置归 I，pid 计数也记 (pid=%d id=%d)", k2.pid, k2.id);
		/* 魔数优先于一切；0 值不归 I/P/G */
		h2.ints[6] = 0x6d736d67u;
		h2.ints[7] = 0;
		gq_classify(&h2, &cx, cl2, &k2);
		CHECK(cl2[6] == 'M' && cl2[7] == 's', "魔数优先；0 -> s");
		/* S：不是 G 的 4096 倍数；超过 128 MB 变 o */
		h2.ints[9] = 129u << 20;
		h2.ints[10] = 4096;
		gq_classify(&h2, &cx, cl2, &k2);
		CHECK(cl2[9] == 'o' && cl2[10] == 'S', "S 范围 [4096,128MB]");
	}
	/* 计划 */
	n = gq_plan(&h, &cx, cls, pl, GQ_MAXPLAN);
	n2 = gq_plan(&h, &cx, cls, pl2, GQ_MAXPLAN);
	CHECK(n == 77 && n == n2 && memcmp(pl, pl2, sizeof(pl[0]) * (size_t)n) == 0, "计划确定性、77 条 (n=%d)", n);
	CHECK(pl[0].cls == GQ_C_CTRL && pl[n - 1].cls == GQ_C_CTRL, "首尾是 ctrl");
	{
		int rel = 0, last_rel = -1, first_group = -1, first_magic = -1, last_pid = -1, first_geom = -1, first_so = -1, last_hid = -1;
		for (i = 0; i < n; i++) {
			rel += gq_is_relevant_trial(&pl[i]);
			if (gq_is_relevant_trial(&pl[i]))
				last_rel = i;
			if (pl[i].cls == GQ_C_GPID && first_group < 0)
				first_group = i;
			if (pl[i].cls == GQ_C_MAGIC && first_magic < 0)
				first_magic = i;
			if (pl[i].cls == GQ_C_PID)
				last_pid = i;
			if (pl[i].cls == GQ_C_GEOM && first_geom < 0)
				first_geom = i;
			if ((pl[i].cls == GQ_C_SMALL || pl[i].cls == GQ_C_OTHER) && first_so < 0)
				first_so = i;
			if (pl[i].cls == GQ_C_HID)
				last_hid = i;
		}
		CHECK(rel == 17, "相关试验 17 = pid 6 + id 8 + 组 3 (=%d)", rel);
		CHECK(last_pid < last_hid && last_hid < first_group && last_rel < first_magic && first_magic < first_geom && first_geom < first_so, "顺序 ctrl→pid→id→hid→组→magic→geom→…→small/other→ctrl");
		CHECK(last_rel == 21 + 0 + 0 || last_rel < first_magic, "相关试验都排在 magic 之前");
	}
	/* 各类条数 */
	{
		int cc[GQ_NCLS] = { 0 };
		for (i = 0; i < n; i++)
			cc[pl[i].cls]++;
		CHECK(cc[GQ_C_CTRL] == 2 && cc[GQ_C_PID] == 6 && cc[GQ_C_ID] == 8 && cc[GQ_C_HID] == 4 && cc[GQ_C_GPID] == 1 && cc[GQ_C_GID] == 1 && cc[GQ_C_GPI] == 1 &&
			      cc[GQ_C_GMIN] == 0 && cc[GQ_C_MAGIC] == 3 && cc[GQ_C_GEOM] == 4 && cc[GQ_C_SIZE] == 4 && cc[GQ_C_HDR] == 6 && cc[GQ_C_SMALL] == 10 && cc[GQ_C_OTHER] == 27,
		      "各类条数");
	}
	/* 变异应用：只改目标；numFds / numInts / 魔数头不动 */
	for (i = 0; i < n; i++) {
		uint8_t m[GQ_PAYMAX];
		size_t off, diff = 0;
		gq_apply(&pl[i], pay, (size_t)len, m, &h, cls, &cx);
		for (off = 0; off < (size_t)len; off++)
			diff += m[off] != pay[off];
		CHECK(memcmp(m, pay, 4) == 0 && memcmp(m + 40, pay + 40, 8) == 0 && memcmp(m + 48, pay + 48, 4) == 0, "试验 %d 没动魔数 / numFds / numInts / usage_hi", i + 1);
		if (pl[i].kind == 'c')
			CHECK(diff == 0, "ctrl 不改字节");
		if (pl[i].kind == 'i') {
			size_t o2 = 52 + (size_t)pl[i].target * 4;
			uint32_t v;
			memcpy(&v, m + o2, 4);
			CHECK(v == pl[i].newv, "试验 %d 新值写进整数区 %u", i + 1, (unsigned)pl[i].target);
			CHECK(diff <= 4, "单整数变异最多改 4 字节 (%zu)", diff);
			for (off = 0; off < 52; off++)
				CHECK(m[off] == pay[off], "整数变异不碰头");
		}
		if (pl[i].kind == 'h')
			CHECK(diff <= 4 && memcmp(m + 52, pay + 52, (size_t)len - 52) == 0, "头变异不碰整数区");
	}
	/* 组：gpid / gid / gpi 只清对应整数，其余字节不动；没有 gmin 试验 */
	for (i = 0; i < n; i++) {
		if (pl[i].cls == GQ_C_GMIN)
			CHECK(0, "计划里不应再有 gmin");
		if (pl[i].cls == GQ_C_GPI) {
			uint8_t m[GQ_PAYMAX];
			int k, bad = 0;
			gq_apply(&pl[i], pay, (size_t)len, m, &h, cls, &cx);
			for (k = 0; k < h.nints; k++) {
				uint32_t v;
				memcpy(&v, m + 52 + k * 4, 4);
				if ((cls[k] == 'P' || cls[k] == 'I') ? v != 0 : v != h.ints[k])
					bad++;
			}
			CHECK(bad == 0, "gpi 只清 P I，其余整数不动");
		}
	}
	/* self_pid 变异：写入消费者自己的 pid；只出现在 pid 类 */
	{
		int ns = 0;
		for (i = 0; i < n; i++)
			if (pl[i].mut == GQ_M_SELF_PID) {
				ns++;
				CHECK(pl[i].cls == GQ_C_PID && pl[i].newv == 4242, "self_pid 只在 pid 类且值是 getpid");
			}
		CHECK(ns >= 1, "计划里有 self_pid 试验 (%d)", ns);
	}
	/* GL 使用只给 ctrl / magic / pid / id / hid / 组 pid id；几何 / 大小 / 头 / 小值 / 其它只到 describe */
	CHECK(gq_cls_gl_use(GQ_C_CTRL) && gq_cls_gl_use(GQ_C_MAGIC) && gq_cls_gl_use(GQ_C_PID) && gq_cls_gl_use(GQ_C_ID) && gq_cls_gl_use(GQ_C_HID) && gq_cls_gl_use(GQ_C_GPID) &&
		      gq_cls_gl_use(GQ_C_GID) && gq_cls_gl_use(GQ_C_GPI),
	      "gl_use 类");
	CHECK(!gq_cls_gl_use(GQ_C_GEOM) && !gq_cls_gl_use(GQ_C_SIZE) && !gq_cls_gl_use(GQ_C_HDR) && !gq_cls_gl_use(GQ_C_SMALL) && !gq_cls_gl_use(GQ_C_OTHER) && !gq_cls_gl_use(GQ_C_GMIN),
	      "几何 / 大小 / 头 / 小值 / 其它 / gmin 不做 GL 使用");
	/* 名字 / P 行格式 */
	{
		char b[128];
		gq_fmt_P(b, sizeof(b), 1, &pl[0]);
		CHECK(!strcmp(b, "P 1 ctrl - none -\n"), "P 行 ctrl: %s", b);
		for (i = 0; i < n; i++)
			if (pl[i].cls == GQ_C_PID && pl[i].mut == GQ_M_ZERO) {
				gq_fmt_P(b, sizeof(b), i + 1, &pl[i]);
				CHECK(!strcmp(b, "P 2 pid i3 zero 00000000\n"), "P 行 pid: %s", b);
				break;
			}
	}
	/* 上限：构造 4000 个整数、全是 'o' / 's'，计划仍 <= 150 且尾部是 ctrl */
	{
		struct gq_hdr hb;
		char cb[GQ_MAXINTS];
		int j, nb;
		memset(&hb, 0, sizeof(hb));
		hb.h[0] = GQ_MAGIC;
		hb.nints = GQ_MAXINTS;
		for (j = 0; j < GQ_MAXINTS; j++) {
			hb.ints[j] = (uint32_t)(100000 + j);
			cb[j] = 'o';
		}
		for (j = 0; j < 100; j++)
			cb[j] = 'I', hb.ints[j] = 0x2674u;
		nb = gq_plan(&hb, &cx, cb, pl, GQ_MAXPLAN);
		CHECK(nb <= GQ_MAXPLAN && nb >= 2 && pl[nb - 1].cls == GQ_C_CTRL && pl[0].cls == GQ_C_CTRL, "超大计划封顶 %d 且首尾 ctrl", nb);
	}
	OPS.release(a);
	for (i = 0; i < nf; i++)
		close(fds[i]);
	(void)dir;
}

/* ------------------------------------------------------------------ */
/* 2. 试验文件协议                                                       */
/* ------------------------------------------------------------------ */
static void test_tf(void)
{
	struct gq_tf tf;
	int ni, nr;
	const char *t1 = "P 1 ctrl - none -\nP 2 pid i3 zero 00000000\nB 1 1\nE 1 1 OK - 4\nB 2 1\nE 2 1 REJ EINVAL 2\nB 2 2\nE 2 2 REJ EINVAL 3\nB 3 1\nE 3 1 OK - 1\nB 4 1\n";
	char half[256];
	gq_tf_parse(t1, strlen(t1), &tf);
	CHECK(tf.nplan == 2 && tf.res[1].r[1] == GQ_R_OK && tf.res[2].r[1] == GQ_R_REJ && tf.res[2].r[2] == GQ_R_REJ && tf.pend_idx == 4 && tf.pend_rep == 1, "完整文件解析 pend=(%d,%d)",
	      tf.pend_idx, tf.pend_rep);
	CHECK(gq_tf_death(&tf, GQ_R_CRASH, "SIGSEGV", &ni, &nr) == 0 && ni == 4 && nr == 2 && tf.res[4].r[1] == GQ_R_CRASH, "rep1 崩溃 -> 续 (4,2)");
	/* 半行被丢；B 无 E */
	snprintf(half, sizeof(half), "%sE 4 2 OK - 5\nB 5 1\nE 5 1 REJ EINV", t1);
	gq_tf_parse(half, strlen(half), &tf);
	CHECK(tf.res[4].r[2] == GQ_R_OK && tf.res[5].r[1] == 0 && tf.pend_idx == 5, "半行丢弃，B(5,1) 视为挂起 (pend=%d)", tf.pend_idx);
	CHECK(gq_tf_death(&tf, GQ_R_TMO, "-", &ni, &nr) == 0 && ni == 5 && nr == 2, "TMO -> (5,2)");
	CHECK(gq_tf_death(&tf, GQ_R_TMO, "-", &ni, &nr) == -1, "无挂起时 death 返回 -1");
	/* rep2 崩溃 -> idx+1 */
	{
		const char *t2 = "B 7 1\nE 7 1 REJ x 1\nB 7 2\n";
		gq_tf_parse(t2, strlen(t2), &tf);
		CHECK(tf.pend_idx == 7 && tf.pend_rep == 2, "pend (7,2)");
		gq_tf_death(&tf, GQ_R_CRASH, "SIGABRT", &ni, &nr);
		CHECK(ni == 8 && nr == 1, "rep2 崩溃 -> (8,1)");
	}
	/* 乱码 / 越界 */
	{
		const char *g = "garbage\nB 0 1\nB 999 1\nB 3 3\nE 3 1 WHAT - 1\nE x\nP 5 zzz a b c\n\n\x01\x02\n";
		gq_tf_parse(g, strlen(g), &tf);
		CHECK(tf.bad_lines >= 6 && tf.pend_idx == 0, "乱码行被计数、不影响 (bad=%d)", tf.bad_lines);
	}
	/* next：首个没结果的序号；非 OK 只跑一次 -> rep 2 */
	{
		const char *t3 = "B 1 1\nE 1 1 OK - 1\nB 2 1\nE 2 1 REJ e 1\n";
		int i, r;
		gq_tf_parse(t3, strlen(t3), &tf);
		gq_tf_next(&tf, 5, &i, &r);
		CHECK(i == 2 && r == 2, "next=(2,2)");
	}
	/* 行长度 */
	{
		char b[256];
		int n = gq_fmt_E(b, sizeof(b), 150, 2, GQ_R_CRASH, "SIGSEGV", 99999);
		CHECK(n < 160, "E 行 <= 160 字节");
		n = gq_fmt_P(b, sizeof(b), 150, &(struct gq_trial){ GQ_C_GMIN, GQ_M_ALL0, 'g', 3, 0, 0 });
		CHECK(n < 160 && !strcmp(b, "P 150 gmin g:min all0 -\n"), "P gmin: %s", b);
	}
}


/* ------------------------------------------------------------------ */
/* 3. 共享向量                                                           */
/* ------------------------------------------------------------------ */
static int use_of(const char *s)
{
	return !strcmp(s, "imp") ? GQ_UM_IMPORT : !strcmp(s, "lock") ? GQ_UM_LOCK : !strcmp(s, "gl") ? GQ_UM_GLR : 0;
}
static int level_of(const char *s)
{
	int i;
	for (i = 0; i < 4; i++)
		if (!strcmp(s, GQ_LV[i]))
			return i;
	return -1;
}

static void test_vectors(const char *path)
{
	size_t n;
	char *txt = slurp(path, &n), *p, *e;
	int lineno = 0, cnt = 0;
	char *end;
	if (!txt) {
		CHECK(0, "读不到 %s", path);
		return;
	}
	end = txt + n;
	for (p = txt; p < end; p = e + 1) {
		char name[48], usec[8], c1[12], c2[12], gpi[8], rej[64], arrow[8], ev[24], er[40], erej[64], elv[12], est[12];
		struct gq_vin in;
		struct gq_vout o;
		int po, xp, rp, rd, np, ni, ok, sb, od, fl, cr, md, mo, es, ec;
		int got;
		e = strchr(p, '\n');
		if (!e)
			e = p + strlen(p);
		*e = 0;
		lineno++;
		if (*p == '#' || !*p)
			continue;
		got = sscanf(p, "%47s %7s %d %11s %11s %d %d %d %d %d %d %d %d %d %d %7s %d %d %63s %7s %23s %39s %d %d %63s %11s %11s", name, usec, &po, c1, c2, &xp, &rp, &rd, &np, &ni, &ok, &sb,
			     &od, &fl, &cr, gpi, &md, &mo, rej, arrow, ev, er, &es, &ec, erej, elv, est);
		if (got != 27 || strcmp(arrow, "=>")) {
			CHECK(0, "向量第 %d 行格式错 (got=%d)", lineno, got);
			continue;
		}
		memset(&in, 0, sizeof(in));
		in.prod_ok = po;
		in.use_mode = use_of(usec);
		in.ctrl1 = gq_rcode(c1);
		in.ctrl2 = gq_rcode(c2);
		in.xproc = xp;
		in.rel_planned = rp;
		in.rel_done = rd;
		in.n_pid = np;
		in.n_id = ni;
		in.r_ok = ok;
		in.r_stable_bad = sb;
		in.r_odd = od;
		in.r_flaky_bad = fl;
		in.crash = cr;
		in.gpi = !strcmp(gpi, "ok") ? 1 : !strcmp(gpi, "bad") ? 2 : 0;
		in.mag_done = md;
		in.mag_ok = mo;
		snprintf(in.rejects, sizeof(in.rejects), "%s", !strcmp(rej, "none") ? "" : rej);
		CHECK(ok + sb + od + fl == rd, "向量 %s：r_ok+stable+odd+flaky == rel_done", name);
		gq_verdict(&in, &o);
		CHECK(!strcmp(o.verdict, ev) && !strcmp(o.reason, er) && o.strong == es && o.crash == ec && !strcmp(o.rejects, erej) && o.level == level_of(elv) && !strcmp(o.strength, est),
		      "向量 %s：得到 %s %s %d %d %s %s %s，期望 %s %s %d %d %s %s %s", name, o.verdict, o.reason, o.strong, o.crash, o.rejects, GQ_LV[o.level & 3], o.strength, ev, er, es, ec,
		      erej, elv, est);
		cnt++;
	}
	CHECK(cnt >= 40, "向量条数 %d", cnt);
	free(txt);
}

/* 合并 / 诊断向量 */
static void read_vout(char **tok, struct gq_vout *o, int *absent)
{
	memset(o, 0, sizeof(*o));
	*absent = !strcmp(tok[0], "ABSENT");
	snprintf(o->verdict, sizeof(o->verdict), "%s", tok[0]);
	snprintf(o->reason, sizeof(o->reason), "%s", tok[1]);
	o->level = level_of(tok[2]);
	snprintf(o->strength, sizeof(o->strength), "%s", tok[3]);
	o->strong = atoi(tok[4]);
	o->crash = atoi(tok[5]);
	snprintf(o->rejects, sizeof(o->rejects), "%s", tok[6]);
}
static void test_combine_vectors(const char *path)
{
	size_t n;
	char *txt = slurp(path, &n), *p, *e, *end;
	int lineno = 0, nc = 0, nd = 0;
	if (!txt) {
		CHECK(0, "读不到 %s", path);
		return;
	}
	end = txt + n;
	for (p = txt; p < end; p = e + 1) {
		char *tok[40] = { 0 };
		int nt = 0, k;
		char *q;
		e = strchr(p, '\n');
		if (!e)
			e = p + strlen(p);
		*e = 0;
		lineno++;
		if (*p == '#' || !*p)
			continue;
		for (q = strtok(p, " \t"); q && nt < 40; q = strtok(NULL, " \t"))
			tok[nt++] = q;
		if (tok[0][0] == 'C') {
			struct gq_vout a, qv;
			struct gq_comb c;
			int aab, qab;
			if (nt != 1 + 1 + 7 + 7 + 1 + 10 || strcmp(tok[16], "=>")) {
				CHECK(0, "合并向量第 %d 行格式错 (nt=%d)", lineno, nt);
				continue;
			}
			read_vout(tok + 2, &a, &aab);
			read_vout(tok + 9, &qv, &qab);
			gq_combine(aab ? NULL : &a, qab ? NULL : &qv, &c);
			CHECK(!strcmp(c.verdict, tok[17]) && !strcmp(c.reason, tok[18]) && !strcmp(c.pass, tok[19]) && c.level == level_of(tok[20]) && !strcmp(c.strength, tok[21]) &&
				      c.strong == atoi(tok[22]) && c.crash == atoi(tok[23]) && c.lvl_a == level_of(tok[24]) && c.lvl_q == level_of(tok[25]) && !strcmp(c.rejects, tok[26]),
			      "合并向量 %s：得到 %s %s %s %s %s %d %d %s %s %s", tok[1], c.verdict, c.reason, c.pass, GQ_LV[c.level & 3], c.strength, c.strong, c.crash, GQ_LV[c.lvl_a & 3],
			      GQ_LV[c.lvl_q & 3], c.rejects);
			nc++;
		} else if (tok[0][0] == 'D') {
			char st[GQ_NRG][8], cause[40], hint[4];
			if (nt != 2 + GQ_NRG + 1 + 2 || strcmp(tok[2 + GQ_NRG], "=>")) {
				CHECK(0, "诊断向量第 %d 行格式错 (nt=%d)", lineno, nt);
				continue;
			}
			for (k = 0; k < GQ_NRG; k++)
				snprintf(st[k], 8, "%s", !strcmp(tok[2 + k], "-") ? "" : tok[2 + k]);
			gq_diag(st, cause, sizeof(cause), hint, sizeof(hint));
			CHECK(!strcmp(cause, tok[3 + GQ_NRG]) && !strcmp(hint, tok[4 + GQ_NRG]), "诊断向量 %s：得到 %s %s，期望 %s %s", tok[1], cause, hint, tok[3 + GQ_NRG], tok[4 + GQ_NRG]);
			nd++;
		} else {
			CHECK(0, "合并向量第 %d 行类型未知", lineno);
		}
	}
	CHECK(nc >= 12 && nd >= 8, "合并 / 诊断向量条数 %d / %d", nc, nd);
	free(txt);
}

/* ------------------------------------------------------------------ */
/* 4. 「Java」：selfCheck、梯子、选使用级别、A 遍 / Q 遍、合并、诊断          */
/* ------------------------------------------------------------------ */
struct pass {
	int spawns, crashes, timeouts, respawn_cap_hit, finished, nplan, done_planned, prime_fail, respawn_stops, mode;
	struct gq_tf tf;
	struct gq_trial plan[GQ_MAXPLAN];
	struct gq_counts cnt;
	struct gq_vin in;
	struct gq_vout v;
	struct gq_clsum cs[GQ_NCLS];
	int xproc;
	char line[256];
};
struct drv {
	char st[GQ_NRG][8];   /* 梯子状态字 */
	char det[GQ_NRG][24]; /* 梯子 det */
	int lad_spawns, lad_crashes, lad_timeouts, lad_done;
	char dead[GQ_NRG][8]; /* 进程死在这一级里（crash / tmo）：解析文件时盖回去 */
	int mode_a, variant, fell_back, q_fell_back, first_ctrl1; /* A 遍用的 GQ_UM_*、变体、控制 NOUSE 后是否降成 import 重跑 */
	struct pass a, q;
	int have_q;
	struct gq_comb comb;
	char cause[40], hint[4];
	char comb_line[256];
	int selfcheck_ok;
};

static const char *signame(int s)
{
	switch (s) {
	case SIGSEGV: return "SIGSEGV";
	case SIGABRT: return "SIGABRT";
	case SIGBUS: return "SIGBUS";
	case SIGKILL: return "SIGKILL";
	default: return "SIG";
	}
}

static void read_tf(const char *dir, struct gq_tf *tf)
{
	char p[400];
	size_t n = 0;
	char *t;
	fpath(p, sizeof(p), dir, "qti-trials.txt");
	t = slurp(p, &n);
	if (t) {
		gq_tf_parse(t, n, tf);
		free(t);
	} else
		memset(tf, 0, sizeof(*tf));
}

/* 跑一遍试验（一个计划）：fork 消费者、判 CRASH / TMO、续跑（<= 81 个进程） */
static void run_pass(const char *dir, const uint8_t *pay, size_t plen, const int *fds, int nfds, int mode_full, int kill_after_ms, struct pass *o)
{
	int idx = 0, rep = 1, i;
	struct { int idx, rep, code; char err[16]; } deaths[64];
	int nd = 0;
	struct gq_hdr hd;
	struct gq_ctx cx;
	char cls[GQ_MAXINTS];
	int qplan = (mode_full & (int)GQ_MODE_QPLAN) != 0;
	memset(o, 0, sizeof(*o));
	mkdir(dir, 0700);
	rmf(dir, "qti-trials.txt");
	rmf(dir, "qti-meta.txt");
	o->mode = mode_full & (int)GQ_MODE_MASK;
	gq_parse(pay, plen, nfds, &hd);
	memset(&cx, 0, sizeof(cx));
	cx.pid = g_pinfo[0];
	cx.tid = g_pinfo[1];
	cx.fid_hi = g_pinfo[2];
	cx.fid_lo = g_pinfo[3];
	cx.other_pid = 4242;
	cx.self_pid = 1;
	gq_classify(&hd, &cx, cls, &o->cnt);
	o->nplan = qplan ? gq_plan_q(&hd, &cx, cls, o->plan, GQ_MAXPLAN) : gq_plan(&hd, &cx, cls, o->plan, GQ_MAXPLAN);
	for (;;) {
		pid_t pid;
		int st = 0;
		if (o->spawns >= 81) {
			o->respawn_cap_hit = 1;
			break;
		}
		pid = fork();
		if (pid == 0) {
			char ret[256];
			int r = gq_consume(dir, pay, plen, fds, nfds, g_pinfo, idx, rep, 60000, mode_full, ret, sizeof(ret));
			_exit(r == 0 && !strncmp(ret, "done", 4) ? (strstr(ret, "stopped=respawn") ? 10 : strstr(ret, "stopped=prime_fail") ? 11 : strstr(ret, "stopped=budget") ? 12 : 0) : 3);
		}
		o->spawns++;
		if (kill_after_ms > 0 && o->spawns == 1) {
			usleep((useconds_t)kill_after_ms * 1000);
			kill(pid, SIGKILL);
		}
		waitpid(pid, &st, 0);
		o->xproc = 1;
		read_tf(dir, &o->tf);
		for (i = 0; i < nd; i++) { /* 以前的死亡要重新盖回去 */
			o->tf.res[deaths[i].idx].r[deaths[i].rep] = (uint8_t)deaths[i].code;
			snprintf(o->tf.res[deaths[i].idx].err[deaths[i].rep], 16, "%s", deaths[i].err);
		}
		if (WIFEXITED(st) && WEXITSTATUS(st) == 0) {
			o->finished = 1;
			break;
		}
		if (WIFEXITED(st) && WEXITSTATUS(st) == 11) { /* 新进程的 prime（import）失败：停 */
			o->prime_fail = 1;
			break;
		}
		if (WIFEXITED(st) && WEXITSTATUS(st) == 12)
			break;
		if (WIFEXITED(st) && WEXITSTATUS(st) == 10) { /* 非 OK 之后 / 每 GQ_PER_PROC 次试验后主动退出：从试验文件里第一个没结果的位置继续 */
			int ni2, nr2;
			o->respawn_stops++;
			gq_tf_next(&o->tf, o->nplan, &ni2, &nr2);
			if (ni2 > o->nplan) {
				o->finished = 1;
				break;
			}
			idx = ni2;
			rep = nr2;
			continue;
		}
		{
			int code = (WIFEXITED(st) && WEXITSTATUS(st) == 97) ? GQ_R_TMO : GQ_R_CRASH;
			const char *err = WIFSIGNALED(st) ? signame(WTERMSIG(st)) : "-";
			int ni, nr, pi = o->tf.pend_idx, pr = o->tf.pend_rep;
			if (code == GQ_R_TMO)
				o->timeouts++;
			else
				o->crashes++;
			if (gq_tf_death(&o->tf, code, err, &ni, &nr) != 0) {
				CHECK(0, "死了但没有挂起的 B 行 (st=%d)", st);
				break;
			}
			deaths[nd].idx = pi;
			deaths[nd].rep = pr;
			deaths[nd].code = code;
			snprintf(deaths[nd].err, 16, "%s", err);
			nd++;
			idx = ni;
			rep = nr;
		}
	}
	{
		int done = 0, reps = 0;
		gq_summarize(o->plan, o->nplan, &o->tf, &o->cnt, 1, o->xproc, &o->in, o->cs, &done, &reps);
		o->in.use_mode = o->mode;
		o->done_planned = done;
		gq_verdict(&o->in, &o->v);
		gq_fmt_verdict_line(o->line, sizeof(o->line), &o->v, &o->in, 0, qplan ? "q" : "a");
	}
}

/* 解析 qti-ladder.txt：每级的状态字 / det；B 没有 E 的级别（进程死在里面）返回其序号，否则 -1 */
static int parse_ladder(const char *dir, struct drv *d)
{
	char p[400];
	size_t n;
	char *t, *q, *nl;
	int open_rung = -1;
	fpath(p, sizeof(p), dir, "qti-ladder.txt");
	t = slurp(p, &n);
	if (!t)
		return -1;
	for (q = t; *q; q = nl ? nl + 1 : q + strlen(q)) {
		char rn[16], k[4], stt[16], det[40], px[16];
		unsigned eg, gl;
		int ms, r;
		nl = strchr(q, '\n');
		if (nl)
			*nl = 0;
		if (q[0] != 'L')
			continue;
		if (sscanf(q, "L %15s %3s", rn, k) != 2)
			continue;
		r = gq_rung_id(rn);
		if (r < 0)
			continue;
		if (!strcmp(k, "B")) {
			open_rung = r;
			d->st[r][0] = 0;
			d->det[r][0] = 0;
		} else if (!strcmp(k, "E") && sscanf(q, "L %15s E %15s %x %x %15s %d %39s", rn, stt, &eg, &gl, px, &ms, det) == 7) {
			snprintf(d->st[r], 8, "%.7s", stt);
			snprintf(d->det[r], 24, "%.23s", det);
			if (open_rung == r)
				open_rung = -1;
		}
		if (!nl)
			break;
	}
	free(t);
	{
		int k;
		for (k = 0; k < GQ_NRG; k++)
			if (d->dead[k][0])
				memcpy(d->st[k], d->dead[k], 8);
	}
	return open_rung;
}

static void run_ladder(const char *dir, int flags, struct drv *d)
{
	int start = 0, i;
	rmf(dir, "qti-ladder.txt");
	d->selfcheck_ok = 0;
	{
		char ret[128];
		setenv("GQ_PHASE", "ladder", 1);
		gq_selfcheck(dir, ret, sizeof(ret));
		parse_ladder(dir, d);
		d->selfcheck_ok = gq_st_ok(d->st[GQ_RG_PSELF]);
	}
	if (d->selfcheck_ok)
		flags |= 1;
	for (;;) {
		pid_t pid;
		int st = 0, open_rung;
		if (d->lad_spawns >= 4 || start >= GQ_NCRUNG)
			break;
		pid = fork();
		if (pid == 0) {
			char ret[256];
			int r = gq_ladder(dir, g_pay, (size_t)g_paylen, g_pfds, g_npfds, g_payq, (size_t)g_payqlen, g_qfds, g_nqfds, start, flags, 60000, ret, sizeof(ret));
			_exit(r == 0 ? 0 : 3);
		}
		d->lad_spawns++;
		waitpid(pid, &st, 0);
		open_rung = parse_ladder(dir, d);
		if (WIFEXITED(st) && WEXITSTATUS(st) == 0) {
			d->lad_done = 1;
			break;
		}
		if (open_rung < 0) { /* 死在两级之间：不应发生 */
			CHECK(0, "梯子进程死了但没有挂起的 B (st=%d)", st);
			break;
		}
		{
			int tmo = WIFEXITED(st) && WEXITSTATUS(st) == 97;
			snprintf(d->dead[open_rung], 8, "%s", tmo ? "tmo" : "crash");
			memcpy(d->st[open_rung], d->dead[open_rung], 8);
			snprintf(d->det[open_rung], 24, "%s", WIFSIGNALED(st) ? signame(WTERMSIG(st)) : "-");
			if (tmo)
				d->lad_timeouts++;
			else
				d->lad_crashes++;
			for (i = 0; i < GQ_NCRUNG; i++)
				if (GQ_CRUNG[i] == open_rung)
					start = i + 1;
		}
	}
}

static void drive_mode(struct drv *d, int *mode, int *variant)
{
	const char *ci = d->st[GQ_RG_CIMP];
	*variant = 0;
	if (gq_st_ok(ci)) {
		if (ci[2] == 'v')
			*variant = ci[3] - '0';
		*mode = gq_st_ok(d->st[GQ_RG_CNOCL]) ? GQ_UM_GLR : GQ_UM_GLW;
	} else
		*mode = GQ_UM_IMPORT;
}

static void drive(const char *pol, const char *dir, struct drv *d, int kill_after_ms)
{
	int rc, mode_full;
	char dq[400];
	memset(d, 0, sizeof(*d));
	setenv("GQ_FAKE", pol, 1);
	setenv("GQ_TRIAL_MS", "400", 1);
	setenv("GQ_OTHER_PID", "4242", 1);
	unsetenv("GQ_MARK");
	g_orig_len = 0;
	g_glo_tried = 0;
	rc = gq_produce(dir, 1080, 2376);
	CHECK(rc == 0, "produce rc=%d info=%s", rc, g_info);
	if (rc)
		return;
	/* 生产者进程里的 p.self / p.reimp + 消费者梯子 */
	run_ladder(dir, 0, d);
	drive_mode(d, &d->mode_a, &d->variant);
	setenv("GQ_PHASE", "pass", 1);
	mode_full = d->mode_a | (d->variant << GQ_MODE_VAR_SHIFT);
	if (!strcmp(pol, "prime_bad")) {
		char mk[400];
		snprintf(mk, sizeof(mk), "%s/.mark", dir);
		unlink(mk);
		setenv("GQ_MARK", mk, 1);
	}
	run_pass(dir, g_pay, (size_t)g_paylen, g_pfds, g_npfds, mode_full, kill_after_ms, &d->a);
	unsetenv("GQ_MARK");
	d->first_ctrl1 = d->a.in.ctrl1;
	if ((d->a.in.ctrl1 == GQ_R_NOUSE || d->a.in.ctrl1 == GQ_R_BADC) && d->mode_a != GQ_UM_IMPORT) {
		/* 控制在 GL 模式下导入通过、使用失败：A 遍整体在 import 级重跑（和 Java 一样） */
		d->fell_back = 1;
		d->mode_a = GQ_UM_IMPORT;
		d->variant = 0;
		run_pass(dir, g_pay, (size_t)g_paylen, g_pfds, g_npfds, GQ_UM_IMPORT, 0, &d->a);
	}
	if (g_nqfds > 0 && g_payqlen > 0) {
		snprintf(dq, sizeof(dq), "%s/q", dir);
		run_pass(dq, g_payq, (size_t)g_payqlen, g_qfds, g_nqfds, GQ_UM_LOCK | (int)GQ_MODE_QPLAN, 0, &d->q);
		if (d->q.in.ctrl1 == GQ_R_NOUSE || d->q.in.ctrl1 == GQ_R_BADC) { /* 对照 lock 读失败：Q 也在 import 级重跑 */
			d->q_fell_back = 1;
			run_pass(dq, g_payq, (size_t)g_payqlen, g_qfds, g_nqfds, GQ_UM_IMPORT | (int)GQ_MODE_QPLAN, 0, &d->q);
		}
		d->have_q = 1;
	}
	gq_combine(&d->a.v, d->have_q ? &d->q.v : NULL, &d->comb);
	{
		char stl[GQ_NRG][8];
		memcpy(stl, d->st, sizeof(stl));
		gq_diag(stl, d->cause, sizeof(d->cause), d->hint, sizeof(d->hint));
	}
	snprintf(d->comb_line, sizeof(d->comb_line), "%s %s pass=%s level=%s strength=%s", d->comb.verdict, d->comb.reason, d->comb.pass, GQ_LV[d->comb.level & 3], d->comb.strength);
	gq_release();
}


static void dump(const char *pol, const struct drv *d)
{
	int k;
	char lad[300] = "";
	if (!getenv("GQ_DUMP"))
		return;
	for (k = 0; k < GQ_NRG; k++)
		snprintf(lad + strlen(lad), sizeof(lad) - strlen(lad), " %s=%s", GQ_RG[k], d->st[k][0] ? d->st[k] : "-");
	fprintf(stderr, "== %s\n  ladder:%s (spawns=%d crash=%d tmo=%d)\n  diag: %s %s  mode_a=%d var=%d fell_back=%d\n  A: %s spawns=%d crashes=%d tmo=%d fin=%d pf=%d\n  Q: %s spawns=%d fin=%d\n  comb: %s\n",
		pol, lad, d->lad_spawns, d->lad_crashes, d->lad_timeouts, d->cause, d->hint, d->mode_a, d->variant, d->fell_back, d->a.line, d->a.spawns, d->a.crashes, d->a.timeouts, d->a.finished,
		d->a.prime_fail, d->have_q ? d->q.line : "-", d->have_q ? d->q.spawns : 0, d->have_q ? d->q.finished : 0, d->comb_line);
}

/* 梯子状态的紧凑写法（按 GQ_RG 顺序，空写 -），和断言里的字符串比 */
static const char *lad_str(const struct drv *d, char *b, size_t cap)
{
	int k;
	b[0] = 0;
	for (k = 0; k < GQ_NRG; k++)
		snprintf(b + strlen(b), cap - strlen(b), "%s%s", k ? " " : "", d->st[k][0] ? d->st[k] : "-");
	return b;
}
#define LAD_ALL_OK "ok ok ok ok ok ok ok - ok"

static void check_drv(const char *pol, const struct drv *d, const char *lad, const char *cause, const char *hint, int mode_a, int variant, const char *av, const char *alv, const char *ast,
		      const char *comb_v, const char *comb_pass, const char *comb_lv, const char *comb_st)
{
	char b[160];
	CHECK(!strcmp(lad_str(d, b, sizeof(b)), lad), "%s：梯子 [%s]，期望 [%s]", pol, b, lad);
	CHECK(!strcmp(d->cause, cause) && !strcmp(d->hint, hint), "%s：诊断 %s %s，期望 %s %s", pol, d->cause, d->hint, cause, hint);
	CHECK(d->mode_a == mode_a && d->variant == variant, "%s：A 遍用 mode=%d variant=%d，期望 %d %d", pol, d->mode_a, d->variant, mode_a, variant);
	CHECK(!strcmp(d->a.v.verdict, av) && !strcmp(GQ_LV[d->a.v.level & 3], alv) && !strcmp(d->a.v.strength, ast), "%s：A 遍 %s", pol, d->a.line);
	CHECK(!strcmp(d->comb.verdict, comb_v) && !strcmp(d->comb.pass, comb_pass) && !strcmp(GQ_LV[d->comb.level & 3], comb_lv) && !strcmp(d->comb.strength, comb_st), "%s：合并 %s", pol,
	      d->comb_line);
}

static char *read_file(const char *dir, const char *name)
{
	char p[400];
	size_t n;
	fpath(p, sizeof(p), dir, name);
	return slurp(p, &n);
}
static int max_line(const char *t)
{
	int maxl = 0;
	const char *q;
	for (q = t; q && *q;) {
		const char *nl = strchr(q, '\n');
		int l = nl ? (int)(nl - q) : (int)strlen(q);
		if (l > maxl)
			maxl = l;
		if (!nl)
			break;
		q = nl + 1;
	}
	return maxl;
}

static void test_core2(void)
{
	struct gq_hdr hd;
	struct gq_ctx cx;
	char cls[GQ_MAXINTS], b[128];
	struct gq_counts cnt;
	struct gq_trial pl[GQ_MAXPLAN];
	void *a;
	struct gq_desc d;
	uint8_t pay[GQ_PAYMAX];
	int fds[8], nf = 0, len = 0, i, n, rel = 0, cc[GQ_NCLS] = { 0 };
	gq_load_ops();
	memset(&d, 0, sizeof(d));
	d.width = 256;
	d.height = 256;
	d.layers = 1;
	d.format = 1;
	d.usage = GQ_USAGE_CPU_READ_OFTEN | GQ_USAGE_CPU_WRITE_OFTEN | GQ_USAGE_SAMPLED | GQ_USAGE_FB;
	CHECK(OPS.allocate(&d, &a) == 0 && gq_serialize(a, pay, &len, fds, &nf) == 0 && gq_parse(pay, (size_t)len, nf, &hd) == 0, "Q 样的缓冲序列化");
	memset(&cx, 0, sizeof(cx));
	cx.pid = (uint32_t)getpid();
	cx.other_pid = 4242;
	cx.self_pid = 1;
	gq_classify(&hd, &cx, cls, &cnt);
	n = gq_plan_q(&hd, &cx, cls, pl, GQ_MAXPLAN);
	for (i = 0; i < n; i++) {
		cc[pl[i].cls]++;
		rel += gq_is_relevant_trial(&pl[i]);
	}
	CHECK(n == 22 && rel == 17 && cc[GQ_C_CTRL] == 2 && cc[GQ_C_MAGIC] == 3 && cc[GQ_C_PID] == 6 && cc[GQ_C_ID] == 8 && cc[GQ_C_GPID] == 1 && cc[GQ_C_GID] == 1 && cc[GQ_C_GPI] == 1 &&
		      cc[GQ_C_HID] == 0 && cc[GQ_C_GEOM] == 0 && cc[GQ_C_SMALL] == 0 && cc[GQ_C_OTHER] == 0 && pl[0].cls == GQ_C_CTRL && pl[n - 1].cls == GQ_C_CTRL,
	      "Q 精简计划 n=%d rel=%d", n, rel);
	/* 使用级别矩阵 */
	CHECK(gq_trial_use(GQ_UM_IMPORT, GQ_C_PID) == 0 && gq_trial_use(GQ_UM_NONE, GQ_C_CTRL) == 0 && gq_trial_use(GQ_UM_LOCK, GQ_C_PID) == GQ_UM_LOCK && gq_trial_use(GQ_UM_LOCK, GQ_C_GEOM) == 0 &&
		      gq_trial_use(GQ_UM_GLR, GQ_C_CTRL) == GQ_UM_GLW && gq_trial_use(GQ_UM_GLR, GQ_C_PID) == GQ_UM_GLR && gq_trial_use(GQ_UM_GLW, GQ_C_PID) == GQ_UM_GLW &&
		      gq_trial_use(GQ_UM_GLR, GQ_C_SMALL) == 0,
	      "gq_trial_use 矩阵");
	CHECK(gq_mode_level(GQ_UM_IMPORT) == GQ_L_IMPORT && gq_mode_level(GQ_UM_LOCK) == GQ_L_LOCK && gq_mode_level(GQ_UM_GLR) == GQ_L_GL && gq_mode_level(GQ_UM_GLW) == GQ_L_GL && gq_mode_level(0) == GQ_L_NONE,
	      "gq_mode_level");
	/* 像素比较 / err 打包 / 梯子行 */
	CHECK(gq_px_match(0xffbf8040u, 0xffbf8040u) && gq_px_match(0xffbf8041u, 0xffbf803fu) && !gq_px_match(0xffbf8043u, 0xffbf8040u) && !gq_px_match(0, 0xffbf8040u), "gq_px_match 容差 2");
	gq_pack_err(b, sizeof(b), GQ_S_IMG, 0x300c, 0);
	CHECK(!strcmp(b, "img.300c.0"), "pack_err: %s", b);
	gq_pack_err(b, sizeof(b), GQ_S_CLEAR, 0xffff, 0xffff);
	CHECK(!strcmp(b, "clear.ffff.ffff") && strlen(b) == 15, "pack_err 最长 15 字符: %s", b);
	gq_pack_err(b, sizeof(b), GQ_S_LOCK, 0, 22);
	CHECK(!strcmp(b, "lock.0.16"), "pack_err lock: %s", b);
	gq_fmt_L_B(b, sizeof(b), GQ_RG_CIMP);
	CHECK(!strcmp(b, "L c.imp B\n"), "L B 行: %s", b);
	gq_fmt_L_E(b, sizeof(b), GQ_RG_CIMP, "img", 0x300c, 0, 0, 0, 12, "v0img,v1img");
	CHECK(!strcmp(b, "L c.imp E img 300c 0 - 12 v0img,v1img\n"), "L E 行: %s", b);
	gq_fmt_L_E(b, sizeof(b), GQ_RG_CLOCK, "ok", 0, 0, 1, 0xdeadbeefu, 3, NULL);
	CHECK(!strcmp(b, "L c.lock E ok 0 0 deadbeef 3 -\n"), "L E 行（有像素、无 det）: %s", b);
	CHECK(gq_rung_id("c.nocl") == GQ_RG_CNOCL && gq_rung_id("zz") == -1, "rung id");
	CHECK(GQ_CRUNG[0] == GQ_RG_IMPCHG && GQ_CRUNG[4] == GQ_RG_CNOCL && GQ_CRUNG[5] == GQ_RG_CIMP, "c.nocl 排在 c.imp 前面");
	/* E 行里 err 包含 . 也能被试验文件解析（6 个 token） */
	{
		struct gq_tf tf;
		const char *t = "P 1 ctrl - none -\nB 1 1\nE 1 1 NOUSE img.300c.0 12\nB 1 2\nE 1 2 NOUSE clear.502.0 9\n";
		gq_tf_parse(t, strlen(t), &tf);
		CHECK(tf.res[1].r[1] == GQ_R_NOUSE && !strcmp(tf.res[1].err[1], "img.300c.0") && tf.res[1].r[2] == GQ_R_NOUSE && !strcmp(tf.res[1].err[2], "clear.502.0"), "NOUSE 的 err 带阶段码");
	}
	OPS.release(a);
	for (i = 0; i < nf; i++)
		close(fds[i]);
}

static void test_produce(const char *dir)
{
	char *nl, *nl2;
	int rc;
	setenv("GQ_FAKE", "lenient", 1);
	g_orig_len = 0;
	rc = gq_produce(dir, 1080, 2376);
	CHECK(rc == 0 && g_paylen == 4 * (13 + F_NINTS) && g_npfds == 2, "produce ok");
	CHECK(g_payqlen == 4 * (13 + F_NINTS) && g_nqfds == 2, "Q 也序列化好了 (len=%d nfds=%d)", g_payqlen, g_nqfds);
	nl = strchr(g_info, '\n');
	nl2 = nl ? strchr(nl + 1, '\n') : NULL;
	CHECK(nl != NULL && nl2 != NULL, "info 三行");
	if (nl && nl2) {
		*nl = 0;
		*nl2 = 0;
		CHECK(!strncmp(g_info, "G0 PASS qti.prod alloc=ok fmt=1 w=1080 h=2376 layers=1 usage=0x0000000000000b00 fds=2 ints=47 payload=240 layout=ok magic=GB01", 130), "qti.prod 行 1: %s", g_info);
		CHECK(strlen(g_info) <= 200 && strlen(nl + 1) <= 200 && strlen(nl2 + 1) <= 200, "qti.prod 行长度");
		CHECK(!strncmp(nl + 1, "G0 INFO qti.prod prod_pid=", 26) && strstr(nl + 1, " hdr_id=0x00002674000000") && strstr(nl + 1, " foreign_id=0x00002674000000") && strstr(nl + 1, " stride=1088"),
		      "qti.prod 行 2: %s", nl + 1);
		CHECK(!strncmp(nl2 + 1, "G0 INFO qti.prodq alloc=ok w=256 h=256 usage=0x0000000000000333 fds=2 ints=47 payload=240 layout=ok fill=ok stride=256", 117), "qti.prodq 行: %s", nl2 + 1);
	}
	CHECK(g_pinfo[0] == (uint32_t)getpid() && g_pinfo[2] == 0x2674 && g_pinfo[3] != g_phdr.h[8], "prodInfo: pid / foreign id（与主缓冲不同）");
	gq_release();
	CHECK(g_bufA == NULL && g_bufQ == NULL && g_npfds == 0 && g_nqfds == 0 && g_payqlen == 0, "release 后清空（A / B / Q）");
	/* 小缓冲（健康检查用 64x64）不分配 Q */
	g_orig_len = 0;
	rc = gq_produce(dir, 64, 64);
	CHECK(rc == 0 && g_nqfds == 0 && g_bufQ == NULL && strstr(g_info, "qti.prodq") == NULL, "64x64 不分配 Q");
	gq_release();
}

static void test_policies(const char *dir)
{
	struct drv *d = calloc(1, sizeof(*d));
	char b[200], *t;
	if (!d)
		return;
	/* lenient：全部接受；梯子全通 -> GL（C0 由生产者写、消费者只读），Q 在 lock 级接受 */
	drive("lenient", dir, d, 0);
	dump("lenient", d);
	check_drv("lenient", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_GLR, 0, "ACCEPTS_REWRITE", "gl", "weak", "ACCEPTS_REWRITE", "aq", "gl", "weak");
	CHECK(d->lad_done && d->lad_spawns == 1 && d->selfcheck_ok, "lenient：梯子一个进程跑完");
	CHECK(d->a.finished && d->a.spawns == 4 && d->a.respawn_stops == 3 && d->a.nplan == 77, "lenient：每 20 次试验换一个进程，4 个进程跑完 (spawns=%d stops=%d)", d->a.spawns, d->a.respawn_stops);
	CHECK(!strcmp(d->a.v.rejects, "none") && d->a.v.strong == 0 && !strcmp(d->a.v.reason, "no_pos_control"), "lenient：魔数改写也全被接受 -> 没有正对照，弱结论 (reason=%s)", d->a.v.reason);
	CHECK(d->a.in.rel_planned == 17 && d->a.in.rel_done == 17 && d->a.in.n_pid == 1 && d->a.in.n_id == 2 && d->a.in.mag_done == 3 && d->a.in.mag_ok == 3, "lenient 计数 rel=%d/%d", d->a.in.rel_done,
	      d->a.in.rel_planned);
	CHECK(d->a.cs[GQ_C_PID].planned == 6 && d->a.cs[GQ_C_PID].trials == 6 && d->a.cs[GQ_C_PID].n[GQ_R_OK] == 6, "lenient: qti.cls.pid trials=6 ok=6");
	CHECK(d->have_q && d->q.finished && d->q.nplan == 22 && d->q.in.rel_planned == 17 && d->q.in.rel_done == 17 && !strcmp(d->q.v.verdict, "ACCEPTS_REWRITE") && !strcmp(GQ_LV[d->q.v.level & 3], "lock") &&
		      d->q.v.strong == 0,
	      "lenient：Q 遍 22 个试验、lock 级接受：%s", d->q.line);
	CHECK(d->comb.lvl_a == GQ_L_GL && d->comb.lvl_q == GQ_L_LOCK && d->comb.strong == 0, "lenient：lvl_a=gl lvl_q=lock");
	{
		char l[256];
		gq_fmt_cls_line(l, sizeof(l), GQ_C_PID, 1, &d->a.cs[GQ_C_PID]);
		CHECK(!strcmp(l, "G0 INFO qti.cls.pid ints=1 trials=6 ok=6 rej=0 desc=0 nouse=0 badc=0 crash=0 tmo=0"), "cls 行: %s", l);
		gq_fmt_trial_line(l, sizeof(l), 2, &d->a.plan[1], &d->a.tf.res[2], d->a.mode);
		CHECK(!strncmp(l, "G0 INFO qti.t.002 c=pid t=i3 m=zero v=00000000 r=OK r2=- e=- ms=", 62) && strstr(l, " u=gl"), "trial 行: %s", l);
		gq_fmt_trial_line(l, sizeof(l), 20, &d->a.plan[19], &d->a.tf.res[20], d->a.mode);
		CHECK(strstr(l, " u=") != NULL, "trial 行带 u=: %s", l);
		CHECK(strlen(d->a.line) <= 200 && strlen(d->q.line) <= 200, "verdict 行 <= 200 字节");
	}
	/* 试验文件 / meta / 梯子文件 */
	t = read_file(dir, "qti-trials.txt");
	{
		int np = 0, nb = 0, ne = 0;
		const char *q;
		for (q = t; q && *q;) {
			const char *nl = strchr(q, '\n');
			np += q[0] == 'P';
			nb += q[0] == 'B';
			ne += q[0] == 'E';
			if (!nl)
				break;
			q = nl + 1;
		}
		CHECK(np == 77 && nb == 77 && ne == 77 && max_line(t) <= 160, "试验文件 P=%d B=%d E=%d maxlen=%d", np, nb, ne, max_line(t));
	}
	free(t);
	t = read_file(dir, "qti-meta.txt");
	CHECK(t != NULL, "meta 存在");
	if (t) {
		CHECK(max_line(t) <= 200, "meta 行 <= 200 字节 (%d)", max_line(t));
		CHECK(strstr(t, "G0 PASS qti.ctrl ok1=1 r1=OK xproc=1 ") && strstr(t, " recv=ok desc=same id=same use=ok color=ok lock_cpu=EINVAL(expected) st=- eglE=- glE=- mode=gl"), "meta 里有 PASS qti.ctrl（含 st= mode=）");
		CHECK(strstr(t, "G0 INFO qti.ctrl ok2=1 r2=OK"), "meta 里有 ctrl2 行");
		CHECK(strstr(t, "G0 INFO qti.gl.open.cons rc=0 st=ok "), "meta 里有消费者 GL 环境行");
		CHECK(strstr(t, "G0 INFO qti.hdr n=13 v=47423031,00000438,00000948,") && strstr(t, "G0 INFO qti.ints n=47 magic=1 pid=1 id=2 geom=4 size=2 small=10 other=27 idhi_eq_pid=0"), "meta: qti.hdr / qti.ints");
		CHECK(strstr(t, "G0 INFO qti.map.01 0:6d736d67/M 1:0000000c/s 2:00000b00/G 3:"), "meta: qti.map.01 前几项");
		free(t);
	}
	t = read_file(dir, "qti-ladder.txt");
	CHECK(t && max_line(t) <= 200 && strstr(t, "L p.self E ok ") && strstr(t, "L c.imp E ok ") && strstr(t, "G0 INFO qti.gl.c.imp.v0 st=ok ") && strstr(t, "G0 INFO qti.gl.open.prod rc=0 st=ok "),
	      "梯子文件 (maxlen=%d)", t ? max_line(t) : -1);
	free(t);
	t = read_file(dir, "q/qti-meta.txt");
	CHECK(t && strstr(t, "G0 PASS qti.ctrl ok1=1 r1=OK xproc=1 ") && strstr(t, " use=ok color=ok ") && strstr(t, "mode=lock"), "Q 遍的 meta：lock 级对照通过");
	free(t);

	/* strict_pid：梯子全通，A / Q 都拒绝 */
	drive("strict_pid", dir, d, 0);
	dump("strict_pid", d);
	check_drv("strict_pid", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_GLR, 0, "REJECTS_REWRITE", "gl", "conclusive", "REJECTS_REWRITE", "aq", "gl", "conclusive");
	CHECK(!strcmp(d->a.v.rejects, "pid,gpid,gpi") && !d->a.v.crash && !strcmp(d->comb.rejects, "pid,gpid,gpi"), "strict_pid -> %s", d->a.line);
	CHECK(d->a.cs[GQ_C_PID].n[GQ_R_REJ] == 6 && d->a.cs[GQ_C_ID].n[GQ_R_OK] == 8 && d->a.cs[GQ_C_GPID].n[GQ_R_REJ] == 1 && d->a.cs[GQ_C_GID].n[GQ_R_OK] == 1, "strict_pid 逐类计数");
	{
		int i2;
		for (i2 = 1; i2 <= d->a.nplan; i2++)
			if (d->a.plan[i2 - 1].cls == GQ_C_PID)
				CHECK(d->a.tf.res[i2].r[1] == GQ_R_REJ && d->a.tf.res[i2].r[2] == GQ_R_REJ, "非 OK 跑第二次且相同");
	}
	CHECK(!strcmp(d->q.v.verdict, "REJECTS_REWRITE") && !strcmp(GQ_LV[d->q.v.level & 3], "lock"), "strict_pid：Q 遍也拒绝（lock 级）");
	/* strict_id */
	drive("strict_id", dir, d, 0);
	check_drv("strict_id", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_GLR, 0, "REJECTS_REWRITE", "gl", "conclusive", "REJECTS_REWRITE", "aq", "gl", "conclusive");
	CHECK(!strcmp(d->a.v.rejects, "id,gid,gpi"), "strict_id -> %s", d->a.line);
	/* magic_only：魔数被改会被拒（正对照），接受身份整数改写 -> GL 级 strong */
	drive("magic_only", dir, d, 0);
	check_drv("magic_only", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_GLR, 0, "ACCEPTS_REWRITE", "gl", "strong", "ACCEPTS_REWRITE", "aq", "gl", "strong");
	CHECK(d->a.v.strong == 1 && d->comb.strong == 1 && d->a.cs[GQ_C_MAGIC].n[GQ_R_REJ] == 3 && !strcmp(d->q.v.strength, "medium") && d->q.v.strong == 0,
	      "magic_only -> %s（magic 类被拒 %d 次；Q 遍最多 medium）", d->a.line, d->a.cs[GQ_C_MAGIC].n[GQ_R_REJ]);
	/* crash_on_zero */
	drive("crash_on_zero", dir, d, 0);
	dump("crash_on_zero", d);
	CHECK(d->a.finished && !d->a.respawn_cap_hit && d->a.crashes == 6 && d->a.spawns == 9, "crash_on_zero：崩溃 %d 次，重启 %d 次 (<=60)", d->a.crashes, d->a.spawns - 1);
	check_drv("crash_on_zero", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_GLR, 0, "REJECTS_REWRITE", "gl", "conclusive", "REJECTS_REWRITE", "aq", "gl", "conclusive");
	CHECK(!strcmp(d->a.v.reason, "unsafe") && d->a.v.crash == 1 && !strcmp(d->a.v.rejects, "pid,gpid,gpi") && !strcmp(d->comb.reason, "unsafe") && d->comb.crash == 1, "crash_on_zero -> %s", d->a.line);
	CHECK(d->a.cs[GQ_C_PID].n[GQ_R_CRASH] == 1 && d->a.cs[GQ_C_PID].n[GQ_R_OK] == 5, "crash_on_zero: pid 类 1 个 CRASH 5 个 OK");
	/* hang_on_inc */
	drive("hang_on_inc", dir, d, 0);
	CHECK(d->a.finished && d->a.timeouts == 2 && d->a.crashes == 0 && d->a.spawns == 6, "hang_on_inc：TMO %d 次，重启 %d 次", d->a.timeouts, d->a.spawns - 1);
	CHECK(!strcmp(d->a.v.verdict, "REJECTS_REWRITE") && d->a.v.crash == 1 && !strcmp(d->a.v.reason, "unsafe") && !strcmp(d->a.v.rejects, "pid") && d->a.cs[GQ_C_PID].n[GQ_R_TMO] == 1, "hang_on_inc -> %s",
	      d->a.line);
	/* bad_color：接受了但读回颜色不对 = 「接受但不可用」，不是拒绝；Q 的 lock 接受不能把它翻成接受 */
	drive("bad_color", dir, d, 0);
	dump("bad_color", d);
	check_drv("bad_color", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_GLR, 0, "INCONCLUSIVE", "gl", "none", "INCONCLUSIVE", "aq", "gl", "none");
	CHECK(!strcmp(d->a.v.reason, "accepted_unusable") && !strcmp(d->a.v.rejects, "pid,id,gpid,gid,gpi") && d->a.cs[GQ_C_PID].n[GQ_R_BADC] == 6 && d->a.cs[GQ_C_CTRL].n[GQ_R_OK] == 2 &&
		      d->a.cs[GQ_C_GEOM].n[GQ_R_OK] == 4 && d->a.cs[GQ_C_SIZE].n[GQ_R_OK] == 4 && !strcmp(d->comb.reason, "accepted_unusable") && !strcmp(d->q.v.verdict, "ACCEPTS_REWRITE"),
	      "bad_color -> %s (BADC pid=%d；几何 / 大小只到 describe，不读回，所以 OK)", d->a.line, d->a.cs[GQ_C_PID].n[GQ_R_BADC]);

	/* ---- 以下是 v117 实机症状（对照 NOUSE）和各种梯子结局 ---- */
	/* no_gl：所有进程 gl_open 失败 -> A 遍降到 import 级（不再 ctrl_no_gpu_use 就停），Q 在 lock 级；诊断 gl_open_failed */
	drive("no_gl", dir, d, 0);
	dump("no_gl", d);
	check_drv("no_gl", d, "nogl na nogl nogl na ok ok - ok", "gl_open_failed", "A", GQ_UM_IMPORT, 0, "ACCEPTS_REWRITE", "import", "weak", "ACCEPTS_REWRITE", "aq", "import", "weak");
	CHECK(d->a.finished && !d->a.prime_fail && d->comb.lvl_q == GQ_L_LOCK && d->comb.strong == 0, "no_gl：import 级 weak，Q 仍到 lock 级");
	t = read_file(dir, "qti-ladder.txt");
	CHECK(t && strstr(t, "G0 INFO qti.gl.open.prod rc=-3 st=display eglE=3001 "), "no_gl：梯子文件里有 GL 环境失败行");
	free(t);
	t = read_file(dir, "qti-meta.txt");
	CHECK(t && strstr(t, "G0 PASS qti.ctrl ok1=1 r1=OK ") && strstr(t, " use=na color=na ") && strstr(t, "mode=imp"), "no_gl：import 级对照 use=na mode=imp");
	free(t);
	/* cons_nogl：只有消费者的 GL 环境失败（生产者 p.self 能用） */
	drive("cons_nogl", dir, d, 0);
	check_drv("cons_nogl", d, "ok ok nogl nogl nogl ok ok - ok", "gl_open_failed", "A", GQ_UM_IMPORT, 0, "ACCEPTS_REWRITE", "import", "weak", "ACCEPTS_REWRITE", "aq", "import", "weak");
	t = read_file(dir, "qti-ladder.txt");
	CHECK(t && strstr(t, "G0 INFO qti.gl.open.prod rc=0 ") && strstr(t, "G0 INFO qti.gl.open.cons rc=-3 st=display "), "cons_nogl：梯子文件里记了生产者 GL 正常、消费者 GL 环境失败");
	free(t);
	/* imp_nouse：recv 导入的缓冲 GL 使用在 img 阶段失败、自己分配的正常（C 类） -> A 遍在 import 级，仍有结论 */
	drive("imp_nouse", dir, d, 0);
	dump("imp_nouse", d);
	check_drv("imp_nouse", d, "ok img ok img img ok ok - ok", "imported_handle_gpu_use", "C", GQ_UM_IMPORT, 0, "ACCEPTS_REWRITE", "import", "weak", "ACCEPTS_REWRITE", "aq", "import", "weak");
	t = read_file(dir, "qti-ladder.txt");
	CHECK(t && strstr(t, "G0 INFO qti.gl.c.imp.v0 st=img eglE=300c ") && strstr(t, "G0 INFO qti.gl.c.imp.v2 st=img eglE=300c ") && strstr(t, "L c.imp E img 300c 0 - ") &&
		      strstr(t, "v0img,v1img,v2img"),
	      "imp_nouse：梯子里每个变体的失败阶段 + egl 码都在");
	free(t);
	/* imp_nouse_strict_pid：A 在 import 级就能拒绝（确凿），不依赖 GL */
	drive("imp_nouse_strict_pid", dir, d, 0);
	check_drv("imp_nouse_strict_pid", d, "ok img ok img img ok ok - ok", "imported_handle_gpu_use", "C", GQ_UM_IMPORT, 0, "REJECTS_REWRITE", "import", "conclusive", "REJECTS_REWRITE", "aq", "import",
		  "conclusive");
	CHECK(!strcmp(d->a.v.rejects, "pid,gpid,gpi"), "imp_nouse_strict_pid -> %s", d->a.line);
	/* imp_nouse_v2：只有变体 2（renderbuffer）能用 -> GL 级、变体 2 */
	drive("imp_nouse_v2", dir, d, 0);
	check_drv("imp_nouse_v2", d, "ok img ok okv2 okv2 ok ok - ok", "gl_variant_needed", "B", GQ_UM_GLR, 2, "ACCEPTS_REWRITE", "gl", "weak", "ACCEPTS_REWRITE", "aq", "gl", "weak");
	/* ctrl_nouse：梯子里导入缓冲能用，进 A 遍后对照读回失败（v117 原样）-> 第一次 ctrl1 = NOUSE，A 遍降成 import 重跑 */
	drive("ctrl_nouse", dir, d, 0);
	dump("ctrl_nouse", d);
	CHECK(d->first_ctrl1 == GQ_R_NOUSE && d->fell_back && d->q_fell_back == 0, "ctrl_nouse：第一次 A 遍对照 NOUSE，降级重跑");
	check_drv("ctrl_nouse", d, LAD_ALL_OK, "gl_use_ok", "-", GQ_UM_IMPORT, 0, "ACCEPTS_REWRITE", "import", "weak", "ACCEPTS_REWRITE", "aq", "import", "weak");
	/* own_bad：自己分配的缓冲 GL 失败而导入的正常（p.self 不通 -> 没有生产者写 C0，c.nocl na -> 每个试验自己清屏的 GLW 模式） */
	drive("own_bad", dir, d, 0);
	check_drv("own_bad", d, "fbo na fbo ok na ok ok - ok", "gl_use_ok", "-", GQ_UM_GLW, 0, "ACCEPTS_REWRITE", "gl", "weak", "ACCEPTS_REWRITE", "aq", "gl", "weak");
	/* gl_dead：所有 GL 使用都失败 -> recipe_or_platform，import 级 */
	drive("gl_dead", dir, d, 0);
	check_drv("gl_dead", d, "tex na tex tex na ok ok - ok", "recipe_or_platform", "B", GQ_UM_IMPORT, 0, "ACCEPTS_REWRITE", "import", "weak", "ACCEPTS_REWRITE", "aq", "import", "weak");
	/* q_lock_bad：Q 的 lock 对照失败 -> Q 遍降成 import 重跑；A 遍照常 */
	drive("q_lock_bad", dir, d, 0);
	dump("q_lock_bad", d);
	check_drv("q_lock_bad", d, "ok ok ok ok ok lock ok - ok", "gl_use_ok", "-", GQ_UM_GLR, 0, "ACCEPTS_REWRITE", "gl", "weak", "ACCEPTS_REWRITE", "aq", "gl", "weak");
	CHECK(d->q_fell_back && !strcmp(GQ_LV[d->q.v.level & 3], "import") && d->comb.lvl_q == GQ_L_IMPORT, "q_lock_bad：Q 遍降成 import");
	/* ladder_crash：梯子里某一级把进程弄崩 -> B 无 E 记 crash，下一个进程从下一级继续；A 遍 import 级 */
	drive("ladder_crash", dir, d, 0);
	dump("ladder_crash", d);
	check_drv("ladder_crash", d, "ok ok ok crash crash ok ok - ok", "imported_handle_gpu_use", "C", GQ_UM_IMPORT, 0, "ACCEPTS_REWRITE", "import", "weak", "ACCEPTS_REWRITE", "aq", "import", "weak");
	CHECK(d->lad_crashes == 2 && d->lad_spawns == 2, "ladder_crash：崩溃 %d 次，进程 %d 个", d->lad_crashes, d->lad_spawns);
	/* prime_bad：第一个进程正常，之后的新进程里原样句柄都 recv 不了 -> 返回 stopped=prime_fail，不在不干净的状态上继续；Q 遍仍可单独给出弱结论 */
	drive("prime_bad", dir, d, 0);
	dump("prime_bad", d);
	CHECK(d->a.prime_fail && !d->a.finished && d->a.spawns == 2 && d->a.done_planned == 20, "prime_bad：第 2 个进程 prime 失败后停 (spawns=%d done=%d)", d->a.spawns, d->a.done_planned);
	CHECK(!strcmp(d->a.v.verdict, "INCONCLUSIVE") && !strcmp(d->a.v.reason, "budget"), "prime_bad -> %s", d->a.line);
	CHECK(!strcmp(d->comb.verdict, "ACCEPTS_REWRITE") && !strcmp(d->comb.pass, "q") && !strcmp(GQ_LV[d->comb.level & 3], "lock") && d->comb.strong == 0, "prime_bad：A 没结论、Q lock 级接受 -> %s", d->comb_line);
	/* 被「Java」SIGKILL：只丢一个试验，续跑后完整 */
	drive("slow", dir, d, 100);
	CHECK(d->a.finished && d->a.crashes == 1 && d->a.spawns >= 2, "SIGKILL 一次：崩溃 %d、spawns %d", d->a.crashes, d->a.spawns);
	/* 被杀的那次 rep 1 是 CRASH、rep 2 在新进程里 OK：相关试验上算 flaky；任何情况都不能判 REJECTS */
	CHECK(strcmp(d->a.v.verdict, "REJECTS_REWRITE") != 0 && !d->a.v.crash, "slow（被杀一次）-> %s", d->a.line);
	{
		int cnt_crash = 0, cnt_ok = 0, i2;
		for (i2 = 1; i2 <= d->a.nplan; i2++) {
			if (d->a.tf.res[i2].r[1] == GQ_R_CRASH)
				cnt_crash++;
			if (d->a.tf.res[i2].r[1] == GQ_R_OK || d->a.tf.res[i2].r[2] == GQ_R_OK)
				cnt_ok++;
		}
		CHECK(cnt_crash == 1 && cnt_ok == d->a.nplan, "被杀只丢 1 个试验（第二次重跑为 OK）：crash=%d ok=%d/%d", cnt_crash, cnt_ok, d->a.nplan);
	}
	t = read_file(dir, "qti-trials.txt");
	{
		int np = 0;
		const char *q;
		for (q = t; q && *q;) {
			const char *nl = strchr(q, '\n');
			np += q[0] == 'P';
			if (!nl)
				break;
			q = nl + 1;
		}
		CHECK(np == 77, "续跑后 P 行仍只有一份 (=%d)", np);
	}
	free(t);
	(void)b;
	free(d);
}

int main(int argc, char **argv)
{
	const char *dir = argc > 1 ? argv[1] : "/tmp";
	const char *vec = argc > 2 ? argv[2] : "tools/qti-vectors.txt";
	const char *vec2 = argc > 3 ? argv[3] : "tools/qti-combine-vectors.txt";
	signal(SIGPIPE, SIG_IGN);
	g_main_pid = getpid();
	test_core(dir);
	test_core2();
	test_tf();
	test_vectors(vec);
	test_combine_vectors(vec2);
	test_produce(dir);
	test_policies(dir);
	if (g_fail) {
		fprintf(stderr, "qti FAIL (%d)\n", g_fail);
		return 1;
	}
	printf("qti ok\n");
	return 0;
}
