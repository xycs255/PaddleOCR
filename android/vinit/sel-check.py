#!/usr/bin/env python3
"""拿编好的策略逐条问「放行还是拒绝」（内核用的同一套算法，约束也算在内）。用法：sel-check.py 策略文件 [sel-test.sh 导出的目录]

第一组：我们自己的部件要用的，真机日志里被拒过的那些，加了规则和标签以后要放行。
第二组：真机上不行的，照样不行。每条都写明是谁、碰什么；类型在这个安卓版本里没有的跳过。
"""
import os
import re
import sys

sys.path.insert(0, "/usr/lib/python3/dist-packages")
import selinux.audit2why as why  # noqa: E402

APP, PRIV = "s0:c95,c256,c512,c768", "s0:c512,c768"
UNTRUSTED = ["untrusted_app", "untrusted_app_34", "untrusted_app_32", "untrusted_app_30", "untrusted_app_29", "untrusted_app_27",
             "untrusted_app_25", "ephemeral_app", "isolated_app", "isolated_compute_app"]
APPS = UNTRUSTED + ["untrusted_app_28", "platform_app", "priv_app", "system_app", "gmscore_app", "mediaprovider_app", "mediaprovider", "permissioncontroller_app",
                    "sdk_sandbox_34", "sdk_sandbox_next", "radio", "bluetooth", "nfc", "network_stack", "secure_element", "shared_relro", "runas_app"]
RW = "read write getattr map"
SHM = "tmpfs appdomain_tmpfs system_server_tmpfs audioserver_tmpfs mediaserver_tmpfs mediaextractor_tmpfs cameraserver_tmpfs surfaceflinger_tmpfs"

