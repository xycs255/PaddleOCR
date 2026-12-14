/*
 * gputrace_host_test.c - 云端自检：在 x86_64 host 上把 gputrace_jni.c（含 gputrace_core.h）当普通 C 文件编进来。
 *
 *   --pure          纯逻辑（可上 ASan / UBSan）：直方图分桶 / 百分位、已知 cmd 表与 kgsl_uapi_min.h 对账、
 *                   直接喂 gt_record 的聚合 / 字段 / fdout / 未知 cmd / 被拒 / 阻塞 / mmap / 事件环溢出 / 估计模型 / 格式上限。
 *   --trap          真的装 seccomp TRAP（x86_64 的 syscall 桩）：工作线程上装过滤器，做真实 ioctl / openat / lseek / mmap / close，
 *                   核对计数、errno 透传、type 不在白名单不陷入、外来 SIGSYS -> -ENOSYS + appfilter、线程继承、事件环溢出、
 *                   munmap 栈保护。**不能带 sanitizer**（ASan 与 SIGSYS 处理函数 / 桩不兼容）。
 *   --run <dir>     用假 JNIEnv 调 Java_..._GpuTraceNative_run（host 没有 EGL / Vulkan，GL / VK 报 FAIL，但流程、输出上限、
 *                   trace-lines.txt / trace.txt 落盘、再入拒绝都要对）。plain 构建。
 * 只由 check-gpuprobe.sh 使用，不进 APK。
 */
#define GT_SELFTEST 1
#include "gputrace_jni.c"
#include <sys/stat.h>
#include "kgsl_uapi_min.h"

static int g_bad;
#define CHK(c, ...) \
	do { \
		if (!(c)) { \
			g_bad++; \
			fprintf(stderr, "CHECK FAIL %s:%d: ", __FILE__, __LINE__); \
			fprintf(stderr, __VA_ARGS__); \
			fputc('\n', stderr); \
		} \
	} while (0)

/* ---------------- 假 JNIEnv ---------------- */
static jstring JNICALL fake_NewStringUTF(JNIEnv *e, const char *s)
{
	(void)e;
	fputs(s, stdout);
	return (jstring)(void *)1;
}
static const char *JNICALL fake_GetStringUTFChars(JNIEnv *e, jstring s, jboolean *c)
{
	(void)e;
	(void)c;
	return (const char *)(void *)s;
}
static void JNICALL fake_ReleaseStringUTFChars(JNIEnv *e, jstring s, const char *c)
{
	(void)e;
	(void)s;
	(void)c;
}
int __android_log_print(int prio, const char *tag, const char *fmt, ...)
{
	(void)prio;
	(void)tag;
	(void)fmt;
	return 0;
}

/* ---------------- 工具 ---------------- */
static const struct gt_slot *find_slot(long nr, int cls, uint32_t cmd)
{
	int i;
	for (i = 0; i < GT_SLOTS; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		if (s->key && s->nr == (uint32_t)nr && s->cls == (uint32_t)cls && s->cmd == cmd)
			return s;
	}
	return NULL;
}

static void rec(long nr, long a0, long a1, long a2, long a3, long a4, long ret, int cls, uint64_t svc)
{
	long a[6] = { a0, a1, a2, a3, a4, 0 };
	gt_record(nr, a, ret, cls, svc, 1000);
}

static int count_lines(const char *s)
{
	int n = 0;
	for (; *s; s++)
		if (*s == '\n')
			n++;
	return n;
}

/* 每行 <= 200 字节、纯可见 ASCII、以 "G0 " 开头；总行 <= 80、总字节 <= 10240 */
static void check_format(const char *buf, size_t len, const char *what)
{
	const char *p = buf, *e;
	int lines = 0;
	size_t i;
	CHK(len <= GT_OUT_MAXBYTES, "%s: %zu 字节 > 10240", what, len);
	for (i = 0; i < len; i++)
		CHK((unsigned char)buf[i] == '\n' || ((unsigned char)buf[i] >= 0x20 && (unsigned char)buf[i] <= 0x7e), "%s: 非 ASCII 字节 0x%02x @%zu", what, (unsigned char)buf[i], i);
	while (*p) {
		e = strchr(p, '\n');
		CHK(e != NULL, "%s: 末行没有换行", what);
		if (!e)
			break;
		CHK((size_t)(e - p) <= GT_LINE_MAX, "%s: 行长 %zu > 200: %.60s", what, (size_t)(e - p), p);
		CHK(strncmp(p, "G0 ", 3) == 0, "%s: 行不以 G0 开头: %.40s", what, p);
		lines++;
		p = e + 1;
	}
	CHK(lines <= GT_OUT_MAXLINES, "%s: %d 行 > 80", what, lines);
}

static int has(const char *buf, const char *needle)
{
	return strstr(buf, needle) != NULL;
}

/* ---------------- --pure ---------------- */
static void pure_hist(void)
{
	static const uint64_t V[] = { 4, 5, 7, 8, 9, 15, 16, 100, 1000, 12345, 1000000, 999999999ULL, 4000000000ULL };
	size_t i;
	uint32_t last = 0;
	for (i = 0; i < sizeof(V) / sizeof(V[0]); i++) {
		uint64_t v = V[i];
		uint32_t idx = gt_hidx(v);
		CHK(idx < GT_HB, "hidx(%llu)=%u 越界", (unsigned long long)v, idx);
		CHK(idx >= last, "hidx 不单调 @%llu", (unsigned long long)v);
		last = idx;
		CHK(gt_hlo(idx) <= v && (idx + 1 >= GT_HB || v < gt_hlo(idx + 1)), "v=%llu 不在桶 %u [%llu,%llu)", (unsigned long long)v, idx, (unsigned long long)gt_hlo(idx),
		    (unsigned long long)gt_hlo(idx + 1));
		if (v >= 8) {
			double d = (double)gt_hrep(idx) - (double)v;
			if (d < 0)
				d = -d;
			CHK(d <= 0.13 * (double)v, "hrep 误差过大 v=%llu rep=%llu", (unsigned long long)v, (unsigned long long)gt_hrep(idx));
		}
	}
	CHK(gt_hidx(0) == 0 && gt_hidx(1) == 1 && gt_hidx(3) == 3, "小值直接用下标");
	CHK(gt_hidx(~0ULL) == GT_HB - 1, "极大值进最后一桶");
	{
		uint32_t h[GT_HB];
		int k;
		memset(h, 0, sizeof(h));
		CHK(gt_hpct(h, 50) == 0, "空直方图百分位 = 0");
		for (k = 0; k < 100; k++)
			h[gt_hidx(1000)]++;
		h[gt_hidx(1000000)]++;
		CHK(gt_hpct(h, 50) >= 880 && gt_hpct(h, 50) <= 1130, "p50 ~ 1000, 得 %llu", (unsigned long long)gt_hpct(h, 50));
		CHK(gt_hpct(h, 99) >= 880 && gt_hpct(h, 99) <= 1130, "p99(101 个里 1 个离群) ~ 1000, 得 %llu", (unsigned long long)gt_hpct(h, 99));
		for (k = 0; k < 10; k++)
			h[gt_hidx(1000000)]++;
		CHK(gt_hpct(h, 99) >= 880000, "离群多了 p99 跟着走, 得 %llu", (unsigned long long)gt_hpct(h, 99));
	}
}

