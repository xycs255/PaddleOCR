// 客户机的 CPU 画的缓冲能不能显示出来：真的 vmgfx + gfxstream + Mesa，这里当虚拟机：gralloc 的指令（大小、步长照 Android 14
// 的 vendor 镜像），加上内核答 GFPIPE_FETCH（补丁 0140）。由 check-gfx.sh 运行。fetch_gl_test old|ahb：AhbColorBuffer 关、开
#include <dlfcn.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../vmgfx.h"
#include "gles2_dec/gles2_opcodes.h"
#include "renderControl_opcodes.h"

static std::atomic<int> gFail{0}, gPass{0};
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

using Bytes = std::vector<uint8_t>;
constexpr uint32_t kOpen = 1, kData = 2, kClose = 3, kFetch = 9, kChunk = 256 * 1024;
constexpr uint64_t kPhys = 1ull << 40;
constexpr uint32_t kRgba = 0x1908, kByte = 0x1401;

static double now() {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
}
static uint32_t align16(uint32_t v) { return (v + 15) & ~15u; }

// gralloc 的各种格式：建缓冲用的、锁和放开时说的、一点几个字节。yuv：1 = YV12，2 = YCBCR_420_888
struct Format {
    const char* name;
    uint32_t internal, gl, type, bpp, yuv;
    uint32_t bytes(uint32_t w, uint32_t h) const {
        if (yuv == 1) return align16(w) * h + 2 * (h / 2) * align16(align16(w) / 2);
        if (yuv == 2) return w * h + (w & ~1u) * (h / 2);
        return w * h * bpp;
    }
};
static const Format kFormats[] = {
    {"RGBA_8888", kRgba, kRgba, kByte, 4, 0},           {"RGBX_8888", 0x1907, kRgba, kByte, 4, 0},
    {"BGRA_8888", kRgba, kRgba, kByte, 4, 0},           {"RGB_565", 0x8d62, 0x8d62, 0x8363, 2, 0},
    {"RGBA_1010102", 0x8059, 0x8059, 0x8368, 4, 0},     {"RGBA_FP16", 0x881a, 0x881a, 0x140b, 8, 0},
    {"YV12", kRgba, kRgba, kByte, 0, 1},                {"YCBCR_420_888", kRgba, kRgba, kByte, 0, 2},
};

// 每个字节都和位置、seed 有关。浮点的要是正常的数（NaN 读回来可以变样）
static Bytes picture(const Format& f, uint32_t w, uint32_t h, uint32_t seed) {
    Bytes b(f.bytes(w, h));
    for (size_t i = 0; i < b.size(); i++) b[i] = (uint8_t)(((i + seed * 977) * 2654435761u) >> 13);
    if (f.bpp == 8)
        for (size_t i = 1; i < b.size(); i += 2) b[i] = 0x34 + b[i] % 8;
    if (f.yuv)  // 不越界的颜色，和浮点算出来的好比
        for (auto& c : b) c = 90 + c % 70;
    return b;
}
// 显示出来应该是什么样（RGBA）。算法和 yuv_converter.cpp 的 kFragShaderMain_2_4_3 一样
static Bytes shown(const Format& f, const Bytes& p, uint32_t w, uint32_t h) {
    if (!f.yuv) return p;
    const uint32_t ys = f.yuv == 1 ? align16(w) : w, cs = f.yuv == 1 ? align16(ys / 2) : w / 2;
    const uint8_t *y = p.data(), *c1 = y + ys * h, *c2 = c1 + cs * (h / 2);
    const uint8_t *u = f.yuv == 1 ? c2 : c1, *v = f.yuv == 1 ? c1 : c2;  // YV12 先 V 后 U
    Bytes o(w * h * 4, 255);
    for (uint32_t j = 0; j < h; j++)
        for (uint32_t i = 0; i < w; i++) {
            const double l = (y[j * ys + i] - 255 * 0.0625) * 1.16438;
            const double cb = u[j / 2 * cs + i / 2] - 127.5, cr = v[j / 2 * cs + i / 2] - 127.5;
            const double rgb[3] = {l + 1.59603 * cr, l - 0.39176 * cb - 0.81297 * cr, l + 2.01723 * cb};
            for (int k = 0; k < 3; k++) o[(j * w + i) * 4 + k] = (uint8_t)std::lround(std::clamp(rgb[k], 0.0, 255.0));
        }
    return o;
}
static int worst(const Bytes& a, const Bytes& b) {
    if (a.size() != b.size() || a.empty()) return 999;
    int m = 0;
    for (size_t i = 0; i < a.size(); i++) m = std::max(m, abs(a[i] - b[i]));
    return m;
}

