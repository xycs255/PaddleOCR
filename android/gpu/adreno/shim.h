// mapper.qti.so（mapper.c）和包装驱动（hal.c）之间的约定
#ifndef VM_ADRENO_SHIM_H
#define VM_ADRENO_SHIM_H
#include <stdint.h>

#define SHIM_API __attribute__((visibility("default")))

struct vmshim_buf { uint32_t stride; /* 像素 */ uint32_t height; int format; uint32_t pitch; /* 字节 */ };
/* 一个图形缓冲真正的行宽。0，或者负的 AIMapper_Error */
int vmshim_info(const void *handle, struct vmshim_buf *o);
/* 借给驱动的 fd 可以收回了：每次可能去问缓冲的调用之后 */
void vmshim_end(void);

/* 一块试画用的 RGBA 缓冲：和画面缓冲一样来自 /dev/vmbuf，只是没有人显示它。0 或者负的错误号；用完要还 */
struct vmshim_test { int handle[26]; /* 冒充 ranchu 的句柄 */ int fd, dev; uint32_t pitch; uint64_t size; };
int vmshim_test_new(uint32_t w, uint32_t h, struct vmshim_test *t);
void vmshim_test_free(struct vmshim_test *t);
#endif
