package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class Undo184Test {
  /** 自动关掉的放回那一档；自己关的不动；只做一次 */
  @Test public void givesBackWhatWasTurnedOffByItself() {
    SharedPreferences p = RuntimeEnvironment.getApplication().getSharedPreferences("undo", Context.MODE_PRIVATE);
    p.edit().putInt("directMap", 0).putString("directMapOff", "「数据和程序」连着 2 次没开好（这次没开到桌面），自动关掉了，不确定是不是它的错。可以再打开试，先选「只映射数据」")
        .putInt("makerBoost", 0).putString("makerBoostOff", "第 5 档连着 2 次没开好").putBoolean("commonTune", false).putBoolean("memCap", true).putInt("memCapBad", 1).commit();
    Undo184.run(p);
    assertEquals(2, p.getInt("directMap", 0));
    assertEquals(5, p.getInt("makerBoost", 0));
    assertNull(p.getString("directMapOff", null));
    assertFalse(p.getBoolean("commonTune", true));
    assertTrue(p.getBoolean("memCap", false));
    assertEquals(0, p.getInt("memCapBad", 0));
    p.edit().putInt("directMap", 0).putString("directMapOff", "「数据和程序」").commit();
    Undo184.run(p);
    assertEquals(0, p.getInt("directMap", 0));
  }
}
