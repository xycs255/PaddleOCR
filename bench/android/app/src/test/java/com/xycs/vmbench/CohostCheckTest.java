package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** 同址逐项测试的步骤、读日志、判定、表格、存盘，和用真的 sh 进程跑完整套（不开虚拟机） */
public class CohostCheckTest {
  private static final String GOOD_SPEED = "cohost-speed: getpid: ok\nSPEED getpid 400\nSPEED fork 2000000\nSPEED-STAT svc hit 12\n"
      + "cohost-speed: 9 checks, 0 failed\nvinit: selftest exit 42\nreboot: Power down";

  private static CohostCheck.Judge feed(String id, String text) {
    CohostCheck.Judge j = new CohostCheck.Judge(CohostCheck.step(id), new HashSet<>());
    for (String l : text.split("\n")) j.line(l);
    return j;
  }

  private static CohostCheck.Result ended(String id, String text) {
    return feed(id, text).result(CohostCheck.ENDED, 0, 12_000);
  }

  @Test public void stepsAndTheirCommandLines() {
    List<String> ids = new ArrayList<>();
    for (CohostCheck.Step s : CohostCheck.STEPS) ids.add(s.id);
    assertEquals("[safe, base-hello, base, accelSvc, accelLazy, accelTmpl, accelWait, accelIpi, accelContig, accelHuge, all, all-hello]", ids.toString());
    assertEquals("[vm.cohost_selftest=/cohost-speed, vm.cohost_selftest_poweroff]", CohostCheck.step("safe").cmdline().toString());
    assertEquals("[kimage=shared, cohost_layout=1, cohost=all, vm.cohost_selftest=/cohost-hello, vm.cohost_selftest_poweroff]",
        CohostCheck.step("base-hello").cmdline().toString());
    // 测试程序不在只读文件系统上：改写要用 2，正式开机才是 1
    assertEquals(Arrays.asList("cohost_svc=2"), CohostCheck.step("accelSvc").args);
    assertEquals("[cohost_svc=2, cohost_lazy=1, cohost_around=16, um_tlb_batch=1, cohost_tmpl=1, cohost_park_us=150, um_idle_poll_us=150, cohost_prewake=1, um_soft_ipi=1, um_anon_contig=1, um_host_huge=1]",
        CohostCheck.step("all").args.toString());
    // 功能那一步核对「IPI 放开了」记得对不对，速度的那几步不核对
    assertEquals(CohostCheck.step("all").args.toString().replace("um_soft_ipi=1", "um_soft_ipi=2"), CohostCheck.step("all-hello").args.toString());
    assertEquals("[um_soft_ipi=1]", CohostCheck.step("accelIpi").args.toString());
    for (CohostCheck.Step s : CohostCheck.STEPS) for (String a : s.cmdline()) assertFalse(a, a.startsWith("ubd"));
  }

  @Test public void good() {
    CohostCheck.Result r = ended("base", "cohost: policy all, spawner tid 9\n" + GOOD_SPEED);
    assertEquals(r.why, CohostCheck.OK, r.state);
    assertEquals("9 项检查都对，用了 12 秒", r.why);
    assertEquals("{getpid=400.0, fork=2000000.0}", r.ns.toString());
    assertEquals("[svc hit 12]", r.stats.toString());
    assertTrue(r.lines.isEmpty());
    // 安全模式那步不要求同址；hello 没有检查数
    assertEquals(CohostCheck.OK, ended("safe", GOOD_SPEED).state);
    assertEquals("都对，用了 12 秒", ended("base-hello", "cohost: policy all, x\nvinit: selftest exit 42").why);
  }

