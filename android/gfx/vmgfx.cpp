// vmgfx：虚拟机的「主机端 GPU」。
//
// 虚拟机内核里的 goldfish_pipe 驱动（bench/uml/patches/0004）把所有 pipe 复用在一条 socket 上，
// 每条消息 = 头（pipe 编号、类型、长度，小端 u32×3）+ 数据，见 goldfish_pipe.h。
// 这里按 pipe 的服务名分发：
//   pipe:opengles       → gfxstream 的 RenderChannel（客户机的 GLES 指令在主机 GPU 上执行）
//   pipe:GLProcessPipe  → 给客户机进程分配 puid，进程退出时清理它的 GL 对象
//   pipe:refcount       → 颜色缓冲引用计数（关掉时释放）
//   pipe:qemud:sensors  → 传感器（目前报告没有）
//   其他                → 直接关闭（客户机会当作「没有这个服务」）
// 另外 /dev/goldfish_sync（GPU 栅栏）也走这条 socket，pipe 编号 0：客户机发 SYNC_WAIT 让主机等一个
// GL 同步对象，主机等到后回 SYNC_INC，客户机那边的栅栏就发出信号。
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
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <condition_variable>
#include <cstdarg>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "gfxstream/host/features.h"
#include "render-utils/RenderChannel.h"
#include "render-utils/RenderLib.h"
#include "render-utils/Renderer.h"
#include "render-utils/render_api.h"
#include "render-utils/sync_device.h"

#ifdef __ANDROID__
#include <android/log.h>
#endif

#include "vmgfx.h"

