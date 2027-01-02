package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** 从包里读出来的事实，只读不判断。判断全在 {@link RomRules} */
final class RomFacts {
  interface Step {
    void step(String what, int percent);
  }

  final RomPackage pkg;
  final RomTree tree;
  private final Guard g;
  private final Step pr;

  /** 系统这一边的分区挂在哪：/system_ext、/product、/my_product…… 不含根 */
  final List<String> roots = new ArrayList<>();
  /** 系统这一边的内容从哪些目录来，各步都按它找 */
  RomRoots from;
  boolean hasVendor;
  /** 系统里留了位置、或者挂载表里要挂，包里却没有的分区 */
  final Set<String> lack = new TreeSet<>();
  /** 包里没有、没有也行的，见 {@link #absent} */
  final Set<String> spares = new TreeSet<>();
  /** 包里没有、按空的算的，见 {@link RomKnow#BLANK_OK} */
  final Set<String> blank = new TreeSet<>();
  /** 装着文件、名字不认识、也看不出要挂在哪的分区。不用它，里面没有查 */
  final Set<String> unknown = new LinkedHashSet<>();
  /** 名字不认识、但挂载表或者系统的根目录说了要挂的，见 {@link #roles}。和认识的一样用、一样查 */
  final Set<String> extra = new LinkedHashSet<>();
  /** system 的镜像里，根目录下有哪些目录（链接不算）。vinit 只能往已经有的目录上挂 */
  final Set<String> rootDirs = new TreeSet<>();
  /** 系统要用、但 OTA 完整包里本来就不带的分区：换个包也没有，不能叫用户去找 */
  final List<String> away = new ArrayList<>();

  /** 系统这一边的属性（后读的盖掉先读的）、每个属性最后是哪个文件写的、厂商 vendor / odm 的属性 */
  final Map<String, String> props = new LinkedHashMap<>();
  final Map<String, String> propFrom = new LinkedHashMap<>();
  final Map<String, String> vendorProps = new LinkedHashMap<>();
  /** 比 vendor 后读的那些文件：里面写的盖得掉 vendor 的 */
  private final Set<String> late = new HashSet<>();
  int sdk;

  final Set<String> mounts = new LinkedHashSet<>();
  final Map<String, String> data = new LinkedHashMap<>();
  final List<String> fstabs = new ArrayList<>();
  private final List<RomText.Mount> table = new ArrayList<>();
  /** 找到的 product_overlay 目录（OPLUS 要把它叠到 product 上） */
  final List<String> overlays = new ArrayList<>();

  /** 包里自带的是官方模拟器的 vendor（安卓 10 到 13 那几个整套镜像）：App 用它自己的 vendor 开机 */
  boolean ownBase;
  String sepolicy = RomKnow.SEPOLICY, vndk = RomKnow.VNDK;

  final Set<String> types = new HashSet<>();
  boolean platCil;
  String mapping;
  /** 映射里提到却没有声明的类型 */
  final Set<String> mapMissing = new TreeSet<>();
  /** 属性类型没有声明：类型 → 用到它的一个属性 */
  final Map<String, String> propMissing = new TreeMap<>();
  final Set<String> propTwice = new TreeSet<>();
  int contexts;

  final RomText.Rc rc = new RomText.Rc();
  int rcFiles;
  /** 用得着却是 32 位的后台程序；32 位的应用进程和自检，没有它们只是 32 位应用用不了 */
  final List<String> services32 = new ArrayList<>(), apps32 = new ArrayList<>();
  /** 也是 32 位的后台程序：不会去起的；开机脚本不直接起、别的程序来要时会起的。后面都写着为什么 */
  final List<String> idle32 = new ArrayList<>(), later32 = new ArrayList<>();
  /** 要停掉的：「脚本 服务」 */
  final List<String> stop32 = new ArrayList<>();
  /** 和我们的 vendor 放在一起时 ro.zygote 是什么 */
  String zygote = RomKnow.ZYGOTE;
  /** 真的会去起 32 位的应用进程 */
  boolean zygote32;

  /** APEX 文件 → 名字 */
  final Map<String, String> apexes = new LinkedHashMap<>();
  final Set<String> apexLibs = new HashSet<>();
  /** 读不出来的 APEX */
  final List<String> badApex = new ArrayList<>();

  final Set<String> levels = new TreeSet<>();
  final Set<String> matrixHals = new TreeSet<>();
  final List<String> ndk = new ArrayList<>();
  /** 包自己的 vendor / odm 声明的厂商接口 */
  final Set<String> vendorHals = new TreeSet<>();

  String hwsm;
  boolean hwsmRc;
  /** libui：里面的 gralloc 3 还在不在；补丁认得几处（负数是有但不认识）；没读到是 null */
  Boolean libui3;
  int libuiPatch;

  final Map<String, String> sfMissing = new TreeMap<>(), coreMissing = new TreeMap<>();
  boolean sfRead;
  /** 查过依赖的核心程序；有这个程序、但读不了它的依赖的（32 位的） */
  final Set<String> coreRead = new LinkedHashSet<>(), coreSkip = new LinkedHashSet<>();
  /** 画面合成服务连着的、不是安卓自带名字的库提到的厂商接口 */
  final Set<String> sfHals = new TreeSet<>();
  /** 在包自己的 vendor / odm 里找到的 */
  final Set<String> inVendor = new TreeSet<>();
  int libs;

  final Map<String, String> bpf = new TreeMap<>();
  final Set<String> jarHals = new TreeSet<>();
  int jars;
  /** 有的 jar 太大没查，或者读不出来 */
  boolean jarsCut;
  final Set<String> badAbi = new TreeSet<>();
  /** 里面有 x86 的 */
  boolean x86;
  int modules;

  /** 一张名单最多记几个：真的包远远到不了 */
  private static final int NAMES = 20000;

  /** 哪一步没读成：步骤 → 原因。规则靠它写「不确定」 */
  final Map<String, String> trouble = new LinkedHashMap<>();

  /** 每一步看哪些目录。别处叠过来的内容没读到时，靠它知道影响哪几步 */
  private static final Map<String, String> LOOKS = new HashMap<>();

