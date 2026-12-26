package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.os.PowerManager;
import android.os.ResultReceiver;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * 「和真机对比」从头到尾：内核是 sh 脚本，测量程序是 sh 脚本，gap.sh 是真的，在假的虚拟机里真跑。手机上开的测试界面由这里替它答话。
 * 手机的数固定是 100（帧率之类的见 DATA），虚拟机里的慢一半，看判得对不对、存没存下来、随时能不能停
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GapEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmConfig c;
  private File lib, bin, calls, guest, logs;
  /** 手机上开过的测试界面，和它怎么答 */
  private final List<String> opened = new ArrayList<>();
  private String answer = "GAP-DONE";

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14"), cache = RuntimeEnvironment.getApplication().getCacheDir();
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(cache, "lib");
    bin = new File(cache, "bin");
    guest = new File(cache, "guestgap");
    for (File f : new File[] {lib, bin, guest}) VmStore.deleteTree(f);
    assertTrue(lib.mkdirs() && bin.mkdirs());
    calls = new File(cache, "calls");
    calls.delete();
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    String id = store.create("主力机").id;
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.guest.pollMs = 10;
    c = e.store.find(id);
    logs = new File(StoreFixture.files(), "logs");
    GapBench.guestDir = guest.getPath();
    e.gap.testScreen = true;
    e.gap.taps = 6;
    e.gap.tapGapMs = 5;
    VmGfx.testProbe = (ev, n) -> 40_000_000;
    VmService.visible = true;
    HostFacts.setReaderForTest(k -> "false");
    script(new File(lib, "libumlandroid.so"), "cat <<'E'\ninit: starting service 'bootanim'...\nsys.boot_completed=1\nE\nwhile :; do\nIFS= read -r -t 0.05 l || { [ $? -gt 128 ] && continue; exit 1; }\nprintf '%s\\n' \"$l\"\n"
        + "case \"$l\" in *'/.run/'*'/go.sh'*) i=${l#*/.run/}; setsid env IN_VM=1 PATH=" + bin + ":$PATH sh " + e.shareDir() + "/.run/${i%%/*}/go.sh >/dev/null 2>&1 </dev/null & ;;\n"
        + "*'reboot -p'*) sleep 0.2; echo 'reboot: Power down'; exit 0;; esac\ndone");
    // 手机上跑和虚拟机里跑是同一个文件：靠环境变量分
    script(new File(lib, Gap.LIB), "echo \"vmgap$IN_VM $*\" >> " + calls + "\n[ -f " + lib + "/hang ] && { echo 'GAP cpu_one 5 Mops'; sleep 60; }\n[ -n \"$IN_VM\" ] && x=150 r=50 || x=100 r=100\ncase \"$*\" in\n"
        + "--serve) echo 'GAP-PORT 4321'; read a;;\n*--ledger*) cat " + lib + "/ledger;;\n"
        + "*cpu,mem*) echo \"GAP cpu_one $r Mops\"; echo \"GAP mem_page_one $x ns\"; echo GAP-DONE;;\n*frame_idle*) echo \"GAP frame_idle_p50 $x us\"; echo GAP-DONE;;\n"
        + "*launch*) echo \"GAP launch_p50 $x ms\"; echo GAP-DONE;;\n*--net*) echo \"GAP net_down $x MB/s\"; echo GAP-DONE;;\nesac");
    script(new File(bin, "pm"), "echo \"pm $*\" >> " + calls + "\ncase $1 in path) [ -f " + bin + "/has ];; install) : > " + bin + "/has;; uninstall) rm -f " + bin + "/has;; esac");
    script(new File(bin, "am"), "echo \"am $*\" >> " + calls + "\ncase \"$*\" in *'--es run '*) w=\"$*\"; w=${w#*--es run }; w=${w%% *}; echo \"GAP ${w}_p50 150 ms\" > " + bin + "/log; echo GAP-DONE >> " + bin + "/log;; esac");
    script(new File(bin, "pidof"), "echo $PPID");
    script(new File(bin, "logcat"), "cat " + bin + "/log");
    for (String s : new String[] {"input", "wm", "cmd"}) script(new File(bin, s), "exit 0");
    // 假的 sleep：gap.sh 每看一眼睡一秒，这里不用
    script(new File(bin, "sleep"), "exec /bin/sleep 0.05");
  }

  @After public void tearDown() throws Exception {
    VmGfx.testProbe = null;
    VmService.visible = false;
    HostFacts.setReaderForTest(null);
    GapBench.guestDir = "/data/local/tmp/gap";
    e.gap.stop();
    until("测完", () -> !e.gap.busy);
    if (e.running()) e.forceStop();
    until("停下", () -> !e.running() && !e.busy);
    Thread.sleep(200);
    shadowOf(Looper.getMainLooper()).idle();
    VmStore.deleteTree(logs);
  }

  private static void script(File f, String body) throws Exception {
    Files.write(f.toPath(), ("#!/bin/bash\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private interface Cond {
    boolean met() throws Exception;
  }

  /** 等的时候让假时钟快进，顺便替手机上开的测试界面答话 */
  private void until(String what, Cond x) throws Exception {
    for (int i = 0; i < 6000; i++) {
      if (x.met()) return;
      Thread.sleep(10);
      ShadowSystemClock.advanceBy(Duration.ofMillis(e.gap.now.startsWith("等虚拟机") ? 200 : 10));
      shadowOf(Looper.getMainLooper()).idle();
      for (Intent in; (in = shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity()) != null; ) reply(in);
    }
    List<String> l = new ArrayList<>(e.lines());
    for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("gap")) l.add(java.util.Arrays.toString(t.getStackTrace()));
    throw new AssertionError(what + "；停在：" + e.gap.now + "；虚拟机：" + e.status + e.stage + l.subList(Math.max(0, l.size() - 30), l.size()));
  }

  @SuppressWarnings("deprecation")
  private void reply(Intent in) {
    ResultReceiver to = in.getParcelableExtra(NearBenchActivity.TO);
    if (to == null) return;
    String run = in.getStringExtra(NearBenchActivity.RUN);
    opened.add(run + " " + in.getComponent().getShortClassName());
    for (String l : new String[] {"GAP " + run + "_p50 100 ms", answer}) {
      Bundle b = new Bundle();
      b.putString(NearBenchActivity.LINE, l);
      to.send(0, b);
    }
  }

  private String calls() throws Exception {
    return calls.exists() ? new String(Files.readAllBytes(calls.toPath()), StandardCharsets.UTF_8) : "";
  }

  private void boot() throws Exception {
    e.start(c);
    until("开机", () -> e.booted());
  }

  @Test public void quickFromOffToTable() throws Exception {
    assertNull(e.gap.cannot(false));
    assertNull(e.gap.last());
    assertEquals("", e.gap.section(2500));
    assertTrue(e.gap.start(false));
    assertEquals("正在测", e.gap.cannot(false));
    assertFalse(e.gap.start(false));
    assertTrue(e.measuring() && e.working());
    assertTrue(e.cannotStart(c), e.cannotStart(c).contains("先量手机自己"));
    assertFalse("不能同时做快照这类活", e.runJob("拍快照", () -> {}, null));
    until("测完", () -> !e.gap.busy);
    Gap.Report r = e.gap.last();
    assertTrue(r.full(), r.whole() && r.based && !r.all && !r.old);
    assertNull("最近的就是做完的那次，不列两遍", e.gap.whole());
    GapScore.Res x = r.score.result(GapScore.find("launch_p50"));
    assertEquals(1.5, x.ratio, 1e-9);
    assertEquals(GapScore.FAIL, x.mark);
    assertEquals("2 3", x.idle + " " + x.rounds);
    assertEquals("越大越好的", 2.0, r.score.result(GapScore.find("cpu_one")).ratio, 1e-9);
    String k = calls();
    assertTrue("先在手机上量，再到虚拟机里", k.indexOf("vmgap1 ") > k.indexOf("--net 127.0.0.1 4321"));
    assertTrue(k, k.contains("vmgap1 --quick --net 192.168.127.254 4321") && k.contains("vmgap1 --dir " + guest + " --only cpu,mem --quick"));
    assertFalse("快速不往虚拟机里装东西", k.contains("pm install"));
    assertTrue(opened.isEmpty());
    until("虚拟机里的文件删了", () -> !guest.exists());
    assertTrue("虚拟机还开着，不替用户关", e.booted());
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==和真机对比==") && d.contains("没过 起新进程：真机 100ms，虚拟机 150ms，1.50 倍"));
    String t = e.gap.copyText();
    assertTrue(t, t.contains("I 0 GAP launch_p50 100 ms") && t.contains("V 2 GAP launch_p50 150 ms") && t.trim().endsWith(e.deviceLine()));
    assertFalse(new File(logs, "gap.tmp").exists());
    // 虚拟机开着：接着用刚量的手机
    assertNull(e.gap.cannot(false));
    assertTrue("全套没量过", e.gap.cannot(true).contains("关掉"));
    calls.delete();
    assertTrue(e.gap.start(false));
    until("量到虚拟机第二轮", () -> e.gap.done >= 9);
    e.gap.stop();
    until("停", () -> !e.gap.busy);
    r = e.gap.last();
    assertEquals("cancel", r.end);
    assertEquals("用的是上次的手机", 2, r.score.result(GapScore.find("launch_p50")).idle);
    assertNotNull("上次做完的还在", e.gap.whole());
    assertTrue("摘要放做完的那次", e.gap.section(2500).contains("1.50 倍"));
  }

  @Test public void fullOpensTheTestScreens() throws Exception {
    e.gap.taps = 3;
    assertTrue(e.gap.start(true));
    until("测完", () -> !e.gap.busy);
    Gap.Report r = e.gap.last();
    assertTrue(r.full(), r.whole() && r.all);
    assertEquals("[cold .NearBenchActivity, heavy .NearBenchActivity, hot .NearBenchActivity, scroll .NearBenchActivity, gl .NearBenchActivity, touch .NearBenchActivity$Tap]", opened.subList(0, 6).toString());
    assertEquals(6 * 6, opened.size());
    boolean apk = java.util.Arrays.asList(e.store.ctx.getAssets().list("")).contains(Gap.APK);
    if (!apk) {  // 没有它时零件部分照样有，冷启动那几项写明原因
      assertTrue(r.score.errors().toString(), r.score.errors().toString().contains("这个 APK 里没有测试 App"));
      assertEquals(3, r.score.result(GapScore.find("launch_p50")).rounds);
      return;
    }
    assertEquals(1.5, r.score.result(GapScore.find("cold_p50")).ratio, 1e-9);
    assertEquals("App 从外面点的", 40, r.score.result(GapScore.find("touch_p50")).vm, 1e-9);
    assertTrue(calls(), calls().contains("pm install") && calls().trim().endsWith("pm uninstall com.xycs.vmbench.near"));
  }

  @Test public void stoppingInTheMiddleOfAStep() throws Exception {
    assertTrue(new File(lib, "hang").createNewFile());
    assertTrue(e.gap.start(false));
    until("在跑", () -> calls().contains("vmgap"));
    Thread.sleep(400);
    e.gap.stop();
    until("停", () -> !e.gap.busy);
    Gap.Report r = e.gap.last();
    assertEquals("cancel", r.end);
    assertTrue("停的那一刻已经有的一项留下", r.full().contains("I 0 GAP cpu_one 5 Mops"));
    assertNull(e.gap.base(false));
    assertFalse("没量完不会去开机", e.running() || e.busy);
    assertNull(e.cannotStart(c));
  }

  /** 正在往虚拟机里拷、装的时候点取消：说好做完就删，已经进去的也要删 */
  @Test public void stoppingWhilePreparingCleansUp() throws Exception {
    script(new File(bin, "chmod"), "[ -f " + bin + "/slow ] && { : > " + bin + "/waiting; for i in 1 2 3 4 5 6 7 8 9 10; do /bin/sleep 0.3; done; }\nexec /bin/chmod \"$@\"");
    assertTrue(new File(bin, "slow").createNewFile());
    assertTrue(e.gap.start(false));
    until("正在拷", () -> new File(bin, "waiting").exists());
    assertTrue(new File(guest, "vmgap").isFile());
    e.gap.stop();
    until("停", () -> !e.gap.busy);
    assertEquals("cancel", e.gap.last().end);
    until("收拾了", () -> !guest.exists());
    assertTrue(calls(), calls().contains("pm uninstall com.xycs.vmbench.near"));
  }

  @Test public void backKeyStopsAndLeavingWaits() throws Exception {
    answer = "GAP-AWAY";
    assertTrue(e.gap.start(true));
    until("开过界面", () -> opened.size() >= 1);
    VmService.visible = false;  // 人在别的应用里
    until("等人回来", () -> e.gap.paused);
    assertEquals("回到这个 App 接着量", e.gap.now);
    answer = "GAP-STOP";
    VmService.visible = true;
    until("停", () -> !e.gap.busy);
    assertEquals("[cold .NearBenchActivity, cold .NearBenchActivity]", opened.toString());
    Gap.Report r = e.gap.last();
    assertEquals("cancel", r.end);
    assertFalse("作废的那次没留", r.full().contains("GAP-ERR"));
  }

  /** 测试界面自己：切走、按返回各说什么 */
  @Test public void theTestScreenItself() {
    List<String> got = new ArrayList<>();
    ResultReceiver to = new ResultReceiver(new android.os.Handler(Looper.getMainLooper())) {
      @Override protected void onReceiveResult(int code, Bundle b) {
        got.add(b.getString(NearBenchActivity.LINE));
      }
    };
    Intent i = new Intent(RuntimeEnvironment.getApplication(), NearBenchActivity.class).putExtra(NearBenchActivity.RUN, "cold").putExtra(NearBenchActivity.TO, to);
    org.robolectric.android.controller.ActivityController<NearBenchActivity> a = org.robolectric.Robolectric.buildActivity(NearBenchActivity.class, i).setup();
    a.userLeaving();
    shadowOf(Looper.getMainLooper()).idle();
    assertEquals("[GAP-AWAY]", got.toString());
    assertTrue(a.get().isFinishing());
    got.clear();
    a = org.robolectric.Robolectric.buildActivity(NearBenchActivity.class, i).setup();
    a.get().onBackPressed();
    shadowOf(Looper.getMainLooper()).idle();
    assertEquals("[GAP-STOP]", got.toString());
  }

  @Test public void appDiedInTheMiddle() throws Exception {
    assertTrue(logs.isDirectory() || logs.mkdirs());
    Files.write(new File(logs, "gap.tmp").toPath(), ("gap: run v=1 app=" + e.version() + " at=" + System.currentTimeMillis() + " kind=full vm=x sys=1\nI 0 GAP cpu_one 100 Mops\nI 0 GAP cpu_a").getBytes(StandardCharsets.UTF_8));
    Gap.Report r = e.gap.last();
    assertTrue(r.useful() && !r.whole());
    assertTrue(r.env(), r.env().contains("App 中途没了"));
    Files.write(new File(logs, "gap.tmp").toPath(), "gap: run v=1 app=1 at=5 kind=full vm=x sys=1\n".getBytes(StandardCharsets.UTF_8));
    assertEquals("什么也没量到的不冲掉上次的", r.time, e.gap.last().time);
    Files.write(new File(logs, "gap.txt").toPath(), r.full().substring(r.full().indexOf("gap: run")).replace("at=" + r.time, "at=" + (r.time - 8L * 24 * 3600 * 1000)).getBytes(StandardCharsets.UTF_8));
    assertEquals("一周前的不进摘要", "", e.gap.section(2500));
  }

  @Test public void whyNot() throws Exception {
    Context x = RuntimeEnvironment.getApplication();
    shadowOf(x.getSystemService(PowerManager.class)).setIsPowerSaveMode(true);
    assertTrue(e.gap.cannot(false), e.gap.cannot(false).contains("省电"));
    shadowOf(x.getSystemService(PowerManager.class)).setIsPowerSaveMode(false);
    shadowOf(x.getSystemService(PowerManager.class)).setCurrentThermalStatus(2);
    assertTrue(e.gap.cannot(false), e.gap.cannot(false).contains("有点热"));
    shadowOf(x.getSystemService(PowerManager.class)).setCurrentThermalStatus(0);
    x.sendStickyBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(android.os.BatteryManager.EXTRA_PLUGGED, 1));
    assertTrue(e.gap.cannot(false), e.gap.cannot(false).contains("充电器"));
    x.sendStickyBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0));
    assertNull(e.gap.cannot(false));
    boot();
    assertTrue("开着、又没有手机的数", e.gap.cannot(false).contains("先把「主力机」关掉"));
    assertTrue(new File(lib, Gap.LIB).delete());
    assertTrue(e.gap.cannot(false).contains("没有测量程序"));
  }

  @Test public void theLedger() throws Exception {
    Files.write(new File(lib, "ledger").toPath(), FrameLedgerTest.TEXT.substring(FrameLedgerTest.TEXT.indexOf("LED-TH")).getBytes(StandardCharsets.UTF_8));
    assertTrue(e.gap.cannotLedger().contains("先开机"));
    boot();
    assertNull(e.gap.cannotLedger());
    assertNull("不点就不记", e.gap.ledger());
    assertTrue(e.gap.startLedger());
    until("记好", () -> !e.gap.ledgerBusy && e.job == null);
    assertEquals(3, e.gap.ledger().rows().size());
    assertTrue(calls(), calls().contains("vmgap1 --ledger 60 surfaceflinger com.android.systemui com.android.launcher3"));
    assertFalse(new File(guest + "-ledger").exists());
    assertTrue(e.gap.section(2500).startsWith("==帧账=="));
  }
}
