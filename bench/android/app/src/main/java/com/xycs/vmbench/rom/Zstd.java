package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;

/**
 * Zstandard 解压（RFC 8878），照格式文档写的，不带字典。安卓系统和 App 现有的库都没有纯 Java 的。
 * {@link #decode}：输出整个放在一个数组里，写满 want 字节就停，所以窗口不另占内存。校验码不查：外面有 SHA-256。
 * {@link Stream}：顺着读多大的文件都行，要占一个窗口多一点的内存；校验码要查。
 */
final class Zstd {
  static final int MAGIC = 0xfd2fb528;
  private static final int BLOCK = 1 << 17;

  private static final int[] LL_BASE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40,
      48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};
  private static final int[] LL_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10,
      11, 12, 13, 14, 15, 16};
  private static final int[] ML_BASE = new int[53];
  private static final int[] ML_BITS = new int[53];
  private static final int[] LL_FREQ = {4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1,
      1, -1, -1, -1, -1};
  private static final int[] OF_FREQ = {1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1};
  private static final int[] ML_FREQ = new int[53];

  static {
    int[] base = {35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539};
    int[] bits = {1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    for (int i = 0; i < 32; i++) ML_BASE[i] = i + 3;
    System.arraycopy(base, 0, ML_BASE, 32, 21);
    System.arraycopy(bits, 0, ML_BITS, 32, 21);
    int[] head = {1, 4, 3, 2, 2, 2, 2, 2, 2};
    for (int i = 0; i < 53; i++) ML_FREQ[i] = i < 9 ? head[i] : i < 46 ? 1 : -1;
  }

  /** 一张状态表 */
  private static final class Fse {
    int log;
    byte[] sym, bits;
    int[] base;

    static Fse one(int s) {
      Fse t = new Fse();
      t.sym = new byte[] {(byte) s};
      t.bits = new byte[1];
      t.base = new int[1];
      return t;
    }

    static Fse of(int[] freq, int n, int log) throws IOException {
      int size = 1 << log, high = size;
      Fse t = new Fse();
      t.log = log;
      t.sym = new byte[size];
      t.bits = new byte[size];
      t.base = new int[size];
      int[] next = new int[n];
      for (int s = 0; s < n; s++) {
        if (freq[s] != -1) continue;
        t.sym[--high] = (byte) s;
        next[s] = 1;
      }
      int step = (size >> 1) + (size >> 3) + 3, pos = 0;
      for (int s = 0; s < n; s++) {
        if (freq[s] <= 0) continue;
        next[s] = freq[s];
        for (int i = 0; i < freq[s]; i++) {
          t.sym[pos] = (byte) s;
          do pos = (pos + step) & (size - 1);
          while (pos >= high);
        }
      }
      if (pos != 0) throw bad();
      for (int i = 0; i < size; i++) {
        int x = next[t.sym[i] & 0xff]++, b = log - (31 - Integer.numberOfLeadingZeros(x));
        t.bits[i] = (byte) b;
        t.base[i] = (x << b) - size;
      }
      return t;
    }
  }

  /** 从后往前读的位流。读过头得到的是 0，off 变成负数 */
  private static final class Back {
    final byte[] b;
    final int from;
    long off;

    Back(byte[] b, int from, int len) throws IOException {
      if (len <= 0 || b[from + len - 1] == 0) throw bad();
      this.b = b;
      this.from = from;
      off = len * 8L - 8 + (31 - Integer.numberOfLeadingZeros(b[from + len - 1] & 0xff));
    }

    int read(int n) {
      if (n == 0) return 0;
      off -= n;
      long p = off;
      int skip = 0;
      if (p < 0) {
        if (p + n <= 0) return 0;
        skip = (int) -p;
        n -= skip;
        p = 0;
      }
      int at = from + (int) (p >> 3), sh = (int) (p & 7), need = (sh + n + 7) >> 3;
      long v = 0;
      for (int i = 0; i < need; i++) v |= (b[at + i] & 0xffL) << (8 * i);
      return (int) ((v >>> sh & (1L << n) - 1) << skip);
    }
  }

  private byte[] in, out;
  private final Guard g;
  private int want;
  private int ip, end, op;

  private final byte[] lit = new byte[BLOCK];
  private int litLen;
  private byte[] hufSym, hufBits;
  private int hufLog;
  private Fse ll, of, ml;
  private int rep0, rep1, rep2;

  private Zstd(byte[] in, int off, int len, byte[] out, int want, Guard g) {
    this.g = g;
    this.in = in;
    ip = off;
    end = off + len;
    this.out = out;
    this.want = want;
  }

  private static IOException bad() {
    return RomException.broken("zstd");
  }

  /** 返回写了多少，最多 want */
  static int decode(byte[] in, int off, int len, byte[] out, int want, Guard g) throws IOException {
    try {
      Zstd z = new Zstd(in, off, len, out, want, g);
      while (z.op < want && z.end - z.ip >= 8) {
        int m = Src.le32(in, z.ip);
        if (m >>> 4 == 0x184d2a5) {  // 可以跳过的帧
          long n = Src.u32(in, z.ip + 4);
          if (n > z.end - z.ip - 8) throw bad();
          z.ip += 8 + (int) n;
          continue;
        }
        if (m != MAGIC) {
          if (z.op == 0) throw bad();
          break;
        }
        z.ip += 4;
        z.frame();
      }
      return z.op;
    } catch (IndexOutOfBoundsException | NegativeArraySizeException e) {
      throw bad();
    }
  }

  private int u8() throws IOException {
    if (ip >= end) throw bad();
    return in[ip++] & 0xff;
  }

  private void need(int n) throws IOException {
    if (n < 0 || n > end - ip) throw bad();
  }

  /** 一个新的帧：前面的表和偏移都不算数了 */
  private void fresh() {
    ll = of = ml = null;
    hufSym = null;
    rep0 = 1;
    rep1 = 4;
    rep2 = 8;
  }

  private void frame() throws IOException {
    int d = u8(), fcs = d >> 6;
    boolean single = (d & 0x20) != 0;
    if ((d & 8) != 0) throw bad();
    int[] ids = {0, 1, 2, 4};
    if ((d & 3) != 0) throw RomException.unsupported("用了带字典的 zstd，现在不会解");
    int skip = (single ? 0 : 1) + ids[d & 3] + (fcs == 0 ? single ? 1 : 0 : 1 << fcs);
    need(skip);
    ip += skip;
    fresh();
    boolean last = false;
    while (!last) {
      g.tick();
      need(3);
      int h = in[ip] & 0xff | (in[ip + 1] & 0xff) << 8 | (in[ip + 2] & 0xff) << 16;
      ip += 3;
      last = (h & 1) != 0;
      int type = h >> 1 & 3, n = h >> 3;
      if (type != 0 && type != 1 && n > BLOCK) throw bad();
      if (type == 0) {
        need(n);
        int k = Math.min(n, want - op);
        System.arraycopy(in, ip, out, op, k);
        op += k;
        ip += n;
      } else if (type == 1) {
        byte v = (byte) u8();
        int k = Math.min(n, want - op);
        java.util.Arrays.fill(out, op, op + k, v);
        op += k;
      } else if (type == 2) {
        need(n);
        int stop = ip + n;
        block(stop);
        ip = stop;
      } else {
        throw bad();
      }
      if (op == want) return;
    }
    if ((d & 4) != 0) {
      need(4);
      ip += 4;
    }
  }

  private void block(int stop) throws IOException {
    literals(stop);
    if (ip >= stop) throw bad();
    int n = in[ip++] & 0xff;
    if (n >= 128) {
      if (n < 255) {
        n = (n - 128 << 8) + (in[ip++] & 0xff);
      } else {
        n = Src.le16(in, ip) + 0x7f00;
        ip += 2;
      }
    }
    int lp = 0;
    if (n > 0) {
      int modes = in[ip++] & 0xff;
      ll = table(modes >> 6, LL_FREQ, 6, 9, 35, ll, stop);
      of = table(modes >> 4 & 3, OF_FREQ, 5, 8, 31, of, stop);
      ml = table(modes >> 2 & 3, ML_FREQ, 6, 9, 52, ml, stop);
      Back b = new Back(in, ip, stop - ip);
      int sl = b.read(ll.log), so = b.read(of.log), sm = b.read(ml.log);
      for (int i = 0; i < n; i++) {
        if (b.off < 0) throw bad();
        int oc = of.sym[so] & 0xff, lc = ll.sym[sl] & 0xff, mc = ml.sym[sm] & 0xff;
        long ov = (1L << oc) + (b.read(oc) & 0xffffffffL);
        int mlen = ML_BASE[mc] + b.read(ML_BITS[mc]), llen = LL_BASE[lc] + b.read(LL_BITS[lc]);
        long dist;
        if (ov > 3) {
          dist = ov - 3;
          rep2 = rep1;
          rep1 = rep0;
        } else {
          int k = (int) ov - 1 + (llen == 0 ? 1 : 0);
          if (k == 0) {
            dist = rep0;
          } else {
            dist = k == 1 ? rep1 : k == 2 ? rep2 : rep0 - 1L;
            if (k > 1) rep2 = rep1;
            rep1 = rep0;
          }
        }
        if (dist <= 0 || dist > Integer.MAX_VALUE) throw bad();
        rep0 = (int) dist;
        if (llen > litLen - lp) throw bad();
        int k = Math.min(llen, want - op);
        System.arraycopy(lit, lp, out, op, k);
        lp += llen;
        op += k;
        if (op == want) return;
        if (dist > op) throw bad();
        k = Math.min(mlen, want - op);
        Lz4.copy(out, op, (int) dist, k);
        op += k;
        if (op == want) return;
        if (i + 1 < n) {
          sl = ll.base[sl] + b.read(ll.bits[sl]);
          sm = ml.base[sm] + b.read(ml.bits[sm]);
          so = of.base[so] + b.read(of.bits[so]);
        }
      }
      if (b.off != 0) throw bad();
    }
    int k = Math.min(litLen - lp, want - op);
    System.arraycopy(lit, lp, out, op, k);
    op += k;
  }

  private Fse table(int mode, int[] def, int defLog, int maxLog, int maxSym, Fse old, int stop) throws IOException {
    if (mode == 0) return Fse.of(def, def.length, defLog);
    if (mode == 1) {
      int s = in[ip++] & 0xff;
      if (s > maxSym) throw bad();
      return Fse.one(s);
    }
    if (mode == 2) return readFse(maxLog, maxSym, stop);
    if (old == null) throw bad();
    return old;
  }

  private Fse readFse(int maxLog, int maxSym, int stop) throws IOException {
    int log = (in[ip] & 15) + 5;
    if (log > maxLog) throw bad();
    long bit = ip * 8L + 4;
    int left = 1 << log, s = 0;
    int[] freq = new int[maxSym + 1];
    while (left > 0) {
      if (s > maxSym || bit >> 3 >= stop) throw bad();
      int n = 32 - Integer.numberOfLeadingZeros(left + 1);
      int v = fwd(bit, n), low = (1 << n - 1) - 1, th = (1 << n) - 1 - (left + 1);
      bit += n;
      if ((v & low) < th) {
        bit--;
        v &= low;
      } else if (v > low) {
        v -= th;
      }
      int p = v - 1;
      left -= Math.abs(p);
      freq[s++] = p;
      if (p == 0) {
        int r;
        do {
          r = fwd(bit, 2);
          bit += 2;
          s += r;
          if (s > maxSym + 1) throw bad();
        } while (r == 3);
      }
    }
    if (left != 0) throw bad();
    ip = (int) (bit + 7 >> 3);
    if (ip > stop) throw bad();
    return Fse.of(freq, s, log);
  }

  private int fwd(long bit, int n) {
    int at = (int) (bit >> 3), v = 0;
    for (int i = 0; i < 3 && at + i < in.length; i++) v |= (in[at + i] & 0xff) << 8 * i;
    return v >>> (bit & 7) & (1 << n) - 1;
  }

  private void literals(int stop) throws IOException {
    int b0 = in[ip] & 0xff, type = b0 & 3, sf = b0 >> 2 & 3;
    if (type < 2) {
      if ((sf & 1) == 0) {
        litLen = b0 >> 3;
        ip++;
      } else {
        int hb = sf == 1 ? 2 : 3;
        long v = Src.le16(in, ip) | (hb == 3 ? (in[ip + 2] & 0xffL) << 16 : 0);
        litLen = (int) (v >> 4);
        ip += hb;
      }
      if (litLen > BLOCK) throw bad();
      if (type == 1) {
        java.util.Arrays.fill(lit, 0, litLen, in[ip++]);
      } else {
        if (litLen > stop - ip) throw bad();
        System.arraycopy(in, ip, lit, 0, litLen);
        ip += litLen;
      }
      return;
    }
    int hb = sf < 2 ? 3 : sf + 2, bits = sf < 2 ? 10 : sf == 2 ? 14 : 18;
    if (hb > stop - ip) throw bad();
    long v = 0;
    for (int i = 0; i < hb; i++) v |= (in[ip + i] & 0xffL) << 8 * i;
    litLen = (int) (v >> 4 & (1 << bits) - 1);
    int size = (int) (v >> 4 + bits & (1 << bits) - 1);
    ip += hb;
    if (litLen > BLOCK || size > stop - ip) throw bad();
    int tail = ip + size;
    if (type == 2) huffTable(tail);
    else if (hufSym == null) throw bad();
    if (sf == 0) {
      huff(ip, tail - ip, 0, litLen);
    } else {
      if (tail - ip < 10) throw bad();
      int a = Src.le16(in, ip), b = Src.le16(in, ip + 2), c = Src.le16(in, ip + 4), p = ip + 6, each = (litLen + 3) / 4;
      if ((long) p + a + b + c >= tail || each * 3 > litLen) throw bad();
      huff(p, a, 0, each);
      huff(p + a, b, each, each);
      huff(p + a + b, c, each * 2, each);
      huff(p + a + b + c, tail - p - a - b - c, each * 3, litLen - each * 3);
    }
    ip = tail;
  }

  private void huffTable(int stop) throws IOException {
    int h = in[ip++] & 0xff, n = 0;
    byte[] w = new byte[256];
    if (h >= 128) {
      n = h - 127;
      if ((n + 1) / 2 > stop - ip) throw bad();
      for (int i = 0; i < n; i++) w[i] = (byte) ((i & 1) == 0 ? (in[ip + i / 2] & 0xff) >> 4 : in[ip + i / 2] & 15);
      ip += (n + 1) / 2;
    } else {
      int tail = ip + h;
      if (tail > stop) throw bad();
      Fse t = readFse(6, 255, tail);
      Back b = new Back(in, ip, tail - ip);
      int[] s = {b.read(t.log), b.read(t.log)};
      for (int i = 0; ; i ^= 1) {
        if (n >= 254) throw bad();
        w[n++] = t.sym[s[i]];
        s[i] = t.base[s[i]] + b.read(t.bits[s[i]]);
        if (b.off < 0) {
          w[n++] = t.sym[s[i ^ 1]];
          break;
        }
      }
      ip = tail;
    }
    int sum = 0;
    for (int i = 0; i < n; i++) {
      if (w[i] > 12) throw bad();
      if (w[i] > 0) sum += 1 << w[i] - 1;
    }
    if (sum == 0) throw bad();
    int log = 32 - Integer.numberOfLeadingZeros(sum), left = (1 << log) - sum;
    if (log > 11 || (left & left - 1) != 0) throw bad();
    w[n++] = (byte) (32 - Integer.numberOfLeadingZeros(left));
    int size = 1 << log, at = 0;
    byte[] sym = new byte[size], bits = new byte[size];
    for (int k = 1; k <= log; k++) {  // 权重小的（码长的）排在前面
      for (int i = 0; i < n; i++) {
        if (w[i] != k) continue;
        int len = 1 << k - 1;
        java.util.Arrays.fill(sym, at, at + len, (byte) i);
        java.util.Arrays.fill(bits, at, at + len, (byte) (log + 1 - k));
        at += len;
      }
    }
    if (at != size) throw bad();
    hufSym = sym;
    hufBits = bits;
    hufLog = log;
  }

  private void huff(int from, int len, int to, int n) throws IOException {
    Back b = new Back(in, from, len);
    int log = hufLog, mask = (1 << log) - 1, s = b.read(log);
    byte[] sym = hufSym, bits = hufBits;
    for (int i = 0; i < n; i++) {
      lit[to + i] = sym[s];
      int k = bits[s];
      s = (s << k) + b.read(k) & mask;
    }
    if (b.off != -log) throw bad();
  }

  /** 顺着读的 .zst 文件，几个帧接在一起的也行 */
  static final class Stream extends InputStream {
    /** 窗口最大认这么多：再大手机上放不下，默认的级别只有 2 MB */
    static final long MAX_WINDOW = 128L << 20;
    private final InputStream in;
    private final Zstd z;
    private final byte[] h = new byte[14];
    private boolean frame, last, sum;
    private int window, at;
    private long left;
    private XxHash hash;

    Stream(InputStream in, Guard g) {
      this.in = in;
      z = new Zstd(new byte[BLOCK], 0, 0, new byte[0], 0, g);
    }

    @Override
    public int read() throws IOException {
      return fill() ? z.out[at++] & 0xff : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (!fill()) return -1;
      int n = Math.min(len, z.op - at);
      System.arraycopy(z.out, at, b, off, n);
      at += n;
      return n;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }

    private boolean fill() throws IOException {
      try {
        while (at == z.op) {
          z.g.tick();
          if (!frame) {
            if (!head()) return false;
          } else if (last) {
            if (left > 0) throw bad();
            if (sum) {
              Unpack.must(in, h, 0, 4);
              if (Src.le32(h, 0) != (int) hash.value()) throw RomException.broken("zstd 的校验");
            }
            frame = false;
          } else {
            block();
          }
        }
        return true;
      } catch (IndexOutOfBoundsException | NegativeArraySizeException e) {
        throw bad();
      }
    }

    private boolean head() throws IOException {
      int n = Unpack.full(in, h, 0, 4);
      if (n == 0) return false;
      if (n < 4) throw bad();
      int m = Src.le32(h, 0);
      if (m >>> 4 == 0x184d2a5) {
        Unpack.must(in, h, 0, 4);
        Unpack.skip(in, Src.u32(h, 0));
        return true;
      }
      if (m != MAGIC) throw bad();
      Unpack.must(in, h, 0, 1);
      int d = h[0] & 0xff, fcs = d >> 6, size = fcs == 0 ? (d & 0x20) != 0 ? 1 : 0 : 1 << fcs;
      boolean single = (d & 0x20) != 0;
      if ((d & 8) != 0) throw bad();
      if ((d & 3) != 0) throw RomException.unsupported("用了带字典的 zstd，不会解");
      sum = (d & 4) != 0;
      long w = 0;
      if (!single) {
        Unpack.must(in, h, 0, 1);
        int e = h[0] & 0xff;
        w = 1L << 10 + (e >> 3);
        w += (w >> 3) * (e & 7);
      }
      java.util.Arrays.fill(h, 0, 8, (byte) 0);
      Unpack.must(in, h, 0, size);
      left = size == 0 ? -1 : Src.le64(h, 0) + (size == 2 ? 256 : 0);
      if (left < -1) throw bad();
      if (single) w = left;
      if (w > MAX_WINDOW) throw RomException.big("解压要的内存太多（zstd 窗口 " + (w >> 20) + " MB）");
      window = (int) w;
      int more = Math.max(1 << 20, Math.min(window, 16 << 20)), need = window + more;
      if (z.out.length < need) {
        Unpack.memory(need);
        z.out = null;
        z.out = new byte[need];
      }
      z.op = at = 0;
      z.want = z.out.length;
      z.fresh();
      hash = sum ? new XxHash(true) : null;
      frame = true;
      last = false;
      return true;
    }

    private void block() throws IOException {
      if (z.out.length - z.op < BLOCK) {  // 放不下一块了：只留窗口那么多
        int keep = Math.min(window, z.op);
        System.arraycopy(z.out, z.op - keep, z.out, 0, keep);
        z.op = at = keep;
      }
      Unpack.must(in, h, 0, 3);
      int v = h[0] & 0xff | (h[1] & 0xff) << 8 | (h[2] & 0xff) << 16, type = v >> 1 & 3, n = v >> 3, from = z.op;
      last = (v & 1) != 0;
      if (type == 3 || n > BLOCK) throw bad();
      if (type == 0) {
        Unpack.must(in, z.out, z.op, n);
        z.op += n;
      } else if (type == 1) {
        Unpack.must(in, h, 0, 1);
        java.util.Arrays.fill(z.out, z.op, z.op + n, h[0]);
        z.op += n;
      } else {
        Unpack.must(in, z.in, 0, n);
        z.ip = 0;
        z.end = n;
        z.block(n);
        if (z.op - from > BLOCK) throw bad();
      }
      if (sum) hash.update(z.out, from, z.op - from);
      if (left >= 0 && (left -= z.op - from) < 0) throw bad();
    }
  }
}
