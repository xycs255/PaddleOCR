// 视频硬件解码，两头接起来：虚拟机内核的那一半（both_guest.c，函数从 goldfish_pipe_kern.c 原样剪出来）和渲染器的那一半（android/gfx/mediadec.cpp），
// 中间是真的 socket，收发用的是 vmgfx.cpp 里剪出来的 Conn。两边各自的测试都拿一个自己写的假的当对方，只有这里能看出两个人理解的是不是一回事。
// 解码器、画图是 media_test.cpp 里的假的。客户机的程序照安卓 14 底座的组件写参数、读返回（MediaH264Decoder.cpp、goldfish_vpx_impl.cpp）。
// 内核一次开机只连一次，所以一项一个进程。
#define main media_main
#include "../../../../android/gfx/test/media_test.cpp"
#undef main
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/wait.h>

#include "both_guest.h"

constexpr uint32_t kMaxPayload = 1 << 20;
#include "conn.inc"  // vmgfx.cpp 的 writeAll2、readAll、class Conn

static_assert(kMaxPending == 64ull << 20 && kPerFile >= kSlots);  // 内核最多这么多在路上、每格一条，所以渲染器自己的上限平时碰不到

static void layout() {
    const unsigned* k = guest_layout();
    const unsigned mine[] = {
        11, 8, 1, kMaxPacket, kSlots, kFiles, (unsigned)kMaxPending, 12, kMaxPayload,
        kHello, kCall, kBytes, kCancel, kClosed, kReply, kVp8, kVp9, kAvc, kHevc, kCodecs,
        kInit, kDestroy, kDecode, kGetImage, kFlush, kReset, kMeta, kOps,
        sizeof(Hello), offsetof(Hello, kind), offsetof(Hello, version), offsetof(Hello, codecs),
        sizeof(Call), offsetof(Call, kind), offsetof(Call, file), offsetof(Call, codec), offsetof(Call, slot), offsetof(Call, op), offsetof(Call, size), offsetof(Call, out), offsetof(Call, room), offsetof(Call, p),
        sizeof(Bytes), offsetof(Bytes, kind), offsetof(Bytes, at), sizeof(Closed), offsetof(Closed, file), sizeof(Reply), offsetof(Reply, kind), offsetof(Reply, ret), ~0u};
    for (size_t i = 0; i < std::size(mine); i++) CHECK(k[i] == mine[i], "第 %zu 个：内核 %u，渲染器 %u", i, k[i], mine[i]);
    // 两边都会自己答「没有」，要是同一句
    for (unsigned c = 0; c < kCodecs; c++)
        for (unsigned op = 0; op < kOps; op++) {
            Ret a;
            const unsigned size = op == kDecode ? 123456 : 0;
            guest_none(c, op, size, &a);
            const Ret b = none(c, op, size);
            CHECK(!memcmp(&a, &b, sizeof(a)), "%u %u", c, op);
        }
}

