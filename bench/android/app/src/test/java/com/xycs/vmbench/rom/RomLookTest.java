package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 认文件：刷机包、通用系统、两样都不是 */
public class RomLookTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();

  private static final RomLook.IsSystem SYS = (n, s) -> n.substring(n.lastIndexOf('/') + 1).matches("system(-arm64)?\\.img(\\.xz)?");

  private RomLook at(String name, byte[] b) throws Exception {
    try (FileInputStream in = new FileInputStream(RomKit.file(dir.getRoot(), "x", b))) {
      return RomLook.at(in.getChannel(), name, SYS);
    }
  }

  /** 能随机读和只能从头读，认出来的要一样 */
  private void both(RomLook.Kind k, String name, byte[] b) throws Exception {
    assertEquals(name, k, at(name, b).kind);
    assertEquals(name + "（从头读）", k, RomLook.head(new ByteArrayInputStream(b), name, SYS).kind);
  }

  private static byte[] zip(String... names) throws Exception {
    Object[] kv = new Object[names.length * 2];
    for (int i = 0; i < names.length; i++) {
      kv[i * 2] = names[i];
      kv[i * 2 + 1] = RomKit.text(i, 9000);
    }
    return RomKit.zip(false, kv);
  }

  @Test public void makersPackages() throws Exception {
    both(RomLook.Kind.ROM, "a.zip", RomSamples.ota());
    both(RomLook.Kind.ROM, "a.zip", RomSamples.oplusOta());
    both(RomLook.Kind.ROM, "payload.bin", RomKit.pad(RomKit.b("CrAU\0\0\0\0"), 4096));
    both(RomLook.Kind.ROM, "线刷.zip", zip("readme.txt", "images/super.img", "images/boot.img"));
    both(RomLook.Kind.ROM, "线刷.zip", zip("super.img_sparsechunk.0"));
    both(RomLook.Kind.ROM, "旧的卡刷.zip", zip("META-INF/com/google/android/updater-script", "system.new.dat.br", "system.transfer.list"));
    both(RomLook.Kind.ROM, "pixel.zip", zip("flash-all.sh", "image-husky-ap1a.zip"));
    both(RomLook.Kind.ROM, "三星.zip", zip("AP_S928.tar.md5", "BL_S928.tar.md5"));
    both(RomLook.Kind.ROM, "AP_S928.tar.md5", RomKit.text(1, 9000));
    both(RomLook.Kind.ROM, "a.zip", RomKit.zip(false, "readme.txt", RomKit.text(1, 900), "rom/update.zip", RomSamples.ota()));
    for (String n : new String[] {"images/super.img", "a/payload.bin", "AP_S928.tar.md5", "system.new.dat.br"})
      both(RomLook.Kind.ROM, "a.tgz", RomStageTest.gz(RomStageTest.tar("a/readme", RomKit.text(1, 900), "a/" + n, RomKit.text(2, 9000), "system.transfer.list", RomKit.text(3, 9))));
    both(RomLook.Kind.ROM, "super.img.zst", RomStageTest.zst(RomKit.superImg("system_a", RomKit.res("ext4.img.xz"))));
    both(RomLook.Kind.ROM, "x.ozip", RomKit.pad(RomKit.b("OPPOENCRYPT!"), 9000));
    // 里面两样都有：是刷机包
    assertEquals(RomLook.Kind.ROM, at("a.zip", zip("system.img", "payload.bin")).kind);
  }

  @Test public void bareImages() throws Exception {
    byte[] sup = RomKit.superImg("system_a", RomKit.pad(RomKit.res("ext4.img.xz"), 4096));
    assertEquals(RomLook.Kind.ROM, at("super.img", sup).kind);
    assertEquals(RomLook.Kind.ROM, at("super.img", RomKit.sparse(RomKit.pad(sup, 4096), 0, sup.length / 4096)).kind);
    assertEquals(RomLook.Kind.ROM, at("disk.img", RomKit.gpt("super", sup)).kind);
    byte[] ext = RomKit.pad(RomKit.res("ext4.img.xz"), 4096);
    both(RomLook.Kind.SYSTEM, "system.img", ext);
    both(RomLook.Kind.SYSTEM, "system.img", RomKit.sparse(ext, 0, ext.length / 4096));
  }

  @Test public void systems() throws Exception {
    both(RomLook.Kind.SYSTEM, "gsi.zip", zip("system.img", "vbmeta.img"));
    both(RomLook.Kind.SYSTEM, "gsi.zip", zip("android/system-arm64.img.xz"));
    // 有没有用交给导入系统的那段代码说：它认得更多压缩格式，也说得清为什么不行
    both(RomLook.Kind.SYSTEM, "a.rar", RomKit.text(2, 9000));
    both(RomLook.Kind.SYSTEM, "a.7z", RomKit.pad(RomKit.b("7z\u00bc\u00af'\034"), 9000));
    assertEquals(RomLook.Kind.SYSTEM, RomLook.head(new ByteArrayInputStream(new byte[0]), "空的.img", SYS).kind);
    both(RomLook.Kind.SYSTEM, "一点点.img", new byte[3]);
  }

  @Test public void neither() throws Exception {
    RomLook l = at("相册.zip", zip("DCIM/1.jpg", "DCIM/2.jpg"));
    assertEquals(RomLook.Kind.NOTHING, l.kind);
    assertEquals(java.util.Arrays.asList("DCIM/1.jpg", "DCIM/2.jpg"), l.names);
    // 从头读、整包都看完了的也说得清；一项都没读出来的交给导入
    l = RomLook.head(new ByteArrayInputStream(zip("DCIM/1.jpg", "DCIM/2.jpg")), "相册.zip", SYS);
    assertEquals(RomLook.Kind.NOTHING, l.kind);
    assertEquals(java.util.Arrays.asList("DCIM/1.jpg", "DCIM/2.jpg"), l.names);
    assertEquals(RomLook.Kind.SYSTEM, RomLook.head(new ByteArrayInputStream(RomKit.b("PK\5\6\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0")), "空的.zip", SYS).kind);
  }

  /** 只能从头读的：不会为了认它把几个 GB 读一遍 */
  @Test public void headStopsEarly() throws Exception {
    byte[] first = RomKit.zip(false, "big.bin", new byte[8 << 20]);
    long[] n = {0};
    InputStream in = new InputStream() {
      @Override public int read() {
        return n[0] < first.length - 200 ? first[(int) n[0]++] & 255 : 0;
      }

      @Override public int read(byte[] b, int off, int len) {
        int k = 0;
        for (; k < len; k++) b[off + k] = (byte) read();
        if (n[0] >= first.length - 200) n[0] += len;
        if (n[0] > 200L << 20) throw new AssertionError("读得太多了");
        return k;
      }
    };
    assertEquals(RomLook.Kind.SYSTEM, RomLook.head(in, "big.zip", SYS).kind);
    assertTrue(n[0] < 100L << 20);
  }

  @Test public void brokenZip() throws Exception {
    byte[] b = zip("system.img", "a", "b");
    byte[] cut = java.util.Arrays.copyOf(b, b.length / 2);
    try {
      at("半截.zip", cut);
      throw new AssertionError("目录在后半截，读得出来才怪");
    } catch (RomException e) {
      assertEquals(RomLook.Kind.SYSTEM, RomLook.head(new ByteArrayInputStream(cut), "半截.zip", SYS).kind);
    }
  }

  /** 名字的意思：各家的写法 */
  @Test public void whatNamesMean() {
    for (String[] x : new String[][] {{"super.img", "SUPER super -1"}, {"super.img.0", "SUPER super 0"}, {"super.img_sparsechunk.12", "SUPER super 12"}, {"super_1.img", "SUPER super 1"}, {"images/super.img.lz4", "SUPER super -1"},
        {"super.3.abcd1234.img", "SUPER super 3"}, {"superior.img", "IMAGE superior -1"}, {"superuser.img", "IMAGE superuser -1"}, {"system.img.ext4", "IMAGE system -1"}, {"system.ext4.img", "IMAGE system -1"},
        {"system_a.img", "IMAGE system -1"}, {"vendor.erofs.img.zst", "IMAGE vendor -1"}, {"system_ext.raw.img", "IMAGE system_ext -1"}, {"my_product.img", "IMAGE my_product -1"}, {"payload.bin", "PAYLOAD  -1"},
        {"HOME_CSC_OXM.tar.md5", "HOME_CSC  -1"}, {"super_empty.img", "SIGN  -1"}, {"../../etc/passwd", "NONE  -1"}}) {
      RomName n = RomName.of(x[0]);
      assertEquals(x[0], x[1], n.kind + " " + n.part + " " + n.no);
    }
  }
}
