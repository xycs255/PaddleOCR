// frameslot.h：假的手机合成器（一拍收一次；写了时刻的没到点就留着，后面的排着等；一次收到两帧，前一帧就白画了）。
// 看会不会卡住、盖掉、越攒越多。由 check-gfx.sh 运行。
#include "../frameslot.h"
#include "../vsyncpace.h"

#include <stdio.h>

#include <deque>
#include <random>
#include <vector>

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

using Slot = vmgfx::FrameSlot;
constexpr int64_t kMs = 1000000, kBase = 5000000 * kMs, kLead = 11 * kMs, kEarly = 2500000;

struct Phone {
    int64_t period;
    bool obeys = true;  // 认不认写明的时刻
    int64_t gpu = 0;   // 显卡画一帧要多久：一帧画完才画下一帧，没画完的手机不收
    int lag = 0;       // 手机比写明的总晚几次刷新才收
    struct Sent { int64_t at, want, done; int frame; };
    std::deque<Sent> queue;
    Slot slot;
    int64_t beat = kBase;  // 下一次收帧
    int shown = -1, repeats = 0, dropped = 0, back = 0, stops = 0;
    int64_t drawn = 0;
    std::vector<int64_t> waited;  // 每一帧从交出去到收下
    explicit Phone(int64_t p) : period(p) {}
    void report(int64_t now, int64_t margin = 7 * kMs, bool good = true) { slot.grid(now, kBase, period, kLead, 0, margin, good); }
    // 收到 now 为止
    void until(int64_t now) {
        for (; beat <= now; beat += period) {
            int got = 0;
            while (!queue.empty() && std::max(queue.front().at, queue.front().done) <= beat &&
                   !(obeys && queue.front().want && queue.front().want + lag * period >= beat + kLead)) {
                const Sent s = queue.front();
                queue.pop_front();
                if (got++) dropped++;
                back += s.frame < shown;
                shown = s.frame;
                waited.push_back(beat - s.at);
                if (s.want) stops += slot.took(s.want, beat, s.done);
            }
            if (!got) repeats++;
        }
    }
    int64_t send(int64_t now, int frame, Slot::Mode mode) {
        until(now - 1);
        const int64_t want = slot.ask(now, mode);
        if (gpu) drawn = std::max(drawn, now) + gpu;
        queue.push_back({now, want, gpu ? drawn : 0, frame});
        return want;
    }
    int64_t longest() const { return waited.empty() ? 0 : *std::max_element(waited.begin(), waited.end()); }
};

// 一拍一帧，平常比收帧早 7～12 毫秒，late 是第几帧多花多少
static void stream(Phone& p, int64_t start, int n, Slot::Mode mode, int every = 1, std::vector<std::pair<int, int64_t>> late = {}, int spread = 4) {
    std::mt19937 rng{3};
    for (int i = 0; i < n; i++) {
        int64_t at = start + i * every * p.period - 7 * kMs - (int64_t)(rng() % (spread * 1000 + 1)) * 1000;
        for (auto& [who, more] : late)
            if (who == i) at += more;
        p.send(at, i, mode);
    }
    p.until(start + (int64_t)(n + 6) * every * p.period);
}

// 节拍（vsyncpace.h）和它连起来走：客户机照报给它的时刻出帧，隔几十帧晚一次。layered = 每一秒里图层是不是渲染器画的，是就早 2.5 毫秒
static void together(int64_t P, int64_t cost, int64_t late, const std::vector<bool>& layered) {
    Phone p(P);
    vmgfx::VsyncPace pace;
    std::mt19937 rng{9};
    const int64_t n = 1000 * kMs / P;
    int frame = 0;
    int64_t last = 0, beat = 0;
    for (size_t sec = 0; sec < layered.size(); sec++) {
        const int64_t deadline = kBase + (int64_t)(sec + 1) * n * P, phase = pace.phase(), now = deadline - P;
        pace.ahead(true), pace.early(layered[sec ? sec - 1 : 0]);
        int64_t when = pace.tick(deadline, P);
        if (beat) when += (beat + P - when + (beat > when ? P / 2 : -P / 2)) / P * P;  // 相位是绕圈的：客户机接着自己的格子走，不多一次也不少一次
        beat = when + (n - 1) * P;
        p.until(now);
        p.slot.grid(now, deadline, P, kLead, pace.bias(), pace.target(), pace.settled());
        const int64_t moved = llabs(pace.phase() - phase);
        if (sec >= 4) CHECK(std::min(moved, P - moved) <= 200000);  // 换了画法，客户机的相位也不跳
        if (sec == 4 || (sec > 8 && layered[sec] != layered[sec - 1])) p.repeats = p.dropped = 0;
        for (int64_t i = 0; i < n; i++, frame++) {
            int64_t at = when + i * P + cost + (int64_t)(rng() % 3000) * 1000 - (layered[sec] ? kEarly : 0) + (i % 40 == 20 ? late : 0);
            at = std::max(at, last + kMs), last = at;
            p.send(at, frame, Slot::kTight);
            pace.posted(at);
        }
    }
    if (p.repeats > 1 || p.dropped > 1) fprintf(stderr, "周期 %ld 花 %ld 晚 %ld：空 %d 盖掉 %d\n", (long)P, (long)cost, (long)late, p.repeats, p.dropped);
    CHECK(p.repeats <= 1 && p.dropped <= 1 && p.back == 0);
    // 余量真的留到了，没被慢慢吃掉
    CHECK(pace.target() == (layered.back() ? 9500000 : 7000000) && llabs(pace.margin() - pace.target()) < 900000);
}

