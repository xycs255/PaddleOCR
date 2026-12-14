/*
 * gpuqti_host_test.c - gpuqti_core.h / gpuqti_jni.c 的 host 自检（-DGQ_SELFTEST：AHB / EGL 由假实现代替）。
 * 用法：gq-host <工作目录> <qti-vectors.txt>      跑全部；成功打印 "qti ok" 退出 0。
 * 假实现按环境变量 GQ_FAKE 选策略：lenient strict_pid strict_id magic_only crash_on_zero hang_on_inc bad_color no_gl slow。
 * 「Java 的角色」由 drive() 扮演：fork 出消费者、按退出状态判 CRASH / TMO、读试验文件续跑（<= 10 次重启）。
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
struct fbuf {
	uint32_t w, h, stride, format, layers;
	uint64_t usage, id;
	int memfd;
};
static uint32_t g_counter = 0x10;
static uint32_t g_fake_prod_pid;
static uint8_t g_orig_pay[GQ_PAYMAX];
static int g_orig_len;
static const char *policy(void)
{
	const char *p = getenv("GQ_FAKE");
	return p ? p : "lenient";
}

static int f_allocate(const struct gq_desc *d, void **out)
{
	struct fbuf *b = calloc(1, sizeof(*b));
	if (!b)
		return -12;
	b->w = d->width;
	b->h = d->height;
	b->layers = d->layers;
	b->format = d->format;
	b->usage = d->usage;
	b->stride = (d->width + 63) & ~63u;
	b->id = ((uint64_t)0x2674 << 32) | ++g_counter;
	b->memfd = memfd_create("fake-ahb", MFD_CLOEXEC);
	if (b->memfd < 0 || ftruncate(b->memfd, 4096) != 0) {
		free(b);
		return -12;
	}
	g_fake_prod_pid = (uint32_t)getpid();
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
	(void)p;
	return -EINVAL; /* 无 CPU 位：必然失败 */
}
static int f_getid(const void *p, uint64_t *id)
{
	*id = ((const struct fbuf *)p)->id;
	return 0;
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
static int g_last_mutated; /* 最近一次 recv 的载荷是否和原始不同（给 bad_color 用） */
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
	const char *pol = policy();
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
	if (!strcmp(pol, "slow"))
		usleep(10 * 1000);
	if (!strcmp(pol, "strict_pid") && h.ints[3] != g_fake_prod_pid)
		goto rej;
	if (!strcmp(pol, "strict_id") && (h.ints[4] != h.h[7] || h.ints[5] != h.h[8]))
		goto rej;
	if (!strcmp(pol, "magic_only") && h.ints[0] != 0x6d736d67u)
		goto rej;
	if (!strcmp(pol, "crash_on_zero") && h.ints[3] == 0)
		abort();
	if (!strcmp(pol, "hang_on_inc") && h.ints[3] == g_fake_prod_pid + 1)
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
	for (i = 1; i < nf; i++)
		close(fds[i]);
	*out = b;
	return 0;
rej:
	for (i = 0; i < nf; i++)
		close(fds[i]);
	return -EINVAL;
}
static int g_prime_bad_active;
static int f_gl_open(void)
{
	if (!strcmp(policy(), "prime_bad") && getenv("GQ_MARK")) { /* 第一个消费者进程正常；之后的新进程里 GL 使用全部失败（模拟被弄坏的驱动状态） */
		if (access(getenv("GQ_MARK"), F_OK) == 0)
			g_prime_bad_active = 1;
		else {
			FILE *mf = fopen(getenv("GQ_MARK"), "w");
			if (mf)
				fclose(mf);
		}
	}
	return strcmp(policy(), "no_gl") ? 0 : -1;
}
static int f_gl_use(void *p, int w, int h, int clear, uint32_t rgba, uint32_t *rb)
{
	struct fbuf *b = p;
	uint32_t v = 0;
	(void)w;
	(void)h;
	if (!strcmp(policy(), "no_gl") || g_prime_bad_active)
		return 1;
	if (clear && pwrite(b->memfd, &rgba, 4, 0) != 4)
		return 3;
	if (pread(b->memfd, &v, 4, 0) != 4)
		return 3;
	if (!strcmp(policy(), "bad_color") && g_last_mutated)
		v ^= 0x00ffffffu;
	*rb = v;
	return 0;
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
static void test_vectors(const char *path)
{
	size_t n;
	char *txt = slurp(path, &n), *p, *e;
	int lineno = 0, cnt = 0;
	if (!txt) {
		CHECK(0, "读不到 %s", path);
		return;
	}
	char *end = txt ? txt + n : NULL;
	for (p = txt; p && p < end; p = e + 1) {
		char name[48], c1[12], c2[12], gpi[8], rej[64], arrow[8], ev[24], er[40], erej[64];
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
		got = sscanf(p, "%47s %d %11s %11s %d %d %d %d %d %d %d %d %d %d %7s %d %d %63s %7s %23s %39s %d %d %63s", name, &po, c1, c2, &xp, &rp, &rd, &np, &ni, &ok, &sb, &od, &fl,
			     &cr, gpi, &md, &mo, rej, arrow, ev, er, &es, &ec, erej);
		if (got != 24 || strcmp(arrow, "=>")) {
			CHECK(0, "向量第 %d 行格式错 (got=%d)", lineno, got);
			continue;
		}
		memset(&in, 0, sizeof(in));
		in.prod_ok = po;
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
		CHECK(!strcmp(o.verdict, ev) && !strcmp(o.reason, er) && o.strong == es && o.crash == ec && !strcmp(o.rejects, erej),
		      "向量 %s：得到 %s %s %d %d %s，期望 %s %s %d %d %s", name, o.verdict, o.reason, o.strong, o.crash, o.rejects, ev, er, es, ec, erej);
		cnt++;
	}
	CHECK(cnt >= 30, "向量条数 %d", cnt);
	free(txt);
}

/* ------------------------------------------------------------------ */
/* 4. 「Java」：fork 消费者、判 CRASH / TMO、续跑                           */
/* ------------------------------------------------------------------ */
struct drv {
	int spawns, crashes, timeouts, respawn_cap_hit, finished, nplan, done_planned, prime_fail, respawn_stops;
	struct gq_tf tf;
	struct gq_trial plan[GQ_MAXPLAN];
	struct gq_counts cnt;
	struct gq_vin in;
	struct gq_vout v;
	struct gq_clsum cs[GQ_NCLS];
	int xproc;
	char verdict_line[256];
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

static void drive(const char *pol, const char *dir, struct drv *o, int kill_after_ms)
{
	int idx = 0, rep = 1, rc, i;
	struct { int idx, rep, code; char err[16]; } deaths[64];
	int nd = 0;
	struct gq_hdr hd;
	struct gq_ctx cx;
	char cls[GQ_MAXINTS];
	memset(o, 0, sizeof(*o));
	setenv("GQ_FAKE", pol, 1);
	setenv("GQ_TRIAL_MS", "400", 1);
	setenv("GQ_OTHER_PID", "4242", 1);
	rmf(dir, "qti-trials.txt");
	rmf(dir, "qti-meta.txt");
	g_orig_len = 0;
	rc = gq_produce(dir, 1080, 2376);
	CHECK(rc == 0, "produce rc=%d info=%s", rc, g_info);
	if (rc)
		return;
	gq_parse(g_pay, (size_t)g_paylen, g_npfds, &hd);
	memset(&cx, 0, sizeof(cx));
	cx.pid = g_pinfo[0];
	cx.tid = g_pinfo[1];
	cx.fid_hi = g_pinfo[2];
	cx.fid_lo = g_pinfo[3];
	cx.other_pid = 4242;
	cx.self_pid = 1;
	gq_classify(&hd, &cx, cls, &o->cnt);
	o->nplan = gq_plan(&hd, &cx, cls, o->plan, GQ_MAXPLAN);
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
			int r = gq_consume(dir, g_pay, (size_t)g_paylen, g_pfds, g_npfds, g_pinfo, idx, rep, 60000, ret, sizeof(ret));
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
		if (WIFEXITED(st) && WEXITSTATUS(st) == 11) { /* 新进程的 prime 失败：停 */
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
		o->done_planned = done;
		gq_verdict(&o->in, &o->v);
		gq_fmt_verdict_line(o->verdict_line, sizeof(o->verdict_line), &o->v, &o->in, 0);
	}
	gq_release();
}

static void test_policies(const char *dir)
{
	struct drv d;
	/* lenient：全部接受 */
	drive("lenient", dir, &d, 0);
	CHECK(d.finished && d.spawns == 4 && d.respawn_stops == 3 && d.nplan == 77, "lenient：每 20 次试验换一个进程，4 个进程跑完 (spawns=%d stops=%d)", d.spawns, d.respawn_stops);
	CHECK(!strcmp(d.v.verdict, "ACCEPTS_REWRITE") && d.v.strong == 0 && !strcmp(d.v.rejects, "none"), "lenient -> %s", d.verdict_line);
	CHECK(d.in.rel_planned == 17 && d.in.rel_done == 17 && d.in.n_pid == 1 && d.in.n_id == 2, "lenient 计数 rel=%d/%d", d.in.rel_done, d.in.rel_planned);
	CHECK(d.cs[GQ_C_PID].planned == 6 && d.cs[GQ_C_PID].trials == 6 && d.cs[GQ_C_PID].n[GQ_R_OK] == 6, "lenient: qti.cls.pid trials=6 ok=6");
	CHECK(d.in.mag_done == 3 && d.in.mag_ok == 3 && !strcmp(d.v.reason, "no_pos_control") && d.v.strong == 0, "lenient：魔数改写也全被接受 -> 没有正对照，弱结论 (mag=%d/%d reason=%s)", d.in.mag_ok, d.in.mag_done, d.v.reason);
	{
		char l[256];
		gq_fmt_cls_line(l, sizeof(l), GQ_C_PID, 1, &d.cs[GQ_C_PID]);
		CHECK(!strcmp(l, "G0 INFO qti.cls.pid ints=1 trials=6 ok=6 rej=0 desc=0 nouse=0 badc=0 crash=0 tmo=0"), "cls 行: %s", l);
		gq_fmt_trial_line(l, sizeof(l), 2, &d.plan[1], &d.tf.res[2]);
		CHECK(!strncmp(l, "G0 INFO qti.t.002 c=pid t=i3 m=zero v=00000000 r=OK r2=- e=- ms=", 62), "trial 行: %s", l);
	}
	/* 试验文件：P 行只有一份、每行 <= 160 字节、B/E 成对 */
	{
		char p[400];
		size_t n;
		char *t, *q;
		int np = 0, nb = 0, ne = 0, maxl = 0;
		fpath(p, sizeof(p), dir, "qti-trials.txt");
		t = slurp(p, &n);
		for (q = t; q && *q;) {
			char *nl = strchr(q, '\n');
			int l = nl ? (int)(nl - q) : (int)strlen(q);
			if (l > maxl)
				maxl = l;
			np += q[0] == 'P';
			nb += q[0] == 'B';
			ne += q[0] == 'E';
			if (!nl)
				break;
			q = nl + 1;
		}
		CHECK(np == 77 && nb == 77 && ne == 77 && maxl <= 160, "试验文件 P=%d B=%d E=%d maxlen=%d", np, nb, ne, maxl);
		free(t);
	}
	/* meta 文件 */
	{
		char p[400];
		size_t n;
		char *t, *q;
		int maxl = 0, ok_ctrl = 0, nmap = 0, ok2 = 0;
		fpath(p, sizeof(p), dir, "qti-meta.txt");
		t = slurp(p, &n);
		CHECK(t != NULL, "meta 存在");
		for (q = t; t && *q;) {
			char *nl = strchr(q, '\n');
			int l = nl ? (int)(nl - q) : (int)strlen(q);
			if (l > maxl)
				maxl = l;
			if (!strncmp(q, "G0 PASS qti.ctrl ok1=1 r1=OK xproc=1 ", 37) && strstr(q, " recv=ok desc=same id=same use=ok color=ok lock_cpu=EINVAL(expected)"))
				ok_ctrl = 1;
			if (!strncmp(q, "G0 INFO qti.map.", 16))
				nmap++;
			if (!strncmp(q, "G0 INFO qti.ctrl ok2=1 r2=OK", 28))
				ok2 = 1;
			if (!nl)
				break;
			q = nl + 1;
		}
		CHECK(maxl <= 200, "meta 行 <= 200 字节 (%d)", maxl);
		CHECK(ok_ctrl, "meta 里有 PASS qti.ctrl（xproc=1 …）");
		CHECK(nmap == 5, "qti.map 行数 5 (=%d)", nmap);
		CHECK(ok2, "meta 里有 ctrl2 行");
		CHECK(t && strstr(t, "G0 INFO qti.hdr n=13 v=47423031,00000438,00000948,") && strstr(t, "G0 INFO qti.ints n=47 magic=1 pid=1 id=2 geom=4 size=2 small=10 other=27 idhi_eq_pid=0"),
		      "meta: qti.hdr / qti.ints");
		CHECK(t && strstr(t, "G0 INFO qti.map.01 0:6d736d67/M 1:0000000c/s 2:00000b00/G 3:"), "meta: qti.map.01 前几项");
		free(t);
	}
	/* qti.prod 行 */
	{
		char *nl = strchr(g_info, '\n');
		(void)nl;
	}
	/* strict_pid */
	drive("strict_pid", dir, &d, 0);
	CHECK(d.finished && !strcmp(d.v.verdict, "REJECTS_REWRITE") && !strcmp(d.v.rejects, "pid,gpid,gpi") && !d.v.crash, "strict_pid -> %s", d.verdict_line);
	CHECK(d.cs[GQ_C_PID].n[GQ_R_REJ] == 6 && d.cs[GQ_C_ID].n[GQ_R_OK] == 8 && d.cs[GQ_C_GPID].n[GQ_R_REJ] == 1 && d.cs[GQ_C_GID].n[GQ_R_OK] == 1, "strict_pid 逐类计数");
	{
		/* 两次结果一致：stable */
		int i2;
		for (i2 = 1; i2 <= d.nplan; i2++)
			if (d.plan[i2 - 1].cls == GQ_C_PID)
				CHECK(d.tf.res[i2].r[1] == GQ_R_REJ && d.tf.res[i2].r[2] == GQ_R_REJ, "非 OK 跑第二次且相同");
	}
	/* strict_id */
	drive("strict_id", dir, &d, 0);
	CHECK(!strcmp(d.v.verdict, "REJECTS_REWRITE") && !strcmp(d.v.rejects, "id,gid,gpi"), "strict_id -> %s", d.verdict_line);
	/* magic_only：魔数被改会被拒，但不是相关类 */
	drive("magic_only", dir, &d, 0);
	CHECK(!strcmp(d.v.verdict, "ACCEPTS_REWRITE") && d.cs[GQ_C_MAGIC].n[GQ_R_REJ] >= 2 && d.cs[GQ_C_MAGIC].n[GQ_R_OK] >= 0, "magic_only -> %s（magic 类被拒 %d 次）", d.verdict_line,
	      d.cs[GQ_C_MAGIC].n[GQ_R_REJ]);
	/* crash_on_zero */
	drive("crash_on_zero", dir, &d, 0);
	CHECK(d.finished && !d.respawn_cap_hit && d.crashes == 6 && d.spawns == 9, "crash_on_zero：崩溃 %d 次，重启 %d 次 (<=60)", d.crashes, d.spawns - 1);
	CHECK(!strcmp(d.v.verdict, "REJECTS_REWRITE") && !strcmp(d.v.reason, "unsafe") && d.v.crash == 1 && !strcmp(d.v.rejects, "pid,gpid,gpi"), "crash_on_zero -> %s", d.verdict_line);
	CHECK(d.cs[GQ_C_PID].n[GQ_R_CRASH] == 1 && d.cs[GQ_C_PID].n[GQ_R_OK] == 5, "crash_on_zero: pid 类 1 个 CRASH 5 个 OK");
	/* hang_on_inc */
	drive("hang_on_inc", dir, &d, 0);
	CHECK(d.finished && d.timeouts == 2 && d.crashes == 0 && d.spawns == 6 && d.spawns <= 61, "hang_on_inc：TMO %d 次，重启 %d 次", d.timeouts, d.spawns - 1);
	CHECK(!strcmp(d.v.verdict, "REJECTS_REWRITE") && d.v.crash == 1 && !strcmp(d.v.reason, "unsafe") && !strcmp(d.v.rejects, "pid") && d.cs[GQ_C_PID].n[GQ_R_TMO] == 1, "hang_on_inc -> %s",
	      d.verdict_line);
	/* bad_color */
	drive("bad_color", dir, &d, 0);
	/* 接受了但读回颜色不对 = 「接受但不可用」，不是拒绝：不判 REJECTS，也不判 ACCEPTS */
	CHECK(!strcmp(d.v.verdict, "INCONCLUSIVE") && !strcmp(d.v.reason, "accepted_unusable") && !strcmp(d.v.rejects, "pid,id,gpid,gid,gpi") && d.cs[GQ_C_PID].n[GQ_R_BADC] == 6 &&
		      d.cs[GQ_C_CTRL].n[GQ_R_OK] == 2 && d.cs[GQ_C_GEOM].n[GQ_R_OK] == 4 && d.cs[GQ_C_SIZE].n[GQ_R_OK] == 4,
	      "bad_color -> %s (BADC pid=%d；几何 / 大小只到 describe，不读回，所以 OK)", d.verdict_line, d.cs[GQ_C_PID].n[GQ_R_BADC]);
	/* no_gl */
	drive("no_gl", dir, &d, 0);
	CHECK(!strcmp(d.v.verdict, "INCONCLUSIVE") && !strcmp(d.v.reason, "ctrl_no_gpu_use") && d.in.ctrl1 == GQ_R_NOUSE && d.prime_fail, "no_gl -> %s（新进程 prime 失败就停）", d.verdict_line);
	/* prime_bad：第一个进程正常，之后的新进程里原样句柄都读不回 -> 返回 stopped=prime_fail，不在不干净的状态上继续跑 */
	{
		char mk[400];
		snprintf(mk, sizeof(mk), "%s/.mark", dir);
		unlink(mk);
		setenv("GQ_MARK", mk, 1);
		drive("prime_bad", dir, &d, 0);
		unsetenv("GQ_MARK");
		CHECK(d.prime_fail && !d.finished && d.spawns == 2 && d.done_planned == 20, "prime_bad：第 2 个进程 prime 失败后停 (spawns=%d done=%d)", d.spawns, d.done_planned);
		CHECK(!strcmp(d.v.verdict, "INCONCLUSIVE") && !strcmp(d.v.reason, "budget"), "prime_bad -> %s", d.verdict_line);
	}
	/* 被「Java」SIGKILL：只丢一个试验，续跑后完整 */
	drive("slow", dir, &d, 100);
	CHECK(d.finished && d.crashes == 1 && d.spawns >= 2, "SIGKILL 一次：崩溃 %d、spawns %d", d.crashes, d.spawns);
	/* 被杀的那次 rep 1 是 CRASH、rep 2 在新进程里 OK：相关试验上算 flaky（INCONCLUSIVE），非相关试验上不影响 ACCEPTS；任何情况都不能判 REJECTS */
	CHECK(strcmp(d.v.verdict, "REJECTS_REWRITE") != 0 && !d.v.crash, "slow（被杀一次）-> %s", d.verdict_line);
	{
		int cnt_crash = 0, cnt_ok = 0, i2;
		for (i2 = 1; i2 <= d.nplan; i2++) {
			if (d.tf.res[i2].r[1] == GQ_R_CRASH)
				cnt_crash++;
			if (d.tf.res[i2].r[1] == GQ_R_OK || d.tf.res[i2].r[2] == GQ_R_OK)
				cnt_ok++;
		}
		CHECK(cnt_crash == 1 && cnt_ok == d.nplan, "被杀只丢 1 个试验（第二次重跑为 OK）：crash=%d ok=%d/%d", cnt_crash, cnt_ok, d.nplan);
	}
	/* 续跑后 P 行只写一遍 */
	{
		char p[400];
		size_t n;
		char *t, *q;
		int np = 0;
		fpath(p, sizeof(p), dir, "qti-trials.txt");
		t = slurp(p, &n);
		for (q = t; q && *q;) {
			char *nl = strchr(q, '\n');
			np += q[0] == 'P';
			if (!nl)
				break;
			q = nl + 1;
		}
		CHECK(np == 77, "续跑后 P 行仍只有一份 (=%d)", np);
		free(t);
	}
}

/* ------------------------------------------------------------------ */
/* 5. 生产者                                                             */
/* ------------------------------------------------------------------ */
static void test_produce(const char *dir)
{
	char *nl;
	int rc;
	setenv("GQ_FAKE", "lenient", 1);
	g_orig_len = 0;
	rc = gq_produce(dir, 1080, 2376);
	CHECK(rc == 0 && g_paylen == 4 * (13 + F_NINTS) && g_npfds == 2, "produce ok");
	nl = strchr(g_info, '\n');
	CHECK(nl != NULL, "info 两行");
	if (nl) {
		*nl = 0;
		CHECK(!strncmp(g_info, "G0 PASS qti.prod alloc=ok fmt=1 w=1080 h=2376 layers=1 usage=0x0000000000000b00 fds=2 ints=47 payload=240 layout=ok magic=GB01", 130), "qti.prod 行 1: %s", g_info);
		CHECK(strlen(g_info) <= 200 && strlen(nl + 1) <= 200, "qti.prod 行长度");
		CHECK(!strncmp(nl + 1, "G0 INFO qti.prod prod_pid=", 26) && strstr(nl + 1, " hdr_id=0x00002674000000") && strstr(nl + 1, " foreign_id=0x00002674000000") && strstr(nl + 1, " stride=1088"),
		      "qti.prod 行 2: %s", nl + 1);
	}
	CHECK(g_pinfo[0] == (uint32_t)getpid() && g_pinfo[2] == 0x2674 && g_pinfo[3] != g_phdr.h[8], "prodInfo: pid / foreign id（与主缓冲不同）");
	gq_release();
	CHECK(g_bufA == NULL && g_npfds == 0, "release 后清空");
}

int main(int argc, char **argv)
{
	const char *dir = argc > 1 ? argv[1] : "/tmp";
	const char *vec = argc > 2 ? argv[2] : "tools/qti-vectors.txt";
	signal(SIGPIPE, SIG_IGN);
	test_core(dir);
	test_tf();
	test_vectors(vec);
	test_produce(dir);
	test_policies(dir);
	if (g_fail) {
		fprintf(stderr, "qti FAIL (%d)\n", g_fail);
		return 1;
	}
	printf("qti ok\n");
	return 0;
}
