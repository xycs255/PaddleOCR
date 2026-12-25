package com.xycs.vmbench.rom;

import java.io.IOException;
import java.util.Arrays;

/** 安卓稀疏镜像（libsparse 的格式）当成展开后的盘来读，不真的展开。拆成几份的（super.img.0、.1……）叠在一起读 */
final class SparseSrc extends Src {
  static final int MAGIC = 0xed26ff3a;
  private static final int MAX_CHUNKS = 1 << 18;

  private final Src[] in;
  private final long size;
  private final int max;
  // 有数据的段，按位置排好：从哪开始、多长、在哪个文件的哪里；file 是 -1 时 at 是填充的 4 个字节
  private long[] start = new long[256], len = new long[256], at = new long[256];
  private int[] file = new int[256];
  private int n;

  static boolean is(Src s) throws IOException {
    return s.size() >= 28 && s.le32(0) == MAGIC;
  }

  SparseSrc(Src[] in, Guard g) throws IOException {
    this(in, g, MAX_CHUNKS);
  }

  /** max：最多记几段 */
  SparseSrc(Src[] in, Guard g, int max) throws IOException {
    this.max = max;
    this.in = in;
    long all = -1;
    for (int f = 0; f < in.length; f++) {
      Src s = in[f];
      byte[] h = s.bytes(0, 28);
      int fh = le16(h, 8), ch = le16(h, 10);
      long blk = u32(h, 12), blocks = u32(h, 16), chunks = u32(h, 20);
      if (le32(h, 0) != MAGIC || le16(h, 4) != 1 || fh < 28 || ch < 12 || blk == 0 || blk % 4 != 0 || blk > 1 << 20)
        throw RomException.broken("稀疏镜像的文件头");
      if (all >= 0 && all != blk * blocks) throw RomException.broken("几份稀疏镜像的大小对不上");
      all = blk * blocks;
      if (chunks > MAX_CHUNKS) throw RomException.big("稀疏镜像分的段太多");
      long p = fh, b = 0;
      for (long c = 0; c < chunks; c++) {
        if ((c & 255) == 0) g.tick();
        byte[] k = s.bytes(p, 12);
        int type = le16(k, 0);
        long cnt = u32(k, 4), total = u32(k, 8), data = total - ch;
        if (data < 0 || total > s.size() - p) throw RomException.broken("稀疏镜像不完整");
        if (type == 0xcac4) {  // 校验码，不占位置
          p += total;
          continue;
        }
        if (cnt > blocks - b) throw RomException.broken("稀疏镜像的段超出了总大小");
        if (type == 0xcac1) {
          if (data != cnt * blk) throw RomException.broken("稀疏镜像的段长度");
          add(b * blk, data, f, p + ch);
        } else if (type == 0xcac2) {
          if (data != 4) throw RomException.broken("稀疏镜像的填充段");
          add(b * blk, cnt * blk, -1, s.le32(p + ch) & 0xffffffffL);
        } else if (type != 0xcac3) {
          throw RomException.broken("稀疏镜像里有不认识的段");
        }
        b += cnt;
        p += total;
      }
    }
    size = Math.max(0, all);
    if (in.length > 1) sort();
  }

  int count() {
    return n;
  }

  private void add(long s, long l, int f, long a) throws IOException {
    if (l == 0) return;
    if (n >= max) throw RomException.big("稀疏镜像分的段太多");
    if (n == start.length) {
      start = Arrays.copyOf(start, n * 2);
      len = Arrays.copyOf(len, n * 2);
      at = Arrays.copyOf(at, n * 2);
      file = Arrays.copyOf(file, n * 2);
    }
    start[n] = s;
    len[n] = l;
    file[n] = f;
    at[n++] = a;
  }

  private void sort() throws IOException {
    Integer[] o = new Integer[n];
    for (int i = 0; i < n; i++) o[i] = i;
    final long[] st = start;
    Arrays.sort(o, (x, y) -> Long.compare(st[x], st[y]));
    long[] s = new long[n], l = new long[n], a = new long[n];
    int[] f = new int[n];
    for (int i = 0; i < n; i++) {
      s[i] = start[o[i]];
      l[i] = len[o[i]];
      a[i] = at[o[i]];
      f[i] = file[o[i]];
      if (i > 0 && s[i - 1] + l[i - 1] > s[i]) throw RomException.broken("几份稀疏镜像互相重叠");
    }
    start = s;
    len = l;
    at = a;
    file = f;
  }

  @Override
  long size() {
    return size;
  }

  @Override
  void at(long pos, byte[] b, int off, int want) throws IOException {
    int i = floor(start, n, pos);
    while (want > 0) {
      int k;
      if (i >= 0 && pos < start[i] + len[i]) {
        long in0 = pos - start[i];
        k = (int) Math.min(want, len[i] - in0);
        if (file[i] >= 0) in[file[i]].read(at[i] + in0, b, off, k);
        else for (int j = 0; j < k; j++) b[off + j] = (byte) (at[i] >>> 8 * (int) (in0 + j & 3));
      } else {  // 没给数据的地方当零
        long next = i + 1 < n ? start[i + 1] : size;
        k = (int) Math.min(want, next - pos);
        Arrays.fill(b, off, off + k, (byte) 0);
      }
      pos += k;
      off += k;
      want -= k;
      if (i + 1 < n && pos >= start[i + 1]) i++;
    }
  }
}
