package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 刷新率接进引擎以后：给渲染器的模式表、命令行、补丁没打上时的退路、设置存盘。内核是一个 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RefreshEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "fpslib");
    lib.mkdirs();
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    VmGfx.setForTest(0, null);
    c = store.create("主力机");
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
    RefreshShadow.modes(60, 90, 120.00001f);
  }

  @After public void tearDown() {
    VmGfx.setForTest(null, null);
  }

  private void kernel(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\n" + body + "\nexit 0\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  /** 「合成多留一个周期」：平常开原版系统真的带上，按这次会用到的最高刷新率；安全模式、60 Hz、自己写了的不加 */
  @Test public void theCompositorGetsMoreTime() throws Exception {
    kernel("echo 'vinit: fps patch ok'; echo 'vinit: sf timing ok period=8333333 sf=12500000 app=15666666 tight=0'; echo sys.boot_completed=1");
    assertFalse("默认关", boot().contains("vm.sf."));
    assertTrue(e.bootSlide, e.bootSlide.contains("、合成多留一个周期 关"));
    store.prefs().edit().putBoolean(SfTiming.PREF, true).putInt("runMode", 1).commit();
    String b = boot();
    assertTrue(b, has(b, "vm.sf.depth=8333333") && has(b, "vm.fps.modes=1"));
    assertTrue(e.bootSlide, e.bootSlide.contains("、合成多留一个周期 开"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==合成服务的时长==\nsf timing ok period=8333333"));
    e.setRefresh(c, 90);
    b = boot();
    assertTrue(b, has(b, "vm.sf.depth=11111111"));
    e.setRefresh(c, 60);
    assertFalse(boot().contains("vm.sf."));
    e.setRefresh(c, 0);
    store.prefs().edit().putString("extraArgs", "vm.sf.depth=0 vm.sf.tight=1").commit();
    b = boot();
    assertTrue(b, has(b, "vm.sf.depth=0") && has(b, "vm.sf.tight=1") && !b.contains("vm.sf.depth=8"));
    assertTrue(e.bootSlide, e.bootSlide.contains("、合成多留一个周期 关"));
    store.prefs().edit().remove("extraArgs").putInt("runMode", 0).commit();
    assertFalse("安全模式不带", boot().contains("vm.sf."));
    store.prefs().edit().putInt("runMode", 1).putBoolean("gpuSelftest", true).commit();
    assertFalse("自检不带", boot().contains("vm.sf."));
    store.prefs().edit().remove("gpuSelftest").commit();
    assertTrue(has(boot(), "vm.sf.depth=8333333"));
    // 没开成、自动再开的都不带，头一次「原样再开」也不带：万一就是它惹的
    kernel("echo 'init second stage started'; echo 'Kernel panic - not syncing: z'; exit 134");
    String[] l = boot().split("\n");
    assertTrue(l.length + "", l.length > 2 && has(l[0], "vm.sf.depth=8333333"));
    for (int i = 1; i < l.length; i++) assertFalse(l[i], l[i].contains("vm.sf."));
  }

  /** 开一次机，返回命令行 */
  private String boot() throws Exception {
    new File(lib, "boots").delete();
    e.start(c);
    settle();
    return new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8);
  }

  /** 等它停下来，收尾的也做完 */
  private void settle() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
  }

  private static boolean has(String cmd, String a) {
    return Arrays.asList(cmd.trim().split("\\s+")).contains(a);
  }

  @Test public void aPatchableSystem() throws Exception {
    kernel("echo 'vinit: fps patch ok'; echo sys.boot_completed=1");
    String b = boot();
    assertTrue(b, has(b, "vm.fps.modes=1") && !b.contains("qemu.vsync"));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@60/90/120"));
    int[] size = c.resolution();
    assertTrue(VmGfx.testModes, VmGfx.testModes.startsWith(size[0] + "x" + size[1]));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==屏幕刷新率==\n设置 自动，想要 120") && d.contains("模式表 60/90/120，hwc3 补丁已打上"));
    assertNull(store.prefs().getString("fpsNoPatch", null));
  }

  @Test public void aSystemThatCannotBePatched() throws Exception {
    kernel("echo 'vinit: fps patch skipped (unknown hwc3 1234 bytes)'; echo sys.boot_completed=1");
    assertTrue(has(boot(), "vm.fps.modes=1"));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@60!"));
    assertTrue(e.digestNow(c).contains("hwc3 没打补丁（重启才能换）"));
    assertTrue(RefreshRate.text(e.refreshView(c)), e.refreshView(c).how == RefreshRate.REBOOT);
    // 下一次：不再试，开机就用选的
    e.setRefresh(c, 90);
    String b = boot();
    assertTrue(b, has(b, "androidboot.qemu.vsync=90") && !b.contains("vm.fps.modes"));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@90"));
    e.setRefresh(c, 0);
    assertTrue(has(boot(), "androidboot.qemu.vsync=120"));
    e.setRefresh(c, 60);
    assertFalse(boot().contains("qemu.vsync"));
    // vendor 镜像换了：再试一次补丁
    e.setRefresh(c, 0);
    Files.write(new File(StoreFixture.files(), "android14/vendor.img").toPath(), new byte[10]);
    assertTrue(has(boot(), "vm.fps.modes=1"));
  }

  /** 144 的手机：自动到 120，开机时定的也一样；自己选 144 就是 144。以前自动记过 144 的，也按 120 */
  @Test public void automaticStopsAt120() throws Exception {
    e.setRunMode(1);
    RefreshShadow.modes(60, 90, 120, 144);
    kernel("echo 'vinit: fps patch skipped (unknown hwc3 1234 bytes)'; echo sys.boot_completed=1");
    boot();
    assertTrue(has(boot(), "androidboot.qemu.vsync=120"));
    store.prefs().edit().putInt("fpsNext." + c.id, 144).commit();
    assertTrue(has(boot(), "androidboot.qemu.vsync=120"));
    store.prefs().edit().putInt("fpsNext." + c.id, 90).commit();
    assertTrue("手机上次只给 90", has(boot(), "androidboot.qemu.vsync=90"));
    e.setRefresh(c, 144);
    assertTrue(has(boot(), "androidboot.qemu.vsync=144"));
  }

  /** 安全模式和 v169 一样，不封顶：命令行一字不差 */
  @Test public void safeModeIsNotCapped() throws Exception {
    RefreshShadow.modes(60, 90, 120, 144);
    kernel("echo 'vinit: fps patch skipped (unknown hwc3 1234 bytes)'; echo sys.boot_completed=1");
    boot();
    assertTrue(has(boot(), "androidboot.qemu.vsync=144"));
    assertEquals(144, e.refreshView(c).want);
    e.setRunMode(1);
    assertEquals(120, e.refreshView(c).want);
    assertTrue(has(boot(), "androidboot.qemu.vsync=120"));
  }

  /** 渲染器的开关在原版的路上真的设上了；厂商系统的在 RomTrialEngineTest */
  @Test public void theRendererIsToldNotToWaitForTheGpu() throws Exception {
    kernel("echo sys.boot_completed=1");
    boot();
    assertTrue(VmGfx.testEnv, VmGfx.testEnv.contains("VMGFX_POST_ASYNC=1"));
    store.prefs().edit().putBoolean(VmGfx.POST_ASYNC_PREF, false).commit();
    StoreFixture.reopen();  // 重开 App 后生效
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = e.store.find(c.id);
    boot();
    assertTrue(VmGfx.testEnv, VmGfx.testEnv.contains("VMGFX_POST_ASYNC=0"));
  }

  @Test public void theUsersOwnArgumentWins() throws Exception {
    store.prefs().edit().putString("extraArgs", "androidboot.qemu.vsync=90").commit();
    kernel("echo sys.boot_completed=1");
    String b = boot();
    assertTrue(b, has(b, "androidboot.qemu.vsync=90") && !b.contains("vm.fps.modes"));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@90"));
    assertEquals(RefreshRate.FIXED, e.refreshView(c).how);
    assertEquals(90, e.guestVsyncHz());
  }

  @Test public void stockAndroidIsNotAMakersSystem() throws Exception {
    kernel("echo sys.boot_completed=1");
    boot();
    assertFalse(e.refresh.view(true).maker || e.refresh.view(true).pin);
  }

  @Test public void a60HzPhoneChangesNothing() throws Exception {
    RefreshShadow.modes(60, 60, 60);
    kernel("echo sys.boot_completed=1");
    String b = boot();
    assertFalse(b, b.contains("vm.fps.modes") || b.contains("qemu.vsync"));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@60"));
  }

  @Test public void theSettingIsSavedAndCloned() throws Exception {
    e.setRefresh(c, 90);
    assertEquals(90, VmConfig.load(c.dir).refresh);
    File f = new File(c.dir, "config.json");
    String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    Files.write(f.toPath(), s.replace("\"refresh\": 90", "\"refresh\": 7").getBytes(StandardCharsets.UTF_8));
    assertEquals("乱写的当自动", 0, VmConfig.load(c.dir).refresh);
    assertEquals(90, e.refreshView(c).want);
  }

  /** hwc3 的补丁打上了，渲染器那一半才开；没带、认不出就关着 */
  @Test public void thePhoneComposes() throws Exception {
    VmGfx.testTune.put("one_go", 1);
    kernel("echo 'vinit: compose patch skipped (unknown hwc3, 1234 bytes)'; echo sys.boot_completed=1");
    String b = boot();
    assertFalse("安全模式不带", b.contains(VmGfx.COMPOSE_ARG) || b.contains(VmGfx.VIDEO_ARG));
    assertEquals(0, VmGfx.tune("one_go", -1));
    store.prefs().edit().putInt("runMode", 1).commit();
    b = boot();
    assertTrue(b, has(b, VmGfx.COMPOSE_ARG + "1") && has(b, VmGfx.VIDEO_ARG + "1"));
    assertEquals("认不出这个系统的合成服务", 0, VmGfx.tune("one_go", -1));
    kernel("echo 'vinit: compose patch ok'; echo sys.boot_completed=1");
    boot();
    assertEquals(1, VmGfx.tune("one_go", -1));
    kernel("echo sys.boot_completed=1");
    store.prefs().edit().putString("extraArgs", VmGfx.COMPOSE_ARG + "0").commit();
    b = boot();
    assertTrue(b, has(b, VmGfx.COMPOSE_ARG + "0") && !b.contains(VmGfx.COMPOSE_ARG + "1"));
    assertEquals(0, VmGfx.tune("one_go", -1));
  }

  /** 视频由手机画可以单独关 */
  @Test public void theVideoLayerAlone() throws Exception {
    kernel("echo sys.boot_completed=1");
    store.prefs().edit().putInt("runMode", 1).putString("extraArgs", VmGfx.VIDEO_ARG + "0").commit();
    String b = boot();
    assertTrue(b, has(b, VmGfx.COMPOSE_ARG + "1") && has(b, VmGfx.VIDEO_ARG + "0") && !b.contains(VmGfx.VIDEO_ARG + "1"));
  }

  @Test public void thePhonesVsync() throws Exception {
    kernel("echo 'goldfish_pipe: input takes ages'; echo 'vinit: vsync patch ok'; echo sys.boot_completed=1; sleep 2");
    assertFalse("安全模式不带", boot().contains("vm.vsync"));
    store.prefs().edit().putInt("runMode", 1).putBoolean(PhoneVsync.PREF, false).commit();
    assertFalse("关掉", boot().contains("vm.vsync"));
    store.prefs().edit().remove(PhoneVsync.PREF).commit();
    new File(lib, "boots").delete();
    e.start(c);
    boolean on = false, ages = false;
    for (int i = 0; i < 2000 && !(on && ages); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      on |= e.phoneVsync.on();
      ages |= VmScreen.kernelTakesAges;
    }
    assertTrue("开始报", on);
    assertTrue("内核认得触摸的时刻", ages);
    settle();
    for (int i = 0; i < 1000 && e.phoneVsync.on(); i++) Thread.sleep(10);  // 收尾在后台线程里，机器忙的时候会晚一点
    assertFalse("关机就停", e.phoneVsync.on());
    assertFalse("下一台的内核可能不认", VmScreen.kernelTakesAges);
    String b = new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8);
    assertTrue(b, has(b, "vm.vsync=1"));
    // 自己写了的不动
    store.prefs().edit().putString("extraArgs", "vm.vsync=0").commit();
    b = boot();
    assertTrue(b, has(b, "vm.vsync=0") && !b.contains("vm.vsync=1"));
  }
}
