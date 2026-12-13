# GPU 直通（kgsl）设计

状态：设计 + **G0A 子集已实现（只在云端编译、单测过，没有在手机上跑过任何一次）**，见 14.7；G0B 以及 G1 之后都没有一行实现。云端环境不能开机、不能编内核、没有 Adreno，所以本文所有「手机上会怎样」的判断都是推断，已逐条标出。
关联：[roadmap.md](roadmap.md) 阶段 1「kgsl 直通原型」，[cohost.md](cohost.md)（同址内核，本方案的前提）。

证据标签：**[核]** 本文作者对着仓库源码 / 头文件 / NDK 核过；**[侦]** 侦察笔记里读过的第三方源码（kgsl 5.10 内核树、Mesa Turnip、AOSP sepolicy），没有在手机上验过；**[推]** 推断；**[手机]** 只有手机能回答。

---

## 0. 一页结论

1. **做法**：同址（cohost）快速模式下，在 UML 客户机内核里加一个字符设备 `/dev/kgsl-3d0`（驱动 `kgslpt`），把 `open / ioctl / mmap / release` 转给 App 进程树里手机真正的 `/dev/kgsl-3d0`。客户机里跑的是**手机自己的 Adreno 用户态驱动**（运行时从手机 `/vendor` 读来，不入库、不分发）。出图走「宿主分配 AHardwareBuffer → 客户机用手机的 QTI mapper 导入 → 客户机 SurfaceFlinger 用 Adreno 合成 → 自写的客户机 HWC 把缓冲交给宿主 → `ASurfaceControl` 子层上屏」，零拷贝。gfxstream 整条路原样保留，是兜底、云端 CI 的唯一路径，也是 ROM 比手机旧时的唯一路径。
2. **本方案不是新机制，而是新顺序**：把能一票否决整个方案的未知（SELinux / ColorOS、A16 厂商库能否在客户机里加载、A16 GSI 能否在 cohost 开机、SVM 映射行为）全部放在**不需要写内核转发**的台阶（G0、G1）里先问清；内核转发（G2、G3）在它们之后。
3. **第一个手机实验是 G0**（App 里一个按钮，不开虚拟机，不改内核）。它的定义见第 14 节（已实现的子集与未实现的部分见 14.7），是本文最重要的一节。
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
| V1 | 宿主 kgsl 的 SVM 映射「不可重做」：`_gpu_set_svm_region()` 里 `entry->memdesc.gpuaddr` 已非零就返回 `-EBUSY` | **[核]** `drivers/gpu/msm/kgsl.c`（OnePlus sm8475 5.10）原文如此。后果：对 `USE_CPU_MAP` 缓冲，宿主 mmap 一旦被 munmap，**再也映射不回来**。 |
| V2 | cohost 的 `flush_tlb_mm()` 会把整段 `[lo,hi)` 的宿主映射 `munmap` 掉，连设备映射一起 | **[核]** `arch/um/kernel/tlb.c` `flush_tlb_mm` → `um_cohost_flush_user` → `os_cohost_drop(s, e-s)`，条件 `mm_users > 1`（home 进程）；非 home 进程走 `os_cohost_shoot`。Android 进程几乎都多线程，所以必然触发。V1 + V2 ⇒ **必须让设备映射躲过冲刷**（kgsl-fd 设计的补丁 0068；shim 设计的「缺页重映射」对 SVM 对象是错的）。 |
| V3 | `handle_page_fault` 有 `do { … } while (!pte_present(*pte))`，设备 VMA 的 `->fault` 若只做宿主映射不装客户机 PTE 会原地死循环 | **[核]** `arch/um/kernel/trap.c:494`。必须打补丁。 |
| V4 | kgsl SVM 窗口 64 位进程 `[0x10_0000_0000, 0x40_0000_0000)` = [64 GB, 256 GB) | **[核]** sm8475 的 `kgsl_iommu.h`：`KGSL_IOMMU_SVM_BASE64 0x1000000000ULL`、`END64 0x4000000000ULL`。**手机（PJZ110，推测骁龙 8 Elite / Adreno 830，kgsl 比 5.10 新）上是否还是这个值 [手机]**，G0 回答。 |
| V5 | ioctl 数值与结构大小 | **[核]** 对着 `kgsl510.h` 用 host gcc 编出的表核过（`GETPROPERTY c0180902`、`GPU_COMMAND c040094a`、`GPUOBJ_IMPORT c0200948`、`TIMESTAMP_EVENT c0200933`、`WAITTIMESTAMP_CTXTID 400c0907` 等）。 |
| V6 | 借用进程的 seccomp 过滤器只拦「指令地址 < `guest_top`」的 `svc`，更高地址的 `svc` 放行 | **[核]** `os-Linux/cohost.c` `os_cohost_trap_setup`。shim 设计的「gadget」（客户代码跳到内核镜像里的 `svc; ret` 直接发宿主系统调用）因此技术上成立，**但等于给客户机每个进程任意宿主系统调用**，只能当一次性实验，不进产品（见第 4 节）。 |
| V7 | NDK 30 公共 API 够用：`ASurfaceTransaction_setBufferWithRelease` 是 **API 36**；`AHardwareBuffer_sendHandleToUnixSocket/recvHandleFromUnixSocket` API 26；`AHardwareBuffer_isSupported` API 29；`ASurfaceControl_createFromWindow` API 29；`APerformanceHint_*` | **[核]** `surface_control.h:407-412`、`hardware_buffer.h:593/658`、`performance_hint.h`。**没有**公共的 dma-buf→AHardwareBuffer（`createFromHandle/getNativeHandle` 只在 llndk systemapi），所以出图必须是「宿主分配」。 |
| V8 | `msm_kgsl.h` 不在 NDK sysroot | **[侦]** 侦察已搜过。UAPI 头来自 kernel 树 / Mesa 镜像；GPL-2.0 WITH Linux-syscall-note，是否整份入库由 lead 定，本文默认自己写最小头 `kgsl_uapi_min.h`（只含常量和用到的结构）。 |
| V9 | 现有探针模板 | **[核]** `bench/android/app/build.gradle.kts:20-33` 的 `buildVmbench`（NDK clang 把 `bench/native/*.c` 编成可执行的 `lib*.so`），`VmEngine.java` 的 `c0Run()`（逐行读 `C0 PASS/FAIL …`）、`digestNow()`（`DIGEST_RESERVE`）、`LabScreen.kt:423-431` 的 `ListRow`。G0 沿用这些，不另起炉灶。 |

没核实的（全部标 [推] / [手机]）：手机 SELinux 放行了多少；A16 厂商库在客户机里能否加载；blob 真实的 ioctl 集合；手机 kgsl 与 5.10 头的差异；QTI mapper 是否接受宿主分配重建的句柄；ASurfaceControl 在 ColorOS 上的真实帧间隔；hostfs 上 `mmap(PROT_EXEC)`。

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
| 0067 `um-hostdev-map` | 通用宿主设备映射：`um_hostdev_mmap(vma, host_fd, off)`（先 `um_tlb_sync`，整块 VMA 一次 `mmap(MAP_FIXED)`，prot 取自 `vm_flags`）；统一 `vm_operations_struct`：`close` → 宿主 munmap（非 home 进程走 `os_cohost_shoot`）、`fault` → 重映射兜底、`may_split` / `mremap` 拒绝、`mprotect` 转宿主、`access` 返回 -EIO；`mm->context.cohost_devmaps` 计数 | 新 `arch/um/kernel/hostdev.c`、`include/asm/hostdev.h`、`os-Linux/hostdev.c`（一行 `mmap/munmap/mprotect` 封装，**新增 `os_cohost_map_fd()`，不复用只认 4K 的 `os_cohost_map`**）；改 `include/asm/mmu.h` | G2 |
| 0068 `um-cohost-skip-device-vmas` | `um_cohost_flush_user()` 与 `os_cohost_shoot()` 在 `cohost_devmaps>0` 时按 VMA 把范围切开**跳过设备 VMA**；`trap.c:494` 循环加出口：设备 VMA 上 `VM_FAULT_NOPAGE` 且无 PTE → 用户态缺页返回 0、内核态访问返回 -EFAULT | 改 `arch/um/kernel/tlb.c`、`trap.c` | G3（G2 用单线程自检程序，`mm_users==1` 时本来就不 munmap，不依赖它） |
| 0069 `um-hostfd` | 宿主 fd 包装文件（匿名 inode）：fops 转发 `llseek / read / write / unlocked_ioctl / poll / mmap / release`；`hostfd_wrap()`、`hostfd_lookup()`（**只认自己的 fops**）；控制设备 `/dev/vmhostfd`：`HOSTFD_EXPORT(guest_fd)→宿主 fd 号`、`HOSTFD_IMPORT(宿主 fd 号)→客户 fd`；poll 经 `um_request_irq(UM_IRQ_ALLOC, host_fd, IRQ_READ, …)` | 新 `arch/um/drivers/hostfd_kern.c`、`hostfd_user.c`、`hostfd.h` | G3 |
| 0070 `um-kgslpt` | `/dev/kgsl-3d0`（`misc_register`，mode 0666）、`open`（借用进程检查 + 宿主 `open("/dev/kgsl-3d0")`，**路径写死，不接受客户机给路径**）、`unlocked_ioctl`、`mmap`、`get_unmapped_area`（SVM 窗口内选址）、`read`、`release`（显式 `os_close_file`：宿主 fd 表共用，客户进程死了宿主 fd 不会自动关）、`/proc/kgslpt`（计数、未知 ioctl 环形日志、宿主 fd 对账）。**规则引擎 `kgslpt_marshal.c` 是纯 C、不含 Linux 头**（`copy_from/to_user`、`kmalloc`、`fd_translate` 走函数表），可在云端用 host gcc 单测 | 新 `arch/um/drivers/kgslpt_kern.c`、`kgslpt_user.c`（`os_*` 调用）、`kgslpt_marshal.c/.h`、`kgslpt_rules.c`、`kgslpt_uapi.h`；改 `drivers/Kconfig`（`UML_KGSLPT`）、`Makefile`；`android/kernel/android.config` 加一行 | G2（原始模式 + 顶层结构）→ G3（规则表） |
| 0071 `um-dmaheap-shim`（可选） | 客户机 `/dev/dma_heap/{system,system-uncached,qcom,system*}` 与可选 `/dev/ion`，`DMA_HEAP_IOCTL_ALLOC` 转宿主 `system` / `system-uncached`，返回 fd 包装 | 新 `arch/um/drivers/dmaheap_pt_kern.c` | 仅当 G0 追踪证明 blob 自己开堆 |
| 0072 `um-kgslpt-selftest` | `/proc/kgslpt-test`（仿 `cohost_test.c` 的 `/proc/cohost-kvm-test`）：借用进程内跑自检，每项一行 | 新 | G2 / G3 |