static void pure_known(void)
{
	size_t i, j;
	const struct gt_known *k = gt_known_find(0xc040094au);
	CHK(k && !strcmp(k->name, "GPU_COMMAND") && k->nptr == 3 && k->nf == 4, "GPU_COMMAND 表项");
	CHK(gt_known_find(0xc0400999u) == NULL, "未知 cmd 查不到");
	for (i = 0; i < GT_NKNOWN; i++) {
		const struct gt_known *e = &GT_KNOWN[i];
		unsigned sz = gt_ioc_size(e->cmd);
		for (j = 0; j < i; j++)
			CHK(GT_KNOWN[j].cmd != e->cmd, "已知表重复 cmd %08x", e->cmd);
		for (j = 0; j < e->nptr; j++)
			CHK(e->ptr[j] + 8u <= sz, "%s 指针偏移 %u 超出结构 %u", e->name, e->ptr[j], sz);
		for (j = 0; j < e->nf; j++)
			CHK(e->f[j].off + (unsigned)e->f[j].sz <= sz && e->f[j].name, "%s 字段 %zu 越界", e->name, j);
		if (e->fdout >= 0)
			CHK((unsigned)e->fdout + 4u <= sz, "%s fdout 越界", e->name);
	}
	/* 与 kgsl_uapi_min.h（已对 6.6 头核过）对账 */
#define X_(nm_, mac_) \
	do { \
		const struct gt_known *q = gt_known_find((uint32_t)(mac_)); \
		CHK(q && !strcmp(q->name, nm_), "已知表与 kgsl_uapi_min.h 不一致: %s (%08x)", nm_, (unsigned)(mac_)); \
	} while (0)
	X_("GETPROPERTY", IOCTL_KGSL_DEVICE_GETPROPERTY);
	X_("WAITTIMESTAMP_CTXTID", IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID);
	X_("DRAWCTXT_CREATE", IOCTL_KGSL_DRAWCTXT_CREATE);
	X_("DRAWCTXT_DESTROY", IOCTL_KGSL_DRAWCTXT_DESTROY);
	X_("READTIMESTAMP_CTXTID", IOCTL_KGSL_CMDSTREAM_READTIMESTAMP_CTXTID);
	X_("GPUMEM_ALLOC_ID", IOCTL_KGSL_GPUMEM_ALLOC_ID);
	X_("GPUMEM_FREE_ID", IOCTL_KGSL_GPUMEM_FREE_ID);
	X_("GPUMEM_GET_INFO", IOCTL_KGSL_GPUMEM_GET_INFO);
	X_("GPUMEM_SYNC_CACHE", IOCTL_KGSL_GPUMEM_SYNC_CACHE);
	X_("PERFCOUNTER_QUERY", IOCTL_KGSL_PERFCOUNTER_QUERY);
	X_("SYNCSOURCE_CREATE", IOCTL_KGSL_SYNCSOURCE_CREATE);
	X_("SYNCSOURCE_DESTROY", IOCTL_KGSL_SYNCSOURCE_DESTROY);
	X_("SYNCSOURCE_CREATE_FENCE", IOCTL_KGSL_SYNCSOURCE_CREATE_FENCE);
	X_("SYNCSOURCE_SIGNAL_FENCE", IOCTL_KGSL_SYNCSOURCE_SIGNAL_FENCE);
	X_("GPUOBJ_FREE", IOCTL_KGSL_GPUOBJ_FREE);
	X_("GPUOBJ_INFO", IOCTL_KGSL_GPUOBJ_INFO);
	X_("GPUOBJ_IMPORT", IOCTL_KGSL_GPUOBJ_IMPORT);
	X_("GPUOBJ_SYNC", IOCTL_KGSL_GPUOBJ_SYNC);
	X_("TIMELINE_CREATE", IOCTL_KGSL_TIMELINE_CREATE);
	X_("TIMELINE_WAIT", IOCTL_KGSL_TIMELINE_WAIT);
	X_("TIMELINE_QUERY", IOCTL_KGSL_TIMELINE_QUERY);
	X_("TIMELINE_SIGNAL", IOCTL_KGSL_TIMELINE_SIGNAL);
	X_("TIMELINE_FENCE_GET", IOCTL_KGSL_TIMELINE_FENCE_GET);
	X_("TIMELINE_DESTROY", IOCTL_KGSL_TIMELINE_DESTROY);
	X_("GET_FAULT_REPORT", IOCTL_KGSL_GET_FAULT_REPORT);
	X_("READ_CALIBRATED_TIMESTAMPS", IOCTL_KGSL_READ_CALIBRATED_TIMESTAMPS);
	/* 偏移对账：下面的结构体逐字段抄自 6.6 头（kgsl66.h；kgsl_uapi_min.h 没收这几个），GT_KNOWN 里的指针 / 字段偏移必须与 offsetof 一致 */
	{
		struct t_gpuobj_alloc { uint64_t size, flags, va_len, mmapsize; unsigned id, metadata_len; uint64_t metadata; };
		struct t_preempt { uint64_t counters; unsigned size_user, size_priority_level, max_priority_level; };
		struct t_recurring { uint64_t flags, cmdlist; uint32_t cmdsize, numcmds; uint64_t objlist; uint32_t objsize, numobjs, context_id, padding; };
		struct t_gpu_command { uint64_t flags, cmdlist; unsigned cmdsize, numcmds; uint64_t objlist; unsigned objsize, numobjs; uint64_t synclist; unsigned syncsize, numsyncs, context_id, timestamp; };
		struct t_aux { uint64_t flags, cmdlist; uint32_t cmdsize, numcmds; uint64_t synclist; uint32_t syncsize, numsyncs, context_id, timestamp; };
		struct t_submit { unsigned context_id, flags; void *cmdlist; unsigned numcmds; void *synclist; unsigned numsyncs, timestamp, pad[4]; };
		const struct gt_known *q;
		unsigned f;
		q = gt_known_find(0xc0300945u);
		CHK(q && sizeof(struct t_gpuobj_alloc) == gt_ioc_size(q->cmd) && q->nptr == 1 && q->ptr[0] == offsetof(struct t_gpuobj_alloc, metadata), "GPUOBJ_ALLOC 指针偏移");
		for (f = 0; q && f < q->nf; f++) {
			if (!strcmp(q->f[f].name, "size"))
				CHK(q->f[f].off == offsetof(struct t_gpuobj_alloc, size), "GPUOBJ_ALLOC.size 偏移 %u", q->f[f].off);
			if (!strcmp(q->f[f].name, "flags"))
				CHK(q->f[f].off == offsetof(struct t_gpuobj_alloc, flags), "GPUOBJ_ALLOC.flags 偏移 %u", q->f[f].off);
		}
		q = gt_known_find(0xc018094bu);
		CHK(q && sizeof(struct t_preempt) == gt_ioc_size(q->cmd) && q->nptr == 1 && q->ptr[0] == offsetof(struct t_preempt, counters), "PREEMPTIONCOUNTER_QUERY 指针偏移");
		q = gt_known_find(0xc030095fu);
		CHK(q && sizeof(struct t_recurring) == gt_ioc_size(q->cmd) && q->nptr == 2 && q->ptr[0] == offsetof(struct t_recurring, cmdlist) && q->ptr[1] == offsetof(struct t_recurring, objlist), "RECURRING_COMMAND 指针偏移");
		q = gt_known_find(0xc040094au);
		CHK(q && sizeof(struct t_gpu_command) == gt_ioc_size(q->cmd) && q->nptr == 3 && q->ptr[0] == offsetof(struct t_gpu_command, cmdlist) && q->ptr[1] == offsetof(struct t_gpu_command, objlist) &&
			    q->ptr[2] == offsetof(struct t_gpu_command, synclist), "GPU_COMMAND 指针偏移");
		for (f = 0; q && f < q->nf; f++) {
			if (!strcmp(q->f[f].name, "numcmds"))
				CHK(q->f[f].off == offsetof(struct t_gpu_command, numcmds), "GPU_COMMAND.numcmds 偏移");
			if (!strcmp(q->f[f].name, "numobjs"))
				CHK(q->f[f].off == offsetof(struct t_gpu_command, numobjs), "GPU_COMMAND.numobjs 偏移");
			if (!strcmp(q->f[f].name, "numsyncs"))
				CHK(q->f[f].off == offsetof(struct t_gpu_command, numsyncs), "GPU_COMMAND.numsyncs 偏移");
		}
		q = gt_known_find(0xc0300957u);
		CHK(q && sizeof(struct t_aux) == gt_ioc_size(q->cmd) && q->nptr == 2 && q->ptr[0] == offsetof(struct t_aux, cmdlist) && q->ptr[1] == offsetof(struct t_aux, synclist), "GPU_AUX_COMMAND 指针偏移");
		q = gt_known_find(0xc038093du);
		CHK(q && sizeof(struct t_submit) == gt_ioc_size(q->cmd) && q->nptr == 2 && q->ptr[0] == offsetof(struct t_submit, cmdlist) && q->ptr[1] == offsetof(struct t_submit, synclist), "SUBMIT_COMMANDS 指针偏移");
		CHK(gt_known_find(0x40180917u) != NULL, "CMDSTREAM_FREEMEMONTIMESTAMP_CTXTID（6.2 的 A 类行）在已知表里");
	}
	{
		char nm[40];
		gt_cmd_name(GC_BINDER, _IOWR('b', 1, long), nm, sizeof(nm));
		CHK(!strcmp(nm, "BINDER_WRITE_READ"), "binder 名字: %s", nm);
		gt_cmd_name(GC_DMABUF, _IOW('b', 0, long), nm, sizeof(nm));
		CHK(!strcmp(nm, "DMA_BUF_SYNC"), "dma-buf 名字: %s", nm);
		gt_cmd_name(GC_KGSL, 0xc0400999u, nm, sizeof(nm));
		CHK(!strcmp(nm, "UNK_09_99"), "未知 kgsl cmd 名字: %s", nm);
	}
}

static void pure_calc(void)
{
	double e50, e99;
	struct gt_wv w[3];
	CHK(gt_classify_path("/dev/kgsl-3d0") == GC_KGSL, "kgsl 路径");
	CHK(gt_classify_path("/dev/dma_heap/system") == GC_DMAHEAP, "dma_heap 路径");
	CHK(gt_classify_path("/dev/ion") == GC_ION, "ion 路径");
	CHK(gt_classify_path("/dev/hwbinder") == GC_BINDER, "binder 路径");
	CHK(gt_classify_path("/dmabuf:foo") == GC_DMABUF, "dmabuf 路径");
	CHK(gt_classify_path("anon_inode:sync_file") == GC_SYNC, "sync_file 路径");
	CHK(gt_classify_path("/sys/class/kgsl") == GC_SYS && gt_classify_path("/proc/self/maps") == GC_PROC && gt_classify_path("/data/x") == GC_OTHER, "sys / proc / other");
	w[0].v = 1.0;
	w[0].n = 10;
	w[1].v = 5.0;
	w[1].n = 80;
	w[2].v = 100.0;
	w[2].n = 10;
	CHK(gt_wpct(w, 3, 50) == 5.0, "加权中位数 = 5.0, 得 %.2f", gt_wpct(w, 3, 50));
	CHK(gt_wpct(w, 3, 99) == 100.0, "加权 p99 = 100.0, 得 %.2f", gt_wpct(w, 3, 99));
	/* 估计模型：只有一种 kgsl cmd：GPU_COMMAND（3 指针 + 64 字节）：fwd = trap + 1.0 + 1.2 + 0.1*64/1024 */
	memset(&g_gt, 0, sizeof(g_gt));
	rec(GT_NR_IOCTL, 5, (long)0xc040094au, 0, 0, 0, -ENOTTY, GC_KGSL, 1000);
	gt_estimate(2.0, 4.0, &e50, &e99);
	CHK(e50 > 4.2 && e50 < 4.3, "est_p50 = 2.0+1.0+1.2+0.00625 = 4.206, 得 %.4f", e50);
	CHK(e99 > 6.2 && e99 < 6.3, "est_p99 = 6.206, 得 %.4f", e99);
	/* 未知 cmd 取 3 个指针：cmd 0xc0100999 -> 1.0 + 1.2 + 0.1*16/1024 */
	memset(&g_gt, 0, sizeof(g_gt));
	rec(GT_NR_IOCTL, 5, (long)0xc0100999u, 0, 0, 0, -ENOTTY, GC_KGSL, 1000);
	gt_estimate(2.0, 4.0, &e50, &e99);
	CHK(e50 > 4.2 && e50 < 4.22, "未知 cmd 取 3 指针, 得 %.4f", e50);
}

static void fill_report(struct gt_report *r, int flags)
{
	memset(r, 0, sizeof(*r));
	r->flags = flags;
	r->proc_ok = 1;
	r->filt_ok = 1;
	r->dur_ms = 1234;
	r->gl.ran = r->gl.ok = 1;
	r->gl.draws = 21;
	r->gl.readback = 1;
	r->gl.csum = 0xdeadbeef;
	snprintf(r->gl.ver, sizeof(r->gl.ver), "Adreno_830");
	r->vk.ran = r->vk.ok = 1;
	r->vk.readback = 1;
	r->vk.draws = 22;
	snprintf(r->vk.ver, sizeof(r->vk.ver), "Adreno_830_v1.3");
	r->ahb.ran = r->ahb.ok = 1;
	r->ahb.readback = 1;
	r->ahb_cpu = r->ahb_gpu = 1;
	r->timeline = r->gl_fence = r->gl_nfence = 1;
}

