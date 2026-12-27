package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** 内核的「cohost: stall」行 → 诊断摘要的「虚拟机有核停住」 */
public class KernelStallsTest {
  private static String line(double at, int ms, String where, int steal, int off) {
    return String.format(java.util.Locale.ROOT, "[%7.1f] cohost: stall ms=%d cpu=2 at=%s steal=%d irqs_off=%d", at, ms, where, steal, off);
  }

  private static String digest(List<String> l) {
    return LogDigest.digest(l, null, VmEngine.ERR_LINE, 0, Collections.emptyList(), 0);
  }

  @Test public void theLongestFive() {
    List<String> l = new ArrayList<>();
    l.add("[    1.0] Linux version 7.2");
    int[] ms = {120, 215, 101, 367, 130, 140, 74};
    for (int i = 0; i < ms.length; i++) l.add(line(50 + i, ms[i], i == 3 ? "watchdog_timer_fn+0x1c/0x300" : "shrink_node", i, i % 2));
    String d = digest(l);
    assertTrue(d, d.contains("==虚拟机有核停住==\n一次说的是一个核，别的核照走。内核记下 7 次，加起来 1147 毫秒，最长 367 毫秒（太密的时候不会全记）。最长的 5 次：\n"
        + "53.0 秒：停 367 毫秒，核 2，在 watchdog_timer_fn+0x1c/0x300，手机没让它跑的有 3 毫秒，关着中断\n"
        + "51.0 秒：停 215 毫秒，核 2，在 shrink_node，手机没让它跑的有 1 毫秒，关着中断\n55.0 秒：停 140 毫秒"));
    assertFalse(d, d.contains("停 101 毫秒") || d.contains("停 74 毫秒"));
    assertFalse("函数名不能当成崩溃", d.contains("cohost: stall ms=367"));
    String f = LogDigest.front(d);
    assertTrue(f, f.indexOf("==虚拟机有核停住==") < f.indexOf("==启动信息=="));
  }

  @Test public void onlyTheLastBootAndOnlyWhenThereIsOne() {
    List<String> l = new ArrayList<>();
    l.add("[    1.0] Linux version 7.2");
    assertFalse(digest(l).contains("有核停住"));
    l.add("[   50.0] a");
    l.add(line(51, 300, "x", 0, 0));
    l.add("[    1.0] Linux version 7.2");
    l.add(line(9, 150, "do idle", 20, 0));
    l.add("[   10.0] cohost: stall ms=abc cpu=2 at=x");  // 写坏的、断在半行的不要
    l.add("[   10.0] cohost: stall ms=9");
    String d = digest(l);
    assertTrue(d, d.contains("内核记下 1 次，加起来 150 毫秒，最长 150 毫秒（太密的时候不会全记）：\n9.0 秒：停 150 毫秒，核 2，在 do idle，手机没让它跑的有 20 毫秒\n"));
  }
}
