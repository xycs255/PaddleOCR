#pragma once
#include <stdint.h>

#include <functional>

// 一张 YUV 4:2:0 画面（手机相机给的，或者用户选的图片），全范围 BT.601（和手机相机、安卓的 JFIF 一样）
struct CamSource {
    const uint8_t *y, *u, *v;
    int w, h;
    int yStride, uvStride, uvStep;  // uvStep：U、V 隔几个字节一个（1 = 各一个平面，2 = 交错）
    int rotate;                     // 顺时针转多少再给：0、90、180、270
    bool fit;                       // true = 整张都要看得见，四周留黑；false = 铺满，裁掉多出来的
};

// 转成 w×h 的 RGBA 或 I420（紧挨着放），分成小块交给 out（返回 false 就停）。转一块送一块：数据一直在缓存里，不用另备一整张的内存。
// src 为空 = 黑的。w、h 要是偶数
bool camConvert(const CamSource* src, int w, int h, bool rgba, const std::function<bool(const uint8_t*, size_t)>& out);
