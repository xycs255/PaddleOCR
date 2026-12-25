package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/** ROM 检查：ext4 和 EROFS 的读法。小镜像是 resources/rom/make.py 做的，里面都是同一棵树 */
public class RomFsTest {
  private static final String[] IMAGES = {"ext4.img", "ext4-1k.img", "ext4-1k-big.img", "erofs.img", "erofs-chunk.img", "erofs-lz4.img", "erofs-lz4-full.img",
      "erofs-lz4-big.img", "erofs-lz4-frag.img", "erofs-lzma.img", "erofs-deflate.img"};

  private static RomFs fs(byte[] b) throws IOException {
    return RomFs.open(Src.of(b), new Cache(2 << 20), RomKit.guard());
  }

  @Test
  public void everyImageHoldsTheSameTree() throws Exception {
    List<String> want = Arrays.asList(new String(RomKit.res("tree.txt"), StandardCharsets.UTF_8).trim().split("\n"));
    assertTrue(want.size() > 280);
    for (String n : IMAGES) {
      RomFs f = fs(RomKit.res(n + ".xz"));
      assertEquals(n, n.substring(0, 4).equals("ext4") ? "ext4" : "erofs", f.type());
      assertEquals(n, n.startsWith("ext4-1k") ? 1024 : 4096, f.blockSize());
      List<String> got = RomKit.tree(f);
      if (n.equals("erofs-chunk.img")) got.add(10, want.get(10));  // 这个镜像里没放 data/hole，原因见 make.py
      for (int i = 0; i < Math.min(want.size(), got.size()); i++) assertEquals(n, want.get(i), got.get(i));
      assertEquals(n, want.size(), got.size());
    }
  }

  @Test
  public void readsFromTheMiddle() throws Exception {
    byte[] text = RomKit.text(2, 70001);
    Random r = new Random(1);
    for (String n : IMAGES) {
      RomTree t = new RomTree(RomKit.guard());
      t.mount("/", fs(RomKit.res(n + ".xz")));
      Src s = t.open("/data/text");
      for (int i = 0; i < 60; i++) {
        int a = r.nextInt(text.length), len = r.nextInt(text.length - a);
        assertArrayEquals(n, Arrays.copyOfRange(text, a, a + len), s.bytes(a, len));
      }
      try {
        s.bytes(text.length - 3, 4);
        throw new AssertionError("读过了末尾");
      } catch (RomException e) {
        assertEquals(RomException.Kind.BROKEN, e.kind);
      }
    }
  }

  @Test
  public void linksAndLoops() throws Exception {
    for (String n : new String[] {"ext4.img", "ext4-1k.img", "erofs-lz4.img"}) {
      RomTree t = new RomTree(RomKit.guard());
      t.mount("/", fs(RomKit.res(n + ".xz")));
      for (String p : new String[] {"/abs", "/long", "/data/up", "data/tiny", "/data//./tiny", "/../data/tiny"}) assertEquals(p, "x", t.text(p));
      assertEquals("/data/text", t.find("/short").path);
      assertNull(t.find("/loop"));  // 链接绕圈当成没有
      assertNull(t.find("/loop/x"));
      assertNull(t.find("/data/tiny/x"));
      assertNull(t.find("/none"));
      assertEquals(260, t.list("/many").size());
      assertTrue(t.list("/data/tiny").isEmpty());
      assertNull(t.open("/data"));
    }
  }

  @Test
  public void treeCrossesPartitions() throws Exception {
    RomTree t = new RomTree(RomKit.guard());
    t.mount("/", new RomKit.MemFs().put("system/product", "-> /product").put("system/a", "-> product/b/../b/c").mkdir("product"));
    t.mount("/product", new RomKit.MemFs().put("b/c", "hello").put("up", "-> ../system"));
    assertEquals("hello", t.text("/system/a"));
    assertEquals("/product/b/c", t.find("/system/a").path);
    assertEquals("hello", t.text("/product/up/a"));
    assertEquals(Arrays.asList("b", "up"), t.list("/system/product"));
  }

