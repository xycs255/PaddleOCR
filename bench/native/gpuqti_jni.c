/*
 * gpuqti_jni.c - GPU 直通 G0C (d)：QTI mapper 句柄序列化 / 改写 / 导入试验（JNI 共享库 libgpuqti.so）。
 *
 * 角色（计划 §7；v118 g0cf 重设计见 android/docs/gpu-passthrough.md §14.10）：
 *   生产者（主进程）  produce / payload / fds / prodInfo / info / release / payloadQ / fdsQ / selfCheck：
 *                     分配两块 1080x2376 R8G8B8A8 AHardwareBuffer（GPU_FRAMEBUFFER|COMPOSER_OVERLAY|GPU_SAMPLED_IMAGE，无 CPU 位），把主缓冲 A 经 socketpair 序列化；
 *                     再分配一块 256x256 可锁缓冲 Q（CPU 读写 + GPU 位，不含 COMPOSER_OVERLAY），用 CPU 写 8 个固定像素后同样序列化。
 *                     selfCheck 在生产者进程里对 A 做「自用」读回（p.self，同时把 C0 写进 A）和「同进程重导入」读回（p.reimp）。
 *   消费者（:gpuqti） consume：对「原样 / 逐项改写」的载荷（+ 原 fd）在新 socketpair 上 AHardwareBuffer_recvHandleFromUnixSocket
 *                     （框架在这里走手机自己的 QTI mapper importBuffer），再按「使用级别」判断「接受并可用」：
 *                     import（只做 recv + describe + id）/ lock（CPU lock 读 Q 的 8 个固定像素）/ gl（EGLImage + FBO 读回 C0）。
 *                     试验结果逐行 O_APPEND 到 outDir/qti-trials.txt，崩溃后 Java 读文件续跑（startIdx / startRep）。
 *                     ladder：控制梯子（imp.chg / c.dma / c.lock / c.self / c.nocl / c.imp），逐级写 outDir/qti-ladder.txt，一级失败不影响后面。
 *                     纯 C 逻辑在 gpuqti_core.h。
 *
 * JNI（package com.xycs.vmbench，类 GpuQtiNative）：
 *   static native int    abi();                                       // 返回 2
 *   static native int    produce(String outDir, int w, int h);        // 0 ok；<0 错误码（见 gq_produce）；Q 失败不算错（info 里有 qti.prodq 行）
 *   static native byte[] payload();  / int[] fds();                   // A 的序列化字节 / fd 的 dup（调用方负责 close / adoptFd）
 *   static native byte[] payloadQ(); / int[] fdsQ();                  // Q 的（没有 Q 时 null / 空）
 *   static native int[]  prodInfo();                                  // {pid, tid, foreign_id_hi, foreign_id_lo}
 *   static native String info();                                      // qti.prod / qti.prodq 行（\n 分隔）
 *   static native void   release();
 *   static native String selfCheck(String outDir);                    // 生产者进程里的 p.self / p.reimp；写 outDir/qti-ladder.txt；返回 "done" 或 "G0 ..." 失败行
 *   static native String ladder(String outDir, byte[] pay, int[] fds, byte[] payQ, int[] fdsQ, int[] prodInfo, int startRung, int flags, int budgetMs);
 *     flags bit0 = 生产者已经把 C0 写进 A（p.self 成功），c.nocl 才有意义。返回 "done planned=6 next=<n>" 或失败行。
 *   static native String consume(String outDir, byte[] payload, int[] fds, int[] prodInfo, int startIdx, int startRep, int budgetMs, int mode);
 *     mode = 使用级别（1 import 2 lock 3 gl（对照写 C0、其余只读）4 gl（每个试验先写 C0））| GL 变体 << 4 | (Q 精简计划) << 8。
 *     返回 "done planned=<N> next=<M>"（M = N+1 表示全跑完，否则预算到了停在 M）或 "G0 FAIL|SKIP qti.cons reason=<...>"。
 *     消费者进程的 fd 归 consume 所有（结束时 close）。每个试验 3 秒看门狗：超时 _exit(97)（B 行已写、E 行没有）。
 *     每个消费者进程最多跑 GQ_PER_PROC 次试验，且任何非 OK 结果之后立刻退出（"stopped=respawn"），重试在新进程里做；
 *     新进程先原样导入一次（prime，只到 import 级：recv + describe + id），失败就返回 "stopped=prime_fail"（不跑任何试验）。
 *     GPU / lock 使用只对 ctrl / magic / pid / id / hid / 组 pid / id 这几类做；几何 / 大小 / 头字段 / 小值 / 其它整数只到 describe。
 *     对照的 GPU / lock 使用失败（NOUSE）不再停掉阶段：Java 读到 ctrl 是 NOUSE / BADC 后改用 import 级（mode=1）继续，判决降成 import 级（弱接受、确凿拒绝）。
 *     边界（未验证的假设）：Android 16 上 QTI mapper 在本进程内加载，importBuffer / freeBuffer 不经过分配器 HAL；真正的暴露面是进程内 mapper、Adreno 的 EGL 导入和 kgsl。
 *     主进程在消费者阶段结束后做一次「新分配 + 释放」健康检查（qti.post）。
 *
 * 只链 -llog -ldl，其余全 dlopen；Java 侧 SDK_INT>=29 才 loadLibrary。永远不抛 Java 异常。
 * 编译：aarch64-linux-android29-clang -shared -fPIC -fvisibility=hidden -O2 -s gpuqti_jni.c -llog -ldl
 * 自检：gcc -DGQ_SELFTEST（AHB / EGL 由 gpuqti_host_test.c 的假实现代替，不含 JNI 导出）。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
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
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#include "gpuqti_core.h"

#ifndef GQ_SELFTEST
#include <android/log.h>
#include <dlfcn.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <jni.h>
#define GQLOG(...) __android_log_print(ANDROID_LOG_INFO, "gpuqti", __VA_ARGS__)
#else
#define GQLOG(...) ((void)0)
#endif

#define GQ_PAYMAX 4096
#define GQ_TRIAL_MS 3000
#define GQ_PER_PROC 20 /* 一个消费者进程最多跑这么多次试验（含重试）就退出换新进程 */
static int g_trial_ms = GQ_TRIAL_MS; /* 自检里可用 GQ_TRIAL_MS 环境变量缩短 */

/* AHardwareBuffer_Desc 的镜像（不引入 android/hardware_buffer.h，host 也能编） */
struct gq_desc {
	uint32_t width, height, layers, format;
	uint64_t usage;
	uint32_t stride, rfu0;
	uint64_t rfu1;
};
_Static_assert(sizeof(struct gq_desc) == 40, "AHardwareBuffer_Desc 布局");

#define GQ_USAGE_CPU_READ_RARELY 2ull
#define GQ_USAGE_CPU_READ_OFTEN 3ull
#define GQ_USAGE_CPU_WRITE_OFTEN (3ull << 4)
#define GQ_USAGE_SAMPLED (1ull << 8)
#define GQ_USAGE_FB (1ull << 9)
#define GQ_USAGE_OVERLAY (1ull << 11)

/* gl_open 的结果 / 环境信息（写进 qti.gl.open 行） */
struct gq_glo {
	int rc;        /* 0 ok；-1 dlopen；-2 符号缺；-3 display / initialize；-4 choose config；-5 pbuffer / context / makecurrent；-6 eglGetProcAddress 缺（miss 位图） */
	uint32_t egl_e;
	uint32_t miss; /* rc == -6：bit0 createImage bit1 destroyImage bit2 getNativeClientBuffer bit3 targetTexture2D */
	char ext[24];  /* nb1,ib1,gnc1,oei1：EGL_ANDROID_image_native_buffer / EGL_KHR_image_base / EGL_ANDROID_get_native_client_buffer / GL_OES_EGL_image */
	char gles[12];
	char rend[24];
	int angle;
	int ms;
};

struct gq_ops {
	int (*allocate)(const struct gq_desc *d, void **out);
	void (*release)(void *b);
	void (*describe)(const void *b, struct gq_desc *d);
	int (*lock_try)(void *b); /* 试 CPU_READ lock（成功则立刻 unlock）；返回 lock 的返回值 */
	int (*send)(const void *b, int sock);
	int (*recv)(int sock, void **out);
	int (*getid)(const void *b, uint64_t *id); /* 可为 NULL（API < 31） */
	int (*gl_open)(struct gq_glo *o);          /* 0 ok；只调一次 */
	/* 导入 + 可选清成颜色 + 读回中心 / 左上 / 右下三个像素。variant 0 默认，1 = 纹理 MIN / MAG_FILTER=NEAREST，2 = renderbuffer 代替纹理。返回 r->st（GQ_S_*） */
	int (*gl_use)(void *b, int w, int h, int clear, uint32_t rgba, int variant, struct gq_glr *r);
	void (*gl_close)(void);
	int (*lock_fill)(void *b, const struct gq_desc *d);             /* 生产者：CPU 写 8 个固定像素；0 ok */
	int (*lock_read)(void *b, const struct gq_desc *d, uint32_t *px); /* 消费者：CPU 读 8 个像素到 px[GQ_QN]；0 ok */
	/* 导入后的 native_handle 整数区（API 31+ AHardwareBuffer_getNativeHandle）；返回整数个数，不可用 -1。nfds 可为 NULL */
	int (*handle_ints)(const void *b, int *nfds, uint32_t *ints, int cap);
};
static struct gq_ops OPS;
static int g_ops_ready;

/* ------------------------------------------------------------------ */
/* 工具                                                                 */
/* ------------------------------------------------------------------ */
static int64_t gq_now_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static const char *gq_errname(int e)
{
	static char b[16];
	if (e < 0)
		e = -e;
	switch (e) {
	case EPERM: return "EPERM";
	case ENOENT: return "ENOENT";
	case EIO: return "EIO";
	case EBADF: return "EBADF";
	case EAGAIN: return "EAGAIN";
	case ENOMEM: return "ENOMEM";
	case EACCES: return "EACCES";
	case EFAULT: return "EFAULT";
	case EBUSY: return "EBUSY";
	case ENODEV: return "ENODEV";
	case EINVAL: return "EINVAL";
	case EMFILE: return "EMFILE";
	case ENOSYS: return "ENOSYS";
	case EPROTO: return "EPROTO";
	case EBADMSG: return "EBADMSG";
	case EOVERFLOW: return "EOVERFLOW";
	case EMSGSIZE: return "EMSGSIZE";
	case ENOTSOCK: return "ENOTSOCK";
	case EPIPE: return "EPIPE";
	default: break;
	}
	snprintf(b, sizeof(b), "rc%d", e);
	return b;
}

static int gq_append(int fd, const char *s, size_t n)
{
	while (n) {
		ssize_t r = write(fd, s, n);
		if (r <= 0)
			return -1;
		s += r;
		n -= (size_t)r;
	}
	return 0;
}
static void gq_wline(int fd, const char *fmt, ...)
{
	char b[256];
	int n;
	va_list ap;
	if (fd < 0)
		return;
	va_start(ap, fmt);
	n = vsnprintf(b, sizeof(b) - 1, fmt, ap);
	va_end(ap);
	if (n < 0)
		return;
	if (n > 198)
		n = 198;
	b[n++] = '\n';
	gq_append(fd, b, (size_t)n);
}
static int gq_open_app(const char *dir, const char *name, int trunc)
{
	char p[400];
	snprintf(p, sizeof(p), "%s/%s", dir, name);
	return open(p, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | (trunc ? O_TRUNC : 0), 0600);
}

