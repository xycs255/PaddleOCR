package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 手机内存紧张时归还内存：什么时候要、多久一次、哪些时候不做、出错了怎么办、内存设得太大时的提醒 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MemGiveTest {
  private static final int NO = MemGive.Gate.NO, TIGHT = MemGive.Gate.TIGHT, BACK = MemGive.Gate.BACK, URGENT = MemGive.Gate.URGENT;
  /** 16 GB 的手机：紧张 1904，很紧张 952，缓过来 2856，后台 3046 */
  private static final long TOTAL = 15234, MIN = 60_000;

  private Application app;
  private SharedPreferences prefs;
  private MemGive m;
  private final List<String> ran = new ArrayList<>(), logs = new ArrayList<>();
  private String busy;
  private long avail = 8000;
  private boolean back;
  private int rc, given = 700;
  private String end = "all";
  private String err = "";
  private IOException boom;

  private static MemGive.Phone phone(long avail, boolean back) {
    return new MemGive.Phone(avail, TOTAL, 400, false, back);
  }

  @Before public void setUp() {
    app = RuntimeEnvironment.getApplication();
    prefs = app.getSharedPreferences("t", Context.MODE_PRIVATE);
    m = new MemGive(app, prefs, new MemGive.Io() {
      @Override public String busy() { return busy; }
      @Override public MemGive.Phone phone() { return MemGiveTest.phone(avail, back); }
      @Override public GuestShell.Res run(String s) throws IOException {
        ran.add(s);
        if (boom != null) throw boom;
        String out = "last cache=256 free=1024 keep=256 dropped=210 given=" + given + " empty=3 holes=900 ms=340 cache_ms=120 end=" + end + " err=0\n"
            + "all runs=1 given=5000\nnow ram=9728 backed=7300 free=1500 backed_free=256 cache=400\n";
        return new GuestShell.Res(rc, out.getBytes(StandardCharsets.UTF_8), err.getBytes(StandardCharsets.UTF_8));
      }
      @Override public void log(String s) { logs.add(s); }
    }, new Handler(Looper.getMainLooper()));
  }

  private static void pass(long ms) {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
  }

  // ---- Gate ----

  @Test public void thresholds() {
    assertEquals(NO, new MemGive.Gate().want(phone(8000, false), 0));
    assertEquals(NO, new MemGive.Gate().want(phone(1904, false), 0));
    assertEquals(TIGHT, new MemGive.Gate().want(phone(1903, false), 0));
    assertEquals(URGENT, new MemGive.Gate().want(phone(951, false), 0));
    assertEquals("前台剩 2.5 GB 不管", NO, new MemGive.Gate().want(phone(2500, false), 0));
    assertEquals(BACK, new MemGive.Gate().want(phone(2500, true), 0));
    assertEquals(NO, new MemGive.Gate().want(phone(3047, true), 0));
    assertEquals("系统说低就是低", URGENT, new MemGive.Gate().want(new MemGive.Phone(8000, TOTAL, 400, true, false), 0));
    // 警戒线定得高的手机跟着它走
    assertEquals(TIGHT, new MemGive.Gate().want(new MemGive.Phone(2900, TOTAL, 2000, false, false), 0));
    assertEquals(URGENT, new MemGive.Gate().want(new MemGive.Phone(2400, TOTAL, 2000, false, false), 0));
  }

  @Test public void waitsLongerWhileItStaysTight() {
    MemGive.Gate g = new MemGive.Gate();
    long now = 0;
    for (int min : new int[] {2, 4, 8, 16, 32, 32}) {
      assertEquals(TIGHT, g.want(phone(1500, false), now));
      g.did(TIGHT, false, 500, now);
      assertEquals(NO, g.want(phone(1500, false), now + min * MIN - 1));
      now += min * MIN;
    }
    // 回到线上面一点不算缓过来；真的缓过来了才从头数
    assertEquals(NO, g.want(phone(2800, false), now));
    assertEquals(TIGHT, g.want(phone(1500, false), now));
    g.did(TIGHT, false, 500, now);
    assertEquals(NO, g.want(phone(1500, false), now + 31 * MIN));
    assertEquals(NO, g.want(phone(2900, false), now + 31 * MIN));
    now += 32 * MIN;
    assertEquals(URGENT, g.want(phone(500, false), now));
    g.did(URGENT, false, 500, now);
    assertEquals(URGENT, g.want(phone(500, false), now + MIN));
  }

  @Test public void nothingToGiveWaitsLong() {
    MemGive.Gate g = new MemGive.Gate();
    g.did(TIGHT, false, 10, 0);
    assertEquals(NO, g.want(phone(1500, false), 32 * MIN - 1));
    assertEquals(TIGHT, g.want(phone(1500, false), 32 * MIN));
    // 很紧张时也隔 4 分钟，不是 16 分钟
    g = new MemGive.Gate();
    g.did(URGENT, false, 10, 0);
    assertEquals(NO, g.want(phone(500, false), 4 * MIN - 1));
    assertEquals(URGENT, g.want(phone(500, false), 4 * MIN));
    // 没问成、时间到了没做完：不知道有没有，照平常的等
    g = new MemGive.Gate();
    g.did(URGENT, false, -1, 0);
    assertEquals(URGENT, g.want(phone(500, false), MIN));
  }

  /** 一直有点紧张，已经隔到半小时一次；这时来电话，系统说内存低了 */
  @Test public void aMildRequestDoesNotHoldUpAnUrgentOne() {
    for (long gave : new long[] {500, 10, -1}) {
      MemGive.Gate g = new MemGive.Gate();
      long now = 0;
      for (int i = 0; i < 5; i++, now += 32 * MIN) {
        assertEquals(TIGHT, g.want(phone(1500, false), now));
        g.did(TIGHT, false, gave, now);
      }
      now -= 32 * MIN;
      MemGive.Phone call = new MemGive.Phone(300, TOTAL, 400, true, true);
      assertEquals(NO, g.want(call, now + MIN - 1));
      assertEquals(URGENT, g.want(call, now + MIN));
      g.did(URGENT, true, gave, now + MIN);
      assertEquals("刚要过大的，不用再来一次小的", NO, g.want(phone(1500, true), now + 2 * MIN));
    }
    // 只是切到后台也不用等满半小时
    MemGive.Gate g = new MemGive.Gate();
    g.did(TIGHT, false, 10, 0);
    assertEquals(BACK, g.want(phone(1500, true), MIN));
  }

  /** 还了 2 GB 马上宽松，40 秒后又用光：不能一分钟来一次 */
  @Test public void itsOwnEffectDoesNotCountAsCalm() {
    MemGive.Gate g = new MemGive.Gate();
    int asked = 0;
    long last = -MIN;
    for (long now = 0; now < 60 * MIN; now += 20_000) {
      if (g.want(phone(now - last < 40_000 ? 3000 : 900, false), now) != NO) {
        g.did(URGENT, false, 2000, now);
        asked++;
        last = now;
      }
    }
    assertTrue("一小时 " + asked + " 次", asked >= 4 && asked <= 7);
    // 一直宽松了 10 分钟才从头数
    long now = 61 * MIN;
    for (long end = now + MemGive.Gate.CALM_MS; now <= end; now += 20_000) assertEquals(NO, g.want(phone(3000, false), now));
    assertEquals(URGENT, g.want(phone(900, false), now));
    g.did(URGENT, false, 2000, now);
    assertEquals(URGENT, g.want(phone(900, false), now + MIN));
  }

  @Test public void oncePerStayInTheBackground() {
    MemGive.Gate g = new MemGive.Gate();
    assertEquals(BACK, g.want(phone(2500, true), 0));
    g.did(BACK, true, 500, 0);
    assertEquals(NO, g.want(phone(2500, true), 60 * MIN));
    assertEquals("真紧张了还是要", TIGHT, g.want(phone(1800, true), 60 * MIN));
    assertEquals(NO, g.want(phone(2500, false), 61 * MIN));
    assertEquals(BACK, g.want(phone(2500, true), 62 * MIN));
  }

  // ---- 接上系统以后 ----

  @Test public void asksAndSaysWhatCameOfIt() {
    m.booted();
    avail = 1500;
    pass(MemGive.SETTLE_MS - 1);
    assertTrue("刚开完机不打扰", ran.isEmpty());
    pass(2);
    assertEquals(1, ran.size());
    assertTrue(ran.get(0), ran.get(0).contains("echo 'cache=256 free=1024 keep=256' >$f"));
    assertEquals(1, logs.size());
    assertEquals("内存归还：手机内存紧张（可用 1500 MB / 共 15234 MB），虚拟机清了 210 MB 文件缓存，还给手机 700 MB，用了 340 毫秒；虚拟机现在占 7300 MB，手机可用 1500 MB", logs.get(0));
    pass(100_000);
    assertEquals("一直紧张也不连着要", 1, ran.size());
    pass(40_000);
    assertEquals(2, ran.size());
    m.stopped(false);
    pass(60 * MIN);
    assertEquals(2, ran.size());
  }

  @Test public void plentyOfMemoryCostsNothing() {
    m.booted();
    pass(120 * MIN);
    assertTrue(ran.isEmpty() && logs.isEmpty());
  }

  @Test public void theSystemKnocks() {
    m.booted();
    pass(MemGive.SETTLE_MS + 1000);
    back = true;
    avail = 2500;
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
    pass(2900);
    assertTrue(ran.isEmpty());
    pass(200);
    assertEquals(1, ran.size());
    assertTrue(logs.get(0), logs.get(0).startsWith("内存归还：切到后台，手机剩的内存不多（可用 2500 MB / 共 15234 MB，App 在后台）"));
    // 老安卓才有的那几个级别：数字好看也算紧张
    back = false;
    avail = 8000;
    pass(10 * MIN);
    assertEquals(1, ran.size());
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
    pass(5000);
    assertEquals(1, ran.size());
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    pass(5000);
    assertEquals(2, ran.size());
  }

  /** 系统说过内存低，还没到能要的时候：记着，不能看一眼就忘 */
  @Test public void aKnockIsRemembered() {
    m.booted();
    avail = 1500;
    pass(MemGive.SETTLE_MS + 1);
    assertEquals(1, ran.size());
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    pass(50_000);
    assertEquals(1, ran.size());
    pass(MemGive.POLL_MS);
    assertEquals(2, ran.size());
    assertTrue(logs.get(1), logs.get(1).startsWith("内存归还：手机内存很紧张（可用 1500 MB"));
    // 宽松了就不算数了
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    avail = 8000;
    pass(5000);
    avail = 2500;
    pass(5 * MIN);
    assertEquals(2, ran.size());
  }

  @Test public void outOfTimeIsNotNothing() {
    m.booted();
    avail = 500;
    given = 0;
    end = "time";
    pass(MemGive.SETTLE_MS + 1);
    assertEquals(1, ran.size());
    assertTrue(logs.get(0), logs.get(0).contains("还给手机 0 MB，用了 340 毫秒（时间到了，没做完）；"));
    pass(MIN + MemGive.POLL_MS);
    assertEquals(2, ran.size());
    end = "all";
    pass(2 * MIN + MemGive.POLL_MS);
    assertEquals(3, ran.size());
    pass(3 * MIN);
    assertEquals(3, ran.size());
  }

  @Test public void aKnockDuringBootWaits() {
    m.booted();
    avail = 500;
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    pass(MemGive.SETTLE_MS - 1000);
    assertTrue(ran.isEmpty());
    pass(2000);
    assertEquals(1, ran.size());
  }

  @Test public void notWhileBusyOrSwitchedOff() {
    avail = 500;
    m.booted();
    busy = "正在测速，等它结束";
    pass(30 * MIN);
    assertTrue(ran.isEmpty() && logs.isEmpty());
    busy = null;
    prefs.edit().putBoolean(MemGive.PREF, false).commit();
    pass(30 * MIN);
    assertTrue(ran.isEmpty());
    prefs.edit().putBoolean(MemGive.PREF, true).commit();
    pass(MemGive.POLL_MS);
    assertEquals(1, ran.size());
  }

  @Test public void anErrorEndsItForThisBoot() {
    avail = 500;
    rc = MemGive.NO_KERNEL;
    m.booted();
    pass(60 * MIN);
    assertEquals(1, ran.size());
    assertTrue(logs.get(0), logs.get(0).endsWith("没做成：内核没有这个功能。这次开机不再试"));
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    pass(MIN);
    assertEquals(1, ran.size());
    rc = 1;
    err = "echo: write error: Operation not permitted";
    m.booted();
    pass(60 * MIN);
    assertEquals(2, ran.size());
    assertTrue(logs.get(1), logs.get(1).contains("Operation not permitted。这次开机不再试"));
    rc = 0;
    // 控制台一时没反应：越隔越久再试（1、2、4、8 分钟）
    boom = new IOException("虚拟机的控制台没有响应");
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    assertEquals(3, ran.size());
    pass(9 * MIN);
    assertEquals(6, ran.size());
    boom = null;
    pass(8 * MIN);
    assertEquals(7, ran.size());
    assertTrue(logs.get(logs.size() - 1), logs.get(logs.size() - 1).contains("还给手机 700 MB"));
  }

  @Test public void switchesItselfOffAfterACrash() {
    avail = 500;
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    pass(MemGive.SUSPECT_MS - 5000);
    m.stopped(true);
    assertFalse(prefs.getBoolean(MemGive.PREF, true));
    assertTrue(prefs.getBoolean(MemGive.PREF_OFF, false));
    assertTrue(logs.get(1), logs.get(1).contains(MemGive.TITLE));
    // 隔得久、没还过、不是自己崩的：不关
    prefs.edit().clear().commit();
    given = 5;  // 下一次在 4 分钟以后
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    pass(MemGive.SUSPECT_MS + 1000);
    m.stopped(true);
    m.booted();
    pass(1000);
    m.stopped(true);
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    m.stopped(false);
    assertTrue(prefs.getBoolean(MemGive.PREF, true));
  }

  /** 脚本在真的 sh 里跑一遍：没有那个文件、写得进去、写不进去 */
  @Test public void theScript() throws Exception {
    java.io.File f = java.io.File.createTempFile("give", null);
    String s = MemGive.script(MemGive.Gate.URGENT).replace("/proc/um_give_back", f.getPath());
    assertEquals("0 cache=512 free=4096 keep=128", sh(s));
    assertTrue(f.delete());
    assertEquals(MemGive.NO_KERNEL + " ", sh(s));
    assertTrue(f.mkdir());
    assertTrue(sh(s), !sh(s).startsWith("0 ") && !sh(s).startsWith(MemGive.NO_KERNEL + " "));
    assertTrue(f.delete());
  }

  private static String sh(String s) throws Exception {
    Process p = new ProcessBuilder("sh", "-c", s).start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    return p.waitFor() + " " + out;
  }

  /** 引擎说能不能打扰：没开机、有后台活、测速、对比、关机中都不行；开着的虚拟机出错停了会告诉它 */
  @Test public void theEngineSaysWhen() throws Exception {
    VmStore store = StoreFixture.fresh();
    java.io.File d = new java.io.File(StoreFixture.files(), "android14"), lib = new java.io.File(app.getCacheDir(), "memlib");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new java.io.File(d, p).createNewFile();
    lib.mkdirs();
    app.getApplicationInfo().nativeLibraryDir = lib.getPath();
    java.io.File k = new java.io.File(lib, "libumlandroid.so"), go = new java.io.File(lib, "go"), die = new java.io.File(lib, "die");
    java.nio.file.Files.write(k.toPath(), ("#!/bin/sh\necho early\nwhile [ ! -e " + go + " ]; do sleep 0.02; done\necho sys.boot_completed=1\n"
        + "while [ ! -e " + die + " ]; do sleep 0.02; done\nexit 3\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(k.setExecutable(true));
    VmGfx.setForTest(0, null);
    try {
      VmConfig c = store.create("主力机");
      StoreFixture.reopen();
      VmEngine e = VmEngine.get(app);
      c = e.store.find(c.id);
      assertEquals("等安卓启动完成", e.memBusy());
      e.start(c);
      until(e::running);
      assertEquals("等安卓启动完成", e.memBusy());
      assertTrue(go.createNewFile());
      until(e::booted);
      assertNull(e.memBusy());
      e.job = "拍快照";
      assertEquals("拍快照，等它做完", e.memBusy());
      e.job = null;
      e.smoothBusy = true;
      assertEquals("正在测流畅度，等它结束", e.memBusy());
      e.smoothBusy = false;
      e.gpuBusy = true;
      assertEquals("正在测试", e.memBusy());
      e.gpuBusy = false;
      assertNull(e.memBusy());
      assertTrue(die.createNewFile());
      until(() -> !e.running() && !e.busy);
      assertEquals("等安卓启动完成", e.memBusy());
      assertTrue("没归还过，不怪它", e.store.prefs().getBoolean(MemGive.PREF, true));
    } finally {
      VmGfx.setForTest(null, null);
    }
  }

  /** 刚归还完系统自己重启了（退出码 99，App 会接着开）：也要关掉开关 */
  @Test public void aSelfRebootRightAfterCountsToo() throws Exception {
    VmStore store = StoreFixture.fresh();
    java.io.File d = new java.io.File(StoreFixture.files(), "android14"), lib = new java.io.File(app.getCacheDir(), "memlib99");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new java.io.File(d, p).createNewFile();
    lib.mkdirs();
    app.getApplicationInfo().nativeLibraryDir = lib.getPath();
    java.io.File k = new java.io.File(lib, "libumlandroid.so"), die = new java.io.File(lib, "die");
    java.nio.file.Files.write(k.toPath(), ("#!/bin/sh\necho early\necho sys.boot_completed=1\nwhile [ ! -e " + die + " ]; do sleep 0.02; done\nexit 99\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(k.setExecutable(true));
    VmGfx.setForTest(0, null);
    try {
      VmConfig c = store.create("主力机");
      StoreFixture.reopen();
      VmEngine e = VmEngine.get(app);
      e.start(e.store.find(c.id));
      until(() -> e.booted() && e.memGive.on);
      e.memGive.lastAt = android.os.SystemClock.elapsedRealtime();
      assertTrue(die.createNewFile());
      until(() -> !e.store.prefs().getBoolean(MemGive.PREF, true));
      e.forceStop();
      until(() -> !e.running() && !e.busy);
    } finally {
      VmGfx.setForTest(null, null);
    }
  }

  private static void until(java.util.function.BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 1500 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(ok.getAsBoolean());
  }

  // ---- 内存设得太大 ----

  @Test public void warnsWhenThePhoneCannotCarryIt() {
    String w = MemGive.warn(9728, TOTAL, 5200, false);
    assertEquals("手机多半放不下：手机共 14.5 GB，现在可用 5 GB。来电话、开相机时，系统可能把虚拟手机连同整个 App 关掉。建议不超过 6.5 GB", w);
    assertFalse(MemGive.warn(9728, TOTAL, 0, false).contains("现在可用"));
    assertTrue(MemGive.warn(7168, TOTAL, 9000, false).startsWith("超过手机内存的 45%"));
    assertEquals("比手机现在可用的内存（3 GB）大：先关掉一些别的 App，或者调小一点", MemGive.warn(6144, TOTAL, 3500, false));
    assertNull("自动选的不为一时的可用内存唠叨", MemGive.warn(VmStore.autoMemMb(TOTAL), TOTAL, 3500, true));
    assertNull(MemGive.warn(6144, TOTAL, 7000, false));
    assertNull("开着时不拿可用的比", MemGive.warn(6144, TOTAL, 0, false));
    // 4 GB 的手机：最小的 2 GB 也超过一半，不叫人选选不到的数
    String s = "手机多半放不下：手机共 3.5 GB。来电话、开相机时，系统可能把虚拟手机连同整个 App 关掉。这台手机内存偏小，";
    assertEquals(s + "开着虚拟手机时少开别的 App", MemGive.warn(VmStore.autoMemMb(3700), 3700, 0, true));
    assertEquals(s + "建议选最小的 2 GB，开着虚拟手机时少开别的 App", MemGive.warn(3072, 3700, 0, false));
    assertEquals("比手机现在可用的内存（1.5 GB）大：先关掉一些别的 App", MemGive.warn(2048, 5600, 1700, false));
  }
}
