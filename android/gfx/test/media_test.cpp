// 视频硬件解码的账（mediadec.cpp、mediaparse.h）：测试自己当内核，解码器、画图、缓冲都是假的。
// 倒序、丢帧、跳进度、放完、收走重开、换软件、断线、乱写的输入、颜色、CPU 那条路。check-gfx.sh 会故意改坏几处，这里要认得出来。
#include <errno.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

#include <random>
#include <set>
#include <thread>
#include <utility>

#include "../mediadec.h"

using namespace vmmedia;

static int gBad = 0;
#define CHECK(x, ...)                                          \
    do {                                                       \
        if (!(x)) {                                            \
            printf("不对 %d 行：%s ", __LINE__, #x);           \
            printf(" " __VA_ARGS__);                           \
            printf("\n");                                      \
            gBad++;                                            \
        }                                                      \
    } while (0)

static void nap(int n) { std::this_thread::sleep_for(std::chrono::milliseconds(n)); }

// ---- 写码流 ----
struct BitOut {
    std::vector<uint8_t> v;
    int n = 0;
    void put(uint32_t x, int k) {
        while (k-- > 0) {
            if (n++ % 8 == 0) v.push_back(0);
            v.back() |= ((k < 32 ? x >> k : 0) & 1) << (7 - (n - 1) % 8);
        }
    }
    void ue(uint32_t x) {
        int k = 0;
        while ((x + 1) >> (k + 1)) k++;
        put(0, k), put(x + 1, k + 1);
    }
};
static std::vector<uint8_t> nal(std::vector<uint8_t> body) {  // 加防竞争字节和起始码
    std::vector<uint8_t> o = {0, 0, 0, 1};
    int z = 0;
    for (uint8_t b : body) {
        if (z >= 2 && b <= 3) o.push_back(3), z = 0;
        o.push_back(b);
        z = b ? 0 : z + 1;
    }
    return o;
}
static std::vector<uint8_t> operator+(std::vector<uint8_t> a, const std::vector<uint8_t>& b) {
    a.insert(a.end(), b.begin(), b.end());
    return a;
}
static std::vector<uint8_t> avcSps(int reorder, int profile = 77) {
    BitOut b;
    b.put(0x67, 8), b.put(profile, 8), b.put(0, 8), b.put(40, 8), b.ue(0);
    if (profile == 100) b.ue(1), b.ue(0), b.ue(0), b.put(0, 1), b.put(0, 1);
    b.ue(0), b.ue(0), b.ue(0), b.ue(4), b.put(0, 1), b.ue(119), b.ue(67), b.put(1, 1), b.put(1, 1), b.put(1, 1);
    b.ue(0), b.ue(0), b.ue(0), b.ue(4);
    if (reorder < 0) b.put(0, 1);
    else {
        b.put(1, 1), b.put(0, 1), b.put(0, 1), b.put(0, 1), b.put(0, 1);  // 比例、过扫、视频格式、色度位置
        b.put(1, 1), b.put(0, 32), b.put(60, 32), b.put(1, 1);            // 时间
        b.put(0, 1), b.put(0, 1), b.put(0, 1);                            // 两个 hrd、pic_struct
        b.put(1, 1), b.put(1, 1), b.ue(2), b.ue(1), b.ue(16), b.ue(16), b.ue(reorder), b.ue(4);
    }
    b.put(1, 1);
    return nal(b.v);
}
static std::vector<uint8_t> hevcSps(int reorder) {
    BitOut b;
    b.put(33 << 1, 8), b.put(1, 8), b.put(0, 4), b.put(1, 3), b.put(1, 1);
    for (int i = 0; i < 12; i++) b.put(i == 11 ? 120 : 0, 8);
    b.put(1, 1), b.put(1, 1), b.put(0, 14);
    b.put(0, 88), b.put(93, 8);
    b.ue(0), b.ue(1), b.ue(1920), b.ue(1088), b.put(1, 1), b.ue(0), b.ue(0), b.ue(0), b.ue(4);
    b.ue(0), b.ue(0), b.ue(4), b.put(1, 1);
    b.ue(1), b.ue(0), b.ue(0), b.ue(4), b.ue(reorder), b.ue(0);
    b.put(1, 1);
    return nal(b.v);
}
static std::vector<uint8_t> pps() { return nal({0x68, 0xce, 0x3c, 0x80}); }
static std::vector<uint8_t> idr() { return nal({0x65, 0x88, 1, 2, 3}); }
static std::vector<uint8_t> slice() { return nal({0x41, 0x9a, 1, 2, 3}); }
static std::vector<uint8_t> vp9(bool key, bool show, int w = 1920, int h = 1080) {
    BitOut b;
    b.put(2, 2), b.put(0, 2), b.put(0, 1), b.put(!key, 1), b.put(show, 1), b.put(0, 1);
    if (key) b.put(0x498342, 24), b.put(2, 3), b.put(0, 1), b.put(w - 1, 16), b.put(h - 1, 16);
    b.put(0x55, 8), b.put(0x11, 8);
    return b.v;
}
static std::vector<uint8_t> super(const std::vector<std::vector<uint8_t>>& frames) {
    std::vector<uint8_t> o;
    for (auto& f : frames) o = o + f;
    const uint8_t mark = 0xc0 | 1 << 3 | (frames.size() - 1);
    o.push_back(mark);
    for (auto& f : frames) o.push_back(f.size() & 255), o.push_back(f.size() >> 8);
    o.push_back(mark);
    return o;
}

// ---- 假手机 ----
struct Phone {
    std::mutex m;
    std::condition_variable cv;
    int depth = 0;       // 攒够几张才出（按时刻倒好序）
    int delay = 0;       // 出一张多少毫秒
    int lag = 0;         // 先压着几包不解（硬件的流水线）
    std::set<std::string> broken;       // 建不出来的
    std::set<std::string> silent;       // 从不出图
    int noResource = 0;  // 接着几次说不够
    int limit = 99;      // 同时最多开几个
    int failAfter = -1;  // 收这么多包以后报 1101，报一次
    std::set<int> drop;  // 第几包不出图
    int stopMs = 0, flushMs = 0, flushes = 0, opens = 0, alive = 0;
    bool hang = false;   // queue 卡住
    int w = 1920, h = 1080;
    Color color{kBt709, kLimited, 3};
    std::vector<std::string> names;
    std::vector<int64_t> configs, fed;
    std::vector<Spec> specs;
} gPhone;

static std::atomic<int> gPics{0};
struct FakePic : Pic {
    std::vector<uint8_t> y, u, v;
    FakePic(int64_t t, int ww, int hh, bool cpu) {
        ts = t, w = ww, h = hh;
        gPics++;
        if (cpu) y.assign((size_t)(w + 16) * h, (uint8_t)(ts / 1000 % 200)), u.assign((size_t)(w / 2 + 8) * (h / 2 + 1), 100), v.assign(u.size(), 150);
    }
    ~FakePic() override { gPics--; }
    bool planes(Planes* p) override {
        if (y.empty()) return false;
        *p = {y.data(), u.data(), v.data(), y.size(), u.size(), v.size(), w + 16, w / 2 + 8, 1, 1, 0, 0, w, h};
        return true;
    }
};

struct FakeDecoder : Decoder {
    Spec spec;
    std::shared_ptr<Sink> sink;
    std::mutex m;
    std::condition_variable cv;
    std::deque<int64_t> in;
    std::multiset<int64_t> held;
    bool quit = false, ended = false, wasFull = false;
    int count = 0, gen = 0, curW, curH;
    std::thread th;
    FakeDecoder(const Spec& s, std::shared_ptr<Sink> k) : spec(s), sink(std::move(k)) {
        th = std::thread([this] { run(); });
    }
    ~FakeDecoder() override {
        {
            std::lock_guard<std::mutex> l(m);
            quit = true;
            cv.notify_all();
        }
        th.join();
        int n;
        {
            std::lock_guard<std::mutex> l(gPhone.m);
            n = gPhone.stopMs;
        }
        nap(n);
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.alive--;
    }
    int queue(const uint8_t* p, size_t n, int64_t ts, bool config, bool eos) override {
        {
            std::unique_lock<std::mutex> g(gPhone.m);
            gPhone.cv.wait(g, [] { return !gPhone.hang; });
            if (config) return gPhone.configs.push_back(ts), 1;
            if (!eos) gPhone.fed.push_back(ts);
            if (gPhone.failAfter == 0) {
                gPhone.failAfter = -1;
                g.unlock();
                sink->onError(1101, "被收走了");
                return 1;
            }
            if (gPhone.failAfter > 0) gPhone.failAfter--;
        }
        std::lock_guard<std::mutex> l(m);
        if (in.size() >= 4) return wasFull = true, 0;
        if (eos) ended = true;
        else {
            const Scan s = spec.codec == kVp9 ? scanVp9(p, n) : spec.codec == kVp8 ? scanVp8(p, n) : scanNals(spec.codec, p, n, nullptr);
            bool dropped;
            {
                std::lock_guard<std::mutex> g(gPhone.m);
                dropped = gPhone.drop.count(count++);
            }
            if (s.picture && !dropped) in.push_back(ts);
        }
        cv.notify_all();
        return 1;
    }
    bool flush() override {
        {
            std::lock_guard<std::mutex> l(m);
            in.clear(), held.clear();
            ended = false, gen++;
        }
        std::unique_lock<std::mutex> g(gPhone.m);
        gPhone.flushes++;
        const int n = gPhone.flushMs;
        g.unlock();
        nap(n);
        return true;
    }
    void run() {
        std::unique_lock<std::mutex> l(m);
        while (!quit) {
            int depth, delay, lag, w, h;
            bool silent;
            Color color;
            {
                std::lock_guard<std::mutex> g(gPhone.m);
                depth = isVpx(spec.codec) ? 0 : gPhone.depth, delay = gPhone.delay, lag = gPhone.lag, w = gPhone.w, h = gPhone.h, silent = gPhone.silent.count(spec.name), color = gPhone.color;
            }
            int64_t out = -1;
            bool end = false, room = false;
            if (in.size() > (size_t)(ended ? 0 : lag)) {
                const int was = gen;
                l.unlock();
                nap(delay);
                l.lock();
                if (was != gen || in.empty()) continue;
                held.insert(in.front());
                in.pop_front();
                room = wasFull, wasFull = false;
                if (held.size() > (size_t)depth) out = *held.begin(), held.erase(held.begin());
            } else if (ended) {
                if (!held.empty()) out = *held.begin(), held.erase(held.begin());
                else end = true, ended = false;
            } else {
                cv.wait(l);
                continue;
            }
            const int was = gen;
            l.unlock();
            if (room) sink->onInput();
            if (out >= 0 && !silent) {
                auto p = std::make_shared<FakePic>(out, w, h, spec.cpu);
                p->color = color;
                bool same;
                {
                    std::lock_guard<std::mutex> k(m);
                    same = was == gen;
                }
                if (same) sink->onPicture(p);
            }
            if (end) sink->onEos();
            l.lock();
        }
    }
};

struct Shot { int id; int64_t ts; int w, h; };
struct FakeTarget : Target { int id; };

// ---- 测试当内核 ----
struct Kernel {
    std::mutex m;
    std::condition_variable cv;
    std::map<uint32_t, Ret> got;
    std::map<uint32_t, int> times;
    std::vector<Shot> shots;
    std::map<int, std::pair<int, int>> buffers;
    std::set<int> plain;  // 底不是 AHB 的
    std::map<int, std::vector<uint8_t>> uploads;
    std::vector<uint8_t> memory;  // v100 写到这里
    std::vector<std::string> lines;
    std::vector<Hello> hellos;
    std::atomic<uint32_t> newest{0};
    uint64_t gen = 1;
    uint32_t next = 1;
    int paintFail = 0, paintMs = 0;
    bool noCanvas = false;
    Hooks hooks;  // bench/uml/tests/gfmedia/both_test.cpp 拿去接真的内核那一半
    std::unique_ptr<Service> s;

    struct FakeFence : Fence {
        bool wait(int) override { return true; }
    };
    struct FakeCanvas : Canvas {
        Kernel* k;
        explicit FakeCanvas(Kernel* kk) : k(kk) {}
        std::shared_ptr<Fence> draw(Pic* p, Target* t, int w, int h) override {
            int d;
            {
                std::lock_guard<std::mutex> l(k->m);
                d = k->paintMs;
            }
            nap(d);
            std::lock_guard<std::mutex> l(k->m);
            if (k->paintFail) return k->paintFail--, nullptr;
            k->shots.push_back({static_cast<FakeTarget*>(t)->id, p ? p->ts : -1, w, h});
            return std::make_shared<FakeFence>();
        }
    };

    explicit Kernel(Times t = {}, const char* names = "avc hw.avc sw.avc 1\nhevc hw.hevc sw.hevc 0\nvp9 hw.vp9 sw.vp9 0\nvp8 - sw.vp8 0\n") {
        Hooks h;
        h.open = [](const Spec& s, std::shared_ptr<Sink> k, int* code, std::string* why) -> std::unique_ptr<Decoder> {
            {
                std::lock_guard<std::mutex> l(gPhone.m);
                gPhone.opens++;
                gPhone.names.push_back(s.name);
                gPhone.specs.push_back(s);
                if (gPhone.alive >= gPhone.limit) return *code = 1100, *why = "只给这几个", nullptr;
                if (gPhone.noResource) return gPhone.noResource--, *code = 1100, *why = "不够", nullptr;
                if (gPhone.broken.count(s.name)) return *code = -1, *why = "建不了", nullptr;
                gPhone.alive++;
            }
            return std::make_unique<FakeDecoder>(s, std::move(k));
        };
        h.canvas = [this](std::string* why) -> std::unique_ptr<Canvas> {
            if (noCanvas) return *why = "没有", nullptr;
            return std::make_unique<FakeCanvas>(this);
        };
        h.find = [this](uint32_t id, std::shared_ptr<Target>* out) {
            std::lock_guard<std::mutex> l(m);
            const auto b = buffers.find((int)id);
            if (b == buffers.end()) return -ENOENT;
            if (plain.count((int)id)) return -EOPNOTSUPP;
            auto t = std::make_shared<FakeTarget>();
            t->id = (int)id, t->w = b->second.first, t->h = b->second.second;
            *out = t;
            return 0;
        };
        h.newest = [this] { return newest.load(); };
        h.layout = [this](uint32_t id, int* w, int* hh) {
            std::lock_guard<std::mutex> l(m);
            *w = buffers[(int)id].first, *hh = buffers[(int)id].second;
            return true;
        };
        h.upload = [this](uint32_t id, int w, int hh, uint8_t* p, size_t n) {
            std::lock_guard<std::mutex> l(m);
            CHECK(n == i420Size(w, hh));
            uploads[(int)id].assign(p, p + n);
            return true;
        };
        h.send = [this](uint64_t g, uint32_t id, uint32_t type, const void* p, uint32_t n) {
            std::lock_guard<std::mutex> l(m);
            if (g != gen) return false;
            if (type == 8) {
                uint64_t at;
                memcpy(&at, p, 8);
                CHECK(n > 8 && n <= 65536 && at >= 4096 && at - 4096 + n - 8 <= memory.size());
                if (at - 4096 + n - 8 <= memory.size()) memcpy(memory.data() + at - 4096, (const char*)p + 8, n - 8);
                return true;
            }
            CHECK(type == 11);
            if (n == sizeof(Hello)) return hellos.push_back(*(const Hello*)p), true;
            CHECK(n == sizeof(Reply));
            Reply r;
            memcpy(&r, p, sizeof(r));
            CHECK(r.kind == kReply && !r.zero);
            got[id] = r.ret;
            times[id]++;
            cv.notify_all();
            return true;
        };
        h.log = [this](const char* line) {
            std::lock_guard<std::mutex> l(m);
            lines.push_back(line);
        };
        hooks = h;
        s = std::make_unique<Service>(std::move(h), t);
        CHECK(s->set(names) == 0);
        s->connected(gen);
    }
    ~Kernel() {
        s->disconnected();
        s.reset();
    }
    void cut() {
        {
            std::lock_guard<std::mutex> l(m);
            gen++;
        }
        s->disconnected();
    }

    uint32_t post(uint32_t file, uint32_t codec, uint32_t slot, uint32_t op, std::vector<uint64_t> p, const std::vector<uint8_t>& data = {}, uint64_t out = 4096, uint32_t room = 0) {
        Call c{kCall, file, codec, slot, op, (uint32_t)data.size(), out, room, 0, {}};
        for (size_t i = 0; i < p.size(); i++) c.p[i] = p[i];
        const uint32_t id = next++;
        s->message(gen, id, (const uint8_t*)&c, sizeof(c));
        for (size_t at = 0; at < data.size();) {
            const size_t k = std::min<size_t>(data.size() - at, 65536 - 8);
            std::vector<uint8_t> b(8 + k);
            const Bytes h{kBytes, (uint32_t)at};
            memcpy(b.data(), &h, 8);
            memcpy(b.data() + 8, data.data() + at, k);
            s->message(gen, id, b.data(), (uint32_t)b.size());
            at += k;
        }
        return id;
    }
    bool wait(uint32_t id, Ret* r, int most = 1500) {
        std::unique_lock<std::mutex> l(m);
        if (!cv.wait_for(l, std::chrono::milliseconds(most), [&] { return got.count(id); })) return false;
        *r = got[id];
        return true;
    }
    Ret call(uint32_t file, uint32_t codec, uint32_t slot, uint32_t op, std::vector<uint64_t> p, const std::vector<uint8_t>& data = {}, uint64_t out = 4096, uint32_t room = 0) {
        Ret r{};
        const auto t0 = Clock::now();
        const bool ok = wait(post(file, codec, slot, op, std::move(p), data, out, room), &r);
        CHECK(ok, "op %u 没回", op);
        const auto t = Clock::now() - t0;
        CHECK(t < std::chrono::milliseconds(1100), "op %u 太久", op);
        return r;
    }
    std::string state() {
        char b[8192];
        CHECK(s->state(b, sizeof(b)) > 0);
        return b;
    }
    uint64_t num(const char* line, const char* key) {
        const std::string t = state();
        size_t at = t.find(line);
        if (at == std::string::npos) return ~0ull;
        const size_t end = t.find('\n', at);
        at = t.find(std::string(" ") + key + " ", at);
        return at < end ? strtoull(t.c_str() + at + strlen(key) + 2, nullptr, 0) : ~0ull;
    }
    std::vector<Shot> taken() {
        std::lock_guard<std::mutex> l(m);
        return std::exchange(shots, {});
    }
};

static void reset() {
    std::lock_guard<std::mutex> l(gPhone.m);
    gPhone.depth = gPhone.delay = gPhone.lag = gPhone.noResource = gPhone.stopMs = gPhone.flushMs = gPhone.flushes = gPhone.opens = 0;
    gPhone.broken.clear(), gPhone.silent.clear(), gPhone.drop.clear();
    gPhone.failAfter = -1, gPhone.hang = false, gPhone.limit = 99;
    gPhone.w = 1920, gPhone.h = 1080;
    gPhone.names.clear(), gPhone.configs.clear(), gPhone.fed.clear(), gPhone.specs.clear();
}

// 一路 H.264：像客户机的组件那样，交一包问一次
struct Nal {
    Kernel& k;
    uint32_t file, codec;
    uint64_t version, handle = 0;
    int buffer = 7;
    std::vector<uint64_t> back;  // 还回来的 pts
    uint32_t room = 0;
    Nal(Kernel& kk, uint32_t f = 1, uint64_t v = 200, uint32_t c = kAvc) : k(kk), file(f), codec(c), version(v) {
        k.buffers[7] = {1920, 1080};
        init();
    }
    void init() {
        handle = k.call(file, codec, 0, kInit, {version, 1920, 1080, 1920, 1080, 0}).v[0];
        CHECK(handle != 0);
    }
    void feed(const std::vector<uint8_t>& d, uint64_t pts) {
        const Ret r = k.call(file, codec, 0, kDecode, {handle, 4096, d.size(), pts}, d);
        CHECK(r.v[0] == d.size() && r.v[1] == 0);
    }
    Ret get(int id) { return k.call(file, codec, 0, kGetImage, {handle, 0, (uint64_t)(int64_t)id}, {}, 4096, room); }
    bool pull() {
        const Ret r = get(buffer);
        if ((int32_t)r.v[0] < 0) return false;
        CHECK(r.v[1] == 1920 && r.v[2] == 1080);
        back.push_back(r.v[3]);
        return true;
    }
    void frame(const std::vector<uint8_t>& d, uint64_t pts) { feed(d, pts), pull(); }
    void start(int reorder = 0) { feed(avcSps(reorder), 0), feed(pps(), 0); }
    void drain() {
        k.call(file, codec, 0, kFlush, {handle});
        while (pull()) {}
    }
};
#define BACK(n, ...)                                                                   \
    do {                                                                               \
        const std::vector<uint64_t> want = {__VA_ARGS__};                              \
        CHECK(n.back == want, "还了 %zu 个，该 %zu 个", n.back.size(), want.size());   \
    } while (0)

// 每种顺序、每个 pts 正好一次
static void once(const std::vector<uint64_t>& back, const std::vector<uint64_t>& fed) {
    std::multiset<uint64_t> a(back.begin(), back.end()), b(fed.begin(), fed.end());
    CHECK(a == b, "还的和交的对不上：%zu、%zu", a.size(), b.size());
}

// ---- 解析 ----
static void parse() {
    CHECK(avcReorder(avcSps(2).data() + 4, avcSps(2).size() - 4) == 2);
    CHECK(avcReorder(avcSps(3, 100).data() + 4, avcSps(3, 100).size() - 4) == 3);
    CHECK(avcReorder(avcSps(-1).data() + 4, avcSps(-1).size() - 4) == 0);
    CHECK(hevcReorder(hevcSps(4).data() + 4, hevcSps(4).size() - 4) == 4);
    std::vector<std::pair<int, std::vector<uint8_t>>> params;
    auto d = avcSps(2) + pps() + idr();
    Scan s = scanNals(kAvc, d.data(), d.size(), &params);
    CHECK(s.picture && s.key && s.params && s.reorder == 2 && params.size() == 2 && params[0].second == avcSps(2) && params[1].second == pps());
    d = slice();
    s = scanNals(kAvc, d.data(), d.size(), nullptr);
    CHECK(s.picture && !s.key && !s.params && s.reorder == -1);
    d = pps();
    s = scanNals(kAvc, d.data(), d.size(), nullptr);
    CHECK(!s.picture && s.params);
    d = nal({21 << 1, 1, 9, 9}), s = scanNals(kHevc, d.data(), d.size(), nullptr);
    CHECK(s.picture && s.key);
    d = nal({1 << 1, 1, 9, 9}), s = scanNals(kHevc, d.data(), d.size(), nullptr);
    CHECK(s.picture && !s.key);

    d = vp9(true, true, 1280, 720), s = scanVp9(d.data(), d.size());
    CHECK(s.picture && s.key && s.w == 1280 && s.h == 720);
    d = vp9(false, false), s = scanVp9(d.data(), d.size());
    CHECK(!s.picture && !s.key);
    d = super({vp9(false, false), vp9(false, true)}), s = scanVp9(d.data(), d.size());
    CHECK(s.picture);
    d = super({vp9(false, false), vp9(false, false)}), s = scanVp9(d.data(), d.size());
    CHECK(!s.picture);
    d = {0x88}, s = scanVp9(d.data(), d.size());  // show_existing_frame
    CHECK(s.picture);
    d = {0x10, 0, 0, 0x9d, 1, 0x2a, 0x80, 2, 0x68, 1}, s = scanVp8(d.data(), d.size());
    CHECK(s.picture && s.key && s.w == 640 && s.h == 360);
    d = {0x01, 0, 0}, s = scanVp8(d.data(), d.size());
    CHECK(!s.picture && !s.key);

    std::mt19937 rnd(1);
    const std::vector<std::vector<uint8_t>> seeds = {avcSps(2, 100) + pps() + idr(), hevcSps(2), super({vp9(true, true), vp9(false, true)}), {}};
    for (int i = 0; i < 20000; i++) {
        d = seeds[rnd() % seeds.size()];
        for (int k = rnd() % 6; k-- > 0 && !d.empty();) d[rnd() % d.size()] = rnd();
        for (int k = rnd() % 4 ? 0 : rnd() % 40; k-- > 0;) d.push_back(rnd() % 3 ? 0 : rnd());
        if (!d.empty() && rnd() % 3 == 0) d.resize(rnd() % d.size());
        const std::vector<uint8_t> exact(d);  // ASan 看得出多读一个字节
        for (uint32_t c : {kAvc, kHevc}) scanNals(c, exact.data(), exact.size(), &params);
        scanVp9(exact.data(), exact.size()), scanVp8(exact.data(), exact.size());
        params.clear();
    }

    Names n[kCodecs];
    CHECK(parseNames("avc c2.qti.avc.decoder OMX.google.h264.decoder 1\nvp8 - c2.android.vp8.decoder 0", n) && n[kAvc].lowLatency && n[kAvc].hw == "c2.qti.avc.decoder" && n[kVp8].hw.empty());
    CHECK(parseNames("", n) && n[kAvc].hw.empty() && parseNames(nullptr, n));
    for (const char* bad : {"avc a b", "avc a b 2", "av1 a b 0", "avc a/b c 0", "avc a b 0 x", "avc a b 0\nx"}) CHECK(!parseNames(bad, n), "%s", bad);
    CHECK(!parseNames(("avc " + std::string(129, 'a') + " b 0").c_str(), n) && parseNames(("avc " + std::string(128, 'a') + " b 0").c_str(), n));
}

// ---- 颜色 ----
static uint8_t c8(double v) { return (uint8_t)std::clamp(v + 0.5, 0.0, 255.0); }
static void rgbOf(const Matrix& m, int y, int u, int v, double* o) {
    const double l = m.k * (y - m.y0), a = u - 128, b = v - 128;
    o[0] = l + m.rv * b, o[1] = l + m.gu * a + m.gv * b, o[2] = l + m.bu * a;
}
static void colors() {
    // 已知的：709 限幅的纯红 63、102、240，601 限幅的纯红 81、90、240
    double o[3];
    rgbOf(matrixOf({kBt709, kLimited, 0}, 0), 63, 102, 240, o);
    CHECK(fabs(o[0] - 255) < 2 && fabs(o[1]) < 2 && fabs(o[2]) < 2, "%f %f %f", o[0], o[1], o[2]);
    rgbOf(matrixOf({kBt601Ntsc, kLimited, 0}, 0), 81, 90, 240, o);
    CHECK(fabs(o[0] - 255) < 2 && fabs(o[1]) < 2 && fabs(o[2]) < 2, "%f %f %f", o[0], o[1], o[2]);
    rgbOf(matrixOf({kBt709, kFull, 0}, 0), 255, 128, 128, o);
    CHECK(fabs(o[0] - 255) < .01 && fabs(o[2] - 255) < .01);
    rgbOf(matrixOf({kBt709, kLimited, 0}, 0), 235, 128, 128, o);
    CHECK(fabs(o[0] - 255) < .01 && fabs(o[1] - 255) < .01);
    CHECK(matrixOf({}, 1080).rv == matrixOf({kBt709, kLimited, 0}, 0).rv && matrixOf({}, 480).rv == matrixOf({kBt601Ntsc, kLimited, 0}, 0).rv);

    // 换成着色器认的那种以后，出来的颜色不变
    std::mt19937 rnd(2);
    const Matrix shader = matrixOf({kBt601Ntsc, kLimited, 0}, 0);
    for (const Color c : {Color{kBt709, kLimited, 0}, Color{kBt709, kFull, 0}, Color{kBt601Pal, kFull, 0}, Color{kBt2020, kLimited, 0}, Color{kBt601Ntsc, kLimited, 0}}) {
        const Matrix m = matrixOf(c, 0);
        double worst = 0;
        for (int i = 0; i < 4000; i++) {
            const int r = rnd() % 256, g = rnd() % 256, b = rnd() % 256;
            // 反解出 YUV
            const double det = 0;
            (void)det;
            const double kr = c.standard == kBt709 ? .2126 : c.standard == kBt2020 ? .2627 : .299, kb = c.standard == kBt709 ? .0722 : c.standard == kBt2020 ? .0593 : .114;
            const double l = kr * r + (1 - kr - kb) * g + kb * b;
            const uint8_t y = c8(l / m.k + m.y0), u = c8((b - l) / m.bu + 128), v = c8((r - l) / m.rv + 128);
            uint8_t px[6] = {y, y, y, y, u, v};
            toShaderYuv(px, 2, 2, c);
            double was[3], now[3];
            rgbOf(m, y, u, v, was), rgbOf(shader, px[0], px[4], px[5], now);
            for (int k = 0; k < 3; k++) worst = std::max(worst, fabs(std::clamp(was[k], 0., 255.) - std::clamp(now[k], 0., 255.)));
        }
        CHECK(worst < 4, "标准 %d 范围 %d 差 %f", c.standard, c.range, worst);
    }

    Ret r{};
    isoColor({kBt709, kLimited, 3}, &r);
    CHECK(r.v[4] == 1 && r.v[5] == 1 && r.v[6] == 1 && r.v[7] == 1);
    isoColor({kBt601Pal, kFull, 3}, &r);
    CHECK(r.v[4] == 5 && r.v[5] == 2 && r.v[7] == 5);
    isoColor({kBt2020, kLimited, 6}, &r);
    CHECK(r.v[4] == 9 && r.v[6] == 16);
    isoColor({}, &r);
    CHECK(r.v[4] == 2 && r.v[5] == 1 && r.v[6] == 2 && r.v[7] == 2);
    CHECK((fromC2(1, 2, 3) == Color{kBt709, kLimited, 3}) && (fromC2(4, 1, 0) == Color{kBt601Ntsc, kFull, 0}) && (fromC2(99, 99, 99) == Color{}));

    // 裁剪框、行宽、隔着放的 UV、缩放
    const int row = 24, rows = 20;
    std::vector<uint8_t> y(row * rows, 1), uv(row * rows / 2, 2);
    for (int j = 2; j < 10; j++)
        for (int i = 4; i < 12; i++) y[j * row + i] = 50 + j * 8 + i;
    for (int j = 1; j < 5; j++)
        for (int i = 2; i < 6; i++) uv[j * row + i * 2] = 60 + j * 8 + i, uv[j * row + i * 2 + 1] = 160 + j * 8 + i;
    Planes p{y.data(), uv.data(), uv.data() + 1, y.size(), uv.size(), uv.size() - 1, row, row, 1, 2, 4, 2, 12, 10};
    std::vector<uint8_t> o8(96);
    CHECK(toI420(p, kAvc, 8, 8, o8.data()) && o8[0] == 50 + 16 + 4 && o8[63] == 50 + 72 + 11 && o8[64] == 60 + 8 + 2 && o8[79] == 60 + 32 + 5 && o8[80] == 160 + 8 + 2 && o8[95] == 160 + 32 + 5);
    CHECK(toI420(p, kVp9, 4, 4, o8.data()) && o8[0] == 70 && o8[1] == 72 && o8[4] == 86 && o8[16] == 70 && o8[20] == 170);
    for (auto f : {+[](Planes& q) { q.yLen = 9 * 24 + 11; }, +[](Planes& q) { q.uLen = 4 * 24 + 10; }, +[](Planes& q) { q.yRow = 11; }, +[](Planes& q) { q.right = 4; }, +[](Planes& q) { q.left = -1; },
                   +[](Planes& q) { q.uvRow = 10; }, +[](Planes& q) { q.v = nullptr; }, +[](Planes& q) { q.yStep = 0; }}) {
        Planes q = p;
        f(q);
        CHECK(!toI420(q, kAvc, 8, 8, o8.data()));
    }
    // 宽是单数时两种组件读的地方不一样：H.264 第 j 行 U 在 w*h + j*w/2
    std::vector<uint8_t> big(64 * 64, 9), cu(64 * 64, 77), cv(64 * 64, 88), out(i420Size(7, 6));
    Planes q{big.data(), cu.data(), cv.data(), big.size(), cu.size(), cv.size(), 64, 64, 1, 1, 0, 0, 7, 6};
    CHECK(toI420(q, kAvc, 7, 6, out.data()) && out[42 + 3] == 77 && out[42 + 7] == 77 && out[52] == 88 && out[52 + 7 + 2] == 88);
}

// ---- H.264 的账 ----
static void plain() {
    reset();
    Kernel k;
    CHECK(k.hellos.size() == 1 && k.hellos[0].kind == 1 && k.hellos[0].version == 1 && k.hellos[0].codecs == 15 && !k.hellos[0].zero);
    Nal n(k);
    n.start();
    CHECK(!n.pull());  // 参数集不欠帧
    std::vector<uint64_t> want;
    for (uint64_t i = 0; i < 30; i++) n.frame(i ? slice() : avcSps(0) + pps() + idr(), i * 16000), want.push_back(i * 16000);
    n.drain();
    CHECK(n.back == want);
    const auto shots = k.taken();
    CHECK(shots.size() == 30);
    for (size_t i = 0; i < shots.size(); i++) CHECK(shots[i].id == 7 && shots[i].ts == (int64_t)want[i] && shots[i].w == 1920 && shots[i].h == 1080);
    CHECK(k.num("codec avc", "standin") == 0 && k.num("codec avc", "frames") == 30 && k.num("flow avc", "in") == 30 && k.num("flow avc", "out") == 30);
    CHECK(k.state().find("now avc 1920x1080 hw hw.avc\n") != std::string::npos && k.state().find("draw gpu live 1") != std::string::npos);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        CHECK(gPhone.specs[0].lowLatency && gPhone.specs[0].fast && gPhone.specs[0].w == 1920 && !gPhone.specs[0].cpu && gPhone.names.size() == 1);
        CHECK(gPhone.configs.size() == 2, "参数集交了 %zu 次", gPhone.configs.size());
    }
    // 放完以后接着放：要清空，参数集要重新交
    n.back.clear();
    for (uint64_t i = 50; i < 55; i++) n.frame(i == 50 ? idr() : slice(), i * 1000);
    n.drain();
    BACK(n, 50000, 51000, 52000, 53000, 54000);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(gPhone.flushes == 1 && gPhone.configs.size() == 4);
}

