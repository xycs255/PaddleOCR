package com.xycs.vmbench;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 所有虚拟手机（files/vms/ 下每台一个目录）和共用的系统镜像（files/android14/ 原版、files/gsi/ 导入的）。
 * 同时只开一台（渲染器、网络、共享目录每个 App 进程只有一份）。
 */
public final class VmStore {
  /** 客户机屏幕（渲染器报给 SurfaceFlinger 的尺寸）。渲染器每个 App 进程只按第一次的尺寸起，换尺寸要重开 App */
  public static final int[][] RES = {{720, 1280}, {1080, 1920}, {1080, 2340}};
  public static final int[] DPIS = {0, 240, 320, 400, 480};
  /** 内核编译时的 CONFIG_NR_CPUS */
  public static final int KERNEL_MAX_CPUS = 8;
  public static final long USERDATA_BYTES = 8L << 30;
  public static final String PREFS = "vm";

  private static VmStore inst;

  public final Context ctx;
  public final File root;
  public final AndroidImage image;
  public final SystemImport gsi;
  private final List<VmConfig> vms = new ArrayList<>();

  public static synchronized VmStore get(Context c) {
    if (inst == null) inst = new VmStore(c.getApplicationContext());
    return inst;
  }

  private VmStore(Context c) {
    ctx = c;
    root = new File(c.getFilesDir(), "vms");
    image = new AndroidImage(new File(c.getFilesDir(), "android14"));
    gsi = new SystemImport(new File(c.getFilesDir(), "gsi"));
    migrate();
    reload();
  }

  public SharedPreferences prefs() {
    return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  public synchronized void reload() {
    vms.clear();
    File[] ds = root.listFiles();
    if (ds != null)
      for (File d : ds) {
        if (!d.isDirectory() || !new File(d, "config.json").exists()) continue;
        try {
          vms.add(VmConfig.load(d));
        } catch (IOException ignored) {
        }
      }
    Collections.sort(vms, (a, b) -> Long.compare(a.created, b.created));
  }

  public synchronized List<VmConfig> list() {
    return new ArrayList<>(vms);
  }

  public synchronized VmConfig find(String id) {
    for (VmConfig c : vms) if (c.id.equals(id)) return c;
    return null;
  }

  /** 新建一台（只建目录和 config.json；/data 第一次开机时建，init_boot 由调用方按 Root 准备） */
  public synchronized VmConfig create(String name) {
    root.mkdirs();
    int n = 1;
    while (new File(root, "vm" + n).exists()) n++;
    File d = new File(root, "vm" + n);
    d.mkdirs();
    VmConfig c = new VmConfig(d.getName(), d);
    c.name = name;
    c.created = System.currentTimeMillis();
    c.save();
    vms.add(c);
    return c;
  }

  public synchronized void delete(VmConfig c) {
    deleteTree(c.dir);
    vms.remove(c);
  }

  /** 第一台用来自动开机的；设了一台就把别的关掉 */
  public synchronized void setAutoBoot(VmConfig c, boolean on) {
    for (VmConfig o : vms)
      if (o.autoBoot && o != c) {
        o.autoBoot = false;
        o.save();
      }
    c.autoBoot = on;
    c.save();
  }

  public synchronized VmConfig autoBootVm() {
    for (VmConfig c : vms) if (c.autoBoot) return c;
    return null;
  }

  /** 名字不重：「虚拟手机 2」 */
  public synchronized String freeName(String base) {
    String n = base;
    for (int i = 2; ; i++) {
      boolean used = false;
      for (VmConfig c : vms) used |= c.name.equals(n);
      if (!used) return n;
      n = base + " " + i;
    }
  }

  /** init_boot 按 Root 选项准备：有 ksuinit 就直接修补好（开机就加载 KernelSU），否则原厂 */
  public void prepareInitBoot(VmConfig c) throws IOException {
    if (c.hasRoot() && BootLoader.canPatch(ctx, c.root)) BootLoader.patchKsu(ctx, c.dir, c.root);
    else BootLoader.writeStock(ctx, BootLoader.initBoot(c.dir));
  }

  /** 恢复出厂：清 /data，init_boot 按 Root 选项重新准备 */
  public void factoryReset(VmConfig c) throws IOException {
    if (c.userdata().exists() && !c.userdata().delete()) throw new IOException("删不掉 /data");
    prepareInitBoot(c);
  }

  /** 复制一台：配置、/data（只拷有数据的部分，保持稀疏）、init_boot */
  public VmConfig cloneVm(VmConfig src, String name, Progress pr) throws IOException {
    VmConfig c = create(name);
    c.system = src.system;
    c.cpus = src.cpus;
    c.memMb = src.memMb;
    c.res = src.res;
    c.dpi = src.dpi;
    c.root = src.root;
    c.net = src.net;
    c.autoEnter = src.autoEnter;
    c.save();
    try {
      File ib = BootLoader.initBoot(src.dir);
      if (ib.exists()) sparseCopy(ib, BootLoader.initBoot(c.dir), null);
      else prepareInitBoot(c);
      if (src.userdata().exists()) sparseCopy(src.userdata(), c.userdata(), pr);
    } catch (IOException e) {
      delete(c);
      throw e;
    }
    return c;
  }

  public interface Progress {
    void step(long done, long total);
  }

  /** 拷稀疏文件：用 SEEK_DATA / SEEK_HOLE 只拷有数据的区段，再把全零的 64 KB 块跳过 */
  static void sparseCopy(File from, File to, Progress pr) throws IOException {
    long len = from.length();
    try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(from, "r");
         java.io.RandomAccessFile out = new java.io.RandomAccessFile(to, "rw")) {
      out.setLength(0);
      out.setLength(len);
      FileDescriptor fd = in.getFD();
      byte[] buf = new byte[1 << 16];
      long pos = 0, done = 0, used = Math.max(1, usedBytes(from));
      while (pos < len) {
        long data, hole;
        try {
          data = android.system.Os.lseek(fd, pos, 3 /* SEEK_DATA */);
          hole = android.system.Os.lseek(fd, data, 4 /* SEEK_HOLE */);
        } catch (Throwable e) {  // 不支持（或已经没有数据了：ENXIO）
          if (e instanceof android.system.ErrnoException && ((android.system.ErrnoException) e).errno == 6) break;
          data = pos;
          hole = len;
        }
        in.seek(data);
        for (long p = data; p < hole; ) {
          int n = (int) Math.min(buf.length, hole - p);
          in.readFully(buf, 0, n);
          boolean zero = true;
          for (int i = 0; i < n && zero; i++) zero = buf[i] == 0;
          if (!zero) {
            out.seek(p);
            out.write(buf, 0, n);
          }
          p += n;
          done += n;
          if (pr != null) pr.step(Math.min(done, used), used);
        }
        pos = hole;
      }
    }
  }