static std::mutex gCamLock;
static int gCam = 0;
static std::string gCamText;
static void heard(int id, int what, const char* text) {
    std::lock_guard<std::mutex> l(gCamLock);
    if (what == VMGFX_DEV_OPEN) gCam = id;
    if (what == VMGFX_DEV_MSG) gCamText = text;
}

struct Stats {
    unsigned long long all = 0, has = 0, none = 0, wrong = 0, frames = 0, mb = 0, got = 0, gotMb = 0, late = 0;
    double avg = 0, max = 0;
    bool can = false;
};
static Stats stats() {
    char b[512];
    Stats s;
    const int n = vmgfx_cam_stats(b, sizeof(b));
    CHECK(n > 0 && n == (int)strlen(b));
    int chars = 0;
    for (const char* p = b; *p; p++) chars += (*p & 0xc0) != 0x80;
    CHECK(chars < 130);  // App 只显示 160 个字
    const char* tail = strstr(b, " MB；");
    CHECK(tail && sscanf(b, "缓冲更新 %llu 次：有内容 %llu，没有内容 %llu，大小不对 %llu；送进虚拟机 %llu 帧 %llu MB", &s.all, &s.has, &s.none,
                         &s.wrong, &s.frames, &s.mb) == 6);
    s.can = tail && sscanf(tail, " MB；取回 %llu 次 %llu MB，平均 %lf ms，最长 %lf ms，没等到 %llu", &s.got, &s.gotMb, &s.avg, &s.max, &s.late) == 5;
    CHECK(s.can || (tail && !strcmp(tail, " MB；内核不会送回")));
    CHECK(s.all == s.has + s.none + s.wrong);
    return s;
}

// 虚拟机。收的线程像 gfpiped；每个请求另开一个线程答，像内核的 worker
struct Guest {
    enum Mode { kAnswer, kSilent, kHalf, kSlow, kLate, kTooMuch };
    int fd = -1;
    std::mutex tx, lock;
    std::condition_variable cv;
    std::map<uint32_t, std::string> in;       // pipe → 收到还没取走的
    std::map<uint64_t, Bytes> blocks;         // 位置 → 内容
    std::atomic<int> mode{kAnswer}, asked{0}, answering{0};
    std::atomic<bool> gone{false};
    uint64_t next = 0x10000;
    std::thread rx;

