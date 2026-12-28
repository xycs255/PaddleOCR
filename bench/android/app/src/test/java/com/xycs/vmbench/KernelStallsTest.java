package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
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

  /** 补丁 0193：停住时别的核在对内核映射做什么 */
  @Test public void whatWasDoneToTheKernelsMappings() {
    List<String> l = new ArrayList<>();
    l.add("[    1.0] Linux version 7.2");
    l.add(line(50, 221, "kvm_catch_up", 3, 1) + " kvm=full kvm_ms=219 entries=0 pages=21034 calls=26120");
    l.add(line(51, 180, "kvm_catch_up", 3, 1) + " kvm=lap kvm_ms=170 entries=12 pages=300 calls=400");
    l.add(line(52, 170, "shrink_node", 3, 0) + " kvm=replay kvm_ms=60 entries=4000 pages=0 calls=3900");
    l.add(line(53, 160, "x", 3, 0) + " kvm=sync kvm_ms=62 entries=0 pages=26000 calls=6500");
    l.add(line(54, 150, "y", 3, 0) + " kvm=other kvm_ms=61 entries=0 pages=1 calls=1");
    l.add(line(55, 140, "z", 3, 0) + " kvm=full kvm_ms=");  // 断在半行：停顿照记，后面的不要
    String d = digest(l);
    assertTrue(d, d.contains("内核记下 6 次，加起来 1021 毫秒，最长 221 毫秒（太密的时候不会全记），其中 5 次当时有核在改内核自己的映射。最长的 5 次：\n"
        + "50.0 秒：停 221 毫秒，核 2，在 kvm_catch_up，手机没让它跑的有 3 毫秒，关着中断；当时有核把内核映射整个重来 219 毫秒，因为落后太多（21034 页，26120 次宿主调用）\n"));
    assertTrue(d, d.contains("；当时有核把内核映射整个重来 170 毫秒，因为记录转了一圈（300 页，400 次宿主调用）\n"));
    assertTrue(d, d.contains("；当时有核在补做别的进程撤掉的内核映射 60 毫秒（4000 条，3900 次宿主调用）\n"));
    assertTrue(d, d.contains("；当时有核在改内核映射 62 毫秒（26000 页，6500 次宿主调用）\n"));
    assertTrue(d, d.contains("；当时在改内核映射 61 毫秒（other）\n"));
  }

  /** App 在后台时整台一起停、时间全被手机拿走的，是手机暂停了我们。v173 的真行；前后台那两行是 HostWatch 写的样子 */
  @Test public void pausedByThePhoneIsNotAStutter() {
    String say = "。App 在后台，手机暂停了我们，不是卡顿\n";
    List<String> l = new ArrayList<>();
    l.add("[    1.0] Linux version 7.2");
    l.add("[  136.9] cohost: stall ms=105 cpu=0 at=os_map_memory~ steal=104 irqs_off=1");
    l.add(LogDigest.frontLog(236.8, false));
    l.add("[  239.7] cohost: stall ms=1228 cpu=1 at=hand steal=1226 irqs_off=0");
    l.add("[  240.7] cohost: stall ms=300 cpu=1 at=hand steal=200 irqs_off=0");
    l.add(LogDigest.frontLog(311.4, true));
    l.add("[  311.6] cohost: stall ms=400 cpu=2 at=idle steal=400 irqs_off=0");
    l.add("[  320.0] cohost: stall ms=500 cpu=2 at=idle steal=500 irqs_off=0");
    String d = digest(l);
    assertTrue(d, d.contains("239.7 秒：停 1228 毫秒，核 1，在 hand，手机没让它跑的有 1226 毫秒" + say));
    assertTrue("停着停着回到前台的也算", d.contains("311.6 秒：停 400 毫秒，核 2，在 idle，手机没让它跑的有 400 毫秒" + say));
    assertTrue("在前台的不算", d.contains("320.0 秒：停 500 毫秒，核 2，在 idle，手机没让它跑的有 500 毫秒\n"));
    assertTrue("多半不是手机拿走的不算", d.contains("240.7 秒：停 300 毫秒，核 1，在 hand，手机没让它跑的有 200 毫秒\n"));
    assertTrue(d, d.contains("136.9 秒：停 105 毫秒，核 0，在 os_map_memory~，手机没让它跑的有 104 毫秒，关着中断\n"));
    assertFalse("别的节里没有", d.contains("App 前后台"));
    // 又开了一次机：以前的前后台不算。新的一行可能比虚拟机的头一行先到
    l.add(LogDigest.frontLog(330, false));
    for (int first = 0; first < 2; first++) {
      List<String> x = new ArrayList<>(l);
      if (first == 1) x.add(LogDigest.frontLog(0.5, false));
      x.add("[    1.0] Linux version 7.2");
      x.add("[    9.0] cohost: stall ms=1000 cpu=2 at=idle steal=1000 irqs_off=0");
      assertEquals(first == 1, digest(x).contains("手机没让它跑的有 1000 毫秒" + say));
    }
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
