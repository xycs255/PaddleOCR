package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 虚拟机该占多少内存的规则（{@link MemPlan}）。只用纯 Java，不开虚拟机。后半是一台假手机加一台假虚拟机把开机两分钟重放一遍：
 * 只说明规则的方向和收不收得住，数字是推算，不是真机结果。
 */
public class MemPlanTest {
  private static final long TOTAL = 15107, TH = 400;

  private static MemPlan.Host host(long avail, long swap, boolean back) {
    return new MemPlan.Host(new MemGive.Phone(avail, TOTAL, TH, avail < TH, back), swap);
  }

  private static MemPlan.Guest guest(long cache, long bfree) {
    MemPlan.Guest g = new MemPlan.Guest();
    g.cache = cache;
    g.bfree = bfree;
    g.refault = 0;
    return g;
  }

  /** memflow_test.c 打出来的那一行 */
  static final String ANSWER = "v1 seq=1 up=5 busy=0 ram=6018 free=90 file=2540 mapped=800 cache=1200 dirty=10 zcache=120 anon=1500 shmem=0 lock=0 slab=0 kern=160 backed=6133 bfree=70"
      + " refault=33 given=0 dropped=0 ms=0 steps=0 allgiven=0 alldropped=0 allms=0 why=asked end=1";

  @Test public void readsTheKernelsLine() {
    MemPlan.Guest g = MemPlan.Guest.parse(ANSWER + "      \n");
    assertEquals(1, g.seq);
    assertEquals(2540, g.file);
    assertEquals(1500, g.anon);
    assertEquals(70, g.bfree);
    assertEquals(33, g.refault);
    assertEquals(0, g.allGiven);
    assertEquals("asked", g.why);
    assertFalse(g.busy);
    for (String k : MemPlan.Guest.KEYS.split(" ")) assertTrue(k, ANSWER.contains(" " + k + "="));
    assertNull(MemPlan.Guest.parse(null));
    assertNull(MemPlan.Guest.parse(""));
    assertNull("只写了一半", MemPlan.Guest.parse(ANSWER.replace(" end=1", "")));
    assertNull("两次的混在一起", MemPlan.Guest.parse(ANSWER.replace(" end=1", " end=2")));
  }

  @Test public void theLineForTheKernel() {
    assertEquals("v1 seq=7 give=300 keep=128 floor=256 order=2 duty=50 end=7\n", MemPlan.Ask.line(7, new MemPlan.Ask(300, 128, 256, 2, 50, "")));
    assertTrue("只问一声：不还、不丢", MemPlan.Ask.line(8, null).startsWith("v1 seq=8 give=0 "));
    assertTrue(MemPlan.Ask.line(Integer.MAX_VALUE, new MemPlan.Ask(99999, 99999, MemPlan.Ask.NO_CACHE, 4, 90, "")).length() < 192);
  }

  @Test public void whereItStarts() {
    assertEquals(2832, MemPlan.goal(host(0, 0, false).p));
    assertEquals(3776, MemPlan.goal(host(0, 0, true).p));
    MemPlan.Guest g = guest(1500, 200);
    assertNull("宽松时什么也不做", new MemPlan().next(host(8000, 9000, false), guest(1500, 900), true, 0));
    assertNull("不缺，空着的也不多", new MemPlan().next(host(3000, 9000, false), g, true, 0));
    MemPlan.Ask a = new MemPlan().next(host(3000, 9000, false), guest(1500, 900), true, 0);
    assertEquals("不缺：顺手还空闲的，缓存不动", MemPlan.Ask.NO_CACHE, a.floor);
    assertEquals(512, a.give);
    a = new MemPlan().next(host(2532, 9000, false), g, true, 0);
    assertEquals("缺多少要多少", 300, a.give);
    assertEquals(512, a.floor);
    assertEquals(256, a.keep);
    assertEquals(15, a.duty);
    assertEquals("开机时多留点缓存", 1024, new MemPlan().next(host(2532, 9000, false), g, false, 0).floor);
    a = new MemPlan().next(host(2532, 9000, true), g, true, 0);
    assertEquals(1024, a.give);
    assertEquals(256, a.floor);
    assertEquals(50, a.duty);
    assertEquals(40, new MemPlan().next(host(900, 9000, false), g, true, 0).duty);
    assertEquals(128, new MemPlan().next(host(900, 9000, true), g, true, 0).floor);
  }