    Guest(const std::string& path, bool canFetch) {
        for (int i = 0; i < 500 && fd < 0; i++) {
            fd = socket(AF_UNIX, SOCK_STREAM, 0);
            sockaddr_un sun{};
            sun.sun_family = AF_UNIX;
            strcpy(sun.sun_path, path.c_str());
            if (connect(fd, (sockaddr*)&sun, sizeof(sun))) ::close(fd), fd = -1, usleep(10000);
        }
        if (canFetch) msg(0, kFetch, nullptr, 0);
        rx = std::thread([this] { receive(); });
    }
    ~Guest() { hangup(); }
    void hangup() {
        if (fd < 0) return;
        shutdown(fd, SHUT_RDWR);
        rx.join();
        while (answering) usleep(1000);
        ::close(fd), fd = -1;
    }
    bool msg(uint32_t id, uint32_t type, const void* d, uint32_t n) {
        const uint32_t h[3] = {id, type, n};
        std::string b((const char*)h, 12);
        b.append((const char*)d, n);
        std::lock_guard<std::mutex> l(tx);
        for (size_t i = 0; i < b.size();) {
            const ssize_t k = send(fd, b.data() + i, b.size() - i, MSG_NOSIGNAL);
            if (k <= 0) return false;
            i += k;
        }
        return true;
    }
    void receive() {
        uint32_t h[3];
        while (recv(fd, h, 12, MSG_WAITALL) == 12) {
            std::string d(h[2], '\0');
            if (h[2] && recv(fd, &d[0], h[2], MSG_WAITALL) != (ssize_t)h[2]) break;
            if (h[1] == kFetch) {
                uint64_t at;
                uint32_t len;
                CHECK(h[2] == 16 && h[0]);
                memcpy(&at, d.data(), 8), memcpy(&len, d.data() + 8, 4);
                asked++, answering++;
                std::thread([this, id = h[0], at, len] { answer(id, at, len), answering--; }).detach();
            } else if (h[1] == kData) {
                std::lock_guard<std::mutex> l(lock);
                in[h[0]] += d;
                cv.notify_all();
            }
        }
        std::lock_guard<std::mutex> l(lock);
        gone = true;
        cv.notify_all();
    }
    void answer(uint32_t id, uint64_t at, uint32_t len) {
        const int m = mode;
        if (m == kSilent) return;
        if (m == kLate) usleep(1500000);
        Bytes b;
        {
            std::lock_guard<std::mutex> l(lock);
            for (auto& [o, v] : blocks)  // 内核的块按页算大小
                if (at >= o && at - o + len <= ((v.size() + 4095) & ~4095ull))
                    b = v, b.resize((v.size() + 4095) & ~4095ull), b.erase(b.begin(), b.begin() + (at - o)), b.resize(len);
        }
        if (b.empty()) return void(msg(id, kFetch, nullptr, 0));
        if (m == kTooMuch) b.resize(b.size() + 100000, 0xee);
        if (m == kHalf) b.resize(b.size() / 2);
        for (size_t i = 0; i < b.size(); i += kChunk) {
            if (!msg(id, kFetch, b.data() + i, std::min<size_t>(kChunk, b.size() - i))) return;
            if (m == kSlow) usleep(300000);
        }
    }
    uint64_t block(Bytes b) {
        std::lock_guard<std::mutex> l(lock);
        const uint64_t at = next;
        next += (b.size() + 4095) & ~4095ull;
        blocks[at] = std::move(b);
        return at;
    }
    void fill(uint64_t at, Bytes b) {
        std::lock_guard<std::mutex> l(lock);
        blocks[at] = std::move(b);
    }
};

// 客户机的一个线程：自己的 pipe，主机那边自己的渲染线程
struct Thread {
    Guest& g;
    uint32_t id;
    Thread(Guest& g, uint32_t id) : g(g), id(id) {
        g.msg(id, kOpen, nullptr, 0), g.msg(id, kData, "pipe:opengles", 14), g.msg(id, kData, "\0\0\0\0", 4);
    }
    ~Thread() { g.msg(id, kClose, nullptr, 0); }
    std::string call(uint32_t op, std::vector<uint32_t> args, size_t want, const Bytes& tail = {}) {
        std::vector<uint32_t> q = {op, (uint32_t)(8 + args.size() * 4 + tail.size())};
        q.insert(q.end(), args.begin(), args.end());
        std::string all((char*)q.data(), q.size() * 4);
        all.append((const char*)tail.data(), tail.size());
        for (size_t i = 0; i < all.size(); i += kChunk) g.msg(id, kData, all.data() + i, std::min<size_t>(kChunk, all.size() - i));
        std::unique_lock<std::mutex> l(g.lock);
        CHECK(g.cv.wait_for(l, std::chrono::seconds(60), [&] { return g.gone || g.in[id].size() >= want; }));
        std::string r = g.in[id].substr(0, want);
        g.in[id].erase(0, want);
        return r;
    }
    int num(uint32_t op, const std::vector<uint32_t>& args, const Bytes& tail = {}) {
        const auto r = call(op, args, 4, tail);
        int v = -12345;
        if (r.size() == 4) memcpy(&v, r.data(), 4);
        return v;
    }
    uint32_t create(const Format& f, uint32_t w, uint32_t h) { return num(OP_rcCreateColorBufferDMA, {w, h, f.internal, f.yuv}); }
    // gralloc 的 unlock。size 不给就是它自己会算的
    int unlock(uint32_t cb, const Format& f, uint64_t at, uint32_t w, uint32_t h, uint32_t size = 0) {
        const uint64_t pa = kPhys + at;
        return num(OP_rcUpdateColorBufferDMA, {cb, 0, 0, w, h, f.gl, f.type, (uint32_t)pa, (uint32_t)(pa >> 32), size ? size : f.bytes(w, h)});
    }
    Bytes read(uint32_t cb, const Format& f, uint32_t w, uint32_t h) {
        const uint32_t n = w * h * f.bpp;
        const auto r = call(OP_rcReadColorBuffer, {cb, 0, 0, w, h, f.gl, f.type, n}, n);
        return Bytes(r.begin(), r.end());
    }
    // gralloc 锁 YUV 缓冲时读旧内容
    Bytes readYuv(uint32_t cb, uint32_t w, uint32_t h, uint32_t n) {
        const auto r = call(OP_rcReadColorBufferYUV, {cb, 0, 0, w, h, n, n}, n);
        return Bytes(r.begin(), r.end());
    }
};
static const Format &RGBA = kFormats[0], &YV12 = kFormats[6], &YUV = kFormats[7];

