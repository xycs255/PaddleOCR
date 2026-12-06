package com.xycs.vmbench;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 虚拟机用的 Android 14 系统：Google 官方的 arm64 模拟器镜像（Android SDK 里的
 * system-images;android-34;default;arm64-v8a，userdebug，只有 64 位）。
 *
 * <p>下载 zip（可断点续传、校验 SHA-1）后，边解压边拆：zip 里的 system.img 是一整块 GPT 磁盘，
 * 里面的 super 分区（动态分区）装着 system、vendor、product、system_ext、system_dlkm。
 * 按元数据把每个分区的数据段写成单独的镜像文件，system.img 本身（1.6 GB）不落盘。
 * 格式见 AOSP system/core/fs_mgr/liblp/include/liblp/metadata_format.h，和 android/tools/lpunpack.py 一致。
 */
public final class AndroidImage {
  static final String URL = "https://dl.google.com/android/repository/sys-img/android/arm64-v8a-34_r04.zip";
  static final long ZIP_SIZE = 705115396L;
  static final String ZIP_SHA1 = "d9f2011131919abe952814e041f16f317242c3fa";
  static final String[] PARTS = {"system", "vendor", "product", "system_ext", "system_dlkm"};
  private static final String VERSION = "android-34-r04";

  interface Progress {
    void step(String what, long done, long total);
  }

  final File dir;

  AndroidImage(File dir) {
    this.dir = dir;
  }

  File part(String name) {
    return new File(dir, name + ".img");
  }

  boolean ready() {
    File mark = new File(dir, "READY");
    if (!mark.exists()) return false;
    for (String p : PARTS) if (!part(p).exists()) return false;
    return true;
  }

  /** 下载（已下好的部分接着下）并拆包。完成后删掉 zip。 */
  void install(Progress pr) throws Exception {
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了目录 " + dir);
    File zip = new File(dir, "image.zip");
    download(zip, pr);
    pr.step("校验", 0, ZIP_SIZE);
    String sha = sha1(zip, pr);
    if (!sha.equals(ZIP_SHA1)) {
      if (!zip.delete()) zip.deleteOnExit();
      throw new IOException("校验不对（" + sha + "），已删掉，请重新下载");
    }
    unpack(zip, pr);
    try (FileOutputStream o = new FileOutputStream(new File(dir, "READY"))) {
      o.write(VERSION.getBytes(StandardCharsets.UTF_8));
    }
    if (!zip.delete()) zip.deleteOnExit();
  }

  /** 「暂停」：下载循环看到就停（已下的部分留着，下次接着下） */
  static volatile boolean pause;

  /** 已经下了多少（暂停后显示用） */
  long downloaded() {
    File zip = new File(dir, "image.zip");
    return zip.exists() ? zip.length() : 0;
  }

  /** 取消：删掉下了一半的 zip */
  void discardPartial() {
    new File(dir, "image.zip").delete();
  }

  private static void download(File zip, Progress pr) throws IOException {
    long have = zip.length();
    if (have == ZIP_SIZE) return;
    if (have > ZIP_SIZE) {
      zip.delete();
      have = 0;
    }
    HttpURLConnection c = (HttpURLConnection) new URL(URL).openConnection();
    c.setConnectTimeout(20000);
    c.setReadTimeout(60000);
    if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
    int code = c.getResponseCode();
    boolean append = code == 206;
    if (code != 200 && code != 206) throw new IOException("下载失败：HTTP " + code);
    if (!append) have = 0;
    try (InputStream in = new BufferedInputStream(c.getInputStream(), 1 << 16);
        FileOutputStream out = new FileOutputStream(zip, append)) {
      byte[] buf = new byte[1 << 16];
      int n;
      long last = 0;
      while ((n = in.read(buf)) > 0) {
        if (pause) throw new IOException("已暂停");
        out.write(buf, 0, n);
        have += n;
        if (have - last > (4 << 20)) {
          pr.step("下载", have, ZIP_SIZE);
          last = have;
        }
      }
    } finally {
      c.disconnect();
    }
    if (have != ZIP_SIZE) throw new IOException("下载不完整（" + have + " / " + ZIP_SIZE + "），再点一次会接着下");
  }

