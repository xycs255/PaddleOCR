// slidelog.h：造出来的时间线（客户机应用 → 合成 → 渲染器 → 手机），某一帧某一段故意慢一下，看账算得对不对、怪得对不对。
// 由 check-gfx.sh 运行；它还会把头文件故意改坏几处再跑一遍，那时必须失败。
#ifndef SLIDE_H
#define SLIDE_H "../slidelog.h"
#endif
#include SLIDE_H

#include <stdlib.h>

#include <chrono>
#include <functional>
#include <thread>

using namespace vmgfx;

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

constexpr int64_t MS = 1000000, T0 = 5000 * 1000 * MS, F = 1000 * MS / 60;

// 一帧平时各段花多久（纳秒）；测试里改其中一帧的
struct Cost {
    int64_t app = 4 * MS, compose = 8 * MS, queue = MS / 5, draw = MS, window = MS / 2, gpu = 3 * MS, phone = 0;
    int64_t buffer = 0, card = 0;  // draw 里等空缓冲、等显卡的
    bool lost = false, same = false, unknown = false;
};
struct Sim {
    int guest = 60, screen = 120;   // 客户机、手机屏幕（赫）
    bool flush = true, tells = true;  // 应用交帧看得到、手机肯说上屏的时刻
    int64_t phase = 0;              // 手机屏幕的格子相对客户机的
    std::function<void(int, Cost&)> edit = [](int, Cost&) {};
    int frames = 60, upAt = 30;     // 第几帧时抬手
    int moveEvery = 4;              // 毫秒

    Slide s;
    std::vector<SlideFrame> f;
    std::vector<int64_t> moves;
    SlideReport run() {
        const int64_t P = 1000000000 / guest, V = 1000000000 / screen;
        s = {};
        s.down = T0 - 60 * MS, s.first = T0, s.up = T0 + upAt * P, s.end = s.up + 1000 * MS;
        s.far = 20000, s.quiet = 5000 * MS;
        s.phone0 = s.phone1 = screen * 1000, s.guest = guest, s.timer = guest;
        moves.clear(), f.clear();
        for (int64_t t = T0; t < s.up; t += moveEvery * MS) moves.push_back(t);
        int64_t busy = 0, thread = 0;
        for (int i = 0; i < frames; i++) {
            Cost c;
            edit(i, c);
            const int64_t vsync = T0 + i * P;
            SlideFrame x;
            const int64_t drawn = vsync + c.app;
            x.arrive = drawn + c.compose;
            if (flush) x.flush = x.flushLast = drawn, x.flushes = 1;
            x.start = std::max(x.arrive + c.queue, thread);
            x.swap = x.start + c.draw;
            x.buffer = c.buffer, x.card = c.card;
            x.handed = thread = x.swap + c.window;
            x.gpu = x.handed + c.gpu;
            x.hash = c.same ? 7000 + i - 1 : 7000 + i;
            const int64_t ready = std::max(x.handed, x.gpu) + 3 * MS + c.phone;  // 手机最少提前 3 毫秒要
            int64_t k = (ready - phase - T0 + V - 1) / V;
            x.present = T0 + phase + k * V;
            if (!c.lost && !c.same) {
                if (x.present <= busy) x.present = busy + V;
                busy = x.present;
            }
            x.state = c.lost ? -1 : c.unknown ? 0 : 1;
            if (x.state < 1) x.present = 0;
            if (!tells) x.state = 0, x.present = x.gpu = 0;
            f.push_back(x);
        }
        return analyzeSlide(s, f, moves);
    }
};
static int whyOf(const SlideReport& r) {  // 只怪了一段时是哪一段，不然 -1
    int w = -1, n = 0;
    for (int i = 0; i < kWhys; i++)
        if (r.why[i]) w = i, n++;
    return n == 1 ? w : -1;
}
static Sim one(int frame, std::function<void(Cost&)> how) {
    Sim m;
    m.edit = [=](int i, Cost& c) { if (i == frame) how(c); };
    return m;
}

static void smooth() {
    for (int hz : {60, 90, 120}) {
        Sim m;
        m.guest = hz, m.screen = hz == 90 ? 90 : 120;
        const SlideReport r = m.run();
        CHECK(r.real && r.gpu && r.flushes);
        CHECK(r.got == 60 && r.want == 60 && r.miss == 0 && r.late == 0 && r.drop == 0 && r.same == 0 && r.crowd == 0 && r.bads == 0);
        CHECK(fabs(r.p50 - 1000.0 / hz) < 0.1 && fabs(r.max - 1000.0 / hz) < 0.1);
        CHECK(fabs(r.comeMs - 1000.0 / hz) < 0.1);
        CHECK(r.firstMs > 10 && r.firstMs < 40);
        CHECK(llabs(r.hold - 30 * 1000 / hz) <= 1);
    }
}

