package com.xycs.vmbench.labapp.engine;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * 远程动作能碰到的引擎的全部（窄接口）。A 拥有实现（RealEngineFacade）并只许往里加方法；
 * 接口里没有任何接受 String 命令/路径/URL 的方法；往虚拟机里送字符、装应用、导入系统、克隆/清空虚拟机一类入口永远不进来。
 */
public interface EngineFacade {
  /** 引擎状态的不可变快照 */
  final class Snap {
    public final boolean running, booted, booting, shuttingDown, perfBusy, benchBusy, m1Busy, gpuBusy, sceneBusy, smoothBusy,
        ksuBusy, importing, importingSys, downloading, perfPlan;
    public final int stage, level, cpuPct, bootMode, gpuRunKind, runMode;
    public final long rssMb;
    /** currentVmId: "" 无；job: null 无；gpuBlocked: null = 可以跑 GPU 探路 */
    public final String bootTag, currentVmId, job, gpuBlocked, thermal, serviceNote, selinux;
    public final boolean surface, gfxLoaded;

    /** 可变的构造器：字段名与 Snap 一致，没设的都是 false/0/""。 */
    public static final class Builder {
      public boolean running, booted, booting, shuttingDown, perfBusy, benchBusy, m1Busy, gpuBusy, sceneBusy, smoothBusy,
          ksuBusy, importing, importingSys, downloading, perfPlan, surface, gfxLoaded;
      public int stage, level, cpuPct, bootMode, gpuRunKind, runMode;
      public long rssMb;
      public String bootTag = "", currentVmId = "", job, gpuBlocked, thermal = "", serviceNote = "", selinux = "";

      public Snap build() {
        return new Snap(this);
      }
    }

    private Snap(Builder b) {
      running = b.running;
      booted = b.booted;
      booting = b.booting;
      shuttingDown = b.shuttingDown;
      perfBusy = b.perfBusy;
      benchBusy = b.benchBusy;
      m1Busy = b.m1Busy;
      gpuBusy = b.gpuBusy;
      sceneBusy = b.sceneBusy;
      smoothBusy = b.smoothBusy;
      ksuBusy = b.ksuBusy;
      importing = b.importing;
      importingSys = b.importingSys;
      downloading = b.downloading;
      perfPlan = b.perfPlan;
      stage = b.stage;
      level = b.level;
      cpuPct = b.cpuPct;
      bootMode = b.bootMode;
      gpuRunKind = b.gpuRunKind;
      runMode = b.runMode;
      rssMb = b.rssMb;
      bootTag = b.bootTag == null ? "" : b.bootTag;
      currentVmId = b.currentVmId == null ? "" : b.currentVmId;
      job = b.job;
      selinux = b.selinux == null ? "" : b.selinux;
      gpuBlocked = b.gpuBlocked;
      thermal = b.thermal == null ? "" : b.thermal;
      serviceNote = b.serviceNote == null ? "" : b.serviceNote;
      surface = b.surface;
      gfxLoaded = b.gfxLoaded;
    }

    public static Snap idle() {
      return new Builder().build();
    }

    /**
     * 「活动」的定义（LabBridge.busyGroup 与处理器共用）：
     * vm = perfBusy|benchBusy|m1Busy|sceneBusy|smoothBusy|ksuBusy|importing|importingSys|downloading|job!=null|booting|shuttingDown；
     * gpu = gpuBusy 或 gpuBlocked（上次探路卡住）。虚拟机开着本身（running）不算活动，只是状态。
     */
    public boolean activityBusy(String group) {
      if ("vm".equals(group)) {
        return perfBusy || benchBusy || m1Busy || sceneBusy || smoothBusy || ksuBusy || importing || importingSys
            || downloading || job != null || booting || shuttingDown;
      }
      if ("gpu".equals(group)) return gpuBusy || (gpuBlocked != null && !gpuBlocked.contains("先停掉虚拟机"));
      return false;
    }
  }

  /** 一台虚拟机的最小引用（不含名字） */
  final class VmRef {
    public final String id;
    public final boolean net, gsi;
    public final int cpus;

    public VmRef(String id, boolean net, boolean gsi, int cpus) {
      this.id = id;
      this.net = net;
      this.gsi = gsi;
      this.cpus = cpus;
    }
  }

  interface Events {
    void onToast(String m);

    void onResult(String title, String text);

    void onBooted(String vmId);
  }

  Snap snap();

  String deviceLine();

  String appVersion();

  /** "first" = 列表第一台；没有 -> null */
  VmRef findVm(String idOrFirst);

  String cannotStart(VmRef vm);

  boolean needsRelaunch(VmRef vm);

  boolean gfxModeStale();

  int runMode();

  void setRunMode(int m);

  boolean cohostTestPref();

  void setCohostTestPref(boolean b);

  boolean gpuSelftestPref();

  void setGpuSelftestPref(boolean b);

  /**
   * 改运行模式 / 同址测试 / GPU 自检这三个选项之前先调：把旧值写进还原日志（进程被杀后下次启动会回滚）。
   * 已经有一份没还原的日志（别的调用正在改）返回 false，调用方不许再改。
   */
  boolean guardPrefs();

  /** 把还原日志里的旧值写回去并删掉日志；没有日志什么也不做（可重复调用）。 */
  void restorePrefs();

  /** 系统「停用子进程限制」开关：TRUE = 已停用（限制已关）、FALSE = 限制还开着、null = 读不到。 */
  Boolean phantomLimitOff();

  /** 界面上「GPU 探路同时跑内存斜坡」开关现在的值 */
  boolean gpuRamp();

  void start(VmRef vm);

  void shutdown();

  void forceStop();

  void restart();

  boolean perfRun();

  void perfBoth();

  int perfWaitRemainingSec();

  void perfHostOnly();

  void m1Run();

  void c0Run();

  void runBench(boolean uml);

  void stopBench();

  boolean sceneRun();

  /** 开始一键自检；没开始返回 false */
  boolean selfCheckRun();

  /** 自检在跑就让它停（别的活不动） */
  void selfCheckCancel();

  /** 这台上次自检：{"time", "ok", "warn", "fail", "skip"（计数）, "bad"（没过的短名字）, "text"}；没测过返回 null */
  Map<String, String> selfCheckResult(VmRef vm);

  void netDiagnose();

  void measureSmoothness();

  void setAutoSwipe(boolean b);

  boolean autoSwipe();

  void gpuProbeRun(boolean g0b);

  void gpuProbeRunC();

  void gpuProbeRunCQti();

  void setGpuRamp(boolean on);

  String digestNow(VmRef vmOrNull);

  String compareText();

  String benchLogTail(int maxChars);

  List<String> consoleLines();

  List<String> errorLines();

  List<File> bootDigests(VmRef vm);

  List<File> failedLogs(VmRef vm);

  Map<String, Long> perfMetrics(String slot);

  int guestVsyncHz();

  /** 白名单字段（见 device.facts 动作的设计） */
  Map<String, String> deviceFacts();

  String gfxStatsAndReset();

  File newestLog(String prefix, long sinceMs);

  String crashText(int maxChars);

  /** 注册引擎的事件监听，close() 注销 */
  AutoCloseable listen(Events e);
}
