#!/usr/bin/env python3
"""生成 vm.cil：严格模式下接在 vendor_sepolicy.cil 后面的规则。用法：python3 -I gen.py > vm.cil；python3 -I gen.py 29 > vm29.cil

为什么要生成：各个安卓版本的类型名不一样，CIL 里提到一个没有的名字整份策略就编不过、开不了机。
所以每条规则各自包进 (optional …)，名字没有时只少这一条。类别和权限的名字从安卓 10 起没有变过，不用包。

原则（真机上要拒绝的，这里也拒绝）：
- 先给对的标签（见 sel.h 的标签单子和 vm_contexts），标签对了原来的规则就够用，不加规则；
- 不给 shell、untrusted_app、isolated_app 这些系统自己的域加单独的规则。只有一处会多给它们东西：第 4 节，
  别的域交到手上的共享内存能读写（真机上走 ashmem，本来就能），名单要窄，应用从 zygote 继承来的那几种不能在里面；
- 加的 allow 不能碰到系统策略里的 neverallow（sel-test.sh 用不带 -N 的 secilc 查）。
"""
import sys

S0 = "((s0) (s0))"
out, n = [], 0


def say(s):
    out.append(s)


def opt(rule):
    global n
    n += 1
    say(f"(optional vm_o{n} {rule})")


say("; 虚拟安卓：严格模式的规则。由 android/vinit/sel/gen.py 生成，不要手改。")

say("""
; ---- 1. vm_ctl：App 的控制台和它跑的东西（文件互传、剪贴板、日志收集、装 KernelSU……） ----
; 和 AOSP 给 userdebug 的 su 一样，是单个宽容的域：它本来就是虚拟机的主人从 App 里敲的 root 命令，要什么都能做。
; 只有 init 能进这个域，应用进不来。下面只写「别的域回话给它」要的，不给应用。
(type vm_ctl)
(roletype object_r vm_ctl)
(typeattributeset domain (vm_ctl))
(typeattributeset mlstrustedsubject (vm_ctl))
(typepermissive vm_ctl)
(optional vm_core (typeattributeset coredomain (vm_ctl)))
(allow init vm_ctl (process (transition)))
(dontaudit init vm_ctl (process (noatsecure siginh rlimitinh)))""")

# 会回话给控制台的系统服务。应用里只有系统自带的几类（剪贴板、设置这些），普通应用和隔离进程不在里面。
# installd、vold 不在里面：系统策略不许它们主动往外发 binder 调用（neverallow），它们也只回 system_server 的话
TALK = """init system_server servicemanager hwservicemanager vndservicemanager surfaceflinger audioserver mediaserver
cameraserver mediaextractor mediametrics mediadrmserver mediaswcodec drmserver netd logd lmkd keystore gpuservice
gatekeeperd statsd incidentd dumpstate storaged tombstoned crash_dump traced heapprofd apexd artd dex2oat profman dexoptanalyzer
bpfloader network_stack bluetooth nfc radio system_app platform_app priv_app zygote adbd shell su update_engine credstore wificond
idmap ueventd vendor_init hal_audio_server hal_sensors_server hal_graphics_composer_server hal_graphics_allocator_server hal_health_server
hal_camera_server hal_power_server hal_light_server hal_vibrator_server hal_gnss_server hal_wifi_server hal_telephony_server hal_drm_server
hal_keymint_server hal_keymaster_server hal_gatekeeper_server hal_thermal_server hal_usb_server hal_bluetooth_server""".split()
say("(typeattribute vm_talk)")
for t in TALK:
    opt(f"(typeattributeset vm_talk ({t}))")
say("""(allow vm_talk vm_ctl (fd (use)))
(allow vm_talk vm_ctl (fifo_file (ioctl read write getattr append)))
(allow vm_talk vm_ctl (unix_stream_socket (ioctl read write getattr getopt shutdown)))
(allow vm_talk vm_ctl (process (sigchld)))
(allow vm_talk vm_ctl (binder (call transfer)))""")
for t in "servicemanager hwservicemanager vndservicemanager keystore".split():   # 认调用的人是哪个域
    opt(f"(allow {t} vm_ctl (dir (search)))")
    opt(f"(allow {t} vm_ctl (file (read open getattr)))")
    opt(f"(allow {t} vm_ctl (process (getattr)))")

say(f"""
; ---- 2. vm_hostfs：和 App 共用的目录（文件互传、日志、截图），挂在 /mnt/vmshare、/mnt/vendor/vmlog ----
; 原来没有标签（unlabeled）。现在有自己的类型，普通应用没有任何规则，读不到。
; system_server 只能读写别人已经打开、交给它的文件（装 APK、cmd 的输出），自己不能打开。
(type vm_hostfs)
(roletype object_r vm_hostfs)
(typeattributeset fs_type (vm_hostfs))
(genfscon hostfs "/" (u object_r vm_hostfs {S0}))
(allow vm_hostfs vm_hostfs (filesystem (associate)))
(allow system_server vm_hostfs (file (read write append getattr)))""")

