// 手机建不出图形上下文、切不过去时，客户机的应用看到什么：真的 vmgfx + gfxstream + Mesa，这里当虚拟机，假的 libEGL（fake_egl.cpp）造失败。
// 真机上见过：建上下文失败被渲染器吞掉，应用以为成功了，glGetIntegerv(GL_MAX_TEXTURE_IMAGE_UNITS) 却是 0，Skia 建第一张纹理时就崩。
// 由 check-gfx.sh 运行。ctx_gl_test [on|off|v168]：off = VMGFX_CTX_GUARD=0，和原来一样（失败变成 0），证明这些失败造得出来；
// v168 = VMGFX_CTX_SAVE=0，只重试，不等、不收、不省，证明「手机只给 32 个」时真的会建不出来
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <dirent.h>
#include <algorithm>
#include <atomic>
#include <deque>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <string>
#include <thread>
#include <vector>

#include "../vmgfx.h"
#include "fake_egl.h"
#include "gles2_opcodes.h"
#include "renderControl_opcodes.h"

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

constexpr uint32_t kOpen = 1, kData = 2, kClose = 3;
constexpr int kMaxTex = 0x8872, kMaxTexSize = 0x0D33, kMaxUbo = 0x8A2F, kRedBits = 0x0D52;
constexpr uint32_t kEs31 = 4;  // GLESApi_3_1：安卓 14 的客户机要 ES2 时实际要的是这个

static std::string bytes(const std::vector<uint32_t>& v) { return std::string((const char*)v.data(), v.size() * 4); }

struct Vm {
    int fd = -1;
    std::mutex tx, rx;
    std::condition_variable cv;
    std::map<uint32_t, std::string> in;
    std::thread reader;
    std::atomic<uint32_t> next{1};
    explicit Vm(const std::string& path) {
        for (int i = 0; i < 1000 && fd < 0; i++) {
            fd = socket(AF_UNIX, SOCK_STREAM, 0);
            sockaddr_un sun{};
            sun.sun_family = AF_UNIX;
            strcpy(sun.sun_path, path.c_str());
            if (connect(fd, (sockaddr*)&sun, sizeof(sun))) close(fd), fd = -1, usleep(10000);
        }
        reader = std::thread([this] {
            uint32_t h[3];
            while (recv(fd, h, 12, MSG_WAITALL) == 12) {
                std::string d(h[2], '\0');
                if (h[2] && recv(fd, &d[0], h[2], MSG_WAITALL) != (ssize_t)h[2]) break;
                std::lock_guard<std::mutex> l(rx);
                if (h[1] == kData) in[h[0]] += d;
                cv.notify_all();
            }
        });
    }
    ~Vm() { shutdown(fd, SHUT_RDWR), reader.join(), close(fd); }
    void msg(uint32_t id, uint32_t type, const std::string& d) {
        const std::string b = bytes({id, type, (uint32_t)d.size()}) + d;
        std::lock_guard<std::mutex> l(tx);
        if (write(fd, b.data(), b.size()) != (ssize_t)b.size()) perror("write");
    }
    // 新内核（补丁 0196）打开时带上是哪个进程：pid 和 16 字节的名字
    uint32_t open(const char* name, uint32_t pid = 0, const char* comm = "") {
        const uint32_t id = next++;
        char who[16] = "";
        snprintf(who, sizeof(who), "%s", comm);
        msg(id, kOpen, pid ? bytes({pid}) + std::string(who, 16) : ""), msg(id, kData, std::string(name) + std::string(1, '\0'));
        return id;
    }
    std::string wait(uint32_t id, size_t n) {
        std::unique_lock<std::mutex> l(rx);
        cv.wait_for(l, std::chrono::seconds(60), [&] { return in[id].size() >= n; });
        std::string r = in[id];
        in.erase(id);
        return r;
    }
};

