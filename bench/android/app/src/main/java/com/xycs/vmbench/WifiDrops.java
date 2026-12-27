package com.xycs.vmbench;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模拟 Wi-Fi 断开（内核的 {@code um_wifi: disconnected, reason 3, by kworker/u16:3/77}，补丁 0192；以前的内核没有 by）：
 * 诊断摘要里说断了几次、隔多久、谁断的；断的时候存一小段系统日志，等到分享的时候早被冲掉了。
 * 一个对象只管一件：摘要用的是 {@link #add} 和 {@link #lines}，引擎用的是 {@link #take} 和 {@link #save}。
 */
final class WifiDrops {
  static final String KERNEL = "um_wifi: ", DOWN = KERNEL + "disconnected, reason ", UP = KERNEL + "connected";
  static final String TITLE = "Wi-Fi 断开", FILE = "wifi-drop.txt";
  static final int MAX = 500;
  /** 断了以后等这么久再存，好把怎么连回来的也收进去；正在滑的话再让一让，最多这么久 */
  static final long AFTER = 3_000, YIELD = 20_000;
  /** 每次开机前几次都存；再往后隔这么久最多一次，一共最多这么多次 */
  static final int FIRST = 3, MOST = 12;
  static final long EVERY = 600_000, GAP = 30_000;
  /** 一次最多留开头这么多行、最后这么多行。一加的 Wi-Fi 服务平常五秒就能写九十几行，开头留少了，断开那一刻反而被略去 */
  static final int HEAD = 140, TAIL = 60;
  /** 一行最多几个字。虚拟机里先留到 RAW，遮过名字再截到 WIDE：先截的话，名字只剩半截就认不出来、遮不掉了 */
  private static final int WIDE = 240, RAW = 800;
  private static final int SHOW = 6;
  private static final Pattern LINE = Pattern.compile("(\\d{1,5})(?:, by (.{1,40})/(\\d{1,9}))?\\s*");

  // ---- 诊断摘要 ----

  private final List<Double> at = new ArrayList<>(), kept = new ArrayList<>();
  private final Map<String, Integer> by = new LinkedHashMap<>();
  private int n, ups, unnamed, minute;
  private double up = Double.NaN;

  void newBoot() {
    at.clear();
    kept.clear();
    by.clear();
    n = ups = unnamed = minute = 0;
    up = Double.NaN;
  }

  /** s 从 {@link #KERNEL} 起；sec 是第几秒，不知道是 NaN */
  void add(String s, double sec) {
    if (s.trim().equals(UP)) {
      if (n > 0) ups++;
      up = sec;
      return;
    }
    Matcher m = s.startsWith(DOWN) ? LINE.matcher(s.substring(DOWN.length())) : null;
    if (m == null || !m.matches()) return;
    n++;
    double on = sec - up;
    // 内核一分钟后的那次检查：定时器 61.4、63.5 秒到期，连接用掉 0.4–2 秒
    if (m.group(1).equals("3") && on > 57 && on < 65) minute++;
    if (at.size() < SHOW) {
      at.add(sec);
      kept.add(on);
    }
    up = Double.NaN;
    if (m.group(2) == null) unnamed++;
    else by.merge(who(m.group(2)), 1, Integer::sum);
  }

  private static String who(String comm) {
    return comm.startsWith("kworker") ? "内核自己（kworker）" : comm.equals("wpa_supplicant") ? "安卓（wpa_supplicant）" : LogDigest.cut(comm, 20);
  }

  List<String> lines() {
    List<String> l = new ArrayList<>();
    if (n == 0) return l;
    StringBuilder b = new StringBuilder("断开 ").append(n).append(" 次，又连上 ").append(ups).append(" 次：");
    for (int i = 0; i < at.size(); i++) {
      b.append(i == 0 ? "" : "、").append(sec(at.get(i))).append(" 秒");
      if (!Double.isNaN(kept.get(i))) b.append("（连了 ").append(sec(kept.get(i))).append(" 秒）");
    }
    l.add(b.append(n > at.size() ? " 等" : "").toString());
    if (!by.isEmpty()) {
      StringBuilder w = new StringBuilder("谁断的：");
      for (Map.Entry<String, Integer> e : by.entrySet()) w.append(w.length() > 4 ? "、" : "").append(e.getKey()).append(' ').append(e.getValue()).append(" 次");
      l.add(LogDigest.cut(w.toString(), 200));
    }
    if (unnamed > 0 && minute > 1) l.add("其中 " + minute + " 次是连上约一分钟就断：v167 的内核这样，是我们的毛病，之后的修了（补丁 0192）");
    else if (minute > 1) l.add("其中 " + minute + " 次是连上约一分钟就断：像内核检查频道没过，补丁 0192 应当修好了，请把完整日志发来");
    return l;
  }

  private static String sec(double s) {
    return Double.isNaN(s) ? "?" : String.format(Locale.ROOT, "%.1f", s);
  }

  // ---- 断的时候存一段 ----

  private int took;
  private long last;

  /** 这次断开要不要存；now 是开机后的毫秒数 */
  synchronized boolean take(long now) {
    if (took >= MOST || took > 0 && now - last < (took < FIRST ? GAP : EVERY)) return false;
    took++;
    last = now;
    return true;
  }

  /** 换了一次开机：上次的不要了 */
  synchronized void begin(File f) {
    took = 0;
    f.delete();
  }

  /**
   * 从 ago 秒以前起，和 Wi-Fi 有关的那些标签：前 {@link #HEAD} 行是怎么断的，后 {@link #TAIL} 行是怎么连回来的。
   * 按时间取，不按行数：有的应用一秒刷八千行。时间用虚拟机自己的钟
   */
  static String script(long ago) {
    return "logcat -d -b main,system -v threadtime -T \"$(($(date +%s) - " + ago + ")).000\" 2>&1 | awk -v h=" + HEAD + " -v k=" + TAIL + " '"
        + "/ [VDIWEF] (wpa_supplicant|wificond|[A-Za-z]*Wifi|WiFi|ClientMode|Supplicant|ConnectivityService|NetworkMonitor|IpClient|IpReachab|Dhcp|Netd|netd|OplusL3|OplusDisconnect|OplusNetwork|Smart_Assistant)/ || /^logcat: / {"
        + " s = substr($0, 1, " + RAW + "); if (n < h) print s; else t[n % k] = s; n++ }"
        + " END { if (n > h + k) print \"（中间略去 \" n - h - k \" 行）\"; for (i = (n > h + k ? n - k : h); i < n; i++) print t[i % k] }'\nexit 0";
  }

  /** 遮过名字以后，太长的行截短 */
  static String trim(String text) {
    StringBuilder b = new StringBuilder();
    for (String l : text.split("\n")) b.append(LogDigest.cut(l, WIDE)).append('\n');
    return b.toString().trim();
  }

  /** 接在后面写。text 已经遮过名字、地址，截过长短 */
  static void save(File f, String head, String text) throws IOException {
    try (OutputStream o = new FileOutputStream(f, true)) {
      o.write((head + "\n" + (text.isEmpty() ? "（这几秒里没有和 Wi-Fi 有关的系统日志）" : text) + "\n").getBytes(StandardCharsets.UTF_8));
    }
  }

  /** 分享完整日志时放进去 */
  static void write(File f, OutputStream out) throws IOException {
    if (f.length() == 0) return;
    out.write("\n==Wi-Fi 断开时的系统日志==\n".getBytes(StandardCharsets.UTF_8));
    Files.copy(f.toPath(), out);
  }
}
