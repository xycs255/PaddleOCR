package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import org.junit.Test;

/** 过没过线怎么判：只认空手机的基线，样本不够、跳得厉害都写不稳 */
public class GapScoreTest {
  private static final int IDLE = GapScore.IDLE, BUSY = GapScore.BUSY, VM = GapScore.VM;

  private static GapScore.Res res(GapScore g, String k) {
    return g.result(GapScore.find(k));
  }

  /** 每轮 {空手机, 开着虚拟机的手机, 虚拟机} */
  private static GapScore runs(String key, String unit, double[]... p) {
    GapScore g = new GapScore();
    for (int i = 0; i < p.length; i++) {
      g.add("GAP " + key + " " + p[i][0] + " " + unit, i, IDLE);
      g.add("GAP " + key + " " + p[i][1] + " " + unit, i, BUSY);
      g.add("[  12.3] GAP " + key + " " + p[i][2] + " " + unit, i, VM);
    }
    return g;
  }

  private static GapScore.Res vs(String key, String unit, double idle, double... vm) {
    double[][] p = new double[vm.length][];
    for (int i = 0; i < vm.length; i++) p[i] = new double[] {idle, idle, vm[i]};
    return res(runs(key, unit, p), key);
  }

  private static GapScore frames(String key, int rounds, long hb, long vb, long n) {
    GapScore g = new GapScore();
    for (int i = 0; i < rounds; i++) {
      g.add("GAP " + key + " " + 100.0 * hb / n + " pct " + hb + " " + n, i, IDLE);
      g.add("GAP " + key + " " + 100.0 * vb / n + " pct " + vb + " " + n, i, VM);
    }
    return g;
  }

  /** 开着虚拟机的手机被拖慢了，拿它比就过线（1.10 倍），拿空手机比过不了（1.32 倍）。只认后一个 */
  @Test public void onlyTheIdlePhoneCounts() {
    double[] r3 = {100, 120, 132};
    GapScore g = runs("launch_p50", "ms", r3, r3, r3);
    GapScore.Res r = res(g, "launch_p50");
    assertEquals(1.32, r.ratio, 1e-9);
    assertEquals(1.1, r.busyRatio, 1e-9);
    assertEquals(GapScore.FAIL, r.mark);
    assertEquals("真机 100ms，虚拟机 132ms，1.32 倍", GapScore.numbers(r));
    assertTrue(g.render(), g.render().contains("对开着虚拟机的手机 1.10 倍") && g.drift().contains("起新进程 +20%"));
    double[] near = {100, 102, 110};
    assertEquals("差 2% 不写", "", runs("launch_p50", "ms", near, near, near).drift());
    g = new GapScore();
    for (int i = 0; i < 4; i++) {
      g.add("GAP launch_p50 100 ms", i, BUSY);
      g.add("GAP launch_p50 100 ms", i, VM);
    }
    assertEquals(GapScore.NONE, res(g, "launch_p50").mark);
    assertTrue(g.render(), g.render().contains("没判 起新进程") && g.render().contains("虚拟机关着时的手机只有 0 轮"));
  }

  @Test public void ratios() {
    GapScore.Res r = vs("mem_copy1", "MB/s", 20000, 10000, 10000, 10000);
    assertEquals("越大越好的反过来除", 2, r.ratio, 1e-9);
    assertEquals(GapScore.FAIL, r.mark);
    assertEquals("本来就很小的只看差多少", GapScore.PASS, vs("file_small", "us", 5, 12, 12, 12).mark);
    assertEquals("两轮不判", GapScore.NONE, vs("cpu_one", "Mops", 600, 600, 600).mark);
    assertEquals(GapScore.NOISY_MARK, vs("cold_p50", "ms", 300, 390, 510, 380).mark);
    assertEquals("离线很远时跳也照样判", GapScore.FAIL, vs("cold_p50", "ms", 300, 900, 1300, 700).mark);
    assertEquals(GapScore.PASS, vs("touch_p50", "ms", 20, 24, 25, 26).mark);
    assertEquals(GapScore.NOISY_MARK, vs("touch_p50", "ms", 20, 25, 28, 33).mark);
    assertEquals(GapScore.FAIL, vs("touch_p50", "ms", 20, 40, 42, 41).mark);
    assertEquals("网络只看够不够用", GapScore.PASS, vs("net_down", "MB/s", 4000, 300, 280, 310).mark);
  }

