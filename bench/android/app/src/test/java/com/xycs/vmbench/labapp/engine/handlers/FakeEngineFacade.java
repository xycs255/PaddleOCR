package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.labapp.engine.EngineFacade;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 脚本化的假引擎：状态是一份可改的 Snap.Builder；每次「会改引擎状态的入口」被调用都记进 calls（带虚拟时间），
 * 之后可以在 hooks 里挂一个动作（比如 start 之后把 booting 置真、20 秒后 booted 置真）。读取类入口不记。
 */
final class FakeEngineFacade implements EngineFacade {
  final World world;
  final Snap.Builder s = new Snap.Builder();
  final List<String> calls = new CopyOnWriteArrayList<String>();
  final Map<String, Runnable> hooks = new HashMap<String, Runnable>();

  VmRef vm = new VmRef("abcd1234", false, false, 4);
  boolean noVm;
  String cannotStart;
  boolean needsRelaunch, gfxStale;
  Boolean phantomOff = Boolean.TRUE;
  int runMode;
  boolean cohost, selftest, autoSwipe = true, gpuRamp;
  boolean guardOk = true;
  /** 开机时被「引擎」读到的选项（start 当下的 runMode） */
  int runModeAtStart = -1;
  boolean cohostAtStart;

  boolean perfRunResult = true, sceneRunResult = true;
  int perfWaitRemaining;
  int vsyncHz = 60;
  final Map<String, Map<String, Long>> perf = new HashMap<String, Map<String, Long>>();
  String compareText = "对比表\n系统调用 100\n";
  String benchLog = "bench line 1\nbench line 2\n";
  String digest = "==启动信息==\nhello\n";
  List<String> console = new ArrayList<String>();
  List<String> errors = new ArrayList<String>();
  List<File> bootDigests = new ArrayList<File>();
  List<File> failedLogs = new ArrayList<File>();
  File newestProbe, newestTrace, newestG0c, newestQti;
  String crash = "";
  String gfxStats = "gl 123 rtt 45";
  Map<String, String> facts = new LinkedHashMap<String, String>();
  final List<Events> listeners = new ArrayList<Events>();
  RuntimeException throwOnStart;
  String lastNewestPrefix = "";

  FakeEngineFacade(World w) {
    this.world = w;
  }

  private void rec(String name) {
    calls.add(name);
    Runnable h = hooks.get(name);
    if (h != null) h.run();
  }

  /** 这个入口被调过几次 */
  int count(String name) {
    int n = 0;
    for (String c : calls) if (c.equals(name)) n++;
    return n;
  }

  boolean called(String name) {
    return count(name) > 0;
  }

  /** 一个引擎入口都没碰（读取类不算） */
  boolean untouched() {
    return calls.isEmpty();
  }

  void fireResult(String title, String text) {
    for (Events e : new ArrayList<Events>(listeners)) e.onResult(title, text);
  }

  // ---------------------------------------------------------------- 读取类（不记）

  @Override
  public Snap snap() {
    return s.build();
  }

  @Override
  public String deviceLine() {
    return "App 版本 test";
  }

  @Override
  public String appVersion() {
    return "test";
  }

  @Override
  public VmRef findVm(String idOrFirst) {
    if (noVm || idOrFirst == null) return null;
    if ("first".equals(idOrFirst) || vm.id.equals(idOrFirst)) return vm;
    return null;
  }

  @Override
  public String cannotStart(VmRef v) {
    return cannotStart;
  }

  @Override
  public boolean needsRelaunch(VmRef v) {
    return needsRelaunch;
  }

  @Override
  public boolean gfxModeStale() {
    return gfxStale;
  }

  @Override
  public int runMode() {
    return runMode;
  }

  @Override
  public boolean cohostTestPref() {
    return cohost;
  }

  @Override
  public boolean gpuSelftestPref() {
    return selftest;
  }

  @Override
  public Boolean phantomLimitOff() {
    return phantomOff;
  }

  @Override
  public boolean gpuRamp() {
    return gpuRamp;
  }

  @Override
  public int perfWaitRemainingSec() {
    return perfWaitRemaining;
  }

  @Override
  public boolean autoSwipe() {
    return autoSwipe;
  }

  @Override
  public String digestNow(VmRef v) {
    calls.add("digestNow:" + (v == null ? "null" : v.id));
    return digest;
  }

  @Override
  public String compareText() {
    return compareText;
  }

  @Override
  public String benchLogTail(int maxChars) {
    return benchLog.length() <= maxChars ? benchLog : benchLog.substring(benchLog.length() - maxChars);
  }

  @Override
  public List<String> consoleLines() {
    return new ArrayList<String>(console);
  }

  @Override
  public List<String> errorLines() {
    return new ArrayList<String>(errors);
  }

