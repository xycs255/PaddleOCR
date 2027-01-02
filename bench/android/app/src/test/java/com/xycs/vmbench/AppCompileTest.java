package com.xycs.vmbench;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 补编译的步骤：脚本在本机 sh 里真跑，cmd、getprop、setprop、logcat 是假的（照安卓 14–16 的 ART 服务的输出写），时间是假的；
 * 被冻住的是真的进程（{@code dex2oat64} 这个名字的脚本）。每个包怎么编由 do.<包名> 文件定，编成什么样记在 st.<包名>。
 */
public class AppCompileTest {
  private static final String[] PARTS = AppCompile.parts;
  private static final String HOME = "com.android.launcher", SET = "com.android.settings", CAL = "com.coloros.calendar", WEA = "com.coloros.weather2", ZED = "com.a.zed", BG = "com.a.service", THEME = "com.a.theme";
  private GuestKit kit;
  private File dir;
  private Fake io;

  private static final class Fake implements AppCompile.Io {
    final GuestShell sh;
    long clock = 10_000_000, wall = 1_800_000_000_000L, desk = 0, quiet = Long.MAX_VALUE;
    int cpu = 5, budget = 60;
    boolean auto = true, playing;
    volatile boolean alive = true;
    /** 编的时候脚本丢了：宿主等到时限 */
    boolean lost;
    String busy;
    AppCompile.Pace pace = AppCompile.Pace.FAST;
    AppCompile.Phone phone = new AppCompile.Phone();
    /** 整个灵卓还放得下多少 MB */
    int room = 100_000;
    final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    final List<Long> naps = new ArrayList<>();
    /** 每次要睡的时候叫，返回 false = 这次测试看够了 */
    Supplier<Boolean> onNap = () -> true;
    /** 编着的时候每问一次叫一次 */
    Runnable onTick = () -> {};

    Fake(GuestShell sh) {
      this.sh = sh;
    }

    @Override public GuestShell.Res run(String script, long ms, IntSupplier want) throws IOException {
      if (lost && script.contains("package compile")) {
        sh.run(script, ms);
        clock += ms;
        throw new IOException("等了 " + ms / 1000 + " 秒还没做完，已停止");
      }
      try (GuestShell.Task t = sh.open()) {
        AppCompile.Mark m = new AppCompile.Mark(t.file("hold"), t.file("stop"));
        return t.exec(script, ms, () -> {
          onTick.run();
          m.set(want.getAsInt(), 7);
        });
      }
    }

    @Override public long lag() { return 7; }
    @Override public String crowded(int need, boolean running) { return need <= room ? null : "灵卓占的内存快到手机的线了"; }
    @Override public AppCompile.Pace pace() { return pace; }
    @Override public boolean alive() { return alive; }
    @Override public long now() { return clock + System.nanoTime() / 1_000_000; }
    @Override public long wall() { return wall; }
    @Override public void nap(long ms) throws InterruptedException {
      if (ms <= 0) return;
      naps.add(ms);
      clock += ms;
      desk += ms;
      if (--budget < 0 || !onNap.get()) throw new InterruptedException();
    }
    @Override public void wake() {}
    @Override public long desk() { return desk; }
    @Override public long quiet() { return quiet; }
    @Override public boolean playing() { return playing; }
    @Override public String busy() { return busy; }
    @Override public AppCompile.Phone phone() { return phone; }
    @Override public int cpu() { return cpu; }
    @Override public boolean auto() { return auto; }
    @Override public void note(String s) { notes.add(s); }
    @Override public void changed() {}
  }

