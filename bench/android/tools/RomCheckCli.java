package com.xycs.vmbench.rom;

import java.io.File;
import java.util.List;

/**
 * 电脑上的「ROM 检查」：和 App 里跑的是同一份代码。用 tools/romcheck.sh 编译和运行。
 *
 * <p>romcheck.sh 包.zip          检查，输出和 App 里「复制」的一样
 * <p>romcheck.sh -v 包.zip       每一条的依据全写出来
 * <p>romcheck.sh -l 包.zip 路径   列目录（分析用）
 * <p>romcheck.sh -c 包.zip 路径   把一个文件写到标准输出（分析用）
 */
public final class RomCheckCli {
  public static void main(String[] a) throws Exception {
    int i = 0;
    String mode = "";
    if (a.length > 0 && a[0].startsWith("-")) mode = a[i++];
    if (i >= a.length) {
      System.err.println("用法：romcheck.sh [-v | -l | -c] 包 [包里的路径]");
      System.exit(2);
    }
    File f = new File(a[i++]);
    try {
      if (mode.equals("-l") || mode.equals("-c")) {
        look(f, mode, i < a.length ? a[i] : "/");
        return;
      }
      RomCheck c = new RomCheck();
      RomReport r = c.run(f, (w, p) -> System.err.println(p + "% " + w));
      if (mode.equals("-v")) all(r);
      else System.out.print(r.toText());
      System.err.println("用时 " + r.tookMs + " 毫秒，缓存最多 " + (c.cache.peak() >> 20) + " MB");
      System.exit(r.result == RomReport.Result.GREEN ? 0 : r.result == RomReport.Result.YELLOW ? 3 : r.result == RomReport.Result.RED ? 4 : 5);
    } catch (RomException e) {
      System.err.println(e.kind + "：" + e.getMessage());
      System.exit(1);
    }
  }

  private static void all(RomReport r) {
    System.out.println(r.result + " " + r.headline + "\n" + r.system + "\n" + r.model + "\n" + r.android + "\n" + r.format);
    for (RomReport.Part p : r.parts) System.out.println("分区 " + p.name + " " + p.fs + " " + p.size + (p.used ? " 要用" : ""));
    for (RomReport.Item i : r.items) {
      System.out.println("[" + i.id + "] " + i.group.label + " / " + i.title + " = " + i.state.label + "：" + i.text);
      for (String e : i.evidence) System.out.println("    " + e);
    }
  }

  private static void look(File f, String mode, String path) throws Exception {
    Guard g = new Guard(RomCheck.LIMIT_MS);
    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
      RomPackage p = RomPackage.open(Src.file(in.getChannel(), g), f.getName(), new Cache(RomCheck.CACHE), g);
      RomTree t = new RomTree(g);
      for (RomPackage.Part x : p.parts.values()) if (x.fs != null) t.mount(x.name.equals("system") || p.parts.size() == 1 ? "/" : "/" + x.name, x.fs);
      if (mode.equals("-c")) {
        Src s = t.open(path);
        if (s == null) throw new RomException(RomException.Kind.BROKEN, "没有这个文件");
        try (java.io.InputStream s2 = s.stream()) {
          byte[] b = new byte[1 << 16];
          for (int n; (n = s2.read(b)) > 0; ) System.out.write(b, 0, n);
        }
        System.out.flush();
        return;
      }
      String base = path.endsWith("/") ? path : path + "/";
      List<String> l = t.list(path);
      for (String n : l) {
        RomTree.Hit h = t.find(base + n);
        System.out.println(h == null ? "断的链接 " + n : Integer.toOctalString(h.node.mode) + " " + h.node.size + " " + n + " " + label(h));
      }
    }
  }

  private static String label(RomTree.Hit h) throws Exception {
    try {
      return h.fs.label(h.node);
    } catch (RomException e) {
      if (e.stops()) throw e;
      return "（标签：" + e.getMessage() + "）";
    }
  }
}