  /** v159：可用还有 3–4 GB，交换区已经在掉了 */
  @Test public void swappingCountsAsShort() {
    MemPlan p = new MemPlan();
    MemPlan.Guest g = guest(1500, 100);
    assertNull(p.next(host(4000, 6400, false), g, true, 0));
    assertNull("一点点不算", p.next(host(4000, 6300, false), g, true, 2000));
    MemPlan.Ask a = p.next(host(4000, 6000, false), g, true, 4000);
    assertEquals(400, a.give);
    p = new MemPlan();
    assertNull(p.next(host(9000, 6400, false), g, true, 0));
    assertNull("手机很宽松时压的是别的 App 不用的", p.next(host(9000, 6000, false), g, true, 4000));
    p = new MemPlan();
    p.next(host(4000, 6400, false), g, true, 0);
    assertNull("隔了很久的不算", p.next(host(4000, 6000, false), g, true, 20_000));
  }

  @Test public void oneAtATimeUnlessItGetsWorse() {
    MemPlan p = new MemPlan();
    MemPlan.Guest g = guest(1500, 100);
    assertNotNull(p.next(host(2500, -1, false), g, true, 0));
    assertNull(p.next(host(2400, -1, false), g, true, 2000));
    assertNotNull("切到后台了，不等", p.next(host(2400, -1, true), g, true, 4000));
    assertNull(p.next(host(2400, -1, true), g, true, 6000));
    assertNotNull("很紧张了，不等", p.next(host(900, -1, true), g, true, 8000));
    assertNotNull("一直没回话的不等了", p.next(host(900, -1, true), g, true, 8000 + MemPlan.LOST_MS));
  }

  private static MemPlan.Guest done(long given, long dropped, long cache, long bfree, long refault) {
    MemPlan.Guest g = guest(cache, bfree);
    g.given = given;
    g.dropped = dropped;
    g.refault = refault;
    return g;
  }

  @Test public void nothingLeftWaitsLongerEachTime() {
    MemPlan p = new MemPlan();
    MemPlan.Host h = host(2300, -1, false);
    long now = 0;
    for (long wait : new long[] {10_000, 20_000, 40_000, 80_000, 160_000, 160_000}) {
      assertNotNull(p.next(h, guest(500, 200), true, now));
      MemPlan.Guest g = done(5, 0, 500, 200, 0);
      p.heard(g, true, now);
      assertNull(p.next(h, g, true, now + wait - 1));
      now += wait;
    }
    // 中间虚拟机里又多出一些：不等
    assertNotNull(p.next(h, guest(500, 200), true, now));
    p.heard(done(5, 0, 500, 200, 0), true, now);
    assertNull(p.next(h, guest(600, 200), true, now + 2000));
    assertNotNull(p.next(h, guest(650, 200), true, now + 4000));
  }

  @Test public void smallerHolesOnlyWhenTheFreeMemoryIsInPieces() {
    MemPlan p = new MemPlan();
    MemPlan.Host h = host(2300, -1, false);
    assertEquals(4, p.next(h, guest(0, 900), true, 0).order);
    p.heard(done(5, 0, 0, 900, 0), true, 0);
    assertEquals(2, p.next(h, guest(0, 900), true, 2000).order);
    p.heard(done(5, 0, 0, 900, 0), true, 2000);
    assertEquals(0, p.next(h, guest(0, 900), true, 4000).order);
    p.heard(done(5, 0, 0, 900, 0), true, 4000);
    assertNull("最小的也不行：歇着", p.next(h, guest(0, 900), true, 6000));
    p.next(host(9000, -1, false), guest(0, 100), true, 8000);
    assertEquals("缓过来以后回到大块", 4, p.next(h, guest(0, 900), true, 10_000).order);
  }

  /** 手机不缺时丢多少都不值得（{@link #whereItStarts}）；缺的时候，读回来六成以上就不值得 */
  @Test public void whenDroppingIsNotWorthIt() {
    assertTrue(MemPlan.worth(100, 0));
    assertTrue(MemPlan.worth(100, 58));
    assertFalse(MemPlan.worth(100, 59));
    MemPlan p = new MemPlan();
    MemPlan.Host h = host(2300, -1, false);
    assertEquals(512, p.next(h, guest(1500, 100), true, 0).floor);
    p.heard(done(400, 400, 1100, 100, 0), true, 1000);
    assertEquals("才读回来一点", 512, p.next(h, done(0, 0, 1100, 100, 50), true, 2000).floor);
    p.heard(done(400, 400, 1100, 100, 100), true, 3000);
    assertEquals(0, p.extra);
    p.heard(done(0, 0, 1100, 100, 600), false, 5000);
    assertEquals("丢了 800，读回来 600：一次只升 512", 512, p.extra);
    assertEquals("先不丢了，空闲的照还", MemPlan.Ask.NO_CACHE, p.next(h, guest(1100, 300), true, 6000).floor);
    p.heard(done(100, 0, 1100, 200, 600), true, 7000);
    assertEquals(512 + 512, p.next(h, guest(1100, 300), true, 26_000).floor);
    p.heard(done(100, 0, 1100, 200, 600), true, 27_000);
    p.heard(done(0, 0, 1100, 200, 600), false, 90_000);
    assertEquals("没再出事，慢慢降回去", 448, p.extra);
    assertEquals("后台又很紧张：保命要紧", 128, p.next(host(900, -1, true), guest(1100, 300), true, 91_000).floor);
  }

