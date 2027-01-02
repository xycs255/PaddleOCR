package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.rom.RomException.Kind;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 压缩着的刷机包：每一种壳、每一种压缩、一层套一层，解出来的每个分区要一个字节不差；坏的、写着离谱大小的要停下 */
public class RomStageTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();
  private static byte[] sys, prod, ext, vend, junk;
  private final List<FileInputStream> open = new ArrayList<>();
  private File dir;
  private RomStage stage;

  @BeforeClass public static void load() throws Exception {
    sys = RomKit.res("ext4.img.xz");
    prod = RomKit.pad(RomKit.res("erofs-lz4.img.xz"), 4096);
    ext = RomKit.pad(RomKit.res("erofs.img.xz"), 4096);
    vend = RomKit.pad(RomKit.res("erofs-lz4-big.img.xz"), 4096);
    junk = RomKit.text(7, 70000);
  }

  @After public void shut() throws Exception {
    for (FileInputStream f : open) f.close();
  }

  // ---- 拼各种包 ----

  interface Pack {
    OutputStream to(OutputStream o) throws IOException;
  }

  private static byte[] pack(Pack p, byte[] d) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    try (OutputStream x = p.to(o)) {
      x.write(d);
    }
    return o.toByteArray();
  }

  static byte[] gz(byte[] d) throws IOException {
    return pack(java.util.zip.GZIPOutputStream::new, d);
  }

  static byte[] xz(byte[] d) throws IOException {
    return pack(o -> new org.tukaani.xz.XZOutputStream(o, new org.tukaani.xz.LZMA2Options(0)), d);
  }

  static byte[] bz(byte[] d) throws IOException {
    return pack(o -> new org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(o, 1), d);
  }

  static byte[] lz(byte[] d) throws IOException {
    return pack(org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream::new, d);
  }

  /** 只用原样块拼的 zstd：大的数据不用真压 */
  static byte[] zst(byte[] d) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] h = RomKit.le(6).putInt(0xfd2fb528).put((byte) 0).put((byte) (10 << 3)).array();
    o.write(h, 0, 6);
    for (int p = 0; p < d.length; p += 1 << 17) {
      int n = Math.min(1 << 17, d.length - p), v = n << 3 | (p + n == d.length ? 1 : 0);
      o.write(v);
      o.write(v >> 8);
      o.write(v >> 16);
      o.write(d, p, n);
    }
    return o.toByteArray();
  }

  static byte[] tar(Object... kv) throws IOException {
    return pack(o -> {
      org.apache.commons.compress.archivers.tar.TarArchiveOutputStream t = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(o);
      t.setLongFileMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.LONGFILE_GNU);
      for (int i = 0; i < kv.length; i += 2) {
        byte[] d = (byte[]) kv[i + 1];
        org.apache.commons.compress.archivers.tar.TarArchiveEntry e = new org.apache.commons.compress.archivers.tar.TarArchiveEntry((String) kv[i]);
        e.setSize(d.length);
        t.putArchiveEntry(e);
        t.write(d);
        t.closeArchiveEntry();
      }
      t.finish();
      return o;
    }, new byte[0]);
  }

  /** 三星的：末尾多一行校验 */
  static byte[] md5(byte[] tar) {
    return RomKit.cat(tar, RomKit.b("0123456789abcdef0123456789abcdef  AP_X.tar\n"));
  }

  private byte[] seven(Object... kv) throws IOException {
    return seven(tmp.newFile(), kv);
  }

  static byte[] seven(File f, Object... kv) throws IOException {
    try (org.apache.commons.compress.archivers.sevenz.SevenZOutputFile z = new org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(f)) {
      for (int i = 0; i < kv.length; i += 2) {
        org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry e = new org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry();
        e.setName((String) kv[i]);
        z.putArchiveEntry(e);
        z.write((byte[]) kv[i + 1]);
        z.closeArchiveEntry();
      }
    }
    return Files.readAllBytes(f.toPath());
  }

  static byte[] updateApp(Object... kv) {
    byte[] o = new byte[92];
    for (int i = 0; i < kv.length; i += 2) {
      byte[] d = (byte[]) kv[i + 1];
      java.nio.ByteBuffer h = RomKit.le(98 + 2).putInt(0xa55aaa55).putInt(100);
      h.putInt(24, d.length);
      h.position(60);
      h.put(RomKit.b((String) kv[i]));
      o = RomKit.pad(RomKit.cat(o, h.array(), d), 4);
    }
    return o;
  }

  /** 前 16 块、再后面的倒着放；中间留一段 zero、一段 erase */
  static byte[][] newDat(byte[] img) {
    int n = img.length / 4096, a = 16;
    StringBuilder l = new StringBuilder("4\n" + n + "\n0\n0\nerase 2,0," + n + "\nnew 2," + a + "," + n + "\nzero 2," + n + "," + (n + 4) + "\nnew 4,0,8,8," + a + "\n");
    return new byte[][] {RomKit.cat(Arrays.copyOfRange(img, a * 4096, img.length), Arrays.copyOf(img, a * 4096)), RomKit.b(l.toString())};
  }

  private static byte[] sup() {
    return RomKit.superImg("system_a", sys, "product_a", prod, "system_ext_a", ext, "vendor_a", vend, "vendor_dlkm_a", ext, "system_b", new byte[0]);
  }

  static byte[] chunk(byte[] img, int i, int n) {
    int b = img.length / 4096, e = (b + n - 1) / n;
    return RomKit.sparse(img, i * e, Math.min(e, b - i * e));
  }

  // ---- 解、对 ----

  private List<RomInput> in(Object... kv) throws IOException {
    File d = tmp.newFolder();
    List<RomInput> l = new ArrayList<>();
    for (int i = 0; i < kv.length; i += 2) {
      FileInputStream f = new FileInputStream(RomKit.file(d, "f" + i, (byte[]) kv[i + 1]));
      open.add(f);
      l.add(new RomInput((String) kv[i], f.getChannel()));
    }
    return l;
  }

  private RomPackage check(List<RomInput> l) throws IOException {
    return RomPackage.open(l, new Cache(4 << 20), RomKit.guard(), new StringBuilder());
  }

  private List<File> unpack(List<RomInput> l) throws IOException {
    dir = tmp.newFolder();
    long[] last = {0};
    stage = new RomStage(dir, 3, null, n -> { }, (w, d, all) -> {
      synchronized (last) {
        assertTrue(w + " " + d + "/" + all, d <= all && all > 0);
        last[0]++;
      }
    });
    List<File> r = stage.run(l);
    assertTrue(last[0] > 0);
    return r;
  }

  private RomPackage staged(List<RomInput> l) throws IOException {
    try {
      check(l);
      fail("里面压缩着，不该直接就能查");
    } catch (RomException e) {
      assertEquals(e.getMessage(), Kind.UNPACK, e.kind);
    }
    List<RomInput> got = new ArrayList<>();
    for (File f : unpack(l)) {
      FileInputStream in = new FileInputStream(f);
      open.add(in);
      got.add(new RomInput(f.getName(), in.getChannel()));
    }
    return check(got);
  }

  private static void same(String what, byte[] want, byte[] got) {
    assertEquals(what, want.length, got.length);
    assertArrayEquals(what, want, got);
  }

  private static Map<String, byte[]> want(Object... kv) {
    Map<String, byte[]> m = new TreeMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (byte[]) kv[i + 1]);
    return m;
  }

  /** {@link #all} 导入以后的记录 */
  private RomSlot slot;

  /** 留着不用的那些：正好是这几个，一字不差 */
  private void more(Object... kv) throws IOException {
    more(want(kv));
  }

  private void more(Map<String, byte[]> w) throws IOException {
    assertEquals(w.keySet(), RomStage.more(dir).keySet());
    assertEquals(new ArrayList<>(w.keySet()), slot.keptNames());
    for (Map.Entry<String, byte[]> e : w.entrySet()) same(e.getKey(), e.getValue(), Files.readAllBytes(new File(dir, "more/" + e.getKey() + ".img").toPath()));
    assertEquals(slot.text(), RomSlot.parse(slot.text()).text());
  }

  /** 先查，再照导入的做法拿出来：system 这一边的和原来的一字不差，别的在 more 里，见 {@link #more} */
  private RomPackage all(String what, Map<String, byte[]> want, Object... files) throws Exception {
    List<RomInput> l = in(files);
    RomPackage p = staged(l);
    assertEquals(what, want.keySet(), p.parts.keySet());
    for (Map.Entry<String, byte[]> e : want.entrySet()) {
      Src s = p.parts.get(e.getKey()).src;
      same(what + " " + e.getKey(), e.getValue(), s.bytes(0, (int) s.size()));
    }
    StringBuilder t = new StringBuilder("vmrom-facts 1\n");
    for (String n : want.keySet()) if (RomKnow.isSystemPart(n)) t.append("part ").append(n).append(' ').append(want.get(n).length).append(' ').append(RomExtract.hex(p.parts.get(n).sha == null ? new byte[32] : p.parts.get(n).sha)).append('\n');
    slot = RomSlot.parse(t + "id " + p.id + "\nend\n");
    slot.spare(p, stage);
    List<RomInput> got = new ArrayList<>();
    for (File f : dir.listFiles()) if (!f.getName().endsWith(".img") == (stageKept())) {
      FileInputStream in = new FileInputStream(f);
      open.add(in);
      got.add(new RomInput(f.getName(), in.getChannel()));
    }
    new RomUnpack(2, null).run(got, slot, dir, (w, d, a) -> assertTrue(d <= a));
    StringBuilder left = new StringBuilder(), need = new StringBuilder();
    String[] names = dir.list();
    Arrays.sort(names);
    for (String n : names) if (!n.equals("more") && !n.equals("give")) left.append(n).append(' ');
    for (String n : want.keySet()) if (RomKnow.isSystemPart(n)) need.append(n).append(".img ");
    assertEquals(what, need.toString(), left.toString());
    for (RomSlot.Part x : slot.parts) {
      byte[] w = want.get(x.name);
      same(what + " " + x.name, w, Files.readAllBytes(new File(dir, x.name + ".img").toPath()));
      assertEquals(RomExtract.hex(RomExtract.sha256(w)), x.sha);
    }
    return p;
  }

  private boolean stageKept() {
    for (String n : dir.list()) if (n.endsWith(".pack")) return true;
    return false;
  }

  private RomException refuse(Kind k, List<RomInput> l) throws IOException {
    try {
      unpack(l);
    } catch (RomException e) {
      if (e.kind != k) throw e;
      return e;
    }
    fail("应该停下");
    return null;
  }

  private static Map<String, byte[]> four() {
    return want("system", sys, "product", prod, "system_ext", ext, "vendor", vend);
  }

  // ---- 每一种 ----

  /** 小米的 .tgz：一层目录，前面是脚本，super 是稀疏的；旁边的 cust 也要 */
  @Test public void xiaomiTgz() throws Exception {
    byte[] s = sup(), t = tar("houji_images_1/flash_all.bat", junk, "houji_images_1/images/boot.img", junk, "houji_images_1/images/cust.img", RomKit.sparse(vend, 0, vend.length / 4096),
        "houji_images_1/images/rescue.img", vend, "houji_images_1/images/super.img", RomKit.sparse(s, 0, s.length / 4096), "houji_images_1/images/userdata.img", sys);
    Map<String, byte[]> w = four();
    w.put("cust", vend);
    w.put("rescue", vend);  // 名字不认识的也留到检查时，用不用由那边看挂载表定
    all("tgz", w, "a.tgz", gz(t));
    more("boot", junk, "rescue", vend, "userdata", sys, "vendor", vend, "vendor_dlkm", ext);
    assertEquals("刷机包（super.img）", stage.format);
    all("tar.xz", w, "a.tar.xz", xz(t));
    all("tar.bz2", w, "a.bin", bz(t));
  }

  /** xiaomi.eu：zip 里压缩着的 super.img.0、.1……，第 10 份在第 2 份后面 */
  @Test public void chunksInADeflatedZip() throws Exception {
    byte[] s = sup();
    Object[] kv = new Object[2 * 12 + 4];
    for (int i = 0; i < 12; i++) {
      int k = (i * 5) % 12;
      kv[i * 2] = "images/super.img." + k;
      kv[i * 2 + 1] = chunk(s, k, 12);
    }
    kv[24] = "images/boot.img";
    kv[25] = junk;
    kv[26] = "windows_fastboot_first_install.bat";
    kv[27] = junk;
    RomPackage p = all("eu", four(), "a.zip", RomKit.zip(false, kv));
    assertEquals("刷机包（super.img，分 12 份）", stage.format);
    assertTrue(p.parts.get("vendor").fs != null);
  }

  /** 摩托罗拉：super.img_sparsechunk.N；不稀疏的一份接一份 */
  @Test public void otherWaysToSplit() throws Exception {
    byte[] s = sup();
    all("moto", four(), "a.zip", RomKit.zip(false, "flashfile.xml", junk, "super.img_sparsechunk.0", chunk(s, 0, 3), "super.img_sparsechunk.2", chunk(s, 2, 3), "super.img_sparsechunk.1", chunk(s, 1, 3)));
    int k = s.length / 3 / 512 * 512;
    byte[] a = Arrays.copyOf(s, k), b = Arrays.copyOfRange(s, k, 2 * k), c = Arrays.copyOfRange(s, 2 * k, s.length);
    all("raw", four(), "a.zip", RomKit.zip(true, "super.img.0", a, "super.img.1", b, "super.img.2", c));
    all("gz", four(), "a.zip", RomKit.zip(true, "super_1.img.gz", gz(a), "super_2.img.gz", gz(b), "super_3.img.gz", gz(c)));
    // 高通线刷包：每份写到哪里在 rawprogram 里，中间空着的不带
    byte[] holed = s.clone();
    int z = sparseHole(holed);
    String prog = "<?xml version=\"1.0\" ?>\n<data>\n<program SECTOR_SIZE_IN_BYTES=\"4096\" filename=\"super_1.img\" label=\"super\" start_sector=\"100\"/>\n<program SECTOR_SIZE_IN_BYTES=\"4096\" filename=\"super_2.img\" label=\"super\" start_sector=\""
        + (100 + z / 4096 + 4) + "\"/>\n</data>";
    Map<String, byte[]> w = new TreeMap<>();
    for (Map.Entry<String, Src> e : SuperImg.parts(Src.of(holed), RomKit.guard()).entrySet()) if (!e.getKey().contains("dlkm")) w.put(RomPackage.bare(e.getKey()), e.getValue().bytes(0, (int) e.getValue().size()));
    all("edl", w, "a.zip", RomKit.zip(true, "rawprogram0.xml", RomKit.b(prog), "super_1.img", Arrays.copyOf(holed, z), "super_2.img", Arrays.copyOfRange(holed, z + 16384, holed.length)));
  }

  /** 在 product 后半段里挖掉 4 块，返回从哪里开始 */
  private static int sparseHole(byte[] s) {
    int at = s.length - 40 * 4096 - ext.length - vend.length;
    at = at / 4096 * 4096;
    Arrays.fill(s, at, at + 16384, (byte) 0);
    return at;
  }

  /** OPLUS 线刷包：同一个编号有几个地区的版本，照 super_map.csv 的第一行配 */
  @Test public void regionVariants() throws Exception {
    byte[] s = sup(), other = RomKit.superImg("system_a", vend);
    String csv = "id,name,super0,super1\n1,CN,super.0.aaaa.img,super.1.bbbb.img\n2,EU,super.0.cccc.img,super.1.dddd.img\n";
    all("map", four(), "a.zip", RomKit.zip(false, "IMAGES/super.0.cccc.img", chunk(other, 0, 2), "IMAGES/super.0.aaaa.img", chunk(s, 0, 2), "IMAGES/super.1.dddd.img", chunk(other, 1, 2),
        "IMAGES/super.1.bbbb.img", chunk(s, 1, 2), "META/super_map.csv", RomKit.b(csv)));
  }

  @Test public void oneCompressedSuper() throws Exception {
    byte[] s = sup(), p = RomKit.sparse(s, 0, s.length / 4096);
    all("模拟器镜像", four(), "x.zip", RomKit.zip(false, "arm64-v8a/system.img", RomKit.gpt("super", RomKit.pad(s, 512)), "arm64-v8a/ramdisk.img", junk));
    all("super.img.gz", four(), "super.img.gz", gz(s));
    assertEquals("super 镜像", stage.format);
    all("super.zst", four(), "super.zst", zst(p));
    all("super.img.lz4 在 zip 里", four(), "x.zip", RomKit.zip(true, "META-INF/com/google/android/update-binary", junk, "super.img.lz4", lz(p)));
    all("整块磁盘", four(), "disk.img.xz", xz(RomKit.gpt("super", RomKit.pad(s, 512))));
    all("7z", four(), "a.7z", seven("images/super.img", p, "images/boot.img", junk));
    all("zip 里的 7z", four(), "a.zip", RomKit.zip(false, "rom/firmware.7z", seven("super.img", p)));
  }

  /** Pixel 的工厂包：外面 zip，里面 image-….zip，再里面一个分区一个镜像，压缩着 */
  @Test public void pixelFactory() throws Exception {
    byte[] in = RomKit.zip(false, "android-info.txt", junk, "boot.img", junk, "system.img", sys, "product.img", prod, "system_ext.img", ext, "vendor.img", vend, "vendor_dlkm.img", ext,
        "system_other.img", sys, "super_empty.img", junk);
    all("stored", four(), "a.zip", RomKit.zip(true, "x-ap1a/bootloader-x-1.img", junk, "x-ap1a/flash-all.sh", junk, "x-ap1a/image-x-ap1a.zip", in, "x-ap1a/radio-x.img", junk));
    more("boot", junk, "bootloader_x_1", junk, "radio_x", junk, "system_other", sys, "vendor", vend, "vendor_dlkm", ext);
    all("deflated", four(), "a.zip", RomKit.zip(false, "x-ap1a/image-x-ap1a.zip", in, "x-ap1a/flash-all.sh", junk));
    assertEquals("刷机包（一个分区一个镜像）", stage.format);
  }

  /** 老式卡刷包：new.dat 直接放、brotli 压着；大小按动态分区的清单 */
  @Test public void newDat() throws Exception {
    byte[][] s = newDat(sys), p = newDat(prod), e = newDat(ext);
    Map<String, byte[]> w = want("system", Arrays.copyOf(sys, sys.length + 16384), "product", Arrays.copyOf(prod, prod.length + 40960), "system_ext", Arrays.copyOf(ext, ext.length + 16384));
    Object[] kv = {"META-INF/com/android/metadata", RomKit.b("pre-device=abc\n"), "system.new.dat", s[0], "system.transfer.list", s[1], "system.patch.dat", new byte[0], "product.new.dat", p[0], "product.transfer.list", p[1],
        "system_ext.new.dat", e[0], "system_ext.transfer.list", e[1], "dynamic_partitions_op_list", RomKit.b("remove_all_groups\nresize product " + (prod.length + 40960) + "\n"), "boot.img", junk};
    RomPackage k = all("zip", w, "a.zip", RomKit.zip(false, kv));
    assertEquals("卡刷包（system.new.dat）", stage.format);
    assertEquals("abc", stage.meta.get("pre-device"));
    assertEquals("ext4", k.parts.get("system").kind);
    all("7z", w, "a.7z", seven(kv));
    all("tgz", w, "a.tgz", gz(tar(kv)));
    // 整个按顺序的，brotli 的样本是提前压好的
    byte[] list = RomKit.b("1\n" + sys.length / 4096 + "\nnew 2,0," + sys.length / 4096 + "\n");
    all("br", want("system", sys), "a.zip", RomKit.zip(true, "system.new.dat.br", RomKit.res("ext4.img.br"), "system.transfer.list", list));
  }

  @Test public void newDatThatIsNotWhole() throws Exception {
    byte[][] s = newDat(sys);
    for (String bad : new String[] {"move abc 2,0,4 4 2,8,12", "bsdiff 0 10 a b 2,0,4 4 2,8,12", "stash abc 2,0,4"}) {
      RomException e = refuse(Kind.INCREMENTAL, in("a.zip", RomKit.zip(false, "system.new.dat", s[0], "system.transfer.list", RomKit.b("4\n10\n0\n0\n" + bad + "\nnew 2,0,4\n"))));
      assertTrue(e.getMessage(), e.getMessage().contains("完整包"));
      assertEquals("还没写就停", 0, dir.list().length);
    }
    refuse(Kind.INCREMENTAL, in("a.zip", RomKit.zip(false, "META-INF/com/android/metadata", RomKit.b("pre-build-incremental=1\n"), "system.new.dat", s[0], "system.transfer.list", s[1])));
    for (String bad : new String[] {"", "9\n1\n0\n0\nnew 2,0,1\n", "4\n1\n0\n0\nnew 3,0,1\n", "4\n1\n0\n0\nnew 2,5,1\n", "4\n1\n0\n0\nnew 2,0,99999999999\n", "4\n1\n0\n0\nboom 2,0,1\n", "4\n1\n0\n0\nnew 2,-1,1\n", "4\n1\n0\n0\n"})
      refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "system.new.dat", s[0], "system.transfer.list", RomKit.b(bad))));
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "system.new.dat", s[0])));
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "system.new.dat", Arrays.copyOf(s[0], s[0].length - 1), "system.transfer.list", s[1])));
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "system.new.dat", RomKit.cat(s[0], new byte[1]), "system.transfer.list", s[1])));
    refuse(Kind.TOO_BIG, in("a.zip", RomKit.zip(false, "system.new.dat", s[0], "system.transfer.list", RomKit.b("4\n1\n0\n0\nerase 2,0,999999999\nnew 2,0,1024\n"))));
  }

  /** 三星：一个 zip 里 BL、AP、CP、CSC；或者只选 AP 和 CSC */
  @Test public void samsung() throws Exception {
    byte[] s = sup(), ap = md5(tar("boot.img.lz4", lz(junk), "super.img.lz4", lz(RomKit.sparse(s, 0, s.length / 4096)), "userdata.img.lz4", lz(sys), "meta-data/fota.zip", RomKit.zip(true, "x", junk)));
    byte[] csc = md5(tar("cache.img.lz4", lz(sys), "prism.img.lz4", lz(prod), "optics.img.lz4", lz(ext), "omr.img.lz4", lz(junk)));
    Map<String, byte[]> w = four();
    all("只有 AP", w, "AP_S928.tar.md5", ap);
    w.put("prism", prod);
    w.put("optics", ext);
    all("zip", w, "a.zip", RomKit.zip(false, "BL_S928.tar.md5", md5(tar("x", junk)), "AP_S928.tar.md5", ap, "CP_S928.tar.md5", junk, "CSC_OXM.tar.md5", csc, "HOME_CSC_OXM.tar.md5", csc));
    more("boot", junk, "cache", sys, "omr", junk, "userdata", sys, "vendor", vend, "vendor_dlkm", ext);
    assertEquals("三星线刷包（AP、CSC）", stage.format);
    all("几个文件", w, "CSC_OXM.tar.md5", csc, "AP_S928.tar.md5", ap, "BL_S928.tar.md5", junk);
    RomException e = refuse(Kind.UNSUPPORTED, in("BL_S928.tar.md5", junk, "CP_S928.tar.md5", junk));
    assertTrue(e.getMessage(), e.getMessage().contains("AP"));
  }

  @Test public void updateApp() throws Exception {
    byte[] s = sup();
    byte[] u = updateApp("SHA256RSA", junk, "CRC", junk, "SUPER", RomKit.sparse(s, 0, s.length / 4096), "BOOT", junk);
    for (Map.Entry<String, RomPackage.Part> e : check(in("UPDATE.APP", u)).parts.entrySet()) assertTrue(e.getKey(), e.getValue().fs != null);
    Map<String, byte[]> w = four();
    w.put("vendor_dlkm", ext);
    all("zip", w, "a.zip", RomKit.zip(false, "dload/readme.txt", junk, "dload/UPDATE.APP", u));
    all("几段 super", four(), "UPDATE.APP", updateApp("SUPER", Arrays.copyOf(s, 2 << 20), "SUPER", Arrays.copyOfRange(s, 2 << 20, s.length)));
    byte[] cut = Arrays.copyOf(u, u.length - 80000);
    try {
      check(in("UPDATE.APP", cut));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.BROKEN, e.kind);
    }
  }

  /** 里面套着的是能直接查的包：只拿出来，不再动它 */
  @Test public void directPackagesInsideCompressedOnes() throws Exception {
    byte[] pay = new RomKit.Pay().part("system", sys, "xz").part("product", prod, "raw").part("vendor", vend, "xz").part("boot", junk, "raw").done();
    byte[] ota = RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=abc\n"), "payload.bin", pay);
    for (byte[] b : new byte[][] {gz(ota), RomKit.zip(false, "readme.txt", junk, "update.zip", ota), RomKit.zip(false, "payload.bin", pay), gz(tar("a/readme", junk, "a/ota-update.zip", ota))}) {
      RomPackage p = staged(in("a", b));
      assertEquals("[boot, product, system, vendor]", p.parts.keySet().toString());
      assertTrue(p.ota);
      assertEquals("只有它一个", 1, dir.list().length);
    }
    all("导入", want("boot", junk, "system", sys, "product", prod, "vendor", vend), "a.zip", RomKit.zip(false, "payload.bin", new RomKit.Pay().part("system", sys, "xz").part("product", prod, "raw").part("vendor", vend, "xz").part("boot", RomKit.pad(junk, 1), "raw").done()));
  }

  /** 解压过的文件夹、分卷：一起选 */
  @Test public void severalFiles() throws Exception {
    byte[] s = sup();
    RomPackage p = check(in("boot.img", junk, "flash_all.sh", junk, "super.img", RomKit.sparse(s, 0, s.length / 4096), "cust.img", prod));
    assertEquals("[cust, product, system, system_ext, vendor, vendor_dlkm]", p.parts.keySet().toString());
    byte[] z = seven("super.img", s);
    int k = z.length / 3;
    all("分卷", four(), "a.7z.002", Arrays.copyOfRange(z, k, 2 * k), "a.7z.003", Arrays.copyOfRange(z, 2 * k, z.length), "a.7z.001", Arrays.copyOf(z, k));
    assertTrue(refuse(Kind.BROKEN, in("a.7z.001", Arrays.copyOf(z, k), "a.7z.003", Arrays.copyOfRange(z, 2 * k, z.length))).getMessage().contains("缺第 2 份"));
    try {
      check(in("a.7z.001", Arrays.copyOf(z, k)));
      fail();
    } catch (RomException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("一起选"));
    }
  }

  // ---- 每一种压缩 ----

  @Test public void everyCompression() throws Exception {
    for (String x : new String[] {"zst", "lz4", "old.lz4"}) {
      byte[] z = RomKit.res("ext4.img." + x);
      assertArrayEquals(x, sys, RomKit.all(RomStage.plain(RomKit.in(z))));
      assertArrayEquals("两个接在一起 " + x, RomKit.cat(sys, sys), RomKit.all(RomStage.plain(RomKit.in(RomKit.cat(z, z)))));
      all(x, want("system", sys), "system.img." + x, z);
      int bad = 0;
      java.util.Random r = new java.util.Random(3);
      for (int i = 0; i < 60; i++) {
        byte[] b = i % 3 == 0 ? Arrays.copyOf(z, r.nextInt(z.length - 8) + 7) : z.clone();
        if (i % 3 > 0) b[4 + r.nextInt(b.length - 4)] ^= 1 << r.nextInt(8);
        try {
          assertTrue(x, !Arrays.equals(sys, RomKit.all(RomStage.plain(RomKit.in(b)))) || x.equals("old.lz4"));
          bad++;
        } catch (RomException e) {
          // 对
        }
      }
      // 老式的没有校验，也没有写总长：改坏了不一定知道
      if (!x.equals("old.lz4")) assertEquals(x + " 有校验，坏了都要知道", 0, bad);
    }
    for (Pack p : new Pack[] {java.util.zip.GZIPOutputStream::new, o -> new org.tukaani.xz.XZOutputStream(o, new org.tukaani.xz.LZMA2Options(0)), o -> new org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(o, 1)}) {
      byte[] z = pack(p, sys);
      z[z.length * 3 / 4] ^= 4;
      refuse(Kind.BROKEN, in("system.img.x", z));
      refuse(Kind.BROKEN, in("system.img.x", Arrays.copyOf(pack(p, sys), z.length * 2 / 3)));
    }
  }

  /** lz4 的两种校验各管各的：只带一种的，坏了也要知道 */
  @Test public void lz4ChecksumsAlone() throws Exception {
    byte[] whole = lz(junk), t = {0x60 | 0x10, 0x40};  // 一块一个校验，没有总的
    java.nio.ByteBuffer b = RomKit.le(7 + junk.length + junk.length / 65536 * 8 + 8 + 4);
    b.putInt(0x184d2204).put(t).put((byte) (XxHash.of32(t, 0, 2) >> 8));
    for (int p = 0; p < junk.length; p += 65536) {
      int n = Math.min(65536, junk.length - p);
      b.putInt(n | 1 << 31).put(junk, p, n).putInt(XxHash.of32(junk, p, n));
    }
    b.putInt(0);
    for (byte[] z : new byte[][] {whole, b.array()}) {
      assertArrayEquals(junk, RomKit.all(RomStage.plain(RomKit.in(z))));
      int bad = 0;
      for (int i = 0; i < 40; i++) {
        byte[] x = z.clone();
        x[20 + i * 97] ^= 1;
        try {
          RomKit.all(RomStage.plain(RomKit.in(x)));
          bad++;
        } catch (RomException e) {
          assertEquals(Kind.BROKEN, e.kind);
        }
      }
      assertEquals(0, bad);
    }
  }

  /** 稀疏镜像：几份写到了同一处、写到总大小外面 */
  @Test public void sparsePiecesThatDoNotFit() throws Exception {
    byte[] s = sup(), a = RomKit.sparse(s, 0, 600), b = RomKit.sparse(s, 500, s.length / 4096 - 500);
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "super.img.0", a, "super.img.1", b)));
    try {
      check(in("super.img.0", a, "super.img.1", b));
      fail();
    } catch (RomException e) {
      assertTrue(e.getMessage(), e.kind == Kind.BROKEN && e.getMessage().contains("重叠"));
    }
    byte[] c = RomKit.sparse(s, 0, s.length / 4096);
    java.nio.ByteBuffer.wrap(c).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(16, s.length / 4096 - 9);  // 总数改小
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "super.img", c)));
    byte[] t = tar("images/super.img", s);  // tar 没压缩，后面少了一截
    for (boolean direct : new boolean[] {true, false}) try {
      if (direct) check(in("a.tar", Arrays.copyOf(t, t.length / 2)));
      else unpack(in("a.tar", Arrays.copyOf(t, t.length / 2)));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.BROKEN, e.kind);
    }
  }

  @Test public void zstdWindowAndDictionary() throws Exception {
    byte[] z = zst(junk);
    assertArrayEquals(junk, RomKit.all(RomStage.plain(RomKit.in(z))));
    z[5] = (byte) (21 << 3);  // 窗口 2 GB
    try {
      RomKit.all(RomStage.plain(RomKit.in(z)));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.TOO_BIG, e.kind);
    }
    z = zst(junk);
    z[4] |= 1;
    try {
      RomKit.all(RomStage.plain(RomKit.in(z)));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.UNSUPPORTED, e.kind);
    }
  }

  // ---- 坏的、离谱的 ----

  @Test public void missingChunks() throws Exception {
    byte[] s = sup();
    RomException e = refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "super.img.0", chunk(s, 0, 4), "super.img.1", chunk(s, 1, 4), "super.img.3", chunk(s, 3, 4))));
    assertTrue(e.getMessage(), e.getMessage().contains("缺第 2 份"));
    refuse(Kind.BROKEN, in("a.tgz", gz(tar("super.img.1", chunk(s, 1, 4), "super.img.2", chunk(s, 2, 4)))));
  }

  /** super 旁边名字不认识的坏了：丢掉它，系统照样要。只有它一个时才说坏了 */
  @Test public void aBadStrangerDoesNotStopTheSystem() throws Exception {
    byte[] s = sup(), v = RomKit.sparse(vend, 0, vend.length / 4096), cut = Arrays.copyOf(v, v.length - 5000), sp = RomKit.sparse(s, 0, s.length / 4096);
    all("tgz", four(), "a.tgz", gz(tar("images/odd.img", cut, "images/super.img", sp)));
    all("zip", four(), "a.zip", RomKit.zip(false, "odd.img", cut, "super.img", sp));
    all("缺一份", four(), "a.zip", RomKit.zip(false, "odd.img.0", chunk(vend, 0, 3), "odd.img.2", chunk(vend, 2, 3), "super.img", sp));
    refuse(Kind.BROKEN, in("a.tgz", gz(tar("images/odd.img", cut))));
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "product.img", cut, "super.img", sp)));
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "product.img.0", chunk(vend, 0, 3), "product.img.2", chunk(vend, 2, 3), "super.img", sp)));
  }

  @Test public void damagedOnes() throws Exception {
    byte[] s = sup(), z = RomKit.zip(false, "super.img", RomKit.sparse(s, 0, s.length / 4096));
    byte[] b = z.clone();
    b[z.length / 2] ^= 1;
    refuse(Kind.BROKEN, in("a.zip", b));
    byte[] t = gz(tar("images/super.img", s));
    refuse(Kind.BROKEN, in("a.tgz", Arrays.copyOf(t, t.length / 2)));
    // 里面的 tar 不完整，外面是好的
    byte[] in = tar("images/super.img", s);
    refuse(Kind.BROKEN, in("a.tgz", gz(Arrays.copyOf(in, in.length / 2))));
    b = RomKit.sparse(s, 0, s.length / 4096);
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "super.img", Arrays.copyOf(b, b.length - 5000))));
    refuse(Kind.BROKEN, in("a.zip", RomKit.zip(false, "super.img", junk)));
    refuse(Kind.NOT_ROM, in("a.tgz", gz(tar("a", junk, "b.img", junk))));
    refuse(Kind.NOT_ROM, in("a.gz", gz(junk)));
  }

  /** 直接存在 zip 里的镜像，检查时只读几处；导入时要从头核对 */
  @Test public void storedImagesAreVerifiedWhenImporting() throws Exception {
    byte[] s = sup(), z = RomKit.zip(true, "super.img", s);
    for (boolean bad : new boolean[] {false, true}) {
      byte[] b = z.clone();
      if (bad) b[b.length - 40000] ^= 1;
      List<RomInput> l = in("a.zip", b);
      RomPackage p = check(l);
      RomSlot slot = RomSlot.parse("vmrom-facts 1\npart system " + sys.length + " " + RomExtract.hex(new byte[32]) + "\nid " + p.id + "\nend\n");
      dir = tmp.newFolder();
      try {
        new RomUnpack(1, null).run(l, slot, dir, (w, d, a) -> assertTrue(d <= a));
        assertTrue(!bad);
        assertTrue(new File(dir, "system.img").isFile());
        assertEquals("[product, system_ext, vendor, vendor_dlkm]", slot.keptNames().toString());
      } catch (RomException e) {
        assertTrue(e.getMessage(), bad && e.kind == Kind.BROKEN);
      }
    }
  }

  /** 写着展开以后有几十 GB、几个字节就要写几十 GB 的：不许先占地方，也不许写爆 */
  @Test public void hugeClaims() throws Exception {
    byte[] h = RomKit.le(28).putInt(SparseSrc.MAGIC).putShort((short) 1).putShort((short) 0).putShort((short) 28).putShort((short) 12).putInt(4096).putInt(1 << 29).putInt(1).putInt(0).array();
    byte[] f = RomKit.le(16).putShort((short) 0xcac2).putShort((short) 0).putInt(1 << 29).putInt(16).putInt(0x11111111).array();
    refuse(Kind.TOO_BIG, in("a.zip", RomKit.zip(false, "super.img", RomKit.cat(h, f))));
    java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(16, 1 << 22);
    java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4, 1 << 22);
    dir = tmp.newFolder();
    int[] asked = {0};
    try {
      new RomStage(dir, 2, null, n -> {
        if (++asked[0] > 2) throw new IOException("手机空间不够");
      }, (w, d, a) -> { }).run(in("a.zip", RomKit.zip(false, "super.img", RomKit.cat(h, f))));
      fail();
    } catch (IOException e) {
      assertEquals("手机空间不够", e.getMessage());
    }
    // 几个分区都指着同样的地方：拆出来会变成很多份
    byte[] s = RomKit.superImg("system_a", sys, "product_a", prod);
    java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(s).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.putInt(12288 + 256 + 52 + 40, 0);
    Map<String, byte[]> w = want("system", sys, "product", sys);
    all("共用", w, "a.gz", gz(s));
  }

  // ---- 一个分区也不丢 ----

  private static final byte[] ZERO = new byte[200000];

  /** 固件是什么后缀、哪里放都留下，B 那一半也是；全是零的不算；7z 和 zip 一样 */
  @Test public void everyPartitionIsKept() throws Exception {
    byte[] s = RomKit.superImg("system_a", sys, "product_a", prod, "odm_a", vend, "odm_dlkm_a", ext, "system_b", ext, "product_b", new byte[0]), p = RomKit.sparse(s, 0, s.length / 4096), gz = gz(junk);
    Object[] kv = {"images/abl.elf", junk, "images/xbl_s.melf", vend, "images/NON-HLOS.bin", ext, "images/tz.mbn", junk, "images/tz.img", ext, "images/boot_a.img", junk, "images/boot_b.img", ext, "images/gpt_main0.bin", RomKit.gpt("x", RomKit.pad(junk, 512)),
        "images/persist.img", ZERO, "images/userdata.img", RomKit.sparse(ZERO, 0, 48), "images/vbmeta.img.gz", gz, "images/flash_all.sh", junk, "images/super.img", p};
    Map<String, byte[]> more = want("abl", junk, "xbl_s", vend, "non_hlos", ext, "tz", junk, "tz_2", ext, "boot", junk, "boot_b", ext, "gpt_main0", RomKit.gpt("x", RomKit.pad(junk, 512)), "vbmeta", junk, "odm", vend, "odm_dlkm", ext, "system_b", ext);
    Map<String, byte[]> w = want("system", sys, "product", prod, "odm", vend);
    for (byte[] b : new byte[][] {gz(tar(kv)), RomKit.zip(false, kv), seven(kv)}) {
      all("压缩的", w, "a", b);
      more(more);
      assertEquals("all", slot.keeps());
      assertTrue(slot.lostParts().toString(), slot.lostParts().isEmpty());
    }
    // 能直接查的：同一个东西不先解开
    for (boolean lean : new boolean[] {false, true}) {
      List<RomInput> l = in("a.zip", RomKit.zip(true, kv));
      slot = RomSlot.parse("vmrom-facts 1\npart system " + sys.length + " -\npart product " + prod.length + " -\nid " + check(l).id + "\nend\n");
      slot.spare(check(l), null);
      assertEquals("persist、userdata 要读过才知道是空的", more.size() + 2, slot.spare().size());
      dir = tmp.newFolder();
      RomUnpack u = new RomUnpack(2, null);
      u.lean = lean;
      long[] end = new long[2];
      u.run(l, slot, dir, (x, d, a) -> {
        synchronized (end) {
          end[0] = Math.max(end[0], d);
          end[1] = a;
        }
      });
      assertEquals(end[1], end[0]);
      if (lean) more();
      else more(more);
      assertEquals(lean ? "lean" : "all", slot.keeps());
    }
  }

  /** 坏的固件不耽误系统，也不悄悄丢 */
  @Test public void aBrokenSpareIsSaid() throws Exception {
    byte[] s = sup(), sp = RomKit.sparse(s, 0, s.length / 4096), v = RomKit.sparse(vend, 0, vend.length / 4096), cut = Arrays.copyOf(v, v.length - 5000);
    for (byte[] b : new byte[][] {gz(tar("modem.img", cut, "dsp.img", junk, "super.img", sp)), RomKit.zip(false, "modem.img", cut, "dsp.img", junk, "super.img", sp)}) {
      all("坏的", four(), "a", b);
      more("dsp", junk, "vendor", vend, "vendor_dlkm", ext);
      assertEquals("[modem]", slot.lostParts().keySet().toString());
    }
    byte[] pay = new RomKit.Pay().part("system", sys, "raw").part("vendor", vend, "raw").part("dsp", RomKit.pad(junk, 4096), "raw").raw("modem", 4096, new byte[0]).part("tz", ZERO, "raw").done();
    List<RomInput> l = in("payload.bin", pay);
    RomPackage p = check(l);
    slot = RomSlot.parse("vmrom-facts 1\npart system " + sys.length + " " + RomExtract.hex(p.parts.get("system").sha) + "\nid " + p.id + "\nend\n");
    dir = tmp.newFolder();
    new RomUnpack(2, null).run(l, slot, dir, (w, d, a) -> { });
    more("dsp", RomKit.pad(junk, 4096), "vendor", vend);
    assertTrue(slot.text(), slot.text().contains("keep vendor " + vend.length + " " + RomExtract.hex(RomExtract.sha256(vend)) + "\n"));
    assertEquals("[modem]", slot.lostParts().keySet().toString());
  }

  /** 手机放不下：先丢留着不用的，系统照样解完，说得出差多少。一开始就知道的、写到一半才知道的 */
  @Test public void spareOnesGiveWayToTheSystem() throws Exception {
    byte[] s = sup(), big = RomKit.text(3, 70 << 20), sp = RomKit.sparse(s, 0, s.length / 4096);
    for (byte[] b : new byte[][] {gz(tar("modem.img", big, "super.img", sp, "dsp.img", junk)), RomKit.zip(false, "super.img", sp, "modem.img", big, "dsp.img", junk)}) {
      dir = tmp.newFolder();
      stage = new RomStage(dir, 2, null, n -> {
        long used = n;
        for (File f : dir.listFiles()) used += f.length();
        if (used > (60L << 20)) throw new IOException("手机空间不够");
      }, (w, d, a) -> { });
      List<String> got = new ArrayList<>();
      for (File f : stage.run(in("a", b))) got.add(f.getName());
      assertEquals("[product.img, system.img, system_ext.img, vendor.img]", got.toString());
      assertTrue("" + stage.missed(), stage.missed() >= big.length + junk.length);
      assertTrue(RomStage.more(dir).isEmpty());
      assertEquals(4, dir.listFiles(File::isFile).length);
      same("system", sys, Files.readAllBytes(new File(dir, "system.img").toPath()));
    }
  }

  /** 三星的 BL、CP：里面有文件系统的也只是留着，和 AP 里重名的两份都留；坏了不耽误系统，说得出是哪个 */
  @Test public void samsungFirmwareIsKept() throws Exception {
    byte[] s = sup(), ap = md5(tar("vbmeta.img", junk, "super.img.lz4", lz(RomKit.sparse(s, 0, s.length / 4096)))), bl = md5(tar("vbmeta.img", ext, "dspso.bin", vend, "abl.elf.lz4", lz(junk))), cp = Arrays.copyOf(md5(tar("modem.bin", sys)), 90000);
    Object[] kv = {"BL_1.tar.md5", bl, "AP_1.tar.md5", ap, "CP_1.tar.md5", cp};
    for (byte[] b : new byte[][] {RomKit.zip(true, kv), RomKit.zip(false, kv), seven(kv)}) {
      all("三星", four(), "a", b);
      Map<String, byte[]> w = want("dspso", vend, "abl", junk, "vendor", vend, "vendor_dlkm", ext, "vbmeta", junk, "vbmeta_2", ext);
      if (!Arrays.equals(Files.readAllBytes(new File(dir, "more/vbmeta.img").toPath()), junk)) w.putAll(want("vbmeta", ext, "vbmeta_2", junk));  // 7z 里 BL 在前面
      more(w);
      assertTrue(slot.lostParts().toString(), slot.lostParts().containsKey("cp_1_tar_md5"));
    }
  }

  /** 名字不认识的固件一开头就解不开：不耽误系统。以前这一项根本不看 */
  @Test public void aStrangeBrokenOneIsSaid() throws Exception {
    byte[] s = sup(), bad = RomKit.cat(Arrays.copyOf(gz(junk), 12), new byte[9000]);
    all("坏的", four(), "a", gz(tar("qupv3fw.img", bad, "tz.mbn", bad, "super.img", RomKit.sparse(s, 0, s.length / 4096))));
    more("vendor", vend, "vendor_dlkm", ext);
    assertEquals("[qupv3fw, tz]", slot.lostParts().keySet().toString());
  }

  /** userdata 写着 200 GB，里面只有一点：占用按真有的算，不然会说手机放不下 */
  @Test public void aHugeEmptyUserdataCostsLittle() throws Exception {
    byte[] s = sup(), u = RomKit.sparse(RomKit.pad(Arrays.copyOf(junk, 4096), 8192), 0, 1);
    java.nio.ByteBuffer.wrap(u).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(16, 50 << 20).putInt(u.length - 8, (50 << 20) - 1);
    staged(in("a", gz(tar("userdata.img", u, "super.img", RomKit.sparse(s, 0, s.length / 4096)))));
    slot = RomSlot.parse("vmrom-facts 1\npart system " + sys.length + " -\nend\n");
    slot.spare(check(in("system.img", sys)), stage);
    assertEquals(50L << 32, new File(dir, "more/userdata.img").length());
    assertEquals(4096L, (long) slot.spare().get("userdata"));
  }

  /** 导入时手机忽然放不下、读不了了：系统照样导入成，别的说没留下，不留半个文件 */
  @Test public void importOutlivesAFullPhone() throws Exception {
    byte[] zip = RomKit.zip(true, "system.img", sys, "vendor.img", vend, "modem.img", junk);
    List<RomInput> l = in("a.zip", zip);
    slot = RomSlot.parse("vmrom-facts 1\npart system " + sys.length + " -\nid " + check(l).id + "\nend\n");
    dir = tmp.newFolder();
    RomUnpack u = new RomUnpack(2, null);
    u.room = n -> {
      throw new IOException("手机空间不够");
    };
    u.run(l, slot, dir, (w, d, a) -> { });
    assertEquals("short", slot.keeps());
    assertEquals("[modem, vendor]", slot.lostParts().keySet().toString());
    assertEquals("[system.img]", Arrays.toString(dir.list()));
    u.room = n -> { };
    u.run(l, slot, dir, (w, d, a) -> { });
    assertEquals("再来一次成了，就不再说没留下", "all{}", slot.keeps() + slot.lostParts());
  }

  /** 相机的配置：名单里的、原样；链接、太大的、名单外的不拿 */
  @Test public void configFilesComeFromOdm() throws Exception {
    RomKit.MemFs odm = new RomKit.MemFs().put("etc/camera/config/oplus_camera_config", "abc\n").put("etc/camera/config/PreloadCamera.json", "{}").put("etc/camera/config/big", RomKit.text(1, RomGive.ONE + 1))
        .put("etc/camera/fwk_config.json", "no").put("etc/camera/other.json", "no").put("lib64/liba.so", "no").put("etc/camera/config/sub/x", "no");
    Map<String, RomFs> m = new TreeMap<>();
    dir = tmp.newFolder();
    for (boolean apart : new boolean[] {true, false}) {
      m.clear();
      RomKit.MemFs v = new RomKit.MemFs().put("build.prop", "");
      if (!apart) v.put("odm/etc/camera/config/oplus_camera_config", "{2}");
      m.put("vendor", v);
      if (apart) m.put("odm", odm);
      RomGive.take(RomPackage.of(m, RomKit.guard()), dir, RomKit.guard(), new ArrayList<>());
      Map<String, byte[]> got = RomGive.read(dir);
      assertEquals("[/odm/etc/camera/config/oplus_camera_config]", got.keySet().toString());
      assertEquals(apart ? "abc\n" : "{2}", new String(got.get("/odm/etc/camera/config/oplus_camera_config")));
    }
  }

  /** 名字里带着路径的：写不到目录外面 */
  @Test public void namesCannotEscape() throws Exception {
    byte[] s = sup();
    Map<String, byte[]> x = four();
    x.put("x", vend);
    all("..", x, "a.zip", RomKit.zip(false, "../../super.img", RomKit.sparse(s, 0, s.length / 4096), "/etc/../x.img", vend));
    byte[] evil = RomKit.superImg("system_a", sys, "../../../evil", prod, "a b", prod, "product_a", prod);
    all("分区的名字", want("system", sys, "product", prod), "a.gz", gz(evil));
    byte[] t = gz(tar("images\\..\\..\\system.img", sys, "../product.img", prod));
    all("tar", want("system", sys, "product", prod), "a.tgz", t);
  }

  @Test public void passwordsAndRar() throws Exception {
    byte[] z = RomKit.zip(false, "super.img", sys);
    for (int i = 0; i + 4 < z.length; i++) {  // 两处文件头里的「有密码」
      if (z[i] == 'P' && z[i + 1] == 'K' && z[i + 2] == 3) z[i + 6] |= 1;
      if (z[i] == 'P' && z[i + 1] == 'K' && z[i + 2] == 1) z[i + 8] |= 1;
    }
    assertTrue(refuse(Kind.ENCRYPTED, in("a.zip", z)).getMessage().contains("密码"));
    assertTrue(refuse(Kind.UNSUPPORTED, in("a.rar", RomKit.cat(RomKit.b("Rar!\032\007"), junk))).getMessage().contains("rar"));
    assertEquals(Kind.ENCRYPTED, refuse(Kind.ENCRYPTED, in("a.tgz", gz(tar("a.ofp", junk)))).kind);
  }

  /** 中途取消：马上停 */
  @Test public void cancel() throws Exception {
    byte[] s = sup();
    dir = tmp.newFolder();
    RomStage[] st = new RomStage[1];
    st[0] = new RomStage(dir, 2, null, n -> { }, (w, d, a) -> st[0].cancel());
    try {
      st[0].run(in("a.tgz", gz(tar("super.img", s))));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.CANCELLED, e.kind);
    }
  }

  /** 每种壳随便改坏几个字节：只许抛 IOException，不许卡住、写到外面 */
  @Test(timeout = 240000) public void brokenOnesNeverCrash() throws Exception {
    byte[] small = Arrays.copyOf(sys, 1 << 20), s = RomKit.superImg("system_a", small);
    byte[] sp = RomKit.sparse(s, 0, s.length / 4096);
    byte[][] d = newDat(small);
    byte[][] all = {gz(tar("images/super.img", sp)), RomKit.zip(false, "super.img.0", chunk(s, 0, 2), "super.img.1", chunk(s, 1, 2)), seven("super.img", sp), md5(tar("super.img.lz4", lz(sp))),
        RomKit.zip(true, "super.img", zst(sp)), updateApp("SUPER", sp), RomKit.zip(true, "system.new.dat", d[0], "system.transfer.list", d[1]), tar("super.img.gz", gz(s))};
    java.util.Random r = new java.util.Random(11);
    int bad = 0;
    for (int i = 0; i < 400; i++) {
      byte[] b = all[i % all.length].clone();
      for (int k = 0; k <= i % 3; k++) {
        int at = r.nextInt(3) == 0 ? r.nextInt(b.length) : r.nextBoolean() ? r.nextInt(Math.min(b.length, 1200)) : b.length - 1 - r.nextInt(300);
        b[at] = (byte) (i % 2 == 0 ? r.nextInt() : 0xff);
      }
      if (i % 9 == 0) b = Arrays.copyOf(b, r.nextInt(b.length - 1) + 1);
      try {
        unpack(in("a", b));
      } catch (RomException e) {
        bad++;
      }
      for (File f : dir.listFiles()) {
        if (f.isDirectory()) for (File x : f.listFiles()) assertTrue(x.getName(), x.delete());
        assertTrue(f.getName(), f.delete());
      }
      dir.delete();
    }
    assertTrue("" + bad, bad > 100);
  }
}