// 客户机里一个用图形的进程（一条线程）：GLProcessPipe 拿编号，opengles 送指令，和 libOpenglSystemCommon 一样
struct Proc {
    Vm& vm;
    uint32_t pp, gl;
    explicit Proc(Vm& vm, uint32_t pid = 0, const char* comm = "") : vm(vm) {
        pp = vm.open("pipe:GLProcessPipe", pid, comm);
        vm.msg(pp, kData, bytes({100}));
        const std::string puid = vm.wait(pp, 8);
        CHECK(puid.size() == 8);
        gl = vm.open("pipe:opengles");
        vm.msg(gl, kData, bytes({0, OP_rcSetPuid, 16}) + puid);
    }
    ~Proc() { exit(); }
    void exit() {  // 进程没了：内核把两条 pipe 都关掉
        if (!gl) return;
        vm.msg(gl, kClose, ""), vm.msg(pp, kClose, "");
        gl = 0;
    }
    uint32_t call(uint32_t op, std::vector<uint32_t> a) {
        a.insert(a.begin(), {op, (uint32_t)(8 + 4 * a.size())});
        vm.msg(gl, kData, bytes(a));
        const auto r = vm.wait(gl, 4);
        uint32_t v = 0xdeadbeef;
        if (r.size() == 4) memcpy(&v, r.data(), 4);
        else CHECK(!"没有回话");
        return v;
    }
    uint32_t context(uint32_t share = 0, uint32_t es = kEs31) { return call(OP_rcCreateContext, {0, share, es}); }
    bool fence() {  // 换缓冲时的栅栏：回的是 8 字节的句柄（0 = 没建成）和 8 字节的线程
        vm.msg(gl, kData, bytes({OP_rcCreateSyncKHR, 32, 0x3144, 0, 0, 1, 8, 8}));
        const auto r = vm.wait(gl, 16);
        uint64_t h = 0;
        CHECK(r.size() == 16);
        memcpy(&h, r.data(), std::min<size_t>(8, r.size()));
        return h != 0;
    }
    uint32_t surface() { return call(OP_rcCreateWindowSurface, {0, 1, 1}); }
    uint32_t current(uint32_t c, uint32_t s) { return call(OP_rcMakeCurrent, {c, s, s}); }
    void tell(uint32_t op, std::vector<uint32_t> a) {  // 不等回话的
        a.insert(a.begin(), {op, (uint32_t)(8 + 4 * a.size())});
        vm.msg(gl, kData, bytes(a));
    }
    int raw(uint32_t what) { return (int)call(OP_glGetIntegerv, {what, 4}); }
    // 安卓 14 客户机的 GL2Encoder::safe_glGetIntegerv：前后各问一次 glGetError，后面那次有错就不要答案（变量还是预先填的 0）。
    // 驱动什么都不写时，回话里是缓冲里留下的上一次回话，也就是前面那次 glGetError 的 0
    int get(uint32_t what) {
        error();
        const int v = raw(what);
        return error() ? 0 : v;
    }
    uint32_t texture() { return call(OP_glGenTextures, {1, 4}); }
    uint32_t error() { return call(OP_glGetError, {}); }
    // 应用头一次画：建上下文、小窗面、切过去。安卓 14 的客户机不看切没切成
    uint32_t start() {
        const uint32_t c = context();
        if (c) current(c, surface());
        return c;
    }
};

// 一个有界面的应用：和安卓的画图线程一样建上下文、小窗面、窗口面，每帧往缓冲里画完送出去、建一个栅栏
struct App {
    Proc p;
    uint32_t c1, c2, pb, win[2], cb[2];
    explicit App(Vm& vm) : p(vm) {
        c1 = p.context(), c2 = p.context(c1), pb = p.surface();
        for (auto& w : win) w = p.call(OP_rcCreateWindowSurface, {0, 64, 64});
        for (auto& c : cb) c = p.call(OP_rcCreateColorBuffer, {64, 64, 0x1908});
        CHECK(c1 && c2 && pb && win[0] && win[1] && cb[0] && cb[1]);
    }
    void tell(uint32_t op, std::vector<uint32_t> a) { p.tell(op, a); }
    void draw() {
        CHECK(p.current(c2, pb) == 1 && p.texture() != 0);
        for (uint32_t w : win) {  // 换窗口：旧窗口还记着这个上下文
            CHECK(p.current(c1, w) == 1);
            for (uint32_t c : cb) {
                tell(OP_rcSetWindowColorBuffer, {w, c});
                tell(OP_glClear, {0x4000});
                tell(OP_rcFlushWindowColorBufferAsync, {w});
            }
        }
        CHECK(p.texture() != 0 && p.error() == 0);
    }
    void leave() {
        p.current(0, 0);
        for (uint32_t c : {c2, c1}) tell(OP_rcDestroyContext, {c});
        for (uint32_t w : {win[0], win[1], pb}) tell(OP_rcDestroyWindowSurface, {w});
        for (uint32_t c : cb) tell(OP_rcCloseColorBuffer, {c});
        p.error();  // 等上面的都做完
    }
};

