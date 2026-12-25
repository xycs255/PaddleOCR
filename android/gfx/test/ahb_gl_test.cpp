// AhbColorBuffer 的整条路在云端走一遍：真的 vmgfx + gfxstream + Mesa（llvmpipe），假的 AHB（fake_ahb.cpp），
// 从 vmbuf socket 拿 fd，当「客户机 GPU」读写那块内存。由 check-gfx.sh 运行。
//   ahb_gl_test on         全部检查
//   ahb_gl_test fallback   FAKE_AHB_FAIL 设了某种失败：必须退回普通纹理，画面操作照常（big：只有大的退回）
//   ahb_gl_test off        特性关：不许有任何 AHB
// 三种方式都把画面操作的结果按「标签 CRC」打印出来，脚本对账。
#include <errno.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <zlib.h>

#include <functional>
#include <map>
#include <thread>

#include "../vmbuf_server.h"
#include "../vmgfx.h"
#include "OpenGLESDispatch/DispatchTables.h"
#include "color_buffer.h"
#include "color_buffer_gl.h"
#include "frame_buffer.h"
#include "gfxstream/host/hwc2.h"
#include "render_thread_info.h"

using namespace gfxstream::host;
using gfxstream::host::gl::s_gles2;
using F = GfxstreamFormat;
using Bytes = std::vector<uint8_t>;

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static bool gOn = false;       // ColorBuffer 应该有 AHB
static bool gBig = false;      // 大于 100 宽的 AHB 分配不出来：一部分有、一部分退回，要能混着用
static const char* gSock = nullptr;
static int (*guestWrote)(int);
static int (*fakeLive)();
static int (*fakeRetargets)();

static void say(const char* label, const Bytes& b) {
    printf("画面 %s %08lx\n", label, crc32(0, b.data(), b.size()));
}
static std::string stats() {
    char b[4096];
    int n = vmgfx_vmbuf_stats(b, sizeof(b));
    return std::string(b, n);
}
static bool has(const std::string& k) { return (stats() + " ").find(k + " ") != std::string::npos; }

// 虚拟机内核那一端
struct Cli {
    int fd;
    Cli() {
        fd = socket(AF_UNIX, SOCK_SEQPACKET, 0);
        sockaddr_un sun{};
        sun.sun_family = AF_UNIX;
        strcpy(sun.sun_path, gSock);
        if (connect(fd, (sockaddr*)&sun, sizeof(sun))) perror("connect vmbuf"), _exit(2);
        timeval tv = {5, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    }
    ~Cli() { close(fd); }
    VmbufRep call(uint32_t op, uint32_t cb, uint32_t w = 0, uint32_t h = 0, uint32_t f = 0, int* got = nullptr) {
        VmbufReq q{kVmbufMagic, op, 1, cb, w, h, f, 0};
        VmbufRep r{};
        r.err = -ETIMEDOUT;
        send(fd, &q, sizeof(q), 0);
        alignas(cmsghdr) char ctl[256];
        iovec iov = {&r, sizeof(r)};
        msghdr mh{};
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        mh.msg_control = ctl;
        mh.msg_controllen = sizeof(ctl);
        if (recvmsg(fd, &mh, 0) != sizeof(r)) r.err = -ETIMEDOUT;
        int n = 0;
        if (cmsghdr* cm = CMSG_FIRSTHDR(&mh)) {
            n = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            int f0;
            memcpy(&f0, CMSG_DATA(cm), sizeof(int));
            if (got) *got = f0; else close(f0);
        }
        if ((op == kVmbufGet && !r.err) != (n == 1)) r.err = -EPROTO;
        return r;
    }
};

// 客户机 GPU 眼里的一块缓冲
struct Guest {
    int fd = -1;
    VmbufRep r{};
    uint8_t* map = nullptr;
    uint32_t bpp = 0;
    Guest(Cli& c, uint32_t cb, bool bgra = false) {
        r = c.call(kVmbufGet, bgra ? cb | kVmbufCbBgra : cb, 0, 0, 0, &fd);
        if (r.err) return;
        map = (uint8_t*)mmap(nullptr, r.size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (map == MAP_FAILED) map = nullptr;
        bpp = r.fourcc == 0x36314752 ? 2 : r.fourcc == 0x48344241 ? 8 : 4;
    }
    ~Guest() {
        if (map) munmap(map, r.size);
        if (fd >= 0) close(fd);
    }
    bool ok() const { return map; }
    Bytes read() const {
        Bytes b;
        for (uint32_t y = 0; y < r.height; y++) b.insert(b.end(), map + y * r.stride, map + y * r.stride + r.width * bpp);
        return b;
    }
    void fill(const void* px) {
        for (uint32_t y = 0; y < r.height; y++)
            for (uint32_t x = 0; x < r.width; x++) memcpy(map + y * r.stride + x * bpp, px, bpp);
        CHECK(guestWrote(fd) == 0);
    }
};

static Bytes pattern(size_t n, int seed, F f) {
    Bytes b(n);
    for (size_t i = 0; i < n; i++) b[i] = (uint8_t)(i * 13 + (i >> 9) * 7 + seed);
    if (f == F::R16G16B16A16_FLOAT)
        for (size_t i = 1; i < n; i += 2) b[i] = 0x38;
    return b;
}
static Bytes solid(int w, int h, uint8_t r, uint8_t g, uint8_t b, uint8_t a = 255) {
    Bytes v;
    for (int i = 0; i < w * h; i++) v.insert(v.end(), {r, g, b, a});
    return v;
}
static FrameBuffer* fb;
static Bytes readCb(uint32_t h, int w, int hh, F f, int bpp) {
    Bytes b((size_t)w * hh * bpp, 0xAA);
    fb->readColorBuffer(h, 0, 0, w, hh, f, b.data(), b.size());
    return b;
}
static bool near(const Bytes& a, const Bytes& b, int tol) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); i++)
        if (abs(a[i] - b[i]) > tol) return false;
    return true;
}
// 和客户机关掉 refcount pipe 一样：编号先排队，下一次建缓冲时才真的放掉
static void release(uint32_t cb) { fb->onLastColorBufferRef(cb); }
static void releaseNow(uint32_t cb) {
    release(cb);
    release(fb->createColorBuffer(8, 8, F::B8G8R8A8_UNORM));
}

