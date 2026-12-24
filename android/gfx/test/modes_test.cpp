// 显示模式表（docs/refresh-rate.md）：真的 vmgfx + gfxstream + Mesa，这里当虚拟机，照 hwc3 的问法从 socket 上问。
// 由 check-gfx.sh 运行（EGL_PLATFORM=surfaceless）。
//   modes_test old    App 没给表：只有一个模式，60 Hz，和以前一样
//   modes_test        给表、连着时换、断开后换尺寸、vsync 线程的快慢
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <string>
#include <thread>
#include <vector>

#include "../vmgfx.h"
#include "frame_buffer.h"
#include "renderControl_opcodes.h"

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static std::string gSock;

// 虚拟机那一端：一条 socket 上一个 opengles pipe
struct Guest {
    int fd = -1;
    std::vector<char> in;
    Guest() {
        for (int i = 0; i < 500 && fd < 0; i++) {
            fd = socket(AF_UNIX, SOCK_STREAM, 0);
            sockaddr_un sun{};
            sun.sun_family = AF_UNIX;
            strcpy(sun.sun_path, gSock.c_str());
            if (connect(fd, (sockaddr*)&sun, sizeof(sun))) close(fd), fd = -1, usleep(10000);
        }
        timeval tv = {20, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        msg(1, nullptr, 0);
        msg(2, "pipe:opengles", 14);
        uint32_t flags = 0;
        msg(2, &flags, 4);
    }
    ~Guest() { close(fd); }
    void msg(uint32_t type, const void* d, uint32_t n) {
        uint32_t h[3] = {1, type, n};
        std::string b((char*)h, 12);
        b.append((const char*)d, n);
        if (write(fd, b.data(), b.size()) != (ssize_t)b.size()) perror("write");
    }
    bool all(void* p, size_t n) {
        for (size_t got = 0; got < n;) {
            ssize_t r = read(fd, (char*)p + got, n - got);
            if (r <= 0) return false;
            got += r;
        }
        return true;
    }
    // 发一条 renderControl 命令，收 want 字节
    std::vector<char> call(uint32_t op, std::vector<uint32_t> args, size_t want) {
        std::vector<uint32_t> q = {op, (uint32_t)(8 + args.size() * 4)};
        q.insert(q.end(), args.begin(), args.end());
        msg(2, q.data(), (uint32_t)q.size() * 4);
        in.clear();
        while (in.size() < want) {
            uint32_t h[3];
            if (!all(h, 12)) return {};
            std::vector<char> d(h[2]);
            if (h[2] && !all(d.data(), h[2])) return {};
            if (h[0] == 1 && h[1] == 2) in.insert(in.end(), d.begin(), d.end());
        }
        return in;
    }
    int num(uint32_t op, std::vector<uint32_t> args = {}) {
        auto r = call(op, args, 4);
        int v = -12345;
        if (r.size() >= 4) memcpy(&v, r.data(), 4);
        return v;
    }
    int count() { return num(OP_rcGetFBDisplayConfigsCount); }
    int active() { return num(OP_rcGetFBDisplayActiveConfig); }
    int param(int cfg, int p) { return num(OP_rcGetFBDisplayConfigsParam, {(uint32_t)cfg, (uint32_t)p}); }
    // hwc3 问的一整张表："id:宽x高,横dpi/竖dpi@帧率"
    std::string table() {
        std::string s;
        for (int i = 0, n = count(); i < n; i++)
            s += std::to_string(i) + ":" + std::to_string(param(i, FB_WIDTH)) + "x" + std::to_string(param(i, FB_HEIGHT)) +
                 "," + std::to_string(param(i, FB_XDPI)) + "/" + std::to_string(param(i, FB_YDPI)) + "@" +
                 std::to_string(param(i, FB_FPS)) + " ";
        return s + "active=" + std::to_string(active());
    }
    std::string extensions() {
        const uint32_t n = 8192;
        auto r = call(OP_rcGetGLString, {0x1F03 /* GL_EXTENSIONS */, n, n}, n + 4);
        return r.empty() ? "" : std::string(r.data(), strnlen(r.data(), n));
    }
};

// 渲染器的 vsync 线程（异步合成的栅栏由它放行）一秒跳几次
static int ticks() {
    auto* fb = gfxstream::host::FrameBuffer::getFB();
    static std::atomic<uint64_t> at;
    auto now = [&] {
        at = ~0ULL;
        fb->scheduleVsyncTask([](uint64_t n) { at = n; });
        for (int i = 0; i < 2000 && at == ~0ULL; i++) usleep(500);
        return at.load();
    };
    now();  // 刚改的周期从这一跳之后才算
    uint64_t a = now();
    usleep(1000000);
    return (int)(now() - a);
}

static bool near(int a, int b) { return a > b * 0.85 && a < b * 1.15; }

int main(int argc, char** argv) {
    const bool old = argc > 1 && !strcmp(argv[1], "old");
    char dir[] = "/tmp/vmmodesXXXXXX";
    if (!mkdtemp(dir)) return 1;
    gSock = std::string(dir) + "/pipe";

    CHECK((vmgfx_caps() & 4) != 0);
    const int three[] = {60, 90, 120}, one[] = {60}, zero[] = {60, 0}, twice[] = {60, 120, 60}, two[] = {60, 144};
    CHECK(vmgfx_set_display_modes(360, 800, nullptr, 1, 0) == -EINVAL);
    CHECK(vmgfx_set_display_modes(360, 800, one, 0, 0) == -EINVAL);
    CHECK(vmgfx_set_display_modes(360, 800, one, 17, 0) == -EINVAL);
    CHECK(vmgfx_set_display_modes(0, 800, one, 1, 0) == -EINVAL);
    CHECK(vmgfx_set_display_modes(360, 800, zero, 2, 0) == -EINVAL);
    CHECK(vmgfx_set_display_modes(360, 800, twice, 3, 0) == -EINVAL);
    vmgfx_set_vsync(120);  // 渲染器还没起来：不管，也不崩
    if (!old) CHECK(vmgfx_set_display_modes(360, 800, three, 3, 0) == 0);

    std::thread run([&] { vmgfx_run(gSock.c_str(), 320, 640); });
    run.detach();
    if (old) {
        Guest g;
        CHECK(g.table() == "0:320x640,160/160@60 active=0");
        CHECK(near(ticks(), 60));
    } else {
        {
            Guest g;
            CHECK(g.extensions().find("ANDROID_EMU_hwc_multi_configs") != std::string::npos);
            const std::string t = "0:360x800,160/160@60 1:360x800,160/160@90 2:360x800,160/160@120 active=0";
            CHECK(g.table() == t);
            CHECK(g.num(OP_rcGetFBParam, {FB_WIDTH}) == 360);
            CHECK(g.num(OP_rcGetFBParam, {FB_HEIGHT}) == 800);
            CHECK(g.param(3, FB_FPS) == -1);
            CHECK(near(ticks(), 60));
            vmgfx_set_vsync(120);
            CHECK(near(ticks(), 120));
            vmgfx_set_vsync(0);
            CHECK(near(ticks(), 120));
            // 连着的这台不受影响，下一台才用
            CHECK(vmgfx_set_display_modes(720, 1280, two, 2, 0) == 1);
            CHECK(g.table() == t);
            // 客户机没打上补丁：趁它还没问，收成一种
            CHECK(vmgfx_set_display_modes(360, 800, one, 1, 1) == 0);
            CHECK(g.table() == "0:360x800,160/160@60 active=0");
            CHECK(vmgfx_set_display_modes(720, 1280, two, 2, 0) == 1);
        }
        usleep(300000);
        {
            Guest g;  // 第二台：另一种分辨率，从 60 重新开始
            CHECK(g.table() == "0:720x1280,160/160@60 1:720x1280,160/160@144 active=0");
            CHECK(g.num(OP_rcGetFBParam, {FB_WIDTH}) == 720);
            CHECK(gfxstream::host::FrameBuffer::getFB()->getWidth() == 720);
            CHECK(gfxstream::host::FrameBuffer::getFB()->getHeight() == 1280);
            CHECK(near(ticks(), 60));
        }
        usleep(300000);
        CHECK(vmgfx_set_display_modes(360, 800, one, 1, 0) == 0);  // 没有虚拟机连着
    }
    vmgfx_stop();
    unlink(gSock.c_str());
    rmdir(dir);
    fprintf(stderr, "modes_test %s：%d 项通过，%d 项失败\n", old ? "old" : "new", gPass, gFail);
    fflush(stderr);
    _exit(gFail ? 1 : 0);
}
