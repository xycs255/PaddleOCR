package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RomExtractTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  /** 中间有一大片零的镜像 */
  private static byte[] image(int seed, int size) {
    byte[] b = new byte[size];
    new Random(seed).nextBytes(b);
    for (int i = 0; i < size; i++) if (i % 50000 < 20000) b[i] = (byte) (i / 5000);  // 有的压得动
    Arrays.fill(b, size / 4, size * 3 / 4, (byte) 0);
    return b;
  }

  private static Src part(RomKit.Pay p, String name) throws IOException {
    for (PayloadBin.Part x : new PayloadBin(Src.of(p.done()), new Cache(RomKit.MB), RomKit.guard()).parts) if (x.name().equals(name)) return x;
    throw new AssertionError(name);
  }

  private File out() {
    return new File(tmp.getRoot(), "x.img");
  }

  @Test
  public void everyCompressionOnSeveralThreads() throws Exception {
    byte[] img = image(1, 3 << 20);
    for (int threads : new int[] {1, 4}) {
      AtomicLong done = new AtomicLong();
      AtomicInteger started = new AtomicInteger();
      Src s = part(new RomKit.Pay().part("system", img, "raw", "xz", "bz", "zero"), "system");
      assertEquals(sha(img), new RomExtract(RomKit.guard(), threads, started::incrementAndGet).write(s, out(), done::addAndGet));
      assertArrayEquals(img, Files.readAllBytes(out().toPath()));
      assertEquals(2L * img.length, done.get());  // 写一遍、核对一遍
      assertEquals(threads, started.get());
    }
  }

  /** 全是零的块不占地方，哪怕包里是照样写着的；原来那个位置有旧文件也不会混进来 */
  @Test
  public void zerosBecomeHoles() throws Exception {
    byte[] junk = new byte[5 << 20];
    Arrays.fill(junk, (byte) 7);
    Files.write(out().toPath(), junk);
    byte[] img = image(2, 4 << 20);
    new RomExtract(RomKit.guard(), 2, null).write(part(new RomKit.Pay().part("system", img, "raw"), "system"), out(), n -> { });
    assertArrayEquals(img, Files.readAllBytes(out().toPath()));
    Process p = new ProcessBuilder("stat", "-c", "%b", out().getPath()).start();
    long used = 512 * Long.parseLong(RomKit.text(p.getInputStream()).trim());
    assertTrue("占了 " + used, used < (5 << 20) / 2 + (1 << 18));
  }

  /** 不是 OTA 包里的分区（super 里的、稀疏的）：顺着抄 */
  @Test
  public void plainSourcesAreCopied() throws Exception {
    byte[] img = image(3, (2 << 20) + 4096);
    AtomicLong done = new AtomicLong();
    assertEquals(sha(img), new RomExtract(RomKit.guard(), 4, null).write(Src.of(img), out(), done::addAndGet));
    assertArrayEquals(img, Files.readAllBytes(out().toPath()));
    assertEquals(2L * img.length, done.get());
    done.set(0);
    assertEquals("已经写好的只算校验，进度一样多", sha(img), new RomExtract(RomKit.guard(), 1, null).hash(out(), done::addAndGet));
    assertEquals(2L * img.length, done.get());
  }

  private static String sha(byte[] b) throws IOException {
    return RomExtract.hex(RomExtract.sha256(b));
  }

  @Test
  public void aWrongWholeHashIsNoticed() throws Exception {
    RomKit.Pay p = new RomKit.Pay();
    p.sum = new byte[] {1};
    refuse(part(p.part("system", image(4, 1 << 20), "raw"), "system"), RomException.Kind.BROKEN, "校验对不上");
  }

  /** 缺一段的不能悄悄留成零 */
  @Test
  public void gapsAreRefused() throws Exception {
    RomKit.Pay p = new RomKit.Pay();
    byte[] a = new byte[8192];
    Arrays.fill(a, (byte) 5);
    p.raw("system", 32768, RomKit.cat(p.op(0, a, 0, 2), p.op(0, a, 4, 2)));
    refuse(part(p, "system"), RomException.Kind.BROKEN, "有一段没有数据");
  }

  @Test
  public void aBrokenPieceStopsEverybody() throws Exception {
    byte[] pay = new RomKit.Pay().part("system", image(5, 4 << 20), "raw").done();
    pay[pay.length - 1000000] ^= 1;
    Src s = new PayloadBin(Src.of(pay), new Cache(RomKit.MB), RomKit.guard()).parts.get(0);
    refuse(s, RomException.Kind.BROKEN, "校验对不上");
  }

  @Test(timeout = 20000)
  public void cancelStopsAllThreads() throws Exception {
    Guard g = RomKit.guard();
    Src s = part(new RomKit.Pay().part("system", image(6, 4 << 20), "raw"), "system");
    int before = Thread.activeCount();
    try {
      new RomExtract(g, 4, null).write(s, out(), n -> g.cancel());
      fail();
    } catch (RomException e) {
      assertEquals(RomException.Kind.CANCELLED, e.kind);
    }
    assertTrue(Thread.activeCount() <= before);
  }

  private void refuse(Src s, RomException.Kind k, String word) throws IOException {
    try {
      new RomExtract(RomKit.guard(), 4, null).write(s, out(), n -> { });
      fail();
    } catch (RomException e) {
      assertEquals(k, e.kind);
      assertTrue(e.getMessage(), e.getMessage().contains(word));
    }
  }
}
