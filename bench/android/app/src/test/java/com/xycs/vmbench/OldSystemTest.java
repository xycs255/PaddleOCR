package com.xycs.vmbench;

import static com.xycs.vmbench.StoreFixture.img;
import static com.xycs.vmbench.StoreFixture.ls;
import static com.xycs.vmbench.StoreFixture.put;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 安卓 10 到 13 的官方模拟器镜像：下载、拆分区、不要 Android 14 原版就能开机、盘的顺序、删了重装、备份和复制，
 * 还有开着时认老 init 的话、刷新率和 GPU 直通用不了。镜像、网络、内核都是假的。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class OldSystemTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String[] A10 = {"system", "vendor"}, A11 = {"system", "vendor", "product", "system_ext"};
  private VmEngine e;
  private FakeImage net;
  private File lib;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    GsiCatalog.inst = null;
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "oldlib");
    lib.mkdirs();
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    VmGfx.setForTest(0, null);
    RefreshShadow.modes(60, 90, 120.00001f);
    e = VmEngine.get(RuntimeEnvironment.getApplication());
  }

  @After public void tearDown() {
    VmGfx.setForTest(null, null);
    GsiCatalog.inst = null;
    VmStore.disk = new VmStore.Disk();
  }

  private interface Cond { boolean ok() throws Exception; }

  private void until(Cond c) throws Exception {
    for (int i = 0; i < 2000 && !c.ok(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue("没等到：" + e.gsi.error + " " + e.stage + " " + e.status, c.ok());
  }

  private static String hex(String alg, byte[] b) throws Exception {
    StringBuilder sb = new StringBuilder();
    for (byte x : MessageDigest.getInstance(alg).digest(b)) sb.append(String.format("%02x", x));
    return sb.toString();
  }

  /** 真清单里的一份，换成假的小镜像 */
  private GsiCatalog.Entry entry(String id, String[] parts, boolean ext4) throws Exception {
    net = new FakeImage(7, parts, ext4);
    GsiCatalog.Entry x = GsiCatalog.get(RuntimeEnvironment.getApplication()).find(id);
    x.size = net.zip.length;
    x.unpacked = 1 << 20;
    x.sha256 = hex("SHA-256", net.zip);
    x.sha1 = hex("SHA-1", net.zip);
    e.gsi.net = (y, from) -> net.open(from);
    return x;
  }

  private void download(GsiCatalog.Entry x) throws Exception {
    assertTrue("和 A14 原版一样，不用另外同意条款", e.gsi.agreed(x));
    assertNull(e.gsi.start(x));
    until(() -> !e.gsi.active);
  }

  private SystemImport install(String id, String[] parts) throws Exception {
    download(entry(id, parts, true));
    assertNull(e.gsi.error, e.gsi.error);
    String got = e.gsi.doneId;
    e.gsi.clearDone();
    for (SystemImport s : e.store.gsis()) if (s.id().equals(got)) return s;
    throw new AssertionError("没装上");
  }

  private VmConfig vm(SystemImport s) throws Exception {
    VmConfig c = e.store.create("老机");
    c.system = VmConfig.gsi(s.id());
    c.save();
    return c;
  }

  private void kernel(String... out) throws Exception {
    StringBuilder sb = new StringBuilder("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\n");
    for (String s : out) sb.append("echo \"").append(s).append("\"\n");
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), (sb + "exec sleep 20\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  @Test public void downloadedWithItsOwnPartitions() throws Exception {
    SystemImport s = install("emulator-30-r02", A11);
    assertEquals("API INFO product.img system.img system_ext.img vendor.img", ls(s.dir));
    assertTrue(s.ready() && s.ownVendor());
    assertEquals(30, s.api());
    assertEquals(Arrays.asList("system", "vendor", "product", "system_ext"), s.parts());
    assertEquals("Android 11 模拟器镜像", s.title());
    assertTrue(s.info(), s.info().startsWith("Android 11 模拟器镜像（ext4，") && s.info().contains("RSR1.210722.013.A4"));
    assertFalse(new File(StoreFixture.files(), GsiDownloads.DIR).exists());
    // 不用 Android 14 原版；别的系统照旧要
    VmConfig c = vm(s);
    assertFalse(e.store.image.ready());
    assertTrue(e.store.systemReady(c) && !e.store.needsStock(c.system));
    assertTrue(e.store.needsStock(VmConfig.STOCK) && e.store.needsStock("gsi:g99"));
    assertEquals(30, e.store.apiOf(c));
    // vendor 没了就不算装好
    assertTrue(s.part("vendor").delete());
    assertFalse(s.ready());
  }

  @Test public void android10HasOnlyTwoPartitions() throws Exception {
    SystemImport s = install("emulator-29-r08", A10);
    assertEquals("API INFO system.img vendor.img", ls(s.dir));
    assertEquals(29, s.api());
  }

  @Test public void brokenOnesLeaveNothing() throws Exception {
    GsiCatalog.Entry x = entry("emulator-29-r08", A10, true);
    x.sha1 = hex("SHA-1", new byte[1]);
    download(x);
    assertTrue(e.gsi.error, e.gsi.error.contains("校验不一致"));
    download(entry("emulator-29-r08", new String[] {"system", "product"}, true));
    assertTrue(e.gsi.error, e.gsi.error.contains("缺 system 或 vendor"));
    e.gsi.cancel();
    until(() -> e.gsi.entry == null);
    download(entry("emulator-29-r08", A10, false));
    assertNotNull("不是 ext4", e.gsi.error);
    assertTrue(e.store.gsis().isEmpty());
    assertEquals(0, e.store.gsiRoot.exists() ? e.store.gsiRoot.list().length : 0);
  }

  /** 挂哪些盘、按什么顺序；都带 d，内核不去认 COW 文件头。自带 vendor 的只挂它有的 */
  @Test public void disks() throws Exception {
    File u = new File("/d/userdata.img"), b = new File("/d/init_boot.img");
    AndroidImage im = e.store.image;
    String a = im.part("system").getParent() + "/";
    assertEquals(Arrays.asList("ubd0rd=" + a + "system.img", "ubd1rd=" + a + "vendor.img", "ubd2rd=" + a + "product.img", "ubd3rd=" + a + "system_ext.img",
        "ubd4rd=" + a + "system_dlkm.img", "ubd5d=/d/userdata.img", "ubd6d=/d/init_boot.img", "vm.disks=system,vendor,product,system_ext,system_dlkm,userdata,init_boot"),
        VmEngine.diskArgs(im, null, u, b));
    SystemImport g = StoreFixture.gsi(e.store, "x.img（ext4，1 MB）");
    assertEquals(Arrays.asList("ubd0rd=" + g.system(), "ubd1rd=" + a + "vendor.img", "ubd2rd=" + a + "system_dlkm.img", "ubd3d=/d/userdata.img", "ubd4d=/d/init_boot.img",
        "vm.disks=system,vendor,system_dlkm,userdata,init_boot", "selinux_permissive=1"), VmEngine.diskArgs(im, g, u, b));
    SystemImport o = install("emulator-29-r08", A10);
    assertEquals(Arrays.asList("ubd0rd=" + o.system(), "ubd1rd=" + o.part("vendor"), "ubd2d=/d/userdata.img", "ubd3d=/d/init_boot.img",
        "vm.disks=system,vendor,userdata,init_boot", "selinux_permissive=1"), VmEngine.diskArgs(im, o, u, b));
    SystemImport n = install("emulator-33-r02", A11);
    List<String> l = VmEngine.diskArgs(im, n, u, b);
    assertEquals("vm.disks=system,vendor,product,system_ext,userdata,init_boot", l.get(6));
    assertFalse(l.toString(), l.toString().contains(a));
    // 新的读写方式和加密还没在手机上证明过：正式的盘一个也不能带 m、e
    for (List<String> x : Arrays.asList(l, VmEngine.diskArgs(im, null, u, b), VmEngine.diskArgs(im, g, u, b)))
      for (String k : x) if (k.startsWith("ubd")) assertTrue(k, k.matches("ubd\\d+r?d=/.*"));
  }

  /** 没有 Android 14 原版也能开；老 init 的话认得出走到哪；刷新率、GPU 直通说清楚用不了 */
  @Test public void startsWithoutTheStockImage() throws Exception {
    VmConfig c = vm(install("emulator-30-r02", A11));
    e.setRefresh(c, 120);
    c.gpuMode = GpuPass.TURNIP;
    c.save();
    assertEquals(GpuPass.OLD_SYSTEM, e.gpuBlockedWhy(c));
    assertEquals(RefreshRate.GUEST, e.refreshView(c).how);
    assertTrue(RefreshRate.text(e.refreshView(c)).contains("只有 60 Hz"));
    kernel("init: starting service 'servicemanager'...", "init: processing action (post-fs-data) from (/system/etc/init/hw/init.rc:1)", "init: starting service 'zygote'...");
    e.start(c);
    until(() -> e.stage == 6);
    String cmd = new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8);
    assertTrue(cmd, cmd.contains("vm.disks=system,vendor,product,system_ext,userdata,init_boot "));
    assertFalse(cmd, cmd.contains("vm.fps.modes") || cmd.contains("qemu.vsync") || cmd.contains("vm.gpu=") || cmd.contains("android14/"));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@60"));
    assertEquals(RefreshRate.GUEST, e.refreshView(c).how);
    e.forceStop();
    until(() -> e.job == null && !e.busy && !e.running());
  }

  /** 安卓 13：开机时定。自动还是 60、命令行和以前一样；自己选了才带上，自动恢复换着方式再开时不带 */
  @Test public void android13PicksItsRateAtBoot() throws Exception {
    VmConfig c = vm(install("emulator-33-r02", A11));
    assertEquals(33, e.store.apiOf(c));
    // 安全模式和 v169 一样：固定 60，以前选过更高的也不带
    e.setRefresh(c, 120);
    assertEquals(RefreshRate.GUEST, e.refreshView(c).how);
    assertTrue(RefreshRate.text(e.refreshView(c)), RefreshRate.text(e.refreshView(c)).contains("安卓 13 用安全模式开时只有 60 Hz"));
    kernel("init: starting service 'servicemanager'...");
    e.start(c);
    until(() -> new File(lib, "boots").length() > 0 && e.running());
    String safe = new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8);
    assertFalse(safe, safe.contains("qemu.vsync") || safe.contains("cohost="));
    assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@60"));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("安卓 13 用安全模式开，固定 60"));
    e.forceStop();
    until(() -> e.job == null && !e.busy && !e.running());
    e.setRunMode(1);
    e.setRefresh(c, 0);
    RefreshRate.View v = e.refreshView(c);
    assertTrue(v.how == RefreshRate.REBOOT && v.plain && v.want == 60);
    kernel("init: starting service 'servicemanager'...");
    for (int hz : new int[] {0, 60, 90, 120}) {
      e.setRefresh(c, hz);
      new File(lib, "boots").delete();
      e.start(c);
      until(() -> new File(lib, "boots").length() > 0 && e.running());
      List<String> cmd = Arrays.asList(new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8).trim().split("\\s+"));
      assertEquals("" + hz, hz > 60, cmd.contains("androidboot.qemu.vsync=" + hz));
      assertEquals("" + cmd, hz > 60, cmd.toString().contains("qemu.vsync"));
      assertFalse(cmd.toString().contains("vm.fps.modes"));
      assertTrue(VmGfx.testModes, VmGfx.testModes.endsWith("@" + Math.max(60, hz)));
      e.forceStop();
      until(() -> e.job == null && !e.busy && !e.running());
    }
  }

  /** 老 init 的说法只对老系统算数 */
  @Test public void stagesOfNewSystemsStayTheSame() {
    String old = "init: starting service 'zygote'...";
    assertEquals(6, VmEngine.stageAt(old, 0, 29));
    assertEquals(0, VmEngine.stageAt(old, 0, 0));
    for (int i = 0; i < VmEngine.STAGES.length; i++) for (int api : new int[] {0, 29, 33}) assertTrue(VmEngine.stageAt("x " + VmEngine.STAGES[i][0], 0, api) >= i);
    assertEquals("不倒退", 7, VmEngine.stageAt(old, 7, 29));
  }

  @Test public void sizeDeletionAndGettingItBack() throws Exception {
    SystemImport s = install("emulator-32-r02", A11);
    long all = 0;
    for (String p : s.parts()) all += s.part(p).length();
    assertTrue(all > s.system().length() * 3);
    VmConfig c = vm(s);
    img(c.userdata(), 9, false);
    String info = s.info(), old = c.system;
    e.store.deleteGsi(s.id());
    assertNull(e.store.gsiOf(c));
    assertEquals("只留说明", "INFO", ls(s.dir));
    assertTrue("系统没了：先当成要原版", e.store.needsStock(c.system));
    SystemImport again = install("emulator-32-r02", A11);
    assertEquals(info, again.info());
    assertEquals(VmConfig.gsi(again.id()), c.system);
    assertEquals(c.system, e.store.findSystem(old, info));
    assertFalse(e.store.needsStock(c.system));
    assertEquals("数据还在", 9, StoreFixture.mark(c.userdata()));
  }

  /** 删到一半被杀也不能留下「有 system、没有 API」的目录：那样会被当成普通 GSI，配着安卓 14 的 vendor 去开 */
  @Test public void deletionOrder() throws Exception {
    SystemImport s = install("emulator-30-r02", A11);
    List<String> gone = new ArrayList<>();
    try (WatchService w = s.dir.toPath().getFileSystem().newWatchService()) {
      s.dir.toPath().register(w, StandardWatchEventKinds.ENTRY_DELETE);
      e.store.deleteGsi(s.id());
      WatchKey k;
      while (gone.size() < 5 && (k = w.poll(20, TimeUnit.SECONDS)) != null) {
        for (WatchEvent<?> x : k.pollEvents()) gone.add(x.context().toString());
        k.reset();
      }
    }
    assertEquals(gone.toString(), 5, gone.size());
    assertEquals("system.img", gone.get(0));
    assertEquals("API", gone.get(4));
    assertEquals("INFO", ls(s.dir));
  }

  /** 删到一半被杀：重开 App 接着删完，只留说明；不然剩下的分区列表里看不到，也没有地方能删。没在删的系统不动 */
  @Test public void interruptedDeletionIsFinishedOnRestart() throws Exception {
    SystemImport whole = install("emulator-29-r08", A10), s = install("emulator-30-r02", A11);
    VmConfig c = vm(s);
    img(c.userdata(), 9, false);
    String info = s.info(), before = ls(whole.dir);
    assertTrue(s.system().delete());  // deleteGsi 的第一步之后就被杀
    assertEquals("API INFO product.img system_ext.img vendor.img", ls(s.dir));
    VmStore st = StoreFixture.reopen();
    assertEquals("只留说明", "INFO", ls(s.dir));
    assertEquals(info, s.info());
    assertEquals(before, ls(whole.dir));
    assertEquals(1, st.gsis().size());
    assertEquals("用它的虚拟手机和数据都在", 9, StoreFixture.mark(st.find(c.id).userdata()));
    // 分区都删了、只差最后的 API
    put(new File(s.dir, "API"), (byte) '3', (byte) '0');
    StoreFixture.reopen();
    assertEquals("INFO", ls(s.dir));
  }

  /** system.img 删不掉：别的也留着，还是原来那个系统 */
  @Test public void deletionThatFailsLeavesItWhole() throws Exception {
    SystemImport s = install("emulator-30-r02", A11);
    String before = ls(s.dir);
    assertTrue(s.system().delete() && s.system().mkdir());
    put(new File(s.system(), "x"), (byte) 1, (byte) 1);  // 不空的目录，delete() 会失败
    e.store.deleteGsi(s.id());
    assertEquals(before, ls(s.dir));
    assertTrue(s.ownVendor() && s.ready());
  }

  @Test public void snapshotBackupAndClone() throws Exception {
    VmConfig c = vm(install("emulator-31-r03", A11));
    img(c.userdata(), 3, false);
    put(BootLoader.initBoot(c.dir), (byte) 3, (byte) 3);
    SnapshotStore.Snap s = SnapshotStore.take(e.store, c, "快照", null);
    assertEquals("Android 12 模拟器镜像", s.systemTitle);
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(e.store, c, null, o, null);
    VmConfig in = e.store.importBackup(new ByteArrayInputStream(o.toByteArray()), null);
    VmConfig n = e.store.cloneVm(c, "副本", null);
    for (VmConfig x : new VmConfig[] {in, n}) {
      assertEquals(c.system, x.system);
      assertTrue(e.store.systemReady(x));
      assertEquals(3, StoreFixture.mark(x.userdata()));
    }
  }
}
