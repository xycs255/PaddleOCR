package com.xycs.vmbench.rom;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 检查用的已知名单。看到新的厂商包，多半只要往这里添一行；要新的判断才去 {@link RomRules} 加规则。
 * 「安卓自带」的几张名单取自 Google 的安卓 10 到 14、16、17 系统镜像。
 */
final class RomKnow {
  private RomKnow() {}

  static Set<String> set(String s) {
    return new HashSet<>(Arrays.asList(s.trim().split("\\s+")));
  }

  // ---- 我们的底座：Android 14 模拟器镜像里的 vendor ----

  /** vendor/etc/selinux/plat_sepolicy_vers.txt */
  static final String SEPOLICY = "34.0";
  /** ro.vndk.version */
  static final String VNDK = "34";
  /** vendor/etc/vintf/manifest.xml 的 target-level */
  static final int VINTF = 7;
  static final int SDK_MIN = 34, SDK_MAX = 37;
  /** 从这一版起，厂商的系统更适合配安卓 16 的 vendor（显存接口换了），我们还没有那个底座。Google 的系统没有这个问题 */
  static final int SDK_NEW_BASE = 36;
  /** 内核的盘上限（ubd 的 MAX_DEV，补丁 0222 从 16 放到 20），其中 vendor、VNDK 或 system_dlkm、userdata、init_boot、底层分区占 5 块 */
  static final int DISKS = 20, OUR_DISKS = 5;

  /** 我们的 vendor 自己声明的属性。厂商的 system 再声明一遍，init 会当成重复而出错 */
  static final Set<String> OUR_PROPS = set("vendor.dlkm.modules.ready vendor.qemu.adb.copykey vendor.qemu.keyboard_layout"
      + " vendor.qemu.logcat_filter vendor.qemu.sf.fake_camera vendor.qemu.vport.bluetooth vendor.qemu.vport.modem"
      + " vendor.qemu.vport.gnss vendor.qemu.timezone vendor.net.wlan0.gw vendor.net.wlan0.dns1 vendor.net.wlan0.dns2"
      + " vendor.net.wlan0.dns3 vendor.net.wlan0.dns4 vendor.net.eth0.gw vendor.net.eth0.dns1 vendor.net.eth0.dns2"
      + " vendor.net.eth0.dns3 vendor.net.eth0.dns4 vendor.net.radio0.gw vendor.net.radio0.dns1 vendor.net.radio0.dns2"
      + " vendor.net.radio0.dns3 vendor.net.radio0.dns4 vendor.net.shared_net_ip vendor.net.wifi_mac_prefix"
      + " vendor.wlan.firmware.version vendor.wlan.driver.version");
  /** 我们的 vendor 声明过的属性类型 */
  static final Set<String> OUR_PROP_TYPES = set("vendor_dlkm_prop vendor_qemu_adb_prop vendor_qemu_prop vendor_net_wlan0_prop"
      + " vendor_net_eth0_prop vendor_net_radio0_prop vendor_net_share_prop vendor_wlan_versions_prop");

  // ---- 分区 ----

  /** 系统这一边的，但 OTA 完整包里不带（小米的 cust 只在线刷包里） */
  static final List<String> NOT_IN_OTA = Collections.singletonList("cust");

  /**
   * OPLUS 的官方 OTA 包不带、可以用空的代替的：手机升级时沿用原来的那份。
   * 三份公开的线刷包（CPH2609、PJE110、PKR110）里，这两个镜像逐字节相同，自己写着 type=empty，只有空目录。
   * 也有装着东西的：CPH2609 另有三个给特别版手机的 my_company；KB2003 的 my_preload 里是给一些地区预装的应用。
   */
  static final Set<String> BLANK_OK = set("my_company my_preload");

  /**
   * 开机后要挂上去的系统这一边的分区：谷歌的三个；小米 mi_ext；OPLUS my_*；三星 prism、optics；传音 tr_*。挂在哪看挂载表，见 {@link RomMounts#place}。
   * 魅族 22 的 Flyme（安卓 16）见过一份，就是谷歌的那三个，在手机上能到桌面；别的机型没见过。三星、vivo、荣耀现在的包有哪些分区，没有可靠的资料。不在名单里又装着文件的，照挂载表和根目录决定挂不挂，见 RomFacts.extra。
   */
  static boolean isSystemPart(String n) {
    return n.equals("system") || n.equals("system_ext") || n.equals("product") || n.equals("mi_ext") || n.startsWith("my_")
        || n.startsWith("tr_") || n.equals("cust") || n.equals("prism") || n.equals("optics");
  }

