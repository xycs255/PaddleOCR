package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.junit.Test;

/**
 * App 自己修补 init_boot（BootLoader.patchedImage）：结构对、和 ksud 修补的一样（/init = ksuinit、/init.real → vinit、/kernelsu.ko）。
 * 云端开机验证：KSU_PATCH_OUT=<输出> KSUINIT=<ksuinit> KSU_KO=<kernelsu.ko> 跑这个测试，输出给 tools/qemu-test.sh 的 INIT_BOOT。
 */
public class BootLoaderPatchTest {
  private static byte[] read(String path) throws Exception {
    return Files.readAllBytes(new File(path).toPath());
  }

  @Test
  public void patchedImageHasKsuinitAndModule() throws Exception {
    byte[] stock = read("src/uml/assets/init_boot.img");
    String ksuinitPath = System.getenv("KSUINIT"), koPath = System.getenv("KSU_KO");
    byte[] ksuinit = ksuinitPath != null ? read(ksuinitPath) : "fake-ksuinit".getBytes();
    byte[] ko = koPath != null ? read(koPath) : new byte[300_000];
    byte[] img = BootLoader.patchedImage(stock, ksuinit, ko);
    assertEquals(0, img.length % 4096);

    File dir = Files.createTempDirectory("initboot").toFile();
    File f = BootLoader.initBoot(dir);
    Files.write(f.toPath(), img);
    byte[] cpio = BootLoader.unpackRamdisk(BootLoader.ramdisk(f));
    assertArrayEquals(ksuinit, BootLoader.cpioFile(cpio, "init"));
    assertArrayEquals(ko, BootLoader.cpioFile(cpio, "kernelsu.ko"));
    List<Object[]> es = BootLoader.cpioEntries(cpio);
    Object[] real = null;
    for (Object[] e : es) if (e[0].equals("init.real")) real = e;
    assertNotNull("init.real 在", real);
    assertEquals(0120000, (Integer) real[1] & 0170000);  // 还是指向 vinit 的链接
    assertTrue(new String((byte[]) real[2]).contains("vinit"));
    assertEquals("official", BootLoader.patchedFamily(dir));

    // 再修补一次（从原厂改）结果一样，不会叠着修补
    assertArrayEquals(img, BootLoader.patchedImage(stock, ksuinit, ko));
    String out = System.getenv("KSU_PATCH_OUT");
    if (out != null) Files.write(new File(out).toPath(), img);
  }

  /** 坏的 init_boot（备份里来的、自己选错的）：认成没修补，不能抛别的异常，也不能死循环 */
  @Test(timeout = 60_000)
  public void brokenImageNeverCrashes() throws Exception {
    byte[] stock = read("src/uml/assets/init_boot.img");
    File dir = Files.createTempDirectory("initboot").toFile();
    java.util.Random r = new java.util.Random(1);
    for (int i = 0; i < 2000; i++) {
      byte[] b = stock.clone();
      b[4096 + r.nextInt(112)] = (byte) r.nextInt(256);
      Files.write(BootLoader.initBoot(dir).toPath(), b);
      BootLoader.patchedFamily(dir);
    }
    // 大小写成负数：以前指针往回走，原地打转
    StringBuilder h = new StringBuilder("070701");
    for (int i = 0; i < 13; i++) h.append(i == 6 ? "ffffff8c" : i == 11 ? "00000002" : "00000000");
    byte[] evil = java.util.Arrays.copyOf(h.append("a").toString().getBytes("US-ASCII"), 400);
    for (int k = 0; k < 2; k++) {
      try {
        if (k == 0) BootLoader.cpioFile(evil, "x");
        else BootLoader.cpioEntries(evil);
        org.junit.Assert.fail("要拒绝");
      } catch (java.io.IOException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("cpio"));
      }
    }
  }
}
