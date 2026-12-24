package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.SharedPreferences;
import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎里的同址逐项测试和同址保护：内核换成一个 sh 脚本，按命令行打几行字就退出 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CohostEngineTest {
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File kernel;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    File lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "lib");
    lib.mkdirs();
    kernel = new File(lib, "libumlandroid.so");
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    c = store.create("主力机");
    open();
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

  private void kernelIs(String body) throws Exception {
    Files.write(kernel.toPath(), ("#!/bin/sh\necho \"cmd: $*\"\n" + body).getBytes(StandardCharsets.UTF_8));
    assertTrue(kernel.setExecutable(true));
  }

  private void idle() throws Exception {
    for (int i = 0; i < 3000 && (e.job != null || e.busy || e.running()); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertNull(e.job);
    assertFalse(e.busy || e.running());
    Thread.sleep(300);  // 收尾（存摘要）在 vm 线程里
    shadowOf(Looper.getMainLooper()).idle();
  }

  private void boot() throws Exception {
    e.start(c);
    idle();
  }

  private Map<String, Object> prefs() {
    return new TreeMap<>(store.prefs().getAll());
  }

  private SharedPreferences.Editor ed() {
    return store.prefs().edit();
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
  }

  private boolean accel(String k) {
    return store.prefs().getBoolean(k, false);
  }

  // ---- 逐项测试 ----

  @Test public void seriesLeavesNoTraceInTheVmOrTheSettings() throws Exception {
    kernelIs("case \"$*\" in *cohost=all*) echo 'cohost: policy all, x';; esac\n"
        + "case \"$*\" in *cohost_tmpl=1*cohost_park_us*) ;; *cohost_tmpl=1*) echo 'Kernel panic - not syncing: t'; exit 134;; esac\n"
        + "echo 'SPEED getpid 400'; echo 'cohost-speed: 3 checks, 0 failed'; echo 'vinit: selftest exit 42'\n");
    ed().putString("extraArgs", "loglevel=7").putBoolean("gpuSelftest", true).putBoolean("bpfSkip", true).commit();
    Files.write(new File(c.logs(), "last.log").toPath(), "上一次正常开机\n".getBytes(StandardCharsets.UTF_8));
    c.bootSec = 77;
    c.save();
    Map<String, Object> before = prefs();
    long lastRun = c.lastRun;
    assertTrue(e.cohostCheckRun(c));
    assertEquals("同址逐项测试，等它做完", e.cannotStart(c));
    assertEquals("同址逐项测试，等它做完", e.cannotModify(c));
    assertFalse(e.cohostCheckRun(c));
    assertFalse(e.perfHostRun());
    idle();
    CohostCheck.Report r = VmEngine.cohostCheckReport(c);
    assertEquals(r.section(9999), CohostCheck.Report.DONE, r.end);
    assertEquals(8, r.count(CohostCheck.OK));
    assertEquals(CohostCheck.FAIL, r.get("accelTmpl").state);
    // 设置（连一次性开关）、上次开机的事实、日志、历史都没动
    assertEquals(before, prefs());
    assertEquals("上一次正常开机\n", log());
    assertEquals(77, store.find(c.id).bootSec);
    assertEquals(lastRun, store.find(c.id).lastRun);
    assertEquals(0, e.stage);
    assertEquals(VmEngine.IDLE, e.level);
    assertNull(e.current);
    assertTrue(VmEngine.bootDigests(c).isEmpty() && VmEngine.failedLogs(c).isEmpty());
    assertFalse(c.userdata().exists());
    // 命令行：没有磁盘，也不带用户的附加参数；每步各自的日志
    String l4 = new String(Files.readAllBytes(VmEngine.cohostCheckLog(c, 3).toPath()), StandardCharsets.UTF_8);
    assertTrue(l4, l4.contains(" cohost=all cohost_svc=2 vm.cohost_selftest=/cohost-speed vm.cohost_selftest_poweroff"));
    assertFalse(l4, l4.contains("ubd") || l4.contains("loglevel=7"));
    // 摘要里有这一节，它的 panic 不算这台正常开机的崩溃
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==同址逐项测试==") && d.contains("没过 模板进程：内核停了（panic）"));
    int at = d.indexOf("==崩溃线索");
    assertTrue(d, at < 0 || !d.substring(at).contains("Kernel panic"));
  }

  /** App 在一步中间没了：这一步已经打出来的都在它的日志里；准备的时候不拿上一轮的结果冒充 */
  @Test public void theLogOfARunningStepIsOnDisk() throws Exception {
    kernelIs("echo 'last words'; exec sleep 20\n");
    Files.write(VmEngine.cohostCheckLog(c, 4).toPath(), "上一轮\n".getBytes(StandardCharsets.UTF_8));
    assertTrue(e.cohostCheckRun(c));
    String l = "";
    for (int i = 0; i < 1000 && !l.contains("last words\n"); i++) {
      Thread.sleep(10);
      File f = VmEngine.cohostCheckLog(c, 0);
      if (f.exists()) l = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
    assertTrue(l, l.contains("启动：") && l.endsWith("last words\n"));
    assertTrue(e.cohostBusy);
    assertEquals("存过一次：盘上已经是这一轮的", 1, e.cohostSeq);
    CohostCheck.Report r = VmEngine.cohostCheckReport(c);
    assertEquals(CohostCheck.Report.RUN, r.end);
    assertTrue(r.started(0) && !r.started(1));
    assertFalse(r.old);
    assertFalse("上一轮的日志不留着", VmEngine.cohostCheckLog(c, 4).exists());
    e.cancelJob();
    idle();
    // 别的版本测的：标出来
    CohostCheck.Report o = new CohostCheck.Report(System.currentTimeMillis(), "1", "");
    o.save(new File(c.logs(), CohostCheck.FILE));
    assertTrue(VmEngine.cohostCheckReport(c).old);
  }

  @Test public void whyItCannotStart() throws Exception {
    kernelIs("sleep 20\n");
    HostFacts.setReaderForTest(k -> "true");
    assertTrue(e.cannotCohostCheck(c), e.cannotCohostCheck(c).contains("子进程限制"));
    assertFalse(e.cohostCheckRun(c));
    HostFacts.setReaderForTest(k -> "false");
    assertNull(e.cannotCohostCheck(c));
    // 取消：马上停，结果标明没做完
    assertTrue(e.cohostCheckRun(c));
    for (int i = 0; i < 500 && !VmEngine.cohostCheckLog(c, 0).exists(); i++) Thread.sleep(10);
    e.cancelJob();
    idle();
    assertFalse(e.cohostBusy);
    CohostCheck.Report r = VmEngine.cohostCheckReport(c);
    assertEquals(CohostCheck.Report.CANCEL, r.end);
    assertEquals(9, r.count(CohostCheck.SKIP));
  }

  // ---- 正式开机的保护 ----

  private static final String BOOT = "sys.boot_completed=1";

  @Test public void aBrokenAcceleratedBootTurnsThemAllOff() throws Exception {
    kernelIs("echo 'cohost: policy all, x'; echo 'Kernel panic - not syncing: z'; exit 134\n");
    e.setRunMode(1);
    ed().putBoolean("accelSvc", true).putBoolean("accelWait", true).putBoolean("tlbBatch", true).putBoolean("forkPin", true).commit();
    boot();
    assertTrue(log(), log().contains("同址加速：系统调用直达（cohost_svc=1）、少睡多等（"));
    assertFalse(accel("accelSvc") || accel("accelWait") || accel("tlbBatch"));
    assertTrue("别的实验开关不动", accel("forkPin"));
    assertEquals("运行模式不动", 1, e.runMode());
    CohostGuard.Note n = e.guardNote();
    assertEquals(c.id, n.vm);
    assertTrue(n.text, n.text.contains("内核停了（panic）") && n.text.contains("系统调用直达、少睡多等、宿主 mmap 批量"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==同址保护==") && d.contains("同址保护：「主力机」"));
    // 下次开机命令行里就没有了；这次的失败怪加速，同址模式的次数还是从 0 数
    boot();
    assertFalse(log(), log().contains("cohost_svc") || log().contains("um_tlb_batch"));
    assertTrue(log(), log().contains("（第 1 次）"));
  }

  /** 「只同步改过的页」关着：同址模式带 cohost_sync=0，安全模式不带；带加速开机出了问题也不动它 */
  @Test public void theSyncSwitchIsNotAnAcceleration() throws Exception {
    kernelIs("echo 'cohost: policy all, x'; echo 'Kernel panic - not syncing: z'; exit 134\n");
    e.setRunMode(1);
    boot();
    assertFalse("默认开：什么都不带", log().contains("cohost_sync"));
    ed().putBoolean(RunMode.SYNC_PREF, false).putBoolean("accelSvc", true).commit();
    boot();
    assertTrue(log(), log().contains(" cohost_sync=0") && log().contains("同址同步：「只同步改过的页」关着"));
    assertFalse(accel("accelSvc"));
    assertFalse("开关不动", store.prefs().getBoolean(RunMode.SYNC_PREF, true));
    assertFalse(e.guardNote().text, e.guardNote().text.contains("同步"));
    e.setRunMode(0);
    boot();
    assertFalse(log(), log().contains("cohost_sync"));
  }

  @Test public void secondFailedCohostBootIsFollowedByOneSafeBoot() throws Exception {
    kernelIs("echo 'cohost: policy all, x'; exit 1\n");
    e.setRunMode(1);
    boot();
    boot();
    assertTrue(log(), log().contains("（第 2 次）") && log().contains("下次开机先用安全模式开一次"));
    open();  // 重开 App 也记得
    boot();
    assertTrue(log(), log().contains("运行模式：安全模式") && log().contains("这一次先用安全模式开"));
    assertFalse(log(), log().contains("cohost=all"));
    assertEquals("选项没改", 1, e.runMode());
    boot();
    assertTrue("只这一次", log().contains("cohost=all"));
  }

  /** 用安全模式开的那一次里，虚拟机自己要求重启：回到选项里的同址模式 */
  @Test public void rebootInsideTheSafeBootGoesBackToCohost() throws Exception {
    kernelIs("exit 1\n");
    e.setRunMode(1);
    boot();
    boot();
    kernelIs("case \"$*\" in *cohost=all*) echo '" + BOOT + "'; exit 0;; esac\necho '" + BOOT + "'; exit 99\n");
    boot();
    assertTrue(log(), log().contains("运行模式：安全模式"));
    assertTrue(log(), log().indexOf("cohost=all", log().indexOf("运行模式：安全模式")) > 0);
    assertEquals(1, e.bootMode());
  }

  /** 逐项测试都过了、点「用这些加速正常开机」：以前攒的失败次数不能让它变成安全模式 */
  @Test public void theAcceleratedStartIsNotASafeBoot() throws Exception {
    kernelIs("exit 1\n");
    e.setRunMode(1);
    boot();
    boot();
    e.setAccel(true, java.util.Collections.singletonList("accelWait"));
    e.clearGuard(c);
    assertNull(e.guardNote());
    kernelIs("echo '" + BOOT + "'; exit 0\n");
    boot();
    assertTrue(log(), log().contains("cohost=all") && log().contains("cohost_park_us=150") && !log().contains("运行模式：安全模式"));
  }

  @Test public void aFinishedCohostBootClearsTheCount() throws Exception {
    e.setRunMode(1);
    kernelIs("exit 1\n");
    boot();
    kernelIs("echo '" + BOOT + "'; exit 0\n");
    boot();
    kernelIs("exit 1\n");
    boot();
    assertTrue(log(), log().contains("（第 1 次）"));
  }

  @Test public void whatTheUserStopsDoesNotCount() throws Exception {
    kernelIs("exec sleep 20\n");
    e.setRunMode(1);
    ed().putBoolean("accelTmpl", true).commit();
    e.start(c);
    for (int i = 0; i < 1000 && !e.running(); i++) Thread.sleep(10);
    assertTrue(e.running());
    assertNotNull(store.prefs().getString("accelBooting", null));
    e.forceStop();
    idle();
    assertTrue(accel("accelTmpl"));
    assertNull(e.guardNote());
    assertNull(store.prefs().getString("accelBooting", null));
    // 安全模式下开着加速开关：不加参数，没开成也不关
    e.setRunMode(0);
    kernelIs("exit 1\n");
    boot();
    assertFalse(log(), log().contains("cohost_tmpl"));
    assertTrue(accel("accelTmpl"));
  }

  @Test public void appGoneInTheMiddleOfAnAcceleratedBoot() throws Exception {
    ed().putBoolean("accelLazy", true).putString("accelBooting", "新进程按需映射").commit();
    open();
    assertFalse(accel("accelLazy"));
    assertTrue(e.guardNote().text, e.guardNote().text.contains("App 就没了"));
    ed().putBoolean("accelLazy", true).commit();
    open();
    assertTrue("只处理一次", accel("accelLazy"));
  }
}
