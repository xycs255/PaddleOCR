// 传感器、定位的服务（vmgfx.h 的 vmgfx_dev_*）：真的 vmgfx，这里当虚拟机，照 goldfish 驱动的样子从 vsock 和 goldfish pipe 连过去。
// 消息的样子来自驱动的源码（sensors：hal 的 qemud 协议；gps：gnss_hw_conn）。由 check-gfx.sh 运行。
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "../vmgfx.h"

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static std::mutex gLock;
static std::string gHeard;
static int gLast;
static void heard(int id, int what, const char* text) {
    std::lock_guard<std::mutex> l(gLock);
    if (what == VMGFX_DEV_OPEN) gLast = id;
    // App 就是这样：传感器一连上马上给两个初值。它们不许抢在 list-sensors 的回答前面
    if (what == VMGFX_DEV_OPEN && !strcmp(text, "sensors")) vmgfx_dev_send(id, "proximity:1", 11);
    gHeard += std::string(what == VMGFX_DEV_OPEN ? "+" : what == VMGFX_DEV_CLOSE ? "-" : "") + text + " ";
}
static std::string take() {
    usleep(150000);
    std::lock_guard<std::mutex> l(gLock);
    return std::exchange(gHeard, "");
}

enum : uint32_t { kOpen = 1, kData = 2, kClose = 3, kVsock = 6, kInput = 7, kBlock = 8, kVsync = 10 };  // 和 vmgfx.cpp 里的一样
#pragma pack(push, 1)
struct Hdr {
    uint64_t srcCid, dstCid;
    uint32_t srcPort, dstPort, len;
    uint16_t type, op;
    uint32_t flags, bufAlloc, fwdCnt;
};
#pragma pack(pop)

struct Guest {
    int fd = -1;
    uint32_t alloc = 65536;
    uint32_t to = 5000;  // 主机的端口
    uint64_t base = 1 << 20;  // 相机的画面放在哪里
    std::string block, input, vsync;  // 触摸事件、手机的 vsync 时刻，收到的原样攒着
    uint32_t biggest = 0;
    explicit Guest(const std::string& path) {
        for (int i = 0; i < 1000 && fd < 0; i++) {
            fd = socket(AF_UNIX, SOCK_STREAM, 0);
            sockaddr_un sun{};
            sun.sun_family = AF_UNIX;
            strcpy(sun.sun_path, path.c_str());
            if (connect(fd, (sockaddr*)&sun, sizeof(sun))) close(fd), fd = -1, usleep(10000);
        }
    }
    ~Guest() { close(fd); }
    void msg(uint32_t id, uint32_t type, const std::string& d = "") {
        uint32_t h[3] = {id, type, (uint32_t)d.size()};
        std::string b = std::string((char*)h, 12) + d;
        if (write(fd, b.data(), b.size()) != (ssize_t)b.size()) perror("write");
    }
    void vs(uint32_t port, uint16_t op, const std::string& d = "", uint32_t fwd = 0) {
        Hdr h{3, 2, port, to, (uint32_t)d.size(), 1, op, 0, alloc, fwd};
        msg(0, kVsock, std::string((char*)&h, sizeof h) + d);
    }
    void open(uint32_t port, const std::string& name) { vs(port, 1), vs(port, 5, "pipe:qemud:" + name + std::string(1, '\0')); }
    // 主机这一阵子发来的全部内容："<端口或 pipe 号>[操作]数据 "
    std::string read(int ms = 300) {
        timeval tv = {ms / 1000, ms % 1000 * 1000};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        std::string out;
        uint32_t h[3];
        while (recv(fd, h, 12, MSG_WAITALL) == 12) {
            std::string d(h[2], '\0');
            if (h[2] && recv(fd, &d[0], h[2], MSG_WAITALL) != (ssize_t)h[2]) break;
            if (h[1] == kVsock) {
                Hdr v;
                memcpy(&v, d.data(), sizeof v);
                if (v.op == 2 || v.op == 6) continue;
                out += std::to_string(v.dstPort) + (v.op == 5 ? "=" + d.substr(sizeof v) : "[断]") + " ";
            } else if (h[1] == kBlock && h[2] > 8) {  // 内核照位置放进那块内存
                uint64_t at;
                memcpy(&at, d.data(), 8);
                CHECK(h[0] == 0 && at >= base && at - base + h[2] - 8 <= block.size());
                if (at >= base && at - base + h[2] - 8 <= block.size()) memcpy(&block[at - base], &d[8], h[2] - 8);
                if (h[2] > biggest) biggest = h[2];
            } else if (h[1] == kInput || h[1] == kVsync) {
                CHECK(h[0] == 0);
                (h[1] == kInput ? input : vsync) += d;
            } else if (h[0]) out += std::to_string(h[0]) + (h[1] == kData ? "=" + d : "[断]") + " ";
        }
        return out;
    }
};

