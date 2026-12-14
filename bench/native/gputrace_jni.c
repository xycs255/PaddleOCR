/*
 * gputrace_jni.c - GPU 直通 G0B：trace.real 的工作负载与 JNI（共享库 libgputrace.so，只链 -llog -ldl）。
 *
 * 跑在独立 Android 进程 :gputrace 里（GpuTraceService）。EGL / GLES / Vulkan / libnativewindow 全部 dlopen / dlsym，
 * 头文件只用来拿类型。真正的追踪核心在 gputrace_core.h（线程级 seccomp TRAP + 处理函数里 svc 桩重发）。
 *
 * 线程模型（doc 14.8.2 第 2 点）：
 *   - 调用 run() 的线程 = 协调线程：不装过滤器；预加载库、起看门狗和工作线程、等到完成或超时、格式化输出、写文件。
 *   - 看门狗线程：在装过滤器之前创建（不被追踪）；预算到期 +3 s 协调线程还没交活 / 工作线程崩溃（信号处理函数通知）时，
 *     自己写出已有结果并 _exit；run() 返回 5 s 后也由它 _exit（追踪进程用完即退，过滤器卸不掉）。
 *   - 工作线程：装过滤器（不加 TSYNC）、标定 2000 次 getppid、依次跑 GL / VK / AHB 工作负载，完成后永远睡眠
 *     （**线程不退出**：bionic 的线程退出会 munmap 自己的栈，那会被陷入）。
 *
 * JNI（package com.xycs.vmbench，类 GpuTraceNative）：
 *     static native int    abi();                                          // 1
 *     static native String run(String outDir, int budgetMs, int flags);
 *   flags：bit0 GL、bit1 Vulkan、bit2 ahb_cpu、bit3 ahb_gpu、bit4 dmabuf-direct（未实现，只在 ahb.egl_import 行报 unsupported）。
 *   run() 返回纯 ASCII G0 行（<= 80 行 / 10 KB，行 <= 200 字节，**不含 G0 done**），并写
 *   <outDir>/trace-lines.txt（同内容）与 <outDir>/trace.txt（<= 256 KB：汇总行 + 事件环）。
 *   协调线程 / 看门狗 / 崩溃路径都会写 trace-lines.txt，所以 Java 侧在超时 / 进程死亡后读这个文件即可。
 *   一个进程只能 run 一次（再调返回 SKIP reentry）。永不抛 Java 异常。必须在 Java 工作线程调用（会睡眠等待）。
 *
 * 编译：aarch64-linux-android29-clang -shared -fPIC -fvisibility=hidden -O2 -s gputrace_jni.c -llog -ldl
 */
#define _GNU_SOURCE
#define VK_USE_PLATFORM_ANDROID_KHR 1
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <vulkan/vulkan.h>

#include "gputrace_core.h"

#define GTJ_TAG "gputrace"
#define GTJ_PHASE_NS 6000000000ULL

/* ------------------------------------------------------------------ */
/* 全局状态                                                                */
/* ------------------------------------------------------------------ */
static struct gt_report g_rep;
static char g_lines[GT_G0C_MAXBYTES + 256]; /* G0B 只用前 GT_OUT_MAXBYTES；G0C 用到 44 KB */
static int g_mode; /* 0 = G0B trace.real，1 = G0C */
static char g_txt[262144];
static char g_outdir[256];
static int g_flags;
static long g_budget_ms;
static uint64_t g_t_start, g_deadline;
static volatile int g_used, g_worker_done, g_crashed, g_fmt_done, g_result_ready, g_stop;
static pthread_mutex_t g_fmt_mu = PTHREAD_MUTEX_INITIALIZER;

static uint64_t nowns(void)
{
	return gt_now_ns();
}
static void set_str(char *dst, size_t cap, const char *s)
{
	snprintf(dst, cap, "%s", s);
}
static void tok(char *dst, size_t cap, const char *s)
{
	size_t i = 0;
	for (; s && *s && i + 1 < cap; s++) {
		unsigned char c = (unsigned char)*s;
		dst[i++] = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_' ? (char)c : '_';
	}
	dst[i] = 0;
}
static void wl_fail(struct gt_wl *w, const char *reason)
{
	w->ok = 0;
	if (!w->reason[0])
		set_str(w->reason, sizeof(w->reason), reason);
}
static unsigned fnv(unsigned h, const uint8_t *p, size_t n)
{
	size_t i;
	for (i = 0; i < n; i++)
		h = (h ^ p[i]) * 16777619u;
	return h;
}

/* ------------------------------------------------------------------ */
/* dlsym 出来的函数表（G.<名字>）                                                */
/* ------------------------------------------------------------------ */
#define EGL_LIST(X) X(eglGetDisplay) X(eglInitialize) X(eglChooseConfig) X(eglCreatePbufferSurface) X(eglCreateContext) X(eglMakeCurrent) \
	X(eglDestroyContext) X(eglDestroySurface) X(eglGetError) X(eglGetProcAddress)
#define GL_LIST(X) X(glGetString) X(glGetError) X(glClearColor) X(glClear) X(glViewport) X(glCreateShader) X(glShaderSource) X(glCompileShader) \
	X(glGetShaderiv) X(glCreateProgram) X(glAttachShader) X(glLinkProgram) X(glGetProgramiv) X(glUseProgram) X(glDeleteShader) X(glDeleteProgram) \
	X(glGenBuffers) X(glBindBuffer) X(glBufferData) X(glDeleteBuffers) X(glVertexAttribPointer) X(glEnableVertexAttribArray) X(glDrawArrays) \
	X(glFinish) X(glFlush) X(glReadPixels) X(glGenTextures) X(glBindTexture) X(glTexImage2D) X(glTexParameteri) X(glDeleteTextures) \
	X(glGenFramebuffers) X(glBindFramebuffer) X(glFramebufferTexture2D) X(glCheckFramebufferStatus) X(glDeleteFramebuffers) \
	X(glGetUniformLocation) X(glUniform1i) X(glActiveTexture) X(glFenceSync) X(glClientWaitSync) X(glDeleteSync) \
	X(glBlendFunc) X(glEnable) X(glDisable) X(glBufferSubData) X(glTexSubImage2D) X(glPixelStorei) X(glGenVertexArrays) X(glBindVertexArray) \
	X(glDeleteVertexArrays) X(glDrawElements) X(glUniform1f) X(glUniform2f) X(glUniform4f) X(glTexStorage2D)
#define AHB_LIST(X) X(AHardwareBuffer_allocate) X(AHardwareBuffer_release) X(AHardwareBuffer_describe) X(AHardwareBuffer_lock) X(AHardwareBuffer_unlock)
#define DECL_(n) typeof(&n) n;

static struct {
	EGL_LIST(DECL_)
	GL_LIST(DECL_)
	AHB_LIST(DECL_)
	PFNEGLCREATEIMAGEKHRPROC eglCreateImageKHR;
	PFNEGLDESTROYIMAGEKHRPROC eglDestroyImageKHR;
	PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC eglGetNativeClientBufferANDROID;
	PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;
	PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;
	PFNEGLDUPNATIVEFENCEFDANDROIDPROC eglDupNativeFenceFDANDROID;
	PFNGLEGLIMAGETARGETTEXTURE2DOESPROC glEGLImageTargetTexture2DOES;
	PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr;
	int have_egl, have_gl, have_ahb, have_vk;
	char missing[48];
} G;

static void *g_h_egl, *g_h_gl, *g_h_nw, *g_h_vk;

