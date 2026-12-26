package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.Looper;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowStatFs;

/** 引擎这一层的下载：状态、取消、有虚拟机开着时等关机再换；导入 GSI 取消；关掉一台并开另一台 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ImageEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private Application app;
  private FakeImage net;
  private final List<String> toasts = new ArrayList<>(), relaunch = new ArrayList<>();

  @Before public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    space(20L << 30);
    fresh();
  }

  /** 相当于 App 被杀后重新打开 */
  private void fresh() throws Exception {
    for (Class<?> k : new Class<?>[] {VmEngine.class, VmStore.class}) {
      Field f = k.getDeclaredField("inst");
      f.setAccessible(true);
      f.set(null, null);
    }
    AndroidImage.pause = false;
    e = VmEngine.get(app);
    net = new FakeImage(5);
    net.into(e.store.image);
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig c) {}
      @Override public void onNeedRelaunch(VmConfig c) { relaunch.add(c.id); }
    });
  }

  private void space(long bytes) {
    ShadowStatFs.reset();
    ShadowStatFs.registerStats(app.getFilesDir(), (int) (bytes / 4096), (int) (bytes / 4096), (int) (bytes / 4096));
  }

  private interface Cond { boolean ok() throws Exception; }

  private void until(Cond c) throws Exception {
    for (int i = 0; i < 1000 && !c.ok(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue("等了 5 秒没等到。提示：" + toasts + " 错误：" + e.dlError, c.ok());
  }

  private void set(String n, Object v) throws Exception {
    Field f = VmEngine.class.getDeclaredField(n);
    f.setAccessible(true);
    f.set(e, v);
  }

  private void call(String n) throws Exception {
    Method m = VmEngine.class.getDeclaredMethod(n);
    m.setAccessible(true);
    m.invoke(e);
  }

  private static final class FakeVm extends Process {
    boolean killed;
    @Override public OutputStream getOutputStream() { return null; }
    @Override public InputStream getInputStream() { return null; }
    @Override public InputStream getErrorStream() { return null; }
    @Override public int waitFor() { return 0; }
    @Override public int exitValue() { return 0; }
    @Override public void destroy() { killed = true; }
  }

  @Test public void downloadsAndSwaps() throws Exception {
    e.install();
    assertTrue(e.downloading);
    until(() -> !e.downloading);
    assertNull(e.dlError);
    assertEquals(1, e.dlOkSeq);
    assertTrue(e.store.image.ready());
    assertEquals(0, e.dlDone);
    assertFalse(e.canPause());
  }

  @Test public void pausedStateSurvivesRestart() throws Exception {
    net.hangAfter = 65_536;
    e.install();
    until(() -> e.store.image.downloaded() == 65_536);
    assertTrue(e.canPause());
    e.pauseDownload();
    until(() -> !e.downloading);
    assertEquals("已暂停", e.dlError);
    assertEquals(65_536, e.dlDone);
    assertEquals(0, e.dlOkSeq);
    fresh();
    assertEquals("已暂停", e.dlError);
    assertEquals(65_536, e.dlDone);
    e.install();
    until(() -> !e.downloading);
    assertTrue("错误：" + e.dlError + "，提示：" + toasts, e.store.image.ready());
    assertEquals(65_536, (long) net.asked.get(0));
  }

  @Test public void cancelLeavesNothingBehind() throws Exception {
    net.hangAfter = 65_536;
    e.install();
    until(() -> e.store.image.downloaded() == 65_536);
    e.cancelDownload();
    e.install();  // 还在取消：不能又开始一个
    until(() -> e.dlDone == 0 && !e.downloading && e.dlError == null);
    assertFalse(e.store.image.fresh.exists());
    assertEquals(1, net.asked.size());
  }

  @Test public void notEnoughSpaceSaysHowMuch() throws Exception {
    space(1L << 30);
    e.install();
    assertFalse(e.downloading);
    assertTrue(e.dlError, e.dlError.contains("1.1 GB") && e.dlError.contains("3.2 GB"));
    // 已经下好的部分不重复算
    assertNull(VmEngine.imageSpace(5L << 29, 600L << 20));
    assertTrue(VmEngine.imageSpace(5L << 29, 0) != null);
  }

  @Test public void runningVmKeepsItsImageUntilItStops() throws Exception {
    e.install();
    until(() -> !e.downloading);
    long before = e.store.image.part("system").lastModified();
    new File(e.store.image.dir, "mark").createNewFile();
    set("vm", new FakeVm());
    e.install();
    until(() -> !e.downloading);
    assertTrue(e.store.image.pending());
    assertTrue(new File(e.store.image.dir, "mark").exists());
    assertEquals(before, e.store.image.part("system").lastModified());
    assertTrue(toasts.toString(), toasts.contains("新的系统镜像下好了，虚拟机关机后换上"));
    set("vm", null);
    call("swapImage");
    assertFalse(e.store.image.pending());
    assertFalse(new File(e.store.image.dir, "mark").exists());
    assertTrue(e.store.image.ready());
  }

  @Test public void canceledImportDeletesOnlyItsOwnSlot() throws Exception {
    SystemImport keep = e.store.newGsiSlot();
    java.nio.file.Files.write(new File(keep.dir, "system.img").toPath(), new byte[] {1});
    SystemImport s = e.store.newGsiSlot();
    byte[] img = new byte[8 << 20];
    img[1080] = 0x53;
    img[1081] = (byte) 0xef;
    try {
      s.importFrom(new ByteArrayInputStream(img), "a.img", img.length, (w, d, a) -> s.cancel = true);
      org.junit.Assert.fail();
    } catch (GuestShell.Cancelled expected) {
    }
    s.delete();
    assertFalse(s.dir.exists());
    assertTrue(new File(keep.dir, "system.img").exists());
  }

  @Test public void importFailureKeepsItsReason() throws Exception {
    File f = new File(app.getCacheDir(), "bad.zip");
    java.nio.file.Files.write(f.toPath(), "hello".getBytes());
    // Robolectric 里可用空间总是 0：走的是「空间不够」这条
    e.importSystem(android.net.Uri.fromFile(f), null);
    until(() -> !e.importingSys && e.sysError != null);
    assertTrue(e.sysError, e.sysError.length() > 4);
  }

  @Test public void switchToWaitsForTheOtherToStop() throws Exception {
    e.install();
    until(() -> !e.downloading);
    VmConfig a = e.store.create("a"), b = e.store.create("b");
    FakeVm p = new FakeVm();
    set("vm", p);
    e.current = a;
    String why = e.switchTo(b);
    if (why != null) {  // 单测的 App 里没有内核文件：开不了的那台不该连累正开着的这台
      assertTrue(why, why.contains("安卓版内核"));
      assertFalse(p.killed || e.shuttingDown);
      assertNull(e.startNext());
      File lib = new File(app.getCacheDir(), "lib");
      lib.mkdirs();
      new File(lib, "libumlandroid.so").createNewFile();
      app.getApplicationInfo().nativeLibraryDir = lib.getPath();
      why = e.switchTo(b);
    }
    assertNull(why);
    assertEquals(b.id, e.startNext());
    assertTrue(e.shuttingDown && p.killed);  // 没开完机，直接停
    assertEquals("已经在运行", e.switchTo(a));
  }
}
