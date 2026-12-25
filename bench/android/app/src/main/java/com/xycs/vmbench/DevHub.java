package com.xycs.vmbench;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 手机的传感器、定位给虚拟机用：每台自己选，默认都关。虚拟机里的驱动连到渲染器（vmgfx.h 的 vmgfx_dev_*），
 * 说的话到这里；只有虚拟机里真的有 App 在用、用户也允许时才向手机要，不用了马上停。
 *
 * <p>关着时虚拟机里没有传感器；定位硬件一直都在，只是没有位置（和在室内一样）。
 * 全部在 {@link Phone#post} 的那个线程里做，界面只读几个 volatile。协议和单测见 DevHubTest。
 */
final class DevHub {
  static final String OFF = "off", REAL = "real", FUZZY = "fuzzy", FIXED = "fixed";

  /** goldfish 驱动的传感器编号（也是掩码的第几位） */
  static final int ACCEL = 0, GYRO = 1, MAGNET = 2, PROXIMITY = 5, LIGHT = 6, PRESSURE = 7;
  static final int[] ALL = {ACCEL, GYRO, MAGNET, LIGHT, PROXIMITY, PRESSURE};
  private static final String[] SAY = {"acceleration", "gyroscope", "magnetic", null, null, "proximity", "light", "pressure"};
  private static final String[] NAME = {"加速度计", "陀螺仪", "指南针", null, null, "距离", "光线", "气压计"};
  /** 安卓 10 的驱动开关传感器时用的名字（和数据的名字有一个不一样） */
  private static final String[] SET = {"acceleration", "gyroscope", "magnetic-field", null, null, "proximity", "light", "pressure"};

  /** 驱动最快 100 次 / 秒；没说要多快就按安卓「普通」的 5 次 */
  static final int MIN_MS = 10, DEFAULT_MS = 200;
  /** 定位驱动刚开始的 3.5 秒给什么都丢掉 */
  static final int WARM_MS = 3700;
  static final int REPEAT_MS = 2000;
  /** 真实位置：过了这么久还没有新的就不再当现在的位置 */
  static final long STALE_MS = 30_000;
  /** 模糊位置手机一分钟左右才给一次：连着几次没有，就是手机不给了，不能一直拿旧的当现在的 */
  static final long FUZZY_STALE_MS = 5 * 60_000;

  static final int OPEN = 1, MSG = 2, CLOSE = 3;
  static final int NONE = 0, COARSE = 1, FINE = 2;

  /** 要不到手机的位置的原因：界面按它决定带人去哪里打开 */
  enum Trouble {
    NO_HARDWARE("手机没有定位功能"), NOT_ALLOWED("手机没允许这个 App 用位置"), NOT_EXACT("手机没允许这个 App 用精确位置"),
    SWITCH_OFF("手机的定位开关关着"), NOT_NOW("手机现在给不了位置");

    final String say;

    Trouble(String say) {
      this.say = say;
    }
  }

  /** 一个位置；没有的项是 NaN */
  static final class Fix {
    final double lat, lng, alt, speed, course;
    final long utcMs;

    Fix(double lat, double lng, double alt, double speed, double course, long utcMs) {
      this.lat = lat;
      this.lng = lng;
      this.alt = alt;
      this.speed = speed;
      this.course = course;
      this.utcMs = utcMs;
    }

    static Fix at(double lat, double lng, long utcMs) {
      return new Fix(lat, lng, Double.NaN, Double.NaN, Double.NaN, utcMs);
    }
  }

  /** 手机这一端（单测里是假的） */
  interface Phone {
    boolean has(int sensor);

    /** periodMs 0 = 停；已经开着时换一个速度 */
    void sensor(int sensor, int periodMs);

    /** {@link #NONE} 停，COARSE 只要大致的，FINE 要准的。返回 null = 好了。没成也留意着手机的定位开关，动了就叫 {@link #switched}，到 NONE 为止 */
    Trouble locate(int how);

    void post(Runnable r, long delayMs);

    void cancel(Runnable r);

    long now();

    long utc();
  }

  interface Out {
    /** 虚拟机里有哪些传感器，开机前说 */
    void sensors(int mask);

    boolean send(int id, byte[] data, int len);
  }

  private final Phone phone;
  private final Out out;
  private final Runnable changed;

  private VmConfig vm;
  private int api;
  private boolean visible = true;
  /** 数据往哪条连接送；0 = 没连 */
  private int sensorsId, tapId, gpsId;
  private final boolean[] on = new boolean[SAY.length];
  private final int[] want = new int[SAY.length], got = new int[SAY.length];
  private final long[] last = new long[SAY.length];
  private int oldDelay;
  /** 向手机要的是哪种、手机真的在给哪种 */
  private int asking, locating;
  private Fix fix;
  private long fixAt, warmAt;
  private boolean warm;
  private final Runnable again = this::repeat;

  /** 这次开机给了虚拟机哪些传感器；0 = 没有（那时选「真实」要重开虚拟机） */
  volatile int mask;
  /** 传感器驱动连上、而且说得出有没有人在用（开着却是 false = 这个系统里没接上） */
  volatile boolean sensorsReady;
  private volatile String sensorsNow = "", locationNow = "";
  private volatile int given;
  private volatile Trouble problem;
  private volatile boolean asked;

  DevHub(Phone phone, Out out, Runnable changed) {
    this.phone = phone;
    this.out = out;
    this.changed = changed;
  }

  /** 定位要能知道虚拟机里有没有 App 在用：安卓 13 及以前的驱动一开机就一直连着，看不出来。0 = 原版的 14 */
  static boolean canLocate(int api) {
    return api == 0 || api >= 34;
  }

  /** 这台要不要给传感器（开机前问）；返回的是掩码 */
  int maskFor(VmConfig c) {
    int m = 0;
    if (REAL.equals(c.sensors)) for (int s : ALL) if (phone.has(s)) m |= 1 << s;
    return m;
  }

  /** 要开机了。m = 0：这次没有传感器 */
  void start(VmConfig c, int guestApi, int m) {
    mask = m;
    out.sensors(m);
    phone.post(() -> {
      reset();
      vm = c;
      api = guestApi;
    }, 0);
  }

  /** 虚拟机停了 */
  void gone() {
    if (mask != 0) out.sensors(0);
    mask = 0;
    phone.post(this::reset, 0);
  }

  /** 用户改了选择、权限变了：开着的话马上照新的来 */
  void apply() {
    phone.post(() -> {
      if (vm == null) return;
      fix = null;
      locate();
      update();
    }, 0);
  }

  /** App 的界面看得见没有（小窗也算）。看不见时不给传感器：手机放在口袋里不用一直送 */
  void visible(boolean v) {
    phone.post(() -> {
      boolean back = v && !visible;
      visible = v;
      if (vm == null) return;
      update();
      if (back && problem != null) locate();
    }, 0);
  }

  /** 渲染器的线程里调，拿着锁：只能排个队就走 */
  void on(int id, int what, String text) {
    phone.post(() -> heard(id, what, text), 0);
  }

  private void reset() {
    for (int s : ALL) on[s] = false;
    java.util.Arrays.fill(want, 0);
    oldDelay = 0;
    sensorsId = tapId = gpsId = 0;
    sensorsReady = false;
    fix = null;
    update();
    locate();
    vm = null;
  }

  private void heard(int id, int what, String text) {
    if (what == MSG) {
      if (id == tapId) tap(text);
      else if (id == sensorsId && api == 29) old(text);
      return;
    }
    boolean open = what == OPEN;
    if ("gps".equals(text)) {
      if (!open && id != gpsId) return;
      gpsId = open ? id : 0;
      fix = null;
      warm = false;
      warmAt = phone.now() + WARM_MS;
      locate();
    } else if ("vmsens".equals(text)) {
      if (!open && id != tapId) return;
      tapId = open ? id : 0;
      sensorsReady = open;
      for (int s : ALL) on[s] = false;
      update();
    } else if ("sensors".equals(text)) {
      if (!open && id != sensorsId) return;
      sensorsId = open ? id : 0;
      if (api == 29) {
        sensorsReady = open;
        for (int s : ALL) on[s] = false;
      }
      // 这两个只在变化时报，驱动里的初值是乱的：先给一个「没东西挡着、普通室内」
      if (open && api != 29) {
        if ((mask & 1 << PROXIMITY) != 0) say("proximity:1");
        if ((mask & 1 << LIGHT) != 0) say("light:100");
      }
      update();
    }
  }

  /** vmsens.c 说的：on:<编号>:<毫秒>、off:<编号>、rate:<编号>:<毫秒> */
  private void tap(String t) {
    String[] p = t.split(":");
    int s = p.length > 1 ? num(p[1]) : -1;
    if (s < 0 || s >= SAY.length || SAY[s] == null) return;  // 没给它的传感器，或者乱说的
    if (p[0].equals("off")) on[s] = false;
    else if (p.length > 2 && (p[0].equals("on") || p[0].equals("rate"))) {
      if (p[0].equals("on")) on[s] = true;
      want[s] = num(p[2]);
    } else return;
    update();
  }

  /** 安卓 10 的驱动自己会说：set:<名字>:<0|1>、set-delay:<毫秒>（所有传感器共用） */
  private void old(String t) {
    String[] p = t.split(":");
    if (p.length == 2 && p[0].equals("set-delay")) oldDelay = num(p[1]);
    else if (p.length == 3 && p[0].equals("set")) {
      for (int s : ALL) if (SET[s].equals(p[1])) on[s] = p[2].equals("1");
    } else return;
    for (int s : ALL) want[s] = oldDelay;
    update();
  }

  private static int num(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private void say(String s) {
    byte[] b = s.getBytes(StandardCharsets.US_ASCII);
    out.send(sensorsId, b, b.length);
  }

  /** 按「允许、看得见、有人在用」把手机的传感器开到刚好的样子 */
  private void update() {
    boolean ok = vm != null && REAL.equals(vm.sensors) && visible && sensorsId != 0;
    StringBuilder now = new StringBuilder();
    for (int s : ALL) {
      int ms = ok && on[s] && (mask & 1 << s) != 0 ? Math.max(MIN_MS, want[s] > 0 ? want[s] : DEFAULT_MS) : 0;
      if (ms != got[s]) {
        got[s] = ms;
        last[s] = 0;
        phone.sensor(s, ms);
      }
      if (ms == 0) continue;
      if (now.length() > 0) now.append("、");
      now.append(NAME[s]);
      if (s != PROXIMITY && s != LIGHT) now.append(' ').append(Math.max(1, Math.round(1000f / ms))).append(" 次/秒");
    }
    if (!now.toString().equals(sensorsNow)) {
      sensorsNow = now.toString();
      changed.run();
    }
  }

  private final StringBuilder line = new StringBuilder(80);
  private final byte[] raw = new byte[256];

  /** 手机来了一个读数（在 post 的那个线程里） */
  void reading(int s, long ns, float x, float y, float z) {
    if (got[s] == 0 || sensorsId == 0) return;  // 刚停，路上还有一个
    boolean three = s <= MAGNET;
    if (bad(x) || three && (bad(y) || bad(z))) return;
    if (three || s == PRESSURE) {  // 别的 App 开得快时手机会一起给快的：多出来的不送。留一成余地，手机给的间隔不会刚好
      if (last[s] != 0 && ns - last[s] < got[s] * 900_000L) return;
      last[s] = ns;
    }
    line.setLength(0);
    line.append(SAY[s]).append(':').append(x);
    if (three) line.append(':').append(y).append(':').append(z);
    send(sensorsId);
    if (api == 29) {  // 它等到这一句才把前面的交出去
      line.setLength(0);
      line.append("sync:").append(ns / 1000);
      send(sensorsId);
    }
  }

  private static boolean bad(float f) {
    return Float.isNaN(f) || Float.isInfinite(f);
  }

  private void send(int id) {
    int n = Math.min(line.length(), raw.length);
    for (int i = 0; i < n; i++) raw[i] = (byte) line.charAt(i);
    out.send(id, raw, n);
  }

  // ---- 定位 ----

  private void locate() {
    String c = vm == null || !canLocate(api) ? OFF : vm.location;
    int how = gpsId == 0 ? NONE : REAL.equals(c) ? FINE : FUZZY.equals(c) ? COARSE : NONE;
    Trouble why = null;
    if (how != NONE || asking != NONE) {
      why = phone.locate(how);
      asking = how;
      locating = why == null ? how : NONE;
    }
    problem = why;
    if (locating == NONE) fix = null;  // 手机不给了：手上那个不能接着当现在的
    boolean open = gpsId != 0 && vm != null && canLocate(api);
    if (open && FIXED.equals(c)) fix = Fix.at(vm.lat, vm.lng, phone.utc());
    asked = open;
    phone.cancel(again);
    if (open && (FIXED.equals(c) || locating != NONE)) phone.post(again, Math.max(0, warmAt - phone.now()));
    given = open ? locating : NONE;
    String now = !open ? "" : FIXED.equals(c) ? "指定位置" : locating == FINE ? "真实位置" : locating == COARSE ? "模糊位置" : "";
    if (!now.equals(locationNow) || open) {
      locationNow = now;
      changed.run();
    }
  }

  /** 手机的定位开关动过了（在 post 的那个线程里）：不用等人离开再回来，马上再要一次 */
  void switched() {
    if (vm != null && asking != NONE) locate();
  }

  /** 手机给了新位置（在 post 的那个线程里） */
  void located(Fix f) {
    if (vm == null || gpsId == 0 || locating == NONE) return;
    fix = locating == COARSE ? fuzz(f, vm.fuzzSeed) : f;
    fixAt = phone.now();
    if (!warm) return;
    phone.cancel(again);
    repeat();
  }

  /**
   * 过了驱动不收的那几秒：先把手上的送出去。真实位置之后有新的才送；指定、模糊的不会变，隔一会儿重说一遍，像停着的手机。
   * 手机给的太旧了就不说，也不再醒来，等 {@link #located}
   */
  private void repeat() {
    warm = true;
    if (gpsId == 0 || vm == null || fix == null) return;
    if (locating != NONE && phone.now() - fixAt >= (locating == FINE ? STALE_MS : FUZZY_STALE_MS)) return;
    nmea();
    if (locating != FINE) phone.post(again, REPEAT_MS);
  }

  private void nmea() {
    Fix f = locating == FINE ? fix : Fix.at(fix.lat, fix.lng, phone.utc());
    byte[] b = nmea(f).getBytes(StandardCharsets.US_ASCII);
    out.send(gpsId, b, b.length);
  }

  /** 每格 3 公里 */
  static final double CELL_KM = 3, KM_PER_DEG = 111.195;

  /**
   * 模糊位置：地球切成 3 公里见方的格子，只说在哪一格（给格子的中心）。真的位置正好在中心附近时，给的就很近：
   * 不保证至少差多少，界面上也这么写；自己这一步最多差约 2.1 公里，手机给的大致位置本身还会再差一些。格子怎么切每台不一样（seed），
   * 同一台一直不变：每次随机挪一点的话，多取几次平均就露出真的了。速度、方向、高度都不给。
   */
  static Fix fuzz(Fix f, int seed) {
    double a = CELL_KM / KM_PER_DEG, pa = (seed & 0xffff) / 65536.0, pb = (seed >>> 16) / 65536.0;
    double lat = Math.max(-89.9, Math.min(89.9, (Math.floor(f.lat / a + pa) + 0.5 - pa) * a));
    double b = Math.min(360, a / Math.cos(Math.toRadians(lat)));  // 越靠两极一度经度越短
    double lng = (Math.floor(f.lng / b + pb) + 0.5 - pb) * b;
    return Fix.at(lat, lng > 180 ? lng - 360 : lng < -180 ? lng + 360 : lng, f.utcMs);
  }

  /** goldfish 定位驱动认的两句：GGA（高度、卫星数），RMC（位置、速度、方向、日期）。它收到 RMC 才往上报；没有高度就不说 GGA */
  static String nmea(Fix f) {
    java.util.Calendar c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"), Locale.ROOT);
    c.setTimeInMillis(f.utcMs);
    String t = String.format(Locale.ROOT, "%02d%02d%02d", c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE), c.get(java.util.Calendar.SECOND));
    String d = String.format(Locale.ROOT, "%02d%02d%02d", c.get(java.util.Calendar.DAY_OF_MONTH), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.YEAR) % 100);
    String p = deg(f.lat, 2) + (f.lat < 0 ? ",S," : ",N,") + deg(f.lng, 3) + (f.lng < 0 ? ",W" : ",E");
    double kn = Double.isNaN(f.speed) ? 0 : f.speed * 1.943844, dir = Double.isNaN(f.course) ? 0 : f.course;
    return (Double.isNaN(f.alt) ? "" : sum(String.format(Locale.ROOT, "GPGGA,%s,%s,1,08,,%.1f,M,0.,M,,,", t, p, f.alt)))
        + sum(String.format(Locale.ROOT, "GPRMC,%s,A,%s,%.1f,%.1f,%s,0.0,W", t, p, kn, dir, d));
  }

  /** ddmm.mmmmm */
  private static String deg(double v, int digits) {
    long m = Math.round(Math.abs(v) * 60 * 100000);  // 先取整再拆，不会出现 60.00000 分
    return String.format(Locale.ROOT, "%0" + digits + "d%02d.%05d", m / 6000000, m / 100000 % 60, m % 100000);
  }

  private static String sum(String s) {
    int x = 0;
    for (int i = 0; i < s.length(); i++) x ^= s.charAt(i);
    return String.format(Locale.ROOT, "$%s*%02X\r\n", s, x);
  }

  // ---- 给界面看 ----

  /** 现在在用哪些传感器；空的 = 没在用 */
  String sensorsNow() {
    return sensorsNow;
  }

  /** 现在给的是哪种位置；空的 = 没在给 */
  String locationNow() {
    return locationNow;
  }

  /** 正在把手机自己的位置给它：FINE 准确的，COARSE 大概的；NONE = 没有（给的是选的地方、或者没 App 在要） */
  int locationGiven() {
    return given;
  }

  /** 虚拟机里有 App 正在要定位（给没给另说） */
  boolean locationAsked() {
    return asked;
  }

  /** 要不到手机的位置的原因；null = 没有这回事 */
  Trouble locationProblem() {
    return problem;
  }

  /** 手机上能给虚拟机用的传感器 */
  List<String> available() {
    List<String> l = new ArrayList<>();
    for (int s : ALL) if (phone.has(s)) l.add(NAME[s]);
    return l;
  }

  /** 「31.2304, 121.4737」这样的一对数（中文逗号、空格也行），看不懂或者出界返回 null */
  static double[] parse(String s) {
    String[] p = s == null ? new String[0] : s.trim().split("[,，\\s]+");
    if (p.length != 2) return null;
    try {
      double a = Double.parseDouble(p[0]), b = Double.parseDouble(p[1]);
      return Math.abs(a) <= 90 && Math.abs(b) <= 180 ? new double[] {a, b} : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
