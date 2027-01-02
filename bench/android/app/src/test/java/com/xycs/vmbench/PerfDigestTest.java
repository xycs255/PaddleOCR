package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/** 摘要里的「桌面性能账」：厂商系统总有，一次采样一行，有上限，不挤掉别的 */
public class PerfDigestTest {
  private static final String TITLE = "==" + LogDigest.PERF_NAME + "==\n";

  private static String at(double t, String s) {
    return String.format(Locale.ROOT, "[%6.1f] %s", t, s);
  }

  /** 前六行是 v159 真机日志里 60 秒那次，后四行是 v160 起多的，数字照补丁 0149 的格式填 */
  static void report(List<String> l, int t, boolean v160) {
    l.add(at(t + .2, "cohost: profile ticks " + t + "s/15005ms cpus 8: idle 3851 kproc 4410 bkern 20186 guest 2184 hand 2742; added 738 cut 0; irqs_off 9073 ms 3600 max_us 149245; late 917 avg_us 172 max_us 99282; slept_ms 12628 in 18593; handed 137310 ms 9579 slow 9412; lost fn 0 page 0 proc 0; unknown 21"));
    l.add(at(t + .2, "cohost: profile procs system_server/838 k7630 g382, [kernel] k4410 g0 cpu 10.4+3.1s, gle.android.gms/3067 k1049 g142"));
    l.add(at(t + .2, "cohost: profile kernel user_ptl_lock 4608, page_vma_mapped_walk! 4181, cohost_shoot~@k 3633, os_map_memory~ 2082"));
    l.add(at(t + .2, "cohost: profile guest pages bootanimation:libz.so+0x12000 44"));
    l.add(at(t + .2, "cohost: profile guest files system_server:libart.so 119, main:? 92"));
    l.add(at(t + .2, "cohost: profile waits ptl contended 35686 rounds 107460 wait_ms 16620 max_us 358617; sync 325876 empty 8904 skipped 1523366 held_ms 5419 max_us 148702 ranges 364643 merged 69560 ptes walked 6691677 acted 2159506; flush 268185 pages 1873527 wide 43 shoot 230362 ms 20957 nested 113 all 7; uaccess faults 4331 again 0 sleeps 0 failed 19; idle timer 669 kept 2465 ipi 8398 io 1358 none 5703"));
    if (!v160) return;
    l.add(at(t + .2, "cohost: profile faults ref 100/1/1 anon 2000/3/4 zero 10/0/0 cow 30/1/1 file 50000/12/9000 mkwrite 7/1/1; host mmaps 123553; lazy 123531; around pages 123533 mmaps 123534"));
    l.add(at(t + .2, "cohost: profile locks map_fault 123471 held_ms 777 max_us 54321; init_mm 123473 held_ms 888 max_us 65432"));
    l.add(at(t + .2, "cohost: profile flushes young 123547 sent 123548; by com.vendor.home/31002 rounds 41 tables 328 all 1"));
    l.add(at(t + .2, "cohost: profile mem mb free 321 min 20 low 41 high 22 file 500 mapped 600 anon 700 shmem 800 locked 17 slab 1900 tables 1100; pages kswapd scan 123561 steal 123562 direct scan 123563 steal 5064 stalls 77; file refault 123565 major 123558 swap in 123559 out 123560; free blocks 4:31004"));
  }

  private static final String BOOTED = "init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1224)";

  private static List<String> log(boolean maker, double boot, boolean v160, int... reports) {
    List<String> l = new ArrayList<>();
    l.add("启动：mem=9216M ncpus=8");
    if (maker) l.add(at(.3, "vinit: rom plan lines=86"));
    int k = 0;
    for (int t = 1; t <= 300; t++) {
      l.add(at(t, "init: starting service 'svc" + (char) ('a' + t % 26) + "'..."));
      if (boot > 0 && t == (int) boot + 1) l.add(at(boot, BOOTED));
      if (k < reports.length && reports[k] == t) report(l, reports[k++], v160);
    }
    return l;
  }

  private static String digest(List<String> l) {
    return LogDigest.digest(l, "dev", VmEngine.ERR_LINE, 0, null, 0);
  }

