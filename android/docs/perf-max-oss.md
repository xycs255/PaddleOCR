# 性能提升调研综合（SYNTHESIS）

日期：2026-12-15。输入：六份研究笔记（a-syscall、b-gpu、c-emu-android-apps、d-vm-perf、e-hw-virt、f-measure）加仓库文档 roadmap.md、native-parity.md（gpu-all-versions.md、gpu-passthrough.md 只按 native-parity / roadmap 的引用核对，没有逐段通读；它们合计约 290 KB，本文不对其细节负责）。
证据等级：[已验证] = 本文作者亲自 WebFetch 了一手页面；[研究员] = 只有研究员笔记，未复核；[snippet] = 研究员只看到搜索摘要；[推] = 估算。所有收益数字都**没有**在本项目 cohost 快速模式的手机上测过。

---

## 1. 结论（直接回答）

**问：怎样把性能提到最大？开源项目有帮助吗？**

答：有帮助，但帮助的形态不是「引入一个库就变快」，而是三类：

1. **照搬技术、几乎不引入代码**（最划算）：
   - 把 Android 的预编译 ART 产物（speed-profile 的 odex / vdex / art）和 zygote USAP 池做进镜像，直接打冷启动和安装这两个最大的慢项（1.8–2.9x 的主因，[推]）。
   - 在宿主侧用 ADPF 性能提示会话（Android 平台 API，无许可证问题）去抬频、减少唤醒后的升频延迟。
   - 宿主侧用 Swappy 思路（Choreographer 驱动 vsync、固定交换间隔、限制在途帧）改善画面平滑度。
   - 放开 HWCAP2、-O2、关 AUDITSYSCALL（项目文档已列为免费项）。
2. **可复用的许可证干净的代码**：
   - svc-hook（Apache-2.0，[已验证]）和 gVisor systrap（Apache-2.0，Go，只能读不能抄）：用来**审计**现有 svc 改写，不是替换。
   - libadrenotools（BSD-2-Clause，[已验证]）+ Mesa Turnip（MIT，[研究员]）：宿主侧可选开源 Adreno 驱动，用来绕开厂商驱动差异，是 GPU 路线的后备。
   - google/benchmark（Apache-2.0）：M0 基准的工具。
3. **只能当参考**：Firecracker / gVisor 的快照恢复设计（MAP_PRIVATE 映射内存文件 [已验证]）、virglrenderer msm native context（协议样板）、AVF/crosvm（本机基本用不上）。

**没有任何现成开源项目能直接解决本项目最难的三项**（同址内核本身、稀疏首次触页的 EL0 页表限制、kgsl 转发）：这些要自己做，开源项目只提供设计参照和风险对冲。同址设计（内核在同进程）从结构上比所有调研到的外部拦截项目（zpoline / svc-hook / ASC-Hook / Proroot）更靠近底层。**注意**：M1 的 26 ns 只是「钩到跳板就返回」，不是系统调用成本；现状整条路径仍是 2.65 µs（SIGSYS，约 12x，native-parity.md 第 56、96、289 行），svc 改写后的 0.1–0.3 µs 只是推算、没有手机值。因此入口改写（svc 改写 + 懒改写）当时仍是路线图上的未完成项（v128 写成了补丁 0081，默认关，没在设备上跑过，见 [cohost.md](cohost.md) 第 15 节），不能说入口已不是瓶颈；调研到的开源项目能提供的是正确性审计与技术参照，而不是新的速度来源。（复核修正）

**最大性能的现实路径**：先量（M0 + 宿主 simpleperf），再按「成本低且可测」的顺序做 P0，最后做三个大件（快照恢复、kgsl 直通、缺页合并/mTHP）。仓库自己的估计是：路线图做完约 1.3–1.45x，再加额外几项中位可到 1.1–1.25x（native-parity.md §0，[推]，无 cohost 手机实测，模型方差约 60% 来自「场景组成」猜测）。本文不改这个判断，也没有任何外部来源能把它推到 1.0x。

---

## 2. 开源项目表

许可证列里标「已验」表示本文亲自读了仓库页面。

