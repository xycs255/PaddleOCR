package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/** 摘要里的「开机慢在哪」：什么时候有、里面有什么、字数有上限、别的段再多也不会被切掉 */
public class SlowBootDigestTest {
  private static String at(double t, String s) {
    return String.format(Locale.ROOT, "[%6.1f] %s", t, s);
  }

  /** end 秒的日志，每 10 秒一行采样、每 60 秒一次心跳；boot < 0 = 没开完 */
  private static List<String> log(double boot, int end) {
    List<String> l = new ArrayList<>();
    l.add("运行模式：同址模式（cohost=all），8 核");
    l.add("启动：mem=9216M ncpus=8");
    boolean done = boot < 0;
    for (int t = 0; t <= end; t++) {
      if (!done && t >= boot) {
        l.add(at(boot, "init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1224)"));
        done = true;
      }
      l.add(at(t, "init: starting service 'svc" + (char) ('a' + t % 26) + "'..."));
      if (t > 0 && t % 10 == 0) l.add(at(t, "cohost: profile " + t + "s watchdog BUG: cpu0 el0 91% wait 3%"));
      if (t > 0 && t % 60 == 0) l.add(at(t, "cohost: heartbeat " + t + "s switches 130089 syscalls 752629" + String.join("", Collections.nCopies(8, " | cpu0 18941/20435 ticks 13028")) + " END"));
    }
    return l;
  }

  private static List<String> scans(int n) {
    List<String> l = new ArrayList<>();
    for (int i = 1; i <= n; i++) l.add("host " + 20 * i + "  全部进程 " + String.join("", Collections.nCopies(60, "字数字数")) + "\n    1) 18941 第" + i + "次");
    return l;
  }

  private static String digest(List<String> l, int reserve, List<String> scans) {
    return LogDigest.digest(l, "dev", VmEngine.ERR_LINE, reserve, scans, 0);
  }

  private static String slow(String d) {
    int a = d.indexOf(LogDigest.SLOW_TITLE);
    assertTrue("要有这一节：\n" + d, a >= 0);
    return d.substring(a, d.indexOf("\n==", a) + 1);
  }

  @Test public void aSlowBootShowsWhereTheTimeWent() {
    String d = digest(log(171.7, 300), 0, scans(3));
    String s = slow(d);
    assertTrue(s, s.contains("sys.boot_completed=1 在第 171.7 秒"));
    for (int i = 1; i <= 3; i++) assertTrue(s, s.contains("第" + i + "次"));
    // 心跳整行都在（别处一行只留 240 字）；开完机以后的也收：可能还慢
    assertTrue(s, s.contains("[ 180.0] cohost: heartbeat 180s") && s.contains("ticks 13028 END") && s.contains("heartbeat 300s"));
    assertTrue(s, s.contains("内核采样（cohost: profile），共 30 次") && s.contains("[  10.0] cohost: profile 10s") && s.contains("profile 300s"));
    // 采样行里的字样不当成崩溃 / 出错，也不在「最后 120 行」里再放一遍
    String rest = d.replace(s, "");
    assertFalse(rest, rest.contains("cohost: profile"));
    assertTrue("在启动信息后面、里程碑前面", d.indexOf("==启动信息==") < d.indexOf(LogDigest.SLOW_TITLE) && d.indexOf(LogDigest.SLOW_TITLE) < d.indexOf("==里程碑=="));
    // 只有这一节带扫描；没有扫描、没有采样时说没有
    String none = slow(digest(Arrays.asList(at(1, "a"), at(120, "init: x (sys.boot_completed=1) y")), 0, null));
    assertTrue(none, none.contains("共扫了 0 次：没有记录") && none.contains("共 0 次（内核没有这个功能或没打开）"));
  }

  /** v160 起内核多打几行采样，一次报告十几行：都算这一次的，行里的字样照样不当崩溃 */
  @Test public void moreProfileLinesStayInOneReport() {
    List<String> l = log(-1, 100);
    l.add(at(105, "cohost: profile ticks 100s/15008ms cpus 8: idle 3870"));
    for (int i = 0; i < 13; i++) l.add(at(105.1, "cohost: profile line" + i + " fails 3 stack died 7 system_server"));
    String d = digest(l, 0, null), s = slow(d);
    assertTrue(s, s.contains("cohost: profile ticks 100s/15008ms"));
    for (int i = 0; i < 13; i++) assertTrue(s, s.contains("  profile line" + i + " fails"));
    assertFalse(s, s.contains("（还有"));
    assertFalse(d, d.replace(s, "").contains("profile line"));
  }