static int send(int id, const std::string& s) { return vmgfx_dev_send(id, s.data(), (int)s.size()); }

// 虚拟基带：rild 连 vsock 5001（vmgfx_set_modem）。连着 5000 的那些不受影响
static void modem(const std::string& sock) {
    static const char imei[] = "001001001234563";  // 001 是测试用的号段
    CHECK((vmgfx_caps() & 32) != 0);
    take();  // 上一台断开时的
    {
        Guest g(sock);  // 没打开：接上，不答，也不断开
        g.to = 5001, g.vs(40, 1), g.vs(40, 5, "ATE0Q0V1\r"), g.vs(40, 5, "AT+CGSN\r");
        CHECK(g.read(1000) == "");
        CHECK(vmgfx_set_modem(imei) == 0);  // 开着的虚拟机不变
        g.vs(40, 5, "AT\r"), g.vs(41, 1), g.vs(41, 5, "AT\r");
        CHECK(g.read() == "");
        g.vs(40, 4);
        CHECK(g.read() == "40[断] ");
        g.to = 5002, g.vs(42, 1);  // 别的端口还是没有
        CHECK(g.read() == "42[断] ");
        g.to = 5000, g.open(43, "gps");
        CHECK(g.read() == "" && take() == "+gps ");
    }
    CHECK(take() == "-gps ");
    {
        Guest g(sock);
        g.to = 5001, g.vs(40, 1), g.vs(40, 5, "ATE0Q0V1\rAT+CG"), g.vs(40, 5, "SN\r");
        CHECK(g.read(1000) == std::string("40=\r\nOK\r\n 40=\r\n") + imei + "\r\n\r\nOK\r\n ");
        for (int i = 0; i < 200; i++) g.vs(40, 4), g.vs(40, 1);  // 一直重连：都接，日志见最后
        g.vs(40, 5, "AT+CPIN?\r");
        const std::string s = g.read(), last = "40=\r\n+CME ERROR: 10\r\n ";
        CHECK(s.size() > last.size() && s.substr(s.size() - last.size()) == last);
        // 只问不收：攒到一定的数就不再答，不会一直长
        g.alloc = 0, g.vs(41, 1);
        std::string many;
        for (int i = 0; i < 1000; i++) many += "AT+CSQ\r";
        for (int i = 0; i < 200; i++) g.vs(41, 5, many);
        g.alloc = 1 << 30, g.vs(41, 6);
        const std::string got = g.read(1000);
        CHECK(got.size() > 64 * 1024 && got.size() < 1024 * 1024);
        g.vs(41, 5, "AT\r");
        CHECK(g.read() == "41=\r\nOK\r\n ");
        CHECK(vmgfx_set_modem(nullptr) == 0);
    }
    {
        Guest g(sock);  // 关了以后的下一台
        g.to = 5001, g.vs(40, 1), g.vs(40, 5, "AT\r");
        CHECK(g.read(1000) == "");
    }
    for (const char* bad : {"001001001234564", "1", "000000000000000"}) CHECK(vmgfx_set_modem(imei) == 0 && vmgfx_set_modem(bad) == -EINVAL);
    {
        Guest g(sock);  // 号码不对 = 关
        g.to = 5001, g.vs(40, 1), g.vs(40, 5, "AT\r");
        CHECK(g.read(1000) == "");
    }
    CHECK(vmgfx_set_modem("") == 0);
    CHECK(take() == "");
}