  static {
    LOOKS.put("props", "build.prop etc/build.prop");
    LOOKS.put("selinux", "etc/selinux");
    LOOKS.put("contexts", "etc/selinux");
    LOOKS.put("rc", "etc/init");
    LOOKS.put("abi32", "etc/init bin");
    LOOKS.put("apex", "apex");
    LOOKS.put("vintf", "etc/vintf");
    LOOKS.put("hwsm", "etc/init bin");
    LOOKS.put("bpf", "etc/bpf");
    LOOKS.put("libui", "lib64");
    LOOKS.put("libs", "lib64 bin");
    LOOKS.put("jars", "framework");
  }

  private static final Set<String> BLIND = RomKnow.set("rc abi32 vintf bpf jars");

  /** 这一步该看、却没读到的来源 */
  List<String> missed(String step) {
    String l = LOOKS.get(step);
    if (l == null) return java.util.Collections.emptyList();
    List<String> m = new ArrayList<>(from.missing(l.split(" ")));
    // 整个分区没读到：里面可能就有
    for (RomPackage.Part p : pkg.parts.values()) if (side(p.name) && p.why != null) m.add(p.name + "：" + p.why);
    for (String n : lack) {
      boolean said = pkg.parts.containsKey(n);
      for (String x : m) said |= x.endsWith(" → /" + n);
      if (!said) m.add(n + "：包里没有");
    }
    // 挂载表没读全：还有哪些来源都不知道，不能说「没有」。只管厂商真会叠的这几样，版本、处理器之类的不受影响
    if (BLIND.contains(step) && !tableRead()) m.add("挂载表没读全，不知道还会从哪里叠过来");
    return m;
  }

  /** 该有的挂载表都读到了。包里根本没有 vendor 的不算没读到，和只给一个 system 一样；写明了只更新一部分的包除外，手机上还有一份 */
  boolean tableRead() {
    if (pkg.partial && !pkg.parts.containsKey("vendor")) return false;
    if (hasVendor && fstabs.isEmpty() || tableLost) return false;
    // odm 里也可能有一张。my_odm 挂到 /odm 的不算
    if (!pkg.parts.containsKey("odm")) for (RomText.Mount m : table) if (!m.layers() && last(m.from.get(0)).equals("odm")) return false;
    for (String n : new String[] {"vendor", "odm"}) {
      RomPackage.Part p = pkg.parts.get(n);
      if (p != null && p.why != null) return false;
    }
    return !trouble.containsKey("fstab");
  }

  private interface Work {
    void run() throws IOException;
  }

  RomFacts(RomPackage pkg, Guard g, Step pr) throws IOException {
    this.pkg = pkg;
    this.g = g;
    this.pr = pr;
    tree = new RomTree(g);
  }

  /** 一步读不成不影响别的步骤；取消、超时照样往外抛 */
  private void part(String key, Work w) throws IOException {
    g.tick();
    try {
      w.run();
    } catch (RomException e) {
      if (e.stops()) throw e;
      if (!trouble.containsKey(key)) trouble.put(key, e.getMessage());
    } catch (IOException e) {
      trouble.put(key, "读不出来");
    } catch (RuntimeException e) {  // 内容是别人给的，读法里没想到的样子当成坏数据
      trouble.put(key, "内容不对，读不出来");
    }
  }

  void gather() throws IOException {
    mount();
    pr.step("读系统信息", 8);
    part("fstab", this::readFstab);
    roles();
    from = new RomRoots(tree, roots);
    part("fstab", this::places);
    part("fstab", () -> from.mounts(table));  // 挂载表只读到一部分也用上
    part("props", this::readProps);
    part("init", this::readInit);
    part("base", this::readBase);
    pr.step("看 SELinux 策略", 14);
    part("selinux", this::readPolicy);
    part("contexts", this::readContexts);
    pr.step("看开机脚本", 26);
    part("rc", this::readRc);
    part("abi32", this::read32);
    pr.step("看 APEX 和接口清单", 34);
    part("apex", this::readApex);
    part("vintf", this::readVintf);
    part("hwsm", this::readHwsm);
    part("bpf", this::readBpf);
    part("modules", this::readModules);
    pr.step("查画面和框架要的库", 45);
    part("libui", this::readLibui);
    part("libs", this::readLibs);
    pr.step("找厂商接口的名字", 65);
    part("jars", this::readJars);
    pr.step("对规则", 98);
  }

  private void mount() throws IOException {
    RomPackage.Part s = pkg.parts.get("system");
    if (s == null) throw new RomException(RomException.Kind.NOT_ROM, "包里没有 system 分区（有：" + some(pkg.parts.keySet(), 12) + "），不是完整的系统包");
    if (s.fs == null) throw RomException.unsupported("system 分区读不了：" + (s.why == null ? "是空的" : s.why));
    boolean whole = false;
    for (RomFs.Ent e : s.fs.list(s.fs.rootIno())) if (s.fs.node(e.ino).dir()) rootDirs.add(e.name);
    whole = rootDirs.contains("system");
    if (!whole) rootDirs.clear();
    tree.mount(whole ? "/" : "/system", s.fs);
    for (RomPackage.Part p : pkg.parts.values()) {
      if (p == s || p.fs == null) continue;
      tree.mount("/" + p.name, p.fs);
      if (RomKnow.isSystemPart(p.name)) roots.add("/" + p.name);
      if (p.name.equals("vendor")) hasVendor = true;
    }
    for (RomPackage.Part p : pkg.parts.values())
      if (!RomKnow.isSystemPart(p.name) && !RomKnow.isOther(p.name) && (p.fs != null || !p.kind.isEmpty() || p.blind)) unknown.add(p.name);
    // GSI、有的厂商包：system_ext、product 是 system 里的目录
    for (String n : new String[] {"/system_ext", "/product"}) {
      if (roots.contains(n)) continue;
      RomTree.Hit h = tree.find(n);
      if (h == null || !h.node.dir() || h.path.equals(n) && tree.list(n).isEmpty()) h = tree.find("/system" + n);
      if (h == null || !h.node.dir()) continue;
      // /system/product 是指到 /product 的链接，那里却是空的：本来是单独的分区，没有一起给
      if (h.path.equals(n) && tree.list(n).isEmpty()) lack.add(n.substring(1));
      else roots.add(h.path);
    }
    // 排成 init 读它们的先后。my_* 之类是厂商改过的 init 读的，先后不知道，放最后；
    // 只知道 my_manifest 最大：真的 ColorOS 17 里，my_product 还写着 14.0，my_manifest 才是 17.0.2
    java.util.Collections.sort(roots, (a, b) -> rank(a) - rank(b));
  }