int main(int argc, char** argv) {
    const bool ahb = argc > 1 && !strcmp(argv[1], "ahb");
    setenv("VMGFX_FEATURES", ahb ? "AhbColorBuffer:enabled" : "", 1);
    char dir[] = "/tmp/vmfetchXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string sock = std::string(dir) + "/pipe";
    vmgfx_dev_listen(heard);
    std::thread([&] { vmgfx_run(sock.c_str(), 320, 640); }).detach();
    const uint32_t W = 200, H = 120;
    {
        Guest g(sock, true);
        Thread t(g, 1);
        // gralloc 看到这个才会用正好大小的那条指令读 YUV（不然它写坏自己的堆）
        const uint32_t n = 65536;
        const auto ext = t.call(OP_rcGetGLString, {0x1F03, n, n}, n + 4);
        CHECK(ext.find("ANDROID_EMU_YUV_Cache") != std::string::npos);
        CHECK(ext.find("NV21") == std::string::npos && ext.find("read_color_buffer_dma") == std::string::npos);
        CHECK(stats().can && stats().all == 0);

        // 八种格式，对齐的宽和不对齐的宽；同一块画两次
        unsigned long long times = 0;
        for (const Format& f : kFormats)
            for (auto d : {std::pair<uint32_t, uint32_t>{176, 144}, {100, 60}, {320, 200}, {1080, 602}}) {
                const uint32_t w = d.first, h = d.second, cb = t.create(f, w, h);
                const uint64_t at = g.block(Bytes(f.bytes(w, h)));
                for (uint32_t seed : {1u, 2u}) {
                    const Bytes p = picture(f, w, h, seed);
                    g.fill(at, p);
                    CHECK(t.unlock(cb, f, at, w, h) == 0);
                    times++;
                    Bytes want = shown(f, p, w, h);
                    // RGBX 的 X：普通纹理第一次上传时改成 RGBA，X 就当成了不透明度（建好还没画时是 0，v150 也这样）；AHB 总是 255。
                    // 合成时不透明的层不看它，客户机自己的着色器直接采样才看得到
                    for (size_t i = 3; ahb && f.internal == 0x1907 && i < want.size(); i += 4) want[i] = 255;
                    const int m = worst(t.read(cb, f.yuv ? RGBA : f, w, h), want);
                    CHECK(m <= (f.yuv ? 2 : 0) || (fprintf(stderr, "%s %ux%u：最多差 %d\n", f.name, w, h, m), false));
                    // 解码器再锁一次：三个平面一个字节都不差，补齐的也在
                    if (f.yuv) CHECK(t.readYuv(cb, w, h, f.bytes(w, h)) == p);
                }
            }
        Stats s = stats();
        CHECK(s.has == times && s.got == times && s.all == times && !s.late && g.asked == (int)times);

        // 没画过的 YUV 是黑的，不是主机内存里碰巧有的东西；大小不对的读全是 0
        for (const Format* f : {&YV12, &YUV}) {
            const uint32_t cb = t.create(*f, W, H), ys = f == &YV12 ? align16(W) : W;
            const Bytes b = t.readYuv(cb, W, H, f->bytes(W, H));
            bool black = b.size() == f->bytes(W, H);
            for (uint32_t j = 0; black && j < H; j++)
                for (uint32_t i = 0; i < W; i++) black = black && abs(b[j * ys + i] - 16) <= 1;
            CHECK(black && abs(b[ys * H] - 128) <= 1);
            CHECK(t.readYuv(cb, W, H, 1000) == Bytes(1000, 0) && t.readYuv(0xfffffff0u, W, H, 1000) == Bytes(1000, 0));
            // 说了两次的大小对不上：按真正分配的来，不写出界
            for (uint32_t c : {cb, 0xfffffff0u}) CHECK(t.call(OP_rcReadColorBufferYUV, {c, 0, 0, W, H, 64, 64u << 20}, 64) == std::string(64, 0));
            const auto r = t.call(OP_rcReadColorBufferYUV, {cb, 0, 0, W, H, (uint32_t)b.size(), 16}, b.size());
            CHECK(Bytes(r.begin(), r.end()) == b);
        }

        // GPU 画过的（编码器的输入）：从 RGB 变回来；CPU 再画一次又是原样的三个平面
        for (const Format* f : {&YV12, &YUV}) {
            const uint32_t cb = t.create(*f, W, H), ys = f == &YV12 ? align16(W) : W, cs = f == &YV12 ? align16(ys / 2) : W / 2;
            const Bytes p = picture(*f, W, H, 4);
            const uint64_t at = g.block(p);
            CHECK(t.unlock(cb, *f, at, W, H) == 0);
            const uint32_t ctx = t.num(OP_rcCreateContext, {0, 0, 2}), surf = t.num(OP_rcCreateWindowSurface, {0, W, H});
            CHECK(ctx && surf);
            t.call(OP_rcSetWindowColorBuffer, {surf, cb}, 0);
            CHECK(t.num(OP_rcMakeCurrent, {ctx, surf, surf}) == 1);
            t.call(OP_glClearColor, {0x3f800000, 0, 0, 0x3f800000}, 0);  // 红
            t.call(OP_glClear, {0x4000}, 0);
            CHECK(t.num(OP_rcFlushWindowColorBuffer, {surf}) == 0);
            const Bytes b = t.readYuv(cb, W, H, f->bytes(W, H));
            CHECK(b.size() == f->bytes(W, H));
            const uint8_t *c1 = &b[ys * H], *c2 = c1 + cs * (H / 2), *u = f == &YV12 ? c2 : c1, *v = f == &YV12 ? c1 : c2;
            bool red = true;
            for (uint32_t j = 0; j < H; j++)
                for (uint32_t i = 0; i < W; i++)
                    red = red && abs(b[j * ys + i] - 82) <= 1 && abs(u[j / 2 * cs + i / 2] - 90) <= 1 && abs(v[j / 2 * cs + i / 2] - 240) <= 1;
            CHECK(red);
            CHECK(t.num(OP_rcMakeCurrent, {0, 0, 0}) == 1);
            CHECK(t.unlock(cb, *f, at, W, H) == 0 && t.readYuv(cb, W, H, f->bytes(W, H)) == p);
        }

        // 对不上的不问，也不动原来的画面
        const Bytes p1 = picture(RGBA, W, H, 1), p2 = picture(RGBA, W, H, 2);
        const uint32_t cb = t.create(RGBA, W, H);
        const uint64_t at = g.block(p1);
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p1);
        g.fill(at, p2);
        int asked = g.asked;
        s = stats();
        CHECK(t.unlock(cb, RGBA, at, W, H, W * H * 4 - 4) == 0 && t.unlock(cb, RGBA, at, W, H, W * H * 8) == 0);
        CHECK(t.unlock(cb, RGBA, at, W, H - 1) == 0 && t.unlock(cb, RGBA, at, H, W) == 0 && t.unlock(0xfffffff0u, RGBA, at, W, H) == 0);
        CHECK(stats().wrong == s.wrong + 5 && g.asked == asked && t.read(cb, RGBA, W, H) == p1);
        // P010 就是这样：gralloc 说 RGBA，块却小得多。内核答没有
        const uint64_t small = g.block(Bytes(W * H * 3));
        CHECK(t.unlock(cb, RGBA, small, W, H) == 0 && t.unlock(cb, RGBA, 1ull << 39, W, H) == 0);
        CHECK(stats().none == s.none + 2 && stats().late == 0 && t.read(cb, RGBA, W, H) == p1);
        // 多送的不要
        g.mode = Guest::kTooMuch;
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p1);
        g.mode = Guest::kAnswer;
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p2);

        // 慢，但是一直有字节来：等得到
        const uint32_t bw = 1080, bh = 485;  // 2 MB
        const uint32_t big = t.create(RGBA, bw, bh);
        const Bytes q1 = picture(RGBA, bw, bh, 5), q2 = picture(RGBA, bw, bh, 6);
        const uint64_t bigAt = g.block(q1);
        g.mode = Guest::kSlow;
        double t0 = now();
        CHECK(t.unlock(big, RGBA, bigAt, bw, bh) == 0 && now() - t0 > 1500 && t.read(big, RGBA, bw, bh) == q1);

        // 送到一半没了：一秒就不等了；等的时候别的线程照常
        g.fill(bigAt, q2);
        g.mode = Guest::kHalf;
        asked = g.asked, t0 = now();
        std::atomic<bool> back{false};
        std::thread waiting([&] { CHECK(t.unlock(big, RGBA, bigAt, bw, bh) == 0); back = true; });
        while (g.asked == asked) usleep(1000);
        {
            Thread other(g, 2);
            const double t1 = now();
            CHECK(other.read(cb, RGBA, W, H) == p2 && now() - t1 < 500 && !back);
        }
        waiting.join();
        CHECK(now() - t0 > 900 && now() - t0 < 2000 && t.read(big, RGBA, bw, bh) == q1);

        // 迟到的那份不能落到后来的缓冲里
        g.mode = Guest::kLate;
        CHECK(t.unlock(big, RGBA, bigAt, bw, bh) == 0);
        g.mode = Guest::kSlow;
        g.fill(bigAt, q1);
        CHECK(t.unlock(big, RGBA, bigAt, bw, bh) == 0 && t.read(big, RGBA, bw, bh) == q1);
        while (g.answering) usleep(1000);
        CHECK(stats().late == 2);

        // 一直不答：连着三次以后歇着，不让每一帧都等一秒；过一会儿再问，好了就接着用
        g.mode = Guest::kSilent;
        for (int i = 0; i < 3; i++) t.unlock(cb, RGBA, at, W, H);
        g.mode = Guest::kAnswer;
        asked = g.asked, t0 = now();
        for (int i = 0; i < 20; i++) t.unlock(cb, RGBA, at, W, H);
        CHECK(now() - t0 < 500 && g.asked == asked && stats().late == 5);
        usleep(5100000);
        g.fill(at, p1);
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p1);
        // 歇着的时候迟到的来了，说明虚拟机活着：马上接着用
        g.mode = Guest::kLate;
        for (int i = 0; i < 3; i++) t.unlock(cb, RGBA, at, W, H);
        while (g.answering) usleep(1000);
        g.mode = Guest::kAnswer;
        g.fill(at, p2);
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p2);
        // 每次都迟到的：只多试一次就歇满，不能一帧等一秒
        g.mode = Guest::kLate;
        asked = g.asked, t0 = now();
        int stuck = 0, frames = 0;
        for (double t1; now() - t0 < 6500; usleep(10000), frames++) {
            t1 = now();
            t.unlock(cb, RGBA, at, W, H);
            stuck += now() - t1 > 900;
        }
        CHECK((g.asked == asked + 4 && stuck == 4 && frames > 50) ||
              (fprintf(stderr, "最多差：问了 %d 次，卡了 %d 次，共 %d 帧\n", g.asked - asked, stuck, frames), false));
        while (g.answering) usleep(1000);
        while (now() - t0 < 10500) usleep(1000);  // 歇完了再问，好了就接着用
        g.mode = Guest::kAnswer;
        g.fill(at, p1);
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p1);
        g.fill(at, p2);
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p2);

        // 五个线程碰上同一次卡顿只算一次没等到：虚拟机缓过来就接着用，不歇
        {
            std::vector<std::unique_ptr<Thread>> five;
            for (int i = 0; i < 5; i++) five.push_back(std::make_unique<Thread>(g, 20 + i));
            std::vector<uint32_t> theirs;
            for (auto& one : five) theirs.push_back(one->create(RGBA, W, H));
            const auto before = stats().late;
            g.mode = Guest::kLate;
            std::vector<std::thread> stall;
            for (int i = 0; i < 5; i++) stall.emplace_back([&, i] { five[i]->unlock(theirs[i], RGBA, at, W, H); });
            for (auto& one : stall) one.join();
            while (g.answering) usleep(1000);
            CHECK(stats().late == before + 5);
            g.mode = Guest::kAnswer;
            for (int i = 0; i < 5; i++) CHECK(five[i]->unlock(theirs[i], RGBA, at, W, H) == 0 && five[i]->read(theirs[i], RGBA, W, H) == p2);
        }

        // 等 GPU 画完的时候不占着 FrameBuffer 的锁：别的渲染线程照常。核少时本来就一次只跑一个线程，看不出来
        if (ahb && sysconf(_SC_NPROCESSORS_ONLN) >= 5) {
            auto slow = (void (*)(int))dlsym(dlopen("libnativewindow.so", RTLD_NOW), "fake_slow");
            slow(500);
            back = false, t0 = now();
            std::thread drawing([&] { CHECK(t.unlock(cb, RGBA, at, W, H) == 0); back = true; });
            Thread other(g, 3);
            const uint32_t mine = other.create(RGBA, W, H);
            double top = 0;
            int n = 0;
            for (double t1; !back; top = std::max(top, now() - t1), n++) t1 = now(), other.read(mine, RGBA, W, H);
            drawing.join();
            slow(0);
            CHECK((now() - t0 > 500 && n > 10 && top < 250) || (fprintf(stderr, "最多差 %.0f ms，%d 次\n", top, n), false));
        }

        // 相机留着的那张先用：不问内核
        g.msg(50, kOpen, nullptr, 0);
        const std::string name = "pipe:qemud:camera:name=back";
        g.msg(50, kData, name.c_str(), name.size() + 1);
        auto say = [&](const std::string& text) {
            g.msg(50, kData, text.c_str(), text.size() + 1);
            for (int i = 0; i < 2000; i++, usleep(1000)) {
                std::lock_guard<std::mutex> l(gCamLock);
                if (gCamText == text) return gCam;
            }
            CHECK(!"相机没听到");
            return 0;
        };
        const int id = say("frame dim=200x120 pix=876758866 offset=" + std::to_string(at) + " whiteb=1,1,1 expcomp=1 time=0");
        CHECK(vmgfx_cam_frame(id, at, W, H, 1, nullptr) == 0);  // 黑的；块里是 p2，这里不去改它
        asked = g.asked;
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && g.asked == asked);
        Bytes b = t.read(cb, RGBA, W, H);
        CHECK(b.size() == W * H * 4 && b[0] == 0 && b[W * H * 2] == 0 && b[W * H * 4 - 2] == 0);
        // 只能用一次；第二次、和相机的大小不同的，都从块里取
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && g.asked == asked + 1 && t.read(cb, RGBA, W, H) == p2);
        CHECK(vmgfx_cam_frame(say("frame dim=100x60 pix=876758866 offset=" + std::to_string(at) + " t"), at, 100, 60, 1, nullptr) == 0);
        s = stats();
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == p2 && stats().has == s.has + 1 && stats().got == s.got + 1);

        // 几个渲染线程一起，各画各的
        std::vector<std::thread> many;
        for (uint32_t k = 0; k < 6; k++)
            many.emplace_back([&, k] {
                Thread th(g, 100 + k);
                const Format& f = kFormats[k % 2 ? 7 : k];
                const uint32_t w = 320 + 16 * k, h = 200, c = th.create(f, w, h);
                const uint64_t o = g.block(Bytes(f.bytes(w, h)));
                for (uint32_t i = 0; i < 40; i++) {
                    const Bytes p = picture(f, w, h, k * 100 + i);
                    g.fill(o, p);
                    CHECK(th.unlock(c, f, o, w, h) == 0);
                    CHECK((f.yuv ? th.readYuv(c, w, h, f.bytes(w, h)) : th.read(c, f, w, h)) == p);
                }
            });
        for (auto& m : many) m.join();

        // 一帧 1080p 要多久
        const Bytes full = picture(RGBA, 1920, 1080, 9);
        const uint32_t fcb = t.create(RGBA, 1920, 1080);
        const uint64_t fat = g.block(full);
        double sum = 0, top = 0;
        const Stats s0 = stats();
        for (int i = 0; i < 30; i++) t0 = now(), t.unlock(fcb, RGBA, fat, 1920, 1080), sum += now() - t0, top = std::max(top, now() - t0);
        t0 = now();
        CHECK(t.read(fcb, RGBA, 1920, 1080) == full);
        const double back1080 = now() - t0;
        s = stats();
        const double take = (s.avg * s.got - s0.avg * s0.got) / 30;
        const uint32_t ycb = t.create(YUV, 1920, 1080);
        const uint64_t yat = g.block(picture(YUV, 1920, 1080, 9));
        t0 = now();
        for (int i = 0; i < 30; i++) t.unlock(ycb, YUV, yat, 1920, 1080);
        const double yuv = (now() - t0) / 30;
        t0 = now();
        for (int i = 0; i < 30; i++) t.readYuv(ycb, 1920, 1080, YUV.bytes(1920, 1080));
        fprintf(stderr, "1080p RGBA 一帧 %.1f ms（最长 %.1f），其中取内容 %.1f ms，画以前读一遍旧的 %.1f ms；1080p YUV 写 %.1f ms，读 %.1f ms\n", sum / 30, top, take, back1080, yuv,
                (now() - t0) / 30);

        // 等到一半虚拟机没了：渲染线程马上醒，下一台连得上
        g.mode = Guest::kHalf;
        asked = g.asked;
        std::vector<uint32_t> q = {OP_rcUpdateColorBufferDMA, 48, fcb, 0, 0, 1920, 1080, kRgba, kByte, (uint32_t)(kPhys + fat), (uint32_t)((kPhys + fat) >> 32), 1920 * 1080 * 4};
        g.msg(1, kData, q.data(), q.size() * 4);
        while (g.asked == asked) usleep(1000);
        g.hangup();
    }
    double t0 = now();
    {
        Guest g(sock, false);  // 老内核：从来不问，和以前一样
        Thread t(g, 1);
        const uint32_t cb = t.create(RGBA, W, H);
        const uint64_t at = g.block(picture(RGBA, W, H, 1));
        const Bytes was = t.read(cb, RGBA, W, H);
        CHECK(now() - t0 < 700);
        CHECK(t.unlock(cb, RGBA, at, W, H) == 0 && t.read(cb, RGBA, W, H) == was && !g.asked);
        const Stats s = stats();
        CHECK(!s.can && s.all == 1 && s.none == 1);
    }
    for (int i = 0; i < 8; i++) {  // 收到一半断开，几个线程都在等
        Guest g(sock, true);
        std::vector<std::thread> many;
        for (uint32_t k = 1; k <= 4; k++)
            many.emplace_back([&, k] {
                Thread t(g, k);
                const uint32_t cb = t.create(RGBA, 640, 480);
                const uint64_t at = g.block(picture(RGBA, 640, 480, k));
                while (!g.gone) t.unlock(cb, RGBA, at, 640, 480);
            });
        usleep(20000 + i * 7000);
        shutdown(g.fd, SHUT_RDWR);
        for (auto& m : many) m.join();
    }
    {
        Guest g(sock, true);
        Thread t(g, 1);
        const uint32_t cb = t.create(RGBA, W, H);
        const Bytes p = picture(RGBA, W, H, 3);
        CHECK(t.unlock(cb, RGBA, g.block(p), W, H) == 0 && t.read(cb, RGBA, W, H) == p && stats().got == 1);
    }
    vmgfx_stop();
    unlink(sock.c_str());
    rmdir(dir);
    fprintf(stderr, "fetch_gl_test %s：%d 项通过，%d 项失败\n", ahb ? "ahb" : "old", gPass.load(), gFail.load());
    fflush(stderr);
    _exit(gFail ? 1 : 0);
}
