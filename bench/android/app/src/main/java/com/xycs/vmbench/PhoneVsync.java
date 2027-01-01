package com.xycs.vmbench;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import androidx.annotation.RequiresApi;
import java.util.HashMap;
import java.util.Map;

/**
 * 跟着手机的 vsync（docs/refresh-rate.md §4）：每秒问一次手机屏幕的节奏，经渲染器告诉虚拟机的内核。
 * 只在 vinit 说补丁打上了、画面正接着的时候问；停了 5 秒内核就退回自己的定时器，所以这边出任何毛病都只是和以前一样。
 */
final class PhoneVsync {
  static final String PREF = "vsyncAlign", TITLE = "跟着手机的屏幕刷新", ARG = "vm.vsync=";
  private static final String LINE = "vinit: vsync patch ";
  static final long EVERY_MS = 1000;
  /** 手指按下时问，离上次至少这么久 */
  static final long TOUCH_MS = 200;
  /** 问到的多半还是老的一档时，隔这么久再问，一回最多这么多次 */
  static final long AGAIN_MS = 100;
  static final int AGAIN = 5;

  /** 问到的节奏交到这：赶上某次刷新最晚要交帧的时刻、周期，CLOCK_MONOTONIC 纳秒 */
  interface Got {
    void vsync(long deadline, long period);
  }

  /** 手机的屏幕。都在 {@link #handler} 的线程里叫 */
  interface Screen {
    /** 等下一次 vsync，把节奏交给 g（可以不叫） */
    void ask(Got g);

    /** 屏幕自己报的周期（纳秒），0 = 不知道。手机刚升刷新率时，{@link #ask} 问到的还会是老的 */
    default long says() {
      return 0;
    }
  }

  /** 收的那头 */
  interface Out {
    /** 画面正接着；没人看的时候不用问 */
    boolean shown();

    void vsync(long deadline, long period);
  }

  private final Screen screen;
  private final Out out;
  private HandlerThread th;
  private Handler handler;
  /** 加一就作废前面排着的、还没回来的 */
  private int turn;
  /** 上次问、下次要问的时刻（uptimeMillis）；没排着是 MAX_VALUE */
  private long askedAt, due = Long.MAX_VALUE;
  /** 上次问到的周期，0 = 还没问到过；还能多问几次 */
  private long last;
  private int more;
  /** 屏幕自己报的周期 → 真正量到过的周期 */
  private final Map<Long, Long> real = new HashMap<>();

  PhoneVsync(Screen screen, Out out) {
    this.screen = screen;
    this.out = out;
  }

  /** 内核日志的一行。null = 不关我的事；空的 = 补丁打上了，开始报；别的 = 没打上的原因 */
  synchronized String line(String line) {
    int at = line.indexOf(LINE);
    if (at < 0) return null;
    if (!line.startsWith("ok", at + LINE.length())) return "（" + line.substring(at + LINE.length()).trim() + "）";
    if (th == null) {
      th = new HandlerThread("vm-vsync");
      th.start();
      handler = new Handler(th.getLooper());
    }
    next(0);
    return "";
  }

  /** 刷新率变了、画面刚接上：马上报一次，不等下一秒 */
  synchronized void kick() {
    if (th == null) return;
    more = AGAIN;
    next(0);
  }

  /** 手指按下了：手机闲着时降过刷新率的话，这时正要升回去。刚问过就等满 {@link #TOUCH_MS} 再问，已经排着更早的就不用再排 */
  synchronized void touch() {
    if (th == null) return;
    more = AGAIN;
    long now = SystemClock.uptimeMillis(), at = Math.max(now, askedAt + TOUCH_MS);
    if (due > at) next(at - now);
  }

  private static boolean differ(long a, long b) {
    return a > 0 && b > 0 && Math.abs(a - b) > b / 50;
  }

