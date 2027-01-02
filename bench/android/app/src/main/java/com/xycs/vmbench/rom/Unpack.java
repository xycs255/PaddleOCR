package com.xycs.vmbench.rom;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** 顺着读的压缩：只凭开头的字节认是哪一种，包一层解开的流。包坏了统一抛 {@link RomException} */
final class Unpack {
  private Unpack() {}

  /** 认格式时先看这么多。{@link #head} 展开稀疏镜像的开头也靠它 */
  static final int PEEK = 1 << 16;

  /** 一层压缩，里面只有一个东西 */
  enum Kind { NONE, GZIP, XZ, BZIP2, LZ4, ZSTD }

  /** 压缩的是哪一种。brotli 没有开头的标记，只能由名字说，见 {@link #brotli} */
  static Kind kind(byte[] h) {
    if (starts(h, 0x1f, 0x8b, 8)) return Kind.GZIP;
    if (starts(h, 0xfd, '7', 'z', 'X', 'Z', 0)) return Kind.XZ;
    if (starts(h, 'B', 'Z', 'h') && h.length > 3 && h[3] >= '1' && h[3] <= '9') return Kind.BZIP2;
    if (starts(h, 0x04, 0x22, 0x4d, 0x18) || starts(h, 0x02, 0x21, 0x4c, 0x18)) return Kind.LZ4;
    if (starts(h, 0x28, 0xb5, 0x2f, 0xfd)) return Kind.ZSTD;
    return Kind.NONE;
  }

  static boolean starts(byte[] h, int... v) {
    if (h.length < v.length) return false;
    for (int i = 0; i < v.length; i++) if ((h[i] & 0xff) != v[i]) return false;
    return true;
  }

  static InputStream open(Kind k, InputStream in, Guard g) throws IOException {
    try {
      switch (k) {
        case GZIP:
          return tame(new java.util.zip.GZIPInputStream(in, 1 << 16), "gzip");
        case XZ:
          return tame(new org.tukaani.xz.XZInputStream(in, room()), "xz");
        case BZIP2:
          return tame(new org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(in, true), "bzip2");
        case LZ4:
          return tame(new Lz4.Stream(in, g), "lz4");
        case ZSTD:
          return tame(new Zstd.Stream(in, g), "zstd");
        default:
          return in;
      }
    } catch (RomException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw broken(e, k.name().toLowerCase(java.util.Locale.ROOT));
    }
  }

  /** 老式卡刷包里的 .new.dat.br */
  static InputStream brotli(InputStream in) throws IOException {
    try {
      return tame(new org.brotli.dec.BrotliInputStream(in, 1 << 16), "brotli");
    } catch (RomException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw broken(e, "brotli");
    }
  }

  /** 给别人的解压器当上限，KB：手机给 App 的内存里还剩多少 */
  static int room() {
    return (int) Math.max(8 << 10, Math.min(1 << 20, (spare() >> 10) - (16 << 10)));
  }

  private static long spare() {
    Runtime r = Runtime.getRuntime();
    return r.maxMemory() - r.totalMemory() + r.freeMemory();
  }

  static void memory(long need) throws RomException {
    if (need > spare() - (8 << 20)) throw tooMuch();
  }

  static RomException tooMuch() {
    return RomException.big("解压要的内存太多，请先在电脑上解压");
  }

