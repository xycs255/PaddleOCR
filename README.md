# 灵卓 Numen

在手机里运行一台完整的虚拟安卓手机：有自己的 bootloader、fastboot、recovery，
虚拟机里的系统可以是 Android 6 到 17，并且自带 root（可以装 KernelSU）。
目标是接近真机的性能，不需要宿主手机 root。

## 原理（设计中）

**用户态内核**：手机和虚拟机都是 ARM64，虚拟机里的程序直接在 CPU 上原生运行，不做指令翻译；
虚拟机自己的 Linux 内核作为一个普通进程运行，虚拟机里程序的每次系统调用都被拦下来交给它处理。
因为虚拟机有自己的真内核，binder、KernelSU 这些依赖内核的东西都能用。
bootloader / fastboot / recovery 由 App 自己模拟；显示、输入、声音走半虚拟化设备，GPU 指令转发给宿主。
宿主手机有 root 且有 `/dev/kvm` 时，可以换成硬件虚拟化模式。

## 进度

1. **机制测试 + 用户态内核启动**（[bench/](bench/)）：已完成。在普通 App 里测了拦截系统调用、进程交接、缺页处理的开销；
   Linux 内核在真机（骁龙 8 至尊版，Android 16，无 root）的普通 App 里 0.2 秒启动到用户态，结果见 [bench/README.md](bench/README.md)
2. **先把 Android 启动起来**（[android/](android/)）：Android 14（arm64，模拟器系统镜像）在主力机（骁龙 8 至尊版）上能开到桌面，显示、输入、联网
   可用；备用机（骁龙 8 Gen 2，Android 17）v123 反复重启，v125 针对性修复、待真机验证（见 [android/README.md](android/README.md) 末尾）
3. 用户态内核的性能优化（按真机数据：mmap 抖动、mprotect、fork）
4. 显示、输入、GPU 转发：gfxstream 转发已在用；直通（kgsl）在探路，见 [android/docs/gpu-passthrough.md](android/docs/gpu-passthrough.md)
5. 隐私权限（v146）：每台虚拟手机自己选要不要用手机的传感器、定位和相机，默认都关。定位可以给真实的、模糊的
   （只说在哪一片，约 3 公里见方；有时会离得很近）或自己指定的位置；相机可以用手机的，也可以用一张图片代替。
   虚拟机里的 App 真的在用时才向手机要，详情页看得到正在用什么。还可以打开「防截屏和录屏」。电脑上测过，还没在手机上测过
6. bootloader / fastboot / recovery
7. 多版本（6~17）和 KernelSU：KernelSU（官方、SukiSU Nova）已能用；安卓 16 GSI 待验证