  /** 建不出线程：应用跟着成批地崩，原因要在崩溃线索里，不能被折叠的崩溃挤掉 */
  @Test public void noHostThreadIsAClue() {
    List<String> l = new ArrayList<>();
    l.add(at(35, "init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1224)"));
    l.add(at(47.5, "cohost: no host thread for a new thread of pid 3882 (binder:3407_5): -11"));
    String[] v160 = {"cohost: clone report: no entry stack", "cohost: a clone of pid 838 (system_server) fails: no guest memory for an entry stack",
        "cohost: guest: free 6988 kB, in runs of 64 kB 0, of 32 kB 96, file cache 500000 kB; pools entry 0 (lowest 0) tls 3 (lowest 0) of 256; stacks allocs 9000 retries 40 fails 3; 1700 threads",
        "cohost: host: 6100 threads in all (mod 65536), 12 in this process, nproc limit 57311 (-1: not known)"};
    for (String s : v160) l.add(at(47.5, s));
    for (int i = 0; i < 300; i++) l.add(at(48 + i / 100.0, "init: Untracked pid " + (4000 + i) + " died x" + (char) ('a' + i % 26)));
    String d = digest(l, 0, null), c = d.substring(d.indexOf("==崩溃线索=="));
    c = c.substring(0, c.indexOf("\n==", 5));
    assertTrue(c, c.contains("> ") && c.contains("no host thread for a new thread of pid 3882") && c.contains("free 6988 kB, in runs of 64 kB 0"));
    for (String s : v160) assertEquals(s, 2, LogDigest.crashLevel(s));
    assertEquals("开机时照例打的一行不算", 0, LogDigest.crashLevel("cohost: host limits: nproc 57311, sigpending 57311, nofile 32768"));
  }

  /** 撞上映射上限时各类映射占多少：开得不慢、又崩了一大片的那次也要整行都在 */
  @Test public void mappingCountsAreAlwaysListed() {
    List<String> l = new ArrayList<>(), maps = new ArrayList<>();
    l.add(at(35, "init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1224)"));
    for (int i = 0; i < 30; i++) l.add(at(36, "cohost: pid " + (700 + i) + " (a.long.name.x" + (char) ('a' + i) + ") runs co-hosted in host pid " + (7000 + i)));
    for (int i = 0; i < 3; i++) {
      maps.add(at(41 + i, "cohost: maps: host pid " + (7561 + i) + " (system_server) has 65530, and the host refused one more: java 41234/99999 native 5123/67890 anon 3123/54321 file 9876/123456 device 123/9876 none 1234/5678 kernel 4817/262144; ms 187 err 0"));
      l.add(maps.get(i));
    }
    for (int i = 0; i < 9000; i++) l.add(at(44 + i / 100.0, i % 7 == 0 ? "init: Service 'svc" + (char) ('a' + i % 26) + (char) ('a' + i / 26 % 26) + "' (pid " + i + ") received signal 6" : "w" + (char) ('a' + i % 26) + (char) ('a' + i / 26 % 26) + (char) ('a' + i / 676) + " some line that is all different"));
    for (int reserve : new int[] {0, 16000}) {
      String d = LogDigest.fit(digest(l, reserve, null));
      assertFalse(d.contains(LogDigest.SLOW_TITLE));
      int a = d.indexOf("==同址统计==");
      assertTrue(d, a > 0 && d.startsWith("==同址统计==\n" + String.join("\n", maps) + "\nruns co-hosted 共 30 行", a));
      String s = d.substring(a, d.indexOf("\n==", a));
      assertFalse(s, s.contains("这一节太长"));
      assertTrue(d, d.contains("==崩溃线索==") && d.contains("==出错行=="));
    }
    // 命令回显里的不算；没有就不多占地方
    assertFalse(digest(Arrays.asList(at(1, "a"), at(2, "cohost: maps: $(x)")), 0, null).contains("==同址统计==\n[   2.0]"));
  }

