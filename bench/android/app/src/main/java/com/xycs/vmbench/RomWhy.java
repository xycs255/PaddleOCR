package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 厂商系统的系统日志里，进程自己说了为什么退出的那几句。摘要里别的地方只看得到「zygote 退出了几次」，原因要翻几兆的日志；
 * 摘出来放在前面，只贴摘要也够查。只有纯逻辑，认 logcat -v threadtime 的行。
 */
final class RomWhy {
  static final String TITLE = "==厂商系统：为什么退出==";
  static final int MAX = 4000;
  /** 一条最多几行（第一行是什么事，后面是调用栈的头几帧） */
  private static final int LINES = 6;
  private static final int MAX_KINDS = 400;

  // 日志是虚拟机写的，什么都可能有：正则不能有会变成平方的写法，一行、一份、一条都有上限
  private static final Pattern LINE = Pattern.compile("(?:\\d{4}-)?\\d\\d-\\d\\d (\\d\\d:\\d\\d:\\d\\d)\\.\\d+ +(\\d+) +(\\d+) ([VDIWEF]) ([^:]*): ?(.*)");
  private static final Pattern DIED = Pattern.compile("Fatal signal (\\d+ \\(\\w+\\)).* in tid \\d+ \\(([^)]*)\\), pid \\d+ \\(([^)]*)\\).*");
  private static final Pattern WAIT = Pattern.compile("(?:Waiting for service '?|Waited one second for )([^' ]+).*");
  /** ART、libbase 给每一行都加的「文件:行号] 」 */
  private static final Pattern WHERE = Pattern.compile("[\\w./+-]{1,120}:\\d+\\] ?");
  /** 系统服务死了 = 整个安卓重来；一个应用死了排后面 */
  private static final int SYSTEM = 0, ABORT = 1, APP = 2, WAITING = 3;
  private static final int LINE_MAX = 4000, TEXT_MAX = 300;
  private static final long FILE_MAX = 8L << 20;

  private static final class Item {
    final int rank;
    final String who;
    final List<String> text = new ArrayList<>();
    int seq, n = 1, lastSeq;
    String first, last;
    /** 调用栈开始了：再来别的文字就是另一段 */
    boolean frames;

    Item(int seq, int rank, String at, String who, String text) {
      this.seq = this.lastSeq = seq;
      this.rank = rank;
      this.first = this.last = at;
      this.who = who;
      add(text);
    }

    void add(String s) {
      text.add(LogDigest.cut(s, TEXT_MAX));
    }

    /** 看是不是同一件事：地址、编号每次都不一样 */
    String key() {
      return rank + String.join("\n", text).replaceAll("0x[0-9a-fA-F]+|\\d+", "#");
    }
  }

  private final Map<String, Item> items = new LinkedHashMap<>();
  private int seq;
  /** 正在往下收的几行：进程号/线程号/标签 → 那一条。早的在前 */
  private final Map<String, Item> open = new LinkedHashMap<>();
  /** 自己说过原因的进程，后面的「Fatal signal 6」就不用再说一遍 */
  private final Set<String> said = new HashSet<>();

  /** boot.txt.7 … boot.txt，早的在前；一个都没有是空串 */
  static String of(List<File> logs) {
    RomWhy w = new RomWhy();
    for (File f : logs) {
      try (Reader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
        StringBuilder b = new StringBuilder();
        long n = 0;
        for (int c; n < FILE_MAX && (c = r.read()) >= 0; n++) {
          if (c == '\n') {
            w.line(b.toString());
            b.setLength(0);
          } else if (b.length() < LINE_MAX) b.append((char) c);
        }
        w.line(b.toString());
      } catch (IOException ignored) {  // 正开着时会轮换：读得到多少算多少
      }
    }
    return w.section();
  }

  void line(String l) {
    Matcher m = LINE.matcher(l);
    if (!m.matches()) return;
    String at = m.group(1), pid = m.group(2), tag = m.group(5).trim(), msg = m.group(6), key = pid + "/" + m.group(3) + "/" + tag;
    char level = m.group(4).charAt(0);
    if (level == 'F') {
      fatal(at, pid, tag, msg, key);
      return;
    }
    if (tag.equals("ServiceManagerCppClient") || tag.equals("HidlServiceManagement") || tag.equals("ServiceManager")) {
      Matcher w = WAIT.matcher(msg);
      if (w.matches()) close(new Item(seq++, WAITING, at, "pid " + pid, w.group(1)));
      return;
    }
    if (level != 'E' && level != 'W') return;
    String t = msg.trim();
    int rank = tag.equals("AndroidRuntime") && t.contains("FATAL EXCEPTION") ? t.contains("SYSTEM PROCESS") ? SYSTEM : APP
        : tag.equals("System") && t.contains("Failure starting system services") || tag.equals("Zygote") && t.contains("died with")
        || tag.equals("SystemServer") && t.contains("BOOT FAILURE") ? SYSTEM : -1;
    if (rank >= 0) {
      finish(key);
      begin(key, new Item(seq++, rank, at, tag, t.replace("*", "").trim()));
      return;
    }
    if (tag.equals("Watchdog") && t.contains("WATCHDOG KILLING") || t.contains("SF driver hang") || t.contains("for surfaceflinger hang")) {
      close(new Item(seq++, SYSTEM, at, tag, t.replace("*", "").trim()));
      return;
    }
    Item i = open.get(key);
    if (i != null && !java(i, t)) finish(key);
  }