// 每一段慢一下，都要怪对
static void blame() {
    struct { int why; std::function<void(Cost&)> how; } t[] = {
        {kApp, [](Cost& c) { c.app += 30 * MS; }},
        {kCompose, [](Cost& c) { c.compose += 30 * MS; }},
        {kQueue, [](Cost& c) { c.queue += 30 * MS; }},
        {kDraw, [](Cost& c) { c.draw += 30 * MS; }},
        {kWindow, [](Cost& c) { c.window += 30 * MS; }},
        {kGpu, [](Cost& c) { c.gpu += 30 * MS; }},
        {kPhone, [](Cost& c) { c.phone += 30 * MS; }},
        {kDrop, [](Cost& c) { c.lost = true; }},
    };
    for (auto& x : t) {
        for (int guest : {60, 120}) {
            Sim m = one(20, x.how);
            m.guest = guest;
            const SlideReport r = m.run();
            CHECK(r.late == 1 && r.miss >= 1 && r.bads == 1);
            if (whyOf(r) != x.why) fprintf(stderr, "  %d Hz 该怪 %s，怪了 %s\n", guest, slideWhy(x.why), whyOf(r) < 0 ? "?" : slideWhy(whyOf(r)));
            CHECK(whyOf(r) == x.why);
            CHECK(r.bad[0].why == x.why);
            CHECK(r.want >= 59 && r.want <= (guest == 60 ? 61 : 64));
            CHECK(r.drop == (x.why == kDrop));
            CHECK(r.max > r.p50 * 1.4 && fabs(r.max - r.bad[0].gap) < 0.01);
        }
    }
    // 明细里的数就是那一段的
    SlideReport r = one(20, [](Cost& c) { c.gpu += 30 * MS; }).run();
    CHECK(fabs(r.bad[0].gpu - 33) < 0.01 && fabs(r.bad[0].draw - 1) < 0.01 && fabs(r.bad[0].come - 16.67) < 0.01 && r.bad[0].at > 300 && r.bad[0].at < 380);
    // 只慢了一点点（4 毫秒），正好错过手机的一格：手机又等了大半格，但不是手机的错
    Sim m = one(20, [](Cost& c) { c.draw += 4 * MS; });
    m.phase = -1 * MS - MS / 2 + 0;
    r = m.run();
    CHECK(r.late <= 1);
    int seen = 0;
    for (int64_t p = 0; p < 8; p++) {
        m.phase = p * MS;
        r = m.run();
        seen += r.late > 0;
        CHECK(!r.late || whyOf(r) == kDraw);
    }
    CHECK(seen > 1);
}

// 渲染器画一帧的三份：所有变了的帧都算，不只是迟到的
static void parts() {
    Sim m;
    m.edit = [](int i, Cost& c) {
        c.draw = 8 * MS, c.card = 6 * MS;               // 平时：等显卡 6，自己 2
        if (i % 5 == 0) c.draw = 14 * MS, c.buffer = 5 * MS, c.card = 6 * MS;  // 五帧里有一帧还要等空缓冲：5 + 3 + 6
        if (i == 30) c.same = true, c.draw = 90 * MS, c.card = 80 * MS;        // 没变的不算
    };
    m.guest = 30;
    SlideReport r = m.run();
    CHECK(r.late <= 1);
    CHECK(r.part[0].p50 == 0 && r.part[0].p90 == 5 && r.part[1].p50 == 2 && r.part[1].p90 == 3 && r.part[2].p50 == 6 && r.part[2].p90 == 6);
    CHECK(slideLine(1, m.s, r).find(" part=0.0/5.0,2.0/3.0,6.0/6.0 why=") != std::string::npos);
    // 等的比整段还多（两头的钟不是同一次读的）：不许出负数
    m.edit = [](int, Cost& c) { c.buffer = 3 * MS, c.card = 3 * MS; };
    r = m.run();
    CHECK(r.part[0].p50 == 1 && r.part[1].p50 == 0 && r.part[2].p50 == 0);
}

static void app() {
    // 客户机合成了，内容没变 = 应用没画出来；看不看得到应用交帧都说得清
    for (bool flush : {true, false}) {
        Sim m = one(20, [](Cost& c) { c.same = true; });
        m.flush = flush;
        const SlideReport r = m.run();
        CHECK(r.same == 1 && r.got == 59 && r.miss == 1 && whyOf(r) == kApp);
    }
    // 看不到应用交帧（GPU 直通），也没有多余的合成：老实说分不清
    Sim m = one(20, [](Cost& c) { c.app += 30 * MS; });
    m.flush = false;
    SlideReport r = m.run();
    CHECK(!r.flushes && whyOf(r) == kGuest);
    // 应用早就交了，合成好几次没理它（交帧落在上一次合成以前，这一帧自己就没有记到）
    m.flush = true;
    m.run();
    m.f[20].flush = 0;
    r = analyzeSlide(m.s, m.f, m.moves);
    CHECK(whyOf(r) == kCompose);
}

