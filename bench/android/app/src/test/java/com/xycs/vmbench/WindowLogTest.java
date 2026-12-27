package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.junit.Test;

/** 摘要里的「画面窗口」不写首页小图借窗口的那几行 */
public class WindowLogTest {
  private static final String REAL = "显示窗口 1240x2772（客户机画面 1080x2400 拉伸铺满，转 0 度）：已接上（连上后 3 秒）";
  private static final String STILL = "显示窗口 400x880（客户机画面 1080x2400 拉伸铺满，转 0 度）：已接上（连上后 60 秒）";
  private static final String GONE = "显示窗口已断开（连上后 61 秒）";

  private static List<String> run(String... lines) {
    return VmEngine.realWindows(Arrays.asList(lines), new HashSet<>(Collections.singleton("400x880")));
  }

  @Test
  public void stillPictureIsLeftOut() {
    assertEquals(Arrays.asList("虚拟机已连接", REAL, GONE), run("虚拟机已连接", REAL, GONE, STILL, GONE, STILL, GONE));
  }

  @Test
  public void realWindowTakesOverWhileBorrowed() {
    // 小图还没还，画面页就接上了：中间没有「断开」，后面那次断开是画面页的
    assertEquals(Arrays.asList(REAL, GONE), run(STILL, REAL, GONE));
  }

  @Test
  public void timeAndTagStripped() {
    assertEquals(REAL, VmEngine.gfxText("09:01:22.930 vmgfx: " + REAL));
    assertEquals(REAL, VmEngine.gfxText("vmgfx: " + REAL));  // 以前的日志没有时刻
    assertEquals("gfxstream: a.cpp:1 x", VmEngine.gfxText("09:01:22.930 gfxstream: a.cpp:1 x"));
    assertEquals("", VmEngine.gfxText(""));
  }

  @Test
  public void contextFailuresKeepHeadAndTail() {
    assertEquals("", VmEngine.gfxContexts("", Collections.emptyList()));
    java.util.ArrayList<String> l = new java.util.ArrayList<>();
    for (int i = 0; i < 12; i++) l.add("图形上下文：" + i);
    String all = VmEngine.gfxContexts("", l);
    assertEquals(14, all.split("\n").length);
    org.junit.Assert.assertTrue(all, all.startsWith("==图形上下文==\n") && all.endsWith("图形上下文：10\n图形上下文：11\n"));
    for (int i = 12; i < 100; i++) l.add("图形上下文：" + i);
    String some = VmEngine.gfxContexts("", l);
    org.junit.Assert.assertTrue(some, some.contains("图形上下文：3\n（中间 88 行没放）\n图形上下文：92\n") && some.endsWith("图形上下文：99\n"));
    assertEquals(15, some.split("\n").length);
    // 没有失败，但快满过：只有账
    assertEquals("现在 3 个", VmEngine.gfxContexts("现在 3 个\n", Collections.emptyList()).split("\n")[1]);
  }

  @Test
  public void shaderCountsLiveFirstThenLog() {
    assertEquals("", VmEngine.shaderLines(Collections.emptyList(), ""));
    List<String> old = Arrays.asList("着色器（连上后头一分钟）：编 1 个", "着色器：编 2 个");
    String s = VmEngine.shaderLines(old, "");  // 关机以后看日志
    org.junit.Assert.assertTrue(s, s.startsWith("==着色器==\n") && s.endsWith("\n着色器（连上后头一分钟）：编 1 个\n着色器：编 2 个\n"));
    s = VmEngine.shaderLines(old, "着色器：编 9 个");  // 开着的问渲染器，日志里那份不要
    org.junit.Assert.assertTrue(s, s.endsWith("\n着色器：编 9 个\n") && !s.contains("编 2 个"));
    assertEquals("渲染器的库没加载，不会崩", "", VmGfx.shaderStats());
  }

  @Test
  public void nothingBorrowedKeepsAll() {
    assertEquals(Arrays.asList(STILL, GONE), VmEngine.realWindows(Arrays.asList(STILL, GONE), Collections.emptySet()));
  }
}
