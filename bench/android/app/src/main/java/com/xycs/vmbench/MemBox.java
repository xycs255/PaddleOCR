package com.xycs.vmbench;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 黑匣子：最近几行内存账，随时写进一个小文件。App 被手机关掉时什么都来不及说，下次打开时从这里读出「上次被关前」是什么样（{@link AppExit} 的那一节），
 * {@link MemCap#killed} 也照它定下次让多少。写完的字进了手机内核的缓存，App 被杀也还在，所以不用逼着存储写下去。
 */
final class MemBox {
  /** 留几行、两行至少隔多久（最后一行随时换成新的）；被关以前这么久里最高的合计才算数：手机是超过线一阵才动手的 */
  static final int ROWS = 9, EACH = 190;
  static final long ROW_MS = 10_000, TOP_MS = 60_000;

  /** 读出来的 */
  static final class Last {
    /** 最后一眼在不在后台；最后一分钟里合计最高多少 MB；那时的线（没有是 0） */
    final boolean back;
    final long top, line;
    final List<String> rows;

    Last(boolean back, long top, long line, List<String> rows) {
      this.back = back;
      this.top = top;
      this.line = line;
      this.rows = rows;
    }

    /** 摘要里的几行 */
    List<String> say() {
      List<String> l = new ArrayList<>();
      l.add("上次被关前的内存（左边是开机后的秒数，单位 MB）：");
      l.addAll(rows);
      return l;
    }
  }

  private final File file;
  private final ArrayDeque<String> rows = new ArrayDeque<>();
  /** {什么时候, 合计} */
  private final ArrayDeque<long[]> tops = new ArrayDeque<>();
  private long rowAt = Long.MIN_VALUE;
  private boolean side;

  MemBox(File file) {
    this.file = file;
  }

  static File file(File ctl) {
    return new File(ctl.getPath() + ".box");
  }

  /** t = 开机以来的毫秒，total = 合计（不知道是 -1），line = 现在的线（没有是 0），keep = 这一行要留住，不让下一行换掉 */
  void put(long t, String row, long total, boolean back, long line, boolean keep) {
    if (back != side) tops.clear();  // 前台、后台的线不一样
    side = back;
    if (total > 0) tops.addLast(new long[] {t, total});
    while (!tops.isEmpty() && t - tops.peekFirst()[0] > TOP_MS) tops.removeFirst();
    long top = 0;
    for (long[] x : tops) top = Math.max(top, x[1]);
    if (!rows.isEmpty() && t - rowAt < ROW_MS) rows.removeLast();
    else rowAt = t;
    rows.addLast(String.format(Locale.ROOT, "%4d %s", t / 1000, LogDigest.cut(row.replace('\n', ' '), EACH)));
    if (keep) rowAt = Long.MIN_VALUE / 2;
    while (rows.size() > ROWS) rows.removeFirst();
    StringBuilder b = new StringBuilder("v1 back=").append(back ? 1 : 0).append(" top=").append(top).append(" line=").append(line).append('\n');
    for (String s : rows) b.append(s).append('\n');
    File t2 = new File(file.getPath() + ".tmp");
    try (FileOutputStream o = new FileOutputStream(t2)) {
      o.write(b.toString().getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      return;  // 手机空间满了：下一眼再写
    }
    if (!t2.renameTo(file)) t2.delete();
  }

  /** 没有、读不懂是 null */
  static Last read(File f) {
    try {
      if (!f.isFile() || f.length() > 16384) return null;
      String[] l = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n");
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("v1 back=([01]) top=(\\d{1,7}) line=(\\d{1,7})").matcher(l[0]);
      if (!m.matches() || l.length < 2) return null;
      List<String> rows = new ArrayList<>();
      for (int i = 1; i < l.length && i <= ROWS; i++) rows.add(l[i]);
      return new Last(m.group(1).equals("1"), Long.parseLong(m.group(2)), Long.parseLong(m.group(3)), rows);
    } catch (IOException e) {
      return null;
    }
  }
}
