package com.xycs.vmbench.rom;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 厂商系统会去读、我们的底座没有的配置文件：导入时从包里的 odm（没有就 vendor/odm）原样取出来，放在系统目录的 {@link #DIR} 里；
 * 开机时随 /rom 带进去，由 vinit（{@code give}，见 android/vinit/rom.h）只读地放到原来的路径。
 *
 * <p>只收纯配置，名单写死在 {@link #FILES}；程序、库、驱动、固件一概不收。每个文件都和包里的一字不差：不改、不拼、不补，
 * 包里没有的就没有（相机授权那份也是）。以后要加别的一组，在这里加路径（FILES、DIRS），并在 rom.h 的 rom_gives 里放行那个目录。
 */
public final class RomGive {
  /** 系统目录里的子目录，里面按原来的路径放 */
  public static final String DIR = "give";
  /** 在 initramfs 里的哪（rom.h 的 ROM_GIVE） */
  public static final String GUEST = "rom/give";
  /**
   * 现在只有相机这一组，一加的包里十几个文件、三百 KB 左右。日志里：一加相机打不开 config/oplus_camera_config，
   * 授权检查接着说「config file not exist」，初始化没做完就崩。
   * 旁边的 fwk_config.json 不拿：是相机服务读的，没有它只报一行错；有了它，扫码、微信这些应用会按真机的镜头被限制画面大小。
   * {@code *} 是这个目录里的每个普通文件，不进子目录。
   */
  static final String[] FILES = {"/odm/etc/camera/config/*"};
  /** vinit 按目录放，这几个和 rom.h 的 rom_gives 一样 */
  static final String[] DIRS = {"/odm/etc/camera"};
  /** 不拿的：PreloadCamera.json 列着要提前读进内存的厂商库，我们都没有 */
  private static final List<String> NOT = java.util.Arrays.asList("PreloadCamera.json");
  /** 一个、一共最多多大：开机时在内存里 */
  static final int ONE = 256 << 10, ALL = 1 << 20;
  private static final int COUNT = 64;
  private static final String NAME = "[A-Za-z0-9_][A-Za-z0-9._-]{0,79}";

  private RomGive() {}

  static void take(RomPackage pkg, File dir, Guard g, List<String> notes) throws IOException {
    wipe(new File(dir, DIR));
    RomTree t = new RomTree(g);
    for (String n : new String[] {"odm", "vendor"}) {
      RomPackage.Part p = pkg.parts.get(n);
      if (p != null && p.fs != null) t.mount("/" + n, p.fs);
    }
    String top = t.mounted("/odm") ? "" : t.mounted("/vendor") ? "/vendor" : null;
    if (top == null) return;
    List<String> no = new ArrayList<>();
    int sum = 0, count = 0;
    for (String f : FILES) {
      String d = f.substring(0, f.lastIndexOf('/')), last = f.substring(d.length() + 1);
      try {
        for (String n : t.list(top + d)) {
          if (!last.equals("*") && !last.equals(n) || NOT.contains(n)) continue;
          RomTree.Hit h = t.find(top + d + "/" + n);
          if (h == null || !h.node.file()) continue;
          if (!n.matches(NAME) || h.node.size > ONE || sum + h.node.size > ALL || ++count > COUNT) {
            no.add(RomReport.plain(n));
            continue;
          }
          byte[] b = h.fs.data(h.node).bytes(0, (int) h.node.size);
          File to = new File(dir, DIR + d + "/" + n);
          to.getParentFile().mkdirs();
          try (FileOutputStream o = new FileOutputStream(to)) {
            o.write(b);
          }
          sum += b.length;
        }
      } catch (IOException | RuntimeException e) {  // odm 坏了、写不下，都不耽误系统
        g.tick();
        if (!(e instanceof RomException)) wipe(new File(dir, DIR));  // 写了一半的不能留
        no.add(d + "：" + RomReport.plain("" + e.getMessage()));
      }
    }
    notes.add("厂商配置 " + count + " 个 " + sum / 1024 + " KB" + (no.isEmpty() ? "" : "，没有拿的 " + String.join("、", no)));
  }

  /** 开机时：原来的路径 → 内容。没有的（以前导入的、别家的包）是空的 */
  public static Map<String, byte[]> read(File dir) {
    Map<String, byte[]> m = new TreeMap<>();
    int sum = 0;
    for (String f : FILES) {
      String d = f.substring(0, f.lastIndexOf('/')), last = f.substring(d.length() + 1);
      File[] l = new File(dir, DIR + d).listFiles();
      if (l != null) for (File x : l) {
        String n = x.getName();
        if (!x.isFile() || !last.equals("*") && !last.equals(n) || !n.matches(NAME) || x.length() > ONE || (sum += (int) x.length()) > ALL || m.size() >= COUNT) continue;
        try {
          m.put(d + "/" + n, java.nio.file.Files.readAllBytes(x.toPath()));
        } catch (IOException ignored) {  // 少一个配置不耽误开机
        }
      }
    }
    return m;
  }

  /** 清单（rom.h）里加上 give 那一行，在 end 前面。放不下（ROM_LINES、ROM_BYTES）就不加：清单超了整台都开不了 */
  public static String into(String plan, Map<String, byte[]> files) {
    if (!plan.endsWith("\nend\n")) return plan;
    String s = plan.substring(0, plan.length() - 4);
    for (String d : DIRS) if (files.keySet().stream().anyMatch(x -> x.startsWith(d + "/"))) s += "give " + d + "\n";
    s += "end\n";
    return s.chars().filter(c -> c == '\n').count() > 256 || s.length() > 64 << 10 ? plan : s;
  }

  private static void wipe(File f) {
    File[] l = f.listFiles();
    if (l != null) for (File x : l) wipe(x);
    f.delete();
  }
}
