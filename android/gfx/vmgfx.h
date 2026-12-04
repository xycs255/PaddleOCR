#pragma once
#ifdef __cplusplus
extern "C" {
#endif

// 在 addr（unix socket 路径、"@抽象名" 或 "tcp:端口"）上等虚拟机连接，阻塞直到 vmgfx_stop()。
// width/height 是报告给客户机的屏幕尺寸。成功返回 0，失败返回 -errno。
int vmgfx_run(const char* addr, int width, int height);
void vmgfx_stop(void);
// 日志另外追加写到这个文件（NULL 或空字符串：不写）
void vmgfx_log_file(const char* path);

#ifdef __cplusplus
}
#endif