static std::string slurp(const std::string& f) {
    std::ifstream i(f);
    return std::string(std::istreambuf_iterator<char>(i), {});
}
static std::string status() {
    char b[8192];
    vmgfx_ctx_wait(0, b, sizeof(b));
    return b;
}
static int num(const std::string& s, const std::string& w) {  // 「w 」后面的数
    const size_t p = (" " + s).find(" " + w + " ");
    return p == std::string::npos ? -1 : atoi(s.c_str() + p + w.size() + 1);
}
static int count(const std::string& s, const char* w) {
    int n = 0;
    for (size_t p = 0; (p = s.find(w, p)) != std::string::npos; p += strlen(w)) n++;
    return n;
}

// 手机只给 32 个（v168 在主力机上 6 次都是这样）。64 个应用来来去去，同时最多 14 个活着，每个两个上下文；有的退出，有的只是切到后台：
// 不画了，上下文还占着。真的虚拟机里由 App 请系统 send-trim-memory，应用的画图线程自己销毁；这里照着做：
// 有人催才放，老的先放，正在用的（最后 4 个）不动。回到前台再建
template <class Live>
static void limit32(Vm& vm, FakeEgl& f, Live live, int (*liveNow)(), int base, bool saves, int units) {
    struct UiApp {
        Proc p;
        uint32_t c[2] = {}, s;
        std::mutex lock;  // 画图的线程和来收的线程，真的里面是同一条线程排队
        explicit UiApp(Vm& vm, int i) : p(vm, 1000 + i, ("app" + std::to_string(i)).c_str()), s(p.surface()) {}
        bool draw(int units) {
            std::lock_guard<std::mutex> l(lock);
            for (auto& x : c)
                if (!x && !(x = p.context())) return false;
            return p.current(c[1], s) == 1 && p.texture() && p.current(c[0], s) == 1 && p.get(kMaxTex) == units && p.texture() && p.error() == 0;
        }
        void die() {
            std::lock_guard<std::mutex> l(lock);
            p.exit();
        }
        int trim() {
            std::unique_lock<std::mutex> l(lock, std::try_to_lock);
            if (!l || !p.gl) return 0;  // 刚回到前台，或者死了
            p.current(0, 0);
            int n = 0;
            for (auto& x : c)
                if (x) p.tell(OP_rcDestroyContext, {x}), x = 0, n++;
            p.error();
            return n;
        }
    };
    std::mutex lock;
    std::deque<std::shared_ptr<UiApp>> apps;
    std::atomic<bool> done{false};
    std::atomic<int> asked{0}, waited{0}, gave{0};
    std::thread relief;
    f.limit = 32;
    if (saves) {
        relief = std::thread([&] {  // CtxRelief.java 做的事
            char b[8192];
            while (!done) {
                const int want = vmgfx_ctx_wait(200, b, sizeof(b));
                if (!want) continue;
                (want == 2 ? waited : asked)++;
                usleep(want == 2 ? 300000 : 700000);  // 在虚拟机里跑脚本要这么久
                std::vector<std::shared_ptr<UiApp>> back;
                {
                    std::lock_guard<std::mutex> l(lock);
                    for (size_t i = 0; i + 4 < apps.size() && back.size() < 6; i++)
                        if (apps[i]->c[0] || apps[i]->c[1]) back.push_back(apps[i]);
                }
                for (auto& a : back) gave += a->trim();
            }
        });
        for (int i = 0; i < 100; i++) usleep(2000);  // 等它开始听
    }
    int bad = 0, most = 0, again = 0;
    for (int i = 0; i < 64; i++) {
        auto a = std::make_shared<UiApp>(vm, i);
        std::shared_ptr<UiApp> old, back;
        {
            std::lock_guard<std::mutex> l(lock);
            if (apps.size() >= 14) old = apps[i % 3], apps.erase(apps.begin() + i % 3);  // 老的死了，没有打招呼
            if (i % 4 == 3) back = apps[0], apps.erase(apps.begin()), apps.push_back(back);  // 老的回到前台
            apps.push_back(a);
        }
        if (old) old->die(), old.reset();
        if (back) again += !back->c[0], bad += !back->draw(units);
        bad += !a->draw(units);
        most = std::max(most, liveNow());
    }
    const std::string s = status();
    fprintf(stderr, "手机只给 32 个，64 个应用来来去去：没建好 %d，最多同时 %d 个，回到前台重建 %d 个；催了 %d 次、急的 %d 次，后台放掉 %d 个\n%s", bad,
            most, again, asked.load(), waited.load(), gave.load(), s.c_str());
    CHECK(most <= 32);
    if (saves) {
        CHECK(bad == 0 && again > 0 && gave > 0 && asked + waited > 0);
        CHECK(s.find(" 1063 app63\n") != std::string::npos && num(s, "lost") == 0);
        CHECK(num(s, "live") == liveNow());
    } else {
        CHECK(bad > 0);  // 原来就是这样崩的
    }
    done = true;
    if (relief.joinable()) relief.join();
    std::vector<std::shared_ptr<UiApp>> all(apps.begin(), apps.end());
    if (saves) {
        for (auto& a : all) a->trim();
        CHECK(live(base) == base);
        // 全是正在用的，没有后台的可收：等满时间照实说建不出来；另一个还在等的时候有人退出，马上就轮到它
        std::thread listen([&] { char b[8192]; for (done = false; !done;) vmgfx_ctx_wait(100, b, sizeof(b)); });
        usleep(100000);
        std::deque<std::unique_ptr<Proc>> busy;
        while (liveNow() < 31) {
            busy.push_back(std::make_unique<Proc>(vm));
            CHECK(busy.back()->start() != 0);
        }
        Proc last(vm), more(vm);
        const auto ms = [] { return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count(); };
        auto t = ms();
        CHECK(last.start() != 0);  // 留给显示窗口的那个，等不到别人放才给应用
        const auto held = ms() - t;
        t = ms();
        CHECK(more.start() == 0);
        const auto full = ms() - t;
        CHECK(last.get(kMaxTex) == units && last.texture());
        usleep(2100000);
        std::thread quit([&] { usleep(500000), busy.pop_front(), busy.pop_front(); });
        t = ms();
        CHECK(more.start() != 0 && more.get(kMaxTex) == units);
        const auto freed = ms() - t;
        quit.join();
        fprintf(stderr, "都在用：最后一个等了 %d 毫秒，建不出来的等了 %d 毫秒，有人退出后 %d 毫秒就建好\n", (int)held, (int)full, (int)freed - 500);
        CHECK(full >= 3900 && full < 4800 && freed < 1500 && held >= 1400 && held < 2500 && num(status(), "lost") == 1 && num(status(), "cap") > 0);
        done = true;
        listen.join();
        char b[64];
        // 只看一眼不能把「有人在等」拿走：App 正慢慢收着「快到了」的那一轮，看到了就得马上改急的
        while (liveNow() < 32) busy.push_back(std::make_unique<Proc>(vm)), busy.back()->start();
        usleep(2100000);
        vmgfx_ctx_wait(1, b, sizeof(b));
        std::thread waiting([&] { Proc p(vm); CHECK(p.start() == 0); });
        usleep(500000);
        CHECK(vmgfx_ctx_wait(0, b, sizeof(b)) == 2 && vmgfx_ctx_wait(0, b, sizeof(b)) == 2);
        CHECK(vmgfx_ctx_wait(10, b, sizeof(b)) == 2 && vmgfx_ctx_wait(0, b, sizeof(b)) == 0);
        waiting.join();
        vmgfx_ctx_wait(-1, b, sizeof(b));  // 不听了：和原来一样，等 230 毫秒就算了
        CHECK(strlen(b) < sizeof(b));
        while (liveNow() < 32) busy.push_back(std::make_unique<Proc>(vm)), busy.back()->start();
        Proc none(vm);
        t = ms();
        CHECK(none.start() == 0 && ms() - t < 1000);
    }
    all.clear(), apps.clear();
    f.limit = 0;
    CHECK(live(base) == base);
}

