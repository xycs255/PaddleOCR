package com.xycs.vmbench;

import android.content.SharedPreferences;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 开发者选项「厂商系统：新加速（试验）」：v162 新加的几样内核参数，都没有在手机上跑过，所以默认关，一档一档地试。
 * 高的档带着低的档，从稳到猛；每一档只多一样，哪一档变坏了就知道是谁。
 *
 * <p>后两档就是 {@link MemFlow} 和压缩内存（{@link RunMode#injectZram}）自己的开关，选档时一起改（{@link #set}）。
 * 连着 {@link #MAX_BAD} 次没开到桌面，或者开着时内核出错停了，整个关掉，每次开机在日志和摘要里说一声。
 */
final class MakerBoost {
  static final String PREF = "makerBoost", TITLE = "厂商系统：新加速（试验）";
  /** 日志里的开头，摘要的「启动信息」收它 */
  static final String TAG = LogDigest.BOOST;
  private static final String BAD = "makerBoostBad", OFF = "makerBoostOff", BOOTING = "makerBoostBooting";
  static final int MAX_BAD = 2;
  /** 用户自己停的：等了这么久还没到桌面，也算没开起来 */
  static final long WAITED_MS = 90_000;
  static final int FLOW = 4, ZRAM = 5, MAX = 5;

  static final String[] NAME = {"关", "第 1 档", "第 2 档", "第 3 档", "第 4 档", "第 5 档"};
  /** 每一档比前一档多的 */
  static final String[] MORE = {
      "",
      "程序之间交接时留在原来的处理器核上，少叫醒一次。不碰内存，最稳",
      "系统整理内存时少停一下（要先打开同址加速里的「新进程按需映射」）",
      "系统文件成块地放进内存，桌面和系统界面不容易把手机给每个程序的映射条数用完",
      "手机内存不多时，虚拟机空闲的内存随时还给手机",
      "很久没碰的内存压缩了放着，腾出来给正在用的。最猛，厂商系统可能因此多关几个后台应用",
  };
  /** 每一档自己的内核参数；后两档的由 MemFlow、injectZram 带 */
  private static final List<List<String>> ARGS = Arrays.asList(
      Arrays.<String>asList(), Arrays.asList("cohost_pin=1", "binder.wake_here=1"), Arrays.asList("um_mremap_lazy=1"), Arrays.asList("um_file_order=4"));

  private final SharedPreferences prefs;
  /** 这次开机带的是哪一档；0 = 没带 */
  private int now;
  /** 到桌面以前记着的坏次数：好好停了就作废，又出错停了接着数 */
  private int before;
  private long began;

  MakerBoost(SharedPreferences prefs) {
    this.prefs = prefs;
  }

  /** 正开着的这次带着它 */
  boolean active() {
    return now != 0;
  }

  int level() {
    return Math.max(0, Math.min(MAX, prefs.getInt(PREF, 0)));
  }

  /** 这次开机带着哪一档，不是设置里选的；0 = 没带 */
  int now() {
    return now;
  }

  /** 用户选的：以前自动关掉的事也不提了 */
  void set(int level) {
    put(level).remove(BAD).remove(OFF).remove(MemFlow.BAD_PREF).apply();
  }

  private SharedPreferences.Editor put(int level) {
    return prefs.edit().putInt(PREF, level).putBoolean(MemFlow.PREF, level >= FLOW).putBoolean(RunMode.ZRAM_PREF, level >= ZRAM);
  }

  /** 这一档一共带哪些内核参数（不算后两档自己那几个） */
  static List<String> args(int level) {
    List<String> l = new ArrayList<>();
    for (int i = 1; i <= level && i < ARGS.size(); i++) l.addAll(ARGS.get(i));
    return Collections.unmodifiableList(l);
  }

  /** 选项下面的说明：现在这一档都做了什么 */
  String desc() {
    int n = level();
    StringBuilder sb = new StringBuilder("默认关，都还没在手机上跑过。只管用同址模式开的厂商系统。一次只加一档，好了再加，每一档带着前面几档；下次开机生效。连着 " + MAX_BAD + " 次没开起来会自动关掉");
    for (int i = 1; i <= n; i++) sb.append(i == 1 ? "。现在：" : "；").append(MORE[i]);
    if (n >= FLOW && !prefs.getBoolean(MemFlow.PREF, false)) sb.append("。第 " + FLOW + " 档那一样以前连着两次刚还过内存就出错停了，单独关掉了，重新选一次就打开");
    String off = prefs.getString(OFF, null);
    return off == null ? sb.toString() : sb + "。" + off;
  }

  /** 弹窗里的几项 */
  static List<String> choices() {
    List<String> l = new ArrayList<>();
    for (int i = 0; i <= MAX; i++) l.add(i == 0 ? NAME[0] : NAME[i] + (i == 1 ? "：" : "：再加上——") + MORE[i]);
    return l;
  }

  /**
   * 开机时补参数，附加内核参数里写了的以它为准。on = 是厂商系统，这次也没有别的原因不能带。返回要写进日志的一行；没什么可说是 null。
   */
  String boot(boolean on, List<String> cmd, List<String> extra) {
    now = on && "all".equals(RunMode.finalPolicy(cmd, extra)) ? level() : 0;
    if (now == 0) {
      prefs.edit().remove(BOOTING).apply();
      String off = on ? prefs.getString(OFF, null) : null;
      return off == null ? null : TAG + off;
    }
    before = 0;
    began = SystemClock.elapsedRealtime();
    prefs.edit().putInt(BOOTING, now).commit();  // 手机可能跟着一起重启，不等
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
    int bad = prefs.getInt(BAD, 0);
    if (bad > 0) sb.append("。上一次带着它没开好，再有一次就自动关掉");
    return sb.toString();
  }

  private static int lazy(String cmd, String extra) {
    try {
      return Integer.parseInt(extra != null ? extra : cmd);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /** 到桌面了：前面没开好的先不算了，除非这次接着内核出错停 */
  void reached() {
    if (now == 0) return;
    before = prefs.getInt(BAD, 0);
    prefs.edit().remove(BOOTING).remove(BAD).apply();
  }

  /**
   * 虚拟机停了。desktop = 到过桌面；asked = 用户停的；crash = 内核自己出错停的；host = 手机杀的。
   * 返回自动关掉时要说的话，没关是 null
   */
  String ended(boolean desktop, boolean asked, boolean crash, boolean host) {
    int n = now;
    now = 0;
    if (n == 0) return null;
    prefs.edit().remove(BOOTING).commit();
    if (host) return null;
    if (!desktop) return asked && SystemClock.elapsedRealtime() - began < WAITED_MS ? null : count(n, "没开到桌面");
    if (!crash || asked) return null;
    prefs.edit().putInt(BAD, before).apply();
    return count(n, "开着时内核出错停了");
  }

  /** App 刚起来：上次带着它开机，还没到桌面整个 App 就没了。innocent = 用户划掉的、装新版本的 */
  String killed(boolean innocent) {
    int n = prefs.getInt(BOOTING, 0);
    if (n == 0) return null;
    prefs.edit().remove(BOOTING).apply();
    return innocent ? null : count(n, "没开到桌面，整个 App 就没了");
  }

  private String count(int level, String how) {
    int bad = prefs.getInt(BAD, 0) + 1;
    if (bad < MAX_BAD) {
      prefs.edit().putInt(BAD, bad).apply();
      return null;
    }
    String t = NAME[level] + "连着 " + bad + " 次没开好（这次" + how + "），自动关掉了，不确定是不是它的错。可以换低一档再试";
    put(0).remove(BAD).putString(OFF, t).apply();
    return TITLE + "：" + t;
  }
}
