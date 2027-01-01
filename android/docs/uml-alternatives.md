# 结论：有没有比 UML（cohost）更优秀的开源项目？

日期：2026-12-15。依据：三份调研（kernels.md、sandboxes.md、android-no-root.md）加上本轮对 9 条关键说法的原页复核。
本会话网络白名单很窄（linaro.org、fuchsia.dev、gvisor.dev 等打不开），所以一部分结论仍只有二手摘要，下面逐条标明。

> **更正（2027-01-01）**：下面凡是说 gVisor 开不了安卓、没有宿主 binder 就跑不了安卓的，过时了。gVisor 的一个分支（gvx）把安卓 16 开到了桌面，不过是在 Windows 上用硬件虚拟化，不加载内核模块、不执行 SELinux 策略；aospvm 自述在没 root 的三星 S24 上共用手机内核、用户态自己写 binder，把安卓 13 开到了桌面，还不稳，也没有第三方复现。没有自己的内核也不等于完全没有 KernelSU：应用层的 root 可以有，没有的是 KPM、.ko、换内核和真的 SELinux。结论不变：既要自己的真内核，又不 root、不解锁、不换手机，还是同址 UML。
>
> **新内核的定稿**：让真 Linux 只管规矩（文件、权限、binder、KernelSU、模块），应用的内存和 fork 还给手机内核，方向对；但开一个应用只省约 6–35 毫秒，稳定滑动基本没有好处（都是算的，没在手机上量过），所以现在不开工。

## 1. 直接回答

**没有。在你们的硬约束下（无 KVM、无 root、untrusted_app + seccomp、不能 ptrace 非子进程、客户机要真 Linux 内核的 binder / SELinux / cgroups / eBPF、zygote 重 fork），没有找到任何开源项目整体上比 UML cohost 更好。**

原因按路线分类：

1. **复用宿主内核的**（redroid、Waydroid、Anbox、Lindroid、proot、VirtualApp）：速度是原生，但需要宿主 binder 模块、特权容器、root 或 namespace，untrusted_app 里一个都拿不到；VirtualApp 一类根本没有客户机内核，跑不了 GSI。
2. **自带 Linux ABI 的用户态内核**（gVisor、Starnix、LKL、nommu UML）：gVisor 能开安卓（见上面的更正），但不执行 SELinux 策略、eBPF 只装不跑、不能加载内核模块；Starnix 要 Zircon；LKL 官方 FAQ 自述「没有用户/内核分离」（已复核）；nommu UML 是 x86_64 专用且无 MMU。
3. **要 hypervisor 的**（Asterinas、Unikraft、OSv、Kerla、AVF、Firecracker、crosvm）：Asterinas 页面明写「运行结果是一台跑 Asterinas 内核的 VM」（已复核）；AVF 在骁龙 8 Elite 上被固件挡住，不是权限问题（已复核，见下）。
4. **QEMU TCG**：唯一同样满足约束且语义最完整的对手，但整体慢 5–20 倍（项目自述 / Linaro 摘要，x86 宿主数据，没有手机数据），只能当兜底。

**什么情况下答案会变成「有」：**
- 机型放宽：在 Pixel（Tensor）、Exynos 2500、天玑 9400 这些放行非受保护 VM 的机型上，AVF 自定义 VM（EL1 客户机内核）原理上更快，应作为第二后端，不是替代。
- 需求放宽：如果产品只要求「隔离运行若干 Android App」而不是「完整 GSI 客户机」，VirtualApp 式应用级虚拟化是量级更快的架构（但商业授权，GitHub 代码 2017-12 停更，不能当开源复用）。
- 拿到 root：redroid / Waydroid / DroidVM 才可用。

**一条对你们有利的外部证据（已复核）：** `zalexdev/linux-um-arm64` 的 README 称在 Galaxy S26 Ultra（Android 16，宿主内核 6.12.30）上跑通，作者另写有 Poco F3（Android 15，宿主内核 4.19，无 PTRACE_SYSEMU）。这说明「UML arm64 在 Android 16 的应用沙箱里能跑」不是只有我们一家。它不是替代品，是同血缘的前驱。

## 2. 最佳 6 个候选对比