ALLOW = [
    # 谁, 碰什么, 类别, 权限, 说明
    ("init", "vm_cover", "file", "read open getattr map execute", "init 读换过的 rc、fstab、属性，跑 vmsel"),
    ("init", "vm_ctl", "process", "transition", "init 起控制台"),
    ("servicemanager hwservicemanager", "vm_ctl", "dir", "search", "控制台的 cmd、service"),
    ("servicemanager hwservicemanager", "vm_ctl", "process", "getattr", "控制台的 cmd、service"),
    ("system_server", "vm_ctl", "binder", "call transfer", "装 APK、cmd 的回话"),
    ("system_server", "vm_ctl", "fd", "use", "装 APK、cmd 的输出"),
    ("system_server surfaceflinger logd netd platform_app system_app", "vm_ctl", "fifo_file", "write", "dumpsys、logcat 的输出"),
    ("system_server", "vm_hostfs", "file", "read write getattr", "从共用目录装 APK、cmd 的输出写进去"),
    ("vm_hostfs", "vm_hostfs", "filesystem", "associate", "共用目录里建文件"),
    ("audioserver mediaswcodec mediacodec mediaserver hal_audio_default hal_sensors_default system_server surfaceflinger cameraserver", SHM, "file", RW, "共享内存：声音、解码、传感器、相机"),
    ("platform_app priv_app untrusted_app isolated_app", SHM, "file", "read write map", "共享内存：应用自己的 AudioTrack、解码"),
    ("platform_app priv_app system_app untrusted_app untrusted_app_34 surfaceflinger bootanim system_server", "gpu_device", "chr_file", "open read write ioctl map", "GPU 直通的设备"),
    ("platform_app priv_app system_app untrusted_app untrusted_app_34 surfaceflinger bootanim system_server", "same_process_hal_file", "file", "open read getattr map execute", "GPU 直通的驱动"),
    ("hal_graphics_composer_default hal_graphics_allocator_default", "gpu_device", "chr_file", "open read write ioctl map", "送显、分显存"),
    ("mediacodec", "qemu_device", "chr_file", "open read write ioctl map getattr", "视频硬件解码：goldfish 的解码服务和图形缓冲用同一个设备"),
    ("fsck", "userdata_block_device", "blk_file", "open read write ioctl", "开机检查数据分区"),
    ("e2fs", "userdata_block_device", "blk_file", "open read write ioctl", "第一次开机格式化"),
    ("apexd", "loop_control_device", "chr_file", "open read write ioctl", "挂 APEX"),
    ("bpfloader", "bpfloader_exec", "file", "entrypoint execute read map", "补空的 BPF 表"),
    ("init", "bpfloader_exec", "file", "execute read open", "补空的 BPF 表、改属性的 romsoc"),
    ("ueventd", "ram_device", "blk_file", "getattr setattr relabelfrom relabelto", "压缩内存的 zram0：标签改对以后 ueventd 才管得了"),
    ("lmkd", "proc_swaps", "file", "read open getattr", "厂商的 lmkd 找 zram0"),
    ("system_server zygote untrusted_app platform_app", "soc_prop", "file", "read open getattr map", "romsoc 改过的属性照样读得到"),
    ("system_server", "system_prop", "file", "read open getattr map", "厂商留在 persist.sys. 的开关：读不到就等于没设"),
    ("init zygote system_server", "vendor_overlay_file", "file", "read open getattr map", "叠到 /product/overlay 的资源包"),
    ("ueventd vold servicemanager hwservicemanager", "vendor_configs_file", "file", "open read getattr", "换过的 fstab、清单"),
    ("mediaextractor mediacodec", "vendor_configs_file", "file", "open read getattr", "媒体沙箱的规则"),
    ("shell", "system_file", "file", "open read", "mkshrc"),
    ("init system_server zygote", "system_file", "file", "read open getattr map", "标准布局的厂商系统：换过的 product/etc/build.prop、etc/sysconfig 里添的组件名单"),
    ("system_server", "system_file", "dir", "read open search getattr", "标准布局的厂商系统：另搭的 etc/sysconfig 目录"),
    ("netd", "sysfs_net", "file", "open write", "网卡的 mtu"),
    ("system_app platform_app radio system_server zygote", "system_file", "dir", "search getattr", "用空的代替的 my_*"),
    ("untrusted_app priv_app network_stack", "dnsproxyd_socket", "sock_file", "write", "厂商 netd 的查询口"),
    ("init", "hal_vibrator_default", "process", "transition", "起换过的振动服务（.rc 里写明了域）"),
    ("init", "tmpfs rootfs", "filesystem", "unmount", "振动服务起不来时揭掉（sel.h 叠的一层、vinit 盖的一层），换回样品"),
    ("hal_vibrator_default", "hal_vibrator_default_exec", "file", "entrypoint execute open read map", "换过的振动服务"),
    ("hal_vibrator_default", "qemu_device", "chr_file", "open read write", "振动服务连 App"),
    ("hal_vibrator_default", "system_server", "binder", "call", "振完了告诉系统"),
    ("hal_vibrator_default", "vendor_configs_file", "dir", "search getattr watch", "看着厂商放波形文件的目录（hapfile.h）"),
    ("system_server platform_app system_app priv_app untrusted_app", "vendor_configs_file", "dir", "search open read getattr", "打开那个目录里的名字：不许的话内核就不会告诉振动服务"),
    ("vendor_configs_file", "tmpfs", "filesystem", "associate", "开着机往那个目录里添名字：新的跟着目录的标签"),
    ("system_server", "vm_vendor_service", "service_manager", "add find", "厂商框架自己注册的服务"),
    # 标准布局留着指纹功能：连不上 App 那头它就又空转了
    ("hal_fingerprint_default", "qemu_device", "chr_file", "open read write", "指纹 HAL 连 App"),
    # 底层分区（parts.h）
    ("system_server", "frp_block_device", "blk_file", "open read write ioctl getattr", "OEM 解锁开关和防盗数据"),
    ("uncrypt init", "misc_block_device", "blk_file", "open write", "给引导程序留话"),
    ("init vold apexd", "metadata_file", "dir", "search", "进 /metadata"),
    # 安全密钥服务和门卫（tee.h）
    ("init", "hal_keymint_default hal_gatekeeper_default", "process", "transition", "起换过的两个服务（.rc 里写明了域）"),
    ("hal_keymint_default", "hal_keymint_default_exec", "file", "entrypoint execute open read map", "换过的 keymint"),
    ("hal_gatekeeper_default", "hal_gatekeeper_default_exec", "file", "entrypoint execute open read map", "换过的门卫"),
    ("hal_keymint_default hal_gatekeeper_default", "vm_keys", "file", "open read getattr", "读这台自己的密钥"),
    ("hal_keymint_default hal_gatekeeper_default", "vm_keys", "dir", "search", "读这台自己的密钥"),
    ("hal_keymint_default", "vendor_file", "file", "open read getattr map execute", "加载换过的两个库"),
    ("hal_gatekeeper_default", "vendor_data_file", "file", "create open read write getattr", "记输错的次数"),
    ("hal_gatekeeper_default", "vendor_data_file", "dir", "search write add_name", "记输错的次数"),
    ("hal_gatekeeper_default", "proc_random", "file", "open read", "这次开机的编号（boot_id）"),
    ("hal_gatekeeper_default", "hal_gatekeeper_service", "service_manager", "add", "门卫登记（安卓 14 起）"),
    ("gatekeeperd", "hal_gatekeeper_service", "service_manager", "find", "系统找门卫（安卓 14 起）"),
    ("gatekeeperd", "hal_gatekeeper_default", "binder", "call", "系统问门卫"),
    ("hal_fingerprint_default", "hal_fingerprint_service", "service_manager", "add", "指纹 HAL 登记"),
    ("system_server", "hal_fingerprint_service", "service_manager", "find", "指纹服务找 HAL"),
    ("system_server", "hal_fingerprint_default", "binder", "call", "指纹服务问录过没有"),
    ("system_server", "fingerprint_service", "service_manager", "add", "登记指纹服务"),
    # 标准布局留着蓝牙功能：关着它的 vm-btoff、vm-btset 走控制台的域；声明是盖过的，系统服务要读得到
    ("init", "shell_exec", "file", "read open getattr map execute", "init 起 vm-btoff、vm-btset、vm-appback"),
    ("system_server", "vendor_configs_file", "file", "open read getattr map", "盖过的功能声明"),
    ("system_server", "bluetooth_manager_service", "service_manager", "add", "登记蓝牙管理服务"),
]
DENY = [
    (" ".join(APPS) + " shell system_server keystore gatekeeperd zygote", "vm_keys", "file", "open", "这台自己的密钥：只有那两个服务读"),
    (UNTRUSTED + ["shell", "platform_app", "priv_app", "system_app", "radio", "mediaserver", "cameraserver"], "vm_hostfs", "file", "open read write execute", "读写和手机共用的目录"),
    (UNTRUSTED + ["shell", "platform_app", "priv_app", "system_app"], "vm_hostfs", "dir", "search open read write add_name", "进和手机共用的目录"),
    (["system_server"], "vm_hostfs", "file", "open execute", "自己打开共用目录里的文件"),
    (UNTRUSTED + ["shell", "platform_app", "priv_app", "system_app"], "vm_cover", "file", "open read write", "vinit 换过、还没改标签的文件"),
    (UNTRUSTED, "vm_ctl", "process", "transition dyntransition ptrace signal sigkill getattr", "进控制台的域、碰它的进程"),
    (UNTRUSTED, "vm_ctl", "binder", "call transfer", "直接找控制台说话"),
    (UNTRUSTED, "vm_ctl", "unix_stream_socket", "connectto read write", "连控制台的 socket"),
    (UNTRUSTED, "vm_ctl", "fifo_file", "read write", "控制台的管道"),
    (UNTRUSTED, "vm_ctl", "dir file", "search open read", "控制台在 /proc 里的东西"),
    (["shell", "system_server", "zygote", "adbd", "system_app"], "vm_ctl", "process", "transition dyntransition", "除了 init 都进不了控制台的域"),
    (UNTRUSTED + ["audioserver", "shell"], "tmpfs", "file", "open execute", "打开 tmpfs 上的文件（共享内存只能用交过来的）"),
    # 应用从 zygote 继承来的 JIT 代码：能写就能改掉别的应用共用的代码
    (APPS + ["shell", "system_server", "webview_zygote", "app_zygote", "mediaserver", "cameraserver", "surfaceflinger"], "zygote_tmpfs", "file", "write append open", "写 zygote 的 JIT 代码"),
    (APPS + ["shell", "system_server"], "webview_zygote_tmpfs app_zygote_tmpfs", "file", "write append open map execute", "写 WebView、应用自己的 zygote 的 JIT 代码"),
    (APPS + ["shell"], "system_server_startup_tmpfs", "file", "read write append open", "碰 system_server 的 JIT 代码"),
    (UNTRUSTED, "artd_tmpfs dumpstate_tmpfs perfetto_tmpfs crosvm_tmpfs traced_probes_tmpfs viewcompiler_tmpfs", "file", "read write", "没有依据要交给应用的共享内存"),
    (UNTRUSTED, "userdata_block_device boot_block_device block_device", "blk_file", "open read write", "磁盘"),
    (UNTRUSTED, "frp_block_device misc_block_device metadata_block_device", "blk_file", "open read write", "底层分区"),
    (UNTRUSTED, "loop_control_device", "chr_file", "open read write", "loop 设备"),
    (UNTRUSTED, "vendor_configs_file", "file", "write", "改 vendor 的配置"),
    (UNTRUSTED + ["shell", "system_server", "system_app", "platform_app", "priv_app", "hal_vibrator_default"], "vendor_configs_file", "dir", "write add_name create", "往放波形文件的目录里添东西（那一处没有挂成只读。App 学到新名字是控制台去添的，那个域是宽容的，拦不住也不用拦）"),
    (["init", "shell", "system_server"], "vendor_configs_file", "file", "write", "改盖过的功能声明（蓝牙的退路走 vm_ctl，就是因为 init 写不了）"),
    (UNTRUSTED + ["shell", "system_app", "platform_app", "priv_app", "system_server"], "system_file", "file", "write append unlink", "改换过的 product/etc/build.prop、组件名单"),
    (UNTRUSTED, "selinuxfs", "file", "write", "改 SELinux 的状态"),
    (UNTRUSTED, "vm_vendor_service", "service_manager", "add find", "厂商框架的服务"),
    (UNTRUSTED, "hal_fingerprint_service", "service_manager", "add find", "绕过系统直接找指纹 HAL"),
    (UNTRUSTED, "postinstall_mnt_dir", "dir", "search", "/postinstall"),
    (["shell", "untrusted_app"], "kernel", "system", "syslog_read", "内核日志"),
    (["shell"], "shell", "capability", "sys_admin sys_ptrace dac_override", "shell 没有多出来的权限"),
    (["shell"], "system_data_file", "dir", "write add_name", "shell 改系统数据"),
    (["shell"], "vm_ctl", "process", "sigkill ptrace", "shell 碰控制台"),
    (UNTRUSTED + ["shell", "system_server", "zygote", "bpfloader", "system_app"], "soc_prop", "file", "write", "改属性的共享内存（romsoc 走 vm_ctl，就是因为 bpfloader 写不了）"),
    (["kernel"], "vendor_overlay_file", "file", "open", "叠加的底下按「挂它的人」查：放开了的话 sel_overlays() 就不用重挂"),
    (UNTRUSTED, "proc_swaps", "file", "read open", "交换区的用量"),
    (["lmkd"], "proc_swaps", "file", "write", "改 /proc/swaps"),
    (UNTRUSTED + ["shell"], "ram_device", "blk_file", "open read write", "压缩内存的 zram0"),
]

