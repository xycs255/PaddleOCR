package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** 事件日志 → 点开一次一行 → 诊断摘要的「点开应用」。事件和 cohost: launch 的行都是真机日志里抄的 */
public class AppOpensTest {
  private static final String EVENTS = "--------- beginning of events\n"
      + "12-28 03:40:41.847   742   784 I am_proc_start: [0,1209,1000,com.android.settings,top-activity,{com.android.settings/com.android.settings.FallbackHome}]\n"
      + "12-28 03:40:42.100   742  1247 I am_proc_bound: [0,1209,com.android.settings]\n"
      + "12-28 03:40:42.853   742   774 I wm_activity_launch_time: [0,6094679,com.android.settings/.FallbackHome,1280]\n"
      + "12-28 03:41:47.635   742   774 I wm_activity_launch_time: [0,74883390,com.android.dialer/.DialtactsActivity,644]\n"
      + "12-28 03:42:46.633   742   784 I am_proc_start: [0,15425,10208,com.meizu.flyme.calculator,next-top-activity,{com.meizu.flyme.calculator/com.meizu.flyme.calculator.CalculatorActivity}]\n"
      + "12-28 03:42:46.659   742   784 I am_proc_start: [0,20542,10080,com.flyme.systemuitools,restart,com.flyme.systemuitools]\n"
      + "12-28 03:42:46.703   742  2510 I am_proc_bound: [0,15425,com.meizu.flyme.calculator]\n"
      + "12-28 03:42:46.738   742  1258 I am_proc_bound: [0,20542,com.flyme.systemuitools]\n"
      + "12-28 03:42:47.235   742   774 I wm_activity_launch_time: [0,79089291,com.meizu.flyme.calculator/.CalculatorActivity,657]\n"
      + "12-28 03:42:49.820   742   774 I wm_activity_launch_time: [0,216379359,com.meizu.flyme.calculator/.SettingsActivity,67]\n"
      + "12-28 03:43:30.650   742   784 I am_proc_start: [0,19280,1000,com.meizu.connectivitysettings,next-top-activity,{com.meizu.connectivitysettings/com.meizu.connectivitysettings.Settings$MzLocationSettingsActivity}]\n"
      + "12-28 03:43:35.376   742   774 I wm_activity_launch_time: [0,84738214,com.meizu.connectivitysettings/.Settings$MzLocationSettingsActivity,838]\n";

  private static List<String> read(String log, Set<String> seen) {
    List<String> l = new ArrayList<>();
    for (AppOpens.One o : AppOpens.parse(log, seen)) l.add(o.line());
    return l;
  }

  @Test public void whatTheEventLogSays() {
    Set<String> seen = new HashSet<>();
    assertEquals("[com.android.settings cold=1 ms=1280 bind=253 pid=1209 at=03:40:42, com.android.dialer cold=0 ms=644 bind=-1 pid=0 at=03:41:47, "
        + "com.meizu.flyme.calculator cold=1 ms=657 bind=70 pid=15425 at=03:42:47, com.meizu.flyme.calculator cold=0 ms=67 bind=-1 pid=0 at=03:42:49, "
        + "com.meizu.connectivitysettings cold=0 ms=838 bind=-1 pid=0 at=03:43:35]", read(EVENTS, seen).toString());  // 最后一个：进程四秒前就起好了
    // 下一次从 15 秒前读起：认过的不再算；进程早先读到过的，这次补上显示出来的那行还是冷的
    assertEquals("[]", read(EVENTS, seen).toString());
    // 安卓 16 的 QPR 多一项；只起了进程、没显示出来的不算；过半夜；老系统是 am_ 开头
    assertEquals("[com.sukisu.nova cold=1 ms=2049 bind=-1 pid=12158 at=00:00:01]", read(
        "12-27 23:59:59.550  6306  6362 I am_proc_start: [0,12158,10317,com.sukisu.nova,top-activity,{com.sukisu.nova/com.sukisu.nova.ui.X},NULL]\n"
        + "12-27 23:59:59.700  6306  6362 I am_proc_start: [0,12280,10256,com.google.android.youtube,top-activity,{com.google.android.youtube/com.google.android.youtube.app.honeycomb.Shell$HomeActivity},NULL]\n"
        + "12-28 00:00:01.515  6306  6337 I am_activity_launch_time: [0,196141403,com.sukisu.nova/.ui.X,2049]\n", seen).toString());
    for (String x : new String[] {"", "x", "12-28 00:00:01.515  1  1 I wm_activity_launch_time: [0,1,com.x/.Y,abc]", "12-28 00:00:01.515  1  1 I wm_activity_launch_time: [0"}) assertTrue(x, read(x, seen).isEmpty());
  }

