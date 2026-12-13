package com.xycs.vmbench;

/**
 * GPU 直通 G0B 的真实 ioctl 追踪（libgputrace.so，源码 bench/native/gputrace_jni.c）。只在独立进程 {@code :gputrace}
 * （{@link GpuTraceService}）里加载和调用：库在线程里装 seccomp 过滤器，过滤器卸不掉，所以一个进程只能跑一次，
 * run 返回 5 秒后进程自己 _exit（Service 每次要新进程；再 bind 就是新进程）。
 * 全部 dlopen / dlsym，旧 APK 里没有这个库时 {@link #available()} 返回 false，不抛异常。
 */
final class GpuTraceNative {
  private GpuTraceNative() {}

  /** flags：bit0 GL、bit1 Vulkan、bit2 ahb_cpu、bit3 ahb_gpu、bit4 dmabuf 直导入（原生没实现，置位只记 unsupported） */
  static final int F_GL = 1, F_VK = 2, F_AHB_CPU = 4, F_AHB_GPU = 8, F_DMABUF_DIRECT = 16;
  static final int FLAGS_DEFAULT = F_GL | F_VK | F_AHB_CPU | F_AHB_GPU;

  /** 0 未试，1 可用，-1 不可用 */
  private static int state;
  static String loadError;

  static synchronized boolean available() {
    if (state != 0) return state > 0;
    try {
      if (android.os.Build.VERSION.SDK_INT < 29) throw new UnsatisfiedLinkError("SDK<29");
      System.loadLibrary("gputrace");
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
   * 阻塞（Java 工作线程调），返回 G0 行（纯 ASCII，≤ 80 行 / 10 KB，不含 G0 done）；永不抛 Java 异常。
   * 一个进程只能调一次（再调得到 {@code G0 SKIP trace.real reason=reentry}）。崩溃 / 看门狗路径不返回：进程被 _exit，
   * 调用方读 {@code <outDir>/trace-lines.txt}。budgetMs 夹到 [3000, 40000]。
   */
  static native String run(String outDir, int budgetMs, int flags);
}