  @Test public void onlyShownWhenSlowOrNeverDone() {
    assertFalse(digest(log(45, 300), 0, scans(3)).contains(LogDigest.SLOW_TITLE));
    assertTrue("不慢时采样行照常在别处", digest(log(45, 300), 0, null).contains("cohost: profile 300s"));
    assertFalse(digest(log(90, 300), 0, null).contains(LogDigest.SLOW_TITLE));
    String s = slow(digest(log(-1, 130), 0, null));
    assertTrue(s, s.contains("没出现，日志到第 130.0 秒"));
    // 开机 5 秒就崩了、摘要做得早：不算慢
    assertFalse(digest(Arrays.asList(at(1, "a"), at(5, "Kernel panic - not syncing: x")), 0, null).contains(LogDigest.SLOW_TITLE));
    assertFalse(digest(log(-1, 90), 0, scans(3)).contains(LogDigest.SLOW_TITLE));
    assertFalse("没有时间的日志不算开机", digest(Arrays.asList("x", "y"), 0, scans(1)).contains(LogDigest.SLOW_TITLE));
    // 控制台回显的命令不算开完机
    List<String> l = log(-1, 130);
    l.add(at(130, "init$(echo) sys.boot_completed=1"));
    assertTrue(slow(digest(l, 0, null)).contains("没出现"));
  }

  @Test public void theLastBootCounts() {
    List<String> l = log(171.7, 200);
    l.addAll(log(40, 60));
    assertFalse("重启后这次不慢", digest(l, 0, null).contains(LogDigest.SLOW_TITLE));
    l = log(40, 60);
    l.addAll(log(120, 130));
    String s = slow(digest(l, 0, null));
    assertTrue(s, s.contains("第 120.0 秒") && s.contains("共 13 次"));
  }

  // ---------------- 内核 0090 的一次报告：六行；字数和真的差不多

  private static final double[] V128 = {20, 30, 45, 60, 120, 180, 240, 300};

  private static String fill(String s, int n) {
    StringBuilder sb = new StringBuilder(s);
    while (sb.length() < n) sb.append(" 0123456789".charAt(sb.length() % 11));
    return sb.toString();
  }

  private static List<String> report(int t, int cols) {
    List<String> l = new ArrayList<>();
    for (String k : new String[] {"ticks " + t + "s/15000ms cpus 8: idle 1 kproc 2 bkern 3 guest 4 hand 5;", "procs system_server/561 k24119 g23922 cpu 18.8+39.5s,",
        "kernel do_op_one_page! 1790,", "guest pages system_server:libart.so+0x200000 1816,", "guest files system_server:libart.so 11918,", "waits ptl contended 5 rounds 6 wait_ms 7 max_us 8;"})
      l.add(String.format(Locale.ROOT, "[%6.1f] [%12.6f] %s", t + l.size() * 0.3, t + 0.5, fill("cohost: profile " + k, cols) + " E" + t + (char) ('a' + l.size())));
    return l;
  }

  /** v128 那次的样子：171.7 秒开完机，8 次报告，扫描写在日志里 */
  private static List<String> v128(double boot, int end, int cols, boolean scans) {
    List<String> l = log(boot, end), out = new ArrayList<>();
    out.add(at(1, "cohost: profile: the host has no process_vm_readv() for us"));
    int next = 0;
    for (String s : l) {
      if (s.contains("cohost: profile")) continue;
      while (next < V128.length && LogDigest.tsOf(s) > V128[next] + 2) {
        int t = (int) V128[next++];
        out.addAll(report(t, cols));
        if (scans) out.addAll(Arrays.asList(LogDigest.scanLog(t + 2, fill("全部进程 扫" + t + "秒", 200) + "\n" + fill("    1) 18941 用户", 90) + "\n    3) 7 次要的" + t + "\n    18941 最忙的线程：x" + t).split("\n")));
      }
      out.add(s);
    }
    return out;
  }

  private static int count(String s, String w) {
    return s.split(java.util.regex.Pattern.quote(w), -1).length - 1;
  }

