// 云端用的假 AHardwareBuffer：同一个库顶替 libnativewindow.so、libEGL.so、libGLESv2.so、libandroid.so（check-gfx.sh 建符号链接），
// 没顶替的函数都落到它依赖的真 Mesa 上。
//
// 一块假 AHB = 隐藏 context 里的一张 GL 纹理（渲染器经 EGLImage 用的就是它）+ 一块 memfd（当 dma-buf，
// 也是 CPU 和「客户机 GPU」看到的内存）。两边故意不自动一致，按最懒的驱动来：
//   - 渲染器画的东西，glFinish 或者等过 EGL 栅栏之后才出现在 memfd 里；
//   - memfd 里的改动（fake_guest_wrote 报告），渲染器重新 glEGLImageTargetTexture2DOES 之后才看得到。
// 这样渲染器少等一次、少重新绑一次，测试就会读到旧内容。行距总比宽度大，行尾填 0xEE。
//
// 原生栅栏（EGL_ANDROID_native_fence_sync）Mesa 的软件渲染没有，这里也假装一份；手机的合成器（ASurfaceControl）在 fake_sc.cpp。
//
// 环境变量 FAKE_AHB_FAIL 让某一步失败：alloc、client、image、target、gl2cpu、cpu2gl、big（只有大于 100 宽的分配失败）、
// display（送显用的分配失败）、nofence（没有原生栅栏）、dup（栅栏导不出来）。
// 显卡平时一下就画完。fake_gpu(ms) 以后每画一次排队花 ms 毫秒：导出来的栅栏到点自己响、画的东西那时才进内存，glFinish 要等到那时；
// 小于 0 = 栅栏一直不响，到有人 glFinish 为止。
// FAKE_FRAME_TIMES=1：手机肯说每一帧什么时候上屏（EGL_ANDROID_get_frame_timestamps），第 7、14、21… 帧没有显示。
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <utility>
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
static std::map<AHardwareBuffer*, std::chrono::steady_clock::time_point> gHeld;  // 手机到这一刻才放开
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

