// 滑动时逐帧记录、松手后算账（docs/refresh-rate.md §7）。只有算术和固定大小的环，不碰线程、文件和系统接口。
//
// 记：手指按着和松手后 1 秒里，每一帧经过各段的时刻（都是 CLOCK_MONOTONIC 纳秒）：
//   flush   客户机的应用交了一帧（rcFlushWindowColorBuffer 一类的指令到了）。应用不走这条路（GPU 直通、Vulkan）就没有
//   arrive  客户机的合成指令到了
//   start   渲染线程轮到它
//   swap    CPU 这边画完，开始交给手机的窗口。start 到这里停下来等过的另外记：buffer 等手机还一块空的，card 等显卡
//   handed  交出去了（eglSwapBuffers / ASurfaceTransaction_apply 返回）
//   gpu     手机的 GPU 画完；latch 手机的合成器取走；present 真的上了屏。这三个要手机肯说
// 渲染线程上只写环里的一格，不分配内存、不写文件、不打日志。drain() 在别的线程上叫，算账、排序都在那边。
#pragma once

#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include <algorithm>
#include <atomic>
#include <iterator>
#include <mutex>
#include <string>
#include <vector>

namespace vmgfx {

struct SlideFrame {
    // flush 是上一次合成以后应用头一次交帧；flushLast 是最后一次，flushes 是一共几次
    int64_t flush = 0, flushLast = 0, arrive = 0, start = 0, swap = 0, handed = 0, gpu = 0, latch = 0, present = 0;  // 0 = 不知道
    int64_t buffer = 0, card = 0;  // 花的时间，不是时刻
    uint32_t hash = 0;  // 合成了些什么；和上一帧一样 = 画面没变
    int flushes = 0;
    int8_t state = 0;   // 1 = 上屏了，-1 = 手机说没有显示它，0 = 不知道
};

struct Slide {
    int64_t down = 0, first = 0, up = 0, end = 0;  // 按下、第一次动、抬起、记到什么时候（抬起后 1 秒，或者又按下了）
    int64_t quiet = 0;                             // 按下以前画面静了多久
    int far = 0;                                   // 离按下的地方最远走了多少（0..32767）
    int phone0 = 0, phone1 = 0, guest = 0, timer = 0;  // 手机屏幕开始时、最近一次说的（毫赫），客户机、渲染器定时器（赫）；0 = 不知道
    // 跟着手机的 vsync 没有；客户机的 vsync 挪了多少、最慢那一成的帧离期限还有多久（vsyncpace.h，微秒）。余量 -1 = 没量到
    bool locked = false;
    int phase = 0, margin = -1;
    int target = 0, bias = 0;  // 那时要留多少余量；手机真正收帧比问来的期限晚多少（微秒）
};

// 迟到的一帧怪哪一段
enum SlideWhy { kApp, kCompose, kGuest, kQueue, kDraw, kGpu, kWindow, kPhone, kDrop, kBeat, kWhys };
inline const char* slideWhy(int w) {
    static const char* const n[kWhys] = {"app", "comp", "guest", "queue", "draw", "gpu", "window", "phone", "drop", "beat"};
    return n[w];
}

struct SlideReport {
    int64_t ms = 0, hold = 0;  // 从第一次动到结束、其中手指按着的（毫秒）
    bool real = false;         // 真的按上屏的时刻算的；假 = 手机不说，按交给手机的时刻算
    int want = 0, got = 0, miss = 0, drop = 0, same = 0, crowd = 0, late = 0;
    int idle = 0, pause = 0, unknown = 0, cut = 0;
    // 另一种数法：两次上屏之间有不知道上没上屏的，不是整段扔掉，而是按隔了几个周期算。不知道的最多顶掉这么多次，还空着的才算少了；
    // 周期里放不下的，一定是没上屏就被盖住了（cover）
    int want2 = 0, miss2 = 0, cover = 0;
    // 说不清的（rest）：松手以后空了 80 毫秒以上，整段里应用只在最后一拍才交了一帧。多半是滑完停下了，也可能是应用卡住了，两种长得一样。
    // 照样算在 want、miss 里；want3、miss3 是去掉它们的。看不到应用交帧时没有这一项
    int rests = 0, rested = 0;        // 几处，一共少了几次
    int skip = 0;                     // 应用早就交了新的一帧，客户机的合成服务却整整一拍以上没合成，几次（疑似它在等显卡）。-1 = 看不到应用交帧
    bool lates = false;               // 下面两个有没有：画完比「赶上上一帧以后那一次刷新」的期限晚多少毫秒，负的是提前
    double late50 = 0, late90 = 0;
    int64_t pauseMax = 0;             // 毫秒
    double p50 = 0, p90 = 0, p99 = 0, max = 0;  // 毫秒
    int why[kWhys] = {};
    double firstMs = -1;    // 手指第一次动 → 画面第一次变；-1 = 说不清
    double comeMs = 0;      // 客户机合成到达的间隔，中位数
    // 渲染器画一帧（start 到 swap）的三份：等空缓冲、CPU 发命令、等显卡。所有变了的帧，中位数和九成（毫秒）
    struct Part {
        double p50 = 0, p90 = 0;
    } part[3];
    bool flushes = false, gpu = false;  // 看得到应用交帧、手机说得出 GPU 什么时候画完
    struct Bad {
        int64_t at;  // 离第一次动多少毫秒
        double gap, come, queue, draw, window, gpu, phone;  // 毫秒；-1 = 拿不到
        int why;
        // 空档里应用交帧：头一次离这次合成多久（没有是 -1）、上一次合成以前的最后一次早了多久（没有、早过一拍是 -1）、空档里几次
        double fresh, before;
        int flushes;
    } bad[8];
    int bads = 0;
};

inline SlideReport analyzeSlide(const Slide& s, const std::vector<SlideFrame>& all, const std::vector<int64_t>& moves) {
    SlideReport r;
    auto ms = [](int64_t v) { return v / 1e6; };
    auto median = [](std::vector<int64_t> v, size_t div = 2) -> int64_t {
        if (v.empty()) return 0;
        std::nth_element(v.begin(), v.begin() + v.size() / div, v.end());
        return v[v.size() / div];
    };
    // 一帧该多久：客户机和手机里慢的那个
    const int phone = std::max(s.phone0, s.phone1);
    int64_t P = s.guest ? 1000000000ll / s.guest : 0;
    if (phone) P = std::max<int64_t>(P, 1000000000000ll / phone);
    if (!P) P = 16666667;
    const int64_t tol = std::min<int64_t>(500000, P / 16);
    const int64_t kMs = 1000000;

    struct One {
        size_t at;  // in 的下标
        SlideFrame f;
        bool sameBefore;  // 上一次画面变了以后，客户机还合成过，内容没变
    };
    std::vector<One> v;
    std::vector<SlideFrame> in;    // 手指动了以后的每一次合成，没变的、没上屏的都在
    std::vector<bool> fresh;       // 内容变了
    uint32_t hash = 0;
    bool any = false, same = false;
    int64_t beforeMove = 0;
    std::vector<int64_t> come, lag;
    int64_t lastArrive = 0;
    for (const SlideFrame& f : all) {
        if (f.start < s.down || f.start > s.end) continue;
        const bool moving = f.start >= s.first;
        const bool changed = !any || f.hash != hash;
        any = true, hash = f.hash;
        if (!moving) {
            if (changed && f.start > beforeMove) beforeMove = f.start;
            continue;
        }
        if (f.arrive && lastArrive) come.push_back(f.arrive - lastArrive);
        if (f.arrive) lastArrive = f.arrive;
        in.push_back(f), fresh.push_back(changed);
        if (!changed) {
            r.same++, same = true;
            continue;
        }
        if (!f.handed) continue;  // 没有窗口：没往手机送
        if (f.flush && f.arrive) lag.push_back(f.arrive - f.flush);
        v.push_back({in.size() - 1, f, same});
        same = false;
    }
    r.comeMs = ms(median(come));
    std::vector<int64_t> part[3];
    for (const One& o : v) {
        const int64_t draw = o.f.swap - o.f.start, buffer = std::min(o.f.buffer, draw), card = std::min(o.f.card, draw - buffer);
        part[0].push_back(buffer), part[1].push_back(draw - buffer - card), part[2].push_back(card);
    }
    for (int i = 0; i < 3 && !v.empty(); i++) {
        std::sort(part[i].begin(), part[i].end());
        r.part[i] = {ms(part[i][(v.size() + 1) / 2 - 1]), ms(part[i][(v.size() * 9 + 9) / 10 - 1])};
    }
    int shown = 0, drops = 0, gpus = 0;
    for (const One& o : v) shown += o.f.state > 0, drops += o.f.state < 0, gpus += o.f.gpu != 0;
    // 最后几帧手机还没来得及说：不算
    if (shown >= 3)
        while (!v.empty() && !v.back().f.state) v.pop_back();
    r.real = shown >= 3 && (shown + drops) * 5 >= (int)v.size() * 4;
    r.gpu = gpus * 2 >= (int)v.size() && gpus;
    r.flushes = lag.size() * 2 >= v.size() && !lag.empty();
    r.ms = 0;
    r.hold = ((s.up ? s.up : s.end) - s.first) / kMs;

    // 上了屏的，按上屏的时刻排；两帧同一个时刻上屏 = 前一帧被后一帧盖掉了
    auto at = [&](const One& o) { return r.real ? o.f.present : o.f.handed; };
    auto ready = [&](const One& o) { return r.real ? std::max(o.f.handed, o.f.gpu) : o.f.handed; };
    std::vector<int> on;   // v 的下标
    std::vector<int> dropAt, unknownAt;
    for (int i = 0; i < (int)v.size(); i++) {
        if (r.real && v[i].f.state < 0) dropAt.push_back(i);
        else if (r.real && !v[i].f.state) unknownAt.push_back(i);
        else {
            if (!on.empty() && r.real && at(v[i]) - at(v[on.back()]) < kMs) dropAt.push_back(on.back()), on.pop_back();
            on.push_back(i);
        }
    }
    std::sort(dropAt.begin(), dropAt.end());
    r.drop = (int)dropAt.size(), r.unknown = (int)unknownAt.size(), r.got = (int)on.size();
    if (on.empty()) return r;
    r.ms = (at(v[on.back()]) - s.first) / kMs;

    // 每一段平时要多久
    std::vector<int64_t> q, d, w, g, l;
    for (int i : on) {
        const SlideFrame& f = v[i].f;
        if (f.arrive) q.push_back(f.start - f.arrive);
        d.push_back(f.swap - f.start);
        w.push_back(f.handed - f.swap);
        if (f.gpu) g.push_back(std::max<int64_t>(0, f.gpu - f.handed));
        if (r.real) l.push_back(f.present - ready(v[i]));
    }
    const int64_t mq = median(q), md = median(d), mw = median(w), mg = r.real ? median(g) : 0, mlag = median(lag);
    const int64_t L = r.real ? median(l, 10) : 0;  // 手机最快多久能把画好的一帧送上屏
    auto between = [&](const std::vector<int>& x, int a, int b) {
        auto it = std::upper_bound(x.begin(), x.end(), a);
        return it != x.end() && *it < b ? *it : -1;
    };

    if (!(s.quiet < 100 * kMs || (beforeMove && s.first - beforeMove < 100 * kMs))) r.firstMs = ms(at(v[on[0]]) - s.first);

    // 应用交了帧、过这么久合成的指令才到，还算平常
    const int64_t kUsual = std::max(P, mlag + P / 2), kRest = 80 * kMs;
    if (!r.flushes) r.skip = -1;
    for (size_t i = 1; i < in.size() && r.flushes; i++) {
        const SlideFrame &a = in[i - 1], &b = in[i];
        if (!a.arrive || !b.arrive || (b.arrive - a.arrive) * 2 < P * 3) continue;
        // 比平常晚了将近一拍以上；或者空档里没交、画面却变了：用的是上一次合成以前就交了的。
        // 太长的空档说不准，不算；可那以前交过两次以上，就是有一帧没画出来，空多长都算
        if (b.flush ? b.arrive - b.flush >= mlag + P * 3 / 4 : fresh[i] && (a.flushes >= 2 || b.arrive - a.arrive < kRest) && a.flushLast && a.arrive - a.flushLast <= P) r.skip++;
    }

    std::vector<int64_t> gaps, behind;
    int64_t total = 0;  // 该一直动着的时间，分成 runs 段
    int runs = 1;
    std::vector<SlideReport::Bad> bad;
    const int64_t still = std::max<int64_t>(3 * P, 50 * kMs);
    for (size_t k = 1; k < on.size(); k++) {
        const One &a = v[on[k - 1]], &b = v[on[k]];
        const int64_t ta = at(a), tb = at(b), gap = tb - ta;
        const int64_t ca = a.f.arrive ? a.f.arrive : a.f.start, cb = b.f.arrive ? b.f.arrive : b.f.start;
        const int hidden = (int)(std::lower_bound(unknownAt.begin(), unknownAt.end(), on[k]) -
                                 std::upper_bound(unknownAt.begin(), unknownAt.end(), on[k - 1]));  // 中间有几帧不知道上没上屏
        if (hidden) runs++;
        const int64_t turns = (gap + tol) / P + ((gap + tol) % P * 2 >= P);
        const int64_t up = s.up ? s.up : INT64_MAX;
        // 手指按着没动：本来就不该有新的一帧
        if (ca < up && cb - ca > still) {
            const int64_t to = std::min(cb, up);
            int64_t from = ca, quiet = 0;
            for (auto it = std::upper_bound(moves.begin(), moves.end(), ca); it != moves.end() && *it < to; ++it)
                quiet = std::max(quiet, *it - from), from = *it;
            if (std::max(quiet, to - from) >= still) {
                if (!hidden) r.idle++, runs++;
                continue;
            }
        }
        // 松手以后停了好一会儿又动：多半是滑完了（滚动条淡出之类），也可能是卡住，分不清，单独数
        if (cb > up && gap >= 250 * kMs) {
            if (!hidden) r.pause++, runs++, r.pauseMax = std::max(r.pauseMax, gap / kMs);
            continue;
        }
        const int spare = (int)std::max<int64_t>(turns, 1) - 1;  // 中间空着几次刷新
        r.miss2 += std::max(0, spare - hidden), r.cover += std::max(0, hidden - spare);
        if (hidden) {
            r.want2 += spare;
            continue;
        }
        gaps.push_back(gap);
        if (r.real) behind.push_back(ready(b) - (ta + P - L));
        total += gap;
        if (gap < P / 2 + tol) r.crowd++;
        if (turns < 2) continue;
        r.miss += (int)turns - 1, r.late++;

        // 这一段空档里应用交过几次，头一次是什么时候。中间合成过、没变的、没上屏的那几次以前交的也算
        int64_t first = 0;
        int flushes = 0;
        for (size_t i = a.at + 1; i <= b.at; i++) {
            if (!first) first = in[i].flush;
            flushes += in[i].flushes;
        }
        // 一次也没交、画面却变了，不是停下的样子：多半是上一次合成以前就交了的那一帧，合成晚了。照旧算漏
        if (r.flushes && cb > up && up - ca < still && gap >= kRest && (first && cb - first <= kUsual)) r.rests++, r.rested += (int)turns - 1;

        // 这一帧本来该在 due 上屏。画好的时候还赶得上，就是手机的事；赶不上，看哪一段比平时多花得最多
        const int64_t due = ta + P;
        const int64_t slack = kMs / 2;
        int why = kBeat;
        const int lost = between(dropAt, on[k - 1], on[k]);
        const int64_t gpuOver = r.real && b.f.gpu ? std::max<int64_t>(0, b.f.gpu - b.f.handed) - mg : 0;
        if (lost >= 0 && ready(v[lost]) <= due - L + slack) {
            why = kDrop;
        } else if (r.real && ready(b) <= due - L + slack) {
            why = kPhone;
        } else {
            const int64_t over[] = {
                cb - (due - L - mg - mw - md - mq),                    // 客户机交晚了多少
                b.f.arrive ? b.f.start - b.f.arrive - mq : 0,          // 渲染器里排队
                b.f.swap - b.f.start - md,                             // 渲染器画
                b.f.handed - b.f.swap - mw,                            // 送窗口等手机
                gpuOver,                                               // GPU 没画完
            };
            static const int whose[] = {kGuest, kQueue, kDraw, kWindow, kGpu};
            const int top = (int)(std::max_element(over, over + 5) - over);
            // 哪一段都没比平时慢，还是差了一次：两边的刷新没对上
            if (over[top] >= std::max<int64_t>(2 * kMs, P * 3 / 20)) why = whose[top];
            if (why == kGuest) {
                // 中间合成过、内容没变：应用没有新的。看得到应用交帧时：早就交了是合成晚，刚交的是应用晚
                if (b.sameBefore) why = kApp;
                else if (r.flushes) why = !b.f.flush || cb - b.f.flush > mlag + P / 2 ? kCompose : kApp;
            }
        }
        r.why[why]++;
        bad.push_back({(ta - s.first) / kMs, ms(gap), ms(cb - ca), b.f.arrive ? ms(b.f.start - b.f.arrive) : -1, ms(b.f.swap - b.f.start),
                       ms(b.f.handed - b.f.swap), b.f.gpu ? ms(std::max<int64_t>(0, b.f.gpu - b.f.handed)) : -1,
                       r.real ? ms(b.f.present - ready(b)) : -1, why, first ? ms(cb - first) : -1,
                       a.f.flushLast && ca - a.f.flushLast <= P ? ms(ca - a.f.flushLast) : -1, flushes});
    }
    r.want = runs + (int)((total + P / 2) / P);
    r.want2 += r.want;
    if (!behind.empty()) {
        std::sort(behind.begin(), behind.end());
        r.lates = true, r.late50 = ms(behind[(behind.size() + 1) / 2 - 1]), r.late90 = ms(behind[(behind.size() * 9 + 9) / 10 - 1]);
    }
    std::sort(gaps.begin(), gaps.end());
    if (!gaps.empty()) {
        auto pct = [&](int p) { return ms(gaps[std::min(gaps.size() - 1, (gaps.size() * p + 99) / 100 - 1)]); };
        r.p50 = pct(50), r.p90 = pct(90), r.p99 = pct(99), r.max = ms(gaps.back());
    }
    std::stable_sort(bad.begin(), bad.end(), [](const auto& x, const auto& y) { return x.gap > y.gap; });
    for (const auto& b : bad)
        if (r.bads < (int)std::size(r.bad)) r.bad[r.bads++] = b;
    return r;
}

// 一次滑动一行，App 的 SlideLog.java 认它：改键名两边一起改。
// v=2（v174）：late 从「迟到的几次」改成「画完比期限晚多少毫秒：中位,九成」，原来那个数改叫 lates；多了 miss2、want2、cover、pace。
// v=3（v175）：多了 rest=几处:几次、miss3、want3、skip；bad 从 5 条加到 8 条，每条末尾多三个数（SlideReport::Bad 的 fresh、before、flushes）。
// 别的字段算法没动，前后版本能比
// v177：pace 末尾多两个数，那时要留的余量、收帧比期限晚多少（微秒）。App 只认前三个，不用跟着改
inline std::string slideLine(int n, const Slide& s, const SlideReport& r) {
    char b[800], late[40] = "-";
    if (r.lates) snprintf(late, sizeof late, "%.1f,%.1f", r.late50, r.late90);
    snprintf(b, sizeof b,
             "v=3 n=%d ms=%lld hold=%lld real=%d want=%d got=%d miss=%d drop=%d same=%d crowd=%d idle=%d pause=%d:%lld unk=%d cut=%d lates=%d "
             "miss2=%d want2=%d cover=%d rest=%d:%d miss3=%d want3=%d skip=%d late=%s pace=%s,%d,%d,%d,%d "
             "gap=%.1f/%.1f/%.1f/%.1f first=%.0f come=%.1f see=%d%d hz=%d/%d/%d/%d part=%.1f/%.1f,%.1f/%.1f,%.1f/%.1f why=",
             n, (long long)r.ms, (long long)r.hold, r.real, r.want, r.got, r.miss, r.drop, r.same, r.crowd, r.idle, r.pause,
             (long long)r.pauseMax, r.unknown, r.cut, r.late, r.miss2, r.want2, r.cover, r.rests, r.rested,
             r.miss - r.rested, r.want - r.rested, r.skip, late, s.locked ? "locked" : "free", s.phase, s.margin, s.target, s.bias, r.p50, r.p90, r.p99, r.max, r.firstMs, r.comeMs, r.flushes, r.gpu, s.guest,
             (s.phone0 + 500) / 1000, (s.phone1 + 500) / 1000, s.timer, r.part[0].p50, r.part[0].p90, r.part[1].p50, r.part[1].p90, r.part[2].p50,
             r.part[2].p90);
    std::string o = b;
    bool some = false;
    for (int i = 0; i < kWhys; i++)
        if (r.why[i]) o += (some ? "," : "") + std::string(slideWhy(i)) + ":" + std::to_string(r.why[i]), some = true;
    if (!some) o += "-";
    for (int i = 0; i < r.bads; i++) {
        const auto& x = r.bad[i];
        snprintf(b, sizeof b, "%s%lld:%.1f:%s:%.1f:%.1f:%.1f:%.1f:%.1f:%.1f:%.1f:%.1f:%d", i ? "," : " bad=", (long long)x.at, x.gap, slideWhy(x.why), x.come,
                 x.queue, x.draw, x.window, x.gpu, x.phone, x.fresh, x.before, x.flushes);
        o += b;
    }
    return o;
}

class SlideLog {
  public:
    static constexpr int64_t kAfter = 1000000000;   // 松手后再记多久
    static constexpr int64_t kSettle = 300000000;   // 记完再等这么久才算账：上屏的时刻要过几帧手机才说
    static constexpr int64_t kPaced = 5000000000;   // 这么久没说手机的 vsync，客户机就用自己的定时器了
    static constexpr int kFar = 650;                // 走了屏幕的 2% 才算滑动，不然是点
    static constexpr uint32_t kFrames = 2048, kMoves = 4096, kSlides = 32, kComes = 8;