  /** 缺了、坏了也能往下走的：谷歌的三个和 OPLUS 的 my_* 里有系统自己的程序，别的（小米 mi_ext、三星 prism……）是另外叠上去的 */
  static boolean optional(String n) {
    return !n.matches("system|system_ext|product|my_.*");
  }

  /**
   * 根目录下系统自己要用的名字：认不出的分区不往这上面挂。和 android/vinit/rom.h 的 rom_spot() 里那张表一样，改了两边一起改。
   */
  static final Set<String> ROOT_KEEP = set("system vendor product system_ext odm vendor_dlkm odm_dlkm system_dlkm data data_mirror metadata dev proc sys config apex"
      + " bootstrap_apex linkerconfig mnt storage sdcard etc bin lib lib64 init cache tmp d acct debug_ramdisk postinstall second_stage_resources rom"
      // 这几个是我们自己的盘的名字
      + " parts misc boot init_boot userdata vndksrc");

  /** 芯片和内核那一边的：只读里面的文本，不用它们开机 */
  static boolean isVendorPart(String n) {
    return n.equals("vendor") || n.equals("odm") || n.endsWith("_dlkm") || n.equals("vendor_ext") || n.equals("odm_ext");
  }

  /** 装着文件、但确定不用看的：固件、数据、另一半系统。只写有把握的 */
  private static final Set<String> OTHER = set("system_other userdata metadata cache persist recovery modem dsp bluetooth vm-bootsys");

  /** 里面不是文件系统的常见固件：读不了也不用提 */
  static final Set<String> FIRMWARE = set("boot init_boot vendor_boot vendor_kernel_boot dtbo vbmeta vbmeta_system vbmeta_vendor vbmeta_odm"
      + " abl xbl xbl_config tz hyp aop devcfg keymaster uefi uefisecapp qupfw shrm cpucp imagefv featenabler multiimgoem splash logo"
      + " lk preloader preloader_raw tee gz scp sspm spmfw md1img dpm mcupm pi_img");

  /** 认得，而且不属于系统这一边 */
  static boolean isOther(String n) {
    return isVendorPart(n) || OTHER.contains(n);
  }

  static boolean isFilePart(String n) {
    return isSystemPart(n) || isVendorPart(n);
  }

  // ---- 认厂商 ----

  /** 几种机型共用的分区里写的假机型：谷歌、OPLUS、高通、小米 */
  static final Set<String> NO_MODEL = set("mainline ossi qssi missi generic");

  /** 属性 → 系统的名字。从上往下，先碰到的算 */
  static final String[][] ROMS = {
      {"ro.build.version.oplusrom.display", "ColorOS / OxygenOS / realme UI"},
      {"ro.build.version.oplusrom", "ColorOS / OxygenOS / realme UI"},
      {"ro.mi.os.version.name", "HyperOS"},
      {"ro.miui.ui.version.name", "MIUI"},
      {"ro.build.version.oneui", "One UI"},
      {"ro.vivo.os.version", "OriginOS / Funtouch"},
      {"ro.build.version.magic", "MagicOS"},
      {"ro.build.version.emui", "EMUI"},
      {"ro.flyme.published", "Flyme"},
      {"ro.nothing.version.id", "Nothing OS"},
      {"ro.tranos.version", "传音"},
      {"ro.lineage.version", "LineageOS"},
  };

  /** 真机上开到过桌面的：{机型, 系统的版本}。没有真机日志的不许写。改这里就会改报告里的结论，见 {@link RomReport#promise} */
  static final String[][] BOOTED = {{"CPH2649", "16.0.7"}, {"PLR110", "16.0.10"}};

