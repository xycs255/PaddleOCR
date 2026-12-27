// 画面直接送手机的合成器（VMGFX_DIRECT=1，gfxstream 里的 gl/direct_present.cpp）：真的 vmgfx + gfxstream + Mesa，这里当虚拟机的
// hwc3，窗口是真的 X 窗口（Xvfb），手机的合成器是假的（fake_sc.cpp）。每一步都看「用户眼前的画面」：上面有图层就是图层，
// 没有就是窗口。同样的步骤开、关各跑一遍，check-gfx.sh 对两边的画面，必须逐点一样。
//   present_gl_test off     开关没开：不许有图层
//   present_gl_test on      每一帧都要从图层送
//   present_gl_test full    窗口接上时图形上下文用完了（假的是 fake_egl.cpp）：有了空位要自己接上
//   present_gl_test fail    FAKE_SC_FAIL / FAKE_AHB_FAIL 设了某种失败：要退回窗口，画面不能断、不能旧
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <linux/sync_file.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>
#include <zlib.h>

#include <atomic>
#include <string>
#include <thread>
#include <vector>

#include "../vmgfx.h"
#include "fake_egl.h"
#include "OpenGLESDispatch/EGLDispatch.h"
#include "gfxstream/host/hwc2.h"
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#undef None
#undef Status
#include "renderControl_opcodes.h"

using namespace gfxstream::host;
namespace gfxstream { namespace host { bool vmgfxSetRecordWindow(void* window, int width, int height); extern void (*g_vmgfx_posted)(); } }

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static int fd = -1;
static std::string in;
static int gInputs = 0;  // 收到几批触摸
static void msg(uint32_t id, uint32_t type, const std::string& d) {
    uint32_t h[3] = {id, type, (uint32_t)d.size()};
    std::string b = std::string((char*)h, 12) + d;
    if (write(fd, b.data(), b.size()) != (ssize_t)b.size()) perror("write");
}
static bool one() {
    uint32_t h[3];
    if (recv(fd, h, 12, MSG_WAITALL) != 12) return false;
    std::string d(h[2], '\0');
    if (h[2] && recv(fd, &d[0], h[2], MSG_WAITALL) != (ssize_t)h[2]) return false;
    if (h[0] == 1 && h[1] == 2) in += d;
    if (h[1] == 7) gInputs++;
    return true;
}
static std::string call(uint32_t op, const std::vector<uint32_t>& a, size_t want, const std::string& tail = "") {
    std::vector<uint32_t> q = {op, (uint32_t)(8 + a.size() * 4 + tail.size())};
    q.insert(q.end(), a.begin(), a.end());
    in.clear();
    const std::string all = std::string((char*)q.data(), q.size() * 4) + tail;
    for (size_t i = 0; i < all.size(); i += 1 << 19) msg(1, 2, all.substr(i, 1 << 19));
    while (in.size() < want && one()) {}
    if (in.size() < want) fprintf(stderr, "失败 客户机等不到 %u 的回话\n", op), fflush(stderr), _exit(3);
    return in;
}
static uint32_t num(const std::string& r) {
    uint32_t v = 0;
    if (r.size() == 4) memcpy(&v, r.data(), 4);
    return v;
}

// 假的手机合成器（没有顶替库时是空的）
template <class F> static F* sym(const char* n) { return (F*)dlsym(RTLD_DEFAULT, n); }
static int (*scScreen)(void*, int, int, uint32_t*);
static int (*scShown)();

// 假栅栏不是真的 sync_file：渲染器来问什么时候响的，由 fake_ahb.cpp 答
extern "C" int ioctl(int f, unsigned long what, ...) noexcept {
    va_list a;
    va_start(a, what);
    void* p = va_arg(a, void*);
    va_end(a);
    if (what != SYNC_IOC_FILE_INFO) return (int)syscall(SYS_ioctl, f, what, p);
    static auto* at = sym<int64_t(int)>("fake_fence_time");
    const int64_t t = at ? at(f) : -1;
    if (t < 0) return errno = ENOTTY, -1;
    auto* i = (sync_file_info*)p;
    i->status = t > 0;
    if (i->num_fences && i->sync_fence_info) ((sync_fence_info*)(uintptr_t)i->sync_fence_info)->timestamp_ns = t;
    i->num_fences = 1;
    return 0;
}
static int openFds() {
    int n = 0;
    if (DIR* d = opendir("/proc/self/fd")) {
        while (readdir(d)) n++;
        closedir(d);
    }
    return n;
}

constexpr int W = 180, H = 320;
static Display* x;
static Window win;
static int winW, winH;

