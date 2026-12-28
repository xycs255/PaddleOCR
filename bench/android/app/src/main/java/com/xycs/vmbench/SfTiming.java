package com.xycs.vmbench;

import android.os.SystemClock;
import java.io.IOException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 给安卓的合成服务（SurfaceFlinger）多留一个周期（docs/refresh-rate.md §8）。App 只说一个周期几纳秒，虚拟机里的 vinit 查过
 * 能不能写，再展开成七条属性（android/vinit/sftiming.h）。上面一半是纯函数；{@link Watch} 每滑完一阵问一次合成服务，开着关着都问，好对照。
 */
final class SfTiming {
  /** 默认关：没有手机上的数，写错会开不了机，厂商系统没开成只会不带它再开一次（MakerExtras）。对照有效再改默认开 */
  static final String PREF = "sfDepth", TITLE = "合成多留一个周期", ARG = "vm.sf.depth", TIGHT = "vm.sf.tight";
  /** 60 Hz 一个周期 16.7 毫秒本来就够；不到安卓 14 的合成服务没核对过 */
  static final int MIN_HZ = 75, MIN_API = 34;

  private SfTiming() {}

  /** 开机时加的参数；null = 不加。hz = 这次开机会用到的最高刷新率；api = 虚拟机的安卓 API，0 = 34 以上（引擎就是这么记的） */
  static String arg(boolean on, int api, int hz) {
    return !on || (api != 0 && api < MIN_API) || hz <= MIN_HZ || hz > RefreshRate.MAX ? null : ARG + "=" + Math.round(1e9 / hz);
  }

  /** 这次开机最高会到多少：能边开边换的是想要的那一档，别的开机时就定死了 */
  static int top(RefreshRate.View v) {
    return v.how == RefreshRate.LIVE ? v.want : v.guest;
  }

  // ---- 有没有用 ----

  /**
   * 只读，几百毫秒。前两样各版本的写法一样（14、17 和一加的 16 都核对过）；后面的是每一层谁画的，见 {@link Layers}：
   * 都在同一次 dumpsys 里，只是多留几行。
   */
  static final String PROBE = "dumpsys SurfaceFlinger 2>/dev/null | grep -E 'app duration:|missed frame count|- Output Layer |forceClientComposition=|^ *hwc: "
      + "| visible reason=|backgroundBlurRadius=|^ *blurRegions |cornerRadius=|colorTransform=\\[\\[' | head -n 600";
  private static final Pattern TIME = Pattern.compile("(?m)^\\s*(|early |GL early )app duration:\\s*(-?\\d{1,12}) ns\\s+(?:|early |GL early )SF duration:\\s*(-?\\d{1,12}) ns"),
      MISS = Pattern.compile("(?m)^\\s*(Total|HWC|GPU) missed frame count:\\s*(\\d{1,12})\\b");
  private static final String[] KIND = {"", "early ", "GL early "}, COUNT = {"Total", "HWC", "GPU"};

  /** 问到的一次；-1 = 没有这一行 */
  static final class Seen {
    /** 平时、早一档、GL 早一档的：应用、合成服务，纳秒 */
    final long[] app = {-1, -1, -1}, sf = {-1, -1, -1};
    /** 总共、HWC、GPU 漏的 */
    final long[] miss = {-1, -1, -1};
  }

  static Seen parse(String out) {
    Seen s = new Seen();
    for (Matcher m = TIME.matcher(out); m.find(); ) for (int i = 0; i < 3; i++) if (KIND[i].equals(m.group(1)) && s.app[i] < 0) {
      s.app[i] = Long.parseLong(m.group(2));
      s.sf[i] = Long.parseLong(m.group(3));
    }
    for (Matcher m = MISS.matcher(out); m.find(); ) for (int i = 0; i < 3; i++) if (COUNT[i].equals(m.group(1)) && s.miss[i] < 0) s.miss[i] = Long.parseLong(m.group(2));
    return s.app[0] < 0 && s.miss[0] < 0 ? null : s;
  }

