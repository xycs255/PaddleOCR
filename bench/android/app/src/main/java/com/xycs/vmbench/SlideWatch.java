package com.xycs.vmbench;

import android.os.SystemClock;
import android.view.Display;
import java.io.File;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 每次在画面上滑动，让渲染器逐帧记时刻（android/gfx/slidelog.h），滑完取回一行写进日志（{@link SlideLog} 认它）。
 * 记在渲染器固定大小的内存里；算账、写日志都在这里的一个低优先级线程上，松手 1.4 秒以后才做，闲了线程就没了。
 */
final class SlideWatch {
  /** 开发者选项「记下每次滑动」，默认开。只是记，不改画面；每次按下时读，改了马上生效 */
  static final String PREF = "slideLog";
  /** 渲染器松手后再记 1 秒，等手机说完最后几帧要 0.3 秒 */
  static final int SETTLE_MS = 1400;

  /** 我们自己的诊断最多给滑动让多少秒，默认 60；0 = 到点就跑（v166 的做法） */
  static final String WAIT_PREF = "diagWait";
  static final int WAIT_SEC = 60;
  /** 手指离开这么久才算不滑了 */
  static final int QUIET_MS = 3000;
  /** 手指按着；上次离开的时刻（SystemClock.elapsedRealtime），0 = 还没碰过 */
  private static volatile boolean touching;
  private static volatile long upAt;
  /** 一共按下过几次（按键也算）、最近一次什么时候；{@link #awaitDown} 等在 DOWN 上 */
  private static final Object DOWN = new Object();
  private static int downs;
  private static volatile long downAt;

  /** 手指按下时虚拟机主进程已经读盘缺页几次；-1 = 不知道。按下、取回都在 {@link #POOL} 的线程上读，不占界面线程 */
  private static final class Press {
    long faults = -1;
  }

  private static volatile Press press;

  /** 「滑动时的渲染器」一行：至少隔这么久、一次开机最多几行；别人取过渲染器统计（取一次清零一次），这么久以内不动它 */
  static final String STATS = "滑动时的渲染器：";
  static final int STATS_EVERY_MS = 30_000, STATS_MOST = 10, STATS_AWAY_MS = 300_000;
  private static volatile long takenAt;
  private static long statsAt;
  private static int statsN;
  private static java.lang.ref.WeakReference<Object> statsBoot = new java.lang.ref.WeakReference<>(null);

  private static final ScheduledThreadPoolExecutor POOL = pool();

  private SlideWatch() {}

  private static ScheduledThreadPoolExecutor pool() {
    ScheduledThreadPoolExecutor p = new ScheduledThreadPoolExecutor(1, r -> {
      Thread t = new Thread(r, "slide-log");
      t.setDaemon(true);
      t.setPriority(Thread.MIN_PRIORITY);
      return t;
    });
    p.setKeepAliveTime(10, TimeUnit.SECONDS);
    p.allowCoreThreadTimeOut(true);
    return p;
  }

  private static int mhz(Display d) {
    return d == null ? 0 : Math.round(d.getRefreshRate() * 1000);
  }

  /** 还要让多久（毫秒）；0 = 现在就能跑。since = 本来该跑的时刻，most = 最多让多久 */
  static long wait(boolean touching, long upAt, long now, long since, long most) {
    long left = since + most - now, w = touching ? 500 : upAt == 0 || upAt > now ? 0 : upAt + QUIET_MS - now;
    return Math.max(0, Math.min(w, left));
  }

  /** 多久没碰过画面了（毫秒）；0 = 正按着，没碰过是很大的数 */
  static long quiet(long now) {
    return touching ? 0 : upAt == 0 || upAt > now ? Long.MAX_VALUE : now - upAt;
  }

  /** 按了虚拟机的键（返回、主页、音量……）：也算碰过 */
  static void key() {
    upAt = SystemClock.elapsedRealtime();
    bump();
  }

  /** 在界面线程上：只叫醒等着的那一条，几微秒 */
  private static void bump() {
    synchronized (DOWN) {
      downAt = SystemClock.elapsedRealtime();
      downs++;
      DOWN.notifyAll();
    }
  }

  static int downs() {
    synchronized (DOWN) {
      return downs;
    }
  }

  static long downAt() {
    return downAt;
  }