  @Test public void eachWayToFail() {
    String co = "cohost: policy all, spawner tid 9\n";
    String[][] t = {
        {"vinit: selftest exit 43", "测试程序说有不对的（退出码 43）"},
        {"cohost-speed: pipe: WRONG got 3\ncohost-speed: 9 checks, 1 failed\nvinit: selftest exit 1", "测试程序说有不对的（退出码 1，9 项里 1 项不对）"},
        {"vinit: selftest signal 11", "测试程序被信号 11 结束了"},
        {"[   12.500000] Kernel panic - not syncing: x", "内核停了（panic）"},
        {"cohost: lost pid 74 (busybox): step=exec err=-12\nvinit: selftest exit 42", "丢了一个同址进程（lost）"},
        {"cohost: borrower 812 (pid 60 comm cohost-speed cpu 1) died: signal 31\nKernel panic - not syncing: gone", "同址进程的宿主进程死了（borrower）"},
        {"cohost: borrower host pid 812 of pid 60 died: wait status 0x1f\nvinit: selftest exit 42", "同址进程的宿主进程死了（borrower）"},
        {"cohost: watchdog: cpu1 stalled 30s, threads follow\ncohost: watchdog: thread 5/6 pc\nvinit: selftest exit 42", "有 CPU 卡住不动了（看门狗）"},
        {"vinit: selftest exec /cohost-speed 失败（No such file）\nvinit: selftest exit 127", "测试程序 /cohost-speed 没起来（这个 APK 里可能没有它）"},
        {"vinit: 第一阶段开始", "没等到结果，虚拟机就停了（退出码 0）"},
    };
    for (String[] x : t) {
      CohostCheck.Result r = ended("base", co + x[0]);
      assertEquals(x[0], CohostCheck.FAIL, r.state);
      assertEquals(x[0], x[1], r.why);
      assertFalse(x[0], r.lines.isEmpty());
    }
    // 退出码 42 但有不对的行；没进同址；被系统杀
    assertEquals("退出码是好的，但有不对的行，2 项里 1 项不对", ended("base", co + "cohost-speed: a: WRONG\ncohost-speed: 2 checks, 1 failed\nvinit: selftest exit 42").why);
    assertEquals("没进同址模式，这一步不算数", ended("base", GOOD_SPEED).why);
    assertEquals("被手机系统杀掉了", feed("base", co).result(CohostCheck.ENDED, 137, 1).why);
    // 超时和关不了机：带上已经看到的原因
    CohostCheck.Result r = feed("base", co + "cohost: watchdog: cpu1 stalled 30s, threads follow").result(CohostCheck.LATE, -1, 240_000);
    assertEquals(CohostCheck.TIMEOUT, r.state);
    assertEquals("4 分钟没测完；有 CPU 卡住不动了（看门狗）", r.why);
    r = feed("base", co + GOOD_SPEED).result(CohostCheck.STUCK, -1, 60_000);
    assertEquals(CohostCheck.FAIL, r.state);
    assertEquals("测完了，但关不了机（20 秒没退出）", r.why);
  }

  @Test public void harmlessLinesAreNotFailures() {
    CohostCheck.Result r = ended("base", "cohost: policy all, spawner tid 9\ncohost: watchdog on, a CPU stalled for 30s is dumped\n"
        + "cohost: watchdog: host paused 12s\ncohost: heartbeat 60s switches 81234 spawns 912 | cpu0 1234/1240 ticks 14980 | cpu1 kernel ticks 14011\n" + GOOD_SPEED);
    assertEquals(r.why, CohostCheck.OK, r.state);
    assertEquals("[手机把虚拟机晾了一会儿（12s），这一步的速度不准]", r.notes.toString());
  }

  /** 内核（7.2）自己报警告和卡住的原文：警告留意一下，卡住算没过 */
  @Test public void kernelWarningsAndLockupsAreSeen() {
    String co = "cohost: policy all, spawner tid 9\n";
    String w = "WARNING: arch/um/kernel/tlb.c:1205 at um_cohost_shootdown+0x1a0/0x2c0, CPU#1: cohost-speed/61";
    CohostCheck.Result r = ended("base", co + "[   12.500000] ------------[ cut here ]------------\n[   12.500001] " + w + "\n" + GOOD_SPEED);
    assertEquals(CohostCheck.OK, r.state);
    assertEquals("[" + w + "]", r.notes.toString());
    String[][] t = {
        {"watchdog: BUG: soft lockup - CPU#0 stuck for 26s! [cohost-speed:61]", "有 CPU 卡住太久（soft lockup）"},
        {"INFO: task cohost-speed:61 blocked for more than 20 seconds.", "有进程卡住太久（hung task）"},
        {"INFO: task kworker/u9:2:77 blocked in I/O wait for more than 20 seconds.", "有进程卡住太久（hung task）"},
        {"rcu: INFO: rcu_preempt detected stalls on CPUs/tasks:", "有 CPU 卡住太久（RCU stall）"},
        {"rcu: INFO: rcu_preempt self-detected stall on CPU", "有 CPU 卡住太久（RCU stall）"},
        {"rcu: INFO: rcu_preempt detected expedited stalls on CPUs/tasks: { 1-...D } 60 jiffies s: 8 root: 0x2/.", "有 CPU 卡住太久（RCU stall）"},
    };
    for (String[] x : t) {
      r = ended("accelSvc", co + "[   40.000000] " + x[0] + "\n" + GOOD_SPEED);
      assertEquals(x[0], CohostCheck.FAIL, r.state);
      assertEquals(x[1], r.why);
      assertEquals("[" + x[0] + "]", r.lines.toString());
    }
    // 手机把虚拟机晾过：可能是误报；pid 1 等内核自带的测试不算
    r = ended("base", co + "cohost: watchdog: host paused 40s\n" + t[0][0] + "\n" + GOOD_SPEED);
    assertEquals(CohostCheck.FAIL, r.state);
    assertTrue(r.why, r.why.contains("可能是误报"));
    assertEquals(CohostCheck.OK, ended("base", co + "INFO: task swapper/0:1 blocked for more than 20 seconds.\n" + GOOD_SPEED).state);
  }

