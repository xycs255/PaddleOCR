package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一堆文件里哪些要用。先后：payload.bin，super，一个分区一个镜像（连老式的 .new.dat），都没有再看里面套着的包。
 * 能直接查的（{@link RomPackage}）和要先解开的（{@link RomStage}）用的是同一份，认出来的不会不一样。
 */
final class RomPick {
  Bag.Item payload;
  /** super 的每一份，按编号排好 */
  List<Bag.Item> supers = new ArrayList<>();
  /** 分区 → 每一份。认得的名字；不认识的在 odd */
  final Map<String, List<Bag.Item>> images = new TreeMap<>(), odd = new TreeMap<>();
  final Map<String, Bag.Item> dats = new TreeMap<>(), lists = new TreeMap<>();
  Bag.Item ops;
  /** 里面还套着的包，像刷机包的排前面 */
  final List<Bag.Item> inner = new ArrayList<>();
  /** 三星的几个包 */
  final List<Bag.Item> ap = new ArrayList<>(), csc = new ArrayList<>(), sam = new ArrayList<>();
  boolean locked, secret;
  final Map<String, String> meta = new LinkedHashMap<>();
  private final List<Bag.Item> programs = new ArrayList<>();
  private Bag.Item map;
  private final List<Bag.Item> all;

  /** 名字认不出、又小于这么多的压缩包不往里看：多半是 Magisk、谷歌套件之类 */
  static final long INNER_MIN = 32L << 20;
  private static final int MAX_TEXT = 8 << 20;

  RomPick(Bag b, Guard g) throws IOException {
    all = b.items;
    Map<String, Boolean> fromB = new java.util.HashMap<>();
    List<Bag.Item> home = new ArrayList<>(), maybe = new ArrayList<>();
    Map<Bag.Item, Integer> at = new java.util.IdentityHashMap<>();
    int n = 0;
    for (Bag.Item i : b.items) {
      if ((n++ & 255) == 0) g.tick();
      secret |= i.locked;
      RomName x = RomName.of(i.name);
      at.put(i, x.no);
      switch (x.kind) {
        case PAYLOAD:
          if (payload == null) payload = i;
          break;
        case SUPER:
          supers.add(i);
          break;
        case IMAGE:
          if (i.size == 0) break;
          put(RomKnow.isFilePart(x.part) ? images : odd, x, i, fromB);
          break;
        case DAT:
          if (RomName.good(x.part)) dats.put(x.part, i);
          break;
        case LIST:
          lists.put(x.part, i);
          break;
        case OPS:
          ops = i;
          break;
        case AP:
          ap.add(i);
          break;
        case CSC:
          csc.add(i);
          break;
        case HOME_CSC:
          home.add(i);
          break;
        case SAM:
          sam.add(i);
          break;
        case ARCHIVE:
          if (x.likely) inner.add(i);
          else maybe.add(i);
          break;
        case LOCKED:
          locked = true;
          break;
        case RAWPROGRAM:
          if (programs.size() < 32) programs.add(i);
          break;
        case SUPERMAP:
          map = i;
          break;
        default:
      }
      if (b.apart && !i.locked && i.name.equals("META-INF/com/android/metadata")) meta(text(i, 1 << 16), meta);
    }
    if (csc.isEmpty()) csc.addAll(home);  // 两份内容一样，差在刷完清不清数据
    sam.addAll(csc);
    for (Bag.Item i : maybe) if (i.size < 0 || i.size >= INNER_MIN || maybe.size() == 1 && inner.isEmpty()) inner.add(i);
    for (List<Bag.Item> l : images.values()) sort(l, at);
    for (List<Bag.Item> l : odd.values()) sort(l, at);
    sort(supers, at);
    if (b.apart) supers = variant(supers, at);
  }

  private static void put(Map<String, List<Bag.Item>> to, RomName x, Bag.Item i, Map<String, Boolean> fromB) {
    List<Bag.Item> l = to.get(x.part);
    if (l != null && fromB.get(x.part) != x.slotB) {  // A、B 两份都有：要 A
      if (x.slotB) return;
      l = null;
    }
    if (l == null) to.put(x.part, l = new ArrayList<>());
    else if (x.no < 0) return;  // 同名的（images/、backup/ 里各一份）：要先看到的
    fromB.put(x.part, x.slotB);
    l.add(i);
  }

  /** 有编号的按编号；同时有不带编号的整份，就只要整份 */
  private static void sort(List<Bag.Item> l, Map<Bag.Item, Integer> at) {
    if (l.size() < 2) return;
    java.util.Collections.sort(l, (a, b) -> Integer.compare(at.get(a), at.get(b)));
    if (at.get(l.get(0)) < 0) l.subList(1, l.size()).clear();
  }