  /** 文件实际占的空间（稀疏文件只算有数据的块） */
  public static long usedBytes(File f) {
    if (!f.exists()) return 0;
    if (f.isDirectory()) {
      long s = 0;
      File[] fs = f.listFiles();
      if (fs != null) for (File x : fs) s += usedBytes(x);
      return s;
    }
    try {
      return android.system.Os.stat(f.getPath()).st_blocks * 512;
    } catch (Throwable e) {
      return f.length();
    }
  }

  static void deleteTree(File f) {
    File[] fs = f.listFiles();
    if (fs != null) for (File x : fs) deleteTree(x);
    f.delete();
  }

  /** 删除全部虚拟手机和系统镜像（回到第一次使用） */
  public synchronized void deleteAll() {
    deleteTree(root);
    deleteTree(image.dir);
    deleteTree(gsi.dir);
    vms.clear();
  }

  // ---- 旧版本（v82 及以前只有一台）搬过来 ----

  private void migrate() {
    SharedPreferences p = prefs();
    if (p.getBoolean("migrated83", false)) return;
    root.mkdirs();
    File oldData = new File(image.dir, "userdata.img"), oldBoot = BootLoader.initBoot(image.dir);
    if (oldData.exists() || oldBoot.exists()) {
      VmConfig c = newFromPrefs("主力机", p);
      c.system = VmConfig.STOCK;
      oldData.renameTo(c.userdata());
      oldBoot.renameTo(BootLoader.initBoot(c.dir));
      c.root = rootOf(c.dir);
      c.save();
    }
    if (gsi.ready()) {
      VmConfig c = newFromPrefs("GSI 测试机", p);
      c.system = VmConfig.GSI;
      gsi.userdata().renameTo(c.userdata());
      // 以前两个系统共用一个 init_boot：GSI 这台从原厂开始
      try {
        BootLoader.writeStock(ctx, BootLoader.initBoot(c.dir));
      } catch (IOException ignored) {
      }
      c.root = VmConfig.ROOT_NONE;
      c.save();
    }
    p.edit().putBoolean("migrated83", true).apply();
  }