static void miss(const char *n)
{
	if (!G.missing[0])
		set_str(G.missing, sizeof(G.missing), n);
}
#define LOAD_(n) \
	do { \
		G.n = (typeof(G.n))dlsym(h, #n); \
		if (!G.n) \
			miss(#n); \
	} while (0);

/* 在协调线程里（过滤器之前）预加载，这样库加载本身的 mmap / openat 噪声不进追踪 */
static void preload(void)
{
	void *h;
	g_h_egl = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
	g_h_gl = dlopen("libGLESv3.so", RTLD_NOW | RTLD_LOCAL);
	g_h_nw = dlopen("libnativewindow.so", RTLD_NOW | RTLD_LOCAL);
	g_h_vk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
#ifdef GT_SELFTEST
	/* host 自检：GT_REAL_LIBS=1 时回退到 Mesa / 系统的库名（默认不开，G0B 的 host 测试要求 host 上 trace.gl = no_symbols） */
	if (getenv("GT_REAL_LIBS")) {
		if (!g_h_egl)
			g_h_egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
		if (!g_h_gl)
			g_h_gl = dlopen("libGLESv2.so.2", RTLD_NOW | RTLD_LOCAL);
		if (!g_h_vk)
			g_h_vk = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
	}
#endif
	G.missing[0] = 0;
	if (g_h_egl) {
		h = g_h_egl;
		EGL_LIST(LOAD_)
		G.have_egl = G.missing[0] == 0;
	} else {
		miss("libEGL.so");
	}
	if (g_h_gl) {
		h = g_h_gl;
		G.missing[0] = 0;
		GL_LIST(LOAD_)
		G.have_gl = G.missing[0] == 0;
	} else {
		miss("libGLESv3.so");
	}
	if (g_h_nw) {
		h = g_h_nw;
		G.missing[0] = 0;
		AHB_LIST(LOAD_)
		G.have_ahb = G.missing[0] == 0;
	}
	if (g_h_vk) {
		G.vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(g_h_vk, "vkGetInstanceProcAddr");
		G.have_vk = G.vkGetInstanceProcAddr != NULL;
	}
}

/* ------------------------------------------------------------------ */
/* EGL / GL 公共                                                           */
/* ------------------------------------------------------------------ */
static struct {
	EGLDisplay dpy;
	EGLConfig cfg;
	EGLSurface sur;
	EGLContext ctx;
	int ready, tried;
	char ver[56];
	char err[32];
	int has_nfence, has_img;
} E;

static int g_pbuf = 512; /* G0B 512x512；G0C 16x16（只为让上下文 current，真正的目标是 FBO） */
static int egl_ready(void)
{
	EGLint maj = 0, min = 0, n = 0;
	static const EGLint ca[] = { EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
	const EGLint pa[] = { EGL_WIDTH, g_pbuf, EGL_HEIGHT, g_pbuf, EGL_NONE };
	static const EGLint xa[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
	const char *r;
	if (E.tried)
		return E.ready;
	E.tried = 1;
	if (!G.have_egl || !G.have_gl) {
		set_str(E.err, sizeof(E.err), "no_symbols");
		return 0;
	}
	E.dpy = G.eglGetDisplay(EGL_DEFAULT_DISPLAY);
	if (E.dpy == EGL_NO_DISPLAY || !G.eglInitialize(E.dpy, &maj, &min)) {
		set_str(E.err, sizeof(E.err), "egl_init");
		return 0;
	}
	if (!G.eglChooseConfig(E.dpy, ca, &E.cfg, 1, &n) || n < 1) {
		set_str(E.err, sizeof(E.err), "egl_config");
		return 0;
	}
	E.sur = G.eglCreatePbufferSurface(E.dpy, E.cfg, pa);
	if (E.sur == EGL_NO_SURFACE) {
		set_str(E.err, sizeof(E.err), "egl_pbuffer");
		return 0;
	}
	E.ctx = G.eglCreateContext(E.dpy, E.cfg, EGL_NO_CONTEXT, xa);
	if (E.ctx == EGL_NO_CONTEXT) {
		set_str(E.err, sizeof(E.err), "egl_context");
		return 0;
	}
	if (!G.eglMakeCurrent(E.dpy, E.sur, E.sur, E.ctx)) {
		set_str(E.err, sizeof(E.err), "egl_current");
		return 0;
	}
	r = (const char *)G.glGetString(GL_RENDERER);
	tok(E.ver, sizeof(E.ver), r ? r : "na");
	G.eglCreateImageKHR = (PFNEGLCREATEIMAGEKHRPROC)G.eglGetProcAddress("eglCreateImageKHR");
	G.eglDestroyImageKHR = (PFNEGLDESTROYIMAGEKHRPROC)G.eglGetProcAddress("eglDestroyImageKHR");
	G.eglGetNativeClientBufferANDROID = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)G.eglGetProcAddress("eglGetNativeClientBufferANDROID");
	G.glEGLImageTargetTexture2DOES = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)G.eglGetProcAddress("glEGLImageTargetTexture2DOES");
	G.eglCreateSyncKHR = (PFNEGLCREATESYNCKHRPROC)G.eglGetProcAddress("eglCreateSyncKHR");
	G.eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)G.eglGetProcAddress("eglDestroySyncKHR");
	G.eglDupNativeFenceFDANDROID = (PFNEGLDUPNATIVEFENCEFDANDROIDPROC)G.eglGetProcAddress("eglDupNativeFenceFDANDROID");
	E.has_img = G.eglCreateImageKHR && G.eglDestroyImageKHR && G.eglGetNativeClientBufferANDROID && G.glEGLImageTargetTexture2DOES;
	E.has_nfence = G.eglCreateSyncKHR && G.eglDestroySyncKHR && G.eglDupNativeFenceFDANDROID;
	E.ready = 1;
	return 1;
}

static GLuint compile(GLenum type, const char *src)
{
	GLuint s = G.glCreateShader(type);
	GLint ok = 0;
	G.glShaderSource(s, 1, &src, NULL);
	G.glCompileShader(s);
	G.glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
	if (!ok) {
		G.glDeleteShader(s);
		return 0;
	}
	return s;
}
static GLuint make_prog(const char *vs, const char *fs)
{
	GLuint v = compile(GL_VERTEX_SHADER, vs), f = compile(GL_FRAGMENT_SHADER, fs), p;
	GLint ok = 0;
	if (!v || !f) {
		if (v)
			G.glDeleteShader(v);
		if (f)
			G.glDeleteShader(f);
		return 0;
	}
	p = G.glCreateProgram();
	G.glAttachShader(p, v);
	G.glAttachShader(p, f);
	G.glLinkProgram(p);
	G.glDeleteShader(v);
	G.glDeleteShader(f);
	G.glGetProgramiv(p, GL_LINK_STATUS, &ok);
	if (!ok) {
		G.glDeleteProgram(p);
		return 0;
	}
	return p;
}

static const char VS_[] = "#version 300 es\nlayout(location=0) in vec2 p; out vec2 uv; void main(){ uv = p * 0.5 + 0.5; gl_Position = vec4(p, 0.0, 1.0); }\n";
static const char FS_COLOR[] = "#version 300 es\nprecision mediump float; in vec2 uv; out vec4 c; void main(){ c = vec4(uv, 0.5, 1.0); }\n";
static const char FS_TEX[] = "#version 300 es\nprecision mediump float; in vec2 uv; uniform sampler2D t; out vec4 c; void main(){ c = texture(t, uv); }\n";

/* 8 个三角形：以原点为公共顶点的八边形 */
static void make_tris(float *v)
{
	static const float C[9] = { 1.0f, 0.70710678f, 0.0f, -0.70710678f, -1.0f, -0.70710678f, 0.0f, 0.70710678f, 1.0f };
	static const float S[9] = { 0.0f, 0.70710678f, 1.0f, 0.70710678f, 0.0f, -0.70710678f, -1.0f, -0.70710678f, 0.0f };
	int i;
	for (i = 0; i < 8; i++) {
		float *t = v + i * 6;
		t[0] = 0;
		t[1] = 0;
		t[2] = C[i] * 0.9f;
		t[3] = S[i] * 0.9f;
		t[4] = C[i + 1] * 0.9f;
		t[5] = S[i + 1] * 0.9f;
	}
}

/* 读 (300,256) 一个像素：画过的三角形给 b≈128、a=255，没画给 0 */
static int read_px(uint8_t *px)
{
	px[0] = px[1] = px[2] = px[3] = 0;
	G.glReadPixels(300, 256, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
	return px[3] == 255 && px[2] >= 120 && px[2] <= 136;
}

/* ------------------------------------------------------------------ */
/* GL 工作负载                                                             */
/* ------------------------------------------------------------------ */
static void gl_fences(void)
{
	GLsync sy = G.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
	if (sy) {
		GLenum r = G.glClientWaitSync(sy, GL_SYNC_FLUSH_COMMANDS_BIT, 1000000ULL);
		if (r == GL_TIMEOUT_EXPIRED)
			r = G.glClientWaitSync(sy, GL_SYNC_FLUSH_COMMANDS_BIT, 5000000ULL);
		g_rep.gl_fence = (r == GL_ALREADY_SIGNALED || r == GL_CONDITION_SATISFIED) ? 1 : 2;
		G.glDeleteSync(sy);
	}
	if (E.has_nfence) {
		EGLSyncKHR sk = G.eglCreateSyncKHR(E.dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
		if (sk == EGL_NO_SYNC_KHR) {
			g_rep.gl_nfence = 2;
		} else {
			int fd;
			G.glFlush();
			fd = G.eglDupNativeFenceFDANDROID(E.dpy, sk);
			if (fd >= 0) {
				struct pollfd pf;
				pf.fd = fd;
				pf.events = POLLIN;
				pf.revents = 0;
				g_rep.gl_nfence = poll(&pf, 1, 1000) == 1 ? 1 : 2;
				close(fd);
			} else {
				g_rep.gl_nfence = 2;
			}
			G.eglDestroySyncKHR(E.dpy, sk);
		}
	}
}

static void run_gl(void)
{
	struct gt_wl *w = &g_rep.gl;
	GLuint prog, vbo = 0;
	float tris[48];
	uint8_t px[4], tex[64 * 64 * 4];
	GLuint tx = 0;
	struct gt_iter it;
	int i, good = 0;
	uint64_t pend;
	w->ran = 1;
	gt_phase_set(PH_SETUP);
	if (!egl_ready()) {
		wl_fail(w, E.err[0] ? E.err : "egl");
		return;
	}
	set_str(w->ver, sizeof(w->ver), E.ver);
	gt_phase_set(PH_GL_FIRST);
	pend = nowns() + GTJ_PHASE_NS;
	prog = make_prog(VS_, FS_COLOR);
	{
		GLuint p2 = make_prog(VS_, FS_TEX);
		if (p2)
			G.glDeleteProgram(p2); /* 第 2 个 program：只编译链接（真实应用有多个） */
	}
	if (!prog) {
		wl_fail(w, "shader");
		return;
	}
	make_tris(tris);
	G.glGenBuffers(1, &vbo);
	G.glBindBuffer(GL_ARRAY_BUFFER, vbo);
	G.glBufferData(GL_ARRAY_BUFFER, sizeof(tris), tris, GL_STATIC_DRAW);
	for (i = 0; i < (int)sizeof(tex); i++)
		tex[i] = (uint8_t)(i * 7);
	G.glGenTextures(1, &tx);
	G.glBindTexture(GL_TEXTURE_2D, tx);
	G.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 64, 64, 0, GL_RGBA, GL_UNSIGNED_BYTE, tex);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
	G.glViewport(0, 0, 512, 512);
	G.glUseProgram(prog);
	G.glEnableVertexAttribArray(0);
	G.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, NULL);
	G.glClearColor(0, 0, 0, 1);
	gt_iter_begin(&it, PH_GL_FIRST);
	G.glClear(GL_COLOR_BUFFER_BIT);
	G.glDrawArrays(GL_TRIANGLES, 0, 24);
	w->draws++;
	gl_fences();
	G.glFinish();
	gt_iter_end(&it);
	if (read_px(px)) {
		w->readback = 1;
		good++;
	} else {
		w->readback = 2;
	}
	w->csum = fnv(2166136261u, px, 4);
	for (i = 0; i < 20 && nowns() < pend; i++) {
		gt_iter_begin(&it, PH_GL_ITER);
		G.glClear(GL_COLOR_BUFFER_BIT);
		G.glDrawArrays(GL_TRIANGLES, 0, 24);
		w->draws++;
		G.glFinish();
		if (read_px(px))
			good++;
		else
			w->readback = 2;
		w->csum = fnv(w->csum, px, 4);
		gt_iter_end(&it);
	}
	if (nowns() >= pend && i < 20)
		wl_fail(w, "timeout");
	else if (w->readback == 2 || G.glGetError() != 0)
		wl_fail(w, w->readback == 2 ? "readback" : "gl_error");
	else
		w->ok = 1;
	G.glBindBuffer(GL_ARRAY_BUFFER, 0);
	G.glDeleteBuffers(1, &vbo);
	G.glDeleteTextures(1, &tx);
	G.glDeleteProgram(prog);
	if (good == 0 && !w->reason[0])
		wl_fail(w, "no_pixels");
}

/* ------------------------------------------------------------------ */
/* AHB -> EGLImage -> 纹理                                                  */
/* ------------------------------------------------------------------ */
/* mode 0 = cpu 变体（CPU 写渐变，采样读回）；mode 1 = gpu 变体（无 CPU 位，FBO 清成绿色，再采样读回）。返回 1 ok / 2 bad / 0 na */
static int ahb_variant(int mode, char *why, size_t whycap)
{
	AHardwareBuffer_Desc d;
	AHardwareBuffer *b = NULL;
	EGLImageKHR img;
	GLuint tx = 0, fbo = 0, prog;
	uint8_t px[4] = { 0, 0, 0, 0 };
	static const float quad[8] = { -1, -1, 1, -1, -1, 1, 1, 1 };
	GLuint vbo = 0;
	int rc = 2;
	memset(&d, 0, sizeof(d));
	d.width = 64;
	d.height = 64;
	d.layers = 1;
	d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
	d.usage = mode == 0 ? (AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE) : (AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE);
	if (!G.have_ahb) {
		set_str(why, whycap, "no_ahb");
		return 0;
	}
	if (!E.has_img) {
		set_str(why, whycap, "no_egl_image");
		return 0;
	}
	if (G.AHardwareBuffer_allocate(&d, &b) != 0 || !b) {
		set_str(why, whycap, "alloc");
		return 2;
	}
	G.AHardwareBuffer_describe(b, &d);
	if (mode == 0) {
		void *addr = NULL;
		if (G.AHardwareBuffer_lock(b, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &addr) != 0 || !addr) {
			set_str(why, whycap, "lock");
			G.AHardwareBuffer_release(b);
			return 2;
		}
		{
			uint32_t x, y, st = d.stride ? d.stride : 64;
			for (y = 0; y < 64; y++)
				for (x = 0; x < 64; x++) {
					uint8_t *q = (uint8_t *)addr + ((size_t)y * st + x) * 4;
					q[0] = (uint8_t)(x * 4);
					q[1] = (uint8_t)(y * 4);
					q[2] = 128;
					q[3] = 255;
				}
		}
		G.AHardwareBuffer_unlock(b, NULL);
	}
	{
		EGLint ia[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
		img = G.eglCreateImageKHR(E.dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, G.eglGetNativeClientBufferANDROID(b), ia);
	}
	if (img == EGL_NO_IMAGE_KHR) {
		set_str(why, whycap, "egl_image");
		G.AHardwareBuffer_release(b);
		return 2;
	}
	prog = make_prog(VS_, FS_TEX);
	if (!prog) {
		set_str(why, whycap, "shader");
		G.eglDestroyImageKHR(E.dpy, img);
		G.AHardwareBuffer_release(b);
		return 2;
	}
	G.glGenTextures(1, &tx);
	G.glBindTexture(GL_TEXTURE_2D, tx);
	G.glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, (GLeglImageOES)img);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
	if (G.glGetError() != 0) {
		set_str(why, whycap, "tex_target");
		goto out;
	}
	if (mode == 1) {
		G.glGenFramebuffers(1, &fbo);
		G.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
		G.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tx, 0);
		if (G.glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
			set_str(why, whycap, "fbo_incomplete");
			goto out;
		}
		G.glViewport(0, 0, 64, 64);
		G.glClearColor(0, 1, 0, 1);
		G.glClear(GL_COLOR_BUFFER_BIT);
		G.glFinish();
		G.glBindFramebuffer(GL_FRAMEBUFFER, 0);
	}
	G.glGenBuffers(1, &vbo);
	G.glBindBuffer(GL_ARRAY_BUFFER, vbo);
	G.glBufferData(GL_ARRAY_BUFFER, sizeof(quad), quad, GL_STATIC_DRAW);
	G.glViewport(0, 0, 64, 64);
	G.glClearColor(0, 0, 0, 0);
	G.glClear(GL_COLOR_BUFFER_BIT);
	G.glUseProgram(prog);
	G.glActiveTexture(GL_TEXTURE0);
	G.glBindTexture(GL_TEXTURE_2D, tx);
	G.glUniform1i(G.glGetUniformLocation(prog, "t"), 0);
	G.glEnableVertexAttribArray(0);
	G.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, NULL);
	G.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
	G.glFinish();
	G.glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
	if (mode == 0)
		rc = (px[0] >= 122 && px[0] <= 134 && px[1] >= 122 && px[1] <= 134 && px[2] >= 125 && px[2] <= 131 && px[3] == 255) ? 1 : 2;
	else
		rc = (px[0] <= 3 && px[1] >= 252 && px[2] <= 3 && px[3] >= 252) ? 1 : 2;
	if (rc != 1)
		set_str(why, whycap, "pixels");
