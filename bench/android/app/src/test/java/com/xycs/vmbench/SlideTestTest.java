package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.MotionEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 滑动测试的动作和比较；手指按下、抬起时渲染器要知道 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29)
public class SlideTestTest {
  private VmEngine e;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    StoreFixture.reopen();
    VmGfx.setForTest(0, null);
    VmGfx.testInput = new CopyOnWriteArrayList<>();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
  }

  @After public void tearDown() {
    VmGfx.setForTest(null, null);
  }

  /** 20 秒八下；每下先按、再动、最后抬；上去多少就下来多少；不越过屏幕，不从最上面往下拉（会拉出通知栏） */
  @Test public void plan() {
    List<SlideTest.Step> l = SlideTest.plan();
    int at = -1, downs = 0;
    boolean down = false;
    float net = 0, from = 0;
    for (SlideTest.Step s : l) {
      assertTrue(s.at > at || s.phase == 0);
      if (s.phase == 0) {
        assertFalse(down);
        assertTrue("两下之间至少隔 1.3 秒，前一下才记得完", at < 0 || s.at - at >= 1290);
        down = true;
        from = s.y;
        downs++;
      } else {
        assertTrue(down);
        if (s.phase == 2) {
          down = false;
          net += s.y - from;
          assertTrue(Math.abs(s.y - from) > 0.3f);
        }
      }
      at = s.at;
      assertTrue(s.y >= 0.25f && s.y <= 0.8f);
    }
    assertFalse(down);
    assertEquals(8, downs);
    assertEquals(0, net, 0.001f);
    assertTrue(at < SlideTest.SECS * 1000);
    // 慢拖最后停住 0.2 秒：没有惯性，下一下以前画面是静的
    List<SlideTest.Step> slow = new ArrayList<>();
    for (SlideTest.Step s : l) if (s.at >= 2 * SlideTest.EACH_MS && s.at < 3 * SlideTest.EACH_MS) slow.add(s);
    int n = slow.size();
    assertEquals(slow.get(n - 1).y, slow.get(n - 20).y, 0);
  }

  private static SlideTest.Result result(int miss, String set) {
    return new SlideTest.Result(1000, "1", set, Arrays.asList(SlideLogTest.line(1, 100, miss, miss == 0 ? "-" : "app:" + miss, 50)));
  }

  @Test public void compare() {
    assertTrue(SlideTest.compare(result(3, "甲"), result(20, "乙")).startsWith("比上次顺：少了的画面 20% → 3%"));
    assertTrue(SlideTest.compare(result(20, "甲"), result(3, "乙")).startsWith("比上次卡"));
    assertTrue(SlideTest.compare(result(20, "甲"), result(22, "甲")).startsWith("和上次差不多"));
    assertTrue(SlideTest.compare(result(20, "甲"), result(22, "甲")).endsWith("记下的设置都一样。"));
    assertTrue(SlideTest.compare(result(20, "甲"), result(3, "乙")).endsWith("两次的设置不一样，写在各自的结论下面。"));
    assertEquals("", SlideTest.compare(result(1, ""), null));
  }

  /** 比的是这次开机带的，不是设置里现在选的；每一样变了都看得出来，附加参数不照抄 */
  @Test public void settingsSayWhatIsReallyOn() {
    List<String> cmd = new ArrayList<>(Arrays.asList("mem=1M", "cohost=all"));
    String base = SlideTest.bootSet(cmd, true, 0, true, true, "");
    assertEquals("同址模式（cohost=all）、跟着手机的屏幕刷新 关、新加速 关、厂商系统锁定刷新率 开、厂商系统减负 开、同址加速 都没开、附加内核参数 没填", base);
    List<String> all = new ArrayList<>(Arrays.asList(base,
        SlideTest.bootSet(cmd, true, 1, true, true, ""), SlideTest.bootSet(cmd, true, 2, true, true, ""),
        SlideTest.bootSet(cmd, true, 0, false, true, ""), SlideTest.bootSet(cmd, true, 0, true, false, ""),
        SlideTest.bootSet(cmd, true, 0, true, true, "androidboot.serialno=ABC123"), SlideTest.bootSet(cmd, true, 0, true, true, "um_compact=1"),
        SlideTest.bootSet(Arrays.asList("mem=1M"), true, 0, true, true, ""),
        SlideTest.bootSet(Arrays.asList("cohost=all", "vm.vsync=1"), true, 0, true, true, ""),
        SlideTest.bootSet(Arrays.asList("cohost=all", "cohost_svc=1"), true, 0, true, true, "")));
    assertEquals(all.toString(), all.size(), new java.util.HashSet<>(all).size());
    assertFalse(all.toString(), all.toString().contains("ABC123"));
    String stock = SlideTest.bootSet(cmd, false, 0, true, true, "");
    assertTrue("不是厂商系统：" + stock, stock.contains("、新加速 关、通用加速 关、") && !stock.contains("厂商系统"));
    assertTrue(SlideTest.bootSet(Arrays.asList("cohost=all", CommonTune.WATERMARK), false, 0, true, true, "").contains("通用加速 开"));

    java.util.Set<String> now = new java.util.HashSet<>();
    now.add(e.slideTest.settings());
    for (String k : new String[] {VmScreen.TOUCH_NOW_PREF, VmScreen.TOUCH_AGE_PREF}) {
      e.store.prefs().edit().putBoolean(k, false).commit();
      assertTrue(k, now.add(e.slideTest.settings()));
    }
    e.boost.set(3);  // 下次开机才算
    assertFalse(now.add(e.slideTest.settings()));
    e.bootSlide = base;
    assertTrue(e.slideTest.settings(), e.slideTest.settings().endsWith(base));
    assertEquals("没带系统文件直接映射就不提，和以前存的结果还能比", "", e.direct.slideNote());
  }

  /** 每一帧都走的新路，没在手机上跑过：不自己打开 */
  @Test public void oneGoIsOffUntilAsked() {
    assertFalse(VmGfx.oneGo);
  }

  @Test public void savesAndLoads() {
    SlideTest.Result r = SlideTest.Result.load(result(9, "直接送显 关").save());
    assertEquals("直接送显 关", r.set);
    assertEquals(result(9, "").verdict(), r.verdict());
    assertNull(SlideTest.Result.load("坏的"));
    assertNull(SlideTest.Result.load(null));
    String t = SlideTest.copyText(r, result(30, "直接送显 开"), "手机甲");
    assertTrue(t, t.contains("比上次顺") && t.contains("设置：直接送显 关") && t.contains("设置：直接送显 开") && t.contains("\n1) 1.5 秒"));
  }

  private void tap(VmScreen s, int action) {
    long t = SystemClock.uptimeMillis();
    s.onTouchEvent(MotionEvent.obtain(t, t, action, 100, 200, 0));
  }

  /** 按下以前先说开不开、两边的刷新率；关掉就说关；抬起后把算好的写进日志 */
  @Test public void tellsTheRenderer() throws Exception {
    VmScreen s = new VmScreen(RuntimeEnvironment.getApplication(), 1000, 2000, true);
    s.layout(0, 0, 1000, 2000);
    tap(s, MotionEvent.ACTION_DOWN);
    assertEquals(1, VmGfx.testSlideOn.size());
    assertTrue(VmGfx.testSlideOn.get(0), VmGfx.testSlideOn.get(0).startsWith("1 ") && VmGfx.testSlideOn.get(0).endsWith(" 60"));
    tap(s, MotionEvent.ACTION_MOVE);
    assertEquals(1, VmGfx.testSlideOn.size());
    VmGfx.testSlides = SlideLogTest.LINE + "\n";
    tap(s, MotionEvent.ACTION_UP);
    for (int i = 0; i < 400 && !VmGfx.testSlides.isEmpty(); i++) Thread.sleep(10);
    assertEquals("取走了", "", VmGfx.testSlides);
    assertTrue(VmGfx.testSlideOn.get(1), VmGfx.testSlideOn.get(1).startsWith("-1 "));
    e.store.prefs().edit().putBoolean(SlideWatch.PREF, false).commit();
    tap(s, MotionEvent.ACTION_DOWN);
    assertTrue(VmGfx.testSlideOn.get(2), VmGfx.testSlideOn.get(2).startsWith("0 "));
  }

  @Test public void notWithoutAVm() {
    assertEquals("先开机，等安卓启动完成", e.slideTest.cannot());
    e.slideTest.ready();
    e.slideTest.start(null);
    assertEquals(SlideTest.READY, e.slideTest.state());  // 没开始滑
    assertTrue(VmGfx.testInput.isEmpty());
    e.slideTest.cancel("离开了画面");
    assertEquals(SlideTest.IDLE, e.slideTest.state());
  }
}
