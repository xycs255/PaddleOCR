// 安卓 11–17 的传感器驱动（goldfish）从不告诉主机有没有 App 在用：一开机就要主机把全部传感器一直送过来。
// 这个小库顶替它的文件：装进原来的驱动（vinit 把它挪到 SENS_ORIG），只在 activate()、batch() 上加一手，
// 把「哪个传感器、开还是关、要多快」经另一条 qemud 通道（vmsens）告诉 App；数据还是原来的驱动自己收。
//
// 三种消息：on:<编号>:<周期毫秒>  off:<编号>  rate:<编号>:<周期毫秒>（只在开着时发）
// 哪一步不成就原样交出原来的驱动：App 收不到 vmsens，就一直不给数据，别的照旧。
// 只有用户打开了传感器的虚拟机才会装它（内核参数 vm.sensors=1）。离线检查：vmsens-test.sh
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>

#ifndef SENS_ORIG
#define SENS_ORIG "/vendor/lib64/hw/local_time.default.so"
#endif
#define N 32
#define SYM(x) "_ZN8goldfish15MultihalSensors" x

static int (*chan_send)(int fd, const void *msg, int len);
static int fd = -1;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int period[N];  // 毫秒，0 = 还没说
static unsigned on;
// 汇编里要用，不能是 static
__attribute__((visibility("hidden"))) void *orig_activate, *orig_batch;

static void tell(const char *fmt, int h, int ms) {
    char b[48];
    int n = snprintf(b, sizeof b, fmt, h, ms);
    if (fd >= 0 && chan_send(fd, b, n) < 0) { close(fd); fd = -1; }
}

__attribute__((used, visibility("hidden"))) void note_activate(void *self, int h, int en) {
    (void)self;
    if (h < 0 || h >= N) return;
    en = (en & 0xff) != 0;  // bool 只有低 8 位作数
    pthread_mutex_lock(&lock);
    if (en != (int)(on >> h & 1)) {
        on ^= 1u << h;
        if (en) tell("on:%d:%d", h, period[h]);
        else tell("off:%d", h, 0);
    }
    pthread_mutex_unlock(&lock);
}

__attribute__((used, visibility("hidden"))) void note_batch(void *self, int h, int64_t ns) {
    (void)self;
    if (h < 0 || h >= N) return;
    int ms = ns <= 0 ? 0 : ns > 1000000000LL ? 1000 : (int)(ns / 1000000);
    pthread_mutex_lock(&lock);
    if (ms != period[h]) {
        period[h] = ms;
        if (on >> h & 1) tell("rate:%d:%d", h, ms);
    }
    pthread_mutex_unlock(&lock);
}

// 返回值是 C++ 的 Return<Result>，经 x8 指的地方给：全部参数原样留着，记一笔再跳过去
#ifndef VMSENS_HOOK
#define VMSENS_HOOK(name) __attribute__((naked)) static void hook_##name(void) { \
    __asm__("stp x29, x30, [sp, #-64]!\n mov x29, sp\n stp x0, x1, [sp, #16]\n stp x2, x3, [sp, #32]\n str x8, [sp, #48]\n" \
            "bl note_" #name "\n" \
            "ldr x8, [sp, #48]\n ldp x2, x3, [sp, #32]\n ldp x0, x1, [sp, #16]\n ldp x29, x30, [sp], #64\n" \
            "adrp x16, orig_" #name "\n ldr x16, [x16, :lo12:orig_" #name "]\n br x16\n"); }
#endif
VMSENS_HOOK(activate)
VMSENS_HOOK(batch)

// 虚表里指向 from 的那一格换成 to；返回换了几格
static int patch(void **vt, size_t n, void *from, void *to) {
    int hit = 0;
    for (size_t i = 0; i < n; i++)
        if (vt[i] == from) { vt[i] = to; hit++; }
    return hit;
}

static void install(void *h) {
    void **vt = dlsym(h, "_ZTVN8goldfish15MultihalSensorsE");
    int (*chan_open)(const char *) = (int (*)(const char *))dlsym(h, "qemud_channel_open");
    chan_send = (int (*)(int, const void *, int))dlsym(h, "qemud_channel_send");
    orig_activate = dlsym(h, SYM("8activateEib"));
    orig_batch = dlsym(h, SYM("5batchEill"));
    if (!vt || !chan_open || !chan_send || !orig_activate || !orig_batch) return;
    size_t n = 0;
    Dl_info a, b;
    // 虚表有多长：往后数，还在同一个符号里就算（dladdr 按符号大小判断）
    if (!dladdr(vt, &a)) return;
    while (n < 64 && dladdr(&vt[n], &b) && b.dli_saddr == a.dli_saddr) n++;
    int fa = 0, fb = 0;
    for (size_t i = 0; i < n; i++) { fa += vt[i] == orig_activate; fb += vt[i] == orig_batch; }
    if (fa != 1 || fb != 1) return;  // 和认识的样子不一样：不碰
    uintptr_t pg = sysconf(_SC_PAGESIZE), lo = (uintptr_t)vt & ~(pg - 1), hi = ((uintptr_t)(vt + n) + pg - 1) & ~(pg - 1);
    fd = chan_open("vmsens");
    if (fd < 0) return;
    if (mprotect((void *)lo, hi - lo, PROT_READ | PROT_WRITE) < 0) { close(fd); fd = -1; return; }
    patch(vt, n, orig_activate, (void *)hook_activate);
    patch(vt, n, orig_batch, (void *)hook_batch);
    mprotect((void *)lo, hi - lo, PROT_READ);
}

__attribute__((visibility("default"))) void *sensorsHalGetSubHal_2_1(uint32_t *version) {
    static void *(*real)(uint32_t *);
    if (!real) {
        void *h = dlopen(SENS_ORIG, RTLD_NOW);
        if (!h) return NULL;
        real = (void *(*)(uint32_t *))dlsym(h, "sensorsHalGetSubHal_2_1");
        if (!real) return NULL;
        install(h);
    }
    return real(version);
}
