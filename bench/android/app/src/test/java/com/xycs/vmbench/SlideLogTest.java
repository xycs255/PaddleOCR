package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.Test;

/** 渲染器的一行 → 诊断摘要的「滑动」一节、滑动测试的表 */
public class SlideLogTest {
  /** 和 android/gfx/test/slidelog_test.cpp 的 line() 是同一行：改格式两边一起改 */
  static final String LINE = "n=3 ms=1008 hold=499 real=1 want=60 got=60 miss=2 drop=0 same=0 crowd=3 idle=0 pause=0:0 unk=0 cut=0 late=1 "
      + "gap=16.7/16.7/41.7/41.7 first=25 come=16.7 see=11 hz=60/120/120/60 why=gpu:1 bad=341:41.7:gpu:16.7:0.2:1.0:0.5:33.0:3.3";

  static String line(int n, int want, int miss, String why, double max) {
    int late = 0;
    if (!why.equals("-")) for (String s : why.split(",")) late += Integer.parseInt(s.split(":")[1]);
    return "n=" + n + " ms=1500 hold=300 real=1 want=" + want + " got=" + (want - miss) + " miss=" + miss + " drop=1 same=0 crowd=0 idle=0 pause=1:300 unk=0 cut=0 late=" + late
        + " gap=16.7/33.3/50.0/" + max + " first=-1 come=16.7 see=11 hz=60/120/60/60 why=" + why
        + (late == 0 ? "" : " bad=" + "341:41.7:app:33.0:0.2:1.0:0.5:-1.0:3.3,".repeat(4) + "1341:" + max + ":app:33.0:0.2:1.0:0.5:-1.0:3.3");
  }

  private static String text(SlideLog l) {
    return String.join("\n", l.lines());
  }

  @Test public void readsTheRenderersLine() {
    SlideLog.Slide s = SlideLog.parse(LINE);
    assertEquals(3, s.n);
    assertEquals(2, s.miss);
    assertEquals(41.7, s.p99, 0);
    assertEquals(25, s.first, 0);
    assertEquals(1, s.bad.size());
    assertEquals(33, s.bad.get(0).gpu, 0);
    assertEquals("gpu", s.bad.get(0).why);
    SlideLog l = new SlideLog();
    l.add(LINE);
    String t = text(l);
    assertTrue(t, t.contains("手机的显卡没画完（1 次里 1 次）"));
    assertTrue(t, t.contains("该有 60 帧，上屏 60，少了 2，手机丢 0；间隔超过 1.5 帧 1 次（显卡 1），挤在一起（不到半帧）3 次；手指动到画面动 25 ms"));
    assertTrue(t, t.contains("3) 1 秒 60/60｜16.7 16.7 41.7 41.7｜显卡 1｜虚拟机 60，手机屏幕 120，渲染器定时 60 Hz"));
    assertTrue(t, t.contains(" 341：41.7｜16.7 0.2 1 0.5 33 3.3｜显卡"));
  }

  /** 说是 60 Hz，虚拟机却每 8.3 毫秒交一帧：刷新率没对上，要说出来 */
  @Test public void guestFasterThanItSays() {
    SlideLog l = new SlideLog();
    l.add(LINE);
    assertFalse(text(l), text(l).contains("没对上，画面"));
    l.add(LINE.replace("come=16.7", "come=8.3"));
    assertTrue(text(l), text(l).contains("1 次里虚拟机交帧比它说的刷新率快得多"));
    l = new SlideLog();
    l.add(LINE.replace("come=16.7", "come=8.3").replace("hz=60/", "hz=120/"));
    assertFalse(text(l), text(l).contains("快得多"));
  }

  /** 日志断在半行、不是这个格式的：不要，也不出错 */
  @Test public void brokenLines() {
    for (int i = 0; i < LINE.indexOf(" why="); i++) assertNull(LINE.substring(0, i), SlideLog.parse(LINE.substring(0, i)));
    SlideLog l = new SlideLog();
    l.add("");
    l.add("n=x");
    assertTrue(l.lines().isEmpty());
    assertEquals("没有滑动", l.verdict());
  }

