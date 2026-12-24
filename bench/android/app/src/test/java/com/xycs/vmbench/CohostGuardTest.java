package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** 同址保护的判定；RunMode 里「同址加速」补参数的规则 */
public class CohostGuardTest {
  private static final List<String> NONE = Collections.emptyList(), SVC = Arrays.asList("系统调用直达");
  private static final String PANIC = "Kernel panic - not syncing: Attempted to kill init!";

  private static List<String> l(String s) {
    return new ArrayList<>(Arrays.asList(s.trim().split("\\s+")));
  }

  @Test public void anAcceleratedBootThatBreaksTurnsThemOffOnce() {
    for (String line : new String[] {PANIC, "[   33.1] " + PANIC, "cohost: lost pid 88 (zygote64): step=spawn err=-11",
        "[   13.4] cohost: lost pid 812 (RenderThread): step=thread err=-1011, see fault #1",
        "cohost: borrower 4242 (pid 9 comm init cpu 0) died: signal 11", "cohost: borrower host pid 1 of pid 2 died: wait status 0x9"}) {
      CohostGuard g = new CohostGuard(true, SVC);
      assertEquals(line, CohostGuard.ACCEL_OFF, g.line(line, false));
      assertEquals("一次开机只做一次", CohostGuard.NONE, g.line(PANIC, false));
      assertEquals(CohostGuard.NONE, g.ended(false, "内核"));
    }
    // 开完机以后才崩也算
    CohostGuard g = new CohostGuard(true, SVC);
    g.booted();
    assertEquals(CohostGuard.ACCEL_OFF, g.line(PANIC, false));
    // 没开完进程就没了 / 太久没开完
    assertEquals(CohostGuard.ACCEL_OFF, new CohostGuard(true, SVC).ended(false, "内核"));
    assertEquals(CohostGuard.ACCEL_OFF, new CohostGuard(true, SVC).slow());
    // 附加参数里手写的 cohost=all：选项管不了它，但开关带进来的加速照样要关
    assertEquals(CohostGuard.ACCEL_OFF, new CohostGuard(false, SVC).ended(false, "内核"));
  }

  @Test public void whatTheUserDidIsNotAFailure() {
    CohostGuard g = new CohostGuard(true, SVC);
    assertEquals(CohostGuard.NONE, g.line(PANIC, true));
    assertEquals(CohostGuard.NONE, g.ended(true, "内核"));
    assertEquals(CohostGuard.NONE, new CohostGuard(true, NONE).ended(true, "内核"));
    g = new CohostGuard(true, SVC);
    g.booted();
    assertEquals("开完机以后正常停", CohostGuard.NONE, g.ended(false, "启动完成"));
    assertEquals(CohostGuard.NONE, g.slow());
  }

  /** 控制台回显自动诊断的命令、系统里提到这些字的行都不算 */
  @Test public void echoesAndHarmlessLinesDoNotCount() {
    CohostGuard g = new CohostGuard(true, SVC);
    for (String line : new String[] {"echo 内核警告：; dmesg|grep -E \"to user space \\(|stale|cohost: lost\"|cut -c1-200|tail -5",
        "cohost: watchdog: host paused 9s", "[   13.4] cohost: fault #1: lost: signal 11 code 1 addr 0x0 pc 0x0", "cohost: heartbeat lost 0 died 0", "cohost: policy all, spawner tid 3", "W/x: Kernel panic text", ""})
      assertEquals(line, CohostGuard.NONE, g.line(line, false));
  }

