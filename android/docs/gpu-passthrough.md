# GPU 直通（kgsl）设计

状态：设计 + **G0A 子集已实现，并在用户手机（OnePlus PJZ110，Android 16，内核 6.6.89，Adreno 830）上跑过一次（v113，2026-12-13）：判决 PASSTHROUGH_CANDIDATE**，数字见 14.7.1；G0B 的精确定义见 14.8（**已实现，v114 在用户手机上跑过一次：`PASSTHROUGH_CANDIDATE`，`g0b=PASS`，G0 门槛的硬项全部满足；数字、评审与 PERFCOUNTER 规则决定见 14.7.2**；实现与 14.8 有出入的地方见 14.8.9）。**G2（内核转发最小闭环）2026-12-13 起进行中，范围见 13.1**；G1、G3 之后都没有一行实现。云端环境不能开机（用户禁止云端测试，内核只做编译）、没有 Adreno，所以本文里没有被 G0A / G0B 真机数据覆盖到的「手机上会怎样」仍是推断，已逐条标出。
关联：[roadmap.md](roadmap.md) 阶段 1「kgsl 直通原型」，[cohost.md](cohost.md)（同址内核，本方案的前提）。

证据标签：**[核]** 本文作者对着仓库源码 / 头文件 / NDK 核过；**[侦]** 侦察笔记里读过的第三方源码（kgsl **5.10** 内核树、Mesa Turnip、AOSP sepolicy），没有在手机上验过；**[侦6]** 读过的 **6.6** kgsl 源码与 UAPI 头：OnePlus 官方开源的 PJZ110_16.0.9.401 同步提交（`OnePlusOSS/android_kernel_modules_and_devicetree_oneplus_sm8750`，`vendor/qcom/opensource/graphics-kernel`，配套内核树 6.6.118；手机跑的是 6.6.**89**，**UAPI 头 md5 与 6.6.66 / 6.6.118 各分支完全相同所以几乎可以肯定同样**，但驱动内部实现没有逐个中间版本核过）；**[推]** 推断；**[手机]** 手机上实测过（来自 14.7.1 的 G0A 结果，或标明待 G0B）；**[待手机]** 只有手机能回答、还没测。

---

## 0. 一页结论

1. **做法**：同址（cohost）快速模式下，在 UML 客户机内核里加一个字符设备 `/dev/kgsl-3d0`（驱动 `kgslpt`），把 `open / ioctl / mmap / release` 转给 App 进程树里手机真正的 `/dev/kgsl-3d0`。客户机里跑的是**手机自己的 Adreno 用户态驱动**（运行时从手机 `/vendor` 读来，不入库、不分发）。出图走「宿主分配 AHardwareBuffer → 客户机用手机的 QTI mapper 导入 → 客户机 SurfaceFlinger 用 Adreno 合成 → 自写的客户机 HWC 把缓冲交给宿主 → `ASurfaceControl` 子层上屏」，零拷贝。gfxstream 整条路原样保留，是兜底、云端 CI 的唯一路径，也是 ROM 比手机旧时的唯一路径。
2. **本方案不是新机制，而是新顺序**：把能一票否决整个方案的未知（SELinux / ColorOS、A16 厂商库能否在客户机里加载、A16 GSI 能否在 cohost 开机、SVM 映射行为）全部放在**不需要写内核转发**的台阶（G0、G1）里先问清；内核转发（G2、G3）在它们之后。
3. **第一个手机实验是 G0**（App 里一个按钮，不开虚拟机，不改内核）。它的定义见第 14 节（G0A 已实现并在真机上跑过，结果见 14.7.1；G0B 的精确定义见 14.8），是本文最重要的一节。**G0A 的 PASSTHROUGH_CANDIDATE 只说明「读得到、申请得到」，不等于过 G0 门槛**：门槛要的真实 ioctl 追踪、出图环路、SVM 窗口扫描都在 G0B（**G0B 已在真机跑过，门槛的硬项全部满足，14.7.2；人工评审已做**）。
   - **G0A 真机结果的要点 [手机]**：Adreno 830（`Adreno830v2`）、GLES 3.2、Vulkan 1.3.284；内核 6.6.89；`/dev/kgsl-3d0` 对 `untrusted_app` 0666 可开；SVM 身份成立（`gpuaddr == mmap 地址 == 0x2000000000`，在 [64 GB, 256 GB) 内，hint 被采纳，同对象重映射 `EBUSY`）；宿主分配的 AHardwareBuffer 导出 dma-buf、往返、导入 kgsl 都成功（路线 H 的下限成立）。**没有任何一项触发一票否决**；但 G0A 一行客户机侧的东西都没碰，真正能杀方案的（G1 的 A16 厂商库加载、G5 的 QTI mapper 句柄、G6 的帧率）它回答不了。
   - **G0B 真机结果的要点 [手机]（v114，14.7.2）**：G0 门槛的 5 条硬项全部满足，`trace.unknown` 只有两条（PERFCOUNTER_GET / PUT，无指针，规则决定见 14.7.2.3）；一次 GL + 一次 Vulkan + AHB 采样共 350 次 kgsl 调用、`GPU_COMMAND` GL 21 + Vulkan 22 次全部放行（`denied=0`）；SVM 窗口实测 [64 GB, 256 GB)、窗口外 `ENOMEM`、**宿主不强制对齐**；宿主出图环路 300/300 帧、60.3 Hz、但 **3 块缓冲没有余量**（`p2r` p99 = 1.94 个 vsync）。转发开销的 4.2 µs 只有陷入是实测，其余是占位系数，只是下限。**G0B 同样对客户机侧没有信息。**
   - **6.6 与设计依据的 5.10 差别很小 [侦6]**：所有旧 ioctl 号与结构大小不变，只多一个 ioctl（nr 0x60 `READ_CALIBRATED_TIMESTAMPS`）、7 个 GETPROPERTY 类型、1 个内存 flag、1 个 UBWC 版本；但**有几条行为性结论要改**（宿主只按 nr 分发、导入对象不能经 kgsl fd 做 CPU mmap、窗口外是 `-ENOMEM`、阻塞等待返回 `-ERESTARTSYS`、`timeout=0` 是永久等待），逐条见第 2、6、7、8 节。
4. **诚实预期**：直通的全部台阶要约 **18–26 周**（单人，±30%），其中在 G5（上屏）之前**没有任何肉眼可见的 60 帧收益**。如果目标只是「界面更顺」，更便宜的东西（任务 #82 查清画面卡的真正瓶颈、gfxstream 上的 GLES 3.2 / ADPF / 帧率提示）应并行先做（第 15 节）。直通只有在 G6 的同场景对比里**确实赢过 gfxstream** 才会默认开启；赢不了就留作实验功能，这是明确的退出条件，不是失败。
5. **安全一句话**：直通只在快速模式成立，开了之后客户机里**每个进程都握着手机真实 GPU 驱动的原始访问**，能提交任意命令流、能碰手机内核 kgsl 驱动的全部攻击面。不越过 App 沙盒，但新增了「客户机里装的不可信 App → 手机内核驱动」这条路。默认关，用户显式打开，安全模式永远走 gfxstream。

---

## 1. 目标与非目标

**目标**
- 虚拟机里的 GL / Vulkan 用手机自己的 Adreno 驱动（原生级图形、GLES 3.2、驱动扩展、Vulkan），目标「界面 60 帧」。
- 每台虚拟机一个开关 `gpuMode = auto | passthrough | gfxstream`，开机时决定，不热切换。
- 任何一步失败都回到 gfxstream，不会比现在更差。
- 每一级台阶都能由用户在自己手机上一键验证，有明确的数字门槛。

**非目标**
- 不提供给安全（seccomp / stub）模式：该模式下客户页在 stub 进程里，内核进程看不到，转发做不了（[核] 见 cohost.md「现在的 seccomp 模式」；侦察笔记同结论）。
- 不分发、不提交任何厂商二进制（Adreno 库、QTI mapper、ROM 镜像）；只在用户自己手机上运行时读取，写进 App 私有目录。
- 不虚拟化 GPU、不做多虚拟机共享 GPU 的调度、不做 GPU 内存超卖。
- 不碰 NPU / DSP / 视频编解码（以后单独立项）。
- 不承诺 60 帧。承诺的是：每一级有门槛、有退路、能被手机数字证伪。

---

## 2. 我核实了什么（评审依据）

三份设计和三份侦察互相有出入，下面是我自己对着代码核过的、会改变结论的几条。

| # | 断言 | 结果 |
|---|---|---|
| V1 | 宿主 kgsl 的 SVM 映射「不可重做」：`_gpu_set_svm_region()` 里 `entry->memdesc.gpuaddr` 已非零就返回 `-EBUSY` | **[核]** `drivers/gpu/msm/kgsl.c`（OnePlus sm8475 5.10）原文如此；**[侦6]** 6.6（`kgsl.c:4806-4817`）代码相同；**[手机]** G0A：`munmap` 后同址 / 异址再 `mmap` 同一对象都是 `EBUSY`。后果：对 `USE_CPU_MAP` 缓冲，宿主 mmap 一旦被 munmap，**再也映射不回来**。**V1 在这台手机上成立**，补丁 0068（躲冲刷）是必须的。 |
| V2 | cohost 的 `flush_tlb_mm()` 会把整段 `[lo,hi)` 的宿主映射 `munmap` 掉，连设备映射一起 | **[核]** `arch/um/kernel/tlb.c` `flush_tlb_mm` → `um_cohost_flush_user` → `os_cohost_drop(s, e-s)`，条件 `mm_users > 1`（home 进程）；非 home 进程走 `os_cohost_shoot`。Android 进程几乎都多线程，所以必然触发。V1 + V2 ⇒ **必须让设备映射躲过冲刷**（kgsl-fd 设计的补丁 0068；shim 设计的「缺页重映射」对 SVM 对象是错的）。 |
| V3 | `handle_page_fault` 有 `do { … } while (!pte_present(*pte))`，设备 VMA 的 `->fault` 若只做宿主映射不装客户机 PTE 会原地死循环 | **[核]** `arch/um/kernel/trap.c:494`。必须打补丁。 |
| V4 | kgsl SVM 窗口 64 位进程 `[0x10_0000_0000, 0x40_0000_0000)` = [64 GB, 256 GB) | **[核]** sm8475 的 `kgsl_iommu.h`：`KGSL_IOMMU_SVM_BASE64 0x1000000000ULL`、`END64 0x4000000000ULL`。**[侦6]** 6.6 的四个常量逐字相同（`SVM_BASE64/END64` 与 `VA_BASE64/END64 = [256 GB, 512 GB)`，`kgsl_iommu.h:74-77`），`kgsl_iommu_svm_range()` / `set_svm_region` 逻辑相同。**[手机]** G0A：`gpuaddr = mmap 地址 = 0x2000000000`（128 GB），在窗口内，hint 被采纳。**窗口上下界 [手机] G0B 已扫**：`lo=0x1000000000`、`hi=0x4000000000`，窗口外 / 低于下界 / 跨上沿都是 `ENOMEM`，`GPU_VA64_SIZE=0x4000000000`（非 SVM VA 256 GB），见 14.7.2。**另外有个非 SVM 区间 [256 GB, 512 GB)**：导入的 dma-buf、非 `USE_CPU_MAP` 对象的 GPU VA 落在这里，不对应任何 CPU 地址（见 V10）。 |
| V5 | ioctl 数值与结构大小 | **[核]** 对着 `kgsl510.h` 用 host gcc 编出的表核过（`GETPROPERTY c0180902`、`GPU_COMMAND c040094a`、`GPUOBJ_IMPORT c0200948`、`TIMESTAMP_EVENT c0200933`、`WAITTIMESTAMP_CTXTID 400c0907` 等）。**[侦6] 已对 6.6 头重核（host gcc 编出 71 行表，与 5.10 的 70 行逐行 diff）：所有已有 ioctl 号和结构大小一字不差，只多一行 `READ_CALIBRATED_TIMESTAMPS` = `_IOWR(0x09,0x60,…)` = `c0200960`（结构 32 字节）**；`kgsl_uapi_min.h` 的全部 `_Static_assert` 对 5.10 与 6.6 头都编译通过（本次重跑），常量宏值一致，所以 `kgsl_uapi_min.h` 的号和结构**不需要改**（只有头注释里「结构只会在尾部多字段」一句过时，已有 6.6 头可比，G0B 实现时顺手改成「已核 6.6：结构大小 / 偏移不变」）。**[手机]** G0A 用这些号和结构在 6.6.89 上 GETPROPERTY / DRAWCTXT / ALLOC_ID / GPUOBJ_INFO / IMPORT / FREE 全部正常，布局没漂移。 |
| V6 | 借用进程的 seccomp 过滤器只拦「指令地址 < `guest_top`」的 `svc`，更高地址的 `svc` 放行 | **[核]** `os-Linux/cohost.c` `os_cohost_trap_setup`。shim 设计的「gadget」（客户代码跳到内核镜像里的 `svc; ret` 直接发宿主系统调用）因此技术上成立，**但等于给客户机每个进程任意宿主系统调用**，只能当一次性实验，不进产品（见第 4 节）。 |
| V7 | NDK 30 公共 API 够用：`ASurfaceTransaction_setBufferWithRelease` 是 **API 36**；`AHardwareBuffer_sendHandleToUnixSocket/recvHandleFromUnixSocket` API 26；`AHardwareBuffer_isSupported` API 29；`ASurfaceControl_createFromWindow` API 29；`APerformanceHint_*` | **[核]** `surface_control.h:407-412`、`hardware_buffer.h:593/658`、`performance_hint.h`。**没有**公共的 dma-buf→AHardwareBuffer（`createFromHandle/getNativeHandle` 只在 llndk systemapi），所以出图必须是「宿主分配」。 |
| V8 | `msm_kgsl.h` 不在 NDK sysroot | **[侦]** 侦察已搜过。UAPI 头来自 kernel 树 / Mesa 镜像；GPL-2.0 WITH Linux-syscall-note，是否整份入库由 lead 定，本文默认自己写最小头 `kgsl_uapi_min.h`（只含常量和用到的结构）。 |
| V9 | 现有探针模板 | **[核]** `bench/android/app/build.gradle.kts:20-33` 的 `buildVmbench`（NDK clang 把 `bench/native/*.c` 编成可执行的 `lib*.so`），`VmEngine.java` 的 `c0Run()`（逐行读 `C0 PASS/FAIL …`）、`digestNow()`（`DIGEST_RESERVE`）、`LabScreen.kt:423-431` 的 `ListRow`。G0 沿用这些，不另起炉灶。 |
| V10 | 导入的 dma-buf 不能经 kgsl fd 做 CPU `mmap`（G0A 唯一的 ✗：`map=EINVAL content=0` 的原因） | **[核]** 5.10 与 **[侦6]** 6.6 同：`kgsl_dmabuf_ops` 只有 `.free` / `.put_gpuaddr`，没有 `.vmflags` / `.vmfault`（`kgsl.c:364`）；`get_mmap_entry()` 对这种对象一律 `-EINVAL`（`kgsl.c:4757`，`kgsl_mmap` 与 `kgsl_get_unmapped_area` 都先调它）；`kgsl_setup_dma_buf()` 还会把 `USE_CPU_MAP` 静默清掉（`kgsl.c:3527`，注释 `USE_CPU_MAP is not impemented for ION`）。**[手机]** G0A `map=EINVAL` 与此一致。结论：**这不是 6.6 的变化，也不是路线 H 的问题，而是 G0A 探针的判据写错了**（14.7.1）。真 Adreno blob 对 gralloc 缓冲做 CPU 访问也是 mmap **dma-buf fd**，不是 mmap kgsl fd；kgsl 只负责建 GPU 侧映射。所以 kgslpt 的 `mmap` 对导入对象返回宿主给的 `-EINVAL` 就是正确语义，不用特殊处理（`GPUOBJ_INFO.gpuaddr` 会落在 [256 GB, 512 GB)，`flags` 不含 `USE_CPU_MAP`，可用来确认）。 |
| V11 | 宿主 kgsl 的 ioctl 分发**只看 nr**，不要求用户 cmd 与表里的 cmd 全等 | **[侦6]** `kgsl_ioctl_helper()`（`kgsl_ioctl.c`，与 5.10 逐字相同）：`nr = _IOC_NR(cmd)` 作数组下标，`data[128]` 清零；`copy_in/out` 取 `min(用户 size, 内核 size)`，且只有「内核 cmd 与用户 cmd 同时带 `IOC_IN`（`IOC_OUT`）」才拷。nr ≥ 表长或函数为 `NULL` → `-ENOIOCTLCMD`，再落到 `adreno_ioctl()`，它调的 `adreno_ioctl_helper()` **同样只按 nr 匹配**（[核] G0B 评审时核过 `adreno_ioctl.c:267`，早先写的「按完整 cmd 值」是错的；type 也不看，所以宿主 kgsl fd 上任何 type 的 `nr=0x38` 都会被当成 `PERFCOUNTER_GET`，转发层必须有 type 白名单；表里有 `PERFCOUNTER_GET/PUT/QUERY/READ`、`PREEMPTIONCOUNTER_QUERY`、新的 `READ_CALIBRATED_TIMESTAMPS`），其它 `-ENOTTY`。后果：客户机若传来清掉了 `IOC_IN` 的 cmd，宿主会跳过 copy_in、用全零结构执行。**转发层必须用规则表里的规范 cmd 发给宿主，不能原样转发客户机的 cmd**（6.1 第 1–2 条已据此改）。**sparse 系列**（`SPARSE_PHYS_ALLOC/FREE`、`SPARSE_VIRT_ALLOC/FREE`、`SPARSE_BIND`、`GPU_SPARSE_COMMAND`）在通用表里是 `NULL`，落到 adreno 表 `-ENOTTY`：**这台手机上这几个号不存在**，规则表不用写。 |
| V12 | 阻塞等待的语义 | **[侦6]** `WAITTIMESTAMP_CTXTID` 走 `wait_event_interruptible_timeout`（`adreno_drawctxt.c:168`），**`timeout == 0` 是永久等待**（`if (timeout == 0) timeout = UINT_MAX`，`:160-163`），超时 `-ETIMEDOUT`，context 失效 `-EDEADLK`，已 detach `-ENOENT`；`TIMELINE_WAIT` 用 `dma_fence_wait_timeout(fence, true, …)`（`kgsl_timeline.c`），`tv_sec/tv_nsec` 是**相对**时间，**0 = 只查询（未触发 `-EBUSY`）**，`tv_sec ≥ KTIME_SEC_MAX` = 永久，超时 `-ETIMEDOUT`，换成 jiffies 有取整。被信号打断都返回 `-ERESTARTSYS`：带 `SA_RESTART` 的处理函数下宿主内核**自动重启系统调用，用户态看不到 `EINTR`，且 timeout 按原参数重新计时**（打断足够频繁时可能永远等不完，详见第 8 节）。以上是源码推断，**实际行为 [待手机]**（G0B `kgsl.wait`）。 |
| V13 | 手机 kgsl 与读过的 6.6 源码是否一致 | **[侦6] 没有证明**：读的是 6.6.118（PJZ110 16.0.9.401），手机 6.6.89。UAPI 头相同（md5 对 6.6.66 / 6.6.118 各分支）；`dmabuf_ops` 无 vmflags 这类实现细节在 5.10 与 6.6.118 两头一致，中间版本改掉的可能性极低，而且 G0A 的 `map=EINVAL` 已在 6.6.89 手机上复现了它。驱动内部（等待路径、`GPU_COMMAND` 在 queue 满时的阻塞行为、gen8 硬件调度 / hw fence 对 UAPI 的影响）**[待手机]**，由 G0B 追踪回答。 |

没核实的（全部标 [推] / [待手机]）：**blob** 真实的 ioctl 集合与 SELinux 对提交 / 申请 / 同步对象创建的放行（G0A 只测了 12 个销毁 / 查询类；但 App 自己的 HWUI RenderThread 就在同一个 `untrusted_app` 域里天天发 `GPU_COMMAND` / `GPUMEM_ALLOC_ID` / `TIMESTAMP_EVENT`，所以常规渲染路径一定放行 [推，强]，真正没把握的是 PERFCOUNTER / TIMELINE / SYNCSOURCE / BIND_RANGES 这类非常规路径，G0B 追踪顺带回答）；A16 厂商库在客户机里能否加载；QTI mapper 是否接受宿主分配重建的句柄；ASurfaceControl 在 ColorOS 上的真实帧间隔；hostfs 上 `mmap(PROT_EXEC)`。「手机 kgsl 与 5.10 头的差异」已在源码层面关闭（V5）。

---

## 3. 总体结构

```
手机 App 进程 (untrusted_app) ── 宿主进程树, 一张宿主 fd 表 (补丁 0052)
 ├─ Java: VmEngine / GpuProbe / GpuGate / VmScreen(SurfaceView)
 ├─ libvmgfx.so ── gfxstream 渲染器 (兜底路径, 原样保留)
 │              └─ 新: vmpresent 服务 + PresentWorker (ASurfaceControl)
 │
 ├─ UML 内核进程 (cohost 快速模式)
 │    ├─ kgslpt  (misc 设备 "kgsl-3d0"): open/ioctl/mmap/read/release → 宿主 kgsl
 │    ├─ hostfd  (包装文件): 宿主 sync_file / dma-buf 的客户机 struct file
 │    ├─ hostdev (通用宿主设备映射): 整块 VMA 一次宿主 mmap(MAP_FIXED) + 躲冲刷
 │    └─ vmpresent (字符设备): client target + fence → 宿主 PresentWorker
 │
 └─ 客户进程 P = 借用进程 (宿主进程, CLONE_FILES, 与 App/内核共用 fd 表)
      └─ 客户机 Adreno 用户态 (手机 /vendor 的 libEGL_adreno / libgsl / vulkan.adreno / QTI mapper)
           └─ open("/dev/kgsl-3d0") → SIGSYS → UML 内核 → kgslpt → 宿主 ioctl(宿主 kgsl fd, …)
              此时 current = 借用进程, kgsl 按它的 group_leader 建 process_private / GPU 页表
              (每个客户进程一个独立 GPU 地址空间, 白送)

客户机 SurfaceFlinger (RenderEngine 在客户机 Adreno 上 client 合成)
   → 客户机 vmhwc (AIDL composer3, client-only) → vmpresent → 宿主 AHardwareBuffer → ASurfaceControl 子层 → 手机 SF
```

**一次 ioctl 的数据流**：客户 libgsl 填 `kgsl_gpu_command` → `svc` → SIGSYS → `cohost_exec_syscall` → `sys_ioctl` → `kgslpt_ioctl` → 规则引擎把顶层结构、三个数组、嵌套 syncpoint 拷进 **kmalloc** 缓冲（不是 vmalloc：补丁 0065 的教训，各借用进程都映射的只有直接映射区），客户 fd 翻成宿主 fd，指针改写成 kmalloc 地址 → `os_ioctl_generic(hostfd, cmd, kbuf)` → 输出（含新 fd 的包装）拷回客户机。命令流本身在 GPU 内存里不经内核，所以每帧开销主要是 **ioctl 次数 × 每次的内核往返成本**（SIGSYS 入口实测 2.65 µs [仓库 cohost.md C1 手机实测]，规则引擎再加几 µs），不是带宽。每帧到底几个 ioctl，是 G0 追踪和 G4 计数要回答的数字。

**为什么只能是同址模式**：每个客户进程 = 一个宿主进程、客户用户页在其中映射在**同址**、宿主 fd 表共用，所以驱动里调宿主 `ioctl()` 时 `current` 就是对的宿主进程。classic 模式下客户页在 stub 里，做不到。

---

## 4. 为什么这样选（三份设计的评审，含被否的方案）

三份设计：**kgsl-fd**（内核驱动转发，机制最完整）、**staged**（分级台阶，风险排序最好）、**userspace-shim**（用户态垫片 + 薄内核底座）。结论：**机制取 kgsl-fd，节奏取 staged，从 shim 取三条观点**。

### 4.1 取什么

| 来源 | 取 | 理由 |
|---|---|---|
| kgsl-fd | 内核驱动 `kgslpt` + 所有 ioctl 一律弹跳（bounce）；设备映射躲冲刷（V1/V2）；宿主 fd 包装文件；缓冲由宿主分配（route H） | 唯一把 V1+V2 的硬伤抓全的设计；客户机里的 blob 零改动，`open("/dev/kgsl-3d0")` 就是普通设备；未知 ioctl 默认 `-ENOTTY` 可见失败。 |
| staged | 台阶顺序、每级的 go/no-go、G0 探针内容、G2「只加载不运行」（本文 G1）、3a 原始指针自检 → 3b 规则表 → 3c 离屏 | 把一票否决项挪到不需要内核转发的位置，便宜地失败。 |
| shim | ① 先问「画面卡的真实瓶颈是什么」（任务 #82），直通不一定是对症药；② 「共享内存版 gfxstream」是更便宜的 60 帧候选，要并行评估；③ 规则语言草样（设计阶段的草稿 `vmhost_desc_sketch.c`，对真 UAPI 头 `-fsyntax-only` 通过，偏移已核；**草稿没有进仓库**，规则语言以第 6.1 节第 7 条的字段表为准，G3 时重写）直接复用 | 诚实比较，不押单一路线。 |

### 4.2 被否的方案和原因

1. **用户态垫片（hook 客户机里 Adreno 库的 `ioctl/mmap/…` 符号，内核只给通用底座）**。否决：
   - 钩子覆盖率不可知：要把 `libvmshim.so` 以 `DT_NEEDED` 注入每个厂商 ELF（要写 ELF 改写器、改用户拷贝出来的库），且 `LD_PRELOAD` 进不了 sphal 命名空间 [推，没读 linker 源码]；库里若有裸 `svc` / `syscall()` / 静态 libc 片段就漏。漏了不是静默错，但调试成本高。
   - 它省不掉最难的内核部分（设备 mmap + 躲冲刷 = 同一个补丁，shim 自己也承认），只省了规则表，而规则表本来可以在云端用 host gcc 单测。
   - 内核驱动方案下客户机程序零改动，更接近真 Android，对 Vulkan loader、libsync、Looper 的 poll/epoll 语义是白送的。
2. **gadget 档（零内核改动，客户代码直接 `svc` 宿主系统调用）**。V6 证明技术上能行，但没有任何策略检查（任意宿主系统调用），而且它回答的问题 G0（App 子进程直接做）和 G2（内核里做）已经回答了。**不进里程碑**；若 lead 想做一次性手机实验可以，但绝不能留在产品里。
3. **客户机指针原样交给宿主（raw 模式）当生产形态**。否决：宿主 syscall 不缺页，没映射 / 被 `update_pte_range` 映射成 PROT_NONE（未 young）或只读（未 dirty）就 EFAULT（`tlb.c:244-255` [核]，补丁 0065 就是这个 bug）；EFAULT 重试对非幂等 ioctl 不安全（`GPUMEM_ALLOC_ID` 已分配后拷回失败，重试 = 泄漏）；而且 raw 模式下客户机能让宿主内核读写借用进程可见的任意地址（含 UML 内核区）。**只保留为 G2 的开发开关** `kgslpt.raw=1`，发布版编译掉。
4. **dma-buf 直接导入宿主 EGL**（`EGL_EXT_image_dma_buf_import`）上屏。否决为主路线：UBWC 的 metadata 丢失，手机 EGL 不一定导出扩展；只在 G0 里测一遍，作为 AHB 路线失败时的备选 [侦]。
5. **CPU 拷贝上屏**：1080×2400×4 B × 60 ≈ 600 MB/s 读写加 cache 同步，只作 bring-up 对拍。
6. **在宿主进程里跑 Adreno 用户态（让 UML 内核进程自己 dlopen 平台 EGL）**：UML / 借用进程是从 `nativeLibraryDir` 起的静态 bionic 程序，没有 App 的链接器命名空间，`dlopen` 不了平台 EGL；要做就得自己实现命名空间 = 回到上面。
7. **客户机自己分配缓冲（route G，经 `/dev/dma_heap/qcom,*`）**：依赖 ColorOS 的 SELinux 对 QTI 堆放行（未知 U8），且要客户机跑真 QTI allocator 服务（其二进制多半读不到）。留作 G0 的探测项，不作主路线；主路线 route H（宿主 `AHardwareBuffer_allocate`）不依赖它。

---

## 5. 各组件落在哪个文件 / 补丁

补丁目录 `bench/uml/patches/`，现有最大编号 0066，以下从 0067 起，**编号是提案，lead 定**；内核源码树（只读参考）= `bench/uml/.work/src`。

### 5.1 内核补丁（UML, arm64）

| 补丁 | 内容 | 新增 / 改动 | 落在哪一级 |
|---|---|---|---|
| 0067 `um-hostdev-map` | 通用宿主设备映射：`um_hostdev_mmap(vma, host_fd, off)`（先 `um_tlb_sync`，整块 VMA 一次 `mmap(MAP_FIXED)`，prot 取自 `vm_flags`）；统一 `vm_operations_struct`：`close` → 宿主 munmap（非 home 进程走 `os_cohost_shoot`；只有原始 VMA 的 close 才算，`mremap` 失败留下的副本带不同的 `vm_private_data`，不算）、`fault` **一律 `VM_FAULT_SIGBUS`**（不重映射，只计数 + 限速日志，用户态与内核态访问分开计）、`may_split` / `mremap` 拒绝、`mprotect` 只接受整个 VMA 且不带 `VM_EXEC` 才转宿主（其余 `-EINVAL`）、`access` 返回 -EIO；`mm->context.cohost_devmaps` 计数 | **G2 实际落地**：新 `arch/um/kernel/hostdev.c`、`include/asm/hostdev.h`，复用现成的 `os_map_memory / os_unmap_memory / os_protect_memory`（`os.h`、`os-Linux/*`、`mmu.h` 都不动，它们被 20 多个补丁碰过）；`cohost_devmaps` 计数留给 0068（原计划：新 `os-Linux/hostdev.c`、新增 `os_cohost_map_fd()`、改 `include/asm/mmu.h`）| G2 |
| 0068 `um-cohost-skip-device-vmas` | `um_cohost_flush_user()` 与 `os_cohost_shoot()` 在 `cohost_devmaps>0` 时按 VMA 把范围切开**跳过设备 VMA**；`trap.c:494` 循环加出口：设备 VMA 上 `VM_FAULT_NOPAGE` 且无 PTE → 用户态缺页返回 0、内核态访问返回 -EFAULT | 改 `arch/um/kernel/tlb.c`、`trap.c` | G3（G2 用单线程自检程序，`mm_users==1` 时本来就不 munmap，不依赖它） |
| 0069 `um-hostfd` | 宿主 fd 包装文件（匿名 inode）：fops 转发 `llseek / read / write / unlocked_ioctl / poll / mmap / release`；`hostfd_wrap()`、`hostfd_lookup()`（**只认自己的 fops**）；控制设备 `/dev/vmhostfd`：`HOSTFD_EXPORT(guest_fd)→宿主 fd 号`、`HOSTFD_IMPORT(宿主 fd 号)→客户 fd`；poll 经 `um_request_irq(UM_IRQ_ALLOC, host_fd, IRQ_READ, …)` | 新 `arch/um/drivers/hostfd_kern.c`、`hostfd_user.c`、`hostfd.h` | G3 |
| 0070 `um-kgslpt` | `/dev/kgsl-3d0`（`misc_register`，mode 0666）、`open`（借用进程检查 + 宿主 `open("/dev/kgsl-3d0")`，**路径写死，不接受客户机给路径**）、`unlocked_ioctl`、`mmap`、`get_unmapped_area`（SVM 窗口内选址）、`release`（**没有 `read` / `write` 操作**）（显式 `os_close_file`：宿主 fd 表共用，客户进程死了宿主 fd 不会自动关）、`/proc/kgslpt`（计数、未知 ioctl 环形日志、宿主 fd 对账）。**默认关**：内核命令行没有 `kgslpt=1` 时不注册设备（`/proc/kgslpt` 仍在，`state gate=disabled`），App 只在 G2 自检 / 直通模式加这个参数；全局最多 64 个并发 open、每个客户机 tgid 最多 8 个（`-EMFILE`）；每次 open 有配额（上下文 16、对象 256、总字节 1 GiB，单个对象 ≤ 256 MB）；GETPROPERTY 是类型白名单（带指针的类型不转发），DRAWCTXT_CREATE / GPUMEM_ALLOC_ID 的 flags 是白名单（13.1 第 6–9 条）。**规则引擎 `kgslpt_marshal.c` 是纯 C、不含 Linux 头**（`copy_from/to_user`、`kmalloc`、`fd_translate` 走函数表），可在云端用 host gcc 单测 | 新 `arch/um/drivers/kgslpt_kern.c`（**G2 不需要 `kgslpt_user.c`**：`os_open_file / os_ioctl_generic / os_close_file` 在 `*_kern.c` 里直接调就够）、`kgslpt_marshal.c/.h`、`kgslpt_rules.c`、`kgslpt_uapi.h`；改 `arch/um/drivers/Kconfig`（`UML_KGSLPT`；自检另有 `UML_KGSLPT_SELFTEST`）、`arch/um/drivers/Makefile`；`android/kernel/android.config` 加一行 | G2（原始模式 + 顶层结构）→ G3（规则表） |
| 0071 `um-dmaheap-shim`（可选） | 客户机 `/dev/dma_heap/{system,system-uncached,qcom,system*}` 与可选 `/dev/ion`，`DMA_HEAP_IOCTL_ALLOC` 转宿主 `system` / `system-uncached`，返回 fd 包装 | 新 `arch/um/drivers/dmaheap_pt_kern.c` | **待 `trace.open.*` 确认，倾向必需**（G0B：`heap_direct=1`，14.7.2.4） |
| 0072 `um-kgslpt-selftest` | `/proc/kgslpt-test`（仿 `cohost_test.c` 的 `/proc/cohost-kvm-test`）：在内核里用假后端跑规则引擎的冒烟用例 + 对账，每项一行 `G2 k.<步骤> PASS|FAIL …`；客户机里的 `kgslpt-selftest` 最后把这些行原样转出（13.1） | 新 `arch/um/drivers/kgslpt_test.c`（Kconfig `UML_KGSLPT_SELFTEST`，要 `kgslpt=1` 才出现，权限 0400） | G2 / G3 |