| 项目 | URL | 许可证 | 怎么用 | 预估收益 | 工作量 | 风险 |
|---|---|---|---|---|---|---|
| svc-hook（arm64 svc 改写） | https://github.com/retrage/svc-hook | Apache-2.0（已验）；支持 arm64 Linux/Android（已验）；每个 svc 一个带站点地址的 trampoline，b 指令可达范围约 ±128 MB（已验） | 复用代码/审计对照：对照现有 cohost 改写的 lr 处理、站点内/共享 trampoline、可达范围、多线程补丁竞争、icache 同步 | 正确性与覆盖；速度几乎无新增（已有 26 ns） | 2–3 天 | 低 |
| lazypoline / secpoline | https://github.com/lazypoline/lazypoline | MIT（页面标注，复核再次确认；条款全文未见）；架构未说明，要求内核 ≥5.11 SUD（已验）。arm64 支持**未验证** | 抄技术：首次命中的未知 svc 站点用慢路径（现有 SIGSYS）陷入后就地改写，解决 ART JIT / 晚映射库 | 覆盖面；每次系统调用节省只有几 ns | 1–2 周 | 中（多线程改写竞争、W^X） |
| gVisor systrap / usertrap | https://github.com/google/gvisor/tree/master/pkg/sentry/platform/systrap | Apache-2.0（研究员，仓库公知）；Go，不可直接复用。systrap 目录有 arm64 文件（已验，推断自文件名）；usertrap 目录里有没有 arm64 文件**未能验证**（研究员称有 usertrap_arm64.go，本文看不到目录内容） | 只读：共享内存交接 + 自旋再 futex 的策略，对照 2000 次 yield 自旋 | 唤醒延迟，未证 | 读 2–3 天，试 1 周 | 低 |
| ASC-Hook | https://arxiv.org/html/2412.05784v4 | 未知（论文，未找到仓库） | 灵感：lr 保存与不对齐目标的技巧 | 不适用于速度 | 0.5 天 | 论文数字未验 |
| zpoline | https://github.com/yasukata/zpoline | Apache-2.0（已验）；README 称假定 Linux x86-64（已验） | x86 only，仅灵感 | 无 | n/a | 不适用 |
| Syscall User Dispatch | https://github.com/torvalds/linux/blob/master/Documentation/admin-guide/syscall-user-dispatch.rst | GPL-2.0（内核） | 仅可能当慢路径；arm64 支持未验证；信号路径本来就慢 | 无 | 低（先测有无） | 不推荐 |
| Mesa Turnip / freedreno | https://docs.mesa3d.org/drivers/freedreno.html（研究员不可达） | MIT（[研究员]，未复核） | 宿主侧 Vulkan ICD（经 libadrenotools）或客户机 D2 路线；Adreno 8xx 上游在 Mesa 26.0（[snippet]，A830 一致性未确认） | 避免厂商驱动差异；GPU 帧时间未证 | 原型低到中，完整直通高 | A830 正确性未证 |
| libadrenotools | https://github.com/bylaws/libadrenotools | BSD-2-Clause（已验）；Android 9+，arm64（已验）；不 root 加载自定义 Adreno 驱动（已验）；是开发库，每个 App 自己集成（已验） | 复用代码 | 同上 | 低到中 | 低（许可证干净） |
| Banners-Turnip 构建包 | https://github.com/The412Banner/Banners-Turnip | GPL-3.0（[研究员]，本文未复核） | **不要**打包或抄其构建脚本；只取 Mesa 源码 | n/a | n/a | GPL-3.0 传染 |
| Winlator（及分支） | https://github.com/brunodev85/winlator | brunodev85/winlator 本仓库为 LGPL-2.1（已验）；c 笔记所说分支 winebox64 的 Apache-2.0 未核实，不要按分支条款复用 | 灵感：证明未 root 的 App 能直接开 kgsl 跑 Turnip | 降风险 | 读代码 | 许可证需先核实 |
| gfxstream | https://github.com/google/gfxstream | Apache-2.0（[研究员]） | 已在用；评估其 ring 传输（io_uring 风格）与 Vulkan 路径，同址内可做共享内存环加 futex 门铃 | 往返次数下降，量化未证（仓库自述 5.9 往返/帧，假设 x0.4） | 中 | 中 |
| ANGLE | https://github.com/google/angle | BSD-3（页面只链 LICENSE，未验） | 客户机 GLES→Vulkan（Cuttlefish 的 gfxstream_guest_angle 路线），顺带拿 GLES 3.2 | 减少 GLES 往返，未证 | 中到高（依赖 Vulkan 先开） | 中 |
| virglrenderer msm native context | https://gitlab.freedesktop.org/virgl/virglrenderer/-/merge_requests/693 | MIT（[研究员]，未验，站点不可达） | 只当 kgsl 转发器的协议样板（blob 资源、异步 fence、每上下文队列）；宿主要 msm DRM，我们是 kgsl，不能直接移植 | 降设计风险 | 读：低 | 站点不可达 |
| Venus / crosvm / rutabaga | https://docs.mesa3d.org/drivers/venus.html ; https://github.com/google/crosvm | MIT / BSD-3 | 不用：Venus 受同步限制，crosvm 要 hypervisor | 无 | n/a | 不推荐 |
| Firecracker 快照 | https://github.com/firecracker-microvm/firecracker/blob/main/docs/snapshotting/snapshot-support.md | Apache-2.0（[研究员]） | 抄设计：恢复时对内存文件做 MAP_PRIVATE 映射，写入走 COW（已验）；快照必须在客户机启动完成后拍；PRNG/唯一 ID 要自己重置（已验）；代码不可复用（KVM/Rust） | 冷启动 40–50 s 降到几秒，**未证** | 数周 | 高（cohost 状态分散在宿主线程/fd/futex） |
| gVisor checkpoint/restore | https://github.com/google/gvisor/blob/master/g3doc/user_guide/checkpoint_restore.md | Apache-2.0（[研究员]） | 最接近 UML 的参考：跳过零页、未压缩页文件可 mmap、后台恢复 | 同上 | 同上 | 同上 |
| REAP / FaaSnap | https://alphaxiv.org/abs/2101.09355 | 研究代码 | 技术：记录首次启动工作集，恢复时批量预取（[snippet]，3.7x 来自别的负载） | 缺页风暴的缓解，未证 | 中 | 中 |
| userfaultfd | https://github.com/torvalds/linux/blob/master/Documentation/admin-guide/mm/userfaultfd.rst | GPL-2.0（内核） | UFFD_USER_MODE_ONLY 对任何用户可用，只能截获用户态缺页；要截获内核缺页需 CAP_SYS_PTRACE 或 vm.unprivileged_userfaultfd=1，默认 0（已验） | 仅做快照预取时才需要 | 中 | Android 上 seccomp 是否放行 userfaultfd 未知 |
| CRIU / DMTCP | https://github.com/checkpoint-restore/criu | GPL-2.0 / LGPL | 不适用（要 ptrace/root；LD_PRELOAD 模型不合） | 无 | n/a | GPL |
| Linux THP / mTHP / 大 folio | https://github.com/torvalds/linux/blob/master/Documentation/admin-guide/mm/transhuge.rst | GPL-2.0（已是我们的内核） | 项目文档已有「HAVE_ARCH_TRANSPARENT_HUGEPAGE 桩」一项（native-parity.md 第 107 行，本文读到）。宿主 shmem THP 取决于手机配置，未知 | 页缓存/匿名连续 → 宿主 VMA 数下降（H5） | 3–5 天 | 与 COW/fork/回收交互 |
| EROFS 未压缩 + 直映 | https://github.com/torvalds/linux/blob/master/Documentation/filesystems/erofs.rst | GPL-2.0 | 用未压缩 EROFS 做只读系统镜像，宿主文件直映，少一层页缓存、免解压 CPU | 未证 | 1–3 天到 1 周 | 低到中 |
| ART 预编译 / 基线配置 / USAP 池 | https://source.android.com/docs/core/runtime/boot-image-profiles ; https://source.android.com/docs/core/runtime/zygote（均为 [snippet]） | Apache-2.0 | 复用配置，无代码：构建机上 speed-profile 编译，镜像内带 odex/vdex/art；开启 USAP 池 | 冷启动 15–40%（[snippet]/[研究员]，来自 Google 的一般数字，非本项目）；USAP 去掉 fork 出关键路径 | 1–2 天；USAP 数小时 | 低（prop 名要对照 AOSP 核实） |
| ADPF 性能提示 / 热余量 / 持续性能 | https://developer.android.com/games/optimize/adpf | Android 平台 API | 复用：给 vCPU/交接/渲染线程建一个 hint session 并上报实际耗时；热余量 ≥10 s 轮询以调节自旋 | 研究员估 5–30%，**纯估计** | 1–2 天 | OEM 电源 HAL 是否执行未知；原生基准里不绑核慢 4.3 倍（native-parity.md），要与 sched_setaffinity 对比 |
| Swappy / 帧节奏 | https://developer.android.com/games/sdk/frame-pacing | Apache-2.0（AGDK） | 技术：Choreographer 驱动、固定交换间隔、在途帧限 1–2 | 平滑度/延迟，不是吞吐 | 低到中 | 低 |
| Box64 / FEX | https://github.com/ptitSeb/box64 ; https://github.com/FEX-Emu/FEX | MIT | 不适用（客户机本就是 arm64）；仅 x86 App 支持时才相关；DynaCache 思路类比 ART 预编译 | 无 | n/a | n/a |
| Redroid / Cuttlefish / Waydroid | https://github.com/remote-android/redroid-doc | Apache-2.0 / 内核部分 GPL-2.0；Waydroid GPL-3.0（[研究员]） | 容器路线，不适用；仅提醒：客户机确认用 memfd 而非 ashmem | 极小 | 极小 | Waydroid 代码不可抄 |
| PRoot / Proroot | https://github.com/termux/proot ; https://github.com/termux/termux-app/issues/5245 | PRoot：研究员标 GPL-2.0+（未验）；Proroot 闭源 | 不适用；佐证「逐次外部拦截最贵」，与 cohost 方向一致 | 无 | n/a | GPL / 闭源 |
| AVF / crosvm / U-AVF | https://github.com/dt0-imsyu/U-AVF | U-AVF 页面不给条款，链了 LICENSE、LICENSE-APACHE-2.0.txt、LICENSE-UAVF.txt、LICENSE_SCOPE.md（已验，条款本身未读，复用前必须读） | 只借「不 root、两条 pm grant（MANAGE_VIRTUAL_MACHINE、USE_CUSTOM_VIRTUAL_MACHINE）（已验）」的探测办法；测试机是联发科平台的 Galaxy Tab S11（已验） | 本机基本无（见 §4） | 探测按钮数小时 | 本机固件大概率不放行 |
| DroidVM / sm8650-gunyah-avf / gunyah-on-sd-guide | https://github.com/droid-vm/droidvm ; https://github.com/KhanhNguyen9872/sm8650-gunyah-avf | DroidVM GPL-3.0 且要 root（已验）；sm8650 模块 GPL-2.0-only，要 root，称商用 hyp.mbn 在 EL2 拒绝非受保护 VM（已验） | 不适用，仅作「固件只放行受保护 VM」的证据 | 无 | n/a | GPL，传染 |
| 测量：google/benchmark | https://github.com/google/benchmark | Apache-2.0（已验） | 复用：M0 按钮的 harness | 可信倍数 | 小 | 低 |
| 测量：Perfetto | https://github.com/google/perfetto | Apache-2.0（[研究员]） | 复用：自定义 track event 打在交接/缺页/futex 唤醒处 | 看见唤醒链和 p99 | 中 | 未 root 的可抓范围未知 |
| 测量：simpleperf、FlameGraph | simpleperf：android.googlesource.com（不可达）；https://github.com/brendangregg/FlameGraph | simpleperf Apache-2.0；FlameGraph 许可证研究员未验 | 宿主侧 profile 整个 cohost 进程，内核在同一地址空间，用 UML ELF 符号化；只离线用 | 找真实热点，收益高 | 小到中 | 需要 profileable 构建 |
| 测量：lmbench / will-it-scale / stress-ng / sysbench | https://github.com/antonblanchard/will-it-scale | will-it-scale GPL-3.0（已验）；lmbench GPL-2.0、stress-ng GPL-2.0、sysbench GPL-2.0（[研究员]） | 只在开发机当外部对照，作为独立二进制，不嵌入发行包 | 对照倍数 | 小 | GPL，不进 App |

