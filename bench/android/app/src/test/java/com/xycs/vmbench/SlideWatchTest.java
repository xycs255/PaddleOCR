package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/** 滑完取回来时 App 自己接上的：读盘缺页、可用内存、渲染器往返几次 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SlideWatchTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private VmEngine e;
  private StringWriter log;

  /** vmgfx_stats 的写法（android/gfx/vmgfx.cpp），数是编的 */
  private static final String RAW = "31.2 秒：客户机→主机 90000 条 80.1 MB，主机→客户机 60000 条 3.2 MB；"
      + "往返 40000 次，每次主机耗时 0.12 ms（超 1ms 的 90 次），客户机耗时 0.30 ms（超 1ms 的 800 次）；栅栏等待 5 次；客户机耗时分布 <0.1ms 1、≥10ms 6（≥10ms 的多半是两帧之间闲着，不算进平均）"
      + "；主机耗时分布 <0.1ms 1，最长 9.0 ms；栅栏放行 5 次，平均 2.00 ms；往返最多的调用（次数/主机平均 ms）：rcCreateSyncKHR 9000/0.10、glGetError 80/0.02"
      + "；合成/送显到达间隔（毫秒档 <9、≥60；≥500ms 的空闲间隔只进末档）：rcComposeAsync 3000 次，平均 8.4 ms；全部 pipe 往返 40000 次 / 合成 3000 次 = 每次合成对应 13.3 次（含应用自己的 GL 往返）";
  private static final String KEPT = "31.2 秒；往返 40000 次，每次主机耗时 0.12 ms（超 1ms 的 90 次），客户机耗时 0.30 ms（超 1ms 的 800 次）"
      + "；往返最多的调用（次数/主机平均 ms）：rcCreateSyncKHR 9000/0.10、glGetError 80/0.02；全部 pipe 往返 40000 次 / 合成 3000 次 = 每次合成对应 13.3 次（含应用自己的 GL 往返）";

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    StoreFixture.reopen();
    VmGfx.setForTest(0, null);
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    log = new StringWriter();
    set("logFile", log);
    pass(SlideWatch.STATS_AWAY_MS + 1000);  // 别的测试取过统计的话，等它过去
  }

  @After public void tearDown() throws Exception {
    set("vm", null);
    set("logFile", null);
    e.smoothBusy = false;
    VmGfx.setForTest(null, null);
  }

  private void set(String f, Object v) throws Exception {
    java.lang.reflect.Field x = VmEngine.class.getDeclaredField(f);
    x.setAccessible(true);
    x.set(e, v);
  }

  private static void pass(long ms) {
    ShadowSystemClock.advanceBy(Duration.ofMillis(ms));
  }

  private static Process process() {
    return new Process() {
      @Override public java.io.OutputStream getOutputStream() { return null; }
      @Override public java.io.InputStream getInputStream() { return null; }
      @Override public java.io.InputStream getErrorStream() { return null; }
      @Override public int waitFor() { return 0; }
      @Override public int exitValue() { return 0; }
      @Override public void destroy() {}
    };
  }

  /** 滑一下、取回来；返回这一次多写的「滑动时的渲染器」几行 */
  private List<String> slide() throws Exception {
    int was = log.getBuffer().length();
    VmGfx.testSlides = SlideLogTest.LINE + "\n";
    SlideWatch.drain(e);
    List<String> o = new ArrayList<>();
    String now = log.toString().substring(was);
    assertTrue(now, now.startsWith(SlideLog.PREFIX + SlideLogTest.LINE));
    for (String l : now.split("\n")) if (l.startsWith(SlideWatch.STATS)) o.add(l);
    return o;
  }

  @Test public void theRenderersCallsNowAndThen() throws Exception {
    VmGfx.testSlideStats = RAW;
    assertTrue("没开着", slide().isEmpty());
    set("vm", process());
    assertEquals(java.util.Collections.singletonList(SlideWatch.STATS + KEPT + "（这一行从开机算起）"), slide());
    pass(SlideWatch.STATS_EVERY_MS - 1);
    assertTrue("不到 30 秒", slide().isEmpty());
    pass(1);
    assertEquals(java.util.Collections.singletonList(SlideWatch.STATS + KEPT), slide());
    int n = 2;
    for (int i = 0; i < 20; i++) {
      pass(SlideWatch.STATS_EVERY_MS);
      n += slide().size();
    }
    assertEquals("一次开机最多几行", SlideWatch.STATS_MOST, n);
    set("vm", process());
    assertEquals("又开了一次", 1, slide().size());
    assertFalse("不进摘要的出错行", VmEngine.ERR_LINE.matcher(SlideWatch.STATS + KEPT).find());
  }

  /** 统计取一次清零一次：别人在用时不动 */
  @Test public void handsOffWhileSomeoneElseReads() throws Exception {
    VmGfx.testSlideStats = RAW;
    set("vm", process());
    VmGfx.stats();  // 远程实验室、测画面都走这个
    pass(60_000);
    assertTrue(slide().isEmpty());
    pass(SlideWatch.STATS_AWAY_MS - 60_000);
    e.smoothBusy = true;
    assertTrue("正在测画面", slide().isEmpty());
    e.smoothBusy = false;
    assertEquals(1, slide().size());
    pass(SlideWatch.STATS_EVERY_MS);
    VmGfx.testSlideStats = "（渲染器没加载）";
    assertTrue(slide().isEmpty());
  }

  /** 真的按一下、抬起来：松手 1.4 秒后取回的那行后面接着两个数；不让记的时候不读 */
  @Test public void aRealPress() throws Exception {
    set("vmPid", Integer.parseInt(new File("/proc/self").getCanonicalFile().getName()));
    for (boolean on : new boolean[] {true, false}) {
      e.store.prefs().edit().putBoolean(SlideWatch.PREF, on).commit();
      int was = log.getBuffer().length();
      SlideWatch.down(e, null, false);
      VmGfx.testSlides = SlideLogTest.LINE + "\n" + SlideLogTest.LINE + "\n";
      SlideWatch.up(e, null);
      for (int i = 0; i < 1000 && log.getBuffer().length() < was + 2 * SlideLogTest.LINE.length(); i++) Thread.sleep(10);
      Thread.sleep(50);
      String[] l = log.toString().substring(was).split("\n");
      assertEquals(2, l.length);
      assertEquals("积了两下时对不上的不写", SlideLog.PREFIX + SlideLogTest.LINE, l[0]);
      assertTrue(l[1], on ? l[1].matches(".* flt=\\d+ avail=\\d+") : l[1].equals(l[0]));
    }
    set("vmPid", 0);
  }

  @Test public void keepsOnlyWhatMatters() {
    assertEquals(KEPT, SlideWatch.statsLine(RAW));
    for (String bad : new String[] {"", "秒：", "（渲染器没加载）", "3.0 秒：没有"}) assertEquals(bad, "", SlideWatch.statsLine(bad));
  }

  @Test public void whatThePhoneAdds() throws Exception {
    assertEquals(" flt=12 avail=2345", SlideWatch.host(100, 112, 2345));
    assertEquals(" flt=0", SlideWatch.host(5, 5, -1));
    assertEquals("读不到、换了进程：不写", " avail=1", SlideWatch.host(-1, 5, 1));
    assertEquals("", SlideWatch.host(5, -1, -1));
    assertEquals(3, SlideLog.parse(SlideLogTest.LINE + SlideWatch.host(2, 5, 7)).faults);
    File p = tmp.newFolder("42");
    assertEquals("没有这个文件", -1, PhoneMem.majflt(tmp.getRoot(), 42));
    Files.write(new File(p, "stat").toPath(), "42 (vm) x (y) R 1 42 42 0 -1 4194560 9000 11 58969 22 100 50 0 0 20 0 9 0 1".getBytes(StandardCharsets.UTF_8));
    assertEquals("名字里有空格和括号", 58969, PhoneMem.majflt(tmp.getRoot(), 42));
    assertEquals(-1, PhoneMem.majflt(tmp.getRoot(), 0));
    Files.write(new File(p, "stat").toPath(), "42 (vm) R 1".getBytes(StandardCharsets.UTF_8));
    assertEquals("断了的", -1, PhoneMem.majflt(tmp.getRoot(), 42));
    Files.write(new File(p, "stat").toPath(), new byte[0]);
    assertEquals(-1, PhoneMem.majflt(tmp.getRoot(), 42));
  }
}