**所有 kgslpt 入口先检查** `os_cohost_is_borrower() && current->mm->context.cohost`，否则 `-ENODEV`（经典模式、混合模式没匹配的程序都落在这里，自然回退）。**不碰安全模式的行为。**

### 5.2 宿主 App / 渲染器

| 文件 | 内容 | 级 |
|---|---|---|
| `bench/native/kgslprobe.c`（新）+ `app/build.gradle.kts` 新增 `buildKgslprobe` Exec 任务（照 `buildVmbench`） | G0 子进程探针（可执行的 `libkgslprobe.so`） | G0 |
| `bench/native/gpuprobe_jni.c`（新，共享库 `libgpuprobe.so`，`-shared -fPIC -fvisibility=hidden`，**只链 `-llog -ldl`，EGL / GLES / Vulkan / libandroid / libnativewindow 全部 `dlopen` + `dlsym`**（旧系统缺符号也不会加载失败）；导出 `GpuProbeNative_{abi,run,guardOff}`；Java 侧 `SDK_INT>=29` 才 `System.loadLibrary`，因为 `minSdk=23`） | G0 进程内探针：EGL / Vulkan / AHB / ASurfaceControl / 线程级 ioctl 追踪 | G0 |
| `bench/native/kgsl_uapi_min.h`（新） | 只含常量和用到的结构，不含厂商二进制 | G0 起 |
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

1. 白名单：type ∈ {`0x09` kgsl, `'b'` dma-buf, `'>'` sync_file, `'H'` dma-heap（仅垫片设备）}；其余 `-ENOTTY`。
2. 按 `(type, nr)` 查规则；**没有规则 → `-ENOTTY` + 计数 + 环形日志（cmd/size）**，不悄悄吞。`size > 4096` → `-E2BIG`。
3. `kmalloc` 顶层缓冲，`copy_from_user`；对每个指针字段先 `untagged_addr()`（arm64 TBI 标签，[手机] 客户机 bionic 是否打标未查），校验 `count×elem ≤ cap`（单数组 ≤ 1 MB / 16384 项，单次总预算 ≤ 1 MB），`kmalloc` 弹跳缓冲，`copy_from_user`，**把顶层缓冲里的指针改写成弹跳地址，原值存起来**；嵌套按子规则递归，深度 ≤ 3。
4. `FD_IN`：`fget(客户 fd)`，**只接受 hostfd 包装文件或 kgslpt 文件**，换成宿主 fd 号。客户机内部的 fd（ashmem、memfd、客户机自己的 dma-buf）→ `-EINVAL`（宿主 kgsl 导入不了，这就是缓冲必须由宿主分配的原因）。持有 `fget` 引用到调用返回，防止另一线程 `close` 后宿主 fd 号被复用。
5. `os_ioctl_generic(hostfd, cmd, kbuf)`。**宿主调用之后不做任何重试**（非幂等 ioctl 不会重复执行）；`-EINTR` 的处理见第 8 节。
6. 成功：`FD_OUT` → `hostfd_wrap()` → 客户 fd 号写回；`PTR_OUT/INOUT` 用**保存的客户原指针**拷回；拷出外层结构**前把所有指针字段恢复成客户原值**（不泄漏内核地址）。任何一步失败：关掉新建的宿主 fd，对 `GPUMEM_ALLOC_ID / GPUOBJ_ALLOC / DRAWCTXT_CREATE` 补发对应的 FREE / DESTROY。
7. 规则表字段 `{off, kind, dir, count_off, elem, max_bytes, sel_off, sub, cases}`，kind ∈ `PTR_ARRAY / PTR_BYTES / PTR_STR / FD_IN / FD_OUT / PTR_FD_OUT / UNION / TIMEOUT_MS`；语言草样是设计阶段的草稿（对真 UAPI 头编过，没有进仓库，G3 时按本条字段表重写）。**每条规则 `_Static_assert(sizeof/offsetof)`，UAPI 头换版本编译就失败，不会悄悄错位**；这一条在云端 host gcc 就能跑。
8. 用户 `_IOC_SIZE` 比规则小（老库）：只处理偏移 + 宽度 ≤ size 的字段；比规则大（新库）：照拷，规则之外的字段不处理，日志 `unknown field tail`——**手机 kgsl 比 5.10 头新的字段 / 指针就是这样暴露的**，G0 追踪阶段就应发现。

### 6.2 规则清单（按交付顺序；cmd 值 [核]）

| 级 | ioctl（nr / cmd） | 指针 / fd 规则 |
|---|---|---|
| A（GL 离屏必需） | GETPROPERTY 02 `c0180902` | `value` PTR_BYTES(`sizebytes`, OUT)；type `QUERY_CAPABILITIES(0x27)` / `CONTEXT_PROPERTY(0x28)` 的 `.data` 是二级指针（UNION） |
| | SETPROPERTY 32 `40180932` | `value` PTR_BYTES IN；`PWR_CONSTRAINT(0x12)` 嵌套 `.data` |
| | DRAWCTXT_CREATE/DESTROY 13/14 `c0080913` | 无指针；CREATE 带 rollback |
| | GPUMEM_ALLOC_ID/FREE_ID 34/35 `c0300934`/`c0080935`、GPUMEM_GET_INFO 36 | 无指针；mmap 偏移 = id<<12 |
| | GPUOBJ_ALLOC 45 / FREE 46 / INFO 47 | ALLOC.`metadata` PTR_BYTES(≤64 B)；FREE.`priv` 按 type 含事件 fd（FD_IN，嵌套） |
| | GPUOBJ_IMPORT 48 `c0200948` | `priv` → 按 `type`：DMABUF → `{int fd}` FD_IN；USEADDR（用户页）**默认拒绝**，G0/G3 追踪证明 blob 要才开（需对 `[virtaddr,+size)` 摸页同步，是整个驱动里唯一需要预摸页的地方） |
| | GPUOBJ_SYNC 49、GPUMEM_SYNC_CACHE 37 / BULK 3c | `objs` / `id_list` PTR_ARRAY IN |
| | GPU_COMMAND 4a `c040094a` | `cmdlist/objlist/synclist` 三个 PTR_ARRAY IN；每个 `kgsl_command_syncpoint{priv,size,type}`：`TIMESTAMP(0)` → `priv` 指向 `{context_id,timestamp}`；`FENCE(1)` → `priv` 指向 `{int fd}`（FD_IN）；`TIMELINE(2)` → `priv` 指向 `{timelines ptr,count,size}` → 二级 PTR_ARRAY |
| | WAITTIMESTAMP_CTXTID 07 `400c0907` / READTIMESTAMP_CTXTID 16 / FREEMEMONTIMESTAMP 17 | 无指针（WAIT 阻塞，见第 8 节） |
| | TIMESTAMP_EVENT 33 `c0200933` | `priv` PTR_BYTES(`len`=4, OUT)；`type==FENCE` 时该 int 是**输出 fence fd**（PTR_FD_OUT） |
| | SYNCSOURCE_CREATE/DESTROY/CREATE_FENCE/SIGNAL_FENCE 40–43 | CREATE_FENCE.`fence_fd` FD_OUT；SIGNAL_FENCE.`fence_fd` FD_IN |
| B（Vulkan） | TIMELINE_CREATE/WAIT/QUERY/SIGNAL/FENCE_GET/DESTROY 58–5d | WAIT/SIGNAL `timelines` PTR_ARRAY IN；FENCE_GET.`handle` FD_OUT |
| | GPU_AUX_COMMAND 57 `c0300957` | `cmdlist` → `kgsl_gpu_aux_command_generic[]` → 其 `priv` 指向 bind `rangeslist` / timeline `timelines`；`synclist` 同 GPU_COMMAND |
| | GPUMEM_BIND_RANGES 56 `c0200956` | `ranges` PTR_ARRAY IN；`BIND_FENCE_OUT` 置位时 `fence_id` FD_OUT |
| | GET_FAULT_REPORT 5e | `faultlist` → `kgsl_fault[]` → `fault`，三层，OUT |
| C（可缺） | PERFCOUNTER_* 38–3b、PREEMPTIONCOUNTER_QUERY 4b、GPUOBJ_SET_INFO 4c、SUBMIT_COMMANDS 3d、MAP_USER_MEM 15、RECURRING_COMMAND 5f | G0 追踪里出现才补；PERFCOUNTER 若 SELinux 本来就拒绝则不补 |
| 非 kgsl | `'b'` DMA_BUF_IOCTL_SYNC / SET_NAME / EXPORT/IMPORT_SYNC_FILE；`'>'` SYNC_IOC_MERGE（`fd2` FD_IN + `fence` FD_OUT）/ FILE_INFO（`sync_fence_info` 数组，INOUT，两次调用）/ SET_DEADLINE；`'H'` DMA_HEAP_IOCTL_ALLOC（`fd` FD_OUT）；`lseek(SEEK_END)`（dma-buf 查大小）；`read/write` 弹跳 ≤ 64 KB | 全部挂在 hostfd 包装文件上 |

