package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

/** 刷新率该是多少、什么时候切：时间是假的，一毫秒一毫秒地走 */
public class RefreshRateTest {
  private static final float[] P120 = {60f, 90f, 120.00001f}, P60 = {60f};
  private final RefreshRate r = new RefreshRate();
  private long t = 1_000_000;

  @Before public void setUp() {
    r.boot(RefreshRate.table(P120), 60);
  }

  private void phone(float now) {
    r.phone(P120, now, true, t);
  }

  /** 走 ms 毫秒，照 next 说的切；返回切的次数 */
  private int run(long ms) {
    int n = 0;
    for (long end = t + ms; t <= end; t += 10) {
      if (r.next(t) != 0) continue;
      r.switched(r.target(), t);
      n++;
    }
    return n;
  }

  @Test public void fractionsAndTables() {
    assertEquals(60, RefreshRate.round(59.94f));
    assertEquals(120, RefreshRate.round(119.88f));
    assertEquals(120, RefreshRate.round(120.00001f));
    for (float f : new float[] {0, -1, Float.NaN, Float.POSITIVE_INFINITY, 5000}) assertEquals(0, RefreshRate.round(f));
    assertArrayEquals(new int[] {60, 90, 120}, RefreshRate.table(new float[] {120.00001f, 60.000004f, 90, 59.94f, 119.88f}));
    assertArrayEquals("60 以下的不放，超过 240 的不放", new int[] {60, 144, 240}, RefreshRate.table(new float[] {1, 10, 24, 30, 48, 144, 240, 360}));
    assertArrayEquals("没有 60 也放", new int[] {60, 90}, RefreshRate.table(new float[] {90}));
    assertArrayEquals(new int[] {60}, RefreshRate.table(null));
    float[] many = new float[60];
    for (int i = 0; i < many.length; i++) many[i] = 61 + i;
    int[] m = RefreshRate.table(many);
    assertEquals(RefreshRate.TABLE_MAX, m.length);
    assertEquals(60, m[0]);
    assertEquals("太多时留高的", 120, m[m.length - 1]);
  }

  @Test public void pickTheLargestNotAbove() {
    int[] a = {60, 90, 120};
    assertEquals(90, RefreshRate.pick(a, 119));
    assertEquals(120, RefreshRate.pick(a, 144));
    assertEquals(60, RefreshRate.pick(a, 72));
    assertEquals(60, RefreshRate.pick(a, 1));
  }

  @Test public void displayModes() {
    int[] ids = {1, 2, 3, 4, 5};
    long[] size = {7, 7, 8, 7, 7};
    float[] hz = {60, 119.88f, 120, 120, 59.94f};
    assertEquals("一样大的里面最接近的", 4, RefreshRate.mode(ids, size, hz, 0, 120));
    assertEquals(3, RefreshRate.mode(ids, size, hz, 2, 120));
    assertEquals(1, RefreshRate.mode(ids, size, hz, 1, 60));
    assertEquals("别的分辨率才有的不要", 0, RefreshRate.mode(ids, size, hz, 2, 60));
    assertEquals(0, RefreshRate.mode(ids, size, hz, 0, 90));
  }

  @Test public void autoFollowsAfterOneAndAHalfSeconds() {
    phone(120);
    assertEquals(120, r.want());
    assertEquals(1500, r.next(t));
    assertEquals(0, run(1400));
    assertEquals(1, run(200));
    assertEquals(120, r.guest());
    assertEquals(0, run(60_000));
  }

  /** 手机被限到 60：虚拟机降，向手机要的还是 120；放开以后升回来 */
  @Test public void autoNeverAsksForLess() {
    phone(120);
    run(2000);
    run(10_000);
    phone(60);
    run(2000);
    assertEquals(60, r.guest());
    assertEquals(120, r.want());
    run(120_000);
    phone(120.00001f);
    run(2000);
    assertEquals(120, r.guest());
  }

  @Test public void fiveSecondsBetweenSwitches() {
    phone(90);
    assertEquals(1, run(1600));
    phone(120);
    assertEquals("稳定了也要等够 5 秒", 0, run(4500));
    assertEquals(1, run(600));
    assertEquals(120, r.guest());
  }

