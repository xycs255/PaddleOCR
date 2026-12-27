package com.xycs.vmbench.rom;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;

/**
 * 「系统文件直接映射」的仓库：从压缩的系统镜像里取出常用的只读文件，按 4 KB 对齐排在一个大文件里，内核让手机直接从它映射。
 * 格式是内核那边定的（内核参数 um_direct_store，内核里的读法是 um_direct），这里是读和核对；写在 {@link DirectBuild}。所有数字都是小端。
 *
 * <p>旁边还有一份 {@link #facts 说明}：生成时每个镜像文件的大小、修改时间、inode。开机前对不上就不用，因为内核会相信标着「可靠」的镜像没有变过。
 */
public final class DirectStore {
  static final byte[] MAGIC = "UMDSTORE".getBytes(StandardCharsets.US_ASCII);
  static final int VERSION = 1, PAGE = 4096, HEAD = 4096, IMAGE = 256, ENTRY = 64;
  static final int EROFS = 1, EXT4 = 2;
  /** 镜像：虚拟机改不了它，和生成时是同一份；放在另一个镜像的文件里 */
  static final int STRONG = 1, IN_FILE = 2;
  static final int MAX_IMAGES = 256, MAX_FILES = 65536, NAME = 63;
  /** 数据区的上限：内核的文件窗默认就这么大 */
  static final long MAX_DATA = 4L << 30;
  static final int ZERO_CRC = 0xC71C0011;

  /** 仓库、说明的文件名，放在系统镜像的目录里：删系统时一起删，算占用时一起算 */
  public static final String FILE = "direct.bin", FACTS = "direct.txt", TMP = "direct.tmp";
  private static final String FACTS_HEAD = "vmdirect 1";
  /** 挑文件的规矩改了就加一：旧仓库照样能用，有空时重做 */
  public static final int RULES = 1;

  static final class Img {
    int type, flags, first, count, parent;
    byte[] id;
    long fsSize, parentIno, parentOff;
    String name;
  }

  static final class Ent {
    long ino, size, at;
    int inodeCrc;
    byte[] sha;
  }

  final File file;
  final List<Img> images = new ArrayList<>();
  final List<Ent> files = new ArrayList<>();
  byte[] storeId;
  long created, total, pages, crcAt, dataAt;

  private DirectStore(File f) {
    file = f;
  }

  public int fileCount() {
    return files.size();
  }

  public int imageCount() {
    return images.size();
  }

  public long bytes() {
    return total;
  }

  /** Unix 秒 */
  public long created() {
    return created;
  }

  /** 内核日志里写的编号 */
  public String id() {
    return RomExtract.hex(storeId);
  }

  // ---- 读 ----

  private static IOException bad(String what) {
    return new IOException("仓库不对：" + what);
  }

  static ByteBuffer le(byte[] b) {
    return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
  }

  static int crc(byte[] b, int off, int len) {
    CRC32 c = new CRC32();
    c.update(b, off, len);
    return (int) c.getValue();
  }

  static boolean zero(byte[] b, int from, int to) {
    for (int i = from; i < to; i++) if (b[i] != 0) return false;
    return true;
  }

  /** 读满；差一点就算坏 */
  static void full(FileChannel ch, long pos, byte[] b, int len) throws IOException {
    ByteBuffer x = ByteBuffer.wrap(b, 0, len);
    while (x.hasRemaining()) if (ch.read(x, pos + x.position()) <= 0) throw bad("读到一半没有了");
  }

