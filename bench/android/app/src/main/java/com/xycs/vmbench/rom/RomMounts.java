package com.xycs.vmbench.rom;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 包里的挂载表，换成开机时能照着做的样子：my_* 挂在哪、哪些目录要叠到系统、system_ext、product 上。只抄表里写的，不猜。
 *
 * <p>一加的系统，my_* 叠到 product 的那几处由它自己的 init 叠（libfs_mgr.so 里写死的一张表，{@link #init}），来源是 /mnt/vendor/my_*，
 * 真机上就是这么进的桌面。挂载表里照样写着的只记下，不另外挂：init 看到 /product/lib64 已经挂了就整组不叠，
 * 连挂载表里没有的 /product/overlay 也没人叠了。{@link #todo} 挑出剩下的给 vinit。
 *
 * <p>一行做不到不等于整个包不能导入：芯片那边的、挂到别处的只是不挂，记在 {@link #left} 里，开机日志会说。
 * 做不到的写在 {@link #cant} 里：少了它像不像样要开机才知道，不拿它拦导入。
 */
final class RomMounts {
  /** 和 android/vinit/rom.h 的 ROM_LAYERS、rom_path()、rom_do_overlay() 里 opt 的大小一样；ROOM 里去掉了前面那几个选项 */
  private static final int LAYERS = 32, LONG = 200, ROOM = 4000, NEWROOT = 8;
  private static final Pattern PATH = Pattern.compile("(/(?!\\.\\.?(/|$))[A-Za-z0-9_.@+-]+)+");
  private static final Pattern NAME = Pattern.compile("[a-z0-9_]{1,40}");
  private static final String MY = "/my_[A-Za-z0-9_.@+-]+(/.*)?", PART = "/(product|system_ext)(/.*)?|/system/.*|" + MY;

  /** 「到哪 来源:来源…」，先写的在上层，照表里的先后 */
  final List<String> over = new ArrayList<>();
  /** 「my_x 挂在哪」，直接挂的和绑定的都算 */
  final List<String> at = new ArrayList<>();
  /** 没有照做的，写给人看 */
  final List<String> left = new ArrayList<>();
  /** 绑定的来源我们没有：「到哪：为什么」。一加的包里这种是给特别版手机留的，少了照样进桌面，所以只有标准布局写出来 */
  final List<String> holes = new ArrayList<>();
  /** 整处都做不到的：「到哪：为什么」 */
  final List<String> cant = new ArrayList<>();
  /** 系统这边另外挂着、我们没有也不挂的普通分区挂在哪（固件、日志、保护虚拟机的数据）。只给标准布局用 */
  final List<String> plain = new ArrayList<>();
  /** 「分区 挂在哪 must|may」：谷歌的三个和 my_* 以外、也要挂上的。may = 挂载表里写着 nofail，或者表里没写、是我们挑的地方 */
  final List<String> place = new ArrayList<>();
  /** 「从哪 到哪」：挂好以后再绑到根目录的一处 */
  final List<String> link = new ArrayList<>();
  /** 挂载表里的路径 → 我们挂在哪；值是空的：包里没有这个分区，从它那里来的都不用叠 */
  private final Map<String, String> homes = new LinkedHashMap<>();

  /**
   * @param parts 要挂的分区里，谷歌的三个和 my_* 以外的
   * @param none 系统会用、包里却没有（或者读不了）的
   * @param dirs 根目录下本来就有的目录：vinit 只能往已经有的地方挂
   * @param inside system 里套着 product、system_ext 的：根目录下那个是链接，叠加要写真的路径
   */
  RomMounts(List<RomText.Mount> table, Collection<String> parts, Collection<String> none, Set<String> dirs, Set<String> inside) {
    this.inside = inside;
    for (String n : parts) places(n, table, dirs);
    for (String n : none) {
      homes.put("/" + n, "");
      for (RomText.Mount m : table) if (of(m, n) && RomRoots.clean(m.to) != null) homes.putIfAbsent(RomRoots.clean(m.to), "");
    }
    for (RomText.Mount m : table) {
      String to = RomRoots.clean(m.to), from = m.from.get(0), n = from.substring(from.lastIndexOf('/') + 1);
      if (to == null) {  // 交换分区写的是 none
        if (m.overlay) stop(m.to, "不是绝对路径");
        continue;
      }
      if (homes.containsKey(to) && !m.layers()) continue;  // 分区自己那一行，上面看过了
      if (m.bind && !m.overlay && bound(to, m.from.get(0), dirs)) continue;
      String top = to.split("/", 3).length < 2 ? "" : to.split("/", 3)[1];
      if (RomKnow.isVendorPart(top) || from.contains("/data/") && !m.overlay) continue;
      boolean my = RomPackage.bare(n).startsWith("my_") && !m.overlay;
      if (my && (to.equals("/" + RomPackage.bare(n)) || to.equals("/mnt/vendor/" + RomPackage.bare(n)))) add(at, RomPackage.bare(n) + " " + to);
      else if (to.equals("/") && m.overlay) stop(to, "要换掉整个根目录");
      else if (!m.layers() && !my) plain(to, top);  // 普通的分区
      else if (!RomKnow.isSystemPart(top)) {
        if (m.overlay || my) add(left, to);  // 挂到系统外面去的
      } else layers(to, m, my && !m.bind ? java.util.Collections.singletonList("/" + RomPackage.bare(n)) : m.from);
    }
  }

  /** 哪个系统都有的、属于芯片那边的不提 */
  private static final Pattern USUAL = Pattern.compile("/|/(system|system_ext|product|system_root)|/(data|metadata|cache|persist|efs|storage|sdcard|dev|sys|proc|tmp|boot|recovery|misc|firmware)(/.*)?|/mnt/(vendor|media_rw|runtime|user)(/.*)?");

  private void plain(String to, String top) {
    if (RomKnow.FIRMWARE.contains(top)) return;  // init_boot、dtbo 这些固件也写在表里，不是要挂的目录
    if (!to.equals("/" + top) && RomKnow.isSystemPart(top) || !USUAL.matcher(to).matches() && !RomKnow.isSystemPart(top)) add(plain, to.length() > 100 ? to.substring(0, 100) + "…" : to);
  }

  /** 是不是分区 n 自己那一行 */
  private static boolean of(RomText.Mount m, String n) {
    String f = m.from.get(0);
    return !m.layers() && !f.contains("/data/") && RomPackage.bare(f.substring(f.lastIndexOf('/') + 1)).equals(n);
  }

  /** 分区 n 挂在哪：表里写的地方能挂就用它；表里没写、写的地方没有的，根目录下留着同名的目录就挂那里，再没有就放 /mnt/vendor 里 */
  private void places(String n, List<RomText.Mount> table, Set<String> dirs) {
    String at = null, def = dirs.contains(n) && spot("/" + n, dirs) ? "/" + n : "/mnt/vendor/" + n;
    boolean must = false;
    List<String> said = new ArrayList<>();
    for (RomText.Mount m : table) {
      String to = of(m, n) ? RomRoots.clean(m.to) : null;
      if (to == null) continue;
      said.add(to);
      if (at != null || !spot(to, dirs)) continue;
      at = to;
      must = !m.optional;
    }
    if (at == null) at = def;
    for (String s : said) homes.put(s, at);
    homes.put("/" + n, at);
    homes.put(at, at);
    place.add(n + " " + at + (must ? " must" : " may"));
  }

  /** vinit 能往那里挂分区：/mnt/vendor 下面、根目录下本来就有的目录、系统那三个里面。和 rom.h 的 rom_spot() 一样 */
  private static boolean spot(String to, Set<String> dirs) {
    if (!good(to)) return false;
    String n = to.substring(to.lastIndexOf('/') + 1);
    if (to.equals("/mnt/vendor/" + n)) return NAME.matcher(n).matches();
    if (to.lastIndexOf('/') == 0) return NAME.matcher(n).matches() && !RomKnow.ROOT_KEEP.contains(n) && (dirs == null || dirs.contains(n));
    return to.matches("/(system|system_ext|product)/.+");
  }

  /** 从挂好的分区再绑到根目录的（小米：/mnt/vendor/mi_ext → /mi_ext）。归它管的返回 true */
  private boolean bound(String to, String from, Set<String> dirs) {
    String f = RomRoots.clean(from);
    f = f == null ? null : home(f);
    if (f == null || to.lastIndexOf('/') != 0 || !spot(to, null)) return false;
    if (f.isEmpty() || f.equals(to)) return true;
    if (!good(f) || !dirs.contains(to.substring(1))) add(left, to);
    else add(link, f + " " + to);
    return true;
  }

  /** 表里的路径在我们这里的哪里。不在那几个分区里是 null，那个分区没有是空串 */
  private String home(String p) {
    for (Map.Entry<String, String> e : homes.entrySet())
      if (p.equals(e.getKey()) || p.startsWith(e.getKey() + "/")) return e.getValue().isEmpty() ? "" : e.getValue() + p.substring(e.getKey().length());
    return null;
  }

  private void layers(String to, RomText.Mount m, List<String> from) {
    to = real(to);
    if (to.equals("/system")) {
      stop(to, "要换掉整个 system");
      return;
    }
    if (!good(to)) {
      stop(to, "路径太长，或者有特殊的字符");
      return;
    }
    if (!to.matches(PART) || (to + "/").startsWith("/my_company/")) {  // 我们的属性和小文件都写在 my_company 里
      add(left, to);
      return;
    }
    List<String> l = new ArrayList<>();
    for (String f : from) {
      String s = RomRoots.clean(f);
      s = s == null ? f : real(s);
      String in = s.startsWith("/mnt/vendor/my_") ? s.substring(11) : s, home = home(s);
      if (home != null && home.isEmpty()) continue;  // 那个分区就没有，里面当然没有东西要叠
      if (home != null) s = home;
      else if (!in.matches(PART)) {  // 芯片那边的、/data 里的：我们没有
        if (m.overlay) add(left, to + " 里的 " + s);
        else add(holes, to + "：要叠的 " + s + " 我们没有");
        continue;
      }
      if (!good(s)) {
        stop(s, "路径太长，或者有特殊的字符");
        return;
      }
      if (!l.contains(s)) l.add(s);
    }
    if (l.size() > LAYERS) stop(to, "叠了 " + l.size() + " 层，最多 " + LAYERS + " 层");
    else if (String.join(":", l).length() + l.size() * NEWROOT > ROOM) stop(to, "来源的路径加起来太长");
    else if (l.size() == 1 && l.get(0).equals(to)) return;
    else if (!l.isEmpty()) add(over, to + " " + String.join(":", l));
  }

  private final Set<String> inside;

  /** /system/product、/system/system_ext 是指到根目录下那两个的链接；没有单独分区的反过来，根目录下的是链接 */
  private String real(String p) {
    if (p.matches("/system/(product|system_ext)(/.*)?")) p = p.substring(7);
    for (String n : inside) if (p.equals("/" + n) || p.startsWith("/" + n + "/")) return "/system" + p;
    return p;
  }

  private void stop(String at, String say) {
    add(cant, RomReport.plain(at.length() > 100 ? at.substring(0, 100) + "…" : at) + "：" + say);
  }

  private static void add(List<String> l, String s) {
    if (l.size() < 1000 && !l.contains(s)) l.add(s);
  }

  private static boolean good(String p) {
    return p.length() <= LONG && PATH.matcher(p).matches();
  }

  // ---- 系统自己的 init 会叠的 ----

  private static final String PRODUCT_OVERLAY = "/my_product/product_overlay";
  private static final String[] SUBDIRS = {"/product/etc/permissions", "/product/framework", "/product/media/audio/ui", "/system_ext/media/audio/ringtones", "/system_ext/media/audio/notifications"};
  private static final Pattern RECORD = Pattern.compile("/mnt/vendor/my_[a-z0-9_]+/([a-z0-9-]+)(:/mnt/vendor/my_[a-z0-9_]+/\\1)*:/product/\\1");

  /**
   * 从包里的 libfs_mgr.so 看它的 init 会叠哪几处，写成和 {@link #over} 一样的「到哪 来源:来源…」；认不出来是空的。
   * 对过三个包：一加 13 的 16.0.7 真机日志、16.0.10，还有一加 15 的 16.0.7，都是这同一张表。
   *
   * @param off 属性 ro.oplus.disable.overlay.mount 开着，前一组不叠
   */
  static List<String> init(byte[] lib, boolean off) {
    List<String> l = new ArrayList<>();
    String s = new String(lib, java.nio.charset.StandardCharsets.ISO_8859_1);
    if (!off && s.contains("fs_mgr_mount_overlayfs_record_all")) {
      for (int at = 0; (at = s.indexOf("\0/mnt/vendor/my_", at)) >= 0; at++) {
        int end = s.indexOf(0, at + 1);
        if (end < 0 || end - at > 2000) continue;
        String one = s.substring(at + 1, end);
        if (RECORD.matcher(one).matches()) add(l, one.substring(one.lastIndexOf(':') + 1) + " " + one.replace("/mnt/vendor/", "/"));
      }
    }
    if (s.contains("fs_mgr_product_subdir_overlay_mount_all") && s.contains("\0/mnt/vendor" + PRODUCT_OVERLAY + "/\0"))
      for (String to : SUBDIRS) l.add(to + " " + PRODUCT_OVERLAY + to.substring(to.indexOf('/', 1)) + ":" + to);
    return l;
  }

  /** init 自己会叠的就是这一条，或者比它还多几个来源。只有把原来的也叠进去的才算：替换掉的不一样 */
  private static boolean byInit(String line, List<String> init) {
    String[] w = line.split(" ", -1);
    List<String> want = new ArrayList<>();
    for (String s : w[1].split(":")) want.add(s.startsWith("/mnt/vendor/") ? s.substring(11) : s);
    for (String i : init) {
      String[] h = i.split(" ", -1);
      if (h.length == 2 && h[0].equals(w[0]) && want.contains(w[0]) && java.util.Arrays.asList(h[1].split(":")).containsAll(want)) return true;
    }
    return false;
  }

  private static boolean has(List<String> l, String to) {
    for (String s : l) if (s.startsWith(to + " ")) return true;
    return false;
  }

  /** 要由 vinit 叠的。over、init 是 ROM 文件里记的，不合规矩的不要；region 是销售地区，没有是空串；不能叠的写进 left */
  static List<String> todo(List<String> over, List<String> init, String region, List<String> left) {
    return todo(over, init, region, left, Collections.emptyList());
  }

  static List<String> todo(List<String> over, List<String> init, String region, List<String> left, List<String> homes) {
    List<String> l = new ArrayList<>();
    for (String s : over) {
      if (!fits(s, homes) || byInit(s, init)) continue;
      if (s.startsWith("/product/lib64 ") && has(init, "/product/lib64")) left.add("/product/lib64（只有它自己的 init 叠的那几层）");  // 挂了它，init 就整组不叠
      else l.add(s);
    }
    // init 不叠那一组的包：挂载表里没有 /product/overlay，那里是改系统设置、颜色、图标的资源包。照 app 那一条补上，地区的在最上面，和 init 叠的一样
    for (int i = 0; i < l.size(); i++) {
      String s = l.get(i);
      if (!s.startsWith("/product/app ") || !s.endsWith(":/product/app") || has(over, "/product/overlay") || has(init, "/product/overlay")) continue;
      String all = s.substring(13).replaceAll("/app(?=:|$)", "/overlay");
      if (region.matches("[A-Za-z0-9_-]{1,20}")) all = "/my_product/cust/" + region + "/overlay:" + all;
      if (fits("/product/overlay " + all, homes)) l.add(++i, "/product/overlay " + all);
    }
    return l;
  }

  /** 标准布局要由 vinit 叠的：表里写了什么就是什么。上面替 /product/overlay 补一条、让给它自己的 init，都是照 OPLUS 的样子来的 */
  static List<String> asWritten(List<String> over, List<String> homes) {
    List<String> l = new ArrayList<>();
    for (String s : over) if (fits(s, homes)) l.add(s);
    return l;
  }

  /** {@link #place} 的一条，还能不能放进挂载清单 */
  static boolean placed(String line) {
    String[] w = line.split(" ", -1);
    return w.length == 3 && NAME.matcher(w[0]).matches() && RomKnow.optional(w[0]) && !RomKnow.ROOT_KEEP.contains(w[0]) && spot(w[1], null) && w[2].matches("must|may");
  }

  /** {@link #link} 的一条，还能不能放进挂载清单：来源要在前面挂好的分区里 */
  static boolean linked(String line, List<String> homes) {
    String[] w = line.split(" ", -1);
    return w.length == 2 && good(w[0]) && under(w[0], homes) && w[1].lastIndexOf('/') == 0 && spot(w[1], null);
  }

  private static boolean under(String p, List<String> homes) {
    for (String h : homes) if (p.equals(h) || p.startsWith(h + "/")) return true;
    return false;
  }

  /** 「脚本 服务」能不能写进 disable 那一行 */
  static boolean script(String line) {
    String[] w = line.split(" ", -1);
    return w.length == 2 && good(w[0]) && w[0].matches("/(system|system_ext|product|my_[A-Za-z0-9_]+)/etc/init/.+\\.rc") && w[1].matches("[A-Za-z0-9_.-]{1,100}");
  }

  /** ROM 文件里的一条，还能不能放进挂载清单。文件是导入时写的，规矩以后可能会变。homes：另外挂好的分区都在哪 */
  static boolean fits(String line, List<String> homes) {
    String[] w = line.split(" ", -1);
    if (w.length != 2 || !good(w[0]) || !w[0].matches(PART) || (w[0] + "/").startsWith("/my_company/")) return false;
    String[] l = w[1].split(":", -1);
    if (l.length > LAYERS) return false;
    for (String s : l) if (!good(s) || !(s.startsWith("/mnt/vendor/my_") ? s.substring(11) : s).matches(PART) && !under(s, homes)) return false;
    return true;
  }
}