**规则表的最终依据是 G0 的真实 ioctl 追踪**，上表是「内核源码 + Turnip 推断」，不是 blob 实测 [侦]。G2 的 `/proc/kgslpt` 日志要与 G0 追踪逐条对账（同一份 blob、同一个内核，两份应一致，有差异的就是规则或客户机环境的问题）。

### 6.3 未知 ioctl

默认 `-ENOTTY` + 日志。开发参数 `kgslpt.raw=1`（原始指针模式，带 `pr_warn`）只在 G2 / 排查时用，**发布构件里编译掉**，G6 门槛里明列。

---

## 7. mmap

**这是整个方案里最危险的一点**（侦察和三份设计都指向它，V1 / V2 / V3 已核）。

1. `kgslpt_mmap` 只在借用进程里工作（否则 `-ENODEV`）；`vm_flags |= VM_IO|VM_PFNMAP|VM_DONTEXPAND|VM_DONTDUMP|VM_DONTCOPY`（fork 不继承，与 kgsl 自身一致 [侦]）。
2. **选址由客户机做，宿主只验证**：宿主 kgsl 的 `get_unmapped_area` 只看得到宿主 mm 里已映射的页，看不到客户机尚未缺页的 VMA。`file_operations.get_unmapped_area` 在客户机 VMA 树里自下而上找 [64 GB, 256 GB) 内的空位（V4；`align_mask` = `min(roundup_pow_of_two(len), 2 MB)-1`，kgsl 的 `get_align()` 可能要求更大，失败后翻倍到 64 MB 再试），**当场**对宿主 `mmap(addr, len, prot, MAP_SHARED|MAP_FIXED, hostfd, pgoff<<12)`（先 `um_tlb_sync`，持写锁）。宿主返回 `-ENOMEM/-EEXIST`（GPU VA 被占）→ 候选后移，≤16 次；`-EBUSY`（该对象已有 GPU 地址）→ 直接返回；`-ERANGE`/`-EINVAL` → 翻倍对齐重试一次。选址阶段做宿主 mmap 是因为只有这里能重试。窗口外的非 CPU-map 对象不受窗口限制，同样 `MAP_FIXED` 到客户机选的地址。
   - 窗口与客户机布局：客户区 task_size = 320 GB（[侦] cohost.md），PIE 可执行文件从 ~213 GB 起（[侦]）也落在窗口内，所以窗口并非空的；选址是找洞，不是假定为空。窗口压力（WebView 之类越过 256 GB）[手机]，`/proc/kgslpt` 记录重试次数。
3. **躲冲刷（补丁 0068，V1+V2）**：`um_cohost_flush_user` 遍历 `[s,e)`，把设备 VMA 从待冲刷范围里减掉，只对剩下的段 `os_cohost_drop / os_cohost_shoot`。`cohost_devmaps==0` 的进程走原路径，零额外开销。**不能靠「缺页后重映射」兜底**：对 SVM 对象重映射必得 `-EBUSY`（V1），所以 `fault` 回调只对非 SVM 对象（dma-buf、非 CPU-map）有效，对 SVM 对象 `VM_FAULT_SIGBUS` + `WARN_ONCE`（表示 0068 漏了一条冲刷路径）。
4. `vm_ops->close`：home 进程直接 `os_cohost_drop(start,len)`，否则 `os_cohost_shoot`（补丁 0057）；`mremap` / 部分 `munmap` / `mprotect` 拆分拒绝。进程退出和 exec 的整段 `os_cohost_unmap_guest()` 会带走设备映射，宿主 kgsl 的 VMA close 正常引用计数。
5. **已知局限**：客户内核自己读写设备 VMA 地址（`read()` 到 GPU 缓冲、`process_vm_readv`、ptrace peek）走客户页表，没有 PTE，会 -EFAULT；真 Android 上这是能行的。影响面窄，先接受，`fault` 里计数（`kernel access to device vma`）；若有人踩到，补 uaccess 回退（对设备 VMA 直接用宿主地址 `memcpy`，借用进程里成立）。
6. **分级**：G2 的自检程序是单线程、不 fork，`mm_users==1` 时 `um_cohost_flush_user` 本来就不 munmap（`tlb.c`，[核]），所以 G2 **不依赖 0068**，先用最小改动看到「客户机真的碰到了 kgsl」；0068 + 多线程回归在 G3。
7. cache 一致性：UML 在 arm64 宿主上原生执行，缓存维护由宿主 kgsl / dma-buf 做，客户机里**不做任何 cache 维护**；WRITEBACK 映射靠转发的 `GPUMEM_SYNC_CACHE` / `GPUOBJ_SYNC` / `DMA_BUF_IOCTL_SYNC`。[推]
8. dma-buf fd 的 mmap（hostfd 包装文件）走同一条 `um_hostdev_mmap`，不要求 SVM 窗口，用默认 `get_unmapped_area`；可重映射。

---

## 8. 同步：fence、poll、阻塞

- **fd 翻译**是核心机制：`hostfd_wrap`（宿主 fd → 客户 fd）、`hostfd_lookup`（客户 fd → 宿主 fd，只认自己的 fops）、`release` 时 `os_close_file`。宿主 fd 表共用，**客户进程退出不会自动关宿主 fd，必须靠 `release`**；每个包装 fd 在 `/proc/kgslpt` 登记，开机自检、关机时对账（泄漏 = 摘要标红）。
- **poll**（`libsync`、Looper、SF 都会对 sync_file 做 poll/epoll）：`poll_wait` + 宿主 `ppoll(timeout=0)`；首次 `poll_wait` 时懒登记 `um_request_irq(UM_IRQ_ALLOC, host_fd, IRQ_READ, …)`（goldfish_pipe 已有此机制，`goldfish_pipe_kern.c:493` [侦]），宿主 fd 可读 → 唤醒客户机等待队列。sync_file 就绪是一次性单调的，边沿触发够用。**UML sigio 的唤醒延迟没测过 [手机]**（G2/G3 测）；第一版允许延迟高，present 的 acquire fence 先不转发宿主，由客户机 HWC 自己 poll。
- **阻塞型 ioctl**（`WAITTIMESTAMP_CTXTID`、`TIMELINE_WAIT`，GPU_COMMAND 资源紧张时也可能）：客户 CPU = 宿主线程，睡在宿主 ioctl 里这个客户 CPU 就被占住（`PREEMPT_VOLUNTARY` 不可抢占），SIGKILL 也叫不醒；借用进程时钟信号处理函数是 `SA_RESTART`（`cohost.c:1385` [侦]），被打断的宿主 ioctl 只有返回 `-ERESTARTSYS` 才自动重启，所以驱动自己对 `-EINTR` 循环（上限 64 次，仍失败返回 `-EINTR` 让客户 libc 重试）。
  - **第一版切片**：把超时切成 ≤ 2 ms 的宿主等待，片间 `cond_resched()` 并检查 `signal_pending`（有信号 → `-ERESTARTSYS`），剩余时间累计。
  - **第二版事件化（G6）**：`TIMESTAMP_EVENT(FENCE)` 拿到 sync_file → 走 poll/sigio，不占 CPU；额外一次宿主 ioctl + 一个 fd，是否值得由 G4 / G6 的 CPU 占用数据决定。
  - 宿主 `WAITTIMESTAMP` 被 SIGALRM 打断时到底返回 EINTR 还是透明重启 [手机]，G0 测。
- 栅栏产生：Adreno EGL 的 `eglDupNativeFenceFDANDROID`、Vulkan sync-fd 信号量 → kgsl `TIMESTAMP_EVENT / SYNCSOURCE_CREATE_FENCE / TIMELINE_FENCE_GET` → `FD_OUT` 包装；GPU 侧消费（`GPU_COMMAND` 的 syncpoint.fence）不阻塞客户 CPU。
- GPU 复位：`GETPROPERTY(GPU_RESET_STAT)` 原样透传；复位期间 App 自己的 UI 也会卡 [推]，无法隔离。

---

## 9. 出图

沿用侦察笔记的 **P1**（全公共 API，API 29，release 回调 API 36 [核 V7]），分三小步，每步可单独在手机上看到结果。