  @Test public void killingAppsInTheGuestIsTheLastResort() {
    MemPlan p = new MemPlan();
    MemPlan.Host bad = host(800, -1, true);
    long now = 0;
    assertFalse(p.trim(bad, true, now));
    p.next(bad, guest(100, 100), true, now);
    p.heard(done(5, 0, 100, 100, 0), true, now);
    assertFalse("刚开始", p.trim(bad, true, now += 2000));
    assertFalse(p.trim(bad, true, now + 9999));
    assertTrue(p.trim(bad, true, now + 10_000));
    assertFalse("隔五分钟", p.trim(bad, true, now + 60_000));
    assertTrue(p.trim(bad, true, now + 10_000 + MemPlan.TRIM_MS));
    MemPlan q = new MemPlan();
    q.next(bad, guest(100, 100), true, 0);
    q.heard(done(5, 0, 100, 100, 0), true, 0);
    for (long t = 0; t < 600_000; t += 2000) assertFalse("前台从来不做", q.trim(host(800, -1, false), true, t));
    for (long t = 0; t < 600_000; t += 2000) assertFalse("没到桌面不做", q.trim(bad, false, t));
  }

  @Test public void theLogLine() {
    MemPlan.Guest g = MemPlan.Guest.parse(ANSWER);
    String s = MemPlan.say(host(1069, 5122, true), g, -1, 20, 512, 400, 320, 30, 128);
    assertEquals("手机可用 1069 交换区剩 5122 后台；虚拟机占 6133/6018；里面 空闲 90（占着手机的 70） 文件缓存 2540（映射着 800 压缩 120 脏 10） 匿名 1500 共享 0 内核 160；"
        + "20 秒还了 512（丢缓存 400） 用 320 毫秒 读回 30 底线 +128", s);
    assertTrue(s.length() < LogDigest.Mem.FLOW_EACH);
    assertEquals("手机可用 1069 交换区剩 ?；虚拟机占 500，还没回答", MemPlan.say(host(1069, -1, false), null, 500, 20, 0, 0, 0, 0, 0));
  }

  // ---- 重放 ----

  /**
   * 假手机加假虚拟机，2 秒一步。手机：可用 = 开始时的可用 − 虚拟机占的。虚拟机：别的内存 35 秒里长到 use MB，文件缓存头一分钟每秒读进 80 MB，
   * 后面每秒 10 MB；读进来的先用空着的（还掉的那些要手机重新给），满了就挤掉旧的；热的那一块（hot MB）低于它就会马上读回来。
   * 内核干活的速度按每秒 800 MB 乘上占的时间算。
   */
  private static final class Sim {
    final long ram, start, use, mapped = 700, hot;
    final boolean on;
    final MemPlan plan = new MemPlan();
    double anon = 300, cache, held = 400, refault;
    long low = Long.MAX_VALUE, given, dropped, asks, top;
    MemPlan.Ask doing;
    double did, lost;
    MemPlan.Guest g;

    Sim(long ram, long start, long use, long hot, boolean on) {
      this.ram = ram;
      this.start = start;
      this.use = use;
      this.hot = hot;
      this.on = on;
    }

    long avail() {
      return start - (long) held;
    }

    double free() {
      return ram - anon - cache;
    }

    double bfree() {
      return Math.max(0, held - anon - cache);
    }

    double unmapped() {
      return Math.max(0, cache - mapped);
    }

    MemPlan.Guest look() {
      MemPlan.Guest x = guest((long) unmapped(), (long) bfree());
      x.refault = (long) refault;
      x.given = (long) did;
      x.dropped = (long) lost;
      return x;
    }