  /** 和屏幕或芯片有关、写死了会出事的属性 */
  static final String[] TAKES_OVER = {"ro.sf.lcd_density", "ro.opengles.version", "ro.surface_flinger.primary_display_orientation",
      "ro.hardware.egl", "ro.hardware.vulkan", "ro.hardware.gralloc", "ro.hardware", "ro.board.platform", "ro.zygote", "persist.graphics.egl",
      "debug.hwui.renderer", "ro.vndk.version", "ro.mediaserver.64b.enable"};
  /**
   * 上面这些里，我们的 vendor/build.prop 自己也写了的（ro.hardware 是内核参数给的，谁也盖不掉）。
   * init 先读 system、system_ext，再读 vendor，最后读 product：前两个里写的会被我们盖掉，product 和更后面的才盖得掉我们。
   */
  static final Set<String> OUR_VALUES = set("ro.zygote ro.hardware.vulkan ro.hardware.gralloc ro.vndk.version ro.board.platform ro.hardware");
  /** 我们的 vendor 里的 ro.zygote：只有 64 位 */
  static final String ZYGOTE = "zygote64";

  // ---- 厂商接口里出过名的几个：{名字里含有, 说明} ----

  static final String[][] BAD_HALS = {
      {"vendor.samsung.hardware.health", "三星的电池扩展：没有它，电池服务会一直等"},
      {"vendor.samsung.hardware.wifi", "三星的 Wi-Fi 扩展：没有它，会出空指针"},
      {"vendor.xiaomi.hardware.vibratorfeature", "小米的振动：可能一直等"},
      {"vendor.xiaomi.hardware.displayfeature", "小米的显示调节"},
      {"vendor.oplus.hardware.urcc", "OPLUS 的调度：别人移植时给它做了替身"},
      {"vendor.oplus.hardware.displaypanelfeature", "OPLUS 的屏幕调节"},
  };

  // ---- 厂商系统会用到、我们缺的 ----

  static final String OPLUS = "ColorOS / OxygenOS / realme UI";

  /** 归哪一条规则：已经补上的、开机才知道的、补不了的 */
  enum Col { SELF, BOOT, NONE }

  interface When {
    boolean in(RomFacts f);
  }

  static final class Gap {
    final Col col;
    final String name, who, ours, basis;
    private final When when;

    Gap(Col col, String name, When when, String who, String ours, String basis) {
      this.col = col;
      this.name = name;
      this.when = when;
      this.who = who;
      this.ours = ours;
      this.basis = basis;
    }

    boolean in(RomFacts f) {
      return when.in(f);
    }

    @Override public String toString() {
      return name + "：" + who + "。" + ours + "（" + basis + "）";
    }
  }

  /**
   * 会让关键程序崩或者一直等的。「怎么认」只用已经读出来的东西，不为它多扫一遍。名字是接口的，就从 {@link #BAD_HALS} 和「框架里提到的」里拿掉，不说两遍。
   * 只写有依据的：真机日志、我们读过的代码、公开的移植记录，三样要分清。
   */
  static final Gap[] GAPS = {
      new Gap(Col.SELF, "cpufreq 目录", f -> f.maker() != null && f.maker()[0].equals(OPLUS), "系统服务读不到处理器怎么分组，会反复崩", "开机时给它一个（um_cpu_policy）", "真机日志"),
      // 原版安卓 16 没有碰到过的记录，不说
      new Gap(Col.SELF, "连着写 BPF 表", f -> f.maker() != null && f.sdk >= 36, "网络服务写到一半出错，系统服务跟着死", "内核里改好了（补丁 0144）", "真机日志"),
      hal(Col.SELF, "vendor.oplus.hardware.displaycolorfeature", "画面合成会一直等它，五分钟后整机重启", "已知会去等它的几个显示功能关掉了", "照代码看的"),
      hal(Col.SELF, "vendor.oplus.hardware.cryptoeng", "系统服务重来时主线程等它 5 秒", "「厂商系统减负」去掉了这次等待，关掉减负就还会等", "真机日志"),
      hal(Col.BOOT, "vendor.oplus.hardware.performance", "多半查不到就走，声音服务有个后台线程等它 5 秒", "没有处理", "真机日志"),
      hal(Col.NONE, "vendor.samsung.hardware.keymint", "没有它，密钥服务 keystore2 会退出", "密钥认证不做替身", "公开的移植记录"),
  };