  /** EROFS 的 zstd：手头的 mkfs.erofs 不会做，这里照格式手工拼一个只有一个文件的 */
  @Test
  public void erofsZstd() throws Exception {
    byte[] z = RomKit.res("text-1.zst"), text = RomKit.text(2, 70001);
    int bigBlocks = (z.length + 4095) / 4096;
    byte[] img = new byte[(3 + bigBlocks) * 4096];
    ByteBuffer b = ByteBuffer.wrap(img).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.putInt(1024, ErofsFs.MAGIC).put(1024 + 12, (byte) 12).putShort(1024 + 14, (short) 0).putInt(1024 + 40, 1).putInt(1024 + 80, 3);
    // 0 号：根目录，内容在第 2 块；2 号：文件，64 字节以后是压缩的说明和索引
    b.putShort(4096, (short) 0).putShort(4096 + 4, (short) (RomFs.DIR | 0755)).putInt(4096 + 16, 2);
    b.putLong(8192, 2).putShort(8192 + 8, (short) 12);
    img[8192 + 12] = 'f';
    b.putInt(4096 + 8, 13);
    int f = 4096 + 64, h = f + 32, total = (text.length + 4095) / 4096;
    b.putShort(f, (short) (1 << 1)).putShort(f + 4, (short) (RomFs.FILE | 0644)).putInt(f + 8, text.length);
    b.putShort(h + 4, (short) 2).put(h + 6, (byte) 3);  // 大簇；方法 3
    for (int i = 0; i < total; i++) {
      int e = h + 16 + i * 8;
      if (i == 0) b.putShort(e, (short) 1).putInt(e + 4, 3);
      else b.putShort(e, (short) 2).putShort(e + 4, (short) (i == 1 ? 0x800 | bigBlocks : i));
    }
    System.arraycopy(z, 0, img, img.length - z.length, z.length);  // 靠右放
    RomTree t = new RomTree(RomKit.guard());
    t.mount("/", fs(img));
    assertArrayEquals(text, t.read("/f", 1 << 20));
  }

  /** 改坏任意几个字节：只许报错或者读出别的内容，不许崩、不许绕圈、不许占很多内存 */
  @Test(timeout = 240000)
  public void brokenImagesNeverCrash() throws Exception {
    Random r = new Random(42);
    int refused = 0;
    for (String n : IMAGES) {
      byte[] ok = RomKit.res(n + ".xz");
      for (int i = 0; i < 60; i++) {
        byte[] b = i % 10 == 9 ? Arrays.copyOf(ok, 4096 + r.nextInt(ok.length - 4096)) : ok.clone();
        // 多数改在有东西的地方：超级块、索引、目录
        for (int k = 0; k < 1 + i % 6; k++) {
          int p = r.nextInt(b.length);
          if (i % 3 == 0) p = 1024 + r.nextInt(256);
          else for (int t = 0; t < 50 && b[p] == 0; t++) p = r.nextInt(b.length);
          b[p] = (byte) (i % 2 == 0 ? r.nextInt() : 0xff);
        }
        try {
          RomFs f = fs(b);
          if (f != null) RomKit.tree(f);
        } catch (RomException e) {
          refused++;
          assertNotNull(e.getMessage());
        }
      }
    }
    assertTrue("一次都没拒绝", refused > 100);
  }

  @Test
  public void unsupportedFileSystemsSayWhy() throws Exception {
    byte[] f2 = new byte[8192];
    RomKit.le(4).putInt(0xf2f52010).position(0);
    f2[1024] = 0x10;
    f2[1025] = 0x20;
    f2[1026] = (byte) 0xf5;
    f2[1027] = (byte) 0xf2;
    try {
      fs(f2);
      throw new AssertionError();
    } catch (RomException e) {
      assertEquals(RomException.Kind.UNSUPPORTED, e.kind);
      assertTrue(e.getMessage().contains("F2FS"));
    }
    byte[] e = RomKit.res("erofs.img.xz");
    e[1024 + 80] |= (byte) 0x80;  // 48 位布局
    try {
      fs(e);
      throw new AssertionError();
    } catch (RomException x) {
      assertEquals(RomException.Kind.UNSUPPORTED, x.kind);
    }
    assertNull(fs(new byte[8192]));
  }
}
