#pragma once
#include <atomic>

// 假 libEGL.so 的旋钮和计数（fake_egl.cpp），用 dlsym 取 fake_egl()
struct FakeEgl {
    std::atomic<int> failCreate{0}, failCurrent{0};  // 接下来几次失败
    std::atomic<int> limit{0};                       // 最多几个上下文，0 = 不限
    std::atomic<int> error{0x3003};                  // 回什么错误码，默认 EGL_BAD_ALLOC
    std::atomic<int> shareWindowUs{0};
    std::atomic<int> creates{0}, unshared{0}, badShare{0};
    std::atomic<int> exitCurrent{0};  // 线程退出时还有当前上下文
};
