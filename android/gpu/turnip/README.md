# Turnip（客户机里的 Vulkan 驱动）

设计见 [`docs/gpu-turnip.md`](../../docs/gpu-turnip.md) §5、§6。

- `build.sh`：下载 Mesa 26.2.8 原始包、核对校验和、打补丁、编出 `android/.work/turnip/libvulkan_vm.so`，再编 `gpu-hello`。已经有源码包就 `MESA_TARBALL=<路径>`。
- `check.sh`：云端自检（补丁里两块逻辑的单元测试，`gpu-hello` 在 lavapipe 上跑，加错误注入）。
- `patches/0001`：gralloc 后端 `u_gralloc_vm`。原厂 ranchu 句柄 → `/dev/vmbuf` → dma-buf。客户机的 BGRA_8888 缓冲在宿主那边是 RGBA，所以要的时候在编号上加记号 `0x40000000`，由渲染器显示时把红蓝换回来（`gfx/vmbuf_server.h` 的 `kVmbufCbBgra`，两边要一起改）。
- `patches/0002`：kgsl 后端的错误修正，主要是同步对象的合并和等待。逻辑挪进 `tu_kgsl_sync.h`，好在电脑上测。
- `patches/0003`：库名。
- `patches/0004`：多片的 A8xx 默认不走分块渲染，**不能去掉**。A830 + kgsl 上整屏窗口会被切成 32 像素的竖条、下半屏错位，原因还没找到；代价是内存带宽和耗电多一些。`tiles.gmem` 在主力机上报 `info=clean`，没能重现那种错位，所以不能凭它去掉；要用真的界面填 `gmem` 开机，画面正常才行。`tiles.matrix` 是为重现它加的，v169 在主力机上跑过，18 格全对，也没重现出来。
- `patches/0005`：上游给 A830 的两处修正（wave128 的私有内存要两倍；直接画到内存时，退化的带索引图元会让 GPU 出错）。升级 Mesa 时看看上游带了没有（`791d6d0fafe9`、`e9532f4a05d0`）。
- `patches/0006`：MSRTSS 没有按需显存时用普通显存。以前每次都失败，用 OpenGL 画的界面会缺抗锯齿的内容。
- `patches/0007`：设备丢失时说原因（哪个调用、错误码、复位状态）。虚拟机里会出现在控制台上：`kgslpt: note of pid …`。
- `patches/0008`：查分块渲染错位用的调试选项（下面第二张表），全部默认关着，不填就和以前一样。没有一个在手机上证实过。`resolvecntl` 从 0009 起分块时总是做；其余的等对照做完再删。
- `patches/0009`：多片的 A8xx 走分块时，每一块（和选可见图元那一遍）之前往 `RB_RESOLVE_GMEM_BUFFER_CNTL` 写 0，不用再填 `resolvecntl`。**默认走不走分块没变**：A830 也仍是直接画到内存。
  - 直接画到内存的通道里不写，所以留空或填 `sysmem` 时发出去的命令和没有 0009 时一样（读源码得出的，没有比过命令流）。填 `gmem,resolvecntl` 时和以前也一样。
  - **看过什么**，都是主力机（A830，`chip_id` 0x44050001，1296x2852），都打开了「界面用 Vulkan 画」（`hwui=skiavk`，默认是关的）：
    1. v169 填 `gmem` 加全部修法和 `rpnote`，82 秒：没有错位。通道的样子是这一次记下的：每个两块，每块 1344x1440，有整张清了重画的、只重画一条的、压缩的。
    2. v169 只填 `gmem,resolvecntl`，198 秒、滑 87 次：没有错位、没有显卡报错、没有崩溃。这一次没有记通道，局部重画和压缩的图也在里面是按同样的界面推的。
    3. v170 填 `gmem,resolvecntl`：没有错位，但**个别字偶尔花掉**。原因没查到，分块渲染最可疑，没有证实。
  - **所以 A830 没有改成默认分块**，等三样：用 `sysmem` 对照过花字；界面走 OpenGL（「界面用 Vulkan 画」关着）也看过，v136 的错位在两种界面下都有；`gpu-hello` 有了画小字形图的格（现在的格都不画字）。
  - **不能说死就是这一位修好了错位**：v136（已经带着 0005）单独填 `gmem` 开真的界面是错的，但那时屏幕是 1080x2376、每块 1152x1216，后来内核、渲染器和屏幕大小也都变过，单独 `gmem` 没有再试。要对照就填 `gmem,noresolvecntl` 开一次真的界面。
  - 0009 本身没在手机上跑过。