---

## 3. 行动计划（映射到项目已有阶段）

收益全部是估计；每项都写明「怎么量」。基线先用 M0（任务 #61）和 #67 的结果。

### P0：便宜且可量（建议先做，1–2 周）

| # | 事项 | 映射 | 预期 | 怎么量 |
|---|---|---|---|---|
| P0-1 | 先做测量底座：M0 按钮用自写 C 微基准（getpid、稀疏首触、fork+exit+wait、pipe/futex 乒乓、mmap/mprotect），同一静态二进制宿主/客户机各跑，报中位数和 P50/90/95/99、倍数；加客户机 `am start -W` 冷启动（N≥10）、`dumpsys gfxinfo framestats` 的固定 fling | 阶段 0 M0；C4 | 把 1.8–2.9x 的 [推] 换成实测 | 倍数表；同一场景宿主原生对比 |
| P0-2 | 宿主侧 simpleperf + FlameGraph 抓 cohost 进程里的冷启动和 fling，用 vmlinux 符号化 | 任务 #67 | 找到真实热点（自旋、缺页路径、交接） | 差分火焰图（宿主原生 vs 虚拟） |
| P0-3 | ART 预编译进镜像：构建机 speed-profile 编译，带 odex/vdex/art；安装时少 dexopt；开启 USAP 池并调 preload 列表 | C4/C5；对应冷启动、安装 | 冷启动 15–40%（外部一般数字）；USAP 省 fork（项目估 21–67 ms） | 冷启动 `am start -W`，安装耗时，前后对比 |
| P0-4 | ADPF hint session（一个会话包 vCPU/交接/渲染线程，上报实际耗时）；A/B 对比：无提示 / 提示 / sched_setaffinity | C4 | 研究员估 5–30%，**可能为 0**（OEM HAL） | 冷启动、fling 的 P50/P99，A/B/C 三组 |
| P0-5 | 免费配置：-O2、关 AUDITSYSCALL、逐位放行无新增状态的 HWCAP2、静态 LSE 变体；先在宿主 C 程序量 sdot/smmla、LL/SC 对 LSE（项目文档 X3/X4，各 0.3 人天） | native-parity.md 第 106 行 | 各约 1–3%（项目 [推]）；I8MM 对 int8 GEMM 可能更多 [未知] | 客户机里 AES/SHA/dot 微基准，对比宿主 |
| P0-6 | 手机端只读探针：AVF 特性/apex/`/dev/kvm`、`/dev/gunyah`、`/dev/gzvm`、两条权限级别、`shmem_enabled`、`vm.max_map_count`、`unprivileged_userfaultfd`、perf_event_paranoid | 阶段 3 之前的决策 | 把 §5 里一半的未知数变已知 | 一次运行的探针报告 |

