package com.xycs.vmbench;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.Display;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 开发者选项「滑动测试」（docs/refresh-rate.md §7）：用户在虚拟机里翻到一个长列表，点开始，App 自己照同一套动作上下滑 20 秒，
 * 渲染器逐帧记时刻，出一张表。每次动作一模一样，改一个设置前后各测一次就能比。结果留最近两次。
 * 「比一比」（{@link SlideCompare}）：同一次开机里把一个设置来回换，滑四段，做完、没做完都换回原来的值，不改默认的。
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

  /** 比一比：要比的那一项，null = 平常的滑动测试；第几段，0 = 还没开始 */
  private volatile SlideCompare.Item item;
  public volatile int part;
  /** 上一次比的，接着加轮数用；只在内存里 */
  private volatile SlideCompare vs;
  /** 值换过了，还没换回去 */
  private volatile boolean swapped;

  /** 没换回去的：真正的原值、哪一次开机的。留在那里的是我们换上去的，下次比不能当成原来的 */
  private static final class Owed {
    final int orig;
    final Object boot;

    Owed(int orig, Object boot) {
      this.orig = orig;
      this.boot = boot;
    }
  }

  private final java.util.Map<SlideCompare.Item, Owed> owed = new java.util.concurrent.ConcurrentHashMap<>();
  private final Object gate = new Object();

  /** 看、换一个值。测试里换成假的 */
  interface Knobs {
    int read(SlideCompare.Item i) throws IOException;

    /** 换掉，再读一次；返回读回来的 */
    int write(SlideCompare.Item i, int v) throws IOException;

    /** 现在的计数，一段前后各问一次，{@link SlideCompare#unused} 看这一段里真的用上了没有；不用看的是空串 */
    String counts(SlideCompare.Item i) throws IOException;
  }

  volatile Knobs knobs = new Knobs() {
    @Override
    public int read(SlideCompare.Item i) throws IOException {
      return i.path == null ? tune(i, -1) : number(i, e.guest.run(i.readScript(), 15_000));
    }

    @Override
    public int write(SlideCompare.Item i, int v) throws IOException {
      if (i.path == null) {
        tune(i, v);
        return tune(i, -1);
      }
      final GuestShell.Res r = e.guest.run(i.writeScript(v), 15_000);
      final int now = number(i, r);
      if (now != v && !r.errText().isEmpty()) throw new IOException("写不了：" + oneLine(r.errText()));
      return now;
    }

    @Override
    public String counts(SlideCompare.Item i) throws IOException {
      if (i == SlideCompare.PICK) return VmGfx.vmbufStats();
      return i == SlideCompare.PIN ? e.guest.run(SlideCompare.PIN_COUNTS, 15_000).outText() : "";
    }

    private int tune(SlideCompare.Item i, int v) throws IOException {
      int was = VmGfx.tune(i.key, v);
      if (was < 0) throw new IOException("渲染器不收");
      return was;
    }
  };

  private static String oneLine(String s) {
    return LogDigest.cut(s.replaceAll("\\s+", " "), 160);
  }

  /** 虚拟机里读出来的数。没有这个文件和不让读是两回事，后一种照抄它的话 */
  static int number(SlideCompare.Item i, GuestShell.Res r) throws IOException {
    String[] l = r.outText().split("\\s+");
    try {
      return Integer.parseInt(l[l.length - 1]);
    } catch (NumberFormatException x) {
      final String err = r.errText();
      throw new IOException(err.isEmpty() || err.contains("No such file") ? i.ask : "读不了：" + oneLine(err));
    }
  }

  SlideTest(VmEngine e) {
    this.e = e;
  }

  public int state() {
    return state;
  }

  boolean running() {
    return state == RUN;
  }

  /** 要比的那一项；null = 平常的滑动测试 */
  SlideCompare.Item comparing() {
    return item;
  }

  /** 这一项现在比不了的原因；null = 可以。内核里有没有要开始了才知道 */
  String cannot(SlideCompare.Item i) {
    if (i == SlideCompare.PICK && !VmGfx.direct) return "要先打开开发者选项「直接送手机的合成器」，再重开 App";
    if (i.path == null && VmGfx.tune(i.key, -1) < 0) return "现在用的渲染器不认这一项";
    if (i == SlideCompare.PIN && e.bootSlide.startsWith("安全模式")) return "这次是用安全模式开的，它只在快速模式里有用";
    if (i == SlideCompare.MARGIN && e.bootSlide.contains("跟着手机的屏幕刷新 关")) return "要先打开开发者选项「" + PhoneVsync.TITLE + "」，下次开机才有用";
    return null;
  }

  /** 能不能在上次的结果上再加一轮 */
  boolean canMore(SlideCompare.Item i) {
    SlideCompare v = vs;
    return v != null && v.item == i && v.boot != null && v.boot == e.thisBoot() && v.rounds < SlideCompare.ROUNDS;
  }

  /** 正在比（到换回去为止）：App 自己到点要做的事都等它 */
  boolean comparingNow() {
    final int s = state;
    return swapped || item != null && s != IDLE && s != READY;
  }

  /** 到桌面这么久以后才能比：那一阵漏帧一直在变少，旧、新、新、旧的次序抵不掉，会偏向说新的更顺 */
  static final long CALM_MS = 180_000;

  /** 「比一比」现在不能开始的原因；null = 可以。某一项自己的原因看 {@link #cannot(SlideCompare.Item)} */
  public String cannotCompare() {
    final String no = cannot();
    if (no != null) return no;
    final long left = CALM_MS - e.deskFor();
    return left <= 0 ? null : "刚到桌面，系统还在忙，越往后越顺，这时比不准。再等 " + (left + 999) / 1000 + " 秒";
  }

  /** 现在不能测的原因；null = 可以 */
  public String cannot() {
    if (!e.booted()) return "先开机，等安卓启动完成";
    if (e.shuttingDown) return "虚拟机正在关机";
    if (swapped && (state == IDLE || state == READY)) return "正在把上次比的设置换回去，几秒就好";
    if (e.trialOn(e.current)) return "正在自己试，试完才能进画面";
    if (!VmGfx.canSlides()) return "现在用的渲染器太旧，不会逐帧记录：把 App 从后台划掉再打开";
    if (e.smoothBusy) return "正在测流畅度，等它结束";
    if (e.perfBusy || e.sceneBusy || e.checkBusy || e.ksuBusy || e.importing) return "有别的操作在进行，等它结束";
    return null;
  }

  /** 要去画面里了：下面会有一条「开始」 */
  public void ready() {
    ready(null);
  }

  /** i = 比一比的那一项；null = 平常的滑动测试 */
  void ready(SlideCompare.Item i) {
    item = i;
    part = 0;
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
    synchronized (gate) {  // 正等着的马上醒：比一比要快点把值换回去
      gate.notifyAll();
    }
    e.changed();
  }

  /** 等一会儿；false = 这中间不测了 */
  private boolean nap(long ms, int me) throws InterruptedException {
    final long end = System.nanoTime() + ms * 1_000_000;
    synchronized (gate) {
      for (long left; run == me && (left = end - System.nanoTime()) > 0;) gate.wait(left / 1_000_000, (int) (left % 1_000_000));
    }
    return run == me;
  }

  /** 真的手指碰到了画面：和自动滑动混在一起，这次不算 */
  void touched() {
    if (state == RUN || part > 1 && state != IDLE) cancel("手指碰到了屏幕，这次不算。再测一次，滑的时候别碰");
  }

  void got(String line) {
    if (collecting) lines.add(line);
  }

  /** 从画面里点的「开始」 */
  public void start(Display d) {
    if (state != READY) return;
    final SlideCompare.Item i = item;
    String no = i == null ? cannot() : cannotCompare();
    if (no == null && e.rotation.landscape()) no = "横屏时测不了：先切回竖屏";
    if (no == null && VmRecorder.active()) no = "正在录屏，会拖慢画面：停了再测";
    if (no == null && !VmGfx.hasSurface()) no = "画面没显示着";
    if (no == null && i != null) no = cannot(i);
    if (no != null) {
      e.toast(no);
      return;
    }
    final int me = ++run;
    left = COUNT_SEC;
    state = COUNT;
    Thread t = new Thread(() -> {
      if (i == null) work(me, d);
      else compareRun(me, d, i);
    }, "slide-test");
    t.setDaemon(true);
    t.setPriority(Thread.MAX_PRIORITY);
    t.start();
    e.changed();
  }

  private void work(int me, Display d) {
    try {
      e.sf.now();  // 漏帧的数：倒数时记一次，做完再记一次，差就是这 20 秒的
      if (!count(me)) return;
      List<String> raw = swipes(me, d);
      if (raw != null) finish(raw);
    } catch (InterruptedException ignored) {
      cancel("被打断了");
    }
  }

  private boolean count(int me) throws InterruptedException {
    for (int i = COUNT_SEC; i > 0; i--) {
      left = i;
      e.changed();
      if (!nap(pace(1000), me)) return false;
    }
    return true;
  }

  /** 和 SystemClock.uptimeMillis() 是同一个钟；单测里那个不走 */
  private static long now() {
    return System.nanoTime() / 1_000_000;
  }

  /** 把那八下滑一遍，返回渲染器给的行；null = 没做完，原因已经写在 {@link #why} 里 */
  private List<String> swipes(int me, Display d) throws InterruptedException {
    boolean down = false;
    try {
      SlideWatch.drain(e);  // 以前滑的不算进来
      lines.clear();
      collecting = true;
      left = SECS;
      state = RUN;
      e.changed();
      final long t0 = now();
      for (Step s : plan()) {
        final long wait = t0 + pace(s.at) - now();
        if (!nap(wait, me)) return null;
        // 晚了的移动不补：真手指也不会把几个点叠在一起
        if (s.phase == 1 && wait < -STEP_MS) continue;
        if (s.phase == 0) {
          if (!VmGfx.hasSurface()) {
            cancel("画面切走了，这次不算");
            return null;
          }
          if (!e.booted()) {
            cancel("虚拟机关了");
            return null;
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
      if (!nap(pace(SlideWatch.SETTLE_MS + 200), me)) return null;
      SlideWatch.drain(e);
      return new ArrayList<>(lines);
    } finally {
      if (down) VmScreen.synthTouch(2, 0.5f, 0.5f);
      if (run == me) collecting = false;
    }
  }

  // ---- 比一比 ----

  private static final java.util.regex.Pattern STUCK = java.util.regex.Pattern.compile("present_stuck=(\\d+) present_stuck_ms=(\\d+)");

  /** 送显等了几次缓冲、一共几毫秒，从虚拟机连上起；拿不到是 null */
  static long[] stuck(String stats) {
    java.util.regex.Matcher m = STUCK.matcher(stats);
    return VmGfx.direct && m.find() ? new long[] {Long.parseLong(m.group(1)), Long.parseLong(m.group(2))} : null;
  }

  /** 这一项比不下去了：停下，也写进日志 */
  private void giveUp(String say) {
    cancel(say);
    e.logOnly(SlideCompare.PREFIX + say);
  }

  /** 旧、新、新、旧各一段。不管怎么结束都换回开始以前的值，换回去了才说做完 */
  private void compareRun(int me, Display d, SlideCompare.Item i) {
    final Object boot = e.thisBoot();
    final Owed was = owed.get(i), debt = was != null && (i.path == null || was.boot == boot) ? was : null;
    final SlideCompare more = canMore(i) ? vs : null;
    final List<SlideCompare.Swipe> got = new ArrayList<>();
    long[] wait = more == null ? new long[4] : more.stuck == null ? null : more.stuck.clone();
    int orig = -1;
    boolean done = false;
    try {
      try {
        orig = knobs.read(i);
      } catch (IOException x) {
        giveUp("这台换不了「" + i.title + "」：" + x.getMessage());
        return;
      }
      if (debt != null) orig = debt.orig;
      for (int k = 0; k < SlideCompare.ORDER.length; k++) {
        final boolean neu = SlideCompare.ORDER[k];
        final int v = i.value[neu ? 1 : 0];
        if (run != me) return;
        part = k + 1;
        left = COUNT_SEC;
        state = COUNT;
        e.changed();
        swapped = true;
        final int now;
        try {
          now = knobs.write(i, v);
        } catch (IOException x) {
          giveUp("这台换不了「" + i.title + "」：" + x.getMessage());
          return;
        }
        if (now != v) {
          giveUp("这台换不了「" + i.title + "」：写进去 " + v + "，读回来还是 " + now);
          return;
        }
        e.logOnly(SlideCompare.PREFIX + i.title + "，第 " + part + " 段，共 " + SlideCompare.ORDER.length + " 段，换成 " + i.key + "=" + v);
        if (!count(me)) return;
        final String c0 = counts(i);
        final long[] w0 = stuck(VmGfx.vmbufStats());
        final List<String> raw = swipes(me, d);
        if (raw == null) return;
        final long[] w1 = stuck(VmGfx.vmbufStats());
        final List<SlideCompare.Swipe> x = SlideCompare.segment(raw, neu);
        if (x == null) {
          cancel("画面没有跟着滑：先翻到一个能上下滑的长列表再测");
          return;
        }
        final String unused = SlideCompare.unused(i, v, c0, counts(i));
        if (unused != null) {  // 数写得进、读得回，也可能根本没起作用：那样比出来的「看不出差别」是假的
          if (run == me) giveUp("「" + i.title + "」这次比不了：" + unused);
          return;
        }
        got.addAll(x);
        if (w0 == null || w1 == null || w1[0] < w0[0]) wait = null;
        if (wait != null) for (int j = 0; j < 2; j++) wait[(neu ? 2 : 0) + j] += w1[j] - w0[j];
      }
      done = true;
    } catch (InterruptedException x) {
      cancel("被打断了");
    } catch (RuntimeException x) {
      cancel("出错了：" + x);
    } finally {
      final boolean had = swapped;
      final String bad = had ? back(i, orig, boot) : "";
      if (!bad.isEmpty()) owed.put(i, new Owed(orig, boot));
      else if (had) owed.remove(i);
      if (!bad.isEmpty()) e.note(SlideCompare.PREFIX + bad);
      if (done && run == me) {
        final SlideCompare r = more != null ? more : new SlideCompare(i, boot);
        r.all.addAll(got);
        r.rounds++;
        r.stuck = wait;
        r.orig = orig;
        r.left = bad;
        vs = r;
        e.store.prefs().edit().putString(SAVED_VS, System.currentTimeMillis() + "\n" + r.text("App " + e.version() + "。" + settings())).apply();
        e.note(r.line());
        seq++;
        why = null;
        state = IDLE;
      } else if (!bad.isEmpty()) {
        why = (why == null ? "" : why + "。") + bad;
      } else if (had && debt != null) {
        why = (why == null ? "" : why + "。") + "上次没换回去的，这次换回 " + orig + " 了";
      }
      swapped = false;
      e.changed();
    }
  }

  /** 换回开始以前的值；空的 = 换好了，或者虚拟机已经关了、不用换。渲染器的改的是这个进程，虚拟机关了也要换 */
  private String back(SlideCompare.Item i, int orig, Object boot) {
    String how = "";
    for (int n = 0; n < 2; n++) {
      if (i.path != null && (!e.booted() || e.thisBoot() != boot)) return "";
      try {
        final int now = knobs.write(i, orig);
        if (now == orig) return "";
        how = "现在是 " + now;
      } catch (IOException | RuntimeException x) {
        how = "" + x.getMessage();
      }
    }
    if (i.path != null && (!e.booted() || e.thisBoot() != boot || e.shuttingDown)) return "";
    return "「" + i.title + "」没有换回原来的 " + orig + "（" + how + "），" + (i.path == null ? "重开 App" : "虚拟机关机再开") + "就好";
  }

  private String counts(SlideCompare.Item i) {
    try {
      return knobs.counts(i);
    } catch (IOException x) {
      return "";
    }
  }

  private static final String SAVED_VS = "slideVs";

  /** 上一次比出来的 */
  SlideCompare.Shown compared() {
    return SlideCompare.Shown.load(e.store.prefs().getString(SAVED_VS, null));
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
    return VmGfx.ONE_GO_TITLE + " " + on(VmGfx.oneGo) + "、直接送手机的合成器 " + on(VmGfx.direct) + (VmGfx.direct ? "（不等显卡 " + on(VmGfx.postAsync) + "）" : "")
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