  private static String sha1(File f, Progress pr) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-1");
    try (InputStream in = new FileInputStream(f)) {
      byte[] buf = new byte[1 << 20];
      int n;
      long done = 0, last = 0;
      while ((n = in.read(buf)) > 0) {
        md.update(buf, 0, n);
        done += n;
        if (done - last > (32 << 20)) {
          pr.step("校验", done, ZIP_SIZE);
          last = done;
        }
      }
    }
    StringBuilder sb = new StringBuilder();
    for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b));
    return sb.toString();
  }

  // ---- 边解压边拆 super ----

  /** 一段要拷的数据：磁盘镜像里的位置 → 某个分区文件里的位置。 */
  private static final class Extent implements Comparable<Extent> {
    final long src, len, dst;
    final String part;

    Extent(long src, long len, String part, long dst) {
      this.src = src;
      this.len = len;
      this.part = part;
      this.dst = dst;
    }

    @Override
    public int compareTo(Extent o) {
      return Long.compare(src, o.src);
    }
  }

  /** 只能往前读的流，记着读到了哪。 */
  private static final class Cursor {
    final InputStream in;
    long pos;

    Cursor(InputStream in) {
      this.in = in;
    }

    byte[] read(int n) throws IOException {
      byte[] b = new byte[n];
      int off = 0;
      while (off < n) {
        int r = in.read(b, off, n - off);
        if (r < 0) throw new EOFException("镜像提前结束");
        off += r;
      }
      pos += n;
      return b;
    }

    void skipTo(long target) throws IOException {
      if (target < pos) throw new IOException("镜像布局不是顺序的，没法边解压边拆");
      byte[] buf = new byte[1 << 16];
      while (pos < target) {
        int r = in.read(buf, 0, (int) Math.min(buf.length, target - pos));
        if (r < 0) throw new EOFException("镜像提前结束");
        pos += r;
      }
    }
  }

  private static ByteBuffer le(byte[] b) {
    return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
  }

  private void unpack(File zip, Progress pr) throws IOException {
    try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 1 << 16))) {
      ZipEntry e;
      while ((e = z.getNextEntry()) != null) {
        if (e.getName().endsWith("/system.img")) {
          unpackDisk(new Cursor(z), e.getSize(), pr);
          return;
        }
      }
    }
    throw new IOException("zip 里没有 system.img");
  }

  private void unpackDisk(Cursor c, long total, Progress pr) throws IOException {
    final int SECTOR = 512;
    // GPT：第 1 扇区是表头，分区表从 entries_lba 开始
    byte[] head = c.read(2 * SECTOR);
    ByteBuffer h = le(head);
    if (!new String(head, SECTOR, 8, StandardCharsets.US_ASCII).equals("EFI PART")) throw new IOException("system.img 不是 GPT 磁盘");
    long entriesLba = h.getLong(SECTOR + 72);
    int count = h.getInt(SECTOR + 80), size = h.getInt(SECTOR + 84);
    c.skipTo(entriesLba * SECTOR);
    ByteBuffer t = le(c.read(count * size));
    long superOff = -1;
    for (int i = 0; i < count; i++) {
      byte[] nm = new byte[72];
      t.position(i * size + 56);
      t.get(nm);
      String name = new String(nm, StandardCharsets.UTF_16LE).replace("\0", "");
      if (name.equals("super")) superOff = t.getLong(i * size + 32) * SECTOR;
    }
    if (superOff < 0) throw new IOException("GPT 里没有 super 分区");

    // super：开头保留 4 KB，然后两份几何信息（各 4 KB），然后第一份元数据
    c.skipTo(superOff + 4096);
    ByteBuffer geo = le(c.read(4096));
    if (geo.getInt(0) != 0x616C4467) throw new IOException("super 的几何信息标记不对");
    c.skipTo(superOff + 4096 + 8192);
    ByteBuffer hdr = le(c.read(128));
    if (hdr.getInt(0) != 0x414C5030) throw new IOException("super 的元数据标记不对");
    int headerSize = hdr.getInt(8), tablesSize = hdr.getInt(44);
    c.skipTo(superOff + 4096 + 8192 + headerSize);
    ByteBuffer tables = le(c.read(tablesSize));
    int pOff = hdr.getInt(80), pNum = hdr.getInt(84), pSz = hdr.getInt(88);
    int eOff = hdr.getInt(92), eSz = hdr.getInt(100);

    List<Extent> todo = new ArrayList<>();
    List<RandomAccessFile> open = new ArrayList<>();
    try {
      java.util.Map<String, RandomAccessFile> files = new java.util.HashMap<>();
      for (int i = 0; i < pNum; i++) {
        int base = pOff + i * pSz;
        byte[] nm = new byte[36];
        tables.position(base);
        tables.get(nm);
        String name = new String(nm, StandardCharsets.US_ASCII).replace("\0", "");
        int first = tables.getInt(base + 40), num = tables.getInt(base + 44);
        long logical = 0;
        for (int k = 0; k < num; k++) {
          int eb = eOff + (first + k) * eSz;
          long sectors = tables.getLong(eb);
          int type = tables.getInt(eb + 8);
          long data = tables.getLong(eb + 12);
          if (type == 0) todo.add(new Extent(superOff + data * SECTOR, sectors * SECTOR, name, logical));
          logical += sectors * SECTOR;
        }
        File out = part(name);
        RandomAccessFile f = new RandomAccessFile(out, "rw");
        open.add(f);
        f.setLength(0);
        f.setLength(logical); // 零填充的段留成文件空洞
        files.put(name, f);
      }
      Collections.sort(todo);
      byte[] buf = new byte[1 << 20];
      long last = 0;
      for (Extent x : todo) {
        c.skipTo(x.src);
        RandomAccessFile f = files.get(x.part);
        f.seek(x.dst);
        long left = x.len;
        while (left > 0) {
          int r = c.in.read(buf, 0, (int) Math.min(buf.length, left));
          if (r < 0) throw new EOFException("镜像提前结束");
          f.write(buf, 0, r);
          c.pos += r;
          left -= r;
          if (c.pos - last > (32 << 20)) {
            pr.step("拆包", c.pos, total > 0 ? total : c.pos);
            last = c.pos;
          }
        }
      }
    } finally {
      for (RandomAccessFile f : open) f.close();
    }
  }
}