### P1（2–6 周）

（v128：P1-1 的懒改写、P1-2 的「缺页顺带映射邻居」、P1-4 的有界自旋已写成默认关的开关，见 [cohost.md](cohost.md) 第 15 节；没在设备上跑过。对照审计、`MAP_POPULATE`、按需放大、覆盖 JIT 代码都没做。）

| # | 事项 | 映射 | 预期 | 怎么量 |
|---|---|---|---|---|
| P1-1 | svc 改写审计（对照 svc-hook、gVisor usertrap 若可见）：lr、可达范围、trampoline 共享与否、补丁竞争、icache 同步；加「首次命中即改写」兜底（lazypoline 思路），覆盖 ART JIT/晚映射代码 | C5 | 覆盖面；速度小 | 统计「走慢路径的 svc 次数/秒」 |
| P1-2 | 缺页：相邻 PTE 合并成一次 `mmap(MAP_POPULATE)`、宿主 fault-around、按需放大（64 KB→256 KB）；先跑项目的 X2 实验 | C4/C5；native-parity.md 第 98 行 | 项目估文件页 35–63 µs→约 10 µs [推]；稀疏 4–5x 有结构性下限 | M0 缺页基准；VMA 数 |
| P1-3 | THP 桩（HAVE_ARCH_TRANSPARENT_HUGEPAGE）+ mTHP/大 folio，同时缓解 VMA 上限 H5 | 同上 | 研究员估 10–25%，**未证** | 缺页基准 + `/proc/<pid>/maps` 行数 |
| P1-4 | 自旋交接换成「有界 cacheline 自旋 + wfe/yield + futex」；读 gVisor sysmsg 源码作参考；与现有 2000 次 yield 对比 | 唤醒延迟 | 管道往返现状 243 µs vs 原生 65 µs（cohost.md 第 19 行表格，目标 <130 µs）；改善幅度未知 | pipe/futex 乒乓；功耗窗口（E4） |
| P1-5 | 帧节奏：宿主 Choreographer 驱动 guest vsync，固定交换间隔，在途帧限 1–2，fence 限流 | 阶段 1 图形（任务 #82） | 平滑度、p99；不是吞吐 | framestats 的 P95/P99、掉帧率 |
| P1-6 | gfxstream 往返统计，再决定是否换共享内存环 + futex 门铃，纯状态查询在客户机侧缓存 | G3 之前的过渡 | 仓库自述 x0.4 往返（假设），未证 | 每帧同步点计数 |
| P1-7 | 未压缩 EROFS 只读镜像 + 宿主文件直映 | 阶段 3 的 I/O 直通先行 | 未证 | 文件页缺页基准、冷启动 |