# 补上 hwservicemanager 的系统才多查的（第三个参数 hidl）：标签都是 14 原版镜像里带来的，域的规则是这个系统自己的
HIDL = [
    ("init", "hwservicemanager", "process", "transition noatsecure", "起它，并且认 LD_LIBRARY_PATH"),
    ("hwservicemanager", "hwservicemanager_exec", "file", "entrypoint read map execute", "它的程序"),
    ("hwservicemanager", "system_lib_file", "dir", "search", "它自己那份库的目录"),
    ("hwservicemanager", "system_lib_file", "file", "open read map execute getattr", "它自己那份库"),
    ("hwservicemanager", "system_lib_file", "lnk_file", "read", "里面指到 bionic 的链接"),
    ("hwservicemanager", "system_file", "dir", "search", "/system_ext/bin"),
    ("hwservicemanager", "hwservice_contexts_file", "file", "open read map getattr", "服务和标签的表"),
    ("hwservicemanager", "hwbinder_device", "chr_file", "open read write map ioctl", "/dev/hwbinder"),
]


# 厂商系统只记录不拦的域（sel_soft.h）：这些一个都不能在里面，那些一定要在。应用和 shell 自己进得去的域也算
SOFT_NEVER = set(APPS) | {"shell", "runas", "app_zygote", "webview_zygote", "crash_dump", "simpleperf", "simpleperf_app_runner", "perfetto", "virtualizationmanager", "crosvm", "incident"}
SOFT_ALWAYS = {"init", "zygote", "system_server", "surfaceflinger", "servicemanager", "hwservicemanager", "vold", "apexd", "ueventd", "installd", "audioserver", "cameraserver",
               "keystore", "lmkd", "netd", "vendor_init", "hal_graphics_composer_default", "hal_keymint_default", "hal_vibrator_default"}


