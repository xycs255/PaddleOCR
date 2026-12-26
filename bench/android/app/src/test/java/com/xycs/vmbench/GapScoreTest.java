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
