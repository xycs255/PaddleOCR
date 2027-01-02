package com.xycs.vmbench.rom;

import com.xycs.vmbench.rom.RomFix.From;
import com.xycs.vmbench.rom.RomFix.Kind;
import java.util.ArrayList;
import java.util.List;

/**
 * 挂载清单（{@link RomSlot#plan}）里每一处改动的来由，给界面和日志。清单本身不从这里来：
 * 那边加了一行，这里就要加一句，RomSlotTest 会一行一行对。来由里写了「真机」的都有日志，别的是照代码看的。
 */
final class RomFixes {
  private RomFixes() {}

  /** {属性名的开头, 来由} */
  private static final String[][] PROPS = {
      {"ro.soc.model", "厂商自己留给虚拟机的开关：不去调高通的性能库，那个库在这里一调就崩"},
      {"ro.product.first_api_level", "底座是安卓 14 的，按出厂就是安卓 14 的机器对待"},
      {"ro.mediaserver.64b.enable", "底座只有 64 位的媒体程序"},
      {"media.settings.xml", RomProps.KNOWN[0][2]},
      {"persist.sys.disable_rescue", "系统应用反复崩时，安卓会要求清空数据。先看清第一次为什么崩"},
      {"pm.dexopt.", "被当成系统升级时会先编译一百来个应用，主线程等半分多钟"},
      {"dalvik.vm.", "底座带的是小内存手机的参数，系统服务开机时一直在回收内存（真机日志）"},
      {"ro.config.wallpaper_component", "后备壁纸会另外拉起一个视频壁纸的进程，什么也不画"},
      {"persist.sys.assert.panic", "厂商写在 odm 里，我们没有。查不到时界面会打出全部调试日志"},
      {"persist.sys.saupwk_test", "厂商自己的开关。不打开的话，每按一次电源键都要等一个没有的诊断服务 5 秒，屏幕和触摸跟着停（真机日志）"},
      {"ro.kernel.watermark_scale_factor", "让内核早点回收内存，不然界面线程要内存时会停下来等"},
      {"ro.setupwizard.mode", "默认不联网，开机向导走不完"},
      {"ro.oplus.display.enable_skiavk", "兼容图形没有 Vulkan，一用就崩"},
      {"ro.hwui.use_vulkan", "兼容图形没有 Vulkan，一用就崩"},
      {"pinner.pin_camera", "系统服务把相机应用锁在内存里，内存再紧也丢不掉"}, {"pinner.pin_webview_size", "系统服务把网页内核锁在内存里，内存再紧也丢不掉"},
      {"debug.hwui.renderer", "兼容图形没有 Vulkan，一用就崩。安卓先看这一条，再看 ro.hwui.use_vulkan"},
      {"debug.renderengine.backend", "兼容图形没有 Vulkan，一用就崩"},
      {"debug.sf.enable_hwc_vds", "虚拟屏不走硬件合成，底座的画面合成做不了"},
      {"ro.logd.", "厂商给日志限了量，查问题要全的"},
      {"persist.logd.", "厂商给日志限了量，查问题要全的"},
      {"persist.sys.oplus.anim_level", "用厂商给低端机的动画，不拉起模糊服务，它在我们的图形上一起来就崩（真机日志）"},
      {"ro.radio.noril", "没有基带。不说的话电话进程每秒去找一次（真机日志）"},
      {"persist.sys.ocenter.enable", "它要连的数据中心停了，不关掉会一直等，每次 5 秒（真机日志）"},
      {"log.tag.CompositionEngine", "画面合成反复记同一句，一次开机五千多行（真机日志）。只省写日志"},
      {"log.tag.PerformanceManager", "没有厂商性能服务，每次找不到都记十几行（真机日志）。只省写日志，出的错照样报"},
      {"persist.sys.activity_manager_native_boot.", "少几个应用同时收开机广播，把名额让给急的"},
  };