  /** 等到按下的次数不是 seen 了，最多等这么久。返回现在的次数 */
  static int awaitDown(int seen, long ms) throws InterruptedException {
    synchronized (DOWN) {
      for (long end = System.nanoTime() + ms * 1_000_000, left; downs == seen && (left = (end - System.nanoTime()) / 1_000_000) > 0; ) DOWN.wait(left);
      return downs;
    }
  }

  static long wait(long now, long since, long most) {
    return wait(touching, upAt, now, since, most);
  }

  /** 手指要按下了（事件送进虚拟机以前叫） */
  static void down(VmEngine e, Display d, boolean force) {
    touching = true;
    bump();
    e.phoneVsync.touch();
    if (!VmGfx.canSlides()) return;
    boolean on = force || e.store.prefs().getBoolean(PREF, true);
    Press p = press = on ? new Press() : null;
    if (on) POOL.execute(() -> p.faults = faults(e));
    VmGfx.slideOn(on ? 1 : 0, mhz(d), e.guestVsyncHz());
  }

  /** 全抬起来了。手机可能一松手就降刷新率：惯性滑动快完的时候再看一眼 */
  static void up(VmEngine e, Display d) {
    upAt = SystemClock.elapsedRealtime();
    touching = false;
    if (!VmGfx.canSlides()) return;
    POOL.schedule(() -> VmGfx.slideOn(-1, mhz(d), 0), 800, TimeUnit.MILLISECONDS);
    Press p = press;
    POOL.schedule(() -> drain(e, p), SETTLE_MS, TimeUnit.MILLISECONDS);
  }

  private static long faults(VmEngine e) {
    HostProcs p = e.procs();
    return p == null ? -1 : PhoneMem.majflt(new File("/proc"), p.vmPid);
  }

  /**
   * 接在渲染器那一行后面的两个数：从按下到取回来，手机上虚拟机主进程多了几次读盘缺页；手机现在可用多少 MB。读不到的不写。
   * 接着又滑时会有一小段算在两下里
   */
  static String host(long before, long now, long avail) {
    return (before < 0 || now < before ? "" : " flt=" + (now - before)) + (avail < 0 ? "" : " avail=" + avail);
  }

  /** 滑完了的取回来 */
  static void drain(VmEngine e) {
    drain(e, null);
  }

  /** p 是哪一次按下的，null = 不知道。一般一次就取回那一下；积了好几下时只有最后一下能对上 */
  private static synchronized void drain(VmEngine e, Press p) {
    String s = VmGfx.slides();
    if (s.isEmpty()) return;
    String[] all = s.split("\n");
    for (int i = 0; i < all.length; i++) {
      String l = i < all.length - 1 || p == null ? all[i] : all[i] + host(p.faults, faults(e), PhoneMem.availMb(new File("/proc")));
      e.logOnly(SlideLog.PREFIX + l);
      e.slideTest.got(l);
    }
    e.sf.slid(all.length);
    stats(e);
  }

  /** 别人要取渲染器统计了（测画面、远程实验室、自检） */
  static void statsTaken() {
    takenAt = Math.max(1, SystemClock.elapsedRealtime());
  }

  private static void stats(VmEngine e) {
    long now = SystemClock.elapsedRealtime();
    Object boot = e.thisBoot();
    boolean first = boot == null || statsBoot.get() != boot;
    if (first) statsN = 0;
    if (boot == null || statsN >= STATS_MOST || !first && now - statsAt < STATS_EVERY_MS) return;
    if (takenAt != 0 && now - takenAt < STATS_AWAY_MS || e.measuring() || e.slideTest.comparingNow()) return;
    String l = statsLine(VmGfx.slideStats());
    if (l.isEmpty()) return;
    statsBoot = new java.lang.ref.WeakReference<>(boot);
    statsAt = now;
    statsN++;
    e.logOnly(STATS + l + (first ? "（这一行从开机算起）" : ""));
  }

  /** vmgfx_stats 的一大段里只留：多少秒、往返几次多久、哪几个调用最多、每次合成对应几次往返。认不出来是空串 */
  static String statsLine(String raw) {
    int colon = raw.indexOf(" 秒：");
    if (colon <= 0) return "";
    StringBuilder b = new StringBuilder(raw.substring(0, colon)).append(" 秒");
    int n = 0;
    for (String p : raw.split("；"))
      if (p.startsWith("往返 ") || p.startsWith("往返最多的调用") || p.startsWith("全部 pipe 往返")) {
        b.append("；").append(p);
        n++;
      }
    return n == 0 ? "" : b.toString();
  }
}
