package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.time.Duration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 我们自己的诊断给滑动让路（SlideWatch.wait、VmEngine.whenIdle）：主线程的钟是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SlideWaitTest {
  private VmEngine e;
  private int ran;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    SlideWatch.up(e, null);  // 时刻是静态的，每个测试的钟又从头走：先记成现在，再走开
    pass(10_000);
  }

  @After public void tearDown() {
    SlideWatch.up(e, null);
    e.store.prefs().edit().remove(SlideWatch.WAIT_PREF).commit();
  }

  private static void pass(long ms) {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
  }

  @Test public void howLong() {
    assertEquals("没碰过", 0, SlideWatch.wait(false, 0, 100_000, 100_000, 60_000));
    assertEquals(500, SlideWatch.wait(true, 0, 100_000, 100_000, 60_000));
    assertEquals(2000, SlideWatch.wait(false, 99_000, 100_000, 100_000, 60_000));
    assertEquals(0, SlideWatch.wait(false, 97_000, 100_000, 100_000, 60_000));
    assertEquals("一直按着也只让这么多", 200, SlideWatch.wait(true, 0, 159_800, 100_000, 60_000));
    assertEquals(0, SlideWatch.wait(true, 0, 160_000, 100_000, 60_000));
    assertEquals("时刻不对：当没碰过", 0, SlideWatch.wait(false, 200_000, 100_000, 100_000, 60_000));
    assertEquals("0 = 到点就跑", 0, SlideWatch.wait(true, 0, 100_000, 100_000, 0));
  }

  @Test public void waitsForTheFinger() {
    e.whenIdle(() -> ran++);
    assertEquals("没在滑：当场就跑", 1, ran);
    SlideWatch.down(e, null, false);
    e.whenIdle(() -> ran++);
    pass(5000);
    assertEquals(1, ran);
    SlideWatch.up(e, null);
    pass(2900);
    assertEquals("刚离开", 1, ran);
    SlideWatch.down(e, null, false);  // 接着又滑
    pass(1000);
    SlideWatch.up(e, null);
    pass(2400);
    assertEquals(1, ran);
    pass(1200);
    assertEquals(2, ran);
    pass(100_000);
    assertEquals("只跑一次", 2, ran);
  }

  @Test public void aMinuteAtMost() {
    SlideWatch.down(e, null, false);
    e.whenIdle(() -> ran++);
    pass(59_900);
    assertEquals(0, ran);
    pass(200);
    assertEquals(1, ran);
  }

  @Test public void zeroIsTheOldWay() {
    e.store.prefs().edit().putInt(SlideWatch.WAIT_PREF, 0).commit();
    SlideWatch.down(e, null, false);
    e.whenIdle(() -> ran++);
    assertEquals(1, ran);
  }
}