  /** 先有一行更具体的，后面才是 panic：原因留前面那个，但也不用再等满 4 分钟 */
  @Test public void panicAfterAMoreSpecificLineStillEndsTheStep() {
    String co = "cohost: policy all, x\n";
    for (String l : new String[] {"cohost: borrower 24011 (pid 61 comm x cpu 1) died: signal 9", "cohost: entry stack overflow: a stack of pid 5 (host pid 6) ran over its end"}) {
      CohostCheck.Judge j = feed("base", co + l);
      assertFalse(j.dead());
      String why = j.result(CohostCheck.STUCK, -1, 1).why;
      j = feed("base", co + l + "\nKernel panic - not syncing: cohost: borrower host pid 24011 is gone under a live task (x)");
      assertTrue(j.dead());
      CohostCheck.Result r = j.result(CohostCheck.STUCK, -1, 1);
      assertEquals(CohostCheck.FAIL, r.state);
      assertEquals(why, r.why);
      assertFalse(r.why.contains("panic"));
    }
  }

  /** 加速的步骤里，基础那步没说过的内核话多半是它自己的提示（退回旧路）；内核不认识的参数也要说 */
  @Test public void whatOnlyThisStepSaysIsNoted() {
    CohostCheck.Judge base = feed("base", "cohost: policy all, x\ncohost: some usual 12 thing\n" + GOOD_SPEED);
    CohostCheck.Judge j = new CohostCheck.Judge(CohostCheck.step("accelTmpl"), base.said());
    for (String l : ("cohost: policy all, x\ncohost: some usual 99 thing\ncohost: template: clone failed -11, the old way from now on\n"
        + "Unknown kernel command line parameters \"cohost=all cohost_tmpl=1\", will be passed to user space.\n"
        // 每次都有的心跳（哪个 CPU 借出去了每次不一样），和加速说自己开了的话，不占地方
        + "cohost: heartbeat 60s switches 81234 spawns 912 | cpu0 1234/1240 ticks 14980 | cpu1 kernel ticks 14011\n"
        + "cohost: template process 24010, made in 812 us: borrowers are cloned from it\n"
        + "cohost: wake-ups: cohost_park_us=150 um_idle_poll_us=150 cohost_prewake=1, at most 3 host threads spin at once\n"
        + "cohost: cohost_svc=2: hot libc svcs of all files become branches\n" + GOOD_SPEED).split("\n")) j.line(l);
    CohostCheck.Result r = j.result(CohostCheck.ENDED, 0, 1);
    assertEquals(CohostCheck.OK, r.state);
    assertEquals("[cohost: template: clone failed -11, the old way from now on, 内核不认识 cohost_tmpl，这项等于没开]", r.notes.toString());
    // host 开头的只有这两种是每次都有的
    String bad = "cohost: host pid 812 could not map a guest page: -12 (vm.max_map_count?): all of them unmapped (0), to be mapped again as they are touched";
    r = ended("accelLazy", "cohost: policy all, x\ncohost: host limits: nproc 1/2\ncohost: host VMAs below guest_top: 0, [0x1000, 0x2000) reserved in the kernel process\n" + bad + "\n" + GOOD_SPEED);
    assertEquals("[" + bad + "]", r.notes.toString());
  }