  private static String part(String d) {
    int a = d.indexOf(TITLE);
    assertTrue("要有这一节：\n" + d, a >= 0);
    return d.substring(a + TITLE.length(), d.indexOf("\n==", a) + 1);
  }

  /** v160 那次 28 秒就到了桌面，「开机慢在哪」不出，锁、缺页的数全没带上 */
  @Test public void aFastBootStillHasTheAccount() {
    String d = digest(log(true, 28.4, true, 20, 30, 60, 120));
    assertFalse(d.contains(LogDigest.SLOW_TITLE));
    String[] l = part(d).split("\n");
    assertEquals(4, l.length);
    assertTrue(l[0], l[0].startsWith("（第 28.4 秒到桌面"));
    assertEquals("  60.2（15 秒里）核 程序 6% 内核 73% 换人 8% 空 11%；等锁 3.6万 次 16.6 秒 最长 358 ms；踢页 26.8万 次 187万 页 打断别的核 23.0万；"
        + "缺页 5.2万（文件 5.0万 匿名 2040）；内存 MB 空 321（低线 41） 匿名 700 文件 500 自己动手收 5064 页 停 77 次；"
        + "换人 13.7万 次 9.6 秒，慢的 9412；最忙 user_ptl_lock、page_vma_mapped_walk、cohost_shoot", l[2]);
  }

  /** 补丁 0225 的那一行：应用停着时搬堆用了多久，抄回去的页有多少是成块的 */
  @Test public void whatTheCollectorsDid() {
    List<String> l = log(true, 28, true, 60);
    l.add(at(301, "cohost: profile ticks 10s/10000ms cpus 8: idle 10 kproc 20 bkern 30 guest 40 hand 0"));
    l.add(at(301, "cohost: profile gc moves 12 pages 123554 ms 62 longest us 54329 ahead 11 late 0; copied pages 9000 blocks 40 large 30 singles 1000 unused 5"));
    assertTrue(part(digest(l)), part(digest(l)).contains("；回收搬堆 12 次 62 ms 开机以来最长 54 ms 抄回的页成块 90%\n"));
  }

  /** 老内核少几行：有什么写什么。不是厂商系统的没有这一节 */
  @Test public void whatIsNotThereIsLeftOut() {
    String s = part(digest(log(true, 28, false, 60)));
    assertTrue(s, s.contains("等锁 3.6万 次") && !s.contains("缺页") && !s.contains("内存 MB"));
    assertFalse(digest(log(false, 28, true, 60)).contains(TITLE));
    assertTrue(part(digest(log(true, 28, true))).contains("之后内核没有采样"));
    assertTrue(part(digest(log(true, 0, true))).contains("没到桌面，内核也没有采样"));
    s = part(digest(log(true, 0, true, 20, 30)));
    assertTrue(s, s.startsWith("（没到桌面，这是开机时的") && s.split("\n").length == 3);
    List<String> l = log(true, 28, true);
    l.add(at(301, "cohost: profile ticks what"));
    l.add(at(301, "cohost: profile waits ptl contended x"));
    assertTrue(part(digest(l)).contains("之后内核没有采样"));
  }

  /** 开了很久：开头几次和最后的都在，不超过上限；别的节一个不少 */
  @Test public void theAccountHasALimitAndCostsNothingElse() {
    int[] many = new int[29];
    for (int i = 0; i < many.length; i++) many[i] = 10 * (i + 1);
    String with = digest(log(true, 15, true, many)), s = part(with);
    assertTrue(s.length() + "", s.length() <= LogDigest.Perf.MAX && s.length() > LogDigest.Perf.MAX * 2 / 3);
    assertTrue(s, s.contains("\n  20.2（") && s.contains("\n  50.2（") && s.contains("\n 290.2（") && s.contains("（中间略 "));
    String without = digest(log(false, 15, true, many));
    assertTrue(without.length() + " " + with.length(), with.length() <= without.length() + s.length() + TITLE.length() + 200);
    for (String t : without.split("\n")) if (t.startsWith("==")) assertTrue(t, with.contains(t.replaceAll("[0-9]+ 行.*", "")));
  }
}