int main() {
    for (int64_t P : {16666667, 11111111, 8333333, 6944444})
        for (int64_t cost : {3 * kMs, 7 * kMs, 15 * kMs}) {
            const std::vector<bool> plain(12, false), host(12, true);
            together(P, cost, 5 * kMs, plain);
            together(P, cost, 7500000, host);
            std::vector<bool> both = host;  // 用着用着换成客户机自己画（模糊、夜间模式），再换回来
            both.insert(both.end(), plain.begin(), plain.end()), both.insert(both.end(), host.begin(), host.end());
            together(P, cost, 4 * kMs, both);
        }
    for (int64_t P : {16666667, 11111111, 8333333, 6944444}) {
        const int64_t start = kBase + 20 * P;
        const int64_t margin = 7 * kMs;
        {  // 早到的帧不挤在一起：一帧不丢，中间不空
            Phone p(P);
            p.report(kBase, margin);
            p.until(start - 2 * P);
            p.repeats = 0;
            stream(p, start, 200, Slot::kTight, 1, {}, P > 8 * kMs ? 4 : 1);
            CHECK(p.dropped == 0 && p.back == 0 && p.queue.empty() && p.shown == 199);
            CHECK(p.repeats <= 9);  // 头尾的
            CHECK(p.longest() < 2 * P);
        }
        {  // 隔一次刷新来一帧的：步子一样长
            Phone p(P);
            p.report(kBase, margin);
            std::vector<int64_t> wants;
            std::mt19937 rng{5};
            for (int i = 0; i < 60; i++) wants.push_back(p.send(start + 2 * i * P - margin - (int64_t)(rng() % 3000) * 1000, i, Slot::kGrow));
            bool even = wants[0] > 0;
            for (size_t i = 1; i < wants.size(); i++) even &= wants[i] - wants[i - 1] == 2 * P;
            CHECK(even);
        }
    }
    const int64_t P = 8333333, start = kBase + 20 * P;
    {  // 晚 6 毫秒的还赶得上
        Phone p(P);
        p.report(kBase);
        stream(p, start, 60, Slot::kTight, 1, {{30, 6 * kMs}}, 0);
        CHECK(p.dropped == 0 && p.repeats <= 28);
    }
    {  // 晚得赶不上：手指按着，追上去（盖掉一帧）；松手以后往后挪一格，一帧不丢，再晚一次也盖得住
        for (bool up : {false, true}) {
            Phone p(P);
            p.report(kBase);
            stream(p, start, 100, up ? Slot::kGrow : Slot::kTight, 1, {{30, 10 * kMs}, {60, 10 * kMs}}, 0);
            CHECK(p.dropped == (up ? 0 : 2) && p.back == 0 && p.shown == 99);
            CHECK(p.longest() < (up ? 2 : 1) * P + 7 * kMs);
            if (!up) continue;
            CHECK(p.waited[50] > P + 5 * kMs);  // 手里多着一帧
            // 手指一按下就收回来：下一帧就回到平常
            const int64_t t = start + 200 * P;
            for (int i = 0; i < 20; i++) p.send(t + i * P - 7 * kMs + (i == 5 ? 10 * kMs : 0), 100 + i, i < 12 ? Slot::kGrow : Slot::kTight);
            p.until(t + 30 * P);
            CHECK(p.waited[100 + 10] > P && p.waited[100 + 12] < P + 1 && p.waited.back() < P);
        }
    }
    {  // 什么时刻都不会填得太远：乱来一通，要么不填，要么四拍以内；停下来以后队里不剩
        std::mt19937_64 rng{11};
        Phone p(P);
        int64_t now = start, filled = 0;
        bool sane = true;
        for (int i = 0; i < 20000; i++) {
            now += rng() % 4 ? P : (int64_t)(rng() % (20 * P));
            if (rng() % 50 == 0) p.slot.grid(now - (int64_t)(rng() % (3000 * kMs)), now + (int64_t)(rng() % (4 * P)) - 2 * P, rng() % 3 ? P : 2 * P, kLead, (int64_t)(rng() % P) - P / 2, 7 * kMs, rng() % 5);
            const int64_t want = p.slot.ask(now, (Slot::Mode)(rng() % 3));
            sane &= want >= 0 && want < now + kLead + 4 * 2 * P;
            filled += want > 0;
        }
        CHECK(sane && filled > 1000);
    }
    {  // 拿不准就不填：手机没说上屏的时刻、相位没量好、太久没报、周期不对
        Slot s;
        CHECK(s.ask(start, Slot::kGrow) == 0);
        s.grid(start, start, P, kLead, 0, 7 * kMs, true);
        CHECK(s.ask(start, Slot::kGrow) > start && s.ask(start + 3000 * kMs, Slot::kGrow) == 0);
        s.grid(start, start, P, 0, 0, 7 * kMs, true);
        CHECK(s.ask(start, Slot::kGrow) == 0);
        s.grid(start, start, P, kLead, 0, 7 * kMs, false);
        CHECK(s.ask(start, Slot::kGrow) == 0);
        s.grid(start, start, 0, kLead, 0, 7 * kMs, true);
        CHECK(s.ask(start, Slot::kGrow) == 0);
    }
    {  // 手机升了刷新率还没说（60 → 120）：客户机按 120 交，不能一直压成 60
        Phone p(2 * P);
        p.report(kBase);
        p.period = P;
        int held = 0;
        for (int i = 0; i < 100; i++) held += p.send(start + i * P - 7 * kMs, i, Slot::kTight) > 0;
        CHECK(held < 30);
    }
    // 我们自己的显卡画得慢，手机等它画完才收：不是手机不照着收，不许停
    for (int64_t gpu : {1, 5, 8, 10, 16})
        for (int every : {1, 2}) {
            Phone p(P);
            p.gpu = gpu * kMs;
            p.report(kBase);
            stream(p, start, 120, Slot::kTight, every);
            CHECK(p.stops == 0 && !p.slot.broken());
        }
    {  // 手机总晚一拍才收：停；歇 10 秒再试，连着三回就不再试。中间好好收过一阵的重新数
        for (bool heals : {false, true}) {
            Phone p(P);
            p.lag = 1;
            int64_t at = start;
            for (int round = 1; round <= 5; round++, at += 1500 * P) {
                p.until(at - 3 * P);
                p.slot.grid(at - 2 * P, kBase, P, kLead, 0, 7 * kMs, true);
                if (heals) p.lag = round == 3 || round == 4 ? 0 : 1;
                CHECK(p.slot.broken() == (!heals && round > 3));
                stream(p, at, 120, Slot::kTight);
                CHECK(p.stops == (heals ? std::min(round, 2) + (round == 5) : std::min(round, 3)) && p.slot.over() == (!heals && round >= 3));
                const int64_t soon = at + 130 * P;  // 没歇够就还不写
                p.slot.grid(soon, kBase, P, kLead, 0, 7 * kMs, true);
                CHECK((p.slot.ask(soon, Slot::kTight) == 0) == p.slot.broken());
            }
        }
    }
    {  // 手机不理写明的时刻：认得出来，以后不写；换一台虚拟机重新来
        Phone p(P);
        p.obeys = false;
        p.report(kBase);
        stream(p, start, 60, Slot::kTight);
        CHECK(p.slot.broken() && p.slot.ask(start + 80 * P, Slot::kTight) == 0);
        p.slot.restart();
        CHECK(!p.slot.broken());
    }
    fprintf(stderr, "frameslot_test: 通过 %d 项，失败 %d 项\n", gPass, gFail);
    return gFail ? 1 : 0;
}
