package com.xycs.vmbench;

import android.view.Surface;
import java.io.File;

/**
 * 虚拟机的「主机端 GPU」：gfxstream 渲染器（libvmgfx.so，android/gfx）在 App 进程里用手机自己的 GPU
 * 执行虚拟机发来的 OpenGL ES 指令。虚拟机内核的 goldfish_pipe 驱动连到这里的 unix socket。
 *
 * <p>渲染器每个 App 进程只起一次，之后每次启动虚拟机都连同一个 socket。
 */
final class VmGfx {
  private static native int run(String addr, int width, int height);

  private static native void stop();

  private static native void logFile(String path);

  private static native void setSurfaceNative(Surface surface, int width, int height);

  private static native int inputNative(int[] events, int count);

  private static native String statsNative();

  // 下面两个是后加的：libvmgfx.so 可能比界面旧（只重编了 App），没有它们时抛 UnsatisfiedLinkError，当作不支持
  private static native int capsNative();

  private static native long setRecordSurfaceNative(Surface surface, int width, int height);

  private static final int CAP_RECORD = 1, CAP_ROTATE = 2;

  private static Thread thread;
  private static String error;
  private static boolean loaded;
  // 当前的显示窗口：渲染器库可能还没加载，先记下，加载后再交过去
  private static Surface surface;
  private static int surfaceWidth, surfaceHeight;

  private static volatile String applied;
  /** 渲染器按这个尺寸起的（整个进程只起一次）；0 = 还没起 */
  static volatile int startedWidth, startedHeight;

  private VmGfx() {}

  /** 渲染器启动时用的附加特性；还没启动过返回 null */
  static String appliedFeatures() {
    return applied;
  }

  /**
   * 确保渲染器在 socket 上等连接，返回 socket 路径；这个 APK 里没有渲染器或启动失败时返回 null，
   * 原因见 {@link #error()}。
   */
  static synchronized String ensureStarted(File dir, File log, int width, int height, String features) {
    File sock = new File(dir, "vmgfx.sock");
    if (thread != null && thread.isAlive()) return sock.getPath();
    // 渲染器在第一次有虚拟机连上时读这个环境变量初始化，之后整个进程都不变
    try {
      android.system.Os.setenv("VMGFX_FEATURES", features, true);
      applied = features;
    } catch (Exception e) {
      applied = "";
    }
    try {
      System.loadLibrary("vmgfx");
      loaded = true;
      if (surface != null) setSurfaceNative(surface, surfaceWidth, surfaceHeight);
    } catch (Throwable t) {
      error = "没有图形渲染器（" + t.getMessage() + "）";
      return null;
    }
    logFile(log.getPath());
    sock.delete();
    startedWidth = width;
    startedHeight = height;
    thread = new Thread(() -> {
      int r = run(sock.getPath(), width, height);
      if (r != 0) error = "图形渲染器启动失败（" + r + "）";
    }, "vmgfx");
    thread.setDaemon(true);
    thread.start();
    // 等 socket 建好（bind 很快）
    for (int i = 0; i < 100 && !sock.exists() && thread.isAlive(); i++) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException ignored) {
      }
    }
    if (!sock.exists()) {
      if (error == null) error = "图形渲染器没建好 socket";
      return null;
    }
    error = null;
    return sock.getPath();
  }

  /** 设置显示窗口（null 表示断开；返回时渲染器已不再用旧窗口）。UI 线程调用。 */
  static synchronized void setSurface(Surface s, int width, int height) {
    surface = s;
    surfaceWidth = width;
    surfaceHeight = height;
    if (loaded) setSurfaceNative(s, width, height);
  }

  /** 画面窗口现在接着没有（详情页的 SurfaceView 在屏幕上）；测流畅度要它为真，不然渲染器没有地方送帧 */
  static synchronized boolean hasSurface() {
    return surface != null && loaded;
  }

  /** 只在当前用的还是这个 surface 时断开（换页时新画面可能已经先接上了） */
  static synchronized void releaseSurface(Surface s) {
    if (surface == s) setSurface(null, 0, 0);
  }

  private static int caps() {
    if (!loaded) return 0;
    try {
      return capsNative();
    } catch (UnsatisfiedLinkError e) {
      return 0;
    }
  }

  /** 渲染器会在横的窗口里把画面转正（老的库不会：那时不能让虚拟机转，画面会是歪的） */
  static boolean canRotate() {
    return (caps() & CAP_ROTATE) != 0;
  }

  static boolean canRecord() {
    return (caps() & CAP_RECORD) != 0;
  }

  /** 每一帧再画一份到编码器的 surface；返回它真实的尺寸 {宽, 高}（编码器可能改小）。接不上抛异常，消息能直接给人看 */
  static synchronized int[] startRecord(Surface s, int width, int height) throws java.io.IOException {
    if (!canRecord()) throw new java.io.IOException("这个安装包里的图形渲染器太旧，不支持录屏");
    if (surface == null) throw new java.io.IOException("画面没开着");
    long r = setRecordSurfaceNative(s, width, height);
    if (r <= 0) throw new java.io.IOException(r == -1 ? "渲染器还没起来" : "这台手机的图形驱动不支持边显示边录");
    return new int[] {(int) (r >>> 32), (int) r};
  }

  /** 停止往编码器画；返回时渲染器已不再用它的 surface。没在录也可以调 */
  static synchronized void stopRecord() {
    if (canRecord()) setRecordSurfaceNative(null, 0, 0);
  }

  /** 往虚拟机触摸屏送 count 个 evdev 事件（每个 3 个 int：type, code, value）。没连上时返回 false。 */
  static boolean input(int[] events, int count) {
    return loaded && count > 0 && inputNative(events, count) == 0;
  }

  /** 渲染器统计（opengles 收发量、往返时间），取一次清零一次。 */
  static String stats() {
    return loaded ? statsNative() : "（渲染器没加载）";
  }

  static String error() {
    return error;
  }
}