    // App 在每次按下以前说一次：开着没有、手机屏幕现在多少（毫赫）、客户机多少（赫）。on 小于 0 = 只更新刷新率
    void set(int on, int phoneMilliHz, int guestHz) {
        std::lock_guard<std::mutex> lock(mLock);
        if (on >= 0) mOn = on != 0;
        if (phoneMilliHz > 0) mPhone = phoneMilliHz;
        if (guestHz > 0) mGuest = guestHz;
        if (!mOn) stop();
        else if (mSlide && phoneMilliHz > 0 && slide().phone1 != phoneMilliHz) slide().phone1 = phoneMilliHz;
    }
    void timer(int hz) { mTimer = hz; }
    // 手机的 vsync 告诉客户机了，大约一秒一次（vsyncpace.h，纳秒）。margin 小于 0 = 这一秒没量到
    void pace(int64_t now, int64_t phase, int64_t margin, int64_t target = 0, int64_t bias = 0) {
        std::lock_guard<std::mutex> lock(mLock);
        mPaceAt = now, mPhase = (int)(phase / 1000), mTarget = (int)(target / 1000), mBias = (int)(bias / 1000);
        if (margin >= 0) mMargin = (int)(margin / 1000);
        if (mSlide && recording(now)) paced();
    }

    // 新的虚拟机连上了
    void reset() {
        std::lock_guard<std::mutex> lock(mLock);
        stop();
        mComeR = mComeW = 0;
        mFlush = {}, mLastCome = 0;
        mSlot = mKey = 0, mTimer = 60;
        mPaceAt = 0, mPhase = mTarget = mBias = 0, mMargin = -1;
    }

