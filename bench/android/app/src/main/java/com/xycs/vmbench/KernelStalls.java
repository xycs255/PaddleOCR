package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内核记的停顿，一次一行、说的是一个核（别的核照走，整台停住的少见）（arch/um/kernel/cohost_prof.c，参数 cohost_stall_log）：
 * {@code cohost: stall ms=<整数> cpu=<n> at=<函数或阶段> steal=<ms> irqs_off=<0|1>}，
 * 补丁 0193 起，那段时间里有核在改内核自己的映射时，后面还有 {@code kvm=<replay|full|lap|sync> kvm_ms=<n> entries=<n> pages=<n> calls=<n>}（参数 cohost_kvm）。
 * 那边改了写法，这里一起改。诊断摘要里只列最长的几次。
 */
final class KernelStalls {
  static final String PREFIX = "cohost: stall ";
  static final int SHOW = 5, MAX = 700;
  private static final String PAUSED = "。App 在后台，手机暂停了我们，不是卡顿";
  private static final Pattern LINE = Pattern.compile("ms=(\\d{1,9}) cpu=(\\d{1,4}) at=(.*?) steal=(-?\\d{1,9}) irqs_off=([01])\\b(.*)");
  private static final Pattern KVM = Pattern.compile("\\bkvm=([a-z]{1,12}) kvm_ms=(\\d{1,9}) entries=(\\d{1,12}) pages=(\\d{1,12}) calls=(\\d{1,12})\\b");

  private static final class One {
    double at;
    int ms, cpu, steal;
    String where, kvm = "";
    boolean off;
  }

  private final List<One> top = new ArrayList<>();
  private int n, max, kvm;
  private long sum;
  /** App 前后台换的时刻：{第几秒, 1 = 到前台 0 = 到后台}。和 {@link LogDigest.Mem} 一样，可能比新一次开机的头一行先到 */
  private final List<double[]> front = new ArrayList<>();
  private boolean ahead;

  /** 中途重启过：只说最后一次开机 */
  void newBoot() {
    top.clear();
    n = max = kvm = 0;
    sum = 0;
    if (!ahead) front.clear();
    ahead = false;
  }

  /** App 到了前台、后台。seen = 虚拟机的行到了几秒 */
  void front(boolean yes, double at, double seen) {
    boolean early = seen - at > 5;
    if (!front.isEmpty() && at < front.get(front.size() - 1)[0] - 1 || early && !ahead) {
      front.clear();
      ahead = early;
    }
    if (front.size() < 1000) front.add(new double[] {at, yes ? 1 : 0});
  }

  /** 停住的那一段（记的时刻是停完的时候）里 App 在不在后台。没记过前后台的不知道，当不在 */
  private boolean back(One o) {
    boolean back = false;
    for (double[] f : front) {
      if (f[0] > o.at) break;
      if (f[1] == 0) back = true;
      else if (f[0] < o.at - o.ms / 1000.0) back = false;
    }
    return back;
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
    Matcher k = KVM.matcher(m.group(6));
    if (k.find()) {
      o.kvm = kvm(k);
      kvm++;
    }
    n++;
    sum += o.ms;
    max = Math.max(max, o.ms);
    int i = top.size();
    while (i > 0 && top.get(i - 1).ms < o.ms) i--;
    top.add(i, o);
    if (top.size() > SHOW) top.remove(SHOW);
  }

  /** 同时在做的那件事。不一定就是这个核在等的，只说「当时」 */
  private static String kvm(Matcher k) {
    String calls = "，" + k.group(5) + " 次宿主调用";
    switch (k.group(1)) {
      case "replay": return "；当时有核在补做别的进程撤掉的内核映射 " + k.group(2) + " 毫秒（" + k.group(3) + " 条" + calls + "）";
      case "full": return "；当时有核把内核映射整个重来 " + k.group(2) + " 毫秒，因为落后太多（" + k.group(4) + " 页" + calls + "）";
      case "lap": return "；当时有核把内核映射整个重来 " + k.group(2) + " 毫秒，因为记录转了一圈（" + k.group(4) + " 页" + calls + "）";
      case "sync": return "；当时有核在改内核映射 " + k.group(2) + " 毫秒（" + k.group(4) + " 页" + calls + "）";
      default: return "；当时在改内核映射 " + k.group(2) + " 毫秒（" + k.group(1) + "）";
    }
  }

  List<String> lines() {
    List<String> l = new ArrayList<>();
    if (n == 0) return l;
    l.add("一次说的是一个核，别的核照走。内核记下 " + n + " 次，加起来 " + sum + " 毫秒，最长 " + max + " 毫秒（太密的时候不会全记）" + (kvm > 0 ? "，其中 " + kvm + " 次当时有核在改内核自己的映射" : "") + (n > SHOW ? "。最长的 " + SHOW + " 次：" : "："));
    for (One o : top)
      l.add((Double.isNaN(o.at) ? "" : String.format(Locale.ROOT, "%.1f 秒：", o.at)) + "停 " + o.ms + " 毫秒，核 " + o.cpu + "，在 " + (o.where.isEmpty() ? "?" : LogDigest.cut(o.where, 60))
          + "，手机没让它跑的有 " + o.steal + " 毫秒" + (o.off ? "，关着中断" : "") + o.kvm + (o.steal * 10L >= o.ms * 9L && back(o) ? PAUSED : ""));
    return l;
  }
}
