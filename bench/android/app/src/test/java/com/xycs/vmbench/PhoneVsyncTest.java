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
    PhoneVsync w = new PhoneVsync(g -> {}, new PhoneVsync.Out() {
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
        w.line("vinit: vsync patch ok");
        try {
          in.await();
        } catch (InterruptedException ignored) {
        }
        w.kick();
      }
    });
    t.setDaemon(true);
    t.start();
    t.join(3000);
    assertFalse("两把锁互相等", t.isAlive());
    w.stop();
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
