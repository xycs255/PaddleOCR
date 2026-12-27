package com.xycs.vmbench;

import static com.xycs.vmbench.QuickStart.After.AGAIN;
import static com.xycs.vmbench.QuickStart.After.BACK;
import static com.xycs.vmbench.QuickStart.After.DONE;
import static com.xycs.vmbench.QuickStart.After.KEEP;
import static org.junit.Assert.assertArrayEquals;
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
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 「用快速模式开吗」：什么时候问、同意以后命令行对不对、开不成退回安全模式（和一直用安全模式的一字不差）。内核是一个 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class QuickStartTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String INIT = "echo 'init second stage started'; ", DESK = "echo sys.boot_completed=1; ", PANIC = "echo 'Kernel panic - not syncing: z'; exit 134";
  private static final String[] FAST = {"cohost=all", "kimage=shared", "cohost_layout=1", "cohost_svc=1", "cohost_lazy=1", "cohost_tmpl=1", "cohost_prewake=1", "um_soft_ipi=1", "um_anon_contig=1", "um_host_huge=1"};
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "quicklib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    HostFacts.setReaderForTest(k -> "false");
    QuickStart.armForTest = true;
    open();
    c = store.create("第一台");
    e.quickMade(c);
  }

  @After public void tearDown() {
    HostFacts.setReaderForTest(null);
    QuickStart.armForTest = null;
    QuickStart.socForTest = null;
  }

  /** App 重新打开 */
  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    if (c != null) c = store.find(c.id);
  }

  /** 快速模式的开机走 fast，安全模式的走 safe */
  private void kernel(String fast, String safe) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nn=$(wc -l <" + lib + "/boots)\ncase \" $* \" in *' cohost=all '*) " + fast + ";; *) " + safe + ";; esac\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  /** 等着「su 0 reboot」、关机的 */
  private static final String WAIT = "while read x; do case \"$x\" in *'su 0 reboot'*) exit 99;; *'reboot -p'*) echo 'reboot: Power down'; exit 0;; esac; done";

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  private void idle() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private void until(String what, java.util.function.BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 1500 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what + "：" + e.stage + " " + e.status, ok.getAsBoolean());
  }

  /** 时间一步一步走，中间让虚拟机那条线程跟上 */
  private void pass(long ms) throws Exception {
    for (long t = 0; t < ms; t += 5000) {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000));
      Thread.sleep(3);
    }
  }

  private String state() {
    return store.prefs().getString(QuickStart.PREF, null);
  }

  private static boolean has(String cmd, String a) {
    return Arrays.asList(cmd.trim().split("\\s+")).contains(a);
  }

  private void isFast(String cmd) {
    for (String a : FAST) assertTrue(a + "：" + cmd, has(cmd, a));
  }

  private void allBack() {
    assertEquals(0, e.runMode());
    for (RunMode.Accel a : RunMode.ACCEL) assertFalse(a.pref, store.prefs().getBoolean(a.pref, false));
    assertFalse("不再问", e.quickAsk(c));
  }

  /** 从来没问过、一直用安全模式的人，这台的命令行 */
  private String plain() throws Exception {
    android.content.SharedPreferences.Editor ed = store.prefs().edit().remove("runMode").remove("cohostGuardNote").putString(QuickStart.PREF, QuickStart.OLD);
    for (RunMode.Accel a : RunMode.ACCEL) ed.remove(a.pref);
    ed.commit();
    new File(lib, "boots").delete();
    e.start(c);
    idle();
    return boots()[0];
  }

  // ---- 问不问 ----

  private static QuickStart.Facts facts() {
    QuickStart.Facts f = new QuickStart.Facts();
    f.arm64 = true;
    f.limitOff = true;
    return f;
  }

  @Test public void whoIsAsked() {
    String s = QuickStart.made(null, "a", 1, false);
    assertTrue(QuickStart.ask(s, "a", facts()));
    assertFalse("别的那台", QuickStart.ask(s, "b", facts()));
    java.util.List<java.util.function.Consumer<QuickStart.Facts>> no = Arrays.asList(f -> f.arm64 = false, f -> f.limitOff = false, f -> f.limitOff = null,
        f -> f.chosen = true, f -> f.maker = true, f -> f.gpuPass = true, f -> f.booted = true, f -> f.failed = true);
    for (int i = 0; i < no.size(); i++) {
      QuickStart.Facts f = facts();
      no.get(i).accept(f);
      assertFalse("" + i, QuickStart.ask(s, "a", f));
    }
    for (String t : new String[] {null, QuickStart.OLD, QuickStart.NO, QuickStart.DONE, QuickStart.BACK, QuickStart.SEEN, QuickStart.tryOn("a")}) {
      assertFalse(t, QuickStart.ask(t, "a", facts()));
      if (t != null) assertEquals("定了的不再变", t, QuickStart.made(t, "a", 1, false));
      if (t != null) assertEquals(t, QuickStart.atOpen(t, true, true));
    }
    assertEquals("不是第一台", QuickStart.OLD, QuickStart.made(null, "a", 2, false));
    assertEquals("自己选过", QuickStart.OLD, QuickStart.made(null, "a", 1, true));
    assertEquals(QuickStart.OLD, QuickStart.atOpen(null, true, false));
    assertEquals(QuickStart.OLD, QuickStart.atOpen(null, false, true));
    assertNull(QuickStart.atOpen(null, false, false));
  }

  @Test public void onlyTestedChipsAreRecommended() {
    assertTrue(QuickStart.text("SM8750").contains("推荐"));
    for (String s : new String[] {null, "", "SM8550", "MT6991", "Tensor G5"}) {
      assertFalse(s, QuickStart.text(s).contains("推荐"));
      assertTrue(QuickStart.text(s).contains("还没试过"));
    }
    for (String s : new String[] {null, "SM8750"}) assertTrue(QuickStart.text(s).contains("自动换回安全模式") && QuickStart.text(s).contains("恶意 App"));
  }

  /** 老用户：以前就有虚拟机，或者选过运行方式、开过加速、手写过参数 */
  @Test public void oldUsersAreNeverAsked() throws Exception {
    assertTrue(e.quickAsk(c));
    open();
    assertTrue("还没开过，重开 App 以后照样问", e.quickAsk(c));
    store.prefs().edit().remove(QuickStart.PREF).commit();
    open();
    assertEquals(QuickStart.OLD, state());
    assertFalse(e.quickAsk(c));
    assertFalse(store.prefs().contains("runMode"));
    for (int i = 0; i < 4; i++) {
      StoreFixture.fresh();
      c = null;
      open();
      android.content.SharedPreferences.Editor ed = store.prefs().edit();
      if (i == 0) ed.putInt("runMode", 0);
      if (i == 1) ed.putBoolean("accelSvc", true);
      if (i == 2) ed.putString("extraArgs", "cohost=off");
      ed.commit();
      c = store.create("新的");
      e.quickMade(c);
      assertEquals("" + i, i == 3, e.quickAsk(c));
    }
    e.quickSettled();
    e.setRunMode(0);
    assertFalse("自己在设置里选了", e.quickAsk(c));
    VmConfig b = store.create("第二台");
    e.quickMade(b);
    assertFalse(e.quickAsk(b));
  }

  @Test public void thePhoneMustBeReady() throws Exception {
    HostFacts.setReaderForTest(k -> "true");
    assertFalse("没停用子进程限制", e.quickAsk(c));
    HostFacts.setReaderForTest(k -> "");
    assertFalse("查不到", e.quickAsk(c));
    HostFacts.setReaderForTest(k -> "false");
    QuickStart.armForTest = false;
    assertFalse(e.quickAsk(c));
    QuickStart.armForTest = true;
    assertTrue(e.quickAsk(c));
    kernel("exit 0", INIT + DESK + "exit 0");
    e.start(c);
    idle();
    assertFalse("已经用安全模式开过了", e.quickAsk(c));
  }

  /** 不用：什么都不变，也不再问 */
  @Test public void sayingNoChangesNothing() throws Exception {
    Map<String, Object> was = new TreeMap<>(store.prefs().getAll());
    e.quickNo();
    Map<String, Object> now = new TreeMap<>(store.prefs().getAll());
    assertEquals(QuickStart.NO, now.remove(QuickStart.PREF));
    was.remove(QuickStart.PREF);
    assertEquals(was, now);
    assertFalse(e.quickAsk(c));
    kernel("exit 7", INIT + DESK + "exit 0");
    e.start(c);
    idle();
    String[] b = boots();
    assertEquals(1, b.length);
    assertEquals(plain(), b[0]);
    open();
    assertFalse(e.quickAsk(c));
    assertEquals(QuickStart.OLD, state());  // plain() 写的
  }

  // ---- 同意以后 ----

  @Test public void whatHappensAfterEachEnd() {
    for (BootVerdict.Kind k : BootVerdict.Kind.values()) {
      boolean host = k == BootVerdict.Kind.HOST_KILLED, data = k == BootVerdict.Kind.DATA_ERROR || k == BootVerdict.Kind.WIPE_REQUEST, ask = k == BootVerdict.Kind.ASKED;
      for (boolean restart : new boolean[] {false, true}) {
        String at = k + " " + restart;
        assertEquals(at, host || data ? BACK : ask ? KEEP : AGAIN, QuickStart.after(k, false, restart, false, false, false, false, false));
        assertEquals("App 自己重启它的：" + at, AGAIN, QuickStart.after(k, false, restart, false, true, true, false, false));
        assertEquals("用户早早停了：" + at, KEEP, QuickStart.after(k, false, restart, true, false, false, false, false));
        assertEquals("看得出不行才停的：" + at, BACK, QuickStart.after(k, false, restart, true, true, false, false, false));
        assertEquals(at, DONE, QuickStart.after(k, true, restart, true, false, false, false, true));
        assertEquals("用了一阵才出事：" + at, DONE, QuickStart.after(k, true, restart, false, false, false, false, false));
        assertEquals("刚到桌面就停：" + at, ask ? DONE : host ? KEEP : restart ? AGAIN : BACK, QuickStart.after(k, true, restart, false, false, false, false, true));
      }
      assertEquals(DONE, QuickStart.after(k, true, false, false, false, false, true, true));
    }
  }

  @Test public void yesMeansFastWithAllSevenAndThenItStays() throws Exception {
    e.quickYes(c);
    assertEquals(1, e.runMode());
    kernel(INIT + DESK + WAIT, "exit 7");
    e.start(c);
    until("到桌面", () -> e.stage >= VmEngine.DONE);
    isFast(boots()[0]);
    assertTrue(state().startsWith("try:"));
    pass(VmEngine.STEADY_MS - 60_000);
    assertTrue("还没到时候", state().startsWith("try:"));
    pass(120_000);
    assertEquals(QuickStart.DONE, state());
    e.forceStop();
    idle();
    assertEquals(1, e.runMode());
    assertNull(e.quickSay(c));
    // 开好过以后再出事，照平常的自动恢复，不替用户换运行方式
    kernel(INIT + PANIC, INIT + DESK + "exit 0");
    e.start(c);
    idle();
    assertTrue(boots().length > 2);
    assertEquals(1, e.runMode());
  }

  /** 同意 → 快速模式没开成 → 自己换回安全模式，只多开一次，命令行和从来没试过的一字不差；设置也换回来 */
  @Test public void itFallsBackToExactlySafeMode() throws Exception {
    String[] ends = {PANIC, "echo \"init: critical process 'zygote' exited 4 times before boot completed\"; echo 'init: InitFatalReboot: signal 6'; exit 99",
        "echo \"init: Service bpfloader has 'reboot_on_failure' option and failed, shutting down system.\"; echo \"init: Got shutdown_command 'reboot,bpfloader-fail' Calling HandlePowerctlMessage()\"; exit 99", "exit 1"};
    for (String end : ends) {
      store.prefs().edit().remove(QuickStart.PREF).remove("runMode").remove("cohostGuardNote").commit();
      for (RunMode.Accel a : RunMode.ACCEL) store.prefs().edit().remove(a.pref).commit();
      c.lastRun = 0;
      e.quickMade(c);
      assertTrue(end, e.quickAsk(c));
      e.quickYes(c);
      kernel((end.equals("exit 1") ? "" : INIT) + end, INIT + DESK + "exit 0");
      e.start(c);
      idle();
      String[] b = boots();
      assertEquals(end + Arrays.toString(b), 2, b.length);
      isFast(b[0]);
      assertFalse(b[1], b[1].contains("cohost=") || b[1].contains("kimage="));
      allBack();
      assertEquals(QuickStart.BACK, state());
      assertTrue(e.quickSay(c), e.quickSay(c).startsWith("快速模式没开成（") && e.quickSay(c).endsWith("），已经换回安全模式"));
      VmConfig other = store.create("别的");
      assertNull("别的虚拟机的页面上不说", e.quickSay(other));
      store.delete(other);
      assertNull("不记成这台以后怎么开", e.recovery(c));
      assertNull(e.selinuxRecord(c));
      String log = new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
      assertTrue(log, log.contains("第一次用快速模式") || end.equals("exit 1") || log.contains("运行模式：安全模式"));
      e.quickSeen();
      assertNull(e.quickSay(c));
      assertEquals(plain(), b[1]);
    }
  }

  /** 安全模式也开不成：接着走平常的自动恢复，次数从头数 */
  @Test public void safeModeFailingTooIsTheUsualRecovery() throws Exception {
    e.quickYes(c);
    kernel(INIT + PANIC, INIT + PANIC);
    e.start(c);
    idle();
    String[] b = boots();
    assertTrue(b.length + "", b.length >= 3 && b.length <= 5);
    isFast(b[0]);
    for (int i = 1; i < b.length; i++) assertFalse(b[i].contains("cohost="));
    allBack();
    assertEquals(VmEngine.ERR, e.level);
  }

  /** 反复崩、停在那儿不动：App 自己重启它，不用等用户 */
  @Test public void loopsAndDeadEndsRestartByThemselves() throws Exception {
    String loop = INIT + "echo \"init: starting service 'zygote'...\"; for i in 1 2 3 4 5 6 7 8; do echo \"[   $((20 + i * 3)).000000] init: Service 'zygote' (pid $((400 + i))) received signal 6\"; done; " + WAIT;
    kernel(loop, INIT + DESK + "exit 0");
    e.quickYes(c);
    e.start(c);
    idle();
    String[] b = boots();
    assertEquals(Arrays.toString(b), 2, b.length);
    isFast(b[0]);
    assertFalse(b[1].contains("cohost="));
    allBack();
    assertTrue(e.quickSay(c), e.quickSay(c).contains("快速模式没开成"));
  }

  /** 十分钟没到桌面：还在往前走就等，停住三分钟才重启。它自己不理重启就停掉 */
  @Test public void tooSlowRestartsOnceItStopsMoving() throws Exception {
    File go = new File(lib, "go");
    kernel(INIT + "while [ ! -e " + go + " ]; do sleep 0.02; done; echo \"init: started service 'zygote' has pid 401\"; while :; do sleep 0.05; done", INIT + DESK + "exit 0");
    e.quickYes(c);
    e.start(c);
    until("起来了", () -> e.stage >= 1);
    pass(CohostGuard.SLOW_MS - 60_000);
    int was = e.stage;
    assertTrue(go.createNewFile());
    until("往前走了", () -> e.stage > was);
    pass(90_000);
    assertEquals("还在往前走", 1, boots().length);
    pass(SelinuxMode.STILL_MS);
    pass(40_000);
    idle();
    String[] b = boots();
    assertEquals(2, b.length);
    assertFalse(b[1].contains("cohost="));
    allBack();
    assertTrue(e.quickSay(c), e.quickSay(c).contains("分钟还没到桌面"));
  }

  /** 自己一直重启的，由平常的规矩数次数；数完还不行，再换回安全模式 */
  @Test public void rebootingForeverEndsInSafeMode() throws Exception {
    kernel(INIT + "echo \"init: Received sys.powerctl='reboot,userrequested' from pid: 77 (reboot)\"; exit 99", INIT + DESK + "exit 0");
    e.quickYes(c);
    e.start(c);
    idle();
    String[] b = boots();
    assertTrue(Arrays.toString(b), b.length > 2);
    for (int i = 0; i < b.length - 1; i++) isFast(b[i]);
    assertFalse(b[b.length - 1].contains("cohost="));
    allBack();
  }

  /** 手机杀的：马上再开多半又被杀，只换回安全模式，等用户再点 */
  @Test public void killedByThePhone() throws Exception {
    kernel(INIT + "kill -9 $$", INIT + DESK + "exit 0");
    e.quickYes(c);
    e.start(c);
    idle();
    assertEquals(1, boots().length);
    allBack();
    assertTrue(e.status, e.status.contains("已经换回安全模式"));
    e.start(c);
    idle();
    assertFalse(boots()[1].contains("cohost="));
  }

  /** 用户早早停了不算；自己改了运行方式的，开不成也不替他换 */
  @Test public void stoppingEarlyAndChoosingByHand() throws Exception {
    kernel(INIT + "exec sleep 60", "exit 0");
    e.quickYes(c);
    e.start(c);
    until("起来了", () -> e.stage >= 1);
    e.forceStop();
    idle();
    assertEquals(1, e.runMode());
    assertTrue(state().startsWith("try:"));
    e.quickSettled();
    e.setRunMode(1);
    kernel(INIT + PANIC, INIT + PANIC);
    e.start(c);
    idle();
    assertEquals(1, e.runMode());
    assertTrue(store.prefs().getBoolean("accelSvc", false));
    assertNull(e.quickSay(null));
  }

  /** 刚到桌面内核就崩：不替用户再开，下次用安全模式 */
  @Test public void crashingRightAfterTheDesktop() throws Exception {
    kernel(INIT + DESK + "sleep 0.2; " + PANIC, INIT + DESK + "exit 0");
    e.quickYes(c);
    e.start(c);
    idle();
    assertEquals(1, boots().length);
    allBack();
    assertTrue(e.quickSay(c), e.quickSay(c).startsWith("快速模式到了桌面又停了"));
  }

  /** 还没开完整个 App 就没了：再打开时已经换回安全模式。用户自己划掉的不算 */
  @Test public void theAppDyingDuringTheBoot() throws Exception {
    e.quickYes(c);
    store.prefs().edit().putString("accelBooting", "直达").commit();
    open();
    allBack();
    assertTrue(e.quickSay(c), e.quickSay(c).contains("还没开完 App 就没了"));
    assertNotNull(e.guardNote());
    kernel("exit 7", INIT + DESK + "exit 0");
    e.start(c);
    idle();
    String b = boots()[0];
    assertFalse(b.contains("cohost="));
    assertArrayEquals(new String[] {plain()}, new String[] {b});
  }
}
