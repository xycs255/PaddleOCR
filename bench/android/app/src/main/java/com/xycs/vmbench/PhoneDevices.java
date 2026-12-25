package com.xycs.vmbench;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

/** {@link DevHub} 的手机这一端：安卓的传感器和定位。线程第一次有事时才建，没事时睡着 */
final class PhoneDevices implements DevHub.Phone, SensorEventListener {
  private static final int[] TYPE = {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD, 0, 0,
      Sensor.TYPE_PROXIMITY, Sensor.TYPE_LIGHT, Sensor.TYPE_PRESSURE};
  private static final long GPS_FRESH_MS = 10_000;
  /** 基站和 Wi-Fi 的多久要一次：准的里拿来垫一下；只要大致的时候 */
  private static final long NET_MS = 5000, COARSE_MS = 60_000;

  private final Context ctx;
  private DevHub hub;
  private Handler h;
  private long gpsAt = -GPS_FRESH_MS;
  /** 分成两个，才能只停其中一个 */
  private final Where gps = new Where(), net = new Where();
  /** 要准的时候，基站和 Wi-Fi 的也在要 */
  private boolean netToo;
  private final Runnable netBack = this::netBack;
  /** 上次要位置时手机的定位开关是什么样 */
  private int switches;
  private boolean watching;
  private final BroadcastReceiver watch = new BroadcastReceiver() {
    @Override
    public void onReceive(Context c, Intent i) {
      LocationManager m = ctx.getSystemService(LocationManager.class);
      // 开关动一次会来好几个广播，没变的不理：重新要一次，卫星会断一下
      if (watching && m != null && switches(m) != switches) hub.switched();
    }
  };

  PhoneDevices(Context c) {
    ctx = c;
  }

  void attach(DevHub d) {
    hub = d;
  }

  private synchronized Handler handler() {
    if (h == null) {
      HandlerThread t = new HandlerThread("vm-devices");
      t.setDaemon(true);
      t.start();
      h = new Handler(t.getLooper());
    }
    return h;
  }

  private SensorManager sm() {
    return ctx.getSystemService(SensorManager.class);
  }

  private Sensor sensor(int s) {
    SensorManager m = sm();
    return m == null ? null : m.getDefaultSensor(TYPE[s]);
  }

  @Override
  public boolean has(int s) {
    return sensor(s) != null;
  }

  @Override
  public void sensor(int s, int periodMs) {
    Sensor x = sensor(s);
    if (x == null) return;
    sm().unregisterListener(this, x);
    if (periodMs > 0) sm().registerListener(this, x, periodMs * 1000, handler());
  }

  @Override
  public void onSensorChanged(SensorEvent e) {
    int type = e.sensor.getType();
    for (int s : DevHub.ALL) {
      if (TYPE[s] != type) continue;
      float[] v = e.values;
      // 各家的「远」数值不一样，虚拟机里的传感器最大是 1：近 = 0，远 = 1
      float x = s == DevHub.PROXIMITY ? (v[0] < e.sensor.getMaximumRange() ? 0 : 1) : v[0];
      hub.reading(s, e.timestamp, x, v.length > 1 ? v[1] : 0, v.length > 2 ? v[2] : 0);
      return;
    }
  }

  @Override
  public void onAccuracyChanged(Sensor s, int accuracy) {}

