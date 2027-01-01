// 解好的画面画进客户机的缓冲（mediapaint.cpp）：裁剪框、朝向、行宽、补齐的列、绿边、不透明、黑的。用假的 AHB（fake_ahb.cpp）和真的 Mesa。
// 源是 RGBA 的：YUV 变 RGB 是手机驱动做的，这里证明不了。
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <functional>

#include "../mediaphone.h"
#include "ahb_storage.h"

using namespace vmmedia;
using gfxstream::host::gl::AhbStorage;

static int gBad = 0;
#define CHECK(x, ...) do { if (!(x)) { printf("失败 %d 行：%s ", __LINE__, #x); printf(" " __VA_ARGS__); printf("\n"); gBad++; } } while (0)

struct Px { uint8_t r, g, b, a; };
static std::shared_ptr<AhbStorage> make(int w, int h, std::function<Px(int, int)> f) {
    const char* why = "";
    auto s = AhbStorage::allocate(w, h, AhbStorage::kRgba8888, &why);
    if (!s) printf("失败 分配不出来：%s\n", why), exit(1);
    void* p;
    s->lock(true, &p);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            const Px v = f(x, y);
            memcpy((uint8_t*)p + y * s->strideBytes() + x * 4, &v, 4);
        }
    s->unlock();
    return s;
}
static std::vector<Px> read(AhbStorage& s) {
    std::vector<Px> o(s.width() * s.height());
    void* p;
    s.lock(false, &p);
    for (uint32_t y = 0; y < s.height(); y++) memcpy(&o[y * s.width()], (uint8_t*)p + y * s.strideBytes(), s.width() * 4);
    s.unlock();
    return o;
}
static bool near(Px a, Px b, int d) { return abs(a.r - b.r) <= d && abs(a.g - b.g) <= d && abs(a.b - b.b) <= d && a.a == 255; }

int main() {
    std::string why;
    const bool broken = getenv("FAKE_AHB_FAIL");
    // 渲染器总是先起来的，那时 EGL 已经初始化过；这里由画布来
    auto c = openCanvas(&why);
    if (!c) return printf("失败 画布：%s\n", why.c_str()), 1;
    auto pattern = [](int x, int y) { return Px{(uint8_t)(x * 2 + 20), 0, (uint8_t)(y * 3 + 30), 0}; };
    auto source = [&](int bw, int bh, int left, int top, int w, int h) {
        return make(bw, bh, [=](int x, int y) { return x >= left && y >= top && x < left + w && y < top + h ? pattern(x - left, y - top) : Px{0, 255, 0, 255}; });
    };
    auto draw = [&](AhbStorage& s, int left, int top, int w, int h, std::shared_ptr<AhbStorage> dst, int dw, int dh) {
        AhbPic p;
        p.buffer = s.buffer(), p.bw = s.width(), p.bh = s.height(), p.left = left, p.top = top, p.w = w, p.h = h;
        AhbTarget t(dst);
        CHECK(!dst->guestShared());
        auto f = c->draw(&p, &t, dw, dh);
        return f && f->wait(1000);
    };
    auto junk = [](int, int) { return Px{9, 200, 9, 9}; };
    if (broken) {
        auto s = source(64, 48, 0, 0, 64, 48);
        CHECK(!draw(*s, 0, 0, 64, 48, make(64, 48, junk), 64, 48));
        printf("%s 画不成的时候说画不成\n", gBad ? "坏" : "好");
        return gBad != 0;
    }
    struct { int bw, bh, left, top, w, h, tw, th, dw, dh; } all[] = {
        {64, 48, 0, 0, 64, 48, 64, 48, 64, 48},      // 正好
        {96, 80, 0, 0, 64, 48, 64, 48, 64, 48},      // 右边、下边补齐过
        {96, 80, 16, 8, 64, 48, 64, 48, 64, 48},     // 四边都有
        {96, 80, 0, 0, 63, 47, 64, 48, 63, 47},      // 单数
        {96, 80, 16, 8, 64, 48, 40, 30, 40, 30},     // 缩小
        {96, 80, 16, 8, 64, 48, 100, 90, 100, 90},   // 放大
        {64, 48, 0, 0, 64, 48, 80, 64, 64, 48},      // 缓冲比画面大
    };
    for (auto& t : all) {
        auto s = source(t.bw, t.bh, t.left, t.top, t.w, t.h);
        auto dst = make(t.tw, t.th, junk);
        CHECK(draw(*s, t.left, t.top, t.w, t.h, dst, t.dw, t.dh));
        CHECK(dst->guestShared());
        const auto out = read(*dst);
        int bad = 0, green = 0;
        const bool same = t.dw == t.w && t.dh == t.h;
        for (int y = 0; y < t.th; y++)
            for (int x = 0; x < t.tw; x++) {
                const Px v = out[y * t.tw + x];
                green += v.g > 2 || v.a != 255;
                const float sx = (std::min(x, t.dw - 1) + .5f) * t.w / t.dw, sy = (std::min(y, t.dh - 1) + .5f) * t.h / t.dh;
                const Px want = pattern((int)sx, (int)sy);
                // 裁剪的边往里收了半点，所以边上可以差一格
                const bool edge = x < 2 || y < 2 || x >= t.dw - 2 || y >= t.dh - 2;
                bad += !near(v, want, same ? edge ? 3 : 1 : 4);
            }
        CHECK(!bad && !green, "%dx%d 里的 %d,%d %dx%d → %dx%d：%d 点不对，%d 点有绿的", t.bw, t.bh, t.left, t.top, t.w, t.h, t.tw, t.th, bad, green);
    }
    {
        auto dst = make(64, 48, junk);
        AhbTarget t(dst);
        auto f = c->draw(nullptr, &t, 64, 48);
        CHECK(f && f->wait(1000));
        int bad = 0;
        for (Px v : read(*dst)) bad += !near(v, {0, 0, 0, 255}, 0);
        CHECK(!bad);
    }
    {
        auto s = source(64, 48, 0, 0, 64, 48);
        for (auto [l, t, w, h] : {std::array{1, 0, 64, 48}, std::array{0, 0, 0, 48}, std::array{-1, 0, 64, 48}, std::array{0, 1, 64, 48}}) CHECK(!draw(*s, l, t, w, h, make(64, 48, junk), 64, 48));
    }
    c.reset();
    c = openCanvas(&why);  // 拆了还能再建
    CHECK(c && draw(*source(64, 48, 0, 0, 64, 48), 0, 0, 64, 48, make(64, 48, junk), 64, 48));
    c.reset();
    printf("%s 画进客户机的缓冲\n", gBad ? "坏" : "好");
    return gBad != 0;
}
