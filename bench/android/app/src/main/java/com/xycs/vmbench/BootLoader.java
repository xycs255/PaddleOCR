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

  /** boot 镜像实际有内容的长度（头 + kernel + ramdisk + v4 签名，各按页对齐）；认不出就是整个文件 */
  static long usedLength(File img) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(img, "r")) {
      byte[] h = new byte[PAGE];
      r.readFully(h);
      ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
      if (!new String(h, 0, 8, StandardCharsets.US_ASCII).equals("ANDROID!") || b.getInt(40) < 3) return r.length();
      long n = PAGE;
      n += ((b.getInt(8) & 0xFFFFFFFFL) + PAGE - 1) / PAGE * PAGE;
      n += ((b.getInt(12) & 0xFFFFFFFFL) + PAGE - 1) / PAGE * PAGE;
      if (b.getInt(40) >= 4) n += ((b.getInt(1580) & 0xFFFFFFFFL) + PAGE - 1) / PAGE * PAGE;
      return Math.min(n, r.length());
    }
  }

  /**
   * 准备这次开机的 initrd：vinit.cpio + init_boot 的 ramdisk。init_boot 坏了（比如刷了不对的镜像）就用原厂的
   * ramdisk 开机，分区本身不动，在日志里说明。返回给日志看的说明（可能多行）。
   *
   * <p>修补过的 init_boot 里带着修补那时的 kernelsu.ko。App 升级换了内核以后它就和内核对不上（结构体布局变了），
   * ksuinit 还会把版本号改成内核的硬加载，旧模块在新内核里按旧偏移读写——卡死或 panic。所以和真机上 bootloader
   * 不一样，这里多做一步：init_boot 里的 kernelsu.ko 和 APK 里同一家的不一样，这次开机就在 initrd 里换成 APK 里的
   * （按这个内核编的）。分区本身不改。
   */
  static String prepareInitrd(Context c, File dir, File out) throws IOException {
    return prepareInitrd(c, dir, out, null, null, false);
  }

  /**
   * driver / hello 不为空时，中间再拼一段：/gpu/libvulkan_vm.so、/gpu/gpu-hello（vinit.c 的 GPU_DIR）。驱动有十几 MB，
   * 会一直占着虚拟机的内存，所以只有 GPU 直通的开机和测试才带。stock：这一次用原厂的 ramdisk（不带 KernelSU），分区不动。
   */
  static String prepareInitrd(Context c, File dir, File out, File driver, File hello, boolean stock) throws IOException {
    return prepareInitrd(c, dir, out, driver, hello, stock, null);
  }

  /** plan 不为空：厂商系统的挂载清单（{@link com.xycs.vmbench.rom.RomSlot#plan}），在虚拟机里是 /rom/plan */
  static String prepareInitrd(Context c, File dir, File out, File driver, File hello, boolean stock, String plan) throws IOException {
    return prepareInitrd(c, dir, out, driver, hello, stock, plan, null);
  }

  /** ident 不为空：手机信息（{@link Identity#props}），在虚拟机里是 /id/props。里面有序列号，只给 root 看 */
  static String prepareInitrd(Context c, File dir, File out, File driver, File hello, boolean stock, String plan, String ident) throws IOException {
    return prepareInitrd(c, dir, out, driver, hello, java.util.Collections.emptyMap(), stock, plan, ident, null, java.util.Collections.emptyMap());
  }

  /**
   * adreno 不为空：手机自带驱动的那几个文件（{@link GpuAdreno.Check#files}），连我们的小库（{@link GpuAdreno#SHIMS}）一起带。
   * 里面有厂商的文件：out 在 App 私有目录里，虚拟机停了由调用的人删掉。
   * give：取出来的厂商配置（{@link com.xycs.vmbench.rom.RomGive}），原来的路径 → 内容，在虚拟机里是 /rom/give 加上原来的路径；有 plan 才带。
   * tee 不为空：这台有自己的密钥，vinit 看到 /tee/on 才从控制台来要；/tee/att 是用它推出来的密钥包好的证书，根密钥不在这里。
   */
  static String prepareInitrd(Context c, File dir, File out, File driver, File hello, java.util.Map<String, File> adreno, boolean stock, String plan, String ident, TeeKeys.Boot tee, java.util.Map<String, byte[]> give) throws IOException {
    return prepareInitrd(c, dir, out, driver, hello, adreno, stock, plan, ident, tee, give, null);
  }

  /** prev 不为空：这次用包里的上一版内核，init_boot 里的 kernelsu.ko 换成和它配套的那份 */
  static String prepareInitrd(Context c, File dir, File out, File driver, File hello, java.util.Map<String, File> adreno, boolean stock, String plan, String ident, TeeKeys.Boot tee, java.util.Map<String, byte[]> give, KernelTrust.Prev prev) throws IOException {
    java.util.Map<String, File> gpu = new java.util.LinkedHashMap<>();
    if (driver != null) gpu.put("gpu/libvulkan_vm.so", driver);
    if (hello != null) gpu.put("gpu/gpu-hello", hello);
    gpu.putAll(adreno);
    return prepareInitrd(c, dir, out, gpu, stock, plan, ident, tee, give, prev);
  }

  /** 不进安卓的测试用：原厂 ramdisk，中间多带一个程序，在虚拟机里是 /名字 */
  static void prepareTestInitrd(Context c, File out, String name, File prog) throws IOException {
    prepareInitrd(c, null, out, java.util.Collections.singletonMap(name, prog), true, null, null, null, java.util.Collections.emptyMap(), null);
  }

  private static String prepareInitrd(Context c, File dir, File out, java.util.Map<String, File> extra, boolean stock, String plan, String ident, TeeKeys.Boot tee, java.util.Map<String, byte[]> give, KernelTrust.Prev prev) throws IOException {
    byte[] rd;
    String desc;
    byte[] tail = null;  // 不为空：init_boot 的 ramdisk 解压后的样子，加上换 kernelsu.ko 的那一段
    if (stock) {
      rd = stockRamdisk(c, out);
      desc = "init_boot：这次用原厂的 ramdisk，不带 KernelSU（分区没动）";
    } else try {
      rd = ramdisk(initBoot(dir));
      // 原厂 ramdisk 只有一个链接，压缩后几十字节；修补过的带 ksuinit + kernelsu.ko，几百 KB 以上
      desc = rd.length > 65536
          ? String.format(java.util.Locale.ROOT, "init_boot：已修补（KernelSU LKM，ramdisk %.0f KB）", rd.length / 1024.0)
          : "init_boot：原厂";
      if (rd.length > 65536) {
        try {
          byte[] cpio = unpackRamdisk(rd);
          byte[] ko = cpioFile(cpio, "kernelsu.ko");
          if (ko != null) {
            String fam = indexOf(ko, "com.sukisu.nova".getBytes(StandardCharsets.US_ASCII)) >= 0 ? "nova" : "official";
            byte[] mine = prev != null ? prev.ko(c, fam) : readAsset(c, "ksu/kernelsu-" + fam + ".ko");
            if (!java.util.Arrays.equals(ko, mine)) {
              java.io.ByteArrayOutputStream t = new java.io.ByteArrayOutputStream(cpio.length + mine.length + 1024);
              t.write(cpio);
              for (int i = cpio.length; i % 4 != 0; i++) t.write(0);
              cpioEntry(t, "kernelsu.ko", 0100644, mine);
              cpioEntry(t, "TRAILER!!!", 0, new byte[0]);
              tail = t.toByteArray();
              desc += "\ninit_boot 里的 kernelsu.ko 不是给这个内核编的（" + (prev != null ? "这次用上一版内核" : "多半是 App 升级前修补的") + "），"
                  + "这次开机换成 APK 里的 kernelsu-" + fam + ".ko（分区不改）";
            }
          }
        } catch (IOException | RuntimeException e) {
          desc += "\n没能检查 init_boot 里的 kernelsu.ko（" + e.getMessage() + "），照原样开机";
        }
      }
    } catch (IOException | RuntimeException e) {
      rd = stockRamdisk(c, out);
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
      if (extra.keySet().stream().anyMatch(k -> k.startsWith(GpuAdreno.GUEST))) {
        byte[] b = shims(c);
        os.write(b);
        for (int i = b.length; i % 4 != 0; i++) os.write(0);
      }
      if (!extra.isEmpty()) {
        if (extra.keySet().iterator().next().startsWith("gpu/")) cpioEntry(os, "gpu", 040755, new byte[0]);
        for (java.util.Map.Entry<String, File> e : extra.entrySet()) cpioEntry(os, e.getKey(), e.getKey().endsWith(".so") ? 0100644 : 0100755, readFile(e.getValue()));
        cpioEntry(os, "TRAILER!!!", 0, new byte[0]);
      }
      if (plan != null) {
        cpioEntry(os, "rom", 040755, new byte[0]);
        cpioEntry(os, "rom/plan", 0100644, plan.getBytes(StandardCharsets.UTF_8));
        java.util.Set<String> dirs = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, byte[]> e : give.entrySet()) {
          String to = com.xycs.vmbench.rom.RomGive.GUEST + e.getKey();
          for (int i = to.indexOf('/') + 1; (i = to.indexOf('/', i)) > 0; i++) if (dirs.add(to.substring(0, i))) cpioEntry(os, to.substring(0, i), 040755, new byte[0]);
          cpioEntry(os, to, 0100644, e.getValue());
        }
        cpioEntry(os, "TRAILER!!!", 0, new byte[0]);
      }
      if (ident != null) {
        cpioEntry(os, "id", 040700, new byte[0]);
        cpioEntry(os, Identity.FILE, 0100600, ident.getBytes(StandardCharsets.US_ASCII));
        cpioEntry(os, "TRAILER!!!", 0, new byte[0]);
      }
      if (tee != null) {
        cpioEntry(os, "tee", 040700, new byte[0]);
        cpioEntry(os, "tee/on", 0100600, new byte[] {'1'});
        cpioEntry(os, "tee/att", 0100600, tee.att());
        if (tee.rescue) cpioEntry(os, "tee/rescue", 0100600, new byte[] {'1'});
        cpioEntry(os, "TRAILER!!!", 0, new byte[0]);
      }
      // 压缩的那段必须是最后一段（内核的 lz4 legacy 解压一直读到输入结束），所以换了 ko 就整段给解压后的
      os.write(tail != null ? tail : rd);
    }
    return desc;
  }

  /** APK 里原厂镜像的 ramdisk；经过一个临时文件，不碰虚拟机的分区 */
  private static byte[] stockRamdisk(Context c, File out) throws IOException {
    File t = new File(out.getPath() + ".stock");
    copyAsset(c, "init_boot.img", t);
    try {
      return ramdisk(t);
    } finally {
      t.delete();
    }
  }

  private static byte[] readFile(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      if (r.length() == 0 || r.length() > 128 << 20) throw new IOException(f.getName() + " 的大小不对（" + r.length() + " 字节）");
      byte[] b = new byte[(int) r.length()];
      r.readFully(b);
      return b;
    }
  }

  /** 测试用的小库，代替安装包里那份（它不在仓库里） */
  static java.util.concurrent.Callable<byte[]> shimsForTest;

  static byte[] shims(Context c) throws IOException {
    if (shimsForTest == null) return readAsset(c, GpuAdreno.SHIMS);
    try {
      return shimsForTest.call();
    } catch (Exception e) {
      throw new IOException(e.getMessage());
    }
  }

  static byte[] readAsset(Context c, String name) throws IOException {
    try (InputStream in = c.getAssets().open(name)) {
      java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
      return b.toByteArray();
    }
  }

  /** init_boot 的 ramdisk 解压成 cpio：lz4 legacy（真机和 ksud 用的）、gzip，或者本来就没压缩 */
  static byte[] unpackRamdisk(byte[] rd) throws IOException {
    if (rd.length >= 6 && rd[0] == '0' && rd[1] == '7' && rd[2] == '0' && rd[3] == '7') return rd;
    if (rd.length >= 2 && (rd[0] & 0xff) == 0x1f && (rd[1] & 0xff) == 0x8b) {
      try (InputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(rd))) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
      }
    }
    if (rd.length >= 4 && le32(rd, 0) == LZ4_LEGACY) return lz4Legacy(rd);
    throw new IOException("ramdisk 的压缩格式不认识");
  }

  private static final int LZ4_LEGACY = 0x184C2102;

  private static int le32(byte[] b, int o) {
    return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24;
  }

  /** lz4 legacy：魔数，然后一块块「4 字节压缩长度 + lz4 块」，每块解出来最多 8 MB；中间可以再出现魔数 */
  static byte[] lz4Legacy(byte[] in) throws IOException {
    byte[] out = new byte[in.length * 4];
    int op = 0, ip = 4;
    while (ip + 4 <= in.length) {
      int n = le32(in, ip);
      ip += 4;
      if (n == LZ4_LEGACY) continue;
      if (n <= 0 || ip + n > in.length) break;  // 后面是对齐用的填充
      int end = ip + n;
      while (ip < end) {
        int token = in[ip++] & 0xff;
        int lit = token >>> 4;
        if (lit == 15) {
          int b;
          do { b = in[ip++] & 0xff; lit += b; } while (b == 255);
        }
        if (op + lit + 8 > out.length) out = java.util.Arrays.copyOf(out, Math.max(out.length * 2, op + lit + 8));
        System.arraycopy(in, ip, out, op, lit);
        ip += lit;
        op += lit;
        if (ip >= end) break;  // 最后一个序列只有字面量
        int off = (in[ip] & 0xff) | (in[ip + 1] & 0xff) << 8;
        ip += 2;
        if (off == 0 || off > op) throw new IOException("lz4 数据坏了");
        int len = token & 15;
        if (len == 15) {
          int b;
          do { b = in[ip++] & 0xff; len += b; } while (b == 255);
        }
        len += 4;
        if (op + len + 8 > out.length) out = java.util.Arrays.copyOf(out, Math.max(out.length * 2, op + len + 8));
        for (int i = 0; i < len; i++, op++) out[op] = out[op - off];
      }
    }
    return java.util.Arrays.copyOf(out, op);
  }

  /** newc cpio 里找一个普通文件（名字可带 ./），返回内容；没有返回 null。同名的以最后一个为准 */
  static byte[] cpioFile(byte[] cpio, String want) throws IOException {
    byte[] found = null;
    int p = 0;
    while (p + 110 <= cpio.length) {
      if (cpio[p] != '0' || cpio[p + 1] != '7' || cpio[p + 2] != '0' || cpio[p + 3] != '7')
        throw new IOException("cpio 格式不对");
      int mode = hex(cpio, p + 14), size = hex(cpio, p + 54), nameSize = hex(cpio, p + 94);
      if (nameSize < 1 || size < 0 || nameSize > cpio.length - p - 110 || size > cpio.length) throw new IOException("cpio 头不对");
      String name = new String(cpio, p + 110, Math.max(0, nameSize - 1), StandardCharsets.UTF_8);
      int data = (p + 110 + nameSize + 3) & ~3;
      if (name.equals("TRAILER!!!")) {
        // 后面可能还有一段（多段拼接）：跳过填充的 0 接着找
        p = data;
        while (p < cpio.length && cpio[p] == 0) p++;
        continue;
      }
      if (data + size > cpio.length) throw new IOException("cpio 截断了");
      if ((mode & 0170000) == 0100000 && (name.equals(want) || name.equals("./" + want)))
        found = java.util.Arrays.copyOfRange(cpio, data, data + size);
      p = (data + size + 3) & ~3;
    }
    return found;
  }

  private static int hex(byte[] b, int o) throws IOException {
    int v = 0;
    for (int i = 0; i < 8; i++) {
      int d = Character.digit(b[o + i], 16);
      if (d < 0) throw new IOException("cpio 头不对");
      v = v << 4 | d;
    }
    return v;
  }

  static void cpioEntry(OutputStream os, String name, int mode, byte[] data) throws IOException {
    byte[] n = (name + "\0").getBytes(StandardCharsets.UTF_8);
    String h = String.format(java.util.Locale.ROOT, "070701%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X",
        0, mode, 0, 0, 1, 0, data.length, 0, 0, 0, 0, n.length, 0);
    byte[] hb = h.getBytes(StandardCharsets.US_ASCII);
    os.write(hb);
    os.write(n);
    for (int i = hb.length + n.length; i % 4 != 0; i++) os.write(0);
    os.write(data);
    for (int i = data.length; i % 4 != 0; i++) os.write(0);
  }

  /**
   * App 自己修补 init_boot（和 ksud boot-patch 的 LKM 修补一样，不用进管理器）：/init 改名 /init.real，
   * 放进 ksuinit 和 kernelsu.ko。总是从原厂镜像改，不会叠着修补。ksuinit 是 KernelSU 源码里的 userspace/ksuinit
   * 静态编译的（android/kernel/ksu/build-ksuinit.sh），每家一个。
   */
  static void patchKsu(Context c, File dir, String family) throws IOException {
    byte[] img = patchedImage(readAsset(c, "init_boot.img"), readAsset(c, "ksu/ksuinit-" + family),
        readAsset(c, "ksu/kernelsu-" + family + ".ko"));
    File f = initBoot(dir);
    File tmp = new File(f.getPath() + ".tmp");
    try (RandomAccessFile r = new RandomAccessFile(tmp, "rw")) {
      r.setLength(0);
      r.write(img);
      r.setLength(INIT_BOOT_BYTES);
    }
    if (!tmp.renameTo(f)) throw new IOException("写不了 " + f);
  }

  static boolean canPatch(Context c, String family) {
    try {
      String[] a = c.getAssets().list("ksu");
      return a != null && java.util.Arrays.asList(a).contains("ksuinit-" + family);
    } catch (IOException e) {
      return false;
    }
  }

  /** 修补后的 boot 镜像：头沿用原来的（只改 ramdisk 大小），ramdisk 用不压缩的 cpio */
  static byte[] patchedImage(byte[] base, byte[] ksuinit, byte[] ko) throws IOException {
    if (base.length < PAGE || !new String(base, 0, 8, StandardCharsets.US_ASCII).equals("ANDROID!"))
      throw new IOException("原厂 init_boot 不是安卓 boot 镜像");
    ByteBuffer h = ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN);
    long kernelSize = h.getInt(8) & 0xFFFFFFFFL, ramdiskSize = h.getInt(12) & 0xFFFFFFFFL;
    if (h.getInt(40) < 3 || kernelSize != 0) throw new IOException("原厂 init_boot 的格式不对");
    byte[] cpio = unpackRamdisk(java.util.Arrays.copyOfRange(base, PAGE, (int) (PAGE + ramdiskSize)));
    java.io.ByteArrayOutputStream rd = new java.io.ByteArrayOutputStream(cpio.length + ksuinit.length + ko.length + 4096);
    for (Object[] e : cpioEntries(cpio)) {
      String name = (String) e[0];
      String bare = name.startsWith("./") ? name.substring(2) : name;
      if (bare.equals("init.real") || bare.equals("kernelsu.ko")) continue;
      cpioEntry(rd, bare.equals("init") ? "init.real" : name, (Integer) e[1], (byte[]) e[2]);
    }
    cpioEntry(rd, "init", 0100755, ksuinit);
    cpioEntry(rd, "kernelsu.ko", 0100644, ko);
    cpioEntry(rd, "TRAILER!!!", 0, new byte[0]);
    byte[] r = rd.toByteArray();
    byte[] out = new byte[PAGE + (r.length + PAGE - 1) / PAGE * PAGE];
    System.arraycopy(base, 0, out, 0, PAGE);
    ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(12, r.length);
    System.arraycopy(r, 0, out, PAGE, r.length);
    return out;
  }

  /** init_boot 里是不是修补过（ramdisk 里有 kernelsu.ko），是哪一家：official / nova；原厂返回 null */
  static String patchedFamily(File dir) {
    try {
      byte[] ko = cpioFile(unpackRamdisk(ramdisk(initBoot(dir))), "kernelsu.ko");
      if (ko == null) return null;
      return indexOf(ko, "com.sukisu.nova".getBytes(StandardCharsets.US_ASCII)) >= 0 ? "nova" : "official";
    } catch (IOException | RuntimeException | OutOfMemoryError e) {  // 坏文件解到一半可能数组越界：当成没修补，别闪退
      return null;
    }
  }

  /** newc cpio 的全部条目：{名字, mode, 内容}（链接的内容是目标路径） */
  static java.util.List<Object[]> cpioEntries(byte[] cpio) throws IOException {
    java.util.List<Object[]> out = new java.util.ArrayList<>();
    int p = 0;
    while (p + 110 <= cpio.length) {
      if (cpio[p] != '0' || cpio[p + 1] != '7' || cpio[p + 2] != '0' || cpio[p + 3] != '7')
        throw new IOException("cpio 格式不对");
      int mode = hex(cpio, p + 14), size = hex(cpio, p + 54), nameSize = hex(cpio, p + 94);
      if (nameSize < 1 || size < 0 || nameSize > cpio.length - p - 110 || size > cpio.length) throw new IOException("cpio 头不对");
      String name = new String(cpio, p + 110, Math.max(0, nameSize - 1), StandardCharsets.UTF_8);
      int data = (p + 110 + nameSize + 3) & ~3;
      if (name.equals("TRAILER!!!")) break;
      if (data + size > cpio.length) throw new IOException("cpio 截断了");
      out.add(new Object[] {name, mode, java.util.Arrays.copyOfRange(cpio, data, data + size)});
      p = (data + size + 3) & ~3;
    }
    return out;
  }

  static int indexOf(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
      return i;
    }
    return -1;
  }
}
