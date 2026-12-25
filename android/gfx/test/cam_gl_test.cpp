// 相机的画面能不能真的显示出来：真的 vmgfx + gfxstream + Mesa，这里当虚拟机，照相机驱动（QemuCamera.cpp）和 gralloc 的样子：
// 建缓冲 → 问一张（frame …）→ 收 GFPIPE_BLOCK → 放开缓冲（rcUpdateColorBufferDMA，只有一个地址）→ 读回来对。
// 由 check-gfx.sh 运行。cam_gl_test old|ahb：AhbColorBuffer 关、开（开的时候要假的 AHB 库）
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../camframe.h"
#include "../vmgfx.h"
#include "renderControl_opcodes.h"

static std::atomic<int> gFail{0}, gPass{0};
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

using Bytes = std::vector<uint8_t>;
constexpr uint32_t kRgbaGl = 0x1908, kByte = 0x1401, kData = 2, kClose = 3, kBlock = 8;
enum : uint32_t { kRgba = 0, kYuv = 2 };  // framework_formats.h：0 = 和 GL 一样，2 = YUV_420_888
constexpr uint64_t kPhys = 1ull << 40;    // 内核 GF_AS_PHYS_BASE

static std::mutex gLock;
static std::map<int, std::string> gHeard;  // 相机的连接 → 最后一句话
static int gLast = 0;
static std::atomic<int> gClosed{0};
static void heard(int id, int what, const char* text) {
    std::lock_guard<std::mutex> l(gLock);
    if (what == VMGFX_DEV_OPEN) gLast = id;
    if (what == VMGFX_DEV_MSG) gHeard[id] = text;
    if (what == VMGFX_DEV_CLOSE) gClosed = id;
}

struct Stats {
    unsigned long long all = 0, has = 0, none = 0, wrong = 0, frames = 0, mb = 0;
    bool operator==(const Stats&) const = default;
};
static Stats stats() {
    char b[512];
    Stats s;
    const int n = vmgfx_cam_stats(b, sizeof(b));
    CHECK(n > 0 && n == (int)strlen(b) && !strchr(b, '\n') &&
          sscanf(b, "缓冲更新 %llu 次：有内容 %llu，没有内容 %llu，大小不对 %llu；送进虚拟机 %llu 帧 %llu MB", &s.all, &s.has, &s.none,
                 &s.wrong, &s.frames, &s.mb) == 6);
    CHECK(s.all == s.has + s.none + s.wrong);
    return s;
}

// 一张画面：每个点都不一样，三个平面的走向也不一样（平面认错、步长算错都看得出来）。seed 不同画面就不同
struct Image {
    int w, h;
    Bytes y, u, v;
    vmgfx_picture pic;
    Image(int w, int h, int seed) : w(w), h(h), y(w * h), u(w * h / 4), v(w * h / 4) {
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++) y[j * w + i] = (uint8_t)(60 + (i * 100 / w + seed * 30) % 130);
        for (int j = 0; j < h / 2; j++)
            for (int i = 0; i < w / 2; i++) {
                u[j * w / 2 + i] = (uint8_t)(90 + (j * 160 / h + seed * 20) % 80);
                v[j * w / 2 + i] = (uint8_t)(90 + (i * 90 / w + j * 40 / h + seed * 10) % 80);
            }
        pic = {y.data(), u.data(), v.data(), w, h, w, w / 2, 1, 0, 0};
    }
    Bytes as(int dw, int dh, bool rgba) const {
        const CamSource s{y.data(), u.data(), v.data(), w, h, w, w / 2, 1, 0, false};
        Bytes b;
        camConvert(&s, dw, dh, rgba, [&](const uint8_t* p, size_t n) { return b.insert(b.end(), p, p + n), true; });
        return b;
    }
    // 显示出来应该是什么样。YUV 的由渲染器变成 RGB，照它的算法（yuv_converter.cpp 的 kFragShaderMain_2_4_3）
    Bytes shown(int dw, int dh, bool rgba) const {
        const Bytes p = as(dw, dh, rgba);
        if (rgba) return p;
        Bytes b(dw * dh * 4, 255);
        auto put = [](uint8_t& o, double v) { o = (uint8_t)std::lround(std::clamp(v, 0.0, 255.0)); };
        for (int j = 0; j < dh; j++)
            for (int i = 0; i < dw; i++) {
                const int c = dw * dh + j / 2 * (dw / 2) + i / 2;  // Y 一整面，再 U，再 V
                const double l = (p[j * dw + i] - 255 * 0.0625) * 1.16438, cb = p[c] - 127.5, cr = p[c + dw * dh / 4] - 127.5;
                uint8_t* o = &b[(j * dw + i) * 4];
                put(o[0], l + 1.59603 * cr), put(o[1], l - 0.39176 * cb - 0.81297 * cr), put(o[2], l + 2.01723 * cb);
            }
        return b;
    }
};