| # | 候选 | 许可 | 维护（已验证部分） | 无 KVM、无 root | 原样 Android 用户态 | 性能（相对 UML） | 判决 |
|---|---|---|---|---|---|---|---|
| 1 | zalexdev/linux-um-arm64（UML arm64 移植，7.2-rc4 之上 38 个提交） | GPL-2.0 | 作者原话「I am not maintaining this」（已复核）；最后提交日期未验证 | 能（S26U Android 16、Poco F3 实测，README） | README 只报告 Alpine / Debian / Docker，未报告 Android 客户机 | seccomp 模式 syscall 约 2.0 µs（原生 0.079，约 25 倍）；缺页 10.9 µs/16K 页（原生 1.652 µs/4K 页，口径不同）；fork+exec 1177 µs（原生 3196，该基准的原生口径可疑）。与我们的 16x/6x/31x 口径不同，不能直接比大小 | 同血缘基线，不是更优替代 |
| 2 | 主线 UML SECCOMP 模式（Berg） | GPL-2.0 | 2025-06-05 Torvalds 合并 `uml-for-linux-6.16-rc1`（已由搜索结果核实合并存在，提交列表未逐条核对）；主线主要测 x86 | 能 | 内核是真 Linux | 无可用绝对数字；作者称省的主要是缺页上下文切换（摘要） | 我们的前提，不是替代；要对照主线避免重复造轮子 |
| 3 | QEMU TCG 全系统（Podroid 默认后端、Termux 方案） | GPL-2.0 | 活跃（QEMU）；Podroid 489 次提交，日期未验证 | 能（Podroid README：rootless，已复核） | 能（完整 VM，binder / SELinux 原样可用） | 整体慢 5–20 倍，Linaro 摘要 Android 约 10 倍、`-smp 4` 约 9 倍启动开销（x86 宿主）。**注意：复核发现 Podroid 页面没有任何 TCG 数字**，那条「5–20 倍」不是它的 README 说的 | worse，可作兜底后端 |
| 4 | AVF 非受保护自定义 VM（crosvm + pKVM/Gunyah）；U-AVF 为无 root 实例 | crosvm BSD-3；AVF Apache-2.0（后者未复核）；U-AVF 条款未读 | U-AVF 61 次提交，日期未验证 | U-AVF 称无 root，两条 `pm grant`（已复核），但只在联发科 Galaxy Tab S11 测过 | 理论能（EL1 内核），没有已验证的开源 GSI 成品 | 理论接近原生，**没有任何骁龙实测**；U-AVF 的图形是软件渲染（Ubuntu 20–30 FPS，Windows 10–15 FPS） | 本机（骁龙 8 Elite）被固件挡，not applicable；放行机型上 better |
| 5 | gVisor（systrap） | Apache-2.0 | 14,343 次提交，日期未验证；termux 有人 2026-06 报告打补丁、去掉沙箱后能在 Android 跑（已复核，无性能数字、无平台信息） | 不能按设计运行 | 无证据；SELinux / eBPF / cgroup 凭记忆缺失 | arm64 上 systrap 的「改写 syscall」优化据称只有 x86（摘要）；结构上与我们的安全模式同类，不优于 cohost | worse / not applicable |
| 6 | LKL（Linux Kernel Library） | 页面未显示许可名，应为 GPL-2.0（未复核） | 提交总数约 140 万，提交列表显示 2026-12 仍活跃（调研文件读到，本轮页面抽取未显示日期） | 能（它是库） | 不能：FAQ 自述无用户/内核分离；支持的宿主为 POSIX 与 Windows，未列 arm64（已复核） | 用途不同，不可比 | not applicable |

另有 Asterinas、Starnix、nommu UML + zpoline、DroidVM、Podroid UML 后端等，见各调研文件，均为 not applicable 或仅作参照。

## 3. 值得借鉴到我们 UML 里的东西（技术与许可）

按价值排序。「已核」指本会话读过原页；其余为调研文件摘要，动手前要自己读源码和许可。

