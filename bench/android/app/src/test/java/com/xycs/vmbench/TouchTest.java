package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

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

/** 手指 → 送进虚拟机的事件：攒着的点和它们的时间，只在内核认得时才送 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29)
public class TouchTest {
  private static final int AGE = 0xfffe;
  private VmScreen s;
  private List<int[]> sent;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    StoreFixture.reopen();
    VmGfx.setForTest(0, null);
    sent = VmGfx.testInput = new CopyOnWriteArrayList<>();
    s = new VmScreen(RuntimeEnvironment.getApplication(), 1000, 2000, true);
    s.layout(0, 0, 1000, 2000);
  }

  @After public void tearDown() {
    VmScreen.kernelTakesAges = false;
    VmGfx.setForTest(null, null);
  }

  /** 一次拖动：按下、一个攒了 hist 个旧点的移动、抬起；fingers 根手指 */
  private List<int[]> drag(int hist, int fingers) throws Exception {
    MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[fingers];
    MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[fingers];
    for (int i = 0; i < fingers; i++) {
      pp[i] = new MotionEvent.PointerProperties();
      pp[i].id = i;
      pc[i] = new MotionEvent.PointerCoords();
      pc[i].x = 100 + i;
      pc[i].y = 200;
    }
    long t = 5_000_000;  // 微秒的低 32 位装不下：要回绕，不能截成别的
    int before = sent.size();
    s.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 1, Arrays.copyOf(pp, 1), Arrays.copyOf(pc, 1), 0, 0, 1, 1, 0, 0, 0, 0));
    MotionEvent m = null;
    for (int h = 0; h <= hist; h++) {
      for (MotionEvent.PointerCoords c : pc) c.y = 300 + h;
      if (m == null) m = MotionEvent.obtain(t, t + 10 + h, MotionEvent.ACTION_MOVE, fingers, pp, pc, 0, 0, 1, 1, 0, 0, 0, 0);
      else m.addBatch(t + 10 + h, pc, 0);
    }
    assertEquals(hist, m.getHistorySize());
    s.onTouchEvent(m);
    s.onTouchEvent(MotionEvent.obtain(t, t + 500, MotionEvent.ACTION_UP, 1, Arrays.copyOf(pp, 1), Arrays.copyOf(pc, 1), 0, 0, 1, 1, 0, 0, 0, 0));
    // 抬起那一批到了就是都到了
    for (int i = 0; i < 300; i++) {
      List<int[]> now = new ArrayList<>(sent.subList(before, sent.size()));
      if (!now.isEmpty()) {
        int[] l = now.get(now.size() - 1);
        for (int k = 0; k < l.length; k += 3) if (l[k] == VmScreen.EV_KEY && l[k + 1] == VmScreen.BTN_TOUCH && l[k + 2] == 0) return now;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("没等到抬起");
  }

  /** 每一帧：时刻（没有是 -1）、第一根手指的 y */
  private static List<String> frames(List<int[]> all) {
    List<String> r = new ArrayList<>();
    String age = "-", y = "-";
    int n = 0;
    for (int[] b : all) {
      for (int k = 0; k < b.length; k += 3, n++) {
        if (b[k] == AGE) {
          assertEquals("时刻要在一帧的最前面", 0, n);
          age = "" + (b[k + 2] - (int) 5_000_000_000L) / 1000;
        } else if (b[k] == VmScreen.EV_ABS && b[k + 1] == 0x36 && y.equals("-")) {
          y = "" + Math.round(b[k + 2] * 2000f / 32767);
        } else if (b[k] == VmScreen.EV_SYN) {
          r.add(age + ":" + y);
          age = y = "-";
          n = -1;
        }
      }
      assertEquals("一批要在一帧的末尾断开", 0, n);
    }
    return r;
  }

  @Test public void anOldKernelGetsWhatItAlwaysGot() throws Exception {
    assertEquals(Arrays.asList("-:200", "-:303", "-:-"), frames(drag(3, 1)));
  }

  @Test public void everySampleWithItsTime() throws Exception {
    VmScreen.kernelTakesAges = true;
    assertEquals(Arrays.asList("0:200", "10:300", "11:301", "12:302", "13:303", "500:-"), frames(drag(3, 1)));
    // 关掉开关：和老内核一样
    VmEngine.get(RuntimeEnvironment.getApplication()).store.prefs().edit().putBoolean(VmScreen.TOUCH_AGE_PREF, false).commit();
    assertEquals(Arrays.asList("-:200", "-:303", "-:-"), frames(drag(3, 1)));
  }

  @Test public void manyFingersAndSamplesAreSplitBetweenFrames() throws Exception {
    VmScreen.kernelTakesAges = true;
    List<int[]> all = drag(40, 10);
    List<String> f = frames(all);
    assertEquals(43, f.size());
    for (int i = 0; i <= 40; i++) assertEquals((10 + i) + ":" + (300 + i), f.get(i + 1));
    for (int[] b : all) assertTrue("渲染器一次最多收 512 个：" + b.length / 3, b.length / 3 <= 512);
    assertTrue(all.size() > 3);
  }

  @Test @Config(sdk = 35) public void newPhonesGiveNanoseconds() throws Exception {
    VmScreen.kernelTakesAges = true;
    assertEquals(Arrays.asList("0:200", "10:300", "11:301", "500:-"), frames(drag(1, 1)));
  }
}