**所有 kgslpt 入口先检查** `os_cohost_is_borrower() && current->mm->context.cohost`，否则 `-ENODEV`（经典模式、混合模式没匹配的程序都落在这里，自然回退）。**不碰安全模式的行为。**

### 5.2 宿主 App / 渲染器

| 文件 | 内容 | 级 |
|---|---|---|
| `bench/native/kgslprobe.c`（新）+ `app/build.gradle.kts` 新增 `buildKgslprobe` Exec 任务（照 `buildVmbench`） | G0 子进程探针（可执行的 `libkgslprobe.so`） | G0 |
| `bench/native/gpuprobe_jni.c`（新，共享库 `libgpuprobe.so`，`-shared -fPIC -fvisibility=hidden`，**只链 `-llog -ldl`，EGL / GLES / Vulkan / libandroid / libnativewindow 全部 `dlopen` + `dlsym`**（旧系统缺符号也不会加载失败）；导出 `GpuProbeNative_{abi,run,guardOff}`；Java 侧 `SDK_INT>=29` 才 `System.loadLibrary`，因为 `minSdk=23`） | G0 进程内探针：EGL / Vulkan / AHB / ASurfaceControl / 线程级 ioctl 追踪 | G0 |
| `bench/native/kgsl_uapi_min.h`（新） | 只含常量和用到的结构，不含厂商二进制；6.6 核过，号与大小不变（V5） | G0 起 |
| `bench/native/gputrace_jni.c` + `gputrace_core.h` + `gputrace_host_test.c`（**G0B 新增**，共享库 `libgputrace.so`，只链 `-llog -ldl`，EGL / GLES / Vulkan / libandroid 全 `dlopen`；导出 `GpuTraceNative_{abi,run}`）、`GpuTraceService.java`（`:gputrace` 进程）、`GpuTraceNative.java` | `trace.real` + `ahb.egl_import`（14.8.2） | G0B |
| `GpuSurfActivity.java` + `GpuProbeNative.surfLoop`（`gpuprobe_jni.c` 里新导出） + `AndroidManifest.xml` 的 Service / Activity 条目 | `surf.loop`（14.8.4） | G0B |
| `.../vmbench/GpuProbe.java`、`GpuProbeNative.java`、`GpuVerdict.java`（G0A 已实现；`GpuGate.java`、`GpuMode` 并入 `VmConfig` 尚未做） | 探针驱动、结果解析（沿用 `c0Run()` 的行格式）、判决（纯 Java，`tools/GpuVerdictTest.java`）；缓存：`SharedPreferences gpu` 里平铺的键 `gate / complete / scope / fp / time`（不是 JSON），原始行存 `files/logs/gpu-probe-yyyyMMdd-HHmmss.txt`（留 10 份），`files/g0/` 里只有 `maps.txt`、`egl-ext.txt` | G0 |
| `ui/LabScreen.kt`（`:423-431` 旁）、`ui/DeveloperScreen.kt` | 「GPU 直通 G0 探路」等按钮，防重入照 `m1Busy` | G0 |
| `VmEngine.java` `digestNow()` | 摘要里插 `==GPU 直通探路==` 段（≤3000 字，`DIGEST_RESERVE` 留位），段首一行 `GpuGate=<枚举> [不完整] 范围=G0A [时间=…] [旧版本…]` | G0 |
| `VmEngine.java:1046-1062` 命令行 | `androidboot.vm.gpu=pass|gfx`、`vm.gpu.overlay=1`、`vm.gpu.dryload=1`、`vm.gpu.selftest=1`、`kgslpt=1`；每个独立，不碰默认开机路径 | G1 起 |
| `VendorOverlay.java`（新） | 运行时把手机 `/vendor` 里 maps 实测的库闭包复制到 `shareDir()/gpu-vendor/`，manifest（文件名、大小、sha256、mtime），`Build.FINGERPRINT` 变了就重建 | G1 |
| `android/gfx/vmpresent.cpp`、`vmpresent.h`（新）、`vmgfx.cpp` 的 `makeService` 加一行（`:706-711` 附近）、`vmgfx_jni.cpp` 加设置 | `pipe:vmpresent` 服务、`PresentWorker`；直通模式下 `vmgfx_set_window` 把窗口交给 ASurfaceControl 而不是 `showOpenGLSubwindow`（`applyWindowLocked`，`vmgfx.cpp:339-359`），两种模式互斥 | G5 |

### 5.3 客户机侧（新目录 `android/gpu/`，NDK 编，经 hostfs 共享目录交给客户机，不进 system.img）

| 目录 | 内容 | 级 |
|---|---|---|
| `android/gpu/dryload.c` | `vmgpu-dryload`：依次 `dlopen(RTLD_NOW)` 厂商库并打印 `G1 PASS|FAIL <库> <dlerror 全文>`，再 `eglGetDisplay/eglInitialize`，预期止步于 `open("/dev/kgsl-3d0")` -ENOENT | G1 |
| `android/gpu/kgslpt-selftest.c` | 静态、单线程、不 fork：open → GETPROPERTY（与 G0 同一调用逐字节对比）→ DRAWCTXT → ALLOC_ID → mmap → 写读回 → FREE → close | G2 |
| `android/gpu/gpu-hello/` | EGL pbuffer + GLES 清屏 + `glReadPixels`；Vulkan 清屏 + 拷回；`eglDupNativeFenceFDANDROID` + 客户机 `poll` | G4 |
| `android/gpu/vmgralloc/`、`vmhwc/`、`rc/`、`vintf/` | IAllocator 代理（route H）、AIDL composer3 client-only、init rc 片段、VINTF 片段（AIDL binding 用 `/opt/android-sdk/build-tools/36.0.0/aidl --lang=ndk`，`.aidl` 要取 AOSP `hardware/interfaces/graphics/*`，版本与客户机 ROM 一致 [手机/推]） | G5 |
| `android/vinit/vinit.c` | `gpu_overlay()`（把 overlay 目录 bind 到 `/vendor/lib64/{egl,hw}` 之上；hostfs 上 `PROT_EXEC` 不行则拷 tmpfs）、`add_hal_fragment()`（现有 `strip_hals` 只会删）、`gpu_selfcheck()`；`vm.prop.ro.hardware.egl=adreno` 等经现有 `vm.prop.*` | G1 起 |

---

## 6. ioctl 转发规则

### 6.1 总则：一律弹跳，只有一条代码路径

`kp_forward(file, cmd, arg)`：

1. 白名单：type ∈ {`0x09` kgsl, `'b'` dma-buf, `'>'` sync_file, `'H'` dma-heap（仅垫片设备）}；其余 `-ENOTTY`。**`'b'` 与 binder 的 type 相同**（`BINDER_WRITE_READ = _IOWR('b',1,…)`，`DMA_BUF_SET_NAME = _IOW('b',1,…)` nr 都是 1，只有 dir / size 不同），所以 `'b'` 的规则必须挂在 hostfd 包装文件上（按 fd 的类别区分），不能只按 type 放行。
2. **按完整 cmd 值（含方向与 size 位）匹配规则**（不是只按 `(type, nr)`）；**没有规则 → `-ENOTTY` + 计数 + 环形日志（cmd/size）**，不悄悄吞。`size > 4096` → `-E2BIG`。**发给宿主的 cmd 一律用规则里的规范值，不转发客户机原值**：宿主 kgsl 只看 nr（adreno 表的 `adreno_ioctl_helper` 也一样，type 都不看，G0B 评审核过），`IOC_IN/OUT` 与 size 取自用户 cmd（V11），客户机可以构造「清掉 `IOC_IN`」的 cmd 让宿主拿零结构执行。
3. `kmalloc` 顶层缓冲，`copy_from_user`；对每个指针字段先 `untagged_addr()`（arm64 TBI 标签，[手机] 客户机 bionic 是否打标未查），校验 `count×elem ≤ cap`（单数组 ≤ 1 MB / 16384 项，单次总预算 ≤ 1 MB），`kmalloc` 弹跳缓冲，`copy_from_user`，**把顶层缓冲里的指针改写成弹跳地址，原值存起来**；嵌套按子规则递归，深度 ≤ 3。
4. `FD_IN`：`fget(客户 fd)`，**只接受 hostfd 包装文件或 kgslpt 文件**，换成宿主 fd 号。客户机内部的 fd（ashmem、memfd、客户机自己的 dma-buf）→ `-EINVAL`（宿主 kgsl 导入不了，这就是缓冲必须由宿主分配的原因）。持有 `fget` 引用到调用返回，防止另一线程 `close` 后宿主 fd 号被复用。
5. `os_ioctl_generic(hostfd, cmd, kbuf)`。**宿主调用之后不做任何重试**（非幂等 ioctl 不会重复执行）；`-EINTR` 的处理见第 8 节。
6. 成功：`FD_OUT` → `hostfd_wrap()` → 客户 fd 号写回；`PTR_OUT/INOUT` 用**保存的客户原指针**拷回；拷出外层结构**前把所有指针字段恢复成客户原值**（不泄漏内核地址）。任何一步失败：关掉新建的宿主 fd，对 `GPUMEM_ALLOC_ID / GPUOBJ_ALLOC / DRAWCTXT_CREATE` 补发对应的 FREE / DESTROY。
7. 规则表字段 `{off, kind, dir, count_off, elem, max_bytes, sel_off, sub, cases}`，kind ∈ `PTR_ARRAY / PTR_BYTES / PTR_STR / FD_IN / FD_OUT / PTR_FD_OUT / UNION / TIMEOUT_MS`；语言草样是设计阶段的草稿（对真 UAPI 头编过，没有进仓库，G3 时按本条字段表重写）。**每条规则 `_Static_assert(sizeof/offsetof)`，UAPI 头换版本编译就失败，不会悄悄错位**；这一条在云端 host gcc 就能跑。
8. 用户 `_IOC_SIZE` 与规则不一致：宿主按 `min(用户 size, 内核 size)` 拷、结构先清零（V11），所以「更小」「更大」宿主都容忍；我们的弹跳缓冲也**先清零、按规则大小拷**：用户 size 比规则小（老库）只处理偏移 + 宽度 ≤ size 的字段；比规则大（新库）照拷，规则之外的字段不处理，日志 `unknown field tail`。规则里所有结构 ≤ 64 字节，宿主缓冲 `data[128]`，规则 size > 128 宿主返回 `-EINVAL`。**6.6 已核：所有已有结构大小不变，没有「新字段」**（V5），所以这条现在只是防御，真正的未知只剩 blob 实际调用的号（G0B `trace.real`）。

### 6.2 规则清单（按交付顺序；cmd 值 [核]）

| 级 | ioctl（nr / cmd） | 指针 / fd 规则 |
|---|---|---|
| A（GL 离屏必需） | GETPROPERTY 02 `c0180902` | `value` PTR_BYTES(`sizebytes`, OUT)；type `QUERY_CAPABILITIES(0x27)` / `CONTEXT_PROPERTY(0x28)` 的 `.data` 是二级指针（UNION）。6.6 新增 type 0x2C–0x32（`GPU_VA64_SIZE` 的 `sizebytes` 必须恰好 8，否则 `-EINVAL`；其余是标量），无新指针，规则不变 |
| | SETPROPERTY 32 `40180932` | `value` PTR_BYTES IN；`PWR_CONSTRAINT(0x12)` 嵌套 `.data` |
| | DRAWCTXT_CREATE/DESTROY 13/14 `c0080913` | 无指针；CREATE 带 rollback |
| | GPUMEM_ALLOC_ID/FREE_ID 34/35 `c0300934`/`c0080935`、GPUMEM_GET_INFO 36 | 无指针；mmap 偏移 = id<<12；`mmapsize` 才是 CPU-map 对象 `mmap` 的长度（`len != footprint` → `-ERANGE`）；对象对齐按 size 推出，范围 {4 KB, 64 KB, 1 MB, 2 MB}（`kgsl_get_align()` 上限 2 MB，见第 7 节） |
| | GPUOBJ_ALLOC 45 / FREE 46 / INFO 47 | ALLOC.`metadata` PTR_BYTES(≤64 B)；FREE.`priv` 按 type 含事件 fd（FD_IN，嵌套） |
| | GPUOBJ_IMPORT 48 `c0200948` | `priv` → 按 `type`：DMABUF → `{int fd}` FD_IN；`priv_len` 由用户给，宿主 `copy_struct_from_user(&buf, sizeof(buf), priv, priv_len)`（`kgsl.c:3254`），`priv_len` 可大于 4 但多出部分必须为零：弹跳时取 `min(priv_len, 64)` 并校验尾部为 0，`fd < 0` → `-EINVAL`；USEADDR（用户页）**默认拒绝**，G0B 追踪证明 blob 要才开（**6.6 不再自动识别「这块用户内存其实是 dma-buf 的 VMA」**，只走匿名内存 `get_user_pages`，并要求整段 VMA 同为 cached 或同为 uncached；开的话仍是整个驱动里唯一需要预摸页的地方）。导入成功后 `GPUOBJ_INFO.gpuaddr` 在 [256 GB, 512 GB)，`flags` 不含 `USE_CPU_MAP`，**对这个对象 kgsl fd 的 `mmap` 永远 `-EINVAL`**（V10） |
| | GPUOBJ_SYNC 49、GPUMEM_SYNC_CACHE 37 / BULK 3c | `objs` / `id_list` PTR_ARRAY IN |
| | GPU_COMMAND 4a `c040094a` | `cmdlist/objlist/synclist` 三个 PTR_ARRAY IN；每个 `kgsl_command_syncpoint{priv,size,type}`：`TIMESTAMP(0)` → `priv` 指向 `{context_id,timestamp}`；`FENCE(1)` → `priv` 指向 `{int fd}`（FD_IN）；`TIMELINE(2)` → `priv` 指向 `{timelines ptr,count,size}` → 二级 PTR_ARRAY |
| | WAITTIMESTAMP_CTXTID 07 `400c0907` / READTIMESTAMP_CTXTID 16 / FREEMEMONTIMESTAMP 17 | 无指针（WAIT 阻塞，`timeout=0` 是**永久等待**，见第 8 节） |
| | TIMESTAMP_EVENT 33 `c0200933` | `priv` PTR_BYTES(`len`=4, OUT)；`type==FENCE` 时该 int 是**输出 fence fd**（PTR_FD_OUT） |
| | SYNCSOURCE_CREATE/DESTROY/CREATE_FENCE/SIGNAL_FENCE 40–43 | CREATE_FENCE.`fence_fd` FD_OUT；SIGNAL_FENCE.`fence_fd` FD_IN |
| B（Vulkan） | TIMELINE_CREATE/WAIT/QUERY/SIGNAL/FENCE_GET/DESTROY 58–5d | WAIT/SIGNAL `timelines` PTR_ARRAY IN；FENCE_GET.`handle` FD_OUT；WAIT 的 `tv_sec/tv_nsec` 是相对超时（0 = 只查询，不阻塞），不是 `timeout_ms`。QUERY 的语义 6.6 改了（返回最后一个已退役但尚未推进 timeline 值的 signal 事件的 seqno，保证单调），UAPI 与规则不变 |
| | READ_CALIBRATED_TIMESTAMPS 60 `c0200960`（**6.6 新增**） | `sources` → `u32[count]` PTR_ARRAY IN，`ts` → `u64[count]` PTR_ARRAY OUT，`count` 须在 [1, 6]（宿主限 `2*MAX_DOMAINS`），`deviation` 标量 OUT；**走 adreno 表按完整 cmd 匹配**，CX timer 未初始化时 `-EOPNOTSUPP`。Vulkan 的 `VK_KHR/EXT_calibrated_timestamps`（Turnip）会用到，归 B 级，blob 是否真调用看 G0B 追踪 [待手机] |
| | GPU_AUX_COMMAND 57 `c0300957` | `cmdlist` → `kgsl_gpu_aux_command_generic[]` → 其 `priv` 指向 bind `rangeslist` / timeline `timelines`；`synclist` 同 GPU_COMMAND |
| | GPUMEM_BIND_RANGES 56 `c0200956` | `ranges` PTR_ARRAY IN；`BIND_FENCE_OUT` 置位时 `fence_id` FD_OUT |
| | GET_FAULT_REPORT 5e | `faultlist` → `kgsl_fault[]` → `fault`，三层，OUT |
| **A 补充（G3；G0B 追踪里出现了）** | PERFCOUNTER_GET 38 `c0140938`（20 B，RW）/ PUT 39 `40100939`（16 B，W） | 无指针 / 无 fd，纯顶层结构：GET 输入 `groupid, countable`、输出 `offset, offset_hi`（弹跳缓冲先清零）。**默认只放行 ALWAYSON（`groupid == 0x1b && countable == 0`），其它 `-EACCES` + 计数；每个 open 文件 `perfcounter_outstanding` > 64 → `-EBUSY`；启动参数 `kgslpt.perfcounter=alwayson|all|off`**；生命周期跟宿主 fd 走（`release` 关 fd，宿主驱动逐个释放），不需要回滚（14.7.2.3）。**G2 里它们是未知 cmd** |
| C（可缺） | PERFCOUNTER_QUERY 3a / READ 3b（G0B 没观测到，默认 `-ENOTTY`）、PREEMPTIONCOUNTER_QUERY 4b、GPUOBJ_SET_INFO 4c、SUBMIT_COMMANDS 3d、MAP_USER_MEM 15、RECURRING_COMMAND 5f | G0B 追踪里出现才补（v114 没出现）。**sparse 系列（`SPARSE_PHYS_ALLOC/FREE` 50/51、`SPARSE_VIRT_ALLOC/FREE` 52/53、`SPARSE_BIND` 54、`GPU_SPARSE_COMMAND` 55）在 6.6 通用表里是 `NULL`，落到 adreno 表 `-ENOTTY`：不需要规则**（V11） |
| 非 kgsl | `'b'` DMA_BUF_IOCTL_SYNC / SET_NAME / EXPORT/IMPORT_SYNC_FILE；`'>'` SYNC_IOC_MERGE（`fd2` FD_IN + `fence` FD_OUT）/ FILE_INFO（`sync_fence_info` 数组，INOUT，两次调用）/ SET_DEADLINE；`'H'` DMA_HEAP_IOCTL_ALLOC（`fd` FD_OUT）；`lseek(SEEK_END)`（dma-buf 查大小）；`read/write` 弹跳 ≤ 64 KB | 全部挂在 hostfd 包装文件上 |

**规则表的最终依据是 G0B 的真实 ioctl 追踪**（14.8 `trace.real`），上表是「内核源码（5.10 + 6.6）+ Turnip 推断」，不是 blob 实测 [侦][侦6]。G2 的 `/proc/kgslpt` 日志要与 G0B 追踪逐条对账（同一份 blob、同一个内核，两份应一致，有差异的就是规则或客户机环境的问题）。

### 6.3 未知 ioctl

默认 `-ENOTTY` + 日志。开发参数 `kgslpt.raw=1`（原始指针模式，带 `pr_warn`）只在 G2 / 排查时用，**发布构件里编译掉**，G6 门槛里明列。

---

## 7. mmap

**这是整个方案里最危险的一点**（侦察和三份设计都指向它，V1 / V2 / V3 已核）。

1. `kgslpt_mmap` 只在借用进程里工作（否则 `-ENODEV`）；`vm_flags |= VM_IO|VM_PFNMAP|VM_DONTEXPAND|VM_DONTDUMP|VM_DONTCOPY`（fork 不继承，与 kgsl 自身一致 [侦]）。
2. **选址由客户机做，宿主只验证**：宿主 kgsl 的 `get_unmapped_area` 只看得到宿主 mm 里已映射的页，看不到客户机尚未缺页的 VMA。`file_operations.get_unmapped_area` 在客户机 VMA 树里自下而上找 [64 GB, 256 GB) 内的空位（V4），`align_mask` = 该对象的 kgsl 对齐 − 1。**kgsl 的对齐只会是 {4 KB, 64 KB, 1 MB, 2 MB}，上限 2 MB**（`kgsl_get_align()`：`bit ≥ ilog2(2M) → 2M；≥ 1M → 1M；≥ 64K → 64K；否则 4K`，`kgsl.c:4848`；对象大小 ≥ 2 MB 设 2 MB、≥ 1 MB 设 1 MB、≥ 64 KB 设 64 KB，导入对象最大 1 MB，`kgsl.c:3358-3361 / 3699`；**[侦6]**），所以**不需要「翻倍到 64 MB 再试」的分支**：对齐由 `GPUOBJ_INFO.flags` 里的 `KGSL_MEMALIGN` 位或按 size 规则推出，**源码（`get_svm_unmapped_area`：「Even fixed addresses need to obey alignment」）说 `MAP_FIXED` 地址也要满足对齐，但 [手机] G0B `kgsl.svm` 证伪了：`unaligned=ok`（64 KB 对象放在只 4 KB 对齐的地址也成功），`align4k / 64k / 1m / 2m` 的最小成功对齐全是 `4k`——这台手机上宿主不强制对齐**，所以选址**不要求对齐，也不需要「对齐失败重试」**（G2 用 4 KB，对象自然对齐无害）。选好后**当场**对宿主 `mmap(addr, len, prot, MAP_SHARED|MAP_FIXED, hostfd, pgoff<<12)`（先 `um_tlb_sync`，持写锁）。宿主错误码（**[侦6]**，窗口外 / 低于下界 / 跨上沿的真实返回值 [手机] G0B：全是 `ENOMEM`，同对象重映射 `EBUSY`；被别的 GPU 对象占用时 [待手机]）：**窗口外、跨窗口边界、已被别的 GPU 对象占用 → `-ENOMEM`**（`kgsl_iommu_set_svm_region`：`iommu_addr_in_svm_ranges()` 假或与红黑树里的条目重叠都返回 `-ENOMEM`，**不是 `-ERANGE`**）；宿主 mm 里该地址已有映射且用 `MAP_FIXED_NOREPLACE` → `-EEXIST`；`-EBUSY` = 该对象已有 GPU 地址（V1）→ 直接返回；`-ERANGE` 的**真正原因是 `len != footprint`**（CPU-map 对象必须用 `mmapsize`；非 CPU-map 对象允许 `footprint` 或 `size` 两种长度），不是对齐，不重试。选址失败（`-ENOMEM/-EEXIST`）→ 候选后移，≤16 次。选址阶段做宿主 mmap 是因为只有这里能重试。窗口外的非 CPU-map 对象不受窗口限制（GPU VA 在 [256 GB, 512 GB)，不要求与 CPU 地址相同），同样 `MAP_FIXED` 到客户机选的地址。**6.6 另有一处内核内部重试**：`-ENOMEM` 时 `flush_workqueue(kgsl_driver.lockless_workqueue)` 后再试一次，用户态看不到。
   - 窗口与客户机布局：客户区 task_size = 320 GB（[侦] cohost.md），PIE 可执行文件从 ~213 GB 起（[侦]）也落在窗口内，所以窗口并非空的；选址是找洞，不是假定为空。窗口压力（WebView 之类越过 256 GB）[待手机]，`/proc/kgslpt` 记录重试次数。**ColorOS 钩子已不是问题**：5.10 里 `OPLUS_FEATURE_VIRTUAL_RESERVE_MEMORY` 的 `update_oom_pid_and_time()` 在 6.6 这棵树的 graphics-kernel 里已整段删除（grep 无命中；它在 5.10 里只是记账，本来也不改选址返回值）。**GPU VA 在客户 `mmap` 那一刻才由宿主 `mmap` 决定**（`gpuaddr` 在 mmap 之前恒为 0，[手机] G0A 的 `svm_identity` 要在 mmap 之后用 `GPUOBJ_INFO` 才能取到），所以选址当场做宿主 mmap 这一点不能延后到缺页。
3. **躲冲刷（补丁 0068，V1+V2）**：`um_cohost_flush_user` 遍历 `[s,e)`，把设备 VMA 从待冲刷范围里减掉，只对剩下的段 `os_cohost_drop / os_cohost_shoot`。`cohost_devmaps==0` 的进程走原路径，零额外开销。**不能靠「缺页后重映射」兜底**：对 SVM 对象重映射必得 `-EBUSY`（V1），所以 `fault` 回调只对非 SVM 对象（dma-buf、非 CPU-map）有效，对 SVM 对象 `VM_FAULT_SIGBUS`。**G2 实际落地**：`fault` 对所有设备 VMA 一律 `SIGBUS`，不 `WARN_ONCE`（客户机进程能触发的东西不该能刷内核日志）；用户态缺页计 `faults`（`/proc/kgslpt` 的 `fault_sigbus`，并 `pr_warn_ratelimited`，它出现就说明设备映射被冲掉了，即下面「已知缺口」），内核态访问（`fault_uaccess`）单独计。**已知缺口（0068 之前）**：设备 VMA 没有 PTE，所以任何 `um_cohost_flush_user`（`mm_users > 1`：fork、成批 munmap / mprotect / madvise、`flush_tlb_batched_pending`）都会把宿主映射永久冲掉，之后客户机访问得 `SIGBUS`。G2 单线程不 fork，碰不到；G3 前不要让借用进程多线程 / fork 之后继续用设备映射。
4. `vm_ops->close`：home 进程直接 `os_cohost_drop(start,len)`，否则 `os_cohost_shoot`（补丁 0057）；`mremap` / 部分 `munmap` / `mprotect` 拆分拒绝。进程退出和 exec 的整段 `os_cohost_unmap_guest()` 会带走设备映射，宿主 kgsl 的 VMA close 正常引用计数。
5. **已知局限**：客户内核自己读写设备 VMA 地址（`read()` 到 GPU 缓冲、`process_vm_readv`、ptrace peek）走客户页表，没有 PTE，会 -EFAULT；真 Android 上这是能行的。影响面窄，先接受，`fault` 里计数（`kernel access to device vma`）；若有人踩到，补 uaccess 回退（对设备 VMA 直接用宿主地址 `memcpy`，借用进程里成立）。
6. **分级**：G2 的自检程序是单线程、不 fork，`mm_users==1` 时 `um_cohost_flush_user` 本来就不 munmap（`tlb.c`，[核]），所以 G2 **不依赖 0068**，先用最小改动看到「客户机真的碰到了 kgsl」；0068 + 多线程回归在 G3。
7. cache 一致性：UML 在 arm64 宿主上原生执行，缓存维护由宿主 kgsl / dma-buf 做，客户机里**不做任何 cache 维护**；WRITEBACK 映射靠转发的 `GPUMEM_SYNC_CACHE` / `GPUOBJ_SYNC` / `DMA_BUF_IOCTL_SYNC`。[推]
8. dma-buf fd 的 mmap（hostfd 包装文件）走同一条 `um_hostdev_mmap`，不要求 SVM 窗口，用默认 `get_unmapped_area`；可重映射。**对 kgsl fd 自己 `mmap` 一个导入对象永远 `-EINVAL`**（V10：宿主的语义，kgslpt 原样返回，不用实现）；客户机里的 Adreno blob 对 gralloc 缓冲做 CPU 访问 mmap 的是 dma-buf fd（经 hostfd 包装文件）。
9. **缓存一致性的新变量 [侦6]**：Adreno 830 = `adreno_gpu_core_gen8_6_0`，features 含 `ADRENO_IOCOHERENT`，`device->dev->dma_coherent = true`（`CONFIG_QCOM_KGSL_IOCOHERENCY_DEFAULT`），导入的 dma-buf 跳过 CPU cache 维护。转发层只透传 `SYNC_CACHE` / `DMA_BUF_IOCTL_SYNC`，不受影响；但 G4 的像素回读对拍要把「IO-coherent」与「非 IO-coherent 缓存模式」两种都测。
10. 全局区变大：`KGSL_IOMMU_GLOBAL_MEM_SIZE` 20 MB → 60 MB（在 `MEMSTORE_TOKEN_ADDRESS` 下方，与 SVM 窗口不重叠），只影响 GPU 侧，不影响客户机选址。

---

## 8. 同步：fence、poll、阻塞

