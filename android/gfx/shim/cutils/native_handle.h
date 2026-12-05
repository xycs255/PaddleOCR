// 安卓源码树里 libcutils 的 native_handle_t（NDK 没有这个头文件，gfxstream 的 Vulkan 部分要用到类型定义）
#pragma once
typedef struct native_handle {
    int version; /* sizeof(native_handle_t) */
    int numFds;  /* number of file-descriptors at &data[0] */
    int numInts; /* number of ints at &data[numFds] */
    int data[0];
} native_handle_t;
typedef const native_handle_t* buffer_handle_t;
