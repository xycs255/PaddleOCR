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
}
