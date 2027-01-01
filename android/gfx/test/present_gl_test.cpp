// 画面直接送手机的合成器（VMGFX_DIRECT=1，gfxstream 里的 gl/direct_present.cpp）：真的 vmgfx + gfxstream + Mesa，这里当虚拟机的
// hwc3，窗口是真的 X 窗口（Xvfb），手机的合成器是假的（fake_sc.cpp）。每一步都看「用户眼前的画面」：上面有图层就是图层，
// 没有就是窗口。同样的步骤开、关各跑一遍，check-gfx.sh 对两边的画面，必须逐点一样。
//   present_gl_test off     开关没开：不许有图层
//   present_gl_test on      每一帧都要从图层送
//   present_gl_test full    窗口接上时图形上下文用完了（假的是 fake_egl.cpp）：有了空位要自己接上
//   present_gl_test async   客户机的 GPU 画的整屏（rcFBPost）直接送：不等显卡画完就回话（gl/post_async.h）。VMGFX_POST_ASYNC=0 时每帧都等，
//                           两边送上去的画面和次序要一样；STUCK=1 = 栅栏一直不响
//   present_gl_test pick    用哪一块缓冲（gl/direct_present.h）：假的手机按 8.33 毫秒一拍、回调以后 6 毫秒才用完。新的挑法不许等，
//                           以前的（vmgfx_tune 改过去）会等；第四块建不出来、换尺寸、断开窗口、来回改都不卡死、不漏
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
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>
#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <map>
#include <mutex>
#include <random>
#include <string>
#include <thread>
#include <vector>

#include "../vmbuf_server.h"
#include "../vmgfx.h"
#include "fake_egl.h"
#include "OpenGLESDispatch/EGLDispatch.h"
#include "gfxstream/host/dma_device.h"
#include "gfxstream/host/hwc2.h"
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#undef None
#undef Status
#include "renderControl_opcodes.h"

using namespace gfxstream::host;
namespace gfxstream { namespace host { bool vmgfxSetRecordWindow(void* window, int width, int height); extern void (*g_vmgfx_posted)(bool); extern void (*g_vmgfx_drawn)(int64_t); } }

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
static void (*gPosted)(bool);
static std::atomic<int> gHanded{0};
static void slowPosted(bool late) { usleep(40000), gHanded++, gPosted(late); }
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
    CHECK(l.find("hz=60/120/120/60") != std::string::npos && l.find(" part=") != std::string::npos);
    CHECK(l.find(direct || egl ? "see=11" : "see=10") != std::string::npos);
    const int got = field(l, "got"), drop = field(l, "drop"), unk = field(l, "unk");
    CHECK(got + drop + unk <= 39 && got + drop + unk >= (direct || egl ? 35 : 39));
    if (egl) CHECK(drop >= 4 && drop <= 6 && unk == 0);
    if (!direct && !egl) CHECK(drop == 0 && got == 39);
    CHECK(field(l, "lates") >= 1);  // 第 30 帧以后停了 90 毫秒
    // 那时手已经松开，应用一帧没交（快要合成了才交）：单独数。没有手机的合成器时应用交帧也看得到
    // 假手机每 7 帧丢一帧，正好丢了停下以前的那一帧时，空档从再前一帧算起、里面有它那一次交帧（最长的那条明细里交了 2 次以上）：按规矩不算
    const size_t bad = l.find(" bad=");
    const std::string longest = bad == std::string::npos ? "" : l.substr(bad, l.find_first_of(",\n", bad) - bad);
    const bool lost = egl && atoi(longest.c_str() + longest.rfind(':') + 1) >= 2;
    CHECK(field(l, "v") == 3 && field(l, "skip") >= 0 && field(l, "rest") == (lost ? 0 : 1));
    CHECK(lost ? field(l, "miss3") == field(l, "miss") : field(l, "miss3") < field(l, "miss"));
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

// ---- 不等显卡画完就回话 ----
// 客户机的 GPU 直接画的一块缓冲：从 vmbuf 拿 fd，写内存
struct Shared {
    uint32_t handle = 0;
    int fd = -1;
    VmbufRep r{};
    uint8_t* map = nullptr;
};
static Shared gShared[4];
static int (*gpuWrote)(int);
static void (*gpuSlow)(int);
static int (*gpuPending)();
static void (*failDup)(int);
static int (*rangAt)(int64_t);
static bool gAsync;  // 这一次应该不等
static std::string gVmbuf;

