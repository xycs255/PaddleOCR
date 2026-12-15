# GPU 加速覆盖所有安卓版本：分级方案

状态：**研究结论 + 计划，没有一行实现。** 日期 2026-12-13。**2026-12-15 更新：G0C（v117）已在手机上跑过一次，四项有结果、QTI 句柄一项无结论，数字与结论见 §7.3；正文里被它改动的地方都标了「G0C 更新」。** 本文回答「GPU 直通能不能安卓全版本都可以实现」，并把 [gpu-passthrough.md](gpu-passthrough.md) 里「客户机 ROM ≥ 手机系统」这条约束拆开重估。云端不能开机、没有 Adreno，所以凡是没有手机实测的格子都是推断，逐条标注。

证据标签：**[手机]** 用户手机（OnePlus PJZ110，Android 16，内核 6.6.89，Adreno 830）上实测，来自 G0A / G0B / G2 的结果；**[源码]** 读过源码、头文件，或对真实二进制做过**静态**测量（`readelf` / `nm` / 符号解析，没有运行），后者在文中写「静态」；**[文献]** 公开网页 / 文档（给标题或 URL）；**[推]** 推断（给算式，主观概率也标 [推]）；**[未知]** 没有证据。「[仓库]」= 本仓库文档 / 代码里写的事实，等同 [源码]。

范围与取证限制：只做研究，没有改仓库其它文件、没有编内核、没有开机。`gitlab.freedesktop.org`、`docs.mesa3d.org`、`android.googlesource.com` 在研究环境里打不开，Mesa 只读到两个 GitHub 上的分支（带完整上游历史，用提交与分支点的祖先关系判定上游版本），AOSP 源码读的是 LineageOS 的下游分支。所以「Mesa 上游哪个版本含 A830」这类结论是推出来的，不是发布说明原文。

---

## 0. 结论一页

**直接回答：「所有版本都有 GPU 加速」能做到；「所有版本都接近原生」做不到，也不该承诺。** 能到哪一档取决于版本，且目前**只有 A14 在我们的内核上开过机**，所以下面除 A14 外的格子都是「框架层面可行 + 静态检查通过」，不是「跑过」。

| 档 | 做法 | 相对原机（GPU 路径） | 覆盖的版本 | 状态 |
|---|---|---|---|---|
| **原生档** | kgsl 直通（内核转发已版本无关，G2 35/35 [手机]）+ 客户机里的用户态驱动：**D1 手机原厂库（B0）** 或 **D2 开源 Turnip + ANGLE（T）** | GPU 受限约 0.95–1.0×，UI 帧里 GPU 路径额外约 0.04–0.2 ms [推]（G0C 实测其中 kgsl 转发部分仅约 0.03 ms，离屏下界，§7.3） | A14–A16 首选 D1、D2 次选；A10–A13 首选 D2 | 全部未跑过，二选一即可算数 |
| **良好档** | 改进的 API 转发 R（gfxstream 共享环 + GLES 3.1，可选 Vulkan） | GPU 受限 0.85–0.98×，UI 帧 GPU 路径 0.6–2.5 ms [推] | 所有能开机的版本；**A8.1/A9 只有这一档**（无 Vulkan） | 收益取决于一个没测的数（§7） |
| **现状档** | 现有 gfxstream（GLES 3.0，每帧 5.9 次往返，7.1–7.7 ms） | W3a 1.36×、W3b 1.92× [推，native-parity 模型] | 兜底，也是云端 CI 和安全模式的唯一路径 | 在跑 |

**最重要的几条发现**

1. **「客户机必须 ≥ A16」不是厂商库的硬要求，是设计文档的保守假设。** 手机的 13 个 Adreno 库 `.note.android.ident` 目标 API 全是 35；对 A14 的 system 做符号解析，只缺 libc++ 的 4 个符号（`__libcpp_verbose_abort` 等）[源码·静态]；库自带 gralloc 版本协商（Mapper5→HIDL 4/3/2→gralloc1/0）[源码·静态]。**所以 G1 的第一落点可以是现有 A14 镜像，不必等 #63 的 A16 GSI。** 动态是否通过 [未知]（§1、§7）。**G0C 更新（§7.3(a)）**：手机真闭包是 103 个库（不是 13 个），标准 / Android RELR 在 A14 上都被正确重定位 [源码·静态]；但「只缺 4 个符号」被更细的静态分析修正：按 DT_NEEDED 局部作用域、用 14 个开源 Adreno 库预测，libc++ 缺口是 **16 个**（libc / libm / libdl 缺口 0），所以「几行垫片」不够，要整份替换客户机 libc++ 或另编一个小 `.so`；真数要等把手机日志文件拿到云端跑 `abi-diff.py`。
2. **真正把 D1 绑在手机上的不是安卓版本，是 QTI 私有的 mapper 句柄协议。** 厂商库需要 `IQtiMapper` / `mapperextensions` / `GrallocSnapHelper`（由高通自己的库提供），我们写的 `vmgralloc` 不提供它；手机的 mapper 肯不肯接受宿主重建的句柄，是整条出图线的核心未知，且会**同时**让 D1 在所有版本失败。**D2（Turnip）完全不碰它**，用我们自己的 gralloc。
3. **kgsl 转发版本无关；版本相关的只有两层：缓冲/出图 HAL、GLES 前端。** 缓冲/出图：2 个旧式 C 模块（gralloc0、HWC2）借官方 HIDL 2.x 包装，覆盖 A8.1–A17 的框架层（libui 与 SurfaceFlinger 各版本都保留向下回退）[源码]；A10 的 HIDL 图形包装二进制对 A14 system 链接层 0 个未解析符号 [源码·静态]。GLES 前端：Google 官方 emulator 的 A12/A13/A14 vendor 里**已有预编译 ANGLE**，只依赖 5 个 NDK 库，运行时走系统 Vulkan loader [源码·静态]，所以 D2 的 GLES 不必从零编（把 turnip 评估里最大的一项 3–6 人周砍到约 0.5–1，**但没有人跑过 ANGLE 接 Turnip**）。
4. **直通不是「界面 60 帧」的全部。** 现状 W2a 帧差 8.0 ms（17.0→9.0），GPU 路径（gfxstream 往返 7.08 ms）占上限 7.08/17.0 = 42% [推]，其余在 sched / svc / mm。直通只拿走 GPU 路径那一份。
5. **不能一刀切选路线。** D1、D2、R 各有一个没测的赌（QTI 句柄 / A830 上 Turnip 的成熟度 / R 的往返里宿主执行时间 e），三者互相独立，所以做成「同一内核底座 + 开机探测挑最高档」，不押单一路线。

**怎么做（一句话）**：共享底座（G3 的 kgslpt + dma-heap + 两个 C 模块的出图管线）只写一次；在现有 A14 上同时点亮 D1 和 D2，谁先过 `gpu-hello` 谁当该版本首选；再沿同一个探测器横向铺开 A15/A16（D1）、A13→A10（D2）；R1 先过一道 1–2 天的闸门（量出 e）再决定做不做，A8/A9 只能走它。

---

## 1. 为什么现在的直通路线要求客户机 ≥ 安卓 16（精确机制）

### 1.1 文档里的原因链

- [仓库] `gpu-passthrough.md` §10 与 `roadmap.md`：规则「ROM ≥ 手机系统」；手机是 A16，现有客户机是 android-34 emulator 镜像，**所以现在会被 `GpuGate` 判回退到 gfxstream**；A16 GSI（任务 #63）是 G1 / G4 / G5 的硬前置。
- [手机] G0A 看到手机的 mapper 库叫 `mapper.qti.so`。文档的推断链：这个命名是 AIMapper（IMapper 5，stable-C）形态；AIMapper 随 Android 15 引入 [推，文档自己写没读 libui 源码]；A14 的 libui 加载不了它；所以客户机至少 A15，实际约 A16。
- 这是**推断**，不是 G1 的实测结果。

### 1.2 对这条链的重估（哪一环成立，哪一环被反证）

| 耦合点 | 是否真的随客户机版本变 | 证据 | 标签 |
|---|---|---|---|
| libui 的 mapper 加载 | **不是 blob 的事**，是客户机**系统**的事：而客户机的 gralloc 是我们自己写的（`vmgralloc`）。libui 在 A8.1–A16 全部保留 Gralloc2 回退；A16 的 libui 仍是 Gralloc5→4→3→2 四级回退 | LineageOS `android_frameworks_native` lineage-15.1…23.0 `libs/ui/GraphicBufferMapper.cpp`、`Gralloc2.cpp` | [源码] |
| blob 自己的 gralloc 版本选择 | **不绑 AIMapper**：libCB 与 vulkan.adreno 里有 `Initializing Mapper5 failed! Falling back to Mapper4`、`AIMapper_loadIMapper`、`Failed to init gralloc4 / gralloc3 / gralloc1 or gralloc0` 字符串，并导入 `IMapper@2.0/3.0/4.0::getService`、`hw_get_module` | 对 TheMuppets `proprietary_vendor_oneplus_sm8750-common` lineage-23.0 的 13 个库做 `strings` / `nm -D`（驱动串 0800.63，手机是 0800.72） | [源码·静态] |
| 库的构建目标 API | **A15 平台构建，不是 A16**：13/13 个库 `.note.android.ident` = 35 | `readelf -n` | [源码·静态] |
| libc / LL-NDK 符号 | 最大需求 API 30（`pthread_cond_clockwait`）；A16 的 libc 新符号用量 0；**A10 起天然满足**（A10 缺 1 个，A9 再缺 `android_fdsan_*`×3，A8 再缺 2 个 `*_monotonic_np`） | 对 NDK 30 的 per-API 桩库逐符号查最低 API；bionic `libc.map.txt` | [源码·静态] |
| libc++（**真正的硬边界**） | A14 的 system 上 13 个库只剩 **4 个符号解析不了**，全是 libc++：`__libcpp_verbose_abort`（8 个库引用）与 libllvm-glnext 独有的 `basic_stringbuf::str(const string&)`、`basic_istringstream<char>` 的 vtable / VTT。A15 是否也缺 [推]。**bionic 链接器不能用「放一份私有 libc++ 到 /vendor」遮蔽已加载的系统库**，只能整份替换客户机 system 的 libc++ 或改 DT_NEEDED | `readelf` + 符号解析（A14 `system.img` 用 `debugfs dump` 取库，未挂载未启动）；`platform_bionic` `linker.cpp` 查库顺序 | [源码·静态] |
| 全部 `BIND_NOW` | 缺符号在 `dlopen` 时**立刻暴露**，不静默 | `readelf -d` | [源码·静态] |
| QTI mapper 协议 | **这才是真耦合**：libCB / vulkan.adreno 有 `vendor.qti.hardware.display.mapper@4.0::IQtiMapper::castFrom`、`mapperextensions@1.1`、`gralloc::GrallocSnapHelper`、`qspmhal` 未解析（由 QTI 自己的库提供）。要么在客户机里跑手机自己的 `mapper.qti.so` / `libgralloc.qti.so` / `libqdMetaData.so`（它们不在 LineageOS dump 里，闭包约 104 个库没核），并要它们接受宿主重建的 `private_handle_t`；要么复刻 QTI 的私有协议 | blobs 笔记发现 5；`gpu-passthrough.md` §9 已把它标为「整条出图线的核心未知」 | [源码·静态] + [仓库] |
| sphal / vndk-sp 命名空间可见性 | 是否放行 libbase / libhidlbase / libutils / libgralloctypes / libbinder_ndk 给 `/vendor/lib64` 下的库，**没读到 linkerconfig** | — | [未知] |
| `ro.build.version.sdk` 在 vulkan.adreno 里的分支 | 库会读这个属性，怎么分支没有反汇编 | `strings` | [未知] |
| `DT_RELR` / `PT_TLS` | libmapperutils 用了 RELR（平台自己编的库）；老 bionic 是否认 RELR 不确定（不认则相对重定位被静默漏掉）；`vulkan.adreno` 等有 `PT_TLS` 但没有 TLS 重定位（风险低）。**G0C 更新**：手机真闭包 103 个库里 **62 个标准 `DT_RELR`、31 个 Android 私有 RELR、7 个 `PT_TLS`** [手机]；云端对两个 A14 `linker64` 反汇编 + AOSP bionic 各版本源码核对：**A14（以及 A11–A13）两种 RELR 都认、不会漏重定位；A10 只认 Android 私有版（标准版会被静默忽略）；A9 及以下标准 RELR 不认、ELF TLS 也不行**（详见 §7.3(a)） | `readelf -d/-rW`；手机 `lib.abi`；`llvm-objdump -d` + bionic 源码 | [源码·静态] + [手机]；A14 动态 `dlopen` 仍待 E1 [未知] |
| 32 位库 | 8 Elite 为纯 64 位 SoC（推断）→ 客户机里 armeabi-v7a 的 App 拿不到 blob；T / R 可各自给 32 位 | — | [推] |
| 手机特异性 | 库是**这台手机、这个驱动小版本**的（0800.63→0800.72 已有差异）；OTA 后要重跑闭包检查。**D2 不受此限** | G0A 驱动串；blobs 笔记 | [手机] + [源码] |

### 1.3 结论

「≥ A16」被高估了：A14 在**链接层**差一个 libc++ 垫片；A10 再加一个 libc 符号、`libdmabufheap` 与一套 HIDL mapper。但链接通过不等于能画：**动态结果（命名空间、`sdk` 分支、HIDL/AIDL 服务能否起来、QTI mapper 接不接受句柄）全是 [未知]**，唯一裁决实验是 §7 的 E1（A14 上 `dlopen` 全闭包）与 E0-d（句柄字段改写）。另有一个**需要文档作者确认的歧义**：如果 §10 说的「A14 的 libui 加载不了 AIMapper」指的是客户机 SurfaceFlinger 要 `importBuffer` 手机 mapper 的句柄（即 D1 把手机的 mapper 当客户机的 gralloc），那这一条仍然成立 [未知]。