    void step(int sec, boolean back) {
      anon = Math.min(use, anon + (use - 300) / 35.0 * 2);
      double in = sec < 60 ? 160 : 20;
      double miss = Math.max(0, Math.min(200, hot - unmapped()));
      if (cache > mapped + hot || dropped > 0) refault += miss;
      cache += in + miss;
      if (anon + cache > ram - 100) cache = ram - 100 - anon;
      held = Math.max(held, Math.min(ram, anon + cache));
      long now = sec * 1000L;
      if (on) {
        MemPlan.Host h = new MemPlan.Host(new MemGive.Phone(avail(), TOTAL, TH, false, back), -1);
        if (doing != null) {
          double can = 1600 * doing.duty / 100.0, x = Math.min(Math.min(can, doing.give - did), Math.max(0, bfree() - doing.keep));
          held -= x;
          did += x;
          double d = Math.min(Math.min(can - x, doing.give - did), Math.max(0, unmapped() - doing.floor));
          if (d > 0) {
            cache -= d;
            held -= d;
            did += d;
            lost += d;
          }
          given += (long) (x + Math.max(0, d));
          dropped += (long) Math.max(0, d);
          if (did >= doing.give - 1 || x + d < 1) {
            g = look();
            doing = null;
            plan.heard(g, true, now);
          }
        } else if (g == null || sec % 6 == 0) {
          did = lost = 0;
          g = look();
          plan.heard(g, false, now);
        }
        MemPlan.Ask a = plan.next(h, g, sec > 30, now);
        if (a != null) {
          doing = a;
          did = lost = 0;
          asks++;
        }
      }
      if (sec >= 20) low = Math.min(low, avail());
      top = Math.max(top, (long) held);
    }

    Sim run(int from, int to, boolean back) {
      for (int s = from; s < to; s += 2) step(s, back);
      return this;
    }

    @Override public String toString() {
      return String.format(java.util.Locale.ROOT, "占 %.0f（最多 %d） 手机可用 %d（最少 %d） 缓存 %.0f 别的 %.0f 空着占的 %.0f 还了 %d（丢缓存 %d） 读回 %.0f 要了 %d 次 底线 +%d", held, top, avail(), low, cache, anon, bfree(),
          given, dropped, refault, asks, plan.extra);
    }
  }

  /** v160 那次：给 6144，开始时手机可用约 7.2 GB。不还的话 120 秒占满，手机剩 1 GB（和日志的 6133、1069 对得上） */
  @Test public void replayOfV160() {
    Sim was = new Sim(6144, 7202, 1900, 300, false).run(0, 120, false), now = new Sim(6144, 7202, 1900, 300, true).run(0, 120, false);
    System.out.println("不还：" + was + "\n还：  " + now);
    assertTrue("" + was, was.held > 6000 && was.avail() < 1200);
    assertTrue("前台时手机一直没到「紧张」：" + now, now.low > MemGive.Gate.tight(host(0, 0, false).p));
    // 只在手机缺的时候要：回到目标线就停，剩下的缓存留着，所以占的会比「在用的加几百 MB」多
    assertTrue("手机回到了目标线：" + now, now.avail() >= MemPlan.goal(host(0, 0, false).p));
    assertTrue("比不还少占 1.5 GB 以上：" + now, was.held - now.held > 1500);
    assertTrue("没有读了丢、丢了读：" + now, now.refault < now.dropped / 4.0);
    now.run(120, 150, true);
    System.out.println("后台半分钟：" + now);
    assertTrue("切到后台半分钟：" + now, now.avail() > 3500);
  }

  /** 开机中就切到后台（v160 第一次在 85 秒被杀） */
  @Test public void replayInTheBackground() {
    Sim s = new Sim(6144, 7202, 1900, 300, true).run(0, 40, false).run(40, 120, true);
    System.out.println("40 秒切后台：" + s);
    assertTrue("" + s, s.low > MemGive.Gate.tight(host(0, 0, true).p) && s.avail() > 3300);
  }

  /** 手机一开始就只剩 4 GB（v157、v158），虚拟机在用的就有 2.6 GB：还到底线也不够，但不能来回折腾 */
  @Test public void replayOnAFullPhone() {
    Sim s = new Sim(6144, 4055, 1900, 700, true).run(0, 300, false);
    System.out.println("手机很满，热的比底线多：" + s);
    assertTrue("底线自己升上去：" + s, s.plan.extra > 0);
    assertTrue("不会一次升到顶：" + s, s.plan.extra <= 1024);
    long half = (long) s.refault;
    s.run(300, 600, false);
    System.out.println("再过五分钟：" + s);
    assertTrue("后五分钟读回来的比前五分钟少：" + s, s.refault - half < half);
    assertTrue("占的 = 在用的 + 映射着的 + 底线 + 几百 MB：" + s, s.held < 1900 + 700 + 512 + 1024 + 512);
  }

  /** 手机宽松：一点也不动，和 v161 一样 */
  @Test public void replayOnAnEmptyPhone() {
    Sim s = new Sim(4608, 11_000, 1900, 300, true).run(0, 300, false);
    assertEquals("" + s, 0, s.asks);
  }
}