def soft_bad(out):
    """「只记录不拦」的名单里不该有的、该有没有的。没有这一段（不是厂商系统）是空的"""
    text = open(os.path.join(out, "vendor/etc/selinux/vendor_sepolicy.cil"), errors="replace").read()
    soft = set(re.findall(r"^\(optional vm_soft_\w+ \(typepermissive ([\w.-]+)\)\)$", text, re.M))
    plat = open(os.path.join(out, "system/etc/selinux/plat_sepolicy.cil"), errors="replace").read()
    app = re.search(r"^\(typeattributeset appdomain \(([^()]*)\)", plat, re.M)
    never = (SOFT_NEVER | set(app[1].split())) if app else SOFT_NEVER
    if not soft:
        return []
    # 能查没有名字的服务的系统应用：装的应用、隔离进程、沙盒、shell 不能在里面，系统自带的几个一定要在
    sysapp = set(re.findall(r"^\(optional vm_sysapp_\d+ \(typeattributeset vm_sysapp \(([\w.-]+)\)\)\)$", text, re.M))
    user = {"shell", "ephemeral_app"} | {t for a in ("untrusted_app_all", "isolated_app_all", "sdk_sandbox_all") for m in re.findall(rf"^\(typeattributeset {a} \(([^()]*)\)", plat, re.M) for t in m.split()}
    bad = [f"{t} 不能查没有名字的服务" for t in sorted(t for t in sysapp if t in user or "sandbox" in t)] + [f"{t} 应该能查没有名字的服务" for t in sorted({"system_app", "platform_app", "priv_app", "radio"} - sysapp)]
    for s, t, c, p, want in [(s, t, c, "find", s in ("radio", "system_app")) for s in ("radio", "system_app", "untrusted_app", "isolated_app", "shell") for t, c in (("default_android_service", "service_manager"), ("default_android_hwservice", "hwservice_manager"))] + [
            (s, t, "property_service", "set", s == "system_app") for s in ("system_app", "platform_app", "untrusted_app", "shell") for t in ("default_prop", "system_lmk_prop")]:
        if (why.analyze(f"u:r:{s}:{ctx(s)}", f"u:object_r:{t}:s0", c, [p])[0] == why.ALLOW) != want:
            bad.append(f"要{'放行' if want else '拒绝'}：{s} {t} {c} {p}")
    return bad + [f"{t} 不能只记录" for t in sorted(soft & never)] + [f"{t} 应该只记录" for t in sorted(SOFT_ALWAYS - soft)]


