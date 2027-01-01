// 把解好的一张画进客户机的画面缓冲。客户机的 GPU 驱动把 YUV 缓冲当 RGBA8888 读（直通时），兼容图形里 gfxstream 也是（ahbFormatOf），
// 所以画一次就到位。YUV 变 RGB 由手机的驱动按图自己的颜色标记做，和手机上别的 App 放视频一样。
#include <dlfcn.h>
#include <string.h>

#include "EGL/egl.h"
#include "EGL/eglext.h"
#include "GLES2/gl2.h"
#include "GLES2/gl2ext.h"

#include "ahb_storage.h"
#include "gfxstream/host/vmgfx_ctx.h"
#include "mediaphone.h"

namespace vmmedia {
namespace {

namespace ctxguard = gfxstream::host::ctxguard;

// 直接用系统的 EGL，不走 gfxstream 的翻译层：它的上下文、锁和这里没关系
#define GL_LIST(X)                                                                                                              \
    X(glCreateShader) X(glShaderSource) X(glCompileShader) X(glCreateProgram) X(glAttachShader) X(glLinkProgram) X(glDeleteShader) \
    X(glGetProgramiv) X(glBindAttribLocation) X(glGetUniformLocation) X(glUseProgram) X(glUniform4f) X(glUniform1i)               \
    X(glVertexAttribPointer) X(glEnableVertexAttribArray) X(glGenTextures) X(glDeleteTextures) X(glBindTexture) X(glTexParameteri) \
    X(glGenFramebuffers) X(glBindFramebuffer) X(glFramebufferTexture2D) X(glCheckFramebufferStatus) X(glViewport) X(glDrawArrays)  \
    X(glClearColor) X(glClear) X(glFlush) X(glGetError) X(glDisable)
#define EGL_LIST(X)                                                                                                 \
    X(eglGetDisplay) X(eglInitialize) X(eglChooseConfig) X(eglCreateContext) X(eglDestroyContext) X(eglCreatePbufferSurface) \
    X(eglDestroySurface) X(eglMakeCurrent) X(eglBindAPI) X(eglGetError) X(eglReleaseThread)

struct Api {
#define X(n) decltype(&::n) n = nullptr;
    GL_LIST(X)
    EGL_LIST(X)
#undef X
    PFNEGLCREATEIMAGEKHRPROC createImage = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC destroyImage = nullptr;
    PFNEGLCREATESYNCKHRPROC createSync = nullptr;
    PFNEGLDESTROYSYNCKHRPROC destroySync = nullptr;
    PFNEGLCLIENTWAITSYNCKHRPROC clientWaitSync = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC imageTarget = nullptr;
    EGLClientBuffer (*clientBuffer)(const AHardwareBuffer*) = nullptr;
    const char* missing = nullptr;

    Api() {
        void* egl = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
        void* gles = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
        auto proc = egl ? (void* (*)(const char*))dlsym(egl, "eglGetProcAddress") : nullptr;
        auto get = [&](auto& fn, const char* name) {
            void* p = egl ? dlsym(egl, name) : nullptr;
            if (!p && gles) p = dlsym(gles, name);
            if (!p && proc) p = proc(name);
            fn = reinterpret_cast<std::remove_reference_t<decltype(fn)>>(p);
            if (!p && !missing) missing = name;
        };
#define X(n) get(n, #n);
        GL_LIST(X)
        EGL_LIST(X)
#undef X
        get(createImage, "eglCreateImageKHR");
        get(destroyImage, "eglDestroyImageKHR");
        get(createSync, "eglCreateSyncKHR");
        get(destroySync, "eglDestroySyncKHR");
        get(clientWaitSync, "eglClientWaitSyncKHR");
        get(imageTarget, "glEGLImageTargetTexture2DOES");
        get(clientBuffer, "eglGetNativeClientBufferANDROID");
    }
};
const Api& api() {
    static const Api* a = new Api();  // 不析构，和 ahb_storage.cpp 一样
    return *a;
}

class SyncFence : public Fence {
  public:
    SyncFence(EGLDisplay d, EGLSyncKHR s) : mDisplay(d), mSync(s) {}
    ~SyncFence() override { api().destroySync(mDisplay, mSync); }
    bool wait(int ms) override { return api().clientWaitSync(mDisplay, mSync, 0, (EGLTimeKHR)ms * 1000000) == EGL_CONDITION_SATISFIED_KHR; }

