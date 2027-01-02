// 手机的解码器：AMediaCodec（异步回调）往 AImageReader 里出图。只有安卓编，接口都是 API 28 以前就有的。
// 怎么等、怎么算账不在这里（mediadec.cpp）。没在手机上跑过。
#include "mediaphone.h"

#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <pthread.h>
#include <unistd.h>

#include <thread>

namespace vmmedia {
namespace {

// AImageReader 最多同时拿出来几张；手上加路上最多少一张，留给它自己转。VP9 手上最多五张：正放的、慢一拍时攒的三张、这一包自己的，少了最后那张出不来，
// 会一直慢着。平常只有一两张，用不到的不会真去分内存
constexpr int kImages = 7;
constexpr int32_t kYuv420 = 0x23, kP010Output = 54;

struct Shared;
// 图还在用，reader 就不能关。关它会等它自己的回调线程，而最后一张图可能正好在那个线程里放掉，所以另起一条线程关
struct Reader {
    AImageReader* r = nullptr;
    std::shared_ptr<Shared> shared;  // 回调里用，reader 关干净了才放
    ~Reader() {
        std::thread([r = r, s = std::move(shared)] { AImageReader_delete(r); }).detach();
    }
};

struct Meta { int64_t ts; Color color; };
struct Output { int32_t index; AMediaCodecBufferInfo info; Color color; };

struct Shared : std::enable_shared_from_this<Shared> {
    std::mutex m;
    std::condition_variable cv;
    std::shared_ptr<Sink> sink;  // 关了就是空的
    std::weak_ptr<Reader> reader;
    bool cpu = false, ignore = false, quit = false, calling = false;
    bool trying = false, tripped = false;  // 正在试快的那种开法：这时候的错不往外说，照平常的再开一次
    std::deque<int32_t> inputs;
    std::deque<Output> outputs;
    std::map<int64_t, Meta> shown;  // 交出去、还没在 reader 里看到的：编号（当成上屏时刻）→ 是哪一张
    int64_t next = 0;
    int held = 0;  // 交出去的加上外面拿着的
    Color color, given;

    void letGo() {
        std::lock_guard<std::mutex> l(m);
        held--;
        cv.notify_all();
    }
};

class PhonePic : public AhbPic {
  public:
    PhonePic(AImage* i, std::shared_ptr<Reader> r) : mImage(i), mReader(std::move(r)) {}
    ~PhonePic() override {
        AImage_delete(mImage);
        mReader->shared->letGo();
    }
    bool planes(Planes* p) override {
        int32_t format = 0;
        int n[3] = {};
        if (!mReader->shared->cpu || AImage_getFormat(mImage, &format) != AMEDIA_OK || format != kYuv420) return false;
        uint8_t* d[3] = {};
        int32_t row[3] = {}, step[3] = {};
        for (int i = 0; i < 3; i++)
            if (AImage_getPlaneData(mImage, i, &d[i], &n[i]) != AMEDIA_OK || AImage_getPlaneRowStride(mImage, i, &row[i]) != AMEDIA_OK ||
                AImage_getPlanePixelStride(mImage, i, &step[i]) != AMEDIA_OK || n[i] < 0)
                return false;
        if (row[1] != row[2] || step[1] != step[2]) return false;
        *p = {d[0], d[1], d[2], (size_t)n[0], (size_t)n[1], (size_t)n[2], row[0], row[1], step[0], step[1], left, top, left + w, top + h};
        return true;
    }

