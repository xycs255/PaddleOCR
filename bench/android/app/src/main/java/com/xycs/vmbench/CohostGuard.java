package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 正式开机的看护：带着「同址加速」开机出了问题，就把加速全关掉，下次开机不带；不带加速的同址模式连着两次没开完机，
 * 下一次先用安全模式开一次（运行模式选项不改）。用户自己停的不算。
 *
 * <p>一次开机一个对象，只有纯逻辑：引擎把控制台的行、开完机、进程结束告诉它，它回答该做什么（{@link #NONE} 等），
 * 每次开机最多要求做一次。写开关、提示用户由引擎做。
 */
final class CohostGuard {
  static final int NONE = 0;
  /** 加速全部关掉 */
  static final int ACCEL_OFF = 1;
  /** 同址模式这次没开完机，记一次 */
  static final int MODE_FAIL = 2;
  /** 同址模式开完机了，次数清零 */
  static final int MODE_OK = 3;

  /** 连着这么多次没开完机，下一次用安全模式 */
  static final int FAILS = 2;
  /** 这么久还没开完机就当没成（虚拟机不停，只管下一次开机）。正常几分钟，第一次开机要格式化 /data 也远不到 */
  static final long SLOW_MS = 10 * 60_000L;

  /** 选了同址模式、最后也真是同址模式（附加内核参数里手写的 cohost= 不算：改选项管不了它） */
  private final boolean mode;
  /** 由开关带进来的加速的名字；空 = 没带 */
  final List<String> accel;
  private boolean done, acted;
  private String why;

  CohostGuard(boolean mode, List<String> accel) {
    this.mode = mode;
    this.accel = Collections.unmodifiableList(new ArrayList<>(accel));
  }

  /**
   * 这条命令行本来就不会开到桌面：vinit 跑完测试程序就关机（GPU 转发自检、手写的 vm.cohost_selftest）。这种开机不看护，
   * 不然每测一次都算一次开机失败。
   */
  static boolean testBoot(List<String> cmd) {
    return RunMode.hasKey(cmd, "vm.cohost_selftest_poweroff") || "only".equals(RunMode.knobValue(cmd, "vm.gpu.selftest"));
  }

  /** 最近一次要求做事的原因 */
  synchronized String why() {
    return why;
  }

  private int act(String w) {
    if (acted) return NONE;
    if (!accel.isEmpty()) {
      acted = true;
      why = w;
      return ACCEL_OFF;
    }
    if (mode && !done) {
      acted = true;
      why = w;
      return MODE_FAIL;
    }
    return NONE;
  }

  /**
   * 控制台的一行。只有带着加速时才当场处理（内核停了、丢了同址进程，开没开完机都算）；不带加速的等 {@link #ended}：
   * 那边要的是「没开完机」，丢一个进程不一定开不完。asked = 用户正在关机 / 重启：那时死掉的进程不算。
   */
  synchronized int line(String raw, boolean asked) {
    if (asked || accel.isEmpty() || acted) return NONE;
    // 内核的话都在行首；控制台回显的命令行（自动诊断里有 grep "cohost: lost"）不在行首，匹配不到
    if (raw.length() < 12 || raw.indexOf("cohost: ") < 0 && raw.indexOf("Kernel panic") < 0) return NONE;
    String f = CohostCheck.fatal(CohostCheck.strip(raw));
    return f == null ? NONE : act(f);
  }

  synchronized int booted() {
    done = true;
    return mode ? MODE_OK : NONE;
  }

  /** 太久没开完 */
  synchronized int slow() {
    return done ? NONE : act("开机超过 " + SLOW_MS / 60_000 + " 分钟还没开完");
  }

  /** 进程结束了（或者虚拟机自己要求重启）。asked = 用户让它停 / 重启的 */
  synchronized int ended(boolean asked, String stage) {
    return done || asked ? NONE : act("还没开完机虚拟机就停了，停在「" + stage + "」");
  }

  // ---- 连着几次没开完（引擎按虚拟机存一个数） ----

  static int nextFails(int fails, int action) {
    return action == MODE_FAIL ? Math.min(fails + 1, FAILS) : action == MODE_OK ? 0 : fails;
  }

  /** 这次开机要不要改用安全模式；用了就把次数清零（只这一次） */
  static boolean safeNow(int fails) {
    return fails >= FAILS;
  }

  // ---- 给人看的话。会写进 last.log：不能出现摘要当成崩溃的字样（Kernel panic、died、watchdog……） ----

  /** 日志行的开头 */
  static final String TAG = "同址保护：";

  static String accelText(String vm, String why, List<String> names) {
    return "「" + vm + "」带着同址加速开机出了问题：" + why + "。已经把加速全部关掉（" + join(names) + "），下次开机不带。想知道是哪一项，跑一遍「" + CohostCheck.TITLE + "」";
  }

  static String failText(String vm, String why, int fails) {
    return "「" + vm + "」用同址模式没开完机（第 " + fails + " 次）：" + why
        + (safeNow(fails) ? "。下次开机先用安全模式开一次，运行模式选项不改" : "");
  }

  static String safeText(String vm) {
    return "「" + vm + "」用同址模式连着 " + FAILS + " 次没开完机，这一次先用安全模式开。运行模式选项没改，下次开机还是同址模式";
  }

  static String killedText(String names) {
    return "上次带着同址加速开机，还没开完 App 就没了（被系统杀掉，或者手机重启了）。为了稳妥，加速已经全部关掉（" + names + "）";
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
