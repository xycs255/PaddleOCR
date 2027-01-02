package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 装着好几个文件的东西：zip、tar、7z、华为的 UPDATE.APP、用户选的文件夹。都变成一串「名字、多大、怎么读」，
 * 认刷机包（{@link RomPick}）和解开（{@link RomStage}）只看它，不管外面是哪种壳。
 */
abstract class Bag {
  private static final int MAX_ITEMS = 1 << 16;

  static class Item {
    final String name;
    /** 解开以后多大；不知道是 -1 */
    final long size;
    /** 在外面那个文件里占多少，报进度用 */
    final long packed;
    /** 能随机读的内容；压缩着的是 null */
    final Src src;
    /** 有密码 */
    boolean locked;
    /** {@link #open} 读到头时会核对 CRC；直接从 src 读的不会 */
    boolean checked;

    Item(String name, long size, long packed, Src src) {
      this.name = name;
      this.size = size;
      this.packed = packed;
      this.src = src;
    }

    InputStream open() throws IOException {
      if (src == null) throw new IllegalStateException();
      return src.stream();
    }
  }

  /** 一项一项顺着读。in 只在这一次里能用，不用读完 */
  interface Each {
    void item(Item i, InputStream in) throws IOException;
  }

  /** 给人看的：zip、tar、7z、UPDATE.APP、文件夹 */
  String kind = "";
  final List<Item> items = new ArrayList<>();
  /** 每一项单独打得开（{@link Item#open}）。7z 常常整个压成一条，只能 {@link #walk} */
  boolean apart = true;

  void add(Item i) throws IOException {
    if (items.size() >= MAX_ITEMS) throw RomException.big("压缩包里的文件太多，不检查");
    items.add(i);
  }

  void walk(Each e) throws IOException {
    for (Item i : items) try (InputStream in = i.open()) {
      e.item(i, in);
    }
  }

  static final class Files extends Bag {
    Files(String kind) {
      this.kind = kind;
    }
  }

  /** 开头是不是 {@link #open} 认得、又不是 tar 的：这些要随机读才打得开 */
  static boolean is(byte[] h) {
    return zip(h) || Unpack.starts(h, '7', 'z', 0xbc, 0xaf, 0x27, 0x1c) || UpdateApp.is(h);
  }

  private static boolean zip(byte[] h) {
    return Unpack.starts(h, 'P', 'K', 3, 4) || Unpack.starts(h, 'P', 'K', 5, 6) || Unpack.starts(h, 'P', 'K', 7, 8);
  }

