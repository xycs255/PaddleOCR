package com.xycs.vmbench;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机内存紧张时，让虚拟机把用不着的内存还给手机（内核补丁 0128，{@code /proc/um_give_back}）。
 *
 * <p>安卓用过一次的内存就一直占着手机的，空闲了也不还。手机内存不够时先把它压进 zram，再不够就杀掉整个 App。
 * 这里隔一会儿看一眼手机还剩多少（不进虚拟机），紧张了才请虚拟机丢掉一点没人用的文件缓存、把空闲页还回来。
 * 什么时候要、要多少由 {@link Gate} 定；开机、测试、后台活、关机时都不做（{@link Io#busy}）。
 *
 * <p>在前台不丢文件缓存，只还空闲的，而且一小步一小步地还（{@link #FRONT}）。以前前台也一次丢 256–512 MB：v161 真机上那次清了 561 MB，
 * 只还回 144 MB，停了 237 毫秒，丢掉的多半马上又要读回来。真要丢等切到后台，那时马上就会来一次。
 *
 * <p>多久看一眼：App 在前台、手机很宽松时 {@link #POLL_MS}；在后台，或者剩得不多时 {@link #FAST_MS}，这时只读一个文件，不问系统服务。
 * 来电话、开相机几秒钟就要走一两 GB，等 20 秒就晚了。
 */
final class MemGive {
  interface Io {
    /** 现在不能打扰虚拟机的原因；null = 可以 */
    String busy();

    /** 手机现在的内存（要问系统服务） */
    Phone phone();

    /** 只要可用的 MB，读一个文件；读不到是 -1 */
    default long avail() {
      return -1;
    }

    /** 虚拟机现在占着手机多少 MB；不知道是 -1 */
    default long held() {
      return -1;
    }

    /** {@link MemFlow} 全管了：这里什么也不做 */
    default boolean flow() {
      return false;
    }

    /** {@link MemFlow} 正在随时还空闲的：在前台这里就没有事做 */
    default boolean freeing() {
      return false;
    }

    /** 马上要还了：请 {@link MemFlow} 先停手让开 */
    default void hush() {}

    GuestShell.Res run(String script) throws IOException;

    /** 写一行进日志 */
    void log(String msg);
  }

  /** 设置名：开关（默认开）；自己关掉的（{@link #stopped}） */
  static final String PREF = "memGive", PREF_OFF = "memGiveOff";
  static final String TITLE = "手机内存紧张时归还内存";
  /** 日志里这种行的开头 */
  static final String LOG = LogDigest.GIVE;

  static final long POLL_MS = 20_000, FAST_MS = 2_000;
  /** 切到后台（或者回来）以后这么久看第一眼；接着这段时间每次都问系统服务，前后台、重要性要过一会儿才对 */
  static final long LEAVE_MS = 1_500, EAGER_MS = 10_000;
  /**
   * 开完机先不管这么久。用户正看着时，等自动诊断、第二份诊断摘要做完再说；在后台就不能等：看不见画面，慢一点没关系，
   * 而手机清理后台 App 就挑这时候（真机上有一次开机后 171 秒就没了）。正在诊断的话 {@link Io#busy} 还会挡着
   */
  static final long SETTLE_MS = 150_000, BACK_SETTLE_MS = 20_000;
  /** 归还以后这么快虚拟机就出错停了：不排除是它弄坏的 */
  static final long SUSPECT_MS = 60_000;

  /** 手机的内存，MB */
  static final class Phone {
    final long avail, total, threshold;
    /** 系统服务说的可用，只写进日志：和 avail 差得多，说明这台手机的系统把虚拟机占的也算成了可用 */
    long sys = -1;
    /** 系统自己说内存低了；App 在后台 */
    final boolean low, back;

    Phone(long avail, long total, long threshold, boolean low, boolean back) {
      this.avail = avail;
      this.total = total;
      this.threshold = threshold;
      this.low = low;
      this.back = back;
    }

    /** 只有可用的变了 */
    Phone at(long avail) {
      return new Phone(avail, total, threshold, avail < threshold, back);
    }

    /** avail 是 {@link PhoneMem#availMb} 读到的，-1 = 用系统服务说的。安卓 15 初版及以前它把 Cached 全算成可用，虚拟机占的（memfd）也在里面，会以为还很宽松 */
    static Phone now(Context c, long avail) {
      ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
      ((ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(m);
      ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
      ActivityManager.getMyMemoryState(me);
      Phone p = new Phone(avail >= 0 ? avail : m.availMem >> 20, m.totalMem >> 20, m.threshold >> 20, m.lowMemory,
          me.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND);
      p.sys = m.availMem >> 20;
      return p;
    }
  }

  /**
   * 要不要、多久一次。只算数，不碰系统。每一级各记各的等待：手机一直有点紧张、隔很久才要一次时，忽然很紧张了还是马上要。
   */
  static final class Gate {
    /** 从轻到重：占得太多、有点紧、刚到后台、掉得很快、很紧 */
    static final int NO = 0, LIMIT = 1, TIGHT = 2, BACK = 3, SUDDEN = 4, URGENT = 5;
    /** 不管哪一级，离上一次至少这么久。后两级隔 QUICK_MS 就行（上一次就是很紧的除外）：刚到后台、刚开始掉时要过一点，几秒后可能就很紧了 */
    static final long STEP_MS = 60_000, QUICK_MS = 10_000;
    /** 等待最多翻几倍（16 倍） */
    static final int MAX_STREAK = 4;
    /** 还回来的不到这么多就是没什么可还的，久一点再问 */
    static final long USEFUL_MB = 64;
    /** 宽松了这么久才算这一阵过去了，重新从最短的等待数起。归还本身会让数字好看一会儿，那不算。LIMIT 另算，见 {@link #fits} */
    static final long CALM_MS = 10 * 60_000;

    /** 每一级最早什么时候能再要、等待翻了几倍 */
    private final long[] next = new long[6];
    private final int[] streak = new int[6];
    /** 这之前都不要；后两级看 hard */
    private long gap, hard;
    /** 最近 TREND_MS 里看到的 {什么时候, 可用}，归还一次就清掉（还回来的不算） */
    static final long TREND_MS = 10_000;
    private final ArrayDeque<long[]> seen = new ArrayDeque<>();
    /** 从什么时候起一直宽松；-1 = 现在不宽松 */
    private long calm = -1;
    /** 从什么时候起虚拟机占得不多（或者占多少都不用管）；-1 = 现在占多了。LIMIT 本来就在手机宽松时做，不能跟着 calm 从头数 */
    private long fits = -1;
    /** 上一眼在后台 */
    private boolean wasBack;
    /** 这次在后台已经要过了 */
    private boolean backDone;

    static long tight(Phone p) {
      return Math.max(p.total / 8, p.threshold * 3 / 2);
    }

    static long urgent(Phone p) {
      return Math.max(p.total / 16, p.threshold * 5 / 4);
    }

    /** 剩得不算多：要看勤一点。高过这条就什么也不用做 */
    static boolean near(Phone p) {
      return p.avail < p.total / 3;
    }

    /** 虚拟机占着多少算太多：手机的 45%，和设置里提醒的那条一样；最小的内存档总是够用 */
    static long cap(Phone p) {
      return Math.max(VmStore.MIN_MEM_MB, p.total * 45 / 100);
    }

    /** 要不要看虚拟机占了多少：手机宽松、或者用户正看着又不紧张时，占多少都不管 */
    static boolean limited(Phone p) {
      return near(p) && (p.back || !relaxed(p));
    }

    /** 最近这几秒少了多少 MB */
    long drop(Phone p) {
      long top = p.avail;
      for (long[] s : seen) top = Math.max(top, s[1]);
      return top - p.avail;
    }

    /** 掉得很快，照这样再来两次就紧张了。只在后台算：前台多半是虚拟机自己在用 */
    private boolean sudden(Phone p) {
      long d = drop(p);
      return p.back && d >= Math.max(384, p.total / 24) && p.avail - 2 * d < tight(p);
    }

    /** 高过这条才算缓过来了，和 {@link #tight} 隔开：在线上来回跳不算 */
    static boolean relaxed(Phone p) {
      return !p.low && p.avail >= tight(p) * 3 / 2;
    }

    int want(Phone p, long now) {
      return want(p, -1, now);
    }

    /** held 是虚拟机占着多少 MB，-1 = 不知道 */
    int want(Phone p, long held, long now) {
      if (p.back && !wasBack) seen.clear();  // 在前台时少掉的多半是虚拟机自己用的
      wasBack = p.back;
      while (!seen.isEmpty() && now - seen.peekFirst()[0] > TREND_MS) seen.removeFirst();
      seen.addLast(new long[] {now, p.avail});
      if (!p.back) backDone = false;
      if (!relaxed(p)) calm = -1;
      else if (calm < 0) calm = now;
      else if (now - calm >= CALM_MS) {
        Arrays.fill(next, TIGHT, next.length, 0);
        Arrays.fill(streak, TIGHT, streak.length, 0);
      }
      if (limited(p) && (held < 0 || held > cap(p))) fits = -1;
      else if (fits < 0) fits = now;
      else if (now - fits >= CALM_MS) next[LIMIT] = streak[LIMIT] = 0;
      if (now < hard) return NO;
      if ((p.low || p.avail < urgent(p)) && now >= next[URGENT]) return URGENT;
      if (sudden(p) && now >= next[SUDDEN]) return SUDDEN;
      if (now < gap) return NO;
      // 刚到后台，手机又不宽松：趁别的 App 还没要内存先还。看不见画面，慢一点没关系
      if (p.back && !backDone && near(p) && now >= next[BACK]) return BACK;
      if (p.avail < tight(p) && now >= next[TIGHT]) return TIGHT;
      return limited(p) && held > cap(p) + 256 && now >= next[LIMIT] ? LIMIT : NO;
    }

    /**
     * 要过一次了：gave 是还回来多少 MB；-1 = 没问成，或者时间到了没做完，还有没有不知道。一直紧张的话越隔越久，免得虚拟机刚丢掉又读回来。
     */
    void did(int level, boolean back, long gave, long now) {
      if (back) backDone = true;
      // 没什么可还的：很紧张时也隔 4 分钟再问，虚拟机里可能又空出来一些；别的时候隔最久
      if (gave >= 0 && gave < USEFUL_MB) streak[level] = Math.max(streak[level], level >= BACK ? 2 : MAX_STREAK);
      gap = now + STEP_MS;
      hard = level == URGENT ? gap : now + QUICK_MS;
      next[level] = now + (STEP_MS << Math.min(streak[level], MAX_STREAK)) * (level <= TIGHT ? 2 : 1);
      streak[level]++;
      for (int l = LIMIT; l <= TIGHT && l < level; l++) next[l] = Math.max(next[l], next[level]);  // 重的刚要过，轻的不用紧跟着再来一次
      calm = -1;
      seen.clear();
    }

    /**
     * 一次最多丢多少缓存、还多少、给虚拟机留多少现成的空闲内存（MB）。先还空闲的，不够才丢缓存。内核另有上限：缓存最多丢一半，一共大约 6 秒。
     * 在前台是 {@link #FRONT}，由 {@link #script} 分几小步做
     */
    static String ask(int level, Phone p, long held) {
      if (!p.back) return FRONT;
      if (level == LIMIT) return "cache=256 free=" + Math.min(1024, held - cap(p)) + " keep=256";
      if (level == BACK && p.avail >= p.total / 5) return "cache=256 free=4096 keep=256";  // 还不急：空闲的都还，缓存少丢
      return level == TIGHT ? "cache=256 free=1024 keep=256" : "cache=512 free=4096 keep=128";
    }

    static String why(int level) {
      return level == URGENT ? "手机内存很紧张" : level == SUDDEN ? "手机内存掉得很快" : level == BACK ? "切到后台，手机剩的内存不多"
          : level == LIMIT ? "虚拟机占的内存太多" : "手机内存紧张";
    }
  }

  /** 内核没有这个文件 */
  static final int NO_KERNEL = 97;

  /** 在前台的一步：不丢文件缓存，还 64 MB 空闲的（真机上连丢带还 506 MB 用 364 毫秒，照这个算一步约 46 毫秒）；一共最多 FRONT_STEPS 步，中间歇一会儿 */
  static final String FRONT = "cache=0 free=64 keep=256";
  static final int FRONT_STEPS = 8;

  /** 一步做满了（end=enough）才有下一步：空闲的还完了、碎了、到时间了都停 */
  static String script(String ask) {
    boolean front = ask.equals(FRONT);
    return "f=/proc/um_give_back; [ -e $f ] || exit " + NO_KERNEL + "\n" + (front ? "i=0; while :; do\n" : "") + "echo '" + ask + "' >$f; r=$?\ncat $f\n"
        + (front ? "i=$((i+1)); [ $r = 0 ] && [ $i -lt " + FRONT_STEPS + " ] && grep -q '^last .* end=enough ' $f || break\nsleep 0.2\ndone\n" : "") + "exit $r";
  }

  /** 内核的回答里「名字=数」的数；没有是 -1 */
  static long num(String out, String line, String key) {
    Matcher m = Pattern.compile("(?m)^" + line + " .*?\\b" + key + "=(\\d+)").matcher(out);
    return m.find() ? Long.parseLong(m.group(1)) : -1;
  }

  /** 分几步做的，每步答一次「last …」：加起来。一次也没有是 -1 */
  static long sum(String out, String key) {
    long n = -1;
    for (String l : out.split("\n")) if (l.startsWith("last ")) n = Math.max(n, 0) + Math.max(0, num(l, "last", key));
    return n;
  }

  private final Context ctx;
  private final SharedPreferences prefs;
  private final Io io;
  private Handler h;
  private final Runnable poll = this::poll;
  private Gate gate;
  /** 每次开机、停止加一 */
  private volatile int gen;
  volatile boolean on;
  /** 这次开机不用再看了（内核没有、出错） */
  private boolean quit;
  /** 系统刚说过内存不够（onTrimMemory），下一次看的时候算上 */
  private volatile boolean pressed;
  /** 上一次归还是什么时候开始的；0 = 这次开机没有过 */
  volatile long lastAt;
  private long bootedAt;
  /** 上一次看到的、什么时候问的系统服务、到什么时候为止每次都问 */
  private Phone last;
  private long fullAt;
  private volatile long eager;
  /** 这次开机的第一眼记过了；上一次「该还没还」的原因，同一个原因一阵只记一次 */
  private boolean looked, lookedOn;
  private String missed;
  /** 连着几次出错；到这么多次这次开机就不再试 */
  private int fails;
  static final int MAX_FAILS = 3;

  /** h 是测试用的；null = 第一次要用时自己起一个线程 */
  MemGive(Context ctx, SharedPreferences prefs, Io io, Handler h) {
    this.ctx = ctx;
    this.prefs = prefs;
    this.io = io;
    this.h = h;
  }

  private final ComponentCallbacks2 trim = new ComponentCallbacks2() {
    @Override
    @SuppressWarnings("deprecation")
    public void onTrimMemory(int level) {
      // 20 = 界面看不见了，40 = 排进可以清理的后台，都不等于内存不够；别的（安卓 13 及以前）才是。
      // 开着虚拟机时有前台服务，按 AOSP 的写法 20 也不会来，所以切到后台靠下面的 shown
      if (level != TRIM_MEMORY_UI_HIDDEN && level != TRIM_MEMORY_BACKGROUND) pressed = true;
      soon(3000);
    }

    @Override
    public void onLowMemory() {
      pressed = true;
      soon(3000);
    }

    @Override
    public void onConfigurationChanged(Configuration c) {}
  };

  /** App 的界面出来了、看不见了：在不在后台由系统说了算，这里只是马上去看。App 自己的两页互相切也会来，那时系统说还在前台 */
  private final Application.ActivityLifecycleCallbacks shown = new Application.ActivityLifecycleCallbacks() {
    @Override public void onActivityStarted(Activity a) { soon(LEAVE_MS); }
    @Override public void onActivityStopped(Activity a) { soon(LEAVE_MS); }
    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override public void onActivityResumed(Activity a) {}
    @Override public void onActivityPaused(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    @Override public void onActivityDestroyed(Activity a) {}
  };

  /** 安卓启动完成（任何线程） */
  synchronized void booted() {
    end();
    if (h == null) {
      HandlerThread t = new HandlerThread("mem-give");
      t.setDaemon(true);
      t.start();
      h = new Handler(t.getLooper());
    }
    on = true;
    quit = false;
    pressed = false;
    lastAt = 0;
    gate = new Gate();
    last = null;
    eager = 0;
    looked = lookedOn = false;
    fails = 0;
    missed = null;
    io.log(LogDigest.LOOK + "开机后在前台 " + SETTLE_MS / 1000 + " 秒、在后台 " + BACK_SETTLE_MS / 1000 + " 秒内先不看");
    bootedAt = SystemClock.elapsedRealtime();
    ctx.registerComponentCallbacks(trim);
    ((Application) ctx).registerActivityLifecycleCallbacks(shown);
    h.postDelayed(poll, BACK_SETTLE_MS);
  }

  /**
   * 虚拟机停了（任何线程）。crashed = 它自己出错停的（不是手机杀的，也不是关机）：刚还过内存的话先关掉这个功能，用户可以再打开。
   */
  synchronized void stopped(boolean crashed) {
    long at = lastAt;
    end();
    if (!crashed || at == 0 || SystemClock.elapsedRealtime() - at > SUSPECT_MS) return;
    prefs.edit().putBoolean(PREF, false).putBoolean(PREF_OFF, true).apply();
    io.log(LOG + "归还内存后不到一分钟虚拟机就出错停了，不知道和它有没有关系，先把「" + TITLE + "」关掉（「设置 → 更多」里可以再打开）");
  }

  private void end() {
    gen++;
    if (!on) return;
    on = false;
    lastAt = 0;
    h.removeCallbacks(poll);
    ctx.unregisterComponentCallbacks(trim);
    ((Application) ctx).unregisterActivityLifecycleCallbacks(shown);
  }

  /** 系统来打招呼：等一下，前后台切换落定了再看 */
  private synchronized void soon(long ms) {
    if (!on || quit) return;
    eager = SystemClock.elapsedRealtime() + EAGER_MS;
    long first = bootedAt + BACK_SETTLE_MS - SystemClock.elapsedRealtime();
    h.removeCallbacks(poll);
    h.postDelayed(poll, Math.max(ms, first));
  }

  private void poll() {
    int g = gen;
    boolean more = true;
    try {
      more = look(g);
    } catch (RuntimeException e) {  // 系统服务偶尔会抛；下次再看
      io.log(LOG + "出错 " + e);
    }
    synchronized (this) {
      if (!on || g != gen) return;
      h.removeCallbacks(poll);
      quit = !more;
      if (more) h.postDelayed(poll, pace());
    }
  }

  /** 在前台、开机后还没过那么久：还差多少毫秒；不用等是 0 或负数 */
  private long settling(Phone p) {
    return p.back ? 0 : bootedAt + SETTLE_MS - SystemClock.elapsedRealtime();
  }

  /** 下一眼隔多久 */
  private long pace() {
    if (!prefs.getBoolean(PREF, true)) return POLL_MS;
    long wait = last == null ? 0 : settling(last);
    // 还不能要，剩得少也不用看勤：只看有没有切到后台，到时候准时看一眼
    if (wait > 0 && SystemClock.elapsedRealtime() >= eager) return Math.min(POLL_MS, wait);
    return SystemClock.elapsedRealtime() < eager || last != null && (last.back || Gate.near(last)) ? FAST_MS : POLL_MS;
  }

  /** 看一眼手机。平常只读文件；隔一阵、刚切换过前后台、文件读不了，才问系统服务 */
  private Phone see(long now) {
    long a = last == null || now < eager || now - fullAt >= POLL_MS ? -1 : io.avail();
    if (a >= 0) return last = last.at(a);
    fullAt = now;
    return last = io.phone();
  }

  /** 看一次，该还就还。返回 false = 这次开机不用再看了 */
  private boolean look(int g) {
    if (io.flow()) {
      if (!looked) io.log(LogDigest.LOOK + "由「" + MemFlow.CACHE_TITLE + "」管，这里不动");
      return looked = true;
    }
    boolean may = prefs.getBoolean(PREF, true);
    if (may != lookedOn) looked = false;  // 中途开、关了：再记一行，不然摘要里是旧的
    lookedOn = may;
    if (!may) {
      if (!looked) io.log(LogDigest.LOOK + (prefs.getBoolean(PREF_OFF, false) ? "上次出错后自动关掉了，不归还" : "开关关着，不归还"));
      looked = true;
      return true;
    }
    long now = SystemClock.elapsedRealtime();
    Phone p = see(now);
    if (settling(p) > 0) return true;  // 不算看过：第一眼没记，系统说过内存低（pressed）也还记着
    long sys = p.sys;
    boolean knocked = pressed, relaxed = Gate.relaxed(p);
    if (knocked) p = new Phone(p.avail, p.total, p.threshold, true, p.back);
    long held = Gate.limited(p) ? io.held() : -1;
    int level = gate.want(p, held, now);
    long drop = gate.drop(p);
    if (!looked) {  // 只看日志就要分得清：是手机宽松、是系统报的数不对，还是有别的事挡着
      looked = true;
      long h = io.held();
      io.log(LogDigest.LOOK + "手机可用 " + p.avail + " MB / 共 " + p.total + " MB（系统服务说 " + (sys < 0 ? "?" : sys + " MB") + (p.low ? "，内存低" : "") + "），低于 "
          + Gate.tight(p) + " MB 就还；虚拟机占 " + (h < 0 ? "?" : h + " MB") + "；" + (level == Gate.NO ? "现在不用还" : "现在该还：" + Gate.why(level) + (!p.back && io.freeing() ? "，在前台由「" + MemFlow.TITLE + "」还空闲的" : "")));
    }
    if (level == Gate.NO) {
      if (relaxed) {
        pressed = false;  // 还紧张、只是没到时候：系统说过的先记着
        missed = null;
      }
      return true;
    }
    if (!p.back && io.freeing()) {  // 在前台只还空闲的，那边正做着；系统说过内存低也还记着，切到后台马上算
      if (relaxed) pressed = false;
      return true;
    }
    String busy = io.busy();
    if (busy != null) {  // 忙完了再看，那时还紧张才做
      if (!busy.equals(missed)) io.log(LogDigest.MISS + Gate.why(level) + "（可用 " + p.avail + " MB），先不还：" + busy);
      missed = busy;
      return true;
    }
    missed = null;
    pressed = false;
    String head = LOG + Gate.why(level) + "（可用 " + p.avail + " MB / 共 " + p.total + " MB"
        + (level == Gate.SUDDEN ? "，几秒里少了 " + drop + " MB" : level == Gate.LIMIT ? "，虚拟机占 " + held + " MB" : "") + (p.back ? "，App 在后台" : "") + "）";
    String ask = Gate.ask(level, p, held);
    if (now - bootedAt < SETTLE_MS) ask = ask.replace("cache=512", "cache=256");  // 刚开完机，丢掉的缓存多半马上又要读回来：少丢，空闲的照还
    lastAt = now;
    io.hush();
    GuestShell.Res r;
    try {
      r = io.run(script(ask));
    } catch (IOException e) {  // 控制台没反应、虚拟机停了
      gate.did(level, p.back, -1, SystemClock.elapsedRealtime());
      if (knocked) pressed = true;
      if (g == gen) io.log(head + "，没做成：" + e.getMessage());
      return true;
    }
    if (g != gen) return false;
    String out = r.outText();
    long gave = sum(out, "given");
    if (r.rc != 0) {
      String err = r.errText().replace('\n', ' ');
      // 上一次超时了、还在内核里没做完时会报 EBUSY：过一会儿再试。连着几次都不行才算了
      boolean end = r.rc == NO_KERNEL || ++fails >= MAX_FAILS;
      gate.did(level, p.back, -1, SystemClock.elapsedRealtime());
      io.log(head + "，没做成：" + (r.rc == NO_KERNEL ? "内核没有这个功能" : err.length() > 200 ? err.substring(0, 200) : err) + (end ? "。这次开机不再试" : ""));
      return !end;
    }
    fails = 0;
    boolean cut = out.contains(" end=time ");
    gate.did(level, p.back, cut && gave < Gate.USEFUL_MB ? -1 : gave, SystemClock.elapsedRealtime());
    io.log(String.format(Locale.ROOT, "%s，虚拟机清了 %d MB 文件缓存，还给手机 %d MB，用了 %d 毫秒" + (cut ? "（时间到了，没做完）" : "") + "；虚拟机现在占 %d MB，手机可用 %d MB",
        head, sum(out, "dropped"), gave, sum(out, "ms"), num(out.substring(Math.max(0, out.lastIndexOf("\nnow "))), "now", "backed"), io.phone().avail));
    return true;
  }

  /**
   * 设置里给虚拟机的内存是不是大过手机能给的；不用提醒是 null。avail 是手机现在可用的，&lt;= 0 = 不看它（有虚拟机开着，它就占着一大块）。
   * 自动选的只看手机一共多大：可用的一会儿一变，不为它唠叨。
   */
  static String warn(long mem, long total, long avail, boolean auto) {
    if (mem > total * 0.55) {
      long most = (long) (total * 0.45) / 512 * 512;
      return "手机多半放不下：手机共 " + VmStore.memText(total / 512 * 512) + (avail > 0 ? "，现在可用 " + VmStore.memText(avail / 512 * 512) : "")
          + "。来电话、开相机时，系统可能把虚拟手机连同整个 App 关掉。"
          + (most >= VmStore.MIN_MEM_MB ? "建议不超过 " + VmStore.memText(most)
              : "这台手机内存偏小，" + (mem > VmStore.MIN_MEM_MB ? "建议选最小的 " + VmStore.memText(VmStore.MIN_MEM_MB) + "，" : "") + "开着虚拟手机时少开别的 App");
    }
    if (mem > total * 0.45) return "超过手机内存的 45%：手机内存紧时系统可能把整个 App 杀掉";
    if (!auto && avail > 0 && mem > avail) return "比手机现在可用的内存（" + VmStore.memText(avail / 512 * 512) + "）大：先关掉一些别的 App" + (mem > VmStore.MIN_MEM_MB ? "，或者调小一点" : "");
    return null;
  }
}
