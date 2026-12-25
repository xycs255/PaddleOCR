package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 把各个分区按开机后的样子拼成一棵树：system 是根，别的挂在 /名字 上。跟着链接走，会跨分区 */
final class RomTree {
  static final class Hit {
    final RomFs fs;
    final RomFs.Node node;
    final long ino;
    /** 链接都走完以后的真路径 */
    final String path;

    Hit(RomFs fs, RomFs.Node node, long ino, String path) {
      this.ino = ino;
      this.fs = fs;
      this.node = node;
      this.path = path;
    }
  }

  private static final class At {
    final RomFs fs;
    final long ino;
    final String path;

    At(RomFs fs, long ino, String path) {
      this.fs = fs;
      this.ino = ino;
      this.path = path;
    }
  }

  private final Map<String, RomFs> mounts = new LinkedHashMap<>();
  /** fstab 里说挂在别处的分区：挂在哪 → 这棵树里的 /名字 */
  private final Map<String, String> aliases = new LinkedHashMap<>();
  private final Guard g;
  private String gone = "/";

  RomTree(Guard g) {
    this.g = g;
  }

  void mount(String at, RomFs fs) {
    mounts.put(at, fs);
  }

  boolean mounted(String at) {
    return mounts.containsKey(at);
  }

  /** 小米的 mi_ext 开机后挂在 /mnt/vendor/mi_ext，来源的路径都这么写 */
  void alias(String at, String to) {
    if (!mounted(at) && aliases.size() < 256) aliases.put(at, to);
  }

  /** 路径在挂到别处的分区里时，换成这棵树里的位置。只换一次，不会绕圈 */
  String moved(String p) {
    for (Map.Entry<String, String> e : aliases.entrySet())
      if (p.equals(e.getKey()) || p.startsWith(e.getKey() + "/")) return e.getValue() + p.substring(e.getKey().length());
    return p;
  }

  /** 上一次 {@link #find} 没找到，是走到哪里断的（链接已经换掉）。断在没有读到的分区里，就不能说没有 */
  String gone() {
    return gone;
  }

  /** 没有这个文件是 null；链接绕圈也当成没有 */
  Hit find(String path) throws IOException {
    g.tick();
    gone = "/";
    RomFs top = mounts.get("/");
    ArrayDeque<At> up = new ArrayDeque<>();
    At root = new At(top, top == null ? 0 : top.rootIno(), "");
    up.push(root);
    ArrayDeque<String> todo = new ArrayDeque<>();
    push(todo, moved(path));
    int links = 0;
    while (!todo.isEmpty()) {
      String c = todo.pop();
      if (c.isEmpty() || c.equals(".")) continue;
      if (c.equals("..")) {
        if (up.size() > 1) up.pop();
        continue;
      }
      At cur = up.peek();
      String p = gone = cur.path + "/" + c;
      RomFs m = mounts.get(p);
      if (m != null) {
        up.push(new At(m, m.rootIno(), p));
        continue;
      }
      long ino = -1;
      if (cur.fs != null) for (RomFs.Ent e : cur.fs.list(cur.ino)) if (e.name.equals(c)) ino = e.ino;
      if (ino < 0) return null;
      RomFs.Node n = cur.fs.node(ino);
      if (n.link()) {
        if (++links > 40) return null;
        String t = moved(cur.fs.target(n));
        if (t.startsWith("/")) {
          up.clear();
          up.push(root);
        }
        push(todo, t);
        if (todo.size() > 4096) return null;
        continue;
      }
      if (!n.dir()) return onlyDots(todo) ? new Hit(cur.fs, n, ino, p) : null;
      up.push(new At(cur.fs, ino, p));
    }
    At a = up.peek();
    return a.fs == null ? null : new Hit(a.fs, a.fs.node(a.ino), a.ino, a.path.isEmpty() ? "/" : a.path);
  }

  private static boolean onlyDots(ArrayDeque<String> t) {
    for (String s : t) if (!s.isEmpty() && !s.equals(".")) return false;
    return true;
  }

  private static void push(ArrayDeque<String> todo, String path) {
    String[] s = path.split("/");
    for (int i = s.length - 1; i >= 0; i--) todo.push(s[i]);
  }

  /** 目录里的名字，排好序；不是目录、没有这个目录都是空的 */
  List<String> list(String dir) throws IOException {
    List<String> l = new ArrayList<>();
    Hit h = find(dir);
    if (h == null || !h.node.dir()) return l;
    for (RomFs.Ent e : h.fs.list(h.ino)) l.add(e.name);
    Collections.sort(l);
    return l;
  }

  Src open(String path) throws IOException {
    Hit h = find(path);
    return h == null || !h.node.file() ? null : h.fs.data(h.node);
  }

  /** 小文件整个读进来。没有是 null，太大就抛异常 */
  byte[] read(String path, int max) throws IOException {
    Src s = open(path);
    if (s == null) return null;
    if (s.size() > max) throw RomException.big(path + " 太大");
    return s.bytes(0, (int) s.size());
  }

  String text(String path) throws IOException {
    byte[] b = read(path, 4 << 20);
    return b == null ? null : new String(b, StandardCharsets.UTF_8);
  }
}
