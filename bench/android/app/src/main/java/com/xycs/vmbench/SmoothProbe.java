package com.xycs.vmbench;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.Display;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 测流畅度时手机这一侧的探针（{@link VmEngine#measureSmoothness} 每一段开始 / 结束时调）：
 * 编舞者（Choreographer）的帧间隔分布和屏幕刷新率、虚拟机进程和 App 进程里各线程的 CPU 与排队等待、
 * 各核的当前频率、所有子进程的 CPU 合计、发热等级。回答「虚拟机的线程有没有被挤到小核 / 低频、有没有排队」和
 * 「手机屏幕是不是在 60/90/120 Hz 之间跳」。
 *
 * <p>全部在守护线程里读 /proc 和 /sys，界面线程只做编舞者回调（每帧一次，几行代码）。读不到的项（比如
 * scaling_cur_freq 没权限）静默跳过。一次只能有一段在测；{@link #end} 可以重复调，重复调返回同一段的结果，没开始过返回 null。
 *
 * <p>输出的行按「能分清调度 / 节奏」的顺序放（摘要里字数不够从后面略）：编舞者、刷新率、合计、各核频率、发热，最后才是线程表。
 */
final class SmoothProbe {
  /** 所有子进程的 CPU 滴答（USER_HZ = 100）之和，VmEngine 的 sampleCpu 同一套算法 */
  interface Ticks {
    long get();
  }

  private static final int[] GAP_MS = {6, 10, 14, 20, 28, 40};
  private static final int CPUS = 8;
  private static final int TOP = 6;

  private final Context ctx;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final int vmPid, appPid;
  private final Ticks childTicks;

  private Map<Long, Th> before;
  private long t0, ticks0;
  private String thermal0;
  private Thread sampler;
  private volatile boolean running;
  /** 结束时算出的文字；end 重复调返回它，begin 清掉 */
  private String result;
  /** 编舞者回调链的代数：begin 一次加 1，旧的一条链下次回调时发现代数不对就不再排队，不会两条链一起数帧 */
  private volatile int gen;
  private FrameCb frameCb;
  // 编舞者的帧间隔分布：界面线程写，end 的线程读
  private final Object lock = new Object();
  private final int[] gaps = new int[GAP_MS.length + 1];
  private int frames;
  private double maxGap;
  private long lastFrame;
  // 采样线程写，end 读
  private final long[] freqMin = new long[CPUS], freqSum = new long[CPUS];
  private final int[] freqN = new int[CPUS];
  private final LinkedHashMap<Integer, Integer> rates = new LinkedHashMap<>();
  private int rateChanges, lastRate;

  private final class FrameCb implements Choreographer.FrameCallback {
    final int g;

    FrameCb(int g) {
      this.g = g;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
      if (!running || g != gen) return;
      synchronized (lock) {
        if (lastFrame != 0) {
          double ms = (frameTimeNanos - lastFrame) / 1e6;
          int i = 0;
          while (i < GAP_MS.length && ms >= GAP_MS[i]) i++;
          gaps[i]++;
          frames++;
          if (ms > maxGap) maxGap = ms;
        }
        lastFrame = frameTimeNanos;
      }
      Choreographer.getInstance().postFrameCallback(this);
    }
  }

  SmoothProbe(Context ctx, int vmPid, Ticks childTicks) {
    this.ctx = ctx.getApplicationContext();
    this.vmPid = vmPid;
    this.appPid = android.os.Process.myPid();
    this.childTicks = childTicks;
  }

  /** 一个线程的一次快照 */
  private static final class Th {
    String comm;
    boolean vm;
    long tid, run, wait;  // 纳秒；没有 schedstat 时 run 用 stat 的滴答 × 10 ms
    int nice = Integer.MIN_VALUE, cpu = -1;
  }

  /** 开始一段；在工作线程调，不会阻塞界面线程 */
  synchronized void begin() {
    end();
    result = null;
    synchronized (lock) {
      java.util.Arrays.fill(gaps, 0);
      frames = 0;
      maxGap = 0;
      lastFrame = 0;
    }
    java.util.Arrays.fill(freqMin, Long.MAX_VALUE);
    java.util.Arrays.fill(freqSum, 0);
    java.util.Arrays.fill(freqN, 0);
    synchronized (lock) {
      rates.clear();
      rateChanges = 0;
      lastRate = 0;
    }
    thermal0 = HostWatch.thermalNow();
    before = threads();
    ticks0 = ticks();
    t0 = System.nanoTime();
    running = true;
    final FrameCb cb = new FrameCb(++gen);
    frameCb = cb;
    main.post(() -> {
      if (running && gen == cb.g) Choreographer.getInstance().postFrameCallback(cb);
    });
    sampler = new Thread(this::sample, "smooth-probe");
    sampler.setDaemon(true);
    sampler.start();
  }

  /** 结束这一段，返回几行文字（放进摘要的「手机侧」）；已经结束过就返回同一份，从没开始过返回 null */
  synchronized String end() {
    if (!running) return result;
    running = false;
    final FrameCb old = frameCb;
    frameCb = null;
    if (old != null) main.post(() -> Choreographer.getInstance().removeFrameCallback(old));
    Thread s = sampler;
    sampler = null;
    if (s != null) {
      s.interrupt();
      try {
        s.join(1500);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
    }
    double sec = Math.max(0.001, (System.nanoTime() - t0) / 1e9);
    Map<Long, Th> after = threads();
    long ticks1 = ticks();
    StringBuilder sb = new StringBuilder();
    // 编舞者
    synchronized (lock) {
      sb.append("编舞者间隔 n=").append(frames).append("（ms）");
      for (int i = 0; i <= GAP_MS.length; i++) {
        sb.append(i == 0 ? " <" + GAP_MS[0] : i < GAP_MS.length ? " <" + GAP_MS[i] : " ≥" + GAP_MS[GAP_MS.length - 1])
            .append(' ').append(gaps[i]);
      }
      sb.append(String.format(Locale.ROOT, "，最长 %.0f", maxGap));
    }
    sb.append("；刷新率");
    synchronized (lock) {
      if (rates.isEmpty()) sb.append("（读不到）");
      for (Map.Entry<Integer, Integer> e : rates.entrySet()) sb.append(' ').append(e.getKey()).append("Hz×").append(e.getValue());
      if (rateChanges > 0) sb.append("，跳了 ").append(rateChanges).append(" 次");
    }
    sb.append('\n');
    // 线程：运行和排队等待的差
    ArrayList<Th> diff = new ArrayList<>();
    long[] sum = new long[4];  // 虚拟机运行、排队，App 运行、排队（毫秒）
    if (before != null) {
      for (Th a : after.values()) {
        Th b = before.get(a.tid);
        if (b == null) continue;
        Th d = new Th();
        d.comm = a.comm;
        d.vm = a.vm;
        d.tid = a.tid;
        d.run = a.run - b.run;
        d.wait = a.wait - b.wait;
        d.nice = a.nice;
        d.cpu = a.cpu;
        if (d.run < 0 || d.wait < 0) continue;
        sum[a.vm ? 0 : 2] += d.run / 1000000;
        sum[a.vm ? 1 : 3] += d.wait / 1000000;
        diff.add(d);
      }
    }
    Collections.sort(diff, (x, y) -> Long.compare(y.run, x.run));
    // 先放合计和各核频率：分清「调度 / 降频」靠它们，线程表放最后（摘要字数不够从后面略）
    StringBuilder tot = new StringBuilder();
    if (!diff.isEmpty()) {
      tot.append(String.format(Locale.ROOT, "虚拟机进程 运行 %d ms（约 %.1f 核）排队等 %d ms；App 运行 %d ms（约 %.1f 核）排队等 %d ms",
          sum[0], sum[0] / 1000.0 / sec, sum[1], sum[2], sum[2] / 1000.0 / sec, sum[3]));
    }
    if (ticks0 >= 0 && ticks1 >= 0) {
      double cores = (ticks1 - ticks0) * 10.0 / 1000.0 / sec;
      tot.append(tot.length() > 0 ? "；" : "").append(String.format(Locale.ROOT, "所有子进程 CPU 合计 %.0f%%（约 %.1f 核）", cores * 100, cores));
    }
    if (tot.length() > 0) sb.append("合计：").append(tot).append('\n');
    StringBuilder f = new StringBuilder();
    for (int c = 0; c < CPUS; c++) {
      if (freqN[c] == 0) continue;
      f.append(f.length() == 0 ? "" : " ").append('c').append(c).append(' ').append(freqMin[c] / 1000).append('/').append(freqSum[c] / freqN[c] / 1000);
    }
    if (f.length() > 0) sb.append("各核频率 MHz（最低/平均，4 次/秒）：").append(f).append('\n');
    sb.append("发热等级 ").append(thermal0).append("→").append(HostWatch.thermalNow()).append('\n');
    if (diff.isEmpty()) {
      sb.append("线程：读不到");
    } else {
      sb.append("线程（运行/排队等 ms，nice，末次所在核，前 ").append(TOP).append("）：");
      for (int i = 0; i < diff.size() && i < TOP; i++) {
        Th d = diff.get(i);
        sb.append(i == 0 ? "" : "；").append(d.vm ? "虚拟机 " : "App ").append(d.comm).append(' ')
            .append(d.run / 1000000).append('/').append(d.wait / 1000000).append(" n").append(d.nice == Integer.MIN_VALUE ? "?" : String.valueOf(d.nice))
            .append(" c").append(d.cpu);
      }
    }
    result = sb.toString();
    return result;
  }

  private long ticks() {
    try {
      return childTicks != null ? childTicks.get() : -1;
    } catch (RuntimeException e) {
      return -1;
    }
  }

  /** 采样：每 250 ms 读各核频率，每秒记一次屏幕刷新率 */
  private void sample() {
    DisplayManager dm = null;
    try {
      dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
    } catch (RuntimeException ignored) {
    }
    boolean freqOk = readLong("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq") >= 0;
    long next = System.nanoTime();
    for (int tick = 0; running; tick++) {
      if (freqOk) {
        for (int c = 0; c < CPUS; c++) {
          long k = readLong("/sys/devices/system/cpu/cpu" + c + "/cpufreq/scaling_cur_freq");
          if (k < 0) continue;
          if (k < freqMin[c]) freqMin[c] = k;
          freqSum[c] += k;
          freqN[c]++;
        }
      }
      if (tick % 4 == 0 && dm != null) {
        try {
          Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
          if (d != null) {
            int hz = Math.round(d.getMode().getRefreshRate());
            synchronized (lock) {
              Integer n = rates.get(hz);
              rates.put(hz, n == null ? 1 : n + 1);
              if (lastRate != 0 && hz != lastRate) rateChanges++;
              lastRate = hz;
            }
          }
        } catch (RuntimeException ignored) {
        }
      }
      next += 250_000_000L;
      long wait = (next - System.nanoTime()) / 1000000L;
      if (wait > 0) {
        try {
          Thread.sleep(wait);
        } catch (InterruptedException e) {
          return;
        }
      } else {
        next = System.nanoTime();
      }
    }
  }

  private static long readLong(String path) {
    try (BufferedReader r = new BufferedReader(new FileReader(path))) {
      String s = r.readLine();
      return s == null ? -1 : Long.parseLong(s.trim());
    } catch (Exception e) {
      return -1;
    }
  }

  /** 虚拟机进程和 App 进程里所有线程的快照（tid → 线程）；整个 /proc/PID/task 扫一遍，几百到上千个线程，只在工作线程里调 */
  private Map<Long, Th> threads() {
    HashMap<Long, Th> m = new HashMap<>();
    scan(vmPid, true, m);
    scan(appPid, false, m);
    return m;
  }

  private static void scan(int pid, boolean vm, Map<Long, Th> out) {
    if (pid <= 0) return;
    File[] ts = new File("/proc/" + pid + "/task").listFiles();
    if (ts == null) return;
    for (File t : ts) {
      try {
        Th th = new Th();
        th.vm = vm;
        th.tid = Long.parseLong(t.getName());
        String st;
        try (BufferedReader r = new BufferedReader(new FileReader(new File(t, "stat")))) {
          st = r.readLine();
        }
        if (st == null) continue;
        int a = st.indexOf('('), b = st.lastIndexOf(')');
        if (a < 0 || b < a) continue;
        th.comm = st.substring(a + 1, b);
        String[] x = st.substring(b + 2).split(" ");
        long ticks = Long.parseLong(x[11]) + Long.parseLong(x[12]);
        th.nice = Integer.parseInt(x[16]);
        th.cpu = Integer.parseInt(x[36]);
        th.run = ticks * 10_000_000L;
        try (BufferedReader r = new BufferedReader(new FileReader(new File(t, "schedstat")))) {
          String[] s = r.readLine().trim().split(" ");
          th.run = Long.parseLong(s[0]);
          th.wait = Long.parseLong(s[1]);
        } catch (Exception ignored) {
          // 没有 schedstat：run 用 stat 的滴答（10 ms 一格），排队等待写 0
        }
        out.put(th.tid, th);
      } catch (Exception ignored) {
      }
    }
  }
}
