package com.xycs.vmbench;

/**
 * GPU 直通 G0A 探路的进程内部分（libgpuprobe.so，源码 bench/native/gpuprobe_jni.c）：EGL / Vulkan（只建实例）/
 * 图形缓冲（AHardwareBuffer）。要用本 App 的链接器命名空间和 binder，所以只能在本进程里跑，不能 fork。
 * 全部 dlopen / dlsym，没有 Android 29 以上的符号也不会加载失败；Java 这边 SDK_INT 不到 29 就不加载。
 */
final class GpuProbeNative {
  private GpuProbeNative() {}

  /** 0 未试，1 可用，-1 不可用 */
  private static int state;
  static String loadError;

  /** 在工作线程调；加载失败（旧 APK 里没有这个库、SDK 太老、契约版本对不上）返回 false，原因在 {@link #loadError} */
  static synchronized boolean available() {
    if (state != 0) return state > 0;
    try {
      if (android.os.Build.VERSION.SDK_INT < 29) throw new UnsatisfiedLinkError("SDK<29");
      System.loadLibrary("gpuprobe");
      if (abi() != 1) throw new UnsatisfiedLinkError("abi=" + abi());
      state = 1;
    } catch (Throwable t) {
      loadError = String.valueOf(t.getMessage());
      state = -1;
    }
    return state > 0;
  }

  /** 契约版本，目前是 1 */
  private static native int abi();

  /**
   * 跑一遍进程内的检查，返回 G0 行（纯 ASCII，不超过 12 KiB，末行 G0 done）。必须在非主线程调；永不抛 Java 异常；
   * 同一进程里不能同时跑两次（后来的得到单行 G0 FAIL jni.busy）。
   */
  static native String run(String outDir, int screenW, int screenH, int budgetMs);

  /**
   * 撤掉进程级的崩溃信号守卫（只在守卫还是自己装的那一个时还原，别人换过就不动；幂等，任何线程都能调）。
   * 返回 1 = 本进程里守卫触发过：调用 {@link #run} 的线程不要退出（退出时 bionic 的 EGL TLS 析构会在可能已坏的驱动上再跑一遍）。
   */
  static native int guardOff();

  /**
   * G0B 的 surf.loop：在 {@link GpuSurfActivity} 给的 Surface 上用 ASurfaceControl 轮换 3 块图形缓冲，逐 vsync 提交 {@code frames} 帧。
   * mode 0 = 默认刷新率（主行 PASS/FAIL）；mode 1 = 先 setFrameRate(60)（INFO）。budgetMs 原生夹到 [2000, 14000]。
   * 调用线程必须是 Java 的普通工作线程（内部 ALooper_prepare），Surface 必须已就绪且 Activity 在前台。返回 G0 行（不含 G0 done）；
   * 缺系统符号时是 SKIP surf.loop reason=no_symbols。永不抛 Java 异常；守卫触发过（{@link #guardOff} 返回 1）时调用线程别退出。
   */
  static native String surfLoop(android.view.Surface surface, int w, int h, int mode, int frames, int budgetMs, String outDir);
}