  /** 用户一次选的几个文件。分卷（a.7z.001、a.7z.002……）先接起来 */
  static Bag files(List<RomInput> in, Guard g, Src.Count read) throws IOException {
    java.util.Map<String, java.util.TreeMap<Integer, Src>> sets = new java.util.LinkedHashMap<>();
    Bag b = new Files("文件");
    for (RomInput i : in) {
      Src s;
      try {
        s = Src.file(i.ch, g);
      } catch (RomException e) {
        if (in.size() > 1 && i.ch.size() == 0) continue;  // 文件夹里的空文件
        throw e;
      }
      if (read != null) s = Src.counted(s, read);
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)(.{1,200}\\.(?:7z|zip|tar|tgz|gz|xz|bin|img))\\.(\\d{3})").matcher(i.name);
      if (in.size() > 1 && m.matches() && !m.group(1).toLowerCase(java.util.Locale.ROOT).endsWith(".img")) sets.computeIfAbsent(m.group(1), k -> new java.util.TreeMap<>()).put(Integer.parseInt(m.group(2)), s);
      else b.add(new Item(i.name, s.size(), s.size(), s));
    }
    for (java.util.Map.Entry<String, java.util.TreeMap<Integer, Src>> e : sets.entrySet()) {
      Src[] s = e.getValue().values().toArray(new Src[0]);
      long[] len = new long[s.length];
      for (int i = 0; i < s.length; i++) len[i] = s[i].size();
      RomPick.numbers(e.getKey(), new ArrayList<>(e.getValue().keySet()));
      Src all = s.length == 1 ? s[0] : new Src.Pieces(len, s, new long[s.length]);
      b.add(new Item(e.getKey(), all.size(), all.size(), all));
    }
    if (b.items.isEmpty()) throw RomPackage.notRom();
    return b;
  }

  /** 看开头是哪种；都不是是 null */
  static Bag open(Src f, Guard g) throws IOException {
    byte[] h = f.upTo(0, Tar.BLOCK);
    if (zip(h)) return zip(new RomZip(f, g));
    if (Unpack.starts(h, '7', 'z', 0xbc, 0xaf, 0x27, 0x1c)) return new Seven(f, g);
    if (Tar.is(h)) return tar(f, g);
    if (UpdateApp.is(h)) return UpdateApp.bag(f, g);
    return null;
  }

  /** 开头是压缩包、却不在上面那几种里：说清楚 */
  static void refuse(byte[] h) throws RomException {
    if (Unpack.starts(h, 'R', 'a', 'r', '!')) throw RomException.unsupported("是 rar 压缩包，请先解压再选");
  }

  static Bag zip(final RomZip z) throws IOException {
    Bag b = new Files("zip");
    for (final RomZip.Entry e : z.entries.values()) {
      if (e.name.endsWith("/")) continue;
      Item i = new Item(e.name, e.size, e.packed, e.stored() && e.packed == e.size ? z.lazy(e) : null) {
        @Override
        InputStream open() throws IOException {
          return z.stream(e);
        }
      };
      i.locked = e.encrypted;
      i.checked = true;
      b.add(i);
    }
    return b;
  }

  private static Bag tar(final Src f, Guard g) throws IOException {
    Bag b = new Files("tar");
    final long[] at = {0};
    Tar.Blocks in = new Tar.Blocks() {
      @Override
      public byte[] next() throws IOException {
        if (f.size() - at[0] < Tar.BLOCK) return null;
        byte[] h = f.bytes(at[0], Tar.BLOCK);
        at[0] += Tar.BLOCK;
        return h;
      }

      @Override
      public byte[] body(int len) throws IOException {
        byte[] h = f.bytes(at[0], len);
        at[0] += (len + Tar.BLOCK - 1) / Tar.BLOCK * Tar.BLOCK;
        return h;
      }
    };
    Tar t = new Tar();
    while (t.next(in, g)) {
      if (t.size > f.size() - at[0]) throw RomException.broken("tar 不完整");
      if (t.file) b.add(new Item(t.name, t.size, t.size, f.slice(at[0], t.size)));
      at[0] += t.padded();
      if (b.items.size() > 4096 && b.items.size() % 256 == 0) g.tick();
    }
    return b;
  }

  /** 顺着读的 tar：外面还压着一层，或者就在别的流里 */
  static void tar(InputStream in, Guard g, Each e) throws IOException {
    Tar t = new Tar();
    Tar.Blocks b = Tar.of(in);
    for (int n = 0; t.next(b, g); n++) {
      if (n >= MAX_ITEMS) throw RomException.big("压缩包里的文件太多，不检查");
      Part p = new Part(in, t.size);
      if (t.file) e.item(new Item(t.name, t.size, t.size, null), p);
      Unpack.skip(in, p.left + t.padded() - t.size);
    }
  }

  /** 流里的一段；关掉它不关外面的 */
  private static final class Part extends InputStream {
    private final InputStream in;
    private long left;

    Part(InputStream in, long len) {
      this.in = in;
      left = len;
    }

    @Override
    public int read() throws IOException {
      byte[] b = new byte[1];
      return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (left == 0) return -1;
      int n = in.read(b, off, (int) Math.min(len, left));
      if (n < 0) throw RomException.broken("tar 不完整");
      left -= n;
      return n;
    }

    @Override
    public int available() {
      return (int) Math.min(1, left);
    }
  }

  // ---- 7z ----

  private static final class Seven extends Bag {
    private final Src f;

    private org.apache.commons.compress.archivers.sevenz.SevenZFile file() throws IOException {
      try {
        return org.apache.commons.compress.archivers.sevenz.SevenZFile.builder().setSeekableByteChannel(new Channel(f)).setMaxMemoryLimitKb(Unpack.room()).get();
      } catch (IOException | RuntimeException e) {
        throw bad(e);
      }
    }

    private static RomException bad(Throwable e) {
      for (Throwable t = e; t != null; t = t.getCause()) {
        if (t instanceof RomException) return (RomException) t;
        if (t instanceof org.apache.commons.compress.PasswordRequiredException) return new RomException(RomException.Kind.ENCRYPTED, "压缩包有密码，请先解压");
        if (t instanceof org.apache.commons.compress.MemoryLimitException || t instanceof org.tukaani.xz.MemoryLimitException) return Unpack.tooMuch();
      }
      return RomException.broken("7z");
    }

    Seven(Src f, Guard g) throws IOException {
      this.f = f;
      kind = "7z";
      apart = false;
      try (org.apache.commons.compress.archivers.sevenz.SevenZFile z = file()) {
        for (org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry e : z.getEntries()) {
          if ((items.size() & 255) == 0) g.tick();
          if (!e.isDirectory() && e.hasStream() && e.getName() != null) add(new Item(e.getName(), e.getSize(), e.getSize(), null));
        }
      }
    }

    @Override
    void walk(Each each) throws IOException {
      try (org.apache.commons.compress.archivers.sevenz.SevenZFile z = file()) {
        int n = 0;
        while (true) {
          org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry e;
          try {
            e = z.getNextEntry();
          } catch (IOException | RuntimeException x) {
            throw bad(x);
          }
          if (e == null) return;
          if (e.isDirectory() || !e.hasStream() || e.getName() == null) continue;
          if (n >= items.size()) throw RomException.broken("7z");
          Item i = items.get(n++);
          each.item(i, new InputStream() {
            private long left = i.size;

            @Override
            public int read() throws IOException {
              byte[] b = new byte[1];
              return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
              try {
                int k = z.read(b, off, len);
                if (k < 0 && left > 0) throw RomException.broken("7z");
                left -= Math.max(0, k);
                return k;
              } catch (IOException | RuntimeException x) {
                throw bad(x);
              }
            }

            @Override
            public int available() {
              return left > 0 ? 1 : 0;
            }
          });
        }
      }
    }
  }

  /** 给只认通道的库用。只读 */
  static final class Channel implements java.nio.channels.SeekableByteChannel {
    private final Src s;
    private long pos;

    Channel(Src s) {
      this.s = s;
    }

    @Override
    public int read(java.nio.ByteBuffer b) throws IOException {
      if (!b.hasRemaining()) return 0;
      if (pos >= s.size()) return -1;
      byte[] x = s.upTo(pos, Math.min(1 << 20, b.remaining()));
      b.put(x);
      pos += x.length;
      return x.length;
    }

    @Override
    public long position() {
      return pos;
    }

    @Override
    public java.nio.channels.SeekableByteChannel position(long p) throws IOException {
      if (p < 0) throw new IOException("" + p);
      pos = p;
      return this;
    }

    @Override
    public long size() {
      return s.size();
    }

    @Override
    public int write(java.nio.ByteBuffer b) {
      throw new java.nio.channels.NonWritableChannelException();
    }

    @Override
    public java.nio.channels.SeekableByteChannel truncate(long n) {
      throw new java.nio.channels.NonWritableChannelException();
    }

    @Override
    public boolean isOpen() {
      return true;
    }

    @Override
    public void close() {}
  }
}
