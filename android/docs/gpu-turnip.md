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

只做 D2（Turnip）。D1（搬手机原厂库）和 R1 留作 D2 在真机上失败时的后备，v134 不做。（D1 后来做成了可选的试验，见 `gpu-adreno.md`；默认还是 Turnip。）

只在同址模式（`cohost=all`）可用。默认关，每台虚拟机单独开。

## 2. 启动参数

| 参数 | 谁读 | 含义 |
|---|---|---|
| `kgslpt=1` | 内核 | 开 `/dev/kgsl-3d0`、`/dev/dma_heap/system`，并保留设备地址窗口（§3.4） |
| `vmbuf=<unix 路径>` | 内核 | 渲染器的缓冲服务；有它才注册 `/dev/vmbuf` |
| `kgslpt_mem_mb=<n>` | 内核 | 全局显存上限，默认 2048 |
| `vm.gpu=turnip` | vinit | 把 Turnip 盖到 `/vendor/lib64/hw/vulkan.ranchu.so` |
| `vm.gpu.selftest=only` | vinit | 不开安卓，只跑 GPU 自检后关机 |
| `vm.gpu.glyph=毫秒` | vinit | 和上一行一起：`gpu-hello` 不测别的，只把字形图和离屏层画这么久（最多 600000） |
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
- 客户机的驱动可以往 `/dev/kgsl-3d0` 写一行字，控制台上是 `kgslpt: note of pid …`。每个 open 最多 4 行，全部 10 秒最多 8 行。Turnip 用它说明设备为什么丢失，填了 `rpnote` 时还说怎么画、怎么传图（自己隔 1.5 秒写一行，每行新开一次设备，每个进程最多 16 行）；写回会写到窗口缓冲外面、改走了准确那条路的，不填也说一行（v183，`st path=exact`）。手机自己的 kgsl 没有 `write()`，写了只会得到 `EINVAL`。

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
- 补丁：`u_gralloc_vm`（认 ranchu 的 `cb_handle_30`，经 `/dev/vmbuf` 换成 dma-buf）；kgsl 同步对象合并和等待的错误修正。v136 加了 0004–0007，v140 加了 0008，v171 加了 0009，见 `gpu/turnip/README.md`。
- **多写一个寄存器（v171，补丁 0009）**：强制分块（`gmem`）时，多片的 A8xx 每一块之前往 `RB_RESOLVE_GMEM_BUFFER_CNTL` 写 0。那时默认画法没变：v170 填 `gmem,resolvecntl` 有人看到花字，原因没查到；而且只看过「界面用 Vulkan 画」的。证据、要看过什么才放开，都在 `gpu/turnip/README.md`。
- **写回漏掉小块，查到原因了（v175 查到，v176 补丁 0017 改，v176 在手机上验过）**：强制分块时，写回会偶尔漏掉清屏以后没画到过的 32x8 小块，留着上一帧，手机上不开虚拟机也这样。v175 在手机上看到，坏的时候 `RB_RESOLVE_CNTL_4`（0x88f0）都是 1，好的都是 0；故意写 1，163 帧全坏。上游从来不写它，1 是别的程序留下的。0017 在每一块开头、写回之前各写一次 0，`nocntl4` 退回。v175 猜的 `RB_RESOLVE_CR_CNTL`（0x8816，补丁 0016）不是原因，写 1 留着只为值固定。直接画到内存时两个都不写。
- **抢占回来也写那三个寄存器，加上上游修过的几个错（v181，补丁 0019–0025，没在手机上跑过）**：厂商系统偶尔花屏，原因没查实；读代码看到写回用的三个寄存器在画到一半被抢占时没人恢复。`noresume` 退回。每个补丁是什么、依据是什么，见 `gpu/turnip/README.md`。
- **只上传一次的图（v182，补丁 0026，没在手机上跑过）**：v181 的截图里花的是系统圆角那层（`ScreenDecorOverlay`，1296×330）左上角的圆角图，坏块在 x=330、y=330 处切断，同一个缓冲里右上角是好的。它上传一次、画一次，坏了就一直挂着。走的是 `CP_BLIT` 上传、屏障、采样，不经过分块写回，所以 0019 管不到。哪一步丢的没查到。0026 只给 `chip_id` 0x44050001：只有 `TRANSFER_SRC`、`TRANSFER_DST`、`SAMPLED` 用途的图不开 UBWC；渲染通道以外清 UCHE 以前先等，并且总是带上 `CP_CCHE_INVALIDATE`；上传完马上发 `CCU_CLEAN_COLOR`；上传了没人读就要换成分块画的，先等。`olduploads` 退回。依据和代价见 `gpu/turnip/README.md`。
- **写回不写到窗口缓冲外面（v183，补丁 0027，没在手机上跑过）**：0026 以后还剩的花块，是圆角图显存开头的 0x1b40 字节，行距 5376，正是 1296×330 那个线性窗口的。BLIT 事件按 16×4 写回，Turnip 靠 `fdl6_layout_image()` 给最后一级多留的行兜着；窗口的缓冲从 `/dev/vmbuf` 来，只凑到 4 KB，330 行写成 332 行就落进 kgsl 排在后面的下一个对象，不报错。第 331 行末尾不写的 192 字节对应圆角图 x 4–15、y 4–7，截图上正好只有这一格是好的。0027 比较写回的末尾和 BO 的大小，超出的当「不对齐」走 `store_cp_blit`（解析也是它；3D 只用来存每个采样点）。只给 `chip_id` 0x44050001，`oldstores` 退回。读回（`BLIT_EVENT_LOAD`）仍按 4 行取整，只读不写。0026 没查到的那一步就是这里，它的几样不是原因，留着。
- **A830 默认分块（v177，补丁 0018）**：只有 `chip_id` 0x44050001，别的多片 A8xx 仍不分。这台的「分块画」选「关」，或者「驱动调试选项」填 `sysmem`，退回不分块。数和还没看过的在 `gpu/turnip/README.md` 的 0018。
- **多片的 A8xx 默认不走分块渲染（v136，补丁 0004；A830 从 v177 起例外）**：主力机上带直通开机，画面在 OpenGL 和 Vulkan 两种界面下都错位，`TU_DEBUG=sysmem` 后都正常。从截图量出来：分块是 1152×1216，竖着两块，下面一块（从第 1216 行起）贴到了第 0 行，盖住上面一块；同时 32 像素的竖条三条一组转了一格：第 k 条显示的是第 `3*(k/3) + {1,2,0}[k%3]` 条。这正好是「第二块写回内存时不知道自己的偏移，按第 0 行的分片次序取」的样子；只分一块的窗口（状态栏、导航栏）没事。写回时为什么没有偏移，没查到；填 `gmem,resolvecntl` 时没再看到这种错位，是不是那个写的功劳没有对照过。条件是 A8xx 而且 `tile_align_w > 32`（多片）；`TU_DEBUG=gmem` 优先于它，留给测试用。
- **按需显存（补丁 0006）**：kgsl 转发层不提供稀疏的虚拟缓冲，`GPUOBJ_ALLOC` 带这个标志会回 `EINVAL`。每个用 GPU 的进程启动时探测一次，被拒绝一次是正常的；0006 之前，MSRTSS 的每个颜色临时缓冲都会再被拒绝一次。
- 产物 `libvulkan_vm.so`，随 APK 的 jniLibs 走；同时放进客户机。