  @Test public void aLineComesBackTheSame() {
    for (String l : read(EVENTS, new HashSet<>())) assertEquals(l, AppOpens.read(l).line());
    assertNull(AppOpens.read("com.x cold=2 ms=1 bind=-1 pid=0 at="));
    assertNull(AppOpens.read("com.x 1 毫秒"));
  }

  @Test public void whereTheNextReadBegins() {
    assertEquals("12-28 03:42:45.000", AppOpens.Watch.back("12-28 03:43:00"));
    assertEquals("12-31 23:59:50.000", AppOpens.Watch.back("01-01 00:00:05"));
    assertNull(AppOpens.Watch.back("x"));
  }

  private static String section(List<String> l) {
    String d = LogDigest.digest(l, null, VmEngine.ERR_LINE);
    int a = d.indexOf("==点开应用==\n");
    return a < 0 ? "" : d.substring(a, d.indexOf("\n==", a));
  }

  @Test public void theDigest() {
    List<String> l = new ArrayList<>();
    l.add("[    1.0] Linux version 7.2");
    l.add(AppOpens.PREFIX + "com.old cold=1 ms=9 bind=1 pid=5 at=01:00:00");
    l.add("[   90.0] reboot: Restarting system");
    l.add("[    1.0] Linux version 7.2");
    assertEquals("上一次开机的不算", "", section(l));
    // v170a 的真行，进程号对得上的接在后面
    l.add("[   20.2] cohost: launch 1 pid 1887 .apps.wellbeing at 14.673s: faults one 216/4ms run 76/2ms zero 57/0ms cow 649/12ms file 589/79ms ref 701/8ms other 1/0ms slow 122/966ms; sync 18ms lock 0ms; hands 396/38ms waits 396/1352ms; threads 18 forks 0; all: forks 229 execs 227; cpu 220ms by 2004ms");
    l.add("[   20.2] cohost: launch 2 pid 1895 d.process.acore at 14.712s: faults one 334/7ms run 105/3ms zero 43/0ms cow 764/16ms file 387/18ms ref 757/10ms other 10/0ms slow 15/356ms; sync 44ms lock 3ms; hands 845/61ms waits 845/1684ms; threads 22 forks 0; all: forks 231 execs 232");
    l.add(AppOpens.PREFIX + "com.google.android.apps.wellbeing cold=1 ms=900 bind=60 pid=1887 at=03:40:42");
    l.add(AppOpens.PREFIX + "com.b cold=1 ms=700 bind=-1 pid=1895 at=03:40:43");
    for (int ms : new int[] {300, 100, 200}) l.add(AppOpens.PREFIX + "com.b cold=0 ms=" + ms + " bind=-1 pid=0 at=03:40:44");
    l.add(AppOpens.PREFIX + "com.c cold=0 ms=5000 bind=-1 pid=0 at=03:40:45");
    l.add(AppOpens.PREFIX + "坏的一行");
    assertEquals("==点开应用==\n从系统收到「打开」到画出第一帧的毫秒数，写的是最近一次。冷 = 进程是现起的。隔一阵才读一次，会漏\n"
        + "com.google.android.apps.wellbeing：冷 1 次 900，起进程 60，头两秒所有线程一共等核 1352、用 CPU 220\n"
        + "com.b：冷 1 次 700，头两秒所有线程一共等核 1684；热 3 次 200（中位 200）\ncom.c：热 1 次 5000", section(l));
    for (int i = 0; i < 30; i++) l.add(AppOpens.PREFIX + "com.x" + i + " cold=1 ms=" + (1000 + i) + " bind=5 pid=" + (3000 + i) + " at=03:40:44");
    String s = section(l);
    assertEquals("一共 12 行", 13, s.split("\n").length);
    assertTrue(s, s.contains("\ncom.x29：冷 1 次 1029") && s.endsWith("（还有 23 个应用没列）"));
    String all = LogDigest.digest(l, null, VmEngine.ERR_LINE);
    assertFalse("别的节里没有", all.contains(AppOpens.PREFIX));
  }
}
