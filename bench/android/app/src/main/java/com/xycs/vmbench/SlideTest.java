package com.xycs.vmbench;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.Display;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 开发者选项「滑动测试」（docs/refresh-rate.md §7）：用户在虚拟机里翻到一个长列表，点开始，App 自己照同一套动作上下滑 20 秒，
 * 渲染器逐帧记时刻，出一张表。每次动作一模一样，改一个设置前后各测一次就能比。结果留最近两次。
 */
public final class SlideTest {
  public static final String TITLE = "滑动测试";
  public static final int IDLE = 0, READY = 1, COUNT = 2, RUN = 3, END = 4;
  static final int EACH_MS = 2500, STEP_MS = 8, COUNT_SEC = 3;
  public static final int SECS = 20;

  /** 一步：从开始算第几毫秒、按下 0 / 移动 1 / 抬起 2、竖着在哪（0 上 1 下） */
  static final class Step {
    final int at, phase;
    final float y;

    Step(int at, int phase, float y) {
      this.at = at;
      this.phase = phase;
      this.y = y;
    }
  }

  /**
   * 八下，每下 2.5 秒：快甩（250 毫秒走半屏，松手后靠惯性）和慢拖（1 秒，停稳了再松手），上去多少就下来多少，
   * 所以做完还在原来的地方。慢拖停稳后画面是静的，下一下才量得出「手指动到画面动」。
   */
  static List<Step> plan() {
    List<Step> l = new ArrayList<>();
    boolean[] up = {true, false, true, false, true, true, false, false}, fast = {true, true, false, false, true, true, true, true};
    for (int i = 0; i < up.length; i++) {
      final int t = i * EACH_MS, move = fast[i] ? 250 : 1000, hold = fast[i] ? 0 : 200;
      final float a = up[i] ? 0.75f : 0.3f, b = up[i] ? 0.3f : 0.75f;
      l.add(new Step(t, 0, a));
      for (int m = STEP_MS; m <= move + hold; m += STEP_MS) l.add(new Step(t + m, 1, a + (b - a) * Math.min(1f, m / (float) move)));
      l.add(new Step(t + move + hold + STEP_MS, 2, b));
    }
    return l;
  }

  /** 一次测完的 */
  public static final class Result {
    public final long time;
    /** 哪一版 App、当时的设置 */
    public final String app, set;
    final List<String> raw;
    final SlideLog log = new SlideLog();

    Result(long time, String app, String set, List<String> raw) {
      this.time = time;
      this.app = app;
      this.set = set;
      this.raw = raw;
      for (String l : raw) log.add(l);
    }

    public String verdict() {
      return log.verdict();
    }

    public String[][] table() {
      return log.table();
    }

    String save() {
      return time + "\t" + app + "\t" + set + "\n" + String.join("\n", raw);
    }

    static Result load(String s) {
      if (s == null) return null;
      try {
        String[] l = s.split("\n");
        String[] h = l[0].split("\t");
        Result r = new Result(Long.parseLong(h[0]), h[1], h[2], java.util.Arrays.asList(l).subList(1, l.length));
        return r.log.isEmpty() ? null : r;
      } catch (RuntimeException e) {
        return null;
      }
    }
  }

  /** 这次和上次比，一句话 */
  static String compare(Result now, Result old) {
    if (now == null || old == null) return "";
    double a = old.log.lost(), b = now.log.lost();
    // 差不到两成、或者不到 1 个百分点：同样的动作再来一次也会差这么多
    String s = Math.abs(a - b) < Math.max(1, Math.max(a, b) * 0.2) ? "和上次差不多" : b < a ? "比上次顺" : "比上次卡";
    s += "：少了的画面 " + SlideLog.one(a) + "% → " + SlideLog.one(b) + "%，P99 " + SlideLog.one(old.log.p99()) + " → " + SlideLog.one(now.log.p99()) + " 毫秒";
    if (old.log.latency() >= 0 && now.log.latency() >= 0) s += "，手指动到画面动 " + SlideLog.one(old.log.latency()) + " → " + SlideLog.one(now.log.latency()) + " 毫秒";
    return s + "。" + (old.set.equals(now.set) ? "记下的设置都一样。" : "两次的设置不一样，写在各自的结论下面。");
  }