static std::vector<uint32_t> grabNow(Window w, int ww, int hh) {
    std::vector<uint32_t> px((size_t)ww * hh, 0xdead);
    XSync(x, 0);
    if (XImage* im = XGetImage(x, w, 0, 0, ww, hh, AllPlanes, ZPixmap)) {
        for (int j = 0; j < hh; j++)
            for (int i = 0; i < ww; i++) px[(size_t)j * ww + i] = XGetPixel(im, i, j) & 0xffffff;
        XDestroyImage(im);
    }
    return px;
}
// 刚交的帧要过一会儿才到 X 那边：等到有内容、而且连着两次一样
static std::vector<uint32_t> grab(Window w, int ww, int hh) {
    std::vector<uint32_t> a, b;
    for (int i = 0; i < 40; i++) {
        usleep(50000);
        b = grabNow(w, ww, hh);
        bool lit = false;
        for (uint32_t v : b) lit |= v != 0;
        if (lit && a == b) break;
        a.swap(b);
    }
    return b;
}
static Window make(int w, int h, int left = 0) {
    Window n = XCreateSimpleWindow(x, DefaultRootWindow(x), left, 0, w, h, 0, 0, 0);
    XMapWindow(x, n), XSync(x, 0);
    return n;
}
static void* id(Window w) { return (void*)(uintptr_t)w; }
static void show(int w, int h) {
    winW = w, winH = h, win = make(w, h);
    vmgfx_set_window(id(win), w, h);
}
static bool gOnLayer;
static std::vector<uint32_t> seen() {  // 用户眼前的画面
    std::vector<uint32_t> px((size_t)winW * winH, 0xbeef);
    gOnLayer = scScreen && scScreen(id(win), winW, winH, px.data()) > 0;
    return gOnLayer ? px : grab(win, winW, winH);
}
static uint32_t crcOf(const std::vector<uint32_t>& px) { return crc32(0, (const Bytef*)px.data(), px.size() * 4); }
static void picture(const char* label) {
    const auto px = seen();
    size_t lit = 0;
    for (uint32_t v : px) lit += v != 0;
    CHECK(lit > px.size() / 2);
    printf("画面 %s %08x\n", label, crcOf(px));
}

static std::vector<uint32_t> cb;
static int gTurn = 0;
static void paint(uint32_t handle, int seed, int a) {
    std::string px(W * H * 4, '\0');
    for (int j = 0; j < H; j++)
        for (int i = 0; i < W; i++) {
            unsigned char* p = (unsigned char*)&px[(j * W + i) * 4];
            p[0] = (i * 3 + seed * 70 + 20) % 256 * a / 255, p[1] = (j * 5 + seed * 30) % 256 * a / 255, p[2] = (i + j) % 256 * a / 255, p[3] = a;
        }
    call(OP_rcUpdateColorBuffer, {handle, 0, 0, W, H, 0x1908, 0x1401, W * H * 4}, 4, px);
}
// hwc3 出一帧：两个图层合成，再要一个栅栏
static void compose(int shift) {
    const uint32_t L = 2;
    std::string dev(sizeof(ComposeDevice_v2) + L * sizeof(ComposeLayer), '\0');
    auto* d = (ComposeDevice_v2*)&dev[0];
    d->version = 2, d->displayId = 0, d->targetHandle = cb[2 + gTurn++ % 3], d->numLayers = L;
    for (uint32_t i = 0; i < L; i++) {
        auto& l = d->layer[i];
        l.cbHandle = cb[i], l.composeMode = HWC2_COMPOSITION_DEVICE;
        l.displayFrame = i ? hwc_rect_t{10, shift % 100, 110, shift % 100 + 90} : hwc_rect_t{0, 0, W, H};
        l.crop = i ? hwc_frect_t{0, 0, 100, 90} : hwc_frect_t{0, 0, W, H};
        l.blendMode = i ? HWC2_BLEND_MODE_PREMULTIPLIED : HWC2_BLEND_MODE_NONE, l.alpha = 1, l.color = {0, 0, 0, 0}, l.transform = HWC_TRANSFORM_NONE;
    }
    call(OP_rcComposeAsync, {(uint32_t)dev.size(), (uint32_t)dev.size()}, 0, dev);
}
static void takeFence() {
    const std::string r = call(OP_rcCreateSyncKHR, {0x3144, 8, 0x3145, 0xffffffff, 8, 1, 8, 8}, 16);
    uint32_t h[4];
    memcpy(h, r.data(), 16);
    CHECK(h[0] || h[1]);
    call(OP_rcDestroySyncKHRAsync, {h[0], h[1]}, 0);
}
static void frame(int shift) { compose(shift), takeFence(); }

