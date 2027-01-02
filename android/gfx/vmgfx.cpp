// vmgfx：虚拟机的「主机端 GPU」。
//
// 虚拟机内核里的 goldfish_pipe 驱动（bench/uml/patches/0004）把所有 pipe 复用在一条 socket 上，
// 每条消息 = 头（pipe 编号、类型、长度，小端 u32×3）+ 数据，见 goldfish_pipe.h。
// 这里按 pipe 的服务名分发：
//   pipe:opengles       → gfxstream 的 RenderChannel（客户机的 GLES 指令在主机 GPU 上执行）
//   pipe:GLProcessPipe  → 给客户机进程分配 puid，进程退出时清理它的 GL 对象
//   pipe:refcount       → 颜色缓冲引用计数（关掉时释放）
//   pipe:qemud:sensors  → 传感器；qemud:gps → 定位；qemud:camera → 相机（都由 App 决定给不给，见 vmgfx.h）；
//                         qemud:vmvib → 振动；qemud:boot-properties、qemud:hw-control
//   pipe:QemuMiscPipe   → 开机完成等通知
//   其他                → 直接关闭（客户机会当作「没有这个服务」）
// 另外 /dev/goldfish_sync（GPU 栅栏）也走这条 socket，pipe 编号 0：客户机发 SYNC_WAIT 让主机等一个
// GL 同步对象，主机等到后回 SYNC_INC，客户机那边的栅栏就发出信号。
// vsock（Android 14 起 qemud 服务不走 pipe，改连主机 vsock 5000 端口，连上后同样先写服务名）也走这条
// socket：消息里是 virtio-vsock 包，这里做主机那一端（应答连接、流量额度），数据交给同样的服务。
//
// 手机上这段代码在 App 进程里跑（JNI 调 vmgfx_run），云端测试时编成独立程序。
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <dirent.h>
#include <pthread.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <cstdarg>
#include <map>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include "gfxstream/host/dma_device.h"
#include "gfxstream/host/features.h"
#include "gfxstream/host/hwc2.h"
#include "gfxstream/host/vmgfx_ctx.h"
#include "vmgfx_opnames.h"
#include "render-utils/RenderChannel.h"
#include "render-utils/RenderLib.h"
#include "render-utils/Renderer.h"
#include "render-utils/render_api.h"
#include "render-utils/sync_device.h"

#ifdef __ANDROID__
#include <android/log.h>
#include <android/native_window.h>
#endif

#include "camframe.h"
#include "modem_at.h"
#include "direct_present.h"
#include "ahb_storage.h"
#include "mediaphone.h"
#include "post_async.h"
#include "tap_probe.h"
#include "vmgfx.h"
#include "vmshader.h"
#include "slidelog.h"
#include "frameslot.h"
#include "vsyncpace.h"

namespace gfxstream {
namespace host {
bool vmgfxSetRecordWindow(void* window, int width, int height);  // gfxstream-android.patch 加在 frame_buffer.cpp 里
bool vmgfxSetDisplayModes(int w, int h, const int* fps, int count);     // 同上
uint32_t vmgfxNewestHandle();                                           // 同上
bool vmgfxSetDirectWindow(void* window, int w, int h, const char** why);  // 同上
bool vmgfxAlsoWindowOnce();                                             // 同上
int vmgfxFindAhb(uint32_t handle, std::shared_ptr<gl::AhbStorage>* out);  // 同上
bool vmgfxYuvSize(uint32_t handle, int* width, int* height);            // 同上
bool vmgfxPutYuv(uint32_t handle, int width, int height, void* pixels);  // 同上
}
}  // namespace gfxstream