static void reorder() {
    reset();
    gPhone.depth = 2;
    Kernel k;
    Nal n(k);
    n.start(2);
    // I P B B P B B …：交的次序和显示的次序不一样
    const std::vector<uint64_t> in = {0, 3, 1, 2, 6, 4, 5, 9, 7, 8, 12, 10, 11};
    for (size_t i = 0; i < in.size(); i++) n.frame(i ? slice() : idr(), in[i] * 16000);
    n.drain();
    std::vector<uint64_t> want;
    for (uint64_t i = 0; i < in.size(); i++) want.push_back(i * 16000);
    CHECK(n.back == want);
    CHECK(k.num("codec avc", "standin") == 0);
}

static void dropped() {
    reset();
    gPhone.drop = {4, 7};
    Kernel k;
    Nal n(k);
    n.start();
    for (uint64_t i = 0; i < 20; i++) n.frame(i ? slice() : idr(), i * 1000);
    n.drain();
    std::vector<uint64_t> want;
    for (uint64_t i = 0; i < 20; i++) want.push_back(i * 1000);
    CHECK(n.back == want);  // 替身排在后面那张的前面
    const auto shots = k.taken();
    CHECK(shots.size() == 20 && shots[4].ts == 3000 && shots[7].ts == 6000 && shots[5].ts == 5000);
    CHECK(k.num("codec avc", "standin") == 2);
}

