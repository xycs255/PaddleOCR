package com.xycs.vmbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Build;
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
 */
final class GpuProbe {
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
  private static final int MAX_BYTES = 32 * 1024, MAX_LINES = 400, MAX_LINE = 300;
  private static final int KEEP_FILES = 10;
  private static final int MAPS_LINES = 400;

  private static volatile boolean running;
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
    return running || stuck;
  }

  /** 阻塞，工作线程调；永不抛异常 */
  Result run(Progress p) {
    if (stuck) return error("上一次探路卡在驱动里了，这个进程里不再跑；请重启 App 再测");
    synchronized (GpuProbe.class) {
      if (running) return error("探路正在跑");
      running = true;
    }
    try {
      return runInner(p);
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

  private Result runInner(Progress p) {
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
    if (stuck) {
      // 进程内那一步卡在驱动 / EGL / gralloc 里：不再往可能已卡死的 kgsl 上申请内存、建上下文
      java.add("G0 SKIP exe.stage reason=jni_stuck");
      exe = "";
    } else {
      step(p, "GPU 直通探路：驱动节点和库（子进程）…");
      exe = runExe(mapsArg, java);
    }

    // ---- Java 自己的行 ----
    java.add(displayLine());
    java.add(buildLine());

    String body = GpuVerdict.compose(jni, exe, String.join("\n", java));
    Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(body);
    GpuVerdict.Decision d = GpuVerdict.decide(m);
    String raw = body + GpuVerdict.verdictLine(d) + "\n";
    String summary = GpuVerdict.summary(m, d, deviceLine);

    File f = save(raw, t0);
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

  private String runExe(String mapsArg, List<String> java) {
    File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libkgslprobe.so");
    if (!bin.exists()) {
      java.add("G0 SKIP exe.stage reason=missing");
      return "";
    }
    long t = System.currentTimeMillis();
    final List<String> got = new ArrayList<>();
    final List<String> junk = new ArrayList<>();
    final int[] dropped = new int[1];
    Process pr = null;
    try {
      pr = new ProcessBuilder(bin.getPath(), mapsArg).redirectErrorStream(true).start();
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
      long end = t + EXE_WAIT_MS;
      while (System.currentTimeMillis() < end) {
        try {
          exit = pr.exitValue();
          break;
        } catch (IllegalThreadStateException running) {
          try {
            Thread.sleep(100);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            break;
          }
        }
      }
      long ms = System.currentTimeMillis() - t;
      if (exit == null) {
        pr.destroy();
        java.add("G0 FAIL exe.stage reason=timeout ms=" + ms);
      } else {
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
        if (exit != 0) java.add("G0 FAIL exe.stage exit=" + exit + " ms=" + ms);
        else if (!done) java.add("G0 FAIL exe.stage reason=no_done ms=" + ms);
        else java.add("G0 PASS exe.stage exit=0 ms=" + ms);
      }
    } catch (Throwable e) {
      if (pr != null) pr.destroy();
      java.add("G0 FAIL exe.stage reason=" + e.getClass().getSimpleName());
    }
    StringBuilder sb = new StringBuilder();
    synchronized (got) {
      for (String l : got) sb.append(l).append('\n');
      if (dropped[0] > 0) sb.append("G0 INFO truncated lines=").append(dropped[0]).append('\n');
      for (String l : junk) sb.append(l).append('\n');
    }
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

  private String buildLine() {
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

  private File save(String raw, long t0) {
    try {
      File dir = new File(ctx.getFilesDir(), "logs");
      dir.mkdirs();
      java.util.Date now = new java.util.Date();
      File f = new File(dir, "gpu-probe-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(now) + ".txt");
      String head = "# GPU 直通 G0A 探路 " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(now) + "\n# " + deviceLine.replace('\n', ' ') + "\n";
      try (OutputStream os = new FileOutputStream(f)) {
        os.write((head + raw).getBytes(StandardCharsets.UTF_8));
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
      sp.edit().putString("gate", d.gate).putBoolean("complete", d.complete).putString("scope", "G0A").putString("fp", b == null ? "" : b.get("fp_hash"))
          .putLong("time", System.currentTimeMillis()).apply();
    } catch (Throwable ignored) {
    }
  }
}
