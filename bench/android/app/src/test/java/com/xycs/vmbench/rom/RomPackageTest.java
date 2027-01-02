package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.rom.RomException.Kind;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.junit.Test;

/** ROM 检查：认格式、从各种包里随机读分区、该拒绝的说清楚原因。包都在代码里拼 */
public class RomPackageTest {
  private static final byte[] META = RomKit.b("ota-type=AB\npre-device=PKX110\npost-build=a/b/c\n");

  /** 分区里的树和直接读镜像一样 */
  private static void same(RomPackage p, String part, byte[] img) throws Exception {
    RomPackage.Part x = p.parts.get(part);
    assertNotNull(part + " 不在 " + p.parts.keySet(), x);
    assertNull(x.why, x.why);
    assertNotNull(part, x.fs);
    assertEquals(RomKit.tree(RomFs.open(Src.of(img), new Cache(1 << 20), RomKit.guard())), RomKit.tree(x.fs));
  }

  @Test
  public void otaZipReadsOnlyWhatItNeeds() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), prod = RomKit.res("erofs-lz4.img.xz"), modem = RomKit.text(9, 100000);
    byte[] pay = new RomKit.Pay().part("system", sys, "xz", "bz", "zero", "raw").part("my_product", prod, "bz", "xz").part("modem", modem, "xz").done();
    byte[] ota = RomKit.zip(true, "META-INF/com/android/metadata", META, "payload.bin", pay, "care_map.pb", new byte[3]);
    RomPackage p = RomKit.open(ota, "x.zip");
    assertEquals("OTA 完整包（payload.bin）", p.format);
    assertEquals("PKX110", p.meta.get("pre-device"));
    assertEquals(new HashSet<>(Arrays.asList("system", "my_product", "modem")), p.parts.keySet());
    assertNull(p.parts.get("modem").fs);
    assertNull(p.parts.get("modem").why);  // 固件分区不去看，也不算读不了
    assertEquals(modem.length, p.parts.get("modem").size);
    same(p, "system", sys);
    same(p, "my_product", prod);

    PayloadBin b = new PayloadBin(Src.of(pay), new Cache(4 << 20), RomKit.guard());
    byte[] got = b.parts.get(0).bytes(sys.length - 5000, 5000);
    assertArrayEquals(Arrays.copyOfRange(sys, sys.length - 5000, sys.length), got);
    assertEquals("只解要读的那一段", 1, b.decoded);
    b.parts.get(0).bytes(sys.length - 5000, 5000);
    assertEquals("第二次用缓存", 1, b.decoded);
    same(RomKit.open(pay, "payload.bin"), "system", sys);
  }

  /** 清单里写了哪些在 super 里，就看那些；没写的老包，除了认得的固件都看一眼 */
  @Test
  public void unknownPartitionsAreLookedAt() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), prod = RomKit.res("erofs-lz4.img.xz");
    for (boolean listed : new boolean[] {true, false}) {
      RomKit.Pay k = new RomKit.Pay().part("system", sys, "xz").part("odd", prod, "xz").part("xbl", RomKit.text(3, 20000), "xz").part("dsp", prod, "xz");
      if (listed) k.manifest = RomKit.cat(k.manifest, RomKit.msg(15, RomKit.msg(1, RomKit.msg(1, RomKit.b("main")), RomKit.msg(3, RomKit.b("system")), RomKit.msg(3, RomKit.b("odd")))));
      RomPackage p = RomKit.open(k.done(), "payload.bin");
      assertEquals("erofs", p.parts.get("odd").kind);
      assertEquals("", p.parts.get("xbl").kind);
      assertEquals("", p.parts.get("dsp").kind);
      RomFacts f = new RomFacts(p, RomKit.guard(), (w, x) -> { });
      f.gather();
      assertEquals("[odd]", f.unknown.toString());
    }
  }

  @Test
  public void incrementalIsRefused() throws Exception {
    RomKit.Pay d = new RomKit.Pay();
    RomException e = RomKit.refuse(Kind.INCREMENTAL, d.part("boot", new byte[4096], "raw").raw("system", 8192, RomKit.cat(d.op(4, new byte[0], 0, 1), d.op(0, new byte[4096], 1, 1))).done(), "a.zip");
    assertTrue(e.getMessage(), e.getMessage().contains("完整包") && e.getMessage().contains("system 的 2 段里有 1 段"));
    for (int type : new int[] {2, 3, 4, 5, 9, 10}) {
      RomKit.Pay p = new RomKit.Pay();
      RomKit.refuse(Kind.INCREMENTAL, p.raw("system", 4096, p.op(type, new byte[10], 0, 1)).done(), "payload.bin");
    }
    // 老式增量包
    RomKit.refuse(Kind.INCREMENTAL, RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-build-incremental=123\n"), "system.patch.dat", new byte[1]), "a.zip");
  }

  /** ColorOS 17 的完整包写着 minor_version 9、partial_update 1，每一段却都是完整的。v153 一看到 9 就说是增量包 */
  @Test
  public void versionNumbersDoNotMakeItIncremental() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz");
    RomKit.Pay p = new RomKit.Pay();
    p.manifest = RomKit.cat(p.manifest, RomKit.num(12, 9), RomKit.num(16, 1));
    RomPackage k = RomKit.open(p.part("system", sys, "xz").done(), "payload.bin");
    assertEquals("ext4", k.parts.get("system").kind);
    assertTrue(k.format, k.partial && k.format.contains("没更新的分区不带"));
    // metadata 里带着旧版本号，但镜像是全的
    byte[] z = RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-build-incremental=123\n"), "system.img", sys);
    assertEquals("ext4", RomKit.open(z, "a.zip").parts.get("system").kind);
  }

  /** 只有别的分区要旧版本：system 照样查，那几个写明读不了 */
  @Test
  public void oneDeltaPartitionDoesNotSpoilTheRest() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz");
    RomKit.Pay p = new RomKit.Pay();
    p.part("system", sys, "xz").raw("product", 4096, p.op(4, new byte[0], 0, 1)).raw("modem", 4096, p.op(5, new byte[9], 0, 1));
    StringBuilder seen = new StringBuilder();
    RomPackage k = RomPackage.open(Src.of(p.done()), "", new Cache(1 << 20), RomKit.guard(), seen);
    assertEquals("ext4", k.parts.get("system").kind);
    assertTrue(k.parts.get("product").why.contains("增量"));
    assertEquals(null, k.parts.get("modem").why);
    assertTrue(seen.toString(), seen.toString().contains("3 个分区") && seen.toString().contains("要旧版本的 2 个 product 1/1 modem 1/1"));
  }

  /** 名字不认识的分区是增量的：看不了里面，就不能当它不存在 */
  @Test
  public void anUnknownDeltaPartitionIsNotDropped() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz");
    for (boolean listed : new boolean[] {true, false}) {
      RomKit.Pay p = new RomKit.Pay();
      p.part("system", sys, "xz").raw("odd", 4096, p.op(4, new byte[0], 0, 1)).raw("boot", 4096, p.op(4, new byte[0], 0, 1));
      if (listed) p.manifest = RomKit.cat(p.manifest, RomKit.msg(15, RomKit.msg(1, RomKit.msg(3, RomKit.b("system")), RomKit.msg(3, RomKit.b("odd")))));
      RomFacts f = new RomFacts(RomKit.open(p.done(), "payload.bin"), RomKit.guard(), (w, x) -> { });
      f.gather();
      assertEquals("[odd]", f.unknown.toString());
    }
  }

  /** 真的增量包段特别多：不能说成「段太多」。没读完也要留下看到了什么 */
  @Test
  public void aHugeIncrementalIsStillCalledIncremental() throws Exception {
    byte[] one = RomKit.msg(8, RomKit.num(1, 4), RomKit.msg(4, RomKit.num(2, 1)), RomKit.msg(6, RomKit.num(2, 1)));
    java.io.ByteArrayOutputStream ops = new java.io.ByteArrayOutputStream();
    for (int i = 0; i < 140000; i++) ops.write(one, 0, one.length);
    RomKit.refuse(Kind.INCREMENTAL, new RomKit.Pay().raw("system", 4096, ops.toByteArray()).done(), "payload.bin");
    RomKit.Pay p = new RomKit.Pay();
    StringBuilder seen = new StringBuilder();
    try {
      RomPackage.open(Src.of(p.part("system", new byte[4096], "raw").raw("product", 4096, p.op(77, new byte[9], 0, 1)).done()), "", new Cache(1 << 20), RomKit.guard(), seen);
      throw new AssertionError();
    } catch (RomException e) {
      assertEquals(Kind.UNSUPPORTED, e.kind);
    }
    assertTrue(seen.toString(), seen.toString().contains("payload：2 个分区"));
    String big = new String(new char[100000]).replace('\0', 'A');
    RomKit.refuse(Kind.BROKEN, new RomKit.Pay().raw(big, 4096, one).done(), "payload.bin");
  }

  /** super.img 旁边单独放着的分区也是包里有的：悄悄丢掉会被当成「包里没有，按空的算」 */
  @Test
  public void imagesBesideSuperAreKept() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), my = RomKit.res("erofs-lz4-big.img.xz"), sup = RomKit.superImg("system_a", sys);
    RomPackage p = RomKit.open(RomKit.zip(true, "super.img", sup, "IMAGES/my_company.img", my, "IMAGES/odd.img", my, "boot.img", new byte[9000]), "a.zip");
    // 名字不认识、又装着文件的也列出来：用不用由 RomFacts.roles 看挂载表定
    assertEquals("[my_company, odd, system]", p.parts.keySet().toString());
    assertEquals("erofs", p.parts.get("my_company").kind);
    // 旁边的那个缺了一份、坏了：不耽误系统
    byte[] half = RomKit.sparse(my, 0, my.length / 4096);
    p = RomKit.open(RomKit.zip(true, "super.img", sup, "odd.img.0", half, "odd.img.2", half), "a.zip");
    assertEquals("[system]", p.parts.keySet().toString());
    // 旁边压缩着的固件不用管；压缩着的镜像要解开看
    byte[] dull = new byte[9000];
    assertEquals("[system]", RomKit.open(mixed(sup, "super.img", dull), "a.zip").parts.keySet().toString());
    RomKit.refuse(Kind.UNPACK, mixed(sup, "super.img", my), "a.zip");
    // 认得的分区缺一份：不能当没看见
    RomKit.refuse(Kind.BROKEN, RomKit.zip(true, "system.img", sys, "product.img.0", half, "product.img.2", half), "a.zip");
  }

  /** 只有一个大镜像时，旁边装着文件的陌生镜像也要列出来；有压缩着的就整个解开再查 */
  @Test
  public void strangeImagesBesideOneSystem() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), odd = RomKit.res("erofs-lz4-big.img.xz");
    assertEquals("erofs", RomKit.open(RomKit.zip(true, "system.img", sys, "odd.img", odd, "vbmeta.img", new byte[9000]), "a.zip").parts.get("odd").kind);
    byte[] in = RomKit.zip(false, "odd.img", odd, "note.img", new byte[9000]);
    RomZip z = new RomZip(Src.of(in), RomKit.guard());
    assertEquals(false, z.entries.get("odd.img").stored());
    byte[] both = mixed(sys, "system.img", odd);
    RomKit.refuse(Kind.UNPACK, both, "a.zip");
    RomKit.refuse(Kind.UNPACK, RomKit.zip(false, "system.img", sys, "product.img", odd), "a.zip");
  }

  /** system.img 直接存着，odd.img、note.img 压缩着 */
  private static byte[] mixed(byte[] sys, String name, byte[] odd) throws Exception {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(o)) {
      java.util.zip.ZipEntry s = new java.util.zip.ZipEntry(name);
      java.util.zip.CRC32 c = new java.util.zip.CRC32();
      c.update(sys);
      s.setMethod(java.util.zip.ZipEntry.STORED);
      s.setSize(sys.length);
      s.setCrc(c.getValue());
      z.putNextEntry(s);
      z.write(sys);
      z.putNextEntry(new java.util.zip.ZipEntry("odd.img"));
      z.write(odd);
      z.putNextEntry(new java.util.zip.ZipEntry("note.img"));
      z.write(new byte[9000]);
    }
    return o.toByteArray();
  }

  /** 读说明时就失败了，也要知道包里有什么；套很多层也不会越写越长 */
  @Test
  public void whatWasSeenIsKeptAndShort() throws Exception {
    byte[] z = RomKit.zip(true, "META-INF/com/android/metadata", new byte[70000], "payload.bin", new byte[9]);
    StringBuilder seen = new StringBuilder();
    try {
      RomPackage.open(Src.of(z), "", new Cache(1 << 20), RomKit.guard(), seen);
      throw new AssertionError();
    } catch (RomException e) {
      assertTrue(seen.toString(), seen.toString().contains("zip：2 项") && seen.toString().contains("payload.bin"));
    }
    byte[] in = new byte[10];
    String pad = new String(new char[80]).replace('\0', 'n');
    for (int i = 0; i < 60; i++) in = RomKit.zip(true, pad + "1", new byte[0], pad + "2", new byte[0], "system.img", in);
    seen.setLength(0);
    try {
      RomPackage.open(Src.of(in), "", new Cache(1 << 20), RomKit.guard(), seen);
      throw new AssertionError();
    } catch (RomException e) {
      assertTrue(seen.length() < 2000);
    }
  }

  @Test
  public void damagedPayloads() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz");
    byte[] ok = new RomKit.Pay().part("system", sys, "xz").done();
    byte[] bad = ok.clone();
    bad[bad.length - 1] ^= 1;  // 在最后一段里
    PayloadBin b = new PayloadBin(Src.of(bad), new Cache(1 << 20), RomKit.guard());
    try {
      b.parts.get(0).bytes(sys.length - 10, 10);
      throw new AssertionError();
    } catch (RomException e) {
      assertEquals(Kind.BROKEN, e.kind);
      assertTrue(e.getMessage(), e.getMessage().contains("校验"));
    }
    RomKit.refuse(Kind.BROKEN, Arrays.copyOf(ok, ok.length - 1), "payload.bin");
    RomKit.refuse(Kind.BROKEN, Arrays.copyOf(ok, 60), "payload.bin");
    byte[] v3 = ok.clone();
    v3[11] = 3;
    RomKit.refuse(Kind.UNSUPPORTED, v3, "payload.bin");
    RomKit.Pay p = new RomKit.Pay();
    RomKit.refuse(Kind.UNSUPPORTED, p.raw("system", 4096, p.op(99, new byte[10], 0, 1)).done(), "payload.bin");
  }

  /** 内存上限：一段太大、清单太大、段太多的，在动手解之前就拒绝 */
  @Test
  public void oversizedPayloadsAreRefusedBeforeDecoding() throws Exception {
    RomKit.Pay p = new RomKit.Pay();
    RomKit.refuse(Kind.TOO_BIG, p.raw("system", 64 * RomKit.MB, p.op(8, new byte[10], 0, 5000)).done(), "payload.bin");
    byte[] head = Arrays.copyOf(new RomKit.Pay().done(), 64);
    ByteBuffer.wrap(head).putLong(12, 1L << 30);
    RomKit.refuse(Kind.TOO_BIG, head, "payload.bin");
    byte[] ops = new byte[2 * 140000];
    for (int i = 0; i < ops.length; i += 2) ops[i] = 8 << 3 | 2;
    RomKit.refuse(Kind.TOO_BIG, new RomKit.Pay().raw("system", 0, ops).done(), "payload.bin");
    // 稀疏的全零段可以很大，不占内存
    byte[] z = RomKit.msg(8, RomKit.num(1, 6), RomKit.msg(6, RomKit.num(1, 0), RomKit.num(2, 1 << 20)));
    PayloadBin b = new PayloadBin(Src.of(new RomKit.Pay().raw("x", 4L << 30, z).done()), new Cache(1 << 20), RomKit.guard());
    assertArrayEquals(new byte[9], b.parts.get(0).bytes((4L << 30) - 9, 9));
  }

  @Test
  public void xzDictionaryIsTrimmed() throws Exception {
    byte[] d = RomKit.text(3, 100000);
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    try (org.tukaani.xz.XZOutputStream x = new org.tukaani.xz.XZOutputStream(o, new org.tukaani.xz.LZMA2Options(0))) {
      x.write(d);
    }
    byte[] z = RomKit.dict(o.toByteArray(), 36);  // 写着要 1 GB
    try {
      RomKit.all(new org.tukaani.xz.XZInputStream(RomKit.in(z), PayloadBin.XZ_KB));
      throw new AssertionError("不改小就该超过上限");
    } catch (org.tukaani.xz.MemoryLimitException e) {
      // 对
    }
    PayloadBin.trimDict(z, d.length);
    assertArrayEquals(d, RomKit.all(new org.tukaani.xz.XZInputStream(RomKit.in(z), 2048)));
  }

  /** xz 可以分成几块、几个接在一起，每块开头都写着字典 */
  @Test
  public void everyXzBlockIsTrimmed() throws Exception {
    byte[] d = RomKit.text(3, 300000);
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    java.util.List<Integer> at = new java.util.ArrayList<>();
    for (int s = 0; s < 2; s++) {
      org.tukaani.xz.XZOutputStream x = new org.tukaani.xz.XZOutputStream(o, new org.tukaani.xz.LZMA2Options(0));
      x.flush();
      for (int i = 0; i < 3; i++) {
        at.add(o.size());
        x.write(d, (s * 3 + i) * 50000, 50000);
        x.endBlock();
      }
      x.finish();
      o.write(new byte[8 * s]);  // 末尾可以补零
    }
    byte[] z = o.toByteArray();
    for (int a : at) z = RomKit.dict(z, a, 28);
    byte[] pay;
    RomKit.Pay p = new RomKit.Pay();
    pay = p.raw("x", 303104, p.op(8, z, 0, 74)).done();
    assertArrayEquals(d, new PayloadBin(Src.of(pay), new Cache(RomKit.MB), RomKit.guard()).parts.get(0).bytes(0, d.length));
    // 目录坏了：不抛别的，第一块照样改小
    for (int i = z.length - 60; i < z.length; i++) {
      byte[] b = z.clone();
      b[i] ^= 0x55;
      PayloadBin.trimDict(b, d.length);
    }
    PayloadBin.trimDict(new byte[0], 1);
    PayloadBin.trimDict(new byte[40], 1);
  }

  /** 稀疏镜像要按展开以后的大小算 */
  @Test
  public void sparsePartitionsHaveTheirRealSize() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), prod = RomKit.res("erofs-lz4.img.xz");
    byte[] big = Arrays.copyOf(prod, 40 * RomKit.MB);
    byte[] s = RomKit.sparse(big, 0, prod.length / 4096);
    assertTrue(s.length < 2 * RomKit.MB);
    RomPackage p = RomKit.open(RomKit.zip(true, "system.img", RomKit.sparse(sys, 0, sys.length / 4096), "product.img", s, "vendor.img", RomKit.res("erofs.img.xz")), "a.zip");
    assertEquals(sys.length, p.parts.get("system").size);
    assertEquals(big.length, p.parts.get("product").size);
    same(p, "product", prod);
    RomFacts f = new RomFacts(p, RomKit.guard(), (w, x) -> { });
    assertEquals(sys.length + big.length, RomRules.bytes(f));
  }

  @Test
  public void superInEveryWrapping() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), prod = RomKit.res("erofs-lzma.img.xz");
    byte[] sup = RomKit.superImg("system_a", sys, "system_b", new byte[0], "product_a", prod);
    int blocks = sup.length / 4096;
    byte[] whole = RomKit.sparse(sup, 0, blocks);
    byte[][] all = {sup, whole, RomKit.gpt("super", RomKit.pad(sup, 512)), RomKit.zip(true, "images/super.img", sup, "images/super_empty.img", new byte[99]),
        RomKit.zip(true, "super.img", whole),
        RomKit.zip(true, "super.img.0", RomKit.sparse(sup, 0, 700), "super.img.1", RomKit.sparse(sup, 700, blocks - 700))};
    for (int i = 0; i < all.length; i++) {
      RomPackage p = RomKit.open(all[i], "");
      assertEquals("" + i, new HashSet<>(Arrays.asList("system", "product")), p.parts.keySet());
      same(p, "system", sys);
      same(p, "product", prod);
    }
    assertTrue(RomKit.open(all[5], "").format.contains("分 2 份"));
  }

  @Test
  public void slotBIsUsedWhenAIsEmpty() throws Exception {
    byte[] sys = RomKit.res("erofs.img.xz");
    same(RomKit.open(RomKit.superImg("system_a", new byte[0], "system_b", sys), ""), "system", sys);
  }

  @Test
  public void plainImages() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz");
    same(RomKit.open(sys, "随便什么名字"), "system", sys);  // 靠里面的 /system 认
    same(RomKit.open(RomKit.sparse(sys, 0, sys.length / 4096), "a.img"), "system", sys);
    RomPackage p = RomKit.open(RomKit.zip(true, "system.img", sys, "vendor.img", RomKit.res("erofs.img.xz"), "boot.img", new byte[10]), "a.zip");
    assertEquals(new HashSet<>(Arrays.asList("system", "vendor")), p.parts.keySet());
    // 名字不认识：装着文件的要列出来，不装的不管
    p = RomKit.open(RomKit.zip(true, "system.img", sys, "vendor.img", RomKit.res("erofs.img.xz"), "odd.img", RomKit.res("erofs-lz4.img.xz"),
        "odd2.img", RomKit.sparse(sys, 0, sys.length / 4096), "logo.img", new byte[9000], "dsp.img", sys), "a.zip");
    assertEquals(new HashSet<>(Arrays.asList("system", "vendor", "odd", "odd2")), p.parts.keySet());
    // 里面再套一层
    same(RomKit.open(RomKit.zip(true, "flash-all.sh", new byte[3], "image-x-1.zip", RomKit.zip(true, "system.img", sys)), "a.zip"), "system", sys);
  }

  @Test
  public void politeRefusals() throws Exception {
    byte[] x = RomKit.text(1, 9000);
    RomKit.refuse(Kind.ENCRYPTED, x, "A.OZIP");
    RomKit.refuse(Kind.ENCRYPTED, x, "a.ofp");
    RomKit.refuse(Kind.ENCRYPTED, RomKit.cat(RomKit.b("OPPOENCRYPT!"), x), "a.zip");
    byte[] ofp = x.clone();
    ofp[9000 - 0x200 + 0x10] = (byte) 0xef;
    ofp[9000 - 0x200 + 0x11] = 0x7c;
    ofp[9000 - 0x200 + 0x12] = ofp[9000 - 0x200 + 0x13] = 0;
    RomKit.refuse(Kind.ENCRYPTED, ofp, "a.bin");
    // 名字像加密包，里面是好的：照样能用
    same(RomKit.open(RomKit.zip(true, "system.img", RomKit.res("ext4.img.xz")), "a.ozip"), "system", RomKit.res("ext4.img.xz"));
    assertTrue(RomKit.refuse(Kind.UNSUPPORTED, RomKit.zip(true, "BL_1.tar.md5", x), "a.zip").getMessage().contains("AP"));
    assertTrue(RomKit.refuse(Kind.UNSUPPORTED, RomKit.cat(RomKit.b("Rar!"), x), "a.rar").getMessage().contains("解压"));
    // 压缩着的：先整个解开（RomStageTest）
    RomKit.refuse(Kind.UNPACK, RomKit.zip(true, "AP_1.tar.md5", x, "BL_1.tar.md5", x), "a.zip");
    RomKit.refuse(Kind.UNPACK, RomKit.cat(new byte[] {0x1f, (byte) 0x8b, 8, 0}, x), "a.tgz");
    RomKit.refuse(Kind.UNPACK, RomKit.zip(false, "payload.bin", x), "a.zip");
    RomKit.refuse(Kind.UNPACK, RomKit.zip(true, "system.new.dat.br", x, "system.transfer.list", x), "a.zip");
    RomKit.refuse(Kind.NOT_ROM, x, "a.txt");
    RomKit.refuse(Kind.NOT_ROM, RomKit.zip(true, "readme.txt", x), "a.zip");
    RomKit.refuse(Kind.BROKEN, Arrays.copyOf(RomKit.zip(true, "payload.bin", x), 5000), "a.zip");
  }

  /** 名字相同的两项、目录里写的大小越界、zip64 */
  @Test
  public void zipDirectory() throws Exception {
    byte[] z = RomKit.zip(true, "a", RomKit.b("hello"), "b", RomKit.b("world"));
    ByteBuffer b = ByteBuffer.wrap(z).order(ByteOrder.LITTLE_ENDIAN);
    int end = z.length - 22, dir = b.getInt(end + 16);
    // 把第一项的位置改成 zip64 的写法
    byte[] extra = RomKit.le(12).putShort((short) 1).putShort((short) 8).putLong(b.getInt(dir + 42) & 0xffffffffL).array();
    byte[] e1 = Arrays.copyOfRange(z, dir, dir + 47), rest = Arrays.copyOfRange(z, dir + 47, end);
    ByteBuffer.wrap(e1).order(ByteOrder.LITTLE_ENDIAN).putInt(42, -1).putShort(30, (short) 12);
    byte[] cd = RomKit.cat(e1, extra, rest);
    byte[] z64 = RomKit.le(56).putInt(0x06064b50).putLong(44).putInt(0).putInt(0).putInt(0).putLong(2).putLong(2).putLong(cd.length).putLong(dir).array();
    byte[] loc = RomKit.le(20).putInt(0x07064b50).putInt(0).putLong(dir + cd.length).putInt(1).array();
    byte[] eocd = Arrays.copyOfRange(z, end, z.length);
    ByteBuffer.wrap(eocd).order(ByteOrder.LITTLE_ENDIAN).putShort(10, (short) -1).putInt(12, -1).putInt(16, -1);
    RomZip r = new RomZip(Src.of(RomKit.cat(Arrays.copyOf(z, dir), cd, z64, loc, eocd)), RomKit.guard());
    assertEquals("hello", new String(r.small(r.entries.get("a"), 100)));
    assertEquals("world", new String(r.small(r.entries.get("b"), 100)));

    b.putInt(dir + 20, 1 << 30).putInt(dir + 24, 1 << 30);
    RomZip bad = new RomZip(Src.of(z), RomKit.guard());
    try {
      bad.src(bad.entries.get("a"));
      throw new AssertionError();
    } catch (RomException e) {
      assertEquals(Kind.BROKEN, e.kind);
    }
  }

  /** 各种包随便改坏几个字节：只许抛 RomException */
  @Test(timeout = 240000)
  public void brokenPackagesNeverCrash() throws Exception {
    byte[] sys = RomKit.res("ext4.img.xz"), small = Arrays.copyOf(sys, 1 << 20);
    byte[] sup = RomKit.superImg("system_a", small);
    byte[] pay = new RomKit.Pay().part("system", small, "xz", "bz").done();
    byte[][] all = {sup, pay, RomKit.zip(true, "payload.bin", pay), RomKit.sparse(sup, 0, sup.length / 4096), RomKit.gpt("super", sup)};
    // 每种包里真正有结构的那几段
    int[][] hot = {{4096, 200, 12288, 600}, {0, 3000}, {0, 60, 0, 3000}, {0, 9000}, {512, 700, RomKit.MB + 4096, 9000}};
    java.util.Random r = new java.util.Random(5);
    int bad = 0;
    for (int i = 0; i < 700; i++) {
      byte[] b = all[i % 5].clone();
      int[] h = hot[i % 5];
      for (int k = 0; k <= i % 4; k++) {
        int w = r.nextInt(h.length / 2) * 2;
        b[Math.min(b.length - 1, h[w] + r.nextInt(h[w + 1]))] = (byte) (i % 2 == 0 ? r.nextInt() : 0xff);
      }
      if (i % 5 == 2 && i % 3 == 0) b[b.length - 1 - r.nextInt(80)] = (byte) r.nextInt();
      try {
        RomPackage p = RomKit.open(b, "a.zip");
        for (RomPackage.Part x : p.parts.values()) if (x.fs != null) RomKit.tree(x.fs);
      } catch (RomException e) {
        bad++;
      }
    }
    assertTrue("" + bad, bad > 50);
  }

  @Test
  public void partNamesAreCleaned() throws Exception {
    RomPackage p = RomKit.open(new RomKit.Pay().part("a/../\nb", new byte[4096], "raw").done(), "payload.bin");
    List<String> n = new java.util.ArrayList<>(p.parts.keySet());
    assertEquals(Collections.singletonList("a?..??b"), n);
  }
}