  private:
    AImage* const mImage;
    const std::shared_ptr<Reader> mReader;
};

void onImage(void* context, AImageReader* r) {
    Shared* s = static_cast<Shared*>(context);
    AImage* image = nullptr;
    // 会等解码器写完这一张（在 reader 自己的线程里）
    if (AImageReader_acquireNextImage(r, &image) != AMEDIA_OK || !image) return;
    int64_t key = 0;
    AImage_getTimestamp(image, &key);
    Meta meta{};
    std::shared_ptr<Sink> sink;
    std::shared_ptr<Reader> reader;
    {
        std::lock_guard<std::mutex> l(s->m);
        if (const auto at = s->shown.find(key); at != s->shown.end()) {
            meta = at->second, sink = s->sink, reader = s->reader.lock();
            s->shown.erase(at);
            s->cv.notify_all();
        }
    }
    if (!reader || !sink) {  // 清空以前的、关了以后的
        AImage_delete(image);
        s->letGo();
        return;
    }
    auto p = std::make_shared<PhonePic>(image, reader);
    AImageCropRect crop{};
    int32_t w = 0, h = 0;
    AImage_getWidth(image, &w);
    AImage_getHeight(image, &h);
    if (AImage_getHardwareBuffer(image, &p->buffer) == AMEDIA_OK && p->buffer) {
        AHardwareBuffer_Desc d{};
        AHardwareBuffer_describe(p->buffer, &d);
        w = (int32_t)d.width, h = (int32_t)d.height;
    }
    p->bw = w, p->bh = h;
    if (AImage_getCropRect(image, &crop) != AMEDIA_OK || crop.left < 0 || crop.top < 0 || crop.right <= crop.left || crop.bottom <= crop.top || crop.right > w || crop.bottom > h) crop = {0, 0, w, h};
    p->left = crop.left, p->top = crop.top;
    p->w = crop.right - crop.left, p->h = crop.bottom - crop.top;
    p->ts = meta.ts;
    p->color = meta.color;
    sink->onPicture(std::move(p));
}

void onInput(AMediaCodec*, void* data, int32_t index) {
    Shared* s = static_cast<Shared*>(data);
    std::shared_ptr<Sink> sink;
    {
        std::lock_guard<std::mutex> l(s->m);
        if (s->ignore) return;
        s->inputs.push_back(index);
        sink = s->sink;
    }
    if (sink) sink->onInput();
}
void onOutput(AMediaCodec*, void* data, int32_t index, AMediaCodecBufferInfo* info) {
    Shared* s = static_cast<Shared*>(data);
    std::lock_guard<std::mutex> l(s->m);
    if (s->ignore) return;
    s->outputs.push_back({index, *info, s->color});
    s->cv.notify_all();
}
void onFormat(AMediaCodec*, void* data, AMediaFormat* f) {
    Shared* s = static_cast<Shared*>(data);
    int32_t standard = 0, range = 0, transfer = 0, pixel = 0;
    AMediaFormat_getInt32(f, "color-standard", &standard);
    AMediaFormat_getInt32(f, "color-range", &range);
    AMediaFormat_getInt32(f, "color-transfer", &transfer);
    AMediaFormat_getInt32(f, "color-format", &pixel);
    std::shared_ptr<Sink> sink;
    {
        std::lock_guard<std::mutex> l(s->m);
        s->color = {standard ? standard : s->given.standard, range ? range : s->given.range, transfer ? transfer : s->given.transfer};
        if (s->cpu && pixel == kP010Output) sink = s->sink;
    }
    if (sink) sink->onError(-4, "10 位的画面处理器搬不了");
}
void onCodecError(AMediaCodec*, void* data, media_status_t e, int32_t, const char* detail) {
    Shared* s = static_cast<Shared*>(data);
    std::shared_ptr<Sink> sink;
    {
        std::lock_guard<std::mutex> l(s->m);
        if (s->trying) return void(s->tripped = true);
        sink = s->sink;
    }
    if (sink) sink->onError(e, detail && *detail ? detail : "解码器出错");
}

class PhoneDecoder : public Decoder {
  public:
    bool open(const Spec& spec, std::shared_ptr<Sink> sink, int* code, std::string* why) {
        auto no = [&](const char* what, int e) {
            *code = e ? e : -1, *why = what;
            return false;
        };
        mShared = std::make_shared<Shared>();
        mShared->sink = std::move(sink);
        mShared->cpu = spec.cpu;
        mShared->color = mShared->given = spec.color;
        AImageReader* r = nullptr;
        const media_status_t e = AImageReader_newWithUsage(spec.w, spec.h, spec.cpu ? AIMAGE_FORMAT_YUV_420_888 : AIMAGE_FORMAT_PRIVATE,
                                                           spec.cpu ? AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN : AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, kImages, &r);
        if (e != AMEDIA_OK || !r) return no("建不出 ImageReader", e);
        mReader = std::make_shared<Reader>();
        mReader->r = r;
        mReader->shared = mShared;
        mShared->reader = mReader;
        AImageReader_ImageListener l{mShared.get(), onImage};
        AImageReader_setImageListener(r, &l);
        ANativeWindow* window = nullptr;
        AImageReader_getWindow(r, &window);
        // 先请它跑快些，不收（这么快忙不过来）再照平常的开
        bool ok = false;
        if (spec.fast) {
            mShared->trying = true;  // 还没有回调
            ok = start(spec, window, rate(spec), code, why);
            std::lock_guard<std::mutex> l(mShared->m);
            mShared->trying = false;
            ok &= !mShared->tripped;
        }
        if (!ok && !start(spec, window, 0, code, why)) return false;
        mOut = std::thread([this] { outLoop(); });
        return true;
    }

