// 视频硬件解码里碰手机接口的两半（mediadec.h 的 Hooks）：手机的解码器（mediacodec.cpp，只有安卓有）、手机的显卡（mediapaint.cpp）。
#pragma once
#include "mediadec.h"

struct AHardwareBuffer;
namespace gfxstream {
namespace host {
namespace gl {
class AhbStorage;
}
}  // namespace host
}  // namespace gfxstream

namespace vmmedia {

// 显卡能直接取样的一张。画面只是 buffer 里的一块，外面是解码器补齐的（多半是绿的）
class AhbPic : public Pic {
  public:
    AHardwareBuffer* buffer = nullptr;
    int bw = 0, bh = 0;  // 整块
    int left = 0, top = 0;  // 画面从哪起，大小是 w、h
};

class AhbTarget : public Target {
  public:
    explicit AhbTarget(std::shared_ptr<gfxstream::host::gl::AhbStorage> s);
    const std::shared_ptr<gfxstream::host::gl::AhbStorage> storage;
};

std::unique_ptr<Decoder> openPhone(const Spec& spec, std::shared_ptr<Sink> sink, int* code, std::string* why);
std::unique_ptr<Canvas> openCanvas(std::string* why);

}  // namespace vmmedia