// 手机的格子和客户机的慢慢错开：每一段都没慢，偏偏隔一阵少一次。不能赖到应用头上
static void beat() {
    Sim m;
    m.guest = 60, m.screen = 60, m.frames = 200, m.upAt = 190;
    m.run();
    const int64_t V = 1000000000 / 60 - 100000;  // 手机快一点点：格子一格一格往前挪
    int64_t last = 0;
    for (auto& f : m.f) {
        int64_t k = (std::max(f.gpu, f.handed) + 3 * MS - T0 + V - 1) / V;
        f.present = T0 + k * V;
        CHECK(f.present > last);
        last = f.present;
    }
    const SlideReport r = analyzeSlide(m.s, m.f, m.moves);
    CHECK(r.late >= 1 && whyOf(r) == kBeat);
}

static void phoneSaysNothing() {
    Sim m = one(20, [](Cost& c) { c.window += 40 * MS; });
    m.tells = false;
    SlideReport r = m.run();
    CHECK(!r.real && !r.gpu && r.got == 60 && r.late == 1 && whyOf(r) == kWindow && r.drop == 0 && r.unknown == 0);
    CHECK(r.bad[0].gpu == -1 && r.bad[0].phone == -1);
    // 最后几帧还没来得及说的不算，中间不知道的也不拿来算间隔
    Sim n;
    n.edit = [](int i, Cost& c) { c.unknown = i >= 57 || i == 20; };
    r = n.run();
    CHECK(r.real && r.got == 56 && r.unknown == 1 && r.late == 0 && r.miss == 0);
    // 两帧同一刻上屏：前一帧被盖掉了
    Sim k;
    k.run();
    k.f[20].present = k.f[21].present;
    r = analyzeSlide(k.s, k.f, k.moves);
    CHECK(r.drop == 1 && r.got == 59 && r.miss == 1 && whyOf(r) == kDrop);
}

// 两次上屏之间有不知道上没上屏的：老的数法整段扔掉，新的按隔了几个周期算
static void hidden() {
    auto none = [](Cost& c) { c.unknown = true; };
    Sim m = one(20, none);
    SlideReport r = m.run();
    CHECK(r.unknown == 1 && r.want == 59 && r.miss == 0);        // 它多半上了屏：不算少，也不算盖住
    CHECK(r.want2 == 60 && r.miss2 == 0 && r.cover == 0);
    // 不知道的那一帧和下一帧挤在一次刷新里：盖住了，不算少
    m.run();
    for (size_t i = 21; i < m.f.size(); i++) m.f[i].present -= F;
    r = analyzeSlide(m.s, m.f, m.moves);
    CHECK(r.unknown == 1 && r.miss == 0 && r.miss2 == 0 && r.cover == 1 && r.want2 == 59);
    // 不知道的只有一帧，却空了三次刷新：至少少了两次。老的数法看不见
    m.edit = [](int i, Cost& c) { c.unknown = i == 20, c.lost = i == 21 || i == 22; };
    r = m.run();
    CHECK(r.unknown == 1 && r.drop == 2 && r.miss == 0 && r.miss2 == 2 && r.cover == 0 && r.want2 == 60);
    // 没有不知道的：两种数法一样
    r = one(20, [](Cost& c) { c.app += 40 * MS; }).run();
    CHECK(r.miss > 0 && r.miss2 == r.miss && r.want2 == r.want && r.cover == 0);
    // 手指按着没动的那一段，有没有不知道的都不算
    Sim k;
    k.upAt = 55;
    k.edit = [](int i, Cost& c) { c.unknown = i == 21; };
    k.run();
    const int64_t a = k.f[20].arrive, b = a + 300 * MS;
    std::vector<int64_t> mv;
    for (int64_t t : k.moves) if (t < a - 5 * MS || t > b - 20 * MS) mv.push_back(t);
    for (size_t i = 22; i < k.f.size(); i++)
        for (int64_t* p : {&k.f[i].flush, &k.f[i].arrive, &k.f[i].start, &k.f[i].swap, &k.f[i].handed, &k.f[i].gpu, &k.f[i].present}) *p += 300 * MS;
    Slide s = k.s;
    s.up += 300 * MS, s.end += 300 * MS;
    r = analyzeSlide(s, k.f, mv);
    CHECK(r.unknown == 1 && r.idle == 0 && r.miss2 == 0 && r.want2 == r.want);
}