1. **PresentWorker 自环（G0 已做）**：`ASurfaceControl_createFromWindow(SurfaceView 的 ANativeWindow)` 建子层，`ASurfaceTransaction_setBuffer(txn, sc, ahb, acquire_fence)` + `setBufferWithRelease`（`dlsym`，A16 才有）。G0 里用 CPU 画的渐变 AHB 每 vsync 换一块，测实际帧间隔与「一帧一释放」是否成立。G5 把这段代码原样搬进 `android/gfx/vmpresent.cpp`。
2. **客户机测试客户端（不需要 Adreno）** `android/gpu/vmpresent-test.c`：经 `vmpresent` 向宿主要 N 块 AHB（宿主 `AHardwareBuffer_sendHandleToUnixSocket` 取出 payload 与 dma-buf fd，同进程 socketpair，fd 已在共享表里），客户机把宿主 fd 包成客户 fd、mmap，CPU 画 60 Hz 色条，present，用 release 回调同步。回答 fence 语义、缓冲轮转（3–4 块）、子层帧间隔。
3. **真合成**：
   - **route H 分配**：`vmgralloc`（客户机 IAllocator 代理）`allocate()` 转给宿主 `AHardwareBuffer_allocate`（用途位 `GPU_FRAMEBUFFER | GPU_SAMPLED_IMAGE | COMPOSER_OVERLAY`，gralloc 与 AHB 用途位同值，VENDOR 位透传；先 `isSupported`），宿主用公共 `sendHandleToUnixSocket` 取出句柄字节和 fd，客户机把宿主 fd 号 `HOSTFD_IMPORT` 成客户 fd、按 `'GB01'` 魔数 + `numFds/numInts` 重建 `native_handle_t`（**其余整体当不透明字节**，不匹配就失败回退）。客户机里用**手机自己的 QTI mapper** `importBuffer`——**它是否接受这样重建的 `private_handle_t`（magic / pid / id 校验）是整条出图线的核心未知 [手机]**。
   - **`vmhwc`**：AIDL composer3 client-only，`validateDisplay` 全部改 CLIENT；`presentDisplay` 把 client target 句柄（`HOSTFD_EXPORT` → 宿主 fd 号）+ acquire fence + 序号发给宿主；present fence 用**现有 goldfish_sync 时间线**（`vmgfx.cpp` 已有这套，V9），宿主在释放回调里 `SYNC_INC`，所以 SF 等的 present fence 是真的「上一块缓冲宿主不再读了」。vsync 先用 `androidboot.qemu.vsync` 定时器，量到抖动再换 `AChoreographer_postVsyncCallback`（API 33）。
   - **宿主**：`fstat(宿主 fd).st_ino` → 缓冲表 → `AHardwareBuffer*`，`dup(acquire_fd)` → `setBuffer`。UBWC 由手机显示管线原生处理，不占宿主 GPU，不需要宿主 EGL 上下文。
4. **退路**：QTI mapper 拒绝 route H 句柄 → 退到 P2（宿主 `eglGetNativeClientBufferANDROID` → EGLImage → 纹理 → 全屏 quad，复用 vmgfx 的 EGL 上下文；代价是宿主 GPU 多一次全屏读写和一帧延迟）；仍不行 → 显示面用 CPU 拷贝，仅作对拍，此时直通的帧率意义不大。
5. 与 gfxstream 互斥（同一个 SurfaceView 窗口）：直通模式客户机不连 `pipe:opengles`，gfxstream 的 `RenderLib` 本来就是首个连接才 `initRenderer`（`vmgfx.cpp:984-1050`），不占资源；切换 = 重启虚拟机。

---

## 10. 客户机 ROM 与厂商库

- **版本**：roadmap 规则「ROM ≥ 手机系统」。手机是 Android 16，当前客户机是 android-34 emulator 镜像（Android 14），`SystemImport` 导入 GSI 只换 system、vendor 仍是 emulator 的 [仓库]。所以**这台手机现在会被判回退到 gfxstream**。要让直通有意义：(a) A16 GSI（任务 #63「导入 GSI」同一件事），或 (b) 用 G1 实测证明 A16 的 Adreno 库能在 A14 system 上加载到「open kgsl」那一步。**`GpuGate` 的版本规则因此写成**：客户机 `ro.build.version.sdk ≥ Build.VERSION.SDK_INT`，**或** 本 (手机 fingerprint, ROM fingerprint) 组合上 G1 dry-load 已记录 PASS。roadmap.md 里那句话不动，这是它的可实测放宽。
- **vendor**：保持 android-34 emulator 的，再叠手机的 Adreno 库（Treble 允许 vendor 比 system 旧，但这条本仓库没验证过，是 G1 的第一个问题）。VINTF/FCM 不匹配时 vinit 补「加 HAL」（现有 `strip_hals` 只会删）。
- **要放进客户机的库（运行时读，不入库）**：以 G0 在 EGL / Vulkan / AHB 初始化**之后**读到的 `/proc/self/maps` 里 `/vendor` 库实测为准，再做 `DT_NEEDED` 闭包；预期包括 `/vendor/lib64/egl/{libEGL_adreno, libGLESv2_adreno, libGLESv1_CM_adreno, eglSubDriverAndroid, libq3dtools_adreno}.so`、`libgsl.so`、`libadreno_utils.so`、`libllvm-*.so`、`libCB.so`、`hw/vulkan.adreno.so`、QTI mapper（`hw/mapper.qti.so` 或 `mapper@4.0-impl-qti-display`）、`libqdMetaData.so`、`libgralloc.qti.so`、`libdmabufheap.so` 等 [推，名字以 maps 为准]。**不是 `same_process_hal_file` 的文件（QTI allocator 服务二进制、vintf、rc）app 多半读不到 [推]，所以 allocator 用自己的 `vmgralloc`。**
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
| **G0 手机探路** | 第 14 节：`kgslprobe` + `libgpuprobe` + `GpuGate` + 摘要段（G0A 子集已实现，见 14.7；G0B 未做） | 开发者选项「GPU 直通 G0 探路」，前台约 1–2 分钟（中间弹全屏测试画面几秒） | 第 14.4 节的 NO_GO / GFXSTREAM_ONLY / PASSTHROUGH_CANDIDATE（以及实现里多出的 UNKNOWN）判决；追踪文件完整 | NO_GO → 整条停在 gfxstream；只是显示面不行则继续 | 1.5–2.5 周 |
| **G1 客户机「只加载」** | `VendorOverlay`、vinit 覆盖、`vmgpu-dryload`、A16 GSI 开机（并入任务 #63） | 开发者选项「G1 只加载」（重新开机一次，带 `vm.gpu.overlay=1 vm.gpu.dryload=1`，经典 / 同址均可） | 至少一种 ROM（A14 现状或 A16 GSI）上：`libEGL_adreno / libGLESv2_adreno / libgsl / vulkan.adreno / mapper` 全部 `dlopen(RTLD_NOW)` 通过并 `eglInitialize` 走到 `open /dev/kgsl-3d0 → ENOENT`；该 ROM 在 `cohost=all` 下 5 次开机 ≥ 4 次 `sys.boot_completed=1`；记录 hostfs `PROT_EXEC` 是否可用与冷加载耗时 | 两种 ROM 都不过 → **NO_GO**，把 `dlerror` 全文交给下游判断是否做垫片库 | 2–3 周 |
| **G2 内核转发最小闭环（3a）** | 补丁 0067 + 0070（原始指针模式 + 顶层结构）+ 0072 自检；`kgslpt-selftest` | 同址模式开机带 `vm.gpu.selftest=1`；摘要里 `G2 PASS/FAIL <步骤>` 与 `/proc/kgslpt` | 自检全 PASS：GETPROPERTY 与 G0 同一调用**逐字节一致**；ALLOC_ID + mmap 后 `GPUOBJ_INFO.gpuaddr == mmap 地址`（证明 CPU 地址 = GPU 地址，SVM 身份）；写读回一致；free/close 后 `/proc/kgslpt` 宿主 fd 计数 = 0；EFAULT 重试 = 0 或可解释；每次转发开销 **中位数 ≤ 10 µs**（预期 3–6 µs [推]） | 最可能败在 mmap 簿记：先停下修补丁，不进 G3 | 2–3 周 |
| **G3 内核转发完整（3b）** | 补丁 0068 + 0069、规则引擎与全部 A/B 类规则、阻塞切片、`kgslpt.fail` 故障注入；host 单测 `bench/uml/tests/kgslpt/` | `vm.gpu.selftest=1` 的扩展项：多线程 + fork + ptrace 写后访问 kgsl 缓冲 | **云端**：host gcc 单测全绿 + `_Static_assert` 对 UAPI 头全过。**手机**：冲刷回归（多线程 + fork + ptrace 写）100 次 0 次 SIGBUS / 丢映射；1000 次 open/close 宿主 fd 对账 0 泄漏；`cohost=all` 5 连开不退化、`cohost-hello` / C3 开机不退化；`/proc/kgslpt` 未知 ioctl = 0（与 G0 追踪对账）；sync_file `poll` 唤醒延迟有数 | 0068 做不干净 → 限制为「只有单线程进程可用」（降级，意义大减）或放弃；其它项修 | 3–4 周 |
| **G4 Adreno 离屏** | `gpu-hello`（GL + Vulkan）、属性 / sysfs 伪造 | `vm.gpu.hello=1`；摘要 `G4 PASS gles-readback / vk-readback / fence-poll` | GL 清屏 + `glReadPixels` 像素**逐字节**正确；`GL_RENDERER` 含 Adreno；Vulkan 清屏 + 拷回正确；100 次运行无泄漏；**每帧 ioctl 数 × 每次开销 ≤ 4 ms**（约占 16.7 ms 预算的 1/4，数字来自 `/proc/kgslpt` 计数；[推]，这是评估 60 帧可行性的第一个真实数字） | 库加载失败（符号 / 命名空间）→ 看 dlerror，评估垫片库或放弃；ioctl 开销超标 → 评估 vsyscall 式改写（cohost.md 的「svc 改写」尚未做 [核]）再判断 | 2–3 周 |
| **G5 上屏** | `vmpresent`、`PresentWorker`、`vmgralloc`、`vmhwc` | ① 开发者选项「直通上屏测试」（CPU 色条）；② `gpuMode=passthrough` 开机 | 桌面出画面且无撕裂；**30 fps 稳定持续 60 s**；present fence 语义正确（没有缓冲被两边同时写）；PresentWorker 帧间隔 p95 ≤ 2×vsync；`dumpsys SurfaceFlinger` 宿主侧看到子层 | QTI mapper 拒绝 route H 句柄 → P2；仍不行 → 显示面退化，直通停在「离屏」 | 5–7 周 |
| **G6 稳定、自动选择、发布判决** | `gpuMode=auto`、回退全链路、对账、WAITTIMESTAMP 事件化、vsync 对齐 | 「测流畅度」与 gfxstream **同场景同脚本**对比；一小时压力；故障注入按钮 | 滑动测试**平均 ≥ 55 fps、掉帧率 < 5%**，且 p95 帧间隔或宿主 CPU 占用相对**第 15 节并行轨之后的 gfxstream 基线**有明确优势；一小时无泄漏、无 GPU 复位崩溃；第 11 节全部回退路径在故障注入下验证；发布构件里 `kgslpt.raw` 已编译掉 | 帧率不达标 → 保留「实验功能」，默认仍 gfxstream | 2–3 周 |

