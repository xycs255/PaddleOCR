// vsyncpace.h：假的手机（期限在格子上，时钟和名义周期差一点）、假的客户机（按告诉它的时刻刷新，过一阵子才交帧）。
// 看最后最慢的那一成帧离期限还有多少。由 check-gfx.sh 运行；它还会把头文件故意改坏几处再跑一遍，那时必须失败。
#ifndef PACE_H
#define PACE_H "../vsyncpace.h"
#endif
#include PACE_H

#include <stdio.h>
#include <stdlib.h>

#include <algorithm>
#include <random>

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

struct Sim {
    vmgfx::VsyncPace pace;
    int64_t deadline = 5000000000000, period;
    std::mt19937 rng{7};
    int64_t jumped = 0, told = 0;
    int64_t slow = 0;  // 每 6 帧有一帧多花这么多
    std::vector<int64_t> margins;  // 最后一秒里每一帧真正的余量
    explicit Sim(int64_t p) : period(p) {}
    // 一秒：客户机每 every 个周期交一帧，从它的 vsync 起花 cost ± spread。said = 告诉渲染器的周期
    void second(int64_t cost, int64_t spread, int every, int64_t said = 0) {
        const int64_t old = pace.phase();
        const int64_t when = pace.tick(deadline, said ? said : period);
        CHECK(when != 0);
        jumped = llabs(pace.phase() - old);
        if (jumped > period / 2) jumped = period - jumped;
        margins.clear();
        const int64_t n = 1000000000 / period;
        for (int64_t i = 0; i < n; i += every) {
            const int64_t vsync = when + i * period;
            const int64_t t = vsync + cost + (spread ? (int64_t)(rng() % (2 * spread)) - spread : 0) + (i / every % 6 ? 0 : slow);
            pace.posted(t);
            margins.push_back((((deadline - t) % period) + period) % period);
        }
        deadline += n * period;
    }
    int64_t slowTenth() {
        std::sort(margins.begin(), margins.end());
        return margins[margins.size() / 10];
    }
};

