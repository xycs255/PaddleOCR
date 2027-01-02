#include "mediadec.h"

#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <unistd.h>

#include <algorithm>
#include <thread>

namespace vmmedia {
namespace {

constexpr uint32_t kMsgBlock = 8, kMsgMedia = 11;
constexpr int kAhead = 8;             // 欠到这么多就一定要往外还：框架最多压 12 份
constexpr int kMaxWorkers = 32;       // 一个组件最多开 4 个、四种格式；卡住没走的也算
constexpr size_t kQueue = 16, kQueueBytes = 32u << 20;
constexpr size_t kHistPackets = 600, kHistBytes = 16u << 20;
constexpr int64_t kLiveBytes = 256ll << 20;  // 全部解码器手上的码流
constexpr int kNoResource = 1100;            // AMEDIACODEC_ERROR_INSUFFICIENT_RESOURCE

int64_t usSince(Clock::time_point t) { return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - t).count(); }
std::chrono::milliseconds ms(int n) { return std::chrono::milliseconds(n); }

}  // namespace

struct Stats {
    uint32_t opened = 0, hw = 0, sw = 0, none = 0, restart = 0, failrun = 0;
    uint64_t frames = 0, standin = 0, late = 0, in = 0, out = 0, skip = 0;
    uint64_t decodeUs = 0, decodeN = 0, getUs = 0, getN = 0, getMax = 0;
    std::string why;
};

struct PaintTask {
    PicRef pic;
    std::shared_ptr<Target> to;
    int w, h;
    bool done = false;
    std::shared_ptr<Fence> fence;
};

// 所有线程都拿着它：卡住的线程可能比服务、比这台虚拟机活得久
struct Hub : std::enable_shared_from_this<Hub> {
    Hooks hooks;
    Times times;
    std::atomic<int> threads{0}, workers{0};
    std::atomic<int64_t> packetBytes{0}, waitingBytes{0};

    std::mutex lock;
    std::condition_variable cv;
    Names names[kCodecs];
    Stats stats[kCodecs];
    int dry[kCodecs] = {};  // 接着几段硬件的一张没出、换软件的才出：够两段以后直接用软件的，不然每段开头都白等几秒
    uint64_t undrawn = 0;
    int drew = 0;  // 0 还没画过，1 显卡，2 CPU
    uint32_t codecs = 0;
    int closing = 0;  // 正在停的解码器
    bool connected = false;
    std::map<const void*, std::pair<uint32_t, Spec>> open;
    std::string livePath;

    // CPU 那条路：这台虚拟机的缓冲底不是 AHB，或者（整个进程）显卡画不成
    std::atomic<bool> cpuGuest{false}, cpuAlways{false};
    std::atomic<int> badPaints{0};

    std::mutex paintLock;
    std::condition_variable paintCv;
    std::deque<std::shared_ptr<PaintTask>> paints;
    bool painting = false;

    void say(const char* fmt, ...) __attribute__((format(printf, 2, 3))) {
        char b[700];
        const int k = snprintf(b, sizeof(b), "视频解码：");
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(b + k, sizeof(b) - k, fmt, ap);
        va_end(ap);
        hooks.log(b);
    }
    // 拿着 lock：一台虚拟机的账从头记
    void zero() {
        for (uint32_t i = 0; i < kCodecs; i++) stats[i] = {}, dry[i] = 0;
        codecs = 0, undrawn = 0, drew = 0;
        cpuGuest = false;
    }
    template <class F> void count(uint32_t codec, F f) {
        std::lock_guard<std::mutex> l(lock);
        f(stats[codec]);
    }
    void spawn(std::function<void()> f) {
        threads++;
        std::thread([self = shared_from_this(), f = std::move(f)]() mutable {
            f();
            f = nullptr;
            std::lock_guard<std::mutex> l(self->lock);
            self->threads--;
            self->cv.notify_all();
        }).detach();
    }
    // 拿着 lock
    void liveLocked() {
        if (livePath.empty()) return;
        if (open.empty()) {
            unlink(livePath.c_str());
            return;
        }
        if (FILE* f = fopen(livePath.c_str(), "we")) {
            for (auto& [k, v] : open) fprintf(f, "%s ", v.second.name.c_str());
            fputs("\n", f);
            fclose(f);
        }
    }

    std::shared_ptr<PaintTask> paint(PicRef pic, std::shared_ptr<Target> to, int w, int h) {
        auto t = std::make_shared<PaintTask>();
        t->pic = std::move(pic), t->to = std::move(to), t->w = w, t->h = h;
        std::lock_guard<std::mutex> l(paintLock);
        paints.push_back(t);
        if (!painting) painting = true, spawn([self = shared_from_this()] { self->paintLoop(); });
        paintCv.notify_all();
        return t;
    }
    void paintLoop() {
        std::string why;
        std::unique_ptr<Canvas> canvas = hooks.canvas(&why);
        if (!canvas) {
            cpuAlways = true;
            say("手机的显卡画不了（%s），改成用处理器搬", why.c_str());
        }
        std::unique_lock<std::mutex> l(paintLock);
        for (;;) {
            if (paints.empty()) {
                if (!canvas || paintCv.wait_for(l, ms(times.idle)) == std::cv_status::timeout) {
                    l.unlock();
                    bool used;
                    {
                        std::lock_guard<std::mutex> g(lock);
                        used = !open.empty();
                    }
                    l.lock();
                    if (paints.empty() && (!canvas || !used)) break;
                }
                continue;
            }
            auto t = paints.front();
            paints.pop_front();
            l.unlock();
            std::shared_ptr<Fence> f = canvas ? canvas->draw(t->pic.get(), t->to.get(), t->w, t->h) : nullptr;
            l.lock();
            t->fence = std::move(f);
            t->done = true;
            paintCv.notify_all();
            l.unlock();
            t.reset();  // 可能是最后一个拿着图的，别拿着锁放
            l.lock();
        }
        painting = false;  // 还拿着锁：再来的会另起一条
        l.unlock();
        canvas.reset();
    }
};

namespace {

struct Packet {
    std::shared_ptr<Hub> hub;
    std::unique_ptr<uint8_t[]> p;
    size_t n = 0;
    int64_t ts = 0;
    bool config = false;
    Scan scan;
    Packet(std::shared_ptr<Hub> h, size_t size) : hub(std::move(h)), p(new uint8_t[size]), n(size) { hub->packetBytes += n; }
    ~Packet() { hub->packetBytes -= n; }
    Packet(const Packet&) = delete;
};
using PacketRef = std::shared_ptr<Packet>;

struct Job {
    uint32_t id = 0;
    uint64_t gen = 0;
    Call c{};
    PacketRef data;
    Clock::time_point at;
};

// A 线程和它的解码器共用的锁
struct Core {
    std::mutex m;
    std::condition_variable cv;
    bool stop = false;
    std::deque<Job> jobs;
};

// 一个手机解码器，连同它的 B 线程
struct Engine : Sink, std::enable_shared_from_this<Engine> {
    struct In {
        enum What { kPacket, kFlush, kEos } what;
        PacketRef packet;
    };
    std::shared_ptr<Hub> hub;
    std::shared_ptr<Core> core;
    const Spec spec;
    // 下面的都归 core->m
    std::deque<In> in;
    size_t inBytes = 0;
    std::deque<PicRef> out;
    std::map<int64_t, Clock::time_point> fedAt;
    uint64_t taken = 0, outs = 0, useful = 0, decodeUs = 0, decodeN = 0;
    int epoch = 0, decoding = 0;  // flush 一次加一；decoding = 解码器那边到了第几次
    bool space = false, ready = false, failed = false, eos = false, quit = false;
    int code = 0;
    std::string why;
    bool leaving = false, gone = false;  // 归 hub->lock：算在 closing 里；已经停干净了

