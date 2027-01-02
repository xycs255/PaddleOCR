package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** 只读目录的 zip（也认 zip64）：直接存着的项能随机读，压缩的项只能顺着读。jar、APEX 也用它 */
final class RomZip {
  static final class Entry {
    String name;
    boolean encrypted;
    int method;
    long packed, size, local, crc;

    boolean stored() {
      return method == 0 && !encrypted;
    }
  }

  private static final int MAX_DIR = 8 << 20, MAX_ENTRIES = 1 << 16;
  /** 名字比这还长的当成没看见 */
  private static final int MAX_NAME = 1024;

  private final Src in;
  private final Guard guard;
  final Map<String, Entry> entries = new LinkedHashMap<>();

  RomZip(Src in, Guard g) throws IOException {
    this.in = in;
    guard = g;
    int n = (int) Math.min(in.size(), 65557);
    byte[] t = in.bytes(in.size() - n, n);
    int e = n - 22;
    while (e >= 0 && Src.le32(t, e) != 0x06054b50) e--;
    if (e < 0) throw RomException.broken("zip 的目录没有了");
    long count = Src.le16(t, e + 10), size = Src.u32(t, e + 12), at = Src.u32(t, e + 16);
    if ((count == 0xffff || size == 0xffffffffL || at == 0xffffffffL) && e >= 20 && Src.le32(t, e - 20) == 0x07064b50) {
      byte[] z = in.bytes(Src.le64(t, e - 20 + 8), 56);
      if (Src.le32(z, 0) != 0x06064b50) throw RomException.broken("zip64 的目录");
      count = Src.le64(z, 32);
      size = Src.le64(z, 40);
      at = Src.le64(z, 48);
    }
    if (size < 0 || size > MAX_DIR || count < 0 || count > MAX_ENTRIES) throw RomException.big("压缩包里的文件太多，不检查");
    byte[] d = in.bytes(at, (int) size);
    int p = 0;
    for (long i = 0; i < count; i++) {
      if ((i & 255) == 0) g.tick();
      if (p + 46 > d.length || Src.le32(d, p) != 0x02014b50) throw RomException.broken("zip 的目录");
      Entry x = new Entry();
      int flags = Src.le16(d, p + 8), nl = Src.le16(d, p + 28), xl = Src.le16(d, p + 30), cl = Src.le16(d, p + 32);
      x.encrypted = (flags & 1) != 0;
      x.method = Src.le16(d, p + 10);
      x.crc = Src.u32(d, p + 16);
      x.packed = Src.u32(d, p + 20);
      x.size = Src.u32(d, p + 24);
      x.local = Src.u32(d, p + 42);
      int q = p + 46 + nl, stop = q + xl;
      if (stop + cl > d.length) throw RomException.broken("zip 的目录");
      x.name = nl > MAX_NAME ? "" : new String(d, p + 46, nl, StandardCharsets.UTF_8);
      while (q + 4 <= stop) {
        int id = Src.le16(d, q), len = Src.le16(d, q + 2), v = q + 4;
        q = v + len;
        if (id != 1 || q > stop) continue;
        if (x.size == 0xffffffffL && v + 8 <= q) {
          x.size = Src.le64(d, v);
          v += 8;
        }
        if (x.packed == 0xffffffffL && v + 8 <= q) {
          x.packed = Src.le64(d, v);
          v += 8;
        }
        if (x.local == 0xffffffffL && v + 8 <= q) x.local = Src.le64(d, v);
      }
      if (x.size < 0 || x.packed < 0) throw RomException.broken("zip 里的大小");
      if (!x.name.isEmpty() && !entries.containsKey(x.name)) entries.put(x.name, x);
      p = stop + cl;
    }
  }

  /** 这一项的数据在 zip 里从哪开始 */
  long offset(Entry e) throws IOException {
    byte[] h = in.bytes(e.local, 30);
    if (Src.le32(h, 0) != 0x04034b50) throw RomException.broken("zip 里的文件头");
    return e.local + 30 + Src.le16(h, 26) + Src.le16(h, 28);
  }

