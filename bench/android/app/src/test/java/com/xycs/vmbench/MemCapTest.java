package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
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
    g.squeezed = g.swapout = g.swapin = g.refault = g.htaken = g.allGiven = 0;
    return g;
  }

  private static final MemCap.Lines LINES = new MemCap.Lines(5000, 4000, false);

  private static MemCap.Plan plan(long mem, long avail, boolean line) {
    return new MemCap.Plan(mem, TOTAL, avail, line ? LINES : null, true, true, 0, -1);
  }

  /** 量过的：虚拟机以外一共 mb */
  private static MemWeigh.Rest rest(long mb) {
    return new MemWeigh.Rest(240, 500, mb - 740, true, 140);
  }

  @Test public void howMuchAtFirst() {
    long u = plan(6144, 8295, true).use;
    assertTrue("" + u, u >= 3328 && u <= 3584 && u % 64 == 0);
    assertTrue("整个 App 离那条线还有余量，显存、映射的文件都算上", u + MemWeigh.APP_LEAST + MemWeigh.GPU + MemWeigh.FILES <= 5000 - MemCap.MARGIN);
    assertEquals("手机很空、也没有那条线：全给，和 v181 一样", 6144, plan(6144, 11000, false).use);
    assertEquals(0, plan(6144, 11000, false).hold());
    assertEquals("不知道手机剩多少", 6144, plan(6144, -1, false).use);
    assertEquals("给得本来就不多的不动", 3072, plan(3072, 5000, true).use);
    long p = plan(6144, 6000, false).use;
    assertTrue("别家的手机只看剩多少：" + p, p >= 3584 && p < 4608);
    assertTrue("再紧也开得了机", plan(6144, 1500, true).use >= 3328);
    assertTrue("线往下挪过的再少", new MemCap.Plan(6144, TOTAL, 8295, new MemCap.Lines(4700, 4000, false), true, true, 0, -1).use <= u - 256);
    assertEquals("自己写的听自己的", 5144, new MemCap.Plan(6144, TOTAL, 8295, null, true, true, 0, 1000).use);
    assertEquals(4000, MemCap.line(11500, false));
    assertEquals(2800, MemCap.line(7600, true));
    assertTrue(MemCap.limits("OnePlus") && MemCap.limits("OPPO") && MemCap.limits("realme"));
    assertFalse(MemCap.limits("Xiaomi") || MemCap.limits(null));
  }

  @Test public void noSqueezingWhileThePhoneHasRoom() {
    MemCap.Plan p = plan(4608, 11000, false);
    for (int t = 0; t < 600; t += 2) {
      MemCap.Size z = p.next(phone(6000, false), guest(20, 0), rest(1000), 4000, t * 1000L);
      assertEquals(0, z.hold);
      assertEquals(0, z.squeeze);
    }
    assertTrue("手机开始紧了才压", p.next(phone(1500, false), guest(20, 0), rest(1000), 4000, 602_000).squeeze > 0);
    assertEquals("没有压缩内存就不压", 0, new MemCap.Plan(4608, TOTAL, 11000, LINES, true, false, 0, -1).next(phone(1500, false), guest(20, 0), rest(1000), 4000, 0).squeeze);
  }

  /** 放得慢，收得更慢：v182 在手机还剩 1888 时就收，收来的都读了回去 */
  @Test public void thePhoneRunningLowIsNotAPanic() {
    MemCap.Plan p = plan(6144, 6000, false);
    long u = p.use, t = 0;
    for (; t < 60; t += 2) p.next(phone(6000, false), guest(2000, p.hold()), rest(1000), 3000, t * 1000);
    assertEquals("空闲的还多：不放，手机少付", u, p.use);
    for (; t < 120; t += 2) p.next(phone(6000, false), guest(100, p.hold()), rest(1000), 3000, t * 1000);
    assertEquals("真的缺、手机又给得起", 6144, p.use);
    for (; t < 400; t += 2) p.next(phone(1500, false), guest(100, p.hold()), rest(1000), 3000, t * 1000);
    assertEquals("剩 1500 不收", 6144, p.use);
    p.next(phone(800, false), guest(100, p.hold()), rest(1000), 3000, t * 1000);
    p.next(phone(1500, false), guest(100, p.hold()), rest(1000), 3000, (t + 2) * 1000);
    assertEquals("一眼不算", 6144, p.use);
    long shrinks = p.shrinks;
    // 收了手机也没多出来：要内存的不是我们，收两次就歇两分钟
    for (t += 4; t < 540; t += 2) p.next(phone(850, false), guest(100, p.hold()), rest(1000), 3000, t * 1000);
    assertTrue("" + (p.shrinks - shrinks), p.shrinks - shrinks >= 2 && p.shrinks - shrinks <= 5);
    // 收了有用：一直收到够，不低过 3584
    p = plan(6144, 11000, false);
    for (t = 0; t < 900; t += 2) p.next(phone(600 + p.hold() / 4, false), guest(100, p.hold()), rest(1000), 3000, t * 1000);
    assertTrue("" + p.use, p.use < 5200 && p.use >= 3584);
  }

  /** v182 被关那次：虚拟机 3904–4416，App 239，显存 500，映射的文件几百。量过以后一过线就收，收得动 */
  @Test public void theWholeAppStaysBelowTheLine() {
    MemCap.Plan p = plan(6144, 8295, true);
    long t = 0;
    for (; t < 100; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(500), p.use, t * 1000);
    assertTrue("开机时别的还会涨，先留着：" + p.use, p.use <= 3584);
    for (t = 200; t < 260; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(900), p.use, t * 1000);
    assertTrue("别的少，就给虚拟机多一点：" + p.use, p.use > 3700 && p.use + 900 <= 5000 - MemCap.MARGIN_SURE);
    long u = p.use;
    MemCap.Size z = p.next(phone(5000, false), guest(60, p.hold()), rest(1400), u, t * 1000);
    assertTrue("别的多了：马上收", p.use < u);
    assertTrue("压得快，缓存也丢得起一点：" + z.squeeze + " " + z.floor, z.squeeze >= 128 && z.floor < 2000);
    for (t += 2; t < 290; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(1400), p.use, t * 1000);
    assertTrue("" + p.use, p.use + 1400 <= 5000 - MemCap.MARGIN_SURE);
    assertTrue(p.near());
    for (t = 290; t < 500; t += 2) {
      p.next(phone(5000, false), guest(20, p.hold()), rest(1400), p.use, t * 1000);
      assertTrue("再缺也不越过去", p.use + 1400 <= 5000 - MemCap.MARGIN_SURE);
    }
  }

  /** 在虚拟机里编译应用：合计没过要守的那条才开始；它还没要过的那一截要算上；编着的时候宽一点，过了才停 */
  @Test public void roomForCompilingApps() {
    MemCap.Plan p = plan(6144, 8295, true);
    assertTrue("还没算过合计，不拦", p.fits(400, 1000, false));
    long t = 200;
    for (; t < 260; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(900), p.use, t * 1000);
    long u = p.use;
    assertTrue("它已经拿着的里面倒腾，合计不变", p.fits(900, u, false));
    p.next(phone(5000, false), guest(60, p.hold()), rest(900), u - 600, t * 1000);
    assertTrue("还有六百没要，用四百放得下", p.fits(400, u - 600, false));
    p.next(phone(5000, false), guest(60, p.hold()), rest(4750 - 300 - (u - 600)), u - 600, (t += 2) * 1000);
    assertTrue("合计 4450，再多三百正好到 4750", p.fits(300, u - 600, false));
    assertFalse("再多一点就过了", p.fits(301, u - 600, false));
    for (long[] w : new long[][] {{4814, 1, 1}, {4815, 0, 1}, {4875, 0, 1}, {4876, 0, 0}}) {
      p = plan(6144, 8295, true);
      u = 3600;
      p.next(phone(5000, false), guest(60, 0), rest(w[0] - u), u, 200_000);
      assertEquals("" + w[0], w[1] > 0, p.fits(0, 9999, false));
      assertEquals("编着 " + w[0], w[2] > 0, p.fits(0, 9999, true));
    }
    p = plan(6144, 8295, false);
    p.next(phone(5000, false), guest(60, 0), rest(3000), 6000, 200_000);
    assertTrue("别家的手机没有这条线", p.fits(900, 0, false));
  }

  /** 读回来得多：只要合计还没到线，就少压、多给 */
  @Test public void readingBackMeansMoreMemoryNotMoreSqueezing() {
    MemCap.Plan p = plan(6144, 8295, true);
    p.next(phone(2500, false), guest(100, p.hold()), rest(1000), p.use, 200_000);
    long u = p.use;
    MemPlan.Guest g = guest(100, p.hold());
    p.next(phone(2500, false), g, rest(1000), p.use, 202_000);
    g = guest(100, p.hold());
    g.swapin = 40;
    MemCap.Size z = p.next(phone(2500, false), g, rest(1000), p.use, 204_000);
    assertTrue(u + " " + p.use, p.use > u);
    assertTrue("" + z.squeeze, z.squeeze <= 16);
  }

  @Test public void theBackgroundHasItsOwnLine() {
    MemCap.Plan p = plan(6144, 8295, true);
    p.desktop = true;
    for (long t = 0; t < 300; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(1000), p.use, t * 1000);
    long front = p.use, t = 300;
    assertTrue("" + front, front >= 3700);
    for (; t < 358; t += 2) p.next(phone(3000, true), guest(300, p.hold()), rest(1000), p.use, t * 1000);
    assertEquals("回个消息就回来的不收", front, p.use);
    MemCap.Size z = null;
    for (; t < 400; t += 2) z = p.next(phone(3000, true), guest(300, p.hold()), rest(1000), p.use, t * 1000);
    assertEquals("先只收到线的四分之三：再少就来回读", 2976, p.use);
    assertTrue("已经留到最少了，就别当成过线一直使劲压、丢缓存：" + z.squeeze + " " + z.floor, z.squeeze <= 96 && z.floor != 768 && z.floor != 1152);
    for (; t < 660; t += 2) z = p.next(phone(3000, true), guest(300, p.hold()), rest(1000), p.use, t * 1000);
    assertTrue("待久了真的收到线以下：" + p.use, p.use + 1000 <= 4000 - MemCap.MARGIN_SURE && p.use >= 2560);
    assertNotEquals("后台丢得起缓存", MemPlan.Ask.NO_CACHE, z.floor);
    for (int i = 0; i < 3; i++, t += 2) z = p.next(phone(3000, false), guest(300, p.hold()), rest(1000), p.use, t * 1000);
    assertEquals("回来马上还完", front, p.use);
    assertEquals(MemPlan.Ask.NO_CACHE, z.floor);
    // 开机头三分钟不收；后台被关过的少等一会儿
    for (int k = 0; k < 2; k++) {
      p = new MemCap.Plan(6144, TOTAL, 8295, new MemCap.Lines(5000, 3800, k == 1), true, true, 0, -1);
      p.desktop = k == 1;
      long u = p.use;
      for (t = 0; p.use == u && t < 200; t += 2) p.next(phone(5000, true), guest(2000, p.hold()), rest(1180), p.use, t * 1000);
      assertEquals(k == 1 ? 16 : 180, (t - 2 + 1) / 2 * 2, 2);
    }
  }

  /**
   * v182 那份日志：给 4608，开机第 1.3 秒就切走，34.5 秒到桌面，276 秒回来；手机可用照日志里的。v182 第 24 秒就收到 2688、48 秒 2432，
   * 一直来回读，滑动每 100 帧少 23.6。开机那阵子不收，以后也不掉进 2.4–2.8 GB
   */
  @Test public void switchedAwayRightAfterTheStart() {
    long[][] log = {{0, 6731}, {10, 4041}, {20, 3179}, {30, 2232}, {40, 2074}, {50, 1768}, {60, 1473}, {70, 1605}, {80, 1384}, {100, 1541}, {121, 1821}, {141, 1826}, {161, 1459}, {181, 1415}, {201, 1264}, {221, 1644}, {241, 1720}, {262, 2290}, {276, 2350}, {320, 1651}};
    MemCap.Plan p = plan(4608, 6731, true);
    long least = p.use, boot = p.use, turns = 0;
    for (int t = 0, i = 1; t < 320; t += 2) {
      while (i < log.length - 1 && t > log[i][0]) i++;
      long avail = log[i - 1][1] + (log[i][1] - log[i - 1][1]) * (t - log[i - 1][0]) / (log[i][0] - log[i - 1][0]), was = p.use;
      p.desktop = t >= 34;
      // 用满了，一直在读一点文件
      MemPlan.Guest g = guest(t < 34 ? 1500 : 200, p.hold());
      g.refault = t * 5L;
      p.next(phone(avail, t > 1 && t < 276), g, rest(900), t < 34 ? 2400 : p.use, t * 1000L);
      if (t < 180) boot = Math.min(boot, p.use);
      least = Math.min(least, p.use);
      if (p.use != was) turns++;
      if (t == 284) assertTrue("回来几秒就还完：" + p.use, p.use >= 3584);
    }
    assertTrue("开机头三分钟：" + boot, boot >= 3200);
    assertTrue("" + least, least >= 2976);
    assertTrue("来回倒了几次：" + turns, turns <= 16);
    assertTrue("" + p.peak, p.peak <= 4750);
  }

  /** 要收的收不动：别为了凑数一直压 */
  @Test public void whatCannotBeHadIsLeftForAWhile() {
    MemCap.Plan p = plan(6144, 8295, true);
    MemCap.Size z = null;
    long got = p.hold();
    for (long t = 0; t < 10; t += 2) p.next(phone(5000, false), guest(60, got), rest(1000), 2700, t * 1000);
    long most = 0;
    for (long t = 10; t < 60; t += 2) {
      z = p.next(phone(5000, false), guest(60, got), rest(1900), 2700, t * 1000);
      most = Math.max(most, z.hold);
    }
    assertTrue("让用的变少了", p.hold() > got + 300 && most > got + 300);
    assertEquals("合计没过线，三十秒没动静：先认现在这么大", got, z.hold);
    assertTrue("要留的空闲还是靠压，不靠丢文件：" + z.squeeze, z.squeeze >= 64);
  }

  /** 手机先说一声，5 秒以后再量：这几秒里能收多少收多少，少算的也补上 */
  @Test public void thePhoneWarnsAndHasItsWay() {
    MemCap.Plan p = plan(6144, 8295, true);
    for (long t = 0; t < 100; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(1000), p.use, t * 1000);
    long u = p.use;
    assertEquals("这边算的比它的少", 5100 - p.all, p.warn(5100, 100_000));
    MemCap.Size z = p.next(phone(5000, false), guest(60, p.hold()), rest(1000), u, 100_000);
    assertTrue(u + " " + p.use, p.use <= u - MemCap.Plan.WARN_STEP);
    assertTrue(z.squeeze >= 128 && z.duty >= 90 && z.order == 0 && z.floor <= 512 && z.want < 128);
    for (long t = 102; t < 400; t += 2) p.next(phone(5000, false), guest(60, p.hold()), rest(1000), p.use, t * 1000);
    assertTrue("以后都按补过的算：" + p.use, p.use <= u - 300);
    assertTrue(p.say(guest(1, p.hold()), phone(5000, false), rest(1000), p.use), p.say(guest(1, p.hold()), phone(5000, false), rest(1000), p.use).contains("少算过 "));
    p = plan(6144, 8295, true);
    assertEquals(MemCap.Plan.WARN_BIAS, p.warn(-1, 0));
  }

  @Test public void aThinMachineInTheBackgroundClosesItsOwnApps() {
    MemCap.Plan p = plan(6144, 8295, true);
    p.desktop = true;
    for (long t = 0; t < 100; t += 2) {
      p.next(phone(5000, false), guest(60, p.hold()), rest(1000), p.use, t * 1000);
      assertFalse("前台不动", p.thin(t * 1000));
    }
    long got = p.hold();
    boolean yes = false;
    for (long t = 100; t < 200; t += 2) {
      p.next(phone(5000, true), guest(60, got), rest(1000), p.use, t * 1000);
      yes |= p.thin(t * 1000);
    }
    assertTrue("收不动", yes);
  }

  /** 假虚拟机：每秒碰 grow MB 新的，一半是文件；空闲的不够，内核先丢文件，压缩的占三分之一。返回 {手机最低, 合计最高, 读回, 过线最久几秒} */
  private static long[] boot(MemCap.Plan p, long avail0, long grow, long need, boolean sized, StringBuilder log) {
    double anon = 300, file = 200, kernel = 400, zs = 0, held = 900, back = 0, squeezed = 0;
    long low = Long.MAX_VALUE, peak = 0, hold = p.hold(), want = 0, rate = 0, above = 0, longest = 0;
    MemWeigh.Rest seen = MemWeigh.rest(null, -1, -1, true);
    for (int t = 0; t < 180; t++) {
      // v182 那次：App 到 240，显存到 500，映射的文件和借用进程到 300，都是慢慢来的
      long app = Math.min(240, 120 + t * 2), gpu = Math.min(500, t * 8), files = Math.min(300, 100 + t * 3);
      double phone = Math.min(900, 250 + t * 12);
      long avail = Math.round(avail0 - held - app - gpu - files - phone);
      low = Math.min(low, avail);
      long all = Math.round(held + app + gpu + files);
      peak = Math.max(peak, all);
      above = all > 5000 ? above + 1 : 0;
      longest = Math.max(longest, above);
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
      held = Math.min(Math.max(held, anon + file + kernel + zs + 300), p.mem - hold + 100);
      if (t % 12 == 10) seen = new MemWeigh.Rest(app, gpu, files, true, 100);
      if (sized && t % 2 == 0) {
        MemPlan.Guest g = guest(Math.round(free), hold);
        g.squeezed = Math.round(squeezed);
        g.refault = Math.round(back);
        MemCap.Size z = p.next(phone(avail, false), g, seen, Math.round(held), t * 1000L);
        long d = z.hold - hold;
        hold += Math.max(-128, Math.min(d, Math.max(0, Math.round(free - z.want))));
        want = z.want;
        rate = z.squeeze;
        if (t % 10 == 0) log.append(t).append(' ').append(avail).append(' ').append(p.say(g, phone(avail, false), seen, Math.round(held))).append('\n');
      }
    }
    return new long[] {low, peak, Math.round(back), longest};
  }

  /** v181：68 秒时合计 6490、手机 1239，被关；v182：估少了，第 77 秒被关 */
  @Test public void theBootThatWasKilled() {
    StringBuilder log = new StringBuilder();
    long[] was = boot(plan(6144, 11000, false), 8295, 80, 5200, false, log), is = boot(plan(6144, 8295, true), 8295, 80, 5200, true, log);
    assertTrue("假虚拟机和日志里的差不多：" + was[1] + " " + was[0], was[1] > 5000 && was[0] < 2000 && was[3] > 60);
    assertTrue(is[1] + "\n" + log, is[1] <= 4900);
    assertEquals(0, is[3]);
    assertTrue(is[0] + "\n" + log, is[0] >= 2400);
    // 一次要用 5200 的放不下，只好多读一些：两样打架时先保住不被关。v182 同样的曲线读回 477，但是过线 120 秒
    assertTrue("多读回的：" + is[2] + "\n" + log, is[2] < 1500);
    // 4400 的装得下，靠压缩，不靠丢文件
    is = boot(plan(6144, 8295, true), 8295, 80, 4400, true, log);
    assertEquals(0, is[3]);
    assertTrue("多读回的：" + is[2] + "\n" + log, is[2] < 300);
  }

  @Test public void aLineForTheDigest() {
    MemCap.Plan p = new MemCap.Plan(6144, TOTAL, 8295, new MemCap.Lines(4850, 4000, false), true, true, 1, -1);
    MemPlan.Guest g = guest(500, p.hold());
    p.next(phone(4000, false), g, rest(1000), 3000, 4000);
    g = guest(500, p.hold());
    g.squeezed = 812;
    g.swapout = 3063;
    g.swapin = 40;
    g.htaken = 90;
    g.yields = g.hot = g.valve = 30;
    p.next(phone(3000, false), g, rest(1000), 3600, 8000);
    String s = p.say(g, phone(3000, false), rest(1000), 3600);
    assertTrue(s, s.startsWith("给 6144，先用 " + p.first + "，现在 " + p.use));
    assertTrue(s, s.contains("合计约 4600（虚拟机 3600 App 240 显存 500 文件等 260，140 个进程），最高 4600（第 8 秒），线 4850（被关过，往下挪了）；手机可用最低 3000（第 8 秒）"));
    assertTrue(s, s.contains("压出 3063（自己压 812，第 8–8 秒）读回 40，还了 90") && s.contains("让触摸 30 次；手机内存不够关过，多留 300"));
    assertTrue("" + s.length(), s.length() < LogDigest.Mem.CAP_EACH);
    String b = p.box(g, phone(3000, false), rest(1000), 3600, 5000);
    assertTrue(b, b.startsWith("前台 合计 4600 = 虚拟机 3600 + App 240 显存 500 文件等 260，140 个进程；线 4850；让用 ") && b.contains("手机可用 3000 交换区剩 5000"));
    assertTrue("" + b.length(), b.length() < MemBox.EACH);
  }

  private static AppExit killed(String desc) {
    AppExit.Raw r = new AppExit.Raw();
    r.reason = 13;
    r.sub = 2040;
    r.desc = desc;
    return new AppExit(AppExit.kind(r), "", null, r, new ArrayList<>(), false);
  }

  private static MemBox.Last last(boolean back, long top) {
    return new MemBox.Last(back, top, 5000, new ArrayList<>());
  }

  private boolean died(AppExit x, MemBox.Last l, boolean limits) {
    MemCap.began(prefs, MemCap.lines(prefs, true, TOTAL));
    return MemCap.killed(prefs, x, l, limits, TOTAL);
  }

  /** 占得太多被关的：线挪到被关以前的合计再往下；好好开满几次再一步一步回来 */
  @Test public void closedForHavingTooMuchMovesTheLine() {
    AppExit x = killed("[UNKNOWN] o-kill(109)"), y = killed("[UNKNOWN] o-kill(40)");
    assertFalse("没带着它开的不算", MemCap.killed(prefs, x, last(false, 4700), true, TOTAL));
    assertEquals(5000, MemCap.lines(prefs, true, TOTAL).front);
    assertTrue(died(x, last(false, 4700), true));
    assertEquals(4700 - MemCap.LINE_STEP, MemCap.lines(prefs, true, TOTAL).front);
    assertEquals("后台的另算", 4000, MemCap.lines(prefs, true, TOTAL).back);
    assertEquals(0, MemCap.strict(prefs));
    assertTrue("合计比线还高：也得往下挪", died(x, last(false, 5300), true));
    assertEquals(4700 - 2 * MemCap.LINE_STEP, MemCap.lines(prefs, true, TOTAL).front);
    for (int i = 0; i < 9; i++) died(x, null, true);
    assertEquals("到底", 3750, MemCap.lines(prefs, true, TOTAL).front);
    assertFalse(MemCap.lines(prefs, true, TOTAL).backHit);
    assertTrue(died(x, last(true, 3900), true));
    assertEquals(3750, MemCap.lines(prefs, true, TOTAL).back);
    assertTrue(MemCap.lines(prefs, true, TOTAL).backHit);
    for (int i = 0; i < 2; i++) MemCap.good(prefs, TOTAL);
    assertEquals(3900, MemCap.lines(prefs, true, TOTAL).front);
    for (int i = 0; i < 20; i++) MemCap.good(prefs, TOTAL);
    assertEquals(5000, MemCap.lines(prefs, true, TOTAL).front);
    assertEquals(0, prefs.getAll().size());
    assertNull("别家的手机没有这条线", MemCap.lines(prefs, false, TOTAL));
    MemCap.began(prefs, MemCap.lines(prefs, true, TOTAL));
    assertFalse("不知道为什么关的不算", MemCap.killed(prefs, y, last(false, 4700), true, TOTAL));
  }

  /** 已加入游戏助手：前台不为那条线往回收；一切走马上收到后台的线以下；带着它还被关就自动关掉，原来的线不动 */
  @Test public void addedToTheGameAssistant() {
    prefs.edit().putInt(MemCap.LINE_PREF, 4850).putBoolean(MemCap.GAME_PREF, true).commit();
    assertFalse("别的档没有依据", MemCap.lines(prefs, true, 11500).game);
    MemCap.Lines l = MemCap.lines(prefs, true, TOTAL);
    assertTrue(l.game && l.back == MemCap.GAME_BACK);
    // v185 那次的数：给 4608，第 50 秒以后别的一共 1425，手机剩 2000 上下，虚拟机一直在读回
    long[] got = new long[2];
    for (int k = 0; k < 2; k++) {
      MemCap.Plan p = new MemCap.Plan(4608, TOTAL, 5000, k == 1 ? l : new MemCap.Lines(4850, 4000, false), true, true, 0, -1);
      p.desktop = true;
      long t = 0;
      for (; t < 70; t += 2) {
        MemPlan.Guest g = guest(200, p.hold());
        g.refault = t * 20;
        p.next(phone(2000, false), g, rest(t < 30 ? 800 : 1425), p.use, t * 1000);
      }
      got[k] = p.use;
      if (k == 0) continue;
      assertTrue("不超过 4096：" + p.use, p.use <= MemCap.GAME_MB);
      assertTrue("前台不按线停编译", p.fits(300, p.use, false));
      for (; t < 110; t += 2) p.next(phone(2000, true), guest(300, p.hold()), rest(1425), p.use, t * 1000);
      assertTrue("开机头三分钟里切走也收：" + p.use, p.use + 1425 <= MemCap.GAME_BACK - MemCap.MARGIN_SURE);
      for (; t < 130; t += 2) p.next(phone(6000, false), guest(200, p.hold()), rest(1425), p.use, t * 1000);
      assertEquals("回来还给它", MemCap.GAME_MB, p.use);
      p.warn(5600, t * 1000);
      p.next(phone(2000, false), guest(300, p.hold()), rest(1425), p.use, t * 1000);
      for (; t < 260; t += 2) p.next(phone(6000, false), guest(200, p.hold()), rest(1425), p.use, t * 1000);
      assertTrue("手机在前台说占得太多：马上收，过了一分钟也不再放回去：" + p.use, p.use < 3584);
    }
    assertEquals("4096 比 " + got[0], MemCap.GAME_MB, got[1]);
    assertTrue("" + got[0], got[0] <= 3264);
    MemCap.began(prefs, l);
    for (int i = 0; i < 4; i++) MemCap.good(prefs, TOTAL);
    assertEquals("当游戏算的时候没试过这条线，不放宽", 4850, prefs.getInt(MemCap.LINE_PREF, 0));
    for (String n : new String[] {"109", "70"}) {
      prefs.edit().putBoolean(MemCap.GAME_PREF, true).commit();
      assertTrue(died(killed("[UNKNOWN] o-kill(" + n + ")"), last(n.equals("70"), 5600), true));
      assertFalse(prefs.getBoolean(MemCap.GAME_PREF, false));
      assertEquals(4850, MemCap.lines(prefs, true, TOTAL).front);
      assertFalse(MemCap.lines(prefs, true, TOTAL).backHit);
    }
    MemCap.began(prefs, MemCap.lines(prefs, true, TOTAL));
    prefs.edit().putBoolean(MemCap.GAME_PREF, true).commit();
    assertTrue(MemCap.killed(prefs, killed("[UNKNOWN] o-kill(109)"), last(false, 5000), true, TOTAL));
    assertTrue("开着的时候才打开，那次还没按它算：不怪它，挪线", prefs.getBoolean(MemCap.GAME_PREF, false));
    assertEquals(4700, prefs.getInt(MemCap.LINE_PREF, 0));
  }

  @Test public void closedBecauseThePhoneRanOutKeepsMoreForIt() {
    AppExit.Raw r = new AppExit.Raw();
    r.reason = 3;
    AppExit x = new AppExit(AppExit.kind(r), "", null, r, new ArrayList<>(), false);
    assertEquals(AppExit.Kind.MEMORY, x.kind);
    for (int i = 1; i < 6; i++) {
      assertTrue(died(x, last(true, 4700), true));
      assertEquals(Math.min(i, MemCap.STRICT_MAX), MemCap.strict(prefs));
    }
    assertEquals("线不动", 4000, MemCap.lines(prefs, true, TOTAL).back);
    MemCap.began(prefs, MemCap.lines(prefs, true, TOTAL));
    MemCap.ended(prefs);
    assertFalse("好好停了", MemCap.killed(prefs, x, null, true, TOTAL));
    MemCap.good(prefs, TOTAL);
    assertEquals(3, MemCap.strict(prefs));
    MemCap.good(prefs, TOTAL);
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
    m.warn(LogDigest.WARN + "说占得太多", 41, 41);
    m.weigh(LogDigest.WEIGH + "140 个进程", 42, 42);
    for (boolean lean : new boolean[] {true, false}) assertTrue(m.lines(lean).toString(), m.lines(lean).get(1).contains("说占得太多") && m.lines(lean).get(2).contains("140 个进程"));
    m.cap("新的", 3, 3);
    assertTrue(m.lines(true).get(0).endsWith("新的"));
  }
}
