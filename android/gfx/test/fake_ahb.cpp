// 云端用的假 AHardwareBuffer：同一个库顶替 libnativewindow.so、libEGL.so、libGLESv2.so（check-gfx.sh 建符号链接），
// 没顶替的函数都落到它依赖的真 Mesa 上。
//
// 一块假 AHB = 隐藏 context 里的一张 GL 纹理（渲染器经 EGLImage 用的就是它）+ 一块 memfd（当 dma-buf，
// 也是 CPU 和「客户机 GPU」看到的内存）。两边故意不自动一致，按最懒的驱动来：
//   - 渲染器画的东西，glFinish 或者等过 EGL 栅栏之后才出现在 memfd 里；
//   - memfd 里的改动（fake_guest_wrote 报告），渲染器重新 glEGLImageTargetTexture2DOES 之后才看得到。
// 这样渲染器少等一次、少重新绑一次，测试就会读到旧内容。行距总比宽度大，行尾填 0xEE。
//
// 环境变量 FAKE_AHB_FAIL 让某一步失败：alloc、client、image、target、gl2cpu、cpu2gl、big（只有大于 100 宽的分配失败）。
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cmath>
#include <map>
#include <mutex>
#include <set>
#include <vector>

#define EXPORT extern "C" __attribute__((visibility("default")))

struct Desc {
    uint32_t width, height, layers, format;
    uint64_t usage;
    uint32_t stride, rfu0;
    uint64_t rfu1;
};
struct AHardwareBuffer {
    std::atomic<int> refs{1};
    Desc d{};
    uint32_t bpp = 4;
    GLuint tex = 0;
    int fd = -1;
    uint8_t* map = nullptr;
    size_t size = 0;
    ino_t ino = 0;
    bool guestDirty = false;  // memfd 里有渲染器还没看到的内容
    bool lockedForWrite = false;
};

static std::recursive_mutex gLock;
static std::set<AHardwareBuffer*> gAll;
static std::map<EGLImage, AHardwareBuffer*> gImages;
static EGLDisplay gDpy = EGL_NO_DISPLAY;
static EGLContext gCtx = EGL_NO_CONTEXT;
static std::atomic<int> gRetargets{0}, gFinishes{0}, gSlow{0};

static bool failing(const char* what) {
    const char* e = getenv("FAKE_AHB_FAIL");
    return e && !strcmp(e, what);
}
static void* real(const char* lib, const char* name) {
    void* h = dlopen(lib, RTLD_NOW);
    void* p = h ? dlsym(h, name) : nullptr;
    if (!p && h) {
        auto gpa = (void* (*)(const char*))dlsym(dlopen("libEGL.so.1", RTLD_NOW), "eglGetProcAddress");
        p = gpa(name);
    }
    if (!p) fprintf(stderr, "fake_ahb：没有 %s\n", name), abort();
    return p;
}
#define REAL(lib, fn, type) (reinterpret_cast<type>([] { static void* p = real(lib, fn); return p; }()))
#define EGLREAL(fn) REAL("libEGL.so.1", #fn, decltype(&fn))

// 临时切到隐藏 context，离开时换回来
struct Hidden {
    EGLContext c = eglGetCurrentContext();
    EGLSurface d = eglGetCurrentSurface(EGL_DRAW), r = eglGetCurrentSurface(EGL_READ);
    std::lock_guard<std::recursive_mutex> lock{gLock};
    Hidden() {
        if (gDpy == EGL_NO_DISPLAY) fprintf(stderr, "fake_ahb：EGL 还没初始化\n"), abort();
        if (gCtx == EGL_NO_CONTEXT) {
            const EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_NONE};
            EGLConfig cfg;
            EGLint n = 0;
            eglChooseConfig(gDpy, ca, &cfg, 1, &n);
            eglBindAPI(EGL_OPENGL_ES_API);
            const EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
            gCtx = eglCreateContext(gDpy, cfg, EGL_NO_CONTEXT, xa);
        }
        if (!eglMakeCurrent(gDpy, EGL_NO_SURFACE, EGL_NO_SURFACE, gCtx))
            fprintf(stderr, "fake_ahb：隐藏 context 切不过去 0x%x\n", eglGetError()), abort();
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    }
    ~Hidden() {
        REAL("libGLESv2.so.2", "glFinish", void (*)())();
        eglMakeCurrent(gDpy, d, r, c);
    }
};