namespace {

enum : uint32_t { kOpen = 1, kData = 2, kClose = 3, kSyncWait = 4, kSyncInc = 5, kVsock = 6, kInput = 7, kBlock = 8, kFetch = 9, kVsync = 10, kMedia = 11 };

// 和内核 goldfish_pipe.h 里的 struct gfsync_wait / gfsync_inc 一致
struct SyncWait {
    uint64_t glsync, thread, timeline;
};
struct SyncInc {
    uint64_t timeline;
    uint32_t count, pad;
};
// 同上，struct gfpipe_fetch：请虚拟机送来一块共享内存（/dev/goldfish_address_space）里的内容
struct FetchReq {
    uint64_t offset;
    uint32_t len, pad;
};
// 同上，struct gfpipe_vsync：手机的一次 vsync（CLOCK_MONOTONIC 纳秒）和周期
struct VsyncMsg {
    int64_t when;
    uint32_t period, pad;
};
// 同上，GFINPUT_AGE：触摸一帧最前面的事件，说这一帧是多少微秒以前的
constexpr uint16_t kInputAge = 0xfffe;
constexpr uint32_t kMaxPayload = 1 << 20;

// 日志另外写一份文件（App 把它附在虚拟机日志后面，用户分享日志时能看到）
std::mutex gLogLock;
FILE* gLogFile = nullptr;

// 每行开头是手机的时刻，和虚拟机里的日志对得上（分、秒一样）
void toFile(const char* tag, const char* msg) {
    std::lock_guard<std::mutex> lock(gLogLock);
    if (!gLogFile) return;
    timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    tm t{};
    localtime_r(&ts.tv_sec, &t);
    fprintf(gLogFile, "%02d:%02d:%02d.%03ld %s: %s\n", t.tm_hour, t.tm_min, t.tm_sec, ts.tv_nsec / 1000000, tag, msg);
    fflush(gLogFile);
}

// 虚拟机连上渲染器的时刻（CLOCK_MONOTONIC 毫秒，0 = 还没连）。画面窗口的接上/断开日志带上「连上后第几秒」，
// 诊断摘要才能看出窗口是在开机的哪一刻变的（日志里没有统一的时钟）。
std::atomic<long long> gConnectMs{0};

long long monoMs() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

std::string sinceConnect() {
    long long c = gConnectMs.load();
    if (!c) return "，虚拟机还没连上";
    char b[64];
    snprintf(b, sizeof(b), "，虚拟机连上后 %.1f 秒", (monoMs() - c) / 1000.0);
    return b;
}

void logf(const char* fmt, ...) {
    char msg[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
#ifdef __ANDROID__
    __android_log_write(ANDROID_LOG_INFO, "vmgfx", msg);
#else
    fprintf(stderr, "vmgfx: %s\n", msg);
#endif
    toFile("vmgfx", msg);
}

// gfxstream 同一处的错：头 20 次都写，以后 10 秒最多一次。App 分享日志只带最后 2 万字节，
// 开机动画那几百行一样的把别的全挤掉过
bool tooOften(const char* file, int line, int* skipped) {
    struct Seen { int n = 0, skipped = 0; long long last = 0; };
    static std::mutex lock;
    static auto& seen = *new std::map<std::pair<std::string, int>, Seen>;  // 不析构：进程退出时别的线程可能还在写
    std::lock_guard<std::mutex> l(lock);
    Seen& s = seen[{file, line}];
    if (++s.n > 20 && monoMs() - s.last < 10000) return ++s.skipped, true;
    *skipped = s.skipped, s.skipped = 0, s.last = monoMs();
    return false;
}

void gfxLog(gfxstream_logging_level level, const char* file, int line, const char* function,
            const char* message) {
    int skipped = 0;
    if (level <= GFXSTREAM_LOGGING_LEVEL_WARNING && !tooOften(file, line, &skipped)) {
        char msg[1200], more[48] = "";
        const char* base = strrchr(file, '/');
        if (skipped) snprintf(more, sizeof(more), "（同一处中间还有 %d 次没写）", skipped);
        snprintf(msg, sizeof(msg), "%s:%d %s%s", base ? base + 1 : file, line, message, more);
        toFile("gfxstream", msg);
    }
#ifdef __ANDROID__
    int prio = level <= GFXSTREAM_LOGGING_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO;
    __android_log_print(prio, "gfxstream", "%s:%d %s", file, line, message);
#else
    fprintf(stderr, "gfxstream[%d] %s:%d %s\n", (int)level, file, line, message);
#endif
}

int entriesIn(const char* dir) {
    int n = 0;
    if (DIR* d = opendir(dir)) {
        while (dirent* e = readdir(d)) n += e->d_name[0] != '.';
        closedir(d);
    }
    return n;
}
// 这个进程有几段内存映射。手机每个进程最多 65530 段，到了顶建上下文也会失败
int mapsNow() {
    int n = 0;
    if (FILE* f = fopen("/proc/self/maps", "re")) {
        std::vector<char> b(65536);  // 不放在栈上：渲染线程的栈小
        for (size_t k; (k = fread(b.data(), 1, b.size(), f)) > 0;) n += (int)std::count(b.data(), b.data() + k, '\n');
        fclose(f);
    }
    return n;
}
long availableMb() {
    long kb = -1024;
    if (FILE* f = fopen("/proc/meminfo", "re")) {
        char l[128];
        while (fgets(l, sizeof(l), f) && sscanf(l, "MemAvailable: %ld", &kb) != 1) {}
        fclose(f);
    }
    return kb / 1024;
}

// 用图形的客户机进程是谁：内核在打开 /dev/goldfish_pipe 时说的（补丁 0196；老内核不说，pid 就是 0）。
// 名字是虚拟机里来的，不能信，只留可见的 ASCII
struct Guest {
    uint32_t pid = 0;
    char name[16] = "";
};
std::mutex gGuestsLock;
std::map<uint64_t, Guest> gGuests;  // puid → 谁；每台虚拟机连上时清空

Guest guestFrom(const std::vector<char>& open) {
    Guest who;
    if (open.size() != sizeof(uint32_t) + sizeof(who.name)) return who;
    memcpy(&who.pid, open.data(), sizeof(who.pid));
    for (size_t i = sizeof(who.pid), n = 0; i < open.size() && open[i] && n < sizeof(who.name) - 1; i++)
        who.name[n++] = open[i] > 32 && open[i] < 127 ? open[i] : '_';
    return who;
}

// 渲染器自己的上下文各是干什么的，下标是 ctxguard::Use；摘要和 VmGfx 的 CtxRelief 都用这几个名字
constexpr const char* kOwnNames[] = {"", "shared", "sync", "readback", "window", "nowindow", "video"};
static_assert(std::size(kOwnNames) == gfxstream::host::ctxguard::kUses);

// 现在谁占着几个，给人看的：「渲染器自己 6；虚拟机 26：ndroid.systemui 2、…」
std::string ctxOwners() {
    int own = 0, guest = 0;
    std::vector<std::pair<int, uint64_t>> by;
    {
        auto& l = gfxstream::host::ctxguard::ledger();
        std::lock_guard<std::mutex> lock(l.lock);
        for (int n : l.own) own += n;
        for (auto& [puid, n] : l.byPuid) guest += n, by.push_back({n, puid});
    }
    std::stable_sort(by.begin(), by.end(), [](auto& a, auto& b) { return a.first > b.first; });
    std::string s = "渲染器自己 " + std::to_string(own) + "；虚拟机 " + std::to_string(guest) + "（" + std::to_string(by.size()) + " 个进程）";
    std::lock_guard<std::mutex> lock(gGuestsLock);
    for (size_t i = 0; i < by.size() && i < 24; i++) {
        auto g = gGuests.find(by[i].second);
        s += i ? "、" : "：";
        s += g != gGuests.end() && g->second.pid ? std::string(g->second.name) : "第 " + std::to_string(by[i].second) + " 个";
        s += " " + std::to_string(by[i].first);
    }
    return s;
}

// 上下文快用完了，等 App 来问（vmgfx_ctx_wait）
std::mutex gCtxLock;
std::condition_variable gCtxCv;
int gCtxWant = 0;           // 0 没事，1 快到了，2 有应用正在等
bool gCtxListen = false;    // App 在听
long long gCtxSoftAt = -1;  // 上一次「快到了」是什么时候

// ctxguard::gNeed：可能拿着渲染器的锁，只留个话
bool ctxNeed(bool urgent) {
    std::lock_guard<std::mutex> lock(gCtxLock);
    if (!gCtxListen) return false;
    if (!urgent) {  // 收过一轮还是这么多，多半是都在用：别一直催
        if (gCtxSoftAt >= 0 && monoMs() - gCtxSoftAt < 20000) return true;
        gCtxSoftAt = monoMs();
    }
    gCtxWant = std::max(gCtxWant, urgent ? 2 : 1);
    gCtxCv.notify_all();
    return true;
}

// 图形上下文出的事（gfxstream/host/vmgfx_ctx.h）。摘要里按「图形上下文：」找这些行（VmEngine.gfxContexts）。
// 有节流：每种头 6 次都写，以后 10 秒最多一行，带上中间省了几次
void ctxEvent(const gfxstream::host::ctxguard::Event& e) {
    using namespace gfxstream::host::ctxguard;
    struct Seen { int n, skipped; long long last; };
    static std::mutex lock;
    static Seen seen[kCap + 1][2];
    int skipped;
    {
        std::lock_guard<std::mutex> l(lock);
        Seen& s = seen[e.what][e.ok];
        if (e.what != kMany && s.n >= 6 && monoMs() - s.last < 10000) {
            s.skipped++;
            return;
        }
        s.n++, s.last = monoMs(), skipped = s.skipped, s.skipped = 0;
    }
    char what[160];
    switch (e.what) {
        case kCreate:
        case kCurrent:
            if (e.ok) snprintf(what, sizeof(what), "%s，第 %d 次成了（EGL 0x%x）", e.what == kCreate ? "一时建不出来" : "一时切不过去", e.tries, e.error);
            else snprintf(what, sizeof(what), "%s，试了 %d 次（EGL 0x%x）", e.what == kCreate ? "建不出来" : "切不过去", e.tries, e.error);
            break;
        case kNoContext:
            snprintf(what, sizeof(what), "没有当前上下文就查上限 0x%x，答了记下的 %d", e.pname, e.value);
            break;
        case kZero:
            snprintf(what, sizeof(what), "手机驱动没答上限 0x%x（GL 0x%x），答了记下的 %d", e.pname, e.error, e.value);
            break;
        case kMany:
            snprintf(what, sizeof(what), "已经有 %d 个", e.live);
            break;
        case kStuck:
            snprintf(what, sizeof(what), "第 %d 个用图形的进程退了，还有画图的线程没走完，先收别的", e.pname);
            break;
        case kCap:
            snprintf(what, sizeof(what), "到了手机的上限，%d 个；另起一组、不和别的共享的%s", e.live,
                     e.value ? "还建得出来：上限是一组一组算的" : "也建不出来：上限是整个 App 一起算的");
            break;
    }
    char who[64] = "渲染器自己";
    if (e.puid) snprintf(who, sizeof(who), "第 %llu 个用图形的进程", (unsigned long long)e.puid);
    char more[48] = "";
    if (skipped) snprintf(more, sizeof(more), "；中间还有 %d 次没写", skipped);
    std::string owners;
    if (save() && (e.what == kCap || e.what == kMany || (e.what == kCreate && !e.ok))) owners = "；占着的：" + ctxOwners();
    logf("图形上下文：%s；%s；上下文 %d 个（最多有过 %d），线程 %d，文件 %d，映射 %d，手机可用内存 %ld MB%s%s%s", what, who, e.live, e.peak,
         entriesIn("/proc/self/task"), entriesIn("/proc/self/fd"), mapsNow(), availableMb(), more, sinceConnect().c_str(), owners.c_str());
}

// 一条消息的头和数据合成一次 sendmsg 发出（原来是两次 send，每次都要进一趟内核、唤醒一次对端）。
// 阻塞套接字：被信号打断（EINTR）重试，写了一半的接着写，其余错误（含 EAGAIN）按失败处理，和原来的 writeAll 一样。
bool writeAll2(int fd, const void* a, size_t alen, const void* b, size_t blen) {
    const char* pa = static_cast<const char*>(a);
    const char* pb = static_cast<const char*>(b);
    while (alen || blen) {
        iovec iov[2];
        int cnt = 0;
        if (alen) iov[cnt++] = {const_cast<char*>(pa), alen};
        if (blen) iov[cnt++] = {const_cast<char*>(pb), blen};
        msghdr mh{};
        mh.msg_iov = iov;
        mh.msg_iovlen = cnt;
        ssize_t n = sendmsg(fd, &mh, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        size_t k = (size_t)n;
        size_t t = std::min(k, alen);
        pa += t;
        alen -= t;
        k -= t;
        pb += k;
        blen -= k;
    }
    return true;
}

bool readAll(int fd, void* buf, size_t len) {
    char* p = static_cast<char*>(buf);
    while (len) {
        ssize_t n = read(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        p += n;
        len -= n;
    }
    return true;
}

struct Global {
    gfxstream::RenderLibPtr lib;
    gfxstream::RendererPtr renderer;
    gfxstream::OnLastColorBufferRef onLastColorBufferRef;
    std::atomic<uint64_t> nextPuid{1};
    std::atomic<gfxstream_sync_trigger_wait_t> triggerWait{nullptr};
    int fbWidth = 0, fbHeight = 0;
};
Global* g = nullptr;
// 特性 AhbColorBuffer 的状态，渲染器初始化完才有值（-1 = 还没好）。缓冲服务在别的线程上看它，不能直接看 g
std::atomic<int> gAhbFeature{-1};

// 统计（App 的「测流畅度」用）：opengles pipe 的收发量和往返时间。
// 客户机的 GL 调用要返回值时（glGet*、eglSwapBuffers 等）会停下来等主机回话，每等一次就是一个往返：
//   主机耗时 = 客户机最后一条数据到 → 主机回话（渲染器解码、在手机 GPU 上执行）
//   客户机耗时 = 主机回话发出 → 客户机下一条数据到（虚拟机内核送达、唤醒线程、编码下一批指令、送回来）
uint64_t nowNs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + ts.tv_nsec;
}
struct GlStats {
    std::atomic<uint64_t> inMsgs{0}, inBytes{0}, outMsgs{0}, outBytes{0};
    std::atomic<uint64_t> guestTurns{0}, guestNs{0}, guestSlow{0};
    // 客户机耗时分布：<0.1 / <0.3 / <1 / <3 / <10 / ≥10 ms。≥10ms 的多半是两帧之间闲着，不算往返延迟
    std::atomic<uint64_t> guestHist[6]{};
    std::atomic<uint64_t> hostTurns{0}, hostNs{0}, hostSlow{0}, hostMax{0};
    // 主机耗时分布，分档同上
    std::atomic<uint64_t> hostHist[6]{};
    std::atomic<uint64_t> syncWaits{0};
    // 栅栏：客户机要求等 GPU 完成 → 主机放行（timeline +1）的耗时，分档 <1 / <3 / <10 / ≥10 ms
    std::atomic<uint64_t> fenceN{0}, fenceNs{0}, fenceMax{0};
    std::atomic<uint64_t> fenceHist[4]{};
    std::atomic<uint64_t> since{0};
};
GlStats gStats;

// 每种 GL 调用引起的往返（v45）：客户机停下来等主机回话之前发的最后一条指令，就是要回话的那个调用。
// 按指令号记次数和主机耗时，看每帧的往返都花在哪些调用上（glGet*、rcCreateSyncKHR……）
constexpr uint32_t kMaxOp = 10100;
std::atomic<uint32_t> gOpTurns[kMaxOp];
std::atomic<uint64_t> gOpHostNs[kMaxOp];
std::atomic<uint64_t> gOpBadStreams{0};

int histBucket(uint64_t d) {
    static const uint64_t edges[5] = {100000, 300000, 1000000, 3000000, 10000000};
    int b = 0;
    while (b < 5 && d >= edges[b]) b++;
    return b;
}
void atomicMax(std::atomic<uint64_t>& m, uint64_t v) {
    uint64_t cur = m.load();
    while (v > cur && !m.compare_exchange_weak(cur, v)) {}
}

// 合成/送显指令的到达间隔（v110）：客户机每发一次「送显/合成」指令，记它和上一次同种指令之间隔了多久。
// 画面是否均匀、能不能到 60 帧，先看这里：间隔分布集中在 <20ms 里才跟得上 60 帧（16.7ms），
// 有一堆 ≥28ms 就是客户机出帧不均（和主机渲染快慢无关）。
// 用到的指令号：10018 rcFBPost、10037 rcCompose、10058 rcComposeAsync、10060 rcComposeWithoutPost
// （hwc3 走哪一个看安卓版本和异步开关，四个分开数）。所有 opengles pipe 合在一起算，热路径只有原子操作，不加锁。
constexpr int kArrN = 4;
constexpr uint32_t kArrOps[kArrN] = {10018, 10037, 10058, 10060};
constexpr const char* kArrNames[kArrN] = {"rcFBPost", "rcCompose", "rcComposeAsync", "rcComposeWithoutPost"};
// 分档上限（毫秒）：<9、<13、<20、<28、<40、<60、≥60
constexpr int kArrBuckets = 7;
constexpr uint64_t kArrEdgesNs[kArrBuckets - 1] = {9000000, 13000000, 20000000, 28000000, 40000000, 60000000};
// 间隔 ≥500ms 当作画面静止的空闲间隔：只记进末档，不进平均和最长（否则一次几秒的空闲会把平均拉高好几毫秒）
constexpr uint64_t kArrIdleNs = 500000000;
struct ArrStat {
    std::atomic<uint64_t> last{0};  // 上一次到达的时刻（取统计时清零：窗口里第一次到达只记时刻、不算间隔，避开静止期的空闲间隔）
    std::atomic<uint64_t> count{0}, intervals{0}, sumNs{0}, maxNs{0};
    std::atomic<uint64_t> hist[kArrBuckets]{};
};
ArrStat gArr[kArrN];
TapProbe gTap;  // 触摸到画面（tap_probe.h）
// 第一帧到了以后 3 秒，把本进程各线程的 nice 记一份日志（serve 开头重新置位，每次虚拟机连上记一次）
std::atomic<bool> gThreadDumpArmed{false};

void atomicMaxRelaxed(std::atomic<uint64_t>& m, uint64_t v) {
    uint64_t cur = m.load(std::memory_order_relaxed);
    while (v > cur && !m.compare_exchange_weak(cur, v, std::memory_order_relaxed)) {}
}

void dumpThreads(const char* label) {
    // 线程表：线程号、名字、nice、累计 CPU 时间（时钟节拍）。gfxstream 的 Post 线程是哪个，nice 是 0 还是 -8，看这张表
    DIR* d = opendir("/proc/self/task");
    if (!d) return;
    logf("vmgfx 线程表（%s）：tid comm nice cpu节拍（累计值，两张表相减才是这段时间的耗时）", label);
    int shown = 0;
    while (dirent* e = readdir(d)) {
        int tid = atoi(e->d_name);
        if (tid <= 0 || shown >= 200) continue;
        char path[64], buf[1024];
        snprintf(path, sizeof(path), "/proc/self/task/%d/stat", tid);
        FILE* f = fopen(path, "r");
        if (!f) continue;
        size_t n = fread(buf, 1, sizeof(buf) - 1, f);
        fclose(f);
        buf[n] = 0;
        // 格式：pid (comm) state ...；comm 里可能有空格和括号，所以从最后一个 ')' 往后数
        const char* lp = strchr(buf, '(');
        const char* rp = strrchr(buf, ')');
        if (!lp || !rp || rp < lp) continue;
        std::string comm(lp + 1, rp - lp - 1);
        // ')' 之后的字段从第 3 个（state）开始：utime 是第 14 个、stime 第 15 个、nice 第 19 个
        unsigned long long ut = 0, st = 0;
        long nice = 0;
        char state;
        long long skip;
        int got = sscanf(rp + 1, " %c %lld %lld %lld %lld %lld %lld %lld %lld %lld %lld %llu %llu %lld %lld %lld %ld",
                         &state, &skip, &skip, &skip, &skip, &skip, &skip, &skip, &skip, &skip, &skip, &ut,
                         &st, &skip, &skip, &skip, &nice);
        if (got < 17) continue;
        logf("vmgfx 线程：%d %s %ld %llu", tid, comm.c_str(), nice, ut + st);
        shown++;
    }
    closedir(d);
}

// 起一个分离线程，delaySec 秒后记一张线程表。不在调用线程里读 /proc，调用方（统计在界面线程）不会被卡住；
// 线程创建失败（线程或内存耗尽）只是少一张表，不能让异常把进程带走。
void spawnDumpThreads(const char* label, int delaySec) {
    try {
        std::thread([label, delaySec] {
            pthread_setname_np(pthread_self(), "vmgfx-dump");
            if (delaySec > 0) {
                struct timespec ts = {delaySec, 0};
                while (nanosleep(&ts, &ts) < 0 && errno == EINTR) {}
            }
            dumpThreads(label);
        }).detach();
    } catch (...) {
    }
}

// now = 这批数据到达的时刻（一批里有多条指令时共用，同一批里的间隔算 0）。
// 注意：这是主机收到数据的时刻，不是客户机发出的时刻。客户机把几次合成攒在一次写里时，它们共用一个时刻，
// 会在 <9ms 档里多出一堆 0 间隔；<9ms 档很多、同时 ≥28ms 档也很多，是客户机攒批，不是 120Hz 出帧。
void noteArrival(int idx, uint64_t now) {
    if (idx != 3) gTap.arrive(now);  // 只合成不送显的那种不算
    ArrStat& a = gArr[idx];
    a.count.fetch_add(1, std::memory_order_relaxed);
    uint64_t prev = a.last.exchange(now, std::memory_order_relaxed);
    if (prev && now >= prev) {
        uint64_t d = now - prev;
        if (d >= kArrIdleNs) {
            a.hist[kArrBuckets - 1].fetch_add(1, std::memory_order_relaxed);
        } else {
            int b = 0;
            while (b < kArrBuckets - 1 && d >= kArrEdgesNs[b]) b++;
            a.hist[b].fetch_add(1, std::memory_order_relaxed);
            a.intervals.fetch_add(1, std::memory_order_relaxed);
            a.sumNs.fetch_add(d, std::memory_order_relaxed);
            atomicMaxRelaxed(a.maxNs, d);
        }
    }
    if (gThreadDumpArmed.load(std::memory_order_relaxed) && gThreadDumpArmed.exchange(false)) {
        spawnDumpThreads("第一帧后 3 秒", 3);
    }
}

// 有显示窗口的：手机，和云端的 test/present_gl_test.cpp（那里 window 是 X 的窗口号，不用管引用）
#if defined(__ANDROID__) && !defined(VMGFX_WINDOW)
#define VMGFX_WINDOW 1
#endif
#ifdef VMGFX_WINDOW
void windowRef(void* window, bool get) {
#ifdef __ANDROID__
    if (get) ANativeWindow_acquire(static_cast<ANativeWindow*>(window));
    else ANativeWindow_release(static_cast<ANativeWindow*>(window));
#else
    (void)window, (void)get;
#endif
}
#endif

// 跟着手机的 vsync：App 报的期限、交帧的时刻都进 gPace
std::mutex gPaceLock;
vmgfx::VsyncPace& pace() {
    static vmgfx::VsyncPace p([] {
        const char* v = getenv("VMGFX_VSYNC_MARGIN_US");
        const int us = v ? atoi(v) : 0;
        return us >= 500 && us <= 8000 ? us * 1000ll : 0;  // 0 = 自己定
    }());
    return p;
}
// 滑动时逐帧记录（docs/refresh-rate.md §7）。没在滑动时每一帧只多几次加锁
vmgfx::SlideLog gSlides;
std::atomic<int> gLayered{0};  // 上一次报 vsync 以后，图层由渲染器一次画完的帧比客户机自己画好的多几帧
const gfxstream::host::VmgfxFrames kSlideHooks = {
    [](const void* what, size_t bytes) {
        const int64_t now = (int64_t)nowNs();
        gLayered += bytes >= 2 * sizeof(gfxstream::host::ComposeLayer) ? 1 : -1;
        uint32_t h = 2166136261u;
        if (gSlides.recording(now))
            for (size_t i = 0; i < bytes; i++) h = (h ^ static_cast<const uint8_t*>(what)[i]) * 16777619u;
        gSlides.begin(now, h);
    },
    [] { return gSlides.handing((int64_t)nowNs()); },
    [](uint64_t frame, int64_t gpu, int64_t latch, int64_t present) {
        gSlides.shown(frame, gpu, latch, present);
        std::lock_guard<std::mutex> lock(gPaceLock);
        pace().latched(latch);
    },
    [](gfxstream::host::VmgfxFrames::Wait what, int64_t ns) { gSlides.waited(what == gfxstream::host::VmgfxFrames::kGpu, ns); },
};
std::atomic<int> gThreadTable{1};  // 取统计时要不要顺便记一张线程表（vmgfx_tune 的 thread_table）
std::atomic<int64_t> gTouchAt{INT64_MIN / 2};  // 上一次往虚拟机送触摸、按键的时刻
std::atomic<int64_t> gUpAt{INT64_MIN / 2}, gKeyAt{INT64_MIN / 2};  // 上一次松手、按键（不是触摸）的时刻
std::atomic<bool> gFinger{false};                                   // 手指按着
// 写明哪次刷新上屏（frameslot.h）：只有直接送手机的合成器、跟着手机的 vsync、余量自己定时才写。都拿着 gPaceLock
vmgfx::FrameSlot gSlot;
bool gSlotAsked = false, gSlotUsed = false;  // 正在交的这一帧、上一帧走的是不是能写的那条路
const gfxstream::host::VmgfxWhen kSlotHooks = {
    []() -> int64_t {
        const int64_t now = (int64_t)nowNs();
        using Slot = vmgfx::FrameSlot;
        // 惯性滑动最多攒 3 秒；按键、手柄要跟手，和手指按着一样
        const auto mode = gFinger || now - gKeyAt < 1000000000 ? Slot::kTight : now - gUpAt < 3000000000 ? Slot::kGrow : Slot::kKeep;
        std::lock_guard<std::mutex> lock(gPaceLock);
        gSlotAsked = true;
        return gSlot.ask(now, mode);
    },
    [](int64_t want, int64_t latch, int64_t done) {
        bool stop, over;
        {
            std::lock_guard<std::mutex> lock(gPaceLock);
            stop = gSlot.took(want, latch, done), over = gSlot.over();
        }
        if (stop) logf("画面写明哪次刷新上屏：手机没照着收，%s，余量回到平常的", over ? "这次开机不写了" : "歇 10 秒再试");
    },
};
int gVsyncTold = 0;  // 这台虚拟机连上以后「跟着手机的 vsync」说过几次。拿着 gPaceLock
int gVsyncTurns = 0;  // 手机的刷新率换过几次，头 kVsyncTurns 次各写一行。拿着 gPaceLock
constexpr int kVsyncTurns = 20;
void framePosted(bool late) {
    const int64_t now = (int64_t)nowNs();
    gSlides.handed(now);
    std::lock_guard<std::mutex> lock(gPaceLock);
    gSlotUsed = gSlotAsked, gSlotAsked = false;
    // 相位只照手指在动的那些帧学。开机动画走的不是应用那条路，照它学的差了半个周期（v177 的真机日志）
    if (now - gTouchAt > vmgfx::SlideLog::kAfter) return;
    if (late) pace().handed(now);
    else pace().posted(now);
}
void frameDrawn(int64_t at) {
    std::lock_guard<std::mutex> lock(gPaceLock);
    pace().drawn(at);
}
// 送显还等不等显卡画完（gl/post_async.h）
void logPostAsync() {
    const std::string off = gfxstream::host::gl::postAsync().off() ?: "";
    logf("送显不等显卡画完：%s%s%s", off.empty() ? "开" : "没开（",
         off.empty() ? "" : off == "env" ? "VMGFX_POST_ASYNC=0" : off == "direct" ? "没有直接送手机的合成器" : off == "export" ? "导不出原生栅栏" : "连着三次等不到",
         off.empty() ? "" : "）");
}

// 显示窗口（App 的 SurfaceView）：渲染器可能还没初始化，先记下来，初始化完再接上。
// 渲染器在 PostWorker 线程里把客户机 post 的帧直接画到这个窗口的 EGL surface 上（不读回 CPU）。
std::mutex gWinLock;
void* gWin = nullptr;  // ANativeWindow*（已 acquire）
int gWinW = 0, gWinH = 0;

// 画面直接送手机的合成器（gl/direct_present.h）：VMGFX_DIRECT=1 才开。每次窗口变了都先放开旧的
void applyDirectLocked(bool on) {
    static const bool want = [] {
        const char* v = getenv("VMGFX_DIRECT");
        return v && !strcmp(v, "1");
    }();
    if (!want) return;
    const char* why = "";
    if (!on) {
        gfxstream::host::vmgfxSetDirectWindow(nullptr, 0, 0, &why);
    } else if (gfxstream::host::vmgfxSetDirectWindow(gWin, gWinW, gWinH, &why)) {
        logf("直接送手机的合成器：已接上");
        logPostAsync();
    } else {
        logf("直接送手机的合成器：用不了（%s），照原来的送", why);
    }
}

bool gWinFull = false, gWinRetry = false;  // 因为上下文用完了没接上；有一条线程在再试

void applyWindowLocked(bool retry = false) {
    if (!g || !g->renderer) return;
#ifdef VMGFX_WINDOW
    namespace cg = gfxstream::host::ctxguard;
    gWinFull = false;
    applyDirectLocked(false);
    if (gWin) {
        // fbw/fbh 不是客户机画面尺寸，而是画面在窗口里显示的大小（PostWorker 的 GL 视口），
        // 客户机的帧会拉伸到这个大小。SurfaceView 已经按客户机宽高比摆好，直接铺满整个窗口
        // 窗口横竖和客户机面板不一样 = 客户机转到了 ROTATION_90（面板上的内容顺时针转了 90°），这里转回来。
        // 270 对应 texture_draw 顶点表的「窗口左上角取面板右上角」；触摸的反向换算在 GuestGeometry.panelTouch，两边要一起改
        float rot = (gWinW > gWinH) != (g->fbWidth > g->fbHeight) ? 270.0f : 0.0f;
        cg::tError = 0;
        bool ok = g->renderer->showOpenGLSubwindow((FBNativeWindowType)(uintptr_t)gWin, 0, 0, gWinW, gWinH,
                                                   gWinW, gWinH, 1.0f, rot, true, false);
        gWinFull = !ok && cg::tError == 0x3003 && cg::save();
        if (ok || !retry)
            logf("显示窗口 %dx%d（客户机画面 %dx%d 拉伸铺满，转 %d 度）：%s%s", gWinW, gWinH, g->fbWidth, g->fbHeight, (int)rot,
                 ok ? "已接上" : gWinFull ? "失败，上下文用完了，请虚拟机放掉一些再接" : "失败", sinceConnect().c_str());
        // 不再试的话画面一直是黑的，要等窗口下次断开再接上。这里在界面线程上，不能等
        if (gWinFull && !gWinRetry) {
            gWinRetry = true;
            std::thread([] {
                for (int i = 0;; i++) {
                    if (i % 5 == 0) ctxNeed(true);
                    usleep(i < 20 ? 300000 : 2000000);
                    std::lock_guard<std::mutex> lock(gWinLock);
                    if (gWinFull) applyWindowLocked(true);  // 不是的话：窗口断开了，或者别处已经接上
                    if (gWinFull) continue;
                    gWinRetry = false;
                    return;
                }
            }).detach();
        }
        if (ok) applyDirectLocked(true);
        if (ok) g->renderer->repaintOpenGLDisplay();
    } else {
        g->renderer->destroyOpenGLSubwindow();
        logf("显示窗口已断开%s", sinceConnect().c_str());
    }
#endif
}

// 显示模式表（docs/refresh-rate.md）：App 给的，每次有虚拟机连上时才换进渲染器。
// 开着的虚拟机启动时已经读过一遍，中途换掉它也看不到，还会让渲染器的尺寸和它对不上。
std::mutex gModeLock;
int gModeW = 0, gModeH = 0;  // 0 = App 没给（按 vmgfx_run 的尺寸，只有 60 Hz）
std::vector<int> gModeFps;

void applyModes() {
    std::lock_guard<std::mutex> lock(gModeLock);
    if (!gModeW || !gfxstream::host::vmgfxSetDisplayModes(gModeW, gModeH, gModeFps.data(), (int)gModeFps.size())) return;
    std::string list;
    for (int f : gModeFps) list += (list.empty() ? "" : "/") + std::to_string(f);
    logf("显示模式：%dx%d，%s Hz", gModeW, gModeH, list.c_str());
    std::lock_guard<std::mutex> win(gWinLock);
    if (g->fbWidth == gModeW && g->fbHeight == gModeH) return;
    g->fbWidth = gModeW;
    g->fbHeight = gModeH;
    if (gWin) applyWindowLocked();  // 转不转要按新尺寸重算
}

// 一个虚拟机连接：所有 pipe 共用，发送要加锁（每条消息头 + 数据必须连续写）
class Conn {
  public:
    explicit Conn(int fd) : mFd(fd) {}
    bool send(uint32_t id, uint32_t type, const void* data, size_t len) {
        std::lock_guard<std::mutex> lock(mTxLock);
        do {
            uint32_t n = len > kMaxPayload ? kMaxPayload : (uint32_t)len;
            uint32_t hdr[3] = {id, type, n};
            if (!writeAll2(mFd, hdr, sizeof(hdr), data, n)) return false;
            data = static_cast<const char*>(data) + n;
            len -= n;
        } while (len);
        return true;
    }
    int fd() const { return mFd; }

  private:
    int mFd;
    std::mutex mTxLock;
};

// 当前连着的虚拟机（栅栏信号从渲染器的线程发回来，要找到连接）
std::mutex gConnLock;
Conn* gConn = nullptr;
int gConnGen = 0;  // 第几个连接（只在 serve 的线程里改）

// 只看一眼就放锁：拿着 gConnLock 不能进渲染器（它的线程放栅栏时要这把锁）。连上过之后 g 一直在
bool connected() {
    std::lock_guard<std::mutex> lock(gConnLock);
    return gConn != nullptr;
}

// 每条 timeline 上还没放行的栅栏等待（收到的时间），按先后顺序放行
std::mutex gFenceLock;
std::unordered_map<uint64_t, std::deque<uint64_t>> gFencePending;

void fenceWaitStarted(uint64_t timeline) {
    std::lock_guard<std::mutex> lock(gFenceLock);
    auto& q = gFencePending[timeline];
    if (q.size() < 256) q.push_back(nowNs());
}

void syncTimelineInc(uint64_t timeline, uint32_t count) {
    {
        uint64_t now = nowNs();
        std::lock_guard<std::mutex> lock(gFenceLock);
        auto it = gFencePending.find(timeline);
        for (uint32_t i = 0; it != gFencePending.end() && i < count && !it->second.empty(); i++) {
            uint64_t d = now - it->second.front();
            it->second.pop_front();
            gStats.fenceN++;
            gStats.fenceNs += d;
            atomicMax(gStats.fenceMax, d);
            gStats.fenceHist[d < 1000000 ? 0 : d < 3000000 ? 1 : d < 10000000 ? 2 : 3]++;
        }
        if (it != gFencePending.end() && it->second.empty()) gFencePending.erase(it);
    }
    SyncInc inc{timeline, count, 0};
    std::lock_guard<std::mutex> lock(gConnLock);
    if (gConn) gConn->send(0, kSyncInc, &inc, sizeof(inc));
}
// 下面三个只在 virtio-gpu 路径用到，goldfish pipe 用不上
uint64_t syncCreateTimeline() { return 0; }
int syncCreateFence(uint64_t, uint32_t) { return -1; }
void syncDestroyTimeline(uint64_t) {}
void syncRegisterTriggerWait(gfxstream_sync_trigger_wait_t fn) { g->triggerWait = fn; }
bool syncDeviceExists() { return !getenv("VMGFX_NO_SYNC"); }

// 服务往客户机回数据的出口：goldfish pipe 或 vsock 连接
class Sink {
  public:
    virtual ~Sink() = default;
    virtual bool send(const void* data, size_t len) = 0;
    virtual size_t backlog() { return 0; }  // 客户机还没收走、攒在这边的字节数
};

class PipeSink : public Sink {
  public:
    PipeSink(Conn* conn, uint32_t id) : mConn(conn), mId(id) {}
    bool send(const void* data, size_t len) override { return mConn->send(mId, kData, data, len); }

  private:
    Conn* mConn;
    uint32_t mId;
};

class Pipe {
  public:
    explicit Pipe(Sink* out) : mOut(out) {}
    virtual ~Pipe() = default;
    virtual void onData(const char* data, size_t len) = 0;
    // 客户机关闭了 pipe（或虚拟机断开）
    virtual void onGuestClose() {}

  protected:
    Sink* mOut;
};

class OpenglesPipe : public Pipe {
  public:
    explicit OpenglesPipe(Sink* out) : Pipe(out) {
        mChannel = g->renderer->createRenderChannel(nullptr, -1);
        if (mChannel) mReader = std::thread([this] { readLoop(); });
    }
    ~OpenglesPipe() override {
        if (mChannel) mChannel->stop();
        if (mReader.joinable()) mReader.join();
    }
    void onData(const char* data, size_t len) override {
        if (!mChannel) return;
        uint64_t now = nowNs();
        gStats.inMsgs++;
        gStats.inBytes += len;
        if (uint64_t out = mLastOut.exchange(0)) {
            uint64_t d = now - out;
            int b = histBucket(d);
            gStats.guestHist[b]++;
            if (b < 5) {  // 只把 10ms 以内的算进平均（更长的是闲着等下一帧）
                gStats.guestTurns++;
                gStats.guestNs += d;
                if (d > 1000000) gStats.guestSlow++;
            }
        }
        mLastIn = now;
        parseOps(reinterpret_cast<const uint8_t*>(data), len, now);
        gfxstream::RenderChannel::Buffer buf;
        buf.resize_noinit(len);
        memcpy(buf.data(), data, len);
        while (true) {
            auto r = mChannel->tryWrite(std::move(buf));
            if (r == gfxstream::RenderChannel::IoResult::Ok) return;
            if (r != gfxstream::RenderChannel::IoResult::TryAgain) return;
            mChannel->waitUntilWritable();
        }
    }

  private:
    // 指令流：开头 4 字节标志，之后每条指令是「指令号 u32 + 总长 u32（含这 8 字节）+ 参数」
    void parseOps(const uint8_t* p, size_t len, uint64_t now) {
        while (len > 0 && !mBad) {
            if (mFlagsLeft) {
                size_t k = std::min(len, (size_t)mFlagsLeft);
                mFlagsLeft -= k;
                p += k;
                len -= k;
                continue;
            }
            if (mSkip) {
                size_t k = std::min<uint64_t>(len, mSkip);
                mSkip -= k;
                p += k;
                len -= k;
                continue;
            }
            size_t k = std::min(len, (size_t)(8 - mHdrLen));
            memcpy(mHdr + mHdrLen, p, k);
            mHdrLen += k;
            p += k;
            len -= k;
            if (mHdrLen < 8) break;
            uint32_t op, size;
            memcpy(&op, mHdr, 4);
            memcpy(&size, mHdr + 4, 4);
            mHdrLen = 0;
            if (size < 8 || size > (256u << 20) || op >= kMaxOp) {
                mBad = true;  // 对不上就不再解析这条 pipe（只影响统计）
                gOpBadStreams++;
                mLastOp = 0;
                break;
            }
            mLastOp = op;
            for (int i = 0; i < kArrN; i++)
                if (op == kArrOps[i]) {
                    noteArrival(i, now);
                    break;
                }
            // 滑动的账：应用交了一帧（rcFlushWindowColorBuffer 三种）、要合成了（五种，和渲染那头的 begin 一一对应）
            if (op == 10016 || op == 10031 || op == 10055) gSlides.flushed((int64_t)now);
            else if (op == 10018 || op == 10037 || op == 10058 || op == 10060 || op == 10061) gSlides.come((int64_t)now);
            mSkip = size - 8;
        }
    }

    void readLoop() {
        pthread_setname_np(pthread_self(), "vmgfx-rd");
        while (true) {
            gfxstream::RenderChannel::Buffer buf;
            auto r = mChannel->tryRead(&buf);
            if (r == gfxstream::RenderChannel::IoResult::TryAgain) {
                mChannel->waitUntilReadable();
                if ((int)mChannel->state() & (int)gfxstream::RenderChannel::State::Stopped) break;
                continue;
            }
            if (r != gfxstream::RenderChannel::IoResult::Ok) break;
            uint64_t now = nowNs();
            if (uint64_t in = mLastIn.exchange(0)) {
                gStats.hostTurns++;
                gStats.hostNs += now - in;
                if (now - in > 1000000) gStats.hostSlow++;
                gStats.hostHist[histBucket(now - in)]++;
                atomicMax(gStats.hostMax, now - in);
                uint32_t op = mLastOp.load();
                if (op && op < kMaxOp) {
                    gOpTurns[op]++;
                    gOpHostNs[op] += now - in;
                }
            }
            if (!mOut->send(buf.data(), buf.size())) break;
            gStats.outMsgs++;
            gStats.outBytes += buf.size();
            mLastOut = nowNs();
        }
    }

    std::atomic<uint64_t> mLastIn{0}, mLastOut{0};
    std::atomic<uint32_t> mLastOp{0};
    uint32_t mFlagsLeft = 4;
    uint64_t mSkip = 0;
    uint8_t mHdr[8];
    uint32_t mHdrLen = 0;
    bool mBad = false;
    gfxstream::RenderChannelPtr mChannel;
    std::thread mReader;
};

class ProcessPipe : public Pipe {
  public:
    ProcessPipe(Sink* out, const Guest& who) : Pipe(out), mWho(who) {}
    void onData(const char* data, size_t len) override {
        mIn.append(data, len);
        if (mPuid || mIn.size() < 4) return;
        int32_t confirm;
        memcpy(&confirm, mIn.data(), 4);
        if (confirm != 100) {
            logf("GLProcessPipe: 意外的确认值 %d", confirm);
            return;
        }
        mPuid = g->nextPuid++;
        {
            std::lock_guard<std::mutex> lock(gGuestsLock);
            gGuests[mPuid] = mWho;
        }
        g->renderer->onGuestGraphicsProcessCreate(mPuid);
        mOut->send(&mPuid, sizeof(mPuid));
    }
    void onGuestClose() override {
        if (mPuid) g->renderer->cleanupProcGLObjects(mPuid);
    }

  private:
    std::string mIn;
    const Guest mWho;
    uint64_t mPuid = 0;
};

class RefcountPipe : public Pipe {
  public:
    using Pipe::Pipe;
    void onData(const char* data, size_t len) override { mIn.append(data, len); }
    void onGuestClose() override {
        if (mIn.size() >= 4 && g->onLastColorBufferRef) {
            uint32_t handle;
            memcpy(&handle, mIn.data(), 4);
            g->onLastColorBufferRef(handle);
        }
    }

  private:
    std::string mIn;
};

// 测试用（gfpipe-test，R5）：客户机写 4 字节 N（小端），主机回 N 个字节，第 i 个是 (i * 7 + 3) & 0xff。
// 一次回的 N 可以到几 MiB（Conn::send 按 1 MiB 一条切），用来在客户机的 goldfish pipe 驱动上收大消息
class EchoPipe : public Pipe {
  public:
    using Pipe::Pipe;
    void onData(const char* data, size_t len) override {
        mIn.append(data, len);
        while (mIn.size() >= 4) {
            uint32_t n;
            memcpy(&n, mIn.data(), 4);
            mIn.erase(0, 4);
            std::string reply(n, '\0');
            for (uint32_t i = 0; i < n; i++) reply[i] = (char)((i * 7 + 3) & 0xff);
            mOut->send(reply.data(), reply.size());
        }
    }

  private:
    std::string mIn;
};

// ---- 手机的传感器、定位给虚拟机用（用户在「隐私权限」里允许了才有数据，见 vmgfx.h）----
// 这里只管收发，给不给、给什么都由 App 决定。gDevLock 也是 vsock 连接的锁：App 的线程发数据时要经过它，两把锁会互等
std::recursive_mutex gDevLock;
std::string gModemImei;  // vmgfx_set_modem 给的，下一台虚拟机用；空 = 没有虚拟基带。拿着 gDevLock 用
std::map<int, class QemudPipe*> gDevs;  // 归 gDevLock 管
int gDevNext = 1;
std::atomic<int> gDevMask{0};
std::atomic<vmgfx_dev_fn> gDevFn{nullptr};
constexpr size_t kDevBacklog = 16 * 1024;  // 客户机不收就丢新的：传感器数据过时了没有用

// ---- 客户机的 CPU 画的缓冲：请虚拟机内核把内容送来 ----
// 客户机的 CPU 画完一块图形缓冲，gralloc 只发来一个地址（rcUpdateColorBufferDMA：(1<<40)+块的位置），渲染器要自己去取内容。
// 虚拟机的内存这边看不到，所以问内核要（GFPIPE_FETCH，补丁 0140）：渲染线程发一条请求就睡，收数据的线程（serve）把字节
// 直接读进它的缓冲，齐了叫醒它。规矩：
//   等的时候不拿任何锁：收数据的线程可能正等着别的渲染线程腾地方，那个线程要的锁这边不能占着。
//   总会等完：1 秒没有新的字节、一共 3 秒、虚拟机断开都算没取到。连着 3 次等不到就歇 5 秒再问，不让每一帧都卡住。
//   迟到的字节照样要从 socket 里读掉。它说明虚拟机还活着，第一次歇的时候可以马上再试一次；这次又没等到，就歇满 5 秒：
//   总是晚一点的虚拟机，每一帧都等 1 秒也画不出来。
//   几个线程在同一次卡顿里都没等到，只算一次。
//   没等到的不再问第二遍：画的那个线程要多卡 1 秒，虚拟机要把没人要的那份也送完。
//   内核先说过它会答才问（老内核不会，和以前一样留着原来的画面）。
//   位置是发指令的客户机进程说的，内核不知道是谁在问：自己拼指令的进程能取到别人的块，包括相机给分析用的 YUV
//   （这种块没有 ColorBuffer，以前不出虚拟机内核）。gfxstream 本来就让它按编号读任何 ColorBuffer，所以没有另外挡。
struct Fetch {
    std::unique_ptr<uint8_t[]> buf;
    size_t cap = 0, want = 0, got = 0;
    enum { kWait, kDone, kNone, kGone } state = kWait;  // kNone = 内核说没有这一块，kGone = 虚拟机断开了
    uint64_t moved = 0;                                 // 最近一次来字节的时刻
    std::condition_variable cv;
};
using FetchPtr = std::shared_ptr<Fetch>;
constexpr uint64_t kFetchStallNs = 1000000000ull, kFetchMaxNs = 3000000000ull, kFetchRestNs = 5000000000ull;
constexpr uint64_t kFetchIdleNs = 2000000000ull;
constexpr int kFetchMisses = 3;
constexpr size_t kFetchSpare = 3;                 // 用完的内存留几块（一帧 8 MB，每帧重新要一次很慢）
constexpr size_t kFetchMax = 256u << 20;          // 一块缓冲不会有这么大
std::mutex gFetchLock;                            // 只在找、放、看状态时拿一下，不拿着它读 socket、发请求
std::map<uint32_t, FetchPtr> gFetches;            // 编号 → 在等的
std::vector<FetchPtr> gFetchSpare;
std::atomic<bool> gFetchOn{false};                // 连着的虚拟机会答
uint32_t gFetchNext = 0;
int gFetchMissed = 0;
uint64_t gFetchRest = 0, gFetchTouch = 0;         // 歇到什么时候（gFetchMissed 够了才算）；最近一次用到内存的时刻
uint64_t gFetchMissAt = 0;                        // 最近算进 gFetchMissed 的一次
bool gFetchIdling = false;
thread_local FetchPtr tFetch;                     // 渲染线程正在上传的（到 dmaDone）
struct FetchStats {
    std::atomic<uint64_t> n{0}, bytes{0}, ns{0}, max{0}, late{0};
};
FetchStats gFetchStats;                           // 这台虚拟机连上以后的

// 取过才有的线程：两秒没人用就把内存还掉，自己也结束
void fetchIdle() {
    pthread_setname_np(pthread_self(), "vmgfx-fetch");
    std::vector<FetchPtr> gone;
    while (true) {
        usleep(500000);
        std::lock_guard<std::mutex> lock(gFetchLock);
        if (nowNs() - gFetchTouch < kFetchIdleNs) continue;
        gone.swap(gFetchSpare);
        gFetchIdling = false;
        return;
    }
}

// 用完的收着。收数据的线程还在往里读的（等不及先走了）不能收，它读完自己会放手
void fetchGive(FetchPtr f) {
    std::lock_guard<std::mutex> lock(gFetchLock);
    gFetchTouch = nowNs();
    if (!gFetchIdling) {
        try {
            std::thread(fetchIdle).detach();
            gFetchIdling = true;
        } catch (...) {
        }
    }
    if (gFetchIdling && f.use_count() == 1 && gFetchSpare.size() < kFetchSpare) gFetchSpare.push_back(std::move(f));
}

// 渲染线程：取 offset 起的 len 字节。没取到返回空的
FetchPtr fetchGet(uint64_t offset, size_t len) {
    if (!gFetchOn.load() || !len || len > kFetchMax) return nullptr;
    FetchPtr f;
    uint32_t id;
    {
        std::lock_guard<std::mutex> lock(gFetchLock);
        if (gFetchMissed >= kFetchMisses && nowNs() < gFetchRest) return nullptr;
        if (!gFetchSpare.empty()) f = std::move(gFetchSpare.back()), gFetchSpare.pop_back();
    }
    if (!f) f = std::make_shared<Fetch>();
    if (f->cap < len) {
        f->buf.reset();
        f->buf.reset(new (std::nothrow) uint8_t[len]);  // 不清零：马上就写满
        f->cap = f->buf ? len : 0;
        if (!f->buf) return nullptr;
    }
    f->want = len, f->got = 0, f->state = Fetch::kWait;
    const uint64_t t0 = f->moved = nowNs();
    {
        std::lock_guard<std::mutex> lock(gFetchLock);
        if (!gFetchOn.load()) return nullptr;
        while (!(id = ++gFetchNext) || gFetches.count(id)) {}
        gFetches[id] = f;
    }
    const FetchReq req{offset, (uint32_t)len, 0};
    bool sent;
    {
        std::lock_guard<std::mutex> lock(gConnLock);
        sent = gConn && gConn->send(id, kFetch, &req, sizeof(req));
    }
    std::unique_lock<std::mutex> lock(gFetchLock);
    while (sent && f->state == Fetch::kWait) {
        const uint64_t until = std::min(f->moved + kFetchStallNs, t0 + kFetchMaxNs), now = nowNs();
        if (now >= until) break;
        f->cv.wait_for(lock, std::chrono::nanoseconds(until - now));
    }
    gFetches.erase(id);
    if (f->state == Fetch::kDone) {
        const uint64_t ns = nowNs() - t0;
        gFetchStats.n++, gFetchStats.bytes += len, gFetchStats.ns += ns;
        atomicMax(gFetchStats.max, ns);
        return f;
    }
    if (sent && f->state == Fetch::kWait) {
        gFetchStats.late++;
        if (t0 < gFetchMissAt) return nullptr;  // 上一次算的时候它已经在等了：同一次卡顿
        gFetchMissAt = nowNs();
        gFetchRest = gFetchMissAt + kFetchRestNs;
        if (++gFetchMissed == kFetchMisses) logf("虚拟机内核一直没有送来缓冲的内容，歇 5 秒再问");
    }
    return nullptr;
}

// 收数据的线程：一条 kFetch 的头已经读了。返回 false = 连接断了
bool fetchData(int fd, uint32_t id, uint32_t len, std::vector<char>& skip) {
    if (!id) {  // 刚连上时说一次：这个内核会答
        std::lock_guard<std::mutex> lock(gFetchLock);
        if (!gFetchOn.exchange(true)) logf("虚拟机内核会送来 CPU 画的缓冲");
    }
    FetchPtr f;
    {
        std::lock_guard<std::mutex> lock(gFetchLock);
        auto it = gFetches.find(id);
        if (it == gFetches.end()) {
            if (id && gFetchMissed == kFetchMisses) gFetchRest = 0;  // 迟到的
        } else if (len && len <= it->second->want - it->second->got) {
            f = it->second;
        } else {  // 没有这一块（或者多送了，不会有）
            gFetchMissed = 0;
            it->second->state = Fetch::kNone;
            it->second->cv.notify_one();
            gFetches.erase(it);
        }
    }
    if (!f) {
        skip.resize(len);
        return !len || readAll(fd, skip.data(), len);
    }
    // 不拿锁读。got 只有这个线程改；等的那边要是先走了，内存还有这里这一份指着
    if (!readAll(fd, f->buf.get() + f->got, len)) return false;
    std::lock_guard<std::mutex> lock(gFetchLock);
    f->got += len;
    f->moved = nowNs();
    if (f->got == f->want && gFetches.erase(id)) {  // 等的人还在
        gFetchMissed = 0;
        f->state = Fetch::kDone;
        f->cv.notify_one();
    }
    f.reset();  // 在锁里放手，见 fetchGive
    return true;
}

// 虚拟机断开：在等的都别等了，之后的也不问
void fetchStop() {
    std::vector<FetchPtr> gone;
    std::lock_guard<std::mutex> lock(gFetchLock);
    gFetchOn = false;
    for (auto& [id, f] : gFetches) f->state = Fetch::kGone, f->cv.notify_one();
    gFetches.clear();
    gFetchMissed = 0;
    gone.swap(gFetchSpare);
}

// ---- 相机的画面除了写进虚拟机，这边也留一份 ----
// 相机的画面是这边写进去的，留着的这份正好给它，不用再从虚拟机里取回来（老内核也取不回来）。规矩：
//   一张只用一次；驱动问下一句话（它是一问一答、放开缓冲也要等回话，那时上一张要么用了，要么是 CPU 自己读的、不会来取）、
//   关掉相机、虚拟机断开、两秒没人要，都会丢掉。所以每个相机最多留一张。
//   缓冲要是驱动问这张之前就有的：同一个位置后来给了别的 App 的缓冲，绝不能显示出旧的相机画面。
struct CamKept {
    uint64_t at = 0;
    int cam = 0, w = 0, h = 0;
    bool rgba = false;
    uint32_t newest = 0;  // 驱动问这张时，最后一个 ColorBuffer 的编号
    std::vector<uint8_t> px;
};
using CamKeptPtr = std::shared_ptr<CamKept>;
constexpr uint64_t kCamBase = 1ull << 40;        // 内核 goldfish_pipe_kern.c 的 GF_AS_PHYS_BASE
constexpr uint64_t kCamIdleNs = 2000000000ull;
constexpr size_t kCamSpare = 2;
std::mutex gCamLock;  // 最里层的锁，只在换指针时拿一下，不拿着它复制
std::vector<CamKeptPtr> gCamKept, gCamSpare;     // 留着的；用完的内存（下一张接着用，不用每帧要 5 MB 再还）
uint64_t gCamTouch = 0;                          // 最近一次用到它们的时刻
bool gCamIdling = false;                         // 有线程在等它们闲下来
std::atomic<int> gCamCount{0};                   // gCamKept 有几张：没有相机时（几乎总是）不用拿锁
thread_local CamKeptPtr tCam;                    // 渲染线程正在用的（从 dmaGet 到 dmaDone）
thread_local uint64_t tCamAt;
struct CamStats {
    std::atomic<uint64_t> has{0}, none{0}, wrong{0}, frames{0}, bytes{0};
};
CamStats gCamStats;  // 这台虚拟机连上以后的

// 用完的收着，下一张接着用。有渲染线程还在读的不能收（那边用完时 dmaDone 会收）。拿着 gCamLock 调
bool camSpare(CamKeptPtr& k) {
    if (k.use_count() != 1 || gCamSpare.size() >= kCamSpare) return false;
    gCamSpare.push_back(std::move(k));
    return true;
}

// 相机关了、说了下一句话：它的那张不会再有人要。cam = 0 是全部
void camForget(int cam, bool memory) {
    std::vector<CamKeptPtr> gone;  // 在锁外面还内存
    std::lock_guard<std::mutex> lock(gCamLock);
    for (size_t i = gCamKept.size(); i--;) {
        if (cam && gCamKept[i]->cam != cam) continue;
        if (!camSpare(gCamKept[i])) gone.push_back(std::move(gCamKept[i]));
        gCamKept.erase(gCamKept.begin() + i);
    }
    if (memory) std::move(gCamSpare.begin(), gCamSpare.end(), std::back_inserter(gone)), gCamSpare.clear();
    gCamCount = (int)gCamKept.size();
}

// 相机开着才有的线程：两秒没有新的一张，把内存全还掉，自己也结束
void camIdle() {
    pthread_setname_np(pthread_self(), "vmgfx-cam");
    std::vector<CamKeptPtr> gone, spare;
    while (true) {
        usleep(500000);
        std::lock_guard<std::mutex> lock(gCamLock);
        if (nowNs() - gCamTouch < kCamIdleNs && gCamKept.size() + gCamSpare.size()) continue;
        gone.swap(gCamKept), spare.swap(gCamSpare);
        gCamCount = 0;
        gCamIdling = false;
        return;
    }
}

CamKeptPtr camTake() {
    std::lock_guard<std::mutex> lock(gCamLock);
    if (gCamSpare.empty()) return std::make_shared<CamKept>();
    CamKeptPtr k = std::move(gCamSpare.back());
    gCamSpare.pop_back();
    return k;
}

void camKeep(CamKeptPtr k) {
    std::vector<CamKeptPtr> gone;
    std::lock_guard<std::mutex> lock(gCamLock);
    for (size_t i = gCamKept.size(); i--;)  // 同一个位置的旧画面已经被盖掉了
        if (gCamKept[i]->at == k->at || gCamKept[i]->cam == k->cam) {
            gone.push_back(std::move(gCamKept[i]));
            gCamKept.erase(gCamKept.begin() + i);
        }
    gCamKept.push_back(std::move(k));
    gCamCount = (int)gCamKept.size();
    gCamTouch = nowNs();
    if (!gCamIdling) {
        try {
            std::thread(camIdle).detach();
            gCamIdling = true;
        } catch (...) {
        }
    }
}

// 下面三个由 rcUpdateColorBufferDMA 在渲染线程里按 get、fits、done 的顺序叫，中间不会提前返回。
// rcReadColorBufferDMA 只叫 get 和 done：get 不把画面拿走，它就偷不走别人的
void* dmaGet(uint64_t addr) {
    tCamAt = addr - kCamBase;
    tCam.reset();
    if (!gCamCount.load()) return nullptr;
    std::lock_guard<std::mutex> lock(gCamLock);
    for (auto& k : gCamKept)
        if (k->at == tCamAt) return (tCam = k)->px.data();
    return nullptr;
}

// 每 1000 次记一行：老内核上 CPU 画的缓冲都取不到，可能很多
bool camLogNow(std::atomic<uint64_t>& count, unsigned long long* n) { return (*n = ++count) % 1000 == 1; }

// 相机留着的那张能不能用。能不能都把它拿走：一张只用一次
bool camFits(uint32_t colorBuffer, int w, int h, const gfxstream::host::VmgfxUpload& need, bool* mine) {
    if (!tCam) return false;
    {
        std::lock_guard<std::mutex> lock(gCamLock);
        auto it = std::find(gCamKept.begin(), gCamKept.end(), tCam);
        if (it == gCamKept.end()) return false;
        gCamKept.erase(it);
        gCamCount = (int)gCamKept.size();
    }
    *mine = (int32_t)(colorBuffer - tCam->newest) <= 0;
    return *mine && w == tCam->w && h == tCam->h && need.bytes == tCam->px.size() && (tCam->rgba ? need.rgba : need.i420);
}

bool dmaFits(uint32_t colorBuffer, int w, int h, const gfxstream::host::VmgfxUpload& need, void** pixels, uint32_t size) {
    bool mine = false;
    if (camFits(colorBuffer, w, h, need, &mine)) return ++gCamStats.has;
    unsigned long long n;
    if (gFetchOn.load()) {
        // 客户机算的大小和上传要读的必须一样多：不一样就是排法对不上，取来也是花的
        if (!need.bytes || need.bytes != size) {
            if (camLogNow(gCamStats.wrong, &n))
                logf("CPU 写的缓冲大小不对：%dx%d 要 %zu 字节，客户机说 %u 字节（第 %llu 次）", w, h, need.bytes, size, n);
            return false;
        }
        if ((tFetch = fetchGet(tCamAt, size))) {
            *pixels = tFetch->buf.get();
            return ++gCamStats.has;
        }
    } else if (mine) {
        if (camLogNow(gCamStats.wrong, &n))
            logf("相机画面的大小不对：缓冲要 %dx%d %zu 字节，有 %dx%d %zu 字节（第 %llu 次）", w, h, need.bytes, tCam->w, tCam->h, tCam->px.size(), n);
        return false;
    }
    if (camLogNow(gCamStats.none, &n)) logf("CPU 写的缓冲没有内容可取：偏移 %llu（第 %llu 次）", (unsigned long long)tCamAt, n);
    return false;
}

void dmaDone(uint64_t) {
    if (tFetch) fetchGive(std::move(tFetch));
    if (!tCam) return;
    CamKeptPtr k = std::move(tCam);
    std::lock_guard<std::mutex> lock(gCamLock);
    if (k.use_count() > 1) k.reset();   // 在锁里放手：camSpare 看到只剩一份时，这边一定读完了
    else if (gCamIdling) camSpare(k);   // 没有线程等着还内存就不留
}

// qemud 服务：每条消息前面是 4 位十六进制长度（客户机和主机两个方向都是）
class QemudPipe : public Pipe {
  public:
    QemudPipe(Sink* out, std::string service) : Pipe(out), mService(std::move(service)), mCamera(mService.compare(0, 6, "camera") == 0) {
        // 传感器关着时（掩码 0）不惊动 App
        if (mService != "gps" && !mCamera && mService != "vmvib" && !((mService == "sensors" || mService == "vmsens") && gDevMask.load())) return;
        std::lock_guard<std::recursive_mutex> lock(gDevLock);
        gDevs[mDev = gDevNext++] = this;
        if (mService != "sensors") opened();
    }
    ~QemudPipe() override {
        if (!mDev) return;
        std::lock_guard<std::recursive_mutex> lock(gDevLock);
        gDevs.erase(mDev);
        if (mCamera) camForget(mDev, true);
        if (mTold) tell(VMGFX_DEV_CLOSE, mService);
    }
    // App 给的一条数据。gps 是一行行的 NMEA，不带长度
    bool push(const std::string& msg) {
        if (mOut->backlog() > kDevBacklog) return false;
        if (mService == "gps") return mOut->send(msg.data(), msg.size());
        reply(msg);
        return true;
    }
    void onData(const char* data, size_t len) override {
        if (mService == "gps") return;  // 定位服务不往这边说话
        mIn.append(data, len);
        if (mCamera) {  // 每句以 NUL 结尾，前面没有长度。每句都一定要答，也不能断开它：驱动读到「断开」会不停地重读，占满一个核
            for (size_t n; (n = mIn.find('\0')) != std::string::npos; mIn.erase(0, n + 1)) onMessage(mIn.substr(0, n));
            if (mIn.size() > 1024) mIn.clear();
            return;
        }
        while (mIn.size() >= 4) {
            size_t n = strtoul(mIn.substr(0, 4).c_str(), nullptr, 16);
            if (mIn.size() < 4 + n) break;
            std::string msg = mIn.substr(4, n);
            mIn.erase(0, 4 + n);
            onMessage(msg);
        }
    }
    bool camera() const { return mCamera; }
    int conn() const { return mConn; }
    uint32_t newest() const { return mNewest; }

  private:
    void tell(int what, const std::string& text) {
        auto fn = gDevFn.load();
        if (fn && mDev) fn(mDev, what, text.c_str());
    }
    void opened() {
        if (!std::exchange(mTold, true)) tell(VMGFX_DEV_OPEN, mService);
    }
    void reply(const std::string& msg) {
        char hdr[9];  // 相机的长度是 8 位，答的话以 NUL 结尾，也算在长度里
        snprintf(hdr, sizeof(hdr), mCamera ? "%08zx" : "%04zx", msg.size() + mCamera);
        std::string out = hdr + msg;
        if (mCamera) out += '\0';
        mOut->send(out.data(), out.size());
    }
    void onMessage(const std::string& msg) {
        if (mCamera) {
            camForget(mDev, msg.compare(0, 6, "frame ") != 0);
            mNewest = gfxstream::host::vmgfxNewestHandle();  // 它要的那块缓冲早就有了，见 CamKept
            if (gDevFn.load() && mDev) tell(VMGFX_DEV_MSG, msg);  // App 用 vmgfx_dev_send 答
            else reply("ko:off");
        } else if (mService == "sensors") {
            // 有哪些传感器（位掩码，十进制），驱动只在开机时问一次。0 = 一个都没有，驱动也能正常起来
            // App 一听说它连上就会送读数，所以等它开口、先答完再说：驱动把连上以后的第一句当成 list-sensors 的回答，不是数字就中止，
            // 过 5 秒才重来，系统服务一直等它（v177 的真机日志里一次开机中止了两回）
            const bool list = msg == "list-sensors";
            if (list) reply(std::to_string(gDevMask.load()));
            opened();
            if (!list && (msg.compare(0, 4, "set:") == 0 || msg.compare(0, 10, "set-delay:") == 0)) tell(VMGFX_DEV_MSG, msg);
            return;  // time:… 不用管，都不用回
        } else if (mService == "vmsens") {  // android/vinit/vmsens.c：哪个传感器真的有 App 在用
            tell(VMGFX_DEV_MSG, msg);
        } else if (mService == "vmvib") {  // android/vinit/vmvib.c：振一下
            tell(VMGFX_DEV_MSG, msg);
        } else if (mService == "boot-properties") {
            // qemu-props 开机时要主机给的属性（屏幕密度等），一条一条回，单独一个 '\0' 表示结束
            // qemu-props 把每条 "名字=值" 设成系统属性，单独一个 NUL 表示结束。
            // 需要的属性由 vinit 写进 vendor 的 build.prop（更早生效），这里不下发
            if (msg == "list") reply(std::string(1, '\0'));
        }
        // hw-control（亮度、电源）：只收不回
    }

    std::string mService;
    std::string mIn;
    const bool mCamera;  // 「camera」问有哪些，「camera:name=…」是打开的一个
    const int mConn = gConnGen;
    int mDev = 0;
    bool mTold = false;  // 跟 App 说过连上了
    std::atomic<uint32_t> mNewest{0};
};

// 还没收到服务名的 pipe：攒到 '\0' 为止，再换成具体的实现
// QemuMiscPipe：qemu-props 报告 heartbeat / bootcomplete。每条消息 = u32 长度 + 内容，回同样格式
class MiscPipe : public Pipe {
  public:
    using Pipe::Pipe;
    void onData(const char* data, size_t len) override {
        mIn.append(data, len);
        while (mIn.size() >= 4) {
            uint32_t n;
            memcpy(&n, mIn.data(), 4);
            if (mIn.size() < 4 + (size_t)n) break;
            std::string msg(mIn.data() + 4, strnlen(mIn.data() + 4, n));
            mIn.erase(0, 4 + n);
            if (msg != "heartbeat") logf("客户机：%s", msg.c_str());
            uint32_t one = 1;
            char reply[5];
            memcpy(reply, &one, 4);
            reply[4] = '\0';
            mOut->send(reply, sizeof(reply));
        }
    }

  private:
    std::string mIn;
};

bool isQemudService(const std::string& s) {
    return s == "sensors" || s == "boot-properties" || s == "hw-control" || s == "gps" ||
           // 指纹驱动连不上就马上再连，占满一个核；连着、什么都不说，它就每 250 毫秒醒一次
           s == "fingerprintlisten" || s == "vmsens" || s == "vmvib" || s == "camera" || s.compare(0, 7, "camera:") == 0;
}

std::unique_ptr<Pipe> createPipe(const std::string& name, Sink* out, const Guest& who = Guest()) {
    if (name == "pipe:opengles") return std::make_unique<OpenglesPipe>(out);
    if (name == "pipe:GLProcessPipe") return std::make_unique<ProcessPipe>(out, who);
    if (name == "pipe:refcount") return std::make_unique<RefcountPipe>(out);
    if (name == "pipe:QemuMiscPipe") return std::make_unique<MiscPipe>(out);
    if (name == "pipe:gfpipe-test") return std::make_unique<EchoPipe>(out);
    const std::string qemud = "pipe:qemud:";
    if (name.compare(0, qemud.size(), qemud) == 0 && isQemudService(name.substr(qemud.size())))
        return std::make_unique<QemudPipe>(out, name.substr(qemud.size()));
    return nullptr;
}

// 还没收到服务名的 pipe：攒到 '\0' 为止，再换成具体的实现
class PendingPipe {
  public:
    PendingPipe(Conn* conn, uint32_t id) : sink(conn, id) {}
    PipeSink sink;
    std::string name;
    Guest who;  // 哪个进程打开的
    std::unique_ptr<Pipe> impl;
    bool refused = false;
};

// ---- vsock ----
#pragma pack(push, 1)
struct VsockHdr {
    uint64_t srcCid, dstCid;
    uint32_t srcPort, dstPort, len;
    uint16_t type, op;
    uint32_t flags, bufAlloc, fwdCnt;
};
#pragma pack(pop)
static_assert(sizeof(VsockHdr) == 44, "virtio_vsock_hdr");
enum : uint16_t { kOpRequest = 1, kOpResponse = 2, kOpRst = 3, kOpShutdown = 4, kOpRw = 5,
                  kOpCreditUpdate = 6, kOpCreditRequest = 7 };
constexpr uint16_t kVsockStream = 1;
constexpr uint64_t kHostCid = 2;
constexpr uint32_t kQemudVsockPort = 5000;
constexpr uint32_t kModemVsockPort = 5001;  // 虚拟基带（vinit 给 rild 的 -m5001）
constexpr uint32_t kVsockBufAlloc = 256 * 1024;  // 主机这边的接收额度（数据收到就交给服务，不会真的攒）
constexpr uint32_t kVsockChunk = 32 * 1024;

class Vsock;

// 客户机连过来的一条 vsock 连接
class VsockStream : public Sink {
  public:
    VsockStream(Vsock* v, uint64_t guestCid, uint32_t guestPort, uint32_t hostPort)
        : mV(v), guestCid(guestCid), guestPort(guestPort), hostPort(hostPort) {}
    bool send(const void* data, size_t len) override;
    size_t backlog() override { return pending.size(); }  // 拿着 gDevLock 时问
    void flush();  // 在额度内把攒着的数据发出去

    Vsock* mV;
    uint64_t guestCid;
    uint32_t guestPort, hostPort;
    uint32_t peerBufAlloc = 0, peerFwdCnt = 0;  // 客户机报告的接收额度
    uint32_t txCnt = 0;                         // 发给客户机的字节数
    uint32_t fwdCnt = 0, reportedFwdCnt = 0;    // 从客户机收下的字节数
    std::string pending;                        // 额度不够时攒着
    std::string name;
    std::unique_ptr<Pipe> impl;
};

// 虚拟基带：rild 连过来的那一条。日志里只有次数，没有号码和命令
class ModemPipe : public Pipe {
  public:
    ModemPipe(Sink* out, const std::string& imei, unsigned nth) : Pipe(out), mAt(imei), mOn(!imei.empty()), mNth(nth) {
        if (loud()) mOn ? logf("基带：接上（第 %u 次）", mNth) : logf("基带：没有打开，接上不答");
    }
    void onData(const char* data, size_t len) override {
        if (mOut->backlog() > kModemBacklog) return;  // 只发不收的不是 rild，别替它攒着
        const std::string s = mAt.feed(data, len);
        if (!s.empty()) mOut->send(s.data(), s.size());
    }
    void onGuestClose() override {
        if (mOn && loud()) logf("基带：断开（答了 %u 条，不认识 %u 条）", mAt.answered, mAt.unknown);
    }

  private:
    static constexpr size_t kModemBacklog = 64 * 1024;
    bool loud() const { return mNth <= 1 || (mOn && (mNth <= 3 || (mNth & (mNth - 1)) == 0)); }  // 一直重连时越记越少
    ModemAt mAt;
    const bool mOn;
    const unsigned mNth;
};

class Vsock {
  public:
    explicit Vsock(Conn* conn) : mConn(conn) {
        std::lock_guard<std::recursive_mutex> lock(mLock);
        mImei = gModemImei;
    }
    ~Vsock() { closeAll(); }

    void onPacket(const char* p, size_t n) {
        if (n < sizeof(VsockHdr)) return;
        VsockHdr h;
        memcpy(&h, p, sizeof(h));
        if (h.len != n - sizeof(h) || h.type != kVsockStream) return;
        const char* data = p + sizeof(h);
        std::lock_guard<std::recursive_mutex> lock(mLock);
        uint64_t key = ((uint64_t)h.srcPort << 32) | h.dstPort;
        auto it = mStreams.find(key);
        VsockStream* st = it == mStreams.end() ? nullptr : it->second.get();
        if (h.op == kOpRequest) {
            if (st || (h.dstPort != kQemudVsockPort && h.dstPort != kModemVsockPort)) {
                ctrl(h.srcCid, h.srcPort, h.dstPort, kOpRst, 0, 0);
                return;
            }
            auto ns = std::make_unique<VsockStream>(this, h.srcCid, h.srcPort, h.dstPort);
            st = ns.get();
            mStreams[key] = std::move(ns);
            // 没打开虚拟基带时也接上、不答：回 RST 的话，虚拟机里的 rild 会马上重连，一直转
            if (h.dstPort == kModemVsockPort) st->impl = std::make_unique<ModemPipe>(st, mImei, ++mModems);
            credit(st, h);
            packet(st, kOpResponse, 0, nullptr, 0);
            return;
        }
        if (!st) {
            if (h.op != kOpRst) ctrl(h.srcCid, h.srcPort, h.dstPort, kOpRst, 0, 0);
            return;
        }
        credit(st, h);
        switch (h.op) {
            case kOpRw:
                st->fwdCnt += h.len;
                deliver(st, key, data, h.len);
                if (mStreams.count(key) && st->fwdCnt - st->reportedFwdCnt >= kVsockBufAlloc / 4)
                    packet(st, kOpCreditUpdate, 0, nullptr, 0);
                break;
            case kOpCreditRequest:
                packet(st, kOpCreditUpdate, 0, nullptr, 0);
                break;
            case kOpShutdown:  // 客户机 close()：回 RST 结束连接
                packet(st, kOpRst, 0, nullptr, 0);
                drop(key);
                break;
            case kOpRst:
                drop(key);
                break;
            default:
                break;
        }
    }

    void closeAll() {
        std::lock_guard<std::recursive_mutex> lock(mLock);
        for (auto& [k, st] : mStreams)
            if (st->impl) st->impl->onGuestClose();
        mStreams.clear();
    }

    // 发一个包给客户机（带上主机这边的接收额度）
    bool packet(VsockStream* st, uint16_t op, uint32_t flags, const void* data, uint32_t len) {
        st->reportedFwdCnt = st->fwdCnt;
        return raw(st->guestCid, st->guestPort, st->hostPort, op, flags, st->fwdCnt, data, len);
    }
    std::recursive_mutex& mLock = gDevLock;

  private:
    bool raw(uint64_t guestCid, uint32_t guestPort, uint32_t hostPort, uint16_t op, uint32_t flags,
             uint32_t fwdCnt, const void* data, uint32_t len) {
        std::string buf(sizeof(VsockHdr) + len, '\0');
        VsockHdr h{kHostCid, guestCid, hostPort, guestPort, len, kVsockStream, op, flags,
                   kVsockBufAlloc, fwdCnt};
        memcpy(&buf[0], &h, sizeof(h));
        if (len) memcpy(&buf[sizeof(h)], data, len);
        return mConn->send(0, kVsock, buf.data(), buf.size());
    }
    void ctrl(uint64_t guestCid, uint32_t guestPort, uint32_t hostPort, uint16_t op, uint32_t flags,
              uint32_t fwdCnt) {
        raw(guestCid, guestPort, hostPort, op, flags, fwdCnt, nullptr, 0);
    }
    void credit(VsockStream* st, const VsockHdr& h) {
        st->peerBufAlloc = h.bufAlloc;
        st->peerFwdCnt = h.fwdCnt;
        st->flush();
    }
    void deliver(VsockStream* st, uint64_t key, const char* data, size_t n) {
        if (!st->impl) {
            const char* nul = static_cast<const char*>(memchr(data, 0, n));
            size_t take = nul ? (size_t)(nul - data) : n;
            st->name.append(data, take);
            if (!nul) return;
            data += take + 1;
            n -= take + 1;
            st->impl = createPipe(st->name, st);
            if (!st->impl) {
                logf("没有这个服务（vsock）：%s", st->name.c_str());
                packet(st, kOpRst, 0, nullptr, 0);
                drop(key);
                return;
            }
        }
        if (n) st->impl->onData(data, n);
    }
    void drop(uint64_t key) {
        auto it = mStreams.find(key);
        if (it == mStreams.end()) return;
        if (it->second->impl) it->second->impl->onGuestClose();
        mStreams.erase(it);
    }

    Conn* mConn;
    std::string mImei;  // 这台虚拟机的；空 = 没有虚拟基带
    unsigned mModems = 0;
    std::map<uint64_t, std::unique_ptr<VsockStream>> mStreams;
};

bool VsockStream::send(const void* data, size_t len) {
    std::lock_guard<std::recursive_mutex> lock(mV->mLock);
    pending.append(static_cast<const char*>(data), len);
    flush();
    return true;
}

void VsockStream::flush() {
    while (!pending.empty()) {
        uint32_t used = txCnt - peerFwdCnt;
        uint32_t credit = peerBufAlloc > used ? peerBufAlloc - used : 0;
        if (!credit) return;  // 等客户机的 CREDIT_UPDATE
        uint32_t n = (uint32_t)std::min<size_t>({pending.size(), (size_t)credit, (size_t)kVsockChunk});
        if (!mV->packet(this, kOpRw, 0, pending.data(), n)) return;
        txCnt += n;
        pending.erase(0, n);
    }
}

// 视频硬件解码（mediadec.h）：虚拟机里的解码组件经内核送来码流。第一次用到才建，以后一直在
vmmedia::Service& media() {
    static vmmedia::Service& s = *[] {
        vmmedia::Hooks h;
        h.open = vmmedia::openPhone;
        h.canvas = vmmedia::openCanvas;
        h.find = [](uint32_t id, std::shared_ptr<vmmedia::Target>* out) {
            std::shared_ptr<gfxstream::host::gl::AhbStorage> a;
            if (const int e = gfxstream::host::vmgfxFindAhb(id, &a)) return e;
            if (a->bpp() != 4 || a->fourcc() != gfxstream::host::gl::AhbStorage::fourccOf(gfxstream::host::gl::AhbStorage::kRgba8888) || a->width() > 8192 || a->height() > 8192) return -EINVAL;
            *out = std::make_shared<vmmedia::AhbTarget>(std::move(a));
            return 0;
        };
        h.newest = gfxstream::host::vmgfxNewestHandle;
        h.layout = gfxstream::host::vmgfxYuvSize;
        h.upload = [](uint32_t id, int w, int hh, uint8_t* p, size_t) { return gfxstream::host::vmgfxPutYuv(id, w, hh, p); };
        h.send = [](uint64_t gen, uint32_t id, uint32_t type, const void* p, uint32_t n) {
            std::lock_guard<std::mutex> lock(gConnLock);
            return gConn && (uint64_t)gConnGen == gen && gConn->send(id, type, p, n);
        };
        h.log = [](const char* line) { logf("%s", line); };
        return new vmmedia::Service(std::move(h));
    }();
    return s;
}

void serve(int fd) {
    pthread_setname_np(pthread_self(), "vmgfx-serve");
    gThreadDumpArmed.store(true);
    Conn conn(fd);
    {
        std::lock_guard<std::mutex> lock(gConnLock);
        gConn = &conn;
        gConnGen++;
    }
    media().connected(gConnGen);  // 先说会解什么：内核要听到才让虚拟机的解码组件用
    applyModes();
    {
        std::lock_guard<std::mutex> lock(gPaceLock);
        pace().restart();
        gSlot.restart();
        gFinger = false;
        gVsyncTold = gVsyncTurns = 0;
    }
    gSlides.reset();
    gfxstream::host::gl::postAsync().restart();
    gfxstream::host::gl::guestFences().clear();
    logPostAsync();
    g->renderer->setVsyncHz(60);  // 虚拟机开机总是从 0 号模式（60 Hz）开始
    std::map<uint32_t, PendingPipe> pipes;
    Vsock vsock(&conn);
    std::vector<char> buf;
    camForget(0, true);
    for (auto* n : {&gCamStats.has, &gCamStats.none, &gCamStats.wrong, &gCamStats.frames, &gCamStats.bytes}) *n = 0;
    for (auto* n : {&gFetchStats.n, &gFetchStats.bytes, &gFetchStats.ns, &gFetchStats.max, &gFetchStats.late}) *n = 0;
    vmshader::restart();
    gConnectMs.store(monoMs());
    {
        std::lock_guard<std::mutex> lock(gGuestsLock);
        gGuests.clear();
    }
    // 后面几个数是上一台留下的：同一个进程里一台比一台多就是漏了
    logf("虚拟机已连接（serve 线程 tid %ld）；这时有图形上下文 %d 个，线程 %d，文件 %d，映射 %d", (long)syscall(SYS_gettid),
         gfxstream::host::ctxguard::gLive.load(), entriesIn("/proc/self/task"), entriesIn("/proc/self/fd"), mapsNow());
    while (true) {
        uint32_t hdr[3];
        if (!readAll(fd, hdr, sizeof(hdr))) break;
        uint32_t id = hdr[0], type = hdr[1], len = hdr[2];
        if (len > kMaxPayload) {
            logf("消息太长（%u），断开", len);
            break;
        }
        if (type == kFetch) {  // 直接读进要它的那块内存，不经过 buf
            if (!fetchData(fd, id, len, buf)) break;
            continue;
        }
        buf.resize(len);
        if (len && !readAll(fd, buf.data(), len)) break;

        if (type == kSyncWait) {
            if (len != sizeof(SyncWait)) continue;
            gStats.syncWaits++;
            SyncWait w;
            memcpy(&w, buf.data(), sizeof(w));
            fenceWaitStarted(w.timeline);
            auto fn = g->triggerWait.load();
            if (fn)
                fn(w.glsync, w.thread, w.timeline);
            else
                syncTimelineInc(w.timeline, 1);  // 渲染器还没就绪：直接放行，别让客户机卡住
        } else if (type == kVsock) {
            vsock.onPacket(buf.data(), len);
        } else if (type == kMedia) {
            media().message(gConnGen, id, (const uint8_t*)buf.data(), len);
        } else if (type == kOpen) {
            pipes.erase(id);
            pipes.emplace(std::piecewise_construct, std::forward_as_tuple(id),
                          std::forward_as_tuple(&conn, id))
                .first->second.who = guestFrom(buf);
        } else if (type == kClose) {
            auto it = pipes.find(id);
            if (it != pipes.end()) {
                if (it->second.impl) it->second.impl->onGuestClose();
                pipes.erase(it);
            }
        } else if (type == kData) {
            auto it = pipes.find(id);
            if (it == pipes.end()) continue;
            PendingPipe& p = it->second;
            if (p.refused) continue;
            const char* data = buf.data();
            size_t n = len;
            if (!p.impl) {
                const char* nul = static_cast<const char*>(memchr(data, 0, n));
                size_t take = nul ? (size_t)(nul - data) : n;
                p.name.append(data, take);
                if (!nul) continue;
                data += take + 1;
                n -= take + 1;
                p.impl = createPipe(p.name, &p.sink, p.who);
                if (!p.impl) {
                    logf("没有这个服务：%s", p.name.c_str());
                    p.refused = true;
                    conn.send(id, kClose, nullptr, 0);
                    continue;
                }
            }
            if (n) p.impl->onData(data, n);
        }
    }
    {
        std::lock_guard<std::mutex> lock(gConnLock);
        gConn = nullptr;
    }
    fetchStop();  // 关 pipe 以前：在等的渲染线程要先醒
    media().disconnected();
    logf("虚拟机断开，清理 %zu 个 pipe", pipes.size());
    vsock.closeAll();
    for (auto& [id, p] : pipes)
        if (p.impl) p.impl->onGuestClose();
    pipes.clear();
    logf("图形上下文最多时有 %d 个", gfxstream::host::ctxguard::gPeak.load());
    if (const std::string s = vmshader::text(); !s.empty()) logf("%s", s.substr(0, s.find('\n')).c_str());  // 头一分钟的写过了
    camForget(0, true);  // 相机的连接断开时已经各自丢掉了，这里是保险
}

bool initRenderer(int width, int height) {
    if (g) return true;
    g = new Global();
    gfxstream::host::FeatureSet features;
    // 主机端用 EGL/GLES（手机没有桌面 OpenGL），不开窗口；客户机只用 GLES，不用 Vulkan
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, EglOnEgl, true);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, Surfaceless, true);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, GlesDynamicVersion, true);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, HostComposition, true);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, NoDelayCloseColorBuffer, true);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, GlPipeChecksum, false);
    // 颜色缓冲的生命周期跟客户机里 refcount pipe 的文件走（所有进程都关了才释放）。
    // 关掉的话 gfxstream 按「哪个进程 open/close」计数，分配器进程一 close 别的进程还在用的缓冲就没了
    // （手机上 surfaceflinger 刷屏 bad color buffer handle）。官方模拟器 API 26 以上都开着。
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, RefCountPipe, true);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, Vulkan, false);
    // 客户机的 CPU 锁 YUV 缓冲时（解码器、照相）先读一遍旧内容。不报 ANDROID_EMU_YUV_Cache，gralloc 走另一条路：
    // 按宽×高×3 分配、按 RGBA（×4）来读，写坏自己的堆。报了就由这边给三个平面，大小正好。官方模拟器也开着
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, YuvCache, true);
    // App 的「异步」开关经这个环境变量传进来（v44）：
    //   GlAsyncSwap：客户机 eglSwapBuffers 用 GPU 栅栏（goldfish_sync）代替 eglWaitClient，
    //     不用每帧等主机 GPU 画完才把缓冲交给合成服务；
    //   AsyncComposeSupport：合成器（hwc3）用 rcComposeAsync，surfaceflinger 送显不用等主机合成并贴到手机窗口。
    //   SyncBufferData:disabled（v46，vmgfx 自己的）：glBufferData 不再走要回话的 glBufferDataSyncAEMU。
    const char* extra = getenv("VMGFX_FEATURES");
    logf("渲染器附加特性：%s", extra && *extra ? extra : "无（同步交换、同步合成）");
    if (extra && *extra) {
        std::string s(extra);
        size_t start = 0;
        while (start <= s.size()) {
            size_t end = s.find_first_of(",;", start);
            std::string f = s.substr(start, end == std::string::npos ? std::string::npos : end - start);
            // SyncBufferData:disabled 不是 gfxstream 的特性名，是 vmgfx 自己的开关（v46）：
            // 主机不报 ANDROID_EMU_sync_buffer_data，客户机 glBufferData 就不再每次等回话。
            if (f == "SyncBufferData:disabled") setenv("VMGFX_NO_SYNC_BUFFER_DATA", "1", 1);
            else if (!f.empty()) features.processFeatureString(f, "VMGFX_FEATURES");
            if (end == std::string::npos) break;
            start = end + 1;
        }
    }
    // 每种刷新率一个显示模式。vendor 的 hwc3 要有这个特性才会来问有几种；只有一种时和不开没区别
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, HwcMultiConfigs, true);
    {
        std::lock_guard<std::mutex> lock(gModeLock);
        if (gModeW) width = gModeW, height = gModeH;
    }
    // AHB 做底的 ColorBuffer 只有 GL 一侧，gfxstream 自己的 Vulkan 直通会给同一个编号另配内存
    if (features.AhbColorBuffer.enabled() && features.Vulkan.enabled()) {
        logf("AhbColorBuffer 不能和 Vulkan 特性一起开，已关掉 AhbColorBuffer");
        GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, AhbColorBuffer, false);
    }
