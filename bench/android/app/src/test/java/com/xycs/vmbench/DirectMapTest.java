package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import com.xycs.vmbench.rom.DirectBuild;
import com.xycs.vmbench.rom.DirectStore;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.tukaani.xz.XZInputStream;

/** 「系统文件直接映射」在引擎里：什么时候建、开机带不带、出错退回老路、删系统。内核是一段脚本，把命令行记下来 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DirectMapTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib, image;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    image = new File(StoreFixture.files(), "android14");
    assertTrue(image.isDirectory() || image.mkdirs());
    res("direct-system.img.xz", new File(image, "system.img"));
    res("direct-vendor.img.xz", new File(image, "vendor.img"));
    for (String p : new String[] {"product.img", "system_ext.img", "system_dlkm.img"}) res("erofs.img.xz", new File(image, p));
    new File(image, "READY").createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "directlib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    kernelIs("exit 0");
    open();
    c = store.create("主力机");
    e.setRunMode(1);
  }

  @After public void tearDown() throws Exception {
    e.direct.stopAndWait();
    done();
  }

  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    if (c != null) c = store.find(c.id);
  }

  private static void res(String name, File to) throws Exception {
    try (InputStream i = new XZInputStream(DirectMapTest.class.getResourceAsStream("/rom/" + name))) {
      Files.copy(i, to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private void kernelIs(String body) throws Exception {
    raw(DESK + body);
  }

  /** 不到桌面的 */
  private void raw(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private static final String DESK = "echo sys.boot_completed=1; ";

  private void done() throws Exception {
    for (int i = 0; i < 2000 && e.direct.active(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertFalse("后台的活没有做完", e.direct.active());
  }

  private String boot() throws Exception {
    done();
    new File(lib, "boots").delete();
    org.junit.Assert.assertNull(e.cannotStart(c));
    e.start(c);
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 30; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.busy || e.running() ? 0 : quiet + 1;
    }
    done();
    assertTrue(e.status + e.lines(), new File(lib, "boots").exists());
    return " " + new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8).trim().split("\n")[0] + " ";
  }

  /** 每一次开机的命令行，自动再开的也算 */
  private String[] boots() throws Exception {
    return new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
  }

  private File bin() {
    return new File(image, DirectStore.FILE);
  }

  private void on(int m) throws Exception {
    e.direct.setMode(m);
    done();
  }

  @Test public void offMeansNothingChanges() throws Exception {
    e.direct.poke();
    done();
    String b = boot();
    assertFalse(b, b.contains("um_direct"));
    assertFalse(bin().exists());
    assertFalse(log(), log().contains(RunMode.DIRECT_TITLE));
    assertFalse(e.digestNow(c).contains(RunMode.DIRECT_TITLE));
    assertEquals("", e.direct.status());
  }

  @Test public void turningItOnPreparesTheOneInUse() throws Exception {
    SystemImport g = StoreFixture.gsi(store, "没人用的");
    on(1);
    assertTrue(bin().exists());
    assertEquals("没有虚拟手机在用的不建", "INFO system.img", StoreFixture.ls(g.dir));
    assertTrue(e.direct.status(), e.direct.status().startsWith("准备好了，占 "));
    assertTrue("算在系统占的空间里", store.image.usedBytes() > e.direct.bytes() && e.direct.bytes() > 2_000_000);
    String b = boot();
    assertTrue(b, b.contains(" um_direct=1 ") && b.contains(" um_direct_store=" + bin().getPath() + " "));
    assertTrue(log(), log().contains(RunMode.DIRECT_TITLE + "：um_direct=1；15 个文件"));
    on(2);
    assertTrue(boot().contains(" um_direct=2 "));
    on(0);
    b = boot();
    assertFalse(b, b.contains("um_direct"));
    assertTrue("关了还留着，界面上能删", e.direct.status().startsWith("已经准备好的 "));
    e.direct.deleteAll();
    assertEquals(0, e.direct.bytes());
    assertEquals("READY product.img system.img system_dlkm.img system_ext.img vendor.img", StoreFixture.ls(image));
  }

  @Test public void onlyInTheFastModeAndTypedOnesWin() throws Exception {
    on(1);
    e.setRunMode(0);
    String b = boot();
    assertFalse(b, b.contains("um_direct"));
    assertTrue(log(), log().contains("这次没用上：不是同址模式"));
    e.setRunMode(1);
    store.prefs().edit().putString("extraArgs", "um_direct=0").commit();
    b = boot();
    assertTrue(b, b.contains(" um_direct=0 ") && b.indexOf("um_direct=") == b.lastIndexOf("um_direct="));
  }

  @Test public void aChangedImageIsNotUsedAndThenRedone() throws Exception {
    on(1);
    byte[] old = Files.readAllBytes(bin().toPath());
    try (RandomAccessFile r = new RandomAccessFile(new File(image, "system.img"), "rw")) {
      r.seek(1024 + 70);  // 超级块里的卷名：别的都不动
      r.write('x');
    }
    String b = boot();
    assertFalse(b, b.contains("um_direct"));
    assertTrue(log(), log().contains("这次没用上：准备好的那份不能用（系统镜像换过或改过），关机后重做"));
    assertFalse("关机后自己重做了", Arrays.equals(old, Files.readAllBytes(bin().toPath())));
    assertTrue(boot().contains(" um_direct=1 "));
  }

  @Test public void aBadOneIsThrownAwayByTheCheck() throws Exception {
    on(1);
    String id = DirectStore.state(image, e.direct.target(c).disks).store.id();
    assertTrue(bin().setWritable(true));
    try (RandomAccessFile r = new RandomAccessFile(bin(), "rw")) {
      r.seek(r.length() - 4096);
      int v = r.read();
      r.seek(r.length() - 4096);
      r.write(v ^ 1);
    }
    e.direct.poke();  // 刚查过，还不到时候
    done();
    assertEquals(id, DirectStore.state(image, e.direct.target(c).disks).store.id());
    kernelIs("echo 'um_direct: system: crc, inode 9 page 7: this file is read the old way'; exit 0");  // 内核说不对：关机后从头查
    boot();
    assertFalse(id.equals(DirectStore.state(image, e.direct.target(c).disks).store.id()));
    kernelIs("exit 0");
    assertTrue(boot().contains(" um_direct=1 "));
  }

  @Test public void noRoomMeansTheOldWay() throws Exception {
    StoreFixture.space(1L << 30);
    on(1);
    assertFalse(bin().exists());
    assertTrue(e.direct.status(), e.direct.status().contains("没做成：存储余量不够"));
    String b = boot();
    assertFalse(b, b.contains("um_direct"));
    assertTrue(log(), log().contains("这次没用上：还没准备好"));
    StoreFixture.space(100L << 30);
    e.direct.poke();
    done();
    assertFalse("不反复试", bin().exists());
    on(1);
    assertTrue("再打开一次就再试", bin().exists());
  }

  @Test public void itStaysOutOfTheWay() throws Exception {
    e.job = "复制";
    on(1);
    assertFalse("有别的活就不做", bin().exists());
    assertTrue(e.direct.status(), e.direct.status().contains("等手上别的事做完再做"));
    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(25));  // 刚打开 App 时排的那次过去了
    assertFalse(e.direct.active() || bin().exists());
    e.job = null;
    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(61));  // 没人再叫它，自己过一会儿看
    done();
    assertTrue(bin().exists());
    // 开着机不做：脚本跑的时候叫它，也没有动静
    DirectStore.delete(image);
    kernelIs("sleep 1; exit 0");
    e.start(c);
    for (int i = 0; i < 500 && !e.running(); i++) Thread.sleep(5);
    e.direct.poke();
    assertFalse(e.direct.active());
    assertFalse(bin().exists());
    for (int i = 0; i < 1000 && (e.running() || e.busy); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    for (int i = 0; i < 1000 && !bin().exists(); i++) Thread.sleep(5);
    assertTrue("关机以后补上", bin().exists());
  }

  @Test public void switchingBackAndForthStillGetsItDone() throws Exception {
    for (int i = 0; i < 5; i++) {
      e.direct.setMode(1);
      Thread.sleep(i * 15);
      e.direct.setMode(0);
    }
    assertEquals("", StoreFixture.ls(image).replaceAll("(READY|\\w+\\.img) ?|direct\\.(tmp\\S*|bin|txt) ?", ""));
    on(1);
    assertTrue(e.direct.status(), DirectStore.state(image, e.direct.target(c).disks).store != null);
    assertFalse(StoreFixture.ls(image), StoreFixture.ls(image).contains("tmp"));
  }

  @Test public void leftoversGoWhenTheAppStarts() throws Exception {
    File t = new File(image, DirectStore.TMP);
    StoreFixture.put(t, new byte[100]);
    SystemImport g = StoreFixture.gsi(store, "A");
    StoreFixture.put(new File(g.dir, DirectStore.TMP + ".3"), new byte[100]);
    open();
    assertFalse(t.exists());
    assertEquals("INFO system.img", StoreFixture.ls(g.dir));
  }

  @Test public void deletingASystemTakesItAlong() throws Exception {
    SystemImport g = StoreFixture.gsi(store, "A");
    res("direct-system.img.xz", g.system());
    c.system = VmConfig.gsi(g.id());
    c.save();
    on(1);
    assertTrue(e.direct.status() + e.lines(), new File(g.dir, DirectStore.FILE).exists());
    assertTrue(VmStore.usedBytes(g.dir) > 2_000_000);
    store.deleteGsi(g.id());
    assertEquals("INFO", StoreFixture.ls(g.dir));
  }

  /** 原版系统：连着两次没到桌面就关掉，只怪它，加速还带着；关掉了要写出来，用户再打开就从头数 */
  @Test public void twoBadBootsTurnOnlyItOff() throws Exception {
    on(2);
    store.prefs().edit().putBoolean("accelSvc", true).commit();
    raw("case \"$*\" in *um_direct=*) exit 3;; esac; " + DESK + "exit 0");
    boot();
    String[] b = boots();
    assertEquals(3, b.length);
    for (int i = 0; i < 3; i++) {
      assertEquals(b[i], i < 2, b[i].contains(" um_direct=2 "));
      assertTrue(b[i], b[i].contains(" cohost_svc=1"));
    }
    assertEquals(0, e.direct.mode());
    assertTrue(store.prefs().getBoolean("accelSvc", false));
    String why = "「数据和程序」连着 2 次没开好（这次没开到桌面），自动关掉了，不确定是不是它的错。可以再打开试，先选「只映射数据」";
    assertTrue(e.direct.status(), e.direct.status().startsWith(why) && e.direct.status().contains("还留着"));
    boot();
    assertTrue(log(), log().contains(RunMode.DIRECT_TITLE + "：关着，" + why));
    assertTrue(e.digestNow(c), e.digestNow(c).contains(why));
    assertNull("不是换了方式才能开，是它关掉了", e.recoveryWay(c));

    kernelIs("exit 0");
    on(1);  // 自动恢复记着「不带它」的，也放开
    assertFalse(e.direct.status(), e.direct.status().contains("自动关掉"));
    assertTrue(boot().contains(" um_direct=1 "));
    assertEquals(1, boots().length);
  }

  /** 不算它的：手机杀的、内核一开头就没用它的；到过桌面就从头数 */
  @Test public void whatIsNotItsFault() throws Exception {
    on(1);
    store.prefs().edit().putString("extraArgs", "").commit();
    e.setRunMode(1);
    raw("kill -9 $$");
    for (int i = 0; i < 3; i++) boot();
    assertEquals(1, e.direct.mode());
    raw("echo 'um_direct: off: the store is newer than this kernel'; exit 3");
    for (int i = 0; i < 2; i++) boot();
    assertEquals(1, e.direct.mode());
    assertTrue(e.direct.last(), e.direct.last().equals("上次开机没用上：自动恢复这次没带它") || e.direct.last().contains("the store is newer"));
    e.recoveryForget(c);
    kernelIs("echo 'um_direct: off: no window'; exit 0");
    boot();
    assertEquals("上次开机内核没用它：no window", e.direct.last());
    assertTrue(e.direct.slideNote(), e.direct.slideNote().endsWith("系统文件直接映射 只映射数据（内核没用上）"));
    for (int i = 0; i < 4; i++) {
      BadBoots x = new BadBoots(store.prefs(), RunMode.DIRECT_PREF);
      x.begin(1);
      if (i % 2 == 1) x.reached();
      assertNull(x.ended(i % 2 == 1, i % 2 == 1, i % 2 == 0, false));
    }
  }

  /** 带着它开机，还没到桌面整个 App 就没了：先只怪它，加速和厂商系统的新加速都不动；连着两次才关 */
  @Test public void theAppDyingTwiceIsBlamedOnItAlone() throws Exception {
    on(1);
    store.prefs().edit().putBoolean("accelLazy", true).putString("accelBooting", "x").putInt("directMapBooting", 1).putInt("makerBoost", 2).putInt("makerBoostBooting", 2).putInt("makerBoostBad", 1).commit();
    open();
    assertEquals(1, e.direct.mode());
    assertTrue(store.prefs().getBoolean("accelLazy", false) && !store.prefs().contains("accelBooting"));
    assertEquals(2, e.boost.level());
    store.prefs().edit().putInt("directMapBooting", 1).commit();
    open();
    assertEquals(0, e.direct.mode());
    assertTrue(e.direct.status(), e.direct.status().contains("整个 App 就没了），自动关掉了"));
    assertEquals(2, e.boost.level());
    store.prefs().edit().putString("accelBooting", "x").commit();
    open();
    assertFalse("没带着它：照旧怪加速", store.prefs().getBoolean("accelLazy", false));
  }

  /** 仓库跟着系统走：克隆的共用一份、谁的目录里都没有它；最后一台删掉、换掉系统，那份就不留 */
  @Test public void itBelongsToTheSystem() throws Exception {
    SystemImport g = StoreFixture.gsi(store, "A");
    res("direct-system.img.xz", g.system());
    c.system = VmConfig.gsi(g.id());
    c.save();
    on(1);
    boot();
    File f = new File(g.dir, DirectStore.FILE);
    assertTrue(e.direct.status(), f.exists());
    long when = f.lastModified();
    VmConfig d = store.cloneVm(c, "分身", null);
    e.direct.poke();
    done();
    assertEquals(when, f.lastModified());
    assertTrue(e.direct.status(), e.direct.status().startsWith("准备好了，占 "));
    for (VmConfig x : new VmConfig[] {c, d}) assertFalse(StoreFixture.ls(x.dir), StoreFixture.ls(x.dir).contains("direct"));
    store.delete(c);
    e.direct.poke();
    done();
    assertTrue("还有一台在用", f.exists());
    d.system = VmConfig.STOCK;
    d.save();
    e.direct.poke();
    done();
    assertFalse("没人用了", f.exists());
    assertTrue("系统本身不动，换过去的那个有一份", g.system().exists() && bin().exists());
    c = d;
  }

  /** 原版系统的镜像换了新的：旧的那份不留，闲着时给新的再做 */
  @Test public void aNewImageGetsANewOne() throws Exception {
    StoreFixture.space(1L << 30);
    on(1);
    assertFalse(bin().exists());
    StoreFixture.space(100L << 30);
    e.direct.swapped(image);
    done();
    assertTrue("以前没做成的不算", bin().exists());
  }

  @Test public void strictSelinuxDoesNotMatter() throws Exception {
    on(1);
    e.setSelinux(c, SelinuxMode.STRICT);
    String b = boot();
    assertTrue(b, b.contains(" um_direct=1 ") && b.contains(" vm.selinux=strict "));
  }

  /** 带着它开机、内核停过同址进程：和别的加速一起关掉 */
  @Test public void theGuardTurnsItOffToo() throws Exception {
    on(1);
    kernelIs("echo 'cohost: lost its host process'; sleep 1; exit 0");
    String fatal = CohostCheck.fatal("cohost: lost its host process");
    boot();
    if (fatal != null) assertEquals(0, e.direct.mode());
    java.lang.reflect.Method off = VmEngine.class.getDeclaredMethod("accelOff");
    off.setAccessible(true);
    off.invoke(e);
    assertEquals(0, e.direct.mode());
  }

  @Test public void theDigestSaysWhatHappened() throws Exception {
    on(1);
    kernelIs("echo 'um_direct: store 1234 4 images 15 files 2 MB, window at 0x1'; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do echo \"um_direct: img$i: matched, strong\"; done; echo 'um_direct: 99 hits'; "
        + "for i in 1 2; do echo 'cohost: profile faults: anon 1/1/1; host mmaps 9; direct ptes 5120/40 maps 30 remaps 0 copies 1 unmaps 2 old_way cold 3 svc 4 weak 5 off 0 later 6 readahead 7 waits 1 wait_ms 2 timeouts 0 bad 1'; done; exit 0");
    boot();
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==" + RunMode.DIRECT_TITLE + "==\num_direct=1；15 个文件"));
    assertTrue(d, d.contains("  内核：store 1234") && d.contains("  内核：99 hits") && !d.contains("  内核：img8:"));
    assertTrue(d, d.contains("；直接映射 10240 页（40 MB，重复用到的重复算），80 次缺页，手机 mmap 60 次；走老路：还没读进来 6，有系统调用 8，还没比过 10，关掉的 0，以后再说 12；等手机存储 4 毫秒，等太久 0 次，内核放弃了 2 个\n"));
    assertTrue(d, d.contains("命中 68%"));
    assertEquals("上次开机，准备好的文件用到时有 68% 直接映射上了", e.direct.last());
    assertEquals("、系统文件直接映射 只映射数据", e.direct.slideNote());
    assertTrue(e.slideTest.settings(), e.slideTest.settings().endsWith(e.direct.slideNote()));
  }

  @Test public void readsTheDisksOffTheCommandLine() {
    List<DirectBuild.Disk> l = DirectMap.disks(Arrays.asList("mem=1M", "ubd0rd=/a/system.img", "ubd1rd=/b/vendor.img", "ubd2rd=/b/system.img", "ubd3d=/c/userdata", "vm.disks=system,vendor,vndksrc,userdata"));
    List<String> s = new ArrayList<>();
    for (DirectBuild.Disk d : l) s.add(d.name + "=" + d.file);
    assertEquals("[system=/a/system.img, vendor=/b/vendor.img]", s.toString());
  }

  @Test public void countsWhatIsMapped() throws Exception {
    String smaps = "70000000-70100000 r--s 00000000 fe:2d 9 /data/x/direct.bin\nSize: 1024 kB\nRss:  40 kB\nPss: 40 kB\n"
        + "70200000-70300000 rw-p 00000000 00:00 0 \nRss: 999 kB\n7a000000-7a100000 r-xs 00100000 fe:2d 9 /data/x/direct.bin\nRss: 8 kB\n";
    assertArrayEquals(new long[] {2, 48}, DirectMap.mapped(new BufferedReader(new StringReader(smaps)), "/data/x/direct.bin"));
  }
}
