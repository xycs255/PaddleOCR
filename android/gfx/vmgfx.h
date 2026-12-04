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
// 日志另外追加写到这个文件（NULL 或空字符串：不写）
void vmgfx_log_file(const char* path);

#ifdef __cplusplus
}
#endif
