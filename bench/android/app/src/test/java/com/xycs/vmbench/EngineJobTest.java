package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.Looper;
import java.io.OutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎的后台活（互斥、取消、出错、前台服务）和「虚拟机怎么停的」判定、重启兜底 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class EngineJobTest {
  private VmEngine e;
  private Application app;
  private final List<String> toasts = new ArrayList<>();

  @Before public void setUp() throws Exception {
    for (Class<?> k : new Class<?>[] {VmEngine.class, VmStore.class}) {
      Field f = k.getDeclaredField("inst");
      f.setAccessible(true);
      f.set(null, null);
    }
    app = RuntimeEnvironment.getApplication();
    e = VmEngine.get(app);
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig c) {}
    });
  }

  private static void set(Object o, String n, Object v) throws Exception {
    Field f = VmEngine.class.getDeclaredField(n);
    f.setAccessible(true);
    f.set(o, v);
  }

  private void waitIdle() throws Exception {
    for (int i = 0; i < 500 && e.job != null; i++) Thread.sleep(10);
    assertNull(e.job);
    Thread.sleep(50);
    shadowOf(Looper.getMainLooper()).idle();
  }

  @Test public void secondJobIsRefusedAndFirstUnharmed() throws Exception {
    CountDownLatch go = new CountDownLatch(1);
    boolean[] ran = new boolean[3];
    assertTrue(e.runJob("复制", () -> go.await(), () -> ran[0] = true));
    assertFalse(e.runJob("恢复出厂", () -> ran[1] = true, () -> ran[2] = true));
    shadowOf(Looper.getMainLooper()).idle();
    assertEquals("复制", e.job);
    assertTrue(toasts.toString(), toasts.contains("复制，等它做完"));
    VmConfig c = e.store.create("a");
    assertEquals("复制，等它做完", e.cannotModify(c));
    go.countDown();
    waitIdle();
    assertTrue(ran[0]);
    assertFalse(ran[1] || ran[2]);
    assertNull(e.cannotModify(c));
  }

  @Test public void anErrorStillReleasesTheSlot() throws Exception {
    String[] why = {null};
    e.runJob("备份", false, () -> { throw new OutOfMemoryError(); }, () -> why[0] = "done", w -> why[0] = w);
    waitIdle();
    assertEquals("手机内存不够", why[0]);
  }

  @Test public void cancelIsNotAFailure() throws Exception {
    String[] why = {null};
    e.runJob("备份", true, () -> { while (true) { e.jobStep(1, 10); Thread.sleep(5); } }, null, w -> why[0] = w);
    e.cancelJob();
    waitIdle();
    assertEquals("已取消", why[0]);
    assertTrue(toasts.toString(), toasts.contains("备份：已取消"));
  }

  @Test public void uncancelableIgnoresCancel() throws Exception {
    CountDownLatch go = new CountDownLatch(1);
    boolean[] ok = {false};
    e.runJob("换系统", () -> { go.await(); e.jobStep(1, 1); }, () -> ok[0] = true);
    e.cancelJob();
    go.countDown();
    waitIdle();
    assertTrue(ok[0]);
  }

  @Test public void onlyLongJobsStartTheForegroundService() throws Exception {
    e.runJob("短", () -> {}, null);
    waitIdle();
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
    assertNull(shadowOf(app).getNextStartedService());
    CountDownLatch go = new CountDownLatch(1);
    e.runJob("长", () -> go.await(), null);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
    assertNotNull(shadowOf(app).getNextStartedService());
    go.countDown();
    waitIdle();
  }

  @Test public void howItEnded() {
    int d = VmEngine.DONE;
    assertEquals(VmEngine.END_OFF, VmEngine.endKind(d, true, 137, false));
    assertEquals(VmEngine.END_OFF, VmEngine.endKind(3, true, 0, false));
    assertEquals(VmEngine.END_BOOT_FAILED, VmEngine.endKind(d - 1, false, 137, false));
    assertEquals(VmEngine.END_OFF, VmEngine.endKind(d, false, 0, false));
    assertEquals(VmEngine.END_OFF, VmEngine.endKind(d, false, 1, true));
    assertEquals(VmEngine.END_CRASHED, VmEngine.endKind(d, false, 137, false));
    assertTrue(VmEngine.exitReason(137).contains("杀掉"));
    assertTrue(VmEngine.exitReason(134).contains("134"));
  }

  @Test public void quickRebootsCountOnlyUnfinishedBootsInARow() {
    int n = 0;
    n = VmEngine.nextQuickReboots(n, 30, false);
    n = VmEngine.nextQuickReboots(n, 30, false);
    assertEquals(2, n);
    assertEquals(0, VmEngine.nextQuickReboots(n, 90, true));
    assertEquals(0, VmEngine.nextQuickReboots(n, 300, false));
    assertEquals(3, VmEngine.nextQuickReboots(n, 30, false));
  }

  private static final class FakeVm extends Process {
    boolean killed;
    final java.io.ByteArrayOutputStream console = new java.io.ByteArrayOutputStream();
    @Override public OutputStream getOutputStream() { return console; }
    @Override public InputStream getInputStream() { return null; }
    @Override public InputStream getErrorStream() { return null; }
    @Override public int waitFor() { return 0; }
    @Override public int exitValue() { return 0; }
    @Override public void destroy() { killed = true; }
  }

  @Test public void stuckRebootIsForcedAfterAMinute() throws Exception {
    FakeVm p = new FakeVm();
    set(e, "vm", p);
    set(e, "console", new java.io.OutputStreamWriter(p.console, "UTF-8"));
    e.stage = VmEngine.DONE;
    e.restart();
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(50));
    assertFalse(p.killed);
    // 控制台由另一个线程写：机器忙时要等它写完
    for (int i = 0; i < 200 && p.console.size() == 0; i++) Thread.sleep(10);
    assertTrue(p.console.toString("UTF-8").contains("su 0 reboot\n"));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15));
    assertTrue(p.killed);
    set(e, "vm", null);
  }

  @Test public void commandsKeepTheirOrder() throws Exception {
    FakeVm p = new FakeVm();
    set(e, "vm", p);
    set(e, "console", new java.io.OutputStreamWriter(p.console, "UTF-8"));
    StringBuilder want = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      e.send("c" + i);
      want.append("c").append(i).append('\n');
    }
    for (int i = 0; i < 200 && p.console.size() < want.length(); i++) Thread.sleep(10);
    assertEquals(want.toString(), p.console.toString("UTF-8"));
    set(e, "vm", null);
  }
}
