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
import java.time.Duration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎里的反复崩溃：什么时候说、说什么、停不停、怪不怪 GPU 直通、日志留在哪儿。内核是一个 bash 脚本，取墓碑的脚本真跑，渲染器是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LoopEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String SYS = "/system/lib64/libdemo.so (demo::Map::abortOnMismatch(bool)+484)", GFX = "/vendor/lib64/hw/vulkan.ranchu.so (vkQueueSubmit+4)";
  private VmEngine e;
  private VmConfig c;
  private File lib, tombs;

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    File cache = RuntimeEnvironment.getApplication().getCacheDir();
    lib = new File(cache, "looplib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    Files.write(new File(lib, "libvulkan_vm.so").toPath(), new byte[] {1});
    VmGfx.setForTest(0, null);
    String id = store.create("主力机").id;
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.guest.pollMs = 10;
    c = e.store.find(id);
    e.setRunMode(1);
    e.store.prefs().edit().putBoolean(Parts.PREF, false).commit();  // 默认开着，没开成会多开一次；它有自己的测试
    e.setGpuMode(c, GpuPass.TURNIP);
    UiKt.setEngine(e);
    tombs = new File(cache, "looptombs");
    VmStore.deleteTree(tombs);
    assertTrue(tombs.mkdirs());
    Tombstones.dir = tombs.getPath();
  }

  @After public void tearDown() throws Exception {
    Tombstones.dir = "/data/tombstones";
    if (e.running()) e.forceStop();
    stopped();
    VmGfx.setForTest(null, null);
  }

  /** 每次开机先跑 body（$n 是第几次，$gpu 是不是直通；die 服务 = 它自己退出一次；desk = 到桌面），然后等控制台，见到 reboot 就退出 */
  private void kernelIs(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/bash\necho \"$*\" >>" + lib + "/boots\nn=$(wc -l <" + lib + "/boots)\ncase \"$*\" in *vm.gpu=turnip*) gpu=1;; *) gpu=0;; esac\np=500\n"
        + "die() { p=$((p+1)); echo \"init: Service '$1' (pid $p) received SIGKILL\"; echo \"init: Sending SIGKILL to service '$1' (pid $p) process group...\"; echo \"init: starting service '$1'...\"; }\n"
        + "loop() { for i in 1 2 3 4; do die zygote; sleep 0.05; done; }\n"
        + "desk() { echo 'init: processing action (sys.boot_completed=1) from (/x:1)'; }\n"
        + "echo 'init second stage started'; echo \"init: ... started service 'zygote' has pid 500\"; echo \"init: starting service 'bootanim'...\"\n" + body + "\nwhile :; do\n"
        + "IFS= read -r -t 0.05 p; r=$?; q=$q$p; [ $r -gt 128 ] && continue; [ $r = 0 ] || exit 1; l=$q; q=\n"
        + "case \"$l\" in *'/.run/'*'/go.sh'*) i=${l#*/.run/}; setsid sh " + e.shareDir() + "/.run/${i%%/*}/go.sh >/dev/null 2>&1 </dev/null & ;;\n"
        + "*'reboot -p'*) echo 'reboot: Power down'; exit 0;; *'su 0 reboot') exit 99;; esac\ndone\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  private void crashes(String who, String frame) throws Exception {
    crashes(who, frame, "6 (SIGABRT)");
  }

  private void crashes(String who, String frame, String signal) throws Exception {
    for (int i = 0; i < 4; i++)
      Files.write(new File(tombs, "tombstone_0" + i).toPath(), ("Timestamp: 2026-01-01 00:00:0" + i + ".1+0800\npid: 72" + i + ", ppid: 500, tid: 90" + i + ", name: main  >>> " + who + " <<<\n"
          + "signal " + signal + ", code -1 (SI_QUEUE), fault addr --------\n2 total frames\nbacktrace:\n"
          + "      #00 pc 0000000000078910  /apex/com.android.runtime/lib64/bionic/libc.so (abort+160) (BuildId: 00)\n      #01 pc 000000000001cd34  " + frame + " (BuildId: 00)\n").getBytes(StandardCharsets.UTF_8));
  }

  private interface Cond {
    boolean met() throws Exception;
  }

  private void until(String what, Cond x) throws Exception {
    for (int i = 0; i < 2000; i++) {
      if (x.met()) return;
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    throw new AssertionError(what + "：" + e.status + "\n" + e.exportLog());
  }

  private void stopped() throws Exception {
    until("停下", () -> !e.running() && !e.busy);
    Thread.sleep(300);  // 收尾在 vm 线程里
    shadowOf(Looper.getMainLooper()).idle();
  }

  private int boots() throws Exception {
    File f = new File(lib, "boots");
    return f.exists() ? Files.readAllLines(f.toPath()).size() : 0;
  }

  private BootDoctor.Memory memory() {
    return e.recovery(c);
  }

  private static String text(File f) throws Exception {
    return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
  }

  /** 和图形没关系、每次一样：马上说，不停它，不怪直通；关掉以后日志和崩溃记录都留着，下次还是原来的方式 */
  @Test public void aSystemFaultIsToldAtOnceAndBlamesNothing() throws Exception {
    crashes("system_server", SYS);
    kernelIs("loop");
    e.start(c);
    until("看出是反复退出", () -> e.status.startsWith("开机失败：安卓开机要用的服务「zygote」反复退出（4 次）"));
    assertEquals(VmEngine.ERR, e.level);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));  // 排好的那次去取崩溃记录
    until("说清楚崩在哪儿", () -> e.status.contains("system_server 反复崩溃（4 次），每次都在同一处：libdemo.so 的 demo::Map::abortOnMismatch"));
    assertTrue(e.status, e.status.contains("看起来和图形没有关系") && e.status.endsWith(BootDoctor.ASK));
    String d = e.digestNow(c);
    assertTrue(d, d.startsWith("==诊断摘要==\n这次开不到桌面：安卓开机要用的 system_server 反复崩溃（4 次）"));
    assertTrue(d, d.contains("==反复退出==\n到桌面之前，服务 zygote 自己退出了 4 次"));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
    assertTrue("不替用户停", e.running());
    assertNull("虚拟机还开着，App 这时没了也别怪直通", e.store.prefs().getString("gpuBooting", null));
    assertEquals(1, boots());
    assertNull("过了十分钟也不怪直通", e.gpuFailure(c));
    assertFalse(e.exportLog(), e.exportLog().contains(BootDoctor.slowText()));

    e.shutdown();
    stopped();
    assertEquals(1, boots());
    assertNull(e.gpuFailure(c));
    assertNull("别处说了和图形没关系，这里也别提直通", e.gpuSoft(c));
    assertNull(e.recoveryWay(c));
    BootDoctor.Memory m = memory();
    assertEquals(BootDoctor.Memory.FAILED, m.state);
    assertTrue(m.text, m.text.contains("libdemo.so") && m.text.contains("换开机方式多半没有用"));
    File log = new File(c.logs(), m.log);
    assertEquals(1, VmEngine.failedLogs(c).size());
    assertTrue(text(log), text(log).contains("==原生崩溃==") && text(log).contains("demo::Map::abortOnMismatch"));
    d = e.digestNow(c);
    assertTrue(d, d.startsWith("==诊断摘要==\n上次没开成，原来的方式：安卓开机要用的 system_server 反复崩溃"));
    assertTrue(d, d.contains("  第一次没开成的完整日志：日志页「历史」里的 " + m.log));
    assertTrue("失败页要能打开", VmFactsKt.lastBootFailed(c));

    kernelIs("[ $gpu = 1 ] && desk");
    e.start(c);
    until("下次还带着直通", () -> e.booted());
    assertEquals("", e.digestNow(c).startsWith("==诊断摘要==\nApp 版本") ? "" : e.digestNow(c));
  }

  /** 看出是系统的毛病以后，虚拟机又被手机关掉：原因还是它，不怪直通，不自动再开 */
  @Test public void aKilledLoopKeepsItsCause() throws Exception {
    crashes("system_server", SYS);
    kernelIs("loop; ( while ! [ -e " + lib + "/kill ]; do kill -0 $$ || exit; sleep 0.02; done; kill -9 $$ ) &");
    e.store.prefs().edit().putBoolean("accelLazy", true).commit();
    e.start(c);
    until("看出是反复退出", () -> e.status.contains("反复退出（4 次）"));
    assertNotNull("还不知道崩在哪儿", e.store.prefs().getString("gpuBooting", null));
    assertNotNull(e.store.prefs().getString("accelBooting", null));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("说清楚崩在哪儿", () -> e.status.contains("libdemo.so"));
    until("都没有嫌疑", () -> e.store.prefs().getString("gpuBooting", null) == null && e.store.prefs().getString("accelBooting", null) == null);
    assertTrue(new File(lib, "kill").createNewFile());
    stopped();
    assertEquals(1, boots());
    assertTrue(e.status, e.status.startsWith("开机失败：安卓开机要用的 system_server 反复崩溃（4 次）") && e.status.contains("libdemo.so 的 demo::Map::abortOnMismatch。后来虚拟机被手机系统关掉了"));
    assertTrue(e.digestNow(c), e.digestNow(c).startsWith("==诊断摘要==\n开机失败：安卓开机要用的 system_server 反复崩溃"));
    assertNull(e.gpuFailure(c));
    assertNull(e.gpuSoft(c));
    assertEquals(BootDoctor.Memory.FAILED, memory().state);
    assertTrue(text(new File(c.logs(), memory().log)).contains("abortOnMismatch"));
  }

  /** 访问内存出的错：直通没有嫌疑，加速有；用户关掉以后下次先不带加速 */
  @Test public void aMemoryFaultLoopDropsAccelerationNext() throws Exception {
    crashes("zygote64", "/apex/com.android.art/lib64/libdemo.so (__clear_cache+56)", "11 (SIGSEGV)");
    kernelIs("loop");
    e.store.prefs().edit().putBoolean("accelLazy", true).commit();
    e.start(c);
    until("看出是反复退出", () -> e.status.contains("反复退出（4 次）"));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("说清楚下次怎么开", () -> e.status.contains("关掉再开机时会先用：不带同址加速"));
    until("直通没有嫌疑", () -> e.store.prefs().getString("gpuBooting", null) == null);  // 话先说，标记随后才清
    assertNotNull("App 这时没了，加速还有嫌疑", e.store.prefs().getString("accelBooting", null));
    e.shutdown();
    stopped();
    assertEquals(BootDoctor.Memory.NEXT, memory().state);
    assertEquals("不带同址加速", e.recoveryWay(c));
    assertNull(e.gpuFailure(c));
  }

  /** 反复崩溃时点「重启」：那一次的日志和经过都要留下，后来开好了也在 */
  @Test public void restartingALoopKeepsItsLog() throws Exception {
    crashes("system_server", SYS);
    kernelIs("if [ $n = 1 ]; then loop; else desk; fi");
    e.start(c);
    until("看出是反复退出", () -> e.status.contains("反复退出（4 次）"));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("说清楚崩在哪儿", () -> e.status.contains("libdemo.so"));
    e.restart();
    until("第二次到桌面", () -> e.booted());
    assertEquals(2, boots());
    assertEquals(1, VmEngine.failedLogs(c).size());
    String t = text(VmEngine.failedLogs(c).get(0));
    assertTrue(t, t.contains("Service 'zygote'") && t.contains("==原生崩溃==") && t.contains("abortOnMismatch"));
    assertNull(e.gpuFailure(c));
    e.shutdown();
    stopped();
    assertEquals(1, VmEngine.failedLogs(c).size());
    assertFalse("后来开好了的，不算失败", VmFactsKt.lastBootFailed(c));
  }

  /** 两次停之前崩在不同的地方：不是系统的毛病，第二次以后照样换兼容图形 */
  @Test public void differentCrashesStillReachCompatibleGraphics() throws Exception {
    crashes("system_server", SYS);
    kernelIs("[ $gpu = 0 ] && desk\nif [ $gpu = 1 ]; then want=libdemo; [ $n = 2 ] && { want=libother; sed -i s/libdemo/libother/ " + tombs + "/tombstone_0*; }\ndie zygote; ( while ! grep -q \"^ .*$want\" "
        + new File(c.logs(), Tombstones.FILE) + "; do kill -0 $$ || exit; sleep 0.02; done; kill $$ ) & fi");
    e.start(c);
    until("换了兼容图形到桌面", () -> {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
      return e.booted();
    });
    assertEquals(3, boots());
    assertNotNull(e.gpuFailure(c));
    assertEquals("兼容图形", e.recoveryWay(c));
  }

  /** 崩在图形的库里、带着直通：自己重启一次，换成兼容图形 */
  @Test public void aGraphicsLoopIsRestartedWithoutPassthrough() throws Exception {
    crashes("system_server", GFX);
    kernelIs("if [ $gpu = 1 ]; then loop; else desk; fi");
    e.start(c);
    until("看出是反复退出", () -> e.status.contains("反复退出（4 次）"));
    assertEquals("还不知道崩在哪儿：不动它", 1, boots());
    assertTrue(e.status, e.status.contains("App 还在查崩在哪儿") && !e.status.contains("再等也开不到桌面"));
    e.store.prefs().edit().putBoolean("notifyBoot", false).commit();
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("换了兼容图形到桌面", () -> e.booted() && memory().state.equals(BootDoctor.Memory.WORKS));
    assertEquals(2, boots());
    for (android.app.Notification n : shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.app.NotificationManager.class)).getAllNotifications())
      assertFalse("「开不到桌面」收回来了", String.valueOf(n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)).contains("开不到桌面"));
    assertNotNull(e.gpuFailure(c));
    assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.contains("vulkan.ranchu.so 的 vkQueueSubmit"));
    BootDoctor.Memory m = memory();
    assertEquals(BootDoctor.Memory.WORKS, m.state);
    assertTrue(m.off.contains(BootDoctor.Remedy.GPU));
    // 第一次没成的日志在，里面有崩在哪儿；开好以后不再说没开成
    assertTrue(text(new File(c.logs(), m.log)), text(new File(c.logs(), m.log)).contains("vkQueueSubmit"));
    assertTrue(e.digestNow(c), e.digestNow(c).startsWith("==诊断摘要==\nApp 版本"));
    e.shutdown();
    stopped();
    assertFalse("后来开好了的，不算失败", VmFactsKt.lastBootFailed(c));
  }

  /** 不知道崩在哪儿：说出来，不停它；用户关掉以后下次先换兼容图形 */
  @Test public void anUnknownLoopKeepsTheRemedies() throws Exception {
    kernelIs("loop");
    e.start(c);
    until("看出是反复退出", () -> e.status.contains("反复退出（4 次）"));
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    Thread.sleep(300);
    assertTrue(e.status, e.running() && e.status.contains("再开机时 App 会看有没有别的方式可以试"));
    e.shutdown();
    stopped();
    assertEquals(BootDoctor.Memory.NEXT, memory().state);
    assertNotNull(e.gpuFailure(c));
    assertEquals("兼容图形", e.recoveryWay(c));
  }

  /** 只崩过一次、虚拟机就没了，日志里没说原因：原样再开一次，还是它就停下，不怪直通 */
  @Test public void aSingleCrashIsRetriedPlainly() throws Exception {
    crashes("system_server", SYS);
    // 等崩溃记录取到了才停：和真的一样，取它要几秒
    kernelIs("die zygote; ( while ! grep -q '^ .*libdemo' " + new File(c.logs(), Tombstones.FILE) + "; do kill -0 $$ || exit; sleep 0.02; done; kill $$ ) &");
    e.start(c);
    until("停下", () -> {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
      return !e.running() && !e.busy;
    });
    assertEquals(2, boots());
    for (String l : Files.readAllLines(new File(lib, "boots").toPath())) assertTrue(l, l.contains("vm.gpu=turnip"));
    assertTrue(e.status, e.status.contains("停之前 system_server 崩溃过：libdemo.so") && e.status.contains("原样再开过一次，还是不行"));
    assertNull(e.gpuFailure(c));
  }

  /** 好的开机途中退过一两次：什么都不留 */
  @Test public void aFewDeathsInAGoodBootLeaveNothing() throws Exception {
    kernelIs("die zygote; die surfaceflinger; die zygote; die zygote; desk; die zygote; die zygote");
    e.start(c);
    until("到桌面", () -> e.booted());
    Thread.sleep(200);
    assertFalse(e.exportLog(), e.exportLog().contains("反复"));
    assertNull(memory());
    e.shutdown();
    stopped();
    assertTrue(VmEngine.failedLogs(c).isEmpty());
    assertFalse(VmFactsKt.lastBootFailed(c));
    assertFalse(e.digestNow(c).contains("==反复退出=="));
  }

  /** 失败的日志只留最近的 10 份，第一次没成的那份另外留着 */
  @Test public void theFirstFailedLogIsNeverDropped() throws Exception {
    for (int i = 0; i < 12; i++) Files.write(new File(c.logs(), "fail-20990101-0000" + (10 + i) + "-s2.log").toPath(), new byte[1]);
    kernelIs("sleep 1; exit 1");
    e.start(c);
    stopped();
    assertEquals("不带通用加速的那次不占次数", 5, boots());
    String first = memory().log;
    assertTrue(first, first.startsWith("fail-20") && !first.startsWith("fail-2099") && new File(c.logs(), first).isFile());
    assertEquals("别的都比它「新」", 11, VmEngine.failedLogs(c).size());
  }

  /** 后来的一次被手机杀掉：它自己也留日志，但记录里「第一次没开成的」还是原来那份 */
  @Test public void aKilledBootDoesNotReplaceTheFirstLog() throws Exception {
    kernelIs("[ $gpu = 1 ] && { sleep 0.3; exit 1; }; desk");
    e.start(c);
    until("兼容图形能开", () -> e.booted() && BootDoctor.Memory.WORKS.equals(memory().state));
    String first = memory().log;
    assertTrue(new File(c.logs(), first).isFile());
    e.shutdown();
    stopped();
    int before = VmEngine.failedLogs(c).size();
    Thread.sleep(1100);  // 文件名只到秒：隔开，不然换没换看不出来
    kernelIs("kill -9 $$");
    e.start(c);
    stopped();
    assertEquals(before + 1, VmEngine.failedLogs(c).size());
    assertEquals(first, memory().log);
  }

  /** 等了十分钟才关掉的：日志也留一份 */
  @Test public void aSlowBootLeavesItsLogToo() throws Exception {
    kernelIs("");
    e.start(c);
    until("在跑", () -> e.running() && boots() == 1);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
    e.shutdown();
    stopped();
    assertEquals(1, VmEngine.failedLogs(c).size());
    assertEquals(VmEngine.failedLogs(c).get(0).getName(), memory().log);
  }
}
