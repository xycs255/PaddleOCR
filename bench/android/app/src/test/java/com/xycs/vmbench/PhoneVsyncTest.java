package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

/** 跟着手机的 vsync：什么时候开始问、什么时候停、期限怎么算 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
public class PhoneVsyncTest {
  private final AtomicInteger asked = new AtomicInteger();
  private final List<Long> told = new CopyOnWriteArrayList<>();
  private volatile boolean shown = true;
  private volatile PhoneVsync.Got late;
  private final PhoneVsync v = new PhoneVsync(g -> {
    late = g;
    g.vsync(asked.incrementAndGet(), 8_333_333);
  }, new PhoneVsync.Out() {
    @Override public boolean shown() {
      return shown;
    }

    @Override public void vsync(long deadline, long period) {
      told.add(deadline);
    }
  });

  @After public void tearDown() {
    v.stop();
    w.stop();
  }

  /** 真的线程、假的时钟：Robolectric 里后台线程的延时要靠推时钟才到 */
  private void pass(long ms) throws Exception {
    for (long i = 0; i < ms; i += 50) {
      Thread.sleep(2);
      org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(50));
      Thread.sleep(2);
    }
    Thread.sleep(30);
  }

  @Test public void startsOnlyWhenVinitSaysSo() throws Exception {
    v.kick();
    assertNull(v.line("vinit: fps patch ok"));
    assertEquals("（skipped (kernel)）", v.line("[    2.1] vinit: vsync patch skipped (kernel)"));
    assertFalse(v.on());
    pass(1500);
    assertEquals(0, asked.get());
    assertEquals("", v.line("[    2.1] vinit: vsync patch ok"));
    assertTrue(v.on());
    pass(3100);
    assertTrue("一秒一次：" + told, told.size() >= 3 && told.size() <= 5);
  }

  @Test public void nobodyLookingNobodyAsks() throws Exception {
    shown = false;
    v.line("vinit: vsync patch ok");
    pass(2500);
    assertEquals(0, asked.get());
    shown = true;
    v.kick();  // 画面接上了
    pass(100);
    assertEquals("马上报，不等下一秒", 1, asked.get());
    for (int i = 0; i < 5; i++) v.kick();
    pass(100);
    int n = asked.get();
    pass(2100);
    assertTrue("连着叫几次也只留一个在排队：" + (asked.get() - n), asked.get() - n <= 3);
  }

  /** 每次问到的周期按顺序给，用完了一直给最后一个；屏幕自己说的另给 */
  private static final class Phone implements PhoneVsync.Screen, PhoneVsync.Out {
    final java.util.Deque<Long> next = new java.util.concurrent.ConcurrentLinkedDeque<>();
    final List<Long> heard = new CopyOnWriteArrayList<>(), at = new CopyOnWriteArrayList<>();
    volatile long always = FAST, says = FAST;
    volatile boolean shown = true;

    @Override public void ask(PhoneVsync.Got g) {
      Long p = next.poll();
      at.add(android.os.SystemClock.uptimeMillis());
      g.vsync(1, p == null ? always : p);
    }

    @Override public long says() {
      return says;
    }

    @Override public boolean shown() {
      return shown;
    }

    @Override public void vsync(long deadline, long period) {
      heard.add(period);
    }
  }

  private static final long FAST = 8_290_000, SLOW = 16_570_000;
  private final Phone p = new Phone();
  private final PhoneVsync w = new PhoneVsync(p, p);

  /** 开始报，停在刚问过一次、离下一次还有 600 毫秒 */
  private void settled() throws Exception {
    w.line("vinit: vsync patch ok");
    pass(400);
    assertEquals(1, p.heard.size());
  }

  /** 手指按下马上问一次；都对得上就不多问，每秒一次照旧 */
  @Test public void aTouchAsksRightAway() throws Exception {
    settled();
    w.touch();
    pass(50);
    assertEquals(2, p.heard.size());
    pass(800);
    assertEquals("对得上，不再问", 2, p.heard.size());
    pass(1000);
    assertEquals(3, p.heard.size());
    w.stop();
  }

  /** 刚升上来时手机说的是名义上的周期：这一档量到过就用量到的，没量到过、别的档照它说的 */
  @Test public void aNominalPeriodIsReplacedByTheMeasuredOne() throws Exception {
    final long fast = 8_333_333, slow = 16_666_667;
    p.says = p.always = fast;
    settled();
    p.next.add(FAST);
    w.kick();
    pass(30);
    w.kick();
    pass(30);
    p.says = p.always = slow;
    w.kick();
    pass(30);
    p.says = p.always = fast;
    w.kick();
    pass(30);
    List<Long> h = p.heard;
    assertEquals("没量到过，照它说的", fast, (long) h.get(0));
    assertEquals(FAST, (long) h.get(1));
    assertEquals("名义上的换成量到的", FAST, (long) h.get(2));
    assertTrue("别的档不换：" + h, h.contains(slow));
    assertEquals(FAST, (long) h.get(h.size() - 1));
    w.stop();
  }

  /** 刚问过不到 200 毫秒：等满了再问，连着按也一样 */
  @Test public void notTooOften() throws Exception {
    settled();
    for (int i = 0; i < 20; i++) {
      w.touch();
      pass(50);
    }
    assertTrue("一秒里 " + p.heard.size(), p.heard.size() >= 4 && p.heard.size() <= 7);
    for (int i = 1; i < p.at.size(); i++) assertTrue("" + p.at, p.at.get(i) - p.at.get(i - 1) >= PhoneVsync.TOUCH_MS);
    w.stop();
  }

  /** 按下那一刻手机还没升上去：头一次问到的和上次一样是老周期，也要接着问 */
  @Test public void theFirstAnswerIsStillTheOldRate() throws Exception {
    p.always = SLOW;
    settled();
    p.next.add(SLOW);
    p.next.add(SLOW);
    p.always = FAST;
    w.touch();
    pass(50);
    assertEquals("" + p.heard, SLOW, (long) p.heard.get(p.heard.size() - 1));
    pass(350);
    assertEquals("0.4 秒以内就知道了：" + p.heard, FAST, (long) p.heard.get(p.heard.size() - 1));
    int n = p.heard.size();
    assertTrue("" + p.heard, n >= 4 && n <= 5);  // 换了的那次以后再核对一次
    pass(500);
    assertEquals("对上了就停", n, p.heard.size());
    w.stop();
  }

  /** 一直对不上（屏幕说 120，时间线一直是 60）：多问五次为止，不许一直问下去 */
  @Test public void givesUpAskingAgain() throws Exception {
    p.always = SLOW;
    settled();
    w.touch();
    pass(900);
    assertEquals("" + p.at, 2 + PhoneVsync.AGAIN, p.heard.size());
    int n = p.heard.size();
    pass(3000);
    assertTrue("回到一秒一次：" + (p.heard.size() - n), p.heard.size() - n >= 2 && p.heard.size() - n <= 4);
    w.stop();
  }

  /** 屏幕说不出来：只看和上次一不一样 */
  @Test public void whenTheScreenDoesNotSay() throws Exception {
    p.says = 0;
    p.always = SLOW;
    settled();
    p.always = FAST;
    w.touch();
    pass(400);
    assertEquals("" + p.heard, java.util.Arrays.asList(SLOW, FAST, FAST), p.heard);
    w.stop();
  }

  @Test public void aTouchWhenNothingIsShownOrOn() throws Exception {
    w.touch();  // 没打补丁、开关关着：什么也不做
    pass(300);
    assertTrue(p.at.isEmpty() && !w.on());
    settled();
    p.shown = false;
    pass(1500);
    int n = p.at.size();
    w.touch();
    pass(300);
    assertEquals(n, p.at.size());
    p.shown = true;
    w.touch();
    pass(50);
    assertEquals("又看得见了，按下还是会问", n + 1, p.at.size());
    w.stop();
    w.touch();
    pass(300);
    assertEquals(n + 1, p.at.size());
  }

  @Test public void stopIsFinal() throws Exception {
    v.line("vinit: vsync patch ok");
    pass(100);
    v.stop();
    int n = told.size();
    late.vsync(99, 99);  // 停的时候正等着 vsync 的那一次
    v.kick();
    pass(2500);
    assertEquals(n, told.size());
    assertFalse(v.on());
  }

  @Test public void aBlockedSurfaceLockDoesNotDeadlock() throws Exception {
    Object gfx = new Object();
    java.util.concurrent.CountDownLatch in = new java.util.concurrent.CountDownLatch(1);
    PhoneVsync x = new PhoneVsync(g -> {}, new PhoneVsync.Out() {
      @Override public boolean shown() {
        in.countDown();
        synchronized (gfx) {
          return true;
        }
      }

      @Override public void vsync(long deadline, long period) {}
    });
    Thread t = new Thread(() -> {
      synchronized (gfx) {  // VmGfx.setSurface：拿着自己的锁叫 kick
        x.line("vinit: vsync patch ok");
        try {
          in.await();
        } catch (InterruptedException ignored) {
        }
        x.kick();
      }
    });
    t.setDaemon(true);
    t.start();
    t.join(3000);
    assertFalse("两把锁互相等", t.isAlive());
    x.stop();
  }

  @Test public void thePeriodComesFromTheTimelines() {
    long p = 8_333_333;
    assertEquals(p, PhoneVsync.period(new long[] {100, 100 + p, 100 + 2 * p}, 5));
    assertEquals(5, PhoneVsync.period(new long[] {100}, 5));
    assertEquals(5, PhoneVsync.period(new long[0], 5));
    assertEquals("一样的时刻、差太远的都不算", 5, PhoneVsync.period(new long[] {100, 100}, 5));
    assertEquals(5, PhoneVsync.period(new long[] {100, 100 + 900_000_000L}, 5));
  }

  @Test public void theDeadlineOnOldPhones() {
    long p = 16_666_667, vs = 1_000_000_000_000L, off = 1_000_000, lead = 11_000_000;
    long d = PhoneVsync.deadline(vs + off, off, lead, p);
    assertEquals("屏幕下一次 vsync 往前 lead", vs + p - lead, d);
    // 赶下一次来不及的，是再下一次
    assertEquals(vs + 2 * p - 20_000_000, PhoneVsync.deadline(vs + off, off, 20_000_000, p));
  }
}