static void pure_record_format(void)
{
	static char buf[GT_OUT_MAXBYTES + 256];
	uint8_t a64[64];
	uint32_t v;
	int i, k;
	struct gt_out o;
	struct gt_report r;
	const struct gt_slot *s;
	memset(&g_gt, 0, sizeof(g_gt));
	g_gt.calib_n = 100;
	for (i = 0; i < 100; i++)
		g_gt.calib_ns[i] = 1500 + (uint32_t)i;
	g_gt.phase = PH_GL_ITER;

	/* GPU_COMMAND：3 次，字段 numcmds=7/9、numobjs=3、numsyncs=2、flags=0x1234；返回 0 才读结构 */
	for (k = 0; k < 6; k++) {
		memset(a64, 0, sizeof(a64));
		v = 0x1234;
		memcpy(a64 + 0, &v, 4);
		v = k < 3 ? 7 : 9;
		memcpy(a64 + 20, &v, 4);
		v = 3;
		memcpy(a64 + 36, &v, 4);
		v = 2;
		memcpy(a64 + 52, &v, 4);
		{
			uint64_t p = 0xb400007000001000ULL; /* 带 TBI 标签 0xb4 的指针 */
			memcpy(a64 + 8, &p, 8);
		}
		rec(GT_NR_IOCTL, 5, (long)0xc040094au, (long)a64, 0, 0, 0, GC_KGSL, 3000 + (uint64_t)k * 100);
	}
	s = find_slot(GT_NR_IOCTL, GC_KGSL, 0xc040094au);
	CHK(s && s->n == 6 && s->err == 0, "GPU_COMMAND n=%u", s ? s->n : 0);
	CHK(s && s->nsamp == 4 && s->samp_len[0] == 64, "结构头样本只留 4 份, 得 %u", s ? s->nsamp : 0);
	CHK(s && s->fseen[0] && s->fmin[1] == 7 && s->fmax[1] == 9, "numcmds min/max = 7/9, 得 %lld/%lld", s ? (long long)s->fmin[1] : -1, s ? (long long)s->fmax[1] : -1);
	CHK(s && s->fnv[1] == 2, "numcmds 有 2 个不同值");
	CHK(g_gt.ctr_kgsl == 6 && g_gt.ph_gpucmd[PH_GL_ITER] == 6, "ctr_kgsl / ph_gpucmd");
	CHK(g_gt.tbi_tagged >= 6 && g_gt.tbi_top[0xb4] >= 6, "TBI 标签探测 tagged=%u top[b4]=%u", g_gt.tbi_tagged, g_gt.tbi_top[0xb4]);
	CHK(gt_hpct(g_gt.kgsl_hist, 50) >= 2600, "kgsl 合并直方图");

	/* 被拒：EACCES x2 + EPERM x1（不同 cmd） */
	rec(GT_NR_IOCTL, 5, (long)0xc0300934u, 0, 0, 0, -EACCES, GC_KGSL, 800);
	rec(GT_NR_IOCTL, 5, (long)0xc0300934u, 0, 0, 0, -EACCES, GC_KGSL, 800);
	rec(GT_NR_IOCTL, 5, (long)0xc0200960u, 0, 0, 0, -EPERM, GC_KGSL, 800);
	s = find_slot(GT_NR_IOCTL, GC_KGSL, 0xc0300934u);
	CHK(s && s->err == 2 && s->err_no[0] == EACCES && s->err_cnt[0] == 2, "errno 计数");

	/* fdout：SYNCSOURCE_CREATE_FENCE 的 offset 4 返回新 fd 7 */
	memset(a64, 0, sizeof(a64));
	v = 7;
	memcpy(a64 + 4, &v, 4);
	rec(GT_NR_IOCTL, 5, (long)0xc0180942u, (long)a64, 0, 0, 0, GC_KGSL, 500);
	CHK(g_gt.fdcls[7] == GC_SYNC, "新 fd 7 记成 sync 类");
	s = find_slot(GT_NR_IOCTL, GC_KGSL, 0xc0180942u);
	CHK(s && s->fdout1 == 5, "fdout1 = 偏移 4 + 1");

	/* 未知 kgsl cmd + 像指针的字 */
	memset(a64, 0, sizeof(a64));
	{
		uint64_t p = 0x0000007fe0001000ULL;
		memcpy(a64 + 8, &p, 8);
		memcpy(a64 + 24, &p, 8);
	}
	rec(GT_NR_IOCTL, 5, (long)0xc0400999u, (long)a64, 0, 0, 0, GC_KGSL, 600);
	s = find_slot(GT_NR_IOCTL, GC_KGSL, 0xc0400999u);
	CHK(s && (s->ptr_bits & (1ULL << 1)) && (s->ptr_bits & (1ULL << 3)), "未知 cmd 的指针字位置 bits=%llx", s ? (unsigned long long)s->ptr_bits : 0ULL);

	/* USEADDR 导入（type 字段 offset 24 == 2）与 MAP_USER_MEM */
	memset(a64, 0, sizeof(a64));
	v = 2;
	memcpy(a64 + 24, &v, 4);
	rec(GT_NR_IOCTL, 5, (long)0xc0200948u, (long)a64, 0, 0, 0, GC_KGSL, 500);
	CHK(g_gt.useaddr == 1, "GPUOBJ_IMPORT type=2 记 useaddr");
	rec(GT_NR_IOCTL, 5, (long)0xc0300915u, 0, 0, 0, -EINVAL, GC_KGSL, 500);
	CHK(g_gt.map_user_mem == 1, "MAP_USER_MEM 计数");

	/* 阻塞：2 次 >= 1 ms 的 ETIMEDOUT / 一次 EINTR */
	rec(GT_NR_IOCTL, 5, (long)0x40280959u, 0, 0, 0, -ETIMEDOUT, GC_KGSL, 5000000);
	rec(GT_NR_IOCTL, 5, (long)0x40280959u, 0, 0, 0, -ETIMEDOUT, GC_KGSL, 6000000);
	rec(GT_NR_IOCTL, 5, (long)0x40280959u, 0, 0, 0, -EINTR, GC_KGSL, 2000000);
	CHK(g_gt.blk_n == 3 && g_gt.blk_etimedout == 2 && g_gt.blk_eintr == 1 && g_gt.blk_max_ms10 == 60, "阻塞统计 n=%u max=%u", g_gt.blk_n, g_gt.blk_max_ms10);

	/* mmap：kgsl 一次成功落在 SVM 窗口（>= 64G） + 一次 -ENOMEM；dmabuf 一次；fd=-1 的匿名 mmap 不会进来（BPF 不陷入） */
	rec(GT_NR_MMAP, 0, 8192, PROT_READ | PROT_WRITE, MAP_SHARED, 5, 0x2000000000L, GC_KGSL, 400);
	rec(GT_NR_MMAP, 0x2000000000L, 4096, PROT_READ, MAP_SHARED | MAP_FIXED, 5, -ENOMEM, GC_KGSL, 400);
	rec(GT_NR_MMAP, 0, 65536, PROT_READ, MAP_SHARED, 6, 0x7000000000L, GC_DMABUF, 400);
	CHK(g_gt.mm[0].n == 2 && g_gt.mm[0].in_svm == 1 && g_gt.mm[0].err == 1 && g_gt.mm[0].fixed == 1 && g_gt.mm[0].hint == 1, "mmap kgsl 统计");
	CHK(g_gt.mm[0].len_min == 4096 && g_gt.mm[0].len_max == 8192, "mmap len min/max");
	CHK(g_gt.mm[1].n == 1 && g_gt.mm[2].n == 0, "mmap dmabuf / other");

	/* binder ioctl 只进类别计数，不进 trace.cmd */
	rec(GT_NR_IOCTL, 9, (long)_IOWR('b', 1, long), 0, 0, 0, 0, GC_BINDER, 20000);
	CHK(g_gt.cls_ioctl[GC_BINDER] == 1, "binder 类别计数");

	/* 其它 nr */
	rec(GT_NR_LSEEK, 5, 0, 0, 0, 0, 0, GC_KGSL, 300);
	rec(GT_NR_LSEEK, 5, 0, 0, 0, 0, 0, GC_KGSL, 300);
	s = find_slot(GT_NR_LSEEK, GC_KGSL, 0);
	CHK(s && s->n == 2, "lseek 聚合");
	/* openat 记录：成功的 /dev/kgsl-3d0（fd 9）与失败的 /dev/ion */
	{
		const char *p1 = "/dev/kgsl-3d0", *p2 = "/dev/ion", *p3 = "/data/app/x.so";
		rec(GT_NR_OPENAT, -100, (long)p1, 0, 0, 0, 9, GC_OTHER, 700);
		rec(GT_NR_OPENAT, -100, (long)p2, 0, 0, 0, -ENOENT, GC_OTHER, 700);
		rec(GT_NR_OPENAT, -100, (long)p3, 0, 0, 0, 10, GC_OTHER, 700);
		CHK(g_gt.fdcls[9] == GC_KGSL && g_gt.fdcls[10] == GC_OTHER, "openat 后 fd 类别表");
		CHK(g_gt.open_n == 2, "只记 /dev /sys /proc /vendor 路径: open_n=%u", g_gt.open_n);
		CHK(g_gt.heap_direct == 1 && g_gt.ion_open == 1, "打开 /dev/ion 记 heap_direct / ion_open");
		rec(GT_NR_CLOSE, 9, 0, 0, 0, 0, 0, GC_KGSL, 100);
		CHK(g_gt.fdcls[9] == 0, "close 清 fd 类别");
	}

	/* 格式化 */
	fill_report(&r, 1 | 4 | 8 | 16);
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	if (getenv("GT_DUMP"))
		fputs(buf, stderr);
	check_format(buf, o.len, "pure-format");
	CHK(has(buf, "G0 PASS trace.real proc=ok filt=ok kgsl_calls="), "trace.real PASS 行");
	CHK(has(buf, "gl_gpucmd=6"), "gl_gpucmd");
	CHK(has(buf, "G0 INFO trace.cost trap_p50_ns=1549 ") || has(buf, "G0 INFO trace.cost trap_p50_ns=15"), "trace.cost 用标定 p50");
	CHK(has(buf, "model=v1 basis=getppid_min_path gate_proxy=ok"), "trace.fwd model=v1 basis=… gate_proxy=ok");
	CHK(has(buf, "G0 INFO trace.verdict fwd=BLOCKER "), "MAP_USER_MEM -> fwd=BLOCKER");
	CHK(has(buf, "G0 INFO trace.unknown.1 cmd=c0400999 "), "trace.unknown.1");
	CHK(has(buf, "G0 INFO trace.denied.1 cmd=GPUMEM_ALLOC_ID err=EACCES n=2"), "trace.denied.1");
	CHK(has(buf, "G0 INFO trace.cmd.01 cmd=GPU_COMMAND "), "trace.cmd.01 = GPU_COMMAND（次数最多）");
	CHK(has(buf, "G0 INFO trace.field.") && has(buf, " cmd=GPU_COMMAND f=numcmds min=7 max=9 vals=0x7,0x9"), "trace.field 行（GPU_COMMAND numcmds）");
	CHK(has(buf, "G0 INFO trace.fdout.1 cmd=SYNCSOURCE_CREATE_FENCE off=@4") || has(buf, "trace.fdout.") , "trace.fdout");
	CHK(has(buf, "G0 INFO trace.mmap.kgsl n=2 len_min=4096 len_max=8192 fixed=1 hint=1 in_svm=1 err=1 "), "trace.mmap.kgsl");
	CHK(has(buf, "G0 INFO trace.open.1 path=/dev/kgsl-3d0 cls=kgsl n=1 err=0"), "trace.open.1");
	CHK(has(buf, "G0 INFO trace.open.2 path=/dev/ion cls=ion n=1 err=1"), "trace.open.2");
	CHK(has(buf, "G0 INFO trace.block n=3 max_ms=6.0 "), "trace.block");
	CHK(has(buf, "G0 INFO trace.tbi tagged="), "trace.tbi");
	CHK(has(buf, "G0 PASS ahb.egl_import cpu=ok gpu=ok dmabuf_direct=unsupported"), "ahb.egl_import");
	CHK(has(buf, "trace.verdict fwd=BLOCKER unknown=2 denied=2 useaddr=1 "), "verdict 计数 unknown=2（c0400999 + 无规则的 MAP_USER_MEM） denied=2");
	CHK(has(buf, "G0 PASS trace.gl result=ok ver=Adreno_830 draws=21 readback=ok csum=deadbeef"), "trace.gl 行");
	CHK(has(buf, "G0 INFO trace.gl fence=ok native_fence=ok"), "trace.gl fence 行");
	CHK(has(buf, "G0 INFO trace.vk timeline=ok"), "trace.vk timeline 行");
	{
		char *p = strstr(buf, "G0 INFO trace.phase.gl_iter ");
		CHK(p == NULL, "没有迭代数据的阶段不输出 phase 行");
	}
	/* 阶段统计：手工喂 20 次迭代 */
	{
		struct gt_iter it;
		memset(&g_gt.ph, 0, sizeof(g_gt.ph));
		for (i = 0; i < 20; i++) {
			gt_iter_begin(&it, PH_GL_ITER);
			rec(GT_NR_IOCTL, 5, (long)0xc040094au, 0, 0, 0, -ENOTTY, GC_KGSL, 2000);
			rec(GT_NR_IOCTL, 5, (long)0xc040094au, 0, 0, 0, -ENOTTY, GC_KGSL, 2000);
			if (i == 7)
				rec(GT_NR_IOCTL, 5, (long)0xc040094au, 0, 0, 0, -ENOTTY, GC_KGSL, 2000);
			gt_iter_end(&it);
		}
		memset(&o, 0, sizeof(o));
		o.buf = buf;
		o.cap = sizeof(buf);
		gt_format(&o, &r);
		CHK(has(buf, "G0 INFO trace.phase.gl_iter n=20 kgsl=41 ioctls=41 mmaps=0 kgsl_p50=2 kgsl_max=3 "), "trace.phase.gl_iter 行: %.300s", strstr(buf, "trace.phase") ? strstr(buf, "trace.phase") : "(无)");
		CHK(has(buf, "iter_kgsl_p50=2 frame_est_ms="), "frame_est 用 gl_iter 的 kgsl_p50");
	}
	/* 估计过线：trap 往返 20 us -> est_p50 > 10 -> gate=over review=1 */
	for (i = 0; i < 100; i++)
		g_gt.calib_ns[i] = 20000;
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	CHK(has(buf, "gate_proxy=over") && has(buf, "review=1"), "往返 20 us 时 gate_proxy=over review=1");
	/* 失败路径：没装上过滤器 */
	r.filt_ok = 0;
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	CHK(has(buf, "G0 FAIL trace.real proc=ok filt=fail ") && has(buf, "reason=no_filter") && has(buf, "trace.verdict fwd=NA"), "filt 失败 -> FAIL reason=no_filter fwd=NA");
	r.filt_ok = 1;
	snprintf(r.reason, sizeof(r.reason), "timeout");
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	CHK(has(buf, "G0 FAIL trace.real ") && has(buf, "reason=timeout"), "timeout -> FAIL reason=timeout");
	/* 带信号的失败 */
	r.reason[0] = 0;
	snprintf(r.sig, sizeof(r.sig), "SIGSEGV");
	r.sysnr = 2;
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	CHK(has(buf, "signal=SIGSEGV nr=2"), "signal= 键");
	check_format(buf, o.len, "pure-format-fail");
}

