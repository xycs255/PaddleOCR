package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 解析器只认固定格式、认不出给「没有」、永不抛异常。 */
public class ResultParsersTest {
  @Test
  public void g0CountsUniqueIdsWithWorstWinning() {
    String t = "G0 PASS a.one ok\nG0 PASS a.two ok\nG0 FAIL a.two denied\nG0 SKIP a.three no\nG0 INFO verdict gate=A_ONLY complete=1 scope=G0A\nG0 INFO verdict gate=OTHER\nnot a g0 line\n";
    ResultParsers.G0 g = ResultParsers.g0(t);
    assertEquals(1, g.pass);
    assertEquals(1, g.fail);
    assertEquals(1, g.skip);
    assertEquals("A_ONLY", g.gate);
    assertFalse(g.qtiRan);
    assertTrue(ResultParsers.g0("G0 PASS qti.open ok\n").qtiRan);
  }

  @Test
  public void g0OfGarbageIsEmpty() {
    ResultParsers.G0 g = ResultParsers.g0(null);
    assertEquals(0, g.pass + g.fail + g.skip);
    assertEquals("none", g.gate);
    g = ResultParsers.g0("G0 \nG0 PASS\n\u0000\u0001 junk");
    assertEquals(0, g.pass + g.fail + g.skip);
  }

  @Test
  public void g0LinesKeepOnlyG0LinesAsAscii() {
    String t = "noise CANARY-9f3a71\nG0 PASS a.b 中文\u001b[0m ok\nG0 INFO x y\n";
    String s = ResultParsers.g0Lines(t, 1000);
    assertFalse(s.contains("CANARY"));
    assertTrue(s.startsWith("G0 PASS a.b"));
    for (char c : s.toCharArray()) assertTrue(c == '\n' || (c >= 0x20 && c <= 0x7e));
    assertTrue(ResultParsers.g0Lines(t, 12).length() <= 12 + 1);
  }

  @Test
  public void g2SectionParses() {
    String d = "==启动信息==\nCANARY-9f3a71\n==G2 自检==\nG2 自检 结论：通过（通过 5 失败 0 跳过 2；只含最近一次运行）\nG2 PASS egl.init ok\nG2 FAIL x.y 坏\n==画面流畅度==\navg\n";
    ResultParsers.G2 g = ResultParsers.g2(d);
    assertEquals("PASS", g.gate);
    assertEquals(5, g.pass);
    assertEquals(0, g.fail);
    assertTrue(g.lines.contains("G2 PASS egl.init ok"));
    assertFalse(g.lines.contains("CANARY"));
    assertFalse(g.lines.contains("avg"));
    assertEquals("NONE", ResultParsers.g2("==启动信息==\nx\n").gate);
    assertEquals("NONE", ResultParsers.g2(null).gate);
    assertEquals("FAIL", ResultParsers.g2("==G2 自检==\nG2 自检 结论：失败（通过 1 失败 3 跳过 0；x）\n").gate);
    assertEquals("INCOMPLETE", ResultParsers.g2("==G2 自检==\nG2 PASS a ok\n").gate);
  }

  @Test
  public void sectionStopsAtTheNextHeading() {
    String d = "a\n==甲==\n1\n2\n==乙==\n3\n";
    assertEquals("1\n2\n", ResultParsers.section(d, "甲"));
    assertEquals("3", ResultParsers.section(d, "乙").trim());
    assertNull(ResultParsers.section(d, "丙"));
    assertNull(ResultParsers.section(null, "甲"));
  }

  @Test
  public void m1AndC0() {
    String m = "同址入口（不进宿主内核）\n  310 ns\n原生系统调用（手机本身）\n  200 ns\nM1 门槛 1000 ns：通过\n";
    ResultParsers.M1 r = ResultParsers.m1(m);
    assertEquals(310, r.entryNs);
    assertEquals(200, r.nativeNs);
    assertTrue(r.pass);
    r = ResultParsers.m1("没有\n");
    assertEquals(-1, r.entryNs);
    assertFalse(r.pass);
    assertEquals(-1, ResultParsers.m1(null).entryNs);
    assertEquals(5, ResultParsers.c0("x\nC0 门槛：5/7\n")[0]);
    assertEquals(7, ResultParsers.c0("C0 门槛：5/7")[1]);
    assertNull(ResultParsers.c0("没有"));
    assertNull(ResultParsers.c0(null));
  }

  @Test
  public void stripDeviceLine() {
    assertEquals("body", ResultParsers.stripDeviceLine("body\n\nApp 版本 1.2 Android 17 SM-X"));
    assertEquals("body", ResultParsers.stripDeviceLine("body"));
    assertNull(ResultParsers.stripDeviceLine(null));
  }
}