  @Test public void aFlickeringPhoneMovesNothing() {
    for (int i = 0; i < 100; i++) {
      phone(i % 2 == 0 ? 120 : 90);
      assertEquals(0, run(1000));
    }
    assertEquals(60, r.guest());
  }

  /** 屏幕能变频的手机，画面不动时报 1 / 10 / 24 / 30：虚拟机不动 */
  @Test public void idlePanelsDoNotCount() {
    phone(120);
    run(2000);
    for (float f : new float[] {1, 10, 24, 30, 48}) {
      phone(f);
      assertEquals(0, run(30_000));
      assertEquals(120, r.guest());
    }
    phone(120);
    assertEquals(0, run(30_000));
    // 一回到前台就在报 1：不知道实际多少，先不动
    r.phone(P120, 1, false, t);
    r.phone(P120, 1, true, t);
    assertEquals(0, run(30_000));
    assertEquals(120, r.guest());
  }

  /** 手指一离开就降到 60、一碰又回来的手机：第一次跟，之后越来越不愿意跟着降 */
  @Test public void touchBoostDoesNotPingPong() {
    phone(120);
    run(2000);
    int n = 0;
    for (int i = 0; i < 40; i++) {  // 停 4 秒，碰 4 秒，一共 5 分多钟
      phone(60);
      n += run(4000);
      phone(120);
      n += run(4000);
    }
    assertTrue("切了 " + n + " 次", n <= 4);
    assertEquals(120, r.guest());
    // 真的被限到 60（省电模式）：最多一分钟也会跟下来
    phone(60);
    run(RefreshRate.DOWN_MAX_MS + 100);
    assertEquals(60, r.guest());
    // 待够了就恢复原样
    run(RefreshRate.DOWN_MAX_MS + 100);
    phone(120);
    run(6000);
    phone(60);
    run(6000);
    assertEquals(60, r.guest());
  }

  @Test public void ratesTheTableDoesNotHave() {
    r.phone(new float[] {60, 90, 120, 144}, 144, true, t);  // 开机以后接了 144 的显示器
    run(2000);
    assertEquals(120, r.guest());
    r.phone(new float[] {60, 72, 144}, 72, true, t);
    run(20_000);
    assertEquals(60, r.guest());
  }

  @Test public void aSlowExternalDisplay() {
    phone(120);
    run(2000);
    r.phone(new float[] {24, 30}, 30, true, t);
    assertEquals(60, r.want());
    run(20_000);
    assertEquals(60, r.guest());
    assertArrayEquals(new int[] {60}, r.choices());
  }

  @Test public void anotherResolutionHasOtherRates() {
    r.setting(120);
    phone(120);
    run(100);
    assertEquals(120, r.guest());
    r.phone(new float[] {60, 90}, 60, true, t);
    assertEquals("这个分辨率最高 90", 90, r.want());
    run(6000);
    assertEquals(90, r.guest());
    phone(90);
    run(6000);
    assertEquals(120, r.guest());
    assertEquals(120, r.setting());
  }

  @Test public void nothingMovesInTheBackground() {
    phone(120);
    run(2000);
    r.phone(P120, 60, false, t);
    assertEquals(-1, r.next(t));
    assertEquals(0, run(60_000));
    assertEquals(120, r.guest());
    // 回来：重新等稳定
    phone(60);
    assertEquals(0, run(1400));
    assertEquals(1, run(200));
    // 不在前台时改设置也不动，回来马上切
    r.phone(P120, 60, false, t);
    r.setting(90);
    assertEquals(0, run(10_000));
    phone(60);
    assertEquals(0, r.next(t));
    assertEquals(90, r.target());
  }

  @Test public void manualIsAtOnceAndDoesNotFollow() {
    phone(60);
    run(2000);
    r.setting(120);
    assertEquals(120, r.want());
    assertEquals("点了就切", 0, r.next(t));
    r.switched(120, t);
    r.setting(90);
    assertEquals("紧接着再改也不用等 5 秒", 0, r.next(t));
    r.switched(90, t);
    for (float f : new float[] {60, 120, 1, 90}) {
      phone(f);
      assertEquals(0, run(20_000));
    }
    assertEquals(90, r.guest());
    r.setting(0);
    phone(120);
    assertEquals(1, run(2000));
    assertEquals(120, r.guest());
    r.setting(75);
    assertEquals("手机没有 75", 60, r.want());
  }