/* 事件环溢出 + 行数上限：灌满 192 个槽，再灌 1 万个事件；输出仍然 <= 80 行 / 10 KB / 200 字节 */
static void pure_limits(void)
{
	static char buf[GT_OUT_MAXBYTES + 256], txt[262144];
	struct gt_out o;
	struct gt_report r;
	int i;
	size_t n;
	memset(&g_gt, 0, sizeof(g_gt));
	g_gt.calib_n = 10;
	for (i = 0; i < 10; i++)
		g_gt.calib_ns[i] = 1400;
	for (i = 0; i < 300; i++) {
		uint32_t cmd = 0xc0100900u + (uint32_t)i;
		rec(GT_NR_IOCTL, 5, (long)cmd, 0, 0, 0, i % 2 ? -EACCES : -ENOTTY, GC_KGSL, 1000 + (uint64_t)i);
	}
	CHK(g_gt.slot_overflow > 0, "槽满后只计数不崩 slot_overflow=%u", g_gt.slot_overflow);
	for (i = 0; i < (int)GT_RING + 1000; i++)
		rec(GT_NR_LSEEK, 5, 0, 0, 0, 0, 0, GC_KGSL, 300);
	CHK(g_gt.ev_dropped == g_gt.ring_n - GT_RING && g_gt.ev_dropped > 0, "事件环溢出只计数: dropped=%u ring_n=%u", g_gt.ev_dropped, g_gt.ring_n);
	fill_report(&r, 7);
	for (i = 0; i < 40; i++) {
		char p[64];
		snprintf(p, sizeof(p), "/dev/kgsl-test-%d", i);
		rec(GT_NR_OPENAT, -100, (long)p, 0, 0, 0, -ENOENT, GC_OTHER, 100);
	}
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	check_format(buf, o.len, "limits-format");
	CHK(has(buf, "G0 INFO truncated lines=") || count_lines(buf) < GT_OUT_MAXLINES, "超限时有 truncated 行");
	CHK(has(buf, "events_dropped=") && !has(buf, "events_dropped=0 "), "events_dropped 被报告");
	n = gt_format_events(txt, sizeof(txt) - 1, 0);
	CHK(n < sizeof(txt) && n > 1000, "事件文本长度 %zu", n);
	{
		char hd[48];
		snprintf(hd, sizeof(hd), "# events=%u dropped=", (unsigned)GT_RING);
		CHK(strncmp(txt, hd, strlen(hd)) == 0, "事件文本头: %.40s", txt);
	}
	/* 极小缓冲不越界 */
	{
		static char tiny[512];
		memset(&o, 0, sizeof(o));
		o.buf = tiny;
		o.cap = sizeof(tiny);
		gt_format(&o, &r);
		CHK(o.len < sizeof(tiny), "小缓冲不越界 len=%zu", o.len);
		check_format(tiny, o.len, "tiny-format");
	}
	/* 超长路径 / 非 ASCII 被清洗 */
	{
		char big[300];
		memset(big, 'a', sizeof(big) - 1);
		big[sizeof(big) - 1] = 0;
		memcpy(big, "/dev/", 5);
		big[10] = (char)0xe4;
		memset(&g_gt, 0, sizeof(g_gt));
		rec(GT_NR_OPENAT, -100, (long)big, 0, 0, 0, 3, GC_OTHER, 100);
		memset(&o, 0, sizeof(o));
		o.buf = buf;
		o.cap = sizeof(buf);
		gt_format(&o, &r);
		check_format(buf, o.len, "longpath-format");
	}
}

static void pure_misc(void)
{
	uintptr_t sp = 0x7ffff0001000UL;
	CHK(gt_sp_in((long)(sp - 4096), 8192, sp), "sp 在 munmap 范围内");
	CHK(!gt_sp_in((long)(sp + 4096), 8192, sp), "sp 不在范围内");
	CHK(!gt_sp_in((long)(sp - 100), 0, sp) && !gt_sp_in(-4096, 8192, sp), "len=0 / 溢出范围不算");
	CHK(gt_errname(EACCES) && !strcmp(gt_errname(EACCES), "EACCES") && !strcmp(gt_errname(EPERM), "EPERM"), "errname");
}

/* fwd 判决的规则：无规则的 C 级 cmd、sparse ENOTTY、聚合表溢出、GPU_COMMAND 必须有成功的、阻塞只算 GPU 类别、slot 元数据由 key 重解码 */
static void pure_fwd_rules(void)
{
	static char big[GT_OUT_MAXBYTES + 256];
	struct gt_report r;
	struct gt_out o;
	static char a[128]; /* 结构体参数缓冲（GPU_COMMAND 要读前 64 字节） */
	int i;
	memset(&g_gt, 0, sizeof(g_gt));
	g_gt.phase = PH_GL_ITER;
	/* A：GL / VK 的 GPU_COMMAND 都成功；sparse 全 ENOTTY；已知有规则的 cmd -> fwd=OK */
	for (i = 0; i < 4; i++) {
		g_gt.phase = PH_GL_ITER;
		rec(GT_NR_IOCTL, 5, (long)0xc040094au, (long)a, 0, 0, 0, GC_KGSL, 2000);
		g_gt.phase = PH_VK_ITER;
		rec(GT_NR_IOCTL, 5, (long)0xc040094au, (long)a, 0, 0, 0, GC_KGSL, 2000);
	}
	rec(GT_NR_IOCTL, 5, (long)0xc0300934u, (long)a, 0, 0, 0, GC_KGSL, 2000);
	rec(GT_NR_IOCTL, 5, (long)0xc0300950u, (long)a, 0, 0, -ENOTTY, GC_KGSL, 500); /* nr 0x50：6.6 sparse，ENOTTY */
	rec(GT_NR_IOCTL, 5, (long)0x40180917u, (long)a, 0, 0, 0, GC_KGSL, 500);       /* 0x17：6.2 的 A 类行，已知 */
	fill_report(&r, 1 | 2);
	memset(&o, 0, sizeof(o));
	o.buf = big;
	o.cap = sizeof(big);
	gt_format(&o, &r);
	CHK(has(big, "G0 INFO trace.verdict fwd=OK unknown=0 "), "A：全是有规则的 cmd + sparse ENOTTY -> fwd=OK: %.200s", strstr(big, "trace.verdict") ? strstr(big, "trace.verdict") : "(无)");
	CHK(has(big, "G0 INFO trace.cover fwd_conditional=1 not_observed=perf_event_open,ion_semantics "), "A：verdict 声明 fwd=OK 是有条件的");
	CHK(has(big, "G0 INFO trace.gpucmd gl_ok=4 gl_try=4 vk_ok=4 vk_try=4"), "A：gpucmd ok / try");
	CHK(has(big, "G0 PASS trace.real "), "A：trace.real PASS");
	/* B：一次 PERFCOUNTER_GET（在 GT_KNOWN 里但 6.2 没规则）-> NEEDS_RULES，且在 trace.unknown 里点名 */
	rec(GT_NR_IOCTL, 5, (long)0xc0140938u, (long)a, 0, 0, 0, GC_KGSL, 500);
	memset(&o, 0, sizeof(o));
	o.buf = big;
	o.cap = sizeof(big);
	gt_format(&o, &r);
	CHK(has(big, "G0 INFO trace.verdict fwd=NEEDS_RULES unknown=1 "), "B：C 级 cmd 出现 -> NEEDS_RULES");
	CHK(has(big, "trace.unknown.1 cmd=c0140938 name=PERFCOUNTER_GET "), "B：trace.unknown 点名 PERFCOUNTER_GET");
	/* C：聚合表溢出 -> fwd=NA（调用被悄悄丢了，不能报 OK） */
	g_gt.slot_overflow = 3;
	memset(&o, 0, sizeof(o));
	o.buf = big;
	o.cap = sizeof(big);
	gt_format(&o, &r);
	CHK(has(big, "G0 INFO trace.verdict fwd=NA ") && has(big, "reason=slot_overflow"), "C：slot_overflow>0 -> fwd=NA reason=slot_overflow");
	CHK(has(big, "trace.cover ") && has(big, "slot_overflow=3 "), "C：trace.cover 带 slot_overflow");
	/* D：GPU_COMMAND 全部失败（ENOTTY）：尝试数有、成功数 0 -> 门槛不过（no_gl_gpu_command） */
	memset(&g_gt, 0, sizeof(g_gt));
	g_gt.phase = PH_GL_ITER;
	for (i = 0; i < 50; i++)
		rec(GT_NR_IOCTL, 5, (long)0xc040094au, (long)a, 0, 0, -ENOTTY, GC_KGSL, 2000);
	fill_report(&r, 1);
	memset(&o, 0, sizeof(o));
	o.buf = big;
	o.cap = sizeof(big);
	gt_format(&o, &r);
	CHK(has(big, "G0 INFO trace.gpucmd gl_ok=0 gl_try=50 "), "D：全 ENOTTY 的 GPU_COMMAND 计 try 不计 ok");
	CHK(has(big, "G0 FAIL trace.real ") && has(big, "reason=no_gl_gpu_command"), "D：没有成功的 GPU_COMMAND -> trace.real FAIL no_gl_gpu_command");
	/* E：阻塞统计只看 GPU 类别：binder 上 5 ms 的 read 不算 */
	memset(&g_gt, 0, sizeof(g_gt));
	rec(GT_NR_READ, 7, 0, 0, 0, 0, 0, GC_BINDER, 5000000);
	rec(GT_NR_PPOLL, 7, 0, 0, 0, 0, 0, GC_OTHER, 5000000);
	CHK(g_gt.blk_n == 0, "E：非 GPU 类别的长阻塞不进 trace.block 统计 blk_n=%u", g_gt.blk_n);
	rec(GT_NR_IOCTL, 5, (long)0x40280959u, 0, 0, 0, -ETIMEDOUT, GC_KGSL, 5000000);
	CHK(g_gt.blk_n == 1, "E：kgsl 上的阻塞照常计 blk_n=%u", g_gt.blk_n);
	/* F：slot 元数据以 key 为准（模拟 CAS 竞争输家把元数据写进了赢家的槽） */
	memset(&g_gt, 0, sizeof(g_gt));
	rec(GT_NR_IOCTL, 5, (long)0xc040094au, 0, 0, 0, 0, GC_KGSL, 2000);
	for (i = 0; i < GT_SLOTS; i++)
		if (g_gt.slot[i].key) {
			g_gt.slot[i].nr = 999;
			g_gt.slot[i].cls = GC_BINDER;
			g_gt.slot[i].cmd = 0x1234;
		}
	gt_slot_fix_meta();
	CHK(find_slot(GT_NR_IOCTL, GC_KGSL, 0xc040094au) != NULL, "F：gt_slot_fix_meta 从 key 重解码 nr/cls/cmd");
	/* G：线程槽表：同一线程两次拿同一槽；槽满时返回 NULL 且不崩 */
	{
		struct gt_tslot *t1 = gt_tslot_get(), *t2 = gt_tslot_get();
		CHK(t1 && t1 == t2 && t1->key == gt_thread_key(), "G：线程槽稳定");
	}
}