// 一直不出图的那几张：到 8 张一定开始往外还，一个不少
static void slow() {
    reset();
    gPhone.silent = {"hw.avc"};
    Kernel k;
    Nal n(k);
    n.start();
    std::vector<uint64_t> fed;
    for (uint64_t i = 0; i < 24; i++) {
        n.frame(i ? slice() : idr(), i * 1000), fed.push_back(i * 1000);
        CHECK(fed.size() - n.back.size() <= 8, "压着 %zu 张", fed.size() - n.back.size());
    }
    n.drain();
    once(n.back, fed);
    // 硬件的从不出图：重开一次，再换软件的
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK((gPhone.names == std::vector<std::string>{"hw.avc", "hw.avc", "sw.avc"}), "开过 %zu 个", gPhone.names.size());
}

// 没写要倒几帧的流，手机压着 10 张才出（低分辨率的缓冲表有这么大）：到 8 张只能先还替身，可是画面要跟着走，也不能每张都等满
static void behind() {
    reset();
    gPhone.depth = 10;
    Kernel k;
    Nal n(k);
    n.feed(avcSps(-1), 0), n.feed(pps(), 0);
    std::vector<uint64_t> fed;
    for (uint64_t i = 0; i < 20; i++) n.frame(i ? slice() : idr(), i * 1000), fed.push_back(i * 1000);
    k.taken();
    const auto t0 = Clock::now();
    for (uint64_t i = 20; i < 60; i++) {
        n.frame(slice(), i * 1000), fed.push_back(i * 1000);
        CHECK(fed.size() - n.back.size() <= 8);
    }
    CHECK(Clock::now() - t0 < std::chrono::milliseconds(2000));
    const auto shots = k.taken();
    CHECK(shots.size() == 40);
    for (size_t i = 0; i < shots.size(); i++) CHECK(shots[i].ts >= (int64_t)(20 + i - 13) * 1000, "第 %zu 张还是 %lld", i, (long long)shots[i].ts);
    n.drain();
    once(n.back, fed);
}

