package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/** 各家的分区布局：每种一个小包，看得出挂在哪、怎么叠，都能导入。包是编的，挂载表照各家真表的写法重写 */
public class RomLayoutTest {
  private RomRulesTest t;
  private RomPackage pkg;
  private RomReport rep;
  private String fstab;

  @Before
  public void clean() throws Exception {
    t = new RomRulesTest();
    t.clean();
    t.sys.put("system/build.prop", "ro.build.version.sdk=36\nro.build.version.release=16\nro.system.product.cpu.abilist=arm64-v8a\n");
    t.parts.put("product", part("product").put("etc/sysconfig/x.xml", "<config/>"));
    t.parts.put("odm", new RomKit.MemFs().put("etc/build.prop", "o=1\n"));
    fstab = logical("system system_ext product vendor odm", "wait,slotselect,avb,logical,first_stage_mount");
  }

  /** 各家的表都把每个分区写两行，ext4、erofs 各一行 */
  private static String logical(String names, String flags) {
    StringBuilder b = new StringBuilder();
    for (String n : names.split(" ")) for (String fs : new String[] {"erofs ro", "ext4 ro,barrier=1,discard"}) b.append(n).append(" /").append(n).append(' ').append(fs).append(' ').append(flags).append('\n');
    return b.toString();
  }

  private static RomKit.MemFs part(String n) throws Exception {
    return new RomKit.MemFs().put("etc/build.prop", "x." + n + "=1\n").put("app/A" + n + "/a.apk", "x");
  }

  private RomSlot slot() throws Exception {
    t.vendor.put("etc/fstab.qcom", fstab);
    pkg = RomPackage.of(t.parts, RomKit.guard());
    pkg.id = "";  // 线刷包没有编号、没有校验
    for (RomPackage.Part p : pkg.parts.values()) p.src = Src.of(new byte[8]);
    return again();
  }

  private RomSlot again() throws Exception {
    RomFacts f = new RomFacts(pkg, RomKit.guard(), (w, n) -> { });
    f.gather();
    List<RomReport.Item> l = RomRules.run(f, RomRules.TABLE);
    rep = RomCheck.report(f, l, RomRules.result(l, RomRules.TABLE), 1);
    return rep.slot = RomSlot.of(f, rep);
  }

  /** 能导入，写成文件再读回来一样，清单也一样，vinit 认得每一行 */
  private RomSlot good() throws Exception {
    RomSlot s = slot();
    assertNull(s.why, s.why);
    assertTrue(rep.conclusion(), rep.canImport());
    RomSlot r = RomSlot.parse(s.text());
    assertNotNull(s.text(), r);
    assertEquals(s.text(), r.text());
    for (int k = 0; k < 4; k++) assertEquals(s.plan(k > 1, k % 2 > 0), r.plan(k > 1, k % 2 > 0));
    // 每一块盘都有去处：清单没提到的，main() 会挂到根目录下同名的地方，没有那个目录就停机
    for (String n : s.names())
      if (!n.matches("system|system_ext|product")) assertTrue(n, s.plan(true).contains("\npart " + n + " ") || s.plan(true).contains("\ndisk " + n + " "));
    return s;
  }

  /** 清单里和挂载有关的那几行 */
  private static List<String> mounts(RomSlot s) {
    List<String> l = new ArrayList<>();
    for (String x : s.plan(true, true).split("\n")) if (x.matches("(disk|empty|bind|part|link|overlay) .*")) l.add(x);
    return l;
  }

  private String item(String id) {
    for (RomReport.Item i : rep.items) if (i.id.equals(id)) return i.state + " " + i.text + " " + i.evidence;
    return "没有这一条";
  }

  // ---- 小米：mi_ext 先挂到 /mnt/vendor，绑到 /mi_ext，再把里面的东西叠到 product、system_ext、system 上 ----

