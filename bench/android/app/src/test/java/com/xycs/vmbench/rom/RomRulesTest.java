package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.rom.RomKit.MemFs;
import com.xycs.vmbench.rom.RomReport.Item;
import com.xycs.vmbench.rom.RomReport.Result;
import com.xycs.vmbench.rom.RomReport.State;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.Before;
import org.junit.Test;

/** ROM 检查：文本的读法、每条规则、红黄绿怎么定。系统是在内存里拼的，没有真的厂商文件 */
public class RomRulesTest {
  private static final int A64 = 183, ARM = 40;

  final Map<String, RomFs> parts = new TreeMap<>();
  MemFs sys, ext, vendor;
  private RomFacts facts;
  private List<Item> items;

  /** 什么都不缺的安卓 15 */
  @Before
  public void clean() throws Exception {
    sys = new MemFs();
    ext = new MemFs();
    vendor = new MemFs();
    parts.clear();
    parts.put("system", sys);
    parts.put("system_ext", ext);
    parts.put("vendor", vendor);
    parts.put("product", new MemFs().put("etc/build.prop", "ro.product.product.model=PKX110\nro.product.product.brand=OPPO\n"));
    sys.mkdir("system_ext").mkdir("product").mkdir("vendor").put("system/system_ext", "-> /system_ext").put("system/product", "-> /product");
    sys.put("system/build.prop", "ro.build.version.sdk=35\nro.build.version.release=15\nro.system.product.cpu.abilist=arm64-v8a\n");
    sys.put("system/etc/selinux/plat_sepolicy.cil", "(type init)(type my_prop)(typeattribute domain)");
    sys.put("system/etc/selinux/mapping/34.0.cil", "(typeattributeset init_34_0 (init))\n(expandtypeattribute (init_34_0) true)");
    sys.put("system/etc/selinux/plat_property_contexts", "# x\nro.a. u:object_r:my_prop:s0 exact string\n");
    sys.put("system/etc/init/hw/init.rc", "import /x.rc\non init\n  wait_for_prop apexd.status activated\n  write /proc/sys/kernel/x 1\n"
        + "service servicemanager /system/bin/servicemanager\n  critical\nservice vold /system/bin/vold\n  reboot_on_failure reboot,vold-failed\n");
    sys.put("system/etc/vintf/compatibility_matrix.7.xml", "<compatibility-matrix version=\"8.0\" type=\"framework\" level=\"7\">"
        + "<hal format=\"aidl\"><name>android.hardware.power</name></hal></compatibility-matrix>");
    ext.put("etc/vintf/manifest.xml", "<manifest version=\"8.0\" type=\"framework\"><vendor-ndk><version>34</version></vendor-ndk></manifest>");
    ext.put("apex/com.android.vndk.v34.apex", RomKit.apex("com.android.vndk.v34"));
    sys.put("system/apex/com.android.art.apex", RomKit.apex("com.android.art", "libnativehelper.so"));
    ext.put("bin/hwservicemanager", RomKit.elf(A64, ""));
    ext.put("etc/init/hwservicemanager.rc", "service hwservicemanager /system_ext/bin/hwservicemanager\n");
    sys.put("system/lib64/libui.so", RomKit.elf(A64, "", "android.hardware.graphics.mapper@3.0.so", "libc.so"));
    sys.put("system/lib64/bootstrap/libc.so", RomKit.elf(A64, ""));
    sys.put("system/lib64/android.hardware.graphics.mapper@3.0.so", RomKit.elf(A64, ""));
    sys.put("system/bin/surfaceflinger", RomKit.elf(A64, "", "libui.so"));
    sys.put("system/bin/app_process64", RomKit.elf(A64, "", "libnativehelper.so", "libc.so"));
    sys.put("system/framework/framework.jar", RomKit.zip(false, "classes.dex", RomKit.b("dex\n035\0\"android$hardware$power$IPower\0")));
    vendor.put("etc/fstab.qcom", "system /system erofs ro wait,logical\n");
  }