1. **同机 A/B 基线：`zalexdev/linux-um-arm64`（GPL-2.0，已核）。** 我们的内核本来就是 GPL-2.0，补丁可以对照甚至合并。具体可看的坑（已核）：无 `PTRACE_SYSEMU` 宿主的回退路径、16K 页下 rss-counter `BUG`、vDSO 时间「写了没合并」、无 cpuset（UML 单处理器）。对应我们 C0/C1 清单里的同类项。
2. **SIGSYS / seccomp 作为兜底、svc 改写作为快路径：nommu UML + zpoline（GPL-2.0 内核补丁；zpoline 本体许可未核实）与 lazypoline（许可未核实）。** zpoline 是 x86_64 专用，我们要做的是 arm64 的 `svc` 改写，思路已在 native-parity.md §2.2（v128 已写成补丁 0081，默认关，没在设备上跑过）。借的是蹦床页设计与「改写后的失败回退」，不是代码。
3. **Starnix restricted mode（RFC-0261，许可凭记忆为 BSD 风格，未核实，且 fuchsia.dev 本会话打不开）：** 同进程内「私有下半地址空间 + 共享上半」「syscall / 异常时切回内核」「kick」。与 cohost.md 同构，用来对照信号、跨线程 kick、地址空间切分的设计。只借设计，不借代码。
4. **gVisor systrap（Apache-2.0，已核）：** 桩进程交接、共享上下文页、futex 唤醒链。对应我们 syscall 路径里 52 µs 除交接外的 50 µs 排查（任务 #67）。只读设计，Apache-2.0 允许借代码，但语言是 Go，实际只能借思路。
5. **Linaro 的 TCG 调参（QEMU GPL-2.0，原文未读，摘要）：** `pauth=off`、`thread=multi`、`-cpu max`、4 vCPU。仅在做 TCG 兜底时用。
6. **Podroid 的 UML 后端（GPL-2.0，README 已核：experimental、opt-in、无 USB 直通、rootless）：** 唯一看到的另一个「未 root Android App 里放 UML」的产品。只读它的内核配置与 seccomp 处理；GPL-2.0 与我们内核同许可，但 App 层代码要看我们 App 的许可后再决定是否复制。**本轮没有读它的源码，不下判断。**
7. **不要借：** DroidVM（GPL-3.0，要 root）、VirtualApp（商业授权）、Proroot（闭源）。

## 4. 值得做原型实验的一到两项

### 实验 A：同机对照 `zalexdev/linux-um-arm64`（推荐，最便宜且能直接回答「我们比最近同类好多少」）

- 成本：约 0.5 到 1 天。拉源码（GPL-2.0）、在本机一加 PJZ110 上用与我们同样的 4K 页、同一 initrd、同一 App 壳构建运行。
- 怎么量：
  - 同一台手机、同一 busybox / 静态二进制 + bionic 二进制两套，同一基准程序（getppid、openat、4K 缺页、fork+exec、exec）。
  - 与我们的 cohost 内核**交替运行**，每个基准至少 10 轮，报告中位数与 p95，记录宿主温度与频率状态。
  - 一定要把「原生」在同一程序里量，统一口径：缺页按 4K 对 4K（对方 README 自己警告 16K 与 4K 不可比）；fork+exec 要用同一个被执行二进制（对方 README 里客户机 1177 µs 小于原生 3196 µs，说明口径异常，不能照搬）。
  - 通过标准：我们 cohost 的 syscall、缺页、fork 三项倍数不比它差；同时验证它在 Android 16 下的 seccomp 路径是否被我们没踩过的 SELinux 规则影响。

### 实验 B：只读 AVF 探针（第二后端的可行性开关，约 1 小时）

- 成本：约 1 小时写探针 + 1 次 adb。native-parity.md §4.3 已设计，本次没人做过，PJZ110 目前是「零资料」。
- 怎么量：输出四档之一。
  - 读 `ro.boot.hypervisor.*`；`stat /dev/kvm /dev/gunyah /apex/com.android.virt`（区分 ENOENT 与 EACCES）；`pm list features` 中是否有 virtualization framework 条目。
  - 在 adb 下对自己的测试 App 执行 `pm grant ... MANAGE_VIRTUAL_MACHINE` 与 `USE_CUSTOM_VIRTUAL_MACHINE`（U-AVF 同样做法，但它只在联发科上测过），然后尝试创建一个非受保护自定义 VM。
  - 分档：`AVF_ABSENT`、`AVF_PROTECTED_ONLY`、`AVF_CUSTOM_OK`、`UNKNOWN`。
- 预期（推测）：骁龙 8 Elite 多半落在 `AVF_PROTECTED_ONLY` 或 `AVF_ABSENT`。证据（已复核）：一加 15（同为 8 Elite 世代）上 `Failed to start VM: No such device (errno=19)`、`gunyah: RM rejected message 56000004`，作者结论「appears to be an OEM policy restriction」（只是假设，不是确证）；骁龙 8 Gen 3 的 README 写商用 `hyp.mbn` 在 EL2 拒绝非受保护 VM。
- 若落在 `AVF_CUSTOM_OK`：再评估作为第二后端（周级工程量），还要先解决客户机拿不到 Adreno 驱动，只能 virtio-gpu 或 gfxstream；U-AVF 的 20–30 FPS 软件渲染数字是警示。

