// 视频硬件解码：虚拟机里的 c2.goldfish.* 组件把码流递给内核，内核经渲染器的 socket 送到这里，由手机的解码器解，画进客户机的画面缓冲。
//
// 这一份不碰手机的接口：解码器、画图、找缓冲、回话都从 Hooks 进来（手机的在 mediacodec.cpp、mediapaint.cpp），test/media_test.cpp 塞假的。
//
// 线程：serve() 只收、只交活；每个（文件，slot）一条 A 线程，算账、等、回话；每个解码器一条 B 线程，手机的解码器只在它里面用（有的手机 stop 会卡几秒，
// 卡住的放着不管，不能拖住别的）；全部画图共用一条，连同一个图形上下文。A 等的时候都睡着，最多一秒就回。
#pragma once
#include <stdint.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "mediaparse.h"

namespace vmmedia {

using Clock = std::chrono::steady_clock;

// 解好的一张。拿着它就拿着手机的一块输出缓冲
class Pic {
  public:
    virtual ~Pic() = default;
    virtual bool planes(Planes*) { return false; }  // CPU 读；只有按 cpu 建的解码器才有
    int64_t ts = 0;  // 微秒，交进去时给的那个
    int w = 0, h = 0;
    Color color;
};
using PicRef = std::shared_ptr<Pic>;

struct Spec {
    uint32_t codec = 0;
    std::string name;
    bool hardware = false, lowLatency = false, cpu = false, fast = false;  // fast：请它跑快些；坏过一次就不要了
    int w = 0, h = 0;
    Color color;
};

// 手机的解码器往外说。任何线程都可以叫，叫的时候不能拿着自己的锁
class Sink {
  public:
    virtual ~Sink() = default;
    virtual void onInput() = 0;  // 又能收了
    virtual void onPicture(PicRef) = 0;
    virtual void onEos() = 0;
    virtual void onError(int code, const std::string& why) = 0;
};

// 只在 B 线程用；析构 = 停掉
class Decoder {
  public:
    virtual ~Decoder() = default;
    // 1 收下了，0 现在没地方（以后会叫 onInput），负数坏了。n = 0 且 eos = 没有了
    virtual int queue(const uint8_t* p, size_t n, int64_t ts, bool config, bool eos) = 0;
    virtual bool flush() = 0;  // 返回以后不再给以前的图
};

// 客户机的一块画面缓冲
class Target {
  public:
    virtual ~Target() = default;
    int w = 0, h = 0;
};

class Fence {
  public:
    virtual ~Fence() = default;
    virtual bool wait(int ms) = 0;
};

// 只在画图线程用，构造、析构也在
class Canvas {
  public:
    virtual ~Canvas() = default;
    // pic 整张画到左上角 w×h；null = 黑的。返回空 = 没画成
    virtual std::shared_ptr<Fence> draw(Pic* pic, Target* to, int w, int h) = 0;
};

struct Hooks {
    // 建不出来返回空，*code 是 media_status_t
    std::function<std::unique_ptr<Decoder>(const Spec&, std::shared_ptr<Sink>, int* code, std::string* why)> open;
    std::function<std::unique_ptr<Canvas>(std::string* why)> canvas;
    std::function<int(uint32_t id, std::shared_ptr<Target>*)> find;  // 0、-ENOENT、-EOPNOTSUPP（有，但底不是 AHB）
    std::function<uint32_t()> newest;
    // 底不是 AHB 的：问大小（不收 I420 的返回 false），再送
    std::function<bool(uint32_t id, int* w, int* h)> layout;
    std::function<bool(uint32_t id, int w, int h, uint8_t* i420, size_t n)> upload;
    std::function<bool(uint64_t gen, uint32_t id, uint32_t type, const void* p, uint32_t n)> send;
    std::function<void(const char*)> log;
};

struct Times {  // 毫秒；测试里改短
    int reorderWait = 12, firstWait = 100, fullWait = 300, startWait = 800;
    int vpxWait = 50, vpxFirst = 800, vpxOlder = 12, vpxTired = 5;
    int job = 900, paint = 400, warm = 2000, again = 10000, stall = 1500, space = 300, closing = 700, resize = 30, idle = 30000, join = 2000;
};

struct Names { std::string hw, sw; bool lowLatency = false; };

struct Hub;
struct File;

class Service {
  public:
    explicit Service(Hooks hooks, Times times = {});
    ~Service();
    int set(const char* list);  // 下一次连上时用
    void live(const char* path);
    int state(char* out, int size);
    void connected(uint64_t gen);  // 发 HELLO
    void message(uint64_t gen, uint32_t id, const uint8_t* p, uint32_t n);
    void disconnected();  // 最多等 2 秒
    int threads() const;  // 还有几条线程没走完（测试）

  private:
    struct Partial;
    void refuse(uint64_t gen, uint32_t id, const Call& c);
    void dispatch(uint64_t gen, uint32_t id, Partial&& p);

    std::shared_ptr<Hub> mHub;
    std::mutex mLock;
    std::map<uint32_t, Partial> mPartials;
    std::map<uint32_t, std::shared_ptr<File>> mFiles;
    Names mNext[kCodecs];
};

// App 给的名单，一行一种「avc 硬件名 软件名或- 0/1」；有一处不对整张不要
bool parseNames(const char* list, Names out[kCodecs]);

}  // namespace vmmedia
