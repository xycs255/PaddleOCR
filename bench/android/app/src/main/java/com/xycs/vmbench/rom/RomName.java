package com.xycs.vmbench.rom;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 包里的一项是什么：只有这里看名字。里面到底是什么格式，打开时再看开头 */
final class RomName {
  enum Kind {
    PAYLOAD,
    /** super，可能分成几份 */
    SUPER,
    /** 一个分区的镜像，可能分成几份；part 不一定认得 */
    IMAGE,
    /** 固件，后缀不是 .img 的（xbl.elf、tz.mbn）。开机用不到，只是留下来 */
    FIRM,
    /** 老式卡刷包：内容、清单、每个动态分区多大 */
    DAT, LIST, OPS,
    /** 三星的：系统、运营商的那份（清数据、不清数据）、别的（基带、引导……） */
    AP, CSC, HOME_CSC, SAM,
    /** 里面还套着一层 */
    ARCHIVE,
    /** 加密的售后包 */
    LOCKED,
    /** 高通线刷包：每一份镜像写到盘上哪里 */
    RAWPROGRAM,
    /** OPLUS 线刷包：几个地区版本的 super 各用哪几份 */
    SUPERMAP,
    /** 说明里写着是刷机包的：flash_all、android-info.txt、fastboot-info.txt、super_empty.img */
    SIGN,
    NONE
  }

  final Kind kind;
  /** 分区的名字，没有 _a、_b */
  String part = "";
  /** 第几份；没分开是 -1 */
  int no = -1;
  /** 名字写着 _b */
  boolean slotB;
  /** 名字写着是 brotli：它开头没有标记，只能靠名字 */
  boolean br;
  /** ARCHIVE：名字一看就是刷机包 */
  boolean likely;

  private RomName(Kind k) {
    kind = k;
  }

  static final String PACKED = "\\.(lz4|gz|xz|zst|zstd|br|bz2)$";
  // 名字是别人给的，可以很长：正则里不放会来回试的写法
  private static final Pattern NUMBER = Pattern.compile("^([a-z0-9_-]{1,40}?)(?:\\.sparse|\\.raw)?\\.(?:img|bin|raw|ext4|erofs)[._]?(?:sparse)?(?:chunk)?[._-]?(\\d{1,4})$"),
      CHUNK = Pattern.compile("^([a-z0-9_-]{1,40}?)(?:\\.img)?[._-](?:sparse)?chunk[._-]?(\\d{1,4})(?:\\.(?:img|bin))?$"),
      MIDDLE = Pattern.compile("^(super|system|system_ext|product|vendor|odm)[._-](\\d{1,4})(?:\\.[a-z0-9_-]{1,64})?\\.(?:img|bin|raw)$"),
      PLAIN = Pattern.compile("^(.{1,100}?)(?:[._-]sparse|[._-]raw)?\\.(?:img|bin|raw|ext4|erofs)(?:\\.(?:sparse|raw|img|ext4|erofs))?$"),
      SAMSUNG = Pattern.compile("^(ap|csc|home_csc|bl|cp|userdata|cp2)_.{0,200}\\.tar(\\.md5)?$"),
      FIRMWARE = Pattern.compile("^(.{1,100})\\.(?:mbn|elf|melf|fv)$"),
      DATA = Pattern.compile("^([a-z0-9_]{1,40})\\.new\\.dat$");