  private Result check() throws Exception {
    facts = new RomFacts(RomPackage.of(parts, RomKit.guard()), RomKit.guard(), (w, p) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    return RomRules.result(items, RomRules.TABLE);
  }

  private Item item(String id) {
    for (Item i : items) if (i.id.equals(id)) return i;
    return null;
  }

  /** 查一遍，看这一条的结论，别的条都不该变成缺 */
  private Item expect(Result r, String id, State s) throws Exception {
    Result got = check();
    Item i = item(id);
    assertEquals(id + "：" + (i == null ? "没有" : i.text + i.evidence), s, i == null ? null : i.state);
    if (s == State.FIX || s == State.CANNOT) for (Item x : items) assertTrue(x.id, x == i || x.state != State.FIX && x.state != State.CANNOT);
    assertEquals(r, got);
    return i;
  }

  @Test
  public void cleanSystemIsGreen() throws Exception {
    assertEquals(Result.GREEN, check());
    assertTrue(facts.trouble.toString(), facts.trouble.isEmpty());
    assertEquals(35, facts.sdk);
    assertEquals("没查到明显缺的东西。能不能开机要试了才知道", RomRules.headline(Result.GREEN, items));
    for (Item i : items) assertTrue(i.id + i.text + i.evidence, i.state == State.HAVE || i.state == State.INFO || i.id.equals("pkg.parts"));
    assertEquals(State.ADAPT, item("pkg.parts").state);
  }

  @Test
  public void tableIsSane() {
    Set<String> ids = new HashSet<>();
    for (RomRules.Rule r : RomRules.TABLE) {
      assertTrue(r.id, ids.add(r.id) && r.id.matches("[a-z0-9]+(\\.[a-z0-9]+)?"));
      assertTrue(r.id, r.title.length() > 1 && r.title.length() < 20);
    }
  }

  // ---- 补不了的 ----

  @Test
  public void missingMappingIsRed() throws Exception {
    sys.rm("system/etc/selinux/mapping/34.0.cil");
    assertTrue(expect(Result.RED, "sel.map", State.CANNOT).evidence.get(0).endsWith("mapping/34.0.cil"));
    assertEquals("有 1 样东西补不了", RomRules.headline(Result.RED, items));
  }

  @Test
  public void missingPolicySourceIsRed() throws Exception {
    sys.rm("system/etc/selinux/plat_sepolicy.cil");
    expect(Result.RED, "sel.refs", State.CANNOT);
  }

  @Test
  public void bigBlocksAreRed() throws Exception {
    ext.block = 16384;
    expect(Result.RED, "pkg.block", State.CANNOT);
  }

  @Test
  public void wrongCpuIsRed() throws Exception {
    sys.put("system/build.prop", "ro.build.version.sdk=35\nro.product.cpu.abilist=x86_64,x86\n");
    expect(Result.RED, "pkg.abi", State.CANNOT);
    sys.put("system/build.prop", "ro.build.version.sdk=35\nro.product.cpu.abilist=arm64-v8a\n");
    sys.put("system/bin/vold", RomKit.elf(62, ""));
    expect(Result.RED, "pkg.abi", State.CANNOT);
  }

  @Test
  public void libuiWithoutGralloc3IsRed() throws Exception {
    sys.put("system/lib64/libui.so", RomKit.elf(A64, "", "libc.so"));
    expect(Result.RED, "libui", State.CANNOT);
    // 换个底座就行的，标题要和真给不了的分开
    assertEquals("现在的底座配不上这个系统，要等安卓 16 的底座", RomRules.headline(Result.RED, items));
    sys.rm("system/etc/selinux/mapping/34.0.cil");
    assertEquals(Result.RED, check());
    assertEquals("有 2 样东西补不了", RomRules.headline(Result.RED, items));
  }

  // ---- 能补的 ----

  @Test
  public void missingVndkIsYellow() throws Exception {
    ext.rm("apex/com.android.vndk.v34.apex");
    ext.put("apex/com.android.vndk.v35.apex", RomKit.apex("com.android.vndk.v35"));
    expect(Result.YELLOW, "vndk", State.FIX);
    ext.put("apex/bad.apex", new byte[100]);  // 有一个读不出来：可能就是它
    expect(Result.UNKNOWN, "vndk", State.UNSURE);
  }

  @Test
  public void missingVndkEntryIsYellow() throws Exception {
    ext.put("etc/vintf/manifest.xml", "<manifest><!-- <vendor-ndk><version>34</version></vendor-ndk> --></manifest>");
    expect(Result.YELLOW, "vndk.list", State.FIX);
  }

  @Test
  public void missingHwservicemanagerIsYellow() throws Exception {
    ext.rm("etc/init/hwservicemanager.rc");
    assertTrue(expect(Result.UNKNOWN, "hwsm", State.UNSURE).text.contains("没有找到开机脚本"));
    ext.rm("bin/hwservicemanager");
    assertTrue(expect(Result.YELLOW, "hwsm", State.FIX).text.contains("没有这个程序"));
  }

  @Test
  public void mappingThatNamesUnknownTypesIsYellow() throws Exception {
    // adbd 我们的 vendor 声明过；maker_thing 只有厂商自己的 vendor 才声明
    ext.put("etc/selinux/mapping/34.0.cil", "(typeattributeset adbd_34_0 (init))(typeattributeset maker_thing_34_0 (init nobody))");
    assertEquals(Arrays.asList("maker_thing_34_0", "nobody"), expect(Result.YELLOW, "sel.refs", State.FIX).evidence);
    ext.put("etc/selinux/system_ext_sepolicy.cil", "(type nobody)(typeattribute maker_thing_34_0)");
    expect(Result.GREEN, "sel.refs", State.HAVE);
  }

  @Test
  public void propertyLabels() throws Exception {
    ext.put("etc/selinux/system_ext_property_contexts", "persist.m. u:object_r:lost_prop:s0\nvendor.qemu.timezone u:object_r:my_prop:s0\nro.b u:object_r:vendor_qemu_prop:s0");
    Item i = expect(Result.YELLOW, "sel.props", State.FIX);
    assertEquals(Arrays.asList("lost_prop（persist.m.）", "vendor.qemu.timezone 和我们的 vendor 重复"), i.evidence);
  }

  @Test
  public void makerServicesThatRebootAreYellow() throws Exception {
    ext.put("etc/init/m.rc", "service makerd /system_ext/bin/makerd\n    critical window=5\n");
    assertEquals(Collections.singletonList("makerd（/system_ext/etc/init/m.rc）"), expect(Result.YELLOW, "init.critical", State.FIX).evidence);
    assertEquals(State.ADAPT, item("init.services").state);
    ext.put("etc/init/m.rc", "service makerd /system_ext/bin/makerd\n    reboot_on_failure reboot,m\n");
    expect(Result.YELLOW, "init.reboot", State.FIX);
  }

  @Test
  public void serviceThatIs32BitIsYellow() throws Exception {
    byte[] e = RomKit.elf(ARM, "");
    e[4] = 1;
    ext.put("bin/old", e).put("etc/init/m.rc", "service oldd /system_ext/bin/old\n");
    expect(Result.YELLOW, "init.abi32", State.FIX);
  }

  static byte[] arm32() {
    byte[] e = RomKit.elf(ARM, "");
    e[4] = 1;
    return e;
  }

  /** 媒体、版权、声音是安卓自带的名字，也可能是 32 位的：要处理，不是没事，也不是补不了 */
  @Test
  public void platformServicesThatAre32BitAreYellow() throws Exception {
    sys.put("system/build.prop", "ro.build.version.sdk=34\nro.zygote=zygote64_32\nro.system.product.cpu.abilist=arm64-v8a,armeabi-v7a,armeabi\n");
    sys.put("system/bin/mediaserver", arm32()).put("system/bin/drmserver", arm32()).put("system/bin/app_process32", arm32());
    sys.put("system/etc/init/hw/init.zygote64_32.rc", "import /system/etc/init/hw/init.zygote64.rc\nservice zygote_secondary /system/bin/app_process32 -Xzygote\n");
    // 只有 zygote：谷歌的 GSI 就是这样，不改变结果
    Item i = expect(Result.GREEN, "init.abi32", State.INFO);
    assertEquals(Collections.singletonList("zygote_secondary（/system/bin/app_process32）"), i.evidence);
    assertTrue(item("pkg.abi").text, item("pkg.abi").text.contains("只有 32 位的应用用不了"));
    sys.put("system/etc/init/m.rc", "service media /system/bin/mediaserver\nservice drm /system/bin/drmserver\n");
    assertEquals(Arrays.asList("media（/system/bin/mediaserver）", "drm（/system/bin/drmserver）"), expect(Result.YELLOW, "init.abi32", State.FIX).evidence);
    // 按 ro.zygote 分成两份脚本的：我们的 vendor 是 zygote64，用不到 32 位那份
    sys.rm("system/etc/init/m.rc").put("system/etc/init/hw/mediaserver.zygote64_32.rc", "service media /system/bin/mediaserver\n  critical\n");
    expect(Result.GREEN, "init.abi32", State.INFO);
    // product 在 vendor 后面读，它写的说了算
    parts.put("product", new MemFs().put("etc/build.prop", "ro.zygote=zygote64_32\n"));
    expect(Result.YELLOW, "init.abi32", State.FIX);
    sys.rm("system/etc/init/hw/mediaserver.zygote64_32.rc");
    expect(Result.GREEN, "init.abi32", State.ADAPT);
  }

  /** 照 ColorOS 16.0.10 的那几份脚本写的：drm、sigmahal、wfdservice、zygote_tango */
  static void oplus32(RomRulesTest t) throws Exception {
    byte[] e64 = RomKit.elf(ARM, "");
    t.sys.put("system/bin/drmserver", arm32()).put("system/bin/drmserver64", e64).put("system/bin/app_process32", arm32());
    t.ext.put("bin/sigma_miracasthalservice", arm32()).put("bin/sigma_miracasthalservice64", e64).put("bin/wfdservice", arm32()).put("bin/wfdservice64", e64);
    t.sys.put("system/etc/init/drmserver.rc", "service drm /system/bin/drmserver\n  disabled\n  class main\nservice drm64 /system/bin/drmserver64\n  disabled\n"
        + "on property:drm.service.enabled=true && property:qcom.oplus.drmserver=32\n  start drm\non property:drm.service.enabled=true && property:qcom.oplus.drmserver=64\n  start drm64\n"
        + "on property:drm.service.enabled=1 && property:ro.vendor.mtk_prefer_64bit_proc=0\n  start drm\n"
        + "on init && property:ro.boot.hardware=qcom && property:ro.zygote=zygote64_32\n  setprop qcom.oplus.drmserver 32\non init && property:ro.boot.hardware=qcom\n  setprop qcom.oplus.drmserver 64\n");
    t.ext.put("etc/init/wfd.rc", "service sigmahal /system_ext/bin/sigma_miracasthalservice\n  class hal\n  interface vendor.a@1.0::IA default\n  disabled\n  oneshot\n"
        + "service wfdservice /system_ext/bin/wfdservice\n  disabled\n  oneshot\nservice wfdservice64 /system_ext/bin/wfdservice64\n  disabled\non property:vendor.wfdservice=enable\n  start wfdservice\n");
    t.ext.put("etc/init/tango.rc", "service zygote_tango /system/bin/app_process32 -Xzygote /system/bin --zygote\n  class main\n  disabled\n"
        + "on zygote-start && property:ro.vendor.oplus.app32_boost_support=1 && property:persist.sys.tango_zygote32.start=1\n  start zygote_tango\n"
        + "on property:sys.boot_completed=1 && property:ro.vendor.oplus.otranslator_64only_chip=1 && property:persist.sys.tango_zygote32.start=1\n  start zygote_tango\n");
    t.vendor.put("build.prop", "ro.vendor.oplus.app32_boost_support=1\n");
  }

  /** 32 位的后台程序，开机时不会去起的不算要处理，要说为什么 */
  @Test
  public void services32ThatNeverStartAreOnlyNoted() throws Exception {
    oplus32(this);
    Item i = expect(Result.GREEN, "init.abi32", State.INFO);
    assertEquals(Arrays.asList(
        "sigmahal（/system_ext/bin/sigma_miracasthalservice）：有别的程序来要它的接口才起",
        "wfdservice（/system_ext/bin/wfdservice）：等 vendor.wfdservice=enable 才起；有 64 位的 wfdservice64",
        "drm（/system/bin/drmserver）：要 qcom.oplus.drmserver=32，照脚本看不会有；有 64 位的 drm64",
        "zygote_tango（/system/bin/app_process32）：要 ro.vendor.oplus.app32_boost_support=1，它写在原来的 vendor 里，我们不用那个 vendor"), i.evidence);
    assertTrue(i.text, i.text.contains("有 4 个 32 位的后台程序") && i.text.contains("其中 2 个开机脚本不直接起，但别的程序来要") && !i.text.contains("不用管"));
    // 有人来要就会起的也停：起来就退出，没写 oneshot 的几秒重来一次
    List<String> later = Arrays.asList("/system_ext/etc/init/wfd.rc sigmahal", "/system_ext/etc/init/wfd.rc wfdservice");
    assertEquals(later, facts.stop32);
    // 条件在虚拟机里成立的就会起：属性写在我们也用的分区里、写它的那段脚本跑得到
    ext.put("etc/build.prop", "ro.vendor.oplus.app32_boost_support=1\npersist.sys.tango_zygote32.start=1\n");
    assertEquals(Arrays.asList("zygote_tango（/system/bin/app_process32）", i.evidence.get(0), i.evidence.get(1)), expect(Result.YELLOW, "init.abi32", State.FIX).evidence);
    assertTrue(facts.stop32.contains("/system_ext/etc/init/tango.rc zygote_tango") && facts.stop32.containsAll(later) && facts.stop32.size() == 3);
    ext.rm("etc/build.prop");
    sys.put("system/etc/init/more.rc", "on boot && property:ro.boot.hardware=ranchu\n  setprop drm.service.enabled true\n  setprop qcom.oplus.drmserver \"32\"\n");
    assertEquals("drm（/system/bin/drmserver）", expect(Result.YELLOW, "init.abi32", State.FIX).evidence.get(0));
  }

  @Test
  public void whatStartsAService() throws Exception {
    sys.put("system/bin/old", arm32());
    String head = "service old /system/bin/old\n  disabled\n", loop = "on property:a=1\n  setprop b 1\non property:b=1\n  setprop a 1\n";
    for (String on : new String[] {"on boot\n  start old\n", "on early-init\n  exec_start old\n", "on boot\n  enable old\n", "on init && property:ro.zygote=zygote64\n  restart old\n",
        "on property:sys.boot_completed=1\n  start old\n", "on property:ro.hardware=*\n  start old\n", "on zygote-start && property:ro.crypto.state=unencrypted\n  start old\n", "on init\n  setprop x.y 2\non property:x.y=2\n  start old\n"}) {
      sys.put("system/etc/init/o.rc", head + on);
      expect(Result.YELLOW, "init.abi32", State.FIX);
    }
    String[][] not = {{"on charger\n  start old\n", "只在关机充电时起"}, {"on boot\n  start older\n  stop old\n  setprop old 1\n", "没有脚本会去起它"}, {"", "没有脚本会去起它"},
        {"on boot && property:ro.boot.hardware=qcom\n  start old\n", "虚拟机里是 ranchu"}, {"on property:ro.zygote=zygote32\n  start old\n", "虚拟机里是 zygote64"},
        {"on property:sys.x=1\n  start old\n", "等 sys.x=1 才起"}, {loop + "on property:a=1\n  start old\n", "要 a=1，照脚本看不会有"},
        {"on boot\n  setprop x.y ${ro.z}\non property:x.y=2\n  start old\n", "等 x.y=2 才起"}, {"service up /system/bin/up\n  onrestart restart old\n", "别的服务重启时才会带起它"}};
    for (String[] c : not) {
      sys.put("system/etc/init/o.rc", head + c[0]);
      Item i = expect(Result.GREEN, "init.abi32", State.INFO);
      String e = i.evidence.get(0);
      assertTrue(c[0] + e, e.contains(c[1]));
      boolean later = e.contains("才");
      assertEquals(c[0], later ? 1 : 0, facts.stop32.size());
      assertTrue(i.text, i.text.contains(later ? "1 个开机脚本不直接起" : "不会去起它们") && !i.text.contains("其中"));
    }
  }

  @Test
  public void audioserverThatIs32BitIsNotRed() throws Exception {
    sys.put("system/bin/audioserver", arm32()).put("system/etc/init/a.rc", "service audioserver /system/bin/audioserver\n");
    expect(Result.YELLOW, "init.abi32", State.FIX);
    sys.put("system/bin/surfaceflinger", arm32());  // 这个换不了
    assertEquals(Result.RED, check());
    assertEquals(Collections.singletonList("/system/bin/surfaceflinger"), item("pkg.abi").evidence);
  }

  /** 传音的分区要查；不认识、又看不出挂在哪的不用它，也不能给绿 */
  @Test
  public void otherSystemPartitions() throws Exception {
    MemFs t = new MemFs().put("etc/build.prop", "ro.tranos.version=14\n").put("etc/init/t.rc", "service tran /tr_product/bin/t\n  critical\n");
    parts.put("tr_product", t);
    expect(Result.YELLOW, "init.critical", State.FIX);
    assertEquals("传音", facts.maker()[0]);
    parts.remove("tr_product");
    parts.put("strange", t);
    assertTrue(expect(Result.YELLOW, "pkg.odd", State.ADAPT).evidence.get(0).startsWith("strange（1 MB）：挂载表和系统里都没写它放在哪"));
    parts.remove("strange");
    parts.put("system_other", new MemFs());
    parts.put("vendor_dlkm", new MemFs());
    assertEquals(Result.GREEN, check());
  }

  /** 属性：system、system_ext、vendor、product 依次读，后面的盖掉前面的 */
  @Test
  public void propertyOrderIsLikeInit() throws Exception {
    sys.put("system/build.prop", "ro.build.version.sdk=34\nro.product.cpu.abilist=arm64-v8a\nro.sf.lcd_density=480\nro.hardware.vulkan=adreno\nro.zygote=zygote64_32\n");
    vendor.put("build.prop", "ro.hardware.vulkan=mali\nro.board.platform=kalama\n");
    parts.put("product", new MemFs().put("etc/build.prop", "ro.sf.lcd_density=640\n").put("build.prop", "ro.sf.lcd_density=1\n"));
    check();
    assertEquals(Collections.singletonList("ro.sf.lcd_density=640（/product/etc/build.prop）"), item("dev.props").evidence);
    assertEquals("mali", facts.prop("ro.hardware.vulkan"));
    parts.put("my_product", new MemFs().put("build.prop", "ro.hardware.vulkan=adreno\nro.sf.lcd_density=560\n"));
    check();
    assertEquals(Arrays.asList("ro.sf.lcd_density=560（/my_product/build.prop）", "ro.hardware.vulkan=adreno（/my_product/build.prop）"), item("dev.props").evidence);
  }

  @Test
  public void makerPartitionsNeedInstructions() throws Exception {
    MemFs my = new MemFs().mkdir("app");
    parts.put("my_product", my);
    vendor.put("etc/fstab.qcom", "my_product /my_product erofs ro wait,logical\n");
    assertEquals(Collections.singletonList("my_product"), expect(Result.GREEN, "pkg.mounts", State.UNSURE).evidence);
    parts.put("my_stock", new MemFs());
    my.mkdir("product_overlay/app");
    Item i = expect(Result.GREEN, "pkg.mounts", State.ADAPT);
    assertEquals(Arrays.asList("叠加 /my_product/product_overlay → /product", "单独挂上：my_product、my_stock"), i.evidence);
  }

  // ---- 从别处叠过来的 ----

  private static byte[] jar(String hal) throws Exception {
    return RomKit.zip(false, "classes.dex", RomKit.b("dex\n035\0\"" + hal + "\0"));
  }

  /** 厂商分区里套着的 system_ext、product_overlay：每一步都要看到 */
  @Test
  public void nestedDirectoriesAreChecked() throws Exception {
    for (String at : new String[] {"mi_ext system_ext", "my_product product_overlay", "my_stock system", "tr_region product"}) {
      String part = at.split(" ")[0], in = at.split(" ")[1] + "/", name = at.endsWith("_overlay") ? "product" : at.split(" ")[1];
      clean();
      MemFs m = new MemFs();
      parts.put(part, m);
      m.put(in + "framework/x.jar", jar("vendor.oplus.hardware.urcc.IUrcc"));
      assertTrue(at, expect(Result.YELLOW, "hal.known", State.FIX).evidence.get(0).contains("urcc"));
      assertEquals(at, State.UNSURE, item("hal.refs").state);
      m.rm(in + "framework/x.jar").put(in + "etc/init/x.rc", "service makerd /" + part + "/bin/m\n  critical\n");
      assertEquals(Collections.singletonList("makerd（/" + part + "/" + in + "etc/init/x.rc）"), expect(Result.YELLOW, "init.critical", State.FIX).evidence);
      m.rm(in + "etc/init/x.rc").put(in + "etc/init/hw/y.rc", "service makerd /" + part + "/bin/m\n  reboot_on_failure reboot\n");
      expect(Result.YELLOW, "init.reboot", State.FIX);
      m.rm(in + "etc/init/hw/y.rc").put(in + "etc/vintf/m.xml", "<compatibility-matrix level='7'><hal format='aidl'><name>vendor.maker.x</name></hal></compatibility-matrix>");
      expect(Result.GREEN, "vintf.maker", State.ADAPT);
      m.put(in + "etc/bpf/m.o", RomKit.elf(247, "")).put(in + "etc/bpf/net/n.o", RomKit.elf(247, ""));
      assertEquals(at, 2, expect(Result.GREEN, "bpf", State.UNSURE).evidence.size());
      m.put(in + "etc/selinux/mapping/34.0.cil", "(typeattributeset x_34_0 (gone_type))");
      assertEquals(Arrays.asList("gone_type", "x_34_0"), expect(Result.YELLOW, "sel.refs", State.FIX).evidence);
      m.put(in + "etc/selinux/" + (name.equals("system") ? "plat" : name) + "_sepolicy.cil", "(type gone_type)(typeattribute x_34_0)");
      m.put(in + "etc/selinux/" + (name.equals("system") ? "plat" : name) + "_property_contexts", "ro.q u:object_r:gone_prop:s0\n");
      assertEquals(Collections.singletonList("gone_prop（ro.q）"), expect(Result.YELLOW, "sel.props", State.FIX).evidence);
      m.rm(in + "etc/selinux");
      sys.put("system/bin/surfaceflinger", RomKit.elf(A64, "", "libui.so", "libmaker.so"));
      m.put(in + "lib64/libmaker.so", RomKit.elf(A64, ""));
      expect(Result.GREEN, "sf.libs", State.HAVE);
      ext.rm("apex/com.android.vndk.v34.apex");
      m.put(in + "apex/v.apex", RomKit.apex("com.android.vndk.v34"));
      expect(Result.GREEN, "vndk", State.HAVE);
    }
  }

  /** fstab 里写的来源：mi_ext 挂在 /mnt/vendor 下面、product 里的 pangu、只绑一个文件的 */
  @Test
  public void overlaySourcesInFstabAreChecked() throws Exception {
    MemFs mi = new MemFs().put("odd/fw/x.jar", jar("vendor.xiaomi.hardware.vibratorfeature.IVibrator"));
    parts.put("mi_ext", mi);
    sys.mkdir("mi_ext");
    String mount = "mi_ext /mnt/vendor/mi_ext erofs ro wait,logical\n";
    vendor.put("etc/fstab.qcom", mount + "overlay /system_ext/framework overlay ro,lowerdir=/mnt/vendor/mi_ext/odd/fw/:/system_ext/framework check\n");
    expect(Result.YELLOW, "hal.known", State.FIX);
    assertNull(item("pkg.sources"));
    mi.rm("odd/fw/x.jar").put("pangu/system/etc/init/p.rc", "service pangud /system/bin/p\n  critical\n");
    vendor.put("etc/fstab.qcom", mount + "/mnt/vendor/mi_ext/pangu/system /system none bind,ro check\n");
    assertEquals(Collections.singletonList("pangud（/mi_ext/pangu/system/etc/init/p.rc）"), expect(Result.YELLOW, "init.critical", State.FIX).evidence);
    mi.put("one.v2", "service oned /system/bin/p\n  critical\n");
    vendor.put("etc/fstab.qcom", mount + "/mnt/vendor/mi_ext/one.v2 /system/etc/init/hw/one.rc none bind check\n");
    assertEquals(Collections.singletonList("oned（/mi_ext/one.v2）"), expect(Result.YELLOW, "init.critical", State.FIX).evidence);
    // 从 vendor 里叠到系统上的也要看
    vendor.put("to_sys/v.rc", "service vend /vendor/bin/v\n  critical\n").put("etc/fstab.qcom", "overlay /system/etc/init overlay lowerdir=/vendor/to_sys:/system/etc/init check\n");
    expect(Result.YELLOW, "init.critical", State.FIX);
  }

  /** 叠在上面的盖住下面同名的，只看盖住以后的那个 */
  @Test
  public void upperLayerWins() throws Exception {
    MemFs my = new MemFs().put("l/libui.so", RomKit.elf(A64, "", "libc.so"));
    parts.put("my_product", my);
    String two = "overlay /system/lib64 overlay lowerdir=/my_product/l:/system/lib64 check\n";
    vendor.put("etc/fstab.qcom", two);
    expect(Result.RED, "libui", State.CANNOT);
    vendor.put("etc/fstab.qcom", "overlay /system/lib64 overlay lowerdir=/system/lib64:/my_product/l check\n");  // 反过来就盖不住
    expect(Result.GREEN, "libui", State.HAVE);
    my.put("l2/libui.so", RomKit.elf(A64, "", "android.hardware.graphics.mapper@3.0.so", "libc.so"));  // 后挂的在上面
    vendor.put("etc/fstab.qcom", two + "overlay /system/lib64 overlay lowerdir=/my_product/l2:/system/lib64 check\n");
    expect(Result.GREEN, "libui", State.HAVE);
  }

  /** 来源读不到：影响到的那几条写不确定，不写没问题，也不写没有；不相干的不动 */
  @Test
  public void unreadableSourcesAreUnsure() throws Exception {
    String[][] all = {{"/system_ext/framework", "hal.known hal.refs", "GREEN"}, {"/product/etc/init", "init.critical init.reboot init.wait init.services init.abi32", "GREEN"},
        {"/system/etc/bpf/netd", "bpf", "GREEN"}, {"/product/etc/vintf/a.xml", "vintf.maker", "GREEN"}, {"/system/etc/selinux", "sel.refs sel.props", "UNKNOWN"},
        {"/system_ext/lib64", "sf.libs core.libs libui", "UNKNOWN"}, {"/product/media", "", "GREEN"}, {"/vendor/etc/init", null, "GREEN"}};
    for (String[] a : all) for (String src : new String[] {"/mnt/x/y", "/my_gone/z", "/system_ext/link", "${x}/y"}) {
      clean();
      ext.put("link", "-> /nowhere/z");
      vendor.put("etc/fstab.qcom", "overlay " + a[0] + " overlay ro,lowerdir=" + src + ":" + a[0] + " check\n");
      assertEquals(a[0], Result.valueOf(a[2]), check());
      Item s = item("pkg.sources");
      if (a[1] == null) {
        assertNull(s);
        continue;
      }
      assertEquals(Collections.singletonList(src + " → " + a[0]), s.evidence);
      assertTrue(s.unread && s.state == State.UNSURE);
      for (String id : a[1].split(" ")) if (!id.isEmpty()) assertEquals(a[0] + " " + id, State.UNSURE, item(id).state);
      if (a[1].isEmpty()) for (Item i : items) assertTrue(i.id, i == s || i.id.equals("pkg.unmounted") || i.state != State.UNSURE);
    }
    // 整个分区的内容都从没读到的地方来：没有 VNDK 不能说成没有
    clean();
    ext.rm("apex/com.android.vndk.v34.apex");
    sys.rm("system/etc/selinux/mapping/34.0.cil");
    vendor.put("etc/fstab.qcom", "/mnt/x /system_ext none bind check\n");
    assertEquals(Result.UNKNOWN, check());
    for (Item i : items) assertTrue(i.id + i.text, i.state != State.FIX && i.state != State.CANNOT);
    // 根目录下空着的目录是给别的分区留的，不能当成里面没有东西
    clean();
    sys.mkdir("mnt/later").put("odd/x.jar", new byte[9]);
    vendor.put("etc/fstab.qcom", "/mnt/later /system_ext/framework none bind check\n");
    expect(Result.GREEN, "hal.known", State.UNSURE);
    assertEquals(1, item("pkg.sources").evidence.size());
    // 盖在上面的没读到，下面的 libui 不能算数
    clean();
    sys.put("system/lib64/libui.so", RomKit.elf(A64, "", "libc.so"));
    vendor.put("etc/fstab.qcom", "overlay /system/lib64 overlay lowerdir=/mnt/x:/system/lib64 check\noverlay /product/app overlay ro check\n");
    expect(Result.UNKNOWN, "libui", State.UNSURE);
    assertEquals(Arrays.asList("/mnt/x → /system/lib64", "overlay → /product/app"), item("pkg.sources").evidence);
    // 在读得到的分区里没有，就是没有
    clean();
    vendor.put("etc/fstab.qcom", "overlay /system_ext/framework overlay lowerdir=/product/none:/system_ext/framework nofail\n");
    assertEquals(Result.GREEN, check());
    assertNull(item("pkg.sources"));
    assertEquals(State.HAVE, item("hal.known").state);
  }

  /** 链接绕圈、互相叠加、几千行：每处只算一次，个数有上限，到了上限不说没问题 */
  @Test(timeout = 60000)
  public void overlaysAreBounded() throws Exception {
    MemFs mi = new MemFs().put("system_ext", "-> /mi_ext/a").put("a", "-> /mi_ext/system_ext").put("system", "-> /system").put("product", "-> /product").mkdir("in");
    parts.put("mi_ext", mi);
    vendor.put("etc/fstab.qcom", "overlay /system_ext overlay lowerdir=/product:/system_ext x\noverlay /product overlay lowerdir=/system_ext:/product x\n"
        + "/product /product none bind x\n/product/../product/. /system_ext none bind x\n");
    assertEquals(Result.GREEN, check());
    Set<String> seen = new HashSet<>();
    for (RomRoots.Root r : facts.from.all) assertTrue(r.toString(), seen.add(r.toString()));
    assertEquals("[/system → /system, /system_ext → /system_ext, /product → /product, /mi_ext → /mi_ext, /product → /system_ext, /system_ext → /product]", facts.from.all.toString());
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < 1500; i++) {
      mi.mkdir("in/" + i);
      b.append("overlay /system/framework overlay lowerdir=/mi_ext/in/").append(i).append(":/system/framework x\n");
    }
    vendor.put("etc/fstab.qcom", b.toString());
    check();
    assertEquals(RomRoots.MAX, facts.from.all.size());
    assertEquals(State.UNSURE, item("hal.known").state);
    assertEquals("来源太多，后面的没有看", item("pkg.sources").evidence.get(0));
    vendor.put("etc/fstab.qcom", b + b.toString());  // 表本身太长
    check();
    assertTrue(item("pkg.mounts").unread);
  }

