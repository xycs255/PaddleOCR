package com.xycs.vmbench;

import android.content.Context;
import android.os.Build;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Iterator;

/**
 * 虚拟机的屏幕：按客户机画面的宽高比摆放的 SurfaceView。surface 交给 gfxstream 渲染器
 * （{@link VmGfx#setSurface}），客户机 SurfaceFlinger 每 post 一帧，渲染器就用手机 GPU 直接画上来。
 *
 * <p>手指触摸换成 Linux 多点触控 B 协议的 evdev 事件（坐标缩放到 0..32767），经渲染器的连接送到
 * 虚拟机内核的 vmgfx-touch 触摸屏设备（bench/uml/patches/0004）。
 */
public final class VmScreen extends SurfaceView implements SurfaceHolder.Callback {
  private final int guestWidth, guestHeight;
  /** true = 画面页里的全屏画面（surface 缓冲固定成客户机尺寸、比例容差、边缘手势排除）；false = 缩略图 / 旧页面，行为不变 */
  private final boolean screenPage;

  // linux/input-event-codes.h
  static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3, SYN_REPORT = 0, BTN_TOUCH = 0x14a;
  public static final int KEY_BACK = 158, KEY_HOMEPAGE = 172, KEY_APPSELECT = 580, KEY_POWER = 116;
  public static final int KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115;
  private static final int ABS_MT_SLOT = 0x2f, ABS_MT_POSITION_X = 0x35, ABS_MT_POSITION_Y = 0x36,
      ABS_MT_TRACKING_ID = 0x39;
  private static final int SLOTS = 10, MAX = 32767;
  /** 不是 Linux 的事件：后面这一帧（到 SYN_REPORT 为止）是什么时候的，值是 CLOCK_MONOTONIC 微秒的低 32 位；渲染器换成多久以前，内核认 */
  static final int EV_AGE = 0xfffe;
  /** 渲染器一次最多收 512 个事件（vmgfx_input） */
  private static final int BATCH = 512;
  public static final String TOUCH_NOW_PREF = "touchNow", TOUCH_AGE_PREF = "touchAges";
  /** 这次开机的内核说过「input takes ages」。老内核不认识 EV_AGE，会把攒着的旧点全盖成现在的时刻，所以没说过就不能送 */
  static volatile boolean kernelTakesAges;
  private int[] ev = new int[3 * 64];
  private int nev;
  private int nextTrackingId;
  private int down;  // 正按着的手指数
  /** 虚拟机现在是横屏（ROTATION_90）：视图按横的比例摆，触摸换回竖的面板坐标 */
  private boolean land;

  public VmScreen(Context context, int guestWidth, int guestHeight) {
    this(context, guestWidth, guestHeight, false);
  }

