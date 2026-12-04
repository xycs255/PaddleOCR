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

- **手机上**：安装 `vmbench-*.apk`。「机制测试」约一分钟；「启动虚拟机内核」把 Linux 内核当普通程序启动、
  进入最小系统并在虚拟机里再跑一遍 vmbench，约两三分钟。测完点「分享」把结果发回来。
- **命令行**（adb 或 Termux）：`vmbench [轮数] [-v]`，`-v` 会在出错时显示卡在哪一项。

## 编译

```sh
bench/uml/build.sh      # 先编用户态内核（安卓版 + 普通 Linux 版）和虚拟机磁盘，放进 App（约 10 分钟）
```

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

## 第 1 步第二部分：用户态内核

`uml/build.sh` 编译第三方的 arm64 UML 移植（[zalexdev/linux-um-arm64](https://github.com/zalexdev/linux-um-arm64)，
Linux 7.2-rc4，钉在提交 `32e5e10b81d8`），出两个版本：

- **安卓版** `libuml.so`：NDK clang + bionic，静态链接，8 MB，放进 App 的 native 库目录执行
- **普通 Linux 版** `linux-glibc`：在云端的 arm64 模拟机里测

虚拟机磁盘（32 MB ext4，压缩后 1.4 MB）：busybox + vmbench + 启动脚本 `uml/ginit`。

编译时改了两处参数（没改源码）：stub 的链接显式用 lld（否则 clang 会去找 GNU ld，不认 `--no-rosegment`）；
安卓版用 API 30 的头文件（`memfd_create` 从 API 30 才声明；静态链接，不影响在旧系统上运行）。

**已验证**：在云端 arm64 模拟机（QEMU，Linux 6.8 宿主）里，两个版本都能启动到用户态：
内核 7.2.0-rc4 当普通进程运行，挂载磁盘，busybox 执行启动脚本，vmbench 在虚拟机里运行（虚拟机页大小 16 KB、单 CPU）。

vmbench 在单 CPU 时会跳过忙等类项目（只有一个 CPU 时忙等只会空转到时钟中断，没有意义）。

## 真机结果

### 骁龙 8 至尊版（SM8750），Android 16，内核 6.6 GKI —— [原始数据](results/sm8750-android16-v1.tsv)

环境：没有 `/dev/kvm`、没有用户命名空间；seccomp 过滤器、seccomp 通知（含 6.6 的同步唤醒）、ptrace SYSEMU、
memfd、userfaultfd（仅用户态模式）都能用。数据很稳（纯计算各轮相差 0.5%）。

| | 中位数 | 结论 |
|---|---|---|
| 系统调用·原生 | 183 ns | 基准（安卓 App 自带的 seccomp 过滤器已经算在里面） |
| seccomp 陷入（本进程处理） | 1.38 µs | 拦截本身的代价，约原生 7.5 倍 |
| 两核交接·纯忙等 | 171 ns | 跨核交接极快 |
| 两核交接·睡眠唤醒 | 34 µs | **睡下再叫醒非常慢**（大核从深睡唤醒） |
| seccomp 通知 / ptrace | 37–40 µs | 都要经过一次睡眠唤醒，慢 |
| 缺页：原生 / 共享内存 / SIGSEGV / userfaultfd | 1.7 / 2.3 / 4.7 / 14 µs | SIGSEGV 比 userfaultfd 快 3 倍 |
| 固定地址映射一页 | 2.7 µs | 虚拟机内存换页的基本动作，偏贵 |

**定下来的设计**：

1. 拦截用 **seccomp 陷入**（SIGSYS），不用 seccomp 通知和 ptrace——后两者每次都要睡眠唤醒，慢 20 倍以上。
2. 交给内核进程用**共享内存 + 先忙等再睡**。预期一次虚拟机系统调用约 1.4 + 0.2 ≈ **1.6 µs**（原生的 9 倍左右）；
   第 1 版测出 9.8 µs，是测试程序的忙等预算按次数算、在这颗 CPU 上太短（约 1 µs 就睡了），第 2 版改为按时间 50 µs。
   忙等费电，正式实现要按负载自适应：虚拟机忙时一直转，闲时很快睡下。
3. 缺页用 **SIGSEGV + 批量映射**（一次缺页多映射几页），不用 userfaultfd。
4. 这台手机没有 KVM，「硬件虚拟化模式」只能留给有 `/dev/kvm` 的设备（个别 Pixel 等）。

### 在这台手机的 App 里启动用户态内核 —— [原始数据](results/sm8750-android16-guest-v3.tsv)

**能启动**：普通 App 权限下，Linux 7.2 内核当普通进程运行，0.5 秒进入虚拟机用户态，seccomp 拦截模式，
安卓的 SELinux 和 App 自带的 seccomp 过滤器都没有拦它。启动、在虚拟机里跑完测试、关机，一共 5.6 秒。

虚拟机里的成本（取「最快」，因为这次频率不稳）：

| | 虚拟机里 | 手机原生 | 倍数 | 说明 |
|---|---|---|---|---|
| 系统调用 | 2.6 µs | 0.18 µs | 14× | 和第三方作者在骁龙 870 上测的 App 内 1.9 µs 同一量级 |
| 缺页（每 KB） | 0.24 µs | 0.42 µs | 更快 | 虚拟机一次缺页多映射几页（16 KB 页 + 预取） |
| mmap+munmap | 67 µs | 2.9 µs | 23× | **内存映射类操作是最大的瓶颈**：每次都要同步到宿主地址空间 |
| mprotect | 46 µs | 1.8 µs | 25× | 同上；安卓的 ART（GC、JIT）大量用这两种调用 |

虚拟机里的 seccomp、seccomp 通知也都能用——安卓的 zygote 要给每个 App 装 seccomp 过滤器，这一点是必需的。
虚拟机里的 PTRACE_SYSEMU 不支持（只影响虚拟机里调试器之类的程序，不影响启动安卓）。

**发现的问题**：用户态内核把虚拟机内存放在临时目录的文件里，安卓 App 没有可写的 tmpfs，
只能放在缓存目录（f2fs 闪存）——脏页会写回闪存，费寿命、性能也跟着抖。
补丁 [`uml/patches/0001-um-guest-memory-in-memfd.patch`](uml/patches/0001-um-guest-memory-in-memfd.patch) 改为用 memfd（纯内存）。

**第 2 步的重点**因此定为：降低虚拟机里 mmap/mprotect/缺页的成本（批量同步到宿主、减少 stub 往返），其次是系统调用本身。

**App 版本 4**（[原始数据](results/sm8750-android16-guest-v4.tsv)）：memfd 补丁生效，启动到用户态 0.3 秒。
但虚拟机里的纯计算从 1.5 ns 变成 6.5 ns——虚拟机进程没绑核，被放在低频状态，所有数字跟着慢了约 4 倍，这次不能和上次比。
虚拟机进程频繁睡眠唤醒，调度器和调频器不会主动把它放到大核、升频。
App 版本 5 改为经 `vmbench --run-pinned` 启动内核：先绑到频率最高的两个核，再 exec（子进程继承）。
正式产品同样需要（绑核，或用安卓的 PerformanceHintManager 告诉系统这是要性能的工作）。

**App 版本 5**（[原始数据](results/sm8750-android16-guest-v5.tsv)，memfd + 绑核）：启动到用户态 **0.2 秒**。取「最快」：

| | 虚拟机里 | 手机原生 | 倍数 |
|---|---|---|---|
| 系统调用（getppid） | **0.95 µs** | 0.18 µs | **5.2×** |
| 缺页（每 KB） | 0.30 µs | 0.42 µs | 更快 |
| mmap+munmap | 2.5 µs（中位数 78 µs） | 2.9 µs | 最好时持平，但偶尔极慢 |
| mprotect | 10 µs | 1.8 µs | 5.7× |
| fork / fork+exec | 0.5 / 1.1 ms | 待测 | |

结论：**第 1 步完成**——普通 App 里能启动用户态内核，系统调用约原生 5 倍，比第三方作者在骁龙 870 上 App 内测的 1.9 µs 还快。
剩下的问题是「中位数远大于最快值」：同一项时快时慢，mmap 差 30 倍。原因待查（调频、宿主地址空间同步偶尔要整体刷新等），放到性能优化里做。