  private static Gap hal(Col col, String hal, String who, String ours, String basis) {
    return new Gap(col, hal, f -> halIn(hal, f.jarHals) || halIn(hal, f.sfHals) || halIn(hal, f.matrixHals), who, ours, basis);
  }

  /** 后面接着别的字母的不是它：performance 和 performancex */
  private static boolean isHal(String hal, String name) {
    return name.startsWith(hal) && (name.length() == hal.length() || !Character.isLetterOrDigit(name.charAt(hal.length())) && name.charAt(hal.length()) != '_');
  }

  private static boolean halIn(String hal, java.util.Collection<String> l) {
    for (String s : l) if (isHal(hal, s)) return true;
    return false;
  }

  /** 这个接口已经在上面单独说了 */
  static boolean told(String hal) {
    for (Gap g : GAPS) if (g.name.startsWith("vendor.") && isHal(g.name, hal)) return true;
    return false;
  }

  /**
   * 别人移植时还碰到过、包里又看不出来的：{哪家（和 ROMS 里一样）, 说明, 从第几版起（可以不写）}。
   * 来自公开的移植记录，我们一个也没有试过，所以只写成「不确定」。
   */
  static final String[][] KNOWN_TROUBLE = {
      {"OriginOS / Funtouch", "它的 init 找不到 AVB（开机校验）的数据，会直接重启"},
      {"OriginOS / Funtouch", "它的 vold、指纹接口也要单独改"},
      {"HyperOS", "HyperOS 2 的 vold 认定 /data 在 dm 设备上", "2"},
      {"HyperOS", "后台冻结（millet）没有内核配合时，停在第一屏"},
      {"HyperOS", "查找设备的组件会卡住开机向导"},
      {"ColorOS / OxygenOS / realme UI", "框架把芯片只当成高通或联发科，会去加载高通的 libqti_performance"},
      {"ColorOS / OxygenOS / realme UI", "没有声明以太网功能时，system_server 会反复崩溃"},
      {"ColorOS / OxygenOS / realme UI", "调试版还要另一份 SELinux 策略文件"},
      {"One UI", "密钥、电池、Wi-Fi 都直接用三星自己的接口，没有就退出或者一直等"},
      {"MagicOS", "缺工厂接口，传感器的标签也对不上"},
      {"传音", "屏幕布局和亮度曲线认的是原来的手机"},
  };

  // ---- 安卓自带的 ----

  static final Set<String> SERVICES = set("adbd aisealhostservice aoad apexd apexd-bootstrap apexd-snapshotde ashmemd audioserver"
      + " blank_screen bootanim boottrace boringssl_self_test32 boringssl_self_test64 boringssl_self_test_apex32"
      + " boringssl_self_test_apex64 bpfloader bugreportd cameraserver casefolding_remover charger clear-bcb console cppreopts cpustatsd"
      + " credstore dmesgd drm dumpstate dumpstatez early_system_aconfigd_platform_init flash_recovery gatekeeperd gpu gsid"
      + " healthd heapprofd heapprofd_secondary hidl_memory hidservice hwservicemanager idmap2d incidentd init_dev_config"
      + " installd iorapd kcmdlinemodprobe keystore keystore2 llkd-0 llkd-1 lmkd logcatd logd logd-auditctl logd-reinit"
      + " lpdumpd mdnsd media media.codeclist.generator mediadrm mediaextractor mediametrics misctrl mm_events mmd mmd_setup"
      + " mtpd netd netd1shot odsign omapi otapreopt perfetto_persistent_sysui_tracing_for_bugreport perfetto_trace_on_boot"
      + " perfetto_upload_after_reboot pmgd prefetch_apex_record prefetch_apex_replay prefetch_record prefetch_replay"
      + " prng_seeder profcollectctl_set_property profcollectd racoon rss_hwm_reset servicemanager setup-bcb snapuserd"
      + " snapuserd_proxy statsd storaged surfaceflinger system_aconfigd_platform_init system_aconfigd_socket_service"
      + " system_suspend tombstoned traced traced_perf traced_probes traced_relay tradein ueventd uncrypt update_engine"
      + " update_verifier update_verifier_nonencrypted usbd virtual_camera vold wait_for_keymaster wificond zygote"
      + " zygote_next zygote_secondary bpfloader mdnsd_netd netbpfload early_hal qemu-adb-setup qemu-adb-keys qemu-device-state");

