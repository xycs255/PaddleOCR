package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/** ROM 检查：F2FS 的读法。小镜像是 resources/rom/make.py 做的，里面和 {@link RomFsTest} 是同一棵树 */
public class F2fsTest {
  private static final String[] IMAGES = {"f2fs.img", "f2fs-old.img", "f2fs-lz4.img", "f2fs-ro.img"};

  private static RomFs fs(byte[] b) throws IOException {
    return RomFs.open(Src.of(b), new Cache(2 << 20), RomKit.guard());
  }

  @Test
  public void everyImageHoldsTheSameTree() throws Exception {
    List<String> want = Arrays.asList(new String(RomKit.res("tree.txt"), StandardCharsets.UTF_8).trim().split("\n"));
    for (String n : IMAGES) {
      byte[] b = RomKit.res(n + ".xz");
      RomFs f = fs(b);
      assertEquals("f2fs", f.type());
      assertEquals(4096, f.blockSize());
      assertTrue(n, f.fsBytes() > 0 && f.fsBytes() <= b.length);
      List<String> got = RomKit.tree(f);
      for (int i = 0; i < Math.min(want.size(), got.size()); i++) assertEquals(n, want.get(i), got.get(i));
      assertEquals(n, want.size(), got.size());
    }
  }

  @Test
  public void readsFromTheMiddle() throws Exception {
    byte[] text = RomKit.text(2, 70001);
    Random r = new Random(1);
    for (String n : new String[] {"f2fs.img", "f2fs-lz4.img"}) {
      RomTree t = new RomTree(RomKit.guard());
      t.mount("/", fs(RomKit.res(n + ".xz")));
      Src s = t.open("/data/text");
      for (int i = 0; i < 60; i++) {
        int a = r.nextInt(text.length), len = r.nextInt(text.length - a);
        assertArrayEquals(n, Arrays.copyOfRange(text, a, a + len), s.bytes(a, len));
      }
    }
  }

  /** 大文件的块号要从下一层、再下一层的表里找 */
  @Test
  public void bigFiles() throws Exception {
    for (String n : new String[] {"f2fs-big.img", "f2fs-bigz.img"}) {
      RomTree t = new RomTree(RomKit.guard());
      t.mount("/", fs(RomKit.res(n + ".xz")));
      Src s = t.open("/big");
      assertEquals(4200 * 4096, s.size());
      for (int i = 0; i < 4200; i++) assertEquals(String.format("%08d", i), new String(s.bytes(i * 4096L + 4088, 8), StandardCharsets.US_ASCII));
    }
  }

  private static int big(RomFs f) throws IOException {
    for (RomFs.Ent e : f.list(f.rootIno())) if (e.name.equals("big")) return (int) e.ino;
    throw new AssertionError();
  }

  /** 这个文件的第一个块号写在镜像的哪里 */
  private static int addrs(byte[] b, int ino) {
    for (int p = Src.le32(b, 1024 + 92) * 4096; p < b.length; p += 4096)
      if (Src.le32(b, p + 4072) == ino && Src.le32(b, p + 4076) == ino) return p + 360 + Src.le16(b, p + 360);
    throw new AssertionError();
  }

  /** 压缩的一簇：写着的长度超出去、解出来不够一簇，都是坏了 */
  @Test
  public void brokenClusters() throws Exception {
    byte[] b = RomKit.res("f2fs-bigz.img.xz");
    RomFs f = fs(b);
    int ino = big(f), a = addrs(b, ino);
    assertEquals(-2, Src.le32(b, a));
    int z = Src.le32(b, a + 4) * 4096;
    java.nio.ByteBuffer o = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    o.put(z + 24, (byte) 0xa0);  // 十个字节，原样放着
    for (int len : new int[] {11, 0, -1, 4096, 1 << 30}) {
      o.putInt(z, len);
      f = fs(b);
      try {
        f.data(f.node(ino)).bytes(0, 8);
        throw new AssertionError(len);
      } catch (RomException e) {
        assertEquals(RomException.Kind.BROKEN, e.kind);
      }
      assertEquals("00000004", new String(f.data(f.node(ino)).bytes(4 * 4096, 8), StandardCharsets.US_ASCII));
    }
  }

  /** 没写过的块读出来是零；块号指到数据区外面的是坏了 */
  @Test
  public void holesAreZero() throws Exception {
    byte[] b = RomKit.res("f2fs-big.img.xz");
    RomFs f = fs(b);
    int ino = big(f), a = addrs(b, ino);
    java.nio.ByteBuffer o = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    o.putInt(a + 12, 0).putInt(a + 16, -1).putInt(a + 20, 5);
    f = fs(b);
    Src s = f.data(f.node(ino));
    byte[] got = s.bytes(2 * 4096, 3 * 4096);
    assertEquals("00000002", new String(got, 0, 8, StandardCharsets.US_ASCII));
    assertArrayEquals(new byte[8192], Arrays.copyOfRange(got, 4096, 3 * 4096));
    try {
      s.bytes(5 * 4096, 8);
      throw new AssertionError();
    } catch (RomException e) {
      assertEquals(RomException.Kind.BROKEN, e.kind);
    }
  }

