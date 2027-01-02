package com.xycs.vmbench;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎这边：到了桌面才有，界面用的几个入口，开关，摘要里那一段，关机以后。内核是 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AppCompileEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "appslib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    File k = new File(lib, "libumlandroid.so");
    Files.write(k.toPath(), ("#!/bin/sh\nwhile [ ! -f " + lib + "/desk ]; do sleep 0.05; done\necho sys.boot_completed=1\nwhile [ ! -f " + lib + "/go ]; do sleep 0.05; done\nexit 0\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(k.setExecutable(true));
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = store.create("主力机");
    c.net = false;
    c.save();
  }

  private void until(java.util.function.BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 1500 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(ok.getAsBoolean());
  }

  @Test public void onlyAtTheDesktop() throws Exception {
    assertTrue("默认开着", AppCompile.isAuto(e));
    assertEquals(AppCompile.State.OFF, AppCompile.view(e, c).state);
    e.start(c);
    until(() -> e.running());
    assertNull("开机的时候不碰", e.apps);
    new File(lib, "desk").createNewFile();
    until(() -> e.booted() && e.apps != null);
    AppCompile.View v = AppCompile.view(e, c);
    assertEquals(AppCompile.State.WAIT, v.state);
    String when = "到桌面满 " + (e.bootMode() == 1 ? 1 : 3) + " 分钟再开始";  // 安全模式照旧
    assertEquals(when, v.line);
    assertEquals(AppCompile.Why.SOON, v.why);
    assertTrue(v.auto);
    assertTrue(e.digestNow(c), e.digestNow(c).contains("==应用编译==\n开着；" + when + "\n"));
    AppCompile.setAuto(e, false);
    assertFalse(AppCompile.view(e, c).auto || AppCompile.isAuto(e));
    until(() -> AppCompile.view(e, c).state == AppCompile.State.OFF);
    AppCompile a = e.apps;
    new File(lib, "go").createNewFile();
    until(() -> !e.busy && !e.running());
    assertEquals(AppCompile.State.OFF, AppCompile.view(e, c).state);
    until(() -> a.view().line.equals("虚拟机关了"));
  }

  /** 手指一按下就叫醒等着的那条线程，不用等 200 毫秒一次的那一眼；hold 放好、拿掉、换成取消 */
  @Test public void aTouchWakesTheWatcher() throws Exception {
    int n = SlideWatch.downs();
    assertEquals("没人碰：等到时限", n, SlideWatch.awaitDown(n, 30));
    long[] t = {0};
    Thread w = new Thread(() -> {
      try {
        if (SlideWatch.awaitDown(n, 20_000) == n + 1) t[0] = System.nanoTime();
      } catch (InterruptedException x) {
        throw new AssertionError(x);
      }
    });
    w.start();
    Thread.sleep(100);
    long t0 = System.nanoTime();
    VmScreen.pressKey(VmScreen.KEY_BACK);
    w.join(20_000);
    assertTrue(t[0] > 0 && t[0] - t0 < 1_000_000_000L);
    assertEquals("已经按过了：不等", n + 1, SlideWatch.awaitDown(n, 20_000));
    File hold = new File(lib, "hold"), stop = new File(lib, "stop");
    AppCompile.Mark m = new AppCompile.Mark(hold, stop);
    m.set(AppCompile.GO, -1);
    assertFalse(hold.exists());
    m.set(AppCompile.HOLD, 9);
    assertTrue(hold.exists());
    m.set(AppCompile.HOLD, 900);
    assertEquals("只算放下去的那一次", 9, m.lag);
    m.set(AppCompile.GO, -1);
    assertFalse(hold.exists());
    m.set(AppCompile.STOP, -1);
    m.set(AppCompile.GO, -1);
    assertTrue("取消了就不回头", stop.exists() && m.now() == AppCompile.STOP);
  }

  /** 按返回、主页、音量键也算在用虚拟机 */
  @Test public void keysCountAsUse() {
    android.os.SystemClock.setCurrentTimeMillis(android.os.SystemClock.uptimeMillis() + 3_600_000);
    assertTrue(SlideWatch.quiet(android.os.SystemClock.elapsedRealtime()) >= 3_600_000);
    VmScreen.pressKey(VmScreen.KEY_BACK);
    assertTrue(SlideWatch.quiet(android.os.SystemClock.elapsedRealtime()) < 60_000);
    android.os.SystemClock.setCurrentTimeMillis(android.os.SystemClock.uptimeMillis() + 3_600_000);
    VmScreen.key(VmScreen.KEY_BACK, true);
    assertTrue(SlideWatch.quiet(android.os.SystemClock.elapsedRealtime()) < 60_000);
  }

  /** 自己试的那几次开机不做 */
  @Test public void notWhileItTriesByItself() throws Exception {
    java.lang.reflect.Field f = VmEngine.class.getDeclaredField("labBoot");
    f.setAccessible(true);
    e.start(c);
    until(() -> e.running());
    f.set(e, true);
    new File(lib, "desk").createNewFile();
    until(() -> e.booted());
    Thread.sleep(300);
    assertNull(e.apps);
    f.set(e, false);
    new File(lib, "go").createNewFile();
    until(() -> !e.busy && !e.running());
  }
}
