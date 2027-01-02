// 视频硬件解码：和虚拟机内核说话的格式、逐条核对、码流里要看的几样、颜色换算。都是纯函数，不碰手机的接口（test/media_test.cpp）。
// 消息的定义和内核 goldfish_pipe.h 的 struct gfmedia_* 一致；参数页、返回区是安卓 14 底座里 c2.goldfish.* 组件定的。
// 这里收到的每一个数都是虚拟机写的，不能信。
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include <algorithm>
#include <vector>

namespace vmmedia {

enum Codec : uint32_t { kVp8 = 0, kVp9 = 1, kAvc = 2, kHevc = 3, kCodecs = 4 };
enum Op : uint32_t { kInit = 0, kDestroy = 1, kDecode = 2, kGetImage = 3, kFlush = 4, kReset = 5, kMeta = 6, kOps = 7 };
enum Kind : uint32_t { kHello = 1, kCall = 2, kBytes = 3, kCancel = 4, kClosed = 5, kReply = 6 };

struct Hello { uint32_t kind, version, codecs, zero; };
struct Call {
    uint32_t kind, file, codec, slot, op, size;
    uint64_t out;
    uint32_t room, zero;
    uint64_t p[32];
};
struct Bytes { uint32_t kind, at; };
struct Closed { uint32_t kind, file; };
struct Ret { uint64_t v[8]; };
struct Reply { uint32_t kind, zero; Ret ret; };
static_assert(sizeof(Hello) == 16 && sizeof(Call) == 296 && offsetof(Call, out) == 24 && offsetof(Call, p) == 40);
static_assert(sizeof(Bytes) == 8 && sizeof(Closed) == 8 && sizeof(Ret) == 64 && sizeof(Reply) == 72);

constexpr uint32_t kSlots = 32, kFiles = 8, kPerFile = 32;
constexpr uint32_t kMaxPacket = 16u << 20;     // 一包码流
constexpr uint64_t kMaxPending = 64ull << 20;  // 收到一半的，全部加起来
constexpr int kMaxSide = 4096;
constexpr int kVersionCpu = 100, kVersionGpu = 200;  // Init 带的：画面写回客户机内存 / 画进缓冲
constexpr uint32_t kI420 = 0x102;                    // VPX_IMG_FMT_I420

inline bool isVpx(uint32_t codec) { return codec <= kVp9; }
inline const char* codecName(uint32_t codec) {
    constexpr const char* n[] = {"vp8", "vp9", "avc", "hevc"};
    return codec < kCodecs ? n[codec] : "?";
}
inline const char* codecTitle(uint32_t codec) {
    constexpr const char* n[] = {"VP8", "VP9", "H.264", "HEVC"};
    return codec < kCodecs ? n[codec] : "?";
}

inline bool callOk(const Call& c) {
    return c.file && c.codec < kCodecs && c.slot < kSlots && c.op < kOps && c.size <= kMaxPacket && (c.op == kDecode ? c.size > 0 : c.size == 0);
}
// Init、Reset 带的宽高。VPX 的 Init 不带
inline bool sidesOk(uint64_t w, uint64_t h) { return w >= 2 && h >= 2 && w <= kMaxSide && h <= kMaxSide; }

// 「没有」：客户机看到 ping 失败会整个服务 abort，所以解不了也要回一份它认得的
inline Ret none(uint32_t codec, uint32_t op, uint32_t size) {
    Ret r{};
    if (isVpx(codec)) {
        if (op == kGetImage) r.v[0] = 1;
    } else {
        if (op == kDecode) r.v[0] = size;  // 一定要是整个长度：0 会让组件死循环
        if (op == kGetImage) r.v[0] = (uint32_t)-1;
    }
    return r;
}

// ---- 颜色。standard、range、transfer 是安卓 MediaFormat 的编号，0 = 不知道 ----
struct Color {
    int standard = 0, range = 0, transfer = 0;
    bool operator==(const Color&) const = default;
};
enum { kBt709 = 1, kBt601Pal = 2, kBt601Ntsc = 4, kBt2020 = 6, kFull = 1, kLimited = 2 };

// 组件用 C2Color 的编号说容器里写的颜色
inline Color fromC2(uint64_t primaries, uint64_t range, uint64_t transfer) {
    Color c;
    c.standard = primaries == 1 ? kBt709 : primaries == 3 ? kBt601Pal : primaries == 4 ? kBt601Ntsc : primaries == 6 ? kBt2020 : 0;
    c.range = range == 1 ? kFull : range == 2 ? kLimited : 0;
    c.transfer = transfer == 1 ? 1 : transfer == 2 || transfer == 3 ? 3 : transfer == 6 ? 6 : transfer == 7 ? 7 : 0;
    return c;
}
// 回给组件的是 ISO（VUI）编号：primaries、range（2 = 满幅）、transfer、matrix，填在返回区 +32、+40、+48、+56
inline void isoColor(const Color& c, Ret* r) {
    const uint32_t s = c.standard == kBt709 ? 1 : c.standard == kBt601Pal ? 5 : c.standard == kBt601Ntsc ? 6 : c.standard == kBt2020 ? 9 : 2;
    r->v[4] = s;
    r->v[5] = c.range == kFull ? 2 : 1;
    r->v[6] = c.transfer == 1 ? 8 : c.transfer == 3 ? 1 : c.transfer == 6 ? 16 : c.transfer == 7 ? 18 : 2;
    r->v[7] = s;
}

// 一张在内存里的 YUV 4:2:0
struct Planes {
    const uint8_t *y = nullptr, *u = nullptr, *v = nullptr;
    size_t yLen = 0, uLen = 0, vLen = 0;
    int yRow = 0, uvRow = 0, yStep = 1, uvStep = 1;
    int left = 0, top = 0, right = 0, bottom = 0;  // 裁剪框
};
inline bool planesOk(const Planes& p) {
    if (!p.y || !p.u || !p.v || p.left < 0 || p.top < 0 || p.right <= p.left || p.bottom <= p.top) return false;
    if (p.right > 8192 || p.bottom > 8192 || p.yStep < 1 || p.uvStep < 1 || p.yStep > 4 || p.uvStep > 4) return false;
    if (p.yRow < p.right * p.yStep - (p.yStep - 1) || p.uvRow < (p.right - 1) / 2 * p.uvStep + 1) return false;
    const size_t y = (size_t)p.yRow * (p.bottom - 1) + (size_t)(p.right - 1) * p.yStep + 1;
    const size_t uv = (size_t)p.uvRow * ((p.bottom - 1) / 2) + (size_t)((p.right - 1) / 2) * p.uvStep + 1;
    return p.yLen >= y && p.uLen >= uv && p.vLen >= uv;
}

// w×h 的 I420 怎么放：VPX 和 H.264/HEVC 的组件按各自的算法读，宽是单数时不一样
inline size_t i420Size(int w, int h) { return (size_t)w * h * 3 / 2; }

// 裁剪框里的画面放进 w×h（大小不同就近取样）。out 至少 i420Size 那么大
inline bool toI420(const Planes& p, uint32_t codec, int w, int h, uint8_t* out) {
    if (!planesOk(p) || !sidesOk(w, h)) return false;
    memset(out, 0, i420Size(w, h));
    const int cw = p.right - p.left, ch = p.bottom - p.top;
    std::vector<int> x(w);
    for (int i = 0; i < w; i++) x[i] = (p.left + (int)((int64_t)i * cw / w)) * p.yStep;
    for (int j = 0; j < h; j++) {
        const uint8_t* s = p.y + (size_t)(p.top + (int)((int64_t)j * ch / h)) * p.yRow;
        uint8_t* d = out + (size_t)j * w;
        if (cw == w && p.yStep == 1) memcpy(d, s + p.left, w);
        else for (int i = 0; i < w; i++) d[i] = s[x[i]];
    }
    const int hw = w / 2, hh = h / 2;
    for (int i = 0; i < hw; i++) x[i] = (p.left + (int)((int64_t)i * 2 * cw / w)) / 2 * p.uvStep;
    for (int k = 0; k < 2; k++) {
        const uint8_t* plane = k ? p.v : p.u;
        uint8_t* d = out + (k ? (isVpx(codec) ? (size_t)w * h + (size_t)w * h / 4 : (size_t)w * h * 5 / 4) : (size_t)w * h);
        for (int j = 0; j < hh; j++) {
            const uint8_t* s = plane + (size_t)((p.top + (int)((int64_t)j * 2 * ch / h)) / 2) * p.uvRow;
            uint8_t* r = d + (isVpx(codec) ? (size_t)j * hw : (size_t)j * w / 2);
            for (int i = 0; i < hw; i++) r[i] = s[x[i]];
        }
    }
    return true;
}

// YUV → RGB 的系数：R = k*(Y-y0) + rv*V，G = k*(Y-y0) + gu*U + gv*V，B = k*(Y-y0) + bu*U；U、V 先减 128
struct Matrix { double y0, k, rv, gu, gv, bu; };
inline Matrix matrixOf(const Color& c, int h) {
    // 没写的照安卓的老规矩猜：高清 709，标清 601；限幅
    const int s = c.standard ? c.standard : h >= 720 ? kBt709 : kBt601Ntsc;
    const double kr = s == kBt709 ? 0.2126 : s == kBt2020 ? 0.2627 : 0.299, kb = s == kBt709 ? 0.0722 : s == kBt2020 ? 0.0593 : 0.114, kg = 1 - kr - kb;
    const bool full = c.range == kFull;
    const double k = full ? 1 : 255.0 / 219, uv = full ? 255.0 / 255 : 255.0 / 224;
    return {full ? 0.0 : 16.0, k, 2 * (1 - kr) * uv, -2 * (1 - kb) * kb / kg * uv, -2 * (1 - kr) * kr / kg * uv, 2 * (1 - kb) * uv};
}

// 渲染器自己的着色器（yuv_converter.cpp）一律按 BT.601 限幅认。走它的时候先换成那一种，不然高清视频偏色
inline void toShaderYuv(uint8_t* i420, int w, int h, const Color& c) {
    const Matrix a = matrixOf(c, h), b = matrixOf({kBt601Ntsc, kLimited, 0}, h);
    if (a.y0 == b.y0 && a.rv == b.rv) return;
    constexpr double kr = 0.299, kb = 0.114, kg = 1 - kr - kb;
    // 灰色还是灰色，所以新的 U、V 只和老的 U、V 有关
    const double yy = a.k / b.k, yu = (kg * a.gu + kb * a.bu) / b.k, yv = (kr * a.rv + kg * a.gv) / b.k;
    const double luU = kg * a.gu + kb * a.bu, luV = kr * a.rv + kg * a.gv;  // 255 满幅下的亮度里 U、V 各占多少
    const double uu = (a.bu - luU) / b.bu, uv = -luV / b.bu, vu = -luU / b.rv, vv = (a.rv - luV) / b.rv;
    auto fix = [](double v) { return (int)(v * 65536 + (v < 0 ? -0.5 : 0.5)); };
    const int iyy = fix(yy), iyu = fix(yu), iyv = fix(yv), iuu = fix(uu), iuv = fix(uv), ivu = fix(vu), ivv = fix(vv);
    const int y0 = (int)a.y0;
    auto clamp = [](int v) { return (uint8_t)std::clamp(v, 0, 255); };
    uint8_t *up = i420 + (size_t)w * h, *vp = up + (size_t)(w / 2) * (h / 2);
    for (int j = 0; j < h; j++) {
        const int cj = std::min(j / 2, h / 2 - 1);
        const uint8_t *ur = up + (size_t)cj * (w / 2), *vr = vp + (size_t)cj * (w / 2);
        uint8_t* y = i420 + (size_t)j * w;
        for (int i = 0; i < w; i++) {
            const int ci = std::min(i / 2, w / 2 - 1), u = ur[ci] - 128, v = vr[ci] - 128;
            y[i] = clamp(16 + ((iyy * (y[i] - y0) + iyu * u + iyv * v + 32768) >> 16));
        }
    }
    for (size_t i = 0; i < (size_t)(w / 2) * (h / 2); i++) {
        const int u = up[i] - 128, v = vp[i] - 128;
        up[i] = clamp(128 + ((iuu * u + iuv * v + 32768) >> 16));
        vp[i] = clamp(128 + ((ivu * u + ivv * v + 32768) >> 16));
    }
}

// ---- 码流 ----
class Bits {
  public:
    // nal = 去掉防竞争字节（00 00 03）
    Bits(const uint8_t* p, size_t n, bool nal) : mP(p), mN(n), mNal(nal) {}
    uint32_t bit() {
        if (mBit == 0) {
            if (mNal && mZeros >= 2 && mAt < mN && mP[mAt] == 3) mAt++, mZeros = 0;
            if (mAt >= mN) return mBad = true, 0;
            mByte = mP[mAt++];
            mZeros = mByte ? 0 : mZeros + 1;
            mBit = 8;
        }
        return mByte >> --mBit & 1;
    }
    uint32_t get(int n) {
        uint32_t v = 0;
        while (n-- > 0) v = v << 1 | bit();
        return v;
    }
    void skip(int n) { while (n-- > 0 && !mBad) bit(); }
    uint32_t ue() {
        int z = 0;
        while (!mBad && !bit()) if (++z > 31) return mBad = true, 0;
        return mBad ? 0 : (1u << z) - 1 + get(z);
    }
    void se() { ue(); }
    bool bad() const { return mBad; }