**合计 ≈ 18–26 周。** 如果 G0 / G1 判 NO_GO，已花的只有 3.5–5.5 周，且没有一行内核补丁被浪费；G0 的追踪文件、AHB 自环、`GpuGate`，以及 G1 的 overlay 构造器，直接成为后面各级的输入。

---

## 14. G0 的精确定义

**目的**：用 App 里一个按钮，在**不开虚拟机、不改内核、不 root** 的前提下，一次性回答所有能一票否决方案、或决定规则表 / 出图路线的手机侧未知。G0 做完，`GpuGate` 就能算出判决，且判决能被缓存并驱动后面每一级。

### 14.1 为什么拆成「子进程 + 进程内」两部分

- **子进程** `libkgslprobe.so`（可执行，`ProcessBuilder(nativeLibraryDir/libkgslprobe.so)`，照 `c0Run()`）：和 UML 内核、借用进程**同一个 uid、同一个 SELinux 域、同一个 seccomp 过滤器**（[侦] 仓库 c0 探针的前提），所以它测出来的 kgsl / dma-heap / vendor 读取结果 = UML 将来能做到的。纯 C，不依赖 Java / ART。
- **进程内** `libgpuprobe.so`（JNI，`System.loadLibrary`，App 命名空间）：EGL / Vulkan / AHardwareBuffer / ASurfaceControl 需要 App 的链接器命名空间和 SurfaceView 窗口，plain 可执行文件在 `nativeLibraryDir` 里能否 `dlopen` 平台 EGL **没有验证 [手机]**，所以这部分放进程内。它测的是 App 进程自己的能力（宿主侧 present 要用它）。
- 两部分各自输出行 `G0 PASS|FAIL|INFO|SKIP <id> <文本>`，结尾 `G0 done`；格式沿用 `C0` 解析器。**顺序**：进程内部分先跑（做完 AHB 分配并把 `/proc/self/maps` 写到 `files/g0/maps.txt`），再起子进程（它读 maps.txt 做库可读性），最后跑内存斜坡。

### 14.2 测试项（每项一个 id；`P/F` = 该项 PASS/FAIL 的判据）

**A. 子进程 `kgslprobe`（kgsl / 堆 / 库 / 同步）**

| id | 做什么 | 回答什么 | PASS 判据 / 记录 |
|---|---|---|---|
| `env.page` | `getpagesize()`、`uname -r`、`/proc/self/status` 的 `Seccomp:`、`/proc/self/attr/current`（SELinux 上下文）、`/proc/sys/vm/max_map_count`、`RLIMIT_NOFILE/AS/NPROC`、`/proc/meminfo` 的 `MemTotal/MemAvailable`、`/proc/self/cgroup`，`mmap(MAP_FIXED_NOREPLACE)` 在 `1<<38`（256 GB）与 `1<<46` 各试一次 | 页大小；宿主 VA 位数；SELinux 域；内存 / fd / map 上限 | **P = 页大小 4096**（≠4K 则 cohost 前提不成立 → NO_GO）；其余只记录 |
| `kgsl.open` | `open("/dev/kgsl-3d0", O_RDWR)`（记 errno：`EACCES`=SELinux、`ENOENT`、`EPERM`）；`fstat` 取 rdev | SELinux 是否放行 | P = 成功 |
| `kgsl.prop` | `DEVICE_GETPROPERTY`（`c0180902`）取 `DEVICE_INFO(0x1)`（chip_id、device_id、gmem）、`GPU_MODEL(0x29)`（字符串）、`UBWC_MODE(0x1B)`、`HIGHEST_BANK_BIT(0x17)`、`UCHE_GMEM_VADDR(0x13)`、`VK_DEVICE_ID(0x2A)`、`SPEED_BIN(0x25)`、`GPU_RESET_STAT(0x9)`、`DEVICE_BITNESS(0x18)`、`QUERY_CAPABILITIES(0x27)`、`SECURE_CTXT_SUPPORT(0x24)`；**每个 type 一行**，值或 errno | GPU 型号 / chip id / 属性；哪些 type 被拒 | P = `DEVICE_INFO` 与 `GPU_MODEL` 成功；其余记录（逐字节值 G2 要对账） |
| `kgsl.ctx` | `DRAWCTXT_CREATE`（`c0080913`）分别以 `KGSL_CONTEXT_TYPE_GL(1)` 与 `TYPE_VK(5)` 的 flags 创建，再 `DESTROY`（**G0A 只建 GL 那一个**，VK 留给 G0B） | GL / VK 上下文能否建 | P = 两种都成功（G0A：GL 成功） |
| `kgsl.mem` | `GPUMEM_ALLOC_ID`（`c0300934`）矩阵：{4 KB, 2 MB, 64 MB} × {无 / `USE_CPU_MAP`} × {WRITECOMBINE, UNCACHED, WRITEBACK}；`GPUOBJ_ALLOC / INFO / FREE`；每项 `mmap` + 写读回 + `GPUOBJ_INFO` 比较 | 哪些组合可用；非 SVM 对象的 mmap | 记录矩阵；P = 至少「USE_CPU_MAP + WRITEBACK 4 KB」与「非 CPU-map」各一项成功 |
| `kgsl.svm` | 对 `USE_CPU_MAP` 对象 `mmap(MAP_FIXED)`：窗口内（[64 GB, 256 GB) 取 5 个对齐地址）、窗口外（预期 `-ERANGE`）、非对齐、`len` ≠ 对象大小、`off` ≠ 0 的部分映射；每次成功后 `GPUOBJ_INFO.gpuaddr == addr`？；**`munmap` 后对同一对象再 `mmap`（同址与异址）→ 预期 `-EBUSY`**（V1 的手机实证）；记录窗口实际上下界（二分探测） | V4 在手机上是否成立；选址策略；V1/V2 的必要性 | **P = 窗口内 `MAP_FIXED` 成功且 gpuaddr 等于 addr**。窗口行为与假设不符且不能通过改规则恢复 → GFXSTREAM_ONLY；再映射 `-EBUSY` 只是确认 0068 必要，不影响判决 |
| `kgsl.fork` | 父开 fd，`fork()` 出子进程（另一 tgid）**用同一 fd** 发 `GETPROPERTY / DRAWCTXT_CREATE / ALLOC_ID / mmap`；子进程另开自己的 fd 再做一遍 | 跨 fork 的 process_priv / 页表语义（对应 zygote / 借用进程模型） | 记录；P = 子进程用父 fd 的 ioctl 成功 |
| `kgsl.sync` | `SYNCSOURCE_CREATE + CREATE_FENCE + poll + SIGNAL_FENCE`；`TIMELINE_CREATE + FENCE_GET + SIGNAL + poll`；`TIMESTAMP_EVENT(FENCE)`（若能构造）；测 sync_file 从 signal 到 `poll` 可读的延迟（200 次，p50/p99） | sync_file 类 ioctl 是否可用；宿主 poll 延迟基线 | P = 至少一种 fence 创建 + signal + poll 成功 |
| `kgsl.wait` | `TIMELINE_WAIT`（或对未来 timestamp 的 `WAITTIMESTAMP_CTXTID`，`400c0907`）带 1 ms / 5 ms 超时 200 次，记延迟分布；再 `setitimer(ITIMER_REAL, 1 ms)` + `SA_RESTART` 处理函数下做 50 ms 等待，记**返回值 / errno 与是否透明重启** | 阻塞切片的精度；EINTR 与 `SA_RESTART` 语义（第 8 节 [手机] 未知） | 记录；这是 G3 切片设计的输入 |
| `kgsl.ioctls` | 对 `GPUMEM_BIND_RANGES / PERFCOUNTER_GET / SETPROPERTY(PWR_CONSTRAINT) / GPUOBJ_SYNC / GPUMEM_SYNC_CACHE_BULK / GET_FAULT_REPORT` 等发**无害参数**，记 errno：`EACCES/EPERM` = SELinux xperm 收窄；`EINVAL/ENOTTY` = kgsl 自身；另外对 nr 0x60–0x7f 各发一次探测，记哪些号**不是 `-ENOTTY`**（手机 kgsl 比 5.10 多出的 ioctl） | SELinux 对完整 ioctl 集的放行；手机 kgsl UAPI 与 5.10 的差异 | P = 无 `EACCES/EPERM`（PERFCOUNTER 单独记，允许被拒）；有 nr>0x5f 的号 → INFO，规则表要补 |
| `heap.matrix` | 对 `/dev/dma_heap/{system, system-uncached, qcom,system, qcom,system-uncached, qcom,display, system-secure}`、`/dev/ion`：`open` → `DMA_HEAP_IOCTL_ALLOC`(1 MB) → `GPUOBJ_IMPORT`（`c0200948`，type DMABUF）→ `mmap` → `DMA_BUF_IOCTL_SYNC` → `lseek(SEEK_END)`；记 errno 与耗时 | route G 是否可行；哪个堆可当 `system`/`system-uncached` 别名 | 记录；不影响判决（route H 不需要）。`system` 与 `system-uncached` 至少一个导入 kgsl 成功 = INFO「可作垫片后端」 |
| `lib.inventory` | 读 `files/g0/maps.txt`（进程内部分写的 `/vendor/...` 库实测列表）；对每个文件 `open + read(4) + mmap(PROT_READ|PROT_EXEC)`；解析 ELF `.dynamic` 的 `DT_NEEDED` 做闭包（**只读 ELF 头与动态段，不复制文件**），对闭包里不在系统分区的库同样试读；输出：总数、可读数、**不可读的文件名清单**、可读文件总字节数（规划 overlay 与内存）、每个文件 sha256 前 8 位 | 厂商库闭包能否被 App 读到（`vendor_file` vs `same_process_hal_file`） | **P = maps 里每个 `/vendor` 库与其 DT_NEEDED 闭包内的厂商库全部可读**；核心库（`libEGL_adreno / libGLESv2_adreno / libgsl / vulkan.adreno / QTI mapper`）任一读不到 → NO_GO |
| `lib.props` | 用 `__system_property_get` 读 `ro.hardware.egl`、`ro.hardware.vulkan`、`ro.board.platform`、`ro.product.board`、`ro.hardware.gralloc`、`ro.opengles.version`、`ro.build.version.sdk/release`、`ro.vendor.build.version.sdk`、`ro.vndk.version`、`ro.vendor.api_level`、`ro.soc.model`；不可读的记「不可读」 | 要在客户机里设什么属性 | 记录 |
| `sys.inventory` | `access/open/read` 以下路径并记可读性与前 64 字节文本：`/sys/class/kgsl/kgsl-3d0/{gpu_model,gpuclk,max_gpuclk,devfreq/*}`、`/sys/class/kgsl/kgsl/proc/<自己的pid>/`、`/sys/devices/platform/soc/*kgsl*`、`/sys/kernel/dmabuf/buffers/`、`/proc/self/fdinfo/<kgsl fd>` | 客户机里要用 tmpfs 伪造哪些节点（第 10 节） | 记录 |