  /** 「关中断不问宿主」：核对的那一步，记错过就没过；没看到核对的结果要说；不核对的那几步没有这回事 */
  @Test public void theCheckedStepLooksAtTheMark() {
    String co = "cohost: policy all, x\n", end = "\nvinit: selftest exit 42";
    CohostCheck.Result r = ended("all-hello", co + "SPEED-STAT soft_ipi mode 2 noted 77 bad 0 at 0x0\ncohost-hello: soft_ipi: 77 IPIs waited for interrupts, the note was wrong 0 times (ok)" + end);
    assertEquals(r.why, CohostCheck.OK, r.state);
    assertTrue(r.notes.toString(), r.notes.isEmpty());
    for (String e : new String[] {end, "\ncohost-hello: soft_ipi: 77 IPIs waited for interrupts, the note was wrong 3 times (WRONG)\nvinit: selftest exit 43"}) {
      r = ended("all-hello", co + "SPEED-STAT soft_ipi mode 2 noted 77 bad 3 at cohost_fault_entry+0x20/0x400" + e);
      assertEquals(CohostCheck.FAIL, r.state);
      assertTrue(r.why, r.why.contains("有 3 次以为信号是放开的"));
      assertTrue(r.lines.toString(), r.lines.toString().contains("cohost_fault_entry"));
    }
    r = ended("all-hello", co + end);
    assertEquals(CohostCheck.OK, r.state);
    assertTrue(r.notes.toString(), r.notes.toString().contains("没看到「关中断不问宿主」的核对结果"));
    r = ended("accelIpi", co + "SPEED-STAT soft_ipi mode 1 noted 77 unchecked\n" + GOOD_SPEED);
    assertEquals(r.why, CohostCheck.OK, r.state);
    assertTrue(r.notes.toString(), r.notes.isEmpty());
  }

  /** 对着 android/cohost/cohost-speed.c 真会打的几行 */
  @Test public void linesOfTheRealProgram() {
    String env = "cohost: policy all, x\ncohost-speed: env: co-hosted, 6 cpus, switches given: cohost=all cohost_svc=2\n"
        + "cohost-speed: env: /proc/cohost has no line for:  svc  park \n";
    String ok = "cohost-speed: seccomp-trap: skipped seccomp: Invalid argument\ncohost-speed: note: threads: 48 threads\nSPEED getpid 95.4\nSPEED-STAT spawn 12 avg 3\n"
        + "cohost-speed: note: ms per check: regs 12\ncohost-speed: 33 checks, 0 failed\nvinit: selftest exit 42";
    CohostCheck.Result r = ended("accelSvc", env + ok);
    assertEquals(r.why, CohostCheck.OK, r.state);
    assertEquals("[内核没有 svc 的计数，cohost_svc 可能没起作用]", r.notes.toString());
    assertEquals("{getpid=95.4}", r.ns.toString());
    assertTrue("基础那步没开它，不用说", ended("base", env + ok).notes.isEmpty());
    r = ended("base", env + "cohost-speed: runner: WRONG hung, killed after 170 s, last in fork-maps: wait\ncohost-speed: 12 checks, 1 failed\nvinit: selftest exit 43");
    assertEquals("测试程序说有不对的（退出码 43，12 项里 1 项不对）", r.why);
    assertEquals("[cohost-speed: runner: WRONG hung, killed after 170 s, last in fork-maps: wait]", r.lines.toString());
  }

  private static CohostCheck.Report sample() {
    CohostCheck.Report rep = new CohostCheck.Report(1_700_000_000_000L, "127", "6 核 4096 MB");
    double[] f = {5, 0, 1, 0.25, 1, 1, 1, 1, 1, 1, 0.2, 0};
    for (int i = 0; i < rep.results.size(); i++) {
      CohostCheck.Result r = rep.results.get(i);
      r.state = CohostCheck.OK;
      r.why = "都对";
      if (f[i] > 0) r.ns.put("getpid", 400 * f[i]);
    }
    rep.end = CohostCheck.Report.DONE;
    return rep;
  }

