# Turnip（客户机里的 Vulkan 驱动）

设计见 [`docs/gpu-turnip.md`](../../docs/gpu-turnip.md) §5、§6。

- `build.sh`：下载 Mesa 26.2.8 原始包、核对校验和、打补丁、编出 `android/.work/turnip/libvulkan_vm.so`，再编 `gpu-hello`。已经有源码包就 `MESA_TARBALL=<路径>`。
- `check.sh`：云端自检（补丁里两块逻辑的单元测试，`gpu-hello` 在 lavapipe 上跑，加错误注入）。
- `patches/0001`：gralloc 后端 `u_gralloc_vm`。原厂 ranchu 句柄 → `/dev/vmbuf` → dma-buf。客户机的 BGRA_8888 缓冲在宿主那边是 RGBA，所以要的时候在编号上加记号 `0x40000000`，由渲染器显示时把红蓝换回来（`gfx/vmbuf_server.h` 的 `kVmbufCbBgra`，两边要一起改）。
- `patches/0002`：kgsl 后端的错误修正，主要是同步对象的合并和等待。逻辑挪进 `tu_kgsl_sync.h`，好在电脑上测。
- `patches/0003`：库名。

出问题时先试的开关（`gpu-hello --tu-debug 选项`；安卓里是属性 `debug.mesa.tu.debug`，逗号分隔）：

| 选项 | 关掉什么 | 什么时候试 |
| --- | --- | --- |
| `noubwc` | 压缩格式 | 花屏、方块、画完再采样不对 |
| `sysmem` | 分块渲染（直接画到内存） | 缺块、卡死 |
| `nolrz` | 低分辨率深度剔除 | 三维内容缺面 |
| `flushall,syncdraw` | 缓存和绘制的并行 | 偶发的旧内容；很慢，只用来定位 |
| `startup` | 无（打印启动信息） | 看认出来的芯片 |