  // ---- 哪些分区要用、挂在哪 ----

  /** 系统这一边的：认得名字的，和 {@link #extra} */
  boolean side(String n) {
    return RomKnow.isSystemPart(n) || extra.contains(n);
  }

  /** 开机时要挂上的：导入时解开、占一块盘的就是这几个。可有可无的（{@link RomKnow#optional}）读不了、挂不上就不用它 */
  boolean used(RomPackage.Part p) {
    return side(p.name) && p.size > 0 && !noRoom.contains(p.name) && p.name.matches(NAME) && (!RomKnow.optional(p.name) || p.fs != null && p.fs.blockSize() <= 4096 && !cut(p));
  }

  /** system 读得出来，里面却不是安卓：没有写版本的文件，也没有 init */
  boolean hollow() {
    return sdk == 0 && bareOf("/system/build.prop") && bareOf("/system/bin/init");
  }

  private boolean bareOf(String path) {
    try {
      return tree.find(path) == null;
    } catch (IOException e) {
      return false;  // 读不出来不等于没有
    }
  }

  /** 镜像比里面的文件系统自己说的还小：后面少了一截，挂上去要读到那里才发现 */
  static boolean cut(RomPackage.Part p) {
    return p.fs != null && p.fs.fsBytes() > p.size;
  }

  /** ROM 文件里写得下的名字（{@link RomSlot#parse}）。真包里没见过别的写法 */
  private static final String MY = "my_[a-z0-9_]{1,37}", NAME = MY + "|(?!my_)[a-z0-9_]{1,40}";
  /** 盘不够放、让出来的 */
  private final Set<String> noRoom = new HashSet<>();

  /** 认得名字、也有内容，却用不了的：「名字：为什么」 */
  List<String> useless() {
    List<String> l = new ArrayList<>();
    for (RomPackage.Part p : pkg.parts.values())
      if (side(p.name) && p.size > 0 && !used(p)) l.add(p.name + "：" + (!p.name.matches(NAME) ? "名字不合规矩" : p.fs == null ? p.why == null ? "读不出来" : p.why : noRoom.contains(p.name) ? "盘不够放" : cut(p) ? "镜像不完整" : "是给 16 KB 内核做的"));
    return l;
  }

  /**
   * 名字不认识、又装着文件的分区要不要挂，只看事实：挂载表里把它挂到系统能看到的地方，或者有东西从它那里叠到系统上；
   * 表里没提，根目录下却留着一个同名的空目录。别的（挂给芯片那边的、哪里都没提到的）不用它，照实写在检查结果里。
   */
  private void roles() throws IOException {
    for (String n : new ArrayList<>(unknown)) {
      RomPackage.Part p = pkg.parts.get(n);
      if (p.fs == null || p.size == 0 || !n.matches("[a-z0-9_]{1,40}") || RomKnow.ROOT_KEEP.contains(n)) continue;
      boolean said = false, use = false;
      for (RomText.Mount m : table) {
        if (m.layers() || !last(m.from.get(0)).equals(n) || m.from.get(0).contains("/data/")) continue;
        String at = RomRoots.clean(m.to);
        said = true;
        if (at == null) continue;
        String top = at.length() < 2 ? "" : at.split("/", 3)[1];
        use |= at.matches("/(system|system_ext|product)/.+") || at.equals("/" + top) && !RomKnow.ROOT_KEEP.contains(top) || feeds(at);
      }
      if (!use && feeds("/" + n)) use = true;
      if (!said && !use && rootDirs.contains(n)) for (RomFs.Ent e : pkg.parts.get("system").fs.list(pkg.parts.get("system").fs.rootIno()))
        if (e.name.equals(n)) use = pkg.parts.get("system").fs.list(e.ino).isEmpty();
      if (!use) continue;
      extra.add(n);
      unknown.remove(n);
      roots.add("/" + n);
    }
    java.util.Collections.sort(roots, (a, b) -> rank(a) - rank(b));
    List<String> l = new ArrayList<>();
    for (RomPackage.Part p : pkg.parts.values()) if (used(p)) l.add(p.name);
    java.util.Collections.sort(l, (a, b) -> spare(b) - spare(a));
    for (int n = l.size() + RomKnow.OUR_DISKS, i = 0; n > RomKnow.DISKS && spare(l.get(i)) > 0; n--, i++) {
      noRoom.add(l.get(i));
    }
  }

  /** 盘不够时谁先让：不认识的，另外叠上去的，OPLUS 里放预装应用和工程模式的，别的 my_*；谷歌的三个不让 */
  private int spare(String n) {
    return extra.contains(n) ? 5 : RomKnow.optional(n) ? 4 : n.matches("my_(preload|engineering|company)") ? 3 : n.startsWith("my_") ? 2 : 0;
  }

  /** 挂载表里有没有从这里叠到、绑到系统这一边的 */
  private boolean feeds(String at) {
    for (RomText.Mount m : table) {
      String to = m.layers() ? RomRoots.clean(m.to) : null;
      if (to == null || to.length() < 2) continue;
      String top = to.split("/", 3)[1];
      if (!RomKnow.isSystemPart(top) && (!to.equals("/" + top) || RomKnow.isVendorPart(top) || RomKnow.ROOT_KEEP.contains(top))) continue;
      for (String f : m.from) if (f.equals(at) || f.startsWith(at + "/")) return true;
    }
    return false;
  }

  private static int rank(String root) {
    return root.endsWith("/system_ext") ? 0 : root.endsWith("/product") ? 1 : root.endsWith("/my_manifest") ? 3 : 2;
  }

