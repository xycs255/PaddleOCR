# GPU 直通：Turnip 路线的设计和接口（v134 起）

本文是 v134 的实现依据。`gpu-passthrough.md` 和 `gpu-all-versions.md` 是之前的研究，两边不一致时以本文为准。

## 1. 做法

```
客户机应用 → ANGLE（官方镜像自带，GLES→Vulkan）或直接用 Vulkan
          → Turnip（Mesa 的 Adreno 驱动，我们从上游源码编）
          → /dev/kgsl-3d0（客户机内核 kgslpt 转发）→ 手机的 kgsl → 手机 GPU
画面缓冲：官方 ranchu 的 gralloc 和 hwcomposer 不换。每个 ColorBuffer 在渲染器里用一块
          AHardwareBuffer（AHB）做底；Turnip 按 ColorBuffer 编号向 /dev/vmbuf 要这块内存的 dma-buf。
上屏：    照旧由 hwc3 → 渲染器合成 → 手机窗口。合成时直接采样同一块 AHB，不拷贝。
```

和旧设计（自写 gralloc / hwcomposer，`gpu-all-versions.md` §5 的 S2）相比，客户机的 HAL 全部保留，不用重做，也不绑安卓版本。

只做 D2（Turnip）。D1（搬手机原厂库）和 R1 留作 D2 在真机上失败时的后备，v134 不做。

只在同址模式（`cohost=all`）可用。默认关，每台虚拟机单独开。

## 2. 启动参数

| 参数 | 谁读 | 含义 |
|---|---|---|
| `kgslpt=1` | 内核 | 开 `/dev/kgsl-3d0`、`/dev/dma_heap/system`，并保留设备地址窗口（§3.4） |
| `vmbuf=<unix 路径>` | 内核 | 渲染器的缓冲服务；有它才注册 `/dev/vmbuf` |
| `kgslpt_mem_mb=<n>` | 内核 | 全局显存上限，默认 2048 |
| `vm.gpu=turnip` | vinit | 把 Turnip 盖到 `/vendor/lib64/hw/vulkan.ranchu.so` |
| `vm.gpu.selftest=only` | vinit | 不开安卓，只跑 GPU 自检后关机 |
| `androidboot.hardwareegl=angle` | 官方 `init.ranchu.rc` | EGL 选 ANGLE |
| `androidboot.debug.hwui.renderer=skiavk` | 官方 `init.ranchu.rc` | 可选：界面直接用 Vulkan 画 |

## 3. 内核（补丁 0092 起）

### 3.1 规则
`kgslpt_rules.c` 增加：`GPUOBJ_ALLOC / GPUOBJ_FREE`、`GPUOBJ_IMPORT`（只收 `DMABUF`）、`GPUOBJ_SYNC`、`GPUMEM_SYNC_CACHE(_BULK_ID)`、`GPU_COMMAND`（cmdlist / objlist / synclist，同步点只收 `TIMESTAMP` 和 `FENCE`）、`TIMESTAMP_EVENT`（只收 `FENCE`）、`WAITTIMESTAMP_CTXTID`、`READTIMESTAMP_CTXTID`、`PERFCOUNTER_GET / PUT`（只收 ALWAYSON）。sparse / `BIND_RANGES` / `GPU_AUX_COMMAND` / timeline 保持 `-ENOTTY`，Turnip 会自己关掉对应功能。`DRAWCTXT_CREATE` 允许类型 0（Turnip 传的）。结构和常量以 `bench/native/kgsl_uapi_min.h` 和 Turnip 的 `msm_kgsl.h` 为准，逐个 `_Static_assert`。

### 3.2 引擎里的 fd
`struct kp_ops` 的 fd 钩子带种类：`KP_FD_DMABUF`、`KP_FD_SYNC`。

- `fd_in(ctx, guest_fd, kind, &host_fd, &tok)`：返回 0 且 `host_fd == -1` 只对 `SYNC` 合法，意思是「已经等完，不用交给宿主」，引擎把这个同步点从列表里去掉。
- `fd_out_reserve(ctx, host_fd, kind, &guest_fd, &tok)` / `commit` / `abort` 语义不变。

