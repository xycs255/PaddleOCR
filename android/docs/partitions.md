# 底层分区：metadata、misc、frp

真手机上有几十个分区，虚拟机以前只有系统、`userdata` 和 `init_boot`。v183 补了三个有用的。**没在手机上跑过**，只在电脑上用循环设备真的挂过、用假内核跑过 App 那半。

| 分区 | 大小 | 谁用 | 以前 |
| --- | --- | --- | --- |
| metadata | 64 MB，ext4 | aconfig 的开关、vold、apexd、系统更新的进度；KernelSU 也在这里放开机脚本 | 内存盘，每次开机都是空的 |
| misc | 1 MB | 系统给引导程序留话（`bootloader_message`）：要进恢复模式、要清空数据 | 没有，系统写不进去只报错 |
| frp | 512 KB | `PersistentDataBlockService`：OEM 解锁开关、防盗数据 | 没有，`ro.frp.pst` 是空的，这个服务不起来。**v183.1 起又是这样**，盘里只留着位置：没有功能要它，v183 给了以后安卓 17 进不了系统（见下面） |

都是空的起步，里面只有这台虚拟机自己写的东西。没有从任何真手机上拿来的内容，也不放证书、密钥。

## 1. 在哪

每台一个稀疏文件 `vms/vmN/parts.img`，68 MB，刚建好时实际占不到 200 KB。里面一张 GPT，三个分区都按 1 MB 对齐。它是最后一块盘，`vm.disks` 里叫 `parts`。

| 哪一半 | 文件 |
| --- | --- |
| 建、核对、删、看 misc | `Parts.java` |
| 带不带、什么时候删 | `VmEngine` 的 `partsBoot`、`partsEnded` |
| 空白 metadata 的 ext4 | `assets/metadata.bin`，由 `android/tools/mkmetadata.sh` 做，`--check` 核对 |
| 挂载、链接、权限、属性 | `android/vinit/parts.h` |
| SELinux 严格时的标签 | `sel.h` 里调的 `parts_contexts()` |
| 内核放宽到 20 块盘 | `bench/uml/patches/0222` |

空白的 ext4 是事先做好的，根目录的标签 `u:object_r:metadata_file:s0` 已经写在里面。App 里没有 mkfs，也不在虚拟机里格式化。分区表内容是定死的，核对时整段比较。

## 2. 什么时候带

默认带。这些时候不带：

- 安全模式。命令行和以前一字不差。
- 开关关着（开发者选项「底层分区」），或者附加内核参数里有 `vm.parts=0`（只给 App 看，不传给内核）。
- 自动恢复去掉了它；厂商系统头一次带着没开成（`MakerExtras`）。
- 自己试的那几次、GPU 自检那次。
- 建不成：手机没空间、文件写不进去。

**有一次没带，就把 `parts.img` 删掉**，下次带的时候是空的（GPU 自检那次不碰 /data，不删）。它和 /data 是一起往前走的：安卓 15 起防盗密钥一半在 frp、一半在 `/data/system/frp_secret`，/data 往前走了、frp 还是旧的，系统会当成被偷了，把机主锁在外面。两边都没有、或者 frp 是空的，都没事：源码里 `enforceChecksumValidity()` 见到空的就格式化成默认密钥，`automaticallyDeactivateFrpIfPossible()` 最后会拿默认密钥试（源码查实，AOSP main）。

## 3. 坏了怎么办

哪一步都不许拦开机，退回去就是以前的样子：/metadata 用内存盘，没有另外两个。

1. 开机前 App 核对分区表、metadata 的超级块和「内核发现过有错」那一位。分区表不对就全部重建；只有 metadata 坏就重建它和 misc，frp 留着。
2. vinit 再看一遍，挂之前、挂之后各看一次。不行就打 `VMPARTS FAIL <原因>`，这次用内存盘；停了以后 App 把文件删掉，下次重建。
3. 带着它开不到桌面：自动恢复原样再开一次，还不行就先不带它（`BootDoctor.Remedy.PARTS`，不占三次的次数），同时文件被删，里面留下的东西一起清了。系统自检没过时，只有 `vold`、`apexd` 没过才怪它。
4. 它出的 `EXT4-fs error (device ubdh1)` 不算 /data 坏了（`BootVerdict` 看盘名后面有没有数字）。

metadata 用 `data=journal,commit=1,errors=remount-ro` 挂：App 随时会被手机杀掉，这样断在哪里都能接着用；出了错变只读，不会让内核停下。

每次开机 vinit 还清掉做到一半的事：`/metadata/vold/checkpoint`、`ota/`、`gsi/`、`apex/` 里的东西。以前是内存盘，这些本来就留不到下一次；我们的 /data 没有检查点，也没有另一份系统可换，留着的话系统会照它去回滚、去合并。`aconfig/`、`vold/` 里别的、`ksu/` 都留着。

厂商系统自己就要 15、16 块盘，再加这块会超过原来的上限 16，所以要带补丁 0222 的内核。内核没重编的话第 17 块盘内核不收（源码查实），vinit 找不到它，照上面第 2 条用内存盘，接着开机。

## 4. 虚拟机要清空数据

以前系统里点「清除所有数据」，App 只会说「没有照做」。安卓 15 起系统在重启之前就把密钥全删了（`RecoverySystemService.deleteSecrets()`，源码查实；14 的初版没有），不照做的话那份 /data 多半也打不开了（推断）。