  static String some(Iterable<String> l, int max) {
    StringBuilder b = new StringBuilder();
    int n = 0;
    for (String s : l) {
      if (n++ < max) b.append(b.length() == 0 ? "" : "、").append(s);
    }
    return n > max ? b + " 等 " + n + " 个" : b.toString();
  }

  // ---- 各步 ----

  private void readProps() throws IOException {
    props("/system/build.prop", props);
    for (String r : roots) {
      String p = r + "/etc/build.prop";
      if (from.find(p) == null) p = r + "/build.prop";
      if (rank(r) > 0) late.add(p);
      props(p, props);
    }
    for (String p : new String[] {"/vendor/default.prop", "/vendor/build.prop", "/odm/etc/build.prop"}) props(p, vendorProps);
    if (tree.find("/odm/etc/build.prop") == null) props("/odm/build.prop", vendorProps);
    String v = props.get("ro.build.version.sdk");
    if (v == null) v = props.get("ro.system.build.version.sdk");
    if (v != null && v.matches("\\d{1,4}")) sdk = Integer.parseInt(v);
  }

  private void props(String p, Map<String, String> to) throws IOException {
    String t = from.text(p);
    if (t != null) RomText.props(t, to, p, to == props ? propFrom : null);
  }

  /** 是比 vendor 后读的文件写的 */
  boolean late(String k) {
    return late.contains(propFrom.get(k));
  }

  /** 在原来那台手机上是什么：system 先读，vendor 盖掉它，product 再盖掉 vendor */
  String prop(String k) {
    String v = props.get(k), w = vendorProps.get(k);
    if (v == null || w != null && !late(k)) v = w == null ? v : w;
    return v == null ? "" : v;
  }

  /** 和我们的 vendor 放在一起时，这个属性是不是由包里写的说了算 */
  boolean wins(String k) {
    return props.containsKey(k) && (late(k) || !(ownBase ? vendorProps.containsKey(k) : RomKnow.OUR_VALUES.contains(k)));
  }

  /** 是谷歌自己的系统：认不出是哪家，而且几个分区的指纹都是谷歌的。小米的 system 里写的也是 Android/missi…，只看一个会认错 */
  boolean google() {
    if (maker() != null) return false;
    boolean any = false;
    for (String k : new String[] {"ro.system.build.fingerprint", "ro.system_ext.build.fingerprint", "ro.product.build.fingerprint", "ro.build.fingerprint"}) {
      String v = props.get(k);
      if (v == null || v.isEmpty()) continue;
      if (!v.toLowerCase(java.util.Locale.ROOT).matches("(google|android|generic)/.*")) return false;
      any = true;
    }
    return any;
  }

  /** 哪家的系统：{名字, 版本}；认不出是 null。先看系统这一边写的：第三方系统常带着原厂的 vendor，那里面还写着原来是哪家 */
  String[] maker() {
    for (String[] k : RomKnow.ROMS) {
      String v = props.getOrDefault(k[0], "");
      if (!v.isEmpty()) return new String[] {k[1], v};
    }
    for (String[] k : RomKnow.ROMS) {
      String v = prop(k[0]);
      if (!v.isEmpty()) return new String[] {k[1], v};
    }
    return null;
  }

  /** 一加、OPPO、realme 的布局：系统这边另有一组 my_*。没有的按标准布局算，见 {@link RomSlot#oplus} */
  boolean oplus() {
    if (!blank.isEmpty()) return true;
    for (String n : pkg.parts.keySet()) if (n.startsWith("my_")) return true;
    return false;
  }

  /** 有一张挂载表看得到名字、打不开 */
  private boolean tableLost;

  /** 它自己的 init 会叠的，见 {@link RomMounts#init} */
  List<String> initOverlays = new ArrayList<>();

  private void readInit() throws IOException {
    RomTree.Hit h = from.find("/system/lib64/libfs_mgr.so");
    byte[] b = h == null ? null : tree.read(h.path, 8 << 20);
    // 只看我们也用的分区：写在原来的 vendor 里的，虚拟机里没有
    if (b != null) initOverlays = RomMounts.init(b, props.getOrDefault("ro.oplus.disable.overlay.mount", "").matches("1|y|yes|on|true"));
  }

  /** /product/etc 里有没有东西：标准布局要改的属性只能写在那里 */
  boolean hasEtc() {
    try {
      return !tree.list("/product/etc").isEmpty() || !tree.list("/system/product/etc").isEmpty();
    } catch (IOException e) {
      return false;
    }
  }

  RomMounts layers() {
    List<String> use = new ArrayList<>();
    Set<String> none = new TreeSet<>(), inside = new HashSet<>();
    for (RomPackage.Part p : pkg.parts.values()) if (side(p.name) && RomKnow.optional(p.name)) (used(p) ? use : none).add(p.name);
    for (java.util.Collection<String> l : java.util.Arrays.asList(lack, spares, away)) for (String n : l) if (RomKnow.optional(n)) none.add(n);
    for (String n : new String[] {"product", "system_ext"}) if (roots.contains("/system/" + n)) inside.add(n);
    return new RomMounts(table, use, none, rootDirs, inside);
  }

  /** 挂载表的原文，去掉注释和多余的空格。不能导入时给开发者看的，要全 */
  final StringBuilder tableText = new StringBuilder();

  private void readFstab() throws IOException {
    long size = 0;
    for (String d : new String[] {"/vendor/etc", "/odm/etc", "/system/etc"}) {
      for (String n : tree.list(d)) {
        if (!n.startsWith("fstab") || n.equals("fstab.postinstall")) continue;  // postinstall 每个系统都有，只在装 OTA 时用
        String t = tree.text(d + "/" + n);
        if (t == null) {  // 链接指到没有给的分区
          tableLost = true;
          continue;
        }
        size += t.length();
        if (size > 1 << 20) throw RomException.big("挂载表太长，后面的没有看");
        fstabs.add(d + "/" + n);
        tableText.append('[').append(d).append('/').append(n).append("]\n");
        for (String l : t.split("\n")) if (!l.trim().isEmpty() && l.trim().charAt(0) != '#') tableText.append(RomReport.plain(l.trim().replaceAll("[ \t]+", " "))).append('\n');
        RomText.fstab(t, table, mounts, data);
      }
    }
    for (String r : roots) {
      RomTree.Hit h = tree.find(r + "/product_overlay");
      if (h != null && h.node.dir()) overlays.add(h.path);
    }
  }