out:
	G.glBindBuffer(GL_ARRAY_BUFFER, 0);
	if (vbo)
		G.glDeleteBuffers(1, &vbo);
	if (fbo)
		G.glDeleteFramebuffers(1, &fbo);
	G.glDeleteTextures(1, &tx);
	G.glDeleteProgram(prog);
	G.eglDestroyImageKHR(E.dpy, img);
	G.AHardwareBuffer_release(b);
	return rc;
}

static void run_ahb(void)
{
	struct gt_wl *w = &g_rep.ahb;
	char why[32] = "";
	struct gt_iter it;
	w->ran = 1;
	gt_phase_set(PH_SETUP);
	if (!egl_ready()) {
		wl_fail(w, E.err[0] ? E.err : "egl");
		return;
	}
	set_str(w->ver, sizeof(w->ver), E.ver);
	if (g_flags & 4) {
		gt_iter_begin(&it, PH_AHB_CPU);
		g_rep.ahb_cpu = ahb_variant(0, why, sizeof(why));
		gt_iter_end(&it);
		w->draws += g_rep.ahb_cpu ? 1 : 0;
		if (g_rep.ahb_cpu != 1)
			wl_fail(w, why[0] ? why : "cpu");
	}
	if (g_flags & 8) {
		why[0] = 0;
		gt_iter_begin(&it, PH_AHB_GPU);
		g_rep.ahb_gpu = ahb_variant(1, why, sizeof(why));
		gt_iter_end(&it);
		w->draws += g_rep.ahb_gpu ? 1 : 0;
		snprintf(w->extra, sizeof(w->extra), "gpu=%s", g_rep.ahb_gpu == 1 ? "ok" : (g_rep.ahb_gpu == 2 ? "bad" : "na"));
		if (g_rep.ahb_gpu != 1 && why[0] && !(g_flags & 4))
			wl_fail(w, why);
	}
	w->readback = ((g_flags & 4) ? g_rep.ahb_cpu == 1 : g_rep.ahb_gpu == 1) ? 1 : 2;
	if (!w->reason[0])
		w->ok = 1;
	else
		w->ok = 0;
}