static Shared share(uint32_t handle, int w = W, int h = H) {
    Shared s;
    s.handle = handle;
    const int k = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    sockaddr_un sun{};
    sun.sun_family = AF_UNIX;
    strcpy(sun.sun_path, gVmbuf.c_str());
    if (connect(k, (sockaddr*)&sun, sizeof(sun))) return perror("vmbuf"), s;
    VmbufReq q{kVmbufMagic, kVmbufGet, 1, handle, 0, 0, 0, 0};
    send(k, &q, sizeof(q), 0);
    alignas(cmsghdr) char ctl[256];
    iovec iov = {&s.r, sizeof(s.r)};
    msghdr mh{};
    mh.msg_iov = &iov, mh.msg_iovlen = 1, mh.msg_control = ctl, mh.msg_controllen = sizeof(ctl);
    if (recvmsg(k, &mh, 0) == sizeof(s.r) && !s.r.err)
        if (cmsghdr* cm = CMSG_FIRSTHDR(&mh)) memcpy(&s.fd, CMSG_DATA(cm), sizeof(int));
    close(k);
    if (s.fd >= 0) s.map = (uint8_t*)mmap(nullptr, s.r.size, PROT_READ | PROT_WRITE, MAP_SHARED, s.fd, 0);
    if (s.map == MAP_FAILED) s.map = nullptr;
    CHECK(s.map && (int)s.r.width == w && (int)s.r.height == h);
    return s;
}
// 客户机画第 seed 幅；返回手机的合成器该看到的（和 fake_sc_order 一样的算法）
static uint32_t draw(Shared& s, uint32_t seed) {
    CHECK(gpuWrote(s.fd) == 0);
    uint32_t h = 2166136261u;
    for (int j = 0; j < H; j++)
        for (int i = 0; i < W; i++) {
            const uint8_t p[4] = {(uint8_t)(i * 3 + seed * 70 + 20), (uint8_t)(j * 5 + seed * 30), (uint8_t)(i + j + (seed >> 3)), 255};
            memcpy(s.map + (size_t)j * s.r.stride + i * 4, p, 4);
            h = (h ^ (uint32_t)(p[0] << 16 | p[1] << 8 | p[2])) * 16777619u;
        }
    return h;
}
static void post(const Shared& s) {  // 客户机的 hwc3：送显，再问一句话等它做完
    call(OP_rcFBPost, {s.handle}, 0);
    call(OP_rcGetFBParam, {1}, 4);
}
static long long stat(const char* k) {
    char b[4096];
    vmgfx_vmbuf_stats(b, sizeof b);
    const char* at = strstr(b, (std::string(" ") + k + "=").c_str());
    return at ? atoll(at + strlen(k) + 2) : -1;
}
static std::mutex gDrawnLock;
static std::vector<int64_t> gDrawn;  // 说过画完的时刻
static std::atomic<int> gLate{0};       // 交出去时没画完的
static void (*gRealDrawn)(int64_t);
static void noteLate(bool late) {
    if (late) gLate++;
    gPosted(late);
}
static void noteDrawn(int64_t at) {
    {
        std::lock_guard<std::mutex> l(gDrawnLock);
        gDrawn.push_back(at);
    }
    gRealDrawn(at);
}
static int64_t nowMs() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000ll + t.tv_nsec / 1000000;
}
static std::vector<uint32_t> gWant;  // 送上去的每一幅，按次序
static uint32_t gSeed = 1;
static int gAt = 0;
static void turn() {  // 轮着用三块，送完马上把上一帧那块重新画掉一部分（客户机的 SurfaceFlinger 最早能这么做）
    Shared& s = gShared[gAt++ % 3];
    gWant.push_back(draw(s, gSeed++));
    post(s);
    CHECK(gpuPending() <= 1);  // 最多这一帧还没画完：上一帧的一定读完了
}
static std::vector<uint32_t> order() {  // 手机的合成器一幅一幅看到的
    std::vector<uint32_t> got(20000);
    got.resize(sym<int(uint32_t*, int)>("fake_sc_order")(got.data(), (int)got.size()));
    return got;
}
// 窗口接上、截图时重画一次，是渲染器的界面线程过一会儿才做的：等它做完，不然和下一帧谁先谁后说不准
static void repainted() {
    gWant.push_back(gWant.back());
    for (int i = 0; i < 1000 && order().size() < gWant.size(); i++) usleep(2000);
}
static void reattach() { vmgfx_set_window(id(win), W, H), repainted(); }
static void warm() {  // 走到平常的样子：编号没有连着来过，尺寸也没换
    for (int i = 0; i < 10; i++) turn();
}

