package com.xycs.vmbench;

import android.content.Context;
import android.os.Build;
import android.os.PerformanceHintManager;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 性能探针 E5 的一半：系统的「性能提示」（PerformanceHintManager，安卓 12 起的公开接口）能不能把核频上限抬起来。
 *
 * <p>只能在 App 自己的进程里做，因为会话只收本进程的线程：8 个线程一直算，前 4 秒不建会话，后 6 秒建了会话并一直报「没赶上」，比两段的核频上限和做的活。
 * 顺便问一次别的进程的线程收不收：虚拟机里的线程都在别的进程里，不收的话这条路对它们没用。
 */
final class KPerfHint {
  static final int THREADS = 8, BEFORE_MS = 4000, WITH_MS = 6000, STEP_MS = 100;
  /** 目标 8 毫秒一帧，一直报 16 毫秒 */
  private static final long TARGET_NS = 8_000_000;

  interface Out {
    /** 一行里实验名后面的那些字 */
    void line(String s) throws IOException;

    /** 用户点了停就抛 */
    void check() throws IOException;

    /** 我们自己的、但是别的进程里的一个线程；没有是 0 */
    int otherPid() throws IOException;
  }

  /** 核频目录；单测里换掉 */
  static File cpus = new File("/sys/devices/system/cpu");

  private KPerfHint() {}