int main() {
    // 不管客户机多慢、手机多少赫兹、客户机隔几个周期出一帧，十秒以内都停在 3 毫秒附近，不会有帧错过期限
    for (int64_t period : {16666667, 11111111, 8333333, 8290000, 6944444})
        for (int64_t cost : {500000, 2500000, 4000000, 7000000, 9000000, 15000000, 40000000})
            for (int every : {1, 2}) {
                Sim s(period);
                for (int i = 0; i < 10; i++) s.second(cost, 700000, every);
                const int64_t m = s.slowTenth();
                if (m < 2300000 || m > 3700000 || s.margins[0] < 1500000)
                    fprintf(stderr, "周期 %ld 花 %ld 每 %d：余量 %ld，最少 %ld\n", (long)period, (long)cost, every, (long)m, (long)s.margins[0]), gFail++;
                else gPass++;
                CHECK(s.jumped <= 200000);
            }
    {  // 六帧里有一帧慢 3 毫秒：照慢的留，它也赶得上
        Sim s(8333333);
        s.slow = 3000000;
        for (int i = 0; i < 15; i++) s.second(2000000, 100000, 1);
        CHECK(s.slowTenth() > 2300000 && s.slowTenth() < 3700000 && s.margins[0] > 2300000);
    }
    {  // 停稳以后客户机突然变慢 1 毫秒：每秒最多挪 0.2 毫秒，二十秒以内跟上
        Sim s(8333333);
        for (int i = 0; i < 6; i++) s.second(3000000, 300000, 1);
        int64_t most = 0;
        for (int i = 0; i < 20; i++) s.second(4000000, 300000, 1), most = std::max(most, s.jumped);
        CHECK(s.slowTenth() > 2300000 && s.slowTenth() < 3700000 && most == 200000);
    }
    for (int64_t to : {6500000, 500000}) {  // 换了游戏，差了好几毫秒：五秒以内跟上，大步只有一次
        Sim s(8333333);
        for (int i = 0; i < 6; i++) s.second(3500000, 300000, 1);
        int big = 0;
        for (int i = 0; i < 5; i++) s.second(to, 300000, 1), big += s.jumped > 200000;
        CHECK(s.slowTenth() > 2300000 && s.slowTenth() < 3700000 && big == 1);
        for (int i = 0; i < 10; i++) s.second(to, 300000, 1), big += s.jumped > 200000;
        CHECK(big == 1);
    }
    {  // 一会儿快一会儿慢、偶尔慢两秒：不跟着跳
        Sim s(8333333);
        for (int i = 0; i < 6; i++) s.second(3500000, 300000, 1);
        for (int i = 0; i < 30; i++) { s.second(i % 2 ? 5700000 : 1300000, 300000, 1); CHECK(s.jumped <= 200000); }
        for (int i = 0; i < 4; i++) s.second(3500000, 300000, 1);
        for (int i = 0; i < 30; i++) { s.second(i % 5 < 2 ? 5700000 : 3500000, 300000, 1); CHECK(s.jumped <= 200000); }
    }
    {  // 又连上一台：同样的刷新率也从头量
        Sim s(8333333);
        for (int i = 0; i < 8; i++) s.second(3000000, 300000, 1);
        CHECK(s.pace.phase() != 0);
        s.pace.restart(), s.pace.posted(s.deadline);
        CHECK(s.pace.tick(s.deadline, s.period) == s.deadline && s.pace.phase() == 0);
        for (int i = 0; i < 4; i++) s.second(6000000, 300000, 1);
        CHECK(s.slowTenth() > 2300000 && s.slowTenth() < 3700000);
    }
    {  // 换刷新率：马上重新量，几秒就停稳
        Sim s(8333333);
        for (int i = 0; i < 8; i++) s.second(6000000, 300000, 1);
        s.period = 16666667;
        s.pace.tick(s.deadline, s.period);
        CHECK(s.pace.phase() == 0);
        for (int i = 0; i < 4; i++) s.second(6000000, 300000, 1);
        CHECK(s.slowTenth() > 2300000 && s.slowTenth() < 3700000);
    }
    {  // 画面不动、或者交帧的时刻毫无规律：不乱挪
        Sim s(8333333);
        for (int i = 0; i < 6; i++) s.second(3000000, 300000, 1);
        const int64_t at = s.pace.phase();
        for (int i = 0; i < 30; i++) s.pace.posted(s.deadline + i % 10), s.deadline += s.period;
        s.pace.tick(s.deadline, s.period);
        const int64_t after = s.pace.phase();
        for (int k = 0; k < 20; k++) {
            for (int i = 0; i < 10; i++) s.pace.posted(s.deadline + i * 77777);  // 不到 20 帧
            CHECK(s.pace.tick(s.deadline, s.period) == s.deadline + s.pace.phase() && s.pace.margin() == -1);
            CHECK(s.pace.phase() == after);
        }
        CHECK(llabs(after - at) <= 200000);
        for (int i = 0; i < 400; i++) s.pace.posted(s.deadline + s.rng() % s.period);
        s.pace.tick(s.deadline, s.period);
        CHECK(s.pace.phase() == after && s.pace.margin() == -1);
    }
    for (int64_t aim : {1500000, 2000000, 4500000}) {  // 现场改留多少：下一秒就到，改回来也是；量到的余量跟着变
        Sim s(8333333);
        for (int i = 0; i < 8; i++) s.second(3000000, 300000, 1);
        CHECK(s.pace.target() == 3000000);
        s.pace.aim(aim);
        CHECK(s.pace.target() == aim);
        s.second(3000000, 300000, 1);
        CHECK(llabs(s.slowTenth() - aim) < 400000);
        for (int i = 0; i < 5; i++) {
            s.second(3000000, 300000, 1);
            CHECK(s.jumped <= 200000 && llabs(s.slowTenth() - aim) < 400000);
        }
        CHECK(llabs(s.pace.margin() - aim) < 400000);
        s.pace.aim(3000000), s.second(3000000, 300000, 1);
        CHECK(llabs(s.slowTenth() - 3000000) < 400000);
    }
    {  // 还没量过就改：没有可挪的，照新的去停
        Sim s(8333333);
        s.pace.aim(5000000);
        CHECK(s.pace.tick(s.deadline, s.period) == s.deadline && s.pace.phase() == 0);
        for (int i = 0; i < 6; i++) s.second(6000000, 300000, 1);
        CHECK(llabs(s.slowTenth() - 5000000) < 700000);
    }
    {  // 交出去的时候显卡还没画完：按画完的时刻算
        const int64_t P = 8333333;
        auto run = [&](int64_t gpu, bool late, int64_t lie = 0) {  // 客户机 1.5 毫秒交帧，显卡再画 gpu；返回停稳后画完的离期限还有多久
            vmgfx::VsyncPace p;
            int64_t end = 1000000000000, at = p.tick(end, P), left = 0;
            for (int s = 0; s < 12; s++) {
                int64_t done = 0;
                for (int i = 0; i < 120; i++) {
                    const int64_t handed = at + i * P + 1500000;
                    if (late && done) p.drawn(lie ? lie : done);  // 上一帧画完的时刻，下一帧开头才知道
                    done = handed + gpu;
                    if (late) p.handed(handed);
                    else p.posted(done);
                    left = ((end - done) % P + P) % P;
                }
                end += 120 * P;
                at = p.tick(end, P);
            }
            CHECK(p.margin() > 0);
            return left;
        };
        for (int64_t gpu : {0, 2000000, 5000000}) {
            const int64_t a = run(gpu, true), b = run(gpu, false);
            CHECK(a > 2700000 && a < 3300000 && llabs(a - b) < 100000);  // 和等完再交的一样准
        }
        CHECK(run(0, true, 1) > 2700000 && run(0, true, 1) < 3300000);  // 说在交出去以前就画完了：要赶的是交出去
    }
    {  // 画完的时刻来得不是时候：没有在等的、又连上一台、换了刷新率、隔了很久，都不算
        const int64_t P = 8333333;
        auto fill = [&](vmgfx::VsyncPace& p, int n) { for (int i = 0; i < n; i++) p.posted(1000000000 + i * P - 4000000); };
        auto counted = [&](auto&& odd) {  // odd 里那一帧算不算进去：19 帧不够量，20 帧够
            vmgfx::VsyncPace p;
            p.tick(1000000000, P);
            fill(p, 19);
            odd(p);
            p.tick(2000000000 / P * P, P);
            return p.margin() >= 0;
        };
        const int64_t t = 1000000000 + P;
        CHECK(counted([&](auto& p) { p.handed(t), p.drawn(t); }));
        CHECK(!counted([&](auto& p) { p.drawn(t); }));
        CHECK(!counted([&](auto& p) { p.handed(t); }));
        CHECK(!counted([&](auto& p) { p.handed(t - 3000000000), p.drawn(t - 3000000000); }));
        vmgfx::VsyncPace p;
        p.tick(1000000000, P), p.handed(t), p.tick(2000000000, 2 * P);
        fill(p, 19), p.drawn(t), p.tick(3000000000, 2 * P);
        CHECK(p.margin() == -1);
        p.handed(t), p.restart(), p.tick(3000000000, P), fill(p, 19), p.drawn(t), p.tick(4000000000, P);
        CHECK(p.margin() == -1);
    }
    {  // 说不通的周期、期限：不发，也不记
        vmgfx::VsyncPace p;
        for (int64_t bad : {0ll, -1ll, 1000000ll, 1000000000ll, (long long)INT64_MIN, (long long)INT64_MAX}) CHECK(p.tick(1000, bad) == 0);
        CHECK(p.tick(0, 8333333) == 0 && p.tick(-5, 8333333) == 0 && p.tick(1000000000, 8333333) == 1000000000);
    }
    fprintf(stderr, "vsyncpace：%d 项通过，%d 项失败\n", gPass, gFail);
    return gFail ? 1 : 0;
}
