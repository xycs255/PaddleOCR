package com.xycs.vmbench;

import static org.junit.Assert.*;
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

/** 引擎开机时怎么给虚拟机密钥：从控制台给、不进日志和命令行；起不来时新的一台换掉，老的停下说清楚。内核是一个 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TeeEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String ASK = "echo 'vinit: TEE ask 1'; read k; echo \"$k\" >>$L/keys; ", OK = "echo 'vinit: TEE ok keymint gatekeeper'; ", DESK = "echo 'init: init second stage started!'; echo sys.boot_completed=1; ",
      FORMAT = "printf x | dd of=$D bs=1 seek=2000 conv=notrunc 2>/dev/null; ";
  private final TeeKeys.Box real = TeeKeys.box;
  private SoftBox box;
  private VmEngine e;
  private VmConfig c;
  private File lib;

  @Before public void up() throws Exception {
    StoreFixture.fresh();
    VmStore.disk = new VmStore.Disk() {
      @Override long used(File f) { return f.getName().equals("userdata.img") ? 0 : f.length(); }  // 稀疏的 64 GB
      @Override long free(File d) { return 100L << 30; }
    };
    box = SoftBox.use();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "teelib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = e.store.create("主力机");
    e.setRunMode(1);
  }

  @After public void down() {
    TeeKeys.box = real;
  }

  private void kernelIs(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\nL=" + lib + "\nD=" + c.userdata() + "\necho \"$*\" >>$L/boots\nn=$(wc -l <$L/boots)\n"
        + "for a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" $L/rd$n;; esac; done\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    for (String x : new String[] {"boots", "keys"}) new File(lib, x).delete();
  }

  private String[] lines(String f) throws Exception {
    File x = new File(lib, f);
    return !x.exists() ? new String[0] : new String(Files.readAllBytes(x.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  private boolean in(int n, String name) throws Exception {
    return BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd" + n).toPath()), (name + "\0").getBytes(StandardCharsets.UTF_8)) >= 0;
  }

  private void boot() throws Exception {
    e.start(c);
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
  }

  @Test public void aNewOneGetsItsKeyOverTheConsole() throws Exception {
    kernelIs(ASK + OK + FORMAT + DESK + "sleep 0.3; echo 'vinit: TEE ask 1'; read -t 1 k && echo \"again $k\" >>$L/keys; echo 'vinit: TEE no lib'; echo 'vinit: TEE FAIL bind'; sleep 0.3; echo late >>$L/late; echo 'reboot: Power down'");
    boot();
    byte[] root = TeeKeys.load(c.dir).root;
    String hex = TeeKeys.hex(root);
    assertEquals("只给一次，后来虚拟机里有人照着问：不给", Arrays.asList("tee-key " + hex + TeeKeys.id(c.dir)), Arrays.asList(lines("keys")));
    assertTrue("照着 vinit 的样子打印：不停它", new File(lib, "late").exists());
    assertTrue(in(1, "tee/on") && in(1, "tee/att") && !in(1, "tee/rescue"));
    assertTrue("ramdisk 里没有根密钥", BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd1").toPath()), root) < 0);
    assertFalse(lines("boots")[0].contains(hex));
    assertFalse(log(), log().contains(hex) || log().contains("tee-key"));
    for (String l : e.lines()) assertFalse(l, l.contains(hex));
    assertFalse("到过桌面了", TeeKeys.fresh(c));
    String d = e.digestNow(c);
    assertTrue(d, d.contains(TeeKeys.TAG + "这台自己的，软件实现（keymint gatekeeper）"));
    // 换成安全模式、关掉开关：/data 离不开它，照样带
    e.setRunMode(0);
    e.store.prefs().edit().putBoolean(VmEngine.TEE_PREF, false).commit();
    boot();
    assertFalse(lines("boots")[1].contains("cohost=all"));
    assertTrue(in(2, "tee/on"));
    assertEquals(2, lines("keys").length);
    assertEquals(lines("keys")[0], lines("keys")[1]);
  }

  @Test public void safeModeAndOldOnesStayExactlyAsTheyWere() throws Exception {
    e.setRunMode(0);
    kernelIs(DESK + "echo 'reboot: Power down'");
    boot();
    assertFalse(in(1, "tee/on"));
    assertFalse(lines("boots")[0].contains("vm.rkp"));
    assertFalse(TeeKeys.has(c.dir));
    StoreFixture.img(c.userdata(), 1, false);
    e.setRunMode(1);
    boot();
    assertFalse("已经有数据的：快速模式也不补", in(2, "tee/on"));
    assertTrue(lines("boots")[1].contains("vm.rkp=0"));
    e.store.prefs().edit().putBoolean(VmEngine.RKP_PREF, false).commit();
    boot();
    assertFalse("自己的关法", lines("boots")[2].contains("vm.rkp"));
  }

  @Test public void theSwitchTurnsItOffForNewOnes() throws Exception {
    e.store.prefs().edit().putBoolean(VmEngine.TEE_PREF, false).commit();
    kernelIs(DESK + "echo 'reboot: Power down'");
    boot();
    assertFalse(in(1, "tee/on") || TeeKeys.has(c.dir));
  }

  /** 新的一台，密钥服务在这个系统上反复退出：/data 没用过，换成不用它再开 */
  @Test public void aNewOneWhoseKeyServiceKeepsDyingStartsOver() throws Exception {
    kernelIs("case $n in 1) " + ASK + OK + FORMAT + "echo 'init: init second stage started!'; for i in 1 2 3 4; do echo \"init: Service 'vendor.keymint-default' (pid $i) exited with status 1\"; done; sleep 20;;\n"
        + "*) " + DESK + "echo 'reboot: Power down';; esac");
    boot();
    assertEquals(2, lines("boots").length);
    assertTrue(in(1, "tee/on"));
    assertFalse(in(2, "tee/on"));
    assertTrue("不怪加速：还是快速模式", lines("boots")[1].contains("cohost=all"));
    assertFalse(TeeKeys.has(c.dir));
    assertTrue(new File(c.dir, TeeKeys.OFF).exists());
    assertNull(e.guardNote());
  }

  /** 没看出是密钥服务的错，别的办法也都用完了：没到过桌面的，最后不用它再开一次 */
  @Test public void aNewOneThatNothingElseHelpsIsTriedWithoutItAtLast() throws Exception {
    kernelIs("case \"$(grep -c tee/on $L/rd$n)\" in 0) ;; *) " + ASK + OK + FORMAT + "echo 'init: init second stage started!'; exit 3;; esac; " + DESK + "echo 'reboot: Power down'");
    boot();
    int n = lines("boots").length;
    assertTrue(String.valueOf(n), n > 2);
    for (int i = 1; i < n; i++) assertTrue("别的先试", in(i, "tee/on"));
    assertFalse(in(n, "tee/on"));
    assertFalse(TeeKeys.has(c.dir));
    assertFalse(log(), e.level == VmEngine.ERR);
    // 用过的：同样的事，密钥和 /data 都不动
    e.store.factoryReset(c);
    kernelIs(ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    String id = TeeKeys.id(c.dir);
    kernelIs(ASK + OK + "echo 'init: init second stage started!'; exit 3");
    boot();
    assertEquals(id, TeeKeys.id(c.dir));
    assertFalse(new File(c.dir, TeeKeys.BAD).exists() || TeeKeys.blank(c.userdata()));
    for (int i = 1; i <= lines("boots").length; i++) assertTrue(in(i, "tee/on"));
  }

  /** 和底层分区（Parts）一起：在「设置」里清除所有数据、清掉锁屏密码，frp 都不能留着按旧密钥算的东西 */
  @Test public void theFirmwarePartitionsFollowTheKey() throws Exception {
    kernelIs(ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    String id = TeeKeys.id(c.dir);
    File p = Parts.file(c);
    frp(p, 7);
    box.key = TeeKeys.random(32);
    e.teeRescue(c, null, "清除锁屏密码前");
    assertFalse(p.exists());
    kernelIs("p=" + p + "\n[ $n = 1 ] && { " + ASK + "echo 'vinit: TEE rescued'; " + OK + DESK + "say() { printf \"$1\" | dd of=$p bs=1 seek=$2 conv=notrunc 2>/dev/null; }\n"
        + "say boot-recovery 68157440; say 'recovery\\n--wipe_data\\n--reason=MainClearConfirm,2027\\n' 68157504; printf x | dd of=$p bs=1 seek=69206016 conv=notrunc 2>/dev/null\n"
        + "echo \"init: Got shutdown_command 'reboot,recovery' Calling HandlePowerctlMessage()\"; exit 99; }\n" + ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    assertEquals(log(), 2, lines("boots").length);
    assertTrue(in(1, "tee/rescue") && !in(2, "tee/rescue") && in(2, "tee/on"));
    assertNotEquals("新的 /data 配新的密钥", lines("keys")[0], lines("keys")[1]);
    assertNotEquals(id, TeeKeys.id(c.dir));
    assertEquals("frp 是空的", 0, frp(p, -1));
  }

  private static int frp(File p, int v) throws Exception {
    try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(p, "rw")) {
      r.seek(Parts.START[2]);
      if (v >= 0) r.write(v);
      return v >= 0 ? v : r.read();
    }
  }

  /** 从旧版升级上来的一台：第一次开机 /data 一个字节不动，不加密钥，只多一块空的盘；以前拍的快照照样能换回来，再换回去密钥还在 */
  @Test public void anUpgradedOneKeepsEverything() throws Exception {
    StoreFixture.img(c.userdata(), 1, true);
    byte[] was = Files.readAllBytes(c.userdata().toPath());
    SnapshotStore.Snap old = SnapshotStore.take(e.store, c, "旧版拍的", null);
    kernelIs(DESK + "echo 'reboot: Power down'");
    boot();
    assertArrayEquals(was, Files.readAllBytes(c.userdata().toPath()));
    assertFalse(in(1, "tee/on") || TeeKeys.has(c.dir) || new File(c.dir, TeeKeys.OFF).exists());
    assertTrue(lines("boots")[0], lines("boots")[0].contains(",parts"));
    assertEquals(0, frp(Parts.file(c), -1));

    e.store.factoryReset(c);
    kernelIs(ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    String id = TeeKeys.id(c.dir);
    StoreFixture.img(c.userdata(), 2, true);  // 假内核写的不是 ext4，换成像样的
    frp(Parts.file(c), 7);
    SnapshotStore.restore(e.store, c, old, "现在的", false, null);
    assertArrayEquals(was, Files.readAllBytes(c.userdata().toPath()));
    assertFalse("旧的数据不能配新的密钥和 frp", TeeKeys.has(c.dir) || Parts.file(c).exists());
    kernelIs(DESK + "echo 'reboot: Power down'");
    boot();
    assertFalse(in(1, "tee/on") || TeeKeys.has(c.dir));

    SnapshotStore.Snap keep = SnapshotStore.list(c).stream().filter(x -> x.name.equals("现在的")).findFirst().get();
    SnapshotStore.restore(e.store, c, keep, null, false, null);
    assertEquals(id, TeeKeys.id(c.dir));
    assertEquals(7, frp(Parts.file(c), -1));
    kernelIs(ASK + OK + DESK + "echo 'reboot: Power down'");
    boot();
    assertEquals("tee-key " + TeeKeys.hex(TeeKeys.load(c.dir).root) + id, lines("keys")[0]);
  }

  /** 用过的一台：同样的事什么也不动，也不停它 */
  @Test public void anOldOneIsNeverStartedOver() throws Exception {
    kernelIs(ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    String id = TeeKeys.id(c.dir);
    kernelIs(ASK + "echo 'vinit: TEE FAIL bind'; echo 'reboot: Power down'");
    boot();
    assertEquals("停下来说清楚，不一遍遍试", 1, lines("boots").length);
    assertEquals("开机失败：" + TeeKeys.ODD, e.status);
    assertEquals(id, TeeKeys.id(c.dir));
    assertFalse(new File(c.dir, TeeKeys.BAD).exists());
    assertFalse(TeeKeys.blank(c.userdata()));
  }

  @Test public void anUnknownBase() throws Exception {
    kernelIs("echo 'vinit: TEE no lib'; read k; echo \"$k\" >>$L/keys; echo 'vinit: TEE skipped'; " + DESK + "echo 'reboot: Power down'");
    boot();
    assertEquals("还没用过：照老样子接着开", Arrays.asList("tee-skip"), Arrays.asList(lines("keys")));
    assertFalse(TeeKeys.has(c.dir));
    e.store.factoryReset(c);
    kernelIs(ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    assertTrue(TeeKeys.has(c.dir));
    kernelIs("echo 'vinit: TEE no lib'; read k; echo \"$k\" >>$L/keys");
    boot();
    assertEquals("用过的：不能当没有密钥开", 0, lines("keys").length);
    assertEquals(1, lines("boots").length);
    assertEquals("开机失败：" + TeeKeys.BASE, e.status);
    assertTrue(TeeKeys.has(c.dir));
  }

  @Test public void aLostKeyDoesNotStartAnything() throws Exception {
    kernelIs(ASK + OK + FORMAT + DESK + "echo 'reboot: Power down'");
    boot();
    box.key = TeeKeys.random(32);
    kernelIs(ASK + "case $(ls $L/rd1 | wc -l) in *) echo 'vinit: TEE rescued';; esac; " + OK + DESK + "echo 'reboot: Power down'");
    boot();
    assertEquals("进程都没起", 0, lines("boots").length);
    assertEquals("开机失败：" + TeeKeys.LOST, e.status);
    assertEquals(VmEngine.ERR, e.level);
    e.teeRescue(c, null, "清除锁屏密码前");
    boot();
    assertTrue(in(1, "tee/rescue"));
    assertFalse("做过了", TeeKeys.rescuing(c.dir));
    boot();
    assertFalse(in(2, "tee/rescue"));
  }
}
