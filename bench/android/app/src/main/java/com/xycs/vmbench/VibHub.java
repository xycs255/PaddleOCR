package com.xycs.vmbench;

import com.xycs.vmbench.rom.HapFiles;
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
  /** 厂商自己的触感最长的是 110 毫秒（拖动一类），也算触感 */
  static final int MAKER_TOUCH_MS = 150;
  /** 单次最长；接连不断地振，攒着的时间用完就停，慢慢再攒 */
  static final int ONE_MS = 5000, SAVED_MS = 30_000, SAVE_PER_SEC = 250;
  static final int STARTS_PER_SEC = 40;
  /** 振着的时候改强弱，最快这么久一次：每改一次都要重新叫手机振 */
  static final int AMP_MS = 20;
  private static final int WAITING_MAX = 64, CONNS_MAX = 8;

  static final String OFF = "开关关着", AWAY = "画面没开着", QUIET = "手机静音", FAST = "太密", LONG = "振太久了", REFUSED = "手机没答应",
      UNKNOWN = "不认识的厂商编号";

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

    /** 手机这边会让它不振的：触感反馈关着、省电、勿扰……没有、查不到是空的 */
    String muted();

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
  private int wave = -1;         // 正在听的这一句是厂商的哪个波形，-1 = 不是
  private boolean more;          // 还是上一下，接着振
  private final Runnable stopLater = this::stop, ampLater = this::louder, cutLater = this::cut;

  // 给界面、摘要看的
  private volatile int heard, sent;
  private volatile String last = "", lastDrop = "";
  private volatile long lastAt, tookSum, tookMax;
  private final Map<String, Integer> drops = Collections.synchronizedMap(new TreeMap<>());
  /** 每一类收到几次；厂商要了、表里没有的编号各几次 */
  static final String PLAIN = "普通", EFFECT = "效果", PRIM = "触感", MAKER = "厂商", FILES = "厂商波形文件", TRIED = "试厂商波形文件";
  private static final int ODD_MAX = 20;
  private final Map<String, Integer> kinds = Collections.synchronizedMap(new TreeMap<>());
  private final Map<Integer, Integer> odd = Collections.synchronizedMap(new TreeMap<>());
  /** 厂商自己读波形文件的（vmvib-hapfile.h）：打开了几次，各是哪些名字；没当成一下振动的，为什么 */
  private volatile int opened;
  /** 里面我们自己的「试震动」打开的，不算在上面 */
  private volatile int tried;
  private static final int NAMES_MAX = 60;
  private final Map<String, Integer> names = Collections.synchronizedMap(new TreeMap<>());
  private final Map<String, Integer> skipped = Collections.synchronizedMap(new TreeMap<>());
  private volatile boolean booted;
  private String file;           // 正在听的这一句是打开了哪个名字，null = 不是
  /** 这次开机为什么没带那个参数；null = 带上了 */
  private volatile String notGiven = "还没开过机";
  private volatile boolean over;
  /** vinit 说的：换没换上我们的振动服务、登记没登记厂商的触感。空的 = 还没说，或者不归它管 */
  private volatile String swapped = "", maker = "";
  private volatile int waves;
  /** 厂商读波形文件的：空的 = 这套系统没有这回事；ok = 目录放上了；别的是为什么没有。watch 是振动服务看没看上那个目录 */
  private volatile String files = "", watch = "";
  private volatile int filed;

  VibHub(Motor motor) {
    this.motor = motor;
    can = motor.can();
  }

  /** 开机要带的参数；null = 手机没有马达 */
  String arg() {
    return can == null ? null : can.arg();
  }

  /** 这次开机为什么不带那个参数，每种情况各说各的；null = 可以带。厂商系统平常开机也要带，所以不能问 doctor.noRetry() */
  static String whyNot(boolean selftest, boolean trial, boolean measured, boolean recovering, boolean gfx, boolean channel, int api) {
    return selftest ? "GPU 自检那次不带" : trial ? "自己试的那几次不带，关机再开就有" : measured ? "测速、对比的那几次不带" : recovering ? "自动恢复的那几次不带"
        : !gfx ? "图形渲染器没起来" : !channel ? "渲染器没有这条通道" : api == 29 ? "安卓 10 的振动服务是另一种，换不了" : null;
  }

  /** 要开机了。no = 那个参数为什么没带，null = 带上了 */
  void start(VmConfig c, String no) {
    on = c.vibrate;
    notGiven = no;
    over = false;
    swapped = maker = files = watch = "";
    waves = filed = 0;
    booted = false;
    conns.clear();
    motor.post(() -> {
      stop();
      heard = sent = opened = tried = 0;
      last = lastDrop = "";
      lastAt = tookSum = tookMax = 0;
      drops.clear();
      kinds.clear();
      odd.clear();
      names.clear();
      skipped.clear();
    }, 0);
  }

  /** 到桌面了。厂商读波形文件的从这时才算：开机时系统可能先把它们都读一遍 */
  void booted() {
    booted = true;
  }

  /** 虚拟机开机时的一行日志，不是说振动的不管。话是 vinit.c 的 vibrator()、rom.h 的 rom_waves() 写的 */
  void vinit(String line) {
    int at = line.indexOf("vinit: vmvib ");
    if (at < 0) return;
    String s = line.substring(at + 13).trim();
    if (s.startsWith("ok ")) swapped = "ok";
    else if (s.startsWith("skipped")) swapped = inside(s);
    else if (s.equals("rom ok")) maker = "ok";
    else if (s.startsWith("rom skipped")) maker = inside(s);
    else if (s.startsWith("files skipped")) files = inside(s);
    else if (s.matches("files ok \\d{1,4} /.*")) {
      filed = Integer.parseInt(s.split(" ")[2]);
      files = "ok";
    } else if (s.matches("rom waves=\\d{1,5}")) waves = Integer.parseInt(s.substring(10));
  }

  /** 「skipped（原因）：…」里的原因 */
  private static String inside(String s) {
    int a = s.indexOf('（'), b = s.indexOf('）', a);
    return a < 0 || b < 0 ? s : s.substring(a + 1, b);
  }

  /** 这次开机，虚拟机里登记了厂商自己的触感 */
  boolean makerOn() {
    return maker.equals("ok");
  }

  /** 这次开机，放上了厂商找波形文件的那个目录 */
  boolean filesOn() {
    return files.equals("ok");
  }

  /** 厂商读波形文件的，系统自己打开了几次 */
  int opened() {
    return opened;
  }

  /** 「试震动」打开的那一下，收到几次 */
  int tried() {
    return tried;
  }

  /** 振动还没到 App 就断了的原因；null = 没看出来 */
  String broken() {
    return notGiven != null ? "这次开机没接振动：" + notGiven : swapped.isEmpty() || swapped.equals("ok") ? null : "虚拟机里没换上我们的振动服务：" + swapped;
  }

  int heardOf(String kind) {
    Integer n = kinds.get(kind);
    return n == null ? 0 : n;
  }

  String muted() {
    return motor.muted();
  }

  void gone() {
    over = true;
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
    try {
      // 厂商的一下，vmvib.c 已经换成下面这些里的一句；前面带着厂商的编号，+ 是同一下的后面几段
      wave = -1;
      more = false;
      file = null;
      if (text.startsWith("own:")) {
        text = file(text);
        if (text == null) return;
      }
      if (text.startsWith("rom:")) {
        int cut = text.indexOf(';');
        more = text.charAt(4) == '+';
        wave = number(text.substring(more ? 5 : 4, cut), 0, 1023);
        text = text.substring(cut + 1);
        if (!text.matches("(on|fx|mix):.*")) return;
      }
      String[] p = text.split(":", 3);
      switch (p[0]) {
        case "on": {
          int ms = number(p[1], 1, Integer.MAX_VALUE), a = number(p[2], 1, 255);
          boolean t = ms <= (wave < 0 ? TOUCH_MS : MAKER_TOUCH_MS) && !more;
          begin(id, ms, t, a, PLAIN, "振 " + ms + " 毫秒", at, n -> motor.once(n, a, t));
          break;
        }
        case "fx": {
          int fx = number(p[1], 0, 31), ms = number(p[2], 1, 1000);
          if (can == null || (can.effects >> fx & 1) == 0) return;
          begin(id, ms, true, 0, EFFECT, "效果 " + fx, at, n -> motor.effect(fx));
          break;
        }
        case "mix":
          mix(id, text.substring(4), at);
          break;
        case "off":
          off(number(p[1], 0, Integer.MAX_VALUE));
          break;
        case "odd":
          int w = Integer.parseInt(p[1]);
          count(kinds, MAKER);
          if (odd.containsKey(w) || odd.size() < ODD_MAX) count(odd, w);
          drop(UNKNOWN);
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

  /** own:<名字>;<打开了几次>;<振什么>。返回后面那一句，null = 不用振 */
  private String file(String text) {
    String[] p = text.substring(4).split(";", 3);
    String say = p[2];
    if (p[0].isEmpty()) {
      watch = say.equals("on") ? "ok" : say.startsWith("no:") ? say.substring(3) : "";
      return null;
    }
    if (!p[0].matches("[A-Za-z0-9_.-]{1,60}")) return null;
    boolean ours = p[0].equals(HapFiles.TRY);
    opened += number(p[1], ours ? 0 : 1, 1_000_000);
    if (ours) {
      tried++;
      if (!booted || !say.matches("(on|fx|mix):.*")) return null;
      file = p[0];
      return say;
    }
    if (names.containsKey(p[0]) || names.size() < NAMES_MAX) count(names, p[0]);
    if (say.startsWith("no:")) count(skipped, say.equals("no:scan") ? "一下打开一串" : "正在振别的");
    else if (!booted) count(skipped, "还没到桌面");
    else if (say.matches("(on|fx|mix):.*")) {
      file = p[0];
      return say;
    }
    return null;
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
    begin(id, total, true, 0, PRIM, n + " 下触感", at,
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

  private void begin(int id, int ms, boolean t, int a, String kind, String what, long at, Go go) {
    if (!more) {
      heard++;
      count(kinds, file != null ? file.equals(HapFiles.TRY) ? TRIED : FILES : wave < 0 ? kind : MAKER);
    }
    if (file != null) what = file + "，" + what;
    if (wave >= 0) what = "厂商 " + wave + " 号，" + what;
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
    if (more) return;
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
    count(drops, why);
    lastDrop = why;
  }

  private static <K> void count(Map<K, Integer> m, K k) {
    m.merge(k, 1, Integer::sum);
  }

  /** 「甲 1、乙 2」 */
  private static String list(Map<?, Integer> m, String unit) {
    StringBuilder b = new StringBuilder();
    synchronized (m) {
      for (Map.Entry<?, Integer> e : m.entrySet()) b.append(b.length() == 0 ? "" : "、").append(e.getKey()).append(' ').append(e.getValue()).append(unit);
    }
    return b.toString();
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

  /** 厂商读波形文件的那一段；这套系统没有这回事是空的 */
  private String files() {
    if (files.isEmpty()) return "";
    StringBuilder b = new StringBuilder("\n厂商自己读波形文件的触感：");
    if (!files.equals("ok")) return b.append("没接（").append(files).append("）").toString();
    b.append("放了 ").append(filed).append(" 个名字");
    if (!watch.equals("ok")) b.append(watch.isEmpty() ? "；振动服务没说在看着" : "；振动服务看不了那个目录（" + watch + "）");
    b.append("；系统打开了 ").append(opened).append(" 次，当成振动的 ").append(heardOf(FILES)).append(" 次");
    if (!skipped.isEmpty()) b.append("（没算：").append(list(skipped, "")).append('）');
    if (!names.isEmpty()) b.append("；名字：").append(list(names, ""));
    if (tried > 0) b.append("；「试震动」自己试过 ").append(tried).append(" 次，不算在里面");
    return b.toString();
  }

  /** 诊断摘要里的。一段一段说：参数带没带、虚拟机里换没换上、收到什么、转没转、手机这边关没关 */
  String section() {
    StringBuilder b = new StringBuilder();
    if (can == null) b.append("手机没有马达");
    else if (notGiven != null) b.append("这次开机没接：").append(notGiven);
    else {
      int n = heard, k = sent;
      b.append("收到 ").append(n).append(" 次");
      if (!kinds.isEmpty()) b.append("（").append(list(kinds, "")).append("）");
      b.append("，转给手机 ").append(k).append(" 次");
      if (!drops.isEmpty()) b.append("（没转：").append(list(drops, "")).append('）');
      if (!odd.isEmpty()) b.append("，不认识的厂商编号：").append(list(odd, " 次"));
      if (k > 0) b.append(String.format(Locale.ROOT, "，最近一次 %tT %s；收到到叫手机振平均 %.1f 毫秒，最长 %.1f", lastAt, last, tookSum / 1000.0 / k, tookMax / 1000.0));
      if (!over && !linked()) b.append("；虚拟机里的振动服务没连上");
      if (over) b.append("；已经关机");
      if (!on) b.append("；开关关着");
      b.append("\n虚拟机里：").append(swapped.isEmpty() ? "没看到换振动服务的那一行日志" : swapped.equals("ok") ? "换上了我们的振动服务" : "没换上（" + swapped + "）");
      if (!maker.isEmpty()) b.append("；厂商自己的触感：").append(maker.equals("ok") ? "登记了，波形表 " + waves + " 个" : "没登记（" + maker + "）");
    }
    if (can != null && notGiven == null) b.append(files());
    String m = can == null ? "" : motor.muted();
    if (!m.isEmpty()) b.append("\n手机这边：").append(m);
    return "==震动==\n" + b + "\n";
  }
}
