package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 还原日志：改选项前先写旧值；进程被杀后下次启动回滚；嵌套拒绝；日志里只有三个键。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class PrefGuardTest {
  private Context app;

  @Before
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    PrefGuard.restore(app);
    prefs().edit().clear().commit();
  }

  @After
  public void tearDown() {
    PrefGuard.restore(app);
  }

  private SharedPreferences prefs() {
    return app.getSharedPreferences(PrefGuard.PREFS, Context.MODE_PRIVATE);
  }

  @Test
  public void prefsNameMatchesTheEngineStore() throws Exception {
    Class<?> c = Class.forName("com.xycs.vmbench.VmStore");
    Field f = c.getDeclaredField("PREFS");
    f.setAccessible(true);
    assertEquals(f.get(null), PrefGuard.PREFS);
  }

  @Test
  public void beginThenRestoreIsTheNormalPath() throws Exception {
    prefs().edit().putInt("runMode", 1).putBoolean("cohostTest", false).putBoolean("gpuSelftest", false).commit();
    assertTrue(PrefGuard.begin(app, PrefGuard.snapshot(1, false, false)));
    File f = PrefGuard.file(app);
    assertTrue(f.isFile());
    String body = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    assertEquals("runMode=1\ncohostTest=false\ngpuSelftest=false\n", body);
    prefs().edit().putInt("runMode", 0).putBoolean("cohostTest", true).putBoolean("gpuSelftest", true).commit();
    PrefGuard.restore(app);
    assertEquals(1, prefs().getInt("runMode", 9));
    assertFalse(prefs().getBoolean("cohostTest", true));
    assertFalse(prefs().getBoolean("gpuSelftest", true));
    assertFalse(f.exists());
    PrefGuard.restore(app);  // 可重复
    assertEquals(1, prefs().getInt("runMode", 9));
  }

  @Test
  public void nestedBeginIsRejectedUntilRestored() {
    assertTrue(PrefGuard.begin(app, PrefGuard.snapshot(0, false, false)));
    assertFalse(PrefGuard.begin(app, PrefGuard.snapshot(1, true, true)));
    PrefGuard.restore(app);
    assertTrue(PrefGuard.begin(app, PrefGuard.snapshot(0, false, false)));
  }

  @Test
  public void killedProcessIsRolledBackOnNextStart() throws Exception {
    prefs().edit().putInt("runMode", 0).putBoolean("cohostTest", false).putBoolean("gpuSelftest", false).commit();
    assertTrue(PrefGuard.begin(app, PrefGuard.snapshot(0, false, false)));
    byte[] saved = Files.readAllBytes(PrefGuard.file(app).toPath());
    prefs().edit().putInt("runMode", 1).putBoolean("cohostTest", true).commit();  // 处理器改了选项……
    // ……然后进程被杀：日志留在盘上，内存里的状态没了
    Field a = PrefGuard.class.getDeclaredField("active");
    a.setAccessible(true);
    a.setBoolean(null, false);
    assertTrue(PrefGuard.file(app).exists());
    PrefGuard.recover(app);
    assertEquals(0, prefs().getInt("runMode", 9));
    assertFalse(prefs().getBoolean("cohostTest", true));
    assertFalse(PrefGuard.file(app).exists());
    assertEquals(saved.length > 0, true);
  }

  @Test
  public void recoverLeavesALiveSessionsLogAlone() throws Exception {
    prefs().edit().putInt("runMode", 0).putBoolean("cohostTest", false).putBoolean("gpuSelftest", false).commit();
    assertTrue(PrefGuard.begin(app, PrefGuard.snapshot(0, false, false)));
    prefs().edit().putInt("runMode", 1).commit();   // 会话正在用的临时值
    PrefGuard.recover(app);                          // 主界面 onCreate 也会调：本进程里有进行中的 begin，不能提前还原
    assertEquals(1, prefs().getInt("runMode", 9));
    assertTrue(PrefGuard.file(app).exists());
    PrefGuard.restore(app);
    assertEquals(0, prefs().getInt("runMode", 9));
  }

  @Test
  public void staleLogIsRecoveredBeforeANewBegin() throws Exception {
    File f = PrefGuard.file(app);
    f.getParentFile().mkdirs();
    Files.write(f.toPath(), "runMode=1\ncohostTest=false\ngpuSelftest=false\n".getBytes(StandardCharsets.UTF_8));
    prefs().edit().putInt("runMode", 0).putBoolean("cohostTest", true).commit();
    assertTrue(PrefGuard.begin(app, PrefGuard.snapshot(0, true, false)));
    assertEquals(1, prefs().getInt("runMode", 9));  // 先回滚了上个进程的
    assertFalse(prefs().getBoolean("cohostTest", true));
  }

  @Test
  public void badOrForeignContentIsIgnoredAndDeleted() throws Exception {
    File f = PrefGuard.file(app);
    f.getParentFile().mkdirs();
    Files.write(f.toPath(), "runMode=7\nevil=1\nsu=rm -rf /\n".getBytes(StandardCharsets.UTF_8));
    prefs().edit().putInt("runMode", 1).commit();
    PrefGuard.recover(app);
    assertEquals(1, prefs().getInt("runMode", 9));
    assertFalse(f.exists());
    Map<String, ?> all = prefs().getAll();
    assertFalse(all.containsKey("evil"));
    assertFalse(all.containsKey("su"));
  }

  @Test
  public void onlyTheThreeKeysAreAccepted() {
    Map<String, String> m = PrefGuard.snapshot(1, true, false);
    assertEquals(3, m.size());
    m.put("extra", "x");
    assertFalse(PrefGuard.begin(app, m));
    assertFalse(PrefGuard.begin(app, null));
    assertFalse(PrefGuard.begin(app, new java.util.HashMap<String, String>()));
    assertFalse(PrefGuard.file(app).exists());
  }
}
