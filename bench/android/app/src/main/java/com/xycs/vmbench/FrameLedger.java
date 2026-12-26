package com.xycs.vmbench;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 帧账：桌面、系统界面、合成器的主线程和画图线程，每一秒的时间花在哪。数据是 vmgap 的 --ledger（android/perf/vmgap.c）在虚拟机里记的，
 * 这里只读、只排版，不依赖 Android。时刻写到秒，好和系统日志里的 Davey 行对。
 *
 * <p>「在跑」「等核」是虚拟机的内核记的，准；其余的是每 20 毫秒看一眼按次数分的，一秒 50 次，差几个百分点正常。
 * 等页表锁、缺页分不开，要看内核自己的账：都在「内核里」。
 */
final class FrameLedger {
  static final String TITLE = "帧账";
  /** 键、名字；次序和界面上一样 */
  private static final String[][] KIND = {{"run", "在跑"}, {"wait", "等核"}, {"binder", "等别的进程"}, {"futex", "等锁或别的线程"}, {"disk", "等盘"}, {"kern", "内核里"}, {"other", "别的"}};

  private static final class Sec {
    long at;
    int th;
    final Map<String, Long> v = new LinkedHashMap<>();

    long get(String k) {
      Long x = v.get(k);
      return x == null ? 0 : x;
    }

    /** 不是在等活干的时间 */
    long busy() {
      long n = 0;
      for (String[] k : KIND) n += get(k[0]);
      return n;
    }
  }

  static final class Row {
    final String name, text;

    Row(String name, String text) {
      this.name = name;
      this.text = text;
    }
  }

  long time;
  String app = "";
  private String home = "";
  private final Map<Integer, String> now = new LinkedHashMap<>();
  private final Map<String, List<Sec>> secs = new LinkedHashMap<>();
  private boolean moved;

  static FrameLedger load(File f) {
    if (!f.isFile()) return null;
    try (FileInputStream in = new FileInputStream(f)) {
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      byte[] b = new byte[8192];
      for (int n; o.size() < 512 << 10 && (n = in.read(b)) > 0; ) o.write(b, 0, n);
      return parse(new String(o.toByteArray(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      return null;
    }
  }

  static FrameLedger parse(String text) {
    FrameLedger r = new FrameLedger();
    for (String l : text.split("\n")) r.add(l.trim());
    return r.time == 0 ? null : r;
  }

  private void add(String l) {
    String[] f = l.split(" +");
    try {
      if (f[0].equals("LED-RUN")) {
        app = Gap.Report.get(l, "app");
        time = Gap.Report.integer(Gap.Report.get(l, "at"));
      } else if (f[0].equals("LED-HOME") && f.length > 1) home = f[1];
      else if (f[0].equals("LED-TH") && f.length >= 6) {
        moved |= now.put(Integer.parseInt(f[1]), name(f[2], f[3])) != null;
      } else if (f[0].equals("LED") && f.length > 4) {
        Sec s = new Sec();
        s.at = Long.parseLong(f[1]);
        s.th = Integer.parseInt(f[2]);
        for (int i = 3; i < f.length; i++) {
          int e = f[i].indexOf('=');
          if (e > 0) s.v.put(f[i].substring(0, e), Long.parseLong(f[i].substring(e + 1)));
        }
        String n = now.get(s.th);
        if (n == null) return;
        List<Sec> k = secs.get(n);
        if (k == null) secs.put(n, k = new ArrayList<>());
        k.add(s);
      }
    } catch (NumberFormatException ignored) {  // 半行：虚拟机中途停了
    }
  }

  private String name(String proc, String th) {
    String p = proc.equals("surfaceflinger") ? "合成器" : proc.equals("com.android.systemui") ? "系统界面" : proc.equals(home) ? "桌面" : proc;
    return p + (th.equals("main") ? "主线程" : "画图线程");
  }

  private static String parts(Sec s, long all) {
    StringBuilder b = new StringBuilder();
    for (String[] k : KIND) {
      long v = s.get(k[0]) * 100 / Math.max(1, all);
      if (v > 0) b.append(b.length() == 0 ? "" : "，").append(k[1]).append(' ').append(v).append('%');
    }
    return b.length() == 0 ? "几乎都闲着" : b.toString();
  }

  private static Sec sum(List<Sec> l) {
    Sec t = new Sec();
    for (Sec s : l) for (Map.Entry<String, Long> e : s.v.entrySet()) t.v.put(e.getKey(), t.get(e.getKey()) + e.getValue());
    return t;
  }

  /** 每个线程一行：一共的比例，最忙的那一秒 */
  List<Row> rows() {
    List<Row> r = new ArrayList<>();
    for (Map.Entry<String, List<Sec>> e : secs.entrySet()) {
      Sec t = sum(e.getValue()), top = e.getValue().get(0);
      for (Sec s : e.getValue()) if (s.busy() > top.busy()) top = s;
      long n = Math.max(1, e.getValue().size());
      r.add(new Row(e.getKey(), parts(t, t.get("ms")) + "；每秒缺页 " + t.get("minflt") / n + " 次"
          + (top.busy() * 5 > top.get("ms") ? "。最忙的一秒 " + clock(top.at) + "：" + parts(top, top.get("ms")) : "")));
    }
    return r;
  }

  private static String clock(long at) {
    return new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new java.util.Date(at * 1000));
  }

  String head() {
    return new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time)) + "，App " + app + (moved ? "，中间有应用重开过" : "");
  }

  String section(int max) {
    StringBuilder b = new StringBuilder("==" + TITLE + "==\n").append(head()).append('\n');
    for (Row r : rows()) {
      if (b.length() + r.name.length() + r.text.length() + 2 > max) break;
      b.append(r.name).append("：").append(r.text).append('\n');
    }
    return b.toString();
  }

  /** 每一秒每个线程一行；几乎闲着的不写 */
  String full() {
    StringBuilder b = new StringBuilder(section(Integer.MAX_VALUE)).append("--每一秒（毫秒；空闲九成以上的不写）--\n");
    List<String> names = new ArrayList<>(secs.keySet());
    java.util.TreeMap<Long, StringBuilder> at = new java.util.TreeMap<>();
    for (String n : names) {
      for (Sec s : secs.get(n)) {
        if (s.busy() * 10 < s.get("ms")) continue;
        StringBuilder l = at.get(s.at);
        if (l == null) at.put(s.at, l = new StringBuilder());
        l.append(clock(s.at)).append(' ').append(n);
        for (String[] k : KIND) if (s.get(k[0]) > 0) l.append(' ').append(k[1]).append(' ').append(s.get(k[0]));
        l.append(" 闲 ").append(s.get("idle")).append(" 缺页 ").append(s.get("minflt")).append(s.get("majflt") > 0 ? " 读盘缺页 " + s.get("majflt") : "").append('\n');
      }
    }
    for (StringBuilder l : at.values()) b.append(l);
    return b.toString();
  }
}
