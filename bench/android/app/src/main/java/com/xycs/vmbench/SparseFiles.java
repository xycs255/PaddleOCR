package com.xycs.vmbench;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/** 稀疏文件的拷贝、校验、导出成安卓稀疏镜像（simg）、落盘。快照、备份、复制一台共用 */
final class SparseFiles {
  /** simg 的块 */
  static final int BLK = 4096;
  /** 读写和算校验都按 64 KB 对齐的块：同样的内容不管区段怎么切，校验值都一样 */
  private static final int ALIGN = 1 << 16;
  /** 一段最多 64 MB：simg 的段长度是 32 位 */
  private static final long MAX_CHUNK = 64L << 20;

  /** 每做一块调一次；抛 {@link GuestShell.Cancelled} 就是取消（引擎的 jobStep 就是这样） */
  interface Progress {
    void step(long done, long total) throws IOException;
  }

  private SparseFiles() {}

  /** 有数据的区段 {起, 止}，按 64 KB 对齐、从小到大。SEEK_DATA 用不了就是整个文件一段 */
  static List<long[]> ranges(RandomAccessFile f) throws IOException {
    long len = f.length();
    List<long[]> l = new ArrayList<>();
    FileDescriptor fd = f.getFD();
    long pos = 0;
    while (pos < len) {
      long data, hole;
      try {
        data = Os.lseek(fd, pos, 3 /* SEEK_DATA */);
        hole = Os.lseek(fd, data, 4 /* SEEK_HOLE */);
      } catch (ErrnoException e) {
        if (e.errno == OsConstants.ENXIO || e.errno == 6) break;  // 后面没有数据了
        data = pos;
        hole = len;
      }
      if (data < pos || hole <= data) {  // 不往前走（单元测试环境里 lseek 恒返回 0）：当成全是数据，别死循环
        data = pos;
        hole = len;
      }
      long a = data / ALIGN * ALIGN, b = Math.min(len, (hole + ALIGN - 1) / ALIGN * ALIGN);
      if (!l.isEmpty() && l.get(l.size() - 1)[1] >= a) l.get(l.size() - 1)[1] = b;
      else l.add(new long[] {a, b});
      pos = Math.max(b, hole);
    }
    return l;
  }

  static long total(List<long[]> l) {
    long n = 0;
    for (long[] r : l) n += r[1] - r[0];
    return n;
  }