/* 一个很小的 classic-BPF 解释器：只实现 gt_build_filter 用到的指令，喂合成的 seccomp_data，核对每个系统调用的放行 / 陷入决定。
 * 这里在 host 上用 x86_64 的系统调用号和 AUDIT_ARCH_X86_64（gt_build_filter 用编译期的 __NR_*）；aarch64 的号表由 NDK 编译检查，
 * 逻辑结构（ip 范围、rt_sigreturn、ioctl type、mmap fd、munmap 窗口）是同一份代码。 */
static unsigned bpf_run(const struct sock_filter *f, int n, const struct seccomp_data *d)
{
	unsigned A = 0;
	int pc = 0;
	while (pc >= 0 && pc < n) {
		const struct sock_filter *i = &f[pc];
		switch (i->code) {
		case BPF_LD | BPF_W | BPF_ABS:
			memcpy(&A, (const char *)d + i->k, 4);
			pc++;
			break;
		case BPF_ALU | BPF_AND | BPF_K:
			A &= i->k;
			pc++;
			break;
		case BPF_JMP | BPF_JEQ | BPF_K:
			pc += 1 + (A == i->k ? i->jt : i->jf);
			break;
		case BPF_JMP | BPF_JGE | BPF_K:
			pc += 1 + (A >= i->k ? i->jt : i->jf);
			break;
		case BPF_RET | BPF_K:
			return i->k;
		default:
			return 0xdeadbeefu;
		}
	}
	return 0xdeadbeefu;
}

static unsigned bpf_call(const struct sock_filter *f, int n, long nr, uint64_t ip, uint64_t a0, uint64_t a1, uint64_t a4)
{
	struct seccomp_data d;
	memset(&d, 0, sizeof(d));
	d.nr = (int)nr;
	d.arch = GT_ARCH;
	d.instruction_pointer = ip;
	d.args[0] = a0;
	d.args[1] = a1;
	d.args[4] = a4;
	return bpf_run(f, n, &d);
}

static void pure_bpf(void)
{
	struct sock_filter f[64];
	const uint64_t lo = 0x7f1234567000ULL, hi = lo + 32, out_ip = 0x7f9999000000ULL;
	int n = gt_build_filter(f, 64, (uintptr_t)lo, (uintptr_t)hi);
	const unsigned TR = SECCOMP_RET_TRAP, AL = SECCOMP_RET_ALLOW;
	struct seccomp_data d;
	CHK(n > 0 && n <= 64, "gt_build_filter 返回 %d", n);
	if (n <= 0)
		return;
	/* 桩范围内的任何调用一律放行（含被陷入集合里的号） */
	CHK(bpf_call(f, n, GT_NR_IOCTL, lo + 4, 0, 0x4800, 0) == AL, "桩内 ioctl 放行");
	CHK(bpf_call(f, n, GT_NR_CLOSE, lo, 0, 0, 0) == AL && bpf_call(f, n, GT_NR_GETPPID, hi - 1, 0, 0, 0) == AL, "桩内 close / getppid 放行");
	/* 桩外：rt_sigreturn 放行；陷入集合里的号陷入；其它放行 */
	CHK(bpf_call(f, n, __NR_rt_sigreturn, out_ip, 0, 0, 0) == AL, "rt_sigreturn 放行");
	CHK(bpf_call(f, n, GT_NR_OPENAT, out_ip, 0, 0, 0) == TR && bpf_call(f, n, GT_NR_CLOSE, out_ip, 0, 0, 0) == TR && bpf_call(f, n, GT_NR_READ, out_ip, 0, 0, 0) == TR &&
		    bpf_call(f, n, GT_NR_LSEEK, out_ip, 0, 0, 0) == TR && bpf_call(f, n, GT_NR_PPOLL, out_ip, 0, 0, 0) == TR && bpf_call(f, n, GT_NR_MREMAP, out_ip, 0, 0, 0) == TR &&
		    bpf_call(f, n, GT_NR_DUP, out_ip, 0, 0, 0) == TR && bpf_call(f, n, GT_NR_DUP3, out_ip, 0, 0, 0) == TR && bpf_call(f, n, GT_NR_GETPPID, out_ip, 0, 0, 0) == TR,
	    "桩外 openat / close / read / lseek / ppoll / mremap / dup / dup3 / getppid 陷入");
	CHK(bpf_call(f, n, __NR_getpid, out_ip, 0, 0, 0) == AL && bpf_call(f, n, __NR_futex, out_ip, 0, 0, 0) == AL && bpf_call(f, n, __NR_clock_nanosleep, out_ip, 0, 0, 0) == AL, "无关调用放行");
	/* ioctl：只有 type 0x09 / 'b' / '>' / 'H' / 'I' 陷入 */
	CHK(bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0xc040094aU, 0) == TR && bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0x40086200U, 0) == TR && bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0x40043e03U, 0) == TR &&
		    bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0xc0184800U, 0) == TR && bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0xc0204900U, 0) == TR, "ioctl type 0x09 / b / > / H / I 陷入");
	CHK(bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0x5401U, 0) == AL && bpf_call(f, n, GT_NR_IOCTL, out_ip, 0, 0xc0045a01U, 0) == AL, "ioctl 其它 type（TCGETS / 'Z'）放行");
	/* mmap：fd == -1 放行，其它陷入 */
	CHK(bpf_call(f, n, GT_NR_MMAP, out_ip, 0, 0, 0xffffffffULL) == AL && bpf_call(f, n, GT_NR_MMAP, out_ip, 0, 0, 5) == TR, "mmap fd=-1 放行 / fd=5 陷入");
	/* munmap：只有起址高 32 位落在 [0x10,0x3f]（kgsl SVM 窗口 [64G,256G)）才陷入；线程栈 / 堆一律放行（bionic 线程退出在栈上 munmap） */
	CHK(bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0x7f12345000ULL, 0, 0) == AL && bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0x7ffff0000000ULL, 0, 0) == AL, "munmap 栈 / 堆地址放行");
	CHK(bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0x1000000000ULL, 0, 0) == TR && bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0x2000000000ULL, 0, 0) == TR && bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0x3fffffffffULL, 0, 0) == TR,
	    "munmap 窗口内 [64G,256G) 陷入");
	CHK(bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0xfffffffffULL, 0, 0) == AL && bpf_call(f, n, GT_NR_MUNMAP, out_ip, 0x4000000000ULL, 0, 0) == AL, "munmap 窗口边界外（<64G / >=256G）放行");
	/* 架构不对一律放行 */
	memset(&d, 0, sizeof(d));
	d.nr = (int)GT_NR_OPENAT;
	d.arch = GT_ARCH ^ 0x1000;
	d.instruction_pointer = out_ip;
	CHK(bpf_run(f, n, &d) == AL, "架构不对放行");
}