// 画完比期限晚多少：期限 = 上一帧上屏以后的下一次刷新，减去手机最少要提前的
static void behind() {
    Sim m;
    m.edit = [](int i, Cost& c) { c.gpu = (i % 10 < 6 ? 1 : i % 10 < 8 ? 2 : 3) * MS; };  // 十帧里六帧 1、两帧 2、两帧 3 毫秒
    m.phase = 4 * MS;  // 三种都赶上同一次刷新
    SlideReport r = m.run();
    CHECK(r.miss == 0 && r.lates);
    CHECK(fabs(r.late50 - -2) < 0.1 && fabs(r.late90) < 0.1);   // 最紧的那种是 0，多半的提前 2 毫秒
    // 五帧里有一帧晚 6 毫秒：赶不上了
    m.edit = [](int i, Cost& c) { c.gpu = (i % 5 == 4 ? 9 : 3) * MS; };
    r = m.run();
    CHECK(r.lates && fabs(r.late50) < 0.1 && fabs(r.late90 - 6) < 0.1);
    const std::string l = slideLine(1, m.s, r);
    CHECK(l.find(" late=0.0,6.0 ") != std::string::npos || l.find(" late=-0.0,6.0 ") != std::string::npos);
    // 手机不说上屏的时刻就没有这一项
    m.tells = false;
    r = m.run();
    CHECK(!r.lates && slideLine(1, m.s, r).find(" late=- pace=free,0,-1,0,0 ") != std::string::npos);
}

static void still() {
    // 手指按着停了 300 毫秒：没有新的一帧是对的
    Sim m;
    m.upAt = 55;
    m.run();
    const int64_t a = m.f[20].arrive, b = a + 300 * MS;
    std::vector<int64_t> mv;
    for (int64_t t : m.moves) if (t < a - 5 * MS || t > b - 20 * MS) mv.push_back(t);
    auto shift = [&](std::vector<SlideFrame> f, int from, int64_t by) {
        for (size_t i = from; i < f.size(); i++)
            for (int64_t* p : {&f[i].flush, &f[i].arrive, &f[i].start, &f[i].swap, &f[i].handed, &f[i].gpu, &f[i].present}) *p += by;
        return f;
    };
    const auto f = shift(m.f, 21, 300 * MS);
    Slide s = m.s;
    s.up += 300 * MS, s.end += 300 * MS;
    SlideReport r = analyzeSlide(s, f, mv);
    CHECK(r.idle == 1 && r.late == 0 && r.want == r.got);
    // 手指没停，画面停了：是卡
    std::vector<int64_t> all = m.moves;
    for (int64_t t = all.back() + 4 * MS; t < s.up; t += 4 * MS) all.push_back(t);
    r = analyzeSlide(s, f, all);
    CHECK(r.idle == 0 && r.late == 1 && r.miss == 18 && whyOf(r) == kApp);
    // 松手以后停 300 毫秒又动：单独数，不算卡
    Sim k;
    k.upAt = 10;
    k.run();
    r = analyzeSlide(k.s, shift(k.f, 30, 300 * MS), k.moves);
    CHECK(r.pause == 1 && r.pauseMax >= 300 && r.late == 0 && r.max < 20);
    // 松手以后停 150 毫秒：还是卡
    r = analyzeSlide(k.s, shift(k.f, 30, 150 * MS), k.moves);
    CHECK(r.pause == 0 && r.late == 1 && r.max > 150);
}

static std::vector<SlideFrame> later(std::vector<SlideFrame> f, size_t from, int64_t by) {
    for (size_t i = from; i < f.size(); i++)
        for (int64_t* p : {&f[i].flush, &f[i].flushLast, &f[i].arrive, &f[i].start, &f[i].swap, &f[i].handed, &f[i].gpu, &f[i].present})
            if (*p) *p += by;
    return f;
}

