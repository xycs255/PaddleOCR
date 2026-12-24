# Turnip（客户机里的 Vulkan 驱动）

设计见 [`docs/gpu-turnip.md`](../../docs/gpu-turnip.md) §5、§6。

- `build.sh`：下载 Mesa 26.2.8 原始包、核对校验和、打补丁、编出 `android/.work/turnip/libvulkan_vm.so`，再编 `gpu-hello`。已经有源码包就 `MESA_TARBALL=<路径>`。
- `check.sh`：云端自检（补丁里两块逻辑的单元测试，`gpu-hello` 在 lavapipe 上跑，加错误注入）。
- `patches/0001`：gralloc 后端 `u_gralloc_vm`。原厂 ranchu 句柄 → `/dev/vmbuf` → dma-buf。客户机的 BGRA_8888 缓冲在宿主那边是 RGBA，所以要的时候在编号上加记号 `0x40000000`，由渲染器显示时把红蓝换回来（`gfx/vmbuf_server.h` 的 `kVmbufCbBgra`，两边要一起改）。
- `patches/0002`：kgsl 后端的错误修正，主要是同步对象的合并和等待。逻辑挪进 `tu_kgsl_sync.h`，好在电脑上测。
- `patches/0003`：库名。
- `patches/0004`：多片的 A8xx 默认不走分块渲染。A830 + kgsl 上整屏窗口会被切成 32 像素的竖条、下半屏错位，原因还没找到；代价是内存带宽和耗电多一些。`tiles.gmem` 在主力机上报 `info=clean`，没能重现那种错位，所以不能凭它去掉；要用真的界面填 `gmem` 开机，画面正常才行。`tiles.matrix` 是为重现它加的，还没在手机上跑过。
- `patches/0005`：上游给 A830 的两处修正（wave128 的私有内存要两倍；直接画到内存时，退化的带索引图元会让 GPU 出错）。升级 Mesa 时看看上游带了没有（`791d6d0fafe9`、`e9532f4a05d0`）。
- `patches/0006`：MSRTSS 没有按需显存时用普通显存。以前每次都失败，用 OpenGL 画的界面会缺抗锯齿的内容。
- `patches/0007`：设备丢失时说原因（哪个调用、错误码、复位状态）。虚拟机里会出现在控制台上：`kgslpt: note of pid …`。
- `patches/0008`：查分块渲染错位用的调试选项（下面第二张表），全部默认关着，不填就和以前一样。没有一个在手机上证实过。找到有用的那个，改成默认打开，再删掉其余的。

出问题时先试的开关（`gpu-hello --tu-debug 选项`；安卓里是属性 `debug.mesa.tu.debug`，逗号分隔）：

| 选项 | 关掉什么 | 什么时候试 |
| --- | --- | --- |
| `noubwc` | 压缩格式 | 花屏、方块、画完再采样不对 |
| `sysmem` | 分块渲染（直接画到内存） | 缺块、卡死。多片的 A8xx（A830 在内）补丁已经默认这样 |
| `gmem` | 直接画到内存（强制分块渲染，比默认优先） | 只用来测分块渲染好没好；`gpu-hello` 的 `tiles.gmem`、`tiles.matrix` 自己会测 |
| `nolrz` | 低分辨率深度剔除 | 三维内容缺面 |
| `flushall,syncdraw` | 缓存和绘制的并行 | 偶发的旧内容；很慢，只用来定位 |
| `startup` | 无（打印启动信息） | 看认出来的芯片 |

查分块渲染错位（补丁 0008，都要和 `gmem` 一起填，比如 `gmem,rpnote`）。`gpu-hello` 的 `tiles.matrix` 会自己逐个试，它说哪个有用（`fix=`），再拿 `gmem,<那个词>` 开真的界面看：

| 选项 | 作用 |
| --- | --- |
| `rplog` | 每个渲染通道一行日志：走没走分块、几块、怎么摆、有哪些附件 |
| `rpnote` | 同上，只说要分几块的，每种一次、每个进程最多三种；虚拟机里还写到控制台：`kgslpt: note of pid …: rp mode=gmem …`，摘要的「内核错误现场」最后会列出来（不是出错） |
| `resolvecntl` | 每一块都写 `RB_RESOLVE_GMEM_BUFFER_CNTL` = 0（`FULL_IN_GMEM` 关）。上游从来不写它 |
| `resolvedim` | 写上游从来不写的另外三个写回用的寄存器：分块大小、分区、`CNTL_4` |
| `foveat0` | 注视点渲染的分块偏移清零，上游平时也不写 |
| `rewindow` | 写回之前再写一次窗口偏移 |
| `storesync` | 等这一块写回完，再画下一块 |
| `plainstore` | 写回时不顺便清屏 |
| `resolvefull` | 反过来：故意把 `FULL_IN_GMEM` 打开，看像不像那种错位。**画面会坏**，只给测试用 |

`rplog` 一行的 `att=`：Vulkan 格式号 `x` 采样数，然后三个字母：`l` 线性 / `t` 铺块 / `u` 压缩；`c` 清 / `l` 读回 / `-` 不管；`s` 写回 / `-` 不写。
