#include "tap_probe.h"
#include <cassert>
#include <cstdio>
#include <thread>
int main() {
    TapProbe p;
    assert(p.arm(1000, 100) && p.take() == 0);
    p.arrive(1000);  // 同一时刻的不是它引起的
    assert(p.take() == 0);
    p.arrive(1500);
    p.arrive(1700);  // 只认第一帧
    assert(p.take() == 500 && p.take() == 0);
    assert(!p.arm(1750, 100));  // 画面还在动
    assert(p.arm(1900, 100) && p.cancel() && !p.cancel());
    p.arrive(2000);
    assert(p.take() == 0);
    for (uint64_t i = 1; i < 2000; i++) {  // 到达和取消抢：恰好一边赢
        uint64_t t = i * 10000;
        assert(p.arm(t, 0));
        std::thread a([&] { p.arrive(t + 7); });
        bool c = p.cancel();
        a.join();
        assert((p.take() == 7) != c);
    }
    puts("tap_probe 通过");
}
