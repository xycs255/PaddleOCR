// 云端用的假 ASurfaceControl：手机合成器的样子，够 direct_present.cpp 用。和 fake_ahb.cpp 编在一个库里，顶替 libandroid.so。
//
// 一个线程当手机的屏幕：每 4 毫秒一拍，把交上来的事务按顺序生效，等每块缓冲的栅栏，然后马上回调；换下来的缓冲再过 2 毫秒才真的
// 用完，那时放开的栅栏才响。用完以前内容变了就是渲染器画早了，记一次违规。fake_sc_phone 改这两个数：真的手机一拍 8.33 毫秒，
// 回调以后 5 到 6.5 毫秒才用完。
//
// 环境变量 FAKE_SC_FAIL：layer（建不出图层）、transaction（第 8 次起建不出事务）、hold（缓冲一直不还）。
#include <fcntl.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <thread>
#include <utility>
#include <vector>

#define EXPORT extern "C" __attribute__((visibility("default")))
struct AHardwareBuffer;
std::vector<uint32_t> fakeAhbPixels(AHardwareBuffer* b);
void fakeAhbSize(AHardwareBuffer* b, int* w, int* h);
void fakeAhbRef(AHardwareBuffer* b, bool get);
bool fakeFenceWait(int fd);
void fakeAhbHold(AHardwareBuffer* b, int us);
void fakeFenceAt(int fd, int64_t ns);
extern "C" int fake_ahb_early();

struct Rect { int32_t l, t, r, b; };
struct ASurfaceControl {
    std::atomic<int> refs{1};
    void* window = nullptr;
    bool visible = false;
    int z = 0, transform = 0;
    Rect src{}, dst{};
    AHardwareBuffer* buffer = nullptr;
    std::vector<uint32_t> pixels;  // 生效那一刻的内容
};
struct ASurfaceTransactionStats {
    std::map<ASurfaceControl*, int> release;
    int64_t beat = 0;  // 这一拍的时刻
};
typedef void (*Callback)(void*, ASurfaceTransactionStats*);
struct ASurfaceTransaction {
    std::vector<std::function<void(ASurfaceTransactionStats&)>> ops;
    std::vector<ASurfaceControl*> held;
    Callback fn = nullptr;
    void* context = nullptr;
    int64_t desired = 0;  // 写明的上屏时刻：到点才生效，后面的排着等
};

static std::mutex gLock;
static std::condition_variable gIdle;
static std::deque<ASurfaceTransaction> gQueue;
static bool gBusy = false;
static std::set<ASurfaceControl*> gLayers;
static std::atomic<int> gShown{0}, gEarly{0}, gMade{0}, gLive{0};
static std::atomic<int> gUnready{0}, gBadFence{0};       // 交来的时候栅栏还没响的、不是能用的 fd 的（被别人关了）
static std::atomic<int> gGeometry{0}, gLook{0}, gVisible{0};  // 说过几次：位置、层级和不透明、看不看得见
static std::atomic<int> gBeat{4000}, gFree{2000};        // 微秒：一拍多长，回调以后多久才用完
static std::vector<uint32_t> gOrder;                     // 每一块生效的画面，按次序