  private static final String MI = "mi_ext /mnt/vendor/mi_ext erofs ro wait,slotselect,avb=vbmeta,logical,first_stage_mount,nofail\n"
      + "mi_ext /mnt/vendor/mi_ext ext4 ro,barrier=1,discard wait,slotselect,avb=vbmeta,logical,first_stage_mount,nofail\n"
      + "/mnt/vendor/mi_ext /mi_ext erofs ro,bind wait,nofail\n/mnt/vendor/mi_ext /mi_ext none ro,bind wait,nofail\n"
      + "overlay /product/app overlay ro,lowerdir=/mnt/vendor/mi_ext/product/app/:/product/app check,nofail\n"
      + "overlay /product/overlay overlay ro,lowerdir=/mnt/vendor/mi_ext/product/overlay/:/product/overlay check,nofail\n"
      + "overlay /system_ext/etc/permissions overlay ro,lowerdir=/mnt/vendor/mi_ext/system_ext/etc/permissions/:/system_ext/etc/permissions check,nofail\n"
      + "overlay /system/app overlay ro,lowerdir=/mnt/vendor/mi_ext/system/app/:/product/pangu/system/app/:/system/app check,nofail\n"
      + "overlay /system/framework overlay ro,lowerdir=/product/pangu/system/framework/:/system/framework check,nofail\n";

  private void xiaomi() throws Exception {
    t.sys.mkdir("mi_ext");
    t.parts.put("mi_ext", new RomKit.MemFs().put("etc/build.prop", "ro.mi.os.version.name=OS2.0\n").put("product/app/M/m.apk", "x").put("system/app/E/e.apk", "x"));
    fstab += MI;
  }

  @Test
  public void xiaomi16() throws Exception {
    xiaomi();
    RomSlot s = good();
    assertFalse(s.oplus());
    assertEquals(Arrays.asList("system", "system_ext", "product", "mi_ext"), s.names());
    assertEquals(Arrays.asList("part mi_ext /mnt/vendor/mi_ext may", "link /mnt/vendor/mi_ext /mi_ext",
        "overlay /product/app /mnt/vendor/mi_ext/product/app:/product/app", "overlay /product/overlay /mnt/vendor/mi_ext/product/overlay:/product/overlay",
        "overlay /system_ext/etc/permissions /mnt/vendor/mi_ext/system_ext/etc/permissions:/system_ext/etc/permissions",
        "overlay /system/app /mnt/vendor/mi_ext/system/app:/product/pangu/system/app:/system/app", "overlay /system/framework /product/pangu/system/framework:/system/framework"), mounts(s));
    assertTrue(s.plan(true).startsWith("vmrom 1\nlayout standard\npart mi_ext "));
    assertTrue(s.all("unmounted").toString(), s.all("unmounted").isEmpty());
    // 照实说没在手机上试过，别把魅族的话搬过来
    assertTrue(rep.conclusion(), rep.conclusion().contains("带着 mi_ext 的布局还没在手机上试过，不保证能到桌面。") && !rep.conclusion().contains("魅族"));
    assertTrue(s.note(), s.note().contains("另外挂上 mi_ext（这种布局没在手机上试过）"));
    // 每块盘都有来由
    boolean said = false;
    for (RomFix x : s.fixes(true, true)) said |= x.toString().contains("mi_ext");
    assertTrue(said);
  }

  /** 表里写着 nofail：包里没带、读不了都不要紧，只叠剩下的。读不了的写出来 */
  @Test
  public void xiaomiWithoutMiExt() throws Exception {
    xiaomi();
    List<String> rest = Arrays.asList("overlay /system/app /product/pangu/system/app:/system/app", "overlay /system/framework /product/pangu/system/framework:/system/framework");
    t.parts.remove("mi_ext");
    RomSlot s = good();
    assertEquals(rest, mounts(s));
    assertTrue(item("pkg.parts"), item("pkg.parts").startsWith("ADAPT"));
    t.parts.put("mi_ext", part("mi_ext"));
    slot();
    pkg.parts.get("mi_ext").fs = null;
    pkg.parts.get("mi_ext").why = "文件不完整";
    s = again();
    assertNull(s.why, s.why);
    assertEquals(rest, mounts(s));
    assertEquals(Arrays.asList("system", "system_ext", "product"), s.names());
    assertTrue(item("pkg.odd"), item("pkg.odd").contains("mi_ext：文件不完整"));
    // 官方包里占着名字、没有内容的
    pkg.parts.get("mi_ext").size = 0;
    pkg.parts.get("mi_ext").why = null;
    s = again();
    assertNull(s.why, s.why);
    assertEquals(rest, mounts(s));
  }

