// 相机画面：裁剪、缩放、转方向、换颜色格式，一遍做完（见 camframe.h）。不依赖渲染器，test/cam_test.cpp 单独测它
#include "camframe.h"

#include <string.h>

#include <algorithm>
#include <cmath>
#include <vector>

namespace {

constexpr size_t kBlock = 128 * 1024;  // 一次送多少：和画面指令走同一条 socket，太大别人要等

// 一个平面按「目标的第几列、第几行」取源里的点：两个方向各一张偏移表，转 90 度只是两张表换个走法
struct Plane {
    const uint8_t* base;
    std::vector<ptrdiff_t> col, row;
    int x0, x1, y0, y1;     // 有画面的范围，外面留黑
    ptrdiff_t colStep, rowStep;  // 旁边那个点：缩小时取四个点平均，不然细线会断
    bool box;
    uint8_t blank;

    // 沿目标的一条边：n 个目标点落在长 len 的源边上，s = 一个目标点占几个源点
    static void axis(int n, int len, double s, bool flip, ptrdiff_t step, bool box, std::vector<ptrdiff_t>& at, int& from, int& to) {
        at.resize(n);
        from = n, to = 0;
        const double start = (len - n * s) / 2;
        for (int i = 0; i < n; i++) {
            double c = start + (i + 0.5) * s;
            if (c < 0 || c >= len) continue;
            if (flip) c = len - c;
            int k = std::clamp((int)std::floor(box ? c - 0.5 : c), 0, box ? std::max(0, len - 2) : len - 1);
            at[i] = k * step;
            from = std::min(from, i), to = i + 1;
        }
        if (from >= to) from = to = 0;
    }

    Plane(const uint8_t* p, int w, int h, ptrdiff_t stride, ptrdiff_t step, int rotate, bool fit, int dw, int dh, uint8_t blank)
        : base(p), blank(blank) {
        const bool turn = rotate == 90 || rotate == 270;
        const int rw = turn ? h : w, rh = turn ? w : h;  // 转好以后的大小
        const double sx = (double)rw / dw, sy = (double)rh / dh, s = fit ? std::max(sx, sy) : std::min(sx, sy);
        box = s >= 1.5 && w > 1 && h > 1;
        colStep = turn ? stride : step, rowStep = turn ? step : stride;
        axis(dw, rw, s, rotate == 90 || rotate == 180, colStep, box, col, x0, x1);
        axis(dh, rh, s, rotate == 180 || rotate == 270, rowStep, box, row, y0, y1);
    }

    void line(int y, uint8_t* o) const {
        if (y < y0 || y >= y1) {
            memset(o, blank, col.size());
            return;
        }
        const int n = (int)col.size();
        memset(o, blank, x0);
        memset(o + x1, blank, n - x1);
        const uint8_t* a = base + row[y];
        const ptrdiff_t* c = col.data();
        if (!box) {
            for (int x = x0; x < x1; x++) o[x] = a[c[x]];
            return;
        }
        const uint8_t *b = a + colStep, *d = a + rowStep, *e = d + colStep;
        for (int x = x0; x < x1; x++) o[x] = (uint8_t)((a[c[x]] + b[c[x]] + d[c[x]] + e[c[x]] + 2) >> 2);
    }
};

inline uint8_t clip(int v) { return (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v); }

// 一行；系数是 64 倍，中间结果放得进 16 位，编译器能一次算 8 个
void toRgba(const uint8_t* __restrict y, const uint8_t* __restrict u, const uint8_t* __restrict v, int w, uint8_t* __restrict o) {
    for (int x = 0; x < w; x++) {
        const int16_t l = (int16_t)(y[x] * 64 + 32), cb = (int16_t)(u[x] - 128), cr = (int16_t)(v[x] - 128);
        const int16_t r = (int16_t)(l + 90 * cr), g = (int16_t)(l - 22 * cb - 46 * cr), b = (int16_t)(l + 113 * cb);
        o[4 * x] = clip(r >> 6);
        o[4 * x + 1] = clip(g >> 6);
        o[4 * x + 2] = clip(b >> 6);
        o[4 * x + 3] = 255;
    }
}

}  // namespace

bool camConvert(const CamSource* src, int w, int h, bool rgba, const std::function<bool(const uint8_t*, size_t)>& out) {
    if (w <= 0 || h <= 0 || (w & 1) || (h & 1)) return false;
    static const uint8_t none = 0;
    const CamSource blank{&none, &none, &none, 1, 1, 0, 0, 0, 0, true};  // 黑的：下面的范围会改成空的
    const CamSource& s = src ? *src : blank;
    if (s.w <= 0 || s.h <= 0) return false;
    const int cw = std::max(1, s.w / 2), ch = std::max(1, s.h / 2);
    Plane y(s.y, s.w, s.h, s.yStride, 1, s.rotate, s.fit, w, h, 0);
    Plane u(s.u, cw, ch, s.uvStride, s.uvStep, s.rotate, s.fit, w / 2, h / 2, 128);
    Plane v(s.v, cw, ch, s.uvStride, s.uvStep, s.rotate, s.fit, w / 2, h / 2, 128);
    if (!src)
        for (Plane* p : {&y, &u, &v}) p->y0 = p->y1 = 0;

    std::vector<uint8_t> buf(kBlock + (size_t)w * 4);
    size_t n = 0;
    auto flush = [&](bool last) {
        if (n < kBlock && !(last && n)) return true;
        const bool ok = out(buf.data(), n);
        n = 0;
        return ok;
    };
    if (rgba) {
        std::vector<uint8_t> yl(w), uh(w / 2), vh(w / 2), ul(w), vl(w);
        for (int r = 0; r < h; r++) {
            y.line(r, yl.data());
            if (!(r & 1)) {
                u.line(r / 2, uh.data());
                v.line(r / 2, vh.data());
                for (int x = 0; x < w / 2; x++) ul[2 * x] = ul[2 * x + 1] = uh[x], vl[2 * x] = vl[2 * x + 1] = vh[x];
            }
            toRgba(yl.data(), ul.data(), vl.data(), w, buf.data() + n);
            n += (size_t)w * 4;
            if (!flush(false)) return false;
        }
        return flush(true);
    }
    for (const Plane* p : {&y, &u, &v})
        for (int r = 0; r < (int)p->row.size(); r++) {
            p->line(r, buf.data() + n);
            n += p->col.size();
            if (!flush(false)) return false;
        }
    return flush(true);
}