  /** OPLUS 线刷包：同一个编号有几个地区的版本，配法写在 super_map.csv 里。用第一行配得齐的；没有表就用先看到的 */
  private List<Bag.Item> variant(List<Bag.Item> l, Map<Bag.Item, Integer> at) throws IOException {
    Map<Integer, List<Bag.Item>> by = new TreeMap<>();
    for (Bag.Item i : l) by.computeIfAbsent(at.get(i), k -> new ArrayList<>()).add(i);
    if (by.size() == l.size()) return l;
    List<Bag.Item> r = new ArrayList<>();
    if (map != null) for (String line : text(map, MAX_TEXT).split("\n")) {
      r.clear();
      String s = line.toLowerCase(java.util.Locale.ROOT);
      for (List<Bag.Item> x : by.values()) {
        Bag.Item hit = null;
        for (Bag.Item i : x) if (hit == null && s.contains(RomName.base(i.name))) hit = i;
        if (hit != null) r.add(hit);
      }
      if (r.size() == by.size()) return r;
    }
    r.clear();
    for (List<Bag.Item> x : by.values()) r.add(x.get(0));
    return r;
  }

  /** 小的说明文件 */
  static String text(Bag.Item i, int max) throws IOException {
    if (i.size > max) throw RomException.big("「" + i.name + "」太大");
    try (InputStream in = i.open()) {
      return text(in, max, i.name);
    }
  }

  static String text(InputStream in, int max, String name) throws IOException {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    byte[] b = new byte[1 << 14];
    for (int n; (n = in.read(b)) >= 0; o.write(b, 0, n)) if (o.size() + n > max) throw RomException.big("「" + name + "」太大");
    return new String(o.toByteArray(), StandardCharsets.UTF_8);
  }

  static void meta(String s, Map<String, String> to) {
    for (String l : s.split("\n")) {
      int i = l.indexOf('=');
      if (i > 0 && to.size() < 200) to.put(l.substring(0, i).trim(), l.substring(i + 1).trim());
    }
  }

  boolean incremental() {
    return meta.containsKey("pre-build-incremental");
  }

  /** 有单独的镜像可用。有 super 的时候它们只是补充 */
  boolean loose() {
    return images.containsKey("system") || dats.containsKey("system") || dats.size() + images.size() > 1;
  }

  /** use 给的是里面套着的包，不是镜像 */
  boolean nested;
  /** 套着的几个都要（三星的系统和运营商两份）；不然有一个成了就行 */
  boolean every;

  /** 系统已经有了，这是旁边的另一份（三星的运营商那份）：名字不认识的小镜像也要看 */
  boolean beside;

  /** 要用哪几个；没有能用的就说清楚是什么包 */
  List<Bag.Item> use() throws IOException {
    if (secret) throw new RomException(RomException.Kind.ENCRYPTED, "压缩包有密码，请先解压");
    List<Bag.Item> r = new ArrayList<>();
    if (payload != null) {
      r.add(payload);
      return r;
    }
    // 这一行写着不一定真是：镜像是全的就照样用
    if (incremental() && supers.isEmpty() && (!dats.isEmpty() || !loose() && inner.isEmpty() && images.isEmpty())) throw RomPackage.incremental("");
    if (!supers.isEmpty() || loose() || ap.isEmpty() && sam.isEmpty() && inner.isEmpty() && !images.isEmpty() || inner.isEmpty() && (big(odd) || beside && !odd.isEmpty())) {
      r.addAll(supers);
      for (List<Bag.Item> l : images.values()) r.addAll(l);
      for (Map.Entry<String, List<Bag.Item>> e : odd.entrySet()) if (RomName.wanted(e.getKey())) r.addAll(e.getValue());
      r.addAll(dats.values());
      r.addAll(lists.values());
      if (ops != null) r.add(ops);
      return r;
    }
    nested = true;
    if (!ap.isEmpty()) {
      every = true;
      r.add(ap.get(0));
      if (!csc.isEmpty()) r.add(csc.get(0));
      for (Bag.Item i : sam) if (!csc.contains(i)) r.add(i);  // BL、CP：引导和基带，只是留下来
      return r;
    }
    if (!sam.isEmpty()) throw RomException.unsupported("是三星线刷包的一部分，要选 AP 开头的那个");
    if (!inner.isEmpty()) return inner;
    if (locked) throw RomPackage.locked();
    throw RomPackage.notRom();
  }