    Engine(std::shared_ptr<Hub> h, std::shared_ptr<Core> c, Spec s) : hub(std::move(h)), core(std::move(c)), spec(std::move(s)) {}

    // 不要它的那一刻就算「正在停」：等它自己的线程醒来才算的话，接着开的那个看不见它，手机只给一个的时候会说不够
    void leave() {
        std::lock_guard<std::mutex> l(hub->lock);
        if (leaving || gone) return;
        leaving = true;
        hub->closing++;
        hub->cv.notify_all();
    }
    void onInput() override {
        std::lock_guard<std::mutex> l(core->m);
        space = true;
        core->cv.notify_all();
    }
    void onPicture(PicRef p) override {
        std::lock_guard<std::mutex> l(core->m);
        if (quit || decoding != epoch) return;  // p 在放了锁以后才析构
        if (auto t = fedAt.find(p->ts); t != fedAt.end()) decodeUs += usSince(t->second), decodeN++, fedAt.erase(t);
        outs++;
        out.push_back(std::move(p));
        core->cv.notify_all();
    }
    void onEos() override {
        std::lock_guard<std::mutex> l(core->m);
        if (decoding == epoch) eos = true;
        core->cv.notify_all();
    }
    void onError(int c, const std::string& w) override {
        std::lock_guard<std::mutex> l(core->m);
        if (!failed) failed = true, code = c, why = w;
        core->cv.notify_all();
    }

    void push(In::What what, PacketRef p) {
        std::lock_guard<std::mutex> l(core->m);
        if (p) {
            inBytes += p->n;
            if (!p->config && p->scan.picture) {
                if (fedAt.size() > 128) fedAt.clear();
                fedAt[p->ts] = Clock::now();
            }
        }
        in.push_back({what, std::move(p)});
        core->cv.notify_all();
    }
    // 还没交进去的、解好没取的都不要了
    void flush() {
        std::deque<In> a;
        std::deque<PicRef> b;
        std::lock_guard<std::mutex> l(core->m);
        a.swap(in), b.swap(out);
        inBytes = 0, eos = false, epoch++;
        fedAt.clear();
        in.push_back({In::kFlush, nullptr});
        core->cv.notify_all();
        // a、b 先声明，所以比锁晚析构
    }

    void run() {
        {
            std::unique_lock<std::mutex> l(hub->lock);  // 上一个还没停好就建，有的手机会说不够
            hub->cv.wait_for(l, ms(hub->times.closing), [&] { return hub->closing == 0 || leaving; });
        }
        int c = 0;
        std::string w;
        std::unique_ptr<Decoder> d;
        bool go;
        {
            std::lock_guard<std::mutex> l(core->m);
            go = !quit;
        }
        if (go) {
            d = hub->hooks.open(spec, shared_from_this(), &c, &w);
            if (!d) onError(c ? c : -1, w.empty() ? "建不出来" : w);
        }
        if (d) {
            std::lock_guard<std::mutex> g(hub->lock);
            Stats& s = hub->stats[spec.codec];
            (spec.hardware ? s.hw : s.sw)++;
            hub->open[this] = {spec.codec, spec};
            hub->liveLocked();
        }
        std::unique_lock<std::mutex> l(core->m);
        ready = d != nullptr;
        space = true;
        core->cv.notify_all();
        while (d && !quit && !failed) {
            if (in.empty() || (in.front().what != In::kFlush && !space)) {
                core->cv.wait(l);
                continue;
            }
            In one = in.front();
            const int at = epoch;
            space = false;
            l.unlock();
            int r = 1;
            if (one.what == In::kFlush) r = d->flush() ? 1 : -1;
            else if (one.what == In::kEos) r = d->queue(nullptr, 0, 0, false, true);
            else r = d->queue(one.packet->p.get(), one.packet->n, one.packet->ts, one.packet->config, false);
            l.lock();
            if (r < 0) {
                if (!failed) failed = true, code = r, why = one.what == In::kFlush ? "清空不成" : "收不下这一包";
                core->cv.notify_all();
                break;
            }
            if (r == 0) continue;
            space = true;
            if (one.what == In::kFlush) {
                // 队里的第一个还是它，除非又 flush 了一次，或者 drop() 把整队拿走了（清空要好几毫秒，换大小正好撞上）
                if (at == epoch && !in.empty()) in.pop_front();
                decoding = at;
            } else if (at == epoch && !in.empty()) {
                if (one.packet) inBytes -= one.packet->n;
                in.pop_front();
                taken++;
            }
            core->cv.notify_all();
        }
        l.unlock();
        if (d) leave(), d.reset();
        std::lock_guard<std::mutex> g(hub->lock);
        gone = true;
        if (leaving) hub->closing--;
        if (hub->open.erase(this)) hub->liveLocked();
        hub->cv.notify_all();
    }
};

struct Owe { uint64_t pts; int64_t ts; };
struct Give { uint64_t pts; PicRef pic; };  // pic 空 = 替身

class Worker : public std::enable_shared_from_this<Worker> {
  public:
    Worker(std::shared_ptr<Hub> hub, std::function<void()> jobDone) : mHub(std::move(hub)), mCore(std::make_shared<Core>()), mJobDone(std::move(jobDone)) {}
    void start() {
        mHub->workers++;
        mHub->spawn([self = shared_from_this()] {
            self->loop();
            self->mHub->workers--;
        });
    }
    void give(Job j) {
        std::lock_guard<std::mutex> l(mCore->m);
        mCore->jobs.push_back(std::move(j));
        mCore->cv.notify_all();
    }
    void stop() {
        std::lock_guard<std::mutex> l(mCore->m);
        mCore->stop = true;
        mCore->cv.notify_all();
    }

  private:
    const Times& t() const { return mHub->times; }
    bool vpx() const { return isVpx(mCodec); }
    bool cpu() const { return mVersion == kVersionCpu || mHub->cpuGuest || mHub->cpuAlways; }

