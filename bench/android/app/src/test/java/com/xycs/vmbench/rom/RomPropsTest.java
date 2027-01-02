package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** 属性指到底座里没有的文件：认不认得出来、改什么、什么不许碰 */
public class RomPropsTest {
  /** 一加 13（CPH2649，照同机型 16.0.10 的 build.prop）系统这一边指到 vendor、odm 的，一共就这四条 */
  static final String[] CPH2649 = {"media.settings.xml=/vendor/etc/media_profiles_vendor.xml", "rild.libpath=/vendor/lib64/libril-qc-hal-qmi.so",
      "ro.product.oplus.wlan.ko=/vendor/lib/modules/qca_cld3_wlan.ko", "persist.vendor.debug.wfd.config=/odm/etc/wfdconfig.xml"};

  private static final String FACTS;

  static {
    StringBuilder b = new StringBuilder("vmrom-facts 1\n");
    int i = 0;
    for (String n : "system system_ext product my_bigball my_carrier my_engineering my_heytap my_manifest my_product my_region my_stock".split(" "))
      b.append("part ").append(n).append(' ').append(4096L * ++i).append(' ').append(String.format("%064x", i)).append('\n');
    FACTS = b.append("blank my_company\nblank my_preload\nid x\nname ColorOS / OxygenOS / realme UI 16.0.7\nmodel CPH2649\nsdk 36\nresult YELLOW\nfix pkg.android,vndk,hal.known\n"
        + "apexdir /system_ext/apex\nvndk none\nneed-vndk 34\nneed-vendor-ndk 34\nproduct-overlay /my_product/product_overlay\n").toString();
  }

  static RomSlot slot(String... props) {
    StringBuilder b = new StringBuilder(FACTS);
    for (String p : props) b.append("prop-path ").append(p).append('\n');
    return RomSlot.parse(b + "end\n");
  }

