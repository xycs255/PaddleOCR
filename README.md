# 安卓虚拟机项目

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

1. **机制测试 + 用户态内核启动**（[bench/](bench/)）：在普通 App 里测拦截系统调用、进程交接、缺页处理各要多少时间；
   把 Linux 内核当普通进程启动，跑最小系统（busybox）。云端 arm64 模拟机里已跑通，等真机结果 ← 现在在这一步
2. 用户态内核的性能优化（按真机数据决定拦截和交接方式）
3. 跑起 Android 的 init、binder、SurfaceFlinger
4. 显示、输入、GPU 转发
5. bootloader / fastboot / recovery
6. 多版本（6~17）和 KernelSU
