package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.Test;

/** 窄接口：方法集合钉死；没有往虚拟机送字符 / 装应用 / 导入 / 克隆 / 清空一类入口；接受 String 的只有 id / 槽位 / 前缀三种。 */
public class EngineFacadeSurfaceTest {
  private static final String[] EXPECTED = {
    "appVersion", "autoSwipe", "benchLogTail", "bootDigests", "c0Run", "cannotStart", "cohostTestPref", "compareText", "consoleLines",
    "crashText", "deviceFacts", "deviceLine", "digestNow", "errorLines", "failedLogs", "findVm", "forceStop", "gfxModeStale",
    "gfxStatsAndReset", "gpuProbeRun", "gpuProbeRunC", "gpuProbeRunCQti", "gpuRamp", "gpuSelftestPref", "guardPrefs", "guestVsyncHz",
    "listen", "m1Run", "measureSmoothness", "needsRelaunch", "netDiagnose", "newestLog", "perfBoth", "perfHostOnly", "perfMetrics",
    "perfRun", "perfWaitRemainingSec", "phantomLimitOff", "restart", "restorePrefs", "runBench", "runMode", "sceneRun", "selfCheckCancel", "selfCheckResult", "selfCheckRun", "setAutoSwipe",
    "setCohostTestPref", "setGpuRamp", "setGpuSelftestPref", "setRunMode", "shutdown", "snap", "start", "stopBench"
  };
  private static final Pattern FORBIDDEN = Pattern.compile(
      "(?i)^(send.*|importApk|importSystem|install.*|ksu.*|cloneVm|factoryReset|deleteAll|setExtraArgs|shareDir|setGfxMode|runJob|exportLog|writeFullLog|exec.*|shell.*|run)$");

  @Test
  public void methodSetIsPinned() {
    TreeSet<String> have = new TreeSet<String>();
    for (Method m : EngineFacade.class.getMethods()) have.add(m.getName());
    assertEquals(new TreeSet<String>(Arrays.asList(EXPECTED)), have);
  }

  @Test
  public void noForbiddenNames() {
    for (Method m : EngineFacade.class.getMethods()) assertFalse(m.getName(), FORBIDDEN.matcher(m.getName()).matches());
  }

  @Test
  public void stringParametersOnlyAreIdsSlotsAndPrefixes() {
    TreeSet<String> withString = new TreeSet<String>();
    for (Method m : EngineFacade.class.getMethods()) {
      for (Class<?> p : m.getParameterTypes()) {
        if (p == String.class || p == Map.class || p == java.io.File.class || p == java.net.URL.class || p == java.net.URI.class) withString.add(m.getName());
      }
    }
    assertEquals(new TreeSet<String>(Arrays.asList("findVm", "perfMetrics", "newestLog")), withString);
  }

  @Test
  public void noPublicMethodsOnTheFacadeClassBeyondTheInterface() {
    TreeSet<String> iface = new TreeSet<String>();
    for (Method m : EngineFacade.class.getMethods()) iface.add(m.getName());
    for (Method m : RealEngineFacade.class.getDeclaredMethods()) {
      if (Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers())) assertTrue(m.getName(), iface.contains(m.getName()));
    }
  }
}