  private final VmEngine e;
  private volatile int state;
  /** 倒数、还剩几秒 */
  public volatile int left;
  /** 没做完：为什么 */
  public volatile String why;
  private volatile int run;
  private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
  private volatile boolean collecting;
  /** 每做完一次加一 */
  public volatile int seq;

  SlideTest(VmEngine e) {
    this.e = e;
  }

  public int state() {
    return state;
  }

  boolean running() {
    return state == RUN;
  }

  /** 现在不能测的原因；null = 可以 */
  public String cannot() {
    if (!e.booted()) return "先开机，等安卓启动完成";
    if (e.shuttingDown) return "虚拟机正在关机";
    if (e.trialOn(e.current)) return "正在自己试，试完才能进画面";
    if (!VmGfx.canSlides()) return "现在用的渲染器太旧，不会逐帧记录：把 App 从后台划掉再打开";
    if (e.smoothBusy) return "正在测流畅度，等它结束";
    if (e.perfBusy || e.sceneBusy || e.checkBusy || e.ksuBusy || e.importing) return "有别的操作在进行，等它结束";
    return null;
  }

  /** 要去画面里了：下面会有一条「开始」 */
  public void ready() {
    why = null;
    state = READY;
    e.changed();
  }

  /** 不测了；正在滑就马上松手 */
  public void cancel(String because) {
    if (state == IDLE) return;
    run++;
    collecting = false;
    why = because;
    state = IDLE;
    e.changed();
  }

  /** 真的手指碰到了画面：和自动滑动混在一起，这次不算 */
  void touched() {
    if (state == RUN) cancel("手指碰到了屏幕，这次不算。再测一次，滑的时候别碰");
  }

  void got(String line) {
    if (collecting) lines.add(line);
  }

  /** 从画面里点的「开始」 */
  public void start(Display d) {
    if (state != READY) return;
    String no = cannot();
    if (no == null && e.rotation.landscape()) no = "横屏时测不了：先切回竖屏";
    if (no == null && VmRecorder.active()) no = "正在录屏，会拖慢画面：停了再测";
    if (no == null && !VmGfx.hasSurface()) no = "画面没显示着";
    if (no != null) {
      e.toast(no);
      return;
    }
    final int me = ++run;
    left = COUNT_SEC;
    state = COUNT;
    Thread t = new Thread(() -> work(me, d), "slide-test");
    t.setDaemon(true);
    t.setPriority(Thread.MAX_PRIORITY);
    t.start();
    e.changed();
  }

  private void work(int me, Display d) {
    boolean down = false;
    try {
      e.sf.now();  // 漏帧的数：倒数时记一次，做完再记一次，差就是这 20 秒的
      for (int i = COUNT_SEC; i > 0; i--) {
        left = i;
        e.changed();
        Thread.sleep(pace(1000));
        if (run != me) return;
      }
      SlideWatch.drain(e);  // 以前滑的不算进来
      lines.clear();
      collecting = true;
      left = SECS;
      state = RUN;
      e.changed();
      final long t0 = SystemClock.uptimeMillis();
      for (Step s : plan()) {
        final long wait = t0 + pace(s.at) - SystemClock.uptimeMillis();
        if (wait > 0) Thread.sleep(wait);
        if (run != me) return;
        // 晚了的移动不补：真手指也不会把几个点叠在一起
        if (s.phase == 1 && wait < -STEP_MS) continue;
        if (s.phase == 0) {
          if (!VmGfx.hasSurface()) {
            cancel("画面切走了，这次不算");
            return;
          }
          left = SECS - s.at / 1000;
          SlideWatch.down(e, d, true);
        }
        down = s.phase != 2;
        VmScreen.synthTouch(s.phase, 0.5f, s.y);
        if (s.phase == 2) SlideWatch.up(e, d);
      }
      state = END;
      e.changed();
      Thread.sleep(pace(SlideWatch.SETTLE_MS + 200));
      if (run != me) return;
      SlideWatch.drain(e);
      finish(new ArrayList<>(lines));
    } catch (InterruptedException ignored) {
      cancel("被打断了");
    } finally {
      if (down) VmScreen.synthTouch(2, 0.5f, 0.5f);
      if (run == me) collecting = false;
    }
  }