  /** 有数据的区段一共多大（预分配了没写过的块不算，所以比 st_blocks 准） */
  static long dataBytes(File f) throws IOException {
    try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
      return total(ranges(in));
    }
  }

  /** 拷一份（保持稀疏），写完 fsync。返回内容的校验值，和 {@link #crc} 算的是同一种 */
  static long copy(File from, File to, Progress pr) throws IOException {
    try (RandomAccessFile in = new RandomAccessFile(from, "r"); RandomAccessFile out = new RandomAccessFile(to, "rw")) {
      out.setLength(0);
      out.setLength(in.length());
      long crc = scan(in, out, pr);
      out.getFD().sync();
      return crc;
    }
  }

  /** 只读一遍算校验值 */
  static long crc(File f, Progress pr) throws IOException {
    try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
      return scan(in, null, pr);
    }
  }

  private static long scan(RandomAccessFile in, RandomAccessFile out, Progress pr) throws IOException {
    List<long[]> rs = ranges(in);
    CRC32 crc = new CRC32();
    byte[] buf = new byte[1 << 20], at = new byte[8];
    long done = 0, all = total(rs);
    for (long[] r : rs) {
      in.seek(r[0]);
      for (long p = r[0]; p < r[1]; ) {
        int n = (int) Math.min(buf.length, r[1] - p);
        in.readFully(buf, 0, n);
        for (int i = 0; i < n; ) {
          int m = Math.min(ALIGN, n - i);
          if (!zero(buf, i, m)) {  // 全零的不写、也不算进校验：洞和写了零的块是一回事
            ByteBuffer.wrap(at).putLong(p + i);
            crc.update(at, 0, 8);
            crc.update(buf, i, m);
            if (out != null) {
              out.seek(p + i);
              out.write(buf, i, m);
            }
          }
          i += m;
        }
        p += n;
        done += n;
        if (pr != null) pr.step(done, all);
      }
    }
    return crc.getValue();
  }

  /** 写成安卓稀疏镜像：只有数据段，空洞是 DONT_CARE。电脑上 simg2img 能直接解，App 用 SystemImport.writeSparse 解 */
  static void writeSimg(File from, OutputStream os, Progress pr) throws IOException {
    try (RandomAccessFile in = new RandomAccessFile(from, "r")) {
      long len = in.length();
      if (len % BLK != 0) throw new IOException("镜像大小不是 4 KB 的整数倍");
      List<long[]> rs = ranges(in), chunks = new ArrayList<>();  // {起, 止, 1=数据 0=空洞}
      long pos = 0;
      for (long[] r : rs) {
        if (r[0] > pos) chunks.add(new long[] {pos, r[0], 0});
        for (long p = r[0]; p < r[1]; p += MAX_CHUNK) chunks.add(new long[] {p, Math.min(r[1], p + MAX_CHUNK), 1});
        pos = r[1];
      }
      if (pos < len) chunks.add(new long[] {pos, len, 0});
      ByteBuffer h = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN);
      h.putInt(0xed26ff3a).putShort((short) 1).putShort((short) 0).putShort((short) 28).putShort((short) 12)
          .putInt(BLK).putInt((int) (len / BLK)).putInt(chunks.size()).putInt(0);
      os.write(h.array());
      byte[] buf = new byte[1 << 20];
      long done = 0, all = total(rs);
      for (long[] c : chunks) {
        long n = c[1] - c[0];
        ByteBuffer ch = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        ch.putShort((short) (c[2] == 1 ? 0xcac1 : 0xcac3)).putShort((short) 0).putInt((int) (n / BLK))
            .putInt((int) (12 + (c[2] == 1 ? n : 0)));
        os.write(ch.array());
        if (c[2] == 0) continue;
        in.seek(c[0]);
        while (n > 0) {
          int m = (int) Math.min(buf.length, n);
          in.readFully(buf, 0, m);
          os.write(buf, 0, m);
          n -= m;
          done += m;
          if (pr != null) pr.step(done, all);
        }
      }
    }
  }

  private static boolean zero(byte[] b, int o, int n) {
    for (int i = o; i < o + n; i++) if (b[i] != 0) return false;
    return true;
  }

  /**
   * 虚拟机还占着这个镜像没有：内核开 ubd 盘时对整个文件加 fcntl 写锁（arch/um/os-Linux/file.c 的 os_lock_file）。
   * App 被杀后重开，引擎以为没在跑，但上一次的虚拟机进程可能还活着，只有这个锁看得出来。问不出来也算占着（宁可不做）。
   */
  static boolean locked(File f) {
    if (!f.exists()) return false;
    try (RandomAccessFile r = new RandomAccessFile(f, "rw"); FileChannel ch = r.getChannel()) {
      FileLock l = ch.tryLock();
      if (l == null) return true;
      l.release();
      return false;
    } catch (OverlappingFileLockException | IOException e) {
      return true;
    }
  }

  static void syncFile(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.getFD().sync();
    }
  }

  /** 目录也 fsync 一下，断电后改名还在（做不到就算了：App 被杀不受影响） */
  static void syncDir(File d) {
    try {
      FileDescriptor fd = Os.open(d.getPath(), OsConstants.O_RDONLY, 0);
      try {
        Os.fsync(fd);
      } finally {
        Os.close(fd);
      }
    } catch (Throwable ignored) {
    }
  }

  static void writeAtomic(File f, byte[] b) throws IOException {
    File t = new File(f.getPath() + ".tmp");
    try (FileOutputStream o = new FileOutputStream(t)) {
      o.write(b);
      o.getFD().sync();
    }
    move(t, f);
    syncDir(f.getParentFile());
  }

  static void move(File a, File b) throws IOException {
    if (!a.renameTo(b)) throw new IOException("改不了名：" + a.getName() + " → " + b.getName());
  }

  /** ext4 超级块：0 = 正常关机，1 = 没正常关机（日志要重放），2 = 文件系统记着有错误，-1 = 还没格式化或认不出 */
  static int ext4State(File f) {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      byte[] b = new byte[0x68];
      r.seek(1024);
      r.readFully(b);
      if ((b[0x38] & 0xff) != 0x53 || (b[0x39] & 0xff) != 0xef) return -1;
      if ((b[0x3a] & 2) != 0) return 2;      // s_state & EXT4_ERROR_FS
      return (b[0x60] & 4) != 0 ? 1 : 0;     // s_feature_incompat & RECOVER
    } catch (IOException e) {
      return -1;
    }
  }
}
