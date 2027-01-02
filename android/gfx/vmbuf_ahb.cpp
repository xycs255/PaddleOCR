// 缓冲服务的另一半：把 ColorBuffer 编号换成它底下那块 AHardwareBuffer（gfxstream 的 AhbStorage，见补丁里的
// host/gl/ahb_storage.h），并实现 vmgfx.h 里的 vmgfx_vmbuf_*。
#include <errno.h>
#include <stdio.h>
#include <string.h>

#include <atomic>

#include "ahb_storage.h"
#include "post_async.h"
#include "vmbuf_server.h"
#include "vmgfx.h"

namespace gfxstream {
namespace host {
int vmgfxFindAhb(uint32_t handle, std::shared_ptr<gl::AhbStorage>* out);  // gfxstream-android.patch 加在 frame_buffer.cpp 里
}
}  // namespace gfxstream

// vmgfx.cpp 里的
void vmgfxLogLine(const char* msg);
int vmgfxAhbFeature();  // -1 渲染器还没起来，0 关，1 开

namespace {

using gfxstream::host::gl::AhbStorage;
using gfxstream::host::gl::ahbStats;

class AhbBuffer : public VmbufBuffer {
  public:
    explicit AhbBuffer(std::shared_ptr<AhbStorage> s) : mStorage(std::move(s)) {}
    VmbufInfo describe() override {
        VmbufInfo i;
        i.width = mStorage->width();
        i.height = mStorage->height();
        i.stride = mStorage->strideBytes();
        i.fourcc = mStorage->fourcc();
        return i;
    }
    int exportFd(VmbufInfo* info) override {
        *info = describe();
        // 先记「交出去了」再给 fd：客户机拿到就可能开始写，渲染器从这时起就不能再信自己的缓存
        mStorage->markGuestShared();
        ahbStats().guestGpuActive = true;
        return mStorage->dupDmabuf(&info->size);
    }
    void markBgra() override { mStorage->markGuestBgra(); }
    int crc(uint32_t* out) override { return mStorage->crc32(out); }

  private:
    std::shared_ptr<AhbStorage> mStorage;
};

class AhbProvider : public VmbufProvider {
  public:
    int find(uint32_t cb, std::shared_ptr<VmbufBuffer>* out) override {
        // 渲染器在虚拟机连上之后才初始化；还没好就等于还没有任何 ColorBuffer
        if (vmgfxAhbFeature() < 0) return -ENOENT;
        std::shared_ptr<AhbStorage> s;
        int err = gfxstream::host::vmgfxFindAhb(cb, &s);
        if (!err) *out = std::make_shared<AhbBuffer>(std::move(s));
        return err;
    }
    int testAlloc(uint32_t width, uint32_t height, uint32_t fourcc,
                  std::shared_ptr<VmbufBuffer>* out) override {
        AhbStorage::Format format;
        // 上限：一块最多 8192×8192，且不超过 64 MB（算 CRC 要在内核的 2 秒超时内做完）
        if (!width || !height || width > 8192 || height > 8192 || !AhbStorage::formatOfFourcc(fourcc, &format) ||
            (uint64_t)width * height * AhbStorage::bytesPerPixel(format) > (64u << 20))
            return -EINVAL;
        const char* why = nullptr;
        auto s = AhbStorage::allocate(width, height, format, &why);
        if (!s) {
            char msg[128];
            snprintf(msg, sizeof(msg), "vmbuf：测试缓冲 %ux%u 分配不出来：%s", width, height, why);
            vmgfxLogLine(msg);
            return -ENOMEM;
        }
        *out = std::make_shared<AhbBuffer>(std::move(s));
        return 0;
    }
    int fence(int fd) override { return gfxstream::host::gl::guestFences().push(fd) ? 0 : -EOPNOTSUPP; }
};

VmbufServer& server() {
    // 不析构：进程退出时渲染器的线程可能还在跑
    static auto* s = new VmbufServer(new AhbProvider(), vmgfxLogLine);
    return *s;
}

}  // namespace

extern "C" int vmgfx_vmbuf_listen(const char* path) { return server().start(path); }

extern "C" void vmgfx_vmbuf_stop(void) { server().stop(); }

extern "C" int vmgfx_vmbuf_stats(char* out, int size) {
    if (!out || size <= 0) return 0;
    auto& a = ahbStats();
    const uint64_t waits = a.composeWaits, swaps = a.swaps, finishes = a.postFinishes, postWaits = a.postWaits;
    const int feature = vmgfxAhbFeature();
    int n = snprintf(out, size,
                     "AHB 缓冲：feature=%s made=%u live=%u live_mb=%.1f fallback=%u unsupported=%u converted=%u bgra=%u "
                     "compose_wait=%llu compose_wait_avg_ms=%.2f swap=%llu swap_avg_ms=%.2f swap_max_ms=%.1f"
                     " post_async=%llu post_finish=%llu post_finish_avg_ms=%.2f post_wait=%llu post_wait_avg_ms=%.2f post_wait_max_ms=%.1f "
                     "post_timeout=%u present_stuck=%llu present_stuck_ms=%llu present_fourth=%d present_direct=%llu present_at=%llu%s；vmbuf：%s "
                     "frames_host=%llu frames_guest=%llu fence_wait=%llu",
                     feature < 0 ? "?" : feature ? "1" : "0", a.made.load(), a.live.load(),
                     a.liveBytes.load() / 1048576.0, a.fallback.load(), a.unsupported.load(), a.converted.load(), a.bgra.load(),
                     (unsigned long long)waits, waits ? a.composeWaitNs.load() / 1e6 / waits : 0.0,
                     (unsigned long long)swaps, swaps ? a.swapNs.load() / 1e6 / swaps : 0.0, a.swapMaxNs.load() / 1e6,
                     (unsigned long long)a.postAsyncs.load(), (unsigned long long)finishes,
                     finishes ? a.postFinishNs.load() / 1e6 / finishes : 0.0, (unsigned long long)postWaits,
                     postWaits ? a.postWaitNs.load() / 1e6 / postWaits : 0.0, a.postWaitMaxNs.load() / 1e6, a.postTimeouts.load(),
                     (unsigned long long)a.presentStuck.load(), (unsigned long long)(a.presentStuckNs.load() / 1000000), (int)a.presentFourth.load(),
                     (unsigned long long)a.presentDirect.load(), (unsigned long long)a.presentAt.load(),
                     a.describe().c_str(), server().stats().c_str(), (unsigned long long)a.framesComposed.load(),
                     (unsigned long long)a.framesClient.load(), (unsigned long long)a.fencesWaited.load());
    return n < 0 ? 0 : n >= size ? size - 1 : n;
}
