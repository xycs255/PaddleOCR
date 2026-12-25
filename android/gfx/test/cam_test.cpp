// 相机画面的转换（camframe.cpp）：方向、裁剪、留黑、颜色、步长、不越界；最后量一下一帧要多久。由 check-gfx.sh 运行
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <chrono>
#include <memory>
#include <string>
#include <vector>

#include "../camframe.h"

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

// 四个角各一种颜色的图：左上红、右上绿、左下蓝、右下白。每个平面单独分配、长度刚刚好，读多一个字节 ASan 就会报
struct Image {
    std::unique_ptr<uint8_t[]> y, u, v;
    CamSource s{};
    Image(int w, int h, int pad, int step, int rotate, bool fit) {
        const int ys = w + pad, cw = w / 2, ch = h / 2, us = cw * step + pad;
        const size_t uv = (size_t)us * (ch - 1) + (size_t)(cw - 1) * step + 1;
        y.reset(new uint8_t[(size_t)ys * (h - 1) + w]);
        u.reset(new uint8_t[uv]), v.reset(new uint8_t[uv]);
        const uint8_t c[4][3] = {{76, 85, 255}, {150, 44, 21}, {29, 255, 107}, {255, 128, 128}};
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++) y[(size_t)j * ys + i] = c[(j >= h / 2) * 2 + (i >= w / 2)][0];
        for (int j = 0; j < ch; j++)
            for (int i = 0; i < cw; i++) {
                const uint8_t* p = c[(j >= ch / 2) * 2 + (i >= cw / 2)];
                u[(size_t)j * us + i * step] = p[1], v[(size_t)j * us + i * step] = p[2];
            }
        s = {y.get(), u.get(), v.get(), w, h, ys, us, step, rotate, fit};
    }
};

static std::vector<uint8_t> run(const CamSource* s, int w, int h, bool rgba) {
    std::vector<uint8_t> all;
    size_t big = 0;
    CHECK(camConvert(s, w, h, rgba, [&](const uint8_t* p, size_t n) {
        all.insert(all.end(), p, p + n);
        big = std::max(big, n);
        return true;
    }));
    CHECK(all.size() == (rgba ? (size_t)w * h * 4 : (size_t)w * h * 3 / 2) && big <= 160 * 1024);
    return all;
}
static char name(const uint8_t* p) {
    const int r = p[0] > 128, g = p[1] > 128, b = p[2] > 128;
    return p[3] != 255 ? '?' : ".RGYBMCW"[r + 2 * g + 4 * b];
}
// 四个角（往里一点）和正中上下左右边上的颜色
static std::string corners(const std::vector<uint8_t>& p, int w, int h) {
    auto at = [&](int x, int y) { return name(&p[((size_t)y * w + x) * 4]); };
    return {at(w / 4, h / 4), at(w * 3 / 4, h / 4), at(w / 4, h * 3 / 4), at(w * 3 / 4, h * 3 / 4)};
}

int main(int argc, char**) {
    // 方向：原图 RG/BW，顺时针转 90 度是 BR/WG
    const char* want[4] = {"RGBW", "BRWG", "WBGR", "GWRB"};
    for (int r = 0; r < 4; r++)
        for (int step = 1; step <= 2; step++)
            for (int pad : {0, 7})
                for (auto d : {std::pair{640, 480}, {176, 144}, {1920, 1080}, {480, 640}}) {
                    Image im(640, 480, pad, step, r * 90, false);
                    CHECK(corners(run(&im.s, d.first, d.second, true), d.first, d.second) == want[r]);
                    im.s.fit = true;
                    const auto p = run(&im.s, d.first, d.second, true);
                    // 整张看得见时边上可能是黑的，紧挨着中心的四个点还是那四种颜色
                    const int cx = d.first / 2, cy = d.second / 2;
                    auto at = [&](int x, int y) { return name(&p[((size_t)y * d.first + x) * 4]); };
                    CHECK((std::string{at(cx - 9, cy - 9), at(cx + 9, cy - 9), at(cx - 9, cy + 9), at(cx + 9, cy + 9)}) == want[r]);
                }
    {
        // 正好一样大：I420 要逐字节一样
        Image im(64, 48, 0, 1, 0, false);
        const auto p = run(&im.s, 64, 48, false);
        CHECK(!memcmp(p.data(), im.y.get(), 64 * 48) && !memcmp(&p[64 * 48], im.u.get(), 32 * 24) && !memcmp(&p[64 * 48 * 5 / 4], im.v.get(), 32 * 24));
        const auto q = run(&im.s, 64, 48, true);
        CHECK(q[0] >= 250 && q[1] <= 5 && q[2] <= 5 && q[63 * 4] <= 5 && q[63 * 4 + 1] >= 250);
    }
    {
        // 留黑：横的图放进竖的画面，上下是黑的，左右到边
        Image im(640, 480, 0, 2, 0, true);
        const auto p = run(&im.s, 480, 640, true);
        CHECK(name(&p[240 * 4]) == '.' && name(&p[(639 * 480 + 10) * 4]) == '.' && name(&p[(300 * 480) * 4]) == 'R' && name(&p[(300 * 480 + 479) * 4]) == 'G');
        // 裁掉的是两边：正方形的画面里仍然四种颜色各占四分之一
        im.s.fit = false;
        CHECK(corners(run(&im.s, 300, 300, true), 300, 300) == "RGBW");
    }
    {
        const auto p = run(nullptr, 640, 480, true);
        bool black = true;
        for (size_t i = 0; i < p.size(); i += 4) black &= p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 0 && p[i + 3] == 255;
        CHECK(black);
        const auto q = run(nullptr, 640, 480, false);
        CHECK(q[0] == 0 && q[640 * 480 - 1] == 0 && q[640 * 480] == 128 && q.back() == 128);
    }
    // 很小、很扁的图，每种方向和大小：只看不越界
    for (int r = 0; r < 360; r += 90)
        for (int w : {2, 4, 30, 2000})
            for (int h : {2, 6, 50})
                for (int fit = 0; fit < 2; fit++) {
                    Image im(w, h, 3, 1 + (w & 4) / 4, r, fit);
                    run(&im.s, 320, 240, w & 2), run(&im.s, 16, 200, h & 2);
                }
    int n = 0;
    Image im(640, 480, 0, 2, 0, false);
    CHECK(!camConvert(&im.s, 640, 480, true, [&](const uint8_t*, size_t) { return ++n < 3; }) && n == 3);  // 送不出去就停
    CHECK(!camConvert(&im.s, 641, 480, true, [&](const uint8_t*, size_t) { return true; }));

    if (argc > 1)
        for (auto d : {std::pair{640, 480}, {1280, 720}, {1920, 1080}})
            for (int rgba = 0; rgba < 2; rgba++) {
                Image src(1280, 960, 0, 2, 90, false);
                size_t sum = 0;
                const auto t = std::chrono::steady_clock::now();
                for (int i = 0; i < 60; i++) camConvert(&src.s, d.first, d.second, rgba, [&](const uint8_t* p, size_t n) { return sum += n + p[0], true; });
                printf("%dx%d %s：一帧 %.2f 毫秒\n", d.first, d.second, rgba ? "RGBA" : "YUV",
                       std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count() / 60);
            }
    fprintf(stderr, "cam_test：%d 项通过，%d 项失败\n", gPass, gFail);
    return gFail ? 1 : 0;
}