/* ---------------- G0C：每帧矩阵 / BO 跟踪 / 格式上限 ---------------- */
static uint32_t nrank_ref(uint32_t *v, int n, int pct) /* 独立实现：排序后 rank=ceil(pct*n/100) */
{
	int i, j, rank;
	for (i = 1; i < n; i++) {
		uint32_t x = v[i];
		for (j = i - 1; j >= 0 && v[j] > x; j--)
			v[j + 1] = v[j];
		v[j + 1] = x;
	}
	rank = (pct * n + 99) / 100;
	if (rank < 1)
		rank = 1;
	return v[rank - 1];
}
static uint32_t g0c_nk_of(int set, int i)
{
	if (set == 0)
		return i < 5 ? (uint32_t)(400 - i * 50) : (uint32_t)(30 + ((i * 7) % 11));
	return (uint32_t)(20 + ((i * 5) % 9));
}
static void check_g0c_format(const char *buf, size_t len, const char *what)
{
	const char *p = buf, *e;
	int lines = 0, seen_info = 0;
	size_t i;
	CHK(len <= GT_G0C_MAXBYTES, "%s: %zu 字节 > 44 KB", what, len);
	for (i = 0; i < len; i++)
		CHK((unsigned char)buf[i] == '\n' || ((unsigned char)buf[i] >= 0x20 && (unsigned char)buf[i] <= 0x7e), "%s: 非 ASCII 字节 @%zu", what, i);
	while (*p) {
		e = strchr(p, '\n');
		CHK(e != NULL, "%s: 末行没有换行", what);
		if (!e)
			break;
		CHK((size_t)(e - p) <= GT_LINE_MAX, "%s: 行长 %zu > 200: %.60s", what, (size_t)(e - p), p);
		CHK(strncmp(p, "G0 ", 3) == 0, "%s: 行不以 G0 开头: %.40s", what, p);
		if (strncmp(p, "G0 INFO ", 8) == 0)
			seen_info = 1;
		else
			CHK(!seen_info, "%s: 非 INFO 行出现在 INFO 之后: %.60s", what, p);
		lines++;
		p = e + 1;
	}
	CHK(lines <= GT_G0C_MAXLINES, "%s: %d 行 > %d", what, lines, GT_G0C_MAXLINES);
}
static void pure_g0c(void)
{
	static char buf[GT_G0C_MAXBYTES + 256];
	struct gt_out o;
	struct gt_g0c_rep r;
	struct gt_k_gpuobj_alloc al;
	struct gt_k_gpuobj_free fr;
	struct gt_k_gpu_command gc;
	uint32_t v[64];
	int i, j, set, api;
	char want[200];
	struct pollfd ppf;
	static const uint64_t SZ[10] = { 4096, 4097, 65536, 65537, 1u << 20, (1u << 20) + 1, 16u << 20, (16u << 20) + 1, 100, 200 };
	memset(&g_gt, 0, sizeof(g_gt));
	memset(&g_gc, 0, sizeof(g_gc));
	g_gt.calib_n = 10;
	for (i = 0; i < 10; i++)
		g_gt.calib_ns[i] = 1400;
	gt_q_reset();
	/* 事件在 gt_gc_enable 之前不计 */
	rec(GT_NR_IOCTL, 5, (long)0xc0300945u, 0, 0, 0, 0, GC_KGSL, 100);
	CHK(g_gc.fr[0].nk == 0 && g_gc.outside == 0, "未 enable 前不计数");
	gt_gc_enable();
	memset(&ppf, 0, sizeof(ppf));
	ppf.fd = 5;
	gt_set_cls(5, GC_KGSL);
	/* 窗口外的 kgsl 事件算 outside / outside_gpu；非 kgsl 的 ioctl 不算 */
	rec(GT_NR_IOCTL, 5, (long)0xc0100900u, 0, 0, 0, 0, GC_KGSL, 100);
	rec(GT_NR_IOCTL, 5, (long)0xc0100900u, 0, 0, 0, 0, GC_OTHER, 100);
	CHK(g_gc.outside == 1 && g_gc.outside_gpu == 1, "窗口外：outside=%u outside_gpu=%u", g_gc.outside, g_gc.outside_gpu);
	for (api = 0; api < 2; api++) {
		gt_gc_api_begin(api);
		/* setup 窗口：10 次 BO 分配（大小跨所有桶边界，9 个不同的 flags） */
		gt_frame_begin(api, 2, 0);
		for (i = 0; i < 10; i++) {
			memset(&al, 0, sizeof(al));
			al.size = SZ[i];
			al.flags = 0x100u + (uint64_t)(i % 9);
			al.id = (uint32_t)(api * 100 + i + 1);
			rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_ALLOC, (long)&al, 0, 0, 0, GC_KGSL, 100);
		}
		gt_frame_end();
		for (set = 0; set < 2; set++)
			for (i = 0; i < 60; i++) {
				uint32_t nk = g0c_nk_of(set, i);
				gt_frame_begin(api, set, i);
				for (j = 0; j < (int)nk; j++) {
					if (j % 5 == 0) {
						memset(&gc, 0, sizeof(gc));
						gc.numcmds = (uint32_t)(j % 4 + 1);
						gc.numobjs = 7;
						rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPU_COMMAND, (long)&gc, 0, 0, 0, GC_KGSL, 100);
					} else {
						rec(GT_NR_IOCTL, 5, (long)0xc0100900u + 0x0b, 0, 0, 0, 0, GC_KGSL, 100);
					}
				}
				rec(GT_NR_IOCTL, 6, (long)0xc0100900u, 0, 0, 0, 0, GC_DMABUF, 100);
				rec(GT_NR_IOCTL, 7, (long)0xc0100900u, 0, 0, 0, 0, GC_SYNC, 100);
				rec(GT_NR_IOCTL, 8, (long)0xc0100900u, 0, 0, 0, 0, GC_BINDER, 100);
				rec(GT_NR_MMAP, 0, 4096, 3, 1, 5, 0x1000, GC_KGSL, 100);
				rec(GT_NR_PPOLL, (long)&ppf, 1, 0, 0, 0, 1, GC_KGSL, 100);
				gt_frame_end();
			}
		/* 释放前 8 个，留 2 个活（泄漏检查）；释放发生在 api 阶段内、帧窗口外 */
		for (i = 0; i < 8; i++) {
			memset(&fr, 0, sizeof(fr));
			fr.id = (uint32_t)(api * 100 + i + 1);
			rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_FREE, (long)&fr, 0, 0, 0, GC_KGSL, 100);
		}
		gt_frame_begin(api, 2, 0); /* 重复开 setup 窗口：已用 -> fr_overflow，不崩 */
		gt_gc_api_end(api);
	}
	CHK(g_gc.fr_overflow == 2, "重复开窗口计 fr_overflow=%u", g_gc.fr_overflow);
	/* 每帧计数 */
	for (set = 0; set < 2; set++) {
		int nok = 0;
		for (i = 0; i < 60; i++) {
			const struct gt_frame *f = &g_gc.fr[gt_fr_slot(0, set, i)];
			if (f->nk == g0c_nk_of(set, i) && f->nd == 1 && f->ns == 1 && f->nb == 1 && f->nmm == 1 && f->np == 1 && gt_fr_nf(f) == f->nk + 3)
				nok++;
		}
		CHK(nok == 60, "set %d 每帧计数正确的帧数 %d/60", set, nok);
	}
	/* nearest-rank */
	{
		struct gt_fs fs;
		uint32_t p50, p95, mx, mn;
		for (i = 5; i < 60; i++)
			v[i - 5] = g0c_nk_of(0, i);
		gt_fs_collect(&fs, 0, 0, 5);
		gt_fs_stat(&fs, GF_NK, &p50, &p95, &mx, &mn);
		CHK(fs.n == 55 && p50 == nrank_ref(v, 55, 50) && p95 == nrank_ref(v, 55, 95) && mn == v[0] && mx == v[54], "steady nearest-rank p50=%u p95=%u", p50, p95);
		snprintf(want, sizeof(want), "G0 INFO trace.frame.gl.steady n=55 nk_p50=%u nk_p95=%u nk_max=%u nk_min=%u", p50, p95, mx, mn);
		/* 小样本：n=1 / n=2 / n=3 的 p50 / p95 */
		{
			uint32_t t1[1] = { 7 }, t2[2] = { 3, 9 }, t3[3] = { 1, 5, 9 };
			CHK(gt_nrank(t1, 1, 50) == 7 && gt_nrank(t1, 1, 95) == 7, "n=1");
			CHK(gt_nrank(t2, 2, 50) == 3 && gt_nrank(t2, 2, 95) == 9, "n=2 p50=%u p95=%u", gt_nrank(t2, 2, 50), gt_nrank(t2, 2, 95));
			CHK(gt_nrank(t3, 3, 50) == 5 && gt_nrank(t3, 3, 95) == 9, "n=3");
			CHK(gt_nrank(t1, 0, 50) == 0, "n=0");
		}
	}
	memset(&r, 0, sizeof(r));
	r.proc_ok = r.filt_ok = 1;
	r.dur_ms = 1234;
	for (api = 0; api < 2; api++) {
		r.api[api].ran = r.api[api].ok = 1;
		r.api[api].frames_ok = 120;
		r.api[api].readback = 1;
		r.api[api].draws = 2640;
		snprintf(r.api[api].ver, sizeof(r.api[api].ver), "Adreno_830");
		snprintf(r.api[api].target, sizeof(r.api[api].target), api ? "t3+p3" : "ahb3");
		snprintf(r.api[api].vkapi, sizeof(r.api[api].vkapi), "1.3.284");
	}
	gt_format_g0c(&r);
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	o.max_lines = GT_G0C_MAXLINES;
	o.max_bytes = GT_G0C_MAXBYTES;
	gt_q_flush(&o);
	if (getenv("GT_DUMP_G0C"))
		fputs(buf, stderr);
	check_g0c_format(buf, o.len, "g0c-format");
	CHK(has(buf, want), "steady 行: 想要 %s", want);
	CHK(has(buf, "G0 PASS trace.g0c.run proc=ok filt=ok "), "trace.g0c.run");
	CHK(has(buf, "G0 PASS trace.g0c.gl result=ok ") && has(buf, "G0 PASS trace.g0c.vk result=ok "), "trace.g0c.gl/vk 状态行");
	CHK(has(buf, "trace.frame.gl.first nk=400,350,300,250,200 nf=403,353,303,253,203"), "first 行（含 nf = nk + nd + ns + nmm）");
	CHK(has(buf, "G0 INFO trace.frame.vk.pipe n=55 "), "pipe 集合 n=55");
	CHK(has(buf, "trace.frame.gl.setup nk=10 nf=10 alloc=10 "), "setup 行 nk/alloc");
	CHK(has(buf, "b4k=3 b64k=2 b1m=2 b16m=2 bmax=1 "), "bo.size 桶边界（<= 含上界）");
	CHK(has(buf, "G0 INFO bo.sum.gl alloc=10 import=0 free=8 "), "bo.sum.gl alloc/free");
	CHK(has(buf, "live_end_n=2 "), "泄漏：live_end_n=2");
	CHK(has(buf, "n_distinct=>=8"), "flags 表满写 >=8");
	CHK(has(buf, "G0 INFO ctx.sum.gl ") && has(buf, "numobjs_max=7"), "ctx.sum 行");
	CHK(has(buf, "G0 INFO trace.g0c.cover events=") && has(buf, "outside=17 outside_gpu=17 "), "cover: outside = 1（窗口外）+ 16（两个 API 各 8 次 free）");
	CHK(has(buf, "G0 INFO trace.frame.gl.cmd.01 cmd=UNK_09_0B set=steady tot=1520 ") && has(buf, "G0 INFO trace.frame.gl.cmd.02 cmd=GPU_COMMAND set=steady tot=405 "), "cmd.01 / cmd.02 按稳态总次数降序");
	CHK(has(buf, "G0 INFO trace.frame.gl.ser.s1 v=400,350,300,250,200,"), "ser.s1");
	CHK(has(buf, "G0 INFO trace.frame.gl.hist set=steady edges=0,5,10,20,30,50,75,100,150,200,300,500 counts="), "hist 行（12 个边界 / 12 个计数）");
	/* 行队列极限：塞 1000 行，上限生效且非 INFO 先出 */
	gt_q_reset();
	for (i = 0; i < 1000; i++)
		gt_q(i % 4, i % 97 == 0 ? "FAIL" : "INFO", "x.y", "n=%d", i);
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	o.max_lines = GT_G0C_MAXLINES;
	o.max_bytes = GT_G0C_MAXBYTES;
	buf[0] = 0;
	gt_q_flush(&o);
	check_g0c_format(buf, o.len, "g0c-flood");
	CHK(has(buf, "G0 INFO truncated lines="), "队列溢出有 truncated 行");
	/* 超长 id / 值也不超 200 字节 */
	gt_q_reset();
	{
		char big[400];
		memset(big, 'z', sizeof(big) - 1);
		big[sizeof(big) - 1] = 0;
		gt_q(0, "INFO", big, "k=%s", big);
		memset(&o, 0, sizeof(o));
		o.buf = buf;
		o.cap = sizeof(buf);
		o.max_lines = GT_G0C_MAXLINES;
		o.max_bytes = GT_G0C_MAXBYTES;
		buf[0] = 0;
		gt_q_flush(&o);
		check_g0c_format(buf, o.len, "g0c-longline");
	}
	/* BO 表：同 id 重复 alloc / 未知 id free / 满表 */
	memset(&g_gc, 0, sizeof(g_gc));
	gt_gc_enable();
	gt_gc_api_begin(0);
	memset(&al, 0, sizeof(al));
	al.size = 1000;
	al.id = 5;
	rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_ALLOC, (long)&al, 0, 0, 0, GC_KGSL, 1);
	rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_ALLOC, (long)&al, 0, 0, 0, GC_KGSL, 1); /* 漏 free 又 alloc 同 id：只算 1 个活 */
	CHK(g_gc.ap[0].live_n == 1 && g_gc.ap[0].live_bytes == 1000, "同 id 重复 alloc 不重复计活 live_n=%ld", (long)g_gc.ap[0].live_n);
	memset(&fr, 0, sizeof(fr));
	fr.id = 999;
	rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_FREE, (long)&fr, 0, 0, 0, GC_KGSL, 1);
	CHK(g_gc.free_unknown == 1, "未知 id free 计 free_unknown");
	rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_ALLOC, (long)&al, 0, 0, -ENOMEM, GC_KGSL, 1);
	CHK(g_gc.ap[0].alloc_fail == 1, "alloc 失败计 alloc_fail");
	for (i = 0; i < GT_BO_TAB + 100; i++) {
		memset(&al, 0, sizeof(al));
		al.size = 1;
		al.id = (uint32_t)(1000 + i);
		rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_ALLOC, (long)&al, 0, 0, 0, GC_KGSL, 1);
	}
	CHK(g_gc.bo_overflow > 0, "BO 表满只计 bo_overflow=%u 不崩", g_gc.bo_overflow);
	/* 内存封顶：累计活字节 > 192 MB 置 mem_cap */
	memset(&g_gc, 0, sizeof(g_gc));
	gt_gc_enable();
	gt_gc_api_begin(1);
	for (i = 0; i < 13; i++) {
		memset(&al, 0, sizeof(al));
		al.size = 16u << 20;
		al.id = (uint32_t)(i + 1);
		rec(GT_NR_IOCTL, 5, (long)GT_CMD_GPUOBJ_ALLOC, (long)&al, 0, 0, 0, GC_KGSL, 1);
		if (i < 11)
			CHK(!g_gc.mem_cap, "未超 192 MB 不置 mem_cap i=%d", i);
	}
	CHK(g_gc.mem_cap == 1, "超过 192 MB 置 mem_cap（13 x 16 MB = 208 MB）");
}