    // 送进虚拟机的一个触摸事件（evdev 的三个数）。at = 这一帧手指真正动的时刻
    void input(int64_t at, uint16_t type, uint16_t code, int32_t value) {
        std::lock_guard<std::mutex> lock(mLock);
        if (!mOn) return;
        if (type == 3) {
            if (code == 0x2f) mSlot = value >= 0 && value < 10 ? value : 9;
            else if (code == 0x39) mFresh[mSlot] = value >= 0;
            else if (code == 0x35 || code == 0x36) {
                int* p = &mPos[mSlot][code - 0x35];
                if (mFresh[mSlot]) mFrom[mSlot][code - 0x35] = value, mFresh[mSlot] = code == 0x35;  // 先报横的再报竖的
                else if (*p != value) mMoved = true, mFar = std::max(mFar, abs(value - mFrom[mSlot][code - 0x35]));
                *p = value;
            }
        } else if (type == 1 && code == 0x14a) {
            mKey = value ? 1 : -1;
        } else if (type == 0) {
            if (mKey > 0) down(at);
            if (mMoved && mSlide && !slide().up) {
                Slide& s = slide();
                if (!s.first) s.first = at;
                s.far = std::max(s.far, mFar);
                mMove[mMoves_++ % kMoves] = at;
            }
            if (mKey < 0 && mSlide && !slide().up) slide().up = at, slide().end = at + kAfter, mUntil = at + kAfter;
            mKey = 0, mMoved = false, mFar = 0;
        }
    }