    void loop() {
        for (;;) {
            Job j;
            {
                std::unique_lock<std::mutex> l(mCore->m);
                while (!mCore->stop && mCore->jobs.empty()) {
                    if (mOpen || !mEngine) {
                        mCore->cv.wait(l);
                    } else if (mCore->cv.wait_until(l, mWarmUntil) == std::cv_status::timeout && mCore->jobs.empty()) {
                        l.unlock();
                        drop();
                        l.lock();
                    }
                }
                if (mCore->stop) break;
                j = std::move(mCore->jobs.front());
                mCore->jobs.pop_front();
            }
            mJob = &j;
            mResized = false;
            const Ret r = run(j);
            reply(j, r);
            if (mResized) follow();
            mJob = nullptr;
            mJobDone();
        }
        endRun();
        drop();
        std::deque<Job> rest;
        {
            std::lock_guard<std::mutex> l(mCore->m);
            rest.swap(mCore->jobs);
        }
        for (size_t i = 0; i < rest.size(); i++) mJobDone();
    }

    void reply(const Job& j, const Ret& ret) {
        Reply r{kReply, 0, ret};
        mHub->hooks.send(j.gen, j.id, kMsgMedia, &r, sizeof(r));
    }

    Ret run(Job& j) {
        const Call& c = j.c;
        const Ret no = none(c.codec, c.op, c.size);
        if (c.op == kInit) return init(c);
        if (!mOpen || c.codec != mCodec || c.p[0] != mHandle) return no;
        switch (c.op) {
            case kDestroy:
                destroy();
                return no;
            case kDecode:
                decode(j);
                return no;
            case kGetImage: {
                const auto t0 = Clock::now();
                const Ret r = vpx() ? getVpx(c) : getNal(c);
                const uint64_t us = usSince(t0);
                mHub->count(mCodec, [&](Stats& s) { s.getUs += us, s.getN++, s.getMax = std::max(s.getMax, us); });
                return r;
            }
            case kFlush:
                if (!vpx()) mFlushed = true;
                return no;
            case kReset: {
                if (vpx() || !sidesOk(c.p[1], c.p[2])) return no;
                const uint64_t h = mHandle;
                const int version = mVersion;
                destroy();
                begin(c.codec, version, (int)c.p[1], (int)c.p[2]);
                mHandle = h;
                Ret r{};
                r.v[0] = h;
                return r;
            }
            case kMeta:
                mMeta = fromC2(c.p[2], c.p[3], c.p[4]);
                return no;
        }
        return no;
    }

    Ret init(const Call& c) {
        const uint64_t version = c.p[isVpx(c.codec) ? 1 : 0];
        if (version != kVersionCpu && version != kVersionGpu) return none(c.codec, c.op, 0);
        if (!isVpx(c.codec) && !sidesOk(c.p[1], c.p[2])) return none(c.codec, c.op, 0);
        if (mOpen) destroy();
        begin(c.codec, (int)version, isVpx(c.codec) ? 0 : (int)c.p[1], isVpx(c.codec) ? 0 : (int)c.p[2]);
        Ret r{};
        if (vpx()) mHandle = c.p[0];
        else r.v[0] = mHandle = ++mHandles;  // 不是指针
        return r;
    }

    // 手机的解码器等第一包来了才建：那时才知道 VP9 有多大、容器里写的颜色是什么
    void begin(uint32_t codec, int version, int w, int h) {
        const bool same = mEngine && codec == mCodec && version == mVersion && w == mW && h == mH && mEngine->spec.cpu == cpu();
        mCodec = codec, mVersion = version, mW = w, mH = h;
        mOpen = true;
        if (!same) {
            drop();
            {
                std::lock_guard<std::mutex> l(mHub->lock);
                mSoft = mHub->dry[codec] >= 2 && !mHub->names[codec].sw.empty();
            }
            mDead = mWaitKey = false;
            mFails = 0;
            if (mParamCodec != codec) mParams.clear();
        }
        mParamCodec = codec;
        mRun = {};
        mRun.began = Clock::now();
        mHub->count(codec, [](Stats& s) { s.opened++; });
        clear();
    }

    void clear() {
        mOwe.clear(), mGive.clear(), mFresh.clear(), mHist.clear();
        mHistBytes = 0;
        mHistOk = mFlushed = mDrain = mNewPacket = mOwnShown = mVpxSeek = false;
        mNeedParams = true;
        mVain = 0, mFedSince = 0, mTired = 0, mSinceStart = 0, mBehind = 0;
        mOwnTs = mShownTs = -1;
        mLast.reset();
        if (mEngine) {
            std::lock_guard<std::mutex> l(mCore->m);
            mOutsSeen = mEngine->outs;
        }
    }

    // 跳进度时客户机总是拆了再建，所以先清空、留一会儿
    void destroy() {
        endRun();
        mOpen = false;
        clear();
        if (mEngine) mEngine->flush();
        mWarmUntil = Clock::now() + ms(t().warm);
    }

    void drop() {
        if (!mEngine) return;
        mEngine->leave();
        std::deque<PicRef> out;
        std::deque<Engine::In> in;
        {
            std::lock_guard<std::mutex> l(mCore->m);
            mEngine->quit = true;
            out.swap(mEngine->out), in.swap(mEngine->in);
            mCore->cv.notify_all();
            bank();
        }
        mEngine.reset();
    }
    // 拿着 mCore->m：解一帧多久记到总账上
    void bank() {
        mBankUs += mEngine->decodeUs, mBankN += mEngine->decodeN;
        mEngine->decodeUs = mEngine->decodeN = 0;
    }
    void bankOut() {
        if (mEngine) {
            std::lock_guard<std::mutex> l(mCore->m);
            bank();
        }
        if (mBankN) mHub->count(mCodec, [&](Stats& s) { s.decodeUs += mBankUs, s.decodeN += mBankN; });
        mBankUs = mBankN = 0;
    }

    void endRun() {
        bankOut();
        if (!mOpen || mRun.ended) return;
        mRun.ended = true;
        if (!mRun.pictures && mRun.fed >= 8 && Clock::now() - mRun.firstFed > ms(1000)) fruitless();
        if (mRun.fed)
            mHub->say("%s 关了，收 %llu 包、出 %llu 张、补 %llu 张、跳过 %llu 张，用了 %.1f 秒", codecTitle(mCodec), (unsigned long long)mRun.fed, (unsigned long long)mRun.pictures,
                      (unsigned long long)mRun.standins, (unsigned long long)mRun.skips, usSince(mRun.began) / 1e6);
    }
    void fruitless() {
        if (mRun.counted) return;
        mRun.counted = true;
        mHub->count(mCodec, [](Stats& s) { s.failrun++; });
    }