  @Test public void longFramesNeedEnoughFrames() {
    GapScore.Res r = res(frames("frame_load_big", 3, 0, 4, 3600), "frame_load_big");
    assertEquals("一轮多 4 帧，在线边上", GapScore.NOISY_MARK, r.mark);
    assertEquals(100.0 * 12 / 10800, r.vm, 1e-9);
    r = res(frames("frame_load_big", 3, 0, 1, 1200), "frame_load_big");
    assertEquals("帧数不够：写不稳，不硬判", GapScore.NOISY_MARK, r.mark);
    assertTrue(r.why, r.why.contains("帧数不够"));
    assertEquals(GapScore.PASS, res(frames("frame_load_big", 3, 1, 1, 7200), "frame_load_big").mark);
    assertEquals(GapScore.FAIL, res(frames("frame_load_big", 3, 0, 40, 3600), "frame_load_big").mark);
    assertEquals(GapScore.PASS, res(frames("scroll_miss", 3, 0, 10, 3600), "scroll_miss").mark);
    assertEquals(GapScore.FAIL, res(frames("scroll_miss", 3, 25, 95, 3600), "scroll_miss").mark);
    GapScore g = frames("scroll_miss", 3, 0, 10, 3600);
    g.add("GAP scroll_miss 0.27 pct 10 3600", 2, VM);
    assertEquals("同一轮来两遍不加两遍", 100.0 * 30 / 10800, res(g, "scroll_miss").vm, 1e-9);
  }

  /** 虚拟机的 FLUSH 是空的：它的「落盘」只到手机的页缓存，看着比真机快也不能算过线 */
  @Test public void aSyncThatNeverReachesTheFlashIsNotJudged() {
    for (String k : new String[] {"file_sync4k_p50", "file_sync4k_p99"})
      for (double vm : new double[] {0.1, 100}) {
        GapScore g = runs(k, "ms", new double[] {1, 1, vm}, new double[] {1, 1, vm}, new double[] {1, 1, vm});
        assertEquals(GapScore.NONE, res(g, k).mark);
        assertTrue(g.render(), g.render().startsWith("虚拟机 / 虚拟机关着时的手机：还没有能判的") && g.render().contains("虚拟机里的落盘现在不会真写到手机闪存，不能比") && !g.render().contains(" 倍，"));
        assertFalse("两个数照写，倍数不写", GapScore.numbers(res(g, k)).contains("倍"));
      }
    assertEquals("不落盘的照样判", GapScore.PASS, vs("file_rand4k", "ns", 300, 200, 200, 200).mark);
  }

  /** 手机这边的安装包大，起进程以后装载得慢；这一段把差距盖住了就不能写过线 */
  @Test public void aBigApkOnThePhoneCannotHideTheGap() {
    for (String k : new String[] {"cold", "cold_heavy"}) {
      GapScore g = new GapScore();
      for (int i = 0; i < 3; i++) {
        g.add("GAP " + k + "_p50 600 ms", i, IDLE);  // 其中 400 在装载
        g.add("GAP " + k + "_p50 620 ms", i, VM);  // 其中 200 在装载
      }
      assertEquals("旧的一份没有分开的数：照原来的判", GapScore.PASS, res(g, k + "_p50").mark);
      for (int i = 0; i < 3; i++) {
        g.add("GAP " + k + "_rest_p50 200 ms", i, IDLE);
        g.add("GAP " + k + "_rest_p50 420 ms", i, VM);
      }
      GapScore.Res r = res(g, k + "_p50");
      assertEquals(GapScore.NOISY_MARK, r.mark);
      assertTrue(r.why, r.why.contains("真机 200ms，虚拟机 420ms"));
      assertEquals("不单独列一行", 1, g.results().size());
      assertTrue(g.render(), g.render().contains("手机这边用的是大安装包，会偏慢，实际差距比这里大"));
      GapScore ok = new GapScore();
      for (int i = 0; i < 3; i++)
        for (int side : new int[] {IDLE, VM}) {
          ok.add("GAP " + k + "_p50 " + (side == VM ? 620 : 600) + " ms", i, side);
          ok.add("GAP " + k + "_rest_p50 " + (side == VM ? 420 : 400) + " ms", i, side);
        }
      assertEquals(GapScore.PASS, res(ok, k + "_p50").mark);
    }
    GapScore g = runs("touch_p50", "ms", new double[] {20, 20, 24}, new double[] {20, 20, 24}, new double[] {20, 20, 24});
    assertTrue(g.render(), g.render().contains("会略微低估"));
  }

