package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/** 语言、时区、电量跟随手机：参数和脚本是怎么算出来的；脚本在本机 sh 里拿假的 getprop / cmd 真跑 */
public class GuestDefaultsTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final List<String> NONE = new ArrayList<>();

  @Test public void localeTags() {
    assertEquals("zh-Hans-CN", GuestDefaults.localeTag(Locale.forLanguageTag("zh-Hans-CN")));
    assertEquals("zh-CN", GuestDefaults.localeTag(Locale.forLanguageTag("zh-CN-u-nu-hans-mu-celsius")));
    assertEquals("en", GuestDefaults.localeTag(new Locale("en")));
    assertNull(GuestDefaults.localeTag(new Locale("")));
    assertNull(GuestDefaults.localeTag(new Locale("", "CN")));
    assertNull(GuestDefaults.localeTag(new Locale("zh", "CN", "a b;c")));
    assertNull(GuestDefaults.localeTag(null));
  }

  @Test public void propsOnlyCarrySafeCharacters() {
    assertEquals(Arrays.asList("vm.prop.persist.sys.locale=zh-CN", "vm.prop.persist.sys.timezone=America/Argentina/Buenos_Aires"),
        GuestDefaults.localeProps(Locale.CHINA, "America/Argentina/Buenos_Aires"));
    assertEquals(NONE, GuestDefaults.localeProps(new Locale(""), "GMT+08:00"));
    assertNull(GuestDefaults.zone("Asia/Shanghai vm.prop.x=1"));
    assertNull(GuestDefaults.zone(""));
  }

  @Test public void typedArgsWinOverDefaults() {
    List<String> cmd = new ArrayList<>(Arrays.asList("/x/libumlandroid.so", "mem=4096M"));
    List<String> left = GuestDefaults.addOptional(Arrays.asList("vm.prop.persist.sys.locale=zh-CN", "vm.prop.persist.sys.timezone=Asia/Shanghai"),
        cmd, Arrays.asList("vm.prop.persist.sys.locale=ja-JP"));
    assertTrue(left.isEmpty());
    assertEquals(Arrays.asList("/x/libumlandroid.so", "mem=4096M", "vm.prop.persist.sys.timezone=Asia/Shanghai"), cmd);
  }

  @Test public void neverOverflowsVinit() {
    String want = "vm.prop.persist.sys.locale=zh-CN";
    // 命令行快满了：不加
    List<String> cmd = new ArrayList<>(Arrays.asList("k", "a=" + repeat('x', 3880)));
    assertEquals(Arrays.asList(want), GuestDefaults.addOptional(Arrays.asList(want), cmd, NONE));
    assertEquals(2, cmd.size());
    // 命令行没满，但 vm.prop 攒起来会超过 vinit 的 2048 缓冲：也不加（附加内核参数里的也算）
    List<String> ex = Arrays.asList("vm.prop.a=" + repeat('x', 1980));
    cmd = new ArrayList<>(Arrays.asList("k"));
    assertEquals(Arrays.asList(want), GuestDefaults.addOptional(Arrays.asList(want), cmd, ex));
    // 放得下的照样放，并且确实不超：vinit 的算法是每条去掉 vm.prop. 加一个换行，前面有 46 字节
    ex = Arrays.asList("vm.prop.a=" + repeat('x', 1900));
    assertTrue(GuestDefaults.addOptional(Arrays.asList(want), cmd, ex).isEmpty());
    int used = 46 + (ex.get(0).length() - 8 + 1) + (want.length() - 8 + 1);
    assertTrue(used < 2048);
  }

  private static String repeat(char c, int n) {
    char[] a = new char[n];
    Arrays.fill(a, c);
    return new String(a);
  }

  /** 在 sh 里跑脚本：getprop 读文件 tz，cmd 把参数记下来，set-timezone 会改 tz（broken = 改不动）。返回 退出码:记下的命令 */
  private static String sh(String script, String tz, boolean broken) throws Exception {
    File d = Files.createTempDirectory("gd").toFile();
    Files.write(new File(d, "tz").toPath(), tz.getBytes(StandardCharsets.UTF_8));
    String pre = "getprop() { cat tz; }\ncmd() { echo \"$*\" >>log; " + (broken ? "" : "[ \"$2\" = set-timezone ] && printf %s \"$3\" >tz; ") + "return 0; }\n";
    Files.write(new File(d, "s").toPath(), (pre + script).getBytes(StandardCharsets.UTF_8));
    Process p = new ProcessBuilder("sh", "s").directory(d).redirectErrorStream(true).start();
    int rc = p.waitFor();
    File log = new File(d, "log");
    String l = log.exists() ? new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8).trim() : "";
    VmStore.deleteTree(d);
    return rc + ":" + l;
  }

  @Test public void zoneOnlyReplacesGmt() throws Exception {
    String s = GuestDefaults.zoneScript("Asia/Shanghai");
    assertEquals("0:alarm set-timezone Asia/Shanghai", sh(s, "GMT", false));
    assertEquals(GuestDefaults.ZONE_KEPT + ":", sh(s, "Asia/Tokyo", false));
    assertEquals(GuestDefaults.ZONE_KEPT + ":", sh(s, "", false));
    assertEquals("1:alarm set-timezone Asia/Shanghai", sh(s, "GMT", true));  // 命令说成了但没改动：算失败
    for (String z : new String[] {"GMT", "UTC", "Etc/UTC", "GMT+08:00", "a;b", null}) assertNull(z, GuestDefaults.zoneScript(z));
  }

  @Test public void batteryNeverLooksEmptyOrOverheated() {
    assertEquals(1, GuestDefaults.Battery.of(0, 100, 3, 0, 300, 0).level);
    assertEquals(100, GuestDefaults.Battery.of(101, 100, 3, 0, 300, 0).level);
    assertEquals(50, GuestDefaults.Battery.of(100, 200, 3, 0, 300, 0).level);
    assertNull(GuestDefaults.Battery.of(-1, 100, 3, 0, 300, 0));
    assertNull(GuestDefaults.Battery.of(50, 0, 3, 0, 300, 0));
    assertEquals(600, GuestDefaults.Battery.of(50, 100, 3, 0, 9999, 0).temp);
    assertEquals(3, GuestDefaults.Battery.of(50, 100, 1, 0, 300, 0).status);
    assertEquals(2, GuestDefaults.Battery.of(50, 100, 0, 2, 300, 0).status);
    assertEquals(5, GuestDefaults.Battery.of(100, 100, 5, 1, 300, 0).status);
  }

  @Test public void batteryScriptSetsLevelBeforePresent() throws Exception {
    String out = sh(GuestDefaults.Battery.of(57, 100, 2, 2, 301, 0).script(), "GMT", false);
    assertEquals("0:battery set level 57\nbattery set status 2\nbattery set ac 0\nbattery set usb 1\nbattery set wireless 0\n"
        + "battery set temp 301\nbattery set present 1", out);
    assertTrue(GuestDefaults.Battery.of(57, 100, 2, 8, 301, 0).script().contains("set ac 1"));  // 底座
  }

  /** 有虚拟电池时只写它的文件，不用 cmd battery：那条命令会让安卓不再看电池 */
  @Test public void theBatteryOfTheKernelIsWrittenInstead() throws Exception {
    java.io.File f = java.io.File.createTempFile("vmbatt", null);
    GuestDefaults.Battery b = GuestDefaults.Battery.of(0, 100, 1, 2, 301, 3912).withCharge(2_650_000);
    assertEquals("1,2,2,301,3912,2650000", b.line());
    assertEquals("0:", sh(b.script().replace(GuestDefaults.BATTERY_FILE, f.getPath()), "GMT", false));
    assertEquals("1,2,2,301,3912,2650000\n", new String(java.nio.file.Files.readAllBytes(f.toPath())));
    assertEquals("0:", sh(GuestDefaults.BATTERY_RESET.replace(GuestDefaults.BATTERY_FILE, f.getPath()), "GMT", false));
    assertEquals("none\n", new String(java.nio.file.Files.readAllBytes(f.toPath())));
    assertTrue(f.delete());
    assertEquals("0:battery reset", sh(GuestDefaults.BATTERY_RESET, "GMT", false));
    // 手机没报电压、容量（有的报负数、最小的整数）：写 0，内核按电量估
    assertEquals("50,3,0,300,0,0", GuestDefaults.Battery.of(50, 100, 3, 0, 300, -1).withCharge(Integer.MIN_VALUE).line());
  }

  @Test public void whoGivesTheBattery() {
    java.util.List<String> none = java.util.Arrays.asList(""), dev = java.util.Arrays.asList("mem=1M", "vmbatt=50,3,0,300,0,0");
    assertEquals(GuestDefaults.BatteryBy.COMMAND, GuestDefaults.batteryBy(java.util.Arrays.asList("mem=1M"), none));
    assertEquals(GuestDefaults.BatteryBy.DEVICE, GuestDefaults.batteryBy(dev, none));
    // 附加内核参数最后也会进命令行
    for (String a : new String[] {"vmbatt=15,3,0,250", "vmbatt=1", "vmbatt=none", "vmbatt=0", "vmbatt=off"}) {
      java.util.List<String> typed = java.util.Arrays.asList("loglevel=7", a);
      assertEquals(a, a.equals("vmbatt=0") || a.equals("vmbatt=off") ? GuestDefaults.BatteryBy.COMMAND : GuestDefaults.BatteryBy.TYPED, GuestDefaults.batteryBy(typed, typed));
    }
  }

  @Test public void throttle() {
    GuestDefaults.Throttle t = new GuestDefaults.Throttle();
    GuestDefaults.Battery a = GuestDefaults.Battery.of(50, 100, 3, 0, 300, 0), warm = GuestDefaults.Battery.of(50, 100, 3, 0, 350, 0),
        b = GuestDefaults.Battery.of(49, 100, 3, 0, 300, 0);
    assertEquals(-1, t.waitMs(null, 0));
    assertEquals(0, t.waitMs(a, 1000));
    t.tried(a, 1000, true);
    assertEquals(-1, t.waitMs(warm, 2000));
    assertEquals(59_000, t.waitMs(b, 2000));
    assertEquals(0, t.waitMs(b, 61_000));
    // 没送成：不当成送过，隔一分钟再试；三次都不成就算了
    t.tried(b, 61_000, false);
    assertEquals(60_000, t.waitMs(b, 61_000));
    t.tried(b, 121_000, false);
    t.tried(b, 181_000, false);
    assertEquals(-1, t.waitMs(b, 999_000));
  }
}
