package com.xycs.vmbench;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 「性能探针」在 App 里的这一半：起程序、中间插着做性能提示、边跑边存、随时停。怎么量在 bench/native/kperf.c，怎么看在 {@link KPerf}。
 *
 * <p>全测和只测核频占着 {@link VmEngine#job}：这时不能开虚拟机，两边的数都会不准。看虚拟机的线程（E9 的另一半）要虚拟机开着，
 * 一看 5 分钟，不能挡着别的事，所以单独一个线程，不占 job。
 *
 * <p>先写到临时文件，做完再换掉上次的结果；App 中途没了，临时文件里已经做完的下次照样能看。
 */
public final class KPerfRun {
  /** 全测最多这么久（毫秒），平时约一分半；到点就停，做完的留着 */
  static final long LIMIT_MS = 178_000, CAP_LIMIT_MS = 45_000;
  static final int VM_SECS = 300;
  /** 结果留几天的才进诊断摘要，和 GPU 探路一样 */
  private static final long KEEP_MS = 7L * 24 * 3600 * 1000;
  /** 过了一天的，原始数字多半已经发过了：摘要里基本只留结论，地方让给开机日志 */
  private static final long DAY_MS = 24L * 3600 * 1000;
  private static final int OLD_BUDGET = 2000;
  private static final String ALL = "kperf-all", CAP = "kperf-cap", VM = "kperf-vm";

  private final VmEngine e;
  /** 在跑全测或只测核频；在看虚拟机的线程 */
  public volatile boolean busy, watching;
  /** 正在做的那一项 */
  volatile String now = "";
  /** 每有一份新结果加一 */
  public volatile int seq;
  private volatile Process proc, watch;
  private volatile boolean stopWatch;
  /** 性能提示每段多久；单测里改短 */
  int hintBefore = KPerfHint.BEFORE_MS, hintWith = KPerfHint.WITH_MS;
  /** 额外的参数；单测里用 */
  final List<String> extra = new ArrayList<>();

  KPerfRun(VmEngine e) {
    this.e = e;
  }

  private Context ctx() {
    return e.store.ctx;
  }

  private File lib() {
    return new File(ctx().getApplicationInfo().nativeLibraryDir, KPerf.LIB);
  }

  private File file(String name, boolean tmp) {
    return new File(new File(ctx().getFilesDir(), "logs"), name + (tmp ? ".tmp" : ".txt"));
  }

  // ---------------------------------------------------------------- 看结果

  /** 上次的全测；没测过是 null。要读文件，别在界面线程调 */
  public KPerf.Report all() {
    return load(ALL, busy);
  }

  /** 各种状态下最近一次的核频（全测里的也算），按 {@link KPerf#STATE} 的次序；没测过的不在里面 */
  public List<KPerf.Report> caps() {
    KPerf.Report a = all();
    List<KPerf.Report> r = new ArrayList<>();
    for (int i = 0; i < KPerf.STATE.length; i++) {
      KPerf.Report c = load(CAP + i, busy);
      if (a != null && a.phone == i && a.capLine() != null && (c == null || c.time < a.time)) c = a;
      if (c != null) r.add(c);
    }
    return r;
  }

  public KPerf.Report vm() {
    return load(VM, watching);
  }

  private KPerf.Report load(String name, boolean running) {
    if (!running) settle(name);
    KPerf.Report r = KPerf.Report.load(file(name, false));
    if (r != null) r.old = e.testOld(r.app, r.time);
    return r;
  }

  /**
   * 做完、停了，或者 App 上次做到一半没了：有做完的就换掉上次的结果，一项都没做完就当没测过。
   * 上次测全了、又是同一个版本的，这次没做完就留着上次的：点开始又马上取消，不能把一整份冲掉。
   */
  private synchronized void settle(String name) {
    File t = file(name, true);
    if (!t.isFile()) return;
    KPerf.Report r = KPerf.Report.load(t);
    KPerf.Report last = KPerf.Report.load(file(name, false));
    boolean keep = r != null && !r.whole() && last != null && last.whole() && last.app.equals(r.app);
    if (r == null || !r.useful() || keep || !t.renameTo(file(name, false))) t.delete();
  }

  /** 诊断摘要里的一段，最多 max 个字；没有是空串 */
  String section(int max) {
    KPerf.Report a = fresh(all()), v = fresh(vm());
    List<KPerf.Report> c = new ArrayList<>();
    for (KPerf.Report r : caps()) if (fresh(r) != null && (a == null || r.time != a.time)) c.add(r);
    long newest = Math.max(a == null ? 0 : a.time, v == null ? 0 : v.time);
    for (KPerf.Report r : c) newest = Math.max(newest, r.time);
    return KPerf.section(a, c, v, System.currentTimeMillis() - newest > DAY_MS ? Math.min(max, OLD_BUDGET) : max);
  }

  private static KPerf.Report fresh(KPerf.Report r) {
    return r == null || System.currentTimeMillis() - r.time > KEEP_MS ? null : r;
  }

  /** 「复制」：全部结果的结论和每一行 */
  public String copyText() {
    StringBuilder b = new StringBuilder();
    KPerf.Report a = all(), v = vm();
    if (a != null) b.append(a.full());
    for (KPerf.Report r : caps()) if (a == null || r.time != a.time) b.append(r.full());
    if (v != null) b.append(v.full());
    return b.append(e.deviceLine()).append('\n').toString();
  }

  // ---------------------------------------------------------------- 做

  /** 现在不能测的原因；null = 可以。要问系统，别在重组里直接调 */
  public String cannot() {
    if (busy) return "正在测";
    if (Build.VERSION.SDK_INT < 29) return "要安卓 10 以上的手机";
    if (!lib().isFile()) return "这个 APK 里没有探针程序";
    if (e.running()) return "先把「" + (e.current != null ? e.current.name : "虚拟机") + "」关掉再测";
    if (e.busy) return "正在开机，等它开完再关机";
    if (e.job != null) return e.job + "，等它做完";
    if (e.importingSys) return "正在导入系统，等导入完";
    if (e.downloading || e.gsi.active) return "正在下载系统，等它下完再测，不然不准";
    if (e.measuring()) return "别的测试还在跑，等它做完";
    if (e.rom.busy()) return "正在做 " + RomScan.TITLE + "，等它做完";
    int hot = thermal();
    return hot >= PowerManager.THERMAL_STATUS_SEVERE ? "手机现在很烫，凉一会儿再测" : null;
  }

  /** 开始；capOnly = 只测核频。state 是 {@link KPerf#STATE} 的下标。没开始返回 false，已经弹过提示 */
  public boolean start(boolean capOnly, int state) {
    String why = cannot();
    if (why != null) {
      e.toast(why);
      return false;
    }
    synchronized (this) {
      if (busy) return false;
      busy = true;
    }
    now = "";
    boolean started = e.runJob(KPerf.TITLE, true, () -> {
      String name = capOnly ? CAP + state : ALL;
      KPerf.Report r;
      try {
        settle(name);
        r = run(name, capOnly, state);
      } finally {
        kill(proc);
        proc = null;
        settle(name);
        busy = false;
        seq++;
      }
      if (!r.useful()) throw new IOException(r.items().isEmpty() ? "探针程序没有输出" : r.items().get(0).why);
      e.toast(KPerf.TITLE + "测完了：" + r.summary());
      VmService.notifyDone(ctx(), KPerf.TITLE + "测完了", r.summary());
    }, null, null);
    if (!started) busy = false;
    return started;
  }

  private KPerf.Report run(String name, boolean capOnly, int state) throws IOException {
    long t0 = ms(), limit = capOnly ? CAP_LIMIT_MS : LIMIT_MS;
    boolean few = !Boolean.TRUE.equals(HostFacts.phantomLimitOff());
    File f = file(name, true);
    if (!f.getParentFile().isDirectory()) f.getParentFile().mkdirs();
    try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
      Sink s = new Sink(w, (capOnly ? KPerf.CAP.size() : KPerf.FIRST.size() + KPerf.REST.size()) + 1);
      s.line(KPerf.PRE + "run v=1 app=" + e.version() + " at=" + System.currentTimeMillis() + " kind=" + (capOnly ? "cap" : "all") + " state=" + state
          + " few=" + (few ? 1 : 0) + phone());
      String end = "error";
      try {
        exec(s, capOnly ? KPerf.CAP : KPerf.FIRST, 40, few);
        hint(s);
        if (!capOnly) exec(s, KPerf.REST, (limit - 8000 - (ms() - t0)) / 1000, few);
        end = "done";
      } catch (GuestShell.Cancelled x) {
        end = "cancel";
        throw x;
      } finally {
        s.line(KPerf.PRE + "run_end why=" + end + " away=" + (s.away ? 1 : 0) + phone() + " ms=" + (ms() - t0));
      }
      return s.report;
    }
  }

  /** 收一行就存一行：App 中途没了，前面做完的还在 */
  private final class Sink {
    final Writer out;
    final KPerf.Report report = new KPerf.Report();
    final int all;
    int begun;
    boolean away;
    private long awayAt = -1, told;

    Sink(Writer out, int all) {
      this.out = out;
      this.all = all;
    }

    synchronized void line(String l) throws IOException {
      if (!l.startsWith(KPerf.PRE)) return;
      if (l.length() > 700) l = l.substring(0, 700);
      report.add(l);
      out.write(l + "\n");
      out.flush();
      KPerf.Line x = report.lines.isEmpty() ? null : report.lines.get(report.lines.size() - 1);
      if (x != null && (x.has("begin") || x.has("skip"))) {
        begun = Math.min(all, begun + 1);
        now = KPerf.name(x.exp);
      }
    }

    /** 用户点了停就抛；顺便报进度、看是不是切走了（切走以后手机会把活挪到慢的核上） */
    void check() throws IOException {
      long t = ms();
      if (t - told < 250) return;
      told = t;
      e.jobStep(begun, all);
      if (VmService.visible) awayAt = -1;
      else if (awayAt < 0) awayAt = t;
      else if (t - awayAt > 2000) away = true;
    }
  }

  private void exec(Sink s, List<String> what, long budget, boolean few) throws IOException {
    if (budget < 3) return;
    List<String> cmd = new ArrayList<>(Arrays.asList(lib().getPath(), ctx().getFilesDir().getPath(), "--only=" + android.text.TextUtils.join(",", what), "--budget=" + budget, "--tied"));
    long up = appUp();
    if (up >= 0) cmd.add("--up=" + up);
    if (few) cmd.add("--few");
    cmd.addAll(extra);
    Process p = proc = e.startNice(new ProcessBuilder(cmd).redirectErrorStream(true));
    Thread rd = reader(p, s);
    try {
      // 程序自己会按 budget 停；真卡死了（比如线程卡在存储里）再从外面杀
      long end = ms() + budget * 1000 + 4000;
      while (rd.isAlive() && ms() < end) {
        s.check();
        rd.join(100);
      }
    } catch (InterruptedException x) {
      Thread.currentThread().interrupt();
    } finally {
      kill(p);
      try {
        rd.join(2000);
      } catch (InterruptedException x) {
        Thread.currentThread().interrupt();
      }
      proc = null;
    }
  }

  /** 真的过了多久（毫秒），只用来相减 */
  static long ms() {
    return System.nanoTime() / 1_000_000;
  }

  static void nap(int ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static Thread reader(Process p, Sink s) {
    Thread t = new Thread(() -> {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        for (String l; (l = r.readLine()) != null; ) s.line(l);
      } catch (IOException ignored) {  // 被我们停掉了，或者手机写满了：已经存下的还在
      }
    }, "kperf-read");
    t.setDaemon(true);
    t.start();
    return t;
  }

  /** 关掉它的标准输入，它就自己把子进程都收掉再走；半秒还不走就直接杀（它的子进程会跟着没） */
  private void kill(Process p) {
    if (p == null) return;
    try {
      p.getOutputStream().close();
    } catch (IOException ignored) {
    }
    for (int i = 0; i < 25; i++) {
      try {
        p.exitValue();
        return;
      } catch (IllegalThreadStateException running) {
        nap(20);
      }
    }
    e.killCheck(p, true);
  }

  private void hint(Sink s) throws IOException {
    Process[] other = new Process[1];
    try {
      KPerfHint.run(ctx(), hintBefore, hintWith, new KPerfHint.Out() {
        @Override
        public void line(String l) throws IOException {
          s.line(KPerf.PRE + KPerf.HINT + " " + l);
        }

        @Override
        public void check() throws IOException {
          s.check();
        }

        @Override
        public int otherPid() throws IOException {
          other[0] = new ProcessBuilder(lib().getPath(), ctx().getFilesDir().getPath(), "--only=wait", "--tied").start();
          nap(50);
          return VmEngine.pidOf(other[0]);
        }
      });
    } finally {
      kill(other[0]);
    }
  }

  // ---------------------------------------------------------------- 虚拟机开着时看它的线程（E9）

  /** 现在不能看的原因；null = 可以 */
  public String cannotWatch() {
    if (watching) return "正在看";
    if (Build.VERSION.SDK_INT < 29) return "要安卓 10 以上的手机";
    if (!lib().isFile()) return "这个 APK 里没有探针程序";
    return e.booted() ? null : "先开机，到桌面以后再测";
  }

  public boolean startWatch() {
    String why = cannotWatch();
    if (why != null) {
      e.toast(why);
      return false;
    }
    synchronized (this) {
      if (watching) return false;
      watching = true;
      stopWatch = false;
    }
    e.changed();
    new Thread(() -> {
      File f = file(VM, true);
      try {
        String kernel = new File(ctx().getApplicationInfo().nativeLibraryDir, "libumlandroid.so").getCanonicalPath();  // /proc 里写的是真路径
        android.os.Process.setThreadPriority(5);  // 程序跟着这个优先级：别和虚拟机抢
        settle(VM);
        if (!f.getParentFile().isDirectory()) f.getParentFile().mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
          Sink s = new Sink(w, 1);
          s.line(KPerf.PRE + "run v=1 app=" + e.version() + " at=" + System.currentTimeMillis() + " kind=vm state=0" + phone());
          List<String> cmd = new ArrayList<>(Arrays.asList(lib().getPath(), ctx().getFilesDir().getPath(), "--only=" + KPerf.VM, "--exe=" + kernel, "--secs=" + VM_SECS, "--budget=" + (VM_SECS + 30), "--tied"));
          cmd.addAll(extra);
          Process p = watch = new ProcessBuilder(cmd).redirectErrorStream(true).start();
          Thread rd = reader(p, s);
          long end = ms() + (VM_SECS + 40) * 1000L;
          while (rd.isAlive() && !stopWatch && ms() < end) rd.join(200);
          boolean asked = stopWatch;
          kill(p);
          rd.join(2000);
          s.line(KPerf.PRE + "run_end why=" + (asked ? "cancel" : "done") + " away=0" + phone());
        }
      } catch (IOException | RuntimeException x) {
        e.toast("看不了虚拟机的线程：" + x.getMessage());
      } catch (InterruptedException x) {
        Thread.currentThread().interrupt();
      } finally {
        kill(watch);
        watch = null;
        settle(VM);
        watching = false;
        seq++;
        e.changed();
      }
    }, "kperf-watch").start();
    return true;
  }

  public void stopWatch() {
    stopWatch = true;
  }

  // ---------------------------------------------------------------- 手机现在怎么样

  private int thermal() {
    try {
      PowerManager pm = ctx().getSystemService(PowerManager.class);
      return Build.VERSION.SDK_INT >= 29 && pm != null ? pm.getCurrentThermalStatus() : 0;
    } catch (RuntimeException x) {
      return 0;
    }
  }

  /** 会影响核频的几样：发热、省电模式、充电、电池温度 */
  private String phone() {
    StringBuilder b = new StringBuilder(" thermal=").append(thermal());
    try {
      PowerManager pm = ctx().getSystemService(PowerManager.class);
      if (pm != null) {
        b.append(" saver=").append(pm.isPowerSaveMode() ? 1 : 0);
        if (Build.VERSION.SDK_INT >= 30) b.append(String.format(Locale.ROOT, " headroom=%.2f", pm.getThermalHeadroom(0)));
      }
      Intent i = ctx().registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
      if (i != null) {
        b.append(" charging=").append(i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 ? 1 : 0);
        int t = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
        if (t > 0) b.append(String.format(Locale.ROOT, " batt_c=%.1f", t / 10.0));
      }
    } catch (RuntimeException ignored) {  // 只是附带的说明
    }
    return b.toString();
  }

  /** App 开了几秒：E7 看刚启动和开久了要不要得到整块内存 */
  private static long appUp() {
    return Build.VERSION.SDK_INT >= 24 ? (SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()) / 1000 : -1;
  }
}
