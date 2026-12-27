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
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 补编译的步骤：脚本在本机 sh 里真跑，cmd、getprop、setprop、logcat 是假的（照安卓 14–16 的 ART 服务的输出写），时间是假的。
 * 每个包怎么编由 do.<包名> 文件定，编成什么样记在 st.<包名>。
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
    AppCompile.Phone phone = new AppCompile.Phone();
    final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    final List<Long> naps = new ArrayList<>();
    /** 每次要睡的时候叫，返回 false = 这次测试看够了 */
    Supplier<Boolean> onNap = () -> true;
    /** 编着的时候每问一次叫一次 */
    Runnable onTick = () -> {};

    Fake(GuestShell sh) {
      this.sh = sh;
    }

    @Override public GuestShell.Res run(String script, long ms, BooleanSupplier stop) throws IOException {
      if (lost && script.contains("package compile")) {
        sh.run(script, ms);
        clock += ms;
        throw new IOException("等了 " + ms / 1000 + " 秒还没做完，已停止");
      }
      try (GuestShell.Task t = sh.open()) {
        boolean[] told = {false};
        return t.exec(script, ms, () -> {
          onTick.run();
          if (told[0] || !stop.getAsBoolean()) return;
          told[0] = true;
          t.file("stop").createNewFile();
        });
      }
    }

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
    kit.fake("settings", "echo com.x.ime/.Ime");
    kit.fake("logcat", "cat " + b + "/starts 2>/dev/null");
    kit.fake("dumpsys", "exec cmd package art dump");
    kit.fake("stat", "cat " + b + "/statfs");
    kit.put("statfs", "5000000 4096\n");
    kit.fake("cmd", "B=" + b + "\n[ \"$2 $3\" = 'art dump' ] || echo \"cmd $*\" >>" + kit.calls + "\n"
        + "case \"$2\" in\n"
        + "list) case \"$*\" in *apex*) echo 'package:com.android.art versionCode:360000000';; *) cat $B/pkgs;; esac;;\n"
        + "query-activities) cat $B/icons;;\n"
        + "resolve-activity) echo 'priority=0 preferredOrder=0'; echo " + HOME + "/.Launcher;;\n"
        + "art) if [ $3 = cancel ]; then touch $B/cancelled; echo 'Job cancelled'; exit 0; fi\n"
        + "  sed -n 's/^package:\\(.*\\)=\\([a-z0-9.]*\\) .*/\\2 \\1/p' $B/pkgs | while read p f; do s=$(cat $B/st.$p 2>/dev/null); echo \"[$p]\"; [ \"$s\" = - ] && continue\n"
        + "  echo \"  path: $f\"; echo \"    arm64: [status=${s:-run-from-apk}] [reason=unknown] [primary-abi]\"; echo '      [location is unknown]'; echo \"    arm: [status=run-from-apk] [reason=unknown]\"\n"
        + "  echo '  known secondary dex files:'; echo '    /data/x.jar'; echo '      arm64: [status=run-from-apk] [reason=unknown] [primary-abi]'; done;;\n"
        + "compile) for p; do :; done; how=$(cat $B/do.$p 2>/dev/null); f=speed-profile\n"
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
        + "  liar) end PERFORMED;;\n  verify) f=verify; echo verify >$B/st.$p; end PERFORMED;;\n"
        + "  slow|eat) [ $how = eat ] && echo 'MemAvailable:  200000 kB' >$B/meminfo; rm -f $B/cancelled; i=0; while [ $i -lt 200 ] && [ ! -f $B/cancelled ]; do sleep 0.1; i=$((i + 1)); done; end CANCELLED;;\n"
        + "  *) echo speed-profile >$B/st.$p; end PERFORMED;;\n  esac;;\nesac");
    pkgs(BG, ZED, THEME, WEA, CAL, SET, HOME);
    kit.put("icons", CAL + "/.A\n" + WEA + "/.A\n" + SET + "/.A\n" + ZED + "/.A\n");
    kit.put("st." + THEME, "-");
    AppCompile.meminfo = kit.base + "/meminfo";
    AppCompile.parts = new String[] {kit.base + "/rom"};
    io = new Fake(kit.sh());
  }

  @After public void tearDown() {
    AppCompile.meminfo = "/proc/meminfo";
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
    a.stepMs = 50;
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
    assertTrue(c, c.contains("setprop dalvik.vm.background-dex2oat-threads 2"));
    assertEquals("线程数要改回空的", "", new String(Files.readAllBytes(new File(kit.base, "p.threads").toPath()), StandardCharsets.UTF_8));
    assertEquals("一开始等到桌面满三分钟", AppCompile.SETTLE, (long) io.naps.get(0));
  }

  @Test public void nextBootHasNothingToDo() throws Exception {
    untilDone(boot());
    clearCalls();
    newBoot();
    io.phone.plugged = false;
    AppCompile a = untilDone(boot());
    assertEquals("没有要编的就不说在等充电", "应用都编好了", a.view().line);
    assertEquals(AppCompile.State.DONE, a.view().state);
    assertEquals(Collections.emptyList(), compiled());
  }

  /** 编过的以系统说的为准：恢复出厂、恢复快照以后记录还在，应用却又没编过了 */
  @Test public void afterAResetItCompilesAgain() throws Exception {
    untilDone(boot());
    for (int i = 0; i < 3; i++) {
      for (String p : new String[] {CAL, WEA}) assertTrue(new File(kit.base, "st." + p).delete());
      clearCalls();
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
    clearCalls();  // 用户点了也再试
    newBoot();
    a = boot();
    a.start();
    untilDone(a);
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
    assertTrue(v.canStart);
  }

  /** 每个条件：不满足就不编，而且说得出原因；满足了就编 */
  @Test public void automaticWaitsForTheRightMoment() throws Exception {
    Object[][] when = {
        {"等手机充电", (Runnable) () -> io.phone.plugged = false},
        {"你在用虚拟机", (Runnable) () -> io.quiet = 60_000},
        {"省电", (Runnable) () -> io.phone.saver = true},
        {"有点热", (Runnable) () -> io.phone.hot = 2},
        {"手机内存紧张", (Runnable) () -> io.phone.tight = true},
        {"手机存储不到", (Runnable) () -> io.phone.freeMb = 900},
        {"虚拟机正忙", (Runnable) () -> io.cpu = 80},
        {"虚拟机在放声音", (Runnable) () -> io.playing = true},
    };
    for (Object[] w : when) {
      newBoot();
      ((Runnable) w[1]).run();
      io.budget = 4;
      AppCompile a = go(boot());
      assertEquals((String) w[0], Collections.emptyList(), compiled());
      assertEquals(AppCompile.State.WAIT, a.view().state);
      assertTrue(a.view().line, a.view().line.contains((String) w[0]) && a.view().line.contains("还剩 6 个"));
    }
    newBoot();
    io.busy = "正在测试";
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals("测试的时候连看都不看", "", kit.calls().replaceAll("(?m)^cmd package (list|query|resolve).*\n", "").trim());
    assertFalse(a.view().line, a.view().line.contains("还剩"));
    newBoot();
    io.phone.plugged = false;
    AppCompile b = boot();
    io.onNap = () -> {
      if (io.naps.size() == 3) io.phone.plugged = true;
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
    assertTrue(a.view().canStart);
  }

  /** 一碰屏幕就取消正在编的；不算失败，停手够久再从它开始 */
  @Test public void aTouchCancelsAndItComesBackLater() throws Exception {
    kit.put("do." + SET, "slow");
    AppCompile a = boot();
    File begun = new File(kit.base, "begun");
    boolean[] once = {false};
    io.onTick = () -> {
      if (!once[0] && begun.exists() && SET.equals(a.view().now)) {
        once[0] = true;
        io.quiet = 0;
      }
    };
    List<String> seen = new ArrayList<>();
    io.onNap = () -> {
      if (once[0] && io.quiet == 0) {
        seen.add(a.view().line);
        assertTrue(a.view().failed.isEmpty());
        try {
          kit.put("do." + SET, "");
        } catch (IOException e) {
          throw new AssertionError(e);
        }
        io.quiet = 3_600_000;
      }
      return a.view().state != AppCompile.State.DONE;
    };
    go(a);
    assertTrue(kit.calls(), kit.calls().contains("cmd package art cancel 0a1b2c3d-0000-4000-8000-00000000000a"));
    assertEquals(Arrays.asList(HOME, SET, SET, CAL, WEA, ZED, BG), compiled());
    assertEquals(1, seen.size());
    assertTrue(seen.get(0), seen.get(0).contains("你在用虚拟机") && seen.get(0).contains("还剩 5 个"));
    assertTrue(io.notes.toString(), io.notes.toString().contains("先停下，你在用虚拟机"));
  }

  /** 用户点的：不等充电、不等闲着、不等三分钟，线多一些；能暂停、继续、取消 */
  @Test public void byHand() throws Exception {
    io.auto = false;
    io.phone.plugged = false;
    io.phone.level = 50;
    io.cpu = 90;
    io.quiet = 6_000;
    AppCompile a = boot();
    a.start();
    assertTrue(a.view().canPause && a.view().canCancel && !a.view().canStart);
    String[] at = {""};
    io.desk = AppCompile.SETTLE;
    io.onTick = () -> {
      AppCompile.View v = a.view();
      if (CAL.equals(v.now) && at[0].isEmpty()) {
        at[0] = v.done + "/" + v.total + " " + v.line;
        a.pause();
      }
    };
    kit.put("do." + CAL, "slow");
    AppCompile.View[] p = {null};
    io.onNap = () -> {
      AppCompile.View v = a.view();
      if (v.state == AppCompile.State.PAUSED) {
        p[0] = v;
        try {
          kit.put("do." + CAL, "");
        } catch (IOException e) {
          throw new AssertionError(e);
        }
        a.resume();
      }
      return v.state != AppCompile.State.DONE && v.state != AppCompile.State.OFF;
    };
    go(a);
    assertEquals("2/6 正在编译 " + CAL + "（3/6）", at[0]);
    assertNotNull(p[0]);
    assertTrue(p[0].canResume && p[0].canCancel && !p[0].canPause);
    assertEquals("已暂停，还剩 4 个", p[0].line);
    assertEquals(Arrays.asList(HOME, SET, CAL, CAL, WEA, ZED, BG), compiled());
    assertTrue(kit.calls(), kit.calls().contains("background-dex2oat-threads 4"));
    assertFalse("编完了，不再算用户点的那一轮", a.view().manual);
  }

  @Test public void byHandStillMindsBatteryAndHeat() throws Exception {
    for (int i = 0; i < 3; i++) {
      newBoot();
      if (i == 0) io.phone.plugged = false;
      if (i == 0) io.phone.level = 10;
      if (i == 1) io.phone.hot = 3;
      if (i == 2) io.phone.tight = true;
      io.budget = 3;
      AppCompile a = boot();
      a.start();
      go(a);
      assertEquals(Collections.emptyList(), compiled());
      assertEquals(AppCompile.State.WAIT, a.view().state);
      assertTrue(a.view().line, a.view().line.contains(new String[] {"电量低于", "热", "手机内存紧张"}[i]));
    }
  }

  @Test public void cancelledMeansNoMoreThisBoot() throws Exception {
    kit.put("do." + SET, "slow");
    AppCompile a = boot();
    io.onTick = () -> {
      if (SET.equals(a.view().now)) a.cancel();
    };
    io.budget = 6;
    go(a);
    assertEquals(Arrays.asList(HOME, SET), compiled());
    assertEquals(AppCompile.State.STOPPED, a.view().state);
    assertTrue(a.view().failed.isEmpty());
  }

  /** 正在看哪些没编过的时候点暂停、取消：看完不再动手编 */
  @Test public void stoppedWhileLooking() throws Exception {
    for (boolean cancel : new boolean[] {false, true}) {
      newBoot();
      clearCalls();
      AppCompile a = boot();
      a.start();
      assertEquals("正在看哪些应用没编过", a.view().line);
      boolean[] did = {false};
      io.onTick = () -> {
        if (did[0] || a.view().state != AppCompile.State.LOOK) return;
        did[0] = true;
        if (cancel) a.cancel();
        else a.pause();
      };
      io.budget = 3;
      go(a);
      assertTrue(did[0]);
      assertEquals(Collections.emptyList(), compiled());
      assertEquals(cancel ? AppCompile.State.STOPPED : AppCompile.State.PAUSED, a.view().state);
      assertEquals(cancel ? "你取消了，这次开机不再编" : "已暂停，还剩 6 个", a.view().line);
    }
  }

  /** 安卓 13：点了暂停也要等正在编的那个编完，这段时间说清楚，编完就只说暂停了 */
  @Test public void pausingAnOldAndroidSaysItIsStillGoing() throws Exception {
    kit.put("p.sdk", "33");
    kit.put("do." + SET, "slow");
    AppCompile a = boot();
    a.start();
    String[] said = {null};
    io.onTick = () -> {
      if (said[0] != null || !SET.equals(a.view().now)) return;
      a.pause();
      said[0] = a.view().line;
    };
    io.budget = 3;
    go(a);
    assertEquals("已暂停；正在编的 " + SET + " 停不下来，要等它编完", said[0]);
    assertEquals(Arrays.asList(HOME, SET), compiled());
    assertEquals(AppCompile.State.PAUSED, a.view().state);
    assertEquals("已暂停，还剩 4 个", a.view().line);
  }

  /** 虚拟机内存不够：开始前就不动；编到一半低过线就取消，两次都这样就跳过它 */
  @Test public void lowGuestMemoryStopsIt() throws Exception {
    kit.put("meminfo", "MemAvailable:  600000 kB\n");
    io.budget = 4;
    AppCompile a = go(boot());
    assertEquals(Collections.emptyList(), compiled());
    assertTrue(a.view().line, a.view().line.contains("虚拟机内存不够（可用 585 MB）"));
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

  /** 还没有使用记录的只校验：过一天再试；没图标的不再管 */
  @Test public void verifiedOnesAreTriedAgainADayLater() throws Exception {
    kit.put("do." + CAL, "verify");
    kit.put("do." + BG, "verify");
    untilDone(boot());
    clearCalls();
    newBoot();
    untilDone(boot());
    assertEquals(Collections.emptyList(), compiled());
    newBoot();
    io.wall += AppCompile.VERIFY_AGAIN + 1;
    untilDone(boot());
    assertEquals(Arrays.asList(CAL), compiled());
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
    assertEquals(6, compiled().size());
  }

  /** 安卓 13 及以前：没有 -v、-p，也不能取消。自动的不编；用户点的碰了屏幕就等这个编完再停 */
  @Test public void olderAndroid() throws Exception {
    kit.put("p.sdk", "33");
    kit.put("do." + HOME, "slow");
    io.budget = 5;
    AppCompile no = go(boot());
    assertEquals("停不下来的不自动编", Collections.emptyList(), compiled());
    assertTrue(no.view().line, no.view().line.contains("停不下来") && no.view().canStart);
    newBoot();
    AppCompile a = boot();
    a.start();
    io.onTick = () -> {
      if (HOME.equals(a.view().now)) io.quiet = 0;
    };
    io.budget = 5;
    go(a);
    assertEquals(Arrays.asList(HOME), compiled());
    assertTrue(kit.calls(), kit.calls().contains("cmd package compile -m speed-profile " + HOME) && !kit.calls().contains("art cancel"));
    assertTrue(a.view().failed.isEmpty());
    assertTrue(a.view().line, a.view().line.contains("还剩 5 个"));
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

  /** 自动的编一阵歇一下，歇的时候看虚拟机自己忙不忙；用户点的不歇 */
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
    assertFalse(a.view().canStart || a.view().canPause);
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
    String s = AppCompile.section(b, "自动开着；" + a.view().line, 0, Collections.singleton(String.format(S, 1, "io-error-no-oat", "run-from-apk", "/data/app/x/Clock.apk").trim()));
    assertTrue(s, s.startsWith("==应用编译==\n自动开着；应用都编好了\n这个系统上我们编了 6 个（常用部分 6，只校验 0），共 "));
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
    String head = "mem=3000\nfree=9000\nrc=0\nstop=%s\n==log\n[com.lib]\nDexContainerFileDexoptResult{actualCompilerFilter=speed, status=SKIPPED, dex2oatWallTimeMillis=0, sizeBytes=5, sizeBeforeBytes=0}\n[com.x]\n";
    String ok = "DexContainerFileDexoptResult{dexContainerFile=/x, primaryAbi=true, abi=arm64-v8a, actualCompilerFilter=verify, status=PERFORMED, dex2oatWallTimeMillis=1, dex2oatCpuTimeMillis=2, sizeBytes=77, sizeBeforeBytes=0}\nFinal Status: PERFORMED\n";
    AppCompile.Out o = a.parseOut("com.x", String.format(head, "") + ok);
    assertEquals(AppCompile.Out.Kind.OK, o.kind);
    assertEquals("verify", o.filter);
    assertEquals(77, o.bytes);
    assertEquals("说停的时候刚好编完", AppCompile.Out.Kind.OK, a.parseOut("com.x", String.format(head, "stop") + ok).kind);
    assertEquals(AppCompile.Out.Kind.STOPPED, a.parseOut("com.x", String.format(head, "stop") + "Final Status: CANCELLED\n").kind);
    o = a.parseOut("com.x", String.format(head, "") + "Final Status: CANCELLED\n");
    assertEquals("不是我们取消的", AppCompile.Out.Kind.CANCELLED, o.kind);
    assertEquals(AppCompile.Out.Kind.LOST, a.parseOut("com.x", "").kind);
    assertEquals(AppCompile.Out.Kind.LOST, a.parseOut("com.x", "mem=3000\nfree=9000\nrc=20\nstop=\n==log\ncmd: Can't find service: package").kind);
  }
}