static std::atomic<int> gDisplays{0}, gFailDisplay{0};  // 要过几次送显用的；接着这么多次不给
EXPORT int AHardwareBuffer_allocate(const Desc* d, AHardwareBuffer** out) {
    if (failing("alloc") || (failing("big") && d->width > 100)) return -ENOMEM;
    if (d->usage == (1 << 8 | 1 << 9 | 1 << 11)) {  // 送显用的：不带 CPU 用途
        gDisplays++;
        if (failing("display") || (gFailDisplay > 0 && gFailDisplay-- > 0)) return -ENOMEM;
    } else if (d->usage != (3 | 0x30 | 1 << 8 | 1 << 9)) {
        return -EINVAL;
    }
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
    gHeld.erase(b);
    munmap(b->map, b->size);
    close(b->fd);
    delete b;
}
EXPORT void AHardwareBuffer_release(AHardwareBuffer* b) { unref(b); }
EXPORT void AHardwareBuffer_describe(const AHardwareBuffer* b, Desc* d) { *d = b->d; }
EXPORT int AHardwareBuffer_lock(AHardwareBuffer* b, uint64_t usage, int32_t, const void*, void** out) {
    if (!(b->d.usage & 0x33)) return -EINVAL;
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
std::vector<uint32_t> fakeAhbPixels(AHardwareBuffer* b);
static std::atomic<int> gEarly{0};
static void texToMemChecked(AHardwareBuffer* b) {
    auto it = gHeld.find(b);
    if (it != gHeld.end() && std::chrono::steady_clock::now() < it->second) {
        const auto old = fakeAhbPixels(b);
        texToMem(b);
        if (fakeAhbPixels(b) != old) gEarly++;
    } else {
        texToMem(b);
    }
}
static void drawn() {
    if (gSlow) usleep(gSlow * 1000);
    gFinishes++;
    std::lock_guard<std::recursive_mutex> l(gLock);
    if (gDpy == EGL_NO_DISPLAY || gAll.empty() || failing("gl2cpu")) return;
    Hidden h;
    for (AHardwareBuffer* b : gAll)
        if (!b->guestDirty) texToMemChecked(b);
}
static int64_t nowNs() { return std::chrono::steady_clock::now().time_since_epoch().count(); }
static void sleepTo(int64_t t) {
    const int64_t left = t - nowNs();
    if (left > 0) std::this_thread::sleep_for(std::chrono::nanoseconds(left));
}
// 慢的显卡：一件一件画
static std::atomic<int> gGpu{0}, gFences{0}, gRung{0};  // 每画一次几毫秒；导出过、响过的栅栏各几个
static std::atomic<bool> gDrew{false};                  // 上次交给显卡以后又画过
static int64_t gFree = 0;                               // 排着的都画完的时刻
static std::vector<int> gStuck;                         // 一直不响的
static std::vector<int64_t> gRings;                     // 每个栅栏响的时刻
static std::atomic<int> gFailDup{0};                    // 接着这么多次导不出来
void fakeFenceAt(int fd, int64_t ns);
static int64_t queueGpu() {
    std::lock_guard<std::recursive_mutex> l(gLock);
    if (gDrew.exchange(false)) gFree = std::max(gFree, nowNs()) + std::max(0, gGpu.load()) * 1000000ll;
    return gFree;
}
static void ring(int fd) {  // fd 归这里
    drawn();
    std::lock_guard<std::recursive_mutex> l(gLock);
    const uint64_t one = 1;
    gRings.push_back(nowNs());
    fakeFenceAt(fd, gRings.back());
    gRung++;
    if (write(fd, &one, 8) != 8) perror("fake_ahb：栅栏");
    close(fd);
}
static void hookFinish() {
    REAL("libGLESv2.so.2", "glFinish", void (*)())();
    if (gGpu) sleepTo(queueGpu());
    drawn();
    std::vector<int> stuck;
    {
        std::lock_guard<std::recursive_mutex> l(gLock);
        stuck.swap(gStuck);
    }
    for (int fd : stuck) ring(fd);
}
EXPORT void glDrawElements(GLenum mode, GLsizei n, GLenum type, const void* at) {
    gDrew = true;
    REAL("libGLESv2.so.2", "glDrawElements", decltype(&glDrawElements))(mode, n, type, at);
}
EXPORT void glFinish() { hookFinish(); }
// 给客户机的栅栏（翻译层用 GL 的）：慢的显卡也要等排着的画完才响
static std::map<GLsync, int64_t> gDue;
EXPORT GLsync glFenceSync(GLenum what, GLbitfield flags) {
    const GLsync s = REAL("libGLESv2.so.2", "glFenceSync", decltype(&glFenceSync))(what, flags);
    if (gGpu <= 0) return s;
    const int64_t at = queueGpu();
    std::lock_guard<std::recursive_mutex> l(gLock);
    gDue[s] = at;
    return s;
}
EXPORT GLenum glClientWaitSync(GLsync s, GLbitfield flags, GLuint64 ns) {
    int64_t left = 0;
    {
        std::lock_guard<std::recursive_mutex> l(gLock);
        if (auto it = gDue.find(s); it != gDue.end()) left = it->second - nowNs();
    }
    if (left > 0) {
        sleepTo(nowNs() + std::min<int64_t>(left, std::min<GLuint64>(ns, INT64_MAX / 2)));
        if (ns < (GLuint64)left) return GL_TIMEOUT_EXPIRED;
    }
    return REAL("libGLESv2.so.2", "glClientWaitSync", decltype(&glClientWaitSync))(s, flags, ns);
}
EXPORT void glDeleteSync(GLsync s) {
    {
        std::lock_guard<std::recursive_mutex> l(gLock);
        gDue.erase(s);
    }
    REAL("libGLESv2.so.2", "glDeleteSync", decltype(&glDeleteSync))(s);
}
// 原生栅栏。导出来的 fd 自己不会响，要 fake_sc.cpp 叫 fakeFenceWait 才真的去等、画的东西才进内存：渲染器忘了把它交出去，
// 手机就看到没画完的。导进来的是手机合成器给的，等的时候真的等它响
struct NativeFence {
    EGLSync real;
    int fd;
};
static std::set<NativeFence*> gNative;
static std::map<int, EGLSync> gExported;
static std::atomic<int> gFenceWaits{0};
// fake_lazy(1)：导进来的不当场等，下一个导出来的栅栏等它们都响了才响（真的显卡就是这样，只是画面不对，不能看）
static std::atomic<int> gLazy{0};
static std::vector<int> gLazyFds;
EXPORT void fake_lazy(int on) { gLazy = on; }
static NativeFence* native(EGLSync s) {
    std::lock_guard<std::recursive_mutex> l(gLock);
    return gNative.count((NativeFence*)s) ? (NativeFence*)s : nullptr;
}
EXPORT EGLSync eglCreateSyncKHR(EGLDisplay d, EGLenum type, const EGLint* attr) {
    auto create = REAL("libEGL.so.1", "eglCreateSyncKHR", PFNEGLCREATESYNCKHRPROC);
    if (type != EGL_SYNC_NATIVE_FENCE_ANDROID || failing("nofence")) return create(d, type, attr);
    auto* f = new NativeFence{EGL_NO_SYNC, -1};
    if (attr && attr[0] == EGL_SYNC_NATIVE_FENCE_FD_ANDROID) f->fd = attr[1];
    else f->real = create(d, EGL_SYNC_FENCE, nullptr);
    std::lock_guard<std::recursive_mutex> l(gLock);
    gNative.insert(f);
    return (EGLSync)f;
}
EXPORT EGLBoolean eglDestroySyncKHR(EGLDisplay d, EGLSync s) {
    auto destroy = REAL("libEGL.so.1", "eglDestroySyncKHR", PFNEGLDESTROYSYNCKHRPROC);
    NativeFence* f = native(s);
    if (!f) return destroy(d, s);
    if (f->real != EGL_NO_SYNC) destroy(d, f->real);
    if (f->fd >= 0) close(f->fd);
    std::lock_guard<std::recursive_mutex> l(gLock);
    gNative.erase(f);
    delete f;
    return EGL_TRUE;
}
EXPORT EGLint eglWaitSyncKHR(EGLDisplay d, EGLSync s, EGLint flags) {
    NativeFence* f = native(s);
    if (!f) return REAL("libEGL.so.1", "eglWaitSyncKHR", PFNEGLWAITSYNCKHRPROC)(d, s, flags);
    if (gLazy && f->fd >= 0) {
        std::lock_guard<std::recursive_mutex> l(gLock);
        return gLazyFds.push_back(fcntl(f->fd, F_DUPFD_CLOEXEC, 0)), EGL_TRUE;
    }
    pollfd p = {f->fd, POLLIN, 0};
    if (f->fd >= 0) poll(&p, 1, 1000), gFenceWaits++;
    return EGL_TRUE;
}
EXPORT EGLint eglClientWaitSyncKHR(EGLDisplay d, EGLSync s, EGLint flags, EGLTime ns);
// 栅栏（eventfd）什么时候响的：present_gl_test.cpp 顶替的 ioctl 来问。复制出来的 fd 也是同一个 eventfd-id
static std::map<int, int64_t> gFenceAt;
static int eventId(int fd) {
    char path[64], line[128];
    snprintf(path, sizeof path, "/proc/self/fdinfo/%d", fd);
    int id = -1;
    if (FILE* f = fopen(path, "r")) {
        while (fgets(line, sizeof line, f)) sscanf(line, "eventfd-id: %d", &id);
        fclose(f);
    }
    return id;
}
void fakeFenceAt(int fd, int64_t ns) {
    const int id = eventId(fd);
    std::lock_guard<std::recursive_mutex> l(gLock);
    gFenceAt[id] = ns;
}
EXPORT int64_t fake_fence_time(int fd) {  // 0 = 还没响，-1 = 不是栅栏
    const int id = eventId(fd);
    std::lock_guard<std::recursive_mutex> l(gLock);
    auto it = gFenceAt.find(id);
    return id < 0 || it == gFenceAt.end() ? -1 : it->second > nowNs() ? 0 : it->second;
}

// 每一帧后来怎样。奇数次没显示的说「没有这件事」，偶数次的一直说「还没有」（两种手机都有）
static bool frameTimes() { return getenv("FAKE_FRAME_TIMES") != nullptr; }
static std::vector<int64_t> gSwaps;  // 第几次交帧 → 什么时候
static bool gTimesOn = false;
EXPORT EGLBoolean eglSwapBuffers(EGLDisplay d, EGLSurface s) {
    const EGLBoolean r = EGLREAL(eglSwapBuffers)(d, s);
    std::lock_guard<std::recursive_mutex> l(gLock);
    gSwaps.push_back(nowNs());
    return r;
}
EXPORT EGLBoolean eglSurfaceAttrib(EGLDisplay d, EGLSurface s, EGLint a, EGLint v) {
    if (a != 0x3430 || !frameTimes()) return EGLREAL(eglSurfaceAttrib)(d, s, a, v);
    return gTimesOn = v, EGL_TRUE;
}
static EGLBoolean nextFrameId(EGLDisplay, EGLSurface, uint64_t* id) {
    std::lock_guard<std::recursive_mutex> l(gLock);
    *id = gSwaps.size();
    return gTimesOn;
}
static EGLBoolean timeSupported(EGLDisplay, EGLSurface, EGLint what) { return what == 0x3435 || what == 0x3436 || what == 0x343A; }
static EGLBoolean frameTimestamps(EGLDisplay, EGLSurface, uint64_t id, EGLint n, const EGLint* what, int64_t* out) {
    std::lock_guard<std::recursive_mutex> l(gLock);
    if (!gTimesOn || id >= gSwaps.size() || gSwaps.size() - id > 8) return EGL_FALSE;
    const bool lost = id % 7 == 0;
    for (int i = 0; i < n; i++) {
        const int64_t t = gSwaps[id] + (what[i] == 0x3435 ? 2000000 : what[i] == 0x3436 ? 6000000 : 12000000);
        out[i] = lost && what[i] != 0x3435 ? (id % 2 ? -1 : -2) : t > nowNs() ? -2 : t;
    }
    return EGL_TRUE;
}
EXPORT EGLint eglDupNativeFenceFDANDROID(EGLDisplay d, EGLSync s) {
    NativeFence* f = native(s);
    if (!f || failing("dup") || (gFailDup > 0 && gFailDup-- > 0)) return -1;
    REAL("libGLESv2.so.2", "glFlush", void (*)())();
    const int fd = eventfd(0, EFD_CLOEXEC);
    if (gGpu) {
        const int64_t at = queueGpu();
        fakeFenceAt(fd, INT64_MAX);
        gFences++;
        const int own = fcntl(fd, F_DUPFD_CLOEXEC, 0);
        {
            std::lock_guard<std::recursive_mutex> l(gLock);
            gExported.erase(fd);  // 同一个号的旧账
            if (gGpu < 0) return gStuck.push_back(own), fd;
        }
        const EGLSync s2 = std::exchange(f->real, EGL_NO_SYNC);
        std::vector<int> first;
        {
            std::lock_guard<std::recursive_mutex> l(gLock);
            first.swap(gLazyFds);
        }
        auto done = [=] {
            sleepTo(at);
            for (int w : first) {
                pollfd p = {w, POLLIN, 0};
                poll(&p, 1, 5000), close(w);
            }
            REAL("libEGL.so.1", "eglClientWaitSyncKHR", PFNEGLCLIENTWAITSYNCKHRPROC)(d, s2, 0, EGL_FOREVER);
            REAL("libEGL.so.1", "eglDestroySyncKHR", PFNEGLDESTROYSYNCKHRPROC)(d, s2);
            ring(own);
        };
        if (at <= nowNs() && first.empty()) done();  // glFinish 过了
        else std::thread(done).detach();
        return fd;
    }
    fakeFenceAt(fd, nowNs());
    std::lock_guard<std::recursive_mutex> l(gLock);
    auto old = gExported.find(fd);  // 同一个号，上一个没人等就关了
    if (old != gExported.end()) REAL("libEGL.so.1", "eglDestroySyncKHR", PFNEGLDESTROYSYNCKHRPROC)(d, old->second);
    gExported[fd] = std::exchange(f->real, EGL_NO_SYNC);
    return fd;
}
// 不是导出来的返回 false
bool fakeFenceWait(int fd) {
    EGLSync s;
    {
        std::lock_guard<std::recursive_mutex> l(gLock);
        auto it = gExported.find(fd);
        if (it == gExported.end()) return false;
        s = it->second;
        gExported.erase(it);
    }
    eglClientWaitSyncKHR(gDpy, s, 0, EGL_FOREVER);
    REAL("libEGL.so.1", "eglDestroySyncKHR", PFNEGLDESTROYSYNCKHRPROC)(gDpy, s);
    return true;
}
EXPORT const char* eglQueryString(EGLDisplay d, EGLint name) {
    const char* r = EGLREAL(eglQueryString)(d, name);
    if (name != EGL_EXTENSIONS || !r) return r;
    static const std::string* all = new std::string(std::string(r) + (failing("nofence") ? "" : " EGL_ANDROID_native_fence_sync EGL_KHR_wait_sync") +
                                                    (frameTimes() ? " EGL_ANDROID_get_frame_timestamps" : ""));
    return all->c_str();
}
EXPORT EGLint eglClientWaitSyncKHR(EGLDisplay d, EGLSync s, EGLint flags, EGLTime ns) {
    if (native(s)) return EGL_TIMEOUT_EXPIRED;
    const EGLint r = REAL("libEGL.so.1", "eglClientWaitSyncKHR", PFNEGLCLIENTWAITSYNCKHRPROC)(d, s, flags, ns);
    if (r == EGL_CONDITION_SATISFIED) drawn();
    return r;
}
EXPORT __eglMustCastToProperFunctionPointerType eglGetProcAddress(const char* n) {
    if (!strcmp(n, "glFinish")) return (__eglMustCastToProperFunctionPointerType)hookFinish;
    if (!strcmp(n, "glFenceSync")) return (__eglMustCastToProperFunctionPointerType)glFenceSync;
    if (!strcmp(n, "glClientWaitSync")) return (__eglMustCastToProperFunctionPointerType)glClientWaitSync;
    if (!strcmp(n, "glDeleteSync")) return (__eglMustCastToProperFunctionPointerType)glDeleteSync;
    if (!strcmp(n, "glDrawElements")) return (__eglMustCastToProperFunctionPointerType)glDrawElements;
    if (!strcmp(n, "eglClientWaitSyncKHR")) return (__eglMustCastToProperFunctionPointerType)eglClientWaitSyncKHR;
    if (!strcmp(n, "eglCreateSyncKHR")) return (__eglMustCastToProperFunctionPointerType)eglCreateSyncKHR;
    if (!strcmp(n, "eglDestroySyncKHR")) return (__eglMustCastToProperFunctionPointerType)eglDestroySyncKHR;
    if (!strcmp(n, "eglWaitSyncKHR")) return (__eglMustCastToProperFunctionPointerType)eglWaitSyncKHR;
    if (!strcmp(n, "eglDupNativeFenceFDANDROID")) return (__eglMustCastToProperFunctionPointerType)eglDupNativeFenceFDANDROID;
    if (!strcmp(n, "eglSwapBuffers")) return (__eglMustCastToProperFunctionPointerType)eglSwapBuffers;
    if (!strcmp(n, "eglSurfaceAttrib")) return (__eglMustCastToProperFunctionPointerType)eglSurfaceAttrib;
    if (!strcmp(n, "eglGetNextFrameIdANDROID")) return frameTimes() ? (__eglMustCastToProperFunctionPointerType)nextFrameId : nullptr;
    if (!strcmp(n, "eglGetFrameTimestampSupportedANDROID")) return frameTimes() ? (__eglMustCastToProperFunctionPointerType)timeSupported : nullptr;
    if (!strcmp(n, "eglGetFrameTimestampsANDROID")) return frameTimes() ? (__eglMustCastToProperFunctionPointerType)frameTimestamps : nullptr;
    if (!strcmp(n, "eglQueryString")) return (__eglMustCastToProperFunctionPointerType)eglQueryString;
    if (!strcmp(n, "glEGLImageTargetTexture2DOES")) return (__eglMustCastToProperFunctionPointerType)hookTarget;
    if (!strcmp(n, "eglGetNativeClientBufferANDROID"))
        return (__eglMustCastToProperFunctionPointerType)eglGetNativeClientBufferANDROID;
    if (!strcmp(n, "eglCreateImageKHR")) return (__eglMustCastToProperFunctionPointerType)eglCreateImageKHR;
    if (!strcmp(n, "eglDestroyImageKHR")) return (__eglMustCastToProperFunctionPointerType)eglDestroyImageKHR;
    return EGLREAL(eglGetProcAddress)(n);
}

// ---- 测试程序用 ----
EXPORT void fake_gpu(int ms) { gGpu = ms; }
EXPORT int fake_fences() { return gFences; }
EXPORT int fake_pending() { return gFences - gRung; }  // 导出来还没响的
EXPORT int fake_rang_at(int64_t t) {  // 有没有一个栅栏正好是这时响的
    std::lock_guard<std::recursive_mutex> l(gLock);
    return std::count(gRings.begin(), gRings.end(), t) > 0;
}
EXPORT void fake_fail_dup(int n) { gFailDup = n; }
EXPORT void fake_fail_display(int n) { gFailDisplay = n; }
EXPORT int fake_displays() { return gDisplays; }
// 客户机 GPU 写完了这个 dma-buf（按 inode 认）。慢的显卡在别的线程上往内存里放画面：那时先说再写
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
EXPORT int fake_fence_waits() { return gFenceWaits; }
// 给 fake_sc.cpp：手机的合成器从内存里看到的样子（RGB，每点一个数）
std::vector<uint32_t> fakeAhbPixels(AHardwareBuffer* b) {
    std::lock_guard<std::recursive_mutex> l(gLock);
    std::vector<uint32_t> out((size_t)b->d.width * b->d.height);
    for (uint32_t y = 0; y < b->d.height; y++)
        for (uint32_t x = 0; x < b->d.width; x++) {
            const uint8_t* p = b->map + ((size_t)y * b->d.stride + x) * 4;
            out[(size_t)y * b->d.width + x] = p[0] << 16 | p[1] << 8 | p[2];
        }
    return out;
}
// 从现在起 us 微秒以内手机还在用它，内容变了就算渲染器画早了
void fakeAhbHold(AHardwareBuffer* b, int us) {
    std::lock_guard<std::recursive_mutex> l(gLock);
    gHeld[b] = std::chrono::steady_clock::now() + std::chrono::microseconds(us);
}
EXPORT int fake_ahb_early() { return gEarly; }
void fakeAhbSize(AHardwareBuffer* b, int* w, int* h) { *w = b->d.width, *h = b->d.height; }
void fakeAhbRef(AHardwareBuffer* b, bool get) {
    if (get) b->refs++;
    else unref(b);
}
EXPORT int fake_retargets() { return gRetargets; }
EXPORT int fake_finishes() { return gFinishes; }
// GPU 每次多画这么久
EXPORT void fake_slow(int ms) { gSlow = ms; }