- **fd 翻译**是核心机制：`hostfd_wrap`（宿主 fd → 客户 fd）、`hostfd_lookup`（客户 fd → 宿主 fd，只认自己的 fops）、`release` 时 `os_close_file`。宿主 fd 表共用，**客户进程退出不会自动关宿主 fd，必须靠 `release`**；每个包装 fd 在 `/proc/kgslpt` 登记，开机自检、关机时对账（泄漏 = 摘要标红）。
- **poll**（`libsync`、Looper、SF 都会对 sync_file 做 poll/epoll）：`poll_wait` + 宿主 `ppoll(timeout=0)`；首次 `poll_wait` 时懒登记 `um_request_irq(UM_IRQ_ALLOC, host_fd, IRQ_READ, …)`（goldfish_pipe 已有此机制，`goldfish_pipe_kern.c:493` [侦]），宿主 fd 可读 → 唤醒客户机等待队列。sync_file 就绪是一次性单调的，边沿触发够用。**UML sigio 的唤醒延迟没测过 [手机]**（G2/G3 测）；第一版允许延迟高，present 的 acquire fence 先不转发宿主，由客户机 HWC 自己 poll。
- **阻塞型 ioctl**（`WAITTIMESTAMP_CTXTID`、`TIMELINE_WAIT`，GPU_COMMAND 资源紧张时也可能）：客户 CPU = 宿主线程，睡在宿主 ioctl 里这个客户 CPU 就被占住（`PREEMPT_VOLUNTARY` 不可抢占），SIGKILL 也叫不醒；借用进程时钟信号处理函数是 `SA_RESTART`（`cohost.c:1385` [侦]）。**[侦6] 宿主 kgsl 的两条等待路径都是可中断等待，被信号打断返回 `-ERESTARTSYS`**（`wait_event_interruptible_timeout` / `dma_fence_wait_timeout(…, true, …)`，V12），所以带 `SA_RESTART` 的处理函数下宿主内核会**自动重启系统调用，用户态看不到 `EINTR`**（**G3 要处理**：G2 的转发层对宿主 ioctl 只调一次、不重试，没带 `SA_RESTART` 的信号会让它得 `-EINTR` 原样回给客户机；G3 要么在转发期间挡掉时钟信号，要么只对幂等的 cmd 重试，非幂等的绝不重试）；这和原先设想的「宿主返回 `-EINTR`、驱动自己循环」不同，**驱动不要自己对 `-EINTR` 循环 64 次**（拿到 `-EINTR` 说明处理函数没带 `SA_RESTART`，如实返回给客户机 libc）。**重启时 `timeout` 按原参数重新计时**：总等待可能超过请求值，打断足够频繁（时钟信号每 1 ms）时一个长超时甚至可能永远等不完——这是 G0B `kgsl.wait` 要量的（带上限的 `setitimer`）。实际行为仍是 [待手机]。
  - **`WAITTIMESTAMP_CTXTID` 的 `timeout == 0` 是永久等待**（`adreno_drawctxt.c:160-163`），**不是**「立即返回」；`TIMELINE_WAIT` 的 `tv = 0` 才是「只查询」（未触发 `-EBUSY`），`tv_sec ≥ KTIME_SEC_MAX` 永久。切片循环里「剩余时间归零」要改成**不再发宿主调用**，不能把 0 传给宿主 `WAITTIMESTAMP`。超时 `-ETIMEDOUT`；context 被置无效 `-EDEADLK`；已 detach `-ENOENT`。
  - **第一版切片**：把超时切成短的宿主等待（**[手机] G0B：宿主按 jiffy 取整，`HZ=250`，一格 4 ms：请求 1 ms 实得 3.9 ms，请求 5 ms 实得 8.0 ms，所以最短一片实际 ≥ 4 ms，不是 2 ms**；客户机信号 / SIGKILL 的响应最坏一片约 4 ms，可接受），片间 `cond_resched()` 并检查 `signal_pending`（有信号 → `-ERESTARTSYS`），剩余时间累计。
  - **第二版事件化（G6）**：`TIMESTAMP_EVENT(FENCE)` 拿到 sync_file → 走 poll/sigio，不占 CPU；额外一次宿主 ioctl + 一个 fd，是否值得由 G4 / G6 的 CPU 占用数据决定。
  - 宿主 `TIMELINE_WAIT` 被 SIGALRM 打断时到底返回 EINTR 还是透明重启 [待手机]（G0B `kgsl.wait` 跑过了，但摘要没贴 `restart_a / restart_b`，要取原始日志 [缺]）；测法是（用 timeline 而不是 `WAITTIMESTAMP`：前者是纯软件 dma_fence，不碰 GPU 上下文，对无效上下文的 `WAITTIMESTAMP` 在老式路径上可能触发内核 `WARN`，G0A 已去掉）。
- 栅栏产生：Adreno EGL 的 `eglDupNativeFenceFDANDROID`、Vulkan sync-fd 信号量 → kgsl `TIMESTAMP_EVENT / SYNCSOURCE_CREATE_FENCE / TIMELINE_FENCE_GET` → `FD_OUT` 包装；GPU 侧消费（`GPU_COMMAND` 的 syncpoint.fence）不阻塞客户 CPU。**返回 fd 的 kgsl ioctl 全表 [侦6]**：出 = `SYNCSOURCE_CREATE_FENCE` 的 `fence_fd`、`TIMESTAMP_EVENT` 经 `priv` 写回的 fence fd（type=FENCE）、`TIMELINE_FENCE_GET` 的 `handle`、`GPUMEM_BIND_RANGES` 的 `fence_id`（仅 `BIND_ASYNC|BIND_FENCE_OUT`）；入 = `SYNCSOURCE_SIGNAL_FENCE`、`GPU_COMMAND` / `GPU_AUX_COMMAND` synclist 里 `kgsl_cmd_syncpoint_fence.fd`、`GPUOBJ_FREE` 经 `priv` 的 `kgsl_gpu_event_fence.fd`、`GPUOBJ_IMPORT` 的 dma-buf `fd`、旧的 `MAP_USER_MEM`。**没有任何 kgsl ioctl 返回 dma-buf fd 或 kgsl 自己的 fd**（`GPUOBJ_*` 返回的是 id），与 6.2 一致。6.6 还引入 `kgsl_hw_fence_*` / `KGSL_SYNCOBJ_HW`（synx / msm_hw_fence，gen8 硬件调度）：内核内部的硬件 fence，没有 UAPI，转发层看不到，但 `GPU_COMMAND` 在 queue 满时的阻塞行为是否因此与 5.10 不同 [待手机]（G0B 追踪的 `trace.block`）。
- GPU 复位：`GETPROPERTY(GPU_RESET_STAT)` 原样透传；复位期间 App 自己的 UI 也会卡 [推]，无法隔离。

---

## 9. 出图

沿用侦察笔记的 **P1**（全公共 API，API 29，release 回调 API 36 [核 V7]），分三小步，每步可单独在手机上看到结果。

1. **PresentWorker 自环（G0A 只确认接口在，自环本身在 G0B `surf.loop`）**：`ASurfaceControl_createFromWindow(SurfaceView 的 ANativeWindow)` 建子层，`ASurfaceTransaction_setBuffer(txn, sc, ahb, acquire_fence)` + `setBufferWithRelease`（`dlsym`，A16 才有）。**[手机] G0A：`createFromWindow=1 setBuffer=1 setBufferWithRelease=1`，三个接口都在**；`surf.loop` 里用 CPU 画的渐变 AHB 每 vsync 换一块，测实际帧间隔与「一帧一释放」是否成立（14.8）。G5 把这段代码原样搬进 `android/gfx/vmpresent.cpp`。
2. **客户机测试客户端（不需要 Adreno）** `android/gpu/vmpresent-test.c`：经 `vmpresent` 向宿主要 N 块 AHB（宿主 `AHardwareBuffer_sendHandleToUnixSocket` 取出 payload 与 dma-buf fd，同进程 socketpair，fd 已在共享表里），客户机把宿主 fd 包成客户 fd、mmap，CPU 画 60 Hz 色条，present，用 release 回调同步。回答 fence 语义、缓冲轮转（3–4 块）、子层帧间隔。
3. **真合成**：
   - **[手机] G0A 的缓冲数字**：分配 1440×3168 RGBA8888 成功，`stride=1472`（宽度对齐 64 像素 = 23×64，线性缓冲也这样，**不能据此推出 UBWC**），导出 dma-buf **`fds=2`**（数据 fd + 元数据 fd，QTI `qdMetaData`；`HOSTFD_IMPORT` 必须两个 fd 都转，元数据 fd 的内容（UBWC 标志、stride 等）mapper 也会读，不是不透明的垃圾），句柄往返 / 导入 kgsl 成功。总缓冲 1472×3168×4 ≈ 18.7 MB / 块，3 块轮转 ≈ 56 MB（**[手机] G0B：`p2r` p99 = 1.94 个 vsync，3 块缓冲没有余量，client target 按 4 块设计，约 75 MB**，纳入 G6 内存预算）。**重要的盲区**：G0A 的分配带了 `CPU_READ_RARELY | CPU_WRITE_RARELY`，QTI gralloc 对要 CPU 访问的缓冲通常不启用 UBWC [推]，而 `row_match=1` 恰好说明测到的是可直读的线性布局；**真正的 client target（`GPU_FRAMEBUFFER | COMPOSER_OVERLAY`，无 CPU 用途位）很可能是 UBWC，完全没测**，G0B 补（`ahb.*.gpu` 变体 + `ahb.egl_import`）。
   - **route H 分配**：`vmgralloc`（客户机 IAllocator 代理）`allocate()` 转给宿主 `AHardwareBuffer_allocate`（用途位 `GPU_FRAMEBUFFER | GPU_SAMPLED_IMAGE | COMPOSER_OVERLAY`，gralloc 与 AHB 用途位同值，VENDOR 位透传；先 `isSupported`），宿主用公共 `sendHandleToUnixSocket` 取出句柄字节和 fd，客户机把宿主 fd 号 `HOSTFD_IMPORT` 成客户 fd、按 `'GB01'` 魔数 + `numFds/numInts` 重建 `native_handle_t`（**其余整体当不透明字节**，不匹配就失败回退）。客户机里用**手机自己的 QTI mapper** `importBuffer`——**它是否接受这样重建的 `private_handle_t`（magic / pid / id 校验）是整条出图线的核心未知 [手机]**。
   - **`vmhwc`**：AIDL composer3 client-only，`validateDisplay` 全部改 CLIENT；`presentDisplay` 把 client target 句柄（`HOSTFD_EXPORT` → 宿主 fd 号）+ acquire fence + 序号发给宿主；present fence 用**现有 goldfish_sync 时间线**（`vmgfx.cpp` 已有这套，V9），宿主在释放回调里 `SYNC_INC`，所以 SF 等的 present fence 是真的「上一块缓冲宿主不再读了」。**guest vsync 直接由宿主 `AChoreographer_postVsyncCallback`（API 33）驱动，不先用 `androidboot.qemu.vsync` 定时器**（[手机] G0B：面板实际 60.3 Hz，60.000 Hz 的定时器会以 0.3 Hz 拍频每约 3.3 s 重复 / 丢一帧；宿主 vsync 回调经 UML 中断传给客户机多约 0.1–0.2 ms，相对 16.7 ms 可以接受）。
   - **宿主**：`fstat(宿主 fd).st_ino` → 缓冲表 → `AHardwareBuffer*`，`dup(acquire_fd)` → `setBuffer`。UBWC 由手机显示管线原生处理，不占宿主 GPU，不需要宿主 EGL 上下文。
4. **退路**：QTI mapper 拒绝 route H 句柄 → 退到 P2（宿主 `eglGetNativeClientBufferANDROID` → EGLImage → 纹理 → 全屏 quad，复用 vmgfx 的 EGL 上下文；代价是宿主 GPU 多一次全屏读写和一帧延迟）；仍不行 → 显示面用 CPU 拷贝，仅作对拍，此时直通的帧率意义不大。
5. 与 gfxstream 互斥（同一个 SurfaceView 窗口）：直通模式客户机不连 `pipe:opengles`，gfxstream 的 `RenderLib` 本来就是首个连接才 `initRenderer`（`vmgfx.cpp:984-1050`），不占资源；切换 = 重启虚拟机。

---

## 10. 客户机 ROM 与厂商库

> **后续研究（2026-12-13）**：下面「客户机 ≥ A16」是本文当时的保守假设，之后的静态分析显示厂商库在**链接层**只差 libc++ 的 4 个符号即可在 A14 上加载，真正的耦合是 QTI mapper 句柄协议；另给出对所有安卓版本（A8.1–A17）的分级方案（手机原厂库 / 开源 Turnip + ANGLE / 改进的 gfxstream 转发，开机探测选档）。详见 [gpu-all-versions.md](gpu-all-versions.md)。本节原文未改，其结论以该文档的 E1 / E0 实验为准。

- **版本（客户机 ROM 的硬约束）**：roadmap 规则「ROM ≥ 手机系统」。手机是 Android 16（API 36，G0A 的 `dev.build`），当前客户机是 android-34 emulator 镜像（Android 14），`SystemImport` 导入 GSI 只换 system、vendor 仍是 emulator 的 [仓库]。所以**这台手机现在会被判回退到 gfxstream**。要让直通有意义：(a) **A16 GSI（任务 #63「导入 GSI」同一件事）——这是 G1 / G4 / G5 的硬前置，不是可选项**；(b) 用 G1 实测证明 A16 的 Adreno 库能在 A14 system 上加载到「open kgsl」那一步——**G0A 之后这条放宽路线大概率走不通，只当 G1 的一次便宜试验（`dlerror` 全文有信息），不当主路线**。依据：G0A 的 `lib.core` 给出手机的 mapper 是 **`mapper.qti.so`**（[手机] 文件名），这个命名是 AIMapper（IMapper 5，stable-C）库的形态，而 HIDL mapper 4 的实现叫 `android.hardware.graphics.mapper@4.0-impl-qti-display`；AIMapper 随 Android 15 引入 [推，没读 libui 源码]，若如此 **A14 的 libui / `GraphicBufferMapper` 加载不了它**，客户机系统至少要 A15（实际要对上手机 vendor 库依赖的系统库版本，≈ A16）。另外 allocator 是 binder 服务（`vendor_hal` 域），App 读不到也起不了它，所以客户机必须自己提供 `vmgralloc`（设计本来就如此）。**`GpuGate` 的版本规则因此写成**：客户机 `ro.build.version.sdk ≥ Build.VERSION.SDK_INT`，**或** 本 (手机 fingerprint, ROM fingerprint) 组合上 G1 dry-load 已记录 PASS。roadmap.md 里那句话不动，这是它的可实测放宽（预期用不上）。
- **G1 对 A16 GSI 的依赖与它的未知 [仓库]**：仓库里 `SystemImport` 导入 / `VmEngine.importSystem()` / `VmConfig` 的 `gsi:<编号>` 都有，A14 `aosp_arm64` GSI 开过机（README v60）；**没有任何 A15 / A16 GSI 导入后开机的记录**，任务 #63 仍在进行；vinit 的 VINTF 内核补丁只按 A14 的 `libvintf.so` 反汇编做过（`VINTF_MIN_LEVEL 6`，`vinit.c:266-278`），A16 框架兼容矩阵级别更高，行为可能不同。A16 GSI + A14 emulator vendor 的组合有一串未知，**都不是直通本身的问题，但都会挡住 G1**：VINTF / FCM（Treble 允许 vendor 比 system 旧几代，但没有读 A16 的规则 [推]）、APEX（需要 loop 设备，A16 的 APEX 集与 bpfloader 行为没验过）、SELinux 兼容映射（A14 vendor 策略 vs A16 plat 策略）、A16 init 对内核特性的要求、UML 内核发行号与 A16 对 KMI 的期望（`-mainline` 技巧是否仍有效）。**建议 #63 的验收条件给直通加一条：A16 GSI 在 cohost 下 5 次开机 ≥ 4 次 `sys.boot_completed=1`**（正好是 G1 门槛第二句），并把 `ro.build.version.sdk`、`ro.vendor.api_level`、VINTF 报错行抄进摘要。**G2、G3 不依赖 GSI**（回归程序是静态的 `kgslpt-selftest`，由 vinit 起，和 `cohost-hello` 同一套路，不需要 Android 开机），可以和 #63 并行。
- **vendor**：保持 android-34 emulator 的，再叠手机的 Adreno 库（Treble 允许 vendor 比 system 旧，但这条本仓库没验证过，是 G1 的第一个问题）。VINTF/FCM 不匹配时 vinit 补「加 HAL」（现有 `strip_hals` 只会删）。
- **要放进客户机的库（运行时读，不入库）**：以 G0 在 EGL / Vulkan / AHB 初始化**之后**读到的 `/proc/self/maps` 里 `/vendor` 库实测为准，再做 `DT_NEEDED` 闭包；预期包括 `/vendor/lib64/egl/{libEGL_adreno, libGLESv2_adreno, libGLESv1_CM_adreno, eglSubDriverAndroid, libq3dtools_adreno}.so`、`libgsl.so`、`libadreno_utils.so`、`libllvm-*.so`、`libCB.so`、`hw/vulkan.adreno.so`、QTI mapper（**[手机] 这台是 `hw/mapper.qti.so`**）、`libqdMetaData.so`、`libgralloc.qti.so`、`libdmabufheap.so` 等 [推，名字以 maps 为准]。**不是 `same_process_hal_file` 的文件（QTI allocator 服务二进制、vintf、rc）app 多半读不到 [推]，所以 allocator 用自己的 `vmgralloc`。**
- **交付**：`VendorOverlay` 复制到 `shareDir()/gpu-vendor/`（App 私有目录，不进 git / APK / 备份 / 上传，日志只记文件名与哈希），vinit 在客户机里 bind 覆盖；hostfs 上 `PROT_EXEC` 映射与冷启动加载 100+ MB 库的耗时 [手机]，不行就拷 tmpfs（约 100–200 MB 内存 [推]）。ColorOS 更新 `/vendor` 后以 manifest 校验重建。
- **属性与节点**：`vm.prop.ro.hardware.egl=adreno`、`ro.hardware.vulkan=adreno`、`ro.board.platform=<手机值>`、`ro.opengles.version`（`ro.*` 追加到 build.prop 后能否压过 vendor 原值要实测 [手机]）；`/dev/kgsl-3d0` 由驱动 `misc_register`（客户机 vendor 没有高通 ueventd.rc，权限在驱动里设，vinit 再 `chmod 0666`）；Adreno 库启动时读的 `/sys/class/kgsl/*`、`/sys/devices/platform/soc/*kgsl*` 在客户机里不存在，**G0 的 sysfs 清单告诉我们要在 vinit 里用 tmpfs 伪造哪个最小子集**（内容取手机同路径值，运行时读）。
- **客户机 SELinux**：现在是 `androidboot.selinux=permissive`（`VmEngine.java:1047` [核]），所以客户机侧 avc 暂不阻塞；改 enforcing 要补 `kgsl-3d0` 的 file_contexts。
- **zygote 不能持有 kgsl fd**（否则所有 app 共用一个 process_private 和页表，SVM 地址互踩）：A16 `preloadOpenGL` 只做 `eglGetDisplay` [推]，G4 里 `ls -l /proc/<zygote>/fd` 确认；有就 `vm.prop.ro.zygote.disable_gl_preload=1`（A12+ 开关 [推]）。

---

## 11. 回退到 gfxstream

回退动作都是「别用直通」，不是「修直通」。三层：

1. **开机前（App，`GpuGate.decide()`）**，任一条不满足 → gfxstream 并把原因写进摘要：运行模式是同址快速模式（经典一律 gfxstream）；版本规则（第 10 节）；G0 缓存（同 `Build.FINGERPRINT`）全部关键项 PASS；`/dev/kgsl-3d0` 仍可 open；`AHardwareBuffer_isSupported`；vendor 暂存成功；上次没有「直通开机失败」标记。通过 → `androidboot.vm.gpu=pass`。用户可强制 `gpuMode=gfxstream`。
2. **开机早期（vinit）`vmgpu_probe()`**：经 kgslpt 打开 kgsl、`GETPROPERTY(GPU_MODEL)`、`GPUMEM_ALLOC_ID` + SVM mmap + 读写 + free，全过才写 `ro.hardware.egl=adreno` 并启 `vmgralloc / vmhwc`；任一步失败 → 写 `emulation`，等于现状（打 `VMGPU FALLBACK <原因>` 到控制台，App 的控制台行监听器把宿主切回 gfxstream）。
3. **看门狗**：`sys.boot_completed` 超时，或 surfaceflinger / allocator 在 boot_completed 前崩溃 ≥ 2 次 → App 写 `gpu.failed=<原因>` 进 `VmConfig`，下次自动 gfxstream，摘要写明，用户手动重置才再试。
4. **运行中**：不热切换（EGL 驱动一旦选定不换，present 路径也不同）。kgslpt 对未知 ioctl 返回 `-ENOTTY` **故意不吞错**，客户机 EGL 初始化失败会让应用崩，崩溃是信号不是缺陷。GPU 复位（`GL_GUILTY_CONTEXT_RESET`）按真安卓语义交给上层。宿主 fd 泄漏计数超阈值 → 摘要标红。故障注入参数 `kgslpt.fail=open|ioctl|mmap|wrap`（让对应宿主调用返回 -EIO，验证回退路径）。
5. 云端没有 Adreno，CI 永远走 gfxstream + llvmpipe；**云端能做的只有编译、host gcc 单测（规则引擎）、NDK 编渲染器，不启动 UML / QEMU，不编内核**。

---

## 12. 安全取舍

- **只在 cohost 快速模式成立。** 该模式本来就没有「客户机用户态 ↔ UML 内核」的内存隔离（roadmap「取舍」、cohost.md 第 9 节：客户机里的恶意程序理论上能改内核内存），所以直通没有新增「客户机能改内核」这条边界。**但新增**：
  1. **客户机里每个进程握有手机 GPU 驱动的原始访问**：能提交任意命令流、导入自己有的 dma-buf、分配 GPU 内存、读性能计数器，并能针对手机内核 kgsl 驱动做漏洞利用（Qualcomm GPU 驱动历史上有 UAF / 越界类 CVE）。后果的上限等于 App 自己（同 uid、同 SELinux 域 untrusted_app）去调用 kgsl——**不越过 App 沙盒**，AOSP `app.te` 本来就给所有 App `gpu_device` rw [侦]。新增的是「客户机里装的不可信 App 可达」。
  2. **客户内核里的转发状态不可信**：`hostfd` 里的宿主 fd 号存在客户内核内存里，快速模式下客户用户态能写客户内核内存，被攻破的客户程序可以伪造 `host_fd`，对 App 进程的任意宿主 fd（数据库、socket、私有文件）发 ioctl / mmap / read。这与「快速模式下客户机沦陷 = App 进程沦陷」是同一条（cohost.md 第 9 节），不是新边界，但直通放大了这条路径可用的能力。
  3. **GPU 级 DoS**：客户进程能让 GPU hang，kgsl 复位会让 App 自己的 UI 卡（卡多久是 [手机] 未知）；耗尽 GPU 内存会让 LMKD 杀整个 App（kgsl 内存记在 App 的 cgroup 下）。
- **隔离的好处**：kgsl 按宿主 tgid 建页表，GPU 地址空间在客户进程之间仍然隔离。
- **缓解（设计里内置）**：驱动只打开写死的固定路径（`/dev/kgsl-3d0`、`/dev/dma_heap/system*`），客户机不能让它打开任意宿主路径；ioctl type 白名单 + 默认拒绝未知号；`hostfd_lookup()` 只认自己的 fops；所有 count / size 有上限；**bounce 模式下宿主内核只读写 kmalloc 缓冲，客户机传来的任意指针不会直接成为宿主内核的 `copy_from_user` 参数**；非借用进程一律 `-ENODEV`；`kgslpt.raw` 发布版编译掉。
- **厂商库**：只在用户自己手机上运行时从 `/vendor` 读到 App 私有目录，不进仓库、不进 APK、不上传、不进备份，随虚拟机删除；探针 / 摘要里不放设备标识（无序列号、IMEI），只放通过 / 失败、库名、哈希前缀。
- **默认关**，每台虚拟机单独开关，打开时 App 内明示：「虚拟机内的应用将直接访问手机 GPU，仅对可信的系统和应用开启」。安装不可信 App 的虚拟机不应开。

---

## 13. 里程碑与验收门槛

通用方式：开发者选项里一个按钮 → 引擎跑 → 诊断摘要里出现 `==GPU 直通探路==` 一段 → 用户贴给 lead。云端只做编译 / 单测。**所有台阶工作量按「一名熟悉本仓库的工程师」，不含手机往返等待；手机往返（装包 → 跑 → 贴摘要）预计共 30–50 次，是日程的主要不确定量。**

| 级 | 交付 | 手机上怎么测 | 看哪个数字（门槛） | 不过怎么办 | 工作量 |
|---|---|---|---|---|---|
| **G0A 手机探路（已完成）** | `kgslprobe` + `libgpuprobe` + `GpuVerdict` + 摘要段（14.7） | 开发者选项「GPU 直通 G0 探路」，约 20 秒，不开虚拟机 | NO_GO / GFXSTREAM_ONLY / PASSTHROUGH_CANDIDATE / UNKNOWN 判决 | — | **v113 已在真机跑过：PASSTHROUGH_CANDIDATE（14.7.1）；只排除了便宜的失败** |
| **G0B 手机探路（14.8，已实现，v114 真机跑过：门槛硬项全过，14.7.2）** | `trace.real`（独立进程 + seccomp TRAP）、`kgsl.svm` / `kgsl.sync` / `kgsl.wait`、`surf.loop`、`ahb.*.gpu` / `ahb.egl_import`、`heap.matrix`、`kgsl.prop` 补 0x2C–0x32、可选 `mem.ramp`；G0A 勘误（`ahb.kgsl_import` 判据等） | 开发者选项「GPU 直通 G0B」，前台约 1–2 分钟（中间弹全屏测试画面十几秒），2–3 次手机往返 | **14.8.6 的 G0 门槛**：追踪完整（含 GL 与 Vulkan 各一次提交、`trace.unknown` 已人工评审）、SVM 窗口实测、`surf.loop` 默认刷新率 300 帧完成、`fwd_est` 有数 | `NO_GO` / `GFXSTREAM_ONLY`（14.4）→ 整条停在 gfxstream；只是显示面不行则继续（P2） | 2–3 周（含手机往返） |
| **G1 客户机「只加载」**（**硬依赖 A16 GSI 能在 cohost 下开机，见第 10 节**） | `VendorOverlay`、vinit 覆盖、`vmgpu-dryload`、A16 GSI 开机（并入任务 #63） | 开发者选项「G1 只加载」（重新开机一次，带 `vm.gpu.overlay=1 vm.gpu.dryload=1`，经典 / 同址均可） | 至少一种 ROM 上（**A16 GSI 为主；A14 现状只作一次便宜试验，预期失败**，第 10 节）：`libEGL_adreno / libGLESv2_adreno / libgsl / vulkan.adreno / mapper` 全部 `dlopen(RTLD_NOW)` 通过并 `eglInitialize` 走到 `open /dev/kgsl-3d0 → ENOENT`；该 ROM 在 `cohost=all` 下 5 次开机 ≥ 4 次 `sys.boot_completed=1`；记录 hostfs `PROT_EXEC` 是否可用与冷加载耗时 | 两种 ROM 都不过 → **NO_GO**，把 `dlerror` 全文交给下游判断是否做垫片库 | 2–3 周 |
| **G2 内核转发最小闭环（3a）**（**G0 已过，2026-12-13 起进行中，范围见 13.1**；不依赖 GSI，可与 #63 并行） | 补丁 0067 + 0070（弹跳 + 顶层结构，不做 raw 模式，见 13.1）+ 0072 自检；`kgslpt-selftest` | 同址模式开机带 `vm.gpu.selftest=only`（`=1` 则测完继续开机）；摘要里 `G2 PASS/FAIL <步骤>` 与 `/proc/kgslpt` | 自检全 PASS：GETPROPERTY 与 G0 同一调用**逐字节一致**；ALLOC_ID + mmap 后 `GPUOBJ_INFO.gpuaddr == mmap 地址`（证明 CPU 地址 = GPU 地址，SVM 身份）；写读回一致；free/close 后 `/proc/kgslpt` 宿主 fd 计数 = 0；EFAULT 重试 = 0 或可解释；每次转发开销 **中位数 ≤ 10 µs 作 review 线、不作 fail 线**（预期 3–6 µs [推]；G0B 的 4.2 µs 只是下限，14.7.2.2） | 最可能败在 mmap 簿记：先停下修补丁，不进 G3 | 2–3 周 |
| **G3 内核转发完整（3b）**（**不依赖 GSI**） | 补丁 0068 + 0069、规则引擎与全部 A/B 类规则（依据 G0B 追踪）、阻塞切片（按第 8 节新语义）、`kgslpt.fail` 故障注入；host 单测 `bench/uml/tests/kgslpt/` | `vm.gpu.selftest=1` 的扩展项：多线程 + fork + ptrace 写后访问 kgsl 缓冲 | **云端**：host gcc 单测全绿 + `_Static_assert` 对 UAPI 头全过。**手机**：冲刷回归（多线程 + fork + ptrace 写）100 次 0 次 SIGBUS / 丢映射；1000 次 open/close 宿主 fd 对账 0 泄漏；`cohost=all` 5 连开不退化、`cohost-hello` / C3 开机不退化；`/proc/kgslpt` 未知 ioctl = 0（与 G0 追踪对账）；sync_file `poll` 唤醒延迟有数 | 0068 做不干净 → 限制为「只有单线程进程可用」（降级，意义大减）或放弃；其它项修 | 3–4 周 |
| **G4 Adreno 离屏**（依赖 G1 的 ROM，即 A16 GSI） | `gpu-hello`（GL + Vulkan）、属性 / sysfs 伪造 | `vm.gpu.hello=1`；摘要 `G4 PASS gles-readback / vk-readback / fence-poll` | GL 清屏 + `glReadPixels` 像素**逐字节**正确；`GL_RENDERER` 含 Adreno；Vulkan 清屏 + 拷回正确；100 次运行无泄漏；**每帧 ioctl 数 × 每次开销 ≤ 4 ms**（约占 16.7 ms 预算的 1/4，数字来自 `/proc/kgslpt` 计数；[推]，这是评估 60 帧可行性的第一个真实数字） | 库加载失败（符号 / 命名空间）→ 看 dlerror，评估垫片库或放弃；ioctl 开销超标 → 评估 vsyscall 式改写（写这条时 cohost.md 的「svc 改写」还没做；v128 起有 `cohost_svc=`，默认关，没在设备上跑过，而且只改 libc 的桩）再判断 | 2–3 周 |
| **G5 上屏**（依赖 A16 GSI；mapper / composer3 版本要 ≥ 手机的） | `vmpresent`、`PresentWorker`、`vmgralloc`、`vmhwc` | ① 开发者选项「直通上屏测试」（CPU 色条）；② `gpuMode=passthrough` 开机 | 桌面出画面且无撕裂；**30 fps 稳定持续 60 s**；present fence 语义正确（没有缓冲被两边同时写）；PresentWorker 帧间隔 p95 ≤ 2×vsync；`dumpsys SurfaceFlinger` 宿主侧看到子层 | QTI mapper 拒绝 route H 句柄 → P2；仍不行 → 显示面退化，直通停在「离屏」 | 5–7 周 |
| **G6 稳定、自动选择、发布判决** | `gpuMode=auto`、回退全链路、对账、WAITTIMESTAMP 事件化、vsync 对齐 | 「测流畅度」与 gfxstream **同场景同脚本**对比；一小时压力；故障注入按钮 | 滑动测试**平均 ≥ 55 fps、掉帧率 < 5%**，且 p95 帧间隔或宿主 CPU 占用相对**第 15 节并行轨之后的 gfxstream 基线**有明确优势；一小时无泄漏、无 GPU 复位崩溃；第 11 节全部回退路径在故障注入下验证；发布构件里 `kgslpt.raw` 已编译掉 | 帧率不达标 → 保留「实验功能」，默认仍 gfxstream | 2–3 周 |

**合计 ≈ 18–26 周。** 如果 G0 / G1 判 NO_GO，已花的只有 3.5–5.5 周，且没有一行内核补丁被浪费；G0 的追踪文件、AHB 自环、`GpuGate`，以及 G1 的 overlay 构造器，直接成为后面各级的输入。