  /** 头和三张表都核对一遍（几毫秒），不碰数据区。哪里不对都抛异常 */
  public static DirectStore open(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "r"); FileChannel ch = r.getChannel()) {
      DirectStore s = new DirectStore(f);
      if (ch.size() < HEAD) throw bad("太小");
      byte[] b = new byte[HEAD];
      full(ch, 0, b, HEAD);
      ByteBuffer h = le(b);
      if (!Arrays.equals(Arrays.copyOf(b, 8), MAGIC)) throw bad("不是仓库，或者没写完");
      if (h.getInt(4092) != crc(b, 0, 4092)) throw bad("头的校验");
      if (h.getInt(8) != VERSION || h.getInt(12) != HEAD || h.getInt(16) != PAGE || h.getInt(20) != 0) throw bad("版本");
      if (!zero(b, 116, 4092)) throw bad("头里有不认识的东西");
      s.total = h.getLong(24);
      if (s.total != ch.size()) throw bad("大小（写的 " + s.total + "，实际 " + ch.size() + "）");
      int ni = h.getInt(32), nf = h.getInt(36);
      long imageAt = h.getLong(40), fileAt = h.getLong(48);
      s.crcAt = h.getLong(56);
      s.pages = h.getLong(64);
      s.dataAt = h.getLong(72);
      s.storeId = Arrays.copyOfRange(b, 80, 96);
      s.created = h.getLong(96);
      if (ni < 1 || ni > MAX_IMAGES || nf < 1 || nf > MAX_FILES || s.pages < 1 || s.pages > MAX_DATA / PAGE) throw bad("数量");
      if (imageAt < HEAD || imageAt % 8 != 0 || fileAt % 8 != 0 || s.crcAt % 4 != 0 || s.dataAt % PAGE != 0 || imageAt > s.total || fileAt > s.total || s.crcAt > s.total
          || imageAt + ni * (long) IMAGE > fileAt || fileAt + nf * (long) ENTRY > s.crcAt || s.crcAt + s.pages * 4 > s.dataAt || s.dataAt + s.pages * PAGE != s.total) throw bad("各段的位置");
      byte[] it = new byte[ni * IMAGE], ft = new byte[nf * ENTRY], ct = new byte[(int) (s.pages * 4)];
      full(ch, imageAt, it, it.length);
      full(ch, fileAt, ft, ft.length);
      full(ch, s.crcAt, ct, ct.length);
      if (crc(it, 0, it.length) != h.getInt(104) || crc(ft, 0, ft.length) != h.getInt(108) || crc(ct, 0, ct.length) != h.getInt(112)) throw bad("表的校验");
      s.images(le(it), ni, nf);
      s.files(le(ft), nf);
      return s;
    }
  }

  private void images(ByteBuffer t, int n, int nf) throws IOException {
    int next = 0;
    for (int i = 0; i < n; i++) {
      int p = i * IMAGE;
      Img x = new Img();
      x.type = t.getInt(p);
      x.flags = t.getInt(p + 4);
      x.first = t.getInt(p + 8);
      x.count = t.getInt(p + 12);
      x.id = Arrays.copyOfRange(t.array(), p + 16, p + 48);
      x.fsSize = t.getLong(p + 48);
      x.parent = t.getInt(p + 56);
      x.parentIno = t.getLong(p + 64);
      x.parentOff = t.getLong(p + 72);
      int e = p + 80;
      while (e < p + 144 && t.get(e) != 0) e++;
      x.name = new String(t.array(), p + 80, e - p - 80, StandardCharsets.UTF_8);
      if (x.type != EROFS && x.type != EXT4 || (x.flags & ~3) != 0 || x.first != next || x.count < 1 || x.count > nf - next || x.fsSize <= 0 || x.parent < 0 || x.parent >= n) throw bad("镜像表");
      next += x.count;
      images.add(x);
    }
    if (next != nf) throw bad("镜像表和文件表对不上");
  }

  private void files(ByteBuffer t, int n) throws IOException {
    int im = 0;
    for (int i = 0; i < n; i++) {
      int p = i * ENTRY;
      Ent x = new Ent();
      x.ino = t.getLong(p);
      x.size = t.getLong(p + 8);
      x.at = t.getLong(p + 16);
      x.inodeCrc = t.getInt(p + 24);
      x.sha = Arrays.copyOfRange(t.array(), p + 32, p + 64);
      while (i >= images.get(im).first + images.get(im).count) im++;
      if (x.size <= 0 || x.size > MAX_DATA || x.at < dataAt || x.at % PAGE != 0 || x.at + pagesOf(x.size) * PAGE > total || t.getInt(p + 28) != 0) throw bad("文件表");
      if (i > images.get(im).first && x.ino <= files.get(i - 1).ino) throw bad("文件号的顺序");
      files.add(x);
    }
  }

  static long pagesOf(long size) {
    return (size + PAGE - 1) / PAGE;
  }

  /** 核对一个文件：每页的校验、整个文件的 SHA-256、末尾补的零 */
  static void verify(FileChannel ch, long dataAt, long crcAt, int[] crcs, Ent e, byte[] buf, Guard g) throws IOException {
    MessageDigest d = RomExtract.digest();
    long first = (e.at - dataAt) / PAGE;
    byte[] ct = null;
    for (long pos = 0; pos < e.size; ) {
      g.tick();
      int n = (int) Math.min(buf.length, e.size - pos), whole = (int) (pagesOf(n) * PAGE), k = whole / PAGE;
      full(ch, e.at + pos, buf, whole);
      if (!zero(buf, n, whole)) throw bad("文件末尾后面不是零");
      long no = first + pos / PAGE;
      if (crcs == null) full(ch, crcAt + no * 4, ct == null ? ct = new byte[buf.length / PAGE * 4] : ct, k * 4);
      for (int i = 0; i < k; i++)
        if (crc(buf, i * PAGE, PAGE) != (crcs == null ? Src.le32(ct, i * 4) : crcs[(int) no + i])) throw bad("第 " + (no + i) + " 页的校验");
      d.update(buf, 0, n);
      pos += n;
    }
    if (!Arrays.equals(d.digest(), e.sha)) throw bad("文件的 SHA-256");
  }

  /** 随便挑一些文件从头到尾核对，凑够 bytes 为止（全部加起来还不够就全查）。返回查了多少字节；不对就抛异常 */
  public long spot(long bytes, long seed, BooleanSupplier stop) throws IOException {
    Random r = new Random(seed);
    int[] order = new int[files.size()];
    for (int i = 0; i < order.length; i++) order[i] = i;
    long done = 0;
    byte[] buf = new byte[1 << 18];
    try (RandomAccessFile f = new RandomAccessFile(file, "r"); FileChannel ch = f.getChannel()) {
      for (int i = 0; i < order.length && done < bytes; i++) {
        int j = i + r.nextInt(order.length - i), k = order[j];
        order[j] = order[i];
        if (stop.getAsBoolean()) return done;
        Guard g = new Guard(60_000);
        verify(ch, dataAt, crcAt, null, files.get(k), buf, g);
        done += files.get(k).size;
      }
    }
    return done;
  }

  // ---- 说明 ----

  /** 一个镜像文件现在的样子。换过、改过、挪过都会变 */
  static String stamp(File f) throws IOException {
    BasicFileAttributes a = Files.readAttributes(f.toPath(), BasicFileAttributes.class);
    // fileKey 是「(dev=…,ino=…)」。设备号重启手机后可能变，只要 inode 号
    String k = String.valueOf(a.fileKey());
    int i = k.indexOf("ino=");
    if (i < 0) throw new IOException("问不出镜像文件的 inode");
    return a.size() + " " + a.lastModifiedTime().to(TimeUnit.MICROSECONDS) + " " + k.substring(i + 4).replace(")", "");
  }

  /** 这几个镜像文件现在的样子，拿来比是不是还是同一批。问不出来是空的 */
  public static String stamps(List<DirectBuild.Disk> disks) {
    StringBuilder b = new StringBuilder();
    try {
      for (DirectBuild.Disk d : disks) b.append(d.name).append(' ').append(stamp(d.file)).append('\n');
    } catch (IOException e) {
      return "";
    }
    return b.toString();
  }

  static String facts(String storeId, List<DirectBuild.Disk> disks, List<String> stamps) {
    StringBuilder b = new StringBuilder(FACTS_HEAD).append("\nstore ").append(storeId).append("\nrules ").append(RULES).append('\n');
    for (int i = 0; i < disks.size(); i++) b.append("disk ").append(disks.get(i).name).append(' ').append(stamps.get(i)).append('\n');
    return b.append("end\n").toString();
  }

  /** 仓库能不能给这几块盘用 */
  public static final class State {
    /** 能用；null = 不能用，看 why */
    public final DirectStore store;
    /** 不能用的原因；没建过是空的 */
    public final String why;
    /** 能用，但挑文件的规矩改过了 */
    public final boolean old;

    State(DirectStore store, String why, boolean old) {
      this.store = store;
      this.why = why;
      this.old = old;
    }
  }

  /** 开机前的核对：头、表、镜像文件都没变过。不读数据区，几毫秒 */
  public static State state(File dir, List<DirectBuild.Disk> disks) {
    File f = new File(dir, FILE);
    if (!f.exists()) return new State(null, "", false);
    try {
      DirectStore s = open(f);
      String[] l = new String(Files.readAllBytes(new File(dir, FACTS).toPath()), StandardCharsets.UTF_8).split("\n");
      if (l.length < 4 || !l[0].equals(FACTS_HEAD) || !l[l.length - 1].equals("end")) return new State(null, "说明没写完", false);
      if (!l[1].equals("store " + s.id())) return new State(null, "说明是另一份仓库的", false);
      List<String> want = new ArrayList<>();
      for (DirectBuild.Disk d : disks) want.add("disk " + d.name + " " + stamp(d.file));
      if (!want.equals(Arrays.asList(l).subList(3, l.length - 1))) return new State(null, "系统镜像换过或改过", false);
      return new State(s, "", !l[2].equals("rules " + RULES));
    } catch (IOException | RuntimeException | LinkageError e) {  // LinkageError：安卓 8 以前没有 java.nio.file
      return new State(null, e.getMessage() == null ? e.toString() : e.getMessage(), false);
    }
  }

  /** 日志里的一行 */
  public String note() {
    int weak = 0;
    for (Img x : images) if ((x.flags & STRONG) == 0) weak++;
    return String.format(Locale.ROOT, "%d 个文件，%.0f MB，%d 个镜像（其中 %d 个 APEX），编号 %s", files.size(), total / 1048576.0, images.size(), weak, id().substring(0, 8));
  }

  /** 整份删掉，写了一半的也删 */
  public static void delete(File dir) {
    File[] fs = dir.listFiles((d, n) -> n.startsWith("direct."));
    if (fs != null) for (File f : fs) f.delete();
  }

  /** 上次没做完留下的 */
  public static void deleteTemp(File dir) {
    File[] fs = dir.listFiles((d, n) -> n.startsWith(TMP));
    if (fs != null) for (File f : fs) f.delete();
  }
}