  @Before public void setUp() throws Exception {
    kit = new GuestKit(null);
    dir = new File(kit.base, "vm");
    assertTrue(dir.mkdirs());
    File b = kit.base;
    kit.put("p.sdk", "36");
    kit.put("p.fp", "OnePlus/X:16/A/1:user");
    kit.put("p.shared", "skip");
    kit.put("p.threads", "");
    kit.put("meminfo", "MemTotal:  6000000 kB\nMemFree:  100000 kB\nMemAvailable:  3000000 kB\n");
    kit.fake("getprop", "case $1 in ro.build.version.sdk) cat " + b + "/p.sdk;; ro.build.fingerprint) cat " + b + "/p.fp;; pm.dexopt.shared) cat " + b + "/p.shared;; dalvik.vm.background-dex2oat-threads) cat " + b + "/p.threads;; esac; echo");
    kit.fake("setprop", "echo \"setprop $*\" >>" + kit.calls + "\ncase $1 in pm.dexopt.shared) printf %s \"$2\" >" + b + "/p.shared;; dalvik.vm.background-dex2oat-threads) printf %s \"$2\" >" + b + "/p.threads;; esac");
    kit.put("id", "0011223344556677");
    kit.fake("settings", "case $3 in android_id) cat " + b + "/id; echo;; *) echo com.x.ime/.Ime;; esac");
    kit.fake("logcat", "cat " + b + "/starts 2>/dev/null");
    kit.fake("dumpsys", "case $1 in usagestats) cat " + b + "/usage 2>/dev/null;; *) exec cmd package art dump;; esac");
    kit.fake("unzip", "echo \"unzip $*\" >>" + b + "/unzips; for x in $(ls " + b + " | sed -n 's/^dex[.]//p'); do case \"$*\" in */$x-b*) printf '  Length      Date    Time    Name\\n---------  ---------- -----   ----\\n%10d  2009-01-01 00:00   classes.dex\\n       10  2009-01-01 00:00   classes2.dex\\n---------                     -------\\n  1                    2 files\\n' $(($(cat " + b + "/dex.$x) * 1048576));; esac; done");
    // 只认这次测试自己起的
    kit.fake("pidof", "r=; for p in /proc/[0-9]*; do read -r n <$p/comm || continue; case $n in dex2oat64) ;; *) continue;; esac; grep -qa " + b + " $p/cmdline && r=\"$r ${p#/proc/}\"; done 2>/dev/null; echo $r; [ -n \"$r\" ]");
    // 编得慢的：每 0.05 秒记一下，记够 do.ticks 下就编完
    kit.fake("dex2oat64", "i=0; while [ $i -lt $(cat " + b + "/do.ticks) ] && [ -d " + b + " ]; do echo x >>" + b + "/ticks; sleep 0.05; i=$((i + 1)); done");
    kit.fake("stat", "cat " + b + "/statfs");
    kit.put("statfs", "5000000 4096\n");
    kit.fake("cmd", "B=" + b + "\n[ \"$2 $3\" = 'art dump' ] && echo \"dump $4\" >>$B/dumps || echo \"cmd $*\" >>" + kit.calls + "\n"
        + "case \"$2\" in\n"
        + "list) case \"$*\" in *apex*) echo 'package:com.android.art versionCode:360000000';; *) cat $B/pkgs;; esac;;\n"
        + "query-activities) cat $B/icons;;\n"
        + "resolve-activity) echo 'priority=0 preferredOrder=0'; echo " + HOME + "/.Launcher;;\n"
        + "art) if [ $3 = cancel ]; then touch $B/cancelled; echo 'Job cancelled'; exit 0; fi\n"
        + "  sed -n 's/^package:\\(.*\\)=\\([a-z0-9.]*\\) .*/\\2 \\1/p' $B/pkgs | while read p f; do [ -z \"$4\" ] || [ \"$4\" = $p ] || continue; s=$(cat $B/st.$p 2>/dev/null); echo \"[$p]\"; [ \"$s\" = - ] && continue\n"
        + "  echo \"  path: $f\"; echo \"    arm64: [status=${s:-run-from-apk}] [reason=unknown] [primary-abi]\"; echo '      [location is unknown]'; echo \"    arm: [status=run-from-apk] [reason=unknown]\"\n"
        + "  echo '  known secondary dex files:'; echo '    /data/x.jar'; echo '      arm64: [status=run-from-apk] [reason=unknown] [primary-abi]'; done;;\n"
        + "compile) for p; do :; done; how=$(cat $B/do.$p 2>/dev/null); f=speed-profile; case \"$*\" in *'-m speed '*) f=speed;; esac\n"
        + "  end() { echo \"[$p]\"; echo \"DexContainerFileDexoptResult{dexContainerFile=/x, primaryAbi=true, abi=arm64-v8a, actualCompilerFilter=$f, status=$1, dex2oatWallTimeMillis=100, dex2oatCpuTimeMillis=200, sizeBytes=2097152, sizeBeforeBytes=0$2}\"; echo \"Final Status: $1\"; }\n"
        + "  if [ $(cat $B/p.sdk) -lt 34 ]; then case \"$*\" in *' -v '*|*' -p '*) echo 'Error: Unknown option'; exit 1;; esac; [ \"$how\" = slow ] && sleep 2; echo speed-profile >$B/st.$p; echo Success; exit 0; fi\n"
        + "  touch $B/begun; echo \"Job running. To cancel it, run 'pm art cancel 0a1b2c3d-0000-4000-8000-00000000000a' in a separate shell.\"\n"
        + "  [ \"$(cat $B/p.shared)\" = skip ] && { echo \"java.lang.IllegalStateException: Failed to parse compiler filter 'skip'\"; exit 1; }\n"
        + "  case $how in\n"
        + "  fail) end FAILED;;\n  err) echo 'Error: Unknown package'; exit 1;;\n"
        + "  nocode) end SKIPPED ', extendedStatusFlags=[EXTENDED_SKIPPED_NO_DEX_CODE]';;\n  same) end SKIPPED;;\n"
        + "  full) end SKIPPED ', extendedStatusFlags=[EXTENDED_SKIPPED_STORAGE_LOW]';;\n"
        + "  gone) echo 'cmd: Failure calling service package: Broken pipe (32)'; exit 224;;\n"
        + "  sys) end CANCELLED;;\n"
        + "  liar) end PERFORMED;;\n  verify) [ $f = speed ] || f=verify; echo $f >$B/st.$p; end PERFORMED;;\n"
        + "  real) rm -f $B/cancelled; d=$(sed -n \"s/^package:\\(.*\\)=$p .*/\\1/p\" $B/pkgs); dex2oat64 --zip-location=$d --t=$B & k=$!; while kill -0 $k 2>/dev/null; do [ -f $B/cancelled ] && { kill -9 $k; wait $k; end CANCELLED; exit 0; }; sleep 0.02; done; echo $f >$B/st.$p; end PERFORMED;;\n"
        + "  slow|eat) [ $how = eat ] && echo 'MemAvailable:  200000 kB' >$B/meminfo; rm -f $B/cancelled; i=0; while [ $i -lt 200 ] && [ ! -f $B/cancelled ]; do sleep 0.1; i=$((i + 1)); done; end CANCELLED;;\n"
        + "  *) echo $f >$B/st.$p; end PERFORMED;;\n  esac;;\nesac");
    pkgs(BG, ZED, THEME, WEA, CAL, SET, HOME);
    kit.put("icons", CAL + "/.A\n" + WEA + "/.A\n" + SET + "/.A\n" + ZED + "/.A\n");
    kit.put("st." + THEME, "-");
    kit.put("do.ticks", "40");
    AppCompile.meminfo = kit.base + "/meminfo";
    AppCompile.tmp = kit.base.getPath();
    AppCompile.profiles = kit.base + "/profiles";
    AppCompile.parts = new String[] {kit.base + "/rom"};
    io = new Fake(kit.sh());
  }

  @After public void tearDown() {
    AppCompile.meminfo = "/proc/meminfo";
    AppCompile.tmp = "/dev";
    AppCompile.profiles = "/data/misc/profiles";
    AppCompile.parts = PARTS;
    kit.close();
  }

  private void pkgs(String... p) throws Exception {
    StringBuilder s = new StringBuilder();
    for (String x : p) s.append("package:/data/app/~~a==/").append(x).append("-b==/base.apk=").append(x).append(" versionCode:7\n");
    kit.put("pkgs", s.toString());
  }

  private AppCompile boot() {
    AppCompile a = new AppCompile("vm1", dir, io);
    a.limitSec = 20;
    a.slowSec = "0.05";
    return a;
  }

  /** 跑到 onNap 说够了、睡够次数，或者自己结束 */
  private AppCompile go(AppCompile a) {
    try {
      a.run();
    } catch (InterruptedException ok) {
      Thread.interrupted();
    }
    return a;
  }

  /** 这次开机跑到没有要编的 */
  private AppCompile untilDone(AppCompile a) {
    io.onNap = () -> a.view().state != AppCompile.State.DONE && a.view().state != AppCompile.State.STOPPED;
    return go(a);
  }

  private List<String> compiled() throws Exception {
    List<String> l = new ArrayList<>();
    for (String s : kit.calls().split("\n")) if (s.startsWith("cmd package compile")) l.add(s.substring(s.lastIndexOf(' ') + 1));
    return l;
  }

  /** 编了谁、怎么编的 */
  private List<String> how() throws Exception {
    List<String> l = new ArrayList<>();
    for (String s : kit.calls().split("\n")) if (s.startsWith("cmd package compile")) l.add(s.substring(s.lastIndexOf(' ') + 1) + " " + s.replaceAll(".* -m (\\S+) .*", "$1"));
    return l;
  }

  private void profile(String... pkg) throws Exception {
    for (String p : pkg) {
      File d = new File(kit.base, "profiles/cur/0/" + p);
      assertTrue(d.isDirectory() || d.mkdirs());
      kit.put("profiles/cur/0/" + p + "/primary.prof", "x");
    }
  }

  /** 问过系统哪些编成什么样，排好序；光一个「dump 」是全部 */
  private List<String> dumps(int from) throws Exception {
    List<String> l = Files.readAllLines(new File(kit.base, "dumps").toPath());
    l = new ArrayList<>(l.subList(from, l.size()));
    Collections.sort(l);
    return l;
  }

  private int lines(String f) throws Exception {
    File x = new File(kit.base, f);
    return x.exists() ? Files.readAllLines(x.toPath()).size() : 0;
  }