  @Test public void unknownIsSaidNotMadeUp() {
    SlideLog l = new SlideLog();
    l.add(LINE.replace("real=1", "real=0").replace("first=25", "first=-1").replace(":33.0:3.3", ":-1.0:-1.0"));
    String t = text(l);
    assertTrue(t, t.contains("手机丢 拿不到"));
    assertTrue(t, t.contains("手指动到画面动 拿不到"));
    assertTrue(t, t.contains("真正上屏的时刻手机没说"));
    assertTrue(t, t.contains("0.5 拿不到 拿不到｜显卡"));
    assertEquals("手机没说，按交给手机的时刻算", l.table()[6][1]);
    assertTrue(l.table()[1][1].contains("拿不到"));
  }

  /** 只留最近 10 次加合计，最坏的情形也不超过 1500 字 */
  @Test public void keepsItShort() {
    SlideLog l = new SlideLog();
    for (int i = 1; i <= 500; i++)
      l.add(line(i, 1180, i == 77 ? 1100 : 400, "app:120,comp:101,guest:33,queue:102,draw:103,gpu:104,window:105,phone:106,drop:107,beat:108", 1234.5)
          .replace("hz=60/120", "hz=" + (60 + i % 2) + "/120"));  // 每一行都要写刷新率
    List<String> o = l.lines();
    int n = 0;
    for (String s : o) n += s.length() + 1;
    assertTrue("" + n, n <= SlideLog.MAX);
    String t = String.join("\n", o);
    assertTrue(t, t.contains("一共 500 次"));
    assertTrue(t, t.contains("\n500) "));
    assertTrue(t, t.contains("最卡的是第 77 次"));
    assertFalse(t, t.contains("\n490) "));
    assertEquals(5, o.stream().filter(s -> s.startsWith(" 341：") || s.startsWith(" 1341：")).count());
    l = new SlideLog();
    for (int i = 1; i <= 30; i++) l.add(line(i, 90, 0, "-", 17));
    t = text(l);
    assertTrue(t, t.contains("最近 10 次") && t.contains("\n21) ") && !t.contains("\n20) "));
    assertTrue(t, t.startsWith("滑得顺"));
    assertFalse(t, t.contains("最卡的"));
  }

  @Test public void verdictNamesTheMainCause() {
    SlideLog l = new SlideLog();
    l.add(line(1, 100, 20, "app:3,beat:15", 40));
    l.add(line(2, 100, 0, "-", 17));
    assertEquals("卡：每 100 次刷新少 10 次新画面，主要是每一段都没慢，是画面的节奏和手机的刷新没对上（18 次里 15 次）。", l.verdict());
    assertTrue(text(l), text(l).contains("手机屏幕 120→60"));
    // 一直只有 45 帧：没有哪个间隔超过一帧半，照样是卡
    l = new SlideLog();
    l.add(line(1, 100, 0, "-", 24).replace("got=100", "got=75"));
    assertEquals("卡：每 100 次刷新少 25 次新画面，没有哪一帧特别晚，是一直出得慢。", l.verdict());
  }

  /** 从 last.log 来：摘要里有这一节，那些行不混进别的节；没滑过就没有 */
  @Test public void inTheDigest() {
    List<String> log = new ArrayList<>();
    for (int i = 0; i < 40; i++) log.add("[    " + i + ".000000] boot line " + i);
    Pattern err = Pattern.compile("失败|出错");
    String none = LogDigest.digest(log, "设备", err, 0, null, 0);
    assertFalse(none, none.contains("==滑动=="));
    log.add(SlideLog.PREFIX + LINE);
    log.add(SlideLog.PREFIX + line(4, 90, 9, "app:7", 60));
    log.add("[    41.000000] last line");
    String d = LogDigest.digest(log, "设备", err, 0, null, 0);
    assertTrue(d, d.contains("==滑动==\n") && d.contains("一共 2 次") && d.contains("last line"));
    assertFalse(d, d.contains("want="));
  }
}
