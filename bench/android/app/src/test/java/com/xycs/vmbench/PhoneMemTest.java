package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 手机内存那一行怎么写、摘要怎么收 */
public class PhoneMemTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  private void put(String name, String s) throws Exception {
    File f = new File(tmp.getRoot(), name);
    f.getParentFile().mkdirs();
    Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
  }

  @Test public void oneShortLine() throws Exception {
    put("meminfo", "MemTotal:       15600000 kB\nMemFree:          200000 kB\nMemAvailable:    3194880 kB\nSwapTotal:       8388608 kB\nSwapFree:        1048576 kB\n");
    put("77/fd/3", "");
    put("77/fd/9", "");
    put("77/status", "Name:\tuml\nVmRSS:\t  2097152 kB\n");
    int[] looked = {0};
    boolean[] gone = {false};
    PhoneMem m = new PhoneMem(tmp.getRoot(), 77) {
      @Override String link(String p) {
        looked[0]++;
        return p.endsWith("/9") ? "/memfd:uml-physmem (deleted)" : "/dev/null";
      }

      @Override long[] sizes(String p) throws Exception {
        if (gone[0]) throw new java.io.IOException();
        assertTrue(p, p.endsWith("/77/fd/9"));
        return new long[] {8912L << 20, 9728L << 20};
      }
    };
    assertEquals("可用 3120 MB / 共 15234 MB，交换区剩 1024 / 8192 MB；虚拟机要走了 8912 MB（给了 9728 MB，被手机压走的也算）；App 在后台，有前台服务", m.line(125));
    assertEquals(8912, m.heldMb());
    assertEquals(3120, PhoneMem.availMb(tmp.getRoot()));
    assertEquals(-1, PhoneMem.availMb(new File(tmp.getRoot(), "none")));
    int n = looked[0];
    assertTrue(m.line(100).endsWith("；App 在前台"));
    assertEquals("找到过就不再找", n, looked[0]);
    gone[0] = true;
    assertEquals(-1, m.heldMb());
    assertTrue(m.line(400), m.line(400).endsWith("虚拟机主进程占 2048 MB；App 重要性 400"));
    // 线程栈另有一个文件：按占了的块加进去，它那 1 GB 不算
    put("77/fd/4", "");
    PhoneMem two = new PhoneMem(tmp.getRoot(), 77) {
      @Override String link(String p) {
        return p.endsWith("/9") ? "/memfd:uml-physmem (deleted)" : p.endsWith("/4") ? "/memfd:um-stacks (deleted)" : "/dev/null";
      }

      @Override long[] sizes(String p) {
        return p.endsWith("/9") ? new long[] {4000L << 20, 4480L << 20} : new long[] {110L << 20, 1L << 30};
      }
    };
    for (int i = 0; i < 2; i++) assertTrue(two.line(100), two.line(100).contains("虚拟机要走了 4110 MB（给了 4590 MB，"));
    assertEquals(4110, two.heldMb());
    // 什么都读不到也不出错
    assertEquals("可用 ? MB / 共 ? MB，交换区剩 ? / ? MB；虚拟机主进程占 ? MB；App 在前台", new PhoneMem(new File(tmp.getRoot(), "none"), 0).line(100));
    assertTrue(PhoneMem.trim(20).contains(LogDigest.HIDDEN));
    for (int l : new int[] {5, 10, 15, 40, 60, 80}) assertFalse(PhoneMem.trim(l).contains(LogDigest.HIDDEN));
  }

  /** /proc/PID/stat 的样子：名字里可以有空格和括号，第 12 项是读盘缺页，第 22 项是什么时候起的 */
  private static String stat(int pid, long flt, long start) {
    return pid + " (a) b (c) S 1 2 3 0 -1 4194560 100 0 " + flt + " 0 5 6 0 0 20 0 13 0 " + start + " 999 88\n";
  }

  @Test public void faultsOfOneProcess() throws Exception {
    put("77/stat", stat(77, 58969, 400));
    assertEquals(58969, PhoneMem.majflt(tmp.getRoot(), 77));
    assertEquals(-1, PhoneMem.majflt(tmp.getRoot(), 78));
    assertEquals(-1, PhoneMem.majflt(tmp.getRoot(), 0));
    put("79/stat", "79 (x) S 1\n");
    assertEquals(-1, PhoneMem.majflt(tmp.getRoot(), 79));
  }

  /** 手机内存那行里的读盘缺页：头一次、隔得太近、读不到、进程换了 */
  @Test public void faultsSinceTheLastLine() throws Exception {
    long[] now = {1_000};
    put("77/stat", stat(77, 200, 400));
    PhoneMem m = new PhoneMem(tmp.getRoot(), 77) {
      @Override long now() {
        return now[0];
      }
    };
    assertFalse("头一次没得比", m.line(100).contains("缺页"));
    now[0] += 60_100;
    put("77/stat", stat(77, 200 + 58969, 400));
    String l = m.line(100);
    assertTrue(l, l.endsWith("；读盘缺页 58969 次（60 秒，每秒 981）；App 在前台"));
    // 系统提醒插进来的那行隔得太近：不数，也不占掉下一段的
    now[0] += 5_000;
    put("77/stat", stat(77, 60_000, 400));
    assertFalse(m.line(100).contains("缺页"));
    // 读不到一次：下一次按真的隔了多久算
    now[0] += 25_000;
    put("77/stat", "77 (x");
    assertTrue(m.line(100).endsWith("；读盘缺页 读不到；App 在前台"));
    now[0] += 30_000;
    put("77/stat", stat(77, 59_169 + 120, 400));
    l = m.line(100);
    assertTrue(l, l.contains("；读盘缺页 120 次（60 秒，每秒 2）；"));
    // 同一个编号换了一个进程：从头来
    now[0] += 60_000;
    put("77/stat", stat(77, 7, 900));
    assertFalse(m.line(100).contains("缺页"));
    now[0] += 60_000;
    assertTrue(m.line(100).contains("；读盘缺页 0 次（60 秒，每秒 0）；"));
  }

  /** 摘要里写读盘缺页最密的一段，挤的时候也在；一次都没有就不写 */
  @Test public void digestSaysWhenItWasReadBack() {
    int[] n = {1209, 58969, 300, 40};  // v174 真机日志里头两段的数
    List<String> l = new ArrayList<>();
    l.add("[   0.1] Linux version 7");
    l.add(at(0, 3336, ""));
    for (int i = 0; i < n.length; i++) l.add(at(120 + 60 * i, 1753 - 100 * i, "").replace("；App", "；读盘缺页 " + n[i] + " 次（60 秒，每秒 " + Math.round(n[i] / 60.0) + "）；App"));
    l.add("[ 301.0] init: hello");
    String want = " 180.0  读盘缺页最多的一段：60 秒里 58969 次，每秒 983（从存储或压缩交换读回来的，只数主进程）\n";
    for (int reserve : new int[] {0, 14_000}) {
      String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), reserve);
      assertTrue(d, d.contains(want));
    }
    // 重启过就不算以前的
    l.add("[   0.1] Linux version 7");
    l.add(at(0.2, 3000, ""));
    l.add(at(60.2, 3000, "").replace("；App", "；读盘缺页 0 次（60 秒，每秒 0）；App"));
    String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"));
    assertFalse(d, d.contains("最多的一段"));
  }

  private static String at(double s, int free, String why) {
    return PhoneMem.log(s, why + "可用 " + free + " MB / 共 15234 MB，交换区剩 1 / 2 MB；虚拟机要走了 3 MB（给了 4 MB，被手机压走的也算）；App 在前台");
  }

  /** 一份日志里开了两次机：只说最后一次的，谁先写到日志里都一样 */
  @Test public void aRebootStartsOver() {
    for (int first = 0; first < 2; first++) {
      List<String> l = new ArrayList<>();
      l.add("[   0.1] Linux version 7");
      l.add(at(0.2, 9000, ""));
      l.add(at(60.2, 700, ""));
      l.add(at(70, 600, PhoneMem.trim(15)));
      l.add("[  90.0] reboot: Restarting system");
      l.add(first == 0 ? "[   0.1] Linux version 7" : at(0.2, 6000, ""));
      l.add(first == 0 ? at(0.2, 6000, "") : "[   0.1] Linux version 7");
      l.add("[  59.0] init: hello");
      l.add(at(60.2, 5000, ""));
      l.add("[  61.0] init: hello");
      String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"));
      assertTrue(d, d.contains("共 2 次") && d.contains("可用 6000 MB") && d.contains("可用 5000 MB"));
      assertFalse(d, d.contains("可用 9000 MB") || d.contains("可用 700 MB") || d.contains("系统提醒"));
    }
  }

  /** 每份摘要都有这一节：要算在总长里，留给别人的地方不能被它占掉 */
  @Test public void staysInsideTheLimit() {
    List<String> l = new ArrayList<>();
    l.add("[   0.0] init: processing action (sys.boot_completed=1)");  // 到了桌面，不算开机慢
    for (int i = 0; i < 6000; i++) {
      l.add(String.format(java.util.Locale.ROOT, "[%6.1f] init: ERR line %s of a long boot log with some more words", i / 10.0, Integer.toString(i * 7919, 26).replaceAll("[0-9]", "x")));
      if (i % 600 == 0) l.add(at(i / 10.0, 5000 - i / 10, ""));
      if (i % 2000 == 1) l.add(at(i / 10.0, 5000, PhoneMem.trim(15)));
    }
    for (int reserve : new int[] {0, 4000, 8000, 12_000, 14_000, 15_900}) {
      String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), reserve);
      assertTrue(reserve + "：" + d.length(), d.length() <= Math.max(8000, LogDigest.MAX_CHARS - reserve));
      assertTrue(d, d.contains("==手机内存==") && d.contains("==出错行==") && !d.contains("超长截断"));
    }
  }

  /** 手机发给所有应用的那一句不是 80 级，也不说轮到我们；来多少次都不挤掉真说我们的 */
  @Test public void theWholePhoneIsTight() {
    assertEquals("系统提醒整体内存很紧（onLowMemory，发给所有应用的，不是单说我们）；", PhoneMem.LOW);
    assertEquals("系统提醒收内存（80，在后台、内存很紧，排在很前面）；", PhoneMem.trim(80));
    List<String> l = new ArrayList<>();
    l.add("[   0.1] Linux version 7");
    l.add(at(0.2, 9000, ""));
    l.add(at(30, 3000, PhoneMem.trim(80)));
    for (int i = 0; i < 6; i++) l.add(at(40 + 20 * i, 2700 + i, PhoneMem.LOW));
    l.add("[ 200.0] init: hello");
    for (int reserve : new int[] {0, 14_000}) {
      String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), reserve);
      assertTrue(d, d.contains("系统提醒收内存（80，在后台") && d.contains("可用 2705 MB") && d.contains("（一共 6 次，这是最后一次）"));
      assertEquals(d, 2, d.split("onLowMemory", -1).length);
    }
    assertFalse(LogDigest.digest(l.subList(0, 4), "dev", Pattern.compile("ERR")).contains("一共 1 次"));
  }

  /** 摘要：开头、最少、最后三次、系统的提醒；不当成虚拟机的话，也不填平时间空档 */
  @Test public void digestKeepsTheOnesThatMatter() {
    List<String> l = new ArrayList<>();
    l.add("[   0.1] Linux version 7");
    l.add(at(0.2, 9000, ""));
    l.add(at(30, 8000, PhoneMem.trim(20)));
    l.add(at(60.2, 700, ""));
    for (int i = 2; i < 8; i++) l.add(at(60 * i, 5000 + i, ""));
    l.add(at(430, 600, PhoneMem.trim(15)));
    l.add("[ 450.0] init: hello");
    String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"));
    int a = d.indexOf("==手机内存==");
    assertTrue(d, a > 0);
    String s = d.substring(a, d.indexOf("\n==", a + 5));
    assertTrue(s, s.contains("共 8 次") && s.contains("可用 9000 MB") && s.contains("（开头）") && s.contains("可用 700 MB") && s.contains("（可用最少的一次）"));
    assertTrue(s, s.contains("可用 5007 MB") && s.contains("可用 5005 MB") && !s.contains("可用 5004 MB"));
    assertTrue(s, s.contains("系统提醒收内存（15，内存非常紧）") && s.contains(LogDigest.HIDDEN));
    assertTrue(d, d.contains("时间空档") && d.contains("449.9"));
    assertFalse("别的节里不出现", d.substring(d.indexOf("\n==", a + 5)).contains("可用 "));
    // 篇幅紧的时候只要最少的、最后的和真的提醒
    d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), 14_000);
    a = d.indexOf("==手机内存==");
    s = d.substring(a, d.indexOf("\n==", a + 5));
    assertTrue(s, s.contains("可用 700 MB") && s.contains("可用 5007 MB") && s.contains("系统提醒收内存（15") && s.split("\n").length == 4);
    assertFalse(LogDigest.digest(l.subList(0, 1), "dev", Pattern.compile("ERR")).contains("==手机内存=="));
  }

  /** 归还内存的那几行没带时间：摘要里标出大概几秒，只留最近两次，重启过就不算以前的 */
  @Test public void digestShowsWhatWasGivenBack() {
    List<String> l = new ArrayList<>();
    l.add("[   0.1] Linux version 7");
    l.add(at(0.2, 9000, ""));
    for (int i = 1; i <= 3; i++) {
      l.add("[ " + 200 * i + ".0] init: hello");
      l.add(MemGive.LOG + "手机内存紧张，还给手机 " + i + "00 MB");
    }
    String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"));
    assertTrue(d, d.contains("约400.0  内存归还：手机内存紧张，还给手机 200 MB") && d.contains("约600.0  内存归还：手机内存紧张，还给手机 300 MB"));
    assertFalse(d, d.contains("还给手机 100 MB"));
    d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), 14_000);
    assertTrue(d, d.contains("还给手机 300 MB") && !d.contains("还给手机 200 MB"));
    l.add("[   0.1] Linux version 7");
    l.add(at(0.2, 6000, ""));
    d = LogDigest.digest(l, "dev", Pattern.compile("ERR"));
    assertFalse(d.substring(d.indexOf("==手机内存==")), d.contains("还给手机 300 MB"));
  }

  /** 第一眼、该还没还各留最后一条，不挤掉真的归还；篇幅紧时有归还就只要归还 */
  @Test public void digestKeepsTheFirstLook() {
    List<String> l = new ArrayList<>();
    l.add("[   0.1] Linux version 7");
    l.add(at(0.2, 9000, ""));
    l.add("[ 170.0] init: hello");
    l.add(LogDigest.LOOK + "手机可用 1620 MB");
    for (int i = 1; i <= 3; i++) l.add(LogDigest.MISS + "原因" + i);
    String d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), 14_000);
    assertTrue(d, d.contains("原因3") && !d.contains("第一眼"));
    for (int i = 1; i <= 3; i++) l.add(MemGive.LOG + "手机内存紧张，还给手机 " + i + "00 MB");
    d = LogDigest.digest(l, "dev", Pattern.compile("ERR"));
    assertTrue(d, d.contains("约170.0  内存归还：第一眼，手机可用 1620 MB") && d.contains("原因3") && !d.contains("原因2") && d.contains("200 MB") && d.contains("300 MB"));
    d = LogDigest.digest(l, "dev", Pattern.compile("ERR"), 14_000);
    assertTrue(d, d.contains("300 MB") && !d.contains("第一眼"));
  }
}
