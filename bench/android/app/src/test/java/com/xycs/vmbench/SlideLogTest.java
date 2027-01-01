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
  static final String LINE = "v=3 n=3 ms=1008 hold=499 real=1 want=60 got=60 miss=2 drop=0 same=0 crowd=3 idle=0 pause=0:0 unk=0 cut=0 lates=1 "
      + "miss2=2 want2=60 cover=0 rest=0:0 miss3=2 want3=60 skip=0 late=0.0,0.0 pace=locked,-1500,2900,0,0 "
      + "gap=16.7/16.7/41.7/41.7 first=25 come=16.7 see=11 hz=60/120/120/60 part=0.0/0.0,1.0/1.0,0.0/0.0 why=gpu:1 bad=341:41.7:gpu:16.7:0.2:1.0:0.5:33.0:3.3:8.0:8.0:1";

  /** 同一次滑动，v174 的写法 */
  static final String V2 = LINE.replace("v=3 ", "v=2 ").replace("rest=0:0 miss3=2 want3=60 skip=0 ", "").replace(":8.0:8.0:1", "");

  /** 同一次滑动，v173 以前的写法 */
  static final String OLD = V2.replace("v=2 ", "").replace("lates=1 miss2=2 want2=60 cover=0 late=0.0,0.0 pace=locked,-1500,2900,0,0 ", "late=1 ");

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
    assertTrue(t, t.contains("、等上屏、应用交了几帧）\n 341：41.7｜16.7 0.2 1 0.5 33 3.3 1｜显卡"));
  }

  /** v174 起多了几样，late 换了意思；老的行照样认，别的数一个不变 */
  @Test public void oldAndNewLines() {
    SlideLog.Slide a = SlideLog.parse(OLD), b = SlideLog.parse(V2);
    assertEquals(1, a.late);
    assertEquals(1, b.late);
    assertEquals(-1, a.miss2);
    assertEquals(-1, a.want2);
    assertTrue(Double.isNaN(a.lateMid) && !a.locked && a.marginUs == -1);
    assertTrue(b.miss2 == 2 && b.want2 == 60 && b.cover == 0 && b.locked && b.phaseUs == -1500 && b.marginUs == 2900 && b.lateMid == 0 && b.lateP90 == 0);
    SlideLog x = new SlideLog(), y = new SlideLog();
    x.add(OLD);
    y.add(V2);
    assertEquals("", x.timing());
    assertEquals(x.lines(), y.lines().stream().filter(s -> !s.equals(y.timing())).collect(java.util.stream.Collectors.toList()));
    y.add(V2.replace("miss2=2", "miss2=0").replace("cover=0 late=0.0,0.0", "cover=3 late=-4.2,1.5").replace("pace=locked,-1500,2900", "pace=free,0,-1"));
    y.add(V2.replace("late=0.0,0.0", "late=-6.0,0.4").replace("-1500,2900", "1200,-1"));
    y.add(OLD);
    assertTrue(text(y), text(y).contains("\n画完比期限晚（中位/九成，负的是提前）-4.2/0.4 毫秒；说不清的帧按时刻补上再数：该有 180，至少少 4，被盖住 3；跟着手机的 vsync 2/3 次（最近挪 1.2 毫秒，余量没量到）\n"));
    SlideLog z = new SlideLog();
    z.add(LINE.replace("late=0.0,0.0", "late=-").replace("pace=locked,-1500,2900", "pace=free,0,-1"));
    assertTrue(z.timing(), z.timing().equals("说不清的帧按时刻补上再数：该有 60，至少少 2，被盖住 0；跟着手机的 vsync 0/1 次"));
    for (String bad : new String[] {"late=0.0 ", "late=x,1 ", "late= "}) assertNull(bad, SlideLog.parse(LINE.replace("late=0.0,0.0 ", bad)));
    assertNull(SlideLog.parse(LINE.replace("pace=locked,-1500,2900,0,0 ", "pace=locked ")));
  }

  /** v174 魅族 22 的五下，原文（l174） */
  private static final String[] V174 = {
      "v=2 n=25 ms=739 hold=289 real=1 want=84 got=68 miss=16 drop=0 same=0 crowd=0 idle=0 pause=0:0 unk=1 cut=0 lates=3 miss2=16 want2=84 cover=1 late=-2.5,0.2 pace=locked,3552,6552 gap=8.3/8.3/124.3/124.3 first=-1 come=8.4 see=11 hz=120/120/120/120 part=0.0/0.0,0.5/1.0,0.0/0.0 why=app:1,comp:2 bad=275:124.3:comp:126.8:0.0:0.4:0.5:0.9:11.5,125:16.6:comp:11.3:0.0:0.5:0.3:0.9:14.7,76:16.6:app:9.3:0.1:0.3:0.5:1.8:15.8",
      "v=2 n=30 ms=1325 hold=314 real=1 want=122 got=77 miss=46 drop=0 same=0 crowd=0 idle=0 pause=0:0 unk=1 cut=0 lates=2 miss2=46 want2=122 cover=0 late=-1.4,-0.0 pace=locked,2538,3641 gap=8.3/8.3/248.6/248.6 first=-1 come=8.3 see=11 hz=120/120/120/120 part=0.0/0.0,0.5/1.2,0.0/0.0 why=comp:2 bad=339:248.6:comp:251.0:0.0:0.4:0.3:1.0:13.9,588:149.2:comp:150.5:0.0:1.0:0.5:0.9:11.9",
      "v=2 n=48 ms=620 hold=289 real=1 want=68 got=53 miss=15 drop=0 same=0 crowd=0 idle=0 pause=0:0 unk=0 cut=0 lates=1 miss2=15 want2=68 cover=0 late=-1.3,0.4 pace=locked,3217,3274 gap=8.3/8.3/132.7/132.7 first=65 come=8.4 see=11 hz=120/120/120/120 part=0.0/0.0,0.5/1.0,0.0/0.0 why=comp:1 bad=446:132.7:comp:131.1:0.0:0.6:0.3:1.1:12.7",
  };
  /** v170 一加的一下，原文：GPU 直通，看不到应用交帧 */
  private static final String V170 =
      "n=62 ms=296 hold=48 real=1 want=28 got=26 miss=2 drop=0 same=0 crowd=0 idle=0 pause=0:0 unk=1 cut=0 late=2 gap=8.3/8.3/16.6/16.6 first=-1 come=8.6 see=00 hz=120/120/120/120 part=0.0/0.0,0.3/0.5,0.0/2.9 why=guest:1,draw:1 bad=271:16.6:draw:6.3:0.0:9.5:0.4:0.8:15.9,72:16.6:guest:19.2:0.0:0.4:0.3:0.9:12.1";

  /** 要是 V174 那两下的大空档里应用一帧没交，v175 会这样写 */
  private static String resting(String v2, int places, int times, int miss, int want) {
    return v2.replace("v=2 ", "v=3 ").replace(" late=", " rest=" + places + ":" + times + " miss3=" + (miss - times) + " want3=" + (want - times) + " skip=1 late=")
        .replaceAll("(\\d+:[\\d.]+:comp(?::[\\d.]+){6})", "$1:-1.0:7.9:0");
  }

  /** 老行照读，一个字不变；新的行里「说不清」的只在括号里说，头一个数和顺不顺还是老算法 */
  @Test public void restingIsSaidBesideTheOldNumber() {
    SlideLog old = new SlideLog(), neu = new SlideLog();
    for (String s : V174) old.add(s);
    old.add(V170);
    assertEquals(4, old.count());
    assertEquals("", old.clues());
    assertTrue(old.verdict(), old.verdict().startsWith("卡：每 100 次刷新少 26.2 次新画面，主要是应用画好了"));
    assertFalse(text(old), text(old).contains("应用交了几帧"));
    neu.add(resting(V174[0], 1, 14, 16, 84));
    neu.add(resting(V174[1], 2, 46, 46, 122));
    neu.add(V174[2]);
    neu.add(V170);
    assertEquals(old.lost(), neu.lost(), 0);
    assertTrue(neu.verdict(), neu.verdict().startsWith("卡：每 100 次刷新少 26.2 次新画面（其中 3 处空了一大段、应用一帧没交，不算它们是 7.9），主要是应用画好了"));
    assertTrue(text(neu), text(neu).contains("\n应用交了、合成却隔了一拍以上 2 次\n"));
    SlideLog.Slide s = SlideLog.parse(resting(V174[0], 1, 14, 16, 84));
    assertTrue(s.rests == 1 && s.rested == 14 && s.miss3 == 2 && s.want3 == 70 && s.skip == 1 && s.miss == 16);
    assertTrue(s.bad.get(0).fresh == -1 && s.bad.get(0).before == 7.9 && s.bad.get(0).flushes == 0);
    assertEquals("老样子的明细也认", -1, s.bad.get(2).flushes);
    assertTrue(SlideLog.parse(V170).rests == -1 && SlideLog.parse(V170).skip == -1 && SlideLog.parse(V174[0]).bad.get(0).flushes == -1);
    // 看不到应用交帧：skip 是 -1，不许加进去，说清楚
    SlideLog blind = new SlideLog();
    blind.add(LINE.replace("skip=0", "skip=-1").replace("see=11", "see=01"));
    assertTrue(text(blind), text(blind).contains("\n1 次看不到应用交帧，松手后停下的也算成少了\n"));
    for (String bad : new String[] {"rest=1 ", "rest=x:1 "}) assertNull(bad, SlideLog.parse(LINE.replace("rest=0:0 ", bad)));
    assertNull(SlideLog.parse(LINE.replace("miss3=2 ", "")));
  }

  /** App 接在后面的两个数：读盘缺页多的那一半漏得多不多 */
  @Test public void faultsBesideLostFrames() {
    SlideLog l = new SlideLog();
    l.add(LINE + " flt=12 avail=2345");
    assertEquals("应用交了、合成却隔了一拍以上 0 次；手机读盘缺页每下中位 12、最多 12；手机可用最少 2345 MB", l.clues());
    assertTrue(SlideLog.parse(LINE).faults == -1 && SlideLog.parse(LINE).avail == -1 && SlideLog.parse(LINE + " avail=9").faults == -1);
    assertEquals(3.3, SlideLog.parse(LINE + " flt=12 avail=2345").bad.get(0).phone, 0);
    for (int i = 0; i < 9; i++) l.add(LINE.replace("miss=2", "miss=" + (i < 4 ? 0 : 6)) + " flt=" + (i < 4 ? i : 900 + i) + " avail=" + (3000 - i));
    assertTrue(l.clues(), l.clues().contains("手机读盘缺页每下中位 904、最多 908，少的一半每 100 次少 0.7、多的一半少 10；手机可用最少 2345 MB"));
    // 都一样多：没有两半可比
    l = new SlideLog();
    for (int i = 0; i < 9; i++) l.add(LINE + " flt=0");
    assertTrue(l.clues(), l.clues().endsWith("手机读盘缺页每下中位 0、最多 0"));
  }

  /** 渲染器画一帧的三份：新的行里有，老的没有，两种都认 */
  @Test public void whereTheRenderersTimeGoes() {
    SlideLog l = new SlideLog();
    String old = LINE.replace(" part=0.0/0.0,1.0/1.0,0.0/0.0", "");
    assertNull(SlideLog.parse(old).part);
    l.add(old);
    assertFalse(text(l), text(l).contains("等显卡"));
    l.add(LINE.replace("part=0.0/0.0,1.0/1.0,0.0/0.0", "part=0.0/7.5,1.2/2.0,6.4/9.0"));
    assertEquals(6.4, SlideLog.parse(LINE.replace("1.0/1.0,0.0/", "1.0/1.0,6.4/")).part[4], 0);
    assertTrue(text(l), text(l).contains("\n渲染器画一帧（每次的中位、九成，取居中的，毫秒）：等空缓冲 0/7.5，CPU 1.2/2，等显卡 6.4/9\n"));
    l.add(LINE);
    l.add(LINE);
    assertTrue(l.draws(), l.draws().endsWith("等空缓冲 0/0，CPU 1/1，等显卡 0/0"));
    assertNull("断了的", SlideLog.parse(LINE.replace(",0.0/0.0", ",0.0")));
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

  /** v166 PLR110 的 13 次滑动，原文 */
  private static final String[] V166 = {
      "n=1 ms=1089 hold=88 real=1 want=57 got=27 miss=30 drop=0 same=8 crowd=0 idle=0 pause=0:0 unk=0 cut=0 late=7 gap=16.6/58.0/207.1/207.1 first=161 come=18.2 see=01 hz=60/120/120/60 why=app:4,guest:3 bad=410:207.1:app:199.8:0.1:1.0:0.9:0.1:16.8,617:207.1:app:208.4:0.0:0.8:0.5:1.1:15.2,351:58.0:app:61.3:0.0:0.4:0.4:1.2:9.6,302:49.7:guest:49.5:0.1:0.5:0.6:0.7:12.8,211:33.1:guest:38.2:0.1:0.3:0.7:0.9:10.9",
      "n=2 ms=749 hold=80 real=1 want=41 got=41 miss=5 drop=0 same=0 crowd=4 idle=0 pause=0:0 unk=0 cut=0 late=5 gap=16.6/24.9/24.9/24.9 first=-1 come=16.7 see=11 hz=60/120/120/60 why=app:1,beat:4 bad=459:24.9:beat:19.1:0.0:0.3:0.5:1.3:17.0,426:24.9:beat:18.4:0.0:0.7:0.7:0.9:17.4,542:24.9:beat:20.2:0.0:0.5:0.5:1.2:16.2,691:24.9:beat:17.9:0.0:0.5:0.4:1.3:17.0,658:24.9:app:21.9:0.1:0.6:0.5:1.3:14.1",
      "n=3 ms=871 hold=72 real=1 want=52 got=52 miss=8 drop=0 same=0 crowd=7 idle=0 pause=0:0 unk=0 cut=0 late=8 gap=16.6/24.9/24.9/24.9 first=-1 come=16.1 see=11 hz=60/120/120/60 why=app:3,beat:5 bad=365:24.9:app:22.8:0.0:0.7:0.3:1.3:11.6,456:24.9:beat:23.6:0.5:1.3:0.3:1.1:15.6,83:24.9:beat:19.1:0.0:1.1:0.3:1.3:15.9,117:24.9:beat:19.6:0.0:0.8:0.4:1.2:15.9,249:24.9:app:20.6:0.0:1.0:0.7:1.0:14.6",
      "n=4 ms=700 hold=104 real=1 want=42 got=71 miss=0 drop=0 same=0 crowd=58 idle=0 pause=0:0 unk=10 cut=0 late=0 gap=8.3/8.3/16.6/16.6 first=30 come=8.3 see=10 hz=60/120/120/60 why=-",
      "n=5 ms=688 hold=88 real=1 want=42 got=78 miss=0 drop=0 same=0 crowd=72 idle=0 pause=0:0 unk=3 cut=0 late=0 gap=8.3/8.3/16.6/16.6 first=-1 come=8.3 see=10 hz=60/120/120/60 why=-",
      "n=6 ms=923 hold=104 real=1 want=53 got=94 miss=0 drop=0 same=4 crowd=81 idle=0 pause=0:0 unk=11 cut=0 late=0 gap=8.3/8.3/16.6/16.6 first=-1 come=8.2 see=10 hz=60/120/120/60 why=-",
      "n=7 ms=1126 hold=112 real=1 want=65 got=109 miss=2 drop=0 same=1 crowd=90 idle=0 pause=0:0 unk=10 cut=0 late=2 gap=8.3/8.3/24.9/24.9 first=48 come=8.4 see=10 hz=60/120/120/60 why=comp:1,beat:1 bad=661:24.9:comp:28.1:0.0:0.4:0.3:1.3:9.2,993:24.9:beat:16.9:0.0:3.1:0.6:3.2:13.2",
      "n=8 ms=499 hold=80 real=1 want=30 got=47 miss=0 drop=0 same=0 crowd=34 idle=0 pause=0:0 unk=6 cut=0 late=0 gap=8.3/16.6/16.6/16.6 first=-1 come=8.5 see=10 hz=60/120/120/60 why=-",
      "n=9 ms=951 hold=88 real=1 want=54 got=58 miss=13 drop=0 same=0 crowd=25 idle=0 pause=0:0 unk=1 cut=0 late=11 gap=16.6/24.9/49.7/49.7 first=64 come=13.5 see=11 hz=60/120/120/60 why=app:4,comp:6,beat:1 bad=611:49.7:comp:49.9:0.7:0.3:0.3:1.3:11.0,694:41.5:comp:43.5:0.0:0.9:0.4:1.1:11.1,802:33.2:comp:35.8:0.0:0.4:1.0:0.6:10.0,329:33.2:app:32.0:0.1:0.3:0.5:1.0:14.9,138:24.9:comp:24.5:0.0:0.7:1.3:0.3:11.9",
      "n=10 ms=438 hold=56 real=1 want=26 got=26 miss=8 drop=0 same=0 crowd=11 idle=0 pause=0:0 unk=0 cut=0 late=7 gap=16.6/24.9/49.7/49.7 first=-1 come=14.5 see=11 hz=60/120/120/60 why=app:3,comp:4 bad=73:49.7:comp:45.7:0.0:0.3:0.3:1.3:16.2,239:33.2:comp:33.5:0.0:1.1:0.3:1.3:13.0,372:24.9:app:25.4:0.0:0.3:0.3:1.3:13.6,272:24.9:comp:26.3:0.0:0.4:0.6:0.9:12.3,297:24.9:comp:27.4:0.1:0.8:0.4:0.9:9.6",
      "n=11 ms=1415 hold=685 real=1 want=85 got=63 miss=40 drop=0 same=0 crowd=15 idle=0 pause=0:0 unk=3 cut=0 late=27 gap=16.6/33.1/215.4/215.4 first=-1 come=17.6 see=11 hz=60/120/120/60 why=app:8,comp:11,beat:8 bad=495:215.4:comp:214.9:0.1:0.5:0.3:5.9:10.1,379:58.0:comp:64.1:0.1:0.5:0.3:1.3:9.0,113:33.2:comp:29.5:0.0:0.5:0.3:1.1:17.5,934:33.2:comp:26.2:0.3:0.5:0.6:0.8:16.3,1050:33.2:app:30.0:0.0:0.3:0.2:1.4:16.0",
      "n=12 ms=892 hold=161 real=1 want=53 got=26 miss=33 drop=0 same=0 crowd=3 idle=0 pause=0:0 unk=1 cut=0 late=15 gap=24.9/49.8/215.4/215.4 first=-1 come=25.1 see=11 hz=60/120/120/60 why=app:7,comp:7,beat:1 bad=676:215.4:comp:217.3:0.1:1.0:1.2:0.1:11.3,560:74.7:comp:78.9:0.2:0.4:0.4:1.2:12.1,510:49.8:comp:44.6:0.0:2.1:0.3:0.0:16.1,461:49.7:comp:48.0:0.0:0.4:0.6:0.9:11.3,129:41.5:app:42.8:0.4:1.1:0.4:1.1:12.7",
      "n=13 ms=1021 hold=112 real=1 want=60 got=40 miss=31 drop=0 same=1 crowd=7 idle=0 pause=0:0 unk=1 cut=0 late=21 gap=24.9/49.7/66.3/66.3 first=-1 come=19.9 see=11 hz=60/120/120/60 why=app:8,comp:10,queue:1,beat:2 bad=582:66.3:comp:63.8:0.1:0.5:0.3:1.3:13.9,217:58.1:comp:60.6:0.0:0.3:0.3:1.3:9.8,60:58.0:comp:62.5:0.1:0.3:1.0:0.6:11.1,814:49.7:app:43.4:0.3:0.8:7.6:0.0:10.0,889:41.5:comp:40.2:0.0:0.5:0.7:0.7:15.1"
  };

  /** 有的滑动其实是 120，记的都是 60：两种算法都给，不猜哪几次 */
  @Test public void bothRatesWhenTheRecordIsWrong() {
    SlideLog l = new SlideLog();
    for (String s : V166) l.add(s);
    String t = text(l);
    assertTrue(t, t.contains("每 100 次刷新少 25.8 次新画面"));
    assertTrue(t, t.contains("\n刷新率记的不可信：按记下的算，每 100 次刷新少 25.8 次；都按手机屏幕的算，少 42–44 次。哪几次是哪种，这里分不出来\n"));
    assertTrue(t.length() + "", t.length() <= SlideLog.MAX);
    // 记得对的不说
    for (int hz : new int[] {60, 120}) {
      l = new SlideLog();
      for (int i = 0; i < 3; i++) l.add(LINE.replace("come=16.7", hz == 60 ? "come=16.7" : "come=8.4").replace("hz=60/120/120/60", "hz=" + hz + "/120/120/" + hz));
      assertFalse(text(l), text(l).contains("不可信"));
    }
    l = new SlideLog();  // 手机也是 60：没有第二个数可说
    l.add(LINE.replace("come=16.7", "come=8.3").replace("hz=60/120/120/60", "hz=60/60/60/60"));
    assertFalse(text(l), text(l).contains("不可信"));
  }

  /** v167 PLR110：手机 120。前三次虚拟机真的是 90，后一次记着 90、其实是 120 */
  @Test public void ninetyOnA120ScreenIsUnevenNotLost() {
    SlideLog l = new SlideLog();
    String s = "n=100 ms=462 hold=48 real=1 want=38 got=38 miss=12 drop=0 same=0 crowd=0 idle=0 pause=0:0 unk=0 cut=0 late=12 gap=8.3/16.6/16.6/16.6 first=56 come=11.0 see=11 hz=90/120/120/90 why=app:3,phone:4,beat:5";
    l.add(s);
    l.add(s.replace("n=100", "n=101").replace("want=38 got=38 miss=12", "want=24 got=24 miss=8").replace("come=11.0", "come=11.5").replace("unk=0", "unk=1"));
    l.add(s.replace("n=100", "n=102").replace("want=38 got=38 miss=12", "want=66 got=66 miss=22"));
    l.add(s.replace("n=100", "n=60").replace("want=38 got=38 miss=12", "want=73 got=88 miss=6").replace("come=11.0", "come=8.3").replace("unk=0", "unk=9"));
    assertTrue(text(l), text(l).contains("\n3 次里虚拟机 90、手机 120：该有 128，少了 42，其中 42 次每一帧都上了屏，只是一步长一步短\n"));
    // 真的少了的不算进去；手机也是 90、或者正好是一半，没有这一行
    l = new SlideLog();
    l.add(s.replace("got=38", "got=30"));
    assertTrue(text(l), text(l).contains("少了 12，其中 4 次每一帧"));
    for (String h : new String[] {"90/90/90/90", "60/120/120/60", "90/90/120/90"}) {
      l = new SlideLog();
      l.add(s.replace("hz=90/120/120/90", "hz=" + h).replace("come=11.0", h.startsWith("60") ? "come=16.7" : "come=11.0"));
      assertFalse(text(l), text(l).contains("每一帧都上了屏"));
    }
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
    l.add(LINE.replace("real=1", "real=0").replace("first=25", "first=-1").replace(":33.0:3.3:", ":-1.0:-1.0:"));
    String t = text(l);
    assertTrue(t, t.contains("手机丢 拿不到"));
    assertTrue(t, t.contains("手指动到画面动 拿不到"));
    assertTrue(t, t.contains("真正上屏的时刻手机没说"));
    assertTrue(t, t.contains("0.5 拿不到 拿不到 1｜显卡"));
    assertEquals("手机没说，按交给手机的时刻算", l.table()[6][1]);
    assertTrue(l.table()[1][1].contains("拿不到"));
  }

  /** 只留最近 10 次加合计，最坏的情形也不超过 1500 字 */
  @Test public void keepsItShort() {
    SlideLog l = new SlideLog();
    for (int i = 1; i <= 500; i++)
      l.add(line(i, 1180, i == 77 ? 1100 : 400, "app:120,comp:101,guest:33,queue:102,draw:103,gpu:104,window:105,phone:106,drop:107,beat:108", 1234.5)
          .replace("hz=60/120", "hz=" + (60 + i % 2) + "/120")
          .replace("n=" + i + " ", "v=3 n=" + i + " ").replace("late=", "lates=")
          .replace(" gap=", " miss2=400 want2=1180 cover=300 rest=9:300 miss3=100 want3=880 skip=" + (i % 9 == 0 ? -1 : 99) + " late=-123.4,-123.4 pace=locked,-12345,12345 gap=")
          .replaceAll("(app:33.0:0.2:1.0:0.5:-1.0:3.3)", "$1:123.4:123.4:99") + ",2:9.9:app:9.9:9.9:9.9:9.9:9.9:9.9:9.9:9.9:9".repeat(3) + " flt=" + i * 1000 + " avail=12345");  // 每一行都要写刷新率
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

  /** 滑的时候有程序在反复崩：结论后面跟一句。不在那段时间里的不说 */
  @Test public void somethingKeptCrashingMeanwhile() {
    SlideLog l = new SlideLog();
    l.add(LINE, 150);
    l.storm("com.a.b 35 10", 200);  // 说的是 190 到 200 秒
    assertFalse(text(l), text(l).contains("反复崩"));
    l.storm("com.upuphone.starrynet 33 10", 155);
    l.storm("com.a.c 21 10", 155);
    l.storm("坏的 一行", 155);
    l.storm("com.a.b 5 0", 155);
    String s = "这时有程序在反复崩（每秒 3.3 次），会拖慢整机，先治它再看流畅度：com.upuphone.starrynet";
    assertEquals("排在结论后面", s, l.lines().get(1));
    l = new SlideLog();
    l.storm("com.a.b 33 10", 155);
    assertTrue(l.lines().isEmpty());
  }

  @Test public void theDigestTellsWhatKeptCrashing() {
    String slide = SlideLog.PREFIX + LINE, storm = CrashWatch.STORM + "com.upuphone.starrynet 33 10";
    String d = LogDigest.digest(java.util.Arrays.asList("[  100.0] a", storm, "[  102.0] b", slide, "[  103.0] c"), "手机", null);
    assertTrue(d, d.contains("这时有程序在反复崩（每秒 3.3 次）"));
    assertFalse("记的那一行不进别的节", d.contains(CrashWatch.STORM));
    // 停掉它的那一眼也记这一行：以后再滑，它已经不崩了
    d = LogDigest.digest(java.util.Arrays.asList("[  100.0] a", storm, "[  111.0] b", slide, "[  112.0] c"), "手机", null);
    assertFalse(d, d.contains("这时有程序"));
    d = LogDigest.digest(java.util.Arrays.asList("[  100.0] a", storm, "[  204.0] b", slide, "[  205.0] c"), "手机", null);
    assertFalse(d, d.contains("这时有程序"));
    d = LogDigest.digest(java.util.Arrays.asList("[  100.0] a", slide, "[  205.0] c"), "手机", null);
    assertFalse(d, d.contains("这时有程序"));
  }
}
