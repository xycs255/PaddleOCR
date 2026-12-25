package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import org.junit.Test;

/** 加密盘的格式：和内核那份代码用同一个答案文件（OpenSSL 算的），再加分段、洞、密钥帧 */
public class DiskXtsTest {
  private static byte[] hex(String s) {
    byte[] b = new byte[s.length() / 2];
    for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    return b;
  }

  static String hex(byte[] b) {
    return String.format("%0" + b.length * 2 + "x", new BigInteger(1, b));
  }

  private static byte[] key(int seed) {
    byte[] k = new byte[DiskXts.KEY];
    new Random(seed).nextBytes(k);
    return k;
  }

  /** bench/native/testdata/vmxts.txt：vmxts.c 的测试也读它，所以两边的格式不会各走各的 */
  @Test public void sameAnswersAsTheKernel() throws Exception {
    File f = null;
    for (File d = new File("").getAbsoluteFile(); d != null && f == null; d = d.getParentFile()) {
      File t = new File(d, "bench/native/testdata/vmxts.txt");
      if (t.isFile()) f = t;
    }
    int data = 0, check = 0;
    for (String l : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n")) {
      String[] w = l.split(" ");
      if (w[0].equals("data")) {
        byte[] b = new byte[Integer.parseInt(w[3])];
        int s = Integer.parseInt(w[4]);
        for (int i = 0; i < b.length; i++) b[i] = (byte) (s + i * 131 + (i >> 8) * 7 + (i >> 12) * 29);
        byte[] was = b.clone();
        DiskXts x = new DiskXts(hex(w[1]));
        x.encrypt(b, 0, b.length, Long.parseLong(w[2]));
        assertEquals(l, w[5], hex(MessageDigest.getInstance("SHA-256").digest(b)));
        x.decrypt(b, 0, b.length, Long.parseLong(w[2]));
        assertArrayEquals(l, was, b);
        data++;
      } else if (w[0].equals("check")) {
        assertEquals(l, w[2], hex(Arrays.copyOfRange(DiskXts.frame(hex(w[1])), 80, 96)));
        check++;
      }
    }
    assertTrue(data >= 5 && check >= 5);
  }

  /** 任意 512 字节的一段单独做，和整个一起做一样；缓冲区里别的地方不动 */
  @Test public void sectorsStandAlone() throws Exception {
    Random r = new Random(5);
    byte[] all = new byte[5 * DiskXts.UNIT];
    r.nextBytes(all);
    DiskXts x = new DiskXts(key(1));
    long pos = 7L << 40;
    byte[] whole = all.clone();
    x.encrypt(whole, 0, whole.length, pos);
    for (int n = 0; n < 200; n++) {
      int a = r.nextInt(40), len = 1 + r.nextInt(40 - a);
      byte[] b = all.clone();
      x.encrypt(b, a * 512, len * 512, pos + a * 512);
      byte[] want = all.clone();
      System.arraycopy(whole, a * 512, want, a * 512, len * 512);
      assertArrayEquals(want, b);
      x.decrypt(b, a * 512, len * 512, pos + a * 512);
      assertArrayEquals(all, b);
    }
    byte[] other = all.clone();
    x.encrypt(other, 0, other.length, pos + DiskXts.UNIT);
    assertFalse("换个位置，密文不一样", Arrays.equals(whole, other));
    assertThrows(GeneralSecurityException.class, () -> x.encrypt(new byte[1024], 0, 512, 100));
    assertThrows(GeneralSecurityException.class, () -> x.encrypt(new byte[1024], 0, 100, 0));
    assertThrows(GeneralSecurityException.class, () -> new DiskXts(new byte[32]));
  }

  /** 读：整个扇区是零的就是洞；写：零照样加密 */
  @Test public void holesReadAsZero() throws Exception {
    DiskXts x = new DiskXts(key(2));
    byte[] b = new byte[3 * 512];
    x.encrypt(b, 0, b.length, 4096);
    for (int s = 0; s < 3; s++) assertFalse(Arrays.equals(new byte[512], Arrays.copyOfRange(b, s * 512, s * 512 + 512)));
    Arrays.fill(b, 512, 1024, (byte) 0);  // 中间那个挖成洞
    x.decrypt(b, 0, b.length, 4096);
    assertArrayEquals(new byte[3 * 512], b);
  }

  @Test public void theFrame() throws Exception {
    byte[] k = key(3), f = DiskXts.frame(k);
    assertEquals(96, f.length);
    assertEquals("VMUBDK1\n", new String(f, 0, 8, StandardCharsets.US_ASCII));
    assertEquals("6000000000000000", hex(Arrays.copyOfRange(f, 8, 16)));
    assertArrayEquals(k, Arrays.copyOfRange(f, 16, 80));
  }
}