  @Test public void twoUnfinishedCohostBootsInARowMeanSafeModeOnce() {
    int n = 0;
    CohostGuard g = new CohostGuard(true, NONE);
    assertEquals("不带加速时一行日志不下结论", CohostGuard.NONE, g.line(PANIC, false));
    n = CohostGuard.nextFails(n, g.ended(false, "内核"));
    assertFalse(CohostGuard.safeNow(n));
    n = CohostGuard.nextFails(n, new CohostGuard(true, NONE).ended(false, "内核"));
    assertTrue(CohostGuard.safeNow(n));
    // 中间开成过一次就从头数；太久没开完、后来又开完了也清零
    assertEquals(0, CohostGuard.nextFails(1, new CohostGuard(true, NONE).booted()));
    g = new CohostGuard(true, NONE);
    n = CohostGuard.nextFails(0, g.slow());
    assertEquals(1, n);
    assertEquals("同一次开机不数两遍", CohostGuard.NONE, g.ended(false, "内核"));
    assertEquals(0, CohostGuard.nextFails(n, g.booted()));
    // 安全模式的开机不影响次数
    assertEquals(1, CohostGuard.nextFails(1, new CohostGuard(false, NONE).ended(false, "内核")));
    assertEquals(1, CohostGuard.nextFails(1, new CohostGuard(false, NONE).booted()));
    // 带着加速没开完：怪加速，不算同址模式的
    assertEquals(1, CohostGuard.nextFails(1, new CohostGuard(true, SVC).ended(false, "内核")));
  }

  @Test public void bootsThatOnlyTestAreNotWatched() {
    assertTrue(CohostGuard.testBoot(l("cohost=all vm.cohost_selftest=/cohost-hello vm.cohost_selftest_poweroff")));
    assertTrue(CohostGuard.testBoot(l("cohost=all vm.gpu.selftest=only")));
    assertFalse(CohostGuard.testBoot(l("cohost=all vm.gpu.selftest=1 cohost_test=20")));
  }

  /** 这些话会写进 last.log：不能被诊断摘要当成崩溃 */
  @Test public void ourOwnWordsAreNotCrashes() {
    CohostGuard g = new CohostGuard(true, SVC);
    g.line("cohost: borrower 4242 (pid 9 comm init cpu 0) died: signal 11", false);
    for (String t : new String[] {CohostGuard.accelText("主力机", g.why(), SVC), CohostGuard.accelText("主力机", CohostCheck.fatal(PANIC), SVC),
        CohostGuard.failText("主力机", "还没开完机虚拟机就停了，停在「内核」", 2), CohostGuard.safeText("主力机"), CohostGuard.killedText("x")}) {
      assertFalse(t, LogDigest.isCrash(CohostGuard.TAG + t));
      assertFalse(t, t.contains("同址加速："));  // 那是「这次开着哪些」那一行的开头
      CohostGuard.Note n = CohostGuard.Note.parse(new CohostGuard.Note(5, "a", t).toText());
      assertEquals(t, n.text);
      assertEquals("a", n.vm);
    }
    assertNull(CohostGuard.Note.parse(null));
    assertNull(CohostGuard.Note.parse("x"));
  }

  @Test public void switchesOnlyGoInWithCohostAll() {
    RunMode.Switches all = k -> !k.equals(RunMode.TLB_BATCH_PREF);
    List<String> co = l("mem=1M kimage=shared cohost_layout=1 cohost=all"), cmd = new ArrayList<>(co);
    assertEquals("[系统调用直达, 新进程按需映射, 模板进程, 少睡多等]", RunMode.injectAccel(all, cmd, l("")).toString());
    assertEquals("[cohost_svc=1, cohost_lazy=1, cohost_around=16, um_tlb_batch=1, cohost_tmpl=1, cohost_park_us=150, um_idle_poll_us=150, cohost_prewake=1]",
        cmd.subList(4, cmd.size()).toString());
    // 安全模式、附加参数改掉了同址、自定义同址：一个都不补
    for (String[] x : new String[][] {{"mem=1M", ""}, {"mem=1M cohost=all", "cohost=off"}, {"mem=1M cohost=all", "cohost=/cohost-hello"}}) {
      cmd = l(x[0]);
      assertTrue(RunMode.injectAccel(all, cmd, l(x[1])).isEmpty());
      assertEquals(l(x[0]), cmd);
    }
    // 附加参数里手写 cohost=all 也算；写了的 key 以它为准，被它整项盖掉的不算开关带的
    cmd = l("mem=1M");
    assertEquals("[新进程按需映射, 模板进程, 少睡多等]", RunMode.injectAccel(all, cmd, l("cohost=all cohost_svc=0 cohost_around=4")).toString());
    assertFalse(cmd.toString(), cmd.contains("cohost_svc=1") || cmd.contains("cohost_around=16"));
    // 都关着：命令行一个字不变
    cmd = new ArrayList<>(co);
    assertTrue(RunMode.injectAccel(k -> false, cmd, l("")).isEmpty());
    assertEquals(co, cmd);
    // 旧的「宿主 mmap 批量」先补过了：不重复，两个名字都在（出问题一起关）
    cmd = new ArrayList<>(co);
    RunMode.injectKnobs(true, RunMode.TLB_BATCH_ARGS, cmd, l(""));
    assertEquals("[新进程按需映射, 宿主 mmap 批量]", RunMode.injectAccel(k -> k.equals("accelLazy") || k.equals("tlbBatch"), cmd, l("")).toString());
    assertEquals(1, Collections.frequency(cmd, "um_tlb_batch=1"));
  }