/* ------------------------------------------------------------------ */
/* 真实 AHB / EGL（仅产品构建）                                           */
/* ------------------------------------------------------------------ */
#ifndef GQ_SELFTEST
typedef int (*pf_allocate)(const struct gq_desc *, void **);
typedef void (*pf_release)(void *);
typedef void (*pf_describe)(const void *, struct gq_desc *);
typedef int (*pf_lock)(void *, uint64_t, int32_t, const void *, void **);
typedef int (*pf_unlock)(void *, int32_t *);
typedef int (*pf_send)(const void *, int);
typedef int (*pf_recv)(int, void **);
typedef int (*pf_getid)(const void *, uint64_t *);
typedef const void *(*pf_gnh)(const void *);

static pf_allocate r_allocate;
static pf_release r_release;
static pf_describe r_describe;
static pf_lock r_lock;
static pf_unlock r_unlock;
static pf_send r_send;
static pf_recv r_recv;
static pf_getid r_getid;
static pf_gnh r_gnh;

static int real_allocate(const struct gq_desc *d, void **o) { return r_allocate(d, o); }
static void real_release(void *b) { r_release(b); }
static void real_describe(const void *b, struct gq_desc *d) { r_describe(b, d); }
static int real_lock_try(void *b)
{
	void *addr = NULL;
	int rc = r_lock(b, GQ_USAGE_CPU_READ_RARELY, -1, NULL, &addr);
	if (rc == 0 && r_unlock)
		r_unlock(b, NULL);
	return rc;
}
/* 生产者：对 Q 做 CPU 写，写 8 个固定像素（图案见 gpuqti_core.h gq_qval） */
static int real_lock_fill(void *b, const struct gq_desc *d)
{
	void *addr = NULL;
	int rc = r_lock(b, GQ_USAGE_CPU_WRITE_OFTEN, -1, NULL, &addr), i;
	if (rc != 0)
		return rc;
	if (!addr) {
		if (r_unlock)
			r_unlock(b, NULL);
		return -EFAULT;
	}
	for (i = 0; i < GQ_QN; i++) {
		int x, y;
		uint32_t v = gq_qval(i);
		gq_qpos(i, &x, &y);
		if ((uint32_t)x < d->width && (uint32_t)y < d->height)
			memcpy((uint8_t *)addr + ((size_t)y * d->stride + (size_t)x) * 4, &v, 4);
	}
	if (r_unlock)
		r_unlock(b, NULL);
	return 0;
}
/* 消费者：对导入的 Q 做 CPU 读 8 个像素 */
static int real_lock_read(void *b, const struct gq_desc *d, uint32_t *px)
{
	void *addr = NULL;
	int rc = r_lock(b, GQ_USAGE_CPU_READ_OFTEN, -1, NULL, &addr), i;
	if (rc != 0)
		return rc;
	if (!addr) {
		if (r_unlock)
			r_unlock(b, NULL);
		return -EFAULT;
	}
	for (i = 0; i < GQ_QN; i++) {
		int x, y;
		gq_qpos(i, &x, &y);
		px[i] = 0;
		if ((uint32_t)x < d->width && (uint32_t)y < d->height)
			memcpy(&px[i], (const uint8_t *)addr + ((size_t)y * d->stride + (size_t)x) * 4, 4);
	}
	if (r_unlock)
		r_unlock(b, NULL);
	return 0;
}
static int real_send(const void *b, int s) { return r_send(b, s); }
static int real_recv(int s, void **o) { return r_recv(s, o); }
static int real_getid(const void *b, uint64_t *id) { return r_getid(b, id); }
/* native_handle_t 的镜像：{ int version; int numFds; int numInts; int data[]; }，整数区在 data[numFds ...] */
static int real_handle_ints(const void *b, int *nfds, uint32_t *ints, int cap)
{
	const int *nh;
	int nf, ni, k;
	if (!r_gnh)
		return -1;
	nh = (const int *)r_gnh(b);
	if (!nh || nh[0] < 12 || nh[1] < 0 || nh[1] > 64 || nh[2] < 0 || nh[2] > 4096)
		return -1;
	nf = nh[1];
	ni = nh[2];
	if (nfds)
		*nfds = nf;
	for (k = 0; k < ni && k < cap; k++)
		ints[k] = (uint32_t)nh[3 + nf + k];
	return ni;
}

