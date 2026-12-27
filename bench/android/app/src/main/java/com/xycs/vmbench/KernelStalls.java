package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内核记的停顿，一次一行、说的是一个核（别的核照走，整台停住的少见）（arch/um/kernel/cohost_prof.c，参数 cohost_stall_log）：
 * {@code cohost: stall ms=<整数> cpu=<n> at=<函数或阶段> steal=<ms> irqs_off=<0|1>}。那边改了写法，这里一起改。诊断摘要里只列最长的几次。
 */
final class KernelStalls {
  static final String PREFIX = "cohost: stall ";
  static final int SHOW = 5, MAX = 700;
  private static final Pattern LINE = Pattern.compile("ms=(\\d{1,9}) cpu=(\\d{1,4}) at=(.*?) steal=(-?\\d{1,9}) irqs_off=([01])\\b.*");

  private static final class One {
    double at;
    int ms, cpu, steal;
    String where;
    boolean off;
  }

  private final List<One> top = new ArrayList<>();
  private int n, max;
  private long sum;

  /** 中途重启过：只说最后一次开机 */
  void newBoot() {
    top.clear();
    n = max = 0;
    sum = 0;
  }

  /** s 从 {@link #PREFIX} 起；at 是第几秒，不知道是 NaN */
  void add(String s, double at) {
    Matcher m = LINE.matcher(s.substring(PREFIX.length()));
    if (!m.matches()) return;
    One o = new One();
    o.at = at;
    o.ms = Integer.parseInt(m.group(1));
    o.cpu = Integer.parseInt(m.group(2));
    o.where = m.group(3).trim();
    o.steal = Integer.parseInt(m.group(4));
    o.off = m.group(5).equals("1");
    n++;
    sum += o.ms;
    max = Math.max(max, o.ms);
    int i = top.size();
    while (i > 0 && top.get(i - 1).ms < o.ms) i--;
    top.add(i, o);
    if (top.size() > SHOW) top.remove(SHOW);
  }

  List<String> lines() {
    List<String> l = new ArrayList<>();
    if (n == 0) return l;
    l.add("一次说的是一个核，别的核照走。内核记下 " + n + " 次，加起来 " + sum + " 毫秒，最长 " + max + " 毫秒（太密的时候不会全记）" + (n > SHOW ? "。最长的 " + SHOW + " 次：" : "："));
    for (One o : top)
      l.add((Double.isNaN(o.at) ? "" : String.format(Locale.ROOT, "%.1f 秒：", o.at)) + "停 " + o.ms + " 毫秒，核 " + o.cpu + "，在 " + (o.where.isEmpty() ? "?" : LogDigest.cut(o.where, 60))
          + "，手机没让它跑的有 " + o.steal + " 毫秒" + (o.off ? "，关着中断" : ""));
    return l;
  }
}
