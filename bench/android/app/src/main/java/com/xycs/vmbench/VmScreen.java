package com.xycs.vmbench;

import android.content.Context;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/**
 * 虚拟机的屏幕：按客户机画面的宽高比摆放的 SurfaceView。surface 交给 gfxstream 渲染器
 * （{@link VmGfx#setSurface}），客户机 SurfaceFlinger 每 post 一帧，渲染器就用手机 GPU 直接画上来。
 *
 * <p>手指触摸换成 Linux 多点触控 B 协议的 evdev 事件（坐标缩放到 0..32767），经渲染器的连接送到
 * 虚拟机内核的 vmgfx-touch 触摸屏设备（bench/uml/patches/0004）。
 */
public final class VmScreen extends SurfaceView implements SurfaceHolder.Callback {
  private final int guestWidth, guestHeight;

  // linux/input-event-codes.h
  static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3, SYN_REPORT = 0, BTN_TOUCH = 0x14a;
  public static final int KEY_BACK = 158, KEY_HOMEPAGE = 172, KEY_APPSELECT = 580, KEY_POWER = 116;
  public static final int KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115;
  private static final int ABS_MT_SLOT = 0x2f, ABS_MT_POSITION_X = 0x35, ABS_MT_POSITION_Y = 0x36,
      ABS_MT_TRACKING_ID = 0x39;
  private static final int SLOTS = 10, MAX = 32767;
  private final int[] ev = new int[3 * 128];
  private int nev;
  private int nextTrackingId;
  private int down;  // 正按着的手指数

  public VmScreen(Context context, int guestWidth, int guestHeight) {
    super(context);
    this.guestWidth = guestWidth;
    this.guestHeight = guestHeight;
    getHolder().addCallback(this);
  }

  @Override
  protected void onMeasure(int widthSpec, int heightSpec) {
    int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
    // 放得下的最大尺寸，保持客户机的宽高比
    if ((long) w * guestHeight > (long) h * guestWidth) w = (int) ((long) h * guestWidth / guestHeight);
    else h = (int) ((long) w * guestHeight / guestWidth);
    setMeasuredDimension(w, h);
  }

  private void add(int type, int code, int value) {
    if (nev >= ev.length / 3) return;
    ev[nev * 3] = type;
    ev[nev * 3 + 1] = code;
    ev[nev * 3 + 2] = value;
    nev++;
  }

  private void position(MotionEvent e, int index) {
    float x = e.getX(index) / Math.max(1, getWidth()), y = e.getY(index) / Math.max(1, getHeight());
    add(EV_ABS, ABS_MT_POSITION_X, Math.round(Math.max(0f, Math.min(1f, x)) * MAX));
    add(EV_ABS, ABS_MT_POSITION_Y, Math.round(Math.max(0f, Math.min(1f, y)) * MAX));
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    nev = 0;
    int action = e.getActionMasked();
    int index = e.getActionIndex();
    switch (action) {
      case MotionEvent.ACTION_DOWN:
      case MotionEvent.ACTION_POINTER_DOWN: {
        int slot = e.getPointerId(index);
        if (slot >= SLOTS) return true;
        add(EV_ABS, ABS_MT_SLOT, slot);
        add(EV_ABS, ABS_MT_TRACKING_ID, nextTrackingId++ & 0xffff);
        position(e, index);
        if (down++ == 0) add(EV_KEY, BTN_TOUCH, 1);
        break;
      }
      case MotionEvent.ACTION_MOVE:
        for (int i = 0; i < e.getPointerCount(); i++) {
          int slot = e.getPointerId(i);
          if (slot >= SLOTS) continue;
          add(EV_ABS, ABS_MT_SLOT, slot);
          position(e, i);
        }
        break;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_POINTER_UP: {
        int slot = e.getPointerId(index);
        if (slot >= SLOTS) return true;
        add(EV_ABS, ABS_MT_SLOT, slot);
        add(EV_ABS, ABS_MT_TRACKING_ID, -1);
        if (--down <= 0) {
          down = 0;
          add(EV_KEY, BTN_TOUCH, 0);
        }
        break;
      }
      case MotionEvent.ACTION_CANCEL:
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
    add(EV_SYN, SYN_REPORT, 0);
    VmGfx.input(ev, nev);
    return true;
  }

  private static int synthTrackingId = 0x8000;

  /**
   * App 自己合成一个手指（测流畅度的自动滑动，v47）：phase 0 按下、1 移动、2 抬起；x、y 是 0..1 的屏幕比例。
   * 用最后一个槽位，和真手指（从槽位 0 开始）分开。
   */
  static void synthTouch(int phase, float x, float y) {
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
    VmGfx.input(k, n);
  }

  /** 按一下虚拟机的按键（返回、主页、最近任务、电源）。 */
  public static void pressKey(int code) {
    int[] k = {EV_KEY, code, 1, EV_SYN, SYN_REPORT, 0, EV_KEY, code, 0, EV_SYN, SYN_REPORT, 0};
    VmGfx.input(k, 4);
  }

  /** 按下或松开一个键（手机的音量键直接转给虚拟机，见 AndroidVmActivity.dispatchKeyEvent）。 */
  public static void key(int code, boolean down) {
    int[] k = {EV_KEY, code, down ? 1 : 0, EV_SYN, SYN_REPORT, 0};
    VmGfx.input(k, 2);
  }

  @Override
  public void surfaceCreated(SurfaceHolder holder) {}

  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    VmGfx.setSurface(holder.getSurface(), width, height);
  }

  @Override
  public void surfaceDestroyed(SurfaceHolder holder) {
    // 返回之前渲染器必须已经放开这个 surface
    VmGfx.releaseSurface(holder.getSurface());
  }
}