出问题时先试的开关（`gpu-hello --tu-debug 选项`；安卓里是属性 `debug.mesa.tu.debug`，逗号分隔）：

| 选项 | 关掉什么 | 什么时候试 |
| --- | --- | --- |
| `noubwc` | 压缩格式 | 花屏、方块、画完再采样不对 |
| `sysmem` | 分块渲染（直接画到内存） | 错位、缺块、花字、卡死。多片的 A8xx（A830 在内）默认就是它，填了是为了确认、和 `gmem` 对照。比 `gmem` 优先 |
| `gmem` | 直接画到内存（强制分块渲染，比默认优先） | 只用来测分块渲染好没好；`gpu-hello` 的 `tiles.gmem`、`tiles.matrix` 自己会测 |
| `nolrz` | 低分辨率深度剔除 | 三维内容缺面 |
| `flushall,syncdraw` | 缓存和绘制的并行 | 偶发的旧内容；很慢，只用来定位 |
| `startup` | 无（打印启动信息） | 看认出来的芯片 |

查分块渲染错位（补丁 0008、0009，都要和 `gmem` 一起填，比如 `gmem,rpnote`）。`gpu-hello` 的 `tiles.matrix` 会自己逐个试，它说哪个有用（`fix=`），再拿 `gmem,<那个词>` 开真的界面看：

| 选项 | 作用 |
| --- | --- |
| `rplog` | 每个渲染通道一行日志：走没走分块、几块、怎么摆、有哪些附件 |
| `rpnote` | 同上，只说要分几块的，每种一次、每个进程最多三种；虚拟机里还写到控制台：`kgslpt: note of pid …: rp mode=gmem …`，摘要的「内核错误现场」最后会列出来（不是出错） |
| `resolvecntl` | 每一块、每个直接画到内存的通道都写 `RB_RESOLVE_GMEM_BUFFER_CNTL` = 0（`FULL_IN_GMEM` 关）。上游从来不写它。多片的 A8xx 从 0009 起分块时总是写，`gmem,resolvecntl` 照样能用 |
| `noresolvecntl` | 不写它，和 `resolvecntl` 一起填时也不写。只用来对照，**画面可能错位**。寄存器里可能还留着别人写的值，所以画对了不说明这个写没用 |
| `resolvedim` | 写上游从来不写的另外三个写回用的寄存器：分块大小、分区、`CNTL_4` |
| `foveat0` | 注视点渲染的分块偏移清零，上游平时也不写 |
| `rewindow` | 写回之前再写一次窗口偏移 |
| `storesync` | 等这一块写回完，再画下一块 |
| `plainstore` | 写回时不顺便清屏 |
| `resolvefull` | 反过来：故意把 `FULL_IN_GMEM` 打开，看像不像那种错位。**画面会坏**，只给测试用 |

`rplog` 一行的 `att=`：Vulkan 格式号 `x` 采样数，然后三个字母：`l` 线性 / `t` 铺块 / `u` 压缩；`c` 清 / `l` 读回 / `-` 不管；`s` 写回 / `-` 不写。

## 多片的 A8xx 什么时候可以默认分块

现在一个都没放开。要放开就在 `use_sysmem_rendering()` 里按 `chip_id`（虚拟机日志里 `vinit: GPU 直通：ok chip=…` 那个数）一次只加一个，不按系列。那台手机上都看过才加：

1. 「GPU 直通测试」全过，`tiles.matrix` 是 `info=clean`。这只是门槛：A830 错位的那一版 `tiles.gmem` 也是 clean，`tiles.matrix` 从来没重现过那种错位，也不画字。
2. 填 `gmem` 用真的界面开机，界面用 Vulkan 画和不用**各一次**，滑动、开应用、看字，用够久：没有错位，没有花字，没有显卡报错（`kgslpt: hosterr`、`kgslpt: lost`），没有崩溃。另一次加上 `rpnote`，确认真的有要分两块以上的通道。
3. 看画面的是人，不是日志：日志里看不出错位和花字。

放开时让能分块的都分块，别交给驱动自己挑（autotune）：它会把两种画法混着用（少于 5 次绘制的一律不分块，其余按估的带宽），混着用对不对、快不快都没量过。
`check.sh` 第 2.5 步（`test/gmem-default-test.cc`）写着「多片的 A8xx 默认都不分块」，要一起改。升级 Mesa 后重做第 2 条。
