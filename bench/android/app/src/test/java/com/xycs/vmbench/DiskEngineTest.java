package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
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

/** 引擎里的磁盘加密测速：送密钥、清页缓存的问答、核对文件、临时文件总会删掉。内核和测速程序都是 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DiskEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmConfig c;
  private File lib, dir;

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "disklib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    dir = new File(StoreFixture.files(), DiskCheck.DIR);
    c = store.create("主力机");
    exe("libvmperf.so", "#!/bin/sh\n[ $1 = --cached ] && printf 'CACHED 100\\nCACHED 97\\nCACHED 99\\n'; echo \"$*\" >> " + lib + "/drops\n");
    HostFacts.setReaderForTest(k -> "false");
    open();
  }

  @After public void tearDown() {
    HostFacts.setReaderForTest(null);
    DiskCheck.delete(dir);
  }

  private void open() throws Exception {
    StoreFixture.reopen();
    StoreFixture.space(100L << 30);
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = e.store.find(c.id);
  }

  private void exe(String name, String body) throws Exception {
    File f = new File(lib, name);
    Files.write(f.toPath(), body.getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  /** 先像真的内核那样只收 96 字节，再做别的 */
  private void kernelIs(String body) throws Exception {
    exe("libumlandroid.so", "#!/bin/sh\necho \"cmd: $*\"\nfor a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd;; esac; done\n"
        + "dd bs=1 count=96 of=" + lib + "/frame.tmp 2>/dev/null; mv " + lib + "/frame.tmp " + lib + "/frame\n" + body);
  }

  private void idle() throws Exception {
    for (int i = 0; i < 3000 && (e.job != null || e.diskCheckBusy); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertNull(e.job);
    assertFalse(e.diskCheckBusy);
  }

  private byte[] waitFor(String name) throws Exception {
    File f = new File(lib, name);
    for (int i = 0; i < 2000 && !f.exists(); i++) Thread.sleep(10);
    return Files.readAllBytes(f.toPath());
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(VmEngine.diskCheckLog(c).toPath()), StandardCharsets.UTF_8);
  }

  @Test public void theWholeRun() throws Exception {
    Files.write(new File(lib, "out").toPath(), (DiskCheckTest.rows(12, 0.9, 1.05, 0.01) + DiskCheckTest.GOOD).getBytes(StandardCharsets.UTF_8));
    Files.write(new File(lib, "end").toPath(), DiskCheckTest.DONE.getBytes(StandardCharsets.UTF_8));
    kernelIs("echo 'DISK-CACHE 3'; read a; echo \"$a\" > " + lib + "/cached\necho 'DISK-DROP 0'; read a; echo \"$a\" > " + lib + "/answer\ncat " + lib + "/out\nwhile [ ! -e " + lib + "/go ]; do sleep 0.05; done\ncat " + lib + "/end\n");
    assertNull(e.cannotDiskCheck(c));
    assertNull(VmEngine.diskCheckReport(c));
    assertTrue(e.diskCheckRun(c));
    assertEquals("磁盘加密测速，等它做完", e.cannotStart(c));
    assertFalse(e.diskCheckRun(c));
    byte[] f = waitFor("frame"), key = Arrays.copyOfRange(f, 16, 80);
    assertEquals("disk-drop 0 ok\n", new String(waitFor("answer"), StandardCharsets.UTF_8));
    File[] img = DiskCheck.images(dir);
    assertEquals("说最少的那个", "disk-cache 3 97\n", new String(waitFor("cached"), StandardCharsets.UTF_8));
    String files = " " + img[0] + " " + img[1] + " " + img[2] + "\n";
    assertEquals("--cached" + files + "--drop" + files, new String(waitFor("drops"), StandardCharsets.UTF_8));
    assertTrue(VmEngine.diskCheckReport(c).running);
    DiskCheckTest.fill(dir, key);  // 内核该做的事
    Files.write(new File(lib, "go").toPath(), new byte[0]);
    idle();
    DiskCheck.Report r = VmEngine.diskCheckReport(c);
    assertTrue(r.full(), r.summary().startsWith("能过 10 %"));
    assertTrue(r.checked() && !r.old && !r.running);
    assertTrue(e.digestNow(c).contains("==磁盘加密测速=="));
    assertFalse("临时文件都删了", dir.exists());
    assertFalse("这台自己的盘没动", c.userdata().exists());

    // 帧是对的，每次的密钥都不一样，哪里都没留下它
    assertTrue(Arrays.equals(f, DiskXts.frame(key)));
    String l = log(), hex = DiskXtsTest.hex(key);
    assertTrue(l, l.contains(" initrd=" + dir + "/ramdisk.img ") && l.contains("\nDISK-FREE "));
    assertTrue(l, l.contains(" ubd0d=" + img[0] + " ubd1dm=" + img[1] + " ubd2de=" + img[2] + " ubd_key=stdin vm.cohost_selftest=/vmperf,--disk,/dev/ubda,/dev/ubdb,/dev/ubdc vm.cohost_selftest_poweroff\n"));
    for (String s : new String[] {l, e.digestNow(c)}) for (int i = 0; i + 16 <= hex.length(); i += 16) assertFalse(s.toLowerCase().contains(hex.substring(i, i + 16)));
    // initramfs 里有测速程序，能执行
    String rd = new String(Files.readAllBytes(new File(lib, "rd").toPath()), StandardCharsets.ISO_8859_1);
    int at = rd.indexOf("vmperf\0");
    assertEquals("000081ED", rd.substring(at - 110 + 14, at - 110 + 22));
    assertTrue(rd.indexOf("#!/bin/sh\n[ $1 = --cached ]", at) > 0);

    new File(lib, "go").delete();
    new File(lib, "frame").delete();
    kernelIs("exit 0\n");
    assertTrue(e.diskCheckRun(c));
    idle();
    assertNotEquals(hex, DiskXtsTest.hex(Arrays.copyOfRange(waitFor("frame"), 16, 80)));
  }

  /** 内核不肯收密钥：说得出为什么，文件照样删 */
  @Test public void theKernelRefusesTheKey() throws Exception {
    exe("libumlandroid.so", "#!/bin/sh\necho 'ubd: no disk key, not starting: this CPU has no AES instructions'\nexit 98\n");
    assertTrue(e.diskCheckRun(c));
    idle();
    assertEquals("没测完：这台手机的处理器没有 AES 指令，用不了加密盘", VmEngine.diskCheckReport(c).summary());
    assertFalse(dir.exists());
  }

  /** 页缓存清不掉（试两次）就照实说，让它只测一半 */
  @Test public void theCacheCannotBeDropped() throws Exception {
    exe("libvmperf.so", "#!/bin/sh\necho x >> " + lib + "/drops\nexit 1\n");
    kernelIs("echo 'DISK-DROP 7'; read a; echo \"$a\" > " + lib + "/answer\necho 'DISK-CACHE 0'; read a; echo \"$a\" > " + lib + "/cached\n");
    assertTrue(e.diskCheckRun(c));
    assertEquals("disk-drop 7 no\n", new String(waitFor("answer"), StandardCharsets.UTF_8));
    idle();
    assertEquals("x\nx\nx\n", new String(waitFor("drops"), StandardCharsets.UTF_8));
    assertEquals("disk-cache 0 -1\n", new String(waitFor("cached"), StandardCharsets.UTF_8));
  }

  /** 还没起内核就出了错：说得出是什么，不能写成「中途 App 没了」 */
  @Test public void somethingFailsBeforeTheStart() throws Exception {
    kernelIs("exit 0\n");
    File x = new File(DiskCheck.images(dir)[0], "x");  // 要建文件的地方有个删不掉的文件夹
    assertTrue(x.getParentFile().mkdirs() && x.createNewFile());
    assertTrue(e.diskCheckRun(c));
    idle();
    String s = VmEngine.diskCheckReport(c).summary();
    assertTrue(s, s.startsWith("没测完：起不来：") && s.contains("plain.img"));
    assertTrue(x.delete() && x.getParentFile().delete());
    exe("libumlandroid.so", "#!/没有这个程序\n");  // 内核起不来
    assertTrue(e.diskCheckRun(c));
    idle();
    s = VmEngine.diskCheckReport(c).summary();
    assertTrue(s, s.startsWith("没测完：起不来："));
    assertFalse(dir.exists());
  }

  /** 别的测速会抢 CPU 和存储：测的时候都开不了；下载系统也一样 */
  @Test public void nothingElseIsMeasuredMeanwhile() throws Exception {
    kernelIs("exec sleep 20\n");
    for (String s : new String[] {"libcohostm1.so", "libcohostc0.so"}) exe(s, "#!/bin/sh\nexit 0\n");
    assertTrue(e.diskCheckRun(c));
    assertFalse(e.perfHostRun());
    e.runBench(false);
    e.m1Run();
    e.c0Run();
    e.install();
    assertFalse(e.perfBusy || e.benchBusy || e.m1Busy || e.downloading);
    assertEquals("磁盘加密测速，等它做完", e.dlError);
    e.cancelJob();
    idle();
    e.downloading = true;
    assertEquals("正在下载系统，等它下完再测，不然不准", e.cannotDiskCheck(c));
    e.downloading = false;
    assertNull(e.cannotDiskCheck(c));
  }

  /** 测着的时候界面不在前面超过 2 秒：记一笔 */
  @Test public void leavingTheAppIsNoted() throws Exception {
    boolean was = VmService.visible;
    try {
      kernelIs("sleep 2\n");
      VmService.visible = true;
      assertTrue(e.diskCheckRun(c));
      idle();
      assertFalse(log(), log().contains("DISK-AWAY"));
      kernelIs("while ! grep -q DISK-AWAY " + VmEngine.diskCheckLog(c) + "; do sleep 0.1; done\n");
      VmService.visible = false;
      assertTrue(e.diskCheckRun(c));
      // Robolectric 的时钟不会自己走
      for (int i = 0; i < 1500 && !log().contains("DISK-AWAY"); i++) {
        Thread.sleep(20);
        android.os.SystemClock.setCurrentTimeMillis(android.os.SystemClock.uptimeMillis() + 100);
      }
      idle();
      assertEquals(1, log().split("DISK-AWAY", -1).length - 1);
    } finally {
      VmService.visible = was;
    }
  }

  @Test public void cancelledOrKilledLeavesNoFiles() throws Exception {
    kernelIs("echo 'DISK-BEGIN rounds 12 size 268435456'; exec sleep 20\n");
    assertTrue(e.diskCheckRun(c));
    waitFor("frame");
    assertTrue(dir.exists());
    e.cancelJob();
    idle();
    assertEquals("没测完：中途取消了", VmEngine.diskCheckReport(c).summary());
    assertFalse(dir.exists());
    // App 上次测到一半没了：一打开就清掉
    DiskCheck.create(dir);
    open();
    assertFalse(dir.exists());
  }

  @Test public void whyItCannotStart() throws Exception {
    kernelIs("exit 0\n");
    StoreFixture.space(1L << 30);
    assertTrue(e.cannotDiskCheck(c), e.cannotDiskCheck(c).startsWith("手机空间不够"));
    assertFalse(e.diskCheckRun(c));
    assertFalse(dir.exists());
    StoreFixture.space(100L << 30);
    assertTrue(new File(lib, "libvmperf.so").delete());
    assertEquals("这个 APK 里没有测速程序", e.cannotDiskCheck(c));
  }
}
