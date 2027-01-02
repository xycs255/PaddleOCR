package com.xycs.vmbench;

import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 视频硬件解码：虚拟机里的应用放视频时，由手机的解码器解，直接画进虚拟机的画面缓冲。解码在渲染器库里（android/gfx/mediadec.h），
 * 虚拟机那一头是安卓 14 底座自带的 goldfish 解码组件，三个开机属性打开它。这里管：手机有没有、这次带不带、给渲染器的名单、
 * 坏了怎么退回虚拟机自己的软件解码、摘要里怎么写。
 *
 * <p>默认开。退回按种类记，写着 App 版本和手机系统；两样有一样变了、用户重新打开开关，就再试。安全模式一个字也不带。
 */
final class HwVideo {
  /** 显示给用户的字都在这里，界面搬进资源时从这里拿 */
  static final class Say {
    static final String TITLE = "视频硬件解码",
        ABOUT = "用手机的解码芯片放视频，省电、不掉帧；解不了会自动换回软件解码。下次开机生效",
        OFF = "开关没开",
        LOOKING = "还在看这台手机有哪些解码器",
        NO_DECODER = "这台手机没有能用的视频硬件解码器",
        OLD_LIB = "这个安装包里的图形渲染器太旧，不支持",
        OWN_VENDOR = "这个系统自带驱动，里面没有用得上的解码组件",
        SAFE = "只在快速模式里带，安全模式用系统自己的软件解码",
        RECOVERY = "自动恢复让这台换了方式开，按原来的方式再试才会再带",
        TYPED = "附加内核参数里写了别的",
        HARDWARE = "手机硬件", SOFTWARE = "手机软件",
        /** 两个 %s：种类、原因 */
        WHY_ONE = "%s 改用系统自己的软件解码：%s",
        WHY_ALL = "视频改用系统自己的软件解码：%s",
        FAILED = "这台手机的解码器接连 %d 段一张画面都没出",
        NOT_READY = "虚拟机的内核没有接上",
        SERVICE = "虚拟机的解码服务一次开机里崩了 %d 次",
        APP_DIED = "放着视频时 App 连着 %d 次自己崩了",
        /** 一个 %s：种类 */
        NOW = "这台手机解不了 %s，重启虚拟机后改用系统自己的软件解码";

    private Say() {}
  }

  static final String PREF = "hwVideo", OFF_PREF = "hwVideoOff.", CRASHES = "hwVideoCrashes", BOOT = "hwVideoBoot";
  /** 日志里的开头，渲染器写的也是它 */
  static final String TAG = "视频解码：", SECTION = "视频";
  static final int AVC = 1, HEVC = 2, VPX = 4, ALL = 7;
  /** 渲染器的名字、给人看的名字、手机的类型。0–2 依次是上面三位；VP8 跟着 VP9 走，不单独给 */
  private static final String[] KEYS = {"avc", "hevc", "vp9", "vp8"}, NAMES = {"H.264", "HEVC", "VP9", "VP8"},
      MIMES = {"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/x-vnd.on2.vp8"}, PROPS = {"avcdec", "hevcdec", "vpxdec"}, STORED = {"avc", "hevc", "vpx"};
  /** 内核日志一行前面的时间 */
  private static final java.util.regex.Pattern AT = java.util.regex.Pattern.compile("^\\W*(\\d+\\.\\d)\\d*\\]");
  private static final String PROP = "androidboot.qemu.hwcodec.";
  /** 接连几段一张不出、解码服务崩几次、放着视频时 App 崩几次就退回 */
  static final int FAILS = 3, SERVICE_DEATHS = 3, APP_DEATHS = 2;

  // ---- 手机有什么 ----

  /** 手机的一个解码器，单测里是假的 */
  static final class Dec {
    final String name;
    /** KEYS 的第几个 */
    final int kind;
    final boolean hardware, lowLatency;

