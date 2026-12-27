// 着色器记账：手机驱动编了几个、链接几次、花了多少毫秒，客户机存下来的程序二进制读回来成没成、为什么没成。只记数，不改行为。
//
// 挂在翻译层调手机驱动的那张函数表上（GLDispatch，都是静态的函数指针），不用改 gfxstream 的补丁。
// 编译和链接的时间从调进驱动算到驱动答出状态为止：驱动可以先答应着，等有人问状态才真的编；翻译层编完、链接完马上就问。
//
// 客户机为什么总用不上存下来的二进制（读代码和几个底座的 libGLESv2_enc.so 得出，2026-12）：
//   应用（hwui）把 glGetProgramBinary 的结果存在自己的 cache 目录，冷启动时 glProgramBinary 读回，再问 GL_LINK_STATUS。
//   翻译层只在特性 GlProgramBinaryLinkStatus 打开时才去问驱动读回来没有，不开就一直答「没链接成」，应用从源码重编。我们没开。
//   不能直接打开，三种底座各有各的坎：
//   - 安卓 14：客户机驱动的 glProgramBinary 只把数据转过来，不更新自己记的链接状态和 uniform 表。这时照实答「成了」，Skia 不再重编，
//     而 glGetUniformLocation 一律被客户机驱动挡成 -1，glUniform* 也设不进去：花屏。放行「不含外部纹理的」也一样花。
//   - 安卓 15：会更新，但外部纹理不对。客户机驱动把源码里的 samplerExternalOES 换成 sampler2D 再送过来，自己记着是哪几个；手机驱动看到的
//     就是普通纹理，二进制里也只有这个。读回来时没有源码，那几个就去采 GL_TEXTURE_2D 上绑的那张：视频、相机的画面不对。
//   - 安卓 16、17：标记跟着二进制一起存，两样都对。但它给的格式号是自己的 1，而 GL_PROGRAM_BINARY_FORMATS 是直接转手机驱动的答案，
//     Skia 见 1 不在里面，根本不会来读（驱动的列表里碰巧有 1 除外，下面那一行会写出驱动的列表）。
//   特性是整个渲染器一份的，同一个 App 进程里前后两台虚拟机的底座可以不同，打开了就可能让安卓 14 的花屏。
// 手机驱动更新以后：hwui 拿 GL_VERSION 当缓存的身份，翻译层把手机驱动的版本串放在里面，换了驱动整份作废；驱动自己也会查，不认就答没链接成。
#pragma once

#include <GLES3/gl3.h>
#include <stdio.h>
#include <string.h>

#include <algorithm>
#include <chrono>
#include <map>
#include <mutex>
#include <string>
#include <vector>

#include "common/gl_dispatch.h"
#include "gfxstream/host/vmgfx_ctx.h"

