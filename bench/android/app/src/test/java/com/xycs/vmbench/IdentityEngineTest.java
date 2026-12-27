package com.xycs.vmbench;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import com.xycs.vmbench.Identity.Field;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 手机信息怎样交给虚拟机：老虚拟机一个字都不变；新的走 /id/props、网卡地址两边一样；日志里没有编号。内核和网络程序是 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class IdentityEngineTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    VmStore store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "idlib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    script("libvmnet.so", "echo \"$*\" >>" + lib + "/net\necho \"vmnet: args $*\"\n: >\"$1\"\nexec sleep 60");
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    c = store.create("主力机");
    c.wifi.mode = WifiSet.ETH;  // Wi-Fi 多出来的参数在 WifiEngineTest 里看，这里只看手机信息
    c.save();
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

  /** 每个参数一行，记在 cmd1、cmd2……；initrd 留一份。命令行也打到控制台上，和真内核一样 */
  private void kernelIs(String body) throws Exception {
    for (File f : lib.listFiles()) if (f.getName().matches("cmd.*|rd.*|net")) assertTrue(f.delete());
    script("libumlandroid.so", "n=$(($(ls " + lib + " | grep -c '^cmd') + 1))\nfor a; do echo \"$a\"; case \"$a\" in initrd=*) cp \"${a#initrd=}\" " + lib + "/rd$n;; esac; done >" + lib + "/cmd$n\n"
        + "echo \"Kernel command line: $*\"\n" + body);
  }

  private String read(String n) throws Exception {
    return new String(Files.readAllBytes(new File(lib, n).toPath()), StandardCharsets.UTF_8);
  }

  private List<String> cmd(int n) throws Exception {
    return new ArrayList<>(Arrays.asList(read("cmd" + n).trim().split("\n")));
  }

  /** initrd 里的 /id/props；没有是 null */
  private String props(int n) throws Exception {
    byte[] rd = Files.readAllBytes(new File(lib, "rd" + n).toPath());
    String s = new String(rd, StandardCharsets.ISO_8859_1);
    Matcher m = Pattern.compile("[0-9a-fA-F]{8}id/props\0").matcher(s);
    if (!m.find()) return null;
    byte[] b = BootLoader.cpioFile(Arrays.copyOf(rd, s.indexOf("TRAILER!!!", m.start()) + 14 & ~3), "id/props");
    return new String(b, StandardCharsets.US_ASCII);
  }

  private void boot() throws Exception {
    e.start(c);
    idle();
  }

  private void idle() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private void old() {
    c.ident = null;
    c.save();
  }

  @Test public void anOldOneStartsExactlyAsBefore() throws Exception {
    old();
    kernelIs("echo sys.boot_completed=1; exit 0");
    boot();
    List<String> a = cmd(1);
    // v160 里的写法：序列号夹在这两个中间，网卡地址是固定的，网络程序没有 -mac
    int i = a.indexOf("androidboot.serialno=VM" + c.id.toUpperCase(java.util.Locale.ROOT));
    assertEquals("androidboot.logcat=*:S", a.get(i - 1));
    assertEquals("printk.devkmsg=on", a.get(i + 1));
    String sock = new File(RuntimeEnvironment.getApplication().getCacheDir(), "vmnet.sock").getPath();
    assertTrue(a.contains("vec0:transport=bess,dst=" + sock + ",mac=5a:94:ef:e4:0c:ee"));
    assertEquals(sock, read("net").trim());
    assertNull(props(1));
    assertFalse(a.toString(), a.toString().contains("androidboot.bootloader"));
    assertNull("开过机也不会自己多出来", VmConfig.load(c.dir).ident);
    assertNull(VmGfx.testModem);
  }

  /** 手机的马达会什么写进启动参数；开关关着也带，开着虚拟机时能马上打开。*/
  @Test public void theMotorIsOnTheCommandLine() throws Exception {
    c.vibrate = false;
    c.save();
    kernelIs("echo sys.boot_completed=1; exit 0");
    boot();
    String want = new PhoneVibrator(RuntimeEnvironment.getApplication()).can().arg();
    assertTrue(want, want.startsWith("vm.vib="));
    assertEquals(cmd(1).toString(), 1, java.util.Collections.frequency(cmd(1), want));
    String s = e.vib.section();
    assertTrue(s, s.contains("收到 0 次，转给手机 0 次") || s.contains("没接"));
  }

  /** vm.net=2 只让虚拟机那头去问；vm.net=0 只退回网络程序那头（虚拟机不问，就和 v166 一样） */
  @Test public void howMuchTheNicTakesAtOnce() throws Exception {
    old();
    String sock = new File(RuntimeEnvironment.getApplication().getCacheDir(), "vmnet.sock").getPath(), vec = "vec0:transport=bess,dst=" + sock + ",mac=5a:94:ef:e4:0c:ee";
    e.store.prefs().edit().putString("extraArgs", "vm.net=2").commit();
    kernelIs("echo sys.boot_completed=1; exit 0");
    boot();
    assertTrue(cmd(1).contains(vec + ",vnet=1"));
    assertFalse(cmd(1).contains(vec));
    assertEquals(sock, read("net").trim());
    e.store.prefs().edit().putString("extraArgs", "vm.net=0").commit();
    kernelIs("echo sys.boot_completed=1; exit 0");
    boot();
    assertTrue(cmd(1).contains(vec));
    assertEquals(sock + " -gso 0 -vnet 0 -bulk 0", read("net").trim().replaceAll("\\s+", " "));
  }

  @Test public void aNewOneDiffersOnlyInTheNumbers() throws Exception {
    Identity id = c.ident;
    old();
    kernelIs("exit 0");
    boot();
    List<String> was = cmd(1);
    c.ident = id;
    kernelIs("exit 0");
    boot();
    List<String> now = cmd(1);
    assertTrue(was.remove("androidboot.serialno=" + Identity.oldSerial(c.id)));
    was.replaceAll(s -> s.replace(Identity.OLD_MAC, id.get(Field.MAC)));
    assertEquals(was, now);
    String serial = id.get(Field.SERIAL);
    assertEquals("vmid 1\nprop ro.serialno=" + serial + "\nprop ro.boot.serialno=" + serial + "\nend\n", props(1));
    assertTrue(read("net"), read("net").trim().endsWith("vmnet.sock -mac " + id.get(Field.MAC)));
  }

  @Test public void whatTheUserTypedWins() throws Exception {
    c.ident.set(Field.BOOTLOADER, "slider-1.0");
    e.store.prefs().edit().putString("extraArgs", "androidboot.serialno=MYOWN1").commit();
    kernelIs("exit 0");
    boot();
    assertFalse(props(1), props(1).contains("serialno"));
    assertEquals(1, cmd(1).stream().filter(s -> s.startsWith("androidboot.serialno=")).count());
    assertTrue(cmd(1).contains("androidboot.serialno=MYOWN1"));
    assertTrue(cmd(1).contains("androidboot.bootloader=slider-1.0"));
  }

  /** 用 vm.prop 写序列号：我们那条不写，init 就不会把值当成「盖掉了」打出来；打出来的、写在别处的，也认得出是编号 */
  @Test public void aSerialTypedAsAPropertyIsNotLogged() throws Exception {
    for (boolean isOld : new boolean[] {false, true}) {
      if (isOld) old();
      e.store.prefs().edit().putString("extraArgs", "vm.prop.ro.serialno=ABC123XYZ").commit();
      kernelIs("echo \"init: Overriding previous property 'ro.serialno':'ABC123XYZ' with new value 'QQ'\"\necho 'adbd: ABC123XYZ up'\nexit 0");
      boot();
      if (!isOld) assertTrue(props(1), !props(1).contains("prop ro.serialno=") && props(1).contains("prop ro.boot.serialno=" + c.ident.get(Field.SERIAL)));
      noNumbers("ABC123XYZ", "'QQ'");
      e.store.prefs().edit().remove("extraArgs").commit();
      noNumbers("ABC123XYZ");
      assertTrue(e.exportLog().contains("adbd: " + Identity.HIDDEN + " up"));
    }
  }

  /** 带着虚拟基带开不了：原样再开一次，再不带它，记住；页面说清楚是没带，不说没改成 */
  @Test public void aModemThatBreaksTheBootIsLeftOut() throws Exception {
    c.ident.setModem(true);
    c.save();
    String init = "echo '[    1.0] init: init first stage started!'\n";
    kernelIs(init + "[ $n -lt 3 ] && exit 1\necho sys.boot_completed=1\nwhile [ ! -f " + lib + "/go ]; do sleep 0.05; done\nexit 0");
    e.start(c);
    for (int i = 0; i < 3000 && !(new File(lib, "rd3").exists() && e.booted()); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(props(1).contains("\nimei ") && props(2).contains("\nimei "));
    assertFalse(props(3).contains("\nimei "));
    assertNull(VmGfx.testModem);
    assertEquals("不带虚拟基带", e.recoveryWay(c));
    assertTrue(e.identTrouble(c), e.identTrouble(c).startsWith("这次开机没带虚拟基带"));
    assertTrue("开关没动", VmConfig.load(c.dir).ident.modem);
    assertTrue(new File(lib, "go").createNewFile());
    idle();
    kernelIs(init + "echo sys.boot_completed=1\nexit 0");
    boot();
    assertFalse("记住了", props(1).contains("\nimei "));
    e.recoveryForget(c);
    kernelIs(init + "echo sys.boot_completed=1\nexit 0");
    boot();
    assertTrue(props(1).contains("\nimei "));
  }

  @Test public void theModemIsSaidEveryTime() throws Exception {
    c.ident.setModem(true);
    c.save();
    String imei = c.ident.get(Field.IMEI);
    kernelIs("echo sys.boot_completed=1; exit 0");
    boot();
    assertEquals(imei, VmGfx.testModem);
    assertTrue(props(1).contains("\nimei " + imei + "\n"));
    c.ident.setModem(false);
    kernelIs("exit 0");
    boot();
    assertNull("上一次的不能留着", VmGfx.testModem);
    assertFalse(props(1).contains("imei"));
  }

  /** 开着时换了网卡地址，再在虚拟机里点重启：内核和网络程序一起换 */
  @Test public void aRebootTakesTheNewNumbersOnBothSides() throws Exception {
    String was = c.ident.get(Field.MAC);
    kernelIs("[ $n = 1 ] && { while [ ! -f " + lib + "/go ]; do sleep 0.05; done; exit 99; }\necho sys.boot_completed=1\nexit 0");
    e.start(c);
    for (int i = 0; i < 1000 && !(new File(lib, "rd1").exists() && e.running()); i++) {  // 脚本先跑起来，引擎才记下进程
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertFalse(e.identStale(c));
    Identity x = c.ident.copy();
    x.renewAll();
    c.ident = x;
    c.save();
    assertTrue(e.identStale(c));
    assertTrue(new File(lib, "go").createNewFile());
    idle();
    String[] net = read("net").trim().split("\n");
    assertEquals(2, net.length);
    assertTrue(net[0].endsWith(was) && net[1].endsWith(x.get(Field.MAC)));
    assertTrue(cmd(1).toString().contains("mac=" + was) && cmd(2).toString().contains("mac=" + x.get(Field.MAC)));
    assertTrue(props(2).contains(x.get(Field.SERIAL)));
    noNumbers(was);
  }

  /** 分享、导出、存下来的，哪里都没有编号；老虚拟机也一样 */
  private void noNumbers(String... more) throws Exception {
    List<String> l = new ArrayList<>(Arrays.asList(more));
    if (c.ident != null) for (Field f : new Field[] {Field.SERIAL, Field.MAC, Field.IMEI}) if (!c.ident.get(f).isEmpty()) l.add(c.ident.get(f));
    ByteArrayOutputStream full = new ByteArrayOutputStream();
    e.writeFullLog(c, full);
    List<String> texts = new ArrayList<>(Arrays.asList(e.exportLog(), e.digestNow(c), new String(full.toByteArray(), StandardCharsets.UTF_8)));
    for (File f : c.logs().listFiles()) texts.add(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    assertTrue(texts.size() > 3 && texts.get(0).contains("Kernel command line:"));
    for (String t : texts) for (String s : l) assertFalse(s + " 在：" + t, t.contains(s));
  }

  @Test public void nothingWeKeepHasTheNumbers() throws Exception {
    c.ident.setModem(true);
    c.save();
    kernelIs("echo \"init: something " + c.ident.get(Field.SERIAL) + "\"\necho \"radio: " + c.ident.get(Field.IMEI) + "\"\necho \"vinit: id ok props=2 file=/system/build.prop fpr=none\"\nexit 0");
    boot();
    noNumbers();
    assertTrue(e.exportLog(), e.exportLog().contains("init: something " + Identity.HIDDEN));
    old();
    kernelIs("exit 0");
    boot();
    noNumbers(Identity.oldSerial(c.id), Identity.OLD_MAC);
    // 旧版 App 存下的日志没打过码，导出时补上
    Files.write(new File(c.logs(), "last.log").toPath(), ("x " + Identity.oldSerial(c.id) + " " + Identity.OLD_MAC + "\n").getBytes(StandardCharsets.UTF_8));
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    e.writeFullLog(c, o);
    assertTrue(new String(o.toByteArray(), StandardCharsets.UTF_8).startsWith("x " + Identity.HIDDEN + " " + Identity.HIDDEN + "\n"));
  }

  /** vinit 没用上的，在页面上说出来 */
  @Test public void vinitsWordIsPassedOn() throws Exception {
    kernelIs("echo 'vinit: id skipped (line 3)'\nexec sleep 60");
    e.start(c);
    for (int i = 0; i < 1000 && e.identTrouble(c) == null; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertEquals("这次没用上：虚拟机开机时不认这份手机信息", e.identTrouble(c));
    e.forceStop();
    idle();
    assertNull(e.identTrouble(c));
  }
}
