package com.xycs.vmbench;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 虚拟机要振，手机就振：虚拟机里的振动服务（android/vinit/vmvib.c）经渲染器的 qemud 通道把每一下说到这里。
 *
 * <p>只在这台的画面正开着、App 在眼前时振；画面关掉、切走、关机、断开马上停。虚拟机里谁都能连这条通道，
 * 所以振多久、多密在这里限住，和谁说的无关。全部在 {@link Motor#post} 的那个线程里做，单测见 VibHubTest。
 */
final class VibHub {
  /** 开机参数：手机的马达会什么。虚拟机照它报给系统，没有这一项就还是底座自带的样品（不会振） */
  static final String ARG = "vm.vib";
  static final int PRIMS = 9;
  /** 到这么短的算触感（按键、点按），听手机「触感反馈」的开关；再长的算提醒 */
  static final int TOUCH_MS = 100;
  /** 单次最长；接连不断地振，攒着的时间用完就停，慢慢再攒 */
  static final int ONE_MS = 5000, SAVED_MS = 30_000, SAVE_PER_SEC = 250;
  static final int STARTS_PER_SEC = 40;
  /** 振着的时候改强弱，最快这么久一次：每改一次都要重新叫手机振 */
  static final int AMP_MS = 20;
  private static final int WAITING_MAX = 64, CONNS_MAX = 8;

  static final String OFF = "开关关着", AWAY = "画面没开着", QUIET = "手机静音", FAST = "太密", LONG = "振太久了", REFUSED = "手机没答应";

  /** 手机的马达（单测里是假的） */
  interface Motor {
    /** 马达会什么；null = 没有马达 */
    Can can();

    /** touch：短的，当触感；不然当提醒 */
    void once(int ms, int amp, boolean touch);

    void effect(int fx);

    /** 触感一个接一个。delay[i] 是第 i 个之前等多少毫秒 */
    void mix(int[] delay, int[] prim, float[] scale);

    void cancel();

    /** 手机调成了静音（不是振动） */
    boolean silent();

    /** 这台的画面正开着，人看得见 */
    boolean shown();

    void post(Runnable r, long delayMs);

    void cancel(Runnable r);

    /** 毫秒 */
    long now();

    long nano();

    long wall();
  }

  /** 马达会什么。effects 第几位就是 VibrationEffect.EFFECT_ 的哪个；prims[i] 是第 i 种触感多少毫秒，0 = 不会 */
  static final class Can {
    final boolean amp;
    final int effects;
    final int[] prims;

    Can(boolean amp, int effects, int[] prims) {
      this.amp = amp;
      this.effects = effects;
      this.prims = java.util.Arrays.copyOf(prims, PRIMS);
    }

    /** vmvib.c 的 parse() 认的样子 */
    String arg() {
      StringBuilder s = new StringBuilder(ARG).append('=').append(amp ? 1 : 0).append(',').append(Integer.toHexString(effects));
      char sep = ',';
      for (int i = 1; i < PRIMS; i++) if (prims[i] > 0) {
        s.append(sep).append(i).append(':').append(Math.min(1000, prims[i]));
        sep = '.';
      }
      return s.toString();
    }
  }

  private final Motor motor;
  private final Can can;
  private volatile boolean on = true;
  private final Set<Integer> conns = Collections.newSetFromMap(new ConcurrentHashMap<>());
  private final AtomicInteger waiting = new AtomicInteger();
  private final AtomicBoolean flooded = new AtomicBoolean();

  // 下面的只在 post 的线程里用
  private int by;            // 正在振的是哪条连接叫的
  private long began, until; // until = 0：没在振
  private boolean plain, touch;  // plain：是普通的一下，能改强弱
  private int amp;
  private long ampAt;
  private double saved = SAVED_MS, starts = STARTS_PER_SEC;
  private long savedAt, startsAt;
  private long tryUntil;
  private final Runnable stopLater = this::stop, ampLater = this::louder, cutLater = this::cut;

  // 给界面、摘要看的
  private volatile int heard, sent;
  private volatile String last = "", lastDrop = "";
  private volatile long lastAt, tookSum, tookMax;
  private final Map<String, Integer> drops = Collections.synchronizedMap(new TreeMap<>());
  /** 这次开机把马达会什么告诉虚拟机了没有 */
  private volatile boolean given;

  VibHub(Motor motor) {
    this.motor = motor;
    can = motor.can();
  }

  /** 开机要带的参数；null = 手机没有马达 */
  String arg() {
    return can == null ? null : can.arg();
  }

  /** 要开机了。with = 那个参数带上了 */
  void start(VmConfig c, boolean with) {
    on = c.vibrate;
    given = with;
    conns.clear();
    motor.post(() -> {
      stop();
      heard = sent = 0;
      last = lastDrop = "";
      lastAt = tookSum = tookMax = 0;
      drops.clear();
    }, 0);
  }

  void gone() {
    given = false;
    conns.clear();
    motor.post(this::stop, 0);
  }

  void allow(boolean v) {
    on = v;
    look();
  }

  /** 画面接上、断开，App 切走、回来：看不见了就停。可能拿着渲染器的锁，只排队 */
  void look() {
    if (conns.isEmpty()) return;
    motor.post(() -> {
      if (until > 0 && !allowed()) stop();
    }, 0);
  }

  boolean linked() {
    return !conns.isEmpty();
  }

  int heard() {
    return heard;
  }

  int sent() {
    return sent;
  }

  String lastDrop() {
    return lastDrop;
  }

  /** 渲染器的线程里调，拿着锁：只能排个队就走。不是振动的连接返回 false */
  boolean on(int id, int what, String text) {
    if (what == DevHub.OPEN) {
      if (!"vmvib".equals(text)) return false;
      if (conns.size() < CONNS_MAX) conns.add(id);
      return true;
    }
    if (what == DevHub.CLOSE) {
      if (!conns.remove(id)) return "vmvib".equals(text);
      motor.post(() -> {
        if (by == id) stop();
      }, 0);
      return true;
    }
    if (!conns.contains(id)) return false;
    if (waiting.get() >= WAITING_MAX) {  // 说得比做得快：攒着的不算了，停下来
      if (flooded.compareAndSet(false, true)) motor.post(() -> {
        flooded.set(false);
        drop(FAST);
        stop();
      }, 0);
      return true;
    }
    waiting.incrementAndGet();
    long at = motor.nano();
    motor.post(() -> {
      waiting.decrementAndGet();
      if (conns.contains(id)) heard(id, text, at);
    }, 0);
    return true;
  }

  private void heard(int id, String text, long at) {
    String[] p = text.split(":", 3);
    try {
      switch (p[0]) {
        case "on": {
          int ms = number(p[1], 1, Integer.MAX_VALUE), a = number(p[2], 1, 255);
          boolean t = ms <= TOUCH_MS;
          begin(id, ms, t, a, "振 " + ms + " 毫秒", at, n -> motor.once(n, a, t));
          break;
        }
        case "fx": {
          int fx = number(p[1], 0, 31), ms = number(p[2], 1, 1000);
          if (can == null || (can.effects >> fx & 1) == 0) return;
          begin(id, ms, true, 0, "效果 " + fx, at, n -> motor.effect(fx));
          break;
        }
        case "mix":
          mix(id, text.substring(4), at);
          break;
        case "off":
          off(number(p[1], 0, Integer.MAX_VALUE));
          break;
        case "amp":
          int a = number(p[1], 1, 255);
          if (until == 0 || !plain || can == null || !can.amp || a == amp) return;
          amp = a;
          motor.cancel(ampLater);
          motor.post(ampLater, Math.max(0, ampAt + AMP_MS - motor.now()));
          break;
        default:
      }
    } catch (RuntimeException e) {  // 说错了的不理
    }
  }

  private static int number(String s, int min, int max) {
    int n = Integer.parseInt(s);
    if (n < min || n > max) throw new NumberFormatException(s);
    return n;
  }

  private void mix(int id, String text, long at) {
    String[] items = text.split(";");
    int[] delay = new int[items.length], prim = new int[items.length];
    float[] scale = new float[items.length];
    int n = 0, wait = 0, total = 0;
    for (String s : items) {
      String[] f = s.split(",");
      int d = number(f[0], 0, 1000), p = number(f[1], 0, PRIMS - 1);
      total += d;
      wait += d;
      if (p == 0) continue;  // 只等一会儿，算进下一个
      if (can == null || can.prims[p] == 0) return;
      delay[n] = wait;
      prim[n] = p;
      scale[n++] = number(f[2], 0, 100) / 100f;
      wait = 0;
      total += can.prims[p];
    }
    if (n == 0) return;
    int len = n;
    begin(id, total, true, 0, n + " 下触感", at,
        x -> motor.mix(java.util.Arrays.copyOf(delay, len), java.util.Arrays.copyOf(prim, len), java.util.Arrays.copyOf(scale, len)));
  }

  interface Said {
    void on(String why);
  }

  private interface Go {
    void go(int ms);
  }

  private boolean allowed() {
    return on && (motor.shown() || motor.now() < tryUntil);
  }

  private void begin(int id, int ms, boolean t, int a, String what, long at, Go go) {
    heard++;
    long now = motor.now();
    refill(now);
    double left = until > 0 ? saved + Math.max(0, until - now) : saved;  // 正在振的那一下没用完的还回来
    String no = !on ? OFF : !allowed() ? AWAY : !t && motor.silent() ? QUIET : starts < 1 ? FAST : left < Math.min(ms, TOUCH_MS) ? LONG : null;
    if (no != null) {
      drop(no);
      stop();  // 新的一下本来就顶掉前一下
      return;
    }
    int n = (int) Math.min(Math.min(ms, ONE_MS), left);
    noLater();
    starts--;
    try {
      go.go(n);
    } catch (RuntimeException e) {
      drop(REFUSED);
      stop();
      return;
    }
    saved = left - n;
    by = id;
    began = now;
    until = now + n;
    plain = a > 0;
    amp = a;
    touch = t;
    ampAt = now;
    if (n < ms && !plain) motor.post(cutLater, n);  // 效果、触感不能要短一点的，到点了叫停
    sent++;
    long took = (motor.nano() - at) / 1000;
    tookSum += took;
    tookMax = Math.max(tookMax, took);
    last = n < ms ? what + "（只给了 " + n + " 毫秒）" : what;
    lastAt = motor.wall();
  }

  private void refill(long now) {
    if (until > 0 && now >= until) until = 0;
    saved = Math.min(SAVED_MS, saved + Math.max(0, now - savedAt) * SAVE_PER_SEC / 1000.0);
    savedAt = now;
    starts = Math.min(STARTS_PER_SEC, starts + Math.max(0, now - startsAt) * STARTS_PER_SEC / 1000.0);
    startsAt = now;
  }

  private void drop(String why) {
    Integer n = drops.get(why);
    drops.put(why, n == null ? 1 : n + 1);
    lastDrop = why;
  }

  /** ran = 虚拟机里已经振了多久。手机比它晚一点开始，也让它振够这么久：不然点一下就松的那种刚响就没了 */
  private void off(int ran) {
    long now = motor.now();
    if (until == 0 || now >= until) return;
    motor.cancel(ampLater);
    motor.cancel(stopLater);
    if (began + ran > now) motor.post(stopLater, began + ran - now);
    else stop();
  }

  /** 强弱变了：剩下的那一段重新振 */
  private void louder() {
    long now = motor.now(), rest = until - now;
    if (until == 0 || rest <= 0) return;
    ampAt = now;
    if (!allowed()) stop();
    else try {
      motor.once((int) rest, amp, touch);
    } catch (RuntimeException e) {
      drop(REFUSED);
      stop();
    }
  }

  private void noLater() {
    motor.cancel(ampLater);
    motor.cancel(stopLater);
    motor.cancel(cutLater);
  }

  private void cut() {
    motor.cancel();
    stop();
  }

  private void stop() {
    noLater();
    long now = motor.now();
    if (until > now) {
      saved = Math.min(SAVED_MS, saved + until - now);
      motor.cancel();
    }
    until = 0;
    by = 0;
  }

  /** 「试震动」：这几毫秒里不看画面开没开着 */
  void trying(int ms) {
    motor.post(() -> {
      tryUntil = motor.now() + ms;
      if (until > 0 && !allowed()) stop();
    }, 0);
  }

  /** 「试震动」：不经过虚拟机，直接叫手机振。done 收到 null = 叫了，不然是为什么没有 */
  void phone(int ms, Said done) {
    motor.post(() -> {
      String no = can == null ? "手机没有马达" : motor.silent() ? "手机静音着" : null;
      if (no == null) try {
        motor.once(ms, 255, false);
      } catch (RuntimeException e) {
        no = REFUSED;
      }
      done.on(no);
    }, 0);
  }

  /** 诊断摘要里的 */
  String section() {
    String s;
    if (can == null) s = "手机没有马达";
    else if (!given) s = "这次开机没接（自动恢复那几次不带）";
    else {
      int n = heard, k = sent;
      StringBuilder b = new StringBuilder("收到 " + n + " 次，转给手机 " + k + " 次");
      synchronized (drops) {
        if (!drops.isEmpty()) {
          b.append("（没转：");
          String sep = "";
          for (Map.Entry<String, Integer> e : drops.entrySet()) {
            b.append(sep).append(e.getKey()).append(' ').append(e.getValue());
            sep = "、";
          }
          b.append('）');
        }
      }
      if (k > 0) b.append(String.format(Locale.ROOT, "，最近一次 %tT %s；收到到叫手机振平均 %.1f 毫秒，最长 %.1f", lastAt, last, tookSum / 1000.0 / k, tookMax / 1000.0));
      if (!linked()) b.append("；虚拟机里的振动服务没连上");
      if (!on) b.append("；开关关着");
      s = b.toString();
    }
    return "==震动==\n" + s + "\n";
  }
}