static int run_pure(void)
{
	pure_bpf();
	pure_fwd_rules();
	pure_hist();
	pure_known();
	pure_calc();
	pure_record_format();
	pure_limits();
	pure_misc();
	pure_g0c();
	if (g_bad) {
		fprintf(stderr, "pure: %d 项失败\n", g_bad);
		return 1;
	}
	puts("pure ok");
	return 0;
}

/* ---------------- --trap ---------------- */
static char g_tmp[256];
static char g_fakepath[300];
static volatile int g_t_done;
static char g_tfail[4096];
static int g_nfail;

#define TCHK(c, ...) \
	do { \
		if (!(c)) { \
			size_t l_ = strlen(g_tfail); \
			g_nfail++; \
			snprintf(g_tfail + l_, sizeof(g_tfail) - l_, "TRAP CHECK FAIL line %d: ", __LINE__); \
			l_ = strlen(g_tfail); \
			snprintf(g_tfail + l_, sizeof(g_tfail) - l_, __VA_ARGS__); \
			l_ = strlen(g_tfail); \
			snprintf(g_tfail + l_, sizeof(g_tfail) - l_, "\n"); \
		} \
	} while (0)

static long g_ppid_before;
static volatile int g_child_done;

static void *child_thread(void *arg)
{
	int fd = (int)(long)arg;
	lseek(fd, 0, SEEK_SET);
	g_child_done = 1;
	return NULL;
}

static void *trap_worker(void *arg)
{
	sigset_t ss;
	int fd, r, i, e;
	char buf[64];
	uint32_t total0, kgsl0;
	struct sock_filter f[8];
	struct sock_fprog fp;
	pthread_t th;
	(void)arg;
	sigemptyset(&ss);
	sigaddset(&ss, SIGSYS);
	pthread_sigmask(SIG_UNBLOCK, &ss, NULL);
	r = gt_install();
	TCHK(r == 0, "gt_install = %d", r);
	if (r != 0)
		goto done;
	gt_calibrate(2000);
	TCHK(g_gt.calib_n == 2000, "calib_n=%u", g_gt.calib_n);
	{
		uint32_t p50, p99;
		gt_calib_stats(&p50, &p99);
		TCHK(p50 > 0 && p99 >= p50, "calib p50=%u p99=%u", p50, p99);
	}
	TCHK(find_slot(GT_NR_GETPPID, GC_OTHER, 0) == NULL && find_slot(GT_NR_GETPPID, GC_KGSL, 0) == NULL, "标定的 getppid 不进聚合表");
	/* 返回值透传：getppid 返回真实 ppid */
	TCHK(syscall(__NR_getppid) == g_ppid_before, "getppid 返回值透传");
	g_gt.phase = PH_GL_ITER;

	/* 打开一个路径含 tag 的 symlink（-> /dev/null）：分类成 kgsl */
	fd = open(g_fakepath, O_RDWR);
	TCHK(fd >= 3, "open fake kgsl fd=%d errno=%d", fd, errno);
	TCHK(g_gt.fdcls[fd] == GC_KGSL, "openat 后 fd 类别 = kgsl (%d)", g_gt.fdcls[fd]);
	/* 失败的 open：/dev/kgsl-3d0 在 host 上不存在 -> ENOENT，仍被记成 kgsl 类的一次失败打开 */
	{
		int fd2 = open("/dev/kgsl-3d0-nonexistent", O_RDWR);
		e = errno;
		TCHK(fd2 < 0 && e == ENOENT, "ENOENT 透传 fd2=%d errno=%d", fd2, e);
	}
	{
		int fd3 = open("/dev/null", O_RDWR);
		TCHK(fd3 >= 3 && g_gt.fdcls[fd3] == GC_OTHER, "/dev/null 类别 other");
		/* type 0x09 ioctl 打在非 kgsl fd 上：被陷入，但归 other，不算 kgsl */
		kgsl0 = g_gt.ctr_kgsl;
		memset(buf, 0, sizeof(buf));
		r = ioctl(fd3, 0xc040094aUL, buf);
		TCHK(r == -1 && errno == ENOTTY, "非 kgsl fd 上 ioctl ENOTTY");
		TCHK(g_gt.ctr_kgsl == kgsl0, "非 kgsl fd 不计 kgsl_calls");
		TCHK(g_gt.cls_ioctl[GC_OTHER] >= 1, "类别 other 计数");
		close(fd3);
	}

	/* N 次 GPU_COMMAND：/dev/null 的 ioctl 一律 ENOTTY */
	for (i = 0; i < 50; i++) {
		memset(buf, 0, sizeof(buf));
		r = ioctl(fd, 0xc040094aUL, buf);
		e = errno;
		if (i == 0)
			TCHK(r == -1 && e == ENOTTY, "ioctl 返回值 / errno 透传: r=%d errno=%d", r, e);
	}
	{
		const struct gt_slot *s = find_slot(GT_NR_IOCTL, GC_KGSL, 0xc040094au);
		TCHK(s && s->n == 50 && s->err == 50, "GPU_COMMAND 槽 n=%u err=%u", s ? s->n : 0, s ? s->err : 0);
		TCHK(s && s->err_no[0] == ENOTTY && s->err_cnt[0] == 50, "errno 计数 ENOTTY");
		TCHK(g_gt.ctr_kgsl == 50 && g_gt.ph_gpucmd_try[PH_GL_ITER] == 50 && g_gt.ph_gpucmd[PH_GL_ITER] == 0, "ctr_kgsl=%u try=%u ok=%u（全 ENOTTY：尝试 50 次、成功 0 次）", g_gt.ctr_kgsl, g_gt.ph_gpucmd_try[PH_GL_ITER], g_gt.ph_gpucmd[PH_GL_ITER]);
		TCHK(s && gt_hpct(s->hist, 50) > 0, "svc 直方图有数");
	}
	/* type 不在白名单：不陷入（total 不变） */
	total0 = g_gt.ctr_total;
	r = ioctl(fd, _IOWR('Z', 1, long), buf);
	TCHK(r == -1 && errno == ENOTTY && g_gt.ctr_total == total0, "type 'Z' 不陷入 total %u -> %u", total0, g_gt.ctr_total);
	r = ioctl(fd, _IOWR('b', 1, long), buf); /* 'b' 要陷入 */
	TCHK(g_gt.ctr_total == total0 + 1, "type 'b' 陷入");
	/* 未知 kgsl cmd */
	r = ioctl(fd, 0xc0100977UL, buf);
	TCHK(find_slot(GT_NR_IOCTL, GC_KGSL, 0xc0100977u) != NULL, "未知 cmd 有自己的槽");
	/* lseek / mmap / close */
	for (i = 0; i < 3; i++)
		TCHK(lseek(fd, 0, SEEK_SET) == 0, "lseek 返回 0");
	{
		const struct gt_slot *s = find_slot(GT_NR_LSEEK, GC_KGSL, 0);
		TCHK(s && s->n == 3, "lseek n=%u", s ? s->n : 0);
	}
	{
		uint32_t m0 = g_gt.ctr_mmap;
		void *p = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		TCHK(p != MAP_FAILED && g_gt.ctr_mmap == m0, "mmap(fd=-1) 不陷入");
		munmap(p, 4096);
		p = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE, fd, 0);
		TCHK(p == MAP_FAILED && errno == ENODEV, "mmap(/dev/null) -> ENODEV errno=%d", errno);
		TCHK(g_gt.ctr_mmap == m0 + 1 && g_gt.mm[0].n == 1 && g_gt.mm[0].err == 1, "mmap(kgsl 类 fd) 被记 n=%u err=%u", g_gt.mm[0].n, g_gt.mm[0].err);
	}
	/* 线程继承：子线程里的 lseek 被记，tid 数 = 2 */
	TCHK(g_gt.ntid == 1, "目前只有 1 个线程 ntid=%u", g_gt.ntid);
	pthread_create(&th, NULL, child_thread, (void *)(long)fd);
	pthread_join(th, NULL);
	TCHK(g_child_done == 1 && g_gt.ntid == 2, "子线程继承过滤器 ntid=%u", g_gt.ntid);
	/* 外来 SIGSYS：叠第二个过滤器对 getsid 做 TRAP -> 处理函数返回 -ENOSYS 并记 appfilter */
	memset(f, 0, sizeof(f));
	f[0] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr));
	f[1] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getsid, 0, 1);
	f[2] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
	f[3] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
	fp.len = 4;
	fp.filter = f;
	r = (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &fp);
	TCHK(r == 0, "叠第二个过滤器 r=%d errno=%d", r, errno);
	r = (int)syscall(__NR_getsid, 0);
	e = errno;
	TCHK(r == -1 && e == ENOSYS, "外来 SIGSYS -> -ENOSYS (r=%d errno=%d)", r, e);
	TCHK(g_gt.app_nr[0] == (uint32_t)__NR_getsid + 1 && g_gt.app_n[0] == 1 && g_gt.app_total == 1, "appfilter 记录 nr=%u n=%u", g_gt.app_nr[0], g_gt.app_n[0]);
	/* 外来 SIGSYS 之后我们自己的陷入仍然正常 */
	TCHK(lseek(fd, 0, SEEK_SET) == 0 && find_slot(GT_NR_LSEEK, GC_KGSL, 0)->n == 5, "外来 SIGSYS 后追踪照常: lseek n=%u", find_slot(GT_NR_LSEEK, GC_KGSL, 0)->n);
	/* 栈上的 munmap：处理函数不真去 munmap 脚下的栈（这里 munmap 一块不含 sp 的范围当对照） */
	{
		void *p = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		r = munmap(p, 8192);
		TCHK(r == 0 && g_gt.stack_munmap == 0, "普通 munmap 照常执行");
		/* 普通地址（不在 kgsl SVM 窗口）的 munmap 根本不陷入：线程退出时 bionic 在栈上 munmap 就不会被杀 */
		TCHK(find_slot(GT_NR_MUNMAP, GC_OTHER, 0) == NULL, "SVM 窗口外的 munmap 不被陷入（无槽）");
		/* 窗口内的 munmap 被陷入并计数 */
		p = mmap((void *)0x1200000000UL, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
		if (p == (void *)0x1200000000UL) {
			const struct gt_slot *s;
			r = munmap(p, 8192);
			s = find_slot(GT_NR_MUNMAP, GC_OTHER, 0);
			TCHK(r == 0 && s && s->n == 1, "SVM 窗口内 [64G,256G) 的 munmap 被陷入 n=%u", s ? s->n : 0);
		} else {
			if (p != MAP_FAILED)
				munmap(p, 8192); /* 该地址在这台机器上映射不到：窗口内用例跳过 */
		}
	}
	/* G0C：真 seccomp 下的帧窗口 / 窗口外 / 线程位图（hook 在处理函数里跑） */
	{
		const struct gt_frame *fr;
		uint32_t out0;
		gt_gc_enable();
		gt_gc_api_begin(0);
		out0 = g_gc.outside;
		r = ioctl(fd, 0xc040094aUL, buf); /* 窗口外 */
		TCHK(g_gc.outside == out0 + 1 && g_gc.outside_gpu == 1, "G0C 窗口外 outside=%u gpu=%u", g_gc.outside, g_gc.outside_gpu);
		gt_frame_begin(0, 0, 3);
		for (i = 0; i < 8; i++)
			r = ioctl(fd, 0xc040094aUL, buf);
		gt_frame_end();
		fr = &g_gc.fr[gt_fr_slot(0, 0, 3)];
		TCHK(fr->used && fr->nk == 8 && fr->nr[0x4a] == 8, "G0C 帧 3：nk=%u nr[4a]=%u", fr->nk, fr->nr[0x4a]);
		TCHK(__builtin_popcountll(fr->tid_mask) == 1 && fr->ms10 < 10000, "G0C 帧线程位图 %d 位 ms10=%u", __builtin_popcountll(fr->tid_mask), fr->ms10);
		gt_gc_api_end(0);
		g_gc.on = 0;
		out0 = g_gc.outside;
		r = ioctl(fd, 0xc040094aUL, buf);
		TCHK(g_gc.outside == out0 && fr->nk == 8, "G0C 关闭后不再计数");
	}
	/* close */
	TCHK(close(fd) == 0 && g_gt.fdcls[fd] == 0, "close 清类别");
	{
		const struct gt_slot *s = find_slot(GT_NR_CLOSE, GC_KGSL, 0);
		TCHK(s && s->n == 1, "close 槽 n=%u", s ? s->n : 0);
	}
	/* 事件环溢出：GT_RING + 1000 次 getppid（便宜的陷入） */
	for (i = 0; i < (int)GT_RING + 1000; i++)
		syscall(__NR_getppid);
	TCHK(g_gt.ring_n >= GT_RING + 1000 && g_gt.ev_dropped >= 600, "事件环溢出 ring_n=%u dropped=%u", g_gt.ring_n, g_gt.ev_dropped);
done:
	g_t_done = 1;
	for (;;)
		sleep(60); /* 不退出 */
	return NULL;
}

