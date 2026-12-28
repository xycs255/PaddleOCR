// 着色器记账（vmshader.h）：真的 vmgfx + gfxstream + Mesa，这里当虚拟机。编、链接、取走二进制、读回来，数要对，画出来的颜色也要对。
// 由 check-gfx.sh 运行。shader_gl_test [off|real|truth]：off = 平时，告诉虚拟机一种程序二进制格式也没有；real = VMGFX_BINFMT=1，照实说；
// truth = 打开 GlProgramBinaryLinkStatus（手机上没有开，这里只证明那条路走得通、记账跟着变），也照实说。
// 证明不了的：Adreno 的驱动认不认自己以前的二进制，编一个要多久 —— 只有手机上的那一行能说。
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <condition_variable>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../vmgfx.h"
#include "../vmshader.h"
#include "gles2_opcodes.h"
#include "renderControl_opcodes.h"

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static std::string bytes(const std::vector<uint32_t>& v) { return std::string((const char*)v.data(), v.size() * 4); }
static uint32_t bits(float f) {
    uint32_t u;
    memcpy(&u, &f, 4);
    return u;
}

struct Vm {
    int fd = -1;
    std::mutex rx;
    std::condition_variable cv;
    std::map<uint32_t, std::string> in;
    std::thread reader;
    uint32_t next = 1;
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
                if (h[1] == 2) in[h[0]] += d;
                cv.notify_all();
            }
        });
    }
    ~Vm() { shutdown(fd, SHUT_RDWR), reader.join(), close(fd); }
    void msg(uint32_t id, uint32_t type, const std::string& d) {
        const std::string b = bytes({id, type, (uint32_t)d.size()}) + d;
        if (write(fd, b.data(), b.size()) != (ssize_t)b.size()) perror("write");
    }
    uint32_t open(const char* name) {
        msg(next, 1, ""), msg(next, 2, std::string(name) + std::string(1, '\0'));
        return next++;
    }
    std::string wait(uint32_t id, size_t n) {
        std::unique_lock<std::mutex> l(rx);
        cv.wait_for(l, std::chrono::seconds(60), [&] { return in[id].size() >= n; });
        std::string r = in[id];
        in.erase(id);
        CHECK(r.size() == n);
        r.resize(n);
        return r;
    }
};

static const char kVs[] = "#version 300 es\nvoid main() { gl_Position = vec4(gl_VertexID == 1 ? 3. : -1., gl_VertexID == 2 ? 3. : -1., 0., 1.); }\n";
static const char kFs[] = "#version 300 es\nprecision highp float; uniform vec4 tint; out vec4 o; void main() { o = tint; }\n";

struct Gl {  // 客户机里一个画图的线程
    Vm& vm;
    uint32_t gl;
    explicit Gl(Vm& vm) : vm(vm) {
        const uint32_t pp = vm.open("pipe:GLProcessPipe");
        vm.msg(pp, 2, bytes({100}));
        const std::string puid = vm.wait(pp, 8);
        gl = vm.open("pipe:opengles");
        vm.msg(gl, 2, bytes({0}));  // 客户机的标志，连上先写 4 个字节
        send(OP_rcSetPuid, puid);
        const uint32_t c = call(OP_rcCreateContext, {0, 0, 4}), s = call(OP_rcCreateWindowSurface, {0, 1, 1});
        CHECK(c && call(OP_rcMakeCurrent, {c, s, s}) == 1);
        const uint32_t rb = call(OP_glGenRenderbuffers, {1, 4}), fb = call(OP_glGenFramebuffers, {1, 4});
        tell(OP_glBindRenderbuffer, {0x8D41, rb});
        tell(OP_glRenderbufferStorage, {0x8D41, 0x8058, 4, 4});
        tell(OP_glBindFramebuffer, {0x8D40, fb});
        tell(OP_glFramebufferRenderbuffer, {0x8D40, 0x8CE0, 0x8D41, rb});
        tell(OP_glViewport, {0, 0, 4, 4});
        CHECK(error() == 0);
    }
    void send(uint32_t op, const std::string& a) { vm.msg(gl, 2, bytes({op, (uint32_t)(8 + a.size())}) + a); }
    void tell(uint32_t op, const std::vector<uint32_t>& a) { send(op, bytes(a)); }
    uint32_t call(uint32_t op, const std::vector<uint32_t>& a) {
        tell(op, a);
        uint32_t v;
        memcpy(&v, vm.wait(gl, 4).data(), 4);
        return v;
    }
    uint32_t error() { return call(OP_glGetError, {}); }
    uint64_t wide(uint32_t what) {
        tell(OP_glGetInteger64v, {what, 8});
        uint64_t v;
        memcpy(&v, vm.wait(gl, 8).data(), 8);
        return v;
    }
    bool flag(uint32_t what) {
        tell(OP_glGetBooleanv, {what, 1});
        return vm.wait(gl, 1)[0];
    }
    uint32_t get(uint32_t program, uint32_t what) { return call(OP_glGetProgramiv, {program, what, 4}); }
    uint32_t shader(uint32_t type, const char* src) {
        const uint32_t s = call(OP_glCreateShader, {type}), n = strlen(src) + 1;  // 连结尾的 0 一起送
        send(OP_glShaderString, bytes({s, n}) + std::string(src, n) + bytes({n}));
        tell(OP_glCompileShader, {s});
        return s;
    }
    void build(uint32_t p) {
        for (uint32_t s : {shader(0x8B31, kVs), shader(0x8B30, kFs)}) tell(OP_glAttachShader, {p, s});
        tell(OP_glLinkProgram, {p});
    }
    uint32_t loaded(uint32_t format, const std::string& bin) {
        const uint32_t p = call(OP_glCreateProgram, {});
        send(OP_glProgramBinary, bytes({p, format, (uint32_t)bin.size()}) + bin + bytes({(uint32_t)bin.size()}));
        return p;
    }
    uint32_t draw(uint32_t p, float r, float g, float b) {  // 整块涂成这个颜色，读一个点回来
        const std::string name("tint\0", 5);
        send(OP_glGetUniformLocation, bytes({p, 5}) + name);
        uint32_t loc, px;
        memcpy(&loc, vm.wait(gl, 4).data(), 4);
        tell(OP_glClearColor, {0, 0, 0, 0}), tell(OP_glClear, {0x4000});
        tell(OP_glUseProgram, {p});
        tell(OP_glUniform4f, {loc, bits(r), bits(g), bits(b), bits(1)});
        tell(OP_glDrawArrays, {4, 0, 3});
        tell(OP_glReadPixels, {1, 1, 1, 1, 0x1908, 0x1401, 4});
        memcpy(&px, vm.wait(gl, 4).data(), 4);
        return px;
    }
};