// ---- 渲染器：照 vmgfx.cpp 的 serve() ----
struct App {
    Kernel k;  // 只用它的假画图、假缓冲；回话走 socket
    int fd;
    Conn conn;
    std::unique_ptr<Service> s;
    std::mutex connLock;
    bool on = true;
    std::thread th;
    explicit App(const char* names = "avc hw.avc sw.avc 1\nhevc hw.hevc sw.hevc 0\nvp9 hw.vp9 sw.vp9 0\n") : fd(guest_start()), conn(fd) {
        Hooks h = k.hooks;
        h.send = [this](uint64_t gen, uint32_t id, uint32_t type, const void* p, uint32_t n) {
            std::lock_guard<std::mutex> l(connLock);
            return on && gen == 1 && conn.send(id, type, p, n);
        };
        s = std::make_unique<Service>(std::move(h));
        CHECK(s->set(names) == 0);
        th = std::thread([this] { serve(); });
    }
    void serve() {
        std::vector<uint8_t> buf;
        s->connected(1);
        for (uint32_t h[3]; readAll(fd, h, sizeof(h));) {
            CHECK(h[2] <= kMaxPayload);
            buf.resize(h[2]);
            if (h[2] && !readAll(fd, buf.data(), h[2])) break;
            if (h[1] == 11) s->message(1, h[0], buf.data(), h[2]);
        }
        {
            std::lock_guard<std::mutex> l(connLock);
            on = false;
        }
        s->disconnected();
    }
    ~App() {
        shutdown(fd, SHUT_RDWR);
        th.join();
        for (int i = 0; i < 500 && (!guest_state().dead || guest_state().waiting || guest_state().busy); i++) nap(2);
        const struct guest_state g = ::guest_state();
        CHECK(g.dead && !g.busy && !g.waiting && !g.fails, "在途 %u，没摘掉 %d", g.busy, g.waiting);
        close(fd);
    }
};
static int alive() {
    std::lock_guard<std::mutex> l(gPhone.m);
    return gPhone.alive;
}
static long long since(Clock::time_point t) { return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - t).count(); }
template <class T> static T at(const uint8_t* p) {
    T v;
    memcpy(&v, p, sizeof(v));
    return v;
}

// ---- 客户机的程序 ----
struct Prog {
    dec* d;
    long err;
    Prog() { d = guest_open(&err); }
    ~Prog() { guest_close(d); }
};
struct Goldfish {  // 一个组件里的解码器
    dec* d;
    int codec, slot;
    uint64_t version, handle = 0;
    int w, h, killed = 0, color = 1;  // color：709
    std::vector<uint64_t> back;
    long err = 0;
    Goldfish(Prog& p, int c, int s, uint64_t v = 200, int ww = 1920, int hh = 1080) : d(p.d), codec(c), slot(s), version(v), w(ww), h(hh) { init(); }
    bool vp() const { return codec < 2; }
    const uint8_t* op(int o, std::vector<uint64_t> v) {
        uint8_t* m = guest_mem(d, slot);
        memcpy(m, v.data(), v.size() * 8);
        err = guest_ping(d, codec, slot, o, &killed);
        return m + 256;
    }
    void init() {
        static std::atomic<uint64_t> ids{0};
        if (vp()) op(0, {handle = ++ids, version});
        else {
            handle = at<uint64_t>(op(0, {version, (uint64_t)w, (uint64_t)h, (uint64_t)w, (uint64_t)h, 0}));
            CHECK(!killed || handle);
        }
        CHECK(!err);
    }
    void destroy() { op(1, {handle}); CHECK(!err); }
    void flush() { op(4, {handle}); CHECK(!err); }
    bool decode(const std::vector<uint8_t>& b, uint64_t pts) {
        memcpy(guest_mem(d, slot) + 4096, b.data(), b.size());
        const uint8_t* r = op(2, {handle, 4096, b.size(), pts});
        if (err) return false;
        if (!vp()) CHECK(at<uint64_t>(r) == b.size() && at<int>(r + 8) == 0, "吃掉 %llu", (unsigned long long)at<uint64_t>(r));
        return true;
    }
    // H.264、HEVC：还了哪一帧；VP9：user_priv
    bool get(int buffer, uint64_t* pts, int* rw = nullptr, int* rh = nullptr) {
        const uint8_t* r = vp() ? op(3, {handle, (uint64_t)w, (uint64_t)h, (uint64_t)w, (uint64_t)h, 12, (uint64_t)(int64_t)buffer, 4096}) : op(3, {handle, 4096, (uint64_t)(int64_t)buffer});
        if (err) return false;
        if (vp() ? at<int>(r) != 0 : at<int>(r) < 0) return false;
        if (vp()) {
            CHECK(at<uint32_t>(r + 8) == 0x102);
            *pts = at<uint64_t>(r + 32);
        } else {
            *pts = at<uint64_t>(r + 24);
            CHECK((int)at<uint32_t>(r + 32) == color && at<uint32_t>(r + 40) == 1 && (int)at<uint32_t>(r + 48) == color && (int)at<uint32_t>(r + 56) == color);
        }
        const int gw = at<uint32_t>(r + (vp() ? 16 : 8)), gh = at<uint32_t>(r + (vp() ? 24 : 16));
        if (rw) *rw = gw, *rh = gh;
        else CHECK(gw == w && gh == h, "%d×%d", gw, gh);
        return true;
    }
    void pull(int buffer) {
        uint64_t p;
        if (get(buffer, &p)) back.push_back(p);
    }
    void drain(int buffer) {
        uint64_t p;
        flush();
        while (back.size() < 1000 && get(buffer, &p)) back.push_back(p);
    }
};
static std::vector<uint8_t> hevcPic(bool key) { return nal({(uint8_t)((key ? 19 : 1) << 1), 1, 0x80, 7, 9}); }
static std::vector<uint8_t> padded(std::vector<uint8_t> v, size_t n) {  // 大到要分好几条送
    v.resize(std::max(v.size(), n), 0x5a);
    return v;
}
static std::vector<uint8_t> first(int codec) { return codec == kAvc ? avcSps(2) + pps() : nal({32 << 1, 1, 1, 2, 3}) + hevcSps(2) + nal({34 << 1, 1, 1, 2, 3}); }
static std::vector<uint8_t> pic(int codec, bool key) { return codec == kAvc ? (key ? idr() : slice()) : hevcPic(key); }

