package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import org.junit.Test;

/** ROM 检查：自己写的解压和缓存 */
public class RomCodecTest {
  private static byte[] zstd(byte[] z, int want) throws IOException {
    byte[] o = new byte[want];
    int n = Zstd.decode(z, 0, z.length, o, want, RomKit.guard());
    return Arrays.copyOf(o, n);
  }

  @Test
  public void zstdMatchesOriginal() throws Exception {
    byte[] text = RomKit.text(2, 70001);
    assertArrayEquals(text, zstd(RomKit.res("text-1.zst"), text.length));
    assertArrayEquals(text, zstd(RomKit.res("text-19.zst"), text.length));
    byte[] big = RomKit.text(6, 400000);  // 好几块
    assertArrayEquals(big, zstd(RomKit.res("big-5.zst"), big.length));
    assertEquals(84000, zstd(RomKit.res("mixed-3.zst"), 84000).length);
  }

  @Test
  public void zstdStopsWhenFull() throws Exception {
    assertArrayEquals(RomKit.text(6, 150000), zstd(RomKit.res("big-5.zst"), 150000));
  }

  @Test
  public void zstdRawRleAndSkippable() throws Exception {
    // 不压缩的一块「ab」、重复的一块「c」×5；前面放一个可以跳过的帧
    byte[] f = {0x50, 0x2a, 0x4d, 0x18, 2, 0, 0, 0, 9, 9, 0x28, (byte) 0xb5, 0x2f, (byte) 0xfd, 0x20, 7, 0x10, 0, 0, 'a', 'b', 0x2b, 0, 0, 'c'};
    assertArrayEquals(RomKit.b("abccccc"), zstd(f, 7));
  }

  /** 坏数据只许报「包坏了」，不许崩、不许绕圈 */
  @Test(timeout = 60000)
  public void brokenDataOnlyThrowsRomException() throws Exception {
    Random r = new Random(7);
    byte[][] all = {RomKit.res("text-19.zst"), RomKit.res("mixed-3.zst"), RomKit.res("text-1.zst")};
    int bad = 0;
    for (int i = 0; i < 3000; i++) {
      byte[] z = all[i % 3].clone();
      for (int k = 0; k <= i % 4; k++) z[r.nextInt(i % 5 == 0 ? 40 : z.length)] = (byte) r.nextInt();
      if (i % 7 == 0) z = Arrays.copyOf(z, r.nextInt(z.length));
      try {
        zstd(z, 90000);
      } catch (RomException e) {
        bad++;
      }
      try {
        Lz4.decode(z, 0, z.length, new byte[90000], 90000);
      } catch (RomException e) {
        bad++;
      }
    }
    assertTrue(bad > 1000);
  }

  @Test
  public void lz4() throws Exception {
    // 「abcd」接着往回 4 个字节抄 9 个，再放「xy」
    byte[] z = {0x45, 'a', 'b', 'c', 'd', 4, 0, 0x20, 'x', 'y'};
    byte[] o = new byte[15];
    assertEquals(15, Lz4.decode(z, 0, z.length, o, 15));
    assertEquals("abcdabcdabcdaxy", new String(o));
    assertEquals(6, Lz4.decode(z, 0, z.length, o, 6));
    for (byte[] bad : new byte[][] {{0x10}, {0x40, 'a'}, {0x10, 'a', 2, 0}, {0x10, 'a', 0, 0}, {(byte) 0xf0, -1}, {0x1f, 'a', 1, 0, -1}}) {
      try {
        Lz4.decode(bad, 0, bad.length, o, 15);
        fail(Arrays.toString(bad));
      } catch (RomException e) {
        assertEquals(RomException.Kind.BROKEN, e.kind);
      }
    }
  }

  @Test
  public void cacheStaysUnderLimit() {
    Cache c = new Cache(1000);
    Object a = new Object(), b = new Object();
    for (int i = 0; i < 100; i++) {
      c.put(a, i, new byte[90]);
      c.get(a, 0);  // 一直在用的不扔
    }
    assertTrue(c.peak() <= 1090);
    assertEquals(90, c.get(a, 0).length);
    assertNull(c.get(a, 50));
    assertNull(c.get(b, 0));
    c.put(b, 0, new byte[501]);  // 太大的不留
    assertNull(c.get(b, 0));
  }
}
