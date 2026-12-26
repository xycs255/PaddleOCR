package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** 用户选的那个文件里有哪些分区。看开头的内容认格式，不靠文件名（加密包例外：开头没有标记的只能看扩展名） */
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
    String low = name.toLowerCase(Locale.ROOT);
    encrypted(file, low);
    p.any(file, low, 0);
    if (p.parts.isEmpty()) throw notRom();
    return p;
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

  private static RomException notRom() {
    return new RomException(RomException.Kind.NOT_ROM, "这里面没有找到手机系统。要选官方的完整刷机包（里面有 payload.bin 或 super.img）");
  }

  private static void encrypted(Src f, String low) throws IOException {
    boolean bad = low.endsWith(".ozip") || low.endsWith(".ofp") || low.endsWith(".ops");
    byte[] h = f.upTo(0, 16);
    if (h.length >= 12 && new String(h, 0, 12, StandardCharsets.ISO_8859_1).equals("OPPOENCRYPT!")) bad = true;
    for (int page : new int[] {0x200, 0x1000})  // .ofp / .ops 的标记在最后一页里
      if (f.size() > page && f.le32(f.size() - page + 0x10) == 0x7cef) bad = true;
    if (bad) throw new RomException(RomException.Kind.ENCRYPTED, "这是加密的刷机包（.ozip / .ofp / .ops），App 不解密。请换成官方的完整 OTA 包");
  }

  private static boolean starts(byte[] h, int... v) {
    if (h.length < v.length) return false;
    for (int i = 0; i < v.length; i++) if ((h[i] & 0xff) != v[i]) return false;
    return true;
  }

  private void any(Src f, String low, int depth) throws IOException {
    guard.tick();
    byte[] h = f.upTo(0, 512);
    if (starts(h, 'P', 'K', 3, 4) || starts(h, 'P', 'K', 5, 6)) {
      zip(new RomZip(f, guard), depth);
      return;
    }
    if (PayloadBin.is(f)) {
      payload(f);
      return;
    }
    if (starts(h, 0x1f, 0x8b) || starts(h, 0xfd, '7', 'z', 'X', 'Z') || starts(h, '7', 'z', 0xbc, 0xaf) || starts(h, 'R', 'a', 'r', '!')
        || starts(h, 0x04, 0x22, 0x4d, 0x18) || starts(h, 0x02, 0x21, 0x4c, 0x18) || starts(h, 0x28, 0xb5, 0x2f, 0xfd) || starts(h, 'B', 'Z', 'h'))
      throw RomException.unsupported("外面还包着一层压缩，不能随机读。请先解压，再选里面的 .zip、payload.bin 或 super.img");
    if (h.length >= 263 && new String(h, 257, 5, StandardCharsets.ISO_8859_1).equals("ustar")) {
      if (low.endsWith(".md5") || low.matches("(ap|bl|cp|csc|home_csc)_.*"))
        throw RomException.unsupported("这是三星的刷机包（.tar.md5），现在还不支持");
      throw RomException.unsupported("这是 tar 包，现在不支持。请先解压，再选里面的 payload.bin 或 super.img");
    }
    if (SparseSrc.is(f)) f = sparse(f);
    disk(f, low);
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

  private void disk(Src f, String low) throws IOException {
    if (SuperImg.isGpt(f)) {
      Map<String, Src> g = SuperImg.gpt(f);
      Src s = g.get("super");
      if (s == null) throw notRom();
      format = "整块磁盘镜像";
      addAll(SuperImg.parts(s, guard));
    } else if (SuperImg.is(f)) {
      format = "super 镜像";
      addAll(SuperImg.parts(f, guard));
    } else if (!RomFs.kind(f).isEmpty()) {
      format = "单个分区镜像";
      RomFs fs = RomFs.open(f, cache, guard);
      add(guess(fs, low), f, true);
    } else {
      throw notRom();
    }
  }

  /** 单个镜像是哪个分区：看根目录，看不出来再看文件名 */
  private static String guess(RomFs fs, String low) throws IOException {
    if (fs != null) for (RomFs.Ent e : fs.list(fs.rootIno())) if (e.name.equals("system") && fs.node(e.ino).dir()) return "system";
    String s = low.substring(low.lastIndexOf('/') + 1).replaceAll("\\.(img|raw|bin).*$", "");
    return RomKnow.isFilePart(bare(s)) ? bare(s) : "?";
  }

  private void addAll(Map<String, Src> m) throws IOException {
    for (Map.Entry<String, Src> e : m.entrySet()) {
      String n = e.getKey();
      // A/B：先要 _a；只有 _b 有内容时才要 _b
      if (n.endsWith("_b") && m.containsKey(n.substring(0, n.length() - 2) + "_a")) continue;
      add(bare(n), e.getValue(), true);
    }
  }

  static String bare(String n) {
    return n.replaceAll("_[ab]$", "");
  }

  private static String key(String name) {
    return name.replaceAll("[^A-Za-z0-9_.-]", "?");
  }

  private static RomException incremental(String why) {
    return new RomException(RomException.Kind.INCREMENTAL,
        "这是增量包，只装着和旧版本不同的地方，单独读不出完整的系统" + why + "。请换成「完整包」（一般有好几 GB）");
  }

  private void add(String name, Src s, boolean look) throws IOException {
    guard.tick();
    if (parts.size() >= 256) throw RomException.broken("分区太多");
    Part p = new Part(key(name), s.size());
    parts.put(p.name, p);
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

  private void zip(RomZip z, int depth) throws IOException {
    List<RomZip.Entry> supers = new ArrayList<>(), images = new ArrayList<>(), small = new ArrayList<>(), inner = new ArrayList<>();
    RomZip.Entry pay = null;
    if (depth < 2) list(z);
    boolean old = false, enc = false, sam = false;
    int seen = 0;
    for (RomZip.Entry e : z.entries.values()) {
      if ((seen++ & 255) == 0) guard.tick();
      String b = e.name.substring(e.name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
      if (b.equals("payload.bin")) pay = e;
      else if (b.matches("super(?!_empty).*(\\.img|chunk).*") && !b.matches(".*\\.(lz4|gz|xz|zst|br|txt|md5|sha.*)")) supers.add(e);
      else if (b.endsWith(".img") && RomKnow.isFilePart(bare(b.substring(0, b.length() - 4)))) images.add(e);
      else if (b.endsWith(".img") && e.size > 256 << 20) images.add(e);
      else if (b.endsWith(".img")) small.add(e);
      // 不用带好几个 .* 的正则：名字很长时要走很久
      else if (b.endsWith(".zip") && (b.startsWith("image-") || b.startsWith("update") || b.contains("_ota") || b.contains("-ota"))) inner.add(e);
      old |= b.matches("system\\.(new\\.dat.*|transfer\\.list)");
      enc |= e.encrypted || b.endsWith(".ozip") || b.endsWith(".ofp");
      sam |= b.endsWith(".tar.md5");
      if (e.name.equals("META-INF/com/android/metadata")) metadata(new String(z.small(e, 1 << 16), StandardCharsets.UTF_8));
    }
    if (meta.containsKey("pre-build-incremental") && depth < 2) this.seen.append("metadata 里写着 pre-build-incremental\n");
    if (pay != null) {
      payload(z.src(pay));
      return;
    }
    if (enc) throw new RomException(RomException.Kind.ENCRYPTED, "包里的内容是加密的，App 不解密。请换成官方的完整 OTA 包");
    if (sam) throw RomException.unsupported("这是三星的刷机包（.tar.md5），现在还不支持");
    if (!supers.isEmpty()) {
      Src[] s = new Src[supers.size()];
      boolean sparse = true;
      for (int i = 0; i < s.length; i++) sparse &= SparseSrc.is(s[i] = z.src(supers.get(i)));
      if (s.length > 1 && !sparse) throw RomException.unsupported("super 拆成了几份，拆法不认识");
      disk(sparse ? sparse(s) : s[0], "super.img");
      for (RomZip.Entry e : images) {  // 放在 super 旁边的，也是包里有的
        String b = e.name.substring(e.name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT), n = bare(b.substring(0, b.length() - 4));
        if (parts.containsKey(key(n)) || !RomKnow.isFilePart(n)) continue;
        add(n, e.stored() ? z.src(e) : Src.of(new byte[0]), e.stored());
        if (e.stored()) continue;
        blind(n, "在 zip 里是压缩过的，没有看");
        parts.get(key(n)).size = e.size;
      }
      format = "刷机包（super.img" + (s.length > 1 ? "，分 " + s.length + " 份" : "") + "）";
      return;
    }
    if (old && meta.containsKey("pre-build-incremental")) throw incremental("");
    if (old) throw RomException.unsupported("这是老式的分区包（system.new.dat），现在还不支持");
    if (images.isEmpty()) {
      if (inner.size() == 1 && depth == 0) {
        any(z.src(inner.get(0)), "", depth + 1);
        return;
      }
      if (meta.containsKey("pre-build-incremental")) throw incremental("");
      throw notRom();
    }
    if (images.size() == 1) {  // 模拟器镜像、GSI：只有一个大镜像
      RomZip.Entry e = images.get(0);
      any(z.src(e), e.name.toLowerCase(Locale.ROOT), depth + 1);
      if (parts.containsKey("system")) strangers(z, small);
      return;
    }
    for (RomZip.Entry e : images) if (!e.stored())
      throw RomException.unsupported("这个包里的分区镜像是压缩着放的，不能直接查。请换成官方的 OTA 完整包（里面有 payload.bin）");
    format = "刷机包（一个分区一个镜像）";
    for (RomZip.Entry e : images) {
      String b = e.name.substring(e.name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
      add(bare(b.substring(0, b.length() - 4)), z.src(e), true);
    }
    strangers(z, small);
  }

  /** 名字不认识、却装着文件的也要列出来，见 RomFacts.unknown */
  private void strangers(RomZip z, List<RomZip.Entry> small) throws IOException {
    for (RomZip.Entry e : small) {
      guard.tick();
      String b = e.name.substring(e.name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT), n = bare(b.substring(0, b.length() - 4));
      if (RomKnow.isOther(n) || RomKnow.FIRMWARE.contains(n) || parts.containsKey(key(n))) continue;
      if (e.stored()) {
        if (holdsFiles(z.src(e))) add(n, z.src(e), true);
        continue;
      }
      byte[] h = new byte[(int) Math.min(e.size, 8192)];  // 压缩着的只能看开头
      try (java.io.InputStream s = z.stream(e)) {
        for (int k = 0, r; k < h.length && (r = s.read(h, k, h.length - k)) > 0; ) k += r;
      } catch (java.util.zip.ZipException x) {
        throw RomException.broken("zip 里的「" + e.name + "」");
      }
      Src s = Src.of(h);
      if (!SparseSrc.is(s) && RomFs.kind(s).isEmpty()) continue;
      add(n, s, false);
      parts.get(key(n)).size = e.size;
      blind(n, "在 zip 里是压缩过的，没有看");
    }
  }

  private void blind(String name, String why) {
    Part p = parts.get(key(name));
    p.why = why;
    p.blind = true;
  }

  private void list(RomZip z) {
    int n = 0, max = 40;
    seen.append("zip：").append(z.entries.size()).append(" 项：");
    for (RomZip.Entry e : z.entries.values()) {
      if (n++ == max) break;
      seen.append(n > 1 ? "、" : "").append(RomReport.plain(e.name.length() > 80 ? e.name.substring(0, 80) : e.name)).append(' ').append(RomReport.size(e.size))
          .append(e.stored() ? "" : e.encrypted ? "（有密码）" : "（压缩 " + e.method + "）");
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

  private void metadata(String s) {
    for (String l : s.split("\n")) {
      int i = l.indexOf('=');
      if (i > 0 && meta.size() < 200) meta.put(l.substring(0, i).trim(), l.substring(i + 1).trim());
    }
  }
}