### P2（1–3 个月）

| # | 事项 | 映射 | 预期 | 怎么量 |
|---|---|---|---|---|
| P2-1 | kgsl 直通 G0–G5（项目已在做）：借 virglrenderer msm native context 的协议设计；Turnip + libadrenotools 当宿主后备驱动 | G3 | 项目估直通后 W3b 约 1.02，gfxstream 路线 1.25–1.30（native-parity.md 第 166 行） | 帧时间 P50/P99，GL 压力对比宿主原生 |
| P2-2 | ANGLE 路线拿 GLES 3.2 | 阶段 1 | 未证 | GLES 3.2 conformance + 往返数 |
| P2-3 | 热余量轮询调节自旋预算/帧率；20 分钟稳态 fps | 阶段 3 | 稳态，不是峰值 | 热降频 20 分钟 fps 比 ≥0.95（项目验收线） |

### 远景 / 赌注

- **启动快照恢复**（Firecracker/gVisor 设计 + REAP 预取）：上限最大（开机 40–50 s→几秒，**未证**），但 cohost 的宿主线程/fd/futex 状态很分散，需要一个静止点；建议先做「boot_completed 之后、单一固定配置」的可行性文档，不要承诺。
- **AVF/crosvm 作为其他设备的后端**：只对放行非受保护 VM 的机型有意义；本机多半不行。
- **宿主托管内存**（native-parity.md 把它列在「最佳」列，无原型）：不要在没有原型时计入计划。