struct Guest {
    int fd = -1;
    std::string in;
    Bytes block;
    uint64_t base = 0;
    uint32_t nextPipe = 2;
    int answers = 0;  // 相机的连接上收到几句回话
    explicit Guest(const std::string& path) {
        for (int i = 0; i < 500 && fd < 0; i++) {
            fd = socket(AF_UNIX, SOCK_STREAM, 0);
            sockaddr_un sun{};
            sun.sun_family = AF_UNIX;
            strcpy(sun.sun_path, path.c_str());
            if (connect(fd, (sockaddr*)&sun, sizeof(sun))) close(fd), fd = -1, usleep(10000);
        }
        timeval tv = {20, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        open(1, "pipe:opengles");
        msg(1, kData, std::string(4, '\0'));
    }
    ~Guest() { close(fd); }
    void msg(uint32_t id, uint32_t type, const std::string& d) {
        uint32_t h[3] = {id, type, (uint32_t)d.size()};
        const std::string b = std::string((char*)h, 12) + d;
        if (write(fd, b.data(), b.size()) != (ssize_t)b.size()) perror("write");
    }
    void open(uint32_t id, const std::string& name) { msg(id, 1, ""), msg(id, kData, name + std::string(1, '\0')); }
    bool one() {
        uint32_t h[3];
        if (recv(fd, h, 12, MSG_WAITALL) != 12) return false;
        std::string d(h[2], '\0');
        if (h[2] && recv(fd, &d[0], h[2], MSG_WAITALL) != (ssize_t)h[2]) return false;
        if (h[1] == kBlock) {
            uint64_t at;
            memcpy(&at, d.data(), 8);
            CHECK(at >= base && at - base + d.size() - 8 <= block.size());
            if (at >= base && at - base + d.size() - 8 <= block.size()) memcpy(&block[at - base], &d[8], d.size() - 8);
        } else if (h[0] == 1 && h[1] == kData) in += d;
        else if (h[0] > 1 && h[1] == kData) answers++;
        return true;
    }
    std::string call(uint32_t op, std::vector<uint32_t> args, size_t want, const std::string& tail = "") {
        std::vector<uint32_t> q = {op, (uint32_t)(8 + args.size() * 4 + tail.size())};
        q.insert(q.end(), args.begin(), args.end());
        in.clear();
        const std::string all = std::string((char*)q.data(), q.size() * 4) + tail;
        for (size_t i = 0; i < all.size(); i += 1 << 19) msg(1, kData, all.substr(i, 1 << 19));  // 一条消息最多 1 MB
        while (in.size() < want && one()) {}
        return in;
    }
    int num(uint32_t op, const std::vector<uint32_t>& args, const std::string& tail = "") {
        const auto r = call(op, args, 4, tail);
        int v = -12345;
        if (r.size() == 4) memcpy(&v, r.data(), 4);
        return v;
    }
    uint32_t create(uint32_t w, uint32_t h, uint32_t format) { return num(OP_rcCreateColorBufferDMA, {w, h, kRgbaGl, format}); }
    // gralloc 的 unlock
    static std::vector<uint32_t> unlocked(uint32_t cb, uint64_t at, uint32_t w, uint32_t h) {
        const uint64_t pa = kPhys + at;
        return {cb, 0, 0, w, h, kRgbaGl, kByte, (uint32_t)pa, (uint32_t)(pa >> 32), w * h};
    }
    int dma(uint32_t cb, uint64_t at, uint32_t w, uint32_t h, uint32_t op = OP_rcUpdateColorBufferDMA) { return num(op, unlocked(cb, at, w, h)); }
    void paint(uint32_t cb, uint32_t w, uint32_t h, uint8_t c) {  // 像素跟着指令走的那一种
        const uint32_t n = w * h * 4;
        CHECK(num(OP_rcUpdateColorBuffer, {cb, 0, 0, w, h, kRgbaGl, kByte, n}, std::string(n, (char)c)) == 0);
    }
    Bytes read(uint32_t cb, uint32_t w, uint32_t h) {
        const auto r = call(OP_rcReadColorBuffer, {cb, 0, 0, w, h, kRgbaGl, kByte, w * h * 4}, w * h * 4);
        return Bytes(r.begin(), r.end());
    }
    int camera(const char* name, uint32_t* pipe) {
        const int before = gLast;
        open(*pipe = nextPipe++, std::string("pipe:qemud:camera:name=") + name);
        for (int i = 0; i < 500; i++, usleep(5000)) {
            std::lock_guard<std::mutex> l(gLock);
            if (gLast != before) return gLast;
        }
        CHECK(!"相机没打开");
        return -1;
    }
    // 驱动说一句话，等 App 那边听到
    void say(int cam, uint32_t pipe, const std::string& text) {
        {
            std::lock_guard<std::mutex> l(gLock);
            gHeard.erase(cam);
        }
        msg(pipe, kData, text + std::string(1, '\0'));
        for (int i = 0; i < 1000; i++, usleep(1000)) {
            std::lock_guard<std::mutex> l(gLock);
            if (!gHeard.count(cam)) continue;
            CHECK(gHeard[cam] == text);
            return;
        }
        CHECK(!"没听到");
    }
    void hangup(int cam, uint32_t pipe) {
        msg(pipe, kClose, "");
        for (int i = 0; i < 1000 && gClosed != cam; i++) usleep(1000);
        CHECK(gClosed == cam);
    }
    void ask(int cam, uint32_t pipe, uint64_t at, int w, int h, bool rgba) {
        say(cam, pipe, "frame dim=" + std::to_string(w) + "x" + std::to_string(h) + " pix=" + (rgba ? "876758866" : "842093913") +
                           " offset=" + std::to_string(at) + " whiteb=1,1,1 expcomp=1 time=0");
    }
    // App 答：画面送进虚拟机的那块内存，内容要对
    int answer(int cam, uint64_t at, int w, int h, bool rgba, const Image& im) {
        const Bytes want = im.as(w, h, rgba);
        base = at, block.assign(want.size(), 0);
        int r = -9;
        const int before = answers;
        std::thread t([&] {
            r = vmgfx_cam_frame(cam, at, w, h, rgba, &im.pic);
            CHECK(vmgfx_dev_send(cam, "ok", 2) == 0);
        });
        while (answers == before && one()) {}
        t.join();
        CHECK(block == want);
        return r;
    }
    int frame(int cam, uint32_t pipe, uint64_t at, int w, int h, bool rgba, const Image& im) {
        ask(cam, pipe, at, w, h, rgba);
        return answer(cam, at, w, h, rgba, im);
    }
};

// 每个通道最多差多少；渲染器自己把 YUV 变成 RGB，会有舍入
static int worst(const Bytes& a, const Bytes& b) {
    if (a.size() != b.size() || a.empty()) return 999;
    int m = 0;
    for (size_t i = 0; i < a.size(); i++) m = std::max(m, abs(a[i] - b[i]));
    return m;
}
static bool blank(const Bytes& a) {
    for (size_t i = 0; i < a.size(); i++)
        if (a[i] && (i & 3) != 3) return false;
    return !a.empty();
}

int main(int argc, char** argv) {
    const bool ahb = argc > 1 && !strcmp(argv[1], "ahb");
    setenv("VMGFX_FEATURES", ahb ? "AhbColorBuffer:enabled" : "", 1);
    char dir[] = "/tmp/vmcamXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string sock = std::string(dir) + "/pipe", log = std::string(dir) + "/log";
    vmgfx_log_file(log.c_str());
    vmgfx_dev_listen(heard);
    std::thread([&] { vmgfx_run(sock.c_str(), 320, 640); }).detach();

    const Image one(1280, 960, 1), two(1280, 960, 2), three(1280, 960, 3);
    uint64_t off = 0x10000;
    auto next = [&] { return off += 0x800000; };
    CHECK(worst(one.as(320, 240, true), two.as(320, 240, true)) > 25);
    char tiny[8];
    CHECK(vmgfx_cam_stats(nullptr, 100) < 0 && vmgfx_cam_stats(tiny, 0) < 0 && vmgfx_cam_stats(tiny, sizeof(tiny)) < 0);
    uint64_t left = 0;  // 断开时还留着的那张
    {
        Guest g(sock);
        // 没有相机：CPU 画的别的缓冲，画面不动，照样答 0
        const uint32_t plain = g.create(64, 64, kRgba);
        g.paint(plain, 64, 64, 77);
        CHECK(stats() == Stats{});
        CHECK(g.dma(plain, 0x3000, 64, 64) == 0 && g.read(plain, 64, 64) == Bytes(64 * 64 * 4, 77));
        CHECK((stats() == Stats{1, 0, 1, 0, 0, 0}));

        uint32_t p1, p2;
        const int cam = g.camera("back", &p1);
        g.say(cam, p1, "connect"), g.say(cam, p1, "start");
        // 驱动报给安卓的六种大小（CamHub.SIZES），两种格式；每块缓冲来两张，第二张要盖掉第一张
        Stats s = stats();
        uint64_t bytes = 0;
        for (auto d : {std::pair{640, 480}, {352, 288}, {320, 240}, {176, 144}, {1280, 720}, {1280, 960}})
            for (bool rgba : {true, false}) {
                const int w = d.first, h = d.second;
                const uint32_t cb = g.create(w, h, rgba ? kRgba : kYuv);
                const uint64_t at = next();
                for (const Image* im : {&one, &two}) {
                    CHECK(g.frame(cam, p1, at, w, h, rgba, *im) == 0 && g.dma(cb, at, w, h) == 0);
                    bytes += rgba ? w * h * 4 : w * h * 3 / 2;
                    s.all++, s.has++, s.frames++, s.mb = bytes >> 20;
                    const int m = worst(g.read(cb, w, h), im->shown(w, h, rgba));
                    CHECK(m <= (rgba ? 0 : 2) || (fprintf(stderr, "%dx%d %s：最多差 %d\n", w, h, rgba ? "RGBA" : "YUV", m), false));
                    CHECK(stats() == s);
                }
                // 没有新的一张又来取：留着原来的画面
                CHECK(g.dma(cb, at, w, h) == 0 && worst(g.read(cb, w, h), two.shown(w, h, rgba)) <= (rgba ? 0 : 2));
                s.all++, s.none++;
                CHECK(stats() == s);
            }

        const int W = 320, H = 240;
        const Bytes pic1 = one.as(W, H, true), pic2 = two.as(W, H, true);
        const uint32_t cb = g.create(W, H, kRgba);
        uint64_t at = next();
        // 相机写过以后客户机的 CPU 又画了别的：不许拿旧的相机画面盖上去
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0 && g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == pic1);
        g.paint(cb, W, H, 9);
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == Bytes(W * H * 4, 9));

