package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Looper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 开机后的时区、电量同步：什么时候送、忙的时候等、停了以后不再送、失败只说一遍 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PhoneSyncTest {
  private Application app;
  private SharedPreferences prefs;
  private PhoneSync s;
  private final List<String> ran = Collections.synchronizedList(new ArrayList<>());
  private final List<String> notes = new ArrayList<>();
  private volatile String busy;
  private volatile int rc;
  private volatile IOException boom;
  private final TimeZone old = TimeZone.getDefault();

  @Before public void setUp() {
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
    app = RuntimeEnvironment.getApplication();
    prefs = app.getSharedPreferences("t", Context.MODE_PRIVATE);
    s = new PhoneSync(app, prefs, new PhoneSync.Io() {
      @Override public String busy() { return busy; }
      @Override public GuestShell.Res run(String script) throws IOException {
        ran.add(script);
        if (boom != null) throw boom;
        return new GuestShell.Res(rc, new byte[0], "Can't find service".getBytes());
      }
      @Override public void note(String msg) { notes.add(msg); }
    });
    battery(80);
  }

  @After public void tearDown() {
    TimeZone.setDefault(old);
  }

  private void battery(int level) {
    app.sendStickyBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, level).putExtra(BatteryManager.EXTRA_SCALE, 100)
        .putExtra(BatteryManager.EXTRA_STATUS, 3).putExtra(BatteryManager.EXTRA_TEMPERATURE, 300));
  }

  /** 过 sec 秒，中间让后台线程把活做完 */
  private void pass(int sec) throws Exception {
    for (int i = 0; i < 6; i++) {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(sec * 1000L / 6));
      Thread.sleep(20);
    }
    shadowOf(Looper.getMainLooper()).idle();
  }

  @Test public void zoneThenBatteryThenOnlyChanges() throws Exception {
    s.booted();
    pass(1);
    assertEquals(ran.toString(), 2, ran.size());
    assertTrue(ran.get(0).contains("set-timezone Asia/Shanghai"));
    assertTrue(ran.get(1).contains("set level 80"));
    assertEquals(1, notes.size());
    battery(80);
    battery(79);
    battery(78);
    pass(30);
    assertEquals(2, ran.size());  // 一分钟内不再送
    pass(40);
    assertEquals(3, ran.size());  // 只送最新的
    assertTrue(ran.get(2).contains("set level 78"));
    pass(300);
    assertEquals(3, ran.size());
  }

  @Test public void waitsWhileTheGuestIsBusy() throws Exception {
    busy = "正在测速，等它结束";
    s.booted();
    pass(60);
    assertEquals(0, ran.size());
    busy = null;
    pass(20);
    assertEquals(2, ran.size());
  }

  @Test public void nothingAfterTheVmStops() throws Exception {
    s.booted();
    pass(1);
    s.stop();
    pass(1);
    battery(10);
    pass(300);
    assertEquals(2, ran.size());
    s.booted();  // 又开了一次机：从头送
    pass(1);
    assertEquals(4, ran.size());
  }

  @Test public void switchesOff() throws Exception {
    prefs.edit().putBoolean(GuestDefaults.PREF_LOCALE, false).putBoolean(GuestDefaults.PREF_BATTERY, false).commit();
    s.booted();
    pass(100);
    assertEquals(0, ran.size());
    // 开着机打开：马上送；再关掉：恢复成没有电池
    prefs.edit().putBoolean(GuestDefaults.PREF_BATTERY, true).commit();
    s.batterySwitched();
    pass(1);
    assertEquals(1, ran.size());
    prefs.edit().putBoolean(GuestDefaults.PREF_BATTERY, false).commit();
    s.batterySwitched();
    pass(1);
    assertEquals(GuestDefaults.BATTERY_RESET, ran.get(1));
    battery(50);
    pass(100);
    assertEquals(2, ran.size());
  }

  @Test public void failuresAreNotedOnceAndGivenUp() throws Exception {
    boom = new IOException("虚拟机的控制台没有响应");
    s.booted();
    pass(600);
    assertEquals(1 + 3, ran.size());
    assertEquals(notes.toString(), 1, notes.size());
    assertTrue(notes.get(0).contains("控制台没有响应"));
  }

  @Test public void zoneKeptIsNotAFailure() throws Exception {
    rc = GuestDefaults.ZONE_KEPT;
    prefs.edit().putBoolean(GuestDefaults.PREF_BATTERY, false).commit();
    s.booted();
    pass(5);
    assertEquals(1, ran.size());
    assertTrue(notes.toString(), notes.isEmpty());
  }
}
