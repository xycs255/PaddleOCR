package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.BootDoctor.Remedy;
import com.xycs.vmbench.BootVerdict.Kind;
import java.util.EnumSet;
import java.util.Random;
import java.util.Set;
import org.junit.Test;

/** 原因 → 先不带哪一样 → 什么时候停 */
public class BootDoctorTest {
  private static final Set<Remedy> ALL = EnumSet.complementOf(EnumSet.of(Remedy.ADRENO, Remedy.AGAIN, Remedy.BACK, Remedy.DIRECT, Remedy.JIT, Remedy.MODEM, Remedy.PARTS)), NONE = EnumSet.noneOf(Remedy.class);
  /** 没开虚拟电池、虚拟基带：默认就是这样 */
  private static final Set<Remedy> USUAL = EnumSet.complementOf(EnumSet.of(Remedy.ADRENO, Remedy.AGAIN, Remedy.BACK, Remedy.BATTERY, Remedy.DIRECT, Remedy.JIT, Remedy.MODEM, Remedy.PARTS));
  private static final String LATE = "图形服务（手机 GPU）", EARLY = "内核";

  private static BootVerdict v(Kind k, String service) {
    BootVerdict v = new BootVerdict().end(1, 6, false);
    v.kind = k;
    v.service = service;
    return v;
  }

  /** 手机自带的驱动没开成：先换 Turnip，再没成才轮到兼容图形；多出来的这一步不占次数。厂商系统也是这两步，别的不换 */
  @Test public void phoneDriverThenTurnipThenStd() {
    for (boolean maker : new boolean[] {false, true}) {
      BootDoctor d = new BootDoctor(null);
      d.trial = maker;
      BootVerdict v = v(Kind.UNKNOWN, "");
      assertEquals(Remedy.ADRENO, d.next(v, false, false, EnumSet.of(Remedy.ADRENO, Remedy.SAFE, Remedy.RAMDISK), LATE).remedy);
      assertEquals(Remedy.GPU, d.next(v, false, false, EnumSet.of(Remedy.GPU, Remedy.SAFE, Remedy.RAMDISK), LATE).remedy);
      int more = 0;
      while (d.next(v, false, false, EnumSet.of(Remedy.SAFE, Remedy.RAMDISK), LATE).again) more++;
      assertEquals(maker ? 0 : BootDoctor.MAX - 1, more);
    }
  }

