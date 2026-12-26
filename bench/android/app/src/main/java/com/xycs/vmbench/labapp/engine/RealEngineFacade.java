package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Display;
import com.xycs.vmbench.HostFacts;
import com.xycs.vmbench.LabEngineAccess;
import com.xycs.vmbench.VmConfig;
import com.xycs.vmbench.VmEngine;
import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EngineFacade 的真实现：只调引擎已有的公开入口，方式和界面一样；没有加任何新逻辑。
 * 引擎在第一次用到时才建（构造这个类不建引擎）。远程动作碰到引擎的全部入口都在这里，
 * 接口里没有接受命令 / 路径 / 网址的方法，所以这里也没有。
 */
public final class RealEngineFacade implements EngineFacade {
  /** deviceFacts 的键（白名单；EngineFacade 之外的处理器还会再按自己的表过一遍） */
  static final String[] FACT_KEYS = {
    "sdk", "soc", "kernel", "battery_pct", "charging", "temp_c10", "thermal", "power_save", "interactive",
    "ram_total_mb", "ram_avail_mb", "free_gb", "phantom", "image_ready", "kernel_lib", "vm_count", "run_mode",
    "fp_hash", "refresh_hz", "screen_w", "screen_h"
  };

  private static final Pattern KERNEL_REL = Pattern.compile("^[0-9]+\\.[0-9]+(\\.[0-9]+)?");

  private final Context app;

  public RealEngineFacade(Context app) {
    this.app = app.getApplicationContext();
  }

  private VmEngine eng() {
    return VmEngine.get(app);
  }

  private VmConfig cfg(VmRef ref) {
    return ref == null ? null : eng().store.find(ref.id);
  }

  // ------------------------------------------------------------------ 状态

  @Override
  public Snap snap() {
    VmEngine e = eng();
    Snap.Builder b = new Snap.Builder();
    b.running = e.running();
    b.booted = e.booted();
    b.booting = e.busy;
    b.shuttingDown = e.shuttingDown;
    b.perfBusy = e.perfBusy;
    b.benchBusy = e.benchBusy;
    b.m1Busy = e.m1Busy;
    b.gpuBusy = e.gpuBusy;
    b.sceneBusy = e.sceneBusy;
    b.smoothBusy = e.smoothBusy;
    b.ksuBusy = e.ksuBusy;
    b.importing = e.importing;
    b.importingSys = e.importingSys;
    b.downloading = e.downloading || e.gsi.active;
    b.perfPlan = e.perfPlanActive();
    b.stage = e.stage;
    b.level = e.level;
    b.cpuPct = e.cpuPct;
    b.bootMode = e.bootMode();
    b.gpuRunKind = e.gpuRunKind;
    b.runMode = e.runMode();
    b.rssMb = e.rssMb;
    b.bootTag = e.bootTag();
    VmConfig cur = e.current;
    b.currentVmId = cur == null ? "" : cur.id;
    b.job = e.job;
    b.selinux = e.selinuxFact();
    b.gpuBlocked = e.gpuBlocked();
    b.thermal = LabEngineAccess.thermalNow();
    b.serviceNote = LabEngineAccess.serviceNote();
    b.surface = LabEngineAccess.hasScreenSurface();
    b.gfxLoaded = LabEngineAccess.gfxLoaded();
    return b.build();
  }

  @Override
  public String deviceLine() {
    return eng().deviceLine();
  }

  @Override
  public String appVersion() {
    return eng().version();
  }

  @Override
  public VmRef findVm(String idOrFirst) {
    if (idOrFirst == null) return null;
    VmEngine e = eng();
    VmConfig c = null;
    if ("first".equals(idOrFirst)) {
      List<VmConfig> l = e.store.list();
      if (!l.isEmpty()) c = l.get(0);
    } else {
      c = e.store.find(idOrFirst);  // 只比对已有虚拟机的 id，不拼任何路径
    }
    return c == null ? null : new VmRef(c.id, c.net, c.isGsi(), c.cpus);
  }

  @Override
  public String cannotStart(VmRef vm) {
    VmConfig c = cfg(vm);
    return c == null ? "没有这台虚拟机" : eng().cannotStart(c);
  }

  @Override
  public boolean needsRelaunch(VmRef vm) {
    VmConfig c = cfg(vm);
    return c != null && eng().needsRelaunch(c);
  }

  @Override
  public boolean gfxModeStale() {
    return eng().gfxModeStale();
  }

  // ------------------------------------------------------------------ 选项（运行模式 / 同址测试 / GPU 自检）

  @Override
  public int runMode() {
    return eng().runMode();
  }

  @Override
  public void setRunMode(int m) {
    eng().setRunMode(m);
  }

  @Override
  public boolean cohostTestPref() {
    return eng().store.prefs().getBoolean(PrefGuard.KEY_COHOST, false);
  }

  @Override
  public void setCohostTestPref(boolean b) {
    eng().store.prefs().edit().putBoolean(PrefGuard.KEY_COHOST, b).apply();
  }