  /** 单测里不真的等 */
  static volatile int testPace = 1;

  private static long pace(long ms) {
    return ms / testPace;
  }

  private void finish(List<String> raw) {
    if (raw.isEmpty()) {
      cancel("画面没有跟着滑：先翻到一个能上下滑的长列表再测");
      return;
    }
    Result r = new Result(System.currentTimeMillis(), e.version(), settings(), raw);
    SharedPreferences p = e.store.prefs();
    SharedPreferences.Editor w = p.edit();
    if (p.getString("slideTest", null) != null) w.putString("slideTestOld", p.getString("slideTest", null));
    w.putString("slideTest", r.save()).apply();
    e.note("滑动测试：" + r.verdict());
    e.sf.now();
    seq++;
    why = null;
    state = IDLE;
    e.changed();
  }

  public Result last() {
    return Result.load(e.store.prefs().getString("slideTest", null));
  }

  public Result before() {
    return Result.load(e.store.prefs().getString("slideTestOld", null));
  }

  /** 会影响滑动的设置，写正在用的：重开 App、下次开机才生效的那些，设置里现在选的不一定是它 */
  String settings() {
    SharedPreferences p = e.store.prefs();
    return "合成和送显一次做完 " + on(VmGfx.oneGo) + "、直接送手机的合成器 " + on(VmGfx.direct) + (VmGfx.direct ? "（不等显卡 " + on(VmGfx.postAsync) + "）" : "")
        + "、触摸不攒批 " + on(p.getBoolean(VmScreen.TOUCH_NOW_PREF, true)) + "、触摸带上真实的时间 " + on(p.getBoolean(VmScreen.TOUCH_AGE_PREF, true))
        + "、虚拟机 " + e.guestVsyncHz() + " Hz；" + e.bootSlide + e.direct.slideNote();
  }

  /**
   * 这次开机带的那几样（{@link VmEngine#bootSlide}）。cmd = 最终的命令行；maker = 是厂商系统，不是的话后面两样不写，写通用加速。
   * extra = 用户写的附加内核参数：里面可能有序列号，只写一个校验数，看得出两次是不是同一份。
   */
  static String bootSet(List<String> cmd, boolean maker, int boost, boolean pin, boolean lean, String extra) {
    String vsync = RunMode.knobValue(cmd, PhoneVsync.ARG.substring(0, PhoneVsync.ARG.length() - 1)), accel = RunMode.accelNote(cmd), x = extra.trim();
    return RunMode.label(cmd, Collections.emptyList()) + "、跟着手机的屏幕刷新 " + on("1".equals(vsync))
        + "、新加速 " + MakerBoost.NAME[boost] + (maker ? "、厂商系统锁定刷新率 " + on(pin) + "、厂商系统减负 " + on(lean) : "、通用加速 " + on(RunMode.hasKey(cmd, RunMode.argKey(CommonTune.WATERMARK))))
        + "、同址加速 " + (accel == null ? "都没开" : accel) + "、附加内核参数 " + (x.isEmpty() ? "没填" : "填了（校验 " + Integer.toHexString(x.hashCode()) + "）");
  }

  private static String on(boolean b) {
    return b ? "开" : "关";
  }

  static String copyText(Result now, Result old, String device) {
    if (now == null) return "";
    StringBuilder b = new StringBuilder("==" + TITLE + "==\n").append(device).append("，App ").append(now.app).append('\n');
    if (old != null) b.append(compare(now, old)).append('\n');
    one(b, "这次", now);
    if (old != null) one(b, "上次（App " + old.app + "）", old);
    return b.toString();
  }

  private static void one(StringBuilder b, String name, Result r) {
    b.append(name).append(" ").append(new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(r.time))).append("：").append(r.verdict()).append('\n');
    b.append("设置：").append(r.set).append('\n');
    for (String[] row : r.table()) b.append(row[0]).append("：").append(row[1]).append('\n');
    List<String> l = r.log.lines();
    for (int i = 0; i < l.size(); i++) if (i > 0) b.append(l.get(i)).append('\n');  // 第一行就是上面那一句
  }
}