  @Test public void profileReportsStayWholeAndTheSlowPhaseComesFirst() {
    for (int reserve : new int[] {0, 6300, 11000, 16000}) {
      String s = slow(digest(v128(171.7, 330, 250, true), reserve, null));
      assertTrue(s, s.contains("共 8 次（guest = ") && s.contains("共扫了 8 次") && s.contains("has no process_vm_readv()"));
      int whole = 0;
      for (double x : V128) {
        int t = (int) x, n = 0;
        for (char c = 'a'; c <= 'f'; c++) if (s.contains(" E" + t + c + "\n")) n++;
        // 一次报告要么全在，要么只少「一页一页的」那行，要么一行都没有
        assertTrue(reserve + " " + t + "：" + n + "\n" + s, n == 0 || n == 6 || (n == 5 && !s.contains(" E" + t + "d")));
        if (n > 0) whole++;
        if (t == 180) assertEquals("说开机最后那段的整个都在", 6, n);
        if (t == 20 && reserve > 0) assertEquals("开头的先不要", 0, n);
      }
      assertTrue(reserve + " 放了 " + whole + "\n" + s, whole >= (reserve >= 16000 ? 1 : reserve >= 11000 ? 2 : 3));
      assertTrue(s, reserve > 11000 || (s.contains("扫120秒") && s.contains("扫180秒")));
      assertTrue(s, s.contains("没放的 "));
      assertTrue("字数 " + s.length(), s.length() <= LogDigest.SLOW_BUDGET + 40);
    }
  }

  /** 10 行、每行 400 字的报告：一次 4000 字，也至少有一次的要紧的几行 */
  @Test public void theLongestReportsStillShowSomething() {
    for (int reserve : new int[] {0, 16000}) {
      List<String> l = new ArrayList<>();
      for (String s : v128(171.7, 330, 400, false)) {
        l.add(s);
        if (s.contains("profile waits")) for (int i = 0; i < 4; i++) l.add(s.replace("waits", "more" + i));
      }
      String s = slow(digest(l, reserve, scans(5)));
      for (String k : new String[] {"ticks 180s/", "procs system_server", "kernel do_op_one_page!"}) assertTrue(reserve + " " + k + "\n" + s, s.contains(k));
      assertTrue("字数 " + s.length(), s.length() <= LogDigest.SLOW_BUDGET + 40);
    }
  }

  /** 日志里的扫描行不算虚拟机的话：填不平空档，别的节里没有；别台虚拟机的摘要从日志里读得到 */
  @Test public void scansInTheLogAreOnlyForThisSection() {
    List<String> l = new ArrayList<>();
    l.add(at(1, "a"));
    for (int t = 20; t <= 180; t += 20) l.addAll(Arrays.asList(LogDigest.scanLog(t, "全部进程 出错 died " + t + "\n    1) x").split("\n")));
    l.add(at(200, "init: x (sys.boot_completed=1) y"));
    String d = digest(l, 0, null), s = slow(d);
    assertTrue(s, s.contains("共扫了 9 次") && s.contains("host   20.0  全部进程 出错 died 20\n    1) x"));
    assertTrue(d, d.contains("1.0 → 200.0（199.0 秒）"));
    assertFalse(d, d.replace(s, "").contains("全部进程") || d.contains(LogDigest.SCAN));
    // 内存里的不全时用日志里的，总数按知道的最多的写
    assertTrue(slow(digest(l, 0, scans(3))).contains("共扫了 9 次"));
    assertTrue(slow(LogDigest.digest(l, "dev", null, 0, scans(14), 40)).contains("共扫了 40 次"));
    // 不慢的开机：哪里都没有
    l.add(1, at(10, "init: x (sys.boot_completed=1) y"));
    assertFalse(digest(l, 0, null).contains("全部进程"));
  }

  private static String part(String d, String title) {
    int a = d.indexOf("==" + title);
    assertTrue(title + "\n" + d, a >= 0);
    int z = d.indexOf("\n==", a);
    return z < 0 ? d.substring(a) : d.substring(a, z + 1);
  }

