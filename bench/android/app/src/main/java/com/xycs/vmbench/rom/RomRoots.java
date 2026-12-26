package com.xycs.vmbench.rom;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 开机后，系统这一边的内容从哪些目录来。只有这一张单子，jar、开机脚本、接口清单、库、BPF、APEX、策略都按它找：
 * 各个分区自己；厂商分区里套着的 system、system_ext、product、product_overlay；fstab 里叠加和绑定的来源。
 *
 * <p>每个来源只解析一次，记的是链接走完以后的真路径，同一处只算一次，所以链接、互相叠加都不会绕圈。
 * 来源读不到的记在 {@link #missing} 里，规则靠它写「不确定」。
 */
final class RomRoots {
  /** 最多几个。小米约 20 个 */
  static final int MAX = 500;
  private static final String[] NESTED = {"system", "system_ext", "product", "product_overlay"};

  /** 目录（或文件）path，开机后出现在分区 part 的 sub 这个位置；sub 是空的就是整个分区 */
  static final class Root {
    final String path, part, sub;

    Root(String path, String part, String sub) {
      this.path = path;
      this.part = part;
      this.sub = sub;
    }

    /** 分区里的 rel 在这个来源的哪里；不归它管是 null */
    String in(String rel) {
      if (sub.isEmpty()) return path + "/" + rel;
      return rel.equals(sub) ? path : rel.startsWith(sub + "/") ? path + rel.substring(sub.length()) : null;
    }

    @Override
    public String toString() {
      return path + " → /" + part + (sub.isEmpty() ? "" : "/" + sub);
    }
  }

  final List<Root> all = new ArrayList<>();
  /** fstab 里写明盖在上面的，先看到的在上层 */
  private final List<Root> over = new ArrayList<>();
  private final List<Root> lost = new ArrayList<>();
  /** 太多了，后面的没有看 */
  private boolean full;
  private final RomTree tree;
  private final int base;
  /** 包里没有、按空的算的分区：里面没有就是没有 */
  private final Set<String> blank = new LinkedHashSet<>();

  /** parts：系统这一边除了 system 的那些分区，已经是真路径 */
  RomRoots(RomTree tree, List<String> parts) throws IOException {
    this.tree = tree;
    all.add(new Root("/system", "system", ""));
    for (String p : parts) all.add(new Root(p, last(p), ""));
    base = all.size();
    for (int i = 1; i < base; i++) {
      for (String n : NESTED) nested(all.get(i).path + "/" + n, n.equals("product_overlay") ? "product" : n);
    }
  }

  void blank(String part) {
    blank.add(part);
  }

  private void nested(String p, String part) throws IOException {
    Root r = find(new Root(p, part, ""));
    if (r != null) add(r);
  }

  private static String last(String p) {
    return p.substring(p.lastIndexOf('/') + 1);
  }

  /** 去掉多余的斜杠和点。开头没有斜杠的不是路径，返回 null */
  static String clean(String p) {
    if (!p.startsWith("/")) return null;
    List<String> l = new ArrayList<>();
    for (String s : p.split("/")) {
      if (s.isEmpty() || s.equals(".")) continue;
      if (!s.equals("..")) l.add(s);
      else if (!l.isEmpty()) l.remove(l.size() - 1);
    }
    return "/" + String.join("/", l);
  }

  /** 路径属于哪个分区、在分区里的哪里。/system/product 就是 /product */
  private static String[] split(String p) {
    if (p.startsWith("/system/system_ext/") || p.equals("/system/system_ext") || p.startsWith("/system/product/") || p.equals("/system/product"))
      p = p.substring(7);
    int i = p.indexOf('/', 1);
    return i < 0 ? new String[] {p.substring(1), ""} : new String[] {p.substring(1, i), p.substring(i + 1)};
  }

  /** 照 fstab 的先后加：后挂的盖住先挂的，一行里先写的在上层 */
  void mounts(List<RomText.Mount> l) throws IOException {
    for (RomText.Mount m : l) {
      String to = clean(m.to);
      if (!m.layers() || to == null) continue;
      to = tree.moved(to);
      List<Root> top = new ArrayList<>();
      String[] at = split(to);
      if (!to.equals("/") && !RomKnow.isSystemPart(at[0])) continue;  // 芯片那边的、别处的，不影响系统这一边
      boolean below = false;
      for (String f : m.from) {
        String s = clean(f);
        s = s == null ? f : tree.moved(s);
        List<Root> want = new ArrayList<>();
        if (to.equals("/")) for (String n : new String[] {"system", "system_ext", "product"}) want.add(new Root(s + "/" + n, n, ""));
        else want.add(new Root(s, at[0], at[1]));
        for (Root w : want) {
          Root r = find(w);
          if (r == null) continue;
          if (same(r)) {  // 原来那一层，后面的在它下面
            below = true;
            continue;
          }
          if (!below) top.add(r);
          add(r);
        }
      }
      over.addAll(0, top.subList(0, Math.min(top.size(), Math.max(0, MAX - over.size()))));
    }
  }

  /** 就是分区自己的那一处 */
  private boolean same(Root r) {
    for (int i = 0; i < base; i++) {
      Root b = all.get(i);
      if (b.part.equals(r.part) && (r.sub.isEmpty() ? b.path : b.path + "/" + r.sub).equals(r.path)) return true;
    }
    return false;
  }

  private void add(Root r) {
    for (Root x : all) if (x.part.equals(r.part) && (r.sub.isEmpty() ? x.sub.isEmpty() && x.path.equals(r.path) : r.path.equals(x.in(r.sub)))) return;
    if (all.size() < MAX) all.add(r);
    else full = true;
  }

  private void lose(Root r) {
    for (Root x : lost) if (x.toString().equals(r.toString())) return;
    if (lost.size() < MAX) lost.add(r);
    else full = true;
  }

  /** 换成真路径。没有这个来源是 null；说不准有没有的记到 lost */
  private Root find(Root r) throws IOException {
    RomTree.Hit h;
    boolean empty;
    try {
      if (!r.path.startsWith("/") || r.path.contains("$")) throw RomException.broken("来源");
      h = tree.find(r.path);
      // 根目录下空着的目录是留给别的分区挂的，里面本来有什么不知道
      empty = h != null && h.node.dir() && !known(h.path) && tree.list(h.path).isEmpty();
    } catch (IOException | RuntimeException e) {  // 坏的只影响这一处
      if (e instanceof RomException && ((RomException) e).stops()) throw e;
      lose(r);
      return null;
    }
    if (h == null) {
      if (!known(tree.gone())) lose(r);
      return null;
    }
    if (empty) {
      lose(r);
      return null;
    }
    return new Root(h.path, r.part, r.sub);
  }

  /** 在读得到的分区里：那里没有就是真的没有 */
  private boolean known(String p) {
    int i = p.indexOf('/', 1);
    String top = i < 0 ? p : p.substring(0, i);
    if (top.equals("/system") || tree.mounted(top) || blank.contains(top.substring(1))) return true;
    for (int k = 0; k < base; k++) if (all.get(k).part.equals(top.substring(1))) return true;
    return false;
  }

  /** 各个来源里的这几个目录，真路径，每处一次 */
  Set<String> dirs(String... rels) throws IOException {
    Set<String> l = new LinkedHashSet<>();
    for (Root r : all) {
      for (String rel : rels) {
        String p = r.in(rel);
        if (p == null) continue;
        RomTree.Hit h = tree.find(p);
        if (h != null && h.node.dir()) l.add(h.path);
        else if (h == null && !known(tree.gone())) lose(new Root(p, r.part, rel));
      }
    }
    return l;
  }

  /** 这几个目录里的东西：路径 → 开机后的名字。只绑了一个文件的也在里面 */
  Map<String, String> files(String... rels) throws IOException {
    Map<String, String> l = new LinkedHashMap<>();
    for (String d : dirs(rels)) {
      for (String n : tree.list(d)) l.put(d + "/" + n, n);
      if (l.size() > RomFs.MAX_ENTS) throw RomException.big("目录里的东西太多，不检查");
    }
    for (Root r : all) {
      int i = r.sub.lastIndexOf('/');
      for (String rel : rels) if (i > 0 && rel.equals(r.sub.substring(0, i)) && !l.containsKey(r.path)) l.put(r.path, r.sub.substring(i + 1));
    }
    return l;
  }

  /** 和 {@link RomTree#find} 一样，只是 fstab 里写明被别的文件盖住的，给盖在上面的那个 */
  RomTree.Hit find(String path) throws IOException {
    String[] p = split(path);
    for (Root r : over) {
      String q = r.part.equals(p[0]) && !p[1].isEmpty() ? r.in(p[1]) : null;
      RomTree.Hit h = q == null ? null : tree.find(q);
      if (h != null && !h.node.dir()) return h;
    }
    return tree.find(path);
  }

  Src open(String path) throws IOException {
    RomTree.Hit h = find(path);
    return h == null || !h.node.file() ? null : h.fs.data(h.node);
  }

  String text(String path) throws IOException {
    RomTree.Hit h = find(path);
    return h == null ? null : tree.text(h.path);
  }

  /** 会影响这几个位置、又没读到的来源。不写位置就是全部 */
  List<String> missing(String... rels) {
    List<String> l = new ArrayList<>();
    for (Root r : lost) {
      boolean hit = rels.length == 0 || r.sub.isEmpty();
      for (String x : rels) hit |= x.equals(r.sub) || x.startsWith(r.sub + "/") || r.sub.startsWith(x + "/");
      if (hit) l.add(r.toString());
    }
    if (full) l.add("来源太多，后面的没有看");
    return Collections.unmodifiableList(l);
  }
}