int main() {
    char dir[] = "/tmp/vmdevXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string sock = std::string(dir) + "/pipe";
    CHECK((vmgfx_caps() & 8) != 0);
    vmgfx_dev_listen(heard);
    std::thread([&] { vmgfx_run(sock.c_str(), 320, 640); }).detach();
    {
        Guest g(sock);  // 什么都没打开
        g.open(10, "sensors");
        g.vs(10, 5, "000clist-sensors000aset:foo:10");
        CHECK(g.read(3000) == "10=00010 ");
        CHECK(take() == "");
        g.open(11, "vmsens");
        g.vs(11, 5, "0007on:0:20");
        CHECK(take() == "" && g.read() == "");
        // 振动（android/vinit/vmvib.c，走 goldfish pipe）：传感器没打开也通；两句连着来、一句分两次到都行
        CHECK((vmgfx_caps() & 512) != 0);
        g.msg(5, kOpen), g.msg(5, kData, std::string("pipe:qemud:vmvib\0", 17) + "0009on:40:255");
        g.msg(5, kData, "0005off:0000"), g.msg(5, kData, "9on:15:128");
        CHECK(take() == "+vmvib on:40:255 off:0 on:15:128 " && g.read() == "");
        g.msg(5, kClose);
        CHECK(take() == "-vmvib ");
        g.open(12, "gps");  // 以前这里是断开，定位驱动会因此中止
        CHECK(g.read() == "" && take() == "+gps ");
        g.open(13, "nothing");
        CHECK(g.read() == "13[断] ");
        g.vs(12, 4);  // 客户机 close()
        CHECK(g.read() == "12[断] " && take() == "-gps ");
        CHECK(send(gLast, "$X\r\n") == -1);
        g.open(14, "gps");
        CHECK(take() == "+gps ");
    }
    CHECK(take() == "-gps ");  // 虚拟机没了
    CHECK(vmgfx_vsync(77000000000, 8333333, 0) == -1);
    vmgfx_dev_sensors(97);
    {
        Guest g(sock);
        g.open(10, "sensors");
        g.vs(10, 5, "000clist-se");  // 一句话分两次到
        g.vs(10, 5, "nsors0010time:12345678901000dset-delay:2000012set:acceleration:1");
        const std::string first = g.read(1000);
        CHECK(first == "10=000297 10=000bproximity:1 " || (fprintf(stderr, "%s\n", first.c_str()), false));
        const std::string s = take();
        CHECK(s == "+sensors set-delay:200 set:acceleration:1 " || (fprintf(stderr, "%s\n", s.c_str()), false));
        const int sens = gLast;
        g.open(11, "vmsens");
        g.vs(11, 5, "0007on:0:200005off:0");
        CHECK(take() == "+vmsens on:0:20 off:0 ");
        CHECK(send(sens, "acceleration:0:9.81:0") == 0);
        CHECK(g.read() == "10=0015acceleration:0:9.81:0 ");
        g.open(12, "gps");
        CHECK(take() == "+gps ");
        CHECK(send(gLast, "$GPGGA,1*00\r\n") == 0);
        CHECK(g.read() == "12=$GPGGA,1*00\r\n ");
        CHECK(send(gLast, "") == -1 && send(gLast, std::string(2000, 'x')) == -1 && send(9999, "x") == -1);
        // 客户机一直不收：攒到上限就丢，不会越攒越多
        int ok = 0;
        while (ok < 1000 && send(sens, std::string(1000, 'x')) == 0) ok++;
        CHECK(ok > 60 && ok < 100);
        // 相机：一句以 NUL 结尾，答的前面是 8 位长度
        const std::string nul(1, '\0');
        g.read();  // 上面攒着的
        g.open(20, "camera");
        g.vs(20, 5, "li"), g.vs(20, 5, "st" + nul);
        CHECK(take() == "+camera list " && send(gLast, "ok:name=back dir=back") == 0);
        CHECK(g.read() == "20=00000016ok:name=back dir=back" + nul + " ");
        g.open(21, "camera:name=back");
        g.vs(21, 5, "connect" + nul + "start" + nul);
        CHECK(take() == "+camera:name=back connect start ");
        const int cam = gLast;
        CHECK(send(cam, "ok") == 0 && send(cam, "ok") == 0);
        CHECK(g.read() == "21=00000003ok" + nul + " 21=00000003ok" + nul + " ");
        g.block.assign(640 * 480 * 4, 'x');
        std::vector<unsigned char> y(64 * 48, 255), uv(64 * 48, 128);
        vmgfx_picture pic = {y.data(), uv.data(), uv.data(), 64, 48, 64, 32, 1, 0, 0};
        std::thread f([&] { CHECK(vmgfx_cam_frame(cam, g.base, 640, 480, 1, &pic) == 0 && send(cam, "ok") == 0); });
        CHECK(g.read() == "21=00000003ok" + nul + " " && g.block == std::string(640 * 480 * 4, '\xff') && g.biggest < 200 * 1024);
        f.join();
        std::thread f2([&] { CHECK(vmgfx_cam_frame(cam, g.base + 4096, 320, 240, 0, nullptr) == 0); });
        g.read();
        f2.join();
        CHECK(g.block[4095] == '\xff' && g.block[4096] == 0 && g.block[4096 + 320 * 240] == '\x80' && g.block[4096 + 320 * 240 * 3 / 2] == '\xff');
        CHECK(vmgfx_cam_frame(sens, g.base, 640, 480, 1, nullptr) == -1 && vmgfx_cam_frame(cam, g.base, 641, 480, 1, nullptr) == -1);
        g.vs(21, 4);
        CHECK(take() == "-camera:name=back " && vmgfx_cam_frame(cam, g.base, 640, 480, 1, nullptr) == -1);
        // 指纹驱动：连着，什么都不说，也不惊动 App。断开的话它马上再连，占满一个核。别的不认识的照旧断开
        g.open(31, "fingerprintlisten"), g.open(32, "nobody");
        const std::string fp = g.read();  // 前面关掉相机时的那句「断」也在里面
        CHECK(fp.find("32[断]") != std::string::npos && fp.find("31") == std::string::npos && take().empty());
        g.vs(31, 4);
        CHECK(take().empty());
        // 触摸：带时刻的那一帧换成多久以前，别的事件原样；说不通的时刻（将来、太久以前）当刚发生
        struct Ev { uint16_t type, code; int32_t value; };
        auto us = [] { timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000ll + t.tv_nsec / 1000; };
        const Ev touch[] = {{0xfffe, 0, (int32_t)(us() - 8000)}, {3, 0x35, -7}, {0, 0, 0}, {0xfffe, 0, (int32_t)(us() + 5000000)}, {0xfffe, 0, (int32_t)(us() - 200000)},
                            {0xfffe, 9, (int32_t)(us() - 90000)}, {1, 0x14a, 1}};
        CHECK(vmgfx_input(touch, 7) == 0);
        g.input.clear(), g.read();
        CHECK(g.input.size() == sizeof(touch));
        Ev got[7] = {};
        if (g.input.size() == sizeof(got)) memcpy(got, g.input.data(), sizeof(got));
        auto same = [&](int i, int lo, int hi) { return got[i].type == touch[i].type && got[i].code == touch[i].code && got[i].value >= lo && got[i].value <= hi; };
        CHECK(same(0, 8000, 40000) && same(1, -7, -7) && same(2, 0, 0) && same(3, 0, 0) && same(4, 0, 0) && same(5, 90000, 99999) && same(6, 1, 1));
        CHECK(vmgfx_input(touch, 0) == -1 && vmgfx_input(touch, 513) == -1);
        // 手机的 vsync：时刻、周期照内核的 struct gfpipe_vsync 排；说不通的不发
        CHECK((vmgfx_caps() & 192) == 192);
        CHECK(vmgfx_vsync(77000000000, 8333333, 0) == 0 && vmgfx_vsync(77000000000, 0, 0) == -1 && vmgfx_vsync(0, 8333333, 0) == -1);
        g.vsync.clear(), g.read();
        struct { int64_t when; uint32_t period, pad; } vs = {};
        CHECK(g.vsync.size() == 16 && sizeof(vs) == 16);
        if (g.vsync.size() == 16) memcpy(&vs, g.vsync.data(), 16);
        CHECK(vs.when == 77000000000 && vs.period == 8333333 && vs.pad == 0);
        for (long long p : {8333333, 16666667, 8333333}) CHECK(vmgfx_vsync(78000000000, p, 0) == 0);  // 换刷新率：各写一行日志
        // goldfish pipe 那条路（安卓 11）
        g.msg(7, kOpen);
        g.msg(7, kData, "pipe:qemud:sensors" + std::string(1, '\0'));
        g.msg(7, kData, "000clist-sensors");
        CHECK(g.read().find("7=000297 ") != std::string::npos && take() == "+sensors ");
        g.msg(7, kClose);
        CHECK(take() == "-sensors ");
        // 别的线程一直发，这边开开关关：不死锁、不碰已经没了的连接
        std::atomic<bool> stop{false};
        std::thread t([&] { while (!stop) { int id; { std::lock_guard<std::mutex> l(gLock); id = gLast; } send(id, "$Y\r\n"); } });
        std::thread r([&] { while (!stop) g.read(20); });
        for (int i = 0; i < 300; i++) g.open(100 + i, "gps"), g.vs(100 + i, 4);
        usleep(500000);
        stop = true;
        t.join(), r.join();
        const std::string all = take();
        int n = 0;
        for (size_t p = 0; (p = all.find("+gps -gps ", p)) != std::string::npos; p += 10) n++;
        CHECK(n == 300);
    }
    modem(sock);
    vmgfx_stop();
    unlink(sock.c_str());
    rmdir(dir);
    fprintf(stderr, "dev_test：%d 项通过，%d 项失败\n", gPass, gFail);
    fflush(stderr);
    _exit(gFail ? 1 : 0);
}