  /** 采样行里的进程名不是 bpfloader / system_server 自己的话 */
  @Test public void namesInProfileLinesAreNotEvents() {
    List<String> l = new ArrayList<>();
    l.add(at(1, "init: starting service 'bpfloader'..."));
    for (int t : new int[] {20, 30, 45})
      for (String k : new String[] {"procs bpfloader/301 k900 g800, system_server/561 k1 g2", "guest pages bpfloader:bpfloader+0x1000 77", "guest files bpfloader:libc.so 70"})
        l.add(at(t, "[   " + t + ".000001] cohost: profile " + k));
    l.add(at(46, "init: Service 'bpfloader' (pid 301) exited with status 1"));
    String d = digest(l, 0, null), b = part(d, "bpf 加载");
    assertTrue(b, b.contains("exited with status 1") && b.contains("starting service 'bpfloader'"));
    assertFalse(b, b.contains("profile"));
    String m = part(d, "里程碑");
    assertTrue(m, m.contains("没出现  system_server 出现") && !m.contains("profile"));
    l.add(at(50, "init: starting service 'x' system_server"));
    assertTrue(part(digest(l, 0, null), "里程碑").contains("50.0  system_server 出现"));
  }

  /** 内核定时打的行（卡死了也有）不打断时间空档，也不占前后几行 */
  @Test public void timedKernelLinesDoNotSplitGaps() {
    List<String> hang = new ArrayList<>(Arrays.asList(at(1, "a"), at(14, "b"), at(15, "c")));
    for (int t : new int[] {20, 30, 45, 60, 120}) hang.addAll(Arrays.asList(at(t, "cohost: profile ticks " + t), at(t, "cohost: heartbeat " + t + "s switches 1")));
    List<String> l = new ArrayList<>(hang);
    l.addAll(Arrays.asList(at(130, "Fatal signal 11 (SIGSEGV)"), at(131, "cohost: profile ticks 131"), at(131, "d"), at(132, "e"), at(133, "f")));
    String d = digest(l, 0, null), g = part(d, "时间空档"), c = part(d, "崩溃线索");
    assertTrue(g, g.contains("有 2 处") && g.contains("15.0 → 130.0（115.0 秒）") && g.contains("1.0 → 14.0（13.0 秒）"));
    assertFalse(g + c, (g + c).contains("cohost: "));
    for (String s : new String[] {"] b\n", "] c\n", "] d\n", "] e\n", "] f\n"}) assertTrue(s + c, c.contains(s));
    // 到结尾、到重启都再没有别的行：空档算到最后一行定时的
    g = part(digest(hang, 0, null), "时间空档");
    assertTrue(g, g.contains("有 2 处") && g.contains("15.0 → 120.0（105.0 秒）") && g.contains("到日志结尾都只有"));
    l = new ArrayList<>(hang);
    l.addAll(Arrays.asList(at(12, "new a"), at(13, "new b")));
    d = digest(l, 0, null);
    g = part(d, "时间空档");
    assertTrue(d, d.contains("时间倒退 1 次") && !d.contains(LogDigest.SLOW_TITLE));
    assertTrue(g, g.contains("有 2 处") && g.contains("15.0 → 120.0（105.0 秒）") && g.contains("new a"));
  }

  /** 客户机早就没话了，进程扫描说明虚拟机还在：一直没开完也算慢 */
  @Test public void scansProveTheVmWasStillThere() {
    List<String> l = new ArrayList<>(Arrays.asList(at(1, "a"), at(70, "b")));
    assertFalse(digest(l, 0, null).contains(LogDigest.SLOW_TITLE));
    for (int t = 80; t <= 560; t += 60) l.add(LogDigest.scanLog(t, "全部进程 " + t));
    String s = slow(digest(l, 0, null));
    assertTrue(s, s.contains("没出现，日志到第 560.0 秒") && s.contains("共扫了 9 次") && s.contains("全部进程 560"));
    l.add(at(1, "again"));
    assertFalse("重启后的这次还早", digest(l, 0, null).contains(LogDigest.SLOW_TITLE));
  }

  /** 一直没开完又有明确的崩溃：崩溃线索的篇幅和没有这一节时一样 */
  @Test public void crashesKeepTheirRoom() {
    List<String> l = v128(-1, 330, 250, true);
    for (int i = 0; i < 40; i++) l.add(at(330 + i, "Fatal signal 11 (SIGSEGV) in " + (char) ('a' + i % 26) + (char) ('a' + i / 26) + String.join("", Collections.nCopies(12, " abcdefgh"))));
    String d = digest(l, 6000, null);
    assertTrue(slow(d).length() <= LogDigest.SLOW_MIN + 40);
    int a = d.indexOf("==崩溃线索");
    int crash = d.indexOf("\n==", a) - a;
    assertTrue("崩溃线索 " + crash, crash > 5000);
    // 开完机了的慢：这一节让一点
    List<String> b = new ArrayList<>(l);
    b.add(b.size() - 40, at(329.9, "init: x (sys.boot_completed=1) y"));
    d = digest(b, 6000, null);
    a = d.indexOf("==崩溃线索");
    assertTrue(d.indexOf("\n==", a) - a <= 3800);
  }