  /** 这一项存着的原始字节 */
  private Src raw(Entry e) throws IOException {
    return in.slice(offset(e), e.packed);
  }

  /** 直接存着的才行 */
  Src src(Entry e) throws IOException {
    if (!e.stored() || e.packed != e.size) throw RomException.unpack();
    return raw(e);
  }

  /** 同上，用到时才去看它的头在不在：一个包里几百项，不用的坏了也没关系 */
  Src lazy(final Entry e) {
    return new Src() {
      private volatile Src r;

      @Override
      long size() {
        return e.size;
      }

      @Override
      void at(long pos, byte[] b, int off, int len) throws IOException {
        Src s = r;
        if (s == null) r = s = src(e);
        s.at(pos, b, off, len);
      }
    };
  }

  /** 顺着读。读到头时核对长度和 CRC */
  InputStream stream(final Entry e) throws IOException {
    if (e.encrypted) throw new RomException(RomException.Kind.ENCRYPTED, "压缩包有密码，请先解压");
    final InputStream in = Unpack.tame(plain(e), "zip 里的「" + e.name + "」");
    return new java.io.FilterInputStream(in) {
      private final java.util.zip.CRC32 crc = new java.util.zip.CRC32();
      private long n;
      private boolean end;

      @Override
      public int read() throws IOException {
        byte[] b = new byte[1];
        return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        int k = in.read(b, off, len);
        if (k > 0) {
          crc.update(b, off, k);
          n += k;
        }
        if (n > e.size || k < 0 && !end && (n != e.size || crc.getValue() != e.crc)) throw RomException.broken("zip 里的「" + e.name + "」校验不对");
        end |= k < 0;
        return k;
      }

      @Override
      public long skip(long want) throws IOException {
        return Math.max(0, want <= 0 ? 0 : read(new byte[(int) Math.min(1 << 16, want)]));
      }

      @Override
      public int available() {
        return n < e.size ? 1 : 0;
      }

      @Override
      public boolean markSupported() {
        return false;
      }
    };
  }

  private InputStream plain(Entry e) throws IOException {
    switch (e.method) {
      case 0:
        return raw(e).stream();
      case 8:
        // 不带头的 deflate，Inflater 要在后面多给一个字节
        return new InflaterInputStream(new SequenceInputStream(raw(e).stream(), new ByteArrayInputStream(new byte[1])), new Inflater(true), 1 << 16) {
          @Override
          public void close() throws IOException {
            super.close();
            inf.end();
          }
        };
      case 9:  // Windows 自己压的、超过 2 GB 的文件
        return new org.apache.commons.compress.compressors.deflate64.Deflate64CompressorInputStream(raw(e).stream());
      case 12:
        return Unpack.open(Unpack.Kind.BZIP2, raw(e).stream(), guard);
      case 93:
        return Unpack.open(Unpack.Kind.ZSTD, raw(e).stream(), guard);
      case 95:
        return Unpack.open(Unpack.Kind.XZ, raw(e).stream(), guard);
      default:
        throw RomException.unsupported("「" + e.name + "」用的压缩方法不认识（" + e.method + "），请先解压");
    }
  }

  /** 读小文件，超过 max 就不读 */
  byte[] small(Entry e, int max) throws IOException {
    if (e.size > max) throw RomException.big("「" + e.name + "」太大");
    byte[] b = new byte[(int) e.size];
    try (InputStream s = stream(e)) {
      int n = 0;
      while (n < b.length) {
        int r = s.read(b, n, b.length - n);
        if (r < 0) throw RomException.broken("zip 里的「" + e.name + "」");
        n += r;
      }
    } catch (java.util.zip.ZipException x) {
      throw RomException.broken("zip 里的「" + e.name + "」");
    }
    return b;
  }
}