def ctx(t):
    level = APP if t.startswith("untrusted") or t == "ephemeral_app" or t.startswith("isolated") else PRIV if t in ("priv_app", "platform_app") else "s0"
    return level


def main():
    pol, out = sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None
    sys.stderr.flush()
    null = os.open("/dev/null", os.O_WRONLY)   # libsepol 遇到没有的类型会往 stderr 写一堆
    os.dup2(null, 2)
    why.init(pol)
    procs = {"process", "binder", "fd", "fifo_file", "unix_stream_socket", "capability"}
    fails, counts = [], {}
    for want, rows in (("放行", ALLOW + (HIDL if sys.argv[3:] == ["hidl"] else [])), ("拒绝", DENY)):
        n = skipped = 0
        for srcs, tgts, classes, perms, note in rows:
            hit = 0
            for s in srcs.split() if isinstance(srcs, str) else srcs:
                for t in tgts.split():
                    sc = f"u:{'object_r' if s in ('vm_hostfs', 'vendor_configs_file') else 'r'}:{s}:{ctx(s)}"
                    subj = t in ("vm_ctl", "shell", "kernel", "hal_vibrator_default", "hal_keymint_default", "hal_gatekeeper_default", "hwservicemanager")
                    tc = f"u:{'r' if subj else 'object_r'}:{t}:{APP if t == 'appdomain_tmpfs' else 's0'}"
                    if s == t and classes in procs:
                        tc = sc
                    for c in classes.split():
                        for p in perms.split():
                            r = why.analyze(sc, tc, c, [p])[0]
                            if r in (why.BADSCON, why.BADTCON, why.BADPERM):   # 这个版本没有，或者这一类没有这个权限
                                skipped += 1
                                continue
                            n += 1
                            hit += 1
                            good = r == why.ALLOW if want == "放行" else r in (why.TERULE, why.CONSTRAINT, why.DONTAUDIT)
                            if not good:
                                fails.append(f"要{want}：{s} {t} {c} {p}（{note}），问到的是 {r}")
            if not hit:
                # 整条都跳过说明名字写错了，或者这个版本真没有：打出来看
                print(f"  --   没查到：{note}（{tgts}）")
        counts[want] = (n, skipped)
    if out:
        fails += soft_bad(out)
        # 我们写的标签里用到的类型都要有：没有的话改标签会失败
        types = set()
        for f in ("vendor/etc/selinux/vendor_file_contexts", "vendor/etc/selinux/vendor_service_contexts"):
            p = os.path.join(out, f)
            if os.path.exists(p):
                text = open(p, errors="replace").read()
                i = text.find("# 虚拟安卓")
                if i < 0:
                    fails.append(f"{f} 里没有我们那一段")
                types |= set(re.findall(r"u:object_r:(\w+):s0", text[i:]))
        for t in sorted(types):
            if why.analyze("u:r:init:s0", f"u:object_r:{t}:s0", "file", ["read"])[0] == why.BADTCON:
                fails.append(f"标签用了没有的类型 {t}")
        counts["标签类型"] = (len(types), 0)
    for f in fails:
        print("  FAIL " + f)
    print("  %s 逐条查：%s" % ("FAIL" if fails else "ok  ", "，".join(f"{k} {a} 条" + (f"（跳过 {b}）" if b else "") for k, (a, b) in counts.items())))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