struct Fmt {
    const char* name;
    F f;
    int bpp;            // CPU 上传的每像素字节
    uint32_t fourcc;    // 期望
    uint8_t red[8];     // 这种格式的红色（alpha 1）
};
static const Fmt kFmts[] = {
    {"rgba", F::R8G8B8A8_UNORM, 4, 0x34324241, {255, 0, 0, 255}},
    {"rgbx", F::R8G8B8_UNORM, 3, 0x34324258, {255, 0, 0, 0}},
    {"565", F::R5G6B5_UNORM, 2, 0x36314752, {0x00, 0xF8}},
    {"1010102", F::R10G10B10A2_UNORM, 4, 0x30334241, {0xFF, 0x03, 0x00, 0xC0}},
    {"fp16", F::R16G16B16A16_FLOAT, 8, 0x48344241, {0x00, 0x3C, 0, 0, 0, 0, 0x00, 0x3C}},
};

static void testFormat(Cli& c, const Fmt& t, int w, int h) {
    const bool gOn = ::gOn && !(gBig && w > 100);
    char label[64];
    auto L = [&](const char* s) { snprintf(label, sizeof(label), "%s-%dx%d-%s", t.name, w, h, s); return label; };
    const uint32_t cb = fb->createColorBuffer(w, h, t.f);
    CHECK(cb);
    Bytes up = pattern((size_t)w * h * t.bpp, 3, t.f);
    CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, t.f, up.data()));
    // 局部更新
    Bytes part = pattern(20 * 5 * t.bpp, 99, t.f);
    CHECK(fb->updateColorBuffer(cb, 7, 3, 20, 5, t.f, part.data()));
    for (int y = 0; y < 5; y++) memcpy(&up[((3 + y) * w + 7) * t.bpp], &part[y * 20 * t.bpp], 20 * t.bpp);
    Bytes back = readCb(cb, w, h, t.f, t.bpp);
    CHECK(back == up);
    say(L("回读"), back);

    Guest g(c, cb);
    if (!gOn) {
        CHECK(g.r.err == -EOPNOTSUPP);
    } else {
        CHECK(g.ok());
        if (g.ok()) {
            CHECK(g.r.width == (uint32_t)w && g.r.height == (uint32_t)h && g.r.fourcc == t.fourcc && !g.r.modifier);
            CHECK(g.r.stride > (uint32_t)w * g.bpp && g.r.size >= (uint64_t)g.r.stride * h);
            // CPU 上传返回以后客户机 GPU 就看得到
            Bytes mem = g.read();
            if (t.bpp == 3) {
                Bytes m3;
                for (size_t i = 0; i < mem.size(); i++) if (i % 4 != 3) m3.push_back(mem[i]);
                mem = m3;
            }
            CHECK(mem == up);
            // 客户机 GPU 画的，渲染器读得到；反复几次（缓存里已经有旧内容）
            for (int k = 0; k < 3; k++) {
                uint8_t px[8] = {};
                if (k == 1) px[0] = 0x40;  // 随便一个别的颜色
                g.fill(k == 1 ? px : t.red);
                if (t.f == F::R16G16B16A16_FLOAT) {
                    Bytes b = readCb(cb, w, h, t.f, 8);
                    CHECK(!memcmp(b.data(), k == 1 ? px : t.red, 8) && !memcmp(&b[b.size() - 8], k == 1 ? px : t.red, 8));
                } else if (k != 1) {
                    CHECK(near(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4), solid(w, h, 255, 0, 0), 0));
                } else {
                    CHECK(!near(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4), solid(w, h, 255, 0, 0), 0));
                }
            }
            // 再从 CPU 写回来：客户机看到新的
            CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, t.f, up.data()));
            CHECK(readCb(cb, w, h, t.f, t.bpp) == up);
            Bytes m2 = g.read();
            CHECK(!memcmp(m2.data(), up.data(), 3));
            // 客户机画完以后 CPU 只改一小块：其余的还是客户机画的
            g.fill(t.red);
            CHECK(fb->updateColorBuffer(cb, 7, 3, 20, 5, t.f, part.data()));
            Bytes mix = g.read();
            CHECK(!memcmp(&mix[(3 * w + 7) * g.bpp], part.data(), 3));
            CHECK(!memcmp(mix.data(), t.red, 2) && !memcmp(&mix[(8 * w + 7) * g.bpp], t.red, 2));
        }
    }
    releaseNow(cb);
    CHECK(c.call(kVmbufGet, cb).err == -ENOENT);
    if (g.ok()) CHECK(g.map[0] == g.read()[0]);  // 编号没了，已经拿到的内存还在
}

