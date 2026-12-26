// 触摸到画面：靶子界面（NearBenchActivity.Tap）静止时送一次触摸，量到它引起的那一帧交给手机为止（合成、画窗口、eglSwapBuffers 都在内）。
// 只有静止的画面才说得清「下一帧就是它」，所以开始前要求静了 quietNs；等不到就算超时，不拿后面别的帧凑数。
// 接法（vmgfx.cpp）：客户机的送显指令到了叫 arrive()，一帧交给手机以后（g_vmgfx_posted）叫 posted()；vmgfx_input_probe() = arm → 照
// vmgfx_input 送出去。要先 arrive 才认 posted：窗口重新接上时的重画不是触摸引起的。
#pragma once
#include <atomic>
#include <cstdint>

class TapProbe {
public:
    // 能不能现在开始一次：上次送显离现在够久。能就记下 now 并开始等
    bool arm(uint64_t now, uint64_t quietNs) {
        uint64_t last = last_.load();
        if (last && now - last < quietNs) return false;
        done_.store(0);
        came_.store(0);
        t0_.store(now);
        return true;
    }
    // 客户机送显指令到了（热路径：没人等时两次原子操作）
    void arrive(uint64_t now) {
        last_.store(now, std::memory_order_relaxed);
        uint64_t t = t0_.load(std::memory_order_relaxed);
        if (t && now > t) came_.store(t);
    }
    // 一帧刚交给手机
    void posted(uint64_t now) {
        uint64_t t = t0_.load(std::memory_order_relaxed);
        if (t && came_.load() == t && t0_.compare_exchange_strong(t, 0)) done_.store(now - t);
    }
    // 结果（纳秒）；还没到返回 0。取走就清
    uint64_t take() { return done_.exchange(0); }
    // 超时：不等了。返回 false = 刚好到了，去 take
    bool cancel() { return t0_.exchange(0) != 0; }

private:
    std::atomic<uint64_t> last_{0}, t0_{0}, came_{0}, done_{0};  // came_ = 哪一次（t0）等到了送显指令
};