  /** 帧的统计丢了几条的地方，多半就是卡的地方：照样数漏了几帧，丢得多就不判 */
  @Test public void lostFrameReports() {
    NearBenchActivity.Frames f = new NearBenchActivity.Frames(10);
    f.add(1000, 5, 7);  // 开始以前丢的不管
    f.add(1010, 5, 0);
    f.add(1030, 5, 0);
    assertEquals("2 1 0 0", f.drawn + " " + f.lost + " " + f.big + " " + f.missed);
    f.add(1130, 5, 4);  // 十个周期里来了一帧、丢了四条统计：漏了五个
    assertEquals("7 6 1 4", f.drawn + " " + f.lost + " " + f.big + " " + f.missed);
    f.add(1160, 5, 2);  // 丢的两条都是准时的
    assertEquals("10 6 1 6", f.drawn + " " + f.lost + " " + f.big + " " + f.missed);
    f.add(1160, 5, 3);
    assertEquals("不会倒着数", 6, f.lost);
    assertEquals(5, f.ms.size());

    for (int side : new int[] {IDLE, VM}) {
      GapScore g = frames("scroll_miss", 3, 0, 10, 3600);
      for (int i = 0; i < 3; i++) for (int s : new int[] {IDLE, VM}) g.add("GAP scroll_p95 9 ms", i, s);
      g.add("GAP-DROP 36 3600", 0, side);
      g.add("GAP-DROP x 1", 1, side);
      g.add("GAP-DROP 5", 1, side);
      g.add("GAP-DROP 9 3", 1, side);
      assertEquals("正好百分之一还算", GapScore.PASS, res(g, "scroll_miss").mark);
      g.add("GAP-DROP 90 3600", 1, side);
      g.add("GAP-DROP 0 3600", 2, side);
      for (String k : new String[] {"scroll_miss", "scroll_p95"}) {
        assertEquals(GapScore.NOISY_MARK, res(g, k).mark);
        assertTrue(res(g, k).why, res(g, k).why.contains((side == VM ? "虚拟机" : "手机") + "最多 2.5%"));
      }
    }
    assertEquals("别的项不管", GapScore.PASS, res(frames("frame_load_miss", 3, 0, 1, 7200), "frame_load_miss").mark);
  }

  /** 60 帧的屏幕和 120 帧的屏幕没法比漏帧 */
  @Test public void differentRefreshRates() {
    GapScore g = frames("scroll_miss", 3, 25, 95, 3600);
    g.add("GAP-HZ 120", 0, IDLE);
    g.add("GAP-HZ 60", 0, VM);
    assertEquals(GapScore.NONE, res(g, "scroll_miss").mark);
    assertTrue(g.render(), g.render().contains("手机 120 Hz，虚拟机 60 Hz"));
    g.add("GAP-HZ 119", 1, VM);
    assertEquals("差一点点不算", GapScore.FAIL, res(g, "scroll_miss").mark);
  }

  @Test public void junkIsIgnored() {
    GapScore g = new GapScore();
    for (String s : new String[] {"GAP", "GAP cpu_one x Mops", "GAP cpu_one 5 ns", "GAP cpu_one -1 Mops", "GAP cpu_one 0 Mops", "GAP nope 1 ms", "GAP scroll_miss 1 pct 9 3", "GAP scroll_miss 1 pct a 3", "GAP-HZ x", "hello"})
      g.add(s, 0, VM);
    assertEquals(0, res(g, "cpu_one").rounds + res(g, "scroll_miss").rounds);
    assertTrue(g.results().isEmpty());
    for (int i = 0; i < 3; i++) g.add("GAP-ERR 网络 connect: refused", i, VM);
    assertEquals("一样的只写一遍", 1, g.errors().size());
    HashSet<String> seen = new HashSet<>();
    for (GapScore.Line l : GapScore.LINES) {
      assertTrue(l.key, seen.add(l.key) && GapScore.lineText(l).length() > 2);
      assertFalse(l.key, GapScore.lineText(l).contains("×"));
    }
  }
}