// 上传格式和存储格式不同
static void testConvert(Cli& c) {
    const int w = 67, h = 21;
    Bytes rgba = pattern((size_t)w * h * 4, 5, F::R8G8B8A8_UNORM);
    struct { const char* name; F f; int tol; bool opaque; } cases[] = {
        {"rgbx", F::R8G8B8_UNORM, 0, true},
        {"565", F::R5G6B5_UNORM, 9, true},
        {"fp16", F::R16G16B16A16_FLOAT, 1, false},
    };
    for (auto& k : cases) {
        const uint32_t cb = fb->createColorBuffer(w, h, k.f);
        CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, F::R8G8B8A8_UNORM, rgba.data()));
        Bytes part = solid(9, 4, 10, 200, 30);
        CHECK(fb->updateColorBuffer(cb, 11, 2, 9, 4, F::R8G8B8A8_UNORM, part.data()));
        Bytes want = rgba;
        for (int y = 0; y < 4; y++) memcpy(&want[((2 + y) * w + 11) * 4], &part[y * 9 * 4], 9 * 4);
        if (k.f == F::R16G16B16A16_FLOAT) {
            if (gOn) {
                Bytes b = readCb(cb, w, h, k.f, 8);
                uint16_t r;  // (11,2) 的 G = 200/255 → 半精度 0x3A46 附近
                memcpy(&r, &b[(2 * w + 11) * 8 + 2], 2);
                CHECK(abs((int)r - 0x3A46) <= 2);
            }
        } else {
            if (gOn && k.opaque) for (size_t i = 3; i < want.size(); i += 4) want[i] = 255;
            CHECK(near(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4), want, gOn ? k.tol : 0));
        }
        if (gOn) {
            Guest g(c, cb);
            CHECK(g.ok());
            if (g.ok() && k.f == F::R8G8B8_UNORM) {
                Bytes m = g.read();
                bool same = true;
                for (size_t i = 0; i < m.size(); i++) if (i % 4 != 3) same &= m[i] == want[i];
                CHECK(same);
            }
        }
        release(cb);
    }
    // RGBA 存储收 565 和 BGRA
    uint32_t cb = fb->createColorBuffer(w, h, F::R8G8B8A8_UNORM);
    Bytes p565;
    for (int i = 0; i < w * h; i++) p565.insert(p565.end(), {0xE0, 0x07});  // 绿
    CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, F::R5G6B5_UNORM, p565.data()));
    CHECK(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4) == solid(w, h, 0, 255, 0));
    release(cb);
    cb = fb->createColorBuffer(w, h, F::R8G8B8A8_UNORM);
    Bytes bgra = solid(w, h, 255, 10, 20);  // 蓝 255
    CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, F::B8G8R8A8_UNORM, bgra.data()));
    CHECK(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4) == solid(w, h, 20, 10, 255));
    // 换一种上传格式再来（中转纹理要跟着变）
    if (gOn) {
        CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, F::R5G6B5_UNORM, p565.data()));
        CHECK(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4) == solid(w, h, 0, 255, 0));
        Bytes back565 = readCb(cb, w, h, F::R5G6B5_UNORM, 2);
        CHECK(back565 == p565);
    }
    release(cb);
    // BGRA 存储不用 AHB
    cb = fb->createColorBuffer(w, h, F::B8G8R8A8_UNORM);
    CHECK(c.call(kVmbufGet, cb).err == -EOPNOTSUPP);
    CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, F::B8G8R8A8_UNORM, bgra.data()));
    say("bgra", readCb(cb, w, h, F::B8G8R8A8_UNORM, 4));
    release(cb);
}