  /** 接在 Java 崩溃后面的一行。false = 已经是别的事了 */
  private static boolean java(Item i, String t) {
    boolean frame = t.startsWith("at "), cause = t.startsWith("Caused by: ");
    if (t.isEmpty() || t.startsWith("... ") || t.startsWith("****")) return true;
    if (i.text.size() == 1 && (t.startsWith("Process: ") || t.startsWith("PID: "))) {
      i.text.set(0, LogDigest.cut(i.text.get(0) + "，" + t, TEXT_MAX));
      return true;
    }
    if (!frame && !cause && i.text.size() > 1) return !i.frames;  // 异常信息有好几行时只留第一行，调用栈在它们后面
    if (cause) while (i.text.size() > LINES - 3) i.text.remove(i.text.size() - 1);  // 最里面那个原因比外面的几帧要紧
    i.frames |= frame;
    if (i.text.size() < LINES) i.add(t);
    return true;
  }

  private void fatal(String at, String pid, String tag, String msg, String key) {
    if (tag.equals("DEBUG") || tag.startsWith("crash_dump") || msg.contains("runtime.cc:")) return;
    Matcher d = DIED.matcher(msg);
    if (!d.matches()) {
      // 一次中止可以打几十行（JNI 的带整段调用栈）：同一个线程接着说的算一条
      String t = WHERE.matcher(msg).replaceFirst("").trim();
      Item i = open.get(key);
      if (t.isEmpty()) return;
      if (i == null) begin(key, new Item(seq++, ABORT, at, tag, msg.trim()));
      else if (i.text.size() < LINES) i.add(t);
      if (said.size() > 256) said.clear();
      said.add(pid);
    } else if (!said.remove(pid) || !d.group(1).startsWith("6 ")) {
      close(new Item(seq++, ABORT, at, d.group(3), "线程 " + d.group(2) + "，signal " + d.group(1)));
    }
  }

  private void begin(String key, Item i) {
    open.put(key, i);
    if (open.size() > 64) finish(open.keySet().iterator().next());
  }

  private void finish(String key) {
    Item i = open.remove(key);
    if (i != null) close(i);
  }

  private void close(Item i) {
    Item old = items.get(i.key());
    if (old == null) {
      if (items.size() < MAX_KINDS) items.put(i.key(), i);
      return;
    }
    old.n++;
    if (i.seq < old.seq) {
      old.seq = i.seq;
      old.first = i.first;
    } else if (i.seq > old.lastSeq) {
      old.lastSeq = i.seq;
      old.last = i.first;
    }
  }

  String section() {
    for (String k : new ArrayList<>(open.keySet())) finish(k);
    StringBuilder b = new StringBuilder();
    List<Item> l = new ArrayList<>(items.values());
    l.sort((x, y) -> x.rank != y.rank ? x.rank - y.rank : x.seq - y.seq);
    int left = 0;
    for (Item i : l) {
      StringBuilder s = new StringBuilder(i.first).append(i.n > 1 ? " 起 " + i.n + " 次（最后 " + i.last + "）" : "").append(' ');
      if (i.rank == WAITING) s.append("在等服务 ").append(LogDigest.cut(i.text.get(0), 200)).append("（").append(i.who).append("）\n");
      else {
        s.append(i.who).append("：").append(LogDigest.cut(i.text.get(0), 300)).append('\n');
        for (int k = 1; k < i.text.size(); k++) s.append("    ").append(LogDigest.cut(i.text.get(k), k == 1 ? 300 : 160)).append('\n');
      }
      if (left > 0 || b.length() + s.length() > MAX) left++;
      else b.append(s);
    }
    if (b.length() == 0) return "";
    return TITLE + "\n" + b + (left > 0 ? "（还有 " + left + " 种没放，在完整日志里）\n" : "");
  }
}
