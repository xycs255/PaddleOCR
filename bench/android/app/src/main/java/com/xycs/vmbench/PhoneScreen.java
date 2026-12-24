package com.xycs.vmbench;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.Window;
import android.view.WindowManager;

/** 手机屏幕支持哪些刷新率、向它要哪一个（docs/refresh-rate.md §2.5） */
final class PhoneScreen {
  private PhoneScreen() {}

  /** 手机自己的那块屏；拿不到是 null */
  static Display main(Context ctx) {
    DisplayManager m = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
    return m == null ? null : m.getDisplay(Display.DEFAULT_DISPLAY);
  }

  /** 现在这个分辨率下的刷新率；别的分辨率的不算（为了刷新率换分辨率会黑一下屏） */
  static float[] rates(Display d) {
    if (d == null) return new float[0];
    Display.Mode[] all = d.getSupportedModes();
    long cur = size(d.getMode());
    float[] r = new float[all.length];
    int n = 0;
    for (Display.Mode m : all) if (size(m) == cur) r[n++] = m.getRefreshRate();
    return java.util.Arrays.copyOf(r, n);
  }

  private static long size(Display.Mode m) {
    return (long) m.getPhysicalWidth() << 32 | m.getPhysicalHeight();
  }

  /** hz 对应的显示模式；没有是 0 */
  static int mode(Display d, int hz) {
    if (d == null || hz <= 0) return 0;
    Display.Mode[] all = d.getSupportedModes();
    int[] ids = new int[all.length + 1];
    long[] sizes = new long[ids.length];
    float[] rates = new float[ids.length];
    for (int i = 0; i <= all.length; i++) {  // 最后一个是现在的
      Display.Mode m = i < all.length ? all[i] : d.getMode();
      ids[i] = m.getModeId();
      sizes[i] = size(m);
      rates[i] = m.getRefreshRate();
    }
    return RefreshRate.mode(ids, sizes, rates, all.length, hz);
  }

  /** 这个窗口想要的显示模式（0 = 没有要求）；一样就不动，免得窗口白白重新排一遍 */
  static void ask(Window w, int modeId) {
    WindowManager.LayoutParams a = w.getAttributes();
    if (a.preferredDisplayModeId == modeId) return;
    a.preferredDisplayModeId = modeId;
    w.setAttributes(a);
  }
}