    // ---- 解码器：硬件 → 手机的软件 → 没有 ----
    void openEngine() {
        while (!mDead) {
            Names n;
            {
                std::lock_guard<std::mutex> l(mHub->lock);
                n = mHub->names[mCodec];
            }
            Spec s;
            s.codec = mCodec;
            s.name = mSoft ? n.sw : n.hw;
            s.hardware = !mSoft;
            s.lowLatency = !mSoft && n.lowLatency;
            s.cpu = cpu();
            s.w = vpx() ? (mKeyW ? mKeyW : 1920) : mW, s.h = vpx() ? (mKeyW ? mKeyH : 1080) : mH;
            s.color = mMeta;
            s.fast = !mSoft && !mFails;
            mTryW = s.w, mTryH = s.h;
            if (s.name.empty()) {
                nextStage();
                continue;
            }
            mEngine = std::make_shared<Engine>(mHub, mCore, s);
            mHub->spawn([e = mEngine] { e->run(); });
            mOutsSeen = 0, mVain = 0, mFedSince = 0, mTired = 0, mSinceStart = 0, mBehind = 0;
            mNeedParams = true;
            say("%s %d×%d 用%s %s%s", codecTitle(mCodec), s.w, s.h, mSoft ? "手机的软件解码器" : "硬件解码器", s.name.c_str(), s.cpu ? "，用处理器搬画面" : "");
            return;
        }
    }
    void nextStage() {
        if (!mSoft) {
            mSoft = true;
            mRun.hwDry = !mRun.pictures && mLastCode != kNoResource && std::min(mTryW, mTryH) >= 240 && mTryW * mTryH <= 1920 * 1088;  // 太小、太大的硬件本来就可能不收，不说明别的
            return;
        }
        mDead = true;
        if (!mRun.pictures) fruitless();
        mHub->count(mCodec, [](Stats& s) { s.none++; });
        say("%s 手机的硬件、软件解码器都用不了，这一段没有画面", codecTitle(mCodec));
    }
    template <class... A> void say(const char* fmt, A... a) {
        if (mRun.lines++ < 8) mHub->say(fmt, a...);
    }

    void recover(int code, const std::string& why, bool built) {
        const auto now = Clock::now();
        const bool again = mFails && now - mLastFail < ms(t().again);
        mFails++, mLastFail = now, mLastCode = code;
        say("%s 出错（%d %s）", codecTitle(mCodec), code, why.c_str());
        mHub->count(mCodec, [&](Stats& s) { s.why = (mSoft ? "软件：" : "硬件：") + why + "（" + std::to_string(code) + "）"; });
        drop();
        if (!built || again || code == kNoResource) nextStage();
        reopen();
    }

    // 换了一个解码器：从上个关键帧起重新交一遍
    void reopen() {
        if (!mDead) openEngine();
        if (mDead) return;
        mHub->count(mCodec, [](Stats& s) { s.restart++; });
        if (mHist.empty() && !mRun.fed) return;
        if (!mHistOk) {
            mWaitKey = true, mSkipped = 0;
            lose();
            return;
        }
        feedParams();
        for (auto& p : mHist) mEngine->push(Engine::In::kPacket, p);
        if (mDrain) mEngine->push(Engine::In::kEos, nullptr);
    }

    // 欠着的都不会来了：按先后各补一张
    void lose() {
        std::sort(mOwe.begin(), mOwe.end(), [](const Owe& a, const Owe& b) { return a.pts < b.pts; });
        for (auto& o : mOwe) mGive.push_back({o.pts, nullptr});
        mOwe.clear();
        mOwnTs = -1;
    }

    // 坏了没有；坏了就换。画不成、要换成 CPU 的也在这里
    void check() {
        if (!mEngine || mDead) return;
        bool failed, built;
        int code = 0;
        std::string why;
        {
            std::lock_guard<std::mutex> l(mCore->m);
            failed = mEngine->failed, built = mEngine->ready;
            code = mEngine->code, why = mEngine->why;
            if (mEngine->outs != mOutsSeen) mOutsSeen = mEngine->outs, mVain = 0, mFedSince = 0;
        }
        // 还在建的多等一会儿
        const bool vain = mVain >= (built ? t().stall : 3 * t().stall) && mFedSince >= kAhead;
        const bool many = built && mFedSince >= 30 && Clock::now() - mFedFrom > ms(t().stall * 4 / 3);
        if (!failed && (vain || many)) failed = true, code = -2, why = "一直不出图";
        if (failed) return recover(code, why, built);
        if (mEngine->spec.cpu != cpu()) {
            say("%s 换一种出图的办法，重开解码器", codecTitle(mCodec));
            drop();
            reopen();
        }
    }

    // ---- 交码流 ----
    void feedParams() {
        mNeedParams = false;
        for (auto& [type, v] : mParams) {
            auto p = std::make_shared<Packet>(mHub, v.size());
            memcpy(p->p.get(), v.data(), v.size());
            p->config = true;
            mEngine->push(Engine::In::kPacket, p);
        }
    }

    void decode(Job& j) {
        const PacketRef p = std::move(j.data);
        std::vector<std::pair<int, std::vector<uint8_t>>> params;
        Scan& s = p->scan;
        s = mCodec == kVp9 ? scanVp9(p->p.get(), p->n) : mCodec == kVp8 ? scanVp8(p->p.get(), p->n) : scanNals(mCodec, p->p.get(), p->n, &params);
        p->config = !vpx() && s.params && !s.picture;
        if (s.w) mKeyW = s.w, mKeyH = s.h;
        if (s.reorder >= 0) mReorder = std::min(s.reorder, kAhead - 1);  // 有的编码器照缓冲的最大张数写（16）：照它等，框架先停了
        for (auto& [type, v] : params) {
            bool first = true;
            for (auto& q : params)
                if (&q.second == &v) break;
                else if (q.first == type) first = false;
            auto& keep = mParams[type];
            if (first) keep.clear();
            if (keep.size() + v.size() <= 65536) keep.insert(keep.end(), v.begin(), v.end());
        }

        if (mDrain || mFlushed || (mVpxSeek && s.key)) {  // 放完以后、跳进度以后又来了
            if (mFlushed) mOwe.clear(), mGive.clear();
            lose();
            restartStream();
        }
        mVpxSeek = false;
        check();

        if (vpx()) {
            p->ts = ++mSeq * 33333;
            mPriv = j.c.p[3];
            mNewPacket = true;
            mOwnShown = s.picture;
            mOwnTs = s.picture ? p->ts : -1;
        } else {
            p->ts = (int64_t)(j.c.p[3] & INT64_MAX);
            for (bool hit = true; hit;) {
                hit = false;
                for (auto& o : mOwe)
                    if (o.ts == p->ts) p->ts++, hit = true;
            }
            // 应用没标明「这是参数」就交的参数集、单独的 SEI：组件也等着它的号，不还就一直占着一个位置，攒够 12 个画面定住。标明了的组件给的号是 0
            if (s.picture || j.c.p[3]) mOwe.push_back({j.c.p[3], p->ts});
            mOwnShown = s.picture;
            if (mOwe.size() > 256) mGive.push_back({mOwe.front().pts, nullptr}), mOwe.erase(mOwe.begin());
        }
        if (s.picture || vpx()) {
            if (!mRun.fed++) mRun.firstFed = Clock::now();
            mHub->count(mCodec, [](Stats& s) { s.in++; });
        }
        if (mDead) return lost();

        if (s.key) mHist.clear(), mHistBytes = 0, mHistOk = true;
        if (mHistOk && !p->config) {
            mHist.push_back(p), mHistBytes += p->n;
            if (mHist.size() > kHistPackets || mHistBytes > kHistBytes) mHist.clear(), mHistBytes = 0, mHistOk = false;
        }
        if (mWaitKey && !s.key && s.picture && ++mSkipped < 120) return lost();  // 没有关键帧，交给新开的也解不出来
        if (s.picture) mWaitKey = false;

        if (!mEngine) openEngine();
        if (mDead) return lost();
        if (mNeedParams) {
            if (std::any_of(params.begin(), params.end(), [&](auto& q) { return q.first == (mCodec == kAvc ? 7 : 33); })) mNeedParams = false;  // 客户机自己又发了
            else feedParams();
        }
        bool stuck = false;
        {
            std::unique_lock<std::mutex> l(mCore->m);
            auto full = [&] { return mEngine->in.size() >= kQueue || mEngine->inBytes + p->n > kQueueBytes; };
            const uint64_t was = mEngine->taken;
            if (!mCore->stop && !mEngine->failed && mEngine->ready && full()) {
                mCore->cv.wait_until(l, until(t().space), [&] { return mCore->stop || mEngine->failed || !full(); });
                stuck = !mCore->stop && !mEngine->failed && full() && mEngine->taken == was;  // 在动就照样排着
            }
        }
        if (stuck) return recover(-3, "一直不收码流", true);  // 这一包在 mHist 里，会一起重交；没有关键帧的等下一个
        if (s.picture && !mFedSince++) mFedFrom = Clock::now();
        mEngine->push(Engine::In::kPacket, p);
    }
    // 这一包不交给手机
    void lost() {
        if (vpx()) mOwnTs = -1;
        else if (!mDead) lose();
    }
    void restartStream() {
        mDrain = mFlushed = false;
        mHist.clear(), mHistBytes = 0, mHistOk = false;
        mFresh.clear();
        mNeedParams = true;
        mVain = 0, mFedSince = 0, mTired = 0, mSinceStart = 0, mBehind = 0;
        if (mEngine) mEngine->flush();
    }