---

## 4. 看起来诱人但是错的或被阻塞的

1. **GPL 代码进发行包**：DroidVM（GPL-3.0，已验）、sm8650-gunyah-avf（GPL-2.0-only，已验）、Banners-Turnip 构建包（GPL-3.0，研究员）、Waydroid（GPL-3.0，研究员）、will-it-scale（GPL-3.0，已验）、lmbench / stress-ng / sysbench（GPL-2.0，研究员）。这些只能当开发机上的外部二进制，不能嵌入发行 App。UML 内核本身已是 GPL-2.0，需要按 GPL 提供源码，这和上述项目是两回事。
2. **硬件虚拟化（KVM / AVF）当主路径**：权限不是墙（U-AVF 说两条 `pm grant` 即可，已验，但测试机是联发科平台），固件才是：sm8650 项目称商用 hyp.mbn 拒绝非受保护 VM（已验，机型是 SM8650，不是本机的 SM8750）。本机 SM8750 没有直接资料 [未知]；报道称第一台带 Linux 终端的骁龙机是 REDMAGIC 12 Pro（[snippet] 9to5google，未验）。在探针（P0-6）出结果前不要为 AVF 投入。即使放行，客户机也没有 Adreno 驱动，GPU 仍要走 gfxstream；项目自己估 AVF 的几何平均约 1.22x，对比路线图完成后 1.26x，净增很小。
3. **CRIU / DMTCP**：要 ptrace/root 或 LD_PRELOAD 模型，不适配「内核加客户机在同一宿主进程」。
4. **再引入新的拦截机制（zpoline / SUD / ptrace 类）**：26 ns 只是钩子到跳板，不是全路径；现状 2.65 µs 靠项目既有的 svc 改写计划降（P1-1），不需要换拦截机制，其余成本在内核侧工作和交接。（复核修正）SUD 是信号路径、arm64 支持未验证，LKL/Gramine/rump 解决的是别的问题。
5. **userfaultfd 当缺页加速**：未 root 只能截获用户态缺页（已验）；且是否被 Android seccomp 放行未知；项目文档里已有 uffd 相关 xfail。只有做「记录并预取」快照时才考虑。
6. **KSM、balloon 当速度手段**：balloon 只是内存压力保险；大量不相邻的丢弃会撑爆 VMA 数（Firecracker 文档，[研究员]），与我们已有的 H5 问题叠加。
7. **Venus 换 gfxstream**：同步受限，无明确收益（[snippet]）。
8. **把 ADPF 当银弹**：Google 建议不要自己设亲和性，但本项目实测不绑核慢约 4.3 倍，所以要实测，而不是照文档推论。
9. **不 root 做不到的**：快速模式下客户机内部隔离（EL0 没有 pkey）、Widevine L1、硬件 Keystore 证明、冷唤醒优于原机、`SCHED_FIFO`/uclamp 提升。严格 1.00x 不可能。
10. **许可证待核实后再复用**：Winlator（主仓库 LGPL-2.1 已验，分支未验）、U-AVF（自定义 LICENSE-UAVF）、lazypoline（MIT 来自页面标注，全文未见）、FlameGraph（研究员自述不确定）。