  /** 按 {@link RomSlot#FEATURES_OFF}、DISPLAY_OFF、COMPONENTS_OFF、APPS_OFF、BLANK_FILES、WAIT_BLANK、{@link RomCalm#BOOT_OFF} 里的名字开头认。组件是「包名 类名」，一个包里来由不同的分开写 */
  private static final String[][] NAMES = {
      // 先碰到的算，所以具体的要放在同开头的前面
      {"oplus.software.radio.virtualmodem_support", "没有虚拟基带。不关的话有个后台每 3 秒找它一次，一直找（真机日志）"},
      {"oplus.software.display.", "显示线程会一直等高通的颜色服务，我们没有，五分钟后整个系统重启"},
      {"Sharpness", "清晰度要屏幕的颜色服务，我们没有。看完视频切走，画面合成的一个后台线程就一直等它，等到关机（真机日志）"},
      {RomSlot.HAPTICS[0], "本来写在 odm 里，我们没有。不登记的话，开关、选择器、音量条这些触感系统一下也不发（真机日志）"},
      {RomSlot.HAPTICS[1], "系统自己写了，可是写在不认的地方。不登记的话，上面那些触感会去找厂商自己的驱动，也不振"},
      {RomSlot.HAPTICS[2], "只有界面看它。不登记的话，拖音量条、亮度条时没有触感"},
      {"oplus.software.radio.", "没有蓝牙，电话进程一建它就碰到空的蓝牙适配器"},
      {"com.oplus.battery com.oplus.battery.OplusBatteryService", "拿到空的蓝牙适配器不检查就用，一起来就崩（真机日志）"},
      {"com.oplus.battery com.oplus.performance.EapConfigReceiver", "也会用到空的蓝牙适配器，起来就崩（真机日志）"},
      {"com.meizu.earphone", "没有蓝牙。控制中心一去连它，就碰到空的蓝牙适配器崩掉（真机日志）"},
      {"com.meizu.smarthome", "没有蓝牙。控制中心一去连它，就碰到空的蓝牙适配器崩掉（真机日志）"},
      {"com.flyme.auto.launcherflow", "没有蓝牙。桌面一去连它，就碰到空的蓝牙适配器崩掉（真机日志）"},
      {"com.oplus.gesture", "去读解锁以后才能读的设置，一起来就崩（真机日志）"},
      {"org.codeaurora.ims", "没有基带"},
      {"com.qualcomm.qti.telephonyservice", "没有基带"},
      {"com.qualcomm.qcrilmsgtunnel", "没有基带"},
      {"com.qti.qcc", "高通的数据上报，这里没有高通的硬件"},
      {"vendor.qti.", "高通的卫星、数据和框架扩展，这里没有高通的硬件"},
      {"com.qti.dpmserviceapp", "高通的移动数据管理，没有基带"},
      {"com.qualcomm.location", "高通的定位，这里没有那块硬件"},
      {"com.oplus.nhs", "网络加速，虚拟机的网络走手机"},
      {"com.oplus.nas", "网络加速，虚拟机的网络走手机。停了它，有三个程序会一直找它的服务，每 10 秒一次，很轻（真机日志）"},
      {"com.oplus.obrain", "厂商的数据和质量上报，常驻"},
      {"com.oplus.olc", "厂商的日志上报，常驻"},
      {"com.oplus.cosa", "游戏助手，没有东西给它管，常驻"},
      {"com.heytap.accessory", "手机互联，没有蓝牙，起来就崩、又被拉起（真机日志）"},
      {"com.qualcomm.qti.workloadclassifier", "要用高通的性能库，起来就崩（真机日志）"},
      {RomSlot.PORTAL_OVERLAY, "里面的地址手机的网络可能连不上，又盖过设置，虚拟机就一直以为没网（真机日志）。改用开机时手机试过能通的，检测照样是虚拟机自己去连"},
      {"/system_ext/etc/criticallog_config.xml", "系统服务读到它就去等一个高通的服务，两回、每回 5 秒（真机日志）"},
      {"/system/lib64/lib_oplus_security.so", "系统服务重来时，主线程经它等加密引擎 5 秒（真机日志）。只去掉等待，不补加密的内容"},
      {"/system_ext/bin/minidumpreader", "每次开机等一个没有的服务 5 秒，然后崩溃（真机日志）"},
      {"com.mediatek.omacp", "运营商的短信配置，没有基带"},
      {"com.qualcomm.atfwd", "替基带转命令，没有基带"},
      {"com.qti.qualcomm.datastatusnotification", "移动数据的提示，没有基带"},
      {"com.oplus.powermonitor", "读电源芯片的耗电统计，这里读不到"},
      {"com.android.dynsystem", "只看是不是开着临时系统，用不上"},
      {"com.android.devicediagnostics", "只看是不是在以旧换新的检测，用不上"},
  };