// 说要倒 16 帧的（照缓冲的大小写的）：信它的话框架先停，再也不动
static void reorder16() {
    reset();
    gPhone.depth = 10;
    Kernel k;
    Nal n(k);
    n.start(16);
    std::vector<uint64_t> fed;
    for (uint64_t i = 0; i < 30; i++) {
        n.frame(i ? slice() : idr(), i * 1000), fed.push_back(i * 1000);
        CHECK(fed.size() - n.back.size() <= 8, "压着 %zu 张", fed.size() - n.back.size());
    }
    n.drain();
    once(n.back, fed);
}

// 参数集没标明就单独交（带着真的 pts）、单独的 SEI：组件等着它们的号，也要还
static void bareParams() {
    reset();
    Kernel k;
    Nal n(k);
    std::vector<uint64_t> fed;
    auto one = [&](const std::vector<uint8_t>& d, uint64_t pts) {
        n.frame(d, pts), fed.push_back(pts);
        CHECK(fed.size() - n.back.size() <= 8, "压着 %zu 张", fed.size() - n.back.size());
    };
    for (uint64_t i = 1; i <= 80; i++) {
        if (i % 4 == 1) one(avcSps(0), i * 1000), one(pps(), i * 1000);
        if (i % 4 == 3) one(nal({6, 5, 1, 0, 0x80}), i * 1000);
        one(i % 4 == 1 ? idr() : slice(), i * 1000);
    }
    n.drain();
    once(n.back, fed);
    CHECK(k.num("codec avc", "late") < 25, "等满 %llu 次", (unsigned long long)k.num("codec avc", "late"));
}

