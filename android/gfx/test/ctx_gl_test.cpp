// 手机建不出图形上下文、切不过去时，客户机的应用看到什么：真的 vmgfx + gfxstream + Mesa，这里当虚拟机，假的 libEGL（fake_egl.cpp）造失败。
// 真机上见过：建上下文失败被渲染器吞掉，应用以为成功了，glGetIntegerv(GL_MAX_TEXTURE_IMAGE_UNITS) 却是 0，Skia 建第一张纹理时就崩。
// 由 check-gfx.sh 运行。ctx_gl_test [off]：off = VMGFX_CTX_GUARD=0，和原来一样（失败变成 0），证明这些失败造得出来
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
    uint32_t open(const char* name) {
        const uint32_t id = next++;
        msg(id, kOpen, ""), msg(id, kData, std::string(name) + std::string(1, '\0'));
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
    explicit Proc(Vm& vm) : vm(vm) {
        pp = vm.open("pipe:GLProcessPipe");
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
static int count(const std::string& s, const char* w) {
    int n = 0;
    for (size_t p = 0; (p = s.find(w, p)) != std::string::npos; p += strlen(w)) n++;
    return n;
}

int main(int argc, char** argv) {
    const bool off = argc > 1 && !strcmp(argv[1], "off");
    setenv("VMGFX_CTX_GUARD", off ? "0" : "1", 1);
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
        for (int i = 0; i < 600 && liveNow() != want; i++) usleep(5000);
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
        CHECK(count(text, "图形上下文：建不出来") >= 4 && count(text, "图形上下文：一时建不出来") == 2 && !count(text, "EGL 0x0") && count(text, "0x3003") > 0 && count(text, "0x300e") > 0);
        CHECK(count(text, "图形上下文：切不过去") >= 1 && count(text, "图形上下文：一时切不过去") == 1);
        CHECK(count(text, "没有当前上下文就查上限 0x8872") >= 1);
        CHECK(count(text, "图形上下文：") <= 45 && count(text, "还有画图的线程没走完") == 1);
    }
    fprintf(stderr, "ctx_gl_test %s：%d 项过，%d 项失败\n", off ? "off" : "on", gPass, gFail);
    fflush(stderr);
    _exit(gFail ? 1 : 0);
}