static bool failing(const char* what) {
    const char* e = getenv("FAKE_SC_FAIL");
    return e && !strcmp(e, what);
}
static void drop(ASurfaceControl* c) {
    if (--c->refs) return;
    if (c->buffer) fakeAhbRef(c->buffer, false);
    gLayers.erase(c);
    gLive--;
    delete c;
}
// 过 us 微秒响的栅栏
static int ringLater(int us) {
    struct Bell { std::chrono::steady_clock::time_point at; int fd; };
    static std::mutex lock;
    static std::condition_variable more;
    static std::deque<Bell> bells;
    static std::once_flag once;
    std::call_once(once, [] {
        std::thread([] {
            std::unique_lock<std::mutex> l(lock);
            for (;;) {
                more.wait(l, [] { return !bells.empty(); });
                const Bell b = bells.front();
                bells.pop_front();
                l.unlock();
                std::this_thread::sleep_until(b.at);
                const uint64_t one = 1;
                if (write(b.fd, &one, 8) != 8) perror("fake_sc：栅栏");
                close(b.fd);
                l.lock();
            }
        }).detach();
    });
    const int fd = eventfd(0, EFD_CLOEXEC);
    const auto at = std::chrono::steady_clock::now() + std::chrono::microseconds(us);
    fakeFenceAt(fd, at.time_since_epoch().count());
    std::lock_guard<std::mutex> l(lock);
    bells.push_back({at, fcntl(fd, F_DUPFD_CLOEXEC, 0)});
    more.notify_one();
    return fd;
}
static void screen() {
    struct Old { AHardwareBuffer* b; std::chrono::steady_clock::time_point until; };
    static std::vector<Old> leaving;
    auto next = std::chrono::steady_clock::now();
    for (;;) {
        next = std::max(next + std::chrono::microseconds(gBeat), std::chrono::steady_clock::now());
        std::this_thread::sleep_until(next);
        for (size_t i = leaving.size(); i--;)
            if (std::chrono::steady_clock::now() >= leaving[i].until) {
                fakeAhbRef(leaving[i].b, false);
                leaving.erase(leaving.begin() + i);
            }
        std::deque<ASurfaceTransaction> now;
        {
            std::lock_guard<std::mutex> l(gLock);
            const int64_t at = std::chrono::steady_clock::now().time_since_epoch().count();
            while (!gQueue.empty() && gQueue.front().desired <= at) now.push_back(std::move(gQueue.front())), gQueue.pop_front();
            gBusy = !now.empty();
        }
        const int64_t beat = std::chrono::steady_clock::now().time_since_epoch().count();
        for (auto& t : now) {
            ASurfaceTransactionStats stats;
            stats.beat = beat;
            {
                std::lock_guard<std::mutex> l(gLock);
                std::map<ASurfaceControl*, std::pair<AHardwareBuffer*, std::vector<uint32_t>>> before;
                for (auto* c : t.held)
                    if (c->buffer) before[c] = {c->buffer, c->pixels};
                for (auto& op : t.ops) op(stats);
                for (auto& [c, old] : before) {
                    if (c->buffer == old.first) continue;
                    // 显示着的时候内容不许变；换下来以后，栅栏响以前也不许变（fakeAhbHold）
                    if (fakeAhbPixels(old.first) != old.second) gEarly++;
                    fakeAhbHold(old.first, gFree - 100);
                    leaving.push_back({old.first, std::chrono::steady_clock::now() + std::chrono::microseconds(gFree + 1000)});
                    if (failing("hold")) continue;
                    stats.release[c] = ringLater(gFree);
                }
            }
            if (t.fn && !failing("hold")) t.fn(t.context, &stats);
            for (auto& [c, fd] : stats.release)
                if (fd >= 0) close(fd);
            std::lock_guard<std::mutex> l(gLock);
            for (auto* c : t.held) drop(c);
        }
        std::lock_guard<std::mutex> l(gLock);
        gBusy = false;
        if (gQueue.empty()) gIdle.notify_all();
    }
}

EXPORT ASurfaceControl* ASurfaceControl_createFromWindow(void* window, const char*) {
    if (failing("layer") || !window) return nullptr;
    static std::once_flag once;
    std::call_once(once, [] { std::thread(screen).detach(); });
    auto* c = new ASurfaceControl();
    c->window = window;
    c->refs++;  // 屏幕自己的一份：没从父图层上拿下来，光 release 还留在屏幕上（接口就是这么写的）
    std::lock_guard<std::mutex> l(gLock);
    gLayers.insert(c);
    gLive++;
    return c;
}
EXPORT void ASurfaceControl_release(ASurfaceControl* c) {
    std::lock_guard<std::mutex> l(gLock);
    drop(c);
}
EXPORT ASurfaceTransaction* ASurfaceTransaction_create() {
    return ++gMade >= 8 && failing("transaction") ? nullptr : new ASurfaceTransaction();
}
EXPORT void ASurfaceTransaction_delete(ASurfaceTransaction* t) { delete t; }
EXPORT void ASurfaceTransaction_apply(ASurfaceTransaction* t) {
    std::lock_guard<std::mutex> l(gLock);
    gQueue.push_back(std::move(*t));
    *t = {};
}
static void add(ASurfaceTransaction* t, ASurfaceControl* c, std::function<void(ASurfaceTransactionStats&)> op) {
    std::lock_guard<std::mutex> l(gLock);
    c->refs++;
    t->held.push_back(c);
    t->ops.push_back(std::move(op));
}
EXPORT void ASurfaceTransaction_reparent(ASurfaceTransaction* t, ASurfaceControl* c, ASurfaceControl* parent) {
    add(t, c, [=](auto&) {
        if (parent || !c->window) return;
        c->window = nullptr;
        c->refs--;  // 这次事务还拿着一份，不会到 0
    });
}
EXPORT void ASurfaceTransaction_setVisibility(ASurfaceTransaction* t, ASurfaceControl* c, int8_t v) {
    gVisible++;
    add(t, c, [=](auto&) { c->visible = v; });
}
EXPORT void ASurfaceTransaction_setZOrder(ASurfaceTransaction* t, ASurfaceControl* c, int32_t z) {
    gLook++;
    add(t, c, [=](auto&) { c->z = z; });
}
EXPORT void ASurfaceTransaction_setBufferTransparency(ASurfaceTransaction* t, ASurfaceControl* c, int8_t) { gLook++, add(t, c, [](auto&) {}); }
EXPORT void ASurfaceTransaction_setGeometry(ASurfaceTransaction* t, ASurfaceControl* c, const Rect& src, const Rect& dst, int32_t transform) {
    gGeometry++;
    const Rect s = src, d = dst;
    add(t, c, [=](auto&) { c->src = s, c->dst = d, c->transform = transform; });
}
EXPORT void ASurfaceTransaction_setBuffer(ASurfaceTransaction* t, ASurfaceControl* c, AHardwareBuffer* b, int fence) {
    fakeAhbRef(b, true);
    pollfd now = {fence, POLLIN, 0};
    if (fence >= 0 && poll(&now, 1, 0) == 0) gUnready++;
    add(t, c, [=](auto&) {
        if (fence >= 0) {
            pollfd p = {fence, POLLIN, 0};
            if (!fakeFenceWait(fence) && poll(&p, 1, 1000) == 1 && !(p.revents & POLLIN)) gBadFence++;
            if (close(fence)) gBadFence++;
        }
        c->buffer = b;  // 原来那块由 screen() 放
        c->pixels = fakeAhbPixels(b);
        uint32_t h = 2166136261u;
        for (uint32_t v : c->pixels) h = (h ^ v) * 16777619u;
        gOrder.push_back(h);
        gShown++;
    });
}
EXPORT void ASurfaceTransaction_setDesiredPresentTime(ASurfaceTransaction* t, int64_t ns) { t->desired = ns; }
EXPORT void ASurfaceTransaction_setOnComplete(ASurfaceTransaction* t, void* context, Callback fn) { t->context = context, t->fn = fn; }
EXPORT int ASurfaceTransactionStats_getPreviousReleaseFenceFd(ASurfaceTransactionStats* s, ASurfaceControl* c) {
    auto it = s->release.find(c);
    return it == s->release.end() ? -1 : std::exchange(it->second, -1);
}
EXPORT int64_t ASurfaceTransactionStats_getLatchTime(ASurfaceTransactionStats* s) { return s->beat; }
// 同一拍里的几次事务一起上屏（用户只看到最后一次），回调的时候还没上
EXPORT int ASurfaceTransactionStats_getPresentFenceFd(ASurfaceTransactionStats* s) {
    if (failing("present")) return -1;
    const int fd = eventfd(0, EFD_CLOEXEC);
    fakeFenceAt(fd, s->beat + 7000000);
    return fd;
}