  /** 「只同步改过的页」是修复不是加速：默认开、什么都不带；关掉才带 cohost_sync=0，只在同址模式带 */
  @Test public void syncSwitchOnlyAddsItsArgWhenOffInCohostedMode() {
    List<String> cmd = l("mem=1M cohost=all");
    assertFalse(RunMode.injectSyncOff(true, cmd, l("")));
    assertEquals(l("mem=1M cohost=all"), cmd);
    assertTrue(RunMode.injectSyncOff(false, cmd, l("")));
    assertEquals(l("mem=1M cohost=all cohost_sync=0"), cmd);
    assertFalse("不重复", RunMode.injectSyncOff(false, cmd, l("")));
    for (String[] x : new String[][] {{"mem=1M", ""}, {"mem=1M cohost=off", ""}, {"mem=1M cohost=all", "cohost=off"}, {"mem=1M cohost=all", "cohost_sync=1"}}) {
      cmd = l(x[0]);
      assertFalse(RunMode.injectSyncOff(false, cmd, l(x[1])));
      assertEquals(l(x[0]), cmd);
    }
    cmd = l("mem=1M");
    assertTrue("手写的同址也算", RunMode.injectSyncOff(false, cmd, l("cohost=/cohost-hello")));
    for (RunMode.Accel a : RunMode.ACCEL) assertFalse(a.pref.equals(RunMode.SYNC_PREF) || a.args.contains(RunMode.SYNC_OFF_ARG));
    assertNull(RunMode.syncNote(l("cohost=all")));
    assertNull(RunMode.syncNote(l("cohost=all cohost_sync=1")));
    String n = RunMode.syncNote(l("cohost=all cohost_sync=0"));
    assertNull("不混进加速那行", RunMode.accelNote(l("cohost=all cohost_sync=0")));
    String d = LogDigest.digest(Arrays.asList(n), "dev", null, 0);
    assertTrue(d, d.contains("同址同步：「只同步改过的页」关着（cohost_sync=0）"));
    assertFalse(LogDigest.digest(Arrays.asList("x"), "dev", null, 0).contains("同址同步"));
  }

  @Test public void theLogLineSaysWhichAreOn() {
    assertNull(RunMode.accelNote(l("cohost=all")));
    assertNull("旧开关单独开时写在 fork 实验那行", RunMode.accelNote(l("cohost=all um_tlb_batch=1")));
    assertNull(RunMode.accelNote(l("cohost=all cohost_svc=0 cohost_prewake=0")));
    assertEquals("系统调用直达（cohost_svc=2）、新进程按需映射（cohost_lazy=1 cohost_around=16 um_tlb_batch=1）",
        RunMode.accelNote(l("cohost=all cohost_svc=2 cohost_lazy=1 cohost_around=16 um_tlb_batch=1")));
    // 摘要的启动信息里有这一行；没有时不说「没出现」
    String d = LogDigest.digest(Arrays.asList("同址加速：系统调用直达（cohost_svc=1）"), "dev", null, 0);
    assertTrue(d, d.contains("同址加速：系统调用直达（cohost_svc=1）"));
    assertFalse(LogDigest.digest(Arrays.asList("x"), "dev", null, 0).contains("同址加速"));
  }
}
