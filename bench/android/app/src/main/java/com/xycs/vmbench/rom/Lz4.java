package com.xycs.vmbench.rom;

import java.io.IOException;

/** LZ4 裸块。写满 want 字节就停（EROFS 常常只要前面一段） */
final class Lz4 {
  private Lz4() {}

  /** 返回写了多少；输入用完了可能比 want 少 */
  static int decode(byte[] in, int ip, int end, byte[] out, int want) throws IOException {
    int op = 0;
    while (ip < end && op < want) {
      int tok = in[ip++] & 0xff, lit = tok >>> 4;
      if (lit == 15) {
        int v;
        do {
          if (ip >= end) throw RomException.broken("LZ4");
          v = in[ip++] & 0xff;
          lit += v;
          if (lit < 0) throw RomException.broken("LZ4");
        } while (v == 255);
      }
      int n = Math.min(lit, want - op);
      if (n > end - ip) throw RomException.broken("LZ4");
      System.arraycopy(in, ip, out, op, n);
      op += n;
      ip += n;
      if (op == want || ip == end) break;
      if (end - ip < 2) throw RomException.broken("LZ4");
      int dist = Src.le16(in, ip);
      ip += 2;
      if (dist == 0 || dist > op) throw RomException.broken("LZ4");
      int len = tok & 15;
      if (len == 15) {
        int v;
        do {
          if (ip >= end) throw RomException.broken("LZ4");
          v = in[ip++] & 0xff;
          len += v;
          if (len < 0) throw RomException.broken("LZ4");
        } while (v == 255);
      }
      len = (int) Math.min((long) len + 4, want - op);
      copy(out, op, dist, len);
      op += len;
    }
    return op;
  }

  /** 从前面 dist 处拷 len 字节，两段可以重叠 */
  static void copy(byte[] b, int op, int dist, int len) {
    if (dist >= len) System.arraycopy(b, op - dist, b, op, len);
    else for (int i = 0; i < len; i++) b[op + i] = b[op - dist + i];
  }
}
