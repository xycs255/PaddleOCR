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

1. **机制测试 + 用户态内核启动**（[bench/](bench/)）：已完成。在普通 App 里测了拦截系统调用、进程交接、缺页处理的开销；
   Linux 内核在真机（骁龙 8 至尊版，Android 16，无 root）的普通 App 里 0.2 秒启动到用户态，结果见 [bench/README.md](bench/README.md)
2. **先把 Android 启动起来**（[android/](android/)）：Android 14（arm64，模拟器系统镜像）不带图形界面启动到
   init → servicemanager → zygote → system_server。云端模拟机里已到 zygote 进入 ART（再往后模拟机太慢、超时）；
   测试 App 版本 6 的「虚拟安卓」在手机上下载官方镜像并启动，等真机结果 ← 现在在这一步
3. 用户态内核的性能优化（按真机数据：mmap 抖动、mprotect、fork）
4. 显示、输入、GPU 转发
5. bootloader / fastboot / recovery
6. 多版本（6~17）和 KernelSU
