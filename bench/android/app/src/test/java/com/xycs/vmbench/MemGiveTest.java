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
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final int NO = MemGive.Gate.NO, TIGHT = MemGive.Gate.TIGHT, BACK = MemGive.Gate.BACK, URGENT = MemGive.Gate.URGENT,
      SUDDEN = MemGive.Gate.SUDDEN, LIMIT = MemGive.Gate.LIMIT;
  /** 16 GB 的手机：紧张 1904，很紧张 952，缓过来 2856，看勤一点、切到后台就还 5078，虚拟机最多占 6855 */
  private static final long TOTAL = 15234, MIN = 60_000;

  private Application app;
  private SharedPreferences prefs;
  private MemGive m;
  private final List<String> ran = new ArrayList<>(), logs = new ArrayList<>(), looks = new ArrayList<>();
  private String busy;
  private long avail = 8000, held = -1;
  /** 问了几次系统服务、读了几次文件、看了几次虚拟机占多少 */
  private int asked, peeked, weighed;
  private boolean hushed, freeing, twice;
  /** 可用的内存跟着时间变；null = 就是 avail */
  private java.util.function.LongSupplier curve;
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
      @Override public MemGive.Phone phone() {
        asked++;
        return MemGiveTest.phone(free(), back);
      }
      @Override public long avail() {
        peeked++;
        return free();
      }
      @Override public long held() {
        weighed++;
        return held;
      }
      @Override public boolean freeing() { return freeing; }
      @Override public void hush() { hushed = true; }
      @Override public GuestShell.Res run(String s) throws IOException {
        ran.add(s);
        assertTrue("动手以前先请 MemFlow 让开", hushed);
        hushed = false;
        if (boom != null) throw boom;
        String out = "last cache=256 free=1024 keep=256 dropped=210 given=" + given + " empty=3 holes=900 ms=340 cache_ms=120 end=" + end + " err=0\n"
            + "all runs=1 given=5000\nnow ram=9728 backed=7300 free=1500 backed_free=256 cache=400\n";
        return new GuestShell.Res(rc, (twice ? out + out : out).getBytes(StandardCharsets.UTF_8), err.getBytes(StandardCharsets.UTF_8));
      }
      @Override public void log(String s) { (s.startsWith(LogDigest.LOOK) ? looks : logs).add(s); }
    }, new Handler(Looper.getMainLooper()));
  }

  private long free() {
    return curve == null ? avail : curve.getAsLong();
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
    assertEquals(NO, new MemGive.Gate().want(phone(5078, true), 0));
    assertEquals(BACK, new MemGive.Gate().want(phone(5077, true), 0));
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
      assertEquals(NO, g.want(call, now + MemGive.Gate.QUICK_MS - 1));
      assertEquals(URGENT, g.want(call, now + MemGive.Gate.QUICK_MS));
      g.did(URGENT, true, gave, now + MIN);
      assertEquals("刚要过大的，不用再来一次小的", NO, g.want(phone(1500, true), now + 2 * MIN - 1));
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
    assertEquals("真紧张了还是要", TIGHT, g.want(phone(1800, true), 60 * MIN + 20_000));
    assertEquals(NO, g.want(phone(2500, false), 61 * MIN));
    assertEquals(BACK, g.want(phone(2500, true), 62 * MIN));
  }

  @Test public void aFastDropCountsOnlyInTheBackgroundAndNearTheLimit() {
    MemGive.Gate g = new MemGive.Gate();
    g.did(BACK, true, 500, 0);  // 刚到后台时要过了
    long t = MIN;
    assertEquals(NO, g.want(phone(4500, true), t));
    assertEquals("少了 600 不算", NO, g.want(phone(3900, true), t += 2000));
    assertEquals(SUDDEN, g.want(phone(3300, true), t += 2000));
    g.did(SUDDEN, true, 900, t);
    assertEquals("还回来的不算又掉", NO, g.want(phone(4200, true), t + 1000));
    assertEquals(NO, g.want(phone(2600, true), t + MIN - 1));
    // 离紧张还远：掉一大块也不管
    g = new MemGive.Gate();
    assertEquals(NO, g.want(phone(9000, true), 0));
    assertEquals(NO, g.want(phone(7000, true), 2000));
    // 前台是用户自己在用
    g = new MemGive.Gate();
    assertEquals(NO, g.want(phone(4000, false), 0));
    assertEquals(NO, g.want(phone(2500, false), 2000));
    // 慢慢少的不算
    g = new MemGive.Gate();
    g.did(BACK, true, 500, 0);
    t = MIN;
    for (long a = 5000; a > 2000; a -= 100) assertEquals(NO, g.want(phone(a, true), t += 5000));
    // 在前台时少掉的（虚拟机里开了大的 App），刚切到后台不能算进来：只是轻的那次。接着很紧张了 10 秒后就要
    g = new MemGive.Gate();
    t = 0;
    for (long a = 4900; a >= 3300; a -= 400) assertEquals(NO, g.want(phone(a, false), t += 1000));
    assertEquals(BACK, g.want(phone(3300, true), t += 1500));
    g.did(BACK, true, 900, t);
    assertEquals(URGENT, g.want(phone(700, true), t + MemGive.Gate.QUICK_MS));
    // 已经在后台要过、回前台又出来：后台的旧数也不算
    g = new MemGive.Gate();
    assertEquals(NO, g.want(phone(5100, true), 0));
    assertEquals(NO, g.want(phone(5100, false), 1000));
    assertEquals(BACK, g.want(phone(3300, true), 2000));
  }

  /** 掉得很快时先要了一次，接着真的很紧张：10 秒后就能再要，不等一分钟。同一级的照样隔开 */
  @Test public void aSuddenRequestDoesNotHoldUpAnUrgentOne() {
    MemGive.Gate g = new MemGive.Gate();
    g.did(BACK, true, 500, 0);
    long t = MIN;
    assertEquals(NO, g.want(phone(4500, true), t));
    assertEquals(SUDDEN, g.want(phone(2750, true), t += 3500));
    g.did(SUDDEN, true, 900, t);
    assertEquals(NO, g.want(phone(500, true), t + MemGive.Gate.QUICK_MS - 1));
    assertEquals(URGENT, g.want(phone(500, true), t += MemGive.Gate.QUICK_MS));
    g.did(URGENT, true, 900, t);
    assertEquals(NO, g.want(phone(500, true), t + MIN - 1));
    assertEquals(URGENT, g.want(phone(500, true), t + MIN));
    // 又掉一截，还没到很紧：和上一次 SUDDEN 隔一分钟
    g = new MemGive.Gate();
    g.did(BACK, true, 500, 0);
    g.did(SUDDEN, true, 900, MIN);
    assertEquals(NO, g.want(phone(4500, true), 2 * MIN - 4000));
    assertEquals(NO, g.want(phone(2500, true), 2 * MIN - 1));
    assertEquals(SUDDEN, g.want(phone(2500, true), 2 * MIN));
  }

  /** 虚拟机的缓存长到占满：在后台、或者手机不宽松时才慢慢收回来 */
  @Test public void softLimit() {
    MemGive.Gate g = new MemGive.Gate();
    assertEquals(6855, MemGive.Gate.cap(phone(4000, true)));
    assertEquals("内存够用就随它占", NO, g.want(phone(6000, true), 9700, 0));
    assertEquals("用户正看着，又不紧张", NO, g.want(phone(4000, false), 9700, 0));
    assertEquals("不知道占多少", NO, g.want(phone(2500, false), -1, 0));
    assertEquals(NO, g.want(phone(2500, false), 7000, 0));
    assertEquals(LIMIT, g.want(phone(2500, false), 9700, 0));
    assertEquals("cache=256 free=1024 keep=256", MemGive.Gate.ask(LIMIT, phone(2500, true), 9700));
    assertEquals("cache=256 free=345 keep=256", MemGive.Gate.ask(LIMIT, phone(2500, true), 7200));
    for (int l : new int[] {LIMIT, TIGHT, BACK, SUDDEN, URGENT}) assertEquals("在前台不丢缓存", MemGive.FRONT, MemGive.Gate.ask(l, phone(500, false), 9700));
    // 虚拟机又长回去：越隔越久，一小时最多 5 次
    int n = 0;
    for (long t = 0; t < 60 * MIN; t += 2000) {
      if (g.want(phone(2500, false), 9700, t) == NO) continue;
      g.did(LIMIT, false, 1000, t);
      n++;
    }
    assertEquals(5, n);
    // 在后台放一晚上，手机宽松（4000）：手机宽松不等于虚拟机不占了，等待不能从头数
    assertTrue(MemGive.Gate.relaxed(phone(4000, true)));
    assertEquals("每次都有用", 19, night(1000, false));
    assertEquals("没什么可还的，半小时一次", 15, night(10, false));
    int saw = night(1000, true);
    assertTrue("还了又长回来 " + saw, saw <= 48);
    // 占得不多了 10 分钟：下一次又从最短的等待数起；不到 10 分钟不算
    for (long fit : new long[] {5, 11}) {
      g = new MemGive.Gate();
      g.did(BACK, true, 500, 0);
      g.did(LIMIT, true, 10, 0);
      long t = MIN;
      for (; t <= (fit + 1) * MIN; t += 2000) assertEquals(NO, g.want(phone(4000, true), 6800, t));
      assertEquals(fit > 10 ? LIMIT : NO, g.want(phone(4000, true), 9700, t));
    }
    // 内存小的手机：最小的内存档不受限制
    assertEquals(2048, MemGive.Gate.cap(new MemGive.Phone(900, 3700, 200, false, true)));
  }

  /** 在后台 8 小时，可用一直 4000 MB，占得太多一共问几次。saw = 还回来就真的少了，再每分钟长 100 MB */
  private static int night(long gave, boolean saw) {
    MemGive.Gate g = new MemGive.Gate();
    g.did(BACK, true, 500, -MIN);
    int n = 0;
    double held = 9700;
    for (long t = 0; t < 8 * 60 * MIN; t += 2000) {
      if (saw) held = Math.min(9700, held + 100 / 30.0);
      if (g.want(phone(4000, true), (long) held, t) == NO) continue;
      g.did(LIMIT, true, gave, t);
      if (saw) held -= gave;
      n++;
    }
    return n;
  }

  // ---- 接上系统以后 ----

  @Test public void asksAndSaysWhatCameOfIt() {
    m.booted();
    avail = 1500;
    pass(MemGive.SETTLE_MS - 1);
    assertTrue("刚开完机不打扰", ran.isEmpty());
    pass(2);
    assertEquals(1, ran.size());
    assertTrue(ran.get(0), ran.get(0).contains("echo 'cache=0 free=64 keep=256' >$f") && !ran.get(0).contains("cache=256"));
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

  /** 开机后切到后台：20 秒就能要，不等 150 秒。真机上有一次就是在后台第 171 秒被杀的 */
  @Test public void inTheBackgroundItDoesNotWaitLong() {
    m.booted();
    avail = 2800;
    pass(5000);
    leave(true);
    pass(MemGive.BACK_SETTLE_MS - 5001);
    assertTrue("刚开完机，在后台也先等一会儿", ran.isEmpty());
    pass(2);
    assertEquals(logs.toString(), 1, ran.size());
    assertTrue(ran.get(0), ran.get(0).contains("cache=256 free=4096 keep=128"));
    assertTrue(logs.get(0), logs.get(0).startsWith("内存归还：切到后台，手机剩的内存不多（可用 2800 MB") && logs.get(0).contains("App 在后台"));
    assertTrue(looks.toString(), looks.size() == 2 && looks.get(1).contains("手机可用 2800 MB"));
    m.stopped(false);
    pass(60 * MIN);
    assertEquals("停机后不再动", 1, ran.size());
  }

  /** 60 秒时才切出去：切出去马上要。系统没告诉界面看不见了，也最多晚 20 秒 */
  @Test public void leavingBeforeItSettles() {
    for (boolean told : new boolean[] {true, false}) {
      ran.clear();
      back = false;
      m.booted();
      avail = 2800;
      pass(MIN);
      assertTrue("前台 60 秒不动", ran.isEmpty());
      if (told) leave(true);
      else back = true;
      pass(told ? MemGive.LEAVE_MS + 1 : MemGive.POLL_MS + 1);
      assertEquals(1, ran.size());
      m.stopped(false);
    }
  }

  /** 开机的事还没做完（自动诊断……）：在后台也等它做完 */
  @Test public void busyStillHoldsItBackInTheBackground() {
    back = true;
    busy = "正在诊断";
    m.booted();
    avail = 900;
    pass(MIN);
    assertTrue(ran.isEmpty());
    assertEquals(1, logs.size());
    busy = null;
    pass(MemGive.FAST_MS + 1);
    assertEquals(1, ran.size());
  }

  /** 在前台时系统说内存低，还没到时候：记着，到了 150 秒数字好看了也还一次 */
  @Test public void aKnockInTheForegroundIsKept() {
    m.booted();
    avail = 2500;
    pass(30_000);
    app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    pass(MemGive.SETTLE_MS - 30_000 - 1);
    assertTrue(ran.isEmpty());
    assertTrue("还不能要就别老去看 " + asked, asked + peeked < 20);
    pass(2);
    assertEquals(1, ran.size());
    assertTrue(logs.get(0), logs.get(0).startsWith("内存归还：手机内存很紧张（可用 2500 MB"));
  }

  /** 主力机 v144 那次：剩 1620 MB，虚拟机占 3525 MB，却一声不响。现在第一眼就要，日志里两个数都有 */
  @Test public void theFirstLookSaysWhatItSaw() {
    avail = 1620;
    held = 3525;
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    assertEquals(1, ran.size());
    assertEquals(2, looks.size());
    assertEquals("内存归还：第一眼，开机后在前台 150 秒、在后台 20 秒内先不看", looks.remove(0));
    assertTrue(looks.get(0), looks.get(0).startsWith("内存归还：第一眼，手机可用 1620 MB / 共 15234 MB（系统服务说 ") && looks.get(0).endsWith("低于 1904 MB 就还；虚拟机占 3525 MB；现在该还：手机内存紧张"));
    pass(60 * MIN);
    assertEquals("一次开机一行", 1, looks.size());
  }

  /** 该还的时候有别的事挡着：说原因，同一个原因只说一次，忙完马上还 */
  @Test public void saysWhyItDidNot() {
    avail = 1620;
    busy = "正在测试";
    m.booted();
    pass(MemGive.SETTLE_MS + 10 * MIN);
    assertTrue(ran.isEmpty());
    assertEquals(1, logs.size());
    assertEquals("内存归还：该还没还，手机内存紧张（可用 1620 MB），先不还：正在测试", logs.get(0));
    busy = "快照，等它做完";
    pass(MIN);
    assertEquals(2, logs.size());
    busy = null;
    pass(MemGive.POLL_MS);
    assertEquals(1, ran.size());
  }

  @Test public void saysWhenTheSwitchIsOff() {
    prefs.edit().putBoolean(MemGive.PREF, false).commit();
    avail = 1000;
    m.booted();
    pass(60 * MIN);
    assertTrue(ran.isEmpty() && logs.isEmpty());
    assertEquals(2, looks.size());
    assertEquals("内存归还：第一眼，开关关着，不归还", looks.get(1));
    avail = 2000;
    prefs.edit().putBoolean(MemGive.PREF, true).commit();
    pass(MIN);
    assertTrue(looks.toString(), looks.size() == 3 && looks.get(2).contains("手机可用 2000 MB") && looks.get(2).endsWith("现在不用还"));
    prefs.edit().putBoolean(MemGive.PREF, false).putBoolean(MemGive.PREF_OFF, true).commit();
    pass(MIN);
    assertEquals("内存归还：第一眼，上次出错后自动关掉了，不归还", looks.get(3));
  }

  @Test public void plentyOfMemoryCostsNothing() {
    m.booted();
    held = 9700;
    pass(120 * MIN);
    assertTrue(ran.isEmpty() && logs.isEmpty());
    assertTrue("一分钟三次 " + asked, asked <= 361 && peeked <= 1);  // 多的一次是满 150 秒那一眼
    // 在后台看得勤，但只读文件；进出几次也不打扰虚拟机
    for (int i = 0; i < 10; i++) {
      leave(true);
      pass(10 * MIN);
      leave(false);
      pass(MIN);
    }
    assertTrue(ran.isEmpty() && logs.isEmpty());
    assertEquals("虚拟机占多少只在第一眼看一次，写进日志", 1, weighed);
    assertTrue("读文件 " + peeked, peeked > 2000);
    assertTrue("问系统 " + asked, asked < 360 + 10 * 50);
  }

  /** App 的界面看不见了 / 又出来了 */
  private void leave(boolean out) {
    back = out;
    android.app.Activity a = new android.app.Activity();
    org.robolectric.util.ReflectionHelpers.callInstanceMethod(app, out ? "dispatchActivityStopped" : "dispatchActivityStarted",
        org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.app.Activity.class, a));
  }

  /** 切到后台就先还，不等 20 秒；系统的 onTrimMemory 不会来 */
  @Test public void leavingGivesBackAtOnce() {
    m.booted();
    avail = 4500;
    pass(MemGive.SETTLE_MS + 5000);
    assertTrue(ran.isEmpty());
    leave(true);
    pass(MemGive.LEAVE_MS + 1);
    assertEquals(1, ran.size());
    assertTrue("还不急，缓存少丢", ran.get(0).contains("cache=256 free=4096 keep=256"));
    assertTrue(logs.get(0), logs.get(0).startsWith("内存归还：切到后台，手机剩的内存不多（可用 4500 MB"));
    pass(60 * MIN);
    assertEquals("在后台待着不再要", 1, ran.size());
    // 系统过一会儿才认为在后台
    leave(false);
    pass(20 * MIN);
    leave(true);
    back = false;
    pass(5000);
    assertEquals(1, ran.size());
    back = true;
    pass(MemGive.FAST_MS);
    assertEquals(2, ran.size());
  }

  /** 来电话：在后台，7 秒里从 6 GB 掉到 1.5 GB */
  @Test public void aCallInTheBackground() {
    m.booted();
    avail = 6000;
    pass(MemGive.SETTLE_MS + 1000);
    leave(true);
    pass(5 * MIN);
    assertTrue(ran.isEmpty());
    long t0 = android.os.SystemClock.elapsedRealtime();
    long[] first = {-1};
    curve = () -> {
      if (first[0] < 0 && !ran.isEmpty()) first[0] = android.os.SystemClock.elapsedRealtime() - t0;
      return Math.max(1500, 6000 - (android.os.SystemClock.elapsedRealtime() - t0) * 9 / 14);
    };
    pass(6000);
    assertFalse(logs.toString(), ran.isEmpty());
    assertTrue("第 " + first[0] + " 毫秒", first[0] <= 5000);
    // 开头只是轻的一次的话，接着很紧张了 10 秒后就能再要
    pass(15_000);
    assertTrue(logs.toString(), ran.size() <= 2 && logs.toString().contains("内存掉得很快"));
  }

  /** 来电话，一直掉到只剩 500 MB：先按「掉得很快」要一次，十几秒内再按「很紧张」要一次 */
  @Test public void aCallThatEndsVeryTight() {
    m.booted();
    avail = 4500;
    pass(MemGive.SETTLE_MS + 1000);
    leave(true);
    pass(5 * MIN);
    assertEquals("切到后台那次", 1, ran.size());
    long t0 = android.os.SystemClock.elapsedRealtime();
    List<Long> when = new ArrayList<>();
    curve = () -> {
      long t = android.os.SystemClock.elapsedRealtime() - t0;
      if (ran.size() > when.size() + 1) when.add(t);
      return Math.max(500, 4500 - t / 2);
    };
    pass(30_000);
    assertEquals(logs.toString(), 3, ran.size());
    assertTrue(logs.toString(), logs.get(1).contains("内存掉得很快") && logs.get(2).contains("内存很紧张"));
    assertTrue(when.toString(), when.get(0) <= 5000 && when.get(1) <= 18_000);
    pass(60 * MIN);
    assertTrue("一直这么紧，一小时 " + ran.size() + " 次", ran.size() <= 9);
  }

  /** 最坏的情况：一直在后台，内存来回大起大落。不能没完没了地问 */
  @Test public void noStorm() {
    m.booted();
    held = 9700;
    pass(MemGive.SETTLE_MS);
    leave(true);
    long t0 = android.os.SystemClock.elapsedRealtime();
    curve = () -> (android.os.SystemClock.elapsedRealtime() - t0) / 15_000 % 2 == 0 ? 4500 : 700;
    pass(60 * MIN);
    assertTrue("一小时 " + ran.size() + " 次", ran.size() >= 5 && ran.size() <= 16);
    int n = ran.size();
    // 前后台来回切，剩得不多也不紧张
    curve = null;
    avail = 2500;
    for (int i = 0; i < 120; i++) {
      leave(i % 2 == 0);
      pass(30_000);
    }
    assertTrue("一小时 " + (ran.size() - n) + " 次", ran.size() - n <= 10);
  }

  /** 开机、快照、测试的时候掉得再快也不做；做完了还紧张才做 */
  @Test public void notWhileBootingOrBusyHoweverFastItDrops() {
    leave(true);
    m.booted();
    long t0 = android.os.SystemClock.elapsedRealtime();
    curve = () -> Math.max(600, 6000 - (android.os.SystemClock.elapsedRealtime() - t0) / 2);
    for (int i = 0; i < 10; i++) {
      leave(i % 2 == 0);
      pass(1_900);
    }
    assertTrue(ran.isEmpty());
    busy = "拍快照，等它做完";
    back = true;
    pass(30 * MIN);
    assertTrue(ran.isEmpty());
    assertTrue("只说一次原因 " + logs, logs.size() == 1 && logs.get(0).startsWith(LogDigest.MISS) && logs.get(0).endsWith(busy));
    busy = null;
    pass(MemGive.FAST_MS + 1);
    assertEquals(1, ran.size());
    m.stopped(false);
    leave(false);
    leave(true);
    pass(60 * MIN);
    assertEquals("停了就不看了", 1, ran.size());
  }

  /** 文件读不了的手机：照样问系统服务 */
  @Test public void withoutMeminfo() {
    curve = null;
    m = new MemGive(app, prefs, new MemGive.Io() {
      @Override public String busy() { return null; }
      @Override public MemGive.Phone phone() { return MemGiveTest.phone(avail, back); }
      @Override public GuestShell.Res run(String s) {
        ran.add(s);
        return new GuestShell.Res(0, "last given=700 end=all \n".getBytes(StandardCharsets.UTF_8), new byte[0]);
      }
      @Override public void log(String s) { (s.startsWith(LogDigest.LOOK) ? looks : logs).add(s); }
    }, new Handler(Looper.getMainLooper()));
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    leave(true);
    pass(MIN);
    assertTrue(ran.isEmpty());
    avail = 500;
    pass(MemGive.FAST_MS);
    assertEquals(1, ran.size());
    m.stopped(false);
  }

  @Test public void theSystemKnocks() {
    avail = 2500;
    m.booted();
    pass(MemGive.SETTLE_MS + 1000);
    back = true;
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
    pass(MemGive.Gate.QUICK_MS - 1000);
    assertEquals(1, ran.size());
    pass(3000);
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
    assertTrue(ran.isEmpty());
    assertTrue("只说一次原因 " + logs, logs.size() == 1 && logs.get(0).startsWith(LogDigest.MISS) && logs.get(0).endsWith(busy));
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
    assertEquals("别的错试三次", 4, ran.size());
    assertTrue(logs.get(1), logs.get(1).endsWith("Operation not permitted"));
    assertTrue(logs.get(3), logs.get(3).contains("Operation not permitted。这次开机不再试"));
    // 上一次还没做完（EBUSY）：过一会儿再试，成了就从头数
    err = "echo: write error: Device or resource busy";
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    assertEquals(5, ran.size());
    rc = 0;
    pass(2 * MIN);
    assertEquals(6, ran.size());
    assertTrue(logs.get(5), logs.get(5).contains("还给手机 700 MB"));
    // 控制台一时没反应：越隔越久再试（1、2、4、8 分钟）
    boom = new IOException("虚拟机的控制台没有响应");
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    assertEquals(7, ran.size());
    pass(9 * MIN);
    assertEquals(10, ran.size());
    boom = null;
    pass(8 * MIN);
    assertEquals(11, ran.size());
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

  /** 新办法正在随时还空闲的：在前台这里不动（以前会一次清几百 MB 缓存），系统说过内存低也记着；切到后台照旧 */
  @Test public void inFrontTheNewWayDoesIt() {
    freeing = true;
    avail = 700;
    m.booted();
    pass(MemGive.SETTLE_MS + 1);
    assertTrue(looks.toString(), looks.get(1).contains("在前台由「" + MemFlow.TITLE + "」还空闲的"));
    avail = 2000;
    app.onLowMemory();
    pass(10 * MIN);
    assertEquals(ran.toString(), 0, ran.size());
    assertEquals(logs.toString(), 0, logs.size());
    leave(true);
    pass(MemGive.LEAVE_MS + 1);
    assertEquals(1, ran.size());
    assertTrue(ran.get(0), ran.get(0).contains("cache=512 free=4096 keep=128"));
    assertTrue("系统说过的还记着：" + logs, logs.get(0).startsWith(MemGive.LOG + "手机内存很紧张"));
    // 它不答了：在前台退回这里，还是只还空闲的；几步加起来报一句
    leave(false);
    freeing = false;
    twice = true;
    avail = 700;
    pass(10 * MIN);
    assertTrue(ran.size() > 1);
    for (String s : ran.subList(1, ran.size())) assertTrue(s, s.contains(MemGive.FRONT));
    assertTrue(logs.toString(), logs.get(1).contains("还给手机 " + 2 * given + " MB，用了 680 毫秒；虚拟机现在占 7300 MB"));
    m.stopped(false);
  }

  /** 在前台的脚本在真的 sh 里跑：做满一步才有下一步，最多八步，出错就停，回答一步一份 */
  @Test public void smallStepsInFront() throws Exception {
    java.io.File d = java.nio.file.Files.createTempDirectory("give").toFile(), f = new java.io.File(d, "f"), bin = new java.io.File(d, "bin");
    assertTrue(bin.mkdir() && f.createNewFile());
    java.io.File sleep = new java.io.File(bin, "sleep"), cat = new java.io.File(bin, "cat");
    // 假的内核：cat 数是第几次，把回答写回文件里（grep 看的也是它）
    java.nio.file.Files.write(cat.toPath(), ("#!/bin/sh\nn=$(($(wc -c <" + d + "/n)+1)); printf x >>" + d + "/n; read a <$1; [ \"$a\" = \"" + MemGive.FRONT + "\" ] || exit 9\n"
        + "e=enough; g=64; [ $n -lt $(($LAST)) ] || { e=nothing; g=10; }\necho \"last cache=0 free=64 keep=256 dropped=0 given=$g empty=0 holes=1 ms=5 cache_ms=0 end=$e err=0\nnow ram=9 backed=$((900-n)) free=1\" >$1\n"
        + "while read l; do echo \"$l\"; done <$1\n").getBytes(StandardCharsets.UTF_8));
    java.nio.file.Files.write(sleep.toPath(), ("#!/bin/sh\necho $1 >>" + d + "/slept\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(sleep.setExecutable(true) && cat.setExecutable(true));
    String s = MemGive.script(MemGive.Gate.ask(URGENT, phone(500, false), -1)).replace("/proc/um_give_back", f.getPath());
    for (int[] c : new int[][] {{99, 8, 512}, {3, 3, 138}, {1, 1, 10}}) {
      java.nio.file.Files.write(new java.io.File(d, "n").toPath(), new byte[0]);
      new java.io.File(d, "slept").delete();
      String o = sh("PATH=" + bin + ":$PATH; LAST=" + c[0] + "; export PATH LAST\n" + s);
      assertTrue(o, o.startsWith("0 last "));
      assertEquals(o, c[1], o.split("last ", -1).length - 1);
      assertEquals(c[2], MemGive.sum(o.substring(2), "given"));
      assertEquals(5 * c[1], MemGive.sum(o.substring(2), "ms"));
      assertEquals(c[1] - 1, new java.io.File(d, "slept").exists() ? java.nio.file.Files.readAllLines(new java.io.File(d, "slept").toPath()).size() : 0);
    }
    assertEquals(-1, MemGive.sum("now backed=5\n", "given"));
    // 写不进去（上一次还没做完）：文件里还是上一次的回答，不能当成这一步做满了
    String busy = sh("echo() { printf 'last given=64 ms=5 end=enough err=0\\n'; return 5; }\n" + s);
    assertTrue(busy, busy.startsWith("5 last ") && busy.split("last ", -1).length == 2);
    assertTrue(f.delete());
    assertEquals(MemGive.NO_KERNEL + " ", sh(s));
    assertTrue(f.mkdir());
    assertTrue(sh(s), !sh(s).startsWith("0 ") && !sh(s).startsWith(MemGive.NO_KERNEL + " "));
  }

  /** 脚本在真的 sh 里跑一遍：没有那个文件、写得进去、写不进去 */
  @Test public void theScript() throws Exception {
    java.io.File f = java.io.File.createTempFile("give", null);
    String s = MemGive.script(MemGive.Gate.ask(URGENT, phone(500, true), -1)).replace("/proc/um_give_back", f.getPath());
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
      assertNull("开机时就能按余量归还", e.flowBusy());
      java.lang.reflect.Field lab = VmEngine.class.getDeclaredField("labBoot");
      lab.setAccessible(true);
      lab.set(e, true);
      assertEquals("实验室开的机从头就不打扰", "正在测试", e.flowBusy());
      lab.set(e, false);
      e.job = "拍快照";
      assertEquals("拍快照，等它做完", e.flowBusy());
      e.job = null;
      e.perfBusy = true;
      assertEquals("正在测试", e.flowBusy());
      e.perfBusy = false;
      assertNull(e.flowBusy());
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
      assertEquals("正在测试", e.flowBusy());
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
    endsRightAfterGiving("exit 99", false);
  }

  /** 手机杀掉一个借用进程，内核只好停下，退出码是 134：不怪归还内存 */
  @Test public void aBorrowerKilledByThePhoneDoesNotCount() throws Exception {
    endsRightAfterGiving("echo 'Kernel panic - not syncing: cohost: borrower host pid 4242 is gone under a live task (signal 9)'\nexit 134", true);
  }

  @Test public void anyOtherCrashRightAfterCounts() throws Exception {
    endsRightAfterGiving("echo 'Kernel panic - not syncing: cohost: borrower host pid 4242 is gone under a live task (signal 11)'\nexit 134", false);
  }

  private void endsRightAfterGiving(String end, boolean stays) throws Exception {
    VmStore store = StoreFixture.fresh();
    java.io.File d = new java.io.File(StoreFixture.files(), "android14"), lib = new java.io.File(app.getCacheDir(), "memlib99");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new java.io.File(d, p).createNewFile();
    lib.mkdirs();
    app.getApplicationInfo().nativeLibraryDir = lib.getPath();
    java.io.File k = new java.io.File(lib, "libumlandroid.so"), die = new java.io.File(lib, "die");
    java.nio.file.Files.write(k.toPath(), ("#!/bin/sh\necho early\necho sys.boot_completed=1\nwhile [ ! -e " + die + " ]; do sleep 0.02; done\n" + end + "\n").getBytes(StandardCharsets.UTF_8));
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
      if (stays) {
        until(() -> !e.memGive.on);
        until(() -> !e.busy || e.booted());
      } else until(() -> !e.store.prefs().getBoolean(MemGive.PREF, true));
      e.forceStop();
      until(() -> !e.running() && !e.busy);
      assertEquals(stays, e.store.prefs().getBoolean(MemGive.PREF, true));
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
