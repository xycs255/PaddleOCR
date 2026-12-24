package com.xycs.vmbench;

import android.view.Display;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowDisplayManager;

/** 单测里的手机屏幕：第一个是现在的刷新率，后面是另外还支持的（编号 1、2……） */
final class RefreshShadow {
  private RefreshShadow() {}

  static void modes(float... hz) throws Exception {
    Display.Mode now = PhoneScreen.main(RuntimeEnvironment.getApplication()).getMode();
    Display.Mode[] m = new Display.Mode[hz.length];
    for (int i = 0; i < hz.length; i++) {
      m[i] = Display.Mode.class.getConstructor(int.class, int.class, int.class, float.class)
          .newInstance(i == 0 ? now.getModeId() : i, now.getPhysicalWidth(), now.getPhysicalHeight(), hz[i]);
    }
    ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY, m);
  }
}
