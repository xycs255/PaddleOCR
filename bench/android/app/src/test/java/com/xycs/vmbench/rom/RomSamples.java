package com.xycs.vmbench.rom;

import java.util.List;

/** 给 App 那边的测试（页面、后台）用的包和结果，内容都是编的 */
public final class RomSamples {
  private RomSamples() {}

  /** 能走完全程的 OTA 包，很小；结果是「没有结论」（里面几乎什么都没有），product 是坏的，所以不能导入 */
  public static byte[] ota() throws Exception {
    byte[] pay = new RomKit.Pay().part("system", RomKit.res("ext4.img.xz"), "xz").part("my_product", RomKit.res("erofs-lz4-big.img.xz"), "xz").part("product", new byte[8192], "raw").done();
    return RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=PKX110\n"), "payload.bin", pay);
  }

  /** 压着的 ext4：zst、lz4、old.lz4 */
  public static byte[] packed(String ext) throws java.io.IOException {
    return RomKit.res("ext4.img." + ext);
  }

  private static final String[] OPLUS = {"my_bigball", "my_manifest", "my_product", "product", "system", "system_ext"};

  /** 可以拿来导入的 OTA 包：分区齐、每个都有校验，镜像都很小。system 是 ext4，别的是 erofs */
  public static byte[] oplusOta() throws Exception {
    RomKit.Pay pay = new RomKit.Pay();
    for (String n : OPLUS) pay.part(n, image(n), "xz", "zero", "raw");
    return RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=PJD110\n"), "payload.bin", pay.part("modem", new byte[4096], "raw").done());
  }

  public static byte[] image(String part) throws Exception {
    return RomKit.pad(RomKit.res(part.equals("system") ? "ext4.img.xz" : "erofs-lz4-big.img.xz"), 4096);
  }

  /** 上面那个包的检查结果：黄，能导入 */
  public static RomReport oplusReport(byte[] ota) throws Exception {
    RomReport r = report(RomReport.Result.YELLOW);
    RomPackage p = RomKit.open(ota, "x.zip");
    StringBuilder b = new StringBuilder("vmrom-facts 1\n");
    for (String n : new String[] {"system", "system_ext", "product", "my_bigball", "my_manifest", "my_product"})
      b.append("part ").append(n).append(' ').append(p.parts.get(n).size).append(' ').append(RomExtract.hex(p.parts.get(n).sha)).append('\n');
    r.slot = RomSlot.parse(b.append("blank my_company\nid ").append(p.id)
        .append("\nname ColorOS / OxygenOS / realme UI 16.0.7\nmodel PJD110\nsdk 36\nresult YELLOW\nfix vndk\napexdir /system_ext/apex\nvndk none\nneed-vndk 34\nneed-vendor-ndk 34\nend\n").toString());
    return r;
  }

  private static final java.util.Map<String, byte[]> PARTS = new java.util.TreeMap<>();

  /** 真的能查出「可以导入」的四个分区，是 ext4，标准布局。只做一次：里面的 zip 带着时间，每次做的不一样 */
  public static synchronized byte[] part(String n) throws Exception {
    if (PARTS.isEmpty()) {
      RomRulesTest t = new RomRulesTest();
      t.clean();
      for (String p : new String[] {"system", "system_ext", "product", "vendor"}) PARTS.put(p, ((RomKit.MemFs) t.parts.get(p)).ext4());
    }
    return PARTS.get(n);
  }

  /** 装着它们的 super */
  public static byte[] superImage() throws Exception {
    return RomKit.superImg("system_a", part("system"), "system_ext_a", part("system_ext"), "product_a", part("product"), "vendor_a", part("vendor"));
  }

  /** 小米那种线刷包：.tgz，里面是稀疏的 super */
  public static byte[] flashTgz() throws Exception {
    byte[] s = superImage();
    return RomStageTest.gz(RomStageTest.tar("x_images/flash_all.sh", RomKit.text(1, 900), "x_images/images/super.img", RomKit.sparse(s, 0, s.length / 4096)));
  }

  /** 只有 system 的一个镜像，外面压了一层 */
  public static byte[] gzSystem() throws Exception {
    return RomStageTest.gz(part("system"));
  }

  /** 解压过的文件夹：super 分成几份 */
  public static java.util.Map<String, byte[]> flashFolder() throws Exception {
    byte[] s = superImage();
    int n = s.length / 4096, k = n / 3;
    java.util.Map<String, byte[]> m = new java.util.LinkedHashMap<>();
    m.put("flash_all.sh", RomKit.text(1, 900));
    m.put("super.img_sparsechunk.1", RomKit.sparse(s, k, k));
    m.put("super.img_sparsechunk.0", RomKit.sparse(s, 0, k));
    m.put("super.img_sparsechunk.2", RomKit.sparse(s, 2 * k, n - 2 * k));
    return m;
  }