  static void run(Context ctx, int beforeMs, int withMs, Out out) throws IOException {
    long t0 = KPerfRun.ms();
    out.line("begin limit_s=" + (beforeMs + withMs) / 1000);
    AtomicBoolean stop = new AtomicBoolean();
    List<Thread> ts = new ArrayList<>();
    try {
      work(ctx, beforeMs, withMs, out, stop, ts);
      out.line("end=ok ms=" + (KPerfRun.ms() - t0));
    } catch (RuntimeException | LinkageError e) {  // 厂商改过的服务可能抛任何东西：只丢这一项
      out.line("err=" + e.getClass().getSimpleName());
      out.line("end=error ms=" + (KPerfRun.ms() - t0));
    } finally {
      stop.set(true);
      for (Thread t : ts) {
        try {
          t.join(1000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  private static void work(Context ctx, int beforeMs, int withMs, Out out, AtomicBoolean stop, List<Thread> ts) throws IOException {
    if (Build.VERSION.SDK_INT < 31) {
      out.line("session=old_android");
      return;
    }
    PerformanceHintManager m = ctx.getSystemService(PerformanceHintManager.class);
    if (m == null) {
      out.line("session=no_service");
      return;
    }
    int[] tid = new int[THREADS];
    AtomicLongArray done = new AtomicLongArray(THREADS * 16);  // 每个线程隔开一条缓存行
    java.util.concurrent.CountDownLatch up = new java.util.concurrent.CountDownLatch(THREADS);
    for (int i = 0; i < THREADS; i++) {
      int k = i;
      Thread t = new Thread(() -> {
        tid[k] = android.os.Process.myTid();
        up.countDown();
        long x = k, n = 0;
        while (!stop.get()) {
          for (int j = 0; j < 100_000; j++) x = x * 6364136223846793005L + 1442695040888963407L;
          done.lazySet(k * 16, ++n + (x == 0 ? 1 : 0));  // 用上 x，不然整个循环会被优化掉
        }
      }, "kperf-hint-" + i);
      t.setDaemon(true);
      ts.add(t);
      t.start();
    }
    try {
      up.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    // 先热一下（编译好、频率上来）再开始数
    pause(500, out);
    Caps caps = new Caps();
    double before = phase(beforeMs, caps, false, null, done, out);
    PerformanceHintManager.Session s;
    String why = "refused";
    try {
      s = m.createHintSession(tid, TARGET_NS);
    } catch (RuntimeException e) {
      s = null;
      why = e.getClass().getSimpleName();
    }
    out.line("session=" + (s == null ? why : "ok") + " api=" + Build.VERSION.SDK_INT + " rate_ns=" + m.getPreferredUpdateRateNanos());
    if (s == null) return;
    try {
      double with = phase(withMs, caps, true, s, done, out);
      out.line(String.format(Locale.ROOT, "work_ratio=%.3f", before > 0 ? with / before : 0));
    } finally {
      s.close();
    }
    for (String l : caps.lines()) out.line(l);
    int pid = out.otherPid();
    if (pid > 0) out.line("other_process=" + other(m, pid));
  }

  private static String other(PerformanceHintManager m, int pid) {
    try {
      PerformanceHintManager.Session s = m.createHintSession(new int[] {pid}, TARGET_NS);
      if (s == null) return "refused";
      s.close();
      return "ok";
    } catch (RuntimeException e) {
      return e.getClass().getSimpleName();
    }
  }

  /** 一段：每 100 毫秒读一次上限；有会话就一直报「没赶上」。返回每毫秒做了多少 */
  private static double phase(int ms, Caps caps, boolean with, PerformanceHintManager.Session s, AtomicLongArray done, Out out) throws IOException {
    long t0 = KPerfRun.ms(), a = sum(done), next = t0 + STEP_MS;
    for (long now; (now = KPerfRun.ms()) - t0 < ms; ) {
      out.check();
      if (s != null) s.reportActualWorkDuration(2 * TARGET_NS);
      if (now >= next) {
        caps.read(with);
        next += STEP_MS;
      }
      KPerfRun.nap(16);
    }
    return (double) (sum(done) - a) / Math.max(1, KPerfRun.ms() - t0);
  }

  private static void pause(int ms, Out out) throws IOException {
    for (int i = 0; i < ms; i += 50) {
      out.check();
      KPerfRun.nap(50);
    }
  }

  private static long sum(AtomicLongArray a) {
    long n = 0;
    for (int i = 0; i < THREADS; i++) n += a.get(i * 16);
    return n;
  }

  /** 每组核（硬件上限一样的）的 scaling_max_freq，建会话前后分开记 */
  private static final class Caps {
    private final Map<Long, int[]> range = new LinkedHashMap<>();  // 硬件上限 → 第一个、最后一个核
    private final Map<Long, List<Long>> before = new LinkedHashMap<>(), with = new LinkedHashMap<>();

    Caps() {
      for (int i = 0; i < 64 && new File(cpus, "cpu" + i).isDirectory(); i++) {
        long hw = read(i, "cpuinfo_max_freq");
        int[] r = range.get(hw);
        if (r == null) {
          range.put(hw, new int[] {i, i});
          before.put(hw, new ArrayList<>());
          with.put(hw, new ArrayList<>());
        } else r[1] = i;
      }
    }

    private static long read(int cpu, String what) {
      return SmoothProbe.readLong(cpus + "/cpu" + cpu + "/cpufreq/" + what);
    }

    void read(boolean session) {
      for (Map.Entry<Long, int[]> e : range.entrySet()) {
        long v = read(e.getValue()[0], "scaling_max_freq");
        if (v > 0) (session ? with : before).get(e.getKey()).add(v);
      }
    }

    List<String> lines() {
      List<String> r = new ArrayList<>();
      for (Map.Entry<Long, int[]> e : range.entrySet()) {
        List<Long> a = before.get(e.getKey()), b = with.get(e.getKey());
        if (a.isEmpty() || b.isEmpty()) continue;
        long top = java.util.Collections.max(a);
        int up = 0;
        for (long v : b) if (v > top + 5000) up++;
        r.add(String.format(Locale.ROOT, "cpus=%d-%d hw=%d before_max=%d with_max=%d with_min=%d raised=%.0f%%", e.getValue()[0], e.getValue()[1], Math.max(0, e.getKey()) / 1000,
            top / 1000, java.util.Collections.max(b) / 1000, java.util.Collections.min(b) / 1000, up * 100.0 / b.size()));
      }
      return r;
    }
  }
}