  @Override
  public boolean gpuSelftestPref() {
    return eng().store.prefs().getBoolean(PrefGuard.KEY_G2, false);
  }

  @Override
  public void setGpuSelftestPref(boolean b) {
    eng().store.prefs().edit().putBoolean(PrefGuard.KEY_G2, b).apply();
  }

  @Override
  public boolean guardPrefs() {
    return PrefGuard.begin(app, PrefGuard.snapshot(runMode(), cohostTestPref(), gpuSelftestPref()));
  }

  @Override
  public void restorePrefs() {
    PrefGuard.restore(app);
  }

  @Override
  public Boolean phantomLimitOff() {
    return HostFacts.phantomLimitOff();
  }

  // ------------------------------------------------------------------ 开关机

  @Override
  public void start(VmRef vm) {
    VmConfig c = cfg(vm);
    if (c != null) eng().startByLab(c);
  }

  @Override
  public void shutdown() {
    eng().shutdown();
  }

  @Override
  public void forceStop() {
    eng().forceStop();
  }

  @Override
  public void restart() {
    eng().restartByLab();
  }

  // ------------------------------------------------------------------ 测试

  @Override
  public boolean perfRun() {
    return eng().perfRun();
  }

  @Override
  public void perfBoth() {
    eng().perfBoth();
  }

  @Override
  public int perfWaitRemainingSec() {
    return eng().perfWaitRemainingSec();
  }

  @Override
  public void perfHostOnly() {
    eng().perfHostRun();
  }

  @Override
  public void m1Run() {
    eng().m1Run();
  }

  @Override
  public void c0Run() {
    eng().c0Run();
  }

  @Override
  public void runBench(boolean uml) {
    eng().runBench(uml);
  }

  @Override
  public void stopBench() {
    eng().stopBench();
  }

  @Override
  public boolean sceneRun() {
    return eng().sceneRun();
  }

  @Override
  public boolean selfCheckRun() {
    return eng().selfCheckRun();
  }

  @Override
  public void selfCheckCancel() {
    if (eng().checkBusy) eng().cancelJob();
  }

  @Override
  public Map<String, String> selfCheckResult(VmRef vm) {
    VmConfig c = vm == null ? null : eng().store.find(vm.id);
    return c == null ? null : LabEngineAccess.selfCheck(c);
  }

  @Override
  public void netDiagnose() {
    eng().netDiagnose();
  }

  @Override
  public void measureSmoothness() {
    eng().measureSmoothness();
  }

  @Override
  public void setAutoSwipe(boolean b) {
    eng().autoSwipe = b;
  }

  @Override
  public boolean autoSwipe() {
    return eng().autoSwipe;
  }

  @Override
  public void gpuProbeRun(boolean g0b) {
    eng().gpuProbeRun(g0b);
  }

  @Override
  public void gpuProbeRunC() {
    eng().gpuProbeRunC();
  }

  @Override
  public void gpuProbeRunCQti() {
    eng().gpuProbeRunCQti();
  }

  @Override
  public void setGpuRamp(boolean on) {
    eng().setGpuRamp(on);
  }

  @Override
  public boolean gpuRamp() {
    return eng().gpuRamp;
  }

  // ------------------------------------------------------------------ 读文字 / 数字

  @Override
  public String digestNow(VmRef vmOrNull) {
    String s = eng().digestNow(cfg(vmOrNull));
    return s == null ? "" : s;
  }

  @Override
  public String compareText() {
    return eng().compareText();
  }

  @Override
  public String benchLogTail(int maxChars) {
    VmEngine e = eng();
    String s;
    synchronized (e.benchLog) {
      s = e.benchLog.toString();
    }
    int max = Math.max(0, maxChars);
    return s.length() <= max ? s : s.substring(s.length() - max);
  }

  @Override
  public List<String> consoleLines() {
    return eng().lines();
  }

  @Override
  public List<String> errorLines() {
    return eng().errorLines();
  }

  @Override
  public List<File> bootDigests(VmRef vm) {
    VmConfig c = cfg(vm);
    return c == null ? Collections.<File>emptyList() : VmEngine.bootDigests(c);
  }

  @Override
  public List<File> failedLogs(VmRef vm) {
    VmConfig c = cfg(vm);
    return c == null ? Collections.<File>emptyList() : VmEngine.failedLogs(c);
  }

  @Override
  public Map<String, Long> perfMetrics(String slot) {
    return LabEngineAccess.perfMetrics(eng(), slot);
  }

  @Override
  public int guestVsyncHz() {
    return eng().guestVsyncHz();
  }

  @Override
  public String gfxStatsAndReset() {
    return LabEngineAccess.gfxStatsAndReset();
  }

  @Override
  public File newestLog(String prefix, long sinceMs) {
    return LabEngineAccess.newestLog(app, prefix, sinceMs);
  }

