// mapper.qti.so（mapper.c）和包装驱动（hal.c）之间的约定
#ifndef VM_ADRENO_SHIM_H
#define VM_ADRENO_SHIM_H
#include <stdint.h>

#define SHIM_API __attribute__((visibility("default")))

struct vmshim_buf { uint32_t stride; /* 像素 */ uint32_t height; int format; };
/* 一个图形缓冲真正的行宽。0，或者负的 AIMapper_Error */
int vmshim_info(const void *handle, struct vmshim_buf *o);
/* 借给驱动的 fd 可以收回了：每次可能去问缓冲的调用之后 */
void vmshim_end(void);
#endif
