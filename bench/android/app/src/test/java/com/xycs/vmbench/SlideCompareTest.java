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
    /** 一共写了几次：did 会清，它不清，每一段都不一样 */
    volatile int writes;
    volatile long slow;
    /** 每问一次计数给一个，用完了一直给最后一个 */
    final java.util.Queue<String> counts = new java.util.concurrent.ConcurrentLinkedQueue<>();

    @Override
    public String counts(SlideCompare.Item i) {
      return counts.size() > 1 ? counts.poll() : counts.isEmpty() ? "" : counts.peek();
    }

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
      writes++;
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
    set("vm", process());
    set("bootDoneAt", android.os.SystemClock.elapsedRealtime() - SlideTest.CALM_MS);
    e.stage = VmEngine.DONE;
    e.startedAt = 1234;
    e.slideTest.knobs = rig = new Rig();
    SlideTest.testPace = 100;
    surface(new Surface(new SurfaceTexture(0)));
  }

  private static Process process() {
    return new Process() {
      @Override public java.io.OutputStream getOutputStream() { return null; }
      @Override public java.io.InputStream getInputStream() { return null; }
      @Override public java.io.InputStream getErrorStream() { return null; }
      @Override public int waitFor() { return 0; }
      @Override public int exitValue() { return 0; }
      @Override public void destroy() {}
    };
  }

  @After public void tearDown() throws Exception {
    feeding = false;
    e.slideTest.cancel("测完了");
    until(() -> e.slideTest.cannot() == null || !e.slideTest.cannot().contains("换回去"));
    SlideTest.testPace = 1;
    surface(null);
    VmGfx.setForTest(null, null);
    VmGfx.direct = false;
    e.slideTest.ready();  // 下一个测试从平常的滑动测试开始
    e.slideTest.cancel("测完了");
    set("vm", null);
    set("bootDoneAt", 0L);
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
        int st = e.slideTest.state(), part = e.slideTest.part, turn = rig.writes;
        if (st == SlideTest.RUN && turn != seen) {  // 开始滑就给：最后那一下等得很短，机器忙时赶不上
          seen = turn;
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
    go(SlideCompare.SHARE);
  }

  private void go(SlideCompare.Item i) {
    e.slideTest.ready(i);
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
    set("vm", process());  // 在虚拟机里点了重启：startedAt 不变，也是另一次开机，不能接着加
    assertFalse(e.slideTest.canMore(SlideCompare.SHARE));
    go();
    waitIdle();
    assertTrue(e.slideTest.compared().text, e.slideTest.compared().text.contains("1 轮，「1024」14 下，「4096」14 下"));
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

  /** 上次没换回去的，留在那里的是我们换上去的：这次以真正的原值为准，换回去了才忘掉 */
  @Test public void whatWasNotPutBackIsStillOwed() throws Exception {
    feed(2, 2);
    rig.throwAt = 3;  // 第三段起写不进：停在 4096
    go();
    waitIdle();
    assertEquals(4096, rig.now);
    assertTrue(e.slideTest.why, e.slideTest.why.contains("没有换回原来的 7"));
    rig.throwAt = 99;
    rig.did.clear();
    go();
    waitIdle();
    assertEquals(Arrays.asList(1024, 4096, 4096, 1024, 7), rig.did);
    assertFalse(e.slideTest.compared().text, e.slideTest.compared().text.contains("没有换回"));
    // 换好了就不再记着；中途停下的也换得回，说一声
    rig.now = 9;
    rig.did.clear();
    rig.throwAt = 3;
    go();
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("没有换回原来的 9"));
    rig.throwAt = 99;
    rig.did.clear();
    go();
    until(() -> e.slideTest.state() == SlideTest.RUN);
    e.slideTest.cancel("离开了画面");
    waitIdle();
    assertEquals(9, rig.now);
    assertEquals("离开了画面。上次没换回去的，这次换回 9 了", e.slideTest.why);
    // 重启过的：里面的文件早就是系统自己的了
    rig.did.clear();
    rig.throwAt = 3;
    go();
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("没有换回原来的 9"));
    rig.throwAt = 99;
    rig.now = 1024;
    rig.did.clear();
    set("vm", process());
    go();
    waitIdle();
    assertEquals(1024, rig.now);
  }

  private static String sent(int swap, int direct) {
    return "AHB 缓冲：feature=1 swap=" + swap + " swap_avg_ms=1 present_stuck=5 present_stuck_ms=9 present_fourth=0 present_direct=" + direct + "；vmbuf：x";
  }

  /** 开关开着，但画面其实画在窗口上：两种挑法都没用上，不能说「看不出差别」 */
  @Test public void directOnButNotUsed() throws Exception {
    VmGfx.direct = true;
    VmGfx.testTune.put("pick_old", 0);
    assertNull(e.slideTest.cannot(SlideCompare.PICK));
    feed(2, 2);
    rig.counts.addAll(Arrays.asList(sent(100, 90), sent(1100, 90)));
    go(SlideCompare.PICK);
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("「缓冲挑法」这次比不了：「直接送手机的合成器」开着，但没有在用"));
    assertEquals(Arrays.asList(1, 7), rig.did);
    assertNull(e.slideTest.compared());
    // 第三段滑到一半退回去的
    rig.counts.clear();
    rig.counts.addAll(Arrays.asList(sent(0, 0), sent(1000, 1000), sent(1000, 1000), sent(2000, 2000), sent(2000, 2000), sent(3000, 2400)));
    rig.did.clear();
    go(SlideCompare.PICK);
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("滑到一半"));
    assertEquals(Arrays.asList(1, 0, 0, 7), rig.did);
    assertNull(e.slideTest.compared());
  }

  private static String pins(int err, String allowed, int sets, int fails) {
    return "pin mode 2 err " + err + " allowed " + allowed + " sets " + sets + " fails " + fails + " misses 0 asides 0 relaxes 0 no_better 0 loose 0 hist 1 2 3 4 5\ncpus=8";
  }

  @Test public void wasItReallyUsed() {
    assertNull(SlideCompare.unused(SlideCompare.SHARE, 4096, "", ""));
    assertNull(SlideCompare.unused(SlideCompare.PICK, 1, sent(100, 90), sent(1100, 1085)));
    assertNotNull(SlideCompare.unused(SlideCompare.PICK, 1, "", sent(1100, 1085)));
    // 参数读得回 2，手机拒绝了内核就再也不固定（补丁 0154 的 pin_err），或者歇着
    assertNull(SlideCompare.unused(SlideCompare.PIN, 2, pins(0, "0", 10, 0), pins(0, "0xff", 900, 3)));
    assertTrue(SlideCompare.unused(SlideCompare.PIN, 2, pins(0, "0xff", 10, 0), pins(13, "0xff", 11, 1)).contains("手机不让固定（错误 13）"));
    assertTrue(SlideCompare.unused(SlideCompare.PIN, 1, pins(0, "0xff", 10, 0), pins(0, "0xff", 10, 0)).contains("没有固定成"));
    assertTrue(SlideCompare.unused(SlideCompare.PIN, 1, pins(0, "0xff", 10, 0), pins(0, "0xff", 42, 32)).contains("没有固定成"));
    assertTrue(SlideCompare.unused(SlideCompare.PIN, 2, pins(0, "0xff", 10, 0), pins(0, "0x3f", 900, 0)).contains("只让用 6 个核，不够虚拟机的 8 个"));
    assertNull("1 用不着那么多核", SlideCompare.unused(SlideCompare.PIN, 1, pins(0, "0x3f", 10, 0), pins(0, "0x3f", 900, 0)));
    assertEquals("看不出它有没有用上", SlideCompare.unused(SlideCompare.PIN, 1, "cpus=8", "cpus=8"));
  }

  @Test public void aPhoneThatRefusesToPin() throws Exception {
    feed(2, 2);
    rig.counts.addAll(Arrays.asList(pins(0, "0xff", 10, 0), pins(0, "0xff", 500, 0), pins(0, "0xff", 500, 0), pins(1, "0xff", 501, 1)));
    go(SlideCompare.PIN);
    waitIdle();
    assertTrue(e.slideTest.why, e.slideTest.why.contains("手机不让固定（错误 1）"));
    assertEquals(Arrays.asList(1, 2, 7), rig.did);
  }

  private static GuestShell.Res said(String out, String err) {
    return new GuestShell.Res(0, out.getBytes(java.nio.charset.StandardCharsets.UTF_8), err.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** 没有文件、不让读，是两回事 */
  @Test public void whyItCannotBeRead() throws Exception {
    assertEquals(1024, SlideTest.number(SlideCompare.SHARE, said("1024\n", "")));
    for (String[] x : new String[][] {{"", "安卓 10、11"}, {"cat: /dev/cpuctl/top-app/cpu.shares: No such file or directory", "安卓 10、11"}, {"cat: /dev/cpuctl/top-app/cpu.shares: Permission denied", "读不了：cat: /dev/cpuctl/top-app/cpu.shares: Permission denied"}}) {
      try {
        SlideTest.number(SlideCompare.SHARE, said("", x[0]));
        org.junit.Assert.fail(x[0]);
      } catch (IOException ok) {
        assertTrue(ok.getMessage(), ok.getMessage().contains(x[1]));
      }
    }
  }

  /** 刚到桌面那一阵漏帧一直在变少，比出来偏向新的：不让开始。平常的滑动测试不管 */
  @Test public void notRightAfterTheBoot() throws Exception {
    set("bootDoneAt", android.os.SystemClock.elapsedRealtime() - 60_000);
    assertNull(e.slideTest.cannot());
    assertTrue(e.slideTest.cannotCompare(), e.slideTest.cannotCompare().contains("再等 120 秒"));
    e.slideTest.ready(SlideCompare.SHARE);
    e.slideTest.start(null);
    assertEquals(SlideTest.READY, e.slideTest.state());
    set("bootDoneAt", android.os.SystemClock.elapsedRealtime() - SlideTest.CALM_MS);
    assertNull(e.slideTest.cannotCompare());
  }

  /** 我们自己到点要跑的，等比完：不管滑动时最多让多久 */
  @Test public void ourOwnChoresWait() throws Exception {
    feed(2, 2);
    java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
    e.store.prefs().edit().putInt(SlideWatch.WAIT_PREF, 0).commit();
    go();
    e.whenIdle(ran::incrementAndGet);
    assertEquals(0, ran.get());
    waitIdle();
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(4));
    assertEquals(1, ran.get());
    e.store.prefs().edit().remove(SlideWatch.WAIT_PREF).commit();
    e.slideTest.ready();  // 只是要去画面里，还没开始：不耽误
    e.whenIdle(ran::incrementAndGet);
    assertEquals(2, ran.get());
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
    VmGfx.direct = false;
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
