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
    assertEquals("", SfTiming.section(null, null, null));
    assertEquals("==合成服务的时长==\n没有另外设（用系统自己的）\nx\n（「GPU 没赶上」是系统自己记的，不等于手机的显卡慢；GPU 直通时一直是 0。卡不卡看「滑动」那一节）\n", SfTiming.section(null, "x", null));
    assertEquals("==合成服务的时长==\nsf timing off\n还没滑过，没问\n", SfTiming.section("sf timing off", null, null));
    String two = SfTiming.section(null, "x", "画了谁\n==启动信息==");
    assertTrue(two, two.contains("\n画了谁 = =启动信息= =\nx\n（「GPU"));
    assertTrue("日志里的字不能冒充标题", !SfTiming.section("a\n==b==", null, "z").contains("\n==b"));
  }

  /** 合成服务说的一层；写法是从三份程序里的格式串拼出来的，不是手机上抄来的 */
  private static String out(String ptr, String name, boolean force, String comp) {
    return "  - Output Layer " + ptr + "(" + name + ")\n        Region visibleRegion (this=" + ptr + ", count=1)\n    [  0,   0, 1080, 2376]\n"
        + "        forceClientComposition=" + force + " clearClientTarget=false displayFrame=[0 0 1080 2376] sourceCrop=[0.000000 0.000000 1080.000000 2376.000000] bufferTransform=0 (0) dataspace=BT709 sRGB Full range (142671872) override buffer=0x0 \n"
        + "      hwc: layer=0x08b4000079 " + (comp == null ? "" : "composition=" + comp + " ") + "\n";
  }

  private static String layer14(String name, int blur, String regions, String color) {
    return "* Layer 0xb40000712(" + name + ")\n      isSecure=false geomUsesSourceCrop=true geomLayerBounds=[0.000000 0.000000 1080.000000 2376.000000] shadowRadius=0.000000 \n"
        + "      blend=PREMULTIPLIED (2) alpha=1.000000 backgroundBlurRadius=" + blur + " \n" + regions
        + "      composition type=DEVICE (2) \n      buffer: buffer=0xb4 \n      isOpaque=false dataspace=BT709 (1) colorTransform=" + color + " caching hint=Enabled \n";
  }

  private static final String SAME = "[[1.000,0.000,0.000,0.000][0.000,1.000,-0.000,0.000][0.000,0.000,1.000,0.000][0.000,0.000,0.000,1.000]]",
      GREY = "[[0.300,0.300,0.300,0.000][0.590,0.590,0.590,0.000][0.110,0.110,0.110,0.000][0.000,0.000,0.000,1.000]]";
  /** 安卓 14：模糊、颜色变换在「* Layer」那几段里，圆角没有 */
  private static final String L14 = "Composition layers\n" + layer14("a", 0, "", SAME) + layer14("b", 30, "", GREY)
      + layer14("c", 0, "      blurRegions {\n           {radius=20u, cornerRadii=[1.000000, 1.000000, 1.000000, 1.000000], alpha=1.000000, rect=[0, 0, 9, 9]\n      }\n", SAME)
      + out("0xb1", "Wallpaper BBQ wrapper#57", false, "DEVICE (2)") + out("0xb2", "StatusBar#81", true, "CLIENT (1)") + out("0xb3", "4f1a2b3 com.a.b/com.a.b.Main#99", false, "CLIENT (1)");

  private static String snap(int id, boolean visible, String why, String more) {
    return "  Layer [" + id + "] x#" + id + "\n    " + (visible ? "visible" : "invisible") + " reason=" + why + "\n    bounds={0,0,1080,2376} toDisplayTransform={tx=0,ty=0}\n" + more + "    input{(0x0) touchableRegion={0,0,1080,2376}}\n";
  }

  /** 安卓 16：模糊在「visible reason=」那行，有才写；一加的多一行圆角 */
  private static String l16(boolean oplus) {
    return "\nComposition list\n" + snap(1, true, " buffer=12 frame=3 alpha=1", oplus ? "    cornerRadius=0\n" : "") + snap(2, true, " buffer=13 alpha=0.5 backgroundBlurRadius=60 blurRegions.size()=0", oplus ? "    cornerRadius=36.5\n" : "")
        + snap(3, false, "hidden by parent or layer flag backgroundBlurRadius=9", "")
        + out("0xc1", "Wallpaper#1", false, "DEVICE (2)") + out("0xc2", "NavigationBar0#2", true, "CLIENT (1)") + out("0xc3", "Dim#3", false, "SOLID_COLOR (3)") + out("0xc1", "Wallpaper#1", false, "DEVICE (2)");
  }

  /** 安卓 17：Output Layer 里 hwc 前面多几段 */
  private static final String L17 = "\nComposition list (top to bottom)\n" + snap(1, true, " buffer=12 alpha=1 blurRegions.size()=2", "    opaqueRegion={0,0,1080,2376} \n") + snap(2, true, " buffer=13", "")
      + out("0xd1", "A#1", false, "DEVICE (2)").replace("\n      hwc", "\n      appLuts: \n      generatedLuts: \n      hwc") + out("0xd2", "B#2", false, null);

  private static String told(String s) {
    SfTiming.Layers l = SfTiming.layers(s);
    return l == null ? null : SfTiming.say(l, 1, l.mine);
  }

  @Test public void whoDrawsEachLayer() {
    String head = "合成服务画了谁（只看停手那一刻）：";
    assertEquals(head + "3 层，主机画 1、自己画 2（它自己定的 1、主机要它画的 1）；圆角 ?、模糊 2、颜色变换 1 层（? = 这一版不写）；自己画的：StatusBar、com.a.b.Main", told(L14));
    assertEquals("重复写的那一层只数一次", head + "3 层，主机画 2、自己画 1（它自己定的 1、主机要它画的 0）；圆角 ?、模糊 1、颜色变换 ? 层（? = 这一版不写）；自己画的：NavigationBar0", told(l16(false)));
    assertTrue(told(l16(true)), told(l16(true)).contains("；圆角 1、模糊 1、颜色变换 ? 层"));
    assertEquals(head + "2 层，主机画 1、自己画 0；没说谁画的 1；圆角 ?、模糊 1、颜色变换 ? 层（? = 这一版不写）", told(L17));
    for (String x : new String[] {"", OUT, "Permission Denial", "  - Output Layer", "      hwc: composition=CLIENT (1)"}) assertNull(x, SfTiming.layers(x));
    assertEquals("前面的数还是一样认", 120, SfTiming.parse(OUT + L14).miss[0]);
    // 名字里什么都可能有；说出错的弹窗不能让摘要当成崩溃
    assertEquals("出错的弹窗", SfTiming.brief("Application Error: Fatal signal 11"));
    assertEquals("没有名字的", SfTiming.brief("#12"));
    assertEquals("Surface(name=x)/ - animation-leash", SfTiming.brief("Surface(name=x)/@0x1f2e - animation-leash#7"));
    assertTrue(SfTiming.brief(new String(new char[300]).replace('\0', 'z')).length() <= 41);
  }

  /** 命令真的留下了要的那些行，不要的（几十行区域、整棵树）没带回来 */
  @Test public void theProbeKeepsThoseLines() throws Exception {
    for (String s : new String[] {L14, l16(false), l16(true), L17}) {
      Process p = new ProcessBuilder("sh", "-c", "dumpsys() { cat; }\n" + SfTiming.PROBE).redirectErrorStream(true).start();
      try (java.io.OutputStream o = p.getOutputStream()) {
        o.write((OUT + s).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
      StringBuilder b = new StringBuilder();
      try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
        for (String l; (l = r.readLine()) != null; ) b.append(l).append('\n');
      }
      assertEquals(told(s), told(b.toString()));
      assertArrayEquals(SfTiming.parse(OUT).miss, SfTiming.parse(b.toString()).miss);
      assertArrayEquals(SfTiming.parse(OUT).sf, SfTiming.parse(b.toString()).sf);
      assertTrue(b.toString(), !b.toString().contains("visibleRegion") && !b.toString().contains("bounds="));
    }
  }

  /** 每次都是自己画的那一层才点名；重开一次从头数 */
  @Test public void theLayerThatIsAlwaysDrawnHere() {
    SfTiming.Watch w = new SfTiming.Watch(null);
    String a = w.count(SfTiming.layers(L14)), b = w.count(SfTiming.layers(L14.replace("StatusBar#81", "Popup#82").replace("Main#99", "Main#120"))), c = w.count(SfTiming.layers(l16(false)));
    assertTrue(a, !a.contains("问了"));
    assertTrue(b, b.endsWith("；问了 2 次，每次都自己画的：com.a.b.Main；这次自己画的：Popup、com.a.b.Main"));
    assertTrue(c, c.endsWith("；问了 3 次，每次都自己画的：没有；这次自己画的：NavigationBar0"));
    w.boot();
    assertEquals(a, w.count(SfTiming.layers(L14)));
    assertTrue("一样的不写两遍", w.count(SfTiming.layers(L14)).endsWith("；问了 2 次，每次都自己画的：StatusBar、com.a.b.Main，这次也就这些"));
    assertTrue(w.count(SfTiming.layers(L17)).endsWith("；问了 3 次，每次都自己画的：没有"));
  }

  /** 层多、名字长：进摘要要截短，截掉的只能是名字。几层、圆角模糊、每次都有的头几个还在 */
  @Test public void longNamesDoNotPushTheNumbersOut() {
    StringBuilder b = new StringBuilder(snap(1, true, " buffer=1 backgroundBlurRadius=60", "    cornerRadius=36.5\n"));
    String[] names = {"com.example.maker.launcher/com.example.maker.launcher.Launcher", "StatusBar", "NavigationBar0", "com.android.systemui.ImageWallpaper", "ScreenDecorOverlayBottomAndMoreWords", "InputMethodWindowOfSomething", "Taskbar"};
    for (int i = 0; i < names.length; i++) b.append(out("0xe" + i, names[i] + "#" + i, true, "CLIENT (1)"));
    SfTiming.Watch w = new SfTiming.Watch(null);
    String l = null;
    for (int i = 0; i < 3; i++) l = w.count(SfTiming.layers(b + out("0xf" + i, (char) ('A' + i) + "TransientWindowWithQuiteALongName", false, "CLIENT (1)")));
    assertTrue(l, l.length() > SfTiming.WHO + 30);
    String[] d = SfTiming.section("sf timing ok period=8333333 sf=12500000 app=15666666 tight=0", "合成服务：app 1、SF 2 纳秒", l).split("\n");
    assertTrue(d[2], d[2].length() <= SfTiming.WHO + 1 && d[1].length() + d[2].length() + 2 <= 280);
    assertTrue(d[2], d[2].contains("8 层，主机画 0、自己画 8（它自己定的 7、主机要它画的 1）；圆角 1、模糊 1、颜色变换 ? 层") && d[2].contains("；问了 3 次，每次都自己画的：com.example.maker.launcher.Launcher、StatusBar、"));
  }
}