// 松手后空了一大段：应用一帧没交的单独数（分不清是停下还是卡住），交过的就是漏。大数一个不动
static void rest() {
    Sim k;
    k.upAt = 10;
    k.run();
    const auto f = later(k.f, 30, 150 * MS);
    SlideReport r = analyzeSlide(k.s, f, k.moves);
    const int miss = r.miss, want = r.want;
    CHECK(miss == 9 && r.rests == 1 && r.rested == miss && r.skip == 0 && r.late == 1 && r.why[kApp] == 1);
    CHECK(r.bads == 1 && fabs(r.bad[0].fresh - 8) < 0.01 && fabs(r.bad[0].before - 8) < 0.01 && r.bad[0].flushes == 1);
    CHECK(slideLine(1, k.s, r).find(" rest=1:9 miss3=0 want3=" + std::to_string(want - 9) + " skip=0 late=") != std::string::npos);
    auto counted = [&](const std::vector<SlideFrame>& g, const char* what) {  // 照旧算漏
        const SlideReport x = analyzeSlide(k.s, g, k.moves);
        if (x.rests || x.miss != miss || x.want != want) fprintf(stderr, "  %s：rest=%d miss=%d want=%d\n", what, x.rests, x.miss, x.want);
        CHECK(x.rests == 0 && x.rested == 0 && x.miss == miss && x.want == want);
        return x;
    };
    // 真卡：空档里应用交过帧，早早就交了
    auto g = f;
    g[30].flush = g[30].arrive - 100 * MS, g[30].flushes = 3;
    r = counted(g, "中间交过");
    CHECK(r.skip == 1 && r.why[kCompose] == 1 && fabs(r.bad[0].fresh - 100) < 0.01 && fabs(r.bad[0].before - 8) < 0.01 && r.bad[0].flushes == 3);
    // 交在空档中间一次没变的合成以前：也是交过
    g = f;
    SlideFrame x = g[29];
    x.arrive += 70 * MS, x.start += 70 * MS, x.swap += 70 * MS, x.handed += 70 * MS, x.flush += 70 * MS, x.flushLast += 70 * MS;
    x.gpu = x.present = 0, x.state = 0;
    g.insert(g.begin() + 30, x);
    r = counted(g, "中间合成过、没变");
    CHECK(r.same == 1 && r.bad[0].flushes == 2 && r.bad[0].fresh > 80);
    // 只在中间合成过一次、应用没交：还是说不清
    g[30].flush = g[30].flushLast = 0, g[30].flushes = 0;
    CHECK(analyzeSlide(k.s, g, k.moves).rests == 1);
    // 停下以前的那次合成一共交了两帧，后面一次没交、画面却变了：后一帧早就在了，是合成卡住。空多久都照旧算漏，也算「有东西没合成」
    for (int64_t by : {60, 100, 200}) {
        g = later(k.f, 30, by * MS);
        g[29].flushLast = g[29].arrive - MS, g[29].flushes = 2, g[30].flush = g[30].flushLast = 0, g[30].flushes = 0;
        r = analyzeSlide(k.s, g, k.moves);
        CHECK(r.skip == 1 && r.rests == 0 && r.rested == 0 && r.miss >= 3 && r.late == 1 && whyOf(r) == kCompose);
        CHECK(fabs(r.bad[0].before - 1) < 0.01 && r.bad[0].fresh == -1 && r.bad[0].flushes == 0);
        // 只交过一次：说不准那一帧是谁的，不算「有东西」；画面变了却没有交帧，也不敢说是停下
        g[29].flush = g[29].flushLast, g[29].flushes = 1;
        r = analyzeSlide(k.s, g, k.moves);
        CHECK(r.skip == (by < 80) && r.rests == 0 && r.miss >= 3);
    }
    // 看不到应用交帧（GPU 直通）
    g = f;
    for (auto& y : g) y.flush = y.flushLast = 0, y.flushes = 0;
    r = counted(g, "看不到应用");
    CHECK(r.skip == -1 && !r.flushes && r.bad[0].fresh == -1 && r.bad[0].before == -1 && r.bad[0].flushes == 0);
    // 只有零星几帧看得到（多半是别的窗口）：也不敢说
    g[30].flush = f[30].flush, g[30].flushLast = f[30].flushLast, g[30].flushes = 1;
    r = counted(g, "只看得到一帧");
    CHECK(r.skip == -1 && !r.flushes);
    // 停下以前的最后一帧手机没显示：空档从再前一帧算起，里面有它那一次交帧，照旧算漏
    g = f;
    g[29].state = -1, g[29].present = 0;
    r = analyzeSlide(k.s, g, k.moves);
    CHECK(r.drop == 1 && r.rests == 0 && r.rested == 0 && r.miss > miss && r.bad[0].flushes == 2);
    // 不到 80 毫秒
    CHECK(analyzeSlide(k.s, later(k.f, 30, 50 * MS), k.moves).rests == 0);
    // 手指还按着（一直在动）
    Slide s = k.s;
    s.up += 700 * MS, s.end += 700 * MS;
    std::vector<int64_t> all;
    for (int64_t t = T0; t < s.up; t += 4 * MS) all.push_back(t);
    r = analyzeSlide(s, f, all);
    CHECK(r.miss == miss && r.rests == 0);
    // 空档从手指还在动的时候就开始了，松手以后才又有画面：是卡
    s = k.s;
    s.up = f[29].arrive + 120 * MS, s.end = s.up + 1000 * MS;
    all.clear();
    for (int64_t t = T0; t < s.up; t += 4 * MS) all.push_back(t);
    r = analyzeSlide(s, f, all);
    CHECK(r.miss == miss && r.rests == 0);
    // 差一点点就松手的（最后一帧合成完才抬起）：算松手以后的
    s.up = f[29].arrive + 14 * MS, s.end = s.up + 1000 * MS;
    CHECK(analyzeSlide(s, f, k.moves).rests == 1);
}

// 有东西却整拍没合成
static void skips() {
    // 上一次合成以前应用就把下一帧也交了：这一帧自己没有交帧的时刻
    Sim m = one(20, [](Cost& c) { c.compose += 1000 * MS / 60; });
    m.guest = 120, m.edit = [](int i, Cost& c) { if (i >= 20) c.compose += 1000 * MS / 120; };
    m.run();
    auto g = m.f;
    g[19].flushLast = g[19].arrive - MS, g[19].flushes = 2, g[20].flush = g[20].flushLast = 0, g[20].flushes = 0;
    SlideReport r = analyzeSlide(m.s, g, m.moves);
    CHECK(r.skip == 1 && r.miss == 1 && whyOf(r) == kCompose && r.rests == 0);
    CHECK(r.bad[0].fresh == -1 && fabs(r.bad[0].before - 1) < 0.01 && r.bad[0].flushes == 0);
    // 上一次交帧早过一拍：说不准是谁的
    g[19].flush = g[19].flushLast = g[19].arrive - 9 * MS;
    r = analyzeSlide(m.s, g, m.moves);
    CHECK(r.skip == 0 && r.miss == 1 && r.bad[0].before == -1);
    // 应用自己晚了一拍：不是跳过
    r = one(20, [](Cost& c) { c.app += 1000 * MS / 60; }).run();
    CHECK(r.miss >= 1 && r.skip == 0 && whyOf(r) == kApp);
    // 每一拍都合成了，慢在后面：也不是
    for (auto how : {+[](Cost& c) { c.gpu += 30 * MS; }, +[](Cost& c) { c.lost = true; }}) {
        r = one(20, how).run();
        CHECK(r.miss >= 1 && r.skip == 0);
    }
}

