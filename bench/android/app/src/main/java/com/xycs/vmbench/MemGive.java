package com.xycs.vmbench;

import android.app.ActivityManager;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机内存紧张时，让虚拟机把用不着的内存还给手机（内核补丁 0128，{@code /proc/um_give_back}）。
 *
 * <p>安卓用过一次的内存就一直占着手机的，空闲了也不还。手机内存不够时先把它压进 zram，再不够就杀掉整个 App。
 * 这里每 {@link #POLL_MS} 看一眼手机还剩多少（只问系统一句，不进虚拟机），紧张了才请虚拟机丢掉一点没人用的文件缓存、把空闲页还回来。
 * 什么时候要、要多少由 {@link Gate} 定；开机、测试、后台活、关机时都不做（{@link Io#busy}）。
 */
final class MemGive {
  interface Io {
    /** 现在不能打扰虚拟机的原因；null = 可以 */
    String busy();

    /** 手机现在的内存 */
    Phone phone();

    GuestShell.Res run(String script) throws IOException;

    /** 写一行进日志 */
    void log(String msg);
  }

  /** 设置名：开关（默认开）；自己关掉的（{@link #stopped}） */
  static final String PREF = "memGive", PREF_OFF = "memGiveOff";
  static final String TITLE = "手机内存紧张时归还内存";
  /** 日志里这种行的开头 */
  static final String LOG = LogDigest.GIVE;

  static final long POLL_MS = 20_000;
  /** 开完机先不管：自动诊断、第二份诊断摘要做完再说 */
  static final long SETTLE_MS = 150_000;
  /** 归还以后这么快虚拟机就出错停了：不排除是它弄坏的 */
  static final long SUSPECT_MS = 60_000;

  /** 手机的内存，MB */
  static final class Phone {
    final long avail, total, threshold;
    /** 系统自己说内存低了；App 在后台 */
    final boolean low, back;

    Phone(long avail, long total, long threshold, boolean low, boolean back) {
      this.avail = avail;
      this.total = total;
      this.threshold = threshold;
      this.low = low;
      this.back = back;
    }

    static Phone now(Context c) {
      ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
      ((ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(m);
      ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
      ActivityManager.getMyMemoryState(me);
      return new Phone(m.availMem >> 20, m.totalMem >> 20, m.threshold >> 20, m.lowMemory,
          me.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND);
    }
  }

  /**
   * 要不要、多久一次。只算数，不碰系统。每一级各记各的等待：手机一直有点紧张、隔很久才要一次时，忽然很紧张了还是马上要。
   */
  static final class Gate {
    /** 从轻到重 */
    static final int NO = 0, TIGHT = 1, BACK = 2, URGENT = 3;
    /** 不管哪一级，离上一次至少这么久 */
    static final long STEP_MS = 60_000;
    /** 等待最多翻几倍（16 倍） */
    static final int MAX_STREAK = 4;
    /** 还回来的不到这么多就是没什么可还的，久一点再问 */
    static final long USEFUL_MB = 64;
    /** 宽松了这么久才算这一阵过去了，重新从最短的等待数起。归还本身会让数字好看一会儿，那不算 */
    static final long CALM_MS = 10 * 60_000;

    /** 每一级最早什么时候能再要、等待翻了几倍 */
    private final long[] next = new long[4];
    private final int[] streak = new int[4];
    /** 不管哪一级，这之前都不要 */
    private long gap;
    /** 从什么时候起一直宽松；-1 = 现在不宽松 */
    private long calm = -1;
    /** 这次在后台已经要过了 */
    private boolean backDone;

    static long tight(Phone p) {
      return Math.max(p.total / 8, p.threshold * 3 / 2);
    }

    static long urgent(Phone p) {
      return Math.max(p.total / 16, p.threshold * 5 / 4);
    }

    /** 高过这条才算缓过来了，和 {@link #tight} 隔开：在线上来回跳不算 */
    static boolean relaxed(Phone p) {
      return !p.low && p.avail >= tight(p) * 3 / 2;
    }

    int want(Phone p, long now) {
      if (!p.back) backDone = false;
      if (!relaxed(p)) calm = -1;
      else if (calm < 0) calm = now;
      else if (now - calm >= CALM_MS) {
        Arrays.fill(next, 0);
        Arrays.fill(streak, 0);
      }
      if (now < gap) return NO;
      if ((p.low || p.avail < urgent(p)) && now >= next[URGENT]) return URGENT;
      // 刚到后台，剩得也不多：来电话、开相机时最容易在这时被杀。看不见画面，慢一点没关系
      if (p.back && !backDone && p.avail < p.total / 5 && now >= next[BACK]) return BACK;
      return p.avail < tight(p) && now >= next[TIGHT] ? TIGHT : NO;
    }

    /**
     * 要过一次了：gave 是还回来多少 MB；-1 = 没问成，或者时间到了没做完，还有没有不知道。一直紧张的话越隔越久，免得虚拟机刚丢掉又读回来。
     */
    void did(int level, boolean back, long gave, long now) {
      if (back) backDone = true;
      // 没什么可还的：很紧张时也隔 4 分钟再问，虚拟机里可能又空出来一些；别的时候隔最久
      if (gave >= 0 && gave < USEFUL_MB) streak[level] = Math.max(streak[level], level == URGENT ? 2 : MAX_STREAK);
      gap = now + STEP_MS;
      next[level] = now + (STEP_MS << Math.min(streak[level], MAX_STREAK)) * (level == TIGHT ? 2 : 1);
      streak[level]++;
      next[TIGHT] = Math.max(next[TIGHT], next[level]);  // 重的刚要过，轻的不用紧跟着再来一次
      calm = -1;
    }

    /** 一次最多丢多少缓存、还多少、给虚拟机留多少现成的空闲内存（MB）。先还空闲的，不够才丢缓存。内核另有上限：缓存最多丢一半，一共大约 6 秒 */
    static String ask(int level) {
      return level == TIGHT ? "cache=256 free=1024 keep=256" : "cache=512 free=4096 keep=128";
    }

    static String why(int level) {
      return level == URGENT ? "手机内存很紧张" : level == BACK ? "切到后台，手机剩的内存不多" : "手机内存紧张";
    }
  }

  /** 内核没有这个文件 */
  static final int NO_KERNEL = 97;

  static String script(int level) {
    return "f=/proc/um_give_back; [ -e $f ] || exit " + NO_KERNEL + "\necho '" + Gate.ask(level) + "' >$f; r=$?\ncat $f\nexit $r";
  }

  /** 内核的回答里「名字=数」的数；没有是 -1 */
  static long num(String out, String line, String key) {
    Matcher m = Pattern.compile("(?m)^" + line + " .*?\\b" + key + "=(\\d+)").matcher(out);
    return m.find() ? Long.parseLong(m.group(1)) : -1;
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
      // 20 = 界面看不见了，40 = 排进可以清理的后台，都不等于内存不够；别的（安卓 13 及以前）才是
      if (level != TRIM_MEMORY_UI_HIDDEN && level != TRIM_MEMORY_BACKGROUND) pressed = true;
      soon();
    }

    @Override
    public void onLowMemory() {
      pressed = true;
      soon();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {}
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
    bootedAt = SystemClock.elapsedRealtime();
    ctx.registerComponentCallbacks(trim);
    h.postDelayed(poll, SETTLE_MS);
  }

  /**
   * 虚拟机停了（任何线程）。crashed = 它自己出错停的（不是手机杀的，也不是关机）：刚还过内存的话先关掉这个功能，用户可以再打开。
   */
  synchronized void stopped(boolean crashed) {
    long at = lastAt;
    end();
    if (!crashed || at == 0 || SystemClock.elapsedRealtime() - at > SUSPECT_MS) return;
    prefs.edit().putBoolean(PREF, false).putBoolean(PREF_OFF, true).apply();
    io.log(LOG + "归还内存后不到一分钟虚拟机就出错停了，不知道和它有没有关系，先把「" + TITLE + "」关掉（开发者选项里可以再打开）");
  }

  private void end() {
    gen++;
    if (!on) return;
    on = false;
    lastAt = 0;
    h.removeCallbacks(poll);
    ctx.unregisterComponentCallbacks(trim);
  }

  /** 系统来打招呼：等几秒，前后台切换落定了再看 */
  private synchronized void soon() {
    if (!on || quit) return;
    long first = bootedAt + SETTLE_MS - SystemClock.elapsedRealtime();
    h.removeCallbacks(poll);
    h.postDelayed(poll, Math.max(3000, first));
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
      if (more) h.postDelayed(poll, POLL_MS);
    }
  }

  /** 看一次，该还就还。返回 false = 这次开机不用再看了 */
  private boolean look(int g) {
    if (!prefs.getBoolean(PREF, true)) return true;
    Phone p = io.phone();
    boolean knocked = pressed, relaxed = Gate.relaxed(p);
    if (knocked) p = new Phone(p.avail, p.total, p.threshold, true, p.back);
    long now = SystemClock.elapsedRealtime();
    int level = gate.want(p, now);
    if (level == Gate.NO) {
      if (relaxed) pressed = false;  // 还紧张、只是没到时候：系统说过的先记着
      return true;
    }
    if (io.busy() != null) return true;  // 忙完了再看，那时还紧张才做
    pressed = false;
    String head = LOG + Gate.why(level) + "（可用 " + p.avail + " MB / 共 " + p.total + " MB" + (p.back ? "，App 在后台" : "") + "）";
    lastAt = now;
    GuestShell.Res r;
    try {
      r = io.run(script(level));
    } catch (IOException e) {  // 控制台没反应、虚拟机停了
      gate.did(level, p.back, -1, SystemClock.elapsedRealtime());
      if (knocked) pressed = true;
      if (g == gen) io.log(head + "，没做成：" + e.getMessage());
      return true;
    }
    if (g != gen) return false;
    String out = r.outText();
    long gave = num(out, "last", "given");
    if (r.rc != 0) {
      String err = r.errText().replace('\n', ' ');
      io.log(head + "，没做成：" + (r.rc == NO_KERNEL ? "内核没有这个功能" : err.length() > 200 ? err.substring(0, 200) : err) + "。这次开机不再试");
      return false;
    }
    boolean cut = out.contains(" end=time ");
    gate.did(level, p.back, cut && gave < Gate.USEFUL_MB ? -1 : gave, SystemClock.elapsedRealtime());
    io.log(String.format(Locale.ROOT, "%s，虚拟机清了 %d MB 文件缓存，还给手机 %d MB，用了 %d 毫秒" + (cut ? "（时间到了，没做完）" : "") + "；虚拟机现在占 %d MB，手机可用 %d MB",
        head, num(out, "last", "dropped"), gave, num(out, "last", "ms"), num(out, "now", "backed"), io.phone().avail));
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
