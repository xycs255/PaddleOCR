package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** tar 的文件头：一项叫什么、多大。认的是头里的校验和，不看后缀；三星的 .tar.md5 末尾多一行，在结束标记后面，不用管 */
final class Tar {
  static final int BLOCK = 512;
  private static final int MAX_NAME = 1 << 16;

  /** 读够 512 字节；到头了是 null */
  interface Blocks {
    byte[] next() throws IOException;

    /** 说明用的小东西（长名字）的内容 */
    byte[] body(int len) throws IOException;
  }

  String name;
  long size;
  /** 是装东西的普通文件 */
  boolean file;
  private String longName;
  private long longSize = -1;

  static boolean is(byte[] h) {
    if (h.length < BLOCK || h[0] == 0) return false;
    long want = octal(h, 148, 8), sum = 0;
    for (int i = 0; i < BLOCK; i++) sum += i >= 148 && i < 156 ? 32 : h[i] & 0xff;
    return want > 0 && want == sum;
  }

  /** 数字：八进制的字，或者头一位是 1 的大端二进制（超过 8 GB 的）。看不懂是 -1 */
  static long octal(byte[] h, int at, int len) {
    long v = 0;
    if ((h[at] & 0x80) != 0) {
      if ((h[at] & 0x40) != 0) return -1;
      v = h[at] & 0x3f;
      for (int i = 1; i < len; i++) {
        if (v >>> 54 != 0) return -1;
        v = v << 8 | h[at + i] & 0xff;
      }
      return v;
    }
    int i = at, end = at + len;
    while (i < end && h[i] == ' ') i++;
    for (; i < end && h[i] >= '0' && h[i] <= '7'; i++) v = v << 3 | h[i] - '0';
    return v < 0 || i < end && h[i] != 0 && h[i] != ' ' ? -1 : v;
  }

  private static String text(byte[] h, int at, int len) {
    int n = 0;
    while (n < len && h[at + n] != 0) n++;
    return new String(h, at, n, StandardCharsets.UTF_8);
  }

  /** 下一项的头；完了是 false。读完它，数据就紧跟在后面，占 {@link #padded} 字节 */
  boolean next(Blocks in, Guard g) throws IOException {
    longName = null;
    longSize = -1;
    for (int i = 0; i < 64; i++) {
      g.tick();
      byte[] h = in.next();
      if (h == null || zero(h)) return false;
      if (!is(h)) throw RomException.broken("tar");
      long n = octal(h, 124, 12);
      if (n < 0) throw RomException.broken("tar");
      int type = h[156];
      if (type == 'L' || type == 'x' || type == 'g' || type == 'K') {
        if (n > MAX_NAME * 16L) throw RomException.broken("tar");
        byte[] b = in.body((int) n);
        if (type == 'L') longName = text(b, 0, b.length);
        else if (type == 'x') pax(b);
        continue;
      }
      name = text(h, 0, 100);
      if (text(h, 257, 5).equals("ustar") && h[262] == 0 && h[345] != 0) name = text(h, 345, 155) + "/" + name;
      if (longName != null) name = longName;
      if (name.length() > 1024) name = "";
      size = longSize >= 0 ? longSize : n;
      file = type == 0 || type == '0' || type == '7';
      if (!file && type >= '1' && type <= '6') size = 0;  // 链接、目录的头里有时也写着数
      return true;
    }
    throw RomException.broken("tar");
  }

  long padded() {
    return (size + BLOCK - 1) / BLOCK * BLOCK;
  }

  /** 「长度 名字=值」一行一条 */
  private void pax(byte[] b) throws IOException {
    for (int p = 0; p < b.length && b[p] != 0; ) {
      int q = p, n = 0;
      while (q < b.length && b[q] >= '0' && b[q] <= '9' && n < 1 << 24) n = n * 10 + b[q++] - '0';
      if (q >= b.length || b[q] != ' ' || n <= q - p + 1 || n > b.length - p) throw RomException.broken("tar");
      String s = new String(b, q + 1, n - (q - p) - 2, StandardCharsets.UTF_8);
      if (s.startsWith("path=")) longName = s.substring(5);
      else if (s.matches("size=\\d{1,18}")) longSize = Long.parseLong(s.substring(5));
      p += n;
    }
  }

  private static boolean zero(byte[] h) {
    for (byte x : h) if (x != 0) return false;
    return true;
  }

  /** 顺着读 */
  static Blocks of(final InputStream in) {
    return new Blocks() {
      @Override
      public byte[] next() throws IOException {
        byte[] b = new byte[BLOCK];
        int n = Unpack.full(in, b, 0, BLOCK);
        if (n > 0 && n < BLOCK) throw RomException.broken("tar");
        return n == 0 ? null : b;
      }

      @Override
      public byte[] body(int len) throws IOException {
        byte[] b = new byte[(len + BLOCK - 1) / BLOCK * BLOCK];
        Unpack.must(in, b, 0, b.length);
        return java.util.Arrays.copyOf(b, len);
      }
    };
  }
}
