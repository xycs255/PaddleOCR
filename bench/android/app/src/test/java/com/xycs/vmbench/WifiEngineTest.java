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
    assertFalse(disk().skip);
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