## 6. `gpu-hello`
同一份源码编一个动态 bionic 程序，手机上由 App 直接跑，虚拟机里由 vinit 用 `/system/bin/bootstrap/linker64` 跑。参数：`gpu-hello <libvulkan.so 路径> [--vmbuf] [--frames N] [--no-gmem] [--matrix-ms 毫秒] [--other 库]`。

输出行（两边一样）：`GPU <步骤> PASS|FAIL|SKIP <键=值…>`，末行 `GPU done pass=<n> fail=<n> skip=<n>`。步骤：`load instance device info clear triangle compute fence syncmerge stress tiles tiles.gmem tiles.matrix tiles.texels`，有 `--vmbuf` 时在 `tiles.gmem` 前面加 `cb.import cb.render cb.check`（渲染到测试缓冲，再让宿主按 CPU 读出来算 CRC 对账）。

`tiles`：整屏线性图，每个像素的颜色就是自己的坐标，清屏画一遍、留着内容再画两遍（其中一遍渲染区域不对齐），逐个像素核对，连着 4 帧（Turnip 要看过前面几帧才会自己挑分块渲染）。不对时写：`strip` 条宽、`period` 隔几条重复一次、`move1..3=dx:dy` 错位最多的三种（这里显示的内容本来在 x+dx, y+dy）、`n1..3` 各多少像素、`rows` 坏的行范围、`first` 第一个坏像素的 x、`blank` 认不出来的、`layer` 位置对但盖错层的。