  private static RomException broken(Throwable e, String what) {
    for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof RomException) return (RomException) t;  // 里面那一层说得更准，取消也在这里
    if (e instanceof org.tukaani.xz.MemoryLimitException || e instanceof org.apache.commons.compress.MemoryLimitException) return tooMuch();
    return RomException.broken(what);
  }

  /** 解压器碰到坏数据什么都抛：统一成「包里的数据不对」 */
  static InputStream tame(InputStream in, String what) {
    return new FilterInputStream(in) {
      @Override
      public int read() throws IOException {
        try {
          return in.read();
        } catch (IOException | RuntimeException e) {
          throw broken(e, what);
        }
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        try {
          return in.read(b, off, len);
        } catch (IOException | RuntimeException e) {
          throw broken(e, what);
        }
      }

      @Override
      public long skip(long n) throws IOException {
        return Unpack.some(this, n);
      }

      @Override
      public boolean markSupported() {
        return false;
      }
    };
  }

  // ---- 读 ----

  /** 读满 len 字节；到头了就少给 */
  static int full(InputStream in, byte[] b, int off, int len) throws IOException {
    int n = 0;
    for (int r; n < len && (r = in.read(b, off + n, len - n)) >= 0; ) n += r;
    return n;
  }

  static void must(InputStream in, byte[] b, int off, int len) throws IOException {
    if (full(in, b, off, len) < len) throw RomException.broken("提前结束了");
  }

  private static final int SKIP = 1 << 16;

  private static long some(InputStream in, long n) throws IOException {
    if (n <= 0) return 0;
    return Math.max(0, in.read(new byte[(int) Math.min(SKIP, n)]));
  }

  /** 正好跳过 n 字节 */
  static void skip(InputStream in, long n) throws IOException {
    byte[] b = new byte[(int) Math.min(SKIP, Math.max(1, n))];
    while (n > 0) {
      int r = in.read(b, 0, (int) Math.min(b.length, n));
      if (r < 0) throw RomException.broken("提前结束了");
      n -= r;
    }
  }

  /** 读到头：压缩格式的校验都在最后 */
  static void drain(InputStream in, Guard g) throws IOException {
    byte[] b = new byte[SKIP];
    while (in.read(b) >= 0) g.tick();
  }

  static BufferedInputStream buffer(InputStream in) {
    return in instanceof BufferedInputStream ? (BufferedInputStream) in : new BufferedInputStream(in, PEEK);
  }

  /** 看开头，不往前走 */
  static byte[] peek(BufferedInputStream in) throws IOException {
    in.mark(PEEK);
    byte[] b = new byte[PEEK];
    int n = full(in, b, 0, PEEK);
    in.reset();
    return java.util.Arrays.copyOf(b, n);
  }

  // ---- 开头装着什么 ----

  /** 镜像展开以后的开头：不是稀疏的就是它自己，稀疏的把前几段展开。展不开给空的 */
  static byte[] head(byte[] h) {
    if (h.length < 28 || Src.le32(h, 0) != SparseSrc.MAGIC) return h;
    int p = Src.le16(h, 8), ch = Src.le16(h, 10), n = 0;
    long blk = Src.u32(h, 12);
    byte[] o = new byte[PEEK];
    if (p < 28 || ch < 12 || blk == 0 || blk > 1 << 20) return new byte[0];
    while (n < o.length && p + ch + 4 <= h.length) {
      int type = Src.le16(h, p);
      long cnt = Src.u32(h, p + 4) * blk, total = Src.u32(h, p + 8);
      int k = (int) Math.min(cnt, o.length - n);
      if (type == 0xcac1) {
        k = Math.min(k, h.length - p - ch);
        System.arraycopy(h, p + ch, o, n, k);
      } else if (type == 0xcac2) {
        for (int i = 0; i < k; i++) o[n + i] = h[p + ch + (i & 3)];
      } else if (type == 0xcac4) {
        k = 0;
      } else if (type != 0xcac3) {
        break;
      }
      n += k;
      if (total < ch || total > h.length - p) break;
      p += (int) total;
    }
    return java.util.Arrays.copyOf(o, n);
  }

  static boolean isSuper(byte[] h) {
    return h.length >= 4100 && Src.le32(h, 4096) == SuperImg.GEOMETRY;
  }

  static boolean isGpt(byte[] h) {
    return h.length >= 520 && Src.le64(h, 512) == 0x5452415020494645L;
  }

  /** 是哪种文件系统；不是的是空的 */
  static String fs(byte[] h) throws IOException {
    return RomFs.kind(Src.of(h));
  }
}