**B. 进程内 `libgpuprobe`（EGL / Vulkan / AHB / 出图）**

| id | 做什么 | 回答什么 | PASS 判据 / 记录 |
|---|---|---|---|
| `egl.info` | `eglGetDisplay/eglInitialize`，EGL 版本；`EGL_VENDOR/VERSION`；**客户端扩展与显示扩展全量写文件**，摘要里只给关键项的有/无：`EGL_ANDROID_native_fence_sync`、`EGL_KHR_wait_sync`、`EGL_ANDROID_get_native_client_buffer`、`EGL_ANDROID_image_native_buffer`、`EGL_EXT_image_dma_buf_import`、`EGL_EXT_image_dma_buf_import_modifiers`、`EGL_KHR_fence_sync`、`EGL_KHR_surfaceless_context`；GLES：`GL_VERSION / GL_RENDERER / GL_VENDOR`、是否 ES 3.2、`GL_MAX_TEXTURE_SIZE`、扩展数 | 手机 EGL 能力；宿主 ES 版本（决定 gfxstream GLES 3.2 开关，第 15 节） | P = EGL 初始化成功；`native_fence_sync` 与 `get_native_client_buffer` 有 = INFO「P2 备选可行」 |
| `vk.info` | `vkEnumerateInstanceVersion`、实例扩展、`vkCreateInstance` + 物理设备属性（deviceName、driverVersion、apiVersion、vendorID/deviceID）、设备扩展：`VK_ANDROID_external_memory_android_hardware_buffer`、`VK_EXT_external_memory_dma_buf`、`VK_KHR_external_fence_fd`、`VK_KHR_external_semaphore_fd`、`VK_KHR_timeline_semaphore`、`VK_EXT_image_drm_format_modifier`；内存堆大小 | Vulkan 能力；blob 与 `GPU_MODEL`/`VK_DEVICE_ID` 对得上 | P = 创建设备成功；其余记录 |
| `ahb.support` | `AHardwareBuffer_isSupported` 矩阵：{RGBA8888, RGBX8888, RGB565, RGBA_FP16, RGBA1010102, YCbCr_420_888, BLOB} × {`CPU_READ/WRITE_OFTEN`；`GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE`；`…|COMPOSER_OVERLAY`} | route H 能支持的格式集 | 记录；P = RGBA8888 × `GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE|COMPOSER_OVERLAY` 支持 |
| `ahb.alloc` | 用**真实屏幕大小**分配 RGBA8888、`GPU_FRAMEBUFFER|GPU_SAMPLED_IMAGE|COMPOSER_OVERLAY|CPU_WRITE_RARELY`；`describe` 取 stride；`AHardwareBuffer_getId`；`lock` 写渐变 + `unlock`；记录是否 UBWC（stride 与线性 `4*w` 是否一致，间接判断） | 宿主能否分配 client target；UBWC 与否 | P = 分配 + lock 写成功 |
| `ahb.dmabuf` | **dma-buf fd 导出**：`AHardwareBuffer_sendHandleToUnixSocket(ahb, sv[0])` → `recvmsg(sv[1])` 取 payload 与 `SCM_RIGHTS` fd 列表；解析 payload 头只看魔数 `'GB01'`、`numFds`、`numInts`（其余当不透明字节）；对每个 fd：`fstat`、`readlink /proc/self/fd/N`（期望含 `dmabuf`）、`lseek(SEEK_END)` 大小、`mmap` 并读回 `ahb.alloc` 写的渐变，比较；`DMA_BUF_IOCTL_SYNC` | 公共 API 导出的 fd 是不是同一块内存；`numFds`（数据 + metadata？）；这是 route H 句柄传输的下限 | **P = 至少一个 fd 能 mmap 并与 `ahb.alloc` 写入逐字节一致** |
| `ahb.roundtrip` | 把上面的 payload + fd 用 `AHardwareBuffer_recvHandleFromUnixSocket` 收回成新 `AHardwareBuffer*`，比较 `getId` 与 `describe`，`lock` 读渐变比较 | 手机 mapper 接受「自己 flatten 出来的」句柄（K13 的下限；**不能证明**接受另一个进程重建的句柄，那是 G5 的问题） | P = id 相同且内容一致 |
| `ahb.egl_import` | **EGL dma-buf 导入往返**：(a) `eglCreateImageKHR(EGL_LINUX_DMA_BUF_EXT)` 用 `ahb.dmabuf` 的 fd + `DRM_FORMAT_ABGR8888` + `pitch = stride*4`（有 `_modifiers` 扩展时再带 `eglQueryDmaBufFormatsEXT/ModifiersEXT` 的列表，记有无 QCOM 压缩 modifier）→ 绑纹理 → FBO 读回，比较渐变；(b) `eglGetNativeClientBufferANDROID(ahb)` → `EGL_NATIVE_BUFFER_ANDROID` EGLImage → 纹理 → 读回比较（P2 路径）；分别对 `CPU_WRITE_OFTEN` 缓冲和 `GPU_FRAMEBUFFER` 缓冲各跑一遍（后者更可能 UBWC） | dma-buf 直导入与 AHB 导入哪个可用；UBWC 是否让直导入失效 | **P(a) 记录**（失败不影响判决，只是确认 P4 路线作废）；**P(b) 必须成功** 否则 P2 备选作废 |
| `ahb.kgsl_import` | 在进程内 `open /dev/kgsl-3d0`，把 `ahb.dmabuf` 的数据 fd 做 `GPUOBJ_IMPORT(type=DMABUF)` → `GPUOBJ_INFO` → `mmap`，比较渐变 | **客户机里的 Adreno blob 会做的正是这一步**（导入 gralloc 的 dma-buf fd）：宿主 kgsl 能否导入宿主 AHB 的 dma-buf | **P = 导入成功且内容一致**；失败 → route H 的前提（blob 能 import 宿主缓冲）不成立 → 记 FAIL 并在判决里降级为「出图需另想办法」，但不否决离屏 |
| `surf.loop` | 弹一个全屏测试 `SurfaceView` 页面（几秒）：`ASurfaceControl_createFromWindow(window)` 建子层；3 块 `ahb.alloc` 缓冲轮转，每 vsync（`AChoreographer_postVsyncCallback`，API 33，否则 `postFrameCallback64`）换一块 CPU 画的帧序号渐变，`ASurfaceTransaction_setBuffer`；挂 `setOnComplete`（取 latch time、present fence、`getPreviousReleaseFenceFd`），API 36 用 `setBufferWithRelease`（`dlsym`）；跑 **300 帧**，分别以面板默认刷新率与 `setFrameRate(60)` 各一遍；输出 latch 间隔 p50/p95/p99、掉帧数、release 回调数 vs 提交帧数（**一帧一释放是否成立**）、`Display.getSupportedModes()` 的刷新率列表 | 宿主 PresentWorker 能否稳定提交；释放时序；`setFrameRate` 对 SurfaceView 子层是否生效（K12）；**宿主侧能支撑的最高呈现节奏**（它给任何方案划上限） | **P = 300 帧提交完成、无异常、release 回调数 ≥ 提交数 − 缓冲数**；p95 间隔 ≤ 2×vsync = INFO「PASS(60)」；做不出画面 → 显示面降级到 P2，不否决 |
| `asurf.api` | 对以下符号 `dlsym(libandroid.so)` 并记有 / 无：`ASurfaceControl_createFromWindow`、`ASurfaceTransaction_setBuffer`、`…setBufferWithRelease`、`…setOnComplete`、`…setFrameRate`、`…setEnableBackPressure`、`…setDesiredPresentTime`、`…setFrameTimeline`、`AChoreographer_postVsyncCallback`、`AHardwareBuffer_isSupported / getId`、`APerformanceHint_*` | ASurfaceTransaction 可用性（问题单点名要的一项） | P = `createFromWindow` 与 `setBuffer` 存在 |
| `adpf.hint` | `PerformanceHintManager.createHintSession`：(a) App 自己的线程 tid；(b) **子进程**线程 tid（探针子进程起一个线程把 tid 经 stdout 报出）；`getPreferredUpdateRateNanos`；`reportActualWorkDuration` 一次；记 `SecurityException` / 成功 | ADPF 能否接受 UML / 借用进程的线程（第 15 节 W2；不影响直通判决） | 记录 |
| `trace.real` | **真实 ioctl 追踪（最关键）**：在**专用线程**里装线程级 seccomp 过滤器 `SECCOMP_RET_TRAP`（`ioctl/openat/mmap/munmap/mremap/close/dup/dup3/ppoll/read(仅 kgsl fd)`），**例外：指令地址 == 探针自己一个 `svc #0; ret` 桩的地址时放行**（处理函数里用这个桩真正执行并记录，否则会递归）；SIGSYS 处理函数记录 `(fd→/proc/self/fd 路径, cmd, size, 返回值, 该 ioctl 结构前 64 字节十六进制)` 到 `files/g0/trace.txt`；在这个线程里依次做 EGL pbuffer + GLES 绘制 + `glFinish` + 读回、Vulkan 实例 / 设备 / 队列 / 一次空命令缓冲提交、`AHardwareBuffer_allocate` + EGL 导入；结束后还原 SIGSYS 处理函数。**只记路径和 ioctl 号与字节，不 dump 任何厂商库内容。** | **blob 真实的 ioctl 集合与顺序**（U3/U4）；哪些 ioctl 带 fd；GPU_COMMAND 的 context flags；有没有 > 0x5F 的号；每帧 ioctl 数的第一个估计；这份文件是 G3 规则表的**事实依据**和 G2 对账基准 | P = 追踪成功且 kgsl ioctl 事件 > 0；`INFO` 给出：去重后的 (nr, size) 集合、总事件数、「GL 清屏一次」与「Vulkan 提交一次」各自的 ioctl 数 |
| `mem.ramp` | 最后跑：`GPUMEM_ALLOC_ID` 以 64 MB 步长分配并触摸，**上限 min(512 MB, MemTotal 的 8%)**，每步先 flush 日志；记 `/proc/meminfo` 差值、`/sys/class/kgsl/kgsl/proc/<pid>/` 读数（若可读）、是否被 LMKD 杀（若被杀，日志里最后一行即证据）、`ActivityManager.getMemoryInfo` 的 `lowMemory/threshold` | GPU 内存记账与 LMKD 风险（U13）；规划 G6 的内存预算 | 记录；不影响判决 |