  /** 有的机型同一处写两次（第二次只有 product 那一份）：照写的先后都叠，后一次在上面 */
  @Test
  public void xiaomiThatRepeatsATarget() throws Exception {
    xiaomi();
    fstab += "overlay /system/app overlay ro,lowerdir=/product/pangu/system/app/:/system/app check,nofail\n" + "overlay /system/app overlay ro,lowerdir=/product/pangu/system/app/:/system/app check,nofail\n";
    List<String> l = mounts(good());
    assertEquals("overlay /system/app /product/pangu/system/app:/system/app", l.get(l.size() - 1));
    assertEquals(8, l.size());  // 一模一样的只叠一次
  }

  /** 只写了要非挂不可的：挂不上就该停，不能少一块开进去 */
  @Test
  public void mustIsKept() throws Exception {
    xiaomi();
    fstab = fstab.replace(",nofail", "");
    assertEquals("part mi_ext /mnt/vendor/mi_ext must", mounts(good()).get(0));
  }

  /** system 里没有给它留目录：绑不过去的写出来，别的照做 */
  @Test
  public void xiaomiWithoutTheRootDir() throws Exception {
    xiaomi();
    t.sys.rm("mi_ext");
    RomSlot s = good();
    assertFalse(mounts(s).toString(), mounts(s).toString().contains("link "));
    assertEquals("part mi_ext /mnt/vendor/mi_ext may", mounts(s).get(0));
    assertEquals(Arrays.asList("/mi_ext"), s.all("unmounted"));
  }

  // ---- 三星：prism、optics 是运营商和地区的东西 ----

  @Test
  public void samsung() throws Exception {
    t.sys.mkdir("prism").mkdir("optics").mkdir("carrier");
    t.parts.put("prism", part("prism"));
    t.parts.put("optics", part("optics"));
    fstab += "/dev/block/by-name/prism /prism ext4 ro,barrier=1 wait,avb=vbmeta_samsung,nofail,first_stage_mount\n"
        + "/dev/block/by-name/optics /optics ext4 ro,barrier=1 wait,avb=vbmeta_samsung,nofail,first_stage_mount\n/dev/block/by-name/carrier /carrier ext4 nosuid,nodev defaults,nofail,check\n";
    RomSlot s = good();
    assertEquals(Arrays.asList("system", "system_ext", "product", "optics", "prism"), s.names());
    assertEquals(Arrays.asList("part optics /optics may", "part prism /prism may"), mounts(s));
    assertEquals(Arrays.asList("/carrier"), s.all("unmounted"));
    // 有的机型表里没提，system 里却留着目录
    fstab = logical("system product vendor odm", "wait,logical,first_stage_mount");
    assertEquals(Arrays.asList("part optics /optics may", "part prism /prism may"), mounts(good()));
    // 没带它们的
    t.parts.remove("prism");
    t.parts.remove("optics");
    assertTrue(mounts(good()).isEmpty());
    assertTrue(item("pkg.parts"), item("pkg.parts").startsWith("ADAPT"));
  }

  // ---- 没有单独的 system_ext、product：在 system 里面 ----

  @Test
  public void oneOfTheThreeIsInsideSystem() throws Exception {
    t.parts.remove("system_ext");
    t.sys.rm("system/system_ext").rm("system_ext").put("system_ext", "-> /system/system_ext").put("system/system_ext/app/x", "x").put("system/system_ext/bin/hwservicemanager", RomKit.elf(183, ""));
    fstab = logical("system product vendor", "wait,logical") + "overlay /system_ext/app overlay ro,lowerdir=/product/more:/system/system_ext/app:/system_ext/app wait\n"
        + "overlay /product/app overlay ro,lowerdir=/system_ext/app:/system/product/app wait\n";
    RomSlot s = good();
    assertEquals(Arrays.asList("system", "product"), s.names());
    // vinit 不走链接，要写真的地方
    assertEquals(Arrays.asList("overlay /system/system_ext/app /product/more:/system/system_ext/app", "overlay /product/app /system/system_ext/app:/product/app"), mounts(s));
  }

