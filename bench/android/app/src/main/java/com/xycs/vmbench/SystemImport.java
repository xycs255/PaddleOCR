package com.xycs.vmbench;

import com.xycs.vmbench.rom.RomSlot;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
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
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 导入的系统镜像（GSI 等）：用户在手机上选一个 system 镜像，App 拆成虚拟机能直接挂的原始镜像。
 *
 * <p>只换 system 分区：vendor、system_dlkm 和内核仍用原版模拟器镜像的（GSI 本来就是这样用的——
 * 一个通用的 system 配各家设备自己的 vendor）。GSI 的 system 里已经包含 product 和 system_ext
 * （根目录下 /product → /system/product 的链接），所以不再挂这两个盘。
 *
 * <p>另一种是下载的官方模拟器镜像（安卓 10 到 13，{@link #importImage}）：system 和它自己的 vendor 都从同一个包里来，
 * 有 product、system_ext 的也在，只有内核用 App 的，和 Android 14 原版没有关系。
 *
 * <p>认得的格式（可以套着来，比如 zip 里的 system.img.xz）：zip / tar / 7z（取 system.img）、gzip、xz、
 * lz4、bzip2、安卓稀疏镜像（img2simg 的格式），最里面要是 ext4 / erofs / f2fs 文件系统。全零的 4 KB 块不写，
 * 输出是稀疏文件，实际占用接近镜像里的数据量。
 *
 * <p>导入的系统用自己的 /data（userdata.img），和原版的分开：同一份 /data 换着系统用，
 * 应用和设置会对不上。
 */
final class SystemImport {
  interface Progress {
    void step(String what, long done, long total);
  }

  final File dir;
  /** 用户点了取消：下一次读文件时抛 {@link GuestShell.Cancelled} */
  volatile boolean cancel;
  /** 从哪来的（下载的系统：谁发布的、哪个构建），写在说明的括号里；手动导入的是空的 */
  String origin = "";

  SystemImport(File dir) {
    this.dir = dir;
  }

  File system() {
    return new File(dir, "system.img");
  }

  File userdata() {
    return new File(dir, "userdata.img");
  }

  File part(String name) {
    return new File(dir, name + ".img");
  }

  /** 整套的模拟器镜像才有：安卓的 API 级别。删掉系统后只剩 INFO，那时也没有它 */
  private File apiFile() {
    return new File(dir, "API");
  }

  /** 自带 vendor（官方模拟器镜像），开机用不着 Android 14 原版 */
  boolean ownVendor() {
    return apiFile().exists();
  }

  /** 自带 vendor 的系统是哪个 API 级别；手动导入的、GSI 不知道，是 0 */
  int api() {
    try (FileInputStream in = new FileInputStream(apiFile())) {
      byte[] b = new byte[8];
      int n = in.read(b);
      return Integer.parseInt(new String(b, 0, Math.max(n, 0), StandardCharsets.UTF_8).trim());
    } catch (IOException | NumberFormatException e) {
      return 0;
    }
  }

  private File romFile() {
    return new File(dir, "ROM");
  }

  /** 厂商的系统（从 OTA 包解出来的一组分区，{@link RomImport}）：vendor 用原版的，开机时还要照着挂一串 my_* */
  boolean maker() {
    return romFile().exists();
  }

  /** 厂商系统导入时记下的事；不是厂商系统、读不懂是 null */
  RomSlot rom() {
    if (!maker()) return null;
    try {
      return RomSlot.parse(new String(java.nio.file.Files.readAllBytes(romFile().toPath()), StandardCharsets.UTF_8));
    } catch (IOException e) {
      return null;
    }
  }

  /** 每个分区都在、大小都对 */
  private boolean romReady() {
    RomSlot r = rom();
    if (r == null) return false;
    for (String n : r.names()) if (part(n).length() != r.size(n)) return false;
    return true;
  }

  /** 自带的分区，按挂盘的顺序；GSI 只有 system */
  List<String> parts() {
    List<String> l = new ArrayList<>();
    for (String p : AndroidImage.PARTS) if (part(p).exists()) l.add(p);
    return l;
  }

  /** 导入的编号（目录名，g1、g2……） */
  String id() {
    return dir.getName();
  }

  /** 短名字：导入时的文件名（不带扩展名） */
  String title() {
    String s = titleOf(info());
    return s.isEmpty() ? "导入的系统 " + id() : s;
  }

  static String titleOf(String s) {
    int i = s.indexOf('（');
    if (i > 0) s = s.substring(0, i);
    return s.replaceAll("(?i)(\\.(img|zip|7z|tar|xz|gz|lz4|bz2|sparse))+$", "");
  }

  /** 认「是不是同一个系统」用的：文件名去掉扩展名 + 文件系统和大小（.img 和 .img.xz 导进来是一样的） */
  static String sameKey(String info) {
    int i = info.indexOf('（');
    return i <= 0 ? info.trim() : titleOf(info) + info.substring(i).trim();
  }

  boolean ready() {
    return system().exists() && new File(dir, "INFO").exists() && (!ownVendor() || part("vendor").exists()) && (!maker() || romReady());
  }

  /** 导入时记下的说明：原文件名、文件系统、大小 */
  String info() {
    try (FileInputStream in = new FileInputStream(new File(dir, "INFO"))) {
      byte[] b = new byte[4096];
      int n = in.read(b);
      return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
    } catch (IOException e) {
      return "";
    }
  }

  void delete() {
    File[] fs = dir.listFiles();
    if (fs != null) for (File f : fs) f.delete();
    dir.delete();
  }

  /** 只清掉导入系统的 /data（下次启动重新格式化） */
  boolean wipeData() {
    return !userdata().exists() || userdata().delete();
  }

  /**
   * 从 in 读镜像（文件名 name 只用来提示），写成 dir/system.img。原来导入的会被替换，
   * /data 也一起清掉（换了系统，旧数据对不上）。返回一行说明。
   */
  String importFrom(InputStream in, String name, long size, Progress pr) throws IOException {
    return importFrom(in, name, size, pr, null);
  }

  /** 7z 只能随机读：seek 是同一个文件的通道（读不到就是 null，碰到 7z 报错） */
  String importFrom(InputStream in, String name, long size, Progress pr, java.nio.channels.FileChannel seek)
      throws IOException {
    this.seek = seek;
    this.pr = pr;
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了目录 " + dir);
    File tmp = new File(dir, "system.img.part");
    tmp.delete();
    Counting counting = new Counting(in, size, pr);
    String fs;
    try {
      fs = unpack(new BufferedInputStream(counting, 1 << 16), tmp, name, 0);
    } catch (IOException | RuntimeException e) {
      tmp.delete();
      throw e;
    }
    // 旧的镜像、INFO、/data 一起删（刚解好的 .part 留着）
    File[] old = dir.listFiles();
    if (old != null) for (File f : old) if (!f.equals(tmp)) f.delete();
    if (!tmp.renameTo(system())) throw new IOException("改不了名 " + tmp);
    String line = line(name, fs, system().length());
    write(new File(dir, "INFO"), line);
    return line;
  }

  /**
   * 官方模拟器镜像的 zip：按 {@link AndroidImage#unpack} 拆成 system、vendor 等几个分区，都放在这个目录里。
   * dir 必须是新的空位置。返回写进 INFO 的那一行。
   */
  String importImage(File zip, String name, int api, Progress pr) throws IOException {
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了目录 " + dir);
    List<String> got = AndroidImage.unpack(zip, dir, new Downloader(() -> cancel), (w, d, t) -> pr.step("导入系统镜像", d, t));
    if (!got.contains("system") || !got.contains("vendor")) throw new IOException("镜像里缺 system 或 vendor 分区（有：" + String.join("、", got) + "）");
    String fs = checkFs(system());
    checkFs(part("vendor"));
    long size = 0;
    for (String p : parts()) size += part(p).length();
    write(apiFile(), "" + api);
    String line = line(name, fs, size);
    write(new File(dir, "INFO"), line);  // 最后写：有它才算导入完
    return line;
  }

  /**
   * 厂商的 OTA 包（检查过、{@link RomSlot#why} 是 null 的）：分区都解到这个目录里。dir 必须是新的空位置。返回写进 INFO 的那一行。
   * 不写 API 文件：有它就当成自带 vendor 的模拟器镜像了。
   */
  String importRom(java.nio.channels.FileChannel ch, String name, RomSlot rom, com.xycs.vmbench.rom.RomUnpack un, Progress pr) throws IOException {
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了目录 " + dir);
    un.run(ch, name, rom, dir, (part, d, all) -> {
      if (cancel) un.cancel();
      pr.step("解开 " + part, d, all);
    });
    if (cancel) throw new GuestShell.Cancelled();
    origin = "厂商包";
    String fs = checkFs(system());
    write(romFile(), rom.text());
    if (!romReady()) throw new IOException("写下来的记录读不回来");  // 有 INFO 却用不了的，系统库里看不到，也删不掉
    String line = line(rom.title(), fs, rom.bytes());
    write(new File(dir, "INFO"), line);  // 最后写：有它才算导入完
    SparseFiles.syncDir(dir);
    return line;
  }

  private String line(String name, String fs, long size) {
    return String.format(Locale.ROOT, "%s（%s，%.0f MB%s）", name, fs, size / 1048576.0, origin.isEmpty() ? "" : "，" + origin);
  }

  private static void write(File f, String s) throws IOException {
    try (FileOutputStream o = new FileOutputStream(f)) {
      o.write(s.getBytes(StandardCharsets.UTF_8));
      o.getFD().sync();
    }
  }

  // ---- 按文件头一层层拆 ----

  private java.nio.channels.FileChannel seek;
  private Progress pr;

  private static final int PEEK = 4096;

  private String unpack(BufferedInputStream in, File out, String name, int depth) throws IOException {
    if (depth > 4) throw new IOException("压缩套了太多层");
    in.mark(PEEK);
    byte[] h = new byte[PEEK];
    int n = readFully(in, h);
    in.reset();
    if (n >= 4 && h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4) return fromZip(in, out, depth);
    if (n >= 2 && (h[0] & 0xff) == 0x1f && (h[1] & 0xff) == 0x8b)
      return unpack(new BufferedInputStream(new GZIPInputStream(in, 1 << 16), 1 << 16), out, name, depth + 1);
    if (n >= 6 && (h[0] & 0xff) == 0xfd && h[1] == '7' && h[2] == 'z' && h[3] == 'X' && h[4] == 'Z' && h[5] == 0)
      return unpack(new BufferedInputStream(new org.tukaani.xz.XZInputStream(in), 1 << 16), out, name, depth + 1);
    if (n >= 4 && le32(h, 0) == SPARSE_MAGIC) {
      writeSparse(in, out);
      return checkFs(out);
    }
    if (n >= 4 && (h[0] & 0xff) == 0x04 && (h[1] & 0xff) == 0x22 && (h[2] & 0xff) == 0x4d && (h[3] & 0xff) == 0x18)
      return unpack(new BufferedInputStream(
          new org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream(in, true), 1 << 16),
          out, name, depth + 1);
    if (n >= 4 && le32(h, 0) == 0x184c2102)
      throw new IOException("是老格式的 lz4（lz4 -l），App 不会解，请先在电脑上解压成 .img");
    if (n >= 4 && h[0] == 'B' && h[1] == 'Z' && h[2] == 'h' && h[3] >= '1' && h[3] <= '9')
      return unpack(new BufferedInputStream(
          new org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(in, true), 1 << 16),
          out, name, depth + 1);
    if (n >= 4 && (h[0] & 0xff) == 0x28 && (h[1] & 0xff) == 0xb5 && (h[2] & 0xff) == 0x2f && (h[3] & 0xff) == 0xfd)
      throw new IOException("是 zstd 压缩的，App 还不会解，请先在电脑上解压成 .img");
    if (n >= 6 && h[0] == '7' && h[1] == 'z' && (h[2] & 0xff) == 0xbc && (h[3] & 0xff) == 0xaf) {
      if (depth == 0 && seek != null) return from7z(seek, out, depth);
      throw new IOException("是套在别的压缩包里的 7z，App 不会解，请先解压出 system.img 或 7z 本身再导入");
    }
    if (n >= 262 && h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r')
      return fromTar(in, out, depth);
    if (n >= 4 && h[0] == 'R' && h[1] == 'a' && h[2] == 'r' && h[3] == '!')
      throw new IOException("是 rar 压缩包，App 不会解，请先解压出 system.img");
    String fs = fsType(h, n);
    if (fs != null) {
      writeRaw(in, out);
      return fs;
    }
    if (isSuper(in))
      throw new IOException("这是 super（动态分区）镜像，不是单独的 system 镜像。现在只支持导入 system.img（GSI）");
    throw new IOException("认不出「" + name + "」的格式（开头 " + hex(h, 0, Math.min(n, 8)) + "）。"
        + "支持：system.img（ext4 / erofs）、安卓稀疏镜像、以及它们的 .zip / .7z / .tar / .gz / .xz / .lz4 / .bz2");
  }

  /** super 镜像：偏移 4096 处是动态分区的几何信息（liblp 的 LP_METADATA_GEOMETRY_MAGIC） */
  private static boolean isSuper(BufferedInputStream in) throws IOException {
    in.mark(PEEK + 8);
    byte[] h = new byte[PEEK + 4];
    int n = readFully(in, h);
    in.reset();
    return n == h.length && le32(h, PEEK) == LP_GEOMETRY_MAGIC;
  }

  /** 不是 system 的分区镜像：zip 里碰到这些不取 */
  private static final String NOT_SYSTEM =
      "(boot|init_boot|vendor_boot|recovery|dtbo|vbmeta.*|vendor.*|odm.*|product.*|system_ext.*|system_dlkm.*|super.*|userdata.*|cache|persist|modem.*|.*logo.*)";

  /**
   * zip：取名字是 system.img（或 system.img.xz / .gz、system_a.img 之类）的那一项；没有就取唯一一个不像别的分区的
   * 镜像（GSI 的 zip 里常常只有一个「lineage-21.0-…-arm64_bvN.img」之类的文件）。zip 只能顺着读，所以是碰到就取。
   */
  private String fromZip(InputStream raw, File out, int depth) throws IOException {
    ZipInputStream z = new ZipInputStream(raw);
    List<String> names = new ArrayList<>();
    ZipEntry e;
    while ((e = z.getNextEntry()) != null) {
      String full = e.getName();
      names.add(full);
      if (!e.isDirectory() && looksLikeSystem(full, e.getSize()))
        return unpack(new BufferedInputStream(z, 1 << 16), out, full, depth + 1);
    }
    throw noSystem("zip", names);
  }

  /** tar（有的 GSI 打成 .tar / .tar.xz）：和 zip 一样顺着读、碰到就取 */
  private String fromTar(InputStream raw, File out, int depth) throws IOException {
    org.apache.commons.compress.archivers.tar.TarArchiveInputStream t =
        new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(raw);
    List<String> names = new ArrayList<>();
    org.apache.commons.compress.archivers.tar.TarArchiveEntry e;
    while ((e = t.getNextEntry()) != null) {
      names.add(e.getName());
      if (e.isFile() && looksLikeSystem(e.getName(), e.getSize()))
        return unpack(new BufferedInputStream(t, 1 << 16), out, e.getName(), depth + 1);
    }
    throw noSystem("tar", names);
  }

  /**
   * 7z：目录在文件末尾，要随机读，所以只认最外层的 7z（手机上选的那个文件本身）。先找名字是 system 的，
   * 没有再取别的像镜像的。进度按解出来的字节报。
   */
  private String from7z(java.nio.channels.FileChannel ch, File out, int depth) throws IOException {
    ch.position(0);
    org.apache.commons.compress.archivers.sevenz.SevenZFile z =
        org.apache.commons.compress.archivers.sevenz.SevenZFile.builder().setSeekableByteChannel(ch).get();
    List<String> names = new ArrayList<>();
    org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry pick = null;
    for (org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry e : z.getEntries()) {
      names.add(e.getName());
      if (e.isDirectory() || !e.hasStream() || !looksLikeSystem(e.getName(), e.getSize())) continue;
      if (pick == null || isSystemName(e.getName()) && !isSystemName(pick.getName())) pick = e;
    }
    if (pick == null) throw noSystem("7z", names);
    InputStream in = z.getInputStream(pick);
    return unpack(new BufferedInputStream(new Counting(in, pick.getSize(), pr), 1 << 16), out, pick.getName(),
        depth + 1);
  }

  private static String baseName(String full) {
    return full.substring(full.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
  }

  private static final String PACKED = "(xz|gz|lz4|bz2)";

  /** 名字就是 system.img（或 system_a.img、system.img.xz、system.sparse.img 之类） */
  static boolean isSystemName(String full) {
    String base = baseName(full);
    return base.matches("system(_a)?(\\.sparse)?\\.img(\\.(sparse|xz|gz|lz4|bz2))?");
  }

  /**
   * 压缩包里的这一项像不像 system 镜像：名字是 system.img，或者是个不像别的分区的大 .img（GSI 的包里常常
   * 只有一个「lineage-21.0-…-arm64_bvN.img」之类的文件）。size 不知道时是 -1。
   */
  static boolean looksLikeSystem(String full, long size) {
    if (isSystemName(full)) return true;
    String base = baseName(full);
    String stem = base.replaceAll("\\." + PACKED + "$", "").replaceAll("(\\.sparse)?\\.img$", "");
    return base.matches(".*\\.img(\\." + PACKED + ")?") && !stem.matches(NOT_SYSTEM) && size != 0
        && (size < 0 || size > (64L << 20));
  }

  private static IOException noSystem(String kind, List<String> names) {
    return new IOException(kind + " 里没有 system.img（里面有：" + String.join("、", names.subList(0, Math.min(names.size(), 12)))
        + (names.size() > 12 ? " 等 " + names.size() + " 个" : "") + "）");
  }

  // ---- 原始镜像：全零块跳过（稀疏文件） ----

  private static void writeRaw(InputStream in, File out) throws IOException {
    byte[] blk = new byte[1 << 20];
    long pos = 0;
    try (RandomAccessFile f = new RandomAccessFile(out, "rw")) {
      int n;
      while ((n = readFully(in, blk)) > 0) {
        writeSkippingZeros(f, pos, blk, n);
        pos += n;
        if (n < blk.length) break;
      }
      f.setLength(pos);
    }
  }

  /** 按 4 KB 写，全零的块不写（文件里留洞） */
  private static void writeSkippingZeros(RandomAccessFile f, long pos, byte[] b, int n) throws IOException {
    int i = 0;
    while (i < n) {
      int len = Math.min(4096, n - i);
      boolean zero = true;
      for (int k = i; k < i + len; k++) {
        if (b[k] != 0) {
          zero = false;
          break;
        }
      }
      if (!zero) {
        // 把相邻的非零块一起写
        int j = i + len;
        while (j < n) {
          int l2 = Math.min(4096, n - j);
          boolean z2 = true;
          for (int k = j; k < j + l2; k++) {
            if (b[k] != 0) {
              z2 = false;
              break;
            }
          }
          if (z2) break;
          j += l2;
        }
        f.seek(pos + i);
        f.write(b, i, j - i);
        i = j;
      } else {
        i += len;
      }
    }
  }

  // ---- 安卓稀疏镜像（system/core/libsparse/sparse_format.h） ----

  private static final int SPARSE_MAGIC = 0xed26ff3a;
  private static final int CHUNK_RAW = 0xcac1, CHUNK_FILL = 0xcac2, CHUNK_DONT_CARE = 0xcac3, CHUNK_CRC32 = 0xcac4;
  private static final int LP_GEOMETRY_MAGIC = 0x616c4467;

  static void writeSparse(InputStream in0, File out) throws IOException {
    writeSparse(in0, out, -1);
  }

  /**
   * want >= 0：读备份里的 /data。大小必须正好是它；不许有填充段（App 自己从不写）——那种段几个字节就能写出几 GB，
   * 空间检查和取消都挂在读上，管不到。
   */
  static void writeSparse(InputStream in0, File out, long want) throws IOException {
    DataInputStream in = new DataInputStream(in0);
    byte[] hb = new byte[28];
    in.readFully(hb);
    ByteBuffer hdr = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN);
    hdr.getInt();  // magic
    int major = hdr.getShort() & 0xffff;
    hdr.getShort();  // minor
    int fileHdr = hdr.getShort() & 0xffff;
    int chunkHdr = hdr.getShort() & 0xffff;
    long blkSz = hdr.getInt() & 0xffffffffL;
    long totalBlks = hdr.getInt() & 0xffffffffL;
    long totalChunks = hdr.getInt() & 0xffffffffL;
    if (major != 1 || fileHdr < 28 || chunkHdr < 12 || blkSz == 0 || blkSz % 4 != 0 || blkSz > (1 << 20))
      throw new IOException("稀疏镜像的文件头不对");
    if (want >= 0 && totalBlks * blkSz != want) throw new IOException("备份里 /data 的大小对不上");
    skipFully(in, fileHdr - 28);
    byte[] ch = new byte[chunkHdr];
    byte[] buf = new byte[1 << 20];
    long blk = 0;
    try (RandomAccessFile f = new RandomAccessFile(out, "rw")) {
      for (long c = 0; c < totalChunks; c++) {
        in.readFully(ch);
        ByteBuffer cb = ByteBuffer.wrap(ch).order(ByteOrder.LITTLE_ENDIAN);
        int type = cb.getShort() & 0xffff;
        cb.getShort();
        long blocks = cb.getInt() & 0xffffffffL;
        long total = cb.getInt() & 0xffffffffL;
        long data = total - chunkHdr;
        long pos = blk * blkSz;
        if (type != CHUNK_CRC32 && blk + blocks > totalBlks) throw new IOException("稀疏镜像第 " + c + " 段超出了总大小");
        switch (type) {
          case CHUNK_RAW: {
            if (data != blocks * blkSz) throw new IOException("稀疏镜像第 " + c + " 段长度不对");
            long left = data;
            long p = pos;
            while (left > 0) {
              int n = (int) Math.min(buf.length, left);
              in.readFully(buf, 0, n);
              writeSkippingZeros(f, p, buf, n);
              p += n;
              left -= n;
            }
            break;
          }
          case CHUNK_FILL: {
            if (want >= 0) throw new IOException("备份文件坏了或者不完整");
            if (data != 4) throw new IOException("稀疏镜像第 " + c + " 段填充长度不对");
            byte[] v = new byte[4];
            in.readFully(v);
            if (v[0] != 0 || v[1] != 0 || v[2] != 0 || v[3] != 0) {
              int fillLen = (int) Math.min(buf.length, blocks * blkSz);
              for (int i = 0; i < fillLen; i++) buf[i] = v[i & 3];
              long left = blocks * blkSz;
              long p = pos;
              while (left > 0) {
                int n = (int) Math.min(fillLen, left);
                f.seek(p);
                f.write(buf, 0, n);
                p += n;
                left -= n;
              }
            }
            break;
          }
          case CHUNK_DONT_CARE:
            if (data != 0) skipFully(in, data);
            break;
          case CHUNK_CRC32:
            skipFully(in, data);
            break;
          default:
            throw new IOException(String.format(Locale.ROOT, "稀疏镜像里有不认识的段类型 0x%x", type));
        }
        if (type != CHUNK_CRC32) blk += blocks;
      }
      if (blk != totalBlks) throw new IOException("稀疏镜像的块数对不上（" + blk + " / " + totalBlks + "）");
      f.setLength(totalBlks * blkSz);
    }
  }

  // ---- 文件系统 ----

  private static String fsType(byte[] h, int n) {
    if (n >= 1082 && (h[1080] & 0xff) == 0x53 && (h[1081] & 0xff) == 0xef) return "ext4";
    if (n >= 1028 && le32(h, 1024) == 0xe0f5e1e2) return "erofs";
    if (n >= 1028 && le32(h, 1024) == 0xf2f52010) return "f2fs";
    return null;
  }

  private static String checkFs(File f) throws IOException {
    byte[] h = new byte[PEEK];
    try (FileInputStream in = new FileInputStream(f)) {
      int n = readFully(in, h);
      String fs = fsType(h, n);
      if (fs == null) throw new IOException("解出来的镜像不是 ext4 / erofs / f2fs（开头 " + hex(h, 1024, 4) + "）");
      return fs;
    }
  }

  // ---- 小工具 ----

  private static int le32(byte[] b, int o) {
    return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24;
  }

  private static String hex(byte[] b, int o, int n) {
    StringBuilder sb = new StringBuilder();
    for (int i = o; i < o + n && i < b.length; i++) sb.append(String.format(Locale.ROOT, "%02x", b[i] & 0xff));
    return sb.toString();
  }

  private static int readFully(InputStream in, byte[] b) throws IOException {
    int n = 0;
    while (n < b.length) {
      int r = in.read(b, n, b.length - n);
      if (r < 0) break;
      n += r;
    }
    return n;
  }

  private static void skipFully(InputStream in, long n) throws IOException {
    byte[] tmp = new byte[8192];
    while (n > 0) {
      int r = in.read(tmp, 0, (int) Math.min(tmp.length, n));
      if (r < 0) throw new EOFException();
      n -= r;
    }
  }

  /** 数读了多少字节（原始文件，压缩前），报进度 */
  private final class Counting extends java.io.FilterInputStream {
    private final long total;
    private final Progress pr;
    private long done, lastReport;

    Counting(InputStream in, long total, Progress pr) {
      super(in);
      this.total = total;
      this.pr = pr;
    }

    private void count(long n) throws IOException {
      if (cancel) throw new GuestShell.Cancelled();
      if (n <= 0) return;
      done += n;
      if (done - lastReport >= (8 << 20)) {
        lastReport = done;
        pr.step("导入系统镜像", done, total);
      }
    }

    @Override
    public int read() throws IOException {
      int r = super.read();
      if (r >= 0) count(1);
      return r;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int r = super.read(b, off, len);
      count(r);
      return r;
    }

    @Override
    public long skip(long n) throws IOException {
      long r = super.skip(n);
      count(r);
      return r;
    }
  }
}