---

## 5. 需要手机端实测的开放问题

1. v114 cohost 快速模式下的真实倍数：冷启动、fling、安装、稀疏缺页、fork、管道往返。这是 native-parity.md 自己强调的缺口。
2. ADPF hint session 在这台 Android 16 / OEM HAL 上有没有效果；与 `sched_setaffinity`、不绑核三组对比（会话线程数上限也要查）。
3. 手机 `vm.max_map_count`（云端 65530，手机 [未知]）、`/sys/kernel/mm/transparent_hugepage/shmem_enabled` 与各 `hugepages-*kB` 设置、`unprivileged_userfaultfd`、`perf_event_paranoid`。
4. 本机 AVF 状态：`/dev/kvm`、`/dev/gunyah`、`/dev/gzvm` 的 ENOENT 还是 EACCES；两条权限的保护级别；pm grant 的确切报错；开发者选项里有没有 Linux 终端。
5. 宿主 simpleperf 在未 root 的 profileable 构建上能抓到什么（能否符号化同址内核）；Perfetto 在非 root 下的可抓范围。
6. `AT_HWCAP/HWCAP2` 放行后（先 I8MM/BF16/FRINT 等无新增状态位）对 ORT/XNNPACK/NCNN 的实际收益；LSE 静态构建收益。
7. 宿主 fork 值不值（项目 X1，一天内可定）；MAP_POPULATE 在宿主 shmem 写缺页上有没有预热收益（项目 X2）。
8. 宿主能不能 mmap 一份由 MAP_PRIVATE 打开的内存文件做客户机物理内存的初值（快照恢复的第一步可行性），以及 cohost 在 boot_completed 之后是否存在可冻结的静止点。
9. userfaultfd 在本 App 的 seccomp 下是否可用（UFFD_USER_MODE_ONLY）。
10. 稳态：20 分钟热降频下 fps 比（目标 ≥0.95）和整机功耗三窗口（E4）；自旋预算对功耗的影响。

---

## 附：本文自己核对的 10 条主张