  private:
    const EGLDisplay mDisplay;
    const EGLSyncKHR mSync;
};

constexpr char kVertex[] =
    "attribute vec2 p;\n"
    "varying highp vec2 v;\n"
    "void main() { v = p * 0.5 + 0.5; gl_Position = vec4(p, 0.0, 1.0); }\n";
// map：整块目标 → 源的纹理坐标；box：不许取到画面外面
constexpr char kFragment[] =
    "#extension GL_OES_EGL_image_external : require\n"
    "precision highp float;\n"
    "varying highp vec2 v;\n"
    "uniform samplerExternalOES tex;\n"
    "uniform vec4 map, box;\n"
    "void main() { gl_FragColor = vec4(texture2D(tex, clamp(v * map.xy + map.zw, box.xy, box.zw)).rgb, 1.0); }\n";

class GlCanvas : public Canvas {
  public:
    bool open(std::string* why) {
        const Api& a = api();
        auto no = [&](const char* what) {
            char b[96];
            snprintf(b, sizeof(b), "%s 0x%x", what, a.eglGetError ? a.eglGetError() : 0);
            *why = b;
            return false;
        };
        if (a.missing) return no(a.missing);
        mDisplay = a.eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (mDisplay == EGL_NO_DISPLAY || !a.eglInitialize(mDisplay, nullptr, nullptr)) return no("eglInitialize");
        const EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLConfig config;
        EGLint n = 0;
        if (!a.eglChooseConfig(mDisplay, ca, &config, 1, &n) || n < 1) return no("eglChooseConfig");
        a.eglBindAPI(EGL_OPENGL_ES_API);
        const EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
        mContext = a.eglCreateContext(mDisplay, config, EGL_NO_CONTEXT, xa);
        if (mContext == EGL_NO_CONTEXT) return no("eglCreateContext");
        {
            ctxguard::Using video(ctxguard::kVideo);
            mOwner = ctxguard::created();
        }
        const EGLint sa[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        mSurface = a.eglCreatePbufferSurface(mDisplay, config, sa);
        if (mSurface == EGL_NO_SURFACE || !a.eglMakeCurrent(mDisplay, mSurface, mSurface, mContext)) return no("eglMakeCurrent");

        const GLuint program = a.glCreateProgram();
        for (auto [type, text] : {std::pair{GL_VERTEX_SHADER, kVertex}, std::pair{GL_FRAGMENT_SHADER, kFragment}}) {
            const GLuint s = a.glCreateShader(type);
            const char* t = text;
            a.glShaderSource(s, 1, &t, nullptr);
            a.glCompileShader(s);
            a.glAttachShader(program, s);
            a.glDeleteShader(s);
        }
        a.glBindAttribLocation(program, 0, "p");
        a.glLinkProgram(program);
        GLint ok = 0;
        a.glGetProgramiv(program, GL_LINK_STATUS, &ok);
        if (!ok) return no("着色器编不过");
        a.glUseProgram(program);
        mMap = a.glGetUniformLocation(program, "map");
        mBox = a.glGetUniformLocation(program, "box");
        a.glUniform1i(a.glGetUniformLocation(program, "tex"), 0);
        static const GLfloat corners[] = {-1, -1, 3, -1, -1, 3};  // 一个三角形盖住整块
        a.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, corners);
        a.glEnableVertexAttribArray(0);
        a.glDisable(GL_BLEND);
        a.glDisable(GL_DITHER);
        a.glGenFramebuffers(1, &mFbo);
        a.glBindFramebuffer(GL_FRAMEBUFFER, mFbo);
        return true;
    }