  /** 系统里给 my_* 留了位置、挂载表也要挂，包里却没有 */
  @Test
  public void missingMakerPartitionsAreNoticed() throws Exception {
    sys.mkdir("my_product").mkdir("my_manifest").mkdir("mnt").put("cust", "-> /product").mkdir("tr_x/full");
    Item i = expect(Result.UNKNOWN, "pkg.parts", State.UNSURE);
    assertEquals(Arrays.asList("my_manifest", "my_product"), i.evidence);
    assertTrue(i.unread);
    assertEquals(State.UNSURE, item("pkg.mounts").state);
    assertEquals(State.UNSURE, item("pkg.disks").state);
    parts.put("my_product", new MemFs());
    parts.put("my_manifest", new MemFs());
    expect(Result.GREEN, "pkg.parts", State.ADAPT);
    vendor.put("etc/fstab.qcom", "system_ext /system_ext erofs ro wait\nmy_region /my_region erofs ro wait\n/dev/block/by-name/mi_ext_a /mnt/vendor/mi_ext erofs ro wait\nvendor_x /v ext4 ro wait\n");
    assertEquals(Arrays.asList("mi_ext", "my_region"), expect(Result.UNKNOWN, "pkg.parts", State.UNSURE).evidence);
  }

  /** 真的 ColorOS 15：根目录有个空的 my_reserve，挂载表和包里都没有它。v153 说「请选完整的包」，整个包没有结论 */
  @Test
  public void aPlaceholderDirectoryIsNotAMissingPartition() throws Exception {
    sys.mkdir("my_product").mkdir("my_reserve");
    parts.put("my_product", new MemFs());
    String t = "system /system erofs ro wait,logical\n";
    vendor.put("etc/fstab.qcom", t);  // 表里没有别的 my_*：可能是别人家的 vendor，不敢说
    assertEquals(Collections.singletonList("my_reserve"), expect(Result.UNKNOWN, "pkg.parts", State.UNSURE).evidence);
    vendor.put("etc/fstab.qcom", t += "my_product /mnt/vendor/my_product erofs ro wait,logical\n");
    Item i = expect(Result.GREEN, "pkg.parts", State.ADAPT);
    assertTrue(i.text, i.text.contains("my_reserve，没有也行"));
    assertEquals(State.HAVE, item("pkg.disks").state);
    for (String more : new String[] {"my_reserve_a /x erofs ro wait\n", "/mnt/vendor/my_reserve /my_reserve none ro,bind wait\n", "/dev/block/x /my_reserve ext4 ro wait\n"}) {
      vendor.put("etc/fstab.qcom", t + more);
      expect(Result.UNKNOWN, "pkg.parts", State.UNSURE);
    }
    // 真的 OxygenOS 16（KB2003）：my_reserve 从 /data 里的文件挂，每行都是 nofail
    String loop = "loop@/data/reserve/reserve.img /mnt/vendor/my_reserve ext4 ro nofail,latemount\n", bind = "/mnt/vendor/my_reserve /my_reserve none ro,bind nofail,latemount\n";
    vendor.put("etc/fstab.qcom", t + loop + bind);
    assertTrue(expect(Result.GREEN, "pkg.parts", State.ADAPT).text.contains("my_reserve，没有也行"));
    assertNull(item("pkg.sources"));
    for (Item x : items) assertTrue(x.id + x.text + x.evidence, x.state != State.UNSURE);
    vendor.put("etc/fstab.qcom", t + loop + bind.replace("nofail", "wait"));  // 有一行非要不可
    expect(Result.UNKNOWN, "pkg.parts", State.UNSURE);
    vendor.put("etc/fstab.qcom", t + bind);  // 只有绑定，不知道是谁挂的
    expect(Result.UNKNOWN, "pkg.parts", State.UNSURE);
    // 真的 ColorOS 17：备用挂载表里有个 my_odm，写着 nofail
    vendor.put("etc/fstab.qcom", t);
    vendor.put("etc/fstab.at.qcom", "my_odm /odm ext4 ro wait,logical,nofail\n");
    assertTrue(expect(Result.GREEN, "pkg.parts", State.ADAPT).text.contains("没有 my_odm、my_reserve，没有也行"));
    vendor.put("etc/fstab.qcom", t + "my_odm /odm ext4 ro wait,logical\n");  // 另一张表非要不可
    assertEquals(Collections.singletonList("my_odm"), expect(Result.UNKNOWN, "pkg.parts", State.UNSURE).evidence);
  }

