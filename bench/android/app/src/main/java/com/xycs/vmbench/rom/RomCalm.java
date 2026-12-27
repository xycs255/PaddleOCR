package com.xycs.vmbench.rom;

/**
 * 开机广播那一阵少干一点：几个用不上的接收者不叫醒，跟着「厂商系统减负」开关；同时收广播的进程减半，另有开关，默认关。
 *
 * <p>安卓要等用户解锁以后才发 BOOT_COMPLETED，正好是人开始用的时候：v160 的真机日志里它有 202 个接收者，
 * 没在跑的应用一个一个现拉起来，发了 48 秒。拉起本来就是排着队一次一个，能动的只有两样：同时有几个进程在收，和少拉几个没用的。
 * 效果看日志的 diag-starts.txt（romlog.sh starts）。
 */
final class RomCalm {
  private RomCalm() { }

  private static final String AM = "persist.sys.activity_manager_native_boot.";
  /**
   * 同时最多几个进程在收广播，默认不写。平常是 4，谷歌给小内存手机的是 2。系统服务一起来就读，整个开机期间都管用，不只是开机那一阵。
   *
   * <p>为什么默认关：急的（前台广播、闹钟、短信、推送）另外只有 1 个名额，不是不受它管。BroadcastQueueImpl.updateRunningListLocked 里，
   * 在跑的到了上限以后，急的只有在「没有别的急的正在跑」时才进得去。两个慢的把名额占住，再来一条急的，后面的闹钟、短信就得等，
   * 最坏等到超时。所以把急的名额从 1 加到 3，一共还是 5 个（厂商自己那套写死了 4 + 1，也对得上）；但上面那个条件没变，只是一起来的几条急的能一起进去，
   * 先来一条、过一会儿再来一条的还是要等。只在对照时打开，看 diag-starts.txt 和闹钟、短信有没有迟。
   */
  static final String[] FEW = {AM + "bcast_max_running_process_queues=2", AM + "bcast_extra_running_urgent_process_queues=3"};

  /**
   * 开机时不叫醒的接收者：「包名 类名」。包和它别的组件都留着，关掉开关就恢复，数据也在。
   * 只收虚拟机里没有的硬件或功能，逐个看过它收到以后做什么（联发科那个手头的包里没有，按日志里它要的短信、WAP 推送权限定的）。包里没有这个组件时写了也没有影响。
   * 一起来就崩的 com.qualcomm.qti.workloadclassifier 由 {@link RomSlot#APPS_OFF} 整个停掉，不写在这里。
   * 谷歌的、用户会打开的（应用商店、主题、日历、浏览器、输入法、天气）都不能加：它们靠这条广播排闹钟和推送。
   */
  static final String[] BOOT_OFF = {
      "com.mediatek.omacp com.mediatek.omacp.message.OmacpReceiver",                          // 联发科的运营商短信配置
      "com.qualcomm.atfwd com.qualcomm.atfwd.AtFwdAutoboot",                                  // 替基带转 AT 命令
      "com.qti.qualcomm.datastatusnotification com.qti.qualcomm.datastatusnotification.BootReceiver",  // 移动数据的提示，要高通基带
      "com.oplus.powermonitor com.oplus.powermonitor.BootCompletedRecevier",                  // 读电源芯片和时钟的耗电统计，读不到，几秒后自己退出（类名厂商就是这么拼的）
      "com.android.dynsystem com.android.dynsystem.BootCompletedReceiver",                    // 只看是不是正开着 DSU；一次要拉起两个进程
      "com.android.devicediagnostics com.android.devicediagnostics.BootCompleteReceiver"};    // 只看是不是在以旧换新的检测模式

  /** 接在 {@link RomSlot#plan} 里。都关着就一行也没有，和没有这个类时一字不差 */
  static void plan(StringBuilder b, boolean lean, boolean few) {
    plan(b, lean, few, RomSlot.OPLUS_SYSCONFIG, BOOT_OFF);
  }

  /** 标准布局用的：没有 OPLUS 自己的组件。别的几个哪家的包里都可能有 */
  static String[] standard() {
    return java.util.Arrays.stream(BOOT_OFF).filter(c -> !c.startsWith("com.oplus.")).toArray(String[]::new);
  }

  /** dir = 安卓自己读组件名单（component-override）的目录，空的就是没有地方放；off = 不叫醒的 */
  static void plan(StringBuilder b, boolean lean, boolean few, String dir, String[] off) {
    if (few) for (String p : FEW) b.append("prop ").append(p).append('\n');
    if (!lean || dir.isEmpty()) return;
    b.append("file ").append(dir).append("/com.vm.boot.xml <config>");
    for (String c : off) {
      int at = c.indexOf(' ');
      b.append("<component-override package=\"").append(c, 0, at).append("\"><component class=\"").append(c, at + 1, c.length()).append("\" enabled=\"false\"/></component-override>");
    }
    b.append("</config>\n");
  }
}
