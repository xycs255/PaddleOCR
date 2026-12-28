package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.rom.RomAdapt;
import com.xycs.vmbench.rom.RomTrial;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * 常驻的系统程序一起来就崩、停不下来：给当前用户停用整个包。什么时候停、什么时候绝不停、怎么放回。
 * 日志的样子照 v173 魅族 22 的那份：com.upuphone.starrynet 头一回活了约二十秒，以后每回不到半秒，每秒崩三次多
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CrashAppTest {
  private static final String STAR = "com.upuphone.starrynet", STD = "vmrom 1\nlayout standard\nprop a=b\nend\n";
  /** 真日志里的标志：系统自带、常驻 */
  private static final int PERSISTENT = 549994061, PLAIN = 549994053;

  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private final List<String> ran = new ArrayList<>(), told = new ArrayList<>(), logged = new ArrayList<>(), noted = new ArrayList<>();
  private RomAdapt a;
  private RomTrial.Known k;
  private long now, ms;
  private int pid = 3000, rc;
  private String sys = "821";
  private List<String> head;
  private CrashWatch w;

  private final CrashWatch.Io io = new CrashWatch.Io() {
    @Override public GuestShell.Res run(String s) {
      ran.add(s);
      boolean app = s.contains("pm uninstall") && !s.contains("echo D");
      String o = app ? "T " + stamp(ms).substring(0, 14) + "\n" : "D0\n";
      return new GuestShell.Res(app ? rc : 0, (app && rc != 0 ? "" : o).getBytes(StandardCharsets.UTF_8), new byte[0]);
    }

    @Override public long now() {
      return now;
    }

    @Override public RomTrial.Known known() {
      return k;
    }

    @Override public List<String> head() {
      return head;
    }

    @Override public boolean save(RomAdapt x) {
      return true;
    }

    @Override public void note(String m) {
      noted.add(m);
    }

    @Override public void log(String m) {
      logged.add(m);
    }

    @Override public void tell(String title, String text) {
      told.add(title + "|" + text);
    }

    @Override public boolean first(String p) {
      return true;
    }
  };

  private static String stamp(long t) {
    return String.format(Locale.ROOT, "12-28 12:%02d:%02d.%03d", t / 60_000, t / 1000 % 60, t % 1000);
  }

  private static String l(long t, String pid, String rest) {
    return stamp(t) + " " + String.format("%5s %5s ", pid, pid) + rest + "\n";
  }

  @Before public void setUp() {
    a = RomAdapt.of(null, "r", 1);
    k = new RomTrial.Known();
    k.asked = true;
    k.plan = STD;
    k.home.add("com.meizu.flyme.desktop");
    head = Arrays.asList(l(0, "417", "I boot_progress_start: 4489").trim(), l(0, "417", "I Zygote  : System server process 821 has been created").trim());
    ran.clear();
    told.clear();
    logged.clear();
    noted.clear();
    ms = 100_000;
    rc = 0;
    w = null;
  }

  private void open() {
    w = new CrashWatch(dir.getRoot(), io, a, a.fresh());
    assertTrue(w.begin());
    put(l(0, "417", "I boot_progress_start: 4489"));
  }

  private void put(String s) {
    try {
      Files.write(new File(dir.getRoot(), CrashWatch.DIR + "/crash.txt").toPath(), s.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private void tick() {
    now += CrashWatch.TICK_MS;
    w.step();
  }

  /** 起来、活 live 毫秒、崩 */
  private void crash(String pkg, int uid, int flags, long live, String say) {
    int p = pid++;
    put(l(ms, sys, "I am_proc_start: [0," + p + "," + uid + "," + pkg + ",restart," + pkg + "]"));
    ms += live;
    put(l(ms, "" + p, "E AndroidRuntime: FATAL EXCEPTION: main") + l(ms, "" + p, "E AndroidRuntime: Process: " + pkg + ", PID: " + p)
        + l(ms, "" + p, "E AndroidRuntime: java.lang.NullPointerException: " + say) + l(ms, "" + p, "E AndroidRuntime: \tat " + pkg + ".App.onCreate(SourceFile:3)")
        + l(ms, sys, "I am_crash: [" + p + ",0," + pkg + "," + flags + ",java.lang.NullPointerException," + say + ",SourceFile,3,0]"));
  }

  /** 一轮十秒：每秒三回 */
  private void storm(String pkg, int uid, int flags, int n) {
    for (int i = 0; i < n; i++) {
      crash(pkg, uid, flags, 250, "null object");
      ms += 80;
    }
  }

  /** 照真的来：头一回活二十秒，然后每秒三回，看几眼 */
  private void run(String pkg, int uid, int flags) {
    open();
    crash(pkg, uid, flags, 20_000, "null object");
    for (int i = 0; i < 4 && ran.isEmpty(); i++) {
      storm(pkg, uid, flags, 30);
      tick();
    }
  }

  private RomAdapt.Item app() {
    for (RomAdapt.Item i : a.all()) if (i.act.whole()) return i;
    return null;
  }

  private void never(String why) {
    assertEquals(why, null, app());
    assertTrue(why + ran, ran.isEmpty());
  }

  @Test public void stopsTheWholePackage() {
    open();
    crash(STAR, 1000, PERSISTENT, 20_000, "null object");
    storm(STAR, 1000, PERSISTENT, 32);
    tick();
    assertTrue("隔一眼再看，先不动，也先不说「没有停」", ran.isEmpty() && told.isEmpty());
    storm(STAR, 1000, PERSISTENT, 30);
    tick();
    assertEquals(1, ran.size());
    assertEquals("T=$(date '+%m-%d %H:%M:%S')\npm uninstall -k --user 0 '" + STAR + "' | grep -q '^Success' || exit 1\necho \"T $T\"", ran.get(0));
    assertEquals(RomAdapt.State.ON, app().state);
    assertTrue(app().auto);
    assertEquals("停用「starrynet」整个程序（com.upuphone.starrynet）", app().act.title());
    assertEquals(1, told.size());
    assertTrue(told.get(0), told.get(0).startsWith("」停用了反复崩溃的程序|com.upuphone.starrynet 整个程序（只对当前用户，它的数据留着）：一分钟里崩了 ") && told.get(0).contains("在「App 自己改的地方」里能放回去"));
    assertTrue("清单里没有它，停是 pm 做的", RomAdapt.names(a.on(), RomAdapt.Act.STOP, new ArrayList<>()).isEmpty() && a.backs().isEmpty());
    // 停下来的那几秒里又崩了两回，不算没停住
    crash(STAR, 1000, PERSISTENT, 250, "null object");
    crash(STAR, 1000, PERSISTENT, 250, "null object");
    for (int i = 0; i < 20; i++) tick();
    assertEquals(1, ran.size());
    assertEquals(RomAdapt.State.ON, app().state);
    assertEquals(1, told.size());
  }

  /** 日志里记一笔，给摘要的「滑动」一节；说的是最近十秒 */
  @Test public void theStormIsLogged() {
    open();
    storm(STAR, 1000, PERSISTENT, 32);
    tick();
    assertEquals(1, logged.size());
    assertTrue(logged.get(0), logged.get(0).matches("反复崩着：com\\.upuphone\\.starrynet (29|30|31) 10"));
    tick();
    assertEquals("没有新的崩溃", 1, logged.size());
    setUp();
    open();
    for (int i = 0; i < 8; i++) {
      crash(STAR, 1000, PERSISTENT, 250, "null object");
      ms += 1000;
    }
    tick();
    assertTrue("每秒不到两回", logged.isEmpty());
  }

  @Test public void stillCrashingPutsItBack() {
    run(STAR, 1000, PERSISTENT);
    assertEquals(1, ran.size());
    ms += 16_000;
    storm(STAR, 1000, PERSISTENT, 4);
    tick();
    assertEquals(RomAdapt.State.NO, app().state);
    assertEquals("撤掉了：停了它以后，还是一样崩", app().effect());
    assertTrue(ran.get(1), ran.get(1).startsWith("pm install-existing --user 0 '" + STAR + "' | grep -Eq "));
    assertTrue("放好了，清单不用再管", a.backs().isEmpty() && a.live().isEmpty());
    for (int i = 0; i < 4; i++) {
      storm(STAR, 1000, PERSISTENT, 30);
      tick();
    }
    assertEquals("不再停它", 2, ran.size());
    assertTrue(w.line(), w.line().contains("停过它更糟，没有再停"));
  }

  @Test public void theDesktopCrashingPutsItBack() {
    run(STAR, 1000, PERSISTENT);
    ms += 3000;
    crash("com.meizu.flyme.desktop", 10_050, PLAIN, 5000, "no starrynet");
    tick();
    assertEquals(RomAdapt.State.NO, app().state);
    assertTrue(app().effect(), app().effect().contains("com.meizu.flyme.desktop 崩了"));
  }

  /** 停着它从头开，没到桌面：放回，写进下一次开机的清单，不等到桌面 */
  @Test public void theNextBootDidNotReachTheDesktop() throws Exception {
    run(STAR, 1000, PERSISTENT);
    a = RomAdapt.of(a.text(), "r", 1);
    assertEquals(RomAdapt.State.ON, app().state);
    assertTrue(a.stale() && a.backs().isEmpty());
    assertTrue(a.booted(false, true).contains("已经放回去"));
    a = RomAdapt.of(a.text(), "r", 1);
    assertEquals(Collections.singletonList(STAR), a.backs());
    ran.clear();
    open();
    tick();  // 到了桌面再放一遍，成了就不用记着了
    assertTrue(ran.get(0), ran.get(0).startsWith("pm install-existing --user 0 '" + STAR + "'"));
    assertTrue(a.backs().isEmpty());
  }

  @Test public void theNextBootIsFine() {
    run(STAR, 1000, PERSISTENT);
    a = RomAdapt.of(a.text(), "r", 1);
    ran.clear();
    open();
    a.booted(true, false);
    tick();
    assertTrue("还停着，再做一遍", ran.get(0).startsWith("pm uninstall -k --user 0 '" + STAR + "' | grep -Eq '^Success|not installed for' && echo D0\n"));
    assertEquals(RomAdapt.State.ON, app().state);
    assertTrue(a.live().isEmpty());
    // 恢复快照：/data 换过了，它又回来了，下次到桌面再停
    a = RomAdapt.of(RomAdapt.dataChanged(a.text()), "r", 1);
    assertEquals("[" + STAR + "]", a.live().toString());
    assertTrue(a.backs().isEmpty());
    a = RomAdapt.of(RomAdapt.restore(RomAdapt.backup(a.text()), "r"), "r", 1);
    assertEquals(RomAdapt.State.ON, app().state);
    // 用户放回去
    assertTrue(a.set(app().act.id(), false));
    assertEquals(STAR, a.unstop(app().act.id()));
    assertEquals(Collections.singletonList(STAR), a.backs());
    ran.clear();
    assertTrue(CrashWatch.clean(a, io::run));
    assertTrue(ran.get(0), ran.get(0).startsWith("pm install-existing"));
    // 又拨开：下次到桌面停
    assertTrue(a.backs().isEmpty() && a.set(app().act.id(), true));
    ran.clear();
    CrashWatch.clean(a, io::run);
    assertTrue(ran.get(0), ran.get(0).startsWith("pm uninstall -k"));
  }

  /** App 更新以后头一次就没开成：不带着它了，也要真的放回去 */
  @Test public void anUpdateThatDoesNotBoot() {
    run(STAR, 1000, PERSISTENT);
    a.booted(true, false);
    a = RomAdapt.of(a.text(), "r", 1);
    CrashWatch.clean(a, io::run);
    a = RomAdapt.of(a.text(), "r", 2);
    assertTrue(a.live().isEmpty());
    assertTrue(a.booted(false, true).contains("先不用了"));
    assertEquals(RomAdapt.State.HINT, app().state);
    assertEquals(Collections.singletonList(STAR), a.backs());
  }

  @Test public void refusedIsSaidPlainly() {
    rc = 1;
    run(STAR, 1000, PERSISTENT);
    assertEquals("只试一次", 1, ran.size());
    assertEquals(RomAdapt.State.NO, app().state);
    assertTrue(app().effect(), app().effect().contains("想停它没停成"));
    assertTrue(w.line(), w.line().contains("想停它没停成"));
    assertTrue("什么也没动过", a.backs().isEmpty() && a.live().isEmpty());
    for (String s : told) assertFalse(s, s.contains("停用了"));
    assertTrue(noted.toString(), noted.toString().contains("它还在崩"));
  }

  // ---- 不该停的 ----

  @Test public void onlyOnTheStandardLayout() {
    k.plan = "vmrom 1\ndisk my_product /mnt/vendor/my_product\nend\n";
    run(STAR, 1000, PERSISTENT);
    never("一加的布局");
    assertTrue(told.get(0), told.get(0).contains("看不出是它的哪个组件，没有停"));
    setUp();
    k.asked = false;
    run(STAR, 1000, PERSISTENT);
    never("没问到哪些是用户装的");
    setUp();
    w = new CrashWatch(dir.getRoot(), io, null, new ArrayList<>());
    assertTrue(w.begin());
    for (int i = 0; i < 4; i++) {
      storm(STAR, 1000, PERSISTENT, 30);
      tick();
    }
    never("原版、GSI");
  }

  /** 离不开的：照名字、照这台自己说的，都不停。后面几个的名字里有要紧的词，多挡一点没关系 */
  @Test public void neverTheOnesTheSystemNeeds() {
    k.guide.add("com.meizu.oobe");
    k.own.add("com.example.tool");
    k.home.add("com.example.board");
    for (String p : new String[] {"com.meizu.flyme.desktop", "com.meizu.oobe", "com.example.tool", "com.example.board", "com.android.systemui", "com.android.phone", "com.android.settings", "com.android.bluetooth",
        "com.android.networkstack", "com.android.permissioncontroller", "com.google.android.gms", "com.qti.phone", "com.qualcomm.qti.x", "com.oplus.battery2", "com.flyme.systemuitools", "com.meizu.telephony",
        "com.maker.phone", "com.maker.settings", "com.maker.net", "com.maker.wifi.x", "com.maker.bt", "com.maker.packageinstaller", "com.maker.permission", "com.maker.input", "com.maker.securitycenter", "com.maker.framework.res",
        "me.weishu.kernelsu", "com.sukisu.ultra", "com.rifsxd.ksunext", "me.bmax.apatch", "com.topjohnwu.magisk", STAR + ":remote", "android"}) {
      setUpKeep();
      run(p, 1000, PERSISTENT);
      never(p);
    }
    setUpKeep();
    run("com.maker.sharelink", 1000, PERSISTENT);
    assertEquals("普通的名字照停", 1, ran.size());
  }

  private void setUpKeep() {
    RomTrial.Known old = k;
    setUp();
    k.guide.addAll(old.guide);
    k.own.addAll(old.own);
    k.home.addAll(old.home);
  }

  @Test public void onlyPersistentSystemPrograms() {
    run(STAR, 10_100, PLAIN);
    never("不是常驻，也不是 uid 1000");
    setUp();
    run(STAR, 10_100, PERSISTENT & ~1);
    never("不是系统自带的");
    setUp();
    run(STAR, 10_100, PERSISTENT);
    assertEquals("常驻的", 1, ran.size());
    setUp();
    run(STAR, 1000, PLAIN);
    assertEquals("uid 1000 的", 1, ran.size());
  }

  @Test public void onlyWhenItNeverStaysUp() {
    // 崩得不够勤：每两秒多一回
    open();
    for (int i = 0; i < 100; i++) {
      crash(STAR, 1000, PERSISTENT, 250, "null object");
      ms += 2000;
      if (i % 5 == 4) tick();
    }
    never("一分钟不到三十回");
    // 有一回好好跑了一分钟
    setUp();
    open();
    crash(STAR, 1000, PERSISTENT, 60_000, "null object");
    for (int i = 0; i < 4; i++) {
      storm(STAR, 1000, PERSISTENT, 30);
      tick();
    }
    never("活过一分钟");
    // 隔一会儿就有一回能跑十来秒
    setUp();
    open();
    for (int i = 0; i < 8; i++) {
      crash(STAR, 1000, PERSISTENT, 12_000, "null object");
      storm(STAR, 1000, PERSISTENT, 40);
      tick();
    }
    never("时好时坏");
    // 崩够了，后来自己好了
    setUp();
    open();
    storm(STAR, 1000, PERSISTENT, 40);
    tick();
    put(l(ms, sys, "I am_proc_start: [0," + pid++ + ",1000," + STAR + ",restart," + STAR + "]"));
    for (int i = 0; i < 12; i++) {
      ms += 10_000;
      crash("com.maker.other", 10_100, PLAIN, 300, "else");
      tick();
    }
    never("自己好了");
    // 每回说的不一样
    setUp();
    open();
    for (int i = 0; i < 100; i++) {
      crash(STAR, 1000, PERSISTENT, 250, "reason " + (char) ('a' + i % 26));
      if (i % 25 == 24) tick();
    }
    never("不是同一句");
  }

  @Test public void onlyWhatTheSystemServerSaid() {
    sys = "4321";  // 不是系统服务写的：应用也能往事件日志里写
    run(STAR, 1000, PERSISTENT);
    never("冒充的");
    setUp();
    sys = "821";
    head = Collections.emptyList();
    run(STAR, 1000, PERSISTENT);
    never("不知道系统服务是谁");
    setUp();
    head = new ArrayList<>(head);
    head.add(l(5, "999", "I boot_progress_start: 1").trim());
    head.add(l(5, "999", "I Zygote  : System server process 4321 has been created").trim());
    run(STAR, 1000, PERSISTENT);
    never("说法不止一个");
  }

  /** 说得出是哪个组件的，还是只停组件 */
  @Test public void aComponentIsStoppedFirst() {
    open();
    for (int i = 0; i < 60; i++) {
      int p = pid++;
      put(l(ms, sys, "I am_proc_start: [0," + p + ",1000," + STAR + ",service,{" + STAR + "/" + STAR + ".S}]"));
      ms += 250;
      put(l(ms, "" + p, "E AndroidRuntime: FATAL EXCEPTION: main") + l(ms, "" + p, "E AndroidRuntime: Process: " + STAR + ", PID: " + p)
          + l(ms, "" + p, "E AndroidRuntime: java.lang.RuntimeException: Unable to create service " + STAR + ".S: java.lang.NullPointerException: x")
          + l(ms, sys, "I am_crash: [" + p + ",0," + STAR + "," + PERSISTENT + ",java.lang.NullPointerException,x,SourceFile,3,0]"));
      if (i % 30 == 29) tick();
    }
    assertEquals(ran.toString(), 1, ran.size());
    assertTrue(ran.get(0), ran.get(0).startsWith("pm disable --user 0 '" + STAR + "/" + STAR + ".S'"));
    assertEquals(null, app());
  }

  /** 存着的文件：名单里不许的读回来就没了 */
  @Test public void theFileIsCheckedAgain() {
    run("com.maker.sharelink", 1000, PERSISTENT);
    String t = a.text();
    assertEquals(1, RomAdapt.of(t, "r", 1).all().size());
    RomAdapt b = RomAdapt.of(t.replace("com.maker.sharelink", "com.android.settings"), "r", 1);
    assertTrue(b.all().isEmpty() && b.live().isEmpty() && b.backs().isEmpty());
  }
}