  /** 整个 system_ext 没读到：里面可能就有，别的条不能说「没有」，也不能说「没问题」 */
  @Test
  public void anUnreadSystemPartitionMakesTheRestUnsure() throws Exception {
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.parts.get("system_ext").why = "是增量的，要有旧版本才能还原";
    p.parts.get("system_ext").fs = null;
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    assertEquals(Result.UNKNOWN, RomRules.result(items, RomRules.TABLE));
    for (String id : "init.critical init.services bpf vintf.maker hal.known hal.refs sel.props dev.props hwsm vndk".split(" "))
      assertEquals(id, State.UNSURE, item(id).state);
    assertEquals(Collections.singletonList("system_ext：是增量的，要有旧版本才能还原"), item("bpf").evidence);
  }

  /** 真的 ColorOS 17：my_product 里还写着 14.0，my_manifest 里才是 17.0.2 */
  @Test
  public void myManifestHasTheLastWord() throws Exception {
    parts.put("my_manifest", new MemFs().put("build.prop", "ro.build.version.oplusrom.display=17.0.2\n"));
    parts.put("my_product", new MemFs().put("build.prop", "ro.build.version.oplusrom.display=14.0\n"));
    check();
    assertEquals("17.0.2", facts.maker()[1]);
  }

  /** vendor 读不了：要说出来，靠它的挂载表也不能说没有 */
  @Test
  public void unreadableVendorIsReported() throws Exception {
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.parts.get("vendor").why = "是 F2FS，现在不会读";
    p.parts.get("vendor").fs = null;
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    assertEquals(Collections.singletonList("vendor：是 F2FS，现在不会读"), item("pkg.vendor").evidence);
    assertTrue(item("pkg.vendor").state == State.UNSURE && item("pkg.vendor").unread);
    assertTrue(item("pkg.mounts").state == State.UNSURE && item("pkg.mounts").unread);
    // 挂载表没读到，别处叠过来的也就不知道
    for (String id : "init.critical hal.known hal.refs bpf".split(" ")) assertEquals(id, State.UNSURE, item(id).state);
    assertNull(item("pkg.sources"));
    assertEquals(State.HAVE, item("pkg.android").state);
    assertEquals(Result.GREEN, RomRules.result(items, RomRules.TABLE));
    assertEquals(Result.GREEN, check());
    assertNull(item("pkg.vendor"));
    parts.remove("vendor");  // 根本没有给
    expect(Result.GREEN, "pkg.mounts", State.UNSURE);
  }

