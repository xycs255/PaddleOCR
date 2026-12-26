package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 帧账怎么读、怎么排。行的格式是 vmgap --ledger 的 */
public class FrameLedgerTest {
  static String line(int at, int th, int run, int wait, int binder, int futex, int idle, int kern) {
    return "LED " + at + " " + th + " ms=1000 run=" + run + " wait=" + wait + " binder=" + binder + " futex=" + futex + " idle=" + idle + " disk=0 kern=" + kern + " other=0 minflt=120 majflt=0 looks=50\n";
  }

  static final String TEXT = "LED-RUN app=160 at=1700000100000\nLED-HOME com.miui.home\nLED-TH 0 surfaceflinger main 300 300\nLED-TH 1 com.android.systemui main 900 900\nLED-TH 2 com.miui.home RenderThread 1500 1522\n"
      + line(1700000000, 0, 100, 20, 0, 0, 880, 0) + line(1700000000, 1, 10, 0, 0, 0, 990, 0) + line(1700000000, 2, 0, 0, 0, 0, 1000, 0)
      + line(1700000001, 0, 300, 100, 50, 0, 500, 50) + line(1700000001, 1, 600, 50, 0, 200, 50, 100) + "LED-DONE\n";

  @Test public void reads() {
    FrameLedger f = FrameLedger.parse(TEXT);
    assertEquals(3, f.rows().size());
    assertEquals("合成器主线程", f.rows().get(0).name);
    assertEquals("在跑 20%，等核 6%，等别的进程 2%，内核里 2%；每秒缺页 120 次。最忙的一秒 " + clock() + "：在跑 30%，等核 10%，等别的进程 5%，内核里 5%", f.rows().get(0).text);
    assertEquals("系统界面主线程", f.rows().get(1).name);
    assertEquals("桌面画图线程", f.rows().get(2).name);
    assertTrue(f.rows().get(2).text, f.rows().get(2).text.startsWith("几乎都闲着"));
    String s = f.full();
    assertTrue(s, s.contains(clock() + " 系统界面主线程 在跑 600 等核 50 等锁或别的线程 200 内核里 100 闲 50 缺页 120"));
    assertEquals("闲着的不列", 3, s.substring(s.indexOf("--每一秒")).trim().split("\n").length - 1);
    assertTrue(f.section(150).length() <= 150);
  }

  private static String clock() {
    return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date(1700000001000L));
  }

  @Test public void halfLines() {
    assertNull(FrameLedger.parse("GAP-ERR ledger 没有 vmgap"));
    FrameLedger f = FrameLedger.parse("LED-RUN app=1 at=5\nLED-TH 0 surfaceflinger main 1 1\nLED 17 0 ms=10\nLED 17 9 ms=1000 run=5\nLED x 0 ms=1 run=1\nLED 18 0 ms=1000 run=5 wa");
    assertEquals(1, f.rows().size());
    assertEquals("App 重开过", true, FrameLedger.parse("LED-RUN app=1 at=5\nLED-TH 0 a main 1 1\nLED-TH 0 a main 2 2").head().contains("重开过"));
  }
}
