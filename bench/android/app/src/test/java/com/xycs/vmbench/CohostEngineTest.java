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
  @org.junit.Rule public final VmDone vmDone = new VmDone();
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
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;  // 收尾（存摘要）在 vm 线程里，自动再开一次之间也有空档
    }
    assertNull(e.job);
    assertFalse(e.busy || e.running());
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
    assertEquals(11, r.count(CohostCheck.OK));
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
    assertEquals(12, r.count(CohostCheck.SKIP));
  }

  // ---- 内核能力：同一种不带磁盘的测试内核 ----

  @Test public void kernelCheckLeavesNoTrace() throws Exception {
    kernelIs("case \"$*\" in *vm.kcheck=only*) ;; *) exit 1;; esac\necho 'KC begin api=0 rows=1'; echo 'KC run a.b'\n"
        + "echo 'KC miss fatal a.b api=36-99 errno=1 | 说明'; echo 'KC done api=0 ok=0 fatal=1 part=0 skip=0 stuck=0 ms=1'; echo 'vinit: kcheck exit 0'\n");
    ed().putString("extraArgs", "loglevel=7").putString(RunMode.JIT_PREF, "1").commit();
    e.setRunMode(1);
    Files.write(new File(c.logs(), "last.log").toPath(), "上一次正常开机\n".getBytes(StandardCharsets.UTF_8));
    Map<String, Object> before = prefs();
    assertNull(VmEngine.kernelCheckReport(c));
    assertTrue(e.kernelCheckRun(c));
    assertEquals("内核能力，等它做完", e.cannotStart(c));
    assertFalse(e.kernelCheckRun(c));
    idle();
    assertFalse(e.kernelCheckBusy);
    KernelCheck.Report r = VmEngine.kernelCheckReport(c);
    assertEquals(r.full(), "安卓 16、17 缺开机必需的内核能力，多半开不了机", r.summary());
    assertFalse(r.old || r.running);
    assertTrue(r.env, r.env.startsWith("同址模式"));
    String l = new String(Files.readAllBytes(VmEngine.kernelCheckLog(c).toPath()), StandardCharsets.UTF_8);
    assertTrue(l, l.contains(" cohost=all vm.kcheck=only um_bpf_trace=1 vmbatt=1 um_cpu_policy=4320000 um_psi_any=1\n"));
    assertFalse("JIT 由 kcheck 在最后自己打开，开机时不带", l.contains("ubd") || l.contains("loglevel=7") || l.contains("um_bpf_jit"));
    assertEquals(before, prefs());
    assertEquals("上一次正常开机\n", log());
    assertEquals(VmEngine.IDLE, e.level);
    assertFalse(c.userdata().exists());
    assertTrue(e.digestNow(c).contains("==内核能力=="));
  }

  /** 自动恢复让这台用安全模式：测的也是安全模式。快速模式本来就走不通，拿它测只会怪错别的 */
  @Test public void kernelCheckUsesTheModeThatBoots() throws Exception {
    kernelIs("echo \"$*\"; echo 'KC begin api=0 rows=1'; echo 'KC run a.b'; echo 'KC done api=0 ok=1 fatal=0 part=0 skip=0 stuck=0 ms=1'\n");
    e.setRunMode(1);
    BootDoctor d = new BootDoctor(null);
    d.off.add(BootDoctor.Remedy.SAFE);
    new BootDoctor.Memory(e.recoveryKey(c), BootDoctor.Memory.WORKS, d, "", null, 1).save(new File(c.dir, BootDoctor.Memory.FILE));
    assertTrue(e.kernelCheckRun(c));
    idle();
    assertTrue(VmEngine.kernelCheckReport(c).env, VmEngine.kernelCheckReport(c).env.startsWith("安全模式"));
    String l = new String(Files.readAllBytes(VmEngine.kernelCheckLog(c).toPath()), StandardCharsets.UTF_8);
    assertTrue(l, l.contains("vm.kcheck=only") && !l.contains("cohost=all"));
  }

  /** 内核刷屏超过日志上限：后面自测的话和 panic 还要在盘上，不然页面说的和当时的提示不一样，还怪错那一项 */
  @Test public void kernelCheckLogKeepsTheResultAfterAFlood() throws Exception {
    kernelIs("echo 'KC begin api=0 rows=2'; echo 'KC run a.b'\nyes 'WARNING: CPU: 0 PID: 9 at kernel/x.c:1' | head -n 40000\n"
        + "echo 'KC miss fatal a.b api=36-99 errno=1 | 说明'; echo 'KC run c.d'; echo 'Kernel panic - not syncing: z'\n");
    assertTrue(e.kernelCheckRun(c));
    idle();
    assertEquals("[没测完：内核停了（panic），停在 c.d（第 2 项，共 2 项）, 安卓 16、17 缺开机必需的内核能力，多半开不了机]", VmEngine.kernelCheckReport(c).lines().toString());
    assertTrue(VmEngine.kernelCheckLog(c).length() < KernelCheck.LOG_MAX + 4096);
  }

  @Test public void kernelCheckCanBeCancelled() throws Exception {
    kernelIs("echo 'KC begin api=0 rows=2'; echo 'KC run a.b'; exec sleep 20\n");
    assertTrue(e.kernelCheckRun(c));
    for (int i = 0; i < 1000 && e.jobAll != 2; i++) Thread.sleep(10);
    // App 这时没了的话，盘上已经有停在哪一项
    KernelCheck.Report r = VmEngine.kernelCheckReport(c);
    assertTrue(r.running && "a.b".equals(r.last));
    e.cancelJob();
    idle();
    assertEquals("没测完：中途取消了，停在 a.b（第 1 项，共 2 项）", VmEngine.kernelCheckReport(c).summary());
  }

  // ---- 正式开机的保护 ----

  private static final String BOOT = "sys.boot_completed=1";

  /** 到了桌面内核才停：开关全关掉（没到桌面的见 RecoveryEngineTest，那边不动开关） */
  @Test public void aBrokenAcceleratedBootTurnsThemAllOff() throws Exception {
    kernelIs("echo 'cohost: policy all, x'; echo '" + BOOT + "'; echo 'Kernel panic - not syncing: z'; exit 134\n");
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
    assertEquals("到过桌面以后停的不自动再开", VmEngine.ERR, e.level);
    // 下次开机命令行里就没有了
    boot();
    assertFalse(log(), log().contains("cohost_svc") || log().contains("um_tlb_batch"));
    assertTrue(log(), log().contains("cohost=all"));
  }

  /** 「只同步改过的页」关着：同址模式带 cohost_sync=0，安全模式不带；带加速开机出了问题也不动它 */
  @Test public void theSyncSwitchIsNotAnAcceleration() throws Exception {
    kernelIs("echo 'cohost: policy all, x'; echo '" + BOOT + "'; echo 'Kernel panic - not syncing: z'; exit 134\n");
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

  /** 逐项测试都过了、点「用这些加速正常开机」：以前换过的开机方式不能让它变成安全模式 */
  @Test public void theAcceleratedStartIsNotASafeBoot() throws Exception {
    kernelIs("case \"$*\" in *cohost=all*) exit 1;; esac; echo '" + BOOT + "'; exit 0\n");
    e.setRunMode(1);
    boot();
    assertTrue(log(), log().contains("运行模式：安全模式"));
    e.setAccel(true, java.util.Collections.singletonList("accelWait"));
    e.clearGuard(c);
    assertNull(e.guardNote());
    kernelIs("echo '" + BOOT + "'; exit 0\n");
    boot();
    assertTrue(log(), log().contains("cohost=all") && log().contains("cohost_park_us=150") && !log().contains("运行模式：安全模式"));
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