  /** OPLUS 的共用分区里写的是 ossi，真的机型在 my_manifest 里 */
  /** 真的系统都有 fstab.postinstall，那不是手机的挂载表 */
  @Test
  public void postinstallIsNotTheMountTable() throws Exception {
    sys.put("system/etc/fstab.postinstall", "#<src> <mnt_point> <type>\nsystem /postinstall ext4 ro,nosuid,nodev,noexec\n");
    parts.remove("vendor");
    expect(Result.GREEN, "pkg.mounts", State.UNSURE);
    clean();
    vendor.put("etc/fstab.qcom", "system /system erofs ro wait\n");
    expect(Result.GREEN, "pkg.mounts", State.HAVE);
    MemFs odm = new MemFs();
    parts.put("odm", odm);
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.parts.get("odm").why = "读不了";
    p.parts.get("odm").fs = null;
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    assertEquals(State.UNSURE, item("pkg.mounts").state);
    assertEquals(State.UNSURE, item("init.critical").state);
  }

  /** 挂载表太长、后面的没看：别处叠过来的不知道，不能说没有 */
  @Test
  public void cutMountTableIsUnsure() throws Exception {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < 2100; i++) b.append("/dev/x").append(i).append(" /mnt/x ext4 ro wait\n");
    ext.put("pangu/x.jar", jar("vendor.xiaomi.hardware.vibratorfeature"));
    vendor.put("etc/fstab.qcom", b + "overlay /system/framework overlay lowerdir=/system_ext/pangu:/system/framework check\n");
    expect(Result.GREEN, "hal.known", State.UNSURE);
    assertEquals(State.UNSURE, item("init.critical").state);
  }

  /** 真的一加 13 国际版 OxygenOS 16：官方包不带 my_company、my_preload。v154 因为它们整个包没有结论，十几条都写「没有全查到」 */
  @Test
  public void stubPartitionsLeftOutOfTheOtaCountAsEmpty() throws Exception {
    parts.put("my_product", new MemFs());
    StringBuilder t = new StringBuilder("system /system erofs ro wait,logical\n");
    for (String n : "my_product my_company my_preload".split(" ")) {
      sys.mkdir(n);
      t.append(n).append(" /mnt/vendor/").append(n).append(" erofs ro wait,logical\n");
      t.append("/mnt/vendor/").append(n).append(" /").append(n).append(" none ro,bind wait,nofail\n");
    }
    vendor.put("etc/fstab.qcom", t.toString());
    Item i = expect(Result.GREEN, "pkg.blank", State.ADAPT);
    assertEquals(Arrays.asList("my_company", "my_preload"), i.evidence);
    assertNull(item("pkg.sources"));
    for (Item x : items) assertTrue(x.id + x.text + x.evidence, x.state != State.UNSURE);
    // 根目录里连空目录都没有，也一样
    sys.rm("my_company");
    expect(Result.GREEN, "pkg.blank", State.ADAPT);
    assertNull(item("pkg.sources"));
    // 别的 my_* 少了还是少了，每处只说一次
    vendor.put("etc/fstab.qcom", t + "my_region /mnt/vendor/my_region erofs ro wait\n/mnt/vendor/my_region /my_region none ro,bind wait\n");
    assertEquals(Collections.singletonList("my_region"), expect(Result.UNKNOWN, "pkg.parts", State.UNSURE).evidence);
    assertTrue(item("pkg.parts").text.contains("请选完整的包"));
    assertEquals(Collections.singletonList("/mnt/vendor/my_region → /my_region"), item("init.critical").evidence);
    // 包自己带了，就看包里的
    parts.put("my_company", new MemFs());
    parts.put("my_preload", new MemFs());
    vendor.put("etc/fstab.qcom", t.toString());
    assertEquals(Result.GREEN, check());
    assertNull(item("pkg.blank"));
  }

  private Result noRegion(String table, String... more) throws Exception {
    vendor.put("etc/fstab.qcom", "system /system erofs ro wait,logical\nmy_product /mnt/vendor/my_product erofs ro wait\n" + table);
    for (String m : more) vendor.put("etc/fstab.at.qcom", m);
    return check();
  }

  /** 写着 nofail 只是说没有也能开机，不是说里面没有东西：手机上可能有，包里没给 */
  @Test
  public void nofailAloneDoesNotMeanEmpty() throws Exception {
    sys.mkdir("my_product").mkdir("my_region");
    parts.put("my_product", new MemFs());
    String real = "my_region /mnt/vendor/my_region erofs ro wait,logical,nofail\n", bind = "/mnt/vendor/my_region /my_region none ro,bind wait,nofail\n";
    assertEquals(Result.UNKNOWN, noRegion(real + bind));
    assertEquals(Collections.singletonList("my_region"), item("pkg.parts").evidence);
    assertEquals(State.UNSURE, item("init.critical").state);
    assertEquals(Result.UNKNOWN, noRegion(real, "my_region /odm ext4 ro wait,nofail\n"));  // 有的挂到芯片那边，有的挂到系统这边
    // 挂到别处的，不知道谁会用；只有挂到芯片那一边的才算没有也行
    for (String at : "/my_product/region /system/etc/init /my_region/ /mnt/oplus/region".split(" "))
      assertEquals(at, Result.UNKNOWN, noRegion("my_region " + at + " erofs ro wait,logical,nofail\n"));
    // 只用到它里面的一个目录，也是在用它
    assertEquals(Result.UNKNOWN, noRegion("overlay /system/lib64 overlay ro,lowerdir=/my_region/lib64:/system/lib64 check\n"));
    assertEquals(State.UNSURE, item("libui").state);
    String file = "loop@/data/r.img /mnt/vendor/my_region ext4 ro nofail\n";
    assertEquals(Result.GREEN, noRegion(file + bind));
    assertEquals(Result.UNKNOWN, noRegion(file + "overlay /system/lib64 overlay ro,lowerdir=/mnt/vendor/my_region/lib64/:/system/lib64 check\n"));
    // 有一张表没读到：里面可能写着非要不可
    char[] big = new char[5 << 20];
    Arrays.fill(big, '#');
    assertEquals(Result.UNKNOWN, noRegion(new String(big), "system /system erofs ro wait\nmy_product /my_product erofs ro wait\n" + file));
    assertEquals(Collections.singletonList("my_region"), item("pkg.parts").evidence);
  }

  /** nofail 的没挂上时，那里原来的东西还在 */
  @Test
  public void aSkippedMountDoesNotHideWhatIsThere() throws Exception {
    sys.mkdir("my_product");
    parts.put("my_product", new MemFs().put("my_region/lib64/libui.so", RomKit.elf(A64, "", "libc.so")));
    noRegion("loop@/data/r.img /my_product/my_region ext4 ro nofail\noverlay /system/lib64 overlay ro,lowerdir=/my_product/my_region/lib64:/system/lib64 check,nofail\n");
    assertTrue(item("libui").text, item("libui").state != State.HAVE);
  }

  /** 挂载表很长、一行里来源很多时，也要很快，到时间能停 */
  @Test(timeout = 20000)
  public void longMountTablesAreReadOnce() throws Exception {
    StringBuilder t = new StringBuilder();
    for (int i = 0; i < 1900; i++) t.append("my_").append(i).append(" /m/my_").append(i).append(" e r nofail\n");
    t.append("overlay /odm/x overlay lowerdir=a");
    for (int i = 0; i < 450000; i++) t.append(":a");
    vendor.put("etc/fstab.qcom", t.append(" nofail\n").toString());
    check();
  }

  /** 看得出还有挂载表没读到：别的条、盘的数量都不能说「没问题」 */
  @Test
  public void aMissingMountTableIsNoticed() throws Exception {
    String sysLine = "system /system erofs ro wait,logical\n";
    for (int i = 0; i < 3; i++) {
      vendor.rm("etc/fstab.qcom");
      if (i == 0) vendor.put("etc/fstab.qcom", sysLine + "odm /odm erofs ro wait,logical\n");  // odm 没有给，里面可能还有一张
      if (i == 1) vendor.put("etc/x", "");  // vendor 里一张也没有
      if (i == 2) vendor.put("etc/fstab.qcom", "-> /odm/etc/fstab.qcom");
      check();
      for (String id : "init.critical bpf vintf.maker pkg.disks".split(" ")) assertEquals(i + id, State.UNSURE, item(id).state);
      if (i == 1) vendor.put("etc/fstab.qcom", "");
    }
    vendor.rm("etc/fstab.qcom");
    vendor.put("etc/fstab.qcom", sysLine + "my_odm /odm erofs ro wait,logical,nofail\n");  // 这个不是 odm
    check();
    assertEquals(State.HAVE, item("init.critical").state);
    assertEquals(State.HAVE, item("pkg.disks").state);
  }

  /** 选的不是 OTA 包：不能说成「官方 OTA 包不带」 */
  @Test
  public void blankWordsFitTheFile() throws Exception {
    sys.mkdir("my_company");
    assertTrue(expect(Result.GREEN, "pkg.blank", State.ADAPT).text.contains("你选的文件里没有"));
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.ota = true;
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    assertTrue(item("pkg.blank").text, item("pkg.blank").text.contains("官方 OTA 包一般不带"));
  }

  /** 写明只更新一部分、又没有 vendor：手机上那份挂载表没有给，不能说没有别的来源 */
  @Test
  public void aPartialPackageWithoutVendorIsNotFullyRead() throws Exception {
    parts.remove("vendor");
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.partial = true;
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    for (String id : "init.critical bpf vintf.maker".split(" ")) assertEquals(id, State.UNSURE, item(id).state);
  }

  /** 只更新一部分分区的包：少的是手机沿用原来的，不能叫人去找「完整的包」 */
  @Test
  public void aPartialPackageSaysWhyPartitionsAreAbsent() throws Exception {
    vendor.put("etc/fstab.qcom", "system /system erofs ro wait\nmy_region /my_region erofs ro wait\n");
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.partial = true;
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    assertTrue(item("pkg.parts").text, item("pkg.parts").text.contains("沿用原来的"));
  }

  /** 很多条因为同一个原因没有结论：复制的文字里只写一段 */
  @Test
  public void manyBlindItemsAreOneParagraph() throws Exception {
    sys.mkdir("my_region");
    check();
    String t = RomCheck.report(facts, items, RomRules.result(items, RomRules.TABLE), 1).toText();
    assertEquals(t, t.indexOf(RomReport.BLIND), t.lastIndexOf(RomReport.BLIND));
    assertTrue(t, t.contains("[init.critical]") && t.contains("、[bpf]"));
    // 依据不一样的分开写，每条自己的原因都在
    Item x = new Item("a", RomReport.Group.values()[0], "甲", State.UNSURE, RomReport.BLIND, Arrays.asList("一"), true);
    Item y = new Item("b", RomReport.Group.values()[0], "乙", State.UNSURE, RomReport.BLIND, Arrays.asList("二"), true);
    Item z = new Item("c", RomReport.Group.values()[0], "丙", State.UNSURE, RomReport.BLIND, Arrays.asList("一"), true);
    t = RomCheck.report(facts, Arrays.asList(x, y, z), Result.UNKNOWN, 1).toText();
    assertTrue(t, t.contains("[a] 甲、[c] 丙：" + RomReport.BLIND + "\n  · 一\n[b] 乙：" + RomReport.BLIND + "\n  · 二\n"));
    assertEquals(t, t.indexOf("· my_region：包里没有"), t.lastIndexOf("· my_region：包里没有"));
  }

  /** 小米的 cust 不在 OTA 包里：说清楚，但不能叫人去找「完整的包」，也不挡结论 */
  @Test
  public void custIsNeverInAnOta() throws Exception {
    vendor.put("etc/fstab.qcom", "/dev/block/bootdevice/by-name/cust /cust ext4 ro,nosuid wait,check\n");
    sys.mkdir("cust");
    assertEquals(Collections.singletonList("cust"), expect(Result.GREEN, "pkg.away", State.UNSURE).evidence);
    assertEquals(State.ADAPT, item("pkg.parts").state);
    parts.put("cust", new MemFs());
    assertEquals(Result.GREEN, check());
    assertNull(item("pkg.away"));
  }

  @Test
  public void coveredFilesCountOnce() throws Exception {
    byte[] o = RomKit.elf(A64, "", "");
    sys.put("system/etc/bpf/mk.o", o).put("system/apex/bad.apex", new byte[9]);
    ext.put("o/bpf/mk.o", o).put("o/apex/bad.apex", new byte[9]);
    vendor.put("etc/fstab.qcom", "overlay /system/etc/bpf overlay lowerdir=/system_ext/o/bpf:/system/etc/bpf check\n"
        + "overlay /system/apex overlay lowerdir=/system_ext/o/apex:/system/apex check\n");
    check();
    assertEquals(Collections.singleton("/system_ext/o/bpf/mk.o"), facts.bpf.keySet());
    assertEquals(Collections.singletonList("/system_ext/o/apex/bad.apex"), facts.badApex);
  }

  @Test
  public void modelIsTheRealOne() throws Exception {
    parts.put("product", new MemFs().put("etc/build.prop", "ro.product.product.model=ossi\nro.product.product.brand=oplus\n"));
    MemFs m = new MemFs().put("build.prop", "ro.product.model=PJD110\nro.product.brand=OnePlus\n");
    parts.put("my_manifest", m);
    assertEquals("OnePlus PJD110", report(null).model);
    m.rm("build.prop");
    assertEquals("OP5929L1", report("OP5929L1").model);
    assertEquals("", report(null).model);
    vendor.put("build.prop", "ro.product.vendor.model=QSSI\n").put("odm", new byte[0]);
    assertEquals("", report(null).model);
  }

  private RomReport report(String device) throws Exception {
    Result r = check();
    if (device != null) facts.pkg.meta.put("pre-device", device);
    return RomCheck.report(facts, items, r, 1);
  }

  /** 32 位的核心程序没有读依赖，不能算在「没问题」里 */
  @Test
  public void core32BitIsNotCountedAsChecked() throws Exception {
    sys.put("system/bin/audioserver", arm32());
    check();
    Item i = item("core.libs");
    assertEquals(State.INFO, i.state);
    assertTrue(i.text, i.text.startsWith("1 个核心程序") && i.text.contains("另外 1 个不是 64 位的"));
    assertEquals(Collections.singletonList("/system/bin/audioserver"), i.evidence);
    vendor.put("etc/fstab.qcom", "/mnt/x /system/lib64 none bind check\n");
    check();
    assertEquals(State.UNSURE, item("core.libs").state);
    sys.put("system/bin/surfaceflinger", arm32());
    check();
    assertEquals(State.UNSURE, item("sf.libs").state);
  }

  /** 只有 HyperOS 2 起才有的，不给 HyperOS 1 看；看不出版本就照写 */
  @Test
  public void troubleFollowsTheVersion() throws Exception {
    for (String v : new String[] {"OS1.0", "OS2.0", "OS3.0.4", "x"}) {
      sys.put("system/build.prop", "ro.build.version.sdk=34\nro.product.cpu.abilist=arm64-v8a\nro.mi.os.version.name=" + v + "\n");
      check();
      String e = item("dev.known").evidence.toString();
      assertEquals(v, !v.equals("OS1.0"), e.contains("HyperOS 2"));
      assertTrue(e, e.contains("millet"));
    }
  }

  /** 有的 jar 没查到，或者一个都没有：不能说没碰到就是没问题 */
  @Test
  public void jarsThatWereNotReadAreUnsure() throws Exception {
    ext.put("framework/bad.jar", new byte[5000]);
    expect(Result.GREEN, "hal.known", State.UNSURE);
    ext.rm("framework");
    sys.rm("system/framework");
    expect(Result.GREEN, "hal.known", State.UNSURE);
  }

  /** 库哪里都没有是一条真的发现，不能说成「没读出来」 */
  @Test
  public void notFoundIsNotTheSameAsNotRead() throws Exception {
    sys.put("system/bin/surfaceflinger", RomKit.elf(A64, "", "libui.so", "libmaker.so"));
    expect(Result.UNKNOWN, "sf.libs", State.UNSURE);
    assertEquals("有要紧的东西没找到或者拿不准，不下结论：画面合成要的库", RomRules.headline(Result.UNKNOWN, items));
    assertFalse(item("sf.libs").unread);
    sys.put("system/lib64/libui.so", new byte[100]);
    assertEquals(Result.UNKNOWN, check());
    assertTrue(item("libui").unread);
    assertEquals("关键的地方没读出来，不下结论", RomRules.headline(Result.UNKNOWN, items));
  }

  /** 只在 vendor 里有的库，标题不能说成已经知道怎么补 */
  @Test
  public void headlinesDoNotPromise() throws Exception {
    sys.put("system/bin/surfaceflinger", RomKit.elf(A64, "", "libui.so", "libmaker.so"));
    vendor.put("lib64/libmaker.so", RomKit.elf(A64, ""));
    expect(Result.YELLOW, "sf.libs", State.FIX);
    assertEquals("有 1 处要处理，有办法试，处理了也不一定能开机", RomRules.headline(Result.YELLOW, items));
  }

  /** 靠 import 进来的脚本；只有等文件的 wait 不会卡住 */
  @Test
  public void importsAndWaits() throws Exception {
    ext.put("etc/init/a.rc", "import /system_ext/etc/other/m.rc\nimport /vendor/etc/init/v.rc\nimport /system_ext/etc/init/a.rc\n");
    ext.put("etc/other/m.rc", "import /system_ext/etc/init/a.rc\nservice makerd /system_ext/bin/m\n  critical\n");
    vendor.put("etc/init/v.rc", "service vend /vendor/bin/v\n  critical\n");
    assertEquals(Collections.singletonList("makerd（/system_ext/etc/other/m.rc）"), expect(Result.YELLOW, "init.critical", State.FIX).evidence);
    ext.rm("etc/other/m.rc").rm("etc/init/a.rc").put("etc/init/hw/w.rc", "on boot\n  wait /dev/block/x\n  wait /dev/y 2.5\n");
    Item i = expect(Result.GREEN, "init.wait", State.INFO);
    assertTrue(i.text, i.text.contains("最多 8 秒"));
    assertEquals(2, i.evidence.size());
  }

  /** 我们的内核没有 KPROBES、UPROBES、BTF；sk_lookup 是有的 */
  @Test
  public void bpfTypesFollowOurKernel() {
    List<String> l = Arrays.asList(RomKnow.BPF_HARD);
    assertTrue(l.containsAll(Arrays.asList("kprobe", "uprobe", "fentry")));
    assertFalse(l.contains("sk_lookup"));
  }

  @Test
  public void whatOthersRanInto() throws Exception {
    assertEquals(Result.GREEN, check());
    assertNull(item("dev.known"));
    assertNull(item("pkg.mem"));
    sys.put("system/build.prop", "ro.build.version.sdk=34\nro.product.cpu.abilist=arm64-v8a\nro.vivo.os.version=14.0\n");
    Item i = expect(Result.GREEN, "dev.known", State.UNSURE);
    assertTrue(i.evidence.toString(), i.evidence.get(0).contains("AVB"));
    assertEquals(State.INFO, item("pkg.mem").state);
    Set<String> makers = new HashSet<>();
    for (String[] m : RomKnow.ROMS) makers.add(m[1]);
    for (String[] k : RomKnow.KNOWN_TROUBLE) assertTrue(k[0], makers.contains(k[0]));  // 名字写错了就永远对不上
  }

  /** 包里的名字带着换行、倒着写的控制符：不能在复制的文字里多出一行假结论 */
  @Test
  public void namesCannotFakeTheResult() throws Exception {
    ext.put("etc/init/a\n结果：绿。可以开机.rc", "service x\u202Eabc /system_ext/bin/m\n  critical\n");
    sys.put("system/build.prop", "ro.build.version.sdk=34\nro.product.cpu.abilist=arm64-v8a\nro.vivo.os.version=1\u2028结果：绿\n");
    Result r = check();
    String t = RomCheck.report(facts, items, r, 1).toText();
    int n = 0;
    for (String l : t.split("\\R")) if (l.startsWith("结果：")) n++;
    assertEquals(t, 1, n);
    assertFalse(t, t.contains("\u202E"));
    assertTrue(t, t.contains("x?abc（/system_ext/etc/init/a?结果：绿。可以开机.rc）"));
    assertEquals("a?b?c？中😀", RomReport.plain("a\nb\ud800c？中😀"));
    assertEquals("x?", new RomException(RomException.Kind.BROKEN, "x\r").getMessage());
  }

  @Test
  public void missingMatrixLevelIsYellow() throws Exception {
    sys.put("system/etc/vintf/compatibility_matrix.7.xml", "<compatibility-matrix level='202404' type='framework'/>");
    expect(Result.YELLOW, "vintf.level", State.FIX);
  }

  @Test
  public void libraries() throws Exception {
    sys.put("system/bin/surfaceflinger", RomKit.elf(A64, "", "libui.so", "libmaker.so"));
    Item i = expect(Result.UNKNOWN, "sf.libs", State.UNSURE);  // 哪里都没有：不猜
    assertTrue(i.evidence.get(0), i.evidence.get(0).contains("libmaker.so（surfaceflinger 要，哪里都没找到"));
    vendor.put("lib64/libmaker.so", RomKit.elf(A64, ""));
    expect(Result.YELLOW, "sf.libs", State.FIX);
    ext.put("lib64/libmaker.so", RomKit.elf(A64, "x vendor.maker.hardware.screen@1.0::IScreen/default", "libdeep.so"));
    i = expect(Result.UNKNOWN, "sf.libs", State.UNSURE);  // 一层层往下查
    assertTrue(i.evidence.get(0), i.evidence.get(0).contains("libdeep.so（libmaker.so 要"));
    assertEquals(Collections.singletonList("vendor.maker.hardware.screen@1.0::IScreen"), item("sf.hals").evidence);
  }

  @Test
  public void libuiPatchIsTheSameAsVinit() throws Exception {
    // bl X; cmp w0,#35; b.gt; mov w0,#16 …… 两处都调同一个 X
    java.nio.ByteBuffer b = RomKit.le(64);
    b.putInt(8, 0x94000006).putInt(12, 0x71008c1f).putInt(16, 0x5400004c).putInt(20, 0x52800200);
    assertEquals(1, RomFacts.libuiFix(b.array()));
    b.putInt(40, 0x97fffffe).putInt(44, 0x71008c1f).putInt(48, 0x5400004c).putInt(52, 0x94000001);
    assertEquals(2, RomFacts.libuiFix(b.array()));
    b.putInt(40, 0x94000006);  // 调的不是同一个
    assertEquals(-1, RomFacts.libuiFix(b.array()));
    b.putInt(40, 0x97fffffe).putInt(20, 0);  // 后面不认识
    assertEquals(-1, RomFacts.libuiFix(b.array()));
    assertEquals(0, RomFacts.libuiFix(new byte[64]));
    sys.put("system/lib64/libui.so", RomKit.elf(A64, "x require_gralloc4_or_newer x", "android.hardware.graphics.mapper@3.0.so"));
    expect(Result.YELLOW, "libui", State.FIX);
  }

  // ---- 不确定和要适配的，不改变颜色 ----

  @Test
  public void makerExtrasDoNotChangeTheResult() throws Exception {
    vendor.put("etc/fstab.qcom", "overlay /product/app overlay ro,lowerdir=/mi_ext/product/app:/product/app check\n/mnt/a /product/b none bind check\n"
        + "/dev/block/x /data f2fs noatime,inlinecrypt fileencryption=aes-256-xts,quota\n");
    vendor.put("build.prop", "ro.board.platform=pineapple\n");
    vendor.put("etc/vintf/manifest.xml", "<manifest target-level=\"8\"><hal format=\"aidl\"><name>vendor.maker.hardware.light</name></hal></manifest>");
    ext.put("etc/init/m.rc", "on boot\n wait /dev/maker 5\n wait_for_prop vendor.maker.ready 1\n write /proc/maker/x 1\nservice makerd /system_ext/bin/m\n");
    ext.put("etc/bpf/maker.o", RomKit.elf(247, "")).put("framework/m.jar",
        RomKit.zip(false, "classes.dex", RomKit.b("dex\n035\0%vendor$maker$hardware$light$ILight$Stub\0 vendor.maker.hardware.gone.IGone\0")));
    sys.put("system/build.prop", "ro.build.version.sdk=35\nro.product.cpu.abilist=arm64-v8a\nro.sf.lcd_density=640\n");
    assertEquals(Result.GREEN, check());
    assertEquals(Arrays.asList("叠加 /mi_ext/product/app:/product/app → /product/app", "绑定 /mnt/a → /product/b"), item("pkg.mounts").evidence);
    assertEquals(State.ADAPT, item("pkg.mounts").state);
    assertTrue(item("data.crypt").evidence.toString(), item("data.crypt").evidence.contains("fileencryption=aes-256-xts"));
    assertEquals(1, item("init.wait").evidence.size());  // 只有 wait_for_prop 会一直等
    assertTrue(item("init.wait").evidence.get(0).startsWith("wait_for_prop vendor.maker.ready"));
    assertEquals(State.UNSURE, item("init.wait").state);
    assertEquals(Collections.singletonList("/proc/maker/x"), item("dev.nodes").evidence);
    assertEquals(State.UNSURE, item("bpf").state);
    assertEquals(Collections.singletonList("ro.sf.lcd_density=640（/system/build.prop）"), item("dev.props").evidence);
    assertEquals(new ArrayList<>(Arrays.asList("vendor.maker.hardware.light.ILight.Stub", "vendor.maker.hardware.gone.IGone")).size(), item("hal.refs").evidence.size());
    assertTrue(item("hal.refs").text, item("hal.refs").text.contains("1 个原来的 vendor 里有"));
    assertTrue(RomRules.headline(Result.GREEN, items).contains("不确定"));
  }

  @Test
  public void knownTroubleMakersAreYellow() throws Exception {
    ext.put("framework/m.jar", RomKit.zip(false, "classes.dex", RomKit.b("dex\n035\0\"vendor$oplus$hardware$urcc$IUrcc\0")));
    expect(Result.YELLOW, "hal.known", State.FIX);
  }

  /** 「我们缺的」那张表：每行都认得到、也都有认不到的时候；三家不串；一个接口不说两遍 */
  @Test
  public void everyGapIsFoundAndNotGuessed() throws Exception {
    String props = "ro.product.cpu.abilist=arm64-v8a\nro.build.version.sdk=", oplus = "ro.build.version.oplusrom=V16.0.7\n";
    assertEquals(Result.GREEN, check());
    for (RomKnow.Gap g : RomKnow.GAPS) {
      assertFalse(g.name, g.in(facts));
      assertTrue(g.toString(), g.toString().length() <= 120 && g.basis.matches("真机日志|照代码看的|公开的移植记录") && !g.toString().contains("一定能"));
      for (String[] b : RomKnow.BAD_HALS) assertFalse(b[0], g.name.startsWith(b[0]) || b[0].startsWith(g.name));
    }
    for (String id : new String[] {"gap.self", "gap.boot", "gap.none"}) assertNull(id, item(id));
    // 按哪家、按版本认的
    sys.put("system/build.prop", props + "35\n" + oplus);
    check();
    assertEquals("[" + RomKnow.GAPS[0] + "]", item("gap.self").evidence.toString());
    sys.put("system/build.prop", props + "35\nro.mi.os.version.name=OS3.0\n");
    check();
    assertNull(item("gap.self"));
    sys.put("system/build.prop", props + "36\nro.mi.os.version.name=OS3.0\n");
    check();
    assertEquals("[" + RomKnow.GAPS[1] + "]", item("gap.self").evidence.toString());
    // 谷歌自己的、认不出是哪家的安卓 16：没有碰到过的记录，不说
    for (String own : new String[] {"ro.system.build.fingerprint=google/gsi_arm64/generic:16/x/1:user/release-keys\n", "ro.system.build.fingerprint=motorola/x/y:16/x/1:user/release-keys\n"}) {
      sys.put("system/build.prop", props + "36\n" + own);
      check();
      assertEquals(own, own.contains("google"), facts.google());
      assertNull(own, item("gap.self"));
    }
    // 按接口认的：在框架、画面合成的库、矩阵里都算；名字只是开头一样的不算
    int hals = 0;
    for (RomKnow.Gap g : RomKnow.GAPS) {
      if (!g.name.startsWith("vendor.")) continue;
      hals++;
      String id = "gap." + g.col.name().toLowerCase(java.util.Locale.ROOT);
      clean();
      ext.put("framework/m.jar", jar(g.name.replace('.', '$') + "x$IThing"));
      assertEquals(Result.GREEN, check());
      assertNull(g.name, item(id));
      assertEquals(1, item("hal.refs").evidence.size());
      ext.put("framework/m.jar", jar(g.name.replace('.', '$') + "$IThing"));
      // 补不了的不能写成绿、「没查到明显缺的东西」；能不能导入由最上面那一句说，这里不提
      boolean none = g.col == RomKnow.Col.NONE;
      assertEquals(g.name, none ? Result.YELLOW : Result.GREEN, check());
      if (none) {
        assertEquals("有 1 样东西我们补不了，很可能开不了机", RomRules.headline(Result.YELLOW, items));
        assertFalse(item(id).text, item(id).text.contains("导入"));
      }
      assertEquals("[" + g + "]", item(id).evidence.toString());
      assertEquals(State.INFO, item("hal.refs").state);  // 上面单独说了
      assertEquals(State.HAVE, item("hal.known").state);
      ext.rm("framework");
      sys.put("system/etc/vintf/m.xml", "<compatibility-matrix level='7'><hal format='aidl'><name>" + g.name + "</name></hal></compatibility-matrix>");
      check();
      assertEquals("[" + g + "]", item(id).evidence.toString());
      for (String o : new String[] {"gap.self", "gap.boot", "gap.none"}) if (!o.equals(id)) assertNull(o, item(o));
    }
    assertEquals(4, hals);
    // 画面合成的库里只提到它：不再说「起不起得来不知道」
    clean();
    sys.put("system/bin/surfaceflinger", RomKit.elf(A64, "", "libui.so", "libmaker.so"));
    ext.put("lib64/libmaker.so", RomKit.elf(A64, "x vendor.oplus.hardware.displaycolorfeature.IDisplayColorFeature/default"));
    check();
    assertEquals(State.INFO, item("sf.hals").state);
    assertEquals(State.ADAPT, item("gap.self").state);
  }

  @Test
  public void unreadablePartsGiveNoResult() throws Exception {
    RomPackage p = RomPackage.of(parts, RomKit.guard());
    p.parts.get("system_ext").why = "是 F2FS，现在不会读";
    facts = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    facts.gather();
    items = RomRules.run(facts, RomRules.TABLE);
    assertEquals(Result.UNKNOWN, RomRules.result(items, RomRules.TABLE));
    assertEquals(State.UNSURE, item("pkg.parts").state);
  }

  @Test
  public void systemAloneGivesNoResult() throws Exception {
    parts.remove("product");
    assertEquals(Collections.singletonList("product"), expect(Result.UNKNOWN, "pkg.parts", State.UNSURE).evidence);
  }

  /** GSI：system_ext、product 是 system 里的目录，只有一个分区 */
  @Test
  public void oneSystemWithEverythingInside() throws Exception {
    parts.clear();
    parts.put("system", sys);
    sys.rm("system/system_ext").rm("system/product").rm("system_ext").rm("product");
    sys.put("system_ext", "-> /system/system_ext").put("product", "-> /system/product").mkdir("system/product");
    sys.put("system/system_ext/apex/com.android.vndk.v34.apex", RomKit.apex("com.android.vndk.v34"));
    sys.put("system/system_ext/bin/hwservicemanager", RomKit.elf(A64, ""));
    sys.put("system/system_ext/etc/init/h.rc", "service hwservicemanager /system_ext/bin/hwservicemanager\n");
    sys.put("system/system_ext/etc/vintf/manifest.xml", "<manifest><vendor-ndk><version>34</version></vendor-ndk></manifest>");
    expect(Result.GREEN, "pkg.parts", State.HAVE);
  }

  /** 安卓 13 的模拟器整套镜像：App 用它自己的 vendor，不按我们的底座来判 */
  @Test
  public void oldEmulatorUsesItsOwnVendor() throws Exception {
    sys.put("system/build.prop", "ro.build.version.sdk=33\nro.product.cpu.abilist=arm64-v8a\n");
    sys.rm("system/etc/selinux/mapping/34.0.cil").put("system/etc/selinux/mapping/33.0.cil", "(typeattributeset init_33_0 (init))");
    ext.rm("apex/com.android.vndk.v34.apex").put("apex/a.apex", RomKit.apex("com.android.vndk.v33"));
    ext.put("etc/vintf/manifest.xml", "<manifest><vendor-ndk><version>33</version></vendor-ndk></manifest>");
    assertEquals(Result.RED, check());
    vendor.put("etc/fstab.ranchu", "system /system ext4 ro wait\n").put("etc/selinux/plat_sepolicy_vers.txt", "33.0\n")
        .put("etc/selinux/plat_pub_versioned.cil", "(typeattribute init_33_0)").put("build.prop", "ro.vndk.version=33\n");
    expect(Result.GREEN, "sel.map", State.HAVE);
  }

  @Test
  public void androidVersions() throws Exception {
    String rest = "ro.product.cpu.abilist=arm64-v8a\n";
    String goog = "ro.build.version.sdk=36\nro.system.build.fingerprint=google/gsi_arm64/generic:16/x/1:user/release-keys\n" + rest;
    sys.put("system/build.prop", goog);
    expect(Result.GREEN, "pkg.android", State.HAVE);
    // 厂商的要换底座：认得出、认不出、system 里写着 Android/ 的都一样，是黄的
    sys.put("system/build.prop", goog + "ro.mi.os.version.name=OS3.0\n");
    expect(Result.YELLOW, "pkg.android", State.FIX);
    assertEquals("HyperOS", facts.maker()[0]);
    sys.put("system/build.prop", goog.replace("google/", "motorola/"));
    expect(Result.YELLOW, "pkg.android", State.FIX);
    sys.put("system/build.prop", goog.replace("google/", "Android/"));
    ext.put("etc/build.prop", "ro.system_ext.build.fingerprint=motorola/x/y:16/z/1:user/release-keys\n");
    expect(Result.YELLOW, "pkg.android", State.FIX);
    ext.rm("etc/build.prop");
    sys.put("system/build.prop", "ro.build.version.sdk=36\n" + rest);  // 没写指纹：不当成谷歌的
    expect(Result.YELLOW, "pkg.android", State.FIX);
    sys.put("system/build.prop", "ro.build.version.sdk=99\n" + rest);
    expect(Result.UNKNOWN, "pkg.android", State.UNSURE);
    sys.put("system/build.prop", rest);
    expect(Result.UNKNOWN, "pkg.android", State.UNSURE);
  }

  /** 读一步时坏了：那一步的规则写不确定，要紧的就不下结论，不会当成「没有」 */
  @Test
  public void troubleIsNeverReportedAsMissing() throws Exception {
    check();
    for (String k : new String[] {"props", "selinux", "contexts", "apex", "hwsm", "libui", "libs"}) {
      facts.trouble.clear();
      facts.trouble.put(k, "坏了");
      items = RomRules.run(facts, RomRules.TABLE);
      assertEquals(k, Result.UNKNOWN, RomRules.result(items, RomRules.TABLE));
    }
  }

  // ---- 文本的读法 ----

  @Test
  public void parsers() throws Exception {
    Map<String, String> p = new LinkedHashMap<>();
    Map<String, String> from = new LinkedHashMap<>();
    RomText.props("# c\r\na=1\r\n b ?= 2\na=3\nbad\n=x\nimport /x\n", p, "f", from);
    assertEquals("{a=3, b=2}", p.toString());  // 后面的盖掉前面的，和 init 一样
    RomText.props("ro.x=1\nb ?= 9\n", p, "f", from);
    RomText.props("ro.x=2\n", p, "g", from);
    assertEquals("{a=3, b=2, ro.x=2}", p.toString());
    assertEquals("{a=f, b=f, ro.x=g}", from.toString());

    RomText.Rc rc = new RomText.Rc();
    RomText.rc("service a /bin/a \\\n  arg\n  critical\n\non x\n  critical\nservice\n# service z\nimport /a/${b}.rc\n", "f", false, rc);
    assertEquals("[/a/${b}.rc]", rc.imports.toString());
    assertEquals(2, rc.services.size());
    assertTrue(rc.services.get(0).critical);
    assertFalse(rc.services.get(1).critical);
    assertNull(rc.services.get(0).reboot);

    Set<String> t = new TreeSet<>(), u = new TreeSet<>();
    RomText.cil(RomKit.in(RomKit.b("; (type no)\n(type a)(allow a self (file (read)))(typeattributeset b_1 (and (a c) (not (d))))(roletype x y)(type \"q)\" )")), t, u, RomKit.guard());
    assertEquals("[a]", t.toString());
    assertEquals("[a, b_1, c, d]", u.toString());

    Set<String> h = new LinkedHashSet<>();
    RomText.hals(RomKit.in(RomKit.b("\0vendor.a.hardware.b.IFoo/default\0xvendor.c.d@2.1::IBar\0vendor.a.b\0evendor$q$w$IZip\0notvendor.a.IFoo\0")), h, RomKit.guard());
    assertEquals("[vendor.a.hardware.b.IFoo, vendor.c.d@2.1::IBar, vendor.q.w.IZip]", h.toString());

    RomText.Vintf v = RomText.vintf("<?xml version='1.0'?><!DOCTYPE x [<!ENTITY a 'b'>]><manifest type=\"device\" target-level=\"7\"><hal format=\"hidl\"><name>x.y</name><name>z</name></hal></manifest>", RomKit.guard());
    assertEquals("7", v.level);
    assertFalse(v.matrix);
    assertEquals("x.y", v.hals.get(0).name);
    v = RomText.vintf("<compatibility-matrix a = b version='1' level = '8' ><hal optional=\"true\" format='aidl'\n><name>\n q </name></hal>"
        + "<hal/><a <vendor-ndk><version> 34 </version></vendor-ndk><version>9</version>", RomKit.guard());
    assertEquals("8", v.level);
    assertTrue(v.matrix && v.hals.get(0).optional);
    assertEquals("aidl q hidl", v.hals.get(0).format + " " + v.hals.get(0).name + " " + v.hals.get(1).format);
    assertEquals("[34]", v.ndk.toString());
  }

  @Test(timeout = 20000)
  public void hugeOrOddTextIsHarmless() throws Exception {
    StringBuilder b = new StringBuilder("(");
    for (int i = 0; i < 300000; i++) b.append(i % 3 == 0 ? "((" : i % 3 == 1 ? "<a " : "<!--");
    String s = b.toString();
    RomText.cil(RomKit.in(RomKit.b(s)), new HashSet<String>(), new HashSet<String>(), RomKit.guard());
    RomText.vintf(s, RomKit.guard());
    RomText.vintf(s.replace("<!--", "<b"), RomKit.guard());
    RomText.rc(s, "f", false, new RomText.Rc());
    RomText.fstab(s, new ArrayList<RomText.Mount>(), new HashSet<String>(), new LinkedHashMap<String, String>());
    RomText.hals(RomKit.in(RomKit.b(s.replace("<a ", "vendor."))), new HashSet<String>(), RomKit.guard());
    RomText.hals(RomKit.in(RomKit.b("vendor." + String.join("", Collections.nCopies(120, "a.")) + "\0")), new HashSet<String>(), RomKit.guard());
  }
}
