package com.xycs.vmbench.rom;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * EROFS 只读（格式见内核 fs/erofs/erofs_fs.h 和 zmap.c）：两种 inode、平铺、内联尾巴、分块、压缩（完整索引和紧凑索引，
 * 大簇、内联尾簇、碎片、去重），压缩方法 lz4 / lzma / deflate / zstd。数据放在别的设备上的、48 位布局的不读。
 */
final class ErofsFs extends RomFs {
  static final int MAGIC = 0xe0f5e1e2;
  /** 一簇压缩前后的上限。内核的上限是压缩后 1 MB、解开 12 MB */
  static final int MAX_IN = 1 << 20, MAX_OUT = 16 << 20;
  private static final int MAX_CLUSTERS = 1 << 19;

  private static final class N extends Node {
    long nid, at, u;
    int layout, isize, xsize;

    long tail() {
      return at + isize + xsize;
    }
  }

  private final Src in;
  private final Cache cache;
  private final Guard g;
  private final int bits, blk, dirBlk, feature;
  private final long meta, xattrAt, root, packedNid, blocks;
  /** 压缩文件的索引放在 {@link #keep} 里，用它当主人，和目录分开 */
  private final Object maps = new Object();

  ErofsFs(Src in, Cache cache, Guard g) throws IOException {
    this.in = in;
    this.cache = cache;
    this.g = g;
    byte[] s = in.bytes(1024, 128);
    bits = s[12];
    if (bits < 9 || bits > 16) throw RomException.broken("EROFS 的块大小");
    blk = 1 << bits;
    feature = Src.le32(s, 80);
    if ((feature & ~0x7f) != 0) throw RomException.unsupported("EROFS 用了太新的功能（0x" + Integer.toHexString(feature) + "），现在不会读");
    int db = s[90];
    if (db < 0 || bits + db > 16) throw RomException.broken("EROFS 的目录块");
    dirBlk = blk << db;
    root = Src.le16(s, 14);
    meta = Src.u32(s, 40) << bits;
    xattrAt = Src.u32(s, 44) << bits;
    packedNid = Src.le64(s, 96);
    blocks = Src.u32(s, 36);
  }

  @Override
  String type() {
    return "erofs";
  }

  @Override
  int blockSize() {
    return blk;
  }

  @Override
  long fsBytes() {
    return blocks << bits;
  }

  @Override
  int inodeCrc(Node n) throws IOException {
    int len = ((N) n).isize;
    return DirectStore.crc(in.bytes(((N) n).at, len), 0, len);
  }

  @Override
  long rootIno() {
    return root;
  }

  @Override
  Node node(long nid) throws IOException {
    if (nid < 0 || nid > in.size() / 32) throw RomException.broken("EROFS 的文件号");
    N n = new N();
    n.nid = nid;
    n.at = meta + nid * 32;
    byte[] b = in.bytes(n.at, 32);
    int f = Src.le16(b, 0), xc = Src.le16(b, 2);
    n.layout = f >> 1 & 7;
    n.mode = Src.le16(b, 4);
    n.u = Src.u32(b, 16);
    n.isize = (f & 1) == 0 ? 32 : 64;
    n.size = (f & 1) == 0 ? Src.u32(b, 8) : Src.le64(b, 8);
    n.xsize = xc == 0 ? 0 : 12 + 4 * (xc - 1);
    if (n.layout > 4) throw RomException.unsupported("EROFS 的数据摆放方式不认识（" + n.layout + "）");
    if (n.size < 0) throw RomException.broken("EROFS 的文件大小");
    return n;
  }

  @Override
  Src data(Node node) throws IOException {
    final N n = (N) node;
    if (n.size == 0) return Src.of(new byte[0]);
    if (n.layout == 1 || n.layout == 3) {
      Z z = (Z) keep.get(maps, n.nid);
      if (z == null) {
        z = new Z(n);
        keep.put(maps, n.nid, z, 128 + z.start.length * 21L);
      }
      return z;
    }
    if (n.layout == 4) return chunks(n);
    final long tail = n.layout == 2 ? n.size - 1 >> bits << bits : n.size;  // 从哪开始是内联的
    return new Src() {
      @Override
      long size() {
        return n.size;
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        if (pos < tail) {
          int k = (int) Math.min(len, tail - pos);
          in.read((n.u << bits) + pos, b, off, k);
          pos += k;
          off += k;
          len -= k;
        }
        if (len > 0) in.read(n.tail() + pos - tail, b, off, len);
      }
    };
  }

