// 一帧该哪一次刷新上屏（docs/refresh-rate.md §4「写明哪次刷新上屏」）。只有算术，不碰线程和系统接口。
//
// 手机的合成器一拍收一次。不写明的话，早到的帧赶上的是上一次收帧，和前一帧挤在一起，前一帧就白画了，后面还空一次。所以余量以前只敢留
// 3 毫秒。写明了（ASurfaceTransaction_setDesiredPresentTime），早到的被扣到该上的那一次才收，余量就能放大，盖住晚几毫秒的帧。
//
// 排法：一帧接一帧时各占一次刷新，挨着往后排；赶不上就排到赶得上的头一次。停过、或者本来就隔着几次刷新才来一帧的，照它离收帧多远
// 认是哪一次。最多比自己那次晚一次刷新，而且只在松手以后：晚了一帧，画面反正已经停了一次，后面的就都往后挪一格，从此手里多一帧备着
// （原来是后一帧把它盖掉，停一次还要跳一次）。这样攒满一拍，不用多重复一次画面。手指一按下就收回来。
#pragma once

#include <stdint.h>
#include <stdlib.h>

#include <algorithm>

namespace vmgfx {

class FrameSlot {
  public:
    enum Mode { kTight, kKeep, kGrow };  // 手指按着、按键：不多攒；已经攒着的留到下一个空档；松手以后：可以多攒一拍

    // 又有虚拟机连上了
    void restart() { *this = {}; }

    // 手机报了一次节奏。deadline + 整数个 period 是最晚交帧的时刻，真正收帧晚 bias（负的是早），收下以后 lead 上屏；margin 是要留的余量。
    // good = 客户机正跟着这个节奏、相位也量好了；不是就先不写
    void grid(int64_t now, int64_t deadline, int64_t period, int64_t lead, int64_t bias, int64_t margin, bool good) {
        if (llabs(period - mPeriod) > period / 50) mSeen = mEarly = mLate = 0, mLast = 0;
        if (mBroken && mStops < kStops && now - mStopped > kAgain) mBroken = false, mSeen = mEarly = mLate = 0;
        mAt = now, mDeadline = deadline, mPeriod = period, mLead = lead, mBias = bias, mMargin = margin;
        mGood = good && period >= 4000000 && period <= 34000000 && lead > 0 && lead <= 100000000;
    }

    // 正要交一帧：填什么时刻，0 = 不填（拿不准就和以前一样，到了就收）
    int64_t ask(int64_t now, Mode mode) {
        const int64_t gap = now - mPosted, last = mLast;
        mPosted = now, mLast = 0;
        if (!mGood || mBroken || now < mRest || now - mAt > kStale || mDeadline - now > kStale) return 0;
        // 收帧的时刻按次序编号：第 k 次是 mDeadline + mBias + k * mPeriod
        const int64_t edge = mDeadline + mBias;
        auto next = [&](int64_t t) { return up(t - edge, mPeriod); };
        const int64_t can = next(now + kSafe);                                          // 赶得上的头一次
        const int64_t own = std::max(can, next(now + mMargin - mPeriod * 2 / 5));         // 隔了一阵才来的，是这一次
        const int64_t most = std::max(can, next(now + mMargin - mPeriod / 10));           // 最早的那些帧也不会比这更晚
        const int64_t before = last ? (last - edge + (last > edge ? 1 : -1) * mPeriod / 2) / mPeriod : 0;
        const bool run = last && mRun >= 2 && can - before <= 4;
        int64_t k = run ? std::max(can, before + 1) : own;
        const int spare = run && (mode == kGrow || (mode == kKeep && mAhead));
        k = std::min(k, most + spare);
        if (last && before - can <= 2) k = std::max(k, before);  // 后交的不能排到先交的前面
        mAhead = k > most;
        mRun = gap < mPeriod * 3 / 2 ? std::min(mRun + 1, 4) : std::max(mRun - 2, 0);
        // 连着几帧都来得比手机说的快：多半是刷新率刚升上去，手机还没说。先不管，等它说
        mFast = gap < mPeriod * 7 / 10 ? mFast + 1 : 0;
        if (mFast >= 3 || k - can > 3) {
            mFast = 0, mRest = now + kPause;
            return 0;
        }
        mLast = edge + k * mPeriod;
        return mDeadline + k * mPeriod + mLead - mPeriod / 2;  // 差半个周期以内都认得出
    }

    // 填了 want 的那一帧，手机是 latch 收下的；done 是它画完的时刻，0 = 交出去时就画完了，负的 = 不知道。
    // 总不照着做就歇 10 秒再试，连着三回都这样就不再写；返回真 = 刚刚停下来
    bool took(int64_t want, int64_t latch, int64_t done) {
        if (mBroken || !mGood || latch <= 0) return false;
        const int64_t due = want + mPeriod / 2 - mLead + mBias, off = latch - due;
        if (done < 0 || done > due - kSafe) return false;  // 到点时显卡还没画完：手机收得晚不怪它
        if (++mSeen > 64) mSeen /= 2, mEarly /= 2, mLate /= 2, mStops = 0;  // 好好收了这么多帧，以前停过的不算了
        // 手机动画时收帧会早几毫秒，那不算：早一整拍、晚一整拍才是没照着做
        mEarly += off < -mPeriod * 3 / 4, mLate += off > mPeriod * 3 / 4;
        mBroken = (mEarly >= 6 && mEarly * 4 >= mSeen) || (mLate >= 24 && mLate * 4 >= mSeen * 3);
        if (mBroken) mStopped = mAt, mStops++;
        return mBroken;
    }
    bool broken() const { return mBroken; }
    bool over() const { return mBroken && mStops >= kStops; }  // 不再试了

  private:
    static int64_t up(int64_t v, int64_t p) { return v >= 0 ? (v + p - 1) / p : -(-v / p); }

    static constexpr int64_t kSafe = 500000;        // 交过去、收下来路上的
    static constexpr int64_t kStale = 2500000000;   // 平时一秒报一次。太久没报就是手机那边停了，或者画面没接着
    static constexpr int64_t kPause = 300000000;
    static constexpr int64_t kAgain = 10000000000;
    static constexpr int kStops = 3;
    int64_t mAt = 0, mDeadline = 0, mPeriod = 0, mLead = 0, mBias = 0, mMargin = 0;
    bool mGood = false, mBroken = false, mAhead = false;
    int64_t mPosted = 0, mLast = 0;  // 上一帧什么时候交的、排在哪一次收帧（没写是 0）
    int64_t mRest = 0;
    int mRun = 0, mFast = 0;               // 最近是不是一拍一帧；连着几帧来得太快
    int mSeen = 0, mEarly = 0, mLate = 0;  // 手机说了收帧时刻的，其中早了、晚了一拍以上的
    int64_t mStopped = 0;  // 上一次停下来的时候
    int mStops = 0;        // 连着停过几回
};

}  // namespace vmgfx
