package com.xycs.vmbench.rom;

import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 「ROM 检查」测试用的：在代码里拼各种包；内存里的文件系统；读 resources/rom 里的小镜像 */
final class RomKit {
  private RomKit() {}

  static final int MB = 1 << 20;

  static Guard guard() {
    return new Guard(60000);
  }

  static byte[] b(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  static byte[] res(String name) throws IOException {
    try (InputStream in = RomKit.class.getResourceAsStream("/rom/" + name)) {
      if (in == null) throw new IOException("没有 " + name);
      return all(name.endsWith(".xz") ? new org.tukaani.xz.XZInputStream(in) : in);
    }
  }

  static byte[] all(InputStream in) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[1 << 16];
    for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
    return o.toByteArray();
  }

  static String text(InputStream in) throws IOException {
    return new String(all(in), StandardCharsets.UTF_8);
  }

  static String md5(byte[] b) throws Exception {
    return String.format("%032x", new BigInteger(1, MessageDigest.getInstance("MD5").digest(b)));
  }

  static byte[] cat(byte[]... l) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] x : l) o.write(x, 0, x.length);
    return o.toByteArray();
  }

  static byte[] pad(byte[] b, int to) {
    return java.util.Arrays.copyOf(b, (b.length + to - 1) / to * to);
  }

  static ByteBuffer le(int n) {
    return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
  }

  /** 和 make.py 里的 text() 一样 */
  static byte[] text(int seed, int size) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    long x = seed;
    while (o.size() < size) {
      x = x * 1103515245 + 12345 & 0x7fffffff;
      byte[] l = b(x % 97 + " line " + Long.toHexString(x >> 9) + " of the test file\n");
      o.write(l, 0, l.length);
    }
    return java.util.Arrays.copyOf(o.toByteArray(), size);
  }

  static File file(File dir, String name, byte[] b) throws IOException {
    File f = new File(dir, name);
    try (FileOutputStream o = new FileOutputStream(f)) {
      o.write(b);
    }
    return f;
  }

  static RomPackage open(byte[] b, String name) throws IOException {
    return RomPackage.open(Src.of(b), name, new Cache(4 << 20), guard());
  }

  static RomException refuse(RomException.Kind k, byte[] b, String name) throws IOException {
    try {
      open(b, name);
    } catch (RomException e) {
      if (e.kind != k) throw e;
      return e;
    }
    fail("应该拒绝");
    return null;
  }

  // ---- zip ----

  /** 名字、内容、名字、内容…… */
  static byte[] zip(boolean stored, Object... kv) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(o)) {
      for (int i = 0; i < kv.length; i += 2) {
        byte[] d = (byte[]) kv[i + 1];
        ZipEntry e = new ZipEntry((String) kv[i]);
        if (stored) {
          e.setMethod(ZipEntry.STORED);
          e.setSize(d.length);
          CRC32 c = new CRC32();
          c.update(d);
          e.setCrc(c.getValue());
        }
        z.putNextEntry(e);
        z.write(d);
        z.closeEntry();
      }
    }
    return o.toByteArray();
  }

  // ---- protobuf 和 payload.bin ----

  static byte[] var(long v) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    while ((v & ~0x7fL) != 0) {
      o.write((int) (v & 0x7f | 0x80));
      v >>>= 7;
    }
    o.write((int) v);
    return o.toByteArray();
  }

  static byte[] num(int field, long v) {
    return cat(var((long) field << 3), var(v));
  }

  static byte[] msg(int field, byte[]... v) {
    byte[] d = cat(v);
    return cat(var((long) field << 3 | 2), var(d.length), d);
  }

  static final class Pay {
    private final ByteArrayOutputStream data = new ByteArrayOutputStream();
    byte[] manifest = num(3, 4096);
    int step = 32768;
    /** 不是 null 时，整个分区的 SHA-256 写成它的（故意写错） */
    byte[] sum;

    /** 每一段用哪种压缩，轮着来：raw、xz、bz、zero（内容不全是零的那段会换成 raw） */
    Pay part(String name, byte[] img, String... how) throws Exception {
      byte[] ops = new byte[0];
      for (int p = 0, i = 0; p < img.length; p += step, i++) {
        byte[] d = java.util.Arrays.copyOfRange(img, p, Math.min(img.length, p + step));
        String h = how[i % how.length];
        boolean zero = true;
        for (byte x : d) zero &= x == 0;
        byte[] z = d;
        int type = 0;
        if (h.equals("zero") && zero) {
          type = 6;
          z = new byte[0];
        } else if (h.equals("xz")) {
          type = 8;
          ByteArrayOutputStream o = new ByteArrayOutputStream();
          try (org.tukaani.xz.XZOutputStream x = new org.tukaani.xz.XZOutputStream(o, new org.tukaani.xz.LZMA2Options(0))) {
            x.write(d);
          }
          z = dict(o.toByteArray(), 28);  // 真的包里写的是 64 MB 的字典，检查时要会改小
        } else if (h.equals("bz")) {
          type = 1;
          ByteArrayOutputStream o = new ByteArrayOutputStream();
          try (java.io.OutputStream x = new org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(o, 1)) {
            x.write(d);
          }
          z = o.toByteArray();
        }
        ops = cat(ops, op(type, z, p / 4096, (d.length + 4095) / 4096));
      }
      manifest = cat(manifest, msg(13, msg(1, b(name)), msg(7, num(1, img.length), msg(2, MessageDigest.getInstance("SHA-256").digest(sum == null ? img : sum))), ops));
      return this;
    }

    byte[] op(int type, byte[] z, long block, long blocks) throws Exception {
      byte[] o = cat(num(1, type), num(2, data.size()), num(3, z.length), msg(6, num(1, block), num(2, blocks)),
          msg(8, MessageDigest.getInstance("SHA-256").digest(z)));
      data.write(z, 0, z.length);
      return msg(8, o);
    }

    Pay raw(String name, long size, byte[] ops) {
      manifest = cat(manifest, msg(13, msg(1, b(name)), msg(7, num(1, size)), ops));
      return this;
    }

    byte[] done() {
      ByteBuffer h = ByteBuffer.allocate(24);
      h.put(b("CrAU")).putLong(2).putLong(manifest.length).putInt(0);
      return cat(h.array(), manifest, data.toByteArray());
    }
  }

  /** 把 xz 文件头里写的字典改成 code（28 是 64 MB，36 是 1 GB），CRC 补对 */
  static byte[] dict(byte[] xz, int code) {
    return dict(xz, 12, code);
  }

  /** 从 at 开始的那一块 */
  static byte[] dict(byte[] xz, int at, int code) {
    byte[] z = xz.clone();
    int size = ((z[at] & 0xff) + 1) * 4, p = at + 2;
    if (z[p] != 0x21) throw new AssertionError("不是 LZMA2");
    z[p + 2] = (byte) code;
    CRC32 c = new CRC32();
    c.update(z, at, size - 4);
    for (int i = 0; i < 4; i++) z[at + size - 4 + i] = (byte) (c.getValue() >>> 8 * i);
    return z;
  }

  // ---- 稀疏镜像、super、GPT ----

  /** 从 from 块起的 n 块放进稀疏镜像，别的跳过；全零的块写成填充 */
  static byte[] sparse(byte[] img, int from, int n) {
    int blocks = img.length / 4096;
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    int chunks = 0;
    for (int i = 0; i < blocks; i++) {
      boolean zero = true;
      for (int k = 0; k < 4096; k++) zero &= img[i * 4096 + k] == 0;
      int type = i < from || i >= from + n ? 0xcac3 : zero ? 0xcac2 : 0xcac1;
      ByteBuffer c = le(12).putShort((short) type).putShort((short) 0).putInt(1).putInt(12 + (type == 0xcac1 ? 4096 : type == 0xcac2 ? 4 : 0));
      o.write(c.array(), 0, 12);
      if (type == 0xcac1) o.write(img, i * 4096, 4096);
      if (type == 0xcac2) o.write(new byte[4], 0, 4);
      chunks++;
    }
    ByteBuffer h = le(28).putInt(SparseSrc.MAGIC).putShort((short) 1).putShort((short) 0).putShort((short) 28).putShort((short) 12)
        .putInt(4096).putInt(blocks).putInt(chunks).putInt(0);
    return cat(h.array(), o.toByteArray());
  }

  /** 每个分区切成两段，倒着放，看是不是真的按表来拼 */
  static byte[] superImg(Object... kv) {
    int n = kv.length / 2, at = MB;
    byte[] disk = new byte[MB];
    ByteBuffer pt = le(n * 52), et = le(n * 48);
    for (int i = 0; i < n; i++) {
      byte[] d = pad((byte[]) kv[i * 2 + 1], 4096);
      int half = d.length / 8192 * 4096;
      byte[] a = java.util.Arrays.copyOf(d, half), z = java.util.Arrays.copyOfRange(d, half, d.length);
      pt.put(java.util.Arrays.copyOf(b((String) kv[i * 2]), 36)).putInt(1).putInt(i * 2).putInt(d.length == 0 ? 0 : 2).putInt(0);
      et.putLong(a.length / 512).putInt(0).putLong((at + z.length) / 512).putInt(0);
      et.putLong(z.length / 512).putInt(0).putLong(at / 512).putInt(0);
      disk = cat(disk, z, a);
      at += d.length;
    }
    ByteBuffer g = le(52).putInt(SuperImg.GEOMETRY).putInt(52);
    g.putInt(40, 65536).putInt(44, 2).putInt(48, 4096);
    ByteBuffer h = le(256).putInt(0x414c5030).putShort((short) 10).putShort((short) 0).putInt(256);
    h.putInt(44, pt.capacity() + et.capacity());
    h.putInt(80, 0).putInt(84, n).putInt(88, 52).putInt(92, pt.capacity()).putInt(96, n * 2).putInt(100, 24);
    System.arraycopy(g.array(), 0, disk, 4096, 52);
    byte[] t = cat(h.array(), pt.array(), et.array());
    System.arraycopy(t, 0, disk, 12288, t.length);
    return disk;
  }

  static byte[] gpt(String name, byte[] part) {
    ByteBuffer d = le(MB + part.length);
    d.position(512);
    d.put(b("EFI PART"));
    d.putLong(512 + 72, 2).putInt(512 + 80, 4).putInt(512 + 84, 128);
    d.putLong(1024 + 32, MB / 512).putLong(1024 + 40, (MB + part.length) / 512 - 1);
    d.position(1024 + 56);
    d.put(name.getBytes(StandardCharsets.UTF_16LE));
    d.position(MB);
    d.put(part);
    return d.array();
  }

  // ---- ELF、APEX ----

  /** 只有一个 LOAD 段和依赖表的 arm64 ELF，后面跟着 tail */
  static byte[] elf(int machine, String tail, String... needed) {
    ByteArrayOutputStream names = new ByteArrayOutputStream();
    names.write(0);
    ByteBuffer dyn = le((needed.length + 3) * 16);
    for (String n : needed) {
      dyn.putLong(1).putLong(names.size());
      byte[] x = b(n + "\0");
      names.write(x, 0, x.length);
    }
    int strAt = 64 + 112, dynAt = strAt + names.size(), end = dynAt + dyn.capacity();
    dyn.putLong(5).putLong(0x10000 + strAt).putLong(10).putLong(names.size());
    ByteBuffer h = le(strAt).putInt(0x464c457f).put((byte) 2).put((byte) 1);
    h.putShort(18, (short) machine).putLong(32, 64).putShort(54, (short) 56).putShort(56, (short) 2);
    h.position(64);
    h.putInt(1).putInt(5).putLong(0).putLong(0x10000).putLong(0x10000).putLong(end).putLong(end).putLong(4096);
    h.putInt(2).putInt(6).putLong(dynAt).putLong(0x10000 + dynAt).putLong(0x10000 + dynAt).putLong(dyn.capacity()).putLong(dyn.capacity()).putLong(8);
    return cat(h.array(), names.toByteArray(), dyn.array(), b("\0" + tail + "\0"));
  }

  static byte[] apex(String name, String... libs) throws IOException {
    byte[] m = cat(msg(1, b(name)), num(2, 1));
    for (String l : libs) m = cat(m, msg(7, b(l)));
    return zip(true, "apex_manifest.pb", m, "apex_payload.img", new byte[4096]);
  }

  // ---- 内存里的文件系统 ----

  /** 路径 → 内容；以「-> 」开头的字符串是链接。目录自己补 */
  static final class MemFs extends RomFs {
    private static final class N extends Node {
      byte[] data = new byte[0];
      final Map<String, Long> kids = new TreeMap<>();
    }

    private final List<N> nodes = new ArrayList<>();
    int block = 4096;

    MemFs() {
      add(DIR);
    }

    private int add(int mode) {
      keep.clear();  // 测试里会改了再查
      N n = new N();
      n.mode = mode | 0755;
      nodes.add(n);
      return nodes.size() - 1;
    }

    private N dir(String[] w, int upTo) {
      N cur = nodes.get(0);
      for (int i = 0; i < upTo; i++) {
        if (w[i].isEmpty()) continue;
        Long k = cur.kids.get(w[i]);
        if (k == null) cur.kids.put(w[i], k = (long) add(DIR));
        cur = nodes.get(k.intValue());
      }
      return cur;
    }

    MemFs mkdir(String p) {
      String[] w = p.split("/");
      dir(w, w.length);
      return this;
    }

    MemFs rm(String p) {
      keep.clear();
      String[] w = p.split("/");
      if (dir(w, w.length - 1).kids.remove(w[w.length - 1]) == null) throw new AssertionError(p);
      return this;
    }

    MemFs put(String p, byte[] d) {
      String[] w = p.split("/");
      N up = dir(w, w.length - 1);
      int i = add(FILE);
      nodes.get(i).data = d;
      nodes.get(i).size = d.length;
      up.kids.put(w[w.length - 1], (long) i);
      return this;
    }

    MemFs put(String p, String s) {
      boolean l = s.startsWith("-> ");
      put(p, b(l ? s.substring(3) : s));
      if (l) nodes.get(nodes.size() - 1).mode = LINK | 0777;
      return this;
    }

    /** 照 ext4 的格式写成镜像（只够我们自己读：一个文件一段，没有位图、日志和权限标签）：要把整个包从头走到尾时用 */
    byte[] ext4() {
      int b = 4096, count = nodes.size() + 11, at = 2 + (count + 31) / 32;
      byte[][] body = new byte[nodes.size()][];
      for (int i = 0; i < body.length; i++) {
        N n = nodes.get(i);
        body[i] = n.data;
        if (!n.dir()) continue;
        byte[] d = new byte[0];
        int k = 0;
        for (Map.Entry<String, Long> e : n.kids.entrySet()) {  // 每项写成一整块，省得算
          byte[] s = b(e.getKey());
          d = java.util.Arrays.copyOf(d, ++k * b);
          System.arraycopy(le(8).putInt(no(e.getValue())).putShort((short) b).put((byte) s.length).put((byte) 0).array(), 0, d, (k - 1) * b, 8);
          System.arraycopy(s, 0, d, (k - 1) * b + 8, s.length);
        }
        body[i] = d;
      }
      long total = at;
      for (int i = 0; i < body.length; i++) if (!nodes.get(i).link()) total += (body[i].length + b - 1) / b;
      byte[] img = new byte[(int) total * b];
      java.nio.ByteBuffer w = java.nio.ByteBuffer.wrap(img).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      w.putInt(1024, count).putInt(1028, (int) total).putInt(1024 + 24, 2).putInt(1024 + 32, 32768).putInt(1024 + 40, count).putShort(1024 + 56, (short) 0xef53);
      w.putInt(1024 + 76, 1).putShort(1024 + 88, (short) 128).putInt(1024 + 96, 0x42);
      w.putInt(b + 8, 2);
      for (int i = 0; i < body.length; i++) {
        N n = nodes.get(i);
        int p = 2 * b + (no(i) - 1) * 128, blocks = (body[i].length + b - 1) / b;
        w.putShort(p, (short) n.mode).putInt(p + 4, body[i].length);
        if (n.link()) {
          System.arraycopy(body[i], 0, img, p + 40, body[i].length);
          continue;
        }
        w.putInt(p + 32, 0x80000).putShort(p + 40, (short) 0xf30a).putShort(p + 42, (short) (blocks == 0 ? 0 : 1)).putShort(p + 44, (short) 4);
        w.putShort(p + 56, (short) blocks).putInt(p + 60, at);
        System.arraycopy(body[i], 0, img, at * b, body[i].length);
        at += blocks;
      }
      return img;
    }

    private static int no(long i) {
      return i == 0 ? 2 : (int) i + 11;
    }

    @Override
    String type() {
      return "mem";
    }

    @Override
    int blockSize() {
      return block;
    }

    @Override
    long rootIno() {
      return 0;
    }

    @Override
    Node node(long ino) {
      return nodes.get((int) ino);
    }

    @Override
    Src data(Node n) {
      return Src.of(((N) n).data);
    }

    @Override
    List<Ent> readDir(Node n) {
      List<Ent> l = new ArrayList<>();
      for (Map.Entry<String, Long> e : ((N) n).kids.entrySet()) l.add(new Ent(e.getKey(), e.getValue()));
      return l;
    }

    @Override
    byte[] xattr(Node n, String name) {
      return null;
    }
  }

  // ---- 小镜像里的树 ----

  /** 把整棵树写成和 tree.txt 一样的清单 */
  static List<String> tree(RomFs fs) throws Exception {
    List<String> l = new ArrayList<>();
    walk(fs, fs.rootIno(), "", l, 0);
    java.util.Collections.sort(l);
    return l;
  }

  static void walk(RomFs fs, long ino, String p, List<String> l, int depth) throws Exception {
    if (depth > 30) throw RomException.broken("太深");
    for (RomFs.Ent e : new ArrayList<>(fs.list(ino))) {
      if (p.isEmpty() && e.name.equals("lost+found")) continue;
      RomFs.Node n = fs.node(e.ino);
      String q = p + "/" + e.name, lab = " " + fs.label(n) + " ";
      if (n.dir()) {
        l.add("D " + q + lab.replaceAll(" $", ""));
        walk(fs, e.ino, q, l, depth + 1);
      } else if (n.link()) {
        l.add("L " + q + lab + fs.target(n));
      } else if (n.file()) {
        if (n.size > 64 * MB) throw RomException.big("太大");
        l.add("F " + q + lab + n.size + " " + md5(fs.data(n).bytes(0, (int) n.size)));
      }
    }
  }

  static InputStream in(byte[] b) {
    return new ByteArrayInputStream(b);
  }
}
