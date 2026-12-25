package com.xycs.vmbench;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import java.util.Collections;

/**
 * {@link CamHub} 的手机这一端：安卓的相机。
 *
 * <p>两个线程，第一次有事时才建：一个答虚拟机的话、搬画面，一个开关相机、收新的一帧。开相机要几百毫秒，虚拟机那边等不了那么久。
 */
final class PhoneCamera implements CamHub.Phone {
  /** 手机相机出的尺寸：给虚拟机的最大就是 1280×960，再大的只是白搬 */
  private static final int W = 1280, H = 960;
  private static final int FPS = 30;

  private final Context ctx;
  private CamHub hub;
  private Handler h, io;
  private volatile Shot shot;
  private int lenses = -1;

  PhoneCamera(Context c) {
    ctx = c;
  }

  void attach(CamHub c) {
    hub = c;
  }

  private synchronized Handler handler() {
    if (h == null) h = thread("vm-camera");
    return h;
  }

  private synchronized Handler io() {
    if (io == null) io = thread("vm-camera-io");
    return io;
  }

  private static Handler thread(String name) {
    HandlerThread t = new HandlerThread(name, Process.THREAD_PRIORITY_DISPLAY);
    t.setDaemon(true);
    t.start();
    return new Handler(t.getLooper());
  }

  private CameraManager manager() {
    return ctx.getSystemService(CameraManager.class);
  }

  static boolean allowed(Context c) {
    return c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
  }

  @Override
  public boolean allowed() {
    return allowed(ctx);
  }

  @Override
  public synchronized int lenses() {
    if (lenses > 0) return lenses;  // 一个都没有时每次再看：刚开机的手机可能还没准备好
    lenses = (find(manager(), false) != null ? CamHub.BACK : 0) | (find(manager(), true) != null ? CamHub.FRONT : 0);
    return lenses;
  }

  /** 第一个朝这边的，就是手机自己的相机默认用的那个 */
  private static String find(CameraManager m, boolean front) {
    if (m == null) return null;
    try {
      for (String id : m.getCameraIdList()) {
        Integer f = m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
        if (f != null && f == (front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK)) return id;
      }
    } catch (CameraAccessException | RuntimeException ignored) {  // 相机服务出错，当作没有
    }
    return null;
  }

  @Override
  public void open(boolean front, int turn) {
    Shot s = new Shot(front, turn);
    shot = s;
    io().post(s::open);
  }

  @Override
  public void close() {
    Shot s = shot;
    shot = null;
    if (s != null) io().post(s::close);
  }

  @Override
  public boolean latest(CamHub.Use u) {
    Shot s = shot;
    return s != null && s.with(u);
  }

  /** 够给虚拟机用的里面最小的：先要 4:3 的（相机的整个画面），没有就要别的 */
  static Size pick(Size[] all) {
    Size best = null;
    long score = Long.MAX_VALUE;
    for (Size s : all == null ? new Size[0] : all) {
      long w = s.getWidth(), k = s.getHeight();
      if (w > 4096 || k > 4096 || w < 2 || k < 2) continue;
      long x = w * k;
      if (w < W || k < H) x = 1L << 40 | (1L << 30) - x;  // 都不够大：要最大的
      else if (w * 3 != k * 4) x |= 1L << 35;
      if (x < score) {
        score = x;
        best = s;
      }
    }
    return best;
  }

  /** 最快到 30 帧；同样的里面要最慢的那头低的，暗的地方画面才不会太黑 */
  static Range<Integer> fps(Range<Integer>[] all) {
    Range<Integer> best = null;
    for (Range<Integer> r : all == null ? (Range<Integer>[]) new Range<?>[0] : all) {
      if (best == null || better(r, best)) best = r;
    }
    return best;
  }

  private static boolean better(Range<Integer> a, Range<Integer> b) {
    int x = Math.abs(a.getUpper() - FPS), y = Math.abs(b.getUpper() - FPS);
    return x != y ? x < y : a.getLower() < b.getLower();
  }

  /** 开一次相机。除了 {@link #with} 都在 io 线程里 */
  private final class Shot extends CameraDevice.StateCallback implements ImageReader.OnImageAvailableListener {
    final boolean front;
    final int turn;
    private boolean dead;
    private int sensor;
    private CameraDevice dev;
    private ImageReader reader;
    private Image last;
    private final CamHub.Pic pic = new CamHub.Pic();

    Shot(boolean front, int turn) {
      this.front = front;
      this.turn = turn;
    }

