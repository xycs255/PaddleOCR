package com.xycs.vmbench;

/**
 * 厂商系统刚开机的几分钟：让安卓自己收掉多余的空进程，不攒到内存见底。
 *
 * <p>为什么要：安卓解锁后 10 分钟内不收空进程（OomAdjuster.shouldKillExcessiveProcesses），一次开机广播两百多个接收者，用完的进程全留着。
 * 16 GB 的真手机装得下；虚拟机先用 3.3 GB，装不下：v185 的真机日志里先压出去约 1 GB，第 52 秒才由 lmkd 一口气杀掉十几个，
 * 杀之前压的那些全白压。安卓只在空进程超过上限时，从最久没用的收起，正在用的、有服务的、连着的都不算空进程。
 *
 * <p>只改安卓现成的两个设置（device_config 的 activity_manager），到桌面时写，{@link #MS} 以后删掉。别人写过的不动。
 * 不用记原来是多少：数是挑的，别处不会用，读到正好是它就是我们留下的（虚拟机没到时间就关了），下次开机照删。
 */
final class BootTrim {
  static final String PREF = "bootTrim", TITLE = "开机后精简后台";
  /** 开机那阵广播、三分钟内的内存紧张过去以后就还原 */
  static final long MS = 180_000;
  /**
   * 上限 25：安卓拿一半（12 个）给空进程，剩下的给有界面的缓存进程。再少，刚收完广播的进程马上又被另一条广播拉起来，反而多花。
   * 后一个是解锁以后多久才开始收，默认 600000 毫秒；不改它，上限不起作用
   */
  private static final String[][] SET = {{"max_cached_processes", "25"}, {"no_kill_cached_processes_post_boot_completed_duration_millis", "1"}};

  private BootTrim() {}

  /** 退出码不是 0 = 没写成。打印现在的值，进日志 */
  static String on() {
    StringBuilder b = new StringBuilder("rc=0\n");
    for (String[] s : SET) {
      b.append("v=$(device_config get activity_manager ").append(s[0]).append(")\n")
          .append("case \"$v\" in ''|null) device_config put activity_manager ").append(s[0]).append(' ').append(s[1]).append(" || rc=1;; esac\n")
          .append("echo \"").append(s[0]).append("=$(device_config get activity_manager ").append(s[0]).append(")\"\n");
    }
    return b.append("exit $rc\n").toString();
  }

  /** 只删我们写的，没有就什么也不做 */
  static String off() {
    StringBuilder b = new StringBuilder("rc=0\n");
    for (String[] s : SET) {
      b.append("v=$(device_config get activity_manager ").append(s[0]).append(") || rc=1\n")
          .append("if [ \"$v\" = ").append(s[1]).append(" ]; then device_config delete activity_manager ").append(s[0]).append(" >/dev/null && echo ").append(s[0]).append(" || rc=1; fi\n");
    }
    return b.append("exit $rc\n").toString();
  }
}
