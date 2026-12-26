package com.xycs.vmbench;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 「和真机对比」的固定部分：分几步、每步多久、结果文件怎么写怎么读。不依赖 Android。判定在 {@link GapScore}，流程在 {@link GapRun}，
 * 手机和虚拟机两头在 {@link GapBench}。
 *
 * <p>结果文件一行一条：「I 0 GAP cpu_one 307.8 Mops」= 哪一边（I 空手机，B 开着虚拟机的手机，V 虚拟机）、第几轮、程序原样的输出；
 * {@link #PRE} 开头的是 App 自己写的。写一行存一行，App 中途没了，前面的还在。
 */
final class Gap {
  static final String TITLE = "和真机对比", PRE = "gap: ", LIB = "libvmgap.so", APK = "near.apk", SCRIPT = "gap.sh";
  static final String SIDES = "IBV";
  /** 空手机、虚拟机至少几轮，见 {@link GapScore}；快速只插一轮开着虚拟机的手机，看它自己慢了多少 */
  static final int IDLE_FULL = 3, IDLE_QUICK = 2, BUSY_FULL = 3, BUSY_QUICK = 1, VM_ROUNDS = 3;
  /** 空手机的数一天内、同一个版本、同一个系统可以接着用 */
  static final long BASE_MS = 24L * 3600 * 1000;

  private Gap() {}

  /** 一步。app = 要开界面的，只有全套才做；秒数是估的，只用来算还要多久和定时限 */
  enum Step {
    CPU("计算和内存", "cpu,mem", false, 7, 3),
    FRAME("一帧的线程接力", "frame_idle,frame_load", false, 42, 16),
    LAUNCH("启动和文件", "launch,file", false, 7, 3),
    NET("网络", "", false, 8, 3),
    COLD("冷启动", "cold", true, 16, 0),
    HEAVY("冷启动（重）", "heavy", true, 20, 0),
    HOT("开界面", "hot", true, 15, 0),
    SCROLL("滑动", "scroll", true, 36, 0),
    GL("画图", "gl", true, 14, 0),
    TOUCH("触摸", "touch", true, 22, 0);

    final String title, arg;
    final boolean app;
    final int full, quick;

    Step(String title, String arg, boolean app, int full, int quick) {
      this.title = title;
      this.arg = arg;
      this.app = app;
      this.full = full;
      this.quick = quick;
    }

    int secs(boolean all) {
      return all ? full : quick;
    }

    /** 最多等多久 */
    long limitMs(boolean all) {
      return (30 + 4L * secs(all)) * 1000;
    }
  }

  static List<Step> steps(boolean all) {
    List<Step> r = new ArrayList<>();
    for (Step s : Step.values()) if (all || !s.app) r.add(s);
    return r;
  }

  static int idleRounds(boolean all) {
    return all ? IDLE_FULL : IDLE_QUICK;
  }

  static int busyRounds(boolean all) {
    return all ? BUSY_FULL : BUSY_QUICK;
  }

  static int roundSecs(boolean all) {
    int n = 0;
    for (Step s : steps(all)) n += s.secs(all) + (s.app ? 2 : 0);
    return n;
  }

  /** 从头到尾大约几秒；base = 手机的数接着用 */
  static int secs(boolean all, boolean base) {
    int n = (busyRounds(all) + VM_ROUNDS) * roundSecs(all);
    return base ? n + 10 : n + idleRounds(all) * roundSecs(all) + (all ? 150 : 60);
  }

  /** 「约 3 分半」 */
  static String about(int secs) {
    int half = Math.max(1, (secs + 15) / 30);
    return "约 " + (half == 1 ? "半分钟" : half / 2 + " 分" + (half % 2 == 1 ? "半" : "钟"));
  }

  static final class Report {
    final List<String> lines = new ArrayList<>();
    final GapScore score = new GapScore();
    final List<String> notes = new ArrayList<>();
    String app = "", vm = "", sys = "", end = "";
    long time;
    /** 全套 */
    boolean all;
    /** 装过别的版本以后，这是旧的 */
    boolean old;
    /** 空手机那几轮都做完了 */
    boolean based;
    /** 每一边量的时候最热到几级、有没有在充电 */
    private final int[] hot = new int[3];
    private boolean charged;

    static Report parse(String text) {
      Report r = new Report();
      for (String l : text.split("\n")) r.add(l);
      return r;
    }

    /** 没有这个文件、不是我们的：null。要读文件，别在界面线程调 */
    static Report load(File f) {
      if (!f.isFile()) return null;
      try (FileInputStream in = new FileInputStream(f)) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        for (int n; o.size() < 512 << 10 && (n = in.read(b)) > 0; ) o.write(b, 0, n);
        Report r = parse(new String(o.toByteArray(), StandardCharsets.UTF_8));
        return r.time == 0 ? null : r;
      } catch (IOException e) {
        return null;
      }
    }

    static String get(String line, String key) {
      int i = line.indexOf(" " + key + "=");
      if (i < 0) return "";
      int a = i + key.length() + 2, b = line.indexOf(' ', a);
      return b < 0 ? line.substring(a) : line.substring(a, b);
    }

    static long integer(String s) {
      try {
        return Long.parseLong(s);
      } catch (NumberFormatException e) {
        return 0;
      }
    }

    void add(String l) {
      if (l.startsWith(PRE)) {
        String x = l.substring(PRE.length() - 1);
        if (x.startsWith(" run v=1 ")) {
          app = get(x, "app");
          time = integer(get(x, "at"));
          all = get(x, "kind").equals("full");
          vm = get(x, "vm");
          sys = get(x, "sys");
        } else if (x.startsWith(" base_done")) based = true;
        else if (x.startsWith(" run_end ")) end = get(x, "why");
        else if (x.startsWith(" note ")) {
          String n = x.substring(6);
          if (notes.size() < 8 && !notes.contains(n)) notes.add(n);
        } else if (x.startsWith(" env ")) {
          int s = SIDES.indexOf(get(x, "side"));
          if (s < 0 || get(x, "side").isEmpty()) return;
          hot[s] = Math.max(hot[s], (int) integer(get(x, "thermal")));
          charged |= get(x, "charging").equals("1");
        } else return;
        lines.add(l);
        return;
      }
      int side = l.length() > 4 && l.charAt(1) == ' ' ? SIDES.indexOf(l.charAt(0)) : -1, sp = side < 0 ? -1 : l.indexOf(' ', 2);
      if (sp < 3) return;
      long round;
      try {
        round = Long.parseLong(l.substring(2, sp));
      } catch (NumberFormatException e) {
        return;
      }
      if (round < 0 || round > 99 || !l.startsWith("GAP", sp + 1)) return;
      lines.add(l);
      score.add(l.substring(sp + 1), (int) round, side);
    }

    /** 至少量到了一项：值得留 */
    boolean useful() {
      return !score.results().isEmpty();
    }

    boolean whole() {
      return end.equals("done");
    }

    /** 接着用的那几行：空手机的数 */
    List<String> base() {
      List<String> r = new ArrayList<>();
      for (String l : lines) if (l.startsWith("I ") || l.startsWith(PRE + "env side=I ")) r.add(l);
      return r;
    }

    /** 哪一档、有没有做完、热不热 */
    String env() {
      StringBuilder b = new StringBuilder(all ? "全套" : "快速");
      if (!whole()) b.append(end.isEmpty() ? "，App 中途没了" : end.equals("vm") ? "，虚拟机停了，没做完" : end.equals("wait") ? "，等太久，没做完" : end.equals("cancel") ? "，中途停了" : "，没做完");
      if (hot[0] > 1 || hot[2] > 1) b.append("，发热等级 手机 ").append(hot[0]).append("、虚拟机 ").append(hot[2]);
      if (charged) b.append("，量的时候在充电");
      return b.toString();
    }

    private String head() {
      return "App " + app + "，" + new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time)) + "，" + env() + (old ? "，是旧版本测的" : "") + "\n";
    }

    private String body() {
      StringBuilder b = new StringBuilder(head()).append(score.render());
      for (String n : notes) b.append("注意：").append(n).append('\n');
      return b.toString();
    }

    /** 诊断摘要里的一段，最多 max 个字：先丢最后面的（过线的、没判的在后面） */
    String section(int max) {
      String s = "==" + TITLE + "==\n" + body();
      if (s.length() <= max) return s;
      int cut = s.lastIndexOf('\n', max - 24);
      return cut < 0 ? "" : s.substring(0, cut) + "\n（还有的没放，在那一页复制）\n";
    }

    /** 「复制」：结论，加每一行原始输出 */
    String full() {
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n").append(body()).append("--原始输出（I 空手机，B 开着虚拟机的手机，V 虚拟机；后面是第几轮）--\n");
      for (String l : lines) b.append(l).append('\n');
      return b.toString();
    }
  }
}