namespace vmshader {

using Clock = std::chrono::steady_clock;

struct Times {
    int n = 0, bad = 0;
    double ms = 0, max = 0;
    void add(double t, bool ok) {
        n++, bad += !ok, ms += t, max = std::max(max, t);
    }
};
struct Counts {
    Times compile, link, load;  // load = glProgramBinary；bad 是驱动不认的，格式就不对的另外算在 format 里
    int format = 0, saves = 0;
    long long saveBytes = 0;
    std::map<uint64_t, Times> who;  // 哪个用图形的进程（按连上渲染器的先后数，0 = 渲染器自己）：编译和链接
};

inline double gHeadMs = 60000;  // 测试会改
inline std::mutex gLock;
inline Counts gCounts;
inline Clock::time_point gStart = Clock::now();
inline std::string gHead;       // 连上后头一分钟的那一份：合成器开机时编的都在里面
inline void (*gSay)(const std::string&) = nullptr;  // 往渲染器日志里写一行；拿着 gLock 叫的
inline bool gTruth = false;     // 渲染器开了 GlProgramBinaryLinkStatus
inline std::string gFormats;    // 手机驱动的 GL_PROGRAM_BINARY_FORMATS
inline std::vector<GLint> gFormatList;
inline bool gAsked = false;

// 换过以前的函数
inline decltype(GLDispatch::glCompileShader) rCompile = nullptr;
inline decltype(GLDispatch::glGetShaderiv) rShaderiv = nullptr;
inline decltype(GLDispatch::glLinkProgram) rLink = nullptr;
inline decltype(GLDispatch::glGetProgramiv) rProgramiv = nullptr;
inline decltype(GLDispatch::glProgramBinary) rLoad = nullptr;
inline decltype(GLDispatch::glGetProgramBinary) rSave = nullptr;
inline decltype(GLDispatch::glGetIntegerv) rIntegerv = nullptr;

// 这条线程正在等状态的那一个
struct Pending {
    enum { kNone, kCompile, kLink } what = kNone;
    GLuint name = 0;
    Clock::time_point at;
};
inline thread_local Pending tPending;

inline double since(Clock::time_point t) { return std::chrono::duration<double, std::milli>(Clock::now() - t).count(); }

// 一行话。拿着 gLock
inline std::string textLocked() {
    const Counts& c = gCounts;
    char b[640];
    int n = snprintf(b, sizeof(b), "编 %d 个（没编过 %d）共 %.0f ms，最慢 %.0f；链接 %d 次（没成 %d）共 %.0f ms，最慢 %.0f；"
                     "取走二进制 %d 次 %.1f MB，读回 %d 次共 %.0f ms：驱动认 %d，格式不对 %d，驱动不认 %d",
                     c.compile.n, c.compile.bad, c.compile.ms, c.compile.max, c.link.n, c.link.bad, c.link.ms, c.link.max, c.saves,
                     c.saveBytes / 1048576.0, c.load.n + c.format, c.load.ms, c.load.n - c.load.bad, c.format, c.load.bad);
    std::string s(b, std::min<size_t>(n > 0 ? n : 0, sizeof(b) - 1));
    if (c.load.n + c.format) s += gTruth ? "（照实告诉虚拟机）" : "（没告诉虚拟机成没成，它都当没成，从源码重编）";
    if (gAsked) s += "；手机驱动的格式 " + (gFormats.empty() ? "没有" : gFormats);
    auto top = std::max_element(c.who.begin(), c.who.end(), [](auto& x, auto& y) { return x.second.ms < y.second.ms; });
    if (top != c.who.end()) {
        char who[64] = "渲染器自己";
        if (top->first) snprintf(who, sizeof(who), "第 %llu 个用图形的进程", (unsigned long long)top->first);
        snprintf(b, sizeof(b), "；花得最多的是%s：%.0f ms", who, top->second.ms);
        s += b;
    }
    return s;
}

// 过了头一分钟以后的第一次，先把头一分钟的留下。摘要里按开头的「着色器」找这几行（VmEngine.shaderLines）
inline void headLocked() {
    if (!gHead.empty() || since(gStart) < gHeadMs) return;
    gHead = "着色器（连上后头一分钟）：" + textLocked();
    if (gSay) gSay(gHead);
}

inline void spent(Times Counts::*what, Clock::time_point from, bool ok) {
    const double ms = since(from);
    std::lock_guard<std::mutex> l(gLock);
    headLocked();
    (gCounts.*what).add(ms, ok);
    if (what == &Counts::load) return;
    const uint64_t puid = gfxstream::host::ctxguard::tPuid;  // 客户机说的，可以乱报：最多记这么多个
    if (gCounts.who.size() < 4096 || gCounts.who.count(puid)) gCounts.who[puid].add(ms, ok);
}

// 驱动认哪些格式：要有当前上下文，所以等第一次用到才问。只问一次
inline void askFormats() {
    {
        std::lock_guard<std::mutex> l(gLock);
        if (gAsked || !rIntegerv) return;
    }
    GLint n = 0;
    rIntegerv(GL_NUM_PROGRAM_BINARY_FORMATS, &n);
    std::vector<GLint> f(n > 0 && n <= 64 ? n : 0);
    if (!f.empty()) rIntegerv(GL_PROGRAM_BINARY_FORMATS, f.data());
    std::lock_guard<std::mutex> l(gLock);
    if (gAsked) return;
    gAsked = true, gFormatList = f;
    for (GLint v : f) {
        if (gFormats.size() > 80) return void(gFormats += "……");
        char b[16];
        snprintf(b, sizeof(b), "%s0x%x", gFormats.empty() ? "" : "、", (unsigned)v);
        gFormats += b;
    }
}

inline void GL_APIENTRY compile(GLuint shader) {
    tPending = {Pending::kCompile, shader, Clock::now()};
    rCompile(shader);
}
inline void GL_APIENTRY shaderiv(GLuint shader, GLenum pname, GLint* params) {
    rShaderiv(shader, pname, params);
    if (pname != GL_COMPILE_STATUS || tPending.what != Pending::kCompile || tPending.name != shader) return;
    tPending.what = Pending::kNone;
    spent(&Counts::compile, tPending.at, *params != GL_FALSE);
}
inline void GL_APIENTRY link(GLuint program) {
    tPending = {Pending::kLink, program, Clock::now()};
    rLink(program);
}
inline void GL_APIENTRY programiv(GLuint program, GLenum pname, GLint* params) {
    rProgramiv(program, pname, params);
    if (pname != GL_LINK_STATUS || tPending.what != Pending::kLink || tPending.name != program) return;
    tPending.what = Pending::kNone;
    spent(&Counts::link, tPending.at, *params != GL_FALSE);
}
inline void GL_APIENTRY load(GLuint program, GLenum format, const void* binary, GLsizei length) {
    askFormats();
    const auto from = Clock::now();
    rLoad(program, format, binary, length);
    GLint ok = GL_FALSE;
    rProgramiv(program, GL_LINK_STATUS, &ok);  // 只为了记账：翻译层不一定问
    {
        std::lock_guard<std::mutex> l(gLock);
        if (std::find(gFormatList.begin(), gFormatList.end(), (GLint)format) == gFormatList.end()) {
            headLocked();
            gCounts.format++;
            return;
        }
    }
    spent(&Counts::load, from, ok != GL_FALSE);
}
inline void GL_APIENTRY save(GLuint program, GLsizei size, GLsizei* length, GLenum* format, void* binary) {
    askFormats();
    GLsizei got = 0;  // 客户机可以不要长度
    rSave(program, size, &got, format, binary);
    if (length) *length = got;
    if (got <= 0) return;  // 没取成的不算
    std::lock_guard<std::mutex> l(gLock);
    headLocked();
    gCounts.saves++, gCounts.saveBytes += got;
}

// 渲染器初始化完、还没有虚拟机的指令时调一次。truth = 开了 GlProgramBinaryLinkStatus
inline void install(bool truth, void (*say)(const std::string&)) {
    gTruth = truth, gSay = say;
    if (rCompile || !GLDispatch::glCompileShader || !GLDispatch::glGetShaderiv || !GLDispatch::glLinkProgram || !GLDispatch::glGetProgramiv)
        return;
    rCompile = GLDispatch::glCompileShader, rShaderiv = GLDispatch::glGetShaderiv;
    rLink = GLDispatch::glLinkProgram, rProgramiv = GLDispatch::glGetProgramiv;
    rIntegerv = GLDispatch::glGetIntegerv;
    GLDispatch::glCompileShader = compile, GLDispatch::glGetShaderiv = shaderiv;
    GLDispatch::glLinkProgram = link, GLDispatch::glGetProgramiv = programiv;
    if ((rLoad = GLDispatch::glProgramBinary)) GLDispatch::glProgramBinary = load;
    if ((rSave = GLDispatch::glGetProgramBinary)) GLDispatch::glGetProgramBinary = save;
}

// 又连上一台虚拟机
inline void restart() {
    std::lock_guard<std::mutex> l(gLock);
    gCounts = {}, gHead.clear(), gStart = Clock::now();
}

// 「着色器：」到现在为止的一行；过了头一分钟，下面再有头一分钟的一行。一个都没有是空串
inline std::string text() {
    std::lock_guard<std::mutex> l(gLock);
    headLocked();
    const Counts& c = gCounts;
    if (!c.compile.n && !c.link.n && !c.load.n && !c.format && !c.saves) return "";
    return "着色器：" + textLocked() + (gHead.empty() ? "" : "\n" + gHead);
}

}  // namespace vmshader
