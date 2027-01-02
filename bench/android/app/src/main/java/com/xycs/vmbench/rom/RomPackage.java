package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 用户选的文件里有哪些分区。看开头的内容认格式，不靠文件名；认不出来的才看扩展名，说清楚是不是加密包。
 * 里面压缩着、不能随机读的抛 {@link RomException.Kind#UNPACK}：先由 {@link RomStage} 解开，再拿解开的来查。
 */
final class RomPackage {
  static final class Part {
    final String name;
    /** 解开以后多大。稀疏镜像在包里会小很多 */
    long size;
    /** ext4、erofs、f2fs；不是文件系统或者没去看是空的 */
    String kind = "";
    /** 能读的文件系统，读不了是 null */
    RomFs fs;
    /** 整个分区的内容；没去看的是 null */
    Src src;
    /** 包里原来的样子，没去看里面的也有。导入时把开机用不到的分区留下来用它，见 {@link RomUnpack} */
    Src raw;
    /** 包里写的整个分区的 SHA-256；没写是 null */
    byte[] sha;
    /** 是装文件的分区却读不了：原因 */
    String why;
    /** 里面没有看（增量的、压缩着的），可能装着文件 */
    boolean blind;

    Part(String name, long size) {
      this.name = name;
      this.size = size;
    }
  }

  /** 给人看的格式名 */
  String format = "";
  /** 清单写着只更新一部分分区：没更新的不在包里 */
  boolean partial;
  /** 是 OTA 包（payload.bin） */
  boolean ota;
  /** OTA 包清单的 SHA-256：认是不是同一个包。别的格式是空的 */
  String id = "";
  final Map<String, Part> parts = new TreeMap<>();
  /** OTA 包自己写的说明（META-INF/com/android/metadata）：机型、版本 */
  final Map<String, String> meta = new LinkedHashMap<>();

  /** 没算进分区里的镜像：固件、*_dlkm、整块盘和 super 里的别的。名字是能当文件名的。检查不看，导入时照样留下 */
  final Map<String, List<Bag.Item>> loose = new TreeMap<>();

  /** zip 里直接存着的镜像：只读了要看的几处，坏没坏要从头读一遍才知道。导入时核对，见 {@link RomUnpack} */
  final List<Bag.Item> proof = new java.util.ArrayList<>();

  /** 稀疏镜像一共还能记几段：每个分区都可以是一个稀疏镜像 */
  private int chunks = 1 << 18;
  private final Cache cache;
  private final Guard guard;
  /** 看到了什么，见 {@link RomCheck#seen} */
  private StringBuilder seen = new StringBuilder();

  private RomPackage(Cache cache, Guard guard) {
    this.cache = cache;
    this.guard = guard;
  }

  static RomPackage open(Src file, String name, Cache cache, Guard guard) throws IOException {
    return open(file, name, cache, guard, new StringBuilder());
  }

  static RomPackage open(Src file, String name, Cache cache, Guard guard, StringBuilder seen) throws IOException {
    RomPackage p = new RomPackage(cache, guard);
    p.seen = seen;
    StringBuilder h = new StringBuilder();
    for (byte b : file.upTo(0, 8)) h.append(String.format("%02x", b & 0xff));
    seen.append("文件：").append(RomReport.size(file.size())).append("，开头 ").append(h).append('\n');
    sealed(file);
    try {
      p.any(file, name, 0);
      if (p.parts.isEmpty()) throw notRom();
    } catch (RomException e) {  // 加密的包有的什么标记都没有：认不出来时，名字能说明
      if (e.kind == RomException.Kind.NOT_ROM && RomName.of(name).kind == RomName.Kind.LOCKED) throw locked();
      if (e.kind == RomException.Kind.BROKEN && name.toLowerCase(Locale.ROOT).matches(".*\\.(001|z01)")) throw RomException.unsupported("是分卷压缩包的一份，请把几个文件一起选");
      throw e;
    }
    p.finish();
    return p;
  }

  /** 用户一次选了几个文件（一个文件夹），或者 {@link RomStage} 解出来的 */
  static RomPackage open(List<RomInput> in, Cache cache, Guard guard, StringBuilder seen) throws IOException {
    Bag b = Bag.files(in, guard, null);
    if (b.items.size() == 1) return open(b.items.get(0).src, b.items.get(0).name, cache, guard, seen);
    RomPackage p = new RomPackage(cache, guard);
    p.seen = seen;
    p.bag(b, 0);
    if (p.parts.isEmpty()) throw notRom();
    p.finish();
    return p;
  }

  /** OTA 包的编号是清单的校验；别的格式没有，拿每个分区的大小和零散的几处内容算一个：导入时认是不是刚才查的那个 */
  private void finish() throws IOException {
    if (!id.isEmpty()) return;
    java.security.MessageDigest d = RomExtract.digest();
    for (Part p : parts.values()) {
      if (p.src == null || !RomKnow.isSystemPart(p.name)) continue;
      d.update((p.name + " " + p.size + "\n").getBytes(StandardCharsets.UTF_8));
      for (int i = 0; i < 16; i++) {
        guard.tick();
        d.update(p.src.upTo(p.size / 16 * i, 4096));
      }
    }
    id = RomExtract.hex(d.digest());
  }

  /** 测试用：直接给几个文件系统 */
  static RomPackage of(Map<String, RomFs> fs, Guard guard) {
    RomPackage p = new RomPackage(null, guard);
    p.format = "测试";
    for (Map.Entry<String, RomFs> e : fs.entrySet()) {
      Part x = new Part(e.getKey(), 1 << 20);
      x.fs = e.getValue();
      x.kind = e.getValue().type();
      p.parts.put(x.name, x);
    }
    return p;
  }

  static RomException notRom() {
    return new RomException(RomException.Kind.NOT_ROM, "这里面没有找到手机系统。要选完整的刷机包");
  }

  static RomException locked() {
    return new RomException(RomException.Kind.ENCRYPTED, "是加密的售后包（.ozip、.ofp、.ops），解不开。请换成官方的完整 OTA 包");
  }

  /** 内容里有加密的标记 */
  static void sealed(Src f) throws IOException {
    byte[] h = f.upTo(0, 16);
    boolean bad = h.length >= 12 && new String(h, 0, 12, StandardCharsets.ISO_8859_1).equals("OPPOENCRYPT!");
    for (int page : new int[] {0x200, 0x1000})  // .ofp / .ops 的标记在最后一页里
      if (f.size() > page && f.le32(f.size() - page + 0x10) == 0x7cef) bad = true;
    if (bad) throw locked();
  }

  private void any(Src f, String name, int depth) throws IOException {
    guard.tick();
    if (depth > 4) throw RomException.unsupported("压缩包套得太多层，请先解压");
    byte[] h = f.upTo(0, 512);
    Bag b = Bag.open(f, guard);
    if (b != null) {
      bag(b, depth);
      return;
    }
    if (PayloadBin.is(f)) {
      payload(f);
      return;
    }
    Bag.refuse(h);
    if (Unpack.kind(h) != Unpack.Kind.NONE) throw RomException.unpack();
    if (SparseSrc.is(f)) f = sparse(f);
    disk(f, name);
  }

  private SparseSrc sparse(Src... s) throws IOException {
    SparseSrc r = new SparseSrc(s, guard, chunks);
    chunks -= r.count();
    return r;
  }

  private void payload(Src f) throws IOException {
    format = "OTA 完整包（payload.bin）";
    PayloadBin p = new PayloadBin(f, cache, guard, seen);
    ota = true;
    id = p.id;
    partial = p.partial;
    if (partial) format = "OTA 包（payload.bin，没更新的分区不带）";
    int deltas = 0;
    for (PayloadBin.Part x : p.parts) if (x.delta > 0) deltas++;
    // 真的增量包 system 一定要旧版本（没变的分区也是从旧的抄）；只是别的分区这样，就只有那几个读不了
    for (PayloadBin.Part x : p.parts)
      if (x.delta > 0 && (x.name().equals("system") || deltas == p.parts.size()))
        throw incremental("（依据：" + RomReport.plain(x.name()) + " 的 " + x.all + " 段里有 " + x.delta + " 段要从旧版本里取）");
    // 清单没写哪些分区在 super 里（老一点的包）：除了认得的固件，都看一眼开头是不是文件系统
    boolean all = p.dynamic.isEmpty();
    for (PayloadBin.Part x : p.parts) {
      boolean look = p.dynamic.contains(x.name()) || RomKnow.isFilePart(x.name()) || all && !RomKnow.isOther(x.name());
      add(x.name(), x, look && x.delta == 0);
      parts.get(key(x.name())).sha = x.whole;
      // 看不了里面是不是文件系统：不是固件就当成是，不能悄悄漏掉
      if (look && x.delta > 0 && !RomKnow.FIRMWARE.contains(x.name())) blind(x.name(), "是增量的，要有旧版本才能还原");
    }
  }

  private void disk(Src f, String name) throws IOException {
    if (SuperImg.isGpt(f)) {
      Map<String, Src> g = SuperImg.gpt(f);
      Src s = g.get("super");
      if (s == null) throw notRom();
      format = "整块磁盘镜像";
      for (Map.Entry<String, Src> e : g.entrySet()) if (!e.getKey().equals("super")) loose(e.getKey(), e.getValue());
      addAll(SuperImg.parts(s, guard));
    } else if (SuperImg.is(f)) {
      format = "super 镜像";
      addAll(SuperImg.parts(f, guard));
    } else if (!RomFs.kind(f).isEmpty()) {
      format = "单个分区镜像";
      RomFs fs = RomFs.open(f, cache, guard);
      add(guess(fs, name), f, true);
    } else {
      throw notRom();
    }
  }

  /** 单个镜像是哪个分区：看根目录，看不出来再看文件名 */
  private static String guess(RomFs fs, String name) throws IOException {
    if (fs != null) for (RomFs.Ent e : fs.list(fs.rootIno())) if (e.name.equals("system") && fs.node(e.ino).dir()) return "system";
    String s = RomName.of(name).part;
    return RomKnow.isFilePart(s) ? s : "?";
  }

  private void addAll(Map<String, Src> m) throws IOException {
    for (Map.Entry<String, Src> e : active(m).entrySet()) add(e.getKey(), e.getValue(), true);
    for (Map.Entry<String, Src> e : other(m).entrySet()) loose(e.getKey(), e.getValue());
  }

  private void loose(String name, Src s) {
    if (s.size() > 0 && loose.size() < 256) loose.putIfAbsent(RomName.tidy(name), java.util.Collections.singletonList(new Bag.Item(name + ".img", s.size(), s.size(), s)));
  }

  /** A/B 的另一半里有东西的（工厂包的 system_b）。空的不算 */
  static Map<String, Src> other(Map<String, Src> m) throws IOException {
    Map<String, Src> r = new LinkedHashMap<>();
    for (Map.Entry<String, Src> e : m.entrySet()) {
      String n = e.getKey();
      if (!n.endsWith("_b") || !m.containsKey(n.substring(0, n.length() - 2) + "_a")) continue;
      boolean[] any = {!(e.getValue() instanceof Src.Pieces)};
      if (!any[0]) ((Src.Pieces) e.getValue()).each((to, from, len) -> any[0] |= len > 0);
      if (any[0]) r.put(n, e.getValue());
    }
    return r;
  }

  /** A/B：先要 _a；只有 _b 有内容时才要 _b。名字都去掉 _a、_b */
  static Map<String, Src> active(Map<String, Src> m) {
    Map<String, Src> r = new LinkedHashMap<>();
    for (Map.Entry<String, Src> e : m.entrySet()) {
      String n = e.getKey();
      if (!n.endsWith("_b") || !m.containsKey(n.substring(0, n.length() - 2) + "_a")) r.put(bare(n), e.getValue());
    }
    return r;
  }

  static String bare(String n) {
    return n.replaceAll("_[ab]$", "");
  }

  private static String key(String name) {
    return name.replaceAll("[^A-Za-z0-9_.-]", "?");
  }

  static RomException incremental(String why) {
    return new RomException(RomException.Kind.INCREMENTAL,
        "这是增量包，只装着和旧版本不同的地方，单独读不出完整的系统" + why + "。请换成「完整包」（一般有好几 GB）");
  }

  private void add(String name, Src s, boolean look) throws IOException {
    guard.tick();
    if (parts.size() >= 256) throw RomException.broken("分区太多");
    Part p = new Part(key(name), s.size());
    parts.put(p.name, p);
    p.raw = s;
    if (!look || s.size() == 0) return;
    try {
      if (SparseSrc.is(s)) p.size = (s = sparse(s)).size();
      p.src = s;
      p.kind = RomFs.kind(s);
      p.fs = RomFs.open(s, cache, guard);
      if (p.fs == null) p.why = "认不出是什么文件系统";
    } catch (RomException e) {
      if (e.stops()) throw e;
      p.why = e.getMessage();
    }
  }

  private void bag(Bag b, int depth) throws IOException {
    if (depth < 2) list(b);
    RomPick p = new RomPick(b, guard);
    meta.putAll(p.meta);
    if (p.incremental() && depth < 2) seen.append("metadata 里写着 pre-build-incremental\n");
    List<Bag.Item> use = p.use();
    if (b.apart) for (List<Bag.Item> l : p.odd.values()) {  // 旁边压缩着的固件之类，不值得为它整个解开
      if (l.size() > 0 && p.images.size() + p.supers.size() > 0 && !RomStage.holdsFiles(l.get(0), guard)) {
        use.removeAll(l);
        l.clear();
      }
    }
    for (Bag.Item i : use) if (i.src == null) throw RomException.unpack();
    List<Bag.Item> used = new java.util.ArrayList<>();
    choose(b, p, use, used, depth);
    if (p.payload == null) for (Map.Entry<String, List<Bag.Item>> e : p.rest(parts.keySet(), used).entrySet()) if (loose.size() < 1024) loose.putIfAbsent(e.getKey(), e.getValue());
  }

  /** used 里放进名字和分区对不上的那些 */
  private void choose(Bag b, RomPick p, List<Bag.Item> use, List<Bag.Item> used, int depth) throws IOException {
    if (p.nested) {
      if (p.every || use.size() > 1) throw RomException.unpack();  // 要几个一起看的，都交给那边
      any(use.get(0).src, use.get(0).name, depth + 1);
      return;
    }
    if (p.payload != null) {
      payload(p.payload.src);
      return;
    }
    if (!p.dats.isEmpty()) throw RomException.unpack();
    for (List<Bag.Item> l : p.images.values()) plain(l);
    if (!p.supers.isEmpty()) {
      Src s = joined("super", p.supers);
      disk(s, "super.img");
    }
    List<Bag.Item> only = p.supers.isEmpty() && p.images.size() == 1 ? p.images.values().iterator().next() : null;
    if (only != null && only.size() == 1) {  // 模拟器镜像、GSI：只有一个大镜像，里面可能是整块磁盘
      used.add(only.get(0));
      any(only.get(0).src, only.get(0).name, depth + 1);
      if (!parts.containsKey("system")) return;
    }
    for (Map.Entry<String, List<Bag.Item>> e : p.images.entrySet())  // 放在 super 旁边的，也是包里有的
      if (!parts.containsKey(e.getKey())) add(e.getKey(), joined(e.getKey(), e.getValue()), true);
    strangers(p, used);
    for (Bag.Item i : use) if (i.checked) proof.add(i);
    format = p.supers.isEmpty() && parts.size() == 1 ? "单个分区镜像" : p.label(b);
  }

  /** 每一份都是能直接读的镜像，不是又压了一层 */
  private static void plain(List<Bag.Item> l) throws IOException {
    for (Bag.Item i : l) if (Unpack.kind(i.src.upTo(0, 16)) != Unpack.Kind.NONE || RomName.of(i.name).br) throw RomException.unpack();
  }

  private Src joined(String part, List<Bag.Item> l) throws IOException {
    plain(l);
    Src[] s = new Src[l.size()];
    List<Integer> no = new java.util.ArrayList<>();
    boolean sparse = true;
    for (int i = 0; i < s.length; i++) {
      sparse &= SparseSrc.is(s[i] = l.get(i).src);
      if (s.length > 1) no.add(RomName.of(l.get(i).name).no);
    }
    RomPick.numbers(part, no);
    if (s.length > 1 && !sparse) throw RomException.unpack();
    return sparse ? sparse(s) : s[0];
  }

  /** 名字不认识、却装着文件的也要列出来，见 RomFacts.unknown */
  private void strangers(RomPick p, List<Bag.Item> used) throws IOException {
    int all = parts.size() + p.odd.size();
    for (Map.Entry<String, List<Bag.Item>> e : p.odd.entrySet()) {
      guard.tick();
      String n = e.getKey();
      if (e.getValue().isEmpty() || !RomName.wanted(n) || parts.containsKey(n)) continue;
      plain(e.getValue());
      if (!holdsFiles(e.getValue().get(0).src)) continue;
      Src s;
      try {
        s = joined(n, e.getValue());
      } catch (RomException x) {  // 旁边的一个不全，不耽误系统
        if (x.stops() || x.kind == RomException.Kind.UNPACK || all == 1) throw x;
        continue;
      }
      used.addAll(e.getValue());
      if (all == 1 && !RomKnow.isFilePart(n)) n = guess(RomFs.open(s, cache, guard), n);  // 只有它一个：可能是改了名字的系统
      add(n, s, true);
    }
  }

  private void blind(String name, String why) {
    Part p = parts.get(key(name));
    p.why = why;
    p.blind = true;
  }

  private void list(Bag b) {
    int n = 0, max = 40;
    seen.append(b.kind).append("：").append(b.items.size()).append(" 项：");
    for (Bag.Item i : b.items) {
      if (n++ == max) break;
      seen.append(n > 1 ? "、" : "").append(RomReport.plain(i.name.length() > 80 ? i.name.substring(0, 80) : i.name)).append(' ').append(RomReport.size(i.size))
          .append(i.locked ? "（有密码）" : i.src == null ? "（压缩）" : "");
    }
    seen.append(n > max ? "……\n" : "\n");
  }

  private boolean holdsFiles(Src s) throws IOException {
    try {
      return !RomFs.kind(SparseSrc.is(s) ? new SparseSrc(new Src[] {s}, guard) : s).isEmpty();
    } catch (RomException e) {
      if (e.stops()) throw e;
      return false;
    }
  }
}
