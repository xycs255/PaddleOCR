// 安卓 17 起的 libui 只认 gralloc 4、5，怎么改掉这个判断。为什么、改哪几处见 vinit.c 的「安卓 17 起的 libui」一节。
// 两个程序共用：vinit.c 改 /system 那份，swcodecui.c 改媒体模块（com.android.media.swcodec）里的那份。测试 libui-test.sh。
#pragma once
#include <stdint.h>
#include <string.h>
#define LIBUI_MAX 6
#define LIBUI_FLAG "require_gralloc4_or_newer"   // 这个判断的开关名，编译后还在

// 在 libui 里找那些跳转并改成 nop。返回改了几处，0 = 没有这个判断，-1 = 有，但样子和认识的不一样（没改）
static int libui_fix(unsigned char *b, size_t n) {
    const uint32_t CMP = 0x71008c1f, NOP = 0xd503201f, MOV16 = 0x52800200;
    size_t at[LIBUI_MAX], callee = 0;
    int hits = 0, ctors = 0, pres = 0;
    for (size_t i = 4; i + 12 <= n; i += 4) {
        uint32_t w[4];
        memcpy(w, b + i - 4, sizeof w);  // 两边都是小端
        if (w[1] != CMP || w[0] >> 26 != 0x25 || (w[2] & 0xff00001f) != 0x5400000c) continue;
        size_t to = i - 4 + (size_t)((int64_t)((uint64_t)w[0] << 38) >> 36);  // bl 的目标：都得是同一个函数
        if (hits == LIBUI_MAX || (hits && to != callee)) return -1;
        callee = to;
        if (w[3] == MOV16) ctors++;
        else if (w[3] >> 26 == 0x25) pres++;
        else return -1;
        at[hits++] = i + 4;
    }
    if (!hits) return 0;
    if (!ctors || pres > 1) return -1;
    for (int k = 0; k < hits; k++) memcpy(b + at[k], &NOP, 4);
    return hits;
}