  /** onNap、onTick 里用：不用声明异常 */
  private void set(String name, String text) {
    try {
      kit.put(name, text);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private void clearCalls() throws Exception {
    Files.write(kit.calls.toPath(), new byte[0]);
  }

  private void newBoot() {
    io = new Fake(kit.sh());
  }

  @Test public void homeAndSettingsFirstThenCommonOnes() throws Exception {
    AppCompile a = untilDone(boot());
    assertEquals(Arrays.asList(HOME, SET, CAL, WEA, ZED, BG), compiled());
    AppCompile.View v = a.view();
    assertEquals(AppCompile.State.DONE, v.state);
    assertEquals("应用都编好了", v.line);
    assertEquals(6, v.done);
    assertEquals(6, v.total);
    assertTrue(v.failed.toString(), v.failed.isEmpty());
    String c = kit.calls();
    assertTrue(c, c.contains("cmd package compile -v -p PRIORITY_BACKGROUND -m speed-profile " + HOME + "\n"));
    assertTrue(c, c.contains("setprop pm.dexopt.shared verify"));
    assertTrue(c, c.contains("setprop dalvik.vm.background-dex2oat-threads 4"));
    assertEquals("线程数要改回空的", "", new String(Files.readAllBytes(new File(kit.base, "p.threads").toPath()), StandardCharsets.UTF_8));
    assertEquals("一开始等到桌面满一分钟", 60_000, (long) io.naps.get(0));
  }

  @Test public void nextBootHasNothingToDo() throws Exception {
    untilDone(boot());
    clearCalls();
    newBoot();
    io.phone.level = 5;
    io.phone.plugged = false;
    AppCompile a = boot();
    io.onNap = () -> {
      if (io.naps.size() == 2) assertEquals("电不够的时候连看都不看", AppCompile.Why.BATTERY, a.view().why);
      if (io.naps.size() == 3) io.phone.level = 80;
      if (io.naps.size() == 6) io.phone.level = 5;
      return io.naps.size() < 9;
    };
    go(a);
    assertEquals("没有要编的就不说电不够", "应用都编好了", a.view().line);
    assertEquals(AppCompile.State.DONE, a.view().state);
    assertEquals(Collections.emptyList(), compiled());
  }

  /** 编过的以系统说的为准：恢复出厂、恢复快照以后记录还在，应用却又没编过了 */
  @Test public void afterAResetItCompilesAgain() throws Exception {
    untilDone(boot());
    for (int i = 0; i < 3; i++) {
      for (String p : new String[] {CAL, WEA}) assertTrue(new File(kit.base, "st." + p).delete());
      clearCalls();
      kit.put("id", "001122334455667" + i);
      newBoot();
      untilDone(boot());
      assertEquals(Arrays.asList(CAL, WEA), compiled());
    }
  }

  /** 系统更新：没编成的也再试 */
  @Test public void failedOnesAreSkippedUntilSomethingChanges() throws Exception {
    kit.put("do." + CAL, "fail");
    AppCompile a = untilDone(boot());
    assertEquals(Arrays.asList(CAL + "：系统说没编成"), a.view().failed);
    assertTrue(a.view().line, a.view().line.contains("1 个没编成"));
    assertEquals("一个没成，别的照编", 6, compiled().size());
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(Collections.emptyList(), compiled());
    kit.put("p.fp", "OnePlus/X:16/A/2:user");
    newBoot();
    untilDone(boot());
    assertEquals(Arrays.asList(CAL), compiled());
    clearCalls();  // 应用自己更新了
    kit.put("pkgs", new String(Files.readAllBytes(new File(kit.base, "pkgs").toPath()), StandardCharsets.UTF_8).replace(CAL + " versionCode:7", CAL + " versionCode:8"));
    newBoot();
    untilDone(boot());
    assertEquals(Arrays.asList(CAL), compiled());
  }

  @Test public void threeFailuresInARowStopIt() throws Exception {
    for (String p : new String[] {SET, CAL, WEA}) kit.put("do." + p, "err");
    AppCompile a = boot();
    go(a);
    assertEquals(Arrays.asList(HOME, SET, CAL, WEA), compiled());
    AppCompile.View v = a.view();
    assertEquals(AppCompile.State.STOPPED, v.state);
    assertTrue(v.line, v.line.contains("连着 3 个没编成") && v.line.contains("Unknown package"));
    assertEquals(AppCompile.Why.TROUBLE, v.why);
  }

  /** 每个条件：不满足就不编，而且说得出原因；满足了就编 */
  @Test public void automaticWaitsForTheRightMoment() throws Exception {
    Object[][] when = {
        {AppCompile.Why.AWAY, (Runnable) () -> io.phone.back = !(io.phone.plugged = false)},
        {AppCompile.Why.BATTERY, (Runnable) () -> io.phone.level = (io.phone.plugged = false) ? 0 : AppCompile.LEVEL - 1},
        {AppCompile.Why.USED, (Runnable) () -> io.quiet = 15_000},
        {AppCompile.Why.SAVER, (Runnable) () -> io.phone.saver = true},
        {AppCompile.Why.HOT, (Runnable) () -> io.phone.hot = 2},
        {AppCompile.Why.HOT, (Runnable) () -> io.phone.temp = AppCompile.WARM},
        {AppCompile.Why.RAM, (Runnable) () -> io.phone.low = true},
        {AppCompile.Why.RAM, (Runnable) () -> io.phone.avail = (io.phone.urgent = 944) + AppCompile.NEED - 1},
        {AppCompile.Why.RAM, (Runnable) () -> io.room = AppCompile.NEED - 1},
        {AppCompile.Why.SPACE, (Runnable) () -> io.phone.freeMb = 900},
        {AppCompile.Why.VM_BUSY, (Runnable) () -> io.cpu = 80},
        {AppCompile.Why.SOUND, (Runnable) () -> io.playing = true},
    };
    for (Object[] w : when) {
      newBoot();
      ((Runnable) w[1]).run();
      io.budget = 4;
      AppCompile a = go(boot());
      assertEquals(w[0] + "", Collections.emptyList(), compiled());
      assertEquals(w[0] + "", AppCompile.State.WAIT, a.view().state);
      assertEquals(w[0], a.view().why);
    }
    // 差一点就不算：用着电池、在前台、电量正好、内存正好
    newBoot();
    io.phone.plugged = false;
    io.phone.level = AppCompile.LEVEL;
    io.phone.avail = (io.phone.urgent = 944) + AppCompile.NEED;
    io.phone.temp = AppCompile.WARM - 1;
    io.quiet = 20_000;
    io.room = AppCompile.NEED;
    untilDone(boot());
    assertEquals(6, compiled().size());
    clearCalls();
    for (String p : new String[] {HOME, SET, CAL, WEA, ZED, BG}) assertTrue(new File(kit.base, "st." + p).delete());
    assertTrue(new File(dir, AppCompile.FILE).delete());
    newBoot();
    io.busy = "正在测试";
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals("测试的时候连看都不看", "", kit.calls().replaceAll("(?m)^cmd package (list|query|resolve).*\n", "").trim());
    assertFalse(a.view().line, a.view().line.contains("还剩"));
    newBoot();
    io.phone.saver = true;
    AppCompile b = boot();
    io.onNap = () -> {
      if (io.naps.size() == 3) io.phone.saver = false;
      return b.view().state != AppCompile.State.DONE;
    };
    go(b);
    assertEquals(6, compiled().size());
  }

  @Test public void turnedOffMeansOff() throws Exception {
    io.auto = false;
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals("", kit.calls());
    assertEquals(AppCompile.State.OFF, a.view().state);
    assertEquals(AppCompile.Why.OFF, a.view().why);
  }

  /** 在编 pkg、dex2oat 跑起来以后，一碰屏幕；放开以后过 up 次再算停手 */
  private void touchOnce(AppCompile a, String pkg, int up) {
    int[] n = {0};
    io.onTick = () -> {
      if (n[0] == 0 && pkg.equals(a.view().now) && ticks() > 5) {
        io.quiet = 0;
        n[0] = 1;
      } else if (n[0] > 0 && ++n[0] == up) {
        io.quiet = AppCompile.Pace.FAST.resume;
      }
    };
  }

  private int ticks() {
    try {
      return lines("ticks");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  /** 一碰屏幕就冻住 dex2oat，松手十秒接着编同一个：不从头来，也没叫系统取消 */
  @Test public void aTouchFreezesItAndItGoesOn() throws Exception {
    kit.put("do." + SET, "real");
    AppCompile a = boot();
    int[] at = {-1, -1, 0};
    touchOnce(a, SET, 200);
    Runnable touch = io.onTick;
    long[] span = {0, 0};
    io.onTick = () -> {
      if (span[0] == 0 && SET.equals(a.view().now)) span[0] = System.nanoTime();
      if (span[1] == 0 && CAL.equals(a.view().now)) span[1] = System.nanoTime();
      touch.run();
      if (io.quiet != 0) return;
      if (++at[2] == 20) at[0] = ticks();
      if (at[2] == 50) at[1] = ticks();
    };
    io.onNap = () -> {
      io.quiet = 3_600_000;
      return a.view().state != AppCompile.State.DONE;
    };
    go(a);
    assertEquals(Arrays.asList(HOME, SET, CAL, WEA, ZED, BG), compiled());
    assertTrue("编着的时候在跑：" + at[0], at[0] > 5);
    assertEquals("冻住以后一下也没动", at[0], at[1]);
    assertEquals("接着编完", 40, ticks());
    assertFalse(kit.calls(), kit.calls().contains("art cancel"));
    String s = a.report();
    Matcher m = Pattern.compile("碰到屏幕停过 1 次（接着编完 1），从按下到停住最慢 (\\d+) 毫秒").matcher(s);
    assertTrue(s, m.find());
    assertTrue(s, Integer.parseInt(m.group(1)) >= 57 && Integer.parseInt(m.group(1)) < 1_000);
    assertTrue(io.notes.toString(), io.notes.toString().contains(SET + "，常用的部分编好了") && io.notes.toString().contains("中间停过 1 次"));
    // 冻着的时间不算在它头上
    assertTrue(AppCompile.Book.load(new File(dir, AppCompile.FILE)).apps.get(SET).ms < (span[1] - span[0]) / 1_000_000 - 1_000);
  }

  /** 一直在用：冻够久就取消，让出内存。不算失败，停手够久再从它开始 */
  @Test public void heldTooLongIsCancelledAndComesBack() throws Exception {
    kit.put("do." + SET, "real");
    AppCompile a = boot();
    a.heldSec = 1;
    touchOnce(a, SET, 100_000);
    boolean[] waited = {false};
    io.onNap = () -> {
      if (io.quiet == 0) {
        waited[0] = true;
        AppCompile.View v = a.view();
        assertEquals(AppCompile.Why.USED, v.why);
        assertTrue(v.failed.isEmpty());
        assertEquals("还剩的连它在内", 5, v.total - v.done);
        set("do." + SET, "");
        io.quiet = 3_600_000;
      }
      return a.view().state != AppCompile.State.DONE;
    };
    go(a);
    assertTrue(waited[0]);
    assertTrue(kit.calls(), kit.calls().contains("cmd package art cancel 0a1b2c3d-0000-4000-8000-00000000000a"));
    assertEquals(Arrays.asList(HOME, SET, SET, CAL, WEA, ZED, BG), compiled());
    assertTrue(ticks() < 40);
    assertTrue(a.report(), a.report().contains("没编完就取消 1 次"));
    assertTrue(io.notes.toString(), io.notes.toString().contains("先停下，你在用虚拟机"));
  }

  /** 冻着的时候虚拟机内存少了：人要用，马上让出来 */
  @Test public void heldWhileMemoryIsShortIsCancelled() throws Exception {
    kit.put("do." + SET, "real");
    AppCompile a = boot();
    touchOnce(a, SET, 100_000);
    Runnable touch = io.onTick;
    io.onTick = () -> {
      touch.run();
      if (io.quiet == 0) set("meminfo", "MemAvailable:  450000 kB\n");
    };
    io.onNap = () -> io.quiet != 0;
    long t0 = System.nanoTime();
    go(a);
    assertEquals(Arrays.asList(HOME, SET), compiled());
    assertTrue(kit.calls().contains("art cancel"));
    assertTrue("不等一分钟", System.nanoTime() - t0 < 20_000_000_000L);
  }

  /** 找不到它的 dex2oat（还没起来）：直接取消，不干等 */
  @Test public void aTouchBeforeDex2oatIsThereCancels() throws Exception {
    kit.put("do." + SET, "slow");
    AppCompile a = boot();
    File begun = new File(kit.base, "begun");
    io.onTick = () -> {
      if (begun.exists() && SET.equals(a.view().now)) io.quiet = 0;
    };
    io.onNap = () -> io.quiet != 0;
    go(a);
    assertEquals(Arrays.asList(HOME, SET), compiled());
    assertTrue(kit.calls(), kit.calls().contains("art cancel"));
    assertTrue(a.view().failed.isEmpty());
  }

  /** 老是被打断的让到后面，别的先编 */
  @Test public void theOneAlwaysInterruptedStepsAside() throws Exception {
    pkgs(HOME, SET, CAL);
    kit.put("do." + SET, "slow");
    AppCompile a = boot();
    File begun = new File(kit.base, "begun");
    io.onTick = () -> {
      if (SET.equals(a.view().now) && begun.exists()) io.quiet = 0;
    };
    io.onNap = () -> {
      assertTrue(begun.delete() || io.quiet != 0);
      io.quiet = 3_600_000;
      try {
        if (compiled().contains(CAL)) set("do." + SET, "");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
      return a.view().state != AppCompile.State.DONE;
    };
    go(a);
    assertEquals(Arrays.asList(HOME, SET, SET, SET, CAL), compiled().subList(0, 5));
  }

  /** 系统自己在编、在装应用：不凑热闹，也不冻它的 */
  @Test public void someoneElsesDex2oatIsWaitedFor() throws Exception {
    kit.put("do.ticks", "100000");
    Process p = new ProcessBuilder(new File(kit.bin, "dex2oat64").getPath(), "--zip-location=/data/app/other/base.apk").start();
    try {
      while (lines("ticks") == 0) Thread.sleep(10);
      AppCompile a = boot();
      io.budget = 4;
      go(a);
      assertEquals(Collections.emptyList(), compiled());
      assertEquals(AppCompile.Why.SYSTEM, a.view().why);
      assertTrue(a.view().failed.isEmpty());
    } finally {
      p.destroyForcibly().waitFor();
    }
    newBoot();
    untilDone(boot());
    assertEquals(6, compiled().size());
  }

  /** 人装应用也会起 dex2oat：冻的只是我们这个 */
  @Test public void onlyOursIsFrozen() throws Exception {
    pkgs(HOME, SET);
    kit.put("do." + SET, "real");
    AppCompile a = boot();
    File other = new File(kit.base, "other");
    kit.put("bin/o", "");
    Process[] p = {null};
    int[] n = {0, 0, 0};
    touchOnce(a, SET, 60);
    Runnable touch = io.onTick;
    io.onTick = () -> {
      if (p[0] == null && SET.equals(a.view().now) && ticks() > 2) {
        try {
          File d = new File(kit.base, "b2/dex2oat64");
          assertTrue(d.getParentFile().mkdirs());
          Files.write(d.toPath(), ("#!/bin/sh\nwhile [ -d " + kit.base + " ]; do echo x >>" + other + "; sleep 0.02; done\n").getBytes(StandardCharsets.UTF_8));
          assertTrue(d.setExecutable(true));
          p[0] = new ProcessBuilder(d.getPath(), "--zip-location=/data/app/~~b==/" + SET + ".other/base.apk").start();
        } catch (IOException e) {
          throw new AssertionError(e);
        }
      }
      touch.run();
      if (io.quiet != 0) return;
      try {
        if (++n[2] == 20) n[0] = lines("other");
        if (n[2] == 50) n[1] = lines("other");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    };
    try {
      io.onNap = () -> compiledSize() < 2;
      go(a);
    } finally {
      if (p[0] != null) p[0].destroyForcibly().waitFor();
    }
    assertTrue(n[0] + " " + n[1], n[1] > n[0] + 3);
    assertEquals(40, ticks());
  }

  private int compiledSize() {
    try {
      return compiled().size();
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  /** 没有使用记录：只编一部分会退成只校验，接着全编；没图标的后台应用不占这个地方 */
  @Test public void noProfileMeansAllOfIt() throws Exception {
    for (String p : new String[] {HOME, CAL, BG}) kit.put("do." + p, "verify");
    AppCompile a = untilDone(boot());
    assertEquals(Arrays.asList(HOME + " speed-profile", HOME + " speed", SET + " speed-profile", CAL + " speed-profile", CAL + " speed", WEA + " speed-profile", ZED + " speed-profile", BG + " speed-profile"), how());
    assertEquals(6, a.view().done);
    assertEquals("只校验的不算编好", 5, a.view().made);
    assertTrue(a.report(), a.report().contains("常用部分 3，全部 2，只校验 1"));
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(Collections.emptyList(), compiled());
  }

  /** 系统说只校验过的：没有使用记录就直接全编，不先白编一遍；有记录的只编一部分；没图标的不管 */
  @Test public void verifiedOnesGoStraightToFull() throws Exception {
    for (String p : new String[] {HOME, SET, CAL, WEA, ZED, BG}) kit.put("st." + p, "verify");
    profile(SET, WEA);
    untilDone(boot());
    assertEquals(Arrays.asList(HOME + " speed", SET + " speed-profile", CAL + " speed", WEA + " speed-profile", ZED + " speed"), how());
  }

  /** 代码特别大的不全编；全编的总数到头了也不再加；过一天有了使用记录就编常用的部分 */
  @Test public void hugeOnesWaitForAProfile() throws Exception {
    pkgs(HOME, SET, CAL);
    kit.put("do." + SET, "verify");
    kit.put("dex." + SET, "" + (AppCompile.ONE_MB / AppCompile.GROW + 1));
    kit.put("do." + CAL, "verify");
    kit.put("dex." + CAL, "" + AppCompile.ONE_MB / AppCompile.GROW);
    AppCompile a = untilDone(boot());
    assertEquals(Arrays.asList(HOME + " speed-profile", SET + " speed-profile", CAL + " speed-profile", CAL + " speed"), how());
    assertTrue("不是失败", a.view().failed.isEmpty());
    assertEquals(2, a.view().made);
    assertTrue(io.notes.toString(), io.notes.toString().contains(SET + " 不全编：全编预计要 453 MB"));
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(Collections.emptyList(), how());
    profile(SET);
    kit.put("do." + SET, "");
    newBoot();
    io.wall += AppCompile.VERIFY_AGAIN + 1;
    untilDone(boot());
    assertEquals(Arrays.asList(SET + " speed-profile"), how());
  }

  private void spent(String pkg, long mb) {
    AppCompile.Book b = AppCompile.Book.load(new File(dir, AppCompile.FILE));
    b.apps.get(pkg).bytes = mb << 20;
    b.sign = "";
    b.save(new File(dir, AppCompile.FILE));
  }

  @Test public void spaceHasALimit() throws Exception {
    untilDone(boot());
    clearCalls();
    // 全编的用满了：没有使用记录的不全编，别的照编
    spent(HOME, AppCompile.FULL_MB);
    for (String p : new String[] {CAL, WEA}) assertTrue(new File(kit.base, "st." + p).delete());
    kit.put("do." + CAL, "verify");
    kit.put("dex." + CAL, "10");
    newBoot();
    untilDone(boot());
    assertEquals(Arrays.asList(CAL + " speed-profile", WEA + " speed-profile"), how());
    clearCalls();
    spent(HOME, AppCompile.ALL_MB);
    assertTrue(new File(kit.base, "st." + WEA).delete());
    newBoot();
    AppCompile a = untilDone(boot());
    assertEquals(Collections.emptyList(), how());
    assertEquals(AppCompile.State.DONE, a.view().state);
    assertTrue(io.notes.toString(), io.notes.toString().contains("不再加了"));
    // 卸载了占地方的那个：又能编了
    pkgs(WEA, CAL, SET);
    newBoot();
    untilDone(boot());
    assertEquals(Arrays.asList(WEA + " speed-profile"), how());
  }

  /** 桌面、系统界面、设置、输入法、授权的框先来，再按打开过几次，再是常用的 */
  @Test public void mostUsedFirst() throws Exception {
    String ui = "com.android.systemui", ime = "com.x.ime", perm = "com.google.android.permissioncontroller";
    pkgs(BG, ZED, WEA, CAL, perm, ime, SET, ui, HOME);
    kit.put("usage", "user=0\n  In-memory daily stats\n    packages\n"
        + "      package=" + ZED + " totalTimeUsed=\"01:02\" lastTimeUsed=\"2027-01-01 10:00:00\" totalTimeVisible=\"01:02\" lastTimeVisible=\"x\" lastTimeComponentUsed=\"x\" totalTimeFS=\"00:00\" lastTimeFS=\"x\" appLaunchCount=5\n"
        + "      package=" + WEA + " totalTimeUsed=\"00:02\" appLaunchCount=4\n      package=" + CAL + " totalTimeUsed=\"00:00\" appLaunchCount=0\n  In-memory yearly stats\n"
        + "      package=" + WEA + " totalTimeUsed=\"00:09\" appLaunchCount=12\n      package=" + ZED + " totalTimeUsed=\"00:02\" appLaunchCount=5\n");
    untilDone(boot());
    assertEquals(Arrays.asList(HOME, ui, SET, ime, perm, WEA, ZED, CAL, BG), compiled());
  }

  /** 装了新的、更新了一个：不用重新开机，也不把全部应用再查一遍 */
  @Test public void newAndUpdatedOnesAreAdded() throws Exception {
    pkgs(HOME, SET, CAL);
    AppCompile a = boot();
    boolean[] did = {false};
    io.onNap = () -> {
      if (a.view().state != AppCompile.State.DONE) return true;
      if (did[0]) return false;
      did[0] = true;
      try {
        assertEquals("从头看了一遍，编完只核对编过的", Arrays.asList("dump ", "dump " + HOME, "dump " + SET, "dump " + CAL), dumps(0));
        assertTrue(new File(kit.base, "dumps").delete());
        clearCalls();
        pkgs(HOME, SET, CAL, WEA);
        String s = new String(Files.readAllBytes(new File(kit.base, "pkgs").toPath()), StandardCharsets.UTF_8);
        kit.put("pkgs", s.replace(SET + " versionCode:7", SET + " versionCode:8"));
        assertTrue(new File(kit.base, "st." + SET).delete());
      } catch (Exception e) {
        throw new AssertionError(e);
      }
      io.quiet = 30_000;  // 刚用过
      return true;
    };
    io.budget = 40;
    go(a);
    assertEquals(Arrays.asList(SET, WEA), compiled());
    assertEquals("只问这两个，编完再核对一遍", Arrays.asList("dump " + SET, "dump " + SET, "dump " + WEA, "dump " + WEA), dumps(0));
    assertTrue(io.notes.toString(), io.notes.toString().contains("有新装或者更新了的，没编过的 2 个"));
  }

  /** 编着的时候又装了一个：核对的那一眼看见了它，不能就此当成看过 */
  @Test public void installedWhileCompilingIsNotMissed() throws Exception {
    pkgs(HOME, SET);
    AppCompile a = boot();
    io.onTick = () -> {
      if (!SET.equals(a.view().now)) return;
      try {
        pkgs(HOME, SET, CAL);
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    };
    io.quiet = 30_000;
    io.onNap = () -> compiledSize() < 3;
    go(a);
    assertEquals(Arrays.asList(HOME, SET, CAL), compiled());
  }

  /** 没用过就不去问：手机放着，虚拟机不该一直被叫醒 */
  @Test public void untouchedMeansNoQuestions() throws Exception {
    untilDone(boot());
    clearCalls();
    newBoot();
    io.budget = 40;
    go(boot());
    assertEquals(1, kit.calls().split("list packages -e").length - 1);
  }

  /** 上次都编好了、什么都没变：这次开机只看一眼名单，不惊动 ART；过一天从头看 */
  @Test public void nothingChangedMeansNoDump() throws Exception {
    untilDone(boot());
    int n = lines("dumps");
    newBoot();
    AppCompile a = untilDone(boot());
    assertEquals(n, lines("dumps"));
    assertEquals(6, a.view().made);
    newBoot();
    io.wall += AppCompile.VERIFY_AGAIN + 1;
    untilDone(boot());
    assertEquals(n + 1, lines("dumps"));
    kit.put("p.fp", "OnePlus/X:16/A/3:user");
    newBoot();
    untilDone(boot());
    assertEquals("系统更新了要从头看", n + 2, lines("dumps"));
  }

  /** 安全模式：v183 以前的规矩——要充电、等得久、两条线、不全编、碰了就取消 */
  @Test public void safeModeKeepsTheOldRules() throws Exception {
    io.pace = AppCompile.Pace.SAFE;
    io.phone.plugged = false;
    io.phone.level = 90;
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals(AppCompile.Why.CHARGE, a.view().why);
    assertEquals(180_000, (long) io.naps.get(0));
    newBoot();
    io.pace = AppCompile.Pace.SAFE;
    io.quiet = 119_000;
    io.budget = 4;
    a = go(boot());
    assertEquals(AppCompile.Why.USED, a.view().why);
    newBoot();
    io.pace = AppCompile.Pace.SAFE;
    io.phone.tight = true;
    io.budget = 4;
    a = go(boot());
    assertEquals(AppCompile.Why.RAM, a.view().why);
    newBoot();
    io.pace = AppCompile.Pace.SAFE;
    kit.put("meminfo", "MemAvailable:  1000000 kB\n");
    io.budget = 4;
    a = go(boot());
    assertTrue(a.view().line, a.view().line.contains("可用 976 MB，要 1000"));
    assertEquals(Collections.emptyList(), how());
    kit.put("meminfo", "MemAvailable:  3000000 kB\n");
    newBoot();
    io.pace = AppCompile.Pace.SAFE;
    io.phone.temp = 450;  // 这些是 v184 才有的门槛
    io.phone.avail = io.phone.urgent = 944;
    io.room = -1;
    kit.put("do." + HOME, "verify");
    kit.put("do." + SET, "real");
    AppCompile b = boot();
    touchOnce(b, SET, 100_000);
    io.onNap = () -> io.quiet != 0;
    go(b);
    assertEquals(Arrays.asList(HOME + " speed-profile", SET + " speed-profile"), how());
    assertTrue(kit.calls(), kit.calls().contains("art cancel") && kit.calls().contains("background-dex2oat-threads 2"));
    assertFalse(b.report(), b.report().contains("碰到屏幕停过"));
  }

  /** 在后台少用几条线；厂商自己定了几条就听厂商的 */
  @Test public void threads() throws Exception {
    io.phone.back = true;
    untilDone(boot());
    assertTrue(kit.calls(), kit.calls().contains("background-dex2oat-threads 2") && !kit.calls().contains("background-dex2oat-threads 4"));
    assertTrue(new File(kit.base, "st." + CAL).delete() && new File(dir, AppCompile.FILE).delete());
    kit.put("p.threads", "6");
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(1, compiled().size());
    assertFalse(kit.calls(), kit.calls().contains("background-dex2oat-threads"));
  }

  /** 虚拟机内存不够：开始前就不动；编到一半低过线就取消，两次都这样就跳过它 */
  @Test public void lowGuestMemoryStopsIt() throws Exception {
    kit.put("meminfo", "MemAvailable:  600000 kB\n");
    for (String p : new String[] {HOME, SET, CAL, WEA, ZED, BG}) kit.put("dex." + p, "200");
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals(Collections.emptyList(), compiled());
    assertEquals(AppCompile.Why.VM_RAM, a.view().why);
    assertTrue(a.view().line, a.view().line.contains("虚拟机内存不够（可用 585 MB，要 700）"));
    kit.put("dex." + CAL, "60");  // 大的放不下，不挡着后面小的
    newBoot();
    io.budget = 6;
    a = go(boot());
    assertEquals(Arrays.asList(CAL), compiled());
    clearCalls();
    for (String p : new String[] {HOME, SET, CAL, WEA, ZED, BG}) assertTrue(new File(kit.base, "dex." + p).delete());
    assertTrue(new File(kit.base, "st." + CAL).delete() && new File(dir, AppCompile.FILE).delete());
    kit.put("meminfo", "MemAvailable:  3000000 kB\n");
    kit.put("do." + SET, "eat");
    newBoot();
    AppCompile b = boot();
    io.onNap = () -> {
      try {
        kit.put("meminfo", "MemAvailable:  3000000 kB\n");
      } catch (IOException e) {
        throw new AssertionError(e);
      }
      return b.view().state != AppCompile.State.DONE;
    };
    // 第二次取消以后不睡，直接编下一个：这时内存还是低的，会再等一次，等的时候恢复
    go(b);
    assertEquals(Arrays.asList(HOME, SET, SET), compiled().subList(0, 3));
    assertEquals(7, compiled().size());
    assertEquals(1, b.view().failed.size());
    assertTrue(b.view().failed.get(0), b.view().failed.get(0).startsWith(SET + "：虚拟机内存不够"));
  }

  /** 系统服务重启、控制台没反应：不是应用的错，不记成「以后跳过」；连着三次这次开机就不再试，下次照常 */
  @Test public void aSystemHiccupIsNotTheAppsFault() throws Exception {
    kit.put("do." + HOME, "gone");
    AppCompile a = boot();
    io.budget = 20;
    go(a);
    assertEquals(Arrays.asList(HOME, HOME, HOME), compiled());
    assertEquals(AppCompile.State.STOPPED, a.view().state);
    assertTrue(a.view().line, a.view().line.contains("跑不了编译的命令") && a.view().line.contains("Broken pipe"));
    assertTrue(a.view().failed.isEmpty());
    kit.put("do." + HOME, "");
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(6, compiled().size());
  }

  /** 系统自己取消了：过一会儿再来一次，还是这样才跳过 */
  @Test public void cancelledByTheSystemGetsASecondTry() throws Exception {
    pkgs(HOME, SET, CAL);
    kit.put("do." + SET, "sys");
    AppCompile a = untilDone(boot());
    assertEquals(Arrays.asList(HOME, SET, SET, CAL), compiled());
    assertEquals(Arrays.asList(SET + "：两次都被系统取消了"), a.view().failed);
  }

  @Test public void lowStorageStopsIt() throws Exception {
    kit.put("statfs", "100000 4096\n");
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals(Collections.emptyList(), compiled());
    assertTrue(a.view().line, a.view().line.contains("虚拟机存储不够（剩 390 MB）"));
    kit.put("statfs", "5000000 4096\n");
    kit.put("do." + HOME, "full");
    newBoot();
    io.budget = 4;
    a = go(boot());
    assertTrue("系统自己说存储不够也一样，不算失败", a.view().line.contains("虚拟机存储不够") && a.view().failed.isEmpty());
  }

  @Test public void tooLongIsAFailure() throws Exception {
    pkgs(HOME, SET);
    kit.put("do." + HOME, "slow");
    AppCompile a = boot();
    a.limitSec = 1;
    untilDone(a);
    assertEquals(Arrays.asList(HOME, SET), compiled());
    assertTrue(a.view().failed.toString(), a.view().failed.get(0).contains("还没完"));
  }

  /** 编完系统还说没编过：只编一次，不每次开机都来 */
  @Test public void compiledButStillRawIsNotRepeated() throws Exception {
    pkgs(HOME, SET);
    kit.put("do." + SET, "liar");
    AppCompile a = untilDone(boot());
    assertEquals(Arrays.asList(HOME, SET), compiled());
    assertEquals(Arrays.asList(SET + "：编完了，系统仍说没编过"), a.view().failed);
    newBoot();
    untilDone(boot());
    assertEquals(2, compiled().size());
  }

  @Test public void noCodeAndNothingToDoAreNotFailures() throws Exception {
    kit.put("do." + ZED, "nocode");
    kit.put("do." + BG, "same");
    AppCompile a = untilDone(boot());
    assertTrue(a.view().failed.isEmpty());
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(Collections.emptyList(), compiled());
  }

  /** 没图标的还是只校验，不再管；有图标的全编以后也不再来 */
  @Test public void verifiedServicesAreLeftAlone() throws Exception {
    kit.put("do." + CAL, "verify");
    kit.put("do." + BG, "verify");
    untilDone(boot());
    clearCalls();
    newBoot();
    io.wall += AppCompile.VERIFY_AGAIN + 1;
    untilDone(boot());
    assertEquals(Collections.emptyList(), compiled());
  }

  /** 手机的时钟往回调了，也不会一直编同一个 */
  @Test public void aClockSetBackDoesNotLoop() throws Exception {
    kit.put("do." + CAL, "verify");
    AppCompile a = boot();
    io.onTick = () -> {
      if (CAL.equals(a.view().now)) io.wall = 1_700_000_000_000L + io.naps.size();
      else io.wall = 1_600_000_000_000L;
    };
    untilDone(a);
    assertEquals(7, compiled().size());
  }

  /** 安卓 13 及以前停不下来：不编 */
  @Test public void olderAndroid() throws Exception {
    kit.put("p.sdk", "33");
    io.budget = 5;
    AppCompile no = go(boot());
    assertEquals(Collections.emptyList(), compiled());
    assertEquals(AppCompile.State.WAIT, no.view().state);
    assertEquals(AppCompile.Why.OLD, no.view().why);
  }

  /** 编着编着手机热了：取消；凉下来以后也再等几分钟，不贴着那条线一停一编 */
  @Test public void afterHeatItCoolsForAWhile() throws Exception {
    kit.put("do." + SET, "slow");
    AppCompile a = boot();
    io.onTick = () -> {
      if (SET.equals(a.view().now) && new File(kit.base, "begun").exists() && io.naps.size() < 2) io.phone.hot = 2;
    };
    long[] hot = {0}, went = {0};
    List<String> lines = new ArrayList<>();
    io.onNap = () -> {
      if (io.phone.hot == 2) {
        hot[0] = io.now();
        io.phone.hot = 0;
        try {
          kit.put("do." + SET, "");
        } catch (IOException e) {
          throw new AssertionError(e);
        }
      } else if (hot[0] > 0 && a.view().state == AppCompile.State.WAIT) {
        lines.add(a.view().line);
        went[0] = io.now() - hot[0];
      }
      return a.view().state != AppCompile.State.DONE;
    };
    go(a);
    assertEquals(7, compiled().size());
    assertTrue(lines.toString(), lines.get(0).contains("刚热过"));
    assertTrue("" + went[0], went[0] > AppCompile.COOL - 60_000);
    assertTrue(a.view().failed.isEmpty());
  }

  /** 编一阵歇一下，歇的时候看虚拟机自己忙不忙 */
  @Test public void takesARestToSeeWhetherTheVmIsBusy() throws Exception {
    AppCompile a = boot();
    boolean[] once = {false};
    io.onTick = () -> {
      if (once[0] || !HOME.equals(a.view().now)) return;
      once[0] = true;
      io.clock += AppCompile.SPELL + 1;
      io.cpu = 90;
    };
    io.budget = 6;
    go(a);
    assertEquals(Arrays.asList(HOME), compiled());
    assertTrue(io.naps.toString(), io.naps.contains(AppCompile.REST));
    assertTrue(a.view().line, a.view().line.contains("虚拟机正忙"));
  }

  /** 脚本自己没了（宿主等过了头）：系统那边可能还在编，不能接着编下一个 */
  @Test public void aLostScriptStopsItForThisBoot() throws Exception {
    io.lost = true;
    AppCompile b = boot();
    io.budget = 5;
    go(b);
    assertEquals(Arrays.asList(HOME), compiled());
    assertEquals(AppCompile.State.STOPPED, b.view().state);
    assertTrue(b.view().line, b.view().line.contains("一直没编完"));
  }

  /** 系统说没编过、又说不用编的：当天不再问；过一天再问一次，不会永远不管（/data 换过、记录却还在的时候） */
  @Test public void nothingToDoIsAskedAgainADayLater() throws Exception {
    pkgs(HOME, SET);
    kit.put("do." + SET, "same");
    untilDone(boot());
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(Collections.emptyList(), compiled());
    kit.put("do." + SET, "");
    newBoot();
    io.wall += AppCompile.VERIFY_AGAIN + 1;
    untilDone(boot());
    assertEquals(Arrays.asList(SET), compiled());
  }

  /** 换了 /data（恢复出厂、恢复快照），记录跟着没；复制一台不带过去 */
  @Test public void recordsGoWithTheData() throws Exception {
    untilDone(boot());
    File f = new File(dir, AppCompile.FILE), other = new File(kit.base, "vm2");
    assertTrue(f.exists() && other.mkdirs());
    VmStore.adaptData(dir, other);
    assertFalse(new File(other, AppCompile.FILE).exists());
    assertTrue(f.exists());
    VmStore.adaptData(dir, dir);
    assertFalse(f.exists());
  }

  /** 没编过的里面，有几个自己带着 odex：头一眼的数，编完也不变 */
  @Test public void countsTheOnesWhoseOwnOdexWasNotUsed() throws Exception {
    File r = new File(kit.base, "rom");
    StringBuilder s = new StringBuilder();
    for (String p : new String[] {CAL, WEA, SET}) s.append("package:").append(r).append("/priv-app/").append(p).append('/').append(p).append(".apk=").append(p).append(" versionCode:7\n");
    kit.put("pkgs", s.toString());
    kit.put("st." + SET, "speed-profile");
    for (String p : new String[] {CAL, SET}) {
      File o = new File(r, "priv-app/" + p + "/oat/arm64");
      assertTrue(o.mkdirs() && new File(o, p + ".vdex").createNewFile());
    }
    AppCompile a = untilDone(boot());
    assertTrue(a.report(), a.report().contains("没编过的 2 个，其中自己带着 odex 或 vdex、系统却没用上的 1 个：" + CAL + "\n"));
  }

  @Test public void theVmGoingAwayLeavesNoRecord() throws Exception {
    kit.put("do." + HOME, "slow");
    AppCompile a = boot();
    io.onTick = () -> {
      if (HOME.equals(a.view().now)) io.alive = false;
    };
    go(a);
    assertTrue(AppCompile.Book.load(new File(dir, AppCompile.FILE)).apps.isEmpty());
    assertEquals("虚拟机关了", a.view().line);
    assertEquals(AppCompile.State.OFF, a.view().state);
  }

  @Test public void whenItCannotAskItStops() throws Exception {
    kit.put("pkgs", "");
    AppCompile a = go(boot());
    assertEquals(AppCompile.State.STOPPED, a.view().state);
    assertTrue(a.view().line, a.view().line.contains("问不到虚拟机里装了哪些应用"));
    assertEquals(3, kit.calls().split("list packages -e").length - 1);
  }

  private static final String S = "12-27 12:53:%d.283  6544  6544 I Quality : Odex status:%s filter:%s reason:unknown location:%s cost:121\n";

  /** 启动时没编过的：真机日志里的原样；先编它们里常用以外的，次数写进摘要，几次开机都留着 */
  @Test public void coldStartsAreCountedAndGoFirst() throws Exception {
    kit.put("starts", "--------- beginning of main\n"
        + String.format(S, 56, "io-error-no-oat", "run-from-apk", "/data/app/~~a==/" + BG + "-b==/base.apk")
        + String.format(S, 57, "io-error-no-oat", "run-from-apk", "/data/app/~~a==/" + BG + "-b==/base.apk")
        + String.format(S, 58, "up-to-date", "speed-profile", "/system_ext/priv-app/SystemUI/SystemUI.apk"));
    untilDone(boot());
    assertEquals(Arrays.asList(HOME, SET, CAL, WEA, BG, ZED), compiled());
    kit.put("starts", String.format(S, 58, "up-to-date", "speed-profile", "/system_ext/priv-app/SystemUI/SystemUI.apk"));
    newBoot();
    AppCompile a = untilDone(boot());
    AppCompile.Book b = AppCompile.Book.load(new File(dir, AppCompile.FILE));
    assertEquals(2, b.boots.size());
    String s = AppCompile.section(b, "开着；" + a.view().line, 0, Collections.singleton(String.format(S, 1, "io-error-no-oat", "run-from-apk", "/data/app/x/Clock.apk").trim()));
    assertTrue(s, s.startsWith("==应用编译==\n开着；应用都编好了\n这个系统上我们编了 6 个（常用部分 6，全部 0，只校验 0），共 "));
    assertTrue(s, s.contains("12 MB") && s.contains("还剩 0 个"));
    assertTrue(s, s.contains("最近一次 0/1，再前 2/3"));
    assertTrue(s, s.contains("Clock.apk=1"));
  }

  @Test public void brokenRecordsDoNotMatter() throws Exception {
    Files.write(new File(dir, AppCompile.FILE).toPath(), "sys\tx\nboot\ta\tb\tc\napp\t\nbad".getBytes(StandardCharsets.UTF_8));
    untilDone(boot());
    assertEquals(6, compiled().size());
  }

  /** ART 服务的几种结尾 */
  @Test public void readsWhatTheSystemSays() {
    AppCompile a = boot();
    String head = "mem=3000\nneed=700\nfree=9000\nwant=1600\nheld=2\nfrozen=1500\nslow=60\npeak=410\ndex=44\nrc=0\nstop=%s\n==log\n[com.lib]\nDexContainerFileDexoptResult{actualCompilerFilter=speed, status=SKIPPED, dex2oatWallTimeMillis=0, sizeBytes=5, sizeBeforeBytes=0}\n[com.x]\n";
    String ok = "DexContainerFileDexoptResult{dexContainerFile=/x, primaryAbi=true, abi=arm64-v8a, actualCompilerFilter=verify, status=PERFORMED, dex2oatWallTimeMillis=1, dex2oatCpuTimeMillis=2, sizeBytes=77, sizeBeforeBytes=0}\nFinal Status: PERFORMED\n";
    AppCompile.Out o = a.parseOut("com.x", String.format(head, "") + ok);
    assertEquals(AppCompile.Out.Kind.OK, o.kind);
    assertEquals("verify", o.filter);
    assertEquals(77, o.bytes);
    assertEquals("2 1500 60 410 44", o.held + " " + o.frozen + " " + o.slow + " " + o.peak + " " + o.dex);
    assertEquals(AppCompile.Out.Kind.OTHER, a.parseOut("com.x", "other=1\n").kind);
    assertEquals(AppCompile.Out.Kind.BIG, a.parseOut("com.x", "mem=3000\nneed=700\nfree=9000\nwant=1600\nbig=900\n").kind);
    assertEquals("说停的时候刚好编完", AppCompile.Out.Kind.OK, a.parseOut("com.x", String.format(head, "stop") + ok).kind);
    assertEquals(AppCompile.Out.Kind.STOPPED, a.parseOut("com.x", String.format(head, "stop") + "Final Status: CANCELLED\n").kind);
    o = a.parseOut("com.x", String.format(head, "") + "Final Status: CANCELLED\n");
    assertEquals("不是我们取消的", AppCompile.Out.Kind.CANCELLED, o.kind);
    assertEquals(AppCompile.Out.Kind.LOST, a.parseOut("com.x", "").kind);
    assertEquals(AppCompile.Out.Kind.LOST, a.parseOut("com.x", "mem=3000\nfree=9000\nrc=20\nstop=\n==log\ncmd: Can't find service: package").kind);
  }
}