    Clock::time_point until(int n) const { return std::min(Clock::now() + ms(n), mJob->at + ms(t().job)); }

    // 取一张；没有就等到 n 毫秒。*ended = 都出完了
    PicRef next(int n, bool* ended) {
        *ended = false;
        if (!mEngine || mDead) return nullptr;
        const auto t0 = Clock::now();
        PicRef p;
        {
            std::unique_lock<std::mutex> l(mCore->m);
            auto any = [&] { return mCore->stop || mEngine->failed || mEngine->eos || !mEngine->out.empty(); };
            if (n > 0) mCore->cv.wait_until(l, until(n), any);
            if (!mEngine->out.empty()) p = std::move(mEngine->out.front()), mEngine->out.pop_front();
            else *ended = mEngine->eos;
        }
        if (p) {
            mVain = 0, mFedSince = 0;
            mRun.pictures++, mSinceStart++;
            mHub->count(mCodec, [&](Stats& s) {
                s.out++, s.failrun = 0;
                int& dry = mHub->dry[mCodec];
                if (!mSoft) dry = 0;
                else if (mRun.hwDry) dry++;
            });
            if (mSoft) mRun.hwDry = false;
        } else if (n > 0) {
            mVain += (int)(usSince(t0) / 1000) + 1;
        }
        return p;
    }

    // ---- H.264、HEVC ----
    void sortIn(PicRef p) {
        const auto at = std::find_if(mOwe.begin(), mOwe.end(), [&](const Owe& o) { return o.ts == p->ts; });
        if (at == mOwe.end()) {  // 已经补过了，或者是重新交出来的
            skipped();
            if (!mLast || p->ts > mLast->ts) mLast = std::move(p);  // 来晚了的拿来当下一张替身，不然一直晚的时候画面不动
            return;
        }
        mBehind = 0;
        const uint64_t pts = at->pts;
        // 比它早交、又该比它先放的，手机已经丢了
        std::vector<Owe> gone;
        for (auto o = mOwe.begin(); o != at; ++o)
            if (o->pts < pts) gone.push_back(*o);
        std::sort(gone.begin(), gone.end(), [](const Owe& a, const Owe& b) { return a.pts < b.pts; });
        for (auto& o : gone) mGive.push_back({o.pts, nullptr});
        mGive.push_back({pts, std::move(p)});
        std::vector<Owe> left;
        for (auto o = mOwe.begin(); o != mOwe.end(); ++o)
            if (o != at && !(o < at && o->pts < pts)) left.push_back(*o);
        mOwe.swap(left);
    }
    void skipped() {
        mRun.skips++;
        mHub->count(mCodec, [](Stats& s) { s.skip++; });
    }
    void standinOldest() {
        const auto at = std::min_element(mOwe.begin(), mOwe.end(), [](const Owe& a, const Owe& b) { return a.pts < b.pts; });
        mGive.push_back({at->pts, nullptr});
        mOwe.erase(at);
    }

    Ret getNal(const Call& c) {
        const Ret no = none(mCodec, kGetImage, 0);
        const int id = (int32_t)c.p[2];
        if (mFlushed) {
            mFlushed = false;
            if (mVersion == kVersionGpu && id <= 0) {  // 跳进度
                mOwe.clear(), mGive.clear();
                restartStream();
                return no;
            }
            mDrain = true;  // 放完：欠的一张张还清
            if (mEngine && !mDead) mEngine->push(Engine::In::kEos, nullptr);
        }
        check();
        bool ended = false;
        while (mGive.empty() && !mOwe.empty()) {  // 有现成的
            PicRef p = next(0, &ended);
            if (!p) break;
            sortIn(std::move(p));
        }
        const auto end = Clock::now();
        for (bool tried = false; mGive.empty() && !mOwe.empty() && !stopped();) {
            const int n = (int)mOwe.size();
            if (!mEngine || mDead) {
                if (!mDrain && n <= mReorder) return no;
                standinOldest();
                break;
            }
            if (!mDrain && (n <= mReorder || (n < kAhead && !mOwnShown))) return no;
            const bool behind = mBehind >= 3 && mSinceStart && !mDrain;  // 手机压的比 kAhead 还多：再等也是下一张才来，别每张都等满
            const int most = behind ? t().reorderWait : mDrain || n >= kAhead ? (mSinceStart ? t().fullWait : t().startWait) : mSinceStart ? t().reorderWait : t().firstWait;
            const int left = most - (int)(usSince(end) / 1000);
            PicRef p = ended ? nullptr : next(std::max(left, 0), &ended);
            if (p) {
                sortIn(std::move(p));
                continue;
            }
            if (!ended && !tried) {  // 是坏了才没有的话，换一个接着等
                tried = true;
                const Engine* was = mEngine.get();
                check();
                if (mEngine.get() != was) continue;
            }
            if (!ended) mHub->count(mCodec, [](Stats& s) { s.late++; });
            if (!mDrain && n < kAhead) return no;
            if (!ended) mBehind++;
            standinOldest();
        }
        if (mGive.empty()) return no;
        Give g = std::move(mGive.front());
        mGive.pop_front();
        show(g.pic, c, mW, mH, id);
        Ret r{};
        r.v[0] = 0;
        r.v[1] = mW, r.v[2] = mH, r.v[3] = g.pts;
        isoColor(mLast ? mLast->color : mMeta, &r);
        return r;
    }