// 一段倒序的片子，每个时刻正好还一次；大包、小包都有
static void play(App& a, Prog& p, int codec, int slot, int buffer, uint64_t version = 200, int w = 1920, int h = 1080) {
    {
        std::lock_guard<std::mutex> l(a.k.m);
        a.k.buffers[buffer] = {1920, 1080};
    }
    Goldfish g(p, codec, slot, version, w, h);
    std::vector<uint64_t> fed;
    if (g.vp()) {
        for (uint64_t i = 0; i < 40; i++) {
            const uint64_t priv = 0x7b00000000ull + i * 4096 + slot;  // 组件放的是指针
            CHECK(g.decode(vp9(i == 0, true) + std::vector<uint8_t>(i % 7 * 30000, 0x5a), priv));
            uint64_t back = 0;
            CHECK(g.get(buffer, &back) && back == priv);
            CHECK(!g.get(buffer, &back));
        }
        g.destroy();
        return;
    }
    CHECK(g.decode(first(codec), 0));
    g.pull(buffer);
    CHECK(g.back.empty());
    const int order[] = {0, 4, 2, 1, 3, 8, 6, 5, 7};
    for (int n = 0; n < 5; n++)
        for (int i = 0; i < 9; i++) {
            const uint64_t pts = (uint64_t)(n * 9 + order[i]) * 16667;
            CHECK(g.decode(padded(pic(codec, n == 0 && i == 0), i % 3 == 2 ? 300000 : 0), pts));
            fed.push_back(pts), g.pull(buffer);
        }
    g.drain(buffer);
    std::sort(fed.begin(), fed.end());
    CHECK(g.back == fed, "%d 格 %d：还了 %zu，该 %zu", codec, slot, g.back.size(), fed.size());
    g.destroy();
}

static void playing() {
    gPhone.depth = 2;
    App a;
    Prog p;
    CHECK(p.err == 0 && guest_state().codecs == 0xe, "%ld %x", p.err, guest_state().codecs);
    for (int c : {kAvc, kHevc}) play(a, p, c, 0, 7 + c);
    play(a, p, kVp9, 16, 7);
    const auto shots = a.k.taken();
    CHECK(shots.size() == 45 * 2 + 40, "%zu", shots.size());
    CHECK(guest_state().late == 0);
}