static void testYuv(Cli& c) {
    const int w = 64, h = 48;
    for (F f : {F::YV12, F::YV21, F::NV12}) {
        const uint32_t cb = fb->createColorBuffer(w, h, f);
        CHECK(cb);
        Bytes yuv(w * h * 3 / 2);
        for (size_t i = 0; i < yuv.size(); i++) yuv[i] = i < (size_t)w * h ? 40 + (i % w) * 2 : 90 + (i % 32);
        CHECK(fb->updateColorBuffer(cb, 0, 0, w, h, F::R8G8B8A8_UNORM, yuv.data()));
        auto* cbGl = std::static_pointer_cast<ColorBuffer>(fb->findColorBuffer(cb))->getColorBufferGl();
        Bytes rgba(w * h * 4);
        CHECK(cbGl->readPixels(0, 0, w, h, F::R8G8B8A8_UNORM, rgba.data(), rgba.size()));
        say(("yuv" + std::to_string((int)f)).c_str(), rgba);
        Bytes raw(yuv.size());
        fb->readColorBufferYUV(cb, 0, 0, w, h, raw.data(), raw.size());
        CHECK(raw == yuv);
        if (gOn) {
            Guest g(c, cb);
            CHECK(g.ok() && g.r.fourcc == 0x34324241);
            if (g.ok()) CHECK(g.read() == rgba);
        }
        release(cb);
    }
}

static bool compose(uint32_t target, std::vector<uint32_t> layers, int w, int h) {
    std::vector<uint8_t> buf(sizeof(ComposeDevice) + layers.size() * sizeof(ComposeLayer));
    auto* d = (ComposeDevice*)buf.data();
    d->version = 1;
    d->targetHandle = target;
    d->numLayers = layers.size();
    for (size_t i = 0; i < layers.size(); i++) {
        ComposeLayer l{};
        l.cbHandle = layers[i];
        l.composeMode = HWC2_COMPOSITION_DEVICE;
        const int x = (int)i * w / 2;
        l.displayFrame = {x, 0, x + w / 2, h};
        l.crop = {0, 0, (float)(w / 2), (float)h};
        l.blendMode = HWC2_BLEND_MODE_NONE;
        l.alpha = 1;
        d->layer[i] = l;
    }
    return fb->compose(buf.size(), buf.data(), false);
}

