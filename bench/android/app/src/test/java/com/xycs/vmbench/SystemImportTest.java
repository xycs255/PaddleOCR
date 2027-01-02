package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 导入 GSI：各种包装都拆得出来。镜像都是编的（只有 ext4 超级块的魔数）。 */
public class SystemImportTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static byte[] ext4(int size) {
    byte[] b = new byte[size];
    b[1080] = 0x53;
    b[1081] = (byte) 0xef;
    for (int i = 8192; i < size; i += 4096) b[i] = (byte) i;
    return b;
  }

  private static byte[] zip(String[] names, byte[][] data) throws IOException {
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(bo)) {
      for (int i = 0; i < names.length; i++) {
        z.putNextEntry(new ZipEntry(names[i]));
        z.write(data[i]);
        z.closeEntry();
      }
    }
    return bo.toByteArray();
  }

  private String run(byte[] in, String name) throws IOException {
    SystemImport s = new SystemImport(tmp.newFolder());
    String line = s.importFrom(new ByteArrayInputStream(in), name, in.length, (w, d, a) -> {});
    assertTrue(s.ready());
    return line + "|" + s.system().length();
  }

  @Test public void zipWithGsiNamedImage() throws IOException {
    byte[] img = ext4(1 << 20);
    String r = run(zip(new String[] {"README.txt", "lineage-21.0-20240101-UNOFFICIAL-arm64_bvN.img"},
        new byte[][] {"hi".getBytes(), img}), "lineage.zip");
    assertTrue(r, r.contains("ext4") && r.endsWith("" + img.length));
  }

  @Test public void zipPrefersSystemOverOtherPartitions() throws IOException {
    byte[] img = ext4(1 << 20);
    String r = run(zip(new String[] {"vbmeta.img", "boot.img", "system.img"}, new byte[][] {new byte[4096], new byte[8192], img}), "x.zip");
    assertTrue(r, r.endsWith("" + img.length));
  }

  @Test public void zipWithoutSystem() throws IOException {
    try {
      run(zip(new String[] {"boot.img", "vendor.img"}, new byte[][] {new byte[4096], ext4(1 << 20)}), "y.zip");
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("boot.img"));
    }
  }

  @Test public void xzRaw() throws IOException {
    byte[] img = ext4(1 << 20);
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (org.tukaani.xz.XZOutputStream x = new org.tukaani.xz.XZOutputStream(bo, new org.tukaani.xz.LZMA2Options(1))) {
      x.write(img);
    }
    String r = run(bo.toByteArray(), "system-td-arm64-ab-vanilla.img.xz");
    assertTrue(r, r.contains("ext4") && r.endsWith("" + img.length));
  }

  @Test public void sizeKept() throws IOException {
    File d = tmp.newFolder();
    SystemImport s = new SystemImport(d);
    byte[] img = ext4(3 << 20);
    s.importFrom(new ByteArrayInputStream(img), "system.img", img.length, (w, x, a) -> {});
    assertEquals(img.length, s.system().length());
  }

  // ---- v87：7z / tar / lz4 / bzip2 ----

  @Test public void lz4Frame() throws IOException {
    byte[] img = ext4(1 << 20);
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream o =
        new org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream(bo)) {
      o.write(img);
    }
    String r = run(bo.toByteArray(), "system.img.lz4");
    assertTrue(r, r.contains("ext4") && r.endsWith("" + img.length));
  }

  /** 以前只说「先在电脑上解压」的两种；坏一个字节、少一截都要知道 */
  @Test public void zstdAndOldLz4() throws IOException {
    for (String x : new String[] {"zst", "old.lz4", "lz4"}) {
      byte[] z = com.xycs.vmbench.rom.RomSamples.packed(x);
      String r = run(z, "system.img." + x);
      assertTrue(r, r.contains("ext4") && r.endsWith("|4194304"));
      r = run(zip(new String[] {"a/system.img." + x.replace("old.", "")}, new byte[][] {z}), "gsi.zip");
      assertTrue(r, r.endsWith("|4194304"));
      byte[] bad = z.clone();
      bad[z.length / 2] ^= 1;
      for (byte[] b : new byte[][] {java.util.Arrays.copyOf(z, z.length / 2), x.equals("old.lz4") ? java.util.Arrays.copyOf(z, 20) : bad}) try {
        run(b, "system.img." + x);
        fail(x);
      } catch (IOException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("没下完整"));
      }
    }
  }

  @Test public void bzip2Raw() throws IOException {
    byte[] img = ext4(1 << 20);
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream o =
        new org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(bo)) {
      o.write(img);
    }
    String r = run(bo.toByteArray(), "system.img.bz2");
    assertTrue(r, r.contains("ext4") && r.endsWith("" + img.length));
  }

  /** .tar.xz：外面 xz、里面 tar、tar 里 vbmeta 在前、GSI 镜像在后 */
  @Test public void tarXz() throws IOException {
    byte[] img = ext4(1 << 20);
    ByteArrayOutputStream tb = new ByteArrayOutputStream();
    try (org.apache.commons.compress.archivers.tar.TarArchiveOutputStream t =
        new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(tb)) {
      String[] names = {"gsi/vbmeta.img", "gsi/system.img"};
      byte[][] data = {new byte[4096], img};
      for (int i = 0; i < 2; i++) {
        org.apache.commons.compress.archivers.tar.TarArchiveEntry e =
            new org.apache.commons.compress.archivers.tar.TarArchiveEntry(names[i]);
        e.setSize(data[i].length);
        t.putArchiveEntry(e);
        t.write(data[i]);
        t.closeArchiveEntry();
      }
    }
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (org.tukaani.xz.XZOutputStream x = new org.tukaani.xz.XZOutputStream(bo, new org.tukaani.xz.LZMA2Options(1))) {
      x.write(tb.toByteArray());
    }
    String r = run(bo.toByteArray(), "gsi.tar.xz");
    assertTrue(r, r.contains("ext4") && r.endsWith("" + img.length));
  }

  private File sevenZ(String[] names, byte[][] data) throws IOException {
    File f = tmp.newFile("gsi.7z");
    try (org.apache.commons.compress.archivers.sevenz.SevenZOutputFile o =
        new org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(f)) {
      for (int i = 0; i < names.length; i++) {
        org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry e =
            new org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry();
        e.setName(names[i]);
        e.setSize(data[i].length);
        o.putArchiveEntry(e);
        o.write(data[i]);
        o.closeArchiveEntry();
      }
    }
    return f;
  }

  /** 7z：名字是 system 的优先（哪怕排在后面），没有通道时给能看懂的错 */
  @Test public void sevenZPrefersSystem() throws IOException {
    byte[] other = ext4(1 << 20);
    other[8192] = 7;
    byte[] img = ext4(2 << 20);
    File f = sevenZ(new String[] {"product_gsi.img", "system.img"}, new byte[][] {other, img});
    SystemImport s = new SystemImport(tmp.newFolder());
    try (java.io.FileInputStream in = new java.io.FileInputStream(f);
        java.io.FileInputStream seek = new java.io.FileInputStream(f)) {
      String line = s.importFrom(in, "gsi.7z", f.length(), (w, d, a) -> {}, seek.getChannel());
      assertTrue(line, line.contains("ext4"));
    }
    assertEquals(img.length, s.system().length());

    SystemImport s2 = new SystemImport(tmp.newFolder());
    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
      s2.importFrom(in, "gsi.7z", f.length(), (w, d, a) -> {});
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("7z"));
    }
  }

  @Test public void names() {
    assertTrue(SystemImport.isSystemName("x/system.img.lz4"));
    assertTrue(SystemImport.isSystemName("system_a.sparse.img"));
    assertTrue(SystemImport.looksLikeSystem("lineage-21.0-arm64_bgN.img.bz2", -1));
    assertTrue(!SystemImport.looksLikeSystem("vbmeta_system.img", -1));
    assertTrue(!SystemImport.looksLikeSystem("small.img", 4096));
  }
}