  /** 分区挂在哪；该有、包里却没有的分区 */
  private void places() throws IOException {
    readUses();
    // 只占个名字没有内容的、盘不够放的 my_*：和没带一样，按空的算
    Set<String> none = new TreeSet<>(noRoom);
    for (RomPackage.Part p : pkg.parts.values()) if (p.size == 0 && p.fs == null) none.add(p.name);
    for (String n : none) {
      if (!n.matches(MY)) continue;
      blank.add(n);
      from.blank(n);
    }
    // 根目录下给别的分区留的空目录（my_*、mi_ext）。system_ext、product 在 mount 里看过了
    if (tree.mounted("/")) for (String n : tree.list("/")) {
      if (!RomKnow.isSystemPart(n) || n.matches("system|system_ext|product") || pkg.parts.containsKey(n)) continue;
      RomTree.Hit h = tree.find("/" + n);
      if (h != null && h.path.equals("/" + n) && h.node.dir() && tree.list(h.path).isEmpty()) absent(n);
    }
    for (RomText.Mount m : table) {
      if (m.layers()) continue;
      String n = last(m.from.get(0)), at = RomRoots.clean(m.to);
      if (at == null) continue;
      if (!side(n)) n = last(at);  // 从 /data 里的文件挂的：看挂到哪
      if (!side(n)) continue;
      if (tree.mounted("/" + n)) tree.alias(at, "/" + n);
      else if (!pkg.parts.containsKey(n) && !roots.contains("/" + n) && !roots.contains("/system/" + n)) {
        absent(n);
        // 从那里绑过来的，也按空的算。那里本来有东西的不行：nofail 的没挂上，露出来的就是原来的东西
        if (blank.contains(n) || spares.contains(n) && bare(at)) tree.alias(at, "/" + n);
      }
    }
    // 少了的也挂一个空目录：系统和我们自己都要往那几处找东西、放东西。算不算少了照旧，里面有什么还是不知道
    for (java.util.Collection<String> l : java.util.Arrays.asList(lack, away)) for (String n : l) if (n.matches(MY)) blank.add(n);
  }

  private static String last(String p) {
    return RomPackage.bare(p.substring(p.lastIndexOf('/') + 1));
  }

  private boolean bare(String at) throws IOException {
    RomTree.Hit h = tree.find(at);
    return h == null || h.node.dir() && tree.list(h.path).isEmpty();
  }

  /** 挂载表里怎么用一个分区 */
  private static final class Use {
    /** 有一行没写 nofail：非要不可 */
    boolean needed;
    /** 从 /data 里的文件挂的：新机器上没有 */
    boolean file;
    /** 当成系统这一边的分区挂的 */
    boolean system;
    /** 挂到芯片那一边的 */
    boolean chip;
  }

  private final Map<String, Use> uses = new HashMap<>();
  /** 挂载表管着哪几家的分区（my_、tr_），管不管 system */
  private final Set<String> kin = new java.util.HashSet<>();

  private void readUses() throws IOException {
    int n = 0;
    for (RomText.Mount m : table) {
      g.tick();
      String src = m.from.get(0), to = RomRoots.clean(m.to);
      if (to == null) to = "/";
      if (!m.layers()) kin.add(last(src).equals("system") ? "system" : last(src).length() < 3 ? "" : last(src).substring(0, 3));
      Set<String> in = new java.util.HashSet<>();
      List<String> all = new ArrayList<>(m.from);
      all.add(m.to);
      // 路径里哪一段提到都算：/mnt/vendor/mi_ext/system/lib64 也在用 mi_ext
      for (String p : all) for (String x : p.split("/")) {
        if ((++n & 1023) == 0) g.tick();
        if (x.length() > 2 && x.length() <= 64 && RomKnow.isSystemPart(RomPackage.bare(x))) in.add(RomPackage.bare(x));
      }
      for (String x : in) {
        Use u = uses.computeIfAbsent(x, k -> new Use());
        u.needed |= !m.optional;
        if (m.layers()) continue;
        if (src.contains("/data/")) u.file = true;
        else if (RomKnow.isVendorPart(to.split("/", 3)[1])) u.chip = true;
        else u.system = true;  // 挂到别处的也算：不知道谁会用
      }
    }
  }

  /**
   * 包里没有这个分区。能确定没有也行的只有四种，别的一律算少了，不敢说里面没有东西：
   * 本来就是另外叠上去的（小米 mi_ext、三星 prism……），挂载表里没有一行非要它不可；
   * 只有个空目录，挂载表管着同一家别的分区、从头到尾没提到它（ColorOS 的 my_reserve）；
   * 每行都是 nofail，从 /data 里的文件挂（OxygenOS 的 my_reserve）；
   * 每行都是 nofail，只挂到芯片那一边（ColorOS 17 的 my_odm → /odm）。
   */
  private void absent(String n) {
    Use u = uses.get(n);
    boolean ok = false;
    if (tableRead() && !RomKnow.BLANK_OK.contains(n)) {
      if (u == null) ok = n.matches("(my|tr)_.*") && kin.contains("system") && kin.contains(n.substring(0, 3));
      else ok = !u.needed && !u.system && (u.file || u.chip);
      if (RomKnow.optional(n) && !RomKnow.NOT_IN_OTA.contains(n)) ok = u == null || !u.needed;
    }
    if (!ok) {
      gone(n);
      return;
    }
    spares.add(n);
    if (u == null || u.file || RomKnow.optional(n)) from.blank(n);
  }

  private void gone(String n) {
    if (RomKnow.BLANK_OK.contains(n)) {
      blank.add(n);
      from.blank(n);
      return;
    }
    java.util.Collection<String> l = RomKnow.NOT_IN_OTA.contains(n) ? away : lack;
    if (l.size() < 100 && !l.contains(n)) l.add(n);
  }

  private void readBase() throws IOException {
    if (!hasVendor || sdk < 29 || sdk > 33 || tree.find("/vendor/etc/fstab.ranchu") == null) return;
    String v = tree.text("/vendor/etc/selinux/plat_sepolicy_vers.txt");
    if (v == null) return;
    ownBase = true;
    sepolicy = v.trim();
    vndk = prop("ro.vndk.version");
  }