  private String rootOf(File dir) {
    String f = BootLoader.patchedFamily(dir);
    return f != null ? f : VmConfig.ROOT_NONE;
  }

  private VmConfig newFromPrefs(String name, SharedPreferences p) {
    int n = 1;
    while (new File(root, "vm" + n).exists()) n++;
    File d = new File(root, "vm" + n);
    d.mkdirs();
    VmConfig c = new VmConfig(d.getName(), d);
    c.name = name;
    c.created = System.currentTimeMillis() + n;
    c.cpus = p.getInt("ncpus", 4);
    c.memMb = p.getInt("memMb", 0);
    c.res = p.getInt("res", 0);
    c.dpi = p.getInt("dpi", 0);
    c.net = p.getBoolean("net", true);
    return c;
  }

  // ---- 手机的情况 ----

  public long totalRamMb() {
    android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
    am.getMemoryInfo(mi);
    return mi.totalMem >> 20;
  }

  public long availRamMb() {
    android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
    am.getMemoryInfo(mi);
    return mi.availMem >> 20;
  }

  public long freeBytes() {
    return ctx.getFilesDir().getUsableSpace();
  }

  /** 自动档：手机内存的 1/3，2–8 GB，按 512 MB 取整 */
  public static long autoMemMb(long total) {
    return Math.min(8192, Math.max(2048, total / 3)) / 512 * 512;
  }

  public long memMb(VmConfig c) {
    return c.memMb > 0 ? c.memMb : autoMemMb(totalRamMb());
  }

  /** 手机的核心数（含暂时下线的小核），读 /sys/devices/system/cpu/possible，比如「0-7」 */
  public static int hostCores() {
    int n = Runtime.getRuntime().availableProcessors();
    try (BufferedReader r = new BufferedReader(new FileReader("/sys/devices/system/cpu/possible"))) {
      String l = r.readLine().trim();
      int dash = l.lastIndexOf('-');
      n = Math.max(n, Integer.parseInt(dash >= 0 ? l.substring(dash + 1) : l) + 1);
    } catch (Exception ignored) {
    }
    return n;
  }

  public static int maxCpus() {
    return Math.min(hostCores(), KERNEL_MAX_CPUS);
  }

  /** 开机用的 DPI：设了的，或者按分辨率（宽 360dp，和手机一样的布局） */
  public static int dpiOf(VmConfig c) {
    return c.dpi > 0 ? c.dpi : c.resolution()[0] * 320 / 720;
  }

  public static String memText(long mb) {
    return mb % 1024 == 0 ? (mb / 1024) + " GB" : String.format(Locale.ROOT, "%.1f GB", mb / 1024.0);
  }

  public static String sizeText(long bytes) {
    if (bytes >= (1L << 30)) return String.format(Locale.ROOT, "%.1f GB", bytes / 1073741824.0);
    if (bytes >= (1L << 20)) return String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0);
    return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
  }

  /** 「4 核 · 4 GB · 720×1280」 */
  public String summary(VmConfig c) {
    int[] r = c.resolution();
    return c.cpus + " 核 · " + memText(memMb(c)) + " · " + r[0] + "×" + r[1];
  }

  public String systemName(VmConfig c) {
    return c.isGsi() ? (gsi.ready() ? "导入的 GSI" : "导入的 GSI（已删除）") : "Android 14 原版";
  }

  public static String rootName(String root) {
    switch (root) {
      case VmConfig.ROOT_OFFICIAL: return "官方 KernelSU";
      case VmConfig.ROOT_NOVA: return "SukiSU-Nova";
      default: return "无 Root";
    }
  }

  /** 系统镜像能不能开机 */
  public boolean systemReady(VmConfig c) {
    return image.ready() && (!c.isGsi() || gsi.ready());
  }
}