#if defined(VMGFX_WINDOW) && !defined(__ANDROID__)
    setenv("ANDROID_EMU_HEADLESS", "0", 0);
#else
    setenv("ANDROID_EMU_HEADLESS", "1", 0);
#endif
    setenv("ANDROID_EGL_ON_EGL", "1", 0);

    g->lib = gfxstream::initLibrary();
    g->lib->setLogger(gfxLog);
    g->lib->setRenderer(SELECTED_RENDERER_HOST);
    g->lib->setGuestAndroidApiLevel(34);
    g->lib->setSyncDevice(syncCreateTimeline, syncCreateFence, syncTimelineInc, syncDestroyTimeline,
                          syncRegisterTriggerWait, syncDeviceExists);
    g->lib->setDmaOps({dmaGet, dmaDone});
    g->lib->setGrallocImplementation(GOLDFISH_GRALLOC);  // 不说的话 YV12 的步长按 32 对齐，客户机是 16
    gfxstream::host::g_vmgfx_dma_fits = dmaFits;
    gfxstream::host::g_vmgfx_posted = [](bool late) {
        gTap.posted(nowNs());
        framePosted(late);
    };
    gfxstream::host::g_vmgfx_drawn = frameDrawn;
    gfxstream::host::g_vmgfx_frames = &kSlideHooks;
    if (const char* v = getenv("VMGFX_PRESENT_AT"); !v || strcmp(v, "0")) gfxstream::host::g_vmgfx_when = &kSlotHooks;
    gfxstream::host::ctxguard::gReport = ctxEvent;
    gfxstream::host::ctxguard::gNeed = ctxNeed;
    if (!gfxstream::host::ctxguard::on()) logf("图形上下文的失败不重试、不上报（VMGFX_CTX_GUARD=0）");
    else if (!gfxstream::host::ctxguard::save()) logf("图形上下文用完了不等、不收（VMGFX_CTX_SAVE=0）");
