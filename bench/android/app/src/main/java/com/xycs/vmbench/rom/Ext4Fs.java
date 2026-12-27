package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** ext4 只读：extent、内联数据、线性和带索引的目录、链接、扩展属性。老式的块映射、加密的文件不读 */
final class Ext4Fs extends RomFs {
  private static final int MAX_EXTENTS = 1 << 17;

  private static final class N extends Node {
    byte[] raw;
    int flags;
  }

  private final Src in;
  private final Guard g;
  private final int blk, inodeSize, descSize;
  private final long perGroup, inodes, descAt, blocks;

  Ext4Fs(Src in, Guard g) throws IOException {
    this.in = in;
    this.g = g;
    byte[] s = in.bytes(1024, 1024);
    int log = Src.le32(s, 24);
    if (log < 0 || log > 6) throw RomException.broken("ext4 的块大小");
    blk = 1024 << log;
    int incompat = Src.le32(s, 96);
    if ((incompat & 0x1019) != 0)
      throw RomException.unsupported("ext4 用了不认识的功能（0x" + Integer.toHexString(incompat) + "），现在不会读");
    inodes = Src.u32(s, 0);
    perGroup = Src.u32(s, 40);
    inodeSize = Src.le32(s, 76) == 0 ? 128 : Src.le16(s, 88);
    descSize = (incompat & 0x80) != 0 ? Src.le16(s, 254) : 32;
    blocks = Src.u32(s, 4) | ((incompat & 0x80) != 0 ? Src.u32(s, 336) << 32 : 0);
    if (perGroup == 0 || inodeSize < 128 || inodeSize > blk || descSize < 32 || descSize > blk)
      throw RomException.broken("ext4 的超级块");
    // 紧跟在超级块那一块后面。不能用超级块里写的第一块：1 KB 块加 bigalloc 时那里是 0，超级块却在第 1 块
    descAt = (blk == 1024 ? 2 : 1) * (long) blk;
  }

  @Override
  String type() {
    return "ext4";
  }

  @Override
  int blockSize() {
    return blk;
  }

  @Override
  long fsBytes() {
    return blocks * blk;
  }

  @Override
  long rootIno() {
    return 2;
  }

  @Override
  Node node(long ino) throws IOException {
    if (ino < 1 || ino > inodes) throw RomException.broken("ext4 的文件号");
    byte[] d = in.bytes(descAt + (ino - 1) / perGroup * descSize, descSize);
    long table = Src.u32(d, 8) | (descSize >= 64 ? Src.u32(d, 40) << 32 : 0);
    byte[] b = in.bytes(at(table) + (ino - 1) % perGroup * inodeSize, inodeSize);
    N n = new N();
    n.raw = b;
    n.mode = Src.le16(b, 0);
    n.size = Src.u32(b, 4) | Src.u32(b, 108) << 32;
    n.flags = Src.le32(b, 32);
    if (n.size < 0) throw RomException.broken("ext4 的文件大小");
    return n;
  }

  private long at(long block) throws IOException {
    if (block < 0 || block > blocks) throw RomException.broken("ext4 的块号");
    return block * blk;
  }

  @Override
  Src data(Node node) throws IOException {
    final N n = (N) node;
    if ((n.flags & 0x800) != 0) throw RomException.unsupported("文件是加密的，读不了");
    if ((n.flags & 0x10000000) != 0) {  // 内联：前 60 字节在 inode 里，剩下的在 system.data 属性里
      byte[] more = xattrs(n, 7, "data");
      byte[] all = Arrays.copyOf(Arrays.copyOfRange(n.raw, 40, 100), 60 + (more == null ? 0 : more.length));
      if (more != null) System.arraycopy(more, 0, all, 60, more.length);
      return Src.of(all).slice(0, n.size);
    }
    if (n.link() && n.size < 60 && (n.flags & 0x80000) == 0) return Src.of(n.raw).slice(40, n.size);
    if ((n.flags & 0x80000) == 0) {
      if (n.size == 0) return Src.of(new byte[0]);
      throw RomException.unsupported("ext4 的文件用的是老式块映射，现在不会读");
    }
    final Ext x = new Ext();
    walk(x, Arrays.copyOfRange(n.raw, 40, 100), -1);
    return new Src() {
      @Override
      long size() {
        return n.size;
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        int i = floor(x.log, x.n, pos / blk);
        while (len > 0) {
          long in0 = i < 0 ? 0 : pos - x.log[i] * blk, have = i < 0 ? 0 : x.len[i] * blk - in0;
          int k;
          if (have > 0) {
            k = (int) Math.min(len, have);
            if (x.phy[i] < 0) Arrays.fill(b, off, off + k, (byte) 0);
            else in.read(Ext4Fs.this.at(x.phy[i]) + in0, b, off, k);
          } else {  // 空洞
            long next = i + 1 < x.n ? x.log[i + 1] * blk : n.size;
            k = (int) Math.min(len, next - pos);
            Arrays.fill(b, off, off + k, (byte) 0);
          }
          pos += k;
          off += k;
          len -= k;
          if (i + 1 < x.n && pos >= x.log[i + 1] * blk) i++;
        }
      }
    };
  }

