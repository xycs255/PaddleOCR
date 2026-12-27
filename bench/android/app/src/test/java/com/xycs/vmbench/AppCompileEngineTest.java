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
    assertFalse("没开机", AppCompile.start(e, c));
    e.start(c);
    until(() -> e.running());
    assertNull("开机的时候不碰", e.apps);
    assertFalse(AppCompile.start(e, c));
    new File(lib, "desk").createNewFile();
    until(() -> e.booted() && e.apps != null);
    AppCompile.View v = AppCompile.view(e, c);
    assertEquals(AppCompile.State.WAIT, v.state);
    assertEquals("到桌面满 3 分钟再开始", v.line);
    assertTrue(v.auto && v.canStart && !v.manual && !v.canPause);
    assertTrue(e.digestNow(c), e.digestNow(c).contains("==应用编译==\n自动开着；到桌面满 3 分钟再开始\n"));
    AppCompile.setAuto(e, false);
    assertFalse(AppCompile.view(e, c).auto || AppCompile.isAuto(e));
    until(() -> AppCompile.view(e, c).state == AppCompile.State.OFF);
    assertTrue(AppCompile.start(e, c));
    v = AppCompile.view(e, c);
    assertTrue(v.manual && v.canPause && v.canCancel);
    AppCompile.pause(e, c);
    assertTrue(AppCompile.view(e, c).canResume);
    AppCompile.resume(e, c);
    AppCompile.cancel(e, c);
    assertEquals(AppCompile.State.STOPPED, AppCompile.view(e, c).state);
    AppCompile a = e.apps;
    new File(lib, "go").createNewFile();
    until(() -> !e.busy && !e.running());
    assertEquals(AppCompile.State.OFF, AppCompile.view(e, c).state);
    assertFalse(AppCompile.start(e, c));
    until(() -> a.view().line.equals("虚拟机关了"));
    assertFalse(e.digestNow(c).contains("==应用编译==\n自动关着；你取消了"));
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