static void asyncSteady() {
    auto* told = sym<int(int)>("fake_sc_told");
    auto* unready = sym<int()>("fake_sc_unready");
    gpuSlow(60);
    warm();
    const int t0 = told(0), t1 = told(1), t2 = told(2), u0 = unready();
    const long long a0 = stat("post_async"), f0 = stat("post_finish");
    size_t d0;
    {
        std::lock_guard<std::mutex> l(gDrawnLock);
        d0 = gDrawn.size();
    }
    const int late0 = gLate;
    int early = 0;
    for (int i = 0; i < 12; i++) {
        turn();
        early += gpuPending() == 1;  // 回话的时候这一帧还没画完
        usleep(i % 3 * 30000);
    }
    CHECK(gAsync ? early >= 9 : early == 0);
    CHECK(gAsync ? unready() - u0 >= 9 : unready() == u0);  // 交给手机的时候栅栏还没响
    CHECK(stat("post_async") - a0 == (gAsync ? 12 : 0) && stat("post_finish") - f0 == (gAsync ? 0 : 12));
    CHECK(stat("post_timeout") == 0);
    // 第二帧起不再说位置、层级；关着时照旧每帧都说
    CHECK(told(0) - t0 == (gAsync ? 0 : 12) && told(1) - t1 == (gAsync ? 0 : 24) && told(2) - t2 == (gAsync ? 0 : 12));
    CHECK(gLate - late0 == (gAsync ? 12 : 0));
    std::lock_guard<std::mutex> l(gDrawnLock);
    CHECK(gDrawn.size() - d0 == (gAsync ? 12u : 0u));  // 每一帧画完的时刻说一次，就是栅栏响的时刻
    for (size_t i = d0; i < gDrawn.size(); i++) CHECK(rangAt(gDrawn[i]));
}
// 靠不住的时候当场等完
static void asyncAtOnce() {
    gpuSlow(40);
    warm();
    auto sync = [&](const char* what, auto&& f) {
        const long long a = stat("post_async");
        f();
        if (stat("post_async") != a || gpuPending()) gFail++, fprintf(stderr, "失败 %s：没有当场等完\n", what);
        else gPass++;
    };
    auto normal = [&] {
        const long long a = stat("post_async");
        turn();
        CHECK(stat("post_async") - a == gAsync);
    };
    normal();
    sync("同一个编号", [] {
        Shared& s = gShared[(gAt - 1) % 3];
        gWant.push_back(draw(s, gSeed++)), post(s);
    });
    for (int i = 0; i < 8; i++) sync("同一个编号以后", turn);
    normal(), normal();
    sync("窗口断开", [] { vmgfx_set_window(nullptr, 0, 0); });
    sync("窗口接上", reattach);
    normal(), normal();  // 重画的那次是第一帧，当场等的
    const Window rec = make(W, H, 330);
    sync("开始录屏", [&] { CHECK(vmgfxSetRecordWindow(id(rec), W, H)); });
    sync("录着", turn);
    CHECK(grab(rec, W, H) == seen());
    vmgfxSetRecordWindow(nullptr, 0, 0);
    normal(), normal();
    sync("截图", [] { CHECK(vmgfx_paint_window()); repainted(); });
    CHECK(grab(win, W, H) == seen());
    picture("截图以后");
    warm();
    sync("导不出栅栏", [] { failDup(1), turn(), failDup(0); });
    normal();
    picture("都试过以后");
}
static void asyncMany() {  // 一千帧：栅栏都关了
    gpuSlow(1);
    warm();
    usleep(100000);
    const int fds = openFds();
    for (int i = 0; i < 1000; i++) turn();
    usleep(100000);
    CHECK(openFds() <= fds + 4);
    picture("一千帧以后");
}
static void asyncRandom(uint32_t seed) {  // 什么都乱来：送上去的画面和次序不许变
    std::mt19937 rng(seed);
    int last = -1;
    for (int i = 0; i < 250; i++) {
        const uint32_t k = rng() % 100;
        gpuSlow(1 + rng() % 25);
        if (k < 70) turn(), last = (gAt - 1) % 3;
        else if (k < 80) {  // 随便哪一块，也可能还是上一块
            const int n = rng() % 4;
            gWant.push_back(draw(gShared[n], gSeed++)), post(gShared[n]);
            CHECK(gpuPending() <= 1 && (n != last || gpuPending() == 0));
            last = n;
        } else if (k < 88) {
            vmgfx_set_window(nullptr, 0, 0);
            CHECK(gpuPending() == 0);
            reattach();
        } else if (k < 94) {
            CHECK(vmgfx_paint_window());
            repainted();
            CHECK(gpuPending() == 0);
        } else {
            usleep(rng() % 30000);
        }
    }
    gpuSlow(5);
    warm();
}
// 送着的时候窗口一直断开、接上，还截图：不死锁，最多一帧没画完。次序说不准，不对
static void asyncChaos() {
    std::atomic<bool> stop{false};
    std::thread flip([&] {
        while (!stop) {
            vmgfx_set_window(nullptr, 0, 0), usleep(3000), vmgfx_set_window(id(win), W, H), usleep(20000);
            vmgfx_paint_window(), usleep(10000);
        }
    });
    gpuSlow(8);
    for (int i = 0; i < 300; i++) turn();
    stop = true, flip.join();
    usleep(300000);
    warm();
    gWant = order();
    picture("乱来以后");
}
static void asyncOrder() {
    const auto got = order();
    if (got != gWant) {
        size_t i = 0;
        while (i < got.size() && i < gWant.size() && got[i] == gWant[i]) i++;
        fprintf(stderr, "失败 次序：送了 %zu 幅，看到 %zu 幅，第 %zu 幅起不一样\n", gWant.size(), got.size(), i), gFail++;
        for (size_t k = i < 4 ? 0 : i - 4; k < i + 8; k++)
            fprintf(stderr, "  %zu：送 %08x，看到 %08x\n", k, k < gWant.size() ? gWant[k] : 0, k < got.size() ? got[k] : 0);
    } else gPass++;
    printf("画面 次序 %zu %08x\n", got.size(), crcOf(got));
}
static void asyncSlide() {  // 滑动的账：显卡画 20 毫秒，等显卡的那一份要么全在，要么没有
    gpuSlow(20);
    warm();
    vmgfx_slide_on(1, 60000, 60);
    touch(0, 20000);
    for (int f = 0; f < 30; f++) {
        if (f < 20) touch(1, 19000 - f * 500);
        if (f == 20) touch(2, 0);
        turn();
        usleep(45000);
    }
    usleep(1300000);
    char b[4096];
    vmgfx_slides(b, sizeof b);
    printf("滑动 %s", b);
    const char* part = strstr(b, " part=");
    double v[6] = {-1, -1, -1, -1, -1, -1};
    CHECK(part && sscanf(part, " part=%lf/%lf,%lf/%lf,%lf/%lf", v, v + 1, v + 2, v + 3, v + 4, v + 5) == 6);
    CHECK(gAsync ? v[4] < 5 : v[4] >= 15);
    CHECK(v[0] < 5);
}
static void asyncStuck() {  // 栅栏一直不响
    gpuSlow(5);
    warm();
    auto stuck = [](int want) {  // 下一帧开头等 100 毫秒，glFinish，接着走
        const long long n = stat("post_timeout");
        gpuSlow(-1), turn();
        const int64_t t = nowMs();
        turn();
        const int64_t took = nowMs() - t;
        CHECK(stat("post_timeout") - n == want && took >= (want ? 95 : 0) && took < 3000);
    };
    auto good = [] {
        gpuSlow(0), sym<void()>("glFinish")();  // 放掉不响的
        gpuSlow(5);
    };
    stuck(1), good(), turn(), turn();  // 一次、又好了：不算连着
    CHECK(stat("post_timeout") == 1);
    stuck(1), good(), turn(), turn();
    stuck(1), good(), turn(), turn();
    const long long a = stat("post_async"), n = stat("post_timeout");
    turn();
    CHECK(stat("post_async") == a + 1 && n == 3);
    gpuSlow(-1);
    for (int i = 0; i < 4; i++) turn();
    CHECK(stat("post_timeout") == n + 3);
    const long long off = stat("post_async");
    const int64_t t = nowMs();
    gpuSlow(5);
    for (int i = 0; i < 20; i++) {
        turn();
        CHECK(gpuPending() == 0);
    }
    CHECK(stat("post_async") == off && stat("post_timeout") == n + 3 && nowMs() - t < 3000);
    vmgfx_set_window(nullptr, 0, 0), reattach();  // 重新接上也不再试
    warm();
    CHECK(stat("post_async") == off);
    picture("不用了以后");
}
// ---- 用哪一块缓冲 ----
static void (*scPhone)(int, int);
static void (*failDisplay)(int);
static int (*displays)(), (*liveAhb)();
constexpr int kBeat = 8333, kFreeUs = 6000;
// 一千帧，客户机一拍一帧；每 100 帧和手机错开 1 毫秒，八九种相位都走到。返回等了几次
static int paced(int frames, const char* label) {
    call(OP_rcGetFBParam, {1}, 4);  // 前面送的都做完了再数
    const long long s0 = stat("present_stuck"), ms0 = stat("present_stuck_ms"), d0 = stat("present_direct"), w0 = stat("swap");
    auto next = std::chrono::steady_clock::now();
    for (int i = 0; i < frames; i++) {
        next += std::chrono::microseconds(kBeat + (i % 100 == 99 ? 1000 : 0));
        std::this_thread::sleep_until(next);
        next = std::max(next, std::chrono::steady_clock::now() - std::chrono::microseconds(kBeat));  // 机器卡了一下：不赶
        turn();
    }
    const int n = (int)(stat("present_stuck") - s0);
    CHECK(stat("present_direct") - d0 == frames && stat("swap") - w0 == frames);  // 「比一比」拿这两个数看直接送显在不在用
    printf("缓冲 %s：%d 帧，等了 %d 次，共 %lld 毫秒，第四块 %lld\n", label, frames, n, stat("present_stuck_ms") - ms0, stat("present_fourth"));
    return n;
}
// 三块够不够看和手机错开多少：每 100 帧换一种，九种走完总有不够的，那时才建第四块
static bool fourth(const char* label) {
    for (int i = 0; i < 10 && !stat("present_fourth"); i++) paced(100, label);
    return stat("present_fourth") == 1;
}
static uint32_t same() {  // 画同一幅，看见的要一样
    Shared& s = gShared[gAt++ % 3];
    gWant.push_back(draw(s, 12345)), post(s);
    return crcOf(seen());
}
static void pickTune() {
    CHECK(vmgfx_caps() & VMGFX_CAP_TUNE);
    CHECK(vmgfx_tune(nullptr, 0) == -1 && vmgfx_tune("", -1) == -1 && vmgfx_tune("pick", 0) == -1);
    CHECK(vmgfx_tune("pick_old", 2) == -1 && vmgfx_tune("pick_old", -2) == -1 && vmgfx_tune("pick_old", -1) == 0);
    CHECK(vmgfx_tune("pick_old", 1) == 0 && vmgfx_tune("pick_old", -1) == 1 && vmgfx_tune("pick_old", 0) == 1 && vmgfx_tune("pick_old", -1) == 0);
    const int was = vmgfx_tune("vsync_margin_us", -1);
    CHECK(was == 0);  // 自己定
    for (int bad : {-2, 499, 8001, 1 << 30}) CHECK(vmgfx_tune("vsync_margin_us", bad) == -1);
    CHECK(vmgfx_tune("vsync_margin_us", 500) == 0 && vmgfx_tune("vsync_margin_us", 8000) == 500);
    CHECK(vmgfx_tune("vsync_margin_us", was) == 8000 && vmgfx_tune("vsync_margin_us", -1) == was);
    CHECK(vmgfx_tune("thread_table", -1) == 1 && vmgfx_tune("thread_table", 2) == -1 && vmgfx_tune("thread_table", 0) == 1);
    CHECK(vmgfx_tune("thread_table", 1) == 0 && vmgfx_tune("thread_table", -1) == 1);
}
// 帧上写明哪次刷新上屏：手机留着不收的时候，画的不能是它手里的（fake_sc_early），一幅不少、次序不乱，会建第五块，不卡
static std::atomic<int> gAsks{0}, gTook{0};
static void timed(int frames) {
    static const VmgfxWhen hooks = {
        []() -> int64_t {
            timespec t;
            clock_gettime(CLOCK_MONOTONIC, &t);
            const int n = gAsks++;
            return n % 40 == 39 ? 0 : t.tv_sec * 1000000000ll + t.tv_nsec + n * 7919123ll % (2 * kBeat * 1000);  // 最多留两拍；有的不写
        },
        [](int64_t want, int64_t latch) { gTook += latch >= want; },
    };
    const VmgfxWhen* was = g_vmgfx_when;
    g_vmgfx_when = &hooks;
    const int before = displays();
    const int64_t t = nowMs();
    paced(frames, "写明上屏的时刻");
    CHECK(gAsks == frames && nowMs() - t < frames * 40 + 2000);
    CHECK(displays() == before + 1);  // 第五块
    g_vmgfx_when = was;
    asyncOrder();
    CHECK(gTook >= frames * 9 / 10);
}
static void pick() {
    const bool quick = getenv("QUICK");  // 带检查工具的慢，不看等了几次
    const int frames = quick ? 200 : 1000, times = quick ? 40 : 200;
    pickTune();
    scPhone(kBeat, kFreeUs);
    gpuSlow(1);
    warm();
    const uint32_t shown = same();
    // 新的挑法：第四块建出来以后一次也不等。机器忙的时候两帧挤在一起会等，留一点余地
    paced(100, "热身");
    const int fresh = paced(frames, "新的");
    CHECK(fourth("新的，再走走"));
    if (!quick) CHECK(fresh <= 5);
    vmgfx_tune("pick_old", 1);
    const long long ms = stat("present_stuck_ms");
    const int old = paced(frames, "以前的");
    CHECK(stat("present_fourth") == 0);
    if (!quick) CHECK(old >= 100 && stat("present_stuck_ms") - ms >= old / 2);  // 改回去就看得到以前的毛病
    vmgfx_tune("pick_old", 0);
    paced(100, "又热身");
    const int again = paced(frames / 2, "又改回新的");
    if (!quick) CHECK(again <= 5);
    CHECK(fourth("又改回新的，再走走") && same() == shown);
    asyncOrder();
    timed(frames);

    // 来回改、换尺寸、断开窗口、重画：不卡死，不漏
    const uint32_t small = num(call(OP_rcCreateColorBufferDMA, {W / 2, H / 2, 0x1908, 0}, 4));
    CHECK(share(small, W / 2, H / 2).map);
    usleep(100000);
    const int fds = openFds(), ahb = liveAhb();
    const int64_t t = nowMs();
    for (int i = 0; i < times; i++) {
        vmgfx_tune("pick_old", i & 1);
        for (int k = 0; k <= i % 4; k++) turn();
    }
    vmgfx_tune("pick_old", 0);
    for (int i = 0; i < times; i++) {
        turn(), turn();
        call(OP_rcFBPost, {small}, 0);
        if (i % 3 == 0) call(OP_rcFBPost, {small}, 0), call(OP_rcFBPost, {small}, 0);
        call(OP_rcGetFBParam, {1}, 4);
    }
    for (int i = 0; i < times; i++) {
        for (int k = 0; k <= i % 5; k++) turn();
        vmgfx_set_window(nullptr, 0, 0);
        if (i % 7 == 0) turn();
        vmgfx_set_window(id(win), W, H);
        if (i % 5 == 0) vmgfx_paint_window();
    }
    CHECK(nowMs() - t < (quick ? 100000 : 60000));
    warm(), paced(20, "乱来以后");
    CHECK(same() == shown && gOnLayer);
    usleep(100000);
    CHECK(openFds() <= fds + 4 && liveAhb() <= ahb + 1);

    // 第四块建不出来：说一次，照三块用，不再试；换了尺寸才再试
    vmgfx_tune("pick_old", 1), warm();
    CHECK(stat("present_fourth") == 0);
    const int asked = displays();
    failDisplay(1000), vmgfx_tune("pick_old", 0);
    for (int i = 0; i < 10 && displays() == asked; i++) paced(100, "没有第四块");
    CHECK(displays() == asked + 1 && stat("present_fourth") == 0 && same() == shown && gOnLayer);
    failDisplay(0);
    paced(quick ? 50 : 1000, "还是没有");
    CHECK(displays() == asked + 1 && stat("present_fourth") == 0);
    call(OP_rcFBPost, {small}, 0);
    CHECK(fourth("换过尺寸") && same() == shown && gOnLayer);
    usleep(100000);
    CHECK(openFds() <= fds + 4 && liveAhb() <= ahb + 1);
}
static void connectTo(const std::string& sock) {
    fd = -1;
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
}
static void shareAll() {
    for (Shared& s : gShared) {
        if (s.map) munmap(s.map, s.r.size), close(s.fd);
        s = share(num(call(OP_rcCreateColorBufferDMA, {W, H, 0x1908, 0}, 4)));
    }
}
static void async(const std::string& sock, bool picking) {
    scPhone = sym<void(int, int)>("fake_sc_phone"), failDisplay = sym<void(int)>("fake_fail_display");
    displays = sym<int()>("fake_displays"), liveAhb = sym<int()>("fake_live");
    gpuWrote = sym<int(int)>("fake_guest_wrote"), gpuSlow = sym<void(int)>("fake_gpu"), gpuPending = sym<int()>("fake_pending");
    failDup = sym<void(int)>("fake_fail_dup"), rangAt = sym<int(int64_t)>("fake_rang_at");
    const char* v = getenv("VMGFX_POST_ASYNC");
    const char* f = getenv("FAKE_AHB_FAIL");
    gAsync = !(v && !strcmp(v, "0")) && !f;
    gpuSlow(5);
    shareAll();
    gPosted = g_vmgfx_posted, g_vmgfx_posted = noteLate;
    gRealDrawn = g_vmgfx_drawn, g_vmgfx_drawn = noteDrawn;
    const uint32_t first = draw(gShared[3], 0);  // 窗口接上以前就送过一幅：接上时正好画它一次
    post(gShared[3]);
    show(W, H);
    gWant = {first};
    for (int i = 0; i < 1000 && order().empty(); i++) usleep(2000);
    if (picking) {
        pick();
    } else if (getenv("STUCK")) {
        asyncStuck();
        close(fd), connectTo(sock);  // 换一台虚拟机：重新来过
        gpuSlow(60), shareAll();
        const long long a = stat("post_async");
        warm();
        CHECK(stat("post_async") > a);
    } else if (f) {
        for (int i = 0; i < 30; i++) {
            turn();
            CHECK(gpuPending() == 0);
        }
        CHECK(stat("post_async") == 0);
        picture("导不出来");
    } else {
        asyncSteady(), asyncAtOnce(), asyncRandom(7), asyncRandom(170), asyncMany(), asyncSlide(), asyncOrder(), asyncChaos();
        CHECK(stat("post_timeout") == 0);
    }
    if (f || getenv("STUCK")) asyncOrder();
    CHECK(sym<int()>("fake_sc_bad_fence")() == 0);  // 交出去的 fd 只有手机关
    vmgfx_set_window(nullptr, 0, 0);
    CHECK(sym<int()>("fake_sc_early")() == 0);
}

