package com.xycs.vmbench;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台虚拟手机：名字、系统、硬件、Root。每台一个目录（files/vms/&lt;id&gt;/），放 config.json、自己的
 * /data（userdata.img）、init_boot 分区（init_boot.img）和开机记录（logs/）。系统镜像多台共用。
 */
public final class VmConfig implements Cloneable {
  public static final String STOCK = "stock";
  /** 导入的系统：「gsi:<导入的编号>」，对应 files/gsis/<编号>/（v85 及以前只有一个，叫「gsi」，v86 搬成 gsi:g1） */
  public static final String GSI_PREFIX = "gsi:";
  public static final String ROOT_OFFICIAL = "official", ROOT_NOVA = "nova", ROOT_NONE = "none";

  public final String id;
  public final File dir;
  public String name = "虚拟手机";
  /** stock = 原版 Android 14；gsi:<编号> = 导入的系统（GSI 只换 system，vendor 用原版的；官方模拟器镜像自带 vendor） */
  public String system = STOCK;
  public int cpus = 4;
  /** 0 = 自动（手机内存的 1/3，2–8 GB） */
  public int memMb;
  /** 0..2 = VmStore.RES 预设下标；VmStore.RES_FOLLOW.. = 跟随手机（质量 = res - RES_FOLLOW） */
  public int res;
  /** 0 = 自动（跟随手机：和手机同 dp 宽度；预设：宽 360dp） */
  public int dpi;
  public String root = ROOT_OFFICIAL;
  public boolean net = true;
  /** 手机本机的端口能用 adb 连进虚拟机（VmEngine.ADB_PORT）；虚拟机的 adbd 不要授权，默认关 */
  public boolean adbForward;
  /** 打开 App 时自动开机（只能有一台开着） */
  public boolean autoBoot;
  /** 开机完成后自动进入画面 */
  public boolean autoEnter = true;
  /** 剪贴板双向同步：默认关（手机上复制的密码也会进虚拟机） */
  public boolean clipSync;
  /** 防截屏和录屏：这台开着时，手机截图、录屏、投屏和最近任务里拍不到这个 App（只在手机这边生效，虚拟机里照常） */
  public boolean noCapture;
  /** 虚拟机要振时手机跟着振（{@link VibHub}） */
  public boolean vibrate = true;
  /** 屏幕刷新率：0 = 自动（跟随手机），其余是固定的 Hz（{@link RefreshRate}） */
  public int refresh;
  /** 图形：{@link GpuPass#STD} 兼容图形（默认）；{@link GpuPass#TURNIP} GPU 直通（实验，只在同址模式下用得上）；{@link GpuPass#ADRENO} 也是直通，用手机自带的驱动 */
  public String gpuMode = GpuPass.STD;
  /** GPU 直通时安卓界面也用 Vulkan 画（不开就是 OpenGL 经 ANGLE 转成 Vulkan） */
  public boolean gpuSkiaVk;
  /** GPU 直通时不许显卡分块画：给驱动带 sysmem。默认 false = 自动（{@link GpuPass#bootDebug}） */
  public boolean gpuTileOff;
  /** SELinux：{@link SelinuxMode#PERMISSIVE} 宽容（默认，以前的虚拟机也是）/ {@link SelinuxMode#STRICT} 严格 */
  public String selinux = SelinuxMode.PERMISSIVE;
  /** 隐私权限，默认都关：传感器 {@link DevHub#OFF} / REAL；定位 OFF / REAL / FUZZY / FIXED（lat、lng 是指定的位置） */
  public String sensors = DevHub.OFF, location = DevHub.OFF;
  /** 相机：{@link CamHub#OFF} / REAL（手机的）/ PICTURE（用图片代替，{@link CamPicture}），默认关 */
  public String camera = CamHub.OFF;
  public double lat, lng;
  /** 模糊位置的格子怎么切（第一次用时随机定），一直不变 */
  public int fuzzSeed;
  /** 手机信息：型号、序列号这些；null = 老虚拟机，没动过，开机和以前一样 */
  volatile Identity ident;
  /** Wi-Fi 的名字这些；null = 还没生成过，用的时候 {@link VmStore#wifi} 会补上。改要用 {@link VmStore#editWifi} */
  volatile WifiSet wifi;
  /** 只在内存里：导入备份时发现编号和别的一台重了，换过新的 */
  boolean renumbered;
  public long created;
  public long lastRun;
  /** 上次开机到完成用了几秒（0 = 还没开完过） */
  public int bootSec;