struct Gl { GLenum internal, format, type; };
static Gl glOf(uint32_t f) {
    switch (f) {
        case 2: return {GL_RGB8, GL_RGB, GL_UNSIGNED_BYTE};
        case 4: return {GL_RGB565, GL_RGB, GL_UNSIGNED_SHORT_5_6_5};
        case 0x16: return {GL_RGBA16F, GL_RGBA, GL_HALF_FLOAT};
        case 0x2b: return {GL_RGB10_A2, GL_RGBA, GL_UNSIGNED_INT_2_10_10_10_REV};
        default: return {GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE};
    }
}
static uint16_t half(float v) {
    if (v == 0) return std::signbit(v) ? 0x8000 : 0;
    int e;
    float m = std::frexp(std::fabs(v), &e);
    int bits = (int)std::lround((m * 2 - 1) * 1024);
    e += 14;
    if (bits == 1024) bits = 0, e++;
    if (e <= 0) return 0;
    return (uint16_t)((v < 0) << 15 | e << 10 | bits);
}

// 渲染器画的 → 内存
static void texToMem(AHardwareBuffer* b) {
    const uint32_t w = b->d.width, h = b->d.height;
    GLuint fbo;
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, b->tex, 0);
    std::vector<uint8_t> px((size_t)w * h * 16);
    while (glGetError()) {}
    if (b->d.format == 0x16) glReadPixels(0, 0, w, h, GL_RGBA, GL_FLOAT, px.data());
    else if (b->d.format == 0x2b) glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_INT_2_10_10_10_REV, px.data());
    else glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    if (GLenum e = glGetError()) fprintf(stderr, "fake_ahb：读格式 %u 出错 0x%x\n", b->d.format, e);
    glDeleteFramebuffers(1, &fbo);
    memset(b->map, 0xEE, b->size);
    for (uint32_t y = 0; y < h; y++) {
        uint8_t* row = b->map + (size_t)y * b->d.stride * b->bpp;
        for (uint32_t x = 0; x < w; x++) {
            const uint8_t* s = &px[((size_t)y * w + x) * 4];
            if (b->d.format == 4) {
                auto q = [](int v, int m) { return (v * m + 127) / 255; };
                uint16_t v = q(s[0], 31) << 11 | q(s[1], 63) << 5 | q(s[2], 31);
                memcpy(row + x * 2, &v, 2);
            } else if (b->d.format == 0x16) {
                const float* f = (const float*)&px[((size_t)y * w + x) * 16];
                uint16_t v[4] = {half(f[0]), half(f[1]), half(f[2]), half(f[3])};
                memcpy(row + x * 8, v, 8);
            } else {
                memcpy(row + x * 4, s, 4);
            }
        }
    }
}
// 内存 → 渲染器看得到的纹理
static void memToTex(AHardwareBuffer* b) {
    const uint32_t w = b->d.width, h = b->d.height;
    const Gl g = glOf(b->d.format);
    const uint32_t srcBpp = b->d.format == 2 ? 3 : b->bpp;
    std::vector<uint8_t> px((size_t)w * h * srcBpp);
    for (uint32_t y = 0; y < h; y++)
        for (uint32_t x = 0; x < w; x++)
            memcpy(&px[((size_t)y * w + x) * srcBpp], b->map + ((size_t)y * b->d.stride + x) * b->bpp, srcBpp);
    glBindTexture(GL_TEXTURE_2D, b->tex);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, g.format, g.type, px.data());
}

