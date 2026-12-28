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
 * 日志的样子照 v173 魅族 22 的那份：com.upuphone.starrynet 每回不到半秒，每秒崩三次多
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
  /** 命令没等到回音；问它还在不在时说在；下次到桌面再停时不让；手机存不进去 */
  private boolean lost, here, no, full;
  private Runnable during;
  private String sys = "821";
  private List<String> head;
  private CrashWatch w;

  private final CrashWatch.Io io = new CrashWatch.Io() {
    @Override public GuestShell.Res run(String s) throws IOException {
      ran.add(s);
      if (during != null) during.run();
      if (s.startsWith("L=$(pm list packages")) return new GuestShell.Res(0, (here ? "" : "OFF0").getBytes(StandardCharsets.UTF_8), new byte[0]);
      if (lost) throw new IOException("超时");
      if (no && s.contains("pm uninstall") && s.contains("echo D")) return new GuestShell.Res(0, new byte[0], new byte[0]);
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
      return !full;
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
    k.sdk = 36;
    k.plan = STD;
    k.home.add("com.meizu.flyme.desktop");
    head = Arrays.asList(l(0, "417", "I boot_progress_start: 4489").trim(), l(0, "417", "I Zygote  : System server process 821 has been created").trim());
    ran.clear();
    told.clear();
    logged.clear();
    noted.clear();
    ms = 100_000;
    rc = 0;
    lost = here = no = full = false;
    during = null;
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

  /** 照真的来：每秒三回，看几眼 */
  private void run(String pkg, int uid, int flags) {
    open();
    crash(pkg, uid, flags, 360, "null object");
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
    crash(STAR, 1000, PERSISTENT, 360, "null object");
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
    // 有一回跑了六秒
    setUp();
    open();
    crash(STAR, 1000, PERSISTENT, 6_000, "null object");
    for (int i = 0; i < 4; i++) {
      storm(STAR, 1000, PERSISTENT, 30);
      tick();
    }
    never("活过五秒");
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

  /** 安卓 14 上 pm uninstall -k 会清掉 uid 1000 全部的密钥；15、17 没看过代码 */
  @Test public void onlyOnTheVersionThatKeepsTheKeys() {
    for (int sdk : new int[] {0, 34, 35, 37}) {
      setUp();
      k.sdk = sdk;
      run(STAR, 1000, PERSISTENT);
      never("API " + sdk);
      assertTrue(told.get(0), told.get(0).contains("看不出是它的哪个组件，没有停"));
    }
  }

  /** 开机那一段日志没收到：不知道它以前有没有好好跑过 */
  @Test public void theBeginningIsMissing() {
    w = new CrashWatch(dir.getRoot(), io, a, a.fresh());
    assertTrue(w.begin());
    ms = 600_000;
    put(l(ms, sys, "I am_crash: [2999,0," + STAR + "," + PERSISTENT + ",java.lang.NullPointerException,null object,SourceFile,3,0]"));
    for (int i = 0; i < 4; i++) {
      storm(STAR, 1000, PERSISTENT, 30);
      tick();
    }
    never("没看到开机");
  }

  /** 停好了、又开过一次机：live 里没有它了 */
  private void settled() {
    setUp();
    run(STAR, 1000, PERSISTENT);
    a.booted(true, false);
    a = RomAdapt.of(a.text(), "r", 1);
    CrashWatch.clean(a, io::run);
    assertTrue(app().state == RomAdapt.State.ON && a.live().isEmpty());
    ran.clear();
    told.clear();
    noted.clear();
    a.booting();
  }

  private RomTrial.Boot look() {
    RomTrial.Boot b = RomWhy.look(head, Arrays.asList(new File(dir.getRoot(), CrashWatch.DIR + "/crash.txt")));
    b.desk = true;
    b.runs = 1;
    b.watched = RomTrial.LAST_MS;
    return b;
  }

  /** 停着它的时候拍的快照，放回以后才导出：新的一台里也要放得回来 */
  @Test public void aBackupOfAnOldSnapshot() {
    settled();
    a.back(app(), "停了它以后，更糟");
    CrashWatch.clean(a, io::run);
    assertTrue(a.live().isEmpty());
    a = RomAdapt.of(RomAdapt.restore(RomAdapt.backup(a.text()), "r"), "r", 1);
    assertEquals(Collections.singletonList(STAR), a.backs());
    assertEquals("也不再自动停", RomAdapt.State.NO, app().state);
    // 只剩建议的也一样
    settled();
    a = RomAdapt.of(a.text(), "r", 2);
    a.booted(false, true);
    CrashWatch.clean(a, io::run);
    assertEquals(RomAdapt.State.HINT, app().state);
    a = RomAdapt.of(RomAdapt.restore(RomAdapt.backup(a.text()), "r"), "r", 2);
    assertEquals(Collections.singletonList(STAR), a.backs());
  }

  /** pm 不让：不能还说它停着 */
  @Test public void refusedAtTheNextDesktop() {
    settled();
    a = RomAdapt.of(RomAdapt.dataChanged(a.text()), "r", 1);
    no = true;
    open();
    storm(STAR, 1000, PERSISTENT, 30);
    tick();
    assertEquals(RomAdapt.State.NO, app().state);
    assertTrue(app().effect(), app().effect().contains("想停它没停成"));
    assertTrue(told.toString(), told.size() == 1 && told.get(0).contains(STAR + "：5 分钟里崩了 30 回。想停它没停成，它还在崩"));
    assertTrue(noted.toString(), noted.get(0).contains("想停它没停成（系统不让）"));
    assertEquals("说不准到底停没停，下次开机放一遍", Collections.singletonList(STAR), a.backs());
    // 用户再拨开：下次到桌面又不让，还是照实说
    assertTrue(a.set(app().act.id(), true));
    open();
    storm(STAR, 1000, PERSISTENT, 30);
    tick();
    assertEquals(RomAdapt.State.NO, app().state);
    assertTrue(w.line(), w.line().contains("想停它没停成，它还在崩"));
  }

  /** 换过 /data，到桌面以后才又停了一遍：前面那些崩溃不能说成「停了以后还看得到」 */
  @Test public void stoppedAgainAfterTheDesktop() {
    settled();
    a = RomAdapt.of(RomAdapt.dataChanged(a.text()), "r", 1);
    a.booting();
    assertTrue(a.waits(app().act));
    open();
    storm(STAR, 1000, PERSISTENT, 60);
    tick();
    assertTrue(ran.get(0), ran.get(0).startsWith("pm uninstall -k"));
    assertTrue("停好了，不用说", told.isEmpty());
    RomTrial.observe(a, look(), k, true);
    assertEquals("", app().note);
    assertEquals(0, app().proof);
    // 停了它还在崩：照实说
    ms += 16_000;
    storm(STAR, 1000, PERSISTENT, 6);
    tick();
    assertTrue(told.toString(), told.size() == 1 && told.get(0).contains("停过它了，它还在崩"));
    // 下一次从头就停着的，才算数
    a = RomAdapt.of(a.text(), "r", 1);
    a.booting();
    open();
    RomTrial.observe(a, look(), k, true);
    assertEquals(1, app().proof);
  }

  @Test public void theTrialDoesNotBlameIt() {
    settled();
    a = RomAdapt.of(RomAdapt.dataChanged(a.text()), "r", 1);
    a.booting();
    RomTrial t = new RomTrial(a, k);
    t.boot();
    open();
    storm(STAR, 1000, PERSISTENT, 60);
    CrashWatch.clean(a, io::run);  // 引擎到了桌面做的
    t.judge(look());
    RomTrial.Step s = t.settle(look());
    assertEquals(s.text, RomAdapt.Run.GOOD, a.run);
    assertEquals("", app().note);
  }

  /** 手机存不进去：什么也没做，不能说「停过它更糟」，也要告诉用户 */
  @Test public void notSavedIsNotStopped() {
    full = true;
    run(STAR, 1000, PERSISTENT);
    assertTrue(ran.isEmpty() && a.live().isEmpty());
    assertTrue(w.line(), w.line().contains("手机存不进去，没有停") && !w.line().contains("更糟"));
    assertTrue("要通知", told.size() > 0 && told.get(0).contains("手机存不进去，没有停"));
  }

  /** 命令没等到回音，其实做完了：问清楚，照样看有没有变差 */
  @Test public void theAnswerWasLost() {
    lost = true;
    run(STAR, 1000, PERSISTENT);
    assertEquals(1, ran.size());
    assertTrue(told.toString(), told.size() == 1 && told.get(0).startsWith("」正在停反复崩溃的程序") && told.get(0).contains("没等到回音"));
    lost = false;
    storm(STAR, 1000, PERSISTENT, 90);  // 又过半分钟才真停下
    tick();
    assertTrue(ran.get(1), ran.get(1).contains("grep -qxF 'package:" + STAR + "' || echo OFF0"));
    assertTrue(w.line(), w.line().contains("停好了 " + STAR));
    tick();
    assertEquals("前面那些不算没停住", RomAdapt.State.ON, app().state);
    ms += 3000;
    crash("com.meizu.flyme.desktop", 10_050, PLAIN, 5000, "no starrynet");
    tick();
    assertEquals(RomAdapt.State.NO, app().state);
    assertTrue(ran.get(2), ran.get(2).startsWith("pm install-existing"));
  }

  @Test public void theAnswerWasLostAndItWasNotDone() {
    lost = here = true;
    run(STAR, 1000, PERSISTENT);
    for (int i = 0; i < 6; i++) {
      storm(STAR, 1000, PERSISTENT, 30);
      tick();
    }
    assertEquals("问六回就不问了", 7, ran.size());
    assertEquals(RomAdapt.State.ON, app().state);
    assertTrue(a.waits(app().act));
    assertTrue(told.toString(), told.size() == 2 && told.get(1).contains("想停它，还没停成，下次到桌面再试"));
    tick();
    assertEquals(7, ran.size());
  }

  /** 问它还在不在的那段脚本真跑一遍：pm 答不上来不能当成停好了 */
  @Test public void askingWhetherItIsStillThere() throws Exception {
    lost = here = true;
    run(STAR, 1000, PERSISTENT);
    tick();
    String s = ran.get(1);
    assertEquals("OFF0", sh(s, "echo package:android; echo package:" + STAR + ".x"));
    assertEquals("", sh(s, "echo package:android; echo package:" + STAR));
    assertEquals("", sh(s, "echo package:com.a"));
    assertEquals("", sh(s, "exit 1"));
  }

  private static String sh(String script, String pm) throws Exception {
    Process p = new ProcessBuilder("sh", "-c", "pm() { " + pm.replace("exit", "return") + "; }\n" + script).start();
    String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    p.waitFor();
    return o;
  }

  /** 命令跑到一半用户拨了开关：刚做的不是他要的，还记着 */
  @Test public void theUserFlipsItMeanwhile() {
    settled();
    a = RomAdapt.of(RomAdapt.dataChanged(a.text()), "r", 1);
    during = () -> a.set(app().act.id(), false);
    CrashWatch.clean(a, io::run);
    assertEquals(Collections.singletonList(STAR), a.backs());
  }

  /** 存着的文件：名单里不许的不照做。停过的整个包记录不能丢，要放回去 */
  @Test public void theFileIsCheckedAgain() {
    run("com.maker.sharelink", 1000, PERSISTENT);
    String t = a.text();
    assertEquals(1, RomAdapt.of(t, "r", 1).all().size());
    RomAdapt b = RomAdapt.of(t.replace("com.maker.sharelink", "com.android.settings"), "r", 1);
    assertEquals(1, b.all().size());
    assertEquals(RomAdapt.State.NO, b.all().get(0).state);
    assertEquals(Collections.singletonList("com.android.settings"), b.backs());
    assertTrue(b.on().isEmpty() && !b.may("app com.android.settings") && !b.set("app com.android.settings", true));
    b = RomAdapt.of(b.text(), "r", 1);
    assertEquals("存盘再读还在", Collections.singletonList("com.android.settings"), b.backs());
    b.cleaned("com.android.settings");
    b = RomAdapt.of(b.text(), "r", 1);
    assertTrue("放好了就不再记着", b.backs().isEmpty());
    assertEquals("换回以前的 /data，再放一遍", Collections.singletonList("com.android.settings"), RomAdapt.of(RomAdapt.dataChanged(b.text()), "r", 1).backs());
    b = RomAdapt.of(t.replace("com.maker.sharelink", "x; reboot"), "r", 1);
    assertTrue("不像包名的不要", b.all().isEmpty() && b.live().isEmpty() && b.backs().isEmpty());
  }
}