/* ------------------------------------------------------------------ */
/* Vulkan 工作负载                                                          */
/* ------------------------------------------------------------------ */
#define VKI_LIST(X) X(vkDestroyInstance) X(vkEnumeratePhysicalDevices) X(vkGetPhysicalDeviceProperties) X(vkGetPhysicalDeviceQueueFamilyProperties) \
	X(vkGetPhysicalDeviceMemoryProperties) X(vkCreateDevice) X(vkGetDeviceProcAddr) X(vkEnumerateDeviceExtensionProperties)
#define VKD_LIST(X) X(vkDestroyDevice) X(vkGetDeviceQueue) X(vkCreateImage) X(vkDestroyImage) X(vkGetImageMemoryRequirements) X(vkAllocateMemory) \
	X(vkFreeMemory) X(vkBindImageMemory) X(vkCreateBuffer) X(vkDestroyBuffer) X(vkGetBufferMemoryRequirements) X(vkBindBufferMemory) \
	X(vkMapMemory) X(vkUnmapMemory) X(vkCreateCommandPool) X(vkDestroyCommandPool) X(vkAllocateCommandBuffers) X(vkBeginCommandBuffer) \
	X(vkEndCommandBuffer) X(vkResetCommandBuffer) X(vkCmdPipelineBarrier) X(vkCmdClearColorImage) X(vkCmdCopyImageToBuffer) X(vkQueueSubmit) \
	X(vkCreateFence) X(vkDestroyFence) X(vkWaitForFences) X(vkResetFences) X(vkCreateSemaphore) X(vkDestroySemaphore) X(vkDeviceWaitIdle)
#define VKDECL_(n) PFN_##n n;

static struct {
	VKI_LIST(VKDECL_)
	VKD_LIST(VKDECL_)
	PFN_vkSignalSemaphore vkSignalSemaphore;
	PFN_vkWaitSemaphores vkWaitSemaphores;
	VkInstance inst;
	VkPhysicalDevice pd;
	VkDevice dev;
	VkQueue q;
	uint32_t qf;
	VkPhysicalDeviceMemoryProperties mp;
	int tl_enabled;
} V;

static int vk_find_mem(uint32_t bits, VkMemoryPropertyFlags want)
{
	uint32_t i;
	for (i = 0; i < V.mp.memoryTypeCount; i++)
		if ((bits & (1u << i)) && (V.mp.memoryTypes[i].propertyFlags & want) == want)
			return (int)i;
	return -1;
}

static int vk_wait(VkFence f, uint64_t ns)
{
	VkResult r = V.vkWaitForFences(V.dev, 1, &f, VK_TRUE, ns);
	return r == VK_SUCCESS ? 0 : (r == VK_TIMEOUT ? -2 : -1);
}

static void vk_barrier(VkCommandBuffer cb, VkImage im, VkImageLayout from, VkImageLayout to, VkAccessFlags sa, VkAccessFlags da)
{
	VkImageMemoryBarrier b;
	memset(&b, 0, sizeof(b));
	b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
	b.srcAccessMask = sa;
	b.dstAccessMask = da;
	b.oldLayout = from;
	b.newLayout = to;
	b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
	b.image = im;
	b.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	b.subresourceRange.levelCount = b.subresourceRange.layerCount = 1;
	V.vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &b);
}

/* 一次「清屏 + 拷回」：iter 偶数清红、奇数清绿；sem != NULL 时队列再 signal 这个 timeline 到 semval。
 * 返回 0 ok / -1 提交失败 / -2 超时 / 1 像素不对 */