### 3.3 fd 的客户机形态
- **dma-buf**：匿名 inode 包装文件 `hostfd`，支持 `mmap`（走 `um_hostdev_mmap`）、`llseek`（SEEK_END 得大小）、`DMA_BUF_IOCTL_SYNC`、`release` 关宿主 fd。`fstat` 的 inode 号每块不同。
- **同步栅栏**：真正的客户机 `sync_file`，里面是 `kgslpt_fence`（`dma_fence`），带一个宿主 sync fd。poll、`SYNC_IOC_MERGE`、`SYNC_IOC_FILE_INFO` 因此全用内核现成代码。
  - 信号：一个宿主 epoll fd 注册成一个 UML 中断，栅栏的宿主 fd 以 oneshot 加进去。
  - `fd_in(SYNC)`：展开（`dma_fence_unwrap`），我们的栅栏取宿主 fd，多个用宿主 `SYNC_IOC_MERGE` 合成一个；别人的栅栏（goldfish_sync 等）先在客户机里等完。
- **WAITTIMESTAMP** 不能占住 vCPU：先读时间戳，没到就取一个 FENCE，在客户机里睡等；时间戳还没提交时宿主会拒绝，退回短睡眠轮询。超时、信号返回值与 kgsl 一致（`-ETIMEDOUT`、`-EINTR` 类）。

### 3.4 设备地址窗口
`kgslpt=1` 时客户机地址 `[64 GB, 128 GB)` 只给设备映射：普通 `mmap` 不选进来，`MAP_FIXED` 进来返回 `-ENOMEM`。同址冲刷（`os_cohost_drop_wide`、`os_cohost_shoot`、整进程冲刷）一律跳过窗口，只有 `hostdev_close` 能拆里面的映射，不需要登记表。`kgslpt=0` 时行为与 v133 逐字相同。

### 3.5 `/dev/vmbuf`
misc 设备，0666，UAPI 在 `android/gpu/include/vmbuf_uapi.h`：

```c
struct vmbuf_buf {
	__u32 cb;          /* 入：ColorBuffer 编号 */
	__s32 fd;          /* 出：dma-buf（hostfd 包装，CLOEXEC） */
	__u32 width, height;
	__u32 stride;      /* 字节 */
	__u32 fourcc;      /* DRM_FORMAT_*，存储的真实格式 */
	__u64 modifier;    /* 目前恒 0（线性） */
	__u64 size;        /* 字节 */
};
struct vmbuf_test {
	__u32 width, height, fourcc;  /* ALLOC 入 */
	__u32 cb;                     /* ALLOC 出，CHECK / FREE 入 */
	__u32 crc;                    /* CHECK 出：按行（width*bpp，不含行尾空隙）的 CRC-32（zlib） */
	__u32 pad;
};
#define VMBUF_GET        _IOWR('V', 0x01, struct vmbuf_buf)
#define VMBUF_TEST_ALLOC _IOWR('V', 0x10, struct vmbuf_test)
#define VMBUF_TEST_CHECK _IOWR('V', 0x11, struct vmbuf_test)
#define VMBUF_TEST_FREE  _IOWR('V', 0x12, struct vmbuf_test)
```

`cb` 可以带标记 `0x40000000`：客户机把这块当 BGRA_8888 用（官方 gralloc 给 RGBA、RGBX、BGRA 的存储都是 RGBA）。渲染器去掉标记后记在这块上，以后读它时交换红蓝，答复的 fourcc 是 AR24。只有最高两位是 `01` 才算标记，不会和测试缓冲（`0xFFFF0000` 起）、vinit 的探测（`0xffffffff`）混。驱动（`u_gralloc_vm.c`）和渲染器（`vmbuf_server.h`）要一起改、一起打包。内核原样转交。

错误：`-ENOENT` 没有这个编号，`-EOPNOTSUPP` 有但不是 AHB 做底，`-EIO` 渲染器没答，`-EINVAL`。

### 3.6 与渲染器的协议
`SOCK_SEQPACKET`，小端定长，一问一答，内核侧一把互斥锁，收发超时 2 秒：

```c
struct vmbuf_req { u32 magic /* 0x31424D56 "VMB1" */, op, seq, cb, width, height, fourcc, pad; };       /* 32 字节 */
struct vmbuf_rep { u32 magic, op, seq; s32 err /* 0 或 -errno */; u32 cb, width, height, stride, fourcc, crc; u64 modifier, size; };  /* 56 字节 */
```
op：1 GET、0x10 TEST_ALLOC、0x11 TEST_CHECK、0x12 TEST_FREE。GET 成功时用 SCM_RIGHTS 带恰好 1 个 fd（dma-buf）。连接断了下次请求重连一次。

### 3.7 `/dev/dma_heap/system`
只认 `DMA_HEAP_IOCTL_ALLOC`，转宿主同名堆，返回 hostfd 包装；计入全局上限。

### 3.8 上限
每进程：对象 ≤ 16384（宿主的 kgsl 就是按进程记的）；每个 open：上下文 ≤ 16；每进程 ≤ 16 个 open，全局 ≤ 256；全部显存（自分配 + dma-heap，按存活算）≤ `kgslpt_mem_mb`。导入的 AHB 不计（由渲染器分配）。