`tiles.gmem`：最后另起一个进程，用 `TU_DEBUG=gmem` 强制分块渲染再测一遍。驱动平时可以不走分块，所以这行只报情况，不算失败：`PASS info=clean`、`SKIP info=corrupt …`（字段同上）、`SKIP info=failed step=…`、`SKIP info=hang`。

`tiles.texels`（`gpu-hello/texels.h`，v173）：对照表不画字，这一步画字形图和离屏的透明层，见 `gpu/turnip/README.md` 的「字形图和离屏层」。同样只报情况；默认 2 秒（`--glyph-ms`），对照表用剩的不到 2 秒就少画些，两样合起来不超过 4.5 秒。`--glyph-only` 只跑它，App 的「字形图三分钟」用这个（手机 90 秒，虚拟机 60 秒），虚拟机里由内核参数 `vm.gpu.glyph=毫秒` 打开。这样跑时（v176）查的是补丁 0017 有没有用：先故意把 0x88f0 留成 1，没改过的（`nocntl4`）和改过的轮着画，再让改过的照平时画一会，找别的原因；没在手机上跑过。坏了当场查的 `tiles.hitN` 几行也在那一节。

`--speed-only`（`gpu-hello/speed.h`，v176）：别的都不做，只量分块和不分块各要多久，App 的「分块快不快」用这个，只在手机上跑。见 `gpu/turnip/README.md` 的「分块和不分块谁快」。

查「GPU 出错被吞」的两处（v174，内核补丁 0201、0202，没在手机上跑过）：`/proc/kgslpt` 的 `kgslpt: hostfaults looks=N faults=N no=N` 是向手机问过几次、一共报了几次错、手机不答时的错误号；`fence` 行末尾的 `broken=N` 是坏掉的手机文件描述符有几个（以前当成已经画完）。这个计数包不包括普通缺页没核对过，**没涨不等于没出错**。

`tiles.matrix`（`gpu-hello/matrix.h`）：`tiles.gmem` 重现不了真界面上的错位，所以再用 `TU_DEBUG=gmem,rplog` 画一张对照表，每格只比 `base`（1080×2376 线性图，清屏、画满、写回）多一样东西。同样只报情况，不算失败。总共不超过 4.5 秒（`--matrix-ms`）；一格卡死或崩溃，杀掉它的进程，从下一格接着来，三次以后不再试。