static void testCompose(Cli& c) {
    const int w = 80, h = 40;
    const uint32_t target = fb->createColorBuffer(w, h, F::R8G8B8A8_UNORM);
    const uint32_t a = fb->createColorBuffer(w / 2, h, F::R8G8B8A8_UNORM);
    const uint32_t b = fb->createColorBuffer(w / 2, h, F::R8G8B8_UNORM);
    Bytes red = solid(w / 2, h, 255, 0, 0), blue = solid(w / 2, h, 0, 0, 255);
    CHECK(fb->updateColorBuffer(a, 0, 0, w / 2, h, F::R8G8B8A8_UNORM, red.data()));
    CHECK(fb->updateColorBuffer(b, 0, 0, w / 2, h, F::R8G8B8A8_UNORM, blue.data()));
    auto expect = [&](const Bytes& l, const Bytes& r) {
        Bytes got = readCb(target, w, h, F::R8G8B8A8_UNORM, 4);
        bool ok = true;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                const Bytes& s = x < w / 2 ? l : r;
                ok &= !memcmp(&got[(y * w + x) * 4], &s[(y * (w / 2) + x % (w / 2)) * 4], 3);
            }
        return ok;
    };
    CHECK(compose(target, {a, b}, w, h));
    CHECK(expect(red, blue));
    say("合成", readCb(target, w, h, F::R8G8B8A8_UNORM, 4));
    if (gOn) {
        CHECK(has("swap=0") && has("swap_max_ms=0.0"));  // 没有窗口就没有送显
        CHECK(has("compose_wait=0"));  // 没交出去过的缓冲不用等
        Guest ga(c, a), gb(c, b);
        CHECK(ga.ok() && gb.ok());
        const uint8_t green[4] = {0, 255, 0, 255}, white[4] = {255, 255, 255, 0};
        for (int k = 0; k < 4 && ga.ok() && gb.ok(); k++) {  // 每一帧都换颜色：渲染器不能用上一帧的
            ga.fill(k % 2 ? white : green);
            gb.fill(k % 2 ? green : white);
            CHECK(compose(target, {a, b}, w, h));
            CHECK(k % 2 ? expect(solid(w / 2, h, 255, 255, 255), solid(w / 2, h, 0, 255, 0))
                        : expect(solid(w / 2, h, 0, 255, 0), solid(w / 2, h, 255, 255, 255)));
        }
        CHECK(has("compose_wait=4"));
        // 合成目标也交给客户机（截图）：合成返回时它就看得到
        Guest gt(c, target);
        ga.fill(green);
        gb.fill(green);
        CHECK(compose(target, {a, b}, w, h));
        CHECK(gt.ok() && gt.read() == solid(w, h, 0, 255, 0));
        // 缩放读回（截屏路径）
        ga.fill(white);
        auto* cbGl = std::static_pointer_cast<ColorBuffer>(fb->findColorBuffer(a))->getColorBufferGl();
        Bytes s(20 * 20 * 4);
        CHECK(cbGl->readPixelsScaled(20, 20, 0, {}, F::R8G8B8A8_UNORM, s.data(), std::nullopt));
        CHECK(s[0] == 255 && s[1] == 255 && s[2] == 255);
        ga.fill(green);
        Bytes rb(w / 2 * h * 4);
        CHECK(cbGl->readback(rb.data()));
        CHECK(rb == solid(w / 2, h, 0, 255, 0));
    }
    // 编号放掉以后还拿来合成：不能崩
    releaseNow(a);
    CHECK(compose(target, {a, b}, w, h));
    release(b);
    release(target);
}

// 客户机的 BGRA_8888 缓冲：底是 RGBA 的 ColorBuffer，Turnip 却按 B、G、R、A 写，显示出来红蓝不能颠倒
static void testGuestBgra(Cli& c) {
    const int w = 80, h = 40;
    const uint32_t target = fb->createColorBuffer(w, h, F::R8G8B8A8_UNORM);
    const uint32_t a = fb->createColorBuffer(w / 2, h, F::R8G8B8A8_UNORM);
    const uint32_t b = fb->createColorBuffer(w / 2, h, F::R8G8B8A8_UNORM);
    const uint32_t x = fb->createColorBuffer(w / 2, h, F::R8G8B8_UNORM);
    if (!gOn) {
        CHECK(c.call(kVmbufGet, a | kVmbufCbBgra).err == -EOPNOTSUPP);
    } else {
        CHECK(has("bgra=0"));
        { Guest plain(c, a); CHECK(plain.ok() && plain.r.fourcc == 0x34324241); }
        Guest ga(c, a, true), gb(c, b), gx(c, x, true);
        CHECK(ga.ok() && ga.r.fourcc == 0x34325241);  // AR24
        CHECK(gb.ok() && gb.r.fourcc == 0x34324241);
        CHECK(gx.ok() && gx.r.fourcc == 0x34324258);  // 不是 RGBA 做底的，记号不算数
        CHECK(has("bgra=1"));
        // 同一种颜色 (200, 30, 10)，两块缓冲的字节序不一样
        const uint8_t bgra[4] = {10, 30, 200, 255}, rgba[4] = {200, 30, 10, 255};
        const Bytes want = solid(w / 2, h, 200, 30, 10);
        auto shown = [&] {
            Bytes got = readCb(target, w, h, F::R8G8B8A8_UNORM, 4);
            for (size_t i = 3; i < got.size(); i += 4) got[i] = 255;
            return got;
        };
        for (int k = 0; k < 2; k++) {
            ga.fill(bgra);
            gb.fill(rgba);
            CHECK(compose(target, {a, b}, w, h));
            CHECK(shown() == solid(w, h, 200, 30, 10));
        }
        gx.fill(rgba);
        CHECK(compose(target, {x, b}, w, h));
        CHECK(shown() == solid(w, h, 200, 30, 10));
        // 宿主截图、录屏拿到的是颜色，客户机 CPU 回读拿到的是它自己写的字节
        auto* cbGl = std::static_pointer_cast<ColorBuffer>(fb->findColorBuffer(a))->getColorBufferGl();
        for (auto [sw, sh] : {std::pair{w / 2, h}, {20, 20}}) {
            Bytes s(sw * sh * 4);
            CHECK(cbGl->readPixelsScaled(sw, sh, 0, {}, F::R8G8B8A8_UNORM, s.data(), std::nullopt));
            CHECK(near(s, solid(sw, sh, 200, 30, 10), 1));
        }
        Bytes rb(w / 2 * h * 4);
        CHECK(cbGl->readback(rb.data()));
        CHECK(rb == want);
        CHECK(readCb(a, w / 2, h, F::R8G8B8A8_UNORM, 4) == solid(w / 2, h, 10, 30, 200));
        // 客户机 CPU 写：字节原样进去，合成出来颜色也对
        Bytes up = solid(w / 2, h, 1, 2, 250);
        CHECK(fb->updateColorBuffer(a, 0, 0, w / 2, h, F::R8G8B8A8_UNORM, up.data()));
        CHECK(ga.read() == up);
        CHECK(compose(target, {a, a}, w, h));
        CHECK(shown() == solid(w, h, 250, 2, 1));
    }
    for (uint32_t cb : {a, b, x, target}) release(cb);
}

