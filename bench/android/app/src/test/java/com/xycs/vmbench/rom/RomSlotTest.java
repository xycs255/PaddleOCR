package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
    return rep.slot = RomSlot.of(f, rep);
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

  /** 一加 13、一加 15 的包和 v182 记下的、开机清单一字不差 */
  @Test
  public void onePlusIsExactlyAsInV182() throws Exception {
    RomPlanOldTest.same("op13", slot());
    clean();
    likePlr110();
    RomPlanOldTest.same("op15", slot());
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
    for (String s : l) assertTrue(s, s.matches("vmrom 1|end|(disk|empty|bind|overlay|disable|apex|vendor-ndk|prop|file|blank|feature-off|haptics|group|passwd) .+"));
    // zygote 找不到厂商指的那份配置就退出；空值才走原版自己找的路
    assertTrue(p, l.contains("prop media.settings.xml=") && l.contains("prop persist.sys.disable_rescue=true") && l.contains("prop pm.dexopt.boot-after-ota=skip") && l.contains("prop dalvik.vm.heapmaxfree=16m"));
    assertTrue(p, l.contains("file /mnt/vendor/my_company/etc/sysconfig/com.vm.components.xml <config>"
        + "<component-override package=\"com.oplus.battery\"><component class=\"com.oplus.battery.OplusBatteryService\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.oplus.battery\"><component class=\"com.oplus.performance.EapConfigReceiver\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.oplus.gesture\"><component class=\"com.oplus.gesture.server.ScreenOffGestureService\" enabled=\"false\"/></component-override></config>"));
    assertTrue(p, l.contains("file /mnt/vendor/my_company/decouping_wallpaper/default/vm 1") && l.contains("blank /system_ext/etc/criticallog_config.xml"));
    assertTrue(p, p.contains("\nfile /mnt/vendor/my_company/etc/extension/com.vm.oplus-feature.xml <oplus-config><unavailable-oplus-feature name=\"oplus.software.display.color_space_support\"/>"));
    assertTrue(l.size() < 256 && p.length() < 65536);
    // 挂载表里没有叠加的包（一加 13 就是），多不出一行来
    assertFalse(p, p.contains("\noverlay ") || p.contains("\ndisable "));
  }

  /** 要关的功能都在，不该关的不在；压日志只在减负时；来由不能张冠李戴 */
  @Test
  public void featuresAndQuietLogs() throws Exception {
    RomSlot s = slot();
    String on = s.plan(true, true), off = s.plan(false, true);
    for (String p : new String[] {on, off}) {
      for (String f : new String[] {"display.color_space_support", "display.truecolor_eyes_protection_2.0_enable", "display.game_color_space_support", "radio.virtualmodem_support"})
        assertTrue(f, p.contains("<unavailable-oplus-feature name=\"oplus.software." + f + "\"/>"));
      assertFalse(p, p.contains("colormode_support") || p.contains("sharpness_switch"));
      assertTrue(p, p.contains("\nfeature-off /my_product/vendor/etc/multimedia_display_feature_config.xml Sharpness\n"));  // rom.h 只认这个路径
      // rom.h 只认这一行，rom-test.sh 也照着它跑：换上了振动服务才登记，所以不能写在普通的功能文件里
      assertTrue(p, p.contains("\nhaptics /my_product/etc/vibrator/effect_waveform.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type\n"));
      assertEquals("只登记在那一行", 1, p.split("vibrator_lmvibrator", -1).length - 1);
      assertTrue(p.split("\n").length <= 256 && p.length() <= 64 << 10);
    }
    for (String l : new String[] {"\nprop log.tag.CompositionEngine=W\n", "\nprop log.tag.PerformanceManager=S\n"}) assertTrue(l, on.contains(l) && !off.contains(l));
    int n = 0;
    for (RomFix x : s.fixes(true, true)) {
      assertNotEquals(x.key, "没有写来由", x.why);
      if (!x.key.matches(".*virtualmodem_support|log\\.tag\\..*")) continue;
      n++;
      assertFalse(x.why, x.why.contains("蓝牙"));
    }
    assertEquals(3, n);
  }

  /** 一加那份的三栏：我们缺的分别落在该在的地方，照样能导入 */
  @Test
  public void whatWeLackFallsIntoTheThreeColumns() throws Exception {
    t.ext.put("framework/m.jar", RomKit.zip(false, "classes.dex", RomKit.b("dex\n035\0\"vendor$oplus$hardware$performance$IPerformance\0\"vendor$oplus$hardware$cryptoeng$ICryptoeng\0"
        + "\"vendor$oplus$hardware$displaycolorfeature$IDisplayColorFeature\0")));
    RomSlot s = slot();
    assertNull(s.why, s.why);
    said(rep);
    java.util.Map<String, RomReport.Item> by = new java.util.HashMap<>();
    for (RomReport.Item i : rep.items) by.put(i.id, i);
    assertEquals(RomReport.Fate.SELF, RomSlot.fate(by.get("gap.self")));
    assertEquals(by.get("gap.self").evidence.toString(), 4, by.get("gap.self").evidence.size());
    assertEquals(RomReport.Fate.BOOT, RomSlot.fate(by.get("gap.boot")));
    assertTrue(by.get("gap.boot").evidence.get(0).startsWith("vendor.oplus.hardware.performance："));
    assertNull(by.get("gap.none"));
    // 补不了的进第三栏，不单为它拦导入，但不能是绿的
    t.sys.put("system/framework/s.jar", RomKit.zip(false, "classes.dex", RomKit.b("dex\n035\0\"vendor$samsung$hardware$keymint$ISehKeyMint\0")));
    s = slot();
    assertNull(s.why, s.why);
    said(rep);
    assertEquals(RomReport.Result.YELLOW, rep.result);
    assertTrue(rep.headline, rep.headline.startsWith("有 1 样东西我们补不了"));
    assertEquals("gap.none", rep.of(RomReport.Fate.NO).get(0).id);
    assertTrue(rep.conclusion(), rep.conclusion().startsWith("可以导入") && rep.conclusion().contains("还有 1 处补不了。"));
  }

  // ---- 三栏、结论和能不能导入 ----

  private static RomReport with(RomReport r, List<RomReport.Item> l) {
    return new RomReport(RomRules.result(l, RomRules.TABLE), "h", r.system, r.model, r.android, r.sdk, r.format, r.bytes, r.parts, l, 1);
  }

  /** 报告怎么说和真的放不放行是同一个判断：每条规则、每种结论都试一遍。只有处理器和块大小拦得住，别的都让导入、照实写 */
  @Test
  public void theReportSaysWhatTheImportDoes() throws Exception {
    slot();
    RomFacts f = new RomFacts(pkg, RomKit.guard(), (w, n) -> { });
    f.gather();
    List<RomReport.Item> good = RomRules.run(f, RomRules.TABLE);
    good.removeIf(i -> i.state != RomReport.State.HAVE);
    int yes = 0, no = 0;
    for (RomRules.Rule x : RomRules.TABLE) for (RomReport.State st : RomReport.State.values()) {
      List<RomReport.Item> l = new ArrayList<>(good);
      l.removeIf(i -> i.id.equals(x.id));
      RomReport.Item it = new RomReport.Item(x.id, x.group, x.title, st, "t", new ArrayList<>());
      l.add(it);
      RomReport r = with(rep, l);
      r.slot = RomSlot.of(f, r);
      String at = x.id + " " + st;
      if (RomSlot.told(it)) assertEquals(at, RomReport.Result.YELLOW, r.result);
      boolean third = RomSlot.fate(it) == RomReport.Fate.NO, blocks = st == RomReport.State.CANNOT && Arrays.asList("pkg.abi", "pkg.block").contains(x.id);
      assertEquals(at, Arrays.asList("gap.none", "pkg.odd", "prop.place").contains(x.id) && st == RomReport.State.ADAPT, RomSlot.told(it));
      assertTrue(at, third || !blocks);
      if (st == RomReport.State.CANNOT) assertTrue(at, third && r.result == RomReport.Result.RED && (blocks || r.conclusion().endsWith("很可能开不了机。")));
      assertEquals(at, blocks, r.slot.why != null);
      assertEquals(at, !blocks, r.canImport());
      assertEquals(at, third ? 1 : 0, r.of(RomReport.Fate.NO).size());
      assertEquals(at, st == RomReport.State.HAVE || st == RomReport.State.INFO, RomSlot.fate(it) == null);
      said(r);
      if (blocks) no++;
      else yes++;
    }
    assertTrue(yes + " " + no, yes > 200 && no == 2);
  }

  /** 结论那一句和 slot 对得上；能导入的里有「处理不了」的，一定说出来有几处 */
  private static void said(RomReport r) {
    boolean ok = r.slot.why == null;
    assertEquals(ok, r.canImport());
    assertEquals(ok ? "可以导入" : "现在不能导入", r.verdict());
    int no = r.of(RomReport.Fate.NO).size();
    if (ok) assertEquals(r.conclusion(), no > 0, r.conclusion().contains("还有 " + no + " 处补不了。"));
    else assertEquals(r.slot.why + "。", r.because());
    String t = r.toText();
    assertTrue(t, t.startsWith("==ROM 检查==\n结论：" + r.conclusion() + "\n") && t.contains(ok ? "\n导入：可以试\n" : "\n导入：不能，" + r.slot.why + "\n"));
  }

  @Test
  public void theConclusionIsHonest() throws Exception {
    slot();
    said(rep);
    assertTrue(rep.conclusion(), rep.conclusion().matches("可以导入，解开后占 \\d+ MB。有 \\d+ 处不一样，App 会自己处理。还有 \\d+ 处要开机才知道。这个机型的 16.0.7 开到过桌面，还有不好用的地方。"));
    List<String> self = new ArrayList<>(), boot = new ArrayList<>();
    for (RomReport.Item i : rep.of(RomReport.Fate.SELF)) self.add(i.id);
    for (RomReport.Item i : rep.of(RomReport.Fate.BOOT)) boot.add(i.id);
    assertTrue(self.toString(), self.containsAll(Arrays.asList("vndk", "vndk.list", "pkg.parts", "pkg.blank")));
    assertTrue(boot.toString(), boot.contains("pkg.android"));  // 我们没有动它，不能说会处理
    // 别的版本、别的机型：照实说
    for (String[] c : new String[][] {{"V16.0.70", "CPH2649", "这个机型只有 16.0.7 开到过桌面，这一版没开过，不保证能到桌面。"}, {"V16.0.10", "CPH2649", "这个机型只有 16.0.7"},
        {"V16.0.7", "PLR110", "这个机型只有 16.0.10 开到过桌面"}, {"V16.0.10", "PLR110", "这个机型的 16.0.10 开到过桌面，还有不好用的地方。"}, {"V16.0.7", "PLK110", "还没在这个机型上开成过，不保证能到桌面。"}, {"V16.0.7", "CPH26490", "还没在这个机型上"}}) {
      t.parts.put("my_manifest", new RomKit.MemFs().put("build.prop", "ro.build.version.oplusrom=" + c[0] + "\nro.product.model=" + c[1] + "\n"));
      slot();
      said(rep);
      assertTrue(rep.conclusion(), rep.conclusion().contains(c[2]));
    }
    t.ext.rm("bin/hwservicemanager");
    slot();
    said(rep);
    assertTrue(rep.conclusion(), rep.conclusion().startsWith("可以导入，") && !rep.conclusion().contains("补不了"));  // 开机时补
    pkg.ota = false;
    again();
    said(rep);
    assertTrue(rep.conclusion(), rep.canImport());
    rep.slot = null;
    assertTrue(!rep.canImport() && rep.conclusion().contains("重新检查"));
  }

  /** 属性指到没有的文件：从包里一路走到开机清单 */
  @Test
  public void propsThatPointNowhereAreFixedAtBoot() throws Exception {
    String before = slot().plan(true, true);
    t.sys.put("system/build.prop", "ro.build.version.sdk=36\nro.build.version.release=16\nro.system.product.cpu.abilist=arm64-v8a\nmedia.settings.xml=/vendor/etc/media_profiles_vendor.xml\n");
    RomSlot s = slot();
    assertEquals(before, s.plan(true, true));  // 本来就一直写着
    said(rep);
    assertTrue(rep.toText(), rep.toText().contains("[prop.path] 属性指到的文件：1 个属性指到") && rep.toText().contains("→ 清空：相机录像的配置"));
    t.parts.put("my_product", new RomKit.MemFs().put("etc/build.prop", "ro.maker.fx=/odm/etc/audio_effects_x.xml\nro.frp.pst=/vendor/etc/audio_effects_x.xml\n"));
    s = slot();
    assertNull(s.why, s.why);
    assertEquals(before, s.plan(true, true).replace("prop ro.maker.fx=/vendor/etc/audio_effects.xml\n", ""));
    assertEquals(Arrays.asList("ro.frp.pst=/vendor/etc/audio_effects_x.xml"), s.propGaps());
    assertEquals(1, s.found().size());
  }

  /** 清单里的每一行都有来由，来由也不多出来 */
  @Test
  public void everythingWeDoHasAReason() throws Exception {
    likePlr110();
    t.sys.put("system/bin/old", RomRulesTest.arm32()).put("system/etc/init/old.rc", "service old /system/bin/old\n  class main\n");
    t.parts.put("my_product", new RomKit.MemFs().put("etc/build.prop", "ro.maker.fx=/odm/etc/audio_effects_x.xml\n"));
    RomSlot s = slot();
    assertNull(s.why, s.why);
    for (int k = 0; k < 4; k++) {
      java.util.TreeSet<String> plan = new java.util.TreeSet<>(), said = new java.util.TreeSet<>();
      for (String l : s.plan((k & 1) != 0, k > 1).split("\n")) {
        String[] w = l.split(" ", 2);
        if (l.matches("vmrom 1|end|bind .*|passwd .*")) continue;  // bind 跟着 disk、empty，passwd 跟着 group
        if (w[0].equals("prop")) plan.add("PROP " + w[1]);
        else if (w[0].equals("group")) plan.add("ADD group");
        else if (w[0].matches("disk|empty")) plan.add("MOUNT " + w[1].replaceAll(" .*|/mnt/vendor/", ""));
        else if (w[0].equals("overlay")) plan.add("MOUNT " + w[1].substring(0, w[1].indexOf(' ')));
        else if (w[0].equals("disable")) plan.add("SERVICE " + w[1]);
        else if (w[0].equals("apex")) plan.add("ADD vndk");
        else if (w[0].equals("vendor-ndk")) plan.add("ADD vendor-ndk");
        else if (w[0].equals("blank")) plan.add("FILE " + w[1]);
        else if (w[0].equals("haptics")) for (String x : w[1].substring(w[1].indexOf(' ') + 1).split(" ")) plan.add("FEATURE " + x);
        else if (w[0].equals("feature-off")) plan.add("FEATURE " + w[1].substring(w[1].indexOf(' ') + 1));
        else if (w[1].contains("decouping_wallpaper")) plan.add("FILE decouping_wallpaper/default/vm");
        else {
          assertEquals(l, "file", w[0]);
          java.util.regex.Matcher m = java.util.regex.Pattern.compile("package=\"([^\"]+)\"><component class=\"([^\"]+)\"|<disable pkg=\"([^\"]+)\"|<unavailable-oplus-feature name=\"([^\"]+)\"").matcher(w[1]);
          int n = 0;
          for (; m.find(); n++) plan.add(m.group(1) != null ? "COMPONENT " + m.group(1) + "/" + m.group(2) : m.group(3) != null ? "APP " + m.group(3) : "FEATURE " + m.group(4));
          assertTrue(l, n > 0);
        }
      }
      java.util.Set<String> ids = new java.util.HashSet<>();
      for (RomFix x : s.fixes((k & 1) != 0, k > 1)) {
        said.add(x.kind + " " + x.key + (x.kind == RomFix.Kind.PROP ? "=" + x.value : ""));
        assertTrue(x.toString(), ids.add(x.id()) && !x.why.contains("没有写来由") && x.why.length() > 3 && !x.what.endsWith("。") && !x.why.endsWith("。"));
        assertTrue(x.toString(), x.from != RomFix.From.LEAN || (k & 1) != 0);
      }
      assertEquals(plan, said);
    }
    assertTrue(s.fixes(true, false).get(0).toString(), s.fixes(true, false).get(0).toString().startsWith("把 ro.maker.fx 指到 /vendor/etc/audio_effects.xml（从包里看出来；来由：音效清单"));
  }

  // ---- 挂载表里的叠加 ----

  /** 一加 15 那一代（PLR110 也是）的挂载表：my_* 直接挂在根目录，后面九行叠加。名字和选项照公开的那份写的 */
  private static final String NEW_TABLE;

  static {
    StringBuilder b = new StringBuilder("# 注释\nsystem /system erofs ro wait,slotselect,avb=vbmeta_system,logical,first_stage_mount\n/dev/block/zram0 none swap defaults zramsize=50%\n");
    for (String n : "my_product my_manifest my_bigball my_company my_preload my_region my_stock".split(" ")) for (String fs : new String[] {"ext4 ro,barrier=1", "erofs ro"})
      b.append(n).append(" /").append(n).append(' ').append(fs).append(" wait,slotselect,logical,first_stage_mount,nofail\n");
    for (String d : "app priv-app lib64 lib".split(" ")) {
      b.append("overlay-overlay /product/").append(d).append(" overlay ro,seclabel,noatime,redirect_dir=nofollow,userxattr,lowerdir=");
      for (String n : "my_region my_preload my_product my_stock".split(" ")) b.append('/').append(n).append('/').append(d).append(':');
      b.append("/product/").append(d).append(" overlayfs_remove_missing_lowerdir\n");
    }
    for (String d : "product/etc/permissions product/framework product/media/audio/ui system_ext/media/audio/ringtones system_ext/media/audio/notifications".split(" "))
      b.append("overlay-overlay /").append(d).append(" overlay ro,seclabel,redirect_dir=nofollow,userxattr,lowerdir=/my_product/product_overlay/").append(d.substring(d.indexOf('/') + 1))
          .append(":/").append(d).append(" overlayfs_remove_missing_lowerdir\n");
    NEW_TABLE = b.toString();
  }

  /** 它的 init 会叠哪几处，照 16.0.10 的 libfs_mgr.so 里那几条写的（一加 13 和一加 15 的一样）。前后是别的字符串 */
  static byte[] libfs(String names) throws Exception {
    StringBuilder b = new StringBuilder("\177ELF\0" + names.replace(' ', '\0') + "\0/mnt/vendor\0/mnt/vendor/my_product/product_overlay/\0/mnt/vendor/my_company\0");
    for (String d : "app overlay priv-app lib64 lib".split(" ")) {
      for (String n : "my_region my_preload my_product my_heytap my_stock my_engineering".split(" ")) if (!d.startsWith("lib") || !n.equals("my_engineering")) b.append("/mnt/vendor/").append(n).append('/').append(d).append(':');
      b.append("/product/").append(d).append('\0');
    }
    // 样子差一点的都不算：没有前面那段的、别的目录的、夹着别的
    b.append("/my_region/x:/product/x\0/mnt/vendor/my_product/etc/felica:/vendor/etc/felica\0/mnt/vendor/my_a/x:/mnt/vendor/my_b/y:/product/x\0/mnt/vendor/my_a/z:/product/zz\0/mnt/vendor/my_a/w w:/product/w w");
    return b.toString().getBytes("ISO-8859-1");
  }

  private static final String RECORD = "_Z33fs_mgr_mount_overlayfs_record_allv", SUBDIR = "_Z39fs_mgr_product_subdir_overlay_mount_allv";

  private void init(String names) throws Exception {
    t.sys.put("system/lib64/libfs_mgr.so", libfs(names));
  }

  /** 照 PLR110 的样子：直接挂的 my_*、九行叠加、四个 32 位的后台程序、my_preload 和 my_company 包里没有 */
  private void likePlr110() throws Exception {
    for (String n : "my_region my_stock".split(" ")) {
      t.sys.mkdir(n);
      t.parts.put(n, new RomKit.MemFs().put("app/A" + n + "/a.apk", "x"));
    }
    t.parts.put("my_product", new RomKit.MemFs().put("etc/build.prop", "ro.oplus.x=1\n").put("app/B/b.apk", "x").put("product_overlay/framework/x.jar", "x"));
    t.parts.put("my_manifest", new RomKit.MemFs().put("build.prop", "ro.build.version.oplusrom=V16.0.10\nro.product.model=PLR110\n"));
    fstab = NEW_TABLE;
    RomRulesTest.oplus32(t);
  }

  @Test
  public void aRomLikePlr110CanBeImported() throws Exception {
    String before = slot().plan(true);
    likePlr110();
    init(RECORD + " " + SUBDIR);
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertEquals(RomReport.Result.YELLOW, rep.result);
    assertTrue(rep.toText(), rep.toText().contains("\n导入：可以试\n"));
    RomSlot r = RomSlot.parse(s.text());
    assertEquals(s.text(), r.text());
    String p = r.plan(true);
    assertEquals(s.plan(true), p);
    // 那九行它自己的 init 会做，清单里一行也没有：我们先挂了 /product/lib64 的话，init 整组不叠，/product/overlay 就没人管了
    assertFalse(p, p.contains("\noverlay "));
    // my_* 挂在 init 去找的地方，再绑到根目录
    for (String n : "my_product my_region my_stock".split(" ")) assertTrue(p, p.contains("\ndisk " + n + " /mnt/vendor/" + n + "\n") && p.contains("\nbind /mnt/vendor/" + n + " /" + n + "\n"));
    // 除了多出来的分区和要停的 32 位服务，和老的那种一个字也不差
    String stop = "disable /system_ext/etc/init/wfd.rc sigmahal\ndisable /system_ext/etc/init/wfd.rc wfdservice\n";
    assertTrue(p, p.contains("bind /mnt/vendor/my_stock /my_stock\n" + stop + "apex vndksrc "));
    assertEquals(before, p.replace(stop, "").replaceAll("(?m)^(disk|bind) .*my_(region|stock)\n", ""));
    assertEquals(NINE, s.facts.get("overlay"));
    // 事实照原样记下
    assertEquals(Arrays.asList("my_product /my_product", "my_manifest /my_manifest", "my_bigball /my_bigball", "my_company /my_company", "my_preload /my_preload",
        "my_region /my_region", "my_stock /my_stock"), s.facts.get("mount"));
    assertEquals(10, s.facts.get("init-overlay").size());
    assertTrue(s.note(), s.note().contains("它自己的 init 会叠 10 处") && !s.note().contains("由 vinit") && !s.note().contains("没有照做"));
    // 报告里说的和开机时做的是一回事
    RomReport.Item m = said("pkg.mounts");
    assertEquals("它自己的 init 叠 10 处，my_* 单独挂上", m.text);
    assertFalse(m.evidence.toString(), m.evidence.toString().contains("没看到怎么叠"));
    assertTrue(m.evidence.toString(), m.evidence.contains("单独挂上：my_bigball、my_manifest、my_product、my_region、my_stock"));
    assertEquals(RomReport.Fate.SELF, RomSlot.fate(m));
    assertNull(said("pkg.unmounted"));
    // 有照做不了的：另外列一条，开机才知道
    fstab += "o /product/etc/x overlay lowerdir=/odm/etc/x:/my_product/etc/x:/product/etc/x check\n";
    s = slot();
    assertNull(s.why, s.why);
    assertEquals("它自己的 init 叠 10 处，App 照挂载表叠 1 处，my_* 单独挂上", said("pkg.mounts").text);
    assertEquals(Arrays.asList("/product/etc/x 里的 /odm/etc/x"), said("pkg.unmounted").evidence);
    assertEquals(RomReport.Fate.BOOT, RomSlot.fate(said("pkg.unmounted")));
  }

  private RomReport.Item said(String id) {
    for (RomReport.Item i : rep.items) if (i.id.equals(id)) return i;
    return null;
  }

  /** 来由分开写：有真机日志的才说真机日志 */
  @Test
  public void onlyWhatWasSeenIsCalledSeen() throws Exception {
    for (RomFix x : slot().fixes(true, true)) {
      if (x.key.equals("com.oplus.battery/com.oplus.battery.OplusBatteryService")) assertTrue(x.why, x.why.contains("真机日志"));
      if (x.key.contains("EapConfigReceiver")) assertTrue(x.why, x.why.contains("真机日志") && !x.why.contains("没有崩过的记录"));
    }
  }

  /** 挂载表里那九行 */
  private static final List<String> NINE = new ArrayList<>();

  static {
    for (String d : "app priv-app lib64 lib".split(" ")) NINE.add("/product/" + d + " /my_region/" + d + ":/my_preload/" + d + ":/my_product/" + d + ":/my_stock/" + d + ":/product/" + d);
    for (String d : "/product/etc/permissions /product/framework /product/media/audio/ui /system_ext/media/audio/ringtones /system_ext/media/audio/notifications".split(" "))
      NINE.add(d + " /my_product/product_overlay" + d.substring(d.indexOf('/', 1)) + ":" + d);
  }

  private List<String> planned(RomSlot s) {
    List<String> l = new ArrayList<>();
    for (String x : s.plan(true).split("\n")) if (x.startsWith("overlay ")) l.add(x.substring(8));
    return l;
  }

  /** 它的 init 不会叠的才由 vinit 叠：照挂载表，再补上表里没有的 /product/overlay */
  @Test
  public void vinitOverlaysOnlyWhatInitDoesNot() throws Exception {
    likePlr110();
    String over = "/product/overlay /my_product/cust/CN/overlay:/my_region/overlay:/my_preload/overlay:/my_product/overlay:/my_stock/overlay:/product/overlay";
    t.parts.put("my_manifest", new RomKit.MemFs().put("build.prop", "ro.build.version.oplusrom=V16.0.10\nro.oplus.pipeline.region=CN\n"));
    List<String> all = new ArrayList<>(NINE);
    all.add(1, over);
    RomSlot s = slot();  // 没有那个库
    assertEquals(all, planned(s));
    assertTrue(s.plan(true), s.plan(true).contains("bind /mnt/vendor/my_stock /my_stock\noverlay /product/app "));
    assertTrue(s.note(), s.note().contains("由 vinit 叠 10 处") && !s.note().contains("它自己的 init 会叠"));
    init("x");  // 有库，没有那两个函数
    assertEquals(all, planned(slot()));
    init(SUBDIR);
    assertEquals(all.subList(0, 5), planned(slot()));
    init(RECORD);
    assertEquals(NINE.subList(4, 9), planned(slot()));
    // 开关关了前一组。写在原来的 vendor 里的不算，我们不用那个 vendor
    init(RECORD + " " + SUBDIR);
    t.vendor.put("build.prop", "ro.oplus.disable.overlay.mount=true\n");
    assertEquals(new ArrayList<String>(), planned(slot()));
    t.parts.put("my_product", new RomKit.MemFs().put("build.prop", "ro.oplus.disable.overlay.mount=true\nro.oplus.pipeline.region=../x\n"));
    t.parts.put("my_manifest", new RomKit.MemFs().put("build.prop", "ro.build.version.oplusrom=V16.0.10\n"));
    all.set(1, over.replace("/my_product/cust/CN/overlay:", ""));
    assertEquals(all.subList(0, 5), planned(slot()));
    // 表里自己写了 /product/overlay 的不补；app 那条是换掉、不是叠的也不补
    fstab += "o /product/overlay overlay lowerdir=/my_stock/overlay:/product/overlay check\n";
    assertEquals(Arrays.asList(NINE.get(0), NINE.get(1), NINE.get(2), NINE.get(3), "/product/overlay /my_stock/overlay:/product/overlay"), planned(slot()));
    assertEquals(Arrays.asList("/product/app /my_a/app:/my_b/app"), RomMounts.todo(Arrays.asList("/product/app /my_a/app:/my_b/app"), new ArrayList<>(), "CN", new ArrayList<>()));
    // 只换最后那一段目录名，名字里碰巧有 /app 的不动
    assertEquals("/product/overlay /my_product/apps/overlay:/product/overlay", RomMounts.todo(Arrays.asList("/product/app /my_product/apps/app:/product/app"), new ArrayList<>(), "", new ArrayList<>()).get(1));
    // 补出来的不合规矩（多一层就 33 层）也不能让 vinit 停机
    StringBuilder b = new StringBuilder("/product/app ");
    for (int i = 0; i < 31; i++) b.append("/my_").append(i).append("/app:");
    assertEquals(1, RomMounts.todo(Arrays.asList(b + "/product/app"), new ArrayList<>(), "CN", new ArrayList<>()).size());
    assertEquals(2, RomMounts.todo(Arrays.asList(b + "/product/app"), new ArrayList<>(), "", new ArrayList<>()).size());
  }

  /** 和 init 会叠的不是一回事的照样要挂；只有 /product/lib64 不行，挂了 init 就整组不叠 */
  @Test
  public void rowsInitWouldNotDoAreKept() throws Exception {
    init(RECORD + " " + SUBDIR);
    fstab += "o /product/app overlay lowerdir=/my_bigball/app:/my_product/app:/product/app check\no /product/lib64 overlay lowerdir=/my_bigball/lib64:/product/lib64 check\n"
        + "o /product/lib overlay lowerdir=/mnt/vendor/my_product/lib:/product/lib check\n/my_product/priv-app /product/priv-app none bind wait\n"
        + "o /product/framework overlay lowerdir=/my_product/product_overlay/framework:/my_product/framework check\no /product/media/audio/ringtones overlay lowerdir=/my_product/product_overlay/media/audio/ringtones:/product/media/audio/ringtones check\n";
    RomSlot s = slot();
    assertEquals(Arrays.asList("/product/app /my_bigball/app:/my_product/app:/product/app", "/product/priv-app /my_product/priv-app", "/product/framework /my_product/product_overlay/framework:/my_product/framework",
        "/product/media/audio/ringtones /my_product/product_overlay/media/audio/ringtones:/product/media/audio/ringtones"), planned(s));
    assertTrue(s.note(), s.note().contains("由 vinit 叠 4 处") && s.note().contains("没有照做的 /product/lib64"));
  }

  @Test
  public void whatInitOverlaysIsReadFromItsLibrary() throws Exception {
    List<String> l = RomMounts.init(libfs(RECORD + " " + SUBDIR), false);
    assertEquals(10, l.size());
    assertEquals("/product/app /my_region/app:/my_preload/app:/my_product/app:/my_heytap/app:/my_stock/app:/my_engineering/app:/product/app", l.get(0));
    assertEquals("/product/lib /my_region/lib:/my_preload/lib:/my_product/lib:/my_heytap/lib:/my_stock/lib:/product/lib", l.get(4));
    assertEquals("/system_ext/media/audio/notifications /my_product/product_overlay/media/audio/notifications:/system_ext/media/audio/notifications", l.get(9));
    assertEquals(5, RomMounts.init(libfs(RECORD + " " + SUBDIR), true).size());
    assertTrue(RomMounts.init(new byte[0], false).isEmpty() && RomMounts.init((RECORD + "\0/mnt/vendor/my_a/app:/product/app").getBytes("UTF-8"), false).isEmpty());  // 断在一半的
    // 有函数，可它找的不是这个目录
    byte[] other = new String(libfs(RECORD + " " + SUBDIR), "ISO-8859-1").replace("my_product/product_overlay/", "my_product/other_overlay/").getBytes("ISO-8859-1");
    assertEquals(l.subList(0, 5), RomMounts.init(other, false));
  }

  private List<String> over(String rows) throws Exception {
    String was = fstab;
    fstab += rows;
    RomSlot s = slot();
    fstab = was;
    assertNull(s.why, s.why);
    return planned(s);
  }

  @Test
  public void oneOddRowDoesNotRefuseTheRom() throws Exception {
    // 只剩一层的绑定、挂到系统目录里的 my_*、几张表里写重了的、写法不同的同一个地方
    assertEquals(Arrays.asList("/system/other /mnt/vendor/my_product", "/product/x /my_bigball", "/product/y /system/z"), over(
        "/mnt/vendor/my_product /system/other none bind,ro wait\nmy_bigball /product/x erofs ro wait,logical\nmy_bigball /product/x ext4 ro wait,logical\n/system/z /product/y none bind wait\n"));
    assertEquals(Arrays.asList("/product/a /my_product/a:/product/a"), over(
        "overlay /system/product/a overlay ro,lowerdir=//my_product/./a:/my_product/a/:/product/a check\noverlay /product/a overlay lowerdir=/my_product/a:/product/a check\n"));
    // 芯片那边的、/data 里的来源我们没有：去掉那一层，别的照叠。都没有就不叠
    assertEquals(Arrays.asList("/product/b /my_product/b:/product/b"), over(
        "o /product/b overlay lowerdir=/odm/b:/data/b:/my_product/b:/product/b check\no /product/c overlay lowerdir=/odm/c:/vendor/c check\no /product/d overlay lowerdir=/odm/d:/product/d check\n"));
    // 挂到系统外面去的不挂，记下来
    fstab += "o /mnt/x overlay lowerdir=/my_product/a:/my_product/b check\nmy_product /mnt/oplus/p erofs ro wait\no /my_company/etc overlay lowerdir=/my_product/a:/my_company/etc check\n";
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertEquals(Arrays.asList("/mnt/x", "/mnt/oplus/p", "/my_company/etc"), s.facts.get("unmounted"));
    assertFalse(s.plan(true).contains("overlay "));
    assertTrue(s.note(), s.note().contains("没有照做的 /mnt/x、/mnt/oplus/p"));
  }

  /** 真做不到的：说清楚是哪一处，复制出去的有整张表 */
  @Test
  public void mountsWeCannotDoAreSaid() throws Exception {
    String was = fstab;
    StringBuilder many = new StringBuilder("/my_product/0");
    for (int i = 1; i < 33; i++) many.append(":/my_product/").append(i);
    for (String[] c : new String[][] {{"o / overlay lowerdir=/my_product/a:/ check", "/：要换掉整个根目录"}, {"o /system overlay lowerdir=/my_product/a:/system check", "/system：要换掉整个 system"},
        {"o /product/a$b overlay lowerdir=/my_product/a:/product/a check", "/product/a$b：路径太长，或者有特殊的字符"}, {"o /product/a overlay lowerdir=/my_product/a\\b:/product/a check", "/my_product/a\\b：路径"},
        {"o none overlay lowerdir=/my_product/a:/product/a check", "none：不是绝对路径"}, {"o /product/a overlay lowerdir=" + many + " check", "/product/a：叠了 33 层"},
        {"o /product/" + "a".repeat(200) + " overlay lowerdir=/my_product/a:/my_product/b check", "路径太长"}}) {
      fstab = was + c[0] + "\n";
      left(c[1]);
    }
    fstab = was + "o /product/a overlay lowerdir=" + many.substring(0, many.lastIndexOf(":")) + " check\n";
    assertNull(slot().why);
    // 选项加起来内核只收一页
    StringBuilder wide = new StringBuilder("/my_product/0");
    for (int i = 1; i < 26; i++) wide.append(":/my_product/").append(i).append("a".repeat(150));
    fstab = was + "o /product/a overlay lowerdir=" + wide + " check\n";
    left("/product/a：来源的路径加起来太长");
    fstab = was + "o /product/a overlay lowerdir=" + wide.substring(0, wide.length() - 700) + " check\n";
    assertNull(slot().why);
    for (int last : new int[] {152, 153}) {  // vinit 给每个来源前面加 /newroot，也要算进去：正好 4000 和多一个字
      StringBuilder l = new StringBuilder();
      for (int i = 10; i < 35; i++) l.append(i == 10 ? "" : ":").append("/my_product/").append(i).append("a".repeat((i == 34 ? last : 151) - 14));
      fstab = was + "o /product/a overlay lowerdir=" + l + " check\n";
      assertEquals(last == 152, slot().all("overlay").contains("/product/a " + l));
    }
    fstab = was + "overlay /vendor/lib64 overlay lowerdir=/odm/a:/vendor/lib64 check\n";  // 芯片那边的用不到
    assertNull(slot().why);
    StringBuilder rows = new StringBuilder(was);
    for (int i = 0; i < 300; i++) rows.append("o /product/d").append(i).append(" overlay lowerdir=/my_product/a:/product/d").append(i).append(" check\n");
    fstab = rows.toString();
    // 太多的：能放几处放几处，后面的写出来。开关全开也要装得下
    RomSlot big = slot();
    assertNull(big.why, big.why);
    int rest = 0;
    for (String l : big.all("unmounted")) if (l.endsWith("（挂载清单放不下）")) rest++;
    assertTrue("" + rest, rest > 50 && big.all("overlay").size() == 300 - rest && big.all("unmounted").get(big.all("unmounted").size() - 1).equals("/product/d299（挂载清单放不下）"));
    assertTrue(big.plan(true, true).split("\n").length <= 256 && big.plan(true, true).contains("\noverlay /product/d0 ") && !big.plan(true, true).contains("/product/d299 "));
    assertEquals(big.text(), RomSlot.parse(big.text()).text());
    // 差一点就满的
    int[] n = {0, 300};
    while (n[1] - n[0] > 1) {
      int mid = (n[0] + n[1]) / 2;
      rows = new StringBuilder(was);
      for (int i = 0; i < mid; i++) rows.append("o /product/d").append(i).append(" overlay lowerdir=/my_product/a:/product/d").append(i).append(" check\n");
      fstab = rows.toString();
      RomSlot s = slot();
      boolean all = s.all("overlay").size() == mid;
      n[all ? 0 : 1] = mid;
      assertTrue(mid + "", s.plan(true, true).split("\n").length <= 256 && s.plan(true, true).length() <= 64 << 10);
    }
    assertTrue(n[0] + "", n[0] > 50);
  }

  /** 做不到的这一处：记下来，写在检查结果里，不拦导入 */
  private void left(String say) throws Exception {
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertTrue(say + s.all("unmounted"), String.join("|", s.all("unmounted")).contains(say));
    assertFalse(say, s.plan(true, true).contains("\noverlay "));
    for (RomReport.Item i : rep.items) if (i.id.equals("pkg.unmounted")) assertTrue(say + i.evidence, String.join("|", i.evidence).contains(say));
  }

  @Test
  public void theWholeTableIsCopied() throws Exception {
    likePlr110();
    fstab += "o   /system \t overlay lowerdir=/my_product/a:/system check\n";
    slot();
    t.sys.block = 16384;  // 真的用不了的
    refused("16 KB", again());
    String c = rep.refusal();
    assertTrue(c, c.startsWith("==厂商包不能导入==\n原因：这个包是给 16 KB 内核做的，虚拟机挂不上，请换成 4 KB 的包\n"));
    assertTrue(c, c.contains("机型：PLR110\n") && c.contains("\n[/vendor/etc/fstab.qcom]\n") && c.endsWith("\no /system overlay lowerdir=/my_product/a:/system check\n"));
    for (String l : NEW_TABLE.split("\n")) assertEquals(l, !l.startsWith("#"), c.contains("\n" + l + "\n"));
    assertTrue(rep.toText().contains("\n导入：不能，这个包是给 16 KB"));
    // 太长的有个头，剪贴板放不下几 MB
    for (int i = 0; i < 1500; i++) fstab += "x" + i + " /data/" + "y".repeat(200) + " ext4 ro wait\n";
    slot();
    assertTrue(rep.refusal().length() < 201_000 && rep.refusal().contains("后面的省略了"));
  }

  /** ROM 文件被改过：不在规矩里的不放进清单，不能让 vinit 停机 */
  @Test
  public void badMountFactsAreLeftOut() throws Exception {
    String s = slot().text(), p = RomSlot.parse(s).plan(true);
    for (String bad : new String[] {"/vendor/a /my_a", "/system /my_a", "/product/../vendor /my_a", "/product/a /my_a:", "/product/a /data/a", "/product/a", "/product/a /my_a /my_b", "/my_company/a /my_a:/my_b",
        "/product/a /my_a:/proc/self/fd/3", "/product//a /my_a", "/product/a. /my_a:/vendor"})
      assertEquals(bad, p, RomSlot.parse(s.replace("end\n", "overlay " + bad + "\nend\n")).plan(true));
    assertTrue(RomSlot.parse(s.replace("end\n", "overlay /product/a. /my_a:/mnt/vendor/my_b/c\nend\n")).plan(true).contains("\noverlay /product/a. /my_a:/mnt/vendor/my_b/c\n"));
  }

  /** 真会起来的 32 位服务：清单里停掉它 */
  @Test
  public void services32AreStopped() throws Exception {
    t.sys.put("system/bin/old", RomRulesTest.arm32()).put("system/etc/init/old.rc", "service old /system/bin/old\n  class main\nservice off /system/bin/old\n  disabled\n");
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertTrue(s.plan(true), s.plan(true).contains("\ndisable /system/etc/init/old.rc old\napex "));
    assertEquals(1, s.plan(true).split("\ndisable ", -1).length - 1);
    for (String bad : new String[] {"/vendor/etc/init/a.rc a", "/system/etc/init/../a.rc a", "/system/etc/init/a.rc a/b", "/system/etc/init/a.rc", "/system/etc/init/" + "a".repeat(200) + ".rc a", "/system/x/etc/init/a.rc a"})
      assertEquals(bad, s.plan(true), RomSlot.parse(s.text().replace("end\n", "stop32 " + bad + "\nend\n")).plan(true));
  }

  /** 开发者选项「厂商系统减负」：动画最低一档、停一批用不上的应用、少写两种日志。关着就都没有，别的一字不差 */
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
    // 减负关着只剩因为没有蓝牙而停的那一个
    on.set(on.indexOf(head + xml), head + "<app><disable pkg=\"com.heytap.accessory\" priority=\"1\"/></app>");
    assertTrue(on.remove("prop persist.sys.oplus.anim_level=4"));
    // 停了 obrain，等 ocenter 的那个就要一起关掉
    assertTrue(pkg.contains("com.oplus.obrain") && on.remove("prop persist.sys.ocenter.enable=false"));
    assertTrue(on.remove("prop log.tag.CompositionEngine=W") && on.remove("prop log.tag.PerformanceManager=S"));
    assertEquals(off, on);
  }

  /**
   * 「没有这个硬件」不随减负：关着也说没有基带、也断掉那两处等待。ocenter 那条还是减负的：减负关着时它要连的东西是真的在跑。
   * vm.base=0（NO_TRUTH）退回 v187：减负关着就一样都没有；开着的一字不差
   */
  @Test
  public void whatIsNotThereIsSaidEitherWay() throws Exception {
    RomSlot s = slot();
    java.util.Set<String> old = Collections.singleton(RomSlot.NO_TRUTH);
    List<String> truth = Arrays.asList("prop ro.radio.noril=true", "blank /system/lib64/lib_oplus_security.so", "blank /system_ext/bin/minidumpreader",
        "file /mnt/vendor/my_company/etc/config/com.vm.apps.xml <app><disable pkg=\"com.heytap.accessory\" priority=\"1\"/></app>");
    assertEquals(s.plan(true), s.plan(true, false, old));
    List<String> off = new ArrayList<>(Arrays.asList(s.plan(false).split("\n"))), was = Arrays.asList(s.plan(false, false, old).split("\n"));
    for (String t : truth) assertTrue(t, !was.contains(t) && off.remove(t));
    assertEquals(was, off);
    assertFalse(was.toString(), was.toString().contains("ocenter") || was.toString().contains("com.vm.apps.xml"));
    for (boolean lean : new boolean[] {false, true}) for (boolean skip : new boolean[] {false, true}) {
      int n = 0;
      for (RomFix x : s.fixes(lean, false, skip ? old : Collections.emptySet())) for (String t : RomSlot.TRUTH) if (t.equals(x.key) || t.startsWith(x.key + "=")) {
        n++;
        assertEquals(skip ? RomFix.From.LEAN : RomFix.From.MAKER, x.from);
      }
      assertEquals(lean || !skip ? 4 : 0, n);
    }
  }

  /** 厂商写死的联网检测地址盖过设置：减负开着关着都要停，只停这一份，说明里不能说成应用或者假装有网 */
  @Test
  public void theMakersProbeAddressesGoAway() throws Exception {
    String line = "file /mnt/vendor/my_company/etc/config/com.vm.net.xml <app><disable pkg=\"com.google.android.networkstack.overlay\" priority=\"1\"/></app>";
    for (int k = 0; k < 4; k++) {
      String p = slot().plan((k & 1) != 0, k > 1);
      assertEquals(p, 2, ("\n" + p).split("\n" + java.util.regex.Pattern.quote(line) + "\n", -1).length);
      assertEquals("没有别的地方提它", 2, p.split("networkstack", -1).length);
    }
    int n = 0;
    for (RomFix x : slot().fixes(false, false)) if (x.key.equals("com.google.android.networkstack.overlay")) {
      n++;
      assertEquals(RomFix.From.MAKER, x.from);
      assertTrue(x.why, x.why.contains("手机试过能通的") && x.why.contains("虚拟机自己去连"));
    }
    assertEquals(1, n);
  }

  /** 按电源键不等那个没有的诊断服务：跟减负没有关系，四种开关都要有。旁边那个开关（saupwk_en）会打开统计，不许写 */
  @Test
  public void thePowerKeyDoesNotWait() throws Exception {
    for (int k = 0; k < 4; k++) {
      String p = slot().plan((k & 1) != 0, k > 1);
      assertEquals(p, 2, p.split("\nprop persist\\.sys\\.saupwk_test=true\n", -1).length);
      assertEquals("没有别的地方提它", 2, p.split("saupwk", -1).length);
      assertFalse(p, p.contains("saupwk_en"));
      int n = 0;
      for (RomFix x : slot().fixes((k & 1) != 0, k > 1)) if (x.key.equals("persist.sys.saupwk_test")) {
        n++;
        assertEquals(RomFix.From.MAKER, x.from);
        assertEquals("true", x.value);
        assertTrue(x.why, x.why.contains("5 秒") && x.why.contains("真机日志"));
      }
      assertEquals(1, n);
    }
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

  /** 线刷包和 OTA 一样判断：拿得出来就能导入 */
  @Test
  public void otherFormatsAreTheSame() throws Exception {
    String was = slot().text();
    pkg.ota = false;
    RomSlot s = again();
    assertNull(s.why, s.why);
    assertEquals(was, s.text());
  }

  /** 真的用不了的：处理器不对、块太大、太旧、读不出来、只带了一部分。一句话说清是什么包、换成什么 */
  @Test
  public void whatCannotWorkIsRefused() throws Exception {
    t.sys.put("system/bin/app_process64", RomKit.elf(62, "", "libc.so"));
    refused("x86", slot());
    clean();
    t.sys.put("system/bin/app_process64", RomRulesTest.arm32());
    refused("不是 64 位的", slot());
    clean();
    t.sys.put("system/lib64/libui.so", RomRulesTest.arm32());  // 混进来一个别的，不等于整个系统都是
    String w = slot().why;
    assertTrue(w, w == null && rep.toText().contains("不是 arm64 的"));
    clean();
    t.ext.block = 16384;
    refused("16 KB", slot());
    clean();
    t.sys.put("system/build.prop", "ro.build.version.sdk=28\nro.system.product.cpu.abilist=arm64-v8a\n");
    refused("安卓 9 或更早", slot());
    clean();
    t.sys.rm("system/build.prop");  // 没写版本，有 init：还是安卓，让导入
    t.sys.put("system/bin/init", RomKit.elf(183, "", "libc.so"));
    assertNull(slot().why);
    clean();
    t.sys.rm("system/build.prop");  // 版本写在别的分区里
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "ro.build.version.sdk=36\n"));
    assertNull(slot().why);
    clean();
    t.sys.rm("system/build.prop");  // 名字叫 system，里面不是安卓
    refused("没有安卓系统", slot());
    clean();
    slot();
    RomPackage.Part p = pkg.parts.get("my_manifest");  // 截断的、校验对不上的镜像
    p.fs = null;
    p.why = "文件不完整";
    refused("分区 my_manifest 读不出来：文件不完整", again());
    slot();
    pkg.parts.get("system_ext").src = null;
    refused("分区 system_ext 读不出来", again());
    slot();
    pkg.partial = true;
    assertNull(again().why);
    pkg.parts.remove("system_ext");
    refused("只带要更新的分区，缺 system_ext，请换成完整的包", again());
    pkg.partial = false;
    assertNull(again().why);
  }

  /** 多半开不了机的、没查到的：照样导入，写得清清楚楚 */
  @Test
  public void redAndUnknownAreSaid() throws Exception {
    t.sys.rm("system/etc/selinux/mapping/34.0.cil");
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertEquals(RomReport.Result.RED, rep.result);
    assertEquals("sel.map", s.fact("cannot"));
    assertTrue(s.note(), s.note().contains("，补不了的 sel.map"));
    assertTrue(rep.conclusion(), rep.conclusion().endsWith("很可能开不了机。"));
    clean();
    t.sys.put("system/lib64/libui.so", new byte[100]);
    s = slot();
    assertNull(s.why, s.why);
    assertEquals(RomReport.Result.UNKNOWN, rep.result);
  }

  /** 有 my_* 又多一个别的分区：my_* 照旧，多的那个另外挂 */
  @Test
  public void oplusWithOneMorePart() throws Exception {
    String was = slot().plan(true, true);
    t.sys.mkdir("vgc");
    t.parts.put("vgc", new RomKit.MemFs().put("etc/build.prop", "c=1\n"));
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertTrue(s.oplus());
    assertEquals(was, s.plan(true, true).replace("part vgc /vgc may\n", ""));
    assertTrue(s.plan(true, true).contains("\nbind /mnt/vendor/my_product /my_product\npart vgc /vgc may\n"));
  }

  /** 记录里写不下的名字：不用它，写出来。要是写进去，导进来以后系统库里就看不到、也删不掉 */
  @Test
  public void oddPartNamesAreLeftOut() throws Exception {
    for (String n : new String[] {"my_Region", "my_a.b", "my_" + "a".repeat(38)}) {
      String was = fstab;
      add(n);
      RomSlot s = slot();
      assertNull(s.why, s.why);
      assertFalse(s.names().contains(n));
      assertNotNull(RomSlot.parse(s.text()));
      assertTrue(rep.toText(), rep.toText().contains(n + "：名字不合规矩"));
      t.parts.remove(n);
      t.sys.rm(n);
      fstab = was;
    }
    add("my_" + "a".repeat(37));
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertTrue(s.names().contains("my_" + "a".repeat(37)));
    assertNotNull(RomSlot.parse(s.text()));
  }

  /** 线刷包、super 里没有写校验：记一个减号，解开时只能核对大小 */
  @Test
  public void aPartWithoutAChecksumIsNoted() throws Exception {
    slot();
    pkg.parts.get("my_bigball").sha = null;
    RomSlot s = again();
    assertNull(s.why, s.why);
    assertTrue(s.text(), s.text().contains("\npart my_bigball 1048576 -\n"));
    RomSlot r = RomSlot.parse(s.text());
    assertEquals(s.text(), r.text());
    assertEquals("", r.parts.get(3).sha);
    assertNull(RomSlot.parse(s.text().replace("1048576 -\n", "1048576 --\n")));
  }

  /** 少了 my_* 里的一个：那里挂空目录。my_company 尤其不能少，我们的属性和小文件都写在里面 */
  @Test
  public void missingPartsAreBlank() throws Exception {
    slot();
    pkg.parts.remove("product");
    assertNull(again().why);
    slot();
    pkg.parts.remove("my_bigball");
    RomSlot s = again();
    assertNull(s.why, s.why);
    assertEquals(Arrays.asList("my_bigball", "my_company", "my_preload"), s.blank);
    assertTrue(s.plan(true).contains("\nempty /mnt/vendor/my_bigball\n") && s.plan(true).contains("\nbind /mnt/vendor/my_bigball /my_bigball\n"));
    // 官方包里占着名字、没有内容的也一样
    slot();
    RomPackage.Part p = pkg.parts.get("my_bigball");
    p.size = 0;
    p.fs = null;
    p.src = null;
    s = again();
    assertNull(s.why, s.why);
    assertTrue(s.blank.contains("my_bigball") && !s.names().contains("my_bigball"));
  }

  /** 盘不够：先让不认识的，再让另外叠上去的，再让 my_* 里不要紧的；谷歌的三个不让。让出来的 my_* 挂空目录 */
  @Test
  public void tooManyPartsLeaveSomeOut() throws Exception {
    int room = RomKnow.DISKS - RomKnow.OUR_DISKS;
    for (int i = 0; i < room - 6; i++) add("my_z" + i);
    assertEquals(room, slot().names().size());
    t.sys.mkdir("vgc").mkdir("prism");
    t.parts.put("vgc", new RomKit.MemFs().put("a", "b"));
    t.parts.put("prism", new RomKit.MemFs().put("a", "b"));
    t.parts.remove("my_z0");
    RomSlot s = slot();
    assertTrue(s.names().toString(), s.names().contains("prism") && !s.names().contains("vgc") && s.names().size() == room);
    assertTrue(rep.toText(), rep.toText().contains("vgc：盘不够放"));
    add("my_z0");
    add("my_engineering");
    s = slot();
    assertNull(s.why, s.why);
    assertEquals(room, s.names().size());
    assertFalse(s.names().toString(), s.names().contains("prism") || s.names().contains("vgc") || s.names().contains("my_engineering"));
    assertTrue(s.blank.contains("my_engineering"));
    for (int i = 20; i < 40; i++) add("my_z" + i);
    s = slot();
    assertNull(s.why, s.why);
    assertTrue(s.names().size() == room && s.names().subList(0, 3).equals(Arrays.asList("system", "system_ext", "product")));
  }

  private void add(String n) throws Exception {
    t.sys.mkdir(n);
    t.parts.put(n, new RomKit.MemFs().put("etc/build.prop", "d=1\n"));
    fstab += n + " /mnt/vendor/" + n + " erofs ro wait,logical\n/mnt/vendor/" + n + " /" + n + " none bind,ro wait\n";
  }

  /** 会处理的只有名单里那几样；多出一样没见过的归「处理不了」 */
  @Test
  public void fixesWeDoNotDoAreSaid() throws Exception {
    assertEquals(RomReport.Fate.NO, RomSlot.fate(new RomReport.Item("what.ever", RomReport.Group.SCREEN, "x", RomReport.State.FIX, "x", new ArrayList<>())));
  }

  /** 没有 hwservicemanager：开机时补。计划里不写，只多挂一块盘；自带 VNDK 34 的也要挂 */
  @Test
  public void hwservicemanagerIsLent() throws Exception {
    RomSlot a = slot();
    assertFalse(a.needsHidl());
    String plan = a.plan(false);
    t.ext.rm("bin/hwservicemanager");
    RomSlot b = slot();
    assertNull(b.why);
    assertTrue(b.needsHidl() && b.needsBase());
    assertEquals(plan, b.plan(false));
    List<String> self = new ArrayList<>(), no = new ArrayList<>();
    for (RomReport.Item i : rep.of(RomReport.Fate.SELF)) self.add(i.id);
    for (RomReport.Item i : rep.of(RomReport.Fate.NO)) no.add(i.id);
    assertTrue(self.toString(), self.contains("hwsm"));
    assertEquals(new ArrayList<String>(), no);
    RomSlot c = RomSlot.parse(b.text().replace("need-vndk 34\n", ""));
    assertTrue(!c.needsVndk() && c.needsHidl() && c.needsBase());
    assertFalse(RomSlot.parse(a.text().replace("need-vndk 34\n", "")).needsBase());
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
    assertEquals((s.bytes() + 4096) * 2, at[1]);
    assertEquals(at[1], at[0]);
    assertEquals(6, to.listFiles(File::isFile).length);
    assertTrue("modem 全是零，不算", RomStage.more(to).isEmpty());
    assertEquals("all", s.keeps());
    for (String n : s.names()) {
      assertArrayEquals(n, RomSamples.image(n), Files.readAllBytes(new File(to, n + ".img").toPath()));
      assertEquals(s.size(n), new File(to, n + ".img").length());
    }
    assertEquals(7, u.notes.size());  // 六个分区，另外留下的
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
