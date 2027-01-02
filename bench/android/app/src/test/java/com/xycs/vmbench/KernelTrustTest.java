package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 新内核开不成时换上一版：什么时候换、换了以后带什么、什么时候不换、最多开几次。两份内核都是 sh 脚本，开机记在同一个文件里 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class KernelTrustTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String DESK = "echo sys.boot_completed=1; ", OFF = DESK + "echo 'reboot: Power down'; exit 0", DIE = "echo 'init second stage started'; exit 139";
  private static final byte[] KO = "prev-official-ko".getBytes(StandardCharsets.US_ASCII);
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "ktlib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    c = store.create("主力机");
    c.bootSec = 30;  // 升级以前到过桌面的
    c.save();
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
    store.prefs().edit().putBoolean(Parts.PREF, false).commit();
    for (String s : new String[] {KernelTrust.STUB, KernelTrust.PREV_STUB}) assertTrue(new File(lib, s).createNewFile());
    KernelTrust.forTest = new KernelTrust.Prev("v187", "0123456789abcdef", new File(lib, KernelTrust.PREV_LIB), new File(lib, KernelTrust.PREV_STUB), new HashSet<>(Arrays.asList(("um_fifo_ui um_wake_heavy um_sched_clock um_lock_nap_us um_stream_task um_mprot_keep um_fork_copy um_mremap_lazy um_uffd_contig um_gc_pause "
        + "cohost_watchdog cohost_layout cohost_svc cohost_shoot_skip cohost_spurious_flush cohost_park_us").split(" ")))) {
      @Override byte[] ko(Context x, String family) {
        return KO;
      }
    };
  }

  @After public void tearDown() {
    KernelTrust.forTest = null;
  }

  private void kernels(String mine, String prev) throws Exception {
    script(KernelTrust.LIB, "新", mine);
    script(KernelTrust.PREV_LIB, "旧", prev);
    new File(lib, "boots").delete();
  }

  private void script(String name, String tag, String body) throws Exception {
    File f = new File(lib, name);
    Files.write(f.toPath(), ("#!/bin/sh\necho \"" + tag + " $*\" >>" + lib + "/boots\nfor a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd;; esac; done\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private String[] boots() throws Exception {
    return new String(Files.readAllBytes(new File(lib, "boots").toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  /** 每次开机用的哪份，连成一串 */
  private String which() throws Exception {
    StringBuilder b = new StringBuilder();
    for (String l : boots()) b.append(l.charAt(0));
    return b.toString();
  }

  private void boot() throws Exception {
    e.start(c);
    quiet();
  }

  private void quiet() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private void args(String s) {
    store.prefs().edit().putString("extraArgs", s).commit();
  }

  /** v184 那样：新内核一开就退。马上自动换旧的，配套的 stub 和 KernelSU 模块一起换，别的什么都不怪；以后一直用，直到换了内核或者用户要再试 */
  @Test public void aDeadNewKernelFallsBackByItself() throws Exception {
    BootLoader.patchKsu(RuntimeEnvironment.getApplication(), c.dir, "official");
    byte[] part = Files.readAllBytes(BootLoader.initBoot(c.dir).toPath());
    e.setRunMode(1);
    store.prefs().edit().putBoolean("accelSvc", true).commit();
    args("loglevel=7 um_ref_peek=0 vm.topshare=1");
    kernels(DIE, OFF);
    boot();
    assertEquals("新旧", which());
    String[] b = boots();
    assertTrue(b[0], b[0].contains("um_ref_peek=0") && b[0].contains("/" + KernelTrust.STUB));
    assertEquals("只少它不认识的，stub 换成配套的", b[0].substring(1).replace(" um_ref_peek=0", "").replace(KernelTrust.STUB, KernelTrust.PREV_STUB), b[1].substring(1));
    assertTrue("模块是配套的", BootLoader.indexOf(Files.readAllBytes(new File(lib, "rd").toPath()), KO) >= 0);
    assertArrayEquals("分区不动", part, Files.readAllBytes(BootLoader.initBoot(c.dir).toPath()));
    assertTrue(store.prefs().getBoolean("accelSvc", false));
    assertNull(e.guardNote());
    assertNull(e.recovery(c));
    assertEquals(KernelTrust.TITLE, e.recoveryWay(c));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==内核==\n用的是上一版（v187 的 0123456789ab）") && d.contains("内核退出码 139") && d.contains("换上以后到过桌面"));
    boot();
    assertEquals("记住了", "新旧旧", which());
    script(KernelTrust.LIB, "新", "# 换了一份\n" + OFF);
    boot();
    assertEquals("新旧旧新", which());
    assertNull(e.recoveryWay(c));
  }

  @Test public void theUserCanAskForTheNewOneAgain() throws Exception {
    kernels(DIE, OFF);
    boot();
    e.recoveryForget(c);
    assertNull(e.recoveryWay(c));
    boot();
    assertEquals("新旧新旧", which());
  }

  /** 到了桌面没稳住的也换；干净关过一次机就是转正了，以后再出事照平常的规矩 */
  @Test public void provenOnlyAfterACleanShutdown() throws Exception {
    kernels(DESK + "exit 139", OFF);
    boot();
    assertEquals("新旧", which());
    kernels("# 2\n" + OFF, OFF);
    boot();
    kernels("# 2\n" + OFF, OFF);  // 同一份
    String d = e.digestNow(c);
    assertTrue(d, d.contains("已转正（安全模式）"));
    args("loglevel=7");
    File go = new File(lib, "go");
    kernels("[ -e " + go + " ] && { " + DIE + "; }\n" + OFF, OFF);
    boot();
    assertTrue(go.createNewFile());
    boot();
    assertFalse(which(), which().contains("旧"));
  }

  /** 稳 3 分钟转正，不用等关机；转正以后被停掉、出错都不换 */
  @Test public void threeMinutesOnTheDesktopIsEnough() throws Exception {
    File die = new File(lib, "die");
    kernels(DESK + "while [ ! -e " + die + " ]; do sleep 0.05; done; exit 139", OFF);
    e.start(c);
    for (int i = 0; i < 500 && !e.booted(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    Thread.sleep(500);  // 到桌面以后那几件事排上
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(KernelTrust.STEADY_MS + 1000));
    File f = new File(c.dir, KernelTrust.FILE);
    for (int i = 0; i < 500 && !f.isFile(); i++) Thread.sleep(10);
    assertTrue(f.isFile());
    Thread.sleep(200);
    assertTrue(die.createNewFile());
    for (int i = 0; i < 500 && (e.busy || e.running()); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertEquals("新", which());
    assertTrue(e.status, e.status.startsWith("意外停止"));
  }

  /** 手机杀的不怪内核：整个被杀的、到了桌面以后只杀掉一个子进程的（那一行也是 panic）。自带的系统没到过桌面也知道是好的，开到一半自己重启就换 */
  @Test public void notEverythingIsTheKernel() throws Exception {
    kernels("exit 137", OFF);
    boot();
    assertEquals("新", which());
    c.bootSec = 0;
    c.save();
    store.prefs().edit().putBoolean("accelSvc", true).commit();
    e.setRunMode(1);
    kernels(DESK + "echo 'Kernel panic - not syncing: cohost: borrower host pid 5 is gone under a live task (signal 9)'; sleep 0.3; exit 134", OFF);
    boot();
    assertEquals("新", which());
    assertNull(e.recoveryWay(c));
    e.setRunMode(0);
    kernels("echo \"init: Service netd1shot has 'reboot_on_failure' option and failed, shutting down system.\"; echo \"init: Got shutdown_command 'reboot,netd1shot-fail' Calling HandlePowerctlMessage()\"; exit 99", OFF);
    boot();
    assertEquals("新旧", which());
  }

  /** 内核卡死、连停也不理：2 分钟后自己换；没到 90 秒用户就停掉的不怪它 */
  @Test public void aHungKernelIsReplacedAndAnEarlyStopIsNot() throws Exception {
    kernels("trap '' TERM; while [ ! -e " + lib + "/go ]; do sleep 0.05; done", OFF);
    e.start(c);
    hung(60);
    assertTrue(new File(lib, "go").createNewFile());
    e.forceStop();
    quiet();
    assertEquals("新", which());
    assertNull(e.recoveryWay(c));
    assertTrue(new File(lib, "go").delete());
    e.start(c);
    hung(150);
    quiet();
    assertEquals("新新旧", which());
    assertEquals(KernelTrust.TITLE, e.recoveryWay(c));
  }

  private void hung(int sec) throws Exception {
    for (int i = 0; i < 500 && !e.running(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    Thread.sleep(300);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(sec));
  }

  /** 两份都开不成：一次点开机里只换一次，不来回换；停下以后再点，从自带的重新开始，不会一直卡在配不上的上一版 */
  @Test public void twoBadKernelsDoNotAlternate() throws Exception {
    kernels(DIE, DIE);
    boot();
    String w = which();
    assertTrue(w, w.matches("新旧{1,4}"));
    assertNull(e.recoveryWay(c));
    assertTrue(e.digestNow(c).contains("上一版也没开成"));
    boot();
    assertTrue(which(), which().substring(w.length()).matches("新旧{1,4}"));
  }

  /** 内核和参数都变过：先换内核，再把参数一次退回上次能开的，一共多开两次；用户写的参数不改 */
  @Test public void kernelFirstThenTheWholeGoodSet() throws Exception {
    args("loglevel=7");
    kernels(OFF, OFF);
    boot();
    args("loglevel=7 bad=1 worse=1");
    String picky = "case \"$*\" in *bad=1*) exit 139;; esac; " + OFF;
    kernels(DIE, picky);
    boot();
    assertEquals("新旧旧", which());
    String last = boots()[2];
    assertTrue(last, last.contains("loglevel=7") && !last.contains("bad=1") && !last.contains("worse=1"));
    assertEquals("loglevel=7 bad=1 worse=1", e.extraArgs());
    boot();
    assertEquals("记住了", "新旧旧旧", which());
    assertFalse(boots()[3], boots()[3].contains("bad=1"));
    assertEquals(KernelTrust.TITLE + "、不带附加内核参数", e.recoveryWay(c));
  }

  /** 包里带不带上一版，App 自带内核的命令行一字不差 */
  @Test public void theCommandLineIsTheSameEitherWay() throws Exception {
    kernels(OFF, OFF);
    boot();
    KernelTrust.forTest = null;
    boot();
    assertEquals(boots()[0], boots()[1]);
  }
}
