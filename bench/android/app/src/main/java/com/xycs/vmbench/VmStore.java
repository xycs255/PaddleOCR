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
 * 所有虚拟手机（files/vms/ 下每台一个目录）和共用的系统镜像（files/android14/ 原版、files/gsis/&lt;编号&gt;/ 导入的，
 * 可以导入好几个，每台自己选用哪个）。
 * 同时只开一台（渲染器、网络、共享目录每个 App 进程只有一份）。
 */
public final class VmStore {
  /** 客户机屏幕（渲染器报给 SurfaceFlinger 的尺寸）。渲染器每个 App 进程只按第一次的尺寸起，换尺寸要重开 App */
  public static final int[][] RES = {{720, 1280}, {1080, 1920}, {1080, 2340}};
  public static final int[] DPIS = {0, 240, 320, 400, 480};
  /**
   * VmConfig.res 的编码：0..2 = RES 预设；RES_FOLLOW.. = 跟随手机（质量 = res - RES_FOLLOW，流畅/均衡/清晰/原生）。
   * config.json 的 "res" 字段不变，旧 App 读到大数会夹成最后一个预设，不会崩
   */
  public static final int RES_FOLLOW = 3;
  public static final int RES_COUNT = RES_FOLLOW + GuestGeometry.Q_COUNT;
  /** 内核编译时的 CONFIG_NR_CPUS */
  public static final int KERNEL_MAX_CPUS = 8;
  public static final long USERDATA_BYTES = 8L << 30;
  public static final String PREFS = "vm";

  private static VmStore inst;
  /** 手机竖屏像素和密度（归一化：宽 < 高）。没记录过 = 0；渲染器起来后不再变（同一进程里尺寸要稳定） */
  private static volatile int[] host;
  /** 开机流程已经取过一次手机尺寸：之后同一进程里不再变（客户机尺寸、密度、画面页用同一份） */
  private static volatile boolean hostFrozen;

  public final Context ctx;
  public final File root;
  public final AndroidImage image;
  /** 导入的系统都在这下面，每个一个目录 */
  public final File gsiRoot;
  private final List<VmConfig> vms = new ArrayList<>();

  public static synchronized VmStore get(Context c) {
    if (inst == null) inst = new VmStore(c.getApplicationContext());
    return inst;
  }

  private VmStore(Context c) {
    ctx = c;
    root = new File(c.getFilesDir(), "vms");
    image = new AndroidImage(new File(c.getFilesDir(), "android14"));
    gsiRoot = new File(c.getFilesDir(), "gsis");
    loadHost();
    migrate();
    reload();
    migrate86();
    migrateFollow();
  }

  // ---- 手机屏幕（客户机「跟随手机」用） ----

  private void loadHost() {
    if (host != null) return; // 本进程已经定了（或 recordDisplay 已经写过）
    SharedPreferences p = prefs();
    int w = p.getInt("hostW", 0), h = p.getInt("hostH", 0), d = p.getInt("hostDpi", 0);
    if (w > 0 && h > 0) host = new int[] {w, h, d};
  }

  /** 开机流程里在取客户机尺寸之前调一次：从这里起手机尺寸、密度不再变（避免开机中途转屏/折叠让尺寸和密度来自两份快照） */
  public static void freezeHost() {
    hostFrozen = true;
  }

  /**
   * 记下这部手机的屏幕：整块屏幕像素（含刘海、系统栏）归一化成竖屏，加上密度。
   * 总是写进 prefs；渲染器已经按某个尺寸起了（VmGfx.startedWidth != 0）就不改内存里的值，下个进程再生效。
   * 必须在 Activity 的 startRoute / engine.start 之前调用。
   */
  public static void recordDisplay(android.app.Activity a) {
    int w, h;
    if (android.os.Build.VERSION.SDK_INT >= 30) {
      android.graphics.Rect b = a.getWindowManager().getMaximumWindowMetrics().getBounds();
      w = b.width();
      h = b.height();
    } else {
      android.util.DisplayMetrics m = new android.util.DisplayMetrics();
      a.getWindowManager().getDefaultDisplay().getRealMetrics(m);
      w = m.widthPixels;
      h = m.heightPixels;
    }
    int dpi = a.getResources().getDisplayMetrics().densityDpi;
    if (w <= 0 || h <= 0) return;
    int pw = Math.min(w, h), ph = Math.max(w, h);
    try {
      a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
          .putInt("hostW", pw).putInt("hostH", ph).putInt("hostDpi", dpi).apply();
    } catch (RuntimeException ignored) {
    }
    if (VmGfx.startedWidth != 0 || hostFrozen) return;
    host = new int[] {pw, ph, dpi}; // 一次写入一份不可变快照，读的一边永远拿到同一份
  }

  /** {手机宽, 手机高, 手机 dpi}（竖屏、归一化）；没记录过 = 默认 1080×2340 @ 420 */
  public static int[] hostInfo() {
    int[] x = host;
    int w = x == null ? 0 : x[0], h = x == null ? 0 : x[1], d = x == null ? 0 : x[2];
    if (w <= 0 || h <= 0) return new int[] {GuestGeometry.DEF_W, GuestGeometry.DEF_H, GuestGeometry.DEF_DPI};
    return new int[] {w, h, d > 0 ? d : GuestGeometry.DEF_DPI};
  }

  public static boolean isFollow(int res) {
    return res >= RES_FOLLOW;
  }

  /** 跟随手机的质量档 0..3；非跟随返回 0 */
  public static int followQuality(int res) {
    return isFollow(res) ? Math.min(res - RES_FOLLOW, GuestGeometry.Q_COUNT - 1) : 0;
  }

  public static int followRes(int q) {
    return RES_FOLLOW + GuestGeometry.clampQ(q);
  }