int main(int argc, char** argv) {
    const bool off = argc > 1 && !strcmp(argv[1], "off"), v168 = argc > 1 && !strcmp(argv[1], "v168"), saves = !off && !v168;
    setenv("VMGFX_CTX_GUARD", off ? "0" : "1", 1);
    setenv("VMGFX_CTX_SAVE", v168 ? "0" : "1", 1);
    char dir[] = "/tmp/vmctxXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string sock = std::string(dir) + "/pipe", log = std::string(dir) + "/log";
    vmgfx_log_file(log.c_str());
    std::thread([&] { vmgfx_run(sock.c_str(), 320, 640); }).detach();
    auto vm = std::make_unique<Vm>(sock);
    void* lib = dlopen("libEGL.so", RTLD_NOW)  /* 和渲染器用的是同一份 */;
    auto get = lib ? (FakeEgl * (*)()) dlsym(lib, "fake_egl") : nullptr;
    auto liveNow = lib ? (int (*)())dlsym(lib, "fake_egl_live") : nullptr;
    if (!get || !liveNow) return fprintf(stderr, "失败 没用上假的 libEGL.so\n"), 1;
    FakeEgl& f = *get();
    auto live = [&](int want) {  // 等到剩 want 个（进程退出以后清理要一会儿）
        for (int i = 0; i < 6000 && liveNow() != want; i++) usleep(5000);  // 机器忙时 3 秒不够；真漏了的等多久都回不来
        return liveNow();
    };

    int units, size, ubo;
    {
        Proc a(*vm);
        CHECK(a.start() != 0);
        units = a.get(kMaxTex), size = a.get(kMaxTexSize), ubo = a.get(kMaxUbo);
        CHECK(units > 0 && size > 0 && ubo > 0 && a.texture() != 0 && a.error() == 0);
        CHECK(f.creates > 0);  // 渲染器用上了假的
    }
    fprintf(stderr, "正常：GL_MAX_TEXTURE_IMAGE_UNITS = %d\n", units);
    usleep(300000);
    const int base = liveNow();
    {   // 渲染器自己的：公用的 1 个、等栅栏的 4 个。原来还有共享的根 1 个、从来不用的读回 2 个
        const std::string s = status();
        fprintf(stderr, "刚起来：%s", s.c_str());
        CHECK(base == (saves ? 5 : 8) && num(s, "live") == base && num(s, "save") == saves);
        CHECK(num(s, "shared") == (saves ? 1 : 2) && num(s, "sync") == 4 && num(s, "readback") == (saves ? 0 : 2) && num(s, "window") == 0);
        CHECK(s.find("\np ") == std::string::npos);
    }

    // 一、建上下文一直失败
    for (int e : {0x3003, 0x300E, 0x3006}) {  // BAD_ALLOC、CONTEXT_LOST、BAD_CONTEXT
        Proc a(*vm);
        f.error = e, f.failCreate = 1000;
        const uint32_t c = a.context();
        f.failCreate = 0;
        if (off) {  // 原来：说建好了，切过去也说行，纹理名字也有，上限却是 0 —— 和真机崩溃的现场一样
            const uint32_t s = a.surface(), cur = a.current(c, s), t = a.texture();
            const int u = a.get(kMaxTex);
            fprintf(stderr, "建上下文失败（0x%x）：rcCreateContext %s，rcMakeCurrent %u，glGenTextures %s，glGetError %u，上限 %d\n", e,
                    c ? "非零" : "0", cur, t ? "非零" : "0", a.error(), u);
            CHECK(c != 0 && cur == 1 && t != 0 && u == 0);
        } else {
            CHECK(c == 0);
            // 应用再试一次就好了
            CHECK(a.start() != 0 && a.get(kMaxTex) == units && a.texture() != 0);
        }
    }
    // 二、只失败一两次：这边自己再试，应用不知道
    for (int n : {1, 2}) {
        Proc a(*vm);
        f.error = 0x3003, f.failCreate = n;
        const uint32_t c = a.start();
        CHECK(off ? a.get(kMaxTex) == 0 : c != 0 && a.get(kMaxTex) == units);
        f.failCreate = 0;
    }
    CHECK(live(base) == base);
    // 三、上下文用完（KGSL 每个进程有上限）：满了以后老的照常，新的说建不出来；有进程退出就又能建
    if (off) {
        f.limit = base + 1;
        Proc a(*vm), b(*vm);
        CHECK(a.start() != 0 && a.get(kMaxTex) == units);
        const uint32_t c = b.start(), t = b.texture();
        const int u = b.get(kMaxTex);
        fprintf(stderr, "上下文用完：rcCreateContext %s，glGenTextures %s，上限 %d\n", c ? "非零" : "0", t ? "非零" : "0", u);
        CHECK(c != 0 && t != 0 && u == 0);
        f.limit = 0;
    } else {
        f.limit = base + 6;
        std::deque<std::unique_ptr<Proc>> all;
        for (int i = 0; i < 6; i++) {
            all.push_back(std::make_unique<Proc>(*vm));
            CHECK(all.back()->start() != 0 && all.back()->get(kMaxTex) == units);
        }
        Proc more(*vm);
        CHECK(more.context() == 0 && more.context() == 0);
        for (auto& p : all) CHECK(p->texture() != 0 && p->get(kMaxUbo) == ubo && p->error() == 0);
        all.pop_front();
        CHECK(live(base + 5) == base + 5);
        CHECK(more.start() != 0 && more.get(kMaxTex) == units);
        f.limit = 0;
    }
    CHECK(live(base) == base);
    // 四、别的进程正在退出时建上下文：共享的那个不能是正要没的。每轮两个退、两个建
    f.unshared = 0, f.badShare = 0;
    if (!off) {
        f.shareWindowUs = 3000;
        int bad = 0;
        std::vector<std::unique_ptr<Proc>> old;
        for (int i = 0; i < 2; i++) old.push_back(std::make_unique<Proc>(*vm)), old.back()->start();
        for (int i = 0; i < 60; i++) {
            std::vector<std::unique_ptr<Proc>> fresh(2);
            for (auto& p : fresh) p = std::make_unique<Proc>(*vm);
            std::atomic<int> zero{0};
            std::thread quit([&] { usleep(i % 7 * 700), old.clear(); });
            std::vector<std::thread> ts;
            for (auto& p : fresh) ts.emplace_back([&, q = p.get()] { zero += !q->start() || q->get(kMaxTex) != units; });
            for (auto& t : ts) t.join();
            quit.join();
            bad += zero;
            old = std::move(fresh);
        }
        f.shareWindowUs = 0;
        fprintf(stderr, "边退边建 60 轮：没建好 %d，共享句柄失效 %d，没有共享 %d\n", bad, f.badShare.load(), f.unshared.load());
        CHECK(bad == 0 && f.badShare == 0 && f.unshared == 0);
    }
    CHECK(live(base) == base);
    // 五、切不过去
    {
        Proc a(*vm);
        const uint32_t c = a.context(), s = a.surface();
        f.error = 0x3003, f.failCurrent = 1000;
        const uint32_t cur = a.current(c, s);
        const int u = a.get(kMaxTex), z = a.get(kMaxTexSize), b = a.get(kMaxUbo);
        const uint32_t t = a.texture();
        fprintf(stderr, "切不过去：rcMakeCurrent %u，glGenTextures %u，上限 %d、%d、%d\n", cur, t, u, z, b);
        CHECK(cur == 0);
        CHECK(off ? u == 0 : u == units && z == size && b == ubo);
        f.failCurrent = 0;
        CHECK(a.current(c, s) == 1 && a.get(kMaxTex) == units && a.texture() != 0);
    }
    CHECK(live(base) == base);  // 上一个收拾干净了再来，不然那一次失败会落到它头上
    {
        Proc a(*vm);  // 只失败一次
        const uint32_t c = a.context(), s = a.surface();
        f.failCurrent = 1;
        CHECK(a.current(c, s) == (off ? 0 : 1));
        f.failCurrent = 0;
        if (!off) CHECK(a.get(kMaxTex) == units && a.texture() != 0);
    }
    // 六、从来没有当前上下文就查
    {
        Proc a(*vm);
        CHECK(a.get(kMaxTex) == (off ? 0 : units));
        CHECK(a.get(kRedBits) == 0);  // 不是上限的不管
    }
    // 七、客户机用 ES1 画的（开机动画）换缓冲时的栅栏；没有当前上下文的渲染器自己借一个，一直建得成
    {
        Proc a(*vm);
        CHECK(a.fence());
        const uint32_t c = a.context(0, 1), c2 = a.context(), s = a.surface();
        CHECK(c && a.current(c, s) == 1);
        bool all = true;
        for (int i = 0; i < 40; i++) all = a.fence() && all;  // 比客户机的 16 条时间线多：旧的会被收走
        CHECK(all == !off && a.current(c2, s) == 1 && a.fence() && a.error() == 0);
    }
    CHECK(live(base) == base);
    // 窗面还在，上下文销毁了：手机上的也要跟着没
    {
        Proc a(*vm);
        const uint32_t c = a.context(), d = a.context(), s = a.surface(), t = a.surface();
        CHECK(a.current(c, s) == 1 && a.current(d, t) == 1 && liveNow() == base + 2);
        a.tell(OP_rcDestroyContext, {c});
        a.error();
        fprintf(stderr, "窗面还在，它的上下文销毁以后：剩 %d 个（该是 1）\n", liveNow() - base);
        CHECK(liveNow() == base + (off ? 2 : 1) && a.get(kMaxTex) == units);
    }
    CHECK(live(base) == base);
    // 一个进程只关了进程的那条 pipe，画图的线程还在：别的进程死了照样要收
    {
        Proc a(*vm);
        a.start();
        vm->msg(a.pp, kClose, "");
        for (int i = 0; i < 10; i++) Proc(*vm).start();
        if (off) usleep(1500000);
        const int now = off ? liveNow() : live(base + 1);
        fprintf(stderr, "前面有一个收不掉的，后面 10 个进程退了：剩 %d 个（该是 1）\n", now - base);
        CHECK(now == base + (off ? 11 : 1));
        vm->msg(a.gl, kClose, "");
        a.gl = 0;
    }
    CHECK(live(base) == base);
    // 很多进程来了又走：上下文不能越攒越多
    for (int i = 0; i < 150; i++) {
        Proc a(*vm);
        a.start();
        const uint32_t second = a.context();
        CHECK(second != 0);
        a.texture();
    }
    const int left = live(base);
    fprintf(stderr, "150 个进程来了又走：剩 %d 个上下文（原来 %d）\n", left, base);
    CHECK(left == base);
    // 八、像真的应用那样：每个应用有一条画图线程，两个上下文（第二个共享第一个，给上传图片用），换过窗口，画过、换过几帧。
    // 三种走法：自己收拾好再退、直接被杀（什么都没还）、关虚拟机（一条关闭都没有，只是断开）。
    // 每一轮都是一台新开的虚拟机，在同一个进程里；数不许一轮比一轮多
    auto entries = [](const char* dir) {
        int n = 0;
        if (DIR* d = opendir(dir)) {
            while (dirent* e = readdir(d)) n += e->d_name[0] != '.';
            closedir(d);
        }
        return n;
    };
    auto maps = [] {
        std::ifstream i("/proc/self/maps");
        return (int)std::count(std::istreambuf_iterator<char>(i), {}, '\n');
    };
    int first[3] = {};
    const int left0 = f.exitCurrent;
    for (int round = 0; round < 5; round++) {
        vm.reset();
        vm = std::make_unique<Vm>(sock);
        std::vector<std::unique_ptr<App>> apps;
        const int before = liveNow();
        for (int i = 0; i < 40; i++) apps.push_back(std::make_unique<App>(*vm));
        for (auto& a : apps) a->draw();
        for (auto& a : apps) CHECK(a->p.get(kMaxTex) == units);
        const int each = (liveNow() - before) / (int)apps.size();
        for (int i = 0; i < 20; i++) apps[i]->leave();  // 自己收拾
        for (int i = 0; i < 30; i++) apps[i]->p.exit();  // 0–19 退出，20–29 被杀
        CHECK(live(base + 10 * each) == base + 10 * each);
        const int held = liveNow();
        for (auto& a : apps) a->p.gl = 0;  // 剩下的 10 个不关，直接断开
        vm.reset();
        CHECK(live(base) == base);
        for (int i = 0; i < 100 && entries("/proc/self/task") > (round ? first[0] : 0); i++) usleep(20000);
        const int now[3] = {entries("/proc/self/task"), entries("/proc/self/fd"), maps()};
        fprintf(stderr, "第 %d 台虚拟机：每个应用 %d 个上下文，退出 30 个以后 %d 个，关机后 %d 个；线程 %d，文件 %d，映射 %d\n", round + 1, each,
                held, liveNow(), now[0], now[1], now[2]);
        CHECK(each == 2);
        if (round == 1) memcpy(first, now, sizeof(now));  // 第一轮还在建缓存
        if (round > 1) CHECK(now[0] <= first[0] + 2 && now[1] <= first[1] + 2 && now[2] <= first[2] + 60);
        vm = std::make_unique<Vm>(sock);
    }
    const size_t early = slurp(log).size();  // 下面的「九」只数这以前的
    if (!off) limit32(*vm, f, live, liveNow, base, saves, units);
    fprintf(stderr, "线程退出时还占着上下文：%d\n", f.exitCurrent.load());
    CHECK(f.exitCurrent == left0);
    vm.reset();
    usleep(200000);

    const std::string text = slurp(log);
    if (const char* p = getenv("CTX_LOG")) {
        std::ofstream(p) << text;
    }
    // 九、日志
    CHECK((count(text, "图形上下文：") > 0) == !off);
    CHECK(text.size() > 13 && text[2] == ':' && text[5] == ':' && text[8] == '.' && !text.compare(12, 8, " vmgfx: "));  // 带时刻
    fprintf(stderr, "日志里栅栏没建成的 %d 行\n", count(text, "Failed to create EGL fence sync"));
    CHECK(count(text, "Failed to create EGL fence sync") == (off ? 20 : 0));  // off 有 40 次，写 20 次
    if (!off) {
        const std::string whole = text;
        const std::string text = whole.substr(0, early), late = whole.substr(early);
        CHECK(!count(text, "到了手机的上限"));  // 没到上限的失败不算
        CHECK(count(late, "到了手机的上限") == saves && count(late, "也建不出来：上限是整个 App") == saves);
        CHECK(!saves || count(late, "；占着的：渲染器自己 5；虚拟机 ") > 1);
        CHECK(count(text, "图形上下文：建不出来") >= 4 && count(text, "图形上下文：一时建不出来") == 2 && !count(text, "EGL 0x0") && count(text, "0x3003") > 0 && count(text, "0x300e") > 0);
        CHECK(count(text, "图形上下文：切不过去") >= 1 && count(text, "图形上下文：一时切不过去") == 1);
        CHECK(count(text, "没有当前上下文就查上限 0x8872") >= 1);
        CHECK(count(text, "图形上下文：") <= 45 && count(text, "还有画图的线程没走完") == 1);
    }
    fprintf(stderr, "ctx_gl_test %s：%d 项过，%d 项失败\n", off ? "off" : v168 ? "v168" : "on", gPass, gFail);
    fflush(stderr);
    _exit(gFail ? 1 : 0);
}