// 客户机里走 gfxstream 的 GL 程序：画到窗口面再贴到 ColorBuffer、把 ColorBuffer 当纹理
static void testGuestGl(Cli& c) {
    const int w = 96, h = 64;
    auto info = std::make_unique<RenderThreadInfo>();
    info->initGl(fb->getEmulationGl());
    const uint32_t cb = fb->createColorBuffer(w, h, F::R8G8B8A8_UNORM);
    const uint32_t ctx = fb->createEmulatedEglContext(0, 0, gl::GLESApi_3_0);
    const uint32_t surf = fb->createEmulatedEglWindowSurface(0, w, h);
    CHECK(fb->bindContext(ctx, surf, surf));
    CHECK(fb->setEmulatedEglWindowSurfaceColorBuffer(surf, cb));
    auto draw = [&](float r, float g, float b) {
        s_gles2.glClearColor(r, g, b, 1);
        s_gles2.glClear(GL_COLOR_BUFFER_BIT);
        s_gles2.glEnable(GL_SCISSOR_TEST);
        s_gles2.glScissor(0, 0, w / 2, h / 4);  // 左下角一块黑：看得出有没有颠倒
        s_gles2.glClearColor(0, 0, 0, 1);
        s_gles2.glClear(GL_COLOR_BUFFER_BIT);
        s_gles2.glDisable(GL_SCISSOR_TEST);
        CHECK(fb->flushEmulatedEglWindowSurfaceColorBuffer(surf));
    };
    draw(1, 0, 0);
    say("窗口面", readCb(cb, w, h, F::R8G8B8A8_UNORM, 4));
    CHECK(readCb(cb, w, h, F::R8G8B8A8_UNORM, 4)[0] == 255);
    std::unique_ptr<Guest> g;
    if (gOn) {
        g = std::make_unique<Guest>(c, cb);
        CHECK(g->ok());
        draw(0, 0, 1);
        s_gles2.glFinish();  // 客户机等栅栏
        CHECK(g->ok() && g->read() == readCb(cb, w, h, F::R8G8B8A8_UNORM, 4));
        CHECK(g->ok() && g->read()[2] == 255 && g->read()[0] == 0);
    }
    // 当纹理用（SurfaceFlinger 自己合成时）
    GLuint tex, fbo;
    s_gles2.glGenTextures(1, &tex);
    s_gles2.glGenFramebuffers(1, &fbo);
    auto sample = [&] {
        s_gles2.glBindTexture(GL_TEXTURE_2D, tex);
        CHECK(fb->bindColorBufferToTexture(cb));
        s_gles2.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        s_gles2.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
        CHECK(s_gles2.glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
        Bytes b(w * h * 4);
        s_gles2.glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, b.data());
        s_gles2.glBindFramebuffer(GL_FRAMEBUFFER, 0);
        CHECK(s_gles2.glGetError() == GL_NO_ERROR);
        return b;
    };
    CHECK(sample() == readCb(cb, w, h, F::R8G8B8A8_UNORM, 4));
    if (gOn && g->ok()) {
        const uint8_t col[2][4] = {{0, 255, 0, 255}, {255, 255, 0, 255}};
        for (int k = 0; k < 4; k++) {
            g->fill(col[k % 2]);
            CHECK(sample() == solid(w, h, col[k % 2][0], col[k % 2][1], col[k % 2][2]));
        }
        // 渲染到它（FBO）之后，栅栏过了客户机就看得到
        s_gles2.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        s_gles2.glClearColor(0, 1, 1, 1);
        s_gles2.glClear(GL_COLOR_BUFFER_BIT);
        s_gles2.glFinish();
        s_gles2.glBindFramebuffer(GL_FRAMEBUFFER, 0);
        CHECK(g->read() == solid(w, h, 0, 255, 255));
    }
    // GLES1 客户机把它当纹理：翻译层对外来 EGLImage 不处理空指针，这里不能崩
    const uint32_t ctx1 = fb->createEmulatedEglContext(0, 0, gl::GLESApi_CM);
    if (ctx1 && fb->bindContext(ctx1, surf, surf)) {
        GLuint t1;
        gfxstream::host::gl::s_gles1.glGenTextures(1, &t1);
        gfxstream::host::gl::s_gles1.glBindTexture(GL_TEXTURE_2D, t1);
        CHECK(fb->bindColorBufferToTexture(cb));
        gfxstream::host::gl::s_gles1.glFinish();
    }
    fb->bindContext(0, 0, 0);
    fb->destroyEmulatedEglWindowSurface(surf);
    fb->destroyEmulatedEglContext(ctx);
    if (ctx1) fb->destroyEmulatedEglContext(ctx1);
    release(cb);
}