  private:
    const uint8_t* mP;
    size_t mN, mAt = 0;
    bool mNal, mBad = false;
    int mZeros = 0, mBit = 0;
    uint8_t mByte = 0;
};

// 一包里有什么
struct Scan {
    bool picture = false;  // 有要显示的画面
    bool key = false;      // 从它开始解得出来
    bool params = false;   // 有参数集
    int reorder = -1;      // H.264/HEVC 要倒几帧；-1 = 这一包没说
    int w = 0, h = 0;      // VPX 的关键帧
    bool deep = false;     // VP9 的 10、12 位
};

// H.264 SPS 里的 max_num_reorder_frames；没写、读不出来是 0
inline int avcReorder(const uint8_t* p, size_t n) {
    Bits b(p, n, true);
    b.skip(8);
    const uint32_t profile = b.get(8);
    b.skip(16);
    b.ue();
    uint32_t chroma = 1;
    for (uint32_t high : {100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135})
        if (profile == high) {
            chroma = b.ue();
            if (chroma == 3) b.skip(1);
            b.ue(), b.ue(), b.skip(1);
            if (b.bit())
                for (int i = 0; i < (chroma == 3 ? 12 : 8) && !b.bad(); i++)
                    if (b.bit()) {
                        int last = 8, next = 8;
                        for (int j = 0; j < (i < 6 ? 16 : 64) && !b.bad(); j++) {
                            if (next) {
                                const uint32_t k = b.ue();
                                next = (last + (k & 1 ? (int)(k / 2 + 1) : -(int)(k / 2)) + 256) & 255;
                            }
                            last = next ? next : last;
                        }
                    }
            break;
        }
    b.ue();
    const uint32_t poc = b.ue();
    if (poc == 0) b.ue();
    else if (poc == 1) {
        b.skip(1), b.se(), b.se();
        const uint32_t k = b.ue();
        if (k > 255) return 0;
        for (uint32_t i = 0; i < k && !b.bad(); i++) b.se();
    } else if (poc == 2) return 0;  // 次序就是解的次序
    b.ue(), b.skip(1), b.ue(), b.ue();
    if (!b.bit()) b.skip(1);
    b.skip(1);
    if (b.bit()) b.ue(), b.ue(), b.ue(), b.ue();
    if (b.bad() || !b.bit()) return 0;
    if (b.bit() && b.get(8) == 255) b.skip(32);
    if (b.bit()) b.skip(1);
    if (b.bit()) {
        b.skip(4);
        if (b.bit()) b.skip(24);
    }
    if (b.bit()) b.ue(), b.ue();
    if (b.bit()) b.skip(65);
    bool hrd = false;
    for (int i = 0; i < 2; i++)
        if (b.bit()) {
            hrd = true;
            const uint32_t k = b.ue();
            if (k > 31) return 0;
            b.skip(8);
            for (uint32_t j = 0; j <= k && !b.bad(); j++) b.ue(), b.ue(), b.skip(1);
            b.skip(20);
        }
    if (hrd) b.skip(1);
    b.skip(1);
    if (!b.bit()) return 0;
    b.skip(1), b.ue(), b.ue(), b.ue(), b.ue();
    const uint32_t r = b.ue();
    return b.bad() || r > 16 ? 0 : (int)r;
}

// HEVC SPS 里最大一层的 sps_max_num_reorder_pics
inline int hevcReorder(const uint8_t* p, size_t n) {
    Bits b(p, n, true);
    b.skip(16 + 4);
    const int layers = b.get(3);
    b.skip(1 + 96);
    bool profile[8] = {}, level[8] = {};
    for (int i = 0; i < layers; i++) profile[i] = b.bit(), level[i] = b.bit();
    if (layers > 0) b.skip(2 * (8 - layers));
    for (int i = 0; i < layers; i++) b.skip((profile[i] ? 88 : 0) + (level[i] ? 8 : 0));
    b.ue();
    if (b.ue() == 3) b.skip(1);
    b.ue(), b.ue();
    if (b.bit()) b.ue(), b.ue(), b.ue(), b.ue();
    b.ue(), b.ue(), b.ue();
    uint32_t r = 0;
    for (int i = b.bit() ? 0 : layers; i <= layers && !b.bad(); i++) b.ue(), r = b.ue(), b.ue();
    return b.bad() || r > 16 ? 0 : (int)r;
}

// 参数集另外拿出来存（连着起始码）：跳进度以后客户机不一定重发
inline Scan scanNals(uint32_t codec, const uint8_t* p, size_t n, std::vector<std::pair<int, std::vector<uint8_t>>>* params) {
    Scan s;
    size_t at = n;  // 现在这个 NAL 从哪开始（起始码后面）
    auto done = [&](size_t end) {
        if (at >= end) return;
        const uint8_t* q = p + at;
        const size_t k = end - at;
        const int type = codec == kAvc ? q[0] & 31 : q[0] >> 1 & 63;
        bool param;
        if (codec == kAvc) {
            s.picture |= type == 1 || type == 2 || type == 5;
            s.key |= type == 5;
            param = type == 7 || type == 8;
            if (type == 7) s.reorder = avcReorder(q, k);
        } else {
            s.picture |= type < 32;
            s.key |= type >= 16 && type <= 23;
            param = type >= 32 && type <= 34;
            if (type == 33) s.reorder = hevcReorder(q, k);
        }
        s.params |= param;
        if (param && params && k <= 65536) {
            std::vector<uint8_t> v = {0, 0, 0, 1};
            v.insert(v.end(), q, q + k);
            params->push_back({type, std::move(v)});
        }
    };
    for (size_t i = 0; i + 3 <= n;) {
        if (p[i + 2] > 1) i += 3;
        else if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1) {
            done(i > at && p[i - 1] == 0 ? i - 1 : i);
            at = i + 3;
            i += 3;
        } else i++;
    }
    done(n);
    // 不从 IDR 开始的流（开放 GOP）在能接着解的地方重发参数集
    if (codec == kAvc && s.picture && s.params) s.key = true;
    return s;
}

