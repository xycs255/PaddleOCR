/*
 * gpuqti_jni.c - GPU 直通 G0C (d)：QTI mapper 句柄序列化 / 改写 / 导入试验（JNI 共享库 libgpuqti.so）。
 *
 * 角色（计划 §7）：
 *   生产者（主进程）  produce / payload / fds / prodInfo / info / release：分配两块 1080x2376 R8G8B8A8 AHardwareBuffer
 *                     （GPU_FRAMEBUFFER|COMPOSER_OVERLAY|GPU_SAMPLED_IMAGE，无 CPU 位），把主缓冲经 socketpair 序列化。
 *   消费者（:gpuqti） consume：对「原样 / 逐项改写」的载荷（+ 原 fd）在新 socketpair 上
 *                     AHardwareBuffer_recvHandleFromUnixSocket（框架在这里走手机自己的 QTI mapper importBuffer），
 *                     再用 EGLImage + FBO 读回颜色判断「接受并可用」。试验结果逐行 O_APPEND 到 outDir/qti-trials.txt，
 *                     崩溃后 Java 读文件续跑（startIdx / startRep）。纯 C 逻辑在 gpuqti_core.h。
 *
 * JNI（package com.xycs.vmbench，类 GpuQtiNative）：
 *   static native int    abi();                                       // 返回 1
 *   static native int    produce(String outDir, int w, int h);        // 0 ok；<0 错误码（见 gq_produce）
 *   static native byte[] payload();                                   // 序列化字节（复制）
 *   static native int[]  fds();                                       // 序列化 fd 的 dup（调用方负责 close / adoptFd）
 *   static native int[]  prodInfo();                                  // {pid, tid, foreign_id_hi, foreign_id_lo}
 *   static native String info();                                      // qti.prod 行（两行，\n 分隔）
 *   static native void   release();
 *   static native String consume(String outDir, byte[] payload, int[] fds, int[] prodInfo, int startIdx, int startRep, int budgetMs);
 *     返回 "done planned=<N> next=<M>"（M = N+1 表示全跑完，否则预算到了停在 M）或 "G0 FAIL|SKIP qti.cons reason=<...>"。
 *     消费者进程的 fd 归 consume 所有（结束时 close）。每个试验 3 秒看门狗：超时 _exit(97)（B 行已写、E 行没有）。
 *     每个消费者进程最多跑 GQ_PER_PROC 次试验，且任何非 OK 结果之后立刻退出（"stopped=respawn"），重试在新进程里做；
 *     新进程先原样导入 + 读回一次（prime），失败就返回 "stopped=prime_fail"（不跑任何试验）。
 *     GPU 使用（EGLImage + FBO + glReadPixels）只对 ctrl / magic / pid / id / hid / 组 pid / id 这几类做；几何 / 大小 / 头字段 / 小值 / 其它整数只到 describe。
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
#define GQ_USAGE_SAMPLED (1ull << 8)
#define GQ_USAGE_FB (1ull << 9)
#define GQ_USAGE_OVERLAY (1ull << 11)

struct gq_ops {
	int (*allocate)(const struct gq_desc *d, void **out);
	void (*release)(void *b);
	void (*describe)(const void *b, struct gq_desc *d);
	int (*lock_try)(void *b); /* 试 CPU_READ lock（成功则立刻 unlock）；返回 lock 的返回值 */
	int (*send)(const void *b, int sock);
	int (*recv)(int sock, void **out);
	int (*getid)(const void *b, uint64_t *id); /* 可为 NULL（API < 31） */
	int (*gl_open)(void);                       /* 0 ok；只调一次 */
	/* 导入 + 可选清成颜色 + 读回中心像素。返回 0 ok；1 EGLImage / 导入失败；2 FBO 不完整；3 GL 错误 */
	int (*gl_use)(void *b, int w, int h, int clear, uint32_t rgba, uint32_t *readback);
	void (*gl_close)(void);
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

static pf_allocate r_allocate;
static pf_release r_release;
static pf_describe r_describe;
static pf_lock r_lock;
static pf_unlock r_unlock;
static pf_send r_send;
static pf_recv r_recv;
static pf_getid r_getid;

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
static int real_send(const void *b, int s) { return r_send(b, s); }
static int real_recv(int s, void **o) { return r_recv(s, o); }
static int real_getid(const void *b, uint64_t *id) { return r_getid(b, id); }