  public VmScreen(Context context, int guestWidth, int guestHeight, boolean screenPage) {
    super(context);
    this.guestWidth = guestWidth;
    this.guestHeight = guestHeight;
    this.screenPage = screenPage;
    if (screenPage) {
      // surface 缓冲 = 客户机尺寸：渲染器 1:1 画，放大交给 SurfaceFlinger；旋转手机、视图变了缓冲也不变，surface 不重建
      getHolder().setFixedSize(guestWidth, guestHeight);
      if (Build.VERSION.SDK_INT >= 29) {
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateGestureExclusion(r - l, b - t));
      }
    }
    getHolder().addCallback(this);
  }

  /** 跟着虚拟机转（界面线程）。surface 换成横的缓冲，渲染器看窗口横竖来决定转不转画面；不重建视图 */
  public void setLandscape(boolean on) {
    if (land == on) return;
    land = on;
    if (screenPage) getHolder().setFixedSize(shownWidth(), shownHeight());
    requestLayout();
  }

  /** 画面现在显示出来的尺寸（虚拟机的全分辨率，横屏时宽高对调） */
  public int shownWidth() {
    return land ? guestHeight : guestWidth;
  }

  public int shownHeight() {
    return land ? guestWidth : guestHeight;
  }

  private Runnable fullReady;

  /**
   * 截图用：缩略图的 surface 只有缩略图那么大，先临时换成虚拟机的全分辨率，渲染器重画一帧后调 ready（界面线程）。
   * 画面页本来就是全分辨率，直接调。1 秒没换好也调（那就截到放大的缩略图，总比没有强）。用完调 {@link #endFullSize}。
   */
  void fullSize(Runnable ready) {
    android.graphics.Rect f = getHolder().getSurfaceFrame();
    if (screenPage || (f != null && f.width() == shownWidth() && f.height() == shownHeight())) {
      ready.run();
      return;
    }
    Runnable once = new Runnable() {
      @Override
      public void run() {
        if (fullReady != this) return;
        fullReady = null;
        ready.run();
      }
    };
    fullReady = once;
    getHolder().setFixedSize(shownWidth(), shownHeight());
    postDelayed(once, 1000);
  }

  void endFullSize() {
    if (!screenPage) getHolder().setSizeFromLayout();
  }

  /**
   * 放得下的最大尺寸，保持客户机的宽高比（GuestGeometry.fitView）。画面页里比例差 1.5% 以内就铺满（消除 dp 取整的 1px 黑边，
   * 最多 1.5% 的线性拉伸）；缩略图容差 0，行为和以前一样。这个尺寸就是画面矩形本身，触摸按它归一化，所以映射是精确的。
   */
  @Override
  protected void onMeasure(int widthSpec, int heightSpec) {
    int[] s = GuestGeometry.fitView(
        MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec), shownWidth(), shownHeight(), screenPage ? 0.015 : 0.0);
    setMeasuredDimension(s[0], s[1]);
  }

  /**
   * 左右边缘各留一条 24dp 宽、最高 200dp 的「系统手势排除」带（系统每边只认 200dp，底部 home 手势不能排除）：
   * 画面中部从边上侧滑留给客户机（抽屉等），其余位置的侧滑仍是系统返回。
   */
  private void updateGestureExclusion(int w, int h) {
    if (Build.VERSION.SDK_INT < 29) return;
    if (w <= 0 || h <= 0) {
      setSystemGestureExclusionRects(java.util.Collections.<android.graphics.Rect>emptyList());
      return;
    }
    // 横屏时视图居中、两边是黑边，视图边缘不是屏幕边缘，排除带放在那里没有意义（真正的屏幕边缘继续走系统返回手势）
    android.view.View root = getRootView();
    if (root != null && root.getWidth() > w + 2) {
      setSystemGestureExclusionRects(java.util.Collections.<android.graphics.Rect>emptyList());
      return;
    }
    float d = getResources().getDisplayMetrics().density;
    int ew = Math.min(Math.round(24 * d), w / 4);
    int eh = Math.min(Math.round(200 * d), h);
    int top = (h - eh) / 2;
    setSystemGestureExclusionRects(java.util.Arrays.asList(
        new android.graphics.Rect(0, top, ew, top + eh),
        new android.graphics.Rect(w - ew, top, w, top + eh)));
  }

  private void add(int type, int code, int value) {
    if (nev * 3 + 3 > ev.length) ev = Arrays.copyOf(ev, ev.length * 2);
    ev[nev * 3] = type;
    ev[nev * 3 + 1] = code;
    ev[nev * 3 + 2] = value;
    nev++;
  }

  private void position(float px, float py) {
    // 视图 == 画面矩形（onMeasure 取的就是画面比例的最大尺寸），所以按视图宽高归一化就是客户机的绝对位置
    int[] t = GuestGeometry.panelTouch(px, py, getWidth(), getHeight(), land);
    add(EV_ABS, ABS_MT_POSITION_X, t[0]);
    add(EV_ABS, ABS_MT_POSITION_Y, t[1]);
  }

  /** 开发者选项「触摸不攒批」（{@link #TOUCH_NOW_PREF}），默认开。每次按下时读，改了马上生效 */
  private boolean touchNow() {
    return VmEngine.get(getContext()).store.prefs().getBoolean(TOUCH_NOW_PREF, true);
  }

  /** 开发者选项「触摸带上真实的时间」，默认开；内核、渲染器都认得才送。每次按下时读 */
  private boolean ages;

  private boolean takesAges() {
    return kernelTakesAges && VmGfx.canAges() && VmEngine.get(getContext()).store.prefs().getBoolean(TOUCH_AGE_PREF, true);
  }

  /** h 小于 0 = 这个事件自己的，不然是第 h 个历史采样的 */
  private void age(MotionEvent e, int h) {
    if (!ages) return;
    long us = Build.VERSION.SDK_INT >= 34 ? (h < 0 ? e.getEventTimeNanos() : e.getHistoricalEventTimeNanos(h)) / 1000
        : (h < 0 ? e.getEventTime() : e.getHistoricalEventTime(h)) * 1000;
    add(EV_AGE, 0, (int) us);
  }

  /** 触摸事件在界面线程里只拼出 evdev 事件，交给 {@link Sender} 的线程送进虚拟机：送出去时 JNI 可能阻塞，不能占着界面线程 */
  @Override
  public boolean onTouchEvent(MotionEvent e) {
    nev = 0;
    int action = e.getActionMasked();
    // 点一到就送，不等攒到手机的下一个 vsync：虚拟机里还要再等一次它自己的 vsync，两次对不齐，最多白等一帧
    if (action == MotionEvent.ACTION_DOWN && touchNow()) requestUnbufferedDispatch(e);
    if (action == MotionEvent.ACTION_DOWN) {
      ages = takesAges();
      VmEngine e1 = VmEngine.get(getContext());
      e1.slideTest.touched();
      SlideWatch.down(e1, getDisplay(), false);
    }
    int index = e.getActionIndex();
    boolean move = false;
    switch (action) {
      case MotionEvent.ACTION_DOWN:
      case MotionEvent.ACTION_POINTER_DOWN: {
        int slot = e.getPointerId(index);
        if (slot >= SLOTS) return true;
        age(e, -1);
        add(EV_ABS, ABS_MT_SLOT, slot);
        add(EV_ABS, ABS_MT_TRACKING_ID, nextTrackingId++ & 0xffff);
        position(e.getX(index), e.getY(index));
        if (down++ == 0) add(EV_KEY, BTN_TOUCH, 1);
        break;
      }
      case MotionEvent.ACTION_MOVE: {
        // 内核不认时刻时只送各手指当前的位置、一次 SYN_REPORT：evdev 的写入不带时间戳，客户机内核在收到时才盖章，
        // 把系统攒下的历史采样一口气写进去，客户机看到的是一串时间相同的点（不会更密，还会搅乱速度估计），所以那时不送历史采样
        move = true;
        for (int h = ages ? 0 : e.getHistorySize(); h <= e.getHistorySize(); h++) {
          boolean now = h == e.getHistorySize();
          if (nev + 2 + 3 * SLOTS > BATCH) {  // 装不下这一帧了：前面的先送
            Sender.post(Arrays.copyOf(ev, nev * 3), nev, true);
            nev = 0;
          }
          age(e, now ? -1 : h);
          for (int i = 0; i < e.getPointerCount(); i++) {
            int slot = e.getPointerId(i);
            if (slot >= SLOTS) continue;
            add(EV_ABS, ABS_MT_SLOT, slot);
            position(now ? e.getX(i) : e.getHistoricalX(i, h), now ? e.getY(i) : e.getHistoricalY(i, h));
          }
          add(EV_SYN, SYN_REPORT, 0);
        }
        break;
      }
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_POINTER_UP: {
        int slot = e.getPointerId(index);
        if (slot >= SLOTS) return true;
        age(e, -1);
        add(EV_ABS, ABS_MT_SLOT, slot);
        add(EV_ABS, ABS_MT_TRACKING_ID, -1);
        if (--down <= 0) {
          down = 0;
          add(EV_KEY, BTN_TOUCH, 0);
        }
        break;
      }
      case MotionEvent.ACTION_CANCEL:
        age(e, -1);
        for (int slot = 0; slot < SLOTS; slot++) {
          add(EV_ABS, ABS_MT_SLOT, slot);
          add(EV_ABS, ABS_MT_TRACKING_ID, -1);
        }
        add(EV_KEY, BTN_TOUCH, 0);
        down = 0;
        break;
      default:
        return true;
    }
    if (!move) add(EV_SYN, SYN_REPORT, 0);
    Sender.post(Arrays.copyOf(ev, nev * 3), nev, move);
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) SlideWatch.up(VmEngine.get(getContext()), getDisplay());
    return true;
  }

  /**
   * 送事件的线程：一个有上限的队列。排队的 MOVE 太多（客户机或渲染器那头慢）就丢最旧的 MOVE
   * （每个 MOVE 批次带的都是各手指的绝对位置，丢了只是轨迹稀一点）；DOWN / UP / CANCEL 和按键永远不丢，顺序不变。
   * 线程用到才起，闲了 20 秒自己退出，不跟着虚拟机的生死走：虚拟机没连上时 {@link VmGfx#input} 直接返回 false。
   */
  private static final class Sender implements Runnable {
    private static final int MAX_QUEUE = 64, HARD_MAX = 4096;
    private static final Sender I = new Sender();
    private final ArrayDeque<Item> q = new ArrayDeque<>();
    private Thread th;

    private static final class Item {
      final int[] ev;
      final int n;
      final boolean droppable;

      Item(int[] ev, int n, boolean droppable) {
        this.ev = ev;
        this.n = n;
        this.droppable = droppable;
      }
    }

    static void post(int[] ev, int n, boolean droppable) {
      I.add(new Item(ev, n, droppable));
    }

    static void flush() {
      synchronized (I) {
        I.q.clear();
      }
    }

    private synchronized void add(Item it) {
      if (q.size() >= MAX_QUEUE) {
        // 从最旧的开始丢 MOVE，直到不满
        for (Iterator<Item> i = q.iterator(); i.hasNext() && q.size() >= MAX_QUEUE; ) {
          if (i.next().droppable) i.remove();
        }
        if (q.size() >= MAX_QUEUE && it.droppable) return;  // 满的都是不能丢的：新的 MOVE 不要了
        if (q.size() >= HARD_MAX) return;
      }
      q.addLast(it);
      if (th == null) {
        th = new Thread(this, "vm-input");
        th.setDaemon(true);
        th.start();
      }
      notify();
    }

    @Override
    public void run() {
      try {
        loop();
      } finally {
        synchronized (this) {
          if (th == Thread.currentThread()) th = null;  // 不管怎么退出，下次 add 都能重新起线程
        }
      }
    }

    private void loop() {
      while (true) {
        Item it;
        synchronized (this) {
          long until = System.nanoTime() + 20_000_000_000L;
          while (q.isEmpty()) {
            long left = (until - System.nanoTime()) / 1_000_000L;
            if (left <= 0) {
              th = null;
              return;
            }
            try {
              wait(left);
            } catch (InterruptedException e) {
              th = null;
              return;
            }
          }
          it = q.pollFirst();
        }
        try {
          VmGfx.input(it.ev, it.n);
        } catch (Throwable ignored) {  // Error 也不能让送事件的线程悄悄死掉
        }
      }
    }
  }

  private static int synthTrackingId = 0x8000;

  /**
   * App 自己合成一个手指（测流畅度的自动滑动，v47）：phase 0 按下、1 移动、2 抬起；x、y 是 0..1 的屏幕比例。
   * 用最后一个槽位，和真手指（从槽位 0 开始）分开。
   */
  static void synthTouch(int phase, float x, float y) {
    int[] k = synthEvents(phase, x, y);
    VmGfx.input(k, k.length / 3);
  }

  /** 同上，再等虚拟机的下一帧交给手机，见 {@link VmGfx#inputProbe}；画面要先静了 60 毫秒。会等，别在界面线程调 */
  static long probeTouch(int phase, float x, float y) {
    int[] k = synthEvents(phase, x, y);
    return VmGfx.inputProbe(k, k.length / 3, 60, 1000);
  }

  private static int[] synthEvents(int phase, float x, float y) {
    int slot = SLOTS - 1;
    int[] k = new int[3 * 8];
    int n = 0;
    k[n * 3] = EV_ABS; k[n * 3 + 1] = ABS_MT_SLOT; k[n * 3 + 2] = slot; n++;
    if (phase == 0) {
      k[n * 3] = EV_ABS; k[n * 3 + 1] = ABS_MT_TRACKING_ID; k[n * 3 + 2] = synthTrackingId++ & 0xffff; n++;
    }
    if (phase == 2) {
      k[n * 3] = EV_ABS; k[n * 3 + 1] = ABS_MT_TRACKING_ID; k[n * 3 + 2] = -1; n++;
      k[n * 3] = EV_KEY; k[n * 3 + 1] = BTN_TOUCH; k[n * 3 + 2] = 0; n++;
    } else {
      k[n * 3] = EV_ABS; k[n * 3 + 1] = ABS_MT_POSITION_X; k[n * 3 + 2] = Math.round(Math.max(0f, Math.min(1f, x)) * MAX); n++;
      k[n * 3] = EV_ABS; k[n * 3 + 1] = ABS_MT_POSITION_Y; k[n * 3 + 2] = Math.round(Math.max(0f, Math.min(1f, y)) * MAX); n++;
      if (phase == 0) { k[n * 3] = EV_KEY; k[n * 3 + 1] = BTN_TOUCH; k[n * 3 + 2] = 1; n++; }
    }
    k[n * 3] = EV_SYN; k[n * 3 + 1] = SYN_REPORT; k[n * 3 + 2] = 0; n++;
    return Arrays.copyOf(k, n * 3);
  }

  /** 按一下虚拟机的按键（返回、主页、最近任务、电源）。 */
  public static void pressKey(int code) {
    SlideWatch.key();
    int[] k = {EV_KEY, code, 1, EV_SYN, SYN_REPORT, 0, EV_KEY, code, 0, EV_SYN, SYN_REPORT, 0};
    Sender.post(k, 4, false);
  }

  /** 按下或松开一个键（手机的音量键直接转给虚拟机，见 AndroidVmActivity.dispatchKeyEvent）。 */
  public static void key(int code, boolean down) {
    SlideWatch.key();
    int[] k = {EV_KEY, code, down ? 1 : 0, EV_SYN, SYN_REPORT, 0};
    Sender.post(k, 2, false);
  }

  /** 虚拟机停了：还在排队的触摸和按键不要了（下一次开机不该收到上一次的手势） */
  static void flushInput() {
    Sender.flush();
  }

  @Override
  public void surfaceCreated(SurfaceHolder holder) {}

  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    VmGfx.setSurface(holder.getSurface(), width, height);
    hintFrameRate(holder.getSurface());
    if (fullReady != null && width == shownWidth() && height == shownHeight()) post(fullReady);
  }

  private static String lastHint;

  /** 新一次开机：日志清了，下一次 surfaceChanged 要再记一行帧率提示 */
  static void resetHint() {
    lastHint = null;
  }

  /** 缩成小窗了：不为这么小的画面要高刷新率 */
  private boolean small;

  /** 想要的刷新率变了、进出小窗：再说一次 */
  void hintAgain(boolean small) {
    this.small = small;
    if (getHolder().getSurface() != null) hintFrameRate(getHolder().getSurface());
  }

  /** 画面页上是想要的（不是虚拟机现在的：说了 60 手机就可能降到 60，虚拟机再也升不回去）；缩略图和小窗最多 60 */
  private float wantHz() {
    VmEngine e = VmEngine.get(getContext());
    int hz = e.guestVsyncHz(), want = e.refresh.hint();
    return !screenPage || small ? Math.min(hz, RefreshRate.BASE) : want > 0 ? want : hz;
  }

  /**
   * 告诉系统这个画面是定频的 N 帧/秒（N 见 {@link #wantHz}），让合成服务按整数倍选屏幕刷新率，
   * 不要让它根据不规则的送图间隔来回跳（渲染器 swapInterval 0，送图时刻不齐）。API 30 起有，31 起能限定「只在无缝切换时才换」。
   */
  private void hintFrameRate(Surface s) {
    float hz = wantHz();
    String msg;
    try {
      if (s == null || !s.isValid()) {
        return;
      } else if (Build.VERSION.SDK_INT >= 31) {
        s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
        msg = "告诉系统这个画面是 " + (int) hz + " 帧/秒（定频，只在无缝时才换刷新率）";
      } else if (Build.VERSION.SDK_INT >= 30) {
        s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
        msg = "告诉系统这个画面是 " + (int) hz + " 帧/秒（定频）";
      } else {
        msg = "没设：系统太旧（API " + Build.VERSION.SDK_INT + " < 30）";
      }
    } catch (Throwable t) {
      msg = "没设：" + t;
    }
    // 换了尺寸 surfaceChanged 会再来，同一句只记一次
    if (!msg.equals(lastHint)) {
      lastHint = msg;
      VmEngine.get(getContext()).note("帧率提示：" + msg);
    }
  }

  @Override
  public void surfaceDestroyed(SurfaceHolder holder) {
    // 没有显示窗口渲染器就不画帧，录不到东西：先停录屏并保存（切到后台、关掉小窗、息屏）
    if (screenPage) VmRecorder.stopActive("画面关了");
    // 返回之前渲染器必须已经放开这个 surface
    VmGfx.releaseSurface(holder.getSurface());
  }
}