  /**
   * 手机刚升上刷新率、还没量过屏幕时，说的是名义上的周期（8.333，其实 8.29）。照它走一秒就错开 5 毫秒，正好是手指刚按下的那一秒。
   * 所以说的和名义上一样时，用这一档上次量到的；没量到过就照它说的
   */
  private long real(long period, long says) {
    if (says <= 0 || differ(period, says)) return period;
    if (Math.abs(period - says) * 2000 <= says) return real.getOrDefault(says, period);
    real.put(says, period);
    return period;
  }

  /** 问到了：和屏幕说的对不上，或者和上次的不一样，手机多半正在换，过一会儿再问；对上了就不再多问 */
  private void heard(long period, long says) {
    boolean moving = differ(period, says) || differ(period, last);
    last = period;
    if (!moving) more = 0;
    if (more <= 0) return;
    more--;
    next(AGAIN_MS);
  }

  synchronized boolean on() {
    return th != null;
  }

  synchronized void stop() {
    turn++;
    if (th == null) return;
    handler.removeCallbacksAndMessages(null);
    th.quitSafely();
    th = null;
    handler = null;
    last = 0;
    more = 0;
    due = Long.MAX_VALUE;
  }

  private synchronized void next(long ms) {
    final int t = ++turn;
    due = SystemClock.uptimeMillis() + ms;
    handler.postDelayed(() -> run(t), ms);
  }

  private void run(int t) {
    boolean shown = out.shown();  // 不能拿着锁问：它要的锁，kick 的那边正拿着
    synchronized (this) {
      if (t != turn) return;
      due = Long.MAX_VALUE;
      if (!shown) return;  // 接上时 kick 会再叫起来
      askedAt = SystemClock.uptimeMillis();
      next(EVERY_MS);
    }
    screen.ask((deadline, period) -> {
      long says = screen.says(), p;
      synchronized (this) {
        if (th == null) return;
        heard(period, says);
        p = real(period, says);
      }
      out.vsync(deadline, p);
    });
  }

  /** 好几次刷新的预计上屏时刻 → 周期；看不出来用 fallback */
  static long period(long[] presents, long fallback) {
    int n = presents.length - 1;
    if (n < 1) return fallback;
    long p = Math.round((presents[n] - presents[0]) / (double) n);
    return p >= 2_000_000 && p <= 50_000_000 ? p : fallback;
  }

  /**
   * 安卓 13 以前没有现成的期限：frame 是 App 的 vsync，比屏幕的晚 appOffset；要在屏幕某次 vsync 上看到，得早 lead 交。
   * 返回 frame 以后的第一个期限
   */
  static long deadline(long frame, long appOffset, long lead, long period) {
    long d = frame - appOffset - lead;
    return d + Math.floorDiv(frame - d, period) * period + period;
  }

  static Screen phone(Context ctx) {
    return new Screen() {
      @Override
      public long says() {
        Display d = PhoneScreen.main(ctx);
        float hz = d == null ? 0 : d.getRefreshRate();
        return hz >= 20 && hz <= 500 ? Math.round(1e9 / hz) : 0;
      }

      @Override
      public void ask(Got g) {
        Display d = PhoneScreen.main(ctx);
        long p = says();
        if (d == null || p == 0) return;
        Choreographer c = Choreographer.getInstance();
        if (Build.VERSION.SDK_INT >= 33) Tiramisu.ask(c, p, g);
        else c.postFrameCallback(t -> g.vsync(deadline(t, d.getAppVsyncOffsetNanos(), d.getPresentationDeadlineNanos(), p), p));
      }
    };
  }

  @RequiresApi(33)
  private static final class Tiramisu {
    static void ask(Choreographer c, long fallback, Got g) {
      c.postVsyncCallback(f -> {
        Choreographer.FrameTimeline[] t = f.getFrameTimelines();
        long[] at = new long[t.length];
        for (int i = 0; i < at.length; i++) at[i] = t[i].getExpectedPresentationTimeNanos();
        g.vsync(f.getPreferredFrameTimeline().getDeadlineNanos(), period(at, fallback));
      });
    }
  }
}