  /** 开着时改的、下次开机才用的，见 {@link #after} */
  final VmPending next;
  /** {@link #after} 给的那种：只能看，存不进去 */
  private boolean view;
  /** 只读的那份里内存是改过的：正在开着的那台给了多少和它无关 */
  boolean newMem;

  VmConfig(String id, File dir) {
    this.id = id;
    this.dir = dir;
    next = new VmPending(dir);
  }

  /**
   * 下次开机会用的样子：这一份加上开着时改的。只能看，存不进去。界面上写的「现在选的」、复制、备份都用它；
   * 正在开着的是什么样看这一份自己。没有要等的改动就是它自己。
   */
  VmConfig after() {
    synchronized (this) {
      if (view || next.isEmpty()) return this;
      VmConfig c;
      try {
        c = (VmConfig) clone();
      } catch (CloneNotSupportedException e) {
        throw new AssertionError(e);
      }
      c.view = true;
      for (java.util.Map.Entry<String, Object> e : next.all().entrySet()) VmPending.set(c, e.getKey(), e.getValue());
      c.newMem = next.has(VmPending.MEM);
      return c;
    }
  }

  /** 把等着的改动合进来存好，keep 里的还留着等。返回合进来的是哪几项。先存 config.json 再删，中间断了就是再合一遍 */
  synchronized java.util.Set<String> applyNext(java.util.Set<String> keep) {
    if (next.isEmpty()) return java.util.Collections.emptySet();
    java.util.Map<String, Object> m = next.take(keep);
    if (m.isEmpty()) return java.util.Collections.emptySet();
    for (java.util.Map.Entry<String, Object> e : m.entrySet()) VmPending.set(this, e.getKey(), e.getValue());
    save();
    next.store();
    return m.keySet();
  }

  java.util.Set<String> applyNext() {
    return applyNext(java.util.Collections.emptySet());
  }

  public File userdata() {
    return new File(dir, "userdata.img");
  }

  public File logs() {
    File d = new File(dir, "logs");
    d.mkdirs();
    return d;
  }

  public boolean isGsi() {
    return system.startsWith("gsi");
  }

  /** 用的是哪个导入的系统（不是 GSI 就是 null） */
  public String gsiId() {
    return system.startsWith(GSI_PREFIX) ? system.substring(GSI_PREFIX.length()) : null;
  }

  public static String gsi(String id) {
    return GSI_PREFIX + id;
  }

  public boolean hasRoot() {
    return !ROOT_NONE.equals(root);
  }

  public boolean gpuPass() {
    return !GpuPass.STD.equals(GpuPass.mode(gpuMode));
  }

  /** 直通时想用手机自带的驱动（{@link GpuAdreno}）；用不了的时候还是 Turnip */
  boolean gpuAdreno() {
    return GpuPass.ADRENO.equals(gpuMode);
  }

  public int[] resolution() {
    return VmStore.sizeOf(res);
  }