  /** 第三方的包常常只有 system，或者不带 vendor：没有挂载表，按平常的办法挂 */
  @Test
  public void onlyWhatTheyGive() throws Exception {
    fstab = "";
    t.parts.remove("vendor");
    assertTrue(mounts(good()).isEmpty());
    xiaomi();
    t.parts.remove("vendor");
    assertEquals(Arrays.asList("part mi_ext /mi_ext may"), mounts(good()));  // 根目录下留着它的目录
    clean();
    t.parts.remove("vendor");
    t.parts.remove("system_ext");
    t.parts.remove("product");
    t.sys.rm("system/system_ext").rm("system_ext").put("system_ext", "-> /system/system_ext").put("system/system_ext/etc/x", "x");
    t.sys.rm("system/product").rm("product").put("product", "-> /system/product").put("system/product/etc/build.prop", "x=1\n");
    RomSlot s = good();
    assertEquals(Arrays.asList("system"), s.names());
    assertTrue(item("pkg.parts"), item("pkg.parts").startsWith("HAVE"));
  }

  // ---- 传音、vivo、荣耀这些，还有没见过名字的：看表和根目录 ----

  @Test
  public void partsWeHaveNames() throws Exception {
    t.sys.mkdir("tr_product").mkdir("tr_region").mkdir("cust");
    for (String n : "tr_product tr_region cust".split(" ")) t.parts.put(n, part(n));
    fstab += "tr_product /tr_product ext4 ro wait,logical,first_stage_mount\ntr_region /tr_region ext4 ro wait,logical,first_stage_mount,nofail\n"
        + "overlay /product/app overlay ro,lowerdir=/tr_product/app:/product/app wait\n/dev/block/by-name/cust /cust ext4 ro wait,nofail\n";
    assertEquals(Arrays.asList("part cust /cust may", "part tr_product /tr_product must", "part tr_region /tr_region may", "overlay /product/app /tr_product/app:/product/app"), mounts(good()));
  }

  @Test
  public void partsWeHaveNeverSeen() throws Exception {
    // 表里写着挂到根目录下；从它那里叠到 product；没写、但根目录下留着同名的空目录
    t.sys.mkdir("vgc").mkdir("odd").put("full/x", "x");
    for (String n : "vgc feeds odd full chips lost preas".split(" ")) t.parts.put(n, part(n));
    fstab += "vgc /vgc erofs ro wait,logical,nofail\nfeeds /mnt/vendor/feeds erofs ro wait,logical,nofail\noverlay /product/priv-app overlay ro,lowerdir=/mnt/vendor/feeds/a:/product/priv-app wait\n"
        + "chips /vendor/chips erofs ro wait,logical\npreas /system/preas erofs ro wait,logical\n";
    RomSlot s = good();
    assertEquals(Arrays.asList("system", "system_ext", "product", "feeds", "odd", "preas", "vgc"), s.names());
    assertEquals(Arrays.asList("part feeds /mnt/vendor/feeds may", "part odd /odd may", "part preas /system/preas must", "part vgc /vgc may", "overlay /product/priv-app /mnt/vendor/feeds/a:/product/priv-app"), mounts(s));
    // 别的写出来：挂给芯片那边的、哪里都没提的、同名的目录里有东西的
    for (String n : "chips full lost".split(" ")) assertTrue(n + item("pkg.odd"), item("pkg.odd").contains(n + "（1 MB）：挂载表和系统里都没写它放在哪"));
    assertEquals(RomReport.Result.YELLOW, rep.result);
    // 里面的东西和认识的分区一样查
    t.parts.put("vgc", part("vgc").put("etc/init/v.rc", "service v /vgc/bin/v\n  critical\n"));
    good();
    assertTrue(item("init.critical"), item("init.critical").contains("/vgc/etc/init/v.rc"));
  }

