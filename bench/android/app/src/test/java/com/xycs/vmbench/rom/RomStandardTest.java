package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/** 标准布局（系统这边只有 system、system_ext、product）的包：什么样的能导入，开机清单里有什么、没有什么。包是编的 */
public class RomStandardTest {
  private RomRulesTest t;
  private RomPackage pkg;
  private RomReport rep;
  private String fstab;

  /** 照用户给的魅族 22（安卓 16）那张挂载表的样子写：三个普通的逻辑分区，另外几处是芯片和厂商自己的 */
  private static final String TABLE = "# 注释\n"
      + "system /system erofs ro wait,slotselect,avb=vbmeta_system,logical,first_stage_mount\n"
      + "system_ext /system_ext erofs ro wait,slotselect,avb=vbmeta_system,logical,first_stage_mount\n"
      + "product /product erofs ro wait,slotselect,avb=vbmeta_system,logical,first_stage_mount\n"
      + "vendor /vendor erofs ro wait,slotselect,avb,logical,first_stage_mount\nodm /odm erofs ro wait,slotselect,avb,logical,first_stage_mount\n"
      + "/dev/block/by-name/vm-bootsys /product/vm-system ext4 ro,nosuid,nodev,barrier=1 wait,slotselect,nofail\n"
      + "/dev/block/by-name/vm-persist /mnt/product/vm-persist ext4 noatime,nosuid,nodev wait,check,nofail\n"
      + "/dev/block/by-name/logfs /logfs vfat rw wait,nofail\n/dev/block/by-name/mzlogfs /mzlogfs ext4 rw wait,nofail\n"
      + "/dev/block/bootdevice/by-name/persist /mnt/vendor/persist ext4 noatime wait\n/dev/block/by-name/metadata /metadata ext4 noatime wait,first_stage_mount\n"
      + "/dev/block/bootdevice/by-name/userdata /data f2fs noatime latemount,wait,fileencryption=aes-256-xts\n"
      + "/dev/block/bootdevice/by-name/misc /misc emmc defaults defaults\n/dev/block/zram0 none swap defaults zramsize=50%\n"
      + "/devices/platform/soc/*.sdhci/mmc_host* /storage/sdcard1 vfat nosuid wait,voldmanaged=sdcard1:auto\n";

