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
  private long held = 777, app = 300;
  private boolean back, desktop, mute;
  private String busy;
  private final List<String> logs = new ArrayList<>(), ran = new ArrayList<>();
  /** 假内核：收到过的（只问一声的不算）、一共还了、每次还多少、要几眼才做完 */
  private final List<String> asks = new ArrayList<>();
  private long seen, allGiven, allDropped, give = 300, drop, cache = 3000, bfree = 900, refault = 20;

  @Before public void setUp() throws Exception {
    prefs = RuntimeEnvironment.getApplication().getSharedPreferences("f", Context.MODE_PRIVATE);
    prefs.edit().putBoolean(MemFlow.PREF, true).commit();  // 默认是关的
    proc = tmp.newFolder("proc");
    Files.write(new File(proc, "meminfo").toPath(), "MemTotal: 15470000 kB\nSwapTotal: 9960000 kB\nSwapFree:        5244928 kB\n".getBytes(StandardCharsets.US_ASCII));
    ctl = MemFlow.file(tmp.getRoot());
    m = new MemFlow(prefs, new MemFlow.Io() {
      @Override public MemGive.Phone phone() { return new MemGive.Phone(avail, 15107, 400, false, back); }
      @Override public String busy() { return busy; }
      @Override public boolean desktop() { return desktop; }
      @Override public long held() { return held; }
      @Override public long app() { return app; }
      @Override public void later(Runnable r) { r.run(); }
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
    if (g > 0) allDropped += drop;
    String o = MemPlanTest.ANSWER.replace("seq=1 ", "seq=" + seq + " ").replace(" end=1", " end=" + seq).replace(" given=0 ", " given=" + g + " ").replace("allgiven=0", "allgiven=" + allGiven)
        .replace("alldropped=0", "alldropped=" + allDropped).replace("cache=1200", "cache=" + cache).replace("bfree=70", "bfree=" + bfree).replace("refault=33", "refault=" + refault);
    try (FileOutputStream f = new FileOutputStream(new File(ctl.getPath() + ".out"))) {
      f.write((o + "          \n").getBytes(StandardCharsets.US_ASCII));
    }
  }

  private String wrote() throws Exception {
    return new String(Files.readAllBytes(ctl.toPath()), StandardCharsets.US_ASCII).trim();
  }

  private void set(String pref, boolean on) {
    prefs.edit().putBoolean(pref, on).apply();
  }

  private String log(String part) {
    for (String l : logs) if (l.contains(part)) return l;
    return "";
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
    assertTrue(logs.get(1), logs.get(1).startsWith(LogDigest.FLOW + "手机可用 8000 交换区剩 5122；虚拟机占 6133/6018（"));
    assertTrue(logs.get(1), logs.get(1).endsWith("20 秒还了 0") && logs.get(1).contains(" 秒前）；里面 "));
  }

  @Test public void asksFromTheFirstMinuteAndSaysWhatCame() throws Exception {
    avail = 2000;
    assertTrue(pass(20));
    assertTrue("开机没开完也要", asks.size() >= 4);
    assertTrue(asks.get(0), asks.get(0).contains("give=512 keep=256 floor=" + MemPlan.Ask.NO_CACHE + " order=4 duty=15 "));
    pass(20);
    String l = logs.get(1);
    long n = Long.parseLong(l.replaceAll(".*秒还了 (\\d+).*", "$1"));
    assertTrue(l, n >= 1200 && n % 300 == 0);
    assertTrue(s.gaveAt > 0);
  }

  /** 会听 um_mem_hold= 的假内核：要多少就扣多少 */
  private long hold;

  private boolean sized(int sec) throws Exception {
    boolean more = true;
    for (int i = 0; i < sec && more; i += 2) {
      now += 2000;
      more = s.step();
      String l = wrote();
      if (l.isEmpty()) continue;
      if (l.startsWith("v2")) hold = Long.parseLong(l.replaceAll(".* hold=(\\d+) .*", "$1"));
      String q = l.replaceAll(".* seq=(\\d+) .*", "$1");
      String o = MemPlanTest.ANSWER.replace("seq=1 ", "seq=" + q + " ").replace(" end=1", " end=" + q).replace(" why=", " " + MemPlanTest.SIZED.replace("hold=1792", "hold=" + hold) + " why=");
      try (FileOutputStream f = new FileOutputStream(new File(ctl.getPath() + ".out"))) {
        f.write((o + "\n").getBytes(StandardCharsets.US_ASCII));
      }
    }
    return more;
  }

  @Test public void sizesTheMachineFromTheFirstSecondsOn() throws Exception {
    prefs.edit().putBoolean(MemFlow.PREF, false).commit();  // 空闲的随时还关着，它照样管
    avail = 1700;
    app = 900;
    MemCap.Plan p = new MemCap.Plan(6144, 15107, 8295, new MemCap.Lines(5000, 4000, false), true, true, 0, -1);
    hold = p.hold();
    s = m.new Session(ctl, p);
    assertTrue(sized(2));
    assertTrue("还不知道内核认不认，先用老写法：" + wrote(), wrote().startsWith("v1 "));
    sized(2);
    assertTrue(wrote(), wrote().startsWith("v2 ") && wrote().contains(" give=0 "));
    sized(16);
    assertTrue("整个 App 多了，越要越少：" + hold, hold > 6144 - p.first);
    String l = log(LogDigest.CAP);
    assertTrue(l + logs, l.contains("给 6144，先用 ") && l.contains("自己压 812") && l.contains("手机可用最低 1700"));
    sized(100);
    assertTrue("头两分钟 10 秒一行：" + logs, logs.stream().filter(x -> x.startsWith(LogDigest.CAP)).count() >= 10);
    busy = "正在测试";
    sized(4);
    prefs.edit().putBoolean(MemCap.PREF, false).commit();
    sized(4);
    assertEquals("关了开关，测试时也马上全放开", 0, hold);
  }

  /** 编译应用问它：手机说过话、正在往回收，都不开始；已经在编的，正在往回收不用停 */
  @Test public void compilingAppsAsksFirst() throws Exception {
    assertEquals("没按余量给内存：不拦", null, m.crowded(400, false));
    held = 3400;
    desktop = true;
    MemCap.Plan p = new MemCap.Plan(6144, 15107, 8295, new MemCap.Lines(5000, 4000, false), true, true, 0, -1);
    hold = p.hold();
    s = m.new Session(ctl, p);
    java.lang.reflect.Field f = MemFlow.class.getDeclaredField("cur");
    f.setAccessible(true);
    f.set(m, s);
    s.running = true;
    sized(60);
    assertEquals(null, m.crowded(400, false));
    app = 1300;
    sized(2);
    assertEquals("灵卓占的内存快到手机的线了", m.crowded(0, true));
    app = 300;
    sized(60);
    assertEquals(null, m.crowded(400, false));
    f = MemFlow.Session.class.getDeclaredField("size");
    f.setAccessible(true);
    f.set(s, new MemCap.Size(hold + 33, 0, 0, 0, 0, 0));
    assertEquals("正在给手机腾内存", m.crowded(0, false));
    assertEquals("编着的不用停", null, m.crowded(0, true));
    s.warned(false, 5060, "Excessive PSS Usage");
    assertEquals("手机说灵卓占的内存太多", m.crowded(0, true));
  }

  /** 随时记着，被关了也留得下；手机先说一声时马上收、马上记 */
  @Test public void theBlackBoxAndTheWarning() throws Exception {
    held = 3400;
    desktop = true;
    MemCap.Plan p = new MemCap.Plan(6144, 15107, 8295, new MemCap.Lines(5000, 4000, false), true, true, 0, -1);
    hold = p.hold();
    s = m.new Session(ctl, p);
    sized(60);
    MemBox.Last b = MemBox.read(MemBox.file(ctl));
    assertFalse(b.back);
    assertEquals(3400 + 330 + 500 + 350, b.top);
    assertEquals(5000, b.line);
    assertTrue("10 秒一行：" + b.rows, b.rows.size() >= 5 && b.rows.size() <= MemBox.ROWS);
    assertTrue(b.say().toString(), b.say().get(0).startsWith("上次被关前") && b.say().get(1).contains("前台 合计 4580 = 虚拟机 3400 + App 330 显存 500"));
    long was = hold;
    s.warned(false, 5060, "Excessive PSS Usage");
    assertTrue(log(LogDigest.WARN), log(LogDigest.WARN).contains("说 App 占得太多（Excessive PSS Usage）；这边算的合计 4580，少算了 480"));
    assertTrue(MemBox.read(MemBox.file(ctl)).rows.toString(), MemBox.read(MemBox.file(ctl)).rows.toString().contains("手机：Excessive PSS Usage"));
    assertTrue("不等下一眼就告诉内核：" + wrote(), Long.parseLong(wrote().replaceAll(".* hold=(\\d+) .*", "$1")) >= was + 300);
    sized(8);
    assertTrue("这一行留着，不让后面的换掉", MemBox.read(MemBox.file(ctl)).rows.toString().contains("手机：Excessive PSS Usage"));
    MemFlow.prepare(ctl);
    assertEquals("新开的一次从头记", null, MemBox.read(MemBox.file(ctl)));
    logs.clear();
    m.warned(true, -1, "没带着它开");
    assertTrue("不归它管的时候也记一行", log(LogDigest.WARN).contains("马上要关掉 App（没带着它开）"));
  }

  @Test public void anOlderKernelIsNotAskedToSize() throws Exception {
    avail = 2000;
    s = m.new Session(ctl, new MemCap.Plan(6144, 15107, 8295, new MemCap.Lines(5000, 4000, false), true, true, 0, -1));
    pass(60);
    assertTrue(wrote(), wrote().startsWith("v1 "));
    assertEquals("", log(LogDigest.CAP));
    assertFalse(asks.isEmpty());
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
  private void stopsWhat(boolean cache, java.util.concurrent.Callable<?> change) throws Exception {
    avail = 1500;
    set(MemFlow.CACHE_PREF, cache);
    pass(30);
    mute = true;
    pass(4);
    assertFalse("正做着一次：" + wrote(), wrote().contains(" give=0 "));
    assertEquals(wrote(), !cache, wrote().contains(" floor=" + MemPlan.Ask.NO_CACHE + " "));
    change.call();
    pass(2);
    String l = wrote();
    assertTrue(l, l.contains(" give=0 "));
    pass(6);
    assertEquals("停一次就够了", l, wrote());
  }

  @Test public void switchingOffStopsWhatIsUnderWay() throws Exception {
    stopsWhat(false, () -> prefs.edit().putBoolean(MemFlow.PREF, false).commit());
  }

  /** 中途开始测速、拍快照 */
  @Test public void aTestThatStartsStopsWhatIsUnderWay() throws Exception {
    stopsWhat(false, () -> busy = "拍快照，等它做完");
  }

  @Test public void switchingTheCacheOffStopsWhatIsUnderWay() throws Exception {
    stopsWhat(true, () -> prefs.edit().putBoolean(MemFlow.CACHE_PREF, false).commit());
  }

  /** 平常丢缓存还归老办法：两边都在，老办法动手以前这边停下、让开十五秒 */
  @Test public void theOldWayGoesFirst() throws Exception {
    avail = 1500;
    java.lang.reflect.Field f = MemFlow.class.getDeclaredField("cur");
    f.setAccessible(true);
    f.set(m, s);
    m.hush();
    assertEquals("内核还没答过话：什么也不写", 0, ctl.length());
    pass(30);
    for (String a : asks) assertTrue(a, a.contains(" floor=" + MemPlan.Ask.NO_CACHE + " "));
    assertFalse("只还空闲的：老办法照常", m.live());
    mute = true;
    pass(4);
    assertFalse(wrote(), wrote().contains(" give=0 "));
    m.hush();
    assertTrue(wrote(), wrote().contains(" give=0 "));
    mute = false;
    int n = asks.size();
    pass(14);
    assertEquals(n, asks.size());
    pass(6);
    assertTrue(asks.size() > n);
    set(MemFlow.CACHE_PREF, true);
    assertTrue(m.live());
    set(MemFlow.PREF, false);
    assertFalse(m.live());
  }

  /** 三十秒没做完：停下、先问一声，再按累计的数算；丢了又读回来的多，后面就不丢了 */
  @Test public void whatALostRequestDroppedCounts() throws Exception {
    set(MemFlow.CACHE_PREF, true);
    avail = 1500;
    bfree = 256;
    give = drop = 100;
    pass(20);
    assertEquals(1, asks.size());
    assertTrue(asks.get(0), asks.get(0).contains("give=128 keep=256 floor=2872 "));
    allDropped = 0;
    mute = true;
    pass(40);
    assertTrue("超时了只问一声：" + wrote(), wrote().contains(" give=0 "));
    allDropped = 512;  // 没答的那次其实丢了
    refault += 450;
    mute = false;
    int n = asks.size();
    pass(20);
    assertEquals("" + asks, n, asks.size());
    assertTrue(log("底线 +"), log("底线 +").contains("（丢缓存 "));
  }

  /** 内核卡住了：日志里说清楚数是旧的，连着三次没答就交回老办法；又答话了再接着管 */
  @Test public void aStuckKernelIsHandedBack() throws Exception {
    set(MemFlow.CACHE_PREF, true);
    avail = 1500;
    java.lang.reflect.Field f = MemFlow.class.getDeclaredField("cur");
    f.setAccessible(true);
    f.set(m, s);
    pass(20);
    assertTrue(m.live());
    mute = true;
    logs.clear();
    pass(64);
    assertTrue("才一分钟", m.live());
    assertTrue(logs.toString(), log("没给新数").contains("秒没给新数，旧的是：虚拟机占 "));
    pass(14);
    assertFalse("一分多钟没答话就不算在管", m.live());
    pass(30);
    assertTrue(logs.toString(), log("交回老办法").startsWith(MemGive.LOG + "内核连着 3 次没答"));
    int n = asks.size();
    mute = false;
    pass(4);
    assertTrue(m.live());
    assertFalse(logs.toString(), log("内核又答话了").isEmpty());
    pass(30);
    assertTrue(asks.size() > n);
  }

  /** 回到前台半分钟里读回来多少：后台能丢多少照这个定 */
  @Test public void comingBackIsMeasured() throws Exception {
    pass(20);
    back = true;
    pass(4);
    back = false;
    pass(60);
    assertEquals("只看了一眼通知：不算", "", log("回到前台"));
    back = true;
    pass(40);
    back = false;
    pass(2);
    refault += 77;
    pass(40);
    String l = log("回到前台");
    assertTrue(l, l.startsWith(LogDigest.FLOW + "回到前台 3") && l.endsWith(" 秒里读回 77（在后台 40 秒，按余量丢了 0）"));
    logs.clear();
    pass(60);
    assertEquals("一回只记一次", "", log("回到前台"));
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

  private void ends(boolean soon, boolean crashed, boolean other, String line) throws Exception {
    m.start(ctl, null);  // 起一个真的线程也没关系：文件是空的
    java.lang.reflect.Field f = MemFlow.class.getDeclaredField("cur");
    f.setAccessible(true);
    ((MemFlow.Session) f.get(m)).gaveAt = now;
    m.line("[   1.0] um_mem_flow: ready");
    m.line(line);
    m.end();
    now += soon ? 1000 : MemFlow.SUSPECT_MS + 1;
    m.judge(crashed, other);
  }

  private static final String PANIC = "[  88.1] Kernel panic - not syncing: Kernel mode fault at addr 0x0";

  @Test public void twoKernelCrashesInARowTurnItOff() throws Exception {
    ends(true, true, false, PANIC);
    assertTrue(prefs.getBoolean(MemFlow.PREF, false));
    ends(true, false, false, "x");
    ends(true, true, false, PANIC);
    assertTrue("中间好好停过一次，从头数", prefs.getBoolean(MemFlow.PREF, false));
    m.start(ctl, null);
    m.end();
    m.judge(false, false);
    assertEquals("好好停的，没还过也清零", 0, prefs.getInt(MemFlow.BAD_PREF, 0));
    ends(true, true, false, PANIC);
    ends(false, true, false, PANIC);
    // 手机紧张时它几秒就还一次：没有它的线索、看得出是别的原因的，再多次也不怪它
    for (String l : new String[] {"[  88.1] init: Service 'zygote' (pid 485) received signal 9", "[  88.1] BUG: workqueue lockup - pool cpus=0", "[  88.1] um_mem_flow: ready",
        "[  88.1] Kernel panic - not syncing: Attempted to kill init! exitcode=0x0000000b"}) ends(true, true, false, l);
    ends(true, true, true, PANIC);
    assertTrue(prefs.getBoolean(MemFlow.PREF, false));
    assertEquals(1, prefs.getInt(MemFlow.BAD_PREF, 0));
    logs.clear();
    m.sayOff();
    assertEquals(0, logs.size());
    ends(true, true, false, "[  88.1] WARNING: CPU: 1 PID: 77 at mm/um_give_back.c:211 gb_block+0x10/0x20");
    assertFalse(prefs.getBoolean(MemFlow.PREF, false));
    assertTrue("" + logs, log("先把「").contains("mm/um_give_back.c:211") && log("先把「").contains("连着第 2 次"));
    logs.clear();
    m.sayOff();  // 以后每次开机都说一声
    assertTrue("" + logs, log("自动关掉了").startsWith(MemGive.LOG));
    for (String l : new String[] {"BUG: Bad page state in process kswapd0  pfn:12345", "[ 1.0] kernel BUG at mm/page_alloc.c:100!", "[ 1.0] BUG: Bad page map in process x"}) {
      prefs.edit().clear().apply();
      ends(true, true, false, l);
      assertEquals(l, 1, prefs.getInt(MemFlow.BAD_PREF, 0));
    }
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
    // 它记的「内存归还」带着时间，也要认得
    b.append("[ 401.0] " + MemGive.LOG + "内核连着 3 次没答（90 秒），交回老办法\n[ 402.0] init: x\n");
    d = LogDigest.digest(java.util.Arrays.asList(b.toString().split("\n")), "", java.util.regex.Pattern.compile("nothing"));
    assertTrue(d, d.contains("  " + MemGive.LOG + "内核连着 3 次没答"));
  }
}
