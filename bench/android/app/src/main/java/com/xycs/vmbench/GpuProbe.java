package com.xycs.vmbench;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.util.DisplayMetrics;
import android.view.Display;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * GPU 直通 G0A 探路的运行器（android/docs/gpu-passthrough.md 第 14 节里的安全子集）：
 * <ol>
 *   <li>进程内（{@link GpuProbeNative}）：EGL / Vulkan 实例 / 图形缓冲，在专用线程里跑，等 20 秒，超时就放弃等待（线程留着，本进程不再允许第二次）；
 *   <li>读 /proc/self/maps，把 /vendor、/odm、/system_ext 下已经映射的库路径写到私有目录，交给子进程；
 *   <li>子进程 libkgslprobe.so：只读 kgsl 属性、一块 4 KB 内存、一个 GL 上下文、系统库可读性、设备节点清单；
 *   <li>Java 自己的两行（屏幕刷新率模式、系统版本）→ {@link GpuVerdict} 判决 → 存 logs/gpu-probe-*.txt。
 * </ol>
 * 不提交 GPU 命令、不改任何设置、不联网、不复制系统库。读不到的项静默跳过，{@link #run} 永不抛异常。
 *
 * <p>G0B（{@code run(p, true, ramp)}，android/docs/gpu-passthrough.md 第 14.8 节）在 G0A 之后接着做，顺序固定，任何一步挂了后面碰 kgsl 的一律
 * {@code SKIP reason=prior_hang}：
 * <ol start="4">
 *   <li>子进程 {@code libkgslprobe.so - 38000 --g0b}：kgsl.svm / sync / wait / mem.matrix / prop 新类型 / heap.matrix；
 *   <li>独立进程 {@code :gputrace}（{@link GpuTraceService}）：真实 GL / Vulkan / 缓冲采样 + seccomp 追踪 ioctl（30 秒封顶，超时按 pid 杀）；
 *   <li>主进程：{@link GpuSurfActivity} 给 Surface，{@link GpuProbeNative#surfLoop} 跑两遍出图环路（默认刷新率、60 Hz 提示）；
 *   <li>可选（用户确认过）：子进程 {@code --only=ramp --ramp-mib=N} 内存斜坡，主进程每秒查一次 lowMemory，命中就杀子进程。
 * </ol>
 */
final class GpuProbe {
  /** 子进程跑着时每 100 毫秒问一次：true 就杀掉它（斜坡的 lowMemory） */
  private interface Abort {
    boolean now();
  }

  /** 给 VmEngine.post 用：只发进度，不灌原始行 */
  interface Progress {
    void step(String text);
  }

  static final class Result {
    /** 全部 G0 行 + 判决行（不含 # 头），摘要和文件用 */
    final String raw;
    /** 中文总结，弹窗用 */
    final String summary;
    /** 纯枚举：NO_GO / GFXSTREAM_ONLY / PASSTHROUGH_CANDIDATE / UNKNOWN / ERROR（不完整另见判决行的 complete=0） */
    final String gate;
    /** logs/gpu-probe-*.txt；写失败是 null */
    final File file;

    Result(String raw, String summary, String gate, File file) {
      this.raw = raw;
      this.summary = summary;
      this.gate = gate;
      this.file = file;
    }
  }

  /** 改 false 就只跑子进程那一半（进程内的 EGL / Vulkan / 缓冲不跑）；子进程那一半已经能回答 NO_GO 的全部条件 */
  static boolean inProcess = true;

  private static final int JNI_WAIT_MS = 20_000, JNI_BUDGET_MS = 15_000;
  private static final int EXE_WAIT_MS = 45_000;
  /** 存盘的 gpu-probe-*.txt 上限（VmEngine 读回的上限是 160 KB） */
  private static final int MAX_SAVE_BYTES = 150 * 1024;
  private static final int MAX_BYTES = 32 * 1024, MAX_LINES = 400, MAX_LINE = 300;
  private static final int KEEP_FILES = 10, KEEP_TRACE_FILES = 3;
  /** G0B 的各阶段 */
  private static final int G0B_EXE_BUDGET_MS = 38_000, G0B_EXE_WAIT_MS = 46_000;
  private static final int TRACE_BUDGET_MS = 25_000, TRACE_WAIT_MS = 40_000, TRACE_MAX_LINES = 100, TRACE_MAX_BYTES = 12 * 1024;
  private static final int SURF_FRAMES = 300, SURF_MODE_MS = 12_000, SURF_TOTAL_MS = 20_000, SURF_WAIT_SLACK_MS = 6_000, SURF_OPEN_WAIT_MS = 8_000;
  private static final int RAMP_BUDGET_MS = 20_000, RAMP_WAIT_MS = 25_000;
  private static final int MAPS_LINES = 400;

  private static volatile boolean running;
  /** G0C（{@link GpuProbeC}）占着：和 G0A / G0B 互斥（它们碰同一批驱动和进程级信号处理函数） */
  private static volatile boolean claimedByC;
  /** 上一次进程内那一步卡住了（驱动里的死锁 / 死循环）：线程还挂着，这个进程里不再跑 */
  private static volatile boolean stuck;

  private final Context ctx;
  private final String deviceLine;

  GpuProbe(Context ctx, String deviceLine) {
    this.ctx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
    this.deviceLine = deviceLine == null ? "" : deviceLine;
  }

  /** 进程内是否有一次在跑，或上次卡死了（卡死后要重启 App） */
  static boolean busy() {
    return running || stuck || claimedByC;
  }

  /** G0C 开跑前占位：G0A / G0B 在跑、上次卡死、G0C 已在跑都返回 false（不占）。占到了要在 finally 里 {@link #release} */
  static synchronized boolean claim() {
    if (running || stuck || claimedByC) return false;
    claimedByC = true;
    return true;
  }

  static synchronized void release() {
    claimedByC = false;
  }

  /** G0C 的主进程步骤（AHB 生产者）卡死了：这个进程里不再跑任何探路（同 G0A 进程内那一步的处理） */
  static void markStuck() {
    stuck = true;
  }

  /** 阻塞，工作线程调；永不抛异常。只跑 G0A */
  Result run(Progress p) {
    return run(p, false, false);
  }

  /** 阻塞，工作线程调；永不抛异常。g0b = 在 G0A 之后接着跑 G0B；ramp = G0B 的最后再跑内存斜坡（要用户确认过） */
  Result run(Progress p, boolean g0b, boolean ramp) {
    if (stuck) return error("上一次探路卡在驱动里了，这个进程里不再跑；请重启 App 再测");
    synchronized (GpuProbe.class) {
      if (running || claimedByC) return error("探路正在跑");
      running = true;
    }
    try {
      return runInner(p, g0b, g0b && ramp);
    } catch (Throwable t) {
      return error("探路出错：" + t);
    } finally {
      running = false;
    }
  }

  private Result error(String why) {
    String raw = GpuVerdict.compose("G0 FAIL probe.error reason=" + GpuVerdict.sanitize(why).replace(' ', '_'));
    return new Result(raw, why, "ERROR", null);
  }

  private void step(Progress p, String s) {
    try {
      if (p != null) p.step(s);
    } catch (Throwable ignored) {
    }
  }

  private Result runInner(Progress p, boolean g0b, boolean ramp) {
    long t0 = System.currentTimeMillis();
    List<String> java = new ArrayList<>();  // Java 自己写的行（含阶段行）
    String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?";
    if (!abi.equals("arm64-v8a")) {
      String raw = GpuVerdict.compose("G0 SKIP env.abi abi=" + abi, "G0 INFO verdict gate=UNKNOWN scope=G0A routeH=UNKNOWN display=unmeasured reason=abi_" + abi);
      return new Result(raw, "这台手机不是 arm64（" + abi + "），GPU 直通只做 arm64。", "UNKNOWN", null);
    }
    File outDir = new File(ctx.getFilesDir(), "g0");
    outDir.mkdirs();
    new File(outDir, "maps.txt").delete();
    new File(outDir, "egl-ext.txt").delete();

    int[] wh = screenSize();

    // ---- 进程内 ----
    String jni = "";
    if (inProcess) {
      step(p, "GPU 直通探路：进程内（EGL / Vulkan / 图形缓冲）…");
      jni = runJni(outDir, wh[0], wh[1], java);
    } else {
      java.add("G0 SKIP jni.stage reason=disabled");
    }

    // ---- maps 快照 ----
    String mapsArg = writeMaps(outDir);

    // ---- 子进程 ----
    String exe;
    boolean hang = false;  // 前面有一步挂了：后面碰 kgsl 的一律不做
    if (stuck) {
      // 进程内那一步卡在驱动 / EGL / gralloc 里：不再往可能已卡死的 kgsl 上申请内存、建上下文
      java.add("G0 SKIP exe.stage reason=jni_stuck");
      exe = "";
      hang = true;
    } else {
      step(p, "GPU 直通探路：驱动节点和库（子进程）…");
      Child c = runChild(new String[] {mapsArg}, EXE_WAIT_MS, "exe.stage", java, null);
      exe = c.text;
      hang = c.hung;
    }

    // ---- G0B ----
    String exe2 = "", trace = "", surf = "", rampOut = "";
    File traceDir = new File(outDir, "trace");
    if (g0b) {
      deleteTree(traceDir);  // 这次可能不跑追踪（prior_hang / sdk / 缺库 / 绑不上）：上一次的 trace.txt 不能被当成这次的存下来
      if (hang) {
        // 每一项都留一行，判决里才看得出是「没跑」而不是「没做」
        for (String id : new String[] {"exe.g0b.stage", "trace.stage", "surf.stage"}) java.add("G0 SKIP " + id + " reason=prior_hang");
        trace = "G0 SKIP trace.real reason=prior_hang\n";
        surf = "G0 SKIP surf.loop reason=prior_hang\n";
        if (ramp) rampOut = "G0 SKIP mem.ramp reason=prior_hang\n";
      } else {
        step(p, "GPU 直通 G0B：SVM 窗口、同步对象、dma-heap（子进程）…");
        Child c2 = runChild(new String[] {"-", String.valueOf(G0B_EXE_BUDGET_MS), "--g0b"}, G0B_EXE_WAIT_MS, "exe.g0b.stage", java, null);
        exe2 = c2.text;
        hang = c2.hung;
      }
      if (g0b && !hang) {
        step(p, "GPU 直通 G0B：真实 GL / Vulkan 的 ioctl 追踪（独立进程，约 25 秒）…");
        TraceOut tr = runTrace(traceDir, java);
        trace = tr.text;
        hang = tr.hung;
      } else if (g0b && trace.isEmpty()) {
        trace = "G0 SKIP trace.real reason=prior_hang\n";
        java.add("G0 SKIP trace.stage reason=prior_hang");
      }
      if (g0b && !hang) {
        step(p, "GPU 直通 G0B：出图环路（会弹全屏测试画面十几秒，别切走）…");
        SurfOut so = runSurf(outDir, wh, java);
        surf = so.text;
        hang = hang || so.hung;
      } else if (surf.isEmpty()) {
        surf = "G0 SKIP surf.loop reason=prior_hang\n";
        java.add("G0 SKIP surf.stage reason=prior_hang");
      }
      if (ramp) {
        if (hang || stuck) {
          rampOut = "G0 SKIP mem.ramp reason=prior_hang\n";
          java.add("G0 SKIP ramp.stage reason=prior_hang");
        } else {
          step(p, "GPU 直通 G0B：内存斜坡（最多 512 MB，约 15 秒）…");
          rampOut = runRamp(java);
        }
      }
    }

    // ---- Java 自己的行 ----
    java.add(displayLine());
    java.add(buildLine());

    String body = GpuVerdict.compose(jni, exe, exe2, trace, surf, rampOut, String.join("\n", java));
    Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(body);
    GpuVerdict.Decision d = GpuVerdict.decide(m);
    String raw = body + GpuVerdict.verdictLine(d) + "\n";
    String summary = GpuVerdict.summary(m, d, deviceLine);

    File f = save(raw, t0, d.scope);
    if (g0b) saveTrace(traceDir, t0);
    remember(d, m);
    return new Result(raw, summary + (f != null ? "" : "\n（日志文件没存成）"), d.gate, f);
  }

  // ------------------------------------------------------------ 进程内

  private String runJni(File outDir, int w, int h, List<String> java) {
    long t = System.currentTimeMillis();
    if (!GpuProbeNative.available()) {
      java.add("G0 SKIP jni.stage reason=" + GpuVerdict.sanitize(String.valueOf(GpuProbeNative.loadError)).replace(' ', '_'));
      return "";
    }
    final String[] out = new String[1];
    final CountDownLatch finished = new CountDownLatch(1);
    Thread th = new Thread(() -> {
      boolean tripped = false;
      try {
        out[0] = GpuProbeNative.run(outDir.getAbsolutePath(), w, h, JNI_BUDGET_MS);
      } catch (Throwable e) {
        out[0] = "G0 FAIL jni.stage reason=" + e.getClass().getSimpleName();
      }
      try {
        tripped = GpuProbeNative.guardOff() != 0;
      } catch (Throwable ignored) {
      }
      finished.countDown();
      // 守卫触发过：驱动可能已经坏了，线程不退出（退出时 EGL 的 TLS 析构会在还挂着的上下文上再跑一遍）。线程是一次性的守护线程
      while (tripped) LockSupport.park();
    }, "gpuprobe-native");
    th.setDaemon(true);
    th.start();
    boolean ended = false;
    try {
      ended = finished.await(JNI_WAIT_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    long ms = System.currentTimeMillis() - t;
    if (!ended) {
      stuck = true;
      try {
        GpuProbeNative.guardOff();  // 线程还卡在驱动里：至少把进程级信号处理函数还回去
      } catch (Throwable ignored) {
      }
      java.add("G0 FAIL jni.stage reason=timeout ms=" + ms + " advice=restart_app");
      return "";
    }
    String s = out[0] == null ? "" : out[0];
    boolean done = s.contains("\nG0 done") || s.startsWith("G0 done");
    boolean tripped = s.contains(" signal=");
    java.add((done ? "G0 PASS" : "G0 FAIL") + " jni.stage ms=" + ms + (done ? "" : " reason=no_done") + (tripped ? " guard_tripped=1 advice=restart_app" : ""));
    return s;
  }

  @SuppressWarnings("deprecation")  // Display.getRealMetrics 在 30 起过时，但 minSdk 23 要用它
  private int[] screenSize() {
    int w = 1080, h = 2400;
    try {
      DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
      Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
      if (d != null) {
        DisplayMetrics mt = new DisplayMetrics();
        d.getRealMetrics(mt);
        if (mt.widthPixels > 0 && mt.heightPixels > 0) {
          w = Math.min(mt.widthPixels, mt.heightPixels);
          h = Math.max(mt.widthPixels, mt.heightPixels);
        }
      }
    } catch (Throwable ignored) {
    }
    return new int[] {w, h};
  }

  // ------------------------------------------------------------ maps 快照

  /** 本进程已经映射的 /vendor、/odm、/system_ext 库路径（去重、≤ 400 行）→ maps.txt；返回给子进程的参数（没写成就是 "-"） */
  private String writeMaps(File outDir) {
    LinkedHashSet<String> set = new LinkedHashSet<>();
    try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/maps"))) {
      String l;
      while ((l = r.readLine()) != null && set.size() < MAPS_LINES) {
        int at = l.indexOf('/');
        if (at < 0) continue;
        String path = l.substring(at).trim();
        if (!(path.startsWith("/vendor/") || path.startsWith("/odm/") || path.startsWith("/system_ext/"))) continue;
        if (path.indexOf("..") >= 0 || !path.matches("[A-Za-z0-9._+/,-]+")) continue;
        set.add(path);
      }
    } catch (Throwable e) {
      return "-";
    }
    if (set.isEmpty()) return "-";
    File f = new File(outDir, "maps.txt");
    try (OutputStream os = new FileOutputStream(f)) {
      os.write((String.join("\n", set) + "\n").getBytes(StandardCharsets.UTF_8));
    } catch (Throwable e) {
      return "-";
    }
    return f.getAbsolutePath();
  }

  // ------------------------------------------------------------ 子进程

  /** 一次子进程的结果：text = G0 行（含它自己的 G0 done，compose 会去掉）；hung = 超时 / 没收回（后面碰 kgsl 的要跳过）；aborted = 被调用方叫停 */
  private static final class Child {
    String text = "";
    boolean hung, aborted;
    Integer exit;
  }

  /**
   * 跑 libkgslprobe.so：args 是命令行（G0A 是 {maps 文件}；G0B 是 {"-", 预算, "--g0b"}；斜坡是 {"-", 预算, "--only=ramp", "--ramp-mib=N"}）。
   * stage = 阶段行的 id（exe.stage / exe.g0b.stage / ramp.stage）。abort 每 100 毫秒问一次，true 就杀子进程（斜坡的 lowMemory）。
   */
  private Child runChild(String[] args, int waitMs, String stage, List<String> java, Abort abort) {
    Child out = new Child();
    File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libkgslprobe.so");
    if (!bin.exists()) {
      java.add("G0 SKIP " + stage + " reason=missing");
      return out;
    }
    long t = System.currentTimeMillis();
    final List<String> got = new ArrayList<>();
    final List<String> junk = new ArrayList<>();
    final int[] dropped = new int[1];
    Process pr = null;
    try {
      String[] cmd = new String[args.length + 1];
      cmd[0] = bin.getPath();
      System.arraycopy(args, 0, cmd, 1, args.length);
      pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      final Process fp = pr;
      Thread rd = new Thread(() -> {
        int bytes = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
          String l;
          while ((l = r.readLine()) != null) {
            if (l.length() > MAX_LINE) l = l.substring(0, MAX_LINE);
            synchronized (got) {
              if (!l.startsWith("G0 ")) {
                if (junk.size() < 5) junk.add("? " + GpuVerdict.sanitize(l));
                continue;
              }
              if (got.size() >= MAX_LINES || bytes + l.length() + 1 > MAX_BYTES) {
                dropped[0]++;
                continue;
              }
              bytes += l.length() + 1;
              got.add(l);
            }
          }
        } catch (Throwable ignored) {
        }
      }, "gpuprobe-exe-read");
      rd.setDaemon(true);
      rd.start();
      Integer exit = null;
      long end = t + waitMs;
      while (System.currentTimeMillis() < end) {
        try {
          exit = pr.exitValue();
          break;
        } catch (IllegalThreadStateException running) {
          try {
            if (abort != null && abort.now()) {
              out.aborted = true;
              break;
            }
            Thread.sleep(100);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            break;
          }
        }
      }
      long ms = System.currentTimeMillis() - t;
      if (exit == null) {
        kill(pr);
        try {
          rd.join(500);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
        }
        if (out.aborted) {
          java.add("G0 FAIL " + stage + " reason=aborted ms=" + ms);
        } else {
          out.hung = true;
          java.add("G0 FAIL " + stage + " reason=timeout ms=" + ms);
        }
      } else {
        out.exit = exit;
        try {
          rd.join(1000);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
        }
        boolean done;
        synchronized (got) {
          done = false;
          for (String l : got) if (l.startsWith("G0 done")) done = true;
        }
        if (exit != 0) java.add("G0 FAIL " + stage + " exit=" + exit + " ms=" + ms);
        else if (!done) java.add("G0 FAIL " + stage + " reason=no_done ms=" + ms);
        else java.add("G0 PASS " + stage + " exit=0 ms=" + ms);
        // 子进程自己报了「没收回」「超时」「被信号杀」（断路器已经开了）：后面的 kgsl 项也不做
        synchronized (got) {
          for (String l : got)
            if (l.contains(" unreaped=1") || (l.startsWith("G0 FAIL kgsl.") && l.contains(" reason=timeout"))) out.hung = true;
        }
      }
    } catch (Throwable e) {
      if (pr != null) kill(pr);
      java.add("G0 FAIL " + stage + " reason=" + e.getClass().getSimpleName());
    }
    StringBuilder sb = new StringBuilder();
    synchronized (got) {
      for (String l : got) sb.append(l).append('\n');
      if (dropped[0] > 0) sb.append("G0 INFO truncated lines=").append(dropped[0]).append('\n');
      for (String l : junk) sb.append(l).append('\n');
    }
    out.text = sb.toString();
    return out;
  }

  static void kill(Process pr) {
    try {
      pr.destroy();
      if (Build.VERSION.SDK_INT >= 26) {
        Thread.sleep(300);
        if (pr.isAlive()) pr.destroyForcibly();
      }
    } catch (Throwable ignored) {
    }
  }

  // ------------------------------------------------------------ G0B：真实 ioctl 追踪（独立进程）

  private static final class TraceOut {
    String text = "";
    boolean hung;
  }

  /**
   * 绑 {@link GpuTraceService}（进程 :gputrace），发 {outDir, budgetMs, flags}，等 MSG_DONE / 服务断开 / 30 秒。
   * 崩溃 / 看门狗路径没有 MSG_DONE，读 {@code <dir>/trace-lines.txt}（原生写的，崩溃时里面有 reason=crash signal=…）。结束后一定按 pid 杀掉那个进程。
   */
  private TraceOut runTrace(File dir, List<String> java) {
    TraceOut out = new TraceOut();
    long t = System.currentTimeMillis();
    File lib = new File(ctx.getApplicationInfo().nativeLibraryDir, "libgputrace.so");
    if (Build.VERSION.SDK_INT < 29 || !lib.exists()) {
      java.add("G0 SKIP trace.stage reason=" + (lib.exists() ? "sdk" : "missing"));
      out.text = "G0 SKIP trace.real reason=" + (lib.exists() ? "sdk" : "no_lib") + "\n";
      return out;
    }
    // 每次用干净的目录：读之前不能留着上一次的 trace-lines.txt
    deleteTree(dir);
    dir.mkdirs();
    final CountDownLatch connected = new CountDownLatch(1), end = new CountDownLatch(1);
    final java.util.concurrent.atomic.AtomicBoolean sent = new java.util.concurrent.atomic.AtomicBoolean();
    final AtomicReference<String> lines = new AtomicReference<>(), pid = new AtomicReference<>();
    final boolean[] disconnected = new boolean[1];
    Handler h = new Handler(Looper.getMainLooper(), msg -> {
      Bundle b = msg.getData();
      if (msg.what == GpuTraceService.MSG_HELLO && b != null) pid.set(b.getString(GpuTraceService.K_PID));
      else if (msg.what == GpuTraceService.MSG_DONE && b != null) {
        lines.set(b.getString(GpuTraceService.K_LINES, ""));
        end.countDown();
      }
      return true;
    });
    final Messenger me = new Messenger(h);
    ServiceConnection conn = new ServiceConnection() {
      @Override
      public void onServiceConnected(ComponentName n, IBinder b) {
        // 只发一次：追踪进程死了（崩溃 / 看门狗 / 我们自己杀）而绑定还在时，系统会自动重启服务并再回调这里，
        // 那样会在新的受过滤进程里再跑一遍 25 秒的 GL / Vulkan 负载，还会覆盖 outDir 里已经读走的文件
        if (!sent.compareAndSet(false, true)) return;
        try {
          Message m = Message.obtain(null, GpuTraceService.MSG_RUN);
          Bundle d = new Bundle();
          d.putString(GpuTraceService.K_OUT, dir.getAbsolutePath());
          d.putInt(GpuTraceService.K_BUDGET, TRACE_BUDGET_MS);
          d.putInt(GpuTraceService.K_FLAGS, GpuTraceNative.FLAGS_DEFAULT);
          m.setData(d);
          m.replyTo = me;
          new Messenger(b).send(m);
          connected.countDown();
        } catch (Throwable e) {
          end.countDown();
        }
      }

      @Override
      public void onServiceDisconnected(ComponentName n) {
        synchronized (disconnected) {
          disconnected[0] = true;
        }
        end.countDown();  // 进程死了（崩溃 / 看门狗 / 跑完后自己退出）：没有 MSG_DONE 就去读文件
      }

      @Override
      public void onBindingDied(ComponentName n) {
        onServiceDisconnected(n);
      }

      @Override
      public void onNullBinding(ComponentName n) {
        end.countDown();
      }
    };
    boolean bound = false;
    try {
      bound = ctx.bindService(new Intent(ctx, GpuTraceService.class), conn, Context.BIND_AUTO_CREATE);
    } catch (Throwable e) {
      // 下面按没绑上处理
    }
    if (!bound) {
      java.add("G0 SKIP trace.stage reason=bind_failed");
      out.text = "G0 SKIP trace.real reason=bind_failed\n";
      return out;
    }
    boolean ended = false, died;
    try {
      ended = end.await(TRACE_WAIT_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    synchronized (disconnected) {
      died = disconnected[0];
    }
    String got = lines.get();
    long pidv = -1;
    try {
      if (pid.get() != null) pidv = Long.parseLong(pid.get());
    } catch (NumberFormatException ignored) {
    }
    // 结果到手（或不会再来了）：先解绑（否则进程一死系统就按 BIND_AUTO_CREATE 把服务拉起来重跑），再按 pid 杀掉追踪进程（过滤器卸不掉）。
    // pid 是服务自己报的文本：不是本进程、且 /proc/<pid>/cmdline 以 ":gputrace" 结尾才杀（清单里的 android:process 被改掉时服务会跑进主进程，那就不能杀）
    try {
      ctx.unbindService(conn);
    } catch (Throwable ignored) {
    }
    boolean pidRefused = false;
    if (pidv > 0) {
      if (isTraceProcess(pidv)) {
        try {
          android.os.Process.killProcess((int) pidv);
        } catch (Throwable ignored) {
        }
      } else {
        pidRefused = true;
      }
    }
    String via = "msg";
    if (got == null || got.isEmpty()) {
      via = "file";
      got = readSmall(new File(dir, "trace-lines.txt"), TRACE_MAX_BYTES);
    }
    long ms = System.currentTimeMillis() - t;
    if (pidRefused) java.add("G0 INFO trace.stage kill=skipped reason=pid_not_gputrace");
    if (got == null || got.isEmpty()) {
      via = "none";
      out.hung = !died;  // 进程还活着却没有任何输出 = 挂在驱动里
      java.add("G0 FAIL trace.stage reason=" + (ended ? "died_no_output" : "timeout") + " ms=" + ms + (pidv > 0 ? "" : " no_hello=1"));
      out.text = "G0 FAIL trace.real reason=no_result" + (ended ? "_died" : "_timeout") + "\n";
      return out;
    }
    boolean ok = got.contains("G0 PASS trace.real");
    java.add((ok ? "G0 PASS" : "G0 FAIL") + " trace.stage via=" + via + " ms=" + ms + (ended ? "" : " reason=timeout"));
    out.text = capLines(got, TRACE_MAX_LINES, TRACE_MAX_BYTES);
    return out;
  }

  /** pid 是不是本 App 的 :gputrace 进程：不能是自己，cmdline（以 NUL 结尾的进程名）要以 ":gputrace" 结尾 */
  static boolean isTraceProcess(long pid) {
    try {
      if (pid <= 0 || pid > Integer.MAX_VALUE || pid == android.os.Process.myPid()) return false;
      String c = readSmall(new File("/proc/" + pid + "/cmdline"), 512);
      if (c == null) return false;
      int z = c.indexOf('\0');
      if (z >= 0) c = c.substring(0, z);
      return c.endsWith(":gputrace");
    } catch (Throwable e) {
      return false;
    }
  }

  static String capLines(String text, int maxLines, int maxBytes) {
    StringBuilder sb = new StringBuilder();
    int n = 0, dropped = 0;
    for (String l : text.split("\n", -1)) {
      if (!l.startsWith("G0 ")) continue;
      if (l.length() > MAX_LINE) l = l.substring(0, MAX_LINE);
      if (n >= maxLines || sb.length() + l.length() + 1 > maxBytes) {
        dropped++;
        continue;
      }
      sb.append(l).append('\n');
      n++;
    }
    if (dropped > 0) sb.append("G0 INFO truncated lines=").append(dropped).append('\n');
    return sb.toString();
  }

  static String readSmall(File f, int max) {
    try {
      if (!f.isFile() || f.length() == 0) return null;
      int len = (int) Math.min(f.length(), max);
      byte[] buf = new byte[len];
      try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
        int n = 0, k;
        while (n < len && (k = in.read(buf, n, len - n)) > 0) n += k;
        return new String(buf, 0, n, StandardCharsets.UTF_8);
      }
    } catch (Throwable e) {
      return null;
    }
  }

  static void deleteTree(File f) {
    try {
      File[] fs = f.listFiles();
      if (fs != null) for (File c : fs) deleteTree(c);
      f.delete();
    } catch (Throwable ignored) {
    }
  }

  /** 原始 trace.txt（≤ 256 KB）另存 files/logs/gpu-trace-<时间>.txt，留 3 份；没有就不存 */
  private void saveTrace(File dir, long t0) {
    try {
      File src = new File(dir, "trace.txt");
      if (!src.isFile() || src.length() == 0 || src.lastModified() < t0 - 2000) return;  // 不是这次跑出来的就不存
      File logs = new File(ctx.getFilesDir(), "logs");
      logs.mkdirs();
      File dst = new File(logs, "gpu-trace-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new java.util.Date(t0)) + ".txt");
      byte[] buf = new byte[(int) Math.min(src.length(), 256 * 1024)];
      try (java.io.FileInputStream in = new java.io.FileInputStream(src); OutputStream os = new FileOutputStream(dst)) {
        int n = 0, k;
        while (n < buf.length && (k = in.read(buf, n, buf.length - n)) > 0) n += k;
        os.write(buf, 0, n);
      }
      File[] fs = logs.listFiles((d, nm) -> nm.startsWith("gpu-trace-") && nm.endsWith(".txt"));
      if (fs != null && fs.length > KEEP_TRACE_FILES) {
        Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        for (int i = 0; i < fs.length - KEEP_TRACE_FILES; i++) fs[i].delete();
      }
    } catch (Throwable ignored) {
    }
  }

  // ------------------------------------------------------------ G0B：出图环路（主进程 + 全屏 Activity）

  private static final class SurfOut {
    String text = "";
    boolean hung;
  }

  /** 起 {@link GpuSurfActivity}，在它的 Surface 上跑两遍 surfLoop（默认刷新率、60 Hz 提示），总共 ≤ 20 秒；原生那一边卡住就放弃等待并标 stuck */
  private SurfOut runSurf(File outDir, int[] wh, List<String> java) {
    SurfOut out = new SurfOut();
    long t = System.currentTimeMillis();
    if (!GpuProbeNative.available()) {
      java.add("G0 SKIP surf.stage reason=no_jni");
      out.text = "G0 SKIP surf.loop reason=no_jni\n";
      return out;
    }
    GpuSurfActivity.Session ses = GpuSurfActivity.open(ctx, SURF_OPEN_WAIT_MS);
    if (ses == null) {
      java.add("G0 SKIP surf.stage reason=no_surface");
      out.text = "G0 SKIP surf.loop reason=no_surface\n";
      return out;
    }
    final StringBuilder acc = new StringBuilder();
    final CountDownLatch finished = new CountDownLatch(1);
    final int w = ses.width > 0 ? ses.width : wh[0], h = ses.height > 0 ? ses.height : wh[1];
    final long t1 = t;
    Thread th = new Thread(() -> {
      boolean tripped = false;
      try {
        for (int mode = 0; mode <= 1; mode++) {
          int left = SURF_TOTAL_MS - (int) (System.currentTimeMillis() - t1);
          int budget = Math.min(SURF_MODE_MS, left);
          if (mode == 1 && ses.lost) {
            synchronized (acc) {
              acc.append("G0 INFO surf.loop fps60=na reason_fps60=surface_lost\n");
            }
            break;
          }
          if (mode == 1 && budget < 3000) {
            synchronized (acc) {
              acc.append("G0 INFO surf.loop fps60=na reason_fps60=budget\n");
            }
            break;
          }
          String r;
          try {
            r = GpuProbeNative.surfLoop(ses.surface, w, h, mode, SURF_FRAMES, budget, outDir.getAbsolutePath());
          } catch (Throwable e) {
            r = (mode == 0 ? "G0 FAIL surf.loop default=fail reason=" : "G0 INFO surf.loop fps60=fail reason=") + e.getClass().getSimpleName() + "\n";
          }
          synchronized (acc) {
            acc.append(r == null ? "" : r);
            if (r != null && !r.endsWith("\n")) acc.append('\n');
          }
          if (r != null && r.contains("reason=no_symbols") && mode == 0) break;
        }
      } finally {
        try {
          tripped = GpuProbeNative.guardOff() != 0;
        } catch (Throwable ignored) {
        }
        ses.workFinished();
        finished.countDown();
      }
      // 守卫触发过：驱动可能已经坏了，线程不退出（和进程内那一步一样）
      while (tripped) LockSupport.park();
    }, "gpuprobe-surf");
    th.setDaemon(true);
    th.start();
    boolean ended = false;
    try {
      ended = finished.await(SURF_TOTAL_MS + SURF_WAIT_SLACK_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    boolean lost = ses.lost;
    ses.close();
    long ms = System.currentTimeMillis() - t;
    synchronized (acc) {
      out.text = acc.toString();
    }
    if (!ended) {
      stuck = true;
      out.hung = true;
      try {
        GpuProbeNative.guardOff();
      } catch (Throwable ignored) {
      }
      out.text += "G0 FAIL surf.loop default=fail reason=timeout\n";
      java.add("G0 FAIL surf.stage reason=timeout ms=" + ms + " advice=restart_app");
    } else {
      java.add((out.text.contains("G0 PASS surf.loop") || out.text.contains("G0 FAIL surf.loop") || out.text.contains("G0 SKIP surf.loop") ? "G0 PASS" : "G0 FAIL")
          + " surf.stage ms=" + ms + (lost ? " surface_lost=1" : ""));
    }
    if (out.text.isEmpty()) out.text = "G0 FAIL surf.loop reason=no_output\n";
    return out;
  }

  // ------------------------------------------------------------ G0B：内存斜坡（可选，最后一个）

  /**
   * 子进程 {@code --only=ramp --ramp-mib=N}：N = min(512, MemTotal 的 3%)，不低于 128（原生也会再夹一次）；
   * 主进程每秒查 ActivityManager 的 lowMemory，命中就杀子进程（内存绑在它的 kgsl fd 上，进程一死内核就回收）。
   */
  private String runRamp(List<String> java) {
    ActivityManager am = null;
    final ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
    int mib = 128;
    try {
      am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
      if (am != null) {
        am.getMemoryInfo(mi);
        if (mi.lowMemory) {
          java.add("G0 SKIP ramp.stage reason=low_memory");
          return "G0 SKIP mem.ramp reason=low_memory\n";
        }
        mib = (int) Math.max(128, Math.min(512, mi.totalMem / 1048576L * 3 / 100));
      }
    } catch (Throwable ignored) {
    }
    final ActivityManager fam = am;
    final long[] last = {0};
    Abort lowMem = () -> {
      long now = System.currentTimeMillis();
      if (fam == null || now - last[0] < 1000) return false;
      last[0] = now;
      try {
        fam.getMemoryInfo(mi);
        return mi.lowMemory;
      } catch (Throwable e) {
        return false;
      }
    };
    Child c = runChild(new String[] {"-", String.valueOf(RAMP_BUDGET_MS), "--only=ramp", "--ramp-mib=" + mib}, RAMP_WAIT_MS, "ramp.stage", java, lowMem);
    StringBuilder sb = new StringBuilder(c.text);
    if (c.aborted) sb.append("G0 INFO mem.ramp.host stop=lowMemory\n");
    return sb.toString();
  }

  // ------------------------------------------------------------ Java 自己的行

  private String displayLine() {
    try {
      DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
      Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
      if (d == null) return "G0 SKIP display.modes reason=no_display";
      TreeSet<Integer> hz = new TreeSet<>();
      Display.Mode[] modes = d.getSupportedModes();
      if (modes != null) for (Display.Mode m : modes) hz.add(Math.round(m.getRefreshRate()));
      StringBuilder sb = new StringBuilder("G0 INFO display.modes hz=");
      int i = 0;
      for (int v : hz) sb.append(i++ == 0 ? "" : ",").append(v);
      if (i == 0) sb.append("?");
      Display.Mode cur = d.getMode();
      if (cur != null) sb.append(" cur=").append(Math.round(cur.getRefreshRate())).append(" size=").append(cur.getPhysicalWidth()).append('x').append(cur.getPhysicalHeight());
      return sb.toString();
    } catch (Throwable e) {
      return "G0 SKIP display.modes reason=" + e.getClass().getSimpleName();
    }
  }

  static String buildLine() {
    StringBuilder sb = new StringBuilder("G0 INFO dev.build sdk=").append(Build.VERSION.SDK_INT);
    try {
      if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null) sb.append(" soc=").append(Build.SOC_MODEL.replace(' ', '_'));
    } catch (Throwable ignored) {
    }
    sb.append(" hw=").append(String.valueOf(Build.HARDWARE).replace(' ', '_'));
    sb.append(" fp_hash=").append(GpuVerdict.hex8(String.valueOf(Build.FINGERPRINT).hashCode()));
    return sb.toString();
  }

  // ------------------------------------------------------------ 存文件和缓存

  private File save(String raw, long t0, String scope) {
    try {
      File dir = new File(ctx.getFilesDir(), "logs");
      dir.mkdirs();
      java.util.Date now = new java.util.Date();
      File f = new File(dir, "gpu-probe-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(now) + ".txt");
      String head = "# GPU 直通 " + scope + " 探路 " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(now) + "\n# " + deviceLine.replace('\n', ' ') + "\n";
      // 下次启动读回做摘要时 VmEngine 只收 <= 160 KB 的文件：存的时候封顶 150 KB（按行截，截掉的末尾写一行说明），免得整份被悄悄跳过
      byte[] body = (head + raw).getBytes(StandardCharsets.UTF_8);
      if (body.length > MAX_SAVE_BYTES) {
        int cut = MAX_SAVE_BYTES - 64;
        while (cut > 0 && body[cut] != '\n') cut--;
        byte[] tail = "G0 INFO truncated reason=file_cap\n".getBytes(StandardCharsets.UTF_8);
        byte[] nb = new byte[cut + 1 + tail.length];
        System.arraycopy(body, 0, nb, 0, cut + 1);
        System.arraycopy(tail, 0, nb, cut + 1, tail.length);
        body = nb;
      }
      try (OutputStream os = new FileOutputStream(f)) {
        os.write(body);
      }
      prune(dir);
      return f;
    } catch (Throwable e) {
      return null;
    }
  }

  private static void prune(File dir) {
    File[] fs = dir.listFiles((d, n) -> n.startsWith("gpu-probe-") && n.endsWith(".txt"));
    if (fs == null || fs.length <= KEEP_FILES) return;
    Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
    for (int i = 0; i < fs.length - KEEP_FILES; i++) fs[i].delete();
  }

  /** 把结论记到 SharedPreferences（将来 GpuGate 读；这一轮没人读） */
  private void remember(GpuVerdict.Decision d, Map<String, GpuVerdict.Rec> m) {
    try {
      GpuVerdict.Rec b = m.get("dev.build");
      SharedPreferences sp = ctx.getSharedPreferences("gpu", Context.MODE_PRIVATE);
      sp.edit().putString("gate", d.gate).putBoolean("complete", d.complete).putString("scope", d.scope).putString("fp", b == null ? "" : b.get("fp_hash"))
          .putLong("time", System.currentTimeMillis()).apply();
    } catch (Throwable ignored) {
    }
  }
}
