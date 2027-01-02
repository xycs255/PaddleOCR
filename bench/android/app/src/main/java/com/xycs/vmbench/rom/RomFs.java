package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 只读的文件系统。只有检查用得到的那些：列目录、读文件、读链接、读 SELinux 标签 */
abstract class RomFs {
  static final int DIR = 0040000, FILE = 0100000, LINK = 0120000;
  /** 目录本身最大、一个目录里最多几项。真的系统里最多几千项 */
  static final int MAX_DIR = 8 << 20, MAX_ENTS = 50000;

  static class Node {
    int mode;
    long size;

    final boolean dir() {
      return (mode & 0170000) == DIR;
    }

    final boolean file() {
      return (mode & 0170000) == FILE;
    }

    final boolean link() {
      return (mode & 0170000) == LINK;
    }
  }

  static final class Ent {
    final String name;
    final long ino;

    Ent(String name, long ino) {
      this.name = name;
      this.ino = ino;
    }
  }

  /** 列过的目录留一些（同一个目录常常连着查好多次）。{@link #open} 里换成整个检查共用的那份 */
  Cache.Keep keep = new Cache.Keep(Cache.KEEP);

  /** 名字：ext4、erofs、f2fs */
  abstract String type();

  abstract int blockSize();

  abstract long rootIno();

  abstract Node node(long ino) throws IOException;

  /** 文件（目录也行）的内容 */
  abstract Src data(Node n) throws IOException;

  abstract List<Ent> readDir(Node n) throws IOException;

  /** 扩展属性，没有是 null */
  abstract byte[] xattr(Node n, String name) throws IOException;

  /** 超级块里写的大小，字节。不知道是 0 */
  long fsBytes() {
    return 0;
  }

  /** 磁盘上那个 inode 的 CRC-32，只有 EROFS 有（{@link DirectStore} 的文件表要） */
  int inodeCrc(Node n) throws IOException {
    return 0;
  }

  /** 目录里的东西，没有 . 和 .. */
  final List<Ent> list(long ino) throws IOException {
    @SuppressWarnings("unchecked")
    List<Ent> l = (List<Ent>) keep.get(this, ino);
    if (l != null) return l;
    Node n = node(ino);
    if (!n.dir()) return new ArrayList<>();
    if (n.size > MAX_DIR) throw RomException.big("有一个目录太大，不检查");
    l = readDir(n);
    long w = 64;
    for (Ent e : l) w += 96 + e.name.length() * 2L;
    keep.put(this, ino, l, w);
    return l;
  }

  final String target(Node n) throws IOException {
    if (n.size > 4096) throw RomException.broken("链接太长");
    return new String(data(n).bytes(0, (int) n.size), StandardCharsets.UTF_8);
  }

  /** SELinux 标签，没有是空的 */
  final String label(Node n) throws IOException {
    byte[] b = xattr(n, "selinux");
    return b == null ? "" : new String(b, StandardCharsets.UTF_8).replace("\0", "");
  }

  /** 看开头是什么文件系统。认不出是 null，认得但不会读的抛异常（里面有原因） */
  static RomFs open(Src raw, Cache c, Guard g) throws IOException {
    if (raw.size() < 4096) return null;
    byte[] h = raw.bytes(1024, 1024);
    RomFs fs = Src.le16(h, 0x38) == 0xef53 ? new Ext4Fs(Src.paged(raw, c), g)
        : Src.le32(h, 0) == ErofsFs.MAGIC ? new ErofsFs(Src.paged(raw, c), c, g)
        : Src.le32(h, 0) == F2fsFs.MAGIC ? new F2fsFs(Src.paged(raw, c), c, g) : null;
    if (fs != null) {
      fs.keep = c.keep;
      return fs;
    }
    if (raw.le32(0) == SQUASH) throw RomException.unsupported("是 SquashFS，现在不会读");
    return null;
  }

  private static final int SQUASH = 0x73717368;  // 「hsqs」

  static String kind(Src raw) throws IOException {
    if (raw.size() < 4096) return "";
    byte[] h = raw.bytes(1024, 64);
    return Src.le16(h, 0x38) == 0xef53 ? "ext4" : Src.le32(h, 0) == ErofsFs.MAGIC ? "erofs" : Src.le32(h, 0) == F2fsFs.MAGIC ? "f2fs"
        : raw.le32(0) == SQUASH ? "squashfs" : "";
  }
}