  /** 一份直接能查的线刷包：super 原样放在 zip 里 */
  public static byte[] flashZip() throws Exception {
    return RomKit.zip(true, "images/super.img", superImage());
  }

  /** 标准布局的包（系统这边只有三个分区），另外带一个手机芯片那边的 */
  public static byte[] standardOta() throws Exception {
    RomKit.Pay pay = new RomKit.Pay();
    for (String n : new String[] {"product", "system", "system_ext"}) pay.part(n, image(n), "xz", "zero", "raw");
    return RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=X22\n"), "payload.bin", pay.part("modem", new byte[4096], "raw").done());
  }

  /** 上面那个包的检查结果：黄，能导入 */
  public static RomReport standardReport(byte[] ota) throws Exception {
    RomReport r = report(RomReport.Result.YELLOW);
    RomPackage p = RomKit.open(ota, "x.zip");
    StringBuilder b = new StringBuilder("vmrom-facts 1\n");
    for (String n : new String[] {"system", "system_ext", "product"})
      b.append("part ").append(n).append(' ').append(p.parts.get(n).size).append(' ').append(RomExtract.hex(p.parts.get(n).sha)).append('\n');
    r.slot = RomSlot.parse(b.append("id ").append(p.id)
        .append("\nname X OS 12\nmodel X 22\nsdk 36\nresult YELLOW\nfix vndk\nsysconfig /product/etc/sysconfig\napexdir /system_ext/apex\nvndk none\nneed-vndk 34\nneed-vendor-ndk 34\nend\n").toString());
    return r;
  }

  /** 查完能不能导入由它说；why 是 null 就是能 */
  public static RomReport refused(RomReport r, String why) throws Exception {
    java.lang.reflect.Constructor<RomSlot> c = RomSlot.class.getDeclaredConstructor(String.class);
    c.setAccessible(true);
    r.slot = c.newInstance(why);
    if (why == null) r.slot.blank.add("my_company");  // 一加的布局
    return r;
  }

  /** 真的过一遍规则：GREEN、YELLOW、RED、UNKNOWN */
  public static RomReport report(RomReport.Result want) throws Exception {
    RomRulesTest t = new RomRulesTest();
    t.clean();
    t.sys.put("system/build.prop", "ro.build.version.sdk=34\nro.build.version.release=14\nro.system.product.cpu.abilist=arm64-v8a\n"
        + "ro.build.version.oplusrom=V14.0.0\nro.sf.lcd_density=480\nro.product.system.model=PJD110\n");
    t.parts.put("product", new RomKit.MemFs().put("etc/build.prop", "ro.product.product.model=PJD110\nro.product.product.brand=OnePlus\n"));
    t.parts.put("my_product", new RomKit.MemFs().put("etc/build.prop", "ro.oplus.x=1\n"));
    t.vendor.put("etc/fstab.qcom", "system /system erofs ro wait,logical\noverlay /my_product overlay lowerdir=/my_product 0 0\n");
    if (want != RomReport.Result.GREEN) {
      t.ext.rm("apex/com.android.vndk.v34.apex");
      t.sys.put("system/etc/init/maker.rc", "service maker_guard /system/bin/maker_guard\n  critical\non boot\n  write /proc/maker/one 1\n"
          + "service maker_push /system/bin/maker_push\n");
      StringBuilder d = new StringBuilder("dex\n035\0");
      for (int i = 0; i < 30; i++) d.append("vendor.oplus.hardware.thing").append(i).append(".IThing\0");
      t.sys.put("system/framework/framework.jar", RomKit.zip(false, "classes.dex", RomKit.b(d.toString())));
    }
    if (want == RomReport.Result.RED) t.sys.rm("system/etc/selinux/mapping/34.0.cil");
    if (want == RomReport.Result.UNKNOWN) {  // 一个读不出来，一个不认识
      t.sys.put("system/lib64/libui.so", new byte[100]);
      t.parts.put("odd", new RomKit.MemFs());
    }
    RomPackage p = RomPackage.of(t.parts, RomKit.guard());
    p.format = "OTA 完整包（payload.bin）";
    p.parts.put("modem", new RomPackage.Part("modem", 300L << 20));
    p.parts.put("boot", new RomPackage.Part("boot", 192L << 20));
    RomFacts f = new RomFacts(p, RomKit.guard(), (w, n) -> { });
    f.gather();
    List<RomReport.Item> l = RomRules.run(f, RomRules.TABLE);
    RomReport r = RomCheck.report(f, l, RomRules.result(l, RomRules.TABLE), 1000);
    if (r.result != want) throw new AssertionError(r.toText());
    return r;
  }
}