  @Test public void tableHasNsAndRatioToBase() {
    CohostCheck.Report rep = sample();
    String[] l = rep.table().split("\n");
    assertEquals("[项目, 安全, 基础, 直达, 按需, 模板, 多等, 软关, 整块, 大页, 全部]", Arrays.toString(l[0].trim().split("\\s+")));
    assertEquals("[getpid, 2.0us, ×5.00, 400ns, 100ns, ×0.25, 400ns, ×1.00, 400ns, ×1.00, 400ns, ×1.00, 400ns, ×1.00, 400ns, ×1.00, 400ns, ×1.00, 80ns, ×0.20]", Arrays.toString(l[1].trim().split("\\s+")));
    assertNull(new CohostCheck.Report(1, "1", "").table());
    assertTrue(rep.allPassed());
    rep.results.get(3).state = CohostCheck.SKIP;
    assertFalse(rep.allPassed());
  }

  @Test public void savedTextRoundTripsAndKilledRunIsMarked() {
    CohostCheck.Report rep = sample();
    CohostCheck.Result bad = rep.results.get(4);
    bad.state = CohostCheck.FAIL;
    bad.why = "内核停了（panic）";
    bad.lines.add("Kernel panic\t- x");
    bad.notes.add("n");
    bad.stats.add("lazy 3");
    CohostCheck.Report b = CohostCheck.Report.parse(rep.toText());
    assertEquals(rep.toText(), b.toText());
    assertEquals("[Kernel panic - x]", b.results.get(4).lines.toString());
    assertEquals(rep.table(), b.table());
    assertNull(CohostCheck.Report.parse("v2\t1"));
    assertNull(CohostCheck.Report.parse(""));
    // 存盘时还在测，读出来时没人在测：App 中途没了
    CohostCheck.Report half = new CohostCheck.Report(1, "1", "");
    half.cur = 2;
    assertTrue(half.started(2) && !half.started(3));
    assertTrue(half.settled(true).summary().contains("还在测"));
    half.settled(false);
    assertTrue(half.summary(), half.summary().contains("App 没了"));
    assertTrue(half.results.get(2).why.contains("App 没了"));
    assertFalse(half.allPassed());
  }

  /** v145 存的只有 9 步：结果按名字对上，编号不能拿来指日志或者说「测到这一步时没了」 */
  @Test public void savedByAnOlderVersionWithFewerSteps() {
    CohostCheck.Report rep = sample();
    rep.end = CohostCheck.Report.RUN;
    rep.cur = 7;
    StringBuilder old = new StringBuilder();
    for (String l : rep.toText().split("\n")) if (!l.matches("S\t(accelIpi|accelContig|accelHuge)\t.*")) old.append(l).append('\n');
    CohostCheck.Report r = CohostCheck.Report.parse(old.toString()).settled(false);
    assertEquals(CohostCheck.OK, r.get("all").state);
    assertEquals(CohostCheck.SKIP, r.get("accelIpi").state);
    assertFalse(r.get("accelIpi").why.contains("App 没了"));
    assertTrue(r.summary().contains("App 没了"));
    for (int i = 0; i < r.results.size(); i++) assertFalse(r.started(i));
    assertTrue("这一版自己存的照旧", CohostCheck.Report.parse(rep.toText()).started(7));
  }

  @Test public void sectionPutsTroubleFirstAndKeepsTheBudget() {
    CohostCheck.Report rep = sample();
    CohostCheck.Result bad = rep.results.get(5);
    bad.state = CohostCheck.FAIL;
    bad.why = "x";
    bad.lines.add("Kernel panic - y");
    for (CohostCheck.Result r : rep.results) for (int i = 0; i < 40; i++) r.stats.add("counter " + i + " 123456789012345678901234567890");
    String s = rep.section(CohostCheck.BUDGET);
    assertTrue(s, s.startsWith("==同址逐项测试==\n"));
    assertTrue(s, s.indexOf("没过 模板进程") < s.indexOf("通过 安全模式对照"));
    assertTrue(s, s.contains("  | Kernel panic - y") && s.contains("×0.25") && !s.contains("略）"));
    assertTrue("" + s.length(), s.length() <= CohostCheck.BUDGET);
    s = rep.section(-5000);
    assertTrue(s, s.length() <= CohostCheck.MIN_BUDGET && s.contains("没过 模板进程"));
    rep.old = true;
    assertTrue(rep.section(9999).contains("这是旧版本的结果，请重测"));
  }