  private void cil(String p, Set<String> used) throws IOException {
    Src s = from.open(p);
    if (s == null) return;
    try (InputStream in = s.stream()) {
      RomText.cil(in, types, used, g);
    }
  }

  private void readPolicy() throws IOException {
    platCil = tree.find("/system/etc/selinux/plat_sepolicy.cil") != null;
    Set<String> used = new HashSet<>();
    String m = "/system/etc/selinux/mapping/" + sepolicy + ".cil";
    if (tree.find(m) != null) mapping = m;
    for (RomRoots.Root r : from.all) {
      String p = r.in("etc/selinux/" + label(r) + "_sepolicy.cil"), q = r.in("etc/selinux/mapping/" + sepolicy + ".cil");
      if (p != null) cil(p, null);
      if (q != null) cil(q, used);
    }
    // 带版本号的那一边（xxx_34_0）由 vendor 的 plat_pub_versioned.cil 声明
    String ver = "_" + sepolicy.replace('.', '_');
    if (ownBase) cil("/vendor/etc/selinux/plat_pub_versioned.cil", null);
    Set<String> ours = ownBase ? new HashSet<String>() : RomPolicy.versioned();
    for (String t : used) {
      if (!types.contains(t) && !(t.endsWith(ver) && ours.contains(t.substring(0, t.length() - ver.length())))) mapMissing.add(t);
    }
  }

  /** 策略文件的名字以分区开头，system 的叫 plat */
  private static String label(RomRoots.Root r) {
    return r.part.equals("system") ? "plat" : r.part;
  }

  private void readContexts() throws IOException {
    Map<String, String> all = new LinkedHashMap<>();
    for (RomRoots.Root r : from.all) {
      String p = r.in("etc/selinux/" + label(r) + "_property_contexts"), t = p == null ? null : from.text(p);
      if (t == null) continue;
      contexts++;
      RomText.contexts(t, all);
    }
    if (types.isEmpty()) return;
    for (Map.Entry<String, String> e : all.entrySet()) {
      String t = e.getValue();
      if (!types.contains(t) && (ownBase || !RomKnow.OUR_PROP_TYPES.contains(t)) && !propMissing.containsKey(t)) propMissing.put(t, e.getKey());
      if (!ownBase && RomKnow.OUR_PROPS.contains(e.getKey())) propTwice.add(e.getKey());
    }
  }

  private static final int MAX_RC = 5000;
  private static final java.util.regex.Pattern ZYGOTE_RC = java.util.regex.Pattern.compile("[^.]*\\.(zygote[0-9_]+)\\.rc");

  private void readRc() throws IOException {
    ArrayDeque<String> f = new ArrayDeque<>();
    for (String n : tree.list("/")) if (n.endsWith(".rc")) f.add("/" + n);
    // hw 里面的靠 import 进来，路径里常带着属性，对不出来，所以都看
    for (Map.Entry<String, String> e : from.files("etc/init", "etc/init/hw").entrySet()) if (e.getValue().endsWith(".rc")) f.add(e.getKey());
    if (f.size() > MAX_RC) throw RomException.big("开机脚本太多，不检查");
    Set<String> first = new HashSet<>(f);
    String zygote = ownBase ? prop("ro.zygote") : wins("ro.zygote") ? props.get("ro.zygote") : RomKnow.ZYGOTE;
    if (zygote.isEmpty()) zygote = RomKnow.ZYGOTE;
    this.zygote = zygote;
    Set<String> seen = new HashSet<>();
    while (!f.isEmpty()) {
      String at = f.poll();
      RomTree.Hit h = from.find(at);
      // 不看 import 进来的 vendor 脚本；从 vendor 里叠到系统上的要看
      if (h == null || vendorPath(h.path) && !first.contains(at) || !seen.add(h.path)) continue;
      if (seen.size() > MAX_RC || f.size() > 100 * MAX_RC) throw RomException.big("开机脚本太多，不检查");
      if (h.node.dir()) {  // import 一个目录：里面的文件都算
        for (String n : tree.list(h.path)) f.add(h.path + "/" + n);
        continue;
      }
      String t = tree.text(h.path);
      if (t == null) continue;
      rcFiles++;
      // init.zygote64_32.rc、mediaserver.zygote64_32.rc 这样的有好几份，只用和 ro.zygote 对上的那份
      java.util.regex.Matcher z = ZYGOTE_RC.matcher(h.path.substring(h.path.lastIndexOf('/') + 1));
      rc.imports.clear();
      RomText.rc(t, h.path, z.matches() && !z.group(1).equals(zygote), rc);
      for (String i : rc.imports) {
        String p = i.replace("${ro.zygote}", zygote);
        if (p.startsWith("/") && !p.contains("$")) f.add(p);
      }
    }
  }

  private static boolean vendorPath(String p) {
    return p.startsWith("/vendor/") || p.startsWith("/odm/") || p.startsWith("/apex/");
  }

  /** 不管名字是不是安卓自带的都要看：媒体、版权这几个，厂商的包里常常是 32 位的 */
  private void read32() throws IOException {
    Set<String> seen = new HashSet<>();
    RomStart start = new RomStart(this);
    for (RomText.Service s : rc.services) {
      if (s.exe.contains("$") || vendorPath(s.exe) || !seen.add(s.unused + s.name + " " + s.exe)) continue;
      Src e = from.open(s.exe);
      if (e == null || !Elf.is(e)) continue;
      Elf x = new Elf(e, false, false);
      if (x.is64 || RomKnow.MUST64.contains(s.exe)) continue;  // 必须 64 位的由 pkg.abi 判
      String what = s.name + "（" + s.exe + "）";
      if (s.name.equals("zygote_secondary") && !s.unused) zygote32 = true;
      if (s.unused || s.name.equals("zygote_secondary") || s.name.startsWith("boringssl_self_test")) apps32.add(what);
      else {
        RomStart.When w = start.when(s);
        String why = "：" + start.why;
        if (w == RomStart.When.BOOT) services32.add(what);
        else (w == RomStart.When.LATER ? later32 : idle32).add(what + why + twin(s, start));
        // 有人来要才起的也停：起来就退出，没写 oneshot 的几秒重来一次
        if (w != RomStart.When.NEVER && RomMounts.script(s.file + " " + s.name)) stop32.add(s.file + " " + s.name);
      }
    }
  }