    Dec(String name, int kind, boolean hardware, boolean lowLatency) {
      this.name = name;
      this.kind = kind;
      this.hardware = hardware;
      this.lowLatency = lowLatency;
    }
  }

  private static volatile List<Dec> phone;
  /** 单测给的；null = 问手机 */
  static volatile List<Dec> testPhone;

  /** 手机有哪些能用的；还没看完是 null */
  static List<Dec> known() {
    List<Dec> t = testPhone;
    return t != null ? t : phone;
  }

  /** 查一次，整个进程留着。要问系统服务，别在界面线程叫 */
  static List<Dec> look() {
    List<Dec> t = known();
    if (t != null) return t;
    synchronized (HwVideo.class) {
      if (phone == null) phone = ask();
      return phone;
    }
  }

  private static List<Dec> ask() {
    List<Dec> l = new ArrayList<>();
    try {
      for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
        if (i.isEncoder() || !nameOk(i.getName()) || Build.VERSION.SDK_INT >= 29 && i.isAlias()) continue;
        for (String type : i.getSupportedTypes()) {
          int k = Arrays.asList(MIMES).indexOf(type.toLowerCase(Locale.ROOT));
          if (k < 0) continue;
          try {
            MediaCodecInfo.CodecCapabilities c = i.getCapabilitiesForType(type);
            if (c.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) || c.getVideoCapabilities() == null || !c.getVideoCapabilities().isSizeSupported(1920, 1080)) continue;
            boolean hard = Build.VERSION.SDK_INT >= 29 ? i.isHardwareAccelerated() : !ours(i.getName()), soft = Build.VERSION.SDK_INT >= 29 ? i.isSoftwareOnly() : ours(i.getName());
            if (hard || soft) l.add(new Dec(i.getName(), k, hard, Build.VERSION.SDK_INT >= 30 && c.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)));
          } catch (RuntimeException ignored) {  // 有的手机列着它，问能力却出错：当没有
          }
        }
      }
    } catch (RuntimeException ignored) {  // 问不到：当手机没有，虚拟机自己解
    }
    return l;
  }

  /** 谷歌自己的软件解码器（安卓 10 以前只能看名字） */
  private static boolean ours(String name) {
    return name.startsWith("OMX.google.") || name.startsWith("c2.android.");
  }

  /** 渲染器只认这样的名字；要安全内存的（加密视频用的）不要 */
  static boolean nameOk(String name) {
    return name.matches("[A-Za-z0-9._-]{1,128}") && !name.endsWith(".secure") && !name.equals("-");
  }

  private static Dec first(List<Dec> l, int kind, boolean hardware) {
    for (Dec d : l) if (d.kind == kind && d.hardware == hardware) return d;
    return null;
  }

  /** 手机的硬件解得了哪几种。VP8 和 VP9 共用一个属性，打开了虚拟机自己那份就不用了：VP8 一个解码器都没有的不能开 */
  static int hardware(List<Dec> l) {
    int m = 0;
    for (int i = 0; i < 3; i++) if (first(l, i, true) != null && (i < 2 || first(l, 3, true) != null || first(l, 3, false) != null)) m |= 1 << i;
    return m;
  }

  /** 给渲染器的名单（vmgfx.h 的 vmgfx_media_set）；一种也没有是空串 */
  static String list(List<Dec> l, int mask) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < KEYS.length; i++) {
      if ((mask & 1 << Math.min(i, 2)) == 0) continue;
      Dec h = first(l, i, true), s = first(l, i, false);
      if (h == null && (i < 3 || s == null)) continue;  // 只有 VP8 可以没有硬件的：它和 VP9 共用一个属性
      b.append(KEYS[i]).append(' ').append(h == null ? "-" : h.name).append(' ').append(s == null ? "-" : s.name).append(' ').append(h != null && h.lowLatency ? 1 : 0).append('\n');
    }
    return b.toString();
  }

  // ---- 属性 ----

  static List<String> args(int mask) {
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 3; i++) if ((mask & 1 << i) != 0) l.add(PROP + PROPS[i] + "=2");
    return l;
  }

  /** 最后的命令行里打开了哪几种；附加内核参数里写了的听它的 */
  static int given(List<String> cmd, List<String> extra) {
    int m = 0;
    for (int i = 0; i < 3; i++) {
      String v = RunMode.knobValue(extra, PROP + PROPS[i]);
      if ("2".equals(v != null ? v : RunMode.knobValue(cmd, PROP + PROPS[i]))) m |= 1 << i;
    }
    return m;
  }

  static int typed(List<String> extra) {
    int m = 0;
    for (int i = 0; i < 3; i++) if (RunMode.hasKey(extra, PROP + PROPS[i])) m |= 1 << i;
    return m;
  }

  static String names(int mask) {
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 3; i++) if ((mask & 1 << i) != 0) l.add(NAMES[i]);
    return String.join("、", l);
  }

  // ---- 渲染器的账（vmgfx.h 的 vmgfx_media_state） ----

  static final class State {
    static final class One {
      int opened, hw, sw, none, restart, failrun;
      long frames, standin, late, in, out, skip, decodeUs, getUs, getMaxUs;
      String why = "";
    }

    final One[] all = {new One(), new One(), new One(), new One()};
    String draw = "none";
    int live;
    boolean direct = true;
    long undrawn;
    /** 正在用的，一行一个，给人看的 */
    final List<String> now = new ArrayList<>();

    int opened() {
      int n = 0;
      for (One o : all) n += o.opened;
      return n;
    }

    /** 看不懂、老的渲染器是 null */
    static State of(String s) {
      if (s == null || !s.startsWith("media ")) return null;
      State t = new State();
      try {
        for (String l : s.split("\n")) {
          String[] w = l.split(" ");
          int k = w.length < 2 ? -1 : Arrays.asList(KEYS).indexOf(w[1]);
          if (w[0].equals("media")) {
            for (int i = 1; i + 1 < w.length; i += 2) {
              if (w[i].equals("draw")) t.draw = w[i + 1];
              else if (w[i].equals("live")) t.live = Integer.parseInt(w[i + 1]);
              else if (w[i].equals("yuvahb")) t.direct = !w[i + 1].equals("0");
              else if (w[i].equals("undrawn")) t.undrawn = Long.parseLong(w[i + 1]);
            }
          } else if (k < 0) {
            continue;
          } else if (w[0].equals("now") && w.length >= 5) {
            t.now.add(NAMES[k] + " " + w[2].replace('x', '×') + "，" + (w[3].equals("hw") ? Say.HARDWARE : Say.SOFTWARE) + "（" + w[4] + "）");
          } else if (w[0].equals("codec") || w[0].equals("flow")) {
            for (int i = 2; i + 1 < w.length; i += 2) {
              if (w[i].equals("why")) {
                t.all[k].why = l.substring(l.indexOf(" why ") + 5).trim();
                break;
              }
              set(t.all[k], w[i], Long.parseLong(w[i + 1]));
            }
          }
        }
      } catch (NumberFormatException e) {
        return null;
      }
      return t;
    }

    private static void set(One o, String key, long v) {
      switch (key) {
        case "opened": o.opened = (int) v; break;
        case "hw": o.hw = (int) v; break;
        case "sw": o.sw = (int) v; break;
        case "none": o.none = (int) v; break;
        case "restart": o.restart = (int) v; break;
        case "failrun": o.failrun = (int) v; break;
        case "frames": o.frames = v; break;
        case "standin": o.standin = v; break;
        case "late": o.late = v; break;
        case "in": o.in = v; break;
        case "out": o.out = v; break;
        case "skip": o.skip = v; break;
        case "decode_us": o.decodeUs = v; break;
        case "get_us": o.getUs = v; break;
        case "get_max_us": o.getMaxUs = v; break;
        default:
      }
    }

    /** 用过的每种一行 */
    List<String> lines() {
      List<String> l = new ArrayList<>();
      for (int i = 0; i < all.length; i++) {
        One o = all[i];
        if (o.opened == 0) continue;
        l.add(NAMES[i] + "：开过 " + o.opened + " 路（" + Say.HARDWARE + " " + o.hw + "、" + Say.SOFTWARE + " " + o.sw + "、都没开成 " + o.none + "），交进 " + o.in + " 包、手机出 " + o.out + " 张、还给虚拟机 " + o.frames
            + " 帧，其中补的 " + o.standin + " 张，出了没用上 " + o.skip + " 张；每帧从交到出平均 " + ms(o.decodeUs) + " 毫秒，虚拟机取一帧平均等 " + ms(o.getUs) + "、最久 " + ms(o.getMaxUs) + " 毫秒，等满 " + o.late
            + " 次，重开 " + o.restart + " 次" + (o.why.isEmpty() ? "" : "；最近一次出错：" + o.why));
      }
      return l;
    }

    private static String ms(long us) {
      return String.format(Locale.ROOT, "%.1f", us / 1000.0);
    }

    /** 放进日志的一行；没开过是 null */
    String brief() {
      List<String> l = new ArrayList<>();
      for (int i = 0; i < all.length; i++) {
        One o = all[i];
        if (o.opened > 0) l.add(NAMES[i] + " 硬件 " + o.hw + " 路、软件 " + o.sw + " 路、没开成 " + o.none + " 路，" + o.frames + " 帧里补 " + o.standin + " 张、等满 " + o.late + " 次，每帧 " + ms(o.decodeUs) + " 毫秒");
      }
      return l.isEmpty() ? null : String.join("；", l);
    }
  }

  // ---- 记着的退回 ----

  private final SharedPreferences prefs;
  /** App 版本和手机系统；换了就再试 */
  private final String version;
  private final File live;
  private final BadBoots bad;
  /** 这次开机带了哪几种，其中哪些是我们自己带的（不是附加内核参数里写的） */
  private volatile int now, mine;
  private volatile String planned = "";
  private volatile boolean ready, started;
  private int deaths, logged;
  /** 解码服务最近一次怎么没的，照 init 的原话：前面带开机后的秒数 */
  private String death = "";
  private final boolean leftLive;

  HwVideo(SharedPreferences prefs, String appVersion, File live) {
    this.prefs = prefs;
    version = appVersion + "|" + Build.FINGERPRINT;
    this.live = live;
    bad = new BadBoots(prefs, BOOT);
    leftLive = live.exists();
    live.delete();
  }

  File live() {
    return live;
  }

  boolean on() {
    return prefs.getBoolean(PREF, true);
  }

  /** 用户动了开关。打开 = 以前退回过的重新试 */
  void set(boolean on) {
    SharedPreferences.Editor e = prefs.edit().putBoolean(PREF, on);
    if (on) for (String k : STORED) e.remove(OFF_PREF + k);
    if (on) e.remove(CRASHES);
    e.apply();
    if (on) bad.forget();
  }

  /** 第 i 种记着的退回原因；没有、过期了是 null */
  private String off(int i) {
    String s = prefs.getString(OFF_PREF + STORED[i], null);
    if (s == null) return null;
    int at = s.indexOf('\n');
    if (at > 0 && s.substring(0, at).equals(version)) return s.substring(at + 1);
    prefs.edit().remove(OFF_PREF + STORED[i]).apply();
    return null;
  }

  int offMask() {
    int m = 0;
    for (int i = 0; i < 3; i++) if (off(i) != null) m |= 1 << i;
    return m;
  }

  /** 上次自动退回的原因；没有是 null */
  String offWhy() {
    String a = off(0), b = off(1), c = off(2);
    if (a != null && a.equals(b) && a.equals(c)) return String.format(Say.WHY_ALL, a);
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 3; i++) if (off(i) != null) l.add(String.format(Say.WHY_ONE, NAMES[i], off(i)));
    return l.isEmpty() ? null : String.join("；", l);
  }

  /** 记下退回。返回要说的话；早就记着了是 null */
  private String giveUp(int mask, String why) {
    mask &= ~offMask();
    if (mask == 0) return null;
    SharedPreferences.Editor e = prefs.edit();
    for (int i = 0; i < 3; i++) if ((mask & 1 << i) != 0) e.putString(OFF_PREF + STORED[i], version + "\n" + why.replace('\n', ' '));
    e.commit();
    return mask == ALL ? String.format(Say.WHY_ALL, why) : String.format(Say.WHY_ONE, names(mask), why);
  }

  /** App 刚起来。crashed = 上次开着虚拟机时 App 自己的原生代码崩了；innocent = 没开完是手机杀的、别的弄的。返回要说的话 */
  String opened(boolean crashed, boolean innocent) {
    String t = bad.killed(innocent || !leftLive), r = t == null ? null : giveUp(ALL, t);
    if (t != null) bad.forget();
    if (!crashed || !leftLive) return r;
    int n = prefs.getInt(CRASHES, 0) + 1;
    prefs.edit().putInt(CRASHES, n).apply();
    if (n < APP_DEATHS) return r;
    prefs.edit().remove(CRASHES).apply();
    String d = giveUp(ALL, String.format(Locale.ROOT, Say.APP_DIED, n));
    return d != null ? d : r;
  }

  // ---- 一次开机 ----

  /** 这次想带哪几种：手机有、没记着退回。why = 整个不带的原因，null = 可以带 */
  int want(String why, List<Dec> l) {
    return why != null || !on() ? 0 : hardware(l) & ~offMask();
  }

  /** 命令行定了。返回给渲染器的名单。stock = 原版系统（厂商的没开成归 {@link MakerExtras}）；why = 没带的原因 */
  String boot(List<String> cmd, List<String> extra, List<Dec> l, boolean stock, String why) {
    now = given(cmd, extra) & hardware(l);
    mine = now & ~typed(extra);
    ready = started = false;
    deaths = logged = 0;
    death = "";
    String left = offWhy();
    planned = now == 0 ? "没带（" + Carried.first(why, !on() ? Say.OFF : null, typed(extra) != 0 ? Say.TYPED : null, hardware(l) == 0 ? Say.NO_DECODER : null, left, "启动参数太长") + "）"
        : "带了 " + with(l) + (left == null ? "" : "。" + left);
    if (stock && mine != 0) bad.begin(mine);
    else bad.without();
    return list(l, now);
  }

  private String with(List<Dec> l) {
    List<String> w = new ArrayList<>();
    for (int i = 0; i < 3; i++) if ((now & 1 << i) != 0) w.add(NAMES[i] + "（" + first(l, i, true).name + "）");
    return String.join("、", w);
  }

  /** 这次带了哪几种 */
  int now() {
    return now;
  }

  int mine() {
    return mine;
  }

  /** 这次带没带，一句话 */
  String planned() {
    return planned;
  }

  /** 内核日志的一行。stopping = 正在关机。返回要说的话 */
  String line(String line, boolean stopping) {
    if (now == 0) return null;
    if (line.contains("goldfish_pipe: media ready")) ready = true;
    if (stopping || !line.contains("goldfish")) return null;
    java.util.regex.Matcher m = LogDigest.Reboots.ENDED.matcher(line);
    if (!m.find() || !m.group(1).contains("media") || !m.group(1).contains("c2")) return null;  // android.hardware.media.c2@1.0-service-goldfish 和它在 init 里的名字
    String status = m.group(3), signal = m.group(4);
    if ("0".equals(status) || signal != null && signal.matches("(SIG)?(KILL|TERM)|9|15")) return null;  // 被停掉的不算崩
    java.util.regex.Matcher t = AT.matcher(line);
    death = (t.find() ? "开机后 " + t.group(1) + " 秒 " : "") + m.group().substring(m.group().indexOf(") ") + 2);
    return ++deaths < SERVICE_DEATHS ? null : giveUp(ALL, String.format(Locale.ROOT, Say.SERVICE, deaths));
  }

  /** 到桌面了 */
  String reached() {
    bad.reached();
    bad.without();
    return now != 0 && !ready ? giveUp(ALL, Say.NOT_READY) : null;
  }

  /** 看一眼账。返回刚知道解不了的那一句 */
  String look(State s) {
    if (s == null || now == 0) return null;
    started |= s.opened() > 0;
    int m = 0;
    for (int i = 0; i < 3; i++) if (s.all[i].failrun >= FAILS) m |= 1 << i;  // VP8 的不算：它和 VP9 共用一个属性，不能连累 VP9
    if (m == 0) return null;
    String why = String.format(Locale.ROOT, Say.FAILED, FAILS);
    for (int i = 0; i < 3; i++) if ((m & 1 << i) != 0 && !s.all[i].why.isEmpty()) why += "（" + s.all[i].why + "）";
    return giveUp(m, why) == null ? null : String.format(Say.NOW, names(m));
  }

  /** 该往日志里写的账：又开过新的才写 */
  synchronized String toLog(State s) {
    if (s == null || s.opened() == logged) return null;
    logged = s.opened();
    return s.brief();
  }

  /** 虚拟机停了，参数和 {@link BadBoots#ended} 一样。原版系统没到桌面、那次开过解码器才算它的 */
  String ended(boolean desktop, boolean asked, boolean crash, boolean innocent) {
    if (desktop && started && !crash) prefs.edit().remove(CRASHES).apply();
    String t = bad.ended(desktop, asked, crash, innocent || !started);
    if (t == null) return null;
    bad.forget();
    return giveUp(ALL, t);
  }

  /** 摘要里的一节。log = 渲染器日志里最近一台的那几行 */
  String section(State s, List<String> log) {
    if (planned.isEmpty()) return "";
    StringBuilder b = new StringBuilder("==" + SECTION + "==\n这次").append(planned).append('\n');
    if (now != 0) {
      if (!ready) b.append("虚拟机的内核还没说接上了\n");
      if (deaths > 0) b.append("虚拟机的解码服务崩过 ").append(deaths).append(" 次，最近一次：").append(death)
          .append(death.matches(".*(signal 31|SIGSYS)") ? "（沙箱不让它用某个系统调用；没有崩溃记录就是写记录的时候又被拦下了）" : "").append('\n');
      if (s == null) b.append("渲染器没有账\n");
      else {
        List<String> l = s.lines();
        for (String x : l) b.append(LogDigest.cut(x, 420)).append('\n');
        if (l.isEmpty()) b.append("还没有应用用它放过视频\n");
        else b.append("画进缓冲：").append(s.draw.equals("gpu") ? "手机的显卡直接画" : s.draw.equals("cpu") ? "经过 CPU 倒一遍（慢）" : "还没画过").append(s.direct ? "" : "，这种缓冲显卡画不进去")
            .append(s.undrawn > 0 ? "，没画成 " + s.undrawn + " 张" : "").append('\n');
        for (String x : s.now) b.append("正在放：").append(x).append('\n');
      }
      for (String x : log.subList(Math.max(0, log.size() - 8), log.size())) b.append("渲染器：").append(LogDigest.cut(x, 200)).append('\n');
    }
    String w = offWhy();
    if (w != null) b.append("下次开机：").append(w).append("。换了 App 版本、手机系统更新、重新打开开关会再试\n");
    return b.toString();
  }
}
