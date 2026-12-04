# 第 1 步 · 机制测试（vmbench）

在**普通 App 的权限下**（不 root、不用 KVM），测「用户态内核」方案要用到的几种内核机制各要多少时间。
结果决定虚拟机里的系统调用怎么拦、怎么交给内核进程、内存缺页怎么处理。

## 测什么

| 项目 | 为什么要测 |
|---|---|
| 系统调用·原生 | 基准：手机本身做一次最便宜的系统调用（getppid）要多久 |
| 系统调用·过滤器放行 | 装了 seccomp 过滤器后，**不拦**的调用变慢多少（虚拟机内核自己的调用走这条） |
| seccomp 陷入 | 拦下一次调用、在本进程的信号处理函数里处理、返回 |
| 陷入+交给内核进程 | **完整路径**：拦下 → 交给另一个进程（虚拟机内核）→ 等它回话。分「睡眠唤醒」和「先忙等」两种 |
| seccomp 通知 | 内核把被拦的调用直接转给监管进程（Linux 5.0+），以及加同步唤醒标志（6.6+） |
| ptrace 拦截 | UML 的老办法 PTRACE_SYSEMU（arm64 要 5.3+），以及没有它时的退路 |
| 进程交接 | 不经过拦截，两个进程来回一次的纯交接成本：睡眠唤醒 / 先忙等 / 纯忙等 |
| 缺页 | 原生、共享内存（memfd）、SIGSEGV 信号处理、userfaultfd 四种，每页 |
| 映射 | mmap/munmap、mprotect、把共享内存的一页映射到固定地址（虚拟机内存换页的基本动作） |
| 纯计算 | 校验用：各轮应几乎一样，差得多说明手机升降频了，这次数据不可信 |

方法：两个进程绑在频率最高的两个核上；所有项目**交替**测（每一轮把所有项目各测一次，共 7 轮），
取中位数，避免一项测完再测下一项时手机温度、频率已经变了。

还会顺带报告：内核版本、页大小、CPU 特性（PAC/SVE/MTE）、`/dev/kvm` 能不能打开、memfd、userfaultfd、用户命名空间是否可用。

## 用法

- **手机上**：安装 `vmbench-*.apk`，打开点「开始测试」，约一分钟，测完点「分享」把结果发回来。
- **命令行**（adb 或 Termux）：`vmbench [轮数] [-v]`，`-v` 会在出错时显示卡在哪一项。

## 编译

```sh
# 电脑上（Linux/macOS，需要 Android SDK + NDK 30.0.16248370）
cd bench/android && ./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk

# 只编命令行版
clang -O2 -o vmbench native/vmbench.c -lpthread                       # 本机（x86_64 / arm64 Linux）
$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android23-clang -O2 -fPIE -pie -o vmbench native/vmbench.c
```

## 已验证

- x86_64 Linux（云端虚拟机）：全部项目跑通。
- arm64 Linux 6.8（QEMU 全系统模拟，`-cpu max`，带 PAC/SVE）：全部项目跑通，验证 arm64 专用的寄存器处理
  （SIGSYS 里改 x0、ptrace 读写 x8/x0）。模拟器里的时间没有参考价值，只证明程序对。
- arm64 下 `-q` 快速模式 20 项全部跑通（seccomp 通知在模拟器里太慢，正常次数会被看门狗判超时，所以看门狗改成「5 秒没进展才算卡住」）。
- 真机：等测试结果。
