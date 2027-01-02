package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.rom.RomAdapt;
import com.xycs.vmbench.rom.RomGuard;
import com.xycs.vmbench.rom.RomTrial;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 看着反复崩的：日志一点点来、停、放回、清干净、告诉用户几次。虚拟机是假的，日志的格式照真的（v166，电池调度那次） */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CrashWatchTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private static final String DEMO = "com.oplus.demo com.oplus.demo.server.DemoService", CMD = "'com.oplus.demo/com.oplus.demo.server.DemoService'";
  private final List<String> ran = new ArrayList<>(), told = new ArrayList<>();
  private final Set<String> seen = new HashSet<>();
  private RomAdapt a;
  private long now;
  private int sec, pid;
  private boolean asked, busy, full;
  private CrashWatch w;
  private int asks;
  private String guide, libs;

  private final CrashWatch.Io io = new CrashWatch.Io() {
    @Override public GuestShell.Res run(String s) throws IOException {
      ran.add(s);
      if (busy) throw new IOException("忙");
      String o = s.contains("pm path") ? libs : s.contains("default-state") ? "D0\n" : "T 12-27 11:" + two(sec / 60) + ":" + two(sec % 60) + "\n";
      return new GuestShell.Res(0, o.getBytes(StandardCharsets.UTF_8), new byte[0]);
    }

    @Override public long now() {
      return now;
    }

    @Override public RomTrial.Known known() {
      RomTrial.Known k = new RomTrial.Known();
      k.asked = asked;
      k.home.add("com.android.launcher");
      asks++;
      if (guide != null) k.guide.add(guide);
      return k;
    }

    @Override public List<String> head() {
      return Arrays.asList(l(0, 417, "I boot_progress_start: 4489"), l(0, 417, "I Zygote  : System server process 821 has been created"));
    }

    @Override public boolean save(RomAdapt x) {
      return !full;
    }

    @Override public void note(String m) {}

    @Override public void tell(String title, String text) {
      told.add(title + "|" + text);
    }

    @Override public boolean first(String p) {
      return seen.add(p);
    }
  };

  private static String two(int n) {
    return String.format("%02d", n);
  }

  private static String l(int s, int pid, String rest) {
    return "12-27 11:" + two(s / 60) + ":" + two(s % 60) + ".520 " + String.format("%5d %5d ", pid, pid) + rest;
  }

  @Before public void setUp() {
    a = RomAdapt.of(null, "r", 1);
    asked = true;
    pid = 3000;
    sec = 1;
  }

  private void open(RomAdapt x) {
    w = new CrashWatch(dir.getRoot(), io, x, x == null ? new ArrayList<>() : x.fresh());
    assertTrue(w.begin());
    put(l(0, 417, "I boot_progress_start: 4489") + "\n");
  }

  private void put(String s) {
    try {
      Files.write(new File(dir.getRoot(), CrashWatch.DIR + "/crash.txt").toPath(), s.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /** 崩一回，真日志里的四样 */
  private String crash(String pkg, String cls, String say) {
    int p = pid++, s = sec++;
    String x = "java.lang.RuntimeException: Unable to create service " + cls + ": java.lang.NullPointerException: " + say;
    return l(s, 821, "I am_proc_start: [0," + p + ",1000," + pkg + ",service,{" + pkg + "/" + cls + "},{ callingPackage = android, serviceType = startService }]") + "\n"
        + l(s, p, "E AndroidRuntime: FATAL EXCEPTION: main") + "\n" + l(s, p, "E AndroidRuntime: Process: " + pkg + ", PID: " + p) + "\n"
        + l(s, p, "E AndroidRuntime: " + x) + "\n" + l(s, p, "E AndroidRuntime: \tat android.app.ActivityThread.handleCreateService(ActivityThread.java:4830)") + "\n"
        + l(s, 821, "I am_crash: [" + p + ",0," + pkg + ",549994053,java.lang.NullPointerException," + say + ",SourceFile,3,0]") + "\n";
  }

  private void demo(int n) {
    for (int i = 0; i < n; i++) put(crash("com.oplus.demo", "com.oplus.demo.server.DemoService", "null object"));
  }

  private void tick() {
    now += CrashWatch.TICK_MS;
    w.step();
  }

  private RomAdapt.Item item() {
    return a.all().get(0);
  }

  @Test public void stopsItOnce() {
    open(a);
    tick();
    demo(3);
    tick();
    assertEquals("不够就什么也不敲", "[]", ran.toString());
    String c = crash("com.oplus.demo", "com.oplus.demo.server.DemoService", "null object");
    put(c.substring(0, c.length() - 30));  // 最后一行只写了一半
    tick();
    assertEquals(0, ran.size());
    put(c.substring(c.length() - 30));
    tick();
    assertEquals(1, ran.size());
    assertTrue(ran.get(0), ran.get(0).startsWith("pm disable --user 0 " + CMD + " | grep -q 'new state: disabled' || exit 1\n"));
    assertEquals(RomAdapt.State.ON, item().state);
    assertTrue(item().auto);
    assertEquals("[" + DEMO + "]", RomAdapt.names(a.on(), RomAdapt.Act.STOP, new ArrayList<>()).toString());
    assertEquals(1, told.size());
    assertTrue(told.get(0), told.get(0).startsWith("」停了反复崩溃的服务|com.oplus.demo 的 DemoService：5 分钟里崩了 4 回，每次都又被拉起来：") && told.get(0).contains("App 自己改的地方"));
    for (int i = 0; i < 30; i++) tick();
    assertEquals(1, ran.size());
    assertEquals(1, told.size());
    assertEquals(RomAdapt.State.ON, item().state);
    assertTrue(w.line(), w.line().contains("停了 com.oplus.demo 的 DemoService"));
    w.end();
    assertFalse(new File(dir.getRoot(), CrashWatch.DIR).exists());
  }

  @Test public void putsItBack() {
    open(a);
    demo(4);
    tick();
    assertEquals(1, a.on().size());
    sec++;
    put(l(sec, 821, "I am_crash: [900,0,com.android.systemui,549994053,java.lang.IllegalStateException,no demo,SourceFile,3,0]") + "\n");
    tick();
    assertEquals(RomAdapt.State.NO, item().state);
    assertEquals("撤掉了：停了它以后，com.android.systemui 崩了", item().effect());
    assertTrue(ran.get(1), ran.get(1).contains("pm default-state --user 0 " + CMD));
    assertTrue(a.live().isEmpty());
    assertTrue(told.get(1), told.get(1).startsWith("」里自动停的放回去了|com.oplus.demo：停了以后，com.android.systemui 崩了。已经放回去"));
    demo(5);
    tick();
    assertEquals("不再停它", 2, ran.size());
    assertEquals("已经说过放回了", 2, told.size());
    assertTrue(w.line(), w.line().contains("停过它更糟，没有再停"));
  }

  /** 下次开机：/data 里的清回默认；停着它从头开，系统界面反复崩，也放回 */
  @Test public void theNextBoot() {
    open(a);
    demo(4);
    tick();
    a = RomAdapt.of(a.text(), "r", 1);
    ran.clear();
    told.clear();
    sec = 1;
    open(a);
    a.booted(true, false);
    tick();
    assertEquals(1, ran.size());
    assertTrue(ran.get(0), ran.get(0).startsWith("pm default-state --user 0 " + CMD));
    assertTrue(a.live().isEmpty());
    for (int i = 0; i < 2; i++) put(l(20 + i, 821, "I am_crash: [900,0,com.android.systemui,549994053,java.lang.IllegalStateException,no demo,SourceFile,3,0]") + "\n");
    tick();
    assertEquals(RomAdapt.State.NO, item().state);
    assertTrue(told.get(0), told.get(0).contains("下次开机照常启动它"));
  }

  @Test public void theUserTookItBack() {
    open(a);
    demo(4);
    tick();
    a.set(item().act.id(), false);
    put(l(sec++, 821, "I am_crash: [900,0,com.android.systemui,549994053,java.lang.IllegalStateException,no demo,SourceFile,3,0]") + "\n");
    tick();
    assertEquals("听用户的，不说是我们放回的", RomAdapt.State.OFF, item().state);
    assertEquals(1, told.size());
  }

  @Test public void savesFirst() {
    open(a);
    full = true;
    demo(4);
    tick();
    assertEquals("记不下来就不停", 0, ran.size());
    assertTrue(a.on().isEmpty());
  }

  @Test public void theShellIsBusy() {
    open(a);
    asked = false;
    demo(4);
    tick();
    assertEquals("没问到先等等，不急着说", 0, told.size());
    asked = true;
    busy = true;
    tick();
    assertEquals(1, a.on().size());
    assertTrue(told.get(0), told.get(0).contains("这次没停成，下次开机起不启动它"));
    setUp();
    ran.clear();
    told.clear();
    asked = false;
    open(a);
    demo(4);
    for (int i = 0; i < 5; i++) tick();
    assertEquals(0, ran.size());
    assertEquals(1, told.size());
    assertTrue(told.get(0), told.get(0).contains("没问到"));
  }

  /** 日志里冒充不了：不是系统服务记过的进程，说不出是哪个组件，就只提示 */
  @Test public void onlyWhatTheSystemSaid() {
    open(a);
    for (int i = 0; i < 6; i++) put(crash("com.oplus.demo", "com.oplus.demo.server.DemoService", "null object").replaceFirst("(?m)^.*am_proc_start.*\n", ""));
    tick();
    assertEquals(0, ran.size());
    assertTrue(told.get(0), told.get(0).contains("看不出是它的哪个组件"));
  }

  @Test public void otherSystemsOnlyGetAWord() {
    open(null);
    demo(5);
    tick();
    demo(1);
    tick();
    assertEquals(0, ran.size());
    assertEquals("[」里有程序反复崩溃|com.oplus.demo：5 分钟里崩了 5 回。App 没有动它]", told.toString());
    w = new CrashWatch(dir.getRoot(), io, null, new ArrayList<>());
    assertTrue(w.begin());
    demo(5);
    tick();
    assertEquals("下次开机不再说一遍", 1, told.size());
    assertTrue(w.line(), w.line().contains("没停 com.oplus.demo"));
  }

  /** 光有次数查不出原因（v187 的 Chrome）：报错的头几行要进摘要，网址不进 */
  @Test public void theErrorIsInTheDigest() {
    open(null);
    demo(5);
    int p = pid;
    put(crash("com.oplus.demo", "com.oplus.demo.server.DemoService", "https://secret.example/a?b")
        + l(sec, p, "E AndroidRuntime: Caused by: java.lang.IllegalStateException: no renderer") + "\n" + l(sec, p, "E AndroidRuntime: \tat org.chromium.Foo.bar(Foo.java:7)") + "\n");
    put(l(sec, 821, "I am_crash: [1,0,com.only.event,1,Native crash,Segmentation fault,x,3,0]") .concat("\n").repeat(4));
    tick();
    String t = w.line();
    assertTrue(t, t.contains("com.oplus.demo 最近一次的报错：\njava.lang.RuntimeException: Unable to create service"));
    assertTrue(t, t.contains("Caused by: java.lang.IllegalStateException: no renderer\n  at org.chromium.Foo.bar(Foo.java:7)"));
    assertTrue(t, t.contains("com.only.event 最近一次的报错：\nNative crash"));
    assertTrue(t, !t.contains("secret.example"));
  }

  /** 安卓 14 谷歌版 GSI 自带的 Chrome（v187 的日志）：arm64 里只有占位，说清楚为什么打不开，以前只说过它崩的再说一次，五分钟里只问一回 */
  @Test public void only32BitLibraries() {
    String c = "com.android.chrome", zero = "        0  2009-01-01 00:00   lib/arm64-v8a/libdummy.so\n", arm = "    11100  2009-01-01 00:00   lib/armeabi-v7a/libchromium_android_linker.so\n";
    libs = "Archive:  base.apk\n  Length      Date    Time    Name\n---------  ---------- -----   ----\n" + zero + arm + "---------                     -------\n    11100                     2 files\n";
    seen.add(c);
    open(null);
    busy = true;
    link(c, 4);
    tick();
    assertEquals("没问成：照旧", 0, told.size());
    busy = false;
    link(c, 1);
    tick();
    assertEquals(2, ran.size());
    assertEquals(1, told.size());
    assertTrue(told.get(0), told.get(0).contains(c + "：5 分钟里崩了 5 回。" + CrashWatch.ONLY32));
    assertTrue(w.line(), w.line().contains(CrashWatch.ONLY32) && w.line().contains("Failed at System.loadLibrary()"));
    link(c, 2);
    tick();
    assertEquals(2, ran.size());
    assertEquals(1, told.size());
    libs += "  4096  2009-01-01 00:00   lib/arm64-v8a/libmonochrome.so\n";
    now += 5 * 60_000;
    link(c, 1);
    tick();
    assertEquals("隔了五分钟又崩：再问，可能更新过了", 3, ran.size());
    assertFalse(w.line(), w.line().contains(CrashWatch.ONLY32));
    libs = zero + arm;
    assertFalse("有 64 位的", CrashWatch.no64Libs(libs + "  4096  2009-01-01 00:00   lib/arm64-v8a/libmonochrome.so\n"));
    assertFalse("没有程序库", CrashWatch.no64Libs(zero));
    assertFalse(CrashWatch.no64Libs(""));
  }

  private void link(String pkg, int n) {
    for (int i = 0; i < n; i++) {
      int p = pid;
      String[] x = crash(pkg, pkg + ".S", "x").split("\n");
      x[3] = l(sec, p, "E AndroidRuntime: rs2: errorCode=2") + "\n" + l(sec, p, "E AndroidRuntime: Caused by: java.lang.UnsatisfiedLinkError: Failed at System.loadLibrary()");
      put(String.join("\n", x) + "\n");
    }
  }

  @Test public void threeAtMost() {
    open(a);
    for (int i = 0; i < 6; i++) for (int j = 0; j < 4; j++) put(crash("com.oplus.d" + i + "x", "com.oplus.d" + i + "x.S", "same" + (char) ('a' + i)));
    tick();
    assertEquals(RomGuard.MOST, ran.size());
    assertEquals(RomGuard.MOST, a.on().size());
  }

  /** logcat 写满一份换新的：接着数，不漏 */
  @Test public void rotation() throws Exception {
    open(a);
    demo(2);
    tick();
    demo(1);
    File d = new File(dir.getRoot(), CrashWatch.DIR), f = new File(d, "crash.txt");
    assertTrue(f.renameTo(new File(d, "crash.txt.1")));
    demo(1);
    tick();
    assertEquals(1, ran.size());
  }

  @Test public void theCommand() throws Exception {
    String c = CrashWatch.command();
    assertTrue("控制台一行放得下：" + c.length(), c.length() < 700);
    for (char x : c.toCharArray()) assertTrue(x >= 0x20 && x < 0x7f);
    assertFalse("外面是单引号", c.substring(c.indexOf('\'') + 1, c.lastIndexOf('\'')).contains("'"));
    assertFalse("平时的日志不收", c.contains("main") || c.contains("system") || c.contains("-b all"));
    // 换成假的 logcat 真跑一遍：参数对不对，目录没了停不停
    File b = dir.newFolder("sh"), m = new File(b, "vmlog"), d = new File(m, CrashWatch.DIR);
    assertTrue(d.mkdirs());
    File bin = new File(b, "bin");
    assertTrue(bin.mkdirs());
    String[][] fake = {{"su", "shift; exec \"$@\""}, {"mount", "exit 1"}, {"logcat", "echo \"$*\" >>" + b + "/args; echo x >" + d + "/crash.txt"}, {"sleep", "rm -r " + d}};
    for (String[] x : fake) {
      File f = new File(bin, x[0]);
      Files.write(f.toPath(), ("#!/bin/sh\n" + x[1] + "\n").getBytes(StandardCharsets.UTF_8));
      assertTrue(f.setExecutable(true));
    }
    String go = c.replace(RomLog.MOUNT, m.getPath()).replace("/dev/.crashwatch", b + "/one");
    for (int i = 0; i < 2; i++) {  // 第二遍不再起
      ProcessBuilder p = new ProcessBuilder("sh", "-c", go);
      p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
      assertEquals(0, p.start().waitFor());
      for (int j = 0; j < 400 && (i == 0 ? d.exists() : j < 40); j++) Thread.sleep(5);
      Thread.sleep(300);  // 等第一遍看见目录没了
      if (i == 0) assertTrue(!d.exists() && d.mkdirs());
    }
    assertEquals("[-b events,crash -v threadtime -f " + d + "/crash.txt -r 1024 -n 1 am_crash:I am_anr:I am_proc_start:I boot_progress_start:I AndroidRuntime:E *:S]",
        Files.readAllLines(new File(b, "args").toPath()).toString());
  }

  /** 不是厂商系统：平时不往虚拟机里敲命令，崩的名字像开机引导时才去问，问到了说在哪跳过 */
  @Test public void aLoopingGuideOnAnySystem() {
    open(null);
    demo(5);
    tick();
    assertEquals("没去问", 0, asks);
    guide = "com.google.android.setupwizard";
    for (int i = 0; i < 4; i++) put(crash(guide, guide + ".X", "null object"));
    tick();
    assertEquals(1, asks);
    assertEquals(2, told.size());
    assertTrue(told.get(1), told.get(1).contains(guide + "：5 分钟里崩了 4 回。它是开机引导") && told.get(1).contains("跳过开机引导"));
    assertTrue(ran.isEmpty());
  }
}