**G0A 通过后的状态（[判]，不是数据）**：G0A 把「读得到、申请得到、基础对象能建」做实了，宿主侧的一票否决项（SELinux、页大小、库可读、AHB 导出 / 导入）一个都没触发；风险质量全部集中在客户机侧（G1 的 A16 库加载与 A16 GSI、G5 的 QTI mapper 句柄）和每帧开销（G4 / G6），这几项 G0A **没有任何信息**，G0B 也只能回答其中「每帧 ioctl 数 / 每次开销」的第一个估计。剩余关键路径：G0B（2–3 周）→ [G1 ← #63 A16 GSI] 与 [G2 → G3，约 5–7 周] 并行 → G4（2–3 周）→ G5（5–7 周）→ G6（2–3 周），**扣掉已完成的 G0A 后剩余约 17–24 周**，总量几乎没变——G0A 只排除了便宜的失败，没有缩短贵的部分；手机往返预计仍 30–50 次。主观概率（[判]）：到 G4 约 55–60%，到 G5（桌面出画面 30 fps）约 35–40%，到 G6 且「同场景赢过 gfxstream」约 20–25%。「界面 60 帧」的目标直通只是手段，第 15 节并行轨仍应优先。

**G0B 之后的状态（2026-12-13，[判]，不是数据）**：G0B 把宿主侧剩下的一票否决项基本清空了——提交 / 申请 / 同步对象创建的 SELinux 放行有实测（`trace.denied=0`，GL 21 + Vulkan 22 次 `GPU_COMMAND`）、两条未知 cmd 已解且无指针、SVM 窗口 / 错误码 / 对齐已量、无 CPU 位缓冲导入采样成立、宿主出图环路 300/300 完成。**所以宿主侧的风险从「未知」降到「已知且小」，规则表工作量也没变大**。但它**没有给客户机侧的任何一项增加信息**（A16 GSI 开机、A16 库加载、QTI mapper 句柄、客户机里的 blob 选的代码路径），也没有量真实 UI 工作负载（追踪只有一种玩具形状，`threads=1`），而且新增了一条约束：**3 块缓冲没有余量**（要按 4 块设计）。转发开销的 4.2 µs 是下限不是预测，但按 3–5 倍悲观系数每帧也在 4 ms 线内有 3–10 倍余量，这条线从「担心」降到「G2 / G4 复核」。剩余关键路径不变：G2 → G3（约 5–7 周）与 [G1 ← #63 A16 GSI] 并行 → G4 → G5 → G6，扣掉 G0A / G0B 后约 15–22 周；手机往返预计仍 30–50 次。主观概率（[判]，只上调了「宿主侧」那部分，不夸大）：G2 通过 ≈ 80%（最可能败在设备映射簿记 / 宿主 VMA 与 cohost 的交互）；到 G3 ≈ 70%；到 G4（客户机里 GL + Vulkan 离屏正确）≈ 58–62%（G0A 时 55–60%）；到 G5（桌面出画面 30 fps）≈ 35–40%（不变：宿主侧的好消息被 3 块缓冲无余量、A16 GSI 与 QTI mapper 两个未知抵消）；到 G6 且「同场景赢过 gfxstream」≈ 20–25%（不变）。**G0B 没有让「界面 60 帧」更近；它让「会不会死在手机侧」更清楚了**。第 15 节并行轨仍应优先。


### 13.1 G2 的精确范围（2026-12-13 起，进行中；步骤表与输出格式见 13.2）

**状态**：G0 门槛已过（14.7.2.1），G2 开工。G2 的目标只有一个：**让「客户机里一个静态程序 → `/dev/kgsl-3d0` → 宿主真 kgsl」这条最短链路在手机上走通一遍，并且有数字**。不提交 GPU 命令（G3 / G4）。

**G2 做什么**
- 0067 `um-hostdev-map`：新文件 `arch/um/kernel/hostdev.c` + `arch/um/include/asm/hostdev.h`，只提供 `um_hostdev_mmap()`（整块 VMA 一次宿主 `mmap(MAP_FIXED)`，先 `um_tlb_sync`）和统一 `vm_operations_struct`；**复用** `os_map_memory / os_unmap_memory / os_protect_memory`，**不改** `os.h`、`os-Linux/*`、`mmu.h`、`tlb.c`、`trap.c`（它们被 20 多个补丁碰过，冲突风险最高）；`cohost_devmaps`、躲冲刷留给 0068。
- 0070 `um-kgslpt`：`/dev/kgsl-3d0`（`misc_register`，0666）+ 纯 C 规则引擎（`kgslpt_marshal.[ch]`、`kgslpt_rules.c`、`kgslpt_uapi.h`，不含 Linux 头，可在云端 host gcc + ASan / UBSan 单测）+ `/proc/kgslpt`（计数、每 cmd 的 p50 / p99、未知 ioctl 环形日志、宿主 fd 对账）+ Kconfig `UML_KGSLPT`。**规则集**：GETPROPERTY（`value` 一个 `PTR_BYTES`，**IN | OUT**）、DRAWCTXT_CREATE / DESTROY、GPUMEM_ALLOC_ID / FREE_ID / GET_INFO、GPUOBJ_INFO，其余一律 `-ENOTTY` + 日志。
- 0072 `um-kgslpt-selftest`：`/proc/kgslpt-test`，在内核里用假后端跑引擎的冒烟用例（和 host 单测同一批断言的子集）+ 对账，每项一行 `G2 k.<步骤> PASS|FAIL …`。
- 客户机静态程序 `android/gpu/kgslpt-selftest.c`（NDK 静态、单线程）、vinit 的 `vm.gpu.selftest=1|only`、开发者选项开关、诊断摘要「G2 自检」一节。输出行格式固定：`G2 <步骤> PASS|FAIL|SKIP <键=值…>`，最后一行 `G2 done pass=<n> fail=<n> skip=<n>`。

**与前文字面不一致处（以此为准）**
1. **G2 不实现 raw 指针模式**（13 节旧写法「原始指针模式 + 顶层结构」、6.3 的 `kgslpt.raw=1`）：G2 唯一的指针字段（`GETPROPERTY.value`，≤ 4096 B）直接走弹跳，引擎只有一条代码路径（6.1 的总则）。理由：弹跳对一个 `PTR_BYTES` 只多约 40 行，而且引擎的指针改写 / 弹跳上限 / `EFAULT` 路径本来就要在云端单测；加 raw 等于多一条没人测的路径。所以 G2 门槛里的「EFAULT 重试 = 0」是引擎**设计性质**（单测断言宿主调用恰好 1 次），不是手机上的统计。
2. **cmd 严格全等匹配**：先按 `(type, nr)` 找规则，**cmd 的方向 / size 与规范值不全等一律 `-ENOTTY`，不重写**（6.1 第 8 条的「容忍更小 / 更大 size」留到 G3，有真实日志再说）；计数 `mismatch` 与 `unknown` 分开记。清掉 `IOC_IN` 的 GETPROPERTY 因此得 `-ENOTTY`，宿主一次都不调。
3. **mmap 不做重试环**（7.2 的「候选后移 ≤ 16 次」留到 G3）：`get_unmapped_area` 在 [64 GB, 256 GB) 里选址（优先用提示地址），宿主 `mmap` 失败就把 errno 原样返回。**不要求对齐**（G0B：宿主不强制，14.7.2.2）。
4. **PERFCOUNTER_GET / PUT 在 G2 是未知 cmd**（`neg.unknown` 用例就是它）；规则与 `-EACCES` 过滤在 G3 加（14.7.2.3）。
5. **规则引擎 G2 就带 `FD_IN / FD_OUT` 两种字段类型**（只用测试专用规则表在 host 单测里覆盖；G2 的生产规则表不含任何 fd 字段，内核 ops 的 fd 钩子返回 `-EINVAL`），为 G3 的 0069 留好接口，不是 G2 的验收项。
6. **`kgslpt=1` 内核开关，默认关**（独立评审后加）：`core_param(kgslpt, …, 0444)`，没有它设备不注册、`/proc/kgslpt-test` 不出现，`/proc/kgslpt` 仍在（0440）且 `state gate=disabled`。App 只在 G2 自检（`vm.gpu.selftest=only`）时往命令行加它；以后的直通模式同理。意义：同址模式下客户机里每个进程都能碰宿主真 kgsl，不该因为内核里编进去了就默认开着。客户机自检程序遇到它没开：`open SKIP reason=disabled`（退出码 3），不是失败。
7. **GETPROPERTY 的 `value` 是 IN | OUT，不是 OUT**：有的类型（输入决定输出）要先读用户缓冲区；所以坏指针在**拷入阶段**失败（`efault_pre`，宿主一次都不调），`neg.badptr` 因此期望 `efault_pre` +1、`efault_post` 不动。`efault_post` 只剩「宿主调用成功后拷回失败」（有回滚）这一种，由 `k.efault` 用注入的第 N 次拷贝失败来覆盖。
8. **GETPROPERTY 类型白名单**（不是黑名单）：只转发 0x01 0x06 0x08 0x09 0x13 0x17 0x18 0x1A 0x1B 0x20 0x23 0x24 0x25 0x26 0x29 0x2A 0x2B 0x2C 0x2D–0x32，每个类型有 `sizebytes` 上限（多数 ≤ 16，三个 64 位类型 ≤ 64，0x2C 恰好 8）；大小不对 `-EINVAL`，不在表里（含 G0B 没见过的和结构里带指针的）`-ENOTTY`，计 `refused`，宿主不调。
9. **DRAWCTXT_CREATE / GPUMEM_ALLOC_ID 的参数在转发前验**：上下文 flags 走白名单（类型只能是 GL / Vulkan，拒绝 `0x10000 / 0x20000 / 0x80000 / 0x20000000` 这几个特权 / 调试位）；内存 flags 走白名单 `0x9FFFFF00`（拒绝 SECURE、USERMEM、SPARSE），memtype ≤ 20，`0 < size ≤ 256 MB`，`gpuaddr` 与 pad 置零；全部由 `kgslpt_uapi.h` 里的常量 + `_Static_assert` 与手机内核 6.6 的 UAPI 头逐位核对过。每次 open 的配额：上下文 ≤ 16、对象 ≤ 256、总字节 ≤ 1 GiB，超了 `-ENOMEM`（计 `quota_refused`），宿主不调；配额在宿主调用前预留、成功后提交、宿主错误或拷回失败时取消、FREE / DESTROY 成功时归还。
10. **宿主 fd 上限**：全局 ≤ 64、每个客户机 tgid ≤ 8 个并发 open，超了 `-EMFILE`（计 `open_refused`）；宿主 fd 表是所有借用进程共用的，不设上限一个客户机进程就能把 App 的 fd 耗尽。
11. **`fault` 一律 SIGBUS，没有 `read` 操作**：5.1 / 7 节早先写「fault → 重映射兜底」「`read`」，实现没有这两样：`fault` 只有 SIGBUS（SVM 对象重映射必 `EBUSY`），驱动不提供 `read` / `write`。设备映射被冲掉的**已知缺口**（7 节第 3 点）只计数 + 限速日志，不修，留给 0068。
12. **`/proc/kgslpt` 0440、`/proc/kgslpt-test` 0400**（原先 0444 / 0444，且自检总是跑）；`/proc/kgslpt-test` 有自己的 Kconfig `UML_KGSLPT_SELFTEST`（`android/kernel/android.config` 里开着，正式发布的内核可以去掉），宿主 fd 行最多列 64 个，其余写 `hostfd_more N`。
13. **`k.timing`**：时钟太粗或不动（`distinct` 太少）记 `PASS reason=coarse`，不是 FAIL（时钟精度不是转发层的正确性）。
14. **`acl.fork` 之后再对一次账**：子进程退出、父进程 close 后，`hostfds == 0`、`hostmaps == 0`、`opens == releases`、`live == 0` 折进 `acl.fork` 这一行，不满足记 FAIL。这条路径正是宿主 fd 表共用的风险点。
15. **G2 的输出是客户机里的不可信输出**：`G2 … PASS` 行由客户机里的进程打到控制台，客户机里任何进程都能伪造同样的行，所以**绝不能凭它自动打开直通**（直通的开关只能由用户在 App 里手动打开）。评审提过「命令行带一个随机数、自检程序回显」：**否决**，因为 `/proc/cmdline` 全局可读，客户机里的进程读得到这个随机数，防不了伪造，只会给人错误的安全感。
16. **已知的云端测试缺口**：`android/tools/qemu-test.sh` 的 vinit-root 场景没有跑 `kgslpt-selftest`，所以「vinit 按 `vm.gpu.selftest=only` 起自检程序、收输出、关机」这段**云端没有覆盖**（云端只能编译，不能开 UML）；自检程序本身有 host 版 + 假转发层（`android/gpu/check-kgslpt-selftest.sh`），内核引擎有 host 单测（`bench/uml/tests/kgslpt/check-kgslpt.sh`），内核本体有编译检查，端到端只有手机上能验。

**G2 的验收（手机上，同址模式开机带 `vm.gpu.selftest=only`，约几秒，不需要 Android 开机）**：`G2 done fail=0`，且
1. `getprop.devinfo` / `getprop.model` 的键值与 G0A 的 `kgsl.prop.device_info` / `kgsl.prop.gpu_model` 行**逐键一致**（同一个宿主、同一次开机的 G0 日志里有，人工对一眼；字段逐个比，不比结构的填充字节）；
2. `mem.alloc` → `mem.mmap` → `mem.identity`：`GPUOBJ_INFO.gpuaddr == 客户机 mmap 地址`（SVM 身份经客户机 mmap 成立）、在 [64 GB, 256 GB) 内；`mem.rw` 写读回一致；`mem.remap` 再映射得 `EBUSY`（V1 经转发层原样透出）；
3. 五个负面用例（`neg.unknown / mismatch / e2big / sizebytes / badptr`）错误码对且宿主没被多调；
4. `close` 之后 `/proc/kgslpt`：宿主 fd 数 = 0、宿主映射数 = 0、`opens == releases`（`proc.reconcile`）；
5. `perf.loop`：1000 次 `GETPROPERTY` 的客户机可见平均耗时与内核侧 p50 / p99（**review 线 10 µs，不是 fail 线**，14.7.2.2）；
6. 同址模式下 fork 出的子进程用继承来的 fd 发 ioctl 得 `-EACCES`（`acl.fork`，最后一项，失败只影响本项）。

**G2 证明什么、不证明什么**
- 证明：转发层的最短闭环在手机上成立（open / ioctl / mmap / release 四条入口、宿主 fd 的开关对账）；SVM 身份经客户机选址 + 宿主 `MAP_FIXED` 成立；引擎的 EFAULT / 超大 size / 越界 / 指针改写性质（云端单测 + 手机冒烟）；每次转发的开销数字（只代表最便宜的那一类 ioctl）。
- **不证明**：设备映射躲冲刷（`mm_users > 1` 时 `flush_tlb_mm` 会 munmap 宿主映射，V1 + V2；G2 单线程不 fork 所以碰不到，**0068 与多线程回归在 G3**）；任何带 fd 的 cmd（`GPUOBJ_IMPORT`、`SYNCSOURCE_*`、`TIMELINE_*`、`TIMESTAMP_EVENT`，需要 0069）；`GPU_COMMAND` 等数组类、阻塞等待（8 节）、fence / poll；客户机里 Adreno blob 能不能用（G1 / G4）；dma-heap（0071）；PERFCOUNTER 规则；客户机 bionic 是否给指针打标签（引擎入口统一 `untagged_addr`，UML 里它是恒等，打了标签的指针会得 `EFAULT`，`neg.tagged` 只是探一下）；借用进程在设备 VMA 还在时死掉的行为（0053 收割线程可能让 `close` 在内核进程里跑，靠 `-ESRCH` 跳过，没测）；宿主 kgsl 是否接受不同 tgid 的 ioctl（设计上禁止，只用 `acl.fork` 验证我们这一侧的拒绝）。
- 所以 **G2 通过 ≠ GPU 能用**，它只把风险 4（设备映射簿记）的第一半和规则引擎的正确性挪到已知。


### 13.2 G2 的步骤表与输出格式（契约；实现与 `check-kgslpt-selftest.sh` 写死的步骤名一致）

**客户机程序 `kgslpt-selftest` 输出**：每步一行 ASCII（`0x20-0x7e`，含换行 ≤ 200 字节，一次 `write(1, …)`）`G2 <步骤> <PASS|FAIL|SKIP> [key=value …]`，最后一行 `G2 done pass=<n> fail=<n> skip=<n>`（没有它 = 被杀或超时）。退出码：`fail==0` 且 open 通过 → 0；有 FAIL → 1；`open` 得 `ENODEV`（没开同址）或 `kgslpt=1` 没开 → 3（SKIP）。内核侧步骤（`k.*`）的行由程序原样转出（先验证格式，不合格记 `k.format FAIL`）。共 35 步（含 `k.done`）：

| 步骤 | 检查 |
|---|---|
| `begin` | 版本、pid、uid、页大小、`cohost=`（读 `/proc/kgslpt` 的 `gate=ok`） |
| `open` | 开 `/dev/kgsl-3d0`；ENODEV → `SKIP reason=not_cohost`；节点不存在且 `gate=disabled` → `SKIP reason=disabled`；其余 FAIL |
| `getprop.devinfo` / `getprop.model` / `getprop.repeat` | `DEVICE_INFO`（40 B）、`GPU_MODEL`（32 B）、同一请求两次结果一致 |
| `ctx` | `DRAWCTXT_CREATE`（GL）+ `DESTROY` |
| `mem.alloc` / `mem.mmap` / `mem.identity` / `mem.rw` / `mem.getinfo` | `GPUMEM_ALLOC_ID`（4 KB）→ 客户机 `mmap`（地址在 [64 GB, 256 GB)）→ `GPUOBJ_INFO.gpuaddr == mmap 地址` → 写读回 → `GPUMEM_GET_INFO` |
| `mem.munmap` / `mem.remap` / `mem.free` | `munmap` 后再 `mmap` 同一对象得 `EBUSY`（V1）→ `FREE_ID` |
| `neg.unknown` / `neg.mismatch` / `neg.e2big` / `neg.sizebytes` / `neg.badptr` | 未知 cmd（PERFCOUNTER_GET）`ENOTTY` 且 `unknown` 恰好 +1；cmd 方向 / size 不全等 `ENOTTY` 且 `mismatch` +1；超大 size `E2BIG`；GETPROPERTY `sizebytes` 非法 `EINVAL`；坏指针 `EFAULT` 且 `efault_pre` +1、宿主未调 |
| `neg.tagged` | 带高位标签的指针发一次 GETPROPERTY：不崩且返回 0 或 `EFAULT` 都 PASS（UML 里 untag 是恒等，预期 `EFAULT`）；其它返回值 FAIL |
| `perf.loop` | 1000 次 GETPROPERTY：客户机可见总耗时与 `/proc/kgslpt` 的 `ovh_*` / `host_*`；`review=1` 表示超过 10 µs（review 线，不是 fail 线） |
| `close` / `proc.reconcile` | 关 fd 后 `hostfds=0 hostmaps=0 opens==releases`，并读出 `efault_pre / efault_post` |
| `acl.fork` | fork 出的子进程用继承的 fd 发 ioctl 得 `EACCES`；子进程退出、父进程 close 后再对一次账（`hostfds / hostmaps / live` 都为 0） |
| `multi.share` | v135：几个线程共用一个设备，从多线程进程 fork，160 块 dma-buf 和栅栏用 `SCM_RIGHTS` 传给别的进程、在那里最后关闭；`host_fd_max` 要 ≥ 128 才算测到了 |
| `multi.kill` | v135：带着没完成的栅栏和等着的线程被杀 3 次，之后账要对得上 |
| `k.gate` `k.rules` `k.unknown` `k.mismatch` `k.e2big` `k.getprop` `k.efault` `k.rollback` `k.hist` `k.timing` `k.done` | `/proc/kgslpt-test`：同一个引擎在客户机内核里、用假后端跑（门控、规则表自检、未知 / 不全等 / 超大、GETPROPERTY 白名单、拷入拷出失败注入、回滚、直方图、计时）；`k.done` 汇总 `pass=10 fail=0` |

**`/proc/kgslpt`**（0440，一次读完，行都以 `key=value` 空格分隔）：
- `kgslpt v1`
- `state enabled= gate=disabled|nocohost|ok opens= releases= live= hostfds= hostmaps= hostmaps_total= hostmap_closes= mmap_err= fault_sigbus= open_refused= fault_uaccess= closes_dead= protect_refused=`（`fault_sigbus` = 用户态访问设备映射缺页的次数，非 0 说明映射被冲掉；`fault_uaccess` = 内核态访问）
- `calls total= ok= host_err= unknown= mismatch= e2big= einval= enomem= efault_pre= efault_post= rollback= rollback_fail= acl_denied= bounce_max= refused= quota_refused=`
- `cmd <名字> cmd=0x… n= err= ovh_p50_ns= ovh_p99_ns= host_p50_ns= host_p99_ns=`（每条有规则的 cmd 一行）
- `unknown <序号> cmd=0x… kind=<unknown|mismatch|e2big|einval|efault_pre|efault_post|rollback|refused> seq= pid= comm=`（环形日志）
- `hostfd <i> opener_pid= guest_tgid= ctx= objs= bytes=`（≤ 64 行）、`hostfd_more <n>`、`end`

**`/proc/kgslpt-test`**（0400，只在 `kgslpt=1` 时存在，一次读 = 跑一遍）：`G2 k.<步骤> PASS|FAIL|SKIP key=value …` 若干行，最后 `G2 k.done PASS|FAIL pass=<n> fail=<n>`。

**云端能验证什么（不开机）**：引擎 host 单测（gcc / clang，ASan / UBSan / TSan、模糊、并发）`bench/uml/tests/kgslpt/check-kgslpt.sh`；客户机自检程序的 NDK 静态编译、host + 假转发层完整流程、ENODEV / disabled / 缺 `/proc` / 坏内核行、Java 摘要解析（`LogDigest.G2`，`tools/G2OutputCheck.java`）`android/gpu/check-kgslpt-selftest.sh`；内核补丁整串能 `git apply`、相关对象与整个 android 内核能编译链接（只编译，不启动）；`LogDigestTest` 钉住摘要对 `REQUIRED` 步骤表与失败计数规则的判定。手机上才能验：`kgslpt=1` 门控在真开机上的行为、真实 PERFCOUNTER 的未知路径、设备映射在真宿主下的行为与用户态缺页计数、配额与 open 上限在真 open 下的表现、`neg.badptr` 在真内核上的结果、`perf.loop` 的真实数字、借用进程在设备 VMA 还在时退出 / exec 的 close 顺序。

---

## 14. G0 的精确定义

**目的**：用 App 里一个按钮，在**不开虚拟机、不改内核、不 root** 的前提下，一次性回答所有能一票否决方案、或决定规则表 / 出图路线的手机侧未知。G0 做完，`GpuGate` 就能算出判决，且判决能被缓存并驱动后面每一级。

### 14.1 为什么拆成「子进程 + 进程内」两部分

- **子进程** `libkgslprobe.so`（可执行，`ProcessBuilder(nativeLibraryDir/libkgslprobe.so)`，照 `c0Run()`）：和 UML 内核、借用进程**同一个 uid、同一个 SELinux 域、同一个 seccomp 过滤器**（[侦] 仓库 c0 探针的前提），所以它测出来的 kgsl / dma-heap / vendor 读取结果 = UML 将来能做到的。纯 C，不依赖 Java / ART。
- **进程内** `libgpuprobe.so`（JNI，`System.loadLibrary`，App 命名空间）：EGL / Vulkan / AHardwareBuffer / ASurfaceControl 需要 App 的链接器命名空间和 SurfaceView 窗口，plain 可执行文件在 `nativeLibraryDir` 里能否 `dlopen` 平台 EGL **没有验证 [手机]**，所以这部分放进程内。它测的是 App 进程自己的能力（宿主侧 present 要用它）。
- 两部分各自输出行 `G0 PASS|FAIL|INFO|SKIP <id> <文本>`，结尾 `G0 done`；格式沿用 `C0` 解析器。**顺序**：进程内部分先跑（做完 AHB 分配并把 `/proc/self/maps` 写到 `files/g0/maps.txt`），再起子进程（它读 maps.txt 做库可读性），最后跑内存斜坡。**G0B 加了第三种位置：独立 Android 进程**（`trace.real`，14.8.2），和 `surf.loop` 在主进程里的出图环路（需要 Activity 提供的 Surface）；它们的顺序见 14.8.1。

### 14.2 测试项（每项一个 id；`P/F` = 该项 PASS/FAIL 的判据）

**A. 子进程 `kgslprobe`（kgsl / 堆 / 库 / 同步）**

| id | 做什么 | 回答什么 | PASS 判据 / 记录 |
|---|---|---|---|
| `env.page` | `getpagesize()`、`uname -r`、`/proc/self/status` 的 `Seccomp:`、`/proc/self/attr/current`（SELinux 上下文）、`/proc/sys/vm/max_map_count`、`RLIMIT_NOFILE/AS/NPROC`、`/proc/meminfo` 的 `MemTotal/MemAvailable`、`/proc/self/cgroup`，`mmap(MAP_FIXED_NOREPLACE)` 在 `1<<38`（256 GB）与 `1<<46` 各试一次 | 页大小；宿主 VA 位数；SELinux 域；内存 / fd / map 上限 | **P = 页大小 4096**（≠4K 则 cohost 前提不成立 → NO_GO）；其余只记录 |
| `kgsl.open` | `open("/dev/kgsl-3d0", O_RDWR)`（记 errno：`EACCES`=SELinux、`ENOENT`、`EPERM`）；`fstat` 取 rdev | SELinux 是否放行 | P = 成功 |
| `kgsl.prop` | `DEVICE_GETPROPERTY`（`c0180902`）取 `DEVICE_INFO(0x1)`（chip_id、device_id、gmem）、`GPU_MODEL(0x29)`（字符串）、`UBWC_MODE(0x1B)`、`HIGHEST_BANK_BIT(0x17)`、`UCHE_GMEM_VADDR(0x13)`、`VK_DEVICE_ID(0x2A)`、`SPEED_BIN(0x25)`、`GPU_RESET_STAT(0x9)`、`DEVICE_BITNESS(0x18)`、`QUERY_CAPABILITIES(0x27)`、`SECURE_CTXT_SUPPORT(0x24)`，**6.6 新增（G0B 补）`GPU_VA64_SIZE(0x2C)`（`sizebytes` 必须恰好 8，返回非 SVM VA 大小，预期 `0x4000000000` = 256 GB，SVM 窗口本身没有属性可读）、`IS_RAYTRACING_ENABLED(0x2D)`、`IS_FASTBLEND_ENABLED(0x2E)`、`UCHE_TRAP_BASE(0x2F)`、`IS_AQE_ENABLED(0x30)`、`GPU_SECURE_VA_SIZE(0x31)`、`GPU_SECURE_VA_INUSE(0x32)`**；**每个 type 一行**，值或 errno | GPU 型号 / chip id / 属性；哪些 type 被拒 | P = `DEVICE_INFO` 与 `GPU_MODEL` 成功；其余记录（逐字节值 G2 要对账） |
| `kgsl.ctx` | `DRAWCTXT_CREATE`（`c0080913`）分别以 `KGSL_CONTEXT_TYPE_GL(1)` 与 `TYPE_VK(5)` 的 flags 创建，再 `DESTROY`（**G0A 只建 GL 那一个**，VK 留给 G0B） | GL / VK 上下文能否建 | P = 两种都成功（G0A：GL 成功） |
| `kgsl.mem`（G0A 只做了一次 4 KB `USE_CPU_MAP`；G0B 的 `kgsl.mem.matrix` 取缩小版 {4 KB, 2 MB} × …，64 MB 的格子交给 `mem.ramp`） | `GPUMEM_ALLOC_ID`（`c0300934`）矩阵：{4 KB, 2 MB, 64 MB} × {无 / `USE_CPU_MAP`} × {WRITECOMBINE, UNCACHED, WRITEBACK}；`GPUOBJ_ALLOC / INFO / FREE`；每项 `mmap` + 写读回 + `GPUOBJ_INFO` 比较 | 哪些组合可用；非 SVM 对象的 mmap | 记录矩阵；P = 至少「USE_CPU_MAP + WRITEBACK 4 KB」与「非 CPU-map」各一项成功 |
| `kgsl.svm` | 对 `USE_CPU_MAP` 对象 `mmap(MAP_FIXED_NOREPLACE)`（**不用裸 `MAP_FIXED`：它会盖掉探针自己进程里已有的映射**；`MAP_FIXED_NOREPLACE` 在内核 `do_mmap()` 里先被补上 `MAP_FIXED` 再调 `get_unmapped_area`，所以 kgsl 看到的 flags 带 `MAP_FIXED` [推，凭对 mm/mmap.c 的记忆，没在这棵树里核；G0B 的 `kgsl.svm` 窗口内成功即旁证]）：窗口内（[64 GB, 256 GB) 取 5 个对齐地址）、窗口外与跨窗口边界（**预期 `-ENOMEM`，不是 `-ERANGE`**，[侦6]）、非对齐（预期 `-EINVAL`）、`len` ≠ `mmapsize`（预期 `-ERANGE`，这才是 `-ERANGE` 的来源）、`off` ≠ 0 的部分映射；对象 size {4 KB, 64 KB, 1 MB, 2 MB} 各验证对齐规则（`kgsl_get_align()` 上限 2 MB）；每次成功后 `GPUOBJ_INFO.gpuaddr == addr`？；**`munmap` 后对同一对象再 `mmap`（同址与异址）→ 预期 `-EBUSY`**（V1 的手机实证）；记录窗口实际上下界（二分探测） | V4 在手机上是否成立；选址策略；V1/V2 的必要性 | **P = 窗口内 `MAP_FIXED_NOREPLACE` 成功且 gpuaddr 等于 addr**（[手机] G0A 已有一个点的证据：hint 被采纳，`gpuaddr == addr`）。窗口行为与假设不符且不能通过改规则恢复 → GFXSTREAM_ONLY；再映射 `-EBUSY`（**[手机] G0A 已确认**）只是确认 0068 必要，不影响判决 |
| `kgsl.fork`（**G0B 不做，见 14.8.1 的拒绝清单**） | 父开 fd，`fork()` 出子进程（另一 tgid）**用同一 fd** 发 `GETPROPERTY / DRAWCTXT_CREATE / ALLOC_ID / mmap`；子进程另开自己的 fd 再做一遍 | 跨 fork 的 process_priv / 页表语义（对应 zygote / 借用进程模型） | 记录；P = 子进程用父 fd 的 ioctl 成功 |
| `kgsl.sync` | `SYNCSOURCE_CREATE + CREATE_FENCE + poll + SIGNAL_FENCE + SYNCSOURCE_DESTROY`；`TIMELINE_CREATE + FENCE_GET + SIGNAL + poll + DESTROY`（**这两组都是纯软件内核同步对象，不提交任何 GPU 命令**，G0B 才从 `KP_FORBIDDEN_NRS` 里单独放行这几个号，且只在这一项里放行）；**不做** `TIMESTAMP_EVENT(FENCE)`（需要真实 context 的 timestamp，blob 追踪里会出现）；测 sync_file 从 signal 到 `poll` 可读的延迟（另一线程阻塞在 `poll`，200 次，p50/p99） | sync_file 类 ioctl 是否可用；宿主 poll 延迟基线 | P = 至少一种 fence 创建 + signal + poll 成功 |
| `kgsl.wait` | **只用 `TIMELINE_WAIT`**（对从未信号的 timeline；**不手工发 `WAITTIMESTAMP_CTXTID`**，它在无效上下文上可能触发内核 `WARN`，G0A 已去掉）：1 ms / 5 ms 相对超时各 200 次，记延迟分布与 jiffy 取整；`tv=0` 预期 `-EBUSY`；另一线程 3 ms 后信号 → 唤醒延迟；再 `setitimer(ITIMER_REAL, 1 ms)` + 处理函数（`SA_RESTART` 与不带两种）下做 50 ms 等待，记**返回值 / errno / 实际耗时 / 处理函数次数，判断是否透明重启、重启后是否重新计时**（**定时器必须有次数上限**：处理函数里数到 20 次就 `setitimer` 关掉，否则 `SA_RESTART` + 每次重新计时可能永远等不完）；超时 / 被信号杀由子进程隔离兜底 | 阻塞切片的精度；EINTR 与 `SA_RESTART` 语义（第 8 节 [手机] 未知） | 记录；这是 G3 切片设计的输入 |
| `kgsl.ioctls`（**已被 G0A 的 `kgsl.xperm` 部分取代，其余由 `trace.real` 回答；盲扫 nr 0x60–0x7f 删掉，理由见 14.8.1**） | 对 `GPUMEM_BIND_RANGES / PERFCOUNTER_GET / SETPROPERTY(PWR_CONSTRAINT) / GPUOBJ_SYNC / GPUMEM_SYNC_CACHE_BULK / GET_FAULT_REPORT` 等发**无害参数**，记 errno：`EACCES/EPERM` = SELinux xperm 收窄；`EINVAL/ENOTTY` = kgsl 自身 | SELinux 对完整 ioctl 集的放行。**手机 kgsl UAPI 与 5.10 的差异已在源码层面关闭**：只多 nr 0x60 `READ_CALIBRATED_TIMESTAMPS`（V5），不需要盲扫；G0B 只对它发一次 `count=0`（只读，预期 `-EINVAL`，`EACCES/EPERM` 表示 xperm 没放行这个新号）放进 `kgsl.xperm` 的可选项 | P = 无 `EACCES/EPERM`（PERFCOUNTER 单独记，允许被拒） |
| `heap.matrix` | 对 `/dev/dma_heap/` 下**实际存在**的节点（先枚举 `dev.inventory` 的 `dma_heap` 列表；`*secure*` 只 `open` 不分配）与 `/dev/ion`（只 `open`，旧 `ION_IOC_ALLOC` 结构不同，不分配）：`open` → `DMA_HEAP_IOCTL_ALLOC`(1 MB) → dma-buf fd 自己的 `mmap` + 写读回 + `DMA_BUF_IOCTL_SYNC` + `lseek(SEEK_END)` → `GPUOBJ_IMPORT`（`c0200948`，type DMABUF）→ `GPUOBJ_INFO`（`gpuaddr` 应在 [256 GB, 512 GB)，`flags` 不含 `USE_CPU_MAP`）→ `GPUOBJ_FREE`；**不对导入对象做 kgsl `mmap`（V10）**；记 errno 与耗时 | route G 是否可行；哪个堆可当 `system`/`system-uncached` 别名 | 记录；不影响判决（route H 不需要）。`system` 与 `system-uncached` 至少一个导入 kgsl 成功 = INFO「可作垫片后端」 |
| `lib.inventory` | 读 `files/g0/maps.txt`（进程内部分写的 `/vendor/...` 库实测列表）；对每个文件 `open + read(4) + mmap(PROT_READ|PROT_EXEC)`；解析 ELF `.dynamic` 的 `DT_NEEDED` 做闭包（**只读 ELF 头与动态段，不复制文件**），对闭包里不在系统分区的库同样试读；输出：总数、可读数、**不可读的文件名清单**、可读文件总字节数（规划 overlay 与内存）、每个文件 sha256 前 8 位 | 厂商库闭包能否被 App 读到（`vendor_file` vs `same_process_hal_file`） | **P = maps 里每个 `/vendor` 库与其 DT_NEEDED 闭包内的厂商库全部可读**；核心库（`libEGL_adreno / libGLESv2_adreno / libgsl / vulkan.adreno / QTI mapper`）任一读不到 → NO_GO |
| `lib.props` | 用 `__system_property_get` 读 `ro.hardware.egl`、`ro.hardware.vulkan`、`ro.board.platform`、`ro.product.board`、`ro.hardware.gralloc`、`ro.opengles.version`、`ro.build.version.sdk/release`、`ro.vendor.build.version.sdk`、`ro.vndk.version`、`ro.vendor.api_level`、`ro.soc.model`；不可读的记「不可读」 | 要在客户机里设什么属性 | 记录 |
| `sys.inventory` | `access/open/read` 以下路径并记可读性与前 64 字节文本：`/sys/class/kgsl/kgsl-3d0/{gpu_model,gpuclk,max_gpuclk,devfreq/*}`、`/sys/class/kgsl/kgsl/proc/<自己的pid>/`、`/sys/devices/platform/soc/*kgsl*`、`/sys/kernel/dmabuf/buffers/`、`/proc/self/fdinfo/<kgsl fd>` | 客户机里要用 tmpfs 伪造哪些节点（第 10 节） | 记录 |

**B. 进程内 `libgpuprobe`（EGL / Vulkan / AHB / 出图）**

| id | 做什么 | 回答什么 | PASS 判据 / 记录 |
|---|---|---|---|
| `egl.info` | `eglGetDisplay/eglInitialize`，EGL 版本；`EGL_VENDOR/VERSION`；**客户端扩展与显示扩展全量写文件**，摘要里只给关键项的有/无：`EGL_ANDROID_native_fence_sync`、`EGL_KHR_wait_sync`、`EGL_ANDROID_get_native_client_buffer`、`EGL_ANDROID_image_native_buffer`、`EGL_EXT_image_dma_buf_import`、`EGL_EXT_image_dma_buf_import_modifiers`、`EGL_KHR_fence_sync`、`EGL_KHR_surfaceless_context`；GLES：`GL_VERSION / GL_RENDERER / GL_VENDOR`、是否 ES 3.2、`GL_MAX_TEXTURE_SIZE`、扩展数 | 手机 EGL 能力；宿主 ES 版本（决定 gfxstream GLES 3.2 开关，第 15 节） | P = EGL 初始化成功；`native_fence_sync` 与 `get_native_client_buffer` 有 = INFO「P2 备选可行」 |
| `vk.info` | `vkEnumerateInstanceVersion`、实例扩展、`vkCreateInstance` + 物理设备属性（deviceName、driverVersion、apiVersion、vendorID/deviceID）、设备扩展：`VK_ANDROID_external_memory_android_hardware_buffer`、`VK_EXT_external_memory_dma_buf`、`VK_KHR_external_fence_fd`、`VK_KHR_external_semaphore_fd`、`VK_KHR_timeline_semaphore`、`VK_EXT_image_drm_format_modifier`；内存堆大小 | Vulkan 能力；blob 与 `GPU_MODEL`/`VK_DEVICE_ID` 对得上 | P = 创建设备成功；其余记录 |
| `ahb.support` | `AHardwareBuffer_isSupported` 矩阵：{RGBA8888, RGBX8888, RGB565, RGBA_FP16, RGBA1010102, YCbCr_420_888, BLOB} × {`CPU_READ/WRITE_OFTEN`；`GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE`；`…|COMPOSER_OVERLAY`} | route H 能支持的格式集 | 记录；P = RGBA8888 × `GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE|COMPOSER_OVERLAY` 支持 |
| `ahb.alloc` | 用**真实屏幕大小**分配 RGBA8888、`GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE|COMPOSER_OVERLAY|CPU_WRITE_RARELY`；`describe` 取 stride；`AHardwareBuffer_getId`；`lock` 写渐变 + `unlock`。**不再用「stride 与线性 `4*w` 是否一致」推断 UBWC**（[手机] G0A：`stride=1472 ≠ width=1440`，只是宽度对齐 64 像素，线性缓冲也这样；`overlay=1` 的含义只是「带 `COMPOSER_OVERLAY` 的用途位分配成功」，不是 UBWC，G0B 把键名改成 `overlay_usage_ok`）。**分两个变体**：`cpu`（带 `CPU_READ/WRITE_RARELY`，G0A 已有，测到的是可 CPU 直读的线性布局）与 **`gpu`（`GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE|COMPOSER_OVERLAY`，无 CPU 用途位——真正的 client target，很可能是 UBWC，G0A 完全没测）**；`gpu` 变体不能 `lock`，只记 `fds / numInts / fd 大小`，内容正确性交给 `ahb.egl_import` | 宿主能否分配 client target；UBWC 与否（间接：`gpu` 变体 dma-buf 大小 / `fds` 与 `cpu` 变体不同，或 `ahb.egl_import` 里 dma-buf 直导入失败而 AHB 导入成功） | P = 分配 + lock 写成功（`cpu`）；`gpu` 变体分配成功 |
| `ahb.dmabuf` | **dma-buf fd 导出**：`AHardwareBuffer_sendHandleToUnixSocket(ahb, sv[0])` → `recvmsg(sv[1])` 取 payload 与 `SCM_RIGHTS` fd 列表；解析 payload 头只看魔数 `'GB01'`、`numFds`、`numInts`（其余当不透明字节）；对每个 fd：`fstat`、`readlink /proc/self/fd/N`（期望含 `dmabuf`）、`lseek(SEEK_END)` 大小、`mmap` 并读回 `ahb.alloc` 写的渐变，比较；`DMA_BUF_IOCTL_SYNC` | 公共 API 导出的 fd 是不是同一块内存；`numFds`（数据 + metadata？）；这是 route H 句柄传输的下限 | **P = 至少一个 fd 能 mmap 并与 `ahb.alloc` 写入逐字节一致** |
| `ahb.roundtrip` | 把上面的 payload + fd 用 `AHardwareBuffer_recvHandleFromUnixSocket` 收回成新 `AHardwareBuffer*`，比较 `getId` 与 `describe`，`lock` 读渐变比较 | 手机 mapper 接受「自己 flatten 出来的」句柄（K13 的下限；**不能证明**接受另一个进程重建的句柄，那是 G5 的问题） | P = id 相同且内容一致 |
| `ahb.egl_import` | **EGL dma-buf 导入往返**：(a) `eglCreateImageKHR(EGL_LINUX_DMA_BUF_EXT)` 用 `ahb.dmabuf` 的 fd + `DRM_FORMAT_ABGR8888` + `pitch = stride*4`（有 `_modifiers` 扩展时再带 `eglQueryDmaBufFormatsEXT/ModifiersEXT` 的列表，记有无 QCOM 压缩 modifier）→ 绑纹理 → FBO 读回，比较渐变；(b) `eglGetNativeClientBufferANDROID(ahb)` → `EGL_NATIVE_BUFFER_ANDROID` EGLImage → 纹理 → 读回比较（P2 路径）；分别对 `CPU_WRITE_OFTEN` 缓冲和 `GPU_FRAMEBUFFER` 缓冲各跑一遍（后者更可能 UBWC） | dma-buf 直导入与 AHB 导入哪个可用；UBWC 是否让直导入失效 | **P(a) 记录**（失败不影响判决，只是确认 P4 路线作废）；**P(b) 必须成功** 否则 P2 备选作废 |
| `ahb.kgsl_import` | 在进程内 `open /dev/kgsl-3d0`，把 `ahb.dmabuf` 的数据 fd 做 `GPUOBJ_IMPORT(type=DMABUF)` → `GPUOBJ_INFO` →（可选 `mmap`，**预期 `EINVAL`**，只记录）→ `GPUOBJ_FREE`（G0A 实现里在 fork 出的子进程里做） | **客户机里的 Adreno blob 会做的正是这一步**（导入 gralloc 的 dma-buf fd）：宿主 kgsl 能否导入宿主 AHB 的 dma-buf | **P = `import` + `info` + `free` 成功**（**不再要求「内容一致」**，因为导入对象经 kgsl fd 的 CPU `mmap` 永远 `-EINVAL`，V10；`map=EINVAL` 是**预期**，输出 `INFO … expected=1`，**不是 FAIL**；内容一致性由 `ahb.dmabuf`（dma-buf fd 自己 mmap，`row_match`）与 G4 的 GPU 侧回读承担；可选再记 `INFO.gpuaddr` 落在 [256 GB, 512 GB) 与 `flags` 不含 `USE_CPU_MAP`）；失败 → route H 的前提（blob 能 import 宿主缓冲）不成立 → 记 FAIL 并在判决里降级为「出图需另想办法」，但不否决离屏。**G0A 的实现把这一项写成了 ✗（v113 真机屏幕上那个红叉），是判据 bug，14.7.1 / 14.8.7 的勘误修它** |
| `surf.loop` | 弹一个全屏测试 `SurfaceView` 页面（几秒）：`ASurfaceControl_createFromWindow(window)` 建子层；3 块 `ahb.alloc` 缓冲轮转，每 vsync（`AChoreographer_postVsyncCallback`，API 33，否则 `postFrameCallback64`）换一块 CPU 画的帧序号渐变，`ASurfaceTransaction_setBuffer`；挂 `setOnComplete`（取 latch time、present fence、`getPreviousReleaseFenceFd`），API 36 用 `setBufferWithRelease`（`dlsym`）；跑 **300 帧**，分别以面板默认刷新率与 `setFrameRate(60)` 各一遍；输出 latch 间隔 p50/p95/p99、掉帧数、release 回调数 vs 提交帧数（**一帧一释放是否成立**）、`Display.getSupportedModes()` 的刷新率列表 | 宿主 PresentWorker 能否稳定提交；释放时序；`setFrameRate` 对 SurfaceView 子层是否生效（K12）；**宿主侧能支撑的最高呈现节奏**（它给任何方案划上限） | **P = 300 帧提交完成、无异常、release 回调数 ≥ 提交数 − 缓冲数**；p95 间隔 ≤ 2×vsync = INFO「PASS(60)」；做不出画面 → 显示面降级到 P2，不否决 |
| `asurf.api` | 对以下符号 `dlsym(libandroid.so)` 并记有 / 无：`ASurfaceControl_createFromWindow`、`ASurfaceTransaction_setBuffer`、`…setBufferWithRelease`、`…setOnComplete`、`…setFrameRate`、`…setEnableBackPressure`、`…setDesiredPresentTime`、`…setFrameTimeline`、`AChoreographer_postVsyncCallback`、`AHardwareBuffer_isSupported / getId`、`APerformanceHint_*` | ASurfaceTransaction 可用性（问题单点名要的一项） | P = `createFromWindow` 与 `setBuffer` 存在 |
| `adpf.hint`（**移出 G0B**，并行轨 P2） | `PerformanceHintManager.createHintSession`：(a) App 自己的线程 tid；(b) **子进程**线程 tid（探针子进程起一个线程把 tid 经 stdout 报出）；`getPreferredUpdateRateNanos`；`reportActualWorkDuration` 一次；记 `SecurityException` / 成功 | ADPF 能否接受 UML / 借用进程的线程（第 15 节 W2；不影响直通判决） | 记录。移出理由：要一个活着的子进程线程，生命周期和 exe 子进程耦合；与 kgsl 方向无关；约半天，当并行轨 P2 的一个独立小任务做 |
| `trace.real`（**G0B，规格以 14.8.2 为准**） | **真实 ioctl 追踪（最关键）**：在**独立 Android 进程**（`android:process=":gputrace"` 的 Service）里、**专用线程**上装线程级 seccomp 过滤器 `SECCOMP_RET_TRAP`，按**系统调用号**选择陷入（`ioctl`（按 cmd 的 type 过滤）/`openat/close/dup/dup3/mmap(fd≠-1)/munmap/mremap/ppoll/read/lseek`），处理函数里用探针自己的 `svc #0; ret` 桩重发并计时，**显式放行桩的指令地址范围和 `rt_sigreturn`**（否则递归）；记录 `(fd 类别, cmd 解码, 返回值, 持续时间, 参数指针高字节, 结构前 64 字节)`；在这个线程里依次做 GLES 3 pbuffer 绘制 + `glFinish` + 读回、Vulkan 清屏 + 拷回 + fence 等待、AHB（`cpu` 与 `gpu` 两种变体）→ EGLImage → 纹理采样读回；结束后进程自己退出。**只记路径、ioctl 号与结构头字节，不 dump 任何命令流或厂商库内容。** | **blob 真实的 ioctl 集合与顺序**（U3/U4）；哪些 ioctl 带 fd；GPU_COMMAND 的 context flags 与数组长度；有没有 > 0x5F 的号 / 不可转发项（`USEADDR`、perf_event、`/dev/ion`、`MAP_USER_MEM`）；SELinux 对提交 / 申请 / 同步对象创建的真实放行（`EACCES/EPERM`）；每次转发开销的第一个估计与每帧 ioctl 数；`'b'` 类 ioctl 里 binder 与 dma-buf 的比例；这份结果是 G3 规则表的**事实依据**和 G2 对账基准 | P = 追踪成功且 kgsl ioctl 事件 > 0 且 GL 与 Vulkan 各至少一次 `GPU_COMMAND`；`INFO` 给出 14.8.3 的 `trace.*` 行 |
| `mem.ramp`（**G0B，可选，用户确认后才跑**，规格 14.8.4） | 最后跑：`GPUMEM_ALLOC_ID`（非 `USE_CPU_MAP`，占 GPU VA 不占 SVM）以 32 MB 步长分配并触摸，**上限 `min(512 MB, MemTotal×3%)`（再小也给 128 MB）**，每步先 flush 日志；每步查 `MemAvailable`，低于 `MemTotal×25%` 或 `ActivityManager.getMemoryInfo().lowMemory` 就停；记 `/proc/meminfo` 差值、`/sys/class/kgsl/kgsl/proc/<pid>/` 读数（若可读）、是否被 LMKD 杀（若被杀，日志里最后一行即证据）；**全部在子进程自己的 kgsl fd 下分配，子进程退出（含被 SIGKILL）内核就回收**，正常路径按相反顺序 FREE 并核对 `MemAvailable` 恢复 | GPU 内存记账与 LMKD 风险（U13）；规划 G6 的内存预算 | 记录；不影响判决 |

### 14.3 输出

- 屏幕 / 摘要：每项一行 `✓/✗/·`（PASS/FAIL/INFO），**加 `==GPU 直通探路==` 段（≤3000 字，实现里的标题）**，段首一行 `GpuGate=<NO_GO|GFXSTREAM_ONLY|PASSTHROUGH_CANDIDATE|UNKNOWN> [不完整] 范围=G0A|G0B [原因=<…>] routeH=<…>`（G0B 跑过后另有 `display=… g0b=… fwd=…`，14.8.5），其后是上表每项的结果与关键数字；设备行用现有 `deviceLine()`，**不含序列号 / IMEI**。
- 文件：设计是 `files/g0/g0-<时间>.txt`（全部原始行）、`trace.txt`（ioctl 追踪，G0B）、`maps.txt`（厂商库实测清单，**只含路径**）、`egl-ext.txt`（扩展全量）；**实现（G0A）里原始行在 `files/logs/gpu-probe-yyyyMMdd-HHmmss.txt`（留 10 份），`files/g0/` 只放 `maps.txt` 和 `egl-ext.txt`**。**不含任何厂商二进制内容、不上传。**
- `GpuGate` 缓存：设计是 `SharedPreferences gpu.gate`（JSON；实现（G0A）是 `SharedPreferences gpu` 里平铺的 `gate / complete / scope / fp / time`，gate 是纯枚举，「没跑完」单独存在 `complete` 里：判决、能力集 {页大小、SVM 窗口、可用 ioctl 集、EGL 关键扩展、刷新率模式、AHB 往返是否成立、ADPF 是否接受子进程线程}、`Build.FINGERPRINT`、时间）；`Build.FINGERPRINT` 变化即失效。

### 14.4 判决规则

- **NO_GO**（任一）：`env.page` ≠ 4096；`kgsl.open` 失败；`kgsl.prop` 的 `DEVICE_INFO` 或 `GPU_MODEL` 失败；`kgsl.xperm`（G0A）或 `trace.real`（G0B）里出现 `EACCES/EPERM` 且是 GL/VK 初始化必需的号（GETPROPERTY / DRAWCTXT / ALLOC_ID / GPUOBJ_* / TIMESTAMP_EVENT / GPU_COMMAND）；`lib.inventory` 里核心库（`libEGL_adreno / libGLESv2_adreno / libgsl / vulkan.adreno / QTI mapper`）任一读不到。→ 整条停在 gfxstream；摘要写明失败项和 errno。
- **GFXSTREAM_ONLY**（非 NO_GO，但直通在这台手机上不值得继续）：`kgsl.svm` 的窗口行为与第 7 节假设不符且不能靠改规则恢复；`trace.real` 做不出（无法获得规则表依据）且 G0A 的 `kgsl.xperm` 又暴露出被拒 / 不存在的 ioctl；或 `trace.real` 的 `fwd=BLOCKER`（14.8.3：blob 依赖转发层**无法转发**的东西，如对 kgsl fd 的 `perf_event_open`、必须直接 `mmap` 的 `/dev/ion` 私有语义等，由人工评审 `trace.unknown` 后定）。
- **UNKNOWN**（实现里加的）：必须的正面证据不齐（`kgsl.open / prop / xperm / mem / ctx / lib.core` 任一没有明确 PASS：超时、被信号杀、`SKIP`、`not_found`），不下结论；`complete=0`。
- **PASSTHROUGH_CANDIDATE**：上面都不是，且 G0A 的各项都明确 PASS。此时再给出子标记：`display=P1|P2|NONE`（`surf.loop` + `ahb.kgsl_import` + `ahb.egl_import(b)` 综合）、`routeH=OK|NO`。

### 14.5 G0 的门槛（过关才进 G1）

判决为 PASSTHROUGH_CANDIDATE，且：`trace.txt` 完整（kgsl ioctl 事件 > 0、含 GL 与 Vulkan 各一次 `GPU_COMMAND`）；`kgsl.svm` 实测窗口与 V4 一致（或已记录手机上的实际值）；`lib.inventory` 给出可读文件清单与总字节数；`surf.loop` 在默认刷新率下 300 帧完成。**不要求** `ahb.egl_import(a)`、`heap.matrix`、`mem.ramp` 通过（只记录）。**逐项数字门槛见 14.8.6**；**G0A 的 PASSTHROUGH_CANDIDATE 不等于过这条门槛**（14.7）。

### 14.6 G0 的工作量与风险

- 工作量：G0A（已完成）1.5–2.5 周；**G0B 约 2–3 周**（含 2–3 次手机往返：追踪进程 + `libgputrace` + 三个小 GL / VK / AHB 工作负载 + `surf.loop` + 解析 / 摘要 / 界面）。**风险**：① 线程级 seccomp 追踪与 bionic 自己的 SIGSYS 处理函数冲突（debuggerd 占着 SIGSYS）：追踪放在**独立的 `:gputrace` 进程**里，用裸 `rt_sigaction` 换掉并只在这个可丢弃进程里这么干，处理函数里只用桩、不调 libc，进程用完即退（14.8.2）；② `mem.ramp` 可能触发 LMKD 杀 App（上限已保守，用户确认才跑，最后跑、每步 flush）；③ 无法在云端验证行为，只能验证编译；第一次手机上跑多半会有 bug，G0A 预计 3–5 次往返（实际 1 次就拿到了有用结果），G0B 预计 2–3 次。
- 云端能验的：`./gradlew :app:compileDebugJavaWithJavac`（按任务给定的串行命令）、NDK clang 编 `kgslprobe.c` / `gpuprobe_jni.c`、`javac`。

### 14.7 G0A（已实现，v113 真机跑过一次）与 G0B（已实现，v114 真机跑过一次，结果见 14.7.2；精确定义见 14.8，与实现的出入见 14.8.9）

**G0A = 14.2 里不需要写 / 提交任何 GPU 命令的那一部分**。代码：`bench/native/kgslprobe.c`（子进程）、`bench/native/gpuprobe_jni.c`（进程内）、`bench/native/kgsl_uapi_min.h`；Java：`GpuProbe` / `GpuProbeNative` / `GpuVerdict`；摘要：`LogDigest.Gpu`。入口：开发者选项 → 测试 → 「GPU 直通 G0 探路」（不开虚拟机；探路期间不能同时开机、导入、跑 M1 / C0 / 测速，互相拒绝）。云端自检：`bash bench/native/check-gpuprobe.sh`（NDK `-Werror` 编两个产物，host 故障注入），`bench/android/tools/GpuVerdictTest.java`、`LogDigestTest.java`。

| 14.2 的 id | G0A | 说明 |
|---|---|---|
| `env.page` | 做 | 页大小、内核、SELinux 域、seccomp；256G / 64T 的 VA 试探 |
| `kgsl.open` / `kgsl.prop` | 做 | 15 个 `GETPROPERTY` 类型，每个一行 `kgsl.prop.<名>`；`DEVICE_INFO` 失败才算 NO_GO，`GPU_MODEL` 读不到只是警告 |
| `kgsl.mem` | 做（**只一次 4 KB 的 `USE_CPU_MAP` 申请**） | `svm_identity` 在 **mmap 之后、munmap 之前**用 `GPUOBJ_INFO` 取 `gpuaddr` 再比（USE_CPU_MAP 对象 mmap 前 `gpuaddr` 恒为 0）；`na` = 取不到，`unsupp` = 内核清掉了 `USE_CPU_MAP`；另有 `in_window`、`hint_honored`、`remap_same_addr` / `remap_any`（预期 EBUSY） |
| `kgsl.ctx` | 做（只 GL，不建 VK） | 建后立刻销毁 |
| `kgsl.ioctls` → `kgsl.xperm` | **部分**（12 个销毁 / 查询类 ioctl，无效参数） | 输出 `covered=12 untested=GPU_COMMAND,GPUOBJ_ALLOC,SYNCSOURCE_CREATE,TIMESTAMP_EVENT,TIMELINE_CREATE,WAITTIMESTAMP`：**提交 / 申请 / 同步对象创建的 SELinux 放行没测**（不手工构造：App 自己的 HWUI 渲染线程在同一个域里天天发这些，常规路径一定放行 [推，强]，剩下的由 `trace.real` 顺带回答）。`WAITTIMESTAMP_CTXTID` 从探针里去掉了（老式路径可能触发内核 `WARN`） |
| `lib.inventory` / `lib.core` | 做 | `lib.core` 只有在 EGL、GLES 和 Vulkan 或 mapper 至少各找到一个且读得开时才 PASS；一个都没找到是 `SKIP reason=not_found`（判决 UNKNOWN）；名字也按 `ro.hardware.egl / vulkan` 的真实后缀找；`PROT_EXEC` 的 mmap 只对核心库 + 前 20 个别的文件做（避免 avc 审计噪音），其余 `exec=na` |
| `lib.props` / `dev.inventory` / `sys.inventory` | 做 | 只记录 |
| `egl.info` / `vk.info`（只建实例）/ `asurf.api` / `ahb.support` / `ahb.alloc` / `ahb.dmabuf` / `ahb.roundtrip` / `ahb.kgsl_import` | 做（进程内，带崩溃守卫） | `ahb.kgsl_import` 在 fork 出的子进程里做一次 `GPUOBJ_IMPORT` + `INFO` + `FREE` |
| `kgsl.svm`（窗口扫描）、`kgsl.sync`、`kgsl.wait`、`heap.matrix`、`ahb.egl_import`、`surf.loop`、**`trace.real`**、`mem.ramp`、`kgsl.prop` 的 0x2C–0x32、`ahb.*` 的 `gpu` 变体 | **G0B，已实现，v114 真机跑过**（14.8；结果见 14.7.2） | |
| `kgsl.fork`、`kgsl.ioctls` 的 nr 0x60–0x7f 盲扫、`adpf.hint` | **不做 / 移出** | 理由见 14.8.1 |

**所以 G0A 的 `PASSTHROUGH_CANDIDATE`（判决行里 `scope=G0A`）不等于过了 14.5 的门槛**：门槛要的 `trace.real`、`surf.loop`、`kgsl.svm` 窗口扫描都还没有。它只说明「读得到、申请得到、没有明显的 SELinux / 页大小 / 库可读性否决项」。

**判决的实现差异（对 14.4）**
- 多一个值 `UNKNOWN`：没有拿到 `kgsl.open / prop(devinfo) / xperm / mem / ctx / lib.core` 的明确 PASS（超时、被信号杀、被断路器 `SKIP prior_hang`、库没找到）时不给 CANDIDATE。
- `gate` 恒为纯枚举（ASCII）；探路没跑完（缺 `G0 done`、`jni.stage` / `exe.stage` 失败、输出被截断、`svm_identity=na` 等）记在判决行的 `complete=0`，摘要 / 弹窗用中文标「不完整」。判决行：`G0 INFO verdict gate=<枚举> complete=<0|1> scope=G0A routeH=<OK|NO|UNKNOWN> display=unmeasured reason=<ASCII 单词>`。
- `routeH` 只看字段：`import=ok info=ok free=ok` → OK；`import` 是明确 errno（EACCES / EPERM / EINVAL / ENOTTY / ENODEV）且子进程正常跑完 → NO；信号、超时、`no_result`、`SKIP`、dma-buf 内容对不上、socket 阶段出错 → UNKNOWN；CPU 侧 mmap / 内容对比失败不否决。
- 断路器：任何一个 kgsl 检查超时 / 被信号杀 / 没收回子进程，其余 `kgsl.*` 全部 `SKIP reason=prior_hang`（不再往可能卡死的驱动里申请内存、建上下文）。进程内部分 20 秒看门狗超时（`stuck`）后不再跑子进程（`exe.stage SKIP reason=jni_stuck`），并拒绝开虚拟机，要求重启 App。

**行格式契约**（探针每行 ASCII；Java 只认以 `G0 ` 开头的行，非 G0 行丢弃，清洗后 ≤ 200 字节）：
```
G0 <PASS|FAIL|INFO|SKIP> <id> [key=value ...]
G0 done checks=<n> pass=<p> fail=<f> skip=<s>        每份输出的最后一行；缺它 = 被外部杀了
```
- 同 id 可有多行：状态取最差（FAIL > SKIP > PASS > INFO），键合并（后者覆盖）。值里不含空格（空格 → `_`），列表用逗号（`dev.inventory` 的 dma_heap / dri 用 `|`）。
- 异常行（任何 id）：`FAIL <id> signal=<SIG..> [nr=<syscall>] via=child|parent`（`SIGSYS` 带 `nr` = App 的 seccomp 拦了它）、`FAIL <id> reason=timeout ms=<n>`、`reason=no_result`、`exit=<n>`、`SKIP <id> reason=budget|no_open|prior_hang|guard_tripped`、`INFO <id> unreaped=1`（子进程没收回）。
- 主要 id 与键：`env.page`（page kernel selinux seccomp）；`kgsl.open`（rdev mode / err stat）；`kgsl.prop`（devinfo model）和 `kgsl.prop.<名>`；`kgsl.xperm`（denied notty allowed；INFO 行 covered untested unexpected_ok）和 `kgsl.xperm.<n>`；`kgsl.mem`（PASS / FAIL 行：alloc map rw id size mmapsize free stage；INFO 行：flags_out cpumap_kept gpuaddr va_addr addr info_after_map svm_identity in_window hint_honored；INFO 行：remap_same_addr remap_any）；`kgsl.ctx`（flags ctx_id destroy / err）；`lib.core`（unreadable absent mapper found / reason egl gles vulkan mapper_ok）；`lib.inventory`、`lib.file`、`lib.props`；`dev.inventory`、`sys.inventory`；进程内：`jni.env`、`egl.info`、`egl.ext`、`vk.info`、`vk.ext`、`asurf.api`、`ahb.support`、`ahb.alloc`、`ahb.dmabuf`、`ahb.roundtrip`、`ahb.kgsl_import`；Java 加的：`jni.stage`、`exe.stage`、`display.modes`、`dev.build`（含 `fp_hash`，系统版本变了摘要里标「旧版本」）、`verdict`。
- 禁止清单：探针不发的 kgsl 命令号（GPU_COMMAND、GPUOBJ_ALLOC、SYNCSOURCE_CREATE、TIMESTAMP_EVENT、sparse / timeline 创建等）写在 `kgsl_uapi_min.h` 的 `KP_FORBIDDEN_NRS`，启动自检保证探针自己用到的号都不在里面。

**手机上第一次跑多半会有 bug**；G0A 已在真机上跑过一次（v113，14.7.1），没有崩溃、没有被 seccomp 拦（`seccomp=2`，所有项都有结论），唯一的 ✗ 是判据 bug（`ahb.kgsl_import`）。

### 14.7.1 G0A 真机结果（v113，2026-12-13，用户手机）

输入是用户贴的**屏幕摘要**（不是完整日志 `gpu-probe-20261213-155858.txt`，完整日志在手机 `files/logs/` 里，下面「待补数据」列的是要向用户要的项）。App 版本 113，Android 16（API 36），OnePlus PJZ110，qcom。判决：**`PASSTHROUGH_CANDIDATE`，`routeH=OK`，`display=unmeasured`**，原因行「G0A 的项都通过（G0B 的追踪和出图循环还没测）」。**所有数字都是 [手机]**。

| 项 | 结果（原样） | 读法 |
|---|---|---|
| `env.page` | `page=4096`，`kernel=6.6.89-android15-8-g97a9aaefab9a-ab14519…`，`selinux=u:r:untrusted_app:s0`，`seccomp=2` | cohost 前提成立；内核是 **6.6，不是设计依据的 5.10**（V13）；App 域是 `untrusted_app`，seccomp 过滤器模式 |
| `kgsl.open` | `rdev=462:0 mode=0666` | `/dev/kgsl-3d0` 对 App 域可读写 |
| `kgsl.prop` | `devinfo=ok model=ok`，`GPU 型号 = Adreno830v2` | 6.6 上 5.10 头的结构与号可用（布局没漂移） |
| `kgsl.xperm` | `denied=none notty=none allowed=12 covered=12` | 12 个销毁 / 查询类 ioctl 都没被 SELinux 拦；**提交 / 申请 / 同步对象创建没测**（见上表） |
| `kgsl.ctx` | `ctx_id=14 destroy=ok` | GL 上下文建 / 销毁 |
| `kgsl.mem`（一次 4 KB `USE_CPU_MAP`） | `alloc=ok map=ok rw=ok svm_identity=1 gpuaddr=0x2000000000 addr=0x2000000000 in_window=1 hint_honored=1 remap_same_addr=EBUSY remap_any=EBUSY free=ok` | **V1 与 V4 在这台手机上成立**：CPU 地址 = GPU 地址（128 GB），在 [64 GB, 256 GB) 内，hint 被采纳，同对象再映射 `EBUSY`（所以 0068 必须做）。只证明窗口里有这一点，上下界没扫 |
| `lib.core` | `unreadable=none absent=none mapper=mapper.qti.so` | 核心 GPU 库 App 都读得到；mapper 是 `mapper.qti.so`（AIMapper 形态，第 10 节） |
| `egl.info` | `gl_version=OpenGL_ES_3.2_V@0800.72_(GIT@3967b80d3b,…`，`renderer=Adreno_(TM)_830`，`es32=1` | 宿主 GLES 3.2（第 15 节 P1 的前提） |
| `vk.info` | `inst=1.4.0 dev=Adreno_(TM)_830 api=1.3.284` | Vulkan 实例 1.4.0、设备 1.3.284 |
| `asurf.api` | `createFromWindow=1 setBuffer=1 setBufferWithRelease=1` | ASurfaceControl 三个关键接口都在（`setBufferWithRelease` 是 API 36） |
| `ahb.alloc` | `w=1440 h=3168 stride=1472 pitch_eq=0 overlay=1` | **读歪了的两个键**：`pitch_eq=0` 只是宽度对齐 64 像素；`overlay=1` 只是「带 `COMPOSER_OVERLAY` 的用途位分配成功」（代码里 `overlay = i < 2`）；**都不能推出 UBWC**。这次分配带了 `CPU_READ_RARELY | CPU_WRITE_RARELY`，测到的是可 CPU 直读的线性缓冲；无 CPU 位的 client target 没测 |
| `ahb.dmabuf` | `fds=2 fd0_dmabuf=1 row_match=1 sync=ok` | 公共 API 导出的 fd 是同一块内存，可 mmap 读写，`DMA_BUF_IOCTL_SYNC` 可用；**句柄带两个 fd**（数据 + 元数据） |
| `ahb.roundtrip` | `same_desc=1 same_id=1 content=1` | 自己 flatten 的句柄自己能收（不能证明另一进程重建的句柄被 mapper 接受，那是 G5 的问题） |
| **`ahb.kgsl_import`**（**✗**） | `import=ok info=ok map=EINVAL content=0 free=ok` | **判据 bug，不是方案坏了**：导入对象经 kgsl fd 的 CPU `mmap` 永远 `-EINVAL`（V10，6.6 源码 + 这次真机 `EINVAL` 互证）。`import + info + free` 全 ok 就是路线 H 的关键证据，`routeH=OK` 的判决是对的（`GpuVerdict` 本来就不让 `map/content` 否决）。屏幕上的 ✗ 要改成 INFO「预期」（14.8.7 勘误） |

**G0A 提示的四点**：① SELinux 没拦基础路径、App 域能直接开 kgsl，设计 §16.1 风险 1（SELinux / ColorOS）从「未知」降到「低，追踪收尾」；② 6.6 与 5.10 的 UAPI 漂移几乎为零（V5），规则表工作量没变大；③ V1 / V4 / `svm_identity` 都与设计一致，第 7 节的机制没被推翻，只是又确认了 0068 必须做；④ **G0A 对客户机侧没有任何信息**（没碰 GPU 命令提交、没碰 A16 厂商库加载、没碰 QTI mapper 句柄、没测帧率），所以 PASSTHROUGH_CANDIDATE 不应被读成「方案基本可行」。

**待补数据**（都在完整日志里，不需要再跑）：`kgsl.prop.*` 的值（chip_id、`UBWC_MODE`、`HIGHEST_BANK_BIT`、`GPU_RESET_STAT`、`QUERY_CAPABILITIES`）；`lib.inventory` 的可读总字节数（决定 overlay 大小，设计预期 100–200 MB）；`ahb.dmabuf` 的 `numFds / numInts` 与各 fd 大小；`egl.ext`（`native_fence_sync`、`get_native_client_buffer`、`image_dma_buf_import_modifiers`）；`dev.inventory` 的 dma_heap / ion / dri 清单；`sys.inventory`；`lib.props`（`ro.vendor.api_level`、`ro.board.platform`）；`display.modes`（刷新率列表）。

**G0A 已知的探针 / 文档缺陷**（14.8.7 的勘误清单修）：`ahb.kgsl_import` 判据；`ahb.alloc` 的 `overlay` / `pitch_eq` 键名与「间接判断 UBWC」的说法；`kgsl.prop` 没读 6.6 新增的 0x2C–0x32（尤其 `GPU_VA64_SIZE`）；`kgsl_uapi_min.h` 头注释里「结构只会在尾部多字段」已有 6.6 头可比，应改成「已核：大小 / 偏移不变」。

### 14.7.2 G0B 真机结果（v114，2026-12-13，用户手机）

输入是用户贴的**屏幕摘要**（不是完整日志 `gpu-probe-20261213-205523.txt`；摘要里没有 `trace.cmd / phase / open / type / mmap / tbi` 行，也没有 `kgsl.wait` 的 `restart_a / restart_b`，这些在手机 `files/logs/` 里，G3 写规则表之前必须取回，见「待补数据」）。App 版本 114，Android 16（API 36），OnePlus PJZ110，qcom。判决：**`PASSTHROUGH_CANDIDATE`，`scope=G0B`，`display=P1`，`g0b=PASS`，`fwd=NEEDS_RULES`**（`reason=unknown_cmd`）。**下面标 [手机] 的数字都来自这份摘要**；标 [核] 的是评审时对着 6.6 源码 / 本仓库代码核过的；[推] 是推断。评审另有笔记（G0B 结果人工评审），本节是它的结论 + 我对关键断言的复核。

**复核过的断言**：① `adreno_ioctl_helper()` 也只按 nr 匹配（`_IOC_NR(cmd) == _IOC_NR(cmds[i].cmd)`，`adreno_ioctl.c:267`）[核]，连 type 都不看，所以 V11 / 6.2 里「adreno 表按完整 cmd 值」要改（已改）：转发层用规范 cmd + type 白名单的理由更强，因为宿主 kgsl fd 上任何 type 的 `nr=0x38` 都会被当成 `PERFCOUNTER_GET`；② `kgsl.svm` 的 `align*` 键是「候选地址从 4 KB 对齐往上、第一个成功的最小对齐」（`kgslprobe.c chk_svm`），全是 `4k` 且 `unaligned=ok`（探针预期 `EINVAL`）= **宿主在手机上不强制 `MAP_FIXED` 对齐**，7.2 的「不满足对齐返回 -EINVAL」被证伪（已改）；③ `trace.verdict` 的 `reason` 有优先级（`map_user_mem > unknown_cmd > useaddr > heap_direct`，`gputrace_core.h`），`heap_direct=1` 被 `reason=unknown_cmd` 盖住了；④ 算术全部重算过（下表与 14.7.2.2）。

#### 14.7.2.1 G0 门槛（14.8.6）逐条

| # | 门槛 | 实测 [手机] | 判 |
|---|---|---|---|
| 1 | 判决非 NO_GO / GFXSTREAM_ONLY / UNKNOWN 且 `complete=1` | `PASSTHROUGH_CANDIDATE`，`scope=G0B`，`g0b=PASS`（摘要没有「不完整」标记） | 满足 |
| 2a | `kgsl_calls ≥ 100` | 350（总 1142，kgsl 占 31%），`threads=1`，`dur_ms=162` | 满足 |
| 2b | GL、Vulkan 各至少一次成功 `GPU_COMMAND` | GL `21/21`，Vulkan `22/22`（成功 / 尝试，无失败）；`trace.gl`、`trace.vk` 的 readback 都对，`timeline=ok` | 满足 |
| 2c | `events_dropped = 0` | 0；`ring_n=1142`（环 16384，7%）、`slot_overflow=0`、`tslot_overflow=0`；**`open_overflow=15`（见 14.7.2.4）** | 满足 |
| 2d | `trace.unknown` / `trace.verdict` 已人工评审并写回 6.2 | **已评审，已写回**：2 条未知 cmd = PERFCOUNTER_GET / PUT，规则见 6.2 与 14.7.2.3；verdict 的 `heap_direct=1` 见 14.7.2.4 | 满足 |
| 3 | `kgsl.svm`：窗口内 5 点 `gpuaddr == addr`，上下界 / 对齐 / 错误码已记录 | `in_ok=5/5 id_ok=5`；`lo=0x1000000000`（64 GB）、`hi=0x4000000000`（256 GB），`va64=0x4000000000`（非 SVM VA 256 GB）；`out_below / out_above / cross = ENOMEM`；`remap_same / any = EBUSY`；`allocs=65`（上限 80） | 满足 |
| 4 | `surf.loop default`：300 帧完成、`releases ≥ 提交 − 缓冲数`、无超时 | `frames=300 completes=300 releases=299`（≥ 300 − 3 = 297），`over2x=0`，`eff_hz=60.3`，`pass60=1` | 满足 |
| 5 | `trace.fwd` 有数；`est_p50 > 10 µs` 或 `frame_est_ms > 4` 才 `review` | `est_p50=4.2`、`est_p99=5.3`、`frame_est_ms=0.0`、`review=0`（**占位系数，见 14.7.2.2**） | 满足（但数字含义有限） |

**结论：G0 门槛（硬项）通过，可以开 G2。**「有条件」只剩文书 / 排期动作（本节写回、G3 前取回原始日志缺项），没有一项需要再上手机。G0A 不放行的反例（`map_user_mem` / `useaddr` 非 0、必需 cmd 被 `EACCES`、SVM 身份不成立、出图环路不通）一个都没出现（`map_user_mem=0 useaddr=0 denied=0 id_ok=5/5 completes=300/300`）。

#### 14.7.2.2 其余数字与算术

| 项 | 实测 [手机] | 读法 |
|---|---|---|
| 页大小 / SELinux / seccomp | `4096` / `u:r:untrusted_app:s0` / `2`；内核 `6.6.89-android15-8-g97a9aaefab9a-ab14519…` | 与 G0A 一致 |
| xperm | `allowed=12 covered=12 denied=none`；追踪 `denied=0`；`kgsl.sync src_create / tl_create = ok` | **提交 / 申请 / 同步对象创建的放行现在有实测**：`GPU_COMMAND` GL 21 次 + Vulkan 22 次、`GPUOBJ_ALLOC`、`SYNCSOURCE_CREATE`、`TIMELINE_*` 都被放行 |
| 无 CPU 位 AHB | `w=1440 h=3168 stride=1472 usage_ok=1 stride_mod64=0`；导出 `fds=2 num_ints=34 fd0_size=18653184 fd1_size=28672`；导入 `import=ok info=ok free=ok gpuaddr_in_va=1 size=18653184` | `1472 × 3168 × 4 = 18,653,184`，**与线性布局逐字节相等**（没有 UBWC 元数据平面 [推]；元数据 fd 28672 B = 7 页，是 QTI `qdMetaData`）；导入后 GPU 地址在 [256 GB, 512 GB)；`ahb → EGLImage → 纹理` `cpu=ok gpu=ok`（P2 备选也成立）。**注意：这是 `usage_ok` 的用途位组合下的结果，别的用途位（如 `GPU_FRAMEBUFFER` + `COMPOSER_OVERLAY` + 压缩格式）仍可能是 UBWC，G5 的真 client target 要再测** |
| `kgsl.mem.matrix` | `ok=12/12 cpu_wb_4k=ok nocpu_ok=6` | 合格 |
| `kgsl.svm` 其它 | `unaligned=ok`、`align4k/64k/1m/2m = 4k`、`remap_same / remap_any = EBUSY` | 不强制对齐（见上） |
| fence | `src_create fence signal = ok`，poll p50 20.7 µs / p99 98.2；timeline poll p50 27.1 µs；`raced=0/0` | 宿主原生数。客户机多出 UML 的 sigio → 唤醒链（cohost.md C1.10：两次宿主唤醒各约 50–110 µs），客户机可见 p50 约 0.15–0.3 ms [推] |
| 阻塞等待 | `to1_p50_ms=3.9`、`to5_p50_ms=8.0`、`tv0=EBUSY`、`wake_p50_us=35.9` | **宿主超时按 jiffy 取整（`HZ=250`，一格 4 ms）**：请求 1 ms 实得 3.9 ms，5 ms 实得 8.0 ms。8 节「≤ 2 ms 一片」实际是 ≥ 4 ms 一片（已改）；`tv0=EBUSY` 证实 `TIMELINE_WAIT` 的 0 = 只查询；`restart_a / restart_b`（被信号打断后是否透明重启）**不在摘要里** |
| dma-heap | `nodes=11 alloc_ok=1 import_ok=1 shim_backend=system` | 宿主 system 堆分配并导入 kgsl 成功，0071 的后端可用 |
| 陷入 | `trap_p50_ns=2812 trap_p99_ns=3073 svc_p50_ns=2304 via=seccomp` | 与 cohost.md C1 的客户机系统调用入口 2.65 µs 一致；`svc` 是宿主侧发 kgsl ioctl 的原生耗时（含 ioctl 本身）。**只有这几个是实测** |
| 出图（默认刷新率） | `hz=60 frames=300 latch_p50 16.6 / p95 16.8 / p99 17.0 ms over2x=0 p2r_p50 29.1 / p99 32.3 ms eff_hz=60.3` | 每个 vsync 一块缓冲，没丢没重（p99 − p50 = 0.4 ms） |
| 出图（60 Hz 提示） | `fr_ret=0 eff_hz=60.3 pass60=1 latch_p50 16.6 p95 16.7` | `setFrameRate(60)` 生效 |

**转发开销怎么算出来的（模型 v1，14.8.9 第 10 条）**：`est_us = trap_p50 + 1.0 + 0.4 × 指针字段数 + 0.1 × KB`。p50：`2.812 + 1.0 + 0.4 × 0.97 ≈ 4.2`；p99：`3.073 + 1.0 + 0.4 × 3 = 5.27 ≈ 5.3`（GPU_COMMAND 的三个数组）。**只有 `trap` 是实测，`1.0 µs` 和 `0.4 µs / 指针` 是占位**，没算的东西：宿主侧真正发 ioctl 的 `svc`（2.3 µs 原生，已含在原生耗时里，但经 UML 内核发出要再过两层 cBPF）、`kmalloc / kfree / copy_from_user / fget`、UML 的系统调用分发、一帧里 ioctl 之间被用户态绘制冲掉的缓存。所以 4.2 / 5.3 是**下限**，不是预测。取 1× / 2.4× / 3.6× / 4.8× 悲观系数得 c = 4.2 / 10 / 15 / 20 µs。

| 每帧 kgsl 调用 N | c = 4.2 µs | c = 10 µs | c = 20 µs | c = 50 µs |
|---|---|---|---|---|
| 10 | 0.04 ms | 0.10 ms | 0.20 ms | 0.5 ms |
| 50 | 0.21 ms | 0.5 ms | 1.0 ms | 2.5 ms |
| 100 | 0.42 ms（2.5%） | 1.0 ms（6%） | 2.0 ms（12%） | 5.0 ms **超 4 ms 线** |
| 300 | 1.26 ms | 3.0 ms（18%） | 6.0 ms **超** | 15 ms **超** |

`N_max = 4000 µs / c` = 952 / 400 / 200 / 80。上界参照：整个 G0B（含两次首次运行、40 次稳态、上下文创建 / 销毁、属性查询、AHB）一共 **350 次** kgsl 调用，全塞进一帧也只有 350 × 4.2 = 1.5 ms 或 350 × 10 = 3.5 ms。稳态一次「清屏 + 8 三角形 + finish + 读 1 像素」的 kgsl 调用数：`frame_est_ms=0.0`（显示精度 0.1 ms）只能反推 `iter_kgsl_p50 × 4.2 µs < 50 µs`，即 **< 12 次**，上界而已（真值要看 `trace.phase`，摘要没有 [缺]）。真实 UI 一帧的 kgsl 调用数 [推，不是测量]：app + SurfaceFlinger + SystemUI 三个进程合计约 30–120；120 × 10 µs = 1.2 ms（7%）在线内。**结论：每帧 `N × c` 在 G4 线内有约 3–10 倍余量，这条线不太可能是杀手 [判]**；真正会吃帧时间的是阻塞等待占住客户 CPU、fence 唤醒链（每个 hop 客户机比宿主多 0.1–0.2 ms，一帧 3–5 个 hop 是 0.5–1 ms 的延迟，不一定吃吞吐）、客户 CPU 数量；这三项 G0B 都没量（宿主原生数），G4 / G5 才有数。

**G2 门槛的 10 µs 怎么用**：G2 selftest 里的调用都是最便宜那一类（GETPROPERTY / DRAWCTXT / ALLOC_ID / INFO），中位数偏乐观，`GPU_COMMAND`（三个数组 + 嵌套 syncpoint）要到 G3。**把 10 µs 当 review 线、不当 fail 线**，G2 按 cmd 分组报 p50 / p99；真正的验收是 G4 的「每帧 `N × c` ≤ 4 ms」（上表）。测到 10–20 µs 仍有 N ≤ 200–400 的余量，设计先不动；> 20 µs 才讨论「svc 改写」（cohost.md 第 3 节）。

#### 14.7.2.3 两条未知 cmd：PERFCOUNTER_GET / PUT 的规则决定

6.6 头（与 5.10 逐字相同）[核]：

```c
struct kgsl_perfcounter_get { u32 groupid; u32 countable; u32 offset; u32 offset_hi; u32 __pad; };  /* 20 B */
#define IOCTL_KGSL_PERFCOUNTER_GET  _IOWR(0x09, 0x38, struct kgsl_perfcounter_get)   /* c0140938 */
struct kgsl_perfcounter_put { u32 groupid; u32 countable; u32 __pad[2]; };                          /* 16 B */
#define IOCTL_KGSL_PERFCOUNTER_PUT  _IOW (0x09, 0x39, struct kgsl_perfcounter_put)   /* 40100939 */
```

**没有指针字段**（与追踪的 `ptrs=none` 一致）。追踪原始数据：PUT `hex0=1b000000…` → `groupid=0x1b`（`KGSL_PERFCOUNTER_GROUP_ALWAYSON`）、`countable=0`；GET 调用后 `groupid=0x1b countable=0 offset=0x8e7 offset_hi=0x8e8`、`ret=ok`。驱动路径 [核]：ALWAYSON 在 gen8 是固定组（`ADRENO_PERFCOUNTER_GROUP_FIXED`，一个寄存器对 `GEN8_CP_ALWAYS_ON_COUNTER_LO/HI`，`enable` 是空函数），这次调用 = 「给我 GPU always-on 计数器（CP 时间戳）的寄存器偏移」，Adreno 用户态用它实现 `GL_TIMESTAMP` / `EXT_disjoint_timer_query` / Vulkan 时间戳，之后在命令流里用 `CP_REG_TO_MEM` 读，**CPU 侧不 mmap 寄存器、没有数据面**。`adreno_ioctl_perfcounter_get` 成功后在**这个 kgsl fd** 的 `perfcounter_list` 里 `kmalloc` 一个节点（**不去重**），`PUT` 找不到 `(groupid, countable)` 返回 `-ENODEV`，fd 关闭时（`adreno_device_private_destroy`）逐个释放。**所以生命周期完全跟宿主 fd 走：只要 `kgslpt_release` 一定关宿主 fd，就不需要为 PERFCOUNTER 做回滚或对账。**

**决定（G3 加规则，G2 不碰）**：
- 两条都是**纯顶层结构**，不需要指针 / fd 功能：GET 规范值 `c0140938`（20 B，RW，弹跳缓冲清零，输入 `groupid, countable`，输出 `offset, offset_hi`），PUT 规范值 `40100939`（16 B，W）。
- 策略：**默认只放行 ALWAYSON**（`groupid == 0x1b && countable == 0`），其它组 `-EACCES`（与 SELinux 拒绝同一个 errno）+ 计数 `perfcounter_denied` + 环形日志。理由：① 宿主已放行（`ret=ok`，`trace.denied=0`），App 自己本来能对所有组调用，不增加越过 App 沙盒的能力；② 新增的是「客户机里不可信 App 可达」：GPU 性能计数器是**整个 GPU 共享**的，非固定组（TP / UCHE / SP / RB / L2 / VBIF …）能读到别的 App、SurfaceFlinger 的缓存命中 / 带宽 / 着色器活动，是已知类别的 GPU 侧信道 [推，不是具体 CVE]；③ blob 只要 ALWAYSON（追踪里只出现 `groupid=0x1b` 一次）；④ 固定组不占独立计数器，不会 `-EBUSY` 挤占别人的；⑤ 但每次 GET 会在宿主内核 `kmalloc` 一个不去重的节点，所以每个 open 文件维护 `perfcounter_outstanding`（GET 成功 +1、PUT 成功 −1），**> 64 就 `-EBUSY`**。
- 启动参数 `kgslpt.perfcounter=alwayson`（默认）/ `all` / `off`（blob 行为异常时的排查开关）。被拒时 blob 的表现 [推，没有 blob 源码]：和「SELinux 没放行这个号」的设备一样，计数器获取失败时驱动有回退（时间戳查询不可用，不崩）；这正是 ALWAYSON 要放行的原因，**G4 要验证**。
- **PERFCOUNTER_QUERY（`c020093a`，有 `countables` 指针）、PERFCOUNTER_READ（`c018093b`，`reads` 指针数组）、PREEMPTIONCOUNTER_QUERY 没观测到，不进规则表**，落到默认 `-ENOTTY` + 日志。
- **G2 里 PERFCOUNTER_GET 就是未知 cmd**：selftest 的负面用例 `neg.unknown` 正好用它（`c0140938` → `-ENOTTY`，`/proc/kgslpt` 未知计数 +1）。G3 补规则后这个用例要换成别的号（如 `c020093a`）。
- `perf_event_open`：kgsl 6.6 没有 PMU（`graphics-kernel` 里 `perf_pmu_register` 无命中；`adreno_coresight.c` 里的 `perf_event` 是 CoreSight sink 回调），宿主侧不存在「对 kgsl fd 发 `perf_event_open`」这种用法；客户机里 blob 若为别的用途调它，UML 客户机内核没有 perf，返回 `-ENOSYS / -ENOENT`。**从人工评审项里划掉**，G4 看一次客户机 `strace`。`/dev/ion`：宿主是 GKI 6.6，ION 已删、只有 dma-heap，kgsl 只导入 dma-buf fd，`ion_semantics` 风险不存在。

#### 14.7.2.4 没解决的 / 要带着走的（开放项）

1. **`heap_direct=1`**（被 `reason=unknown_cmd` 盖住）：追踪看到**一次**对 dma-heap / ion 类路径的 `openat`，或一次落在这类 fd 上的 ioctl；只有一次，最可能是 blob（`libdmabufheap` / gralloc 辅助库）`open` 了某个 `/dev/dma_heap/<节点>` 却没发 `DMA_HEAP_IOCTL_ALLOC`（发了同 fd 上的 ioctl 会让计数 ≥ 2），也可能 open 失败。**路径和返回值在 `trace.open.*` [缺]**。`open` 成功 → 客户机里要有这个节点，**补丁 0071 从「可选」升为「待确认，倾向必需」**，`DMA_HEAP_IOCTL_ALLOC` 返回的 fd 要被 hostfd 包装（G3 的 0069）；`open` 失败 → blob 有回退，0071 仍可选。**不影响 G2**。
2. **`open_overflow=15`**：`trace.open` 表只有 `GT_NOPEN=32` 槽（去重路径），满了之后**每个**没见过的路径的 `openat` 都记一次溢出，所以 15 是**事件数**；至少 15 次 `/dev|/sys|/proc|/vendor`（非 `.so`）的 `openat` 路径没记下来。影响 10 节「客户机里要伪造哪个最小 sysfs 子集」的清单不完整；**不影响 `fwd` 判决**（`heap_direct / useaddr / map_user_mem` 是独立计数器，`slot_overflow=0`）。
3. **追踪只覆盖一种工作负载形状**：GL = 512² pbuffer + 8 个三角形 + 2 个 program；Vulkan = 64² 清屏 + 拷贝；AHB = 采样；`threads=1`；冷进程第一次运行。**没有**窗口化 EGL / Vulkan swapchain（`eglSwapBuffers` 的 dequeue / queue、native fence、BufferQueue 缓冲每帧的 `GPUOBJ_IMPORT`）、大纹理 / mipmap / compute / SSBO / PBO、多线程共享上下文（HWUI RenderThread、SF）、热着色器缓存的第二次运行、视频 / secure 内存、跨进程 fd 传递（`SYNC_IOC_MERGE` 等）、`trace.tbi`（客户机 bionic 是否打标签指针，影响 6.1 第 3 条的 `untagged_addr`）。**`fwd=OK / NEEDS_RULES` 只表示「出现过的」都有规则**。规则表的最终依据到 G4（客户机里跑 blob、`/proc/kgslpt` 的未知 ioctl 日志）才有。建议做一次便宜的 **G0C-lite**（窗口化 GL / Vulkan + 大一点的工作 + 同进程第二次运行 + 追踪器的 `GT_NOPEN` 32 → 96、摘要里补 `trace.cmd / phase / type / mmap / open / tbi / fdout`、`trace.unknown` 记第一次出现的相位）：2–3 个工作日 + 一次手机往返，**与 G2 并行，不挡 G2**；做不做由 lead 定。
4. **3 块缓冲没有余量**：`p2r` p99 = 32.3 ms = 1.94 个 vsync（eff 60.3 Hz → 周期 16.58 ms），3 块缓冲轮转的极限是 2 个 vsync，余量约 0.9–1.0 ms；探针的生产者几乎零耗时，真实客户机里 SF 的 GPU 合成（几 ms）+ vmhwc 的 present（经 UML 内核多 0.1–0.3 ms）会把它吃光。**G5 按 4 块 client target 设计**（4 块 ≈ 75 MB，进 G6 内存预算），`vmpresent-test` 同时跑 3 块 / 4 块对比；**guest vsync 直接由宿主 `AChoreographer` 驱动，不先用定时器**（60.000 Hz 对 60.3 Hz 每 ~3.3 s 重复 / 丢一帧）。9 节第 3 步已改。
5. **G0B 对客户机侧仍然没有信息**：A16 库加载与 A16 GSI 开机（G1）、QTI mapper 是否接受重建的句柄（G5）、帧率（G6）、客户机里的 sysfs / 属性环境（blob 在客户机里选的代码路径可能不同）。**宿主追踪只能证明「手机上的同一个 blob 在手机上这么做」**。
6. **`trace.cost` / `trace.fwd` 带 `hist_err=12pct`、`basis=getppid_min_path`**（14.8.9 第 10 条）：是最短系统调用路径估的代价，不是被追踪 ioctl 的实测。

**待补数据**（都在手机 `files/logs/` 的原始日志里，不需要再跑，G3 写规则表前取回）：`trace.cmd.*`（每个 cmd 次数 / p50 / p99）、`trace.phase.*`（每阶段 kgsl 调用数，核 `gl_iter kgsl_p50` 不是 0）、`trace.type`、`trace.mmap.*`、`trace.open.*`、`trace.block`、`trace.tbi`、`trace.fdout`、`kgsl.wait` 的 `restart_a / restart_b`、`kgsl.prop.*` 的值、`lib.inventory` 总字节数、`egl.ext`、`dev.inventory`、`sys.inventory`、`display.modes`。

**G0B 之后对设计的改动**（已写回对应小节）：V11 / 6.1 第 2 条（adreno 表也只看 nr）；6.2 的 PERFCOUNTER 行；7.2（宿主不强制对齐，删对齐重试）；8 节（超时按 4 ms 取整）；9 节第 3 步（Choreographer、4 块缓冲）；5.1 的 0071（倾向必需）；16.1 / 16.2；13 节 G2 行与新增的 13.1（G2 的精确范围）。


### 14.8 G0B 的精确定义（已实现，v114 真机跑过一次，结果见 14.7.2；**与实现有出入处以 14.8.9 为准**；实现拆分见 5.2 与本节末）

**目的**：回答 G0A 回答不了、且会改变 go / no-go 或规则表的那些手机侧未知：**blob 真实调用哪些 kgsl ioctl（规则表的事实依据）、转发的第一个开销估计、SVM 窗口边界与对齐、阻塞 / 同步语义、宿主出图环路的上限、无 CPU 位缓冲（UBWC client target）的导入与采样**。G0B **不回答**客户机侧的问题（A16 库加载、QTI mapper 句柄、帧率），那是 G1 / G5 / G6 的事。

#### 14.8.1 范围：做什么、不做什么、顺序

| 项 | 决定 | 在哪里跑 | 依据 / 理由 |
|---|---|---|---|
| `trace.real` | **做（核心）** | 独立 Android 进程 `:gputrace` | 14.8.2 |
| `kgsl.svm` | **做** | exe 子进程（隔离的一项） | 只用 `GPUMEM_ALLOC_ID` + `mmap(MAP_FIXED_NOREPLACE)` + `GPUOBJ_INFO` + `munmap` + `FREE_ID`，G0A 已有同类代码；定 7.2 的选址算法 |
| `kgsl.sync` / `kgsl.wait` | **做**（用 `SYNCSOURCE_*` 与 `TIMELINE_*`，**不碰 `WAITTIMESTAMP` / `TIMESTAMP_EVENT` / 任何 GPU 命令**） | exe 子进程 | 纯软件内核同步对象；G0B 只在这两项里把 `0x40–0x43`、`0x58–0x5d` 从禁止清单里单独放行，其余禁止清单不变；回答第 8 节的 `-ERESTARTSYS` 与重启计时 |
| `kgsl.prop` 补 0x2C–0x32、`kgsl.xperm` 补 `READ_CALIBRATED_TIMESTAMPS(count=0)` | **做** | exe 子进程 | 只读；`GPU_VA64_SIZE` 给非 SVM VA 大小 |
| `kgsl.mem.matrix` | **做（小）** | exe 子进程 | {4 KB, 2 MB} × {`USE_CPU_MAP`, 否} × {WRITECOMBINE, WRITEBACK, UNCACHED}，共 ≤ 12 次申请；64 MB 的格子不做（`mem.ramp` 覆盖） |
| `heap.matrix` | **做** | exe 子进程 | 只 `open` + 一次 1 MB `DMA_HEAP_IOCTL_ALLOC` + 导入 kgsl；secure 堆与 `/dev/ion` 只 `open`；只影响 route G / 补丁 0071，不影响判决 |
| `ahb.alloc` / `ahb.dmabuf` / `ahb.kgsl_import` 的 **`gpu` 变体**（无 CPU 用途位） | **做** | 进程内 `libgpuprobe` | G0A 盲区：真正的 client target 很可能是 UBWC |
| `ahb.egl_import`（b：AHB → EGLImage → 纹理采样读回，`cpu` 与 `gpu` 两种缓冲） | **做**，**放在 `trace.real` 的工作线程里一起跑** | `:gputrace` | 同一段代码既回答 P2 备选能否成立，又让追踪看到「宿主 GPU 导入并采样 gralloc 缓冲」的真实 ioctl 序列（和客户机 blob 做的是同一件事）；**(a) dma-buf 直导入默认不做**（`EGL_EXT_image_dma_buf_import` 的 modifier 流程很长，只用来确认 P4 路线作废，不影响判决，以后可加） |
| `surf.loop` | **做** | 主进程 + `GpuSurfActivity` | 14.8.4 |
| `mem.ramp` | **做，可选，用户确认后才跑，最后一个** | exe 子进程（单独一次调用） | 14.2；唯一可能让 LMKD 杀后台应用的项 |
| `kgsl.fork` | **不做** | — | 设计不依赖它：每个客户 `open` = 一个新的宿主 fd（`kgslpt_open` 本来就是这样），zygote 不许持有 kgsl fd（第 10 节，G4 用 `ls -l /proc/<zygote>/fd` 验证）；跨 tgid 共用 fd 去 `mmap` 是对厂商驱动的非常规用法，有挂住 / 触发 `WARN` 的风险，收益只是一行记录 |
| `kgsl.ioctls` 里对 nr 0x60–0x7f 盲扫 | **删掉** | — | 6.6 头里 nr > 0x5f 的只有 0x60（V5），盲发未知号有副作用风险；`trace.real` 会告诉我们 blob 实际用什么；只对 0x60 发一次无害的 `count=0` |
| 手工构造 `GPU_COMMAND / GPU_AUX_COMMAND / GPUOBJ_ALLOC / TIMESTAMP_EVENT / WAITTIMESTAMP_CTXTID / PERFCOUNTER_GET / SETPROPERTY` | **不做** | — | 让 blob 自己发（`trace.real`），手工参数在日用机上可能触发 GPU 复位或内核 `WARN`（G0A 已因此去掉 `WAITTIMESTAMP`） |
| `adpf.hint` | **移出 G0**（并行轨 P2 的独立小任务） | — | 与 kgsl 方向无关，要一个活着的子进程线程（生命周期与 exe 子进程耦合） |
| GOT / PLT 钩子、`ptrace(PTRACE_SEIZE)` 做第二把尺子 | 不做（以后需要对账时再加） | — | seccomp 追踪是主路径；GOT 钩子漏内联 `svc`，ptrace 延迟数据（84 µs / 次）不能用 |
| dump 命令流、厂商库内容、`fdinfo` 全量 | **不做** | — | 只记 ioctl 结构头（≤ 64 字节）、路径、号、返回值（隐私与体积约束，沿用第 14 节） |

**顺序**（任何一步挂了，后面凡是碰 kgsl 的一律 `SKIP reason=prior_hang`）：① 进程内 `libgpuprobe`（G0A + `gpu` 变体）→ ② maps 快照 → ③ exe 子进程（G0A 的 kgsl 检查原样 + G0B 的 `kgsl.*` 检查，参数 `--g0b`）→ ④ `:gputrace` 追踪进程（`trace.real` + `ahb.egl_import`）→ ⑤ `surf.loop`（主进程，要 Activity）→ ⑥ 可选 `mem.ramp`（exe 子进程单独一次，`--only=ramp`）。**为什么追踪放第 ④**：让 ③ 的纯 kgsl 软件对象检查先把「驱动能不能正常用」摸一遍，追踪进程才去跑真实 GL / Vulkan。

#### 14.8.2 `trace.real` 的精确规格

1. **进程**：`GpuTraceService`（`android:process=":gputrace"`，`exported=false`）。**不在主进程里做**：seccomp 过滤器装上就拿不下来、会被线程继承；SIGSYS 处理函数是进程级的（bionic 的 debuggerd 处理函数占着 SIGSYS）；主进程的 G0A 部分已经初始化过 EGL，在里面 `fork` 得到的是继承同一 kgsl open file description 的非干净状态。**为什么不用 exec 出来的纯可执行文件**：它能不能 `dlopen` 平台 EGL / Vulkan（链接器命名空间）没验证 [待手机]；`:gputrace` 是 zygote fork 出的 App 进程，拿到同样的 `untrusted_app` 域、同样的 App seccomp、自己的 ART，EGL / Vulkan 在里面是干净初始化，最接近将来客户机里「一个干净进程自己开 kgsl」的行为。进程里没有自定义 `Application`，多一个进程没有额外初始化。主进程绑定该 Service（`Messenger`），传 `outDir / budgetMs / flags`，收回 G0 行字符串与 pid；超时（30 s）主进程 `Process.killProcess(pid)`。
2. **线程与过滤器**：一个**新建的原生线程**做全部 GPU 工作；过滤器由它自己在**开始工作前**装（`PR_SET_NO_NEW_PRIVS` + `seccomp(SECCOMP_SET_MODE_FILTER)`，**不加 TSYNC**，所以 ART 自己的线程和 binder 线程不受影响，只有这个线程和它之后创建的线程（blob 起的线程）被追踪）。叠加在 zygote 给的 App 过滤器之上是已验证可行的（同址模式借用进程就是这样，[手机] v84 / v90 的 C3 开到 boot_completed）。一个**看门狗线程在装过滤器之前创建**（不继承过滤器），预算到期后写出已有结果并 `_exit`。
3. **按系统调用号选择陷入（不是按 ip）**：`TRAP` = `ioctl`（**仅当 cmd 的 type ∈ {0x09 kgsl, `'b'` dma-buf / binder, `'>'` sync_file, `'H'` dma-heap, `'I'` ion}**，在 BPF 里看 `args[1]` 的 bit 8–15）、`openat`、`close`、`dup`、`dup3`、`mmap`（仅当 `fd != -1`）、`munmap`、`mremap`、`ppoll`、`read`、`lseek`、`getppid`（仅用来标定陷入往返）；其余 `ALLOW`。**两条必须显式放行**：① 指令地址落在探针自己那个 `svc #0; ret` 桩的范围内（**用范围不是相等**：aarch64 上 `instruction_pointer` 是 `svc` 的下一条，即 `ret`；处理函数里用桩真正执行被陷入的系统调用并计时）；② `rt_sigreturn`（否则处理函数返回时的 `sigreturn` 自己被陷入，递归）。BPF 先检查架构号，不是 aarch64 一律放行。**`'b'` 与 binder 同 type**：binder 流量（blob 经 libui / gralloc 对 allocator 服务的调用）会大量出现，处理函数靠 **fd 类别**区分，不靠 type。
4. **处理函数只许**：用桩重发系统调用、读时间（`clock_gettime(CLOCK_MONOTONIC_RAW)`，vDSO 不陷入）、对全局聚合表做原子写、对环形缓冲做原子追加、`memcpy`；**不许** `malloc` / stdio / 任何会再发被陷入系统调用的 libc 函数。读用户结构前 64 字节用不被陷入的 `process_vm_readv(自己)`（坏指针 `EFAULT` 而不是 SEGV）。**遇到不是我们陷入集合里的 SIGSYS（= App 自己的 seccomp 过滤器拦了什么）一律返回 `-ENOSYS` 并记 `trace.appfilter nr=…`，不递归。**
5. **fd 类别**：处理函数自己维护 fd 表（`openat` 返回时记 `fd → 路径类别`：`kgsl / dmabuf / sync / dmaheap / ion / binder / sys / proc / other`，`dup / dup3 / close` 跟随；ioctl 输出里出现的新 fd 记 `anon:<cmd>`）；表里没有的 fd 懒查一次 `readlinkat(/proc/self/fd/N)`（`readlinkat` 不在陷入集合里，不递归）。
6. **每个事件记**：`phase`、`tid`（相对时间 ns）、`nr`、fd 类别、ioctl cmd 解码（type / nr / dir / size）、返回值或 `-errno`、**`svc_ns`（桩里重发那一次的耗时）**、结构指针高字节（TBI 标签探测，设计 16.2 #19）、结构前 64 字节（调用前，out 方向再记调用后一份，每个 cmd 只留前 4 次）；mmap 记 `len / prot / flags / offset / hint 是否非 0 / 返回地址 / 是否落在 SVM 窗口`；openat 只记以 `/dev/`、`/sys/`、`/proc/`、`/vendor/`（非 `.so`）开头的路径；`ioctl` 输出结构里按位置找「新出现且 `fcntl(F_GETFD)` 有效的 fd」→ 记 `fd_out@偏移`。聚合表（192 槽，`(类别, cmd)` 为键，无锁 CAS）：次数、错误计数（前 4 种 errno）、`svc_ns` 的**对数分桶直方图（每 2 倍 4 个子桶，误差 ≤ 12%）**、已知 cmd 的关键字段 min / max（如 `GPU_COMMAND` 的 `numcmds / numobjs / numsyncs`、`flags`）。原始事件环 16384 条（超出只计数不记，`events_dropped` 报告），文本落盘 `files/g0/trace.txt` ≤ 256 KB。
7. **标定**：工作前对 `getppid()` 陷入 2000 次，调用者侧测整段往返，得到 `trap_rt`（SIGSYS 往返 + 处理函数最小路径）的 p50 / p99；参照 [手机] `vmbench`：原生 syscall 183 ns、`seccomp_trap` 1384 ns。
8. **工作负载（都很小、都有上限、没有死循环着色器、没有 compute）**：
   - **GL**：EGL pbuffer（512×512）+ GLES 3.x 上下文；首次：2 个 program、顶点 / 纹理 64×64 上传、清屏 + 8 个三角形、`glFinish`、`glReadPixels` 校验；再 **20 次稳态迭代**（每次：清屏 + 8 个三角形 + `glFinish` + 读 1 像素），逐次记 kgsl 调用数；`glFenceSync` + `glClientWaitSync`（1 ms / 5 ms）；`EGL_ANDROID_native_fence_sync` 有的话 `eglDupNativeFenceFDANDROID` + `poll`。
   - **Vulkan**：实例 → 设备 → 队列 → 64×64 RGBA8 图像 + 主机可见缓冲 → 命令缓冲：`vkCmdClearColorImage` + `vkCmdCopyImageToBuffer` + 屏障 → 提交（带 fence）→ `vkWaitForFences(2 s)` → 校验像素；**20 次稳态迭代**；`VK_KHR_timeline_semaphore` 有的话再做一次 `vkSignalSemaphore` + `vkWaitSemaphores`（看 `TIMELINE_*` 是不是被真用到）。
   - **AHB**：`cpu` 变体（写渐变）→ `eglGetNativeClientBufferANDROID` → EGLImage → 纹理 → 绘制到 pbuffer FBO → 读回比较；`gpu` 变体（无 CPU 位）→ EGLImage → 绑成 FBO 颜色附件清成已知色 → 再采样到 pbuffer FBO → 读回比较。
   - 每个阶段有自己的截止时间（GL / VK / AHB 各 ≤ 6 s），`vkWaitForFences` 与 `glClientWaitSync` 都带超时，超时 = 该阶段 `FAIL reason=timeout` 并跳到下一阶段（不再提交新工作）。
9. **安全**：追踪进程崩溃只丢这一次；GPU hang 的风险靠「清屏 + 少量三角形」压到最小，进程退出后 kgsl 自动清理 context；看门狗到期写 `trace.real FAIL reason=watchdog` 并 `_exit`；不 root、不改系统设置、不碰其它 App。

#### 14.8.3 输出：G0 行格式的 G0B 扩展

沿用 14.7 的契约（`G0 <PASS|FAIL|INFO|SKIP> <id> [key=value ...]`，纯 ASCII，单行 ≤ 200 字节，值里无空格，同 id 多行状态取最差、键合并后者覆盖）。**因为同 id 多行会被 `GpuVerdict.parse` 合并成一条（后者覆盖前者的键），所以凡是「一类多行」的数据，id 一律带唯一后缀**（沿用 `kgsl.prop.<名>` / `kgsl.xperm.<n>` 的做法）：`trace.cmd.<两位排名>`、`trace.phase.<名>`、`trace.field.<n>`、`trace.unknown.<n>`、`trace.denied.<n>`、`trace.fdout.<n>`、`trace.mmap.<类>`、`trace.open.<n>`、`heap.matrix.<节点>`、`surf.loop.default|fps60`。主 id（`trace.real`、`surf.loop`…）只有一行，承担 PASS / FAIL 与判决要看的键。**`trace.*` 全部行 ≤ 80 行、≤ 10 KB**；超限丢弃并报 `G0 INFO truncated lines=N`。时间一律 `_us` / `_ms` 后缀，保留 1 位小数。

```
G0 PASS|FAIL trace.real proc=ok filt=ok kgsl_calls=<n> total_calls=<m> threads=<t> dur_ms=<ms> events_dropped=<d> [reason=<…>] [signal=<SIG..> nr=<n>]
G0 INFO trace.phase.<gl_first|gl_iter|vk_first|vk_iter|vk_timeline|ahb_cpu|ahb_gpu> n=<迭代数> kgsl=<调用数> ioctls=<n> mmaps=<n> kgsl_p50=<每迭代 kgsl 调用数> kgsl_max=<…> ms_p50=<每迭代耗时>
G0 PASS|FAIL trace.gl|trace.vk|trace.ahb result=ok ver=<…> draws=<n> readback=ok|bad csum=<hex> [reason=<…>]
G0 INFO trace.type kgsl=<n> dmabuf=<n> sync=<n> dmaheap=<n> ion=<n> binder=<n> other=<n>
G0 INFO trace.cost trap_p50_ns=<> trap_p99_ns=<> svc_p50_ns=<kgsl 调用的 svc 耗时> svc_p99_ns=<> calib_n=2000
G0 INFO trace.cmd.<01..16> cmd=<名字或 UNK_xx> val=<hex> n=<次数> err=<错误次数> sz=<size> dir=r|w|rw p50_us=<> p99_us=<> max_us=<> shape=<ptr@off,...> fdout=<0|off>     (按次数前 10 + 按总耗时前 6，去重，≤ 16 行)
G0 INFO trace.field.<n> cmd=<名字> f=<字段名> min=<> max=<> [vals=<≤4 个不同值>]          (已知 cmd 的关键字段，≤ 10 行)
G0 INFO trace.unknown.<n> cmd=<hex> type=<hex> nr=<hex> dir=<> size=<> n=<> ret=<ok|errno> ptrs=<@off,...> hex0=<前 16 字节>   (kgsl 上不在已知表里的 cmd，及 type 不在白名单的，≤ 8 行)
G0 INFO trace.denied.<n> cmd=<名字> err=EACCES|EPERM n=<>     (SELinux xperm 收窄的直接证据)
G0 INFO trace.fdout.<n> cmd=<名字> off=<结构内偏移> n=<>     (返回新 fd 的 ioctl)
G0 INFO trace.mmap.<kgsl|dmabuf|other> n=<> len_min=<> len_max=<> fixed=<n> hint=<n> in_svm=<n> err=<n> prot=<rw|r|…>
G0 INFO trace.open.<n> path=<…> cls=<> n=<> err=<>     (≤ 24 行)
G0 INFO trace.block n=<阻塞 ≥ 1 ms 的调用数> max_ms=<> cmds=<名:n,…> errs=<ETIMEDOUT:n,EINTR:n,EAGAIN:n,…>
G0 INFO trace.tbi tagged=<n> of=<m> top=<0xNN>
G0 INFO trace.appfilter nr=<n> n=<>     (App 自己的 seccomp 拦了什么)
G0 INFO trace.fwd est_p50_us=<> est_p99_us=<> model=v1 gate=ok|over|na iter_kgsl_p50=<> frame_est_ms=<> frame_gate=ok|over|na review=<0|1>
G0 INFO trace.verdict fwd=OK|NEEDS_RULES|BLOCKER|NA unknown=<n> denied=<n> useaddr=<n> heap_direct=<0|1> reason=<…>
```

- **转发开销估计模型 v1**（`est_*` 必须与它一起输出 `model=v1`，常数是 [推] 占位，**G2 的 `/proc/kgslpt` 实测出来后替换，不是 G2 的验收数字**）：`fwd_us(call) = trap_rt_p50_us + 1.0 + 0.4×指针字段数 + 0.1×(入出字节数/1024)`；已知 cmd 的指针字段数来自 6.2 的规则表，未知 cmd 取 3；`est_p50` = 所有 kgsl 调用 `fwd_us` 按次数加权的中位数，`est_p99` 用 `trap_rt_p99_us` 代替 `trap_rt_p50_us` 后的加权 p99；`gate = ok` 当 `est_p50 ≤ 10 µs`（G2 门槛），`over` 否则。**`frame_est_ms = trace.phase gl_iter 的 kgsl_p50 × est_p50 / 1000`，`frame_gate = ok` 当 ≤ 4 ms（G4 门槛）；它是代理（一次「清屏 + 8 三角形 + finish + 读回」不是真实 UI 帧），只用来排数量级**。`review=1` 表示 `est_p50 > 10` 或代理帧估计 > 4 ms，要人看。
- `fwd` 的取值：`BLOCKER` = 出现转发层**无法转发**的东西（kgsl fd 上的 `MAP_USER_MEM`、对 kgsl fd 的 `perf_event_open`、`/dev/ion` 私有语义等，由 `trace.unknown` 人工评审后确认；探针只给 `review` 标记）；`NEEDS_RULES` = 有 kgsl cmd 不在 6.2 表里、出现 `GPUOBJ_IMPORT type=USEADDR`、或 blob 自己直接 `open` 了 dma-heap / ion；`OK` = 全部 cmd 都在 6.2 表里且没有被拒；`NA` = 追踪没成功。
- 其它 G0B 行见 14.8.4。

#### 14.8.4 其它 G0B 项的规格

- **`kgsl.svm`**（exe 子进程；≤ 80 次 4 KB 申请，每次 ALLOC → `mmap` → `GPUOBJ_INFO` → `munmap` → `FREE_ID`，**一律 `MAP_FIXED_NOREPLACE`**）。行：`G0 PASS|FAIL kgsl.svm in_ok=<n>/5 id_ok=<n> lo=<hex> hi=<hex> va64=<GPU_VA64_SIZE hex> out_below=<errno> out_above=<errno> cross=<errno> unaligned=<errno> len_mismatch=<errno> partial=<errno> align4k=<…> align64k=<…> align1m=<…> align2m=<…> remap_same=<errno> remap_any=<errno>`。`lo` / `hi` = 对窗口内外各二分（每侧 ≤ 24 步，每步 4 KB 对象）得到的实测可映射上下界。**P = 窗口内 5 个对齐地址 `gpuaddr == addr`**（14.2）；预期窗口外 / 跨界 / 与已有 GPU 对象重叠 = `ENOMEM`，非对齐 = `EINVAL`，`len ≠ mmapsize` = `ERANGE`，`remap_*` = `EBUSY`；与预期不符只 `INFO` 记录，除窗口行为本身不成立外不影响判决。
- **`kgsl.sync`**：`G0 PASS|FAIL kgsl.sync src_create=<errno|ok> fence=<ok|errno> signal=<ok|errno> poll_p50_us=<> poll_p99_us=<> tl_create=<> tl_fence=<> tl_signal=<> tl_poll_p50_us=<> tl_poll_p99_us=<> n=200 tl_destroy=<> src_destroy=<>`；`EACCES/EPERM` = SELinux xperm 没放行这类新 ioctl，**单独记 `INFO kgsl.sync denied=<名>`，并在 `trace.real` 里再对一次**（blob 实际是否用）。**P = 至少一种 fence 创建 + signal + poll 成功**。
- **`kgsl.wait`**：`G0 INFO kgsl.wait to1_p50_ms=<> to1_p99_ms=<> to5_p50_ms=<> to5_p99_ms=<> tv0=<EBUSY|…> wake_p50_us=<> restart_a=<…> restart_b=<…>`，其中 `restart_a`（处理函数带 `SA_RESTART`）与 `restart_b`（不带）各输出 `ret=<errno|ok> elapsed_ms=<> handler=<n> retimed=<0|1>`；**定时器处理函数里数到 20 次就 `setitimer` 关掉**。**不影响判决，是 G3 阻塞切片设计的输入**。
- **`heap.matrix`**：每个节点一行 `G0 INFO heap.matrix.<节点名，`/` 和 `,` 换成 `_`> open=<> alloc=<> mmap=<> sync=<> import=<> info_va=<in_256_512G|…> free=<>`。
- **`kgsl.prop`** 0x2C–0x32 各一行 `kgsl.prop.<名>`；`kgsl.xperm` 的可选项 `READ_CALIBRATED_TIMESTAMPS (optional)`。
- **`ahb.*` 的 `gpu` 变体**：`G0 INFO ahb.alloc.gpu w=<> h=<> stride=<> usage_ok=<>`、`ahb.dmabuf.gpu fds=<> num_ints=<> fd0_size=<> fd1_size=<>`（`fd1` = 元数据 fd，**只记大小，不 dump 内容**）、`ahb.kgsl_import.gpu import=<> info=<> free=<> gpuaddr_in_va=<0|1>`。
- **`ahb.egl_import`**：`G0 PASS|FAIL ahb.egl_import cpu=ok|bad|na gpu=ok|bad|na`（`bad` = 导入成功但读回颜色不对；`na` = 扩展缺失 / 分配失败）。**P(b) 必须成功（`cpu`）**，否则 P2 备选作废；`gpu` 变体失败只记录（可能是 UBWC 缓冲在 GPU 外读回的限制）。
- **`surf.loop`**（**主进程**；`GpuSurfActivity` 提供 Surface）：
  - `GpuProbe` 启动一个**全屏竖屏**的 `GpuSurfActivity`（黑底、`FLAG_KEEP_SCREEN_ON`、不进最近任务，只含一个 `SurfaceView`），等 `surfaceCreated`（≤ 8 s；用户切走 / 超时 = `SKIP surf.loop reason=no_surface`），把 `Surface` 交给原生 `GpuProbeNative.surfLoop(...)`，跑完 `finish()`。**不用 Compose 对话框**：Activity 方式不依赖 Compose 层，和将来 `VmScreen` 的 SurfaceView 路径一致。
  - 原生：`ANativeWindow_fromSurface` → `ASurfaceControl_createFromWindow`；**3 块** `ahb.alloc`（`cpu` 变体，尺寸取 SurfaceView 的像素大小）CPU 画帧序号渐变，调用线程自己 `ALooper_prepare` + `AChoreographer_postVsyncCallback`（API 33，否则 `postFrameCallback64`）逐 vsync 轮换，`ASurfaceTransaction_setBuffer`；`setOnComplete` 取 latch time / present fence / previous release fence；有 `setBufferWithRelease`（API 36，`dlsym`）就用它并记 release 回调；**300 帧 × 两遍**：`mode=default`（面板默认刷新率）与 `mode=fps60`（`ASurfaceTransaction_setFrameRate(60, FIXED_SOURCE)` 与 `ANativeWindow_setFrameRate` 各记返回值）。每遍总时长上限 12 s，整项 20 s，超出 = `FAIL reason=timeout`，不挂死（轮询 `ALooper_pollOnce(100 ms)`）。
  - 行：主行 `G0 PASS|FAIL surf.loop default=ok|fail fps60=ok|fail|na`（**主行状态 = default 那一遍的结果**，fps60 失败只影响 INFO）；明细行 `G0 INFO surf.loop.default|surf.loop.fps60 hz=<当前刷新率> frames=<> submitted=<> completes=<> releases=<> latch_p50_ms=<> latch_p95_ms=<> latch_p99_ms=<> over2x=<间隔 > 2×vsync 的帧数> p2r_p50_ms=<提交到释放回调> p2r_p99_ms=<> fr_ret=<setFrameRate 返回值> eff_hz=<由 latch 间隔推出的有效帧率>`。**P = 300 帧提交完成、无异常、release 回调数 ≥ 提交数 − 缓冲数**；`over2x` 比例 p95 ≤ 2×vsync = INFO `pass60`。
- **`mem.ramp`**（exe 子进程单独一次，`--only=ramp --ramp-mib=<上限>`；**主进程只在用户在确认框里勾选「同时跑内存斜坡」时才起它**）：上限 `min(512 MB, MemTotal×3%)`（不低于 128 MB），32 MB 步长，每步先 flush 一行 `G0 INFO mem.ramp step=<n> total_mb=<> avail_mb=<> ms=<>`；`MemAvailable < MemTotal×25%` 或主进程侧 `lowMemory=true`（主进程每 1 s 查 `ActivityManager.getMemoryInfo`，命中就杀子进程）即停；最后一行 `G0 PASS|INFO mem.ramp peak_mb=<> freed=ok|na avail_recovered=<0|1> killed=<0|1>`。

#### 14.8.5 判决、摘要与界面

- **判决行**扩展为（旧字段不变）：`G0 INFO verdict gate=<枚举> complete=<0|1> scope=G0A|G0B routeH=<> display=P1|P2|NONE|UNKNOWN|unmeasured g0b=PASS|PARTIAL|FAIL|NA fwd=OK|NEEDS_RULES|BLOCKER|NA reason=<…>`。`scope=G0B` 当且仅当本次跑了 G0B（出现 `trace.real` 行）。`display`：`P1` = `surf.loop mode=default` PASS 且 `routeH=OK`；`P2` = 不是 P1 但 `ahb.egl_import cpu=ok`；`NONE` = 两者都不成立；其余 `UNKNOWN`。`g0b=PASS` = 14.8.6 的硬门槛全满足；`PARTIAL` = 做完但有项没达标；`FAIL` = `trace.real` 失败；`NA` = 没跑 G0B。**G0B 能新增的 `NO_GO`**：`trace.denied` 里出现 GL / VK 必需的号被 `EACCES/EPERM`（14.4）；**`GFXSTREAM_ONLY`**：`fwd=BLOCKER`（14.4）。
- **摘要**（`==GPU 直通探路==` 段）新增一个**「G0B」子块**（预算 ≈ 1600 字，整段预算 `GPU_BUDGET` 由 3000 提到约 4600，`VmEngine` 的 `DIGEST_RESERVE` 同步加）：先是 `trace.real` 总览一行（kgsl 调用 / 总调用 / 线程数 / 丢事件数）与 `trace.cost`、`trace.fwd`（**对着 10 µs 门槛的估计**）、`trace.verdict`；然后是 **ioctl 表**（`trace.cmd` 压成一行一个：`GPU_COMMAND n=240 p50=3.1us p99=21us`，按次数与总耗时各取前几），`trace.unknown` / `trace.denied` 行放最前（它们才是要人看的）；`trace.phase` 的稳态迭代 kgsl 调用数；`surf.loop` 两遍的 latch p50 / p95 / p99 与释放计数；`kgsl.svm / sync / wait` 的关键数字。失败 / 跳过的行永远排在前面，字数不够时压缩的是 INFO 明细。原始 `trace.txt` 不进摘要，另存 `files/logs/gpu-trace-<时间>.txt`（留 3 份）供手动取。
- **界面**：开发者选项 → 测试里新增一行「GPU 直通 G0B 追踪 + 出图环路」，确认框写明：前台约 1–2 分钟、会弹全屏测试画面十几秒、GPU 会跑几个很小的绘制任务、不开虚拟机；确认框里有一个默认关的开关「同时跑内存斜坡（最多 512 MB，可能让后台应用被系统清理）」。与 G0A 共用 `gpuBusy` 互斥（探路期间不能开机、导入、跑 M1 / C0 / 测速）。

#### 14.8.6 G0 门槛（过关才进 G1）的数字

全部满足才算 **G0 过关**（`g0b=PASS`）：
1. 判决不是 `NO_GO` / `GFXSTREAM_ONLY` / `UNKNOWN`，且 `complete=1`；
2. `trace.real`：`kgsl_calls ≥ 100`；GL 与 Vulkan 的阶段里各出现至少一次 `GPU_COMMAND`（`trace.cmd cmd=GPU_COMMAND` 与 `trace.phase` 的 `gl_*` / `vk_*` 对得上）；`events_dropped = 0`（聚合不依赖环，但 0 才说明原始日志完整）；`trace.unknown` 与 `trace.verdict` 已被 lead **人工评审**并把结论写回 6.2；
3. `kgsl.svm`：窗口内 5 个对齐地址都 `gpuaddr == addr`；窗口上下界与 `GPU_VA64_SIZE` 已记录；对齐与错误码表已记录（定 7.2）；
4. `surf.loop mode=default`：300 帧提交完成、release 回调数 ≥ 提交数 − 缓冲数、无超时；**数字本身不设下限**（它给「界面 60 帧」划上限，不是直通的否决项；`pass60` 只作 INFO）；
5. `trace.fwd` 有数（`est_p50`、`frame_est_ms`）：**不设通过线**，但 `est_p50 > 10 µs` 或 `frame_est_ms > 4` 时 `review=1`，G2 开工前要先讨论是否需要 vsyscall 式改写（写这条时 cohost.md 的「svc 改写」还没做；v128 起有 `cohost_svc=`，默认关，没在设备上跑过，而且只改 libc 的桩）。
**不要求**：`ahb.egl_import` 的 `gpu` 变体、`heap.matrix`、`mem.ramp`、`kgsl.sync` / `kgsl.wait` 的具体数字（只记录）；`ahb.egl_import cpu` 失败只意味着 P2 备选作废，不否决。**v114 真机逐条结果见 14.7.2.1：硬项全部满足。**

#### 14.8.7 G0A 勘误（G0B 实现时一并修）

1. `ahb.kgsl_import`：状态改为 `import + info + free` 都 ok 即 `PASS`；CPU 侧 `mmap` 返回 `EINVAL` 输出 `INFO ahb.kgsl_import map=EINVAL expected=1`（不是 FAIL）；`GpuVerdict` 的 `routeH` 与中文摘要只看 `import/info/free`，把「CPU 侧映射 / 内容对比没过」这条警告改成 INFO「kgsl 不支持对导入对象 CPU mmap（预期，V10）」，**屏幕上不再出现 ✗**。内容对比留给 `ahb.dmabuf` 与 G4。
2. `ahb.alloc`：`overlay` 改名 `overlay_usage_ok`，去掉 `pitch_eq` 的 UBWC 暗示（保留数值，摘要里的中文名不写「UBWC」）。
3. `kgsl.prop`：加 0x2C–0x32；`kgsl_uapi_min.h`：补 `KGSL_PROP_*` 新常量、`IOCTL_KGSL_READ_CALIBRATED_TIMESTAMPS`（`c0200960`）及其结构、`KGSL_UBWC_5_0`、timeline / syncsource 结构与 `dma_heap` 常量（G0B 的检查要用）、对应 `_Static_assert`（对 6.6 头核值）；头注释里「结构只会在尾部多字段」改成「已核 6.6：大小 / 偏移不变」；`KP_FORBIDDEN_NRS` 的放行改成「按检查放行」（只有 `kgsl.sync` / `kgsl.wait` 两项能发 `0x40–0x43`、`0x58–0x5d`，启动自检保证其它检查用到的号都不在清单里）。**不改任何已有的 ioctl 号和结构大小（6.6 核过没错）**。
4. `GpuVerdict` 的警告「xperm 只覆盖了销毁 / 查询类……」保留，但 G0B 跑过后（`trace.real` 有 kgsl 事件）改为「提交 / 申请 / 同步对象创建的放行由追踪回答」。
5. 摘要里「没做的（G0B）」一行在 G0B 跑过后去掉（G0B 跑全且硬项满足时，摘要写「PASS（只表示硬项满足，人工评审还没做）」）。

#### 14.8.8 实现拆分（摘要；逐文件契约见实现计划）

- **原生**（`bench/native/*` 与 `app/build.gradle.kts` 的 Exec 任务）：`kgslprobe.c`（`--g0b` / `--only=ramp` 参数，新检查，勘误）、`kgsl_uapi_min.h`、`gpuprobe_jni.c`（`gpu` 变体、`ahb.kgsl_import` 勘误、`surfLoop` 导出）、**新** `gputrace_jni.c` + `gputrace_core.h`（可在 host 上单测的纯 C 聚合 / 解码 / 格式化）+ `gputrace_host_test.c`、`check-gpuprobe.sh`、`buildGputrace` 任务。
- **应用**（Java / Kotlin / 清单 / 测试）：`GpuTraceService`、`GpuTraceNative`、`GpuSurfActivity`、`AndroidManifest.xml`（Service + Activity）、`GpuProbe`（模式与阶段编排）、`GpuProbeNative`（`surfLoop`）、`GpuVerdict`（G0B 解析 / 判决 / 摘要 / 勘误）、`LogDigest.Gpu`（G0B 子块）、`VmEngine`（入口、预算）、`DeveloperScreen.kt`（按钮与确认框）、`tools/GpuVerdictTest.java`、`tools/LogDigestTest.java`。
- **云端能验的**：NDK `-Werror` 编三个原生产物；host gcc + ASan/UBSan 跑 `kgslprobe`（故障注入）与 `gputrace_host_test`（在 host 上真的装 seccomp TRAP 过滤器，对伪造的 fd 类别发合成 ioctl，核对聚合数字、分桶直方图、行格式与上限）；`GpuVerdictTest` / `LogDigestTest` 的 G0B 夹具；`./gradlew :app:compileDebugJavaWithJavac`。**云端验不了的**：一切真机行为（追踪处理函数与 ART / blob 的交互、`SA_RESTART` 语义、Surface 生命周期）——所以 G0B 第一次上手机多半有 bug，预计 2–3 次往返（**实际：v114 第一次上手机就拿到了完整结果，没有崩溃、没有被 seccomp 拦，14.7.2**）。

#### 14.8.9 实现与 14.8 的出入（评审后，以代码为准）

（v114 已在真机跑过；以下是跑之前评审出的出入，真机没有推翻其中任何一条。）以下与 14.8.2 / 14.8.4 的字面不一致：

1. SIGSYS 用 libc `sigaction`，不是裸 `rt_sigaction`。
2. 不用 `process_vm_readv`：内核接受指针（返回值 >= 0）之后才读结构，失败的 ioctl 不记结构头样本。
3. 计时用 `CLOCK_MONOTONIC`，不是 RAW。
4. `ahb.alloc` 的 id 沿用 G0A（加 `variant=cpu`）；gpu 变体是 `ahb.alloc.gpu`。
5. `trace.fdout` 输出 `@偏移|none`；`trace.open` 上限 20。
6. munmap 陷阱收窄到 kgsl SVM 窗口 [64G,256G)（按参数 0 的高 32 位判断）；其余 munmap（含线程栈）直接放行。处理函数里仍保留「范围含当前 sp 则不执行」保护。理由：bionic 线程退出会屏蔽信号后在自己的栈上 munmap，被 TRAP 会直接被内核杀掉。
7. 追踪线程状态不用 TLS，改为按 tpidr_el0（x86_64 为 fs:0）索引的无锁槽表（1024 个，溢出计 `tslot_overflow`）。
8. `run_all` 设 `alarm(budget+12s)` 且 `SIGALRM` 恢复默认，作为看门狗之外的兜底；`finish_output` 对互斥锁带 1 s 超时。
9. GPU_COMMAND 的「成功」只计返回值 >= 0；尝试次数另记。新增行：`trace.gpucmd`（gl/vk 的 ok / try）、`trace.cover`（`fwd_conditional=1`，未观测项 perf_event_open / ion 语义，各类溢出计数）。
10. `trace.fwd` 的键改名 `gate_proxy` / `frame_gate_proxy`，并带 `basis=getppid_min_path`；`trace.cost` 带 `hist_err=12pct`。这是用最短系统调用路径估的代价，不是被追踪 ioctl 的实测，只能当门槛代理。
11. 判决：`fwd=OK` 要求没有「需要规则但 6.2 表里没有」的 cmd（C 类 kgsl 的 0x38-0x3b / 0x3d / 0x15 / 0x4b / 0x4c / 0x5f，除非全是 ENOTTY 的稀疏号 0x50-0x55）；`slot_overflow>0` 时 `fwd=NA`。
12. dma-heap 只对 `system`、`system-uncached`、`qcom,system`、`qcom,system-uncached` 分配 / mmap / 导入；其余节点只 open（`alloc=skipped_policy`）。
13. `surf.loop` 的 mode-1 INFO 行用 `reason_fps60=`（不再用 `fps60=na reason=`）。
14. `GpuVerdict`：g0b 要求 `trace.gl` 与 `trace.vk` 都是 PASS 且 `result=ok`；必需 cmd 的 EACCES 才算 NO_GO，EPERM 只加备注。
15. `trace.verdict` 的 `reason` 有优先级：`map_user_mem > unknown_cmd > useaddr > heap_direct > none`（`gputrace_core.h`），`heap_direct` 会被 `unknown_cmd` 盖住（v114 真机就是这样，14.7.2.4）；看摘要要看 `heap_direct=` 键本身，不能只看 `reason`。
16. `trace.open` 表只有 `GT_NOPEN=32` 槽（去重路径），满了之后每个没见过的路径的 `openat` 都计一次 `open_overflow`（是事件数，不是路径数）；v114 真机 `open_overflow=15`，客户机 sysfs 清单不完整（建议 G0C-lite 扩到 96 槽，14.7.2.4）。

### 14.9 G0C（v117，已实现，**已在手机上跑过一次（2026-12-15）：四项有结果，QTI 句柄无结论**）

**状态：v117 真机结果见 gpu-all-versions.md §7.3。** 一句话：每帧 kgsl 调用 GL p95 4 / Vulkan 2（下界，转发开销不再是顾虑）；宿主 Vulkan 缺 `EXT_external_memory_dma_buf` / `EXT_image_drm_format_modifier` / `EXT_external_memory_host`，AHB 为 EId；闭包 103 个库，62 个标准 `DT_RELR`（A14 上没问题）；QTI 对照项 `NOUSE`、一个改写试验也没跑成，裁决 `INCONCLUSIVE`，D1 的句柄风险仍未决，需要 v118（G0C-F）补跑（v118 已重做 QTI 探针，设计见 §14.10，尚未在手机上跑）。另：`gpu-g0c-*.txt` 存在 `filesDir/logs/`，现有日志页不列它，v118 要加导出入口（§7.3「怎么把日志文件拿到云端」）。以下是 v117 当时的设计契约，未改。


范围：gpu-all-versions.md §7.2 E0 的五项，App 内一次运行（`GpuProbeC`），与 G0A / G0B 互斥，也与运行中的虚拟机、GSI 导入互斥（`VmEngine.gpuBlocked`）。不动内核，不输出厂商二进制，只出元数据。

**与 E0 原文的出入**：(1) 帧数是 GL / Vulkan 各 2 组 × 60 帧；帧 = 离屏提交，不经 BufferQueue / 不 present；N 是下界。(2) QTI 试验是 77 个计划（`gq_plan`），按类别分：ctrl / magic / pid（含自身 pid）/ id / hid / geom / size / small / other / hdr / gpid / gid / gpi。裁决只看 pid、id、gpid、gid、gpi；hid 与 gmin 不进裁决；魔数试验作为阳性对照（魔数被改后若仍被接受则 ACCEPTS 只算弱）。(3) 试验在 `:gpuqti` 进程里跑，每进程至多 20 次、任一非 OK 就换进程、换进程后先用一次对照导入「预热」；GL 使用只对 ctrl / magic / pid / id / hid / gpid / gid / gpi 做，其余只做到 describe，避免畸形几何在驱动里被当成真缓冲使用。(4) 结束后做一次 64×64 的分配健康检查（`G0 PASS|FAIL qti.post`），失败则整体 INCONCLUSIVE（`post_alloc_failed`）。(5) 开跑前和每次起新进程前检查前台与热状态（`backgrounded` / `thermal`）。

**A/B 层**：`libgpuabi.so`（A）读闭包并给 `lib.abi.sum / sum2`（`ll_max` 只是 NDK 公开 API 里的下界，`ll_basis=ndk_public_only`，`ll_by=-` 表示没有 NDK 之外的证据）；`libgputrace.so` 的 g0c 部分（B）给 GL / Vulkan 的 `trace.g0c.*`、`vk.ext.*`、`vk.feat.*`（`extmem.img` 现在三行：optimal / lin / drm）和 `trace.g0c.def`（帧定义与 N 的下界声明）。

**行契约**：`G0 <PASS|FAIL|INFO|SKIP> id k=v`，ASCII，每行 <= 200 字节；QTI 部分是 `qti.prod / qti.trial（带 u=gl|skip）/ qti.post / qti.verdict（带 rej_so= mag=）`。裁决规则的权威实现是 `GpuVerdict.G0c`（Java），C 的 `gq_verdict` 是参考，两者用同一份向量 `bench/native/tools/qti-vectors.txt`（35 条）互相约束。

**手机上才能验证的**：N 的真值与 BO 分布；QTI 是否真的对 pid / id 类改写敏感；崩溃后系统是否留下记录或让 App 卡住；`:gpuqti` 被杀后是否真的退出；热状态与前台判断的阈值；Adreno 上 `vkGetSemaphoreFdKHR`、DRM modifier 的 extmem 是否可用。

### 14.10 G0C-F（v118，QTI 句柄测试重做；**已实现并通过云端编译 / 主机自检，没有在手机上跑过**）

**为什么重做**：v117 的 QTI 对照试验（原样、没改过的句柄，第二个进程）得到 `NOUSE`（导入通过、EGL 读回失败），于是一个改写试验也没跑，B-1 风险仍是未知（见 gpu-all-versions.md §7.3）。v118 的目标不是「保证 EGL 读回能通」，而是：**不管 use 级通不通，都要拿到尽可能强的、并且标明强度的结论**；同时把「use 级为什么不通」拆成一级一级可观测的东西。

**设计（实现：`bench/native/gpuqti_core.h` + `gpuqti_jni.c`，Java 侧 `GpuProbeC.qtiFlow` / `GpuVerdict.G0c`；主机自检 `gpuqti_host_test.c` 用假的 mapper 策略跑同一套流程）**

1. **两块缓冲**：A = GPU 缓冲（1080×2376，无 CPU 位，与 v117 相同）；Q = 可锁缓冲（256×256，有 CPU 读写位），作正向对照：Q 上 CPU 能写能读，所以「导入后读回」有一个确定能通的参照。
2. **梯子**（`qti-ladder.txt`，`L <级> B` / `L <级> E <状态> <egl> <gl> <像素> <毫秒> <det>`）：九级，输出顺序 `p.self`（生产者进程里对 A 自用读回，同时把 C0 写进 A）、`p.reimp`（生产者进程里重新导入再读回）、`c.self`（消费者进程自己分配一块同规格缓冲，不经导入，读回）、`c.imp`（导入 A 后 GL 清屏并读回；GL 变体 0 默认 / 1 NEAREST 过滤 / 2 renderbuffer，哪个变体成功就写 `okv<n>`）、`c.nocl`（导入 A 后不清屏直接读回，验证 p.self 写进去的 C0 还在）、`c.lock`（导入 Q 并 CPU lock 读回图案）、`c.dma`（直接 mmap Q 的 fd 比对图案，判断它是不是 dma-buf）、`c.vk`（未实现，报 `na`）、`imp.chg`（导入 A 后，把 mapper 返回的 native_handle 整数区和载荷整数区比，只输出变了的下标，不输出值）。消费者实际按 `imp.chg, c.dma, c.lock, c.self, c.nocl, c.imp` 的顺序执行（先做导入后立刻能看到的、不依赖 GL 的几级，GL 相关的 c.self、c.nocl、c.imp 放最后）；死在某一级里（只有 B 没有 E）就换新进程从下一级续跑，最多 4 个进程，死亡记成 `crash` / `tmo`。状态码有 `ok / okv1 / okv2 / nogl / img / tex / fbo / clear / read / mism / lock / rej / desc / alloc / dma / na / crash / tmo`；err 里带阶段码（`img.300c.0` 这类，EGL / GL 错误号）。
3. **诊断**（`qti.diag cause= hint=`，**推断，不是证明**）：`gl_use_ok / gl_variant_needed / gl_open_failed / imported_handle_gpu_use / consumer_env / recipe_or_platform / import_gl_not_run / no_gl_rungs / unknown`，hint A / B / C 是云端读代码得到的原因候选分类（A = 环境 / 平台侧，B = 配方 / 实现细节，C = 导入句柄本身的 GPU 使用问题），仍是推断。
4. **A 遍的使用级别**由梯子选：`c.imp` 通过才用 GL（`c.nocl` 通过用「只读」模式 GLR，否则「写」模式 GLW），否则停在 import 级；**对照（计划第 1 个试验）在 GL / 可锁级别 `NOUSE` / `BADC` 就把整遍在 import 级重跑**（`a_fb=1`，记第一次的结果码和原因）。Q 遍同理（lock 级失败降到 import 级）。`prime_fail` 只在 import 级失败时才触发。
5. **判决**（`qti.verdict ... level=import|lock|gl strength=conclusive|strong|medium|weak pass=a|q|aq`）：import 级**拒绝** = 结论性（`conclusive`）；import 级**接受** = 弱（`weak`，必要不充分，不说明 GPU 真能用）；lock 级接受最多 `medium`；**strong 只出现在 gl 级、gpi 通过、且有一个魔数改写被拒（正向对照成立）**。两遍合并：任一遍拒绝 → 拒绝（并集）；A 接受 → 接受（A 的级别与强度）；A 无结论但 Q 接受且 A 的原因不是 `accepted_unusable / flaky / ctrl_* / prime_fail / post_alloc_failed`（A 的对照导入失败是对 D1 的反面证据，不能靠 Q 翻成接受）→ 接受，`pass=q`，强度最多 medium、`strong=0`；否则无结论。对照 NOUSE / BADC 被解释为「import 通过、use 失败」，判决降到 `level=import`，`ctrl1 / ctrl2` 的漂移检查在 import 级把 OK / NOUSE / BADC 视作相同。 **稳定性规则（v118 修）**：死亡（CRASH / TMO）必须有第二次同样的结果才算稳定拒绝，只死一次（遍被中断、切后台、过热、预算用完）= flaky → INCONCLUSIVE，不出 conclusive REJECTS；本地管道失败（`socketpair` / `send_*`）不算 mapper 拒绝（也不算对照的 ctrl_rejected_xproc）；魔数正对照只认干净的 REJ 或第二次同样的 DESC / CRASH（日志里 `mag=x/y` 的 x 现在是「没被确认拒绝」的个数）。
6. **日志行**（id 全部唯一，`GpuVerdict.parse` 同 id 会合并）：`qti.lad`（九级一览）、`qti.rung.<级>`、`qti.diag`、`qti.gl.open.<谁>`、`qti.gl.<级>.v<n>`、`qti.a.verdict`、`qti.q.verdict`、`qti.q.ctrl`、`qti.q.cons`、`qti.q.t.NNN`（只写非 OK 的）、`qti.q.cls.*`、`qti.q.run`、`qti.evid`、合并后的 `qti.verdict`。QTI 阶段预算 140 秒（梯子 45 / A 遍 60 / Q 遍 40），上限 270 行 / 34 KB。
7. **QTI 单项测试**（开发者选项 / 实验室里的「QTI 句柄单项测试」，`VmEngine.gpuProbeRunCQti`，`gpuRunKind = 3`）：只跑上面的 QTI 阶段（同一个方法 `GpuProbeC.runQti`），通常 30 到 60 秒；存 `logs/gpu-g0cq-*.txt`（留 5 份），摘要里 G0C 一段的 qti.* 行换成它的（`GpuVerdict.G0c.mergeQtiOnly`）。

**与 v117 设计的出入**：Q 遍用精简计划（22 个试验，其中 17 个进裁决）而不是 77 个；`c.vk` 没做；主进程里的 `selfCheck`（p.self / p.reimp）没有原生看门狗，由 Java 用线程 + 10 秒超时兜底，超时就 `markStuck`（要重启 App）；根因（use 级为什么 `NOUSE`）**仍未确定**，v118 做的是把它拆开观测并保证有 import 级结论。

**主机自检**（`bench/native/check-gpuprobe.sh`）：假 mapper 策略 18 个（lenient / strict_pid / strict_id / magic_only / crash_on_zero / hang_on_inc / bad_color / no_gl / cons_nogl / imp_nouse（v117 观测的复现）/ imp_nouse_strict_pid / imp_nouse_v2 / ctrl_nouse / own_bad / gl_dead / q_lock_bad / ladder_crash / prime_bad）+ SIGKILL 续跑；向量文件 `qti-vectors.txt`（约 55 条，C 与 Java 共用）和 `qti-combine-vectors.txt`（合并与诊断）。

**手机上才能验证的**：梯子每一级在 Adreno 830 / Android 16 上的真实结果（哪一级不通）；`imp.chg` / `c.dma` 是否会让消费者崩溃（所以排在前面，崩了换新进程续跑）；import 级是否真的校验 pid / id；消费者崩溃是否会在系统里留下影响；QTI 单项的实际耗时。

---

## 15. 并行轨：不依赖 kgsl 的便宜收益与前置问题

用户的目标是「界面 60 帧」，直通只是手段。下面这几项**不属于直通梯子**，但应并行做，理由有二：直通成功后依然有用；而且 G6 的对比基线是它们之后的 gfxstream。

- **P0（前置）：先读任务 #82「查清画面卡」的数据**（`==画面流畅度==`、`/proc/gfpipe_stats`）。卡在**客户机编码 CPU / pipe 往返 / 宿主解码 + GL / 同步等待（`rcFBPost` 往返、glFinish）**哪一个，决定直通是不是对症药，也决定下面 P3 做不做。没有这个数据就上直通是在赌。
- **P1 GLES 3.2**：内核命令行 `androidboot.opengles.version=196608`（3.0，`VmEngine.java:1061`）→ `196610`；仅当宿主 `渲染器就绪` 日志里 ES ≥ 3.2（G0 的 `egl.info` 也能给出；**[手机] G0A：宿主是 GLES 3.2（`es32=1`）**）才允许；开关默认关；钉死的 gfxstream 提交对 3.2 入口的解码是否齐全 [手机]；失败表现为客户机 EGL 初始化崩溃，开机失败计数 ≥ 2 自动关回。
- **P2 ADPF**：`PerformanceHintManager` 两个 session（渲染线程；UML / 借用进程的 vCPU 线程，`/proc/<umlpid>/task` 每秒刷新），`targetWorkDuration = 刷新周期×0.8`；是否能把子进程线程放进 session 由一个独立的小测试回答（原计划的 G0 `adpf.hint`，已移出 G0B，见 14.8.1），放不进就只对渲染线程做。是现有 `nice -8`（`VmEngine.java:1124-1144`）的补充。
- **P3 共享内存传输**（仅当 P0 显示传输占帧时间 > 20% 才做）：goldfish_pipe 的 socket 路径改 mmap 环（`ASharedMemory` + `SCM_RIGHTS` 握手，空→非空用 eventfd / futex 唤醒）。**这是该轨唯一要改内核的一项。** 它封顶在 GLES 3.x / gfxstream 能力，不是原生驱动。
- **P4 帧率提示**：`Surface.setFrameRate(面板刷新率, FIXED_SOURCE)`（API 30），客户机 vsync 取面板实际模式；G0B 的 `surf.loop` 会先给出 `setFrameRate` 是否在 ColorOS 上生效（`mode=fps60` 的 `fr_ret` / `eff_hz`）。

诚实预期：P1–P4 单独不太可能把 gfxstream 推到稳定 60 帧（序列化往返和宿主解码的上限仍在）；价值是「更快拿到更好的基线、给直通提供同一把尺子」。

---

## 16. 风险排序与精确的未知项

### 16.1 风险（1 = 能杀整个方案）

1. **SELinux / ColorOS**：**G0A 后已大幅下降 [手机]**：`/dev/kgsl-3d0` 对 App 域 0666 可开、12 个销毁 / 查询类 ioctl 放行、核心库可读、基础申请 / 上下文都通；常规渲染路径（`GPU_COMMAND` 等）因 App 自己的 HWUI 在同一个域里天天在用而必然放行 [推，强]。**G0B（v114）之后再降 [手机]**：`GPU_COMMAND`（GL 21 + Vulkan 22）、`GPUOBJ_ALLOC`、`SYNCSOURCE_CREATE`、`TIMELINE_*`、PERFCOUNTER 都被放行（`trace.denied=0`），宿主 dma-heap 的 system 堆分配并导入成功。剩下：客户机里 blob 走的路径可能和宿主上不同（G4）、BIND_RANGES / GET_FAULT_REPORT 等没观测到的号。
2. **A16 厂商库在客户机里加载**（A14 客户机 bionic / VNDK 下，或 A16 GSI + A14 vendor 的组合）（G1 回答）。**G0A 之后「放宽到 A14 system」大概率走不通**（`mapper.qti.so` 是 AIMapper 形态 [推]，第 10 节），所以它和下一条合并成同一个前置：**需要 A16 GSI**。
3. **A16 GSI 在 cohost 下能否开机**，VINTF / FCM 与 A14 vendor 是否兼容（G1，与任务 #63 合并）。**G1 / G4 / G5 的硬前置**；G2 / G3 不依赖它。
4. **设备映射簿记**：冲刷、SVM 不可重做（V1）、`trap.c:494`（V3）；偶发 SIGBUS 难复现，所以 G3 要 100 次回归。
5. **QTI mapper / gralloc 句柄**：route H 重建的 `private_handle_t` 是否被手机 mapper 接受（G5；G0 的 `ahb.roundtrip` 只给下限）。
6. **阻塞 ioctl 占客户 CPU / 每帧 ioctl 开销**导致 60 帧不可达（G0B `trace.fwd` 给了下限 4.2 µs，系数是占位，14.7.2.2；G2 测每次开销，G4 测每帧次数，G6 事件化）。
7. GPU 复位 / 内存记账波及 App 自己的 UI 或让 LMKD 杀 App（G0 `mem.ramp`、G6）。

### 16.2 未知项（按能否一票否决排序；括号 = 由哪一级回答）

1. **SELinux 对完整 kgsl ioctl 集、`/dev/dma_heap/*`、`/vendor/lib64/**`、`/sys/class/kgsl/**` 的放行**。AOSP `app.te` 说都允许 [侦]；**[手机] G0A：kgsl 基础 ioctl 12 个、`/vendor` 核心库都放行**；客户机里 blob 的路径仍未知。（G0B `trace.real` / `kgsl.sync` / `heap.matrix` 已回答宿主侧，14.7.2；客户机侧 G4）
2. **手机 Adreno 库在客户机里能否 `dlopen` 并走到 `open kgsl`**。（G1）
3. **A16 GSI 在 cohost 下能否 boot_completed**。（G1）
4. ~~手机 kgsl UAPI 与 5.10 头的差异~~ **源码层面已关闭 [侦6]**：只多 nr 0x60、7 个 GETPROPERTY 类型、1 个 flag、1 个 UBWC 版本；无新字段、无新强制 flag（V5）。**剩下的只有 blob 真实调用集合与顺序，以及读的 6.6.118 源码与手机 6.6.89 模块是否一致（V13）。**（G0B `trace.real`）
5. **SVM 窗口**：**源码层面已关闭 [侦6]**（常量不变，ColorOS 的 `OPLUS_FEATURE_VIRTUAL_RESERVE_MEMORY` 钩子在 6.6 里已删）；**[手机] G0A：窗口含 128 GB 一点，重复 mmap `-EBUSY` 成立**。**G0B [手机] 已关闭**：上下界 [64 GB, 256 GB)、窗口外 / 跨界 `ENOMEM`、宿主不强制对齐（14.7.2.2）。剩下：被别的 GPU 对象占用时的错误码。
6. ~~宿主页大小是否 4K~~ **[手机] G0A：`page=4096`**。
7. 设备 VMA 簿记：冲刷切分是否覆盖所有调用点（`flush_tlb_mm/range/page`、ptrace 写打破 COW、回收、迁移、`os_cohost_shoot` 信号路径）；0068 对经典模式零影响。（G2/G3）
8. `um_tlb_sync` / `fault_in_*` 在系统调用里（process context）调用是否安全——仓库里没人这样用过。**[核] 侦察：`um_tlb_sync(current->mm)` 在进程上下文本来就在每次回用户态时做（`cohost_exec_user_exit`），`.mmap` 里（持 `mmap_write_lock`）再调只会拿 `page_table_lock` 的 trylock 循环和 `sync_tlb_lock`，预期安全；G2 的 `mem.mmap` 在手机上验证。**（G2）
9. 阻塞 ioctl 在 cohost 信号下的返回（源码倾向 `-ERESTARTSYS` + `SA_RESTART` 透明重启并重新计时，第 8 节；实测 [待手机]）；sigio 唤醒 sync_file poll 的延迟。（G0B `kgsl.wait/sync` 已跑：宿主 fence poll p50 20.7 µs、超时按 4 ms 取整，`restart_a / restart_b` 摘要没贴 [缺]；客户机侧 G3）
10. QTI mapper `importBuffer` 是否接受 route H 重建的句柄（magic / pid / id 校验）；A16 的 `GB01` flatten 是否仍是 13 个 int 头。（G5；G0 给下限）
11. 宿主 kgsl 能否导入宿主 AHB 的 dma-buf（blob 会做的一步）。**[手机] G0A：能（`import=ok info=ok free=ok`），但 CPU 侧 kgsl `mmap` 永远 `EINVAL`（预期，V10）**；**无 CPU 位变体 [手机] G0B：导入成功、采样成立**（`stride=1472`，18,653,184 B 与线性布局逐字节相等，没有元数据平面）；**别的用途位 / 压缩格式的 client target 仍没测**（G5）。
12. `ASurfaceControl` 子层在 ColorOS 上的帧间隔、`setBufferWithRelease` 释放时机、`setFrameRate` 对 SurfaceView 是否生效。（接口在 [手机] G0A；G0B `surf.loop`：300 帧 0 丢帧、eff 60.3 Hz、`setFrameRate(60)` 生效，3 块缓冲 `p2r` p99 = 1.94 个 vsync 没余量，14.7.2.4）
13. hostfs 上 `mmap(PROT_EXEC)` 与冷启动加载 100+ MB 库的耗时；tmpfs 备选的内存代价。（G1）
14. `ro.*` 属性经 `vm.prop.*` 追加后能否压过 vendor 原值（`ro.hardware.egl`）。（G1 / G4）
15. Adreno 库启动时读的 sysfs / proc 清单（要在 vinit 伪造的最小子集）。（G0 `sys.inventory` + G4 追踪）
16. 跨 fork 的 kgsl fd / process_priv 语义；zygote 是否带 kgsl fd。（G0 `kgsl.fork` + G4）
17. GPU hang 的爆炸半径（App 自己 UI 卡多久）、LMKD 对 kgsl 内存的记账。（G0 `mem.ramp` + G6）
18. `RLIMIT_NOFILE`（共享一张表，补丁 0052/0060）与 `vm.max_map_count` 的预算：每个客户进程多占 kgsl fd + dma-buf + sync_file + 设备 VMA。（G3 对账、G6 压力）
19. 客户机 bionic 是否给指针打 TBI 标签（UML arm64 的 `PR_SET_TAGGED_ADDR_CTRL` 未查）；规则引擎入口统一 `untagged_addr()`。（G2 的 `neg.tagged` 只探「内核收到标签指针会怎样」，不回答 bionic 会不会打；G4 看 `trace.tbi`）
20. 现有「画面卡」的真实瓶颈（任务 #82）。**不在梯子内，但决定直通是否是对症药。**（并行轨 P0）
21. **QTI mapper 形态**：`mapper.qti.so`（AIMapper）[手机 文件名 + 推]，A14 系统很可能加载不了（第 10 节）；**allocator 是 binder 服务，客户机必须自带 `vmgralloc`**；`ahb.dmabuf` 的 `fds=2`（数据 + 元数据）两个 fd 都要转（G1 / G5）。
22. 本文所有 [推] 条目，尤其：bionic linker 的 per-namespace 加载行为、`LD_PRELOAD` 是否进 sphal（已不依赖）、UML 上 arm64 缓存维护、plain 可执行文件能否 `dlopen` 平台 EGL。我没有读 bionic linker 源码，也没有任何一台设备的数据。

---

## 17. 读过的东西

- **G0A 之后新读的（[侦6]）**：OnePlus 官方开源 PJZ110_16.0.9.401 同步提交 `d50b305f7da9e14715a25120a4ac7b1a4b8b97c3`（2026-07-22，分支 `oneplus/sm8750_b_16.0.0_oneplus_13`，`vendor/qcom/opensource/graphics-kernel` 全部 kgsl / adreno 驱动源码与 `include/uapi/linux/msm_kgsl.h`，配套内核树 6.6.118）；同仓库 `v_15.0.0_oneplus_13`（6.6.66）与 LineageOS `lineage-23.0` 的头 md5 与它相同（交叉验证）。对比基线：`OnePlusOSS/android_kernel_oneplus_sm8475`（5.10）。驱动源码是 GPL，**只读过，不入库**。
- 三份设计与三份侦察（作者笔记，非仓库文件）；kgsl 5.10 源码副本 `k_kgsl.c`（`_gpu_set_svm_region`、`set_svm_area`、`get_svm_unmapped_area`）、`kgsl_iommu.h`（SVM 常量，从 OnePlusOSS sm8475 树取）、`kgsl510.h`、Mesa Turnip kgsl 后端、AOSP sepolicy 文本、`Loader.cpp` / linkerconfig。
- 仓库（只读核对）：`bench/uml/.work/src/arch/um/kernel/tlb.c`（`flush_tlb_mm` / `um_cohost_flush_user`）、`kernel/trap.c:494`、`os-Linux/cohost.c`（`os_cohost_trap_setup`）；`android/gfx/vmgfx.cpp`、`bench/android/app/src/main/java/com/xycs/vmbench/VmEngine.java`、`bench/android/app/build.gradle.kts`；`android/docs/roadmap.md`、`cohost.md`。
- NDK 30.0.16248370 头文件：`android/surface_control.h`、`hardware_buffer.h`、`performance_hint.h`。
- **G0B 评审与 G2 计划时新读 / 复核的**：6.6 `adreno_ioctl.c`（`adreno_ioctl_helper` 按 nr、`perfcounter_get/put/add/del`）、`kgslprobe.c chk_svm` 的 `align*` 键含义、`gputrace_core.h` 的 `trace.verdict` 优先级与 `GT_NOPEN`、`bench/uml/.work/src/arch/um` 的 `os.h`（`os_open_file / os_ioctl_generic / os_map_memory / os_cohost_*`）、`kernel/tlb.c`（`um_tlb_sync`）、`kernel/cohost.c`（`cohost_exec_user_exit`）、`drivers/goldfish_pipe_kern.c`（驱动模板）、`android/vinit/vinit.c`（`selftest()`）、`VmEngine.java` / `LogDigest.java`（日志与摘要管线）。
