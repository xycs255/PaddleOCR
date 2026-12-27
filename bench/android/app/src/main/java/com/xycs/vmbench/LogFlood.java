package com.xycs.vmbench;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统日志里，同一个线程一秒内把同一句话刷上几百几千遍的（一加的浏览器没网时一秒八千多行，v167 那份日志的最后一段有一半是它）：
 * 分享时每秒只留前 {@link #KEEP} 遍，省下的地方留给别的（{@link #to}）；摘要里点名是谁（{@link #spins}）。
 * 只差数字的算同一句。各个线程的话会穿插，所以不看是不是挨着。
 */
final class LogFlood {
  static final int KEEP = 50, SPIN = 500;
  private static final int LINE_MAX = 64 << 10, SECOND = 14;

  private static final class Same {
    int n;
    String who, text;
  }

  /** 空转的一个线程 */
  private static final class Spin {
    String from, text;
    int secs, most, top;
    long lines;
  }

  private final Map<Long, Same> now = new HashMap<>();
  private final Map<String, Integer> spun = new HashMap<>();
  private final Map<String, Spin> spins = new LinkedHashMap<>();
  private String second = "";
  long lines, dropped;

  /** 「12-27 16:55:25.123  5762  7471 I 标签: 话」；不是这个样子的返回 false */
  private static boolean stamped(CharSequence s) {
    return s.length() > 30 && s.charAt(2) == '-' && s.charAt(5) == ' ' && s.charAt(8) == ':' && s.charAt(11) == ':' && s.charAt(14) == '.' && s.charAt(18) == ' ';
  }

  /** 进程号、线程号照算，后面的数字不算 */
  private static long hash(CharSequence s, int from) {
    long h = 1125899906842597L;
    int word = 0;
    boolean in = false;
    for (int i = from; i < s.length(); i++) {
      char c = s.charAt(i);
      if (word < 2) {
        if (c != ' ' && !in) in = true;
        else if (c == ' ' && in) {
          in = false;
          word++;
        }
      } else if (c >= '0' && c <= '9') continue;
      h = 31 * h + c;
    }
    return h;
  }

  /** 这是这一秒里的第几遍；0 = 看不出来。换了一秒先把上一秒的说完（left 里） */
  private int see(String l, List<String> left) {
    if (!stamped(l)) return 0;
    lines++;
    if (!l.startsWith(second) || second.isEmpty()) {
      over(left);
      second = l.substring(0, SECOND);
    }
    Same x = now.computeIfAbsent(hash(l, 18), k -> new Same());
    if (++x.n == KEEP) {
      String[] f = l.substring(18).trim().split(" +", 3);
      x.who = f[0] + " " + f[1];
      x.text = f.length < 3 ? "" : f[2];
    }
    return x.n;
  }

  /** 这一秒完了 */
  private void over(List<String> left) {
    for (Same x : now.values()) {
      if (x.n > KEEP && left != null) left.add("（" + second.substring(6) + " 这一秒里，线程 " + x.who + " 同样的话还有 " + (x.n - KEEP) + " 行，略去：" + LogDigest.cut(GuestShell.show(x.text), 80) + "）");
      if (x.n < SPIN) continue;
      spun.merge(x.who, x.n, Integer::sum);
      Spin s = spins.get(x.who);
      if (s == null) {
        if (spins.size() >= 50) continue;
        spins.put(x.who, s = new Spin());
        s.from = second.substring(6);
      }
      if (x.n > s.top) {
        s.top = x.n;
        s.text = x.text;
      }
    }
    for (Map.Entry<String, Integer> e : spun.entrySet()) {
      Spin s = spins.get(e.getKey());
      if (s == null) continue;
      s.secs++;
      s.lines += e.getValue();
      s.most = Math.max(s.most, e.getValue());
    }
    now.clear();
    spun.clear();
  }

  // ---- 摘要 ----

  /** 只数，不改 */
  void add(String l) {
    see(l, null);
  }

  /** 每个空转的线程一行，最多 3 行；names：进程号 → 进程名 */
  List<String> spins(Map<String, String> names) {
    over(null);
    List<Map.Entry<String, Spin>> l = new ArrayList<>(spins.entrySet());
    l.sort((a, b) -> Long.compare(b.getValue().lines, a.getValue().lines));
    List<String> out = new ArrayList<>();
    for (Map.Entry<String, Spin> e : l) {
      if (out.size() == 3) break;
      Spin s = e.getValue();
      String[] id = e.getKey().split(" ");
      String name = names.get(id[0]);
      out.add((name == null ? "进程 " + id[0] : name + "（进程 " + id[0] + "）") + " 的线程 " + id[1] + "：" + s.from + " 起有 " + s.secs + " 秒在空转，最多一秒 " + s.most + " 行，一共 " + s.lines
          + " 行，占收到的系统日志 " + Math.max(1, 100 * s.lines / Math.max(1, lines)) + "%：" + LogDigest.cut(s.text, 80));
    }
    return out;
  }

  // ---- 分享 ----

  /** 写给它的日志，去掉重复的再写给 out（一个字节一个字符，不是 UTF-8 的也原样）。写完要 close：它不关 out */
  OutputStream to(OutputStream out) {
    return new OutputStream() {
      private final ByteArrayOutputStream line = new ByteArrayOutputStream();
      private final List<String> left = new ArrayList<>();
      private boolean raw;  // 太长的一行：直接写过去，到换行为止

      @Override
      public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        for (int i = off, end = off + len; i < end; ) {
          int k = i;
          while (k < end && b[k] != '\n') k++;
          boolean whole = k < end;
          int n = (whole ? k + 1 : k) - i;
          if (raw) out.write(b, i, n);
          else line.write(b, i, n);
          if (whole && !raw) one();
          else if (!raw && line.size() > LINE_MAX) {
            say();
            line.writeTo(out);
            line.reset();
            raw = true;
          }
          if (whole) raw = false;
          i += n;
        }
      }

      private void one() throws IOException {
        int n = see(line.toString("ISO-8859-1"), left);
        say();
        if (n > KEEP) dropped++;
        else line.writeTo(out);
        line.reset();
      }

      private void say() throws IOException {
        for (String s : left) out.write((s + "\n").getBytes(StandardCharsets.UTF_8));
        left.clear();
      }

      @Override
      public void close() throws IOException {
        if (line.size() > 0) one();
        over(left);
        say();
      }
    };
  }
}