### 14.3 输出

- 屏幕 / 摘要：每项一行 `✓/✗/·`（PASS/FAIL/INFO），**加 `==GPU 直通探路==` 段（≤3000 字，实现里的标题）**，段首一行 `GpuGate=<NO_GO|GFXSTREAM_ONLY|PASSTHROUGH_CANDIDATE|UNKNOWN> [不完整] 范围=G0A [原因=<…>] routeH=<…>`，其后是上表每项的结果与关键数字；设备行用现有 `deviceLine()`，**不含序列号 / IMEI**。
- 文件：设计是 `files/g0/g0-<时间>.txt`（全部原始行）、`trace.txt`（ioctl 追踪，G0B）、`maps.txt`（厂商库实测清单，**只含路径**）、`egl-ext.txt`（扩展全量）；**实现（G0A）里原始行在 `files/logs/gpu-probe-yyyyMMdd-HHmmss.txt`（留 10 份），`files/g0/` 只放 `maps.txt` 和 `egl-ext.txt`**。**不含任何厂商二进制内容、不上传。**
- `GpuGate` 缓存：设计是 `SharedPreferences gpu.gate`（JSON；实现（G0A）是 `SharedPreferences gpu` 里平铺的 `gate / complete / scope / fp / time`，gate 是纯枚举，「没跑完」单独存在 `complete` 里：判决、能力集 {页大小、SVM 窗口、可用 ioctl 集、EGL 关键扩展、刷新率模式、AHB 往返是否成立、ADPF 是否接受子进程线程}、`Build.FINGERPRINT`、时间）；`Build.FINGERPRINT` 变化即失效。

### 14.4 判决规则

- **NO_GO**（任一）：`env.page` ≠ 4096；`kgsl.open` 失败；`kgsl.prop` 的 `DEVICE_INFO` 或 `GPU_MODEL` 失败；`kgsl.ioctls` 里出现 `EACCES/EPERM` 且是 GL/VK 初始化必需的号（GETPROPERTY / DRAWCTXT / ALLOC_ID / GPUOBJ_* / TIMESTAMP_EVENT / GPU_COMMAND）；`lib.inventory` 里核心库（`libEGL_adreno / libGLESv2_adreno / libgsl / vulkan.adreno / QTI mapper`）任一读不到。→ 整条停在 gfxstream；摘要写明失败项和 errno。
- **GFXSTREAM_ONLY**（非 NO_GO，但直通在这台手机上不值得继续）：`kgsl.svm` 的窗口行为与第 7 节假设不符且不能靠改规则恢复；`trace.real` 做不出（无法获得规则表依据）且 `kgsl.ioctls` 又暴露出大量未知 ioctl。
- **UNKNOWN**（实现里加的）：必须的正面证据不齐（`kgsl.open / prop / xperm / mem / ctx / lib.core` 任一没有明确 PASS：超时、被信号杀、`SKIP`、`not_found`），不下结论；`complete=0`。
- **PASSTHROUGH_CANDIDATE**：上面都不是，且 G0A 的各项都明确 PASS。此时再给出子标记：`display=P1|P2|NONE`（`surf.loop` + `ahb.kgsl_import` + `ahb.egl_import(b)` 综合）、`routeH=OK|NO`。

### 14.5 G0 的门槛（过关才进 G1）

判决为 PASSTHROUGH_CANDIDATE，且：`trace.txt` 完整（kgsl ioctl 事件 > 0、含 GL 与 Vulkan 各一次提交）；`kgsl.svm` 实测窗口与 V4 一致（或已记录手机上的实际值）；`lib.inventory` 给出可读文件清单与总字节数；`surf.loop` 在默认刷新率下 300 帧完成。**不要求** `ahb.egl_import(a)`、`heap.matrix`、`adpf.hint`、`mem.ramp` 通过（只记录）。

### 14.6 G0 的工作量与风险

- 工作量 1.5–2.5 周：C 子进程 + JNI 库 + Java 解析 / 判决 / UI / 摘要。**风险**：① 线程级 seccomp 追踪在 ART 进程里可能与 bionic 自己的 SIGSYS 处理函数冲突（探针期间临时替换并还原，处理函数里只用桩，不调 libc）；② `mem.ramp` 可能触发 LMKD 杀 App（上限已保守，且最后跑、每步 flush）；③ 无法在云端验证行为，只能验证编译；第一次手机上跑多半会有 bug，所以 G0 本身预计 3–5 次手机往返。
- 云端能验的：`./gradlew :app:compileDebugJavaWithJavac`（按任务给定的串行命令）、NDK clang 编 `kgslprobe.c` / `gpuprobe_jni.c`、`javac`。

### 14.7 G0A（已实现，只编译过）与 G0B（没做）

**G0A = 14.2 里不需要写 / 提交任何 GPU 命令的那一部分**。代码：`bench/native/kgslprobe.c`（子进程）、`bench/native/gpuprobe_jni.c`（进程内）、`bench/native/kgsl_uapi_min.h`；Java：`GpuProbe` / `GpuProbeNative` / `GpuVerdict`；摘要：`LogDigest.Gpu`。入口：开发者选项 → 测试 → 「GPU 直通 G0 探路」（不开虚拟机；探路期间不能同时开机、导入、跑 M1 / C0 / 测速，互相拒绝）。云端自检：`bash bench/native/check-gpuprobe.sh`（NDK `-Werror` 编两个产物，host 故障注入），`bench/android/tools/GpuVerdictTest.java`、`LogDigestTest.java`。

| 14.2 的 id | G0A | 说明 |
|---|---|---|
| `env.page` | 做 | 页大小、内核、SELinux 域、seccomp；256G / 64T 的 VA 试探 |
| `kgsl.open` / `kgsl.prop` | 做 | 15 个 `GETPROPERTY` 类型，每个一行 `kgsl.prop.<名>`；`DEVICE_INFO` 失败才算 NO_GO，`GPU_MODEL` 读不到只是警告 |
| `kgsl.mem` | 做（**只一次 4 KB 的 `USE_CPU_MAP` 申请**） | `svm_identity` 在 **mmap 之后、munmap 之前**用 `GPUOBJ_INFO` 取 `gpuaddr` 再比（USE_CPU_MAP 对象 mmap 前 `gpuaddr` 恒为 0）；`na` = 取不到，`unsupp` = 内核清掉了 `USE_CPU_MAP`；另有 `in_window`、`hint_honored`、`remap_same_addr` / `remap_any`（预期 EBUSY） |
| `kgsl.ctx` | 做（只 GL，不建 VK） | 建后立刻销毁 |
| `kgsl.ioctls` → `kgsl.xperm` | **部分**（12 个销毁 / 查询类 ioctl，无效参数） | 输出 `covered=12 untested=GPU_COMMAND,GPUOBJ_ALLOC,SYNCSOURCE_CREATE,TIMESTAMP_EVENT,TIMELINE_CREATE,WAITTIMESTAMP`：**提交 / 申请 / 同步对象创建的 SELinux 放行没测**。`WAITTIMESTAMP_CTXTID` 从探针里去掉了（老式路径可能触发内核 `WARN`） |
| `lib.inventory` / `lib.core` | 做 | `lib.core` 只有在 EGL、GLES 和 Vulkan 或 mapper 至少各找到一个且读得开时才 PASS；一个都没找到是 `SKIP reason=not_found`（判决 UNKNOWN）；名字也按 `ro.hardware.egl / vulkan` 的真实后缀找；`PROT_EXEC` 的 mmap 只对核心库 + 前 20 个别的文件做（避免 avc 审计噪音），其余 `exec=na` |
| `lib.props` / `dev.inventory` / `sys.inventory` | 做 | 只记录 |
| `egl.info` / `vk.info`（只建实例）/ `asurf.api` / `ahb.support` / `ahb.alloc` / `ahb.dmabuf` / `ahb.roundtrip` / `ahb.kgsl_import` | 做（进程内，带崩溃守卫） | `ahb.kgsl_import` 在 fork 出的子进程里做一次 `GPUOBJ_IMPORT` + `INFO` + `FREE` |
| `kgsl.svm`（窗口扫描）、`kgsl.fork`、`kgsl.sync`、`kgsl.wait`、`heap.matrix`、`ahb.egl_import`、`surf.loop`、`adpf.hint`、**`trace.real`**、`mem.ramp` | **G0B，没做** | |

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