    // ---- VP8、VP9：每交一包问一次，给的都算最近这一包的 ----
    Ret getVpx(const Call& c) {
        const Ret no = none(mCodec, kGetImage, 0);
        const int id = (int32_t)c.p[6];
        const bool gpu = mVersion == kVersionGpu;
        if (!mNewPacket) {
            if (gpu && id <= 0) mVpxSeek = true;
            return no;
        }
        mNewPacket = false;
        check();
        if (!mOwnShown) return no;
        bool ended = false, own = false;
        PicRef pic;
        auto take = [&](PicRef p) {
            if (p->ts == mOwnTs) own = true, pic = std::move(p);
            else if (p->ts > mShownTs && p->ts < mOwnTs && gpu) mFresh.push_back(std::move(p));
            else skipped();
        };
        while (PicRef p = next(0, &ended)) take(std::move(p));
        const auto t0 = Clock::now();
        const int first = mSinceStart ? t().vpxWait : t().vpxFirst;
        for (bool tried = false; !own && mOwnTs >= 0 && mEngine && !mDead && !stopped();) {
            const int most = mTired >= 3 && mSinceStart ? t().vpxTired : !mFresh.empty() ? t().vpxOlder : first;
            const int left = most - (int)(usSince(t0) / 1000);
            PicRef p = left > 0 ? next(left, &ended) : nullptr;
            if (p) {
                take(std::move(p));
                continue;
            }
            if (!tried) {
                tried = true;
                const Engine* was = mEngine.get();
                check();
                if (mEngine.get() != was) continue;
            }
            break;
        }
        if (own) {
            mTired = 0;
            for (size_t i = 0; i < mFresh.size(); i++) skipped();
            mFresh.clear();
        } else if (mOwnTs >= 0 && !mDead) {
            mTired++;
            mHub->count(mCodec, [](Stats& s) { s.late++; });
        }
        if (!own && !mFresh.empty()) {  // 手机慢一拍：给前面解好还没放过的
            while (mFresh.size() > 3) skipped(), mFresh.pop_front();
            pic = std::move(mFresh.front());
            mFresh.pop_front();
        }
        int w = (int)c.p[3], h = (int)c.p[4];
        if (pic) w = pic->w, h = pic->h, mShownTs = pic->ts;
        else if (!sidesOk(c.p[3], c.p[4]) || (!mLast && !mDead)) return no;
        if (!sidesOk(w, h)) return no;
        const bool changed = gpu && pic && (w != (int)c.p[3] || h != (int)c.p[4]);
        if (changed) mNewestWas = mHub->hooks.newest();
        show(pic, c, w, h, id);
        mResized = changed, mShowW = w, mShowH = h;
        Ret r{};
        r.v[1] = kI420;
        r.v[2] = w, r.v[3] = h, r.v[4] = mPriv;
        return r;
    }

    // ---- 出图 ----
    bool stopped() {
        std::lock_guard<std::mutex> l(mCore->m);
        return mCore->stop;
    }
    // pic 空 = 拿上一张顶，一张都没有过就是黑的
    void show(const PicRef& pic, const Call& c, int w, int h, int id) {
        if (pic) mLast = pic;
        else mRun.standins++;
        mHub->count(mCodec, [&](Stats& s) { s.frames++, s.standin += !pic; });
        if (!(mVersion == kVersionCpu ? write(c, w, h) : draw(id, w, h))) {
            std::lock_guard<std::mutex> l(mHub->lock);
            mHub->undrawn++;
        }
    }

    bool picture(int w, int h, std::vector<uint8_t>* out) {
        out->resize(i420Size(w, h));
        Planes p;
        if (mLast && mLast->planes(&p) && toI420(p, mCodec, w, h, out->data())) return true;
        memset(out->data(), 16, (size_t)w * h);
        memset(out->data() + (size_t)w * h, 128, out->size() - (size_t)w * h);
        return !mLast;
    }

    bool write(const Call& c, int w, int h) {
        if (i420Size(w, h) > c.room) return false;
        std::vector<uint8_t> yuv, m(8 + 65536);
        const bool ok = picture(w, h, &yuv);
        for (size_t at = 0; at < yuv.size();) {
            const size_t k = std::min<size_t>(yuv.size() - at, 65536 - 8);
            const uint64_t to = c.out + at;
            memcpy(m.data(), &to, 8);
            memcpy(m.data() + 8, yuv.data() + at, k);
            if (!mHub->hooks.send(mJob->gen, 0, kMsgBlock, m.data(), (uint32_t)(8 + k))) return false;
            at += k;
        }
        return ok;
    }

    bool draw(int id, int w, int h) {
        if (id <= 0) return false;
        std::shared_ptr<Target> to;
        const int e = mHub->hooks.find(id, &to);
        if (e && e != -EOPNOTSUPP) return false;
        if (e == -EOPNOTSUPP && !mHub->cpuGuest.exchange(true)) mHub->say("虚拟机的画面缓冲手机的显卡画不进去，改成用处理器搬");
        if (e || cpu()) return upload(id, w, h);
        const auto task = mHub->paint(mLast, to, std::min(w, to->w), std::min(h, to->h));
        std::shared_ptr<Fence> f;
        {
            std::unique_lock<std::mutex> l(mHub->paintLock);
            mHub->paintCv.wait_until(l, until(t().paint), [&] { return task->done; });
            f = task->fence;
        }
        const int left = (int)std::chrono::duration_cast<std::chrono::milliseconds>(until(t().paint) - Clock::now()).count();
        const bool ok = f && f->wait(std::max(left, 1));
        if (ok) {
            mHub->badPaints = 0;
            std::lock_guard<std::mutex> l(mHub->lock);
            mHub->drew = 1;
        } else if (++mHub->badPaints == 3 && !mHub->cpuAlways.exchange(true)) {
            mHub->say("手机的显卡连着 3 次没画成，改成用处理器搬");
        }
        return ok;
    }

    bool upload(int id, int w, int h) {
        int bw = 0, bh = 0;
        Planes p;
        if (mLast && !mLast->planes(&p)) return false;  // 还是显卡用的那种图：下一包以前会重开
        if (!mHub->hooks.layout(id, &bw, &bh) || !sidesOk(bw, bh)) return false;
        w = std::min(w, bw), h = std::min(h, bh);
        std::vector<uint8_t> yuv;
        if (!picture(w, h, &yuv)) return false;
        if (mLast) toShaderYuv(yuv.data(), w, h, mLast->color);
        if (w != bw || h != bh) {
            std::vector<uint8_t> big(i420Size(bw, bh), 128);
            memset(big.data(), 16, (size_t)bw * bh);
            for (int j = 0; j < h; j++) memcpy(big.data() + (size_t)j * bw, yuv.data() + (size_t)j * w, w);
            for (int k = 0; k < 2; k++)
                for (int j = 0; j < h / 2; j++)
                    memcpy(big.data() + (size_t)bw * bh + (size_t)k * (bw / 2) * (bh / 2) + (size_t)j * (bw / 2), yuv.data() + (size_t)w * h + (size_t)k * (w / 2) * (h / 2) + (size_t)j * (w / 2), w / 2);
            yuv.swap(big);
        }
        if (!mHub->hooks.upload(id, bw, bh, yuv.data(), yuv.size())) return false;
        std::lock_guard<std::mutex> l(mHub->lock);
        mHub->drew = 2;
        return true;
    }

