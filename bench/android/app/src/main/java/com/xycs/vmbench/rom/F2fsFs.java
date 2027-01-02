package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * F2FS 只读：内联的数据和目录、直接和间接的块、扩展属性、压缩的文件（lz4、zstd）。三星有的机型出厂的 system 就是它。
 * 照公开的磁盘格式写的。只看最后一次存好的样子（检查点），断电后才要补的那些不管；加密的、LZO 压缩的文件不读。
 */
final class F2fsFs extends RomFs {
  static final int MAGIC = 0xf2f52010;
  private static final int ADDRS = 923, NIDS = 5, FOOT = 24, ENTRY = 11, SLOT = 8, NAT = 9;
  /** 一簇最多几块（2 的几次方） */
  private static final int MAX_CLUSTER = 8;

  private static final class N extends Node {
    byte[] raw;
    long ino;
    int inline, flags, extra, attrs;
    /** 压缩方法、一簇几块（2 的几次方）；没压缩的 log 是 0 */
    int alg, log;
  }

  private final Src in;
  private final Cache cache;
  private final Guard g;
  private final int blk, bits, perSeg, perNat;
  private final long blocks, nat, main, root, nids;
  private final boolean flexible;
  private final byte[] map;
  /** 还没写回表里的几项：文件号 → 块号 */
  private final Map<Long, Long> fresh = new HashMap<>();

  F2fsFs(Src in, Cache cache, Guard g) throws IOException {
    this.in = in;
    this.cache = cache;
    this.g = g;
    byte[] s = in.bytes(1024, 2200);
    bits = Src.le32(s, 16);
    int seg = Src.le32(s, 20);
    if (bits < 12 || bits > 16 || seg != 9) throw RomException.broken("F2FS 的超级块");
    blk = 1 << bits;
    perSeg = 1 << seg;
    perNat = blk / NAT;
    blocks = Src.le64(s, 36);
    long cp = Src.u32(s, 76);
    nat = Src.u32(s, 84);
    main = Src.u32(s, 92);
    root = Src.u32(s, 96);
    nids = Src.u32(s, 60) / 2 * perSeg * perNat;
    flexible = (Src.le32(s, 2180) & 0x40) != 0;
    if (blocks <= 0 || blocks > 1L << 40 || nids == 0) throw RomException.broken("F2FS 的超级块");

    // 两份检查点轮着写：头尾版本对得上的里面挑新的
    byte[] c = null;
    long at = 0, ver = 0;
    for (int i = 0; i < 2; i++) {
      long p = cp + i * (long) perSeg;
      byte[] h;
      int n;
      try {
        h = block(p);
        n = Src.le32(h, 136);
        if (n < 2 || n > perSeg || Src.le64(h, 0) != Src.le64(block(p + n - 1), 0)) continue;
      } catch (RomException e) {
        if (e.stops()) throw e;
        continue;
      }
      if (c != null && Src.le64(h, 0) - ver <= 0) continue;
      c = h;
      at = p;
      ver = Src.le64(h, 0);
    }
    if (c == null) throw RomException.broken("F2FS 的检查点");
    int flags = Src.le32(c, 132), sit = Src.le32(c, 156), len = Src.le32(c, 160);
    int from = (flags & 0x400) != 0 ? 196 : Src.le32(s, 1664) > 0 ? 192 : 192 + sit;
    if (sit < 0 || len <= 0 || from < 0 || from > blk || len > blk - from) throw RomException.broken("F2FS 的检查点");
    map = Arrays.copyOfRange(c, from, from + len);

    boolean small = (flags & 4) != 0;
    long j = small ? at + Src.u32(c, 140) : at + Src.u32(c, 136) - ((flags & 1) != 0 ? 7 : 4);
    byte[] b = block(j);
    int p = small ? 0 : blk / 8 * 7, cnt = Src.le16(b, p);
    if (cnt > (blk / 8 - 7) / 13) throw RomException.broken("F2FS 的检查点");
    for (int i = 0; i < cnt; i++) fresh.put(Src.u32(b, p + 2 + i * 13), Src.u32(b, p + 2 + i * 13 + 9));
  }