### 3.9 栅栏中断丢了怎么办
宿主上一次事件只叫醒一次，丢了界面就卡死，所以：SIGIO 帮手先拿到栅栏的 epoll fd，内核主 epoll 后拿（补丁 0105）；一批事件处理完之前不跑软中断（0104）；有栅栏在等时每 100 毫秒再看一遍，完成了却没人报的补报，记在 `/proc/kgslpt` 的 `fence` 行的 `late=`（0106）。`late=` 应该一直是 0；偶尔几个只是手机忙，一直涨说明中断在丢。

### 3.10 宿主 fd ≥ 128 和 bionic 的 fdsan（v135）
每个 dma-buf 包装、栅栏、kgsl open 都占一个宿主 fd，所有借用进程共用一张 fd 表。内核里关 fd 不能走 bionic 的 `close()`：它对 ≥ 128 的 fd 要查一张只存在于某一个进程里的表，指针却在共享的内核镜像里，别的进程一查就是 `err=-1011`。0108 用链接选项 `--wrap` 全部换成直接的系统调用（`arch/um/os-Linux/close.c`），新加的宿主侧代码照常写 `close()` 就行。检查：`bench/uml/tests/close/check-close.sh`（`NO_FIX=1` 重现旧问题，`KBIN=` 查内核里还有没有漏的）。

`/proc/kgslpt` 的 `mem` 行和丢进程时的 `kgslpt: all:` 行有 `host_fd_max=`：到过的最高编号。

同类的坑：libc 里凡是「第一次用时私有 mmap、指针放全局变量」的东西，在借用进程里都不能碰。

### 3.11 出错时能看到什么（v136，补丁 0113–0117）
- `hosterr`（`/proc/kgslpt` 和控制台）：手机的 kgsl 拒绝的调用、错误码、上下文、线程和进程。上下文已经被手机放弃时，附最多 4 个 GPU 出错地址（`pf0=地址/类型`）；`pf=` 是负数表示手机没答。为此每个上下文都带 `KGSL_CONTEXT_FAULT_INFO` 建，主力机的驱动认不认还没验证。
- `cmd` 行的 `err=` 是手机拒绝的，`refused=` 是没问手机、在这里就拒绝的。
- `fence` 行的 `live_max=`：同时存在的栅栏最多多少。几百个不算泄漏：主力机四次开机是 312–433 个，同期建了 2709–11836 个，和 SurfaceFlinger 每层保留一段历史对得上。
- 客户机的驱动可以往 `/dev/kgsl-3d0` 写一行字，控制台上是 `kgslpt: note of pid …`。每个 open 最多 4 行，全部 10 秒最多 8 行。Turnip 用它说明设备为什么丢失。手机自己的 kgsl 没有 `write()`，写了只会得到 `EINVAL`。

## 4. 渲染器（`android/gfx`）
- 特性名 `AhbColorBuffer`（`VMGFX_FEATURES`）。开时 `ColorBufferGl::create` 先分配 AHB（`GPU_SAMPLED | GPU_FRAMEBUFFER | CPU_READ_OFTEN | CPU_WRITE_OFTEN` → 线性），用 `EGL_NATIVE_BUFFER_ANDROID` 建 EGLImage，再绑到 `m_tex`。失败就退回原来的 `glTexImage2D`，记一次。格式：RGBA8888、RGBX8888、RGB565、RGBA1010102、RGBA16F、YUV（存 RGBA8888）。BGRA 和其他格式照旧不用 AHB。
- CPU 写进 ColorBuffer 的路径（`rcUpdateColorBuffer*`）返回前 `glFinish`，因为客户机 GPU 会直接读这块内存。
- 从 AHB 取 dma-buf：`AHardwareBuffer_sendHandleToUnixSocket` 自发自收，取第 0 个 fd（G0A/G0B 已在真机验证），其余关掉。
- `vmbuf` 服务：`vmgfx_vmbuf_listen(path)`，独立线程，协议见 §3.6。

### 4.1 hwc3 不等客户端画面的栅栏
官方 hwc3 用主机合成时，会等每个图层的栅栏，但**不等客户端合成那张画面的**，直接叫渲染器上屏。gfxstream 下没关系（命令是排队的），直通时那是真的、还没画完的 GPU 栅栏，会闪或缺块。所以 `vm.gpu=turnip` 时 vinit 给 hwc3 的副本再改 7 条指令：先 `sync_wait`（最多 3 秒）再上屏，之后多问一句有答复的，保证渲染器读完了才开始下一帧。