QEMU TCG 兜底不建议现在做原型：没有手机上的数据，值得做时再按 Linaro 调参量一次 zygote 冷启动即可。

## 5. 依然不可能（在当前约束下）

1. **在 untrusted_app 里拿到硬件虚拟化**：没有 `/dev/kvm`；骁龙 8 Elite 固件只放行受保护 VM，受保护 VM 只接受系统签名内核（已复核的证据来自一加 15 与红魔 9 Pro+，不是 PJZ110 本机）。受保护 VM + 自带内核（polygraphene）需要 root 和解锁，且 virtio-gpu 不工作（已读调研原页）。
2. **redroid / Waydroid 那样直接用宿主内核的 binder、namespace、cgroup**：untrusted_app 里拿不到。在应用里自己写一个 binder 顶替是另一条路，有人做出来了，见开头的更正。
3. **同时拿到「真 Linux 内核语义」和「原生速度」**：UML 的 syscall 必须经过内核入口，cohost 把代价压到进程内交接，但不可能回到 1.0x；要等到 svc 改写（v128 写了，默认关，没实测）+ 内联快路径才有机会，仍是倍数级而不是原生。
4. **VirtualApp 式拿到 Android 14/15/16 版本维度、客户机 SELinux、eBPF、KernelSU 的内核模块**：没有自己的内核，KPM、.ko、真 SELinux 都没有；应用层的 root 可以有。
5. **Starnix / LKL 起 Android init**：缺必要的内核接口，或运行前提不满足。
6. **在本机直接调用真实 Adreno 驱动做客户机 GPU**：只能 gfxstream（API 转发）或 kgsl 转发；Winlator 说明应用能打开 `/dev/kgsl-3d0` 跑 Turnip（调研记录，我没有独立验证）。

## 6. 本次复核记录（抽查 9 条）

| 说法 | 结果 |
|---|---|
| zalexdev 基于 7.2-rc4、38 个提交、作者不维护、GPL-2.0、Poco F3 与 S26 Ultra、性能表 | 一致。补充：README 没有给出 ptrace 的实测，「约 5 倍」只是一句话；它的 Android 是宿主而非客户机 |
| DroidVM #70：一加 15、ENODEV、RM rejected 56000004、2026-09-27 开、10-09 关 | 一致。作者原话是假设「appears to be an OEM policy restriction」 |
| sm8650-gunyah-avf：固件拒绝非受保护 VM、需 root 管理器、GPL-2.0-only | 一致 |
| U-AVF：无 root、两条 `pm grant`、仅 Galaxy Tab S11（MediaTek）测试、FPS | 一致。补充：命令里的包名 `com.example.winavf` 看起来是占位符 |
| Podroid：三后端、UML 是 experimental opt-in、rootless、GPL-2.0 | 一致；**但页面没有任何 TCG 性能说法**，调研里「项目自述 5–20 倍」应降级为未核实 |
| LKL：FAQ 无用户/内核分离；宿主 POSIX 与 Windows；arm64 未列；许可名页面不显示 | 一致；多进程是否支持页面没说 |
| Asterinas 0.19.0（2026-10-13）、x86-64 Tier 1、ARM64 Tier 2、240+ syscalls、MPL-2.0、跑在 VM 里、无 Android 说法 | 一致 |
| gVisor 在 Android：termux issue 30118，2026-06 报告 | 一致：去掉沙箱、没有平台信息和性能数字 |
| UML SECCOMP 模式合入 6.16 | 搜索结果核实：2025-06-05 合并 `uml-for-linux-6.16-rc1`，含「start adding seccomp-based process handling」；未逐条核对提交列表 |

**仍未能核实：** Linaro 的 TCG 数字（linaro.org 打不开）、Starnix RFC-0261 原文（fuchsia.dev）、gVisor systrap 博客与 gvisor-users 线程（gvisor.dev、groups.google.com）、nommu UML v14 说明、所有项目的最后提交日期（GitHub 页面不显示、`gh api` 403）。若要补，需要把这些域名加入会话网络白名单。
