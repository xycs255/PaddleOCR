package com.xycs.vmbench;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

/** 「虚拟安卓」几个状态的界面截图（浅色、深色），看布局用，不做断言。 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, qualifiers = "w411dp-h891dp-xxhdpi")
public class UiShotTest {
  static final File OUT = new File("build/ui-shots");

  @Test public void lightFirstRun() throws Exception { shot("1-first-run", false, false, false); }
  @Test public void lightReady() throws Exception { shot("2-ready", false, true, false); }
  @Test public void lightRunning() throws Exception { shot("3-running", false, true, true); }
  @Test @Config(qualifiers = "+night") public void darkReady() throws Exception { shot("4-ready-dark", true, true, false); }
  @Test @Config(qualifiers = "+night") public void darkRunning() throws Exception { shot("5-running-dark", true, true, true); }
  @Test public void lightScreen() throws Exception { screenTab = true; shot("6-screen", false, true, true); }
  boolean screenTab;

  private void shot(String name, boolean dark, boolean ready, boolean running) throws Exception {
    File files = RuntimeEnvironment.getApplication().getFilesDir();
    if (ready) {
      File d = new File(files, "android14");
      d.mkdirs();
      for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"})
        new File(d, p).createNewFile();
    }
    ActivityController<AndroidVmActivity> c = Robolectric.buildActivity(AndroidVmActivity.class).setup();
    AndroidVmActivity a = c.get();
    if (running) {
      set(a, "vm", new Process() {
        public java.io.OutputStream getOutputStream() { return null; }
        public java.io.InputStream getInputStream() { return null; }
        public java.io.InputStream getErrorStream() { return null; }
        public int waitFor() { return 0; }
        public int exitValue() { return 0; }
        public void destroy() {}
      });
      call(a, "showStatus", new Class<?>[] {String.class, int.class}, "启动中（7/12）：system_server，已用 48 秒", Ui.WORK);
      call(a, "append", new Class<?>[] {String.class}, "[   48.120] init: starting service 'zygote'...\n[   49.502] servicemanager: Found android.hardware.graphics.composer3");
    }
    call(a, "refresh", new Class<?>[] {});
    if (screenTab) call(a, "showScreen", new Class<?>[] {boolean.class}, true);
    ShadowLooper.idleMainLooper();
    View root = a.getWindow().getDecorView();
    int w = 1233, h = 2673;  // 411x891dp @3x
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
    root.layout(0, 0, w, h);
    Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    root.draw(new Canvas(bmp));
    OUT.mkdirs();
    try (FileOutputStream o = new FileOutputStream(new File(OUT, name + ".png"))) {
      bmp.compress(Bitmap.CompressFormat.PNG, 100, o);
    }
  }

  static void set(Object o, String f, Object v) throws Exception {
    Field fl = o.getClass().getDeclaredField(f);
    fl.setAccessible(true);
    fl.set(o, v);
  }

  static void call(Object o, String m, Class<?>[] types, Object... args) throws Exception {
    Method me = o.getClass().getDeclaredMethod(m, types);
    me.setAccessible(true);
    me.invoke(o, args);
  }
}