static void percentiles() {
    Sim m;
    m.frames = 101, m.upAt = 100;
    m.edit = [](int i, Cost& c) { if (i % 5 == 2) c.app += 17 * MS; if (i == 50) c.app += 60 * MS; };
    const SlideReport r = m.run();
    CHECK(fabs(r.p50 - 16.7) < 0.1 && fabs(r.p90 - 33.3) < 0.2 && r.p99 >= r.p90 && r.max > 60);
    CHECK(r.bads == 8 && r.late >= 10);
    for (int i = 1; i < r.bads; i++) CHECK(r.bad[i - 1].gap >= r.bad[i].gap);
    CHECK(whyOf(r) == kApp);
}

// ---- 记的那一头：按 App 送的事件、渲染器的顺序走一遍 ----
struct Drive {
    SlideLog* g = new SlideLog();  // 环有几百 KB，不放栈上
    int64_t t = T0;
    uint32_t hash = 1;
    ~Drive() { delete g; }
    void touch(int phase, int y) {  // 0 按下 1 移动 2 抬起
        g->input(t, 3, 0x2f, 0);
        if (phase == 0) g->input(t, 3, 0x39, 5);
        if (phase == 2) g->input(t, 3, 0x39, -1), g->input(t, 1, 0x14a, 0);
        else g->input(t, 3, 0x35, 9000), g->input(t, 3, 0x36, y);
        if (phase == 0) g->input(t, 1, 0x14a, 1);
        g->input(t, 0, 0, 0);
    }
    uint64_t frame(bool changed = true) {
        g->flushed(t - 6 * MS);
        g->come(t);
        g->begin(t + MS, changed ? ++hash : hash);
        const uint64_t k = g->handing(t + 2 * MS);
        g->handed(t + 3 * MS);
        if (k) g->shown(k, t + 4 * MS, 0, t + 15 * MS);
        return k;
    }
    // 一次滑动：60 Hz 一帧，按着 hold 帧，松手后 after 帧
    void swipe(int hold, int after, int step = 400, int skip = -1) {
        touch(0, 20000);
        for (int i = 1; i <= hold; i++) t += F, touch(1, 20000 - i * step), i == skip ? 0 : frame();
        t += 2 * MS, touch(2, 0), t -= 2 * MS;
        for (int i = 0; i < after; i++) t += F, frame();
    }
    std::string drain() { std::string o; g->drain(t, &o); return o; }
};
static int field(const std::string& l, const char* k) {
    const size_t i = (" " + l).find(std::string(" ") + k + "=");
    return i == std::string::npos ? -999 : atoi(l.c_str() + i + strlen(k) + 1);
}

