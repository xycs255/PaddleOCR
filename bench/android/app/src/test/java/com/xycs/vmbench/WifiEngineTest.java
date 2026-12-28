package com.xycs.vmbench;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

/** 引擎这边：哪些机器带 Wi-Fi 开、参数长什么样、没开成怎么算；复制、备份、恢复出厂以后 Wi-Fi 是什么样。内核和网络程序是 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class WifiEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "wifilib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    script("libvmnet.so", ": >\"$1\"\necho 'level=info msg=DHCP：给了虚拟机地址 192.168.127.2'\nexec cat >>" + lib + "/stdin");
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = store.create("主力机");
    VmGfx.setForTest(0, "");
  }

  @After public void tearDown() {
    VmGfx.setForTest(null, null);
  }

  private void script(String name, String body) throws Exception {
    File f = new File(lib, name);
    Files.write(f.toPath(), ("#!/bin/sh\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private void kernelIs(String body) throws Exception {
    for (File f : lib.listFiles()) if (f.getName().matches("cmd.*|stdin|go")) assertTrue(f.delete());
    script("libumlandroid.so", "n=$(($(ls " + lib + " | grep -c '^cmd') + 1))\nfor a; do echo \"$a\"; done >" + lib + "/cmd$n\necho \"Kernel command line: $*\"\n" + body);
  }

  private List<String> cmd(int n) throws Exception {
    return new ArrayList<>(Arrays.asList(new String(Files.readAllBytes(new File(lib, "cmd" + n).toPath()), StandardCharsets.UTF_8).trim().split("\n")));
  }

  private String vec(int n) throws Exception {
    List<String> l = cmd(n);
    l.removeIf(s -> !s.startsWith("vec0:"));
    assertEquals(1, l.size());
    return l.get(0);
  }

  private void boot() throws Exception {
    e.start(c);
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private WifiSet disk() throws Exception {
    return VmConfig.load(c.dir).wifi;
  }

  /** 以前的虚拟机（config.json 里没有 wifi）、原版安卓 14：也用 Wi-Fi，名字第一次开机时生成并存下 */
  @Test public void anOldVmGetsWifiToo() throws Exception {
    c.wifi = null;
    c.save();
    assertNull(disk());
    kernelIs("echo sys.boot_completed=1\nexit 0");
    boot();
    WifiSet w = disk();
    assertNotNull(w);
    assertTrue(vec(1), vec(1).endsWith(",mac=" + c.ident.get(Identity.Field.MAC) + ",wifi=1"));
    assertTrue(cmd(1).toString(), cmd(1).containsAll(w.args()));
    String log = e.exportLog();
    assertTrue(log, log.contains("um_wifi.ssid=" + Identity.HIDDEN));
    for (String s : w.secrets()) assertFalse(s, log.contains(s));
  }

  /** 选了以太网：开机参数和以前一个字都不差 */
  @Test public void ethernetIsExactlyAsBefore() throws Exception {
    kernelIs("exit 0");
    boot();
    List<String> with = cmd(1);
    store.editWifi(c, w -> w.mode = WifiSet.ETH);
    kernelIs("exit 0");
    boot();
    List<String> now = cmd(1);
    assertFalse(now.toString(), now.toString().contains("wifi"));
    with.removeAll(c.wifi.args());
    with.replaceAll(s -> s.startsWith("vec0:") ? s.replace(",wifi=1", "") : s);
    assertEquals(with, now);
    assertEquals("", e.wifiSay(c));
  }

  @Test public void noNetworkNoWifi() throws Exception {
    c.net = false;
    kernelIs("exit 0");
    boot();
    assertFalse(cmd(1).toString().contains("wifi"));
  }

  @Test public void atTheDesktopItIsLookedAfter() throws Exception {
    store.editWifi(c, w -> w.meter = WifiSet.YES);
    kernelIs("echo sys.boot_completed=1\nwhile [ ! -f " + lib + "/go ]; do sleep 0.05; done\nexit 0");
    e.start(c);
    for (int i = 0; i < 1500 && !e.booted(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(e.booted());
    for (int i = 0; i < 200 && !e.wifiSay(c).equals("正在连"); i++) Thread.sleep(10);
    assertEquals("正在连", e.wifiSay(c));
    File in = new File(lib, "stdin");
    for (int i = 0; i < 200 && !(in.exists() && new String(Files.readAllBytes(in.toPath()), StandardCharsets.UTF_8).contains("metered 1")); i++) Thread.sleep(10);
    assertTrue(new String(Files.readAllBytes(in.toPath()), StandardCharsets.UTF_8).contains("metered 1\n"));
    e.wifiMeter(c, WifiSet.NO);
    for (int i = 0; i < 200 && !new String(Files.readAllBytes(in.toPath()), StandardCharsets.UTF_8).contains("metered 0"); i++) Thread.sleep(10);
    assertTrue(new String(Files.readAllBytes(in.toPath()), StandardCharsets.UTF_8).contains("metered 0\n"));
    e.forceStop();
    for (int i = 0; i < 1500 && e.running(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertEquals("你关的不算没连上", 0, disk().fails);
  }

  /** 断开三秒后存一段系统日志：遮过名字，进完整日志；没到桌面的、下次开机以后的都不要 */
  @Test public void aDropKeepsABitOfTheLog() throws Exception {
    String log = drop();
    assertTrue(log, log.contains("自动脚本：记网络断开，到桌面后 ") && log.contains("CPU 30 毫秒"));
    assertTrue(log, log.contains("自动脚本：到桌面 60 秒里一共 ") && log.contains("记网络断开 1 次 30"));
    assertTrue("连的那几步也记账", log.contains("自动脚本：连 Wi-Fi，到桌面后 "));
    int logs = 0;
    for (String[] x : ran) {
      if (x[0].startsWith("logcat ")) {
        logs++;
        assertTrue("照样记账", x[1].contains("times"));
      }
      // 取日志的起点按跑起来那一刻往回算，进了后台组去排队就取不到断开那一刻了。假的虚拟机里 Wi-Fi 一直没连上，没有「复看」
      assertFalse(x[0], x[1].contains(GuestShell.GROUP));
    }
    assertEquals(1, logs);
  }

  /** 关了「自动脚本让路」：送进去的和以前一字不差，日志里也没有账 */
  @Test public void withTheSwitchOffNothingChanges() throws Exception {
    store.prefs().edit().putBoolean(VmEngine.AUTO_PREF, false).commit();
    String log = drop();
    assertFalse(log, log.contains("自动脚本："));
    assertTrue(ran.size() > 1);
    for (String[] x : ran) assertEquals(GuestShell.GO_SH, x[1]);
    File in = new File(lib, "typed");
    String typed = in.exists() ? new String(Files.readAllBytes(in.toPath()), StandardCharsets.UTF_8) : "";
    assertTrue(typed, typed.contains("/go.sh") && !typed.contains("cpuctl"));
  }

  /** 送进虚拟机的 {cmd, go.sh} */
  private final List<String[]> ran = java.util.Collections.synchronizedList(new ArrayList<>());

  /** 开机、到桌面、断一次、过 60 秒、关机；返回日志 */
  private String drop() throws Exception {
    File lib = this.lib, f = new File(c.logs(), WifiDrops.FILE);
    kernelIs("exec 3<&0; cat <&3 >" + lib + "/typed 2>/dev/null &\necho 'um_wifi: disconnected, reason 3, by init/1'\necho sys.boot_completed=1\nwhile [ ! -f " + lib + "/drop ]; do sleep 0.05; done\necho 'um_wifi: disconnected, reason 3, by kworker/u16:3/77'\n"
        + "while [ ! -f " + lib + "/go ]; do sleep 0.05; done\nexit 0");
    new File(lib, "drop").delete();
    String log;
    e.start(c);
    until("到桌面", () -> e.booted());
    java.util.concurrent.atomic.AtomicBoolean end = new java.util.concurrent.atomic.AtomicBoolean();
    Thread guest = new Thread(() -> {  // 虚拟机那一头：看到脚本就当跑完了
      while (!end.get()) {
        File[] ds = new File(e.shareDir(), ".run").listFiles();
        if (ds != null) for (File d : ds) try {
          File cmd = new File(d, "cmd"), rc = new File(d, "rc"), go = new File(d, "go.sh");
          if (rc.exists() || !go.exists()) continue;
          Thread.sleep(20);
          String s = new String(Files.readAllBytes(cmd.toPath()), StandardCharsets.UTF_8), g = new String(Files.readAllBytes(go.toPath()), StandardCharsets.UTF_8);
          Files.write(new File(d, "out").toPath(), (s.startsWith("logcat ") ? "wpa_supplicant: \"" + c.wifi.ssid + "\" gone" : "").getBytes(StandardCharsets.UTF_8));
          if (g.contains("times")) Files.write(new File(d, "cpu").toPath(), "low=1\n0m00.01s 0m00.00s\n0m00.02s 0m00.00s\n".getBytes());
          Files.write(new File(d, "pid").toPath(), "9".getBytes());
          ran.add(new String[] {s, g});
          Files.write(rc.toPath(), "0".getBytes());
        } catch (Exception x) {
          // 那次已经收拾掉了
        }
        try {
          Thread.sleep(20);
        } catch (InterruptedException x) {
          return;
        }
      }
    });
    guest.start();
    try {
      assertTrue(new File(lib, "drop").createNewFile());
      until("看到断了", () -> e.lines().toString().contains("by kworker/u16:3/77"));
      assertFalse(f.exists());
      shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(WifiDrops.AFTER + 100));
      until("存了", () -> f.length() > 0);
      Thread.sleep(50);
      String t = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
      assertTrue(t, t.contains("wpa_supplicant: \"" + Identity.HIDDEN + "\" gone\n") && t.split("——").length == 3);
      assertEquals("到桌面以前那次不存", 1, ran.stream().filter(x -> x[0].startsWith("logcat ")).count());
      shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60));
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      e.writeFullLog(c, o);
      log = o.toString("UTF-8");
      assertTrue(log.contains("\n==Wi-Fi 断开时的系统日志==\n—— 约 "));
    } finally {
      end.set(true);
      assertTrue(new File(lib, "go").createNewFile());
      guest.join(2000);
    }
    until("停下", () -> !e.busy && !e.running());
    kernelIs("exit 0");
    boot();
    assertFalse("上次开机的不留", f.exists());
    return log;
  }

  /** 开着时改了联网方式、名字：说得出下次开机要换什么，撤销就回到这次开机用的；当场就改的（按流量计费）不算 */
  @Test public void changesWaitForTheNextBootAndCanBeUndone() throws Exception {
    kernelIs("echo sys.boot_completed=1\nwhile [ ! -f " + lib + "/go ]; do sleep 0.05; done\nexit 0");
    e.start(c);
    for (int i = 0; i < 1500 && !e.booted(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(e.booted());
    String name = c.wifi.ssid, pass = c.wifi.pass;
    assertEquals("", e.wifiStale(c));
    store.editWifi(c, w -> w.meter = WifiSet.NO);
    assertEquals("", e.wifiStale(c));
    store.editWifi(c, w -> w.pass = "abcdefgh12");
    assertEquals("Wi-Fi 密码", e.wifiStale(c));
    store.editWifi(c, w -> w.ssid = "Home-Test");
    assertEquals("Wi-Fi 名字", e.wifiStale(c));
    store.editWifi(c, w -> w.mode = WifiSet.ETH);
    assertEquals("联网方式 以太网", e.wifiStale(c));
    e.setNext(c, VmPending.NET, false);
    assertEquals("下次不上网，就不用说它", "", e.wifiStale(c));
    e.undoNext(c);
    e.wifiUndo(c);
    assertEquals("", e.wifiStale(c));
    WifiSet w = disk();
    assertEquals(name + pass + WifiSet.AUTO + WifiSet.NO, w.ssid + w.pass + w.mode + w.meter);
    assertTrue("换过的名字日志里还要遮", w.secrets().contains("Home-Test"));
    e.forceStop();
    for (int i = 0; i < 1500 && e.running(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    store.editWifi(c, x -> x.mode = WifiSet.ETH);
    assertEquals("关了机就没有等着这回事", "", e.wifiStale(c));
  }

  /** 老连不上、这次用了以太网：开着时点「再试一次」，也算要重启才生效的；撤销就把那笔账放回去 */
  @Test public void tryingAgainWhileRunningWaitsToo() throws Exception {
    int ver = RuntimeEnvironment.getApplication().getPackageManager().getPackageInfo(RuntimeEnvironment.getApplication().getPackageName(), 0).versionCode;
    store.editWifi(c, w -> w.failed("虚拟机里没有连上它", ver, true));
    kernelIs("echo sys.boot_completed=1\nwhile [ ! -f " + lib + "/go ]; do sleep 0.05; done\nexit 0");
    e.start(c);
    for (int i = 0; i < 1500 && !e.booted(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(e.booted());
    assertFalse(cmd(1).toString(), cmd(1).toString().contains("wifi=1"));
    assertTrue(e.wifiGaveUp(c));
    assertEquals("", e.wifiStale(c));
    store.editWifi(c, WifiSet::again);
    assertEquals("再试一次 Wi-Fi", e.wifiStale(c));
    e.wifiUndo(c);
    assertEquals("", e.wifiStale(c));
    assertTrue(e.wifiGaveUp(c) && disk().lost && disk().why.equals("虚拟机里没有连上它"));
    e.forceStop();
    for (int i = 0; i < 1500 && e.running(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
  }

  /** 带着 Wi-Fi 死在桌面之前：下一次先不带；再一次还这样，以后就用以太网 */
  @Test public void dyingBeforeTheDesktopLeavesItOutNextTime() throws Exception {
    kernelIs("echo '[    1.0] init: init first stage started!'\n[ $n = 1 ] && exit 1\necho sys.boot_completed=1\nexit 0");
    boot();
    assertTrue(vec(1).endsWith(",wifi=1"));
    assertFalse("第二次不带", vec(2).contains("wifi"));
    WifiSet w = disk();
    assertEquals(1, w.fails);
    assertFalse(w.skip);
    assertTrue(e.wifiSay(c), e.wifiSay(c).contains("没开到桌面"));
    store.editWifi(c, x -> x.failed("还是不行", 0, true));
    int ver = RuntimeEnvironment.getApplication().getPackageManager().getPackageInfo(RuntimeEnvironment.getApplication().getPackageName(), 0).versionCode;
    store.editWifi(c, x -> x.failVer = ver);
    assertTrue(e.wifiGaveUp(c));
    kernelIs("exit 0");
    boot();
    assertFalse(vec(1).contains("wifi"));
    assertTrue(e.wifiSay(c), e.wifiSay(c).contains("改用以太网了"));
    store.editWifi(c, WifiSet::again);
    assertFalse(e.wifiGaveUp(c));
    kernelIs("exit 0");
    boot();
    assertTrue(vec(1).endsWith(",wifi=1"));
  }

  /** 不带 Wi-Fi 也开不到桌面：不是它的错，不记 */
  @Test public void aVmThatNeverBootsDoesNotBlameWifi() throws Exception {
    kernelIs("exit 1");
    boot();
    assertTrue(vec(1).endsWith(",wifi=1"));
    assertFalse(vec(2).contains("wifi"));
    assertEquals(0, disk().fails);
    assertTrue("没到过桌面以前都不带，免得和真的原因搅在一起", disk().skip);
    assertTrue(e.wifiSay(c), e.wifiSay(c).contains("用以太网开"));
    // 后来能开了：再下一次带上
    kernelIs("echo sys.boot_completed=1\nexit 0");
    boot();
    assertFalse(vec(1).contains("wifi"));
    assertFalse(disk().skip);
    kernelIs("echo sys.boot_completed=1\nexit 0");
    boot();
    assertTrue(vec(1).endsWith(",wifi=1"));
  }

  private static final String BAD = "echo '[    1.0] init: init second stage started!'\n", LOOP = BAD
      + "for i in 1 2 3 4 5; do echo \"init: starting service 'zygote'...\"; echo \"init: Service 'zygote' (pid 1$i) exited with status 1\"; done\n";

  /** 开着 GPU 直通也一样：先只去掉 Wi-Fi，直通照带、不记到它头上 */
  @Test public void itIsBlamedBeforeTheGpu() throws Exception {
    script("libvulkan_vm.so", "x");
    VmGfx.setForTest(0, null);
    e.setRunMode(1);
    e.setGpuMode(c, GpuPass.TURNIP);
    kernelIs(BAD + "[ $n = 1 ] && exit 1\necho sys.boot_completed=1\nexit 0");
    boot();
    assertTrue(cmd(1).contains("vm.gpu=turnip") && vec(1).endsWith(",wifi=1"));
    assertTrue(cmd(2).toString(), cmd(2).contains("vm.gpu=turnip") && !vec(2).contains("wifi"));
    assertFalse(new File(lib, "cmd3").exists());
    assertNull(e.gpuFailure(c));
    assertNull(e.gpuSoft(c));
    assertEquals(1, disk().fails);
    assertFalse("记着的恢复办法里没有别的", e.digestNow(c).contains("GPU 直通没开成"));
  }

  /** 看得出一直在反复崩，用户自己停的：算在 Wi-Fi 头上，下次不带；刚开就停的什么也不算 */
  @Test public void aLoopTheUserStops() throws Exception {
    kernelIs(LOOP + "exec sleep 30");
    e.start(c);
    until("说了", () -> e.status.contains("可以关机了"));
    assertTrue(e.status, e.status.contains("下次开机先不带 Wi-Fi"));
    e.forceStop();
    until("停下", () -> !e.busy && !e.running());
    assertTrue(disk().skip);
    assertEquals(1, disk().fails);
    kernelIs("echo sys.boot_completed=1\nexit 0");
    boot();
    assertFalse(vec(1).contains("wifi"));
    assertFalse(disk().skip);
    kernelIs(BAD + "exec sleep 30");
    e.start(c);
    until("起来了", () -> new File(lib, "cmd1").exists() && e.running());
    e.forceStop();
    until("停下", () -> !e.busy && !e.running());
    assertFalse(disk().skip);
    assertEquals(1, disk().fails);
  }

  /** 系统自己要求重启的，不是没开成 */
  @Test public void aRebootTheSystemAskedForIsNotCounted() throws Exception {
    kernelIs(BAD + "[ $n = 1 ] && { echo \"init: Received sys.powerctl='reboot' from pid: 1 (/system/bin/reboot)\"; echo \"init: Got shutdown_command 'reboot,' Calling HandlePowerctlMessage()\"; exit 99; }\necho sys.boot_completed=1\nexit 0");
    boot();
    assertTrue(vec(1).endsWith(",wifi=1") && vec(2).endsWith(",wifi=1"));
    assertFalse(disk().skip);
    assertEquals(0, disk().fails);
  }

  /** 手机杀的不算 */
  @Test public void killedByThePhoneIsNotCounted() throws Exception {
    kernelIs(BAD + "exit 137");
    boot();
    assertFalse(disk().skip);
    assertEquals(0, disk().fails);
  }

  private interface Cond { boolean ok() throws Exception; }

  private void until(String what, Cond ok) throws Exception {
    for (int i = 0; i < 2000 && !ok.ok(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what + "：" + e.status, ok.ok());
  }

  @Test public void aCopyGetsItsOwnNameAndForgetsTheOld() throws Exception {
    store.editWifi(c, w -> {
      w.meter = WifiSet.NO;
      w.joined = true;
      w.had = w.ssid;
    });
    try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(c.userdata(), "rw")) {
      f.setLength(1 << 20);
    }
    VmConfig d = store.cloneVm(c, "副本", null);
    assertNotEquals(c.wifi.ssid, d.wifi.ssid);
    assertNotEquals(c.wifi.bssid, d.wifi.bssid);
    assertNotEquals(c.wifi.pass, d.wifi.pass);
    assertEquals("/data 里存着的是原来那个", c.wifi.ssid, d.wifi.had);
    assertEquals(WifiSet.NO, d.wifi.meter);
    assertNull("没有的照旧没有名字，也不崩", store.newWifi(c, null).had.isEmpty() ? null : "x");
  }

  @Test public void cleaningTheDataForgetsWhatWasSaved() throws Exception {
    store.editWifi(c, w -> {
      w.had = w.ssid;
      w.joined = w.appOff = true;
      w.failed("x", 1, true);
    });
    String name = c.wifi.ssid;
    store.factoryReset(c);
    WifiSet w = disk();
    assertEquals(name, w.ssid);
    assertTrue(w.had.isEmpty() && !w.joined && !w.appOff && w.fails == 0);
  }

  @Test public void noTwoVmsShareAName() {
    VmConfig d = store.create("第二台");
    d.wifi = c.wifi.copy();
    assertTrue(d.wifi.clashes(c.wifi));
    d.wifi = store.newWifi(d, d.wifi);
    assertFalse(d.wifi.clashes(c.wifi));
  }
}