---

## 2. 路线对比

### 2.1 每条路线「什么跑在哪、什么穿过哪条边界、多频繁」

三层：**宿主 App 进程**（A16 用户态，有手机真驱动，libvmgfx 里已编进 gfxstream 宿主 Vulkan 但开关关着 [源码]）；**UML 客户机内核**（cohost：客户机内核和客户进程与宿主同址同 fd 表，[仓库] `cohost.md`）；**客户机用户态**（版本 X）。

| 路线 | 宿主 App 进程 | 客户机内核 | 客户机用户态（版本 X） | 每帧穿过的边界 |
|---|---|---|---|---|
| **G 现状** | gfxstream 解码器 + 宿主 GL 合成 | goldfish_pipe（socket） | 薄编码器 + emulator 的 gralloc/hwc3 | 每帧 5.9 次往返，每次 1.2 ms [手机，v45/v46，旧 safe 模式 4 核 720×1280] |
| **R1 改良转发** | 同上，解码器从共享环读；宿主线程自旋 | `gf_write/gf_read` 改成 physmem 里的一对环，客户机仍 `write()/read()` 同一节点 | **不改**（A8 起所有版本，含 `qemu_pipe`） | 每帧仍 5.9 次往返，每次 0.10 / 0.19 / 0.42 ms [推]（e+w，e 是占位） |
| **B0 / D1 手机原厂库** | `vmbuf`：AHB 分配、出图（`ASurfaceControl`）、vsync | `kgslpt`（G2 已通过）+ `hostfd` + `vmbuf` 设备 | 手机的 `libGLESv2_adreno` / `vulkan.adreno` / mapper.qti（运行时从 `/vendor` 读）+ 我们的 gralloc0/HWC2 模块 + libc++ 垫片 | 每帧 kgsl 调用：原估计 10–40 次（[推]）；**G0C 更新：[手机] 离屏玩具场景实测 GL p50 2 / p95 4、Vulkan 2（下界，§7.3），低于原估计一个量级**；另加 1 次 PRESENT + 1 次 vsync + 1 次 fence |
| **T / D2 Turnip** | 同上 | 同上（规则集比 D1 小：不用 TIMELINE / SYNCSOURCE / PERFCOUNTER / sysfs 伪造） | 我们编的 `vulkan.freedreno.so`（hwvulkan HAL，A7→A16 接口不变）+ 预编译 ANGLE（GLES）+ 同样两个 C 模块 | 同 D1 |
| **B1 / B2（A16 bionic 进程 / 容器）** | — | — | 在客户机里另起一份 A16 用户态当「GPU 域」 | **被 R 支配，不做**：GL 驱动必须在 app 进程里，进程外就是 API 远程化，且比 R 多一跳客户机内核转发 [源码·静态 + 推] |

每次 kgsl ioctl 的成本：**G2 内核循环测得 `fwd_us=3.9`**（每次总计 4.4 µs，扣去宿主 ioctl p50 0.5 µs）[手机]；G0B 测得客户进程陷入 2.65–2.81 µs [手机]。两者是否相加（≈6.7 µs）未测 [未知]，分析员有分歧：悲观取 6.7 µs，D2 若在自己代码里直接调宿主 ioctl（不陷入）可到 ≈0.5–0.6 µs [推]。每帧 N 次调用的额外成本：

| N | c=3.9 µs | c=6.7 µs | c=0.55 µs（D2 直调，[推]） | 占 8.33 ms（120 Hz）帧 |
|---|---|---|---|---|
| 30（UI 中位上界） | 0.12 ms | 0.20 ms | 0.02 ms | 1.4–2.4% |
| 200（UI p99 / 重 3D） | 0.78 ms | 1.34 ms | 0.11 ms | 9.4% / 16.1% / 1.3% |
| 350（G0B 整个玩具工作负载，**不是每帧**） | 1.37 ms | 2.35 ms | 0.19 ms | 16% / 28% / 2.3% |
| **5（G0C 实测 GL 转发总数 p95）** | **0.020 ms** | **0.034 ms** | **0.003 ms** | **0.2% / 0.4% / 0.03%** |
| **2（G0C 实测 p50，GL 与 Vulkan）** | 0.008 ms | 0.013 ms | 0.001 ms | 0.1% / 0.2% / 0.01% |

上面前三行的 N（30 / 200 / 350）全是 [推]，保留作敏感度参照；G0B 的 350 次是一次 GL + 一次 Vulkan + AHB 采样的整个探针（162 ms，`threads=1`），不是每帧。**G0C 更新：后两行是 [手机] 实测（v117，GL / Vulkan 各 2 组 × 60 帧，稳态同步 55 帧）。** 它是**下界**：场景是离屏渲染，没有 `eglSwapBuffers` / `vkQueuePresent` / BufferQueue 往来，Vulkan 实例与物理设备枚举发生在追踪过滤器安装之前；真实窗口、HWUI、SurfaceFlinger 没测。即便真实 N 比实测大 10–20 倍（50–100 次），按 6.7 µs 也只占 120 Hz 帧的 4–8%（0.34–0.67 ms）。解读与后果见 §7.3。

### 2.2 对比表

