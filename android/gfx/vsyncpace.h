// 客户机的屏幕刷新落在手机两次刷新之间的哪一刻（docs/refresh-rate.md「跟着手机的 vsync」）。只有算术，不碰线程和系统接口。
//
// App 每秒告诉渲染器一次：手机的一次 vsync、周期、赶上这次 vsync 最晚什么时候要交帧（期限）。客户机的 vsync 只要和手机同一个节奏
// 就不会慢慢错开，但还差一个相位：客户机从 vsync 到交帧要多久，随手机、随游戏都不一样，猜不准；猜晚了每帧都差一点赶不上，
// 比不对齐还差。所以量：每交一帧记一次它离下一个期限还有多久（余量），每秒把相位挪一点，让最慢的那一成帧也留 target 这么多。
// target 可以现场改（aim）：量过以后改的，下一次报时相位就跟着挪那么多，不用一秒 0.2 毫秒地走过去。
#pragma once

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>

#include <algorithm>
#include <vector>

namespace vmgfx {

class VsyncPace {
  public:
    explicit VsyncPace(int64_t target = 3000000) : mTarget(target), mAim(target) {}

    // 交了一帧，显卡已经画完了
    void posted(int64_t now) {
        mHanded = 0;
        if (mPeriod && mPosts.size() < 512) mPosts.push_back(now);
    }
    // 交了一帧，显卡还在画：要赶上期限的是画完的时刻，等 drawn() 说了才算
    void handed(int64_t now) { mHanded = now; }
    // 上一次 handed() 的那一帧画完了。画面停着时要到下一次交帧才知道，隔太久的不要（手机的格子可能已经挪了）
    void drawn(int64_t at) {
        const int64_t handed = mHanded;
        if (handed && std::max(at, handed) > mDeadline - 2000000000) posted(std::max(at, handed));
        mHanded = 0;
    }

    // 又有虚拟机连上了：上一台量到的相位和它没关系，从头量
    void restart() {
        mPeriod = mHanded = 0;
        mPosts.clear();
    }

    // 手机报了一次。返回该告诉客户机的 vsync 时刻；周期不合理返回 0（不要发）
    int64_t tick(int64_t deadline, int64_t period) {
        if (period < 2000000 || period > 50000000 || deadline <= 0) {
            mPeriod = mHanded = 0;
            mPosts.clear();
            return 0;
        }
        // 换了刷新率：原来的相位没有意义，从头来
        if (llabs(period - mPeriod) > mPeriod / 50) {
            mPhase = 0;
            mSettled = mFar = 0;
            mHanded = 0;
            mPosts.clear();
        }
        mPeriod = period;
        mDeadline = deadline;
        adjust();
        if (mSettled) mPhase = wrap(mPhase + mTarget - mAim, mPeriod);
        mTarget = mAim;
        mPosts.clear();
        return deadline + mPhase;
    }

    // 留多少余量。下一次 tick 才换：那以前交的帧还是照原来的相位来的
    int64_t target() const { return mAim; }
    void aim(int64_t target) { mAim = target; }

    int64_t phase() const { return mPhase; }
    // 上一次 tick 量到的「最慢那一成帧」的余量；没量到是 -1
    int64_t margin() const { return mMargin; }

  private:
    static int64_t wrap(int64_t v, int64_t p) {  // → [-p/2, p/2)
        v %= p;
        if (v < 0) v += p;
        return v >= p / 2 ? v - p : v;
    }

    void adjust() {
        mMargin = -1;
        if (mPosts.size() < 20) return;  // 画面基本没动：没得量，也不用管
        const double turn = 2 * M_PI / mPeriod;
        double c = 0, s = 0;
        for (int64_t t : mPosts) {
            const double a = wrap(mDeadline - t, mPeriod) * turn;
            c += cos(a), s += sin(a);
        }
        // 余量是绕圈的（刚过期限 = 离下一个还有一整个周期），平均要按角度算。太散了（没有哪一刻明显多）就不动
        if (hypot(c, s) < 0.3 * mPosts.size()) return;
        const int64_t mean = llround(atan2(s, c) / turn);
        std::vector<int64_t> off;
        for (int64_t t : mPosts) off.push_back(wrap(mDeadline - t - mean, mPeriod));
        std::nth_element(off.begin(), off.begin() + off.size() / 10, off.end());
        const int64_t late = mean + off[off.size() / 10];
        mMargin = ((late % mPeriod) + mPeriod) % mPeriod;
        // 余量多了就让客户机晚一点（画面更新鲜），少了就早一点；往近的那边挪
        int64_t step = wrap(late - mTarget, mPeriod);
        // 停稳以后换了界面、换了游戏，差了一大截：连着三次都在同一边，才再一步到位一次
        mFar = llabs(step) <= kFar ? 0 : step > 0 ? std::max(mFar, 0) + 1 : std::min(mFar, 0) - 1;
        if (mSettled < 3) mSettled++;  // 刚开始：一步到位
        else if (abs(mFar) >= 3) mFar = 0;
        else step = std::clamp<int64_t>(step, -kStep, kStep);
        mPhase = wrap(mPhase + step, mPeriod);
    }

    static constexpr int64_t kStep = 200000;  // 每秒最多挪 0.2 毫秒，客户机感觉不到
    static constexpr int64_t kFar = 1500000;
    int64_t mTarget, mAim;
    int64_t mPeriod = 0, mDeadline = 0, mPhase = 0, mMargin = -1;
    int64_t mHanded = 0;  // 交出去了、还没画完的那一帧，0 = 没有
    int mSettled = 0, mFar = 0;  // mFar：连着几次差得远，正负是哪一边
    std::vector<int64_t> mPosts;
};

}  // namespace vmgfx
