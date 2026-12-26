package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/** 性能探针在引擎里：两次程序中间夹着性能提示、随时停、停了和坏了都不冲掉上次的、进诊断摘要。探针程序是 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class KPerfEngineTest {
  private VmEngine e;
  private File lib, logs;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "kperflib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    logs = new File(StoreFixture.files(), "logs");
    HostFacts.setReaderForTest(k -> "false");
    reopen();
  }

  @After public void tearDown() {
    HostFacts.setReaderForTest(null);
    VmStore.deleteTree(logs);
  }

  private void reopen() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.kperf.hintBefore = e.kperf.hintWith = 200;
  }

  /** 像真的那样：说一遍自己的参数，按 --only 分开回答；标准输入关了就走 */
  private void probeIs(String first, String rest) throws Exception {
    Files.write(new File(lib, "first").toPath(), KPerfTest.pre(first).getBytes(StandardCharsets.UTF_8));
    Files.write(new File(lib, "rest").toPath(), KPerfTest.pre(rest).getBytes(StandardCharsets.UTF_8));
    File f = new File(lib, KPerf.LIB);
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >> " + lib + "/args\ncase \"$*\" in\n*only=wait*) read a;;\n*only=e7,e5,e9*|*only=e5,e9*) cat " + lib + "/first;;\n"
        + "*) cat " + lib + "/rest; [ -e " + lib + "/hang ] && read a; echo bye > " + lib + "/bye;;\nesac\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private void idle() throws Exception {
    for (int i = 0; i < 3000 && (e.job != null || e.kperf.busy || e.kperf.watching); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertNull(e.job);
    assertFalse(e.kperf.busy || e.kperf.watching);
  }

  private String args() throws Exception {
    return new String(Files.readAllBytes(new File(lib, "args").toPath()), StandardCharsets.UTF_8);
  }

  private static final String REST = KPerfTest.E4 + KPerfTest.E3 + KPerfTest.E7 + KPerfTest.E2 + KPerfTest.E6 + KPerfTest.E8 + "done all ms=1\n";

  @Test public void theWholeRun() throws Exception {
    probeIs(KPerfTest.E7 + KPerfTest.E5 + KPerfTest.E9, REST);
    assertNull(e.kperf.cannot());
    assertNull(e.kperf.all());
    assertTrue(e.kperf.start(false, 0));
    assertEquals("正在测", e.kperf.cannot());
    assertFalse("只能一次一个", e.kperf.start(true, 0));
    assertTrue(e.measuring());
    idle();
    KPerf.Report r = e.kperf.all();
    assertTrue(r.full(), r.whole());
    assertFalse(r.old);
    assertEquals(r.full(), 9, r.items().size());
    assertEquals("Robolectric 里建不了性能提示会话，别的照样", KPerf.YES, r.items().get(0).state);
    assertNotNull(r.full(), r.line("hint", "session", null));
    String[] a = args().split("\n");
    assertTrue(a[0], a[0].contains("--only=e7,e5,e9 --budget=40 --tied"));
    String rest = a[a.length - 1];
    assertTrue(rest, rest.contains("--only=e4,e3,e7,e2,e6,e8,e7 --budget="));
    int budget = Integer.parseInt(rest.replaceAll(".*--budget=(\\d+).*", "$1"));
    assertTrue(rest, budget > 100 && budget <= 170);
    assertFalse("停用了子进程限制就按原来的多少测", args().contains("--few"));
    assertEquals(1, e.kperf.caps().size());
    String s = e.kperf.section(6000);
    assertTrue(s, s.startsWith("==性能探针==") && s.length() <= 6000);
    String c = e.kperf.copyText();
    assertTrue(c, c.contains("\nkperf-probe: e4 place=now") && c.trim().endsWith(e.deviceLine()));
    assertFalse(new File(logs, "kperf-all.tmp").exists());
  }

  @Test public void onlyTheClock() throws Exception {
    HostFacts.setReaderForTest(k -> "");
    probeIs(KPerfTest.E5 + KPerfTest.E9, REST);
    assertTrue(e.kperf.start(true, 2));
    idle();
    assertNull(e.kperf.all());
    assertEquals(2, e.kperf.caps().get(0).phone);
    assertTrue(e.kperf.caps().get(0).capLine().startsWith("加进了游戏列表：核 0-5 "));
    assertTrue(args(), args().contains("--only=e5,e9") && args().contains("--few") && !args().contains("e4"));
  }

  @Test public void cancelKeepsWhatIsDoneButNotOverAFullOne() throws Exception {
    probeIs(KPerfTest.E7 + KPerfTest.E5 + KPerfTest.E9, KPerfTest.E4 + "e3 begin limit_s=25\n");
    assertTrue(new File(lib, "hang").createNewFile());
    cancelled();
    KPerf.Report r = e.kperf.all();
    assertTrue(r.env(), r.env().contains("中途停了"));
    assertEquals(KPerf.YES, r.items().get(0).state);
    assertTrue("关掉标准输入，它自己走，不是被杀", new File(lib, "bye").exists());
    assertTrue(new File(lib, "hang").delete());
    probeIs(KPerfTest.E7 + KPerfTest.E5 + KPerfTest.E9, REST);
    assertTrue(e.kperf.start(false, 0));
    idle();
    assertTrue(e.kperf.all().whole());
    assertTrue(new File(lib, "hang").createNewFile());
    cancelled();
    assertTrue("测全了的那份还在", e.kperf.all().whole());
  }

  private void cancelled() throws Exception {
    assertTrue(e.kperf.start(false, 0));
    for (int i = 0; i < 1500 && !(new File(logs, "kperf-all.tmp").isFile() && new String(Files.readAllBytes(new File(logs, "kperf-all.tmp").toPath()), StandardCharsets.UTF_8).contains(" e4 end=")); i++) Thread.sleep(10);
    e.cancelJob();
    idle();
  }

  @Test public void aProbeThatSaysNothing() throws Exception {
    probeIs("", "");
    File f = new File(lib, KPerf.LIB);
    Files.write(f.toPath(), "#!/bin/sh\necho 'not found'\nexit 1\n".getBytes(StandardCharsets.UTF_8));
    assertTrue(e.kperf.start(false, 0));
    idle();
    assertNotNull("性能提示那一项是 App 自己做的，还在", e.kperf.all());
    assertTrue(f.delete());
    assertEquals("这个 APK 里没有探针程序", e.kperf.cannot());
    assertFalse(e.kperf.start(false, 0));
  }

  @Test public void theAppDiedHalfWay() throws Exception {
    probeIs("", "");
    assertTrue(logs.isDirectory() || logs.mkdirs());
    Files.write(new File(logs, "kperf-all.tmp").toPath(), KPerfTest.pre(KPerfTest.HEAD + KPerfTest.E4 + "e3 begin limit_s=25\n").getBytes(StandardCharsets.UTF_8));
    KPerf.Report r = e.kperf.all();
    assertEquals("平时，没跑完，App 中途没了", r.env());
    assertTrue(r.old);
    assertEquals("太旧的不进摘要", "", e.kperf.section(6000));
    String day = KPerfTest.all().replace("1700000000000", "" + (System.currentTimeMillis() - 26L * 3600 * 1000));
    Files.write(new File(logs, "kperf-all.txt").toPath(), day.getBytes(StandardCharsets.UTF_8));
    String s = e.kperf.section(6000);
    assertTrue("过了一天的让出地方：" + s.length(), s.length() < 2500 && s.contains("过 E4") && s.contains("还有"));
  }

  @Test public void watchingNeedsTheVm() throws Exception {
    probeIs("", "");
    assertEquals("先开机，到桌面以后再测", e.kperf.cannotWatch());
    assertFalse(e.kperf.startWatch());
  }

  @Test public void watchingTheVmStopsWhenAsked() throws Exception {
    File f = new File(lib, KPerf.LIB);
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >> " + lib + "/args\necho 'kperf-probe: e9vm begin limit_s=315'\n"
        + "echo 'kperf-probe: e9vm secs=10 rounds=3 procs=5 threads=40 looked=60 util_max_min=512 util_min_max=0 below1024=7 low_rounds=2 err=0'\nread a\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    Process vm = new ProcessBuilder("sleep", "60").start();
    ReflectionHelpers.setField(e, "vm", vm);
    e.stage = VmEngine.DONE;
    try {
      assertNull(e.kperf.cannotWatch());
      assertNotNull("虚拟机开着，不能做别的那些", e.kperf.cannot());
      assertTrue(e.kperf.startWatch());
      assertFalse(e.kperf.startWatch());
      assertNull("不占着引擎，别的事照做", e.job);
      File tmp = new File(logs, "kperf-vm.tmp");
      for (int i = 0; i < 1000 && !(tmp.isFile() && new String(Files.readAllBytes(tmp.toPath()), StandardCharsets.UTF_8).contains(" secs=")); i++) Thread.sleep(10);
      e.kperf.stopWatch();
      idle();
      assertTrue(args(), args().contains("--only=e9vm --exe=" + lib.getCanonicalPath() + "/libumlandroid.so --secs=300"));
      KPerf.Report r = e.kperf.vm();
      assertEquals(1, r.items().size());
      assertEquals(KPerf.YES, r.items().get(0).state);
      assertTrue(r.env(), r.env().endsWith("中途停了"));
      assertTrue("虚拟机的进程没动", vm.isAlive());
    } finally {
      ReflectionHelpers.setField(e, "vm", null);
      vm.destroyForcibly();
    }
  }

  @Test public void oldAndroid() throws Exception {
    probeIs("", "");
    int was = android.os.Build.VERSION.SDK_INT;
    ReflectionHelpers.setStaticField(android.os.Build.VERSION.class, "SDK_INT", 28);
    try {
      assertEquals("要安卓 10 以上的手机", e.kperf.cannot());
      assertEquals("要安卓 10 以上的手机", e.kperf.cannotWatch());
    } finally {
      ReflectionHelpers.setStaticField(android.os.Build.VERSION.class, "SDK_INT", was);
    }
  }
}