  static VmConfig load(File dir) throws IOException {
    VmConfig c = new VmConfig(dir.getName(), dir);
    byte[] b;
    try (FileInputStream in = new FileInputStream(new File(dir, "config.json"))) {
      b = new byte[(int) Math.min(1 << 20, in.getChannel().size())];
      int n = 0;
      while (n < b.length) {
        int r = in.read(b, n, b.length - n);
        if (r < 0) break;
        n += r;
      }
    }
    try {
      JSONObject o = new JSONObject(new String(b, StandardCharsets.UTF_8));
      c.name = o.optString("name", c.name);
      c.system = o.optString("system", STOCK);
      c.cpus = o.optInt("cpus", 4);
      c.memMb = o.optInt("memMb", 0);
      c.res = o.optInt("res", 0);
      c.dpi = o.optInt("dpi", 0);
      c.root = o.optString("root", ROOT_OFFICIAL);
      c.net = o.optBoolean("net", true);
      c.adbForward = o.optBoolean("adbForward", false);
      c.autoBoot = o.optBoolean("autoBoot", false);
      c.autoEnter = o.optBoolean("autoEnter", true);
      c.clipSync = o.optBoolean("clipSync", false);
      c.noCapture = o.optBoolean("noCapture", false);
      c.vibrate = o.optBoolean("vibrate", true);
      int hz = o.optInt("refresh", 0);
      c.refresh = hz >= RefreshRate.BASE && hz <= RefreshRate.MAX ? hz : 0;
      c.gpuMode = GpuPass.mode(o.optString("gpuMode", GpuPass.STD));
      c.gpuSkiaVk = o.optBoolean("gpuSkiaVk", false);
      c.gpuTileOff = o.optBoolean("gpuTileOff", false);
      c.selinux = SelinuxMode.mode(o.optString("selinux"));
      if (DevHub.REAL.equals(o.optString("sensors"))) c.sensors = DevHub.REAL;
      String cam = o.optString("camera");
      if (Arrays.asList(CamHub.REAL, CamHub.PICTURE).contains(cam)) c.camera = cam;
      String loc = o.optString("location");
      if (Arrays.asList(DevHub.REAL, DevHub.FUZZY, DevHub.FIXED).contains(loc)) c.location = loc;
      c.lat = o.optDouble("lat", 0);
      c.lng = o.optDouble("lng", 0);
      c.fuzzSeed = o.optInt("fuzzSeed", 0);
      JSONObject who = o.optJSONObject("ident");
      if (who != null) c.ident = Identity.load(who, c.id);
      JSONObject air = o.optJSONObject("wifi");
      if (air != null) c.wifi = WifiSet.load(air);
      c.created = o.optLong("created", dir.lastModified());
      c.lastRun = o.optLong("lastRun", 0);
      c.bootSec = o.optInt("bootSec", 0);
    } catch (JSONException e) {
      throw new IOException("config.json 坏了：" + e.getMessage());
    }
    c.next.load();
    return c;
  }

  public synchronized void save() {
    try {
      saveOrThrow();
    } catch (IOException ignored) {
    }
  }

  /** 写不进去要让调用方知道的地方用（恢复快照、导入备份）：/data 换了、设置没换，系统就对不上了 */
  synchronized void saveOrThrow() throws IOException {
    if (view) throw new IOException("这一份只能看");
    try {
      JSONObject o = new JSONObject();
      o.put("name", name).put("system", system).put("cpus", cpus).put("memMb", memMb).put("res", res).put("dpi", dpi)
          .put("root", root).put("net", net).put("adbForward", adbForward).put("autoBoot", autoBoot).put("autoEnter", autoEnter)
          .put("clipSync", clipSync).put("noCapture", noCapture).put("vibrate", vibrate).put("refresh", refresh).put("gpuMode", gpuMode).put("gpuSkiaVk", gpuSkiaVk).put("gpuTileOff", gpuTileOff).put("selinux", selinux)
          .put("sensors", sensors).put("camera", camera).put("location", location).put("lat", lat).put("lng", lng).put("fuzzSeed", fuzzSeed)
          .put("created", created).put("lastRun", lastRun).put("bootSec", bootSec);
      if (ident != null) o.put("ident", ident.json());
      WifiSet w = wifi;
      if (w != null) o.put("wifi", w.json());
      File tmp = new File(dir, "config.json.tmp");
      try (FileOutputStream out = new FileOutputStream(tmp)) {
        out.write(o.toString(2).getBytes(StandardCharsets.UTF_8));
        out.getFD().sync();
      }
      if (!tmp.renameTo(new File(dir, "config.json"))) {
        tmp.delete();
        throw new IOException("写不了 config.json");
      }
    } catch (JSONException e) {
      throw new IOException(e);
    }
  }
}
