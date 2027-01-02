package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import com.xycs.vmbench.rom.RomAdapt;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 引擎里的自己试：开几次、每次带什么、怎么停；和 SELinux 退回、厂商新加速、手机杀掉、用户按停止凑在一起时一次只怪一个原因，不会一直重启。
 * 内核是一个 sh 脚本，系统日志由它写进共享目录
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RomTrialEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String DESK = "echo sys.boot_completed=1; ", UP = "echo \"init: starting service 'console'...\"; echo 'init second stage started'; ",
      /** 在桌面上等着，收到重启、关机就照做 */
      SIT = "while read x; do case \"$x\" in *'reboot -p'*) echo 'reboot: Power down'; exit 0;; *'su 0 reboot'*) exit 99;; esac; done; ",
      STRICT = "case \"$*\" in *vm.selinux=strict*) echo 'VMSEL on labels=3'; echo 'VMSEL labels ok=3 bad=0'; echo 'Kernel panic - not syncing: z'; exit 134;; esac; ",
      LOOP = "for i in 1 2 3 4 5; do echo \"init: Service 'zygote' (pid 1$i) exited with status 1\"; done; ";
  private static final String DEMO = "com.oplus.demo com.oplus.demo.server.DemoService";
  private VmEngine e;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "triallib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    VmGfx.setForTest(0, null);
    VmService.visible = true;
    open();
    e.store.prefs().edit().putBoolean("topShare", false).putBoolean(Parts.PREF, false).putBoolean(VmEngine.RKP_PREF, false).putBoolean(PhoneVsync.PREF, false).commit();  // 默认开着，没开成会多开一次；它们各有自己的测试
    VmGfx.oneGo = false;
    e.store.image.dir.mkdirs();
    for (String p : AndroidImage.PARTS) StoreFixture.img(e.store.image.part(p), 1, false);
    StoreFixture.put(new File(e.store.image.dir, "READY"), (byte) '1');
    SystemImport g = StoreFixture.gsi(e.store, "厂商包");
    StringBuilder rom = new StringBuilder("vmrom-facts 1\npart system 1 ");
    for (int i = 0; i < 64; i++) rom.append('a');
    StoreFixture.put(new File(g.dir, "ROM"), (rom + "\nblank my_company\nend").getBytes(StandardCharsets.UTF_8));
    c = e.store.create("一加");
    c.system = VmConfig.gsi(g.id());
    c.net = false;
    c.root = VmConfig.ROOT_NONE;
    c.save();
  }

  @After public void tearDown() throws Exception {
    e.forceStop();
    until("停下", () -> !e.busy && !e.running());
    VmGfx.setForTest(null, null);
    VmService.visible = false;
    VmStore.disk = new VmStore.Disk();
  }

  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    UiKt.setEngine(e);
    e.guest.startTimeoutMs = 50;
    e.guest.pollMs = 5;
    if (c != null) c = e.store.find(c.id);
  }

  private interface Cond { boolean ok() throws Exception; }

  private void until(String what, Cond ok) throws Exception {
    for (int i = 0; i < 4000 && !ok.ok(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what + "：" + e.stage + " " + e.status, ok.ok());
  }

  private void off() throws Exception {
    int[] quiet = {0};
    until("没有停下来", () -> (quiet[0] = e.busy || e.running() ? 0 : quiet[0] + 1) > 20);
  }

  /** 手机上过了这么久。分成小段，中间让别的线程跑一跑 */
  private void pass(long ms) throws Exception {
    for (long t = 0; t < ms; t += 5000) {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000));
      Thread.sleep(3);
    }
  }

  /** 每次开机记一行命令行、留一份 initrd；$n 是第几次，crash 写一份系统日志：那个服务一起来就崩了两次；fine 写一份没有崩溃的 */
  private void kernel(String body) throws Exception {
    StringBuilder log = new StringBuilder();
    log.append(l(1, 485, "I boot_progress_start: 5481")).append(l(1, 485, "D Zygote  : System server process 845 has been created"));
    Files.write(new File(lib, "fine.txt").toPath(), log.toString().getBytes(StandardCharsets.UTF_8));
    for (int i = 0; i < 2; i++) {
      int pid = 1297 + i;
      log.append(l(2 + i, 845, "I am_proc_start: [0," + pid + ",1000,com.oplus.demo,service,{" + DEMO.replace(' ', '/') + "}]"))
          .append(l(2 + i, pid, "E AndroidRuntime: FATAL EXCEPTION: main")).append(l(2 + i, pid, "E AndroidRuntime: Process: com.oplus.demo, PID: " + pid))
          .append(l(2 + i, pid, "E AndroidRuntime: java.lang.RuntimeException: Unable to create service " + DEMO.split(" ")[1] + ": java.lang.IllegalStateException: x"));
    }
    Files.write(new File(lib, "crash.txt").toPath(), log.toString().getBytes(StandardCharsets.UTF_8));
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\nn=$(wc -l <" + lib + "/boots)\nfor a; do case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd$n;; esac; done\n"
        + "crash() { cp " + lib + "/crash.txt " + e.shareDir() + "/romlog/boot.txt; }\nfine() { cp " + lib + "/fine.txt " + e.shareDir() + "/romlog/boot.txt; }\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  private static String l(int s, int pid, String rest) {
    return String.format("12-26 14:56:%02d.738  %4d  %4d %s\n", s, pid, pid, rest);
  }

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  /** 每次开机的清单里有没有停它，1 有 0 没有 */
  private String stopped() throws Exception {
    StringBuilder b = new StringBuilder();
    for (int i = 1; i <= boots().length; i++) {
      String rd = new String(Files.readAllBytes(new File(lib, "rd" + i).toPath()), StandardCharsets.ISO_8859_1);
      assertTrue(rd.contains("my_company/etc/sysconfig/com.vm.components.xml"));
      b.append(rd.contains("com.vm.adapt.xml <config><component-override package=\"com.oplus.demo\">") ? '1' : '0');
    }
    return b.toString();
  }

  private void trial() throws Exception {
    assertNull(e.trialCannot(c), e.trialCannot(c));
    assertNull(e.trialStart(c));
  }

  private VmEngine.TrialView view() {
    return e.trialView(c);
  }

  private String effects() {
    List<String> l = new ArrayList<>();
    for (VmEngine.AdaptRow r : view().rows) l.add(r.id + " " + r.state);
    return l.toString();
  }

  private String log() throws Exception {
    return new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
  }

  // ---- GPU 直通 ----

  /** 选了直通、快速模式，驱动在 */
  private void gpuOn() throws Exception {
    StoreFixture.put(new File(lib, GpuPass.DRIVER), "DRIVER".getBytes(StandardCharsets.UTF_8));
    e.setRunMode(1);
    e.setGpuMode(c, GpuPass.TURNIP);
    c.gpuSkiaVk = true;
    c.save();
  }

  private boolean turnip(int n) throws Exception {
    return boots()[n].contains(" vm.gpu=turnip");
  }

  /** 选了直通的厂商系统真的走直通：参数、驱动都带上；安全模式、「自己试」还是兼容图形 */
  @Test public void gpuPassIsReallyUsed() throws Exception {
    gpuOn();
    kernel(UP + "fine; " + DESK + SIT);
    e.start(c);
    until("到桌面", e::booted);
    for (String a : new String[] {"kgslpt=1", "vm.gpu=turnip", "androidboot.hardwareegl=angle", "androidboot.debug.hwui.renderer=skiavk"}) assertTrue(a, Arrays.asList(boots()[0].split(" ")).contains(a));
    assertTrue(new String(Files.readAllBytes(new File(lib, "rd1").toPath()), StandardCharsets.ISO_8859_1).contains("gpu/libvulkan_vm.so\0"));
    assertTrue(e.gpuPassNow(c));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("最近一次开机：GPU 直通") && !d.contains("厂商系统先只用"));
    e.shutdown();
    off();
    assertNull(e.gpuFailure(c));
    e.setRunMode(0);
    assertEquals(GpuPass.NO_COHOST, e.gpuBlockedWhy(c));
    e.start(c);
    until("安全模式", e::booted);
    assertFalse(turnip(1));
  }

  /** 虚拟机说走不通、没到桌面就停了：换兼容图形再开，只一次，原因写进摘要，以后也用兼容图形；兼容图形也不行就停下 */
  @Test public void gpuPassFallsBackOnce() throws Exception {
    gpuOn();
    for (String how : new String[] {"echo 'vinit: VMGPU FAIL noangle x'; echo 'reboot: Power down'; exit 0", "exit 3", "exit 99"}) {
      e.gpuTryAgain(c);
      kernel("case \"$*\" in *vm.gpu=turnip*) " + how + ";; esac; " + UP + "fine; " + DESK + SIT);
      e.start(c);
      until("换了就到：" + how, () -> boots().length == 2 && e.booted());
      assertTrue(how, turnip(0) && !turnip(1));
      assertTrue(how, e.extras.allowed());
      String d = e.digestNow(c), why = e.gpuFailure(c).text;
      assertTrue(d, d.contains("最近一次开机：兼容图形（上次没成：" + why));
      e.shutdown();
      off();
      e.start(c);
      until("记着", () -> boots().length == 3 && e.booted());
      assertFalse(turnip(2));
      e.shutdown();
      off();
    }
    e.gpuTryAgain(c);
    kernel("exit 3");
    e.start(c);
    off();
    assertEquals("直通一次、兼容图形一次", 2, boots().length);
    assertTrue(turnip(0) && !turnip(1));
    assertEquals(VmEngine.ERR, e.level);
  }

  /** 到了桌面以后图形服务反复崩：App 自己重启一次，换成兼容图形 */
  @Test public void gpuPassKeepsDyingOnTheDesktop() throws Exception {
    gpuOn();
    kernel(UP + "fine; " + DESK + "case \"$*\" in *vm.gpu=turnip*) sleep 0.3; for i in 1 2 3; do echo \"init: Service 'surfaceflinger' (pid 2$i) received signal 6\"; done;; esac; " + SIT);
    e.start(c);
    until("换成兼容图形", () -> boots().length == 2 && e.booted());
    assertTrue(turnip(0) && !turnip(1));
    assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.startsWith("到了桌面以后，图形服务 surfaceflinger 在 5 分钟里自己退出了 3 次"));
    pass(60_000);
    assertEquals("不再重启", 2, boots().length);
  }

  /** 厂商系统默认开着的两个开关也带上，这台还没带着它们到过桌面 */
  private void gpuWithSwitches() throws Exception {
    gpuOn();
    e.store.prefs().edit().putBoolean("topShare", true).putBoolean(PhoneVsync.PREF, true).commit();
  }

  private void dropped(String why) throws Exception {
    until("换成兼容图形就到了", () -> boots().length == 2 && e.booted());
    assertTrue(turnip(0) && !turnip(1));
    for (String b : boots()) assertTrue("那两个开关一直带着：" + b, b.contains(" " + PhoneVsync.ARG + "1") && b.contains(" vm.topshare"));
    assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.contains(why));
    assertTrue("不怪厂商系统那几个开关", e.extras.allowed());
    assertEquals("别的加速也不记", 0, e.store.prefs().getInt("makerBoostBad", 0));
  }

  /** 直通还没到过桌面、那两个开关也是头一次：先怪直通，只再开一次，开关留着 */
  @Test public void newGpuPassIsBlamedBeforeTheSwitches() throws Exception {
    gpuWithSwitches();
    e.boost.set(1);
    kernel("case \"$*\" in *vm.gpu=turnip*) exit 3;; esac; " + UP + "fine; " + DESK + SIT);
    e.start(c);
    dropped("还没开完机虚拟机就停了");
    e.shutdown();
    off();
    e.start(c);
    until("以后", () -> boots().length == 3 && e.booted());
    assertFalse(turnip(2));
    assertTrue("以后也带着", boots()[2].contains(" " + PhoneVsync.ARG + "1") && boots()[2].contains(" vm.topshare"));
    e.shutdown();
    off();
    // 直通和那两个开关都不行：一样样去掉，到此为止
    e.gpuTryAgain(c);
    e.extras.forget();
    e.store.prefs().edit().remove("makerExtrasOk").commit();
    kernel("exit 3");
    e.start(c);
    off();
    assertEquals(3, boots().length);
    assertTrue(turnip(0) && !turnip(1) && boots()[1].contains(" vm.topshare") && !boots()[2].contains(" vm.topshare"));
  }

  /** 虚拟机没死、系统自己反复崩：直通还没到过桌面就先换掉它，不用等用户 */
  @Test public void newGpuPassIsBlamedForALoop() throws Exception {
    gpuWithSwitches();
    kernel("case \"$*\" in *vm.gpu=turnip*) " + UP + LOOP + SIT + "exit 0;; esac; " + UP + "fine; " + DESK + SIT);
    e.start(c);
    dropped("zygote");
  }

  /** 没崩，停在半路：十分钟、又三分钟没动静，App 自己重启一次，换成兼容图形。虚拟机理不理重启命令都一样 */
  @Test public void aFrozenNewGpuPassIsDroppedByItself() throws Exception {
    gpuWithSwitches();
    for (String hang : new String[] {SIT + "exit 0", "exec sleep 60"}) {
      e.gpuTryAgain(c);
      new File(c.dir, GpuGuard.REACHED).delete();
      kernel("case \"$*\" in *vm.gpu=turnip*) " + UP + hang + ";; esac; " + UP + "fine; " + DESK + SIT);
      e.start(c);
      until("起来了", () -> boots().length == 1 && e.stage >= 1);
      pass(CohostGuard.SLOW_MS - 60_000);
      assertEquals(1, boots().length);
      pass(60_000 + SelinuxMode.STILL_MS + 40_000);
      dropped("开机超过 10 分钟");
      e.shutdown();
      off();
    }
  }

  /** 头一次带直通就卡住、用户等了一分半以上自己停的：下次用兼容图形。一会儿就停的不算；到过桌面以后照原版的规矩，停掉的不算 */
  @Test public void stoppingAFrozenNewGpuPassCounts() throws Exception {
    gpuWithSwitches();
    e.boost.set(1);
    String hang = "case \"$*\" in *vm.gpu=turnip*) " + UP + "exec sleep 60;; esac; " + UP + "fine; " + DESK + SIT;
    kernel(hang);
    stopAfter(30);
    assertNull(e.gpuFailure(c));
    kernel(hang);
    stopAfter(100);
    String why = e.gpuFailure(c).text;
    assertTrue(why, why.startsWith("头一次带直通，等了 10") && why.endsWith(" 秒没到桌面"));
    assertEquals("停掉的不自己再开", 1, boots().length);
    assertNull(e.gpuSoft(c));
    e.start(c);
    dropped(why);
    e.shutdown();
    off();
    // 再试一次，这回到了桌面：以后停掉的不算
    e.gpuTryAgain(c);
    kernel(UP + "fine; " + DESK + SIT);
    e.start(c);
    until("到桌面，记了一笔", () -> e.booted() && new File(c.dir, GpuGuard.REACHED).isFile());
    assertTrue(turnip(0));
    e.shutdown();
    off();
    kernel(hang);
    stopAfter(100);
    assertTrue(turnip(0));
    assertNull(e.gpuFailure(c));
    assertNotNull(e.gpuSoft(c));
    e.store.factoryReset(c);
    assertFalse("清了数据就重新算", new File(c.dir, GpuGuard.REACHED).exists());
    stopAfter(100);
    assertNotNull(e.gpuFailure(c));
  }

  private void stopAfter(int secs) throws Exception {
    int n = boots().length;
    e.start(c);
    until("起来了", () -> boots().length == n + 1 && e.stage >= 1);
    org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(secs));
    e.forceStop();
    off();
  }

  /** 「自己试」时先用兼容图形，试的是系统里的程序 */
  @Test public void theTrialUsesPlainGraphics() throws Exception {
    gpuOn();
    kernel(UP + "if [ $n = 1 ]; then crash; exit 3; fi; fine; " + DESK + SIT);
    trial();
    until("第二次到桌面", () -> boots().length == 2 && e.booted());
    assertFalse(turnip(0) || turnip(1));
    assertEquals("01", stopped());
    assertNull(e.gpuFailure(c));
  }

  // ---- 从头到尾 ----

  /** 第一次停在半路、那个服务反复崩：停掉它再开，到了桌面，看满五分钟，虚拟机留着给用户用。以后平常开机也带着 */
  @Test public void findsItStopsItAndHandsOver() throws Exception {
    kernel(UP + "if [ $n = 1 ]; then crash; exit 3; fi; fine; " + DESK + SIT);
    assertTrue("刚导入、没开过：问一次", e.trialAsk(c));
    trial();
    assertFalse(e.trialAsk(c));
    until("第二次到桌面", () -> boots().length == 2 && e.booted());
    assertEquals("01", stopped());
    assertEquals(RomAdapt.Run.RUNNING, view().state);
    assertTrue(view().progress, view().progress.startsWith("第 2 次，最多 3 次"));
    assertTrue(view().about, view().about.contains("这次先不启动「DemoService」（com.oplus.demo）"));
    pass(130_000);
    until("看过两分钟", () -> effects().equals("[stop " + DEMO + " ON]"));
    assertEquals(RomAdapt.Run.RUNNING, view().state);
    pass(200_000);
    until("看满五分钟", () -> view().state == RomAdapt.Run.GOOD);
    assertTrue("留着给用户用", e.booted() && e.running());
    assertEquals(2, boots().length);
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==自己试==\n自己试：算数 2 次，一共开了 2 次，用了 ") && d.contains("停 com.oplus.demo/DemoService（暂时有效，只看到一次）；每次：停在「安卓 init 启动」 → 到了桌面，原来那处崩溃没再出现；结果：能用了"));
    e.shutdown();
    off();
    assertEquals("好好关的，不算出错", VmEngine.IDLE, e.level);
    // App 重开以后平常开机
    open();
    assertEquals("用过了：只给建议", "这台已经在用了。App 只给建议，要不要用你来定", e.trialCannot(c));
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertEquals("1", stopped());
    assertNull(e.adaptSwitch(c, "stop " + DEMO, false));
    kernel(UP + "crash; exit 3");
    e.start(c);
    off();
    assertEquals("用户关掉的，没开成也不再打开；平常开机不自动再开", "0", stopped());
    assertEquals("[stop " + DEMO + " OFF]", effects());
  }

  /** 平常开厂商系统也告诉它手机的马达会什么；自己试的那几次不带，少一样可怪的 */
  @Test public void theMotorReachesAMakerSystem() throws Exception {
    kernel(UP + "fine; " + DESK + SIT);
    trial();
    until("到桌面", () -> boots().length == 1 && e.booted());
    assertFalse(boots()[0], boots()[0].contains(VibHub.ARG + "="));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==震动==\n这次开机没接：自己试的那几次不带"));
    e.shutdown();
    off();
    // 从这里到 vinit 换服务、登记功能是 rom-test.sh 里的 [vib]，用的是同一行清单、同一种参数；振动服务说的话是 vmvib-test.sh
    e.setRunMode(1);  // 安全模式的厂商系统和 v169 一样，不带
    kernel("echo '[    0.5] vinit: vmvib rom waves=327'; echo '[    0.5] vinit: vmvib ok 1,27'; echo '[    0.5] vinit: vmvib rom ok'; " + UP + "exit 3");
    e.start(c);
    off();
    String want = " " + new PhoneVibrator(RuntimeEnvironment.getApplication()).can().arg() + " ";
    assertTrue(boots()[0], (boots()[0] + " ").contains(want));
    String rd = new String(Files.readAllBytes(new File(lib, "rd1").toPath()), StandardCharsets.ISO_8859_1);
    assertTrue("清单里有要登记的功能", rd.contains("\nhaptics /my_product/etc/vibrator/effect_waveform.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type\n"));
    d = e.digestNow(c);
    assertTrue(d, d.contains("==震动==\n收到 0 次，转给手机 0 次；已经关机\n虚拟机里：换上了我们的振动服务；厂商自己的触感：登记了，波形表 327 个\n"));
  }

  private static final String[] THREE = {PhoneVsync.ARG + "1", "um_bpf_jit=1", "vmbatt="};

  /** 三样开关都打开（v169 以前打开了也没带） */
  private void three(boolean cohost) {
    e.setRunMode(cohost ? 1 : 0);
    RuntimeEnvironment.getApplication().sendStickyBroadcast(new android.content.Intent(android.content.Intent.ACTION_BATTERY_CHANGED).putExtra("level", 50)
        .putExtra("scale", 100).putExtra("status", 3).putExtra("temperature", 300).putExtra("voltage", 3900));
    e.store.prefs().edit().putBoolean(PhoneVsync.PREF, true).putString(RunMode.JIT_PREF, "1").putBoolean(GuestDefaults.PREF_BATTERY_DEV, true).commit();
  }

  private static int with(String boot) {
    int n = 0;
    for (String a : THREE) if (boot.contains(" " + a)) n++;
    return n;
  }

  /** 厂商系统平常开机：三个开关真的带上，自己那份加速和堆没变，不归通用加速管；自己试、安全模式、测速对比的第二次不带。这台打开的传感器、相机也一样 */
  @Test public void dailyUseHonoursTheSwitches() throws Exception {
    three(true);
    e.tune.set(false);
    askedFor();
    kernel(UP + "fine; " + DESK + SIT);
    trial();
    until("到桌面", () -> boots().length == 1 && e.booted());
    assertEquals("自己试：" + boots()[0], 0, with(boots()[0]));
    assertFalse(boots()[0], asks(boots()[0]));
    e.shutdown();
    off();
    kernel(UP + "fine; " + DESK + SIT);
    e.start(c);
    until("到桌面", () -> boots().length == 1 && e.booted());
    String b = boots()[0];
    List<String> w = java.util.Arrays.asList(b.split(" "));
    assertEquals(b, 3, with(b));
    assertTrue(b, w.containsAll(RunMode.TUNE_ARGS) && w.contains(RunMode.TUNE_PARK) && w.contains("androidboot.dalvik.vm.heapsize=512m"));
    assertFalse(b, b.contains("vm.prop.dalvik") || b.contains(CommonTune.WATERMARK) || b.contains(" vm.bg="));
    assertTrue(b, w.contains("vm.sensors=1") && w.contains("vm.camera=both"));
    String say = carried();
    assertTrue(say, say.startsWith("带了 厂商系统自己那份通用加速、") && say.contains(PhoneVsync.TITLE + "、" + RunMode.JIT_TITLE + "、" + GuestDefaults.BATTERY_TITLE) && say.contains("传感器、相机、"));
    e.shutdown();
    off();
    // 对比的第二次
    PerfCompare.Plan p = new PerfCompare.Plan();
    p.step = 2;
    p.restore = 1;
    p.at = System.currentTimeMillis();
    e.store.prefs().edit().putString("perfPlan", p.toText()).commit();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertEquals(boots()[0], 0, with(boots()[0]));
    assertFalse(boots()[0], asks(boots()[0]));
    assertTrue("厂商系统一直带的那几样照带", java.util.Arrays.asList(boots()[0].split(" ")).containsAll(RunMode.TUNE_ARGS));
    assertTrue("不是它们的错", e.extras.allowed());
    e.store.prefs().edit().remove("perfPlan").commit();
    three(false);
    e.start(c);
    off();
    assertEquals("安全模式和 v169 一样", 0, with(boots()[boots().length - 1]));
    assertFalse("震动也不带：v169 没有", boots()[boots().length - 1].contains(VibHub.ARG + "="));
    assertTrue(carried(), carried().contains("（厂商系统只在同址模式里带）"));
    String on = boots()[boots().length - 1];
    e.setSensors(c, false);
    e.setCamera(c, CamHub.OFF);
    e.start(c);
    off();
    assertEquals("安全模式：打开了传感器、相机，命令行也一字不差", boots()[boots().length - 1], on);
  }

  /** 这台打开了传感器、相机 */
  private void askedFor() {
    shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.hardware.SensorManager.class))
        .addSensor(org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_ACCELEROMETER));
    e.setSensors(c, true);
    e.setCamera(c, CamHub.PICTURE);
  }

  private static boolean asks(String boot) {
    return boot.contains(" vm.sensors") || boot.contains(" vm.camera");
  }

  /** 早就好用的几样不受连累：新打开的相机、传感器没开成，只放下它们，只管这一台；再开的那次也不行就停下；再选一次只重新试那一样 */
  @Test public void onlyTheNewlyTurnedOnOnesAreDropped() throws Exception {
    three(true);
    kernel(UP + "case \"$*\" in *vm.camera=*) exit 3;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("到桌面", e::booted);
    e.shutdown();
    off();
    askedFor();
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 3 && e.booted());
    assertTrue(boots()[1], asks(boots()[1]));
    assertFalse(boots()[2], asks(boots()[2]));
    assertEquals("别的还在", 3, with(boots()[2]));
    assertTrue(e.extras.allowed());
    assertTrue("别的虚拟机不受影响", e.extras.allowed(e.store.create("另一台"), MakerExtras.CAMERA));
    assertFalse("不说重启就有", e.cameraStale(c) || e.sensorsStale(c));
    assertTrue(carried(), carried().contains("上次带着没开好，厂商系统先不带"));
    assertEquals("均已关闭", PrivacyScreenKt.privacyLine(c, 34));
    e.setCamera(c, CamHub.PICTURE);
    assertTrue("重新选了，重启就有", e.cameraStale(c) && !e.sensorsStale(c));
    e.shutdown();
    off();
    kernel("exit 3");
    e.start(c);
    off();
    assertEquals("只自动再开一次", 2, boots().length);
    assertTrue(boots()[0].contains(" vm.camera=") && !boots()[0].contains(" vm.sensors") && !asks(boots()[1]));
  }

  /** v185 以前在厂商系统里选过、界面却写着关的：升级以后还是关，不能没再问就给；以后自己打开的留着 */
  @Test public void anOldChoiceIsNotHonouredSilently() throws Exception {
    askedFor();
    e.store.prefs().edit().remove("makerAsks").commit();
    open();
    assertTrue(CamHub.OFF.equals(c.camera) && DevHub.OFF.equals(c.sensors));
    askedFor();
    open();
    assertTrue(CamHub.PICTURE.equals(c.camera) && DevHub.REAL.equals(c.sensors));
  }

  /** v185 以前放下的记录里没写是哪几样：那时的全算，传感器、相机不算 */
  @Test public void anOldRecordDoesNotCountTheNewOnes() throws Exception {
    three(true);
    e.store.prefs().edit().putString("makerExtrasOff", "以前放下的").putString("makerExtrasOk", c.id + ":7").commit();
    open();
    askedFor();
    kernel(UP + "fine; " + DESK + SIT);
    e.start(c);
    until("到桌面", e::booted);
    assertEquals(0, with(boots()[0]));
    assertTrue(boots()[0], asks(boots()[0]));
  }

  /** 底层分区：厂商系统头一次带着没开成，马上不带它再开一次，文件也删掉 */
  @Test public void theDevicePartitionsAreDroppedAfterOneFailure() throws Exception {
    e.store.prefs().edit().putInt("runMode", 1).putBoolean(Parts.PREF, true).commit();
    kernel(UP + "case \"$*\" in *,parts*) exit 3;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 2 && e.booted());
    assertTrue(boots()[0].contains(",userdata,init_boot,parts") && !boots()[1].contains("parts"));
    assertTrue(e.extras.note(), e.extras.note().contains("「" + Parts.TITLE + "」头一次带着就没开好"));
    assertTrue(carried(), carried().contains(Parts.TITLE));
    assertFalse(Parts.file(c).exists());
  }

  /** 不申请远程证书：要改密钥服务的程序和清单，厂商系统头一次带着没开成，也马上不带它再开一次 */
  @Test public void skippingRemoteCertificatesIsDroppedAfterOneFailure() throws Exception {
    e.store.prefs().edit().putInt("runMode", 1).putBoolean(VmEngine.RKP_PREF, true).commit();
    kernel(UP + "case \"$*\" in *vm.rkp=0*) exit 3;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 2 && e.booted());
    assertTrue(boots()[0].contains("vm.rkp=0") && !boots()[1].contains("vm.rkp"));
    assertTrue(e.extras.note(), e.extras.note().contains("「" + VmEngine.RKP_TITLE + "」头一次带着就没开好"));
  }

  /** 升级以后头一次带上、没开到桌面：马上不带它们再开一次，说清楚是哪几样，别的加速不跟着记；用户再动一次开关才重新试 */
  @Test public void theFirstFailureDropsTheSwitches() throws Exception {
    three(true);
    e.boost.set(1);
    kernel(UP + "case \"$*\" in *um_bpf_jit*) exit 3;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 2 && e.booted());
    assertEquals(3, with(boots()[0]));
    assertEquals(boots()[1], 0, with(boots()[1]));
    assertTrue(boots()[1], boots()[1].contains("cohost_pin=1"));
    String say = "厂商系统带着「" + PhoneVsync.TITLE + "」、「" + RunMode.JIT_TITLE + "」、「" + GuestDefaults.BATTERY_TITLE + "」头一次带着就没开好";
    assertTrue(e.extras.note(), e.extras.note().contains(say) && e.extras.note().contains("原版系统照旧"));
    e.shutdown();
    off();
    assertTrue(e.digestNow(c), e.digestNow(c).contains(MakerExtras.TAG + say));
    assertEquals("用户的开关不动", "1", e.store.prefs().getString(RunMode.JIT_PREF, ""));
    assertEquals(0, e.store.prefs().getInt("makerBoostBad", 0));
    e.start(c);
    until("以后也不带", () -> boots().length == 3 && e.booted());
    assertEquals(0, with(boots()[2]));
    e.shutdown();
    off();
    e.extras.forget();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertEquals("重新试：还不行又放下，再开的那次也没开成，照平常的规矩停下", 2, boots().length);
    assertTrue(with(boots()[0]) == 3 && with(boots()[1]) == 0);
    assertEquals("这次才轮到别的", 1, e.store.prefs().getInt("makerBoostBad", 0));
  }

  /** 诊断摘要里最近一次开机的「这次带没带」 */
  private String carried() {
    String d = e.digestNow(c);
    int at = d.indexOf(Carried.TAG);
    assertTrue(d, at >= 0);
    return d.substring(at + Carried.TAG.length(), d.indexOf('\n', at));
  }

  /** 升级以后头一次带上，没死但反复崩：App 自己重启它，不带它们再开，不用等用户来关 */
  @Test public void stuckWithTheSwitchesRestartsByItself() throws Exception {
    three(true);
    kernel(UP + "case \"$*\" in *um_bpf_jit*) " + LOOP + SIT + "exit 0;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("自己重启，不带它们就到了", () -> boots().length == 2 && e.booted());
    assertTrue(with(boots()[0]) == 3 && with(boots()[1]) == 0);
    assertFalse(e.extras.allowed());
    assertTrue(carried(), carried().contains("（上次带着没开好，厂商系统先不带）"));
    assertEquals("别的加速不跟着记", 0, e.store.prefs().getInt("makerBoostBad", 0));
  }

  /** 也没崩，就停在那儿：十分钟、又三分钟没动静才重启；带着到过桌面的不替用户动 */
  @Test public void frozenWithTheSwitches() throws Exception {
    three(true);
    kernel(UP + "case \"$*\" in *um_bpf_jit*) " + SIT + "exit 0;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("起来了", () -> boots().length == 1 && e.stage >= 1);
    pass(CohostGuard.SLOW_MS - 60_000);
    assertEquals(1, boots().length);
    pass(60_000 + SelinuxMode.STILL_MS + 10_000);
    until("不带它们就到了", () -> boots().length == 2 && e.booted());
    assertEquals(0, with(boots()[1]));
    e.shutdown();
    off();
    e.extras.forget();
    kernel(UP + "[ $n = 1 ] || { " + SIT + "exit 0; }; fine; " + DESK + SIT);
    e.start(c);
    until("到桌面", () -> e.booted());
    e.shutdown();
    off();
    e.start(c);
    until("起来了", () -> boots().length == 2 && e.stage >= 1);
    pass(CohostGuard.SLOW_MS + SelinuxMode.STILL_MS + 40_000);
    assertTrue("留给用户定", boots().length == 2 && e.running() && !e.booted());
  }

  /** 带着到过桌面的：碰巧失败一次不算，照平常停下；连着两次才放下。App 整个没了也数 */
  @Test public void provenSwitchesNeedTwoFailures() throws Exception {
    three(true);
    kernel(UP + "[ $n = 1 ] || exit 3; fine; " + DESK + SIT);
    e.start(c);
    until("到桌面", () -> e.booted());
    e.shutdown();
    off();
    e.start(c);
    off();
    assertEquals("不自动再开", 2, boots().length);
    assertTrue(e.extras.allowed());
    e.start(c);
    off();
    assertEquals("第二次：不带它们再开一次", 4, boots().length);
    assertTrue(with(boots()[2]) == 3 && with(boots()[3]) == 0);
    // 到过桌面以后 App 没了一次：接着数
    e.extras.forget();
    e.store.prefs().edit().putInt("makerExtrasBooting", 7).putBoolean("makerExtrasFirst", false).commit();
    open();
    assertTrue(e.extras.allowed());
    e.store.prefs().edit().putInt("makerExtrasBooting", 7).commit();
    open();
    assertFalse(e.extras.allowed());
    e.extras.forget();
    e.store.prefs().edit().putInt("makerExtrasBooting", 7).putBoolean("makerExtrasFirst", true).commit();
    open();
    assertFalse("没到过桌面的，一次就算", e.extras.allowed());
  }

  /** 渲染器的开关在厂商系统的路上也真的设上了：自己试的、平常开的，关了也关得掉。原版的在 RefreshEngineTest */
  @Test public void theRendererIsToldNotToWaitForTheGpu() throws Exception {
    kernel(UP + "fine; " + DESK + SIT);
    trial();
    until("到桌面", () -> boots().length == 1 && e.booted());
    assertTrue(VmGfx.testEnv, VmGfx.testEnv.contains("VMGFX_POST_ASYNC=1") && VmGfx.testEnv.contains("VMGFX_DIRECT=1"));
    e.shutdown();
    off();
    assertTrue("另外两个渲染器的开关默认开", VmGfx.pickFour && VmGfx.binFmtZero);
    e.store.prefs().edit().putBoolean(VmGfx.POST_ASYNC_PREF, false).putBoolean(VmGfx.DIRECT_PREF, false).putBoolean("pickFour", false).putBoolean("binFmtZero", false).commit();
    open();
    assertFalse(VmGfx.pickFour || VmGfx.binFmtZero);
    VmGfx.testEnv = null;
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertTrue(VmGfx.testEnv, VmGfx.testEnv.contains("VMGFX_POST_ASYNC=0") && VmGfx.testEnv.contains("VMGFX_DIRECT=0"));
  }

  /** 「合成多留一个周期」：厂商系统平常开机也真的带上，自己试的那几次不带 */
  @Test public void theCompositorGetsMoreTimeOnAMakerSystem() throws Exception {
    RefreshShadow.modes(60, 90, 120.00001f);
    e.store.prefs().edit().putBoolean(SfTiming.PREF, true).putInt("runMode", 1).commit();
    kernel(UP + "fine; " + DESK + SIT);
    trial();
    until("到桌面", () -> boots().length == 1 && e.booted());
    assertFalse(boots()[0], boots()[0].contains("vm.sf."));
    e.shutdown();
    off();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertTrue(boots()[0], (boots()[0] + " ").contains(" vm.sf.depth=8333333 "));
    e.store.prefs().edit().putInt("runMode", 0).commit();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertFalse("安全模式不带", boots()[0].contains("vm.sf."));
    // 写错会让合成服务起不来：头一次没开成就放下它，马上再开一次；用户再动开关才重新试
    e.extras.forget();
    e.store.prefs().edit().putInt("runMode", 1).commit();
    kernel(UP + "case \"$*\" in *vm.sf.depth*) exit 3;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 2 && e.booted());
    assertTrue(boots()[0].contains(" vm.sf.depth=") && !boots()[1].contains("vm.sf."));
    assertTrue(e.extras.note(), e.extras.note().contains("「" + SfTiming.TITLE + "」头一次带着就没开好"));
    assertTrue(carried(), carried().contains(SfTiming.TITLE) && carried().contains("上次带着没开好，厂商系统先不带"));
  }

  /** 「不带写死的停用名单」只管自己试的那几次：平常开机照样停掉，不然电池调度会一直崩、一直被拉起来 */
  @Test public void theBuiltInStopsStayOnInDailyUse() throws Exception {
    e.store.prefs().edit().putBoolean(VmEngine.NO_STOPS_PREF, true).commit();
    kernel(UP + "fine; " + DESK + SIT);
    trial();
    until("到桌面", () -> boots().length == 1 && e.booted());
    assertFalse("自己试的这次不带", builtIn(1));
    e.shutdown();
    off();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertTrue("平常开机要带", builtIn(1));
    assertFalse(log(), log().contains(VmEngine.NO_STOPS_TITLE));
  }

  private boolean builtIn(int boot) throws Exception {
    return new String(Files.readAllBytes(new File(lib, "rd" + boot).toPath()), StandardCharsets.ISO_8859_1).contains("com.vm.components.xml <config><component-override package=\"com.oplus.battery\">");
  }

  /** 怎么试都不行：说清楚停在哪、最后一句，开机次数不超过上限，记成没开成 */
  @Test public void givesUpAndSaysWhy() throws Exception {
    kernel(UP + "crash; exit 3");
    trial();
    off();
    assertEquals("01", stopped());
    assertEquals(RomAdapt.Run.FAILED, view().state);
    assertEquals("[stop " + DEMO + " NO]", effects());
    assertEquals(VmEngine.ERR, e.level);
    assertTrue(e.status, e.status.startsWith("开机失败：没开到桌面，停在「") && e.status.contains("能自己改的都试过了"));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("==自动恢复=="));
    assertNull("没用过，还可以重来", e.trialCannot(c));
  }

  /** 第一次到了桌面，第二次正开着时停下：没有用过，还可以重新试，页面上也不说没开起来 */
  @Test public void stoppedAfterTheDesktopCanStartOver() throws Exception {
    kernel(UP + "crash; " + DESK + SIT);
    trial();
    until("第一次到桌面", () -> boots().length == 1 && e.booted());
    pass(130_000);
    until("第二次到桌面", () -> boots().length == 2 && e.booted());
    e.trialStop(c);
    off();
    assertEquals(RomAdapt.Run.PAUSED, view().state);
    assertEquals("你停的，没有试完。到过桌面", view().result);
    assertTrue(view().mine);
    assertNull(e.trialCannot(c));
    e.start(c);
    until("平常开", () -> boots().length == 3 && e.booted());
    assertNotNull("平常开过就是用户的了", e.trialCannot(c));
  }

  /** 日志没收到：到了桌面也不说能用了 */
  @Test public void noLogIsNotGood() throws Exception {
    kernel(UP + DESK + SIT);
    trial();
    until("到桌面", () -> boots().length == 1 && e.booted());
    pass(330_000);
    until("看完", () -> view().state != RomAdapt.Run.RUNNING);
    assertEquals(RomAdapt.Run.USABLE, view().state);
    assertEquals("能开到桌面，没收到系统日志，看不出有没有东西反复崩", view().result);
  }

  /** 开机途中空间不够了、或者以前到过桌面而最后一次没到：没有试完、能开到桌面，都不能说成没开起来 */
  @Test public void stoppingHalfWayIsNotAFailedBoot() throws Exception {
    kernel(UP + "crash; " + SIT);
    trial();
    until("开着", () -> boots().length == 1 && e.hasConsole());
    StoreFixture.space(1L << 29);
    pass(5000);
    off();
    StoreFixture.space(100L << 30);
    assertEquals(RomAdapt.Run.PAUSED, view().state);
    assertEquals(VmEngine.IDLE, e.level);
    assertEquals("自己试：手机只剩不到 1 GB，没有试完", e.status);
    assertFalse("不算上一次没开成", VmFactsKt.lastBootFailed(c));
    assertFalse("日志照留", VmFactsKt.failedHistory(c).isEmpty());

    kernel(UP + "crash; if [ $n = 1 ]; then " + DESK + SIT + " fi; exit 3");
    trial();
    until("第一次到桌面", () -> boots().length == 1 && e.booted());
    pass(130_000);
    off();
    assertEquals(2, boots().length);
    assertEquals(RomAdapt.Run.USABLE, view().state);
    assertEquals(VmEngine.IDLE, e.level);
    assertTrue(e.status, e.status.startsWith("自己试：能开到桌面。最后试的那一样没有好处"));
    assertFalse(VmFactsKt.lastBootFailed(c));
    assertNull(e.trialCannot(c));
  }

  /** 导出再导入：试出来的、用户关掉的都在，新的一台不能再自动试；别的系统、旧备份没有这一项 */
  @Test public void aBackupKeepsWhatWorks() throws Exception {
    kernel(UP + "if [ $n = 1 ]; then crash; exit 3; fi; fine; " + DESK + SIT);
    trial();
    until("第二次到桌面", () -> boots().length == 2 && e.booted());
    pass(330_000);
    until("看满五分钟", () -> view().state == RomAdapt.Run.GOOD);
    e.shutdown();
    off();
    StoreFixture.img(c.userdata(), 7, false);
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    VmBackup.write(e.store, c, null, o, null);
    VmConfig n = e.store.importBackup(new java.io.ByteArrayInputStream(o.toByteArray()), null);
    VmEngine.TrialView v = e.trialView(n);
    assertEquals("stop " + DEMO + " ON", v.rows.get(0).id + " " + v.rows.get(0).state);
    assertNotNull(e.trialCannot(n));
    assertFalse(e.trialAsk(n));
    kernel(UP + "exit 3");
    e.start(n);
    off();
    assertEquals("1", stopped());
    assertTrue(new File(c.dir, RomAdapt.FILE).delete());
    o.reset();
    VmBackup.write(e.store, c, null, o, null);
    n = e.store.importBackup(new java.io.ByteArrayInputStream(o.toByteArray()), null);
    assertFalse(new File(n.dir, RomAdapt.FILE).exists());
  }

  /** 卡住不动、反复退出：不用等用户，也不说「可以关机了」，停掉再开 */
  @Test public void stuckAndLooping() throws Exception {
    kernel(UP + "if [ $n = 1 ]; then crash; else crash; " + LOOP + " fi; " + SIT);
    trial();
    until("开着", () -> boots().length == 1 && e.hasConsole());
    pass(120_000);
    assertEquals("还没到四分钟", 1, boots().length);
    for (int i = 0; i < 12 && boots().length == 1; i++) pass(20_000);
    until("第二次", () -> boots().length == 2);
    until("看出在反复退出", () -> {
      pass(5000);
      return !e.busy && !e.running();
    });
    assertEquals("01", stopped());
    assertEquals(RomAdapt.Run.FAILED, view().state);
    assertFalse(log(), log().contains("可以关机了"));
  }

  // ---- 凑在一起：一次只怪一个 ----

  /** SELinux 严格没开成：先退回宽容，这次不算数，也没怪那个服务；之后才轮到它 */
  @Test public void strictFirstThenTheComponent() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    kernel(UP + "crash; " + STRICT + "exit 3");
    trial();
    off();
    String[] b = boots();
    assertEquals(3, b.length);
    assertTrue(b[0].contains("vm.selinux=strict") && !b[1].contains("vm.selinux") && !b[2].contains("vm.selinux"));
    assertEquals("严格的那次不停任何组件", "001", stopped());
    assertEquals(2, view().tries);
    assertEquals(3, view().starts);
    assertNotNull(e.selinuxRecord(c));
  }

  /** 新加速、压缩内存、随时归还都开着：自己试的几次一个都不带，失败多少次也不会把它们关掉；平常开机照带 */
  @Test public void theBoostIsNeitherUsedNorBlamed() throws Exception {
    e.setRunMode(1);
    e.boost.set(5);
    e.setAccel(true, java.util.Arrays.asList("accelSvc", "tlbBatch"));
    kernel(UP + "crash; exit 3");
    trial();
    off();
    assertEquals(2, boots().length);
    for (String s : boots()) {
      for (String a : new String[] {"cohost_pin", "um_mem_flow", "zram", "cohost_svc", "um_tlb_batch"}) assertFalse(a + "：" + s, s.contains(a));
      assertTrue("平常就带的照带", s.contains("cohost=all") && java.util.Arrays.asList(s.split(" ")).containsAll(RunMode.TUNE_ARGS));
    }
    assertEquals(5, e.boost.level());
    assertNull(e.guardNote());
    // 平常开机没开成两次：怪新加速，不怪自己试学到的
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertTrue(boots()[0], boots()[0].contains("cohost_pin=1") && boots()[0].contains("um_tlb_batch=1"));
    assertEquals("平常开机没开成就停下", 1, boots().length);
    e.start(c);
    off();
    assertTrue(e.boost.level() < 5);
  }

  /** 系统文件直接映射：自己试的时候不带、不怪，两次开机之间也不在后台做；平常开机没开成两次先怪它，它关了才轮到新加速 */
  @Test public void theMappedFilesWaitAndAreBlamedFirst() throws Exception {
    e.setRunMode(1);
    e.boost.set(2);
    for (com.xycs.vmbench.rom.DirectBuild.Disk d : e.direct.target(c).disks)
      try (java.io.InputStream i = new org.tukaani.xz.XZInputStream(getClass().getResourceAsStream("/rom/" + (d.name.equals("system") ? "direct-system.img.xz" : "erofs.img.xz")))) {
        Files.copy(i, d.file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
    File dir = new File(e.store.gsiRoot, c.gsiId()), facts = new File(dir, "ROM");  // 分区的大小要和导入时记的一样
    Files.write(facts.toPath(), new String(Files.readAllBytes(facts.toPath()), StandardCharsets.UTF_8).replace("system 1 ", "system " + new File(dir, "system.img").length() + " ").getBytes(StandardCharsets.UTF_8));
    e.direct.restMs = 0;  // 关了机要歇两分钟，这里不等
    e.direct.setMode(1);
    until("做好", () -> !e.direct.active());
    assertTrue(e.direct.status(), e.direct.status().startsWith("准备好了，占 "));
    kernel(UP + "crash; exit 3");
    VmService.visible = false;
    trial();
    until("第一次停了，等着", () -> e.status.contains("App 在后台，回来以后接着试"));
    com.xycs.vmbench.rom.DirectStore.delete(dir);
    e.busy = false;  // 就算别处没拦住
    e.direct.poke();
    assertFalse("两次开机之间不做", e.direct.active());
    e.busy = true;
    assertTrue(e.direct.status(), e.direct.status().contains("等自己试完再做"));
    VmService.visible = true;
    pass(5000);
    off();
    for (String s : boots()) assertFalse(s, s.contains("um_direct"));
    assertTrue(log(), log().contains(RunMode.DIRECT_TITLE + "：开着，这次没用上：自己试的这几次不带还在试的加速"));
    assertEquals(1, e.direct.mode());
    until("试完了补上", () -> !e.direct.active() && new File(dir, com.xycs.vmbench.rom.DirectStore.FILE).exists());

    kernel(UP + "exit 3");
    for (int i = 0; i < 4; i++) {
      e.start(c);
      off();
      until("查完", () -> !e.direct.active());
      assertEquals(i + "：" + e.direct.status(), i < 1 ? 1 : 0, e.direct.mode());
      assertEquals(i + "", i < 3 ? 2 : 0, e.boost.level());
    }
    String[] b = boots();
    assertEquals("厂商系统没开成就停下，不自动再开", 4, b.length);
    for (int i = 0; i < 4; i++) {
      assertEquals(b[i], i < 2, b[i].contains(" um_direct=1 "));
      assertTrue(b[i], b[i].contains(" cohost_pin=1 "));
    }
    assertTrue(e.direct.status(), e.direct.status().contains("「只映射数据」连着 2 次没开好（这次没开到桌面），自动关掉了"));
    assertTrue("以后每次开机都说一声", log().contains(RunMode.DIRECT_TITLE + "：关着，「只映射数据」连着 2 次没开好"));
  }

  /** 严格 + 新加速 + 手机杀 + 系统自己重启 + 反复崩，全凑在一起：开机次数有上限，最后一定停下 */
  @Test public void allTogetherStillStops() throws Exception {
    e.setRunMode(1);
    e.boost.set(3);
    e.setSelinux(c, SelinuxMode.STRICT);
    kernel(UP + "crash; " + STRICT + "case $n in 2) kill -9 $$;; 3) echo \"init: Received sys.powerctl='reboot' from pid: 1 (/system/bin/reboot)\"; echo \"init: Got shutdown_command 'reboot,' Calling HandlePowerctlMessage()\"; exit 99;; esac; exit 3");
    trial();
    off();
    int n = boots().length;
    assertTrue("开了 " + n + " 次", n >= 4 && n <= com.xycs.vmbench.rom.RomTrial.STARTS);
    assertEquals(n, view().starts);
    assertTrue(view().tries <= 3);
    assertTrue(view().state != RomAdapt.Run.RUNNING);
    assertEquals(3, e.boost.level());
    Thread.sleep(200);
    pass(60_000);
    assertEquals("停下以后不会自己再开", n, boots().length);
  }

  /** 模拟的 Wi-Fi：自己试的几次不带、不怪，也不会用掉「下次先不带」；平常开机没开成先怪它，只去掉它再开一次，学到的改动和新加速都不动 */
  @Test public void theFakeWifiIsLeftOutAndBlamedFirstAfterwards() throws Exception {
    File net = new File(lib, "libvmnet.so");
    Files.write(net.toPath(), ("#!/bin/sh\n: >\"$1\"\nexec cat >/dev/null\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(net.setExecutable(true));
    c.net = true;
    c.save();
    e.store.editWifi(c, w -> { w.mode = WifiSet.ON; w.skip = true; });
    e.setRunMode(1);
    e.boost.set(2);
    kernel(UP + "crash; exit 3");
    trial();
    off();
    for (String s : boots()) assertFalse(s, s.contains("wifi=1"));
    assertTrue(e.store.wifi(c).skip);
    e.store.editWifi(c, WifiSet::again);
    String learnt = effects();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertEquals("只多开一次", 2, boots().length);
    assertTrue(boots()[0], boots()[0].contains(",wifi=1") && boots()[0].contains(" cohost_pin=1 "));
    assertTrue(boots()[1], !boots()[1].contains("wifi=1") && boots()[1].contains(" cohost_pin=1 "));
    assertEquals(learnt, effects());
    assertEquals("只有不带 Wi-Fi 的那次算", 2, e.boost.level());
    assertTrue(e.store.wifi(c).skip);
    assertEquals(0, e.store.wifi(c).fails);
  }

  /** 到了桌面、Wi-Fi 还没连上时内核出错停了：一次只怪一个，先是 Wi-Fi，新加速不记；换成以太网还这样才轮到新加速 */
  @Test public void aCrashWhileWifiIsConnectingCountsOnce() throws Exception {
    File net = new File(lib, "libvmnet.so");
    Files.write(net.toPath(), ("#!/bin/sh\n: >\"$1\"\nexec cat >/dev/null\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(net.setExecutable(true));
    c.net = true;
    c.save();
    e.store.editWifi(c, w -> w.mode = WifiSet.ON);
    e.setRunMode(1);
    e.boost.set(2);
    for (int i = 1; i <= 3; i++) {
      kernel(UP + DESK + "sleep 1; exit 3");
      e.start(c);
      off();
      assertEquals(i + "", i < 3, boots()[0].contains(",wifi=1"));
      assertEquals(i + "", Math.min(i, 2), e.store.wifi(c).fails);
      assertEquals(i + "：新加速", i < 3 ? 0 : 1, e.store.prefs().getInt("makerBoostBad", 0));
    }
  }

  /** 系统一直自己要重启：到上限为止 */
  @Test public void aRomThatKeepsRebooting() throws Exception {
    kernel(UP + "echo \"init: Received sys.powerctl='reboot' from pid: 1 (/system/bin/reboot)\"; echo \"init: Got shutdown_command 'reboot,' Calling HandlePowerctlMessage()\"; exit 99");
    trial();
    off();
    assertEquals(com.xycs.vmbench.rom.RomTrial.STARTS, boots().length);
    assertEquals(0, view().tries);
    assertEquals(RomAdapt.Run.PAUSED, view().state);
  }

  /** 手机连着杀两次：停下，不怪系统 */
  @Test public void killedByThePhone() throws Exception {
    kernel(UP + "crash; [ $n = 1 ] && exit 3; exit 137");
    trial();
    off();
    assertEquals("011", stopped());
    assertEquals(RomAdapt.Run.PAUSED, view().state);
    assertTrue(view().result, view().result.contains("腾出内存"));
    assertEquals("[stop " + DEMO + " HINT]", effects());
  }

  /** 用户按停止：马上停，不再开，不算哪个的错；点重启也是结束这一轮，按平常的样子开 */
  @Test public void theUserStopsOrRestarts() throws Exception {
    kernel(UP + "crash; [ $n = 1 ] && exit 3; " + SIT);
    trial();
    until("第二次", () -> boots().length == 2 && e.hasConsole() && e.stage > 0);
    e.trialStop(c);
    off();
    pass(60_000);
    assertEquals(2, boots().length);
    assertEquals(RomAdapt.Run.PAUSED, view().state);
    assertEquals("[stop " + DEMO + " HINT]", effects());
    assertTrue(view().result, view().result.startsWith("你停的"));

    kernel(UP + "if [ $n = 1 ]; then " + SIT + " fi; exit 3");
    trial();
    until("开着", () -> boots().length == 1 && e.hasConsole() && e.stage > 0);
    e.restart();
    off();
    assertEquals("重启的那次没有开成，就停了", 2, boots().length);
    assertTrue(view().result, view().result.startsWith("你点了重启"));
    assertNotNull("平常开过了，不能再自动试", e.trialCannot(c));
  }

  /** App 不在前台、手机太热：两次开机之间等着，不接着开；一直这样就停下 */
  @Test public void waitsForTheForeground() throws Exception {
    kernel(UP + "crash; exit 3");
    VmService.visible = false;
    trial();
    until("第一次停了，等着", () -> e.status.contains("App 在后台，回来以后接着试"));
    pass(60_000);
    assertEquals(1, boots().length);
    assertTrue(e.retrying() && e.busy);
    VmService.visible = true;
    pass(5000);
    until("接着开", () -> boots().length == 2);
    off();

    kernel(UP + "crash; exit 3");
    VmService.visible = false;
    trial();
    until("第一次停了，等着", () -> e.status.contains("App 在后台，回来以后接着试"));
    pass(11 * 60_000);
    off();
    assertEquals(1, boots().length);
    assertEquals(RomAdapt.Run.PAUSED, view().state);
    assertFalse("没试完，不是没开起来", VmFactsKt.lastBootFailed(c));
  }

  /** 试到一半 App 没了：打开以后只剩能用的，不自动接着试；已经有数据的那台不能自动试 */
  @Test public void afterTheAppIsKilled() throws Exception {
    kernel(UP + "crash; [ $n = 1 ] && exit 3; " + SIT);
    trial();
    until("第二次", () -> boots().length == 2 && e.hasConsole());
    String mid = new String(StoreFixture.all(new File(c.dir, RomAdapt.FILE)), StandardCharsets.UTF_8);
    assertTrue("先存好再开", mid.contains("TRYING"));
    e.forceStop();
    off();
    StoreFixture.put(new File(c.dir, RomAdapt.FILE), mid.getBytes(StandardCharsets.UTF_8));
    open();
    assertEquals(RomAdapt.Run.PAUSED, view().state);
    assertEquals("[stop " + DEMO + " HINT]", effects());
    assertFalse(e.busy);
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertEquals("0", stopped());
  }

  /** 存不进去就不试；空间不够不开始 */
  @Test public void noRoomNoTrial() throws Exception {
    kernel(UP + "exit 3");
    StoreFixture.space(2L << 30);
    assertTrue(e.trialStart(c), e.trialStart(c).contains("手机空间不够"));
    StoreFixture.space(100L << 30);
    assertTrue(new File(c.dir, RomAdapt.FILE + ".tmp").mkdirs());
    assertEquals("手机存不进去，没有开始", e.trialStart(c));
    assertFalse(e.busy);
    assertEquals(0, boots().length);
  }

  // ---- 已经在用的那台 ----

  @Test public void onlySuggestsWhenInUse() throws Exception {
    StoreFixture.img(c.userdata(), 7, false);
    byte[] data = StoreFixture.all(c.userdata());
    assertFalse(e.trialAsk(c));
    assertNotNull(e.trialStart(c));
    kernel(UP + "crash; exit 3");
    e.start(c);
    off();
    assertEquals("0", stopped());
    assertEquals("[stop " + DEMO + " HINT]", effects());
    assertTrue(view().rows.get(0).why, view().rows.get(0).why.contains("一起来就崩，这次 2 回"));
    assertNull(e.adaptSwitch(c, view().rows.get(0).id, true));
    e.start(c);
    off();
    assertEquals("用户打开了才带", "01", stopped());
    org.junit.Assert.assertArrayEquals(data, StoreFixture.all(c.userdata()));
    // 复制一台：带着；恢复出厂：改动还在，可以重新自己试
    VmConfig n = e.store.cloneVm(c, "复制的", null);
    assertEquals(RomAdapt.State.ON, e.trialView(n).rows.get(0).state);
    assertNotNull(e.trialCannot(n));
    e.store.factoryReset(c);
    assertEquals(RomAdapt.State.ON, view().rows.get(0).state);
    assertNull(e.trialCannot(c));
    // 换成别的系统：不带，也不显示
    c.system = VmConfig.STOCK;
    assertNull(view());
    assertNotNull(e.trialCannot(c));
  }

  // ---- 到桌面以后看着反复崩的（CrashWatch） ----

  /** 虚拟机里的命令真的跑（pm、cmd 是假的，记在 lib/pm）；开始看的那一行到了，就写一份崩了 $1 回的日志 */
  private String guest(int crashes) throws Exception {
    File bin = new File(lib, "bin");
    bin.mkdirs();
    StringBuilder log = new StringBuilder(l(1, 485, "I boot_progress_start: 5481"));
    for (int i = 0; i < crashes; i++) {
      int pid = 1297 + i;
      log.append(l(2 + i, 845, "I am_proc_start: [0," + pid + ",1000,com.oplus.demo,service,{" + DEMO.replace(' ', '/') + "}]"))
          .append(l(2 + i, pid, "E AndroidRuntime: FATAL EXCEPTION: main")).append(l(2 + i, pid, "E AndroidRuntime: Process: com.oplus.demo, PID: " + pid))
          .append(l(2 + i, pid, "E AndroidRuntime: java.lang.RuntimeException: Unable to create service " + DEMO.split(" ")[1] + ": java.lang.IllegalStateException: x"))
          .append(l(2 + i, 845, "I am_crash: [" + pid + ",0,com.oplus.demo,1,java.lang.IllegalStateException,x,A,3,0]"));
    }
    Files.write(new File(lib, "loop.txt").toPath(), log.toString().getBytes(StandardCharsets.UTF_8));
    String[][] fake = {{"pm", "echo \"$*\" >>" + lib + "/pm; case $1 in disable) echo 'Component {x} new state: disabled';; default-state) echo 'Component {x} new state: default';; esac"},
        {"cmd", "echo com.android.launcher/.Launcher"}, {"settings", "echo com.ime/.Ime"}};
    for (String[] x : fake) {
      File f = new File(bin, x[0]);
      Files.write(f.toPath(), ("#!/bin/sh\n" + x[1] + "\n").getBytes(StandardCharsets.UTF_8));
      assertTrue(f.setExecutable(true));
    }
    new File(lib, "pm").delete();
    e.guest.startTimeoutMs = 5000;
    String share = e.shareDir().getPath();
    return "while read -r x; do echo \"$x\" >>" + lib + "/typed; case \"$x\" in *'reboot -p'*) echo 'reboot: Power down'; exit 0;; *'su 0 reboot'*) exit 99;; "
        + "*.crashwatch*) cp " + lib + "/loop.txt " + share + "/.guard/crash.txt;; "
        + "*/go.sh*) i=${x##*.run/}; PATH=" + bin + ":$PATH sh " + share + "/.run/${i%%/*}/go.sh & ;; esac; done; ";
  }

  private String pm() throws Exception {
    File f = new File(lib, "pm");
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
  }

  private String typed() throws Exception {
    File f = new File(lib, "typed");
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
  }

  private void inUse() throws Exception {
    StoreFixture.img(c.userdata(), 7, false);
  }

  /** 已经在用的那台：反复崩的当场停、记下来，下次开机的清单里就不启动它，/data 里的清回默认；用户能放回去 */
  @Test public void aLoopIsStoppedWhileRunning() throws Exception {
    inUse();
    kernel(UP + "fine; " + DESK + guest(5));
    e.start(c);
    until("到桌面", () -> e.booted());
    until("停了它", () -> {
      pass(5000);
      return pm().contains("pm") || pm().contains("disable");
    });
    assertTrue(pm(), pm().contains("disable --user 0 " + DEMO.replace(' ', '/')));
    until("记下来", () -> effects().equals("[stop " + DEMO + " ON]"));
    assertTrue(view().rows.get(0).auto);
    until("写进摘要", () -> e.digestNow(c).contains("停了 com.oplus.demo 的 DemoService：5 分钟里崩了 5 回"));
    e.shutdown();
    off();
    assertFalse("共享目录里不留", new File(e.shareDir(), CrashWatch.DIR).exists());
    kernel(UP + "fine; " + DESK + guest(0));
    e.start(c);
    until("第二次到桌面", () -> boots().length == 1 && e.booted());
    assertEquals("1", stopped());
    until("清回默认", () -> {
      pass(5000);
      return pm().contains("default-state --user 0 " + DEMO.replace(' ', '/'));
    });
    assertFalse(pm(), pm().contains("disable"));
    until("记下清过了", () -> e.adaptOf(c).live().isEmpty());  // 命令写下来的时候结果还在路上，这时去拨开关就用不着再清一次
    new File(lib, "pm").delete();
    assertNull(e.adaptSwitch(c, view().rows.get(0).id, false));
    until("开着也马上放", () -> pm().contains("default-state"));
    e.shutdown();
    off();
    e.start(c);
    until("第三次到桌面", () -> boots().length == 2 && e.booted());
    assertEquals("10", stopped());
  }

  /** 停着它从头开没到桌面：放回去，再开的那次就不带它；之后不再自动停 */
  @Test public void aStopThatBreaksTheBootIsPutBack() throws Exception {
    inUse();
    kernel(UP + "fine; " + DESK + guest(5));
    e.start(c);
    until("停了它", () -> {
      pass(5000);
      return pm().contains("disable") && effects().contains(" ON]");
    });
    e.shutdown();
    off();
    kernel(UP + "case $n in 1) exit 3;; esac; fine; " + DESK + guest(5));
    e.start(c);
    until("放回去", () -> effects().equals("[stop " + DEMO + " NO]"));
    off();
    assertTrue(e.status, e.status.contains("停了 1 个反复崩的以后没开到桌面，已经放回去"));
    e.start(c);
    until("再开", () -> boots().length == 2 && e.booted());
    assertEquals("10", stopped());
    for (int i = 0; i < 12; i++) pass(5000);
    assertFalse(pm(), pm().contains("disable"));
    assertEquals("[stop " + DEMO + " NO]", effects());
  }

  /** 关掉开关：什么也不收、不停 */
  @Test public void theSwitchTurnsTheWatchOff() throws Exception {
    inUse();
    e.store.prefs().edit().putBoolean(CrashWatch.PREF, false).commit();
    kernel(UP + "fine; " + DESK + guest(5));
    e.start(c);
    until("到桌面", () -> e.booted());
    pass(60_000);
    assertFalse(typed().contains(".crashwatch"));
    assertEquals("", pm().replaceAll("(?m)^list packages.*\n", ""));
    assertFalse(e.digestNow(c).contains("==反复崩=="));
  }

  /** 我们自己的诊断：厂商系统晚 35 秒，关掉开关照旧。推后了谁、多久写进日志 */
  @Test public void ourOwnDiagnosisWaits() throws Exception {
    inUse();
    for (boolean on : new boolean[] {true, false}) {
      e.store.prefs().edit().putBoolean(VmEngine.LATE_PREF, on).putBoolean(CrashWatch.PREF, false).putInt(SlideWatch.WAIT_PREF, 0).commit();
      new File(lib, "typed").delete();
      kernel(UP + "fine; " + DESK + guest(0));
      e.start(c);
      until("到桌面", () -> e.booted());
      pass(30_000);
      until("别的照常", () -> typed().contains("KSU_LOADED"));
      // 发出去了，假内核记下来还要一会儿（机器忙的时候赶不上）：钟停在这里等它，不往前走
      if (on) assertFalse(typed().contains("==自动诊断=="));
      else until("关掉开关：30 秒以内就做", () -> typed().contains("==自动诊断=="));
      until("诊断", () -> {  // 测试里的钟走得比真的快，头一次可能赶上 KernelSU 还没装完：第二次时补做
        pass(5000);
        return typed().contains("==自动诊断==");
      });
      e.shutdown();
      off();
      assertEquals(on, log().contains("自动诊断推后 35 秒"));
    }
  }

  /**
   * 原版 + 同址也推：内核早在开机头一秒就说了「cohost: policy all」，v173 以前就是被它清掉的，诊断照样在最忙时跑。
   * 不急的核对、找 KernelSU 管理器跟着推；内核说的不是 all、关了开关、测试用的开机都不推
   */
  @Test public void aStockSystemWaitsToo() throws Exception {
    c.system = VmConfig.STOCK;
    c.ident = new Identity();
    assertNull(c.ident.set(Identity.Field.SERIAL, "ABCDEF123456"));
    c.save();
    inUse();
    String[] how = {"推", "内核说别的", "关了开关", "实验室"};
    for (String h : how) {
      boolean on = h.equals(how[0]);
      e.store.prefs().edit().putInt("runMode", 1).putBoolean(VmEngine.LATE_PREF, !h.equals(how[2])).putBoolean(AppOpens.PREF, false).putInt(SlideWatch.WAIT_PREF, 0).commit();
      new File(lib, "typed").delete();
      kernel("echo 'cohost: policy " + (h.equals(how[1]) ? "android" : "all") + ", spawner tid 9'; " + UP + DESK + guest(0));
      if (h.equals(how[3])) e.startByLab(c);
      else e.start(c);
      until(h + "：到桌面", () -> e.booted());
      if (on) {
        pass(30_000);
        until("别的照常", () -> typed().contains("KSU_LOADED"));
        assertFalse(typed(), typed().contains("==自动诊断==") || typed().contains("KSU_MGR") || typed().contains("/go.sh"));
        assertTrue("界面不说没装", e.ksuManagerLate);
        assertFalse(log().contains("手机信息："));
      } else until(h + "：当场就做", () -> typed().contains("KSU_MGR"));
      until(h + "：做了", () -> {
        pass(5000);
        return typed().contains("==自动诊断==") && typed().contains("KSU_MGR") && !e.ksuManagerLate && log().contains("手机信息：");
      });
      e.shutdown();
      off();
      assertEquals(h, on, log().contains("自动诊断推后 35 秒"));
    }
  }

  /** 点开应用的账：到桌面以后加一批，满了又有人碰才再加，一共四批；事件日志碰过、停下来才读，最多十次 */
  @Test public void countsTheAppsThatAreOpened() throws Exception {
    c.system = VmConfig.STOCK;
    c.save();
    inUse();
    e.store.prefs().edit().putInt("runMode", 1).putInt(SlideWatch.WAIT_PREF, 0).commit();
    String g = guest(0);
    File bin = new File(lib, "bin"), knob = new File(lib, "knob"), ev = new File(lib, "events");
    Files.write(knob.toPath(), "0\n".getBytes(StandardCharsets.UTF_8));
    Files.write(ev.toPath(), ("12-28 03:42:46.633   742   784 I am_proc_start: [0,15425,10208,com.a,next-top-activity,{com.a/com.a.M}]\n"
        + "12-28 03:42:46.703   742  2510 I am_proc_bound: [0,15425,com.a]\n12-28 03:42:47.235   742   774 I wm_activity_launch_time: [0,7,com.a/.M,657]\n").getBytes(StandardCharsets.UTF_8));
    File lc = new File(bin, "logcat");
    Files.write(lc.toPath(), ("#!/bin/sh\ncase \"$*\" in *am_proc_bound*) echo \"$*\" >>" + lib + "/asked; cat " + ev + ";; esac\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(lc.setExecutable(true));
    AppOpens.Watch.knob = knob.getPath();
    try {
      kernel("echo 'cohost: policy all, x'; " + UP + DESK + g);
      e.start(c);
      until("到桌面", () -> e.booted());
      pass(50_000);
      assertEquals("自己的诊断做完以前不动", "0", text("knob"));
      until("加了第一批", () -> {
        pass(5000);
        return text("knob").equals("40");
      });
      for (int i = 0; i < 24; i++) pass(5000);
      assertFalse("没人碰就不读", new File(lib, "asked").exists());
      SlideWatch.up(e, null);
      until("碰过了", () -> {
        pass(5000);
        return new File(lib, "asked").exists() && log().contains(AppOpens.PREFIX + "com.a cold=1 ms=657 bind=70 pid=15425 at=03:42:47");
      });
      assertFalse(text("asked"), text("asked").contains("-T"));
      for (int i = 0; i < 24; i++) pass(5000);
      assertEquals("碰一次读一次", 1, text("asked").split("\n").length);
      for (int n = 2; n <= 14; n++) {
        SlideWatch.up(e, null);
        for (int i = 0; i < 66; i++) pass(5000);
      }
      String[] asked = text("asked").split("\n");
      assertEquals(10, asked.length);
      assertTrue(asked[1], asked[1].matches(".*-T [0-9-]{5} [0-9:]{8}\\.000 .*"));
      assertTrue("让着跑，记了账", log().contains(GuestShell.Bill.PREFIX + AppOpens.BILL + "，到桌面后 ") && typed().contains(GuestShell.GROUP));
      assertEquals("认过的不再记", 2, log().split(AppOpens.PREFIX, -1).length);
      assertTrue(e.digestNow(c), e.digestNow(c).contains("com.a：冷 1 次 657，起进程 70"));
      e.shutdown();
      off();
      // 安全模式里内核记不到，不去加；关了开关什么也不做
      for (int k = 0; k < 2; k++) {
        Files.write(knob.toPath(), "0\n".getBytes(StandardCharsets.UTF_8));
        new File(lib, "asked").delete();
        e.store.prefs().edit().putInt("runMode", k).putBoolean(AppOpens.PREF, k == 0).commit();
        kernel("echo 'cohost: policy all, x'; " + UP + DESK + guest(0));
        assertTrue(lc.exists());
        e.start(c);
        until("到桌面", () -> e.booted());
        pass(60_000);
        SlideWatch.up(e, null);
        for (int i = 0; i < 6; i++) pass(5000);
        boolean ask = k == 0;
        until("安全模式也读事件日志", () -> {
          pass(5000);
          return new File(lib, "asked").exists() == ask;
        });
        assertEquals("0", text("knob"));
        e.shutdown();
        off();
      }
    } finally {
      AppOpens.Watch.knob = AppOpens.Watch.KNOB;
    }
  }

  /** 在虚拟机里点了重启：startedAt 不变，但是另一次开机。「比一比」不能把两次的滑动加在一起 */
  @Test public void aRestartInsideIsAnotherBoot() throws Exception {
    c.system = VmConfig.STOCK;
    c.save();
    inUse();
    kernel(UP + DESK + "if [ -f " + lib + "/again ]; then " + SIT + "fi; while [ ! -f " + lib + "/again ]; do sleep 0.05; done; "
        + "echo \"init: Received sys.powerctl='reboot,userrequested' from pid: 900 (system_server)\"; exit 99");
    e.start(c);
    until("到桌面", () -> e.booted());
    Object first = e.thisBoot();
    long started = e.startedAt;
    assertTrue(new File(lib, "again").createNewFile());
    until("又到桌面", () -> e.booted() && e.thisBoot() != first && e.thisBoot() != null);
    assertEquals("所以不能拿它认", started, e.startedAt);
    e.shutdown();
    off();
  }

  private String text(String name) throws Exception {
    return new String(Files.readAllBytes(new File(lib, name).toPath()), StandardCharsets.UTF_8).trim();
  }

  /** 「应用优先用核」的四个参数：默认带，关掉就都不带；安全模式、自己试、自动恢复不带；厂商系统头一次没开成就放下，用户再动才重新试 */
  @Test public void theForegroundFirstArguments() throws Exception {
    String three = " vm.topshare=4096 um_wake_heavy=1 um_sched_clock=1 um_fifo_ui=1 ";
    kernel(UP + "exit 3");
    e.store.prefs().edit().putInt("runMode", 1).putBoolean("topShare", false).commit();
    inUse();
    e.start(c);
    off();
    assertFalse("关掉", boots()[0].contains("topshare") || boots()[0].contains("um_sched_clock"));
    assertTrue(carried(), carried().contains(VmEngine.TOP_SHARE_TITLE) && carried().contains("（开关没开）"));
    e.store.prefs().edit().remove("topShare").putInt("runMode", 0).commit();
    kernel(UP + "exit 3");
    e.start(c);
    off();
    assertFalse("安全模式不带", boots()[0].contains("topshare") || boots()[0].contains("um_sched_clock"));
    e.store.prefs().edit().putInt("runMode", 1).commit();
    kernel(UP + "case \"$*\" in *vm.topshare*) exit 3;; esac; fine; " + DESK + SIT);
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 2 && e.booted());
    assertTrue(boots()[0], (boots()[0] + " ").contains(three));
    assertFalse(boots()[1], boots()[1].contains("topshare") || boots()[1].contains("um_sched_clock"));
    assertTrue(e.extras.note(), e.extras.note().contains("「应用优先用核」头一次带着就没开好"));
    assertTrue(carried(), carried().contains("上次带着没开好，厂商系统先不带"));
    e.shutdown();
    off();
    // 原版也带；自动再开的那几次不带，自己写了的听他的
    c.system = VmConfig.STOCK;
    c.save();
    kernel(UP + "case \"$*\" in *vm.topshare*) exit 3;; esac; " + DESK + SIT);
    e.start(c);
    until("原版自动再开", () -> boots().length == 2 && e.booted());
    assertTrue(boots()[0], (boots()[0] + " ").contains(three));
    assertFalse(boots()[1], boots()[1].contains("topshare") || boots()[1].contains("um_sched_clock"));
    assertTrue(log(), log().contains("应用优先用核：这次在自动恢复，不带"));
    e.shutdown();
    off();
    e.store.prefs().edit().putString("extraArgs", "vm.topshare=2048 um_sched_clock=0").commit();
    kernel(DESK + SIT);
    e.start(c);
    until("到桌面", () -> e.booted());
    assertTrue(boots()[0], boots()[0].contains("vm.topshare=2048") && boots()[0].contains("um_sched_clock=0") && !boots()[0].contains("topshare=4096") && !boots()[0].contains("um_sched_clock=1"));
    assertTrue(e.bootSlide, e.bootSlide.endsWith("、应用优先用核 2048"));
  }
}
