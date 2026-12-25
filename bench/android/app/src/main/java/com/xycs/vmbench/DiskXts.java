package com.xycs.vmbench;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * 加密盘的格式，用 Java 的 AES/ECB 另写的一份：AES-256-XTS，4096 字节一个单元，单元号 = 位置 / 4096（128 位小端）。
 * 可以按 512 字节单独加解密；文件里整个扇区全是零的，读出来就是零。格式和内核、bench/native/vmxts.c 一样，说明在 android/docs/disk-crypt.md。
 *
 * <p>只给「磁盘加密测速」用：算交给内核的那一帧，测完以后核对几个扇区。它慢，平时读写磁盘的不是它。
 */
final class DiskXts {
  static final int KEY = 64, UNIT = 4096, SECTOR = 512, FRAME = 96;
  private static final byte[] MAGIC = {'V', 'M', 'U', 'B', 'D', 'K', '1', '\n'};

  private final Cipher enc, dec, twk;

  /** 前 32 字节是数据用的，后 32 字节是算 tweak 用的 */
  DiskXts(byte[] key) throws GeneralSecurityException {
    if (key.length != KEY) throw new GeneralSecurityException("密钥长度不对");
    enc = aes(Cipher.ENCRYPT_MODE, key, 0);
    dec = aes(Cipher.DECRYPT_MODE, key, 0);
    twk = aes(Cipher.ENCRYPT_MODE, key, 32);
  }

  private static Cipher aes(int mode, byte[] key, int at) throws GeneralSecurityException {
    Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
    c.init(mode, new SecretKeySpec(key, at, 32, "AES"));
    return c;
  }

  /** 交给内核的 96 字节：标记、长度、标志、密钥、核对值。用完调用的人自己清掉 */
  static byte[] frame(byte[] key) throws GeneralSecurityException {
    ByteBuffer b = ByteBuffer.allocate(FRAME).order(ByteOrder.LITTLE_ENDIAN);
    b.put(MAGIC).putInt(FRAME).putInt(0).put(key);
    // 核对值：最大的那个单元号，第一块 16 个零加密出来的样子。内核自己也算一遍，对不上就不开机
    byte[] t = new byte[16], x = new byte[16];
    Arrays.fill(t, 0, 8, (byte) 0xff);
    DiskXts k = new DiskXts(key);
    k.twk.doFinal(t, 0, 16, t, 0);
    k.enc.doFinal(t, 0, 16, x, 0);
    for (int i = 0; i < 16; i++) b.put((byte) (x[i] ^ t[i]));
    return b.array();
  }

  void encrypt(byte[] buf, int at, int len, long pos) throws GeneralSecurityException {
    run(enc, buf, at, len, pos, false);
  }

  void decrypt(byte[] buf, int at, int len, long pos) throws GeneralSecurityException {
    run(dec, buf, at, len, pos, true);
  }

  /** pos 是在盘上的位置；pos、len 都是 512 的倍数 */
  private void run(Cipher c, byte[] buf, int at, int len, long pos, boolean holes) throws GeneralSecurityException {
    if (((pos | len) & (SECTOR - 1)) != 0 || pos < 0) throw new GeneralSecurityException("位置或长度不是 512 的倍数");
    long[] t = new long[2];
    byte[] m = new byte[SECTOR];
    for (int done = 0; done < len; done += SECTOR) {
      long p = pos + done;
      int in = (int) (p % UNIT) / SECTOR, from = at + done;
      if (in == 0 || done == 0) {
        byte[] n = new byte[16];
        ByteBuffer b = ByteBuffer.wrap(n).order(ByteOrder.LITTLE_ENDIAN);
        b.putLong(0, p / UNIT);
        twk.doFinal(n, 0, 16, n, 0);
        t[0] = b.getLong(0);
        t[1] = b.getLong(8);
        for (int i = 0; i < in * (SECTOR / 16); i++) next(t);
      }
      ByteBuffer w = ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN);
      for (int i = 0; i < SECTOR; i += 16) {
        w.putLong(t[0]).putLong(t[1]);
        next(t);
      }
      if (holes && zero(buf, from)) continue;
      for (int i = 0; i < SECTOR; i++) buf[from + i] ^= m[i];
      byte[] o = c.doFinal(buf, from, SECTOR);
      for (int i = 0; i < SECTOR; i++) buf[from + i] = (byte) (o[i] ^ m[i]);
    }
  }

  /** tweak 乘 2 */
  private static void next(long[] t) {
    long c = t[1] >> 63 & 0x87;
    t[1] = t[1] << 1 | t[0] >>> 63;
    t[0] = t[0] << 1 ^ c;
  }

  private static boolean zero(byte[] b, int at) {
    for (int i = 0; i < SECTOR; i++) if (b[at + i] != 0) return false;
    return true;
  }
}