int main(int argc, char** argv) {
    const std::string mode = argc > 1 ? argv[1] : "off";
    const bool on = mode == "on", fail = mode == "fail";
    const bool late = mode == "async" || mode == "pick";
    setenv("VMGFX_FEATURES", late ? "GlAsyncSwap:enabled,AsyncComposeSupport:enabled,AhbColorBuffer:enabled" : "GlAsyncSwap:enabled,AsyncComposeSupport:enabled", 1);
    if (late && !getenv("STUCK")) setenv("VMGFX_POST_WAIT_MS", "5000", 0);  // 机器忙的时候假的显卡会晚，不能算它不响
    if (on || fail || late) setenv("VMGFX_DIRECT", "1", 1);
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
    gVmbuf = std::string(dir) + "/vmbuf";
    if (late) CHECK(vmgfx_vmbuf_listen(gVmbuf.c_str()) == 0);
    std::thread([&] { vmgfx_run(sock.c_str(), W, H); }).detach();
    connectTo(sock);
    if (late) {
        async(sock, mode == "pick");
        unlink(sock.c_str()), unlink(gVmbuf.c_str()), rmdir(dir);
        fprintf(stderr, "present_gl_test %s：%d 项通过，%d 项失败\n", mode.c_str(), gPass, gFail);
        fflush(stdout), fflush(stderr);
        _exit(gFail ? 1 : 0);
    }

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
        CHECK(!fail || !getenv("LATE") || f < 4 || !gOnLayer);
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
    // 开关开着也可能没走成：退回画窗口的帧只加 swap，不加 present_direct
    const long long d0 = stat("present_direct"), w0 = stat("swap");
    for (int f = 0; f < 5; f++) frame(f * 11);
    CHECK(stat("swap") - w0 == 5 && stat("present_direct") - d0 == (gOnLayer ? 5 : 0) && (mode != "off" || d0 == 0));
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