    void flushed(int64_t now) {
        std::lock_guard<std::mutex> lock(mLock);
        if (!mFlush.first) mFlush.first = now;
        mFlush.last = now, mFlush.n++;
    }
    // 客户机的一条合成指令到了。和 begin() 一一对应，不管记没记都要叫
    void come(int64_t now) {
        std::lock_guard<std::mutex> lock(mLock);
        if (mComeW - mComeR >= kComes) mComeR = mComeW;  // 对不上了：扔掉重来
        mCome[mComeW++ % kComes] = {now, mFlush};
        mFlush = {};
        mLastCome = now;
    }
    bool recording(int64_t now) const { return now < mUntil.load(std::memory_order_relaxed); }
    // 渲染线程轮到它了
    void begin(int64_t now, uint32_t hash) {
        std::lock_guard<std::mutex> lock(mLock);
        Come c = {0, {}};
        if (mComeR != mComeW) c = mCome[mComeR++ % kComes];
        mOpen = recording(now);
        if (!mOpen) return;
        SlideFrame& f = mFrame[mFrames++ % kFrames];
        f = {};
        f.flush = c.flush.first, f.flushLast = c.flush.last, f.flushes = c.flush.n;
        f.arrive = c.at, f.start = now, f.hash = hash;
    }
    // 画这一帧时停下来等了多久：等显卡（card），或者等手机还一块空的
    void waited(bool card, int64_t ns) {
        std::lock_guard<std::mutex> lock(mLock);
        if (mOpen && !last().swap) (card ? last().card : last().buffer) += ns;
    }
    // 要交给手机的窗口了：返回这一帧的号，shown() 用；0 = 不记（不在滑，或者是重画旧的一帧）
    uint64_t handing(int64_t now) {
        std::lock_guard<std::mutex> lock(mLock);
        if (!mOpen) return 0;
        last().swap = now;
        return mFrames;
    }
    void handed(int64_t now) {
        std::lock_guard<std::mutex> lock(mLock);
        if (mOpen && last().swap) last().handed = now, mOpen = false;
    }
    // 手机后来说的。present 是 0 = 不知道，-1 = 没有显示它；gpu、latch 不知道是 0
    void shown(uint64_t ticket, int64_t gpu, int64_t latch, int64_t present) {
        std::lock_guard<std::mutex> lock(mLock);
        if (!ticket || ticket > mFrames || mFrames - ticket >= kFrames) return;
        SlideFrame& f = mFrame[(ticket - 1) % kFrames];
        f.gpu = std::max<int64_t>(0, gpu), f.latch = std::max<int64_t>(0, latch), f.present = std::max<int64_t>(0, present);
        f.state = present > 0 ? 1 : present < 0 ? -1 : 0;
    }

