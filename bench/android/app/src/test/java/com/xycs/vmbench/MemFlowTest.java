package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** {@link MemFlow} 跑腿的那一半：和内核用文件说话、日志、开关、关掉以后换老办法、出错以后自己关掉。内核是这里假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MemFlowTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private SharedPreferences prefs;
  private File ctl, proc;
  private MemFlow m;
  private MemFlow.Session s;
  private long now = 1000, avail = 8000;
  private boolean back, desktop, mute;
  private String busy;
  private final List<String> logs = new ArrayList<>(), ran = new ArrayList<>();
  /** 假内核：收到过的（只问一声的不算）、一共还了、每次还多少、要几眼才做完 */
  private final List<String> asks = new ArrayList<>();
  private long seen, allGiven, give = 300, cache = 1500, bfree = 200, refault = 20;

  @Before public void setUp() throws Exception {
    prefs = RuntimeEnvironment.getApplication().getSharedPreferences("f", Context.MODE_PRIVATE);
    proc = tmp.newFolder("proc");
    Files.write(new File(proc, "meminfo").toPath(), "MemTotal: 15470000 kB\nSwapTotal: 9960000 kB\nSwapFree:        5244928 kB\n".getBytes(StandardCharsets.US_ASCII));
    ctl = MemFlow.file(tmp.getRoot());
    m = new MemFlow(prefs, new MemFlow.Io() {
      @Override public MemGive.Phone phone() { return new MemGive.Phone(avail, 15107, 400, false, back); }
      @Override public String busy() { return busy; }
      @Override public boolean desktop() { return desktop; }
      @Override public long held() { return 777; }
      @Override public GuestShell.Res run(String x) {
        ran.add(x);
        return new GuestShell.Res(0, new byte[0], new byte[0]);
      }
      @Override public void log(String x) { logs.add(x); }
    }, proc) {
      @Override long now() { return now; }
    };
    MemFlow.prepare(ctl);
    s = m.new Session(ctl);
  }

  /** 内核看一眼文件 */
  private void kernel() throws Exception {
    String l = new String(Files.readAllBytes(ctl.toPath()), StandardCharsets.US_ASCII);
    if (mute || l.isEmpty()) return;
    long seq = Long.parseLong(l.replaceAll("(?s)v1 seq=(\\d+) .*", "$1"));
    assertTrue(l, l.contains(" end=" + seq + "\n"));
    assertEquals(192, l.length());
    if (seq == seen) return;
    seen = seq;
    long g = l.contains(" give=0 ") ? 0 : give;
    if (!l.contains(" give=0 ")) asks.add(l.trim());
    allGiven += g;
    String o = MemPlanTest.ANSWER.replace("seq=1 ", "seq=" + seq + " ").replace(" end=1", " end=" + seq).replace(" given=0 ", " given=" + g + " ").replace("allgiven=0", "allgiven=" + allGiven)
        .replace("cache=1200", "cache=" + cache).replace("bfree=70", "bfree=" + bfree).replace("refault=33", "refault=" + refault);
    try (FileOutputStream f = new FileOutputStream(new File(ctl.getPath() + ".out"))) {
      f.write((o + "          \n").getBytes(StandardCharsets.US_ASCII));
    }
  }

  private boolean pass(int sec) throws Exception {
    boolean more = true;
    for (int i = 0; i < sec && more; i += 2) {
      now += 2000;
      more = s.step();
      kernel();
    }
    return more;
  }

  @Test public void quietWhileThePhoneHasRoom() throws Exception {
    assertTrue(pass(120));
    assertEquals(0, asks.size());
    assertEquals("20 秒一行：" + logs, 6, logs.size());
    assertTrue(logs.get(1), logs.get(1).startsWith(LogDigest.FLOW + "手机可用 8000 交换区剩 5122；虚拟机占 6133/6018；里面 空闲 90"));
    assertTrue(logs.get(1), logs.get(1).endsWith("20 秒还了 0"));
  }

  @Test public void asksFromTheFirstMinuteAndSaysWhatCame() throws Exception {
    avail = 2000;
    assertTrue(pass(20));
    assertTrue("开机没开完也要", asks.size() >= 4);
    assertTrue(asks.get(0), asks.get(0).contains("give=512 keep=256 floor=1024 order=4 duty=15 "));
    pass(20);
    String l = logs.get(1);
    long n = Long.parseLong(l.replaceAll(".*秒还了 (\\d+).*", "$1"));
    assertTrue(l, n >= 1200 && n % 300 == 0);
    assertTrue(s.gaveAt > 0);
  }

  @Test public void aBusyMachineIsLeftAlone() throws Exception {
    avail = 2000;
    busy = "正在测试";
    pass(60);
    assertEquals(0, asks.size());
    assertTrue(logs.get(0), logs.get(0).endsWith("；先不还：正在测试"));
    assertFalse("同一个原因只说一次", logs.get(1).contains("先不还"));
    busy = null;
    pass(2);
    assertEquals(1, asks.size());
  }

  @Test public void theSwitchWorksAtOnce() throws Exception {
    avail = 2000;
    pass(10);
    int n = asks.size();
    prefs.edit().putBoolean(MemFlow.PREF, false).apply();
    pass(60);
    assertEquals(n, asks.size());
    prefs.edit().putBoolean(MemFlow.PREF, true).apply();
    pass(10);
    assertTrue(asks.size() > n);
  }

  /** 内核正做着的那次也要停：写一行「一点也不要」 */
  @Test public void switchingOffStopsWhatIsUnderWay() throws Exception {
    avail = 2000;
    pass(10);
    mute = true;
    pass(4);
    String l = new String(Files.readAllBytes(ctl.toPath()), StandardCharsets.US_ASCII);
    assertFalse("正做着一次：" + l, l.contains(" give=0 "));
    prefs.edit().putBoolean(MemFlow.PREF, false).apply();
    pass(2);
    l = new String(Files.readAllBytes(ctl.toPath()), StandardCharsets.US_ASCII);
    assertTrue(l, l.contains(" give=0 "));
  }

  @Test public void aKernelWithoutItLeavesItToTheOldWay() throws Exception {
    mute = true;
    avail = 2000;
    assertFalse(pass(100));
    assertTrue(now <= 1000 + MemFlow.MUTE_MS + 2000);
    assertTrue(logs.get(logs.size() - 1), logs.get(logs.size() - 1).contains("用老办法"));
    assertTrue(logs.get(0), logs.get(0).contains("虚拟机占 777，还没回答"));
  }

  @Test public void appsInTheGuestAreClosedOnlyIfAsked() throws Exception {
    avail = 700;
    back = desktop = true;
    give = 0;
    cache = bfree = 50;
    pass(120);
    assertEquals(0, ran.size());
    prefs.edit().putBoolean(MemFlow.TRIM_PREF, true).apply();
    pass(120);
    assertEquals(1, ran.size());
    assertEquals("am kill-all", ran.get(0));
  }

  /** 旧的回答、写了一半的回答都不算数 */
  @Test public void anOldAnswerIsNoAnswer() throws Exception {
    Files.write(new File(ctl.getPath() + ".out").toPath(), MemPlanTest.ANSWER.replace("seq=1 ", "seq=9 ").replace("end=1", "end=9").getBytes(StandardCharsets.US_ASCII));
    mute = true;
    pass(10);
    assertEquals(-1, s.heardAt);
    MemFlow.prepare(ctl);
    assertFalse(new File(ctl.getPath() + ".out").exists());
    assertEquals(0, ctl.length());
  }

  private void crash(boolean soon, boolean crashed) throws Exception {
    m.start(ctl);  // 起一个真的线程也没关系：文件是空的
    java.lang.reflect.Field f = MemFlow.class.getDeclaredField("cur");
    f.setAccessible(true);
    ((MemFlow.Session) f.get(m)).gaveAt = now;
    m.end();
    now += soon ? 1000 : MemFlow.SUSPECT_MS + 1;
    m.judge(crashed);
  }

  @Test public void twoCrashesInARowTurnItOff() throws Exception {
    crash(true, true);
    assertTrue(prefs.getBoolean(MemFlow.PREF, true));
    crash(true, false);
    crash(true, true);
    assertTrue("中间好好停过一次，从头数", prefs.getBoolean(MemFlow.PREF, true));
    crash(false, true);
    crash(true, true);
    assertTrue("还完很久才出错的不怪它", prefs.getBoolean(MemFlow.PREF, true));
    crash(true, true);
    assertFalse(prefs.getBoolean(MemFlow.PREF, true));
  }

  /** 日志里的行进得了摘要，不算进空档，也不挤掉每分钟那几行 */
  @Test public void theDigestHasIt() {
    StringBuilder b = new StringBuilder("[   0.0] 手机内存：可用 7068 MB / 共 15107 MB，交换区剩 6438 / 8703 MB；虚拟机主进程占 2 MB；App 在前台\n[   0.2] Linux version 7.2\n");
    for (int i = 20; i <= 400; i += 20)
      b.append(String.format("[%6.1f] %s手机可用 %d 交换区剩 5000；虚拟机占 4000/6018\n[%6.1f] init: x\n", (double) i, LogDigest.FLOW, 3000 - i, i + 0.5));
    String d = LogDigest.digest(java.util.Arrays.asList(b.toString().split("\n")), "", java.util.regex.Pattern.compile("nothing"));
    assertTrue(d, d.contains("  20.0  手机可用 2980 "));
    assertTrue(d, d.contains(" 180.0  手机可用 2820 "));
    assertFalse("中间的不放", d.contains(" 260.0  手机可用"));
    assertTrue(d, d.contains(" 400.0  手机可用 2600 "));
    assertTrue(d, d.contains("可用 7068 MB / 共 15107 MB"));
  }
}