static struct {
	void *egl, *gles;
	EGLDisplay dpy;
	EGLContext ctx;
	EGLSurface surf;
	int ok;
	uint32_t open_egl;
	PFNEGLCREATEIMAGEKHRPROC createImage;
	PFNEGLDESTROYIMAGEKHRPROC destroyImage;
	PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getClientBuffer;
	PFNGLEGLIMAGETARGETTEXTURE2DOESPROC targetTex;
	PFNGLEGLIMAGETARGETRENDERBUFFERSTORAGEOESPROC targetRb;
	EGLDisplay (*GetDisplay)(EGLNativeDisplayType);
	EGLBoolean (*Initialize)(EGLDisplay, EGLint *, EGLint *);
	EGLBoolean (*ChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
	EGLSurface (*CreatePbuffer)(EGLDisplay, EGLConfig, const EGLint *);
	EGLContext (*CreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
	EGLBoolean (*MakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
	EGLBoolean (*DestroyContext)(EGLDisplay, EGLContext);
	EGLBoolean (*DestroySurface)(EGLDisplay, EGLSurface);
	EGLint (*GetError)(void);
	const char *(*QueryString)(EGLDisplay, EGLint);
	void *(*GetProcAddress)(const char *);
	void (*glGenTextures)(GLsizei, GLuint *);
	void (*glBindTexture)(GLenum, GLuint);
	void (*glDeleteTextures)(GLsizei, const GLuint *);
	void (*glTexParameteri)(GLenum, GLenum, GLint);
	void (*glGenFramebuffers)(GLsizei, GLuint *);
	void (*glBindFramebuffer)(GLenum, GLuint);
	void (*glDeleteFramebuffers)(GLsizei, const GLuint *);
	void (*glFramebufferTexture2D)(GLenum, GLenum, GLenum, GLuint, GLint);
	void (*glGenRenderbuffers)(GLsizei, GLuint *);
	void (*glBindRenderbuffer)(GLenum, GLuint);
	void (*glDeleteRenderbuffers)(GLsizei, const GLuint *);
	void (*glFramebufferRenderbuffer)(GLenum, GLenum, GLenum, GLuint);
	GLenum (*glCheckFramebufferStatus)(GLenum);
	void (*glViewport)(GLint, GLint, GLsizei, GLsizei);
	void (*glClearColor)(GLfloat, GLfloat, GLfloat, GLfloat);
	void (*glClear)(GLbitfield);
	void (*glFinish)(void);
	void (*glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
	GLenum (*glGetError)(void);
	const GLubyte *(*glGetString)(GLenum);
} RG;

/* 取 s 里「ES 」后面的版本数字（"OpenGL ES 3.2 V@..." -> "3.2"）；找不到 "?" */
static void gq_gles_ver(const char *s, char *o, size_t cap)
{
	const char *p = s ? strstr(s, "ES ") : NULL;
	size_t n = 0;
	if (!p) {
		snprintf(o, cap, "?");
		return;
	}
	p += 3;
	while (*p && n + 1 < cap && ((*p >= '0' && *p <= '9') || *p == '.'))
		o[n++] = *p++;
	o[n] = 0;
	if (!n)
		snprintf(o, cap, "?");
}
static void gq_token(const char *s, char *o, size_t cap)
{
	size_t n = 0;
	if (!s)
		s = "?";
	for (; *s && n + 1 < cap; s++) {
		char c = *s;
		o[n++] = ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-') ? c : '_';
	}
	o[n] = 0;
	if (!n)
		snprintf(o, cap, "?");
}

static int real_gl_open(struct gq_glo *go)
{
	static const EGLint cfg_a[] = { EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
					EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
	static const EGLint pb_a[] = { EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE };
	static const EGLint ctx_a[] = { 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, 3, EGL_NONE };
	EGLConfig cfg;
	EGLint n = 0, maj = 0, min = 0;
	const char *ee = NULL, *ge = NULL, *gv = NULL, *gr = NULL;
	int nb = 0, ib = 0, gnc = 0, oei = 0;
	memset(go, 0, sizeof(*go));
	snprintf(go->ext, sizeof(go->ext), "-");
	snprintf(go->gles, sizeof(go->gles), "?");
	snprintf(go->rend, sizeof(go->rend), "?");
	RG.egl = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
	RG.gles = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
	if (!RG.egl || !RG.gles)
		return go->rc = -1;
#define E_(n_) *(void **)&RG.n_ = dlsym(RG.egl, "egl" #n_)
	E_(GetDisplay);
	E_(Initialize);
	E_(ChooseConfig);
	*(void **)&RG.CreatePbuffer = dlsym(RG.egl, "eglCreatePbufferSurface"); /* 真名；E_ 宏会拼成不存在的 eglCreatePbuffer（v118 的 nogl 根因） */
	E_(CreateContext);
	E_(MakeCurrent);
	E_(DestroyContext);
	E_(DestroySurface);
	E_(GetError);
	E_(QueryString);
	E_(GetProcAddress);
#undef E_
#define G_(n_) *(void **)&RG.n_ = dlsym(RG.gles, #n_)
	G_(glGenTextures);
	G_(glBindTexture);
	G_(glDeleteTextures);
	G_(glTexParameteri);
	G_(glGenFramebuffers);
	G_(glBindFramebuffer);
	G_(glDeleteFramebuffers);
	G_(glFramebufferTexture2D);
	G_(glGenRenderbuffers);
	G_(glBindRenderbuffer);
	G_(glDeleteRenderbuffers);
	G_(glFramebufferRenderbuffer);
	G_(glCheckFramebufferStatus);
	G_(glViewport);
	G_(glClearColor);
	G_(glClear);
	G_(glFinish);
	G_(glReadPixels);
	G_(glGetError);
	G_(glGetString);
#undef G_
	if (!RG.GetDisplay || !RG.Initialize || !RG.ChooseConfig || !RG.CreatePbuffer || !RG.CreateContext || !RG.MakeCurrent || !RG.GetProcAddress || !RG.GetError || !RG.glGenTextures ||
	    !RG.glReadPixels || !RG.glFinish || !RG.glFramebufferTexture2D || !RG.glGetError)
		return go->rc = -2;
	RG.dpy = RG.GetDisplay(EGL_DEFAULT_DISPLAY);
	if (RG.dpy == EGL_NO_DISPLAY || !RG.Initialize(RG.dpy, &maj, &min)) {
		go->egl_e = (uint32_t)RG.GetError();
		return go->rc = -3;
	}
	if (!RG.ChooseConfig(RG.dpy, cfg_a, &cfg, 1, &n) || n < 1) {
		go->egl_e = (uint32_t)RG.GetError();
		return go->rc = -4;
	}
	RG.surf = RG.CreatePbuffer(RG.dpy, cfg, pb_a);
	if (RG.surf == EGL_NO_SURFACE) {
		go->egl_e = (uint32_t)RG.GetError();
		return go->rc = -5;
	}
	RG.ctx = RG.CreateContext(RG.dpy, cfg, EGL_NO_CONTEXT, ctx_a);
	if (RG.ctx == EGL_NO_CONTEXT) {
		go->egl_e = (uint32_t)RG.GetError();
		return go->rc = -5;
	}
	if (!RG.MakeCurrent(RG.dpy, RG.surf, RG.surf, RG.ctx)) {
		go->egl_e = (uint32_t)RG.GetError();
		return go->rc = -5;
	}
	RG.createImage = (PFNEGLCREATEIMAGEKHRPROC)RG.GetProcAddress("eglCreateImageKHR");
	RG.destroyImage = (PFNEGLDESTROYIMAGEKHRPROC)RG.GetProcAddress("eglDestroyImageKHR");
	RG.getClientBuffer = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)RG.GetProcAddress("eglGetNativeClientBufferANDROID");
	RG.targetTex = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)RG.GetProcAddress("glEGLImageTargetTexture2DOES");
	RG.targetRb = (PFNGLEGLIMAGETARGETRENDERBUFFERSTORAGEOESPROC)RG.GetProcAddress("glEGLImageTargetRenderbufferStorageOES");
	/* 环境信息（扩展位、GL 版本、渲染器是不是 ANGLE：Android 15 / 16 上系统可能把 GLES 路由到 ANGLE-on-Vulkan，EGLImage 导入的失败模式完全不同） */
	ee = RG.QueryString ? RG.QueryString(RG.dpy, EGL_EXTENSIONS) : NULL;
	ge = RG.glGetString ? (const char *)RG.glGetString(GL_EXTENSIONS) : NULL;
	gv = RG.glGetString ? (const char *)RG.glGetString(GL_VERSION) : NULL;
	gr = RG.glGetString ? (const char *)RG.glGetString(GL_RENDERER) : NULL;
	nb = ee && strstr(ee, "EGL_ANDROID_image_native_buffer") != NULL;
	ib = ee && strstr(ee, "EGL_KHR_image_base") != NULL;
	gnc = ee && strstr(ee, "EGL_ANDROID_get_native_client_buffer") != NULL;
	oei = ge && strstr(ge, "GL_OES_EGL_image") != NULL;
	snprintf(go->ext, sizeof(go->ext), "nb%d,ib%d,gnc%d,oei%d", nb, ib, gnc, oei);
	gq_gles_ver(gv, go->gles, sizeof(go->gles));
	gq_token(gr, go->rend, sizeof(go->rend));
	go->angle = (gr && strstr(gr, "ANGLE") != NULL) || (gv && strstr(gv, "ANGLE") != NULL);
	if (!RG.createImage)
		go->miss |= 1;
	if (!RG.destroyImage)
		go->miss |= 2;
	if (!RG.getClientBuffer)
		go->miss |= 4;
	if (!RG.targetTex)
		go->miss |= 8;
	if (go->miss)
		return go->rc = -6;
	RG.ok = 1;
	return 0;
}

static void gq_drain(void)
{
	int k;
	for (k = 0; k < 8 && RG.glGetError() != GL_NO_ERROR; k++)
		;
}
static uint32_t gq_gle(void)
{
	GLenum e, last = 0;
	int k;
	for (k = 0; k < 8 && (e = RG.glGetError()) != GL_NO_ERROR; k++)
		last = e;
	return (uint32_t)last;
}

static int real_gl_use(void *b, int w, int h, int clear, uint32_t rgba, int variant, struct gq_glr *r)
{
	static const EGLint ia[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
	EGLImageKHR img;
	GLuint tex = 0, fbo = 0, rb = 0;
	uint8_t px[4] = { 0, 0, 0, 0 };
	int k;
	const int pos[3][2] = { { w / 2, h / 2 }, { 0, 0 }, { w - 1, h - 1 } };
	memset(r, 0, sizeof(*r));
	img = EGL_NO_IMAGE_KHR;
	if (!RG.ok) {
		r->st = GQ_S_NOGL;
		r->egl = RG.open_egl;
		return r->st;
	}
	if (variant == 2 && !(RG.targetRb && RG.glGenRenderbuffers && RG.glBindRenderbuffer && RG.glFramebufferRenderbuffer)) {
		r->st = GQ_S_NOGL; /* 变体不可用 */
		r->gl = 0xfff;
		return r->st;
	}
	gq_drain();
	img = RG.createImage(RG.dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, RG.getClientBuffer(b), ia);
	if (img == EGL_NO_IMAGE_KHR) {
		r->st = GQ_S_IMG;
		r->egl = (uint32_t)RG.GetError();
		r->gl = gq_gle();
		return r->st;
	}
	RG.glGenFramebuffers(1, &fbo);
	RG.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
	if (variant == 2) {
		RG.glGenRenderbuffers(1, &rb);
		RG.glBindRenderbuffer(GL_RENDERBUFFER, rb);
		RG.targetRb(GL_RENDERBUFFER, (GLeglImageOES)img);
		r->gl = gq_gle();
		if (r->gl != GL_NO_ERROR) {
			r->st = GQ_S_TEX;
			goto out;
		}
		RG.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb);
	} else {
		RG.glGenTextures(1, &tex);
		RG.glBindTexture(GL_TEXTURE_2D, tex);
		if (variant == 1 && RG.glTexParameteri) {
			RG.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
			RG.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
		}
		RG.targetTex(GL_TEXTURE_2D, (GLeglImageOES)img);
		r->gl = gq_gle();
		if (r->gl != GL_NO_ERROR) {
			r->st = GQ_S_TEX;
			goto out;
		}
		RG.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
	}
	gq_drain();
	{
		GLenum fs = RG.glCheckFramebufferStatus(GL_FRAMEBUFFER);
		if (fs != GL_FRAMEBUFFER_COMPLETE) {
			r->st = GQ_S_FBO;
			r->gl = (uint32_t)fs;
			goto out;
		}
	}
	if (clear) {
		RG.glViewport(0, 0, w, h);
		RG.glClearColor((float)(rgba & 0xff) / 255.f, (float)((rgba >> 8) & 0xff) / 255.f, (float)((rgba >> 16) & 0xff) / 255.f, (float)((rgba >> 24) & 0xff) / 255.f);
		RG.glClear(GL_COLOR_BUFFER_BIT);
		RG.glFinish();
		r->gl = gq_gle();
		if (r->gl != GL_NO_ERROR) {
			r->st = GQ_S_CLEAR;
			goto out;
		}
	}
	for (k = 0; k < 3; k++) {
		RG.glReadPixels(pos[k][0], pos[k][1], 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
		r->gl = gq_gle();
		if (r->gl != GL_NO_ERROR) {
			r->st = GQ_S_READ;
			goto out;
		}
		r->px[k] = (uint32_t)px[0] | ((uint32_t)px[1] << 8) | ((uint32_t)px[2] << 16) | ((uint32_t)px[3] << 24);
		r->npx = k + 1;
	}
	r->st = GQ_S_OK;
out:
	RG.glBindFramebuffer(GL_FRAMEBUFFER, 0);
	if (fbo)
		RG.glDeleteFramebuffers(1, &fbo);
	if (tex)
		RG.glDeleteTextures(1, &tex);
	if (rb && RG.glDeleteRenderbuffers)
		RG.glDeleteRenderbuffers(1, &rb);
	RG.destroyImage(RG.dpy, img);
	return r->st;
}

static void real_gl_close(void)
{
	if (!RG.ok)
		return;
	RG.MakeCurrent(RG.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
	if (RG.ctx != EGL_NO_CONTEXT)
		RG.DestroyContext(RG.dpy, RG.ctx);
	if (RG.surf != EGL_NO_SURFACE)
		RG.DestroySurface(RG.dpy, RG.surf);
	RG.ok = 0; /* 不 eglTerminate：生产者进程里 HWUI 还在用同一个 display */
}

static int real_gl_open_wrap(struct gq_glo *go)
{
	int rc = real_gl_open(go);
	RG.open_egl = go->egl_e;
	return rc;
}

static int gq_load_ops(void)
{
	void *h;
	if (g_ops_ready)
		return 0;
	h = dlopen("libnativewindow.so", RTLD_NOW | RTLD_LOCAL);
	if (!h)
		return -1;
	*(void **)&r_allocate = dlsym(h, "AHardwareBuffer_allocate");
	*(void **)&r_release = dlsym(h, "AHardwareBuffer_release");
	*(void **)&r_describe = dlsym(h, "AHardwareBuffer_describe");
	*(void **)&r_lock = dlsym(h, "AHardwareBuffer_lock");
	*(void **)&r_unlock = dlsym(h, "AHardwareBuffer_unlock");
	*(void **)&r_send = dlsym(h, "AHardwareBuffer_sendHandleToUnixSocket");
	*(void **)&r_recv = dlsym(h, "AHardwareBuffer_recvHandleFromUnixSocket");
	*(void **)&r_getid = dlsym(h, "AHardwareBuffer_getId");
	*(void **)&r_gnh = dlsym(h, "AHardwareBuffer_getNativeHandle");
	if (!r_allocate || !r_release || !r_describe || !r_lock || !r_send || !r_recv)
		return -2;
	OPS.allocate = real_allocate;
	OPS.release = real_release;
	OPS.describe = real_describe;
	OPS.lock_try = real_lock_try;
	OPS.send = real_send;
	OPS.recv = real_recv;
	OPS.getid = r_getid ? real_getid : NULL;
	OPS.gl_open = real_gl_open_wrap;
	OPS.gl_use = real_gl_use;
	OPS.gl_close = real_gl_close;
	OPS.lock_fill = real_lock_fill;
	OPS.lock_read = real_lock_read;
	OPS.handle_ints = r_gnh ? real_handle_ints : NULL;
	g_ops_ready = 1;
	return 0;
}
#else
static void gq_test_load(struct gq_ops *o); /* gpuqti_host_test.c 提供（在包含本文件之后定义） */
static int gq_load_ops(void)
{
	if (!g_ops_ready) {
		gq_test_load(&OPS);
		g_ops_ready = 1;
	}
	return 0;
}
#endif

/* ------------------------------------------------------------------ */
/* 生产者                                                               */
/* ------------------------------------------------------------------ */
static void *g_bufA, *g_bufB, *g_bufQ;
static uint8_t g_pay[GQ_PAYMAX], g_payq[GQ_PAYMAX];
static int g_paylen, g_pfds[8], g_npfds;
static int g_payqlen, g_qfds[8], g_nqfds;
static uint32_t g_pinfo[4];
static struct gq_hdr g_phdr;
static char g_info[1536];

/* 把 b 序列化到 pay / fds。返回 0 或负的阶段号 */
static int gq_serialize(void *b, uint8_t *pay, int *plen, int *fds, int *nfds)
{
	int sv[2] = { -1, -1 }, rc = 0, i;
	char ctl[CMSG_SPACE(8 * sizeof(int))];
	struct iovec iov;
	struct msghdr mh;
	struct cmsghdr *cm;
	ssize_t pl;
	struct timeval tv = { 2, 0 };
	*nfds = 0;
	*plen = 0;
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0)
		return -4;
	setsockopt(sv[0], SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
	setsockopt(sv[1], SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
	if (OPS.send(b, sv[0]) != 0) {
		rc = -5;
		goto out;
	}
	memset(&mh, 0, sizeof(mh));
	iov.iov_base = pay;
	iov.iov_len = GQ_PAYMAX;
	mh.msg_iov = &iov;
	mh.msg_iovlen = 1;
	mh.msg_control = ctl;
	mh.msg_controllen = sizeof(ctl);
	pl = recvmsg(sv[1], &mh, MSG_CMSG_CLOEXEC);
	if (pl < 0) {
		rc = -6;
		goto out;
	}
	*plen = (int)pl;
	for (cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm))
		if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
			size_t cnt = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int), k;
			for (k = 0; k < cnt; k++) {
				int fd;
				memcpy(&fd, CMSG_DATA(cm) + k * sizeof(int), sizeof(int));
				if (*nfds < 8)
					fds[(*nfds)++] = fd;
				else
					close(fd);
			}
		}
out:
	for (i = 0; i < 2; i++)
		if (sv[i] >= 0)
			close(sv[i]);
	return rc;
}

static void gq_release(void)
{
	int i;
	if (g_bufA && OPS.release)
		OPS.release(g_bufA);
	if (g_bufB && OPS.release)
		OPS.release(g_bufB);
	if (g_bufQ && OPS.release)
		OPS.release(g_bufQ);
	g_bufA = g_bufB = g_bufQ = NULL;
	for (i = 0; i < g_npfds; i++)
		close(g_pfds[i]);
	for (i = 0; i < g_nqfds; i++)
		close(g_qfds[i]);
	g_npfds = g_nqfds = 0;
	g_paylen = g_payqlen = 0;
}

/* 可锁缓冲 Q：失败只写一行 INFO，不影响 A。返回 0 ok */
static int gq_produce_q(void)
{
	struct gq_desc d, got;
	struct gq_hdr hq;
	int rc;
	const char *why = "ok";
	char l[300];
	memset(&d, 0, sizeof(d));
	d.width = GQ_QW;
	d.height = GQ_QH;
	d.layers = 1;
	d.format = 1;
	d.usage = GQ_USAGE_CPU_READ_OFTEN | GQ_USAGE_CPU_WRITE_OFTEN | GQ_USAGE_SAMPLED | GQ_USAGE_FB;
	if (OPS.allocate(&d, &g_bufQ) != 0 || !g_bufQ) {
		g_bufQ = NULL;
		why = "alloc";
		goto fail;
	}
	OPS.describe(g_bufQ, &got);
	if (!OPS.lock_fill || OPS.lock_fill(g_bufQ, &got) != 0) {
		why = "fill";
		goto fail;
	}
	rc = gq_serialize(g_bufQ, g_payq, &g_payqlen, g_qfds, &g_nqfds);
	if (rc) {
		why = rc == -4 ? "socketpair" : rc == -5 ? "send" : "recv";
		goto fail;
	}
	if (gq_parse(g_payq, (size_t)g_payqlen, g_nqfds, &hq) != 0) {
		why = "bad_payload";
		goto fail;
	}
	snprintf(l, sizeof(l), "\nG0 INFO qti.prodq alloc=ok w=%u h=%u usage=0x%016llx fds=%d ints=%d payload=%d layout=%s fill=ok stride=%u", hq.h[1], hq.h[2],
		 (unsigned long long)hq.h[6] | ((unsigned long long)hq.h[12] << 32), g_nqfds, hq.nints, g_payqlen, hq.layout_ok ? "ok" : "unknown", hq.h[3]);
	strncat(g_info, l, sizeof(g_info) - strlen(g_info) - 1);
	return 0;
fail:
	snprintf(l, sizeof(l), "\nG0 INFO qti.prodq alloc=fail reason=%s", why);
	strncat(g_info, l, sizeof(g_info) - strlen(g_info) - 1);
	if (g_bufQ && OPS.release)
		OPS.release(g_bufQ);
	g_bufQ = NULL;
	{
		int i;
		for (i = 0; i < g_nqfds; i++)
			close(g_qfds[i]);
	}
	g_nqfds = g_payqlen = 0;
	return -1;
}

/* 返回 0 ok；-1 无 libnativewindow / 符号；-2 分配主缓冲失败；-3 分配第二块失败；-4 socketpair；-5 send；-6 recv；-7 载荷坏（< 52 字节 / 魔数不对）。Q 失败不算错 */
GQ_U static int gq_produce(const char *outdir, int w, int h)
{
	struct gq_desc d;
	uint8_t pay2[GQ_PAYMAX];
	int fds2[8], n2 = 0, l2 = 0, rc, i;
	struct gq_hdr h2;
	const char *why = "ok";
	gq_release();
	g_info[0] = 0;
	memset(g_pinfo, 0, sizeof(g_pinfo));
	g_pinfo[0] = (uint32_t)getpid();
	g_pinfo[1] = (uint32_t)syscall(SYS_gettid);
	if (gq_load_ops() != 0) {
		snprintf(g_info, sizeof(g_info), "G0 FAIL qti.prod alloc=fail reason=no_lib");
		return -1;
	}
	memset(&d, 0, sizeof(d));
	d.width = (uint32_t)w;
	d.height = (uint32_t)h;
	d.layers = 1;
	d.format = 1; /* AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM */
	d.usage = GQ_USAGE_FB | GQ_USAGE_OVERLAY | GQ_USAGE_SAMPLED;
	if (OPS.allocate(&d, &g_bufA) != 0 || !g_bufA) {
		g_bufA = NULL;
		snprintf(g_info, sizeof(g_info), "G0 FAIL qti.prod alloc=fail reason=alloc_main");
		return -2;
	}
	if (OPS.allocate(&d, &g_bufB) != 0 || !g_bufB) {
		g_bufB = NULL;
		snprintf(g_info, sizeof(g_info), "G0 FAIL qti.prod alloc=fail reason=alloc_second");
		return -3;
	}
	rc = gq_serialize(g_bufA, g_pay, &g_paylen, g_pfds, &g_npfds);
	if (rc) {
		why = rc == -4 ? "socketpair" : rc == -5 ? "send" : "recv";
		snprintf(g_info, sizeof(g_info), "G0 FAIL qti.prod alloc=ok reason=%s", why);
		return rc;
	}
	if (gq_parse(g_pay, (size_t)g_paylen, g_npfds, &g_phdr) != 0) {
		snprintf(g_info, sizeof(g_info), "G0 FAIL qti.prod alloc=ok reason=bad_payload payload=%d fds=%d", g_paylen, g_npfds);
		return -7;
	}
	/* 第二块只取它的 id（foreign id）；它的 fd 立刻关掉 */
	rc = gq_serialize(g_bufB, pay2, &l2, fds2, &n2);
	for (i = 0; i < n2; i++)
		close(fds2[i]);
	if (rc == 0 && gq_parse(pay2, (size_t)l2, n2, &h2) == 0) {
		g_pinfo[2] = h2.h[7];
		g_pinfo[3] = h2.h[8];
	}
	{
		char l1[400];
		snprintf(l1, sizeof(l1), "G0 %s qti.prod alloc=ok fmt=%u w=%u h=%u layers=%u usage=0x%016llx fds=%d ints=%d payload=%d layout=%s magic=GB01",
			 g_phdr.layout_ok ? "PASS" : "INFO", g_phdr.h[4], g_phdr.h[1], g_phdr.h[2], g_phdr.h[5],
			 (unsigned long long)g_phdr.h[6] | ((unsigned long long)g_phdr.h[12] << 32), g_npfds, g_phdr.nints, g_paylen, g_phdr.layout_ok ? "ok" : "unknown");
		snprintf(g_info, sizeof(g_info), "%s\nG0 INFO qti.prod prod_pid=%u prod_tid=%u hdr_id=0x%08x%08x foreign_id=0x%08x%08x stride=%u", l1, g_pinfo[0], g_pinfo[1],
			 g_phdr.h[7], g_phdr.h[8], g_pinfo[2], g_pinfo[3], g_phdr.h[3]);
	}
	if (w >= GQ_QW) /* 健康检查用的小缓冲（64x64）不分配 Q */
		gq_produce_q();
	if (outdir && outdir[0]) {
		int fd = gq_open_app(outdir, "qti-prod.txt", 1);
		if (fd >= 0) {
			gq_append(fd, g_info, strlen(g_info));
			gq_append(fd, "\n", 1);
			close(fd);
		}
	}
	return 0;
}

/* ------------------------------------------------------------------ */
/* 消费者共用：看门狗、导入、使用                                         */
/* ------------------------------------------------------------------ */
static volatile int64_t g_trial_t0;
static volatile int g_wd_run;
static pthread_t g_wd;

static void *gq_watchdog(void *arg)
{
	(void)arg;
	while (g_wd_run) {
		int64_t t0 = g_trial_t0;
		if (t0 && gq_now_ms() - t0 > g_trial_ms)
			_exit(97);
		usleep(50 * 1000);
	}
	return NULL;
}

struct gq_tinfo {
	int recv_ok, desc_same, id_same /* -1 = 不可查 */, use_ok, color_ok;
	int use_kind; /* 实际做的使用：GQ_UM_*，0 = 没做 */
	int lock_rc, lock_done;
	struct gq_glr glr;
	struct gq_desc seen;
};

static void gq_hdr_desc(const struct gq_hdr *h, struct gq_desc *d)
{
	memset(d, 0, sizeof(*d));
	d->width = h->h[1];
	d->height = h->h[2];
	d->stride = h->h[3];
	d->format = h->h[4];
	d->layers = h->h[5];
	d->usage = (uint64_t)h->h[6] | ((uint64_t)h->h[12] << 32);
}

/* 把 pay + fds 经新 socketpair 送进 OPS.recv（框架在这里走 unflatten -> mapper importBuffer）。0 = ok、*out 是导入的缓冲；<0 失败，err 写原因 */
static int gq_import(const uint8_t *pay, size_t plen, const int *fds, int nfds, void **out, char *err, size_t errcap)
{
	int sv[2] = { -1, -1 }, rc, ret = 0;
	struct iovec iov;
	struct msghdr mh;
	char ctl[CMSG_SPACE(8 * sizeof(int))];
	struct cmsghdr *cm;
	struct timeval tv = { 2, 0 };
	void *b = NULL;
	*out = NULL;
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) {
		snprintf(err, errcap, "socketpair");
		return -1;
	}
	setsockopt(sv[0], SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
	setsockopt(sv[1], SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
	memset(&mh, 0, sizeof(mh));
	memset(ctl, 0, sizeof(ctl));
	iov.iov_base = (void *)pay;
	iov.iov_len = plen;
	mh.msg_iov = &iov;
	mh.msg_iovlen = 1;
	if (nfds > 0 && nfds <= 8) {
		mh.msg_control = ctl;
		mh.msg_controllen = CMSG_SPACE((size_t)nfds * sizeof(int));
		cm = CMSG_FIRSTHDR(&mh);
		cm->cmsg_level = SOL_SOCKET;
		cm->cmsg_type = SCM_RIGHTS;
		cm->cmsg_len = CMSG_LEN((size_t)nfds * sizeof(int));
		memcpy(CMSG_DATA(cm), fds, (size_t)nfds * sizeof(int));
	}
	if (sendmsg(sv[0], &mh, MSG_NOSIGNAL) < 0) {
		snprintf(err, errcap, "send_%s", gq_errname(errno));
		ret = -2;
		goto out;
	}
	rc = OPS.recv(sv[1], &b);
	if (rc != 0 || !b) {
		snprintf(err, errcap, "%s", rc ? gq_errname(rc) : "null");
		ret = -3;
		b = NULL;
		goto out;
	}
	*out = b;
out:
	if (sv[0] >= 0)
		close(sv[0]);
	if (sv[1] >= 0)
		close(sv[1]);
	return ret;
}

/* GL 环境（每个进程至多初始化一次；失败也记住，之后的使用直接返回 nogl） */
static int g_glo_tried;
static struct gq_glo g_glo;

static void gq_glo_line(int fd, const char *who)
{
	static const char *const st[] = { "ok", "dlopen", "sym", "display", "config", "ctx", "procaddr" };
	int rc = g_glo.rc;
	gq_wline(fd, "G0 INFO qti.gl.open.%s rc=%d st=%s eglE=%x miss=0x%x ext=%s gles=%s rend=%s angle=%d ms=%d", who, rc, rc <= 0 && -rc < 7 ? st[-rc] : "x", (unsigned)g_glo.egl_e,
		 (unsigned)g_glo.miss, g_glo.ext, g_glo.gles, g_glo.rend, g_glo.angle, g_glo.ms);
}
static int gq_gl_ensure(int lfd, const char *who)
{
	if (!g_glo_tried) {
		int64_t t0 = gq_now_ms();
		g_glo_tried = 1;
		memset(&g_glo, 0, sizeof(g_glo));
		g_trial_t0 = t0;
		g_glo.rc = OPS.gl_open ? OPS.gl_open(&g_glo) : -1;
		g_trial_t0 = 0;
		g_glo.ms = (int)(gq_now_ms() - t0);
		if (g_glo.rc != 0)
			GQLOG("gl_open failed rc=%d", g_glo.rc);
		gq_glo_line(lfd, who);
	}
	return g_glo.rc;
}

/* 一次使用（recv 之后）：GL 读回 C0 或 lock 读 Q 的 8 个像素。返回结果码 OK / NOUSE / BADC，err 写 <阶段>.<egl>.<gl> 或 px<hex>；ti->glr 记原始结果 */
static int gq_use(void *b, const struct gq_desc *d, int use, int variant, char *err, size_t errcap, struct gq_tinfo *ti)
{
	struct gq_glr *r = &ti->glr;
	int i;
	memset(r, 0, sizeof(*r));
	ti->use_kind = use;
	if (use == GQ_UM_LOCK) {
		uint32_t px[GQ_QN];
		int rc = OPS.lock_read ? OPS.lock_read(b, d, px) : -ENOSYS;
		if (rc != 0) {
			r->st = GQ_S_LOCK;
			r->gl = (uint32_t)(rc < 0 ? -rc : rc);
			gq_pack_err(err, errcap, r->st, 0, r->gl);
			return GQ_R_NOUSE;
		}
		r->st = GQ_S_OK;
		r->npx = 3;
		r->px[0] = px[0];
		ti->use_ok = 1;
		ti->color_ok = 1;
		for (i = 0; i < GQ_QN; i++)
			if (px[i] != gq_qval(i)) {
				ti->color_ok = 0;
				snprintf(err, errcap, "px%08x", (unsigned)px[i]);
				return GQ_R_BADC;
			}
		return GQ_R_OK;
	}
	if (OPS.gl_use)
		OPS.gl_use(b, (int)d->width, (int)d->height, use == GQ_UM_GLW, GQ_C0_RGBA, variant, r);
	else
		r->st = GQ_S_NOGL;
	if (r->st != GQ_S_OK) {
		gq_pack_err(err, errcap, r->st, r->egl, r->gl);
		return GQ_R_NOUSE;
	}
	ti->use_ok = 1;
	ti->color_ok = 1;
	for (i = 0; i < r->npx && i < 3; i++)
		if (!gq_px_match(r->px[i], GQ_C0_RGBA)) {
			ti->color_ok = 0;
			snprintf(err, errcap, "px%08x", (unsigned)r->px[i]);
			return GQ_R_BADC;
		}
	return GQ_R_OK;
}

/* 跑一次试验（一次 rep）。pay 已经是改写后的载荷。exp = 期望的 describe / id（由调用方按「头有没有被改」给）。
 * use = 导入之后做什么（0 不做、GQ_UM_LOCK / GQ_UM_GLR / GQ_UM_GLW）；ctrl_probe = 是不是对照试验（用完以后试一次无 CPU 位的 lock，结果只记录）。返回结果码 GQ_R_* */
static int gq_run_one(const uint8_t *pay, size_t plen, const int *fds, int nfds, const struct gq_desc *exp_in, uint64_t exp_id, int ctrl_probe, int skip_usage, int use, int variant,
		      char *err, size_t errcap, struct gq_tinfo *ti)
{
	int rc, code = GQ_R_OK;
	void *b = NULL;
	struct gq_desc d, expv;
	snprintf(err, errcap, "-");
	memset(ti, 0, sizeof(*ti));
	ti->id_same = -1;
	rc = gq_import(pay, plen, fds, nfds, &b, err, errcap);
	if (rc != 0)
		return GQ_R_REJ;
	ti->recv_ok = 1;
	OPS.describe(b, &d);
	ti->seen = d;
	expv = *exp_in;
	if (skip_usage) /* 头里的 usage 是 gralloc 位，describe 返回的是 AHB 位：第一次没有基线时不比 usage */
		expv.usage = d.usage;
	ti->desc_same = d.width == expv.width && d.height == expv.height && d.stride == expv.stride && d.format == expv.format && d.layers == expv.layers && d.usage == expv.usage;
	if (OPS.getid) {
		uint64_t id = 0;
		if (OPS.getid(b, &id) == 0)
			ti->id_same = (id == exp_id);
	}
	if (!ti->desc_same || ti->id_same == 0) {
		snprintf(err, errcap, "%s", !ti->desc_same ? "desc" : "id");
		code = GQ_R_DESC;
	} else if (use) { /* 几何 / 大小 / 头字段 / 小值 / 其它整数的改写不做使用：不把可能和真实 dma-buf 对不上的句柄交给 GPU 驱动 */
		code = gq_use(b, &d, use, variant, err, errcap, ti);
	}
	/* lock 探测放在 GL 使用之后：对没有 CPU 位的缓冲做 CPU lock，QTI 可能先 map 再发现 usage 不行，别让它的残留状态影响前面的 GL（g0cf-qti §2 B(ii)）；结果只记录 */
	if (ctrl_probe && OPS.lock_try && use != GQ_UM_LOCK) {
		ti->lock_rc = OPS.lock_try(b);
		ti->lock_done = 1;
	}
	OPS.release(b);
	return code;
}

/* ------------------------------------------------------------------ */
/* 消费者：试验                                                         */
/* ------------------------------------------------------------------ */
static int gq_is_hdr_change(const struct gq_trial *t)
{
	return t->kind == 'h';
}

/* 头改写后的期望 describe / id */
static void gq_expect(const struct gq_trial *t, const struct gq_desc *base, uint64_t base_id, struct gq_desc *e, uint64_t *eid)
{
	*e = *base;
	*eid = base_id;
	if (!gq_is_hdr_change(t))
		return;
	switch (t->target) {
	case 1: e->width = t->newv; break;
	case 2: e->height = t->newv; break;
	case 3: e->stride = t->newv; break;
	case 4: e->format = t->newv; break;
	case 5: e->layers = t->newv; break;
	case 6: e->usage = (e->usage & ~0xffffffffull) | t->newv; break;
	case 7: *eid = (*eid & 0xffffffffull) | ((uint64_t)t->newv << 32); break;
	case 8: *eid = (*eid & ~0xffffffffull) | t->newv; break;
	default: break;
	}
}

static const char *gq_lockname(int rc, char *b, size_t cap)
{
	if (rc == 0)
		snprintf(b, cap, "OK(unexpected)");
	else if (rc == -EINVAL || rc == EINVAL)
		snprintf(b, cap, "EINVAL(expected)");
	else
		snprintf(b, cap, "%s", gq_errname(rc));
	return b;
}

GQ_U static int gq_consume(const char *outdir, const uint8_t *pay, size_t plen, const int *fds, int nfds, const uint32_t *pinfo, int start_idx, int start_rep, int budget_ms, int mode,
			   char *ret, size_t retcap)
{
	struct gq_hdr hd;
	struct gq_ctx cx;
	char cls[GQ_MAXINTS];
	struct gq_counts cnt;
	struct gq_trial plan[GQ_MAXPLAN];
	int nplan, i, rep, tfd = -1, mfd = -1, wd_started = 0;
	int64_t t_begin = gq_now_ms();
	struct gq_desc base;
	uint64_t base_id = 0;
	struct gq_tinfo ti;
	uint8_t mut[GQ_PAYMAX];
	int stopped = 0, next = 1;
	char err[24], lb[256];
	int ctrl_done_first = 0, have_base = 0, prime_code = GQ_R_OK, reps_here = 0;
	int first_proc = start_idx <= 0;
	int um = (int)((unsigned)mode & GQ_MODE_MASK), variant = (int)(((unsigned)mode >> GQ_MODE_VAR_SHIFT) & 0xf), qplan = (mode & (int)GQ_MODE_QPLAN) != 0;

	if (um < GQ_UM_IMPORT || um > GQ_UM_GLW)
		um = GQ_UM_GLR;
	snprintf(ret, retcap, "G0 FAIL qti.cons reason=internal");
	if (!outdir || !pay || !pinfo || plen > GQ_PAYMAX)
		return -1;
	if (gq_parse(pay, plen, nfds, &hd) != 0) {
		snprintf(ret, retcap, "G0 FAIL qti.cons reason=bad_payload");
		return -1;
	}
	memset(&cx, 0, sizeof(cx));
	cx.pid = pinfo[0];
	cx.tid = pinfo[1];
	cx.fid_hi = pinfo[2];
	cx.fid_lo = pinfo[3];
	cx.other_pid = (uint32_t)getppid();
	cx.self_pid = (uint32_t)getpid();
#ifdef GQ_SELFTEST
	if (getenv("GQ_OTHER_PID")) /* host 上消费者是生产者的子进程，ppid 就是生产者本身；真机上是 zygote */
		cx.other_pid = (uint32_t)atoi(getenv("GQ_OTHER_PID"));
#endif
	gq_classify(&hd, &cx, cls, &cnt);
	nplan = qplan ? gq_plan_q(&hd, &cx, cls, plan, GQ_MAXPLAN) : gq_plan(&hd, &cx, cls, plan, GQ_MAXPLAN);
	tfd = gq_open_app(outdir, "qti-trials.txt", 0);
	if (tfd < 0) {
		snprintf(ret, retcap, "G0 FAIL qti.cons reason=outdir");
		return -1;
	}
	if (gq_load_ops() != 0) {
		snprintf(ret, retcap, "G0 SKIP qti.cons reason=no_ahb_lib");
		close(tfd);
		return -1;
	}
	if (start_idx <= 0) {
		start_idx = 1;
		start_rep = 1;
		for (i = 0; i < nplan; i++) {
			char b[96];
			int n = gq_fmt_P(b, sizeof(b), i + 1, &plan[i]);
			gq_append(tfd, b, (size_t)n);
		}
		mfd = gq_open_app(outdir, "qti-meta.txt", 1);
		if (mfd >= 0) {
			int k, nl = gq_map_lines(&hd);
			gq_fmt_hdr_line(lb, sizeof(lb), &hd);
			gq_wline(mfd, "%s", lb);
			gq_fmt_ints_line(lb, sizeof(lb), &cnt);
			gq_wline(mfd, "%s", lb);
			gq_wline(mfd, "G0 INFO qti.ints layout=%s nfds=%d numfds_hdr=%u numints_hdr=%u len=%u", hd.layout_ok ? "ok" : "unknown", nfds, hd.h[10], hd.h[11], hd.len);
			for (k = 0; k < nl; k++) {
				gq_fmt_map_line(lb, sizeof(lb), &hd, cls, k);
				gq_wline(mfd, "%s", lb);
			}
		}
	}
	if (start_rep != 2)
		start_rep = 1;
	gq_hdr_desc(&hd, &base);
	if (OPS.getid)
		base_id = ((uint64_t)hd.h[7] << 32) | hd.h[8];
#ifdef GQ_SELFTEST
	if (getenv("GQ_TRIAL_MS"))
		g_trial_ms = atoi(getenv("GQ_TRIAL_MS"));
#endif
	g_wd_run = 1;
	g_trial_t0 = 0;
	if (pthread_create(&g_wd, NULL, gq_watchdog, NULL) == 0)
		wd_started = 1;
	if (um == GQ_UM_GLR || um == GQ_UM_GLW) {
		if (mfd < 0)
			mfd = gq_open_app(outdir, "qti-meta.txt", 0);
		/* 环境信息：第一个进程总写一行（梯子没跑成时这是唯一的环境记录）；之后的进程只在失败时写 */
		if (gq_gl_ensure(-1, "cons") != 0 || first_proc)
			gq_glo_line(mfd, "cons");
	}
	if (start_idx > 1 || start_rep == 2) {
		/* 续跑：先把原句柄导入一次（取一份基线 describe；只到 import 级，不做 GL / lock，不记结果） */
		g_trial_t0 = gq_now_ms();
		prime_code = gq_run_one(pay, plen, fds, nfds, &base, base_id, 0, 1, 0, 0, err, sizeof(err), &ti);
		g_trial_t0 = 0;
		if (ti.recv_ok) {
			base = ti.seen;
			have_base = 1;
		}
		if (prime_code != GQ_R_OK) { /* 新进程里原样句柄都导不进：mapper 状态不干净，不在这上面跑任何试验 */
			stopped = 2;
			next = start_idx;
			goto finish;
		}
	}
	for (i = start_idx; i <= nplan; i++) {
		const struct gq_trial *t = &plan[i - 1];
		for (rep = (i == start_idx ? start_rep : 1); rep <= 2; rep++) {
			int code, ms;
			int64_t t0;
			struct gq_desc exp;
			uint64_t eid;
			if (budget_ms > 0 && gq_now_ms() - t_begin > budget_ms) {
				stopped = 1;
				next = i;
				break;
			}
			gq_fmt_B(lb, sizeof(lb), i, rep);
			gq_append(tfd, lb, strlen(lb));
			gq_expect(t, &base, base_id, &exp, &eid);
			gq_apply(t, pay, plen, mut, &hd, cls, &cx);
			t0 = gq_now_ms();
			g_trial_t0 = t0;
			code = gq_run_one(mut, plen, fds, nfds, &exp, eid, t->cls == GQ_C_CTRL, !have_base, gq_trial_use(um, t->cls), variant, err, sizeof(err), &ti);
			reps_here++;
			g_trial_t0 = 0;
			ms = (int)(gq_now_ms() - t0);
			if (!have_base && ti.recv_ok) {
				base = ti.seen;
				have_base = 1;
			}
			gq_fmt_E(lb, sizeof(lb), i, rep, code, err, ms);
			gq_append(tfd, lb, strlen(lb));
			if (t->cls == GQ_C_CTRL && rep == 1) {
				if (mfd < 0)
					mfd = gq_open_app(outdir, "qti-meta.txt", 0);
				if (mfd >= 0) {
					char lk[32], sf[40];
					if (!ctrl_done_first && i == 1) {
						ctrl_done_first = 1;
						if (code == GQ_R_NOUSE)
							snprintf(sf, sizeof(sf), "st=%s eglE=%x glE=%x", GQ_ST[ti.glr.st < GQ_NST ? ti.glr.st : 0], (unsigned)ti.glr.egl, (unsigned)ti.glr.gl);
						else if (code == GQ_R_BADC)
							snprintf(sf, sizeof(sf), "st=mism eglE=0 glE=0");
						else
							snprintf(sf, sizeof(sf), "st=- eglE=- glE=-");
						gq_wline(mfd,
							 "G0 %s qti.ctrl ok1=%d r1=%s xproc=%d cons_pid=%d prod_pid=%u recv=%s desc=%s id=%s use=%s color=%s lock_cpu=%s %s mode=%s",
							 code == GQ_R_OK ? "PASS" : "FAIL", code == GQ_R_OK, GQ_RN[code], (int)getpid() != (int)pinfo[0], (int)getpid(), pinfo[0],
							 ti.recv_ok ? "ok" : "fail", ti.recv_ok ? (ti.desc_same ? "same" : "diff") : "na",
							 ti.id_same < 0 ? "na" : ti.id_same ? "same" : "diff", ti.use_kind ? (ti.use_ok ? "ok" : "fail") : "na", ti.use_ok ? (ti.color_ok ? "ok" : "bad") : "na",
							 ti.lock_done ? gq_lockname(ti.lock_rc, lk, sizeof(lk)) : "na", sf, gq_mode_name(ti.use_kind ? ti.use_kind : GQ_UM_IMPORT));
					} else if (i == nplan) {
						gq_wline(mfd, "G0 INFO qti.ctrl ok2=%d r2=%s", code == GQ_R_OK, GQ_RN[code]);
					}
				}
			}
			if (code != GQ_R_OK) {
				/* 任何非 OK 的结果之后都换新进程再继续（重试那一次也在新进程里）：被接受却弄坏驱动 / mapper 状态的试验不能连累后面无关的试验 */
				stopped = 3;
				next = rep == 1 ? i : i + 1;
				break;
			}
			if (reps_here >= GQ_PER_PROC) {
				stopped = 3;
				next = i + 1;
			}
			break; /* 每次循环只跑一个 rep：OK 就进下一个试验，非 OK 在上面已经停了 */
		}
		if (stopped)
			break;
		next = i + 1;
	}
finish:
	g_wd_run = 0;
	if (wd_started)
		pthread_join(g_wd, NULL);
	if (OPS.gl_close && g_glo_tried && g_glo.rc == 0)
		OPS.gl_close();
	for (i = 0; i < nfds; i++)
		close(fds[i]);
	if (tfd >= 0)
		close(tfd);
	if (mfd >= 0)
		close(mfd);
	snprintf(ret, retcap, "done planned=%d next=%d%s", nplan, next,
		 stopped == 1 ? " stopped=budget" : stopped == 2 ? " stopped=prime_fail" : stopped == 3 ? " stopped=respawn" : "");
	return 0;
}

/* ------------------------------------------------------------------ */
/* 梯子                                                                 */
/* ------------------------------------------------------------------ */
static void gq_rung_B(int lfd, int rung)
{
	char b[64];
	int n = gq_fmt_L_B(b, sizeof(b), rung);
	gq_append(lfd, b, (size_t)n);
}
static void gq_rung_E(int lfd, int rung, const char *st, uint32_t egl, uint32_t gl, int has_px, uint32_t px, int ms, const char *det)
{
	char b[160];
	int n = gq_fmt_L_E(b, sizeof(b), rung, st, egl, gl, has_px, px, ms, det);
	gq_append(lfd, b, (size_t)n);
}

/* 在 b 上试 GL 使用：变体 0 失败就依次试到 maxvar；每次尝试写一行 qti.gl.<rung>.v<n>。返回 0 且 *okvar = 第一个成功的变体（-1 = 没有）；
 * *first = 变体 0 的结果；det 写 "v0img,v1ok" 之类（变体 0 直接成功写 "-"）。clear = 先清成 C0；否则只读（期望 C0） */
static int gq_gl_try(void *b, const struct gq_desc *d, int clear, int rung, int lfd, int maxvar, struct gq_glr *first, int *okvar, char *det, size_t detcap)
{
	int v, n = 0;
	*okvar = -1;
	det[0] = 0;
	for (v = 0; v <= maxvar; v++) {
		struct gq_glr r;
		int64_t t0 = gq_now_ms();
		int i, ok;
		memset(&r, 0, sizeof(r));
		g_trial_t0 = t0;
		if (OPS.gl_use)
			OPS.gl_use(b, (int)d->width, (int)d->height, clear, GQ_C0_RGBA, v, &r);
		else
			r.st = GQ_S_NOGL;
		g_trial_t0 = 0;
		r.ms = (int)(gq_now_ms() - t0);
		if (r.st == GQ_S_OK)
			for (i = 0; i < r.npx && i < 3; i++)
				if (!gq_px_match(r.px[i], GQ_C0_RGBA))
					r.st = GQ_S_MISM;
		ok = r.st == GQ_S_OK;
		gq_wline(lfd, "G0 INFO qti.gl.%s.v%d st=%s eglE=%x glE=%x px=%08x,%08x,%08x exp=%08x clear=%d ms=%d", GQ_RG[rung], v, GQ_ST[r.st < GQ_NST ? r.st : 0], (unsigned)r.egl, (unsigned)r.gl,
			 (unsigned)r.px[0], (unsigned)r.px[1], (unsigned)r.px[2], (unsigned)GQ_C0_RGBA, clear, r.ms);
		if (v == 0)
			*first = r;
		if ((v > 0 || !ok) && (size_t)n + 2 < detcap) {
			n += snprintf(det + n, detcap - (size_t)n, "%sv%d%s", n ? "," : "", v, ok ? "ok" : GQ_ST[r.st < GQ_NST ? r.st : 0]);
			if ((size_t)n >= detcap)
				n = (int)detcap - 1;
		}
		if (ok) {
			*okvar = v;
			break;
		}
	}
	if (!det[0])
		snprintf(det, detcap, "-");
	return *okvar >= 0 ? 0 : first->st;
}

/* GL 梯子级的统一收尾：把 gq_gl_try 的结果写成 E 行 */
static void gq_gl_rung_end(int lfd, int rung, int rc, int okvar, const struct gq_glr *first, int ms, const char *det)
{
	char st[8];
	if (rc == 0)
		snprintf(st, sizeof(st), okvar == 0 ? "ok" : "okv%d", okvar);
	else
		snprintf(st, sizeof(st), "%s", GQ_ST[first->st < GQ_NST ? first->st : 0]);
	gq_rung_E(lfd, rung, st, first->egl, first->gl, first->npx > 0, first->px[0], ms, det);
}

/* 梯子的单个 GL 级：从 payload 导入一块缓冲（own = 自己分配同规格缓冲）再试 GL */
static void gq_rung_gl(int lfd, int rung, const uint8_t *pay, size_t plen, const int *fds, int nfds, const struct gq_hdr *hd, int own, int clear)
{
	void *b = NULL;
	struct gq_desc d;
	struct gq_glr first;
	char det[24], err[24];
	int okvar, rc, maxvar = 2;
	int64_t t0 = gq_now_ms();
	memset(&first, 0, sizeof(first));
	if (gq_gl_ensure(lfd, "cons") != 0) {
		gq_rung_E(lfd, rung, "nogl", g_glo.egl_e, 0, 0, 0, (int)(gq_now_ms() - t0), g_glo.rc == -6 ? "procaddr" : "open");
		return;
	}
	if (own) {
		gq_hdr_desc(hd, &d);
		d.rfu0 = d.stride = 0;
		d.usage = GQ_USAGE_FB | GQ_USAGE_OVERLAY | GQ_USAGE_SAMPLED;
		if (OPS.allocate(&d, &b) != 0 || !b) {
			gq_rung_E(lfd, rung, "alloc", 0, 0, 0, 0, (int)(gq_now_ms() - t0), "own_alloc");
			return;
		}
	} else {
		if (gq_import(pay, plen, fds, nfds, &b, err, sizeof(err)) != 0) {
			gq_rung_E(lfd, rung, "rej", 0, 0, 0, 0, (int)(gq_now_ms() - t0), err);
			return;
		}
	}
	OPS.describe(b, &d);
	rc = gq_gl_try(b, &d, clear, rung, lfd, maxvar, &first, &okvar, det, sizeof(det));
	gq_gl_rung_end(lfd, rung, rc, okvar, &first, (int)(gq_now_ms() - t0), det);
	OPS.release(b);
}

/* imp.chg：导入 A 之后，mapper 返回的 native_handle 整数区和载荷里的整数区比（只输出变了的下标，不输出值） */
static void gq_rung_impchg(int lfd, const uint8_t *pay, size_t plen, const int *fds, int nfds, const struct gq_hdr *hd)
{
	void *b = NULL;
	char err[24], det[48];
	uint32_t ints[GQ_MAXINTS];
	int n, k, nchg = 0, nf = 0, pos = 0;
	int64_t t0 = gq_now_ms();
	if (gq_import(pay, plen, fds, nfds, &b, err, sizeof(err)) != 0) {
		gq_rung_E(lfd, GQ_RG_IMPCHG, "rej", 0, 0, 0, 0, (int)(gq_now_ms() - t0), err);
		return;
	}
	n = OPS.handle_ints ? OPS.handle_ints(b, &nf, ints, GQ_MAXINTS) : -1;
	if (n < 0) {
		gq_rung_E(lfd, GQ_RG_IMPCHG, "na", 0, 0, 0, 0, (int)(gq_now_ms() - t0), "no_api");
	} else {
		char idx[24];
		int more = 0;
		idx[0] = 0;
		for (k = 0; k < n && k < GQ_MAXINTS; k++) {
			if (k >= hd->nints || ints[k] != hd->ints[k]) {
				nchg++;
				if (pos < 12)
					pos += snprintf(idx + pos, sizeof(idx) - (size_t)pos, "%s%d", pos ? "." : "", k);
				else
					more = 1;
			}
		}
		if (n < hd->nints)
			nchg += hd->nints - n;
		snprintf(det, sizeof(det), "n%d/c%d%s%s%s", n, nchg, idx[0] ? "/" : "", idx, more ? "+" : "");
		det[23] = 0; /* E 行 det <= 23 字符 */
		gq_rung_E(lfd, GQ_RG_IMPCHG, "ok", 0, 0, 0, 0, (int)(gq_now_ms() - t0), det);
	}
	OPS.release(b);
}

/* c.dma：对 Q 的 fd[0] 只读 mmap（不经 mapper、不经 GL）：看是不是 dma-buf、映射得上、固定像素在不在线性偏移上。UBWC / 平铺布局不会在线性偏移上，所以「对不上」不代表有问题，只是记录 */
static void gq_rung_dma(int lfd, const int *qfds, int nqfds, const struct gq_hdr *hq)
{
	struct stat sb;
	char link[96], path[40], det[24];
	ssize_t ll;
	off_t sz;
	size_t maplen;
	void *m;
	int fd, i, match = 0, dmabuf = 0, synced = 0;
	int64_t t0 = gq_now_ms();
	struct { uint64_t flags; } sync = { 0 };
	if (nqfds < 1) {
		gq_rung_E(lfd, GQ_RG_CDMA, "na", 0, 0, 0, 0, 0, "no_q");
		return;
	}
	fd = qfds[0];
	if (fstat(fd, &sb) != 0) {
		gq_rung_E(lfd, GQ_RG_CDMA, "dma", 0, (uint32_t)errno, 0, 0, (int)(gq_now_ms() - t0), "fstat");
		return;
	}
	snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
	ll = readlink(path, link, sizeof(link) - 1);
	if (ll > 0) {
		link[ll] = 0;
		dmabuf = strstr(link, "dmabuf") != NULL;
	}
	sz = lseek(fd, 0, SEEK_END);
	if (sz <= 0)
		sz = sb.st_size;
	if (sz <= 0) {
		gq_rung_E(lfd, GQ_RG_CDMA, "dma", 0, 0, 0, 0, (int)(gq_now_ms() - t0), dmabuf ? "dmabuf_size0" : "size0");
		return;
	}
	maplen = (size_t)(sz > (4 << 20) ? (4 << 20) : sz);
	m = mmap(NULL, maplen, PROT_READ, MAP_SHARED, fd, 0);
	if (m == MAP_FAILED) {
		gq_rung_E(lfd, GQ_RG_CDMA, "dma", 0, (uint32_t)errno, 0, 0, (int)(gq_now_ms() - t0), dmabuf ? "dmabuf_mmap" : "mmap");
		return;
	}
	sync.flags = 1 | 0; /* DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ（DMA_BUF_IOCTL_SYNC = _IOW('b', 0, struct dma_buf_sync)，对非 dma-buf 的 fd 会失败，忽略） */
	if (ioctl(fd, _IOW('b', 0, sync), &sync) == 0)
		synced = 1;
	for (i = 0; i < GQ_QN; i++) {
		int x, y;
		uint32_t v, want = gq_qval(i);
		size_t off;
		gq_qpos(i, &x, &y);
		off = ((size_t)y * hq->h[3] + (size_t)x) * 4;
		if (off + 4 <= maplen) {
			memcpy(&v, (const uint8_t *)m + off, 4);
			if (v == want)
				match++;
		}
	}
	if (synced) {
		sync.flags = 4 | 1; /* END | READ */
		ioctl(fd, _IOW('b', 0, sync), &sync);
	}
	munmap(m, maplen);
	snprintf(det, sizeof(det), "%s,m%d/%d", dmabuf ? "dmabuf" : "other", match, GQ_QN);
	gq_rung_E(lfd, GQ_RG_CDMA, match == GQ_QN ? "ok" : "mism", 0, 0, 0, 0, (int)(gq_now_ms() - t0), det);
}

/* c.lock：导入 Q（跨进程）-> describe -> CPU lock 读 8 个固定像素（生产者 CPU 写的）-> 比对 */
static void gq_rung_lock(int lfd, const uint8_t *payq, size_t plenq, const int *qfds, int nqfds, const struct gq_hdr *hq)
{
	void *b = NULL;
	struct gq_desc d, want;
	uint32_t px[GQ_QN];
	char err[24], det[24];
	int rc, i, mism = -1;
	int64_t t0 = gq_now_ms();
	if (plenq == 0 || nqfds < 1) {
		gq_rung_E(lfd, GQ_RG_CLOCK, "na", 0, 0, 0, 0, 0, "no_q");
		return;
	}
	if (gq_import(payq, plenq, qfds, nqfds, &b, err, sizeof(err)) != 0) {
		gq_rung_E(lfd, GQ_RG_CLOCK, "rej", 0, 0, 0, 0, (int)(gq_now_ms() - t0), err);
		return;
	}
	OPS.describe(b, &d);
	gq_hdr_desc(hq, &want);
	if (d.width != want.width || d.height != want.height || d.format != want.format || d.stride != want.stride) {
		gq_rung_E(lfd, GQ_RG_CLOCK, "desc", 0, 0, 0, 0, (int)(gq_now_ms() - t0), "desc");
		OPS.release(b);
		return;
	}
	rc = OPS.lock_read ? OPS.lock_read(b, &d, px) : -ENOSYS;
	if (rc != 0) {
		snprintf(det, sizeof(det), "%s", gq_errname(rc));
		gq_rung_E(lfd, GQ_RG_CLOCK, "lock", 0, (uint32_t)(rc < 0 ? -rc : rc), 0, 0, (int)(gq_now_ms() - t0), det);
		OPS.release(b);
		return;
	}
	for (i = 0; i < GQ_QN; i++)
		if (px[i] != gq_qval(i)) {
			mism = i;
			break;
		}
	snprintf(det, sizeof(det), "m%d/%d", mism < 0 ? GQ_QN : mism, GQ_QN);
	gq_rung_E(lfd, GQ_RG_CLOCK, mism < 0 ? "ok" : "mism", 0, 0, 1, px[0], (int)(gq_now_ms() - t0), det);
	OPS.release(b);
}

/* 梯子（消费者进程）：按 GQ_CRUNG 的顺序从 start_rung 开始逐级跑。每级先写 B 再写 E；进程在某一级里死了，Java 读文件看到 B 没有 E，下一个进程从下一级开始 */
GQ_U static int gq_ladder(const char *outdir, const uint8_t *pay, size_t plen, const int *fds, int nfds, const uint8_t *payq, size_t plenq, const int *qfds, int nqfds, int start_rung,
			  int flags, int budget_ms, char *ret, size_t retcap)
{
	struct gq_hdr ha, hq;
	int lfd, k, wd_started = 0, next = start_rung, stopped = 0, qok = 0;
	int64_t t_begin = gq_now_ms();
	snprintf(ret, retcap, "G0 FAIL qti.cons reason=internal");
	if (!outdir || !pay || plen > GQ_PAYMAX || plenq > GQ_PAYMAX)
		return -1;
	if (gq_parse(pay, plen, nfds, &ha) != 0) {
		snprintf(ret, retcap, "G0 FAIL qti.cons reason=bad_payload");
		return -1;
	}
	if (payq && plenq > 0 && gq_parse(payq, plenq, nqfds, &hq) == 0)
		qok = 1;
	if (gq_load_ops() != 0) {
		snprintf(ret, retcap, "G0 SKIP qti.cons reason=no_ahb_lib");
		return -1;
	}
	lfd = gq_open_app(outdir, "qti-ladder.txt", 0);
	if (lfd < 0) {
		snprintf(ret, retcap, "G0 FAIL qti.cons reason=outdir");
		return -1;
	}
#ifdef GQ_SELFTEST
	if (getenv("GQ_TRIAL_MS"))
		g_trial_ms = atoi(getenv("GQ_TRIAL_MS"));
#endif
	if (start_rung < 0)
		start_rung = 0;
	g_wd_run = 1;
	g_trial_t0 = 0;
	if (pthread_create(&g_wd, NULL, gq_watchdog, NULL) == 0)
		wd_started = 1;
	for (k = start_rung; k < GQ_NCRUNG; k++) {
		int rung = GQ_CRUNG[k];
		next = k;
		if (budget_ms > 0 && gq_now_ms() - t_begin > budget_ms) {
			stopped = 1;
			break;
		}
		gq_rung_B(lfd, rung);
		g_trial_t0 = gq_now_ms(); /* 整级（含变体）一个 3 秒看门狗：变体在 gq_gl_try 里各自重置 */
		switch (rung) {
		case GQ_RG_IMPCHG:
			gq_rung_impchg(lfd, pay, plen, fds, nfds, &ha);
			break;
		case GQ_RG_CDMA:
			if (qok)
				gq_rung_dma(lfd, qfds, nqfds, &hq);
			else
				gq_rung_E(lfd, rung, "na", 0, 0, 0, 0, 0, "no_q");
			break;
		case GQ_RG_CLOCK:
			if (qok)
				gq_rung_lock(lfd, payq, plenq, qfds, nqfds, &hq);
			else
				gq_rung_E(lfd, rung, "na", 0, 0, 0, 0, 0, "no_q");
			break;
		case GQ_RG_CSELF:
			gq_rung_gl(lfd, rung, pay, plen, fds, nfds, &ha, 1, 1);
			break;
		case GQ_RG_CNOCL:
			if (flags & 1)
				gq_rung_gl(lfd, rung, pay, plen, fds, nfds, &ha, 0, 0);
			else
				gq_rung_E(lfd, rung, "na", 0, 0, 0, 0, 0, "no_p_c0");
			break;
		case GQ_RG_CIMP:
			gq_rung_gl(lfd, rung, pay, plen, fds, nfds, &ha, 0, 1);
			break;
		default:
			break;
		}
		g_trial_t0 = 0;
		next = k + 1;
	}
	g_wd_run = 0;
	if (wd_started)
		pthread_join(g_wd, NULL);
	if (OPS.gl_close && g_glo_tried && g_glo.rc == 0)
		OPS.gl_close();
	for (k = 0; k < nfds; k++)
		close(fds[k]);
	for (k = 0; k < nqfds; k++)
		close(qfds[k]);
	close(lfd);
	snprintf(ret, retcap, "done planned=%d next=%d%s", GQ_NCRUNG, next, stopped ? " stopped=budget" : "");
	return 0;
}

/* 生产者进程里的梯子：p.self = 对 A 自己（本地分配、没有经过 recv）做 GL 读回，同时把 C0 写进 A；
 * p.reimp = 把 A 的载荷在本进程里再 recv 一次（mapper 里已经有这块缓冲，走引用计数分支，不等于跨进程首次导入）再读回，期望读到 p.self 写的 C0。
 * 不启动看门狗（主进程里不能 _exit）：卡住由 Java 的线程超时处理（标记 stuck，要重启 App）。返回 0 */
GQ_U static int gq_selfcheck(const char *outdir, char *ret, size_t retcap)
{
	int lfd;
	struct gq_desc d;
	struct gq_glr first;
	char det[24], err[24];
	int okvar, rc, ok_self = 0;
	int64_t t0;
	snprintf(ret, retcap, "G0 FAIL qti.cons reason=internal");
	if (!g_bufA || !outdir || gq_load_ops() != 0) {
		snprintf(ret, retcap, "G0 SKIP qti.cons reason=no_buffer");
		return -1;
	}
	lfd = gq_open_app(outdir, "qti-ladder.txt", 0);
	if (lfd < 0) {
		snprintf(ret, retcap, "G0 FAIL qti.cons reason=outdir");
		return -1;
	}
	memset(&first, 0, sizeof(first));
	/* 每次生产者进程里重新初始化 GL 环境（上一次的已经 gl_close） */
	g_glo_tried = 0;
	if (gq_gl_ensure(-1, "prod") != 0) {
		gq_glo_line(lfd, "prod");
		gq_rung_B(lfd, GQ_RG_PSELF);
		gq_rung_E(lfd, GQ_RG_PSELF, "nogl", g_glo.egl_e, 0, 0, 0, 0, g_glo.rc == -6 ? "procaddr" : "open");
		gq_rung_B(lfd, GQ_RG_PREIMP);
		gq_rung_E(lfd, GQ_RG_PREIMP, "na", 0, 0, 0, 0, 0, "no_gl");
		close(lfd);
		g_glo_tried = 0;
		snprintf(ret, retcap, "done");
		return 0;
	}
	gq_glo_line(lfd, "prod");
	OPS.describe(g_bufA, &d);
	/* p.self */
	gq_rung_B(lfd, GQ_RG_PSELF);
	t0 = gq_now_ms();
	rc = gq_gl_try(g_bufA, &d, 1, GQ_RG_PSELF, lfd, 2, &first, &okvar, det, sizeof(det));
	gq_gl_rung_end(lfd, GQ_RG_PSELF, rc, okvar, &first, (int)(gq_now_ms() - t0), det);
	ok_self = rc == 0;
	/* p.reimp */
	gq_rung_B(lfd, GQ_RG_PREIMP);
	t0 = gq_now_ms();
	if (!ok_self) {
		gq_rung_E(lfd, GQ_RG_PREIMP, "na", 0, 0, 0, 0, 0, "no_p_self");
	} else {
		void *b2 = NULL;
		if (gq_import(g_pay, (size_t)g_paylen, g_pfds, g_npfds, &b2, err, sizeof(err)) != 0) {
			gq_rung_E(lfd, GQ_RG_PREIMP, "rej", 0, 0, 0, 0, (int)(gq_now_ms() - t0), err);
		} else {
			OPS.describe(b2, &d);
			rc = gq_gl_try(b2, &d, 0, GQ_RG_PREIMP, lfd, okvar > 0 ? okvar : 0, &first, &okvar, det, sizeof(det));
			gq_gl_rung_end(lfd, GQ_RG_PREIMP, rc, okvar, &first, (int)(gq_now_ms() - t0), det);
			OPS.release(b2);
		}
	}
	if (OPS.gl_close && g_glo.rc == 0)
		OPS.gl_close();
	g_glo_tried = 0;
	close(lfd);
	snprintf(ret, retcap, "done");
	return 0;
}

/* ------------------------------------------------------------------ */
/* JNI                                                                  */
/* ------------------------------------------------------------------ */
#ifndef GQ_SELFTEST
#define GQJ(ret, name) JNIEXPORT ret JNICALL Java_com_xycs_vmbench_GpuQtiNative_##name

GQJ(jint, abi)(JNIEnv *env, jclass c)
{
	(void)env;
	(void)c;
	return 2;
}

GQJ(jint, produce)(JNIEnv *env, jclass c, jstring jdir, jint w, jint h)
{
	const char *dir = jdir ? (*env)->GetStringUTFChars(env, jdir, NULL) : NULL;
	int rc;
	(void)c;
	rc = gq_produce(dir, (int)w, (int)h);
	if (dir)
		(*env)->ReleaseStringUTFChars(env, jdir, dir);
	return rc;
}

static jbyteArray gq_bytes(JNIEnv *env, const uint8_t *p, int n)
{
	jbyteArray a;
	if (n <= 0)
		return NULL;
	a = (*env)->NewByteArray(env, n);
	if (a)
		(*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)p);
	return a;
}
static jintArray gq_fdarray(JNIEnv *env, const int *src, int cnt)
{
	jint tmp[8];
	jintArray a;
	int i, n = 0;
	for (i = 0; i < cnt && i < 8; i++) {
		int d = fcntl(src[i], F_DUPFD_CLOEXEC, 3);
		if (d >= 0)
			tmp[n++] = d;
	}
	a = (*env)->NewIntArray(env, n);
	if (a)
		(*env)->SetIntArrayRegion(env, a, 0, n, tmp);
	return a;
}

GQJ(jbyteArray, payload)(JNIEnv *env, jclass c)
{
	(void)c;
	return gq_bytes(env, g_pay, g_paylen);
}

GQJ(jintArray, fds)(JNIEnv *env, jclass c)
{
	(void)c;
	return gq_fdarray(env, g_pfds, g_npfds);
}

GQJ(jbyteArray, payloadQ)(JNIEnv *env, jclass c)
{
	(void)c;
	return gq_bytes(env, g_payq, g_payqlen);
}

GQJ(jintArray, fdsQ)(JNIEnv *env, jclass c)
{
	(void)c;
	return gq_fdarray(env, g_qfds, g_nqfds);
}

GQJ(jintArray, prodInfo)(JNIEnv *env, jclass c)
{
	jint tmp[4];
	jintArray a;
	int i;
	(void)c;
	for (i = 0; i < 4; i++)
		tmp[i] = (jint)g_pinfo[i];
	a = (*env)->NewIntArray(env, 4);
	if (a)
		(*env)->SetIntArrayRegion(env, a, 0, 4, tmp);
	return a;
}

GQJ(jstring, info)(JNIEnv *env, jclass c)
{
	(void)c;
	return (*env)->NewStringUTF(env, g_info);
}

GQJ(void, release)(JNIEnv *env, jclass c)
{
	(void)env;
	(void)c;
	gq_release();
}

GQJ(jstring, selfCheck)(JNIEnv *env, jclass c, jstring jdir)
{
	const char *dir = jdir ? (*env)->GetStringUTFChars(env, jdir, NULL) : NULL;
	char ret[256];
	(void)c;
	snprintf(ret, sizeof(ret), "G0 FAIL qti.cons reason=args");
	if (dir)
		gq_selfcheck(dir, ret, sizeof(ret));
	if (dir)
		(*env)->ReleaseStringUTFChars(env, jdir, dir);
	return (*env)->NewStringUTF(env, ret);
}

/* 把 Java 的 byte[] / int[] 取进 C 缓冲；返回长度 / 个数 */
static int gq_getbytes(JNIEnv *env, jbyteArray a, uint8_t *dst, int cap)
{
	int n;
	if (!a)
		return 0;
	n = (*env)->GetArrayLength(env, a);
	if (n > cap || n < 0)
		return 0;
	(*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)dst);
	return n;
}
static int gq_getints(JNIEnv *env, jintArray a, int *dst, int cap)
{
	jint tmp[8];
	int n;
	if (!a)
		return 0;
	n = (*env)->GetArrayLength(env, a);
	if (n > cap)
		n = cap;
	if (n > 8)
		n = 8;
	if (n <= 0)
		return 0;
	(*env)->GetIntArrayRegion(env, a, 0, n, tmp);
	memcpy(dst, tmp, sizeof(int) * (size_t)n);
	return n;
}

GQJ(jstring, ladder)(JNIEnv *env, jclass c, jstring jdir, jbyteArray jpay, jintArray jfds, jbyteArray jpayq, jintArray jfdsq, jintArray jinfo, jint srung, jint flags, jint budget)
{
	const char *dir = jdir ? (*env)->GetStringUTFChars(env, jdir, NULL) : NULL;
	uint8_t pay[GQ_PAYMAX], payq[GQ_PAYMAX];
	int fds[8], qfds[8], nfds, nqfds, plen, plenq;
	char ret[256];
	(void)c;
	(void)jinfo;
	snprintf(ret, sizeof(ret), "G0 FAIL qti.cons reason=args");
	plen = gq_getbytes(env, jpay, pay, GQ_PAYMAX);
	plenq = gq_getbytes(env, jpayq, payq, GQ_PAYMAX);
	nfds = gq_getints(env, jfds, fds, 8);
	nqfds = gq_getints(env, jfdsq, qfds, 8);
	if (dir && plen > 0)
		gq_ladder(dir, pay, (size_t)plen, fds, nfds, payq, (size_t)plenq, qfds, nqfds, (int)srung, (int)flags, (int)budget, ret, sizeof(ret));
	else {
		int i;
		for (i = 0; i < nfds; i++)
			close(fds[i]);
		for (i = 0; i < nqfds; i++)
			close(qfds[i]);
	}
	if (dir)
		(*env)->ReleaseStringUTFChars(env, jdir, dir);
	return (*env)->NewStringUTF(env, ret);
}

GQJ(jstring, consume)(JNIEnv *env, jclass c, jstring jdir, jbyteArray jpay, jintArray jfds, jintArray jinfo, jint sidx, jint srep, jint budget, jint mode)
{
	const char *dir = jdir ? (*env)->GetStringUTFChars(env, jdir, NULL) : NULL;
	uint8_t pay[GQ_PAYMAX];
	int fds[8], nfds = 0, plen = 0;
	uint32_t pinfo[4] = { 0, 0, 0, 0 };
	char ret[256];
	jint tmp[8];
	(void)c;
	snprintf(ret, sizeof(ret), "G0 FAIL qti.cons reason=args");
	plen = gq_getbytes(env, jpay, pay, GQ_PAYMAX);
	nfds = gq_getints(env, jfds, fds, 8);
	if (jinfo && (*env)->GetArrayLength(env, jinfo) >= 4) {
		(*env)->GetIntArrayRegion(env, jinfo, 0, 4, tmp);
		memcpy(pinfo, tmp, sizeof(pinfo));
	}
	if (dir && plen > 0)
		gq_consume(dir, pay, (size_t)plen, fds, nfds, pinfo, (int)sidx, (int)srep, (int)budget, (int)mode, ret, sizeof(ret));
	if (dir)
		(*env)->ReleaseStringUTFChars(env, jdir, dir);
	return (*env)->NewStringUTF(env, ret);
}
#endif
