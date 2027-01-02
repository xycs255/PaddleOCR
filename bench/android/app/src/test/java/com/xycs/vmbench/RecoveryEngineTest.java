package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎里的自动恢复：没到桌面时换什么、开几次、记住什么，以及什么都不许动。内核是一个 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RecoveryEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String DESK = "echo sys.boot_completed=1; ", INIT = "echo 'init second stage started'; ";
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "reclib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    c = store.create("主力机");
    open();
    put(Parts.PREF, false);  // 默认开着，没开成会多开一次；它有自己的测试（PartsEngineTest）
  }

  @After public void tearDown() {
    HostFacts.setReaderForTest(null);
  }

  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
  }

  /** 每次开机在 boots 里记一行命令行，$n 是第几次；initrd 留一份 */
  private void kernelIs(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nn=$(wc -l <" + lib + "/boots)\n"
        + "for a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd$n;; esac; done\n"
        + "rof() { echo \"init: Service $1 has 'reboot_on_failure' option and failed, shutting down system.\"; echo \"init: Got shutdown_command 'reboot,$1-fail' Calling HandlePowerctlMessage()\"; }\n"
        + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  private boolean hasKsu(int n) throws Exception {
    return BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd" + n).toPath()), "00000000kernelsu.ko\0".getBytes(StandardCharsets.UTF_8)) >= 0;
  }

  private void idle() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private void boot() throws Exception {
    e.start(c);
    idle();
  }

  private void until(String what, java.util.function.BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 1000 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what, ok.getAsBoolean());
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
  }

  private File memory() {
    return new File(c.dir, BootDoctor.Memory.FILE);
  }

  private void put(Object... kv) {
    android.content.SharedPreferences.Editor ed = store.prefs().edit();
    for (int i = 0; i < kv.length; i += 2) {
      if (kv[i + 1] instanceof Boolean) ed.putBoolean((String) kv[i], (Boolean) kv[i + 1]);
      else ed.putString((String) kv[i], (String) kv[i + 1]);
    }
    ed.commit();
  }

  /** 用户的东西：/data、init_boot、所有设置。一台开过机、装了 KernelSU、什么开关都开着的 */
  private final class Mine {
    final byte[] data = StoreFixture.all(c.userdata()), boot = StoreFixture.all(BootLoader.initBoot(c.dir));
    final Map<String, Object> prefs = prefs();
    final String conf = conf();

    Mine() throws Exception {}

    /** 这次开机给了多少内存是记账，不是用户的设置 */
    private Map<String, Object> prefs() {
      Map<String, Object> m = new TreeMap<>(store.prefs().getAll());
      m.remove("memGiven." + c.id);
      return m;
    }

    private String conf() throws Exception {
      JSONObject j = new JSONObject(new String(StoreFixture.all(new File(c.dir, "config.json")), StandardCharsets.UTF_8));
      j.remove("lastRun");
      j.remove("bootSec");
      return j.toString();
    }

    void untouched() throws Exception {
      assertArrayEquals(data, StoreFixture.all(c.userdata()));
      assertArrayEquals(boot, StoreFixture.all(BootLoader.initBoot(c.dir)));
      assertEquals(prefs, prefs());
      assertEquals(conf, conf());
    }
  }

  private Mine everythingOn() throws Exception {
    StoreFixture.img(c.userdata(), 7, false);
    BootLoader.patchKsu(RuntimeEnvironment.getApplication(), c.dir, "official");
    c.root = "official";
    c.save();
    e.setRunMode(1);
    put("extraArgs", "loglevel=7", "accelSvc", true, "tlbBatch", true, "forkPin", true);
    return new Mine();
  }

  // ---- 系统自检 ----

  /** 安卓 17 那次：同一个自检没过。不怪同址模式、不去试安全模式，更不说去还原 init_boot */
  @Test public void aSelfTestStopsAtOnce() throws Exception {
    e.setRunMode(1);
    kernelIs("echo 'vinit: 第一阶段开始'; rof netd1shot; exit 99");
    boot();
    assertEquals(1, boots().length);
    assertEquals(VmEngine.ERR, e.level);
    assertEquals("开机失败：系统自检没通过：netd1shot。换开机方式没有用，没有再试。请复制诊断摘要发给开发者", e.status);
    assertFalse(log(), log().contains("还原"));
    assertNull(e.guardNote());
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==自动恢复==\n") && d.contains("  1. 原来的方式：系统自检没通过：netd1shot，停在「挂载分区」\n"));
    assertTrue(d, d.indexOf("==自动恢复==") < d.indexOf("==启动信息=="));
    // 再点一次还是原来的方式，不会记成要用安全模式
    boot();
    assertTrue(boots()[1].contains("cohost=all"));
    assertNull(e.recoveryWay(c));
  }

  // ---- 通用加速：原版系统用同址模式开时带的 ----

  private static final String[] HEAP4 = {"androidboot.dalvik.vm.heapsize=512m", "vm.prop.dalvik.vm.heapsize=512m", "vm.prop.dalvik.vm.heapstartsize=8m", "vm.prop.dalvik.vm.heapgrowthlimit=192m",
      "vm.prop.dalvik.vm.heaptargetutilization=0.6", "vm.prop.dalvik.vm.heapminfree=8m", "vm.prop.dalvik.vm.heapmaxfree=16m"};

  private static java.util.List<String> words(String b) {
    return java.util.Arrays.asList(b.trim().split(" "));
  }

  /** 七个内核参数、内存水位、后台一半的核都带着 */
  private static boolean tuned(String b) {
    return words(b).containsAll(RunMode.TUNE_ARGS) && words(b).containsAll(java.util.Arrays.asList(RunMode.TUNE_PARK, CommonTune.WATERMARK, CommonTune.BG));
  }

  /** 诊断摘要里最近一次开机的「这次带没带」 */
  private String carried() {
    String d = e.digestNow(c);
    int at = d.indexOf(Carried.TAG);
    assertTrue(d, at >= 0);
    return d.substring(at + Carried.TAG.length(), d.indexOf('\n', at));
  }

  /** 一个都没有 */
  private static boolean plain(String b) {
    for (String w : words(b)) {
      if (w.contains("dalvik") || w.startsWith("vm.bg") || w.startsWith("sysctl.") || w.startsWith("cohost_park_us") || RunMode.TUNE_ARGS.stream().anyMatch(a -> RunMode.argKey(a).equals(RunMode.argKey(w)))) return false;
    }
    return true;
  }

  private void memory(int mb) throws Exception {
    c.memMb = mb;
    c.save();
  }

  @Test public void stockSystemsGetTheCommonTuneInSameAddressMode() throws Exception {
    e.setRunMode(1);
    memory(4096);
    kernelIs(DESK + "exit 0");
    boot();
    String[] b = boots();
    assertTrue(b[0], tuned(b[0]) && words(b[0]).containsAll(java.util.Arrays.asList(HEAP4)) && words(b[0]).containsAll(RunMode.EROFS_ARGS));
    assertTrue(log(), log().contains("通用加速：带着。Java 堆用 AOSP 给 4 GB 手机的那组（虚拟机内存 4096 MB）"));
    String say = carried();
    assertTrue(say, say.startsWith("带了 通用加速") && say.contains("自动内存（自己选了 4096 MB）") && say.contains("传感器、相机（这台没打开）") && say.contains("震动（图形渲染器没起来）"));
    assertTrue("还在试的一样都不带", !b[0].contains("cohost_pin") && !b[0].contains("zram") && !b[0].contains("um_mem_flow"));
    memory(6144);
    boot();
    assertTrue(boots()[1], words(boots()[1]).containsAll(java.util.Arrays.asList("vm.prop.dalvik.vm.heapstartsize=16m", "vm.prop.dalvik.vm.heapgrowthlimit=256m", "vm.prop.dalvik.vm.heapmaxfree=32m")));
    memory(2048);
    boot();
    assertTrue("内存小的用系统自带的堆", tuned(boots()[2]) && !boots()[2].contains("dalvik"));
    // 自己写了的听自己的：堆是整组，别的一个管一个
    memory(4096);
    put("extraArgs", "vm.prop.dalvik.vm.heapmaxfree=4m vm.bg=0 cohost_park_us=80");
    boot();
    java.util.List<String> w = words(boots()[3]);
    assertTrue(boots()[3], w.containsAll(RunMode.TUNE_ARGS) && w.containsAll(java.util.Arrays.asList("vm.bg=0", "cohost_park_us=80", CommonTune.WATERMARK)));
    assertFalse(boots()[3], w.contains("vm.bg=1") || w.contains("cohost_park_us=0") || boots()[3].contains("heapminfree") || boots()[3].contains("androidboot.dalvik"));
    // 用户自己开的「少睡多等」不换
    put("extraArgs", "", "accelWait", true);
    boot();
    assertTrue(boots()[4], words(boots()[4]).contains("cohost_park_us=150") && !words(boots()[4]).contains("cohost_park_us=0") && words(boots()[4]).containsAll(RunMode.TUNE_ARGS));
    put("accelWait", false);
    e.tune.set(false);
    boot();
    assertTrue(boots()[5], plain(boots()[5]) && boots()[5].contains("cohost=all"));
    assertTrue(carried(), carried().contains("通用加速（开关关着）"));
  }

  /** 安全模式：命令行和 v169 一字不差。下面这一串是在 v169 的代码上跑出来的 */
  @Test public void safeModeIsWordForWordWhatItWas() throws Exception {
    memory(4096);
    put(GuestDefaults.PREF_LOCALE, false, Parts.PREF, true);
    kernelIs(DESK + "exit 0");
    e.setRunMode(0);
    boot();
    String s = boots()[0].replace(StoreFixture.files().getPath(), "F").replace(RuntimeEnvironment.getApplication().getApplicationInfo().dataDir, "D").replace(lib.getPath(), "L").replaceAll("lcd_density=\\d+", "lcd_density=N")
        .replace(RuntimeEnvironment.getApplication().getCacheDir().getPath(), "C").replace(c.id, "ID").replaceAll("(serialno|mac)=[^ ,]+", "$1=X").replaceAll("vm\\.vib=\\S+", "vm.vib=X");
    assertEquals(SAFE, s);
    put("commonTune", false);
    boot();
    assertEquals("开关开不开都一样", boots()[0], boots()[1]);
    assertTrue(carried(), carried().contains("没带 通用加速、同址加速、按手机的余量给虚拟机内存、新加速、跟着手机的屏幕刷新、应用优先用核、图层直接在手机上合成、不申请远程证书、底层分区（只在同址模式里带）"));
  }

  private static final String SAFE = "mem=4096M ncpus=4 initrd=F/boot-ramdisk.img reboot_exit ubd0rd=F/android14/system.img ubd1rd=F/android14/vendor.img ubd2rd=F/android14/product.img ubd3rd=F/android14/system_ext.img "
      + "ubd4rd=F/android14/system_dlkm.img ubd5d=F/vms/ID/userdata.img ubd6d=F/vms/ID/init_boot.img vm.disks=system,vendor,product,system_ext,system_dlkm,userdata,init_boot androidboot.hardware=ranchu "
      + "androidboot.selinux=permissive androidboot.logcat=*:S printk.devkmsg=on con=null con0=fd:0,fd:1 hostfs=F/vmshare seccomp=on vm.prop.ro.sf.lcd_density=N vm.prop.qemu.hw.mainkeys=0 cohost_watchdog=30";

  /** 原版开不成：原样、不带同址加速（通用加速、新加速、压缩内存一起去掉）、安全模式；能开的那种以后都这样开 */
  @Test public void theCommonTuneIsDroppedWithTheAccelerations() throws Exception {
    e.setRunMode(1);
    memory(4096);
    e.boost.set(MakerBoost.MAX);
    kernelIs(INIT + "case \"$*\" in *cohost_shoot_skip*) exit 3;; esac; " + DESK + "exit 0");
    boot();
    String[] b = boots();
    assertEquals(3, b.length);
    assertTrue("厂商系统上选的档，原版没打开就不带", tuned(b[0]) && !b[0].contains("cohost_pin") && !b[0].contains("vm.zram") && tuned(b[1]));
    assertTrue(b[2], plain(b[2]) && b[2].contains("cohost=all"));
    assertEquals("不带同址加速", e.recoveryWay(c));
    assertTrue(carried(), carried().contains("通用加速、同址加速、按手机的余量给虚拟机内存、新加速、跟着手机的屏幕刷新、应用优先用核、图层直接在手机上合成、震动、不申请远程证书（自动恢复让这台这样开，点「按原来的方式再试」才会再带）"));
    assertTrue("开关不动，别的虚拟机照带", e.tune.on() && e.boost.level() == MakerBoost.MAX);
    boot();
    assertTrue("记住了", boots().length == 4 && plain(boots()[3]));
    e.recoveryForget(c);
    e.boost.setStock(true);
    boot();
    b = boots();
    assertTrue(b[4], tuned(b[4]) && b[4].contains("cohost_pin=1") && b[4].contains("vm.zram=2048") && b[4].contains("um_mem_flow="));
    assertTrue(b[b.length - 1], plain(b[b.length - 1]) && !b[b.length - 1].contains("cohost_pin") && !b[b.length - 1].contains("zram") && !b[b.length - 1].contains("um_mem_flow"));
    kernelIs(INIT + "case \"$*\" in *cohost=all*) exit 3;; esac; " + DESK + "exit 0");
    e.recoveryForget(c);
    e.boost.setStock(false);
    boot();
    b = boots();
    assertEquals("上次能开的那套不带加速：直接退回那套，不用原样再试一次", 3, b.length);
    assertTrue(b[1], plain(b[1]) && b[1].contains("cohost=all"));
    assertTrue("最后退到安全模式", !b[2].contains("cohost=") && plain(b[2]));
    assertTrue("没开到桌面归自动恢复，不自己关", e.tune.on());
  }

  /** 到了桌面内核却出错停：连着两次就关掉通用加速；用户开着同址加速时先怪那些 */
  @Test public void crashesAfterTheDesktopTurnTheTuneOffLast() throws Exception {
    e.setRunMode(1);
    String crash = "[ $n -gt 9 ] && exit 0; " + DESK + "sleep 1; echo 'Kernel panic - not syncing: z'; exit 134";
    put("accelSvc", true);
    kernelIs("[ $n -gt 1 ] && exit 0; " + DESK + "sleep 1; echo 'Kernel panic - not syncing: z'; exit 134");
    boot();
    assertTrue("怪同址加速", !store.prefs().getBoolean("accelSvc", true) && e.tune.on());
    kernelIs(crash);
    boot();
    assertTrue(e.tune.on());
    boot();
    assertFalse(log(), e.tune.on());
    assertTrue(e.tune.desc(), e.tune.desc().contains("连着 2 次没开好（这次开着时内核出错停了）"));
    boot();
    assertTrue(plain(boots()[boots().length - 1]));
  }

  /** 测速对比：同址模式的那一边不管是第几次开都带着，安全模式的那一边都不带；实验室开的也一样。对比的第二次不带还在试的开关 */
  @Test public void bothSidesOfTheComparisonAreWhatTheyAlwaysAre() throws Exception {
    memory(4096);
    phoneBattery(50);
    put(GuestDefaults.PREF_BATTERY_DEV, true, RunMode.JIT_PREF, "1");
    kernelIs(DESK + "exit 0");
    e.setRunMode(1);
    boot();
    assertTrue("第一次就是平常开机", tuned(boots()[0]) && boots()[0].contains("vmbatt=") && boots()[0].contains("um_bpf_jit=1"));
    for (int mode : new int[] {1, 0}) {
      e.setRunMode(mode);
      PerfCompare.Plan p = new PerfCompare.Plan();
      p.step = 2;
      p.restore = mode;
      p.at = System.currentTimeMillis();
      put("perfPlan", p.toText());
      int n = boots().length;
      boot();
      String b = boots()[n];
      assertFalse(b, b.contains("vmbatt=") || b.contains("um_bpf_jit"));
      assertTrue(b, mode == 1 ? tuned(b) && words(b).containsAll(java.util.Arrays.asList(HEAP4)) : plain(b) && !b.contains("cohost="));
    }
    store.prefs().edit().remove("perfPlan").commit();
    e.setRunMode(1);
    int n = boots().length;
    e.startByLab(c);
    idle();
    assertTrue(boots()[n], tuned(boots()[n]) && !boots()[n].contains("vmbatt="));
  }

  @Test public void aSelfTestIsTriedOnceWithoutAccelerations() throws Exception {
    Mine m = everythingOn();
    kernelIs("rof bpfloader; exit 99");
    boot();
    String[] b = boots();
    assertEquals(2, b.length);
    assertTrue(b[0], b[0].contains("cohost_svc=1") && b[0].contains("um_tlb_batch=1"));
    assertTrue(b[1], b[1].contains("cohost=all") && b[1].contains("loglevel=7") && !b[1].contains("cohost_svc") && !b[1].contains("um_tlb_batch"));
    assertTrue(hasKsu(2));
    assertTrue(e.status, e.status.contains("bpfloader。试过不带同址加速，还是不行"));
    m.untouched();
  }

  // ---- 一样一样换 ----

  /** 怎么都开不了：1 次加自动 3 次；再点一次先照原来的开，还不行才接着试剩下的。/data、init_boot、设置一个字节都没动。exit 99（init 要求重启）和直接停掉都一样 */
  @Test public void neverMoreThanFourBootsAndNothingIsTouched() throws Exception {
    Mine m = everythingOn();
    String[] ends = {"echo \"init: critical process 'zygote' exited 4 times before boot completed\"; echo 'init: InitFatalReboot: signal 6'; exit 99",
        "echo 'init second stage started'; echo 'Kernel panic - not syncing: z'; exit 134"};
    for (String end : ends) {
      kernelIs(end.replace("echo \"init: crit", "echo 'init second stage started'; echo \"init: crit"));
      boot();
      String[] b = boots();
      assertEquals(4, b.length);
      assertTrue("碰巧失败一次：先原样再开", b[1].contains("cohost_svc=1") && hasKsu(2));
      assertTrue(b[2].contains("cohost=all") && !b[2].contains("cohost_svc"));
      assertTrue(!b[3].contains("cohost=all") && b[3].contains("loglevel=7") && hasKsu(4));
      assertTrue(e.status, e.status.contains("试过不带同址加速、原样再开、安全模式，还是不行") && e.status.contains("还不行就接着试：不带 KernelSU"));
      m.untouched();
      boot();
      b = boots();
      assertEquals(7, b.length);
      assertTrue("先照原来的开一次", hasKsu(5) && b[4].contains("cohost_svc=1") && b[4].contains("loglevel=7"));
      assertTrue("不带 KernelSU 的只是这一次的 ramdisk", !hasKsu(6) && !b[5].contains("cohost=all") && b[5].contains("loglevel=7"));
      assertFalse(b[6], hasKsu(7) || b[6].contains("loglevel=7"));
      assertTrue(e.status, e.status.contains("还是不行。没有可换的") || e.status.contains("还是不行。请复制"));
      assertNull(e.recoveryWay(c));
      m.untouched();
      assertFalse(new File(StoreFixture.files(), "boot-ramdisk.img.stock").exists());
    }
  }

  /** 传感器、相机：平时没有，用户打开了才带；这台换过方式再开的那几次不带 */
  @Test public void sensorsComeOnlyWhenAskedAndNotWhileRecovering() throws Exception {
    VmGfx.setForTest(0, null);
    try {
      org.robolectric.shadows.ShadowSensorManager sm = shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.hardware.SensorManager.class));
      sm.addSensor(org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_ACCELEROMETER));
      kernelIs("exit 0");
      boot();
      assertFalse(boots()[0], boots()[0].contains("vm.sensors") || boots()[0].contains("vm.camera"));
      e.setSensors(c, true);
      e.setCamera(c, CamHub.PICTURE);
      kernelIs("echo 'init second stage started'; echo 'Kernel panic - not syncing: z'; exit 134");
      boot();
      String[] b = boots();
      assertTrue(b.length + "", b.length > 2);
      assertTrue(b[0], b[0].contains(" vm.sensors=1") && b[0].contains(" vm.camera=both"));
      assertFalse(b[b.length - 1], b[b.length - 1].contains("vm.sensors") || b[b.length - 1].contains("vm.camera"));
      assertEquals("停了就都收回", 0, e.dev.mask + e.cam.lens);
    } finally {
      VmGfx.setForTest(null, null);
    }
  }

  /** 附加内核参数太长，传感器、相机的参数放不进去：这次就当没有，不能让虚拟机里列着却没有数据 */
  @Test public void noRoomForTheSensorsMeansNoSensors() throws Exception {
    VmGfx.setForTest(0, null);
    try {
      shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.hardware.SensorManager.class))
          .addSensor(org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_ACCELEROMETER));
      e.setSensors(c, true);
      e.setCamera(c, CamHub.PICTURE);
      for (boolean full : new boolean[] {false, true}) {
        File go = new File(lib, "go");
        go.delete();
        if (full) put("extraArgs", "x=" + new String(new char[3800]).replace('\0', 'a'));
        kernelIs("while [ ! -e " + go + " ]; do sleep 0.05; done; exit 0");
        e.start(c);
        until("开起来", () -> new File(lib, "boots").exists());
        assertEquals(!full, boots()[0].contains(" vm.sensors=1"));
        assertEquals(!full, boots()[0].contains(" vm.camera="));
        assertEquals(full ? 0 : 1 << DevHub.ACCEL, e.dev.mask);
        assertEquals(full ? 0 : 3, e.cam.lens);
        assertEquals(full, e.leftOut("vm.sensors") && e.leftOut("vm.camera"));
        until("在跑", () -> e.isRunning(c));
        assertEquals(full, e.sensorsStale(c));
        assertTrue(go.createNewFile());
        idle();
      }
    } finally {
      VmGfx.setForTest(null, null);
    }
  }

  @Test public void theExtraArgumentsAreLeftOut() throws Exception {
    put("extraArgs", "bad=1 cohost=all");
    kernelIs("case \"$*\" in *bad=1*) exit 1;; esac; " + DESK + "exit 0");
    boot();
    String[] b = boots();
    assertEquals("安卓的 init 都没起来：原样再开，换 ramdisk，再不带参数", 4, b.length);
    assertTrue(b[1].contains("bad=1") && hasKsu(2) && b[2].contains("bad=1") && !hasKsu(3));
    assertFalse(b[3], b[3].contains("bad=1") || b[3].contains("cohost=all"));
    assertEquals("bad=1 cohost=all", e.extraArgs());
    assertEquals("不带 KernelSU、不带附加内核参数", e.recoveryWay(c));
    // 用户改了参数：就是要试新的
    put("extraArgs", "good=1");
    assertEquals("不带 KernelSU", e.recoveryWay(c));
    boot();
    assertTrue(boots()[4].contains("good=1"));
  }

  // ---- 虚拟电池 ----

  private void phoneBattery(int level) {
    RuntimeEnvironment.getApplication().sendStickyBroadcast(new android.content.Intent(android.content.Intent.ACTION_BATTERY_CHANGED).putExtra("level", level)
        .putExtra("scale", 100).putExtra("status", 3).putExtra("temperature", 300).putExtra("voltage", 3900));
  }

  /** 默认不带；打开才带手机现在的数，关了「电量跟随手机」、自己写了 vmbatt、手机没报电量的都不带 */
  @Test public void theKernelsBatteryOnlyWhenAskedFor() throws Exception {
    kernelIs(DESK + "exit 0");
    phoneBattery(0);
    boot();
    put(GuestDefaults.PREF_BATTERY_DEV, true);
    boot();
    put(GuestDefaults.PREF_BATTERY, false);
    boot();
    put(GuestDefaults.PREF_BATTERY, true, "extraArgs", "vmbatt=0");
    boot();
    put("extraArgs", "");
    phoneBattery(-1);
    boot();
    String[] b = boots();
    assertEquals(5, b.length);
    assertFalse(b[0], b[0].contains("vmbatt"));
    assertTrue(b[1], (b[1] + " ").matches(".* vmbatt=1,3,0,300,3900,\\d+ .*"));
    assertFalse(b[2], b[2].contains("vmbatt"));
    assertTrue(b[3], b[3].endsWith(" vmbatt=0") && b[3].indexOf("vmbatt") == b[3].lastIndexOf("vmbatt"));
    assertFalse(b[4], b[4].contains("vmbatt"));
  }

  @Test public void theKernelsBatteryIsLeftOutWhenItDoesNotBoot() throws Exception {
    phoneBattery(50);
    put(GuestDefaults.PREF_BATTERY_DEV, true);
    kernelIs(INIT + "case \"$*\" in *vmbatt=*) exit 1;; esac; " + DESK + "exit 0");
    boot();
    assertEquals("原样再开一次，再不带它", 3, boots().length);
    assertEquals("不带虚拟电池", e.recoveryWay(c));
    assertTrue("开关没动", store.prefs().getBoolean(GuestDefaults.PREF_BATTERY_DEV, false));
    boot();
    assertFalse(boots()[3], boots()[3].contains("vmbatt"));
    put(GuestDefaults.PREF_BATTERY_DEV, false);  // 自己关掉了：没什么可说的
    assertNull(e.recoveryWay(c));
  }

  // ---- 编译 bpf 程序 ----

  /** 默认不带；只自测、开各带各的；自己写了的以它为准；认不出来的设置算关 */
  @Test public void theBpfCompilerOnlyWhenAskedFor() throws Exception {
    kernelIs(DESK + "exit 0");
    boot();
    put(RunMode.JIT_PREF, "test");
    boot();
    put(RunMode.JIT_PREF, "1");
    boot();
    assertTrue(log(), log().contains("编译 bpf 程序：开（um_bpf_jit=1）"));
    put("extraArgs", "um_bpf_jit=0");
    boot();
    assertFalse(log(), log().contains("编译 bpf 程序："));
    put("extraArgs", "", RunMode.JIT_PREF, "yes");
    boot();
    String[] b = boots();
    assertEquals(5, b.length);
    assertFalse(b[0], b[0].contains("um_bpf_jit"));
    assertTrue(b[1], (b[1] + " ").contains(" um_bpf_jit=test "));
    assertTrue(b[2], (b[2] + " ").contains(" um_bpf_jit=1 "));
    assertTrue(b[3], b[3].endsWith(" um_bpf_jit=0") && b[3].indexOf("um_bpf_jit") == b[3].lastIndexOf("um_bpf_jit"));
    assertFalse(b[4], b[4].contains("um_bpf_jit"));
  }

  @Test public void theBpfCompilerIsLeftOutWhenItDoesNotBoot() throws Exception {
    put(RunMode.JIT_PREF, "1");
    kernelIs(INIT + "case \"$*\" in *um_bpf_jit=*) exit 1;; esac; " + DESK + "exit 0");
    boot();
    assertEquals("原样再开一次，再不带它", 3, boots().length);
    assertEquals("不编译 bpf 程序", e.recoveryWay(c));
    assertEquals("开关没动", "1", store.prefs().getString(RunMode.JIT_PREF, "0"));
    boot();
    assertFalse(boots()[3], boots()[3].contains("um_bpf_jit"));
    put(RunMode.JIT_PREF, "0");  // 自己关掉了：没什么可说的
    assertNull(e.recoveryWay(c));
  }

  /** 自己写的 vmbatt= 一直留着：到桌面以后不拿手机的数去改 */
  @Test public void aTypedBatteryIsNotOverwritten() throws Exception {
    phoneBattery(80);
    put(GuestDefaults.PREF_BATTERY_DEV, true, "extraArgs", "vmbatt=15,3,0,250");
    kernelIs(DESK + "sleep 1; exit 0");
    boot();
    assertTrue(boots()[0], boots()[0].endsWith(" vmbatt=15,3,0,250"));
    assertTrue(log(), log().contains("附加内核参数里写了 vmbatt=，这次开机电量不跟随手机"));
    put("extraArgs", "");
    boot();
    assertTrue(boots()[1], boots()[1].contains(" vmbatt=80,3,0,300,3900,"));
    assertFalse(log(), log().contains("电量不跟随手机"));
  }

  // ---- 记住有用的 ----

  @Test public void whatWorkedIsRemembered() throws Exception {
    e.setRunMode(1);
    kernelIs(INIT + "case \"$*\" in *cohost=all*) exit 1;; esac; " + DESK + "exit 0");
    boot();
    assertEquals("原来的、原样再来、不带同址加速（通用加速）、安全模式", 4, boots().length);
    assertEquals(VmEngine.IDLE, e.level);
    assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
    assertEquals("选项没动", 1, e.runMode());
    assertTrue(e.digestNow(c), e.digestNow(c).contains("到桌面了，用的是：不带同址加速、安全模式"));
    open();  // 重开 App 也记得
    boot();
    assertEquals(5, boots().length);
    assertFalse(boots()[4].contains("cohost=all"));
    assertTrue(log(), log().contains("自动恢复：这次开机：不带同址加速、安全模式"));
    // 复制出来的不带；别的虚拟机不受影响
    VmConfig o = store.cloneVm(c, "副本", null);
    assertFalse(new File(o.dir, BootDoctor.Memory.FILE).exists());
    assertNull(e.recoveryWay(o));
    StoreFixture.img(c.userdata(), 7, false);
    java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
    VmBackup.write(store, c, null, z, null);
    assertFalse(new String(z.toByteArray(), StandardCharsets.ISO_8859_1).contains("recovery"));
    // 用户自己改成安全模式：没什么可说的了
    e.setRunMode(0);
    assertNull(e.recoveryWay(c));
    e.setRunMode(1);
    // 点「按原来的方式再试」
    e.recoveryForget(c);
    assertNull(e.recoveryWay(c));
    boot();
    assertTrue(boots()[5].contains("cohost=all"));
  }

  /** 换了 App 版本或者系统：按原来的方式再试一次；原来的方式又行了就不留记录 */
  @Test public void aNewVersionOrSystemTriesTheNormalWay() throws Exception {
    e.setRunMode(1);
    for (String[] ch : new String[][] {{"|", "|9"}, {VmConfig.STOCK, "gsi:g1"}}) {
      kernelIs(INIT + "case \"$*\" in *cohost=all*) exit 1;; esac; " + DESK + "exit 0");
      boot();
      assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
      JSONObject j = new JSONObject(new String(StoreFixture.all(memory()), StandardCharsets.UTF_8));
      String k = j.getString("key"), old = ch[0].equals("|") ? k.substring(0, k.lastIndexOf('|')) + "|9" + k.substring(k.lastIndexOf('|') + 1) : k.replace(ch[0], ch[1]);
      assertFalse(k.equals(old));
      StoreFixture.put(memory(), j.put("key", old).toString().getBytes(StandardCharsets.UTF_8));
      assertNull(e.recoveryWay(c));
      kernelIs(DESK + "exit 0");
      boot();
      assertTrue(boots()[0].contains("cohost=all"));
      assertFalse(memory().exists());
    }
  }

  /** 平常的开机：什么都不多做，也不留文件；坏掉的记录当没有 */
  @Test public void aNormalBootLeavesNothing() throws Exception {
    StoreFixture.put(memory(), "{坏".getBytes(StandardCharsets.UTF_8));
    kernelIs(DESK + "exit 0");
    boot();
    assertEquals(1, boots().length);
    assertFalse(memory().exists());
    assertFalse(log(), log().contains("自动恢复"));
    assertFalse(e.digestNow(c).contains("==自动恢复=="));
  }

  // ---- 不算失败的重启 ----

  /** 到过桌面以后的重启（按钮、KernelSU、系统更新）：多少次都行，不换方式，不记 */
  @Test public void rebootsAfterTheDesktopDoNotCount() throws Exception {
    e.setRunMode(1);
    kernelIs(DESK + "[ $n -le 6 ] || exit 0; echo \"init: Received sys.powerctl='reboot,userrequested' from pid: 900 (system_server)\"; exit 99");
    boot();
    assertEquals(7, boots().length);
    for (String b : boots()) assertTrue(b.contains("cohost=all"));
    assertFalse(memory().exists() || log().contains("自动恢复"));
    assertEquals(VmEngine.IDLE, e.level);
  }

  /** 到了桌面，但每次都是服务失败把整机带着重启：不是谁要的，也只跟着重启 3 次 */
  @Test public void aCrashLoopAfterTheDesktopStops() throws Exception {
    kernelIs(DESK + "rof something; exit 99");
    boot();
    assertEquals(4, boots().length);
    assertTrue(e.status, e.status.startsWith("意外停止：系统的服务「something」没启动成功") && e.status.contains("停下了"));
    assertFalse(memory().exists());
  }

  /** 救援、要清数据、服务失败又要进恢复模式、什么都没说：都不是用户要的，也只跟着重启 3 次；/data 不动 */
  @Test public void unwantedRebootsAfterTheDesktopStop() throws Exception {
    Mine m = everythingOn();
    String ask = "echo \"init: Received sys.powerctl='reboot,%s' from pid: 900 (system_server)\"; ";
    for (String s : new String[] {String.format(ask, "RescueParty"), String.format(ask, "recovery"),
        "echo \"init: Service vold has 'reboot_on_failure' option and failed, shutting down system.\"; echo \"init: Got shutdown_command 'reboot,recovery' Calling HandlePowerctlMessage()\"; ", ""}) {
      kernelIs(DESK + "[ $n -le 9 ] || exit 0; " + s + "exit 99");
      boot();
      assertEquals(s, 4, boots().length);
      for (String b : boots()) assertTrue("不换方式", b.contains("cohost_svc=1") && b.contains("loglevel=7"));
      assertTrue(e.status, e.status.startsWith("意外停止：") && e.status.contains("已经自动重启过 3 次") && !e.status.contains("没到桌面"));
      m.untouched();
    }
    // 中间有一次是用户要的：重新数
    kernelIs(DESK + "[ $n = 7 ] && exit 0; [ $n = 3 ] && { " + String.format(ask, "userrequested") + "exit 99; }; " + String.format(ask, "RescueParty") + "exit 99");
    boot();
    assertEquals(7, boots().length);
  }

  /** 一次性的选项：没到桌面、自动再开的也带着；到过桌面就用完了 */
  @Test public void oneTimeOptionsLastUntilTheDesktop() throws Exception {
    VmGfx.setForTest(0, null);  // 渲染器在，按键才送得进去
    try {
      BootLoader.patchKsu(RuntimeEnvironment.getApplication(), c.dir, "official");
      c.root = "official";
      c.save();
      e.setRunMode(1);
      put("bpfSkip", true, KsuSafeBoot.PREF, true);
      java.lang.reflect.Field f = VmEngine.class.getDeclaredField("ksuSafe");
      f.setAccessible(true);
      // 第 3 次到桌面以后出错重启，第 4 次是另一次开机了
      kernelIs(INIT + "case $n in 1|2) exit 1;; 3) " + DESK + "rof something; exit 99;; esac; " + DESK + "exit 0");
      boot();
      String[] b = boots();
      assertEquals(4, b.length);
      for (int i = 0; i < 4; i++) assertEquals(b[i], i < 3, b[i].contains("vm.bpf_skip=1"));
      assertFalse(store.prefs().getBoolean("bpfSkip", false) || store.prefs().getBoolean(KsuSafeBoot.PREF, false));
      assertEquals("第 4 次没要安全模式", KsuSafeBoot.OFF, ((KsuSafeBoot) f.get(e)).state());
      // 一直开不了：最后一次（安全模式，还带着 KernelSU）也替用户按
      memory().delete();
      put(KsuSafeBoot.PREF, true);
      kernelIs(INIT + "[ $n = 3 ] && exec sleep 20; exit 1");
      e.start(c);
      until("第三次开着", () -> e.running() && times() == 3 && e.stage == 2);
      assertTrue(hasKsu(3));
      assertEquals(KsuSafeBoot.ARMED, ((KsuSafeBoot) f.get(e)).state());
      e.forceStop();
      idle();
      // 下次点开机就不带了
      kernelIs(DESK + "exit 0");
      boot();
      assertEquals(KsuSafeBoot.OFF, ((KsuSafeBoot) f.get(e)).state());
    } finally {
      VmGfx.setForTest(null, null);
    }
  }

  private int times() {
    try {
      return boots().length;
    } catch (Exception x) {
      return -1;
    }
  }

  /** 记着用安全模式、选的是快速模式：以后每次都这样，不能说「下次开机生效」 */
  @Test public void theModeIsNotStaleWhileSafeIsRemembered() throws Exception {
    e.setRunMode(1);
    kernelIs(INIT + "case \"$*\" in *cohost=all*) exit 1;; esac; " + DESK + "exec sleep 20");
    e.start(c);
    // 到桌面在前、记下来在后：等记好了再点，不然刚删掉又被写回来
    until("到桌面、记好了", () -> e.booted() && BootDoctor.Memory.WORKS.equals(e.recovery(c).state));
    assertEquals(0, e.bootMode());
    assertFalse(e.runModeStale());
    assertTrue(e.recoverySafe(c));
    e.recoveryForget(c);
    assertTrue("点了按原来的方式：下次开机就是快速模式", e.runModeStale());
    assertFalse(e.recoverySafe(c));
    e.forceStop();
    idle();
    // 关着也一样说清楚；别的机器不受影响
    boot0();
    assertTrue(e.recoverySafe(c));
    assertFalse(e.recoverySafe(store.create("另一台")));
    e.setRunMode(0);
    assertFalse(e.recoverySafe(c));
  }

  private void boot0() throws Exception {
    kernelIs(INIT + "case \"$*\" in *cohost=all*) exit 1;; esac; " + DESK + "exit 0");
    boot();
  }

  /** 自动恢复没带 KernelSU：不是没装好 */
  @Test public void ksuIsLeftOutNotMissing() throws Exception {
    BootLoader.patchKsu(RuntimeEnvironment.getApplication(), c.dir, "official");
    c.root = "official";
    c.save();
    assertFalse(e.ksuLeftOut(c));
    kernelIs("[ $n -le 2 ] && exit 1; " + DESK + "echo KSU_LOADED=0; exec sleep 20");
    e.start(c);
    until("到桌面", () -> e.booted() && e.ksuLoaded != null);
    assertTrue(e.ksuLeftOut(c));
    e.recoveryForget(c);
    assertTrue("这次还是没带", e.ksuLeftOut(c));
    e.forceStop();
    idle();
    assertFalse("下次就带了", e.ksuLeftOut(c));
  }

  /** 没到桌面时程序自己要的重启（比如敲了 reboot）：原样再开，不换方式，但有限 */
  @Test public void aWantedRebootBeforeTheDesktop() throws Exception {
    e.setRunMode(1);
    put("accelSvc", true);
    String ask = "echo \"init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)\"; exit 99";
    kernelIs("[ $n = 1 ] && { " + ask + "; }; " + DESK + "exit 0");
    boot();
    assertEquals(2, boots().length);
    assertTrue(boots()[1].contains("cohost_svc=1"));
    assertFalse(memory().exists());
    kernelIs(ask);
    boot();
    assertEquals(4, boots().length);
    assertTrue(boots()[3].contains("cohost_svc=1"));
    assertTrue(e.status, e.status.contains("没到桌面就重启了 4 次"));
  }

  @Test public void theUserStopsARetry() throws Exception {
    e.setRunMode(1);
    kernelIs("[ $n -le 2 ] && exit 1; exec sleep 20");
    e.start(c);
    until("第三次开着", () -> e.running() && times() == 3);
    assertTrue(e.digestNow(c), e.digestNow(c).contains("正在试：不带 KernelSU"));
    e.forceStop();
    idle();
    assertEquals(3, boots().length);
    assertNull("没试完的不算数", e.recoveryWay(c));
    assertEquals(VmEngine.IDLE, e.level);
    for (int i = 0; i < 2; i++) {  // 停掉的、App 被杀以后重开的
      String d = e.digestNow(c);
      assertTrue(d, d.contains("试到一半就停了：不带 KernelSU") && !d.contains("正在试"));
      open();
    }
  }

  // ---- 马上停下的 ----

  @Test public void noSecondBootWhenItCouldHurt() throws Exception {
    Mine m = everythingOn();
    String[][] cases = {
        {"echo 'Kernel panic - not syncing: EXT4-fs (ubdd): panic forced after error'; exit 134", "数据分区读写有问题"},
        {"echo 'Kernel panic - not syncing: EXT4-fs (ubdd): panic forced after error'; exit 99", "数据分区读写有问题"},
        {"echo \"init: Got shutdown_command 'reboot,recovery' Calling HandlePowerctlMessage()\"; exit 99", "没有照做，数据没动"},
        {"kill -9 $$", "被手机系统关掉了"}};
    for (String[] k : cases) {
      kernelIs(k[0]);
      boot();
      assertEquals(k[0], 1, boots().length);
      assertTrue(e.status, e.status.contains(k[1]));
      assertNull(e.recoveryWay(c));
      m.untouched();
    }
    // 到过桌面以后也一样
    kernelIs(DESK + cases[1][0]);
    boot();
    assertEquals(1, boots().length);
  }

  // ---- 开得慢 ----

  /** 开很久：只说一声，不停它。用户自己停掉的，下次先换一样 */
  @Test public void aSlowBootIsNeverStopped() throws Exception {
    e.setRunMode(1);
    put("accelSvc", true);
    kernelIs("echo 'init second stage started'; [ $n = 1 ] || { " + DESK + "exit 0; }; exec sleep 30");
    e.start(c);
    until("起来了", () -> e.running() && e.stage == 2);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
    assertTrue(e.bootSlow(c));
    assertTrue(e.lines().toString().contains("分钟还没到桌面"));
    assertTrue("没停它", e.running());
    assertTrue(store.prefs().getBoolean("accelSvc", false));
    e.forceStop();
    idle();
    assertEquals("不自动再开", 1, boots().length);
    assertEquals("不带同址加速", e.recoveryWay(c));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("下次开机用：不带同址加速"));
    boot();
    assertTrue(boots()[1], boots()[1].contains("cohost=all") && !boots()[1].contains("cohost_svc"));
    assertTrue("开关没动", store.prefs().getBoolean("accelSvc", false));
    assertNotNull(e.recovery(c));
  }

  /** vinit 说挂不上镜像、停在那儿：马上说原因，不停它，也不说「可能更久」；用户停掉以后不换方式、不怪直通 */
  @Test public void vinitGaveUp() throws Exception {
    everythingOn();
    kernelIs("echo 'vinit: 失败：挂载 vendor（errno 22 Invalid argument）'; exec sleep 30");
    e.start(c);
    until("说了原因", () -> e.running() && e.level == VmEngine.ERR);
    assertTrue(e.status, e.status.startsWith("开机失败：虚拟机没能运行起来：挂载 vendor（errno 22 Invalid argument）。") && e.status.contains("关机就行"));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
    assertTrue("没停它", e.running());
    assertFalse(e.bootSlow(c) || e.lines().toString().contains("分钟还没到桌面"));
    e.forceStop();
    idle();
    assertEquals(1, boots().length);
    assertNull("下次还是原来的方式", e.recoveryWay(c));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("停下了：虚拟机没能运行起来：挂载 vendor"));
  }

  /** 记着「不带 KernelSU」时点「用 KernelSU 安全模式开」：得带上它才有用 */
  @Test public void ksuSafeBootBringsItBack() throws Exception {
    BootLoader.patchKsu(RuntimeEnvironment.getApplication(), c.dir, "official");
    c.root = "official";
    c.save();
    kernelIs("[ $n -le 2 ] && exit 1; " + DESK + "exit 0");
    boot();
    assertEquals("不带 KernelSU", e.recoveryWay(c));
    assertTrue(hasKsu(1) && hasKsu(2) && !hasKsu(3));
    boot();
    assertFalse(hasKsu(4));
    put(KsuSafeBoot.PREF, true);
    boot();
    assertTrue(hasKsu(5));
  }

  /** 碰巧失败一次：原样再开就到桌面了，KernelSU 还在，以后也照原来的开 */
  @Test public void oneAccidentChangesNothing() throws Exception {
    everythingOn();
    kernelIs("[ $n = 1 ] && exit 1; " + DESK + "exit 0");
    boot();
    boot();
    assertEquals(3, boots().length);
    for (int i = 1; i <= 3; i++) assertTrue(hasKsu(i) && boots()[i - 1].contains("cohost_svc=1") && boots()[i - 1].contains("loglevel=7"));
    assertNull(e.recoveryWay(c));
  }

  /** 手机一时出毛病，一次点击里连着失败 4 次：毛病好了再点，还是照原来的开，KernelSU 不能就这么没了 */
  @Test public void aShortProblemChangesNothing() throws Exception {
    Mine m = everythingOn();
    kernelIs("[ $n -le 4 ] && exit 1; " + DESK + "exit 0");
    boot();
    assertEquals(4, boots().length);
    assertNull(e.recoveryWay(c));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("没试完，下次开机先按平时的方式"));
    open();
    boot();
    assertEquals(5, boots().length);
    assertTrue(boots()[4], hasKsu(5) && boots()[4].contains("cohost_svc=1") && boots()[4].contains("loglevel=7"));
    assertNull(e.recoveryWay(c));
    assertFalse(memory().exists());
    m.untouched();
  }

  /** 平时用安全模式才开得了的，也一样：一时的毛病过去以后还用安全模式 */
  @Test public void aShortProblemKeepsTheWorkingWay() throws Exception {
    learnSafe();
    kernelIs("exit 1");
    for (int i = 0; i < 3; i++) {
      boot();
      assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
    }
    kernelIs(DESK + "exit 0");
    boot();
    assertEquals(1, boots().length);
    assertFalse(boots()[0].contains("cohost=all"));
    assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
    // 记着的办法真的不行了、原来的又行了：最后会试到，不会一直卡在它上面
    kernelIs(INIT + "case \"$*\" in *cohost=all*) " + DESK + "exit 0;; esac; exit 1");
    boot();
    if (e.level == VmEngine.ERR) boot();
    assertEquals(VmEngine.IDLE, e.level);
    assertNull(e.recoveryWay(c));
  }

  // ---- 两次开机之间：已经定了要再开，还没开始 ----

  /** 停在两次开机之间：上一次收完尾了，界面线程还没轮到再开。空档里漏出去的异常也算失败 */
  private void gap() throws Exception {
    e.start(c);
    for (int i = 0; i < 1000 && !e.retrying(); i++) Thread.sleep(10);
    assertTrue(e.retrying());
    Thread.sleep(300);  // 等虚拟机线程存完日志和摘要
    assertEquals(1, boots().length);
    assertFalse(e.running());
  }

  private static final String ONCE = INIT + "[ $n = 1 ] && exit 1; ";

  /** 以前这时看着像闲着：点了「再开一次」，迟到的那次会把新的这次弄坏，再失败 App 就崩了 */
  @Test public void theGapCountsAsBusy() throws Exception {
    java.util.List<Throwable> died = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread.UncaughtExceptionHandler was = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((t, x) -> died.add(x));
    try {
      VmConfig o = store.create("另一台");
      kernelIs(INIT + "exit 1");
      gap();
      assertTrue(e.busy && e.working());
      assertTrue(e.status, e.status.contains("这就再开一次：原样再开"));
      assertTrue(e.digestNow(c), e.digestNow(c).contains("正在试：原来的方式"));
      for (VmConfig v : new VmConfig[] {c, o}) {
        assertEquals("booting", com.xycs.vmbench.labapp.engine.ReasonCodes.of(e.cannotStart(v)));
        assertNotNull(e.switchTo(v));
        e.start(v);
        e.startByLab(v);
        assertFalse(e.kernelCheckRun(v) || e.cohostCheckRun(v));
      }
      assertNotNull(e.cannotModify(c));
      assertNotNull(e.cannotDelete(c));
      assertNotNull(e.gpuBlocked());
      assertFalse("后台活也不能插进来", e.runJob("复制", () -> {}, null));
      com.xycs.vmbench.labapp.engine.EngineFacade.Snap s = new com.xycs.vmbench.labapp.engine.RealEngineFacade(RuntimeEnvironment.getApplication()).snap();
      assertTrue(s.booting && !s.running);
      android.app.Notification n = VmService.running(RuntimeEnvironment.getApplication());
      assertEquals("“主力机”正在开机", n.extras.getString("android.title"));
      assertEquals("关机", n.actions[0].title);
      assertTrue("空档里也不让 CPU 睡", org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
      idle();
      assertEquals(c, e.current);
      assertTrue(boots().length > 2);
      assertEquals(VmEngine.ERR, e.level);
      assertFalse(e.status, e.status.contains("这就再开"));
      assertFalse(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
      assertTrue(died.toString(), died.isEmpty());
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(was);
    }
  }

  /** 空档里按停止（界面、通知、实验室会话结束都走这几个）：不再开，马上又能点开机 */
  @Test public void stoppingInTheGapSticks() throws Exception {
    Runnable[] stops = {() -> e.forceStop(), () -> e.shutdown(),
        () -> org.robolectric.Robolectric.buildService(VmService.class, new android.content.Intent().setAction(VmService.ACTION_STOP)).startCommand(0, 1)};
    for (Runnable stop : stops) {
      kernelIs(ONCE + DESK + "exit 0");
      gap();
      stop.run();
      assertFalse(e.busy || e.retrying() || e.working());
      assertEquals("已停止，没有再开", e.status);
      idle();
      assertEquals(1, boots().length);
      assertTrue(e.digestNow(c), e.digestNow(c).contains("试到一半就停了"));
      assertFalse(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
      boot();
      assertEquals(2, boots().length);
      assertEquals(VmEngine.IDLE, e.level);
    }
  }

  /** 开机途中点「重启」（停掉再开）也有这个空档 */
  @Test public void theUsersRestartHasTheSameGap() throws Exception {
    kernelIs("[ $n = 1 ] && exec sleep 20; " + DESK + "exit 0");
    e.start(c);
    until("起来了", () -> e.running() && times() == 1);
    e.restart();
    for (int i = 0; i < 1000 && !e.retrying(); i++) Thread.sleep(10);
    assertTrue(e.busy && e.retrying());
    assertNotNull(e.cannotStart(c));
    idle();
    assertEquals(2, boots().length);
    assertFalse(memory().exists());
  }

  /** 点了重启、旧进程还没停完（它要一秒才肯停），又点了停止：不再开 */
  @Test public void aStopCancelsTheUsersRestart() throws Exception {
    Runnable[] stops = {() -> e.forceStop(), () -> e.shutdown()};
    for (Runnable stop : stops) {
      kernelIs("[ $n = 1 ] || { " + DESK + "exit 0; }; trap 'sleep 1; exit 0' TERM; echo ready; while :; do sleep 0.05; done");
      e.start(c);
      until("起来了", () -> e.running() && e.lines().toString().contains("ready"));
      e.restart();
      Thread.sleep(200);
      assertTrue(e.running());
      stop.run();
      idle();
      assertEquals(1, boots().length);
      assertEquals(VmEngine.IDLE, e.level);
      assertEquals("已关机", e.status);
    }
  }

  /** 60 秒没重启、停掉再开的那条路：这时按正常关机也一样算数 */
  @Test public void aShutdownCancelsTheRestartFallback() throws Exception {
    kernelIs("[ $n = 1 ] || { " + DESK + "exit 0; }; trap 'sleep 1; exit 0' TERM; " + DESK + "while :; do sleep 0.05; done");
    e.start(c);
    until("到桌面", () -> e.booted());
    e.restart();
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
    assertTrue(e.lines().toString(), e.lines().toString().contains("60 秒没重启") && e.running());
    e.shutdown();
    idle();
    assertEquals(1, boots().length);
    // 没人拦着就真的再开
    kernelIs("[ $n = 1 ] || { " + DESK + "exit 0; }; " + DESK + "exec sleep 20");
    e.start(c);
    until("到桌面", () -> e.booted());
    e.restart();
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
    idle();
    assertEquals(2, boots().length);
  }

  private void tapNotificationStop() {
    org.robolectric.Robolectric.buildService(VmService.class, new android.content.Intent().setAction(VmService.ACTION_STOP)).startCommand(0, 1);
  }

  /** 已经接手、内核进程还没起来：通知上有「关机」，点了也算数。第一次开机和自动再开的都有这一段 */
  @Test public void theNotificationStopsABootBeforeItsProcess() throws Exception {
    for (boolean again : new boolean[] {false, true}) {
      kernelIs((again ? ONCE : "") + DESK + "exit 0");
      if (again) {
        gap();
        shadowOf(Looper.getMainLooper()).idle();
      } else e.start(c);
      assertTrue(e.busy && !e.retrying() && !e.running());
      android.app.Notification n = VmService.running(RuntimeEnvironment.getApplication());
      assertEquals("关机", n.actions[0].title);
      tapNotificationStop();
      assertEquals("正在停止……", e.status);
      idle();
      assertEquals(again ? 1 : 0, boots().length);
      assertEquals("已关机", e.status);
      assertFalse(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
    }
  }

  /** 关掉这台、那台还没开始：停在这个空档里 */
  private VmConfig switchGap() throws Exception {
    VmConfig o = store.create("另一台");
    kernelIs("[ $n = 1 ] && { " + INIT + "exec sleep 20; }; " + DESK + "exit 0");
    e.start(c);
    until("起来了", () -> e.running() && times() == 1);
    assertNull(e.switchTo(o));
    for (int i = 0; i < 1000 && e.running(); i++) Thread.sleep(10);
    Thread.sleep(300);
    return o;
  }

  /** 第 n 次开的是不是这台：看 initrd 里的序列号 */
  private boolean opened(int n, VmConfig v) throws Exception {
    return BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd" + n).toPath()), ("prop ro.serialno=" + v.ident.get(Identity.Field.SERIAL) + "\n").getBytes(StandardCharsets.UTF_8)) >= 0;
  }

  /** 换另一台时的空档和自动再开的一样：算正在开机，什么都插不进来，接着开的是那一台 */
  @Test public void switchingCountsAsBusy() throws Exception {
    VmConfig o = switchGap();
    assertTrue(e.busy && e.retrying() && e.working());
    assertEquals(o, e.active());
    assertNull(e.startNext());
    assertEquals("已关机，接着开「另一台」……", e.status);
    assertNotNull(e.cannotStart(c));
    assertNotNull(e.cannotDelete(o));
    assertNull("关好了的那台没事了", e.cannotDelete(c));
    assertFalse(e.runJob("复制", () -> {}, null));
    assertEquals("“另一台”正在开机", VmService.running(RuntimeEnvironment.getApplication()).extras.getString("android.title"));
    assertTrue(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
    idle();
    assertEquals(2, boots().length);
    assertTrue(opened(1, c) && opened(2, o));
    assertEquals(o, e.current);
    assertFalse(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
  }

  @Test public void aStopCancelsTheSwitch() throws Exception {
    Runnable[] stops = {() -> e.forceStop(), () -> e.shutdown(), this::tapNotificationStop};
    for (Runnable stop : stops) {
      switchGap();
      stop.run();
      assertFalse(e.busy || e.working());
      idle();
      assertEquals(1, boots().length);
      assertEquals(VmEngine.IDLE, e.level);
    }
  }

  /** 关机途中开始了一件后台活：等它做完再开那台，不是不开了 */
  @Test public void aSwitchWaitsForTheRunningJob() throws Exception {
    VmConfig o = store.create("另一台");
    kernelIs("[ $n = 1 ] || { " + DESK + "exit 0; }; trap 'sleep 1; exit 0' TERM; echo ready; while :; do sleep 0.05; done");
    e.start(c);
    until("起来了", () -> e.lines().toString().contains("ready"));
    assertNull(e.switchTo(o));
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    assertTrue(e.runJob("复制", done::await, null));
    until("等着", () -> e.retrying());
    for (int i = 0; i < 30; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
    }
    assertTrue(e.retrying() && e.busy);
    assertEquals(1, boots().length);
    done.countDown();
    idleFor();
    assertEquals(2, boots().length);
    assertTrue(opened(2, o));
  }

  /** 那台开不了：说清楚是哪台、为什么，刚关掉的这台不能显示成开机失败 */
  @Test public void aSwitchThatCannotStartSaysSo() throws Exception {
    java.util.List<String> toasts = new java.util.ArrayList<>();
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig v) {}
    });
    switchGap();
    File k = new File(lib, "libumlandroid.so"), hid = new File(lib, "hid");
    assertTrue(k.renameTo(hid));
    idle();
    assertEquals(1, boots().length);
    assertEquals("已关机", e.status);
    assertEquals(VmEngine.IDLE, e.level);
    assertTrue(toasts.toString(), toasts.stream().anyMatch(t -> t.contains("「另一台」没有开：这个 APK 里没有安卓版内核")));
  }

  /** 读日志的途中出错（比如内存不够），内核还在跑：先结束它再开下一次，不能两个内核同时用一个 /data */
  @Test public void aReaderErrorDoesNotLeaveTheKernel() throws Exception {
    java.lang.reflect.Field fs = VmEngine.class.getDeclaredField("scene"), fb = LogDigest.Scene.class.getDeclaredField("buf"), fv = VmEngine.class.getDeclaredField("vm");
    for (java.lang.reflect.Field f : new java.lang.reflect.Field[] {fs, fb, fv}) f.setAccessible(true);
    kernelIs("[ $n = 1 ] || { " + DESK + "exit 0; }; " + INIT + "while [ ! -f " + lib + "/go ]; do sleep 0.02; done; echo '==现场开始=='; echo '==现场:main=='; exec sleep 20");
    e.start(c);
    until("起来了", () -> e.running() && e.stage == 2);
    Process p = (Process) fv.get(e);
    Object scene = fs.get(e), buf = fb.get(scene);
    fb.set(scene, null);
    assertTrue(new File(lib, "go").createNewFile());
    for (int i = 0; i < 1000 && !e.retrying(); i++) Thread.sleep(10);
    fb.set(scene, buf);
    assertTrue(e.lines().toString(), e.lines().toString().contains("运行失败"));
    assertTrue(e.retrying());
    assertFalse("上一个内核还在", p.isAlive());
    idle();
    assertEquals(2, boots().length);
    assertEquals(VmEngine.IDLE, e.level);
  }

  /** 真的不能再开了：不能让状态一直写着「这就再开一次」，也不能把删掉的又建出来 */
  @Test public void aRetryThatCannotStartSaysSo() throws Exception {
    kernelIs(ONCE + DESK + "exit 0");
    gap();
    File k = new File(lib, "libumlandroid.so"), hid = new File(lib, "hid");
    assertTrue(k.renameTo(hid));
    idle();
    assertEquals(1, boots().length);
    assertTrue(e.status, e.status.startsWith("开机失败：没到桌面就停了，日志里没看出原因。没有再开：这个 APK 里没有安卓版内核"));
    assertEquals(BootDoctor.Memory.MORE, e.recovery(c).state);
    assertNull("下次先照原来的开", e.recoveryWay(c));
    assertTrue(hid.renameTo(k));
    boot();
    assertEquals(2, boots().length);
    kernelIs(ONCE + DESK + "exit 0");
    gap();
    store.delete(c);
    idle();
    assertEquals(1, boots().length);
    assertFalse(c.dir.exists());
    assertTrue(e.status, e.status.contains("没有再开：这台已经删了"));
  }

  /** 开机途中就在做的后台活（复制别的一台）：等它做完再开，不是不开了 */
  @Test public void aRetryWaitsForTheRunningJob() throws Exception {
    kernelIs(INIT + "[ $n = 1 ] && { while [ ! -f " + lib + "/go ]; do sleep 0.02; done; exit 1; }; " + DESK + "exit 0");
    e.start(c);
    until("起来了", () -> e.running());
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    assertTrue(e.runJob("复制", done::await, null));
    assertTrue(new File(lib, "go").createNewFile());
    until("等着", () -> e.retrying());
    for (int i = 0; i < 30; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
    }
    assertTrue(e.retrying() && e.busy);
    assertEquals(1, boots().length);
    done.countDown();
    idleFor();
    assertEquals(2, boots().length);
    assertEquals(VmEngine.IDLE, e.level);
  }

  /** 同 idle()，时间也往前走（等着的事是定时再看的） */
  private void idleFor() throws Exception {
    for (int i = 0; i < 3000 && (e.job != null || e.busy || e.running()); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));
    }
    idle();
  }

  // ---- 记着的办法不能碰巧一次就忘 ----

  private void learnSafe() throws Exception {
    e.setRunMode(1);
    boot0();
    assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
  }

  /** 被手机杀掉、开到一半自己关机的：说明不了开机方式，记录一个字都不动 */
  @Test public void anInnocentStopDoesNotForget() throws Exception {
    learnSafe();
    byte[] rec = StoreFixture.all(memory());
    for (String end : new String[] {"kill -9 $$", "echo \"init: Received sys.powerctl='shutdown,shell' from pid: 5000 (reboot)\"; exit 0"}) {
      kernelIs(INIT + end);
      boot();
      assertEquals(end, 1, boots().length);
      assertEquals(VmEngine.ERR, e.level);
      assertArrayEquals(rec, StoreFixture.all(memory()));
      assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
    }
  }

  /** 记着的办法碰巧失败一次，再开的那次被停掉、被杀、App 没了：都还记得 */
  @Test public void aStoppedRetryDoesNotForget() throws Exception {
    learnSafe();
    for (String second : new String[] {"exec sleep 20", "kill -9 $$"}) {
      kernelIs(INIT + "[ $n = 1 ] && exit 1; " + second);
      e.start(c);
      until("第二次", () -> times() == 2 && (e.running() || !e.busy));
      if (second.startsWith("exec")) e.forceStop();
      idle();
      assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
      open();
      assertEquals("不带同址加速、安全模式", e.recoveryWay(c));
      assertTrue(e.digestNow(c), e.digestNow(c).contains("以前能到桌面的：不带同址加速、安全模式"));
    }
    kernelIs(DESK + "exit 0");
    boot();
    assertFalse(boots()[0].contains("cohost=all"));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("到桌面了，用的是：不带同址加速、安全模式"));
  }

  // ---- 换的只能是说好的那一样 ----

  /** 开着的时候改了运行模式：自动再开的还是原来那种，不然会把功劳记错 */
  @Test public void aRetryKeepsTheMode() throws Exception {
    e.setRunMode(1);
    kernelIs(INIT + "[ $n = 1 ] && exit 1; " + DESK + "exit 0");
    e.start(c);
    e.setRunMode(0);
    idle();
    assertEquals(2, boots().length);
    assertTrue(boots()[0].contains("cohost=all") && boots()[1].contains("cohost=all"));
    boot();
    assertFalse("用户再点才读新的", boots()[2].contains("cohost=all"));
  }

  /** 能到桌面的办法里有「不带附加参数」：后来又没开成，记录存过盘、App 重开过，也还分得清是哪些参数 */
  @Test public void theBadArgumentsSurviveAFailedBoot() throws Exception {
    put("extraArgs", "bad=1");
    kernelIs(INIT + "case \"$*\" in *bad=1*) exit 1;; esac; " + DESK + "exit 0");
    boot();
    assertTrue(e.recoveryWay(c), e.recoveryWay(c).contains("不带附加内核参数"));
    kernelIs(INIT + "[ $n = 1 ] && exit 1; kill -9 $$");
    boot();
    open();
    assertEquals(BootDoctor.Memory.FAILED, e.recovery(c).state);
    assertTrue(e.recoveryWay(c), e.recoveryWay(c).contains("不带附加内核参数"));
    put("extraArgs", "good=1");
    assertFalse(String.valueOf(e.recoveryWay(c)).contains("不带附加内核参数"));
  }

  /** 自动去掉附加参数再开的途中，用户改了参数：记住的是开不了的那些，新的照样带 */
  @Test public void newArgumentsAreNotTheBadOnes() throws Exception {
    put("extraArgs", "bad=1");
    kernelIs(INIT + "case \"$*\" in *bad=1*) exit 1;; *good=1*) " + DESK + "exit 0;; esac; while [ ! -f " + lib + "/go ]; do sleep 0.02; done; " + DESK + "exit 0");
    e.start(c);
    until("不带参数的那次", () -> e.running() && times() > 1 && !bootArgs().contains("bad=1"));
    put("extraArgs", "good=1");
    assertTrue(new File(lib, "go").createNewFile());
    idle();
    assertEquals(VmEngine.IDLE, e.level);
    boot();
    assertTrue(bootArgs(), bootArgs().contains("good=1"));
    put("extraArgs", "bad=1");
    boot();
    assertFalse(bootArgs(), bootArgs().contains("bad=1"));
  }

  private String bootArgs() {
    try {
      String[] b = boots();
      return b[b.length - 1];
    } catch (Exception x) {
      return "";
    }
  }

  /** 实验室开的、两种模式对比的第二次：要测的就是这种开法，没成就停下，什么都不记 */
  @Test public void measuredBootsAreNotRecovered() throws Exception {
    e.setRunMode(1);
    kernelIs(INIT + "exit 1");
    new com.xycs.vmbench.labapp.engine.RealEngineFacade(RuntimeEnvironment.getApplication())
        .start(new com.xycs.vmbench.labapp.engine.EngineFacade.VmRef(c.id, false, false, 1));
    e.setRunMode(0);
    idle();
    assertEquals(1, boots().length);
    assertTrue(e.status, e.status.contains("测试开的机"));
    assertFalse(memory().exists());
    // 对比：第一次到桌面以后重启进第二种模式，那次失败
    kernelIs(INIT + "[ $n = 1 ] || exit 1; " + DESK + "echo \"init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)\"; exit 99");
    e.setRunMode(1);
    put("perfPlan", "restore=0;next=1;step=2;at=" + System.currentTimeMillis());
    boot();
    assertEquals(2, boots().length);
    assertTrue(boots()[1].contains("cohost=all"));
    assertFalse(e.perfPlanActive() || memory().exists());
    assertEquals(0, e.runMode());
    // 之后用户自己开的照常恢复
    kernelIs(ONCE + DESK + "exit 0");
    boot();
    assertEquals(2, boots().length);
  }

  /** 实验室重启用户开着的那台：也是测试，没成就停下，什么都不记。虚拟机自己重启的、停掉再开的两条路都一样 */
  @Test public void aRestartByTheLabIsNotRecovered() throws Exception {
    com.xycs.vmbench.labapp.engine.EngineFacade lab = new com.xycs.vmbench.labapp.engine.RealEngineFacade(RuntimeEnvironment.getApplication());
    e.setRunMode(1);
    for (boolean inside : new boolean[] {true, false}) {
      new File(lib, "go").delete();
      kernelIs(INIT + "[ $n = 1 ] || exit 1; " + DESK + (inside ? "while [ ! -f " + lib + "/go ]; do sleep 0.02; done; echo \"init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)\"; exit 99" : "exec sleep 20"));
      e.start(c);
      until("到桌面", () -> e.booted());
      lab.restart();
      if (inside) assertTrue(new File(lib, "go").createNewFile());
      else shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
      idle();
      assertEquals(2, boots().length);
      assertTrue(e.status, e.status.contains("测试开的机"));
      assertFalse(memory().exists());
      assertNull(e.recoveryWay(c));
    }
    // 之后用户自己点的重启照常恢复
    new File(lib, "go").delete();
    kernelIs(INIT + "[ $n = 2 ] && exit 1; " + DESK + "[ $n = 1 ] || exit 0; while [ ! -f " + lib + "/go ]; do sleep 0.02; done; echo \"init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)\"; exit 99");
    e.start(c);
    until("到桌面", () -> e.booted());
    e.restart();
    assertTrue(new File(lib, "go").createNewFile());
    idle();
    assertEquals(3, boots().length);
    assertEquals(VmEngine.IDLE, e.level);
  }

  /** 每次都好好用了很久才自己重启一次：不是开不了，多少次都接着开 */
  @Test public void aLongGoodRunStartsOver() throws Exception {
    kernelIs(DESK + "while [ ! -f " + lib + "/go$n ]; do sleep 0.02; done; [ $n = 6 ] && exit 0; exit 99");
    e.start(c);
    for (int i = 1; i <= 6; i++) {
      int n = i;
      until("第 " + i + " 次到桌面", () -> times() == n && e.booted());
      org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(11));
      assertTrue(new File(lib, "go" + i).createNewFile());
    }
    idle();
    assertEquals(6, boots().length);
    assertEquals(VmEngine.IDLE, e.level);
  }
}
