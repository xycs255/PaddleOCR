package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import java.io.File;
import java.io.FileOutputStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** App 图标和状态栏小图标：画得出来，锁孔是空的，图形没超出系统裁剪后的安全区 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35)
public class IconTest {
  private static Bitmap draw(int id, int px) throws Exception {
    Drawable d = RuntimeEnvironment.getApplication().getDrawable(id);
    Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
    d.setBounds(0, 0, px, px);
    d.draw(new Canvas(b));
    File f = new File("build/ui-shots/icon-" + RuntimeEnvironment.getApplication().getResources().getResourceEntryName(id) + ".png");
    f.getParentFile().mkdirs();
    try (FileOutputStream o = new FileOutputStream(f)) {
      b.compress(Bitmap.CompressFormat.PNG, 100, o);
    }
    return b;
  }

  @Test
  public void foregroundIsAPhoneWithAKeyhole() throws Exception {
    Bitmap b = draw(R.drawable.ic_launcher_foreground, 432);  // 1 单位 = 4 像素
    assertEquals(Color.WHITE, b.getPixel(54 * 4, 35 * 4));
    assertEquals("锁孔", 0, Color.alpha(b.getPixel(54 * 4, 50 * 4)));
    for (int y = 0; y < 432; y++)
      for (int x = 0; x < 432; x++)
        if (Color.alpha(b.getPixel(x, y)) != 0)
          assertTrue(x + "," + y, Math.hypot(x / 4.0 - 54, y / 4.0 - 54) <= 33);
  }

  @Test
  public void theLauncherIconHasAllLayers() throws Exception {
    Bitmap b = draw(R.mipmap.ic_launcher, 288);
    assertEquals(Color.WHITE, b.getPixel(144, 80));
    assertEquals("底是上浅下深的蓝", 0xFF4685F8, b.getPixel(144, 130));
  }

  /** 安卓 6–7.1 用的那张：这里装的安卓都会选新的那套，所以直接看文件，三处图形必须是同一个 */
  @Test
  public void everyIconUsesTheSameShape() throws Exception {
    String shape = null;
    for (String f : new String[] {"drawable/ic_launcher_foreground", "mipmap-anydpi/ic_launcher", "drawable/ic_stat_vm"}) {
      String x = new String(java.nio.file.Files.readAllBytes(new File("src/main/res/" + f + ".xml").toPath()), "UTF-8");
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("evenOdd\"\\s+android:pathData=\"([^\"]+)\"").matcher(x);
      assertTrue(f, m.find());
      if (shape == null) shape = m.group(1);
      assertEquals(f, shape, m.group(1));
    }
  }

  @Test
  public void statusBarIconIsOnlyAShape() throws Exception {
    Bitmap b = draw(R.drawable.ic_stat_vm, 96);
    assertEquals(0, Color.alpha(b.getPixel(2, 2)));
    assertEquals(Color.WHITE, b.getPixel(48, 14));
    assertEquals(0, Color.alpha(b.getPixel(48, 42)));
  }
}
