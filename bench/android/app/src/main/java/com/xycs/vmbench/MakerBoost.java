package com.xycs.vmbench;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 开发者选项「新加速（试验）」：v162 新加的几样内核参数，都没有在手机上跑过，所以默认关，一档一档地试。
 * 选了档就管厂商系统；原版安卓和 GSI 要另外打开 {@link #STOCK_PREF}（v170），以前在厂商系统上选过档的，不会一升级连原版一起变。
 * 高的档带着低的档，从稳到猛；每一档只多一样，哪一档变坏了就知道是谁。第 5 档有两样：v181 的 um_stackwin 也并在里面，
 * 怀疑是它就在附加内核参数里写 um_stackwin=0，只退这一样。
 *
 * <p>第 4 档、第 5 档的压缩内存就是 {@link MemFlow} 和 {@link RunMode#injectZram} 自己的开关，选档时一起改（{@link #set}）。
 * 连着 {@link BadBoots#MAX} 次没开到桌面，或者开着时内核出错停了，整个关掉，每次开机在日志和摘要里说一声。原版的单独数，关的只是原版那个开关。
 */
final class MakerBoost {
  static final String PREF = "makerBoost", TITLE = "新加速（试验）";
  static final String STOCK_PREF = "stockBoost", STOCK_TITLE = "新加速也用在原版系统上";
  /** 日志里的开头，摘要的「启动信息」收它 */
  static final String TAG = LogDigest.BOOST;
  static final int FLOW = 4, ZRAM = 5, MAX = 5;

  static final String[] NAME = {"关", "第 1 档", "第 2 档", "第 3 档", "第 4 档", "第 5 档"};
  /** 每一档比前一档多的 */
  static final String[] MORE = {
      "",
      "程序之间交接时留在原来的处理器核上，少叫醒一次。不碰内存，最稳",
      "系统整理内存时少停一下（要先打开同址加速里的「新进程按需映射」）",
      "系统文件成块地放进内存，桌面和系统界面不容易把手机给每个程序的映射条数用完",
      "手机内存不多时，虚拟机空闲的内存随时还给手机",
      "很久没碰的内存压缩了放着，每个线程的栈用多少占多少，腾出来给正在用的。最猛，厂商系统可能因此多关几个后台应用",
  };
  /**
   * 每一档自己的内核参数；随时归还、压缩内存的由 MemFlow、injectZram 带。um_stackwin=1（补丁 0220）：线程的入口栈和宿主 TLS 放进单独的稀疏文件；
   * 给了 4 GB 以上时内核自己少要 128 MB，抵那个文件，所以 mem= 不用跟着改。
   */
  private static final List<List<String>> ARGS = Arrays.asList(
      Arrays.<String>asList(), Arrays.asList("cohost_pin=1", "binder.wake_here=1"), Arrays.asList("um_mremap_lazy=1"), Arrays.asList("um_file_order=4"),
      Arrays.<String>asList(), Arrays.asList("um_stackwin=1"));

  private final SharedPreferences prefs;
  private final BadBoots bad, other;

  MakerBoost(SharedPreferences prefs) {
    this.prefs = prefs;
    bad = new BadBoots(prefs, PREF);
    other = new BadBoots(prefs, STOCK_PREF);
  }

  /** 正开着的这次带着它 */
  boolean active() {
    return now() != 0;
  }

  int level() {
    return Math.max(0, Math.min(MAX, prefs.getInt(PREF, 0)));
  }

  /** 这次开机带着哪一档，不是设置里选的；0 = 没带 */
  int now() {
    return Math.max(bad.now(), other.now());
  }

  /** 原版系统也用 */
  boolean stock() {
    return prefs.getBoolean(STOCK_PREF, false);
  }

  void setStock(boolean on) {
    prefs.edit().putBoolean(STOCK_PREF, on).apply();
    other.forget();
  }

  /** 原版系统那边 / 厂商系统这边：是没开成自动关掉的 */
  boolean stockOff() {
    return other.off() != null;
  }

  boolean autoOff() {
    return bad.off() != null;
  }

  String stockDesc() {
    String off = other.off();
    return "上面选了第几档，用同址模式开的原版安卓和 GSI 也带第几档。没开到桌面，App 会自动不带它再开。下次开机生效" + (off == null ? "" : "。" + off);
  }

  /** 用户选的：以前自动关掉的事也不提了 */
  void set(int level) {
    put(level).remove(MemFlow.BAD_PREF).apply();
    bad.forget();
  }

  private SharedPreferences.Editor put(int level) {
    return prefs.edit().putInt(PREF, level).putBoolean(MemFlow.PREF, level >= FLOW).putBoolean(RunMode.ZRAM_PREF, level >= ZRAM);
  }

  /** 这一档一共带哪些内核参数（不算随时归还、压缩内存自己那几个） */
  static List<String> args(int level) {
    List<String> l = new ArrayList<>();
    for (int i = 1; i <= level && i < ARGS.size(); i++) l.addAll(ARGS.get(i));
    return Collections.unmodifiableList(l);
  }

  /** 选项下面的说明：现在这一档都做了什么 */
  String desc() {
    int n = level();
    StringBuilder sb = new StringBuilder("默认关，都还没在手机上跑过。只管用同址模式开的厂商系统，原版的看下面一项。一次只加一档，好了再加，每一档带着前面几档；下次开机生效。连着 " + BadBoots.MAX + " 次没开起来会自动关掉");
    for (int i = 1; i <= n; i++) sb.append(i == 1 ? "。现在：" : "；").append(MORE[i]);
    if (n >= FLOW && !prefs.getBoolean(MemFlow.PREF, false)) sb.append("。第 " + FLOW + " 档那一样以前连着两次刚还过内存就出错停了，单独关掉了，重新选一次就打开");
    String off = bad.off();
    return off == null ? sb.toString() : sb + "。" + off;
  }

  /** 弹窗里的几项 */
  static List<String> choices() {
    List<String> l = new ArrayList<>();
    for (int i = 0; i <= MAX; i++) l.add(i == 0 ? NAME[0] : NAME[i] + (i == 1 ? "：" : "：再加上——") + MORE[i]);
    return l;
  }

  /**
   * 开机时补参数，附加内核参数里写了的以它为准。on = 这种系统要用，这次也没有别的原因不能带；maker = 是厂商系统。返回要写进日志的一行；没什么可说是 null。
   */
  String boot(boolean on, boolean maker, List<String> cmd, List<String> extra) {
    BadBoots bad = maker ? this.bad : other;
    (maker ? other : this.bad).without();
    int now = on && "all".equals(RunMode.finalPolicy(cmd, extra)) ? level() : 0;
    if (now == 0) {
      bad.without();
      String off = on || !maker ? bad.off() : null;
      return off == null ? null : TAG + off;
    }
    bad.begin(now);
    List<String> a = args(now);
    RunMode.injectKnobs(true, a, cmd, extra);
    StringBuilder sb = new StringBuilder(TAG).append(NAME[now]).append("（");
    for (String x : a) {
      String k = RunMode.argKey(x), v = RunMode.knobValue(extra, k);
      sb.append(v == null ? x : k + "=" + v).append(' ');
    }
    sb.setLength(sb.length() - 1);
    if (now >= FLOW) sb.append("，加上随时归还").append(now >= ZRAM ? "、压缩内存" : "");
    sb.append("）");
    if (now >= 2 && lazy(RunMode.knobValue(cmd, "cohost_around"), RunMode.knobValue(extra, "cohost_around")) < 2) sb.append("。「新进程按需映射」没开，第 2 档那一样不起作用");
    if (bad.warned()) sb.append("。上一次带着它没开好，再有一次就自动关掉");
    return sb.toString();
  }

  private static int lazy(String cmd, String extra) {
    try {
      return Integer.parseInt(extra != null ? extra : cmd);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /** 到桌面了 */
  void reached() {
    bad.reached();
    other.reached();
  }

  /** 虚拟机停了，参数和 {@link BadBoots#ended} 一样。返回自动关掉时要说的话，没关是 null */
  String ended(boolean desktop, boolean asked, boolean crash, boolean innocent) {
    int n = bad.now(), m = other.now();
    return m != 0 ? offStock(m, other.ended(desktop, asked, crash, innocent)) : off(n, bad.ended(desktop, asked, crash, innocent));
  }

  /** App 刚起来：上次带着它开机，还没到桌面整个 App 就没了。innocent = 用户划掉的、装新版本的、先怪了别的 */
  String killed(boolean innocent) {
    int n = bad.left(), m = other.left();
    return m != 0 ? offStock(m, other.killed(innocent)) : off(n, bad.killed(innocent));
  }

  /** App 刚起来：上次带着它开机，没到桌面整个 App 就没了 */
  boolean left() {
    return bad.left() != 0 || other.left() != 0;
  }

  private String offStock(int level, String how) {
    if (how == null) return null;
    String t = "原版系统带着" + NAME[level] + how + "。厂商系统照旧";
    prefs.edit().putBoolean(STOCK_PREF, false).apply();
    other.off(t);
    return TITLE + "：" + t;
  }

  private String off(int level, String how) {
    if (how == null) return null;
    String t = NAME[level] + how + "。可以换低一档再试";
    put(0).apply();
    bad.off(t);
    return TITLE + "：" + t;
  }
}