  /** 用户允许了哪种定位：{@link DevHub#NONE} / COARSE / FINE */
  static int allowed(Context c) {
    if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) return DevHub.FINE;
    return c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ? DevHub.COARSE : DevHub.NONE;
  }

  @Override
  public DevHub.Trouble locate(int how) {
    LocationManager m = ctx.getSystemService(LocationManager.class);
    if (m == null) return how == DevHub.NONE ? null : DevHub.Trouble.NO_HARDWARE;
    m.removeUpdates(gps);
    m.removeUpdates(net);
    cancel(netBack);
    netToo = false;
    gpsAt = -GPS_FRESH_MS;
    watch(how != DevHub.NONE);
    if (how == DevHub.NONE) return null;
    switches = switches(m);
    if (allowed(ctx) < how) return how == DevHub.FINE ? DevHub.Trouble.NOT_EXACT : DevHub.Trouble.NOT_ALLOWED;
    if (Build.VERSION.SDK_INT >= 28 && !m.isLocationEnabled()) return DevHub.Trouble.SWITCH_OFF;
    boolean fine = how == DevHub.FINE, sat = fine && listen(m, gps, LocationManager.GPS_PROVIDER, 1000);
    // 模糊的只要大致位置：先用基站和 Wi-Fi，没有这个服务的手机（安卓 12 起）才开卫星，系统给的也是大致的
    boolean cell = listen(m, net, LocationManager.NETWORK_PROVIDER, fine ? NET_MS : COARSE_MS);
    netToo = fine && cell;
    if (!fine && !cell && Build.VERSION.SDK_INT >= 31) sat = listen(m, gps, LocationManager.GPS_PROVIDER, COARSE_MS);
    return sat || cell ? null : DevHub.Trouble.NOT_NOW;
  }

  /** 只在虚拟机真的在要手机的位置时留意定位开关 */
  private void watch(boolean on) {
    if (on == watching) return;
    watching = on;
    if (!on) {
      ctx.unregisterReceiver(watch);
      return;
    }
    IntentFilter f = new IntentFilter(LocationManager.MODE_CHANGED_ACTION);
    f.addAction(LocationManager.PROVIDERS_CHANGED_ACTION);
    if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(watch, f, null, handler(), Context.RECEIVER_NOT_EXPORTED);
    else ctx.registerReceiver(watch, f, null, handler());
  }

  private static int switches(LocationManager m) {
    return (Build.VERSION.SDK_INT < 28 || m.isLocationEnabled() ? 1 : 0) | (enabled(m, LocationManager.GPS_PROVIDER) ? 2 : 0)
        | (enabled(m, LocationManager.NETWORK_PROVIDER) ? 4 : 0);
  }

  private static boolean enabled(LocationManager m, String provider) {
    try {
      return m.isProviderEnabled(provider);
    } catch (SecurityException | IllegalArgumentException e) {
      return false;  // 老系统上没权限、没有这个时会抛
    }
  }

  /** 卫星断了一会儿：再去问基站和 Wi-Fi */
  private void netBack() {
    long left = gpsAt + GPS_FRESH_MS - now();
    if (left > 0) post(netBack, left);
    else netToo = listen(ctx.getSystemService(LocationManager.class), net, LocationManager.NETWORK_PROVIDER, NET_MS);
  }

  private boolean listen(LocationManager m, Where to, String provider, long ms) {
    try {
      if (!m.isProviderEnabled(provider)) return false;
      m.requestLocationUpdates(provider, ms, 0, to, handler().getLooper());
      Location l = m.getLastKnownLocation(provider);
      long age = l == null ? Long.MAX_VALUE : (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000;
      if (age < (ms == COARSE_MS ? DevHub.FUZZY_STALE_MS : 10_000)) handler().post(() -> place(l));
      return true;
    } catch (SecurityException | IllegalArgumentException e) {
      return false;  // 刚好被收回了，或者这台手机没有这个
    }
  }

  private void place(Location l) {
    long now = now();
    if (LocationManager.GPS_PROVIDER.equals(l.getProvider())) {
      gpsAt = now;
      if (netToo) {  // 有卫星的，基站和 Wi-Fi 的反正不要：别让手机白找
        netToo = false;
        ctx.getSystemService(LocationManager.class).removeUpdates(net);
        post(netBack, GPS_FRESH_MS);
      }
    } else if (now - gpsAt < GPS_FRESH_MS) return;  // 有卫星的就不要网络的：两个差几十米，会来回跳
    hub.located(new DevHub.Fix(l.getLatitude(), l.getLongitude(), l.hasAltitude() ? l.getAltitude() : Double.NaN,
        l.hasSpeed() ? l.getSpeed() : Double.NaN, l.hasBearing() ? l.getBearing() : Double.NaN, l.getTime()));
  }

  private final class Where implements LocationListener {
    @Override
    public void onLocationChanged(Location l) {
      place(l);
    }

    // 安卓 10 及以前这三个没有默认的，不写会崩。开关动了看 watch：这两个只有已经在要的时候才来
    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}

    @Override
    public void onProviderEnabled(String provider) {}

    @Override
    public void onProviderDisabled(String provider) {}
  }

  @Override
  public void post(Runnable r, long delayMs) {
    handler().postDelayed(r, delayMs);
  }

  @Override
  public void cancel(Runnable r) {
    handler().removeCallbacks(r);
  }

  @Override
  public long now() {
    return SystemClock.elapsedRealtime();
  }

  @Override
  public long utc() {
    return System.currentTimeMillis();
  }
}
