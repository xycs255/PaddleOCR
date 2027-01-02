package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 虚拟机从开机起能用多少内存（{@link MemCap}）。后半是拿日志里的数做的假手机、假虚拟机：只说明规则的方向和收不收得住，不是真机结果 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MemCapTest {
  private static final long TOTAL = 15107, TH = 400;
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private SharedPreferences prefs;

  @Before public void setUp() {
    prefs = RuntimeEnvironment.getApplication().getSharedPreferences("cap", Context.MODE_PRIVATE);
    prefs.edit().clear().commit();
  }

  private static MemGive.Phone phone(long avail, boolean back) {
    return new MemGive.Phone(avail, TOTAL, TH, avail < TH, back);
  }

  private static MemPlan.Guest guest(long free, long hold) {
    MemPlan.Guest g = new MemPlan.Guest();
    g.free = free;
    g.hold = hold;
    g.squeezed = g.swapin = g.refault = g.htaken = g.allGiven = 0;
    return g;
  }

  private static MemCap.Plan plan(long mem, long avail, boolean line) {
    return new MemCap.Plan(mem, TOTAL, avail, line, true, true, 0, -1);
  }

  @Test public void howMuchAtFirst() {
    long u = plan(6144, 8295, true).use;  // v181 那次
    assertTrue("" + u, u >= 3584 && u <= 4096 && u % 64 == 0);
    assertTrue("整个 App 离那条线还有余量", u + MemCap.APP_LEAST + MemCap.GPU <= MemCap.line(TOTAL, false) - 300);
    assertEquals("手机很空、也没有那条线：全给，和 v181 一样", 6144, plan(6144, 11000, false).use);
    assertEquals(0, plan(6144, 11000, false).hold());
    assertEquals("不知道手机剩多少", 6144, plan(6144, -1, false).use);
    assertEquals("给得本来就不多的不动", 3072, plan(3072, 5000, true).use);
    long p = plan(6144, 6000, false).use;
    assertTrue("别家的手机只看剩多少：" + p, p >= 3584 && p < 4608);
    assertTrue("再紧也开得了机", plan(6144, 1500, true).use >= 3584);
    assertTrue("被关过的再让", new MemCap.Plan(6144, TOTAL, 8295, true, true, true, 2, -1).use <= u - 500);
    assertTrue(new MemCap.Plan(6144, TOTAL, 8295, true, true, true, 3, -1).use >= 3000);
    assertEquals("自己写的听自己的", 5144, new MemCap.Plan(6144, TOTAL, 8295, false, true, true, 0, 1000).use);
    assertEquals(4000, MemCap.line(11500, false));
    assertEquals(2800, MemCap.line(7600, true));
    assertTrue(MemCap.limits("OnePlus") && MemCap.limits("OPPO") && MemCap.limits("realme"));
    assertFalse(MemCap.limits("Xiaomi") || MemCap.limits(null));
  }

  @Test public void noSqueezingWhileThePhoneHasRoom() {
    MemCap.Plan p = plan(4608, 11000, false);
    for (int t = 0; t < 600; t += 2) {
      MemCap.Size z = p.next(phone(6000, false), guest(20, 0), 400, 4000, t * 1000L);
      assertEquals(0, z.hold);
      assertEquals(0, z.squeeze);
    }
    assertTrue("手机开始紧了才压", p.next(phone(1500, false), guest(20, 0), 400, 4000, 602_000).squeeze > 0);
    assertEquals("没有压缩内存就不压", 0, new MemCap.Plan(4608, TOTAL, 11000, true, true, false, 0, -1).next(phone(1500, false), guest(20, 0), 400, 4000, 0).squeeze);
  }

  @Test public void givesBackSlowlyAndOnlyWhenNeeded() {
    MemCap.Plan p = plan(6144, 6000, false);
    long u = p.use, t = 0;
    for (; t < 60; t += 2) p.next(phone(6000, false), guest(2000, p.hold()), 400, 3000, t * 1000);
    assertEquals("空闲的还多：不放，手机少付", u, p.use);
    for (; t < 120; t += 2) p.next(phone(6000, false), guest(100, p.hold()), 400, 3000, t * 1000);
    assertEquals("真的缺、手机又给得起", 6144, p.use);
    for (; t < 200; t += 2) p.next(phone(1000, false), guest(100, p.hold()), 400, 3000, t * 1000);
    long low = p.use;
    assertTrue("" + low, low < 4700 && low >= 3584);
    int grows = (int) p.grows;
    p.next(phone(6000, false), guest(100, p.hold()), 400, 3000, t * 1000);
    assertEquals("刚收过不马上放", grows, p.grows);
    // 卡在中间：不来回倒
    long shrinks = p.shrinks;
    for (; t < 600; t += 2) p.next(phone(2300, false), guest(100, p.hold()), 400, 3000, t * 1000);
    assertEquals(shrinks, p.shrinks);
  }

  @Test public void theBackgroundHasItsOwnLine() {
    MemCap.Plan p = plan(6144, 8295, true);
    long front = p.use, t = 0;
    for (; t <= 18; t += 2) p.next(phone(3000, true), guest(300, p.hold()), 400, 3500, t * 1000);
    assertEquals("看一眼通知就回来的不收", front, p.use);
    MemCap.Size z = null;
    for (; t < 80; t += 2) z = p.next(phone(3000, true), guest(300, p.hold()), 400, 3000, t * 1000);
    assertTrue("" + p.use, p.use + 400 + MemCap.GPU <= 4000 && p.use >= 2048);
    assertEquals(128, z.squeeze);
    assertNotEquals("后台丢得起缓存", MemPlan.Ask.NO_CACHE, z.floor);
    z = p.next(phone(3000, false), guest(300, p.hold()), 400, 3000, t * 1000);
    assertTrue("回来马上放：" + p.use, p.use >= 3500);
    assertEquals(MemPlan.Ask.NO_CACHE, z.floor);
  }

  /** 假虚拟机：每秒碰 grow MB 新的，一半是文件；空闲的不够，内核先丢文件，压缩的占三分之一。返回 {手机最低, 合计最高, 读回} */
  private static long[] boot(MemCap.Plan p, long avail0, long grow, long need, boolean sized, StringBuilder log) {
    double anon = 300, file = 200, kernel = 400, zs = 0, held = 900, back = 0, squeezed = 0;
    long low = Long.MAX_VALUE, peak = 0, hold = p.hold(), want = 0, rate = 0;
    for (int t = 0; t < 180; t++) {
      double app = Math.min(450, 330 + t * 3), other = Math.min(900, 250 + t * 12);
      long avail = Math.round(avail0 - held - app - other);
      low = Math.min(low, avail);
      peak = Math.max(peak, Math.round(held + app + MemCap.GPU));
      if (anon + file + squeezed < need) {
        anon += grow * 0.5;
        file += grow * 0.5;
      }
      double free = p.mem - hold - anon - file - kernel - zs;
      if (sized && free < want) {
        double n = Math.min(Math.min(rate, want - free), anon * 0.5);
        anon -= n;
        zs += n / 3;
        squeezed += n;
        free += n * 2 / 3;
      }
      if (free < 130) {
        double n = Math.min(130 - free, file - 300);
        file -= n;
        back += n;
        free += n;
      }
      held = Math.min(Math.max(held, anon + file + kernel + zs + 300), p.mem - hold + 300);
      if (sized && t % 2 == 0) {
        MemPlan.Guest g = guest(Math.round(free), hold);
        g.squeezed = Math.round(squeezed);
        MemCap.Size z = p.next(phone(avail, false), g, Math.round(app), Math.round(held), t * 1000L);
        long d = z.hold - hold;
        hold += Math.max(-128, Math.min(d, Math.max(0, Math.round(free - z.want))));
        want = z.want;
        rate = z.squeeze;
        if (t % 10 == 0) log.append(t).append(' ').append(avail).append(' ').append(p.say(g, phone(avail, false), Math.round(held), Math.round(app))).append('\n');
      }
    }
    return new long[] {low, peak, Math.round(back)};
  }

  /** v181：68 秒时合计 6490、手机 1239，被关 */
  @Test public void theBootThatWasKilled() {
    StringBuilder log = new StringBuilder();
    long[] was = boot(plan(6144, 11000, false), 8295, 80, 5200, false, log), is = boot(plan(6144, 8295, true), 8295, 80, 5200, true, log);
    assertTrue("假虚拟机和日志里的差不多：" + was[1] + " " + was[0], was[1] > 5000 && was[0] < 2000);
    assertTrue(is[1] + "\n" + log, is[1] <= 5000);
    assertTrue(is[0] + "\n" + log, is[0] >= 2800);
    assertTrue("多读回的要少：" + is[2] + "\n" + log, is[2] < 1000);
  }

  @Test public void aLineForTheDigest() {
    MemCap.Plan p = new MemCap.Plan(6144, TOTAL, 8295, true, true, true, 1, -1);
    MemPlan.Guest g = guest(500, p.hold());
    p.next(phone(4000, false), g, 400, 3000, 4000);
    g = guest(500, p.hold());
    g.squeezed = 812;
    g.swapin = 40;
    g.htaken = 90;
    g.yields = 3;
    p.next(phone(3000, false), g, 400, 3600, 8000);
    String s = p.say(g, phone(3000, false), 3600, 400);
    assertTrue(s, s.startsWith("给 6144，先用 " + p.first + "，现在 " + p.use));
    assertTrue(s, s.contains("压了 812（第 8–8 秒，读回 40），还了 90") && s.contains("让触摸 3 次；手机可用最低 3000（第 8 秒）；合计约 4370（虚拟机 3600 App 400），最高 4370（第 8 秒），线 5000，以前被关过让 300"));
    assertTrue(s.length() < LogDigest.Mem.CAP_EACH);
  }

  private static AppExit killed(String desc) {
    AppExit.Raw r = new AppExit.Raw();
    r.reason = 13;
    r.sub = 2040;
    r.desc = desc;
    return new AppExit(AppExit.kind(r), "", null, r, new ArrayList<>(), false);
  }

  @Test public void killedForMemoryGoesOneStepFurther() {
    AppExit x = killed("[UNKNOWN] o-kill(109)"), y = killed("[UNKNOWN] o-kill(40)");
    assertFalse("没带着它开的不算", MemCap.killed(prefs, x));
    for (int i = 1; i < 6; i++) {
      MemCap.began(prefs);
      assertTrue(MemCap.killed(prefs, x));
      assertEquals(Math.min(i, MemCap.STRICT_MAX), MemCap.strict(prefs));
    }
    MemCap.began(prefs);
    assertFalse("不知道为什么关的不算", MemCap.killed(prefs, y));
    MemCap.began(prefs);
    MemCap.ended(prefs);
    assertFalse("好好停了", MemCap.killed(prefs, x));
    MemCap.good(prefs);
    assertEquals(3, MemCap.strict(prefs));
    MemCap.good(prefs);
    assertEquals("连着两次好好开着，退一级", 2, MemCap.strict(prefs));
  }

  @Test public void theAppsOwnShare() throws Exception {
    File self = new File(tmp.getRoot(), "self");
    assertTrue(self.mkdir());
    Files.write(new File(self, "status").toPath(), "VmRSS:\t 1 kB\nRssAnon:\t  204800 kB\nRssFile:\t  307200 kB\nRssShmem:\t  10240 kB\n".getBytes(StandardCharsets.US_ASCII));
    assertEquals(200 + 100 + 10, MemCap.app(tmp.getRoot()));
    assertEquals(-1, MemCap.app(new File(tmp.getRoot(), "no")));
  }

  @Test public void theLastLineIsInTheDigest() {
    LogDigest.Mem m = new LogDigest.Mem();
    List<String> l = new ArrayList<>();
    for (int i = 1; i < 5; i++) m.cap("给 6144 第" + i, i * 10, i * 10);
    for (boolean lean : new boolean[] {true, false}) {
      l = m.lines(lean);
      assertTrue(l.toString(), l.get(0).endsWith(LogDigest.CAP + "给 6144 第4"));
      assertEquals(1, l.stream().filter(s -> s.contains(LogDigest.CAP)).count());
    }
    m.cap("新的", 3, 3);
    assertTrue(m.lines(true).get(0).endsWith("新的"));
  }
}
