package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 传感器、定位：goldfish 驱动那边说什么、手机这边该开什么关什么、送过去的字驱动认不认 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DevHubTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  /** 假的手机：记下开了什么；时间自己走 */
  private static final class Fake implements DevHub.Phone, DevHub.Out {
    final TreeMap<Integer, Integer> sensors = new TreeMap<>();
    final List<String> sent = new ArrayList<>();
    final TreeMap<Long, Runnable> later = new TreeMap<>();
    long now = 1000;
    int locating, mask = -1, locates, calls;
    DevHub.Trouble refuse;

    @Override public boolean has(int s) { return s != DevHub.PRESSURE; }
    @Override public void sensor(int s, int ms) { calls++; if (ms == 0) sensors.remove(s); else sensors.put(s, ms); }
    @Override public DevHub.Trouble locate(int how) { locates++; if (refuse != null && how != 0) { locating = 0; return refuse; } locating = how; return null; }
    @Override public void post(Runnable r, long ms) { if (ms == 0) r.run(); else later.put(now + ms, r); }
    @Override public void cancel(Runnable r) { later.values().remove(r); }
    @Override public long now() { return now; }
    @Override public long utc() { return 1766649723000L; }  // 2025-12-25 08:02:03 UTC
    @Override public void sensors(int m) { mask = m; }
    @Override public boolean send(int id, byte[] d, int n) { sent.add(id + "=" + new String(d, 0, n, StandardCharsets.US_ASCII)); return true; }

    void run(long ms) {
      long end = now + ms;
      while (!later.isEmpty() && later.firstKey() <= end) {
        now = later.firstKey();
        later.pollFirstEntry().getValue().run();
      }
      now = end;
    }

    String take() { String s = String.join(" ", sent); sent.clear(); return s; }
  }

  private final Fake f = new Fake();
  private final DevHub d = new DevHub(f, f, () -> {});
  private VmConfig c;

  @Before public void up() {
    c = new VmConfig("a", tmp.getRoot());
  }

  private void boot(int api) {
    d.start(c, api, d.maskFor(c));
  }

  private void sensorsUp(int api) {
    c.sensors = DevHub.REAL;
    boot(api);
    d.on(1, DevHub.OPEN, "vmsens");
    d.on(2, DevHub.OPEN, "sensors");
    f.take();
  }

  // ---- 传感器 ----

  @Test public void nothingIsGivenByDefault() {
    boot(0);
    assertEquals(0, f.mask);
    d.on(5, DevHub.OPEN, "gps");
    f.run(60_000);
    d.on(5, DevHub.CLOSE, "gps");
    assertEquals("", f.take());
    assertEquals(0, f.locates + f.calls);
    assertTrue("没有定时器", f.later.isEmpty());
  }

  @Test public void aSensorRunsOnlyWhileTheGuestListens() {
    c.sensors = DevHub.REAL;
    boot(34);
    assertEquals("有的才给：加速度计、陀螺仪、指南针、距离、光线", 0b1100111, f.mask);
    d.on(1, DevHub.OPEN, "vmsens");
    d.on(2, DevHub.OPEN, "sensors");
    assertEquals("只在变化时报的先给个正常的初值", "2=proximity:1 2=light:100", f.take());
    for (String n : new String[] {"acceleration", "gyroscope"}) d.on(2, DevHub.MSG, "set:" + n + ":1");  // 驱动一开机就全开
    assertTrue("这不算有人在用", f.sensors.isEmpty());
    assertTrue(d.sensorsReady);

    d.on(1, DevHub.MSG, "on:0:20");
    assertEquals("{0=20}", f.sensors.toString());
    assertEquals("加速度计 50 次/秒", d.sensorsNow());
    d.on(1, DevHub.MSG, "rate:0:66");
    d.on(1, DevHub.MSG, "on:5:0");
    assertEquals("{0=66, 5=200}", f.sensors.toString());
    assertEquals("加速度计 15 次/秒、距离", d.sensorsNow());
    d.on(1, DevHub.MSG, "rate:0:1");
    assertEquals("最快 100 次", 10, (int) f.sensors.get(0));
    d.on(1, DevHub.MSG, "off:0");
    d.on(1, DevHub.MSG, "off:5");
    assertTrue(f.sensors.isEmpty());
    assertEquals("", d.sensorsNow());
    int n = f.calls;
    for (String s : new String[] {"on:7:20", "on:3:20", "on:99:20", "on:-1:5", "on:x:y", "on", "", "rate:1", "boo:0:20", "off:0"}) d.on(1, DevHub.MSG, s);
    assertEquals("没给的、乱说的都不理", n, f.calls);
  }

  @Test public void itStopsWhenHiddenRefusedOrGone() {
    sensorsUp(34);
    d.on(1, DevHub.MSG, "on:1:20");
    d.visible(false);
    assertTrue(f.sensors.isEmpty());
    d.reading(1, 1, 1, 2, 3);
    assertEquals("停的时候路上还有一个：不送", "", f.take());
    d.visible(true);
    assertEquals("{1=20}", f.sensors.toString());
    c.sensors = DevHub.OFF;
    d.apply();
    assertTrue(f.sensors.isEmpty());
    c.sensors = DevHub.REAL;
    d.apply();
    assertEquals("{1=20}", f.sensors.toString());
    d.on(1, DevHub.CLOSE, "vmsens");  // 驱动崩了，会重来
    assertTrue(f.sensors.isEmpty());
    d.on(8, DevHub.OPEN, "vmsens");
    d.on(8, DevHub.MSG, "on:1:50");
    d.on(1, DevHub.CLOSE, "vmsens");  // 旧连接迟到的断开不算
    assertEquals("{1=50}", f.sensors.toString());
    d.gone();
    assertTrue(f.sensors.isEmpty());
    assertEquals(0, f.mask);
    assertEquals(0, d.mask);
  }

  @Test public void readingsAreTheDriversWords() {
    sensorsUp(34);
    d.on(1, DevHub.MSG, "on:0:20");
    d.on(1, DevHub.MSG, "on:6:20");
    long t = 1_000_000_000L;
    d.reading(0, t, 0.5f, -9.81f, 0);
    d.reading(0, t + 5_000_000, 1, 1, 1);    // 别的 App 让手机更快：多的不送
    d.reading(0, t + 19_000_000, 2, 0, 1e-5f);  // 差一点点不算快
    d.reading(6, t, 123.5f, 0, 0);
    d.reading(6, t + 1, 7, 0, 0);            // 只在变化时报的不丢
    d.reading(0, t + 90_000_000, Float.NaN, 0, 0);
    d.reading(2, t, 1, 1, 1);
    assertEquals("2=acceleration:0.5:-9.81:0.0 2=acceleration:2.0:0.0:1.0E-5 2=light:123.5 2=light:7.0", f.take());
  }

  @Test public void android10SaysItItself() {
    c.sensors = DevHub.REAL;
    boot(29);
    d.on(2, DevHub.OPEN, "sensors");
    assertEquals("", f.take());
    assertTrue(d.sensorsReady && f.sensors.isEmpty());
    d.on(2, DevHub.MSG, "set-delay:20");
    d.on(2, DevHub.MSG, "set:magnetic-field:1");
    assertEquals("{2=20}", f.sensors.toString());
    d.reading(2, 5_000_000, 1, 2, 3);
    assertEquals("最后要有 sync 它才交出去", "2=magnetic:1.0:2.0:3.0 2=sync:5000", f.take());
    d.on(2, DevHub.MSG, "set:magnetic-field:0");
    assertTrue(f.sensors.isEmpty());
  }

  // ---- 定位 ----

  /** 和驱动里 sscanf 的格式一样（GnssHwListener::parseGPRMC / parseGPGGA）；返回 {纬度, 经度, 高度, 速度 m/s, 方向} */
  private static double[] driver(String nmea) {
    double alt = Double.NaN;
    double[] r = null;
    assertTrue(nmea.endsWith("\r\n"));
    for (String l : nmea.split("\r\n")) {
      int star = l.indexOf('*'), x = 0;
      for (int i = 1; i < star; i++) x ^= l.charAt(i);
      assertEquals(String.format("%02X", x), l.substring(star + 1));
      Matcher g = Pattern.compile("\\$GPGGA,\\d{6},\\d+\\.\\d+,[NS],\\d+\\.\\d+,[EW],\\d+,\\d+,[^,]*,([-\\d.]+),M,.*").matcher(l);
      if (g.matches()) {
        alt = Double.parseDouble(g.group(1));
        continue;
      }
      Matcher m = Pattern.compile("\\$GPRMC,\\d{6},A,(\\d+)\\.(\\d+),([NS]),(\\d+)\\.(\\d+),([EW]),([\\d.]+),([\\d.]+),\\d{6},[\\d.]+,[EW]\\*..").matcher(l);
      assertTrue(l, m.matches());
      r = new double[] {dm(m.group(1), m.group(2)) * (m.group(3).equals("N") ? 1 : -1), dm(m.group(4), m.group(5)) * (m.group(6).equals("E") ? 1 : -1),
          alt, Double.parseDouble(m.group(7)) * 0.514444, Double.parseDouble(m.group(8))};
    }
    return r;
  }

  private static double dm(String a, String b) {
    int v = Integer.parseInt(a);
    assertTrue("分不到 60", v % 100 < 60);
    return v / 100 + (v % 100 + Integer.parseInt(b) / Math.pow(10, b.length())) / 60;
  }

  @Test public void theDriverReadsBackWhatWeSaid() {
    assertEquals("$GPGGA,080203,3109.21660,N,00530.00000,W,1,08,,43.5,M,0.,M,,,*6F\r\n$GPRMC,080203,A,3109.21660,N,00530.00000,W,19.4,90.5,251225,0.0,W*72\r\n",
        DevHub.nmea(new DevHub.Fix(31.15361, -5.5, 43.5, 10, 90.5, f.utc())));
    Random r = new Random(1);
    double[][] some = {{0, 0}, {-90, 180}, {90, -180}, {0.9999999999, 9.9999999999}, {-0.001, -0.001}};
    for (int i = 0; i < 2000; i++) {
      double a = i < some.length ? some[i][0] : r.nextDouble() * 180 - 90, b = i < some.length ? some[i][1] : r.nextDouble() * 360 - 180;
      double[] v = driver(DevHub.nmea(DevHub.Fix.at(a, b, f.utc())));
      assertEquals(a, v[0], 2e-7);
      assertEquals(b, v[1], 2e-7);
      assertTrue("没有高度就不编一个", Double.isNaN(v[2]));
    }
  }

  @Test public void realLocationRunsOnlyWhileAsked() {
    c.location = DevHub.REAL;
    boot(34);
    assertEquals(0, f.locates);
    d.on(5, DevHub.OPEN, "gps");
    assertEquals(DevHub.FINE, f.locating);
    assertEquals("真实位置", d.locationNow());
    d.located(new DevHub.Fix(31.2, 121.4, 10, 1, 2, f.utc()));
    assertEquals("驱动头几秒不收：先留着", "", f.take());
    f.run(4000);
    assertEquals(31.2, driver(f.take().substring(2))[0], 1e-6);
    assertTrue("真实的不重复、没有定时器", f.later.isEmpty());
    d.located(new DevHub.Fix(31.3, 121.4, 10, 1, 2, f.utc()));
    assertEquals(31.3, driver(f.take().substring(2))[0], 1e-6);
    d.on(5, DevHub.CLOSE, "gps");
    assertEquals(DevHub.NONE, f.locating);
    assertEquals("", d.locationNow());
    d.located(new DevHub.Fix(31.3, 121.4, 10, 1, 2, f.utc()));
    d.on(6, DevHub.OPEN, "gps");
    f.run(60_000);
    assertEquals("上次的位置不留到下一次", "", f.take());
    d.gone();
    assertEquals(DevHub.NONE, f.locating);
  }

  @Test public void aFixedPlaceNeverTouchesThePhone() {
    c.location = DevHub.FIXED;
    c.lat = 39.90872;
    c.lng = 116.39748;
    boot(0);
    d.on(5, DevHub.OPEN, "gps");
    f.run(10_000);
    assertEquals(4, f.sent.size());
    double[] v = driver(f.sent.get(0).substring(2));
    assertEquals(39.90872, v[0], 1e-6);
    assertEquals(116.39748, v[1], 1e-6);
    assertEquals(0, f.locates);
    d.on(5, DevHub.CLOSE, "gps");
    assertTrue("不要了就没有定时器", f.later.isEmpty());
    // 开着时改成关闭：马上停
    d.on(6, DevHub.OPEN, "gps");
    f.run(5000);
    f.take();
    c.location = DevHub.OFF;
    d.apply();
    f.run(60_000);
    assertEquals("", f.take());
  }

  @Test public void aRefusalIsToldAndRetriedWhenTheUserIsBack() {
    c.location = DevHub.FUZZY;
    f.refuse = DevHub.Trouble.SWITCH_OFF;
    boot(34);
    d.on(5, DevHub.OPEN, "gps");
    assertEquals(f.refuse, d.locationProblem());
    assertEquals("", d.locationNow());
    assertTrue("要不到就不用醒着", f.later.isEmpty());
    f.run(20_000);
    assertEquals("", f.take());
    d.visible(false);
    f.refuse = null;
    d.visible(true);
    assertNull(d.locationProblem());
    assertEquals(DevHub.COARSE, f.locating);
    assertEquals("模糊位置", d.locationNow());
  }

  /** 手机的定位开关关了又开，人一直没离开过 */
  @Test public void theSwitchIsFollowedWithoutLeaving() {
    for (String how : new String[] {DevHub.FUZZY, DevHub.REAL}) {
      c.location = how;
      f.refuse = null;
      boot(34);
      d.switched();
      assertEquals("没人在用：不问手机", DevHub.NONE, f.locating);
      d.on(5, DevHub.OPEN, "gps");
      d.located(DevHub.Fix.at(31.2, 121.4, f.utc()));
      f.run(5000);
      assertFalse(f.take().isEmpty());
      f.refuse = DevHub.Trouble.SWITCH_OFF;
      d.switched();
      assertEquals(DevHub.Trouble.SWITCH_OFF, d.locationProblem());
      assertEquals("", d.locationNow());
      f.run(60_000);
      assertEquals("关了以后，手上那个旧的不再说", "", f.take());
      assertTrue(f.later.isEmpty());
      f.refuse = null;
      d.switched();
      assertNull(d.locationProblem());
      d.located(DevHub.Fix.at(31.2, 121.4, f.utc()));
      assertFalse("打开了马上接着给", f.take().isEmpty());
      // 要不到的时候虚拟机不要了：手机那边也要知道（它还留意着开关）
      f.refuse = DevHub.Trouble.SWITCH_OFF;
      d.switched();
      int n = f.locates;
      d.on(5, DevHub.CLOSE, "gps");
      assertEquals(n + 1, f.locates);
      assertEquals(DevHub.NONE, f.locating);
      d.gone();
    }
  }

  @Test public void anOldRoughPlaceIsNotRepeatedForever() {
    c.location = DevHub.FUZZY;
    boot(34);
    d.on(5, DevHub.OPEN, "gps");
    f.run(4000);
    assertTrue("还没有位置：不用醒着", f.later.isEmpty());
    d.located(DevHub.Fix.at(31.2, 121.4, f.utc()));
    f.run(4 * 60_000);
    assertEquals("停着的手机：两秒说一遍", 121, f.sent.size());
    f.take();
    f.run(2 * 60_000);
    f.take();
    f.run(60 * 60_000);
    assertEquals("手机很久没给了：不能还当现在的", "", f.take());
    assertTrue(f.later.isEmpty());
    d.located(DevHub.Fix.at(32.2, 121.4, f.utc()));
    f.run(2000);
    assertEquals("又有了就接着说", 2, f.sent.size());
  }

  @Test public void olderSystemsNeverGetALocation() {
    for (int api : new int[] {29, 30, 33}) {
      assertFalse(DevHub.canLocate(api));
      c.location = DevHub.REAL;
      boot(api);
      d.on(5, DevHub.OPEN, "gps");  // 它一开机就连着，不等于有人在用
      f.run(10_000);
      assertEquals(0, f.locates);
      assertEquals("", f.take() + d.locationNow());
      d.gone();
    }
    assertTrue(DevHub.canLocate(0) && DevHub.canLocate(34) && DevHub.canLocate(37));
  }

  private static double km(double a, double b, double x, double y) {
    double h = Math.pow(Math.sin(Math.toRadians(x - a) / 2), 2)
        + Math.cos(Math.toRadians(a)) * Math.cos(Math.toRadians(x)) * Math.pow(Math.sin(Math.toRadians(y - b) / 2), 2);
    return 2 * 6371 * Math.asin(Math.sqrt(h));
  }

  @Test public void fuzzySaysOnlyWhichCell() {
    Random r = new Random(7);
    double max = 0, sum = 0, near = 0;
    int n = 20000;
    for (int i = 0; i < n; i++) {
      double a = r.nextDouble() * 140 - 70, b = r.nextDouble() * 360 - 180;
      DevHub.Fix x = DevHub.fuzz(new DevHub.Fix(a, b, 5, 6, 7, 1), r.nextInt());
      assertTrue(Math.abs(x.lat) <= 90 && Math.abs(x.lng) <= 180);
      assertTrue("速度、方向、高度都不给", Double.isNaN(x.alt) && Double.isNaN(x.speed) && Double.isNaN(x.course));
      double k = km(a, b, x.lat, x.lng);
      max = Math.max(max, k);
      if (k < 1) near++;
      sum += k;
    }
    assertTrue("最多 " + max, max < 2.2);
    assertTrue("平均 " + sum / n, sum / n > 1 && sum / n < 1.3);
    assertTrue("三分之一不到一公里，所以界面上写「有时会离得很近」：" + near / n, near / n > 0.3 && near / n < 0.4);
    // 站着不动（卫星位置总在飘）：一直是同一个；换一台就不一样
    DevHub.Fix p = DevHub.fuzz(DevHub.Fix.at(31.2304, 121.4737, 1), 12345), q = DevHub.fuzz(DevHub.Fix.at(31.23041, 121.47371, 1), 12345);
    assertEquals(p.lat, q.lat, 0);
    assertEquals(p.lng, q.lng, 0);
    assertFalse(p.lat == DevHub.fuzz(DevHub.Fix.at(31.2304, 121.4737, 1), 99999).lat);
    for (double[] e : new double[][] {{90, 0}, {-90, 180}, {0, -180}, {89.99, 179.99}}) driver(DevHub.nmea(DevHub.fuzz(DevHub.Fix.at(e[0], e[1], f.utc()), -1)));
  }

  @Test public void coordinatesPeopleType() {
    assertArrayEquals(new double[] {39.9, 116.4}, DevHub.parse(" 39.9, 116.4 "), 0);
    assertArrayEquals(new double[] {-1, 2}, DevHub.parse("-1，2"), 0);
    assertArrayEquals(new double[] {1.5, 2}, DevHub.parse("1.5 2"), 0);
    for (String s : new String[] {null, "", "1", "1,2,3", "a,b", "91,0", "0,181", "NaN,1", "116.4,39.9"}) assertNull(s, DevHub.parse(s));
  }

  // ---- 每台的选择 ----

  @Test public void theChoiceIsKept() throws Exception {
    File dir = tmp.newFolder("vm");
    VmConfig v = new VmConfig("vm", dir);
    v.save();
    v = VmConfig.load(dir);
    assertEquals("off off", v.sensors + " " + v.location);
    v.sensors = DevHub.REAL;
    v.location = DevHub.FIXED;
    v.lat = -1.25;
    v.lng = 2.5;
    v.fuzzSeed = -7;
    v.save();
    v = VmConfig.load(dir);
    assertEquals("real fixed -1.25 2.5 -7", v.sensors + " " + v.location + " " + v.lat + " " + v.lng + " " + v.fuzzSeed);
    java.nio.file.Files.write(new File(dir, "config.json").toPath(), "{\"sensors\":\"yes\",\"location\":\"always\"}".getBytes(StandardCharsets.UTF_8));
    v = VmConfig.load(dir);
    assertEquals("看不懂的当关着", "off off", v.sensors + " " + v.location);
  }
}