static void samePts() {
    reset();
    Kernel k;
    Nal n(k);
    n.start();
    std::vector<uint64_t> fed;
    for (uint64_t i = 0; i < 12; i++) n.frame(i ? slice() : idr(), i / 3 * 10), fed.push_back(i / 3 * 10);
    n.drain();
    once(n.back, fed);
    CHECK(k.num("codec avc", "standin") == 0);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(std::set<int64_t>(gPhone.fed.begin(), gPhone.fed.end()).size() >= 4);
}

static void seek(uint64_t version) {
    reset();
    gPhone.depth = 2;
    Kernel k;
    k.memory.resize(1920 * 1080 * 3 / 2);
    Nal n(k, 1, version);
    n.room = (uint32_t)k.memory.size();
    n.start(2);
    for (uint64_t i = 0; i < 6; i++) n.frame(i ? slice() : idr(), i * 1000);
    k.call(1, kAvc, 0, kFlush, {n.handle});
    if (version == 200) {
        CHECK((int32_t)n.get(-1).v[0] < 0);  // 跳进度：欠的都不要了，马上停
        CHECK((int32_t)n.get(-1).v[0] < 0);
    } else {
        while (n.pull()) {}  // v100 分不出来：还清为止
        once(n.back, {0, 1000, 2000, 3000, 4000, 5000});
    }
    const uint64_t was = n.handle;
    k.call(1, kAvc, 0, kDestroy, {n.handle});
    n.init();
    CHECK(n.handle != was);
    CHECK((int32_t)k.call(1, kAvc, 0, kGetImage, {was, 0, 7}).v[0] < 0);  // 老句柄不认
    n.back.clear();
    n.start(2);
    for (uint64_t i = 0; i < 6; i++) n.frame(i ? slice() : idr(), i * 1000 + 700000);
    n.drain();
    BACK(n, 700000, 701000, 702000, 703000, 704000, 705000);
    CHECK(k.num("codec avc", "standin") == 0);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(gPhone.opens == 1, "跳进度不该重开解码器，开了 %d 个", gPhone.opens);
}

static void warm() {
    reset();
    Times t;
    t.warm = 150;
    Kernel k(t);
    Nal n(k);
    n.start(), n.frame(idr(), 1);
    k.call(1, kAvc, 0, kDestroy, {n.handle});
    nap(50);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        CHECK(gPhone.alive == 1);
    }
    nap(300);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(gPhone.alive == 0);  // 没人来接着用就关掉
}

// 播到一半被系统收走：重开、从上个关键帧重新交，一帧不少
static void reclaimed() {
    reset();
    gPhone.failAfter = 13;
    Times t;
    t.again = 400;
    Kernel k(t);
    Nal n(k);
    n.start();
    std::vector<uint64_t> fed;
    for (uint64_t i = 0; i < 40; i++) n.frame(i % 10 ? slice() : idr(), i * 1000), fed.push_back(i * 1000);
    n.drain();
    CHECK(n.back == fed);
    CHECK(k.num("codec avc", "restart") == 1 && k.num("codec avc", "standin") == 0 && k.num("codec avc", "hw") == 2 && k.num("codec avc", "sw") == 0);
    CHECK(k.state().find("why 硬件：被收走了（1101）\n") != std::string::npos);
    // 隔了很久又来一次：还是硬件的
    nap(450);
    n.back.clear();
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.failAfter = 3;
    }
    for (uint64_t i = 50; i < 60; i++) n.frame(i == 50 ? idr() : slice(), i * 1000);
    CHECK(k.num("codec avc", "hw") == 3 && k.num("codec avc", "sw") == 0);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.failAfter = 2;
    }
    // 刚坏过又坏：换手机的软件解码器
    for (uint64_t i = 60; i < 70; i++) n.frame(slice(), i * 1000);
    n.drain();
    fed.clear();
    for (uint64_t i = 50; i < 70; i++) fed.push_back(i * 1000);
    CHECK(n.back == fed, "%zu", n.back.size());
    CHECK(k.num("codec avc", "sw") == 1 && k.num("codec avc", "failrun") == 0);
}

static void noHardware() {
    reset();
    gPhone.noResource = 1;
    Kernel k;
    Nal n(k);
    n.start();
    std::vector<uint64_t> fed;
    for (uint64_t i = 0; i < 10; i++) n.frame(i ? slice() : idr(), i), fed.push_back(i);
    n.drain();
    CHECK(n.back == fed);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK((gPhone.names == std::vector<std::string>{"hw.avc", "sw.avc"}));
}