// 一个服务里四路，另一个程序也在放，gralloc 在旁边
static void many() {
    gPhone.delay = 1, gPhone.depth = 2;
    App a;
    Prog p, q;
    CHECK(!p.err && !q.err);
    std::atomic<bool> over{false};
    std::thread side([&] { while (!over) guest_gralloc(), nap(1); });
    std::vector<std::thread> t;
    const int slots[] = {0, 16, 8, 24};
    for (int i = 0; i < 4; i++) t.emplace_back([&, i] { play(a, p, 1 + i % 3, slots[i], 20 + i); });
    t.emplace_back([&] { play(a, q, kVp9, 0, 30); });
    t.emplace_back([&] { play(a, q, kAvc, 16, 31); });
    for (auto& x : t) x.join();
    over = true, side.join();
    CHECK(guest_state().late == 0);
}

// 画面写回客户机的内存：正好在那一格，不碰下一格；放不下就不写，帧照还
static void memory() {
    App a;
    Prog p;
    CHECK(!p.err);
    for (int codec : {(int)kAvc, (int)kVp9}) {
        Goldfish g(p, codec, 0, 100), n(p, codec, 16, 100, 64, 64);
        uint8_t *m = guest_mem(p.d, 0) + 4096, *next = guest_mem(p.d, 16);
        const size_t y = 1920 * 1080, size = y * 3 / 2;
        memset(m, 0xee, size + 1000), memset(next, 0xdd, 256), memset(next + 4096, 0xcc, 8192);
        if (!g.vp()) CHECK(g.decode(first(codec), 0));
        CHECK(g.decode(g.vp() ? vp9(true, true) : pic(codec, true), 37000));
        uint64_t pts = 0;
        if (!g.vp()) g.flush();
        CHECK(g.get(-1, &pts) && pts == 37000);
        const uint8_t luma = g.vp() ? 33 : 37;
        CHECK(m[0] == luma && m[y - 1] == luma && m[y] == 100 && m[y * 5 / 4 - 1] == 100 && m[y * 5 / 4] == 150 && m[size - 1] == 150 && m[size] == 0xee, "%d %d %d %d", m[0], m[y], m[size - 1], m[size]);
        CHECK(next[0] == 0xdd && next[4096] == 0xcc && next[4096 + 8191] == 0xcc);

        Goldfish near(p, codec, 1, 100, 64, 64);  // 紧挨着又开一路：1080p 的放不下了
        memset(m, 0xee, size), memset(guest_mem(p.d, 1), 0xbb, 4096);
        CHECK(g.decode(g.vp() ? vp9(true, true) : pic(codec, true), 38000));
        if (!g.vp()) g.flush();
        CHECK(g.get(-1, &pts) && pts == 38000 && m[4096] == 0xee && guest_mem(p.d, 1)[0] == 0xbb);
        near.destroy(), g.destroy(), n.destroy();
    }
    CHECK(guest_state().late == 0);
}

// 乱写的参数：组件看得懂的「没有」，不是错误；后面还能放
static void nonsense() {
    App a;
    Prog p;
    Goldfish g(p, kAvc, 0);
    a.k.buffers[7] = {1920, 1080};
    uint64_t pts;
    Goldfish x = g;
    x.handle += 1;
    CHECK(x.decode(padded(idr(), 200000), 1) && !x.get(7, &pts) && !x.err);  // 句柄不对
    x = g, x.slot = 9;
    CHECK(x.decode(padded(idr(), 200000), 1) && !x.get(7, &pts) && !x.err);  // 没开过的格
    x = g, x.codec = kHevc;
    CHECK(x.decode(idr(), 1) && !x.get(7, &pts) && !x.err);
    x = g, x.codec = kVp9;
    CHECK(x.decode(idr(), 1) && !x.get(7, &pts) && !x.err);
    for (auto v : std::vector<std::vector<uint64_t>>{{300, 64, 64}, {200, 0, 64}, {200, ~0ull, 64}}) CHECK(at<uint64_t>(x.op(0, v)) == 0 && !x.err);
    x = g, x.slot = 20;
    for (auto v : std::vector<std::vector<uint64_t>>{{300, 64, 64}, {200, 0, 64}, {200, 1ull << 33, 64}}) CHECK(at<uint64_t>(x.op(0, v)) == 0 && !x.err);
    CHECK(x.op(2, {1, 4096, (16u << 20) + 1, 0}) && x.err == -EINVAL);
    for (int id : {7, 999, -7, 0, INT32_MIN}) {
        static uint64_t n = 0;
        CHECK(g.decode(n ? slice() : first(kAvc) + idr(), n));
        n++;
        g.pull(id);
    }
    g.drain(7);
    CHECK(g.back.size() == 5, "%zu", g.back.size());
    CHECK(guest_state().late == 0);
}