    ~PhoneDecoder() override {
        {
            std::lock_guard<std::mutex> l(mShared->m);
            mShared->sink = nullptr;
            mShared->quit = mShared->ignore = true;
            mShared->cv.notify_all();
        }
        if (mOut.joinable()) mOut.join();
        if (mCodec) AMediaCodec_stop(mCodec), AMediaCodec_delete(mCodec);
    }

    int queue(const uint8_t* p, size_t n, int64_t ts, bool config, bool eos) override {
        for (;;) {
            int32_t index;
            {
                std::lock_guard<std::mutex> l(mShared->m);
                if (mShared->inputs.empty()) return 0;
                index = mShared->inputs.front();
                mShared->inputs.pop_front();
            }
            size_t room = 0;
            uint8_t* to = AMediaCodec_getInputBuffer(mCodec, index, &room);
            if (!to) continue;  // 清空以前的号
            if (n > room) return -12;
            if (n) memcpy(to, p, n);
            const uint32_t flags = (config ? 2 /* CODEC_CONFIG */ : 0) | (eos ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0);
            return AMediaCodec_queueInputBuffer(mCodec, index, 0, n, (uint64_t)ts, flags) == AMEDIA_OK ? 1 : -5;
        }
    }

    bool flush() override {
        {
            std::unique_lock<std::mutex> l(mShared->m);
            mShared->ignore = true;
            mShared->cv.wait(l, [&] { return !mShared->calling; });
            mShared->outputs.clear();
        }
        if (AMediaCodec_flush(mCodec) != AMEDIA_OK) return false;
        usleep(5000);  // 已经在路上的回调（带着作废的号）先走完
        {
            std::lock_guard<std::mutex> l(mShared->m);
            mShared->inputs.clear(), mShared->outputs.clear();
            mShared->shown.clear();  // 还没看到的图到时候直接放掉
            mShared->ignore = false;
        }
        return AMediaCodec_start(mCodec) == AMEDIA_OK;  // 异步的清空以后要再 start
    }