  private static String sha(String s) throws Exception {
    StringBuilder b = new StringBuilder();
    for (byte x : java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"))) b.append(String.format("%02x", x));
    return b.toString();
  }

  /** v166 加的：一个要关的功能；减负时两种少写的日志 */
  private static final String[] V166 = {"radio.virtualmodem_support"}, V166_LEAN = {"prop log.tag.CompositionEngine=W", "prop log.tag.PerformanceManager=S"};
  /** v167 加的：停掉厂商写死的联网检测地址，四种开关都有 */
  private static final String V167 = "file /mnt/vendor/my_company/etc/config/com.vm.net.xml <app><disable pkg=\"com.google.android.networkstack.overlay\" priority=\"1\"/></app>\n";
  /** v167 加的属性，四种开关都有：按电源键不等那个没有的诊断服务 */
  private static final String[] V167_PROPS = {"prop persist.sys.saupwk_test=true"};
  /** v169 加的，四种开关都有：画面合成里不装清晰度 */
  private static final String V169 = "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml Sharpness\n";
  /** v170 加的，四种开关都有：登记厂商自己的触感 */
  private static final String V170 = "haptics /my_product/etc/vibrator/effect_waveform.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type\n";

  /**
   * 一加 13 的开机清单，去掉 {@link #V166}、{@link #V166_LEAN}、{@link #V167}、{@link #V167_PROPS}、{@link #V169}、{@link #V170} 那几样，和 v162（0eea502）一字不差，四种开关都是。校验是拿 v162 的代码对上面那份事实算出来的。
   * 以后有意改了清单（{@link RomSlot#PROPS} 之类），加的写进那几张单子；没打算改却不过，就是改坏了
   */
  @Test
  public void onePlus13BootsExactlyAsBefore() throws Exception {
    String[] was = {"446cf2265f080fd658707e545915de4ed978f6bed915bbd73fdfbd648b6a4f70", "4f07fd90e28929fdcb7a96b469ceb34c148c81a4badfb516a1c2abcf10e2be61",
        "fd563aadc4d1822d774710956c477d5e6bbbf88e0dfcabbd234dd4f3a747369b", "e5ae785ca56d2987cca6edc9580968a859ff07c0526c2fad78acd4f55a5c84fa"};
    for (int k = 0; k < 4; k++) {
      boolean lean = (k & 1) != 0, few = k > 1;
      assertEquals(slot().plan(lean, few), slot(CPH2649).plan(lean, few));
      // v188 起减负关着也照实说没有的那几样：拿退路（vm.base=0）的清单比，顺便查退路真的退得回去
      String now = slot(CPH2649).plan(lean, few, Collections.singleton(RomSlot.NO_TRUTH));
      for (String f : V166) {
        String x = "<unavailable-oplus-feature name=\"oplus.software." + f + "\"/>";
        assertTrue(f, now.contains(x));
        now = now.replace(x, "");
      }
      for (String p : V166_LEAN) {
        assertEquals(p, lean, now.contains("\n" + p + "\n"));
        now = now.replace("\n" + p + "\n", "\n");
      }
      for (String p : V167_PROPS) {
        assertTrue(p, now.contains("\n" + p + "\n"));
        now = now.replace("\n" + p + "\n", "\n");
      }
      assertTrue(now, now.contains("\n" + V167));
      now = now.replace(V167, "");
      assertTrue(now, now.contains("\n" + V169));
      now = now.replace(V169, "");
      assertTrue(now, now.contains("\n" + V170));
      now = now.replace(V170, "");
      assertEquals("减负 " + lean + "，减半 " + few, was[k], sha(now));
    }
    RomSlot s = slot(CPH2649);
    // 命中的只有 media.settings.xml，v157 起就写死在清单里，所以不多一行；别的三条不改，写明为什么
    assertEquals(new ArrayList<RomFix>(), s.found());
    assertEquals(Arrays.asList(CPH2649).subList(1, 4), s.propGaps());
    List<RomProps.Gap> g = RomProps.gaps(Arrays.asList(CPH2649));
    assertEquals(4, g.size());
    assertTrue(g.get(0).toString(), g.get(0).fixed && g.get(0).to.isEmpty() && g.get(0).toString().startsWith("media.settings.xml=/vendor/etc/media_profiles_vendor.xml → 清空：相机录像的配置"));
    assertTrue(g.get(1).toString(), g.get(1).to == null && g.get(1).why.contains("不自动改"));
    assertTrue(g.get(2).toString(), g.get(2).to == null && g.get(2).why.contains("不自动改"));
    assertTrue(g.get(3).toString(), g.get(3).to == null && g.get(3).why.contains("不知道谁读它"));
    assertTrue(s.note(), s.note().contains("改掉的属性 media.settings.xml=/vendor") && s.note().contains("没有改的属性 rild.libpath=") && !slot().note().contains("改的属性"));
  }

  /** 别家的包：底座里有同一类文件的指过去，清单里多一行，能单独关掉 */
  @Test
  public void theSameKindOfFileIsUsedInstead() {
    String[] had = {"ro.maker.audio.conf=/odm/etc/audio_policy_configuration_x9.xml", "persist.maker.codecs=/system/vendor/etc/media_codecs_vendor.xml", "ro.maker.camcorder=/vendor/etc/camera/media_profiles_V1_0_pro.xml",
        "ro.maker.ok=/vendor/etc/media_codecs.xml", "ro.maker.dir=/vendor/etc/", "ro.maker.two=/vendor/etc/audio_effects_a.xml,/vendor/etc/audio_effects_b.xml", "ro.maker.other=/vendor/etc/tuning.bin"};
    RomSlot s = slot(had);
    List<String> id = new ArrayList<>();
    for (RomFix x : s.found()) {
      id.add(x.id() + "=" + x.value);
      assertTrue(x.toString(), x.canTurnOff() && x.from == RomFix.From.ROM && x.why.contains("底座没有 ") && x.toString().contains("来由：") && RomProps.exists(x.value));
    }
    assertEquals(Arrays.asList("prop:ro.maker.audio.conf=/vendor/etc/audio_policy_configuration.xml", "prop:persist.maker.codecs=/vendor/etc/media_codecs.xml",
        "prop:ro.maker.camcorder=/vendor/etc/media_profiles_V1_0.xml"), id);
    assertEquals(Arrays.asList(had).subList(5, 7), s.propGaps());
    String p = s.plan(true, true), more = "prop ro.maker.audio.conf=/vendor/etc/audio_policy_configuration.xml\nprop persist.maker.codecs=/vendor/etc/media_codecs.xml\nprop ro.maker.camcorder=/vendor/etc/media_profiles_V1_0.xml\n";
    assertTrue(p, p.contains("\n" + more));
    assertEquals(slot().plan(true, true), p.replace(more, ""));
    assertFalse(s.plan(true, true, Collections.singleton("prop:persist.maker.codecs")).contains("persist.maker.codecs"));
    // 写死的关不掉
    assertEquals(p, s.plan(true, true, new java.util.HashSet<>(Arrays.asList("prop:media.settings.xml", "prop:ro.soc.model", "x"))));
    // 写回去再读出来一样
    assertEquals(p, RomSlot.parse(s.text()).plan(true, true));
  }

  /** 哪怕指到的文件没有、底座里又有同类的，这些名字也不改 */
  @Test
  public void someNamesAreNeverTouched() {
    for (String n : ("ro.boot.verifiedbootstate ro.boot.flash.locked ro.boot.x ro.bootloader ro.build.fingerprint ro.build.tags ro.vendor.build.fingerprint ro.system.build.fingerprint my.fingerprint.conf "
        + "ro.product.model ro.product.brand ro.serialno ro.frp.pst persist.sys.frp.x ro.crypto.type ro.crypto.state vold.decrypt ro.adb.secure persist.adb.x service.adb.tcp.port persist.sys.usb.config "
        + "ro.debuggable ro.secure ro.vendor.secure.x sys.oem_unlock_allowed ro.oem_unlock_supported ro.radio.noril rild.libpath gsm.version.baseband net.dns1 persist.sys.proxy.conf "
        + "ro.keystore.x persist.keymaster.conf ro.vendor.attestation.conf ro.vendor.drm.conf ro.widevine.level ro.wallet.conf ro.alipay.conf persist.sys.pay.conf ro.account.conf ro.findmy.conf "
        + "ro.bt.bdaddr_path ro.vendor.mac.path persist.imei.path selinux.restorecon ro.boot.selinux ro.zygote ro.setupwizard.mode ro.hardware.egl ctl.start ro.vendor.licence.conf ro.maker.cert.path").split(" ")) {
      assertFalse(n, RomProps.mayTouch(n));
      RomProps.Gap g = RomProps.of(n, "/vendor/etc/media_codecs_maker.xml");
      assertTrue(n, g.to == null || g.fixed);  // 我们自己一直写着的那几个（跳过设置向导）是逐条看过的
      assertTrue(slot(n + "=/vendor/etc/media_codecs_maker.xml").found().isEmpty());
    }
    for (String n : new String[] {"", "a", ".a.b", "a..b", "a b.c", "ro.a=b", "ro.a\nprop ro.b", "ro." + "a".repeat(100), "ro.中"}) assertFalse(n, RomProps.mayTouch(n));
    for (String n : "ro.vendor.audio.conf persist.sys.oplus.anim_level media.settings.xml ro.maker.loadbalance.conf ro.maker.display.conf debug.sf.conf".split(" ")) assertTrue(n, RomProps.mayTouch(n));
  }

  @Test
  public void whatTheBaseHas() {
    for (String p : "/vendor/etc/media_profiles_V1_0.xml /system/vendor/etc/media_codecs.xml /vendor/etc/ /vendor//etc/./group /vendor/lib64 /vendor/build.prop /vendor/bin/hw /odm/etc/build.prop".split(" ")) assertTrue(p, RomProps.exists(p));
    for (String p : "/vendor/etc/media_profiles_vendor.xml /odm/etc/x.xml /vendor/etc/media_codecs.xm /vendor/lost+found".split(" ")) assertFalse(p, RomProps.exists(p));
    // 指过去的都真的有，写死的来由那张表也对得上
    for (String[] k : RomProps.KINDS) assertTrue(k[1], RomProps.exists(k[1]));
    for (String[] k : RomProps.KNOWN) assertTrue(k[0], RomProps.mayTouch(k[0]) && (k[1].isEmpty() || RomProps.exists(k[1])));
    assertTrue(RomKnow.set(RomBase.PROPS).containsAll(Arrays.asList("ro.zygote", "ro.hardware.gralloc", "ro.vndk.version")));
    // 不是指到 vendor、odm 的不管
    for (String v : new String[] {"", "1", "/mnt/vendor/etc/x.xml", "/product/etc/x.xml", "vendor/etc/x.xml", "/vendorx/y", "/data/vendor/etc/x.xml", "/vendor"}) assertNull(v, RomProps.of("ro.maker.x", v));
  }

  /** 记下的是事实。底座自己写了的，system、system_ext 盖不过它；product 以后的盖得过 */
  @Test
  public void onlyWhatCountsIsRecorded() throws Exception {
    RomRulesTest t = new RomRulesTest();
    t.clean();
    t.sys.put("system/build.prop", "ro.build.version.sdk=35\nro.system.product.cpu.abilist=arm64-v8a\nmedia.settings.xml=/vendor/etc/media_profiles_vendor.xml\nro.hardware.power=/vendor/etc/p.xml\nro.hardware.vulkan=/vendor/etc/v.xml\n"
        + "ro.maker.a=/vendor/etc/audio_effects_x.xml\nro.maker.ok=/vendor/etc/group\nro.maker.none=/product/x\n");
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "ro.hardware.vulkan=/vendor/etc/v2.xml\nro.maker.a=/vendor/etc/audio_effects_y.xml\n"));
    RomFacts f = new RomFacts(RomPackage.of(t.parts, RomKit.guard()), RomKit.guard(), (w, n) -> { });
    f.gather();
    assertEquals(Arrays.asList("media.settings.xml=/vendor/etc/media_profiles_vendor.xml", "ro.hardware.vulkan=/vendor/etc/v2.xml", "ro.maker.a=/vendor/etc/audio_effects_y.xml", "ro.maker.ok=/vendor/etc/group"), RomProps.scan(f));
    List<RomReport.Item> l = RomRules.run(f, RomRules.TABLE);
    for (RomReport.Item i : l) {
      if (i.id.equals("prop.path")) assertEquals(i.text, RomReport.State.FIX, i.state);
      if (i.id.equals("prop.path")) assertEquals(i.evidence.toString(), 2, i.evidence.size());
      if (i.id.equals("prop.left")) assertEquals(Arrays.asList(RomReport.State.UNSURE, 1), Arrays.asList(i.state, i.evidence.size()));
    }
    assertEquals(RomReport.Result.YELLOW, RomRules.result(l, RomRules.TABLE));
    f.ownBase = true;  // 用它自己的 vendor，那些文件都在
    assertTrue(RomProps.scan(f).isEmpty());
  }

  /** 坏的、特别多的事实：不会多写，也不会让清单超过 vinit 的上限 */
  @Test
  public void badAndManyFactsAreHarmless() {
    String p = slot().plan(true, true);
    for (String bad : new String[] {"x", "=/vendor/etc/audio_effects_a.xml", "a b=/vendor/etc/audio_effects_a.xml", "ro.a$b=/vendor/etc/audio_effects_a.xml", "ro.a.b=/vendor/etc/../../data/audio_effects_a.xml"})
      assertEquals(bad, p, slot(bad).plan(true, true));
    String[] many = new String[64];
    for (int i = 0; i < 64; i++) many[i] = "ro.maker.n" + i + "=/vendor/etc/audio_effects_" + i + ".xml";
    RomSlot s = slot(many);
    assertEquals(24, s.found().size());
    assertEquals(40, s.propGaps().size());
    assertTrue(s.plan(true, true).split("\n").length <= 256);
    assertEquals(1, slot("ro.maker.a=/vendor/etc/audio_effects_1.xml", "ro.maker.a=/vendor/etc/media_codecs_x.xml").found().size());
  }
}
