/* the kernel's text (cut.inc) with just enough around it */
typedef unsigned char u8; typedef unsigned short u16; typedef unsigned int u32; typedef unsigned long u64;
#define __always_inline inline __attribute__((always_inline))
#define CONFIG_UM_INLINE_CPU 1
#include "cut.inc"
#define F(name, sz) u##sz name##_##sz(void *p, unsigned long v) { return __um_pcp_##name##_##sz(p, v); }
#define G(name) F(name, 8) F(name, 16) F(name, 32) F(name, 64)
G(add) G(and) G(or)
/* two threads in one function: the kernel's switch is the call */
void other(void);
long twice(void) { long a = um_curr_cpu(); other(); return a * 1000 + um_curr_cpu(); }