// 跳进度、换大小、播放器没了
static void life() {
    App a;
    a.k.buffers[7] = {1920, 1080};
    {
        Prog p;
        Goldfish g(p, kAvc, 0);
        CHECK(g.decode(first(kAvc), 0));
        for (int i = 0; i < 6; i++) CHECK(g.decode(pic(kAvc, !i), i));
        uint64_t pts;
        g.flush();
        CHECK(!g.get(-1, &pts));
        g.destroy(), g.init();
        CHECK(g.decode(pic(kAvc, true), 900));
        g.drain(7);
        CHECK(g.back == std::vector<uint64_t>{900}, "%zu", g.back.size());
        const uint8_t* r = g.op(5, {g.handle, 1280, 720, 1280, 720, 0});
        CHECK(at<uint64_t>(r) == g.handle);
        g.w = 1280, g.h = 720;
        CHECK(g.decode(first(kAvc) + idr(), 901));
        g.drain(7);
        CHECK(g.back.size() == 2 && alive() == 1);
        Goldfish v(p, kVp9, 16);
        CHECK(v.decode(vp9(true, true), 5) && v.get(7, &pts) && alive() == 2);
        {
            std::lock_guard<std::mutex> l(gPhone.m);
            gPhone.w = 1280, gPhone.h = 720;
        }
        int w = 0, h = 0;
        CHECK(v.decode(vp9(true, true, 1280, 720), 6) && v.get(7, &pts, &w, &h) && pts == 6 && w == 1280 && h == 720);
    }
    for (int i = 0; i < 1000 && alive(); i++) nap(1);  // 没有 Destroy，文件一关全收掉
    CHECK(alive() == 0 && guest_state().files == 0);
    std::vector<std::unique_ptr<Prog>> ps;
    for (int i = 0; i < 9; i++) {
        ps.push_back(std::make_unique<Prog>());
        CHECK(ps.back()->err == (i < 8 ? 0 : -EBUSY));
    }
    for (int i = 0; i < 8; i++) Goldfish(*ps[i], kHevc, 0);  // 两边的上限是同一个数
    ps.clear();
    Prog p;
    CHECK(!p.err);
    Goldfish g(p, kVp9, 0);
    uint64_t pts;
    CHECK(g.decode(vp9(true, true), 77) && g.get(7, &pts, &g.w, &g.h) && pts == 77);
}

// 等着、送着的时候被杀：马上走，那一格还能用
static void killed() {
    gPhone.depth = 2;
    App a;
    a.k.buffers[7] = {1920, 1080};
    Prog p;
    Goldfish g(p, kVp9, 3);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.silent = {"hw.vp9", "sw.vp9"};
    }
    CHECK(g.decode(vp9(true, true), 1));
    uint64_t pts;
    std::thread t([&] { CHECK(!g.get(7, &pts) && g.err == -EINTR); });
    nap(50);
    auto t0 = Clock::now();
    __atomic_store_n(&g.killed, 1, __ATOMIC_SEQ_CST);
    t.join();
    CHECK(since(t0) < 100, "%lld", since(t0));
    g.killed = 0;
    for (int i = 0; i < 8; i++) {  // 16 MiB 送到一半
        Goldfish b = g;
        b.slot = 0, b.killed = 0;
        std::thread u([&] { b.decode(std::vector<uint8_t>(16u << 20, 1), 1); });
        usleep(i * 1500);
        __atomic_store_n(&b.killed, 1, __ATOMIC_SEQ_CST);
        u.join();
        CHECK(b.err == -EINTR || !b.err);
    }
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.silent.clear();
    }
    g.destroy(), nap(1100), g.init();  // 上一条在渲染器里最多再等一秒
    CHECK(g.decode(vp9(true, true), 9) && g.get(7, &pts) && pts == 9);
    play(a, p, kAvc, 0, 8);
    CHECK(guest_state().late == 0);
}