  /** 一个文件的所有 extent，按位置排好。phy 是 -1 的段还没写过，读出来是零 */
  private static final class Ext {
    long[] log = new long[8], len = new long[8], phy = new long[8];
    int n, blocks;
  }

  private void walk(Ext x, byte[] b, int depth) throws IOException {
    if (Src.le16(b, 0) != 0xf30a) throw RomException.broken("ext4 的 extent");
    int cnt = Src.le16(b, 2), d = Src.le16(b, 6);
    // 层数每下一层必须正好少一，所以不会绕圈
    if (12 + cnt * 12L > b.length || d > 5 || depth >= 0 && d != depth) throw RomException.broken("ext4 的 extent");
    for (int i = 0; i < cnt; i++) {
      int p = 12 + i * 12;
      if (d > 0) {
        g.tick();
        if (++x.blocks > MAX_EXTENTS / 16) throw RomException.big("有一个文件太碎，不检查");
        walk(x, in.bytes(at(Src.u32(b, p + 4) | (long) Src.le16(b, p + 8) << 32), blk), d - 1);
        continue;
      }
      long log = Src.u32(b, p);
      int len = Src.le16(b, p + 4);
      boolean empty = len > 32768;
      if (empty) len -= 32768;
      if (x.n > 0 && log < x.log[x.n - 1] + x.len[x.n - 1]) throw RomException.broken("ext4 的 extent 顺序");
      if (x.n >= MAX_EXTENTS) throw RomException.big("有一个文件太碎，不检查");
      if (x.n == x.log.length) {
        x.log = Arrays.copyOf(x.log, x.n * 2);
        x.len = Arrays.copyOf(x.len, x.n * 2);
        x.phy = Arrays.copyOf(x.phy, x.n * 2);
      }
      x.log[x.n] = log;
      x.len[x.n] = len;
      x.phy[x.n++] = empty ? -1 : Src.u32(b, p + 8) | (long) Src.le16(b, p + 6) << 32;
    }
  }

  @Override
  List<Ent> readDir(Node node) throws IOException {
    N n = (N) node;
    List<Ent> l = new ArrayList<>();
    byte[] all = data(n).bytes(0, (int) n.size);
    if ((n.flags & 0x10000000) != 0) {  // 内联目录：开头 4 字节是上级的号，两段各自是一串
      dirents(all, 4, Math.min(60, all.length), l);
      if (all.length > 60) dirents(all, 60, all.length, l);
      return l;
    }
    // 带索引的目录也能一块块顺着读：索引块装成一条空的目录项
    for (int p = 0; p < all.length; p += blk) dirents(all, p, Math.min(all.length, p + blk), l);
    return l;
  }

  private void dirents(byte[] b, int p, int end, List<Ent> l) throws IOException {
    g.tick();
    while (p + 8 <= end) {
      long ino = Src.u32(b, p);
      int rec = Src.le16(b, p + 4), nl = b[p + 6] & 0xff;
      if (rec == 0 && blk == 65536) rec = 65536;
      if (rec < 8 || rec > end - p || nl + 8 > rec) throw RomException.broken("ext4 的目录");
      if (ino != 0 && nl > 0) {
        String s = new String(b, p + 8, nl, StandardCharsets.UTF_8);
        if (!s.equals(".") && !s.equals("..")) l.add(new Ent(s, ino));
        if (l.size() > MAX_ENTS) throw RomException.big("有一个目录里的文件太多，不检查");
      }
      p += rec;
    }
  }

  @Override
  byte[] xattr(Node n, String name) throws IOException {
    return xattrs((N) n, 6, name);
  }

  private byte[] xattrs(N n, int index, String name) throws IOException {
    if (inodeSize > 132) {
      int p = 128 + Src.le16(n.raw, 128);
      if (p + 4 <= inodeSize && Src.le32(n.raw, p) == 0xea020000) {
        byte[] v = find(n.raw, p + 4, p + 4, index, name);
        if (v != null) return v;
      }
    }
    long acl = Src.u32(n.raw, 104) | (long) Src.le16(n.raw, 118) << 32;
    if (acl == 0) return null;
    byte[] b = in.bytes(at(acl), blk);
    if (Src.le32(b, 0) != 0xea020000) throw RomException.broken("ext4 的扩展属性");
    return find(b, 32, 0, index, name);
  }

  private static byte[] find(byte[] b, int p, int base, int index, String name) throws IOException {
    while (p + 16 <= b.length && Src.le32(b, p) != 0) {
      int nl = b[p] & 0xff, off = Src.le16(b, p + 2);
      long size = Src.u32(b, p + 8);
      if (p + 16 + nl > b.length) throw RomException.broken("ext4 的扩展属性");
      if ((b[p + 1] & 0xff) == index && new String(b, p + 16, nl, StandardCharsets.UTF_8).equals(name)) {
        if (Src.le32(b, p + 4) != 0) throw RomException.unsupported("ext4 的扩展属性放在单独的文件里，现在不会读");
        if (size > b.length - base - off) throw RomException.broken("ext4 的扩展属性");
        return Arrays.copyOfRange(b, base + off, base + off + (int) size);
      }
      p += 16 + nl + 3 & ~3;
    }
    return null;
  }
}