    // 记完了的滑动，一次一行，接在 out 后面。在不要紧的线程上叫。返回几次
    int drain(int64_t now, std::string* out) {
        int n = 0;
        for (;;) {
            Slide s;
            uint32_t f1, m1;
            {
                std::lock_guard<std::mutex> lock(mLock);
                if (mRead == mSlides) return n;
                if (mSlides - mRead > kSlides) mRead = mSlides - kSlides;
                s = mSlide_[mRead % kSlides];
                if (!s.up || now < s.end + kSettle) return n;
                mRead++;
                f1 = mFrames, m1 = mMoves_;
            }
            if (!s.first || s.far < kFar) continue;
            int cut = 0;
            std::vector<SlideFrame> f = copy(mFrame, kFrames, f1, mFrames, [&](const SlideFrame& x) { return x.start < s.down; });
            const std::vector<int64_t> m = copy(mMove, kMoves, m1, mMoves_, [&](int64_t x) { return x < s.first; });
            // 环只装得下最近的：滑得太久，前面的不算
            if (f.size() >= kFrames - 128 && f.front().start > s.first) cut = 1, s.first = f.front().start;
            SlideReport r = analyzeSlide(s, f, m);
            r.cut = cut;
            if (r.got < 3) continue;  // 画面没跟着动（在按钮上划了一下之类）
            *out += slideLine(++mCount, s, r) + "\n";
            n++;
        }
    }