  @Before
  public void clean() throws Exception {
    t = new RomRulesTest();
    t.clean();
    t.sys.put("system/build.prop", "ro.build.version.sdk=36\nro.build.version.release=16\nro.system.product.cpu.abilist=arm64-v8a\nmedia.settings.xml=/vendor/etc/media_profiles_vendor.xml\n");
    t.sys.put("system/etc/sysconfig/a.xml", "<config/>");
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "ro.product.product.model=MEIZU 22\nro.product.product.brand=meizu\nro.flyme.published=true\n").put("etc/sysconfig/x.xml", "<config/>"));
    t.vendor.put("etc/group", "root::0:\n");
    t.parts.put("odm", new RomKit.MemFs().put("etc/build.prop", "o=1\n"));
    fstab = TABLE;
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

  private RomSlot good() throws Exception {
    RomSlot s = slot();
    assertNull(s.why, s.why);
    return s;
  }

  private String item(String id) {
    for (RomReport.Item i : rep.items) if (i.id.equals(id)) return i.state + " " + i.text + " " + i.evidence;
    return "没有这一条";
  }

  // ---- 能导入的 ----

  @Test
  public void aStandardPackageCanBeImported() throws Exception {
    RomSlot s = good();
    assertEquals(RomReport.Result.YELLOW, rep.result);
    assertFalse(s.oplus());
    assertEquals(Arrays.asList("system", "system_ext", "product"), s.names());
    assertTrue(s.blank.isEmpty());
    assertEquals("/product/etc/sysconfig", s.fact("sysconfig"));
    assertTrue(s.title(), s.title().contains("MEIZU 22") && s.title().contains("Flyme"));
    // 没有挂的照实写；手机芯片那边的、哪个系统都有的不提
    assertEquals(Arrays.asList("/product/vm-system", "/mnt/product/vm-persist", "/logfs", "/mzlogfs"), s.all("unmounted"));
    assertTrue(item("pkg.unmounted"), item("pkg.unmounted").contains("有 4 处 App 不会挂"));
    assertTrue(s.note(), s.note().contains("3 个分区，标准布局（在手机上只有魅族 22 的 Flyme（安卓 16）到过桌面，还有不好用的地方）") && s.note().contains("挂载表里没有照做的 /product/vm-system、"));
    // 结论照实说
    assertTrue(rep.conclusion(), rep.conclusion().startsWith("可以导入，") && rep.conclusion().contains("在手机上只有魅族 22 的 Flyme（安卓 16）到过桌面，还有不好用的地方，不保证能到桌面。") && !rep.conclusion().contains("开到过桌面，还有不好用"));
    RomSlot r = RomSlot.parse(s.text());
    assertEquals(s.text(), r.text());
    assertFalse(r.oplus());
    assertEquals(s.plan(true, true), r.plan(true, true));
  }

  /** 魅族的包和 v182 记下的、开机清单一字不差；另一份是标准布局里能碰到的全占上 */
  @Test
  public void flymeIsExactlyAsInV182() throws Exception {
    RomPlanOldTest.same("flyme", slot());
    t.ext.rm("apex/com.android.vndk.v34.apex");
    t.ext.put("apex/com.android.other.apex", RomKit.apex("com.android.other"));
    t.ext.put("etc/vintf/manifest.xml", "<manifest version=\"8.0\" type=\"framework\"><vendor-ndk><version>33</version></vendor-ndk></manifest>");
    t.vendor.put("etc/group", "vendor_x::5001:a,b\n").put("etc/passwd", "vendor_x::5001:5001::/:/bin/sh\n");
    t.sys.put("system/bin/old", RomRulesTest.arm32()).put("system/etc/init/old.rc", "service old /system/bin/old\n  class main\n");
    fstab += "overlay /product/app overlay ro,lowerdir=/system_ext/app:/product/app wait\n";
    t.sys.put("system/build.prop", "ro.build.version.sdk=36\nro.build.version.release=16\nro.system.product.cpu.abilist=arm64-v8a\nro.maker.fx=/odm/etc/audio_effects_x.xml\n");
    RomPlanOldTest.same("flyme-more", slot());
  }

  /** 和 android/vinit/rom.h 的约定，一字不差。没有一行是 OPLUS 的 */
  @Test
  public void theWholePlan() throws Exception {
    RomSlot s = good();
    String props = "prop ro.product.first_api_level=34\nprop ro.mediaserver.64b.enable=true\nprop media.settings.xml=\nprop persist.sys.disable_rescue=true\n"
        + "prop pm.dexopt.boot-after-ota=skip\nprop pm.dexopt.boot-after-mainline-update=skip\n"
        + "prop dalvik.vm.heapstartsize=16m\nprop dalvik.vm.heapgrowthlimit=256m\nprop dalvik.vm.heaptargetutilization=0.5\nprop dalvik.vm.heapminfree=8m\nprop dalvik.vm.heapmaxfree=16m\n"
        + "prop ro.kernel.watermark_scale_factor=100\nprop ro.setupwizard.mode=DISABLED\nprop ro.hwui.use_vulkan=false\nprop debug.renderengine.backend=skiaglthreaded\n"
        + "prop debug.sf.enable_hwc_vds=false\nprop ro.logd.size=4M\nprop debug.hwui.renderer=skiagl\nprop pinner.pin_camera=false\nprop pinner.pin_webview_size=0\n";
    // 魅族的三个组件，见 RomSlot.STANDARD_OFF
    String off = "file /product/etc/sysconfig/com.vm.components.xml <config><component-override package=\"com.meizu.earphone\"><component class=\"com.meizu.earphone.biz.devicecontrol.TWSControlService\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.meizu.smarthome\"><component class=\"com.meizu.smarthome.AndroidDevicesService\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.flyme.auto.launcherflow\"><component class=\"com.flyme.auto.launcherflow.LauncherFlowService\" enabled=\"false\"/></component-override></config>\n";
    assertEquals("vmrom 1\nlayout standard\n" + props + "prop ro.radio.noril=true\n" + off + "end\n", s.plan(false));
    assertEquals("vm.base=0：和 v187 一样", "vmrom 1\nlayout standard\n" + props + off + "end\n", s.plan(false, false, Collections.singleton(RomSlot.NO_TRUTH)));
    String boot = s.plan(true).substring(("vmrom 1\nlayout standard\n" + props).length());
    assertTrue(boot, boot.startsWith("prop ro.radio.noril=true\nprop log.tag.CompositionEngine=W\n" + off));
    boot = boot.substring(boot.indexOf(off) + off.length());
    assertTrue(boot, boot.startsWith("file /product/etc/sysconfig/com.vm.boot.xml <config><component-override package=\"com.mediatek.omacp\">") && boot.endsWith("</config>\nend\n") && boot.split("\n").length == 2);
    assertTrue(s.plan(false, true).contains("\nprop persist.sys.activity_manager_native_boot.bcast_max_running_process_queues=2\n"));
    for (boolean lean : new boolean[] {false, true}) for (boolean few : new boolean[] {false, true}) {
      String p = s.plan(lean, few, Collections.emptySet(), Arrays.asList("com.a.b com.a.b.C"), Arrays.asList("ro.a.b=1"));
      assertFalse(p, p.matches("(?s).*(oplus|heytap|my_|saupwk|vsoc|wallpaper|haptics|feature-off|blank |empty |bind |disk ).*"));
      assertTrue(p, p.endsWith("\nprop ro.a.b=1\nfile /product/etc/sysconfig/com.vm.adapt.xml <config><component-override package=\"com.a.b\"><component class=\"com.a.b.C\" enabled=\"false\"/></component-override></config>\nend\n"));
      // 开发者选项里的「不带停用名单」：只少那一行
      assertEquals(s.plan(lean, few).replace(off, ""), s.plan(lean, few, Collections.singleton(RomSlot.NO_STOPS)));
    }
  }

  /** 每一行都有来由，来由里没有别家的话 */
  @Test
  public void everythingWeDoHasAReason() throws Exception {
    t.ext.rm("apex/com.android.vndk.v34.apex");
    t.ext.put("apex/com.android.other.apex", RomKit.apex("com.android.other"));
    t.ext.put("etc/vintf/manifest.xml", "<manifest version=\"8.0\" type=\"framework\"><vendor-ndk><version>33</version></vendor-ndk></manifest>");
    t.vendor.put("etc/group", "vendor_x::5001:a,b\n");
    fstab += "overlay /product/app overlay ro,lowerdir=/system_ext/app:/product/app wait\n";
    t.parts.get("product").getClass();
    t.sys.put("system/build.prop", "ro.build.version.sdk=36\nro.build.version.release=16\nro.system.product.cpu.abilist=arm64-v8a\nro.maker.fx=/odm/etc/audio_effects_x.xml\n");
    RomSlot s = good();
    for (int k = 0; k < 4; k++) {
      List<String> plan = new ArrayList<>(), said = new ArrayList<>();
      for (String l : s.plan((k & 1) != 0, k > 1).split("\n")) {
        String[] w = l.split(" ", 2);
        if (l.matches("vmrom 1|end|layout standard|passwd .*")) continue;
        if (w[0].equals("prop")) plan.add("PROP " + w[1]);
        else if (w[0].equals("group")) plan.add("ADD group");
        else if (w[0].equals("overlay")) plan.add("MOUNT /product/app");
        else if (w[0].equals("apex")) plan.add("ADD vndk");
        else if (w[0].equals("vendor-ndk")) plan.add("ADD vendor-ndk");
        else {
          java.util.regex.Matcher m = java.util.regex.Pattern.compile("package=\"([^\"]+)\"><component class=\"([^\"]+)\"").matcher(w[1]);
          assertTrue(l, w[0].equals("file"));
          while (m.find()) plan.add("COMPONENT " + m.group(1) + "/" + m.group(2));
        }
      }
      for (RomFix x : s.fixes((k & 1) != 0, k > 1)) {
        said.add(x.kind + " " + x.key + (x.kind == RomFix.Kind.PROP ? "=" + x.value : ""));
        assertTrue(x.toString(), !x.why.contains("没有写来由") && x.from != RomFix.From.MAKER && !x.toString().contains("oplus"));
      }
      Collections.sort(plan);
      Collections.sort(said);
      assertEquals(plan, said);
    }
  }

  /** 没有 /product/etc/sysconfig 就放到找得到的下一个；都没有就不写组件名单，属性照写 */
  @Test
  public void theComponentListGoesWhereTheSystemReadsIt() throws Exception {
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "a=1\n"));
    assertTrue(good().plan(true).contains("\nfile /system/etc/sysconfig/com.vm.boot.xml "));
    t.ext.put("etc/sysconfig/a.xml", "<config/>");
    assertTrue(good().plan(true).contains("\nfile /system_ext/etc/sysconfig/com.vm.boot.xml "));
    t.ext.rm("etc/sysconfig");
    t.sys.rm("system/etc/sysconfig");
    RomSlot s = good();
    String p = s.plan(true, false, Collections.emptySet(), Arrays.asList("com.a.b com.a.b.C"), Collections.emptyList());
    assertTrue(p, !p.contains("\nfile ") && p.contains("\nprop media.settings.xml=\n"));
    for (RomFix x : s.fixes(true, false)) assertTrue(x.toString(), x.kind != RomFix.Kind.COMPONENT);
    // ROM 文件被改过的目录不认
    assertFalse(RomSlot.parse(s.text().replace("end\n", "sysconfig /data/x\nend\n")).plan(true).contains("\nfile "));
  }

  /** 只在 system、system_ext、product 之间叠的，照着叠 */
  @Test
  public void overlaysAmongTheThreeAreDone() throws Exception {
    fstab += "overlay /product/app overlay ro,lowerdir=/system_ext/app:/product/app wait\n";
    assertTrue(good().plan(false).contains("\nlayout standard\noverlay /product/app /system_ext/app:/product/app\nprop "));
  }

  /** 牌子不影响：认不出是哪家的、谷歌自己的也一样；改名字冒充不了 */
  @Test
  public void theBrandDoesNotMatter() throws Exception {
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "ro.product.product.model=X1\n").put("etc/sysconfig/x.xml", "<config/>"));
    good();
    // 一加的机型刷了标准布局的系统：不能说这个机型开到过桌面
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "ro.product.product.model=CPH2649\n").put("etc/sysconfig/x.xml", "<config/>"));
    good();
    assertTrue(rep.conclusion(), rep.conclusion().contains("这种布局（系统这边只有 system、system_ext、product）在手机上只有魅族 22 的 Flyme（安卓 16）到过桌面，还有不好用的地方"));
    for (String[] b : RomKnow.BOOTED) assertFalse(b[0], b[0].toLowerCase(java.util.Locale.ROOT).contains("meizu"));
  }

  // ---- 少了什么、怪了什么，都先让导入，照实写 ----

  /** 挂载表里做不到的：别的照做，这一处写出来 */
  @Test
  public void overlaysWeCannotDoAreSaid() throws Exception {
    String plan = good().plan(true, true);
    for (String[] x : new String[][] {
        {"/odm/x /system_ext/x none bind,ro wait\n", "/system_ext/x：要叠的 /odm/x 我们没有"},
        {"overlay /system overlay ro,lowerdir=/product/s:/system wait\n", "/system：要换掉整个 system"},
        {"overlay / overlay ro,lowerdir=/product/s:/ wait\n", "/：要换掉整个根目录"},
        {"overlay /product/a$b overlay ro,lowerdir=/product/s:/system_ext/s wait\n", "/product/a$b：路径太长"}}) {
      fstab = TABLE + x[0];
      RomSlot s = good();
      assertEquals(x[0], plan, s.plan(true, true));
      assertTrue(item("pkg.unmounted"), item("pkg.unmounted").contains(x[1]));
      assertTrue(s.all("unmounted").toString(), String.join("|", s.all("unmounted")).contains(x[1]));
    }
    // 来源里有一层没有的：剩下的照叠
    fstab = TABLE + "overlay /product/app overlay ro,lowerdir=/mnt/vendor/x/app:/system_ext/app:/product/app wait\n";
    assertTrue(good().plan(false).contains("\noverlay /product/app /system_ext/app:/product/app\n"));
    assertTrue(item("pkg.unmounted"), item("pkg.unmounted").contains("/product/app 里的 /mnt/vendor/x/app"));
  }

  @Test
  public void missingPiecesAreSaid() throws Exception {
    t.parts.put("product", new RomKit.MemFs().put("app/x", "a"));
    good();
    assertEquals(RomReport.Result.YELLOW, rep.result);
    assertTrue(item("prop.place"), item("prop.place").contains("要改的属性没有地方写"));
    assertEquals("prop.place", rep.of(RomReport.Fate.NO).get(0).id);
    clean();
    slot();
    pkg.ota = false;  // 线刷包、super、单独的镜像
    assertNull(again().why);
    pkg.parts.remove("vendor");
    pkg.parts.remove("odm");
    RomSlot s = again();  // 第三方的包常常不带 vendor，没有挂载表
    assertNull(s.why, s.why);
    assertEquals(Arrays.asList("system", "system_ext", "product"), s.names());
    pkg.parts.remove("product");
    s = again();
    assertNull(s.why, s.why);
    assertEquals(Arrays.asList("system", "system_ext"), s.names());
    assertEquals(RomReport.Result.UNKNOWN, rep.result);
    assertTrue(item("pkg.parts"), item("pkg.parts").contains("product"));
  }

  /** 说明里不再写「只能导入哪几家」：能不能导入只由上面那一句说 */
  @Test
  public void theNoticesNameNoBrand() {
    for (String s : RomReport.NOTICES) assertFalse(s, s.contains("一加") || s.contains("OPPO"));
  }

  /** 要放回去的整个包：接在最后。没有就和以前一字不差；名字不像包名的不写，最多 8 个 */
  @Test
  public void packagesToPutBack() throws Exception {
    RomSlot s = good();
    java.util.Set<String> none = new java.util.HashSet<>();
    java.util.List<String> e = new java.util.ArrayList<>();
    String old = s.plan(true, false, none, e, e);
    assertEquals(old, s.plan(true, false, none, e, e, e));
    assertEquals(old.replaceFirst("end\\n$", "app-back com.upuphone.starrynet\napp-back a.b_c\nend\n"),
        s.plan(true, false, none, e, e, java.util.Arrays.asList("com.upuphone.starrynet", "a b.c", "x", "a.b;c", "a.$b", "a.b_c")));
    java.util.List<String> many = new java.util.ArrayList<>();
    for (int i = 0; i < 12; i++) many.add("com.a" + i);
    assertEquals(8, s.plan(true, false, none, e, e, many).split("app-back ").length - 1);
  }
}