  @Override
  String type() {
    return "f2fs";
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
  long rootIno() {
    return root;
  }

  private byte[] block(long n) throws IOException {
    if (n <= 0 || n >= blocks) throw RomException.broken("F2FS 的块号");
    return in.bytes(n << bits, blk);
  }

  /** 空的、只占了位置的块：读出来是零 */
  private static boolean hole(long a) {
    return a == 0 || a == 0xffffffffL;
  }

  /** 一个文件号对应的块。没有是 null */
  private byte[] nodeBlock(long nid) throws IOException {
    if (nid <= 0 || nid >= nids) throw RomException.broken("F2FS 的文件号");
    Long a = fresh.get(nid);
    if (a == null) {
      long no = nid / perNat, p = nat + (no / perSeg * 2 * perSeg) + no % perSeg;
      if (no / 8 < map.length && (map[(int) (no / 8)] >> (7 - no % 8) & 1) != 0) p += perSeg;
      if (p >= blocks) throw RomException.broken("F2FS 的块号");
      a = Src.u32(in.bytes((p << bits) + nid % perNat * NAT, NAT), 5);
    }
    if (hole(a)) return null;
    if (a < main) throw RomException.broken("F2FS 的块号");
    byte[] b = block(a);
    if (Src.u32(b, blk - FOOT) != nid) throw RomException.broken("F2FS 的文件号");
    return b;
  }

  /** 根文件里能写几个块号：块大的时候多一些 */
  private int addrs() {
    return ADDRS + (blk - 4096) / 4;
  }

  @Override
  Node node(long ino) throws IOException {
    byte[] b = nodeBlock(ino);
    if (b == null) throw RomException.broken("F2FS 的文件号");
    N n = new N();
    n.raw = b;
    n.ino = ino;
    n.mode = Src.le16(b, 0);
    n.size = Src.le64(b, 16);
    n.inline = b[3] & 0xff;
    n.flags = Src.le32(b, 80);
    if ((n.inline & 0x20) != 0) {
      n.extra = Src.le16(b, 360);
      if (n.extra % 4 != 0 || n.extra > 256) throw RomException.broken("F2FS 的文件");
    }
    n.attrs = flexible && n.extra >= 4 ? Src.le16(b, 362) : (n.inline & 5) != 0 ? 50 : 0;
    if (n.size < 0 || n.extra / 4 + n.attrs >= addrs()) throw RomException.broken("F2FS 的文件");
    if (n.file() && (n.flags & 4) != 0 && n.extra >= 36) {
      n.alg = b[392] & 0xff;
      n.log = b[393] & 0xff;
      if (n.log < 2 || n.log > MAX_CLUSTER) throw RomException.broken("F2FS 的压缩文件");
    }
    return n;
  }

  @Override
  Src data(Node node) throws IOException {
    final N n = (N) node;
    if (n.size == 0) return Src.of(new byte[0]);
    if ((n.raw[2] & 4) != 0) throw RomException.unsupported("文件是加密的，读不了");
    if ((n.inline & 2) != 0) {
      int from = 360 + n.extra + 4, max = 4 * (addrs() - n.extra / 4 - n.attrs - 1);
      if (n.size > max) throw RomException.broken("F2FS 的文件");
      return Src.of(n.raw).slice(from, n.size);
    }
    // 压缩的文件，每一层都只用能凑成整簇的那么多个
    final int all = 1 << n.log, top = (addrs() - n.extra / 4 - n.attrs) / all * all, leaf = (blk - FOOT) / 4 / all * all;
    return new Src() {
      /** 刚用过的那张表：顺着读时不用每块都从头找 */
      private long tableAt = -1;
      private byte[] table;

      @Override
      long size() {
        return n.size;
      }

      private byte[] sub(byte[] b, int at) throws IOException {
        long nid = Src.u32(b, at);
        return nid == 0 ? null : nodeBlock(nid);
      }

      /** 文件的第 i 块在哪 */
      private long addr(long i) throws IOException {
        if (i < top) return Src.u32(n.raw, 360 + n.extra + (int) i * 4);
        i -= top;
        long no = i / leaf;
        if (no != tableAt) {
          int ind = (blk - FOOT) / 4, nid = 360 + addrs() * 4;
          byte[] b;
          if (no < 2) {
            b = sub(n.raw, nid + (int) no * 4);
          } else if (no - 2 < 2L * ind) {
            b = sub(n.raw, nid + 8 + (int) ((no - 2) / ind) * 4);
            if (b != null) b = sub(b, (int) ((no - 2) % ind) * 4);
          } else {
            long k = no - 2 - 2L * ind;
            if (k >= (long) ind * ind) throw RomException.broken("F2FS 的文件大小");
            b = sub(n.raw, nid + 16);
            if (b != null) b = sub(b, (int) (k / ind) * 4);
            if (b != null) b = sub(b, (int) (k % ind) * 4);
          }
          table = b;
          tableAt = no;
        }
        return table == null ? 0 : Src.u32(table, (int) (i % leaf) * 4);
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
          long i = pos >> bits;
          int in0 = (int) (pos & blk - 1), k = Math.min(len, blk - in0);
          if ((i & 255) == 0) g.tick();
          long first = n.log == 0 ? 0 : addr(i & -(long) all);
          if (n.log > 0 && first == 0xfffffffeL) {
            long c = i >> n.log;
            byte[] d = cache.get(this, c);
            if (d == null) cache.put(this, c, d = cluster(c << n.log));
            in0 = (int) (pos - (c << n.log + bits));
            k = Math.min(len, d.length - in0);
            System.arraycopy(d, in0, b, off, k);
          } else {
            long a = addr(i);
            if (hole(a)) Arrays.fill(b, off, off + k, (byte) 0);
            else if (a < main || a >= blocks) throw RomException.broken("F2FS 的块号");
            else in.read((a << bits) + in0, b, off, k);
          }
          pos += k;
          off += k;
          len -= k;
        }
      }

      /** 第一格写着「压缩」，后面几格是压缩好的数据，开头 24 字节写着多长 */
      private byte[] cluster(long from) throws IOException {
        g.tick();
        int have = 0;
        byte[] z = new byte[(all - 1) << bits];
        for (int i = 1; i < all; i++) {
          long a = addr(from + i);
          if (hole(a)) break;
          if (a < main || a >= blocks) throw RomException.broken("F2FS 的块号");
          in.read(a << bits, z, have++ << bits, blk);
        }
        int len = have == 0 ? -1 : Src.le32(z, 0);
        if (len <= 0 || len > (have << bits) - 24) throw RomException.broken("F2FS 的压缩文件");
        byte[] out = new byte[all << bits];
        int r;
        if (n.alg == 1) r = Lz4.decode(z, 24, 24 + len, out, out.length);
        else if (n.alg == 2) r = Zstd.decode(z, 24, len, out, out.length, g);
        else throw RomException.unsupported("F2FS 的压缩方法不认识（" + n.alg + "）");
        if (r != out.length) throw RomException.broken("F2FS 的压缩文件");
        return out;
      }
    };
  }