  static final Set<String> WAITS = set("apexd.status arm64.memtag.bootctl_loaded bpf.progs_loaded init.svc.kcmdlinemodprobe"
      + " kcmdline.loaded keystore.module_hash.sent odsign.key.done odsign.verification.done ro.casefolding.adjusted"
      + " sys.trace.traced_started");

  /** rc 里碰到的内核文件：/proc 看第一层，/sys 看前两层 */
  static final Set<String> NODES = set("/proc/allocinfo /proc/bootconfig /proc/cmdline /proc/cpu /proc/kmsg /proc/last_kmsg /proc/net"
      + " /proc/pagetypeinfo /proc/pressure /proc/self /proc/slabinfo /proc/sys /proc/sysrq-trigger /proc/version"
      + " /proc/vmallocinfo /sys/android_power/acquire_full_wake_lock /sys/android_power/acquire_partial_wake_lock"
      + " /sys/android_power/release_wake_lock /sys/android_power/request_state /sys/android_power/state /sys/block/mmcblk0"
      + " /sys/block/zram0 /sys/class/android_usb /sys/class/block /sys/class/dual_role_usb /sys/class/leds"
      + " /sys/class/timed_output /sys/devices/platform /sys/devices/system /sys/devices/virtual /sys/firmware/acpi"
      + " /sys/fs/bpf /sys/fs/f2fs /sys/fs/fuse /sys/fs/pstore /sys/fs/selinux /sys/kernel/debug /sys/kernel/ipv4"
      + " /sys/kernel/mm /sys/kernel/security /sys/kernel/tracing /sys/module/dm_bufio /sys/module/dm_verity"
      + " /sys/module/lowmemorykiller /sys/module/sco /sys/module/suspend /sys/power/autosleep /sys/power/state"
      + " /sys/power/sync_on_suspend /sys/power/wake_lock /sys/power/wake_unlock /sys/power/wakeup_count");

  /** /system/etc/bpf 里安卓自己的（去掉扩展名） */
  static final Set<String> BPF = set("bpfRingbufProg fuseMedia gpuMem gpuWork gpu_mem timeInState time_in_state kernelWakelockDuration cpustats dmabufIter"
      + " cmaAllocation compaction directReclaim dmabufStats kswapdLatency bpfLockContention bpfMemEvents bpfMemEventsTest"
      + " wakeupsourcesIter wattson filterPowerSupplyEvents netd clatd offload test dscpPolicy uprobestats UprobeStats");

  /**
   * 我们的内核装不了的 BPF 程序（节名的开头）。照编出来的内核配置写的，配置变了要重新对：
   * 没有 BTF（前一排），没有 KPROBES 和 UPROBES（后一排）。
   */
  static final String[] BPF_HARD = {"fentry", "fexit", "fmod_ret", "tp_btf", "lsm", "struct_ops", "iter/",
      "kprobe", "kretprobe", "uprobe", "uretprobe"};

  static String node(String path) {
    String[] w = path.split("/");
    if (w.length < 3) return path;
    return w[1].equals("proc") || w.length < 4 ? "/" + w[1] + "/" + w[2] : "/" + w[1] + "/" + w[2] + "/" + w[3];
  }

  /** 我们查缺库时从这几个程序出发，它们起不来就没有桌面 */
  static final String[] CORE = {"/system/bin/init", "/system/bin/servicemanager", "/system/bin/vold", "/system/bin/logd", "/system/bin/lmkd",
      "/system/bin/keystore2", "/system/bin/netd", "/system/bin/installd", "/system/bin/audioserver", "/system/bin/app_process64",
      "/system/lib64/libandroid_runtime.so", "/system/lib64/libandroid_servers.so", "/system/lib64/libhwui.so"};
  /** 这几个必须是 arm64 的。别的后台程序是 32 位的，还能换成 64 位的或者停掉 */
  static final Set<String> MUST64 = set("/system/bin/init /system/bin/surfaceflinger /system/bin/app_process64");
  static final String SURFACEFLINGER = "/system/bin/surfaceflinger";
}
