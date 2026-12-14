package com.xycs.vmbench;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * GPU 直通 G0C 测量的运行器（android/docs/gpu-all-versions.md §5.1 S0 / §7.2 E0；契约 §14.9）：独立的一次运行，不重跑 G0A / G0B，
 * 不改它们的判决和文件。五项测量分在三个阶段（顺序固定，互斥由 {@link GpuProbe#claim} 保证，和 VM / 测速 / G0A / G0B 都不会同时跑）：
 * <ol>
 *   <li><b>trace</b>：独立进程 {@code :gputrace}（{@link GpuTraceService}，K_MODE=1）里 Vulkan 枚举（b）+ GL / Vulkan 各 120 帧界面样子的负载和每帧 kgsl 调用统计（c）；
 *   <li><b>qti</b>：主进程分配 / 序列化 AHardwareBuffer（生产者，GPU 缓冲 A + 可锁缓冲 Q），自测，独立进程 {@code :gpuqti}（{@link GpuQtiService}）先跑梯子再逐个改写句柄整数再导入（d）。
 *       消费者可能被改写的句柄弄崩，所以每次死亡后读试验 / 梯子文件、按 pid 杀、换新进程从下一个试验 / 下一级续跑；
 *   <li><b>abi</b>：子进程 {@code libgpuabi.so}（只读文件的可执行文件）解析 vendor 库闭包（a）。trace 卡住不影响它（它不碰 GPU）。
 * </ol>
 * 然后合成 → {@link GpuVerdict.G0c} 判决 → 存 logs/gpu-g0c-*.txt（留 5 份）和 logs/gpu-g0c-trace-*.txt（留 2 份）。
 * v118：QTI 阶段是「梯子（各级独立观测）→ A 遍（GPU 缓冲）→ Q 遍（可锁缓冲，正向对照）」，见 {@link #qtiFlow}；{@link #runQtiOnly} 单独跑这一阶段（logs/gpu-g0cq-*.txt）。
 * 任何一步挂了，后面凡是碰 GPU 的一律 {@code SKIP reason=prior_hang}。不提交手工构造的 GPU 命令、不联网、不复制库内容。{@link #run} 永不抛异常。
 */
final class GpuProbeC {
  // ---- 时间 / 大小上限（计划 §2.2、§4.0）----
  private static final int TRACE_BUDGET_MS = 40_000, TRACE_WAIT_MS = 55_000, TRACE_MAX_LINES = 300, TRACE_MAX_BYTES = 46 * 1024, TRACE_READ_BYTES = 48 * 1024;
  /** QTI 阶段总预算（梯子 + A 遍 + Q 遍）和各段上限；正常情况几秒到几十秒就跑完，这些只是兜底 */
  private static final int QTI_STAGE_MS = 140_000, QTI_PRODUCE_WAIT_MS = 8_000, QTI_MIN_SPAWN_MS = 5_000, QTI_SELF_WAIT_MS = 10_000;
  private static final int QTI_LADDER_MS = 45_000, QTI_A_MS = 60_000, QTI_Q_MS = 40_000, QTI_LADDER_SPAWNS = 4;
  private static final int QTI_MAX_LINES = 270, QTI_MAX_BYTES = 34 * 1024, QTI_READ_BYTES = 64 * 1024;
  private static final int QTI_ONLY_MAX_LINES = 400, QTI_ONLY_MAX_BYTES = 48 * 1024;
  private static final int ABI_BUDGET_MS = 15_000, ABI_WAIT_MS = 22_000, ABI_MAX_LINES = 520, ABI_MAX_BYTES = 64 * 1024 + 4096, EXE_MAX_LINE = 300;
  private static final int MAX_SAVE_BYTES = 150 * 1024, KEEP_FILES = 5, KEEP_TRACE_FILES = 2, KEEP_QTI_FILES = 5;
  private static final int PREFLIGHT_MIN_AVAIL_MB = 800;
  /** 单个试验的看门狗是 3 秒（原生 _exit(97)）；文件最后一次写入离断开超过这么久就当超时（拿不到退出信息时的兜底） */
  private static final int TRIAL_WATCHDOG_MS = 2700;

  private final Context ctx;
  private final String deviceLine;

  GpuProbeC(Context ctx, String deviceLine) {
    this.ctx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
    this.deviceLine = deviceLine == null ? "" : deviceLine;
  }

  /** 阻塞，工作线程调；永不抛异常。占不到位（别的探路 / 上次卡死）直接返回 gate=ERROR 的结果 */
  GpuProbe.Result run(GpuProbe.Progress p) {
    return runGuarded(p, false);
  }

  /** QTI 句柄单项测试（开发者 / 实验室里的「QTI 单项」按钮）：和 G0C 里的 QTI 阶段是同一份代码（runQti），只是不跑 trace / abi。永不抛异常 */
  GpuProbe.Result runQtiOnly(GpuProbe.Progress p) {
    return runGuarded(p, true);
  }

  private GpuProbe.Result runGuarded(GpuProbe.Progress p, boolean qtiOnly) {
    if (!GpuProbe.claim()) return error(GpuProbe.busy() ? "别的 GPU 探路在跑，或上次探路卡死了（要重启 App）" : "探路正在跑");
    PowerManager.WakeLock wl = null;
    try {
      try {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
          wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, qtiOnly ? "vmbench:g0cq" : "vmbench:g0c");
          wl.setReferenceCounted(false);
          // 兜底：全量最多 270 秒（trace 55 + QTI 148 + abi 22 + 余量），QTI 单项最多 170 秒；正常结束就放
          wl.acquire(qtiOnly ? 170_000L : 270_000L);
        }
      } catch (Throwable ignored) {
        wl = null;
      }
      return qtiOnly ? runQtiOnlyInner(p) : runInner(p);
    } catch (Throwable t) {
      return error((qtiOnly ? "QTI 单项测试出错：" : "G0C 出错：") + t);
    } finally {
      try {
        if (wl != null && wl.isHeld()) wl.release();
      } catch (Throwable ignored) {
      }
      GpuProbe.release();
    }
  }

  private GpuProbe.Result error(String why) {
    String raw = GpuVerdict.compose("G0 FAIL probe.error reason=" + GpuVerdict.sanitize(why).replace(' ', '_'));
    return new GpuProbe.Result(raw, why, "ERROR", null);
  }

  /** 本进程现在算不算在前台（前台 / 前台服务 / 可见都算）。取不到就当在前台 */
  private boolean foregroundOk() {
    try {
      ActivityManager.RunningAppProcessInfo ri = new ActivityManager.RunningAppProcessInfo();
      ActivityManager.getMyMemoryState(ri);
      return ri.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
    } catch (Throwable t) {
      return true;
    }
  }

  /** 每个碰 GPU 的阶段之前、每次起新消费者之前查：不在前台（会被系统冻结，计时全乱）或手机已经偏烫就不继续。"" = 可以继续 */
  private String stageBlock() {
    if (!foregroundOk()) return "backgrounded";
    try {
      PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
      if (pm != null && Build.VERSION.SDK_INT >= 29 && pm.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE) return "thermal";
    } catch (Throwable ignored) {
    }
    return "";
  }

  /** 预检（计划 §2.2：不过就不起任何子进程）：返回 null = 通过（并往 java 里加 g0c.preflight 行），否则是给人看的原因 */
  private String preflight(List<String> java) {
    String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?";
    if (!abi.equals("arm64-v8a")) return "这台手机不是 arm64（" + abi + "），GPU 直通只做 arm64。";
    if (Build.VERSION.SDK_INT < 29) return "系统版本太低（Android " + Build.VERSION.RELEASE + "），G0C 需要 Android 10 以上。";
    // ---- 预检（计划 §2.2：不过就不起任何子进程）----
    long availMb = -1, totalMb = -1;
    try {
      ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
      ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
      if (am != null) {
        am.getMemoryInfo(mi);
        availMb = mi.availMem >> 20;
        totalMb = mi.totalMem >> 20;
        if (mi.lowMemory) return "系统正在报低内存，先别测（关掉一些后台应用再试）";
        if (availMb < PREFLIGHT_MIN_AVAIL_MB) return "可用内存只有 " + availMb + " MB（要 " + PREFLIGHT_MIN_AVAIL_MB + " MB 以上），先关掉一些后台应用再试";
      }
    } catch (Throwable ignored) {
    }
    int thermal = -1;
    try {
      PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
      if (pm != null) thermal = pm.getCurrentThermalStatus();
      if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) return "手机现在很烫（温控等级 " + thermal + "），凉一会儿再测";
    } catch (Throwable ignored) {
    }
    java.add("G0 INFO g0c.preflight mem_avail_mb=" + availMb + " mem_total_mb=" + totalMb + " thermal=" + thermal + " sdk=" + Build.VERSION.SDK_INT + " abi=" + abi);
    return null;
  }

  private static void step(GpuProbe.Progress p, String s) {
    try {
      if (p != null) p.step(s);
    } catch (Throwable ignored) {
    }
  }

  // ------------------------------------------------------------ 总流程

  private GpuProbe.Result runInner(GpuProbe.Progress p) {
    long t0 = System.currentTimeMillis();
    List<String> java = new ArrayList<>();
    String pe = preflight(java);
    if (pe != null) return error(pe);

    File root = new File(ctx.getFilesDir(), "g0c");
    GpuProbe.deleteTree(root);  // 每次用干净的目录：读之前不能留着上一次的文件
    root.mkdirs();
    File traceDir = new File(root, "trace"), qtiDir = new File(root, "qti");
    traceDir.mkdirs();
    qtiDir.mkdirs();

    // ---- 1 trace ----
    step(p, "GPU 直通 G0C 1/3：Vulkan 能力和 GL / Vulkan 各 120 帧（独立进程，约 30 秒）…");
    TraceOut tr = runTrace(traceDir, java);

    // ---- 2 qti ----
    List<String> qti = new ArrayList<>();
    String block = tr.hung ? "" : stageBlock();
    if (tr.hung) {
      java.add("G0 SKIP g0c.stage.qti reason=prior_hang");
    } else if (!block.isEmpty()) {
      java.add("G0 SKIP g0c.stage.qti reason=" + block);
    } else {
      step(p, "GPU 直通 G0C 2/3：图形缓冲句柄改写试验（独立进程，约 10 秒）…");
      qti = runQti(qtiDir, java);
    }

    // ---- 3 abi ----
    step(p, "GPU 直通 G0C 3/3：读驱动库的文件头（约几秒）…");
    String mapsArg = mapsArg(traceDir, java);
    String abiText = runAbi(mapsArg, java);

    java.add(GpuProbe.buildLine());
    // 顺序决定超限时丢谁：阶段行 → trace → qti → abi（abi 的 B 层明细在最后，先丢它）
    String body = GpuVerdict.composeCap(GpuVerdict.G0c.MAX_LINES, GpuVerdict.G0c.MAX_BYTES, true, String.join("\n", java), tr.text, String.join("\n", qti), abiText);
    Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(body);
    GpuVerdict.G0c.Result r = GpuVerdict.G0c.decide(m);
    String raw = body + GpuVerdict.G0c.verdictLine(r) + "\n";
    String summary = GpuVerdict.G0c.summary(m, r, deviceLine);
    File f = save(raw, t0);
    saveTrace(traceDir, t0);
    remember(r, m);
    return new GpuProbe.Result(raw, summary + (f != null ? "" : "\n（日志文件没存成）"), r.gate, f);
  }

  /** QTI 单项：预检 → QTI 阶段（同 G0C 里的 runQti）→ 判决（只看 qti.*）→ 存 logs/gpu-g0cq-*.txt（留 5 份）。G0C 的 trace / abi 这次不跑，所以不写 G0C 的总判决行 */
  private GpuProbe.Result runQtiOnlyInner(GpuProbe.Progress p) {
    long t0 = System.currentTimeMillis();
    List<String> java = new ArrayList<>();
    String pe = preflight(java);
    if (pe != null) return error(pe);
    File root = new File(ctx.getFilesDir(), "g0c");
    GpuProbe.deleteTree(root);
    root.mkdirs();
    File qtiDir = new File(root, "qti");
    qtiDir.mkdirs();
    List<String> qti = new ArrayList<>();
    String block = stageBlock();
    if (!block.isEmpty()) {
      java.add("G0 SKIP g0c.stage.qti reason=" + block);
    } else {
      step(p, "QTI 句柄单项测试：先在本进程自测，再起独立进程逐级观测、跑两遍改写试验（通常 30 到 60 秒）…");
      qti = runQti(qtiDir, java);
    }
    java.add("G0 INFO g0cq.run scope=qti_only ms=" + (System.currentTimeMillis() - t0));
    java.add(GpuProbe.buildLine());
    String body = GpuVerdict.composeCap(QTI_ONLY_MAX_LINES, QTI_ONLY_MAX_BYTES, true, String.join("\n", java), String.join("\n", qti));
    Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(body);
    GpuVerdict.G0c.Result r = GpuVerdict.G0c.decide(m);
    String summary = GpuVerdict.G0c.qtiOnlySummary(m, r, deviceLine);
    File f = save(body, t0, "gpu-g0cq-", "# GPU 直通 QTI 句柄单项测试 ", KEEP_QTI_FILES);
    rememberQti(r);
    return new GpuProbe.Result(body, summary + (f != null ? "" : "\n（日志文件没存成）"), "QTI_" + r.qti, f);
  }

  // ------------------------------------------------------------ 1 trace（:gputrace，K_MODE=1）

  private static final class TraceOut {
    String text = "";
    boolean hung;
  }

  /** 同 {@link GpuProbe} 的 runTrace，换成 G0C 模式 / 预算 / 行数上限；结束后一定按 pid 杀掉追踪进程（过滤器卸不掉） */
  private TraceOut runTrace(File dir, List<String> java) {
    TraceOut out = new TraceOut();
    long t = System.currentTimeMillis();
    File lib = new File(ctx.getApplicationInfo().nativeLibraryDir, "libgputrace.so");
    if (!lib.exists()) {
      java.add("G0 SKIP g0c.stage.trace reason=no_lib");
      out.text = "G0 SKIP trace.g0c.run reason=no_lib\n";
      return out;
    }
    final CountDownLatch end = new CountDownLatch(1);
    final AtomicBoolean sent = new AtomicBoolean();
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
        // 只发一次：进程死了而绑定还在时系统会自动重启服务并再回调这里，那样会在新的受过滤进程里再跑一遍 40 秒的负载
        if (!sent.compareAndSet(false, true)) return;
        try {
          Message m = Message.obtain(null, GpuTraceService.MSG_RUN);
          Bundle d = new Bundle();
          d.putString(GpuTraceService.K_OUT, dir.getAbsolutePath());
          d.putInt(GpuTraceService.K_BUDGET, TRACE_BUDGET_MS);
          d.putInt(GpuTraceService.K_FLAGS, GpuTraceNative.FLAGS_G0C);
          d.putInt(GpuTraceService.K_MODE, GpuTraceService.MODE_G0C);
          m.setData(d);
          m.replyTo = me;
          new Messenger(b).send(m);
        } catch (Throwable e) {
          end.countDown();
        }
      }

      @Override
      public void onServiceDisconnected(ComponentName n) {
        synchronized (disconnected) {
          disconnected[0] = true;
        }
        end.countDown();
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
      java.add("G0 SKIP g0c.stage.trace reason=bind_failed");
      out.text = "G0 SKIP trace.g0c.run reason=bind_failed\n";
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
    // 先解绑（否则进程一死系统就按 BIND_AUTO_CREATE 把服务拉起来重跑），再按 pid 杀（pid 是服务自己报的文本：校验不是本进程且 cmdline 以 :gputrace 结尾）
    try {
      ctx.unbindService(conn);
    } catch (Throwable ignored) {
    }
    boolean pidRefused = false, unkillable = false;
    if (pidv > 0) {
      // pid 是服务自己报的文本：cmdline 以 :gputrace 结尾才杀；cmdline 读不到时再用系统的进程表核对（同 uid、进程名以 :gputrace 结尾）
      if (isProcess(pidv, ":gputrace") || isRunningAppProcess(pidv, ":gputrace")) {
        killPid(pidv);
        unkillable = !waitGone(pidv, ":gputrace", 3000);
      } else pidRefused = true;
    }
    if (unkillable) {
      GpuProbe.markStuck();  // 卡在内核里杀不掉：这个 App 进程里不再碰 GPU，要重启 App
      out.hung = true;
      java.add("G0 INFO g0c.stage.trace kill=failed reason=still_alive advice=restart_app");
    }
    String via = "msg";
    if (got == null || got.isEmpty()) {
      via = "file";
      got = GpuProbe.readSmall(new File(dir, "trace-lines.txt"), TRACE_READ_BYTES);
    }
    long ms = System.currentTimeMillis() - t;
    if (pidRefused) java.add("G0 INFO g0c.stage.trace kill=skipped reason=pid_not_gputrace");
    if (got == null || got.isEmpty()) {
      out.hung = !died;  // 进程还活着却没有任何输出 = 挂在驱动里
      java.add("G0 FAIL g0c.stage.trace reason=" + (ended ? "died_no_output" : "timeout") + " ms=" + ms + (pidv > 0 ? "" : " no_hello=1"));
      out.text = "G0 FAIL trace.g0c.run reason=no_result" + (ended ? "_died" : "_timeout") + "\n";
      return out;
    }
    GpuVerdict.Rec run = GpuVerdict.parse(got).get("trace.g0c.run");
    boolean ok = run != null && run.status.equals("PASS");
    String why = ok ? "" : run == null ? " reason=no_run_line" : (run.get("reason").isEmpty() ? "" : " reason=" + GpuVerdict.G0c.reasonWord(run.get("reason")));
    if (ok && !ended) why = " reason=timeout";
    java.add((ok && ended ? "G0 PASS" : "G0 FAIL") + " g0c.stage.trace via=" + via + " ms=" + ms + why);
    out.text = GpuProbe.capLines(got, TRACE_MAX_LINES, TRACE_MAX_BYTES);
    return out;
  }

  // ------------------------------------------------------------ maps 与 3 abi（libgpuabi.so）

  /** 给 abi 的 maps 文件：trace 阶段写的（GL + VK + AHB 都跑过，最全）→ G0A 留下的（< 30 天）→ 没有（"-"，原生退回静态清单） */
  private String mapsArg(File traceDir, List<String> java) {
    try {
      File f = new File(traceDir, "maps-vendor.txt");
      if (f.isFile() && f.length() > 0) return f.getAbsolutePath();
      File g = new File(new File(ctx.getFilesDir(), "g0"), "maps.txt");
      if (g.isFile() && g.length() > 0 && System.currentTimeMillis() - g.lastModified() < 30L * 24 * 3600 * 1000) return g.getAbsolutePath();
    } catch (Throwable ignored) {
    }
    return "-";
  }

  private String runAbi(String mapsArg, List<String> java) {
    long t = System.currentTimeMillis();
    File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libgpuabi.so");
    String src = mapsArg.equals("-") ? "none" : mapsArg.contains("/g0c/") ? "trace" : "g0a";
    if (!bin.exists()) {
      java.add("G0 SKIP g0c.stage.abi reason=missing maps=" + src);
      return "";
    }
    final List<String> got = new ArrayList<>();
    final int[] dropped = new int[1];
    Process pr = null;
    Integer exit = null;
    boolean timedOut = false;
    try {
      pr = new ProcessBuilder(bin.getPath(), mapsArg, String.valueOf(ABI_BUDGET_MS)).redirectErrorStream(true).start();
      final Process fp = pr;
      Thread rd = new Thread(() -> {
        int bytes = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
          String l;
          while ((l = r.readLine()) != null) {
            if (l.length() > EXE_MAX_LINE) l = l.substring(0, EXE_MAX_LINE);
            synchronized (got) {
              if (!l.startsWith("G0 ")) continue;
              if (got.size() >= ABI_MAX_LINES || bytes + l.length() + 1 > ABI_MAX_BYTES) {
                dropped[0]++;
                continue;
              }
              bytes += l.length() + 1;
              got.add(l);
            }
          }
        } catch (Throwable ignored) {
        }
      }, "gpuc-abi-read");
      rd.setDaemon(true);
      rd.start();
      long end = t + ABI_WAIT_MS;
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
      if (exit == null) {
        timedOut = true;
        GpuProbe.kill(pr);
      }
      try {
        rd.join(exit == null ? 500 : 1000);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
    } catch (Throwable e) {
      if (pr != null) GpuProbe.kill(pr);
      java.add("G0 FAIL g0c.stage.abi reason=" + e.getClass().getSimpleName() + " maps=" + src);
    }
    long ms = System.currentTimeMillis() - t;
    boolean done = false;
    StringBuilder sb = new StringBuilder();
    synchronized (got) {
      for (String l : got) {
        if (l.startsWith("G0 done")) done = true;
        sb.append(l).append('\n');
      }
      if (dropped[0] > 0) sb.append("G0 INFO truncated lines=").append(dropped[0]).append(" part=abi\n");
    }
    if (exit != null || timedOut) {
      if (timedOut) java.add("G0 FAIL g0c.stage.abi reason=timeout ms=" + ms + " maps=" + src);
      else if (exit != 0) java.add("G0 FAIL g0c.stage.abi exit=" + exit + " ms=" + ms + " maps=" + src);
      else if (!done) java.add("G0 FAIL g0c.stage.abi reason=no_done exit=0 ms=" + ms + " maps=" + src);
      else java.add("G0 PASS g0c.stage.abi exit=0 ms=" + ms + " maps=" + src);
    }
    return sb.toString();
  }

  // ------------------------------------------------------------ 2 qti（主进程生产者 + :gpuqti 消费者）

  /** 一次消费者进程的结果 */
  private static final class Spawn {
    /** 消费者返回的行（"done planned=.. next=.." 或 "G0 FAIL|SKIP qti.cons ..."）；没有 = 进程没返回就没了 */
    String done;
    /** 进程自己死了（服务断开）；false 且 done == null 表示 Java 等不下去了，我们杀的 */
    boolean died;
    long pid = -1;
    long endAt;
    /** 杀了以后 3 秒内 /proc 里还在（卡在内核里）：不能再起新的 */
    boolean unkillable;
  }

  /** 返回 G0 行（qti.prod / 梯子 / 两遍的元信息、试验、汇总 / 判决 / 诊断 / 证据）；阶段行加进 java。G0C 全量和「QTI 单项」共用这一个方法 */
  private List<String> runQti(File dir, List<String> java) {
    long t0 = System.currentTimeMillis();
    List<String> none = new ArrayList<>();
    if (!GpuQtiNative.available()) {
      java.add("G0 SKIP g0c.stage.qti reason=no_lib");
      none.add("G0 SKIP qti.prod reason=no_lib");
      return none;
    }
    // ---- 生产者：主进程里分配 + 序列化（只做 allocate / send / recv，G0A / G0B 已经在主进程里做过同类调用）；放在线程里，卡住就放弃等待 ----
    final int[] rc = {Integer.MIN_VALUE};
    final CountDownLatch produced = new CountDownLatch(1);
    Thread th = new Thread(() -> {
      try {
        rc[0] = GpuQtiNative.produce(dir.getAbsolutePath(), 1080, 2376);
      } catch (Throwable e) {
        rc[0] = -99;
      }
      produced.countDown();
    }, "gpuc-qti-produce");
    th.setDaemon(true);
    th.start();
    boolean ok = false;
    try {
      ok = produced.await(QTI_PRODUCE_WAIT_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!ok) {
      GpuProbe.markStuck();  // 分配 / 序列化卡在 gralloc 里：这个进程里不再跑探路，要重启 App
      java.add("G0 FAIL g0c.stage.qti reason=produce_timeout advice=restart_app ms=" + (System.currentTimeMillis() - t0));
      none.add("G0 FAIL qti.prod reason=produce_timeout");
      return none;
    }
    String info = "";
    try {
      info = GpuQtiNative.info();
    } catch (Throwable ignored) {
    }
    boolean stuck = false;
    try {
      byte[] pay = GpuQtiNative.payload();
      int[] pinfo = GpuQtiNative.prodInfo();
      if (rc[0] != 0 || pay == null || pinfo == null || pinfo.length < 4) {
        java.add("G0 FAIL g0c.stage.qti reason=produce_failed rc=" + rc[0] + " ms=" + (System.currentTimeMillis() - t0));
        List<String> out = new ArrayList<>();
        for (String l : String.valueOf(info).split("\n")) if (l.startsWith("G0 ")) out.add(l);
        if (out.isEmpty()) out.add("G0 FAIL qti.prod reason=produce_failed");
        return out;
      }
      byte[] payq = null;
      try {
        payq = GpuQtiNative.payloadQ();
      } catch (Throwable ignored) {
      }
      QtiResult qr = qtiFlow(dir, java, t0, pay, payq, pinfo, info);
      stuck = qr.stuck;
      return qr.lines;
    } finally {
      // 生产者线程卡在 GL / 分配里时不能释放它手里的缓冲（会在别的线程用着的时候被释放）：泄漏一点，要重启 App
      if (!stuck) {
        try {
          GpuQtiNative.release();
        } catch (Throwable ignored) {
        }
      }
    }
  }

  private static final class QtiResult {
    List<String> lines = new ArrayList<>();
    boolean stuck;
  }

  private static boolean stOk(String st) {
    return st != null && (st.equals("ok") || st.startsWith("okv"));
  }

  /** 读梯子文件并把已知的死亡盖上去（梯子进程死在某级里 = 那一级只有 B 没有 E） */
  private static GpuVerdict.G0c.QtiLadder readLadder(File f, String[] dead, String[] deadDet) {
    GpuVerdict.G0c.QtiLadder l = GpuVerdict.G0c.QtiLadder.parse(GpuProbe.readSmall(f, QTI_READ_BYTES), dead);
    for (int r = 0; r < GpuVerdict.G0c.NRG; r++) if (dead[r] != null && !dead[r].isEmpty() && deadDet[r] != null) l.det[r] = deadDet[r];
    return l;
  }

  /** 梯子 + A 遍 + Q 遍（流程和 gpuqti_host_test.c 的 drive() 一一对应；主机自检用假的 mapper 跑过同一套流程） */
  private QtiResult qtiFlow(File dir, List<String> java, long t0, byte[] pay, byte[] payq, int[] pinfo, String info) {
    final long end = t0 + QTI_STAGE_MS;
    final int nrg = GpuVerdict.G0c.NRG;
    QtiResult res = new QtiResult();
    GpuVerdict.G0c.QtiFlow f = new GpuVerdict.G0c.QtiFlow();
    f.prodText = info;
    String why = "";
    final File ladFile = new File(dir, "qti-ladder.txt");
    final String[] dead = new String[nrg], deadDet = new String[nrg];

    // ---- 生产者进程里的 p.self / p.reimp（主进程，放在线程里，卡住就放弃：这个进程里不再跑探路）----
    final CountDownLatch sdone = new CountDownLatch(1);
    Thread st = new Thread(() -> {
      try {
        GpuQtiNative.selfCheck(dir.getAbsolutePath());
      } catch (Throwable ignored) {
      }
      sdone.countDown();
    }, "gpuc-qti-self");
    st.setDaemon(true);
    st.start();
    boolean selfDone = false;
    try {
      selfDone = sdone.await(QTI_SELF_WAIT_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    GpuVerdict.G0c.QtiLadder lad = readLadder(ladFile, dead, deadDet);
    if (!selfDone) {
      GpuProbe.markStuck();
      res.stuck = true;
      why = "selfcheck_timeout";
      if (lad.openRung >= 0) {
        dead[lad.openRung] = "tmo";
        deadDet[lad.openRung] = "-";
        lad = readLadder(ladFile, dead, deadDet);
      }
    }
    int flags = stOk(lad.st[GpuVerdict.G0c.RG_PSELF]) ? 1 : 0;

    // ---- 梯子：消费者进程里逐级独立观测（最多 4 个进程；死在某级里就从下一级续）----
    int start = 0;
    boolean unkillable = false;
    while (!res.stuck && f.ladSpawns < QTI_LADDER_SPAWNS && start < GpuVerdict.G0c.CRUNG.length) {
      long left = end - System.currentTimeMillis();
      if (left < QTI_MIN_SPAWN_MS) {
        if (why.isEmpty()) why = "budget";
        break;
      }
      String block = stageBlock();
      if (!block.isEmpty()) {
        if (why.isEmpty()) why = block;
        break;
      }
      f.ladSpawns++;
      int budget = (int) Math.min(QTI_LADDER_MS, Math.max(3000, left - 4000));
      Spawn sp = runConsumer(GpuQtiService.OP_LADDER, dir, pay, payq, pinfo, false, start, 1, budget, budget + 6000, 0, flags);
      lad = readLadder(ladFile, dead, deadDet);
      if (sp.unkillable) {
        unkillable = true;
        GpuProbe.markStuck();
        if (why.isEmpty()) why = "unkillable";
        break;
      }
      if (sp.done != null) {
        if (!sp.done.startsWith("done")) {
          if (why.isEmpty()) why = "ladder_" + reasonOf(sp.done);
        } else if (sp.done.contains("stopped=budget") && why.isEmpty()) why = "budget";
        break;
      }
      int open = lad.openRung;
      if (open < 0) {
        // 一级都没开始就死了（加载库 / EGL 初始化 / 写文件）：记一次崩溃或超时，不再重试
        if (sp.died) f.ladCrashes++;
        else f.ladTimeouts++;
        if (why.isEmpty()) why = "ladder_no_start";
        break;
      }
      int[] how = classifyDeath(sp, ladFile);
      boolean tmo = how[0] == GpuVerdict.G0c.R_TMO;
      dead[open] = tmo ? "tmo" : "crash";
      deadDet[open] = tmo ? "-" : signalName(how[1]);
      if (tmo) f.ladTimeouts++;
      else f.ladCrashes++;
      lad = readLadder(ladFile, dead, deadDet);
      for (int i = 0; i < GpuVerdict.G0c.CRUNG.length; i++) if (GpuVerdict.G0c.CRUNG[i] == open) start = i + 1;
    }
    f.ladder = lad;
    f.ladderText = String.valueOf(GpuProbe.readSmall(ladFile, QTI_READ_BYTES));
    if (f.ladderText.equals("null")) f.ladderText = "";

    // ---- 选 A 遍的使用级别（和 drive_mode 一样）：c.imp 通过才上 GL（有 okv<n> 就带变体），c.nocl 通过用「只读」，否则写；c.imp 不通过就停在导入级 ----
    int use = GpuVerdict.G0c.UM_IMPORT, variant = 0;
    String ci = lad.st[GpuVerdict.G0c.RG_CIMP];
    if (stOk(ci)) {
      if (ci.length() >= 4 && ci.charAt(2) == 'v') variant = Math.max(0, Math.min(2, ci.charAt(3) - '0'));
      use = stOk(lad.st[GpuVerdict.G0c.RG_CNOCL]) ? GpuVerdict.G0c.UM_GLR : GpuVerdict.G0c.UM_GLW;
    }

    // ---- A 遍（GPU 缓冲）和 Q 遍（可锁缓冲，目录 q/）----
    String whyA = "", whyQ = "";
    if (res.stuck || unkillable) {
      f.a = new GpuVerdict.G0c.QtiPass();
      f.a.mode = use;
      f.a.variant = variant;
    } else {
      String[] w = new String[1];
      f.a = passWithFallback(dir, pay, pinfo, false, use, variant, end - (payq != null ? 15_000 : 0), QTI_A_MS, w);
      whyA = w[0];
      if (f.a.run.unkillable) unkillable = true;
      if (payq != null && !unkillable) {
        File qd = new File(dir, "q");
        qd.mkdirs();
        f.q = passWithFallback(qd, payq, pinfo, true, GpuVerdict.G0c.UM_LOCK, 0, end, QTI_Q_MS, w);
        whyQ = w[0];
        if (f.q.run.unkillable) unkillable = true;
      }
    }
    if (!unkillable && !res.stuck) postCheck(dir, f.a.run);
    f.a.meta = f.a.meta == null ? "" : f.a.meta;
    long ms = System.currentTimeMillis() - t0;
    if (why.isEmpty()) why = whyA;
    if (why.isEmpty() && !whyQ.isEmpty()) why = "q_" + whyQ;
    if (why.isEmpty() && f.a.run.post.equals("fail")) why = "post_alloc_failed";
    java.add((why.isEmpty() ? "G0 PASS" : "G0 FAIL") + " g0c.stage.qti spawns=" + f.a.run.spawns + " crashes=" + f.a.run.crashes + " timeouts=" + f.a.run.timeouts + " ms=" + ms + " lad_spawns=" + f.ladSpawns
        + " lad_crashes=" + f.ladCrashes + " lad_timeouts=" + f.ladTimeouts + " q_spawns=" + (f.q == null ? 0 : f.q.run.spawns) + (why.isEmpty() ? "" : " reason=" + GpuVerdict.G0c.reasonWord(why)));
    res.lines = capList(GpuVerdict.G0c.qtiLines(f), QTI_MAX_LINES, QTI_MAX_BYTES);
    return res;
  }

  /** modeFull = 使用级别 | GL 变体 << MODE_VAR_SHIFT | (Q 计划 ? MODE_QPLAN : 0)（和 gpuqti_core.h 一致） */
  private static int modeFull(int use, int variant, boolean q) {
    return use | (variant << GpuVerdict.G0c.MODE_VAR_SHIFT) | (q ? GpuVerdict.G0c.MODE_QPLAN : 0);
  }

  /** 跑一遍；对照（计划第 1 个试验）在 GPU / 可锁级别「导入通过、使用失败」（NOUSE / BADC）就把整遍在导入级重跑一次（记下第一次的结果码和原因） */
  private GpuVerdict.G0c.QtiPass passWithFallback(File pdir, byte[] pay, int[] pinfo, boolean q, int use, int variant, long end, int capMs, String[] whyOut) {
    GpuVerdict.G0c.QtiPass ps = new GpuVerdict.G0c.QtiPass();
    ps.mode = use;
    ps.variant = variant;
    whyOut[0] = runPass(pdir, pay, pinfo, q, modeFull(use, variant, q), Math.min(end, System.currentTimeMillis() + capMs), ps);
    int c1 = ps.t.r[1][1];
    if (!ps.run.unkillable && use != GpuVerdict.G0c.UM_IMPORT && (c1 == GpuVerdict.G0c.R_NOUSE || c1 == GpuVerdict.G0c.R_BADC)) {
      GpuVerdict.G0c.QtiPass first = ps;
      ps = new GpuVerdict.G0c.QtiPass();
      ps.mode = GpuVerdict.G0c.UM_IMPORT;
      ps.variant = 0;
      ps.fellBack = true;
      ps.firstCtrl = c1;
      ps.firstErr = first.t.err[1][1] == null ? "-" : first.t.err[1][1];
      whyOut[0] = runPass(pdir, pay, pinfo, q, modeFull(GpuVerdict.G0c.UM_IMPORT, 0, q), Math.min(end, System.currentTimeMillis() + capMs), ps);
    }
    return ps;
  }

  /**
   * 一遍：消费者可能被改写的句柄弄崩，所以每次死亡后读试验文件、按 pid 杀、换新进程从下一个试验续跑，最多 {@code 1 + MAX_RESPAWN} 个进程。
   * 结果放进 ps（t / run / meta）；返回「没跑完」的理由（空 = 跑完了）。每遍开始前先删掉这个目录里上一遍的试验 / 元信息文件。
   */
  private String runPass(File pdir, byte[] pay, int[] pinfo, boolean q, int mode, long passEnd, GpuVerdict.G0c.QtiPass ps) {
    pdir.mkdirs();
    final File trialsFile = new File(pdir, "qti-trials.txt"), metaFile = new File(pdir, "qti-meta.txt");
    trialsFile.delete();
    metaFile.delete();
    final long t0 = System.currentTimeMillis();
    final GpuVerdict.G0c.QtiRun run = new GpuVerdict.G0c.QtiRun();
    ps.run = run;
    final List<int[]> deaths = new ArrayList<>();  // {idx, rep, code}
    final List<String> deathErr = new ArrayList<>();
    GpuVerdict.G0c.QtiTrials tf = new GpuVerdict.G0c.QtiTrials();
    int sidx = 0, srep = 1;
    boolean budgetStop = false;
    String reason = "";
    while (true) {
      long left = passEnd - System.currentTimeMillis();
      if (left < QTI_MIN_SPAWN_MS) {
        budgetStop = true;
        break;
      }
      if (run.spawns >= 1 + GpuVerdict.G0c.MAX_RESPAWN) {
        run.respawnCap = true;
        break;
      }
      String block = stageBlock();
      if (!block.isEmpty()) {
        reason = block;
        break;
      }
      run.spawns++;
      if (sidx > 0) run.resumedAt.add(sidx);
      int budget = (int) Math.max(3000, left - 4000);
      Spawn sp = runConsumer(GpuQtiService.OP_CONSUME, pdir, pay, null, pinfo, q, sidx, srep, budget, (int) Math.min(left, budget + 6000), mode, 0);
      tf = GpuVerdict.G0c.QtiTrials.parse(GpuProbe.readSmall(trialsFile, QTI_READ_BYTES));
      for (int i = 0; i < deaths.size(); i++) tf.applyDeath(deaths.get(i)[0], deaths.get(i)[1], deaths.get(i)[2], deathErr.get(i));
      if (sp.unkillable) {
        run.unkillable = true;
        reason = "unkillable";
        GpuProbe.markStuck();
        break;
      }
      if (sp.done != null) {
        if (sp.done.startsWith("done")) {
          if (sp.done.contains("stopped=budget")) budgetStop = true;
          else if (sp.done.contains("stopped=prime_fail")) {
            run.primeFail = true;
            reason = "prime_fail";
          } else if (sp.done.contains("stopped=respawn")) {
            // 非 OK 结果后 / 每 20 次试验后主动退出：下一个进程从试验文件里第一个没结果的位置继续
            int[] nx = tf.next();
            if (tf.nplan > 0 && nx[0] <= tf.nplan) {
              sidx = nx[0];
              srep = nx[1];
              continue;
            }
          }
        } else {
          run.consLine = sp.done;
          reason = "cons_" + reasonOf(sp.done);
        }
        break;
      }
      // 进程没返回就没了（崩溃 / 看门狗 / 我们等不下去杀了它）
      if (tf.pendIdx > 0) {
        int idx = tf.pendIdx, rep = tf.pendRep;
        int[] how = classifyDeath(sp, trialsFile);  // {code}
        String name = how[0] == GpuVerdict.G0c.R_TMO ? (sp.died ? "watchdog" : "java_timeout") : signalName(how[1]);
        int[] nx = tf.death(how[0], name);
        deaths.add(new int[] {idx, rep, how[0]});
        deathErr.add(name);
        if (how[0] == GpuVerdict.G0c.R_TMO) run.timeouts++;
        else run.crashes++;
        sidx = nx[0];
        srep = nx[1];
      } else {
        // 准备阶段（加载库 / EGL 初始化 / 写计划）就死了或卡了：从头来（计划行已写则从第一个没结果的继续）
        if (sp.died) run.crashes++;
        else run.timeouts++;
        int[] nx = tf.next();
        sidx = tf.nplan == 0 ? 0 : nx[0];
        srep = tf.nplan == 0 ? 1 : nx[1];
      }
      if (tf.nplan > 0 && sidx > tf.nplan) break;  // 最后一个试验也死过了：没有下一个了
    }
    run.ms = System.currentTimeMillis() - t0;
    ps.t = tf;
    String meta = GpuProbe.readSmall(metaFile, QTI_READ_BYTES);
    ps.meta = meta == null ? "" : meta;
    return run.respawnCap ? "respawn_cap" : budgetStop ? "budget" : reason;
  }

  /** 消费者阶段结束后在主进程里新分配 + 释放一块小 AHardwareBuffer：确认系统的分配器 / mapper 还好（试验用的是被改写的句柄，不能留一个坏掉的系统） */
  private void postCheck(File dir, GpuVerdict.G0c.QtiRun run) {
    long t = System.currentTimeMillis();
    try {
      GpuQtiNative.release();
    } catch (Throwable ignored) {
    }
    final File pd = new File(dir, "post");
    pd.mkdirs();
    final int[] rc = {Integer.MIN_VALUE};
    final CountDownLatch done = new CountDownLatch(1);
    Thread th = new Thread(() -> {
      try {
        rc[0] = GpuQtiNative.produce(pd.getAbsolutePath(), 64, 64);
      } catch (Throwable e) {
        rc[0] = -99;
      }
      done.countDown();
    }, "gpuc-qti-post");
    th.setDaemon(true);
    th.start();
    boolean ok = false;
    try {
      ok = done.await(6000, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!ok) GpuProbe.markStuck();
    run.post = ok && rc[0] == 0 ? "ok" : "fail";
    run.postMs = System.currentTimeMillis() - t;
    try {
      if (ok) GpuQtiNative.release();
    } catch (Throwable ignored) {
    }
  }

  private static String reasonOf(String line) {
    int at = line.indexOf("reason=");
    if (at < 0) return "unknown";
    int e = line.indexOf(' ', at);
    return GpuVerdict.G0c.reasonWord(e < 0 ? line.substring(at + 7) : line.substring(at + 7, e));
  }

  private static List<String> capList(List<String> in, int maxLines, int maxBytes) {
    List<String> out = new ArrayList<>();
    int bytes = 0, dropped = 0;
    for (String l : in) {
      if (out.size() >= maxLines - 1 || bytes + l.length() + 1 > maxBytes - 80) {
        dropped++;
        continue;
      }
      bytes += l.length() + 1;
      out.add(l);
    }
    if (dropped > 0) out.add("G0 INFO truncated lines=" + dropped + " part=qti");
    return out;
  }

  /**
   * 消费者死了：判 CRASH 还是 TMO。优先用系统记的退出原因（API 30 起 ApplicationExitInfo：退出码 97 = 看门狗，信号 = 崩溃）；
   * 拿不到就看试验文件最后一次写入（开始行）离断开多久：≥ 2.7 秒当超时。Java 自己等不下去杀的（sp.died=false）一律 TMO。返回 {码, 信号号（0 = 未知）}
   */
  private int[] classifyDeath(Spawn sp, File trialsFile) {
    if (!sp.died) return new int[] {GpuVerdict.G0c.R_TMO, 0};
    if (Build.VERSION.SDK_INT >= 30 && sp.pid > 0) {
      try {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        for (int i = 0; i < 5 && am != null; i++) {
          List<ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(ctx.getPackageName(), (int) sp.pid, 1);
          if (l != null && !l.isEmpty()) {
            ApplicationExitInfo e = l.get(0);
            int reason = e.getReason(), st = e.getStatus();
            if (reason == ApplicationExitInfo.REASON_EXIT_SELF && st == 97) return new int[] {GpuVerdict.G0c.R_TMO, 0};
            if (reason == ApplicationExitInfo.REASON_SIGNALED || reason == ApplicationExitInfo.REASON_CRASH_NATIVE) return new int[] {GpuVerdict.G0c.R_CRASH, st};
            if (reason == ApplicationExitInfo.REASON_CRASH) return new int[] {GpuVerdict.G0c.R_CRASH, 0};
            break;  // 别的原因（被系统回收等）：用时间兜底
          }
          Thread.sleep(300);
        }
      } catch (Throwable ignored) {
      }
    }
    long age = sp.endAt - trialsFile.lastModified();
    return new int[] {age >= TRIAL_WATCHDOG_MS ? GpuVerdict.G0c.R_TMO : GpuVerdict.G0c.R_CRASH, 0};
  }

  static String signalName(int sig) {
    switch (sig) {
      case 4:
        return "SIGILL";
      case 5:
        return "SIGTRAP";
      case 6:
        return "SIGABRT";
      case 7:
        return "SIGBUS";
      case 8:
        return "SIGFPE";
      case 9:
        return "SIGKILL";
      case 11:
        return "SIGSEGV";
      case 15:
        return "SIGTERM";
      case 31:
        return "SIGSYS";
      default:
        return sig > 0 ? "SIG" + sig : "-";
    }
  }

  /**
   * 绑一个新的 :gpuqti 进程，发一次 MSG_RUN（payload + 新 dup 的 fd），等 DONE / 断开 / waitMs；结束后解绑并按 pid 杀掉这个进程（下一次要新进程）。
   * op = OP_LADDER：梯子（sidx = 从 CRUNG 的第几级开始，flags bit0 = p.self 通过），带两块缓冲；op = OP_CONSUME：一遍试验（q = 用可锁缓冲 Q 的载荷和 fd，mode = 使用级别 | 变体 | Q 计划）
   */
  private Spawn runConsumer(int op, File dir, byte[] pay, byte[] payq, int[] pinfo, boolean q, int sidx, int srep, int budgetMs, int waitMs, int mode, int flags) {
    final Spawn sp = new Spawn();
    final CountDownLatch end = new CountDownLatch(1);
    final AtomicBoolean sent = new AtomicBoolean();
    final AtomicReference<String> lines = new AtomicReference<>(), pid = new AtomicReference<>();
    final boolean[] disconnected = new boolean[1];
    Handler h = new Handler(Looper.getMainLooper(), msg -> {
      Bundle b = msg.getData();
      if (msg.what == GpuQtiService.MSG_HELLO && b != null) pid.set(b.getString(GpuQtiService.K_PID));
      else if (msg.what == GpuQtiService.MSG_DONE && b != null) {
        lines.set(b.getString(GpuQtiService.K_LINES, ""));
        end.countDown();
      }
      return true;
    });
    final Messenger me = new Messenger(h);
    ServiceConnection conn = new ServiceConnection() {
      @Override
      public void onServiceConnected(ComponentName n, IBinder b) {
        if (!sent.compareAndSet(false, true)) return;  // 进程死了又被系统拉起来时不再发（那是另一个没人要的新进程）
        ArrayList<ParcelFileDescriptor> pfds = new ArrayList<>(), qfdl = new ArrayList<>();
        try {
          int[] fds = op == GpuQtiService.OP_CONSUME && q ? GpuQtiNative.fdsQ() : GpuQtiNative.fds();
          if (fds != null) for (int fd : fds) pfds.add(ParcelFileDescriptor.adoptFd(fd));
          if (op == GpuQtiService.OP_LADDER) {
            int[] qf = GpuQtiNative.fdsQ();
            if (qf != null) for (int fd : qf) qfdl.add(ParcelFileDescriptor.adoptFd(fd));
          }
          Message m = Message.obtain(null, GpuQtiService.MSG_RUN);
          Bundle d = new Bundle();
          d.putString(GpuQtiService.K_OUT, dir.getAbsolutePath());
          d.putInt(GpuQtiService.K_OP, op);
          d.putByteArray(GpuQtiService.K_PAY, pay);
          if (payq != null) d.putByteArray(GpuQtiService.K_PAYQ, payq);
          d.putParcelableArrayList(GpuQtiService.K_FDS, pfds);
          if (!qfdl.isEmpty()) d.putParcelableArrayList(GpuQtiService.K_FDSQ, qfdl);
          d.putIntArray(GpuQtiService.K_INFO, pinfo);
          d.putInt(GpuQtiService.K_SIDX, sidx);
          d.putInt(GpuQtiService.K_SREP, srep);
          d.putInt(GpuQtiService.K_BUDGET, budgetMs);
          d.putInt(GpuQtiService.K_MODE, mode);
          d.putInt(GpuQtiService.K_FLAGS, flags);
          m.setData(d);
          m.replyTo = me;
          new Messenger(b).send(m);
        } catch (Throwable e) {
          end.countDown();
        } finally {
          for (ParcelFileDescriptor p : pfds) {
            try {
              p.close();  // 主进程这一份关掉（binder 事务里已经带过去了）
            } catch (Throwable ignored) {
            }
          }
          for (ParcelFileDescriptor p : qfdl) {
            try {
              p.close();
            } catch (Throwable ignored) {
            }
          }
        }
      }

      @Override
      public void onServiceDisconnected(ComponentName n) {
        synchronized (disconnected) {
          disconnected[0] = true;
        }
        end.countDown();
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
      bound = ctx.bindService(new Intent(ctx, GpuQtiService.class), conn, Context.BIND_AUTO_CREATE);
    } catch (Throwable e) {
      // 按没绑上处理
    }
    if (!bound) {
      sp.done = "G0 SKIP qti.cons reason=bind_failed";
      sp.endAt = System.currentTimeMillis();
      return sp;
    }
    try {
      end.await(waitMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    sp.endAt = System.currentTimeMillis();
    synchronized (disconnected) {
      sp.died = disconnected[0];
    }
    String got = lines.get();
    if (got != null && !got.isEmpty()) sp.done = got.trim();
    try {
      if (pid.get() != null) sp.pid = Long.parseLong(pid.get());
    } catch (NumberFormatException ignored) {
    }
    // 解绑（否则系统会把死掉的服务拉起来），再按 pid 杀（cmdline 以 :gpuqti 结尾才杀），等它真没了
    try {
      ctx.unbindService(conn);
    } catch (Throwable ignored) {
    }
    if (sp.pid > 0 && (isProcess(sp.pid, ":gpuqti") || isRunningAppProcess(sp.pid, ":gpuqti"))) {
      killPid(sp.pid);
      sp.unkillable = !waitGone(sp.pid, ":gpuqti", 3000);
    }
    if (sp.done == null && !sp.died && sp.pid <= 0) sp.died = true;  // 连 HELLO 都没收到又没断开：不知道，按「自己死了」处理（走时间兜底）
    return sp;
  }

  /** pid 是不是本 App 的某个子进程：不能是自己，cmdline（以 NUL 结尾的进程名）要以 suffix 结尾 */
  static boolean isProcess(long pid, String suffix) {
    try {
      if (pid <= 0 || pid > Integer.MAX_VALUE || pid == android.os.Process.myPid()) return false;
      String c = GpuProbe.readSmall(new File("/proc/" + pid + "/cmdline"), 512);
      if (c == null) return false;
      int z = c.indexOf('\0');
      if (z >= 0) c = c.substring(0, z);
      return c.endsWith(suffix);
    } catch (Throwable e) {
      return false;
    }
  }

  /** 等 pid 从 /proc 里消失（cmdline 不再以 suffix 结尾）；ms 内还在返回 false */
  private static boolean waitGone(long pid, String suffix, int ms) {
    long end = System.currentTimeMillis() + ms;
    while (isProcess(pid, suffix)) {
      if (System.currentTimeMillis() >= end) return false;
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return !isProcess(pid, suffix);
      }
    }
    return true;
  }

  /** 系统进程表里有没有 pid 这个本 App 的进程、名字以 suffix 结尾（isProcess 读 /proc 失败时的补充核对） */
  private boolean isRunningAppProcess(long pid, String suffix) {
    try {
      ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
      List<ActivityManager.RunningAppProcessInfo> l = am == null ? null : am.getRunningAppProcesses();
      if (l == null || pid == android.os.Process.myPid()) return false;
      for (ActivityManager.RunningAppProcessInfo ri : l) if (ri.pid == pid && ri.processName != null && ri.processName.endsWith(suffix)) return true;
    } catch (Throwable ignored) {
    }
    return false;
  }

  private static void killPid(long pid) {
    try {
      android.os.Process.killProcess((int) pid);
    } catch (Throwable ignored) {
    }
  }

  // ------------------------------------------------------------ 存文件和缓存

  private File save(String raw, long t0) {
    return save(raw, t0, "gpu-g0c-", "# GPU 直通 G0C 测量 ", KEEP_FILES);
  }

  private File save(String raw, long t0, String prefix, String title, int keep) {
    try {
      File dir = new File(ctx.getFilesDir(), "logs");
      dir.mkdirs();
      java.util.Date now = new java.util.Date();
      File f = new File(dir, prefix + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(now) + ".txt");
      String head = title + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(now) + "\n# " + deviceLine.replace('\n', ' ') + "\n";
      // 下次启动读回做摘要时 VmEngine 只收 <= 160 KB 的文件：存的时候封顶 150 KB（按行截，截掉的末尾写一行说明）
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
      if (prefix.equals("gpu-g0c-")) prune(dir, false, keep);
      else pruneByPrefix(dir, prefix, keep);
      return f;
    } catch (Throwable e) {
      return null;
    }
  }

  /** 原始 trace.txt（≤ 256 KB）另存 logs/gpu-g0c-trace-<时间>.txt，留 2 份；这次没跑出新的就不存 */
  private void saveTrace(File dir, long t0) {
    try {
      File src = new File(dir, "trace.txt");
      if (!src.isFile() || src.length() == 0 || src.lastModified() < t0 - 2000) return;
      File logs = new File(ctx.getFilesDir(), "logs");
      logs.mkdirs();
      File dst = new File(logs, "gpu-g0c-trace-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new java.util.Date(t0)) + ".txt");
      byte[] buf = new byte[(int) Math.min(src.length(), 256 * 1024)];
      try (java.io.FileInputStream in = new java.io.FileInputStream(src); OutputStream os = new FileOutputStream(dst)) {
        int n = 0, k;
        while (n < buf.length && (k = in.read(buf, n, buf.length - n)) > 0) n += k;
        os.write(buf, 0, n);
      }
      prune(logs, true, KEEP_TRACE_FILES);
    } catch (Throwable ignored) {
    }
  }

  /** trace = true 管 gpu-g0c-trace-*.txt，false 管 gpu-g0c-*.txt（不含 trace 的）；按名字（时间戳）排序留最新的 keep 份 */
  static void prune(File dir, boolean trace, int keep) {
    File[] fs = dir.listFiles((d, n) -> n.endsWith(".txt") && n.startsWith("gpu-g0c-") && n.startsWith("gpu-g0c-trace-") == trace);
    if (fs == null || fs.length <= keep) return;
    Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
    for (int i = 0; i < fs.length - keep; i++) fs[i].delete();
  }

  /** logs/ 里以 prefix 开头的 .txt，按名字（时间戳）排序留最新的 keep 份 */
  static void pruneByPrefix(File dir, String prefix, int keep) {
    File[] fs = dir.listFiles((d, n) -> n.endsWith(".txt") && n.startsWith(prefix));
    if (fs == null || fs.length <= keep) return;
    Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
    for (int i = 0; i < fs.length - keep; i++) fs[i].delete();
  }

  /** QTI 单项只记 g0cq_* 键（不碰 G0C 全量的 g0c_*：全量的 gate / qti 结论还是上次全量的） */
  private void rememberQti(GpuVerdict.G0c.Result r) {
    try {
      SharedPreferences sp = ctx.getSharedPreferences("gpu", Context.MODE_PRIVATE);
      sp.edit().putString("g0cq_qti", r.qti).putString("g0cq_level", r.qtiLevel).putString("g0cq_strength", r.qtiStrength).putLong("g0cq_time", System.currentTimeMillis()).apply();
    } catch (Throwable ignored) {
    }
  }

  /** 记到 SharedPreferences "gpu" 的 g0c_* 键（不写 G0A / G0B 的 gate / scope / complete / fp / time） */
  private void remember(GpuVerdict.G0c.Result r, Map<String, GpuVerdict.Rec> m) {
    try {
      GpuVerdict.Rec b = m.get("dev.build");
      SharedPreferences sp = ctx.getSharedPreferences("gpu", Context.MODE_PRIVATE);
      sp.edit().putString("g0c_gate", r.gate).putString("g0c_qti", r.qti).putString("g0c_fp", b == null ? "" : b.get("fp_hash")).putLong("g0c_time", System.currentTimeMillis()).apply();
    } catch (Throwable ignored) {
    }
  }
}
