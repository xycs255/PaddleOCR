package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

/** 引擎自己把原生崩溃带回来：内核换成一个 sh 脚本，开到桌面后一直读控制台，GuestShell 的那一行真跑，见到 reboot 就退出 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CrashEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String AVC = "type=1400 audit(1.0:1): avc:  denied  { read } for  comm=\"crash_dump64\" name=\"x\"";
  private VmEngine e;
  private VmConfig c;
  private File kernel, dir, say, looks, hold;

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    File cache = RuntimeEnvironment.getApplication().getCacheDir(), lib = new File(cache, "lib");
    lib.mkdirs();
    kernel = new File(lib, "libumlandroid.so");
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    String id = store.create("主力机").id;
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.guest.pollMs = 10;
    c = e.store.find(id);
    c.ident = null;  // 开机后核对手机信息也要往控制台敲一行，这里数的、用 hold 卡住的只该是取崩溃记录的
    e.store.editWifi(c, w -> w.mode = WifiSet.ETH);  // 连 Wi-Fi 也是
    c.save();
    dir = new File(cache, "tombstones");
    VmStore.deleteTree(dir);
    dir.mkdirs();
    Tombstones.dir = dir.getPath();
    say = new File(cache, "say");
    say.delete();
    looks = new File(cache, "looks");  // 往虚拟机里送过几次脚本
    looks.delete();
    hold = new File(cache, "hold");  // 有它时脚本先不跑
    hold.delete();
    kernelIs("init: starting service 'bootanim'...\nsys.boot_completed=1");
  }

  @After public void tearDown() throws Exception {
    Tombstones.dir = "/data/tombstones";
    hold.delete();
    if (e.running()) e.forceStop();
    stopped();
  }

  /** say 里的字当成内核打的一行；敲进控制台的原样回显。一行读到一半就到时间的，接着读，不能丢 */
  private void kernelIs(String boot) throws Exception {
    Files.write(kernel.toPath(), ("#!/bin/bash\ncat <<'E'\n" + boot + "\nE\nwhile :; do\n"
        + "[ -f " + say + " ] && cat " + say + " && rm -f " + say + "\n"
        + "IFS= read -r -t 0.05 p; r=$?; q=$q$p; [ $r -gt 128 ] && continue; [ $r = 0 ] || exit 1; l=$q; q=\nprintf '%s\\n' \"$l\"\n"
        + "case \"$l\" in *'/.run/'*'/go.sh'*) echo x >>" + looks + "; while [ -f " + hold + " ]; do sleep 0.02; done; i=${l#*/.run/}; setsid env PATH=" + (GuestKit.TOOLS != null ? GuestKit.TOOLS + ":" : "") + "$PATH sh " + e.shareDir() + "/.run/${i%%/*}/go.sh >/dev/null 2>&1 </dev/null & ;;\n"
        + "*'reboot -p'*) sleep 1; echo 'reboot: Power down'; exit 0;; *'su 0 reboot') sleep 1; exit 99;; esac\ndone\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(kernel.setExecutable(true));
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
    throw new AssertionError(what);
  }

  private void boot() throws Exception {
    e.start(c);
    until("开机", () -> e.running() && e.stage >= 8);
  }

  private void stopped() throws Exception {
    until("停下", () -> !e.running() && !e.busy);
    Thread.sleep(200);  // 收尾在 vm 线程里
    shadowOf(Looper.getMainLooper()).idle();
  }

  private void crash(int n, String who, String fn) throws Exception {
    TombstonesTest.put(dir, "tombstone_0" + n, TombstonesTest.text(who, "RenderThread", "21:02:5" + n, 8, fn));
  }

  private File record() {
    return new File(c.logs(), Tombstones.FILE);
  }

  @Test public void copyingAsksAgainAndTheAnswerOutlivesTheVm() throws Exception {
    boot();
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==原生崩溃==\n这次开机没有原生进程崩溃（"));
    crash(1, "com.android.systemui", "tu_fence_finish");
    d = e.digestNow(c);
    int at = d.indexOf("==原生崩溃==\n这次开机崩过 1 个原生进程");
    assertTrue(d, at >= 0 && at < d.indexOf("==启动信息==") && d.length() <= LogDigest.MAX_CHARS);
    String sec = d.substring(at, d.indexOf("\n==", at + 5));
    for (String s : new String[] {"运行模式：", "图形方式：兼容图形", "同址加速：都没开", "屏幕刷新率：设置 自动", "com.android.systemui（pid 805），线程 RenderThread（tid 1201）",
        "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000018", "Abort message: 'tu: bad fence'", "pc  0000007012345abc", "#07 pc"}) assertTrue(s + "\n" + sec, sec.contains(s));
    assertFalse(d, d.contains("SECRET"));
    String log = e.crashText(c) + e.exportLog();
    assertTrue(log, log.startsWith("==原生崩溃==\n这次开机崩过 1 个原生进程"));
    assertFalse("内容不经过控制台", e.exportLog().contains("tu_fence_finish"));

    e.sceneBusy = true;  // 控制台被占着：不去排队，说明白，原来取到的还在
    d = e.digestNow(c);
    assertTrue(d, d.contains("之后崩的不在里面：正在抓 Settings 崩溃现场") && d.contains("tu_fence_finish"));
    e.sceneBusy = false;

    e.forceStop();
    stopped();
    d = e.digestNow(c);
    assertTrue(d, d.contains("虚拟机已经停了，之后崩的不在里面") && d.contains("tu_fence_finish"));
    StoreFixture.reopen();  // App 重开过也还在
    VmEngine again = VmEngine.get(RuntimeEnvironment.getApplication());
    d = again.digestNow(again.store.find(c.id));
    assertTrue(d, d.contains("tu_fence_finish") && d.contains("屏幕刷新率：设置 自动"));
  }

  @Test public void aCrashSeenInTheConsoleIsFetchedWithoutAsking() throws Exception {
    boot();
    crash(2, "com.android.systemui", "tu_auto");
    say(AVC + "\n" + AVC);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("取到", () -> saved().contains("tu_auto"));
  }

  private void say(String line) throws Exception {
    File t = new File(say.getPath() + ".tmp");
    Files.write(t.toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(t.renameTo(say));
    until("内核打出那一行", () -> !say.exists());
    Thread.sleep(300);
  }

  private String saved() throws Exception {
    return record().isFile() ? new String(Files.readAllBytes(record().toPath()), StandardCharsets.UTF_8) : "";
  }

  /** dlkm_loader 每次开机都这样退出；/data 没挂、zygote 没起来以前也没有墓碑可看 */
  @Test public void everyBootsRoutineLinesSendNothing() throws Exception {
    String dlkm = "init: Service 'vendor.dlkm_loader' (pid 186) received signal 6 oneshot service took 0.143000 seconds in background";
    kernelIs(dlkm + "\n" + AVC + "\ninit: started service 'zygote' has pid 386");
    e.start(c);
    until("到 zygote", () -> e.running() && e.stage == 6);
    say(dlkm);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(40));
    Thread.sleep(300);
    assertFalse("往虚拟机里送了脚本", looks.exists());
    say("init: Service 'media.swcodec' (pid 512) received signal 6");
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("zygote 起来以后真的崩了要去取", () -> saved().contains("@@@ 0"));
  }

  @Test public void aNewSignShortensTheRetryAfterBeingBusy() throws Exception {
    boot();
    crash(6, "com.a", "tu_retry");
    e.sceneBusy = true;
    say(AVC);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));  // 正忙：30 秒后再来
    e.sceneBusy = false;
    assertFalse(saved().contains("tu_retry"));
    say(AVC);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("不用等满 30 秒", () -> saved().contains("tu_retry"));
  }

  /** 取的时候别的地方复制了一份摘要（那次说正忙）：取到的不能丢 */
  @Test public void aSummaryMadeDuringALookDoesNotLoseIt() throws Exception {
    boot();
    crash(7, "com.a", "tu_kept");
    assertTrue(hold.createNewFile());
    say(AVC);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
    until("开始取", looks::exists);
    e.sceneBusy = true;
    assertTrue(e.digestNow(c).contains("没查到这次开机有没有原生进程崩溃：正在抓 Settings 崩溃现场"));
    e.sceneBusy = false;
    assertTrue(hold.delete());
    until("取到的还在", () -> saved().contains("tu_kept"));
    assertFalse(saved(), saved().startsWith("v1\t0\t") || saved().contains("正在抓"));
  }

  @Test public void aCrashJustBeforeARestartIsKept() throws Exception {
    boot();
    crash(8, "late.app", "tu_restart");
    e.restart();
    until("取到", () -> saved().contains("tu_restart"));
    until("又开了一次", () -> e.running() && e.stage >= 8 && saved().contains("< [1]"));
    VmStore.deleteTree(dir);
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==原生崩溃==\n这次开机没有原生进程崩溃（") && d.contains("重启前的一次开机崩过 1 个原生进程") && d.contains("late.app") && d.contains("tu_restart"));
  }

  @Test public void theLastLookIsTakenBeforePowerOff() throws Exception {
    boot();
    e.digestNow(c);
    crash(3, "late.app", "tu_late");
    e.shutdown();
    stopped();
    assertEquals("已关机", e.status);
    String d = e.digestNow(c);
    assertTrue(d, d.contains("late.app") && d.contains("tu_late") && d.contains("虚拟机已经停了"));
  }

  @Test public void theNextBootStartsClean() throws Exception {
    boot();
    crash(4, "old.app", "tu_old");
    assertTrue(e.digestNow(c).contains("tu_old"));
    e.forceStop();
    stopped();
    VmStore.deleteTree(dir);
    kernelIs("init second stage started");  // 没开到能查的地方就停了
    e.start(c);
    until("在跑", () -> e.running() && e.stage >= 2);
    String d = e.digestNow(c);
    assertFalse(d, d.contains("tu_old"));
    assertTrue(d, d.contains("没查到这次开机有没有原生进程崩溃：还没开到能查的那一步\n运行模式："));
  }

  @Test public void aCrashWhileStillBootingCanBeRead() throws Exception {
    kernelIs("init: started service 'zygote' has pid 300");
    e.start(c);
    until("到 zygote", () -> e.running() && e.stage == 6);
    crash(5, "surfaceflinger", "tu_boot");
    assertTrue(e.digestNow(c).contains("tu_boot"));
  }
}
