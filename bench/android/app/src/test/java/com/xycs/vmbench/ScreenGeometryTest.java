package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 横屏的触摸换算（和渲染器转画面的方向互逆）、小窗比例、录像尺寸 */
public class ScreenGeometryTest {
  private static final int M = GuestGeometry.TOUCH_MAX;

  /**
   * gfxstream texture_draw.cpp 里 zRot = 270 用的那组顶点（kVertices 第 24–27 个，「flip h, 90」）：窗口坐标 {x, y}（y 向上）→
   * 面板纹理坐标 {s, t}（t 向下）。vmgfx.cpp 在横的窗口里传的就是 270。
   */
  private static final float[][] ROT270 = {{+1, -1, 0, 1}, {+1, +1, 1, 1}, {-1, +1, 1, 0}, {-1, -1, 0, 0}};
  /** 不转（第 20–23 个，「flip v」） */
  private static final float[][] ROT0 = {{+1, -1, 1, 1}, {+1, +1, 1, 0}, {-1, +1, 0, 0}, {-1, -1, 0, 1}};

  /** 渲染器在窗口 (u, v)（左上角原点，0..1）处画的是面板的哪一点：按顶点表双线性插值 */
  private static float[] shown(float[][] table, float u, float v) {
    float x = 2 * u - 1, y = 1 - 2 * v;
    float s = 0, t = 0;
    for (float[] p : table) {
      float w = (1 + x * p[0]) / 2 * ((1 + y * p[1]) / 2);
      s += w * p[2];
      t += w * p[3];
    }
    return new float[] {s, t};
  }

  @Test public void touchHitsExactlyWhatIsDrawnUnderTheFinger() {
    int w = 2376, h = 1080;
    for (boolean land : new boolean[] {true, false})
      for (int i = 0; i <= 20; i++)
        for (int j = 0; j <= 20; j++) {
          float[] want = shown(land ? ROT270 : ROT0, i / 20f, j / 20f);
          int[] got = GuestGeometry.panelTouch(w * i / 20f, h * j / 20f, w, h, land);
          assertEquals(want[0] * M, got[0], 2);
          assertEquals(want[1] * M, got[1], 2);
        }
  }

  /** 安卓 ROTATION_90：横屏里的点 (u, v) 画在竖面板的 (1-v, u)（内容顺时针转 90 度）。手指点哪儿，虚拟机算出来就该是哪儿 */
  @Test public void guestSeesTheSamePointTheUserTouched() {
    int w = 1970, h = 896;
    for (float[] p : new float[][] {{0, 0}, {1, 0}, {0, 1}, {1, 1}, {0.25f, 0.7f}}) {
      int[] t = GuestGeometry.panelTouch(w * p[0], h * p[1], w, h, true);
      assertEquals(p[0] * M, t[1], 2);
      assertEquals(p[1] * M, M - t[0], 2);
    }
  }

  @Test public void touchOutsideTheViewIsClamped() {
    assertArrayEquals(new int[] {M, 0}, GuestGeometry.panelTouch(-5, -5, 200, 100, true));
    assertArrayEquals(new int[] {0, M}, GuestGeometry.panelTouch(500, 500, 200, 100, true));
    assertArrayEquals(new int[] {M, 0}, GuestGeometry.panelTouch(500, -1, 200, 100, false));
  }

  @Test public void pipRatioStaysInWhatAndroidAccepts() {
    assertArrayEquals(new int[] {1264, 2780}, GuestGeometry.pipRatio(1264, 2780));
    assertArrayEquals(new int[] {2780, 1264}, GuestGeometry.pipRatio(2780, 1264));
    for (int[] s : new int[][] {{1080, 2640}, {2640, 1080}, {100, 4000}, {4000, 100}, {0, 0}, {720, 1280}}) {
      int[] r = GuestGeometry.pipRatio(s[0], s[1]);
      float f = (float) r[0] / r[1];
      assertTrue(s[0] + "x" + s[1] + " → " + f, f > 0.41841f && f < 2.39f);
    }
  }

  @Test public void recordSizes() {
    assertArrayEquals(new int[] {1264, 2784}, GuestGeometry.recordSize(1264, 2780));
    assertArrayEquals(new int[] {2384, 1088}, GuestGeometry.recordSize(2376, 1080));
    assertArrayEquals(new int[] {720, 1584}, GuestGeometry.recordSize(720, 1584));
    assertEquals(4_561_920, GuestGeometry.recordBitrate(720, 1584));
    assertEquals(4_000_000, GuestGeometry.recordBitrate(320, 640));
    assertEquals(16_000_000, GuestGeometry.recordBitrate(2048, 4096));
  }

  @Test public void encoderThatClipsOneSideGetsASmallerSizeWithTheSameShape() {
    int[] want = {1264, 2784};
    assertNull(GuestGeometry.recordRetry(want, new int[] {1264, 2784}));
    assertNull(GuestGeometry.recordRetry(want, new int[] {1280, 2816}));  // 只是往上取整了
    int[] r = GuestGeometry.recordRetry(want, new int[] {1264, 2160});
    assertTrue(r[0] <= 1264 && r[1] <= 2160 && r[0] % 16 == 0 && r[1] % 16 == 0);
    assertEquals(1264.0 / 2784, (double) r[0] / r[1], 0.01);
  }
}