**手机上第一次跑多半会有 bug**；G0A 没有任何一行在真机上验证过。

---

## 15. 并行轨：不依赖 kgsl 的便宜收益与前置问题

用户的目标是「界面 60 帧」，直通只是手段。下面这几项**不属于直通梯子**，但应并行做，理由有二：直通成功后依然有用；而且 G6 的对比基线是它们之后的 gfxstream。

- **P0（前置）：先读任务 #82「查清画面卡」的数据**（`==画面流畅度==`、`/proc/gfpipe_stats`）。卡在**客户机编码 CPU / pipe 往返 / 宿主解码 + GL / 同步等待（`rcFBPost` 往返、glFinish）**哪一个，决定直通是不是对症药，也决定下面 P3 做不做。没有这个数据就上直通是在赌。
- **P1 GLES 3.2**：内核命令行 `androidboot.opengles.version=196608`（3.0，`VmEngine.java:1061`）→ `196610`；仅当宿主 `渲染器就绪` 日志里 ES ≥ 3.2（G0 的 `egl.info` 也能给出）才允许；开关默认关；钉死的 gfxstream 提交对 3.2 入口的解码是否齐全 [手机]；失败表现为客户机 EGL 初始化崩溃，开机失败计数 ≥ 2 自动关回。
- **P2 ADPF**：`PerformanceHintManager` 两个 session（渲染线程；UML / 借用进程的 vCPU 线程，`/proc/<umlpid>/task` 每秒刷新），`targetWorkDuration = 刷新周期×0.8`；是否能把子进程线程放进 session 由 G0 `adpf.hint` 回答，放不进就只对渲染线程做。是现有 `nice -8`（`VmEngine.java:1124-1144`）的补充。
- **P3 共享内存传输**（仅当 P0 显示传输占帧时间 > 20% 才做）：goldfish_pipe 的 socket 路径改 mmap 环（`ASharedMemory` + `SCM_RIGHTS` 握手，空→非空用 eventfd / futex 唤醒）。**这是该轨唯一要改内核的一项。** 它封顶在 GLES 3.x / gfxstream 能力，不是原生驱动。
- **P4 帧率提示**：`Surface.setFrameRate(面板刷新率, FIXED_SOURCE)`（API 30），客户机 vsync 取面板实际模式；G0 的 `surf.loop` 会先给出 `setFrameRate` 是否在 ColorOS 上生效。

诚实预期：P1–P4 单独不太可能把 gfxstream 推到稳定 60 帧（序列化往返和宿主解码的上限仍在）；价值是「更快拿到更好的基线、给直通提供同一把尺子」。

---

## 16. 风险排序与精确的未知项

### 16.1 风险（1 = 能杀整个方案）

1. **SELinux / ColorOS**：App 域对 kgsl 全部 ioctl、对 `/vendor` 库读取、对 dma-heap 的放行（G0 回答）。
2. **A16 厂商库在客户机里加载**（A14 客户机 bionic / VNDK 下，或 A16 GSI + A14 vendor 的组合）（G1 回答）。
3. **A16 GSI 在 cohost 下能否开机**，VINTF / FCM 与 A14 vendor 是否兼容（G1，与任务 #63 合并）。
4. **设备映射簿记**：冲刷、SVM 不可重做（V1）、`trap.c:494`（V3）；偶发 SIGBUS 难复现，所以 G3 要 100 次回归。
5. **QTI mapper / gralloc 句柄**：route H 重建的 `private_handle_t` 是否被手机 mapper 接受（G5；G0 的 `ahb.roundtrip` 只给下限）。
6. **阻塞 ioctl 占客户 CPU / 每帧 ioctl 开销**导致 60 帧不可达（G2 测每次开销，G4 测每帧次数，G6 事件化）。
7. GPU 复位 / 内存记账波及 App 自己的 UI 或让 LMKD 杀 App（G0 `mem.ramp`、G6）。

### 16.2 未知项（按能否一票否决排序；括号 = 由哪一级回答）

1. **SELinux 对完整 kgsl ioctl 集、`/dev/dma_heap/*`、`/vendor/lib64/**`、`/sys/class/kgsl/**` 的放行**。AOSP `app.te` 说都允许 [侦]，OEM `allowxperm` 是否收窄未知。（G0 `kgsl.open/ioctls/heap/lib`）
2. **手机 Adreno 库在客户机里能否 `dlopen` 并走到 `open kgsl`**。（G1）
3. **A16 GSI 在 cohost 下能否 boot_completed**。（G1）
4. **手机 kgsl UAPI 与 5.10 头的差异**：> 0x5F 的 ioctl、新字段、新强制 flag；blob 真实调用集合与顺序。（G0 `kgsl.ioctls`、`trace.real`）
5. **SVM 窗口在手机 kgsl / ColorOS（`OPLUS_FEATURE_VIRTUAL_RESERVE_MEMORY` 会改 `get_unmapped_area` [侦]）下是否仍为 [64 GB, 256 GB)**；`MAP_FIXED` 对齐规则；重复 mmap 的 `-EBUSY`。（G0 `kgsl.svm`）
6. **宿主页大小是否 4K**。（G0 `env.page`）
7. 设备 VMA 簿记：冲刷切分是否覆盖所有调用点（`flush_tlb_mm/range/page`、ptrace 写打破 COW、回收、迁移、`os_cohost_shoot` 信号路径）；0068 对经典模式零影响。（G2/G3）
8. `um_tlb_sync` / `fault_in_*` 在系统调用里（process context）调用是否安全——仓库里没人这样用过。（G2）
9. 阻塞 ioctl 在 cohost 信号下的返回（EINTR / ERESTARTSYS）；sigio 唤醒 sync_file poll 的延迟。（G0 `kgsl.wait/sync` + G3）
10. QTI mapper `importBuffer` 是否接受 route H 重建的句柄（magic / pid / id 校验）；A16 的 `GB01` flatten 是否仍是 13 个 int 头。（G5；G0 给下限）
11. 宿主 kgsl 能否导入宿主 AHB 的 dma-buf（blob 会做的一步）。（G0 `ahb.kgsl_import`）
12. `ASurfaceControl` 子层在 ColorOS 上的帧间隔、`setBufferWithRelease` 释放时机、`setFrameRate` 对 SurfaceView 是否生效。（G0 `surf.loop`）
13. hostfs 上 `mmap(PROT_EXEC)` 与冷启动加载 100+ MB 库的耗时；tmpfs 备选的内存代价。（G1）
14. `ro.*` 属性经 `vm.prop.*` 追加后能否压过 vendor 原值（`ro.hardware.egl`）。（G1 / G4）
15. Adreno 库启动时读的 sysfs / proc 清单（要在 vinit 伪造的最小子集）。（G0 `sys.inventory` + G4 追踪）
16. 跨 fork 的 kgsl fd / process_priv 语义；zygote 是否带 kgsl fd。（G0 `kgsl.fork` + G4）
17. GPU hang 的爆炸半径（App 自己 UI 卡多久）、LMKD 对 kgsl 内存的记账。（G0 `mem.ramp` + G6）
18. `RLIMIT_NOFILE`（共享一张表，补丁 0052/0060）与 `vm.max_map_count` 的预算：每个客户进程多占 kgsl fd + dma-buf + sync_file + 设备 VMA。（G3 对账、G6 压力）
19. 客户机 bionic 是否给指针打 TBI 标签（UML arm64 的 `PR_SET_TAGGED_ADDR_CTRL` 未查）；规则引擎入口统一 `untagged_addr()`。（G2）
20. 现有「画面卡」的真实瓶颈（任务 #82）。**不在梯子内，但决定直通是否是对症药。**（并行轨 P0）
21. 本文所有 [推] 条目，尤其：bionic linker 的 per-namespace 加载行为、`LD_PRELOAD` 是否进 sphal（已不依赖）、UML 上 arm64 缓存维护、plain 可执行文件能否 `dlopen` 平台 EGL。我没有读 bionic linker 源码，也没有任何一台设备的数据。

---

## 17. 读过的东西

- 三份设计与三份侦察（作者笔记，非仓库文件）；kgsl 5.10 源码副本 `k_kgsl.c`（`_gpu_set_svm_region`、`set_svm_area`、`get_svm_unmapped_area`）、`kgsl_iommu.h`（SVM 常量，从 OnePlusOSS sm8475 树取）、`kgsl510.h`、Mesa Turnip kgsl 后端、AOSP sepolicy 文本、`Loader.cpp` / linkerconfig。
- 仓库（只读核对）：`bench/uml/.work/src/arch/um/kernel/tlb.c`（`flush_tlb_mm` / `um_cohost_flush_user`）、`kernel/trap.c:494`、`os-Linux/cohost.c`（`os_cohost_trap_setup`）；`android/gfx/vmgfx.cpp`、`bench/android/app/src/main/java/com/xycs/vmbench/VmEngine.java`、`bench/android/app/build.gradle.kts`；`android/docs/roadmap.md`、`cohost.md`。
- NDK 30.0.16248370 头文件：`android/surface_control.h`、`hardware_buffer.h`、`performance_hint.h`。
