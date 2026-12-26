package com.xycs.vmbench.rom;

/**
 * 开机广播那一阵少干一点，跟着「厂商系统减负」开关。
 *
 * <p>安卓要等用户解锁以后才发 BOOT_COMPLETED，正好是人开始用的时候：v160 的真机日志里它有 202 个接收者，
 * 没在跑的应用一个一个现拉起来，发了 48 秒。拉起本来就是排着队一次一个，能动的只有两样：同时有几个进程在收，和少拉几个没用的。
 * 效果看日志的 diag-starts.txt（romlog.sh starts）。
 */
final class RomCalm {
  private RomCalm() { }

  /**
   * 同时最多几个进程在收广播。平常是 4，谷歌给小内存手机的是 2；急的（前台广播、用户点出来的）另有名额，不受它管。
   * 1 不行：一个卡住的接收者能让后面的等到超时。系统服务一起来就读，之后不变。
   * 想退回 4：附加内核参数写 vm.prop.persist.sys.activity_manager_native_boot.bcast_max_running_process_queues=4
   */
  static final String QUEUES = "persist.sys.activity_manager_native_boot.bcast_max_running_process_queues=2";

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

  /** 接在 {@link RomSlot#plan} 里。关着就一行也没有，和没有这个类时一字不差 */
  static void plan(StringBuilder b, boolean lean) {
    if (!lean) return;
    b.append("prop ").append(QUEUES).append('\n');
    b.append("file /mnt/vendor/my_company/etc/sysconfig/com.vm.boot.xml <config>");
    for (String c : BOOT_OFF) {
      int at = c.indexOf(' ');
      b.append("<component-override package=\"").append(c, 0, at).append("\"><component class=\"").append(c, at + 1, c.length()).append("\" enabled=\"false\"/></component-override>");
    }
    b.append("</config>\n");
  }
}
