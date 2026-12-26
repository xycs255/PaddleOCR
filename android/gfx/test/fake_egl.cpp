// 云端用的假 libEGL.so（ctx_gl_test）：别的函数都落到真 Mesa 上，只在上下文这几个函数上装成手机，让测试能造出失败：
//   - 像安卓的包装层那样校验共享句柄：已经销毁的回 EGL_BAD_CONTEXT（Mesa 会直接去读那块内存）；
//   - 像 KGSL 那样每个进程的上下文有上限，超了回 EGL_BAD_ALLOC；
//   - 指定接下来几次 eglCreateContext、eglMakeCurrent 失败，和回什么错误码；
//   - eglCreateContext 看共享句柄以前停一会儿：把「共享的那个上下文正好在这时没了」的空当放大。
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <atomic>
#include <map>
#include <mutex>

#include "fake_egl.h"

#define EXPORT extern "C" __attribute__((visibility("default")))

static std::mutex gLock;
// 手机上还占着的上下文：销毁了但还在哪条线程上是当前的，驱动不会放（EGL 的规矩），也算
struct Ctx {
    int current = 0;
    bool dead = false;
};
static std::map<EGLContext, Ctx> gCtx;
static FakeEgl gF;
static thread_local EGLint tErr = 0;

static void* real(const char* name) {
    static void* h = dlopen("libEGL.so.1", RTLD_NOW);
    void* p = h ? dlsym(h, name) : nullptr;
    if (!p) fprintf(stderr, "fake_egl：没有 %s\n", name), abort();
    return p;
}
#define REAL(fn) (reinterpret_cast<decltype(&fn)>([] { static void* p = real(#fn); return p; }()))

EXPORT FakeEgl* fake_egl() { return &gF; }
EXPORT int fake_egl_live() {
    std::lock_guard<std::mutex> l(gLock);
    return (int)gCtx.size();
}

// 这条线程的当前上下文。线程不放就退出：算漏（手机驱动不保证替你放）
struct Cur {
    EGLContext c = EGL_NO_CONTEXT;
    ~Cur() {
        if (c != EGL_NO_CONTEXT) gF.exitCurrent++;
    }
};
static thread_local Cur tCur;
static void leave(EGLContext c) {  // 拿着 gLock
    auto i = gCtx.find(c);
    if (i != gCtx.end() && --i->second.current == 0 && i->second.dead) gCtx.erase(i);
}

static bool take(std::atomic<int>& n) {
    int v = n.load();
    while (v > 0)
        if (n.compare_exchange_weak(v, v - 1)) return true;
    return false;
}

EXPORT EGLContext eglCreateContext(EGLDisplay d, EGLConfig c, EGLContext share, const EGLint* a) {
    gF.creates++;
    if (share == EGL_NO_CONTEXT) gF.unshared++;
    if (int us = gF.shareWindowUs) usleep(us);
    std::lock_guard<std::mutex> l(gLock);
    auto alive = gCtx.find(share);
    if (share != EGL_NO_CONTEXT && (alive == gCtx.end() || alive->second.dead)) return gF.badShare++, tErr = EGL_BAD_CONTEXT, EGL_NO_CONTEXT;
    if (take(gF.failCreate) || (gF.limit > 0 && (int)gCtx.size() >= gF.limit)) return tErr = gF.error, EGL_NO_CONTEXT;
    EGLContext r = REAL(eglCreateContext)(d, c, share, a);
    if (r != EGL_NO_CONTEXT) gCtx[r];
    return r;
}

EXPORT EGLBoolean eglDestroyContext(EGLDisplay d, EGLContext c) {
    std::lock_guard<std::mutex> l(gLock);
    auto i = gCtx.find(c);
    if (i == gCtx.end() || i->second.dead) return tErr = EGL_BAD_CONTEXT, EGL_FALSE;
    i->second.dead = true;
    if (!i->second.current) gCtx.erase(i);
    return REAL(eglDestroyContext)(d, c);
}

EXPORT EGLBoolean eglMakeCurrent(EGLDisplay d, EGLSurface draw, EGLSurface read, EGLContext c) {
    if (c != EGL_NO_CONTEXT && take(gF.failCurrent)) return tErr = gF.error, EGL_FALSE;
    const EGLBoolean ok = REAL(eglMakeCurrent)(d, draw, read, c);
    if (ok && c != tCur.c) {
        std::lock_guard<std::mutex> l(gLock);
        if (c != EGL_NO_CONTEXT) gCtx[c].current++;
        if (tCur.c != EGL_NO_CONTEXT) leave(tCur.c);
        tCur.c = c;
    }
    return ok;
}

EXPORT EGLint eglGetError() {
    if (tErr) {
        const EGLint e = tErr;
        tErr = 0;
        return e;
    }
    return REAL(eglGetError)();
}

// 释放这条线程的 EGL 状态，当前上下文也放掉
EXPORT EGLBoolean eglReleaseThread() {
    if (tCur.c != EGL_NO_CONTEXT) {
        std::lock_guard<std::mutex> l(gLock);
        leave(tCur.c);
        tCur.c = EGL_NO_CONTEXT;
    }
    return REAL(eglReleaseThread)();
}