  @Test public void whichReportsComeFirst() {
    assertEquals("[5, 2, 7, 4, 3, 6, 1, 0]", LogDigest.Slow.order(V128, 171.7).toString());
    assertEquals("[7, 2, 6, 3, 5, 4, 1, 0]", LogDigest.Slow.order(V128, Double.NaN).toString());
    assertEquals("[1, 0]", LogDigest.Slow.order(new double[] {20, 30}, Double.NaN).toString());
    // 开机以后很久的排最后，最后一次除外
    assertEquals("[2, 1, 5, 3, 0, 4]", LogDigest.Slow.order(new double[] {20, 60, 120, 180, 600, 660}, 100).toString());
  }

  @Test public void boundedAndNeverCutAway() {
    List<String> l = v128(400, 500, 300, false);
    int mid = l.indexOf(at(250, "init: starting service 'svcq'..."));
    assertTrue(mid > 0);
    for (int i = 0; i < 3000; i++) l.add(mid, at(250, "cohost: profile " + i + " " + String.join("", Collections.nCopies(30, "el1 abc "))));
    for (int i = 0; i < 3000; i++) l.add(at(500, "E/x" + (char) ('a' + i % 26) + (char) ('a' + i / 26 % 26) + ": Fatal signal 失败 " + String.join("", Collections.nCopies(20, "abcd "))));
    for (int reserve : new int[] {0, 6000, 12000, 24000}) {
      String d = digest(l, reserve, scans(14));
      String s = slow(d);
      assertTrue("字数 " + s.length(), s.length() <= LogDigest.SLOW_BUDGET + 40);
      assertFalse(s, s.contains("超长截断"));
      for (String part : new String[] {"第14次", "heartbeat 420s", "profile ", "没放的 "}) assertTrue(reserve + " " + part + "\n" + s, s.contains(part));
      // 前面插满别的段（现场、流畅度、GPU、自检，合起来最多 16000 字），后面插画面窗口、宿主状态，再压到总长以内
      String full = LogDigest.insertTop(d, "==现场==\n" + String.join("", Collections.nCopies(1599, "现场现场现场现场现\n")));
      int m = full.indexOf("==里程碑==");
      full = full.substring(0, m) + "==宿主状态==\n" + String.join("", Collections.nCopies(400, "宿主宿主宿主\n")) + full.substring(m);
      String fit = LogDigest.fit(full);
      assertTrue(fit.length() <= LogDigest.MAX_CHARS);
      if (reserve == 24000) assertTrue("整节都要在", fit.contains(s));
    }
  }

  @Test public void picksFromBothEndsWithinTheBudget() {
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 20; i++) l.add("line " + (char) ('a' + i) + " 0123456789");
    assertEquals(l, LogDigest.pick(l, 1000));
    List<String> p = LogDigest.pick(l, 110);
    assertEquals(Arrays.asList(l.get(0), l.get(1), l.get(2), "（中间 16 条略）", l.get(19)), p);
    int n = 0;
    for (String s : p) n += s.length() + 1;
    assertTrue(n <= 110);
    // 一条都放不下：放第一条的开头
    p = LogDigest.pick(Collections.singletonList(String.join("", Collections.nCopies(50, "abcdefgh"))), 100);
    assertEquals(1, p.size());
    assertTrue(p.get(0).startsWith("abcdefgh") && p.get(0).length() < 100);
    assertTrue(LogDigest.pick(new ArrayList<String>(), 0).isEmpty());

    assertArrayEquals(new int[] {100, 500, 400}, LogDigest.Slow.share(new int[] {100, 500, 5000}, new int[] {40, 40, 20}, 1000));
    assertArrayEquals(new int[] {400, 400, 200}, LogDigest.Slow.share(new int[] {9000, 9000, 9000}, new int[] {40, 40, 20}, 1000));
    assertArrayEquals(new int[] {0, 0, 0}, LogDigest.Slow.share(new int[] {9, 9, 9}, new int[] {40, 40, 20}, -5));
  }
}
