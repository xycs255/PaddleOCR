package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.view.Surface;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 滑动测试的「比一比」：换的顺序、怎么结束都换回去、是不是碰巧算得对 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29)
public class SlideCompareTest {
  private VmEngine e;
  private Rig rig;
  private volatile boolean feeding;

  /** 假的开关 */
  private static class Rig implements SlideTest.Knobs {
    final List<Integer> did = new CopyOnWriteArrayList<>();
    volatile int now = 7;
    /** 第几次写开始不听、开始出错；从 1 数 */
    volatile int deafAt = 99, throwAt = 99, crashAt = 99;
    volatile boolean noFile;
    volatile long slow;

    @Override
    public int read(SlideCompare.Item i) throws IOException {
      if (noFile) throw new IOException(i.ask);
      return now;
    }

    @Override
    public int write(SlideCompare.Item i, int v) throws IOException {
      if (slow > 0) {
        try {
          Thread.sleep(slow);
        } catch (InterruptedException x) {
          throw new IOException("被打断");
        }
      }
      did.add(v);
      if (did.size() == crashAt) throw new IllegalStateException("坏了");
      if (did.size() >= throwAt) throw new IOException("没有回答");
      if (did.size() < deafAt) now = v;
      return now;
    }
  }

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    StoreFixture.reopen();
    VmGfx.setForTest(0, null);
    VmGfx.testInput = new CopyOnWriteArrayList<>();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    set("vm", new Process() {
      @Override public java.io.OutputStream getOutputStream() { return null; }
      @Override public java.io.InputStream getInputStream() { return null; }
      @Override public java.io.InputStream getErrorStream() { return null; }
      @Override public int waitFor() { return 0; }
      @Override public int exitValue() { return 0; }
      @Override public void destroy() {}
    });
    e.stage = VmEngine.DONE;
    e.startedAt = 1234;
    e.slideTest.knobs = rig = new Rig();
    SlideTest.testPace = 100;
    surface(new Surface(new SurfaceTexture(0)));
  }

  @After public void tearDown() throws Exception {
    feeding = false;
    e.slideTest.cancel("测完了");
    until(() -> e.slideTest.cannot() == null || !e.slideTest.cannot().contains("换回去"));
    SlideTest.testPace = 1;
    surface(null);
    VmGfx.setForTest(null, null);
    set("vm", null);
    e.stage = 0;
    e.startedAt = 0;
  }

  private void set(String f, Object v) throws Exception {
    java.lang.reflect.Field x = VmEngine.class.getDeclaredField(f);
    x.setAccessible(true);
    x.set(e, v);
  }

  private static void surface(Surface s) throws Exception {
    for (String f : new String[] {"surface", "loaded"}) {
      java.lang.reflect.Field x = VmGfx.class.getDeclaredField(f);
      x.setAccessible(true);
      x.set(null, f.equals("loaded") ? (Object) (s != null) : s);
    }
  }

  interface Cond {
    boolean ok();
  }

  private static void until(Cond c) throws Exception {
    for (int i = 0; i < 1000 && !c.ok(); i++) Thread.sleep(10);
    assertTrue("等太久了", c.ok());
  }

  /** 渲染器：每一段给 8 行，直接交给它：SlideWatch 的线程松手 1.4 秒后还会来取，会把下一个测试的取走。miss 按现在的值定 */
  private void feed(int was, int now) {
    feeding = true;
    Thread t = new Thread(() -> {
      int seen = 0;
      while (feeding) {
        int st = e.slideTest.state(), part = e.slideTest.part;
        if (st == SlideTest.RUN && part != seen) {  // 开始滑就给：最后那一下等得很短，机器忙时赶不上
          seen = part;
          for (int i = 0; i < 8; i++) e.slideTest.got(SlideLogTest.line(part * 10 + i, 100, rig.now == 4096 ? now + i % 2 : was + i % 2, "-", 50));
        }
        try {
          Thread.sleep(1);
        } catch (InterruptedException x) {
          return;
        }
      }
    });
    t.setDaemon(true);
    t.start();
  }

  private void go() {
    e.slideTest.ready(SlideCompare.SHARE);
    e.slideTest.start(null);
    assertNotEquals("没开始", SlideTest.READY, e.slideTest.state());
  }

  private void waitIdle() throws Exception {
    until(() -> e.slideTest.state() == SlideTest.IDLE && !(e.slideTest.cannot() + "").contains("换回去"));
  }

  // ---- 走一遍 ----

  @Test public void oldNewNewOldThenBack() throws Exception {
    feed(20, 2);
    go();
    waitIdle();
    assertNull(e.slideTest.why, e.slideTest.why);
    assertEquals(Arrays.asList(1024, 4096, 4096, 1024, 7), rig.did);
    assertEquals(7, rig.now);
    SlideCompare.Shown r = e.slideTest.compared();
    assertEquals("应用优先用核", r.title);
    assertTrue(r.verdict, r.verdict.startsWith("「4096」更顺："));
    assertTrue(r.text, r.text.contains("1 轮，「1024」14 下，「4096」14 下"));
    assertTrue(r.copy("手机甲"), r.copy("手机甲").contains("默认的设置没有改"));
    // 接着加一轮：同一次开机、同一项
    assertTrue(e.slideTest.canMore(SlideCompare.SHARE));
    assertFalse(e.slideTest.canMore(SlideCompare.PIN));
    go();
    waitIdle();
    assertTrue(e.slideTest.compared().text, e.slideTest.compared().text.contains("2 轮，「1024」28 下，「4096」28 下"));
    e.startedAt = 9999;  // 重开过：不能接着加
    assertFalse(e.slideTest.canMore(SlideCompare.SHARE));
    // 平常的滑动测试不受影响：没有结果
    assertNull(e.slideTest.last());
  }

  @Test public void touchingStopsAndPutsItBack() throws Exception {
    feed(2, 2);
    go();
    until(() -> e.slideTest.part == 2 && e.slideTest.state() == SlideTest.RUN);
    rig.slow = 100;
    e.slideTest.touched();
    assertTrue(e.slideTest.cannot(), e.slideTest.cannot().contains("换回去"));  // 没换好以前不能再测
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.startsWith("手指碰到了屏幕"));
    assertEquals(Arrays.asList(1024, 4096, 7), rig.did);
    assertNull(e.slideTest.compared());
  }

  /** 两段之间倒数的时候碰了也停；第一段的倒数里还能碰（在翻列表） */
  @Test public void touchingWhileCounting() throws Exception {
    SlideTest.testPace = 20;
    feed(2, 2);
    go();
    e.slideTest.touched();
    assertEquals(SlideTest.COUNT, e.slideTest.state());
    until(() -> e.slideTest.part == 2 && e.slideTest.state() == SlideTest.COUNT);
    e.slideTest.touched();
    waitIdle();
    assertEquals(7, rig.now);
  }

  @Test public void leavingStopsAndPutsItBack() throws Exception {
    feed(2, 2);
    go();
    until(() -> rig.did.size() == 1);
    e.slideTest.cancel("离开了画面，这次不算");
    waitIdle();
    assertEquals(7, rig.now);
    assertEquals("离开了画面，这次不算", e.slideTest.why);
  }

  /** 写进去不听的：停下、说清楚，还是试着放回去 */
  @Test public void wrongReadBack() throws Exception {
    rig.deafAt = 1;
    go();
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("这台换不了「应用优先用核」：写进去 1024，读回来还是 7"));
    assertEquals(Arrays.asList(1024, 7), rig.did);
    assertTrue(VmGfx.testInput.isEmpty());
  }

  @Test public void noSuchFile() throws Exception {
    rig.noFile = true;
    go();
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("安卓 10、11"));
    assertTrue(rig.did.isEmpty());
  }

  /** 换到一半出错：没换回去要说 */
  @Test public void saysWhenItCouldNotPutItBack() throws Exception {
    feed(2, 2);
    rig.throwAt = 2;
    go();
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("没有换回原来的 7") && e.slideTest.why.contains("虚拟机关机再开就好"));
  }

  @Test public void anyExceptionPutsItBack() throws Exception {
    feed(2, 2);
    rig.crashAt = 2;
    go();
    waitIdle();
    assertEquals(Arrays.asList(1024, 4096, 7), rig.did);
    assertEquals(7, rig.now);
    assertTrue(e.slideTest.why, e.slideTest.why.contains("坏了"));
  }

  /** 虚拟机关了：里面的文件不用换，也没法换 */
  @Test public void vmGone() throws Exception {
    feed(2, 2);
    go();
    until(() -> e.slideTest.state() == SlideTest.RUN);
    set("vm", null);
    waitForDead();
    assertEquals(Arrays.asList(1024), rig.did);
    assertFalse(e.slideTest.why, e.slideTest.why.contains("没有换回"));
  }

  private void waitForDead() throws Exception {
    until(() -> e.slideTest.state() == SlideTest.IDLE);
    Thread.sleep(100);
  }

  /** 列表没跟着滑：渲染器什么也没给 */
  @Test public void nothingMoved() throws Exception {
    go();
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.startsWith("画面没有跟着滑"));
    assertEquals(7, rig.now);
  }

  @Test public void whatCannotBeCompared() {
    assertTrue(e.slideTest.cannot(SlideCompare.PICK), e.slideTest.cannot(SlideCompare.PICK).contains("直接送手机的合成器"));
    assertNull(e.slideTest.cannot(SlideCompare.PIN));
    e.bootSlide = "安全模式（seccomp）、跟着手机的屏幕刷新 关";
    assertNotNull(e.slideTest.cannot(SlideCompare.PIN));
    e.bootSlide = "";
  }

  // ---- 认行 ----

  @Test public void oldAndNewLines() {
    SlideCompare.Swipe a = SlideCompare.parse("v=1 n=3 want=100 got=90 unk=2 miss=5 late=4 x");
    assertEquals(100, a.want, 0);
    assertEquals(8, a.miss, 0);  // 渲染器数的少了，按该有的减去有的
    assertTrue(Double.isNaN(a.late));
    SlideCompare.Swipe b = SlideCompare.parse("v=2 n=4 want=100 got=90 unk=2 miss=5 lates=4 miss2=3 want2=98 cover=99 late=-1.5,2.4 pace=locked,-1200,3000");
    assertEquals(98, b.want, 0);
    assertEquals(3, b.miss, 0);
    assertEquals(-1.5, b.late, 0);
    assertEquals(2.4, b.late90, 0);
    assertTrue(b.locked);
    SlideCompare.Swipe c = SlideCompare.parse("v=2 n=5 want=100 got=90 unk=2 miss=5 miss2=3 want2=98 late=- pace=free,0,-1");
    assertTrue(Double.isNaN(c.late) && !c.locked);
    assertNull(SlideCompare.parse("坏的"));
    assertNotNull(SlideCompare.parse(SlideLogTest.LINE));
    assertNull(SlideCompare.segment(Arrays.asList("坏的", "坏的"), false));
    assertNull(SlideTest.stuck("没有"));
    // 第三下没有记到：后面的位置不往前串
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 8; i++) if (i != 2) l.add(SlideLogTest.line(40 + i, 100, i, "-", 50));
    List<SlideCompare.Swipe> got = SlideCompare.segment(l, true);
    assertEquals(6, got.size());
    assertEquals(1, got.get(0).pos);
    assertEquals(3, got.get(1).pos);
    assertEquals(7, got.get(5).miss, 0);
    assertTrue(got.get(5).neu);
  }

  // ---- 是不是碰巧 ----

  /** 一轮的数：每个位置有自己的底，再加这一下的运气。p = 新的多几点 */
  private static SlideCompare round(Random r, double more, int rounds) {
    SlideCompare c = new SlideCompare(SlideCompare.SHARE, 1);
    double[] base = {0, 6, 14, 5, 13, 5, 15, 4};
    for (int k = 0; k < rounds; k++, c.rounds++) {
      for (boolean neu : SlideCompare.ORDER) {
        for (int i = 1; i < 8; i++) {
          SlideCompare.Swipe s = new SlideCompare.Swipe();
          s.pos = i;
          s.neu = neu;
          s.want = 120;
          s.miss = Math.max(0, Math.round(1.2 * (base[i] + (neu ? more : 0) + r.nextGaussian() * 4)));
          s.late = r.nextGaussian() + (neu ? more / 4 : 0);
          s.late90 = s.late + 2;
          c.all.add(s);
        }
      }
    }
    return c;
  }

  /** 两边一样：两百组里说「有差别」的不超过 7%（本来就该有 5% 左右）；真差 8 点：几乎都看得出 */
  @Test public void chance() {
    Random r = new Random(1);
    int wrong = 0, found = 0;
    for (int i = 0; i < 200; i++) {
      if (SlideCompare.diff(round(r, 0, 1).all, SlideCompare.LOST).real()) wrong++;
      if (i < 50 && SlideCompare.diff(round(r, 8, 1).all, SlideCompare.LOST).real()) found++;
    }
    System.out.println("比一比：两边一样时误报 " + wrong + "/200，差 8 点时看出来 " + found + "/50");
    assertTrue("误报 " + wrong, wrong <= 14);
    assertTrue("该有一些误报，一个都没有说明太松：" + wrong, wrong >= 3);
    assertTrue("看出来 " + found, found >= 48);
  }

  /** 轮数多了，能看出来的差变小；同样的数据算两遍一样 */
  @Test public void moreRoundsSeeLess() {
    SlideCompare.Diff one = SlideCompare.diff(round(new Random(5), 0, 1).all, SlideCompare.LOST), three = SlideCompare.diff(round(new Random(5), 0, 3).all, SlideCompare.LOST);
    assertTrue(one.bound + " " + three.bound, three.bound < one.bound * 0.8);
    assertEquals(one.bound, SlideCompare.diff(round(new Random(5), 0, 1).all, SlideCompare.LOST).bound, 0);
  }

  @Test public void words() {
    SlideCompare same = round(new Random(3), 0, 1), worse = round(new Random(3), 9, 1);
    assertTrue(same.verdict(), same.verdict().startsWith("看不出差别：") && same.verdict().contains("次以上的差"));
    assertTrue(worse.verdict(), worse.verdict().startsWith("「1024」更顺："));
    worse.stuck = new long[] {9, 80, 2, 11};
    worse.left = "「应用优先用核」没有换回";
    SlideCompare.Shown s = SlideCompare.Shown.load("1000\n" + worse.text("App 1。甲"));
    assertEquals(worse.verdict(), s.verdict);
    assertEquals(4, s.rows.size());
    assertEquals("「1024」9 次 80 毫秒，「4096」2 次 11 毫秒", s.rows.get(2)[1]);
    assertEquals(worse.left, s.notes.get(0));
    assertTrue(worse.line(), worse.line().startsWith(SlideCompare.PREFIX) && !worse.line().contains("\n"));
    assertNull(SlideCompare.Shown.load("坏的"));
    assertNull(SlideCompare.Shown.load(null));
    // 余量那一项：没有一下是跟着手机的，要说不算数
    SlideCompare m = new SlideCompare(SlideCompare.MARGIN, 1);
    m.all.addAll(same.all);
    assertTrue(m.notes().toString(), m.notes().toString().contains("不算数"));
    assertTrue(m.line(), m.line().contains("不算数"));
    m.all.get(0).locked = true;
    assertFalse(m.line(), m.line().contains("不算数"));
    assertFalse(m.notes().toString(), m.notes().toString().contains("不算数"));
    assertEquals("没有比成", new SlideCompare(SlideCompare.PIN, 1).verdict());
  }

  /** 诊断摘要的「滑动」里带上最近一次比出来的，每换一段记的那几行不带 */
  @Test public void digestKeepsTheLastResult() {
    SlideCompare one = round(new Random(3), 0, 1), two = round(new Random(3), 9, 1);
    two.stuck = new long[] {9, 80, 2, 11};
    List<String> l = new ArrayList<>(Arrays.asList("Linux version 7", "[    1.0] a", SlideLog.PREFIX + SlideLogTest.LINE, one.line(), SlideCompare.PREFIX + "应用优先用核，第 1 段，共 4 段，换成 cpu.shares=1024", two.line(), SlideCompare.PREFIX + "应用优先用核，第 4 段，共 4 段，换成 cpu.shares=1024"));
    String d = LogDigest.digest(l, "d", null, 0, null, 0);
    assertTrue(d, d.contains(two.line()) && d.indexOf(two.line()) > d.indexOf("==滑动=="));
    assertFalse(d, d.contains(one.line()) || d.contains("第 4 段"));
    assertTrue("" + two.line().length(), two.line().length() < SlideCompare.MAX - 10);
    l.add(SlideCompare.PREFIX + "「应用优先用核」没有换回原来的 1024（现在是 4096），虚拟机关机再开就好");
    assertTrue(LogDigest.digest(l, "d", null, 0, null, 0).contains("没有换回原来的 1024"));
  }
}
