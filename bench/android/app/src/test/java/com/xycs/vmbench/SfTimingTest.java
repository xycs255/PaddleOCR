package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** 「合成多留一个周期」：带不带、数值，和合成服务说的几行怎么认。vinit 那边的在 android/vinit/sftiming-test.sh */
public class SfTimingTest {
  /** 各刷新率该传的周期；0 = 不带 */
  private static final int[][] TABLE = {{60, 0}, {75, 0}, {76, 13157895}, {90, 11111111}, {120, 8333333}, {144, 6944444}, {165, 6060606}, {240, 4166667}, {241, 0}, {0, 0}};

  @Test public void whoGetsIt() {
    for (int[] r : TABLE) for (int api = 29; api <= 37; api++) {
      String want = r[1] == 0 || api < 34 ? null : "vm.sf.depth=" + r[1], at = r[0] + " Hz，API " + api;
      assertEquals(at, want, SfTiming.arg(true, api, r[0]));
      assertNull(at, SfTiming.arg(false, api, r[0]));
      if (api >= 34) assertEquals("引擎把 34 以上记成 0", want, SfTiming.arg(true, 0, r[0]));
      if (want == null) continue;
      // vinit 收的范围，和它展开成的数（sftiming.h 的 sf_timing）：比一个周期长、比两个短；切回 60 Hz 也还是正的
      long p = Long.parseLong(want.substring(want.indexOf('=') + 1));
      assertTrue(at, p >= 4_000_000 && p < 13_333_333);
      long sf = (p * 3 + 1) / 2, app = p * 2 - 1_000_000, sfTight = p * 13 / 10, appTight = p * 17 / 10 - 200_000;
      assertTrue(at, sf > p && sf < 2 * p && sfTight > p && sfTight < 2 * p && app > p && appTight > p);
      assertTrue(at + "：不紧的每个窗口多拿一块缓冲，紧的不多拿", buffers(sf + app, p) == 3 && buffers(sfTight + appTight, p) == 2);
    }
    assertEquals(12_500_000, (8333333L * 3 + 1) / 2);
  }

  /** 合成服务的 getMaxAcquiredBufferCount()，从 14 和 17 的程序里反汇编看到的 */
  private static long buffers(long sum, long p) {
    return Math.max(2, (sum + p - 1) / p) - 1;
  }

  /** 按 vm.prop 的上限算也放得下：App 只传一个数 */
  @Test public void takesNoRoomFromOthers() {
    List<String> cmd = new ArrayList<>(Arrays.asList("a=b"));
    assertEquals(Collections.emptyList(), GuestDefaults.addOptional(Arrays.asList(SfTiming.arg(true, 34, 120)), cmd, Collections.emptyList()));
    assertEquals(Arrays.asList("a=b", "vm.sf.depth=8333333"), cmd);
    List<String> own = new ArrayList<>();
    GuestDefaults.addOptional(Arrays.asList(SfTiming.arg(true, 34, 120)), own, Arrays.asList("vm.sf.depth=0"));
    assertEquals("用户写了的听他的", Collections.emptyList(), own);
  }

  @Test public void theHighestThisBootUses() {
    RefreshRate.View v = new RefreshRate.View();
    v.want = 120;
    v.guest = 60;
    v.how = RefreshRate.LIVE;
    assertEquals("开机先 60，到桌面再切", 120, SfTiming.top(v));
    for (int how : new int[] {RefreshRate.REBOOT, RefreshRate.FIXED, RefreshRate.OLD, RefreshRate.GUEST}) {
      v.how = how;
      assertEquals(60, SfTiming.top(v));
    }
  }

  private static final String OUT = "           app duration:  15666666 ns\t         SF duration:  12500000 ns\n"
      + "     early app duration:  15666666 ns\t   early SF duration:  12500000 ns\n"
      + "  GL early app duration:  15666666 ns\tGL early SF duration:   9000000 ns\n"
      + "Total missed frame count: 120\n  HWC missed frame count: 7\nGPU missed frame count: 100\n";

  @Test public void readsWhatTheCompositorSays() {
    SfTiming.Seen a = SfTiming.parse(OUT);
    assertArrayEquals(new long[] {15666666, 15666666, 15666666}, a.app);
    assertArrayEquals(new long[] {12500000, 12500000, 9000000}, a.sf);
    assertArrayEquals(new long[] {120, 7, 100}, a.miss);
    assertEquals("合成服务：app 15666666、SF 12500000 纳秒，早 15666666/12500000，GL 早 15666666/9000000；系统记的漏帧 总 120、HWC 7、GPU 没赶上 100（第一次问，从它启动算起）", SfTiming.say(a, null, 0, 3));
    SfTiming.Seen b = SfTiming.parse(OUT.replace(" 120", " 125").replace(" 100", " 104"));
    assertTrue(SfTiming.say(b, a, 31, 8).endsWith("；31 秒里滑了 8 下，多了 总 5、HWC 0、GPU 没赶上 4"));
    assertTrue(SfTiming.say(a, b, 31, 8).endsWith("（比上次少：它重启过）"));
    // 有的没有：认得多少算多少
    SfTiming.Seen c = SfTiming.parse("Total missed frame count: 9\n");
    assertEquals("合成服务：没说时长；系统记的漏帧 总 9、HWC ?、GPU 没赶上 ?（第一次问，从它启动算起）", SfTiming.say(c, null, 0, 0));
    assertTrue(SfTiming.say(c, SfTiming.parse("Total missed frame count: 4\nHWC missed frame count: 1\n"), 5, 1).endsWith("多了 总 5、HWC ?、GPU 没赶上 ?"));
    for (String x : new String[] {"", "Permission Denial", "app duration: x ns SF duration: 1 ns", "Total missed frame count: 99999999999999999999"}) assertNull(x, SfTiming.parse(x));
  }

  @Test public void theSummary() {
    assertEquals("", SfTiming.section(null, null));
    assertEquals("==合成服务的时长==\n没有另外设（用系统自己的）\nx\n（「GPU 没赶上」是系统自己记的，不等于手机的显卡慢；GPU 直通时一直是 0。卡不卡看「滑动」那一节）\n", SfTiming.section(null, "x"));
    assertEquals("==合成服务的时长==\nsf timing off\n还没滑过，没问\n", SfTiming.section("sf timing off", null));
    assertTrue("日志里的字不能冒充标题", !SfTiming.section("a\n==b==", null).contains("\n==b"));
  }
}
