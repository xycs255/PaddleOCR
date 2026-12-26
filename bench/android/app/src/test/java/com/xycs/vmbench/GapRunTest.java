package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** 「和真机对比」的次序：手机、虚拟机都是假的，时间也是假的 */
public class GapRunTest {
  /** 每一步给几个数；要出事的地方由各个测试改 */
  static class Fake implements GapRun.Host {
    long now = 1_000_000, offAt = -1, bootAt = -1;
    boolean booted;
    double cores = 0.2;
    final GapRun.Phone phone = new GapRun.Phone();
    final List<String> did = new ArrayList<>(), saved = new ArrayList<>(), said = new ArrayList<>();
    List<String> base;
    int vmSteps, vmDrop;

    /** 每做一步之前 */
    void before(String what) throws IOException {}

    /** 每睡一次之后 */
    void slept() throws IOException {}

    @Override public long ms() { return now; }
    @Override public void nap(long ms) throws IOException { now += ms; slept(); if (bootAt > 0 && now - bootAt > 20_000) booted = true; }
    @Override public GapRun.Phone phone() {
      GapRun.Phone p = new GapRun.Phone();
      p.locked = phone.locked; p.away = phone.away; p.charging = phone.charging; p.saver = phone.saver; p.thermal = phone.thermal; p.battC = 30;
      return p;
    }
    void step(String side, Gap.Step s, GapRun.Out out, GuestShell.Tick tick) throws IOException {
      did.add(side + s);
      before(side + s);
      now += 1000;
      out.line("垃圾");
      for (GapScore.Line l : GapScore.LINES) if (key(s, l.key)) out.line("GAP " + l.key + (l.unit.equals("pct") ? " 0 pct 0 9000" : " " + (l.cap > 0 && l.unit.equals("MB/s") ? 1000 : 100) + " " + l.unit));
      if (s == Gap.Step.SCROLL) out.line("GAP-DROP " + (side.equals("V") ? vmDrop : 0) + " 9000");
      tick.tick();
    }
    @Override public void onPhone(Gap.Step s, boolean all, GapRun.Out o, GuestShell.Tick t) throws IOException { step(booted ? "B" : "I", s, o, t); }
    @Override public void onVm(Gap.Step s, boolean all, GapRun.Out o, GuestShell.Tick t) throws IOException { vmSteps++; assertTrue(booted); step("V", s, o, t); }
    @Override public boolean vmOn() { return bootAt > 0; }
    @Override public boolean vmBooted() { return booted; }
    @Override public long offFor() { return offAt < 0 ? Long.MAX_VALUE : now - offAt; }
    @Override public long bootedFor() { return now - bootAt - 20_000; }
    @Override public void boot() { bootAt = now; did.add("开机"); }
    @Override public double vmCores() throws IOException { nap(4000); return cores; }
    @Override public void save(String l) { saved.add(l); }
    @Override public void saveBase(List<String> l) { base = new ArrayList<>(l); }
    @Override public void say(int d, int n, int left, String what, boolean p) { said.add((p ? "停 " : "") + what); assertTrue(d <= n && left >= 0); }
  }

  static boolean key(Gap.Step s, String k) {
    switch (s) {
      case CPU: return k.startsWith("cpu_") || k.startsWith("mem_");
      case FRAME: return k.startsWith("frame_");
      case LAUNCH: return k.startsWith("launch") || k.startsWith("file_");
      case NET: return k.startsWith("net_");
      case COLD: return k.equals("cold_p50");
      case HEAVY: return k.startsWith("cold_heavy");
      default: return k.startsWith(s.arg);
    }
  }

  static final String HEAD = "run v=1 app=160 at=1700000000000 kind=quick vm=a sys=1";

  private static GapRun go(Fake f, boolean all, List<String> base) throws IOException {
    GapRun r = new GapRun(f, all);
    r.run(HEAD.replace("quick", all ? "full" : "quick"), base);
    return r;
  }

  /** 帧的统计丢得多：从程序的输出一路到结果，接着用旧的手机数时也一样 */
  @Test public void lostFrameReportsReachTheTable() throws Exception {
    Fake f = new Fake();
    GapRun r = go(f, true, null);
    assertEquals(GapScore.PASS, r.report.score.result(GapScore.find("scroll_miss")).mark);
    f.vmDrop = 300;
    r = go(f, true, r.report.base());
    assertEquals(GapScore.NOISY_MARK, r.report.score.result(GapScore.find("scroll_miss")).mark);
    assertEquals("存下来再读一样", GapScore.NOISY_MARK, Gap.Report.parse(String.join("\n", r.report.lines)).score.result(GapScore.find("scroll_miss")).mark);
  }