  /** 同一样东西的 64 位那一份 */
  private String twin(RomText.Service s, RomStart start) throws IOException {
    for (RomText.Service t : rc.services) {
      if (t.unused || !t.name.equals(s.name + "64") && !t.exe.equals(s.exe + "64") || t.exe.contains("$")) continue;
      Src e = from.open(t.exe);
      if (e == null || !Elf.is(e) || !new Elf(e, false, false).is64) continue;
      return "；有 64 位的 " + t.name + (start.when(t) == RomStart.When.BOOT ? "，用它" : "");
    }
    return "";
  }

  private void readApex() throws IOException {
    for (Map.Entry<String, String> one : from.files("apex").entrySet()) {
      String n = one.getValue();
      if (!n.endsWith(".apex") && !n.endsWith(".capex")) continue;
      RomTree.Hit h = from.find(one.getKey());
      String p = h == null ? one.getKey() : h.path;  // 被盖住的和盖住它的是同一个，只算一次
      if (apexes.containsKey(p)) continue;
      apexes.put(p, n.replaceAll("\\.c?apex$", ""));
      part("apex." + n, () -> {
        Src s = tree.open(p);
        if (s == null) return;
        RomZip z = new RomZip(s, g);
        RomZip.Entry e = z.entries.get("apex_manifest.pb");
        if (e == null) throw RomException.broken("APEX 里没有清单");
        PayloadBin.Pb b = new PayloadBin.Pb(z.small(e, 1 << 20));
        while (b.next()) {
          if (b.length() > 256) continue;
          if (b.field == 1) apexes.put(p, b.text());
          else if (b.field == 7 && apexLibs.size() < NAMES) apexLibs.add(b.text());
        }
      });
      if (trouble.remove("apex." + n) != null) badApex.add(p);
    }
  }

  private static void hal(Set<String> to, RomText.Hal h) {
    if (!h.name.startsWith("android.") && !h.format.equals("native") && to.size() < NAMES) to.add(h.name);
  }

  private void readVintf() throws IOException {
    for (Map.Entry<String, String> e : from.files("etc/vintf").entrySet()) {
      if (!e.getValue().endsWith(".xml")) continue;
      String t = from.text(e.getKey());
      if (t == null) continue;
      RomText.Vintf v = RomText.vintf(t, g);
      if (v.matrix) {
        if (!v.level.isEmpty() && levels.size() < 100) levels.add(v.level);
        for (RomText.Hal h : v.hals) hal(matrixHals, h);
      } else if (ndk.size() < 1000) {
        ndk.addAll(v.ndk);
      }
    }
    for (String d : new String[] {"/vendor/etc/vintf", "/vendor/etc/vintf/manifest", "/odm/etc/vintf", "/odm/etc/vintf/manifest"}) {
      for (String n : tree.list(d)) {
        if (!n.endsWith(".xml")) continue;
        String t = tree.text(d + "/" + n);
        if (t == null) continue;
        RomText.Vintf v = RomText.vintf(t, g);
        if (!v.matrix) for (RomText.Hal h : v.hals) hal(vendorHals, h);
      }
    }
  }

  private void readHwsm() throws IOException {
    for (RomRoots.Root r : from.all) {
      String p = r.in("bin/hwservicemanager");
      RomTree.Hit h = p == null ? null : from.find(p);
      if (h != null && h.node.file()) hwsm = h.path;
    }
    for (RomText.Service s : rc.services) hwsmRc |= s.name.equals("hwservicemanager");
  }

  private void readBpf() throws IOException {
    Set<String> dirs = new LinkedHashSet<>();
    dirs.add("etc/bpf");
    for (String n : from.files("etc/bpf").values()) if (!n.contains(".")) dirs.add("etc/bpf/" + n);  // 里面还分目录
    for (RomRoots.Root r : from.all) if (r.sub.startsWith("etc/bpf/")) dirs.add(r.sub);
    if (dirs.size() > 100) throw RomException.big("BPF 的目录太多，不检查");
    for (Map.Entry<String, String> e : from.files(dirs.toArray(new String[0])).entrySet()) {
      String n = e.getValue();
      if (!n.endsWith(".o") && !n.endsWith(".bpf")) continue;
      if (RomKnow.BPF.contains(n.replaceAll("(@.*)?\\.(o|bpf)$", ""))) continue;
      RomTree.Hit h = from.find(e.getKey());
      if (h == null || bpf.containsKey(h.path)) continue;  // 被盖住的和盖住它的是同一个，只算一次
      Src s = tree.open(h.path);
      if (s == null || !Elf.is(s)) continue;
      String hard = "";
      for (String x : new Elf(s, false, true).sections) for (String b : RomKnow.BPF_HARD) if (x.startsWith(b)) hard = x;
      bpf.put(h.path, hard);
    }
  }

  private void readModules() throws IOException {
    for (String d : new String[] {"/vendor_dlkm/lib/modules", "/odm_dlkm/lib/modules", "/vendor/lib/modules", "/system_dlkm/lib/modules"})
      for (String n : tree.list(d)) if (n.endsWith(".ko")) modules++;
  }

  // ---- 库 ----

  /**
   * 安卓 17 起的 libui 只认 gralloc 4、5，我们的 vendor 只有 3，开机时 vinit 把那个判断改掉（vinit.c 的 libui_fix）。
   * 这里照同样的样子找一遍：返回几处，0 是没有这个判断，-1 是有但不认识。两边要一起改。
   */
  static int libuiFix(byte[] b) {
    int callee = 0, hits = 0, ctors = 0, pres = 0;
    for (int i = 4; i + 12 <= b.length; i += 4) {
      if (Src.le32(b, i) != 0x71008c1f) continue;
      int w0 = Src.le32(b, i - 4), w2 = Src.le32(b, i + 4), w3 = Src.le32(b, i + 8);
      if (w0 >>> 26 != 0x25 || (w2 & 0xff00001f) != 0x5400000c) continue;
      int to = i - 4 + (w0 << 6 >> 4);
      if (hits == 6 || hits > 0 && to != callee) return -1;
      callee = to;
      if (w3 == 0x52800200) ctors++;
      else if (w3 >>> 26 == 0x25) pres++;
      else return -1;
      hits++;
    }
    if (hits == 0) return 0;
    return ctors == 0 || pres > 1 ? -1 : hits;
  }