static void testService(Cli& c) {
    // 测试缓冲：gpu-hello 用的路径
    if (gOn) {
        for (auto [fourcc, bpp] : {std::pair{0x34324241u, 4}, {0x34324258u, 4}, {0x36314752u, 2}, {0x30334241u, 4}, {0x48344241u, 8}}) {
            VmbufRep a = c.call(kVmbufTestAlloc, 0, 67, 31, fourcc);
            CHECK(a.err == 0 && a.fourcc == fourcc && a.width == 67);
            Guest g(c, a.cb);
            CHECK(g.ok());
            uint8_t px[8] = {1, 2, 3, 4, 5, 6, 7, 8};
            g.fill(px);
            uLong want = crc32(0, nullptr, 0);
            for (int i = 0; i < 67 * 31; i++) want = crc32(want, px, bpp);
            VmbufRep k = c.call(kVmbufTestCheck, a.cb);
            CHECK(k.err == 0 && k.crc == (uint32_t)want);
            CHECK(c.call(kVmbufTestFree, a.cb).err == 0);
        }
        CHECK(c.call(kVmbufTestAlloc, 0, 8192, 8192, 0x48344241).err == -EINVAL);
        CHECK(c.call(kVmbufTestAlloc, 0, 16, 16, 0x34325241).err == -EINVAL);  // ARGB8888 不支持
        CHECK(c.call(kVmbufTestAlloc, 0, 0, 16, 0x34324241).err == -EINVAL);
    }
    CHECK(c.call(kVmbufGet, 0x7FFFFFFF).err == -ENOENT);
    CHECK(c.call(kVmbufGet, 0).err == -ENOENT);

    // 渲染线程建、传、放缓冲的同时，服务不停地要：不能卡死、不能崩
    std::atomic<bool> done{false};
    std::atomic<uint32_t> last{0};
    std::atomic<int> served{0};
    std::vector<std::thread> t;
    for (int k = 0; k < 2; k++)
        t.emplace_back([&] {
            Cli d;
            while (!done) {
                uint32_t h = last;
                VmbufRep r = d.call(kVmbufGet, h ? h - rand() % 3 : 0);
                if (r.err == 0) served++;
                else CHECK(r.err == -ENOENT || r.err == -EOPNOTSUPP);
            }
        });
    Bytes px = solid(64, 64, 1, 2, 3);
    // 至少 300 次；服务的线程要是一直没赶上一块还在的，就多建一会儿
    for (int i = 0; i < 300 || (gOn && !served && i < 30000); i++) {
        uint32_t h = fb->createColorBuffer(64, 64, F::R8G8B8A8_UNORM);
        last = h;
        CHECK(fb->updateColorBuffer(h, 0, 0, 64, 64, F::R8G8B8A8_UNORM, px.data()));
        release(h);
    }
    done = true;
    for (auto& x : t) x.join();
    CHECK(gOn == (served > 0));
}