  @Override
  public List<File> bootDigests(VmRef v) {
    return bootDigests;
  }

  @Override
  public List<File> failedLogs(VmRef v) {
    return failedLogs;
  }

  @Override
  public Map<String, Long> perfMetrics(String slot) {
    Map<String, Long> m = perf.get(slot);
    return m == null ? Collections.<String, Long>emptyMap() : m;
  }

  @Override
  public int guestVsyncHz() {
    return vsyncHz;
  }

  @Override
  public Map<String, String> deviceFacts() {
    return facts;
  }

  @Override
  public File newestLog(String prefix, long sinceMs) {
    lastNewestPrefix = prefix;
    calls.add("newestLog:" + prefix);
    if ("gpu-probe-".equals(prefix)) return newestProbe;
    if ("gpu-trace-".equals(prefix)) return newestTrace;
    if ("gpu-g0c-".equals(prefix)) return newestG0c;
    if ("gpu-g0cq-".equals(prefix)) return newestQti;
    return null;
  }

  @Override
  public String crashText(int maxChars) {
    return crash;
  }

  @Override
  public AutoCloseable listen(final Events e) {
    listeners.add(e);
    return new AutoCloseable() {
      @Override
      public void close() {
        listeners.remove(e);
      }
    };
  }

  // ---------------------------------------------------------------- 会改状态的入口（记）

  @Override
  public void setRunMode(int m) {
    runMode = m;
    rec("setRunMode:" + m);
  }

  @Override
  public void setCohostTestPref(boolean b) {
    cohost = b;
    rec("setCohostTestPref:" + b + "@" + (world.now));
  }

  @Override
  public void setGpuSelftestPref(boolean b) {
    selftest = b;
    rec("setGpuSelftestPref:" + b);
  }

  boolean guarded;
  int savedRunMode;
  boolean savedCohost, savedSelftest;

  @Override
  public boolean guardPrefs() {
    calls.add("guardPrefs");
    if (!guardOk || guarded) return false;
    guarded = true;
    savedRunMode = runMode;
    savedCohost = cohost;
    savedSelftest = selftest;
    return true;
  }

  @Override
  public void restorePrefs() {
    calls.add("restorePrefs");
    if (!guarded) return;
    runMode = savedRunMode;
    cohost = savedCohost;
    selftest = savedSelftest;
    guarded = false;
  }

  @Override
  public void start(VmRef v) {
    runModeAtStart = runMode;
    cohostAtStart = cohost;
    rec("start");
    if (throwOnStart != null) throw throwOnStart;
  }

  @Override
  public void shutdown() {
    rec("shutdown");
  }

  @Override
  public void forceStop() {
    rec("forceStop");
  }

  @Override
  public void restart() {
    rec("restart");
  }

  @Override
  public boolean perfRun() {
    rec("perfRun");
    return perfRunResult;
  }

  @Override
  public void perfBoth() {
    rec("perfBoth");
  }

  @Override
  public void perfHostOnly() {
    rec("perfHostOnly");
  }

  @Override
  public void m1Run() {
    rec("m1Run");
  }

  @Override
  public void c0Run() {
    rec("c0Run");
  }

  @Override
  public void runBench(boolean uml) {
    rec("runBench:" + uml);
  }

  @Override
  public void stopBench() {
    rec("stopBench");
  }

  @Override
  public boolean sceneRun() {
    rec("sceneRun");
    return sceneRunResult;
  }

  boolean checkRunResult = true;
  java.util.Map<String, String> checkResult;

  @Override
  public boolean selfCheckRun() {
    rec("selfCheckRun");
    return checkRunResult;
  }

  @Override
  public void selfCheckCancel() {
    rec("selfCheckCancel");
  }

  @Override
  public java.util.Map<String, String> selfCheckResult(VmRef vm) {
    return checkResult;
  }

  @Override
  public void netDiagnose() {
    rec("netDiagnose");
  }

  @Override
  public void measureSmoothness() {
    rec("measureSmoothness");
  }

  @Override
  public void setAutoSwipe(boolean b) {
    autoSwipe = b;
    rec("setAutoSwipe:" + b);
  }

  @Override
  public void gpuProbeRun(boolean g0b) {
    rec("gpuProbeRun:" + g0b);
  }

  @Override
  public void gpuProbeRunC() {
    rec("gpuProbeRunC");
  }

  @Override
  public void gpuProbeRunCQti() {
    rec("gpuProbeRunCQti");
  }

  @Override
  public void setGpuRamp(boolean on) {
    gpuRamp = on;
    rec("setGpuRamp:" + on);
  }

  @Override
  public String gfxStatsAndReset() {
    rec("gfxStatsAndReset");
    return gfxStats;
  }
}