// 硬件的建得起来、就是不出图，两段以后直接用软件的
static void dry() {
    reset();
    gPhone.broken = {"hw.avc"};
    Kernel k;
    for (uint32_t i = 1; i <= 4; i++) {
        Nal n(k, i);
        n.start(), n.frame(idr(), 1), n.drain();
        BACK(n, 1);
    }
    CHECK(k.num("codec avc", "failrun") == 0 && k.num("codec avc", "sw") == 4);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK((gPhone.names == std::vector<std::string>{"hw.avc", "sw.avc", "hw.avc", "sw.avc", "sw.avc", "sw.avc"}));
}

// 小得硬件不收的视频说明不了什么：不能连累平常大小的
static void drySmall() {
    reset();
    gPhone.broken = {"hw.avc"};
    Kernel k;
    k.buffers[7] = {64, 64};
    for (uint32_t i = 1; i <= 3; i++) {
        const uint64_t h = k.call(i, kAvc, 0, kInit, {200, 64, 64, 64, 64, 0}).v[0];
        const auto d = avcSps(0) + pps() + idr();
        k.call(i, kAvc, 0, kDecode, {h, 4096, d.size(), 1}, d);
        CHECK(k.call(i, kAvc, 0, kGetImage, {h, 0, 7}).v[3] == 1);
    }
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.broken.clear(), gPhone.names.clear();
    }
    Nal n(k, 5);
    n.start(), n.frame(idr(), 1), n.drain();
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(gPhone.names == std::vector<std::string>{"hw.avc"});
}

// 手机只给一个硬件解码器、停得又慢：换清晰度（拆了再建）要等上一个停好，不能掉到软件的
static void onlyOne() {
    reset();
    gPhone.limit = 1, gPhone.stopMs = 60, gPhone.flushMs = 15;  // 拆的时候它还在清空，醒不过来
    Kernel k;
    k.buffers[7] = {1920, 1080};
    for (int i = 0; i < 6; i++) {
        const uint64_t w = i % 2 ? 1280 : 1920, hh = i % 2 ? 720 : 1080;
        const uint64_t h = k.call(1, kAvc, 0, kInit, {200, w, hh, w, hh, 0}).v[0];
        const auto d = avcSps(0) + pps() + idr();
        k.call(1, kAvc, 0, kDecode, {h, 4096, d.size(), 1}, d);
        k.call(1, kAvc, 0, kFlush, {h});
        CHECK(k.call(1, kAvc, 0, kGetImage, {h, 0, 7}).v[3] == 1);
        k.call(1, kAvc, 0, kDestroy, {h});
    }
    CHECK(k.num("codec avc", "hw") == 6 && k.num("codec avc", "sw") == 0);
}

// 手机清空要好几毫秒，这时候换了大小、关了：队已经拿走了
static void dropWhileFlushing() {
    reset();
    gPhone.flushMs = 15;
    Kernel k;
    k.buffers[7] = {1920, 1080};
    for (uint64_t i = 0; i < 8; i++) {
        const uint64_t w = i % 2 ? 1280 : 1920, hh = i % 2 ? 720 : 1080;
        const uint64_t h = k.call(1 + i / 4, kAvc, 0, kInit, {200, w, hh, w, hh, 0}).v[0];
        const auto d = avcSps(0) + pps() + idr();
        k.call(1 + i / 4, kAvc, 0, kDecode, {h, 4096, d.size(), i + 1}, d);
        CHECK(k.call(1 + i / 4, kAvc, 0, kGetImage, {h, 0, 7}).v[3] == i + 1);
        k.call(1 + i / 4, kAvc, 0, kDestroy, {h});
        nap(3);
        if (i % 4 == 3) {
            const Closed c{kClosed, (uint32_t)(1 + i / 4)};
            k.s->message(1, 0, (const uint8_t*)&c, sizeof(c));
        }
    }
}

// 下一台没连上就停了：账要是空的，不能还是上一台的
static void nextBoot() {
    reset();
    Kernel k;
    {
        Nal n(k);
        n.start(), n.frame(idr(), 1), n.drain();
    }
    CHECK(k.s->set("avc hw.avc sw.avc 0\n") == 0 && k.num("codec avc", "opened") == 1);  // 还连着的不动
    k.cut();
    CHECK(k.num("codec avc", "opened") == 1);  // 停了以后还要看得到
    CHECK(k.s->set("avc hw.avc sw.avc 0\n") == 0 && k.num("codec avc", "opened") == 0 && k.num("media", "codecs") == 0);
}

static void nothing() {
    reset();
    gPhone.broken = {"hw.avc", "sw.avc", "hw.vp9", "sw.vp9"};
    Kernel k;
    for (int i = 0; i < 3; i++) {
        Nal n(k, i + 1);
        n.start();
        std::vector<uint64_t> fed;
        const auto t0 = Clock::now();
        for (uint64_t j = 0; j < 20; j++) n.frame(j ? slice() : idr(), j), fed.push_back(j);
        n.drain();
        once(n.back, fed);
        CHECK(Clock::now() - t0 < std::chrono::milliseconds(1500));  // 没有解码器了就不等
        CHECK(k.num("codec avc", "failrun") == (uint64_t)i + 1);
    }
    CHECK(k.num("codec avc", "none") == 3 && k.taken().back().ts == -1);
    k.call(9, kVp9, 0, kInit, {5, 200});
    for (uint64_t j = 0; j < 4; j++) {
        k.call(9, kVp9, 0, kDecode, {5, 4096, vp9(!j, true).size(), 70 + j}, vp9(!j, true));
        nap(5);
        const Ret r = k.call(9, kVp9, 0, kGetImage, {5, 1920, 1080, 1920, 1080, 12, 7, 0});
        if (j) CHECK(r.v[0] == 0 && r.v[4] == 70 + j);
    }
    // 有一次出了图就从头数
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.broken.clear();
    }
    Nal n(k, 5);
    n.start(), n.frame(idr(), 1), n.drain();
    CHECK(k.num("codec avc", "failrun") == 0);
}

// 手机的解码器卡住不动：到时候照样还替身，断线不等它
static void hung() {
    reset();
    Times t;
    t.join = 200;
    auto k = std::make_unique<Kernel>(t);
    Nal n(*k);
    n.start(), n.frame(idr(), 0);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.hang = true;
    }
    std::vector<uint64_t> fed = {0};
    for (uint64_t i = 1; i < 12; i++) n.frame(slice(), i), fed.push_back(i);
    n.drain();
    once(n.back, fed);
    const auto t0 = Clock::now();
    k->cut();
    CHECK(Clock::now() - t0 < std::chrono::milliseconds(600));
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.hang = false;
        gPhone.cv.notify_all();
    }
    for (int i = 0; i < 300 && k->s->threads() > 1; i++) nap(10);  // 放开以后自己收干净
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(gPhone.alive == 0);
}

// ---- VP9 ----
struct Vpx {
    Kernel& k;
    uint64_t priv = 1000;
    int w = 1920, h = 1080, buffer = 7;
    uint64_t version;
    uint32_t room = 0;
    Vpx(Kernel& kk, uint64_t v = 200) : k(kk), version(v) {
        k.buffers[7] = {1920, 1080};
        k.call(2, kVp9, 3, kInit, {42, v});
    }
    void feed(const std::vector<uint8_t>& d) { k.call(2, kVp9, 3, kDecode, {42, 4096, d.size(), ++priv}, d); }
    Ret get(int id) { return k.call(2, kVp9, 3, kGetImage, {42, (uint64_t)w, (uint64_t)h, (uint64_t)w, (uint64_t)h, 12, (uint64_t)(int64_t)id, 0}, {}, 4096, room); }
};

static void vp9Plain() {
    reset();
    gPhone.delay = 3;
    Kernel k;
    Vpx v(k);
    CHECK(v.get(7).v[0] == 1);  // 没交过就没有
    for (int i = 0; i < 20; i++) {
        v.feed(vp9(i == 0, true));
        const Ret r = v.get(7);
        CHECK(r.v[0] == 0 && r.v[1] == kI420 && r.v[2] == 1920 && r.v[3] == 1080 && r.v[4] == v.priv);
        CHECK(v.get(7).v[0] == 1);  // 一包只给一次：客户机靠它停下来
    }
    auto shots = k.taken();
    CHECK(shots.size() == 20 && shots[19].ts == 20 * 33333);
    v.feed(vp9(false, false));  // 不显示的帧
    const auto t0 = Clock::now();
    CHECK(v.get(7).v[0] == 1 && Clock::now() - t0 < std::chrono::milliseconds(40));
    v.feed(super({vp9(false, false), vp9(false, true)}));
    CHECK(v.get(7).v[0] == 0);
    CHECK(k.num("codec vp9", "standin") == 0);
    // 中间丢一张：拿上一张顶，号还是这一次的
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.drop = {22};
    }
    k.taken();
    v.feed(vp9(false, true));
    Ret r = v.get(7);
    CHECK(r.v[0] == 0 && r.v[4] == v.priv && k.num("codec vp9", "standin") == 1);
    shots = k.taken();
    CHECK(shots.size() == 1 && shots[0].ts == 22 * 33333);
    // 跳进度：没有新包、编号 -1；下一包是关键帧就清空
    CHECK(v.get(-1).v[0] == 1);
    v.feed(vp9(true, true));
    CHECK(v.get(7).v[0] == 0);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK(gPhone.flushes == 1);
}