和刷新率的补丁（`refresh-rate.md` §2.1）互不依赖，各打各的。文件不是认识的那一个就不改，打印 `vinit: hwc3 fence patch skipped (原因)`，App 在图形页和摘要里写明，照样开机。

## 5. Turnip（`android/gpu/turnip`）
- 源码：Mesa 26.2.8 上游原始包，从 `archive.ubuntu.com/ubuntu/pool/main/m/mesa/mesa_26.2.8.orig.tar.xz` 下载，SHA-256 `58878dbad3a4bf7ec29639f5db8e2905631a52169729282a2f2614adf3cecbcf`。源码不进仓库，只存补丁和 `build.sh`。
- 补丁：`u_gralloc_vm`（认 ranchu 的 `cb_handle_30`，经 `/dev/vmbuf` 换成 dma-buf）；kgsl 同步对象合并和等待的错误修正。v136 加了 0004–0007，见 `gpu/turnip/README.md`。
- **A830 默认不走分块渲染（v136，补丁 0004）**：主力机上带直通开机，画面在 OpenGL 和 Vulkan 两种界面下都错位，`TU_DEBUG=sysmem` 后都正常。从截图量出来：分块是 1152×1216，竖着两块，下面一块贴到第 0 行；32 像素的竖条里，序号除以 3 余 2 的那些取自左边 96 像素处。寄存器层面的原因没找到。条件是 A8xx 而且 `tile_align_w > 32`（多片）；`TU_DEBUG=gmem` 优先于它，留给测试用。
- **按需显存（补丁 0006）**：kgsl 转发层不提供稀疏的虚拟缓冲，`GPUOBJ_ALLOC` 带这个标志会回 `EINVAL`。每个用 GPU 的进程启动时探测一次，被拒绝一次是正常的；0006 之前，MSRTSS 的每个颜色临时缓冲都会再被拒绝一次。
- 产物 `libvulkan_vm.so`，随 APK 的 jniLibs 走；同时放进客户机。

## 6. `gpu-hello`
同一份源码编一个动态 bionic 程序，手机上由 App 直接跑，虚拟机里由 vinit 用 `/system/bin/bootstrap/linker64` 跑。参数：`gpu-hello <libvulkan.so 路径> [--vmbuf] [--frames N] [--no-gmem]`。

输出行（两边一样）：`GPU <步骤> PASS|FAIL|SKIP <键=值…>`，末行 `GPU done pass=<n> fail=<n> skip=<n>`。步骤：`load instance device info clear triangle compute fence syncmerge stress tiles tiles.gmem`，有 `--vmbuf` 时在 `tiles.gmem` 前面加 `cb.import cb.render cb.check`（渲染到测试缓冲，再让宿主按 CPU 读出来算 CRC 对账）。

`tiles`：整屏线性图，每个像素的颜色就是自己的坐标，清屏画一遍、留着内容再画两遍（其中一遍渲染区域不对齐），逐个像素核对，连着 4 帧（Turnip 要看过前面几帧才会自己挑分块渲染）。不对时写：`strip` 条宽、`period` 隔几条重复一次、`move1..3=dx:dy` 错位最多的三种（这里显示的内容本来在 x+dx, y+dy）、`n1..3` 各多少像素、`rows` 坏的行范围、`first` 第一个坏像素的 x、`blank` 认不出来的、`layer` 位置对但盖错层的。

`tiles.gmem`：最后另起一个进程，用 `TU_DEBUG=gmem` 强制分块渲染再测一遍。驱动平时可以不走分块，所以这行只报情况，不算失败：`PASS info=clean`、`SKIP info=corrupt …`（字段同上）、`SKIP info=failed step=…`、`SKIP info=hang`。

## 7. App
- 每台虚拟机的 `gpuMode`：`std`（默认，gfxstream）、`turnip`。
- 开发者选项「GPU 直通测试」一键：先在手机上跑 `gpu-hello`（不开虚拟机），再开一次只跑自检的同址虚拟机，结果合成一段放进摘要「==GPU 直通==」。
- 回退：直通开机没到桌面，或图形服务在开机前崩溃 2 次以上，标记失败原因，下次自动用 `std`，界面写明；用户可以清掉再试。
- 不算失败、只提醒的两种：等了 90 秒以上没到桌面、用户自己停掉的；到桌面以后 App 突然没了的（可能是显卡出错，也可能只是被系统杀掉，这台会跳过一次自动开机）。界面上给「改用兼容图形」。
- 渲染器每个 App 进程只起一次，开着 std 时改成直通要「关机并重开」App，虚拟机里点重启不行。
- 客户机里打印的 PASS 不能自动打开直通，只能由用户手动打开。