  /** 全过、测速项齐全时，摘要里也要有每项加速自己的计数；放不下时一行一行舍，不是整段 */
  @Test public void countersOfEachSwitchReachTheDigest() {
    CohostCheck.Report rep = sample();
    String[] k = {"svc mode 2 sites 212 shadows 6 slots 212 tramps 1 fast 1812345 slow 1234 fallback 3 refused 0",
        "lazy mode 1 around 16 children 1234 ptes_skipped 1234567 refault_fast 123456 refault_slow 1234 around_pages 123456 around_mmaps 12345 loops 12 fails 0 fallbacks 0 unmap_saved 12345",
        "tlb_mmaps total 123456 old 0 batched 12345 saved 111111",
        "tmpl on 1 pid 24010 vmas 41 clones 1234 fallback 0 deaths 0 retired 0 avg_us 312 max_us 2101",
        "park us 150 hits 12345 misses 1234 short 0; idle_poll us 150 hits 12345 misses 1234 ns 123456789; prewake 1234 hits 123; spins park 12345 idle 12345 refused 12 limit 3 park_ns 123456789 prewake_ns 12345678",
        "soft_ipi mode 1 noted 123456 unchecked",
        "anon_block contig 1 around 0 streams 1234 arounds 0 pages 123456 unused 1234 nomem 12",
        "host_huge mode 1 state 2 done 72 of 74 failed 0 0 split 2 err 0 ms 61 max_ms 3",
        "spawns 1234 wait_ns 123456789 max_ns 1234567", "spawn_n 1234 child_n 1234 binit_n 1234 sync_n 1234"};
    for (CohostCheck.Result r : rep.results) {
      CohostCheck.Step st = CohostCheck.step(r.id);
      CohostCheck.Judge j = new CohostCheck.Judge(st, new HashSet<>());
      j.line("cohost: policy all, x");
      if (st.col != null) for (int i = 0; i < 18; i++) j.line("SPEED some_speed_item_no_" + i + " 1234567.8");
      if (st.col != null) for (String l : k) j.line("SPEED-STAT " + l);
      for (String l : GOOD_SPEED.split("\n")) if (l.startsWith("vinit") || l.contains("checks")) j.line(l);
      rep.results.set(rep.results.indexOf(r), j.result(CohostCheck.ENDED, 0, 60_000));
    }
    rep = CohostCheck.Report.parse(rep.toText());  // 存盘再读也不截
    assertTrue(rep.allPassed());
    String s = rep.section(CohostCheck.BUDGET);
    assertFalse(s, s.contains("略）"));
    assertTrue(s, s.contains("计数 系统调用直达\n  " + k[0] + "\n计数 新进程按需映射\n  " + k[1] + "\n  " + k[2] + "\n计数 模板进程\n  " + k[3] + "\n计数 少睡多等\n  " + k[4] + "\n计数 关中断不问宿主\n  " + k[5] + "\n计数 内存整块给\n  " + k[6] + "\n计数 内核用大页\n  " + k[7] + "\n计数 全部一起（速度）\n  " + k[0]));
    assertFalse(s, s.contains("spawn_n"));
    assertTrue("计数在表前面", s.indexOf(k[4]) < s.indexOf("（耗时"));
    String small = rep.section(2600);
    assertTrue(small, small.length() <= 2600 && small.contains(k[4]) && small.matches("(?s).*还有 \\d+ 行略）\n"));
    String full = rep.full();
    assertTrue(full, full.contains("spawn_n 1234") && full.contains("some_speed_item_no_17") && !full.contains("略）"));
  }

  // ---- 整套跑一遍：每步是一个真的 sh 进程 ----

  private static final class Fake implements CohostCheck.Host {
    final Map<String, String> script = new LinkedHashMap<>();
    final List<String> started = new ArrayList<>(), saved = new ArrayList<>(), kills = new ArrayList<>();
    final List<Process> ps = new ArrayList<>();
    String cancelAt, cancelBefore;

