package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;

/** LZ4：裸块（写满 want 字节就停，EROFS 常常只要前面一段），和顺着读的两种文件格式（{@link Stream}） */
final class Lz4 {
  private Lz4() {}

  /** 返回写了多少；输入用完了可能比 want 少 */
  static int decode(byte[] in, int ip, int end, byte[] out, int want) throws IOException {
    return decode(in, ip, end, out, 0, want);
  }

  /** 从 out[op] 接着写，前面的是能往回抄的内容。返回写到了哪里 */
  static int decode(byte[] in, int ip, int end, byte[] out, int op, int want) throws IOException {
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

  static final int FRAME = 0x184d2204, LEGACY = 0x184c2102;

  /**
   * lz4 的文件：标准的帧（块之间可以互相引用），和老的「lz4 -l」。几个接在一起的也行。带着校验的都查。
   * 最多占两块加 64 KB，一块最大 8 MB。
   */
  static final class Stream extends InputStream {
    private static final int HIST = 1 << 16, OLD = 8 << 20;
    private final InputStream in;
    private final Guard g;
    private byte[] z = new byte[0], out = new byte[0];
    /** 已经读出来的 4 个字节：老格式没有结尾，读到下一个文件头才知道完了 */
    private int ahead;
    private boolean has, over, old, linked, blockSum, sum, started;
    private int max, at, end;
    private long left = -1;
    private XxHash hash;

    Stream(InputStream in, Guard g) {
      this.in = in;
      this.g = g;
    }

    @Override
    public int read() throws IOException {
      return fill() ? out[at++] & 0xff : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (!fill()) return -1;
      int n = Math.min(len, end - at);
      System.arraycopy(out, at, b, off, n);
      at += n;
      return n;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }

    /** 4 个字节；正好到头是 false */
    private boolean word() throws IOException {
      if (has) return true;
      byte[] b = new byte[4];
      int n = Unpack.full(in, b, 0, 4);
      if (n == 0) return false;
      if (n < 4) throw RomException.broken("LZ4");
      ahead = Src.le32(b, 0);
      return has = true;
    }

    private int take() throws IOException {
      if (!word()) throw RomException.broken("LZ4");
      has = false;
      return ahead;
    }

    private boolean fill() throws IOException {
      while (at == end) {
        g.tick();
        if (over) return false;
        if (!started) {
          head();
          continue;
        }
        if (old ? oldBlock() : block()) continue;
        started = false;
      }
      return true;
    }

    private void head() throws IOException {
      if (!word()) {
        over = true;
        return;
      }
      int m = take();
      if (m >>> 4 == 0x184d2a5) {  // 可以跳过的一段
        Unpack.skip(in, take() & 0xffffffffL);
        return;
      }
      old = m == LEGACY;
      if (!old && m != FRAME) throw RomException.broken("LZ4");
      started = true;
      if (old) {
        room(0, OLD);
        return;
      }
      byte[] h = new byte[15];
      Unpack.must(in, h, 0, 2);
      int f = h[0] & 0xff, n = 2 + ((f & 8) != 0 ? 8 : 0) + (f & 1) * 4, bs = h[1] >> 4 & 7;
      if (f >> 6 != 1 || (f & 2) != 0 || bs < 4) throw RomException.broken("LZ4");
      if ((f & 1) != 0) throw RomException.unsupported("用了带字典的 lz4，不会解");
      Unpack.must(in, h, 2, n - 2 + 1);
      if ((XxHash.of32(h, 0, n) >> 8 & 0xff) != (h[n] & 0xff)) throw RomException.broken("LZ4 的校验");
      linked = (f & 32) == 0;
      blockSum = (f & 16) != 0;
      sum = (f & 4) != 0;
      left = (f & 8) != 0 ? Src.le64(h, 2) : -1;
      hash = sum ? new XxHash(false) : null;
      room(HIST, 1 << 8 + 2 * bs);
      at = end = 0;
    }

    private void room(int hist, int block) {
      max = block;
      if (out.length < hist + block) out = new byte[hist + block];
    }

    private void load(int n) throws IOException {
      if (z.length < n) z = new byte[n];
      Unpack.must(in, z, 0, n);
    }

    private boolean block() throws IOException {
      int s = take(), n = s & 0x7fffffff;
      if (n == 0) {
        if (sum && take() != (int) hash.value()) throw RomException.broken("LZ4 的校验");
        if (left > 0) throw RomException.broken("LZ4");
        return false;
      }
      if (n > max) throw RomException.broken("LZ4");
      load(n);
      if (blockSum && take() != XxHash.of32(z, 0, n)) throw RomException.broken("LZ4 的校验");
      int keep = linked ? Math.min(HIST, end) : 0;  // 后一块会引用前面 64 KB
      System.arraycopy(out, end - keep, out, 0, keep);
      if (s < 0) System.arraycopy(z, 0, out, keep, n);
      at = keep;
      end = s < 0 ? keep + n : decode(z, 0, n, out, keep, keep + max);
      if (sum) hash.update(out, at, end - at);
      if (left >= 0 && (left -= end - at) < 0) throw RomException.broken("LZ4");
      return true;
    }

    private boolean oldBlock() throws IOException {
      if (!word() || ahead == LEGACY || ahead == FRAME) return false;
      int n = take();
      if (n <= 0 || n > OLD + OLD / 255 + 16) throw RomException.broken("LZ4");
      load(n);
      at = 0;
      end = decode(z, 0, n, out, 0, OLD);
      return true;
    }
  }
}
