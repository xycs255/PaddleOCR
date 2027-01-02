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

  @Test public void theLongerLine() {
    MemCap.Size z = new MemCap.Size(1792, 64, 768, MemPlan.Ask.NO_CACHE, 2, 30);
    assertEquals("v2 seq=7 give=0 keep=832 floor=1048576 order=2 duty=30 hold=1792 squeeze=64 want=768 end=7\n", MemPlan.Ask.line(7, null, z));
    assertEquals("要内存的那一份说了算，空闲的至少留够", "v2 seq=8 give=300 keep=832 floor=256 order=4 duty=50 hold=1792 squeeze=64 want=768 end=8\n",
        MemPlan.Ask.line(8, new MemPlan.Ask(300, 128, 256, 4, 50, ""), z));
    assertEquals(MemPlan.Ask.line(9, null), MemPlan.Ask.line(9, null, null));
    assertTrue(MemPlan.Ask.line(Integer.MAX_VALUE, new MemPlan.Ask(99999, 99999, MemPlan.Ask.NO_CACHE, 4, 90, ""), new MemCap.Size(99999, 999, 9999, 1, 4, 90)).length() < 192);
    assertEquals(-1, MemPlan.Guest.parse(ANSWER).hold);
    MemPlan.Guest g = MemPlan.Guest.parse(ANSWER.replace(" why=", " " + SIZED + " why="));
    assertEquals(1792, g.hold);
    assertEquals(900, g.htaken);
    assertEquals(812, g.squeezed);
    assertEquals(40, g.swapin);
    for (String k : MemPlan.Guest.SIZE_KEYS.split(" ")) assertTrue(k, (" " + SIZED).contains(" " + k + "="));
  }

  /** 带 um_mem_hold= 的内核在 why= 前面多写的（memflow_test.c 里也是这一段） */
  static final String SIZED = "hold=1792 aim=1800 htaken=900 squeezed=812 sqms=4100 swapped=700 swapout=2900 swapin=40 yields=3 hot=1 valve=2 gpu=500";

  /** 开着丢缓存，而且已经看过两眼、没有在读回（隔 8 秒，和 MemFlow 问的间隔一样）。之后从 now = 0 开始 */
  private static MemPlan quiet(MemPlan.Guest g) {
    MemPlan p = new MemPlan();
    p.cache = true;
    p.heard(g, false, -8000);
    p.heard(g, false, 0);
    return p;
  }

  @Test public void whereItStarts() {
    assertEquals(2832, MemPlan.goal(host(0, 0, false).p));
    assertEquals(3776, MemPlan.goal(host(0, 0, true).p));
    assertNull("宽松时什么也不做", new MemPlan().next(host(8000, 9000, false), guest(1500, 900), 0));
    assertNull("不缺，空着的也不多", new MemPlan().next(host(3000, 9000, false), guest(1500, 200), 0));
    MemPlan.Ask a = new MemPlan().next(host(3000, 9000, false), guest(1500, 900), 0);
    assertEquals("不缺：顺手还空闲的，缓存不动", MemPlan.Ask.NO_CACHE, a.floor);
    assertEquals(512, a.give);
    a = new MemPlan().next(host(2532, 9000, false), guest(3000, 900), 0);
    assertEquals("缺多少要多少", 300, a.give);
    assertEquals(256, a.keep);
    assertEquals(15, a.duty);
    a = new MemPlan().next(host(2532, 9000, false), guest(3000, 400), 0);
    assertEquals("有多少要多少", 144, a.give);
    a = new MemPlan().next(host(2532, 9000, true), guest(3000, 2000), 0);
    assertEquals(1024, a.give);
    assertEquals(50, a.duty);
    assertEquals(40, new MemPlan().next(host(900, 9000, false), guest(3000, 900), 0).duty);
    // 开关默认关：多紧张也不丢缓存，没有空闲的就不要
    for (long avail : new long[] {2500, 1500, 900, 300}) {
      for (boolean back : new boolean[] {false, true}) {
        MemPlan p = quiet(guest(3000, 900));
        p.cache = false;
        assertEquals(MemPlan.Ask.NO_CACHE, p.next(host(avail, 9000, back), guest(3000, 900), 30_000).floor);
        assertNull(new MemPlan().next(host(avail, 9000, back), guest(3000, 128), 0));
      }
    }
  }

  /** 丢缓存：前台只在「紧张」或者手机真在压内存时；后台多一点，可是刚切过去和离得还远时不丢 */
  @Test public void whenTheCacheMayGo() {
    MemPlan.Guest g = guest(3000, 180);
    assertNull("1888–2832 之间没在压：不丢", quiet(g).next(host(2000, 9000, false), g, 0));
    MemPlan.Ask a = quiet(g).next(host(1800, 9000, false), g, 0);
    assertEquals("第一块只有 128", 3000 - 128, a.floor);
    assertEquals(128, a.give);
    MemPlan p = quiet(g);
    assertNull(p.next(host(2100, 6400, false), g, 0));
    assertEquals("手机真在压", 3000 - 128, p.next(host(2000, 6000, false), g, 2000).floor);
    assertNull("前台底线 1.5 GB", quiet(guest(1540, 200)).next(host(1500, 9000, false), guest(1540, 200), 0));
    assertEquals(1536, quiet(guest(1636, 200)).next(host(1500, 9000, false), guest(1636, 200), 0).floor);
    // 后台
    p = quiet(g);
    assertNull("3500 不紧张：缓存留着，回来还要用", p.next(host(3500, 9000, true), g, 0));
    for (long t = 8000; t <= 40_000; t += 8000) {
      p.heard(g, false, t);
      assertNull(p.next(host(3500, 9000, true), g, t));
    }
    p = quiet(g);
    assertNull("刚切过去", p.next(host(2500, 9000, true), g, 0));
    p.heard(g, false, 10_000);
    assertNull(p.next(host(2500, 9000, true), g, 19_000));
    p.heard(g, false, 20_000);
    assertEquals(3000 - 128, p.next(host(2500, 9000, true), g, 20_000).floor);
    assertEquals("已经紧张就不等", 3000 - 128, quiet(g).next(host(1800, 9000, true), g, 0).floor);
    assertEquals(1024, MemPlan.base(host(2500, 0, true).p));
    assertEquals(512, MemPlan.base(host(1800, 0, true).p));
    a = quiet(g).next(host(900, 9000, true), g, 0);
    assertEquals("后台又很紧张：保命要紧", 3000 - 1024, a.floor);
    assertEquals(1024, a.give);
    assertEquals(256, quiet(guest(700, 200)).next(host(900, 9000, true), guest(700, 200), 0).floor);
  }

  /** 虚拟机自己正在读回，或者还不知道：不丢，只还空闲的（v160 第二次 60–120 秒） */
  @Test public void notWhileTheGuestReadsItsCacheAgain() {
    MemPlan.Host h = host(1500, -1, false);
    MemPlan p = new MemPlan();
    p.cache = true;
    MemPlan.Guest g = guest(3000, 400);
    g.ram = 6144;
    g.free = 1000;
    assertEquals("还没看过两眼", MemPlan.Ask.NO_CACHE, p.next(h, g, 0).floor);
    p.lost();
    long t = 0;
    for (; t < 60_000; t += 8000) {
      p.heard(g, false, t);
      if (t > 0) assertEquals("每秒读回 35 MB", MemPlan.Ask.NO_CACHE, p.next(h, g, t).floor);
      p.lost();
      g.refault += 280;
    }
    p.heard(g, false, t);
    assertEquals(MemPlan.Ask.NO_CACHE, p.next(h, g, t).floor);
    p.lost();
    p.heard(g, false, t + 8000);
    p.heard(g, false, t + 16_000);
    assertEquals("刚停下来，再等等", MemPlan.Ask.NO_CACHE, p.next(h, g, t + 17_000).floor);
    p.lost();
    p.heard(g, false, t + 24_000);
    p.heard(g, false, t + 32_000);
    assertEquals(3000 - 128, p.next(h, g, t + 32_000).floor);
    // 每秒 2 MB：空闲的还多就不算，已经到水位就算
    for (long free : new long[] {1000, 300}) {
      p = new MemPlan();
      p.cache = true;
      g.free = free;
      p.heard(g, false, 0);
      g.refault += 16;
      p.heard(g, false, 8000);
      assertEquals(free > 500 ? 3000 - 128 : MemPlan.Ask.NO_CACHE, p.next(h, g, 8000).floor);
    }
    // 回答太旧：不知道现在怎样
    assertEquals(MemPlan.Ask.NO_CACHE, quiet(g).next(h, g, 20_000).floor);
  }

  /** 一小块一小块地丢：丢完看十秒，没怎么读回来才丢下一块；在后台下一块翻倍 */
  @Test public void oneSmallPieceAndThenALook() {
    pieces(true, 128, 256, 512, 512);
    pieces(false, 128, 256, 256, 256);  // 在前台再顺利也不加了：一次清几百 MB，画面会顿一下
  }

  private static void pieces(boolean back, long... pieces) {
    MemPlan.Host h = host(1500, -1, back);
    long cache = 4000, all = 0, t = 0, spare = back ? 128 : 256;
    MemPlan p = quiet(guest(cache, spare));
    for (long want : pieces) {
      MemPlan.Guest g = guest(cache, spare);
      g.allDropped = all;
      MemPlan.Ask a = p.next(h, g, t);
      assertEquals(cache - want, a.floor);
      assertEquals(want, a.give);
      p.heard(done(want, want, cache -= want, spare, 0, all += want), true, t += 2000);
      g = done(0, 0, cache, spare, 0, all);
      assertNull("刚丢过", p.next(h, g, t));
      p.heard(g, false, t += 8000);
      assertNull("还没看够", p.next(h, g, t));
      p.heard(g, false, t += 8000);
    }
  }

  /** v159：可用还有 3–4 GB，交换区已经在掉了。只算一次，而且只还空闲的 */
  @Test public void swappingCountsAsShort() {
    MemPlan.Guest g = guest(3000, 1500);
    MemPlan p = quiet(g);
    p.next(host(9000, 6400, false), g, 0);
    assertEquals("一点点不算缺：只是顺手", "顺手还空闲的", p.next(host(3300, 6300, false), g, 2000).why);
    p.lost();
    p = quiet(g);
    assertNull(p.next(host(9000, 6400, false), g, 0));
    MemPlan.Ask a = p.next(host(3300, 6000, false), g, 4000);
    assertEquals(400, a.give);
    assertEquals("在目标线上面：缓存不动", MemPlan.Ask.NO_CACHE, a.floor);
    p.heard(done(400, 0, 3000, 1100, 0, 0), true, 6000);
    for (long t = 6000; t < 12_000; t += 2000) {
      a = p.next(host(3350, 6000, false), guest(3000, 300), t);
      assertNull("同一次压的不能一要再要", a);
      assertEquals(0, p.squeezed);
    }
    MemPlan.Guest full = guest(3000, 100);
    p = quiet(full);
    assertNull(p.next(host(4200, 6400, false), full, 0));
    assertNull(p.next(host(4200, 6100, false), full, 2000));
    assertEquals("高出目标线一大截：压的是别的 App 不用的", 0, p.squeezed);
    p = quiet(g);
    p.next(host(9000, 6400, false), g, 0);
    p.next(host(3300, 6000, false), g, 20_000);
    assertEquals("隔了很久的不算", 0, p.squeezed);
  }

  @Test public void oneAtATimeUnlessItGetsWorse() {
    MemPlan p = new MemPlan();
    MemPlan.Guest g = guest(1500, 900);
    assertNotNull(p.next(host(2500, -1, false), g, 0));
    assertNull(p.next(host(2400, -1, false), g, 2000));
    assertNotNull("切到后台了，不等", p.next(host(2400, -1, true), g, 4000));
    assertNull(p.next(host(2400, -1, true), g, 6000));
    assertNotNull("很紧张了，不等", p.next(host(900, -1, true), g, 8000));
    p.lost();
    assertNull("没等到的：先问一声，手上的数是旧的", p.next(host(900, -1, true), g, 40_000));
    p.heard(g, false, 41_000);
    assertNotNull(p.next(host(900, -1, true), g, 41_000));
  }

  private static MemPlan.Guest done(long given, long dropped, long cache, long bfree, long refault, long all) {
    MemPlan.Guest g = guest(cache, bfree);
    g.given = given;
    g.dropped = dropped;
    g.refault = refault;
    g.allDropped = all;
    return g;
  }

  private static MemPlan.Guest none(long cache, long bfree) {
    return done(5, 0, cache, bfree, 0, 0);
  }

  @Test public void nothingComesWaitsLongerEachTime() {
    MemPlan p = new MemPlan();
    MemPlan.Host h = host(2300, -1, false);
    long now = 0;
    for (long wait : new long[] {10_000, 20_000, 40_000, 80_000, 160_000, 160_000}) {
      assertNotNull(p.next(h, guest(500, 380), now));
      MemPlan.Guest g = none(500, 380);
      p.heard(g, true, now);
      assertNull(p.next(h, g, now + wait - 1));
      assertNull("只还空闲的时候，缓存长了不算", p.next(h, guest(2500, 380), now + wait - 1));
      now += wait;
    }
    // 中间虚拟机里又多出一些空闲的：不等
    assertNotNull(p.next(h, guest(500, 380), now));
    p.heard(none(500, 380), true, now);
    assertNull(p.next(h, guest(500, 480), now + 2000));
    assertNotNull(p.next(h, guest(500, 510), now + 4000));
    // 不缺、只是顺手的，还不掉也一样歇着
    p = new MemPlan();
    h = host(3500, -1, false);
    assertNotNull(p.next(h, guest(500, 900), 0));
    p.heard(none(500, 900), true, 0);
    assertNull(p.next(h, guest(500, 900), 9000));
    assertNotNull(p.next(h, guest(500, 900), 10_000));
  }

  /** 小洞只用于紧接着的那一次；下回还从 64 KB 开始。一页一个洞只有后台很紧张时才用 */
  @Test public void smallerHolesOnlyForTheVeryNextTry() {
    MemPlan p = new MemPlan();
    MemPlan.Host h = host(900, -1, false);
    MemPlan.Guest g = none(0, 900);
    long t = 0;
    for (int i = 0; i < 3; i++) {
      assertEquals(4, p.next(h, g, t).order);
      p.heard(g, true, t);
      assertEquals(2, p.next(h, g, t += 2000).order);
      p.heard(g, true, t);
      assertNull("前台不再小了：歇着", p.next(h, g, t += 2000));
      t += 200_000;
    }
    p = new MemPlan();
    assertEquals(4, p.next(h, g, 0).order);
    p.heard(g, true, 0);
    assertEquals(2, p.next(h, g, 2000).order);
    p.heard(done(200, 0, 0, 700, 0, 0), true, 2000);
    assertEquals("成功了：回到大块", 4, p.next(h, g, 4000).order);
    p = new MemPlan();
    h = host(900, -1, true);
    for (int want : new int[] {4, 2, 0}) {
      assertEquals(want, p.next(h, g, 0).order);
      p.heard(g, true, 0);
    }
    assertNull(p.next(h, g, 2000));
    p = new MemPlan();
    for (int want : new int[] {4, 2}) {
      assertEquals(want, p.next(host(2000, -1, true), g, 0).order);
      p.heard(g, true, 0);
    }
    assertNull("后台只是缺一点", p.next(host(2000, -1, true), g, 2000));
  }

  /** 读回来 14% 以上就不值得。看的是累计的数：超时、被换掉的那次丢的也算，丢的过程中读回来的也算 */
  @Test public void whenDroppingIsNotWorthIt() {
    assertTrue(MemPlan.worth(100, 0));
    assertTrue(MemPlan.worth(100, 14));
    assertFalse(MemPlan.worth(100, 15));
    MemPlan.Host h = host(1500, -1, false);
    MemPlan p = quiet(guest(4000, 256));
    p.next(h, guest(4000, 256), 0);
    p.heard(done(120, 120, 3880, 256, 5, 120), true, 2000);
    assertEquals("才读回来一点", 0, p.extra);
    p.heard(done(0, 0, 3880, 256, 40, 120), false, 10_000);
    assertEquals(128, p.extra);
    MemPlan.Guest g = done(0, 0, 3880, 456, 40, 120);
    p.heard(g, false, 18_000);
    p.heard(g, false, 26_000);
    assertEquals("先不丢了，空闲的照还", MemPlan.Ask.NO_CACHE, p.next(h, g, 26_000).floor);
    p.lost();
    p.heard(g, false, 34_000);
    assertEquals("又从小块开始", 3880 - 128, p.next(h, g, 34_000).floor);
    p.lost();
    p.heard(g, false, 90_000);
    assertEquals("没再出事，慢慢降回去", 64, p.extra);

    // 一次做了三十秒没做完：回答里 dropped 是 0，丢的只在累计里
    p = quiet(guest(4000, 256));
    p.next(h, guest(4000, 256), 0);
    p.lost();
    p.heard(done(0, 0, 3700, 256, 280, 300), false, 32_000);
    assertEquals(280, p.extra);
    // 底线真的升了：离底线近的不再丢
    p = quiet(guest(1800, 256));
    p.next(h, guest(1800, 256), 0);
    p.lost();
    p.heard(done(0, 0, 1800, 256, 280, 300), false, 32_000);
    for (long t = 40_000; t < 64_000; t += 8000) p.heard(done(0, 0, 1800, 256, 280, 300), false, t);
    assertNull(p.next(h, done(0, 0, 1800, 256, 280, 300), 56_000));
  }

  @Test public void killingAppsInTheGuestIsTheLastResort() {
    MemPlan p = new MemPlan();
    MemPlan.Host bad = host(800, -1, true);
    long now = 0;
    assertFalse(p.trim(bad, true, now));
    assertNull("没什么可还的", p.next(bad, guest(100, 100), now));
    assertFalse("刚开始", p.trim(bad, true, now += 2000));
    assertFalse(p.trim(bad, true, now + 9999));
    assertTrue(p.trim(bad, true, now + 10_000));
    assertFalse("隔五分钟", p.trim(bad, true, now + 60_000));
    assertTrue(p.trim(bad, true, now + 10_000 + MemPlan.TRIM_MS));
    MemPlan q = new MemPlan();
    q.next(bad, guest(100, 100), 0);
    for (long t = 0; t < 600_000; t += 2000) assertFalse("前台从来不做", q.trim(host(800, -1, false), true, t));
    for (long t = 0; t < 600_000; t += 2000) assertFalse("没到桌面不做", q.trim(bad, false, t));
    q = new MemPlan();
    assertNotNull(q.next(bad, guest(100, 900), 0));
    for (long t = 0; t < 60_000; t += 2000) assertFalse("还有可还的", q.trim(bad, true, t));
  }

  @Test public void theLogLine() {
    MemPlan.Guest g = MemPlan.Guest.parse(ANSWER);
    String s = MemPlan.say(host(1069, 5122, true), g, -1, 6, 20, 512, 400, 320, 30, 128);
    assertEquals("手机可用 1069 交换区剩 5122 后台；虚拟机占 6133/6018（6 秒前）；里面 空闲 90（占着手机的 70） 文件缓存 2540（映射着 800 压缩 120 脏 10） 匿名 1500 共享 0 内核 160；"
        + "20 秒还了 512（丢缓存 400） 用 320 毫秒 读回 30 底线 +128", s);
    assertTrue(s.length() < LogDigest.Mem.FLOW_EACH);
    assertEquals("手机可用 1069 交换区剩 ?；虚拟机占 500，还没回答", MemPlan.say(host(1069, -1, false), null, 500, 0, 20, 0, 0, 0, 0, 0));
    s = MemPlan.say(host(1069, -1, false), g, -1, 45, 20, 0, 0, 0, 0, 0);
    assertTrue(s, s.contains("；内核 45 秒没给新数，旧的是：虚拟机占 6133/6018；里面 "));
  }

  // ---- 重放 ----

  /**
   * 假手机加假虚拟机，2 秒一步。手机：可用 = 开始时的可用 − 虚拟机占的。虚拟机：别的内存 35 秒里长到 use MB，60 到 90 秒再长 late MB（开机广播拉起一堆应用）；
   * 文件缓存头一分钟每秒读进 80 MB，后面每秒 10 MB；读进来的先用空着的（还掉的那些要手机重新给），满了就挤掉旧的；没映射的里头常读的那一块（hot MB）
   * 有过以后，低于它就会马上读回来，不管是谁丢的。内核干活的速度按每秒 800 MB 乘上占的时间算。
   */
  private static final class Sim {
    final long ram, start, use, late, mapped = 1000, hot;
    final MemPlan plan = new MemPlan();
    final boolean on;
    double anon = 300, cache, held = 400, refault;
    long low = Long.MAX_VALUE, given, dropped, asks, top;
    /** 虚拟机已经连着读回了几秒；这样十秒以后还来丢缓存的次数 */
    int reads, rude;
    MemPlan.Ask doing;
    double did, lost;
    MemPlan.Guest g;
    boolean warm;

    /** how：0 = 不还，1 = 只还空闲的（默认），2 = 也丢缓存 */
    Sim(long ram, long start, long use, long late, long hot, int how) {
      this.ram = ram;
      this.start = start;
      this.use = use;
      this.late = late;
      this.hot = hot;
      on = how > 0;
      plan.cache = how > 1;
    }

    long avail() {
      return start - (long) held;
    }

    double bfree() {
      return Math.max(0, held - anon - cache);
    }

    double unmapped() {
      return Math.max(0, cache - mapped);
    }

    MemPlan.Guest look() {
      MemPlan.Guest x = guest((long) unmapped(), (long) bfree());
      x.ram = ram;
      x.free = (long) (ram - anon - cache);
      x.refault = (long) refault;
      x.given = (long) did;
      x.dropped = (long) lost;
      x.allDropped = dropped;
      return x;
    }

    void step(int sec, boolean back) {
      anon = Math.max(anon, sec < 60 ? Math.min(use, anon + (use - 300) / 35.0 * 2) : use + late * Math.min(1, (sec - 60) / 30.0));
      double in = sec < 60 ? 160 : 20;
      warm |= unmapped() >= hot;
      double miss = warm ? Math.max(0, Math.min(200, hot - unmapped())) : 0;
      refault += miss;
      reads = miss > 0 ? reads + 2 : 0;
      cache += in + miss;
      if (anon + cache > ram - 200) cache = ram - 200 - anon;
      held = Math.max(held, Math.min(ram, anon + cache));
      long now = sec * 1000L;
      if (on) {
        if (doing != null) {
          double can = 1600 * doing.duty / 100.0, x = Math.min(Math.min(can, doing.give - did), Math.max(0, bfree() - doing.keep));
          double d = Math.max(0, Math.min(Math.min(can - x, doing.give - did - x), unmapped() - doing.floor));
          cache -= d;
          held -= x + d;
          did += x + d;
          lost += d;
          given += (long) (x + d);
          dropped += (long) d;
          if (did >= doing.give - 1 || x + d < 1) {
            g = look();
            doing = null;
            plan.heard(g, true, now);
          }
        } else if (g == null || sec % 8 == 0) {
          did = lost = 0;
          g = look();
          plan.heard(g, false, now);
        }
        MemPlan.Ask a = plan.next(new MemPlan.Host(new MemGive.Phone(avail(), TOTAL, TH, false, back), -1), g, now);
        if (a != null) {
          doing = a;
          did = lost = 0;
          asks++;
          if (reads > 10 && a.floor != MemPlan.Ask.NO_CACHE) rude++;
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

  /** v160 第一次：给 6144，开始时手机可用约 7.2 GB。不还的话 120 秒占满，手机剩 1 GB（和日志的 6133、1069 对得上） */
  @Test public void replayOfV160() {
    Sim was = new Sim(6144, 7202, 1900, 0, 300, 0).run(0, 120, false), now = new Sim(6144, 7202, 1900, 0, 300, 2).run(0, 120, false),
        safe = new Sim(6144, 7202, 1900, 0, 300, 1).run(0, 120, false);
    System.out.println("不还：" + was + "\n也丢缓存：  " + now + "\n只还空闲：  " + safe);
    assertTrue("" + was, was.held > 6000 - 200 && was.avail() < 1400);
    assertEquals("默认不丢缓存：" + safe, 0, safe.dropped);
    assertTrue("比不还少占：" + now, was.held - now.held > 300);
    assertEquals("没有读回：" + now, 0, now.refault, 0);
    now.run(120, 240, true);
    System.out.println("后台两分钟：" + now);
    assertTrue("切到后台两分钟：" + now, now.avail() > 2700);
  }

  /** v160 第二次：给 4608，60 秒后应用一下子多出 1 GB（开始时的可用按 60 秒那行倒推：1874 + 4382），没映射的里头常读的有 1 GB 以上。虚拟机自己就在来回读，不能再添乱 */
  @Test public void replayOfTheSecondV160() {
    for (long hot : new long[] {1000, 1400}) {
      for (long ram : new long[] {4608, 6144}) {
        Sim was = new Sim(ram, 6256, 1500, 1000, hot, 0).run(0, 180, false), now = new Sim(ram, 6256, 1500, 1000, hot, 2).run(0, 180, false);
        System.out.println("常读的 " + hot + "，不还：" + was + "\n                还：  " + now);
        if (ram == 4608) assertTrue("和日志一样，一分钟读回很多：" + was, was.refault > 1500);
        assertTrue("读回来的不比不还时多：" + now, now.refault <= was.refault + 64);
        if (ram == 4608) assertTrue("自己在读回时不丢，以前也只丢到底线：" + now, now.rude == 0 && now.dropped < 700);
        assertTrue(now.toString(), now.unmapped() >= Math.min(hot, was.unmapped()) - 64);
      }
    }
  }

  /** 开机中就切到后台（v160 第一次在 85 秒被杀） */
  @Test public void replayInTheBackground() {
    Sim s = new Sim(6144, 7202, 1900, 0, 300, 2).run(0, 40, false).run(40, 160, true);
    System.out.println("40 秒切后台：" + s);
    assertTrue("" + s, s.low > MemGive.Gate.urgent(host(0, 0, true).p) && s.avail() > 2700);
  }

  /** 手机一开始就只剩 4 GB（v157、v158），虚拟机在用的就有 2.9 GB，常读的比底线还多：还到底线也不够，但不能来回折腾 */
  @Test public void replayOnAFullPhone() {
    Sim s = new Sim(6144, 4055, 1900, 0, 2000, 2).run(0, 300, false);
    System.out.println("手机很满，常读的比底线多：" + s);
    assertTrue("底线自己升上去：" + s, s.plan.extra > 0);
    long half = (long) s.refault;
    s.run(300, 600, false);
    System.out.println("再过五分钟：" + s);
    assertTrue("读回来的一直不多：" + s, s.refault - half < 1000 && half < 1000);
  }

  /** 手机宽松：一点也不动，和 v161 一样 */
  @Test public void replayOnAnEmptyPhone() {
    Sim s = new Sim(4608, 11_000, 1900, 0, 300, 2).run(0, 300, false);
    assertEquals("" + s, 0, s.asks);
  }
}