现在虚拟机重启时 App 看 misc 里留的话，看完就清掉，在日志里写一行：

- `--wipe_data` 而且原因是 `MainClearConfirm`（安卓 9 以前叫 `MasterClearConfirm`）：是用户在「设置」里点了、又确认过的。照做，和灵卓里的「恢复出厂」一样，然后接着开机。**快照不动。**
- 别的都不照做：系统的救援程序要清的、策略要清的、/data 挂不上要清的、装更新包、进 fastboot。和以前一样停下说明，或者当普通重启。

厂商系统的「设置」用别的原因字样时认不出来，照旧不做。

## 5. 换 /data 的时候

| 做什么 | parts.img |
| --- | --- |
| 拍快照、恢复快照 | 跟着 /data 一起；校验不对的不换上去，当没有 |
| 恢复以前拍的、里面没有它的快照 | 删掉现在的，下次开机建空的 |
| 恢复前留一份现在的 | 一起留 |
| 复制一台 | 一起拷 |
| 导出备份 | 不带。导入以后第一次开机建空的。带了的话旧版 App 会打不开这份备份，而里面没有用户的东西 |
| 恢复出厂、换系统、/data 没了重新建 | 删掉 |
| 清除锁屏密码后开机（密钥丢了） | 删掉：frp 里可能记着照旧密钥算的锁屏凭据 |
| 删除这台 | 整个目录都删 |

vinit 另外守一道：`userdata` 还没格式化过的，frp、misc 清零，metadata 清空。

占用空间算在这台里（整个目录加起来，不用另外写）。

## 6. 系统里看到的

- `/dev/block/by-name/{metadata,misc}` 指到 `/dev/block/ubdXN`，只有 root 能碰。
- **frp 不给**（没有节点、没有 `ro.frp.pst`）。v183 给过：节点是 vinit 先建的，标签是 `tmpfs`；安卓 17 自己的规则不许 init 把它改成 `frp_block_device`（`relabelto`），严格模式下 system_server 打不开，`PersistentDataBlockService` 等 10 秒超时，系统服务崩掉重来，一直循环（真机日志 2027-01-02）。以后要给，让 ueventd 自己建这个节点，它建的时候标签就是对的；而且先清零，那时盘里的是旧的。
- fstab 多一行 `/misc emmc`。**不加** `keydirectory=`、`checkpoint=`：那是换加密方式、换挂载方式，已有的 /data 会打不开。
- 一加的系统每挂一次盘就往 `/mnt/vendor/oplusreserve` 记一行，没有这个目录就一直报错。给了一个空目录，在内存里。

App 自己不读 frp，「跳过开机引导」见到里面有东西照旧不做（`SkipGuide`），账号锁不绕过。

## 7. 没有补的

- `boot`、`vbmeta`、`dtbo`、`super`：不接进虚拟机。v188 起导入厂商包时会把包里的这些分区（连同 modem、dsp、xbl 等固件、vendor、odm、`*_dlkm`）留在系统目录的 `more/` 里，只是留着：不挂、不当设备、不写到真机。放了假的，系统更新、检查引导的程序会当真。引导锁的状态照实报，没有因为这几个分区改过。
- `persist`、`devinfo`、`reserve_exp1` 等厂商分区：里面是出厂时写的校准和证书，刷机包里没有，没有就是没有。
- 包里的 vendor、odm 也不挂：里面的驱动要真硬件，底座用自己的。系统会去读的纯配置单独取，现在只有相机那一组，放到 `/odm/etc/camera`（`RomGive.java`、`rom.h` 的 `give`）。
- 谷歌认证的密钥：这里不涉及。

v188 又照日志从后果往回查了一遍（一加、Flyme、原版 14 到 17），没有再加分区：

- `reserve1`、`hybridswap`、`reserve_exp1`、`/mnt/oplus/op2`：查不到就走，没有人等，没有人因此崩【日志】。给假的块设备，系统会当真去用【推断】。
- minidumpreader 找的 `minidump` 分区：不造。它崩是因为等一个没有的服务，换成空文件就不等了（不随「精简厂商系统」开关）。
- `/system_dlkm` 里的 `zram.ko`：内核里已经编进去了，装不上没有影响。
- 原版的 `/cache` 只读，开机有几条报错：安卓自己把下载缓存指到了 `/data/cache`【镜像，安卓 14】，不用补。

## 8. 核对

```
android/vinit/parts-test.sh                 # 要 root。真的挂，再把 parts.h 故意改坏七处
android/tools/mkmetadata.sh --check         # 空白 ext4 重做一遍，逐字节比
./gradlew :app:testDebugUnitTest --tests '*.PartsTest' --tests '*.PartsEngineTest' --tests '*.SnapshotStoreTest'
```

日志里看：`底层分区：新建`、`vinit: VMPARTS on metadata=ubdh1 …`、「这次带没带」那行；诊断摘要的「启动信息」里都有。

没核对过的：真机上内核认不认这张分区表（`CONFIG_EFI_PARTITION=y` 是查过的，代码没跑过）、各版本安卓和厂商系统拿到真的 /metadata 以后会不会做以前不做的事、KernelSU 放在 `/metadata/ksu` 的脚本。
