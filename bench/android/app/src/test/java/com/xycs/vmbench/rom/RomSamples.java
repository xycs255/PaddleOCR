package com.xycs.vmbench.rom;

import java.util.List;

/** 给 App 那边的测试（页面、后台）用的包和结果，内容都是编的 */
public final class RomSamples {
  private RomSamples() {}

  /** 能走完全程的 OTA 包，很小；结果是「没有结论」（里面几乎什么都没有） */
  public static byte[] ota() throws Exception {
    byte[] pay = new RomKit.Pay().part("system", RomKit.res("ext4.img.xz"), "xz").part("my_product", RomKit.res("erofs-lz4-big.img.xz"), "xz").done();
    return RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=PKX110\n"), "payload.bin", pay);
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
