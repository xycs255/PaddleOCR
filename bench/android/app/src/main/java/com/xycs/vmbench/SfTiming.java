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

  /** 只读，几百毫秒。各版本的写法一样（14、17 和一加的 16 都核对过） */
  static final String PROBE = "dumpsys SurfaceFlinger 2>/dev/null | grep -E 'app duration:|missed frame count' | head -n 8";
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

  /** 摘要里的一段：vinit 怎么说、最近一次问到的 */
  static String section(String vinit, String last) {
    if (vinit == null && last == null) return "";
    return "==合成服务的时长==\n" + (vinit == null ? "没有另外设（用系统自己的）" : GpuPass.clean(vinit)) + "\n" + (last == null ? "还没滑过，没问" : GpuPass.clean(last) + "\n" + MISS_NOTE) + "\n";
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
    private String vinit, last;

    Watch(VmEngine e) {
      this.e = e;
    }

    synchronized void boot() {
      turn++;
      old = null;
      vinit = last = null;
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
      try {
        s = parse(e.guest.run(PROBE, 10_000).outText());
      } catch (IOException x) {
        return;  // 问不到就下次再问
      }
      if (s == null) return;
      String l;
      synchronized (this) {
        if (t != turn) return;
        long at = SystemClock.elapsedRealtime();
        last = l = say(s, old, (at - oldAt) / 1000, n);
        old = s;
        oldAt = at;
        slides = Math.max(0, slides - n);
      }
      e.logOnly(l);
    }

    synchronized String section() {
      return SfTiming.section(vinit, last);
    }
  }
}
