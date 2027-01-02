package com.xycs.vmbench.rom;

/** xxHash，照公开的格式说明写的。lz4 用 32 位的，zstd 用 64 位的。一段一段喂，顺着读的镜像靠它认坏包 */
final class XxHash {
  private static final int P1 = 0x9E3779B1, P2 = 0x85EBCA77, P3 = 0xC2B2AE3D, P4 = 0x27D4EB2F, P5 = 0x165667B1;
  private static final long Q1 = 0x9E3779B185EBCA87L, Q2 = 0xC2B2AE3D27D4EB4FL, Q3 = 0x165667B19E3779F9L, Q4 = 0x85EBCA77C2B2AE63L, Q5 = 0x27D4EB2F165667C5L;

  private final boolean wide;
  private final int lane;
  private final byte[] rest = new byte[32];
  private int have;
  private long all, a, b, c, d;

  XxHash(boolean wide) {
    this.wide = wide;
    lane = wide ? 32 : 16;
    a = wide ? Q1 + Q2 : P1 + P2;
    b = wide ? Q2 : P2;
    d = wide ? -Q1 : -P1;
  }

  static int of32(byte[] x, int off, int len) {
    XxHash h = new XxHash(false);
    h.update(x, off, len);
    return (int) h.value();
  }

  void update(byte[] x, int off, int len) {
    all += len;
    if (have > 0) {
      int n = Math.min(len, lane - have);
      System.arraycopy(x, off, rest, have, n);
      have += n;
      off += n;
      len -= n;
      if (have < lane) return;
      step(rest, 0);
      have = 0;
    }
    for (; len >= lane; off += lane, len -= lane) step(x, off);
    System.arraycopy(x, off, rest, 0, len);
    have = len;
  }

  private void step(byte[] x, int o) {
    if (wide) {
      a = round(a, Src.le64(x, o));
      b = round(b, Src.le64(x, o + 8));
      c = round(c, Src.le64(x, o + 16));
      d = round(d, Src.le64(x, o + 24));
    } else {
      a = Integer.rotateLeft((int) a + Src.le32(x, o) * P2, 13) * P1;
      b = Integer.rotateLeft((int) b + Src.le32(x, o + 4) * P2, 13) * P1;
      c = Integer.rotateLeft((int) c + Src.le32(x, o + 8) * P2, 13) * P1;
      d = Integer.rotateLeft((int) d + Src.le32(x, o + 12) * P2, 13) * P1;
    }
  }

  private static long round(long s, long v) {
    return Long.rotateLeft(s + v * Q2, 31) * Q1;
  }

  private static long merge(long h, long v) {
    return (h ^ round(0, v)) * Q1 + Q4;
  }

  /** 到现在为止的值。32 位的只看低 32 位 */
  long value() {
    return wide ? wide() : narrow();
  }

  private long wide() {
    long h = Q5;
    if (all >= 32) {
      h = Long.rotateLeft(a, 1) + Long.rotateLeft(b, 7) + Long.rotateLeft(c, 12) + Long.rotateLeft(d, 18);
      h = merge(merge(merge(merge(h, a), b), c), d);
    }
    h += all;
    int p = 0;
    for (; p + 8 <= have; p += 8) h = Long.rotateLeft(h ^ round(0, Src.le64(rest, p)), 27) * Q1 + Q4;
    if (p + 4 <= have) {
      h = Long.rotateLeft(h ^ Src.u32(rest, p) * Q1, 23) * Q2 + Q3;
      p += 4;
    }
    for (; p < have; p++) h = Long.rotateLeft(h ^ (rest[p] & 0xff) * Q5, 11) * Q1;
    h = (h ^ h >>> 33) * Q2;
    h = (h ^ h >>> 29) * Q3;
    return h ^ h >>> 32;
  }

  private int narrow() {
    int h = P5;
    if (all >= 16) h = Integer.rotateLeft((int) a, 1) + Integer.rotateLeft((int) b, 7) + Integer.rotateLeft((int) c, 12) + Integer.rotateLeft((int) d, 18);
    h += (int) all;
    int p = 0;
    for (; p + 4 <= have; p += 4) h = Integer.rotateLeft(h + Src.le32(rest, p) * P3, 17) * P4;
    for (; p < have; p++) h = Integer.rotateLeft(h + (rest[p] & 0xff) * P5, 11) * P1;
    h = (h ^ h >>> 15) * P2;
    h = (h ^ h >>> 13) * P3;
    return h ^ h >>> 16;
  }
}
