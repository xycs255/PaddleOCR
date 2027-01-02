package com.xycs.vmbench;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;

/**
 * 真手机上有、虚拟机以前没有的三个小分区：metadata（系统自己记更新、回滚的地方）、misc（让引导程序做什么）、frp（OEM 解锁开关、防盗数据）。
 * 每台一个稀疏文件 parts.img，里面一张 GPT，当最后一块盘带进去（vm.disks 里叫 parts）；挂载和链接在 android/vinit/parts.h，说明在 docs/partitions.md。
 *
 * <p>只有系统自己写的东西，都是空的也能开机，所以坏了就重建。规矩只有一条要守：它和 /data 是一起往前走的。没带着它开过一次，
 * 它就旧了（安卓 15 的防盗密钥一半在 frp、一半在 /data，旧的一半会把机主锁在外面），所以那次开机时删掉；/data 换了也一样。
 */
final class Parts {
  static final String FILE = "parts.img", DISK = "parts", PREF = "parts", TITLE = "底层分区", TAG = TITLE + "：";
  /** 附加内核参数里写它就不带。只给 App 看，不传给内核 */
  static final String OFF_ARG = "vm.parts=0";
  static final String ASSET = "metadata.bin";

  static final int SECTOR = 512, MB = 1 << 20;
  /** 名字、类型（安卓的模拟盘也都用 Linux 数据分区）、从哪、多长。都对齐到 1 MB */
  static final String[] NAMES = {"metadata", "misc", "frp"};
  static final long[] START = {MB, 65L * MB, 66L * MB}, SIZE = {64L * MB, MB, 512 * 1024};
  static final long LEN = 68L * MB;
  private static final int ENTRIES = 128, ENTRY = 128, TABLE = ENTRIES * ENTRY;
  /** misc 开头的 bootloader_message：要引导程序做什么 32、结果 32、给恢复模式的话 768 */
  private static final int COMMAND = 32, RECOVERY_AT = 64, RECOVERY = 768, BCB = 2048;

  interface Template {
    /** 空白 metadata 分区的 gzip */
    InputStream open() throws IOException;
  }

  private Parts() {}

  static File file(File vmDir) {
    return new File(vmDir, FILE);
  }

  static File file(VmConfig c) {
    return file(c.dir);
  }

  /** 删掉：下次开机是空的。删不掉就抛，旧的不能留给新的 /data */
  static void drop(File vmDir) throws IOException {
    File f = file(vmDir);
    if (f.exists() && !f.delete()) throw new IOException("删不掉 " + FILE);
  }