// 硬件慢一拍（要看到下一包才吐上一张）：给前面那张，不重复也不丢
static void vp9Lag() {
    reset();
    gPhone.lag = 1;
    Kernel k;
    Vpx v(k);
    v.feed(vp9(true, true)), v.get(7);
    for (int i = 0; i < 20; i++) {
        v.feed(vp9(false, true));
        nap(4);
        const Ret r = v.get(7);
        CHECK(r.v[0] == 0 && r.v[4] == v.priv);
    }
    const auto shots = k.taken();
    CHECK(shots.size() == 20, "%zu", shots.size());
    for (size_t i = 0; i < shots.size(); i++) CHECK(shots[i].ts == (int64_t)(i + 1) * 33333, "第 %zu 张是 %lld", i, (long long)shots[i].ts);
}

static void vp9Resize() {
    reset();
    Kernel k;
    Vpx v(k);
    v.feed(vp9(true, true)), v.get(7);
    k.taken();
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.w = 1279, gPhone.h = 720;
    }
    k.newest = 7;
    v.feed(vp9(true, true, 1279, 720));
    const Ret r = v.get(7);
    CHECK(r.v[0] == 0 && r.v[2] == 1279 && r.v[3] == 720);
    nap(5);
    {
        std::lock_guard<std::mutex> l(k.m);
        k.buffers[8] = {1280, 720};
    }
    k.newest = 8;
    nap(40);
    const auto shots = k.taken();
    CHECK(shots.size() == 2 && shots[0].id == 7 && shots[1].id == 8 && shots[1].ts == shots[0].ts && shots[1].w == 1279);
}

// ---- 给处理器的画面 ----
static void v100() {
    reset();
    Kernel k;
    const size_t size = 1920 * 1080 * 3 / 2;
    k.memory.assign(size + 100, 0xee);
    Nal n(k, 1, 100);
    n.room = size;
    n.start(), n.frame(idr(), 37000), n.drain();
    BACK(n, 37000);
    CHECK(k.memory[0] == 37 && k.memory[1920 * 1080 - 1] == 37 && k.memory[1920 * 1080] == 100 && k.memory[1920 * 1080 * 5 / 4 - 1] == 100 && k.memory[1920 * 1080 * 5 / 4] == 150 && k.memory[size - 1] == 150 && k.memory[size] == 0xee);
    CHECK(k.taken().empty());
    std::fill(k.memory.begin(), k.memory.end(), 0xee);
    n.room = size - 1;  // 放不下就不写，帧照样还
    n.frame(idr(), 38000), n.drain();
    BACK(n, 37000, 38000);
    CHECK(k.memory[0] == 0xee && k.num("media codecs", "undrawn") == 1);
}

// 缓冲底不是 AHB（兼容图形的老路）、显卡画不了：改用处理器搬，帧数不乱
static void byCpu(int how) {
    reset();
    Kernel k;
    k.buffers[7] = {1920, 1080};
    if (how == 0) k.plain = {7};
    if (how == 1) k.noCanvas = true;
    if (how == 2) k.paintFail = 1000;
    Nal n(k);
    n.start();
    std::vector<uint64_t> fed;
    for (uint64_t i = 1; i <= 24; i++) n.frame(i == 1 ? idr() : slice(), i * 1000), fed.push_back(i * 1000);
    n.drain();
    once(n.back, fed);
    std::lock_guard<std::mutex> l(k.m);
    const auto& u = k.uploads[7];
    CHECK(u.size() == 1920 * 1080 * 3 / 2);
    if (u.empty()) return;
    // 24 号画面是 709 限幅的 24、100、150，换成着色器认的 601
    uint8_t px[6] = {24, 24, 24, 24, 100, 150};
    toShaderYuv(px, 2, 2, {kBt709, kLimited, 3});
    CHECK(u[0] == px[0] && u[1920 * 1080] == px[4] && u.back() == px[5] && px[4] != 100, "%d %d %d", u[0], u[1920 * 1080], u.back());
    CHECK(gPics < 12);
}

// ---- 乱来的 ----
static void hostile() {
    reset();
    Kernel k;
    Nal n(k);
    auto refused = [&](uint32_t codec, uint32_t op, const Ret& r, uint32_t size = 0) {
        const Ret w = none(codec, op, size);
        CHECK(!memcmp(&r, &w, sizeof(r)), "codec %u op %u", codec, op);
    };
    refused(kAvc, kGetImage, k.call(1, kAvc, 5, kGetImage, {1, 0, 7}));           // 没开过的 slot
    refused(kAvc, kGetImage, k.call(1, kAvc, 0, kGetImage, {n.handle + 1, 0, 7}));  // 句柄不对
    refused(kVp9, kGetImage, k.call(1, kVp9, 0, kGetImage, {n.handle}));          // 种类不对
    for (auto p : std::vector<std::vector<uint64_t>>{{300, 64, 64}, {200, 1, 64}, {200, 64, 4097}, {200, 1ull << 40, 64}, {200, (uint64_t)-1, 64}}) refused(kAvc, kInit, k.call(1, kAvc, 9, kInit, p));
    refused(kVp9, kInit, k.call(1, kVp9, 9, kInit, {1, 150}));
    // 缓冲编号乱写：帧照样还
    n.start();
    std::vector<uint64_t> fed;
    for (int id : {7, 12345, -5, 0, INT32_MIN, 7}) n.buffer = id, n.frame(fed.empty() ? idr() : slice(), fed.size()), fed.push_back(fed.size());
    n.buffer = 7;
    n.drain();
    CHECK(n.back == fed && k.num("media codecs", "undrawn") == 4);

    // 消息：长度、种类、次序。都不能崩，也不能断
    Call c{kCall, 1, kAvc, 0, kDecode, 100, 0, 0, 0, {n.handle, 4096, 100, 5}};
    auto send = [&](uint32_t id, const void* p, size_t size) {
        std::vector<uint8_t> e((const uint8_t*)p, (const uint8_t*)p + size);
        k.s->message(1, id, e.data(), (uint32_t)size);
    };
    struct { Bytes b; uint8_t d[120]; } d{{kBytes, 0}, {}};
    Ret r;
    send(50000, &c, sizeof(c)), d.b.at = 4, send(50000, &d, 8 + 96);  // 不从 0 开始
    CHECK(k.wait(50000, &r) && r.v[0] == 100);
    d.b.at = 0, send(50001, &c, sizeof(c)), send(50001, &d, 8 + 101);  // 多了
    CHECK(k.wait(50001, &r) && r.v[0] == 100);
    send(50002, &c, sizeof(c)), send(50002, &d, 8 + 50), d.b.at = 40, send(50002, &d, 8 + 60);  // 重叠
    CHECK(k.wait(50002, &r));
    d.b.at = 0;
    send(50003, &c, sizeof(c)), send(50003, &d, 8 + 50);  // 缺一段，取消
    const uint32_t cancel = kCancel;
    send(50003, &cancel, 4);
    d.b.at = 50, send(50003, &d, 8 + 50);
    CHECK(!k.wait(50003, &r, 50));
    send(50004, &c, 100), send(50004, &c, 3), send(50004, &c, 0), send(50005, &d, 8);
    c.size = (16u << 20) + 1, send(50006, &c, sizeof(c));
    CHECK(k.wait(50006, &r) && r.v[0] == c.size);
    c.size = 0, send(50007, &c, sizeof(c));
    CHECK(k.wait(50007, &r));
    // 凑到一半的最多 64 MiB
    c.size = 16u << 20, c.slot = 0;
    for (uint32_t i = 0; i < 5; i++) send(50010 + i, &c, sizeof(c));
    CHECK(k.wait(50014, &r) && !k.wait(50013, &r, 20));
    for (uint32_t i = 0; i < 4; i++) send(50010 + i, &cancel, 4);
    c.size = 100;

    auto rnd = [g = std::mt19937(3)]() mutable -> uint32_t { return (uint32_t)g(); };
    for (int i = 0; i < 3000; i++) {
        Call x{kCall, 1 + rnd() % 2, rnd() % 5, rnd() % 34, rnd() % 8, rnd() % 4 ? 0u : rnd() % 200, 4096, rnd() % 2 ? 0u : 100u, 0, {}};
        for (auto& v : x.p) v = rnd() % 3 ? rnd() % 300 : (uint64_t)rnd() << 32 | rnd();
        if (x.op == kDecode) x.size = 1 + rnd() % 110;
        send(60000 + rnd() % 50, &x, sizeof(x));
        d.b.kind = rnd() % 8, d.b.at = rnd() % 3 ? 0 : rnd();
        for (auto& b : d.d) b = rnd();
        send(60000 + rnd() % 50, &d, rnd() % sizeof(d));
        if (i % 500 == 499) nap(100);
    }

    for (uint32_t f : {1, 2}) {
        const Closed c{kClosed, f};
        send(0, &c, sizeof(c));
    }
    nap(100);
    // 同一个文件最多 32 条在排队：一直不回的时候多的马上回
    Nal m(k, 3);
    {
        std::lock_guard<std::mutex> l(k.m);
        k.paintMs = 300;
    }
    m.start(), m.feed(idr(), 1);
    nap(50);
    std::vector<uint32_t> ids;
    for (int i = 0; i < 40; i++) ids.push_back(k.post(3, kAvc, 0, kGetImage, {m.handle, 0, 7}));
    CHECK(k.wait(ids[39], &r, 150) && (int32_t)r.v[0] < 0);
    for (uint32_t id : ids) CHECK(k.wait(id, &r, 3000));
    {
        std::lock_guard<std::mutex> l(k.m);
        k.paintMs = 0;
        for (auto& [id, t] : k.times) CHECK(t == 1 || id >= 60000, "%u 回了 %d 次", id, t);
    }
}

