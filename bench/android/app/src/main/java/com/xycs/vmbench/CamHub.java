package com.xycs.vmbench;

import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * 虚拟机里的相机：每台自己选，默认关（虚拟机里没有相机）。可以给手机真的相机，也可以用一张图片代替。
 *
 * <p>安卓 14 起的虚拟机镜像里，模拟器的相机驱动（ranchu）一句一句地向主机要：有哪些、开始、来一帧、停。每句都一定要答，
 * 一秒答不上它会自己退出；所以手机的相机还没开好、开不了的时候给一片深灰，不让它等。关了、App 看不见时给黑的，两种分得开。
 * 只有虚拟机里真的有 App 开着相机时才开手机的相机。
 *
 * <p>全部在 {@link Phone#post} 的那个线程里做，界面只读几个 volatile。协议见 android/gfx/vmgfx.h，单测见 CamHubTest。
 */
final class CamHub {
  static final String OFF = DevHub.OFF, REAL = DevHub.REAL, PICTURE = "picture";
  static final int BACK = 1, FRONT = 2;

  /** 给虚拟机的尺寸，和官方模拟器一样。没有 1080p：一帧要在虚拟机里来回搬 8 MB，会拖慢画面 */
  static final String SIZES = "640x480,352x288,320x240,176x144,1280x720,1280x960";
  private static final int YUV420 = 0x32315559, RGB32 = 0x34424752;  // V4L2 的 YU12、RGB4（安卓的 RGBA）
  /** 手机的相机打不开时隔多久再试（被别的 App 占着，用完就好了）；连着不成就加倍，最多 8 倍，不让手机的相机一直开开关关 */
  static final long RETRY_MS = 3000;
  static final String NOT_ALLOWED = "手机没允许这个 App 用相机";

  /** 一张 YUV 4:2:0 的画面，平面都是 direct 的；顺时针转 rotate 度再给。fit = 整张看得见、四周留黑，不然铺满 */
  static final class Pic {
    ByteBuffer y, u, v;
    int w, h, yStride, uvStride, uvStep, rotate;
    boolean fit;
  }

  interface Use {
    boolean with(Pic p);
  }

  /** 手机这一端（单测里是假的）。open、close 都马上返回，后来怎样用 {@link #opened}、{@link #got}、{@link #failed} 说（带上 open 给的 turn：第几次开） */
  interface Phone {
    /** 手机有哪几个镜头：{@link #BACK} | {@link #FRONT} */
    int lenses();

    boolean allowed();

    void open(boolean front, int turn);

    void close();

    /** 手机刚拍到的那一帧交给 u（rotate 是照手机现在的方向摆正要转多少）；还没有就返回 false */
    boolean latest(Use u);

    void post(Runnable r, long delayMs);

    void cancel(Runnable r);
  }

  interface Out {
    boolean send(int id, byte[] data, int len);

    /** 把 p（null = 黑的）写进虚拟机的那块内存 */
    boolean frame(int id, long offset, int w, int h, boolean rgba, Pic p);
  }

  /** 往这次开机的日志里记一行 */
  interface Log {
    void note(String s);
  }

  /** 没有画面可给的原因：计数用 */
  private static final int DENIED = 0, NOT_OPEN = 1, FAILED = 2, NO_IMAGE = 3, NOT_LAST = 4, UNSEEN = 5, CLOSED = 6;
  private static final String[] WHY = {"没允许", "没开好", "开失败", "还没有画面", "不是最后一个", "看不见", "已关"};

  /** 这次开机的账，给诊断摘要。每个数只有一个线程写，所以 ++ 不会丢；只记数和固定的话，不记画面里有什么 */
  static final class Stats {
    // 答虚拟机的线程写
    volatile int cams, starts, stops, phone, picture, wrong, unsent, rgba, yuv, w, h, bright = -1, tries, opened;
    volatile long startAt;
    volatile boolean listed;
    private final AtomicIntegerArray none = new AtomicIntegerArray(WHY.length);
    // 手机相机的线程写
    volatile int ready, images, bad, first, imageW, imageH, yStride, uvStride, uvStep, code;
    volatile long lastAt;
    volatile String why;
    private final Set<String> said = new HashSet<>();
  }

  /** 虚拟机里现在横着没有 */
  interface Turned {
    boolean landscape();
  }

  private final Phone phone;
  private final Out out;
  private final Turned turned;
  private final Runnable changed;
  private final Log log;

  private VmConfig vm;
  /** 界面线程直接改，别的线程只读：排队改的话，和没有相机时直接改的那次会颠倒 */
  private volatile boolean visible = true;
  /** 驱动打开的相机：连接 → 是不是前置的 */
  private final Map<Integer, Boolean> open = new HashMap<>();
  /** 正在要画面的连接，后开的在后面。手机的相机一次只能开一个，给最后那个 */
  private final List<Integer> live = new ArrayList<>();
  /** 手机的相机：0 没开，不然是 BACK / FRONT；turn = 第几次开；failed = 这次没开成，过一会儿再试 */
  private int using, turn;
  private boolean failed;
  /** 连着几次没开成：有画面了、虚拟机又开了一次、用户动了什么，就从头算 */
  private int fails;
  /** 手机说真的打开了（open 只是去开） */
  private boolean opened;
  /** 为什么没开成；真的有画面了才清掉，重试的时候界面不闪 */
  private String trouble;
  private Pic still;
  private final Runnable again = this::retry;

  /** 哪些连接是相机的（只在渲染器的线程里用，见 {@link #on}） */
  private final Set<Integer> mine = new HashSet<>();

  /** 这次开机给了虚拟机哪几个镜头；0 = 没有相机（那时打开要重开虚拟机） */
  volatile int lens;
  /** 驱动连上来问过有哪些相机 */
  volatile boolean ready;
  private volatile String now = "", problem;
  /** 正在给手机镜头的画面 */
  private volatile boolean real;
  private volatile boolean asked;
  /** 虚拟机里正开着相机，选的是真实，可是手机的权限没了（「仅此一次」会过期） */
  private volatile boolean denied;
  /** 这次开机已经为它问过手机了 */
  private volatile boolean begged;

  /** 最近一次开机的账和给过的镜头，停了以后还留着 */
  private volatile Stats stats = new Stats();
  private volatile int gave;
  private long looked;

  CamHub(Phone phone, Out out, Turned turned, Runnable changed, Log log) {
    this.phone = phone;
    this.out = out;
    this.turned = turned;
    this.changed = changed;
    this.log = log;
  }

  /** 安卓 13 及以前的相机驱动是另一种，还没接。0 = 原版的 14 */
  static boolean works(int api) {
    return api == 0 || api >= 34;
  }

  /** 这台开机时给哪几个镜头（只在开机前问） */
  int lensFor(VmConfig c, int api) {
    return !works(api) || OFF.equals(c.camera) ? 0 : PICTURE.equals(c.camera) ? BACK | FRONT : phone.lenses();
  }

  /** 选了手机的相机，可是手机一个相机都没有 */
  boolean none(VmConfig c) {
    return REAL.equals(c.camera) && phone.lenses() == 0;
  }

  /** vinit 认的写法 */
  static String arg(int lens) {
    return "vm.camera=" + (lens == BACK ? "back" : lens == FRONT ? "front" : "both");
  }

  /** 又要开一次机了：离 {@link #start} 还有一段，那之前出的摘要不能带着上一次的账 */
  void begin() {
    gone();
    gave = 0;
    stats = new Stats();
  }

  /** 要开机了。l = 0：这次没有相机 */
  void start(VmConfig c, int l) {
    lens = gave = l;
    ready = false;
    stats = new Stats();
    if (l == 0) return;
    phone.post(() -> {
      reset();
      vm = c;
    }, 0);
  }

  /** 虚拟机停了 */
  void gone() {
    if (lens == 0) return;
    lens = 0;
    ready = false;
    phone.post(this::reset, 0);
  }

  /** 用户改了选择、换了图片：开着的话马上换 */
  void apply() {
    if (lens == 0) return;
    phone.post(() -> {
      still = null;
      fresh();
      update();
    }, 0);
  }

  /** App 的界面看得见没有（小窗也算）。看不见时手机不许开着相机，先给黑的，回来接着给 */
  void visible(boolean v) {
    visible = v;
    if (lens == 0) return;
    phone.post(() -> {
      fresh();
      update();
    }, 0);
  }

  /** 渲染器的线程里调，拿着锁：只能排个队就走。false = 不是相机的 */
  boolean on(int id, int what, String text) {
    if (what == DevHub.OPEN) {
      if (!text.startsWith("camera")) return false;
      mine.add(id);
    } else if (what == DevHub.CLOSE ? !mine.remove(id) : !mine.contains(id)) return false;
    phone.post(() -> heard(id, what, text), 0);
    return true;
  }

  private void reset() {
    open.clear();
    live.clear();
    still = null;
    fresh();
    looked = 0;
    update();
    vm = null;
    begged = false;
  }

  private void heard(int id, int what, String t) {
    if (what == DevHub.OPEN) {
      if (t.startsWith("camera:name=")) {
        open.put(id, t.endsWith("=front"));
        stats.cams++;
      }
      return;
    }
    if (what == DevHub.CLOSE) {
      open.remove(id);
      stop(id);
      return;
    }
    if (t.startsWith("frame ")) {
      say(id, frame(id, t) ? "ok" : "ko:frame");
      return;
    }
    if (t.equals("list")) {
      say(id, "ok:" + list(lens));
      ready = stats.listed = true;
      changed.run();
      return;
    }
    // 先答再动手机的相机：开和关都可能要几百毫秒
    say(id, t.equals("connect") || t.equals("start") || t.equals("stop") || t.equals("disconnect") ? "ok" : "ko:what");
    if (t.equals("start") && open.containsKey(id)) {
      live.remove((Integer) id);
      live.add(id);
      stats.startAt = SystemClock.elapsedRealtime();
      stats.starts++;
      fresh();
      update();
    } else if (t.equals("stop")) {
      stats.stops++;
      stop(id);
    }
  }

  private void stop(int id) {
    if (live.remove((Integer) id)) update();
  }

  /** 每行一个相机。值里不能有空格 */
  static String list(int lens) {
    StringBuilder b = new StringBuilder();
    for (int l = BACK; l <= FRONT; l++) {
      if ((lens & l) == 0) continue;
      String n = l == BACK ? "back" : "front";
      b.append("name=").append(n).append(" channel=0 pix=").append(RGB32).append(" dir=").append(n).append(" framedims=").append(SIZES).append('\n');
    }
    return b.toString();
  }

  private void say(int id, String s) {
    byte[] b = s.getBytes(StandardCharsets.US_ASCII);
    out.send(id, b, b.length);
  }

  /** 「frame dim=640x480 pix=876758866 offset=1234 whiteb=… expcomp=… time=0」 */
  private boolean frame(int id, String t) {
    int w = 0, h = 0, pix = 0;
    long at = -1;
    try {
      for (String p : t.split(" ")) {
        if (p.startsWith("dim=")) {
          int x = p.indexOf('x');
          w = Integer.parseInt(p.substring(4, x));
          h = Integer.parseInt(p.substring(x + 1));
        } else if (p.startsWith("pix=")) pix = Integer.parseInt(p.substring(4));
        else if (p.startsWith("offset=")) at = Long.parseLong(p.substring(7));
      }
    } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
      w = 0;
    }
    if (w < 16 || h < 16 || w > 4096 || h > 4096 || at < 0 || pix != YUV420 && pix != RGB32) {
      stats.wrong++;
      return false;
    }
    final int fw = w, fh = h;
    final long off = at;
    final boolean rgba = pix == RGB32;
    boolean front = Boolean.TRUE.equals(open.get(id));
    int guest = turned.landscape() ? 90 : 0;
    String how = vm == null || !live.contains(id) ? OFF : vm.camera;
    if (PICTURE.equals(how)) {
      if (still == null) still = CamPicture.load(vm.dir);
      still.rotate = front ? turn(-90 - guest) : turn(guest - 90);
      boolean ok = sent(out.frame(id, off, fw, fh, rgba, still), fw, fh, rgba, still);
      if (ok) stats.picture++;
      return ok;
    }
    // 虚拟机里的相机说自己装歪了 90 度（和多数手机一样），那边的 App 会照着转回去：这里先反着转
    int why = CLOSED;
    if (REAL.equals(how)) {
      if (!visible) why = UNSEEN;
      else if (live.get(live.size() - 1) != id) why = NOT_LAST;
      else if (using == 0) why = trouble == null ? NOT_OPEN : trouble.equals(NOT_ALLOWED) ? DENIED : FAILED;
      else why = opened ? NO_IMAGE : NOT_OPEN;
    }
    if (why == NO_IMAGE || why == NOT_OPEN && using != 0) {
      boolean[] had = new boolean[1], ok = new boolean[1];
      phone.latest(p -> {
        had[0] = true;
        p.rotate = front ? turn(p.rotate - 90 - guest) : turn(p.rotate - 90 + guest);
        return ok[0] = sent(out.frame(id, off, fw, fh, rgba, p), fw, fh, rgba, p);
      });
      if (had[0]) {  // 有画面、没送出去的不再换成灰的送一遍
        if (!ok[0]) return false;
        stats.phone++;
        if (trouble != null) {
          trouble = null;
          update();
        }
        return true;
      }
    }
    Pic p = why == CLOSED || why == UNSEEN ? null : GREY;
    boolean ok = sent(out.frame(id, off, fw, fh, rgba, p), fw, fh, rgba, p);
    if (ok) stats.none.incrementAndGet(why);
    return ok;
  }

  /** 选了真实、可是现在没有手机的画面时给的：一片深灰，和黑的分得开 */
  private static final Pic GREY = grey();

  private static Pic grey() {
    Pic p = new Pic();
    p.w = p.h = p.yStride = 2;
    p.uvStride = p.uvStep = 1;
    p.y = ByteBuffer.allocateDirect(4);
    for (int i = 0; i < 4; i++) p.y.put(i, (byte) 64);
    p.u = ByteBuffer.allocateDirect(1).put(0, (byte) 128);
    p.v = ByteBuffer.allocateDirect(1).put(0, (byte) 128);
    return p;
  }

  /** 记一笔：这一帧送出去没有。亮度最多一秒看一次 */
  private boolean sent(boolean ok, int w, int h, boolean rgba, Pic p) {
    Stats s = stats;
    if (!ok) {
      s.unsent++;
      return false;
    }
    if (rgba) s.rgba++;
    else s.yuv++;
    s.w = w;
    s.h = h;
    long t = SystemClock.elapsedRealtime();
    if (looked == 0 || t - looked >= 1000) {
      looked = t;
      s.bright = bright(p);
    }
    return true;
  }

  /** 大概有多亮，0（黑）到 9（白）：只看 256 个点，算成一个数。看不了是 -1 */
  static int bright(Pic p) {
    if (p == null) return 0;
    if (p.y == null) return -1;
    int sum = 0;
    for (int i = 0; i < 256; i++) {
      int at = (2 * (i >> 4) + 1) * p.h / 32 * p.yStride + (2 * (i & 15) + 1) * p.w / 32;
      if (at >= p.y.limit()) return -1;
      sum += p.y.get(at) & 255;
    }
    return sum * 10 >> 16;
  }

  static int turn(int d) {
    return ((d % 360) + 360) % 360;
  }

  /** 按「允许、看得见、有人在用」开关手机的相机 */
  private void update() {
    phone.cancel(again);
    boolean want = vm != null && !live.isEmpty() && REAL.equals(vm.camera);
    boolean front = !live.isEmpty() && Boolean.TRUE.equals(open.get(live.get(live.size() - 1)));
    int l = !want ? 0 : front ? FRONT : BACK;
    boolean may = l != 0 && phone.allowed();
    if (may && !failed && NOT_ALLOWED.equals(trouble)) trouble = null;  // 刚允许了：不等有画面就不再说
    if (l == 0) trouble = null;
    else if (!may) {
      l = 0;
      trouble = NOT_ALLOWED;
      logOnce(trouble);
    } else if ((phone.lenses() & l) == 0) {
      l = 0;
      trouble = front ? "这部手机没有前置相机" : "这部手机没有后置相机";
      stats.code = 0;
      stats.why = trouble;
      logOnce(trouble);
    } else if (failed) {
      l = 0;
      if (visible) phone.post(again, RETRY_MS << Math.min(fails - 1, 3));
    }
    if (!visible) l = 0;
    if (l != using) {
      if (using != 0) phone.close();
      using = l;
      opened = false;
      if (l != 0) {
        stats.tries++;
        phone.open(front, ++turn);
      }
    }
    problem = trouble;
    asked = !live.isEmpty();
    denied = want && visible && !may;
    if (may) begged = false;
    // 手机的相机一打开就算在读，哪怕还没有画面、上次没成；只是在重试、还没打开时不算，不然界面会闪
    real = using != 0 && (trouble == null || opened);
    now = real ? (front ? "前置相机" : "后置相机") : asked && vm != null && PICTURE.equals(vm.camera) ? "图片代替相机" : "";
    changed.run();
  }

  /** 现在就可以开，以前没开成的不算 */
  private void fresh() {
    failed = false;
    fails = 0;
  }

  private void retry() {
    failed = false;
    update();
  }

  /** 手机的相机真的打开了 */
  void opened(int which) {
    phone.post(() -> {
      if (using == 0 || which != turn) return;
      opened = true;
      stats.opened++;
      update();
    }, 0);
  }

  /** 这次开的有第一张画面了。虚拟机不一定正在要，所以不等它来取就不再说没开成 */
  void got(int which) {
    phone.post(() -> {
      if (using == 0 || which != turn) return;
      fails = 0;
      if (trouble == null) return;
      trouble = null;
      update();
    }, 0);
  }

  /** 手机的相机没开成，或者开着时被拿走了。why 给人看 */
  void failed(int which, String why) {
    phone.post(() -> {
      if (using == 0 || which != turn) return;  // 已经不要它了
      failed = true;
      fails++;
      trouble = why;
      update();
    }, 0);
  }

  /** 现在这次开机的账；手机那一端每开一次相机取一次 */
  Stats stats() {
    return stats;
  }

  /** 记进日志，一样的话每次开机只记一次（打不开时会一直重试） */
  void logOnce(String s) {
    Stats k = stats;
    synchronized (k.said) {
      if (!k.said.add(s)) return;
    }
    log.note("相机：" + s);
  }

  /** 诊断摘要里的一段；这次（或刚停的那次）没有相机、也没选就是空的。how = 这台现在选的，gfx = 渲染器说的 */
  String section(String how, String gfx) {
    if (gave == 0 && OFF.equals(how)) return "";
    StringBuilder b = new StringBuilder("==相机==\n设置 ").append(REAL.equals(how) ? "真实" : PICTURE.equals(how) ? "图片代替" : "关");
    if (gave == 0) return b.append("；这次开机没给虚拟机相机\n").toString();
    Stats s = stats;
    int none = 0, black = 0;
    for (int i = 0; i < WHY.length; i++) {
      if (i < UNSEEN) none += s.none.get(i);
      else black += s.none.get(i);
    }
    b.append("；给了").append(gave == BACK ? "后置" : gave == FRONT ? "前置" : "前后两个").append(s.listed ? "，驱动来问过" : "，驱动没来问过")
        .append("；虚拟机里打开 ").append(s.cams).append(" 次，开始 ").append(s.starts).append(" 次，停 ").append(s.stops).append(" 次");
    if (s.starts > 0) b.append("，最近一次开始在 ").append(ago(s.startAt)).append(asked ? "，还在要画面" : "，现在没在要");
    b.append("\n画面 ").append(s.phone + s.picture + none + black).append(" 帧：手机的 ").append(s.phone).append("，图片 ").append(s.picture)
        .append("，灰的 ").append(none).append(whys(s, 0, UNSEEN)).append("，黑的 ").append(black).append(whys(s, UNSEEN, WHY.length));
    if (s.wrong + s.unsent > 0) b.append("；没给成：问得不对 ").append(s.wrong).append("，没送出 ").append(s.unsent);
    b.append("；RGBA ").append(s.rgba).append("，YUV ").append(s.yuv);
    if (s.w > 0) b.append("，最后一次 ").append(s.w).append('x').append(s.h);
    if (s.bright >= 0) b.append("，亮度 ").append(s.bright).append("（0 黑，9 白）");
    b.append("\n手机相机：权限").append(phone.allowed() ? "有" : "没有").append("，去开 ").append(s.tries).append(" 次，打开 ").append(s.opened).append(" 次，配好 ")
        .append(s.ready).append(" 次");
    if (s.images > 0) {
      b.append("，第一张用了 ").append(s.first).append(" 毫秒，收到 ").append(s.images).append(" 张 ").append(s.imageW).append('x').append(s.imageH).append("（行距 ")
          .append(s.yStride).append('/').append(s.uvStride).append('/').append(s.uvStep).append("），最后一张在 ").append(ago(s.lastAt));
    } else if (s.tries > 0) b.append("，一张都没收到");
    if (s.bad > 0) b.append("，拍坏 ").append(s.bad).append(" 张");
    if (s.why != null) {
      b.append("；最近的失败：").append(s.why);
      if (s.code != 0) b.append("（码 ").append(s.code).append('）');
    }
    String g = gfx == null ? "" : gfx.replace('\n', ' ').trim();
    b.append("\n渲染器：").append(g.isEmpty() ? "没有相机的统计" : g.length() > 160 ? g.substring(0, 160) + "…" : g);
    return b.append('\n').toString();
  }

  private static String ago(long t) {
    return Math.max(0, SystemClock.elapsedRealtime() - t) / 1000 + " 秒前";
  }

  /** 「（没允许 3，还没有画面 2）」；一个都没有是空的 */
  private static String whys(Stats s, int from, int to) {
    StringBuilder b = new StringBuilder();
    for (int i = from; i < to; i++) {
      if (s.none.get(i) > 0) b.append(b.length() == 0 ? "（" : "，").append(WHY[i]).append(' ').append(s.none.get(i));
    }
    return b.length() == 0 ? "" : b.append('）').toString();
  }

  // ---- 给界面看 ----

  /** 现在该再问一次手机的相机权限：每次开机只有第一个来问的得到 true，不会反复弹。界面在前台时才调 */
  boolean takeAsk() {
    if (!denied || begged) return false;
    return begged = true;
  }

  /** 现在在给什么；空的 = 没在给 */
  String now() {
    return now;
  }

  /** 正在把手机镜头的画面给它（图片代替不算） */
  boolean real() {
    return real;
  }

  /** 虚拟机里有 App 正开着相机（给没给另说） */
  boolean asked() {
    return asked;
  }

  /** 给不了手机的相机的原因；null = 没有这回事 */
  String problem() {
    return problem;
  }
}
