package com.xycs.vmbench;

import android.content.Context;
import android.content.SharedPreferences;
import com.xycs.vmbench.rom.DirectStore;
import java.io.BufferedReader;
import java.io.File;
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

  /** 点开头的都不是虚拟手机：正在建的、正在删的 */
  private static final String NEW = ".new-", DEL = ".del-";

  private static VmStore inst;
  /** 手机竖屏像素和密度（归一化：宽 < 高）。没记录过 = 0；渲染器起来后不再变（同一进程里尺寸要稳定） */
  private static volatile int[] host;
  /** 开机流程已经取过一次手机尺寸：之后同一进程里不再变（客户机尺寸、密度、画面页用同一份） */
  private static volatile boolean hostFrozen;

  public final Context ctx;
  /** 要删一个系统的目录了（null = 全部）：引擎让正在后台读它的先停下 */
  volatile java.util.function.Consumer<File> release;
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
    Words.init(c);
    root = new File(c.getFilesDir(), "vms");
    image = new AndroidImage(new File(c.getFilesDir(), "android14"));
    gsiRoot = new File(c.getFilesDir(), "gsis");
    loadHost();
    migrate();
    reload();
    cleanUp();
    migrate86();
    relinkGsis();
    migrateFollow();
    migrateDriver();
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

  /** 开机要不要 Android 14 原版：GSI 用它的 vendor；自带 vendor 的模拟器镜像不用。系统已经删了的当成要 */
  public boolean needsStock(String system) {
    for (SystemImport s : gsis()) if (VmConfig.gsi(s.id()).equals(system)) return !s.ownVendor();
    return true;
  }

  /** 这台的安卓是哪个 API 级别；只有自带 vendor 的老系统知道，别的是 0（按安卓 14 以上待它） */
  int apiOf(VmConfig c) {
    SystemImport s = gsiOf(c);
    return s == null ? 0 : s.api();
  }

  /** 这台用的是不是厂商的系统 */
  public boolean isMaker(VmConfig c) {
    return isMaker(c.system);
  }

  public boolean isMaker(String system) {
    return system.startsWith(VmConfig.GSI_PREFIX) && !system.contains("/") && new SystemImport(new File(gsiRoot, system.substring(VmConfig.GSI_PREFIX.length()))).maker();
  }

  /** 这台用的导入系统的说明（INFO）；系统删掉以后也读得到。原版或者没有记录是 "" */
  String infoOf(VmConfig c) {
    String id = c.gsiId();
    return id == null || id.isEmpty() || id.contains("/") ? "" : new SystemImport(new File(gsiRoot, id)).info();
  }

  /**
   * 删导入的系统：说明（INFO）留着，重新导入同一个时靠它把原来用它的虚拟手机接回来。
   * 先删 system.img，最后删 API：中途被杀也不会留下「有 system、没有 API」的目录，那样会被当成普通 GSI，配着安卓 14 的 vendor 去开。
   */
  void deleteGsi(String id) {
    File d = new File(gsiRoot, id), sys = new File(d, "system.img"), api = new File(d, "API");
    if (release != null) release.accept(d);
    sys.delete();
    if (sys.exists()) return;  // 删不掉就都留着
    File[] fs = d.listFiles();
    if (fs != null) for (File f : fs) if (!f.getName().equals("INFO") && !f.equals(api)) deleteTree(f);
    api.delete();
  }

  /** 系统删掉又重新导入（编号变了）的：认出是同一个就指过去，/data 不动 */
  synchronized void relinkGsis() {
    for (VmConfig c : vms) {
      if (!c.isGsi() || gsiOf(c) != null) continue;
      String s = findSystem(c.system, infoOf(c));
      if (s == null) continue;
      c.system = s;
      c.save();
    }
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

  /** 一次性：在本机驱动真用过没问题的芯片上，以前选了 Turnip 的换成本机驱动（那时还没有它，或者还是试验）。以后自己再选 Turnip 就不动 */
  private void migrateDriver() {
    SharedPreferences p = prefs();
    if (!GpuAdreno.proven() || p.getBoolean("ownDriverMigrated", false)) return;
    for (VmConfig c : list())
      if (GpuPass.TURNIP.equals(c.gpuMode)) {
        c.gpuMode = GpuPass.ADRENO;
        c.save();
      }
    p.edit().putBoolean("ownDriverMigrated", true).apply();
  }

  public SharedPreferences prefs() {
    return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  public synchronized void reload() {
    vms.clear();
    File[] ds = root.listFiles();
    if (ds != null)
      for (File d : ds) {
        if (!d.isDirectory() || d.getName().startsWith(".") || !new File(d, "config.json").exists()) continue;
        try {
          vms.add(VmConfig.load(d));
        } catch (IOException ignored) {
        }
      }
    Collections.sort(vms, (a, b) -> Long.compare(a.created, b.created));
  }

  /** 上次 App 被杀时没做完的：建到一半的、删到一半的清掉，恢复到一半的快照接着换完。只在进程刚起来、还没有后台活时调 */
  private void cleanUp() {
    DirectStore.deleteTemp(image.dir);  // 「系统文件直接映射」做到一半的，一份 1 GB 多
    File[] ds = root.listFiles((d, n) -> n.startsWith(NEW) || n.startsWith(DEL));
    if (ds != null) for (File d : ds) deleteTree(d);
    // 导入系统做到一半的：INFO 最后才写，没有它就是没做完（只剩 INFO 的是删掉的系统，要留）
    // 有 INFO、没有 system.img 的是 deleteGsi 删到一半：列表里已经看不到它，剩下的分区（几百 MB）不在这里接着删就再也删不掉
    File[] gs = gsiRoot.listFiles();
    if (gs != null)
      for (File d : gs)
        if (!new File(d, "INFO").exists()) deleteTree(d);
        else if (!new File(d, "system.img").exists()) deleteGsi(d.getName());
        else DirectStore.deleteTemp(d);
    for (VmConfig c : list()) SnapshotStore.recover(c);
  }

  /** 下一台的目录（还没建）。编号只增不减：新的一台不会沿用删掉那台的失败记录、序列号 */
  private synchronized File nextDir() {
    SharedPreferences p = prefs();
    int n = Math.max(1, p.getInt("vmNext", 1));
    File[] ds = root.listFiles();
    if (ds != null)
      for (File d : ds)
        if (d.getName().matches("vm\\d{1,8}")) n = Math.max(n, Integer.parseInt(d.getName().substring(2)) + 1);
    p.edit().putInt("vmNext", n + 1).apply();
    return new File(root, "vm" + n);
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
    File d = nextDir();
    d.mkdirs();
    VmConfig c = new VmConfig(d.getName(), d);
    c.name = name;
    c.ident = renumber(new Identity());
    c.wifi = newWifi(c, null);
    c.created = System.currentTimeMillis();
    c.save();
    vms.add(c);
    return c;
  }

  /** 换一套新编号，和现有的都不一样；原来那套不留 */
  synchronized Identity renumber(Identity x) {
    do x.renewAll();
    while (numberTaken(x));
    return x.forCopy();
  }

  // ---- 虚拟机里的 Wi-Fi ----

  /** 这台的 Wi-Fi；以前的虚拟机没有，第一次用到时生成一份存下来。要写文件，别在界面线程的重组里调 */
  synchronized WifiSet wifi(VmConfig c) {
    if (c.wifi == null) {
      c.wifi = newWifi(c, null);
      c.save();
    }
    return c.wifi;
  }

  /** 改一项：换一份新的再存，开机线程手里那份不动 */
  synchronized void editWifi(VmConfig c, java.util.function.Consumer<WifiSet> change) {
    WifiSet w = wifi(c).copy();
    change.accept(w);
    c.wifi = w;
    c.save();
  }

  /** 新的名字、密码、热点地址，和现有的都不一样；from 不是空的就只换这几样，别的照抄 */
  synchronized WifiSet newWifi(VmConfig c, WifiSet from) {
    WifiSet w = from == null ? WifiSet.fresh() : from.copy();
    if (from != null) w.renew();
    while (wifiTaken(w)) w.renew();
    w.bssidApart(c.ident == null ? Identity.OLD_MAC : c.ident.get(Identity.Field.MAC));
    return w;
  }

  private boolean wifiTaken(WifiSet w) {
    for (VmConfig o : vms) if (w.clashes(o.wifi)) return true;
    return false;
  }

  /** 这台的系统是不是默认用 Wi-Fi（要读导入系统的目录） */
  boolean wifiByDefault(VmConfig c) {
    return WifiSet.byDefault(!c.isGsi(), isMaker(c), wifiApi(c));
  }

  /** 按哪个版本的安卓拼 Wi-Fi 命令；0 = 看不出来（换了 system 的 GSI），按 14 */
  int wifiApi(VmConfig c) {
    SystemImport s = gsiOf(c);
    com.xycs.vmbench.rom.RomSlot r = s == null ? null : s.rom();
    return r != null ? r.sdk() : s == null ? 0 : s.api();
  }

  /** 别的虚拟机已经用着这里面的哪个编号 */
  synchronized boolean numberTaken(Identity x) {
    for (VmConfig o : vms) if (o.ident != null && o.ident.clashes(x)) return true;
    return false;
  }

  /** 连快照一起删。先改名（一下子就从列表里没了，删到一半被杀也不会留下缺文件的一台），再在后台慢慢删文件 */
  public synchronized void delete(VmConfig c) {
    File d = new File(root, DEL + c.id);
    if (c.dir.renameTo(d)) new Thread(() -> deleteTree(d), "vm-delete").start();
    else deleteTree(c.dir);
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
    c.applyNext();
    if (c.userdata().exists() && !c.userdata().delete()) throw new IOException("删不掉 /data");
    TeeKeys.forget(c.dir);
    Parts.drop(c.dir);
    BootDoctor.Memory.forget(c.dir);
    new File(c.dir, GpuGuard.REACHED).delete();
    adaptData(c.dir, c.dir);
    if (c.ident != null && !c.ident.nameDone.isEmpty()) {  // 编号不变，和真手机一样；写进去的设备名跟着 /data 没了
      c.ident.nameDone = "";
      c.save();
    }
    if (c.wifi != null) editWifi(c, WifiSet::dataGone);
    prepareInitBoot(c);
  }

  /** /data 换过了。自己试学到的改动（adapt.json）不在 /data 里：/data 换过了照旧能用，正在试的、上次的症状不算了。from 和 to 不同是复制过去 */
  static void adaptData(File from, File to) throws IOException {
    new File(to, AppCompile.FILE).delete();  // 编过哪些应用是跟着 /data 的
    File f = new File(from, com.xycs.vmbench.rom.RomAdapt.FILE), t = new File(to, f.getName());
    if (!f.exists()) return;
    String s = com.xycs.vmbench.rom.RomAdapt.dataChanged(new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8));
    if (s != null) SparseFiles.writeAtomic(t, s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    else t.delete();
  }

  // ---- 做好了才算数的新虚拟手机（复制一台、从备份导入） ----

  /**
   * 还没做好的一台：放在 vms/.new-N/，没有 config.json，也不在列表里。往里写完镜像、填好字段后 {@link #adopt}；
   * 中途出错由调用方 deleteTree(t.dir)，被杀了下次打开 App 清掉。
   */
  synchronized VmConfig newDraft(String name) throws IOException {
    root.mkdirs();
    int n = 1;
    while (new File(root, NEW + n).exists()) n++;
    File d = new File(root, NEW + n);
    if (!d.mkdirs()) throw new IOException("建不了目录 " + d.getName());
    VmConfig t = new VmConfig(d.getName(), d);
    t.name = name;
    return t;
  }

  /** 做好了：写 config.json，整个目录改名成正式的 vmN（这一步是原子的），放进列表 */
  synchronized VmConfig adopt(VmConfig t) throws IOException {
    t.created = System.currentTimeMillis();
    t.saveOrThrow();
    SparseFiles.syncDir(t.dir);
    File d = nextDir();
    SparseFiles.move(t.dir, d);
    SparseFiles.syncDir(root);
    VmConfig c = VmConfig.load(d);
    vms.add(c);
    return c;
  }

  /** 复制一台：配置、/data（只拷有数据的部分，保持稀疏）、init_boot、底层分区。拷完才出现在列表里 */
  VmConfig cloneVm(VmConfig src, String name, SparseFiles.Progress pr) throws IOException {
    String why = SnapshotStore.blocked(src);
    if (why != null) throw new IOException(why);
    src = src.after();
    requireSpace(root, SnapshotStore.need(src.dir));
    VmConfig t = newDraft(name);
    t.system = src.system;
    t.cpus = src.cpus;
    t.memMb = src.memMb;
    t.res = src.res;
    t.dpi = src.dpi;
    t.root = src.root;
    t.net = src.net;
    t.adbForward = src.adbForward;
    t.autoEnter = src.autoEnter;
    t.clipSync = src.clipSync;
    t.noCapture = src.noCapture;
    t.refresh = src.refresh;
    t.gpuMode = src.gpuMode;
    t.gpuSkiaVk = src.gpuSkiaVk;
    t.selinux = src.selinux;
    // 机型照抄；编号换新的，不然两台在应用看来是同一部手机
    t.ident = renumber(src.ident == null ? new Identity() : src.ident.copy());
    t.ident.resetIds = true;
    // Wi-Fi 也换新的名字；/data 里存着的旧网络开机时会忘掉
    t.wifi = newWifi(t, src.wifi);
    // 传感器、定位、相机的选择不带过去：新的一台要用户自己再选一次
    try {
      File ib = BootLoader.initBoot(src.dir);
      if (ib.exists()) SparseFiles.copy(ib, BootLoader.initBoot(t.dir), null);
      else prepareInitBoot(t);
      if (Parts.file(src).exists()) SparseFiles.copy(Parts.file(src), Parts.file(t), null);
      if (src.userdata().exists()) SparseFiles.copy(src.userdata(), t.userdata(), pr);
      TeeKeys.copy(src.dir, t.dir);
      adaptData(src.dir, t.dir);
      return adopt(t);
    } catch (IOException | RuntimeException | Error e) {
      deleteTree(t.dir);
      if (String.valueOf(e.getMessage()).contains("ENOSPC")) throw new IOException("手机空间不够");
      throw e;
    }
  }

  /**
   * 从备份文件建一台新的（现有的都不动）。读到末尾、校验都对了才出现在列表里。
   * 备份用的系统这台手机上没有就抛 {@link VmBackup.NeedSystem}（在写 /data 之前）。
   */
  VmConfig importBackup(java.io.InputStream in, SparseFiles.Progress pr) throws IOException {
    return importBackup(in, null, pr);
  }

  /** pass：备份里带着密钥的要；没给、不对就抛 {@link VmBackup.NeedPass}，也在写 /data 之前 */
  VmConfig importBackup(java.io.InputStream in, String pass, SparseFiles.Progress pr) throws IOException {
    root.mkdirs();
    VmConfig t = newDraft("");
    try {
      VmBackup.Head h = VmBackup.read(in, t.dir, x -> {
        String s = findSystem(x.gsi ? "gsi" : VmConfig.STOCK, x.systemInfo);
        if (s == null) throw new VmBackup.NeedSystem(x.systemTitle());
        requireSpace(root, x.used);
        x.keys(t.dir, pass);
        t.system = s;
      }, (done, all) -> {
        // used 是备份里自己写的，不能全信：真快写满时停下来，别把手机塞满
        if (disk.free(root) < RESERVE / 4) throw new IOException("手机空间不够");
        if (pr != null) pr.step(done, all);
      });
      h.fill(t, maxCpus(), totalRamMb());
      SystemImport g = gsiOf(t);
      com.xycs.vmbench.rom.RomSlot rom = g == null ? null : g.rom();
      String ad = h.adapt() == null || rom == null ? null : com.xycs.vmbench.rom.RomAdapt.restore(h.adapt(), com.xycs.vmbench.rom.RomAdapt.key(rom.text()));
      if (ad != null) SparseFiles.writeAtomic(new File(t.dir, com.xycs.vmbench.rom.RomAdapt.FILE), ad.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      t.name = freeName(h.name);
      // 编号跟着备份走，和导出时是同一部手机；旧备份里没有就给新的，这部手机上已经有一台用着的也换新的
      t.ident = h.ident();
      boolean taken = t.ident != null && numberTaken(t.ident);
      if (t.ident == null || taken) t.ident = renumber(t.ident == null ? new Identity() : t.ident);
      WifiSet w = h.wifi();
      if (w != null) w.again();  // 在别的手机上没连成，不算这里的
      t.wifi = w == null || taken || wifiTaken(w) ? newWifi(t, w) : w;
      if (taken) t.ident.resetIds = true;  // android_id 在 /data 里，不换的话应用还是认成同一部，和复制一台一样
      VmConfig c = adopt(t);
      c.renumbered = taken;
      return c;
    } catch (IOException | RuntimeException | Error e) {
      deleteTree(t.dir);
      throw e;
    }
  }

  /**
   * 快照 / 备份里记的系统，在这台手机上是哪一个。GSI 编号还在就是它；删了以后重新导入过、或者换了手机，编号会变，
   * 就按导入时记的说明（文件名去掉扩展名 + 文件系统和大小）找同一个。找不到返回 null
   */
  String findSystem(String system, String info) {
    if (!system.startsWith("gsi")) return VmConfig.STOCK;
    for (SystemImport s : gsis()) if (VmConfig.gsi(s.id()).equals(system)) return system;
    String want = SystemImport.sameKey(info);
    if (!want.isEmpty()) for (SystemImport s : gsis()) if (SystemImport.sameKey(s.info()).equals(want)) return VmConfig.gsi(s.id());
    return null;
  }

  /** 有几份快照用这个导入的系统 */
  int snapshotsOf(SystemImport s) {
    int n = 0;
    for (VmConfig c : list()) for (SnapshotStore.Snap x : SnapshotStore.list(c)) if (VmConfig.gsi(s.id()).equals(findSystem(x.system, x.info))) n++;
    return n;
  }

  // ---- 空间 ----

  /** 拷大文件以后手机至少还要剩这么多（虚拟机开着时 /data 还会长，手机自己也要用） */
  static final long RESERVE = 1L << 30;

  /** 问文件系统的两件事。单测里换掉：Robolectric 的 Os.stat 恒返回 0，也没法真的把盘写满 */
  static class Disk {
    /** 一个文件实际占多少（稀疏文件只算有数据的块） */
    long used(File f) {
      try {
        return android.system.Os.stat(f.getPath()).st_blocks * 512;
      } catch (Throwable e) {
        return f.length();
      }
    }

    long free(File d) {
      return d.getUsableSpace();
    }
  }

  static volatile Disk disk = new Disk();

  /** 再写 need 字节放不放得下；放不下返回给人看的原因 */
  static String noSpace(File dir, long need) {
    long free = disk.free(dir);
    return free >= need + RESERVE ? null
        : "手机空间不够：要 " + sizeText(need) + "，另外留 " + sizeText(RESERVE) + "，现在只剩 " + sizeText(free);
  }

  static void requireSpace(File dir, long need) throws IOException {
    String why = noSpace(dir, need);
    if (why != null) throw new IOException(why);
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
    return disk.used(f);
  }

  static void deleteTree(File f) {
    File[] fs = f.listFiles();
    if (fs != null) for (File x : fs) deleteTree(x);
    f.delete();
  }

  /** 删除全部虚拟手机和系统镜像（回到第一次使用） */
  public synchronized void deleteAll() {
    if (release != null) release.accept(null);
    deleteTree(root);
    image.deleteAll();
    deleteTree(gsiRoot);
    deleteTree(new File(ctx.getFilesDir(), GsiDownloads.DIR));
    deleteTree(new File(ctx.getFilesDir(), RomScan.FILE));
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
    File d = nextDir();
    d.mkdirs();
    VmConfig c = new VmConfig(d.getName(), d);
    c.name = name;
    c.created = System.currentTimeMillis() + Integer.parseInt(c.id.substring(2));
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
    return disk.free(ctx.getFilesDir());
  }

  /** 给虚拟机的内存最少选多少 MB */
  static final int MIN_MEM_MB = 2048;

  /** 自动档：手机内存的 1/3，2–8 GB，按 512 MB 取整。安全模式一直是它，快速模式见 {@link #autoFast} */
  public static long autoMemMb(long total) {
    return Math.min(8192, Math.max(MIN_MEM_MB, total / 3)) / 512 * 512;
  }

  /** 厂商系统给到这么多才不用一直丢文件再读（{@link MemAuto} 开头：4016 MB 一点也省不掉） */
  static final int MAKER_MEM_MB = 4608;

  /**
   * 快速模式的自动档（15107 是量的，别的手机是按标称的 93% 估的，没有在上面跑过）：
   * <pre>
   * 手机        系统报的   原版         厂商系统
   * 6 GB        约 5600   2048         2304（以前 2048）
   * 8 GB        约 7400   2304（2048）  3328（以前 2048）
   * 12 GB       约 11200  3584         4608（以前 3584）
   * 16 GB       15107     4608         4608
   * 24 GB       约 23500  7680         7680
   * </pre>
   * 4 GB 以下按 256 取整：512 一格在小内存手机上一下就少掉两成。厂商系统往 {@link #MAKER_MEM_MB} 靠，不过手机内存的 45%：
   * 再多归还内存就会当成占多了去要（{@link MemGive.Gate#cap}），设置里也会提醒。
   * 8 GB 的给 3328：4016 里能丢的只有映射着的文件 992，加上内核要留的约 200，少于 3.2 GB 多半开不起来。
   * 代价是手机剩得少（按可用六成估：12 GB 剩约 1.2 GB，8 GB 剩几百 MB），靠归还内存撑着，切到后台更容易被清掉。
   */
  static long autoFast(long total, boolean maker) {
    long mb = Math.min(8192, Math.max(MIN_MEM_MB, total / 3));
    if (maker) mb = Math.max(mb, Math.min(MAKER_MEM_MB, total * 45 / 100));
    int step = mb < 4096 ? 256 : 512;
    return mb / step * step;
  }

  /** 「自动」至少给多少：看这个系统和现在选的运行方式 */
  private long autoLeast(String system) {
    long total = totalRamMb();
    boolean fast = RunMode.wantsCohostAll(prefs().getInt("runMode", 0), java.util.Arrays.asList(prefs().getString("extraArgs", "").trim().split("\\s+")));
    return fast ? autoFast(total, isMaker(system)) : autoMemMb(total);
  }

  /** 这台要给多少：用户定的，或者「自动」现在会给的；开着的那台是开机时给的 */
  public long memMb(VmConfig c) {
    if (c.memMb > 0) return c.memMb;
    Pin p = pin;
    return p != null && p.id.equals(c.id) && !c.newMem ? p.mb : autoMb(c.system);
  }

  /**
   * 用这个系统的虚拟机，「自动」现在给多少。界面上写的和开机用的都是它。打开了「{@link MemAuto#TITLE}」的厂商系统还看手机现在可用多少；
   * 有虚拟机开着时可用的被它占了一大块，不看，用上次算的。
   */
  public long autoMb(String system) {
    long total = totalRamMb();
    long least = autoLeast(system);
    if (!autoByFree(system)) return least;
    long avail = pin == null ? PhoneMem.availMb(proc) : 0;
    synchronized (this) {
      return shown = MemAuto.pick(total, avail, shown, least);
    }
  }

  /** 「自动」看不看手机现在可用多少 */
  public boolean autoByFree(String system) {
    return prefs().getBoolean(MemAuto.PREF, false) && isMaker(system);
  }

  /** 上次给厂商系统算的；0 = 还没算过 */
  private long shown;
  /** 单元测试会换掉 */
  File proc = new File("/proc");

  /** 正在开着的那台给了多少 */
  private static final class Pin {
    final String id;
    final long mb;
    /** 是按手机现在可用多少算的 */
    final boolean byFree;

    Pin(String id, long mb, boolean byFree) {
      this.id = id;
      this.mb = mb;
      this.byFree = byFree;
    }
  }

  private volatile Pin pin;
  /** 上一次的，停了也留着：自动再开要用 */
  private Pin last;
  private static final String GIVEN = "memGiven.";

  /**
   * 要开这台了：定下给多少，停之前（虚拟机里自己重启也算没停）不再变。记下来，App 没了以后还知道那次给了多少。
   * again = 不是用户重新点的开机，是停了接着再开：还是这一台、设置没变，就照上一次给的。手机这时还没收回上一次占的内存，
   * 现在可用多少是偏低的；同一次故障恢复里两次给得不一样，前后也没法比。返回是不是照上一次的。
   */
  boolean memStart(VmConfig c, boolean again) {
    memStop();
    boolean free = c.memMb == 0 && autoByFree(c.system), same = again && free && last != null && last.byFree && last.id.equals(c.id);
    long mb = same ? last.mb : memMb(c);
    pin = last = new Pin(c.id, mb, free);
    android.content.SharedPreferences.Editor ed = prefs().edit();
    (c.memMb > 0 ? ed.remove(GIVEN + c.id) : ed.putInt(GIVEN + c.id, (int) mb)).apply();
    return same;
  }

  /** 这次其实用安全模式开（自动恢复换过来的，或者快速模式刚退回去）：自动的内存也照安全模式的给，命令行和一直用安全模式的一样 */
  void memSafe(VmConfig c) {
    Pin p = pin;
    if (p == null || c.memMb > 0) return;
    long total = totalRamMb(), old = autoMemMb(total);
    if (p.mb <= old || p.mb > autoFast(total, isMaker(c.system))) return;  // 更多的是看手机空得多才给的，和运行方式无关
    pin = last = new Pin(p.id, old, p.byFree);
    prefs().edit().putInt(GIVEN + c.id, (int) old).apply();
  }

  void memStop() {
    pin = null;
  }

  /** 上次开这台「自动」给了多少；自己定的、没开过的是现在会给的 */
  long memGiven(VmConfig c) {
    return c.memMb > 0 ? c.memMb : prefs().getInt(GIVEN + c.id, (int) memMb(c));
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
    return (image.ready() || !needsStock(c.system)) && (!c.isGsi() || gsiOf(c) != null);
  }
}