static std::string stats() {
    char b[2048];
    return vmgfx_shader_stats(b, sizeof(b)) < 0 ? "放不下" : b;
}
// 「驱动认 3」里的 3；没有这几个字是 -1
static int num(const std::string& s, const std::string& label) {
    const size_t p = s.find(label + " ");
    return p == std::string::npos ? -1 : atoi(s.c_str() + p + label.size() + 1);
}

int main(int argc, char** argv) {
    const std::string mode = argc > 1 ? argv[1] : "off";
    const bool truth = mode == "truth", hide = mode == "off";
    unsetenv("VMGFX_BINFMT");
    if (mode == "real") setenv("VMGFX_BINFMT", "1", 1);
    setenv("VMGFX_FEATURES", truth ? "GlProgramBinaryLinkStatus:enabled" : "", 1);
    char dir[] = "/tmp/vmshaderXXXXXX", tiny[8];
    if (!mkdtemp(dir)) return 1;
    const std::string sock = std::string(dir) + "/pipe", log = std::string(dir) + "/log";
    vmgfx_log_file(log.c_str());
    CHECK(stats().empty() && vmgfx_shader_stats(nullptr, 9) < 0 && vmgfx_shader_stats(tiny, 0) < 0);
    std::thread([&] { vmgfx_run(sock.c_str(), 320, 640); }).detach();
    auto vm = std::make_unique<Vm>(sock);
    {
        Gl a(*vm);
        const std::string s0 = stats();
        const int c0 = s0.empty() ? 0 : num(s0, "着色器：编"), l0 = s0.empty() ? 0 : num(s0, "；链接");
        const uint32_t p = a.call(OP_glCreateProgram, {});
        a.tell(OP_glProgramParameteri, {p, 0x8257, 1});
        a.build(p);
        CHECK(a.get(p, 0x8B82) == 1 && a.draw(p, 1, 0, 0) == 0xff0000ff);
        std::string s = stats();
        CHECK(num(s, "着色器：编") == c0 + 2 && num(s, "（没编过") == 0 && num(s, "；链接") == l0 + 1 && num(s, "（没成") == 0);
        CHECK(num(s, "取走二进制") == 0 && num(s, "读回") == 0 && s.find("当没成") == std::string::npos);
        // 没编过的
        const uint32_t bad = a.shader(0x8B30, "#version 300 es\nvoid main() { nope }\n");
        CHECK(a.call(OP_glGetShaderiv, {bad, 0x8B81, 4}) == 0);
        CHECK(num(stats(), "着色器：编") == c0 + 3 && num(stats(), "（没编过") == 1);

        // 有几种程序二进制格式：四种问法都一样，别的数不受影响，不报错。没有的时候问是哪几种，什么也不写
        const uint32_t n = a.call(OP_glGetIntegerv, {0x87FE, 4});
        CHECK(hide ? n == 0 : n > 0 && n < 64);
        CHECK(a.wide(0x87FE) == n && a.call(OP_glGetFloatv, {0x87FE, 4}) == bits((float)n) && a.flag(0x87FE) == (n > 0));
        CHECK(a.call(OP_glGetIntegerv, {0x0D33, 4}) >= 2048 && a.wide(0x0D33) >= 2048 && a.call(OP_glGetFloatv, {0x0D33, 4}) >= bits(2048.f) && a.flag(0x0D33));
        CHECK(a.error() == 0);
        const uint32_t which = a.call(OP_glGetIntegerv, {0x87FF, 4});
        CHECK(a.error() == 0 && (hide || which));

        const uint32_t size = a.get(p, 0x8741);
        CHECK(size > 0 && a.error() == 0);  // 问一次别的：回话用的那块内存里不留着这个长度，下面少写了才看得出来
        a.tell(OP_glGetProgramBinary, {p, size, 4, 4, size});
        const std::string back = vm->wait(a.gl, 8 + size);
        uint32_t got, format;
        memcpy(&got, back.data(), 4), memcpy(&format, back.data() + 4, 4);
        const std::string bin = back.substr(8, got);
        CHECK(got > 0 && got <= size && a.error() == 0);  // 说没有格式，硬要取照样取得到
        if (!hide) CHECK(which == format);
        fprintf(stderr, "二进制 %u 字节，格式 0x%x\n", got, format);
        CHECK(num(stats(), "取走二进制") == 1);

        // 读回来：驱动认；客户机听到的看特性开没开
        const uint32_t q = a.loaded(format, bin);
        CHECK(a.get(q, 0x8B82) == (truth ? 1 : 0) && a.error() == 0);
        s = stats();
        CHECK(num(s, "读回") == 1 && num(s, "：驱动认") == 1 && num(s, "格式不对") == 0 && num(s, "驱动不认") == 0);
        CHECK((s.find("照实告诉虚拟机") != std::string::npos) == truth && (s.find("它都当没成") != std::string::npos) == !truth);
        CHECK(num(s, "着色器：编") == c0 + 3 && num(s, "；链接") == l0 + 1);  // 读回来没有编，也没有链接
        char f[32];
        snprintf(f, sizeof(f), "手机驱动的格式 0x%x", format);
        CHECK(s.find(f) != std::string::npos);
        if (truth) CHECK(a.draw(q, 0, 0, 1) == 0xffff0000);  // 没有源码，照样能设 uniform、画对
        // 没成的从源码重编，还用这个程序（Skia 就是这样）
        a.build(q);
        CHECK(a.get(q, 0x8B82) == 1 && a.draw(q, 0, 1, 0) == 0xff00ff00);
        CHECK(num(stats(), "着色器：编") == c0 + 5 && num(stats(), "；链接") == l0 + 2);

        // 坏了的（或者换过驱动）：驱动不认，两种情形客户机都听到没成，重编照样对
        std::string junk = bin;
        for (char& c : junk) c = (char)(c ^ 0x5a);
        const uint32_t r = a.loaded(format, junk);
        CHECK(a.get(r, 0x8B82) == 0);
        a.error();
        s = stats();
        CHECK(num(s, "读回") == 2 && num(s, "：驱动认") == 1 && num(s, "驱动不认") == 1 && num(s, "格式不对") == 0);
        a.build(r);
        CHECK(a.get(r, 0x8B82) == 1 && a.draw(r, 1, 1, 0) == 0xff00ffff);
        // 格式不是驱动的
        const uint32_t t = a.loaded(1, bin);
        CHECK(a.get(t, 0x8B82) == 0);
        a.error();
        s = stats();
        CHECK(num(s, "读回") == 3 && num(s, "格式不对") == 1 && num(s, "驱动不认") == 1);
        CHECK(s.find("第 1 个用图形的进程") != std::string::npos && s.find('\n') == std::string::npos);
        CHECK((s.find("告诉虚拟机没有格式") != std::string::npos) == hide);
        // 长度可以不要（安卓 16 的客户机就不要）
        a.tell(OP_glGetProgramBinary, {p, size, 0, 4, size});
        CHECK(vm->wait(a.gl, 4 + size).substr(4, got) == bin && a.error() == 0);
        // 过了头一分钟：下一个编的以前，把头一分钟的另外留一行
        vmshader::gHeadMs = 0;
        a.shader(0x8B31, kVs), a.error();
        vmshader::gHeadMs = 60000;
        s = stats();
        const std::string head = s.substr(s.find('\n') + 1);
        CHECK(num(s, "着色器：编") == c0 + 8 && head.find("着色器（连上后头一分钟）：编 ") == 0 && num(head, "）：编") == c0 + 7);
        CHECK(num(head, "读回") == 3);
        fprintf(stderr, "%s\n", s.c_str());
    }
    std::string last = stats();
    const std::string head = last.substr(last.find('\n') + 1);
    last.resize(last.find('\n'));
    vm.reset();
    vm = std::make_unique<Vm>(sock);  // 又一台：从头数，上一台的在日志里
    std::string all;
    for (int i = 0; i < 500 && !stats().empty(); i++) usleep(10000);
    CHECK(stats().empty());
    {
        std::ifstream i(log);
        all.assign(std::istreambuf_iterator<char>(i), {});
    }
    CHECK(!last.empty() && all.find("vmgfx: " + last + "\n") != std::string::npos && all.find("vmgfx: " + head + "\n") != std::string::npos);
    vm.reset();
    usleep(200000);
    fprintf(stderr, "shader_gl_test %s：%d 项通过，%d 项失败\n", mode.c_str(), gPass, gFail);
    _exit(gFail ? 1 : 0);
}