    // VP9 换了大小，客户机看到以后另要一块缓冲，刚画的那块不用了：新的一出来就把同一张画进去，免得闪一下空的
    void follow() {
        const auto end = Clock::now() + ms(t().resize);
        while (Clock::now() < end) {
            {
                std::unique_lock<std::mutex> l(mCore->m);
                if (mCore->cv.wait_for(l, ms(1), [&] { return mCore->stop || !mCore->jobs.empty(); })) return;
            }
            const uint32_t id = mHub->hooks.newest();
            std::shared_ptr<Target> to;
            if (id == mNewestWas || (int32_t)id <= 0) continue;
            const int e = mHub->hooks.find(id, &to);
            if (!e && to->w == (mShowW + 1) / 2 * 2 && to->h == mShowH) {
                mJob->at = Clock::now();
                draw((int)id, mShowW, mShowH);
                return;
            }
        }
    }

    const std::shared_ptr<Hub> mHub;
    const std::shared_ptr<Core> mCore;
    const std::function<void()> mJobDone;
    std::shared_ptr<Engine> mEngine;
    Clock::time_point mWarmUntil, mLastFail, mFedFrom;
    Job* mJob = nullptr;

    bool mOpen = false, mSoft = false, mDead = false;
    uint32_t mCodec = 0, mParamCodec = 0;
    int mVersion = 0, mW = 0, mH = 0, mKeyW = 0, mKeyH = 0, mTryW = 0, mTryH = 0, mFails = 0, mLastCode = 0;
    uint64_t mHandle = 0, mHandles = 0;
    Color mMeta;  // 客户机拆了再建以后不会再说，所以一直留着

    std::map<int, std::vector<uint8_t>> mParams;
    std::deque<PacketRef> mHist;  // 上个关键帧以来的，换解码器时重新交
    size_t mHistBytes = 0;
    bool mHistOk = false, mNeedParams = true, mWaitKey = false;
    int mSkipped = 0;

    std::vector<Owe> mOwe;  // 交进去了、还没还的，按交的次序
    std::deque<Give> mGive;
    int mReorder = 0, mBehind = 0;  // mBehind：接着几次等满了也没有
    bool mFlushed = false, mDrain = false;

    std::deque<PicRef> mFresh;  // VPX：解好了、还没放过的
    int64_t mSeq = 0, mOwnTs = -1, mShownTs = -1;
    uint64_t mPriv = 0;
    bool mNewPacket = false, mOwnShown = false /* 最近一包有画面 */, mVpxSeek = false, mResized = false;
    int mTired = 0, mShowW = 0, mShowH = 0;
    uint32_t mNewestWas = 0;

    PicRef mLast;
    uint64_t mOutsSeen = 0, mBankUs = 0, mBankN = 0;
    int mVain = 0, mFedSince = 0, mSinceStart = 0;  // 白等了多少毫秒、上次出图以来交了几帧、（重新）开始以来出了几张

    struct Run {
        Clock::time_point began, firstFed;
        uint64_t fed = 0, pictures = 0, standins = 0, skips = 0;
        int lines = 0;
        bool counted = false, ended = false, hwDry = false;
    } mRun;
};

}  // namespace

struct File {
    std::atomic<int> busy{0};
    std::map<uint32_t, std::shared_ptr<Worker>> workers;
};

struct Service::Partial {
    Call c{};
    uint32_t got = 0;
    PacketRef data;
};

bool parseNames(const char* list, Names out[kCodecs]) {
    Names got[kCodecs];
    for (const char* p = list ? list : ""; *p;) {
        const char* e = strchr(p, '\n');
        const std::string line(p, e ? e - p : strlen(p));
        p = e ? e + 1 : p + line.size();
        if (line.empty()) continue;
        char word[8], hw[132], sw[132], end;
        int low;
        if (sscanf(line.c_str(), "%7s %131s %131s %d%c", word, hw, sw, &low, &end) != 4 || (low != 0 && low != 1)) return false;
        uint32_t codec = kCodecs;
        for (uint32_t i = 0; i < kCodecs; i++)
            if (!strcmp(word, codecName(i))) codec = i;
        if (codec == kCodecs) return false;
        for (const char* n : {hw, sw}) {
            if (strlen(n) > 128) return false;
            for (const char* q = n; *q; q++)
                if (!(*q >= 'a' && *q <= 'z') && !(*q >= 'A' && *q <= 'Z') && !(*q >= '0' && *q <= '9') && !strchr("._-", *q)) return false;
        }
        got[codec] = {strcmp(hw, "-") ? hw : "", strcmp(sw, "-") ? sw : "", low == 1};
    }
    for (uint32_t i = 0; i < kCodecs; i++) out[i] = got[i];
    return true;
}

Service::Service(Hooks hooks, Times times) : mHub(std::make_shared<Hub>()) {
    mHub->hooks = std::move(hooks);
    mHub->times = times;
}
Service::~Service() { disconnected(); }

int Service::threads() const { return mHub->threads; }

int Service::set(const char* list) {
    Names n[kCodecs];
    if (!parseNames(list, n)) return -EINVAL;
    std::lock_guard<std::mutex> l(mLock);
    for (uint32_t i = 0; i < kCodecs; i++) mNext[i] = n[i];
    // 要开下一台了：上一台的账不能算到它头上（没连上就停了的话，App 会以为它开过解码器）
    std::lock_guard<std::mutex> g(mHub->lock);
    if (!mHub->connected) mHub->zero();
    return 0;
}

void Service::live(const char* path) {
    std::lock_guard<std::mutex> l(mHub->lock);
    if (!mHub->livePath.empty() && mHub->livePath != (path ? path : "")) unlink(mHub->livePath.c_str());
    mHub->livePath = path ? path : "";
    mHub->liveLocked();
}

