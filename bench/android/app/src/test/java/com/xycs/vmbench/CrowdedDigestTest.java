package com.xycs.vmbench;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** 诊断摘要里各节都写满、留给它的又最少时，「最后」和「出错行」还在：新加的节不能把它们挤出去 */
public class CrowdedDigestTest {
  private static String fill(String s, int n) {
    StringBuilder b = new StringBuilder(s);
    while (b.length() < n) b.append(" abcdefg");
    return b.substring(0, n);
  }

  /** maker = 厂商系统；fresh = 带上 v167 新加的几节 */
  static List<String> log(boolean maker, boolean fresh) {
    List<String> l = new ArrayList<>();
    for (String s : new String[] {"运行模式：", "附加内核参数：", "启动：mem=", "Kernel command line:", "Linux version", "cohost: policy", "Co-hosted layout", "Kernel image shared", "Userspace mode",
        "同址加速：", LogDigest.BOOST, RunMode.DIRECT_TITLE + "：", "同址同步：", "手机信息：", "vinit: brightness patch "}) l.add(fill(s, 300));
    if (maker) l.add("[   0.2] vinit: rom plan lines=60");
    String[] ms = {"cohost: pid 1 (init) runs co-hosted", "init: starting service 'zygote'...", "init: system_server", "init: starting service 'surfaceflinger'...",
        "vintf: Found android.hardware.graphics.composer3.IComposer/default in device VINTF", "init: sys.boot_completed=1", "开机动画结束：1", "崩溃次数：0"};
    for (int i = 0; i < ms.length; i++) l.add(fill("[  " + (10 + i) + ".0] " + ms[i], 220));
    for (int i = 0; i < 30; i++) l.add("[  20.0] cohost: pid " + (700 + i) + " (a.long.name.x" + (char) ('a' + i) + ") runs co-hosted in host pid " + (7000 + i));
    for (int i = 0; i < 9; i++) l.add("[  2" + i + ".0] " + LogDigest.MEM + fill("可用 " + (3000 - i) + " MB", 200));
    for (int i = 0; i < 4; i++) l.add("[  30.0] " + LogDigest.MEM + fill(LogDigest.TRIM + "：", 200));
    for (int i = 1; i < 14; i++) l.add(SlideLog.PREFIX + SlideLogTest.line(i, 180, 20 + i, "app:3,gpu:4", 90).replace("come=16.7", "come=8.3"));
    l.add("[  31.0] bpfloader: " + fill("Kernel eBPF JIT failure", 200));
    if (fresh) {
      l.add("[  31.0] " + LogDigest.CAP + fill("给 6144，先用 3904", 600));
      for (int i = 0; i < 4; i++) l.add("[  31." + i + "] " + LogDigest.WARN + fill("说 App 占得太多", 250));
      for (int i = 0; i < 4; i++) l.add("[  31." + i + "] " + LogDigest.WEIGH + fill("140 个进程", 250));
      l.add("[  32.0] " + GuestWifi.TAG + fill("已连上", 300));
      l.add("[  32.0] " + fill("um_wifi: ", 300));
      for (int i = 0; i < 9; i++) l.add("[  33.0] cohost: stall ms=" + (900 + i) + " cpu=3 at=" + fill("a_function_with_a_long_name", 80) + " steal=300 irqs_off=1");
      l.add(NetSteps.PHONE + "Wi-Fi，经过 VPN：是，手机确认能上网：是");
      String[] w = {"查到 4 代理假地址 连上 1 加密断开 30", "查不到 4758", "查到 4 连不上 4000", "查到 4 连上 1 加密证书不对 9", "没等到", "查到 4 连上 1 加密通 9", "查到 4 连上 1 加密没回话 9"};
      l.add(NetSteps.PREFIX + NetSteps.line(w));
      l.add("vmnet: level=info msg=" + fill(LogDigest.Names.BAD + ".cn 12 次", 300));
      l.add("vmnet: level=info msg=DNS：手机系统的解析器正常（4ms）");
    }
    if (fresh) {
      for (int i = 0; i < 11; i++) l.add(AppOpens.PREFIX + "com.example.a.long.name.app" + (char) ('a' + i) + " cold=1 ms=" + (600 + i) + " bind=70 pid=" + (900 + i) + " at=12:00:0" + i % 10);
      l.add(SlideCompare.PREFIX + fill("缓冲挑法（pick_old 1/0）：看不出差别。旧的每 100 次刷新少 6.0 次；", 700));
      l.add(CrashWatch.STORM + "com.example.crash 30 10");
    }
    for (int i = 0; i < 3000; i++) {
      String x = "" + (char) ('a' + i % 26) + (char) ('a' + i / 26 % 26) + (char) ('a' + i / 676);
      l.add("[  " + (40 + i / 100) + ".0] " + (i % 7 == 0 ? "init: Service 'svc" + x + "' (pid " + i + ") received signal 6" : i % 11 == 0 ? "E/w" + x + ": failed 失败 " + x : fill("w" + x + " all different", 120)));
    }
    if (maker) for (int t = 70; t < 79; t++) PerfDigestTest.report(l, t, true);
    l.add("[  80.0] init: the very last line");
    return l;
  }

  static String digest(List<String> l, int reserve) {
    return LogDigest.digest(l, fill("手机", 200), VmEngine.ERR_LINE, reserve, null, 0);
  }