// ---- 测试程序用 ----
// 等交上来的都生效，再把盖在这个窗口上的图层照手机的规矩画出来：先转（HAL 的规定：左右翻、上下翻、顺时针 90 度），再放到 dst。
// 返回 0 = 上面没有看得见的图层（看到的是窗口自己的内容）
EXPORT int fake_sc_screen(void* window, int w, int h, uint32_t* out) {
    std::unique_lock<std::mutex> l(gLock);
    if (gLayers.empty()) return 0;
    gIdle.wait_for(l, std::chrono::seconds(5), [] { return gQueue.empty() && !gBusy; });
    int n = 0;
    for (ASurfaceControl* c : gLayers) {
        if (c->window != window || !c->visible || !c->buffer || c->z < 0) continue;
        n++;
        int bw, bh;
        fakeAhbSize(c->buffer, &bw, &bh);
        const int sw = c->src.r - c->src.l, sh = c->src.b - c->src.t, dw = c->dst.r - c->dst.l, dh = c->dst.b - c->dst.t;
        const bool turn = c->transform & 4;
        const int tw = turn ? sh : sw, th = turn ? sw : sh;  // 转过以后的大小
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (x < c->dst.l || x >= c->dst.r || y < c->dst.t || y >= c->dst.b) continue;
                int u = (x - c->dst.l) * tw / dw, v = (y - c->dst.t) * th / dh;
                // 倒回去：顺时针 90 度把 (a, b) 放到 (高 - 1 - b, a)
                if (turn) { const int a = v, b = sh - 1 - u; u = a, v = b; }
                if (c->transform & 2) v = sh - 1 - v;
                if (c->transform & 1) u = sw - 1 - u;
                out[y * w + x] = c->pixels[(size_t)(c->src.t + v) * bw + c->src.l + u];
            }
    }
    return n;
}
EXPORT void fake_sc_phone(int beatUs, int freeUs) { gBeat = beatUs, gFree = freeUs; }
EXPORT int fake_sc_shown() { return gShown; }
EXPORT int fake_sc_unready() { return gUnready; }
EXPORT int fake_sc_bad_fence() { return gBadFence; }
// 说过几次：0 位置，1 层级和不透明，2 看不看得见
EXPORT int fake_sc_told(int what) { return what == 0 ? gGeometry : what == 1 ? gLook : gVisible; }
// 等交上来的都生效，按次序给出每一块画面的校验和
EXPORT int fake_sc_order(uint32_t* out, int most) {
    std::unique_lock<std::mutex> l(gLock);
    gIdle.wait_for(l, std::chrono::seconds(10), [] { return gQueue.empty() && !gBusy; });
    const int n = (int)gOrder.size();
    for (int i = 0; i < n && i < most; i++) out[i] = gOrder[i];
    return n;
}
EXPORT int fake_sc_early() { return gEarly + fake_ahb_early(); }
EXPORT int fake_sc_live() { return gLive; }