  private:
    // 一秒要解得出几张。不说的话手机照每秒 30 张定频率，省电，可是一张要解很久；VP9 是交一包等一张，1080p60 就来不及
    static int rate(const Spec& s) {
        const int64_t most = 1920ll * 1088 * (isVpx(s.codec) ? 120 : 60);
        return (int)std::clamp<int64_t>(most / std::max<int64_t>((int64_t)s.w * s.h, 1), 30, isVpx(s.codec) ? 240 : 120);
    }
    bool start(const Spec& spec, ANativeWindow* window, int fps, int* code, std::string* why) {
        if (mCodec) {  // 上一次没开成的。关了以后它不会再回调
            AMediaCodec_delete(mCodec);
            std::lock_guard<std::mutex> l(mShared->m);
            mShared->inputs.clear(), mShared->outputs.clear();
        }
        mCodec = AMediaCodec_createCodecByName(spec.name.c_str());
        if (!mCodec) return *code = -1, *why = "没有这个解码器", false;
        constexpr const char* mimes[] = {"video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "video/avc", "video/hevc"};
        AMediaFormat* f = AMediaFormat_new();
        AMediaFormat_setString(f, "mime", mimes[spec.codec]);
        AMediaFormat_setInt32(f, "width", spec.w);
        AMediaFormat_setInt32(f, "height", spec.h);
        AMediaFormat_setInt32(f, "max-input-size", std::max(1 << 20, spec.w * spec.h * 3 / 2));
        AMediaFormat_setInt32(f, "priority", 0);
        AMediaFormat_setInt32(f, "allow-frame-drop", 0);
        if (fps) AMediaFormat_setFloat(f, "operating-rate", (float)fps);
        if (spec.lowLatency) AMediaFormat_setInt32(f, "low-latency", 1);
        if (spec.color.standard) AMediaFormat_setInt32(f, "color-standard", spec.color.standard);
        if (spec.color.range) AMediaFormat_setInt32(f, "color-range", spec.color.range);
        if (spec.color.transfer) AMediaFormat_setInt32(f, "color-transfer", spec.color.transfer);
        AMediaCodecOnAsyncNotifyCallback cb{onInput, onOutput, onFormat, onCodecError};
        media_status_t s = AMediaCodec_setAsyncNotifyCallback(mCodec, cb, mShared.get());  // 要在 configure 以前
        const char* step = "setAsyncNotifyCallback";
        if (s == AMEDIA_OK) step = "configure", s = AMediaCodec_configure(mCodec, f, window, nullptr, 0);
        if (s == AMEDIA_OK) step = "start", s = AMediaCodec_start(mCodec);
        AMediaFormat_delete(f);
        if (s != AMEDIA_OK) *code = s, *why = step;
        return s == AMEDIA_OK;
    }

    // 交图单独一条线程：外面放掉一张才能再交一张，而放图的人不该等解码器
    void outLoop() {
        pthread_setname_np(pthread_self(), "vmgfx-mediaout");
        Shared& s = *mShared;
        std::unique_lock<std::mutex> l(s.m);
        for (;;) {
            s.cv.wait(l, [&] { return s.quit || (!s.ignore && !s.outputs.empty() && (s.held < kImages - 1 || s.outputs.front().info.size <= 0)); });
            if (s.quit) return;
            const Output o = s.outputs.front();
            s.outputs.pop_front();
            const bool eos = o.info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM;
            const bool show = o.info.size > 0 || !eos;  // 有的手机往窗口出图时写的大小是 0
            const bool room = s.held < kImages - 1;
            int64_t key = 0;
            if (show) {
                if (!room) {  // 大小是 0 又不是结束：还是要等地方
                    s.outputs.push_front(o);
                    s.cv.wait(l, [&] { return s.quit || s.ignore || s.held < kImages - 1; });
                    continue;
                }
                key = ++s.next * 1000;
                s.held++;
                s.shown[key] = {o.info.presentationTimeUs, o.color};
            }
            s.calling = true;
            l.unlock();
            const media_status_t e = show ? AMediaCodec_releaseOutputBufferAtTime(mCodec, o.index, key) : AMediaCodec_releaseOutputBuffer(mCodec, o.index, false);
            l.lock();
            s.calling = false;
            s.cv.notify_all();
            if (e != AMEDIA_OK && show && s.shown.erase(key)) s.held--;
            if (eos) {  // 交出去的都看到了才算完
                s.cv.wait_for(l, std::chrono::milliseconds(200), [&] { return s.quit || s.ignore || s.shown.empty(); });
                const auto sink = s.ignore ? nullptr : s.sink;
                l.unlock();
                if (sink) sink->onEos();
                l.lock();
            }
        }
    }

    std::shared_ptr<Shared> mShared;
    std::shared_ptr<Reader> mReader;
    AMediaCodec* mCodec = nullptr;
    std::thread mOut;
};

}  // namespace

std::unique_ptr<Decoder> openPhone(const Spec& spec, std::shared_ptr<Sink> sink, int* code, std::string* why) {
    auto d = std::make_unique<PhoneDecoder>();
    if (!d->open(spec, std::move(sink), code, why)) return nullptr;
    return d;
}

}  // namespace vmmedia
#else
namespace vmmedia {
std::unique_ptr<Decoder> openPhone(const Spec&, std::shared_ptr<Sink>, int* code, std::string* why) {
    *code = -38, *why = "不是手机";
    return nullptr;
}
}  // namespace vmmedia
#endif