static void recorder() {
    Drive d;
    d.swipe(20, 5);
    d.t += 5000 * MS;
    CHECK(d.drain().empty());  // 没打开就什么也不记
    CHECK(d.frame() == 0);
    d.g->set(1, 120000, 60);
    d.g->timer(60);
    CHECK(d.frame() == 0 && d.frame() == 0);  // 没在滑：不记
    d.t += 3000 * MS;
    d.swipe(20, 10, 400, 12);
    CHECK(d.drain().empty());  // 还没完
    d.t += 1300 * MS;
    std::string l = d.drain();
    CHECK(field(l, "n") == 1 && field(l, "got") == 29 && field(l, "want") == 30 && field(l, "miss") == 1 && field(l, "lates") == 1);
    CHECK(field(l, "first") == 15 && field(l, "real") == 1 && l.find("why=app:1") != std::string::npos && l.find("hz=60/120/120/60 ") != std::string::npos);
    CHECK(d.drain().empty());  // 只说一次
    CHECK(d.frame() == 0);     // 松手 1 秒以后又不记了
    // 点一下、画面没跟着动的，不算滑动
    d.touch(0, 9000), d.t += 50 * MS, d.touch(1, 9100), d.frame(), d.frame(), d.frame(), d.frame(), d.touch(2, 0), d.t += 1400 * MS;
    CHECK(d.drain().empty());
    d.touch(0, 9000), d.t += 50 * MS, d.touch(1, 19000), d.frame(false), d.frame(false), d.frame(false), d.t += 90 * MS, d.touch(2, 0), d.t += 1400 * MS;
    CHECK(d.drain().empty());
    // 还在滑又按下：各算各的；手机换了刷新率
    d.swipe(20, 10), d.g->set(-1, 60000, 0), d.swipe(20, 10);
    d.t += 1400 * MS;
    l = d.drain();
    CHECK(std::count(l.begin(), l.end(), '\n') == 2 && l.find("hz=60/120/60/60 ") != std::string::npos && l.find("hz=60/60/60/60 ") != std::string::npos);
    CHECK(field(l, "n") == 2 && field(l, "got") == 29);  // 最后一帧是又按下以后才轮到的
    // 滑得太久：只算环里还有的，说一声
    d.swipe(3000, 5, 5);
    d.t += 1400 * MS;
    l = d.drain();
    CHECK(field(l, "cut") == 1 && field(l, "got") > 1800 && field(l, "miss") == 0);
    // 窗口断开（合成了没有送）、合成指令没轮到渲染（对不上）以后还能接着用
    for (int i = 0; i < 30; i++) d.g->come(d.t);
    d.g->reset(), d.g->timer(120);
    d.t += 3000 * MS;
    d.swipe(20, 10), d.t += 1400 * MS;
    l = d.drain();
    CHECK(field(l, "got") == 30 && field(l, "lates") == 0 && l.find("/120 part=") != std::string::npos && l.find(" why=-") != std::string::npos);
    // 按着的时候关掉
    d.touch(0, 20000), d.g->set(0, 0, 0), d.touch(1, 9000);
    CHECK(d.frame() == 0);
    d.touch(2, 0);
    d.t += 1400 * MS;
    CHECK(d.drain().empty());
    // 手机的回话来得太晚、号不对：不能写坏别的
    d.g->shown(1, 1, 1, 1), d.g->shown(1u << 30, 1, 1, 1);
}

// 应用交帧记在紧跟着的那次合成头上。一下 120 Hz 滑两秒、松手后再记一秒，过 1.4 秒才算账：前头的也还在
static void flushes() {
    Drive d;
    d.g->set(1, 120000, 120), d.g->timer(120);
    const int64_t P = 1000 * MS / 120;
    d.touch(0, 20000);
    auto frame = [&](std::initializer_list<int64_t> flushes) {  // 几次交帧，各比合成早多久
        for (int64_t a : flushes) d.g->flushed(d.t - a);
        d.g->come(d.t), d.g->begin(d.t, ++d.hash);
        const uint64_t k = d.g->handing(d.t + MS / 10);
        d.g->handed(d.t + MS / 5), d.g->shown(k, d.t + MS, 0, d.t + 10 * MS);
    };
    for (int i = 1; i <= 350; i++) {
        d.t += P;
        if (i <= 240) d.touch(1, 20000 - i * 60);
        if (i == 240) d.touch(2, 0);
        if (i == 10) frame({7 * MS, MS});           // 下一帧的也交了
        else if (i == 11) d.t += P, frame({});      // 却隔了两拍才合成
        else if (i == 100) d.t += 3 * P, frame({25 * MS, 15 * MS, 7 * MS});
        else frame({7 * MS});
    }
    d.t += 1400 * MS;
    const std::string l = d.drain();
    CHECK(field(l, "v") == 3 && field(l, "miss") == 4 && field(l, "miss3") == 4 && field(l, "skip") == 2 && l.find(" rest=0:0 ") != std::string::npos);
    CHECK(l.find(":25.0:7.0:3") != std::string::npos && l.find(":-1.0:1.0:0") != std::string::npos);
    if (gFail) fprintf(stderr, "%s", l.c_str());
}

// 跟着手机的 vsync 没有，哪一次滑动的归哪一次
static void paced() {
    Drive d;
    d.g->set(1, 120000, 60), d.g->timer(60);
    auto go = [&] {
        d.swipe(20, 10), d.t += 1400 * MS;
        return d.drain();
    };
    CHECK(go().find(" pace=free,0,-1,0,0 ") != std::string::npos);
    d.g->pace(d.t, 1500000, 2800000, 3250000, -400000);
    CHECK(go().find(" pace=locked,1500,2800,3250,-400 ") != std::string::npos);
    d.g->pace(d.t, -700000, -1);  // 这一秒没量到：余量还是上次的
    CHECK(go().find(" pace=locked,-700,2800,0,0 ") != std::string::npos);
    d.t += 6000 * MS;             // 好一会儿没说了：客户机用回自己的定时器
    CHECK(go().find(" pace=free,0,-1,0,0 ") != std::string::npos);
    d.touch(0, 20000), d.g->pace(d.t, 300000, 3100000);  // 滑着的时候说的
    for (int i = 1; i < 20; i++) d.t += F, d.touch(1, 20000 - i * 400), d.frame();
    d.touch(2, 0), d.t += 1400 * MS;
    CHECK(d.drain().find(" pace=locked,300,3100,0,0 ") != std::string::npos);
    d.g->pace(d.t, 1500000, 2800000), d.g->reset(), d.g->timer(60);  // 又一台虚拟机
    CHECK(go().find(" pace=free,0,-1,0,0 ") != std::string::npos);
}

