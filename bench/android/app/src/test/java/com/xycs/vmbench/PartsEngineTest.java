package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎里的底层分区：什么时候带、什么时候删、虚拟机要清数据时怎么办。内核是一个 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PartsEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String DESK = "echo sys.boot_completed=1; ";
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "partlib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    c = store.create("主力机");
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
    e.setRunMode(1);
  }

  /** $n 是第几次，$p 是底层分区那个文件（没带是空的） */
  private void kernelIs(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nn=$(wc -l <" + lib + "/boots)\np=\n"
        + "for a; do case \"$a\" in ubd*=*/parts.img) p=\"${a#*=}\";; esac; done\n"
        + "say() { printf \"$1\" | dd of=\"$p\" bs=1 seek=$2 conv=notrunc 2>/dev/null; }\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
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

  private File parts() {
    return Parts.file(c);
  }

  private void mark(int v) throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(parts(), "rw")) {
      r.seek(66L << 20);
      r.write(v);
    }
  }

  private int mark() throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(parts(), "r")) {
      r.seek(66L << 20);
      return r.read();
    }
  }

  @Test public void itGoesAlongAndIsKept() throws Exception {
    kernelIs(DESK + "exit 0");
    boot();
    assertTrue(boots()[0], boots()[0].contains(" ubd7d=" + parts().getPath() + " ") && boots()[0].contains(",userdata,init_boot,parts "));
    assertNull(Parts.check(parts()));
    mark(7);
    boot();
    assertEquals(7, mark());
    assertTrue(log(), log().contains(Carried.TAG) && log().contains("底层分区"));
  }

  /** 没带着它开过一次，它就比 /data 旧了：删掉，下次是空的 */
  @Test public void aBootWithoutItThrowsItAway() throws Exception {
    kernelIs(DESK + "exit 0");
    Runnable[] offs = {() -> e.setRunMode(0), () -> store.prefs().edit().putBoolean(Parts.PREF, false).commit(), () -> store.prefs().edit().putString("extraArgs", Parts.OFF_ARG).commit()};
    for (Runnable off : offs) {
      e.setRunMode(1);
      store.prefs().edit().remove(Parts.PREF).remove("extraArgs").commit();
      boot();
      assertTrue(parts().exists());
      mark(7);
      off.run();
      boot();
      String b = boots()[boots().length - 1];
      assertFalse(b, b.contains("parts"));
      assertFalse(parts().exists());
    }
  }

  @Test public void aNewDataStartsWithAnEmptyOne() throws Exception {
    kernelIs(DESK + "exit 0");
    boot();
    mark(7);
    assertTrue(c.userdata().delete());
    boot();
    assertEquals(0, mark());
  }

  @Test public void whatVinitCouldNotUseIsMadeAgain() throws Exception {
    kernelIs("echo 'vinit: VMPARTS FAIL metadata 有错（errno 0）'; " + DESK + "exit 0");
    boot();
    assertEquals(1, boots().length);
    assertFalse(parts().exists());
    assertTrue(log(), log().contains("底层分区：没用上（metadata 有错（errno 0））"));
    assertNotEquals("开到桌面了，不算开机失败", VmEngine.ERR, e.level);
  }

  /** 带着它总是开不了：原样一次，再不带它一次（同时把里面的东西清掉），以后都不带 */
  @Test public void itIsTheFirstToGoWhenBootingFails() throws Exception {
    StoreFixture.img(c.userdata(), 7, false);
    kernelIs("echo 'init second stage started'; [ -n \"$p\" ] && exit 3; " + DESK + "exit 0");
    boot();
    assertEquals(3, boots().length);
    assertTrue(boots()[1].contains(",parts") && !boots()[2].contains(",parts"));
    assertEquals("不带底层分区", e.recoveryWay(c));
    assertFalse(parts().exists());
    e.recoveryAllow(BootDoctor.Remedy.PARTS);
    assertNull(e.recoveryWay(c));
    assertEquals(7, StoreFixture.mark(c.userdata()));
  }

  private static final String WIPE = "say 'boot-recovery' 68157440; say 'recovery\\n--wipe_data\\n--reason=%s,2027\\n' 68157504; echo \"init: Got shutdown_command 'reboot,recovery' Calling HandlePowerctlMessage()\"; exit 99";

  /** 用户在虚拟机的「设置」里清除了所有数据：/data 和它都换新的，接着开；快照不动 */
  @Test public void theUsersWipeIsDone() throws Exception {
    StoreFixture.img(c.userdata(), 7, false);
    SnapshotStore.take(store, c, "好的", null);
    kernelIs(DESK + "[ $n = 1 ] && { " + String.format(WIPE, "MainClearConfirm") + "; }; exit 0");
    boot();
    assertEquals(log(), 2, boots().length);
    assertEquals(VmStore.USERDATA_BYTES, c.userdata().length());
    assertTrue("没格式化过的", SparseFiles.ext4State(c.userdata()) < 0);
    assertEquals(0, mark());
    assertNull(Parts.takeMessage(parts()));
    assertEquals(7, StoreFixture.mark(SnapshotStore.list(c).get(0).data()));
  }

  /** 别的程序要清的，不照做，/data 一个字节不动 */
  @Test public void nobodyElsesWipeIsDone() throws Exception {
    StoreFixture.img(c.userdata(), 7, false);
    byte[] was = StoreFixture.all(c.userdata());
    kernelIs(DESK + "[ $n = 1 ] && { " + String.format(WIPE, "RescueParty") + "; }; exit 0");
    boot();
    org.junit.Assert.assertArrayEquals(was, StoreFixture.all(c.userdata()));
    assertTrue(log(), log().contains("底层分区：虚拟机重启前要求清空数据，没有照做"));
    assertNull(Parts.takeMessage(parts()));
  }
}