        // 不认识的位置；它不影响留着的那张
        s = stats();
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0);
        CHECK(g.dma(cb, at + 4096, W, H) == 0 && g.read(cb, W, H) == Bytes(W * H * 4, 9));
        CHECK(stats().none == s.none + 1);
        // 读的那条指令：不做，也不把留着的弄脏、拿走
        CHECK(g.dma(cb, at, W, H, OP_rcReadColorBufferDMA) == -1 && g.dma(cb, at + 4096, W, H, OP_rcReadColorBufferDMA) == -1);
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == pic1 && stats().has == s.has + 1);

        // 大小不对：不上传，也不留着给下一个
        g.paint(cb, W, H, 9);
        struct { int w, h; bool rgba; uint32_t cw, ch, format; } bad[] = {
            {320, 240, true, 640, 480, kRgba}, {640, 480, true, 320, 240, kRgba},
            {240, 320, true, 320, 240, kRgba},  // 字节一样多，宽高反了
            {640, 480, false, 360, 320, kRgba}, {360, 320, true, 640, 480, kYuv},  // 字节一样多，格式不同
            {320, 240, true, 320, 240, kYuv}, {320, 240, false, 320, 240, kRgba},
            {320, 240, false, 320, 240, 3 /* NV12：U、V 交错 */},
        };
        for (auto& b : bad) {
            const uint32_t c = g.create(b.cw, b.ch, b.format);
            const Bytes was = g.read(c, b.cw, b.ch);
            at = next();
            s = stats();
            CHECK(g.frame(cam, p1, at, b.w, b.h, b.rgba, one) == 0);
            CHECK(g.dma(c, at, b.cw, b.ch) == 0 && g.read(c, b.cw, b.ch) == was && stats().wrong == s.wrong + 1);
            const uint32_t good = g.create(b.w, b.h, b.rgba ? kRgba : kYuv);
            CHECK(g.dma(good, at, b.w, b.h) == 0 && blank(g.read(good, b.w, b.h)) && stats().none == s.none + 1);
        }
        // 没有这个 ColorBuffer
        at = next();
        s = stats();
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0 && g.dma(0xfffffff0u, at, W, H) == 0 && stats().has == s.has);

        // 同一个位置后来给了别的 App 的缓冲（驱动问过以后才建的）：什么也不许显示
        at = next();
        s = stats();
        g.ask(cam, p1, at, W, H, true);
        const uint32_t other = g.create(W, H, kRgba);
        CHECK(g.answer(cam, at, W, H, true, one) == 0);
        CHECK(g.dma(other, at, W, H) == 0 && blank(g.read(other, W, H)));
        CHECK(stats().none == s.none + 1 && stats().has == s.has);
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == Bytes(W * H * 4, 9));  // 也不留着了

        // CPU 自己读的那种（照相、YUV 分析）没有人来取：驱动说下一句话时就丢掉
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0 && g.frame(cam, p1, next(), W, H, true, two) == 0);
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == Bytes(W * H * 4, 9));
        CHECK(g.dma(cb, off, W, H) == 0 && g.read(cb, W, H) == pic2);
        g.paint(cb, W, H, 9);
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0);
        g.say(cam, p1, "stop");
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == Bytes(W * H * 4, 9));

        // 两个相机，各取各的；关掉一个，另一个的还在
        const int front = g.camera("front", &p2);
        const uint32_t cb2 = g.create(W, H, kYuv);
        const uint64_t at2 = next();
        at = next();
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0 && g.frame(front, p2, at2, W, H, false, two) == 0);
        CHECK(g.dma(cb2, at2, W, H) == 0 && worst(g.read(cb2, W, H), two.shown(W, H, false)) <= 2);
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == pic1);
        CHECK(g.frame(cam, p1, at, W, H, true, two) == 0 && g.frame(front, p2, at2, W, H, false, one) == 0);
        g.hangup(front, p2);
        CHECK(g.dma(cb2, at2, W, H) == 0 && worst(g.read(cb2, W, H), two.shown(W, H, false)) <= 2);  // 还是上一张
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == pic2);
        CHECK(vmgfx_cam_frame(front, at2, W, H, 0, &one.pic) == -1);

        // 一直没人要：两秒多以后内存就还了；再来新的照样好
        g.paint(cb, W, H, 9);
        CHECK(g.frame(cam, p1, at, W, H, true, one) == 0);
        sleep(3);
        CHECK(g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == Bytes(W * H * 4, 9));
        CHECK(g.frame(cam, p1, at, W, H, true, two) == 0 && g.dma(cb, at, W, H) == 0 && g.read(cb, W, H) == pic2);

        // 取不到的很多时日志也只有几行
        s = stats();
        for (int i = 0; i < 2100; i++) g.dma(plain, 0x3000, 64, 64);
        CHECK(stats().none == s.none + 2100 && g.read(plain, 64, 64) == Bytes(64 * 64 * 4, 77));

        CHECK(g.frame(cam, p1, left = next(), W, H, true, three) == 0);  // 留着一张就断开
    }
    for (int i = 0; i < 1000 && gClosed != 1; i++) usleep(1000);
    {
        Guest g(sock);  // 又一台虚拟机：上一台的画面、数字都没有了
        const uint32_t cb = g.create(320, 240, kRgba);
        CHECK(stats() == Stats{});
        CHECK(g.dma(cb, left, 320, 240) == 0 && blank(g.read(cb, 320, 240)));
        CHECK((stats() == Stats{1, 0, 1, 0, 0, 0}));
        uint32_t p;
        const int cam = g.camera("back", &p);
        const uint64_t at = next();
        CHECK(g.frame(cam, p, at, 320, 240, true, two) == 0 && g.dma(cb, at, 320, 240) == 0 && g.read(cb, 320, 240) == two.as(320, 240, true));
        // 送到一半虚拟机没了：不留，也不算送过
        g.ask(cam, p, at, 1280, 960, true);
        std::thread t([&] { CHECK(vmgfx_cam_frame(cam, at, 1280, 960, 1, &three.pic) == -1); });
        g.base = at, g.block.assign(1280 * 960 * 4, 0);
        CHECK(g.one());
        shutdown(g.fd, SHUT_RDWR);
        t.join();
        CHECK(stats().frames == 1);
    }
    {
        Guest g(sock);
        const uint32_t cb = g.create(1280, 960, kRgba);
        CHECK(g.dma(cb, off, 1280, 960) == 0 && blank(g.read(cb, 1280, 960)) && (stats() == Stats{1, 0, 1, 0, 0, 0}));
        // 相机开开关关，两个渲染线程抢同一张：只有一个拿得到，另一个什么也不显示
        const uint32_t cb2 = g.create(1280, 960, kRgba), other = 9000;
        g.open(other, "pipe:opengles"), g.msg(other, kData, std::string(4, '\0'));
        const Bytes pic[2] = {two.as(1280, 960, true), one.as(1280, 960, true)};
        std::atomic<bool> stop{false};
        std::thread t([&] {
            for (int i = 0; !stop; i++) vmgfx_cam_stats(tiny, sizeof(tiny));
        });
        const Stats s = stats();
        for (int i = 0; i < 30; i++) {
            uint32_t p;
            const int cam = g.camera("back", &p);
            const uint64_t at = next();
            CHECK(g.frame(cam, p, at, 1280, 960, true, i & 1 ? one : two) == 0);
            std::vector<uint32_t> q = {OP_rcUpdateColorBufferDMA, 48};
            for (uint32_t v : Guest::unlocked(cb2, at, 1280, 960)) q.push_back(v);
            const int before = g.answers;
            g.msg(other, kData, std::string((char*)q.data(), q.size() * 4));
            CHECK(g.dma(cb, at, 1280, 960) == 0);
            while (g.answers == before && g.one()) {}
            CHECK(stats().has == s.has + i + 1 && stats().none == s.none + i + 1);
            CHECK((g.read(cb, 1280, 960) == pic[i & 1]) != (g.read(cb2, 1280, 960) == pic[i & 1]));
            g.paint(cb, 1280, 960, 9), g.paint(cb2, 1280, 960, 9);
            g.hangup(cam, p);
        }
        stop = true;
        t.join();
    }
    if (ahb) {  // 缓冲真的有 AHB，不是悄悄退回去的
        char b[4096];
        vmgfx_vmbuf_stats(b, sizeof(b));
        CHECK(strstr(b, "feature=1 ") && !strstr(b, "made=0 ") && strstr(b, "fallback=0 "));
    }
    vmgfx_log_file(nullptr);
    int lines = 0;
    if (FILE* f = fopen(log.c_str(), "r")) {
        char b[4096];
        while (fgets(b, sizeof(b), f)) lines += !strncmp(b, "vmgfx: CPU 写的缓冲没有内容可取", strlen("vmgfx: CPU 写的缓冲没有内容可取"));
        fclose(f);
    }
    CHECK(lines == 5 || (fprintf(stderr, "日志 %d 行\n", lines), false));  // 第一台：1、1001、2001；后两台各一行
    vmgfx_stop();
    unlink(sock.c_str()), unlink(log.c_str());
    rmdir(dir);
    fprintf(stderr, "cam_gl_test %s：%d 项通过，%d 项失败\n", ahb ? "ahb" : "old", gPass.load(), gFail.load());
    fflush(stderr);
    _exit(gFail ? 1 : 0);
}
