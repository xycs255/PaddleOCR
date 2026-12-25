// vmsens.c 的离线测试，见 vmsens-test.sh。-DHAL 编出来的是假的 goldfish 驱动（名字、虚表的样子和真的一样）
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <string>
struct Ret { int v; long pad[4]; ~Ret() {} };  // 和 HIDL 的 Return<Result> 一样，经隐藏的指针返回
struct Hal {
    virtual ~Hal() {}
    virtual int first() = 0;
    virtual Ret activate(int h, bool on) = 0;
    virtual int between() = 0;
    virtual Ret batch(int h, int64_t ns, int64_t lat) = 0;
};
#ifdef HAL
extern "C" {
std::string log_;
int refuse;
__attribute__((visibility("default"))) const char *hal_log() { return log_.c_str(); }
__attribute__((visibility("default"))) void hal_refuse(int r) { refuse = r; }
__attribute__((visibility("default"))) int qemud_channel_open(const char *n) { log_ += std::string("open:") + n + " "; return refuse ? -1 : 77; }
__attribute__((visibility("default"))) int qemud_channel_send(int fd, const void *m, int len) {
    log_ += fd == 77 ? std::string((const char *)m, len) + " " : "badfd "; return 0;
}
}
namespace goldfish {
struct __attribute__((visibility("default"))) MultihalSensors : Hal {
    int k = 5;
    int first() override { return 1; }
    Ret activate(int h, bool on) override;
    int between() override { return 2; }
    Ret batch(int h, int64_t ns, int64_t lat) override;
};
Ret MultihalSensors::activate(int h, bool on) { return Ret{k * 1000 + h * 10 + on, {}}; }
Ret MultihalSensors::batch(int h, int64_t ns, int64_t lat) { return Ret{(int)(k * 1000 + h + ns / 1000000 + lat), {}}; }
static MultihalSensors impl;
}
extern "C" __attribute__((visibility("default"))) void *sensorsHalGetSubHal_2_1(uint32_t *v) { *v = 21; return static_cast<Hal *>(&goldfish::impl); }
#else
static int bad;
#define CHECK(c, what) do { bool ok = (c); bad += !ok; printf("%s%s\n", ok ? "  ok   " : "失败 ", what); } while (0)
int main(int argc, char **argv) {  // vmsens-test <垫片> <假驱动> [refuse]
    void *o = dlopen(argv[2], RTLD_NOW);  // 先装好，好改 refuse、读记录
    auto log = (const char *(*)())dlsym(o, "hal_log");
    bool refuse = argc > 3;
    ((void (*)(int))dlsym(o, "hal_refuse"))(refuse);
    void *s = dlopen(argv[1], RTLD_NOW);
    if (!s) { printf("失败 %s\n", dlerror()); return 1; }
    uint32_t ver = 0;
    Hal *h = (Hal *)((void *(*)(uint32_t *))dlsym(s, "sensorsHalGetSubHal_2_1"))(&ver);
    CHECK(h && ver == 21, "拿到的是原来的驱动");
    CHECK(h->batch(3, 20000000, 1).v == 5024 && h->activate(3, true).v == 5031, "参数、返回值原样");
    CHECK(h->first() == 1 && h->between() == 2, "别的函数没动");
    h->activate(3, true);           // 重复开：不再说
    h->batch(3, 20000000, 0);       // 周期没变：不说
    h->batch(3, 5000000000LL, 0);   // 最慢 1 秒
    h->batch(0, 10000000, 0);       // 没开着：等开的时候一起说
    h->activate(0, true); h->activate(3, false); h->activate(3, false); h->activate(0, false);
    h->activate(-1, true); h->activate(40, true); h->batch(99, 1, 0);
    CHECK(!strcmp(log(), refuse ? "open:vmsens " : "open:vmsens on:3:20 rate:3:1000 on:0:10 off:3 off:0 "), "说的话");
    printf("       %s\n", log());
    return bad != 0;
}
#endif
