package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 能不能导入、导入时记下什么、开机时拼出什么样的挂载清单，还有照着记下的把包解开 */
public class RomSlotTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private RomRulesTest t;
  private RomPackage pkg;
  private RomReport rep;
  private String fstab;

  /** 照一加 13 的 OxygenOS 16 包的样子：缺 VNDK 34，my_company、my_preload 只有空目录 */
  @Before
  public void clean() throws Exception {
    t = new RomRulesTest();
    t.clean();
    t.sys.put("system/build.prop", "ro.build.version.sdk=36\nro.build.version.release=16\nro.system.product.cpu.abilist=arm64-v8a\n");
    for (String n : "my_product my_manifest my_bigball my_company my_preload".split(" ")) t.sys.mkdir(n);
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "a=1\n"));
    t.parts.put("my_product", new RomKit.MemFs().put("etc/build.prop", "ro.oplus.x=1\n"));
    t.parts.put("my_manifest", new RomKit.MemFs().put("build.prop", "ro.build.version.oplusrom=V16.0.7\nro.product.model=CPH2649\n"));
    t.parts.put("my_bigball", new RomKit.MemFs().put("etc/build.prop", "b=1\n"));
    t.ext.rm("apex/com.android.vndk.v34.apex");
    t.ext.put("apex/com.android.other.apex", RomKit.apex("com.android.other"));
    t.ext.put("etc/vintf/manifest.xml", "<manifest version=\"8.0\" type=\"framework\"><vendor-ndk><version>33</version></vendor-ndk></manifest>");
    t.vendor.put("etc/group", "vendor_launcher::2988:\nvendor_pay::5123:\nroot::0:\nvendor_bad::0:\nvendor_x::5001:a,b\n");
    t.vendor.put("etc/passwd", "vendor_launcher::2988:2988::/:/bin/sh\nvendor_evil::0:0::/:/bin/sh\nvendor_gid::5002:0::/:/bin/sh\n");
    fstab = "system /system erofs ro wait,logical\n";
    for (String n : "my_product my_manifest my_bigball my_company my_preload".split(" "))
      fstab += n + " /mnt/vendor/" + n + " erofs ro wait,logical,nofail\n/mnt/vendor/" + n + " /" + n + " none bind,ro wait,nofail\n";
  }

  private RomSlot slot() throws Exception {
    t.vendor.put("etc/fstab.qcom", fstab);
    pkg = RomPackage.of(t.parts, RomKit.guard());
    pkg.ota = true;
    pkg.id = "abc123";
    for (RomPackage.Part p : pkg.parts.values()) {
      p.src = Src.of(new byte[8]);
      p.sha = new byte[32];
    }
    return again();
  }

  private RomSlot again() throws Exception {
    RomFacts f = new RomFacts(pkg, RomKit.guard(), (w, n) -> { });
    f.gather();
    List<RomReport.Item> l = RomRules.run(f, RomRules.TABLE);
    rep = RomCheck.report(f, l, RomRules.result(l, RomRules.TABLE), 1);
    return RomSlot.of(f, rep);
  }

  @Test
  public void aRomLikeOnePlus13CanBeImported() throws Exception {
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertEquals(RomReport.Result.YELLOW, rep.result);
    assertEquals(Arrays.asList("system", "system_ext", "product", "my_bigball", "my_manifest", "my_product"), s.names());
    assertEquals(Arrays.asList("my_company", "my_preload"), s.blank);
    assertTrue(s.needsVndk());
    assertEquals("CPH2649 · ColorOS / OxygenOS / realme UI V16.0.7", s.title());
    assertEquals(36, s.sdk());
    // 写成文件再读回来，一个字都不差；清单也一样
    RomSlot r = RomSlot.parse(s.text());
    assertEquals(s.text(), r.text());
    assertEquals(s.plan(true), r.plan(true));
    assertEquals(s.title(), r.title());
    assertTrue(s.note(), s.note().contains("包里的 VNDK none") && !s.note().contains("special"));
  }

  /** 和 android/vinit/rom.h 的约定：一个字一个字对 */
  @Test
  public void thePlanIsWhatVinitReads() throws Exception {
    String p = slot().plan(true);
    List<String> l = new ArrayList<>(Arrays.asList(p.split("\n")));
    assertEquals("vmrom 1", l.get(0));
    assertEquals("end", l.get(l.size() - 1));
    assertTrue(p.endsWith("end\n"));
    assertTrue(p, p.startsWith("vmrom 1\n"
        + "disk my_bigball /mnt/vendor/my_bigball\ndisk my_manifest /mnt/vendor/my_manifest\ndisk my_product /mnt/vendor/my_product\n"
        + "empty /mnt/vendor/my_company\nempty /mnt/vendor/my_preload\n"
        + "bind /mnt/vendor/my_bigball /my_bigball\nbind /mnt/vendor/my_company /my_company\nbind /mnt/vendor/my_manifest /my_manifest\n"
        + "bind /mnt/vendor/my_preload /my_preload\nbind /mnt/vendor/my_product /my_product\n"
        + "apex vndksrc /system/apex/com.android.vndk.current.apex /system_ext/apex com.android.vndk.v34.apex\nvendor-ndk 34\n"
        + "prop ro.soc.model=vsoc_arm64\n"));
    for (byte b : p.getBytes("UTF-8")) assertTrue(b == '\n' || b >= 0x20 && b < 0x7f);  // 纯 ASCII
    for (String s : l) assertTrue(s, s.matches("vmrom 1|end|(disk|empty|bind|apex|vendor-ndk|prop|file|blank|group|passwd) .+"));
    // zygote 找不到厂商指的那份配置就退出；空值才走原版自己找的路
    assertTrue(p, l.contains("prop media.settings.xml=") && l.contains("prop persist.sys.disable_rescue=true") && l.contains("prop pm.dexopt.boot-after-ota=skip") && l.contains("prop dalvik.vm.heapmaxfree=16m"));
    assertTrue(p, l.contains("file /mnt/vendor/my_company/etc/sysconfig/com.vm.components.xml <config>"
        + "<component-override package=\"com.oplus.battery\"><component class=\"com.oplus.battery.OplusBatteryService\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.oplus.battery\"><component class=\"com.oplus.performance.EapConfigReceiver\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.oplus.gesture\"><component class=\"com.oplus.gesture.server.ScreenOffGestureService\" enabled=\"false\"/></component-override></config>"));
    assertTrue(p, l.contains("file /mnt/vendor/my_company/decouping_wallpaper/default/vm 1") && l.contains("blank /system_ext/etc/criticallog_config.xml"));
    assertTrue(p, p.contains("\nfile /mnt/vendor/my_company/etc/extension/com.vm.oplus-feature.xml <oplus-config><unavailable-oplus-feature name=\"oplus.software.display.color_space_support\"/>"));
    assertTrue(l.size() < 256 && p.length() < 65536);
  }

  /** 开发者选项「厂商系统减负」：动画最低一档、说没有基带、停一批用不上的应用、少等两处。关着就都没有，别的一字不差 */
  @Test
  public void leanStopsAppsAndAnimations() throws Exception {
    RomSlot s = slot();
    List<String> on = new ArrayList<>(Arrays.asList(s.plan(true).split("\n"))), off = Arrays.asList(s.plan(false).split("\n"));
    on.removeIf(l -> l.contains("/com.vm.boot.xml "));  // 见 RomCalmTest
    String head = "file /mnt/vendor/my_company/etc/config/com.vm.apps.xml ", xml = null;
    for (String l : on) if (l.startsWith(head)) xml = l.substring(head.length());
    assertNotNull(xml);
    org.w3c.dom.Document d = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new java.io.ByteArrayInputStream(xml.getBytes("UTF-8")));
    assertEquals("app", d.getDocumentElement().getTagName());
    org.w3c.dom.NodeList n = d.getDocumentElement().getChildNodes();
    List<String> pkg = new ArrayList<>();
    for (int i = 0; i < n.getLength(); i++) {
      org.w3c.dom.Element e = (org.w3c.dom.Element) n.item(i);
      assertEquals("disable", e.getTagName());
      assertEquals("1", e.getAttribute("priority"));
      pkg.add(e.getAttribute("pkg"));
    }
    assertEquals(Arrays.asList(RomSlot.APPS_OFF), pkg);
    assertEquals(16, new java.util.HashSet<>(pkg).size());
    for (String p : pkg) {
      assertTrue(p, p.matches("[a-z.]+"));
      for (String no : "subsys athena exsystemservice romupdate android.phone systemui launcher statistics blur google inputmethod settings packageinstaller".split(" ")) assertFalse(p, p.contains(no));
    }
    assertTrue(on.remove(head + xml) && on.remove("prop persist.sys.oplus.anim_level=4") && on.remove("prop ro.radio.noril=true"));
    // 停了 obrain，等 ocenter 的那个就要一起关掉
    assertTrue(pkg.contains("com.oplus.obrain") && on.remove("prop persist.sys.ocenter.enable=false"));
    assertTrue(on.remove("blank /system/lib64/lib_oplus_security.so") && on.remove("blank /system_ext/bin/minidumpreader"));
    assertEquals(off, on);
  }

  /** 同一个属性写两次，后一次说了算，前面那次就是白写 */
  @Test
  public void propsAreWrittenOnce() {
    List<String> names = new ArrayList<>();
    for (String[] a : new String[][] {RomSlot.PROPS, RomSlot.LEAN_PROPS}) for (String p : a) names.add(p.substring(0, p.indexOf('=')));
    assertEquals(names.size(), new java.util.HashSet<>(names).size());
    List<String> l = Arrays.asList(RomSlot.PROPS);
    assertTrue(l.contains("persist.sys.assert.panic=false") && l.contains("ro.kernel.watermark_scale_factor=100"));
  }

  /** 组的编号决定虚拟机里谁有什么权限：root、别的系统组不能从包里带进来 */
  @Test
  public void onlyVendorGroupsAreTaken() throws Exception {
    String p = slot().plan(true);
    assertTrue(p, p.contains("group vendor_launcher::2988:\ngroup vendor_pay::5123:\ngroup vendor_x::5001:\ngroup vendor_saures::2989:\n"));
    assertTrue(p, p.contains("passwd vendor_launcher::2988:2988::/:/bin/sh\npasswd vendor_saures::2989:2989::/:/bin/sh\n"));
    assertFalse(p, p.contains("root") || p.contains("bad") || p.contains("evil") || p.contains("vendor_gid"));
  }

  @Test
  public void whatTheRomHasIsNotAddedAgain() throws Exception {
    t.ext.put("apex/com.android.vndk.v34.apex", RomKit.apex("com.android.vndk.v34"));
    t.ext.put("etc/vintf/manifest.xml", "<manifest version=\"8.0\" type=\"framework\"><vendor-ndk><version>34</version></vendor-ndk></manifest>");
    t.sys.put("my_x", "x");
    t.parts.put("my_product", new RomKit.MemFs().put("special/build.prop", "a=1\n"));
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertFalse(s.needsVndk());
    assertFalse(s.plan(true).contains("apex ") || s.plan(true).contains("vendor-ndk"));
    assertTrue(s.note().contains("special"));
  }

  @Test
  public void theApexGoesWhereInitLooks() throws Exception {
    t.ext.rm("apex/com.android.other.apex");
    assertTrue(slot().plan(true).contains(" /system/apex com.android.vndk.v34.apex\n"));
  }

  // ---- 不能导入的，都要说为什么 ----

  private void refused(String say, RomSlot s) {
    assertNotNull("应该不能导入：" + say, s.why);
    assertTrue(s.why, s.why.contains(say));
    assertTrue(s.names().isEmpty());
  }

  @Test
  public void otherFormatsAreRefused() throws Exception {
    slot();
    pkg.ota = false;
    refused("payload.bin", again());
  }

  @Test
  public void redAndUnknownAreRefused() throws Exception {
    t.sys.rm("system/etc/selinux/mapping/34.0.cil");
    refused("红", slot());
    clean();
    t.sys.put("system/lib64/libui.so", new byte[100]);
    refused("没有结论", slot());
  }

  @Test
  public void otherMakersAreRefused() throws Exception {
    for (String n : "my_product my_manifest my_bigball".split(" ")) t.parts.remove(n);
    for (String n : "my_product my_manifest my_bigball my_company my_preload".split(" ")) t.sys.rm(n);
    fstab = "system /system erofs ro wait,logical\n";
    refused("别家的还没有做", slot());
    t.parts.put("mi_ext", new RomKit.MemFs().put("etc/build.prop", "c=1\n"));
    refused("别家的还没有做", slot());
  }

  /** 记录里写不下的名字：导进来以后系统库里看不到、也删不掉 */
  @Test
  public void oddPartNamesAreRefused() throws Exception {
    for (String n : new String[] {"my_Region", "my_a.b", "my_" + "a".repeat(38)}) {
      String was = fstab;
      add(n);
      refused("别家的还没有做", slot());
      t.parts.remove(n);
      t.sys.rm(n);
      fstab = was;
    }
    add("my_" + "a".repeat(37));
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertNotNull(RomSlot.parse(s.text()));
  }

  @Test
  public void aPartWithoutAChecksumIsRefused() throws Exception {
    slot();
    pkg.parts.get("my_bigball").sha = null;
    refused("my_bigball 的校验", again());
  }

  @Test
  public void missingPartsAreRefused() throws Exception {
    slot();
    pkg.parts.remove("product");
    assertNotNull(again().why);
  }

  /** 最多 16 块盘：包里 12 个加我们的 4 个正好 */
  @Test
  public void tooManyPartsAreRefused() throws Exception {
    for (int i = 0; i < 6; i++) add("my_z" + i);
    assertNull(slot().why);
    add("my_z6");
    refused("分区太多", slot());
  }

  private void add(String n) throws Exception {
    t.sys.mkdir(n);
    t.parts.put(n, new RomKit.MemFs().put("etc/build.prop", "d=1\n"));
    fstab += n + " /mnt/vendor/" + n + " erofs ro wait,logical\n/mnt/vendor/" + n + " /" + n + " none bind,ro wait\n";
  }

  @Test
  public void mountsWeCannotDoAreRefused() throws Exception {
    String was = fstab;
    fstab += "overlay /product/overlay overlay lowerdir=/my_product/a:/product/overlay check\n";
    refused("还不会挂", slot());
    fstab = was + "/mnt/vendor/my_product /system/other none bind,ro wait\n";
    refused("还不会挂", slot());
    fstab = was + "overlay /vendor/lib64 overlay lowerdir=/odm/a:/vendor/lib64 check\n";  // 芯片那边的用不到
    assertNull(slot().why);
  }

  /** 会处理的只有名单里那几样；多出一样没见过的，导入了也开不了，不如先说 */
  @Test
  public void fixesWeDoNotDoAreRefused() throws Exception {
    t.ext.rm("bin/hwservicemanager");
    refused("hwservicemanager", slot());
  }

  // ---- ROM 文件 ----

  @Test
  public void brokenFactsAreNotRead() throws Exception {
    String s = slot().text();
    assertNotNull(RomSlot.parse(s));
    for (String bad : new String[] {"", "x", s.replace("vmrom-facts 1", "vmrom-facts 2"), s.replace("end\n", ""), s.substring(0, s.length() / 2),
        s.replace("part system ", "part ../system "), s.replace("part my_bigball ", "part my_bigball x"), s.replace("blank my_company", "blank ../../x"), "vmrom-facts 1\nid x\nend\n"})
      assertNull(bad, RomSlot.parse(bad));
  }

  // ---- 解开 ----

  private RomSlot of(byte[] ota) throws Exception {
    return RomSamples.oplusReport(ota).slot();
  }

  private void run(File f, RomSlot s, File to, RomUnpack u, RomUnpack.Progress p) throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      u.run(r.getChannel(), "x.zip", s, to, p);
    }
  }

  @Test
  public void unpacksWhatWasChecked() throws Exception {
    byte[] b = RomSamples.oplusOta();
    File ota = RomKit.file(dir.getRoot(), "a.zip", b), to = dir.newFolder();
    long[] at = new long[2];
    RomUnpack u = new RomUnpack(3, null);
    RomSlot s = of(b);
    run(ota, s, to, u, (part, d, all) -> {
      synchronized (at) {
        at[0] = Math.max(at[0], d);
        at[1] = all;
      }
    });
    assertEquals(s.bytes() * 2, at[1]);
    assertEquals(at[1], at[0]);
    assertEquals(6, to.list().length);  // modem 不要
    for (String n : s.names()) {
      assertArrayEquals(n, RomSamples.image(n), Files.readAllBytes(new File(to, n + ".img").toPath()));
      assertEquals(s.size(n), new File(to, n + ".img").length());
    }
    assertEquals(6, u.notes.size());
    assertArrayEquals(b, Files.readAllBytes(ota.toPath()));
  }

  @Test
  public void anotherPackageIsRefused() throws Exception {
    byte[] b = RomSamples.oplusOta();
    File other = RomKit.file(dir.getRoot(), "b.zip", RomSamples.ota()), to = dir.newFolder();
    try {
      run(other, of(b), to, new RomUnpack(1, null), (p, d, a) -> { });
      fail();
    } catch (java.io.IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("不是同一个"));
    }
    assertEquals(0, to.list().length);
  }

  @Test
  public void cancelStopsTheUnpacking() throws Exception {
    byte[] b = RomSamples.oplusOta();
    RomUnpack u = new RomUnpack(2, null);
    try {
      run(RomKit.file(dir.getRoot(), "c.zip", b), of(b), dir.newFolder(), u, (p, d, a) -> u.cancel());
      fail();
    } catch (RomException e) {
      assertEquals(RomException.Kind.CANCELLED, e.kind);
    }
  }
}