  @Override
  public String crashText(int maxChars) {
    return LabEngineAccess.crashText(app, maxChars);
  }

  // ------------------------------------------------------------------ 设备事实（白名单）

  /**
   * 只有 {@link #FACT_KEYS} 里的键。永不读各种设备标识（序列号、IMEI 一类）、Wi-Fi 名称、应用列表、剪贴板、内核命令行、虚拟机名字；
   * 内核只给发行号（x.y.z），指纹只给哈希前 12 位。
   */
  @Override
  public Map<String, String> deviceFacts() {
    Map<String, String> m = new LinkedHashMap<String, String>();
    m.put("sdk", String.valueOf(Build.VERSION.SDK_INT));
    m.put("soc", Build.VERSION.SDK_INT >= 31 ? ascii(Build.SOC_MODEL, 32) : "");
    m.put("kernel", kernelRelease());
    try {
      Intent bat = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
      if (bat != null) {
        int lv = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        m.put("battery_pct", String.valueOf(lv < 0 || sc <= 0 ? -1 : lv * 100 / sc));
        m.put("charging", String.valueOf(bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0));
        m.put("temp_c10", String.valueOf(bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)));
      }
    } catch (RuntimeException ignored) {
      // 读不到就不放
    }
    try {
      PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
      if (pm != null) {
        m.put("thermal", Build.VERSION.SDK_INT >= 29 ? String.valueOf(pm.getCurrentThermalStatus()) : "-1");
        m.put("power_save", String.valueOf(pm.isPowerSaveMode()));
        m.put("interactive", String.valueOf(pm.isInteractive()));
      }
    } catch (RuntimeException ignored) {
      // 读不到就不放
    }
    VmEngine e = eng();
    try {
      m.put("ram_total_mb", String.valueOf(e.store.totalRamMb()));
      m.put("ram_avail_mb", String.valueOf(e.store.availRamMb()));
      m.put("free_gb", String.valueOf(e.store.freeBytes() >> 30));
    } catch (RuntimeException ignored) {
      // 读不到就不放
    }
    Boolean off = HostFacts.phantomLimitOff();
    m.put("phantom", off == null ? "unknown" : off ? "limit_off" : "limit_on");
    m.put("image_ready", String.valueOf(LabEngineAccess.imageReady(e)));
    m.put("kernel_lib", String.valueOf(new File(app.getApplicationInfo().nativeLibraryDir, "libumlandroid.so").exists()));
    m.put("vm_count", String.valueOf(e.store.list().size()));
    m.put("run_mode", String.valueOf(e.runMode()));
    m.put("fp_hash", fpHash());
    try {
      DisplayManager dm = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
      Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
      if (d != null) {
        DisplayMetrics dmx = new DisplayMetrics();
        d.getRealMetrics(dmx);
        m.put("refresh_hz", String.valueOf(Math.round(d.getRefreshRate())));
        m.put("screen_w", String.valueOf(dmx.widthPixels));
        m.put("screen_h", String.valueOf(dmx.heightPixels));
      }
    } catch (RuntimeException ignored) {
      // 读不到就不放
    }
    // 兜底：任何不在白名单里的键都不出去
    List<String> allowed = java.util.Arrays.asList(FACT_KEYS);
    List<String> drop = new ArrayList<String>();
    for (String k : m.keySet()) if (!allowed.contains(k)) drop.add(k);
    for (String k : drop) m.remove(k);
    return m;
  }

  /** 内核发行号：只取开头的 x.y[.z]（os.version 后面带的构建主机 / 提交哈希都不要） */
  static String kernelRelease() {
    String v = System.getProperty("os.version");
    if (v == null) return "";
    Matcher m = KERNEL_REL.matcher(v.trim());
    return m.find() ? m.group() : "";
  }

  private static String fpHash() {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(String.valueOf(Build.FINGERPRINT).getBytes("UTF-8"));
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < 6; i++) sb.append(String.format(Locale.ROOT, "%02x", d[i] & 0xff));
      return sb.toString();
    } catch (Exception ex) {
      return "";
    }
  }

  private static String ascii(String s, int max) {
    if (s == null) return "";
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < s.length() && b.length() < max; i++) {
      char c = s.charAt(i);
      b.append(c >= 0x20 && c <= 0x7e ? c : '?');
    }
    return b.toString();
  }

  // ------------------------------------------------------------------ 事件

  @Override
  public AutoCloseable listen(final Events ev) {
    final VmEngine e = eng();
    final VmEngine.Listener l = new VmEngine.Listener() {
      @Override
      public void onChange() {}

      @Override
      public void onToast(String msg) {
        ev.onToast(msg);
      }

      @Override
      public void onResult(String title, String text) {
        ev.onResult(title, text);
      }

      @Override
      public void onBooted(VmConfig c) {
        ev.onBooted(c == null ? "" : c.id);
      }
    };
    e.addListener(l);
    return new AutoCloseable() {
      @Override
      public void close() {
        e.removeListener(l);
      }
    };
  }
}
