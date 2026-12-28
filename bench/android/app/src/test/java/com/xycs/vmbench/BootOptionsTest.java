package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎里的开机选项：安全模式一次性开关、详细日志、KernelSU 检测、adb 转发的参数和存盘 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class BootOptionsTest {
  private VmEngine e;
  private VmConfig c;

  @Before public void setUp() throws Exception {
    for (Class<?> k : new Class<?>[] {VmEngine.class, VmStore.class}) {
      Field f = k.getDeclaredField("inst");
      f.setAccessible(true);
      f.set(null, null);
    }
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = e.store.create("a");
  }

  private Object call(String name, Class<?>[] t, Object... a) throws Exception {
    Method m = VmEngine.class.getDeclaredMethod(name, t);
    m.setAccessible(true);
    try {
      return m.invoke(e, a);
    } catch (InvocationTargetException x) {
      throw (Exception) x.getCause();
    }
  }

  private void line(String l) throws Exception {
    call("checkStage", new Class<?>[] {VmConfig.class, String.class, double.class}, c, l, 1.0);
    call("checkProbe", new Class<?>[] {String.class}, l);
  }

  @Test public void safeModeSwitchIsUsedUpEvenWhenItCannotWork() throws Exception {
    e.store.prefs().edit().putBoolean(KsuSafeBoot.PREF, true).commit();
    // 没有修补过的 init_boot
    assertEquals(false, call("takeKsuSafe", new Class<?>[] {File.class, boolean.class}, c.dir, true));
    assertFalse(e.store.prefs().getBoolean(KsuSafeBoot.PREF, true));
    assertTrue(e.lines().toString(), e.lines().get(0).contains("没有 KernelSU"));
    assertEquals(false, call("takeKsuSafe", new Class<?>[] {File.class, boolean.class}, c.dir, true));
    assertEquals(1, e.lines().size());
  }

  @Test public void safeModeIsTakenOnceForAPatchedVm() throws Exception {
    // App 自带的 KernelSU 文件是 android/build-app.sh 生成的，没有就测不了这条
    org.junit.Assume.assumeTrue(BootLoader.canPatch(RuntimeEnvironment.getApplication(), VmConfig.ROOT_OFFICIAL));
    BootLoader.patchKsu(RuntimeEnvironment.getApplication(), c.dir, VmConfig.ROOT_OFFICIAL);
    Class<?>[] t = {File.class, boolean.class};
    e.store.prefs().edit().putBoolean(KsuSafeBoot.PREF, true).commit();
    assertEquals(true, call("takeKsuSafe", t, c.dir, true));
    assertEquals(false, call("takeKsuSafe", t, c.dir, true));
    e.store.prefs().edit().putBoolean(KsuSafeBoot.PREF, true).commit();
    assertEquals(false, call("takeKsuSafe", t, c.dir, false));  // 没有画面通道，按键送不进去
    assertFalse(e.store.prefs().getBoolean(KsuSafeBoot.PREF, true));
  }

  @Test public void moduleGreetingBeatsTheProbe() throws Exception {
    line("KSU_LOADED=0");
    assertEquals(false, e.ksuLoaded);
    line("KernelSU: welcome to KernelSU version 32179, package name me.weishu.kernelsu");
    assertEquals(true, e.ksuLoaded);
    line("KSU_LOADED=0");
    assertEquals(true, e.ksuLoaded);
  }

  /** 探测语句在本机 sh 里真跑：两个路径换成假的，pm 当作没装管理器 */
  private String probe(boolean sysfs, String modules) throws Exception {
    File d = Files.createTempDirectory("probe").toFile();
    if (sysfs) new File(d, "sys").mkdir();
    Files.write(new File(d, "modules").toPath(), modules.getBytes(StandardCharsets.UTF_8));
    String s = VmEngine.probeCmd().replace("/sys/module/kernelsu", d + "/sys").replace("/proc/modules", d + "/modules");
    assertTrue(s.contains(d + "/modules"));
    Process p = new ProcessBuilder("sh", "-c", "pm() { return 1; }; " + s).redirectErrorStream(true).start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    VmStore.deleteTree(d);
    return out;
  }

  @Test public void probeSeesAModuleThatHidItsSysfsEntry() throws Exception {
    assertEquals("KSU_LOADED=1", probe(false, "foo 1 0 - Live 0x0\nkernelsu 495616 0 - Live 0x0 (OE)\n"));
    assertEquals("KSU_LOADED=1", probe(true, ""));
    assertEquals("KSU_LOADED=0", probe(false, "not_kernelsu 1 0 - Live 0x0\nkernelsu_x 1 0\n"));
  }

  /** 找管理器另外问，推后了问：找到第一个就停，都没有就什么也不说 */
  @Test public void theManagerIsAskedSeparately() throws Exception {
    assertFalse(VmEngine.probeCmd().contains("pm path"));
    String last = VmEngine.KSU_FAMILIES[1][2].split(" ")[0];
    for (String have : new String[] {last, "none"}) {
      Process p = new ProcessBuilder("sh", "-c", "pm() { [ \"$2\" = " + have + " ]; }; " + VmEngine.managerCmd()).redirectErrorStream(true).start();
      assertEquals(have.equals("none") ? "" : "KSU_MGR=" + last, new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    e.ksuManagerLate = true;
    line("KSU_LOADED=1");
    assertTrue("还没问到", e.ksuManagerLate && e.ksuManager == null);
    line("KSU_MGR=" + last);
    assertTrue(!e.ksuManagerLate && last.equals(e.ksuManager));
  }

  @Test public void verboseLogArgs() throws Exception {
    List<String> cmd = new ArrayList<>(Arrays.asList("k"));
    RunMode.injectKnobs(false, RunMode.VERBOSE_LOG_ARGS, cmd, new ArrayList<>());
    assertEquals(1, cmd.size());
    RunMode.injectKnobs(true, RunMode.VERBOSE_LOG_ARGS, cmd, Arrays.asList("loglevel=4"));
    assertEquals(Arrays.asList("k", "log_buf_len=1M", "vm.prop.sys.init_log_level=7"), cmd);
    // init 开了调试级会多打「Command … took」这种行：不能被当成走到了下一步
    for (String l : new String[] {"init: Command 'start zygote' action=zygote-start (/system/etc/init/hw/init.rc:1007) took 12ms and succeeded",
        "init: Command 'mount_all /vendor/etc/fstab.ranchu --late' action=late-fs (/vendor/etc/init/hw/init.ranchu.rc:8) took 80ms and succeeded",
        "init: Command 'setprop sys.usb.config adb' action=boot && property:persist.sys.usb.config=* (/system/etc/init/hw/init.usb.rc:108) took 0ms and succeeded"}) line(l);
    assertEquals(0, e.stage);
    line("Linux version 7.2.0-rc4 (x) #1 SMP");
    assertEquals("7.2.0-rc4", e.kernelVersion);  // 按行首认的：行首不能多出时间戳
    for (String a : RunMode.VERBOSE_LOG_ARGS) assertFalse(a.startsWith("printk.time"));
  }

  @Test public void netLevelFromExtraArgs() {
    for (String x : new String[] {"", "loglevel=4", "vm.net=", "vm.net=3", "vm.net=20", "xvm.net=0", "vm.network=0"}) assertEquals(x, 1, VmEngine.netLevel(x));
    assertEquals(0, VmEngine.netLevel("loglevel=4 vm.net=0"));
    assertEquals(2, VmEngine.netLevel("vm.net=0  vm.net=2 a=b"));  // 写了几个，算最后一个
    assertEquals(Arrays.asList("/x/libvmnet.so", "/y/vmnet.sock", "-mac", "a6:1f:00:00:00:3c", "-gso", "0", "-vnet", "0", "-bulk", "0", "-L", "127.0.0.1:15555=192.168.127.2:5555"),
        VmEngine.netCommand(new File("/x/libvmnet.so"), new File("/y/vmnet.sock"), true, "a6:1f:00:00:00:3c", 0));
  }

  @Test public void adbForwardIsOffUnlessAskedAndOnlyLocal() throws Exception {
    assertEquals(Arrays.asList("/x/libvmnet.so", "/y/vmnet.sock"), VmEngine.netCommand(new File("/x/libvmnet.so"), new File("/y/vmnet.sock"), false, null, 1));
    assertEquals(Arrays.asList("/x/libvmnet.so", "/y/vmnet.sock", "-L", "127.0.0.1:15555=192.168.127.2:5555"),
        VmEngine.netCommand(new File("/x/libvmnet.so"), new File("/y/vmnet.sock"), true, null, 2));
    assertEquals(Arrays.asList("/x/libvmnet.so", "/y/vmnet.sock", "-mac", "a6:1f:00:00:00:3c", "-L", "127.0.0.1:15555=192.168.127.2:5555"),
        VmEngine.netCommand(new File("/x/libvmnet.so"), new File("/y/vmnet.sock"), true, "a6:1f:00:00:00:3c", 1));
    assertFalse(VmConfig.load(c.dir).adbForward);
    c.adbForward = true;
    c.save();
    assertTrue(VmConfig.load(c.dir).adbForward);
    assertTrue(e.store.cloneVm(c, "b", null).adbForward);
    assertNull(e.ksuLoaded);
  }
}