  private static int size(String d, String from, String to) {
    int a = d.indexOf(from), z = to == null ? d.length() : d.indexOf(to, a);
    return a < 0 || z < 0 ? -1 : z - a;
  }

  @Test public void theEndIsAlwaysThere() {
    for (boolean maker : new boolean[] {false, true}) {
      for (int reserve : new int[] {0, 8000, 11000, 12000, 13000, 16000}) {
        String d = digest(log(maker, true), reserve);
        StringBuilder more = new StringBuilder("==别的段==\n");
        if (reserve >= 11000) more.append(EXTRA);
        while (more.length() < reserve - 120) more.append("x yy zzz\n");
        // 和 VmEngine.digestNow 一样：插进别的段，看卡顿的几节挪到前面，再压到总长以内
        String all = LogDigest.fit(LogDigest.front(LogDigest.insertTop(d, more.toString())));
        for (String s : new String[] {d, all}) {
          String who = maker + " " + reserve + " " + s.length() + "\n" + s;
          assertTrue(who, s.length() <= LogDigest.MAX_CHARS);
          assertFalse(who, s.contains("超长截断"));
          assertTrue(who, s.contains("init: the very last line\n==出错行==\n共 "));
          assertTrue("最后几行 " + who, size(s, "==最后 ", "==出错行==") >= 800);
          assertTrue("出错行 " + who, size(s, "==出错行==", null) >= 800);
          assertTrue("崩溃线索 " + who, size(s, "==崩溃线索==", "==时间空档==") >= 700);
          assertTrue("比一比 " + who, s.contains(SlideCompare.PREFIX + "缓冲挑法（pick_old 1/0）：看不出差别"));
          for (String t : new String[] {"滑动", "点开应用", "虚拟机有核停住", "手机网络解析不了的域名", "手机的网络", "手机内存", "里程碑", maker ? LogDigest.PERF_NAME : "滑动"}) assertTrue(t + " " + who, s.contains("\n==" + t + "==\n"));
        }
      }
    }
  }

  /** v175 加长的两节，真机上大概这么长：排在「启动信息」前面，由调用方插进来 */
  private static final String EXTRA = SfTiming.section("sf timing ok period=8333333 sf=12500000 app=15666666 tight=0",
      fill("合成服务：app 15666666、SF 12500000 纳秒", 210), fill("合成服务画了谁（只看停手那一刻）：8 层", 300))
      + "==" + LogDigest.Kills.TITLE + "==\n" + fill("杀了 23 个，约第 181–193 秒", 60) + "\n" + fill("理由：", 80) + "\n" + fill("（虚拟机自己腾内存杀的", 60) + "\n";

  /** 这两节自己也会让：真超了从后面的行去起，头一行都在；合成服务的「画了谁」也在，让的是时长 */
  @Test public void theNewSectionsYieldToo() {
    StringBuilder b = new StringBuilder(LogDigest.insertTop(digest(log(true, true), 0), EXTRA));
    b.insert(b.indexOf("==崩溃线索==") + 9, fill("x y\n", 26_000).replace(" abcdefg abcdefg", " abc\n"));  // 不让的一节特别长
    String s = LogDigest.fit(b.toString());
    assertTrue(s, s.length() <= LogDigest.MAX_CHARS);
    assertTrue(s, s.contains("\nsf timing ok period=8333333") && s.contains("\n杀了 23 个，约第 181–193 秒") && !s.contains("虚拟机自己腾内存杀的") && s.contains("\n合成服务画了谁（只看停手那一刻）：8 层") && !s.contains("合成服务：app"));
    assertTrue(s, s.contains("init: the very last line\n==出错行==\n共 ") && s.contains(SlideCompare.PREFIX));
  }

  /** 地方够的时候一节都不用让 */
  @Test public void nothingYieldsWhenThereIsRoom() {
    String d = digest(log(true, true), 0);
    assertFalse(d, d.contains("篇幅不够，后面的略"));
  }

  /** 启动信息多了 Wi-Fi 两行，真机上那一节本来就快满了：排最后的亮度补丁那行还要在 */
  @Test public void wifiDoesNotPushTheBrightnessLineOut() {
    List<String> l = new ArrayList<>();
    int[] real = {40, 120, 700, 600, 200, 45, 85, 90, 45, 180, 130};  // PLR110 那份日志里前面十一行的长短
    String[] k = {"运行模式：", "附加内核参数：", "启动：mem=", "Kernel command line:", "Linux version", "cohost: policy", "Co-hosted layout", "Kernel image shared", "Userspace mode", "同址加速：", LogDigest.BOOST};
    for (int i = 0; i < k.length; i++) l.add(fill(k[i], real[i]));
    l.add("vinit: brightness patch ok");
    assertTrue(LogDigest.digest(l, "", null).contains("vinit: brightness patch ok"));
    l.add(fill(GuestWifi.TAG, 300));
    l.add(fill("um_wifi: ", 300));
    String d = LogDigest.digest(l, "", null);
    d = d.substring(0, d.indexOf("==里程碑=="));
    assertTrue(d, d.contains("\n" + GuestWifi.TAG) && d.contains("\num_wifi: ") && d.contains("vinit: brightness patch ok"));
  }
}