EXPORT int AHardwareBuffer_allocate(const Desc* d, AHardwareBuffer** out) {
    if (failing("alloc") || (failing("big") && d->width > 100)) return -ENOMEM;
    if (d->usage != (3 | 0x30 | 1 << 8 | 1 << 9)) return -EINVAL;
    auto* b = new AHardwareBuffer();
    b->d = *d;
    b->d.stride = ((d->width + 15) & ~15u) + 16;
    b->bpp = d->format == 4 ? 2 : d->format == 0x16 ? 8 : 4;
    b->size = ((size_t)b->d.stride * b->bpp * d->height + 4095) & ~4095ul;
    b->fd = memfd_create("fake-dmabuf", MFD_CLOEXEC);
    if (ftruncate(b->fd, b->size)) return -ENOMEM;
    b->map = (uint8_t*)mmap(nullptr, b->size, PROT_READ | PROT_WRITE, MAP_SHARED, b->fd, 0);
    struct stat st;
    fstat(b->fd, &st);
    b->ino = st.st_ino;
    Hidden h;
    const Gl g = glOf(d->format);
    glGenTextures(1, &b->tex);
    glBindTexture(GL_TEXTURE_2D, b->tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexStorage2D(GL_TEXTURE_2D, 1, g.internal, d->width, d->height);
    memToTex(b);
    gAll.insert(b);
    *out = b;
    return 0;
}
static void unref(AHardwareBuffer* b) {
    if (--b->refs) return;
    Hidden h;
    glDeleteTextures(1, &b->tex);
    gAll.erase(b);
    munmap(b->map, b->size);
    close(b->fd);
    delete b;
}
EXPORT void AHardwareBuffer_release(AHardwareBuffer* b) { unref(b); }
EXPORT void AHardwareBuffer_describe(const AHardwareBuffer* b, Desc* d) { *d = b->d; }
EXPORT int AHardwareBuffer_lock(AHardwareBuffer* b, uint64_t usage, int32_t, const void*, void** out) {
    Hidden h;
    if (!b->guestDirty && !failing("gl2cpu")) texToMem(b);
    b->lockedForWrite = usage & 0x30;
    *out = b->map;
    return 0;
}
EXPORT int AHardwareBuffer_unlock(AHardwareBuffer* b, int32_t*) {
    std::lock_guard<std::recursive_mutex> l(gLock);
    if (b->lockedForWrite) b->guestDirty = true;
    b->lockedForWrite = false;
    return 0;
}
EXPORT int AHardwareBuffer_sendHandleToUnixSocket(const AHardwareBuffer* b, int sock) {
    // 和真机一样两个 fd：像素 + 元数据
    char payload[64] = "GB01";
    int meta = memfd_create("fake-meta", MFD_CLOEXEC);
    int fds[2] = {b->fd, meta};
    alignas(cmsghdr) char ctl[CMSG_SPACE(sizeof(fds))] = {};
    iovec iov = {payload, sizeof(payload)};
    msghdr mh{};
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    mh.msg_control = ctl;
    mh.msg_controllen = sizeof(ctl);
    cmsghdr* cm = CMSG_FIRSTHDR(&mh);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(fds));
    memcpy(CMSG_DATA(cm), fds, sizeof(fds));
    ssize_t n = sendmsg(sock, &mh, 0);
    close(meta);
    return n < 0 ? -errno : 0;
}