  /**
   * 停手那一刻每一层是谁画的。「主机画」= 硬件合成（DEVICE 那几种），「自己画」= 合成服务用图形画（CLIENT）：只要有一层自己画，就多画一遍整屏。
   *
   * <p>写法照 14、一加的 16、17 三份合成服务的程序核对过（反查哪几个字在同一个函数里、什么先后），没有在手机上看过真的输出：
   * <ul>
   *   <li>三版都有「- Output Layer 地址(名字)」，下面一行里有 forceClientComposition=（合成服务自己就定了要画），再下面「hwc: … composition=DEVICE (2)」；
   *   <li>模糊：14 在每层的 backgroundBlurRadius=数 和 blurRegions 那一段；16 起在「visible reason=…」那行，有才写；
   *   <li>颜色变换只有 14 一定会写；圆角 14、17 都不写，一加的 16 自己加了 cornerRadius=。没写的说「?」，不当成 0。
   * </ul>
   */
  static final class Layers {
    private static final Pattern LAYER = Pattern.compile("\\s*- Output Layer (\\S+?)\\((.*)\\)\\s*"), FORCED = Pattern.compile("(?:^|\\s)forceClientComposition=(true|false)\\b"),
        HWC = Pattern.compile("\\s*hwc: .*?\\bcomposition=([A-Za-z_]+)\\b.*"), BLUR = Pattern.compile("\\balpha=\\S+ backgroundBlurRadius=(\\d{1,9})\\b"),
        WHY_BLUR = Pattern.compile(" (?:backgroundBlurRadius|blurRegions\\.size\\(\\))=[1-9]"), ROUND = Pattern.compile("\\s+cornerRadius=([-0-9.]{1,20})"),
        COLOR = Pattern.compile("\\bcolorTransform=((?:\\[?\\[[-0-9.,]{1,80}\\]){4})");
    private static final String SAME = "[[1.000,0.000,0.000,0.000][0.000,1.000,0.000,0.000][0.000,0.000,1.000,0.000][0.000,0.000,0.000,1.000]";
    /** 一共几层；主机画的、自己画的、没说的；自己画的里合成服务自己就定了的 */
    int all, host, own, unknown, forced;
    /** 有圆角、模糊、颜色变换的各几层；-1 = 这一版没写 */
    int round = -1, blur = -1, color = -1;
    /** 自己画的那几层的名字，去掉每次都变的编号 */
    final java.util.Set<String> mine = new java.util.LinkedHashSet<>();
  }

  /** 一层都没看到是 null */
  static Layers layers(String out) {
    Layers r = new Layers();
    java.util.Set<String> seen = new java.util.HashSet<>();
    String name = null, force = null;
    boolean open = false, plain = false;  // 正在看哪一层，还没说谁画的；14 的上一行说没有整层的模糊
    int why = -1, each = -1;
    for (String l : out.split("\n")) {
      Matcher m = Layers.LAYER.matcher(l);
      if (m.matches()) {
        open = seen.add(m.group(1));  // 同一层在别的段里又写一遍的不重复数
        name = m.group(2);
        force = null;
        if (open) {
          r.all++;
          r.unknown++;
        }
        continue;
      }
      if (open && force == null && (m = Layers.FORCED.matcher(l)).find()) force = m.group(1);
      if (open && (m = Layers.HWC.matcher(l)).matches()) {
        open = false;
        String how = m.group(1).toUpperCase(java.util.Locale.ROOT);
        if (how.equals("INVALID")) continue;
        r.unknown--;
        if (how.equals("CLIENT")) {
          r.own++;
          if ("true".equals(force)) r.forced++;
          r.mine.add(brief(name));
        } else r.host++;
        continue;
      }
      if (l.contains(" visible reason=")) {
        why = Math.max(0, why) + (Layers.WHY_BLUR.matcher(l).find() ? 1 : 0);
        continue;
      }
      if ((m = Layers.BLUR.matcher(l)).find()) {
        plain = Integer.parseInt(m.group(1)) == 0;
        each = Math.max(0, each) + (plain ? 0 : 1);
      } else if (plain && l.trim().startsWith("blurRegions ")) {
        plain = false;
        each++;
      }
      if ((m = Layers.ROUND.matcher(l)).lookingAt()) r.round = Math.max(0, r.round) + (m.group(1).matches(".*[1-9].*") ? 1 : 0);
      if ((m = Layers.COLOR.matcher(l)).find()) r.color = Math.max(0, r.color) + (m.group(1).replace("-0.000", "0.000").equals(Layers.SAME) ? 0 : 1);
    }
    r.blur = Math.max(why, each);
    return r.all == 0 ? null : r;
  }

  /** 层的名字：「a1b2c3 包名/界面类#123」→「界面类」。编号每次都不一样，去掉才认得出是不是同一层 */
  static String brief(String name) {
    if (LogDigest.isCrash(name)) return "出错的弹窗";  // 摘要会把这一行当成崩溃
    String s = name.replaceAll("#\\d+|@?0x[0-9a-fA-F]+|\\b(?=[0-9a-f]*\\d)[0-9a-f]{5,8}\\b", "").trim();
    int at = s.lastIndexOf('/');
    if (at >= 0 && s.length() - at > 3 && Character.isLetter(s.charAt(at + 1))) s = s.substring(at + 1);
    return s.isEmpty() ? "没有名字的" : LogDigest.cut(s, 40);
  }