  /** 厂商系统：自动最高 60，手动选的照给 */
  @Test public void autoCanBeCapped() {
    r.auto(RefreshRate.MAKER_AUTO);
    phone(120);
    assertEquals(60, r.want());
    assertEquals(60, r.target());
    assertEquals(0, run(60_000));
    r.setting(120);
    assertEquals(120, r.want());
    assertEquals(1, run(10));
    assertEquals(120, r.guest());
    r.setting(0);
    assertEquals(1, run(20_000));
    assertEquals(60, r.guest());
    // 已经在高的上面、又不知道手机给多少：也要下来
    r.boot(RefreshRate.table(P120), 120);
    assertEquals(60, r.target());
    r.auto(RefreshRate.MAX);
    assertEquals(120, r.want());
  }

  @Test public void wordsForACappedAuto() {
    RefreshRate.View v = new RefreshRate.View();
    v.auto = v.want = 60;
    v.choices = v.table = new int[] {60, 90, 120};
    String say = "厂商系统自动时用 60 Hz，要更高请手动选";
    assertEquals(say + "。刷新率越高越费电", RefreshRate.text(v));
    v.guest = 60;
    v.booted = v.visible = true;
    v.granted = 60;
    assertEquals("想要 60 Hz，手机现在给 60 Hz，虚拟机现在 60 Hz。" + say, RefreshRate.text(v));
    assertTrue(RefreshRate.digest(v), RefreshRate.digest(v).contains("设置 自动（厂商系统按 60），想要 60"));
    v.setting = 120;
    assertFalse(RefreshRate.text(v).contains(say));
    v.setting = 0;
    v.how = RefreshRate.FIXED;
    assertFalse(RefreshRate.text(v).contains(say));
    v.how = RefreshRate.LIVE;
    v.choices = new int[] {60};
    assertFalse("没有更高的可选", RefreshRate.text(v).contains(say));
    assertEquals("自动（厂商系统用 60 Hz）", RefreshRate.name(0, 60));
    assertEquals("自动（跟随手机）", RefreshRate.name(0, RefreshRate.MAX));
    assertEquals("90 Hz", RefreshRate.name(90, 60));
  }

  @Test public void aNewBootStartsAt60() {
    r.setting(120);
    phone(120);
    run(100);
    assertEquals(120, r.guest());
    r.boot(RefreshRate.table(P60), 60);
    assertEquals(60, r.guest());
    assertEquals("这次的表里没有 120", 60, r.target());
    assertEquals(-1, r.next(t));
  }

  @Test public void words() {
    RefreshRate.View v = new RefreshRate.View();
    v.want = 120;
    v.choices = v.table = new int[] {60, 90, 120};
    assertTrue(RefreshRate.text(v), RefreshRate.text(v).contains("开机先用 60 Hz") && RefreshRate.text(v).contains("费电"));
    v.guest = 60;
    assertTrue(RefreshRate.text(v).contains("到桌面后再切"));
    v.booted = v.visible = true;
    v.granted = 59.94f;
    assertEquals("想要 120 Hz，手机现在给 60 Hz，虚拟机现在 60 Hz。手机限制了刷新率（省电、发热或系统设置）", RefreshRate.text(v));
    v.granted = 120;
    v.guest = 120;
    assertEquals("想要 120 Hz，手机现在给 120 Hz，虚拟机现在 120 Hz", RefreshRate.text(v));
    v.patched = true;
    v.switches = 1;
    assertEquals("==屏幕刷新率==\n设置 自动，想要 120，手机给 120.00，虚拟机 120；模式表 60/90/120，hwc3 补丁已打上，切过 1 次\n", RefreshRate.digest(v));
    v.setting = 120;
    v.granted = 60;
    assertTrue(RefreshRate.text(v).contains("手机没给够"));
    v.problem = "原因";
    assertTrue(RefreshRate.text(v).contains("没换成：原因") && RefreshRate.digest(v).endsWith("；没换成：原因\n"));
    v.how = RefreshRate.REBOOT;
    v.guest = 60;
    assertTrue(RefreshRate.text(v).contains("重启虚拟机后生效"));
    v.how = RefreshRate.FIXED;
    assertTrue(RefreshRate.text(v).contains("附加内核参数"));
    assertFalse(RefreshRate.digest(v).contains("补丁"));
  }
}