  static String base(String path) {
    String s = path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1).toLowerCase(Locale.ROOT);
    return s.length() > 255 ? "" : s;
  }

  private static RomName of(Kind k, String part, int no) {
    RomName n = new RomName(k);
    n.slotB = part.endsWith("_b");
    n.part = RomPackage.bare(part);
    n.no = no;
    return n;
  }

  static RomName of(String path) {
    String b = base(path), s = b.replaceAll(PACKED, "");
    if (s.equals("payload.bin")) return new RomName(Kind.PAYLOAD);
    if (s.equals("update.app")) return likely();
    if (s.equals("dynamic_partitions_op_list")) return new RomName(Kind.OPS);
    if (b.startsWith("flash_all") || b.startsWith("flash-all") || b.equals("android-info.txt") || b.equals("fastboot-info.txt") || b.startsWith("super_empty")) return new RomName(Kind.SIGN);
    if (b.startsWith("rawprogram") && b.endsWith(".xml")) return new RomName(Kind.RAWPROGRAM);
    if (b.startsWith("super_map") && b.contains(".csv")) return new RomName(Kind.SUPERMAP);
    if (b.endsWith(".ozip") || b.endsWith(".ofp") || b.endsWith(".ops")) return new RomName(Kind.LOCKED);
    if (b.endsWith(".transfer.list")) return of(Kind.LIST, b.substring(0, b.length() - 14), -1);
    Matcher m = DATA.matcher(s);
    if (m.matches()) {
      RomName n = of(Kind.DAT, m.group(1), -1);
      n.br = b.endsWith(".br");
      return n;
    }
    m = SAMSUNG.matcher(s);
    if (m.matches()) return new RomName(m.group(1).equals("ap") ? Kind.AP : m.group(1).equals("csc") ? Kind.CSC : m.group(1).equals("home_csc") ? Kind.HOME_CSC : Kind.SAM);
    for (Pattern p : new Pattern[] {NUMBER, CHUNK, MIDDLE}) {
      m = p.matcher(s);
      if (m.matches()) return image(m.group(1), Integer.parseInt(m.group(2)), b);
    }
    m = PLAIN.matcher(s);
    if (m.matches()) return image(m.group(1), -1, b);
    m = FIRMWARE.matcher(s);
    if (m.matches()) return of(Kind.FIRM, m.group(1), -1);
    if (s.equals("super") && !s.equals(b)) return of(Kind.SUPER, "super", -1);  // super.zst
    if (b.matches(".*\\.(zip|7z|rar|tar|tgz|tbz2|txz|tzst|md5)(\\.001)?") || s.endsWith(".tar") || s.endsWith(".tar.md5")) {
      RomName n = new RomName(Kind.ARCHIVE);
      n.likely = b.startsWith("image-") || b.startsWith("update") || b.startsWith("ota") || b.contains("_ota") || b.contains("-ota") || b.contains("_images") || b.endsWith(".tgz") || b.endsWith(".tar.md5") || b.contains("fastboot") || b.contains("firmware");
      return n;
    }
    return new RomName(Kind.NONE);
  }

  private static RomName likely() {
    RomName n = new RomName(Kind.ARCHIVE);
    n.likely = true;
    return n;
  }

  private static RomName image(String stem, int no, String base) {
    RomName n = stem.matches("super([^a-z].*)?") ? of(Kind.SUPER, "super", no) : of(Kind.IMAGE, stem, no);
    n.br = base.endsWith(".br");
    return n;
  }

  /** 分区的名字要当文件名用：只许这几种字 */
  static boolean good(String part) {
    return part.matches("[a-z0-9_]{1,40}");
  }

  /** 留着不用的那些（固件……）名字里什么字都有：换成能当文件名的 */
  static String tidy(String part) {
    String s = part.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
    return s.isEmpty() ? "image" : s.length() > 40 ? s.substring(0, 40) : s;
  }

  /** 留着不用的叫什么。A/B 的另一半也留，名字带着 _b */
  static String spare(RomName n) {
    return tidy(n.slotB ? n.part + "_b" : n.part);
  }

  /** 检查、开机用得上吗：系统这一边的、vendor 和 odm（里面有挂载表和属性），还有不认识的。别的也留下，另放一处，见 {@link RomStage#MORE} */
  static boolean wanted(String part) {
    if (!good(part) || part.endsWith("_dlkm") || RomKnow.FIRMWARE.contains(part)) return false;
    return RomKnow.isFilePart(part) || !RomKnow.isOther(part);
  }
}
