// 客户机的屏幕刷新落在手机两次刷新之间的哪一刻（docs/refresh-rate.md「跟着手机的 vsync」）。只有算术，不碰线程和系统接口。
//
// App 每秒告诉渲染器一次：手机的一次 vsync、周期、赶上这次 vsync 最晚什么时候要交帧（期限）。客户机的 vsync 只要和手机同一个节奏
// 就不会慢慢错开，但还差一个相位：客户机从 vsync 到交帧要多久，随手机、随游戏都不一样，猜不准；猜晚了每帧都差一点赶不上，
// 比不对齐还差。所以量：每交一帧记一次它离下一个期限还有多久（余量），每秒把相位挪一点，让最慢的那一成帧也留 target 这么多。
// target 可以现场改（aim）：量过以后改的，下一次报时相位就跟着挪那么多，不用一秒 0.2 毫秒地走过去。
//
// 没人指定 target 时它自己定（v177，choose）。两头都会漏：晚了赶不上这一次收帧；太早了有的帧赶上的是上一次收帧，和前一帧挤在一起，
// 后面空一次。120 Hz 一个周期只有 8.3 毫秒，快慢帧之间就占去 3 到 6 毫秒，余量不是越多越好。所以拿最近几秒滑动里每一帧真正的时刻，
// 算「收帧早一点、晚一点各会漏几次」，挑漏得最少的。这和现在的相位无关，不会自己追自己。
// 帧上写明了哪次刷新上屏时（frameslot.h，ahead）没有「太早」这回事：不挑了，固定多留 4 毫秒。图层由渲染器一次画完时（early）每帧又早
// 两三毫秒，也记在余量里，不然下面会把客户机调晚，把它吃掉。这时余量可以超过一个周期：相位本来就是绕圈的，哪一次刷新由 frameslot.h 认。
// 期限是 App 问来的，手机真正收帧的时刻（latched）知道了就以它为准。
// 手机停着时会自己降刷新率，一碰又升回去（v174 的真机日志：94 下滑动里 8 下正赶上相位被清零，漏得多得多）。所以每种刷新率量好的相位
// 都留着，回来时接着用；只在换虚拟机时忘掉。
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
    // target = 0：自己定
    explicit VsyncPace(int64_t target = 0) : mTarget(target ? target : kUsual), mAim(mTarget), mFixed(target) {}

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

    // 手机的合成器收下了一帧。只有滑动时才问，别的时候没有
    void latched(int64_t at) {
        if (mPeriod && at > 0 && mLatches.size() < 512) mLatches.push_back(at);
    }

    // 又有虚拟机连上了：上一台量到的相位和它没关系，从头量
    void restart() {
        mKept.clear();
        mPeriod = mHanded = mBias = 0;
        mAhead = mEarly = mLoose = false;
        mGift = -1;
        if (!mFixed) mTarget = mAim = kUsual;
        forget(), mRecent.clear();
    }

    // 手机报了一次。返回该告诉客户机的 vsync 时刻；周期不合理返回 0（不要发）
    int64_t tick(int64_t deadline, int64_t period) {
        mTurn = kSame;
        if (period < 2000000 || period > 50000000 || deadline <= 0) {
            keep();
            mPeriod = mHanded = 0;
            forget();
            return 0;
        }
        // 换了刷新率：原来的相位对它没有意义。以前量过这一种就接着用，没有就从头来
        const bool turned = !near(period, mPeriod);
        if (turned) {
            turn(period);
            mHanded = 0;
            forget();
        }
        mPeriod = period;
        mDeadline = deadline;
        if (!mFixed && mAhead) {
            const int64_t gift = mEarly ? kEarly : 0;
            if (mGift >= 0) mTarget += gift - mGift;  // 帧变早、变晚了那么多，客户机的相位不动
            mGift = gift, mAim = kUsual + kMore + gift;
        } else mGift = -1;
        // 手指按下时会多问几次：没攒够一秒的帧先不算，免得一秒里挪好几步
        const bool early = !turned && deadline >= mMeasured && deadline - mMeasured < kEvery;
        mMargin = -1;
        if (!early) adjust(), mMeasured = deadline;
        if (!early || mTarget != mAim) mPosts.clear(), mLatches.clear();
        if (mSettled) mPhase = wrap(mPhase + mTarget - mAim, mPeriod);
        mTarget = mAim;
        return deadline + mPhase;
    }

    // 上一次 tick 换了刷新率没有：没换；换了，这一种没量过，从头量；换了，接着用以前量好的
    enum Turn { kSame, kFresh, kKnown };
    Turn turned() const { return mTurn; }
    int64_t period() const { return mPeriod; }  // 0 = 还没报过

    // 留多少余量。下一次 tick 才换：那以前交的帧还是照原来的相位来的
    int64_t target() const { return mAim; }
    bool fixed() const { return mFixed; }
    // 指定一个，连手机说的收帧时刻也不看，和 v176 一样；0 = 自己定
    void aim(int64_t target) {
        mFixed = target;
        mAim = target ? target : kUsual;
        mRecent.clear();
    }

    // 帧上写明了哪次刷新上屏没有。下一次 tick 起，写明了就多留一些，不写了就回到平常的
    void ahead(bool on) {
        if (mAhead && !on && !mFixed) mAim = kUsual;
        mAhead = on;
    }
    // 图层由渲染器一次画完：客户机少画一遍，帧早了两三毫秒
    void early(bool on) { mEarly = on; }
    // 相位量好了（头几次都是一步到位），帧也都跟着手机的节奏
    bool settled() const { return mPeriod && mSettled && !mLoose; }

    int64_t phase() const { return mPhase; }
    // 上一次 tick 量到的「最慢那一成帧」的余量；没量到是 -1
    int64_t margin() const { return mMargin; }
    // 手机真正收帧比 App 问来的期限晚多少（负的是早），0 = 还不知道
    int64_t bias() const { return mBias; }

  private:
    static int64_t wrap(int64_t v, int64_t p) {  // → [-p/2, p/2)
        v %= p;
        if (v < 0) v += p;
        return v >= p / 2 ? v - p : v;
    }

    void forget() { mPosts.clear(), mLatches.clear(); }

    struct Past {
        int64_t at;   // 离期限多久，去掉了当时的相位：相位怎么挪、隔多久，都还能比
        int64_t gap;  // 离前一帧多久，0 = 前一帧不挨着
    };
    // 量好的一种刷新率。target = 当时的余量目标：相位是照着它摆的，取出来时目标改过就要补上差
    struct Kept {
        int64_t period, phase, target, bias;
        int settled;
        int64_t gift;
        std::vector<Past> recent;  // 滑一两秒就停、一停就降刷新率：不留着的话永远攒不够
    };
    static bool near(int64_t a, int64_t b) { return llabs(a - b) <= b / 50; }
    // 换到另一种刷新率：先找它以前量好的，再把现在这种存起来（没量过的不存）。新的放最前面，放不下就去掉最久没用的
    void turn(int64_t period) {
        Kept found{0, 0, mFixed ? mTarget : kUsual, 0, 0, -1, {}};
        for (auto it = mKept.begin(); it != mKept.end(); ++it)
            if (near(period, it->period)) {
                found = *it;
                mKept.erase(it);
                break;
            }
        keep();
        mTurn = found.settled ? kKnown : kFresh;
        mPhase = found.phase, mSettled = found.settled, mTarget = found.target;  // tick() 接着把目标的差补上
        mBias = found.bias;
        mGift = found.gift;
        mRecent = std::move(found.recent);
        if (!mFixed) mAim = found.gift < 0 ? mTarget : kUsual;  // 自己定的，每种刷新率各是各的
        mLoose = false;
        mFar = 0;
    }
    void keep() {
        if (!mPeriod || !mSettled) return;
        mKept.insert(mKept.begin(), {mPeriod, mPhase, mTarget, mBias, mSettled, mGift, std::move(mRecent)});
        if (mKept.size() > kKept) mKept.pop_back();
        mSettled = 0, mRecent.clear();
    }

    // 绕圈的一堆数，从小往大第十分之一的那个。余量是绕圈的（刚过期限 = 离下一个还有一整个周期），平均要按角度算。
    // 太散了（没有哪一刻明显多）返回 false
    bool tenth(const std::vector<int64_t>& v, double tight, int64_t* out) const {
        const double turn = 2 * M_PI / mPeriod;
        double c = 0, s = 0;
        for (int64_t x : v) c += cos(x * turn), s += sin(x * turn);
        if (hypot(c, s) < tight * v.size()) return false;
        const int64_t mean = llround(atan2(s, c) / turn);
        std::vector<int64_t> off;
        for (int64_t x : v) off.push_back(wrap(x - mean, mPeriod));
        std::nth_element(off.begin(), off.begin() + off.size() / 10, off.end());
        *out = mean + off[off.size() / 10];
        return true;
    }

    void adjust() {
        std::vector<int64_t> v;
        for (int64_t t : mLatches) v.push_back(wrap(t - mDeadline, mPeriod));
        // 收帧是一格一格的，很齐；不齐就是哪里不对，不信它
        if (int64_t at; v.size() >= 20 && tenth(v, 0.9, &at)) mBias = wrap(at, mPeriod);
        const int64_t edge = mDeadline + (mFixed ? 0 : mBias);
        if (mPosts.size() < 20) return;  // 画面基本没动：没得量，也不用管
        v.clear();
        for (int64_t t : mPosts) v.push_back(wrap(edge - t, mPeriod));
        int64_t late;
        mLoose = !tenth(v, 0.3, &late);
        if (mLoose) return;
        mMargin = ((late % mPeriod) + mPeriod) % mPeriod;
        while (mAhead && mTarget - mMargin > mPeriod / 2) mMargin += mPeriod;  // 离目标最近的那个
        if (!mFixed) {
            for (size_t i = 0; i < mPosts.size(); i++) mRecent.push_back({wrap(mDeadline - mPosts[i] + mPhase, mPeriod), i ? mPosts[i] - mPosts[i - 1] : 0});
            if (mRecent.size() > kRecent) mRecent.erase(mRecent.begin(), mRecent.end() - kRecent);
        }
        // 余量多了就让客户机晚一点（画面更新鲜），少了就早一点；往近的那边挪
        int64_t step = wrap(late - mTarget, mPeriod);
        // 停稳以后换了界面、换了游戏，差了一大截：连着三次都在同一边，才再一步到位一次
        mFar = llabs(step) <= kFar ? 0 : step > 0 ? std::max(mFar, 0) + 1 : std::min(mFar, 0) - 1;
        if (mSettled < 3) mSettled++;  // 刚开始：一步到位
        else if (abs(mFar) >= 3) mFar = 0, mRecent.clear();
        else step = std::clamp<int64_t>(step, -kStep, kStep);
        mPhase = wrap(mPhase + step, mPeriod);
        if (!mFixed && !mAhead && mSettled >= 3 && mRecent.size() >= 200) choose();
    }

    // 余量留多少漏得最少。漏得明显少的，一次最多走半毫秒过去；不差什么就慢慢回到平常的
    void choose() {
        std::vector<int64_t> v;
        for (const Past& p : mRecent) v.push_back(p.at);
        int64_t slow;
        if (!tenth(v, 0.3, &slow)) return;
        // 余量是 aim 的话，最近这些帧一千次里漏几次：挨着交的两帧，中间空了一次收帧。前后 0.7 毫秒也算，免得贴着边
        auto cost = [&](int64_t aim) {
            int miss = 0;
            for (int64_t shift : {-700000, 0, 700000}) {
                int64_t last = 0;
                for (const Past& p : mRecent) {
                    const int64_t left = ((p.at - slow + aim + shift) % mPeriod + mPeriod) % mPeriod;  // 离收帧还有多久
                    if (p.gap > 0 && p.gap < 2 * mPeriod) miss += p.gap + left - last > mPeriod * 3 / 2;
                    last = left;
                }
            }
            return miss * 1000.0 / 3 / mRecent.size() + llabs(aim - kUsual) * 3e-6;  // 多留、少留 1 毫秒，至少要少漏千分之三
        };
        const double now = cost(mTarget);
        int64_t best = mTarget;
        double least = now;
        for (int64_t a = kLeast; a <= std::min(kMost, mPeriod * 3 / 4); a += 250000)
            if (const double c = cost(a); c < least) least = c, best = a;
        if (now - least > 5) mAim = mTarget + std::clamp<int64_t>(best - mTarget, -500000, 500000);
        else if (const int64_t back = mTarget + std::clamp<int64_t>(kUsual - mTarget, -100000, 100000); cost(back) <= now) mAim = back;
    }

    static constexpr int64_t kStep = 200000;  // 每秒最多挪 0.2 毫秒，客户机感觉不到
    static constexpr int64_t kFar = 1500000;
    static constexpr int64_t kEvery = 900000000;  // 至少隔这么久才量一次；App 平时每秒报一次
    static constexpr size_t kKept = 4;
    static constexpr int64_t kUsual = 3000000, kLeast = 1500000, kMost = 6000000;  // 自己定时：平常的、最少、最多
    static constexpr int64_t kMore = 4000000;  // 写明哪次刷新上屏时再多留这么多
    static constexpr int64_t kEarly = 2500000;
    static constexpr size_t kRecent = 720;  // 120 Hz 的六秒
    int64_t mTarget, mAim;
    bool mFixed;                 // target 是别人指定的
    bool mAhead = false, mEarly = false, mLoose = false;  // 写明哪次刷新上屏；图层由渲染器画；上一次量的时候帧太散，没跟着手机
    int64_t mGift = -1;          // mTarget 里为 mEarly 多留的，-1 = 没写明哪次刷新上屏
    int64_t mBias = 0;
    int64_t mPeriod = 0, mDeadline = 0, mPhase = 0, mMargin = -1;
    int64_t mHanded = 0;  // 交出去了、还没画完的那一帧，0 = 没有
    int mSettled = 0, mFar = 0;  // mFar：连着几次差得远，正负是哪一边
    int64_t mMeasured = 0;       // 上一次量是哪个期限
    Turn mTurn = kSame;
    std::vector<int64_t> mPosts, mLatches;
    std::vector<Past> mRecent;
    std::vector<Kept> mKept;
};

}  // namespace vmgfx