static void files() {
    reset();
    Kernel k;
    for (uint32_t f = 1; f <= 8; f++) CHECK(k.call(f, kAvc, 0, kInit, {200, 64, 64}).v[0] == 1);
    CHECK(k.call(9, kAvc, 0, kInit, {200, 64, 64}).v[0] == 0);  // 第 9 个文件不收
    const Closed c{kClosed, 3};
    k.s->message(1, 0, (const uint8_t*)&c, sizeof(c));
    CHECK(k.call(9, kAvc, 0, kInit, {200, 64, 64}).v[0] == 1);
    for (uint32_t s = 1; s < 32; s++) k.call(9, kAvc, s, kInit, {200, 64, 64});
    CHECK(k.call(8, kAvc, 1, kInit, {200, 64, 64}).v[0] == 0);  // 线程有数
}

// 正等着的时候关文件、断线
static void closing() {
    reset();
    gPhone.silent = {"hw.avc", "sw.avc", "hw.vp9"};
    gPhone.stopMs = 30;
    Kernel k;
    Nal n(k);
    n.start();
    for (uint64_t i = 0; i < 7; i++) n.feed(i ? slice() : idr(), i);
    k.post(1, kAvc, 0, kGetImage, {n.handle, 0, 7});
    nap(10);
    const Closed c{kClosed, 1};
    k.s->message(1, 0, (const uint8_t*)&c, sizeof(c));
    nap(200);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        CHECK(gPhone.alive == 0);
    }
    Nal m(k, 2);
    m.start(), m.feed(idr(), 0);
    Vpx v(k);
    v.feed(vp9(true, true));
    const uint32_t id = k.post(2, kVp9, 3, kGetImage, {42, 1920, 1080, 1920, 1080, 12, 7, 0});
    nap(10);
    const auto t0 = Clock::now();
    k.cut();
    CHECK(Clock::now() - t0 < std::chrono::milliseconds(500));
    Ret r;
    CHECK(!k.wait(id, &r, 20));  // 断了的不能回到新的连接上
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        CHECK(gPhone.alive == 0);
        gPhone.silent.clear();
    }
    k.s->connected(k.gen);
    Nal q(k, 1);
    q.start(), q.frame(idr(), 5), q.drain();
    BACK(q, 5);
    CHECK(k.num("codec avc", "opened") == 1 && k.hellos.size() == 2);
}

static void several() {
    reset();
    gPhone.delay = 1;
    Kernel k;
    std::vector<std::thread> t;
    std::atomic<int> ok{0};
    k.buffers[7] = {1920, 1080};
    for (uint32_t f = 1; f <= 4; f++)
        t.emplace_back([&, f] {
            uint64_t h = 0;
            static std::mutex idLock;
            auto go = [&](uint32_t op, std::vector<uint64_t> p, const std::vector<uint8_t>& d = {}) {
                uint32_t id;
                {
                    std::lock_guard<std::mutex> l(idLock);
                    id = k.post(f, kAvc, 0, op, std::move(p), d);
                }
                Ret r{};
                CHECK(k.wait(id, &r, 2500));
                return r;
            };
            h = go(kInit, {200, 1920, 1080}).v[0];
            std::set<uint64_t> back;
            for (uint64_t i = 0; i < 60; i++) {
                const auto d = i ? slice() : avcSps(0) + pps() + idr();
                go(kDecode, {h, 4096, d.size(), i}, d);
                const Ret r = go(kGetImage, {h, 0, 7});
                if ((int32_t)r.v[0] >= 0) back.insert(r.v[3]);
            }
            go(kFlush, {h});
            for (;;) {
                const Ret r = go(kGetImage, {h, 0, 7});
                if ((int32_t)r.v[0] < 0) break;
                back.insert(r.v[3]);
            }
            if (back.size() == 60) ok++;
        });
    for (auto& x : t) x.join();
    CHECK(ok == 4);
}

static void livePath() {
    reset();
    char dir[] = "/tmp/media-test-XXXXXX";
    if (!mkdtemp(dir)) return;
    const std::string path = std::string(dir) + "/live";
    Kernel k;
    k.s->live(path.c_str());
    CHECK(access(path.c_str(), F_OK) != 0);
    Nal n(k);
    n.start(), n.frame(idr(), 1), n.drain();
    CHECK(access(path.c_str(), F_OK) == 0);
    k.cut();
    CHECK(access(path.c_str(), F_OK) != 0);
    rmdir(dir);
}

// 颜色、格式：容器里写的跨重建留着，出来的按手机说的回
static void meta() {
    reset();
    Kernel k;
    Nal n(k);
    k.call(1, kAvc, 0, kMeta, {n.handle, 0, 1, 2, 3});
    k.call(1, kAvc, 0, kDestroy, {n.handle});
    n.init();
    n.start(), n.feed(idr(), 1);
    nap(30);
    const Ret r = n.get(7);
    CHECK(r.v[3] == 1 && r.v[4] == 1 && r.v[5] == 1 && r.v[6] == 1 && r.v[7] == 1);
    const Ret again = k.call(1, kAvc, 0, kReset, {n.handle, 1280, 720, 1280, 720, 0});
    CHECK(again.v[0] == n.handle);
    std::lock_guard<std::mutex> l(gPhone.m);
    CHECK((gPhone.specs[0].color == Color{kBt709, kLimited, 3}));
}

int main(int argc, char** argv) {
    const std::vector<std::pair<const char*, std::function<void()>>> all = {
        {"parse", parse}, {"colors", colors}, {"plain", plain}, {"reorder", reorder}, {"dropped", dropped}, {"slow", slow}, {"behind", behind}, {"reorder16", reorder16}, {"bareParams", bareParams}, {"samePts", samePts},
        {"seek200", [] { seek(200); }}, {"seek100", [] { seek(100); }}, {"warm", warm}, {"reclaimed", reclaimed}, {"noHardware", noHardware}, {"dry", dry}, {"drySmall", drySmall}, {"onlyOne", onlyOne}, {"dropWhileFlushing", dropWhileFlushing}, {"nextBoot", nextBoot}, {"nothing", nothing}, {"hung", hung},
        {"vp9Plain", vp9Plain}, {"vp9Lag", vp9Lag}, {"vp9Resize", vp9Resize}, {"v100", v100}, {"cpuPlain", [] { byCpu(0); }}, {"cpuNoGpu", [] { byCpu(1); }}, {"cpuFail", [] { byCpu(2); }},
        {"hostile", hostile}, {"files", files}, {"closing", closing}, {"several", several}, {"livePath", livePath}, {"meta", meta}};
    for (auto& [name, f] : all) {
        bool want = argc < 2;
        for (int i = 1; i < argc; i++) want |= !strcmp(argv[i], name);
        if (!want) continue;
        const int was = gBad;
        const auto t0 = Clock::now();
        f();
        for (int i = 0; i < 300 && gPics > 0; i++) nap(10);
        CHECK(gPics == 0, "漏了 %d 张图", gPics.load());
        printf("%s %s（%lld 毫秒）\n", gBad == was ? "好" : "坏", name, (long long)std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - t0).count());
    }
    return gBad != 0;
}