  private Src chunks(final N n) throws IOException {
    int f = (int) n.u & 0xffff;
    final int cb = bits + (f & 0x1f), unit = (f & 0x20) != 0 ? 8 : 4;
    if ((f & ~0x3f) != 0) throw RomException.unsupported("EROFS 的分块方式不认识");
    if (cb > 40) throw RomException.broken("EROFS 的分块大小");
    final long table = (n.tail() + unit - 1) / unit * unit;
    return new Src() {
      @Override
      long size() {
        return n.size;
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
          byte[] e = in.bytes(table + (pos >> cb) * unit, unit);
          long in0 = pos & (1L << cb) - 1, a = Src.u32(e, unit - 4);
          int k = (int) Math.min(len, (1L << cb) - in0);
          if (a == 0xffffffffL) {
            Arrays.fill(b, off, off + k, (byte) 0);
          } else {
            if (unit == 8 && Src.le16(e, 2) != 0) throw RomException.unsupported("EROFS 的数据在另一个设备上，读不到");
            in.read((a << bits) + in0, b, off, k);
          }
          pos += k;
          off += k;
          len -= k;
        }
      }
    };
  }

  @Override
  List<Ent> readDir(Node node) throws IOException {
    N n = (N) node;
    byte[] all = data(n).bytes(0, (int) n.size);
    List<Ent> l = new ArrayList<>();
    for (int p = 0; p < all.length; p += dirBlk) {
      g.tick();
      int end = Math.min(all.length, p + dirBlk);
      if (end - p < 12) throw RomException.broken("EROFS 的目录");
      int first = Src.le16(all, p + 8), cnt = first / 12;
      if (cnt == 0 || first % 12 != 0 || first > end - p) throw RomException.broken("EROFS 的目录");
      for (int i = 0; i < cnt; i++) {
        int e = p + i * 12, a = p + Src.le16(all, e + 8), z = i + 1 < cnt ? p + Src.le16(all, e + 20) : end;
        if (a > z || z > end) throw RomException.broken("EROFS 的目录");
        if (i + 1 == cnt) {
          z = a;
          while (z < end && all[z] != 0) z++;
        }
        String s = new String(all, a, z - a, StandardCharsets.UTF_8);
        if (!s.isEmpty() && !s.equals(".") && !s.equals("..")) l.add(new Ent(s, Src.le64(all, e)));
        if (l.size() > MAX_ENTS) throw RomException.big("有一个目录里的文件太多，不检查");
      }
    }
    return l;
  }

  @Override
  byte[] xattr(Node node, String name) throws IOException {
    N n = (N) node;
    if (n.xsize < 12) return null;
    byte[] b = in.bytes(n.at + n.isize, n.xsize);
    int shared = b[4] & 0xff, p = 12 + shared * 4;
    if (p > b.length) throw RomException.broken("EROFS 的扩展属性");
    for (int i = 0; i < shared; i++) {
      long a = xattrAt + Src.u32(b, 12 + i * 4) * 4;
      byte[] h = in.bytes(a, 4);
      byte[] v = entry(in.bytes(a, 4 + (h[0] & 0xff) + Src.le16(h, 2)), 0, name);
      if (v != null) return v;
    }
    while (p + 4 <= b.length) {
      byte[] v = entry(b, p, name);
      if (v != null) return v;
      p += 4 + (b[p] & 0xff) + Src.le16(b, p + 2) + 3 & ~3;
    }
    return null;
  }

  private static byte[] entry(byte[] b, int p, String name) throws IOException {
    int nl = b[p] & 0xff, vl = Src.le16(b, p + 2), v = p + 4 + nl;
    if (v + vl > b.length) throw RomException.broken("EROFS 的扩展属性");
    // 名字的前半段放在另一张表里：不去读那张表，也不能当成「没有」
    if ((b[p + 1] & 0x80) != 0) throw RomException.unsupported("EROFS 的扩展属性用了长前缀，现在不会读");
    if (b[p + 1] != 6 || !new String(b, p + 4, nl, StandardCharsets.UTF_8).equals(name)) return null;
    return Arrays.copyOfRange(b, v, v + vl);
  }

  /** 压缩的文件：打开时把索引从头到尾看一遍，列出每一簇解开后从哪开始、压缩的数据在哪 */
  private final class Z extends Src {
    private static final int PLAIN = 0, NONHEAD = 2, HEAD2 = 3;
    /** 尾巴在碎片文件里 */
    private static final int FRAG = 9;

    private final long size;
    private long[] start = new long[16], at = new long[16];
    private int[] packed = new int[16];
    /** 压缩方法；PLAIN 的是 8，头尾调换过的 PLAIN 是 7 */
    private byte[] alg = new byte[16];
    private int n;

    // 看索引时的临时变量
    private int advise, lbits;
    private byte[] algs;
    private long total;

    Z(N node) throws IOException {
      size = node.size;
      long h = node.tail() + 7 & ~7L;
      byte[] b = in.bytes(h, 8);
      int cb = b[7] & 0xff;
      if ((cb & 0x80) != 0) {  // 整个文件都在碎片文件里
        add(0, Src.le64(b, 0) & Long.MAX_VALUE, 0, FRAG);
        return;
      }
      advise = Src.le16(b, 4);
      algs = new byte[] {(byte) (b[6] & 15), (byte) (b[6] >> 4 & 15)};
      lbits = bits + (cb & 7);
      total = size + (1L << lbits) - 1 >> lbits;
      if (total > MAX_CLUSTERS) throw RomException.big("有一个压缩文件太大，不检查");
      if ((advise & ~0x3f) != 0) throw RomException.unsupported("EROFS 的压缩方式太新，现在不会读");
      long after = node.layout == 1 ? full(h + 16) : compact(h + 8);
      if (n == 0 || start[0] != 0) throw RomException.broken("EROFS 的压缩索引");
      if ((advise & 8) != 0) {  // 最后一簇跟在索引后面
        at[n - 1] = after;
        packed[n - 1] = Src.le16(b, 2);
      } else if ((advise & 0x20) != 0) {
        long lo = Src.u32(b, 0);
        at[n - 1] = node.layout == 1 ? lo | at[n - 1] >> bits << 32 : lo;
        alg[n - 1] = FRAG;
      }
    }

    private void add(long s, long a, int p, int al) throws IOException {
      if (n > 0 && s <= start[n - 1]) throw RomException.broken("EROFS 的压缩索引");
      if (n == start.length) {
        start = Arrays.copyOf(start, n * 2);
        at = Arrays.copyOf(at, n * 2);
        packed = Arrays.copyOf(packed, n * 2);
        alg = Arrays.copyOf(alg, n * 2);
      }
      start[n] = s;
      at[n] = a;
      packed[n] = p;
      alg[n++] = (byte) al;
    }

    /** 一个簇头。压缩后占几块要看下一格，先按一格算 */
    private void head(long lcn, int type, int ofs, long pblk) throws IOException {
      long s = (lcn << lbits) + ofs;
      if (ofs >= 1 << lbits) throw RomException.broken("EROFS 的压缩索引");
      if (s >= size) return;
      int al = type == PLAIN ? (advise & 0x10) != 0 ? 7 : 8 : type == HEAD2 ? algs[1] : algs[0];
      add(s, pblk << bits, 1 << lbits, al);
    }

    private void blocks(int cnt) throws IOException {
      if (n == 0) return;
      // 0 块：尾巴在碎片文件里的那一簇
      if (cnt > MAX_IN >> bits) throw RomException.broken("EROFS 的压缩索引");
      packed[n - 1] = cnt << bits;
    }

    private long full(long p) throws IOException {
      byte[] b = new byte[0];
      int o = 0;
      boolean fresh = false;
      for (long i = 0; i < total; i++, o += 8) {
        if (o == b.length) {
          g.tick();
          b = in.bytes(p + i * 8, (int) Math.min(total - i, 1024) * 8);
          o = 0;
        }
        int type = Src.le16(b, o) & 3;
        if (type == NONHEAD) {
          int d = Src.le16(b, o + 4);
          if (fresh && (d & 0x800) != 0) blocks(d & ~0x800);
          fresh = false;
        } else {
          head(i, type, Src.le16(b, o + 2), Src.u32(b, o + 4));
          fresh = true;
        }
      }
      return p + total * 8;
    }

    private long compact(long p) throws IOException {
      if (lbits > 14) throw RomException.unsupported("EROFS 的压缩方式太新，现在不会读");
      boolean big = (feature & 2) != 0 && (advise & 6) != 0;
      long first = Math.min(total, (32 - p % 32) / 4 & 7), two = 0;
      if ((advise & 1) != 0 && first < total) two = total - first & ~15L;
      if (two > 0 && lbits > 12) throw RomException.broken("EROFS 的压缩索引");
      long i = 0, end = p;
      boolean fresh = false;
      while (i < total) {
        if ((i & 0x3ff) == 0) g.tick();
        int cnt = i >= first && i < first + two ? 16 : 2, bytes = cnt == 16 ? 32 : 8;
        byte[] b = in.bytes(p, bytes);
        p += bytes;
        end = p;
        int lo = Math.max(lbits, 12), each = (bytes - 4) * 8 / cnt;
        long base = Src.u32(b, bytes - 4);
        for (int k = 0; k < cnt && i < total; k++, i++) {
          int bit = each * k, v = 0;
          for (int j = 0; j < 4 && (bit >> 3) + j < bytes; j++) v |= (b[(bit >> 3) + j] & 0xff) << 8 * j;
          v >>>= bit & 7;
          int type = v >>> lo & 3, val = v & (1 << lo) - 1;
          if (type == NONHEAD) {
            if ((val & 0x800) != 0) {
              int c = val & ~0x800;
              if (!big) throw RomException.broken("EROFS 的压缩索引");
              if (fresh) {
                blocks(c);
                // 簇头在这一包里时，前面已经先算了一块
                base += k > 0 ? c - 1 : c;
              }
            }
            fresh = false;
          } else {
            head(i, type, val, big ? base : base + 1);
            base++;
            fresh = true;
          }
        }
      }
      return end;
    }

    @Override
    long size() {
      return size;
    }

    @Override
    void at(long pos, byte[] b, int off, int len) throws IOException {
      int i = floor(start, n, pos);
      while (len > 0) {
        long end = i + 1 < n ? start[i + 1] : size;
        int in0 = (int) Math.min(Integer.MAX_VALUE, pos - start[i]), k = (int) Math.min(len, end - pos);
        if (alg[i] == FRAG) {
          if ((feature & 0x20) == 0 || packedNid <= 0) throw RomException.broken("EROFS 的碎片文件");
          // 每次现拿，不在这里留着：它的索引可能很大，要算在 keep 的上限里
          Src s = data(node(packedNid));
          // 碎片文件自己不能再指到碎片文件
          if (s == this || s instanceof Z && ((Z) s).n > 0 && ((Z) s).alg[((Z) s).n - 1] == FRAG) throw RomException.broken("EROFS 的碎片文件");
          s.read(at[i] + in0, b, off, k);
        } else {
          if (end - start[i] > MAX_OUT) throw RomException.broken("EROFS 的一簇太大");
          byte[] d = cache.get(this, i);
          if (d == null) {
            d = open(i, (int) (end - start[i]));
            cache.put(this, i, d);
          }
          System.arraycopy(d, in0, b, off, k);
        }
        pos += k;
        off += k;
        len -= k;
        i++;
      }
    }

    private byte[] open(int i, int want) throws IOException {
      g.tick();
      if (packed[i] <= 0 || packed[i] > MAX_IN) throw RomException.broken("EROFS 的压缩索引");
      byte[] z = in.bytes(at[i], packed[i]);
      byte[] out = new byte[want];
      int al = alg[i];
      if (al >= 7) {  // 没压缩的一块
        int skip = al == 7 ? (int) (start[i] & blk - 1) : 0, right = Math.min(want, blk - skip);
        if (want > blk || z.length > blk || skip + right > z.length || want - right > z.length) throw RomException.broken("EROFS 的压缩索引");
        System.arraycopy(z, skip, out, 0, right);
        System.arraycopy(z, 0, out, right, want - right);
        return out;
      }
      int p = 0;
      if ((feature & 1) != 0 || al != 0) while (p < z.length && p < blk && z[p] == 0) p++;  // 压缩数据靠右放，前面补零
      int n;
      switch (al) {
        case 0:
          n = Lz4.decode(z, p, z.length, out, want);
          break;
        case 1:
          n = lzma(z, p, out);
          break;
        case 2:
          Inflater f = new Inflater(true);
          try {
            f.setInput(z, p, z.length - p);
            n = 0;
            while (n < want) {
              int r = f.inflate(out, n, want - n);
              if (r <= 0) break;
              n += r;
            }
          } catch (DataFormatException e) {
            throw RomException.broken("EROFS 的 deflate");
          } finally {
            f.end();
          }
          break;
        case 3:
          n = Zstd.decode(z, p, z.length - p, out, want, g);
          break;
        default:
          throw RomException.unsupported("EROFS 的压缩方法不认识（" + al + "）");
      }
      if (n != want) throw RomException.broken("EROFS 解出来的不够");
      return out;
    }
  }

  /** MicroLZMA：没有文件头的 LZMA，第一个字节（本来总是 0）换成了参数字节取反 */
  private static int lzma(byte[] z, int p, byte[] out) throws IOException {
    if (p >= z.length) throw RomException.broken("EROFS 的 lzma");
    byte props = (byte) ~z[p];
    // 后面多垫几个零：收尾时会多读几个字节
    byte[] in = Arrays.copyOfRange(z, p, z.length + 16);
    in[0] = 0;
    try (InputStream s = new org.tukaani.xz.LZMAInputStream(new ByteArrayInputStream(in), -1, props, Math.max(4096, out.length))) {
      int n = 0;
      while (n < out.length) {
        int r = s.read(out, n, out.length - n);
        if (r < 0) break;
        n += r;
      }
      return n;
    } catch (IOException | RuntimeException e) {
      throw RomException.broken("EROFS 的 lzma");
    }
  }
}
