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
}