  /** 没有就建，坏了就重建。返回做了什么，原来就是好的返回 null。分区表还好的，重建时 frp 留着 */
  static String prepare(File f, Template t) throws IOException {
    String bad = f.exists() ? check(f) : "";
    if (bad == null) return null;
    byte[] frp = null;
    if (!bad.isEmpty() && !bad.equals(BAD_TABLE))
      try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
        frp = read(r, START[2], (int) SIZE[2]);
      }
    File tmp = new File(f.getPath() + ".tmp");
    tmp.delete();
    try {
      build(tmp, t, frp);
      SparseFiles.syncFile(tmp);
      SparseFiles.move(tmp, f);
      SparseFiles.syncDir(f.getParentFile());
    } finally {
      tmp.delete();
    }
    return bad.isEmpty() ? "新建" : bad + "，重建了";
  }

  private static final String BAD_TABLE = "分区表不对", BAD_META = "metadata 坏了";

  /** 哪里不对；都对是 null */
  static String check(File f) throws IOException {
    if (f.length() != LEN) return BAD_TABLE;
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      byte[] head = head(), tail = tail();
      if (!Arrays.equals(head, read(r, 0, head.length)) || !Arrays.equals(tail, read(r, LEN - tail.length, tail.length))) return BAD_TABLE;
      ByteBuffer sb = le(read(r, START[0] + 1024, 1024));
      // 魔数、块数、第一块、块大小；s_state 的第 2 位是内核发现里面不对时记的
      boolean ok = sb.getShort(0x38) == (short) 0xef53 && sb.getInt(0x04) == SIZE[0] / 4096 && sb.getInt(0x14) == 0 && sb.getInt(0x18) == 2;
      return ok && (sb.getShort(0x3a) & 2) == 0 ? null : BAD_META;
    }
  }

  private static byte[] read(RandomAccessFile r, long at, int n) throws IOException {
    byte[] b = new byte[n];
    r.seek(at);
    r.readFully(b);
    return b;
  }

  private static void build(File f, Template t, byte[] frp) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw"); InputStream in = new GZIPInputStream(new BufferedInputStream(t.open()), 1 << 16)) {
      r.setLength(LEN);
      byte[] b = new byte[4096], zero = new byte[4096];
      long at = 0;
      for (int n; (n = fill(in, b)) > 0; at += n) {
        if (n < b.length || at >= SIZE[0]) throw new IOException("App 里的 " + ASSET + " 大小不对");
        if (Arrays.equals(b, zero)) continue;
        r.seek(START[0] + at);
        r.write(b);
      }
      if (at != SIZE[0]) throw new IOException("App 里的 " + ASSET + " 大小不对");
      if (frp != null) {
        r.seek(START[2]);
        r.write(frp);
      }
      byte[] head = head(), tail = tail();
      r.seek(LEN - tail.length);
      r.write(tail);
      r.seek(0);
      r.write(head);
    }
    String bad = check(f);
    if (bad != null) throw new IOException("建出来的不对：" + bad);
  }

  private static int fill(InputStream in, byte[] b) throws IOException {
    int n = 0;
    for (int k; n < b.length && (k = in.read(b, n, b.length - n)) > 0; ) n += k;
    return n;
  }

  // ---- GPT。内容是定死的，核对时整段比 ----

  private static ByteBuffer le(byte[] b) {
    return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
  }

  private static ByteBuffer uuid(ByteBuffer b, UUID u) {
    long m = u.getMostSignificantBits();
    b.putInt((int) (m >>> 32)).putShort((short) (m >>> 16)).putShort((short) m);
    return b.put(ByteBuffer.allocate(8).putLong(u.getLeastSignificantBits()).array());
  }

  private static UUID id(int n) {
    return new UUID(0x6e756d6570744000L, 0x8000000000000000L | n);
  }

  private static byte[] table() {
    ByteBuffer b = le(new byte[TABLE]);
    for (int i = 0; i < NAMES.length; i++) {
      b.position(i * ENTRY);
      uuid(b, UUID.fromString("0fc63daf-8483-4772-8e79-3d69d8477de4"));
      uuid(b, id(i + 1));
      b.putLong(START[i] / SECTOR).putLong((START[i] + SIZE[i]) / SECTOR - 1).putLong(0);
      b.put(NAMES[i].getBytes(StandardCharsets.UTF_16LE));
    }
    return b.array();
  }

  private static byte[] header(long self, long other, long entries) {
    ByteBuffer b = le(new byte[SECTOR]);
    long last = LEN / SECTOR - 1;
    b.put("EFI PART".getBytes(StandardCharsets.US_ASCII)).putInt(0x10000).putInt(92).putInt(0).putInt(0);
    b.putLong(self).putLong(other).putLong(2 + TABLE / SECTOR).putLong(last - 1 - TABLE / SECTOR);
    uuid(b, id(0));
    b.putLong(entries).putInt(ENTRIES).putInt(ENTRY).putInt(crc(table(), TABLE));
    b.putInt(16, crc(b.array(), 92));
    return b.array();
  }

  private static int crc(byte[] b, int n) {
    CRC32 c = new CRC32();
    c.update(b, 0, n);
    return (int) c.getValue();
  }

  /** 保护性 MBR、主表头、分区项 */
  static byte[] head() {
    ByteBuffer b = le(new byte[2 * SECTOR + TABLE]);
    long last = LEN / SECTOR - 1;
    b.position(446);
    b.put(new byte[] {0, 0, 2, 0, (byte) 0xee, (byte) 0xff, (byte) 0xff, (byte) 0xff}).putInt(1).putInt((int) last);
    b.putShort(510, (short) 0xaa55);
    b.position(SECTOR);
    b.put(header(1, last, 2)).put(table());
    return b.array();
  }

  /** 盘尾的备份：分区项、表头 */
  static byte[] tail() {
    long last = LEN / SECTOR - 1;
    return ByteBuffer.allocate(TABLE + SECTOR).put(table()).put(header(last, 1, last - TABLE / SECTOR)).array();
  }

  // ---- 带进开机命令 ----

  /** 当最后一块盘加上：命令行里最后一个 ubd 后面的号，名字接在 vm.disks 末尾。没有 vm.disks 的（测试用的命令行）不加，返回 false */
  static boolean addDisk(List<String> cmd, File f) {
    int names = -1, disk = -1, n = -1;
    for (int i = 0; i < cmd.size(); i++) {
      String a = cmd.get(i);
      if (a.startsWith("vm.disks=")) names = i;
      if (!a.matches("ubd\\d+[a-z]*=.*")) continue;
      disk = i;
      n = Math.max(n, Integer.parseInt(a.substring(3).replaceAll("\\D.*", "")));
    }
    if (names < 0 || disk < 0) return false;
    cmd.set(names, cmd.get(names) + "," + DISK);
    cmd.add(disk + 1, "ubd" + (n + 1) + "d=" + f.getPath());
    return true;
  }

  // ---- misc：虚拟机给引导程序（就是 App）留的话 ----

  /** 取走。{command, recovery 那几行}；什么都没留是 null。取走就清掉，不然以后每次重启都像在要同一件事 */
  static String[] takeMessage(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      if (r.length() != LEN) return null;
      byte[] b = read(r, START[1], BCB);
      String cmd = text(b, 0, COMMAND), rec = text(b, RECOVERY_AT, RECOVERY);
      if (cmd.isEmpty() && rec.isEmpty()) return null;
      r.seek(START[1]);
      r.write(new byte[BCB]);
      r.getFD().sync();
      return new String[] {cmd, rec};
    }
  }

  private static String text(byte[] b, int at, int max) {
    int n = 0;
    while (n < max && b[at + n] != 0) n++;
    return new String(b, at, n, StandardCharsets.UTF_8);
  }

  /**
   * 是用户在虚拟机的「设置」里点了清除所有数据、又确认过的。别的（救援程序要清、策略要清、更新要清）都不算：那些不是用户要的，App 不照做。
   * 安卓 15 起系统重启之前就把密钥全删了，不照做的话那份 /data 多半也打不开了。
   */
  static boolean userWipe(String[] m) {
    if (m == null || !m[0].startsWith("boot-recovery")) return false;
    boolean wipe = false, user = false;
    for (String l : m[1].split("\n")) {
      wipe |= l.equals("--wipe_data");
      user |= l.matches("--reason=(Main|Master)ClearConfirm([,_ ].*)?");
    }
    return wipe && user;
  }

  /** 日志里的那一行：只写要做什么，不写原话（里面会有包名、时间） */
  static String messageText(String[] m, boolean done) {
    String what = m[1].contains("wipe_data") ? "清空数据" : m[1].contains("--update_package") ? "装更新包" : m[0].startsWith("bootloader") || m[0].startsWith("bootonce-bootloader") ? "进引导程序" : m[0].startsWith("boot-fastboot") ? "进 fastboot" : "进恢复模式";
    return TAG + "虚拟机重启前要求" + what + (done ? "，是在它的「设置」里点的，照做" : "，没有照做");
  }

  /** vinit 那行 VMPARTS 说没用上；别的行、用上了是 null */
  static String failed(String line) {
    int i = line.indexOf("vinit: VMPARTS FAIL ");
    return i < 0 ? null : line.substring(i + 20).trim();
  }
}
