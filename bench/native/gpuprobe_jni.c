/*
 * gpuprobe_jni.c - GPU 直通 G0A 探路：进程内探针（JNI 共享库 libgpuprobe.so）。
 *
 * 为什么在进程内：EGL / Vulkan / AHardwareBuffer 要 App 的链接器命名空间和 binder（gralloc 分配走 binder，
 * fork 后的子进程不能用）。所以这里不能用 fork 隔离，改用「专用线程 + sigsetjmp 守卫 + 备用信号栈」，
 * 守卫触发后后面所有进程内检查一律 SKIP（Java 侧另有看门狗）。唯一的一次 fork 是 ahb.kgsl_import：
 * 子进程只用 open/ioctl/mmap/munmap/write/_exit，把定长结果写回管道，格式化在父进程做。
 *
 * 全部 dlopen / dlsym，不链 -lEGL -lvulkan -landroid -lnativewindow（只链 -llog -ldl），
 * 所以 API 29 以下加载也不会因为缺符号失败；Java 侧 SDK_INT>=29 才 loadLibrary。
 *
 * JNI（package com.xycs.vmbench，类 GpuProbeNative）：
 *     static native int    abi();                                          // 返回 1（契约版本）
 *     static native String run(String outDir, int screenW, int screenH, int budgetMs);
 * run 返回纯 ASCII 文本，<=12 KiB，行格式 "G0 <PASS|FAIL|INFO|SKIP> <id> [k=v ...]"，末行 "G0 done ..."；
 * 永远不抛 Java 异常。必须在 Java 工作线程（非主线程）调用。
 *
 * 安全：
 *   - EGL 步骤只建 1x1 pbuffer + ES3 上下文、读几个字符串、销毁；不画、不 glFinish；绝不 eglTerminate
 *     （vmgfx 渲染器共享同一个 EGLDisplay）。
 *   - Vulkan 只建实例并读属性，再销毁；不 vkCreateDevice、不建队列、不提交。
 *   - kgsl 的写类操作只有 ahb.kgsl_import 里的「一次 GPUOBJ_IMPORT(DMABUF) + GPUOBJ_FREE」，
 *     且发之前过 kgsl_uapi_min.h 的禁止清单。
 *   - 隐私：不输出 /proc/self/maps 里的 /data/ 行，不输出缓冲区内容，只输出对比结果。
 *
 * 编译：aarch64-linux-android29-clang -shared -fPIC -fvisibility=hidden -O2 -s gpuprobe_jni.c -llog -ldl
 */
#define _GNU_SOURCE
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <pthread.h>
#include <setjmp.h>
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
#include <sys/system_properties.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "kgsl_uapi_min.h"

#ifdef GP_SELFTEST
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#endif

#define GP_TAG "gpuprobe"
#define GP_OUT_CAP 12288
#define GP_LINE_MAX 200

/* ------------------------------------------------------------------ */
/* 输出缓冲（<=12 KiB，单行 <=200 字节，纯 ASCII）                                       */
/* ------------------------------------------------------------------ */
static char g_buf[GP_OUT_CAP + 512];
static size_t g_len;
static int g_trunc, g_pass, g_fail, g_skip;

static void gp_tok(const char *s, char *out, size_t cap)
{
	size_t i = 0;
	if (!s)
		s = "";
	for (; *s && i + 1 < cap; s++) {
		unsigned char c = (unsigned char)*s;
		out[i++] = (c == ' ') ? '_' : ((c < 0x21 || c > 0x7e) ? '.' : (char)c);
	}
	out[i] = 0;
}

static void P(const char *status, const char *id, const char *fmt, ...)
{
	char line[GP_LINE_MAX + 56];
	int n = snprintf(line, sizeof(line), "G0 %s %s", status, id);
	size_t i;
	if (n < 0)
		return;
	if ((size_t)n >= sizeof(line))
		n = (int)sizeof(line) - 1;
	if (fmt && *fmt) {
		va_list ap;
		int m;
		line[n++] = ' ';
		va_start(ap, fmt);
		m = vsnprintf(line + n, sizeof(line) - (size_t)n, fmt, ap);
		va_end(ap);
		if (m > 0)
			n += m;
		if ((size_t)n >= sizeof(line))
			n = (int)sizeof(line) - 1;
	}
	if (n > GP_LINE_MAX)
		n = GP_LINE_MAX;
	for (i = 0; i < (size_t)n; i++)
		if ((unsigned char)line[i] < 0x20 || (unsigned char)line[i] > 0x7e)
			line[i] = '?';
	while (n > 0 && line[n - 1] == ' ')
		n--;
	if (strcmp(status, "PASS") == 0)
		g_pass++;
	else if (strcmp(status, "FAIL") == 0)
		g_fail++;
	else if (strcmp(status, "SKIP") == 0)
		g_skip++;
	if (g_len + (size_t)n + 1 > GP_OUT_CAP - 160) {
		g_trunc++;
		return;
	}
	memcpy(g_buf + g_len, line, (size_t)n);
	g_len += (size_t)n;
	g_buf[g_len++] = '\n';
	g_buf[g_len] = 0;
}

static long long gp_now_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static const char *gp_errname(int e)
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
	snprintf(b, 16, "E%d", e);
	return b;
}

/* ------------------------------------------------------------------ */
/* 进程内崩溃守卫                                                                          */
/* ------------------------------------------------------------------ */
#define GP_NSIG 6
static const int GP_SIGS[GP_NSIG] = { SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGABRT, SIGSYS };
static struct sigaction g_old[GP_NSIG];
static sigjmp_buf g_jb;
static volatile pid_t g_tid;
static volatile int g_on, g_sig, g_sysnr;
static volatile int g_tripped_run;  /* 本次 run 内触发过 */
static volatile int g_tripped_ever; /* 本进程触发过：之后的 run 一律 SKIP */
static char g_altstk[65536];
static stack_t g_old_alt;
static int g_alt_installed;

static pid_t gp_gettid(void)
{
	return (pid_t)syscall(__NR_gettid);
}

static int gp_sigidx(int sig)
{
	int i;
	for (i = 0; i < GP_NSIG; i++)
		if (GP_SIGS[i] == sig)
			return i;
	return -1;
}

static void gp_handler(int sig, siginfo_t *si, void *uc)
{
	int idx = gp_sigidx(sig);
	if (g_on && gp_gettid() == g_tid) {
		g_sig = sig;
		g_sysnr = (sig == SIGSYS && si) ? (int)si->_sifields._sigsys._syscall : -1;
		siglongjmp(g_jb, sig);
	}
	/* 不是本线程 / 不在守卫内：链到先前的处理函数（ART 的 libsigchain 在前面） */
	if (idx >= 0) {
		struct sigaction *o = &g_old[idx];
		if (o->sa_flags & SA_SIGINFO) {
			if (o->sa_sigaction) {
				o->sa_sigaction(sig, si, uc);
				return;
			}
		} else if (o->sa_handler != SIG_DFL && o->sa_handler != SIG_IGN) {
			o->sa_handler(sig);
			return;
		}
	}
	signal(sig, SIG_DFL);
	raise(sig);
}

static void gp_guard_install(void)
{
	struct sigaction sa;
	stack_t st;
	int i;
	memset(&st, 0, sizeof(st));
	st.ss_sp = g_altstk;
	st.ss_size = sizeof(g_altstk);
	st.ss_flags = 0;
	g_alt_installed = sigaltstack(&st, &g_old_alt) == 0;
	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = gp_handler;
	sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER;
	sigemptyset(&sa.sa_mask);
	for (i = 0; i < GP_NSIG; i++)
		sigaction(GP_SIGS[i], &sa, &g_old[i]);
}