  @Override
  List<Ent> readDir(Node node) throws IOException {
    N n = (N) node;
    List<Ent> l = new ArrayList<>();
    if ((n.inline & 4) != 0) {
      int len = 4 * (addrs() - n.extra / 4 - n.attrs - 1);
      entries(n.raw, 360 + n.extra + 4, len, l);
      return l;
    }
    Src s = data(n);
    for (long p = 0; p + blk <= s.size(); p += blk) {
      g.tick();
      entries(s.bytes(p, blk), 0, blk, l);
    }
    return l;
  }

  /** 一块目录：哪几格有东西的位图，空一点，每项 11 字节，最后是名字（每格 8 字节，长的占几格） */
  private static void entries(byte[] b, int at, int len, List<Ent> to) throws IOException {
    int max = len * 8 / ((ENTRY + SLOT) * 8 + 1), ents = at + len - (ENTRY + SLOT) * max, names = ents + ENTRY * max;
    for (int i = 0; i < max; i++) {
      if ((b[at + i / 8] >> (i & 7) & 1) == 0) continue;
      int e = ents + i * ENTRY, n = Src.le16(b, e + 8);
      if (n == 0) continue;
      if (n > 255 || n > (max - i) * SLOT) throw RomException.broken("F2FS 的目录");
      String s = new String(b, names + i * SLOT, n, StandardCharsets.UTF_8);
      if (!s.equals(".") && !s.equals("..")) to.add(new Ent(s, Src.u32(b, e + 4)));
      if (to.size() > MAX_ENTS) throw RomException.big("有一个目录里的文件太多，不检查");
      i += (n + SLOT - 1) / SLOT - 1;
    }
  }

  @Override
  byte[] xattr(Node node, String name) throws IOException {
    N n = (N) node;
    int len = n.attrs * 4;
    long more = Src.u32(n.raw, 76);
    byte[] b = Arrays.copyOfRange(n.raw, 360 + addrs() * 4 - len, 360 + addrs() * 4);
    if (more != 0) {
      byte[] x = nodeBlock(more);
      if (x != null) {
        b = Arrays.copyOf(b, len + blk - FOOT);
        System.arraycopy(x, 0, b, len, blk - FOOT);
      }
    }
    if (b.length < 28 || Src.le32(b, 0) != 0xf2f52011) return null;
    for (int p = 24; p + 4 <= b.length && Src.le32(b, p) != 0; ) {
      int nl = b[p + 1] & 0xff, vl = Src.le16(b, p + 2), v = p + 4 + nl;
      if (v + vl > b.length) throw RomException.broken("F2FS 的扩展属性");
      if (b[p] == 6 && nl == name.length() && new String(b, p + 4, nl, StandardCharsets.UTF_8).equals(name)) return Arrays.copyOfRange(b, v, v + vl);
      p += 4 + nl + vl + 3 & ~3;
    }
    return null;
  }
}