  /**
   * 写进日志的一行。asks = 这次开机问到几次；always = 每次都是自己画的那几层。
   * 层的名字又多又长，放在最后，每次都有的在前：摘要只留得下前面 {@link #WHO} 个字
   */
  static String say(Layers r, int asks, java.util.Collection<String> always) {
    StringBuilder b = new StringBuilder("合成服务画了谁（只看停手那一刻）：").append(r.all).append(" 层，主机画 ").append(r.host).append("、自己画 ").append(r.own);
    if (r.own > 0) b.append("（它自己定的 ").append(r.forced).append("、主机要它画的 ").append(r.own - r.forced).append("）");
    if (r.unknown > 0) b.append("；没说谁画的 ").append(r.unknown);
    b.append("；圆角 ").append(n(r.round)).append("、模糊 ").append(n(r.blur)).append("、颜色变换 ").append(n(r.color)).append(" 层");
    if (r.round < 0 || r.blur < 0 || r.color < 0) b.append("（? = 这一版不写）");
    boolean same = r.own > 0 && always.size() == r.mine.size() && always.containsAll(r.mine);
    if (asks > 1) b.append("；问了 ").append(asks).append(" 次，每次都自己画的：").append(always.isEmpty() ? "没有" : some(always)).append(same ? "，这次也就这些" : "");
    if (r.own > 0 && !(asks > 1 && same)) b.append(asks > 1 ? "；这次自己画的：" : "；自己画的：").append(some(r.mine));
    return b.toString();
  }

  private static String some(java.util.Collection<String> l) {
    StringBuilder b = new StringBuilder();
    int i = 0;
    for (String s : l) {
      if (i == 4) return b.append(" 等 ").append(l.size()).append(" 个").toString();
      b.append(i++ == 0 ? "" : "、").append(s);
    }
    return b.toString();
  }

  /** 写进日志的一行。old = 上一次问到的（null = 第一次）；sec = 隔了几秒；slides = 这中间滑了几下 */
  static String say(Seen now, Seen old, long sec, int slides) {
    StringBuilder b = new StringBuilder("合成服务：");
    if (now.app[0] < 0) b.append("没说时长");
    else {
      b.append("app ").append(now.app[0]).append("、SF ").append(now.sf[0]).append(" 纳秒");
      if (now.app[1] >= 0) b.append("，早 ").append(now.app[1]).append("/").append(now.sf[1]);
      if (now.app[2] >= 0) b.append("，GL 早 ").append(now.app[2]).append("/").append(now.sf[2]);
    }
    b.append("；系统记的漏帧 总 ").append(n(now.miss[0])).append("、HWC ").append(n(now.miss[1])).append("、GPU 没赶上 ").append(n(now.miss[2]));
    if (old == null) return b.append("（第一次问，从它启动算起）").toString();
    for (int i = 0; i < 3; i++) if (now.miss[i] >= 0 && now.miss[i] < old.miss[i]) return b.append("（比上次少：它重启过）").toString();
    b.append("；").append(sec).append(" 秒里滑了 ").append(slides).append(" 下，多了 总 ").append(more(now, old, 0)).append("、HWC ").append(more(now, old, 1)).append("、GPU 没赶上 ").append(more(now, old, 2));
    return b.toString();
  }

  private static String n(long v) {
    return v < 0 ? "?" : Long.toString(v);
  }

  private static String more(Seen a, Seen b, int i) {
    return a.miss[i] < 0 || b.miss[i] < 0 ? "?" : Long.toString(a.miss[i] - b.miss[i]);
  }

  /** Flyme 转发时数到上千，真的漏帧和直通的原版差不多：它说的是到点时上一帧的栅栏响没响，不是显卡快慢 */
  private static final String MISS_NOTE = "（「GPU 没赶上」是系统自己记的，不等于手机的显卡慢；GPU 直通时一直是 0。卡不卡看「滑动」那一节）";

  /** 摘要里那一节的名字；挤的时候要让位（{@link LogDigest#squeeze}） */
  static final String NAME = "合成服务的时长";

  /** 「画了谁」那一行在摘要里最多几个字：加上 vinit 那行，让到最少时（{@link LogDigest#squeeze} 的 280）也还放得下 */
  static final int WHO = 210;