// 上一帧的栅栏客户机没来取，这一帧又走老路（version 1 不归「一次做完」管）：要的栅栏必须是现建的，拿到旧的等于提前放行
static decltype(gfxstream::host::gl::s_egl.eglCreateSyncKHR) gRealSync;
static std::atomic<int> gSyncs{0};
static EGLSyncKHR EGLAPIENTRY countSync(EGLDisplay d, EGLenum t, const EGLint* a) { return gSyncs++, gRealSync(d, t, a); }
static void leftOver() {
    auto& real = gfxstream::host::gl::s_egl.eglCreateSyncKHR;
    call(OP_rcGetFBParam, {1}, 4);
    gRealSync = real, real = countSync;
    compose(40);
    std::string dev(sizeof(ComposeDevice) + sizeof(ComposeLayer), '\0');
    auto* d = (ComposeDevice*)&dev[0];
    d->version = 1, d->targetHandle = cb[2 + gTurn++ % 3], d->numLayers = 1;
    d->layer[0].cbHandle = cb[0], d->layer[0].composeMode = HWC2_COMPOSITION_DEVICE, d->layer[0].alpha = 1;
    d->layer[0].displayFrame = {0, 0, W, H}, d->layer[0].crop = {0, 0, W, H}, d->layer[0].blendMode = HWC2_BLEND_MODE_NONE;
    call(OP_rcComposeAsync, {(uint32_t)dev.size(), (uint32_t)dev.size()}, 0, dev);
    call(OP_rcGetFBParam, {1}, 4);  // 等它做完
    const int n = gSyncs;
    takeFence();
    CHECK(gSyncs > n);
    real = gRealSync;
}

// 「和真机对比」的触摸计时：要到这一帧交给手机才停。装作交缓冲要多花 40 毫秒，这 40 毫秒必须算进去
static void (*gPosted)();
static std::atomic<int> gHanded{0};
static void slowPosted() { usleep(40000), gHanded++, gPosted(); }
static void tapProbe() {
    const char ev[8] = {};  // 空的一帧
    long long got = 0;
    auto start = [&](int quiet, int wait) {
        const int n = gInputs;
        std::thread t([&got, &ev, quiet, wait] { got = vmgfx_input_probe(ev, 1, quiet, wait); });
        while (gInputs == n && one()) {}
        return t;
    };
    call(OP_rcGetFBParam, {1}, 4);
    usleep(100000);
    gPosted = g_vmgfx_posted, g_vmgfx_posted = slowPosted;
    std::thread t = start(60, 5000);
    usleep(20000);
    frame(22);
    t.join();
    CHECK(got >= 60000000 && got < 4000000000ll);
    CHECK(vmgfx_input_probe(ev, 1, 60000, 10) == -1);  // 刚动过
    usleep(100000);
    const int n = gHanded;
    t = start(60, 600);
    vmgfx_set_window(nullptr, 0, 0), vmgfx_set_window(id(win), winW, winH);  // 窗口重新接上会重画一次，不是触摸引起的
    t.join();
    CHECK(gHanded > n && got == -3);
    g_vmgfx_posted = gPosted;
}

