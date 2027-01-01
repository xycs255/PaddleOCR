package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CtxReliefTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static String table(int want, int live, String procs) {
    return want + "save 1 live " + live + " peak 32 cap 32 guess 0 hits 3 saved 2 lost 1\nown shared 1 sync 4 readback 0 window 1 nowindow 0 video 0\n" + procs;
  }

  @Test public void tableIsReadAndSorted() {
    CtxRelief.Table t = CtxRelief.Table.of(table(2, 31, "p 7 1 562 surfaceflinger\np 9 2 7007 ndroid.systemui\np 12 1 0 -\n"));
    assertEquals(2, t.want);
    assertEquals(31, t.live);
    assertEquals(32, t.most());
    assertEquals(6, t.own());
    assertEquals("7007 562", CtxRelief.pids(t));
    assertEquals("渲染器自己 6 个（公用 1、等栅栏 4、读回 0、显示窗口 1、没有窗口时 0），虚拟机 4 个：ndroid.systemui(7007) 2、surfaceflinger(562) 1、第 12 个进程 1", t.who());
    assertNull(CtxRelief.Table.of(""));
    assertNull(CtxRelief.Table.of("0live x"));
  }

  // ---- 脚本：真的跑，/proc 换成假的，cmd、getprop、kill 换成记账的 ----

  private File proc;

  private void app(int pid, String adj, String name, boolean pipe) throws IOException {
    File d = new File(proc, "" + pid);
    assertTrue(new File(d, "fd").mkdirs());
    if (adj != null) write(new File(d, "oom_score_adj"), adj + "\n");
    write(new File(d, "cmdline"), name + "\0\0\0");
    Files.createSymbolicLink(new File(d, "fd/5").toPath(), java.nio.file.Paths.get(pipe ? "/dev/goldfish_pipe" : "/dev/null"));
  }

  private static void write(File f, String s) throws IOException {
    Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
  }

  private String sh(String script, int sdk) throws Exception {
    // 虚拟机里是 mksh；没装的机器上用 bash，也认 read -d
    String sh = new File("/usr/bin/mksh").canExecute() ? "/usr/bin/mksh" : "/bin/bash";
    Assume.assumeTrue(new File(sh).canExecute());
    String pre = "getprop() { echo " + sdk + "; }\ncmd() { [ \"$2 $3\" = 'unfreeze 106' ] && echo 'frozen 0' > " + tmp.getRoot() + "/cg/apps/pid_106/cgroup.events; [ \"$3\" != 104 ] && echo \"$*\" >> " + tmp.getRoot() + "/calls; }\nkill() { echo \"kill $*\" >> " + tmp.getRoot() + "/calls; }\n"
        + "dumpsys() { cat " + tmp.getRoot() + "/audio; }\n";
    Process p = new ProcessBuilder(sh, "-c", pre + script.replace("/proc", proc.getPath()).replace("/sys/fs/cgroup", tmp.getRoot() + "/cg")).redirectErrorStream(true).start();
    p.getOutputStream().close();
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    try (InputStream in = p.getInputStream()) {
      for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
    }
    assertTrue(p.waitFor(20, TimeUnit.SECONDS));
    assertEquals(0, p.exitValue());
    return b.toString("UTF-8");
  }

  private String calls() throws IOException {
    File f = new File(tmp.getRoot(), "calls");
    String s = f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
    f.delete();
    return s;
  }

  private void phone() throws IOException {
    proc = tmp.newFolder("proc");
    write(new File(tmp.getRoot(), "audio"), "");
    app(100, "-900", "system_server", true);
    app(101, "-800", "com.android.systemui", true);
    app(102, "600", "com.android.launcher", true);
    app(103, "0", "com.front", true);
    app(104, "950", "com.gone", true);  // 系统说没有这个进程
    app(105, "700", "com.prev", true);
    app(106, "905", "com.a:web", true);
    app(107, "999", "bad $(reboot) 'x", true);
    app(108, "990", "com.nogfx", false);
    app(109, null, "dead", true);
    app(110, "500", "com.svc", true);
  }

  @Test public void onlyBackgroundAppsAreAsked() throws Exception {
    phone();
    // 急的：几个一起请，谁先答不一定
    assertEquals("trim com.prev(105)\ntrim com.a:web(106)\ntrim ?(107)\n", sorted(sh(CtxRelief.trim("", 3, true), 36)));
    assertEquals("activity send-trim-memory 107 43\nactivity send-trim-memory 106 43\nactivity send-trim-memory 105 43\n", sorted(calls()));
    // 只是快到了：上一个应用（105）多半马上切回来，不收它。内核说了是谁：只看这几个，没开着的（108）也不用再去找
    assertEquals("trim ?(107)\ntrim com.a:web(106)\n", sh(CtxRelief.trim("", 3, false), 36));
    calls();
    assertEquals("trim com.a:web(106)\n", sh(CtxRelief.trim("100 102 106 105 110", 1, false), 34));
    assertEquals("activity send-trim-memory 106 40\n", calls());
    sh(CtxRelief.trim("106", 2, true), 33);
    assertEquals("activity send-trim-memory 106 82\n", calls());
  }

  private void frozen(int pid) throws IOException {
    write(new File(proc, pid + "/cgroup"), "3:cpuset:/background\n0::/apps/pid_" + pid + "\n");
    File d = new File(tmp.getRoot(), "cg/apps/pid_" + pid);
    assertTrue(d.isDirectory() || d.mkdirs());
    write(new File(d, "cgroup.events"), "populated 1\nfrozen 1\n");
  }

  @Test public void frozenAppsAreThawedFirstOrLeftOut() throws Exception {
    phone();
    frozen(106);
    frozen(107);  // 这一个系统解不开（不是系统冻的）
    assertEquals("trim com.a:web(106)\n", sh(CtxRelief.trim("105 106 107", 1, false), 36));
    assertEquals("activity unfreeze 107\nactivity unfreeze 106\nactivity send-trim-memory 106 41\n", calls());
    frozen(106);
    assertEquals("trim com.prev(105)\ntrim com.a:web(106)\n", sorted(sh(CtxRelief.trim("105 106 107", 1, true), 36)));
  }

  @Test public void onlyCachedAreKilledAndFew() throws Exception {
    phone();
    assertEquals("kill ?(107)\nkill com.gone(104)\n", sh(CtxRelief.kill(""), 36));
    assertEquals("kill -9 107\nkill -9 104\n", calls());
    assertEquals("", sh(CtxRelief.kill("100 101 102 103 105 110"), 36));
    assertEquals("", calls());
    // 正在出声的跳过，换下一个；停着的、别的进程号里带着这几个数的不算
    write(new File(tmp.getRoot(), "audio"), "  AudioPlaybackConfiguration piid:23 deviceIds:[3] type:android.media.AudioTrack u/pid:10150/107 state:started attr:AudioAttributes: usage=USAGE_MEDIA\n"
        + "  AudioPlaybackConfiguration piid:24 deviceIds:[0] type:android.media.AudioTrack u/pid:10151/104 state:paused attr:x\n"
        + "  AudioPlaybackConfiguration piid:25 deviceIds:[3] type:android.media.AudioTrack u/pid:10152/1065 state:started attr:x\n");
    assertEquals("kill com.gone(104)\nkill com.a:web(106)\n", sh(CtxRelief.kill(""), 36));
    assertEquals("kill -9 104\nkill -9 106\n", calls());
  }

  private static String sorted(String s) {
    String[] l = s.split("\n");
    java.util.Arrays.sort(l, java.util.Collections.reverseOrder());
    return String.join("\n", l) + "\n";
  }

  @Test public void aWaitingAppIsNotKeptWaitingByASoftRound() throws Exception {
    // 正慢慢收着「快到了」的那一轮，来了一个建不出来的：它只等 4 秒，不能等这一轮的 3 秒过完
    Guest g = new Guest() {
      @Override public String wait(int ms) {
        return table(2, live, "");
      }
    };
    g.perTrim = 1;
    long t0 = System.nanoTime();
    new CtxRelief(g).step(0, CtxRelief.Table.of(table(1, 29, "")));
    assertTrue((System.nanoTime() - t0) / 1_000_000 < 1500);
    assertEquals("[trim]", g.ran.toString());  // 结束谁是下一轮急的的事
  }

  // ---- 收一轮 ----

  private static class Guest implements CtxRelief.Io {
    int live = 31, perTrim, perKill;
    String busy;
    final List<String> log = new ArrayList<>(), ran = new ArrayList<>();

    @Override public String wait(int ms) {
      return table(0, live, "p 9 2 7007 ndroid.systemui\n");
    }

    @Override public String busy() {
      return busy;
    }

    @Override public GuestShell.Res run(String s) {
      boolean kill = s.contains("kill -9");
      ran.add(kill ? "kill" : "trim");
      live -= kill ? perKill : perTrim;
      String out = kill ? perKill > 0 ? "kill com.b(2)\n" : "" : perTrim > 0 ? "trim com.a(1)\n" : "";
      return new GuestShell.Res(0, out.getBytes(StandardCharsets.UTF_8), new byte[0]);
    }

    @Override public void log(String msg) {
      log.add(msg);
    }
  }

  @Test public void killsOnlyWhenSomebodyWaitsAndAskingWasNotEnough() throws Exception {
    Guest g = new Guest();
    CtxRelief r = new CtxRelief(g);
    g.perTrim = 6;
    r.step(0, CtxRelief.Table.of(table(2, 31, "")));
    assertEquals("[trim]", g.ran.toString());
    assertTrue(g.log.get(0), g.log.get(0).startsWith("图形上下文回收：有应用建不出来，在等（31 / 32）；请 1 个后台应用放掉：com.a(1)；现在 25 个，少了 6 个。渲染器自己 6 个"));
    g.live = 32;
    g.perTrim = 0;
    g.perKill = 2;
    g.ran.clear();
    r.step(0, CtxRelief.Table.of(table(1, 32, "")));  // 只是快到了：不结束谁
    assertEquals("[trim]", g.ran.toString());
    g.ran.clear();
    r.step(0, CtxRelief.Table.of(table(2, 32, "")));
    assertEquals("[trim, kill]", g.ran.toString());
    assertTrue(g.log.get(2), g.log.get(2).contains("没有后台应用可以请；还不够，结束了缓存着的 com.b(2)；现在 30 个，少了 2 个"));
    String s = r.summary();
    assertTrue(s, s.contains("手机的上限 32 个；应用要的时候已经满了 3 次：等到了 2，没等到 1"));
    assertTrue(s, s.contains("回收 3 轮：请后台应用放掉 1 个次，结束缓存着的 1 个，一共少了 8 个"));
  }

  @Test public void busyGuestIsLeftAloneUnlessAnAppIsWaiting() throws Exception {
    Guest g = new Guest();
    g.busy = "测试";
    CtxRelief r = new CtxRelief(g);
    r.step(0, CtxRelief.Table.of(table(1, 29, "")));
    assertTrue(g.ran.isEmpty());
    r.step(0, CtxRelief.Table.of(table(2, 32, "")));
    assertFalse(g.ran.isEmpty());
  }

  @Test public void oldLibraryOrSwitchedOffSaysNothing() {
    int[] waits = {0};
    Guest g = new Guest() {
      @Override public String wait(int ms) {
        waits[0]++;
        return "";
      }
    };
    CtxRelief r = new CtxRelief(g);
    assertEquals("", r.summary());
    r.booted();
    r.stopped();
    assertTrue(g.log.isEmpty() && g.ran.isEmpty());
  }
}