  private static String order(Fake f) {
    StringBuilder b = new StringBuilder();
    String last = "";
    for (String s : f.did) {
      String x = s.equals("开机") ? "+" : s.substring(0, 1);
      if (!x.equals(last)) b.append(x);
      last = x;
    }
    return b.toString();
  }

  @Test public void quick() throws Exception {
    Fake f = new Fake();
    GapRun r = go(f, false, null);
    assertEquals("先量空手机，再开机，再轮流", "I+BV", order(f));
    assertEquals(4 * (2 + 1 + 3) + 1, f.did.size());
    assertTrue(r.report.whole() && r.report.based);
    assertEquals("done", Gap.Report.parse(String.join("\n", f.saved)).end);
    assertTrue(r.report.full(), r.report.score.render().contains("没过 0 项"));
    for (GapScore.Res x : r.report.score.results()) assertEquals(x.line.key, 1.0, x.line.unit.equals("pct") ? 1 : x.host / x.vm, 1e-9);
    assertFalse("开机后至少等 35 秒", f.now - f.bootAt < 55_000);
    String b = String.join("\n", f.base);
    assertFalse(b, b.contains("\nV ") || b.contains("\nB "));
    // 估的时间：快速要在四分半以内
    assertTrue("" + Gap.secs(false, false), Gap.secs(false, false) <= 270 && Gap.secs(false, true) <= 180);
  }

  @Test public void fullTakesTurns() throws Exception {
    Fake f = new Fake();
    GapRun r = go(f, true, null);
    assertEquals("每轮换谁先", "I+BVBV", order(f).replace("VV", "V"));
    List<String> turn = new ArrayList<>();
    for (String s : f.did) if (s.endsWith("CPU")) turn.add(s.substring(0, 1));
    assertEquals("[I, I, I, B, V, V, B, B, V]", turn.toString());
    assertEquals(10 * 9 + 1, f.did.size());
    assertTrue(r.report.all);
    for (GapScore.Line l : GapScore.LINES) assertTrue(l.key, r.report.score.result(l).rounds >= 3 || l.key.equals("video_drop") || l.key.equals("audio_out"));
  }

  @Test public void stopKeepsWhatItHas() throws Exception {
    Fake f = new Fake() {
      @Override void step(String side, Gap.Step s, GapRun.Out out, GuestShell.Tick tick) throws IOException {
        if (did.size() == 5) {
          out.line("GAP cpu_one 77 Mops");
          throw new GuestShell.Cancelled();
        }
        super.step(side, s, out, tick);
      }
    };
    GapRun r = new GapRun(f, false);
    try {
      r.run(HEAD, null);
      fail();
    } catch (GuestShell.Cancelled ok) {
      assertEquals("cancel", r.report.end);
    }
    assertTrue(r.report.useful());
    assertFalse(r.report.whole());
    String s = String.join("\n", f.saved);
    assertTrue("停的那一步里已经出来的也留着：" + s, s.contains("I 1 GAP cpu_one 77 Mops") || s.contains("GAP cpu_one 77 Mops"));
    assertNull("空手机没量完，不能留着下次用", f.base);
    assertTrue(r.report.section(4000), r.report.section(4000).contains("中途停了"));
  }

  @Test public void lockedOrAwayRedoesOnlyThatStep() throws Exception {
    Fake f = new Fake() {
      int naps;
      @Override void before(String what) {
        if (did.size() == 2) phone.locked = true;
        if (did.size() == 7) phone.charging = true;
      }
      @Override void slept() {
        if ((phone.locked || phone.charging) && ++naps % 20 == 0) phone.locked = phone.charging = false;
      }
    };
    GapRun r = go(f, false, null);
    assertEquals("[ICPU, IFRAME, IFRAME, ILAUNCH, INET, ICPU, IFRAME, IFRAME, ILAUNCH]", f.did.subList(0, 9).toString());
    assertTrue(r.report.whole());
    assertTrue(f.said.toString(), f.said.contains("停 点亮屏幕、解锁后接着量") && f.said.contains("停 拔掉充电器接着量"));
    int n = 0;
    for (String l : f.saved) if (l.startsWith("I 0 GAP frame_load_p99")) n++;
    assertEquals("作废的那次不留", 1, n);
    assertEquals("", r.report.score.errors().toString().replace("[]", ""));
  }