// 手指上划，松手，一直在出帧：滑动的账（slidelog.h）要和真的送了多少帧对得上，手机肯不肯说上屏的时刻都要老实
static void touch(int phase, int y) {
    struct { uint16_t type, code; int32_t value; } e[6];
    int n = 0;
    e[n++] = {3, 0x2f, 0};
    if (phase == 0) e[n++] = {3, 0x39, 7};
    if (phase == 2) e[n++] = {3, 0x39, -1}, e[n++] = {1, 0x14a, 0};
    else e[n++] = {3, 0x35, 9000}, e[n++] = {3, 0x36, y};
    if (phase == 0) e[n++] = {1, 0x14a, 1};
    e[n++] = {0, 0, 0};
    CHECK(vmgfx_input(e, n) == 0);
}
static int field(const std::string& l, const char* k) {
    const size_t i = l.find(std::string(k) + "=");
    return i == std::string::npos ? -999 : atoi(l.c_str() + i + strlen(k) + 1);
}
static void slide(bool direct, bool on) {
    for (int i = 0; i < 100; i++) frame(i);  // 前面留下的栅栏都收完
    usleep(300000);
    const int fds = openFds();
    vmgfx_slide_on(on, 120000, 60);
    touch(0, 20000);
    usleep(20000);
    for (int f = 0; f < 40; f++) {
        if (f < 20) touch(1, 19000 - f * 500);
        if (f == 20) touch(2, 0);
        call(OP_rcFlushWindowColorBufferAsync, {0}, 0);
        frame(f % 25 == 24 ? 23 * 3 : f * 3);
        call(OP_rcGetFBParam, {1}, 4);
        usleep(f == 30 ? 90000 : 16000);
    }
    char b[4096];
    CHECK(vmgfx_slides(b, sizeof b) == 0);  // 还没完
    usleep(1300000);
    vmgfx_slides(b, sizeof b);
    const std::string l = b;
    printf("滑动 %s", l.c_str());
    if (!on) {
        CHECK(l.empty());
        return;
    }
    const bool egl = getenv("FAKE_FRAME_TIMES") && !direct;
    CHECK(vmgfx_slides(b, sizeof b) == 0);
    CHECK(field(l, "n") == 1 && field(l, "same") == 1 && field(l, "come") >= 16);
    CHECK(field(l, "real") == (direct || egl));
    CHECK(l.find("hz=60/120/120/60") != std::string::npos);
    CHECK(l.find(direct || egl ? "see=11" : "see=10") != std::string::npos);
    const int got = field(l, "got"), drop = field(l, "drop"), unk = field(l, "unk");
    CHECK(got + drop + unk <= 39 && got + drop + unk >= (direct || egl ? 35 : 39));
    if (egl) CHECK(drop >= 4 && drop <= 6 && unk == 0);
    if (!direct && !egl) CHECK(drop == 0 && got == 39);
    CHECK(field(l, "late") >= 1);  // 第 30 帧以后停了 90 毫秒
    for (int i = 0; i < 20; i++) frame(i), usleep(5000);
    usleep(300000);
    CHECK(openFds() <= fds + 4);  // 栅栏都关了
}

// 上下文用完的时候窗口接不上（假的 libEGL.so）：隔一会儿要自己接上，不能一直黑着；等的时候窗口断开了就不再接
static int full() {
    void* lib = dlopen("libEGL.so", RTLD_NOW);
    auto get = lib ? (FakeEgl * (*)()) dlsym(lib, "fake_egl") : nullptr;
    auto live = lib ? (int (*)())dlsym(lib, "fake_egl_live") : nullptr;
    if (!get || !live) return fprintf(stderr, "失败 没用上假的 libEGL.so\n"), 1;
    FakeEgl& f = *get();
    show(W, H);
    frame(5);
    const auto want = grab(win, W, H);
    vmgfx_set_window(nullptr, 0, 0);
    const int n = live();
    f.limit = n;
    XClearWindow(x, win), XSync(x, 0);
    vmgfx_set_window(id(win), W, H);
    CHECK(live() == n && grab(win, W, H) != want);  // 没接上
    usleep(500000);
    CHECK(f.creates > 0 && grab(win, W, H) != want);  // 试过了还是满的
    f.limit = 0;
    for (int i = 0; i < 400 && grabNow(win, W, H) != want; i++) usleep(20000);  // grab() 没画面时一次就要 2 秒
    CHECK(grabNow(win, W, H) == want);
    frame(9);
    CHECK(grab(win, W, H) != want);  // 接着画
    vmgfx_set_window(nullptr, 0, 0);
    f.limit = live();
    vmgfx_set_window(id(win), W, H), vmgfx_set_window(nullptr, 0, 0);
    f.limit = 0;
    const int made = f.creates;
    usleep(800000);
    CHECK(f.creates == made);
    return 0;
}