| 格 | 多了什么 |
| --- | --- |
| `proof` | 不写回内存。内存里原来的内容还在（`store=skipped`）= 真的画在分块内存里；`info=sysmem store=written` = 没走分块，下面都不算数 |
| `default` | 不强制分块，由驱动自己挑，就是装出去的样子：真界面的大小（1296×2852，A830 上 1x2 块，每块 1344×1440），三张图轮着连续提交。`info=sysmem` = 这块芯片默认不分块，不算错；多片的 A8xx 除了 A830（补丁 0018）都是这样 |
| `ui` | 真界面的大小，清屏、画满、写回 |
| `part` | 真界面的大小，只重画 `96:2520+1104x152`，全在第二块里：读回、画、写回，别处要原样留着。画错时最多坏两条，`bad` 很小 |
| `ubwc` | 1344×2880，不是线性图，驱动会压缩；抄出来核对（写 `at=ubwc`）。没压缩（比如选项里有 `noubwc`）写 `skip reason=not_ubwc` |
| `tall` | 高 2400（`base` 是 2376，1080 宽时真界面的高度） |
| `load`、`dontcare` | 开头读回原来的内容；不管原来的内容 |
| `clearatt` | 中途 `vkCmdClearAttachments` |
| `burst` | 三张图轮着连续提交，中间不等；看到画错就不再往下画 |
| `s8`、`s8keep`、`d24s8` | 带模板；模板也写回；带深度模板 |
| `msaa`、`blend`、`tex` | 四倍采样再解析；混合；先离屏画一张再采样，离屏那张抄出来也核对（写 `at=tex` 的就是它错了；只有它不是线性图） |
| `pre`、`second` | 前面有清图、上传、小图渲染；二级命令缓冲 |
| `mixed` | `dontcare`、`s8`、`clearatt`、`blend`、`second`、`tex`、`pre`、`burst` 一起上，最像真界面，所以紧跟着 `base` 跑 |
| `vmbuf` | 画进宿主的缓冲（只在有 `--vmbuf` 时） |
| `twin`、`other` | 同时有另一个进程在画：同一个驱动；手机原厂的 `libvulkan.so`（虚拟机里没有，`reason=vm`）。`frames=自己/对方` |
| `old` | 对照：和 `ui` 只差一样：`noresolvecntl`，不做补丁 0009 的那个写。画错 = 那个写真的有用；画对了不说明没用（寄存器里可能还留着上一格写的 0）。不计入结论 |
| `full` | 反过来试：`resolvefull` 故意把「整张都在分块内存里」那一位设成 1，看是不是就成了截图的样子。不计入结论 |

每格一行：`GPU tiles.<格> PASS info=clean bins=1x2 frames=3 ms=…` 或 `SKIP info=corrupt|sysmem|hang|crash|failed|skip …`。`bins` 是驱动自己说的（几列 x 几行，补丁 0008 的 `rplog`），每块的大小和 `base` 不一样时另写 `tile=`（按驱动的算法算，A830 上 `d24s8` 是 1x3，`msaa` 是 1x5，没在手机上看过）。只分了一块的写 `skip reason=one_bin`，说明不了第二块。画错时写 `bad` 坏了多少像素、`rows`、错位最多的一种 `move`、没人写过或认不出来的 `blank`，以及 `sig`：

- `store0`：就是截图那个样子，每一块都写回到了第一块的位置，竖条也按第 0 行的分片次序乱了。只看认得出坐标的像素：第一块以下没人写，`blank` 占一多半是正常的；没有 `blank` = 下面那块本身是对的。
- `row0`：也是低了整数块，但竖条的次序不是那种。块高是 96 的倍数时（`msaa` 的 480，真界面大小的 1440）两种分不出来，写 `store0`。
- `other`：别的样子。

有画错的：拿最简单的一个（第一个画错的；是 `mixed` 或 `default` 而且后面只多一样东西的格也有画错的，就用那一格），先原样再跑一次（`tiles.again`；它要是好了，说明时有时无，后面修法的结果不能信），再逐个开补丁 0008 里默认关着的修法重画，最可疑的 `resolvecntl` 最先（v171 起多片的 A8xx 分块时总是做，这一项等于原样再跑，多写的只有不分块的通道）。`tiles.fix.<修法> PASS info=clean cell=<格>` 就是它修好了。改寄存器的修法之后还不带它再跑一次：`after=corrupt` = 每次都得写；`after=clean` = 寄存器里原来留着别人的值，写过一次就好了，这时后面的修法怎么试都是好的，不再试（`reason=cured`）。

