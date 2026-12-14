package com.xycs.vmbench;

/**
 * GPU 直通 G0C 的 QTI 句柄试验（libgpuqti.so，源码 bench/native/gpuqti_jni.c + gpuqti_core.h，契约见 android/docs/gpu-passthrough.md §14.9 / §14.10）。
 *
 * <p>两个角色：<b>生产者</b>（{@link #produce} 等）在主进程的 G0C 工作线程里分配两块 AHardwareBuffer（无 CPU 位）、序列化其中一块，再分配一块可锁的小缓冲 Q；
 * <b>消费者</b>（{@link #consume}）在独立进程 {@code :gpuqti}（{@link GpuQtiService}）里逐个试验：把（可能被改写的）序列化字节加原 fd 重新导入，
 * 再用 EGL 读回。消费者可能被改写的句柄弄崩溃，所以每次都在可杀、可重启的独立进程里跑，结果逐行追加到文件，由 {@link GpuProbeC} 读文件续跑。
 * 全部 dlopen / dlsym 在原生里做；旧 APK 里没有这个库时 {@link #available()} 返回 false，不抛异常。
 */
final class GpuQtiNative {
  private GpuQtiNative() {}

  /** 0 未试，1 可用，-1 不可用 */
  private static int state;
  static String loadError;

  static synchronized boolean available() {
    if (state != 0) return state > 0;
    try {
      if (android.os.Build.VERSION.SDK_INT < 29) throw new UnsatisfiedLinkError("SDK<29");
      System.loadLibrary("gpuqti");
      if (abi() != 2) throw new UnsatisfiedLinkError("abi=" + abi());
      state = 1;
    } catch (Throwable t) {
      loadError = String.valueOf(t.getMessage());
      state = -1;
    }
    return state > 0;
  }

  /** 契约版本，目前是 2（v118：Q 缓冲、selfCheck、梯子、使用级别 mode） */
  private static native int abi();

  /**
   * 主进程：分配 2 块 w×h 的 R8G8B8A8（GPU_FRAMEBUFFER | COMPOSER_OVERLAY | GPU_SAMPLED_IMAGE，无 CPU 位），序列化第一块，写 outDir/qti-prod.txt。
   * 0 = 成功；-1 没有 libnativewindow / 符号，-2 分配主缓冲失败，-3 分配第二块失败，-4 socketpair，-5 send，-6 recv，-7 载荷坏。
   */
  static native int produce(String outDir, int w, int h);

  /** 序列化的字节（produce 成功后；复制）；没有 = null */
  static native byte[] payload();

  /** 序列化 fd 的 dup（每次调用都是新的一份，调用方负责关掉或交给 ParcelFileDescriptor）；≤ 8 个 */
  static native int[] fds();

  /** 可锁缓冲 Q（256x256、带 CPU 读写位、生产者用 CPU 写好 8 个固定像素）的序列化字节 / fd dup；没有（w &lt; 256 或分配 / 写入失败）= null / 空 */
  static native byte[] payloadQ();

  static native int[] fdsQ();

  /** {生产者 pid, 生产者 tid, 另一块缓冲 id 高 32 位, 低 32 位} */
  static native int[] prodInfo();

  /** qti.prod / qti.prodq 的 G0 行（\n 分隔，最多 3 行） */
  static native String info();

  /** 释放缓冲（A / B / Q）和保留的 fd */
  static native void release();

  /**
   * 主进程（G0C 工作线程）：在生产者进程里对自己分配的 A 做 GL 读回（p.self，同时把 C0 写进 A）、再把 A 的载荷在本进程里重新 recv 一次读回（p.reimp），
   * 结果写进 outDir/qti-ladder.txt（梯子文件）。没有看门狗：卡住由调用方的线程超时处理。返回 "done" 或 G0 FAIL/SKIP 行。
   */
  static native String selfCheck(String outDir);

  /**
   * 消费者进程里的梯子（imp.chg、c.dma、c.lock、c.self、c.nocl、c.imp 六级，每级先写 {@code L <rung> B} 再写 {@code L <rung> E ...}）：从第 startRung 级开始（0 起，下标见 gpuqti_core.h GQ_CRUNG）。
   * flags 位 0 = 生产者已经把 C0 写进 A（p.self 成功，c.nocl 才有意义）。fds / fdsQ 由原生接管并关闭。返回 {@code done planned=N next=M [stopped=budget]} 或 G0 FAIL/SKIP 行。
   */
  static native String ladder(String outDir, byte[] payload, int[] fds, byte[] payloadQ, int[] fdsQ, int[] prodInfo, int startRung, int flags, int budgetMs);

  /**
   * 消费者进程（{@code :gpuqti}）里调：从试验序号 startIdx（0 = 从头，写计划行和 qti-meta.txt）、第 startRep 次开始逐个试验，结果追加到 outDir/qti-trials.txt
   * （{@code B <idx> <rep>} 开始、{@code E <idx> <rep> <code> <err> <ms>} 结束，崩溃后文件仍可读）。每个试验 3 秒看门狗（超时进程 _exit(97)）。
   * mode = 使用级别 | GL 变体 &lt;&lt; 4 | Q 计划 &lt;&lt; 8（见 {@link GpuVerdict.G0c#QMODE_IMPORT} 等）。
   * fds 由原生接管并关闭。成功返回 {@code done planned=N next=M [stopped=budget|respawn|prime_fail]}；失败返回 {@code G0 FAIL|SKIP qti.cons reason=…}。
   */
  static native String consume(String outDir, byte[] payload, int[] fds, int[] prodInfo, int startIdx, int startRep, int budgetMs, int mode);
}