// 等的时间记到正在画的那一帧头上；不在画的时候（重画、停着换窗口）不记
static void waits() {
    Drive d;
    d.g->set(1, 120000, 60), d.g->timer(60);
    d.touch(0, 20000);
    for (int i = 1; i <= 20; i++) {
        d.t += F, d.touch(1, 20000 - i * 400);
        d.g->waited(true, 50 * MS);  // 上一帧已经交出去了
        d.g->come(d.t), d.g->begin(d.t, ++d.hash);
        d.g->waited(true, 2 * MS), d.g->waited(false, MS), d.g->waited(true, 2 * MS);
        d.g->handing(d.t + 7 * MS);
        d.g->waited(true, 50 * MS);  // 正在交：是 window 那一段的事
        d.g->handed(d.t + 8 * MS);
    }
    d.touch(2, 0), d.t += 1400 * MS;
    CHECK(d.drain().find(" part=1.0/1.0,2.0/2.0,4.0/4.0 ") != std::string::npos);
}

static void line() {
    Sim m = one(20, [](Cost& c) { c.gpu += 30 * MS; });
    const SlideReport r = m.run();
    // App 那边的 SlideLogTest 用的就是这一行
    m.s.locked = true, m.s.phase = -1500, m.s.margin = 2900;
    const std::string l = slideLine(3, m.s, r);
    const std::string want =
        "v=3 n=3 ms=1008 hold=499 real=1 want=60 got=60 miss=2 drop=0 same=0 crowd=3 idle=0 pause=0:0 unk=0 cut=0 lates=1 "
        "miss2=2 want2=60 cover=0 rest=0:0 miss3=2 want3=60 skip=0 late=0.0,0.0 pace=locked,-1500,2900,0,0 "
        "gap=16.7/16.7/41.7/41.7 first=25 come=16.7 see=11 hz=60/120/120/60 part=0.0/0.0,1.0/1.0,0.0/0.0 why=gpu:1 bad=341:41.7:gpu:16.7:0.2:1.0:0.5:33.0:3.3:8.0:8.0:1";
    if (l != want) fprintf(stderr, "%s\n", l.c_str());
    CHECK(l == want);
    CHECK(l.size() < 600);
    // 数都很大时也不许断在半截（App 那边一行放得下多少见 vmgfx_jni.cpp）
    SlideReport big = r;
    big.want = big.got = big.miss = big.drop = big.same = big.crowd = big.late = big.want2 = big.miss2 = big.cover = big.rests = big.rested = 99999;
    big.p50 = big.p90 = big.p99 = big.max = 99999, big.bads = 8;
    for (int& w : big.why) w = 99999;
    for (auto& b : big.bad) b = {99999, 99999, 99999, 99999, 99999, 99999, 99999, 99999, kCompose, 99999, 99999, 9999};
    const std::string huge = slideLine(99999, m.s, big);
    CHECK(huge.find(" why=app:99999,") != std::string::npos && std::count(huge.begin(), huge.end(), ':') > 90 && huge.size() < 1800);
}

static void threads() {  // 给 TSAN：触摸、合成到达、渲染、手机的回调、算账各一个线程
    auto* g = new SlideLog();
    g->set(1, 120000, 60);
    std::atomic<bool> stop{false};
    std::atomic<int64_t> t{T0};
    std::vector<std::thread> th;
    th.emplace_back([&] { while (!stop) for (int p = 0; p < 40; p++) {
        g->input(t, 3, 0x35, 100), g->input(t, 3, 0x36, p * 900);
        if (p == 0 || p == 39) g->input(t, 1, 0x14a, p == 0);
        g->input(t, 0, 0, 0), t += 8 * MS;
    } });
    th.emplace_back([&] { while (!stop) g->flushed(t), g->come(t); });
    th.emplace_back([&] { for (uint32_t h = 0; !stop; h++) {
        g->begin(t, h);
        g->waited(h % 2, h);
        const uint64_t k = g->handing(t);
        g->handed(t), g->shown(k, t, t, t);
    } });
    th.emplace_back([&] { while (!stop) g->pace(t, 1000, 2000); });
    th.emplace_back([&] { std::string o; while (!stop) o.clear(), g->drain(t, &o); });
    std::this_thread::sleep_for(std::chrono::milliseconds(700));
    stop = true;
    for (auto& x : th) x.join();
    delete g;
}

int main() {
    smooth(), blame(), parts(), app(), beat(), phoneSaysNothing(), hidden(), behind(), still(), rest(), skips(), percentiles(), recorder(), flushes(), paced(), waits(), line(), threads();
    fprintf(stderr, "slidelog_test：%d 项通过，%d 项失败\n", gPass, gFail);
    return gFail ? 1 : 0;
}