int main(int argc, char** argv) {
    const std::string mode = argc > 1 ? argv[1] : "on";
    const char* fail = getenv("FAKE_AHB_FAIL");
    gBig = fail && !strcmp(fail, "big");
    gOn = mode == "on" || gBig;
    setenv("VMGFX_FEATURES", mode == "off" ? "" : "AhbColorBuffer:enabled", 1);
    char dir[] = "/tmp/ahbgltXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string pipe = std::string(dir) + "/pipe", sock = std::string(dir) + "/vmbuf";
    gSock = sock.c_str();
    void* fake = dlopen("libnativewindow.so", RTLD_NOW);
    guestWrote = fake ? (int (*)(int))dlsym(fake, "fake_guest_wrote") : nullptr;
    fakeLive = fake ? (int (*)())dlsym(fake, "fake_live") : nullptr;
    fakeRetargets = fake ? (int (*)())dlsym(fake, "fake_retargets") : nullptr;
    if (!guestWrote || !fakeLive || !fakeRetargets) return fprintf(stderr, "没有假 AHB 库（用 check-gfx.sh 跑）\n"), 1;

    CHECK(vmgfx_vmbuf_listen(sock.c_str()) == 0);
    {
        Cli early;  // 渲染器还没起来
        CHECK(early.call(kVmbufGet, 1).err == -ENOENT);
        CHECK(has("feature=?") || stats().find("feature=? ") != std::string::npos);
    }
    std::thread run([&] { vmgfx_run(pipe.c_str(), 320, 640); });
    int s = -1;
    for (int i = 0; i < 500 && s < 0; i++) {
        s = socket(AF_UNIX, SOCK_STREAM, 0);
        sockaddr_un sun{};
        sun.sun_family = AF_UNIX;
        strcpy(sun.sun_path, pipe.c_str());
        if (connect(s, (sockaddr*)&sun, sizeof(sun))) close(s), s = -1, usleep(10000);
    }
    for (int i = 0; i < 3000 && stats().find("feature=?") != std::string::npos; i++) usleep(10000);
    fb = FrameBuffer::getFB();
    if (!fb) return fprintf(stderr, "渲染器没起来\n"), 1;
    CHECK(stats().find(mode == "off" ? "feature=0" : "feature=1") != std::string::npos);

    {
        Cli c;
        for (const Fmt& t : kFmts) {
            testFormat(c, t, 67, 33);
            testFormat(c, t, 320, 640);
        }
        testConvert(c);
        testYuv(c);
        testCompose(c);
        testGuestBgra(c);
        testGuestGl(c);
        testService(c);
    }
    usleep(200000);
    const std::string st = stats();
    fprintf(stderr, "%s\n", st.c_str());
    if (gOn) {
        CHECK(has(gBig ? "fallback.alloc=5" : "fallback=0") && !has("made=0") && !has("converted=0"));
        for (const char* n : {"rgba8888", "rgbx8888", "rgb565", "rgba1010102", "rgbafp16"})
            CHECK(st.find(std::string("probe.") + n + "=ok") != std::string::npos);
    } else {
        if (mode == "off") CHECK(has("made=0") && has("fallback=0") && has("unsupported=0") && fakeRetargets() == 0);
        else CHECK(!has("fallback=0"));
    }
    CHECK(has("live=" + std::to_string(fakeLive())));  // 库里的计数和真活着的对得上，没有漏
    if (mode == "off") CHECK(fakeLive() == 0);
    vmgfx_vmbuf_stop();
    vmgfx_vmbuf_stop();
    CHECK(vmgfx_vmbuf_listen(sock.c_str()) == 0);
    vmgfx_vmbuf_stop();
    unlink(pipe.c_str());
    rmdir(dir);
    fprintf(stderr, "ahb_gl_test %s：通过 %d，失败 %d\n", mode.c_str(), gPass, gFail);
    fflush(stdout);
    _exit(gFail ? 1 : 0);  // 渲染器没有正常退出的路（App 里也是跟着进程走）
}
