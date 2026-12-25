package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 正式开机的看护：带着「同址加速」开到了桌面，内核却停过、丢过同址进程，就把加速开关全关掉，下次开机不带。
 * 没开到桌面的归 {@link BootDoctor} 管（它只改那一次怎么开，不动开关），这里先记着，不插手。用户自己停的不算。
 *
 * <p>一次开机一个对象，只有纯逻辑：引擎把控制台的行、开完机告诉它，它回答该做什么，每次开机最多要求做一次。
 * 写开关、提示用户由引擎做。
 */
final class CohostGuard {
  static final int NONE = 0;
  /** 加速全部关掉 */
  static final int ACCEL_OFF = 1;

  /** 这么久还没开完机就说一声（虚拟机不停）。正常几分钟，第一次开机要格式化 /data 也远不到 */
  static final long SLOW_MS = 10 * 60_000L;

  /** 由开关带进来的加速的名字；空 = 没带 */
  final List<String> accel;
  private boolean done, acted;
  private String why;

  CohostGuard(List<String> accel) {
    this.accel = Collections.unmodifiableList(new ArrayList<>(accel));
  }

  /**
   * 这条命令行本来就不会开到桌面：vinit 跑完测试程序就关机（GPU 转发自检、手写的 vm.cohost_selftest、vm.kcheck）。这种开机不看护，
   * 不然每测一次都算一次开机失败。
   */
  static boolean testBoot(List<String> cmd) {
    return RunMode.hasKey(cmd, "vm.cohost_selftest_poweroff") || "only".equals(RunMode.knobValue(cmd, "vm.gpu.selftest"))
        || "only".equals(RunMode.knobValue(cmd, "vm.kcheck"));
  }

  /** 最近一次要求做事的原因 */
  synchronized String why() {
    return why;
  }

  private int act() {
    if (!done || why == null || acted) return NONE;
    acted = true;
    return ACCEL_OFF;
  }

  /** 控制台的一行。asked = 用户正在关机 / 重启：那时死掉的进程不算 */
  synchronized int line(String raw, boolean asked) {
    if (asked || accel.isEmpty() || why != null) return NONE;
    // 内核的话都在行首；控制台回显的命令行（自动诊断里有 grep "cohost: lost"）不在行首，匹配不到
    if (raw.length() < 12 || raw.indexOf("cohost: ") < 0 && raw.indexOf("Kernel panic") < 0) return NONE;
    why = CohostCheck.fatal(CohostCheck.strip(raw));
    return act();
  }

  /** 到桌面了；路上丢过进程的，这时处理 */
  synchronized int booted() {
    done = true;
    return act();
  }

  // ---- 给人看的话。会写进 last.log：不能出现摘要当成崩溃的字样（Kernel panic、died、watchdog……） ----

  /** 日志行的开头 */
  static final String TAG = "同址保护：";

  static String accelText(String vm, String why, List<String> names) {
    return "「" + vm + "」带着同址加速开机出了问题：" + why + "。已经把加速全部关掉（" + join(names) + "），下次开机不带。想知道是哪一项，跑一遍「" + CohostCheck.TITLE + "」";
  }

  static String killedText(String names) {
    return killedText(names, null);
  }

  /** x 是系统的退出记录；没有就两种可能都说 */
  static String killedText(String names, AppExit x) {
    return "上次带着同址加速开机，还没开完 App 就没了（" + (x == null || x.raw == null ? "被系统杀掉，或者手机重启了" : x.words) + "）。为了稳妥，加速已经全部关掉（" + names + "）";
  }

  static String join(List<String> l) {
    StringBuilder b = new StringBuilder();
    for (String s : l) b.append(b.length() > 0 ? "、" : "").append(s);
    return b.toString();
  }

  /** 存下来的说明：时间和哪台虚拟机，加上面的一句话 */
  static final class Note {
    final long time;
    final String vm, text;

    Note(long time, String vm, String text) {
      this.time = time;
      this.vm = vm;
      this.text = text;
    }

    String toText() {
      return time + "\t" + vm + "\t" + text.replace('\t', ' ').replace('\n', ' ');
    }

    static Note parse(String s) {
      if (s == null) return null;
      String[] p = s.split("\t", 3);
      try {
        return p.length < 3 ? null : new Note(Long.parseLong(p[0]), p[1], p[2]);
      } catch (NumberFormatException e) {
        return null;
      }
    }

    /** 诊断摘要里的一节 */
    String section() {
      return "==同址保护==\n" + new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(new java.util.Date(time)) + " " + text + "\n";
    }
  }
}