  /** res 编码 → 客户机 {宽, 高} */
  public static int[] sizeOf(int res) {
    res = Math.max(0, Math.min(res, RES_COUNT - 1));
    if (!isFollow(res)) return RES[res];
    int[] h = hostInfo();
    return GuestGeometry.guestSize(h[0], h[1], res - RES_FOLLOW);
  }

  /** 开机用的 DPI：手动设了的优先；跟随手机按手机 dp 宽度换算；预设按宽 360dp */
  public static int autoDpiForWidth(VmConfig c, int guestW) {
    if (c.dpi > 0) return c.dpi;
    return autoDpiFor(c.res, guestW);
  }

  /** 设置页「自动（N）」 */
  public static int autoDpiForRes(int res) {
    return autoDpiFor(res, sizeOf(res)[0]);
  }

  private static int autoDpiFor(int res, int guestW) {
    if (isFollow(res)) {
      int[] h = hostInfo();
      return GuestGeometry.dpiFor(h[2], h[0], h[1], guestW);
    }
    return guestW * 320 / 720;
  }

  /** 「720p」「1080p」「1080 长屏」「跟随手机 720×1584」 */
  public static String resText(int res) {
    res = Math.max(0, Math.min(res, RES_COUNT - 1));
    if (res == 0) return "720p";
    if (res == 1) return "1080p";
    if (res == 2) return "1080 长屏";
    int[] r = sizeOf(res);
    return "跟随手机 " + r[0] + "×" + r[1];
  }

  // ---- 导入的系统（GSI） ----

  /** 导入好的，按导入的先后 */
  public List<SystemImport> gsis() {
    List<SystemImport> l = new ArrayList<>();
    File[] ds = gsiRoot.listFiles();
    if (ds != null)
      for (File d : ds) {
        SystemImport s = new SystemImport(d);
        if (d.isDirectory() && s.ready()) l.add(s);
      }
    Collections.sort(l, (a, b) -> Long.compare(new File(a.dir, "INFO").lastModified(), new File(b.dir, "INFO").lastModified()));
    return l;
  }

  /** 这台用的导入系统；不是 GSI 或者已经删了是 null */
  public SystemImport gsiOf(VmConfig c) {
    String id = c.gsiId();
    if (id == null || id.isEmpty() || id.contains("/")) return null;
    SystemImport s = new SystemImport(new File(gsiRoot, id));
    return s.ready() ? s : null;
  }

  /** 新导入一个用的空位置（g1、g2……，删过的编号不再用，免得还指着它的虚拟手机认错系统） */
  public synchronized SystemImport newGsiSlot() {
    gsiRoot.mkdirs();
    SharedPreferences p = prefs();
    int n = Math.max(1, p.getInt("gsiNext", 1));
    while (new File(gsiRoot, "g" + n).exists()) n++;
    p.edit().putInt("gsiNext", n + 1).apply();
    File d = new File(gsiRoot, "g" + n);
    d.mkdirs();
    return new SystemImport(d);
  }

  /** 有几台在用这个导入的系统 */
  public synchronized int usersOf(SystemImport s) {
    int n = 0;
    for (VmConfig c : vms) if (VmConfig.gsi(s.id()).equals(c.system)) n++;
    return n;
  }

  /** v85 及以前只有一个导入的系统（files/gsi/）：搬成 files/gsis/g1，用它的虚拟手机改成 gsi:g1 */
  private void migrate86() {
    File old = new File(ctx.getFilesDir(), "gsi");
    boolean moved = false;
    if (old.isDirectory()) {
      gsiRoot.mkdirs();
      File to = new File(gsiRoot, "g1");
      moved = !to.exists() && new SystemImport(old).ready() && old.renameTo(to);
      if (!moved && !new SystemImport(old).ready()) deleteTree(old);
      if (moved && prefs().getInt("gsiNext", 1) < 2) prefs().edit().putInt("gsiNext", 2).apply();
    }
    for (VmConfig c : list())
      if ("gsi".equals(c.system)) {
        c.system = VmConfig.gsi("g1");
        c.save();
      }
  }

  /**
   * 一次性：以前建的虚拟手机还是固定预设（720p / 1080p / 1080 长屏），在这台手机上会留黑边。改成「跟随手机」
   * （720p → 流畅，其余 → 清晰），手动 DPI 是按 720 宽设计的，一并改回自动。/data 不受影响（密度每次开机由内核参数给）。
   * 想用固定预设的，迁移之后在设置里自己再选一次。
   */
  private void migrateFollow() {
    SharedPreferences p = prefs();
    if (p.getBoolean("resFollowMigrated", false)) return;
    for (VmConfig c : list())
      if (!isFollow(c.res)) {
        c.res = followRes(c.res == 0 ? 0 : 2);
        c.dpi = 0;
        c.save();
      }
    p.edit().putBoolean("resFollowMigrated", true).apply();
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
    c.adbForward = src.adbForward;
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
    deleteTree(gsiRoot);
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
    SystemImport gsi = new SystemImport(new File(ctx.getFilesDir(), "gsi"));
    if (gsi.ready()) {
      VmConfig c = newFromPrefs("GSI 测试机", p);
      c.system = "gsi";  // migrate86() 再改成 gsi:g1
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
    c.res = p.getInt("res", RES_FOLLOW);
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

  /** 开机用的 DPI：设了的，或者自动（跟随手机时和手机同 dp 宽度，预设按宽 360dp） */
  public static int dpiOf(VmConfig c) {
    return autoDpiForWidth(c, c.resolution()[0]);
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
    if (!c.isGsi()) return "Android 14 原版";
    SystemImport s = gsiOf(c);
    return s != null ? s.title() : "导入的系统（已删除）";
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
    return image.ready() && (!c.isGsi() || gsiOf(c) != null);
  }
}