  @Test public void alwaysInterrupted() throws Exception {
    Fake f = new Fake() {
      @Override void before(String what) throws IOException {
        if (what.equals("VNET")) throw new GapRun.Broken("虚拟机画面关了");
      }
    };
    GapRun r = go(f, false, null);
    assertTrue(r.report.score.errors().toString(), r.report.score.errors().toString().contains("网络 总是被打断"));
    assertEquals("别的项照样", GapScore.PASS, r.report.score.result(GapScore.find("cpu_one")).mark);
  }

  @Test public void heat() throws Exception {
    Fake f = new Fake();
    f.phone.thermal = 2;
    GapRun r = go(f, false, null);
    assertTrue("等了三分钟还热就标着量", f.now > 1_000_000 + GapRun.COOL_MS);
    assertTrue(r.report.env(), r.report.env().contains("发热等级 手机 2"));
    Fake g = new Fake();
    g.phone.thermal = 3;
    try {
      go(g, false, null);
      fail();
    } catch (GapRun.Stop x) {
      assertEquals("wait", x.end);
      assertTrue(g.did.isEmpty());
    }
  }

  @Test public void vmDies() throws Exception {
    Fake f = new Fake() {
      @Override void before(String what) throws IOException {
        if (vmSteps == 6) {
          booted = false;
          bootAt = -1;
          throw new IOException("虚拟机停了，没做完");
        }
      }
    };
    GapRun r = new GapRun(f, false);
    try {
      r.run(HEAD, null);
      fail();
    } catch (GapRun.Stop x) {
      assertEquals("vm", r.report.end);
    }
    assertTrue(r.report.useful() && r.report.env().contains("虚拟机停了"));
    assertFalse("空手机的数留着，下次不用重量", f.base.isEmpty());
  }

  @Test public void bootFails() throws Exception {
    Fake f = new Fake() {
      @Override public void boot() { }
    };
    GapRun r = new GapRun(f, false);
    try {
      r.run(HEAD, null);
      fail();
    } catch (GapRun.Stop x) {
      assertTrue(x.getMessage(), x.getMessage().contains("没开起来"));
      assertFalse(f.did.contains("VCPU"));
    }
  }

  @Test public void reusesTheBase() throws Exception {
    Fake a = new Fake();
    go(a, false, null);
    Gap.Report b = Gap.Report.parse(String.join("\n", a.base));
    assertTrue(b.based);
    Fake f = new Fake();
    f.boot();
    f.booted = true;
    f.did.clear();
    GapRun r = go(f, false, b.base());
    assertEquals("BV", order(f));
    assertEquals(r.report.full(), 2, r.report.score.result(GapScore.find("cpu_one")).idle);
    // 没有基线、虚拟机又开着：不能拿开着时的手机当真机
    try {
      go(f, false, null);
      fail();
    } catch (GapRun.Stop x) {
      assertTrue(x.getMessage(), x.getMessage().contains("还开着"));
    }
  }

  @Test public void aBrokenStepIsNotRetriedForever() throws Exception {
    Fake f = new Fake() {
      @Override void step(String side, Gap.Step s, GapRun.Out out, GuestShell.Tick tick) throws IOException {
        if (side.equals("V") && s == Gap.Step.GL) {
          did.add("VGL");
          throw new IOException("没有画面");
        }
        super.step(side, s, out, tick);
      }
    };
    GapRun r = go(f, true, null);
    int n = 0;
    for (String d : f.did) if (d.equals("VGL")) n++;
    assertEquals(1, n);
    assertTrue(r.report.whole());
    assertEquals("[虚拟机 画图 没有画面]", r.report.score.errors().toString());
  }

  @Test public void busyVmIsNoted() throws Exception {
    Fake f = new Fake();
    f.cores = 3.5;
    GapRun r = go(f, false, null);
    assertTrue(r.report.notes.toString(), r.report.notes.toString().contains("还没静下来，它自己用着 3.5 个核"));
  }

  @Test public void sectionFits() throws Exception {
    Fake f = new Fake();
    Gap.Report r = go(f, true, null).report;
    String s = r.section(700);
    assertTrue(s, s.length() <= 700 && s.startsWith("==和真机对比==\n") && s.endsWith("在那一页复制）\n"));
    assertTrue("" + r.section(100000).length(), r.section(100000).length() < 2500);
    for (String bad : new String[] {"X 0 GAP cpu_one 1 Mops", "I x GAP cpu_one 1 Mops", "I 0", "I  GAP", "", "I 0 GAPS", "gap: env round=1", "gap: 什么"}) r.add(bad);
    assertNull(Gap.Report.load(new java.io.File("/没有")));
    assertEquals("约 3 分半", Gap.about(205));
    assertEquals("约 半分钟", Gap.about(5));
  }
}
