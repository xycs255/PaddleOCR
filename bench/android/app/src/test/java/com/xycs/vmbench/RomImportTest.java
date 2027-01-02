package com.xycs.vmbench;

import static com.xycs.vmbench.StoreFixture.ls;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Looper;
import com.xycs.vmbench.rom.RomReport;
import com.xycs.vmbench.rom.RomSamples;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 厂商包：查过的导入成一个系统，用它开机时挂哪些盘、带哪些参数、日志怎么收。包、内核都是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RomImportTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private static final String FILES = "INFO ROM my_bigball.img my_manifest.img my_product.img product.img system.img system_ext.img";
  private VmEngine e;
  private RomImport m;
  private File lib, ota;
  private RomReport rep;
  private byte[] pkg;
  /** 打开包时停在这，等测试放行 */
  private volatile CountDownLatch gate;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "romlib");
    lib.mkdirs();
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    VmGfx.setForTest(0, null);
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    m = e.romImport;
    pkg = RomSamples.oplusOta();
    ota = new File(dir.getRoot(), "zhangsan.zip");
    Files.write(ota.toPath(), pkg);
    rep = RomSamples.oplusReport(pkg);
    e.rom.files = new RomScan.Files() {
      @Override public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
        CountDownLatch g = gate;
        try {
          if (g != null) g.await();
        } catch (InterruptedException x) {
          throw new IOException(x);
        }
        return new FileInputStream(ota);
      }
      @Override public InputStream stream(Uri u, CancellationSignal c) { return null; }
      @Override public String name(Uri u, CancellationSignal c) { return "zhangsan.zip"; }
      @Override public long size(Uri u, CancellationSignal c) { return -1; }
      @Override public long avail() { return 9000; }
    };
    checked(rep);
  }

  @After public void tearDown() throws Exception {
    if (gate != null) gate.countDown();
    m.cancel();
    until(() -> !m.active);
    e.forceStop();
    until(() -> !e.busy && !e.running());
    VmGfx.setForTest(null, null);
    VmStore.disk = new VmStore.Disk();
  }

  /** 相当于刚查完 */
  private void checked(RomReport r) {
    e.rom.report = r;
    e.rom.uri = Uri.parse("content://x/1");
    e.rom.name = "zhangsan.zip";
    e.rom.copied = false;
  }

  private interface Cond { boolean ok() throws Exception; }

  private void until(Cond c) throws Exception {
    for (int i = 0; i < 4000 && !c.ok(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue("没等到：" + m.error + " " + e.stage + " " + e.status, c.ok());
  }

  private SystemImport install() throws Exception {
    assertNull(m.start(rep));
    until(() -> !m.active);
    assertNull(m.error, m.error);
    for (SystemImport s : e.store.gsis()) if (s.id().equals(m.doneId)) return s;
    throw new AssertionError("没导入");
  }

  private VmConfig vm(SystemImport s) throws Exception {
    VmConfig c = e.store.create("一加");
    c.system = VmConfig.gsi(s.id());
    c.net = false;
    c.root = VmConfig.ROOT_NONE;
    c.save();
    return c;
  }

  private void stock() throws Exception {
    e.store.image.dir.mkdirs();
    for (String p : AndroidImage.PARTS) StoreFixture.img(e.store.image.part(p), 1, false);
    StoreFixture.put(new File(e.store.image.dir, "READY"), (byte) '1');
    assertTrue(e.store.image.ready());
  }

  @Test public void importsEveryPartition() throws Exception {
    assertNull(m.cannotStart(rep));
    SystemImport s = install();
    assertEquals(FILES, ls(s.dir));
    assertTrue(s.ready() && s.maker());
    assertFalse("有 API 文件就会当成自带 vendor 的模拟器镜像", s.ownVendor());
    assertEquals(0, s.api());
    for (String n : s.rom().names()) assertArrayEquals(n, RomSamples.image(n), Files.readAllBytes(s.part(n).toPath()));
    assertEquals("PJD110 · ColorOS / OxygenOS / realme UI 16.0.7", s.title());
    assertTrue(s.info(), s.info().contains("（ext4，") && s.info().endsWith("厂商包）"));
    assertFalse(s.info() + e.exportLog(), (s.info() + s.rom().text() + e.exportLog()).contains("zhangsan"));
    assertEquals(rep, m.doneFor);
    assertFalse(e.importingSys);
    assertNull(e.sysSlot);
    assertTrue("vendor 用原版的", e.store.needsStock(VmConfig.gsi(s.id())));
    assertArrayEquals("用户的文件没动", pkg, Files.readAllBytes(ota.toPath()));
  }

  /** 包里别的分区默认都留下，放在一边；选了只留开机要用的就没有。算空间、界面上的选择都跟着 */
  @Test public void everyPartitionIsKeptUnlessToldNot() throws Exception {
    Files.write(ota.toPath(), RomSamples.flashZip());
    assertNull(e.rom.start(Uri.parse("content://x/2")));
    until(() -> !e.rom.busy());
    com.xycs.vmbench.rom.RomSlot k = (rep = e.rom.report).slot();
    assertTrue(k.spare().toString(), k.spareBytes() > 0 && k.spare().containsKey("vendor"));
    assertEquals(k.bytes() + k.spareBytes(), e.rom.room(k, false));
    assertEquals(k.bytes(), e.rom.room(k, true));
    VmStore.disk = new VmStore.Disk() {
      @Override long free(File d) { return VmStore.RESERVE + k.bytes(); }
    };
    assertTrue(m.cannotStart(rep), m.cannotStart(rep).startsWith("手机空间不够：要 "));
    m.lean(rep, true);
    assertTrue(m.lean(rep));
    SystemImport s = install();
    assertFalse(new File(s.dir, "more").exists());
    assertEquals("lean", s.rom().keeps());
    VmStore.disk = new VmStore.Disk();
    e.rom.start(Uri.parse("content://x/2"));
    until(() -> !e.rom.busy());
    rep = e.rom.report;
    assertFalse("换一个结果就回到全部留下", m.lean(rep));
    SystemImport a = install();
    assertEquals("all", a.rom().keeps());
    assertEquals(String.join(" ", a.rom().keptNames()).replaceAll("(\\S+)", "$1.img"), ls(new File(a.dir, "more")));
    assertTrue(a.rom().keptNames().contains("vendor"));
    assertArrayEquals("开机的清单不变", s.rom().plan(true).getBytes(StandardCharsets.UTF_8), a.rom().plan(true).getBytes(StandardCharsets.UTF_8));
  }

  /** 少一个分区、大小不对、ROM 文件坏了，都不能当成好的系统去开 */
  @Test public void damagedOnesAreNotOffered() throws Exception {
    SystemImport s = install();
    File f = s.part("my_product"), k = new File(dir.getRoot(), "keep");
    assertTrue(f.renameTo(k));
    assertFalse(s.ready());
    StoreFixture.put(f, (byte) 1);
    assertFalse(s.ready());
    assertTrue(f.delete() && k.renameTo(f) && s.ready());
    StoreFixture.put(new File(s.dir, "ROM"), (byte) 'x');
    assertFalse(s.ready());
    assertTrue(e.store.gsis().isEmpty());
  }

  @Test public void cancelLeavesNothing() throws Exception {
    gate = new CountDownLatch(1);
    assertNull(m.start(rep));
    assertTrue(e.importingSys && e.working());
    assertEquals("正在导入", m.cannotStart(rep));
    assertEquals("正在导入系统，等导入完", e.rom.cannotStart());
    m.cancel();
    until(() -> !m.active);  // 提供文件的 App 还没答应（可能在下载整个文件），也停得下来
    gate.countDown();
    assertEquals(new GuestShell.Cancelled().getMessage(), m.error);
    assertEquals(0, e.store.gsiRoot.list().length);
    assertFalse(e.importingSys || e.working());
    gate = null;
    install();  // 再来一次就好了
    assertNull(m.error);
  }

  /** 查完以后文件换了：停下，什么都不留 */
  @Test public void aChangedFileIsRefused() throws Exception {
    Files.write(ota.toPath(), RomSamples.ota());
    assertNull(m.start(rep));
    until(() -> !m.active);
    assertTrue(m.error, m.error.contains("不是同一个"));
    assertEquals("只在这个结果的卡片上说", rep, m.doneFor);
    assertNull(m.doneId);
    assertEquals(0, e.store.gsiRoot.list().length);
  }

  /** 从没导入、下载过系统：放系统的目录还没有，不能说成手机没空间 */
  @Test public void theVeryFirstImport() throws Exception {
    assertFalse(e.store.gsiRoot.exists());
    assertNull(m.cannotStart(rep), m.cannotStart(rep));
  }

  /** 选文件的那一页关了也还要能再打开它；只留着现在这一个的许可 */
  @Test public void keepsTheRightToReadTheFile() throws Exception {
    android.content.ContentResolver r = RuntimeEnvironment.getApplication().getContentResolver();
    for (int i = 1; i <= 2; i++) {
      Uri u = Uri.parse("content://x/" + i);
      assertNull(e.rom.start(u));
      until(() -> !e.rom.busy());
      assertEquals(1, r.getPersistedUriPermissions().size());
      assertEquals(u, r.getPersistedUriPermissions().get(0).getUri());
    }
  }

  /** 给原版开的上网，不能跟着快照、备份带给厂商的系统 */
  @Test public void snapshotsDoNotBringItOnline() throws Exception {
    VmConfig c = vm(install());
    StoreFixture.img(c.userdata(), 1, false);
    SnapshotStore.Snap s = SnapshotStore.take(e.store, c, "a", null);
    String maker = c.system;
    c.net = true;
    c.save();
    SnapshotStore.restore(e.store, c, s, null, false, null);
    assertTrue("本来就是厂商的：用户自己开的上网不动", c.net);
    c.system = VmConfig.STOCK;
    c.save();
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(e.store, c, s, o, null);
    VmConfig b = e.store.importBackup(new ByteArrayInputStream(o.toByteArray()), null);
    assertEquals(maker, b.system);
    assertFalse(b.net);
    SnapshotStore.restore(e.store, c, s, null, false, null);
    c = VmConfig.load(c.dir);
    assertEquals(maker, c.system);
    assertFalse(c.net);
  }

  @Test public void saysWhyItCannotStart() throws Exception {
    StoreFixture.space(1L << 30);
    assertTrue(m.start(rep), m.start(rep).contains("手机空间不够"));
    StoreFixture.space(100L << 30);
    e.rom.copied = true;
    assertTrue(m.start(rep).contains("下载到手机里"));
    e.rom.copied = false;
    e.rom.report = null;
    assertTrue(m.start(rep).contains("再检查一次"));
    checked(RomSamples.refused(rep, "就是不行"));
    assertEquals("就是不行", m.start(rep));
    assertFalse(m.active || e.importingSys);
  }

  /** App 在导入中途被杀：没有 INFO 的整个删掉 */
  @Test public void aHalfImportedOneIsGoneAfterRestart() throws Exception {
    SystemImport s = install();
    assertTrue(new File(s.dir, "INFO").delete());
    VmStore st = StoreFixture.reopen();
    assertFalse(s.dir.exists());
    assertTrue(st.gsis().isEmpty());
  }

  @Test public void deletedAndImportedAgain() throws Exception {
    SystemImport s = install();
    VmConfig c = vm(s);
    StoreFixture.img(c.userdata(), 9, false);
    e.store.deleteGsi(s.id());
    assertEquals("INFO", ls(s.dir));
    assertNull(e.store.gsiOf(c));
    SystemImport again = install();
    assertEquals(VmConfig.gsi(again.id()), c.system);
    assertEquals("数据还在", 9, StoreFixture.mark(c.userdata()));
  }

  @Test public void disks() throws Exception {
    SystemImport s = install();
    AndroidImage im = e.store.image;
    List<String> l = VmEngine.diskArgs(im, s, new File("/d/userdata.img"), new File("/d/init_boot.img"));
    assertEquals(Arrays.asList("ubd0rd=" + s.system(), "ubd1rd=" + im.part("vendor"), "ubd2rd=" + s.part("system_ext"), "ubd3rd=" + s.part("product"),
        "ubd4rd=" + s.part("my_bigball"), "ubd5rd=" + s.part("my_manifest"), "ubd6rd=" + s.part("my_product"), "ubd7rd=" + im.part("system"),
        "ubd8d=/d/userdata.img", "ubd9d=/d/init_boot.img",
        "vm.disks=system,vendor,system_ext,product,my_bigball,my_manifest,my_product,vndksrc,userdata,init_boot", "selinux_permissive=1"), l);
    // 包里自带 VNDK 34 的不用那一块
    File f = new File(s.dir, "ROM");
    Files.write(f.toPath(), new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).replace("need-vndk 34\n", "").getBytes(StandardCharsets.UTF_8));
    l = VmEngine.diskArgs(im, s, new File("/d/userdata.img"), new File("/d/init_boot.img"));
    assertTrue(l.toString(), l.contains("vm.disks=system,vendor,system_ext,product,my_bigball,my_manifest,my_product,userdata,init_boot"));
    assertFalse(l.toString(), l.toString().contains(im.part("system").getPath()));
  }

  /** 假内核：记下参数和控制台上收到的字 */
  private void kernel(String end, String... out) throws Exception {
    StringBuilder sb = new StringBuilder("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nfor a in \"$@\"; do case $a in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd;; esac; done\n");
    for (String s : out) sb.append("echo \"").append(s).append("\"\n");
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), (sb + end + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    for (String n : new String[] {"boots", "in", "rd"}) new File(lib, n).delete();
  }

  private String read(String n) throws IOException {
    File f = new File(lib, n);
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
  }

  /** cpio 里的清单在哪。vinit 程序里也有「/rom/plan」这几个字，前面是 8 位校验的才是文件名 */
  private static int planAt(byte[] rd) {
    java.util.regex.Matcher x = java.util.regex.Pattern.compile("[0-9a-fA-F]{8}rom/plan\0").matcher(new String(rd, StandardCharsets.ISO_8859_1));
    return x.find() ? x.start() : -1;
  }

  @Test public void bootsWithThePlanAndItsOwnArguments() throws Exception {
    stock();
    SystemImport s = install();
    VmConfig c = vm(s);
    c.gpuMode = GpuPass.TURNIP;
    c.sensors = DevHub.REAL;
    c.camera = CamHub.REAL;
    c.save();
    assertTrue("安全模式用不了直通：" + e.gpuBlockedWhy(c), e.gpuBlockedWhy(c) != null);
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...", "vinit: rom done ok=9 warn=0 fail=0");
    assertNull(e.cannotStart(c), e.cannotStart(c));
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    String cmd = read("boots");
    int dpi = VmStore.autoDpiForWidth(c, c.resolution()[0]);
    assertTrue(cmd, cmd.contains("vm.prop.ro.sf.lcd_density=" + dpi + " ") && cmd.contains(" androidboot.lcd_density=" + dpi + " "));
    for (String a : new String[] {"androidboot.skip_dex2oat=1", "androidboot.oplus_skipguide=true", "androidboot.dalvik.vm.heapsize=512m", "um_cpu_policy=4320000", "loglevel=8", "vndksrc,userdata,init_boot"}) assertTrue(a, cmd.contains(a));
    for (String a : new String[] {"vm.sensors", "vm.camera", "vm.gpu", "vm.battery", "vec0:"}) assertFalse(a, cmd.contains(a));
    for (List<String> l : Arrays.asList(RunMode.TUNE_ARGS, RunMode.GC_ARGS, RunMode.EROFS_ARGS)) for (String a : l) assertFalse("安全模式里不带：" + a, cmd.contains(RunMode.argKey(a)));
    assertFalse("安全模式里也不让内核听 App 的归还", cmd.contains("um_mem_flow") || cmd.contains("um_erofs_cache"));
    // initrd 里有挂载清单，而且排在 init_boot 的 ramdisk 前面
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    String iso = new String(rd, StandardCharsets.ISO_8859_1);
    byte[] plan = BootLoader.cpioFile(Arrays.copyOf(rd, iso.indexOf("TRAILER!!!", planAt(rd)) + 14 & ~3), "rom/plan");
    assertNotNull(plan);
    assertEquals("减负默认开", s.rom().plan(true), new String(plan, StandardCharsets.UTF_8));
    assertTrue("刷新率默认锁定", e.refresh.view(true).maker && e.refresh.view(true).pin);
    assertTrue(new File(e.shareDir(), "romlog/romlog.sh").isFile());
    assertTrue(e.exportLog(), e.exportLog().contains("厂商包 PJD110") && e.exportLog().contains("图形方式：兼容图形"));
  }

  /** 取出来的相机配置：相机开着才带，在虚拟机里是 /rom/give 加原来的路径，清单多一行 */
  @Test public void cameraFilesRideAlong() throws Exception {
    stock();
    SystemImport s = install();
    StoreFixture.put(new File(s.dir, "give/odm/etc/camera/config/a_config"), (byte) 'x');
    VmConfig c = vm(s);
    c.camera = CamHub.REAL;
    c.save();
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...", "vinit: rom done ok=9 warn=0 fail=0");
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    String iso = new String(rd, StandardCharsets.ISO_8859_1);
    byte[] seg = Arrays.copyOf(rd, iso.indexOf("TRAILER!!!", planAt(rd)) + 14 & ~3);
    assertEquals(s.rom().plan(true).replaceAll("end\n$", "give /odm/etc/camera\nend\n"), new String(BootLoader.cpioFile(seg, "rom/plan"), StandardCharsets.UTF_8));
    assertEquals("x", new String(BootLoader.cpioFile(seg, "rom/give/odm/etc/camera/config/a_config"), StandardCharsets.UTF_8).substring(0, 1));
    for (String d : new String[] {"rom/give", "rom/give/odm", "rom/give/odm/etc", "rom/give/odm/etc/camera", "rom/give/odm/etc/camera/config"}) assertTrue(d, iso.contains(d + "\0"));
  }

  /** 标准布局的：分区只有三个，照样挂、照样带清单；只有一加、OPPO、realme 认的参数、属性、设置一个都没有 */
  @Test public void aStandardLayoutBootsWithoutOplusThings() throws Exception {
    stock();
    pkg = RomSamples.standardOta();
    Files.write(ota.toPath(), pkg);
    checked(rep = RomSamples.standardReport(pkg));
    SystemImport s = install();
    assertEquals("HAPFILES INFO ROM product.img system.img system_ext.img", ls(s.dir));
    assertTrue(s.ready() && s.maker() && !s.ownVendor() && !s.rom().oplus());
    List<String> disks = VmEngine.diskArgs(e.store.image, s, new File("/d/userdata.img"), new File("/d/init_boot.img"));
    assertTrue(disks.toString(), disks.contains("vm.disks=system,vendor,system_ext,product,vndksrc,userdata,init_boot"));
    VmConfig c = vm(s);
    assertNull(c.ident.set(Identity.Field.MODEL, "X1"));
    assertNull(c.ident.set(Identity.Field.MARKET, "X1 Pro"));
    c.save();
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...", "vinit: rom done ok=9 warn=0 fail=0");
    assertNull(e.cannotStart(c), e.cannotStart(c));
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    String cmd = read("boots");
    assertTrue(cmd, cmd.contains(" androidboot.dalvik.vm.heapsize=512m ") && cmd.contains(" um_cpu_policy=4320000") && cmd.contains(" androidboot.lcd_density="));
    assertFalse(cmd, cmd.contains("oplus") || cmd.contains("skip_dex2oat"));
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    String iso = new String(rd, StandardCharsets.ISO_8859_1);
    String plan = new String(BootLoader.cpioFile(Arrays.copyOf(rd, iso.indexOf("TRAILER!!!", planAt(rd)) + 14 & ~3), "rom/plan"), StandardCharsets.UTF_8);
    assertEquals(s.rom().plan(true), plan);
    assertTrue(plan, plan.startsWith("vmrom 1\nlayout standard\n") && !plan.contains("my_") && !plan.contains("oplus"));
    assertTrue("型号、序列号照给", iso.contains("prop ro.product.marketname=X1 Pro\n") && iso.contains("prop ro.boot.serialno="));
    assertFalse("手机信息里也没有那一条", iso.contains("prop " + Identity.OPLUS_MARKET));
    assertFalse("不当成一加的去定刷新率", e.refresh.view(true).maker);
  }

  /** 厂商自己读波形文件的触感：以前导入的没有记过，头一次开机从上次的系统日志里认出来，清单里就多那一行；一加的包不受影响 */
  @Test public void namesTheMakerOpensGoIntoThePlan() throws Exception {
    stock();
    pkg = RomSamples.standardOta();
    Files.write(ota.toPath(), pkg);
    checked(rep = RomSamples.standardReport(pkg));
    SystemImport s = install();
    File rec = new File(s.dir, com.xycs.vmbench.rom.HapFiles.FILE);
    assertTrue("导入时找过了，没有", rec.length() > 0 && !com.xycs.vmbench.rom.HapFiles.read(s.dir).any());
    assertTrue(rec.delete());
    VmConfig c = vm(s);
    StoreFixture.put(new File(RomLog.kept(c.dir), "boot.txt.1"), "W RealityTapManager: Failed to play HE file. File not found: /vendor/etc/awa/12_new.he\n".getBytes(StandardCharsets.UTF_8));
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...");
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    String iso = new String(rd, StandardCharsets.ISO_8859_1);
    String plan = new String(BootLoader.cpioFile(Arrays.copyOf(rd, iso.indexOf("TRAILER!!!", planAt(rd)) + 14 & ~3), "rom/plan"), StandardCharsets.UTF_8), was = s.rom().plan(true);
    assertEquals(was.substring(0, was.length() - 4) + "hapfiles /vendor/etc/awa .he 10_back,12_new,A_simple_password,D_click\nend\n", plan);
    assertTrue(e.exportLog(), e.exportLog().contains("头一次在这套系统里找厂商自己的触感：有，4 个名字"));
    // 一加的：不找、不记、不等
    SystemImport o = new SystemImport(dir.newFolder("o"));
    assertNull(MakerBuzz.line(o, RomSamples.oplusReport(RomSamples.oplusOta()).slot(), new java.util.ArrayList<>(), x -> { throw new AssertionError(x); }));
    assertEquals("", ls(o.dir));
  }

  /** 头一次补找没在几秒里找完：不再等，让它到后台慢慢找 */
  @Test public void aLongSearchMovesOutOfTheWay() throws Exception {
    File log = new File(dir.newFolder("f"), "boot.txt");  // 没有人往里写的管道：读到它就一直停在那里
    assertEquals(0, new ProcessBuilder("mkfifo", log.getPath()).start().waitFor());
    SystemImport o = new SystemImport(dir.newFolder("o"));
    java.util.List<String> said = new java.util.ArrayList<>();
    assertNull(MakerBuzz.line(o, RomSamples.standardReport(RomSamples.standardOta()).slot(), java.util.Collections.singletonList(log), said::add));
    assertTrue(said.toString(), said.get(0).contains("还没找完，下次开机再用"));
    Thread t = Thread.getAllStackTraces().keySet().stream().filter(x -> x.getName().equals("maker-buzz")).findFirst().get();
    assertEquals(Thread.MIN_PRIORITY, t.getPriority());
    new java.io.FileOutputStream(log).close();
    t.join(5000);
    assertFalse(t.isAlive());
    assertTrue(com.xycs.vmbench.rom.HapFiles.read(o.dir).whole);
  }

  /** 开着机时从系统日志里学到的：记下来，说一声；同一个不说第二遍；虚拟机没答就下次 */
  @Test public void namesLearnedWhileRunning() throws Exception {
    File d = dir.newFolder("l");
    java.util.List<String> said = new java.util.ArrayList<>();
    MakerBuzz.Shell sh = (x, ms) -> new GuestShell.Res(0, "/vendor/etc/awa/10_back.he\n/vendor/etc/awa/5_x.he\n".getBytes(StandardCharsets.UTF_8), new byte[0]);
    for (int i = 0; i < 2; i++) MakerBuzz.learn(d, sh, said::add);
    MakerBuzz.learn(d, (x, ms) -> { throw new java.io.IOException("忙"); }, said::add);
    assertEquals("[厂商自己的触感又认识了 1 个：5_x]", said.toString());
    assertTrue(com.xycs.vmbench.rom.HapFiles.read(d).line().contains("5_x"));
  }

  private List<String> bootsInSameAddressMode(VmConfig c) throws Exception {
    e.setRunMode(1);
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...");
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    return Arrays.asList(read("boots").trim().split(" "));
  }

  /** 按手机余量归还内存：打开了，同址模式的厂商系统开机就带上，文件是空的、等着写，上次的回答不能留着 */
  @Test public void memFlowFromTheFirstSecond() throws Exception {
    stock();
    VmConfig c = vm(install());
    e.boost.set(MakerBoost.FLOW);
    e.setMemCap(false);
    File ctl = MemFlow.file(c.dir), old = new File(ctl.getPath() + ".out");
    Files.write(old.toPath(), MemPlanTest.ANSWER.getBytes(StandardCharsets.UTF_8));
    List<String> cmd = bootsInSameAddressMode(c);
    assertTrue(cmd.toString(), cmd.containsAll(MemFlow.args(ctl)) && cmd.containsAll(MakerBoost.args(MakerBoost.FLOW)));
    assertFalse("压缩内存是再上一档，压缩数据的缓存不动", cmd.toString().contains("zram") || cmd.toString().contains("um_erofs_cache"));
    assertTrue(e.exportLog(), e.exportLog().contains(MakerBoost.TAG + "第 4 档（cohost_pin=1 binder.wake_here=1 um_file_order=4，加上随时归还）"));
    e.boost.set(0);  // 滑动测试记的是这次开机带的
    assertTrue(e.bootSlide, e.bootSlide.startsWith("同址模式") && e.bootSlide.contains("新加速 第 4 档、厂商系统锁定刷新率 开、厂商系统减负 开、"));
    assertTrue(ctl.isFile() && !old.exists());
    assertFalse("内核没答过话：还是老办法管", e.memFlow.live());
  }

  /** 按手机的余量给内存：默认就带，压缩内存一起；手写的听手写的，安全模式没有 */
  @Test public void theSizeIsThePhonesByDefault() throws Exception {
    stock();
    VmConfig c = vm(install());
    List<String> cmd = bootsInSameAddressMode(c);
    assertTrue(cmd.toString(), cmd.containsAll(MemFlow.args(MemFlow.file(c.dir))) && cmd.contains("um_mem_hold=0") && RunMode.hasKey(cmd, RunMode.ZRAM_ARG));
    assertFalse("别的还在试的没有一起带上", cmd.toString().contains("cohost_pin"));
    assertTrue(e.exportLog(), e.exportLog().contains(MemCap.TITLE + "：给 2048 MB，先用 2048"));
    for (String x : new String[] {"um_mem_hold=-1", "um_mem_hold=x", "cohost=off"}) {
      e.store.prefs().edit().putString("extraArgs", x).commit();
      e.forceStop();
      until(() -> !e.isRunning(c));
      new File(lib, "in").delete();
      new File(lib, "boots").delete();
      cmd = bootsInSameAddressMode(c);
      assertFalse(x + " " + cmd, cmd.toString().contains("um_mem_flow") || cmd.toString().contains("zram"));
    }
  }

  /** 什么都没打开：v162 新加的参数一个也没有，只有交接不原地空转；「少睡多等」开着也是，另外两样照带 */
  @Test public void nothingNewByDefault() throws Exception {
    stock();
    VmConfig c = vm(install());
    e.setAccel(true, Arrays.asList("accelWait"));
    e.setMemCap(false);
    List<String> cmd = bootsInSameAddressMode(c);
    for (String a : Arrays.asList("um_mem_flow", "um_erofs_cache", "zram", "cohost_pin", "wake_here", "um_file_order", "um_compact", "ubd=merge")) assertFalse(cmd.toString(), cmd.toString().contains(a));
    assertTrue(cmd.toString(), cmd.containsAll(Arrays.asList("cohost_park_us=0", "um_idle_poll_us=150", "cohost_prewake=1")) && !cmd.contains("cohost_park_us=150"));
    assertTrue("应用回收内存少停、解压不建映射：一直带", cmd.containsAll(RunMode.GC_ARGS) && cmd.containsAll(RunMode.EROFS_ARGS));
    assertFalse(e.exportLog().contains(MakerBoost.TAG));
    assertFalse(MemFlow.file(c.dir).exists());
  }

  /** 选了第 1 档，连着两次没开到桌面：自动关掉，写进摘要，以后每次开机也说；第三次就不带了 */
  @Test public void twoFailedBootsTurnTheBoostOff() throws Exception {
    stock();
    VmConfig c = vm(install());
    e.store.prefs().edit().putBoolean("topShare", false).putBoolean(Parts.PREF, false).putBoolean(VmEngine.RKP_PREF, false).putBoolean(PhoneVsync.PREF, false).commit();  // 带着它们没开成会自己多开一次
    VmGfx.oneGo = false;
    e.boost.set(1);
    e.setRunMode(1);
    kernel("exit 3");
    for (int i = 1; i <= 3; i++) {
      final int n = i;
      e.start(c);
      until(() -> read("boots").split("\n").length >= n && !e.busy && !e.running());
      String cmd = read("boots").split("\n")[n - 1];
      assertEquals("第 " + n + " 次：" + cmd, n < 3, cmd.contains(" cohost_pin=1 "));
      assertFalse(cmd, cmd.contains("wake_here"));
      assertEquals(n < 2 ? 1 : 0, e.boost.level());
      assertEquals(n >= 2, e.digestNow(c).contains(MakerBoost.TAG + (n == 2 ? MakerBoost.TITLE + "：" : "") + "第 1 档连着 2 次没开好"));
    }
    assertTrue(e.boost.desc(), e.boost.desc().contains("第 1 档连着 2 次没开好（这次没开到桌面），自动关掉了"));
    e.boost.set(2);
    assertFalse(e.boost.desc().contains("自动关掉了"));
  }

  /** SELinux 选了严格、没开成：算严格的，加速不跟着记一次。退回宽容后也没开成的那次照记 */
  @Test public void aStrictFailureIsNotTheBoostsFault() throws Exception {
    stock();
    VmConfig c = vm(install());
    e.store.prefs().edit().putBoolean("topShare", false).putBoolean(Parts.PREF, false).putBoolean(VmEngine.RKP_PREF, false).putBoolean(PhoneVsync.PREF, false).commit();  // 带着它们没开成会自己多开一次
    VmGfx.oneGo = false;
    e.boost.set(1);
    e.setRunMode(1);
    e.setSelinux(c, SelinuxMode.STRICT);
    kernel("case \"$*\" in *vm.selinux=strict*) echo 'init second stage started'; echo 'VMSEL on labels=3'; echo 'VMSEL labels ok=3 bad=0'; echo 'Kernel panic - not syncing: z'; exit 134;; esac; exit 3");
    e.start(c);
    until(() -> read("boots").split("\n").length >= 2 && !e.busy && !e.running());
    String[] b = read("boots").split("\n");
    assertEquals(2, b.length);
    assertTrue(b[0], b[0].contains(" vm.selinux=strict") && b[0].contains(" cohost_pin=1 "));
    assertTrue(b[1], !b[1].contains("vm.selinux") && b[1].contains(" cohost_pin=1 "));
    assertNotNull(e.selinuxRecord(c));
    assertEquals("只有第二次算", 1, e.boost.level());
    assertFalse(e.boost.desc(), e.boost.desc().contains("自动关掉了"));
  }

  /** 减负关了：清单里就没有那两样，导入过的不用重来；同址模式才带治卡顿的几个内核参数，自己写了同名的以它为准 */
  @Test public void theSwitchAndTheUsersOwnArguments() throws Exception {
    stock();
    SystemImport s = install();
    VmConfig c = vm(s);
    e.store.prefs().edit().putBoolean(VmEngine.LEAN_PREF, false).putBoolean(GuestRefresh.PIN_PREF, false).putString("extraArgs", "um_lock_nap_us=0 vm.rom.bg=0 um_gc_pause=0 erofs.bounce=0").commit();
    e.setRunMode(1);
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...");
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    List<String> cmd = Arrays.asList(read("boots").trim().split(" "));
    assertTrue(cmd.toString(), cmd.contains("um_lock_nap_us=0") && !cmd.contains("um_lock_nap_us=100") && cmd.containsAll(Arrays.asList("cohost=all", "cohost_shoot_skip=1", "cohost_spurious_flush=0", "um_stream_task=1", "um_mprot_keep=1", "um_fork_copy=2")) && cmd.contains("vm.rom.bg=0"));
    assertTrue("写了 0 就不再补 1：" + cmd, cmd.contains("erofs.bounce=0") && !cmd.contains("erofs.bounce=1"));
    assertTrue("三样各关各的：" + cmd, cmd.contains("um_gc_pause=0") && !cmd.contains("um_gc_pause=1") && cmd.contains("um_uffd_contig=1") && cmd.contains("um_mremap_lazy=1"));
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    byte[] plan = BootLoader.cpioFile(Arrays.copyOf(rd, new String(rd, StandardCharsets.ISO_8859_1).indexOf("TRAILER!!!", planAt(rd)) + 14 & ~3), "rom/plan");
    assertEquals(s.rom().plan(false), new String(plan, StandardCharsets.UTF_8));
    assertTrue(e.exportLog().contains("厂商系统减负关着"));
    java.util.function.Predicate<Object> radio = x -> e.romFixes(c).stream().anyMatch(f -> f.key.equals("ro.radio.noril"));
    assertTrue(radio.test(0));
    e.store.prefs().edit().putString("extraArgs", "a=1 " + com.xycs.vmbench.rom.RomSlot.BASE_OFF_ARG).commit();
    assertFalse("退回 v187：减负关着就不说", radio.test(0));
    assertTrue(e.refresh.view(true).maker && !e.refresh.view(true).pin);
  }

  /** 打开了「手机空得多时多给」：内存「自动」按手机现在可用的给，界面、日志、命令行是同一个数，停了接着再开也还是它；压缩内存打开了才带参数，大小跟着内存 */
  @Test public void memoryByWhatThePhoneHasLeft() throws Exception {
    stock();
    VmConfig c = vm(install());
    c.memMb = 0;
    c.save();
    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
    mi.totalMem = 15107L << 20;
    shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.app.ActivityManager.class)).setMemoryInfo(mi);
    e.store.proc = dir.newFolder("proc");
    File mem = new File(e.store.proc, "meminfo");
    Files.write(mem.toPath(), "MemTotal: 15469568 kB\nMemFree: 1 kB\nMemAvailable: 9728000 kB\n".getBytes(StandardCharsets.US_ASCII));
    e.setRunMode(1);
    e.store.prefs().edit().putBoolean(RunMode.ZRAM_PREF, true).putBoolean(MemAuto.PREF, true).putBoolean(VmEngine.QUEUES_PREF, true).commit();
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...");
    e.start(c);
    until(() -> read("in").contains("romlog.sh log"));
    List<String> cmd = Arrays.asList(read("boots").trim().split(" "));
    assertTrue(cmd.toString(), cmd.containsAll(Arrays.asList("mem=5632M", "zram.num_devices=1", "vm.zram=2816", "sysctl.vm.swappiness=100")));
    Files.write(mem.toPath(), "MemTotal: 15469568 kB\nMemFree: 1 kB\nMemAvailable: 1945600 kB\n".getBytes(StandardCharsets.US_ASCII));
    assertEquals("开着时界面上还是给的那个数", 5632, e.store.memMb(c));
    assertTrue(e.exportLog(), e.exportLog().contains("内存自动：手机现在可用 9500 MB，给 5632 MB"));
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    assertTrue("同时收广播的减半：打开了才写", new String(rd, StandardCharsets.ISO_8859_1).contains("prop " + "persist.sys.activity_manager_native_boot.bcast_max_running_process_queues=2\n"));
    // 用户要的重启：手机可用的这时很低，还是给原来的
    new File(lib, "boots").delete();
    e.restart();
    until(() -> read("boots").contains("mem="));
    assertTrue(read("boots"), read("boots").contains("mem=5632M "));
    until(() -> e.exportLog().contains("手机现在可用 1900 MB，给 5632 MB（停了接着再开，和上一次一样）"));
    e.forceStop();
    until(() -> !e.busy && !e.running());
    assertEquals(4608, e.store.memMb(c));
  }

  /** 厂商系统和别的一样：自动跟着手机，手动选的照给 */
  @Test public void autoRefreshFollowsThePhone() throws Exception {
    stock();
    RefreshShadow.modes(60, 90, 120);
    VmConfig c = vm(install()), a = e.store.create("原版");
    assertEquals(120, e.refreshView(c).want);
    assertEquals(RefreshRate.text(e.refreshView(a)), RefreshRate.text(e.refreshView(c)));
    e.setRefresh(c, 60);
    assertEquals(60, e.refreshView(c).want);
    assertEquals(120, e.refreshView(a).want);
  }

  /** 毛玻璃的设置：只写一次；用户自己改回来的不动；减负关了把我们关掉的写回去，没关过的不碰 */
  @Test public void theBlurSettingIsWrittenOnce() throws Exception {
    GuestKit k = new GuestKit(null);
    try {
      String b = k.base.getPath();
      k.fake("timeout", "shift\nexec \"$@\"");
      k.fake("getprop", "[ \"$1\" = persist.sys.oplus.anim_level ] && cat " + b + "/level");
      k.fake("settings", "[ -f " + b + "/dead ] && exit 124\ncase $1 in get) cat " + b + "/$3 2>/dev/null || echo null;; put) echo $3=$4 >>" + k.calls + "; echo $4 >" + b + "/$3;; esac");
      k.put("level", "\n");
      assertEquals("一直关着的什么都不碰", "0 ", blur(k));
      k.put("level", "4\n");
      k.put("dead", "");
      assertEquals("系统服务不回话：下次再试", "1 ", blur(k));
      assertTrue(new File(k.base, "dead").delete());
      assertEquals("0 system_material_blur_enable=0 vmbench_blur_set=0", blur(k));
      assertEquals("0 ", blur(k));
      k.put("system_material_blur_enable", "1\n");
      assertEquals("用户自己又打开了", "0 ", blur(k));
      k.put("level", "1\n");
      assertEquals("0 system_material_blur_enable=1 vmbench_blur_set=1", blur(k));
      assertEquals("0 ", blur(k));
      k.put("level", "4\n");
      assertEquals("0 system_material_blur_enable=0 vmbench_blur_set=0", blur(k));
    } finally {
      k.close();
    }
  }

  /** romlog.sh desk：几行数，不碰系统服务；没有的组跳过。文件名要是 diag- 开头，分享时才带得上 */
  @Test public void theDeskLookIsShort() throws Exception {
    GuestKit k = new GuestKit(null);
    try {
      String b = k.base.getPath();
      for (String g : new String[] {"top-app", "background"}) {
        assertTrue(new File(k.base, "cpuset/" + g).mkdirs() && new File(k.base, "cpuctl/" + g).mkdirs());
        k.put("cpuset/" + g + "/cgroup.procs", "1\n2\n3\n");
        k.put("cpuset/" + g + "/cpus", g.equals("top-app") ? "0-7\n" : "0-3\n");
      }
      k.put("cpuctl/background/cpu.shares", "1024\n");
      k.put("cpuctl/background/cpuacct.usage", "99\n");
      k.fake("timeout", "shift\nexec \"$@\"");
      k.fake("getprop", "[ $1 = persist.sys.oplus.anim_level ] && echo 4");
      // 真日志的格式：厂商自己的名单每次开机都停一批，系统服务重启过又打一遍；没停的只有一行 is system app
      StringBuilder log = new StringBuilder("cat <<'E'\n");
      for (int pid : new int[] {838, 4387}) for (String[] x : new String[][] {{"com.facebook.system", "/product/priv-app/Facebook-installer/Facebook-installer.apk"},
          {"com.google.android.networkstack.overlay", "/system_ext/overlay/NetworkStackOverlayCHN.apk"}, {"com.oplus.nas", "/system_ext/app/Nas/Nas.apk"}, {"com.qualcomm.location.extra", "/x.apk"}, {"com.oplus.olc", "/system_ext/app/OLC/OLC.apk"}})
        log.append("12-26 19:55:58.675   ").append(pid).append("   936 W OplusAppConfigManager: package ").append(x[0]).append(" locate ").append(x[1]).append(" ignored.\n");
      log.append("12-26 19:55:58.700   838   936 D OplusAppConfigManager: package com.oplus.cosa is system app\nE");
      k.fake("logcat", log.toString());
      for (String no : new String[] {"dumpsys", "service", "kill", "ps", "debuggerd"}) k.fake(no, "echo " + no + " >>" + k.calls);
      File src = new File("src/main/assets/romlog.sh");
      String sh = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
      assertTrue(sh.contains("/mnt/vendor/vmlog/romlog"));
      // 名单从虚拟机里那份文件读：路径要和清单里放的是同一个
      String apps = "/mnt/vendor/my_company/etc/config/com.vm.apps.xml", xml = null;
      assertTrue(sh.contains("a=" + apps + " "));
      stock();
      for (String x : install().rom().plan(true).split("\n")) if (x.startsWith("file " + apps + " ")) xml = x.substring(x.indexOf('<'));
      k.put("apps.xml", xml + "\n");
      k.fake("pidof", "exit 1");
      k.fake("sleep", "exit 0");
      k.put("r.sh", sh.replace("/mnt/vendor/vmlog/romlog", b).replace("/dev/cpu", b + "/cpu").replace(apps, b + "/apps.xml").replace("C=/mnt/vendor/my_company\n", "C=" + b + "\n"));
      String o = desk(k);
      assertTrue(o, o.contains("\ntop-app 进程 3 核 0-7 shares - 用了 - 纳秒\nbackground 进程 3 核 0-3 shares 1024 用了 99 纳秒\n== 减负\npersist.sys.oplus.anim_level=4\n"));
      assertTrue(o, o.contains("\n停掉的包：我们的 2/16，厂商自己的 2；没看到 org.codeaurora.ims ") && o.contains(" com.qualcomm.location ") && o.contains("com.qualcomm.qti.workloadclassifier\n== "));
      assertTrue(o, o.contains("\nro.soc.model=（开完机后应该是 vsoc_arm6x），webview_zygote 进程 没有\n") && o.endsWith("== 界面线程排队（隔 10 秒读两次）\n== 完\n"));
      // 没放进去：不能把厂商自己停的说成我们的
      assertTrue(new File(k.base, "apps.xml").delete());
      o = desk(k);
      assertTrue(o, o.contains("\n没有 " + b + "/apps.xml：减负关着，或者没放进去\n停掉的包：我们的 0/0，厂商自己的 4\n== "));
      assertTrue(o, o.contains("\n厂商写死的联网检测地址：停掉了\n"));
      k.fake("logcat", "");
      o = desk(k);
      assertTrue(o, o.contains("\n厂商写死的联网检测地址：没看到停掉\n"));
      assertTrue(o, o.contains("\n停掉的包：我们的 0/0，厂商自己的 0\n== "));
      // 标准布局：本来就没有这几样，不能说成没放进去、没停掉
      k.put("r.sh", new String(Files.readAllBytes(new File(k.base, "r.sh").toPath()), StandardCharsets.UTF_8).replace("C=" + b + "\n", "C=" + b + "/none\n"));
      k.fake("getprop", "[ $1 = ro.radio.noril ] && echo true");
      o = desk(k);
      assertTrue(o, o.contains("\n== 减负\nro.radio.noril=true\nwatermark_scale_factor=") && o.contains("\n不是一加的布局：没有停包名单，") && o.endsWith("\n== 完\n"));
      for (String no : new String[] {"停掉的包", "没有 " + b, "没看到停掉", "persist.sys.oplus"}) assertFalse(o, o.contains(no));
      assertEquals("", k.calls());
    } finally {
      k.close();
    }
  }

  /** 界面线程「能跑却在等核」：两次之差，毫秒；数比 32 位大（那边的 sh 只会 32 位）；中途没了的、读不到的跳过 */
  @Test public void howLongTheScreenThreadsQueue() throws Exception {
    GuestKit k = new GuestKit(null);
    try {
      String b = k.base.getPath();
      String sh = new String(Files.readAllBytes(new File("src/main/assets/romlog.sh").toPath()), StandardCharsets.UTF_8);
      assertEquals(2, sh.split("/proc/\\$p/task", -1).length);
      k.put("r.sh", sh.replace("/mnt/vendor/vmlog/romlog", b).replace("/dev/cpu", b + "/cpu").replace("/proc/$p/task", b + "/proc/$p/task"));
      k.fake("timeout", "shift\nexec \"$@\"");
      k.fake("logcat", "exit 0");
      k.fake("pidof", "case $1 in com.android.launcher) echo 900 901;; surfaceflinger) echo 500;; webview_zygote) echo 77;; *) exit 1;; esac");
      String[][] t = {{"900/900", "ndroid.launcher", "123456789012 9876543210 5"}, {"900/950", "RenderThread", "999999 1000000 5"}, {"900/951", "binder:900_1", "9 9 9"},
          {"900/952", "RenderThread", "5000000 5000000 5"}, {"500/500", "surfaceflinger", "0 0 0"}, {"500/510", "RenderEngine", "7000000000 1 1"}};
      StringBuilder next = new StringBuilder("echo $1 >" + b + "/slept\n");
      String[] then = {"125956789012 11076543210 9", "41000000 2000000 9", "9 9 9", null, "3000000 0 9", "7001000000 9000001 9"};
      for (int i = 0; i < t.length; i++) {
        String[] x = t[i][0].split("/");
        File d = new File(k.base, "proc/" + x[0] + "/task/" + x[1]);
        assertTrue(d.mkdirs());
        Files.write(new File(d, "comm").toPath(), (t[i][1] + "\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(d, "schedstat").toPath(), (t[i][2] + "\n").getBytes(StandardCharsets.UTF_8));
        next.append(then[i] == null ? "rm -r " + d : "echo '" + then[i] + "' >" + d + "/schedstat").append('\n');
      }
      k.fake("sleep", next.toString());
      String o = desk(k).replaceAll("：[0-9]+ 毫秒里", "：T 毫秒里");
      assertTrue(o, o.endsWith("== 界面线程排队（隔 10 秒读两次）\n"
          + "排队 com.android.launcher 主线程：T 毫秒里在跑 2500，能跑却在等核 1200\n"
          + "排队 com.android.launcher RenderThread：T 毫秒里在跑 41，能跑却在等核 1\n"
          + "排队 surfaceflinger 主线程：T 毫秒里在跑 3，能跑却在等核 0\n"
          + "排队 surfaceflinger RenderEngine：T 毫秒里在跑 1，能跑却在等核 9\n== 完\n"));
      assertTrue(o, o.contains("webview_zygote 进程 77\n"));
      // 摘要里只带「排队」那几行
      File desk = new File(k.base, "diag-desk.txt");
      String q = RomLog.queue(desk);
      assertTrue(q, q.startsWith("==厂商系统：界面线程等核==\ncom.android.launcher 主线程：") && q.split("\n").length == 5 && q.endsWith("能跑却在等核 9\n"));
      assertEquals("", RomLog.queue(new File(k.base, "none")));
      k.put("many", String.join("", java.util.Collections.nCopies(1000, "排队 " + String.join("", java.util.Collections.nCopies(50, "长长长长长长")) + "\n")));
      assertTrue(RomLog.queue(new File(k.base, "many")).length() < 1500);
      assertEquals("10\n", new String(Files.readAllBytes(new File(k.base, "slept").toPath()), StandardCharsets.UTF_8));
      assertFalse(new File(k.base, ".sched").exists() || new File(k.base, ".sched2").exists());
    } finally {
      k.close();
    }
  }

  private static String desk(GuestKit k) throws Exception {
    // 手机上是 mksh，电脑上有就用它
    ProcessBuilder p = new ProcessBuilder(new File("/usr/bin/mksh").exists() ? "mksh" : "sh", k.base + "/r.sh", "desk");
    p.environment().put("PATH", k.bin + ":" + System.getenv("PATH"));
    assertEquals(0, p.start().waitFor());
    return new String(Files.readAllBytes(new File(k.base, "diag-desk.txt").toPath()), StandardCharsets.UTF_8);
  }

  /** 退出码和写了哪几条 */
  private static String blur(GuestKit k) throws Exception {
    k.calls.delete();
    ProcessBuilder p = new ProcessBuilder("sh", "-c", VmEngine.MAKER_BLUR);
    p.environment().put("PATH", k.bin + ":" + System.getenv("PATH"));
    int rc = p.start().waitFor();
    return rc + " " + k.calls().trim().replace('\n', ' ');
  }

  /** 别的系统开机：没有清单，没有这些参数，也不收日志 */
  @Test public void otherSystemsBootAsBefore() throws Exception {
    stock();
    VmConfig c = e.store.create("原版");
    c.net = false;
    c.root = VmConfig.ROOT_NONE;
    c.save();
    kernel("exec cat >" + lib + "/in", "init: starting service 'console'...", "init second stage started");
    e.start(c);
    until(() -> e.stage == 2);
    byte[] rd = Files.readAllBytes(new File(lib, "rd").toPath());
    assertEquals(-1, planAt(rd));
    String cmd = read("boots");
    for (String a : new String[] {"androidboot.lcd_density", "skip_dex2oat", "oplus", "loglevel=8", "vndksrc"}) assertFalse(a, cmd.contains(a));
    assertFalse(read("in").contains("romlog"));
    assertFalse(new File(e.shareDir(), "romlog").exists());
  }

  /** 开不成：不自动换方式再开；系统日志搬进这台自己的目录，分享的完整日志里带着 */
  @Test public void aFailedBootStopsAndKeepsItsLog() throws Exception {
    stock();
    VmConfig c = vm(install());
    kernel("echo SYSLOG-NEW >" + e.shareDir() + "/romlog/boot.txt; echo SYSLOG-OLD >" + e.shareDir() + "/romlog/boot.txt.1; echo LOOK >" + e.shareDir()
        + "/romlog/diag-180s.txt; exit 1", "init: starting service 'console'...");
    e.start(c);
    until(() -> !e.busy && !e.running() && read("boots").length() > 0 && RomLog.kept(c.dir).exists());
    Thread.sleep(200);
    shadowOf(Looper.getMainLooper()).idle();
    assertEquals("只开了一次", 1, read("boots").trim().split("\n").length);
    assertFalse(e.retrying());
    assertTrue(e.status, e.status.contains("厂商的系统还在试") && !e.status.contains("测试开的机"));
    BootDoctor.Memory bad = e.recovery(c);
    assertEquals("App 重开以后也说得出为什么", BootDoctor.Memory.FAILED, bad.state);
    assertTrue(bad.way().isEmpty());
    assertFalse(new File(e.shareDir(), "romlog").exists());
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    e.writeFullLog(c, o);
    String t = o.toString("UTF-8");
    assertTrue(t, t.contains("LOOK") && t.indexOf("SYSLOG-OLD") > 0 && t.indexOf("SYSLOG-OLD") < t.indexOf("SYSLOG-NEW"));
  }

  @Test public void theVmCannotStartWhileImporting() throws Exception {
    stock();
    VmConfig c = vm(install());
    kernel("exit 1");
    gate = new CountDownLatch(1);
    assertNull(m.start(rep));
    assertTrue(e.cannotStart(c).startsWith("正在导入厂商系统"));
    gate.countDown();
    until(() -> !m.active);
    assertNull(e.cannotStart(c));
  }

  // ---- RomLog ----

  private RomLog log() {
    return new RomLog(e.shareDir());
  }

  private static void put(File f, String s) throws IOException {
    StoreFixture.put(f, s.getBytes(StandardCharsets.UTF_8));
  }

  /** 共享目录要挂在 vold 不会卸的地方；上次收完留下的 stop 不能让下一次不收；控制台再起来一次也只有一份在收 */
  @Test public void collectsOnEveryBoot() throws Exception {
    for (String s : new String[] {RomLog.command("log"), RomLog.stopCommand()}) assertTrue(s, s.contains("/mnt/vendor/vmlog/romlog/") && !s.contains("/mnt/vmshare"));
    File d = dir.newFolder("romlog"), bin = dir.newFolder("bin"), cat = new File(bin, "logcat");
    put(cat, "#!/bin/sh\ncase \"$*\" in *\"-b all\"*) echo run >>" + d + "/runs; touch " + d + "/stop;; esac\n");  // 数进程的那一份（starts）不算
    assertTrue(cat.setExecutable(true));
    String sh = new String(Files.readAllBytes(new File("src/main/assets/" + RomLog.ASSET).toPath()), StandardCharsets.UTF_8);
    assertTrue(sh.contains("D=/mnt/vendor/vmlog/romlog\n") && sh.contains(" /dev/.romlog "));
    File lock = new File(dir.getRoot(), "lock"), f = new File(d, RomLog.ASSET);
    put(f, sh.replace("D=/mnt/vendor/vmlog/romlog", "D=" + d).replace("/dev/.romlog", lock.getPath()));
    put(new File(d, "stop"), "");
    for (int i = 0; i < 3; i++) {
      if (i == 2) assertTrue(lock.delete());  // 重启了：/dev 是新的
      ProcessBuilder p = new ProcessBuilder("sh", f.getPath(), "log");
      p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
      assertEquals(0, p.start().waitFor());
      assertEquals(i < 2 ? 1 : 2, Files.readAllLines(new File(d, "runs").toPath()).size());
    }
  }

  /** 看卡在哪：系统服务的线程写在 /data/anr 新出来的那个文件里，旧的不能拿来充数；没有系统服务也要收完 */
  @Test public void looksWhereItIsStuck() throws Exception {
    File d = dir.newFolder("romlog"), bin = dir.newFolder("bin"), anr = dir.newFolder("anr");
    put(new File(anr, "trace_00"), "OLD\n");
    File srv = new File(bin, "server"), up = new File(dir.getRoot(), "up");
    put(srv, "#!/bin/bash\ntrap 'printf \"\\\"main\\\" prio=5 tid=1 Blocked\\n  | group=x\\n  at a.B.c(B.java:1)\\n\" >" + anr + "/trace_01; exit 0' QUIT\necho $$ >" + up + ".new\nmv " + up + ".new " + up + "\nwhile :; do sleep 0.1; done\n");
    Process ps = new ProcessBuilder("bash", srv.getPath()).start();
    try {
      until(up::exists);
      put(new File(bin, "pidof"), "#!/bin/sh\n[ $1 = system_server ] && [ ! -e " + dir.getRoot() + "/gone ] && cat " + up + "\n[ $1 = surfaceflinger ] && echo 77\nexit 0\n");
      put(new File(bin, "debuggerd"), "#!/bin/sh\necho SF $1 $2\n");
      put(new File(bin, "getprop"), "#!/bin/sh\necho v-$1\n");
      put(new File(bin, "logcat"), "#!/bin/sh\ncase \"$*\" in *events*) echo '12-26 14:56:51.832  1  1 I am_crash: [1,2,com.x]'; echo '12-26 14:56:51.832  1  1 I other: x';; esac\n");
      for (String t : new String[] {"dumpsys", "settings", "top"}) put(new File(bin, t), "#!/bin/sh\necho t-$1-$2-$3\n");
      for (File f : bin.listFiles()) assertTrue(f.setExecutable(true));
      String sh = new String(Files.readAllBytes(new File("src/main/assets/" + RomLog.ASSET).toPath()), StandardCharsets.UTF_8);
      File f = new File(d, RomLog.ASSET);
      put(f, sh.replace("D=/mnt/vendor/vmlog/romlog", "D=" + d).replace("/data/anr", anr.getPath()).replace("/dev/.romlog-anr-$2", dir.getRoot() + "/seen"));
      for (int i = 0; i < 2; i++) {
        ProcessBuilder p = new ProcessBuilder("sh", f.getPath(), "diag", "n" + i);
        p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        assertEquals(0, p.start().waitFor());
        put(new File(dir.getRoot(), "gone"), "");
      }
    } finally {
      ps.destroyForcibly();
    }
    String a = new String(Files.readAllBytes(new File(d, "diag-n0.txt").toPath()), StandardCharsets.UTF_8);
    assertTrue(a, a.contains("media.settings.xml=v-media.settings.xml\n") && a.contains("am_crash: [1,2,com.x]") && !a.contains("I other") && a.endsWith("== 完\n"));
    assertTrue(a, a.contains("global device_provisioned=t-get-global-device_provisioned\n"));
    // 系统服务卡死时别的命令个个等到超时，所以线程要先收
    String sh = new String(Files.readAllBytes(new File("src/main/assets/" + RomLog.ASSET).toPath()), StandardCharsets.UTF_8);
    assertTrue(sh.indexOf("kill -3") < sh.indexOf("dumpsys window") && sh.indexOf("debuggerd -b") < sh.indexOf("dumpsys window"));
    assertEquals("== 系统服务的线程\n\"main\" prio=5 tid=1 Blocked\n  at a.B.c(B.java:1)\n== 画面合成的线程\nSF -b 77\n== 完\n",
        threads(d, 0));
    assertEquals("== 系统服务的线程\n没有 system_server\n== 画面合成的线程\nSF -b 77\n== 完\n",
        threads(d, 1));
  }

  private static String threads(File d, int i) throws IOException {
    return new String(Files.readAllBytes(new File(d, "diag-n" + i + "-threads.txt").toPath()), StandardCharsets.UTF_8).replaceFirst("（[0-9.]+ 秒）", "");
  }

  private String shared(VmConfig c) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    log().write(c, o);
    return o.toString("UTF-8");
  }

  /** App 被手机杀掉时日志还在共享目录里：分享得到；别的一台开机前搬回它自己那里，那一台看不到 */
  @Test public void aLogLeftBehindGoesHome() throws Exception {
    VmConfig a = e.store.create("甲"), b = e.store.create("乙");
    log().begin(RuntimeEnvironment.getApplication(), a.id);
    File d = new File(e.shareDir(), "romlog");
    put(new File(d, "boot.txt"), "FIRST");
    assertTrue(shared(a).contains("FIRST"));
    assertEquals("", shared(b));
    log().settle(e.store);
    assertFalse(d.exists());
    assertTrue(shared(a).contains("FIRST"));
    // 再开一次：换掉上一次的
    log().begin(RuntimeEnvironment.getApplication(), a.id);
    put(new File(d, "boot.txt"), "SECOND");
    log().settle(e.store);
    assertTrue(shared(a).contains("SECOND") && !shared(a).contains("FIRST"));
    // 那台删了：不留
    log().begin(RuntimeEnvironment.getApplication(), "vm999");
    log().settle(e.store);
    assertFalse(d.exists());
  }

  /** 太长时留开头和最后，切在文件中间也不能多也不能少 */
  @Test public void longLogsKeepBothEnds() throws Exception {
    VmConfig a = e.store.create("甲");
    File d = RomLog.kept(a.dir);
    int n = 4 << 20;
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    for (int i = 4; i >= 0; i--) {
      byte[] b = new byte[n];
      for (int k = 0; k < n; k++) b[k] = (byte) ('a' + (k / 97 + i * 5) % 26);
      StoreFixture.put(new File(d, "boot.txt" + (i == 0 ? "" : "." + i)), b);
      all.write(b);
    }
    String t = shared(a), w = all.toString("UTF-8");
    int at = t.indexOf("==\n") + 3, cut = t.indexOf("\n……中间略去"), on = t.indexOf("……\n", cut + 3) + 3;
    assertEquals(w.substring(0, (int) RomLog.HEAD), t.substring(at, cut));
    assertEquals(w.substring(w.length() - (int) RomLog.TAIL), t.substring(on));
  }

  /** 一个线程刷了八兆：先去掉刷屏的再量长短，前后两头的都还在，不用从中间切 */
  @Test public void aFloodDoesNotPushTheRestOut() throws Exception {
    VmConfig a = e.store.create("甲");
    StringBuilder b = new StringBuilder("12-27 16:55:24.000   829  1501 I Wifi: BEFORE\n");
    while (b.length() < RomLog.HEAD + RomLog.TAIL + (2 << 20)) b.append("12-27 16:55:25.123  5762  7471 I TapHttp.:  RetryAndFollowUpInterceptor isEventListenerStub:true\n");
    put(new File(RomLog.kept(a.dir), "boot.txt"), b + "12-27 16:55:26.000   829  1501 I Wifi: AFTER\n");
    String t = shared(a);
    assertTrue(t.substring(0, 300), t.contains("，同一个线程一秒里重复 50 遍以上的略去 ") && t.contains("BEFORE") && t.contains("AFTER") && !t.contains("中间略去"));
    assertTrue("" + t.length(), t.length() < 10_000);
  }
}
