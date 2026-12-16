package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 真引擎（空的虚拟机列表）上的只读行为：快照合理、没有虚拟机、设备事实只含白名单键、监听可注销。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class RealEngineFacadeTest {
  private Context app;

  @Before
  public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    Class<?> store = Class.forName("com.xycs.vmbench.VmStore");
    for (Field f : store.getDeclaredFields()) {
      if (Modifier.isStatic(f.getModifiers()) && f.getType() == store) {
        f.setAccessible(true);
        f.set(null, null);
      }
    }
    Field inst = Class.forName("com.xycs.vmbench.VmEngine").getDeclaredField("inst");
    inst.setAccessible(true);
    inst.set(null, null);
    app.getSharedPreferences("vm", 0).edit().clear().commit();
  }

  @Test
  public void constructorDoesNotCreateTheEngine() throws Exception {
    new RealEngineFacade(app);
    Class<?> vm = Class.forName("com.xycs.vmbench.VmEngine");
    assertFalse((Boolean) vm.getMethod("exists").invoke(null));
  }

  @Test
  public void snapshotOfAnIdleEngine() {
    RealEngineFacade f = new RealEngineFacade(app);
    EngineFacade.Snap s = f.snap();
    assertFalse(s.running);
    assertFalse(s.booted);
    assertFalse(s.booting);
    assertFalse(s.perfBusy || s.benchBusy || s.m1Busy || s.gpuBusy || s.sceneBusy || s.smoothBusy);
    assertNotNull(s.bootTag);
    assertNotNull(s.currentVmId);
    assertNull(s.job);
    assertFalse(s.activityBusy("vm"));
  }

  @Test
  public void noVmInAnEmptyStore() {
    RealEngineFacade f = new RealEngineFacade(app);
    EngineFacade.VmRef first = f.findVm("first");
    if (first == null) {
      assertNull(f.findVm("nosuchid"));
      assertNull(f.findVm(null));
    }
    assertNull(f.findVm("zzzzzzzz"));
  }

  @Test
  public void deviceFactsKeysAreWhitelistedAndCarryNoIdentifiers() {
    RealEngineFacade f = new RealEngineFacade(app);
    Map<String, String> m = f.deviceFacts();
    List<String> allowed = Arrays.asList(RealEngineFacade.FACT_KEYS);
    for (Map.Entry<String, String> e : m.entrySet()) {
      assertTrue(e.getKey(), allowed.contains(e.getKey()));
      assertTrue(e.getKey() + "=" + e.getValue(), e.getValue().length() <= 64);
    }
    String fp = m.get("fp_hash");
    if (fp != null) assertTrue(fp.matches("[0-9a-f]{12}"));
    String k = m.get("kernel");
    if (k != null) assertTrue(k, k.matches("[0-9]+\\.[0-9]+(\\.[0-9]+)?"));
    String ph = m.get("phantom");
    if (ph != null) assertTrue(ph, ph.equals("limit_off") || ph.equals("limit_on") || ph.equals("unknown"));
  }

  @Test
  public void listenRegistersAndUnregisters() throws Exception {
    RealEngineFacade f = new RealEngineFacade(app);
    EngineFacade.Events ev = new EngineFacade.Events() {
      @Override
      public void onToast(String m) {}

      @Override
      public void onResult(String t, String x) {}

      @Override
      public void onBooted(String id) {}
    };
    AutoCloseable c = f.listen(ev);
    assertNotNull(c);
    c.close();
    c.close();  // 重复关闭无害
  }

  @Test
  public void prefSettersWriteTheEnginePrefsFile() {
    RealEngineFacade f = new RealEngineFacade(app);
    f.setRunMode(1);
    f.setCohostTestPref(true);
    f.setGpuSelftestPref(true);
    assertEquals(1, f.runMode());
    assertTrue(f.cohostTestPref());
    assertTrue(f.gpuSelftestPref());
    assertTrue(f.guardPrefs());
    f.setRunMode(0);
    f.setCohostTestPref(false);
    f.setGpuSelftestPref(false);
    f.restorePrefs();
    assertEquals(1, f.runMode());
    assertTrue(f.cohostTestPref());
    assertTrue(f.gpuSelftestPref());
    assertFalse("还原后日志应当没了", new File(app.getNoBackupFilesDir(), "lab/prefs-undo.txt").exists());
  }
}
