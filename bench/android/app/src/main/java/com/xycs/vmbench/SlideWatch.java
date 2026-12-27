package com.xycs.vmbench;

import android.os.SystemClock;
import android.view.Display;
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
  }

  static long wait(long now, long since, long most) {
    return wait(touching, upAt, now, since, most);
  }

  /** 手指要按下了（事件送进虚拟机以前叫） */
  static void down(VmEngine e, Display d, boolean force) {
    touching = true;
    if (VmGfx.canSlides()) VmGfx.slideOn(force || e.store.prefs().getBoolean(PREF, true) ? 1 : 0, mhz(d), e.guestVsyncHz());
  }

  /** 全抬起来了。手机可能一松手就降刷新率：惯性滑动快完的时候再看一眼 */
  static void up(VmEngine e, Display d) {
    upAt = SystemClock.elapsedRealtime();
    touching = false;
    if (!VmGfx.canSlides()) return;
    POOL.schedule(() -> VmGfx.slideOn(-1, mhz(d), 0), 800, TimeUnit.MILLISECONDS);
    POOL.schedule(() -> drain(e), SETTLE_MS, TimeUnit.MILLISECONDS);
  }

  /** 滑完了的取回来 */
  static synchronized void drain(VmEngine e) {
    String s = VmGfx.slides();
    if (s.isEmpty()) return;
    for (String l : s.split("\n")) {
      e.logOnly(SlideLog.PREFIX + l);
      e.slideTest.got(l);
    }
    e.sf.slid(s.split("\n").length);
  }
}
