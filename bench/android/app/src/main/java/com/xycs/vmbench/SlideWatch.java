package com.xycs.vmbench;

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

  /** 手指要按下了（事件送进虚拟机以前叫） */
  static void down(VmEngine e, Display d, boolean force) {
    if (VmGfx.canSlides()) VmGfx.slideOn(force || e.store.prefs().getBoolean(PREF, true) ? 1 : 0, mhz(d), e.guestVsyncHz());
  }

  /** 全抬起来了。手机可能一松手就降刷新率：惯性滑动快完的时候再看一眼 */
  static void up(VmEngine e, Display d) {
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
  }
}