  /** 名字起得和系统自己的目录、我们自己的盘一样的：不挂，盖住就开不了机 */
  @Test
  public void namesThatWouldCoverSomething() throws Exception {
    for (String n : "data etc dev mnt apex parts vndksrc".split(" ")) {
      t.sys.mkdir(n);
      t.parts.put(n, part(n));
      fstab += n + " /" + n + " erofs ro wait\n";
    }
    RomSlot s = good();
    assertEquals(Arrays.asList("system", "system_ext", "product"), s.names());
    assertTrue(mounts(s).isEmpty());
    t.sys.mkdir("vgc");
    t.parts.put("vgc", part("vgc"));
    fstab += "vgc /data erofs ro wait\n";  // 名字没事，要去的地方不行
    assertFalse(mounts(good()).toString().contains("/data"));
  }

  /** 摩托罗拉、索尼、联想这些：系统这边还是那三个，多出来的是它们自己存东西的小分区 */
  @Test
  public void plainLayouts() throws Exception {
    fstab += "/dev/block/bootdevice/by-name/persist /mnt/vendor/persist ext4 nosuid wait\n/dev/block/by-name/prodpersist /mnt/product/persist ext4 nosuid wait,nofail\n"
        + "/dev/block/by-name/init_boot /init_boot emmc defaults slotselect,first_stage_mount\n/dev/block/by-name/vendor_boot /vendor_boot emmc defaults slotselect\n/dev/block/by-name/dtbo /dtbo emmc defaults slotselect\n";
    RomSlot s = good();
    assertTrue(mounts(s).isEmpty());
    assertEquals(Arrays.asList("/mnt/product/persist"), s.all("unmounted"));  // 固件那三行不是目录，不提
    assertTrue(rep.conclusion(), rep.conclusion().contains("魅族 22"));
  }

  // ---- 坏的、故意写坏的 ----

  /** 镜像截断了的：system 这几个说清楚哪个坏了，不导入 */
  @Test
  public void brokenImages() throws Exception {
    byte[] img = RomSamples.image("product");
    for (int cut : new int[] {0, 1024, 4096}) {
      byte[] b = RomKit.zip(true, "system.img", RomSamples.image("system"), "system_ext.img", RomSamples.image("system_ext"), "product.img", Arrays.copyOf(img, cut));
      RomSlot s = null;
      try {
        pkg = RomKit.open(b, "x.zip");
        s = again();
      } catch (RomException e) {
        assertTrue(e.getMessage(), e.getMessage().length() > 5);
      }
      if (s != null) assertTrue(cut + " " + s.why, cut == 4096 ? s.why.equals("分区 product 的镜像不完整，请重新下载") : cut == 0 || s.why.startsWith("分区 product 读不出来："));
    }
  }

  /** 挂载表有几万行、一行叠几百层、路径越过根目录：不卡、不写出越界的路径，别的照做 */
  @Test(timeout = 20000)
  public void hostileTables() throws Exception {
    xiaomi();
    List<String> want = mounts(good());
    StringBuilder b = new StringBuilder(fstab);
    b.append("overlay /product/../../data overlay lowerdir=/mnt/vendor/mi_ext/a:/product/a wait\noverlay /product/b overlay lowerdir=/mnt/vendor/mi_ext/../../../vendor/etc:/product/b wait\n"
        + "/mnt/vendor/mi_ext/../../../proc /mi_ext none bind wait\n/mnt/vendor/mi_ext /data none bind wait\nmi_ext /mnt/vendor/../../dev erofs ro wait\n");
    b.append("overlay /product/c overlay lowerdir=/mnt/vendor/mi_ext/0");
    for (int i = 1; i < 300; i++) b.append(":/mnt/vendor/mi_ext/").append(i);
    b.append(" wait\n");
    for (int i = 0; i < 30000; i++) b.append("x").append(i).append(" /y").append(i).append(" ext4 ro wait\n");
    fstab = b.toString();
    List<String> l = mounts(good());
    assertEquals(want, l);
  }

