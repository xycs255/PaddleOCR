package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 转屏接进引擎以后：记号真的存盘、横着时不让测流畅度、关机前先转回 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class EngineRotationTest {
  private VmEngine e;
  private final List<String> toasts = new ArrayList<>();
  private final ByteArrayOutputStream console = new ByteArrayOutputStream();

  private final Process vm = new Process() {
    @Override public OutputStream getOutputStream() { return console; }
    @Override public InputStream getInputStream() { return null; }
    @Override public InputStream getErrorStream() { return null; }
    @Override public int waitFor() { return 0; }
    @Override public int exitValue() { return 0; }
    @Override public void destroy() {}
  };

  private void set(String n, Object v) throws Exception {
    Field f = VmEngine.class.getDeclaredField(n);
    f.setAccessible(true);
    f.set(e, v);
  }

  @Before public void setUp() throws Exception {
    for (Class<?> k : new Class<?>[] {VmEngine.class, VmStore.class}) {
      Field f = k.getDeclaredField("inst");
      f.setAccessible(true);
      f.set(null, null);
    }
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig c) {}
    });
    set("vm", vm);
    set("console", new OutputStreamWriter(console, "UTF-8"));
    e.stage = VmEngine.DONE;
  }

  @After public void tearDown() throws Exception {
    set("vm", null);
  }

  /** 假装虚拟机跑完了那段脚本：等控制台收到那一行，把结果文件写进共享目录 */
  private String answer(int rc, String out) throws Exception {
    for (int i = 0; i < 500; i++) {
      Matcher m = Pattern.compile("/\\.run/([0-9a-f]{8})/go\\.sh").matcher(console.toString("UTF-8"));
      if (m.find()) {
        File d = new File(e.shareDir(), ".run/" + m.group(1));
        String cmd = new String(Files.readAllBytes(new File(d, "cmd").toPath()), "UTF-8");
        Files.write(new File(d, "out").toPath(), out.getBytes("UTF-8"));
        Files.write(new File(d, "pid").toPath(), "1\n".getBytes("UTF-8"));
        Files.write(new File(d, "rc").toPath(), (rc + "\n").getBytes("UTF-8"));
        console.reset();
        return cmd;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("控制台没收到命令");
  }

  private void idle() throws Exception {
    for (int i = 0; i < 500 && e.rotation.busy(); i++) Thread.sleep(10);
    assertFalse(e.rotation.busy());
    shadowOf(Looper.getMainLooper()).idle();
  }

  @Test public void landscapeIsRememberedBlocksSmoothnessAndIsUndoneBeforePowerOff() throws Exception {
    e.rotation.set("vm1", true, null);
    assertTrue(answer(0, "free\n").contains("cmd window user-rotation lock 1"));
    idle();
    assertTrue(e.rotation.landscape());
    assertEquals("free", e.store.prefs().getString("land.vm1", null));

    e.measureSmoothness();
    shadowOf(Looper.getMainLooper()).idle();
    assertFalse(e.smoothBusy);
    assertTrue(toasts.toString(), toasts.contains("横屏时测不了流畅度：先切回竖屏"));

    e.shutdown();
    for (int i = 0; i < 200 && !console.toString("UTF-8").contains("reboot"); i++) Thread.sleep(10);
    assertEquals("timeout 3 cmd window user-rotation lock 0; timeout 3 cmd window fixed-to-user-rotation default; su 0 reboot -p\n", console.toString("UTF-8"));
    assertFalse(e.rotation.landscape());

    // 下次开机完成：还记着，再转一次，成功才忘掉
    console.reset();
    e.rotation.onBooted("vm1");
    assertTrue(answer(0, "").contains("user-rotation free"));
    idle();
    assertNull(e.store.prefs().getString("land.vm1", null));
  }
}