    @Override public Process start(CohostCheck.Step s) throws IOException {
      started.add(s.id);
      String sh = script.get(s.id);
      if ("throw".equals(sh)) throw new IOException("exec 被拒绝");
      if (sh == null) sh = "echo 'cohost: policy all, x'; printf '%s\\n' '" + GOOD_SPEED + "'";
      Process p = new ProcessBuilder("sh", "-c", sh).redirectErrorStream(true).start();
      ps.add(p);
      return p;
    }
    @Override public void kill(Process p, boolean hard) {
      kills.add(started.get(started.size() - 1) + (hard ? "!" : ""));
      if (hard) p.destroyForcibly();
      else p.destroy();
    }
    @Override public void progress(int i, CohostCheck.Step s) throws IOException {
      if (s.id.equals(cancelBefore)) throw new GuestShell.Cancelled();
      if (s.id.equals(cancelAt) && started.contains(s.id)) throw new GuestShell.Cancelled();
    }
    @Override public void save(CohostCheck.Report r) { saved.add(r.toText()); }
    @Override public void line(int i, CohostCheck.Step s, String line) {}
    @Override public long now() { return System.nanoTime() / 1_000_000; }
  }

  private static CohostCheck.Report run(Fake f) {
    CohostCheck c = new CohostCheck(f);
    c.stepMs = 1500;
    c.offMs = 400;
    c.softMs = 300;
    c.tick = 20;
    c.gap = 0;
    return c.run(new CohostCheck.Report(1, "127", ""));
  }

  @Test public void aBadStepDoesNotStopTheSeries() {
    Fake f = new Fake();
    f.script.put("base-hello", "throw");
    f.script.put("accelSvc", "echo 'cohost: policy all, x'; echo 'Kernel panic - not syncing: z'; exec sleep 30");
    f.script.put("accelLazy", "echo 'cohost: policy all, x'; trap '' TERM; while :; do sleep 0.1; done");
    f.script.put("accelTmpl", "echo 'cohost: policy all, x'; echo 'vinit: selftest exit 42'; exec sleep 30");
    long t = System.nanoTime();
    CohostCheck.Report r = run(f);
    assertEquals(12, f.started.size());
    assertEquals(CohostCheck.Report.DONE, r.end);
    assertEquals("起不来：exec 被拒绝", r.get("base-hello").why);
    assertEquals("内核停了（panic）", r.get("accelSvc").why);
    assertEquals(CohostCheck.TIMEOUT, r.get("accelLazy").state);
    assertTrue(r.get("accelTmpl").why, r.get("accelTmpl").why.startsWith("测完了，但关不了机"));
    assertEquals(CohostCheck.OK, r.get("accelWait").state);
    assertEquals(CohostCheck.OK, r.get("all-hello").state);
    assertEquals("[accelSvc, accelLazy, accelLazy!, accelTmpl]", f.kills.toString());
    for (Process p : f.ps) assertFalse(p.isAlive());
    assertTrue("panic 以后不等满", System.nanoTime() - t < 20_000_000_000L);
    assertFalse(r.allPassed());
  }

  @Test public void cancelStopsTheProcessAndKeepsWhatWasMeasured() {
    Fake f = new Fake();
    f.cancelAt = "base";
    f.script.put("base", "exec sleep 30");
    CohostCheck.Report r = run(f);
    assertEquals(CohostCheck.Report.CANCEL, r.end);
    assertEquals(3, f.started.size());
    assertFalse(f.ps.get(2).isAlive());
    assertEquals(CohostCheck.OK, r.get("safe").state);
    assertEquals("取消了", r.get("base").why);
    assertEquals(CohostCheck.SKIP, r.get("all").state);
    // 每步开始都存过：App 在第 3 步被杀，读出来就是这份
    CohostCheck.Report mid = CohostCheck.Report.parse(f.saved.get(2)).settled(false);
    assertNotNull(mid);
    assertEquals(CohostCheck.OK, mid.get("safe").state);
    assertTrue(mid.get("base").why.contains("App 没了"));
  }

  /** 两步之间取消：下一步没起过进程，没有日志可看 */
  @Test public void cancelBetweenStepsLeavesTheNextOneNotStarted() {
    Fake f = new Fake();
    f.cancelBefore = "base-hello";
    CohostCheck.Report r = CohostCheck.Report.parse(run(f).toText());
    assertEquals("[safe]", f.started.toString());
    assertEquals(CohostCheck.Report.CANCEL, r.end);
    assertTrue(r.started(0) && !r.started(1));
    assertEquals("取消了", r.get("base-hello").why);
    f.cancelBefore = "safe";
    assertFalse(CohostCheck.Report.parse(run(f).toText()).started(0));
  }
}
