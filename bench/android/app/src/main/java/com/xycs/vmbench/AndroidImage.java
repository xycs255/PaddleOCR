package com.xycs.vmbench;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

  interface Progress extends Downloader.Progress {}

  /** 正在用的镜像。换新的时先在旁边的 {@link #fresh} 里下好、拆好，再整个目录改名换上：中途断网、被杀，旧的一直能用 */
  final File dir;
  /** 新的一份：下载包和拆出来的分区都在这里，全好了才有 READY */
  final File fresh;
  /** 换上的那一瞬间旧的放这里，换完就删 */
  private final File old;

  // 测试里换成小文件和假网络
  long zipSize = ZIP_SIZE;
  String zipSha1 = ZIP_SHA1;
  Net net = from -> Downloader.http(URL, from);

  AndroidImage(File dir) {
    this.dir = dir;
    fresh = new File(dir.getPath() + ".new");
    old = new File(dir.getPath() + ".old");
    recover();
  }

  File part(String name) {
    return new File(dir, name + ".img");
  }

  boolean ready() {
    return ready(dir);
  }

  private static boolean ready(File d) {
    if (!new File(d, "READY").exists()) return false;
    for (String p : PARTS) if (!new File(d, p + ".img").exists()) return false;
    return true;
  }

  private File zip() {
    return new File(fresh, "image.zip");
  }

  /** 上次停在换目录的半路、或者 v125 以前下了一半：收拾好。App 刚打开、还没有虚拟机在跑时调（构造函数里） */
  private void recover() {
    if (!ready(dir) && ready(old) && !ready(fresh)) {
      VmStore.deleteTree(dir);
      old.renameTo(dir);
    }
    if (ready(fresh)) {  // 下好了但没来得及换（当时有虚拟机开着，或者正换到一半）
      try {
        commit();
      } catch (IOException ignored) {  // 换不了就留着，下次再换
      }
    }
    if (ready(dir)) VmStore.deleteTree(old);
    // 以前的版本把下载包直接放在正式目录里：挪过来接着下
    File legacy = new File(dir, "image.zip");
    if (legacy.exists()) {
      if (ready(dir) || zip().exists()) legacy.delete();
      else if (fresh.isDirectory() || fresh.mkdirs()) legacy.renameTo(zip());
    }
    // 以前拆到一半的分区（没有 READY，用不了）白占 1 GB 多
    if (dir.isDirectory() && !new File(dir, "READY").exists()) for (String p : PARTS) part(p).delete();
  }

  /** 新的一份已经下好、还没换上（在等虚拟机关机） */
  boolean pending() {
    return ready(fresh);
  }

  /** 把下好的新镜像换上。有虚拟机开着时不能调（它正用着旧的）。旧的只改名，由 {@link #dropOld} 去删（删 1 GB 多要一会儿） */
  synchronized void commit() throws IOException {
    if (!ready(fresh)) throw new IOException("新的镜像还没下好");
    zip().delete();
    if (dir.exists()) {
      VmStore.deleteTree(old);
      if (!dir.renameTo(old)) throw new IOException("旧的系统镜像挪不开");
    }
    if (!fresh.renameTo(dir)) {
      old.renameTo(dir);
      throw new IOException("新的系统镜像换不上");
    }
  }

  void dropOld() {
    if (ready(dir)) VmStore.deleteTree(old);
  }

  /** 正在用的 + 下到一半的，一共占多少 */
  long usedBytes() {
    return VmStore.usedBytes(dir) + VmStore.usedBytes(fresh) + VmStore.usedBytes(old);
  }

  void deleteAll() {
    VmStore.deleteTree(fresh);
    VmStore.deleteTree(dir);
    VmStore.deleteTree(old);
  }

  /** 下载（已下好的部分接着下）并拆包，放在 {@link #fresh}；换上去是 {@link #commit} 的事 */
  void install(Progress pr, DownloadRetry.Env env) throws Exception {
    if (pending()) return;
    if (!fresh.isDirectory() && !fresh.mkdirs()) throw new IOException("建不了目录 " + fresh);
    File zip = zip();
    DownloadRetry.run(() -> dl.fetch(zip, zipSize, net, pr), env);
    pr.step("校验", 0, zipSize);
    String sha = dl.digest(zip, "SHA-1", zipSize, pr);
    if (!sha.equals(zipSha1)) {
      if (!zip.delete()) zip.deleteOnExit();
      throw new IOException("下载的文件不完整或被改过（校验对不上），已经删掉，请重新下载");
    }
    pr.step("拆包", 0, 1);
    unpack(zip, fresh, dl, pr);
    try (FileOutputStream o = new FileOutputStream(new File(fresh, "READY"))) {
      o.write(VERSION.getBytes(StandardCharsets.UTF_8));
      o.getFD().sync();
    }
    zip.delete();
  }

  /** 「暂停」/「取消」：下载、校验、拆包的循环看到就停（已下的部分留着，下次接着下） */
  static volatile boolean pause;
  private final Downloader dl = new Downloader(() -> pause);

  /** 停下来 */
  void stop() {
    pause = true;
    dl.disconnect();
  }

  /** 已经下了多少（暂停后显示用） */
  long downloaded() {
    return zip().length();
  }

  /** 取消：下了一半的（或者下好了还没换上的）新镜像删掉，正在用的不动 */
  void discardPartial() {
    VmStore.deleteTree(fresh);
  }

  // 下载本身在 Downloader（和 GSI 共用）；这两个名字留着给测试里的假网络用
  interface Conn extends Downloader.Conn {}

  interface Net extends Downloader.Net {}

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

  /**
   * zip 里的 system.img（整块磁盘）拆成一个分区一个文件，放进 into，返回拆出了哪些分区。
   * 老版本的官方模拟器镜像（{@link SystemImport#importImage}）是一样的格式，只是分区少几个。
   */
  static List<String> unpack(File zip, File into, Downloader dl, Downloader.Progress pr) throws IOException {
    try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 1 << 16))) {
      ZipEntry e;
      while ((e = z.getNextEntry()) != null) {
        if (e.getName().endsWith("/system.img")) {
          return unpackDisk(new Cursor(z), e.getSize(), into, dl, pr);
        }
      }
    }
    throw new IOException("zip 里没有 system.img");
  }

  private static List<String> unpackDisk(Cursor c, long total, File into, Downloader dl, Downloader.Progress pr) throws IOException {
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
    List<String> parts = new ArrayList<>();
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
        File out = new File(into, name + ".img");
        RandomAccessFile f = new RandomAccessFile(out, "rw");
        open.add(f);
        f.setLength(0);
        f.setLength(logical); // 零填充的段留成文件空洞
        files.put(name, f);
        parts.add(name);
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
          dl.checkStop();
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
      // 写 READY 之前数据要真的落盘：手机这时断电，不能留下看着好、其实残缺的镜像
      for (RandomAccessFile f : open) f.getFD().sync();
      return parts;
    } finally {
      for (RandomAccessFile f : open) f.close();
    }
  }
}