  /** 两份检查点：新的那份没写完就用旧的；都不行就说坏了 */
  @Test
  public void brokenCheckpointFallsBack() throws Exception {
    byte[] b = RomKit.res("f2fs-old.img.xz");
    List<String> was = RomKit.tree(fs(b));
    int cp = Src.le32(b, 1024 + 76) * 4096;
    byte[] x = b.clone();
    x[cp] ^= 1;
    assertEquals(was, RomKit.tree(fs(x)));
    // 两份都写完了：用新的那份，旧的里面写着什么都不看
    java.nio.ByteBuffer o = java.nio.ByteBuffer.wrap(x).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    for (int k = 0; k < 2; k++) {
      System.arraycopy(b, 0, x, 0, b.length);
      for (int i = 0; i < 2; i++) {
        int p = cp + i * 512 * 4096;
        long v = i == k ? 1000 : 900;
        o.putLong(p, v).putLong(p + (Src.le32(b, p + 136) - 1) * 4096, v);
        if (i != k) o.putInt(p + 160, -1);
      }
      assertEquals(was, RomKit.tree(fs(x)));
    }
    x = b.clone();
    x[cp] ^= 1;
    x[cp + 512 * 4096] ^= 1;
    try {
      fs(x);
      throw new AssertionError();
    } catch (RomException e) {
      assertEquals(RomException.Kind.BROKEN, e.kind);
    }
  }

  /** 文件号的表也有两份，用哪一份看检查点里的位图。做出来的镜像都用第一份，这里把它搬到第二份 */
  @Test
  public void theOtherCopyOfTheNodeTable() throws Exception {
    byte[] b = RomKit.res("f2fs-old.img.xz"), x = b.clone();
    int cp = Src.le32(b, 1024 + 76) * 4096, nat = Src.le32(b, 1024 + 84) * 4096, seg = 512 * 4096;
    for (int p = cp; p <= cp + seg; p += seg) {
      assertEquals(0, Src.le32(b, 1024 + 1664));
      int from = p + ((Src.le32(b, p + 132) & 0x400) != 0 ? 196 : 192 + Src.le32(b, p + 156)), len = Src.le32(b, p + 160);
      for (int i = 0; i < len; i++) assertEquals(0, x[from + i]);
      Arrays.fill(x, from, from + len, (byte) 0xff);
    }
    System.arraycopy(b, nat, x, nat + seg, seg);
    Arrays.fill(x, nat, nat + seg, (byte) 0);
    assertEquals(RomKit.tree(fs(b)), RomKit.tree(fs(x)));
  }

  /** 还没写回表里的几项记在检查点里：先看那里。做出来的镜像里是空的，这里从表里挪几项过去 */
  @Test
  public void theJournalGoesFirst() throws Exception {
    for (boolean small : new boolean[] {false, true}) {
      byte[] b = RomKit.res("f2fs-old.img.xz"), x = b.clone();
      java.nio.ByteBuffer o = java.nio.ByteBuffer.wrap(x).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      int cp = Src.le32(b, 1024 + 76) * 4096, nat = Src.le32(b, 1024 + 84) * 4096, root = Src.le32(b, 1024 + 96), n = 0;
      for (int nid = root; n < 20; nid++, n++) {
        int e = nat + nid / 455 * 4096 + nid % 455 * 9;
        for (int i = 0; i < 2; i++) {
          int p = cp + i * 512 * 4096, flags = Src.le32(b, p + 132) & ~4 | (small ? 4 : 0);
          o.putInt(p + 132, flags);
          int j = small ? p + Src.le32(b, p + 140) * 4096 : p + (Src.le32(b, p + 136) - ((flags & 1) != 0 ? 7 : 4)) * 4096 + 3584;
          o.putShort(j, (short) (n + 1));
          o.putInt(j + 2 + n * 13, nid);
          o.putInt(j + 2 + n * 13 + 9, Src.le32(b, e + 5));
        }
        Arrays.fill(x, e, e + 9, (byte) 0);
      }
      assertEquals(RomKit.tree(fs(b)), RomKit.tree(fs(x)));
    }
  }

  /** 改坏任意几个字节：只许报错或者读出别的内容 */
  @Test(timeout = 240000)
  public void brokenImagesNeverCrash() throws Exception {
    Random r = new Random(42);
    int refused = 0;
    for (String n : new String[] {"f2fs-lz4.img", "f2fs.img"}) {
      byte[] ok = RomKit.res(n + ".xz");
      int used = 0;
      int[] at = new int[1 << 20];  // 有东西的地方很少：挑这些改
      for (int i = 0; i < ok.length && used < at.length; i++) if (ok[i] != 0) at[used++] = i;
      for (int i = 0; i < 150; i++) {
        byte[] b = ok.clone();
        for (int k = 0; k < 1 + i % 6; k++) {
          int p = i % 3 == 0 ? 1024 + r.nextInt(112) : i % 3 == 1 ? 512 * 4096 + r.nextInt(220) : at[r.nextInt(used)];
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
    assertTrue("一次都没拒绝", refused > 50);
  }
}
