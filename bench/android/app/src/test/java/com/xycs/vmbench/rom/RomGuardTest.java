package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.rom.RomAdapt.Act;
import com.xycs.vmbench.rom.RomTrial.Boot;
import com.xycs.vmbench.rom.RomTrial.Crash;
import com.xycs.vmbench.rom.RomTrial.Known;
import java.util.Collections;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 到桌面以后反复崩的：多少回算、能停谁、怎么算停了反而更糟 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RomGuardTest {
  private static final String DEMO = "com.oplus.demo", CLS = "com.oplus.demo.DemoService";
  private final Known k = new Known();
  private RomGuard.Log g;
  private Boot b;
  private RomAdapt a;

  @Before public void setUp() {
    k.asked = true;
    k.home.add("com.other.desk");
    g = new RomGuard.Log();
    b = new Boot();
    a = RomAdapt.of(null, "r", 1);
  }

  private static String at(int sec, String rest) {
    return String.format("12-27 11:%02d:%02d.120   821  1544 I %s", sec / 60, sec % 60, rest);
  }

  private boolean crash(int sec, String proc, String say) {
    return RomGuard.line(g, at(sec, "am_crash: [" + (1000 + sec) + ",0," + proc + ",549994053,java.lang.NullPointerException," + say + ",SourceFile,3,0]"));
  }

  private void anr(int sec, String proc) {
    assertFalse(RomGuard.line(g, at(sec, "am_anr  : [0," + (1000 + sec) + "," + proc + ",549994053,executing service x]")));
  }

  /** 崩 n 回，每回隔 gap 秒；两边的日志都有 */
  private void loop(String proc, String pkg, String cls, int n, int gap) {
    for (int i = 0; i < n; i++) {
      assertTrue(crash(i * gap, proc, "pid " + i + " gone"));
      b.add(new Crash(proc, pkg, cls, "x", "java.lang.NullPointerException: x", false, null));
    }
  }

  private String hint() {
    Map<String, String> m = RomGuard.hints(g, b, k, a);
    return m.isEmpty() ? "" : m.toString();
  }

  @Test public void fourInFiveMinutes() {
    loop(DEMO, DEMO, CLS, 3, 2);
    assertFalse(RomGuard.looping(g));
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(crash(299, DEMO, "pid 9 gone"));
    b.add(new Crash(DEMO, DEMO, CLS, "x", "java.lang.NullPointerException: x", false, null));
    assertTrue(RomGuard.looping(g));
    Map<Act, String> due = RomGuard.due(g, b, k, a);
    assertEquals(1, due.size());
    assertEquals(DEMO + " " + CLS, due.keySet().iterator().next().name);
    assertEquals("5 分钟里崩了 4 回，每次都又被拉起来：java.lang.NullPointerException: x", due.values().iterator().next());
  }

  @Test public void slowOnesAndDifferentWordsDoNotCount() {
    loop(DEMO, DEMO, CLS, 8, 110);  // 五分钟里最多三回
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    g = new RomGuard.Log();
    for (String s : new String[] {"a", "b", "c", "d"}) crash(1, DEMO, s);
    assertFalse(RomGuard.looping(g));
    g = new RomGuard.Log();
    for (int i = 0; i < 9; i++) anr(i, DEMO);
    assertFalse("没有响应不是崩", RomGuard.looping(g));
    assertFalse(RomGuard.line(g, "12-27 11:00:00.120   821  1544 I am_crash: [坏的"));
    assertFalse(RomGuard.line(g, "--------- beginning of events"));
  }

  /** 被别的程序连累的、太慢等超时的，不是它的错，只说一声 */
  @Test public void victimsAreNotStopped() {
    for (String x : new String[] {"android.os.DeadObjectException", "java.util.concurrent.TimeoutException: 5 seconds"}) {
      for (int i = 0; i < 6; i++) crash(i * 2, DEMO, "pid " + i + " gone");
      for (boolean inside : new boolean[] {false, true}) {
        b = new Boot();
        for (int i = 0; i < 6; i++) b.add(new Crash(DEMO, DEMO, CLS, inside ? x : "x", inside ? "java.lang.RuntimeException: x" : x, false, null));
        assertTrue(x, RomGuard.due(g, b, k, a).isEmpty());
        assertTrue(hint(), hint().contains("连累它的，没有停"));
      }
    }
  }

  /** 系统离不开的，怎么崩都不停，只说一声 */
  @Test public void theSystemNeedsThese() {
    String[][] no = {{"com.android.systemui", "com.android.systemui.X"}, {"com.android.phone", "com.android.phone.X"}, {"com.android.launcher", "com.android.launcher.X"},
        {"com.other.desk", "com.other.desk.X"}, {"com.sohu.inputmethod.sogou", "com.sohu.inputmethod.sogou.X"}, {"com.android.server.telecom", "com.android.server.telecom.X"},
        {"com.google.android.gms", "com.google.android.gms.X"}, {"com.android.providers.telephony", "com.android.providers.telephony.X"}, {"com.coloros.alarmclock", "com.coloros.alarmclock.X"},
        {"com.android.incallui", "com.android.incallui.X"}, {"com.android.mms", "com.android.mms.X"}, {"com.heytap.webview", "com.heytap.webview.X"}, {"com.android.bluetooth", "com.android.bluetooth.X"},
        {"system_server", ""}};
    for (String[] x : no) {
      setUp();
      loop(x[0], x[0], x[1], 9, 1);
      assertTrue(x[0], RomGuard.due(g, b, k, a).isEmpty());
      assertTrue(x[0] + hint(), hint().contains("系统离不开它，没有停"));
    }
  }

  @Test public void whoIsLeftAlone() {
    k.own.add(DEMO);
    loop(DEMO, DEMO, CLS, 5, 1);
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(hint(), hint().contains("是你自己装的应用"));
    k.own.clear();
    k.asked = false;
    assertTrue("没问到就不动手", RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(hint(), hint().contains("没问到"));
    k.asked = true;
    assertEquals(1, RomGuard.due(g, b, k, a).size());
    b = new Boot();
    g = new RomGuard.Log();
    loop(DEMO, "", "", 5, 1);  // 说不出是哪个组件
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(hint(), hint().contains("看不出是它的哪个组件"));
    b = new Boot();
    for (int i = 0; i < 5; i++) b.add(new Crash(DEMO, DEMO, CLS, "x", "x", false, "内存不够"));
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(hint(), hint().contains("虚拟机的缺口（内存不够）"));
    assertEquals("不是厂商系统：只说崩了几回", "{" + DEMO + "=5 分钟里崩了 5 回}", RomGuard.hints(g, b, k, null).toString());
  }

  /** 用户放回去的、停过更糟的，不再自动停；存盘再读回来也一样 */
  @Test public void neverAgain() {
    loop(DEMO, DEMO, CLS, 5, 1);
    Act x = RomGuard.due(g, b, k, a).keySet().iterator().next();
    RomAdapt.Item i = a.guard(x, "为什么");
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertEquals("正停着的不提示", "", hint());
    assertNull(a.unstop(x.id()));
    a.set(x.id(), false);
    assertEquals(x.name, a.unstop(x.id()));
    a = RomAdapt.of(a.text(), "r", 1);
    assertEquals("[" + x.name + "]", a.live().toString());
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(hint(), hint().contains("你放回去的"));
    a = RomAdapt.of(null, "r", 1);
    a.back(a.guard(x, "为什么"), "停了它以后，桌面崩了");
    a = RomAdapt.of(a.text(), "r", 1);
    assertEquals(RomAdapt.State.NO, a.all().get(0).state);
    assertTrue(a.all().get(0).auto);
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertTrue(hint(), hint().contains("停过它更糟"));
    assertNotNull(i);
  }

  /** 停着它从头开没到桌面：放回去。别的怪得上（bad = false）就先不算；到了桌面以后不再怪它 */
  @Test public void putBackWhenItDoesNotBoot() {
    Act x = Act.stop(DEMO, CLS);
    a.guard(x, "w");
    a = RomAdapt.of(a.text(), "r", 1);
    assertEquals(1, a.fresh().size());
    assertNull(a.booted(false, false));
    assertEquals(1, a.on().size());
    assertTrue(a.booted(false, true).contains("已经放回去"));
    assertTrue(a.on().isEmpty());
    assertFalse(a.stale());
    a = RomAdapt.of(null, "r", 1);
    a.guard(x, "w");
    assertNull(a.booted(true, false));
    assertFalse(a.stale());
    assertNull(a.booted(false, true));
    assertEquals(1, a.on().size());
  }

  private String worse(int from, boolean next) {
    return RomGuard.worse(g, next ? -1 : RomGuard.clock(String.format("12-27 11:%02d:%02d", from / 60, from % 60)), Collections.singleton(DEMO), k, next);
  }

  @Test public void whatCountsAsWorse() {
    loop(DEMO, DEMO, CLS, 5, 1);
    crash(3, "com.a", "z");
    assertNull(worse(10, false));
    crash(11, DEMO, "pid 9 gone");
    assertNull("正要起的那个再崩一回不算", worse(10, false));
    crash(12, "com.a", "z");
    crash(13, "com.a", "z");
    assertNull("本来就崩的不算", worse(10, false));
    crash(14, "com.b", "找不到 demo");
    assertNull(worse(10, false));
    crash(15, "com.b", "找不到 demo");
    assertEquals("com.b 开始反复崩", worse(10, false));
    assertNull(worse(20, false));
    crash(21, DEMO, "pid 9 gone");
    crash(22, DEMO, "pid 9 gone");
    assertEquals("还是一样崩", worse(20, false));
    crash(31, "com.android.systemui", "q");
    assertEquals("com.android.systemui 崩了", worse(30, false));
    anr(41, "com.other.desk");
    assertEquals("com.other.desk 没有响应", worse(40, false));
    anr(51, "com.c");
    anr(52, "com.c");
    assertEquals("别人等它", "com.c 老是没有响应", worse(50, false));
    RomGuard.line(g, at(61, "boot_progress_start: 90000"));
    RomGuard.line(g, at(61, "boot_progress_start: 90000"));  // logcat 重接会再给一遍
    assertEquals("整个系统又重来了一次", worse(60, false));
    assertNull(worse(70, false));
  }

  @Test public void theNextBoot() {
    RomGuard.line(g, at(0, "boot_progress_start: 5000"));
    for (int i = 0; i < 5; i++) crash(i, "com.a", "z");
    crash(6, "com.android.systemui", "q");
    assertNull("以前崩没崩过不知道：崩一回不算", worse(0, true));
    crash(7, "com.android.systemui", "q");
    assertEquals("com.android.systemui 崩了", worse(0, true));
    g = new RomGuard.Log();
    RomGuard.line(g, at(0, "boot_progress_start: 5000"));
    RomGuard.line(g, at(50, "boot_progress_start: 55000"));
    assertEquals("整个系统又重来了一次", worse(0, true));
  }

  /** 占着桌面位置的开机引导一直崩：说在哪点，不停它。不是厂商系统时一样说 */
  @Test public void aLoopingGuideSaysWhereToTap() {
    k.guide.add("com.meizu.setup");
    loop("com.meizu.setup", "com.meizu.setup", "com.meizu.setup.SomeService", 5, 3);
    assertTrue(RomGuard.due(g, b, k, a).isEmpty());
    assertEquals("{com.meizu.setup=5 分钟里崩了 5 回。" + RomGuard.GUIDE + "}", hint());
    assertTrue(RomGuard.GUIDE.contains("虚拟机设置 → 高级 → 跳过开机引导"));
    assertEquals(hint(), RomGuard.hints(g, new Boot(), k, null).toString());
    assertTrue(RomGuard.guideLoops(g));
    g = new RomGuard.Log();
    loop(DEMO, DEMO, CLS, 5, 3);
    assertFalse(RomGuard.guideLoops(g));
  }

  /** 停了别的以后引导才开始崩：和桌面一样，崩一回就放回。以前就这样崩的不算 */
  @Test public void aGuideBrokenByAStopIsPutBack() {
    String guide = "com.coloros.bootreg";
    for (boolean asGuide : new boolean[] {true, false}) {  // 引导当成桌面时（v171）也是这个结果
      setUp();
      (asGuide ? k.guide : k.home).add(guide);
      loop(DEMO, DEMO, CLS, 4, 2);
      crash(20, guide, "找不到 demo");
      assertEquals(guide + " 崩了", worse(10, false));
      assertNull("本来就这样崩的", worse(21, false));
      crash(22, guide, "找不到 demo");
      assertNull(worse(21, false));
      assertEquals("停着它从头开的", guide + " 崩了", worse(0, true));
    }
  }
}
