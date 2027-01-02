package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** 能随机读的一段数据：文件、文件里的一段、包里的一个分区、分区里的一个文件。数字都是小端 */
abstract class Src {
  abstract long size();

  /** 范围已经查过 */
  abstract void at(long pos, byte[] b, int off, int len) throws IOException;

  final void read(long pos, byte[] b, int off, int len) throws IOException {
    if (pos < 0 || len < 0 || off < 0 || len > b.length - off || pos > size() - len)
      throw RomException.broken("要读的位置超出了末尾");
    if (len > 0) at(pos, b, off, len);
  }

  final byte[] bytes(long pos, int len) throws IOException {
    if (pos < 0 || len < 0 || pos > size() - len) throw RomException.broken("要读的位置超出了末尾");
    byte[] b = new byte[len];
    read(pos, b, 0, len);
    return b;
  }

  /** 最多 len 字节，到末尾就少给 */
  final byte[] upTo(long pos, int len) throws IOException {
    long left = Math.max(0, size() - pos);
    return bytes(pos, (int) Math.min(len, left));
  }

  final int le16(long p) throws IOException {
    return le16(bytes(p, 2), 0);
  }

  final int le32(long p) throws IOException {
    return le32(bytes(p, 4), 0);
  }

  final long le64(long p) throws IOException {
    return le64(bytes(p, 8), 0);
  }

  static int le16(byte[] b, int o) {
    return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8;
  }

  static int le32(byte[] b, int o) {
    return le16(b, o) | le16(b, o + 2) << 16;
  }

  static long u32(byte[] b, int o) {
    return le32(b, o) & 0xffffffffL;
  }

  static long le64(byte[] b, int o) {
    return u32(b, o) | u32(b, o + 4) << 32;
  }

  final Src slice(final long from, final long len) throws IOException {
    final Src me = this;
    if (from < 0 || len < 0 || from > size() - len) throw RomException.broken("有一段超出了文件末尾");
    return new Src() {
      @Override
      long size() {
        return len;
      }

      @Override
      void at(long pos, byte[] b, int off, int n) throws IOException {
        me.read(from + pos, b, off, n);
      }
    };
  }

  /** 顺着读。一次拿 64 KB */
  final InputStream stream() {
    final Src me = this;
    return new InputStream() {
      private final byte[] buf = new byte[1 << 16];
      private long pos;
      private int have, at;

      private boolean fill() throws IOException {
        if (at < have) return true;
        have = (int) Math.min(buf.length, me.size() - pos);
        at = 0;
        if (have <= 0) return false;
        me.read(pos, buf, 0, have);
        pos += have;
        return true;
      }

      @Override
      public int read() throws IOException {
        return fill() ? buf[at++] & 0xff : -1;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        if (!fill()) return -1;
        int n = Math.min(len, have - at);
        System.arraycopy(buf, at, b, off, n);
        at += n;
        return n;
      }

      @Override
      public int available() {  // GZIPInputStream 靠它知道后面还有没有接着的一段
        return at < have || pos < me.size() ? 1 : 0;
      }
    };
  }

  /** 用户选的那个文件。只按位置读，不动通道的当前位置 */
  static Src file(final FileChannel ch, final Guard g) throws IOException {
    final long size;
    try {
      size = ch.size();
      if (size > 0 && ch.read(ByteBuffer.allocate(1), size - 1) != 1) throw new IOException("读不到末尾");
    } catch (IOException | RuntimeException e) {
      throw new RomException(RomException.Kind.NOT_SEEKABLE, "这个文件不能随机读。请先把它存到手机里再选");
    }
    if (size == 0) throw new RomException(RomException.Kind.NOT_SEEKABLE, "这个文件是空的，或者还在网盘里。请先把它存到手机里再选");
    return new Src() {
      @Override
      long size() {
        return size;
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(b, off, len);
        while (bb.hasRemaining()) {
          g.tick();
          if (ch.read(bb, pos + len - bb.remaining()) <= 0) throw RomException.broken("文件读到一半没有了");
        }
      }
    };
  }

  interface Count {
    void add(long n);
  }

  /** 读了多少记下来，报进度用 */
  static Src counted(final Src in, final Count c) {
    return new Src() {
      @Override
      long size() {
        return in.size();
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        in.read(pos, b, off, len);
        c.add(len);
      }
    };
  }

  /** 零碎的小读（文件系统的结构）攒成 16 KB 一页，走共用的缓存；大块的直接读 */
  static Src paged(final Src in, final Cache c) {
    final int page = 1 << 14;
    return new Src() {
      @Override
      long size() {
        return in.size();
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        if (len >= page * 4) {
          in.read(pos, b, off, len);
          return;
        }
        while (len > 0) {
          long no = pos / page;
          byte[] p = c.get(this, no);
          if (p == null) {
            p = in.bytes(no * page, (int) Math.min(page, in.size() - no * page));
            c.put(this, no, p);
          }
          int in0 = (int) (pos % page), n = Math.min(len, p.length - in0);
          System.arraycopy(p, in0, b, off, n);
          pos += n;
          off += n;
          len -= n;
        }
      }
    };
  }

  static Src of(final byte[] all) {
    return new Src() {
      @Override
      long size() {
        return all.length;
      }

      @Override
      void at(long pos, byte[] b, int off, int len) {
        System.arraycopy(all, (int) pos, b, off, len);
      }
    };
  }

  /** 几段拼成的一块盘（动态分区）。src 是 null 的段是零 */
  static final class Pieces extends Src {
    private final long[] start;
    private final Src[] from;
    private final long[] at;
    private final long size;

    /** lens、from、at 一一对应，按顺序接起来 */
    Pieces(long[] lens, Src[] from, long[] at) throws IOException {
      start = new long[lens.length];
      long p = 0;
      for (int i = 0; i < lens.length; i++) {
        start[i] = p;
        if (lens[i] < 0 || p + lens[i] < p) throw RomException.broken("分区的大小不对");
        if (from[i] != null && (at[i] < 0 || at[i] > from[i].size() - lens[i])) throw RomException.broken("分区的数据超出了文件末尾");
        p += lens[i];
      }
      size = p;
      this.from = from;
      this.at = at;
    }

    interface Each {
      void piece(long to, long from, long len) throws IOException;
    }

    /** 有数据的每一段：放在这里的哪里、从哪里来、多长 */
    void each(Each e) throws IOException {
      for (int i = 0; i < start.length; i++) if (from[i] != null) e.piece(start[i], at[i], (i + 1 < start.length ? start[i + 1] : size) - start[i]);
    }

    @Override
    long size() {
      return size;
    }

    @Override
    void at(long pos, byte[] b, int off, int len) throws IOException {
      int i = floor(start, start.length, pos);
      while (len > 0) {
        long end = i + 1 < start.length ? start[i + 1] : size;
        int n = (int) Math.min(len, end - pos);
        if (from[i] == null) java.util.Arrays.fill(b, off, off + n, (byte) 0);
        else from[i].read(at[i] + pos - start[i], b, off, n);
        pos += n;
        off += n;
        len -= n;
        i++;
      }
    }
  }

  /** 从小到大的 a[0..n) 里最后一个 ≤ v 的位置，没有是 -1 */
  static int floor(long[] a, int n, long v) {
    int lo = 0, hi = n - 1, r = -1;
    while (lo <= hi) {
      int m = (lo + hi) >>> 1;
      if (a[m] <= v) {
        r = m;
        lo = m + 1;
      } else {
        hi = m - 1;
      }
    }
    return r;
  }
}