struct Vp9Frame { bool ok = false, shown = false, key = false, deep = false; int w = 0, h = 0; };
inline Vp9Frame vp9Frame(const uint8_t* p, size_t n) {
    Vp9Frame f;
    Bits b(p, n, false);
    if (b.get(2) != 2) return f;
    int profile = b.bit();
    profile |= b.bit() << 1;
    if (profile == 3) b.skip(1);
    if (b.bit()) {  // show_existing_frame
        f.ok = !b.bad(), f.shown = true;
        return f;
    }
    f.key = !b.bit();
    f.shown = b.bit();
    b.skip(1);
    f.deep = profile >= 2;
    if (f.key) {
        if (b.get(24) != 0x498342) return Vp9Frame();
        if (profile >= 2) b.skip(1);
        if (b.get(3) != 7) {
            b.skip(1);
            if (profile & 1) b.skip(3);
        } else if (profile & 1) b.skip(1);
        f.w = (int)b.get(16) + 1, f.h = (int)b.get(16) + 1;
    }
    f.ok = !b.bad();
    return f;
}

// 一包可以是几帧合在一起（超帧）：末尾有一张大小表
inline Scan scanVp9(const uint8_t* p, size_t n) {
    Scan s;
    bool odd = n == 0;
    auto one = [&](const uint8_t* q, size_t k) {
        const Vp9Frame f = vp9Frame(q, k);
        if (!f.ok) return void(odd = true);
        s.picture |= f.shown;
        s.deep |= f.deep;
        if (f.key) s.key = true, s.w = f.w, s.h = f.h;
    };
    const uint8_t mark = n ? p[n - 1] : 0;
    const size_t frames = (mark & 7) + 1, mag = (mark >> 3 & 3) + 1, index = 2 + mag * frames;
    if ((mark & 0xe0) == 0xc0 && n >= index && p[n - index] == mark) {
        size_t at = 0;
        const uint8_t* q = p + n - index + 1;
        for (size_t i = 0; i < frames; i++) {
            size_t k = 0;
            for (size_t j = 0; j < mag; j++) k |= (size_t)*q++ << (8 * j);
            if (k > n - index - at) {
                odd = true;
                break;
            }
            if (k) one(p + at, k);
            at += k;
        }
    } else if (n) {
        one(p, n);
    }
    if (odd) s.picture = true;  // 看不懂的当成要显示：最多白等一下
    if (!sidesOk(s.w, s.h)) s.w = s.h = 0;
    return s;
}

inline Scan scanVp8(const uint8_t* p, size_t n) {
    Scan s;
    if (n < 3) return s.picture = true, s;
    s.key = !(p[0] & 1);
    s.picture = p[0] & 0x10;
    if (s.key && n >= 10 && p[3] == 0x9d && p[4] == 1 && p[5] == 0x2a) s.w = (p[6] | p[7] << 8) & 0x3fff, s.h = (p[8] | p[9] << 8) & 0x3fff;
    if (!sidesOk(s.w, s.h)) s.w = s.h = 0;
    return s;
}

}  // namespace vmmedia