  /** ROM 文件被改过：不合规矩的不放进清单，盘换到 /mnt/vendor 下面，不能让 vinit 停机 */
  @Test
  public void badPlacesAreLeftOut() throws Exception {
    xiaomi();
    String s = good().text(), at = "part-at mi_ext /mnt/vendor/mi_ext may\n";
    assertTrue(s, s.contains(at));
    for (String bad : new String[] {"/data", "/", "/system", "/product", "/mnt/vendor", "/mnt/vendor/..", "/mnt/vendor/a/b", "/vendor/x", "/product/../dev", "/mi_ext/", "mi_ext", "/a b", "/a\\b", "/" + "a".repeat(41)}) {
      RomSlot r = RomSlot.parse(s.replace(at, "part-at mi_ext " + bad + " may\n"));
      assertEquals(bad, "part mi_ext /mnt/vendor/mi_ext may", mounts(r).get(0));
    }
    assertEquals("part mi_ext /mnt/vendor/mi_ext may", mounts(RomSlot.parse(s.replace(at, ""))).get(0));
    assertEquals("part mi_ext /mnt/vendor/mi_ext may", mounts(RomSlot.parse(s.replace(at, at.replace(" may", " maybe")))).get(0));
    String link = "link /mnt/vendor/mi_ext /mi_ext\n";
    for (String bad : new String[] {"/mnt/vendor/mi_ext /data", "/mnt/vendor/other /mi_ext", "/mnt/vendor/mi_ext/../x /mi_ext", "/vendor/etc /mi_ext", "/mnt/vendor/mi_ext /mi_ext/a", "/mnt/vendor/mi_ext"})
      assertFalse(bad, mounts(RomSlot.parse(s.replace(link, "link " + bad + "\n"))).toString().contains("link "));
    for (String bad : new String[] {"/mnt/vendor/other/a", "/mnt/vendor/mi_ext/../a", "/mi_extra/a"})
      assertFalse(bad, RomSlot.parse(s.replace("end\n", "overlay /product/z " + bad + ":/product/z\nend\n")).plan(true).contains("/product/z"));
    assertNull(RomSlot.parse(s.replace("part mi_ext 1048576 -", "part mi_ext 9999999999999999 -")));  // 大得写不下的
    assertNull(RomSlot.parse(s.replace("part mi_ext 1048576 -", "part mi_ext -1 -")));
  }

  /** 表里没写它自己挂哪，只有东西从它那里叠出来；写的地方没有的，来源跟着搬到我们挂的地方 */
  @Test
  public void sourcesFollowThePart() throws Exception {
    t.parts.put("odd", new RomKit.MemFs().put("app/O/o.apk", "x"));
    fstab += "overlay /product/app overlay ro,lowerdir=/odd/app:/product/app check\n";
    assertEquals(Arrays.asList("part odd /mnt/vendor/odd may", "overlay /product/app /mnt/vendor/odd/app:/product/app"), mounts(good()));
    clean();
    t.parts.put("odd", new RomKit.MemFs().put("app/O/o.apk", "x"));
    fstab += "odd /some/where erofs ro wait\noverlay /product/app overlay ro,lowerdir=/some/where/app:/product/app check\n";
    assertEquals(Arrays.asList("part odd /mnt/vendor/odd may", "overlay /product/app /mnt/vendor/odd/app:/product/app"), mounts(good()).stream().map(x -> x.replace("odd must", "odd may")).collect(java.util.stream.Collectors.toList()));
    clean();
    t.parts.put("mi_ext", part("mi_ext"));  // 根目录下没有它的目录
    fstab += "mi_ext /mi_ext erofs ro wait,nofail\n";
    assertEquals(Arrays.asList("part mi_ext /mnt/vendor/mi_ext may"), mounts(good()));
  }

  /** 可有可无的那个用不了：不用它，写出来，不拦导入 */
  @Test
  public void uselessExtraIsLeftOut() throws Exception {
    xiaomi();
    ((RomKit.MemFs) t.parts.get("mi_ext")).block = 16384;
    assertEquals(Arrays.asList("system", "system_ext", "product"), good().names());
    assertTrue(item("pkg.odd"), item("pkg.odd").contains("mi_ext：是给 16 KB 内核做的"));
    t.parts.put("mi_ext", new RomKit.MemFs() {
      @Override
      long fsBytes() {
        return 1 << 20;
      }
    }.put("product/app/M/m.apk", "x"));
    slot();
    pkg.parts.get("mi_ext").size = (1 << 20) - 1;
    RomSlot s = again();
    assertNull(s.why, s.why);
    assertFalse(s.text(), s.text().contains("part mi_ext "));
    assertTrue(item("pkg.odd"), item("pkg.odd").contains("mi_ext：镜像不完整"));
  }
}