// 手机的解码器一张不出、卡死：客户机等的都不到内核的三秒，时刻照样还清
static void stuck(bool hang) {
    if (!hang) gPhone.silent = {"hw.avc", "sw.avc"};
    App a;
    a.k.buffers[7] = {1920, 1080};
    Prog p;
    Goldfish g(p, kAvc, 0);
    if (!hang) g.color = 2;  // 一张都没有过：不知道
    CHECK(g.decode(first(kAvc) + idr(), 0));
    nap(50);
    auto set = [](bool on) {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.hang = on;
        gPhone.cv.notify_all();
    };
    set(hang);
    g.pull(7);
    std::vector<uint64_t> fed = {0};
    for (uint64_t i = 1; i < 20; i++) {
        const auto t0 = Clock::now();
        CHECK(g.decode(slice(), i));
        g.pull(7), fed.push_back(i);
        CHECK(since(t0) < 2200, "%lld", since(t0));
    }
    g.drain(7);
    once(g.back, fed);
    CHECK(guest_state().late == 0, "内核等满 %u 次", guest_state().late);
    set(false);
}

// App 没了：等着的马上醒，按「没有」接着走
static void gone() {
    auto a = std::make_unique<App>();
    a->k.buffers[7] = {1920, 1080};
    Prog p;
    Goldfish g(p, kVp9, 0);
    {
        std::lock_guard<std::mutex> l(gPhone.m);
        gPhone.silent = {"hw.vp9", "sw.vp9"};
    }
    CHECK(g.decode(vp9(true, true), 1));
    uint64_t pts;
    Clock::time_point t0;
    std::thread t([&] { CHECK(!g.get(7, &pts) && !g.err && since(t0) < 300); });
    nap(50);
    t0 = Clock::now();
    a.reset();
    t.join();
    CHECK(alive() == 0 && g.decode(vp9(true, true), 1) && !g.get(7, &pts) && !g.err);
    Prog q;
    CHECK(q.err == -EIO);
}

// 没有名单：组件开不了，得到的是错误，不是假的画面
static void nothingGiven() {
    App a("");
    Prog p;
    CHECK(p.err == -ENODEV && guest_state().codecs == 0);
    guest_gralloc();
}

int main(int argc, char** argv) {
    setvbuf(stdout, nullptr, _IONBF, 0);
    const std::vector<std::pair<const char*, void (*)()>> all = {{"layout", layout}, {"playing", playing}, {"many", many}, {"memory", memory}, {"nonsense", nonsense},
                                                                 {"life", life}, {"killed", killed}, {"silent", [] { stuck(false); }}, {"hung", [] { stuck(true); }}, {"gone", gone}, {"nothingGiven", nothingGiven}};
    int bad = 0;
    for (auto& [name, f] : all) {
        if (argc > 1 && strcmp(argv[1], name)) continue;
        const auto t0 = Clock::now();
        const pid_t pid = fork();
        if (!pid) {
            reset();
            f();
            for (int i = 0; i < 300 && gPics > 0; i++) nap(10);
            CHECK(gPics == 0, "漏了 %d 张图", gPics.load());
            exit(gBad != 0);
        }
        int st = 1;
        waitpid(pid, &st, 0);
        bad += st != 0;
        printf("%s %s（%lld 毫秒）\n", st ? "坏" : "好", name, since(t0));
    }
    return bad != 0;
}