| # | 主张 | 结果 |
|---|---|---|
| 1 | svc-hook：Apache-2.0、arm64、每站点 trampoline、b 指令可达范围 | 已验（https://github.com/retrage/svc-hook） |
| 2 | lazypoline：MIT、SUD 加改写、内核 ≥5.11 | 部分验证；MIT 全文未见；**arm64 支持未验证** |
| 3 | libadrenotools：BSD-2-Clause、Android 9+、arm64、不 root 载入 Turnip | 已验 |
| 4 | DroidVM：GPL-3.0、要 root、Gunyah/GenieZone/KVM | 已验 |
| 5 | sm8650-gunyah-avf：GPL-2.0-only、要 root、商用固件拒绝非受保护 VM | 已验（机型是 SM8650，不能直接推到本机 SM8750） |
| 6 | U-AVF：不 root、两条 pm grant、测试机为联发科平台的 Galaxy Tab S11 | 已验；许可证条款本身**未读到** |
| 7 | will-it-scale：GPL-3.0 | 已验（研究员所说 page_fault1 页面上看不到具体测试名，未验） |
| 8 | Firecracker：恢复时 MAP_PRIVATE 映射内存文件、写入走 COW；PRNG 复位提醒 | 已验 |
| 9 | userfaultfd：UFFD_USER_MODE_ONLY 任何用户可用；内核缺页需 CAP_SYS_PTRACE 或 vm.unprivileged_userfaultfd（默认 0） | 已验 |
| 10 | gVisor systrap 有 arm64 实现、usertrap 有 arm64 文件 | systrap 有 arm64 文件已验（来自文件名推断）；**usertrap_arm64.go 未能验证** |

未能验证、需要读者自己留意的：所有 ASC-Hook / X-Containers / REAP / FaaSnap 的数字（论文站点不可达，只有搜索摘要）；Mesa Turnip 对 Adreno 830 的一致性；ADPF 页面（复核时可打开 https://developer.android.com/games/optimize/adpf，列出 Thermal / Game Mode / Fixed Performance / Power Efficiency，摘要中未见 PerformanceHintManager 会话细节，Hint Session 的行为与收益仍待验证）；所有「收益」估计。

---

## 复核记录（复核者：对抗审查）

复核方式：WebFetch 重新抓取 svc-hook、libadrenotools、lazypoline、will-it-scale、zpoline、google/benchmark、winlator、ADPF 页面、Firecracker 快照文档、gVisor systrap 目录共 10 个页面；对照 android/docs 的 native-parity.md、cohost.md、roadmap.md。

**已确认无误**：svc-hook Apache-2.0 + arm64/Android + 每 svc 一个 trampoline + b 可达 -128MB..+128MB；libadrenotools BSD-2-Clause、Android 9+ arm64、无需 root；lazypoline MIT、内核 >=5.11（SUD），页面未提 arm64；will-it-scale GPL-3.0；Firecracker 恢复时 MAP_PRIVATE 映射内存文件、写入 COW；gVisor systrap 有 8 个 arm64 文件，usertrap 是子目录（内容未查）；native-parity.md 引用的第 98/106/107/166 行内容与正文相符；管道往返 65 vs 243 µs 见 cohost.md。

**本次修改**：
1. 修正 §1 与 §4 第 4 条：原文把 26 ns 当成系统调用成本、断言「入口不是瓶颈」，与 native-parity.md（26 ns 仅钩到跳板；现状 2.65 µs，svc 改写后 0.1–0.3 µs 仅为推算）矛盾，已改写。
2. Winlator：主仓库许可证核实为 LGPL-2.1，消除「冲突」；分支 Apache-2.0 说法保持未验。
3. zpoline 许可证与 x86-64 限制升为已验；google/benchmark 升为已验。
4. ADPF 页面实际可打开，更正「404」说法，并注明 Hint Session 细节仍未验。
5. 243 µs 的出处补为 cohost.md。

**可行性检查（不 root、无 KVM）**：所有 P0/P1/P2 项为客户机镜像/内核配置、宿主 App 内 API（ADPF、Choreographer、libadrenotools）、开发机工具，均不需要 root 或 KVM；AVF 仅作只读探针，与 native-parity.md §4.3 一致。注意：simpleperf/Perfetto 在未 root 下需 profileable/debuggable 构建；userfaultfd 与 THP 取决于手机配置；Turnip 在 Adreno 830 上未验证。

**仍未验证**：Mesa/Turnip 许可证与 A830 支持、virglrenderer MR、REAP/FaaSnap/ASC-Hook 数字、Firecracker/gVisor/crosvm 仓库许可证（页面未给出，靠公知）、FlameGraph/lmbench/stress-ng/sysbench 许可证、U-AVF 许可证条款、所有收益百分比、AOSP prop 名（USAP 等）、lazypoline 的 arm64 支持、usertrap 的 arm64 文件。
