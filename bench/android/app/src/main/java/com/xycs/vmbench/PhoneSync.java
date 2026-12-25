package com.xycs.vmbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.IOException;
import java.util.TimeZone;
import java.util.function.Supplier;

/**
 * 开完机以后把手机的时区（只在虚拟机还是 GMT 时）和电量送进虚拟机。命令走 {@link GuestShell}，一次一条，避开测速、抓现场这些活；
 * 没成功只记日志，不打扰用户。状态都在界面线程上改。这次开机有虚拟电池（补丁 0125）时，同一个脚本改为写它的文件。
 */
final class PhoneSync {
  interface Io {
    /** 现在不能往虚拟机送命令的原因；null = 可以 */
    String busy();

    GuestShell.Res run(String script) throws IOException;

    void note(String msg);
  }

  static final long BUSY_RETRY_MS = 15_000;

  private final Context ctx;
  private final SharedPreferences prefs;
  private final Io io;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Runnable pump = this::pump;
  private boolean on, inFlight, reset;
  /** 每次开机、停止加一：上一次开机没跑完的命令，结果作废 */
  private int gen;
  private String zone;
  private GuestDefaults.Battery now;
  private GuestDefaults.Throttle gate = new GuestDefaults.Throttle();
  private boolean failNoted;
  private GuestDefaults.BatteryBy by = GuestDefaults.BatteryBy.COMMAND;

  PhoneSync(Context ctx, SharedPreferences prefs, Io io) {
    this.ctx = ctx;
    this.prefs = prefs;
    this.io = io;
  }

  private final BroadcastReceiver rx = new BroadcastReceiver() {
    @Override
    public void onReceive(Context c, Intent i) {
      now = read(i);
      pump();
    }
  };

  private static GuestDefaults.Battery read(Intent i) {
    if (i == null) return null;
    return GuestDefaults.Battery.of(i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), i.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
        i.getIntExtra(BatteryManager.EXTRA_STATUS, 0), i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
        i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0), i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0));
  }

  /** 手机现在的电量（粘性广播，不用注册）；没报是 null */
  static GuestDefaults.Battery read(Context c) {
    return read(c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)));
  }

  /** 手机电池还剩多少微安时，不知道是 0。要等系统服务回答，不要在界面线程上调 */
  static int charge(Context c) {
    try {
      BatteryManager m = c.getSystemService(BatteryManager.class);
      return m == null ? 0 : Math.max(0, m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER));
    } catch (RuntimeException e) {
      return 0;
    }
  }

  /** 安卓启动完成（任何线程）。by = 这次开机的电量由谁给 */
  void booted(GuestDefaults.BatteryBy by) {
    ui.post(() -> {
      end();
      on = true;
      this.by = by;
      gate = new GuestDefaults.Throttle();
      reset = false;
      failNoted = false;
      zone = prefs.getBoolean(GuestDefaults.PREF_LOCALE, true) ? GuestDefaults.zoneScript(TimeZone.getDefault().getID()) : null;
      if (by == GuestDefaults.BatteryBy.TYPED && prefs.getBoolean(GuestDefaults.PREF_BATTERY, true)) io.note("附加内核参数里写了 " + GuestDefaults.BATTERY_ARG + "=，这次开机电量不跟随手机");
      IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);  // 粘性广播：注册完马上就有一次
      if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
      else ctx.registerReceiver(rx, f);
      pump();
    });
  }

  /** 虚拟机停了、或者要重新开机（任何线程） */
  void stop() {
    ui.post(this::end);
  }

  /** 设置里的「电量跟随手机」改了 */
  void batterySwitched() {
    if (!on || by == GuestDefaults.BatteryBy.TYPED) return;
    reset = !prefs.getBoolean(GuestDefaults.PREF_BATTERY, true);  // 还没送过也要：虚拟电池开机时就带着数
    pump();
  }

  private void end() {
    gen++;
    inFlight = false;
    ui.removeCallbacks(pump);
    if (!on) return;
    on = false;
    ctx.unregisterReceiver(rx);
  }

  private void pump() {
    ui.removeCallbacks(pump);
    if (!on || inFlight) return;
    GuestDefaults.Battery b = by != GuestDefaults.BatteryBy.TYPED && prefs.getBoolean(GuestDefaults.PREF_BATTERY, true) ? now : null;
    long wait = zone != null || reset ? 0 : gate.waitMs(b, SystemClock.elapsedRealtime());
    if (wait < 0) return;
    if (wait == 0 && io.busy() != null) wait = BUSY_RETRY_MS;
    if (wait > 0) {
      ui.postDelayed(pump, wait);
      return;
    }
    if (zone != null) {
      String s = zone;
      zone = null;
      run("时区", () -> s, r -> {
        if (r != null && r.rc == 0) io.note("虚拟机的时区从 GMT 改成了手机的 " + TimeZone.getDefault().getID());
        return r != null && (r.rc == 0 || r.rc == GuestDefaults.ZONE_KEPT);
      });
    } else if (reset) {
      reset = false;
      run("电量", () -> GuestDefaults.BATTERY_RESET, r -> {
        gate = new GuestDefaults.Throttle();
        return r != null && r.rc == 0;
      });
    } else {
      boolean device = by == GuestDefaults.BatteryBy.DEVICE;
      run("电量", () -> (device ? b.withCharge(charge(ctx)) : b).script(), r -> {
        boolean ok = r != null && r.rc == 0;
        gate.tried(b, SystemClock.elapsedRealtime(), ok);
        return ok;
      });
    }
  }

  private interface After {
    /** 界面线程；r = null 表示没能跑。返回算不算成功 */
    boolean done(GuestShell.Res r);
  }

  /** script 在后台线程上才取 */
  private void run(String what, Supplier<String> script, After after) {
    inFlight = true;
    int g = gen;
    new Thread(() -> {
      GuestShell.Res r = null;
      String why;
      try {
        r = io.run(script.get());
        why = "退出码 " + r.rc + " " + r.errText();
      } catch (IOException | RuntimeException e) {
        why = String.valueOf(e.getMessage());
      }
      GuestShell.Res res = r;
      String w = why.trim().replace('\n', ' ');
      ui.post(() -> {
        if (g != gen) return;
        inFlight = false;
        if (!after.done(res) && !failNoted) {
          failNoted = true;  // 一次开机只说一遍
          io.note(what + "没能跟随手机：" + (w.length() > 200 ? w.substring(0, 200) : w));
        }
        pump();
      });
    }, "phone-sync").start();
  }
}