int Service::state(char* out, int size) {
    std::string s;
    char b[640];
    {
        std::lock_guard<std::mutex> l(mHub->lock);
        const bool gpu = !mHub->cpuGuest && !mHub->cpuAlways;
        snprintf(b, sizeof(b), "media codecs 0x%x draw %s live %d yuvahb %d undrawn %llu\n", mHub->codecs, mHub->drew == 1 ? "gpu" : mHub->drew == 2 ? "cpu" : "none", (int)mHub->open.size(), gpu,
                 (unsigned long long)mHub->undrawn);
        s = b;
        for (uint32_t i = 0; i < kCodecs; i++) {
            const Stats& t = mHub->stats[i];
            std::string why = t.why.substr(0, 160);
            while (!why.empty() && ((uint8_t)why.back() & 0xc0) == 0x80 && why.size() < t.why.size()) why.pop_back();  // 别截在一个字中间
            if (why.size() < t.why.size() && !why.empty()) why.pop_back();
            std::replace(why.begin(), why.end(), '\n', ' ');
            snprintf(b, sizeof(b), "codec %s opened %u hw %u sw %u none %u frames %llu standin %llu late %llu restart %u failrun %u why %s\n", codecName(i), t.opened, t.hw, t.sw, t.none,
                     (unsigned long long)t.frames, (unsigned long long)t.standin, (unsigned long long)t.late, t.restart, t.failrun, why.c_str());
            s += b;
            snprintf(b, sizeof(b), "flow %s in %llu out %llu skip %llu decode_us %llu get_us %llu get_max_us %llu\n", codecName(i), (unsigned long long)t.in, (unsigned long long)t.out,
                     (unsigned long long)t.skip, (unsigned long long)(t.decodeN ? t.decodeUs / t.decodeN : 0), (unsigned long long)(t.getN ? t.getUs / t.getN : 0), (unsigned long long)t.getMax);
            s += b;
        }
        for (auto& [k, v] : mHub->open) {
            snprintf(b, sizeof(b), "now %s %dx%d %s %s\n", codecName(v.first), v.second.w, v.second.h, v.second.hardware ? "hw" : "sw", v.second.name.c_str());
            s += b;
        }
    }
    if ((int)s.size() >= size) return -1;
    memcpy(out, s.c_str(), s.size() + 1);
    return (int)s.size();
}

void Service::connected(uint64_t gen) {
    Hello h{kHello, 1, 0, 0};
    {
        std::lock_guard<std::mutex> a(mLock);
        std::lock_guard<std::mutex> b(mHub->lock);
        for (uint32_t i = 0; i < kCodecs; i++) {
            mHub->names[i] = mNext[i];
            if (!mNext[i].hw.empty() || !mNext[i].sw.empty()) h.codecs |= 1u << i;
        }
        mHub->zero();
        mHub->codecs = h.codecs;
        mHub->connected = true;
    }
    mHub->hooks.send(gen, 0, kMsgMedia, &h, sizeof(h));
}

void Service::refuse(uint64_t gen, uint32_t id, const Call& c) {
    if (c.op >= kOps || c.codec >= kCodecs) return;
    const Reply r{kReply, 0, none(c.codec, c.op, c.size)};
    mHub->hooks.send(gen, id, kMsgMedia, &r, sizeof(r));
}

void Service::message(uint64_t gen, uint32_t id, const uint8_t* p, uint32_t n) {
    uint32_t kind;
    if (n < 4) return;
    memcpy(&kind, p, 4);
    std::unique_lock<std::mutex> l(mLock);
    const auto it = mPartials.find(id);
    if (kind == kCall) {
        Partial one;
        if (n != sizeof(Call) || !id) return;
        memcpy(&one.c, p, sizeof(Call));
        if (it != mPartials.end()) mHub->waitingBytes -= it->second.c.size, mPartials.erase(it);
        bool ok = callOk(one.c) && mHub->waitingBytes + one.c.size <= (int64_t)kMaxPending && mHub->packetBytes + one.c.size <= kLiveBytes && mPartials.size() < kFiles * kPerFile;
        if (ok && one.c.size) {
            one.data = std::make_shared<Packet>(mHub, one.c.size);
            mHub->waitingBytes += one.c.size;
            mPartials[id] = std::move(one);
            return;
        }
        l.unlock();
        if (!ok) return refuse(gen, id, one.c);
        dispatch(gen, id, std::move(one));
    } else if (kind == kBytes) {
        if (it == mPartials.end() || n <= sizeof(Bytes)) return;
        Bytes b;
        memcpy(&b, p, sizeof(b));
        const uint32_t k = n - sizeof(Bytes);
        Partial& a = it->second;
        const bool ok = b.at == a.got && k <= a.c.size - a.got && k <= 65536 - sizeof(Bytes);
        if (ok) {
            memcpy(a.data->p.get() + a.got, p + sizeof(Bytes), k);
            a.got += k;
            if (a.got < a.c.size) return;
        }
        Partial one = std::move(a);
        mPartials.erase(it);
        mHub->waitingBytes -= one.c.size;
        l.unlock();
        if (!ok) return refuse(gen, id, one.c);
        dispatch(gen, id, std::move(one));
    } else if (kind == kCancel) {
        if (it == mPartials.end()) return;
        mHub->waitingBytes -= it->second.c.size;
        mPartials.erase(it);
    } else if (kind == kClosed && n == sizeof(Closed)) {
        Closed c;
        memcpy(&c, p, sizeof(c));
        for (auto i = mPartials.begin(); i != mPartials.end();)
            if (i->second.c.file == c.file) mHub->waitingBytes -= i->second.c.size, i = mPartials.erase(i);
            else ++i;
        if (const auto f = mFiles.find(c.file); f != mFiles.end()) {
            for (auto& [slot, w] : f->second->workers) w->stop();
            mFiles.erase(f);
        }
    }
}

void Service::dispatch(uint64_t gen, uint32_t id, Partial&& p) {
    const Call c = p.c;
    std::shared_ptr<Worker> w;
    std::shared_ptr<File> f;
    {
        std::lock_guard<std::mutex> l(mLock);
        auto it = mFiles.find(c.file);
        // 没开过的只有 Init 有意义
        if (it == mFiles.end() && c.op == kInit && mFiles.size() < kFiles) it = mFiles.emplace(c.file, std::make_shared<File>()).first;
        if (it != mFiles.end() && it->second->busy < (int)kPerFile) {
            f = it->second;
            auto s = f->workers.find(c.slot);
            if (s != f->workers.end()) w = s->second;
            else if (c.op == kInit && mHub->workers < kMaxWorkers) {
                w = std::make_shared<Worker>(mHub, [f = std::weak_ptr<File>(f)] { if (auto k = f.lock()) k->busy--; });
                f->workers[c.slot] = w;
                w->start();
            }
            if (w) f->busy++;
        }
    }
    if (!w) return refuse(gen, id, c);
    Job j;
    j.id = id, j.gen = gen, j.c = c, j.data = std::move(p.data), j.at = Clock::now();
    w->give(std::move(j));
}

void Service::disconnected() {
    {
        std::lock_guard<std::mutex> l(mLock);
        for (auto& [id, f] : mFiles)
            for (auto& [slot, w] : f->workers) w->stop();
        mFiles.clear();
        mPartials.clear();
        mHub->waitingBytes = 0;
    }
    std::unique_lock<std::mutex> l(mHub->lock);
    mHub->connected = false;
    // 画图那条可以留着：下一台接着用
    const auto idle = [&] { return mHub->workers == 0 && mHub->open.empty(); };
    if (!mHub->cv.wait_for(l, ms(mHub->times.join), idle)) {
        l.unlock();
        mHub->say("手机的解码器停不下来，放着不管了");
    }
}

}  // namespace vmmedia
