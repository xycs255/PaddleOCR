package com.xycs.vmbench;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 虚拟机里的相机：每台自己选，默认关（虚拟机里没有相机）。可以给手机真的相机，也可以用一张图片代替。
 *
 * <p>安卓 14 起的虚拟机镜像里，模拟器的相机驱动（ranchu）一句一句地向主机要：有哪些、开始、来一帧、停。每句都一定要答，
 * 一秒答不上它会自己退出；所以手机的相机还没开好、开不了的时候给黑的，不让它等。只有虚拟机里真的有 App 开着相机时才开手机的相机。
 *
 * <p>全部在 {@link Phone#post} 的那个线程里做，界面只读几个 volatile。协议见 android/gfx/vmgfx.h，单测见 CamHubTest。
 */
final class CamHub {
  static final String OFF = DevHub.OFF, REAL = DevHub.REAL, PICTURE = "picture";
  static final int BACK = 1, FRONT = 2;

  /** 给虚拟机的尺寸，和官方模拟器一样。没有 1080p：一帧要在虚拟机里来回搬 8 MB，会拖慢画面 */
  static final String SIZES = "640x480,352x288,320x240,176x144,1280x720,1280x960";
  private static final int YUV420 = 0x32315559, RGB32 = 0x34424752;  // V4L2 的 YU12、RGB4（安卓的 RGBA）
  /** 手机的相机打不开时隔多久再试（被别的 App 占着，用完就好了） */
  static final long RETRY_MS = 3000;

  /** 一张 YUV 4:2:0 的画面，平面都是 direct 的；顺时针转 rotate 度再给。fit = 整张看得见、四周留黑，不然铺满 */
  static final class Pic {
    ByteBuffer y, u, v;
    int w, h, yStride, uvStride, uvStep, rotate;
    boolean fit;
  }

  interface Use {
    boolean with(Pic p);
  }

  /** 手机这一端（单测里是假的）。open、close 都马上返回，没开成用 {@link #failed} 说（带上 open 给的 turn：第几次开） */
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

  /** 虚拟机里现在横着没有 */
  interface Turned {
    boolean landscape();
  }

  private final Phone phone;
  private final Out out;
  private final Turned turned;
  private final Runnable changed;

  private VmConfig vm;
  private boolean visible = true;
  /** 驱动打开的相机：连接 → 是不是前置的 */
  private final Map<Integer, Boolean> open = new HashMap<>();
  /** 正在要画面的连接，后开的在后面。手机的相机一次只能开一个，给最后那个 */
  private final List<Integer> live = new ArrayList<>();
  /** 手机的相机：0 没开，不然是 BACK / FRONT；turn = 第几次开；failed = 这次没开成，过一会儿再试 */
  private int using, turn;
  private boolean failed;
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

  CamHub(Phone phone, Out out, Turned turned, Runnable changed) {
    this.phone = phone;
    this.out = out;
    this.turned = turned;
    this.changed = changed;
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

  /** 要开机了。l = 0：这次没有相机 */
  void start(VmConfig c, int l) {
    lens = l;
    ready = false;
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
      failed = false;
      update();
    }, 0);
  }

  /** App 的界面看得见没有（小窗也算）。看不见时手机不许开着相机，先给黑的，回来接着给 */
  void visible(boolean v) {
    if (lens == 0) {
      visible = v;
      return;
    }
    phone.post(() -> {
      visible = v;
      failed = false;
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
    failed = false;
    update();
    vm = null;
  }

  private void heard(int id, int what, String t) {
    if (what == DevHub.OPEN) {
      if (t.startsWith("camera:name=")) open.put(id, t.endsWith("=front"));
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
      ready = true;
      changed.run();
      return;
    }
    // 先答再动手机的相机：开和关都可能要几百毫秒
    say(id, t.equals("connect") || t.equals("start") || t.equals("stop") || t.equals("disconnect") ? "ok" : "ko:what");
    if (t.equals("start") && open.containsKey(id)) {
      live.remove((Integer) id);
      live.add(id);
      failed = false;
      update();
    } else if (t.equals("stop")) stop(id);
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
      return false;
    }
    if (w < 16 || h < 16 || w > 4096 || h > 4096 || at < 0 || pix != YUV420 && pix != RGB32) return false;
    final int fw = w, fh = h;
    final long off = at;
    final boolean rgba = pix == RGB32;
    boolean front = Boolean.TRUE.equals(open.get(id));
    int guest = turned.landscape() ? 90 : 0;
    String how = vm == null || !live.contains(id) ? OFF : vm.camera;
    if (PICTURE.equals(how)) {
      if (still == null) still = CamPicture.load(vm.dir);
      still.rotate = front ? turn(-90 - guest) : turn(guest - 90);
      return out.frame(id, off, fw, fh, rgba, still);
    }
    // 虚拟机里的相机说自己装歪了 90 度（和多数手机一样），那边的 App 会照着转回去：这里先反着转
    if (REAL.equals(how) && using != 0 && live.get(live.size() - 1) == id) {
      boolean[] ok = new boolean[1];
      if (phone.latest(p -> {
        p.rotate = front ? turn(p.rotate - 90 - guest) : turn(p.rotate - 90 + guest);
        return ok[0] = out.frame(id, off, fw, fh, rgba, p);
      })) {
        if (trouble != null) {
          trouble = null;
          update();
        }
        return ok[0];
      }
    }
    return out.frame(id, off, fw, fh, rgba, null);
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
    if (l == 0) trouble = null;
    else if (!phone.allowed()) {
      l = 0;
      trouble = "手机没允许这个 App 用相机";
    } else if ((phone.lenses() & l) == 0) {
      l = 0;
      trouble = front ? "这部手机没有前置相机" : "这部手机没有后置相机";
    } else if (failed) {
      l = 0;
      if (visible) phone.post(again, RETRY_MS);
    }
    if (!visible) l = 0;
    if (l != using) {
      if (using != 0) phone.close();
      using = l;
      if (l != 0) phone.open(front, ++turn);
    }
    problem = trouble;
    asked = !live.isEmpty();
    real = using != 0 && trouble == null;
    now = using != 0 && trouble == null ? (front ? "前置相机" : "后置相机") : asked && vm != null && PICTURE.equals(vm.camera) ? "图片代替相机" : "";
    changed.run();
  }

  private void retry() {
    failed = false;
    update();
  }

  /** 手机的相机没开成，或者开着时被拿走了。why 给人看 */
  void failed(int which, String why) {
    phone.post(() -> {
      if (using == 0 || which != turn) return;  // 已经不要它了
      failed = true;
      trouble = why;
      update();
    }, 0);
  }

  // ---- 给界面看 ----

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