  /**
   * 剩下的镜像：固件、*_dlkm、不认识也不装文件的。一个都不丢，开机不用它们。名字 → 每一份。
   *
   * @param names 已经用上的分区；同名的是重复的，或者 A/B 的另一半
   */
  Map<String, List<Bag.Item>> rest(java.util.Set<String> names, List<Bag.Item> used) {
    Map<String, List<Bag.Item>> r = new TreeMap<>();
    Map<String, Boolean> numbered = new java.util.HashMap<>();
    Map<Bag.Item, Integer> at = new java.util.IdentityHashMap<>();
    java.util.Set<String> a = new java.util.HashSet<>();
    for (Bag.Item i : all) {
      RomName x = RomName.of(i.name);
      if (!x.slotB && !x.part.isEmpty()) a.add(x.part);
    }
    for (Bag.Item i : all) {
      RomName x = RomName.of(i.name);
      if (x.kind != RomName.Kind.IMAGE && x.kind != RomName.Kind.FIRM || i.size == 0 || i.locked || names.contains(x.part) || x.slotB && a.contains(x.part)) continue;
      boolean mine = false;
      for (Bag.Item u : used) mine |= u == i;
      if (mine) continue;
      String n = RomName.tidy(x.part), k = n;
      boolean more = x.no >= 0 && Boolean.TRUE.equals(numbered.get(n));
      for (int c = 2; !more && r.containsKey(k); c++) k = n + "_" + c;
      if (k.equals(n)) numbered.put(n, x.no >= 0);
      at.put(i, x.no);
      r.computeIfAbsent(k, z -> new ArrayList<>()).add(i);
    }
    for (List<Bag.Item> l : r.values()) java.util.Collections.sort(l, (p, q) -> Integer.compare(at.get(p), at.get(q)));
    return r;
  }

  /** 名字不认识的大镜像：可能就是系统，打开看 */
  private static boolean big(Map<String, List<Bag.Item>> m) {
    for (Map.Entry<String, List<Bag.Item>> e : m.entrySet()) for (Bag.Item i : e.getValue()) if (i.size > 256 << 20 && RomName.wanted(e.getKey())) return true;
    return false;
  }

  /** 给人看的格式名 */
  String label(Bag b) {
    if (!ap.isEmpty() && supers.isEmpty()) return "三星线刷包" + (csc.isEmpty() ? "（AP）" : "（AP、CSC）");
    if (!supers.isEmpty()) return "刷机包（super.img" + (supers.size() > 1 ? "，分 " + supers.size() + " 份" : "") + "）";
    if (b.kind.equals("UPDATE.APP")) return "刷机包（UPDATE.APP）";
    if (!dats.isEmpty()) return "卡刷包（system.new.dat）";
    return nested ? "" : "刷机包（一个分区一个镜像）";
  }

  /** 拆成几份的，编号要从 0 或者 1 开始，一个不缺 */
  static void numbers(String what, List<Integer> l) throws IOException {
    if (l.size() < 2) return;  // 只有一份的，数字多半是版本
    List<Integer> s = new ArrayList<>(l);
    java.util.Collections.sort(s);
    int first = s.get(0) == 0 ? 0 : 1;
    for (int i = 0; i < s.size(); i++) if (s.get(i) != first + i) throw RomException.broken(what + " 缺第 " + (first + i) + " 份");
  }

  /** 看名字就知道是厂商的刷机包，不是通用系统 */
  boolean maker() {
    if (payload != null || !supers.isEmpty() || !dats.isEmpty() || lists.containsKey("system") || locked || !ap.isEmpty() || !sam.isEmpty()) return true;
    for (String n : new String[] {"product", "system_ext", "vendor", "odm"}) if (images.containsKey(n) && images.containsKey("system")) return true;
    return false;
  }

  /**
   * 高通线刷包里，不稀疏的几份不一定挨着：各写到盘上哪里看 rawprogram*.xml。返回每一份相对第一份的位置；没写、写得不全是 null。
   */
  long[] places(List<Bag.Item> l) throws IOException {
    Map<String, Long> at = new java.util.HashMap<>();
    for (Bag.Item p : programs) {
      String s = text(p, MAX_TEXT);
      for (int i = s.indexOf("<program"); i >= 0; ) {
        int e = s.indexOf('>', i);
        if (e < 0) break;
        String t = s.substring(i, Math.min(e, i + 4096)), f = attr(t, "filename"), a = attr(t, "start_sector"), z = attr(t, "SECTOR_SIZE_IN_BYTES");
        if (!f.isEmpty() && a.matches("\\d{1,12}") && z.matches("512|4096")) at.put(RomName.base(f), Long.parseLong(a) * Integer.parseInt(z));
        i = s.indexOf("<program", e);
      }
    }
    long[] r = new long[l.size()];
    for (int i = 0; i < r.length; i++) {
      Long v = at.get(RomName.base(l.get(i).name));
      if (v == null) return null;
      r[i] = v - (i == 0 ? 0 : r[0]);
    }
    long first = r.length == 0 ? 0 : r[0];
    if (r.length > 0) r[0] = 0;
    for (long v : r) if (v < 0) return null;
    return first < 0 ? null : r;
  }

  private static String attr(String t, String name) {
    int i = t.indexOf(" " + name + "=\"");
    if (i < 0) return "";
    i += name.length() + 3;
    int e = t.indexOf('"', i);
    return e < 0 ? "" : t.substring(i, e);
  }
}