static void gp_guard_remove(void)
{
	int i;
	g_on = 0;
	for (i = 0; i < GP_NSIG; i++) {
		struct sigaction cur;
		/* 只在当前处理函数还是我们自己的时才还原；别人（驱动初始化、崩溃上报）在窗口里换过就不动 */
		if (sigaction(GP_SIGS[i], NULL, &cur) == 0 && (cur.sa_flags & SA_SIGINFO) && cur.sa_sigaction == gp_handler)
			sigaction(GP_SIGS[i], &g_old[i], NULL);
	}
	if (g_alt_installed)
		sigaltstack(&g_old_alt, NULL);
	g_alt_installed = 0;
}

static const char *gp_signame(int s)
{
	switch (s) {
	case SIGSEGV: return "SIGSEGV";
	case SIGBUS: return "SIGBUS";
	case SIGILL: return "SIGILL";
	case SIGFPE: return "SIGFPE";
	case SIGABRT: return "SIGABRT";
	case SIGSYS: return "SIGSYS";
	default: return "SIG?";
	}
}

static long long g_deadline;

#ifdef GP_SELFTEST
/* 云端自检：GP_FAULT=<步骤id>:<segv|abort|sigsys> 在步骤里注入故障，证明守卫真的能拦下并继续 */
static void gp_inject(const char *kind)
{
	if (!strcmp(kind, "segv")) {
		volatile int *p = (volatile int *)0;
		*p = 1;
	} else if (!strcmp(kind, "abort")) {
		abort();
	} else if (!strcmp(kind, "sigsys")) {
		struct sock_filter f[] = {
			BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
			BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (unsigned)__NR_getppid, 0, 1),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
			BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
		};
		struct sock_fprog prog = { (unsigned short)(sizeof(f) / sizeof(f[0])), f };
		prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
		if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) == 0)
			syscall(__NR_getppid);
	}
}
#endif

/* 带守卫运行一个步骤；force=1 时即使已触发过也运行（只用于收尾） */
static void gp_step(const char *id, void (*fn)(void), int force)
{
	if (!force) {
		if (g_tripped_run) {
			P("SKIP", id, "reason=guard_tripped");
			return;
		}
		if (gp_now_ms() > g_deadline) {
			P("SKIP", id, "reason=budget");
			return;
		}
	}
	g_tid = gp_gettid();
	g_sig = 0;
	g_on = 1;
	if (sigsetjmp(g_jb, 1) == 0) {
#ifdef GP_SELFTEST
		{
			const char *f = getenv("GP_FAULT");
			size_t n = strlen(id);
			if (f && strncmp(f, id, n) == 0 && f[n] == ':')
				gp_inject(f + n + 1);
		}
#endif
		fn();
	} else {
		g_on = 0;
		if (g_sig == SIGSYS)
			P("FAIL", id, "signal=SIGSYS nr=%d", (int)g_sysnr);
		else
			P("FAIL", id, "signal=%s", gp_signame(g_sig));
		g_tripped_run = 1;
		g_tripped_ever = 1;
		__android_log_print(ANDROID_LOG_WARN, GP_TAG, "guard tripped in %s sig=%d", id, (int)g_sig);
	}
	g_on = 0;
}

/* ------------------------------------------------------------------ */
/* 运行上下文                                                                              */
/* ------------------------------------------------------------------ */
typedef int (*pf_allocate)(const AHardwareBuffer_Desc *, AHardwareBuffer **);
typedef void (*pf_release)(AHardwareBuffer *);
typedef void (*pf_describe)(const AHardwareBuffer *, AHardwareBuffer_Desc *);
typedef int (*pf_lock)(AHardwareBuffer *, uint64_t, int32_t, const ARect *, void **);
typedef int (*pf_unlock)(AHardwareBuffer *, int32_t *);
typedef int (*pf_send)(const AHardwareBuffer *, int);
typedef int (*pf_recv)(int, AHardwareBuffer **);
typedef int (*pf_issup)(const AHardwareBuffer_Desc *);
typedef int (*pf_getid)(const AHardwareBuffer *, uint64_t *);

static char g_outdir[300];
static int g_w, g_h, g_budget_ms;
static void *g_h_nw, *g_h_android;
static pf_allocate a_allocate;
static pf_release a_release;
static pf_describe a_describe;
static pf_lock a_lock;
static pf_unlock a_unlock;
static pf_send a_send;
static pf_recv a_recv;
static pf_issup a_issup;
static pf_getid a_getid;

static AHardwareBuffer *g_ahb;
static AHardwareBuffer_Desc g_desc; /* describe 的结果 */
static int g_ahb_cpu_read;          /* 分配时带了 CPU_READ_RARELY */
static int g_sv[2] = { -1, -1 };
static int g_data_fd = -1;
static int g_dmabuf_pass;
static unsigned char g_exprow[4 * 4096 + 16];
static size_t g_exprow_len;

static void gp_load_ahb(void)
{
	g_h_nw = dlopen("libnativewindow.so", RTLD_NOW | RTLD_LOCAL);
	g_h_android = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
	if (g_h_nw) {
		a_allocate = (pf_allocate)dlsym(g_h_nw, "AHardwareBuffer_allocate");
		a_release = (pf_release)dlsym(g_h_nw, "AHardwareBuffer_release");
		a_describe = (pf_describe)dlsym(g_h_nw, "AHardwareBuffer_describe");
		a_lock = (pf_lock)dlsym(g_h_nw, "AHardwareBuffer_lock");
		a_unlock = (pf_unlock)dlsym(g_h_nw, "AHardwareBuffer_unlock");
		a_send = (pf_send)dlsym(g_h_nw, "AHardwareBuffer_sendHandleToUnixSocket");
		a_recv = (pf_recv)dlsym(g_h_nw, "AHardwareBuffer_recvHandleFromUnixSocket");
		a_issup = (pf_issup)dlsym(g_h_nw, "AHardwareBuffer_isSupported");
		a_getid = (pf_getid)dlsym(g_h_nw, "AHardwareBuffer_getId");
	}
}

static int gp_have_ahb_core(void)
{
	return a_allocate && a_release && a_describe && a_lock && a_unlock && a_send && a_recv;
}

static int gp_has_word(const char *list, const char *w)
{
	size_t n = strlen(w);
	const char *p = list;
	if (!list)
		return 0;
	while ((p = strstr(p, w)) != NULL) {
		int before = (p == list) || p[-1] == ' ';
		int after = p[n] == 0 || p[n] == ' ';
		if (before && after)
			return 1;
		p += n;
	}
	return 0;
}

/* ------------------------------------------------------------------ */
/* jni.env                                                                                */
/* ------------------------------------------------------------------ */
static void step_env(void)
{
	char sdk[PROP_VALUE_MAX + 4] = "?";
	char t[PROP_VALUE_MAX + 4];
	if (__system_property_get("ro.build.version.sdk", sdk) <= 0)
		strcpy(sdk, "?");
	gp_tok(sdk, t, sizeof(t));
	P("INFO", "jni.env", "sdk=%s abi=arm64-v8a screen=%dx%d", t, g_w, g_h);
}