int main(int argc, char** argv) {
    const std::string mode = argc > 1 ? argv[1] : "off";
    const bool on = mode == "on", fail = mode == "fail";
    setenv("VMGFX_FEATURES", "GlAsyncSwap:enabled,AsyncComposeSupport:enabled", 1);
    if (on || fail) setenv("VMGFX_DIRECT", "1", 1);
    if (!dlopen("libandroid.so", RTLD_NOW | RTLD_GLOBAL)) CHECK(!on);
    scScreen = sym<int(void*, int, int, uint32_t*)>("fake_sc_screen");
    scShown = sym<int()>("fake_sc_shown");
    auto early = sym<int()>("fake_sc_early"), live = sym<int()>("fake_sc_live");
    XInitThreads();
    x = XOpenDisplay(nullptr);
    if (!x) return fprintf(stderr, "没有 X\n"), 1;
    char dir[] = "/tmp/vmpresentXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string sock = std::string(dir) + "/pipe";
    std::thread([&] { vmgfx_run(sock.c_str(), W, H); }).detach();
    for (int i = 0; i < 1000 && fd < 0; i++) {
        fd = socket(AF_UNIX, SOCK_STREAM, 0);
        sockaddr_un sun{};
        sun.sun_family = AF_UNIX;
        strcpy(sun.sun_path, sock.c_str());
        if (connect(fd, (sockaddr*)&sun, sizeof(sun))) close(fd), fd = -1, usleep(10000);
    }
    timeval tv = {30, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    msg(1, 1, ""), msg(1, 2, std::string("pipe:opengles") + std::string(1, '\0')), msg(1, 2, std::string(4, '\0'));

    for (int i = 0; i < 5; i++) cb.push_back(num(call(OP_rcCreateColorBufferDMA, {W, H, 0x1908, 0}, 4)));
    for (int i = 0; i < 5; i++) paint(cb[i], i, i == 1 ? 120 : 255);
    if (mode == "full") {
        const int bad = full();
        unlink(sock.c_str()), rmdir(dir);
        fprintf(stderr, "present_gl_test %s：%d 项通过，%d 项失败\n", mode.c_str(), gPass, gFail);
        _exit(gFail || bad ? 1 : 0);
    }
    const int shown0 = scShown ? scShown() : 0;
    show(W, H);
    for (int f = 0; f < 6; f++) {
        frame(f * 13);
        picture(("合成" + std::to_string(f)).c_str());
        CHECK(!on || gOnLayer);
        CHECK(!fail || !getenv("LATE") || f < 3 || !gOnLayer);
    }
    // 合成直接画进送显的缓冲，target 是旧的；重新要一遍画面时必须还是最后一帧
    if (vmgfx_paint_window()) {
        const auto layer = seen();
        CHECK(on ? gOnLayer : fail);
        CHECK(grab(win, W, H) == layer);  // App 从窗口取像素的截图
    } else {
        CHECK(!on);
    }
    picture("截图以后");
    frame(77);
    if (on) CHECK(grab(win, W, H) != seen());  // 平时窗口里不画
    picture("截图以后的下一帧");
    call(OP_rcFBPost, {cb[1]}, 0);  // 没有应用图层、只有一整块的那条路
    call(OP_rcGetFBParam, {1}, 4);
    picture("整块");
    frame(33);
    picture("又合成");
    XSync(x, 0);

    show(H, W);  // 手机转成横的，客户机的面板还是竖的
    picture("横屏刚接上");
    frame(50);
    picture("横屏");
    CHECK(!on || gOnLayer);
    vmgfx_set_window(nullptr, 0, 0);
    if (scScreen) CHECK(scScreen(id(win), winW, winH, std::vector<uint32_t>(winW * winH).data()) == 0);  // 断开了就不能还盖着
    frame(60), frame(61);
    show(W, H);
    picture("后台回来");
    frame(5);
    picture("后台回来的下一帧");

    // 录屏：每一帧还要再画一份
    const Window rec = make(W, H, 330);  // 不能盖住显示窗口：被盖住的 X 窗口取不到像素
    CHECK(vmgfxSetRecordWindow(id(rec), W, H));
    frame(20);
    picture("录着");
    CHECK(grab(rec, W, H) == seen());
    CHECK(!on || gOnLayer);
    vmgfxSetRecordWindow(nullptr, 0, 0);
    frame(21);
    picture("录完");
    tapProbe();
    picture("量完触摸");
    leftOver();
    picture("没人取栅栏");

    // 画着的时候窗口一直断开、接上；再连着快画。不死锁、不画手机还没放开的缓冲
    std::atomic<bool> stop{false};
    std::thread flip([&] {
        while (!stop) vmgfx_set_window(nullptr, 0, 0), usleep(3000), vmgfx_set_window(id(win), W, H), usleep(15000);
    });
    for (int f = 0; f < 60; f++) frame(f);
    stop = true, flip.join();
    for (int f = 0; f < 60; f++) frame(f * 7);
    picture("快画以后");
    if (on) CHECK(gOnLayer && scShown() - shown0 > 70);
    if (mode == "off" && scShown) CHECK(scShown() == 0);
    if (on || mode == "off") slide(on, !getenv("SLIDE_OFF"));
    vmgfx_set_window(nullptr, 0, 0);
    if (scScreen) {
        scScreen(id(win), W, H, std::vector<uint32_t>(W * H).data());
        for (int i = 0; i < 200 && live(); i++) usleep(5000);
        CHECK(early() == 0);
        if (!getenv("HOLD")) CHECK(live() == 0);
    }
    unlink(sock.c_str()), rmdir(dir);
    fprintf(stderr, "present_gl_test %s：%d 项通过，%d 项失败\n", mode.c_str(), gPass, gFail);
    fflush(stdout), fflush(stderr);
    _exit(gFail ? 1 : 0);
}