用户填的 `resolvecntl`、`noresolvecntl`、`resolvefull` 在这张表里不算，由各格自己定，不然两格对照就不是对照了；别的选项照带。

时间（v169 时 18 格在主力机上 1.0–1.5 秒，v171 多了 5 格）：平常的格用到 60% 就不再开新的，这样最后一格才画错时，`again`、`resolvecntl` 和它的复查也还来得及（这三样 92% 以前都可以开始，别的修法 78%）。已经有画错的，45% 就停（正跑着的最多到 55%）；画错的那一格自己就慢的，按它花的时间再早点停。

最后一行 `GPU tiles.matrix PASS|SKIP info=… mode=gmem|sysmem|unknown ok=<对的>/<跑了的> ms=…`，后面这些没有就不写：

| 键 | 意思 |
| --- | --- |
| `def` | `default` 那一格的结果：`clean`、`sysmem`（默认不分块）、`corrupt`（也算进 `bad`）…… |
| `old`、`full` | 两格对照的结果：`store0` 就是像截图 |
| `again`、`sig` | 原样再跑的结果；画错的格里第一个认得出样子的（`store0` 或 `row0`），都认不出就不写 |
| `bad`、`err` | 画错的格；卡死、崩溃、没跑成、单单它没走分块的格 |
| `left` | 没跑的格（没时间、卡死太多次、缺东西）。虚拟机里的 `other` 本来就不跑，不算 |
| `fix`、`untried` | 有用的修法；没试成的修法。`fix=none` = 试过的都没用，还要看有没有 `untried`；`fix=untested` = 一个都没试 |

`info=clean` 只在每一格都跑了、都对时才写；没有画错的但有没跑的写 `partial`。名单太长时截断，结尾是 `+还剩几个`。`unknown` = 没走成分块的证据也没有（旧驱动没有 `rplog`）。App 里只有这一行算一项；摘要字数不够时先保它，再是有用的修法、画错的格，然后才是内核一行行列的计数。

## 7. App
- 每台虚拟机的 `gpuMode`：`std`（默认，gfxstream）、`turnip`。
- 开发者选项「GPU 直通测试」一键：先在手机上跑 `gpu-hello`（不开虚拟机），再开一次只跑自检的同址虚拟机，结果合成一段放进摘要「==GPU 直通==」。
- 回退：直通开机没到桌面，或图形服务在开机前崩溃 2 次以上，标记失败原因，下次自动用 `std`，界面写明；用户可以清掉再试。
- 到桌面以后（v180）：5 分钟里图形服务自己崩 3 次，或系统界面停在画图的库里 3 次，也记下原因，App 重启一次换成 `std`。
- 厂商系统（v180 起能选）：没开成自动换 `std` 再开一次；直通在这台上还没到过桌面的（`gpu-reached`），先怪直通，10 分钟没到而且 3 分钟没动也自动换，等了 90 秒以上自己停掉的算没成；「自己试」时用 `std`。系统里没有 `/system/lib64/libEGL_angle.so`、又是安卓 15 以上的，vinit 用 vendor 那份 ANGLE 顶上 `emulation` 的名字（`gpu_angle`），没有就报 `noangle`。
- 不算失败、只提醒的两种（厂商系统头一次的看上一条）：等了 90 秒以上没到桌面、用户自己停掉的；到桌面以后 App 突然没了的（可能是显卡出错，也可能只是被系统杀掉，这台会跳过一次自动开机）。界面上给「改用兼容图形」。
- 渲染器每个 App 进程只起一次，开着 std 时改成直通要「关机并重开」App，虚拟机里点重启不行。
- 客户机里打印的 PASS 不能自动打开直通，只能由用户手动打开。
