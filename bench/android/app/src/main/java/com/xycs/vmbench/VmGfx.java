package com.xycs.vmbench;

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

  private static Thread thread;
  private static String error;

  private VmGfx() {}

  /**
   * 确保渲染器在 socket 上等连接，返回 socket 路径；这个 APK 里没有渲染器或启动失败时返回 null，
   * 原因见 {@link #error()}。
   */
  static synchronized String ensureStarted(File dir, File log, int width, int height) {
    File sock = new File(dir, "vmgfx.sock");
    if (thread != null && thread.isAlive()) return sock.getPath();
    try {
      System.loadLibrary("vmgfx");
    } catch (Throwable t) {
      error = "没有图形渲染器（" + t.getMessage() + "）";
      return null;
    }
    logFile(log.getPath());
    sock.delete();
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

  static String error() {
    return error;
  }
}
