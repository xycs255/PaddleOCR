package com.xycs.vmbench;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * 虚拟机的「bootloader」：真手机上 bootloader 从 init_boot 分区取出 ramdisk 交给内核，这里由 App 做。
 *
 * <p>init_boot 分区是 App 数据目录里的一个文件（虚拟机里是 /dev/block/by-name/init_boot，可写），内容是标准的
 * 安卓 boot 镜像（头 v4，只有 ramdisk）。原厂镜像来自 APK（assets/init_boot.img），ramdisk 里只有 /init → vinit
 * 一个链接；KernelSU 管理器 / ksud 修补后变成 /init = ksuinit、/init.real → vinit、/kernelsu.ko。
 *
 * <p>交给内核的 initrd = APK 里的 vinit.cpio（vinit 本体，App 升级就是新的）+ init_boot 里的 ramdisk。
 * 内核按顺序解开拼在一起的几段 cpio（第二段可以是 lz4/gzip 压缩的）。
 */
final class BootLoader {
  /** init_boot 分区大小（真手机一般 8 MB；修补后的镜像带 kernelsu.ko，留宽一点） */
  static final long INIT_BOOT_BYTES = 32L << 20;
  private static final int PAGE = 4096;

  private BootLoader() {}

  static File initBoot(File dir) {
    return new File(dir, "init_boot.img");
  }

  /** 没有 init_boot 分区就用 APK 里的原厂镜像建一个。返回 true 表示新建了。 */
  static boolean ensureInitBoot(Context c, File dir) throws IOException {
    File f = initBoot(dir);
    if (f.exists() && f.length() >= PAGE) return false;
    writeStock(c, f);
    return true;
  }

  /** 恢复原厂 init_boot（卸载 KernelSU LKM）。虚拟机要先停下。 */
  static void writeStock(Context c, File f) throws IOException {
    File tmp = new File(f.getPath() + ".tmp");
    copyAsset(c, "init_boot.img", tmp);
    try (RandomAccessFile r = new RandomAccessFile(tmp, "rw")) {
      r.setLength(INIT_BOOT_BYTES);
    }
    if (!tmp.renameTo(f)) throw new IOException("写不了 " + f);
  }

  static void copyAsset(Context c, String name, File dst) throws IOException {
    try (InputStream in = c.getAssets().open(name); OutputStream os = new FileOutputStream(dst)) {
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
    }
  }

  /** 读 boot 镜像头（v3/v4），取出 ramdisk。格式不对抛异常。 */
  static byte[] ramdisk(File img) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(img, "r")) {
      byte[] h = new byte[PAGE];
      r.readFully(h);
      if (!new String(h, 0, 8, StandardCharsets.US_ASCII).equals("ANDROID!"))
        throw new IOException("不是安卓 boot 镜像（没有 ANDROID! 头）");
      ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
      long kernelSize = b.getInt(8) & 0xFFFFFFFFL;
      long ramdiskSize = b.getInt(12) & 0xFFFFFFFFL;
      int version = b.getInt(40);
      if (version < 3) throw new IOException("boot 镜像头版本 " + version + "，只认 v3/v4");
      long off = PAGE + (kernelSize + PAGE - 1) / PAGE * PAGE;
      if (ramdiskSize == 0 || off + ramdiskSize > r.length() || ramdiskSize > INIT_BOOT_BYTES)
        throw new IOException("ramdisk 大小不对（" + ramdiskSize + " 字节）");
      byte[] rd = new byte[(int) ramdiskSize];
      r.seek(off);
      r.readFully(rd);
      return rd;
    }
  }

  /**
   * 准备这次开机的 initrd：vinit.cpio + init_boot 的 ramdisk。init_boot 坏了（比如刷了不对的镜像）就用原厂的
   * ramdisk 开机，分区本身不动，在日志里说明。返回给日志看的一行说明。
   */
  static String prepareInitrd(Context c, File dir, File out) throws IOException {
    byte[] rd;
    String desc;
    try {
      rd = ramdisk(initBoot(dir));
      // 原厂 ramdisk 只有一个链接，压缩后几十字节；修补过的带 ksuinit + kernelsu.ko，几百 KB 以上
      desc = rd.length > 65536
          ? String.format(java.util.Locale.ROOT, "init_boot：已修补（KernelSU LKM，ramdisk %.0f KB）", rd.length / 1024.0)
          : "init_boot：原厂";
    } catch (IOException e) {
      File stock = new File(out.getPath() + ".stock");
      copyAsset(c, "init_boot.img", stock);
      rd = ramdisk(stock);
      stock.delete();
      desc = "注意：init_boot 分区读不出来（" + e.getMessage() + "），这次用原厂 ramdisk 开机；"
          + "可以在「KSU」里恢复原厂 init_boot";
    }
    try (OutputStream os = new FileOutputStream(out)) {
      try (InputStream in = c.getAssets().open("vinit.cpio")) {
        byte[] buf = new byte[1 << 16];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) {
          os.write(buf, 0, n);
          total += n;
        }
        // 下一段 cpio 要从 4 字节对齐的位置开始；压缩的那段前面多几个 0 也没关系（内核跳过）
        for (long i = total; i % 4 != 0; i++) os.write(0);
      }
      os.write(rd);
    }
    return desc;
  }
}