    ~GlCanvas() override {
        if (mContext == EGL_NO_CONTEXT) return;
        const Api& a = api();
        a.eglMakeCurrent(mDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (mSurface != EGL_NO_SURFACE) a.eglDestroySurface(mDisplay, mSurface);
        a.eglDestroyContext(mDisplay, mContext);
        a.eglReleaseThread();
        ctxguard::destroyed(mOwner);
    }

    std::shared_ptr<Fence> draw(Pic* pic, Target* to, int w, int h) override {
        const Api& a = api();
        const auto& dst = static_cast<AhbTarget*>(to)->storage;
        auto* src = static_cast<AhbPic*>(pic);
        if (w <= 0 || h <= 0 || (src && (src->bw <= 0 || src->bh <= 0 || src->w <= 0 || src->h <= 0 || src->left < 0 || src->top < 0 || src->left + src->w > src->bw || src->top + src->h > src->bh)))
            return nullptr;
        while (a.glGetError()) {}
        EGLImageKHR in = EGL_NO_IMAGE_KHR, out = image(dst->eglClientBuffer());
        if (src) in = image(a.clientBuffer(src->buffer));
        EGLSyncKHR sync = EGL_NO_SYNC_KHR;
        GLuint tex[2];
        a.glGenTextures(2, tex);
        if (out != EGL_NO_IMAGE_KHR && (!src || in != EGL_NO_IMAGE_KHR)) {
            dst->markGuestShared();  // gfxstream 那边的缓存不算数了：取样以前重新绑，读回时从 RGBA 转
            a.glBindTexture(GL_TEXTURE_2D, tex[0]);
            a.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            a.imageTarget(GL_TEXTURE_2D, out);
            a.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[0], 0);
            if (a.glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
                const int tw = (int)dst->width(), th = (int)dst->height();
                a.glViewport(0, 0, tw, th);
                if (src) {
                    a.glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex[1]);
                    for (GLenum p : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) a.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, p, GL_LINEAR);
                    for (GLenum p : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) a.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, p, GL_CLAMP_TO_EDGE);
                    a.imageTarget(GL_TEXTURE_EXTERNAL_OES, in);
                    // 内存第 0 行就是画面最上面一行，两边都是，所以不用翻。目标比画面宽（宽是单数时补齐的）的部分跟着边上那一列
                    a.glUniform4f(mMap, (float)tw / w * src->w / src->bw, (float)th / h * src->h / src->bh, (float)src->left / src->bw, (float)src->top / src->bh);
                    // 色度两点一个，在裁剪的边上线性取样会沾到外面的绿色：这几边往里收一点
                    auto lo = [](int at, int size) { return (at ? at + 1.f : 0.f) / size; };
                    auto hi = [](int at, int size) { return (at < size ? at - 1.f : (float)at) / size; };
                    a.glUniform4f(mBox, lo(src->left, src->bw), lo(src->top, src->bh), hi(src->left + src->w, src->bw), hi(src->top + src->h, src->bh));
                    a.glDrawArrays(GL_TRIANGLES, 0, 3);
                } else {
                    a.glClearColor(0, 0, 0, 1);
                    a.glClear(GL_COLOR_BUFFER_BIT);
                }
                if (!a.glGetError()) sync = a.createSync(mDisplay, EGL_SYNC_FENCE_KHR, nullptr);
                a.glFlush();
            }
            a.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
        }
        a.glDeleteTextures(2, tex);
        if (in != EGL_NO_IMAGE_KHR) a.destroyImage(mDisplay, in);
        if (out != EGL_NO_IMAGE_KHR) a.destroyImage(mDisplay, out);
        return sync == EGL_NO_SYNC_KHR ? nullptr : std::make_shared<SyncFence>(mDisplay, sync);
    }

  private:
    EGLImageKHR image(void* buffer) {
        const EGLint attr[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        return buffer ? api().createImage(mDisplay, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, (EGLClientBuffer)buffer, attr) : EGL_NO_IMAGE_KHR;
    }

    EGLDisplay mDisplay = EGL_NO_DISPLAY;
    EGLContext mContext = EGL_NO_CONTEXT;
    EGLSurface mSurface = EGL_NO_SURFACE;
    ctxguard::Owner mOwner;
    GLuint mFbo = 0;
    GLint mMap = -1, mBox = -1;
};

}  // namespace

AhbTarget::AhbTarget(std::shared_ptr<gfxstream::host::gl::AhbStorage> s) : storage(std::move(s)) {
    w = (int)storage->width(), h = (int)storage->height();
}

std::unique_ptr<Canvas> openCanvas(std::string* why) {
    auto c = std::make_unique<GlCanvas>();
    if (!c->open(why)) return nullptr;
    return c;
}

}  // namespace vmmedia