say("""
; ---- 3. vm_cover：vinit 换过的文件（/vendor/etc/fstab.*、几个 rc、权限表……） ----
; 副本是策略加载前建在 tmpfs 里的，加载时会变成 tmpfs，谁都读不了。这条转换只对「策略加载前就在的文件」起作用。
; init 读完 rc 后马上（early-init 最前面）用 vm_ctl 跑 vmsel，按被盖住的原文件把标签还原，之后就和真机一样了。
(type vm_cover)
(roletype object_r vm_cover)
(typeattributeset file_type (vm_cover))
(typeattributeset exec_type (vm_cover))
(typetransition kernel tmpfs file vm_cover)
(allow init vm_cover (file (read open getattr map lock ioctl execute)))
(dontaudit kernel vm_cover (file (read open getattr map relabelfrom)))""")

say("""
; ---- 4. 共享内存 ----
; 真机的共享内存走 /dev/ashmem，策略让每个域都能读写交到手上的（ashmem_device，不许打开）。我们的内核没有 ashmem，走 memfd，
; 标签成了建它的域的 xxx_tmpfs。这里只给会把共享内存交给别人的几个域：一样没有 open，也没有 execute，只能用别人交过来的。
; zygote、webview_zygote、app_zygote、system_server_startup 的不能进来：那是 JIT 的代码，应用一出生手上就有它的映射，
; 系统策略只许读。让应用能写，就能改掉 zygote 和别的应用共用的代码（系统策略没给它写 neverallow，查不出来，靠 sel-check.py 查）。
(typeattribute vm_shm)
(typeattributeset vm_shm (tmpfs))""")
# 日志里真被拒过的：tmpfs、appdomain、system_server、audioserver（给 mediaswcodec、传感器、声音、system_server）。
# 其余四个按它们平时的做法加的（用 IMemory 把缓冲交给应用和别的媒体服务），日志里还没见过。加新的先要有拒绝的记录
SHM = "appdomain system_server audioserver mediaserver mediaextractor cameraserver surfaceflinger".split()
for t in SHM:
    opt(f"(typeattributeset vm_shm ({t}_tmpfs))")
say("""; 这四个域系统策略写明了不许写别的文件（neverallow），照旧
(typeattribute vm_shm_user)
(typeattributeset vm_shm_user (and (domain) (not (logd logpersist recovery_persist recovery_refresh))))
(allow vm_shm_user vm_shm (file (ioctl read write getattr lock append map)))""")
# 应用和服务的 MLS 类别不一样（应用的共享内存交给服务、服务的交给应用），ashmem_device 是「可信」的东西所以不拦，这里一样
say("(typeattributeset mlstrustedobject (tmpfs))")
for t in SHM:
    opt(f"(typeattributeset mlstrustedobject ({t}_tmpfs))")

say(f"""
; ---- 5. 我们自己的设备 ----
; 网卡（UML 的 vector）在 sysfs 里的目录，netd 要改 mtu
(genfscon sysfs "/devices/platform/uml-vector.0/net" (u object_r sysfs_net {S0}))""")
# init 把标签改对之前（old_dev 建的 loop 节点）；ueventd 换别的节点时也会碰到
opt("(allow ueventd tmpfs (chr_file (getattr relabelfrom)))")

say("""
; ---- 厂商系统：system_server 自己要注册、标签却写在原厂 vendor 里的服务（vm_service_contexts） ----
(type vm_vendor_service)
(roletype object_r vm_vendor_service)
(typeattributeset service_manager_type (vm_vendor_service))
(allow system_server vm_vendor_service (service_manager (add find)))""")

say("""
; ---- 压缩内存（zram.h） ----
; 厂商改过的 lmkd 从 /proc/swaps 里找 zram0，原厂的规则写在 vendor 里，我们的 vendor 没有。只读，里面只有大小和用量""")
opt("(allow lmkd proc_swaps (file (read open getattr)))")

say("""
; ---- 安全密钥服务和门卫（tee.h） ----
; /dev/vmkeys 里是这台自己的密钥，只有这两个服务读；门卫还要把输错的次数记在 /data/vendor/vmgk
(type vm_keys)
(roletype object_r vm_keys)
(typeattributeset file_type (vm_keys))""")
for t in "hal_keymint_default hal_gatekeeper_default".split():
    opt(f"(allow {t} vm_keys (dir (search getattr)))")
    opt(f"(allow {t} vm_keys (file (read open getattr)))")
opt("(allow hal_gatekeeper_default vendor_data_file (dir (search getattr write add_name)))")
opt("(allow hal_gatekeeper_default vendor_data_file (file (create read write open getattr lock)))")

say("""
; ---- 6. 真机上也会拒绝、只是我们的内核会多问几次的，不记日志 ----
; 内核的 devtmpfs：安卓不用它（/dev 是 tmpfs，节点由 ueventd 建），真机的内核没有打开
(dontaudit kernel device (dir (add_name remove_name write search)))
(dontaudit kernel device (blk_file (create setattr unlink getattr)))
(dontaudit kernel device (chr_file (create setattr unlink getattr)))
(dontaudit kernel self (capability (mknod)))""")
if len(sys.argv) > 1 and sys.argv[1] == "29":
    # 安卓 10 的策略里没有 binderfs（它的 /dev/binder 是内核直接建的节点），我们给它挂了 binderfs，三个设备是链接
    out[:] = ["; 虚拟安卓：严格模式的规则，只给安卓 10。由 android/vinit/sel/gen.py 29 生成，不要手改。"]
    say(f'(genfscon binder "/" (u object_r device {S0}))')
    for d in "binder hwbinder vndbinder".split():
        say(f'(genfscon binder "/{d}" (u object_r {d}_device {S0}))')
        say(f"(allow domain {d}_device (lnk_file (read getattr)))")
print("\n".join(out))
