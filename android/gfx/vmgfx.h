#pragma once
#ifdef __cplusplus
extern "C" {
#endif

// 在 addr（unix socket 路径、"@抽象名" 或 "tcp:端口"）上等虚拟机连接，阻塞直到 vmgfx_stop()。
// width/height 是报告给客户机的屏幕尺寸。成功返回 0，失败返回 -errno。
int vmgfx_run(const char* addr, int width, int height);
void vmgfx_stop(void);
// 把画面显示到这个窗口（安卓上是 ANativeWindow*，函数内部会 acquire；width/height 是窗口像素尺寸）。
// 传 NULL 断开（返回时渲染器已不再使用旧窗口，SurfaceView 的 surfaceDestroyed 里调用）。
void vmgfx_set_window(void* window, int width, int height);
// 录屏：把显示窗口上的每一帧再画一份到 window（安卓上是编码器的输入 ANativeWindow*，内部会 acquire）。
// 窗口形状要和显示窗口一样（横的配横的）。成功返回实际的缓冲尺寸 (宽 << 32) | 高：编码器可能不按要的尺寸来，
// 调用方要核对；-1 = 渲染器还没起来，-2 = 这个窗口接不上（手机 GPU 不支持）。
// 传 NULL 停止（返回 0；返回时渲染器已不再用旧窗口），没在录也可以调。
long long vmgfx_set_record_window(void* window, int width, int height);
// 这个库有哪些后加的功能：1 = 录屏，2 = 横的显示窗口里把画面转正（老库没有这个函数，调用方当 0）
int vmgfx_caps(void);
// 往虚拟机的触摸屏（内核 vmgfx-touch 设备）送 count 个输入事件，每个 8 字节：
// u16 type, u16 code, s32 value（和 struct input_event 后半截一样，小端）。坐标范围 0..32767。
// 虚拟机没连上时返回 -1。
int vmgfx_input(const void* events, int count);
// 渲染器统计（opengles 收发量、往返时间），写进 out，取一次清零一次。返回写入长度。
int vmgfx_stats(char* out, int size);
// 日志另外追加写到这个文件（NULL 或空字符串：不写）
void vmgfx_log_file(const char* path);

#ifdef __cplusplus
}
#endif