static struct {
	void *egl, *gles;
	EGLDisplay dpy;
	EGLContext ctx;
	EGLSurface surf;
	int ok;
	PFNEGLCREATEIMAGEKHRPROC createImage;
	PFNEGLDESTROYIMAGEKHRPROC destroyImage;
	PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getClientBuffer;
	PFNGLEGLIMAGETARGETTEXTURE2DOESPROC targetTex;
	EGLDisplay (*GetDisplay)(EGLNativeDisplayType);
	EGLBoolean (*Initialize)(EGLDisplay, EGLint *, EGLint *);
	EGLBoolean (*ChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
	EGLSurface (*CreatePbuffer)(EGLDisplay, EGLConfig, const EGLint *);
	EGLContext (*CreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
	EGLBoolean (*MakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
	EGLBoolean (*DestroyContext)(EGLDisplay, EGLContext);
	EGLBoolean (*DestroySurface)(EGLDisplay, EGLSurface);
	void *(*GetProcAddress)(const char *);
	void (*glGenTextures)(GLsizei, GLuint *);
	void (*glBindTexture)(GLenum, GLuint);
	void (*glDeleteTextures)(GLsizei, const GLuint *);
	void (*glGenFramebuffers)(GLsizei, GLuint *);
	void (*glBindFramebuffer)(GLenum, GLuint);
	void (*glDeleteFramebuffers)(GLsizei, const GLuint *);
	void (*glFramebufferTexture2D)(GLenum, GLenum, GLenum, GLuint, GLint);
	GLenum (*glCheckFramebufferStatus)(GLenum);
	void (*glViewport)(GLint, GLint, GLsizei, GLsizei);
	void (*glClearColor)(GLfloat, GLfloat, GLfloat, GLfloat);
	void (*glClear)(GLbitfield);
	void (*glFinish)(void);
	void (*glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
	GLenum (*glGetError)(void);
} RG;

static int real_gl_open(void)
{
	static const EGLint cfg_a[] = { EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
					EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
	static const EGLint pb_a[] = { EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE };
	static const EGLint ctx_a[] = { 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, 3, EGL_NONE };
	EGLConfig cfg;
	EGLint n = 0, maj = 0, min = 0;
	RG.egl = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
	RG.gles = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
	if (!RG.egl || !RG.gles)
		return -1;
#define E_(n_) *(void **)&RG.n_ = dlsym(RG.egl, "egl" #n_)
	E_(GetDisplay);
	E_(Initialize);
	E_(ChooseConfig);
	E_(CreatePbuffer);
	E_(CreateContext);
	E_(MakeCurrent);
	E_(DestroyContext);
	E_(DestroySurface);
	E_(GetProcAddress);
#undef E_
#define G_(n_) *(void **)&RG.n_ = dlsym(RG.gles, #n_)
	G_(glGenTextures);
	G_(glBindTexture);
	G_(glDeleteTextures);
	G_(glGenFramebuffers);
	G_(glBindFramebuffer);
	G_(glDeleteFramebuffers);
	G_(glFramebufferTexture2D);
	G_(glCheckFramebufferStatus);
	G_(glViewport);
	G_(glClearColor);
	G_(glClear);
	G_(glFinish);
	G_(glReadPixels);
	G_(glGetError);
#undef G_
	if (!RG.GetDisplay || !RG.Initialize || !RG.ChooseConfig || !RG.CreatePbuffer || !RG.CreateContext || !RG.MakeCurrent || !RG.GetProcAddress || !RG.glGenTextures ||
	    !RG.glReadPixels || !RG.glFinish || !RG.glFramebufferTexture2D)
		return -2;
	RG.dpy = RG.GetDisplay(EGL_DEFAULT_DISPLAY);
	if (RG.dpy == EGL_NO_DISPLAY || !RG.Initialize(RG.dpy, &maj, &min))
		return -3;
	if (!RG.ChooseConfig(RG.dpy, cfg_a, &cfg, 1, &n) || n < 1)
		return -4;
	RG.surf = RG.CreatePbuffer(RG.dpy, cfg, pb_a);
	RG.ctx = RG.CreateContext(RG.dpy, cfg, EGL_NO_CONTEXT, ctx_a);
	if (RG.surf == EGL_NO_SURFACE || RG.ctx == EGL_NO_CONTEXT || !RG.MakeCurrent(RG.dpy, RG.surf, RG.surf, RG.ctx))
		return -5;
	RG.createImage = (PFNEGLCREATEIMAGEKHRPROC)RG.GetProcAddress("eglCreateImageKHR");
	RG.destroyImage = (PFNEGLDESTROYIMAGEKHRPROC)RG.GetProcAddress("eglDestroyImageKHR");
	RG.getClientBuffer = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)RG.GetProcAddress("eglGetNativeClientBufferANDROID");
	RG.targetTex = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)RG.GetProcAddress("glEGLImageTargetTexture2DOES");
	if (!RG.createImage || !RG.destroyImage || !RG.getClientBuffer || !RG.targetTex)
		return -6;
	RG.ok = 1;
	return 0;
}

static int real_gl_use(void *b, int w, int h, int clear, uint32_t rgba, uint32_t *rb)
{
	static const EGLint ia[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
	EGLImageKHR img;
	GLuint tex = 0, fbo = 0;
	int rc = 0;
	uint8_t px[4] = { 0, 0, 0, 0 };
	if (!RG.ok)
		return 1;
	img = RG.createImage(RG.dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, RG.getClientBuffer(b), ia);
	if (img == EGL_NO_IMAGE_KHR)
		return 1;
	RG.glGetError();
	RG.glGenTextures(1, &tex);
	RG.glBindTexture(GL_TEXTURE_2D, tex);
	RG.targetTex(GL_TEXTURE_2D, (GLeglImageOES)img);
	if (RG.glGetError() != GL_NO_ERROR) {
		rc = 1;
		goto out;
	}
	RG.glGenFramebuffers(1, &fbo);
	RG.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
	RG.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
	if (RG.glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
		rc = 2;
		goto out;
	}
	if (clear) {
		RG.glViewport(0, 0, w, h);
		RG.glClearColor((float)(rgba & 0xff) / 255.f, (float)((rgba >> 8) & 0xff) / 255.f, (float)((rgba >> 16) & 0xff) / 255.f, (float)((rgba >> 24) & 0xff) / 255.f);
		RG.glClear(GL_COLOR_BUFFER_BIT);
		RG.glFinish();
	}
	RG.glReadPixels(w / 2, h / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
	if (RG.glGetError() != GL_NO_ERROR) {
		rc = 3;
		goto out;
	}
	*rb = (uint32_t)px[0] | ((uint32_t)px[1] << 8) | ((uint32_t)px[2] << 16) | ((uint32_t)px[3] << 24);
out:
	RG.glBindFramebuffer(GL_FRAMEBUFFER, 0);
	if (fbo)
		RG.glDeleteFramebuffers(1, &fbo);
	if (tex)
		RG.glDeleteTextures(1, &tex);
	RG.destroyImage(RG.dpy, img);
	return rc;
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
	RG.ok = 0;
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
	if (!r_allocate || !r_release || !r_describe || !r_lock || !r_send || !r_recv)
		return -2;
	OPS.allocate = real_allocate;
	OPS.release = real_release;
	OPS.describe = real_describe;
	OPS.lock_try = real_lock_try;
	OPS.send = real_send;
	OPS.recv = real_recv;
	OPS.getid = r_getid ? real_getid : NULL;
	OPS.gl_open = real_gl_open;
	OPS.gl_use = real_gl_use;
	OPS.gl_close = real_gl_close;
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
static void *g_bufA, *g_bufB;
static uint8_t g_pay[GQ_PAYMAX];
static int g_paylen, g_pfds[8], g_npfds;
static uint32_t g_pinfo[4];
static struct gq_hdr g_phdr;
static char g_info[1024];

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
	g_bufA = g_bufB = NULL;
	for (i = 0; i < g_npfds; i++)
		close(g_pfds[i]);
	g_npfds = 0;
	g_paylen = 0;
}

/* 返回 0 ok；-1 无 libnativewindow / 符号；-2 分配主缓冲失败；-3 分配第二块失败；-4 socketpair；-5 send；-6 recv；-7 载荷坏（< 52 字节 / 魔数不对） */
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
/* 消费者                                                               */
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
	int lock_rc, lock_done;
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

/* 跑一次试验（一次 rep）。pay 已经是改写后的载荷。exp = 期望的 describe / id（由调用方按「头有没有被改」给）。返回结果码 GQ_R_* */
static int gq_run_one(const uint8_t *pay, size_t plen, const int *fds, int nfds, const struct gq_desc *exp_in, uint64_t exp_id, int is_ctrl, int skip_usage, int use_gl, char *err,
		      size_t errcap, struct gq_tinfo *ti)
{
	int sv[2] = { -1, -1 }, rc, code = GQ_R_OK;
	struct iovec iov;
	struct msghdr mh;
	char ctl[CMSG_SPACE(8 * sizeof(int))];
	struct cmsghdr *cm;
	void *b = NULL;
	struct gq_desc d, expv;
	const struct gq_desc *exp;
	struct timeval tv = { 2, 0 };
	uint32_t px = 0;
	snprintf(err, errcap, "-");
	memset(ti, 0, sizeof(*ti));
	ti->id_same = -1;
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) {
		snprintf(err, errcap, "socketpair");
		return GQ_R_REJ;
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
		code = GQ_R_REJ;
		goto out;
	}
	rc = OPS.recv(sv[1], &b);
	if (rc != 0 || !b) {
		snprintf(err, errcap, "%s", rc ? gq_errname(rc) : "null");
		code = GQ_R_REJ;
		b = NULL;
		goto out;
	}
	ti->recv_ok = 1;
	OPS.describe(b, &d);
	ti->seen = d;
	exp = &expv;
	expv = *exp_in;
	if (skip_usage) /* 头里的 usage 是 gralloc 位，describe 返回的是 AHB 位：第一次没有基线时不比 usage */
		expv.usage = d.usage;
	ti->desc_same = d.width == exp->width && d.height == exp->height && d.stride == exp->stride && d.format == exp->format && d.layers == exp->layers && d.usage == exp->usage;
	if (OPS.getid) {
		uint64_t id = 0;
		if (OPS.getid(b, &id) == 0)
			ti->id_same = (id == exp_id);
	}
	if (is_ctrl)
		ti->lock_rc = OPS.lock_try(b), ti->lock_done = 1;
	if (!ti->desc_same || ti->id_same == 0) {
		snprintf(err, errcap, "%s", !ti->desc_same ? "desc" : "id");
		code = GQ_R_DESC;
		goto out;
	}
	if (!use_gl) { /* 几何 / 大小 / 头字段 / 小值 / 其它整数的改写：到 describe 为止，不把可能和真实 dma-buf 对不上的句柄交给 GPU 驱动 */
		ti->use_ok = 0;
		goto out;
	}
	rc = OPS.gl_use ? OPS.gl_use(b, (int)d.width, (int)d.height, is_ctrl, GQ_C0_RGBA, &px) : 1;
	if (rc != 0) {
		snprintf(err, errcap, "%s", rc == 1 ? "egl" : rc == 2 ? "fbo" : "glerr");
		code = GQ_R_NOUSE;
		goto out;
	}
	ti->use_ok = 1;
	ti->color_ok = (px == GQ_C0_RGBA);
	if (!ti->color_ok) {
		snprintf(err, errcap, "px%08x", (unsigned)px);
		code = GQ_R_BADC;
	}
out:
	if (b)
		OPS.release(b);
	if (sv[0] >= 0)
		close(sv[0]);
	if (sv[1] >= 0)
		close(sv[1]);
	return code;
}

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

GQ_U static int gq_consume(const char *outdir, const uint8_t *pay, size_t plen, const int *fds, int nfds, const uint32_t *pinfo, int start_idx, int start_rep, int budget_ms,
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
	nplan = gq_plan(&hd, &cx, cls, plan, GQ_MAXPLAN);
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
	if (OPS.gl_open && OPS.gl_open() != 0)
		GQLOG("gl_open failed");
	if (start_idx > 1 || start_rep == 2) {
		/* 续跑：先把原句柄导入一次、清成 C0（也取一份基线 describe）。不记结果 */
		g_trial_t0 = gq_now_ms();
		prime_code = gq_run_one(pay, plen, fds, nfds, &base, base_id, 1, 1, 1, err, sizeof(err), &ti);
		g_trial_t0 = 0;
		if (ti.recv_ok) {
			base = ti.seen;
			have_base = 1;
		}
		if (prime_code != GQ_R_OK) { /* 新进程里原样句柄都导不进 / 读不回：mapper / GPU 状态不干净，不在这上面跑任何试验 */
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
			code = gq_run_one(mut, plen, fds, nfds, &exp, eid, t->cls == GQ_C_CTRL, !have_base, gq_cls_gl_use(t->cls), err, sizeof(err), &ti);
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
					char lk[32];
					if (!ctrl_done_first && i == 1) {
						ctrl_done_first = 1;
						gq_wline(mfd,
							 "G0 %s qti.ctrl ok1=%d r1=%s xproc=%d cons_pid=%d prod_pid=%u recv=%s desc=%s id=%s use=%s color=%s lock_cpu=%s",
							 code == GQ_R_OK ? "PASS" : "FAIL", code == GQ_R_OK, GQ_RN[code], (int)getpid() != (int)pinfo[0], (int)getpid(), pinfo[0],
							 ti.recv_ok ? "ok" : "fail", ti.recv_ok ? (ti.desc_same ? "same" : "diff") : "na",
							 ti.id_same < 0 ? "na" : ti.id_same ? "same" : "diff", ti.use_ok ? "ok" : "fail", ti.use_ok ? (ti.color_ok ? "ok" : "bad") : "na",
							 ti.lock_done ? gq_lockname(ti.lock_rc, lk, sizeof(lk)) : "na");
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
	if (OPS.gl_close)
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
/* JNI                                                                  */
/* ------------------------------------------------------------------ */
#ifndef GQ_SELFTEST
#define GQJ(ret, name) JNIEXPORT ret JNICALL Java_com_xycs_vmbench_GpuQtiNative_##name

GQJ(jint, abi)(JNIEnv *env, jclass c)
{
	(void)env;
	(void)c;
	return 1;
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

GQJ(jbyteArray, payload)(JNIEnv *env, jclass c)
{
	jbyteArray a;
	(void)c;
	if (g_paylen <= 0)
		return NULL;
	a = (*env)->NewByteArray(env, g_paylen);
	if (a)
		(*env)->SetByteArrayRegion(env, a, 0, g_paylen, (const jbyte *)g_pay);
	return a;
}

GQJ(jintArray, fds)(JNIEnv *env, jclass c)
{
	jint tmp[8];
	jintArray a;
	int i, n = 0;
	(void)c;
	for (i = 0; i < g_npfds; i++) {
		int d = fcntl(g_pfds[i], F_DUPFD_CLOEXEC, 3);
		if (d >= 0)
			tmp[n++] = d;
	}
	a = (*env)->NewIntArray(env, n);
	if (a)
		(*env)->SetIntArrayRegion(env, a, 0, n, tmp);
	return a;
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

GQJ(jstring, consume)(JNIEnv *env, jclass c, jstring jdir, jbyteArray jpay, jintArray jfds, jintArray jinfo, jint sidx, jint srep, jint budget)
{
	const char *dir = jdir ? (*env)->GetStringUTFChars(env, jdir, NULL) : NULL;
	uint8_t pay[GQ_PAYMAX];
	int fds[8], nfds = 0, plen = 0;
	uint32_t pinfo[4] = { 0, 0, 0, 0 };
	char ret[256];
	jint tmp[8];
	(void)c;
	snprintf(ret, sizeof(ret), "G0 FAIL qti.cons reason=args");
	if (jpay) {
		plen = (*env)->GetArrayLength(env, jpay);
		if (plen > GQ_PAYMAX)
			plen = 0;
		else
			(*env)->GetByteArrayRegion(env, jpay, 0, plen, (jbyte *)pay);
	}
	if (jfds) {
		nfds = (*env)->GetArrayLength(env, jfds);
		if (nfds > 8)
			nfds = 8;
		(*env)->GetIntArrayRegion(env, jfds, 0, nfds, tmp);
		memcpy(fds, tmp, sizeof(int) * (size_t)nfds);
	}
	if (jinfo && (*env)->GetArrayLength(env, jinfo) >= 4) {
		(*env)->GetIntArrayRegion(env, jinfo, 0, 4, tmp);
		memcpy(pinfo, tmp, sizeof(pinfo));
	}
	if (dir && plen > 0)
		gq_consume(dir, pay, (size_t)plen, fds, nfds, pinfo, (int)sidx, (int)srep, (int)budget, ret, sizeof(ret));
	if (dir)
		(*env)->ReleaseStringUTFChars(env, jdir, dir);
	return (*env)->NewStringUTF(env, ret);
}
#endif
