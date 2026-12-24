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
// 报告给客户机的显示模式（docs/refresh-rate.md）：同一个尺寸，fps[0..count) 每种刷新率一个，0 号是开机时用的。
// 下次有虚拟机连上时生效，替换整张表（可以和 vmgfx_run 的尺寸不同）；now = 1 连着也马上换（客户机还没读过时才有用）。
// 返回 0 = 好了，1 = 有虚拟机连着，下一台才用；-EINVAL = 尺寸不对、多于 16 种、有重复或不在 1..1000。
int vmgfx_set_display_modes(int width, int height, const int* fps, int count, int now);
// 客户机现在的刷新率。异步合成的栅栏由渲染器的 vsync 线程放行（一开始 60 Hz）：客户机换到 120 Hz 而这里没跟上，
// 画面还是只有 60 帧。没有虚拟机连着时不管；每台连上时先回到 60。
void vmgfx_set_vsync(int hz);
// 这个库有哪些后加的功能：1 = 录屏，2 = 横的显示窗口里把画面转正，4 = 显示模式表（老库没有这个函数，调用方当 0）
int vmgfx_caps(void);
// 往虚拟机的触摸屏（内核 vmgfx-touch 设备）送 count 个输入事件，每个 8 字节：
// u16 type, u16 code, s32 value（和 struct input_event 后半截一样，小端）。坐标范围 0..32767。
// 虚拟机没连上时返回 -1。
int vmgfx_input(const void* events, int count);
// 渲染器统计（opengles 收发量、往返时间），写进 out，取一次清零一次。返回写入长度。
int vmgfx_stats(char* out, int size);
// 缓冲服务（docs/gpu-turnip.md §3.6）：在 path（unix socket 路径或 "@抽象名"）上等虚拟机内核来要 ColorBuffer 的
// dma-buf。立即返回，在自己的线程里服务；可以在 vmgfx_run 之前调。已经在听就先停再重来。
// 返回 0 或 -errno。要 VMGFX_FEATURES 里有 AhbColorBuffer:enabled，不然每次都答「不支持」。
int vmgfx_vmbuf_listen(const char* path);
void vmgfx_vmbuf_stop(void);
// 一行文字：AHB 缓冲建了多少、退回普通纹理多少次和原因、服务给出和拒绝了多少次（从进程启动开始累计）。返回写入长度。
int vmgfx_vmbuf_stats(char* out, int size);
// 日志另外追加写到这个文件（NULL 或空字符串：不写）
void vmgfx_log_file(const char* path);

#ifdef __cplusplus
}
#endif
