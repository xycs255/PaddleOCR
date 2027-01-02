package com.xycs.vmbench;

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
import java.util.Arrays;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎里的 GPU 直通：命令行、initrd、没成时退回兼容图形、测试。内核是一个 sh 脚本，渲染器是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GpuEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String BOOT = "sys.boot_completed=1", BAD = "echo 'vinit: VMGPU FAIL vmbuf errno=5'\n";
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "gpulib");
    lib.mkdirs();
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    exe("libvulkan_vm.so", "DRIVER-BYTES");
    exe("libgpuhello.so", "#!/bin/sh\necho \"arg $1 dbg=$TU_DEBUG\"\necho 'GPU load PASS'\necho 'GPU done pass=1 fail=0 skip=0'\n");
    VmGfx.setForTest(0, null);
    c = store.create("主力机");
    open();
    e.setRunMode(1);
    store.prefs().edit().putBoolean(Parts.PREF, false).commit();  // 默认开着，没开成会多开一次；它有自己的测试
    e.setGpuMode(c, GpuPass.TURNIP);
  }

  @After public void tearDown() {
    VmGfx.setForTest(null, null);
    HostFacts.setReaderForTest(null);
  }

  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
  }

  private void exe(String name, String body) throws Exception {
    File f = new File(lib, name);
    Files.write(f.toPath(), body.getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  /** 每次开机在 boots 里记一行命令行；std 是没有直通时做什么 */
  private void kernelIs(String turnip, String std) throws Exception {
    exe("libumlandroid.so", "#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nfor a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd;; esac; done\n"
        + "case \"$*\" in *vm.gpu=turnip*)\n" + turnip + ";;\n*)\n" + std + ";;\nesac\n");
    new File(lib, "boots").delete();
  }

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  /** 有没有这个文件：条目头最后 8 位（校验和）全是 0，紧跟着名字。只搜名字不行，vinit 程序里本来就写着这些路径 */
  private boolean hasFile(String name) throws Exception {
    return inInitrd("00000000" + name + "\0");
  }

  private boolean inInitrd(String s) throws Exception {
    return BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd").toPath()), s.getBytes(StandardCharsets.UTF_8)) >= 0;
  }

  private void idle() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;  // 自动再开一次之间有一小段空档
    }
    assertNull(e.job);
    assertFalse(e.busy || e.running());
  }

  private void boot() throws Exception {
    e.start(c);
    idle();
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
  }

  /** 证实能用的芯片上：以前选 Turnip 的换成本机驱动，只换一次；自己再选回 Turnip 就不动。兼容图形的不动，别的芯片不动 */
  @Test public void provenChipsMoveToTheirOwnDriverOnce() throws Exception {
    VmConfig std = store.create("兼容的");
    try {
      GpuAdreno.socForTest = "SM8550";
      open();
      assertEquals(GpuPass.TURNIP, VmConfig.load(c.dir).gpuMode);
      assertEquals(GpuPass.TURNIP, GpuAdreno.first());
      GpuAdreno.socForTest = "SM8750P";
      open();
      assertEquals(GpuPass.ADRENO, VmConfig.load(c.dir).gpuMode);
      assertEquals(GpuPass.STD, VmConfig.load(std.dir).gpuMode);
      assertEquals(GpuPass.ADRENO, GpuAdreno.first());
      for (VmConfig v : store.list()) if (v.id.equals(c.id)) e.setGpuMode(v, GpuPass.TURNIP);
      open();
      assertEquals(GpuPass.TURNIP, VmConfig.load(c.dir).gpuMode);
    } finally {
      GpuAdreno.socForTest = null;
    }
  }

  @Test public void aGoodBoot() throws Exception {
    kernelIs("echo '" + BOOT + "'; exit 0", "exit 1");
    c.gpuSkiaVk = true;
    c.save();
    e.setGpuDebug("nobin");
    boot();
    String[] b = boots();
    assertEquals(1, b.length);
    for (String a : new String[] {"cohost=all", "kgslpt=1", "vmbuf=" + RuntimeEnvironment.getApplication().getCacheDir() + "/vmbuf.sock", "vm.gpu=turnip",
        "androidboot.hardwareegl=angle", "androidboot.debug.hwui.renderer=skiavk", "vm.prop.debug.mesa.tu.debug=nobin"})
      assertTrue(a + "\n" + b[0], Arrays.asList(b[0].split(" ")).contains(a));
    assertTrue(hasFile("gpu/libvulkan_vm.so") && inInitrd("DRIVER-BYTES"));
    assertFalse("正式开机不带测试程序", hasFile("gpu/gpu-hello"));
    // 中间那一段是一份完整的 cpio，从 4 字节对齐的地方开始
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    int at = BootLoader.indexOf(rd, "00000000gpu\0".getBytes(StandardCharsets.UTF_8)) + 8 - 110;
    assertEquals(0, at % 4);
    java.util.List<Object[]> seg = BootLoader.cpioEntries(Arrays.copyOfRange(rd, at, rd.length));
    assertEquals(2, seg.size());
    assertEquals("gpu:" + 040755, seg.get(0)[0] + ":" + seg.get(0)[1]);
    assertEquals("gpu/libvulkan_vm.so:" + 0100644 + ":DRIVER-BYTES", seg.get(1)[0] + ":" + seg.get(1)[1] + ":" + new String((byte[]) seg.get(1)[2], StandardCharsets.UTF_8));
    assertTrue(GpuPass.hasFeature(VmGfx.appliedFeatures()));
    assertFalse("渲染方式没变，不用重开 App", e.gfxModeStale() || e.needsRelaunch(c));
    assertTrue(log(), log().contains("图形方式：GPU 直通，界面用 Vulkan 画，驱动调试选项 nobin"));
    assertNull(e.gpuFailure(c));
    assertNull(store.prefs().getString("gpuBooting", null));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==GPU 直通==\n设置：GPU 直通，界面用 Vulkan 画；最近一次开机：GPU 直通"));
    assertTrue(new VmConfigReload(c).again().gpuPass());
  }

  private static final class VmConfigReload {
    final VmConfig c;

    VmConfigReload(VmConfig c) {
      this.c = c;
    }

    VmConfig again() throws Exception {
      return VmConfig.load(c.dir);
    }
  }

  /** 「分块画」选了关：驱动真的收到 sysmem，别的调试词还在；调试选项里写了 gmem 的听它的 */
  @Test public void tilingCanBeTurnedOff() throws Exception {
    String up = "echo '" + BOOT + "'; exit 0";
    kernelIs(up, up);
    boot();
    assertFalse(boots()[0], boots()[0].contains(GpuPass.DEBUG_KEY));
    c.gpuTileOff = true;
    c.save();
    c = VmConfig.load(c.dir);
    e.setGpuDebug("nobin");
    boot();
    assertTrue(boots()[1], Arrays.asList(boots()[1].split(" ")).contains(GpuPass.DEBUG_KEY + "=nobin,sysmem"));
    assertEquals("sysmem", GpuPass.bootDebug("", true));
    assertEquals("gmem", GpuPass.bootDebug("gmem", true));
  }

  /** v169、v170 时存着的 gmem,resolvecntl：升级后原样带给驱动，日志和摘要里说清是什么意思；sysmem 是对照 */
  @Test public void theOldDebugSettingStillWorks() throws Exception {
    kernelIs("echo '" + BOOT + "'; exit 0", "echo '" + BOOT + "'; exit 0");
    store.prefs().edit().putString(GpuPass.DEBUG_PREF, "gmem,resolvecntl").apply();
    boot();
    assertTrue(boots()[0], Arrays.asList(boots()[0].split(" ")).contains("vm.prop.debug.mesa.tu.debug=gmem,resolvecntl"));
    assertTrue(log(), log().contains("驱动调试选项 gmem,resolvecntl（强制分块渲染"));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("驱动调试选项：gmem,resolvecntl（强制分块渲染"));
    e.setGpuDebug("sysmem");
    boot();
    assertTrue(boots()[1], Arrays.asList(boots()[1].split(" ")).contains("vm.prop.debug.mesa.tu.debug=sysmem"));
    assertTrue(log(), log().contains("驱动调试选项 sysmem（不分块"));
  }

  /** 默认关：命令行、initrd、渲染器特性、摘要里都没有它的影子 */
  @Test public void offIsReallyOff() throws Exception {
    kernelIs("exit 1", "echo '" + BOOT + "'; exit 0");
    e.setGpuMode(c, GpuPass.STD);
    boot();
    assertFalse(boots()[0], boots()[0].matches(".*(kgslpt|vmbuf|vm\\.gpu|hardwareegl|hwui).*"));
    assertFalse(hasFile("gpu/libvulkan_vm.so"));
    assertFalse(GpuPass.hasFeature(VmGfx.appliedFeatures()));
    assertFalse(e.digestNow(c).contains(GpuPass.SECTION));
    // 这时再打开：渲染器得重起
    e.setGpuMode(c, GpuPass.TURNIP);
    assertTrue(e.needsRelaunch(c));
    boot();  // 硬开（没走重开 App 那条路）：用兼容图形，说明白
    assertFalse(boots()[1], boots()[1].contains("vm.gpu=turnip"));
    assertTrue(log(), log().contains("图形方式：兼容图形（选了 GPU 直通，但渲染器是按兼容图形起的，要重开 App）"));
    assertNull(e.gpuFailure(c));
  }

  /** 虚拟机说走不通：自动用兼容图形再开一次，只一次；之后一直用兼容图形，直到用户点再试 */
  @Test public void theGuestSaysNo() throws Exception {
    kernelIs(BAD + "exit 0", "echo '" + BOOT + "'; exit 0");
    boot();
    String[] b = boots();
    assertEquals(Arrays.toString(b), 2, b.length);
    assertTrue(b[0].contains("vm.gpu=turnip"));
    assertFalse(b[1], b[1].contains("vm.gpu=turnip") || b[1].contains("kgslpt=1") || b[1].contains("hardwareegl"));
    assertTrue(b[1], b[1].contains("cohost=all"));
    assertTrue(log(), log().contains("图形方式：兼容图形（选了 GPU 直通，但上次没成：渲染器没有回答画面缓冲的请求（vmbuf errno=5）"));
    assertTrue(e.gpuFailure(c).text.contains("vmbuf errno=5"));
    assertTrue("选项没被改掉", c.gpuPass());
    assertNull("不怪同址模式", e.guardNote());
    String d = e.digestNow(c);
    assertTrue(d, d.contains("上次没成（") && d.contains("最近一次开机：兼容图形（上次没成"));
    open();  // 重开 App 也记得
    boot();
    assertEquals(3, boots().length);
    assertFalse(boots()[2].contains("vm.gpu=turnip"));
    e.gpuTryAgain(c);
    boot();
    assertTrue(boots()[3].contains("vm.gpu=turnip"));
    assertEquals(5, boots().length);
  }

  /** 兼容图形也开不了：不来回试 */
  @Test public void neverLoops() throws Exception {
    kernelIs(BAD + "exit 0", BAD + "exit 1");
    boot();
    String[] b = boots();
    assertEquals("直通、兼容图形、不带 KernelSU、不带通用加速、安全模式，各一次", 5, b.length);
    assertTrue(b[1].contains("cohost=all") && b[3].contains("cohost=all") && !b[3].contains(CommonTune.BG) && !b[4].contains("cohost=all"));
    for (int i = 1; i < 5; i++) assertFalse(b[i], b[i].contains("vm.gpu=turnip"));
    assertEquals(VmEngine.ERR, e.level);
  }

  @Test public void diedBeforeTheDesktop() throws Exception {
    kernelIs("echo 'cohost: policy all, x'; exit 1", "echo '" + BOOT + "'; exit 0");
    store.prefs().edit().putBoolean("accelSvc", true).commit();
    boot();
    assertEquals("换成兼容图形再开一次就好了", 2, boots().length);
    assertTrue(boots()[1], boots()[1].contains("cohost_svc=1"));
    assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.contains("还没开完机虚拟机就停了"));
    assertTrue("加速和同址模式不背这个锅", store.prefs().getBoolean("accelSvc", false));
    assertNull(e.guardNote());
    assertEquals("兼容图形", e.recoveryWay(c));
    boot();
    assertFalse(boots()[2].contains("vm.gpu=turnip"));
    // 按原来的方式再试：直通也放开
    e.recoveryForget(c);
    assertNull(e.gpuBlockedWhy(c));
    // 只是这台的事
    VmConfig o = store.create("另一台");
    assertNull(e.gpuFailure(o));
  }

  /** 图形服务连着崩、然后虚拟机里自己重启（退出码 99）：接着的那次就已经是兼容图形 */
  @Test public void rebootInsideAFailedBoot() throws Exception {
    kernelIs("echo \"init: Service 'surfaceflinger' (pid 9) received signal 6\"; echo \"init: Service 'surfaceflinger' (pid 10) received signal 6\"; exit 99", "echo '" + BOOT + "'; exit 0");
    boot();
    assertEquals(2, boots().length);
    assertFalse(boots()[1].contains("vm.gpu=turnip"));
    assertFalse(inInitrd("DRIVER-BYTES"));
    assertTrue(e.gpuFailure(c).text.contains("图形服务在开机途中连着退出了 2 次"));
  }

  /** 系统自检没过、程序自己要求重启：和图形没关系，不怪直通，也不关它 */
  @Test public void notEveryStopIsItsFault() throws Exception {
    String no = "init: Service netd1shot has '\"'\"'reboot_on_failure'\"'\"' option and failed, shutting down system.";
    kernelIs("echo '" + no + "'; exit 99", "exit 1");
    boot();
    assertEquals(1, boots().length);
    assertNull(e.gpuFailure(c));
    assertNull(e.gpuBlockedWhy(c));
    kernelIs("echo \"init: Received sys.powerctl='reboot,shell' from pid: 50 (reboot)\"; exit 99", "exit 1");
    boot();
    assertEquals(4, boots().length);
    assertTrue(boots()[3].contains("vm.gpu=turnip"));
    assertNull(e.gpuFailure(c));
  }

  /** 实验室开的没成：什么都不记，用户下次开还是直通；等很久停掉的也不提 */
  @Test public void aLabBootRecordsNothing() throws Exception {
    for (String how : new String[] {"exit 1", "echo 'vinit: VMGPU FAIL nokgsl x'; exit 0"}) {
      kernelIs(how, "echo '" + BOOT + "'; exit 0");
      e.startByLab(c);
      idle();
      assertEquals(1, boots().length);
      assertNull(e.gpuFailure(c));
      assertTrue(log(), log().contains("这次是测试开的机，不记下来"));
      assertFalse(log(), log().contains("下次开机用兼容图形"));
    }
    kernelIs("exec sleep 20", "exit 1");
    e.startByLab(c);
    until("起来了", e::running);
    until("看护上了", () -> store.prefs().getString("gpuBooting", null) != null);
    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(100));
    e.forceStop();
    idle();
    assertNull(e.gpuSoft(c));
    kernelIs("echo '" + BOOT + "'; exit 0", "exit 1");
    boot();
    assertTrue(boots()[0].contains("vm.gpu=turnip"));
    assertNull(e.gpuFailure(c));
  }

  /** 换了 App 版本：那时一起关掉的直通也按原来的再试 */
  @Test public void aNewAppVersionTriesAgain() throws Exception {
    kernelIs("exit 1", "echo '" + BOOT + "'; exit 0");
    boot();
    assertNotNull(e.gpuFailure(c));
    File f = new File(c.dir, BootDoctor.Memory.FILE);
    String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    open();
    assertNotNull("同一个版本：记着", e.gpuFailure(c));
    String old = s.replaceFirst("\\|(\\d+)\"", "|9$1\"");
    assertFalse(s, s.equals(old));
    Files.write(f.toPath(), old.getBytes(StandardCharsets.UTF_8));
    open();
    assertNull(e.gpuFailure(c));
    assertFalse(f.exists());
  }

  @Test public void theUserStopsIt() throws Exception {
    kernelIs("exec sleep 20", "exec sleep 20");
    e.start(c);
    for (int i = 0; i < 1000 && !e.running(); i++) Thread.sleep(10);
    assertEquals(c.id, store.prefs().getString("gpuBooting", null));
    assertTrue(e.gpuPassNow(c));
    e.forceStop();
    idle();
    assertNull(e.gpuFailure(c));
    assertNull(store.prefs().getString("gpuBooting", null));
    assertEquals(1, boots().length);
  }

  private void until(String what, java.util.function.BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 1000 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what, ok.getAsBoolean());
  }

  /** 一样停的，可是开着 SELinux 严格：已经怪它了，不再说直通可疑 */
  @Test public void aHungStrictBootIsNotTheGpu() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    kernelIs("echo 'init second stage started'; echo 'VMSEL on labels=3'; echo 'VMSEL labels ok=3 bad=0'; exec sleep 20", "exit 1");
    e.start(c);
    until("规则装上了", () -> e.exportLog().contains("VMSEL labels ok"));
    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(4));
    e.forceStop();
    idle();
    assertNotNull(e.selinuxRecord(c));
    assertNull(e.gpuFailure(c));
    assertNull(e.gpuSoft(c));
  }

  /** 等了很久没到桌面，自己停的：不算没成（下次还是直通），但要提一句，点一下能换；开成过一次就不再提 */
  @Test public void theUserStopsAHungBoot() throws Exception {
    kernelIs("exec sleep 20", "exit 1");
    e.start(c);
    until("起来了", e::running);
    until("看护上了", () -> store.prefs().getString("gpuBooting", null) != null);
    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(100));
    e.forceStop();
    idle();
    assertNull(e.gpuFailure(c));
    assertNull(e.gpuBlockedWhy(c));
    assertTrue(e.gpuSoft(c).text, e.gpuSoft(c).text.contains("10") && e.gpuSoft(c).text.contains("被你停掉了"));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("没算失败的（"));
    open();
    assertNotNull("重开 App 还在", e.gpuSoft(c));
    assertFalse("没到过桌面，不拦自动开机", e.takeGpuHold(c));
    kernelIs("echo '" + BOOT + "'; exit 0", "exit 1");
    boot();
    assertNull(e.gpuSoft(c));
    // 换回兼容图形也清掉
    store.prefs().edit().putString("gpuSoft." + c.id, "1\t" + c.id + "\tx").commit();
    e.setGpuMode(c, GpuPass.STD);
    assertNull(e.gpuSoft(c));
  }

  /** 开到桌面以后 App 没了（手机跟着重启也是这样）：记一句，拦一次自动开机，不算没成；好好关机的不留 */
  @Test public void appGoneAfterTheDesktop() throws Exception {
    kernelIs("echo '" + BOOT + "'; exec sleep 20", "exit 1");
    e.start(c);
    until("到桌面", () -> store.prefs().getString("gpuRunning", null) != null);
    assertNull(store.prefs().getString("gpuBooting", null));
    String left = store.prefs().getString("gpuRunning", null);
    assertTrue(left, left.startsWith(c.id + " "));
    e.forceStop();
    idle();
    assertNull(store.prefs().getString("gpuRunning", null));
    assertNull(e.gpuSoft(c));
    open();
    assertFalse(e.takeGpuHold(c));
    // 这次没来得及删
    store.prefs().edit().putString("gpuRunning", left).commit();
    open();
    assertNull(store.prefs().getString("gpuRunning", null));
    assertNull(e.gpuFailure(c));
    assertNull("下次还是直通", e.gpuBlockedWhy(c));
    assertTrue(e.gpuSoft(c).text, e.gpuSoft(c).text.contains("开着 GPU 直通时"));
    assertTrue(e.takeGpuHold(c));
    assertFalse("只拦一次", e.takeGpuHold(c));
  }

  /** 兼容图形开着时打开直通：虚拟机里重启不换渲染器，要说；「关机并重开」走重开 App 那条路，不是原地再开 */
  @Test public void turnedOnWhileRunning() throws Exception {
    java.util.List<String> toasts = new java.util.ArrayList<>(), relaunch = new java.util.ArrayList<>();
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig c) {}
      @Override public void onNeedRelaunch(VmConfig c) { relaunch.add(c.id); }
    });
    e.setGpuMode(c, GpuPass.STD);
    // 第一次：开到桌面，等测试放行后「虚拟机里重启」；第二次一直开着
    kernelIs("exit 1", "echo '" + BOOT + "'; if [ -e " + lib + "/go ]; then exec sleep 20; fi; while [ ! -e " + lib + "/go ]; do sleep 0.05; done; exit 99");
    new File(lib, "go").delete();
    e.start(c);
    until("到桌面", e::booted);
    assertFalse(e.needsRelaunch(c));
    e.setGpuMode(c, GpuPass.TURNIP);
    assertTrue(e.needsRelaunch(c));
    assertTrue(new File(lib, "go").createNewFile());
    until("又开了一次", () -> {
      try {
        return boots().length == 2 && e.booted();
      } catch (Exception x) {
        return false;
      }
    });
    assertFalse(boots()[1], boots()[1].contains("vm.gpu=turnip"));
    assertTrue(toasts.toString(), toasts.stream().anyMatch(t -> t.contains("GPU 直通这次没用上") && t.contains("重开 App")));
    assertTrue(e.needsRelaunch(c));
    assertNull(e.reopen(c));
    e.forceStop();  // 假内核没有安卓，不会自己关
    idle();
    assertEquals(java.util.Collections.singletonList(c.id), relaunch);
    assertEquals("没在这个进程里再开", 2, boots().length);
    assertNotNull("关着就没得重启", e.reopen(c));
    new File(lib, "go").delete();
  }

  /** vinit 没打上 hwc3 的补丁：照常开，摘要里写明 */
  @Test public void theFencePatchIsReported() throws Exception {
    String no = "echo 'vinit: hwc3 fence patch skipped (unknown hwc3, 1234 bytes)'; ";
    kernelIs(no + "echo '" + BOOT + "'; exit 0", no + "echo '" + BOOT + "'; exit 0");
    boot();
    String d = e.digestNow(c);
    assertTrue(d, d.contains("hwc3 的栅栏补丁没打上(unknown hwc3, 1234 bytes)"));
    assertTrue(log(), log().contains("合成服务打不上补丁"));
    assertNull(e.gpuFailure(c));
    kernelIs("echo 'vinit: hwc3 fence patch ok'; echo '" + BOOT + "'; exit 0", "exit 1");
    boot();
    assertFalse(e.digestNow(c).contains("栅栏补丁没打上"));
  }

  @Test public void appGoneInTheMiddle() throws Exception {
    store.prefs().edit().putString("gpuBooting", c.id).putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
    open();
    assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.contains("App 就没了"));
    assertTrue("一次只怪一样", store.prefs().getBoolean("accelLazy", false));
    assertNull(e.guardNote());
    e.gpuTryAgain(c);
    open();
    assertNull("只处理一次", e.gpuFailure(c));
  }

  @Test public void whatItNeeds() throws Exception {
    kernelIs("exit 1", "echo '" + BOOT + "'; exit 0");
    e.setRunMode(0);
    boot();
    assertTrue(log(), log().contains("但没在用同址模式"));
    e.setRunMode(1);
    VmGfx.setForTest(-7, null);
    boot();
    assertTrue(log(), log().contains("渲染器的缓冲服务没起来（-7）"));
    VmGfx.setForTest(VmGfx.VMBUF_OLD_LIB, null);
    boot();
    assertTrue(log(), log().contains("渲染器太旧"));
    VmGfx.setForTest(0, null);
    // 自动恢复记着这台要用安全模式：直通也不带
    java.util.EnumSet<BootDoctor.Remedy> on = java.util.EnumSet.of(BootDoctor.Remedy.SAFE);
    BootDoctor d = new BootDoctor(null);
    BootVerdict v = new BootVerdict().end(1, 8, false);
    d.next(v, false, false, on, "x");
    d.next(v, false, false, on, "x");
    new BootDoctor.Memory(e.recoveryKey(c), BootDoctor.Memory.WORKS, d, "", null, 1).save(new File(c.dir, BootDoctor.Memory.FILE));
    boot();
    assertTrue(log(), log().contains("运行模式：安全模式") && log().contains("但没在用同址模式"));
    store.prefs().edit().putString("extraArgs", "cohost=off").commit();
    assertEquals(GpuPass.NO_COHOST, e.gpuBlockedWhy(c));
    store.prefs().edit().remove("extraArgs").commit();
    assertTrue(new File(lib, "libvulkan_vm.so").delete());
    assertEquals(GpuPass.NO_DRIVER, e.gpuBlockedWhy(c));
    for (String b : boots()) assertFalse(b, b.contains("vm.gpu=turnip"));
    assertNull("这些都不算失败过", e.gpuFailure(c));
  }

  @Test public void cloneKeepsItBackupDoesNot() throws Exception {
    c.gpuSkiaVk = true;
    c.save();
    VmConfig d = store.cloneVm(c, "副本", null);
    assertTrue(d.gpuPass() && d.gpuSkiaVk);
    assertFalse(store.create("新的").gpuPass());
  }

  // ---- 测试 ----

  private static final String VM_OK = "echo 'cohost: policy all, x'; echo 'G2 begin PASS'; echo 'G2 done pass=1 fail=0 skip=0'; echo 'GPU load PASS'; echo 'GPU done pass=1 fail=0 skip=0'; echo 'vinit: gpu-selftest 完，关机'; exit 0";

  @Test public void theCheck() throws Exception {
    HostFacts.setReaderForTest(k -> "false");
    kernelIs("exit 1", VM_OK);
    e.setGpuDebug("nobin");
    e.setGpuMode(c, GpuPass.STD);
    store.prefs().edit().putBoolean("gpuSelftest", true).commit();
    java.util.Map<String, ?> before = new java.util.TreeMap<>(store.prefs().getAll());
    assertNull(e.cannotGpuCheck(c));
    File gl = new File(RuntimeEnvironment.getApplication().getFilesDir(), "gpucheck-gfx.log");
    Files.write(gl.toPath(), "vmgfx: vmbuf：上一次的\n".getBytes(StandardCharsets.UTF_8));
    // 假内核顺便当渲染器：往它这时该写的那份日志里写一句
    kernelIs("exit 1", "echo 'vmgfx: vmbuf：分配缓冲（cb=0）失败：Invalid argument' >>" + gl + "\n" + VM_OK);
    assertTrue(e.gpuCheckRun(c));
    until("虚拟机那步的日志有人接", () -> gl.equals(VmGfx.testLog));
    assertEquals("GPU 直通测试，等它做完", e.cannotStart(c));
    assertFalse(e.gpuCheckRun(c));
    idle();
    GpuCheck.Report r = VmEngine.gpuCheckReport(c);
    assertTrue(r.full(), r.passed() && !r.old);
    assertTrue(r.full(), r.full().contains("虚拟机 渲染器：vmbuf：分配缓冲（cb=0）失败：Invalid argument") && !r.full().contains("上一次的"));
    assertEquals("测完换回开机那份", "vmgfx.log", VmGfx.testLog.getName());
    String b = boots()[0];
    for (String a : new String[] {"vm.gpu.selftest=only", "kgslpt=1", "cohost=all", "vm.disks=system,vendor", "vm.prop.debug.mesa.tu.debug=nobin", "vmbuf=" + RuntimeEnvironment.getApplication().getCacheDir() + "/vmbuf.sock"})
      assertTrue(a + "\n" + b, Arrays.asList(b.split(" ")).contains(a));
    assertFalse(b, b.contains("userdata") || b.contains("ubd2"));
    assertTrue(hasFile("gpu/gpu-hello") && inInitrd("DRIVER-BYTES"));
    String phone = new String(Files.readAllBytes(VmEngine.gpuCheckLog(c, GpuCheck.PHONE).toPath()), StandardCharsets.UTF_8);
    assertTrue(phone, phone.contains("arg " + lib + "/libvulkan_vm.so dbg=nobin"));
    // 通过也不替用户打开；没动设置、没碰 /data、没算一次开机
    assertFalse(c.gpuPass());
    assertEquals(before, new java.util.TreeMap<>(store.prefs().getAll()));
    assertFalse(c.userdata().exists() || new File(c.logs(), "last.log").exists());
    assertNull(e.current);
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==GPU 直通==\n设置：兼容图形") && d.contains("两步都通过") && d.contains("虚拟机 G2 done pass=1"));
  }

  /** 「字形图三分钟」：同样的两步，参数多几个，结果和日志另存，不盖掉平常那份 */
  @Test public void theGlyphMinute() throws Exception {
    HostFacts.setReaderForTest(k -> "false");
    String tex = "echo 'GPU tiles.texels SKIP info=corrupt ok=3/4 ms=9 again=corrupt bad=layer fix=noubwc'; ";
    kernelIs("exit 1", VM_OK.replace("echo 'GPU done", tex + "echo 'GPU done"));
    e.setGpuMode(c, GpuPass.STD);
    assertTrue(e.gpuCheckRun(c, true));
    assertTrue(e.gpuCheckGlyph);
    assertEquals("字形图三分钟，等它做完", e.cannotStart(c));
    idle();
    assertNull("平常那份没有", VmEngine.gpuCheckReport(c));
    GpuCheck.Report r = VmEngine.gpuCheckReport(c, true);
    assertTrue(r.full(), r.glyph && r.corrupt() && r.summary().contains("虚拟机里画坏了：离屏层（分块），换成 noubwc 重跑没坏"));
    assertTrue(boots()[0], Arrays.asList(boots()[0].split(" ")).containsAll(Arrays.asList("vm.gpu.selftest=only", "vm.gpu.glyph=60000")));
    String phone = new String(Files.readAllBytes(VmEngine.gpuCheckLog(c, GpuCheck.PHONE, true).toPath()), StandardCharsets.UTF_8);
    assertTrue(phone, phone.contains("libvulkan_vm.so --glyph-only --glyph-ms 90000"));
    assertFalse(VmEngine.gpuCheckLog(c, GpuCheck.PHONE).exists());
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==GPU 直通==") && d.contains("\n字形图三分钟 ") && d.contains("虚拟机 GPU tiles.texels SKIP info=corrupt"));
    // 做到虚拟机那步时 App 没了：从它的完整日志里捡回来
    GpuCheck.Report cut = new GpuCheck.Report(System.currentTimeMillis(), "172", "", true);
    cut.cur = GpuCheck.VM;
    File saved = new File(c.logs(), GpuCheck.GLYPH_FILE);
    byte[] was = Files.readAllBytes(saved.toPath());
    cut.save(saved);
    r = VmEngine.gpuCheckReport(c, true);
    assertTrue(r.full(), r.end.equals(CohostCheck.Report.KILLED) && r.full().contains("虚拟机 GPU tiles.texels SKIP info=corrupt"));
    Files.write(saved.toPath(), was);
    // 再做平常那项：两份都在
    kernelIs("exit 1", VM_OK);
    assertTrue(e.gpuCheckRun(c));
    idle();
    assertFalse(e.gpuCheckGlyph);
    d = e.digestNow(c);
    assertTrue(d, d.contains("\n字形图三分钟 ") && d.contains("\nGPU 直通测试 "));
  }

  /** 「分块快不快」：只在手机上跑，没下载系统、没关子进程限制也能做；不开虚拟机，另存一份 */
  @Test public void theSpeedMinute() throws Exception {
    HostFacts.setReaderForTest(k -> "true");
    kernelIs("exit 1", "exit 1");
    e.setGpuMode(c, GpuPass.STD);
    assertNotNull(e.cannotGpuCheck(c));
    assertNull(e.cannotGpuSpeed());
    int was = boots().length;
    e.setGpuDebug("syncdraw");  // 不带进去：会改快慢
    assertTrue(e.gpuCheckRun(c, GpuCheck.SPEED));
    assertTrue(e.gpuCheckKind == GpuCheck.SPEED && !e.gpuCheckGlyph);
    assertEquals("分块快不快，等它做完", e.cannotStart(c));
    assertTrue(e.cannotGpuSpeed(), e.cannotGpuSpeed().endsWith("等它做完"));
    idle();
    assertEquals("没开虚拟机", was, boots().length);
    assertNull(VmEngine.gpuCheckReport(c));
    assertNull(VmEngine.gpuCheckReport(c, true));
    GpuCheck.Report r = VmEngine.gpuCheckReport(c, GpuCheck.SPEED);
    assertEquals(CohostCheck.Report.DONE, r.end);
    int[] hi = VmStore.hostInfo();
    String phone = new String(Files.readAllBytes(new File(c.logs(), "gpuspeed-phone.log").toPath()), StandardCharsets.UTF_8);
    assertTrue(phone, phone.contains("libvulkan_vm.so --speed-only --size " + hi[0] + "x" + hi[1] + " --speed-ms 60000"));
    assertTrue(phone, phone.contains("dbg=\n") && !phone.contains("syncdraw"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==GPU 直通==") && d.contains("\n分块快不快 "));
  }

  @Test public void theCheckNeedsTheVmOffAndTheFiles() throws Exception {
    HostFacts.setReaderForTest(k -> "false");
    kernelIs("exec sleep 20", VM_OK);
    e.start(c);
    for (int i = 0; i < 1000 && !e.running(); i++) Thread.sleep(10);
    assertNotNull(e.cannotGpuCheck(c));
    assertFalse(e.gpuCheckRun(c));
    assertTrue(e.cannotGpuSpeed(), e.cannotGpuSpeed().contains("关掉再测"));
    assertFalse(e.gpuCheckRun(c, GpuCheck.SPEED));
    e.forceStop();
    idle();
    assertNull(e.cannotGpuCheck(c));
    HostFacts.setReaderForTest(k -> "true");
    assertTrue(e.cannotGpuCheck(c).contains("子进程限制"));
    HostFacts.setReaderForTest(k -> "false");
    assertTrue(new File(lib, "libgpuhello.so").delete());
    assertEquals(GpuPass.NO_DRIVER, e.cannotGpuCheck(c));
  }

  /** 厂商系统也能测：开的是自带的那份系统，不碰厂商的分区，也不带这台修补过的 init_boot。自带的没下载就说清楚 */
  @Test public void theCheckOnAMakerSystem() throws Exception {
    HostFacts.setReaderForTest(k -> "false");
    kernelIs("exit 1", VM_OK);
    SystemImport g = StoreFixture.gsi(store, "厂商包");
    StringBuilder rom = new StringBuilder("vmrom-facts 1\npart system 1 ");
    for (int i = 0; i < 64; i++) rom.append('a');
    StoreFixture.put(new File(g.dir, "ROM"), (rom + "\nblank my_company\nend").getBytes(StandardCharsets.UTF_8));
    c.system = VmConfig.gsi(g.id());
    c.save();
    open();
    assertTrue(store.isMaker(c));
    assertNull("正式开机也走直通", e.gpuBlockedWhy(c));
    assertNull(e.cannotGpuCheck(c));
    assertTrue(e.gpuCheckRun(c, true));
    idle();
    GpuCheck.Report r = VmEngine.gpuCheckReport(c, true);
    assertEquals(r.full(), 1, boots().length);
    assertTrue(boots()[0], Arrays.asList(boots()[0].split(" ")).contains("ubd0rd=" + store.image.part("system")) && !boots()[0].contains(g.dir.getPath()));
    assertTrue(new File(StoreFixture.files(), "android14/READY").delete());
    assertEquals("要先下载自带的系统，这个测试用它开虚拟机", e.cannotGpuCheck(c));
    assertFalse(e.gpuCheckRun(c));
  }

  /** 渲染器太旧：不带 vmbuf= 也照样测，结果里写明 */
  @Test public void theCheckWithoutTheRenderer() throws Exception {
    HostFacts.setReaderForTest(k -> "false");
    VmGfx.setForTest(VmGfx.VMBUF_OLD_LIB, null);
    kernelIs("exit 1", VM_OK);
    assertTrue(e.gpuCheckRun(c));
    idle();
    assertFalse(boots()[0], boots()[0].contains("vmbuf="));
    String vm = new String(Files.readAllBytes(VmEngine.gpuCheckLog(c, GpuCheck.VM).toPath()), StandardCharsets.UTF_8);
    assertTrue(vm, vm.contains("渲染器的缓冲服务没起来（-1001）"));
  }

  /** 原来的一次性自检（远程测试还在用）：和直通开关无关，照旧 */
  @Test public void theOldSelftestStillWorks() throws Exception {
    kernelIs("exit 1", "echo 'G2 begin PASS'; echo 'G2 done pass=1 fail=0 skip=0'; echo 'reboot: Power down'; exit 0");
    store.prefs().edit().putBoolean("gpuSelftest", true).commit();
    boot();
    assertTrue(boots()[0], boots()[0].contains("vm.gpu.selftest=only") && !boots()[0].contains("vm.gpu=turnip"));
    assertFalse(store.prefs().getBoolean("gpuSelftest", false));
    assertTrue(e.digestNow(c).contains("==G2 自检=="));
    assertNull(e.gpuFailure(c));
  }

  // ---- 手机自带的驱动（GpuAdreno）----

  /** 有五个驱动文件的假手机，和安装包里的小库 */
  private File adrenoPhone() throws Exception {
    File d = GpuAdrenoTest.phone(new File(lib, "vendor"), 7);
    VmEngine.phoneLibs = d;
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    BootLoader.cpioEntry(o, "gpu", 040755, new byte[0]);
    BootLoader.cpioEntry(o, "gpu/adreno", 040755, new byte[0]);
    BootLoader.cpioEntry(o, "gpu/adreno/hal.so", 0100644, "OUR-SHIM".getBytes(StandardCharsets.UTF_8));
    BootLoader.cpioEntry(o, "TRAILER!!!", 0, new byte[0]);
    BootLoader.shimsForTest = o::toByteArray;
    e.setGpuMode(c, GpuPass.ADRENO);
    return d;
  }

  @After public void noPhone() {
    VmEngine.phoneLibs = new File("/vendor/lib64");
    BootLoader.shimsForTest = null;
  }

  /** adreno、turnip、别的各做什么 */
  private void kernels(String adreno, String turnip, String std) throws Exception {
    exe("libumlandroid.so", "#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nfor a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd;; esac; done\n"
        + "case \"$*\" in *vm.gpu=adreno*)\n" + adreno + ";;\n*vm.gpu=turnip*)\n" + turnip + ";;\n*)\n" + std + ";;\nesac\n");
    new File(lib, "boots").delete();
  }

  private static String say(String s) {
    return "echo '" + GpuAdrenoTest.said("surfaceflinger " + s) + "'; ";
  }

  private static final String UP = "echo '" + BOOT + "'; exit 0", FINE = say("ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830") + say("buf 1080x2376 fmt=1 stride=1088") + say("firstframe");

  private String how(int i) throws Exception {
    String b = boots()[i];
    return b.contains("vm.gpu=adreno") ? "adreno" : b.contains("vm.gpu=turnip") ? "turnip" : "std";
  }

  /** 手机上别处都没有厂商的字节：只在那一次的 ramdisk 里，停了就没了 */
  private void nothingLeft() throws Exception {
    byte[] mark = "libllvm-glnext.so\0libc++.so".getBytes(StandardCharsets.UTF_8);  // 驱动文件里的名字表
    try (java.util.stream.Stream<java.nio.file.Path> all = Files.walk(StoreFixture.files().getParentFile().toPath())) {
      for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) all::iterator)
        if (Files.isRegularFile(f) && !f.startsWith(lib.toPath()) && Files.size(f) < 64 << 20) assertTrue(f.toString(), BootLoader.indexOf(Files.readAllBytes(f), mark) < 0);
    }
  }

  @Test public void thePhonesOwnDriver() throws Exception {
    File phone = adrenoPhone();
    assertNull(e.gpuAdrenoWhy(c));
    kernels(FINE + UP, "exit 1", "exit 1");
    boot();
    assertEquals(1, boots().length);
    for (String a : new String[] {"cohost=all", "kgslpt=1", "kgslpt_profile=qcom", "vm.gpu=adreno", "androidboot.hardwareegl=angle"})
      assertTrue(a + "\n" + boots()[0], Arrays.asList(boots()[0].split(" ")).contains(a));
    assertTrue("Turnip 也带着，好退回", hasFile("gpu/libvulkan_vm.so"));
    assertTrue(inInitrd("OUR-SHIM") && hasFile("gpu/adreno/libllvm-qgl.so"));
    assertTrue("原样带进去", BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd").toPath()), Files.readAllBytes(new File(phone, "hw/vulkan.adreno.so").toPath())) > 0);
    assertFalse(new File(StoreFixture.files(), "boot-ramdisk.img").exists());
    nothingLeft();
    assertNull(e.gpuAdrenoFailure(c));
    String steps = e.gpuAdrenoSteps(c);
    assertTrue(steps, steps.matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d 开机，手机自带驱动：加载✓ 实例✓ 设备✓[ .\\ds]* 缓冲✓[ .\\ds]* 第一帧✓[ .\\ds]*；Adreno \\(TM\\) 830，驱动 512.800.72"));
    assertTrue(log(), log().contains("图形方式：GPU 直通，用手机自带的驱动"));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("设置：GPU 直通，" + GpuAdreno.TITLE));
    // 安全模式不带它
    e.setRunMode(0);
    kernels("exit 1", "exit 1", UP);
    boot();
    assertEquals("std", how(0));
    assertFalse(boots()[0], boots()[0].contains("kgslpt"));
    assertFalse(inInitrd("OUR-SHIM"));
  }

  /** 手机自带的 → Turnip → 兼容图形，一样一样退；两样的「没成」分开记 */
  @Test public void fallsBackToTurnipFirst() throws Exception {
    File phone = adrenoPhone();
    for (String no : new String[] {"echo 'vinit: VMGPU FAIL alib libgsl.so'; exit 0", "exit 1", "echo \"init: Service 'surfaceflinger' (pid 9) received signal 6\"; echo \"init: Service 'surfaceflinger' (pid 10) received signal 6\"; exit 99"}) {
      e.gpuTryAgain(c);
      kernels(no, UP, UP);
      boot();
      assertEquals(no, 2, boots().length);
      assertEquals("adreno turnip", how(0) + " " + how(1));
      assertFalse(boots()[1], boots()[1].contains("kgslpt_profile"));
      assertFalse(inInitrd("OUR-SHIM") || hasFile("gpu/adreno/libgsl.so"));
      assertNotNull(e.gpuAdrenoFailure(c));
      assertNull("直通本身没错", e.gpuFailure(c));
      assertNull(e.gpuBlockedWhy(c));
      assertTrue(e.gpuAdrenoWhy(c), e.gpuAdrenoWhy(c).startsWith("上次没成："));
      assertTrue(log(), log().contains("驱动用 Turnip（选了手机自带的，但上次没成"));
      nothingLeft();
    }
    open();  // 重开 App 也记得
    boot();
    assertEquals("turnip", how(2));
    GpuAdrenoTest.phone(phone, 8);  // 手机升级换了驱动：再试
    assertNull(e.gpuAdrenoWhy(c));
    kernels("exit 1", BAD + "exit 0", UP);
    boot();
    assertEquals(3, boots().length);
    assertEquals("adreno turnip std", how(0) + " " + how(1) + " " + how(2));
    assertNotNull(e.gpuFailure(c));
    assertTrue("记的是这一次的，不是换驱动以前的", e.gpuAdrenoFailure(c).text.contains("还没开完机虚拟机就停了"));
    e.gpuTryAgain(c);
    assertNull(e.gpuFailure(c));
    assertNull(e.gpuAdrenoFailure(c));
  }

  /** 图形服务里加载不了：这次它自己换成 Turnip，照样到桌面，不重启；下次直接用 Turnip */
  @Test public void theWrapperSwitchedByItself() throws Exception {
    adrenoPhone();
    kernels(say("ok=cxx,gsl fail=utils r=0 why=cannot locate symbol") + UP, UP, UP);
    boot();
    assertEquals(1, boots().length);
    assertTrue(e.gpuAdrenoFailure(c).text, e.gpuAdrenoFailure(c).text.contains("cannot locate symbol"));
    assertTrue(e.gpuAdrenoSteps(c), e.gpuAdrenoSteps(c).endsWith("已改用 Turnip"));
    boot();
    assertEquals("turnip", how(1));
    open();
    boot();
    assertEquals("同一版 App：记着", "turnip", how(2));
    // App 换了版本：驱动没换也再试，不用用户自己去点
    android.content.Context app = RuntimeEnvironment.getApplication();
    shadowOf(app.getPackageManager()).getInternalMutablePackageInfo(app.getPackageName()).versionCode++;
    open();
    assertNull(e.gpuAdrenoFailure(c));
    assertNull(e.gpuAdrenoWhy(c));
    boot();
    assertEquals("adreno", how(3));
  }

  /** 每走一步就存，不等虚拟机停：App 半路被关掉，走到哪一步还在；一步没走的，不拿上一次的顶上 */
  @Test public void stepsAreSavedAsTheyCome() throws Exception {
    adrenoPhone();
    String key = "gpuAdrenoSteps." + c.id, ok = say("ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830") + say("buf 1080x2376 fmt=1 stride=1088");
    kernels("echo 'kgslpt: qcom refused cmd=0xc040094a GPU_COMMAND why=pre err=-22 flags=0x8 arg=0x0 list=0x0 aux=0x0 pid=5 x'; " + ok + "exec sleep 20", UP, UP);
    e.start(c);
    until("存着缓冲那一步", () -> store.prefs().getString(key, "").contains("缓冲✓"));
    assertTrue(store.prefs().getString(key, ""), store.prefs().getString(key, "").contains("\n内核没放行的 1 种：\n  cmd=0xc040094a GPU_COMMAND why=pre：flags=0x8 x"));
    e.forceStop();
    idle();
    assertTrue(e.digestNow(c), e.digestNow(c).contains("GPU_COMMAND why=pre：flags=0x8 x"));
    kernels("exec sleep 20", UP, UP);
    e.start(c);
    until("从头记", () -> store.prefs().getString(key, "").endsWith("手机自带驱动：加载…"));
    e.forceStop();
    idle();
  }

  /** 虚拟机进程被手机杀掉（信号 9）：头一次不怪驱动，下次还用它；连着第二次才换 Turnip。到过桌面就从头数 */
  @Test public void thePhoneKilledTheVm() throws Exception {
    adrenoPhone();
    String kill = "kill -9 $$", ok = FINE + UP;
    kernels(kill, UP, UP);
    boot();
    assertNull(e.gpuAdrenoFailure(c));
    assertNull(e.gpuFailure(c));
    kernels(ok, UP, UP);
    boot();
    assertEquals("adreno", how(0));
    kernels(kill, UP, UP);
    boot();
    assertEquals("adreno", how(0));
    assertNull(e.gpuAdrenoFailure(c));
    boot();
    assertEquals("adreno", how(1));
    assertNotNull(e.gpuAdrenoFailure(c));
    assertNull(e.gpuFailure(c));
    boot();
    assertEquals("turnip", how(2));
  }

  /** 驱动要的库没见过：照样试，日志和摘要里全列出来 */
  @Test public void librariesNeverSeen() throws Exception {
    File phone = adrenoPhone();
    Files.write(new File(phone, "libgsl.so").toPath(), GpuAdrenoTest.elf("libgsl.so", 7, "libc.so", "libnew1.so", "libnew2.so"));
    kernels(FINE + UP, "exit 1", "exit 1");
    boot();
    assertEquals("adreno", how(0));
    String odd = "（要的库里没见过：libnew1.so（libgsl.so）、libnew2.so（libgsl.so））";
    assertTrue(log(), log().contains("图形方式：GPU 直通，用手机自带的驱动" + odd));
    assertTrue(e.digestNow(c), e.digestNow(c).contains(" 开机" + odd + "，手机自带驱动：加载✓"));
    // 没成、换 Turnip 再开，App 也重开过：摘要里还在
    kernels("exit 1", UP, UP);
    boot();
    assertEquals("turnip", how(1));
    open();
    assertTrue(e.digestNow(c), e.digestNow(c).contains(" 开机" + odd + "，手机自带驱动：加载✗"));
  }

  /** 还没到桌面、驱动已经接手才坏的：图形服务自己换不回去，不干等，马上重启换 Turnip */
  @Test public void brokenBeforeTheDesktop() throws Exception {
    adrenoPhone();
    kernels(say("ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830") + say("image 1080x2376 r=-3 mapper=0 fmt=1") + "read x; exit 99", UP, UP);
    boot();
    assertEquals(2, boots().length);
    assertEquals("turnip", how(1));
    assertTrue(e.gpuAdrenoFailure(c).text, e.gpuAdrenoFailure(c).text.contains("画面缓冲用不了"));
    assertNull(e.gpuFailure(c));
    e.gpuTryAgain(c);
    kernels(say("ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830") + say("buf 1080x2376 fmt=1 stride=1088") + say("submit r=5") + "read x; exit 99", UP, UP);
    boot();
    assertEquals(2, boots().length);
    assertEquals("turnip", how(1));
    assertTrue(e.gpuAdrenoFailure(c).text, e.gpuAdrenoFailure(c).text.contains("submit r=5"));
  }

  /** 到了桌面以后图形服务丢了显卡：替用户重启一次，换 Turnip */
  @Test public void lostOnTheDesktop() throws Exception {
    adrenoPhone();
    kernels(FINE + "echo '" + BOOT + "'; sleep 0.5; " + say("lost at=QueueSubmit") + "exec sleep 20", UP, UP);
    boot();
    assertEquals(2, boots().length);
    assertEquals("turnip", how(1));
    assertTrue(e.gpuAdrenoFailure(c).text, e.gpuAdrenoFailure(c).text.contains("显卡出错"));
    assertNull(e.gpuFailure(c));
  }

  /** 到了桌面以后有一次提交没成：只记下，不重启；后来真丢了显卡，还是要替用户重启 */
  @Test public void submitFailedThenLost() throws Exception {
    adrenoPhone();
    String bad = FINE + "echo '" + BOOT + "'; sleep 0.5; " + say("submit r=-3") + "sleep 0.5; ";
    kernels(bad + "exit 0", "exit 1", "exit 1");
    boot();
    assertEquals(1, boots().length);
    assertTrue(e.gpuAdrenoFailure(c).text, e.gpuAdrenoFailure(c).text.contains("submit r=-3"));
    e.gpuTryAgain(c);
    kernels(bad + say("lost at=QueueSubmit") + "exec sleep 20", UP, UP);
    boot();
    assertEquals(2, boots().length);
    assertEquals("turnip", how(1));
    assertTrue(e.gpuAdrenoFailure(c).text, e.gpuAdrenoFailure(c).text.contains("显卡出错"));
    assertNull(e.gpuFailure(c));
  }

  /** 开着的时候点了「再试一次」，这次还是没成：照样认得出是哪版 App，换了版本就作废 */
  @Test public void retriedWhileRunning() throws Exception {
    adrenoPhone();
    kernels(FINE + "echo '" + BOOT + "'; while [ ! -e " + lib + "/go ]; do sleep 0.1; done; " + say("submit r=-3") + "sleep 0.5; exit 0", UP, UP);
    e.start(c);
    until("到桌面", () -> store.prefs().contains("gpuRunning"));
    e.gpuTryAgain(c);
    Files.write(new File(lib, "go").toPath(), new byte[0]);
    until("记下", () -> e.gpuAdrenoFailure(c) != null);
    idle();
    android.content.Context app = RuntimeEnvironment.getApplication();
    shadowOf(app.getPackageManager()).getInternalMutablePackageInfo(app.getPackageName()).versionCode++;
    open();
    assertNull(e.gpuAdrenoFailure(c));
  }

  /** 开机途中手机重启、App 被杀：怪手机自带的驱动，不怪直通；留下的 ramdisk 也删掉 */
  @Test public void killedWhileBooting() throws Exception {
    adrenoPhone();
    store.prefs().edit().putString("gpuBooting", c.id).putBoolean("gpuBootingAdreno", true).commit();
    File rd = new File(StoreFixture.files(), "boot-ramdisk.img");
    Files.write(rd.toPath(), new byte[] {1});
    open();
    assertFalse(rd.exists());
    assertNotNull(e.gpuAdrenoFailure(c));
    assertNull(e.gpuFailure(c));
  }

  /** 看着能用、带进去的时候出了错（读不出来、手机存不下）：照样开得了机，这次用 Turnip，不留厂商的字节 */
  @Test public void cannotBeCarriedIn() throws Exception {
    adrenoPhone();
    java.util.concurrent.Callable<byte[]> good = BootLoader.shimsForTest;
    int[] n = {0};
    BootLoader.shimsForTest = () -> {
      if (n[0]++ == 0) return good.call();
      throw new java.io.IOException("No space left on device");
    };
    kernels("exit 1", UP, "exit 1");
    boot();
    assertEquals(1, boots().length);
    assertEquals("turnip", how(0));
    assertFalse(boots()[0], boots()[0].contains("kgslpt_profile"));
    assertTrue(log(), log().contains("驱动用 Turnip（选了手机自带的，但手机的驱动带不进虚拟机：No space left on device）"));
    assertNull("不是驱动的错，下次还试", e.gpuAdrenoFailure(c));
    nothingLeft();
  }

  /** 手机上没有能用的：开机前就知道，直接用 Turnip，不记成没成 */
  @Test public void anotherPhone() throws Exception {
    File phone = adrenoPhone();
    assertTrue(new File(phone, "libllvm-qgl.so").delete());
    assertEquals("手机里没有 libllvm-qgl.so", e.gpuAdrenoUnfit());
    kernels("exit 1", UP, "exit 1");
    boot();
    assertEquals(1, boots().length);
    assertEquals("turnip", how(0));
    assertTrue(log(), log().contains("驱动用 Turnip（选了手机自带的，但手机里没有 libllvm-qgl.so）"));
    assertNull(e.gpuAdrenoFailure(c));
    assertNull("没用过", e.gpuAdrenoSteps(c));
  }
}