  /** 没写来由是 null，测试会抓到 */
  private static String why(String[][] table, String name) {
    for (String[] t : table) if (name.startsWith(t[0])) return t[1];
    return null;
  }

  private static void add(List<RomFix> l, Kind k, From f, String key, String value, String what, String why) {
    l.add(new RomFix(k, f, key, value, what, why == null ? "没有写来由" : why));
  }

  /** 减负那几张表里的：说「没有这个硬件」的（{@link RomSlot#TRUTH}）减负关着也有；别的算减负的 */
  private static String[] pick(String[] all, boolean truth) {
    List<String> l = new ArrayList<>();
    for (String x : all) if (RomSlot.TRUTH.contains(x) == truth) l.add(x);
    return l.toArray(new String[0]);
  }

  private static void props(List<RomFix> l, From f, String[] from) {
    for (String p : from) {
      int at = p.indexOf('=');
      String k = p.substring(0, at), v = p.substring(at + 1);
      add(l, Kind.PROP, f, k, v, v.isEmpty() ? "把 " + k + " 清空" : "把 " + k + " 改成 " + v, why(PROPS, k));
    }
  }

  /** 先后：从包里看出来的在最前面，然后是挂载，然后是写死的。truth = 减负关着也照实说没有的那几样（{@link RomSlot#NO_TRUTH} 关掉） */
  static List<RomFix> of(RomSlot s, List<RomFix> found, boolean lean, boolean few, boolean truth) {
    List<RomFix> l = new ArrayList<>(found);
    for (String n : s.names()) if (n.startsWith("my_")) add(l, Kind.MOUNT, From.ROM, n, "", "挂上 " + n, "包里有这个分区，系统要用");
    for (String x : s.places()) add(l, Kind.MOUNT, From.ROM, x.split(" ")[0], "", "挂上 " + x.split(" ")[0], "包里有这个分区，系统要用");
    for (String n : s.blank) add(l, Kind.MOUNT, From.ROM, n, "", n + " 按空的挂", "官方 OTA 包里不带它，系统又要有这个目录");
    for (String o : s.overlays(new ArrayList<>())) add(l, Kind.MOUNT, From.ROM, o.substring(0, o.indexOf(' ')), "", "照挂载表叠 " + o.substring(0, o.indexOf(' ')), "写在原来 vendor 的挂载表里，它自己的 init 不会叠");
    for (String x : s.all("stop32")) if (RomMounts.script(x)) add(l, Kind.SERVICE, From.ROM, x, "", "不启动 " + x.substring(x.indexOf(' ') + 1), "它是 32 位的程序，虚拟机只能跑 64 位的");
    if (s.needsVndk()) add(l, Kind.ADD, From.ROM, "vndk", RomKnow.VNDK, "从安卓 14 原版补上 VNDK " + RomKnow.VNDK, "包里没有这一版，底座的显存和声音程序要它");
    if (s.needsHidl()) add(l, Kind.ADD, From.ROM, "hwservicemanager", "", "从安卓 14 原版补上硬件服务管理器", "包里没有它，底座的显存和声音靠它登记，没有就到不了桌面");
    if (!s.fact("need-vendor-ndk").isEmpty()) add(l, Kind.ADD, From.ROM, "vendor-ndk", RomKnow.VNDK, "在清单里写上 VNDK " + RomKnow.VNDK, "包里的清单没写这一版");
    if (s.oplus() || !s.all("group").isEmpty() || !s.all("passwd").isEmpty())
      add(l, Kind.ADD, From.ROM, "group", "", "补上厂商自己的用户组", "权限表里用到它们，认不出的组会让应用起不来；只要名字和编号");
    if (!s.oplus()) {
      props(l, From.BASE, RomSlot.standardProps().toArray(new String[0]));
      if (!s.sysconfig().isEmpty()) components(l, From.BASE, RomSlot.STANDARD_OFF);
      if (truth || lean) props(l, truth ? From.BASE : From.LEAN, pick(RomSlot.STANDARD_LEAN, true));
      if (lean) props(l, From.LEAN, pick(RomSlot.STANDARD_LEAN, false));
      if (lean && !s.sysconfig().isEmpty()) components(l, From.LEAN, RomCalm.standard());
      if (few) props(l, From.FEW, RomCalm.FEW);
      return l;
    }
    props(l, From.MAKER, RomSlot.PROPS);
    for (String x : RomSlot.FEATURES_OFF) add(l, Kind.FEATURE, From.MAKER, x, "", "关掉功能 " + x, why(NAMES, x));
    for (String x : RomSlot.DISPLAY_OFF) add(l, Kind.FEATURE, From.MAKER, x, "", "画面合成里不装 " + x + "（表里有才关）", why(NAMES, x));
    for (String x : RomSlot.HAPTICS) add(l, Kind.FEATURE, From.MAKER, x, "1", "登记功能 " + x + "（振动接到手机时才登记）", why(NAMES, x));
    components(l, From.MAKER, RomSlot.COMPONENTS_OFF);
    add(l, Kind.APP, From.MAKER, RomSlot.PORTAL_OVERLAY, "", "停用厂商写死的联网检测地址", why(NAMES, RomSlot.PORTAL_OVERLAY));
    add(l, Kind.FILE, From.MAKER, "decouping_wallpaper/default/vm", "1", "壁纸用静态的", "默认壁纸是视频，这里只能用处理器解，进桌面就占几个核");
    for (String x : RomSlot.BLANK_FILES) add(l, Kind.FILE, From.MAKER, x, "", "把 " + x + " 换成空的", why(NAMES, x));
    if (truth || lean) {
      props(l, truth ? From.MAKER : From.LEAN, pick(RomSlot.LEAN_PROPS, true));
      for (String x : RomSlot.WAIT_BLANK) add(l, Kind.FILE, truth ? From.MAKER : From.LEAN, x, "", "把 " + x + " 换成空的", why(NAMES, x));
      for (String x : pick(RomSlot.APPS_OFF, true)) add(l, Kind.APP, truth ? From.MAKER : From.LEAN, x, "", "停用 " + x, why(NAMES, x));
    }
    if (lean) {
      props(l, From.LEAN, pick(RomSlot.LEAN_PROPS, false));
      for (String x : pick(RomSlot.APPS_OFF, false)) add(l, Kind.APP, From.LEAN, x, "", "停用 " + x, why(NAMES, x));
      components(l, From.LEAN, RomCalm.BOOT_OFF);
    }
    if (few) props(l, From.FEW, RomCalm.FEW);
    return l;
  }

  private static void components(List<RomFix> l, From f, String[] from) {
    for (String c : from) {
      String[] w = c.split(" ");
      add(l, Kind.COMPONENT, f, w[0] + "/" + w[1], "", "不启动 " + w[1], why(NAMES, c));
    }
  }
}