namespace {

enum : uint32_t { kOpen = 1, kData = 2, kClose = 3, kSyncWait = 4, kSyncInc = 5 };

// 和内核 goldfish_pipe.h 里的 struct gfsync_wait / gfsync_inc 一致
struct SyncWait {
    uint64_t glsync, thread, timeline;
};
struct SyncInc {
    uint64_t timeline;
    uint32_t count, pad;
};
constexpr uint32_t kMaxPayload = 1 << 20;

// 日志另外写一份文件（App 把它附在虚拟机日志后面，用户分享日志时能看到）
std::mutex gLogLock;
FILE* gLogFile = nullptr;

void toFile(const char* tag, const char* msg) {
    std::lock_guard<std::mutex> lock(gLogLock);
    if (!gLogFile) return;
    fprintf(gLogFile, "%s: %s\n", tag, msg);
    fflush(gLogFile);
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

void gfxLog(gfxstream_logging_level level, const char* file, int line, const char* function,
            const char* message) {
    if (level <= GFXSTREAM_LOGGING_LEVEL_WARNING) {
        char msg[1200];
        const char* base = strrchr(file, '/');
        snprintf(msg, sizeof(msg), "%s:%d %s", base ? base + 1 : file, line, message);
        toFile("gfxstream", msg);
    }
#ifdef __ANDROID__
    int prio = level <= GFXSTREAM_LOGGING_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO;
    __android_log_print(prio, "gfxstream", "%s:%d %s", file, line, message);
#else
    fprintf(stderr, "gfxstream[%d] %s:%d %s\n", (int)level, file, line, message);
#endif
}

bool writeAll(int fd, const void* buf, size_t len) {
    const char* p = static_cast<const char*>(buf);
    while (len) {
        ssize_t n = send(fd, p, len, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        p += n;
        len -= n;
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
};
Global* g = nullptr;

// 一个虚拟机连接：所有 pipe 共用，发送要加锁（每条消息头 + 数据必须连续写）
class Conn {
  public:
    explicit Conn(int fd) : mFd(fd) {}
    bool send(uint32_t id, uint32_t type, const void* data, size_t len) {
        std::lock_guard<std::mutex> lock(mTxLock);
        do {
            uint32_t n = len > kMaxPayload ? kMaxPayload : (uint32_t)len;
            uint32_t hdr[3] = {id, type, n};
            if (!writeAll(mFd, hdr, sizeof(hdr))) return false;
            if (n && !writeAll(mFd, data, n)) return false;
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

void syncTimelineInc(uint64_t timeline, uint32_t count) {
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

class Pipe {
  public:
    Pipe(Conn* conn, uint32_t id) : mConn(conn), mId(id) {}
    virtual ~Pipe() = default;
    virtual void onData(const char* data, size_t len) = 0;
    // 客户机关闭了 pipe（或虚拟机断开）
    virtual void onGuestClose() {}

  protected:
    Conn* mConn;
    uint32_t mId;
};

class OpenglesPipe : public Pipe {
  public:
    OpenglesPipe(Conn* conn, uint32_t id) : Pipe(conn, id) {
        mChannel = g->renderer->createRenderChannel(nullptr, -1);
        if (mChannel) mReader = std::thread([this] { readLoop(); });
    }
    ~OpenglesPipe() override {
        if (mChannel) mChannel->stop();
        if (mReader.joinable()) mReader.join();
    }
    void onData(const char* data, size_t len) override {
        if (!mChannel) return;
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
    void readLoop() {
        while (true) {
            gfxstream::RenderChannel::Buffer buf;
            auto r = mChannel->tryRead(&buf);
            if (r == gfxstream::RenderChannel::IoResult::TryAgain) {
                mChannel->waitUntilReadable();
                if ((int)mChannel->state() & (int)gfxstream::RenderChannel::State::Stopped) break;
                continue;
            }
            if (r != gfxstream::RenderChannel::IoResult::Ok) break;
            if (!mConn->send(mId, kData, buf.data(), buf.size())) break;
        }
    }

    gfxstream::RenderChannelPtr mChannel;
    std::thread mReader;
};

class ProcessPipe : public Pipe {
  public:
    using Pipe::Pipe;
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
        g->renderer->onGuestGraphicsProcessCreate(mPuid);
        mConn->send(mId, kData, &mPuid, sizeof(mPuid));
    }
    void onGuestClose() override {
        if (mPuid) g->renderer->cleanupProcGLObjects(mPuid);
    }

  private:
    std::string mIn;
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

// qemud 服务：每条消息前面是 4 位十六进制长度（客户机和主机两个方向都是）
class QemudPipe : public Pipe {
  public:
    QemudPipe(Conn* conn, uint32_t id, std::string service)
        : Pipe(conn, id), mService(std::move(service)) {}
    void onData(const char* data, size_t len) override {
        mIn.append(data, len);
        while (mIn.size() >= 4) {
            size_t n = strtoul(mIn.substr(0, 4).c_str(), nullptr, 16);
            if (mIn.size() < 4 + n) break;
            std::string msg = mIn.substr(4, n);
            mIn.erase(0, 4 + n);
            onMessage(msg);
        }
    }

  private:
    void reply(const std::string& msg) {
        char hdr[5];
        snprintf(hdr, sizeof(hdr), "%04zx", msg.size());
        std::string out = std::string(hdr, 4) + msg;
        mConn->send(mId, kData, out.data(), out.size());
    }
    void onMessage(const std::string& msg) {
        if (mService == "sensors") {
            // 传感器：先报告「一个都没有」（位掩码 0），传感器 HAL 就能正常起来；以后再接手机的真实传感器
            if (msg == "list-sensors") reply("0");
            return;  // set:… / set-delay:… / time:… 不用回
        }
    }

    std::string mService;
    std::string mIn;
};

// 还没收到服务名的 pipe：攒到 '\0' 为止，再换成具体的实现
class PendingPipe {
  public:
    std::string name;
    std::unique_ptr<Pipe> impl;
    bool refused = false;
};

std::unique_ptr<Pipe> createPipe(const std::string& name, Conn* conn, uint32_t id) {
    if (name == "pipe:opengles") return std::make_unique<OpenglesPipe>(conn, id);
    if (name == "pipe:GLProcessPipe") return std::make_unique<ProcessPipe>(conn, id);
    if (name == "pipe:refcount") return std::make_unique<RefcountPipe>(conn, id);
    if (name == "pipe:qemud:sensors") return std::make_unique<QemudPipe>(conn, id, "sensors");
    return nullptr;
}

void serve(int fd) {
    Conn conn(fd);
    {
        std::lock_guard<std::mutex> lock(gConnLock);
        gConn = &conn;
    }
    std::map<uint32_t, PendingPipe> pipes;
    std::vector<char> buf;
    logf("虚拟机已连接");
    while (true) {
        uint32_t hdr[3];
        if (!readAll(fd, hdr, sizeof(hdr))) break;
        uint32_t id = hdr[0], type = hdr[1], len = hdr[2];
        if (len > kMaxPayload) {
            logf("消息太长（%u），断开", len);
            break;
        }
        buf.resize(len);
        if (len && !readAll(fd, buf.data(), len)) break;

        if (type == kSyncWait) {
            if (len != sizeof(SyncWait)) continue;
            SyncWait w;
            memcpy(&w, buf.data(), sizeof(w));
            auto fn = g->triggerWait.load();
            if (fn)
                fn(w.glsync, w.thread, w.timeline);
            else
                syncTimelineInc(w.timeline, 1);  // 渲染器还没就绪：直接放行，别让客户机卡住
        } else if (type == kOpen) {
            pipes[id] = PendingPipe();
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
                p.impl = createPipe(p.name, &conn, id);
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
    logf("虚拟机断开，清理 %zu 个 pipe", pipes.size());
    for (auto& [id, p] : pipes)
        if (p.impl) p.impl->onGuestClose();
    pipes.clear();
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
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, RefCountPipe, false);
    GFXSTREAM_SET_BOOL_FEATURE_ON_CONDITION(&features, Vulkan, false);
    const char* extra = getenv("VMGFX_FEATURES");  // 调试用，例如 "GlAsyncSwap:enabled"
    if (extra && *extra) {
        std::string s(extra);
        size_t start = 0;
        while (start <= s.size()) {
            size_t end = s.find_first_of(",;", start);
            std::string f = s.substr(start, end == std::string::npos ? std::string::npos : end - start);
            if (!f.empty()) features.processFeatureString(f, "VMGFX_FEATURES");
            if (end == std::string::npos) break;
            start = end + 1;
        }
    }
    setenv("ANDROID_EMU_HEADLESS", "1", 0);
    setenv("ANDROID_EGL_ON_EGL", "1", 0);

    g->lib = gfxstream::initLibrary();
    g->lib->setLogger(gfxLog);
    g->lib->setRenderer(SELECTED_RENDERER_HOST);
    g->lib->setGuestAndroidApiLevel(34);
    g->lib->setSyncDevice(syncCreateTimeline, syncCreateFence, syncTimelineInc, syncDestroyTimeline,
                          syncRegisterTriggerWait, syncDeviceExists);
    g->renderer = g->lib->initRenderer(width, height, features, false);
    if (!g->renderer) {
        logf("渲染器初始化失败");
        delete g;
        g = nullptr;
        return false;
    }
    g->onLastColorBufferRef = g->lib->getOnLastColorBufferRef();
    auto hw = g->renderer->getHardwareStrings();
    logf("渲染器就绪 %dx%d：%s / %s / %s", width, height, hw.vendor.c_str(), hw.renderer.c_str(),
         hw.version.c_str());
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

extern "C" int vmgfx_run(const char* addr, int width, int height) {
    signal(SIGPIPE, SIG_IGN);
    int lfd = listenOn(addr);
    if (lfd < 0) {
        logf("监听 %s 失败：%s", addr, strerror(-lfd));
        return lfd;
    }
    gListenFd = lfd;
    logf("在 %s 等虚拟机连接", addr);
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