static int vk_one_(VkCommandBuffer cb, VkImage im, VkBuffer bf, VkFence fence, uint8_t *map, int iter, VkSemaphore sem, uint64_t semval, struct gt_wl *w)
{
	VkCommandBufferBeginInfo bi;
	VkClearColorValue cc;
	VkImageSubresourceRange rg;
	VkBufferImageCopy bc;
	VkSubmitInfo si;
	VkTimelineSemaphoreSubmitInfo ts;
	int rc;
	uint8_t want[4];
	memset(&bi, 0, sizeof(bi));
	bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
	bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
	memset(&cc, 0, sizeof(cc));
	cc.float32[0] = (iter & 1) ? 0.0f : 1.0f;
	cc.float32[1] = (iter & 1) ? 1.0f : 0.0f;
	cc.float32[3] = 1.0f;
	want[0] = (iter & 1) ? 0 : 255;
	want[1] = (iter & 1) ? 255 : 0;
	want[2] = 0;
	want[3] = 255;
	memset(&rg, 0, sizeof(rg));
	rg.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	rg.levelCount = rg.layerCount = 1;
	memset(&bc, 0, sizeof(bc));
	bc.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	bc.imageSubresource.layerCount = 1;
	bc.imageExtent.width = bc.imageExtent.height = 64;
	bc.imageExtent.depth = 1;
	V.vkResetCommandBuffer(cb, 0);
	if (V.vkBeginCommandBuffer(cb, &bi) != VK_SUCCESS)
		return -1;
	vk_barrier(cb, im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
	V.vkCmdClearColorImage(cb, im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &cc, 1, &rg);
	vk_barrier(cb, im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
	V.vkCmdCopyImageToBuffer(cb, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, bf, 1, &bc);
	if (V.vkEndCommandBuffer(cb) != VK_SUCCESS)
		return -1;
	memset(&si, 0, sizeof(si));
	si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
	si.commandBufferCount = 1;
	si.pCommandBuffers = &cb;
	if (sem != VK_NULL_HANDLE) {
		memset(&ts, 0, sizeof(ts));
		ts.sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO;
		ts.signalSemaphoreValueCount = 1;
		ts.pSignalSemaphoreValues = &semval;
		si.pNext = &ts;
		si.signalSemaphoreCount = 1;
		si.pSignalSemaphores = &sem;
	}
	memset(map, 0xAA, 4);
	if (V.vkQueueSubmit(V.q, 1, &si, fence) != VK_SUCCESS)
		return -1;
	w->draws++;
	rc = vk_wait(fence, 2000000000ULL);
	if (rc != 0)
		return rc;
	V.vkResetFences(V.dev, 1, &fence);
	return memcmp(map, want, 4) == 0 ? 0 : 1;
}

static void run_vk(void)
{
	struct gt_wl *w = &g_rep.vk;
	VkApplicationInfo ai;
	VkInstanceCreateInfo ici;
	VkResult r;
	uint32_t n = 0, i, nq = 0, qfn = 0, ndx = 0;
	VkPhysicalDevice pds[8];
	VkPhysicalDeviceProperties pp;
	VkQueueFamilyProperties qp[16];
	VkDeviceQueueCreateInfo qci;
	VkDeviceCreateInfo dci;
	VkPhysicalDeviceTimelineSemaphoreFeatures tlf;
	VkPhysicalDeviceFeatures2 f2;
	VkExtensionProperties exts[256];
	const char *dext[1] = { "VK_KHR_timeline_semaphore" };
	float prio = 1.0f;
	VkImage im = VK_NULL_HANDLE;
	VkBuffer bf = VK_NULL_HANDLE;
	VkDeviceMemory mi = VK_NULL_HANDLE, mb = VK_NULL_HANDLE;
	VkCommandPool pool = VK_NULL_HANDLE;
	VkCommandBuffer cb = NULL;
	VkFence fence = VK_NULL_HANDLE;
	uint8_t *map = NULL;
	struct gt_iter it;
	uint64_t pend;
	char nm[40];
	PFN_vkGetPhysicalDeviceFeatures2 gf2 = NULL;
	int started = 0, bad = 0;
	uint32_t devver;
	w->ran = 1;
	gt_phase_set(PH_SETUP);
	if (!G.have_vk) {
		wl_fail(w, "no_vulkan");
		return;
	}
	{
		PFN_vkCreateInstance ci = (PFN_vkCreateInstance)G.vkGetInstanceProcAddr(NULL, "vkCreateInstance");
		if (!ci) {
			wl_fail(w, "no_symbols");
			return;
		}
		memset(&ai, 0, sizeof(ai));
		ai.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
		ai.pApplicationName = "gputrace";
		ai.apiVersion = VK_MAKE_API_VERSION(0, 1, 2, 0);
		memset(&ici, 0, sizeof(ici));
		ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
		ici.pApplicationInfo = &ai;
		r = ci(&ici, NULL, &V.inst);
		if (r != VK_SUCCESS) {
			ai.apiVersion = VK_MAKE_API_VERSION(0, 1, 1, 0);
			r = ci(&ici, NULL, &V.inst);
		}
		if (r != VK_SUCCESS) {
			snprintf(nm, sizeof(nm), "create_instance_%d", (int)r);
			wl_fail(w, nm);
			return;
		}
	}
#define VKI_LOAD_(nn) \
	V.nn = (PFN_##nn)G.vkGetInstanceProcAddr(V.inst, #nn); \
	if (!V.nn) \
		bad++;
	VKI_LIST(VKI_LOAD_)
	if (bad) {
		wl_fail(w, "no_symbols");
		return;
	}
	V.vkEnumeratePhysicalDevices(V.inst, &n, NULL);
	if (n == 0) {
		wl_fail(w, "no_device");
		return;
	}
	if (n > 8)
		n = 8;
	V.vkEnumeratePhysicalDevices(V.inst, &n, pds);
	V.pd = pds[0];
	V.vkGetPhysicalDeviceProperties(V.pd, &pp);
	devver = pp.apiVersion;
	{
		char dn[300];
		snprintf(dn, sizeof(dn), "%s_v%u.%u", pp.deviceName, VK_API_VERSION_MAJOR(devver), VK_API_VERSION_MINOR(devver));
		tok(w->ver, sizeof(w->ver), dn);
	}
	V.vkGetPhysicalDeviceMemoryProperties(V.pd, &V.mp);
	nq = 16;
	V.vkGetPhysicalDeviceQueueFamilyProperties(V.pd, &nq, qp);
	qfn = nq;
	for (i = 0; i < qfn; i++)
		if (qp[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)
			break;
	if (i == qfn) {
		wl_fail(w, "no_gfx_queue");
		return;
	}
	V.qf = i;
	/* timeline semaphore 能力：1.2 核心或扩展 + 特性位 */
	memset(&tlf, 0, sizeof(tlf));
	tlf.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES;
	memset(&f2, 0, sizeof(f2));
	f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
	f2.pNext = &tlf;
	gf2 = (PFN_vkGetPhysicalDeviceFeatures2)G.vkGetInstanceProcAddr(V.inst, "vkGetPhysicalDeviceFeatures2");
	if (gf2 && ai.apiVersion >= VK_MAKE_API_VERSION(0, 1, 1, 0))
		gf2(V.pd, &f2);
	ndx = 256;
	V.tl_enabled = 0;
	if (tlf.timelineSemaphore) {
		if (devver >= VK_MAKE_API_VERSION(0, 1, 2, 0)) {
			V.tl_enabled = 1;
		} else if (V.vkEnumerateDeviceExtensionProperties(V.pd, NULL, &ndx, exts) == VK_SUCCESS) {
			for (i = 0; i < ndx; i++)
				if (!strcmp(exts[i].extensionName, "VK_KHR_timeline_semaphore"))
					V.tl_enabled = 2;
		}
	}
	memset(&qci, 0, sizeof(qci));
	qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
	qci.queueFamilyIndex = V.qf;
	qci.queueCount = 1;
	qci.pQueuePriorities = &prio;
	memset(&dci, 0, sizeof(dci));
	dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
	dci.queueCreateInfoCount = 1;
	dci.pQueueCreateInfos = &qci;
	if (V.tl_enabled) {
		memset(&tlf, 0, sizeof(tlf));
		tlf.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES;
		tlf.timelineSemaphore = VK_TRUE;
		dci.pNext = &tlf;
		if (V.tl_enabled == 2) {
			dci.enabledExtensionCount = 1;
			dci.ppEnabledExtensionNames = dext;
		}
	}
	r = V.vkCreateDevice(V.pd, &dci, NULL, &V.dev);
	if (r != VK_SUCCESS) {
		snprintf(nm, sizeof(nm), "create_device_%d", (int)r);
		wl_fail(w, nm);
		return;
	}
	bad = 0;
#define VKD_LOAD_(nn) \
	V.nn = (PFN_##nn)V.vkGetDeviceProcAddr(V.dev, #nn); \
	if (!V.nn) \
		bad++;
	VKD_LIST(VKD_LOAD_)
	if (bad) {
		wl_fail(w, "no_symbols");
		return;
	}
	V.vkSignalSemaphore = (PFN_vkSignalSemaphore)V.vkGetDeviceProcAddr(V.dev, "vkSignalSemaphore");
	V.vkWaitSemaphores = (PFN_vkWaitSemaphores)V.vkGetDeviceProcAddr(V.dev, "vkWaitSemaphores");
	if (!V.vkSignalSemaphore)
		V.vkSignalSemaphore = (PFN_vkSignalSemaphore)V.vkGetDeviceProcAddr(V.dev, "vkSignalSemaphoreKHR");
	if (!V.vkWaitSemaphores)
		V.vkWaitSemaphores = (PFN_vkWaitSemaphores)V.vkGetDeviceProcAddr(V.dev, "vkWaitSemaphoresKHR");
	V.vkGetDeviceQueue(V.dev, V.qf, 0, &V.q);

	gt_phase_set(PH_VK_FIRST);
	pend = nowns() + GTJ_PHASE_NS;
	started = 1;
	{
		VkImageCreateInfo ic;
		VkBufferCreateInfo bc;
		VkMemoryRequirements mr;
		VkMemoryAllocateInfo ma;
		VkCommandPoolCreateInfo pc;
		VkCommandBufferAllocateInfo ca;
		VkFenceCreateInfo fc;
		int mt;
		memset(&ic, 0, sizeof(ic));
		ic.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
		ic.imageType = VK_IMAGE_TYPE_2D;
		ic.format = VK_FORMAT_R8G8B8A8_UNORM;
		ic.extent.width = ic.extent.height = 64;
		ic.extent.depth = 1;
		ic.mipLevels = ic.arrayLayers = 1;
		ic.samples = VK_SAMPLE_COUNT_1_BIT;
		ic.tiling = VK_IMAGE_TILING_OPTIMAL;
		ic.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
		ic.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
		if (V.vkCreateImage(V.dev, &ic, NULL, &im) != VK_SUCCESS) {
			wl_fail(w, "create_image");
			goto vk_out;
		}
		V.vkGetImageMemoryRequirements(V.dev, im, &mr);
		mt = vk_find_mem(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
		if (mt < 0)
			mt = vk_find_mem(mr.memoryTypeBits, 0);
		memset(&ma, 0, sizeof(ma));
		ma.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
		ma.allocationSize = mr.size;
		ma.memoryTypeIndex = (uint32_t)(mt < 0 ? 0 : mt);
		if (V.vkAllocateMemory(V.dev, &ma, NULL, &mi) != VK_SUCCESS || V.vkBindImageMemory(V.dev, im, mi, 0) != VK_SUCCESS) {
			wl_fail(w, "image_memory");
			goto vk_out;
		}
		memset(&bc, 0, sizeof(bc));
		bc.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
		bc.size = 64 * 64 * 4;
		bc.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
		bc.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
		if (V.vkCreateBuffer(V.dev, &bc, NULL, &bf) != VK_SUCCESS) {
			wl_fail(w, "create_buffer");
			goto vk_out;
		}
		V.vkGetBufferMemoryRequirements(V.dev, bf, &mr);
		mt = vk_find_mem(mr.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
		if (mt < 0) {
			wl_fail(w, "no_host_memory");
			goto vk_out;
		}
		ma.allocationSize = mr.size;
		ma.memoryTypeIndex = (uint32_t)mt;
		if (V.vkAllocateMemory(V.dev, &ma, NULL, &mb) != VK_SUCCESS || V.vkBindBufferMemory(V.dev, bf, mb, 0) != VK_SUCCESS ||
		    V.vkMapMemory(V.dev, mb, 0, VK_WHOLE_SIZE, 0, (void **)&map) != VK_SUCCESS || !map) {
			wl_fail(w, "buffer_memory");
			goto vk_out;
		}
		memset(&pc, 0, sizeof(pc));
		pc.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
		pc.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
		pc.queueFamilyIndex = V.qf;
		if (V.vkCreateCommandPool(V.dev, &pc, NULL, &pool) != VK_SUCCESS) {
			wl_fail(w, "create_pool");
			goto vk_out;
		}
		memset(&ca, 0, sizeof(ca));
		ca.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
		ca.commandPool = pool;
		ca.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
		ca.commandBufferCount = 1;
		if (V.vkAllocateCommandBuffers(V.dev, &ca, &cb) != VK_SUCCESS) {
			wl_fail(w, "alloc_cmdbuf");
			goto vk_out;
		}
		memset(&fc, 0, sizeof(fc));
		fc.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
		if (V.vkCreateFence(V.dev, &fc, NULL, &fence) != VK_SUCCESS) {
			wl_fail(w, "create_fence");
			goto vk_out;
		}
	}
#define VK_ONE(iter_, sem_, semval_) vk_one_(cb, im, bf, fence, map, (iter_), (sem_), (semval_), w)
	{
		int rc;
		gt_iter_begin(&it, PH_VK_FIRST);
		rc = VK_ONE(0, VK_NULL_HANDLE, 0);
		gt_iter_end(&it);
		if (rc == -2) {
			wl_fail(w, "timeout");
			goto vk_out;
		}
		if (rc == -1) {
			wl_fail(w, "submit");
			goto vk_out;
		}
		if (rc == 1)
			w->readback = 2;
		else
			w->readback = 1;
	}
	for (i = 1; i <= 20 && nowns() < pend; i++) {
		int rc;
		gt_iter_begin(&it, PH_VK_ITER);
		rc = VK_ONE((int)i, VK_NULL_HANDLE, 0);
		gt_iter_end(&it);
		if (rc == -2) {
			wl_fail(w, "timeout");
			goto vk_out;
		}
		if (rc == -1) {
			wl_fail(w, "submit");
			goto vk_out;
		}
		if (rc == 1)
			w->readback = 2;
	}
	if (i <= 20) {
		wl_fail(w, "timeout");
		goto vk_out;
	}
	/* timeline：主机 signal / wait，再让 GPU 队列 signal 后主机 wait */
	if (V.tl_enabled && V.vkSignalSemaphore && V.vkWaitSemaphores) {
		VkSemaphoreTypeCreateInfo ti;
		VkSemaphoreCreateInfo si;
		VkSemaphore sem = VK_NULL_HANDLE;
		VkSemaphoreSignalInfo sg;
		VkSemaphoreWaitInfo wi;
		uint64_t val;
		memset(&ti, 0, sizeof(ti));
		ti.sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO;
		ti.semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE;
		memset(&si, 0, sizeof(si));
		si.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
		si.pNext = &ti;
		g_rep.timeline = 2;
		gt_phase_set(PH_VK_TL);
		if (V.vkCreateSemaphore(V.dev, &si, NULL, &sem) == VK_SUCCESS) {
			memset(&sg, 0, sizeof(sg));
			sg.sType = VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO;
			sg.semaphore = sem;
			sg.value = 1;
			val = 1;
			memset(&wi, 0, sizeof(wi));
			wi.sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO;
			wi.semaphoreCount = 1;
			wi.pSemaphores = &sem;
			wi.pValues = &val;
			if (V.vkSignalSemaphore(V.dev, &sg) == VK_SUCCESS && V.vkWaitSemaphores(V.dev, &wi, 1000000000ULL) == VK_SUCCESS) {
				int rc;
				gt_iter_begin(&it, PH_VK_TL);
				rc = VK_ONE(21, sem, 2);
				val = 2;
				if (rc == 0 && V.vkWaitSemaphores(V.dev, &wi, 1000000000ULL) == VK_SUCCESS)
					g_rep.timeline = 1;
				gt_iter_end(&it);
			}
			V.vkDeviceWaitIdle(V.dev);
			V.vkDestroySemaphore(V.dev, sem, NULL);
		}
	}
	if (w->readback == 1)
		w->ok = 1;
	else
		wl_fail(w, "readback");
vk_out:
	(void)started;
	if (V.dev) {
		V.vkDeviceWaitIdle(V.dev);
		if (fence)
			V.vkDestroyFence(V.dev, fence, NULL);
		if (pool)
			V.vkDestroyCommandPool(V.dev, pool, NULL);
		if (map)
			V.vkUnmapMemory(V.dev, mb);
		if (bf)
			V.vkDestroyBuffer(V.dev, bf, NULL);
		if (mb)
			V.vkFreeMemory(V.dev, mb, NULL);
		if (im)
			V.vkDestroyImage(V.dev, im, NULL);
		if (mi)
			V.vkFreeMemory(V.dev, mi, NULL);
		V.vkDestroyDevice(V.dev, NULL);
		V.dev = NULL;
	}
	if (V.inst) {
		V.vkDestroyInstance(V.inst, NULL);
		V.inst = NULL;
	}
}

#include "gputrace_g0c.h"

/* ------------------------------------------------------------------ */
/* 输出：格式化 + 写文件（只在不被追踪的线程里调：协调线程 / 看门狗）                                     */
/* ------------------------------------------------------------------ */
static void write_file(const char *name, const char *data, size_t len)
{
	char path[320];
	int fd;
	size_t off = 0;
	if (!g_outdir[0])
		return;
	snprintf(path, sizeof(path), "%s/%s", g_outdir, name);
	fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
	if (fd < 0)
		return;
	while (off < len) {
		ssize_t n = write(fd, data + off, len - off);
		if (n <= 0)
			break;
		off += (size_t)n;
	}
	close(fd);
}

/* /proc/self/maps 里 /vendor /odm /system_ext 的路径（去重、<= 400、字符白名单）-> outDir/maps-vendor.txt。
 * 等价于 G0A 在主进程里 EGL / Vulkan 初始化之后的快照，但 GL + VK + AHB 都跑过，更全。只在协调线程 / 看门狗里调。 */
static void write_maps_vendor(void)
{
	static char seen[400][160];
	static char outb[400 * 161 + 16];
	int n = 0, i;
	size_t ol = 0;
	char line[600];
	FILE *f = fopen("/proc/self/maps", "r");
	if (!f)
		return;
	while (fgets(line, sizeof(line), f)) {
		char *p = strchr(line, '/');
		size_t l, k;
		int okc = 1, dup = 0;
		if (!p)
			continue;
		l = strlen(p);
		while (l && (p[l - 1] == '\n' || p[l - 1] == ' '))
			p[--l] = 0;
		if (strncmp(p, "/vendor/", 8) && strncmp(p, "/odm/", 5) && strncmp(p, "/system_ext/", 12))
			continue;
		if (l >= sizeof(seen[0]))
			continue;
		for (k = 0; k < l; k++) {
			unsigned char c = (unsigned char)p[k];
			if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '/' || c == '_' || c == '-' || c == '+'))
				okc = 0;
		}
		if (!okc)
			continue;
		for (i = 0; i < n; i++)
			if (strcmp(seen[i], p) == 0) {
				dup = 1;
				break;
			}
		if (dup || n >= 400)
			continue;
		memcpy(seen[n], p, l + 1);
		memcpy(outb + ol, p, l);
		ol += l;
		outb[ol++] = '\n';
		n++;
	}
	fclose(f);
	write_file("maps-vendor.txt", outb, ol);
}

/* 只格式化一次；reason 非空时（timeout / watchdog / crash）填到报告里 */
static void finish_output(const char *reason)
{
	struct gt_out o;
	size_t off;
	/* 带超时拿锁：若另一个线程在 gt_format 里崩了（crash_handler 在持锁时睡死），看门狗不能跟着永远卡在这里 */
	{
		struct timespec ts;
		clock_gettime(CLOCK_REALTIME, &ts);
		ts.tv_sec += 1;
		if (pthread_mutex_timedlock(&g_fmt_mu, &ts) != 0)
			return; /* 放弃格式化；调用方（看门狗）随后照常 _exit */
	}
	if (!g_fmt_done) {
		if (reason && reason[0] && !g_rep.reason[0])
			set_str(g_rep.reason, sizeof(g_rep.reason), reason);
		g_rep.dur_ms = (long)((nowns() - g_t_start) / 1000000ULL);
		g_rep.flags = g_flags;
		memset(&o, 0, sizeof(o));
		o.buf = g_lines;
		o.cap = sizeof(g_lines);
		g_lines[0] = 0;
		if (g_mode == 1) {
			int ai;
			write_maps_vendor();
			g_g0c.flags = g_flags;
			g_g0c.proc_ok = g_rep.proc_ok;
			g_g0c.filt_ok = g_rep.filt_ok;
			g_g0c.dur_ms = g_rep.dur_ms;
			g_g0c.signr = g_rep.signr;
			g_g0c.sysnr = g_rep.sysnr;
			set_str(g_g0c.reason, sizeof(g_g0c.reason), g_rep.reason);
			set_str(g_g0c.sig, sizeof(g_g0c.sig), g_rep.sig);
			if (!g_g0c.rss_hwm_mb)
				g_g0c.rss_hwm_mb = g0c_rss_hwm_mb();
			for (ai = 0; ai < GT_NAPI; ai++)
				if (g_g0c.api[ai].ran && !g_g0c.api[ai].ok && !g_g0c.api[ai].reason[0])
					set_str(g_g0c.api[ai].reason, sizeof(g_g0c.api[ai].reason), "aborted");
			if (!(g_flags & 4)) /* 仅枚举：不输出追踪块（没装过滤器） */
				gt_format_g0c(&g_g0c);
			o.max_lines = GT_G0C_MAXLINES;
			o.max_bytes = GT_G0C_MAXBYTES;
			gt_q_flush(&o);
		} else {
			gt_format(&o, &g_rep);
		}
		off = o.len;
		write_file("trace-lines.txt", g_lines, off);
		if (off < sizeof(g_txt) / 2) {
			memcpy(g_txt, g_lines, off);
			off = gt_format_events(g_txt, sizeof(g_txt) - 1, off);
			write_file("trace.txt", g_txt, off);
		}
		g_fmt_done = 1;
	}
	pthread_mutex_unlock(&g_fmt_mu);
}

/* ------------------------------------------------------------------ */
/* 崩溃：信号处理函数不格式化，只记下来，让看门狗收尾                                                 */
/* ------------------------------------------------------------------ */
static void crash_handler(int sig, siginfo_t *si, void *uc)
{
	(void)uc;
	(void)si;
	if (!g_crashed) {
		g_rep.signr = sig;
		g_rep.sysnr = 0;
		set_str(g_rep.sig, sizeof(g_rep.sig), sig == SIGSEGV ? "SIGSEGV" : sig == SIGBUS ? "SIGBUS" : sig == SIGABRT ? "SIGABRT" : sig == SIGFPE ? "SIGFPE" : "SIGILL");
		g_crashed = 1;
	}
	for (;;)
		sleep(60); /* nanosleep 不在陷入集合里；线程停在这里，进程由看门狗 _exit */
}

static void *watchdog_main(void *arg)
{
	uint64_t t_done = 0;
	(void)arg;
	for (;;) {
		struct timespec ts = { 0, 50 * 1000000L };
		uint64_t t = nowns();
		nanosleep(&ts, NULL);
		if (g_crashed) {
			finish_output("crash");
			_exit(0);
		}
		if (g_result_ready) {
			if (!t_done)
				t_done = t;
			if (t - t_done > 5000000000ULL)
				_exit(0); /* 用完即退：过滤器卸不掉 */
		} else if (t > g_deadline + 3000000000ULL) {
			finish_output("watchdog");
			_exit(0);
		}
	}
	return NULL;
}

/* ------------------------------------------------------------------ */
/* 工作线程                                                                */
/* ------------------------------------------------------------------ */
static void *worker_main(void *arg)
{
	sigset_t ss;
	int r;
	(void)arg;
	sigemptyset(&ss);
	sigaddset(&ss, SIGSYS);
	pthread_sigmask(SIG_UNBLOCK, &ss, NULL);
	gt_phase_set(PH_SETUP);
	r = gt_install();
	if (r < 0) {
		g_rep.filt_ok = 0;
		snprintf(g_rep.reason, sizeof(g_rep.reason), "filter_%d", -r);
		g_worker_done = 1;
		for (;;)
			sleep(60);
	}
	g_rep.filt_ok = 1;
	gt_calibrate(2000);
#ifdef GT_SELFTEST
	{ /* 故障注入（host 自检用）：GT_FAULT=segv|abort|hang */
		const char *f = getenv("GT_FAULT");
		if (f && !strcmp(f, "segv"))
			*(volatile int *)0 = 1;
		else if (f && !strcmp(f, "abort"))
			abort();
		else if (f && !strcmp(f, "hang"))
			for (;;)
				sleep(60);
	}
#endif
	if (g_flags & 1)
		run_gl();
	if ((g_flags & 2) && !g_stop)
		run_vk();
	if ((g_flags & 12) && !g_stop)
		run_ahb();
	gt_phase_set(PH_SETUP);
	g_worker_done = 1;
	for (;;)
		sleep(60); /* 不退出：线程退出会 munmap 自己的栈（被陷入） */
	return NULL;
}

static void *worker_g0c(void *arg)
{
	sigset_t ss;
	int r;
	(void)arg;
	sigemptyset(&ss);
	sigaddset(&ss, SIGSYS);
	pthread_sigmask(SIG_UNBLOCK, &ss, NULL);
	gt_phase_set(PH_SETUP);
	r = gt_install();
	if (r < 0) {
		g_rep.filt_ok = 0;
		snprintf(g_rep.reason, sizeof(g_rep.reason), "filter_%d", -r);
		g_worker_done = 1;
		for (;;)
			sleep(60);
	}
	g_rep.filt_ok = 1;
	gt_calibrate(2000);
	gt_gc_enable();
#ifdef GT_SELFTEST
	{ /* host 自检：软件渲染很慢，GT_G0C_DL_MS 放宽两个 API 的墙钟截止（正式构建里没有这个口子） */
		const char *e = getenv("GT_G0C_DL_MS");
		if (e && atol(e) > 0) {
			g0c_dl_gl = g0c_dl_vk = (uint64_t)atol(e) * 1000000ULL;
		}
	}
#endif
#ifdef GT_SELFTEST
	{ /* 故障注入（host 自检用）：GT_FAULT=segv|abort|hang */
		const char *f = getenv("GT_FAULT");
		if (f && !strcmp(f, "segv"))
			*(volatile int *)0 = 1;
		else if (f && !strcmp(f, "abort"))
			abort();
		else if (f && !strcmp(f, "hang"))
			for (;;)
				sleep(60);
	}
#endif
	if (g_flags & 1)
		g0c_run_gl();
	if ((g_flags & 2) && !g_stop)
		g0c_run_vk();
	g_g0c.rss_hwm_mb = g0c_rss_hwm_mb();
	gt_phase_set(PH_SETUP);
	g_worker_done = 1;
	for (;;)
		sleep(60);
	return NULL;
}

static void install_crash_handlers(void)
{
	struct sigaction sa;
	static const int sigs[] = { SIGSEGV, SIGBUS, SIGABRT, SIGFPE, SIGILL };
	size_t i;
	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = crash_handler;
	sa.sa_flags = SA_SIGINFO;
	sigemptyset(&sa.sa_mask);
	for (i = 0; i < sizeof(sigs) / sizeof(sigs[0]); i++)
		sigaction(sigs[i], &sa, NULL);
}

static const char *run_all(const char *outdir, int budget_ms, int flags, int mode)
{
	pthread_t wd, wk;
	pthread_attr_t at;
	struct gt_out o;
	if (__atomic_exchange_n(&g_used, 1, __ATOMIC_SEQ_CST)) {
		memset(&o, 0, sizeof(o));
		o.buf = g_lines;
		o.cap = sizeof(g_lines);
		g_lines[0] = 0;
		gt_emit(&o, "SKIP", mode == 1 ? "trace.g0c.run" : "trace.real", "reason=reentry");
		return g_lines;
	}
	if (budget_ms < 3000)
		budget_ms = 3000;
	if (budget_ms > (mode == 1 ? 60000 : 40000))
		budget_ms = mode == 1 ? 60000 : 40000;
	g_budget_ms = budget_ms;
	g_mode = mode;
	g_flags = mode == 1 ? (flags & 7) : (flags & 31);
	if (mode == 1) {
		g_pbuf = 16; /* G0C：16x16 pbuffer，只为让上下文 current */
		gt_q_reset();
	}
	snprintf(g_outdir, sizeof(g_outdir), "%s", outdir ? outdir : "");
	g_t_start = nowns();
	g_deadline = g_t_start + (uint64_t)budget_ms * 1000000ULL;
	g_rep.proc_ok = 1;
	memset(&G.missing, 0, sizeof(G.missing));
	preload();
	install_crash_handlers();
	/* 独立于看门狗的保险：预算 + 12 s 后内核递 SIGALRM（默认动作 = 杀进程），不管看门狗 / 协调线程是不是卡在崩溃处理里。
	 * alarm 不在陷入集合里，过滤器装上之前就设好；这个进程里没有谁给 SIGALRM 装处理函数（显式恢复默认以防继承了忽略） */
	signal(SIGALRM, SIG_DFL);
	alarm((unsigned)(budget_ms / 1000 + 12));
	if (pthread_create(&wd, NULL, watchdog_main, NULL) != 0) {
		g_rep.proc_ok = 0;
		set_str(g_rep.reason, sizeof(g_rep.reason), "no_watchdog");
		finish_output(NULL);
		g_result_ready = 1;
		return g_lines;
	}
	pthread_detach(wd);
	if (mode == 1) {
		/* Vulkan 枚举：协调线程、过滤器之前；只用实例级函数。仅枚举模式（bit2）不保留实例 */
		if (g_flags & 6)
			g0c_vk_enum((g_flags & 2) && !(g_flags & 4));
		if (g_flags & 4) {
			finish_output(NULL);
			g_result_ready = 1;
			return g_lines;
		}
	}
	pthread_attr_init(&at);
	pthread_attr_setstacksize(&at, 2u << 20);
	if (pthread_create(&wk, &at, mode == 1 ? worker_g0c : worker_main, NULL) != 0) {
		g_rep.proc_ok = 0;
		set_str(g_rep.reason, sizeof(g_rep.reason), "no_worker");
		finish_output(NULL);
		g_result_ready = 1;
		return g_lines;
	}
	pthread_detach(wk);
	while (!g_worker_done && !g_crashed && nowns() < g_deadline) {
		struct timespec ts = { 0, 20 * 1000000L };
		nanosleep(&ts, NULL);
	}
	if (g_crashed) {
		/* 看门狗会收尾并 _exit；这里等它（最多 2 s），拿不到就自己格式化 */
		int k;
		for (k = 0; k < 40 && !g_fmt_done; k++) {
			struct timespec ts = { 0, 50 * 1000000L };
			nanosleep(&ts, NULL);
		}
		finish_output("crash");
	} else if (!g_worker_done) {
		g_stop = 1;
		finish_output("timeout");
	} else {
		finish_output(NULL);
	}
	g_result_ready = 1;
	return g_lines;
}

/* ------------------------------------------------------------------ */
/* JNI                                                                    */
/* ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL __attribute__((visibility("default"))) Java_com_xycs_vmbench_GpuTraceNative_abi(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return 2; /* 契约版本：2 = 带 runG0c */
}

JNIEXPORT jstring JNICALL __attribute__((visibility("default"))) Java_com_xycs_vmbench_GpuTraceNative_runG0c(JNIEnv *env, jclass cls, jstring outDir, jint budgetMs, jint flags)
{
	const char *od = NULL;
	const char *res;
	jstring js;
	(void)cls;
	if (outDir)
		od = (*env)->GetStringUTFChars(env, outDir, NULL);
	res = run_all(od, (int)budgetMs, (int)flags, 1);
	if (od)
		(*env)->ReleaseStringUTFChars(env, outDir, od);
	js = (*env)->NewStringUTF(env, res);
	return js;
}

JNIEXPORT jstring JNICALL __attribute__((visibility("default"))) Java_com_xycs_vmbench_GpuTraceNative_run(JNIEnv *env, jclass cls, jstring outDir, jint budgetMs, jint flags)
{
	const char *od = NULL;
	const char *res;
	jstring js;
	(void)cls;
	if (outDir)
		od = (*env)->GetStringUTFChars(env, outDir, NULL);
	res = run_all(od, (int)budgetMs, (int)flags, 0);
	if (od)
		(*env)->ReleaseStringUTFChars(env, outDir, od);
	js = (*env)->NewStringUTF(env, res);
	return js;
}