static int run_trap(void)
{
	static char buf[GT_OUT_MAXBYTES + 256];
	struct gt_out o;
	struct gt_report r;
	pthread_t th;
	int i;
	snprintf(g_tmp, sizeof(g_tmp), "/tmp/gt-host-%d", (int)getpid());
	mkdir(g_tmp, 0700);
	snprintf(g_fakepath, sizeof(g_fakepath), "%s/" GT_FAKE_KGSL_TAG, g_tmp);
	if (symlink("/dev/null", g_fakepath) != 0) {
		perror("symlink");
		return 1;
	}
	g_ppid_before = (long)getppid();
	if (pthread_create(&th, NULL, trap_worker, NULL) != 0)
		return 1;
	for (i = 0; i < 600 && !g_t_done; i++) {
		struct timespec ts = { 0, 50 * 1000000L };
		nanosleep(&ts, NULL);
	}
	CHK(g_t_done, "工作线程在 30 s 内完成");
	if (g_nfail) {
		fputs(g_tfail, stderr);
		g_bad += g_nfail;
	}
	fill_report(&r, 0);
	r.gl.ran = r.vk.ran = r.ahb.ran = 0;
	memset(&o, 0, sizeof(o));
	o.buf = buf;
	o.cap = sizeof(buf);
	gt_format(&o, &r);
	check_format(buf, o.len, "trap-format");
	CHK(has(buf, "G0 PASS trace.real proc=ok filt=ok kgsl_calls=61 ") || has(buf, "G0 PASS trace.real proc=ok filt=ok kgsl_calls=62 "), "trace.real PASS + kgsl_calls: %.200s", buf);
	CHK(has(buf, "threads=2 "), "threads=2");
	CHK(has(buf, "G0 INFO trace.appfilter nr="), "trace.appfilter 行");
	CHK(has(buf, "trace.unknown.1 cmd=c0100977 "), "trace.unknown 行");
	CHK(has(buf, "G0 INFO trace.open.") && has(buf, "path=/dev/kgsl-3d0-nonexistent cls=kgsl n=1 err=1"), "trace.open 行: 失败的 kgsl 打开");
	CHK(has(buf, "G0 INFO trace.mmap.kgsl n=1 "), "trace.mmap.kgsl 行");
	unlink(g_fakepath);
	rmdir(g_tmp);
	if (g_bad) {
		fprintf(stderr, "trap: %d 项失败\n", g_bad);
		return 1;
	}
	puts("trap ok");
	fflush(stdout);
	return 0; /* 工作线程还睡着、带着过滤器：直接 exit_group */
}

/* ---------------- --run ---------------- */
static int run_jni(const char *dir)
{
	struct JNINativeInterface ni;
	JNIEnv env = &ni;
	char p[300];
	struct stat st;
	memset(&ni, 0, sizeof(ni));
	ni.NewStringUTF = fake_NewStringUTF;
	ni.GetStringUTFChars = fake_GetStringUTFChars;
	ni.ReleaseStringUTFChars = fake_ReleaseStringUTFChars;
	if (Java_com_xycs_vmbench_GpuTraceNative_abi(&env, NULL) != 2)
		return 1;
	Java_com_xycs_vmbench_GpuTraceNative_run(&env, NULL, (jstring)(void *)dir, 5000, 15);
	fputs("---- reentry ----\n", stdout);
	Java_com_xycs_vmbench_GpuTraceNative_run(&env, NULL, (jstring)(void *)dir, 5000, 15);
	snprintf(p, sizeof(p), "%s/trace-lines.txt", dir);
	if (stat(p, &st) != 0 || st.st_size < 100)
		fprintf(stderr, "trace-lines.txt 缺失\n"), g_bad++;
	snprintf(p, sizeof(p), "%s/trace.txt", dir);
	if (stat(p, &st) != 0 || st.st_size < 100 || st.st_size > 262144)
		fprintf(stderr, "trace.txt 缺失或超限\n"), g_bad++;
	fflush(stdout);
	return g_bad ? 1 : 0;
}

/* G0C：runG0c（flags bit0 GL bit1 VK bit2 仅枚举）；host 上需要 GT_REAL_LIBS=1（Mesa / lavapipe）才有场景可跑 */
static int run_g0c(const char *dir, int flags, int budget)
{
	struct JNINativeInterface ni;
	JNIEnv env = &ni;
	char p[300];
	struct stat st;
	memset(&ni, 0, sizeof(ni));
	ni.NewStringUTF = fake_NewStringUTF;
	ni.GetStringUTFChars = fake_GetStringUTFChars;
	ni.ReleaseStringUTFChars = fake_ReleaseStringUTFChars;
	if (Java_com_xycs_vmbench_GpuTraceNative_abi(&env, NULL) != 2)
		return 1;
	Java_com_xycs_vmbench_GpuTraceNative_runG0c(&env, NULL, (jstring)(void *)dir, budget, flags);
	fputs("---- reentry ----\n", stdout);
	Java_com_xycs_vmbench_GpuTraceNative_runG0c(&env, NULL, (jstring)(void *)dir, budget, flags);
	snprintf(p, sizeof(p), "%s/trace-lines.txt", dir);
	if (stat(p, &st) != 0 || st.st_size < 100)
		fprintf(stderr, "trace-lines.txt 缺失\n"), g_bad++;
	fflush(stdout);
	return g_bad ? 1 : 0;
}

int main(int argc, char **argv)
{
	if (argc > 1 && !strcmp(argv[1], "--pure"))
		return run_pure();
	if (argc > 1 && !strcmp(argv[1], "--trap"))
		return run_trap();
	if (argc > 2 && !strcmp(argv[1], "--run"))
		return run_jni(argv[2]);
	if (argc > 2 && !strcmp(argv[1], "--run-g0c"))
		return run_g0c(argv[2], argc > 3 ? atoi(argv[3]) : 3, argc > 4 ? atoi(argv[4]) : 40000);
	fprintf(stderr, "usage: %s --pure | --trap | --run <dir> | --run-g0c <dir> [flags] [budget_ms]\n", argv[0]);
	return 2;
}