| | **D1：B0 手机原厂库** | **D2：T Turnip + ANGLE** | **R1：改进 API 转发** | **G：现状** |
|---|---|---|---|---|
| **GPU 受限 3D（相对原机）** | 0.95–1.0×（同卡同驱动同页表）[推] | **0.5–1.05× blob**，下限是占位：A830 无任何公开对比数字 [未知]；Igalia 自述 Turnip 在较老 A6xx/A7xx 上「clearly behind」[文献，摘要] | 0.85–0.98×（GLES）；GLES 3.2 走 ANGLE-over-gfxstream-VK 约 0.4–0.6× [推，源于单点报告 −40%/25% 的外推，[文献] gfxstream issue #202] | W3a 1.36×，W3b 1.92× [推] |
| **UI 60 Hz** | GPU 路径额外 0.04–0.2 ms | 同 + 驱动 CPU 成本 [未知] | 0.6–2.5 ms（取决于 e，§7） | 7.1–7.7 ms |
| **CPU / 调用受限 3D** | 70–95%（N=200、c=6.7 时 120 Hz 帧占 16%）；**G0C 更新：实测 N=2–5（下界），按 N≤100 重估 ≥ 92% [推]，70% 的下端已无依据，但真实应用的 N 仍未测** | [未知]，D2 直调可更好 | 55–85% | 差 |
| **GLES / Vulkan 能到哪** | 手机驱动全集：GLES 3.2 / Vulkan 1.3.284 [手机] | Vulkan 1.4（Turnip 报 1.4，实际一致性 [未知]）；GLES 经 ANGLE（需 Vulkan 1.1+，最低 API 30 [源码·静态]） | **GLES ≤ 3.1**（宿主翻译层 `TODO: 3.1 is the highest`，GLES 3.2 官方「没人做」[源码, 文献]）；Vulkan 需宿主 `Vulkan=true`，A8/A9 无 | GLES 3.0，无 Vulkan |
| **版本覆盖（理论）** | A14–A16 近；A10–A13 要垫片；A8/A9 ✕ | A10–A16（A11+ 有 ANGLE 现成件）；A8/A9 ✕（无 GLES 前端，SF 走 GLES） | **A8.1–A17 一次做完**（不改客户机库） | 所有 |
| **版本相关的活** | libc++ / libc 垫片、各代 mapper 世代、QTI 句柄 | 各代 gralloc/HWC（共用两个 C 模块）、ANGLE 取法、`_Unwind_*` 垫片（A10） | 仅 vendor 打包按 4 版本一档（Treble 窗口 [文献，摘要]）| — |
| **工作量（人周，乐观 → 保守）** | 增量 9–15 → 13–30（QTI 协议要复刻时 +6–10） | Vulkan-only 6–9 → 11–19；含 GLES 乐观≈8–13（ANGLE 现成）→ 20–35（现成路走不通） | R1+GLES3.1：5–10 → 6–12；含 Vulkan 三档 + 零拷贝 + 直上屏：18–32 → 33–62 | 0 |
| **最大风险** | QTI mapper 拒绝宿主句柄（同时杀所有版本）；动态加载 [未知] | A830 成熟度（需 Mesa ≥ 26.1：UBWC 5/6 `75fad9e2c`、a830 KGSL 条目 `9da2ebf09`）；ANGLE 接 Turnip 未验证 | R1 收益建立在没测的 e 上；宿主 Vulkan 在 Adreno 上没人验过 | — |
| **合规** | 运行时读用户自己手机的 `/vendor`，仅本机、不入库不分发；对厂商库做二进制补丁比原样复制更接近「修改」，优先用「替换开源 libc++」而不改厂商库 | **镜像里无任何专有二进制**（Mesa MIT）；是唯一能推广到别人手机的路线 | gfxstream Apache-2.0、Mesa MIT；emulator 镜像不能随 App 分发，由用户 / App 从 dl.google.com 取 | 同 R |
| **安全（cohost 快速模式）** | 客户机每个进程握有 kgsl 原始访问 | 同，且**更易收紧白名单**（不用 SPARSE / SECURE / TIMELINE / PERFCOUNTER）| **在 cohost 下并不更小**（§6）；只有安全模式才有差别 | 同 R |

**关于被支配 / 不做的**：B1、B2（见上）；Venus / virtio-gpu（要 virtio-gpu 内核驱动与 virglrenderer，源码没读到，比已编进 libvmgfx 的 gfxstream 工作量大 [推]）；R2 / ASG（把 `/dev/goldfish_address_space` 做真，5–8 人周，只对带 ASG 的镜像有用 [推]）；Mesa EGL + Zink 的无 DRM 补丁（被现成 ANGLE 取代 [推]；上游 gallium freedreno 不支持 kgsl，Mesa 的 Android EGL 要 DRM 渲染节点 [源码]）。

---

## 3. 版本矩阵（安卓 8.1 到 17 × 路线）

图例：● 已有记录；○ 技术可行、要做；△ 风险高 / 有已知缺口；✕ 不可行或被支配。**开机栏只有 A14 是 [仓库] 记录，其余全是推断。** 档位：原生 ≈1.0–1.1×；良好 ≈1.1–1.3×；现状 = 现行。

| 客户机 | API | 开机（我们的内核）| R（现状 / R1） | D1：B0 手机库 | D2：T Turnip + ANGLE | **首选 → 档** |
|---|---|---|---|---|---|---|
| **8.1** | 27 | 无记录。`exec init selinux_setup` 只对 A10+ 成立，A8/A9 要在 vinit 里 `setenv INIT_SECOND_STAGE`（0.5–1 pw）[源码]；**要补 ashmem 驱动**（主线 5.18 已删，7.2 内核没有，搬 `ashmem.c`≈1000 行，1–3 pw）[源码, 文献, 推]；VINTF 弹窗 | ○ GLES ≤3.0；无客户机 Vulkan ICD [推]（emulator Vulkan 从 Q 起 [文献]）| ✕ 缺 libbinder_ndk 等整套，≈容器化 [源码·静态] | ✕ SF 走 GLES，ANGLE 不可用，Vulkan 1.0 loader [推] | **R → 良好**（开机成本 3–6 pw，与 GPU 无关）|
| **9** | 28 | 同 8.1（A9 `ashmem-dev.cpp` 无 memfd 路径 [源码]）| ○ GLES ≤3.0(3.1?)；**Vulkan：remote 笔记说无，plumbing 在 API 28 官方 vendor 里实见 `vulkan.ranchu.so`，可用性未验证** [未知] | ✕（再缺 `android_fdsan_*`）| ✕ 同上 | **R → 良好** |
| **10** | 29 | 无记录；`selinux_setup` 可；memfd 靠 vinit 已有的 `sys.use_memfd` 改写 [仓库] | ○ GLES + Vulkan 1.1 | △ 缺 `pthread_cond_clockwait`、libc++、libdmabufheap；HIDL mapper 3.0；**标准 `DT_RELR` 的库要先 `relr-retag`（G0C 更新，§7.3(a)）** [源码·静态 + 推] | △ Vulkan 1.1 loader OK；ANGLE 要 `_Unwind_*` 八个符号垫片（该 ANGLE 取自 API 31–34 vendor）[推] | **D2 → 原生（若过关）**，R 兜底 |
| **11** | 30 | 同 10 | ○ | △ libc++ + libdmabufheap；mapper 4.0 | ○ ANGLE 最低 API 30 正好满足 [源码·静态] | **D2** |
| **12 / 12L** | 31/32 | 同 10；vendor_boot / GKI ramdisk 对 vinit 的影响 [未知] | ○ | ○ 同 11 | ○ emulator 的 API 31 vendor 自带 `libEGL_angle` / `libGLESv2_angle` [源码·静态] | **D2**，D1 次选 |
| **13** | 33 | 同 10 | ○ | ○ | ○ | **D2**，D1 次选 |
| **14** | 34 | **● 已开机到 boot_completed**（emulator A14 r04 + 我们的内核，#80）；GSI 开过机 | ● GLES 3.0 在跑；R1 + Vulkan 1.3 ○ | **○ 最便宜的落点**：vendor 本来就是 A14，13 库链接层只缺 libc++ 4 符号；**不依赖 #63** | ○ 官方文档的 Android 构建示例就用 `platform-sdk-version=34` [源码] | **D1 首选、D2 次选 → 原生**（以 E1/E2 裁决）|
| **15** | 35 | 无记录（#63）| ○ | ○ 与手机 vendor 同代（`.note` API 35）| ○ | **D1 → 原生** |
| **16** | 36 | 无记录（#63）；A16 GSI + A14 vendor 的 VINTF / APEX / SELinux 映射 [未知] | ○ | ○ 基线设计 | ○ ANGLE 要取自 API 34 vendor（API 36 vendor 没有）[推] | **D1 → 原生** |
| **17（API 37.0）** | 37 | 无记录 | ○ [推] | △ VNDK / HIDL 库可能被移出 system [未知] | ○ | D1 / D2；**37.1+ 官方镜像只有 16 KB 页版，与我们 4 KB 页的 cohost 是否冲突 [未知]**，不排期 |
| 任意 GSI / 魔改 ROM | — | 取决于基础 API | 同基础 API | 探测器按 `ro.build.version.sdk` + 符号闭包决定 | 同 | 探测决定 |

**读法的三个注意**：① A9–A12 的 SF 只有 HIDL composer 路径（A13 起才有 AIDL），而现有 A14 vendor 只有 AIDL composer3，所以**老版本要用同版本官方 emulator 镜像整套（system + vendor），不能是「GSI + A14 vendor」**[源码 + 推]。② 官方 emulator 的 vendor 目录里 API 26–29 只有两个设备相关的旧式 C 模块（`gralloc.ranchu.so` = gralloc0、`hwcomposer.ranchu.so` = HWC2），其上是 AOSP 原版 HIDL 2.x 包装；API 30–35 是自定义 HIDL 3.0；API 36 是 AIDL allocator v2 + AIMapper 5 [源码·实物，来自官方 sys-img 的 `vendor.img`]。③ Treble 保证 system N 兼容 vendor N…N-3 [文献，摘要]，覆盖 A8–A16 至少要 3 套 vendor（约 A9 / A12 / A14）。

---

## 4. 推荐的分级方案与启动时的能力探测

### 4.1 原则

1. **一个版本无关的底座，三个可替换的驱动。** 底座 = G2 已通过的 `kgslpt`（35/35 [手机]）+ G3 规则 + dma-heap 垫片 + `vmbuf` + 两个 C 模块（gralloc0、HWC2）。驱动 = D1（手机库）、D2（Turnip + ANGLE）、D3（改进 gfxstream，R1）。
2. **每个版本落在它能到的最高档，写清谁在哪一档。** 探测失败是「降一档」，不是「失败」。
3. **D1 与 D2 的切换成本是一个属性值**（`ro.hardware.egl` / `ro.hardware.vulkan` 与 overlay 内容），不是重写。所以 A830 上 Turnip 到底行不行的风险被限定在「要不要把它当默认」。[推]

### 4.2 探测顺序（在 matrix 的 P0/P1/P2 上扩展）

**P0 App 端（开机前，纯文件读，不开 VM）**
1. 从客户机 system / vendor 镜像读 `ro.build.version.sdk`、`ro.vndk.version`、vendor `target-level`（vinit 已在做类似的事）。
2. **符号闭包检查**：把手机 GPU 库闭包（G0 的 `/proc/self/maps` 清单）对该客户机 system 的 `lib*.so` + 对应 API 的 NDK 桩做符号解析 → 缺符号清单与缺库清单（A14 预期 4 个；**G0C 更新：开源样本预测 16 个，真数待 `abi-diff`**）。不挂载（debugfs / 自解 ext4 / erofs），云端或手机端都可做。**再加两条 ELF 规则（G0C 更新）**：客户机 `sdk < 30` 且闭包里有标准 `DT_RELR` → 要先 `relr-retag`（`sdk 28–29`）或判不可行（`sdk < 28`）；`sdk < 29` 且闭包里有 `PT_TLS` → 不可行。
3. 是否同址快速模式（安全模式一律 R / G）、G0 缓存 PASS、`/dev/kgsl-3d0` 可 open、AHB 可分配。
4. 候选：缺口 ≤ 垫片清单 → D1 候选（`sdk≥34` 稳，`10≤sdk<34` 标「实验」）；`sdk≥29` 且 overlay 里有 Turnip 构建与 ANGLE → D2 候选；`sdk≤28` → 只 R。

**P1 vinit `vmgpu_probe()`（已有设计，gpu-passthrough §11.2，扩展）**
`kgslpt open → GETPROPERTY(GPU_MODEL) → ALLOC_ID + SVM mmap 读写 free` → 对该候选驱动：D1 做 `dlopen(RTLD_NOW)` 全闭包 + `eglInitialize` 走到 `open /dev/kgsl-3d0`；D2 做 `vkCreateDevice`（Turnip）+ ANGLE `eglInitialize` → `vmgralloc` / `vmhwc` 起得来 → `gpu-hello`（GL + Vulkan 离屏，逐字节 readback）。**任一步失败 → 同版本的下一个驱动。**

**P2 看门狗（已有）**：`boot_completed` 超时或 SF / allocator 在 boot 前崩 ≥ 2 次 → 写 `gpu.failed=<原因>`，下次降一档；用户手动重置才再试。

缓存键：`(手机 fingerprint, ROM fingerprint, 手机驱动串, Turnip 构建 id)`。**已知弱点**：`dlopen` 通过但出图崩（假阳性）、命名空间误判（假阴性）；降级链的每一环都要有人在每个版本上走通一次，这笔验证成本是最大交付物，不是附加项 [推]。

### 4.3 降级链（探测从左到右）

| 版本 | 链 |
|---|---|
| A14 / A15 / A16 | D1 → D2 → R1(+VK) → G |
| A10–A13 | D2 → D1（实验，补垫片）→ R1(+VK) → G |
| A8.1 / A9 | R1 → G |
| A17（37.0） | D1 / D2 → R1 → G（不排期） |
| 任何版本 | 用户可强制 `gpuMode = gfxstream | remote | passthrough`；安全模式（seccomp）永远 R / G |

A10–A13 把 D2 放在 D1 前面的理由：D2 全部 NDK 可编、由我们说了算；D1 在老版本上要叠 libc++ / libc / libdmabufheap / sphal 垫片，且受 `sdk` 分支与命名空间这些 [未知] 项牵制 [推]。**这个排序在 E2（Turnip 在宿主里跑通）之前是假设**；E2 失败则 A10–A13 改为 D1 实验 → R1。

---

## 5. 分阶段计划

人周（pw）单人，±40–50%，全 [推]；括号里「乐观 / 保守」是两位分析员的口径之差，下文 §5.7 解释。手机往返预计共 30–50 次（每次 1–2 天，日历 6–20 周），不在 pw 里 [仓库, 推]。

### 5.0 阶段总览

| 阶段 | 内容 | pw | 第一个手机实验 | 复用 G2 的什么 |
|---|---|---|---|---|
| **S0 测量，不写功能** | G0C（一个 APK 版本）+ 云端静态检查。**G0C 更新：v117 已在手机上跑过一次，(a)(b)(c) 有结果，(d) QTI 无结论，需要 v118（G0C-F）补跑（v118 已重做 QTI 探针并加了「QTI 单项测试」按钮，设计见 gpu-passthrough.md §14.10，尚未在手机上跑）；云端 `abi-diff` 等手机日志文件，见 §7.3** | 1.5（已花约 1.2；QTI 补跑 + 日志导出入口约 +0.5–0.8） | G0C（见 §7 E0）→ G0C-F | G0A / G0B 的 `trace.real`、AHB 代码、摘要框架 |
| **S1 共享底座 = 现有 G3** | kgslpt 全规则 + 0068/0069 + 0071 dma-heap | 4.5–6 | `vm.gpu.selftest=only` 带一段「Turnip 形状序列重放」 | **全部**：规则引擎、`kgslpt_props` 白名单（已含 Turnip 用的 8 个 GETPROPERTY 类型）、`mem.identity` / `mem.remap`、hostfd、selftest 骨架与 `check-kgslpt-selftest.sh` 步骤名 |
| **S2 版本无关出图管线** | 宿主 `vmbuf` + 两个 C 模块 + vinit `add_hals` + 官方 HIDL 包装取得 | 增量 5.5–9，其中替换掉原 G5 的 AIDL `vmgralloc`/`vmhwc`（4.5–6），净增约 1–3 | `vmpresent-test`（CPU 色条，不需要 GPU 驱动）；再换成 gralloc0 + HWC2 路径，先在 A14 看 SF 能否出一帧 | `hostfd`、AHB↔dma-buf 往返（G0A/G0B 已证）、goldfish_sync 作 present fence |
| **S3 在 A14 点亮两个驱动** | D1：libc++ 垫片 + overlay + `dlopen` 全闭包（1–2 + 2–3）；D2：云端编 Turnip（1–2）+ ANGLE 三个 `.so` + 两个属性（0.5–1） | 4–6 | **E1（D1）与 E2（D2）**，见 §7 | 同 S1 |
| **S4 横向铺开** | A15、A16（D1）→ A13、A12、A11（D2）→ A10（再加 `_Unwind_*` 垫片） | 每版本 1–3 + 开机增量 0.5–1.5（乐观）/ 3–4（保守） | 同一份 `gpu-hello` + SF 出一帧 + 5 次开机 ≥ 4 次 `boot_completed` | S1–S3 全部 |
| **S5 R1 与 A8/A9** | R1 共享环 + GLES 3.1；A8/A9 开机（second-stage + ashmem） | R1 3.5–6（+GLES3.1 1–3，闸门 E7 先过）；A8/A9 开机 3–6 | E7（往返拆分，1–2 天） | 无（R 是独立路线），但 R1 同时是 D1/D2 都失败时的主路线 |

### 5.1 S0：测量（先做，1.5 pw，可与 S1 并行）

- **G0C（手机，一次往返，约 1 pw 含界面）**：不开虚拟机、不动内核，纯 App 进程内读文件 / 调公共 API。五项见 §7 E0。**状态（2026-12-15）：已跑一次（v117），结果与结论见 §7.3；QTI 一项无结论，要补跑。**
- 云端 0.5 pw：对各版本系统库（A10 / A12 / A13 / A15 / A16；一次一个版本，取完删，磁盘紧）跑符号闭包；读 libui 的 Gralloc2 `UNSUPPORTED` 会不会 `LOG_ALWAYS_FATAL`（A15/A16 用 Gralloc2 回退是否成立，0.5 天）。

### 5.2 S1：共享底座（= 现有 G3，不是新增）

- **必改**：`DRAWCTXT_CREATE` 允许上下文类型 0（TYPE_ANY）。Turnip 的 flags 是 `SAVE_GMEM|NO_GMEM_ALLOC|PREAMBLE`，类型字段 0；现有 `kgslpt_pre_ctx_create` 要求类型 ∈ {GL=1, VK=5}，**会对 Turnip 返回 `-EINVAL`** [源码，补丁 0070 `kgslpt_pre_ctx_create`；Mesa `tu_knl_kgsl.cc:53-58`]。0.3 pw，host gcc 表驱动单测即可。
- **追加**：GPU_COMMAND、TIMESTAMP_EVENT(FENCE)、WAITTIMESTAMP（Turnip 传 `-1` 无限并自处理 `EINTR`，§8 的「0 = 永久」要对照）、GPUOBJ_IMPORT(DMABUF)、sync_file；**0071 dma-heap 垫片升为必需**（Turnip 的可导出 BO 全走 `/dev/dma_heap/system`）[源码]。
- **配额**：现有每 open 256 个对象 / 256 MB / 1 GiB 对 Turnip 不够（每个 `vkAllocateMemory`、子分配堆、描述符池、CS 都是一个 BO）[源码]；原计划先放到 4096 / 1 GiB / 4 GiB，再按 E0-c 的 BO 统计收紧。**G0C 更新：E0-c 已有数（§7.3(c)），S1 起步值改为每 open ≤ 2048 个 / ≤ 256 MB、全局 ≤ 994 MB，外加分配速率限制与启动期放行；这组值来自手机原厂库 + 离屏玩具场景，是起步值不是真实应用的上限，Turnip（E2）与真实应用要重测，所以必须做成可调。** **同时补一个全局字节上限**：现在是每 open 1 GiB × 每客户 tgid 8 个 open × 全局 64 个 open = 理论 64 GiB ≫ 手机内存，kgsl 内存计入 App 的 cgroup，LMKD 会杀整个 App [推，算式]。
- **不做**：sparse（`GPUOBJ_ALLOC(VBO)` / `BIND_RANGES`，Turnip 探测失败只是关特性）、TIMELINE、SYNCSOURCE、PERFCOUNTER（D2 不需要；D1 是否需要由 E0-c 的 trace 决定）[源码]。
- 首个手机实验：`vm.gpu.selftest=only` 带「Turnip 形状序列重放」（GETPROPERTY×8 → ALLOC_ID 探测 → DRAWCTXT_CREATE(0x13, type 0) → 提交空 IB）。预期当前补丁在 DRAWCTXT_CREATE 返回 -EINVAL，修后过。云端等价：host gcc 重放同序列，0.5 天。

### 5.3 S2：版本无关出图管线（设计 A）

- 宿主 `vmbuf`（AHB 分配 / 出图 / fence，id 表，PresentWorker）3–4 pw；内核 `vmbuf` 字符设备 + hostfd 壳 1–2 pw；`libvmbuf` 1.5 pw（这部分与原 G5 重叠）。
- `gralloc.vm.so`（gralloc0：`alloc/free/register/unregister/lock/unlock/perform`，约 1000–1500 行 C）1.5–2 pw；`hwcomposer.vm.so`（HWC2，`validateDisplay` 全部回 CLIENT，约 35 个函数）2–3 pw。句柄约定：`native_handle.data[0]` = dma-buf fd，Mesa `u_gralloc` 的 FALLBACK 后端能直接读，**零改 Mesa** [源码，经 Mesa `u_gralloc_fallback.c`]。
- vinit 增加 `add_hals`（现有 `strip_hals` 只会删）1 pw；官方 HIDL 2.x 包装二进制取得 1–3 pw（用户在 App 里下载官方 sys-img 取 vendor，与 GSI 导入同一套路；SDK 许可对再分发的限制 [未知]）。
- 风险：Gralloc2 没有 `getMetadata`，A15/A16 是否因此 abort [未知]（E5，云端读源码 0.5 天）；老包装二进制放进 A15+ 的 system（VNDK 已退役）能否跑 [未知]，若不行改自写 HIDL，+4–6 pw。
- AIDL allocator v2 + AIMapper 5（1.5–2 pw）与 AIDL composer3（3–4 pw）只作 A15+ 的可选优化，不是前置。

### 5.4 S3：在 A14 点亮两个驱动（整个计划最值钱的单点）

- D1：libc++ 垫片，或**整份替换客户机 system 的 libc++**（开源 LLVM-exception 许可，不改厂商库）。**G0C 更新：开源样本预测缺 16 个而不是 4 个，其中 15 个是 iostream 显式实例化，几行垫片补不了，所以以整份替换（或另编一个只含这些实例化的小 `.so`）为准；整份替换要对 A14 系统库做反向检查（A14 libc++ 有、新 libc++ 没有的 97 个符号有没有人引用，+0.5 pw）；最终以云端 `abi-diff` 对手机真日志的结果为准，§7.3(a)。** overlay 构造器；`dlopen(RTLD_NOW)` 全闭包 → 走到 `open /dev/kgsl-3d0`；`gpu-hello`。
- D2：云端按 `docs/android.rst` 的参数出 `libvulkan_freedreno.so`（`-Dplatforms=android -Dplatform-sdk-version=34 -Dandroid-stub=true -Degl=disabled -Dgallium-drivers= -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl`，**必须用上游 ≥ 26.1 的 tag**，不要用社区 fork）[源码]；三个 ANGLE `.so` 放进客户机 vendor；`ro.hardware.egl=angle`、`ro.hardware.vulkan=freedreno`。
- 判据：A14 上 `gpu-hello` 逐字节正确的驱动，设为该版本首选；都过则 D1 首选、D2 次选。

### 5.5 S4：横向铺开

顺序按「覆盖 / 人周」：A15、A16（与 #63 合并，D1，AIMapper5 可选）→ A13、A12、A11（D2，复用 S2/S3，主要是 vinit 的 VINTF / 属性按版本分支）→ A10（再加 `_Unwind_*` 垫片）。每个版本的验收 = 同一份 `gpu-hello` + SF 出一帧 + 5 次开机 ≥ 4 次 `sys.boot_completed=1`。

### 5.6 S5：R1 与 A8/A9

- **R1 先过闸门 E7**（1–2 天，量往返拆成「客户机唤醒链 / 宿主 socket / 宿主执行 e」）：R1 的 0.59–2.48 ms 建立在 e = 0.10–0.20 ms 这个**占位**上；若 e = 0.3 ms（宿主侧现在整个平均 0.3 ms 已含唤醒链），R1 只能去掉 57–75%（e=0.5 时 40–58%），不是 65–92% [推，算式：对 7.08 ms，1−1.77/7.08=0.75，1−3.07/7.08=0.57]。**阈值建议**：量出的 (e+w)×5.9 ≤ 2.0 ms 才做完整 R1，否则只做「GLES 3.1 开关 + 减往返」[推]。
- A8/A9：先付「开机」成本（vinit second-stage + ashmem 驱动，3–6 pw，与 GPU 无关），GPU 本身由 R1 覆盖。**只在有明确诉求时做。**
- 想拿 kgsl 级只有「Mesa gallium freedreno + kgsl 后端」（lfdevs 742 行 10 个 ioctl，要移植，3–5 pw [推]），**远期不排期**。

### 5.7 总量与概率

| 目标 | 乐观 | 保守 | 算式 |
|---|---|---|---|
| A14 首次出画（D1 或 D2 之一，GL+VK 离屏正确 → 桌面出画）| 11–17 | 18–30 | 乐观：S0 1.5 + S1 4.5–6 + S2 净增 1–3 + S3 4–6；保守：+ QTI 协议复刻 6–10 或 A830 修补 2–6 + 验证 |
| A10–A16 全部原生档（D1 或 D2）| 22–38 | 38–64 | 乐观 22–38 + 开机增量差（6 个版本 ×（3–4 − 0.5–1.5）≈ 12–18）+ 双路线验证差（≈ 4–8）|
| 再加 A8/A9（良好档，GLES）| +7–12 | +7–12 | 开机 3–6 + R1 3.5–6 |
| 对照：现路线图（kgsl-only，只覆盖 A16 一个版本）| 15–22 | | [仓库] §13 |

主观概率（[推]，不是数据；**G0C 更新：v117 之后这些概率没改，理由见 §7.3「对计划与概率的影响」**）：A14 上至少一个驱动到 `gpu-hello` 正确 ≈ **60–75%**（乐观口径 70–75%：两条独立路径、不依赖 GSI；保守口径 ≈ 1−(1−0.45)×(1−0.30) ≈ 61%：D1 45%、D2 30%）。**注意两条路径并不完全独立**（共享 kgslpt G3、`vmbuf`、SF 缓冲路径），所以下限更可信；至少一个到「桌面出画 30 fps」≈ 45–50%；A10–A16 里 ≥ 5 个版本原生档 ≈ **20–35%**（保守口径看 A15/A16 原生档 ≈ 22%）。现路线图 G4 单路径 58–62%。

---

## 6. 安全与合规

### 6.1 客户机拿到什么 GPU 权限

1. **一个客户进程 = 一个借用宿主进程**（cohost：各自一个宿主进程，CLONE_FILES、不带 CLONE_VM）；kgsl 按借用进程的 tgid 建 process_private / GPU 页表，所以**客户进程之间的 GPU 地址空间在正常情况下隔离**，SVM 身份映射因此成立（G2 [手机]）。kgsl 取 tgid 的细节没读 6.6 源码 [未知]，按设计文档与常规行为 [推]。
2. **但所有借用进程与 App、内核进程共用一张宿主 fd 表。** kgsl 的授权按 fd，不按调用者；任何能说出「宿主 fd N」的代码都能以进程 P 的身份操作 P 的 GPU 内存与上下文。
3. **这条隔离对恶意客户机代码不构成安全边界**：cohost.md §9 自己写，客户程序理论上能读写客户内核内存；客户内核里的 `hostfd` 映射不可信，被攻破的客户程序可以伪造 `host_fd`，对 App 进程的任意宿主 fd 发 ioctl / mmap [仓库, 推]。所以「客户 App A 读客户 App B 的 GPU 内存」在对手是恶意客户代码时可行，隔离只对「有 bug 的正常 App」有效。
4. **没有越过 App 沙盒，但新增了「不可信客户 App → 手机内核驱动」这条路。** `untrusted_app` 本来就对 `gpu_device` 有 rw（AOSP `app.te` [源码]），App 里任何代码都能自己 `open /dev/kgsl-3d0`；增量是不经手机包管理 / Play Protect 审查的客户 APK 能到达 kgsl。kgsl 漏洞史不是纸面风险：Project Zero「Attacking the Qualcomm Adreno GPU」（CVE-2019-10567 修补不完整，应用沙盒内经 `/dev/kgsl-3d0` 到内核代码执行）[文献，https://projectzero.google/2020/09/attacking-qualcomm-adreno-gpu.html]；CVE-2021-1905（`kgsl_gpumem_vm_close` UAF，伴生 CVE-2021-1906 在野利用）[文献，https://googleprojectzero.github.io/0days-in-the-wild/0day-RCAs/2021/CVE-2021-1905.html]。命令流（PM4）由客户机用户态任意构造，D1 与 D2 都一样。
5. **R 的攻击面并不「小得多」（修正 remote 笔记）**：cohost 快速模式下，恶意客户代码等于 App 进程内的任意代码，它不必经 gfxstream 解码器，直接 `open` kgsl 即可。R 的攻击面优势**只存在于安全模式（seccomp stub，进程隔离）**，而 D1/D2 只能在 cohost 下做。所以安全上 R ≈ D1 ≈ D2 + 「在 cohost 下」，真正的差别是「是否允许安全模式」——一个产品选择，不是路线选择。
6. **D2 的真实安全优势**：不用 SPARSE / SECURE / TIMELINE / PERFCOUNTER / sysfs 伪造，规则白名单可以比 D1 小一圈；`GPUOBJ_IMPORT` 只用 DMABUF 类型 [源码]。
7. **D2 的一个取舍**：D2 在自己代码里把 `ioctl()` 换成直接调宿主 syscall（不经 SIGSYS 陷入）能把单次成本从 ≈6.7 µs 降到 ≈0.5–0.6 µs（宿主 p50 0.5 µs [手机]），但会**绕开客户内核里的白名单**；cohost 本来就没有「客户用户态 ↔ 客户内核」的内存隔离，所以这是取舍不是新破口，必须写成明文并默认走白名单路径 [推]。**G0C 更新：每帧实测只有 2–5 次转发（§7.3(c)），直调最多省 0.03 ms，换不来值得放弃白名单的收益，这一条取舍从「可选优化」降为「不做」，除非 G4 在客户机里量出的真实 N 远大于此。** 该做法是否可行（客户进程里的 kgsl fd 是客户 fd 还是宿主 fd）[未知]。
8. **DoS**：GPU hang → kgsl 复位，App 自己 UI 卡，对其它 App 的影响 [未知]；耗尽 GPU 内存会让 LMKD 杀整个 App（见 §5.2 的全局字节上限）；客户进程被 SIGKILL 时 release 路径在 cohost 下是否总被调用 [未知]。
9. **默认关、每台虚拟机单独开关，打开时明示**「虚拟机内的应用将直接访问手机 GPU，仅对可信的系统和应用开启」；安装不可信 App 的虚拟机不应开 [仓库]。

### 6.2 不分发专有库，各路线的合规姿态（仓库文档的约定，不是法律意见）

| 路线 | 做法 |
|---|---|
| D1 | 只在用户自己手机上运行时从 `/vendor` 读到 App 私有目录 `shareDir()/gpu-vendor/`，不进 git / APK / 备份 / 上传，随虚拟机删除；日志只记文件名与哈希前缀 [仓库]。**优先「替换开源 libc++」而不改厂商库二进制**（改 DT_NEEDED / versym 产生衍生文件，更接近「修改」）。OTA 后重算闭包。 |
| D2 | 镜像里**没有任何专有二进制**：Turnip 与 `freedreno_devices.py` 为 MIT；`msm_kgsl.h` 为 `GPL-2.0 WITH Linux-syscall-note`（用户态 UAPI 头，syscall-note 例外）[源码]。**注意：预编译 ANGLE `.so` 取自 Google 官方 emulator 镜像，受 SDK 许可约束，不能随 App 分发，必须由用户 / App 自己从 `dl.google.com` 下载提取**（与 GSI 导入同套路）；若要随 App 分发，要自己从 ANGLE 源码（BSD）编，代价另估 [推]。 |
| R / G | gfxstream（Apache-2.0）与 Mesa（MIT）源码可重发；官方 emulator 镜像同上 [推]。 |
| 官方 HIDL 2.x 包装二进制（S2） | 取自官方 sys-img 的 vendor.img，同上，由用户下载；自编需 AOSP 构建环境 [推]。 |

以上均未核 Qualcomm / OEM / Google SDK 条款与专利，**不是法律意见** [未知]。

---

## 7. 未决问题与最便宜的决定性实验

### 7.1 分析员之间的分歧与本文的裁决

| 分歧 | 各方 | 裁决 |
|---|---|---|
| 「≥A16」是否成立 | 设计文档 §10：成立（推断）；blobs / matrix：不成立（静态）；skeptic：静态 ≠ 动态，且 QTI mapper 句柄才是真耦合 | **链接层不成立；动态层 [未知]**。裁决实验 E1 + E0-d。在此之前把 A14 当 D1 的试验落点，**不要**把「≥A16」当成已证伪也不当成已证实 |
| T 的 GLES 前端 | turnip：无现成路径，3–6 pw 的 ANGLE 构建或 3–5 pw 的 Zink 补丁；optimist：A12–A14 的 emulator vendor 里 ANGLE 现成；skeptic：A8–A11 无，A12+ 赌 50% | ANGLE 预编译件存在、NEEDED 只有 liblog / libm / libnativewindow / libc / libdl、字符串含 `libvulkan.so` 与 `OpenGL ES 3.2 Required` [源码·静态]；**但没人跑过 ANGLE → Turnip**，且 emulator 里它是配 `vulkan.ranchu` 测的。A8–A10 无此件（API 30 的 `_Unwind_*` 八个符号）。裁决实验 E3、E2 |
| A10–A13 首选 D2 还是 D1 或 R | matrix：B0 ≻ R1（A12–A13）、R1 首选（A10–A11）；optimist：D2；skeptic：R，D1/D2 可选 | 采 optimist 的顺序作**假设**，**降级链保证 R1 随时接住**；E2 的结果会改写这一格 |
| R1 的收益 | remote / matrix：去掉 65–92%；skeptic：取决于 e，可能只去 40–75%，且 7.08 ms 来自旧 safe 模式，可能不在关键路径 | **R1 先过闸门 E7**，不要排在 kgsl 底座前面；但 A8/A9 只有它，且它是 D1/D2 都失败时的主路线，不能删 |
| 每次 kgsl 调用成本 | matrix / blobs：3.9 µs；skeptic：客户进程陷入 2.8 + 转发 3.9 ≈ 6.7 µs（加性假设）；optimist：D2 可直调降到 0.5–0.6 µs | 表里三个数并列（§2.1）。是否可加 [未知]，E8 裁决 |
| R 的攻击面 | remote：比 kgsl 直通小得多；skeptic：cohost 下不成立 | 采 skeptic（§6.1-5）：差别只在安全模式 |
| A9 有没有客户机 Vulkan ICD | remote：没有；plumbing：API 28 官方 vendor 里有 `vulkan.ranchu.so` | **[未知]**，文件存在 ≠ 能用。不影响决策（A8/A9 的 GPU 档仍是 R，GLES），E9 的审计顺带看 |
| 总体概率 | optimist：A14 上至少一个驱动过 70–75%；skeptic 逐格看整张矩阵最高 ≈0.4–0.5 | §5.7 取 60–75% 区间；**两家一致认为只有 A14 有开机记录，其余是推断** |
| plumbing 工作量 | optimist 净增 1–3 pw；skeptic：加逐版本验证 8–16 pw 与 A8/A9 开机 | 两边都留在 §5.7 表里，不取中 |

### 7.2 决定性实验（按「能杀死最多假设」排序）

| # | 在哪 | 做什么（精确） | 回答 | 成本 |
|---|---|---|---|---|
| **E0 G0C** | **手机，一个 APK 版本**，不开 VM、不动内核 | **(a)** `lib.abi`：对 G0 读到的整个 vendor 库闭包，每库输出 `api_note`、最大 LL-NDK API、RELR、PT_TLS、p_align、未解析符号数与前 5 个；**(b)** `vkEnumerateDeviceExtensionProperties` 完整清单，确认 `VK_ANDROID_external_memory_android_hardware_buffer`、`VK_EXT_external_memory_dma_buf`、`VK_KHR_external_memory_fd`、`VK_EXT_queue_family_foreign`、`VK_EXT_image_drm_format_modifier`、`VK_EXT_external_memory_host`、`VK_KHR_timeline_semaphore`、`VK_KHR_external_semaphore_fd` 等；**(c)** GL / Vulkan 各 60 帧 `trace.real`，得**每帧 kgsl 调用数**与 BO 数量 / 大小分布（把 §2.1 的 N 换成数，决定 S1 配额）；**(d)** QTI mapper 句柄字段改写：宿主分配 `GPU_FRAMEBUFFER|COMPOSER_OVERLAY`（无 CPU 位）的 AHB，`AHardwareBuffer_sendHandleToUnixSocket` 取序列化字节，在另一个进程里把像 pid / magic / id 的整数逐个改一次再 `recvHandleFromUnixSocket`，看导入是否失败 | (a) 手机真闭包要多少垫片（把 13 库样本升级成真数据）；(b) R 的 Vulkan 档与 Turnip 的 AHB 导出是否可行；(c) N、配额、D1 是否需要 PERFCOUNTER；(d) **B-1 的最大风险**：句柄有进程校验 ⇒ D1 需补丁；改了仍成功 ⇒ 解除 | 约 1 pw（含界面）；(d) 0.5 天，复用 G0B 的 AHB 与 `sendHandleToUnixSocket` 代码 |
| **E1** | A14 现有镜像（手机，需 overlay 构造器最小实现） | 无垫片 `dlopen(RTLD_NOW)` 手机库闭包，预期恰好因 libc++ 4 符号失败；加垫片 / 换 libc++ 后通过并走到 `open /dev/kgsl-3d0` | 「≥A16」是否取消；D1 的 A14 落点；**把 G1 的第一落点从 #63 解耦** | 2–4 天 |
| **E2** | 手机 + 云端出 `.so` | 宿主 App 进程里 `dlopen(libvulkan_freedreno.so)`，经 `vk_icdGetInstanceProcAddr` 建 `VkDevice`；清屏 + compute + 导入一块 1440×3168 AHB 渲染；输出 `UBWC_MODE`、ioctl 清单（`trace.real`）、每帧 kgsl 调用数、与 blob 同基准的小微基准（填充率、compute、冷编译）；记录 GPU hang 次数与 BO 数 / 总字节；对比 `TU_DEBUG=sysmem`；**不开虚拟机** | A830 上 Turnip 是否能 `vkCreateDevice`（UBWC5/6 + a830 条目在选定 Mesa 版本里）；性能区间的下限（目前 0.5 是占位）| 3–5 天；**前置：上游 Mesa ≥ 26.1 的源码可达**（研究环境里官方站被拦，只读到 fork） |
| **E3** | 手机，现有 gfxstream，`Vulkan=true` | A14 客户机设 `ro.hardware.egl=angle`、`ro.hardware.vulkan=ranchu`，起 SF，看 ANGLE 能否出画 | ANGLE 装载 / loader 接线与属性路径；**混杂因素**：失败也可能是宿主 gfxstream Vulkan 在 Adreno 上起不来（R-4，约 50%），与 ANGLE 无关；与 E0-b 一起读 | 1–2 天 |
| **E4** | 云端 host gcc | 重放 Turnip 形状序列（`GETPROPERTY`×8 → `GPUMEM_ALLOC_ID` 探测 `IOCOHERENT|WB` → `DRAWCTXT_CREATE(0x13)` …）；写一个「64 open × 1 GiB」必须通过的全局配额断言（现在会失败） | `-EINVAL`（预期）、配额是否够 | 0.5 天 |
| **E5** | 云端读源码（LineageOS 分支可达） | 读 libui `Gralloc2.cpp` 的 `UNSUPPORTED` 在 A15/A16 的 `GraphicBuffer` / `libs/gui` / CompositionEngine 的 `getMetadata` 调用点是否 `LOG_ALWAYS_FATAL` | S2「一套 2.x 模块覆盖全部」是否成立 | 0.5 天 |
| **E6** | 手机 / 开机一次 | A14 上用 API 28/29 vendor 的 `allocator@2.0 / mapper@2.0 / composer@2.1` 包装 + 我们的 gralloc0 / HWC2 转发壳，让 SF 出一帧（先把 `allocator@3.0-service.ranchu` 摘掉让 libui 回落 Gralloc2）| HIDL 2.x 包装的**运行时**语义（链接层 0 未解析已 [源码·静态]）| 2–3 天 |
| **E7** | 手机，用现有 `/proc/gfpipe_stats` | 把一次 GL 往返拆成「客户机唤醒链 / 宿主 socket / 宿主执行 e」三段；顺带取一次「跳过 GPU 路径只测 SF/HWUI CPU 部分」的对照 | R1 值不值得做；GPU 路径占卡顿的真实比例（上限 42%）| 1–2 天 |
| **E8** | 手机，在 G2 selftest 里加客户用户态循环 | **(i)** 客户进程发 `GETPROPERTY` 1000 次（不是内核循环）：≤4.5 µs ⇒ 6.7 µs 的加性假设不成立；≥6 µs ⇒ 成立；**(ii)** vCPU 令牌饿死：K = vCPU 数个客户线程各在从未信号的 timeline 上做 20 ms 等待，计时线程每 1 ms 唤醒记延迟 p99，K=1…vCPU 各跑一次，K=vCPU 时 p99 > 10 ms ⇒ 阻塞型等待会让整机卡，事件化（G6）要提前到 G4 | 修正全部 N×c 表；阻塞等待是否占住客户机 vCPU（D1/D2 特有，R 没有）。**G0C 更新：(i) 降为可选**（N=2–5 时 3.9 与 6.7 µs 差 0.014 ms，不改任何决定）；**(ii) 保留**（与 N 无关，一次阻塞等待就占一个 vCPU）| 各约 1 天 |
| **E9** | 云端静态 | 对 API 26/27/28 的 emulator `system.img`（debugfs 取 `init`、`ueventd.rc`、`init.rc`）grep `/dev/ashmem`、`/dev/ion`、`INIT_SECOND_STAGE`、`selinux`，对照 `android.config`；顺带看 API 28 的 `vulkan.ranchu.so` 是否是 gfxstream 编码器 | A8/A9 开机还缺什么内核特性；A9 的 Vulkan 矛盾 | 0.5 天 |
| **E10（G0C 更新，新增）** | 手机（可并入 v118 的同一次运行） | GL / Vulkan 各连续渲染 ≥ 10 分钟，每 5 秒记「同时存活的显存对象数 / 字节」「累计分配 / 释放」；场景销毁后等 30 秒再记一次残留；再做一次「渲染中杀掉子进程」看 kgsl 内存是否随 fd 一起回收 | v117 看到 GL 120 帧里分配 109 个、只释放 3 个、稳态每帧还新分配约 1 个，Vulkan 场景销毁后残留 60 个：是驱动缓存（有上限）还是泄漏（无上限）；§7.3(c) 的速率上限、全局配额取多少；cohost 下 release 路径是否总被调用（§6.1-8）| 0.5–1 天 |

**E0（G0C）状态（v117，已实现，**2026-12-15 已在手机上跑过一次：(a)(b)(c) 有结果，(d) QTI 无结论，见 §7.3**）**：五项都在 App 内完成，入口是「开发者选项 / 实验室」里的「G0C：GPU 直通测量」，一次运行、不重跑 G0A / G0B。与本表的出入：(c) 是 GL / Vulkan 各 **2 组 × 60 帧**（共 120 帧），N 是「每帧 kgsl 调用数」的下界（帧外调用与未追踪的 vkCreateInstance / 枚举不计入）；(d) 的试验计划是 77 个试验（对照 / 魔数 / 自身 pid / id / 几何 / 其它字段 / 头），**只有 pid / id / gpid / gid / gpi 五类进裁决**，hid 与小值 / 其它只作旁证；(d) 在独立进程 `:gpuqti` 里做，每 20 次或任何一次失败就换新进程，结束后做一次平台分配器健康检查。裁决（ACCEPTS / REJECTS / INCONCLUSIVE）与行契约见 gpu-passthrough.md §14.9。v117 真机结果已落在 §7.3；(d) 的改写试验一个都没跑成，要 v118（G0C-F）补跑，在那之前 D1 的 B-1 风险仍是 [未知]。**v118 更新**：QTI 探针已重做（梯子逐级观测 + Q 缓冲正向对照 + import 级判决带强度标签；设计见 gpu-passthrough.md §14.10），并有「QTI 单项测试」按钮（约 30–60 秒，同一份代码）；use 级 `NOUSE` 的根因仍未确定，只是现在即使 use 级一直不通也能得到带强度标签的 import 级结论（import 拒绝 = 结论性，import 接受 = 弱）。**没有在手机上跑过。**

### 7.3 G0C 真机结果（v117，2026-12-15）

来源：用户从手机贴回的 G0C 摘要 [手机]；完整日志 `gpu-g0c-20261215-014821.txt` 仍在手机上，云端只有摘要，所以**哈希摘录（B 层）和每个库的明细云端还看不到**（怎么取回见下面「云端下一步」）。运行环境：App v117，Android 16（API 36），OnePlus PJZ110，Adreno 830，内核 6.6.89，未 root。判决 `INCOMPLETE`：(a)(b)(c) 有结果，(d) QTI 句柄 `INCONCLUSIVE`。静态分析部分（标 [源码·静态]）是云端对 A14 镜像与开源样本做的，不是手机数据，也没有开机。

#### 数字（摘要原样，括号里是读法）

| 项 | 结果 | 标签 |
|---|---|---|
| GL 每帧 kgsl 调用（稳态、同步、55 帧） | p50 2 / p95 4 / max 4；含 mmap / dma-buf / fence 的转发总数 p50 2 / p95 5 / max 5；流水线（不等 GPU）kgsl p50 2 / p95 4，转发 p50 2 | [手机]，下界 |
| Vulkan 每帧 kgsl 调用（同上） | p50 2 / p95 2 / max 2；转发总数 2 / 2 / 2；流水线 2 / 2 | [手机]，下界 |
| 每帧是哪几种 | `TIMESTAMP_EVENT` 1 次 + `GPU_COMMAND` 1 次；`GPUOBJ_ALLOC` 0 次（GL、Vulkan 相同） | [手机] |
| 首帧 / setup 阶段 | GL 首帧 42、setup 114；Vulkan 首帧 29、setup 79（不进帧预算，进启动期配额） | [手机]，下界（Vulkan 实例与设备枚举在追踪过滤器之前，不在内） |
| 转发开销读数 | 6.7 µs / 次：GL p95 一帧多 0.03 ms（120 Hz 帧的 0.4%）；3.9 µs：0.02 ms；直调 0.55 µs：0.00 ms；每帧 ≤ 100 次最坏约 0.7 ms | [手机] 的 N × [手机] 的 c（c 是否可加仍 [未知]，§2.1） |
| 显存对象（BO）：GL | 新分配 109、导入 3、释放 3；同时存活最多 109 个 / 49.3 MB；稳态每帧新分配 p95 = 1 | [手机] |
| 显存对象（BO）：Vulkan | 新分配 70、导入 3、释放 13；同时存活最多 70 个 / 55.2 MB；稳态每帧新分配 p95 = 0；**场景销毁后还有 60 个没释放**（驱动缓存还是泄漏，[未知]） | [手机] |
| 配额建议（程序按公式算的，不是门槛） | 每 open ≤ 2048 个 / ≤ 256 MB，全局 ≤ 994 MB（现有 256 个 / 256 MB / 1 GiB） | [推]，公式见 (c) |
| Vulkan 实例 / 设备 | 实例 1.4.0；设备 Adreno 830，API 1.3.284；设备扩展 165 个 | [手机] |
| E0-b 清单 | 8 项里有 5 项；**缺 `VK_EXT_external_memory_dma_buf`、`VK_EXT_image_drm_format_modifier`、`VK_EXT_external_memory_host`**；另缺 `VK_EXT_physical_device_drm` | [手机] |
| Vulkan 特性 | timeline 信号量 = 1，sync2 = 1，dynamic_rendering = 1 | [手机] |
| 图像外部内存 | dma_buf = -，**ahb = EId**（E 可导出、I 可导入、d 仅专用分配），host_ptr = -；DRM modifier 0 个 | [手机] |
| 库 ABI 闭包 | 103 个库，读懂 94 个（9 个解析失败）；要求的最高系统接口 API ≥ 30（`_Unwind_DeleteException`，只是下界）；**标准 `DT_RELR` 62 个、Android 私有 RELR 31 个**；`PT_TLS` 7 个；手机自己系统库里解不出的符号 61 个；去重后系统导入 1228 个 | [手机] |
| QTI 句柄 | `INCONCLUSIVE`：对照（原样句柄、另一进程 `:gpuqti`）导入后 EGL 读写不通 = `NOUSE`，跨进程 = 1；`stage.qti` 失败 `prime_fail`；`ctrl_no_gpu_use` | [手机] |

**没测**：真实窗口 Surface 的 dequeue / queue、HWUI 真实帧、SurfaceFlinger / HWC、多进程并发、功耗 / 降频。N 是「界面样子」的代理数字，只定数量级。日志里的四条记录原样转述：Vulkan 场景销毁后 60 个对象没释放；N 是下界（离屏，无 swapchain / BufferQueue，枚举在过滤器之前）；61 个符号解不出是近似值（只按 `DT_NEEDED` 找提供者，宿主进程自己提供的没建模）；LL-NDK 最大 API 只是下界（只统计 NDK 公开符号，另有 3181 个提供者符号不在表里，按 21 记）。

#### (a) 库 ABI：对 D1 在 A14 上的意思

1. **RELR 不是 A14 的问题。** 标准 `DT_RELR`（62 个库）与 Android 私有 RELR（31 个库）在 A14 上都会被正确重定位 [源码·静态]：证据三层互相独立——反汇编两个不同的 A14 `linker64`（emulator 与 GSI 构建），`prelink_image` 里 `DT_RELR(36)` 与 `DT_ANDROID_RELR(0x6fffe000)` 走同一个处理块；A14 自己的 `libm` / `libc++` / `linker64` 就用标准 RELR，否则 A14 根本开不了机（C3 已 boot_completed）；AOSP bionic 的 `android-11.0.0_r1` 及以后源码里 `case DT_RELR: case DT_ANDROID_RELR:`，`android-9.0.0_r1` / `10.0.0_r1` 只认私有版。所以「旧客户机 bionic 静默漏重定位」只对 API < 30 的标准 RELR、API < 28 的任何 RELR 成立：**A11 及以上不需要任何处理；A10 要先把 3 个 `d_tag` 改成私有常量（编码相同，`abi-diff.py relr-retag`，在 A14 的 `libm` / `libc++` 上验证过只差 12 字节、展开出的重定位逐项一致）；A9 及以下不可行**（ELF TLS 的 `dlopen` 支持从 API 29 起，TLSDESC 在更老的 bionic 上被静默忽略）。**E1 仍要在 A14 上真 `dlopen` 一次**，因为这是静态结论；预期通过。一个小盲区：A14 的 linker 先应用 packed 重定位再应用 RELR（A15 起反过来），packed 段里有 `R_*_IRELATIVE` 才会踩；探针没数 `IRELATIVE`，开源样本里是 0。
2. **`PT_TLS` 7 个**：A14 的 linker 有 TLSDESC 处理与动态 TLS 解析器 [源码·静态]，开源样本里的 4 个 `PT_TLS` 库都只有 `R_AARCH64_TLSDESC`、没有 IE / TPREL。手机的 7 个里有 3 个云端没见过，探针没统计 TLS 重定位种类（遇到 IE 会报 `IE access model` 错误）。→ 下一版探针要加这两个计数（见「修订后的下一步顺序」第 1 条）。
3. **闭包比以前以为的大，也比样本大**：103 个库，不是 13 个（§1.2 写过「约 104 个没核」，这次对上了）。多出来的主要是 QTI 自己的 HAL / mapper / display 库。**这意味着 D1 要带进客户机的不只是 Adreno 的 13 个库**，还有 `mapper.qti`、`libgralloc.qti` 之类，并且它们在客户机里要能被找到。61 个「手机自己系统库里解不出」的符号正是这一类（提供者是 QTI 的库，或宿主进程自己提供），不属于对 A14 的差集；9 个解析失败的库（103 − 94）的导入不在 1228 里，所以缺口数是下界；失败原因在日志的 `bad=` 里，云端还没看到，推测是 `untrusted_app` 读不了某些 `/vendor`、`/odm` 路径 [推]。
4. **libc / libm / libdl 预测缺口 0，libc++ 预测 16 个，不是 4 个** [源码·静态，预测]：这不是手机数据，是用 14 个开源 Adreno 库（LineageOS 打包的驱动 0800.63；手机是 0800.72，闭包大 7 倍）、用真 `gpuabi` 发射器造出和手机同格式的摘要、再对两个 A14 构建做差集得到的。316 个去重系统导入里 A14 缺 16 个，全在 libc++：1 个是 `__libcpp_verbose_abort`（`blobs.md` 已知），另外 15 个是 iostream 的显式实例化（`basic_stringbuf` / `*stringstream` / `basic_ifstream` / `basic_filebuf` 的 vtable、VTT、`open`、`close`、构造 / 析构）。旧结论「只剩 4 个」是把全部 A14 系统库的导出取并集，而这些弱符号在几十个系统库里各自重复导出，被算成了「有」；按 `DT_NEEDED` 局部作用域做（`libgpudataproducer`、`libllvm-glnext`、`libllvm-qcom` 各自缺 5–7 个）它们是真缺口，进程里别的库碰巧先加载才补得上，不能指望。`vers=` 里的版本节点（`LIBC` / `LIBC_N` / `LIBC_P` / `LIBC_Q` / `LIBC_R` / `LIBC_OMR1`）在 A14 的 libc / libdl 里都有；`ll_max ≥ 30` 与 A14 的 libc 一致。**后果**：D1 的 libc++ 补法要从「几行垫片」升级为 (1) 把客户机的 `libc++.so` 整份换成手机 `/system/lib64/libc++.so` 的拷贝（运行时在手机上复制，不分发；风险：A14 libc++ 有而新版没有的 97 个符号，要反向检查 A14 的 libutils / libbinder 等有没有引用），或 (2) 用 AOSP libcxx 另编一个只含这些实例化的小 `.so`。手机闭包里另外多出来的 QTI C++ 库会同类地再添一些，总数预计在几十个以内、全是同一类（libc++ 显式实例化 / 加固 / 新增的 `__libcpp_*`） [推]。**真数要等日志文件**。
5. **这条预测会错在哪**：样本与手机不是同一批库；「假手机 libc」用 NDK 30 的公开桩 ∪ A14 libc 近似，若手机的 libc 导出 A14 没有的私有符号且被某个 HAL 库用，真日志里会多出来；B 层只含 libc / libc++ / libm / libdl 四类提供者的哈希，`libutils` / `libcutils` / `libbase` / `libhidlbase` / `libbinder_ndk` 等「其它」类只有计数没有哈希，闭包里最可能出别的问题的恰恰是这一类，现在没法比，建议下一版探针也发它们的哈希。

#### (b) Vulkan 能力：宿主缺三个扩展，后果

先说不变的：**D1 / D2 不经过宿主 Vulkan**——客户机里的驱动（手机原厂库或 Turnip）直接对 `/dev/kgsl-3d0` 转发的 ioctl 干活，宿主侧要的只是「宿主 kgsl 能导入宿主 AHB 的 dma-buf」，这在 G0A / G0B 已证（gpu-passthrough.md §14.7）；出图走 `ASurfaceControl` + AHB。所以这三个缺失不挡 D1 / D2 的 kgsl 路径。timeline 信号量、sync2、dynamic_rendering 都有，宿主驱动是 Vulkan 1.3.284，不是「太老」。

- **AHB = EId 是唯一的跨 API 缓冲通道**：宿主 Vulkan 能导入、导出 AHB，但**只能专用分配**（每个导入 / 导出的缓冲一块独立分配，不能子分配）；没有 `dma_buf` 外部内存扩展（不能直接导入裸 dma-buf fd）、没有 DRM modifier（Vulkan 一侧没法显式选 UBWC / 平铺布局，布局协商完全在驱动内部）、没有 `external_memory_host`（不能把一块宿主指针导入成 `VkDeviceMemory`）。这与设计 A 的选择一致（`vmbuf` 本来就以 AHB 为中心，§5.3），**没有推翻设计，但把「别的通道」都关上了**。
- **对路线 R 的 Vulkan（gfxstream 宿主 Vulkan）**：[推，凭 §8 里读过的 `host/vulkan/external_memory.cpp` 的结构，这次没有重读源码] gfxstream 把客户机内存零拷贝映射成宿主 `VkDeviceMemory` 靠的正是 `external_memory_host`（blob / address-space 路径），缺它就只剩拷贝或自己 `mmap` 的路径；颜色缓冲在 GL 与 Vulkan 之间共享在 Android 宿主上走 AHB（EId 够用，但专用分配意味着 BO 更多）。所以 R 的 Vulkan 档可以起来，但**预期没有零拷贝的客户机内存导入**，R2 / ASG 路线（§2.2 里已列为「只对带 ASG 的镜像有用」）在这台手机上又少一个理由。R-4（宿主 gfxstream Vulkan 在 Adreno 上起不起得来，约 50%）**不改数字**：G0C 只排除了「驱动太老 / 没有 AHB 外部内存」这类低级原因，真正的裁决还是 E3。
- **对 Turnip 的 AHB 导出（D2）**：客户机里的 Turnip 自己实现 `VK_ANDROID_external_memory_android_hardware_buffer`：可导出的 BO 走 dma-heap（§5.2，需要 0071 垫片；宿主 dma-heap system 堆分配并被宿主 kgsl 导入已在 G0B 证过）→ 我们自己的 `vmgralloc` / `vmbuf` 出图 [源码 + 已证的宿主一侧]；整条链不经过宿主 Vulkan 驱动的外部内存扩展，所以缺的这三个**不是 D2 的前置条件**。受影响的只有 E2（把 Turnip 放进宿主 App 进程里测）：它与宿主原厂 Vulkan 之间互通只能走 AHB，导入侧要带专用分配信息，写测试时按这个写。
- **对 Vulkan 档位的读法**：宿主 Vulkan 1.3.284 + timeline + sync2，ANGLE（要 Vulkan 1.1+）在宿主侧无障碍；`VK_EXT_physical_device_drm` 缺失只影响想用 DRM 节点号区分设备的代码，Mesa 的 Android 路径不依赖它。

#### (c) 每帧调用数与 BO：决定了什么

1. **转发开销不再是顾虑**（下界口径）：GL p95 转发 5 次、Vulkan 2 次，按 6.7 µs 最悲观每帧只多 0.03 ms（120 Hz 帧的 0.4%）。§2.1 原先的 N = 30 / 200 / 350 都是猜的，实测比最小的猜测还小一个量级。后果：(i) 转发层**不需要批量化**（每帧 ≤ 100 次最坏约 0.7 ms，是 8% 的量级，现在离这个数还差 20 倍）；(ii) §6.1-7 的「D2 直调宿主 syscall 绕过白名单」取舍降为「不做」；(iii) E8-(i)（加性假设）降为可选，E8-(ii)（阻塞等待占住 vCPU）保留；(iv) 比较表里 CPU / 调用受限 3D 的 70–95% 下端失去依据（§2.2 已改）。**不能说「已经没有性能风险」**：N 是下界，离屏场景不含 `eglSwapBuffers` / `vkQueuePresent` / BufferQueue 的 binder 往来，HWUI、SurfaceFlinger 没测，客户机里的 blob 调用集合可能与宿主 App 里不同（gpu-passthrough.md §16.1-1）；需要等 G4 的客户机 `trace.real` 才算数。每帧的构成也值得记下：`TIMESTAMP_EVENT` 1 + `GPU_COMMAND` 1，没有每帧分配，说明帧循环里基本只有「提交 + 等 / 取时间戳事件」，规则引擎只要把这两个号走快路径。
2. **S1 配额：采用每 open ≤ 2048 个 / ≤ 256 MB、全局 ≤ 994 MB 作为起步值**（取代 §5.2 原计划的 4096 / 1 GiB / 4 GiB）。公式（`GpuVerdict.Result` 的 `quotaObj` / `quotaBytesMb` / `quotaGlobalMb`）：对象数 = `max(1024, 2^⌈log2(2×(存活 + 导入))⌉)`，这里 `2×(109+3)` 向上取 2 的幂是 256，被下限 1024 盖住，因为稳态还在分配所以再乘 2 = **2048**；字节 = `max(256 MB, ⌈2×存活峰值/64⌉×64)`，`2×55.2 MB` 才 128 MB，被下限盖住 = **256 MB**；全局 = `min(0.15×内存总量, 1.5×12×55.2 MB)` = **994 MB**（假设同时有 12 个 GPU 进程，内存总量项没起作用）。**所以三个数里有两个是公式的下限，不是测出来的**：实测只证明「下限对这个玩具场景够用，而且远远够用（109 个 / 55 MB）」，不是真实应用的上限。三条限制：① 数据是手机原厂库 + 离屏玩具场景；Turnip 的 BO 更碎（每个 `vkAllocateMemory`、描述符池、CS 都是 BO，§5.2），要等 E2 的 BO 统计；② 一个真正的 3D 应用的显存远大于 55 MB，256 MB / open、994 MB 全局会在真实游戏里先触顶，所以这组值**只配 selftest 和 `gpu-hello`**，要做成每台虚拟机可调（默认取建议值，用户能放宽，放宽时明示 LMKD 会杀整个 App 的风险，§6.1-8）；③ 现有 256 个对象的限额对这个玩具场景不是不够（109 < 256），但留的余量不到 2.4 倍，对 Turnip 不会够，维持「必须放宽」的结论。
3. **稳态每帧还在新分配（GL p95 = 1）**：配额不能只限总量，要**按分配速率限速**。算式 [推]：1 个 / 帧 × 120 Hz ≈ 120 个 / 秒，持续速率上限取 4 倍余量（约 500 个 / 秒每 open），突发容量不小于启动期（下条），超限返回错误由规则引擎定码，不杀进程。同时注意：GL 120 帧里分配 109 个、只释放 3 个、存活峰值 = 分配总数，**即场景运行期间几乎没有释放**；如果这 ~1 个 / 帧的增长在长时间运行里不封顶，就是无界增长。Vulkan 销毁后残留 60 个（70 个里 13 个释放）同理。这两件事现在**分不清是驱动缓存还是泄漏** [未知]：随 fd 关闭时 kgsl 会回收（正常路径），但 cohost 下客户进程被 SIGKILL 时 release 路径是否总被调用没验证（§6.1-8）。→ 新增实验 E10（§7.2，长跑 + 销毁后残留 + 杀进程）；在它出来之前，全局字节上限必须按「存活」而不是「累计」记，并且 release 时回收。
4. **启动期配额**：首帧 + setup 阶段 GL 42 + 114 = 156 次、Vulkan 29 + 79 = 108 次 kgsl 调用（下界，Vulkan 枚举还没算进去）。按 6.7 µs 是 1 ms 量级，不是时间问题，是**限速器不能把启动期当成突发**：建议每个 open 在启动期（比如前 2 秒或前 512 次调用）放行，不受分配速率限制，只受总量限制；512 = 2 × (114 + 42) 取整 [推]。

#### (d) QTI 句柄：无结论，D1 没有被决定

1. **事实** [手机]：对照试验（原样、没改过的句柄）在第二个进程里：`recvHandleFromUnixSocket` 成功、`describe` 通过、跨进程 = 1；然后 EGL 读写不通（`NOUSE`）。`stage.qti` 失败 `prime_fail`，整个 75 秒的 QTI 阶段**一个 pid / id / magic 改写试验都没跑**（`prime_fail` 在第一个改写之前就停了，而且换了新进程再来一遍，也是 `NOUSE`）。
2. **能说的** [手机 + 源码]：`NOUSE` 只会在 recv + describe + id 比对都通过之后产生（`gpuqti_jni.c`），所以**手机的 mapper 接受了「非分配者进程里的原样跨进程导入」**。这是 import 级的弱利好，也是预期（所有走 Binder 收缓冲的 App 都在这么做，先验被拒 < 5%）。同一个操作在两个互相独立的新进程里都失败，说明是确定性的系统原因，不是抖动。
3. **不能说的**：**对「mapper 校不校验 pid / id / 魔数这类整数」一无所知**（没有任何改写试验被执行）；对 D1 的 B-1 风险（句柄被改写后是否被接受）**没有更新**。也不能说「GPU 用不了导入的缓冲」——原因没分出来：摘要里没有 `egl` / `fbo` / `glerr` 阶段，所以不知道是 `gl_open` 失败、`eglCreateImageKHR` 失败、纹理绑定、FBO 不完整还是读回出错。
4. **原因候选**（云端读代码得到，[推]，按概率）：C 导入句柄特有的使用失败（Adreno EGL 直接读 `private_handle_t` 的进程相关字段）约 30%——**这条如果成立是 D1 的重要负面发现**；B 新写的 `gl_use` 的实现细节（没设 `GL_TEXTURE_MIN_FILTER`、对无 CPU 位的缓冲先 `lock`、`glGetError` 只清一次）约 25%；A `gl_open` 在新进程里部分失败且被吞（只写 logcat）约 15%；D 缓冲格式 / usage（`COMPOSER_OVERLAY` 位）约 8%；其余 ≤ 5% 各项。**「生产者没渲染 / 没 fence」不是原因**：对照试验是消费者自己清屏自己读回。「同样配方的 GL 场景在 `:gputrace` 里跑通了」只是间接推断（该场景 `import 3`），要看日志里 `trace.g0c.gl target=`（是 `ahb3` 还是 `tex`）才能确认；若是 `tex`，则「EGLImage→FBO 在这台手机的 App 里从没工作过」，嫌疑转向 B / D，而不是 C。
5. **对决策的含义**：D1 的 E1 + E0-d 一栏（§7.4 决策树）**仍然是「未知」**，不是「过」也不是「败」。D1 的 45%（保守口径）与 A14 首个驱动点亮 60–75% **不动**：这次没有给出能移动它的证据。需要记住的是它的非对称性：import 级「拒绝」是确凿的（D1 必须原样复刻那些字段），import 级「接受」只是必要条件（GPU 驱动怎么看没测）；先验上 mapper 与 QTI 库同进程加载、没有跨进程注册表，import 级校验 pid / id 的概率约 15%，真正的风险更可能在 use 级（Adreno EGL / Vulkan 读 `private_handle_t`），这正是现在 `NOUSE` 的位置 [推]。
6. **补跑（v118，G0C-F）的要点**：P0——use 级失败（`NOUSE` / `BADC`）降级为 import-only，`prime_fail` 只在 import 级失败时触发，判决增加 `level=import|lock|gl` 与 `evidence`，这样**即使 EGL 一直修不好，下次也能拿到全部 pid / id / 组 / magic 的 import 级结果**；P1——`gl_open` / `gl_use` 分阶段码并把 `<stage>.<egl>.<gl>` 打进 E 行的 err 字段（摘要要带 `ctrl.imp` / `ctrl.use` / `ctrl.st`），加梯子 `p.self`（生产者先写 C0 并读回）、`c.self`（消费者自己分配同规格缓冲）、`c.imp`、`c.nocl`、`imp.chg`（导入后句柄整数有没有被改写）；P2——可锁变体缓冲 + `c.lock`（不用 GL 的跨进程使用证据）、`c.dma`（fd 级）、`c.vk`。`c.self` 与 `c.imp` 的对比是这一轮最有价值的单个观测。

#### 对计划与概率的影响（只写证据移动了的）

| 项 | 变化 | 理由 |
|---|---|---|
| 每帧 kgsl 调用数 / 转发开销 | 风险关闭（下界口径）；E8-(i) 降为可选；D2 直调取舍降为「不做」；不做批量化 | (c)-1 |
| S1 配额 | 起步值 2048 / 256 MB / 994 MB + 速率限制 + 启动期放行，必须可调；新增 E10 | (c)-2…4 |
| D1 libc++ 补法 | 「几行垫片」改为「整份替换 libc++ 或另编小 `.so`」，S3 的 D1 项 +0.5 pw（反向检查），总量区间取整后不变 | (a)-4，来自云端静态预测，待真日志 |
| DT_RELR 风险 | 对 A14 / A11–A13 关闭；A10 要 `relr-retag`；A9 及以下维持 ✕ | (a)-1 |
| R 的 Vulkan | 档位可达，零拷贝客户机内存导入没有；R-4 的 50% 不动 | (b) |
| D2 / Turnip | 不受宿主缺的三个扩展影响；A830 成熟度（E2）仍是它的最大风险 | (b) |
| D1（QTI 句柄） | **不变**，仍然是整条 D1 的最大未知；需要 G0C-F | (d) |
| 总体概率（§5.7） | **不改**：A14 上至少一个驱动到 `gpu-hello` 60–75%；A10–A16 ≥ 5 个版本原生档 20–35% | 这次关掉的是性能与 ELF 层的风险，不是 D1 / D2 各自的头号风险 |

#### 修订后的下一步顺序（替代 §5.0 里隐含的 S0 → S1 → S2 → S3 串行）

0. **日志文件导出入口**（小，先做）：现在**没有任何界面能把 `gpu-g0c-*.txt` 拿出来**（见下），云端 `abi-diff` 和贴行都卡在这里。
1. **v118 = G0C-F**：QTI 补跑（P0 → P1 → P2，见 (d)-6）+ E10 的长跑；顺手把探针改进放进去：B 层加「其它」类提供者的哈希、数 `IRELATIVE` 个数、统计 TLS 重定位种类、`sh.trunc` 与 `unparsed=` 的库名写进摘要文本。一次手机往返。
2. **并行，不等手机**：S1 底座（`DRAWCTXT_CREATE` 允许类型 0、Turnip 形状序列重放 E4、配额按上面的起步值与速率限制、全局字节上限）——S1 同时是 D1 与 D2 的前置，而且 (c) 的数据已经够它起步；云端 `abi-diff`（拿到日志后）；E2 的前置（上游 Mesa ≥ 26.1 源码是否可达）。
3. **E2（Turnip）提到 E1 之前准备**：D1 现在有一个没解开的头号未知，独立的对冲路线应该先备好；E1 等 `abi-diff` 给出真缺口、选定 libc++ 补法之后再做。
4. S2（出图管线）、E7（R1 闸门）、E5 / E6 / E9 不受影响，顺序不变。

#### 云端下一步：用手机日志做静态差集，以及怎么拿到日志

云端已有 `bench/native/tools/abi-diff.py`（python3 -I，只用标准库；`check-gpuprobe.sh` 里有自检与端到端对拍）。拿到日志后：

```
python3 -I bench/native/tools/abi-diff.py diff gpu-g0c-20261215-014821.txt \
  --guest <A14 提取目录，或 libc.so libc++.so libm.so libdl.so> \
  --ndk /opt/android-sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android \
  --intro bench/native/abi_intro.h --demangle --json out.json
```

输出：每类提供者（libc / libc++ / libm / libdl）手机要的符号数、客户机有的、「在客户机别的库里才有」的、**缺口（按使用库数排序，附首个使用它的库、能反查到的名字与 API 号）**，以及 `vers=` 版本节点在客户机各库（libc / libm / libdl / libdl_android）里有没有、在哪个库（`LIBC_OMR1` 在 libdl，不在 libc）、手机解析失败的 9 个库和原因；日志被截断（`sh.trunc`、或 App 的 150 KB 文件上限 `truncated reason=file_cap`）或哈希对不上会出 `WARNING`，此时缺口数只是下界，**退出码为 3**。**结果可能错的地方**：摘要里没有弱未定义导入（`weak`）、没有「其它」提供者类、没有手机解析失败的库的导入，所以「TOTAL missing」是下界；「存在 / 缺失」是 40 位名字哈希匹配（假「存在」概率约 1e-6），词典反查到的名字只是命中，不是证明；版本节点只比名字，不看 versym（口径与 `gpuabi.c` 一致）。哈希不可逆，名字靠客户机自己的导出 + NDK 桩 + `abi_intro.h` 反查，反查不到的缺口只给哈希。客户机库（A14 的 libc / libc++ / libm / libdl 与 linker）用 `debugfs` 从 `android/.work/img/system.img` 的 runtime apex 里单个提取，不入库，用完删。`abi-diff.py inspect` 读某个库的 RELR / TLS / 版本节点，`relr-retag` 只给 A10 用。

**怎么把日志文件拿到云端：现状是拿不到** [源码，读了 `ui/LogsScreen.kt`、`ui/Actions.kt`、`GpuProbeC.java`、`VmConfig.java`]：

- `gpu-g0c-*.txt` 存在 App 私有目录 `filesDir/logs/`（`GpuProbeC.save()`），而「日志」页列的是**每台虚拟机自己的** `filesDir/vms/<id>/logs/`（`VmConfig.logs()`），页面「历史」只列里面的 `boot-*.txt`（开机摘要）和 `fail-*`（失败记录）。所以 **`gpu-g0c-*.txt` 不会出现在日志页里，那里也没有可以分享它的按钮**。
- 日志页顶栏的「分享日志」「更多 → 存成文件 / 分享文件」存的是**诊断摘要 + 虚拟机完整日志**（`saveLogFile`）。诊断摘要里有 G0C 一段（就是这次贴回来的内容），但**不含 B 层哈希行**（`lib.abi.sh.*` 等原始行不进摘要，`LogDigest` 的注释写明了），所以不够 `abi-diff` 用。
- 清单里没有 `FileProvider`，我也没确认装的是 debug 还是 release 包，所以不能指望 `adb run-as`（只对 debuggable 包有效）[未知]。
- **结论：v118 要加一个小入口**，建议放在开发者选项里 G0C 那一行附近（或日志页加一个「GPU 探测日志」分组），列 `filesDir/logs/gpu-g0c-*.txt`（不含 `-trace-`），每份有「存成文件」（`saveFile` 到 Download，MediaStore 路径已经在用）和「分享文件」（`shareFile`）；文件封顶 150 KB，直接发出即可。加之前，用户没有办法把 `gpu-g0c-20261215-014821.txt` 发给云端；**也不要说成「从日志页分享」，那样用户会找不到**。（这是对 v118 的需求，不是本次文档修改范围。文件名带时间戳，后一次运行不会覆盖它；App 只留最新 5 份，多跑几次之后这份会被挤掉，所以有入口后先把这份导出；覆盖安装不会清掉 `filesDir`，卸载重装会 [推，Android 通例]。）
- 在入口加上之前能补的信息：把手机上这份日志里的这几类行贴回来（每类几行就够）可以把 (d) 的原因候选收敛一半——`qti.ctrl`（`recv= desc= id= use= lock_cpu=`）、`qti.t.001` 的 `e=` 字段（`egl` / `fbo` / `glerr`）、`qti.prod` / `qti.hdr` / `qti.ints` / `qti.map.*`、`trace.g0c.gl` 的 `target=`、`qti.cons` / `g0c.stage.qti` / `qti.post`；同样要先能打开文件，所以也依赖上一条。

#### 这次结论会错在哪

1. N、BO 都是离屏、手机原厂库（宿主 App 进程里）、玩具场景的下界；真实应用、客户机里的 blob 调用集合、多进程并发都没测；配额的两个数是公式下限。
2. libc++ 缺口 16 个是预测，来自 14 个开源库，不是手机的 94 个库；盲区是「其它」类提供者，B 层没有它们的哈希。
3. A14 对 RELR / TLS 的结论是静态（反汇编 + 源码 + A14 自己的库在用），没有真 `dlopen` 过带标准 `DT_RELR` 的厂商库（不允许起 VM）；A10 的 `relr-retag` 只在 A14 的库上验证过比特等价，没有 A10 镜像。
4. (b) 对 gfxstream 的后果凭的是之前读过的源码结构，这次没重读；R-4 没有新数据。
5. QTI 的原因排序是对代码的推断，错误码一个都没拿到。

### 7.3b QTI 句柄单项测试真机结果（v119，2026-12-16）

v118 的「仅 QTI」全程 `nogl`，根因是探针自己把 `eglCreatePbufferSurface` 拼成了不存在的 `eglCreatePbuffer`（v119 修复，并在 `check-gpuprobe.sh` 里加了 EGL 名字回归检查）。v119 的真机结果：

- 梯子全 ok：`p.self p.reimp c.self c.imp c.nocl c.lock c.dma imp.chg`（`c.vk` 没测）。**对照（原样句柄、另一个进程）在 GPU（EGLImage）这一级导入、读写、读回全部成功**（xproc=1，level=gl）。
- 判定（v119 当时是 INCONCLUSIVE，理由 `no_id_ints`；**v120 起判决为 `NO_ID_INTS`（弱利好）**，见下面「解读」）：本探针没在句柄里认出 pid / id 样的整数（只认等于本进程 pid / 头里 id 的值，认不出就是 0），所以「改写 pid 后是否被接受」这个实验没有对象。v119 的真机日志里仍是旧写法，解析时不回溯改。
- 改写分类（OK/试验）：头 id 4/4、大小 2/2、小值 22/23、其它 6/6 被接受；几何 1/4、头字段 1/6 大多被拒（头字段被拒相当于「魔数改了就拒」的正对照，说明解析器会校验）。
- 解读：D1（把手机厂商库放进客户机用）需要的是「另一个进程拿到句柄并真的用起来」，这一步已经通过，而且本探针没认出需要翻译的 pid / id 整数；**可能**只剩翻译 fd（SCM_RIGHTS 或同址模式下的同一 fd 表）。这是启发式的弱利好，不是对 D1 的证明：手机 gralloc 若是进程外 allocator，句柄里的 pid 是 allocator 进程的、不等于本 App 的 pid，会被归进 other 类而认不出（other / small 类只做 recv + describe，没有 GPU 使用验证）；`c.vk`（Vulkan 导入）、客户机里的 mapper 实现、A14 客户机上 gralloc 协议、同址下的 fd 表都没有测，仍要 E1 验证。
- v120 已把 `no_id_ints` 显示成正面标签 `NO_ID_INTS`：条件 = 对照通过、没有稳定拒绝 / 抖动 / 接受但不可用、预算做完，而且 `n_pid + n_id == 0`（**启发式**，「没找到」不是「证明没有」）；`reason` 仍写 `no_id_ints`；强度**恒 `weak`**（证据只有「对照通过」，相关试验可以一个都没做，不能比同级 ACCEPTS 的弱档还强），`strong` 恒 0；总览 `QTI=NO_ID_INTS(gl/weak)`，图标恒「△」。两遍合并时 A 遍的 NO_ID_INTS 优先；只有 A 这一遍没做时才用 Q 遍的 NO_ID_INTS（A 做了但没结论——budget / too_few / produce_failed / layout——时，A 的句柄里可能有整数而没测完，维持 INCONCLUSIVE）；A NO_ID_INTS（gl）+ Q ACCEPTS（lock）合并为 ACCEPTS 且级别降成 lock，A 的 gl 级证据只在 `qti.evid` 的 `lvl_a` 里（摘要里会补一句）。两遍合并时 NO_ID_INTS 低于 ACCEPTS、高于 INCONCLUSIVE（共享向量 `bench/native/tools/qti-vectors.txt`、`qti-combine-vectors.txt`）。

### 7.4 决策树（E0 + E1 + E2 之后）

| D1（E1 + E0-d） | D2（E2） | 决定 |
|---|---|---|
| 过 | 过 | A14–A16：D1 首选、D2 次选；A10–A13：D2 首选。进 S4 |
| 败（QTI 句柄被拒或库加载不过） | 过 | **D1 搁置**；A10–A16 全部走 D2；D1 只留作 A14 以后的可选实验。这是最清爽的结果（无专有库、可推广到别人的手机） |
| 过 | 败（A830 不成熟） | A14–A16 走 D1；A10–A13 走 D1 实验（补垫片）→ R1；D2 等 Mesa 更新后重测 |
| 败 | 败 | **R1 + Vulkan 升为主路线**；kgslpt 保留为实验功能，G4 以后停止（已花的 G2/G3 不浪费：规则引擎、selftest 骨架都可复用）|

### 7.5 对结论的风险（我可能错在哪）

1. 「只有 A14 开过机」决定了本文的矩阵九成是推断；A8–A13、A15、A16 的 init / vold / netd / bpfloader / APEX / VINTF 对 7.2 内核的要求几乎没核，A8/A9 的开机增量 3–6 pw 可能不够（只列了 ashmem 和 second-stage 两项）[未知]。
2. D1 的「A14 只缺 4 个符号」是 13 个库（LineageOS 的同 SoC dump，驱动 0800.63，手机是 0800.72，且不含 mapper.qti / libgralloc.qti / libqdMetaData）对 A14 系统库的**链接层**测量；动态可用性与 QTI 句柄全是 [未知]。ColorOS（国行）与全球版的 blob 也可能不同批。**G0C 更新**：手机真闭包是 103 个库、不是 13 个，开源样本预测的 libc++ 缺口是 16 个、不是 4 个（§7.3(a)），所以这一条里「只缺 4 个符号」的说法已被更新，仍待真日志的 `abi-diff`；QTI 句柄试验没有结论（§7.3(d)）。
3. D2 的 A830 证据来自 fork 与第三方说明（Banners-Turnip：「A8xx experimental」、「Adreno 830 Vulkan conformance tests above 32 KiB fail」；whitebelyash 旧版「A830 sysmem-only，gmem 会 GPU hang」）[文献，未复现]；「A830 属性与 UBWC 5/6 随 Mesa 26.1」是用祖先关系推的；Khronos 对 A8xx 的一致性 [未知]。
4. ANGLE 链路只测到 NEEDED / 符号 / 字符串；ANGLE 在 UI 路径的额外 CPU 成本、ANGLE 对 Turnip 在 A830 上的组合 [未知]；单点报告 ANGLE 自己 −40% [文献，单一配置，宿主 Mali]。
5. 所有性能数字（0.95–1.0×、0.5–1.05×、0.85–0.98×、0.4–0.6×）是区间推断，不是实测；每帧调用数**已有手机下界实测（G0C，§7.3(c)）**，每次编码成本仍是 [推]。
6. `7.08 ms` 来自旧 safe 模式（4 核、720×1280，v45/v46），cohost 下没有同类帧数据 [未知]；它是串行等待，未必全在关键路径。
7. 阻塞等待占住客户机 vCPU（D1/D2 特有）可能让「整机卡一下」，E8-ii 之前未量化；估计在 G4 暴露的概率 ≈ 50% [推]。
8. 32 位客户 App 在 8 Elite 上拿不到 blob；UML 内核对 32 位 compat 的支持没人提过 [未知]。
9. A17.1+ 只有 16 KB 页镜像，与 4 KB cohost 的兼容 [未知]；Treble「4 版本窗口」只读到搜索摘要。
10. 工作量是人周估计，没有同类实现对照；手机往返日历时间不含其中。
11. 合规一栏只比较「镜像里有无专有二进制」和仓库的约定，**不是法律意见**。

---

## 8. 证据来源

**手机实测（本仓库，用户手机）**：G0A（v113）、G0B（v114）、G2（v115，selftest 35/35，`fwd_us=3.9`，`host_p50_us=0.5`，`mem.identity` 成立）、**G0C（v117，2026-12-15，摘要与结论见 §7.3；日志文件仍在手机上）**；摘要见 `gpu-passthrough.md` §14.7.1 / §14.7.2 / §14.9。**G0C 云端静态配套**：两个 A14 构建（emulator `UE1A.230829.036.A1`、GSI `UQ1A.231205.015`）的 `linker64` / libc / libc++ / libm / libdl 单个提取后反汇编与导出表比较，AOSP bionic 各版本 `linker.cpp` 与 NDK 文档，14 个开源 Adreno 库（驱动 0800.63）经真 `gpuabi` 发射器出的摘要（二进制分析后已删，仅留哈希 / 计数）；工具 `bench/native/tools/abi-diff.py`。native-parity 模型见 `native-parity.md`。

**仓库源码**：`bench/uml/patches/0070-um-kgslpt-forward-kgsl-3d0-to-the-host-device.patch`（规则表与 `kgslpt_pre_ctx_create`）、`android/vinit/vinit.c`（`strip_hals`、VINTF 补丁、`sys.use_memfd` 改写）、`android/gfx/vmgfx.cpp`（`Vulkan=false`、AsyncComposeSupport）、`android/kernel/android.config`（无 ashmem / ION / dma-heap）、`android/docs/cohost.md`。

**Mesa / Turnip**：`whitebelyash/mesa-tu8` 分支 `gen8` HEAD `d185f62a2`（2026-04-26，VERSION 26.2.0-devel）；`lfdevs/mesa-for-android-container` main `77b8afa`；提交 `a9f05399a`（tu: gen8 support，26.0）、`9da2ebf09` / `48be91d14`（a830 KGSL 条目，26.1）、`75fad9e2c`（kgsl UBWC_5 / UBWC_6，26.1）、`eb43e95d6`（gen8 关闭 double threadsize）、`6ebf2d6f3`（zink + Turnip/KGSL 构建）、`18437c7a6`（KGSL 关闭 perfcounter 特性）；文件 `src/freedreno/vulkan/tu_knl_kgsl.cc`、`tu_knl.cc`、`docs/android.rst`、`meson.options`、`src/util/u_gralloc/u_gralloc*.c`、`src/egl/drivers/dri2/platform_android.c`、`src/freedreno/common/freedreno_devices.py`。

**gfxstream**：`google/gfxstream` 钉在 `95b2b38a`：`host/gl/gles_version_detector.cpp`（3.1 上限）、`host/vulkan/external_memory.cpp`、`host/ring_stream.cpp`、`host/features/include/gfxstream/host/features.h`、`docs/design.md`；issue #202（GLES 3.2、ANGLE 性能）。

**AOSP（LineageOS 下游分支）**：`LineageOS/android_frameworks_native` lineage-15.1 / 16.0 / 17.1 / 18.1 / 19.1 / 20.0 / 21.0 / 22.0 / 23.0（`libs/ui/GraphicBufferMapper.cpp`、`Gralloc{2,3,4,5}.cpp`、`libs/nativewindow/libnativewindow.map.txt`、`services/surfaceflinger/DisplayHardware/*Composer*.cpp`、`vulkan/libvulkan/driver.cpp`、`opengl/libs/EGL/Loader.cpp`）；`LineageOS/android_hardware_interfaces` 同分支（graphics HAL 与 `compatibility_matrix.{6,7,8,202404,202504,202604}.xml`）；`LineageOS/android_system_libhidl`；`aosp-mirror/platform_bionic`（`linker.cpp`、`linker_soinfo.cpp`、`libc.map.txt`）与 `aosp-mirror/platform_system_core`（各版本 `init/main.cpp`、`init.cpp`、`libcutils/ashmem-dev.cpp`、`rootdir/init.rc`）。`android.googlesource.com` 不可达。

**二进制静态测量**：`TheMuppets/proprietary_vendor_oneplus_sm8750-common` lineage-23.0（13 个 Adreno 库，驱动串 0800.63，二进制已从云端删除，仅留脚本与哈希前缀）；本仓库 A14 emulator `system.img` / `vendor.img`（`debugfs`，未挂载未启动）；Google 官方 arm64 emulator 镜像 API 26 / 28 / 29 / 30 / 31 / 33 / 34 / 35 / 36 的 `vendor.img`（HTTP Range 只取该条目；A8–A16 的 allocator / mapper / composer / 出图库 / ANGLE 实物）；NDK 30 的 per-API 桩库（21–37）。

**网页**：Mesa `docs/android.rst`；Phoronix「Adreno Gen 8 Vulkan Graphics Merged For Mesa 26.0」；Banners-Turnip（https://github.com/The412Banner/Banners-Turnip）README 与 `build_turnip.sh`；Igalia「Turnip: Improving performance without compromising correctness」（https://www.igalia.com/downloads/slides/DanyloPiliaiev-TurnipImprovingPerformanceWithoutCompromisingCorrectness.pdf，搜索摘要）；Collabora「Mesa on Android: How we brought Turnip, SkiaVK, and Cuttlefish to CI」（仅见标题，页面不可达）；Project Zero「Attacking the Qualcomm Adreno GPU」（https://projectzero.google/2020/09/attacking-qualcomm-adreno-gpu.html）；CVE-2021-1905 RCA（https://googleprojectzero.github.io/0days-in-the-wild/0day-RCAs/2021/CVE-2021-1905.html）；Android Emulator 发布说明（https://developer.android.com/studio/releases/emulator.html）；Google SDK `sys-img2-3.xml`（https://dl.google.com/android/repository/sys-img/android/sys-img2-3.xml 与 `google_apis`）；Android Developers Blog「Treble plus one equals four」（搜索摘要）；LKML「staging: remove ashmem」（lkml.iu.edu/2203.1/09240.html）；LPC 2025「Transitioning Android from ashmem to memfd」。

本研究的分析笔记（临时目录，未入库）：路线 T（turnip）、路线 R（remote）、路线 B（blobs）、跨版本矩阵（matrix）、出图管线（plumbing）、正方（optimist）、反方（skeptic）。
