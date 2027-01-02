package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** 手机的清理关 App 以前打的招呼（{@link PhoneWarn}）：格式照反编译里的写，乱写的也不能出错 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PhoneWarnTest {
  private final List<String> said = Collections.synchronizedList(new ArrayList<>());
  private final PhoneWarn w = new PhoneWarn(new PhoneWarn.Io() {
    @Override public void warned(boolean kill, boolean heap, long pss, String say) { said.add(kill + " " + heap + " " + pss + " " + say); }
    @Override public void save() { said.add("存"); }
  });

  private static Intent intent(String action, int type, Binder back, long pss) {
    Bundle a = new Bundle(), b = new Bundle();
    a.putInt("notifyType", type);
    a.putInt("notifyId", 7);
    a.putString("reason", "Excessive PSS Usage\n; rm");
    if (back != null) a.putBinder("callback", back);
    b.putLong("pss", pss * 1024);
    b.putLong("pssLimit", 5000 * 1024);
    return new Intent(action).putExtra("common", a).putExtra("extra", b);
  }

  @Test public void itIsHeardOnlyWhileAMachineRuns() {
    Context c = RuntimeEnvironment.getApplication();
    w.listen(c);
    c.sendBroadcast(intent(PhoneWarn.TRIM, 1001, null, 5060));
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    assertEquals(said.toString(), 1, said.size());
    assertTrue(said.get(0), said.get(0).startsWith("false false 5060 Excessive PSS Usage rm，种类 1001，量到 5060 MB，上限写着 5000"));
    w.stop(c);
    w.stop(c);
    c.sendBroadcast(intent(PhoneWarn.TRIM, 1001, null, 5060));
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    assertEquals(1, said.size());
  }

  @Test public void beforeTheEndTheMachineSavesAndThenItIsAnswered() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    int[] got = new int[4];
    Binder back = new Binder() {
      @Override protected boolean onTransact(int code, Parcel p, Parcel r, int flags) {
        p.setDataPosition(0);
        got[0] = code;
        for (int i = 1; i < 4; i++) got[i] = p.readInt();
        said.add("回");
        done.countDown();
        return true;
      }
    };
    w.onReceive(null, intent(PhoneWarn.KILL, 1001, back, 5100));
    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertEquals(Arrays.asList("存", "回"), said.subList(1, 3));
    assertTrue(said.get(0), said.get(0).startsWith("true "));
    assertEquals("[1, 1001, 7, 0]", Arrays.toString(got));
  }

  @Test public void nonsenseIsHarmless() {
    w.onReceive(null, new Intent(PhoneWarn.TRIM));
    w.onReceive(null, new Intent("else"));
    w.onReceive(null, intent(PhoneWarn.TRIM, 2000, null, 300));
    w.onReceive(null, intent(PhoneWarn.TRIM, 1001, null, -5));
    w.onReceive(null, new Intent(PhoneWarn.TRIM).putExtra("extra", new Bundle()).putExtra("common", "x"));
    assertEquals(4, said.size());
    for (String s : said) assertTrue(s, s.contains(" -1 "));
    assertTrue("Java 堆的不算在虚拟机头上", said.get(1).startsWith("false true"));
  }
}