  private:
    struct Flush {  // 上一次合成以来应用交的帧
        int64_t first = 0, last = 0;
        int n = 0;
    };
    struct Come {
        int64_t at;
        Flush flush;
    };
    Slide& slide() { return mSlide_[(mSlides - 1) % kSlides]; }
    SlideFrame& last() { return mFrame[(mFrames - 1) % kFrames]; }
    void stop() {
        if (mSlide && !slide().up) slide().up = slide().end = 1;  // 没做完的不要了
        mSlide = false, mOpen = false;
        mUntil = 0;
    }
    void paced() { slide().locked = true, slide().phase = mPhase, slide().margin = mMargin, slide().target = mTarget, slide().bias = mBias; }
    void down(int64_t at) {
        if (mSlide && !slide().up) return;
        if (mSlide && slide().end > at) slide().end = at;  // 上一次还没滑完又按下了
        mSlide = true;
        mSlides++;
        Slide& s = slide();
        s = {};
        s.down = at;
        s.quiet = mLastCome ? at - mLastCome : INT64_MAX;
        s.phone0 = s.phone1 = mPhone, s.guest = mGuest, s.timer = mTimer;
        if (mPaceAt && at - mPaceAt < kPaced) paced();
        mUntil = INT64_MAX;
    }
    // 从最新的往前取，到 stop 说停为止。一次只拿一小会儿锁，渲染线程等不了多久
    template <class T, class Stop>
    std::vector<T> copy(const T* ring, uint32_t size, uint32_t end, const uint32_t& live, Stop stop) {
        std::vector<T> v;
        bool done = false;
        for (uint32_t i = end; !done && i;) {
            std::lock_guard<std::mutex> lock(mLock);
            for (int k = 0; k < 128 && i && !done; k++) {
                if (live - (i - 1) > size || stop(ring[(i - 1) % size])) done = true;
                else v.push_back(ring[--i % size]);
            }
        }
        std::reverse(v.begin(), v.end());
        return v;
    }

    std::mutex mLock;
    bool mOn = false, mSlide = false, mOpen = false, mMoved = false;
    int mPhone = 0, mGuest = 0, mCount = 0;
    std::atomic<int> mTimer{60};
    std::atomic<int64_t> mUntil{0};
    int mSlot = 0, mKey = 0, mFar = 0;
    int mPos[10][2] = {}, mFrom[10][2] = {};
    bool mFresh[10] = {};
    Flush mFlush;
    int64_t mLastCome = 0;
    int64_t mPaceAt = 0;
    int mPhase = 0, mMargin = -1, mTarget = 0, mBias = 0;
    Come mCome[kComes] = {};
    uint32_t mComeR = 0, mComeW = 0, mFrames = 0, mMoves_ = 0, mSlides = 0, mRead = 0;
    SlideFrame mFrame[kFrames];
    int64_t mMove[kMoves] = {};
    Slide mSlide_[kSlides];
};

}  // namespace vmgfx
