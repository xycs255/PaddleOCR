package com.xycs.vmbench;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.ResultReceiver;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 「和真机对比」在 App 里的这一头：起程序、开界面、经 {@link GuestShell} 在虚拟机里跑同一份、存结果。先后次序在 {@link GapRun}，
 * 判定在 {@link GapScore}，格式在 {@link Gap}。
 *
 * <p>手机这一侧不另装应用：{@link NearBenchActivity} 就在主 App 里，跑在 :gap、:gapcold 两个单独的进程；虚拟机里装的 near.apk 是同一份源码，
 * 做完就删。它自己一个线程，不占 {@link VmEngine#job}：中间要开虚拟机，占着就开不了。
 */
public final class GapBench {
  private static final String LAST = "gap", WHOLE = "gap-whole", BASE = "gap-base-", LEDGER = "frames.txt";
  /** 虚拟机里放程序的地方；单测换成别处 */
  static String guestDir = "/data/local/tmp/gap";
  /** 结果留几天的才进诊断摘要；过了一天的让出地方，和性能探针一样 */
  private static final long DAY_MS = 24L * 3600 * 1000, KEEP_MS = 7 * DAY_MS;
  private static final int OLD_BUDGET = 900;
  /** 触摸点几下（三分之二以上有画面才算）、隔多久 */
  int taps = 60, tapGapMs = 250;
  static final int LEDGER_SECS = 60;
  private static final String LEFT = "切到别的应用了";

  private final VmEngine e;
  public volatile boolean busy, ledgerBusy;
  /** 现在在做什么；paused = 在等用户做点什么 */
  public volatile String now = "";
  public volatile boolean paused, all;
  public volatile int done, total, left;
  /** 每有一份新结果加一 */
  public volatile int seq;
  /** 在量空手机：这时不能开虚拟机 */
  volatile boolean phoneOnly;
  /** 正在虚拟机里量：别的活先别往里送命令 */
  volatile boolean guestPart;
  private volatile boolean stop;
  /** 手机上的测试界面开着：主界面看不见是应该的 */
  private volatile boolean onNear;
  /** 单测里装作画面显示着；null = 看真的 */
  Boolean testScreen;

  GapBench(VmEngine e) {
    this.e = e;
  }

  private Context ctx() {
    return e.store.ctx;
  }

  private File lib() {
    return new File(ctx().getApplicationInfo().nativeLibraryDir, Gap.LIB);
  }

  private File file(String name) {
    return new File(new File(ctx().getFilesDir(), "logs"), name);
  }

  // ---------------------------------------------------------------- 看结果（都要读文件，别在界面线程调）

  /** 最近一次的，可能没做完；没测过是 null */
  public Gap.Report last() {
    return load(LAST);
  }

  /** 最近一次做完了的，和 {@link #last} 是同一次就是 null */
  public Gap.Report whole() {
    Gap.Report w = load(WHOLE), l = last();
    return w == null || l != null && l.time == w.time ? null : w;
  }

  private Gap.Report load(String name) {
    if (!busy) settle();
    Gap.Report r = Gap.Report.load(file(name + ".txt"));
    if (r != null) r.old = e.testOld(r.app, r.time);
    return r;
  }

  /** 做完、停了，或者 App 上次做到一半没了：量到东西的留下，做完了的另存一份，免得下次点开始又马上停把它冲掉 */
  private synchronized void settle() {
    File t = file(LAST + ".tmp");
    if (!t.isFile()) return;
    Gap.Report r = Gap.Report.load(t);
    if (r == null || !r.useful()) {
      t.delete();
      return;
    }
    if (r.whole()) {
      try (InputStream in = new FileInputStream(t); OutputStream o = new FileOutputStream(file(WHOLE + ".tmp"))) {
        copy(in, o);
      } catch (IOException x) {
        file(WHOLE + ".tmp").delete();
      }
      file(WHOLE + ".tmp").renameTo(file(WHOLE + ".txt"));
    }
    if (!t.renameTo(file(LAST + ".txt"))) t.delete();
  }

  /** 还能接着用的空手机的数；没有是 null */
  Gap.Report base(boolean all) {
    Gap.Report b = Gap.Report.load(file(BASE + (all ? "full" : "quick") + ".txt"));
    long age = b == null ? 0 : System.currentTimeMillis() - b.time;
    return b != null && b.based && age >= 0 && age < Gap.BASE_MS && b.app.equals(e.version()) && b.sys.equals(sys()) ? b : null;
  }

  private static String sys() {
    return Integer.toHexString(String.valueOf(Build.FINGERPRINT).hashCode());
  }

  /** 诊断摘要里的一段，最多 max 个字；没有是空串。最近一次没做完、以前有做完的，放做完的 */
  String section(int max) {
    Gap.Report l = last(), w = whole();
    if (l != null && !l.whole() && w != null && !w.old) l = w;
    long age = l == null ? KEEP_MS : System.currentTimeMillis() - l.time;
    String s = age >= KEEP_MS ? "" : l.section(age > DAY_MS ? Math.min(max, OLD_BUDGET) : max);
    FrameLedger f = ledger();
    return f == null || System.currentTimeMillis() - f.time > DAY_MS ? s : s + f.section(700);
  }

  public String copyText() {
    Gap.Report l = last(), w = whole();
    return (l == null ? "" : l.full()) + (w == null ? "" : w.full()) + e.deviceLine() + "\n";
  }

  // ---------------------------------------------------------------- 开始、停

  /** 要量的那台：开着的，没有就是上次用的 */
  public VmConfig target() {
    VmConfig c = e.active();
    if (c != null) return c;
    for (VmConfig x : e.store.list()) if (c == null || x.lastRun > c.lastRun) c = x;
    return c;
  }

  /** 现在不能测的原因；null = 可以。要问系统、读文件，别在重组里直接调 */
  public String cannot(boolean all) {
    if (busy) return "正在测";
    if (Build.VERSION.SDK_INT < 29) return "要安卓 10 以上的手机";
    if (!lib().isFile()) return "这个 APK 里没有测量程序";
    VmConfig c = target();
    if (c == null) return "先建一台虚拟手机";
    if (e.job != null) return e.job + "，等它做完";
    if (e.importingSys) return "正在导入系统，等导入完";
    if (e.downloading || e.gsi.active) return "正在下载系统，等它下完再测，不然不准";
    if (e.measuring()) return "别的测试还在跑，等它做完";
    if (e.rom.busy()) return "正在做 " + RomScan.TITLE + "，等它做完";
    if (e.running() || e.busy) {
      if (!e.booted()) return "正在开机，等它开完";
      if (base(all) == null) return "先把「" + c.name + "」关掉：要先量一遍手机自己，再开虚拟机来比";
      String g = e.guestBusy();
      if (g != null) return g;
    } else {
      String no = e.cannotStart(c);
      if (no != null) return "「" + c.name + "」现在开不了机：" + no;
      if (e.trialAsk(c)) return VmEngine.TRIAL_FIRST;
      if (e.needsRelaunch(c) || e.gfxModeStale()) return "先开一次「" + c.name + "」再关机，再来测：它的图形设置要重开 App 才生效";
    }
    GapRun.Phone p = phone();
    if (p.charging) return "先拔掉充电器：充着电手机会热，量出来不准";
    if (p.saver) return "先关掉手机的省电模式";
    return p.thermal >= GapRun.HOT ? "手机现在有点热，凉一会儿再测" : null;
  }

  /** 开始。没开始返回 false，已经弹过提示 */
  public boolean start(boolean all) {
    String why = cannot(all);
    if (why != null) {
      e.toast(why);
      return false;
    }
    VmConfig c = target();
    synchronized (this) {
      if (busy) return false;
      busy = true;
    }
    stop = false;
    phoneOnly = !e.running();  // 现在就占住：等线程起来再设，中间那一下还能把虚拟机开起来
    this.all = all;
    done = total = left = 0;
    now = "正在准备";
    paused = false;
    e.changed();
    VmService.update(ctx());
    new Thread(() -> work(all, c), "gap").start();
    return true;
  }

  public void stop() {
    if (busy) stop = true;
  }

  private void work(boolean all, VmConfig c) {
    Gap.Report b = e.running() ? base(all) : null;
    phoneOnly = b == null;
    String said = null;
    PowerManager.WakeLock wl = e.workLock(2 * 3600_000L);
    Gap.Report r = null;
    try {
      settle();
      File t = file(LAST + ".tmp");
      if (!t.getParentFile().isDirectory()) t.getParentFile().mkdirs();
      try (Writer w = new OutputStreamWriter(new FileOutputStream(t), StandardCharsets.UTF_8); Real h = new Real(w, c, all)) {
        GapRun run = new GapRun(h, all);
        r = run.report;
        run.run("run v=1 app=" + e.version() + " at=" + System.currentTimeMillis() + " kind=" + (all ? "full" : "quick") + " vm=" + c.id + " sys=" + sys(), b == null ? null : b.base());
      }
      said = "测完了：" + r.score.summary();
    } catch (GuestShell.Cancelled x) {
      said = "停了" + (r != null && r.useful() ? "，已经量到的留着" : "");
    } catch (IOException | RuntimeException x) {
      said = "没做完：" + x.getMessage() + (r != null && r.useful() ? "。已经量到的留着" : "");
    } finally {
      phoneOnly = false;
      guestPart = false;
      settle();
      busy = false;
      seq++;
      VmEngine.unlock(wl);
      VmService.update(ctx());
      e.changed();
      if (said != null) {
        e.toast(Gap.TITLE + said);
        e.post(Gap.TITLE + "：" + said);
        VmService.notifyDone(ctx(), Gap.TITLE, said);
      }
      if (all && VmService.visible) open(VmService.OPEN_GAP);
    }
  }

  /** 叫主界面到最前面：screen = 虚拟机画面，gap = 这一页，null = 就停在原来那页 */
  private void open(String what) {
    Intent i = new Intent(ctx(), VmActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    if (what != null) i.putExtra(VmService.EXTRA_OPEN, what);
    try {
      ctx().startActivity(i);
    } catch (RuntimeException ignored) {  // 不在前台时手机不让开：等用户自己回来
    }
  }

  private GapRun.Phone phone() {
    GapRun.Phone p = new GapRun.Phone();
    try {
      PowerManager pm = ctx().getSystemService(PowerManager.class);
      KeyguardManager km = ctx().getSystemService(KeyguardManager.class);
      p.locked = pm != null && !pm.isInteractive() || km != null && km.isKeyguardLocked();
      p.saver = pm != null && pm.isPowerSaveMode();
      if (pm != null && Build.VERSION.SDK_INT >= 29) p.thermal = pm.getCurrentThermalStatus();
      Intent i = ctx().registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
      if (i != null) {
        p.charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        p.battC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
      }
    } catch (RuntimeException ignored) {  // 问不到就当没事
    }
    p.away = !VmService.visible && !onNear;
    return p;
  }

  /** 「GAP_DIR=… sh …/gap.sh 」，后面接哪一项 */
  private static String sh(String at, String dir) {
    return "GAP_DIR=" + dir + " sh " + at + Gap.SCRIPT + " ";
  }

  private static void copy(InputStream in, OutputStream o) throws IOException {
    byte[] b = new byte[1 << 16];
    for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
  }

  private static void copy(File from, File to) throws IOException {
    try (InputStream in = new FileInputStream(from); OutputStream o = new FileOutputStream(to)) {
      copy(in, o);
    }
  }

  private void check() throws GuestShell.Cancelled {
    if (stop) throw new GuestShell.Cancelled();
  }

  /** 真的手机和虚拟机 */
  private final class Real implements GapRun.Host, java.io.Closeable {
    final Writer out;
    final VmConfig c;
    final boolean all;
    final File dir = new File(ctx().getCacheDir(), "gap");
    final Random rnd = new Random();
    private Process server;
    private int port;
    /** 虚拟机里已经拷好、装好的那次开机 */
    private Object prepped;
    /** 开始往里拷的那次开机：准备到一半停了也要收拾 */
    private Object touched;
    private String noApp;

    Real(Writer out, VmConfig c, boolean all) {
      this.out = out;
      this.c = c;
      this.all = all;
    }

    @Override
    public long ms() {
      return SystemClock.elapsedRealtime();
    }

    @Override
    public void nap(long ms) throws IOException {
      check();
      try {
        Thread.sleep(ms);
      } catch (InterruptedException x) {
        Thread.currentThread().interrupt();
        throw new GuestShell.Cancelled();
      }
      check();
    }

    @Override
    public GapRun.Phone phone() {
      return GapBench.this.phone();
    }

    @Override
    public boolean vmOn() {
      return e.running() || e.busy;
    }

    @Override
    public boolean vmBooted() {
      return e.booted() && e.guestSession() != null;
    }

    @Override
    public long offFor() {
      return e.offFor();
    }

    @Override
    public long bootedFor() {
      return e.bootedFor();
    }

    @Override
    public void boot() {
      phoneOnly = false;
      new Handler(Looper.getMainLooper()).post(() -> e.start(c));
    }

    @Override
    public double vmCores() throws IOException {
      for (int i = 0; i < 120 && e.job != null; i++) nap(500);  // 开机后自己做的活
      HostProcs p = e.procs();
      if (p == null) return -1;
      long t0 = ms();
      p.lap();  // 第一次只是记下来
      for (int i = 0; i < 8; i++) nap(500);
      double s = p.lap();
      return s < 0 ? -1 : s * 1000 / (ms() - t0);
    }

    @Override
    public void save(String line) throws IOException {
      out.write(line + "\n");
      out.flush();
    }

    @Override
    public void saveBase(List<String> lines) throws IOException {
      File t = file(BASE + "tmp");
      try (Writer w = new OutputStreamWriter(new FileOutputStream(t), StandardCharsets.UTF_8)) {
        for (String l : lines) w.write(l + "\n");
      }
      t.renameTo(file(BASE + (all ? "full" : "quick") + ".txt"));
    }

    @Override
    public void say(int d, int n, int secs, String what, boolean p) {
      if (what.equals(now) && d == done && p == paused) return;
      done = d;
      total = n;
      left = secs;
      now = what;
      if (p && !paused) e.toast(Gap.TITLE + "：" + what);
      paused = p;
      e.changed();
    }

    // ---- 手机 ----

    @Override
    public void onPhone(Gap.Step s, boolean all, GapRun.Out o, GuestShell.Tick tick) throws IOException {
      guestPart = false;
      if (s.app) {
        near(s, o, tick);
        return;
      }
      if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("手机空间满了");
      List<String> cmd = new ArrayList<>(Arrays.asList(lib().getPath()));
      if (!all) cmd.add("--quick");
      if (s == Gap.Step.NET) cmd.addAll(Arrays.asList("--net", "127.0.0.1", String.valueOf(serve())));
      else cmd.addAll(Arrays.asList("--dir", dir.getPath(), "--only", s.arg));
      LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
      Process p = e.startNice(new ProcessBuilder(cmd).redirectErrorStream(true));
      try {
        read(p, q);
        drain(q, s.limitMs(all), o, tick);
      } finally {
        e.killCheck(p, true);
        VmStore.deleteTree(dir);
      }
    }

    /** 手机上开测试界面（主 App 自己的，在 :gap 进程里），它出一行送一行 */
    private void near(Gap.Step s, GapRun.Out o, GuestShell.Tick tick) throws IOException {
      LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
      ResultReceiver rr = new ResultReceiver(new Handler(Looper.getMainLooper())) {
        @Override
        protected void onReceiveResult(int code, Bundle b) {
          String l = b == null ? null : b.getString(NearBenchActivity.LINE);
          if (l != null) q.add(l);
        }
      };
      Intent i = new Intent(ctx(), s == Gap.Step.TOUCH ? NearBenchActivity.Tap.class : NearBenchActivity.class)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_NO_USER_ACTION)
          .putExtra(NearBenchActivity.TO, rr).putExtra(NearBenchActivity.RUN, s.arg).putExtra(NearBenchActivity.AUTO, true);
      onNear = true;
      boolean ended = false, left = false;
      try {
        ctx().startActivity(i);
        drain(q, s.limitMs(true), o, tick);
        ended = true;
      } catch (GapRun.Broken x) {
        left = x.getMessage().equals(LEFT);  // 人已经在别的应用里了，别把他拽回来
        throw x;
      } catch (RuntimeException x) {
        throw new IOException("测试界面打不开：" + x.getMessage());
      } finally {
        onNear = false;
        if (!ended && !left) open(null);  // 主界面是 singleTask，它一到前面，压在上面的测试界面就关了
      }
      for (int k = 0; k < 30 && !VmService.visible; k++) nap(100);  // 等它关完、主界面回来
    }

    private int serve() throws IOException {
      if (port > 0 && server != null && server.isAlive()) return port;
      Process p = server = new ProcessBuilder(lib().getPath(), "--serve").redirectErrorStream(true).start();
      LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
      read(p, q);
      for (int i = 0; i < 50; i++) {
        String l = poll(q, 100);
        check();
        if (l != null && l.startsWith("GAP-PORT ")) return port = (int) Gap.Report.integer(l.substring(9).trim());
        if (l != null && l.startsWith("GAP-ERR ")) throw new IOException(l.substring(8));
      }
      throw new IOException("手机上的对端没起来");
    }

    private String poll(LinkedBlockingQueue<String> q, long ms) throws IOException {
      try {
        return q.poll(ms, TimeUnit.MILLISECONDS);
      } catch (InterruptedException x) {
        Thread.currentThread().interrupt();
        throw new GuestShell.Cancelled();
      }
    }

    private void read(Process p, LinkedBlockingQueue<String> q) {
      Thread t = new Thread(() -> {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          for (String l; (l = r.readLine()) != null; ) q.add(l);
        } catch (IOException ignored) {  // 被我们停掉了
        }
        q.add("GAP-EOF");
      }, "gap-read");
      t.setDaemon(true);
      t.start();
    }

    /** 一行一行收到 GAP-DONE 为止 */
    private void drain(LinkedBlockingQueue<String> q, long limit, GapRun.Out o, GuestShell.Tick tick) throws IOException {
      long end = ms() + limit;
      while (true) {
        String l = poll(q, 300);
        check();
        if (l == null) {
          tick.tick();
          if (ms() > end) throw new IOException(limit / 1000 + " 秒没做完");
          continue;
        }
        switch (l) {
          case "GAP-DONE": return;
          case "GAP-EOF": throw new IOException("程序没做完就退了");
          case "GAP-STOP":  // 在测试界面上按了返回
            stop = true;
            throw new GuestShell.Cancelled();
          case "GAP-AWAY": throw new GapRun.Broken(LEFT);
          default: o.line(l);
        }
      }
    }

    // ---- 虚拟机 ----

    @Override
    public void onVm(Gap.Step s, boolean all, GapRun.Out o, GuestShell.Tick tick) throws IOException {
      guestPart = true;
      GuestShell.Tick t = () -> {
        check();
        tick.tick();
      };
      prep(t);
      if (s.app) {
        if (noApp != null) throw new IOException(noApp);
        screen();
        long[] off = {0};
        GuestShell.Tick in = t;
        t = () -> {
          in.tick();
          if (shown()) off[0] = 0;
          else if (off[0] == 0) off[0] = ms();
          else if (ms() - off[0] > 2000) throw new GapRun.Broken("虚拟机画面关了");
        };
      }
      String q = all ? "" : " --quick";
      if (s == Gap.Step.TOUCH) touch(o, t);
      else if (s == Gap.Step.NET) guest("net " + serve() + q, s, o, t);
      else guest(s.app ? s.arg : "parts " + s.arg + q, s, o, t);
    }

    private void guest(String args, Gap.Step s, GapRun.Out o, GuestShell.Tick t) throws IOException {
      try (GuestShell.Task k = e.guest.open()) {
        GuestShell.Res r = k.exec(sh(guestDir + "/", guestDir) + args, s.limitMs(all) + 30_000, t);
        for (String l : r.outText().split("\n")) o.line(l.trim());
      }
    }

    private void prep(GuestShell.Tick t) throws IOException {
      Object boot = e.guestSession();
      if (prepped != null && prepped == boot) return;
      try (GuestShell.Task k = e.guest.open()) {
        copy(lib(), k.file("vmgap"));
        BootLoader.copyAsset(ctx(), Gap.SCRIPT, k.file(Gap.SCRIPT));
        if (all) {
          try {
            BootLoader.copyAsset(ctx(), Gap.APK, k.file(Gap.APK));
          } catch (IOException x) {
            noApp = "这个 APK 里没有测试 App";
          }
        }
        touched = boot;
        String r = k.exec(sh("./", guestDir) + "prep", 120_000, t).outText();
        if (r.contains("near.apk") || r.contains("测试 App")) noApp = r.replace("GAP-ERR prep ", "");
        else if (r.contains("GAP-ERR")) throw new IOException(r.replace("GAP-ERR prep ", ""));
      }
      prepped = boot;
    }

    private boolean shown() {
      return testScreen != null ? testScreen : VmGfx.hasSurface();
    }

    /** 开界面的几项要虚拟机的画面真的显示着，不然它出的帧没有地方去 */
    private void screen() throws IOException {
      if (shown()) return;
      open(VmService.OPEN_SCREEN);
      for (int i = 0; i < 80; i++) {
        if (shown()) {
          nap(1000);
          return;
        }
        nap(100);
      }
      throw new IOException("虚拟机的画面没打开");
    }

    /** 靶子按下变白、抬起变黑，别的都不动：送一下触摸，等到的下一帧就是它 */
    private void touch(GapRun.Out o, GuestShell.Tick t) throws IOException {
      guest("tap-on", Gap.Step.TOUCH, o, t);
      List<Double> ms = new ArrayList<>();
      int[] bad = new int[4];
      try {
        nap(1500);
        boolean down = false;
        for (int i = 0; i < 3 * taps && ms.size() < taps; i++) {
          down = !down;
          long ns = VmScreen.probeTouch(down ? 0 : 2, 0.5f, 0.5f);
          if (ns == VmGfx.PROBE_OLD_LIB) throw new IOException("图形库太旧，量不了");
          if (ns > 0) ms.add(ns / 1e6);
          else bad[(int) Math.min(3, -ns)]++;
          if (ns == -1 || ns == -2) down = !down;  // 没送出去
          t.tick();
          nap(tapGapMs + rnd.nextInt(40));  // 间隔随机：落在一个刷新周期里的哪一点都有
        }
        if (down) VmScreen.probeTouch(2, 0.5f, 0.5f);
      } finally {
        try {
          guest("tap-off", Gap.Step.TOUCH, l -> {}, null);
        } catch (IOException ignored) {  // 最后的清理还会再关一次
        }
      }
      o.line(String.format(Locale.ROOT, "GAP-INFO touch 有效 %d 下，画面没静 %d，没送到 %d，没有新画面 %d", ms.size(), bad[1], bad[2], bad[3]));
      if (ms.size() < taps * 2 / 3) throw new IOException("只有 " + ms.size() + " 下有画面");
      o.line(String.format(Locale.ROOT, "GAP touch_p50 %.3f ms", NearBenchActivity.pct(ms, 0.5)));
      o.line(String.format(Locale.ROOT, "GAP touch_p95 %.3f ms", NearBenchActivity.pct(ms, 0.95)));
    }

    @Override
    public void close() {
      onNear = false;
      Process s = server;
      if (s != null) e.killCheck(s, true);
      VmStore.deleteTree(dir);
      if (touched == null || touched != e.guestSession()) return;
      try {
        e.guest.run(sh(guestDir + "/", guestDir) + "clean", 30_000);
      } catch (IOException ignored) {  // 虚拟机刚好关了；下次开始前会先删
      }
    }
  }

  // ---------------------------------------------------------------- 帧账

  /** 要读文件，别在界面线程调；没记过是 null */
  public FrameLedger ledger() {
    FrameLedger f = FrameLedger.load(file(LEDGER));
    return f;
  }

  public String cannotLedger() {
    if (ledgerBusy) return "正在记";
    if (busy) return "正在" + Gap.TITLE + "，等它做完";
    if (!lib().isFile()) return "这个 APK 里没有测量程序";
    if (!e.booted()) return "先开机，到桌面以后再记";
    if (e.job != null) return e.job + "，等它做完";
    return e.guestBusy();
  }

  /** 记一分钟：点了以后照常用虚拟机，卡的那几秒会在账上看得出来 */
  public boolean startLedger() {
    String why = cannotLedger();
    if (why != null) {
      e.toast(why);
      return false;
    }
    synchronized (this) {
      if (ledgerBusy) return false;
      ledgerBusy = true;
    }
    long t0 = SystemClock.elapsedRealtime();
    boolean started = e.runJob(FrameLedger.TITLE, true, () -> {
      try (GuestShell.Task k = e.guest.open()) {
        copy(lib(), k.file("vmgap"));
        BootLoader.copyAsset(ctx(), Gap.SCRIPT, k.file(Gap.SCRIPT));
        // 就在这次的目录里跑，不和「和真机对比」共用
        String d = guestDir + "-ledger", run = sh("./", d), cmd = run + "prep && " + run + "ledger " + LEDGER_SECS + "; rm -rf " + d;
        String s = k.exec(cmd, (LEDGER_SECS + 60) * 1000L, () -> e.jobStep(Math.min(LEDGER_SECS, (SystemClock.elapsedRealtime() - t0) / 1000), LEDGER_SECS)).outText();
        String text = "LED-RUN app=" + e.version() + " at=" + System.currentTimeMillis() + "\n" + s + "\n";
        FrameLedger f = FrameLedger.parse(text);
        if (f == null || f.rows().isEmpty()) throw new IOException("没有记到：" + (s.length() > 120 ? s.substring(0, 120) : s));
        File o = file(LEDGER);
        if (!o.getParentFile().isDirectory()) o.getParentFile().mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(o), StandardCharsets.UTF_8)) {
          w.write(text);
        }
      } finally {
        ledgerBusy = false;
        seq++;
      }
      e.toast(FrameLedger.TITLE + "记好了");
    }, null, null);
    if (!started) ledgerBusy = false;
    return started;
  }
}