  /** 一直同样地失败，按顺序试了哪些 */
  private static String order(BootDoctor d, BootVerdict v, Set<Remedy> on, String at) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; ; i++) {
      Set<Remedy> now = EnumSet.copyOf(on);
      now.removeAll(d.off);
      if (d.off.contains(Remedy.SAFE)) now.removeAll(EnumSet.of(Remedy.GPU, Remedy.ACCEL));
      BootDoctor.Plan p = d.next(v, false, false, now, at);
      assertFalse(p.text, LogDigest.isCrash(BootDoctor.TAG + p.text));
      if (!p.again) {
        assertTrue(p.text, p.text.contains("诊断摘要"));
        return b.toString().trim();
      }
      assertTrue("最多自动再开 3 次", i < BootDoctor.MAX);
      b.append(p.remedy).append(' ');
    }
  }

  private static String order(Kind k, Set<Remedy> on, String at) {
    return order(new BootDoctor(null), v(k, "surfaceflinger"), on, at);
  }

  @Test public void oneAtATimeInOrder() {
    assertEquals("GPU ACCEL SAFE", order(Kind.CRITICAL, USUAL, LATE));
    assertEquals("AGAIN SAFE RAMDISK", order(Kind.CRITICAL, EnumSet.of(Remedy.SAFE, Remedy.RAMDISK, Remedy.ARGS), LATE));
    assertEquals("AGAIN RAMDISK ARGS", order(Kind.UNKNOWN, EnumSet.of(Remedy.RAMDISK, Remedy.ARGS), LATE));
    assertEquals("碰巧失败一次不能就去掉加速", "AGAIN ACCEL SAFE", order(Kind.CRITICAL, EnumSet.of(Remedy.ACCEL, Remedy.SAFE, Remedy.RAMDISK, Remedy.ARGS), LATE));
    assertEquals("安卓的 init 都没起来", "AGAIN RAMDISK ARGS", order(Kind.NO_START, EnumSet.of(Remedy.SAFE, Remedy.RAMDISK, Remedy.ARGS), EARLY));
    assertEquals("直通开着总是先怪它", "GPU RAMDISK ARGS", order(Kind.PANIC, USUAL, EARLY));
    assertEquals("GPU ACCEL BATTERY", order(Kind.CRITICAL, ALL, LATE));
    assertEquals("虚拟电池：内核里就没起来的先怪它", "AGAIN BATTERY RAMDISK", order(Kind.PANIC, EnumSet.of(Remedy.BATTERY, Remedy.RAMDISK, Remedy.ARGS), EARLY));
    assertEquals("AGAIN BATTERY SAFE", order(Kind.CRITICAL, EnumSet.of(Remedy.BATTERY, Remedy.SAFE), LATE));
    assertEquals("没有可换的：原样再开一次", "AGAIN", order(Kind.SERVICE, NONE, LATE));
  }

  /** 编译 bpf 程序：默认关的新功能，开着就先怪它；系统自检里有装 bpf 程序的、试它们的，没过也先不带它 */
  @Test public void theBpfCompilerIsBlamedFirst() {
    Set<Remedy> on = EnumSet.copyOf(ALL);
    on.add(Remedy.JIT);
    assertEquals("GPU JIT ACCEL", order(Kind.CRITICAL, on, LATE));
    assertEquals("AGAIN JIT BATTERY", order(Kind.PANIC, EnumSet.of(Remedy.JIT, Remedy.BATTERY, Remedy.RAMDISK), EARLY));
    assertEquals("GPU JIT ACCEL", order(Kind.STALLED, on, LATE));
    for (String s : new String[] {"bpfloader", "netbpfload", "netd1shot"}) assertEquals(s, "JIT ACCEL", order(new BootDoctor(null), v(Kind.SERVICE, s), on, LATE));
  }

  /** 系统文件直接映射：最新的，默认关，开着就最先怪它，而且只去掉它，加速先留着 */
  @Test public void theMappedFilesAreBlamedBeforeTheOthers() {
    Set<Remedy> on = EnumSet.copyOf(ALL);
    on.addAll(EnumSet.of(Remedy.DIRECT, Remedy.JIT));
    assertEquals("GPU DIRECT JIT", order(Kind.CRITICAL, on, LATE));
    assertEquals("GPU DIRECT JIT", order(Kind.STALLED, on, LATE));
    assertEquals("AGAIN DIRECT ACCEL", order(Kind.PANIC, EnumSet.of(Remedy.DIRECT, Remedy.ACCEL, Remedy.SAFE), LATE));
    assertEquals("AGAIN DIRECT ACCEL", order(Kind.PANIC, EnumSet.of(Remedy.DIRECT, Remedy.ACCEL, Remedy.SAFE), EARLY));
    assertEquals("DIRECT ACCEL", order(new BootDoctor(null), v(Kind.SERVICE, "bpfloader"), EnumSet.of(Remedy.DIRECT, Remedy.ACCEL), LATE));
  }

  /** 虚拟基带也是默认关的新功能：系统起来以后的毛病先怪它，自检没过不怪它 */
  @Test public void theModemIsBlamedEarly() {
    Set<Remedy> on = EnumSet.copyOf(ALL);
    on.add(Remedy.MODEM);
    assertEquals("GPU MODEM ACCEL", order(Kind.CRITICAL, on, LATE));
    assertEquals("GPU MODEM ACCEL", order(Kind.STALLED, on, LATE));
    assertEquals("AGAIN MODEM RAMDISK", order(Kind.PANIC, EnumSet.of(Remedy.MODEM, Remedy.RAMDISK, Remedy.ARGS), EARLY));
    assertEquals("ACCEL", order(new BootDoctor(null), v(Kind.SERVICE, "apexd"), on, LATE));
  }

  /** 系统自检没过：最多关掉加速再试一次，不去试安全模式、KernelSU */
  @Test public void selfTestsAreNotOurFault() {
    for (String s : new String[] {"bpfloader", "netbpfload", "netd1shot", "apexd", "apexd-bootstrap", "vold", "boringssl_self_test64"}) {
      assertEquals(s, "ACCEL", order(new BootDoctor(null), v(Kind.SERVICE, s), ALL, LATE));
      assertEquals(s, "", order(new BootDoctor(null), v(Kind.SERVICE, s), EnumSet.of(Remedy.SAFE, Remedy.RAMDISK, Remedy.GPU), LATE));
    }
    String t = new BootDoctor(null).next(v(Kind.SERVICE, "netd1shot"), false, true, NONE, LATE).text;
    assertEquals("系统自检没通过：netd1shot。换开机方式没有用，没有再试。请复制诊断摘要发给开发者", t);
  }

  @Test public void stopsAtOnce() {
    for (Kind k : new Kind[] {Kind.DATA_ERROR, Kind.WIPE_REQUEST, Kind.HOST_KILLED}) {
      BootDoctor d = new BootDoctor(null);
      BootDoctor.Plan p = d.next(v(k, ""), false, true, ALL, LATE);
      assertFalse(p.text, p.again);
      assertTrue(d.off.isEmpty() && d.tried.isEmpty());
      if (k == Kind.DATA_ERROR) assertFalse("到过桌面也不自动再开", d.next(v(k, ""), true, true, ALL, LATE).again);
    }
  }

  /** 程序自己要的重启：照样开，不少带东西，但也不能没完没了 */
  @Test public void askedBeforeTheDesktop() {
    BootDoctor d = new BootDoctor(null);
    for (int i = 0; i < BootDoctor.MAX; i++) {
      BootDoctor.Plan p = d.next(v(Kind.ASKED, ""), false, true, ALL, LATE);
      assertTrue(p.again && p.remedy == null && d.off.isEmpty());
    }
    assertFalse(d.next(v(Kind.ASKED, ""), false, true, ALL, LATE).again);
    assertFalse("要的是关机", new BootDoctor(null).next(v(Kind.ASKED, ""), false, false, ALL, LATE).again);
  }

  /** 3 次都用在程序要的重启上，接着真的失败：不能说没有可换的，也不能说试过什么 */
  @Test public void spentOnAskedReboots() {
    BootDoctor d = new BootDoctor(null);
    for (int i = 0; i < BootDoctor.MAX; i++) d.next(v(Kind.ASKED, ""), false, true, ALL, LATE);
    assertEquals("系统的服务「x」没启动成功。已经自动再开过 3 次，停下了。再点开机先按平时的方式开一次，还不行就接着试：兼容图形。请复制诊断摘要发给开发者", d.next(v(Kind.SERVICE, "x"), false, true, ALL, LATE).text);
    d = new BootDoctor(null);
    for (int i = 0; i < BootDoctor.MAX - 1; i++) d.next(v(Kind.ASKED, ""), false, true, ALL, LATE);
    assertEquals(Remedy.GPU, d.next(v(Kind.SERVICE, "x"), false, true, ALL, LATE).remedy);
    String t = d.next(v(Kind.SERVICE, "x"), false, true, ALL, LATE).text;
    assertTrue(t, t.contains("试过兼容图形，还是不行。已经自动再开过 3 次，停下了。"));
  }

  /** vinit 自己说走不下去的（镜像挂不上）：什么都不换 */
  @Test public void vinitGaveUp() {
    BootVerdict v = new BootVerdict();
    v.line("vinit: 失败：挂载 system（errno 22 Invalid argument）", 1);
    v.end(143, 1, true);
    BootDoctor d = new BootDoctor(null);
    assertNull(d.stalled(v, ALL, EARLY));
    BootDoctor.Plan p = d.next(v, false, false, ALL, EARLY);
    assertFalse(p.again);
    assertTrue(p.text, p.text.contains("换开机方式没有用"));
    assertTrue(d.off.isEmpty());
  }

  /** 什么原因、什么顺序都一样：一次开机最多自动再开 3 次，一样东西只试一次 */
  @Test public void neverMoreThanThree() {
    Random r = new Random(5);
    for (int n = 0; n < 3000; n++) {
      BootDoctor d = new BootDoctor(null);
      int again = 0;
      Set<Remedy> seen = EnumSet.noneOf(Remedy.class);
      for (int i = 0; i < 40; i++) {
        Kind k = Kind.values()[r.nextInt(Kind.values().length)];
        Set<Remedy> on = EnumSet.noneOf(Remedy.class);
        for (Remedy x : ALL) if (r.nextBoolean()) on.add(x);
        BootDoctor.Plan p = d.next(v(k, r.nextBoolean() ? "vold" : "x"), r.nextInt(4) == 0, r.nextInt(4) > 0, on, r.nextBoolean() ? EARLY : LATE);
        if (!p.again) break;
        again++;
        if (p.remedy != null) assertTrue(p.remedy + "", seen.add(p.remedy) && (p.remedy == Remedy.AGAIN || on.contains(p.remedy)));
        assertFalse(k == Kind.DATA_ERROR);
      }
      assertTrue("" + again, again <= BootDoctor.MAX);
    }
  }

  /** 3 次用完还有没试的：下次从它接着来；都试完了才算没办法 */
  @Test public void whatIsLeftIsTriedNextTime() {
    Set<Remedy> on = EnumSet.of(Remedy.ACCEL, Remedy.SAFE, Remedy.RAMDISK, Remedy.ARGS);
    BootVerdict v = v(Kind.CRITICAL, "zygote");
    BootDoctor d = new BootDoctor(null);
    BootDoctor.Plan p = null;
    for (int i = 0; i <= BootDoctor.MAX; i++) p = d.next(v, false, false, on, LATE);
    assertFalse(p.again);
    assertEquals(Remedy.RAMDISK, p.remedy);
    assertTrue(p.text, p.text.contains("再点开机先按平时的方式开一次，还不行就接着试：不带 KernelSU"));
    BootDoctor.Memory m = new BootDoctor.Memory("k", BootDoctor.Memory.MORE, d, p.text, null, 1);
    d = new BootDoctor(m);
    assertEquals("先照原来的开一次：连着失败几次也可能是碰巧", NONE, d.off);
    assertEquals(Remedy.RAMDISK, d.next(v, false, false, on, LATE).remedy);
    assertEquals(EnumSet.of(Remedy.ACCEL, Remedy.SAFE, Remedy.RAMDISK), d.off);
    assertEquals("以前的经过还在", 5, d.steps.size());
    assertEquals("ARGS", order(d, v, on, LATE));
    // 中间改过附加参数：没试过的，不能跟着以前的一起去掉
    d = new BootDoctor(null);
    d.args = "bad=1";
    d.next(v, false, false, EnumSet.of(Remedy.ARGS), LATE);
    d.next(v, false, false, EnumSet.of(Remedy.ARGS), LATE);
    m = new BootDoctor.Memory("k", BootDoctor.Memory.MORE, d, "", null, 1);
    d = new BootDoctor(m);
    d.args = "good=1";
    assertEquals(Remedy.SAFE, d.next(v, false, false, EnumSet.of(Remedy.SAFE, Remedy.ARGS), LATE).remedy);
    assertFalse(d.off.contains(Remedy.ARGS));
  }

  /** 定了换哪一样、却没开得起来：那一样不算试过 */
  @Test public void aBootThatNeverRanIsNotATry() {
    BootDoctor d = new BootDoctor(null);
    BootVerdict v = v(Kind.CRITICAL, "zygote");
    d.next(v, false, false, ALL, LATE);
    d.next(v, false, false, EnumSet.of(Remedy.SAFE), LATE);
    assertEquals(EnumSet.of(Remedy.GPU, Remedy.SAFE), d.off);
    d.undo();
    d.undo();
    assertEquals(EnumSet.of(Remedy.GPU), d.off);
    assertEquals(EnumSet.of(Remedy.GPU), d.tried);
  }

  /** 能到桌面的办法：后来失败多少次都还记着它，另一种能行了才换掉；全试过还不行，最后试一次原来的方式 */
  @Test public void theWorkingWayIsKept() {
    BootDoctor d = new BootDoctor(null);
    d.off.addAll(EnumSet.of(Remedy.SAFE, Remedy.ARGS));
    d.args = "bad=1";
    BootDoctor.Memory m = new BootDoctor.Memory("k", BootDoctor.Memory.WORKS, d, "", null, 1);
    Set<Remedy> good = EnumSet.copyOf(d.off);
    BootVerdict v = v(Kind.CRITICAL, "zygote");
    for (String s : new String[] {BootDoctor.Memory.TRYING, BootDoctor.Memory.FAILED, BootDoctor.Memory.TRYING}) {
      d = new BootDoctor(m);
      assertEquals(good, d.off);
      assertEquals("bad=1", d.args);
      assertEquals(Remedy.AGAIN, d.next(v, false, false, EnumSet.of(Remedy.RAMDISK), LATE).remedy);
      assertEquals(Remedy.RAMDISK, d.next(v, false, false, EnumSet.of(Remedy.RAMDISK), LATE).remedy);
      m = new BootDoctor.Memory("k", s, d, "x", m, 1);
      assertTrue(m.section(false), m.section(false).contains("以前能到桌面的：安全模式、不带附加内核参数"));
    }
    d = new BootDoctor(m);
    assertFalse(d.next(v(Kind.SERVICE, "vold"), false, false, NONE, LATE).again);
    assertEquals(good, new BootDoctor.Memory("k", BootDoctor.Memory.FAILED, d, "x", m, 1).way());
    d = new BootDoctor(m);
    assertEquals(Remedy.AGAIN, d.next(v, false, false, NONE, LATE).remedy);
    assertEquals(good, d.off);
    BootDoctor.Plan p = d.next(v, false, false, NONE, LATE);
    assertTrue(p.again && p.remedy == Remedy.BACK);
    assertEquals("这一次什么都带上", NONE, d.off);
    assertFalse("只试一次", d.next(v, false, false, NONE, LATE).again);
    assertEquals(good, new BootDoctor.Memory("k", BootDoctor.Memory.FAILED, d, "x", m, 1).way());
    assertEquals("原来的方式又行了", NONE, new BootDoctor.Memory("k", BootDoctor.Memory.WORKS, d, "", m, 1).way());
  }

  /** 实验室、测速对比开的：不换方式 */
  @Test public void aMeasuredBootIsNotRecovered() {
    BootDoctor d = new BootDoctor(null);
    d.measured = true;
    BootDoctor.Plan p = d.next(v(Kind.PANIC, ""), false, false, ALL, LATE);
    assertFalse(p.again);
    assertNull(p.remedy);
    assertTrue(p.text, p.text.contains("测试开的机"));
    assertTrue("程序自己要的重启照样跟着", d.next(v(Kind.ASKED, ""), false, true, ALL, LATE).again);
  }

  /** 厂商系统：也不换方式、不说下次换，停掉的也一样。这里不带直通 */
  @Test public void aTrialBootIsNotRecovered() {
    BootDoctor d = new BootDoctor(null);
    d.trial = true;
    Set<Remedy> on = EnumSet.copyOf(ALL);
    on.remove(Remedy.GPU);
    BootDoctor.Plan p = d.next(v(Kind.PANIC, ""), false, false, on, LATE);
    assertFalse(p.again);
    assertNull(p.remedy);
    assertTrue(p.text, p.text.contains("厂商的系统还在试"));
    assertNull(d.stalled(v(Kind.STALLED, ""), on, LATE));
    assertEquals(NONE, d.off);
    assertFalse(d.gpuFirst(v(Kind.LOOP, "")));
  }

  /** 厂商系统带着 GPU 直通没开成：换兼容图形再开，只这一次；用户停掉的，下次先换它。看得出和图形无关的、测试开的不换 */
  @Test public void aTrialBootDropsGpuPassOnce() {
    BootDoctor d = new BootDoctor(null);
    d.trial = true;
    BootDoctor.Plan p = d.next(v(Kind.PANIC, ""), false, false, ALL, LATE);
    assertTrue(p.again);
    assertEquals(Remedy.GPU, p.remedy);
    assertEquals(EnumSet.of(Remedy.GPU), d.off);
    p = d.next(v(Kind.PANIC, ""), false, false, ALL, LATE);
    assertFalse(p.again);
    assertTrue(p.text, p.text.contains("试过兼容图形，还是不行。厂商的系统还在试"));
    d = new BootDoctor(null);
    d.trial = true;
    assertEquals(Remedy.GPU, d.stalled(v(Kind.STALLED, ""), ALL, LATE));
    for (Kind k : new Kind[] {Kind.DATA_ERROR, Kind.WIPE_REQUEST, Kind.HOST_KILLED}) {
      d = new BootDoctor(null);
      d.trial = true;
      assertFalse(k.name(), d.next(v(k, ""), false, false, ALL, LATE).again);
    }
    d = new BootDoctor(null);
    d.trial = d.measured = true;
    assertFalse(d.next(v(Kind.PANIC, ""), false, false, ALL, LATE).again);
  }

  /** 直通还没到过桌面：系统自己反复崩的也先换一次兼容图形；数据、自检出事的照旧不换。到过桌面就照原来的 */
  @Test public void newGpuPassIsDroppedForSystemCrashesToo() {
    for (boolean gpuNew : new boolean[] {true, false}) {
      BootVerdict v = new BootVerdict();
      v.gpuNew = gpuNew;
      for (int i = 1; i <= 5; i++) v.line("[   " + i + "0.0] init: Service 'zygote' (pid 1" + i + ") exited with status 1", i * 10);
      assertTrue(v.looping());
      BootDoctor d = new BootDoctor(null);
      d.trial = true;
      assertEquals(gpuNew, d.gpuFirst(v));
      v.booted();
      assertFalse(v.gpuNew);
    }
    for (Kind k : new Kind[] {Kind.DATA_ERROR, Kind.WIPE_REQUEST}) {
      BootVerdict v = v(k, "");
      v.gpuNew = true;
      assertTrue(k.name(), v.notGpu());
    }
    BootVerdict v = v(Kind.SERVICE, "bpfloader");
    v.gpuNew = true;
    assertTrue(v.notGpu());
  }

  /** 开了很久没动静、用户停掉的：不自动开，只定下次先换哪一样；接着又停，再换下一样 */
  @Test public void stalled() {
    BootVerdict s = v(Kind.STALLED, "");
    Set<Remedy> on = EnumSet.of(Remedy.ACCEL, Remedy.SAFE);
    BootDoctor d = new BootDoctor(null);
    assertEquals(Remedy.ACCEL, d.stalled(s, on, LATE));
    d = new BootDoctor(new BootDoctor.Memory("k", BootDoctor.Memory.NEXT, d, "", null, 1));
    assertEquals(EnumSet.of(Remedy.ACCEL), d.off);
    assertEquals(Remedy.SAFE, d.stalled(s, EnumSet.of(Remedy.SAFE), LATE));
    assertNull(d.stalled(s, NONE, LATE));
    // 什么都没带的第一次：先原样再开
    assertEquals(Remedy.AGAIN, new BootDoctor(null).stalled(s, EnumSet.of(Remedy.SAFE), LATE));
  }
}
