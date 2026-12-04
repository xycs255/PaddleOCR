# 第 2 步：在用户态内核里启动 Android

目标：Android 14（arm64）不带图形界面，启动到 init → servicemanager → zygote → system_server。

## 组成

| 文件 | 作用 |
|---|---|
| `kernel/android.config` | 在 UML arm64 默认配置上加的选项：4K 页、binder、SELinux、cgroup v1、命名空间、userfaultfd、eBPF、netfilter…… |
| `kernel/build.sh` | 编译内核：`glibc`（云端 QEMU 测试）或 `bionic`（手机） |
| `tools/lpunpack.py` | 从模拟器镜像的 super 分区里拆出 system、vendor、product、system_ext、system_dlkm |
| `vinit/vinit.c` | 第一阶段启动程序：挂载各个分区（每个分区一个 ubd 磁盘），准备 /dev、/proc、/sys，换掉 vendor 的 fstab，交给 `/system/bin/init selinux_setup` |
| `tools/qemu-test.sh` | 云端测试：arm64 QEMU 模拟机里跑 UML 内核，启动安卓，记录日志 |

内核补丁在 `../bench/uml/patches/`（两边共用）。

内核命令行里的 `vm.prop.<名字>=<值>` 由 vinit 追加到 vendor 的 build.prop（不改镜像），用于按运行环境调属性。
云端测试脚本会定时通过控制台 shell 打印服务状态和崩溃日志（`==探针==`）。

## 镜像

用 Android SDK 的 `system-images;android-34;default;arm64-v8a`（userdebug、只有 64 位）。
原版 `fstab.ranchu` 要求 /data 做元数据加密（需要主线内核没有的 dm-default-key），所以 vinit 换成不加密的 fstab。

## 进度

| 阶段 | 状态 |
|---|---|
| 第一阶段（vinit）挂载分区、换 fstab | ✅ |
| SELinux 策略加载（permissive） | ✅ |
| init 第二阶段、ueventd、apexd 引导、linkerconfig | ✅ |
| `SetMmapRndBits`：UML 缺 `vm.mmap_rnd_bits`，init 直接重启 | 已修（补丁 0002） |
| cgroup v1 的 memory、cpuset 控制器 | 已修（`MEMCG_V1`、`SMP` + `CPUSETS`） |
| servicemanager、logd、vold、keystore2，/data 挂载 | ✅ |
| bpfloader：UML 没有 BPF JIT，缺 `bpf_jit_enable`，init 直接重启 | 已修（补丁 0003；程序走解释器） |
| apexd：/data 里的 APEX（含 ART）要 dm-verity | 已加 `BLK_DEV_DM`、`DM_VERITY`；云端模拟太慢，用 `vm.prop.apexd.config.dm_create.timeout` 放宽 |
| zygote 启动（之前因 ART 没激活退出） | 验证中 |
| system_server | 未到 |