/* ------------------------------------------------------------------ */
/* egl.info + egl.ext                                                                      */
/* ------------------------------------------------------------------ */
typedef EGLDisplay (*pf_eglGetDisplay)(EGLNativeDisplayType);
typedef EGLBoolean (*pf_eglInitialize)(EGLDisplay, EGLint *, EGLint *);
typedef const char *(*pf_eglQueryString)(EGLDisplay, EGLint);
typedef EGLBoolean (*pf_eglChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
typedef EGLSurface (*pf_eglCreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
typedef EGLContext (*pf_eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
typedef EGLBoolean (*pf_eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
typedef EGLBoolean (*pf_eglDestroyContext)(EGLDisplay, EGLContext);
typedef EGLBoolean (*pf_eglDestroySurface)(EGLDisplay, EGLSurface);
typedef EGLContext (*pf_eglGetCurrentContext)(void);
typedef EGLDisplay (*pf_eglGetCurrentDisplay)(void);
typedef EGLSurface (*pf_eglGetCurrentSurface)(EGLint);
typedef EGLint (*pf_eglGetError)(void);
typedef const GLubyte *(*pf_glGetString)(GLenum);
typedef void (*pf_glGetIntegerv)(GLenum, GLint *);

static void gp_write_ext_file(const char *client, const char *display)
{
	char path[340];
	FILE *f;
	size_t n;
	if (!g_outdir[0])
		return;
	snprintf(path, sizeof(path), "%s/egl-ext.txt", g_outdir);
	f = fopen(path, "w");
	if (!f)
		return;
	fputs("# client extensions\n", f);
	if (client) {
		n = strlen(client);
		fwrite(client, 1, n > 30000 ? 30000 : n, f);
	}
	fputs("\n# display extensions\n", f);
	if (display) {
		n = strlen(display);
		fwrite(display, 1, n > 30000 ? 30000 : n, f);
	}
	fputs("\n", f);
	fclose(f);
}

static void step_egl(void)
{
	void *h = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
	void *hg = dlopen("libGLESv3.so", RTLD_NOW | RTLD_LOCAL);
	pf_eglGetDisplay GetDisplay;
	pf_eglInitialize Initialize;
	pf_eglQueryString QueryString;
	pf_eglChooseConfig ChooseConfig;
	pf_eglCreatePbufferSurface CreatePbuffer;
	pf_eglCreateContext CreateContext;
	pf_eglMakeCurrent MakeCurrent;
	pf_eglDestroyContext DestroyContext;
	pf_eglDestroySurface DestroySurface;
	pf_eglGetCurrentContext GetCurrentContext;
	pf_eglGetCurrentDisplay GetCurrentDisplay;
	pf_eglGetCurrentSurface GetCurrentSurface;
	pf_eglGetError GetError;
	pf_glGetString glGetString_;
	pf_glGetIntegerv glGetIntegerv_;
	EGLDisplay dpy, sdpy;
	EGLContext sctx, ctx = EGL_NO_CONTEXT;
	EGLSurface sdraw, sread, surf = EGL_NO_SURFACE;
	EGLConfig cfg;
	EGLint maj = 0, min = 0, ncfg = 0;
	const char *cext, *dext, *ver, *vendor;
	char t1[64], t2[64], t3[64], t4[64];
	int es32 = 0, extn = 0, made = 0;
	GLint maxtex = 0;
	const char *glver = NULL, *glren = NULL, *glven = NULL, *glext = NULL;

	if (!hg)
		hg = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
	if (!h || !hg) {
		P("FAIL", "egl.info", "stage=dlopen egl=%d gles=%d", h != NULL, hg != NULL);
		return;
	}
	GetDisplay = (pf_eglGetDisplay)dlsym(h, "eglGetDisplay");
	Initialize = (pf_eglInitialize)dlsym(h, "eglInitialize");
	QueryString = (pf_eglQueryString)dlsym(h, "eglQueryString");
	ChooseConfig = (pf_eglChooseConfig)dlsym(h, "eglChooseConfig");
	CreatePbuffer = (pf_eglCreatePbufferSurface)dlsym(h, "eglCreatePbufferSurface");
	CreateContext = (pf_eglCreateContext)dlsym(h, "eglCreateContext");
	MakeCurrent = (pf_eglMakeCurrent)dlsym(h, "eglMakeCurrent");
	DestroyContext = (pf_eglDestroyContext)dlsym(h, "eglDestroyContext");
	DestroySurface = (pf_eglDestroySurface)dlsym(h, "eglDestroySurface");
	GetCurrentContext = (pf_eglGetCurrentContext)dlsym(h, "eglGetCurrentContext");
	GetCurrentDisplay = (pf_eglGetCurrentDisplay)dlsym(h, "eglGetCurrentDisplay");
	GetCurrentSurface = (pf_eglGetCurrentSurface)dlsym(h, "eglGetCurrentSurface");
	GetError = (pf_eglGetError)dlsym(h, "eglGetError");
	glGetString_ = (pf_glGetString)dlsym(hg, "glGetString");
	glGetIntegerv_ = (pf_glGetIntegerv)dlsym(hg, "glGetIntegerv");
	if (!GetDisplay || !Initialize || !QueryString || !ChooseConfig || !CreatePbuffer || !CreateContext || !MakeCurrent ||
	    !DestroyContext || !DestroySurface || !GetCurrentContext || !GetCurrentDisplay || !GetCurrentSurface || !GetError ||
	    !glGetString_ || !glGetIntegerv_) {
		P("FAIL", "egl.info", "stage=dlsym");
		return;
	}
	/* 保存调用前的 current（Java 工作线程通常没有），结束时还原 */
	sctx = GetCurrentContext();
	sdpy = GetCurrentDisplay();
	sdraw = GetCurrentSurface(EGL_DRAW);
	sread = GetCurrentSurface(EGL_READ);

	dpy = GetDisplay(EGL_DEFAULT_DISPLAY);
	if (dpy == EGL_NO_DISPLAY) {
		P("FAIL", "egl.info", "stage=getdisplay err=0x%x", (unsigned)GetError());
		return;
	}
	/* 不 eglTerminate：同进程的 vmgfx 渲染器共享这个 display；initialize 引用计数泄 1 无害 */
	if (!Initialize(dpy, &maj, &min)) {
		P("FAIL", "egl.info", "stage=initialize err=0x%x", (unsigned)GetError());
		return;
	}
	cext = QueryString(EGL_NO_DISPLAY, EGL_EXTENSIONS);
	dext = QueryString(dpy, EGL_EXTENSIONS);
	ver = QueryString(dpy, EGL_VERSION);
	vendor = QueryString(dpy, EGL_VENDOR);
	gp_write_ext_file(cext, dext);
	{
		P("INFO", "egl.ext",
		  "native_fence_sync=%d wait_sync=%d get_native_client_buffer=%d image_native_buffer=%d",
		  gp_has_word(dext, "EGL_ANDROID_native_fence_sync"), gp_has_word(dext, "EGL_KHR_wait_sync"),
		  gp_has_word(dext, "EGL_ANDROID_get_native_client_buffer"), gp_has_word(dext, "EGL_ANDROID_image_native_buffer"));
		P("INFO", "egl.ext", "dma_buf_import=%d dma_buf_modifiers=%d fence_sync=%d surfaceless=%d",
		  gp_has_word(dext, "EGL_EXT_image_dma_buf_import"), gp_has_word(dext, "EGL_EXT_image_dma_buf_import_modifiers"),
		  gp_has_word(dext, "EGL_KHR_fence_sync"), gp_has_word(dext, "EGL_KHR_surfaceless_context"));
	}
	{
		const EGLint ca[] = { EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, 0x40 /* ES3 */, EGL_RED_SIZE, 8,
				      EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
		const EGLint pa[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
		const EGLint xa[] = { 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, 3, EGL_NONE };
		if (!ChooseConfig(dpy, ca, &cfg, 1, &ncfg) || ncfg < 1) {
			P("FAIL", "egl.info", "stage=choosecfg err=0x%x egl=%d.%d", (unsigned)GetError(), (int)maj, (int)min);
			return;
		}
		surf = CreatePbuffer(dpy, cfg, pa);
		if (surf == EGL_NO_SURFACE) {
			P("FAIL", "egl.info", "stage=pbuffer err=0x%x", (unsigned)GetError());
			return;
		}
		ctx = CreateContext(dpy, cfg, EGL_NO_CONTEXT, xa);
		if (ctx == EGL_NO_CONTEXT) {
			P("FAIL", "egl.info", "stage=ctx err=0x%x", (unsigned)GetError());
			DestroySurface(dpy, surf);
			return;
		}
	}
	made = MakeCurrent(dpy, surf, surf, ctx);
	if (!made) {
		P("FAIL", "egl.info", "stage=makecurrent err=0x%x", (unsigned)GetError());
	} else {
		/* 只读字符串，不画、不 glFinish、不 glClear */
		glver = (const char *)glGetString_(GL_VERSION);
		glren = (const char *)glGetString_(GL_RENDERER);
		glven = (const char *)glGetString_(GL_VENDOR);
		glext = (const char *)glGetString_(GL_EXTENSIONS);
		glGetIntegerv_(GL_MAX_TEXTURE_SIZE, &maxtex);
		es32 = glver && strstr(glver, "OpenGL ES 3.2") != NULL;
		if (glext) {
			const char *p;
			extn = glext[0] ? 1 : 0;
			for (p = glext; *p; p++)
				if (*p == ' ' && p[1])
					extn++;
		}
		gp_tok(ver, t1, sizeof(t1));
		gp_tok(vendor, t2, sizeof(t2));
		gp_tok(glven, t3, sizeof(t3));
		P(glver ? "PASS" : "FAIL", "egl.info", "egl=%d.%d display_vendor=%.40s client_vendor=%.40s es32=%d maxtex=%d gl_ext_n=%d", (int)maj,
		  (int)min, t2, t3, es32, (int)maxtex, extn);
		gp_tok(glver, t1, sizeof(t1));
		gp_tok(glren, t4, sizeof(t4));
		P("INFO", "egl.info", "gl_version=%.60s renderer=%.60s", t1, t4);
	}
	/* 收尾：销毁并还原调用前的 current */
	MakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
	DestroyContext(dpy, ctx);
	DestroySurface(dpy, surf);
	if (sctx != EGL_NO_CONTEXT && sdpy != EGL_NO_DISPLAY)
		MakeCurrent(sdpy, sdraw, sread, sctx);
}

/* ------------------------------------------------------------------ */
/* vk.info + vk.ext：只建实例、读属性、销毁                                                  */
/* ------------------------------------------------------------------ */
static void step_vk(void)
{
	void *h = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
	PFN_vkGetInstanceProcAddr gipa;
	PFN_vkEnumerateInstanceVersion enumver;
	PFN_vkCreateInstance createinst;
	PFN_vkDestroyInstance destroyinst;
	PFN_vkEnumeratePhysicalDevices enumpd;
	PFN_vkGetPhysicalDeviceProperties getprops;
	PFN_vkGetPhysicalDeviceMemoryProperties getmem;
	PFN_vkEnumerateDeviceExtensionProperties enumext;
	uint32_t ver = VK_API_VERSION_1_0, ndev = 0, i;
	VkInstance inst = VK_NULL_HANDLE;
	VkInstanceCreateInfo ici;
	VkApplicationInfo ai;
	VkResult r;
	VkPhysicalDevice pds[4];
	VkPhysicalDeviceProperties *pp;
	VkPhysicalDeviceMemoryProperties *mp;
	char name[72], heaps[96];
	size_t hl = 0;

	if (!h) {
		P("FAIL", "vk.info", "stage=dlopen");
		return;
	}
	gipa = (PFN_vkGetInstanceProcAddr)dlsym(h, "vkGetInstanceProcAddr");
	if (!gipa) {
		P("FAIL", "vk.info", "stage=dlsym");
		return;
	}
	enumver = (PFN_vkEnumerateInstanceVersion)gipa(VK_NULL_HANDLE, "vkEnumerateInstanceVersion");
	if (enumver)
		enumver(&ver);
	createinst = (PFN_vkCreateInstance)gipa(VK_NULL_HANDLE, "vkCreateInstance");
	if (!createinst) {
		P("FAIL", "vk.info", "stage=createinst_sym");
		return;
	}
	memset(&ai, 0, sizeof(ai));
	ai.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
	ai.pApplicationName = "g0probe";
	ai.apiVersion = ver >= VK_API_VERSION_1_1 ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0;
	memset(&ici, 0, sizeof(ici));
	ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
	ici.pApplicationInfo = &ai;
	r = createinst(&ici, NULL, &inst);
	if (r != VK_SUCCESS || !inst) {
		P("FAIL", "vk.info", "stage=createinst vkresult=%d inst=%u.%u.%u", (int)r, VK_API_VERSION_MAJOR(ver), VK_API_VERSION_MINOR(ver),
		  VK_API_VERSION_PATCH(ver));
		return;
	}
	destroyinst = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
	enumpd = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
	getprops = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
	getmem = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(inst, "vkGetPhysicalDeviceMemoryProperties");
	enumext = (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");
	if (!destroyinst || !enumpd || !getprops || !getmem || !enumext) {
		P("FAIL", "vk.info", "stage=sym");
		if (destroyinst)
			destroyinst(inst, NULL);
		return;
	}
	ndev = 4;
	r = enumpd(inst, &ndev, pds);
	if ((r != VK_SUCCESS && r != VK_INCOMPLETE) || ndev == 0) {
		P("FAIL", "vk.info", "stage=enumpd vkresult=%d n=%u inst=%u.%u.%u", (int)r, ndev, VK_API_VERSION_MAJOR(ver),
		  VK_API_VERSION_MINOR(ver), VK_API_VERSION_PATCH(ver));
		destroyinst(inst, NULL);
		return;
	}
	pp = (VkPhysicalDeviceProperties *)calloc(1, sizeof(*pp));
	mp = (VkPhysicalDeviceMemoryProperties *)calloc(1, sizeof(*mp));
	if (pp && mp) {
		uint32_t en = 0, got;
		getprops(pds[0], pp);
		getmem(pds[0], mp);
		gp_tok(pp->deviceName, name, sizeof(name));
		heaps[0] = 0;
		for (i = 0; i < mp->memoryHeapCount && i < 8; i++)
			hl += (size_t)snprintf(heaps + hl, sizeof(heaps) - hl, "%s%llu", i ? "," : "", (unsigned long long)(mp->memoryHeaps[i].size >> 20));
		P("PASS", "vk.info", "inst=%u.%u.%u dev=%.48s api=%u.%u.%u ndev=%u", VK_API_VERSION_MAJOR(ver), VK_API_VERSION_MINOR(ver),
		  VK_API_VERSION_PATCH(ver), name, VK_API_VERSION_MAJOR(pp->apiVersion), VK_API_VERSION_MINOR(pp->apiVersion),
		  VK_API_VERSION_PATCH(pp->apiVersion), ndev);
		P("INFO", "vk.info", "drv=0x%x vendor=0x%x device_id=0x%x heap_mb=%.60s", pp->driverVersion, pp->vendorID, pp->deviceID, heaps);
		if (enumext(pds[0], NULL, &en, NULL) == VK_SUCCESS && en > 0 && en <= 1024) {
			VkExtensionProperties *ex = (VkExtensionProperties *)calloc(en, sizeof(*ex));
			if (ex) {
				static const char *const W[] = { "VK_ANDROID_external_memory_android_hardware_buffer", "VK_EXT_external_memory_dma_buf",
								 "VK_KHR_external_fence_fd", "VK_KHR_external_semaphore_fd",
								 "VK_KHR_timeline_semaphore", "VK_EXT_image_drm_format_modifier" };
				int has[6] = { 0 }, k;
				got = en;
				if (enumext(pds[0], NULL, &got, ex) == VK_SUCCESS || got > 0) {
					for (i = 0; i < got && i < en; i++)
						for (k = 0; k < 6; k++)
							if (strcmp(ex[i].extensionName, W[k]) == 0)
								has[k] = 1;
				}
				P("INFO", "vk.ext", "ahb=%d dma_buf=%d fence_fd=%d sem_fd=%d timeline=%d drm_modifier=%d ext_n=%u", has[0], has[1], has[2],
				  has[3], has[4], has[5], got);
				free(ex);
			}
		}
	} else {
		P("FAIL", "vk.info", "stage=alloc");
	}
	free(pp);
	free(mp);
	destroyinst(inst, NULL);
}

/* ------------------------------------------------------------------ */
/* asurf.api：只记有无，不调用                                                              */
/* ------------------------------------------------------------------ */
static int gp_hassym(const char *s)
{
	if (g_h_android && dlsym(g_h_android, s))
		return 1;
	if (g_h_nw && dlsym(g_h_nw, s))
		return 1;
	return 0;
}

static void step_asurf(void)
{
	int cfw = gp_hassym("ASurfaceControl_createFromWindow");
	int sb = gp_hassym("ASurfaceTransaction_setBuffer");
	int sbr = gp_hassym("ASurfaceTransaction_setBufferWithRelease");
	int soc = gp_hassym("ASurfaceTransaction_setOnComplete");
	int sfr = gp_hassym("ASurfaceTransaction_setFrameRate");
	P(cfw && sb ? "PASS" : "FAIL", "asurf.api", "createFromWindow=%d setBuffer=%d setBufferWithRelease=%d setOnComplete=%d setFrameRate=%d", cfw, sb,
	  sbr, soc, sfr);
	P("INFO", "asurf.api", "setEnableBackPressure=%d setDesiredPresentTime=%d setFrameTimeline=%d postVsyncCallback=%d ahb_isSupported=%d ahb_getId=%d adpf_createSession=%d",
	  gp_hassym("ASurfaceTransaction_setEnableBackPressure"), gp_hassym("ASurfaceTransaction_setDesiredPresentTime"),
	  gp_hassym("ASurfaceTransaction_setFrameTimeline"), gp_hassym("AChoreographer_postVsyncCallback"),
	  gp_hassym("AHardwareBuffer_isSupported"), gp_hassym("AHardwareBuffer_getId"), gp_hassym("APerformanceHint_createSession"));
}

/* ------------------------------------------------------------------ */
/* ahb.support                                                                             */
/* ------------------------------------------------------------------ */
static void step_ahb_support(void)
{
	static const struct {
		const char *key;
		uint32_t fmt;
	} F[] = { { "rgba8888", AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM }, { "rgbx8888", AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM },
		  { "rgb565", AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM },     { "fp16", AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT },
		  { "rgb10a2", AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM }, { "ycbcr", AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420 },
		  { "blob", AHARDWAREBUFFER_FORMAT_BLOB } };
	const uint64_t U0 = AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
	const uint64_t U1 = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
	const uint64_t U2 = U1 | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
	char line[190];
	size_t i, n = 0;
	if (!a_issup) {
		P("SKIP", "ahb.support", "reason=no_isSupported");
		return;
	}
	for (i = 0; i < sizeof(F) / sizeof(F[0]); i++) {
		AHardwareBuffer_Desc d;
		char c[4] = { '-', '-', '-', 0 };
		memset(&d, 0, sizeof(d));
		d.width = F[i].fmt == AHARDWAREBUFFER_FORMAT_BLOB ? 4096 : 64;
		d.height = F[i].fmt == AHARDWAREBUFFER_FORMAT_BLOB ? 1 : 64;
		d.layers = 1;
		d.format = F[i].fmt;
		d.usage = U0;
		if (a_issup(&d))
			c[0] = 'C';
		d.usage = U1;
		if (a_issup(&d))
			c[1] = 'G';
		d.usage = U2;
		if (a_issup(&d))
			c[2] = 'O';
		n += (size_t)snprintf(line + n, sizeof(line) - n, "%s%s=%s", n ? " " : "", F[i].key, c);
	}
	P("INFO", "ahb.support", "%s", line);
}

/* ------------------------------------------------------------------ */
/* ahb.alloc：屏幕大小 RGBA8888，写渐变                                                      */
/* ------------------------------------------------------------------ */
static void step_ahb_alloc(void)
{
	AHardwareBuffer_Desc d;
	uint64_t usage_try[3];
	int i, r = -1, overlay = 0, cpu_read = 0, lk;
	void *addr = NULL;
	uint32_t y, x, w, h;
	uint64_t id = 0;
	int have_id = 0;

	if (!gp_have_ahb_core()) {
		P("SKIP", "ahb.alloc", "reason=no_symbols");
		return;
	}
	w = (uint32_t)g_w;
	h = (uint32_t)g_h;
	if (w < 320)
		w = 320;
	if (w > 4096)
		w = 4096;
	if (h < 320)
		h = 320;
	if (h > 4096)
		h = 4096;
	/* 先带 CPU_READ_RARELY（为了 ahb.roundtrip 能读回比较），失败再按计划里的用途 */
	usage_try[0] = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
		       AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY | AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
	usage_try[1] = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
		       AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY;
	usage_try[2] = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY;
	for (i = 0; i < 3 && r != 0; i++) {
		memset(&d, 0, sizeof(d));
		d.width = w;
		d.height = h;
		d.layers = 1;
		d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
		d.usage = usage_try[i];
		r = a_allocate(&d, &g_ahb);
		if (r != 0)
			g_ahb = NULL;
		else {
			overlay = i < 2;
			cpu_read = i == 0;
		}
	}
	if (r != 0 || !g_ahb) {
		P("FAIL", "ahb.alloc", "stage=allocate err=%d w=%u h=%u", r, w, h);
		return;
	}
	a_describe(g_ahb, &g_desc);
	g_ahb_cpu_read = cpu_read;
	if (a_getid && a_getid(g_ahb, &id) == 0)
		have_id = 1;
	/* 期望的第一行（y=0）：RGBA = (x*255/w, 0, 128, 255) */
	g_exprow_len = (size_t)g_desc.width * 4;
	if (g_exprow_len > sizeof(g_exprow))
		g_exprow_len = sizeof(g_exprow);
	for (x = 0; x < g_desc.width && (size_t)x * 4 + 3 < g_exprow_len; x++) {
		g_exprow[x * 4 + 0] = (unsigned char)((uint64_t)x * 255 / g_desc.width);
		g_exprow[x * 4 + 1] = 0;
		g_exprow[x * 4 + 2] = 128;
		g_exprow[x * 4 + 3] = 255;
	}
	lk = a_lock(g_ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY, -1, NULL, &addr);
	if (lk != 0 || !addr) {
		P("FAIL", "ahb.alloc", "stage=lock err=%d w=%u h=%u stride=%u", lk, g_desc.width, g_desc.height, g_desc.stride);
		return;
	}
	for (y = 0; y < g_desc.height; y++) {
		unsigned char *row = (unsigned char *)addr + (size_t)y * g_desc.stride * 4;
		for (x = 0; x < g_desc.width; x++) {
			row[x * 4 + 0] = (unsigned char)((uint64_t)x * 255 / g_desc.width);
			row[x * 4 + 1] = (unsigned char)((uint64_t)y * 255 / g_desc.height);
			row[x * 4 + 2] = 128;
			row[x * 4 + 3] = 255;
		}
	}
	/* 第一行 G 通道按 y=0 写成 0，所以与 g_exprow 一致 */
	lk = a_unlock(g_ahb, NULL);
	if (lk != 0) {
		P("FAIL", "ahb.alloc", "stage=unlock err=%d", lk);
		return;
	}
	if (have_id)
		P("PASS", "ahb.alloc", "w=%u h=%u stride=%u pitch_eq=%d overlay=%d cpu_read=%d id=%llu", g_desc.width, g_desc.height, g_desc.stride,
		  g_desc.stride == g_desc.width, overlay, cpu_read, (unsigned long long)id);
	else
		P("PASS", "ahb.alloc", "w=%u h=%u stride=%u pitch_eq=%d overlay=%d cpu_read=%d", g_desc.width, g_desc.height, g_desc.stride,
		  g_desc.stride == g_desc.width, overlay, cpu_read);
}

/* ------------------------------------------------------------------ */
/* ahb.dmabuf：导出 dma-buf fd，mmap 对比首行                                                */
/* ------------------------------------------------------------------ */
static void gp_magic(int32_t v, char *out, size_t cap)
{
	unsigned char c[4];
	int i, ok = 1;
	c[0] = (unsigned char)(v >> 24);
	c[1] = (unsigned char)(v >> 16);
	c[2] = (unsigned char)(v >> 8);
	c[3] = (unsigned char)v;
	for (i = 0; i < 4; i++)
		if (c[i] < 0x21 || c[i] > 0x7e)
			ok = 0;
	if (ok)
		snprintf(out, cap, "%c%c%c%c", c[0], c[1], c[2], c[3]);
	else
		snprintf(out, cap, "0x%08x", (unsigned)v);
}

/* dma-buf 步骤用到的 fd 和映射放全局：步骤被守卫打断时 step_cleanup 也能关掉、解掉 */
static int g_fds[8], g_nfds;
static void *g_cur_map;
static size_t g_cur_maplen;

static void step_ahb_dmabuf(void)
{
	char payload[4096];
	char ctl[CMSG_SPACE(8 * sizeof(int))];
	struct iovec iov;
	struct msghdr mh;
	struct cmsghdr *cm;
	int *fds = g_fds, nfds = 0, i, row_match_any = 0, first_map_fd = -1, match_fd = -1;
	ssize_t pl;
	char magic[16] = "none";
	int hdr_fds = -1, hdr_ints = -1;
	const char *syncres = "na";
	char fd0_dmabuf = 0;
	long long fd0_size = -1;
	int ctrunc = 0;
	struct timeval tv = { 2, 0 };

	if (!g_ahb || !gp_have_ahb_core()) {
		P("SKIP", "ahb.dmabuf", "reason=no_ahb");
		return;
	}
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, g_sv) != 0) {
		g_sv[0] = g_sv[1] = -1;
		P("FAIL", "ahb.dmabuf", "stage=socketpair err=%s", gp_errname(errno));
		return;
	}
	setsockopt(g_sv[0], SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
	setsockopt(g_sv[1], SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
	i = a_send(g_ahb, g_sv[0]);
	if (i != 0) {
		P("FAIL", "ahb.dmabuf", "stage=send err=%d", i);
		return;
	}
	memset(&mh, 0, sizeof(mh));
	iov.iov_base = payload;
	iov.iov_len = sizeof(payload);
	mh.msg_iov = &iov;
	mh.msg_iovlen = 1;
	mh.msg_control = ctl;
	mh.msg_controllen = sizeof(ctl);
	pl = recvmsg(g_sv[1], &mh, MSG_CMSG_CLOEXEC);
	if (pl < 0) {
		P("FAIL", "ahb.dmabuf", "stage=recv err=%s", gp_errname(errno));
		return;
	}
	ctrunc = (mh.msg_flags & MSG_CTRUNC) != 0;
	for (cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm))
		if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
			size_t cnt = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
			size_t k;
			for (k = 0; k < cnt && nfds < 8; k++)
				memcpy(&fds[nfds++], CMSG_DATA(cm) + k * sizeof(int), sizeof(int));
		}
	g_nfds = nfds;
	if (pl >= 16) {
		int32_t v[4];
		memcpy(v, payload, 16);
		gp_magic(v[0], magic, sizeof(magic));
		if (pl >= 48 && v[0] == 0x47423031 /* 'GB01' */) {
			int32_t h2[2];
			memcpy(h2, payload + 40, 8);
			hdr_fds = h2[0];
			hdr_ints = h2[1];
		}
	}
	for (i = 0; i < nfds; i++) {
		struct stat st;
		char lp[48], target[96];
		ssize_t tl;
		off_t sz;
		int isdma = 0, matched = 0, mapped = 0;
		memset(target, 0, sizeof(target));
		snprintf(lp, sizeof(lp), "/proc/self/fd/%d", fds[i]);
		tl = readlink(lp, target, sizeof(target) - 1);
		if (tl > 0)
			isdma = strstr(target, "dmabuf") != NULL;
		if (fstat(fds[i], &st) != 0)
			st.st_size = 0;
		sz = lseek(fds[i], 0, SEEK_END);
		lseek(fds[i], 0, SEEK_SET);
		if (i == 0) {
			fd0_dmabuf = (char)isdma;
			fd0_size = sz;
		}
		if (sz > 0 && (size_t)sz >= g_exprow_len && sz <= (64LL << 20)) {
			void *m = mmap(NULL, (size_t)sz, PROT_READ, MAP_SHARED, fds[i], 0);
			if (m != MAP_FAILED) {
				struct dma_buf_sync s;
				g_cur_map = m;
				g_cur_maplen = (size_t)sz;
				mapped = 1;
				s.flags = DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ;
				if (ioctl(fds[i], DMA_BUF_IOCTL_SYNC, &s) == 0)
					syncres = "ok";
				else
					syncres = gp_errname(errno);
				matched = memcmp(m, g_exprow, g_exprow_len) == 0;
				s.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ;
				ioctl(fds[i], DMA_BUF_IOCTL_SYNC, &s);
				munmap(m, (size_t)sz);
				g_cur_map = NULL;
			}
		}
		if (mapped && first_map_fd < 0)
			first_map_fd = i;
		if (matched && match_fd < 0)
			match_fd = i;
		if (matched)
			row_match_any = 1;
	}
	/* 记下数据 fd（dup 一份留给 ahb.kgsl_import），其余全部 close */
	{
		int pick = match_fd >= 0 ? match_fd : first_map_fd;
		if (pick >= 0)
			g_data_fd = fcntl(fds[pick], F_DUPFD_CLOEXEC, 3);
		for (i = 0; i < nfds; i++)
			close(fds[i]);
		g_nfds = 0;
	}
	g_dmabuf_pass = row_match_any;
	P(row_match_any ? "PASS" : "FAIL", "ahb.dmabuf", "fds=%d hdr_fds=%d hdr_ints=%d magic=%s payload=%d fd0_dmabuf=%d fd0_size=%lld row_match=%d sync=%s%s", nfds,
	  hdr_fds, hdr_ints, magic, (int)pl, (int)fd0_dmabuf, fd0_size, row_match_any, syncres, ctrunc ? " ctrunc=1" : "");
}

/* ------------------------------------------------------------------ */
/* ahb.roundtrip：再发一次，收回成新 AHardwareBuffer，对比描述 / id / 内容                     */
/* ------------------------------------------------------------------ */
static void step_ahb_roundtrip(void)
{
	AHardwareBuffer *b2 = NULL;
	AHardwareBuffer_Desc d2;
	int r, same_desc, same_id = -1, content = -1;
	uint64_t id1 = 0, id2 = 0;

	if (!g_ahb || g_sv[0] < 0 || !gp_have_ahb_core()) {
		P("SKIP", "ahb.roundtrip", "reason=no_ahb");
		return;
	}
	r = a_send(g_ahb, g_sv[0]);
	if (r != 0) {
		P("FAIL", "ahb.roundtrip", "stage=send err=%d", r);
		return;
	}
	r = a_recv(g_sv[1], &b2);
	if (r != 0 || !b2) {
		P("FAIL", "ahb.roundtrip", "stage=recv err=%d", r);
		return;
	}
	memset(&d2, 0, sizeof(d2));
	a_describe(b2, &d2);
	same_desc = d2.width == g_desc.width && d2.height == g_desc.height && d2.layers == g_desc.layers && d2.format == g_desc.format &&
		    d2.usage == g_desc.usage && d2.stride == g_desc.stride;
	if (a_getid && a_getid(g_ahb, &id1) == 0 && a_getid(b2, &id2) == 0)
		same_id = id1 == id2;
	if (g_ahb_cpu_read) {
		void *addr = NULL;
		if (a_lock(b2, AHARDWAREBUFFER_USAGE_CPU_READ_RARELY, -1, NULL, &addr) == 0 && addr) {
			content = memcmp(addr, g_exprow, g_exprow_len) == 0;
			a_unlock(b2, NULL);
		} else
			content = 0;
	}
	a_release(b2);
	{
		char sid[8], sc[8];
		snprintf(sid, sizeof(sid), same_id < 0 ? "na" : (same_id ? "1" : "0"));
		snprintf(sc, sizeof(sc), content < 0 ? "na" : (content ? "1" : "0"));
		P(same_desc && same_id != 0 && content != 0 ? "PASS" : "FAIL", "ahb.roundtrip", "same_desc=%d same_id=%s content=%s", same_desc, sid, sc);
	}
}

/* ------------------------------------------------------------------ */
/* ahb.kgsl_import：fork 子进程，一次 GPUOBJ_IMPORT(DMABUF) + INFO + mmap 读回 + FREE                 */
/* ------------------------------------------------------------------ */
struct imp_res {
	int stage; /* 0 全部完成 1 open 2 import 3 info 4 map */
	int open_err, import_err, info_err, map_err, free_err;
	int content;
	unsigned long long size;
};

/* 子进程里发 kgsl ioctl 的封装：禁止清单命中就 _exit(98)（父进程报 reason=guard） */
static int imp_ioctl(int fd, unsigned long cmd, void *arg)
{
	if (_IOC_TYPE(cmd) == KGSL_IOC_TYPE && kp_nr_forbidden(_IOC_NR(cmd)))
		_exit(98);
	return ioctl(fd, cmd, arg);
}

/* 子进程：只用 open/ioctl/mmap/munmap/write/_exit，不用 stdio / malloc / 格式化 */
static void gp_imp_child(int wfd, int dmafd)
{
	struct imp_res r;
	struct kgsl_gpuobj_import imp;
	struct kgsl_gpuobj_import_dma_buf pb;
	struct kgsl_gpuobj_info gi;
	struct kgsl_gpuobj_free fr;
	int kfd, si;
	static const int csigs[] = { SIGSEGV, SIGBUS, SIGSYS, SIGABRT, SIGILL, SIGFPE };
	memset(&r, 0, sizeof(r));
	/* fork 出来的副本继承了父进程的守卫 / ART / debuggerd 处理函数：全部改回默认，出事直接死，由父进程看 waitpid 的信号 */
	g_on = 0;
	for (si = 0; si < (int)(sizeof(csigs) / sizeof(csigs[0])); si++)
		signal(csigs[si], SIG_DFL);
	alarm(4);
	kfd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
	if (kfd < 0) {
		r.stage = 1;
		r.open_err = errno;
		goto out;
	}
	memset(&pb, 0, sizeof(pb));
	pb.fd = dmafd;
	memset(&imp, 0, sizeof(imp));
	imp.priv = (uint64_t)(uintptr_t)&pb;
	imp.priv_len = sizeof(pb);
	imp.flags = 0;
	imp.type = KGSL_USER_MEM_TYPE_DMABUF;
	{
		int rc = imp_ioctl(kfd, IOCTL_KGSL_GPUOBJ_IMPORT, &imp);
		int e = rc == 0 ? 0 : errno;
		if (rc != 0 && e == EINVAL) {
			/* 再试一次（不叠加）：带 USE_CPU_MAP */
			memset(&imp, 0, sizeof(imp));
			imp.priv = (uint64_t)(uintptr_t)&pb;
			imp.priv_len = sizeof(pb);
			imp.flags = KGSL_MEMFLAGS_USE_CPU_MAP;
			imp.type = KGSL_USER_MEM_TYPE_DMABUF;
			rc = imp_ioctl(kfd, IOCTL_KGSL_GPUOBJ_IMPORT, &imp);
			e = rc == 0 ? 0 : errno;
		}
		r.import_err = e;
		if (e == 0 && imp.id == 0) /* 成功但没给 id：当失败 */
			r.import_err = EINVAL;
	}
	if (r.import_err != 0) {
		r.stage = 2;
		goto out;
	}
	memset(&gi, 0, sizeof(gi));
	gi.id = imp.id;
	if (imp_ioctl(kfd, IOCTL_KGSL_GPUOBJ_INFO, &gi) != 0) {
		r.stage = 3;
		r.info_err = errno;
	} else {
		r.size = gi.size;
		if (gi.size >= 4096 && gi.size <= (64ULL << 20)) {
			void *m = mmap(NULL, (size_t)gi.size, PROT_READ, MAP_SHARED, kfd, (off_t)((unsigned long long)imp.id << 12));
			if (m == MAP_FAILED) {
				r.stage = 4;
				r.map_err = errno;
			} else {
				size_t n = g_exprow_len;
				const volatile unsigned char *p = (const volatile unsigned char *)m;
				size_t i;
				int ok = 1;
				if (n > gi.size)
					n = (size_t)gi.size;
				for (i = 0; i < n; i++)
					if (p[i] != g_exprow[i]) {
						ok = 0;
						break;
					}
				r.content = ok;
				munmap(m, (size_t)gi.size);
			}
		} else {
			r.stage = 4;
			r.map_err = EINVAL;
		}
	}
	memset(&fr, 0, sizeof(fr));
	fr.id = imp.id;
	r.free_err = imp_ioctl(kfd, IOCTL_KGSL_GPUOBJ_FREE, &fr) == 0 ? 0 : errno;
	close(kfd);
out:
	{
		const char *p = (const char *)&r;
		size_t left = sizeof(r);
		while (left) {
			ssize_t w = write(wfd, p, left);
			if (w < 0) {
				if (errno == EINTR)
					continue;
				break;
			}
			p += w;
			left -= (size_t)w;
		}
	}
	_exit(0);
}

static void step_ahb_kgsl_import(void)
{
	int pfd[2], status = 0, reaped = 0, i;
	pid_t pid;
	struct imp_res r;
	size_t got = 0;
	long long dl = gp_now_ms() + 4500;

	if (!g_dmabuf_pass || g_data_fd < 0) {
		P("SKIP", "ahb.kgsl_import", "reason=no_dmabuf");
		return;
	}
	/* 导入用的 ioctl 号必须不在禁止清单里（自检） */
	if (kp_nr_forbidden(_IOC_NR(IOCTL_KGSL_GPUOBJ_IMPORT)) || kp_nr_forbidden(_IOC_NR(IOCTL_KGSL_GPUOBJ_INFO)) ||
	    kp_nr_forbidden(_IOC_NR(IOCTL_KGSL_GPUOBJ_FREE))) {
		P("FAIL", "ahb.kgsl_import", "reason=guard");
		return;
	}
	if (pipe2(pfd, O_CLOEXEC) != 0) {
		P("FAIL", "ahb.kgsl_import", "stage=pipe err=%s", gp_errname(errno));
		return;
	}
	pid = fork();
	if (pid < 0) {
		P("FAIL", "ahb.kgsl_import", "stage=fork err=%s", gp_errname(errno));
		close(pfd[0]);
		close(pfd[1]);
		return;
	}
	if (pid == 0) {
		close(pfd[0]);
		gp_imp_child(pfd[1], g_data_fd);
		_exit(0);
	}
	close(pfd[1]);
	memset(&r, 0, sizeof(r));
	while (got < sizeof(r)) {
		struct pollfd p;
		long long rem = dl - gp_now_ms();
		ssize_t n;
		if (rem <= 0)
			break;
		p.fd = pfd[0];
		p.events = POLLIN;
		p.revents = 0;
		i = poll(&p, 1, rem > 500 ? 500 : (int)rem);
		if (i < 0 && errno != EINTR)
			break;
		if (i <= 0)
			continue;
		n = read(pfd[0], (char *)&r + got, sizeof(r) - got);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			break;
		got += (size_t)n;
	}
	close(pfd[0]);
	if (got < sizeof(r))
		kill(pid, SIGKILL);
	for (i = 0; i < 40; i++) {
		pid_t w = waitpid(pid, &status, WNOHANG);
		if (w == pid) {
			reaped = 1;
			break;
		}
		if (w < 0 && errno != EINTR)
			break;
		{
			struct timespec ts = { 0, 5 * 1000 * 1000 };
			nanosleep(&ts, NULL);
		}
	}
	if (got < sizeof(r)) {
		if (reaped && WIFSIGNALED(status))
			P("FAIL", "ahb.kgsl_import", "stage=child signal=%s", WTERMSIG(status) == SIGSYS ? "SIGSYS" : (WTERMSIG(status) == SIGSEGV ? "SIGSEGV" : (WTERMSIG(status) == SIGALRM ? "SIGALRM" : "SIG?")));
		else if (reaped && WIFEXITED(status) && WEXITSTATUS(status) == 98)
			P("FAIL", "ahb.kgsl_import", "stage=child reason=guard");
		else
			P("FAIL", "ahb.kgsl_import", "stage=child reason=%s got=%d", reaped ? "no_result" : "timeout", (int)got);
		return;
	}
	if (r.stage == 1) {
		P("SKIP", "ahb.kgsl_import", "reason=no_open err=%s", gp_errname(r.open_err));
		return;
	}
	{
		char a[16], b[16], c[16], d[16];
		snprintf(a, sizeof(a), "%s", gp_errname(r.import_err));
		snprintf(b, sizeof(b), "%s", r.stage >= 3 || r.stage == 0 ? gp_errname(r.info_err) : "na");
		snprintf(c, sizeof(c), "%s", r.stage == 0 || r.stage == 4 ? gp_errname(r.map_err) : "na");
		snprintf(d, sizeof(d), "%s", r.stage >= 2 && r.import_err ? "na" : gp_errname(r.free_err));
		P(r.stage == 0 && r.content && r.free_err == 0 ? "PASS" : "FAIL", "ahb.kgsl_import", "import=%s info=%s map=%s content=%d free=%s size=%llu", a, b, c,
		  r.content, d, r.size);
	}
}

/* ------------------------------------------------------------------ */
/* 收尾：关 fd，release AHB                                                                */
/* ------------------------------------------------------------------ */
static void step_cleanup(void)
{
	int i;
	if (g_cur_map) {
		munmap(g_cur_map, g_cur_maplen);
		g_cur_map = NULL;
	}
	for (i = 0; i < g_nfds; i++)
		close(g_fds[i]);
	g_nfds = 0;
	if (g_data_fd >= 0)
		close(g_data_fd);
	if (g_sv[0] >= 0)
		close(g_sv[0]);
	if (g_sv[1] >= 0)
		close(g_sv[1]);
	g_data_fd = g_sv[0] = g_sv[1] = -1;
	/* 守卫触发过：驱动 / gralloc 的锁可能还被被打断的调用握着，不再经 binder release（有意泄漏一块 AHB） */
	if (g_ahb && a_release && !g_tripped_run)
		a_release(g_ahb);
	g_ahb = NULL;
}

static void gp_run_all(void)
{
	gp_load_ahb();
	gp_step("jni.env", step_env, 0);
	gp_step("egl.info", step_egl, 0);
	gp_step("vk.info", step_vk, 0);
	gp_step("asurf.api", step_asurf, 0);
	gp_step("ahb.support", step_ahb_support, 0);
	gp_step("ahb.alloc", step_ahb_alloc, 0);
	gp_step("ahb.dmabuf", step_ahb_dmabuf, 0);
	gp_step("ahb.roundtrip", step_ahb_roundtrip, 0);
	gp_step("ahb.kgsl_import", step_ahb_kgsl_import, 0);
	gp_step("jni.cleanup", step_cleanup, 1);
}

/* ------------------------------------------------------------------ */
/* JNI                                                                                    */
/* ------------------------------------------------------------------ */
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;

JNIEXPORT jint JNICALL Java_com_xycs_vmbench_GpuProbeNative_abi(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return 1;
}

/* 撤掉进程级信号守卫（超时放弃等待之后、或正常结束之后由 Java 调；幂等）。返回 1 = 本进程里守卫触发过（调用线程不要退出） */
JNIEXPORT jint JNICALL Java_com_xycs_vmbench_GpuProbeNative_guardOff(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	gp_guard_remove();
	return g_tripped_ever ? 1 : 0;
}

JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_GpuProbeNative_run(JNIEnv *env, jclass cls, jstring outDir, jint screenW, jint screenH,
								    jint budgetMs)
{
	const char *od = NULL;
	struct stat st;
	jstring res;
	(void)cls;
	if (pthread_mutex_trylock(&g_mu) != 0)
		return (*env)->NewStringUTF(env, "G0 FAIL jni.busy\n");
	g_len = 0;
	g_buf[0] = 0;
	g_trunc = g_pass = g_fail = g_skip = 0;
	g_outdir[0] = 0;
	g_ahb = NULL;
	g_data_fd = g_sv[0] = g_sv[1] = -1;
	g_dmabuf_pass = 0;
	g_tripped_run = 0;
	g_nfds = 0;
	g_cur_map = NULL;
	g_exprow_len = 0;
	g_w = screenW;
	g_h = screenH;
	g_budget_ms = budgetMs > 1000 ? (budgetMs > 40000 ? 40000 : budgetMs) : 15000;
	g_deadline = gp_now_ms() + g_budget_ms;

	if (outDir)
		od = (*env)->GetStringUTFChars(env, outDir, NULL);
	if (od) {
		snprintf(g_outdir, sizeof(g_outdir), "%s", od);
		(*env)->ReleaseStringUTFChars(env, outDir, od);
	}
	if (!g_outdir[0] || stat(g_outdir, &st) != 0 || !S_ISDIR(st.st_mode)) {
		P("FAIL", "jni.outdir", "reason=%s", g_outdir[0] ? "not_a_dir" : "empty");
	} else if (g_tripped_ever) {
		P("SKIP", "jni.stage", "reason=guard_tripped_earlier");
	} else {
		gp_guard_install();
		gp_run_all();
		gp_guard_remove();
	}
	if (g_trunc) {
		g_len += (size_t)snprintf(g_buf + g_len, sizeof(g_buf) - g_len, "G0 INFO truncated lines=%d\n", g_trunc);
	}
	g_len += (size_t)snprintf(g_buf + g_len, sizeof(g_buf) - g_len, "G0 done checks=%d pass=%d fail=%d skip=%d\n", g_pass + g_fail + g_skip, g_pass,
				  g_fail, g_skip);
	res = (*env)->NewStringUTF(env, g_buf); /* 纯 ASCII，合法 UTF-8 */
	pthread_mutex_unlock(&g_mu);
	return res;
}
