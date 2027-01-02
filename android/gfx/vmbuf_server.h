// 缓冲服务的协议部分（docs/gpu-turnip.md §3.6）：虚拟机内核的 /dev/vmbuf 按 ColorBuffer 编号来要 dma-buf。
// 只管 socket 和报文，不认识 gfxstream，也不认识 AHardwareBuffer（在 vmbuf_ahb.cpp），云端可以单独测。
#pragma once
#include <errno.h>
#include <stdint.h>

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

struct VmbufReq {
    uint32_t magic, op, seq, cb, width, height, fourcc, pad;
};
struct VmbufRep {
    uint32_t magic, op, seq;
    int32_t err;  // 0 或 -errno
    uint32_t cb, width, height, stride, fourcc, crc;
    uint64_t modifier, size;
};
static_assert(sizeof(VmbufReq) == 32 && sizeof(VmbufRep) == 56);

constexpr uint32_t kVmbufMagic = 0x31424D56;  // "VMB1"
// FENCE 的请求带一个 fd（sync_file）：客户机接着要合成、送显的缓冲，GPU 画完它才响。回 0 = 收下了，由渲染器的显卡等；别的 = 客户机自己等
enum : uint32_t { kVmbufGet = 1, kVmbufFence = 2, kVmbufTestAlloc = 0x10, kVmbufTestCheck = 0x11, kVmbufTestFree = 0x12 };
// 测试缓冲的编号从这里开始；ColorBuffer 的编号从 1 往上数，不会撞
constexpr uint32_t kVmbufTestBase = 0xFFFF0000u;
constexpr int kVmbufMaxTests = 16;
// GET 的编号里带的记号（最高两位是 01）：客户机把这块缓冲当 BGRA_8888。原厂 gralloc 给 BGRA_8888 建的也是 RGBA 的
// ColorBuffer，渲染器自己看不出来；内核只转编号，所以放在编号里。ColorBuffer 的编号从 1 往上数，到不了这里。
// u_gralloc_vm.c（gpu/turnip/patches/0001）里有同一个值。
constexpr uint32_t kVmbufCbBgra = 0x40000000u;
constexpr bool vmbufIsBgra(uint32_t cb) { return cb >> 30 == 1; }

struct VmbufInfo {
    uint32_t width = 0, height = 0, stride = 0, fourcc = 0;
    uint64_t modifier = 0, size = 0;
};

// 一块能交给虚拟机的缓冲。函数都在服务线程上调。
class VmbufBuffer {
  public:
    virtual ~VmbufBuffer() = default;
    // 成功返回新的 dma-buf fd（调用方关）并填好 *info，失败返回 -errno
    virtual int exportFd(VmbufInfo* info) = 0;
    // 客户机往这块缓冲里写的是 B、G、R、A 的字节序（在 exportFd 之前调）
    virtual void markBgra() {}
    // 按行（宽 × 每像素字节，不含行尾空隙）的 CRC-32；成功返回 0，失败返回 -errno
    virtual int crc(uint32_t* out) = 0;
    virtual VmbufInfo describe() = 0;
};

class VmbufProvider {
  public:
    virtual ~VmbufProvider() = default;
    // 0；-ENOENT 没有这个编号；-EOPNOTSUPP 有，但交不出去；其他 -errno 按 -EIO 回
    virtual int find(uint32_t cb, std::shared_ptr<VmbufBuffer>* out) = 0;
    // 0；-EINVAL 尺寸或格式不对；其他 -errno 按 -EIO 回
    virtual int testAlloc(uint32_t width, uint32_t height, uint32_t fourcc,
                          std::shared_ptr<VmbufBuffer>* out) = 0;
    // 收下返回 0，fd 归它；不收返回 -errno，fd 不动
    virtual int fence(int) { return -EOPNOTSUPP; }
};

class VmbufServer {
  public:
    using Log = void (*)(const char*);
    VmbufServer(VmbufProvider* provider, Log log) : mProvider(provider), mLog(log) {}
    ~VmbufServer() { stop(); }

    // path 是文件路径或 "@抽象名"。已经在听就先停再重来。返回 0 或 -errno
    int start(const char* path);
    // 关掉监听和全部连接，释放测试缓冲，等线程退出。可以重复调
    void stop();
    // 一段 key=value 文字（计数从进程启动开始累计）
    std::string stats() const;

  private:
    struct Client {
        int fd;
        struct Test {
            uint32_t cb;
            std::shared_ptr<VmbufBuffer> buffer;
        };
        std::vector<Test> tests;
    };
    void run(int listenFd, int wakeFd);
    void acceptOne(int listenFd, std::vector<Client>& clients);
    bool serveOne(Client& c, std::vector<Client>& all);
    int handle(Client& c, std::vector<Client>& all, const VmbufReq& q, VmbufRep* r, int* fd);
    void logf(const char* fmt, ...) __attribute__((format(printf, 2, 3)));
    void stopLocked();

    VmbufProvider* mProvider;
    Log mLog;
    std::mutex mLock;  // start / stop
    std::thread mThread;
    int mWakeFd = -1;
    std::string mPath;
    uint32_t mNextTest = 0;
    std::atomic<bool> mListening{false};
    std::atomic<uint32_t> mConnected{0}, mAccepted{0}, mTests{0};
    std::atomic<uint64_t> mGet{0}, mNoEnt{0}, mNotAhb{0}, mInval{0}, mIo{0}, mNoSpace{0};
    std::atomic<uint64_t> mTestAlloc{0}, mTestCheck{0}, mTestFree{0}, mFence{0}, mFenceNo{0};
};
