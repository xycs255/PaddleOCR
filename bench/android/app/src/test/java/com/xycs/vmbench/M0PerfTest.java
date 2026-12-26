package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/** 「M0 基准」点一次：手机上跑一遍，把程序和脚本放进共享目录，叫虚拟机跑，最后出一份能复制的文字。内核和测速程序都换成 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class M0PerfTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "lib");
    lib.mkdirs();
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    c = store.create("主力机");
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = e.store.find(c.id);
  }

  private void script(String name, String body) throws Exception {
    File f = new File(lib, name);
    Files.write(f.toPath(), ("#!/bin/sh\n" + body).getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private interface Cond {
    boolean met();
  }

  private void until(Cond w) throws Exception {
    for (int i = 0; i < 2000 && !w.met(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(w.met());
  }

  @Test public void oneTapGivesOneText() throws Exception {
    script("libvmperf.so", "echo 'PERF fork_exit_wait 300000.0 ns'; echo 'PERF thread_create_join 30000.0 ns'; echo 'PERF pipe_pingpong 60000.0 ns'; echo PERF-DONE\n");
    script("libumlandroid.so", "echo 'sys.boot_completed=1'\nwhile read -r l; do case \"$l\" in *m0perf.sh*)\n"
        + "echo 'PERF-QUIET begin'; sleep 0.3; echo 'PERF-QUIET end'; echo 'PERF-IDLE ms 10000 guest_ms 100 timer 100 kept 200 ipi 30 io 4 none 5'\n"
        + "echo 'PERF fork_exit_wait 3000000.0 ns'; echo 'PERF thread_create_join 600000.0 ns'; echo 'PERF pipe_pingpong 240000.0 ns'; echo PERF-DONE\n"
        + "echo 'PERF-AB um_soft_ipi fork_exit_wait 3000000.0 2700000.0'; echo 'PERF-CNT tmpl on 1 clones 5'\n"
        + "echo 'PERF-APP LaunchState: COLD TotalTime: 812'; echo '==测速结束==';; esac; done\n");
    e.start(c);
    until(() -> e.booted());
    ShadowSystemClock.advanceBy(Duration.ofSeconds(70));
    assertTrue(e.perfRun());
    until(() -> !e.perfBusy && e.perfTable != null);
    String t = e.perfTable;
    for (String s : new String[] {"创建进程", "慢 10.0 倍", "创建线程", "慢 20.0 倍", "空着的时候（量了 10 秒，折成每分钟）：虚拟机用掉手机 CPU ", "，另外 App 自己（画面也在里面）", "空闲核每分钟醒 2004 次", "应用冷启动（系统设置，am start -W）：812 ms",
        "um_soft_ipi 创建进程", "×0.90", "加速计数 tmpl on 1 clones 5"}) assertTrue(s + "\n" + t, t.contains(s));
    PerfCompare.Rec r = e.perfRec("seccomp");
    assertNotNull(r);
    assertEquals(Double.valueOf(200), r.quiet.get("kept"));
    // 虚拟机里跑的和仓库里的是同一份脚本
    File sh = new File(e.shareDir(), "m0perf.sh");
    assertTrue(new String(Files.readAllBytes(sh.toPath()), StandardCharsets.UTF_8).contains("$V --quiet 10 $K/um_idle_poll_us"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==M0 对比==") && d.contains("空闲核每分钟醒 2004 次"));
    e.forceStop();
    until(() -> !e.running());
  }

  /** 跑一次测速，虚拟机那边只有 vm 里的几行；返回给用户看的那一份 */
  private String quietRun(String before, String vm) throws Exception {
    script("libvmperf.so", "echo PERF-DONE\n");
    script("libumlandroid.so", before + "\necho 'sys.boot_completed=1'\nwhile read -r l; do case \"$l\" in *m0perf.sh*)\n" + vm
        + "\necho 'PERF-IDLE ms 10000 guest_ms 100'\nfor k in syscall fork_exit_wait pipe_pingpong; do echo \"PERF $k 3000.0 ns\"; done; echo PERF-DONE\n"
        + "echo '==测速结束==';; esac; done\n");
    e.start(c);
    until(() -> e.booted());
    ShadowSystemClock.advanceBy(Duration.ofSeconds(70));
    assertTrue(e.perfRun());
    until(() -> !e.perfBusy && e.perfTable != null);
    String t = e.perfTable;
    e.forceStop();
    until(() -> !e.running());
    return t;
  }

  private static double number(String t, String re) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile(re).matcher(t);
    assertTrue(re + "\n" + t, m.find());
    return Double.parseDouble(m.group(1));
  }

  /** 真的进程：一个以前就用了 0.8 秒 CPU 的，在空着的那一段里再用 0.4 秒，然后退出。只该算 0.4 秒；活着的加起来相减会是负的 */
  @Test public void aProcessThatExitsWhileQuietIsCounted() throws Exception {
    File d = RuntimeEnvironment.getApplication().getCacheDir(), end = new File(d, "end");
    String before = "cd " + d.getPath() + " && rm -f go end; mkfifo go\n"
        // 自己用掉的滴答数到 $1 为止；全是 sh 自带的命令，不另起进程
        + "now() { read -r a b c d e f g h i j k l m u s r < /proc/self/stat; T=$((u+s)); }\n"
        + "burn() { while :; do n=0; while [ $n -lt 5000 ]; do n=$((n+1)); done; now; [ $T -ge $1 ] && break; done; }\n"
        + "( burn 80; read -r x < go; now; A=$T; burn $((A+40)); now; echo $((T-A)) > end ) &\nchild=$!";
    String t = quietRun(before, "sleep 2; echo 'PERF-QUIET begin'; sleep 1; echo > go; wait $child; sleep 0.2; echo 'PERF-QUIET end'; sleep 0.5");
    double used = Integer.parseInt(new String(Files.readAllBytes(end.toPath()), StandardCharsets.UTF_8).trim()) * 10;
    PerfCompare.Rec r = e.perfRec("seccomp");
    double got = r.quiet.get("host_ms"), span = r.quiet.get("host_span");
    assertTrue(got + " ms，应当是 " + used, used >= 400 && Math.abs(got - used) <= 60);
    assertTrue("" + span, span > 1500 && span < 60000);
    // 界面上写的就是它，折成每分钟
    assertEquals(got / span * 60, number(t, "虚拟机用掉手机 CPU ([0-9.]+) 秒"), 0.051);
    assertTrue(t, !t.contains("um_idle_poll_us"));
  }

  /** 「少睡多等」开着时：关、开、开、关四段，关着的两段另外算，两个数写在一行 */
  @Test public void theIdlePollIsComparedWithItsPrice() throws Exception {
    String burn = "n=0; while [ $n -lt 400000 ]; do n=$((n+1)); done";
    String t = quietRun("", "sleep 0.5\nfor w in off on on off; do echo \"PERF-QUIET begin $w\"; sleep 0.3; [ $w = off ] || { " + burn + "; }; echo \"PERF-QUIET end $w\"; sleep 0.3; done\n"
        + "echo 'PERF-AB um_idle_poll_us pipe_pingpong 240000.0 168000.0'");
    PerfCompare.Rec r = e.perfRec("seccomp");
    double off = r.quiet.get("off_host_ms") / r.quiet.get("off_host_span"), on = r.quiet.get("host_ms") / r.quiet.get("host_span");
    assertTrue(off + " " + on, on > off + 0.1);
    assertEquals(off * 60, number(t, "手机 CPU：关着 ([0-9.]+) 秒"), 0.051);
    assertEquals(on * 60, number(t, "手机 CPU：关着 [0-9.]+ 秒，开着 ([0-9.]+) 秒"), 0.051);
    assertTrue(t, t.contains("um_idle_poll_us 进程往返") && t.contains("×0.70"));
  }
}