#ifdef VMGFX_WINDOW
    const bool useSubWindow = true;  // 画到 App 的 SurfaceView 上
#else
    const bool useSubWindow = false;  // 云端测试（Mesa 无窗口）
#endif
    g->fbWidth = width;
    g->fbHeight = height;
    g->renderer = g->lib->initRenderer(width, height, features, useSubWindow);
    if (!g->renderer) {
        logf("渲染器初始化失败");
        delete g;
        g = nullptr;
        return false;
    }
    g->onLastColorBufferRef = g->lib->getOnLastColorBufferRef();
    vmshader::gName = [](uint64_t puid) {
        std::lock_guard<std::mutex> lock(gGuestsLock);
        auto g = gGuests.find(puid);
        return g != gGuests.end() && g->second.pid ? std::string(g->second.name) : std::string();
    };
    vmshader::install(features.GlProgramBinaryLinkStatus.enabled(), [](const std::string& s) { logf("%s", s.c_str()); });
    gAhbFeature = features.AhbColorBuffer.enabled() ? 1 : 0;
    auto hw = g->renderer->getHardwareStrings();
    logf("渲染器就绪 %dx%d：%s / %s / %s", width, height, hw.vendor.c_str(), hw.renderer.c_str(),
         hw.version.c_str());
    // 高通的：主力机（Adreno 830）6 次都停在 32 个。内核驱动给每个进程 200 个（kgsl.h 的 KGSL_MAX_CONTEXTS_PER_PROC），
    // 所以多半是手机里 GL 库自己的数，没有公开的说明。猜错了没关系：多建出一个就不算数了，在那以前只是早一点收后台的
    if (hw.renderer.find("Adreno") != std::string::npos) gfxstream::host::ctxguard::gGuess = 32;
    {
        std::lock_guard<std::mutex> lock(gWinLock);
        if (gWin) applyWindowLocked();
    }
    return true;
}

