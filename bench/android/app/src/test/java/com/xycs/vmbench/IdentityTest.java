package com.xycs.vmbench;

import static org.junit.Assert.*;

import com.xycs.vmbench.Identity.Field;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 手机信息：能写什么、怎么生成、/id/props 的内容、复制和备份带什么、日志里不留编号 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class IdentityTest {
  private static final Set<String> NONE = Collections.emptySet();

  private static Identity some() {
    Identity x = new Identity();
    x.renewAll();
    x.use(DeviceModels.find("k70"));
    return x;
  }

  private static void ok(Field f, String text, String kept) {
    Identity x = new Identity();
    assertNull(f + " " + text, x.set(f, text));
    assertEquals(kept, x.get(f));
  }

  private static void bad(Field f, String... texts) {
    for (String t : texts) {
      Identity x = new Identity();
      assertNotNull(f + " " + t, x.set(f, t));
      assertEquals("", x.get(f));
    }
  }

  @Test public void whatCanBeWritten() {
    ok(Field.MODEL, " Pixel 8 ", "Pixel 8");
    ok(Field.MODEL, "a=b", "a=b");
    bad(Field.MODEL, "小米 14", "a\nb", "a$b", "x".repeat(41));
    bad(Field.BRAND, "a/b", "a:b", "x".repeat(33));
    bad(Field.DEVICE, "a b", "a/b", "a:b");
    bad(Field.PRODUCT, "mycar", "AutoX");
    bad(Field.BOARD, "cutf");
    bad(Field.BOOTLOADER, "a b", "a$b");
    ok(Field.SERIAL, "abc123", "ABC123");
    bad(Field.SERIAL, "", "ABC12", "ABC-123", "A".repeat(21));
    ok(Field.MAC, "A6-1F-00-00-00-3C", "a6:1f:00:00:00:3c");
    bad(Field.MAC, "", "00:00:00:00:00:00", "a4:1f:00:00:00:3c", "a7:1f:00:00:00:3c", "5a:94:ef:e4:0c:dd", "a6:1f:00:00:3c");
    ok(Field.NAME, "我的\n手机", "我的手机");
    bad(Field.NAME, "字".repeat(33));
    ok(Field.IMEI, "00100100123456", "001001001234563");
    ok(Field.IMEI, "001001-00 1234563", "001001001234563");
    bad(Field.IMEI, "001001001234564", "000000000000000", "12345", "00100100123456a");
    assertEquals("最后一位应该是 3", new Identity().set(Field.IMEI, "001001001234564"));
  }

  @Test public void randomNumbersAreAlwaysValid() {
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < 10_000; i++) {
      String s = Identity.randomSerial(), m = Identity.randomMac(), n = Identity.randomImei();
      assertNull(s, Identity.wrong(Field.SERIAL, s));
      assertTrue(s, s.length() == 12 && !s.startsWith("VM") && !s.matches(".*[01IO].*"));
      assertNull(m, Identity.wrong(Field.MAC, m));
      assertNull(n, Identity.wrong(Field.IMEI, n));
      assertTrue(n, n.startsWith("00100100"));
      assertTrue(seen.add(s) & seen.add(m));
    }
  }

  @Test public void everyModelIsValidAndRecognised() {
    assertEquals(12, DeviceModels.ALL.size());
    for (DeviceModels.Model m : DeviceModels.ALL) {
      Identity x = some();
      x.use(m);
      assertSame(m, x.preset());
      assertEquals(m.title, Identity.title(x));
      Identity y = new Identity();
      for (Field f : new Field[] {Field.MODEL, Field.BRAND, Field.MAKER, Field.DEVICE, Field.PRODUCT, Field.MARKET}) assertNull(m.id + " " + f, y.set(f, x.get(f)));
      checkFile(x.props(false, NONE, false), false);
      x.set(Field.BOARD, "b1");
      assertEquals("自定义", Identity.title(x));
    }
    Identity x = some();
    x.use(null);
    assertEquals("跟随系统", Identity.title(x));
    assertEquals("跟随系统", Identity.title(null));
  }

  /** 真的写出来，给 android/vinit/id-test.sh 用底层的解析代码再读一遍：两边只靠约定对齐，各测各的会一起错 */
  @Test public void filesForTheOtherSide() throws Exception {
    java.nio.file.Path dir = java.nio.file.Paths.get("build/ident-props");
    java.nio.file.Files.createDirectories(dir);
    List<DeviceModels.Model> all = new java.util.ArrayList<>(DeviceModels.ALL);
    all.add(null);
    for (DeviceModels.Model m : all) {
      Identity x = some();
      x.use(m);
      x.set(Field.BOARD, "b1");
      assertFalse("空的一行会让整份作废", x.props(false, NONE, true).contains("imei"));
      assertNull(x.set(Field.IMEI, Identity.randomImei()));
      for (boolean modem : new boolean[] {false, true}) {
        String n = (m == null ? "none" : m.id) + (modem ? "-modem" : "");
        java.nio.file.Files.write(dir.resolve("app-" + n), x.props(false, NONE, modem).getBytes("UTF-8"));
        java.nio.file.Files.write(dir.resolve("appmaker-" + n), x.props(true, NONE, modem).getBytes("UTF-8"));
      }
    }
  }

  /** 约定里 vinit 收的格式（android/vinit/id.h）。有一条不合就整份不用，所以这里逐条查 */
  private static void checkFile(String s, boolean maker) {
    assertTrue(s.startsWith("vmid 1\n") && s.endsWith("\nend\n") && s.length() <= 8192);
    Set<String> names = new HashSet<>();
    boolean fpr = false, keep = false;
    String[] l = s.split("\n");
    for (int i = 1; i < l.length - 1; i++) {
      assertTrue(l[i], l[i].matches("[\\x20-\\x7e]+"));
      if (l[i].equals("fpr-keep")) keep = true;
      if (!l[i].startsWith("prop ")) {
        assertTrue(l[i], l[i].matches("fpr-keep|reset-ssaid|imei [0-9]{15}"));
        continue;
      }
      int eq = l[i].indexOf('=');
      String k = l[i].substring(5, eq), v = l[i].substring(eq + 1);
      assertTrue(k, names.add(k));
      assertTrue(k, !v.isEmpty() && v.equals(v.trim()) && v.length() <= 91 && v.indexOf('$') < 0);
      fpr |= k.matches("ro\\.build\\.product|ro\\.product\\.(.*\\.)?(brand|name|device)");
      String both = "ro\\.product\\.((product|odm|vendor|system_ext)\\.)?", more = "|ro\\.product\\.marketname|ro\\.serialno|ro\\.boot\\.serialno";
      assertTrue(k, k.matches(maker ? both + "model|ro\\.product\\.bootimage\\.model|ro\\.vendor\\.oplus\\.market\\.name" + more
          : both + "(model|brand|manufacturer|device|name)|ro\\.build\\.product|ro\\.product\\.board|ro\\.soc\\.(model|manufacturer)|ro\\.build\\.display\\.id|gsm\\.version\\.baseband" + more));
    }
    assertTrue(names.size() <= 48);
    assertEquals(fpr, keep);
    if (maker) assertFalse(keep || s.contains("imei "));
  }

  private static Identity full() {
    Identity x = some();
    for (Field f : new Field[] {Field.BOARD, Field.SOC_MODEL, Field.SOC_MAKER, Field.DISPLAY, Field.BASEBAND, Field.BOOTLOADER}) assertNull(x.set(f, "v9"));
    x.setModem(true);
    x.resetIds = true;
    return x;
  }

  @Test public void theFileForEachKindOfSystem() {
    Identity x = full();
    String all = x.props(false, NONE, true), noModem = x.props(false, NONE, false), maker = x.props(true, NONE, false);
    checkFile(all, false);
    checkFile(noModem, false);
    checkFile(maker, true);
    assertTrue(all, all.contains("\nimei " + x.get(Field.IMEI) + "\n") && !all.contains("gsm.version") && all.contains("\nreset-ssaid\n") && all.contains("\nfpr-keep\n"));
    assertTrue(noModem, !noModem.contains("imei") && noModem.contains("prop gsm.version.baseband=v9\n"));
    assertTrue(maker, maker.contains("prop ro.product.bootimage.model=23113RKC6C\n") && maker.contains("prop ro.vendor.oplus.market.name=Redmi K70\n"));
    // 别家的厂商系统：只少一加才认的那一条
    assertEquals(maker.replace("prop ro.vendor.oplus.market.name=Redmi K70\n", ""), x.props(true, VmEngine.identTyped("", true), false));
    assertEquals(maker, x.props(true, VmEngine.identTyped("", false), false));
    assertTrue(VmEngine.identTyped("vm.prop.ro.serialno=A", true).contains("ro.serialno"));
    assertTrue(all.contains("prop ro.serialno=" + x.get(Field.SERIAL) + "\nprop ro.boot.serialno=" + x.get(Field.SERIAL) + "\n"));
    assertFalse("引导程序版本走命令行", all.contains("bootloader"));
    assertFalse("自己写了序列号", x.props(false, Identity.typedProps(Arrays.asList("androidboot.serialno=ABC123")), false).contains("serialno"));
    // vm.prop 写的那一条不写，另一条照旧：两边都写，init 会把值打进日志
    for (String k : new String[] {"ro.serialno", "ro.boot.serialno"}) {
      String t = x.props(false, Identity.typedProps(Arrays.asList("vm.prop." + k + "=ABC123")), false);
      checkFile(t, false);
      assertFalse(t, t.contains("prop " + k + "="));
      assertEquals(1, t.split("serialno=", -1).length - 1);
    }
    Identity plain = new Identity();
    plain.renewAll();
    assertEquals("vmid 1\nprop ro.serialno=S\nprop ro.boot.serialno=S\nend\n", plain.props(false, NONE, false).replace(plain.get(Field.SERIAL), "S"));
    assertEquals("", plain.get(Field.IMEI));
  }

  @Test public void modemOnlyWhereItWorks() {
    int[] yes = {0, 33}, no = {29, 30, 31, 32};
    for (int a : yes) assertTrue(Identity.canModem(false, a));
    for (int a : no) assertFalse(Identity.canModem(false, a));
    assertFalse(Identity.canModem(true, 0));
  }

  @Test public void savedAndReadBack() throws Exception {
    Identity x = full();
    x.set(Field.NAME, "我的手机");
    x.nameDone = "旧名";
    x.renew(Field.SERIAL);
    assertEquals(x.json().toString(), Identity.load(x.json(), "vm1").json().toString());
    // 坏的那一项当没有，别的留着；没有编号的补旧的
    JSONObject o = new JSONObject().put("model", "小米").put("brand", "Xiaomi").put("serial", "a b").put("mac", "ff:ff:ff:ff:ff:ff").put("imei", "1").put("modem", true);
    Identity y = Identity.load(o, "vm3");
    assertEquals("|Xiaomi|VMVM3|" + Identity.OLD_MAC + "||false", String.join("|", y.get(Field.MODEL), y.get(Field.BRAND), y.get(Field.SERIAL), y.get(Field.MAC), y.get(Field.IMEI), "" + y.modem));
    assertEquals("VMVM3", Identity.load(Identity.legacy("vm3").json(), "vm3").get(Field.SERIAL));
  }

  // ---- 新建、复制、备份 ----

  @Test public void newOnesGetNumbersOldOnesStayOld() throws Exception {
    VmStore st = StoreFixture.fresh();
    VmConfig a = st.create("a"), b = st.create("b");
    assertFalse(a.ident.clashes(b.ident));
    assertTrue(a.ident.follows() && !a.ident.modem && !a.ident.resetIds);
    a.ident = null;
    a.save();
    assertFalse(new String(StoreFixture.all(new File(a.dir, "config.json")), "UTF-8").contains("ident"));
    VmStore re = StoreFixture.reopen();
    assertNull("老虚拟机读回来还是老的", re.find(a.id).ident);
    assertEquals(b.ident.json().toString(), re.find(b.id).ident.json().toString());
  }

  @Test public void copiesGetNewNumbers() throws Exception {
    VmStore st = StoreFixture.fresh();
    VmConfig c = StoreFixture.vm(st, "主力机", 1);
    c.ident = full();
    c.ident.resetIds = false;
    c.ident.renew(Field.SERIAL);
    c.save();
    VmConfig n = st.cloneVm(c, "副本", null);
    assertFalse(n.ident.clashes(c.ident));
    assertTrue(n.ident.resetIds && n.ident.modem);
    assertEquals("Redmi K70", n.ident.get(Field.MARKET));
    assertFalse("原来那台的旧编号不带过来", n.ident.json().has("past") && n.ident.json().getString("past").contains(c.ident.get(Field.SERIAL)));
    c.ident = null;
    c.save();
    VmConfig o = st.cloneVm(c, "老的副本", null);
    assertNotEquals(Identity.OLD_MAC, o.ident.get(Field.MAC));
    assertTrue(o.ident.follows() && o.ident.resetIds);
  }

  private static byte[] export(VmStore st, VmConfig c) throws Exception {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(st, c, null, o, null);
    return o.toByteArray();
  }

  @Test public void backupsCarryTheNumbers() throws Exception {
    VmStore st = StoreFixture.fresh();
    VmConfig c = StoreFixture.vm(st, "主力机", 1);
    c.ident = full();
    c.ident.resetIds = false;
    c.ident.renew(Field.SERIAL);
    c.save();
    byte[] z = export(st, c);
    VmConfig n = st.importBackup(new ByteArrayInputStream(z), null);
    assertTrue("这部手机上已经有一样的", n.renumbered);
    assertFalse(n.ident.clashes(c.ident));
    assertTrue("android_id 也要换，不然应用还是认成同一部", n.ident.resetIds && VmConfig.load(n.dir).ident.resetIds);
    assertEquals("Redmi K70", n.ident.get(Field.MARKET));
    String was = c.ident.forCopy().json().toString();
    st.delete(c);
    VmConfig m = st.importBackup(new ByteArrayInputStream(z), null);
    assertFalse(m.renumbered || m.ident.resetIds);
    assertEquals("换手机：和导出时是同一台", was, m.ident.json().toString());
    // 老虚拟机导出的、旧版 App 导出的：没有这一项
    m.ident = null;
    m.save();
    VmConfig k = st.importBackup(new ByteArrayInputStream(export(st, m)), null);
    assertTrue(!k.renumbered && k.ident.follows());
    assertNotEquals(Identity.OLD_MAC, k.ident.get(Field.MAC));
  }

  @Test public void aSnapshotDoesNotBringNumbersBack() throws Exception {
    VmStore st = StoreFixture.fresh();
    VmConfig c = StoreFixture.vm(st, "主力机", 1);
    SnapshotStore.take(st, c, "a", null);
    c.ident.renew(Field.SERIAL);
    c.ident.set(Field.NAME, "阳台那台");
    c.ident.nameDone = "阳台那台";
    c.save();
    String serial = c.ident.get(Field.SERIAL);
    SnapshotStore.restore(st, c, SnapshotStore.list(c).get(0), null, false, null);
    assertEquals(serial, c.ident.get(Field.SERIAL));
    assertEquals("设备名在 /data 里，退回去了，要再写一次", "", c.ident.nameDone);
  }

  /** 导出的是快照：里面的 /data 是那时的，后来写进去的设备名不算数，导入以后要再写一次 */
  @Test public void anExportedSnapshotGetsTheNameAgain() throws Exception {
    VmStore st = StoreFixture.fresh();
    VmConfig c = StoreFixture.vm(st, "主力机", 1);
    SnapshotStore.take(st, c, "a", null);
    c.ident.set(Field.NAME, "工作机");
    c.ident.nameDone = "工作机";
    c.save();
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(st, c, SnapshotStore.list(c).get(0), o, null);
    VmConfig n = st.importBackup(new ByteArrayInputStream(o.toByteArray()), null);
    assertEquals("工作机|", n.ident.get(Field.NAME) + "|" + n.ident.nameDone);
    assertNotNull(n.ident.nameScript());
    assertEquals("现在这台的不动", "工作机", c.ident.nameDone);
    assertNull("现在的样子导出来的，名字已经在里面", st.importBackup(new ByteArrayInputStream(export(st, c)), null).ident.nameScript());
  }

  // ---- 日志 ----

  /** 附加内核参数里自己写的序列号，和 init 把值写在引号里的那几种行 */
  @Test public void typedNumbersAreHiddenToo() {
    Set<String> t = Identity.typedSerials(Arrays.asList("loglevel=7", "vm.prop.ro.serialno=ABC123XYZ", "androidboot.serialno=\"Q-77\"", "vm.prop.ro.boot.serialno=1", "androidboot.serialno", ""));
    assertEquals(new HashSet<>(Arrays.asList("ABC123XYZ", "Q-77")), t);
    Identity.Mask k = Identity.Mask.of(Identity.legacy("vm3"), t), none = Identity.Mask.NONE;
    String h = Identity.HIDDEN;
    assertEquals("[ro.serialno]: [" + h + "] " + h + " " + h, k.hide("[ro.serialno]: [ABC123XYZ] Q-77 VMVM3"));
    for (Identity.Mask m : new Identity.Mask[] {k, none}) {
      String s = "init: Overriding previous property 'ro.serialno':'" + h + "' with new value '" + h + "'";
      assertEquals(s, m.hide("init: Overriding previous property 'ro.serialno':'ABC123XYZ' with new value '1'"));
      assertEquals(s, m.hide(s));
      assertEquals("init: Do not have permissions to set 'ro.boot.serialno' to '" + h + "' in property file '/vendor/build.prop': no",
          m.hide("init: Do not have permissions to set 'ro.boot.serialno' to 'ABC123XYZ' in property file '/vendor/build.prop': no"));
    }
    assertEquals("别的属性不动", "'ro.build.id':'A' with new value 'B'", none.hide("'ro.build.id':'A' with new value 'B'"));
  }

  @Test public void numbersAreTakenOutOfText() throws Exception {
    Identity x = full();
    String old = x.get(Field.SERIAL), s, m, i;
    x.renew(Field.SERIAL);
    s = x.get(Field.SERIAL);
    x.set(Field.MAC, "a6:1f:0a:0b:0c:3d");
    m = x.get(Field.MAC);
    i = x.get(Field.IMEI);
    Identity.Mask k = Identity.Mask.of(x);
    String in = "a " + s + " [" + old + "] " + m.toUpperCase() + " fe80::a41f:aff:fe0b:c3d/64 imei=" + i + " x a61f0a0b0c3d " + i.substring(0, 14) + " 完";
    String h = Identity.HIDDEN;
    assertEquals("a " + h + " [" + h + "] " + h + " fe80::" + h + "/64 imei=" + h + " x " + h + " " + h + " 完", k.hide(in));
    assertEquals("连着别的字的不是它", "X" + s, k.hide("X" + s));
    assertEquals("androidboot.serialno=" + h + " vec0:transport=bess,dst=/a,mac=" + h + " loglevel=4", Identity.Mask.NONE.hide("androidboot.serialno=VMVM3 vec0:transport=bess,dst=/a,mac=5a:94:ef:e4:0c:ee loglevel=4"));
    assertEquals("vmnet -mac " + h + " -L 1", Identity.Mask.NONE.hide("vmnet -mac 5a:94:ef:e4:0c:ee -L 1"));
    assertEquals("打过码的再打一次不变", k.hide(in), k.hide(k.hide(in)));
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    java.io.OutputStream c = k.stream(o);
    byte[] raw = ("系统 " + s + "\n").getBytes("UTF-8");
    c.write(raw);
    c.write(new byte[] {(byte) 0xff, 'z', '\n'});
    c.write(m.getBytes("UTF-8"));
    c.flush();
    ByteArrayOutputStream want = new ByteArrayOutputStream();
    want.write(("系统 " + h + "\n").getBytes("UTF-8"));
    want.write(new byte[] {(byte) 0xff, 'z', '\n'});
    want.write(h.getBytes("UTF-8"));
    assertArrayEquals(want.toByteArray(), o.toByteArray());
  }

  // ---- 开机后：脚本在本机 sh 里真跑 ----

  private static String run(GuestKit k, String script) throws Exception {
    GuestShell.Res r = k.sh().run(script, 20_000);
    assertEquals(r.errText(), 0, r.rc);
    return r.outText();
  }

  @Test public void theCheckNamesWhatDidNotChange() throws Exception {
    GuestKit k = new GuestKit(null);
    try {
      Identity x = some();
      x.set(Field.MODEL, "it's; `id`");
      k.fake("getprop", "case $1 in ro.product.model) echo \"it's; \\`id\\`\";; ro.product.brand) echo Redmi;; ro.product.manufacturer) echo Xiaomi;; ro.product.name|ro.product.device) echo vermeer;;"
          + " ro.product.marketname) echo 'Redmi K70';; ro.serialno) echo " + x.get(Field.SERIAL) + ";; esac");
      assertEquals("", run(k, x.checkScript(false, NONE, false, false)));
      x.renew(Field.SERIAL);
      x.set(Field.DEVICE, "other");
      assertEquals("bad=device\nbad=serial", run(k, x.checkScript(false, NONE, false, false)));
      Set<String> typed = Identity.typedProps(Arrays.asList("vm.prop.ro.product.device=q", "androidboot.serialno=ABC", "loglevel=4"));
      assertEquals("自己在附加参数里写的不算", "", run(k, x.checkScript(false, typed, false, false)));
      // 基带
      x.setModem(true);
      k.fake("sleep", "exit 0");
      k.fake("cmd", "echo " + x.get(Field.IMEI));
      assertEquals("", run(k, x.checkScript(false, typed, true, false)));
      k.fake("cmd", "echo 001001001234563");
      x.set(Field.IMEI, "001001007654324");
      assertEquals(null, Identity.wrong(Field.IMEI, x.get(Field.IMEI)));
      assertEquals("bad=imei", run(k, x.checkScript(false, typed, true, false)));
      k.fake("cmd", "echo null");
      assertEquals("unk=imei", run(k, x.checkScript(false, typed, true, false)));
    } finally {
      k.close();
    }
  }

  @Test public void theDeviceNameIsWrittenOnceAndTheUsersOwnStays() throws Exception {
    GuestKit k = new GuestKit(null);
    try {
      k.fake("getprop", "echo 'Pixel 8'");
      k.fake("timeout", "shift; exec \"$@\"");
      k.fake("settings", "[ $1 = put ] && { printf '%s\\n' \"$4\" >" + k.base + "/name; exit 0; }; cat " + k.base + "/name");
      Identity x = new Identity();
      x.renewAll();
      assertNull("什么都没改：不碰", x.nameScript());
      x.use(DeviceModels.find("pixel8"));
      for (String was : new String[] {"null", "sdk_gphone64_arm64", "Android SDK built for arm64"}) {
        k.put("name", was + "\n");
        assertEquals("name=Pixel 8", run(k, x.nameScript()));
        assertEquals("Pixel 8", k.guest("cat " + k.base + "/name").trim());
      }
      x.nameDone = "Galaxy S24";
      k.put("name", "Galaxy S24\n");
      assertEquals("换了型号，上次写的跟着换", "name=Pixel 8", run(k, x.nameScript()));
      k.put("name", "我改的\n");
      assertEquals("用户自己起的不动，说一声", "kept", run(k, x.nameScript()));
      assertEquals("我改的", k.guest("cat " + k.base + "/name").trim());
      // 恢复了快照：里面是以前选的机型
      for (String was : new String[] {"SM-S9210", "OnePlus 12"}) {
        k.put("name", was + "\n");
        assertEquals("name=Pixel 8", run(k, x.nameScript()));
      }
      // 系统自己的默认名不在单子上：build.prop 里原来的型号、市场名
      k.fake("cat", "case $1 in /system/*) printf 'ro.build.id=我改的\\nro.product.product.model=Their Phone\\nro.vendor.oplus.market.name=Their 12 Pro\\nro.product.product.model=Pixel 8\\n';; *) exec /bin/cat \"$@\";; esac");
      for (String was : new String[] {"Their Phone", "Their 12 Pro"}) {
        k.put("name", was + "\n");
        assertEquals("name=Pixel 8", run(k, x.nameScript()));
      }
      for (String was : new String[] {"Their", "我改的"}) {
        k.put("name", was + "\n");
        assertEquals("kept", run(k, x.nameScript()));
      }
      x.set(Field.NAME, "客厅 $HOME 'x'");
      assertEquals("name=客厅 $HOME 'x'", run(k, x.nameScript()));
      assertEquals("客厅 $HOME 'x'", k.guest("cat " + k.base + "/name").trim());
      x.nameDone = x.get(Field.NAME);
      assertNull("写过了", x.nameScript());
    } finally {
      k.close();
    }
  }
}
