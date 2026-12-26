#ifndef TAP_H
#define TAP_H "../tap_probe.h"
#endif
#include TAP_H
#undef NDEBUG
#include <cassert>
#include <cstdio>
#include <thread>
int main() {
    TapProbe p;
    assert(p.arm(1000, 100) && p.take() == 0);
    p.arrive(1000);  // 同一时刻的不是它引起的
    p.posted(1010);
    assert(p.take() == 0);
    p.posted(1400);  // 没有新的送显指令：窗口重新接上时的重画，不算
    assert(p.take() == 0);
    p.arrive(1500);
    assert(p.take() == 0);  // 指令到了还没画出来：合成、交缓冲的时间也要算
    p.arrive(1600);
    p.posted(1700);
    p.posted(1900);  // 只认第一帧
    assert(p.take() == 700 && p.take() == 0);
    assert(!p.arm(1650, 100));  // 画面还在动
    assert(p.arm(1900, 100) && p.cancel() && !p.cancel());
    p.arrive(2000), p.posted(2100);
    assert(p.take() == 0);
    assert(p.arm(3000, 100));  // 上一次到了指令没画出来就取消了，不能算到这一次头上
    p.arrive(3100);
    assert(p.cancel() && p.arm(4000, 100));
    p.posted(4100);
    assert(p.take() == 0 && p.cancel());
    for (uint64_t i = 1; i < 2000; i++) {  // 交出去和取消抢：恰好一边赢
        uint64_t t = i * 10000;
        assert(p.arm(t, 0));
        std::thread a([&] { p.arrive(t + 5), p.posted(t + 7); });
        bool c = p.cancel();
        a.join();
        assert((p.take() == 7) != c);
    }
    puts("tap_probe 通过");
}