EXPORT EGLClientBuffer eglGetNativeClientBufferANDROID(const AHardwareBuffer* b) {
    return failing("client") ? nullptr : (EGLClientBuffer)b;
}
EXPORT EGLBoolean eglInitialize(EGLDisplay d, EGLint* a, EGLint* b) {
    EGLBoolean r = EGLREAL(eglInitialize)(d, a, b);
    if (r) gDpy = d;
    return r;
}
EXPORT EGLImage eglCreateImageKHR(EGLDisplay d, EGLContext c, EGLenum target, EGLClientBuffer buf, const EGLint* attr) {
    auto create = REAL("libEGL.so.1", "eglCreateImageKHR", PFNEGLCREATEIMAGEKHRPROC);
    if (target != EGL_NATIVE_BUFFER_ANDROID) return create(d, c, target, buf, attr);
    if (failing("image") || c != EGL_NO_CONTEXT) return EGL_NO_IMAGE;
    auto* b = (AHardwareBuffer*)buf;
    Hidden h;
    EGLImage i = create(d, gCtx, EGL_GL_TEXTURE_2D, (EGLClientBuffer)(uintptr_t)b->tex, attr);
    if (i != EGL_NO_IMAGE) {
        b->refs++;
        gImages[i] = b;
    }
    return i;
}
EXPORT EGLBoolean eglDestroyImageKHR(EGLDisplay d, EGLImage i) {
    AHardwareBuffer* b = nullptr;
    {
        std::lock_guard<std::recursive_mutex> l(gLock);
        auto it = gImages.find(i);
        if (it != gImages.end()) {
            b = it->second;
            gImages.erase(it);
        }
    }
    EGLBoolean r = REAL("libEGL.so.1", "eglDestroyImageKHR", PFNEGLDESTROYIMAGEKHRPROC)(d, i);
    if (b) unref(b);
    return r;
}
static void hookTarget(GLenum t, GLeglImageOES i) {
    {
        std::lock_guard<std::recursive_mutex> l(gLock);
        auto it = gImages.find(i);
        if (it != gImages.end()) {
            gRetargets++;
            if (failing("target")) i = nullptr;
            if (it->second->guestDirty && !failing("cpu2gl")) {
                Hidden h;
                memToTex(it->second);
                it->second->guestDirty = false;
            }
        }
    }
    REAL("libEGL.so.1", "glEGLImageTargetTexture2DOES", PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)(t, i);
}
EXPORT void glEGLImageTargetTexture2DOES(GLenum t, GLeglImageOES i) { hookTarget(t, i); }
// GPU 画完了：结果出现在内存里
static void drawn() {
    if (gSlow) usleep(gSlow * 1000);
    gFinishes++;
    std::lock_guard<std::recursive_mutex> l(gLock);
    if (gDpy == EGL_NO_DISPLAY || gAll.empty() || failing("gl2cpu")) return;
    Hidden h;
    for (AHardwareBuffer* b : gAll)
        if (!b->guestDirty) texToMem(b);
}
static void hookFinish() {
    REAL("libGLESv2.so.2", "glFinish", void (*)())();
    drawn();
}
EXPORT void glFinish() { hookFinish(); }
EXPORT EGLint eglClientWaitSyncKHR(EGLDisplay d, EGLSync s, EGLint flags, EGLTime ns) {
    const EGLint r = REAL("libEGL.so.1", "eglClientWaitSyncKHR", PFNEGLCLIENTWAITSYNCKHRPROC)(d, s, flags, ns);
    if (r == EGL_CONDITION_SATISFIED) drawn();
    return r;
}
EXPORT __eglMustCastToProperFunctionPointerType eglGetProcAddress(const char* n) {
    if (!strcmp(n, "glFinish")) return (__eglMustCastToProperFunctionPointerType)hookFinish;
    if (!strcmp(n, "eglClientWaitSyncKHR")) return (__eglMustCastToProperFunctionPointerType)eglClientWaitSyncKHR;
    if (!strcmp(n, "glEGLImageTargetTexture2DOES")) return (__eglMustCastToProperFunctionPointerType)hookTarget;
    if (!strcmp(n, "eglGetNativeClientBufferANDROID"))
        return (__eglMustCastToProperFunctionPointerType)eglGetNativeClientBufferANDROID;
    if (!strcmp(n, "eglCreateImageKHR")) return (__eglMustCastToProperFunctionPointerType)eglCreateImageKHR;
    if (!strcmp(n, "eglDestroyImageKHR")) return (__eglMustCastToProperFunctionPointerType)eglDestroyImageKHR;
    return EGLREAL(eglGetProcAddress)(n);
}

// ---- 测试程序用 ----
// 客户机 GPU 写完了这个 dma-buf（按 inode 认）
EXPORT int fake_guest_wrote(int fd) {
    struct stat st;
    if (fstat(fd, &st)) return -1;
    std::lock_guard<std::recursive_mutex> l(gLock);
    for (AHardwareBuffer* b : gAll)
        if (b->ino == st.st_ino) return b->guestDirty = true, 0;
    return -1;
}
EXPORT int fake_live() {
    std::lock_guard<std::recursive_mutex> l(gLock);
    return (int)gAll.size();
}
EXPORT int fake_retargets() { return gRetargets; }
EXPORT int fake_finishes() { return gFinishes; }
// GPU 每次多画这么久
EXPORT void fake_slow(int ms) { gSlow = ms; }