  private void readLibui() throws IOException {
    RomTree.Hit h = from.find("/system/lib64/libui.so");
    byte[] b = h == null ? null : tree.read(h.path, 8 << 20);
    if (b == null) return;
    libui3 = new Elf(Src.of(b), true, false).needed.contains("android.hardware.graphics.mapper@3.0.so");
    libuiPatch = libuiFix(b);
    if (libuiPatch == 0 && has(b, "require_gralloc4_or_newer")) libuiPatch = -1;
  }

  private static boolean has(byte[] b, String s) {
    byte[] w = s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    outer:
    for (int i = 0; i + w.length <= b.length; i++) {
      for (int k = 0; k < w.length; k++) if (b[i + k] != w[k]) continue outer;
      return true;
    }
    return false;
  }

  /** 库名 → 在系统这一边的哪里 */
  private final Map<String, String> index = new HashMap<>();
  private final Map<String, String> vendorIndex = new HashMap<>();

  private void index(Map<String, String> to, String path, String name) throws IOException {
    if (!name.contains(".so") || to.containsKey(name)) return;
    if (to.size() >= 5 * NAMES) throw RomException.big("库太多，不检查");
    to.put(name, path);
  }

  private void readLibs() throws IOException {
    for (Map.Entry<String, String> e : from.files("lib64", "lib64/bootstrap").entrySet()) index(index, e.getKey(), e.getValue());
    for (String d : new String[] {"/vendor/lib64", "/vendor/lib64/hw", "/vendor/lib64/vndk-sp", "/odm/lib64", "/odm/lib64/hw"})
      for (String n : tree.list(d)) index(vendorIndex, d + "/" + n, n);
    Set<String> done = new HashSet<>();
    sfRead = deps(RomKnow.SURFACEFLINGER);
    if (from.find(RomKnow.SURFACEFLINGER) != null) walk(RomKnow.SURFACEFLINGER, done, sfMissing, sfHals, 46, 52);
    int i = 0;
    for (String p : RomKnow.CORE) {
      if (from.find(p) == null) continue;
      (deps(p) ? coreRead : coreSkip).add(p);
      int at = 52 + i++;
      walk(p, done, coreMissing, null, at, at + 1);
    }
    libs = done.size();
  }

  /** 这个程序的依赖读得出来：是 64 位的。32 位的没有读，不能算查过 */
  private boolean deps(String p) throws IOException {
    Src s = from.open(p);
    return s != null && Elf.is(s) && new Elf(s, false, false).is64;
  }

  private void walk(String start, Set<String> done, Map<String, String> missing, Set<String> hals, int pct, int to) throws IOException {
    ArrayDeque<String> q = new ArrayDeque<>();
    q.add(start);
    int n = 0;
    while (!q.isEmpty()) {
      String p = q.poll();
      if (!done.add(p)) continue;
      if (done.size() > 3000) throw RomException.big("要查的库太多");
      if (++n % 20 == 0) pr.step("查画面和框架要的库", Math.min(to, pct + n / 40));
      Src s = from.open(p);
      if (s == null || !Elf.is(s)) continue;
      Elf e = new Elf(s, true, false);
      // 32 位 ARM 的后台程序还能换掉或停掉，由 init.abi32 判；别的处理器的、必须 64 位的才是真的不行
      if (e.machine != 183 && (e.machine != 40 || RomKnow.MUST64.contains(p) || !p.contains("/bin/"))) {
        badAbi.add(p);
        x86 |= e.machine == 62 || e.machine == 3;
      }
      String base = p.substring(p.lastIndexOf('/') + 1);
      if (hals != null && s.size() <= 64 << 20) {
        try (InputStream in = s.stream()) {
          RomText.hals(in, hals, g);
        }
      }
      for (String l : e.needed) {
        String at = index.get(l);
        if (at != null) {
          if (!done.contains(at)) q.add(at);
        } else if (!apexLibs.contains(l) && !missing.containsKey(l)) {
          if (missing.size() >= NAMES) throw RomException.big("要查的库太多");
          missing.put(l, base);
          if (vendorIndex.containsKey(l)) inVendor.add(l);
        }
      }
    }
  }

  // ---- 框架里提到的厂商接口 ----

  private static final long MAX_JARS = 800L << 20;

  private void readJars() throws IOException {
    List<String> l = new ArrayList<>();
    long all = 0;
    Map<String, Long> size = new HashMap<>();
    for (Map.Entry<String, String> e : from.files("framework").entrySet()) {
      if (!e.getValue().endsWith(".jar")) continue;
      RomTree.Hit h = from.find(e.getKey());
      if (h == null || !h.node.file() || size.containsKey(h.path)) continue;
      if (all + h.node.size > MAX_JARS || l.size() >= NAMES) {
        jarsCut = true;
        continue;
      }
      all += h.node.size;
      size.put(h.path, h.node.size);
      l.add(h.path);
    }
    long done = 0;
    for (String p : l) {
      final long before = done, total = Math.max(1, all);
      pr.step("找厂商接口的名字", 65 + (int) (before * 32 / total));
      part("jar." + p, () -> {
        Src s = tree.open(p);
        if (s == null || s.size() < 22) return;
        RomZip z = new RomZip(s, g);
        for (RomZip.Entry e : z.entries.values()) {
          if (!e.name.endsWith(".dex")) continue;
          // 解出来的大小不能信清单，流自己到头就停；上限靠时间
          try (InputStream in = z.stream(e)) {
            RomText.hals(in, jarHals, g);
          }
        }
        jars++;
      });
      jarsCut |= trouble.remove("jar." + p) != null;
      done += size.get(p);
    }
  }
}