int listenOn(const char* addr) {
    int fd;
    if (strncmp(addr, "tcp:", 4) == 0) {
        fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        int one = 1;
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        sockaddr_in sin{};
        sin.sin_family = AF_INET;
        sin.sin_port = htons(atoi(addr + 4));
        sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (bind(fd, (sockaddr*)&sin, sizeof(sin)) < 0) return -errno;
    } else {
        fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        sockaddr_un sun{};
        sun.sun_family = AF_UNIX;
        size_t n = strlen(addr);
        if (n == 0 || n >= sizeof(sun.sun_path)) return -EINVAL;
        memcpy(sun.sun_path, addr, n);
        if (addr[0] == '@') sun.sun_path[0] = '\0';
        else unlink(addr);
        if (bind(fd, (sockaddr*)&sun, offsetof(sockaddr_un, sun_path) + n) < 0) return -errno;
    }
    if (listen(fd, 4) < 0) return -errno;
    return fd;
}

std::atomic<int> gListenFd{-1};

}  // namespace

// 给 vmbuf_ahb.cpp 用
void vmgfxLogLine(const char* msg) { logf("%s", msg); }
int vmgfxAhbFeature() { return gAhbFeature.load(); }

extern "C" int vmgfx_run(const char* addr, int width, int height) {
    signal(SIGPIPE, SIG_IGN);
    int lfd = listenOn(addr);
    if (lfd < 0) {
        logf("监听 %s 失败：%s", addr, strerror(-lfd));
        return lfd;
    }
    gListenFd = lfd;
    logf("在 %s 等虚拟机连接", addr);
    // 这个线程之后建的线程（渲染器初始化、每条 pipe 的读线程、gfxstream 的 PostWorker 和
    // 各客户机 GL 线程）都继承它的 nice。调到 -8（和安卓系统的显示合成线程同级），
    // 手机忙的时候渲染器少排队，客户机等 GL 回包的时间就短
    if (setpriority(PRIO_PROCESS, 0, -8) == 0)
        logf("渲染线程优先级：nice %d", getpriority(PRIO_PROCESS, 0));
    else
        logf("渲染线程优先级调不了：%s", strerror(errno));
    // 渲染器在第一次有虚拟机连上时才初始化（初始化要几百毫秒，用不上就不做）
    while (true) {
        int fd = accept4(lfd, nullptr, nullptr, SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        if (!initRenderer(width, height)) {
            close(fd);
            continue;
        }
        serve(fd);
        close(fd);
    }
    return 0;
}

extern "C" int vmgfx_input(const void* events, int count) {
    if (count <= 0 || count > 512) return -1;
    struct Event {
        uint16_t type, code;
        int32_t value;
    } ev[512];
    memcpy(ev, events, (size_t)count * 8);
    std::lock_guard<std::mutex> lock(gConnLock);
    if (!gConn) return -1;  // 虚拟机还没连上
    // 时刻换成「多久以前」要在送出去的前一刻做：前面等锁、排队的时间也算进去
    const int64_t ns = (int64_t)nowNs();
    gTouchAt = ns;
    const uint32_t now = (uint32_t)(ns / 1000);
    int64_t at = ns;
    for (int i = 0; i < count; i++) {
        if (ev[i].type != kInputAge) {
            if (ev[i].type == 1 && ev[i].code != 0x14a) gKeyAt = ns;  // 0x14a 是 BTN_TOUCH
            else if (ev[i].type == 1 && gFinger.exchange(ev[i].value != 0) && !ev[i].value) gUpAt = ns;
            gSlides.input(at, ev[i].type, ev[i].code, ev[i].value);
            continue;
        }
        const int32_t age = (int32_t)(now - (uint32_t)ev[i].value);
        ev[i].value = age < 0 || age > 100000 ? 0 : age;  // 说不通的当刚发生（内核也这样）
        at = ns - ev[i].value * 1000ll;
    }
    return gConn->send(0, kInput, ev, (size_t)count * 8) ? 0 : -1;
}

extern "C" int vmgfx_vsync(long long deadline, long long period, long long lead) {
    VsyncMsg m{};
    long long phase, margin, was, from, target, bias;
    bool say, known;
    int turns = 0;  // 不是 0：手机换了刷新率，是第几次
    {
        std::lock_guard<std::mutex> lock(gPaceLock);
        was = pace().period(), from = pace().phase();
        const bool ahead = gSlotUsed && lead > 0 && !gSlot.broken() && !pace().fixed();
        pace().ahead(ahead);
        // 一秒里没几帧的不算，照原来的
        if (const int more = gLayered.exchange(0); abs(more) >= 10) pace().early(more > 0);
        m.when = pace().tick(deadline, period);
        gSlot.grid((int64_t)nowNs(), deadline, period, lead, pace().bias(), pace().target(), m.when && ahead && pace().settled());
        phase = pace().phase();
        known = pace().turned() == vmgfx::VsyncPace::kKnown;
        if (m.when && was && pace().turned() != vmgfx::VsyncPace::kSame && gVsyncTurns < kVsyncTurns) turns = ++gVsyncTurns;
        margin = pace().margin(), target = pace().target(), bias = pace().bias();
        say = m.when && margin >= 0 && (gVsyncTold++ < 8 || gVsyncTold % 60 == 0);
    }
    if (!m.when) return -1;
    m.period = (uint32_t)period;
    {
        std::lock_guard<std::mutex> lock(gConnLock);
        if (!gConn || !gConn->send(0, kVsync, &m, sizeof(m))) return -1;
    }
    gSlides.pace((int64_t)nowNs(), phase, margin, target, bias);
    if (turns)
        logf("手机的刷新周期换了：%.2f → %.2f ms，相位 %+.1f → %+.1f ms（%s）%s", was / 1e6, period / 1e6, from / 1e6, phase / 1e6,
             known ? "接着用上次量好的" : "从头量", turns == kVsyncTurns ? "；换得太勤，以后不再写" : "");
    if (say)
        logf("跟着手机的 vsync：周期 %.2f ms，相位 %+.1f ms，最慢一成的帧离期限 %.1f ms", period / 1e6, phase / 1e6, margin / 1e6);
    return 0;
}

// 送一次触摸并量到它引起的那一帧交给手机：等到了返回纳秒，画面没静下来返回 -1，没连上 -2，timeoutMs 内没有新画面 -3
extern "C" long long vmgfx_input_probe(const void* events, int count, int quietMs, int timeoutMs) {
    if (!gTap.arm(nowNs(), quietMs * 1000000ull)) return -1;
    if (vmgfx_input(events, count) != 0) {
        gTap.cancel();
        return -2;
    }
    for (int i = 0; i < timeoutMs; i++) {
        if (uint64_t r = gTap.take()) return (long long)r;
        usleep(1000);  // 结果是交出去那一刻记的，这里多睡不影响准头
    }
    if (gTap.cancel()) return -3;
    for (;;)
        if (uint64_t r = gTap.take()) return (long long)r;
}

extern "C" void vmgfx_set_window(void* window, int width, int height) {
#ifdef VMGFX_WINDOW
    std::lock_guard<std::mutex> lock(gWinLock);
    if (window == gWin && width == gWinW && height == gWinH) return;
    if (window) windowRef(window, true);
    void* old = gWin;
    gWin = window;
    gWinW = width;
    gWinH = height;
    applyWindowLocked();  // 先让渲染器放开旧窗口，再释放它
    if (old) windowRef(old, false);
#else
    (void)window, (void)width, (void)height;
#endif
}

extern "C" int vmgfx_ctx_wait(int timeoutMs, char* out, int size) {
    namespace cg = gfxstream::host::ctxguard;
    int want = 0;
    {
        std::unique_lock<std::mutex> lock(gCtxLock);
        if (timeoutMs != 0) gCtxListen = timeoutMs > 0 && cg::save();
        if (!gCtxListen) gCtxWant = 0, gCtxSoftAt = -1;
        want = gCtxWant;  // 0：只看一眼，留给等着的那条线程
        if (timeoutMs > 0) {
            gCtxCv.wait_for(lock, std::chrono::milliseconds(timeoutMs), [] { return gCtxWant != 0; });
            want = gCtxWant, gCtxWant = 0;
        }
    }
    int own[cg::kUses];
    std::map<uint64_t, int> by;
    {
        auto& l = cg::ledger();
        std::lock_guard<std::mutex> lock(l.lock);
        std::copy(std::begin(l.own), std::end(l.own), own);
        by = l.byPuid;
    }
    std::string s = "save " + std::to_string(cg::save()) + " live " + std::to_string(cg::gLive) + " peak " + std::to_string(cg::gPeak) + " cap " +
                    std::to_string(cg::gCap) + " guess " + std::to_string(cg::gGuess) + " hits " + std::to_string(cg::gHits) + " saved " +
                    std::to_string(cg::gSaved) + " lost " + std::to_string(cg::gLost) + "\nown";
    for (int i = 1; i < cg::kUses; i++) s += std::string(" ") + kOwnNames[i] + " " + std::to_string(own[i]);
    s += "\n";
    std::lock_guard<std::mutex> lock(gGuestsLock);
    for (auto& [puid, n] : by) {
        auto g = gGuests.find(puid);
        const Guest who = g != gGuests.end() ? g->second : Guest();
        s += "p " + std::to_string(puid) + " " + std::to_string(n) + " " + std::to_string(who.pid) + " " + (who.name[0] ? who.name : "-") + "\n";
    }
    if (size > 0) {
        if (s.size() >= (size_t)size) s.resize(s.rfind('\n', size - 2) + 1);  // 放不下：只要整行
        memcpy(out, s.c_str(), s.size() + 1);
    }
    return want;
}

extern "C" int vmgfx_paint_window(void) {
#ifdef VMGFX_WINDOW
    std::lock_guard<std::mutex> lock(gWinLock);
    if (!g || !g->renderer || !gWin || !gfxstream::host::vmgfxAlsoWindowOnce()) return 0;
    g->renderer->repaintOpenGLDisplay();
    return 1;
#else
    return 0;
#endif
}

extern "C" long long vmgfx_set_record_window(void* window, int width, int height) {
#ifdef __ANDROID__
    static ANativeWindow* rec = nullptr;  // 正在录的窗口（已 acquire），归 gWinLock 管
    std::lock_guard<std::mutex> lock(gWinLock);
    if (!g || !g->renderer) return window ? -1 : 0;
    if (rec) {
        // 停之前把最后一帧再画一遍：画面一直没动时客户机不出帧，不补这一帧，录像会停在最后一次变化的时刻
        g->renderer->repaintOpenGLDisplay();
        gfxstream::host::vmgfxSetRecordWindow(nullptr, 0, 0);
        ANativeWindow_release(rec);
        rec = nullptr;
        logf("录屏窗口已断开");
    }
    if (!window) return 0;
    auto* win = static_cast<ANativeWindow*>(window);
    // 编码器可能把尺寸改小了（各家的上限不一样），按它真实的缓冲尺寸画，不然画面会被裁掉一块
    int w = ANativeWindow_getWidth(win), h = ANativeWindow_getHeight(win);
    if (w <= 1 || h <= 1) {
        w = width;
        h = height;
        ANativeWindow_setBuffersGeometry(win, w, h, 0);
    }
    ANativeWindow_acquire(win);
    bool ok = gfxstream::host::vmgfxSetRecordWindow(win, w, h);
    logf("录屏窗口 %dx%d（要的是 %dx%d）：%s", w, h, width, height, ok ? "已接上" : "失败");
    if (!ok) {
        ANativeWindow_release(win);
        return -2;
    }
    rec = win;
    g->renderer->repaintOpenGLDisplay();  // 画面静止时也马上有第一帧
    return ((long long)w << 32) | (unsigned)h;
#else
    (void)window, (void)width, (void)height;
    return window ? -2 : 0;
#endif
}

extern "C" int vmgfx_set_display_modes(int width, int height, const int* fps, int count, int now) {
    if (width <= 0 || height <= 0 || width > 8192 || height > 8192 || !fps || count < 1 || count > 16) return -EINVAL;
    for (int i = 0; i < count; i++) {
        if (fps[i] < 1 || fps[i] > 1000) return -EINVAL;  // 客户机拿它当除数
        for (int j = 0; j < i; j++)
            if (fps[j] == fps[i]) return -EINVAL;
    }
    {
        std::lock_guard<std::mutex> lock(gModeLock);
        gModeW = width;
        gModeH = height;
        gModeFps.assign(fps, fps + count);
    }
    if (!connected()) return 0;
    if (!now) return 1;
    applyModes();
    return 0;
}

extern "C" void vmgfx_set_vsync(int hz) {
    if (hz >= 1 && hz <= 1000 && connected()) g->renderer->setVsyncHz(hz), gSlides.timer(hz);
}

extern "C" int vmgfx_caps(void) { return 1 | 2 | 4 | 8 | 16 | 32 | 64 | 128 | 256 | 512 | 1024 | VMGFX_CAP_TUNE | VMGFX_CAP_MEDIA; }

extern "C" int vmgfx_tune(const char* key, int value) {
    if (!key || value < -1) return -1;
    int was;
    if (!strcmp(key, "pick_old")) {
        if (value > 1) return -1;
        auto& old = gfxstream::host::gl::directPickOld();
        was = value < 0 ? old.load() : old.exchange(value);
    } else if (!strcmp(key, "vsync_margin_us")) {
        if (value > 0 && (value < 500 || value > 8000)) return -1;
        std::lock_guard<std::mutex> lock(gPaceLock);
        was = pace().fixed() ? (int)(pace().target() / 1000) : 0;
        if (value >= 0) pace().aim(value * 1000ll);
    } else if (!strcmp(key, "one_go")) {
        if (value > 1 || !gfxstream::host::gl::oneGo()) return -1;
        auto& now = gfxstream::host::gl::oneGoNow();
        was = value < 0 ? now.load() : now.exchange(value);
    } else if (!strcmp(key, "thread_table")) {
        if (value > 1) return -1;
        return value < 0 ? gThreadTable.load() : gThreadTable.exchange(value);  // 每次滑完都会拨一下，不写日志
    } else {
        return -1;
    }
    if (value >= 0 && value != was) logf("现场改 %s：%d → %d", key, was, value);
    return was;
}

extern "C" int vmgfx_set_modem(const char* imei) {
    const bool off = !imei || !*imei, ok = off || ModemAt::imeiOk(imei);
    std::lock_guard<std::recursive_mutex> lock(gDevLock);
    gModemImei = off || !ok ? "" : imei;
    return ok ? 0 : -EINVAL;
}

extern "C" void vmgfx_slide_on(int on, int phone_mhz, int guest_hz) { gSlides.set(on, phone_mhz, guest_hz); }

extern "C" int vmgfx_slides(char* out, int size) {
    if (size < 1) return 0;
    std::string s;
    gSlides.drain((int64_t)nowNs(), &s);
    if (s.size() >= (size_t)size) s.resize(s.rfind('\n', size - 2) + 1);  // 放不下的整行不要；npos + 1 = 0
    memcpy(out, s.c_str(), s.size() + 1);
    return (int)s.size();
}


extern "C" void vmgfx_dev_listen(vmgfx_dev_fn fn) { gDevFn = fn; }

extern "C" void vmgfx_dev_sensors(int mask) { gDevMask = mask; }

extern "C" int vmgfx_dev_send(int id, const char* data, int len) {
    if (!data || len <= 0 || len > 1024) return -1;
    std::lock_guard<std::recursive_mutex> lock(gDevLock);
    auto it = gDevs.find(id);
    return it != gDevs.end() && it->second->push(std::string(data, len)) ? 0 : -1;
}

extern "C" int vmgfx_cam_frame(int id, unsigned long long offset, int w, int h, int rgba, const struct vmgfx_picture* pic) {
    if (w < 16 || h < 16 || w > 4096 || h > 4096 || (w & 1) || (h & 1)) return -1;
    int gen;
    uint32_t newest;
    {
        std::lock_guard<std::recursive_mutex> lock(gDevLock);
        auto it = gDevs.find(id);
        if (it == gDevs.end() || !it->second->camera()) return -1;
        gen = it->second->conn();
        newest = it->second->newest();
    }
    CamSource s{};
    if (pic) {
        s = {pic->y, pic->u, pic->v, pic->w, pic->h, pic->y_stride, pic->uv_stride, pic->uv_step, pic->rotate, pic->fit != 0};
        if (!s.y || !s.u || !s.v || s.w < 2 || s.h < 2 || s.rotate % 90) return -1;
    }
    uint64_t at = offset;
    CamKeptPtr keep = camTake();
    keep->at = offset, keep->cam = id, keep->w = w, keep->h = h, keep->rgba = rgba != 0, keep->newest = newest;
    keep->px.resize(rgba ? (size_t)w * h * 4 : (size_t)w * h * 3 / 2);
    std::vector<uint8_t> msg;
    // 每一小块单独拿一次锁：画面指令的回话、栅栏、触摸能插在中间。不拿 gDevLock，不然收数据的线程会等这一整张
    const bool ok = camConvert(pic ? &s : nullptr, w, h, rgba != 0, [&](const uint8_t* p, size_t n) {
        msg.resize(8 + n);
        memcpy(msg.data(), &at, 8);
        memcpy(msg.data() + 8, p, n);
        memcpy(keep->px.data() + (at - offset), p, n);
        at += n;
        std::lock_guard<std::mutex> lock(gConnLock);
        return gConn && gConnGen == gen && gConn->send(0, kBlock, msg.data(), msg.size());
    });
    if (!ok) return -1;
    gCamStats.frames++;
    gCamStats.bytes += keep->px.size();
    // 返回以后 App 就答「ok」，驱动马上来取，所以现在就要放好。相机这时关了就不放：拿着 gDevLock，和它的析构排队
    std::lock_guard<std::recursive_mutex> lock(gDevLock);
    if (!gDevs.count(id)) return -1;
    camKeep(std::move(keep));
    return 0;
}

extern "C" int vmgfx_cam_stats(char* out, int size) {
    if (!out || size <= 0) return -1;
    const unsigned long long has = gCamStats.has, none = gCamStats.none, wrong = gCamStats.wrong, got = gFetchStats.n;
    int n = snprintf(out, size, "缓冲更新 %llu 次：有内容 %llu，没有内容 %llu，大小不对 %llu；送进虚拟机 %llu 帧 %llu MB", has + none + wrong,
                     has, none, wrong, (unsigned long long)gCamStats.frames, (unsigned long long)gCamStats.bytes >> 20);
    if (n < 0 || n >= size) return -1;
    if (!got && !gFetchOn.load())
        n += snprintf(out + n, size - n, "；内核不会送回");
    else
        n += snprintf(out + n, size - n, "；取回 %llu 次 %llu MB，平均 %.1f ms，最长 %.0f ms，没等到 %llu", got,
                      (unsigned long long)gFetchStats.bytes >> 20, got ? gFetchStats.ns / 1e6 / got : 0.0, gFetchStats.max / 1e6,
                      (unsigned long long)gFetchStats.late);
    return n < size ? n : -1;
}

extern "C" int vmgfx_media_set(const char* list) { return media().set(list); }
extern "C" int vmgfx_media_state(char* out, int size) { return out && size > 0 ? media().state(out, size) : -1; }
extern "C" void vmgfx_media_live(const char* path) { media().live(path); }

extern "C" int vmgfx_shader_stats(char* out, int size) {
    if (!out || size <= 0) return -1;
    const int n = snprintf(out, size, "%s", vmshader::text().c_str());
    return n < size ? n : -1;
}

extern "C" void vmgfx_log_file(const char* path) {
    std::lock_guard<std::mutex> lock(gLogLock);
    if (gLogFile) fclose(gLogFile);
    gLogFile = path && *path ? fopen(path, "a") : nullptr;
}

extern "C" void vmgfx_stop(void) {
    int fd = gListenFd.exchange(-1);
    if (fd >= 0) {
        shutdown(fd, SHUT_RDWR);
        close(fd);
    }
}

#ifdef VMGFX_MAIN
int main(int argc, char** argv) {
    if (argc < 2) {
        fprintf(stderr, "用法：%s <socket 路径 | @抽象名 | tcp:端口> [宽 高]\n", argv[0]);
        return 1;
    }
    int w = argc > 3 ? atoi(argv[2]) : 720, h = argc > 3 ? atoi(argv[3]) : 1280;
    return vmgfx_run(argv[1], w, h) == 0 ? 0 : 1;
}
#endif

// 统计取一次清零一次：返回上次调用以来的 opengles 收发量和往返时间
extern "C" int vmgfx_stats(char* out, int size) {
    uint64_t now = nowNs(), since = gStats.since.exchange(now);
    double sec = since ? (now - since) / 1e9 : 0;
    uint64_t inM = gStats.inMsgs.exchange(0), inB = gStats.inBytes.exchange(0);
    uint64_t outM = gStats.outMsgs.exchange(0), outB = gStats.outBytes.exchange(0);
    uint64_t gT = gStats.guestTurns.exchange(0), gN = gStats.guestNs.exchange(0), gS = gStats.guestSlow.exchange(0);
    uint64_t hT = gStats.hostTurns.exchange(0), hN = gStats.hostNs.exchange(0), hS = gStats.hostSlow.exchange(0);
    uint64_t sw = gStats.syncWaits.exchange(0);
    uint64_t h[6], hh[6], fh[4];
    for (int i = 0; i < 6; i++) h[i] = gStats.guestHist[i].exchange(0);
    for (int i = 0; i < 6; i++) hh[i] = gStats.hostHist[i].exchange(0);
    for (int i = 0; i < 4; i++) fh[i] = gStats.fenceHist[i].exchange(0);
    uint64_t hMax = gStats.hostMax.exchange(0);
    uint64_t fN = gStats.fenceN.exchange(0), fNs = gStats.fenceNs.exchange(0), fMax = gStats.fenceMax.exchange(0);
    int n = snprintf(out, size,
                    "%.1f 秒：客户机→主机 %llu 条 %.1f MB，主机→客户机 %llu 条 %.1f MB；"
                    "往返 %llu 次，每次主机耗时 %.2f ms（超 1ms 的 %llu 次），客户机耗时 %.2f ms（超 1ms 的 %llu 次）；"
                    "栅栏等待 %llu 次；客户机耗时分布 <0.1ms %llu、<0.3ms %llu、<1ms %llu、<3ms %llu、<10ms %llu、"
                    "≥10ms %llu（≥10ms 的多半是两帧之间闲着，不算进平均）",
                    sec, (unsigned long long)inM, inB / 1048576.0, (unsigned long long)outM, outB / 1048576.0,
                    (unsigned long long)hT, hT ? hN / 1e6 / hT : 0.0, (unsigned long long)hS,
                    gT ? gN / 1e6 / gT : 0.0, (unsigned long long)gS, (unsigned long long)sw,
                    (unsigned long long)h[0], (unsigned long long)h[1], (unsigned long long)h[2],
                    (unsigned long long)h[3], (unsigned long long)h[4], (unsigned long long)h[5]);
    if (n < 0 || n >= size) return n;
    n += snprintf(out + n, size - n,
                    "；主机耗时分布 <0.1ms %llu、<0.3ms %llu、<1ms %llu、<3ms %llu、<10ms %llu、≥10ms %llu，最长 %.1f ms"
                    "；栅栏放行 %llu 次，平均 %.2f ms，最长 %.1f ms，分布 <1ms %llu、<3ms %llu、<10ms %llu、≥10ms %llu",
                    (unsigned long long)hh[0], (unsigned long long)hh[1], (unsigned long long)hh[2],
                    (unsigned long long)hh[3], (unsigned long long)hh[4], (unsigned long long)hh[5], hMax / 1e6,
                    (unsigned long long)fN, fN ? fNs / 1e6 / fN : 0.0, fMax / 1e6,
                    (unsigned long long)fh[0], (unsigned long long)fh[1], (unsigned long long)fh[2],
                    (unsigned long long)fh[3]);
    if (n < 0 || n >= size) return n;
    // 引起往返最多的调用
    std::vector<std::pair<uint32_t, uint32_t>> ops;
    uint64_t opNs[kMaxOp];
    for (uint32_t i = 0; i < kMaxOp; i++) {
        uint32_t c = gOpTurns[i].exchange(0);
        opNs[i] = gOpHostNs[i].exchange(0);
        if (c) ops.push_back({c, i});
    }
    std::sort(ops.begin(), ops.end(), [](auto& a, auto& b) { return a.first > b.first; });
    n += snprintf(out + n, size - n, "；往返最多的调用（次数/主机平均 ms）：");
    for (size_t i = 0; i < ops.size() && i < 14 && n < size; i++) {
        uint32_t op = ops[i].second;
        const char* name = nullptr;
        for (const auto& e : kVmgfxOpNames)
            if (e.op == op) name = e.name;
        char tmp[16];
        if (!name) {
            snprintf(tmp, sizeof(tmp), "#%u", op);
            name = tmp;
        }
        n += snprintf(out + n, size - n, "%s%s %u/%.2f", i ? "、" : "", name, ops[i].first,
                      opNs[op] / 1e6 / ops[i].first);
    }
    // 合成/送显到达间隔（v110）
    if (n < 0 || n >= size) return n;
    n += snprintf(out + n, size - n,
                  "；合成/送显到达间隔（毫秒档 <9、<13、<20、<28、<40、<60、≥60；≥500ms 的空闲间隔只进末档，不算平均和最长）：");
    if (n < 0 || n >= size) return n;
    uint64_t compN = 0;
    bool any = false;
    for (int i = 0; i < kArrN && n < size; i++) {
        ArrStat& a = gArr[i];
        a.last.store(0, std::memory_order_relaxed);  // 下个窗口的第一次到达不算间隔（它前面是静止期）
        uint64_t cnt = a.count.exchange(0), iv = a.intervals.exchange(0), sum = a.sumNs.exchange(0);
        uint64_t mx = a.maxNs.exchange(0), ah[kArrBuckets];
        for (int k = 0; k < kArrBuckets; k++) ah[k] = a.hist[k].exchange(0);
        if (i >= 1) compN += cnt;  // 10037/10058/10060 是合成；10018 rcFBPost 是送显
        if (!cnt) continue;
        n += snprintf(out + n, size - n,
                      "%s%s %llu 次，平均 %.1f ms，最长 %.1f ms，分档 %llu/%llu/%llu/%llu/%llu/%llu/%llu",
                      any ? "；" : "", kArrNames[i], (unsigned long long)cnt, iv ? sum / 1e6 / iv : 0.0, mx / 1e6,
                      (unsigned long long)ah[0], (unsigned long long)ah[1], (unsigned long long)ah[2],
                      (unsigned long long)ah[3], (unsigned long long)ah[4], (unsigned long long)ah[5],
                      (unsigned long long)ah[6]);
        any = true;
    }
    if (n < size && !any) n += snprintf(out + n, size - n, "这段时间没有送显/合成指令");
    // 往返总数 / 合成次数：往返是所有 opengles pipe 的（含应用自己的 GL 线程），只能当上限看；合成本身的耗时看上面各调用的主机平均 ms
    if (n < size && compN)
        n += snprintf(out + n, size - n, "；全部 pipe 往返 %llu 次 / 合成 %llu 次 = 每次合成对应 %.1f 次（含应用自己的 GL 往返）",
                      (unsigned long long)hT, (unsigned long long)compN, (double)hT / compN);
    // 线程表：每次取统计各记一张（App 在测试开头和结尾各取一次，两张相减 = 这 10 秒各线程的 CPU 耗时）；
    // 线程在分离线程里读 /proc，这里不阻塞
    if (gThreadTable) spawnDumpThreads("取统计时", 0);
    uint64_t bad = gOpBadStreams.exchange(0);
    if (bad && n < size) n += snprintf(out + n, size - n, "（%llu 条 pipe 指令流解析不了没算）", (unsigned long long)bad);
    return n;
}
