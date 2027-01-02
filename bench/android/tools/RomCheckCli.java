package com.xycs.vmbench.rom;

import java.io.File;
import java.util.List;

/**
 * 电脑上的「ROM 检查」：和 App 里跑的是同一份代码。用 tools/romcheck.sh 编译和运行。
 *
 * <p>romcheck.sh 包.zip          检查，输出和 App 里「复制」的一样
 * <p>romcheck.sh -v 包.zip       每一条的依据全写出来
 * <p>romcheck.sh -u 目录 包……     先整个解到这个空目录里再检查（压缩着的包用）；可以给几个文件
 * <p>romcheck.sh -l 包.zip 路径   列目录（分析用）
 * <p>romcheck.sh -c 包.zip 路径   把一个文件写到标准输出（分析用）
 * <p>romcheck.sh -b vendor.img  列出我们的底座里有哪些文件，写成 RomBase.java 的样子。换底座时重跑一遍，先存到别处再盖掉原来的
 * <p>romcheck.sh -p ROM文件      照导入时记下的事实拼开机清单，四种开关都拼，后面列出每一处为什么改（改了规则以后对照用）
 */
public final class RomCheckCli {
  public static void main(String[] a) throws Exception {
    int i = 0;
    String mode = "";
    if (a.length > 0 && a[0].startsWith("-")) mode = a[i++];
    if (i >= a.length) {
      System.err.println("用法：romcheck.sh [-v | -u 目录 | -l | -c | -b | -p] 包 [包里的路径]");
      System.exit(2);
    }
    File f = new File(a[i++]);
    try {
      if (mode.equals("-b")) {
        base(f);
        return;
      }
      if (mode.equals("-p")) {
        plans(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"));
        return;
      }
      if (mode.equals("-l") || mode.equals("-c")) {
        look(f, mode, i < a.length ? a[i] : "/");
        return;
      }
      if (mode.equals("-u")) {
        unpack(f, java.util.Arrays.asList(a).subList(i, a.length));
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

  /** 和 App 里一样：认格式、整个解开、再查一遍解出来的 */
  private static void unpack(File dir, List<String> files) throws Exception {
    if (files.isEmpty() || !dir.isDirectory() || dir.list().length > 0) {
      System.err.println("用法：romcheck.sh -u 空目录 包……");
      System.exit(2);
    }
    List<RomInput> in = new java.util.ArrayList<>(), got = new java.util.ArrayList<>();
    for (String s : files) in.add(new RomInput(new File(s).getName(), new java.io.FileInputStream(s).getChannel()));
    int[] last = {-1};
    RomStage st = new RomStage(dir, 4, null, n -> {
      if (dir.getUsableSpace() - n < 1L << 30) throw new java.io.IOException("空间不够");
    }, (what, done, all) -> {
      int p = (int) (done * 100 / Math.max(1, all));
      synchronized (last) {
        if (p > last[0]) System.err.println((last[0] = p) + "% " + what);
      }
    });
    long t = System.nanoTime();
    for (File f : st.run(in)) {
      System.err.println(f.getName() + " " + f.length());
      got.add(new RomInput(f.getName(), new java.io.FileInputStream(f).getChannel()));
    }
    System.err.println("解开用了 " + (System.nanoTime() - t) / 1000000000 + " 秒");
    System.out.print(new RomCheck().run(got, st, null).toText());
  }

  private static void all(RomReport r) {
    System.out.println(r.result + " " + r.headline + "\n" + r.system + "\n" + r.model + "\n" + r.android + "\n" + r.format);
    for (RomReport.Part p : r.parts) System.out.println("分区 " + p.name + " " + p.fs + " " + p.size + (p.used ? " 要用" : ""));
    for (RomReport.Item i : r.items) {
      System.out.println("[" + i.id + "] " + i.group.label + " / " + i.title + " = " + i.state.label + "：" + i.text);
      for (String e : i.evidence) System.out.println("    " + e);
    }
  }

  private static void plans(String text) {
    RomSlot s = RomSlot.parse(text);
    if (s == null) throw new IllegalArgumentException("不是 ROM 文件");
    for (int k = 0; k < 4; k++) System.out.print("# 减负 " + (k & 1) + "，同时收广播减半 " + (k >> 1) + "\n" + s.plan((k & 1) != 0, k > 1));
    for (RomFix x : s.fixes(true, true)) System.out.println(x);
  }

  // ---- 底座的文件清单 ----

  private static void base(File f) throws Exception {
    Guard g = new Guard(RomCheck.LIMIT_MS);
    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
      RomPackage p = RomPackage.open(Src.file(in.getChannel(), g), f.getName(), new Cache(RomCheck.CACHE), g);
      RomTree t = new RomTree(g);
      t.mount("/", p.parts.values().iterator().next().fs);
      StringBuilder files = new StringBuilder(), props = new StringBuilder();
      walk(t, "", files);
      java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
      RomText.props(t.text("/build.prop"), m, "", null);
      for (String k : new java.util.TreeSet<>(m.keySet())) props.append(' ').append(k);
      System.out.print("package com.xycs.vmbench.rom;\n\n/**\n * 我们的安卓 14 底座（vendor.img）里有哪些文件，它的 build.prop 写了哪些属性。只有名字，怎么用见 {@link RomProps}。\n"
          + " * 这个文件是生成的，不要手改。换底座时重新生成：tools/romcheck.sh -b vendor.img > 别处，再盖过来（直接写到这里会先把它清空，编不过）\n */\nfinal class RomBase {\n  private RomBase() {}\n\n"
          + "  /** 底座的 vendor/build.prop 自己写了的：system、system_ext 里的同名属性盖不过它 */\n  static final String PROPS = \"\"" + wrap(props.toString()) + ";\n\n"
          + "  /** 「目录: 名字 名字…」，目录从 /vendor 算起 */\n  static final String FILES = \"\"" + wrap(files.toString()) + ";\n}\n");
    }
  }

  private static void walk(RomTree t, String dir, StringBuilder to) throws Exception {
    List<String> l = new java.util.ArrayList<>(t.list(dir.isEmpty() ? "/" : dir)), sub = new java.util.ArrayList<>();
    l.remove("lost+found");
    java.util.Collections.sort(l);
    if (l.isEmpty()) return;
    to.append(' ').append(dir).append(':');
    for (String n : l) {
      if (!n.matches("[\\x21-\\x7e&&[^:\"\\\\]]+")) throw new IllegalArgumentException(n);
      to.append(' ').append(n);
      RomTree.Hit h = t.find(dir + "/" + n);
      if (h != null && h.node.dir() && h.path.equals(dir + "/" + n)) sub.add(dir + "/" + n);
    }
    for (String s : sub) walk(t, s, to);
  }

  private static String wrap(String s) {
    StringBuilder b = new StringBuilder(), l = new StringBuilder();
    for (String w : s.trim().split(" ")) {
      if (l.length() + w.length() > 120) {
        b.append("\n      + \"").append(l).append('"');
        l.setLength(0);
      }
      l.append(w).append(' ');
    }
    return b.append("\n      + \"").append(l).append('"').toString();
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