  /** 摘要里的一段：vinit 怎么说、最近一次问到的、那时每一层谁画的（null = 没看到）。挤的时候从后面的行去起，所以谁画的在前 */
  static String section(String vinit, String last, String layers) {
    if (vinit == null && last == null) return "";
    return "==" + NAME + "==\n" + (vinit == null ? "没有另外设（用系统自己的）" : GpuPass.clean(vinit)) + "\n" + (last == null ? "还没滑过，没问" : (layers == null ? "" : LogDigest.cut(GpuPass.clean(layers), WHO) + "\n") + GpuPass.clean(last) + "\n" + MISS_NOTE) + "\n";
  }

  /** 滑动测试比设置时用的一句：看最终的命令行，用户自己写的也算 */
  static String note(List<String> cmd) {
    return "、" + TITLE + " " + (off(cmd) ? "关" : "开");
  }

  static boolean off(List<String> cmd) {
    String v = RunMode.knobValue(cmd, ARG);
    return v == null || v.equals("0");
  }

  /** 滑完一阵、手离开了再问，不会算进滑动里。每次开机从头来 */
  static final class Watch {
    /** 两次至少隔这么久：一次要叫醒合成服务几毫秒 */
    static final long EVERY_MS = 30_000, FIRST_MS = 60_000;
    /** 平时滑完问的，一次开机最多这么多次：它要合成服务把所有图层写一遍，够比就不再打扰。滑动测试自己问的不算 */
    static final int MOST = 10;
    private final VmEngine e;
    /** 第几次开机：以前排着的不算 */
    private int turn;
    private Seen old;
    private long oldAt;
    private int slides, asks;
    private boolean waiting;
    private String vinit, last, layers;
    /** 自己画的层 → 几次看到它自己画；一共看到几次 */
    private final java.util.Map<String, Integer> own = new java.util.LinkedHashMap<>();
    private int looks;

    Watch(VmEngine e) {
      this.e = e;
    }

    synchronized void boot() {
      turn++;
      old = null;
      vinit = last = layers = null;
      own.clear();
      looks = 0;
      slides = asks = 0;
      waiting = false;
    }

    /** 内核日志的一行 */
    void line(String l) {
      int at = l.indexOf("vinit: sf timing ");
      if (at < 0) return;
      synchronized (this) {
        vinit = l.substring(at + 7).trim();
      }
    }

    /** 到桌面了：先记一次，头一回滑才有得比 */
    void booted() {
      later(FIRST_MS);
    }

    /** 又滑了 n 下（{@link SlideWatch#drain}） */
    synchronized void slid(int n) {
      slides += n;
      if (!waiting && asks < MOST) later(old == null ? 0 : Math.max(0, oldAt + EVERY_MS - SystemClock.elapsedRealtime()));
    }

    private synchronized void later(long ms) {
      waiting = true;
      final int t = turn;
      e.ui.postDelayed(() -> idle(t), ms);
    }

    /** 还在滑就再等。界面线程 */
    private void idle(int t) {
      long now = SystemClock.elapsedRealtime(), w = SlideWatch.wait(now, now, 60_000);
      synchronized (this) {
        if (t != turn) return;
        if (w <= 0) {
          waiting = false;
          if (old != null && slides == 0) return;
          asks++;
        }
      }
      if (w > 0) e.ui.postDelayed(() -> idle(t), w);
      else now();
    }

    /** 现在就问一次。滑动测试倒数时、做完后也叫它 */
    void now() {
      final int t, n;
      synchronized (this) {
        t = turn;
        n = slides;
      }
      if (e.guestBusy() == null) new Thread(() -> ask(t, n), "sf-timing").start();
    }

    private void ask(int t, int n) {
      Seen s;
      Layers y;
      try {
        String out = e.guest.run(PROBE, 10_000).outText();
        s = parse(out);
        y = layers(out);
      } catch (IOException x) {
        return;  // 问不到就下次再问
      }
      if (s == null) return;
      String l, who;
      synchronized (this) {
        if (t != turn) return;
        who = y == null ? null : (layers = count(y));
        long at = SystemClock.elapsedRealtime();
        last = l = say(s, old, (at - oldAt) / 1000, n);
        old = s;
        oldAt = at;
        slides = Math.max(0, slides - n);
      }
      e.logOnly(l);
      if (who != null) e.logOnly(who);
    }

    /** 记下这一次，好知道哪一层每次都是自己画的：逼着整屏多画一遍的多半就是它 */
    synchronized String count(Layers y) {
      looks++;
      for (String s : y.mine) if (own.size() < 200 || own.containsKey(s)) own.merge(s, 1, Integer::sum);
      java.util.List<String> always = new java.util.ArrayList<>();
      for (java.util.Map.Entry<String, Integer> x : own.entrySet()) if (x.getValue() == looks) always.add(x.getKey());
      return say(y, looks, always);
    }

    synchronized String section() {
      return SfTiming.section(vinit, last, layers);
    }
  }
}