    void open() {
      if (dead) return;
      CameraManager m = manager();
      String id = find(m, front);
      if (id == null) {
        fail("手机的相机现在用不了");
        return;
      }
      try {
        CameraCharacteristics c = m.getCameraCharacteristics(id);
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size s = pick(map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888));
        Integer o = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        if (s == null) {
          fail("手机的相机给不了画面");
          return;
        }
        sensor = o == null ? 90 : o;
        reader = ImageReader.newInstance(s.getWidth(), s.getHeight(), ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(this, io());
        m.openCamera(id, this, io());
      } catch (CameraAccessException e) {
        fail(say(e.getReason()));
      } catch (SecurityException e) {
        fail("手机没允许这个 App 用相机");
      } catch (RuntimeException e) {
        fail("手机的相机打不开");
      }
    }

    @Override
    public void onOpened(CameraDevice d) {
      if (dead) {
        d.close();
        return;
      }
      dev = d;
      try {
        d.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
          @Override
          public void onConfigured(CameraCaptureSession s) {
            if (dead) return;
            try {
              CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
              b.addTarget(reader.getSurface());
              CameraCharacteristics c = manager().getCameraCharacteristics(d.getId());
              Range<Integer> f = fps(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
              if (f != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, f);
              int[] af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
              for (int a : af == null ? new int[0] : af) {
                if (a == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) b.set(CaptureRequest.CONTROL_AF_MODE, a);
              }
              s.setRepeatingRequest(b.build(), null, io());
            } catch (CameraAccessException e) {
              fail(say(e.getReason()));
            } catch (RuntimeException e) {
              fail("手机的相机打不开");
            }
          }

          @Override
          public void onConfigureFailed(CameraCaptureSession s) {
            fail("手机的相机打不开");
          }
        }, io());
      } catch (CameraAccessException e) {
        fail(say(e.getReason()));
      } catch (RuntimeException e) {
        fail("手机的相机打不开");
      }
    }

    @Override
    public void onDisconnected(CameraDevice d) {
      d.close();
      fail(say(CameraAccessException.CAMERA_IN_USE));
    }

    @Override
    public void onError(CameraDevice d, int error) {
      d.close();
      fail(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE ? say(CameraAccessException.CAMERA_IN_USE)
          : error == ERROR_CAMERA_DISABLED ? say(CameraAccessException.CAMERA_DISABLED) : "手机的相机出错了");
    }

    private void fail(String why) {
      if (!dead) hub.failed(turn, why);  // 收到后它会叫 close()
    }

    @Override
    public void onImageAvailable(ImageReader r) {
      synchronized (this) {
        if (dead) return;
        Image i;
        try {
          i = r.acquireLatestImage();
        } catch (IllegalStateException e) {  // 刚关
          return;
        }
        if (i == null) return;
        if (last != null) last.close();
        last = i;
      }
    }

    /** 在答虚拟机的线程里：搬的时候这一帧不能被换掉 */
    synchronized boolean with(CamHub.Use u) {
      if (dead || last == null) return false;
      Image.Plane[] p = last.getPlanes();
      pic.y = p[0].getBuffer();
      pic.u = p[1].getBuffer();
      pic.v = p[2].getBuffer();
      pic.w = last.getWidth();
      pic.h = last.getHeight();
      pic.yStride = p[0].getRowStride();
      pic.uvStride = p[1].getRowStride();
      pic.uvStep = p[1].getPixelStride();
      pic.rotate = CamHub.turn(front ? sensor + phoneTurn() : sensor - phoneTurn());
      return u.with(pic);
    }

    void close() {
      synchronized (this) {
        dead = true;
        if (last != null) last.close();
        last = null;
      }
      if (dev != null) dev.close();
      if (reader != null) reader.close();
      dev = null;
      reader = null;
    }
  }

  private static String say(int reason) {
    return reason == CameraAccessException.CAMERA_IN_USE || reason == CameraAccessException.MAX_CAMERAS_IN_USE ? "手机的相机正被别的 App 用着"
        : reason == CameraAccessException.CAMERA_DISABLED ? "手机现在不许用相机" : "手机的相机打不开";
  }

  private long turnedAt = Long.MIN_VALUE / 2;
  private int turned;

  /** 手机的屏幕现在转了多少度。每帧都问太勤，隔一会儿看一次（只在答虚拟机的线程里） */
  private int phoneTurn() {
    long t = SystemClock.elapsedRealtime();
    if (t - turnedAt > 250) {
      turnedAt = t;
      DisplayManager m = ctx.getSystemService(DisplayManager.class);
      Display d = m == null ? null : m.getDisplay(Display.DEFAULT_DISPLAY);
      turned = d == null ? 0 : d.getRotation() * 90;
    }
    return turned;
  }

  @Override
  public void post(Runnable r, long delayMs) {
    handler().postDelayed(r, delayMs);
  }

  @Override
  public void cancel(Runnable r) {
    handler().removeCallbacks(r);
  }
}
