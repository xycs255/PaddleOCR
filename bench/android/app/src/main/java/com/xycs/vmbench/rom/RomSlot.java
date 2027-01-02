package com.xycs.vmbench.rom;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一个厂商包导入后要记住的事。写成系统目录里的 ROM 文件，只记从包里读到的事实（分区、校验、包里有没有某样东西），
 * 不记做法：开机时要怎么挂、写哪些属性，由 {@link #plan} 每次开机现拼，以后改了做法不用重新导入。
 *
 * <p>认的是分区怎么摆，不看牌子。做法有两套：
 * <br>一加、OPPO、realme 的：system、system_ext、product 和一组 my_*，my_* 先挂到 /mnt/vendor 再绑定到根目录（{@link #oplus}）；
 * <br>标准布局：别的都是。系统这边除了那三个，还有别的分区（小米的 mi_ext、三星的 prism、传音的 tr_*、不认识的）就照包里的挂载表
 * 挂上、叠上（{@link RomMounts#place}，ROM 文件里记成 part-at 和 link）。
 *
 * <p>能导入和能开机是两回事：只有真的用不了的才不让导入（{@link #refuse}），别的做不到的写在检查结果里，由用户自己决定要不要试。
 */
public final class RomSlot {
  private static final String HEAD = "vmrom-facts 1";
  /** 原版安卓 14 的 system.img 作为拿 VNDK、hwservicemanager 的来源时，这块盘的名字。不能叫 system，vinit 会把它挂到 /system 上 */
  public static final String VNDK_DISK = "vndksrc";
  /** 「要处理」里导入和开机时会处理的。改这几张名单，报告的三栏和能不能导入跟着一起变，见 {@link #fate} */
  private static final List<String> HANDLED = java.util.Arrays.asList("vndk", "vndk.list", "hwsm", "init.abi32", "prop.path");
  /** 「要处理」里没有动它，先开机看看的。不在这两张名单里的归「处理不了」，多半开不了机，不拦导入 */
  private static final List<String> TRY = java.util.Arrays.asList("pkg.android", "hal.known", "init.critical", "init.reboot");
  /** 「要适配」里开机时会照着做的；别的「要适配」开机才知道 */
  private static final List<String> ADAPTED = java.util.Arrays.asList("pkg.parts", "pkg.blank", "pkg.mounts", "data.crypt", "gap.self");
  /** 「要适配」里现在做不到的 */
  private static final List<String> LACKING = java.util.Arrays.asList("pkg.disks", "gap.none", "prop.place");
  /** 上面这些里结果至少是黄的 */
  private static final List<String> TOLD = java.util.Arrays.asList("gap.none", "pkg.odd", "prop.place");
  /** 有一条「现在补不了」就可能不能导入的：处理器不对、块太大，怎么处理都用不了。见 {@link #refuse} */
  private static final List<String> HARD = java.util.Arrays.asList("pkg.abi", "pkg.block");

  static final class Part {
    final String name;
    final long size;
    /** 包里写的校验；没写的是空的，导入时算出来再填，见 {@link RomUnpack}。没填上的在 ROM 文件里记成一个减号 */
    volatile String sha;

    Part(String name, long size, String sha) {
      this.name = name;
      this.size = size;
      this.sha = sha;
    }
  }

  /** 不能导入的原因；null = 可以 */
  public final String why;
  /** 不能导入时，包里挂载表的原文。只在刚查完时有，不写进 ROM 文件 */
  String table = "";
  /** 按挂盘的顺序：system、system_ext、product，然后 my_* */
  final List<Part> parts = new ArrayList<>();
  /** 包里没有、开机时放空目录的 */
  final List<String> blank = new ArrayList<>();
  /** 别的事实。同一个名字可以有几行（group、passwd） */
  final Map<String, List<String>> facts = new LinkedHashMap<>();

  /** 标准布局在界面和日志里怎么说 */
  static final String STANDARD = "系统这边只有 system、system_ext、product";
  /** 安卓自己读组件名单（component-override）的目录：OPLUS 的写在 my_company 里，标准布局的写在找得到的第一个里，记成 sysconfig */
  static final String OPLUS_SYSCONFIG = "/mnt/vendor/my_company/etc/sysconfig";
  private static final String[] SYSCONFIG = {"/product/etc/sysconfig", "/system_ext/etc/sysconfig", "/system/etc/sysconfig"};

  /** 刚查完时才有：开机不用、也会留下的分区 → 大约多大；检查时因为放不下没留的有多少字节。不写进 ROM 文件 */
  private final Map<String, Long> spare = new TreeMap<>();
  private long missed;

  private RomSlot(String why) {
    this.why = why;
  }

  /**
   * 一加、OPPO、realme 的布局。不是的就是标准布局：只写安卓自己认的东西，写死给 OPLUS 的（功能开关、停包名单、触感、壁纸……）一样也不带。
   * 从分区的名字看，不另外记：以前导入的 ROM 文件里没有布局这一行，它们都是 my_* 的。
   */
  public boolean oplus() {
    if (!blank.isEmpty()) return true;
    for (Part p : parts) if (p.name.startsWith("my_")) return true;
    return false;
  }

  /**
   * 厂商系统的内核命令行另外加的。密度：一加的系统我们写了 ro.soc.model=vsoc_arm64，它的画面合成就改看 androidboot.lcd_density，不给会按 280 算。
   * 中间两个是一加自己留的，别家的不给：第一次开机不先把应用都编译一遍，不进开机向导。堆：模拟器的 vendor 开机时把 Java 堆压到 192 MB，厂商系统是按 512 MB 做的。
   * 最后一个（补丁 0143）：一加的系统服务要列 cpufreq 目录，没有就崩；别家的多一个目录也没有坏处。这个数只用来显示
   */
  public List<String> bootArgs(int dpi) {
    List<String> l = new ArrayList<>();
    l.add("androidboot.lcd_density=" + dpi);
    if (oplus()) {
      l.add("androidboot.skip_dex2oat=1");
      l.add("androidboot.oplus_skipguide=true");
    }
    l.add("androidboot.dalvik.vm.heapsize=512m");
    l.add("um_cpu_policy=4320000");
    return l;
  }

  // ---- 从检查结果来 ----

  static RomSlot of(RomFacts f, RomReport r) throws IOException {
    String why = refuse(f, r);
    RomSlot s = new RomSlot(why);
    if (why != null) {
      s.table = f.tableText.toString();
      return s;
    }
    Map<String, Part> my = new TreeMap<>();
    for (RomPackage.Part p : f.pkg.parts.values())
      if (f.used(p)) my.put(p.name, new Part(p.name, p.size, p.sha == null ? "" : RomExtract.hex(p.sha)));
    for (String n : new String[] {"system", "system_ext", "product"}) if (my.containsKey(n)) s.parts.add(my.remove(n));
    s.parts.addAll(my.values());
    s.blank.addAll(f.blank);
    s.put("id", f.pkg.id);
    s.put("name", r.system);
    s.put("model", r.model);
    s.put("sdk", "" + r.sdk);
    s.put("result", r.result.name());
    StringBuilder fix = new StringBuilder();
    for (RomReport.Item i : r.items) if (i.state == RomReport.State.FIX) fix.append(fix.length() == 0 ? "" : ",").append(i.id);
    if (fix.length() > 0) s.put("fix", fix.toString());
    // init 从哪个目录找 APEX；要补的 VNDK 也放那里
    s.put("apexdir", f.tree.list("/system_ext/apex").isEmpty() ? "/system/apex" : "/system_ext/apex");
    boolean has = false;
    StringBuilder vndk = new StringBuilder();
    for (String a : f.apexes.values()) {
      has |= a.equals("com.android.vndk.v" + RomKnow.VNDK);
      if (a.startsWith("com.android.vndk.v")) vndk.append(vndk.length() == 0 ? "" : ",").append(a.substring(18));
    }
    s.put("vndk", vndk.length() == 0 ? "none" : vndk.toString());
    if (!has) s.put("need-vndk", RomKnow.VNDK);
    if (!f.ndk.contains(RomKnow.VNDK)) s.put("need-vendor-ndk", RomKnow.VNDK);
    // 比 my_company 还后读的只有它；有的话我们写的属性可能被它盖掉，开机日志里要说
    if (f.tree.find("/my_product/special/build.prop") != null) s.put("special", "1");
    if (!f.overlays.isEmpty()) s.put("product-overlay", String.join(",", f.overlays));
    RomMounts m = f.layers();
    StringBuilder cant = new StringBuilder();
    for (RomReport.Item i : r.items) if (i.state == RomReport.State.CANNOT) cant.append(cant.length() == 0 ? "" : ",").append(i.id);
    if (cant.length() > 0) s.put("cannot", cant.toString());
    for (String l : m.place) s.put("part-at", l);
    for (String l : m.link) s.put("link", l);
    for (String l : m.at) s.put("mount", l);
    for (String l : m.over) s.put("overlay", l);
    for (String l : f.initOverlays) s.put("init-overlay", l);
    if (f.props.containsKey("ro.oplus.pipeline.region")) s.put("region", f.props.get("ro.oplus.pipeline.region"));
    for (String l : m.left) s.put("unmounted", l);
    for (String l : m.cant) s.put("unmounted", l);
    if (!s.oplus()) {
      for (String l : m.plain) s.put("unmounted", l);
      for (String l : m.holes) s.put("unmounted", l);
      for (String d : SYSCONFIG) if (!s.facts.containsKey("sysconfig") && !f.tree.list(d).isEmpty()) s.put("sysconfig", d);
    }
    for (String l : f.stop32) s.put("stop32", l);
    for (String l : RomProps.scan(f)) s.put("prop-path", l);
    s.ids("group", f.tree.text("/vendor/etc/group"), 3);
    s.ids("passwd", f.tree.text("/vendor/etc/passwd"), 4);
    String p = s.plan(true, true);  // 最多能有多长
    for (String k : new String[] {"overlay", "stop32"}) {  // 放不下的从后面丢，写进没有照做的里
      List<String> l = s.facts.get(k), out = new ArrayList<>();
      while (long_(p) && l != null && !l.isEmpty()) {
        out.add(0, l.remove(l.size() - 1).split(" ")[k.equals("overlay") ? 0 : 1]);
        p = s.plan(true, true);
      }
      if (l != null && l.isEmpty()) s.facts.remove(k);
      for (String x : out) s.put("unmounted", x + "（挂载清单放不下）");
    }
    if (long_(p)) {
      s = new RomSlot("要挂的东西太多：挂载清单 " + p.split("\n").length + " 行、" + p.length() / 1024 + " KB，最多 256 行、64 KB");
      s.table = f.tableText.toString();
    }
    return s;
  }

  /** rom.h 的 ROM_LINES、ROM_BYTES */
  private static boolean long_(String plan) {
    return plan.split("\n").length > 256 || plan.length() > 64 << 10;
  }

  /**
   * 查出来的一条归哪一栏；和导入没关系的（没问题、说明）是 null。「处理不了」的多半开不了机，但只有 {@link #hard} 的那几条不让导入。
   */
  static RomReport.Fate fate(RomReport.Item i) {
    switch (i.state) {
      case CANNOT:
        return RomReport.Fate.NO;
      case FIX:
        return HANDLED.contains(i.id) ? RomReport.Fate.SELF : TRY.contains(i.id) ? RomReport.Fate.BOOT : RomReport.Fate.NO;
      case ADAPT:
        return ADAPTED.contains(i.id) ? RomReport.Fate.SELF : LACKING.contains(i.id) ? RomReport.Fate.NO : RomReport.Fate.BOOT;
      case UNSURE:
        return i.id.equals("pkg.parts") ? RomReport.Fate.NO : RomReport.Fate.BOOT;  // 少了分区，App 补不出来
      default:
        return null;
    }
  }

  /** 状态只是「要适配」、结论却不能是绿的 */
  static boolean told(RomReport.Item i) {
    return i.state == RomReport.State.ADAPT && TOLD.contains(i.id);
  }

  /** 有这一条就不能导入 */
  static boolean hard(RomReport.Item i) {
    return i.state == RomReport.State.CANNOT && HARD.contains(i.id);
  }

  /** 真的用不了的才写在这里：一句话说清是什么包、要换成什么。会不会开不了机不是理由 */
  private static String refuse(RomFacts f, RomReport r) {
    for (RomReport.Item i : r.items) {
      if (!hard(i)) continue;
      if (i.id.equals("pkg.block")) return "这个包是给 16 KB 内核做的，虚拟机挂不上，请换成 4 KB 的包";
      if (!f.badAbi.isEmpty() && Collections.disjoint(f.badAbi, RomKnow.MUST64)) continue;  // 混进来一个别的程序，不等于整个系统都是
      return f.x86 || String.join(" ", i.evidence).contains("x86") ? "这是 x86 处理器用的系统，请换成 arm64 的包" : "这个系统不是 64 位的（arm64），请换成 arm64 的包";
    }
    if (f.hollow()) return "system 分区里没有安卓系统，请重新下载";
    if (f.sdk > 0 && f.sdk < 29) return "这是安卓 9 或更早的系统，太旧了，请换成安卓 10 或更新的包";
    for (RomPackage.Part p : f.pkg.parts.values()) {
      if (!f.used(p)) continue;
      if (RomFacts.cut(p)) return "分区 " + p.name + " 的镜像不完整，请重新下载";
      if (p.fs == null || p.src == null) return "分区 " + p.name + " 读不出来" + (p.why == null ? "" : "：" + RomReport.plain(p.why));
    }
    if (f.pkg.partial && !f.lack.isEmpty()) return "这个包只带要更新的分区，缺 " + RomFacts.some(f.lack, 6) + "，请换成完整的包";
    return null;
  }

  /**
   * 厂商给自己加的用户组（vendor_*，编号在安卓留给 vendor 的 2900–2999、5000–5999 里）。system 里的权限表会用到，
   * 我们的 vendor 里没有：认不出的组会让应用起不来。只要名字和编号，别的不抄
   */
  private void ids(String what, String text, int fields) {
    if (text == null) return;
    for (String l : text.split("\n")) {
      String[] w = l.trim().split(":", -1);
      if (w.length < fields || !w[0].matches("vendor_[a-z0-9_]{1,24}") || !w[2].matches("29\\d\\d|5\\d\\d\\d")) continue;
      List<String> have = facts.get(what);
      if (have != null && have.size() >= 64) return;
      if (what.equals("group")) put(what, w[0] + "::" + w[2] + ":");
      else if (w[3].matches("29\\d\\d|5\\d\\d\\d")) put(what, w[0] + "::" + w[2] + ":" + w[3] + "::/:/bin/sh");
    }
  }

  private void put(String k, String v) {
    facts.computeIfAbsent(k, x -> new ArrayList<>()).add(RomReport.plain(v));
  }

  // ---- ROM 文件 ----

  public String text() {
    StringBuilder b = new StringBuilder(HEAD).append('\n');
    for (Part p : parts) b.append("part ").append(p.name).append(' ').append(p.size).append(' ').append(p.sha.isEmpty() ? "-" : p.sha).append('\n');
    for (String n : blank) b.append("blank ").append(n).append('\n');
    for (Map.Entry<String, List<String>> e : facts.entrySet()) for (String v : e.getValue()) b.append(e.getKey()).append(' ').append(v).append('\n');
    return b.append("end\n").toString();
  }

  /** 读回 ROM 文件。看不懂、没写完是 null */
  public static RomSlot parse(String text) {
    RomSlot s = new RomSlot(null);
    String[] l = text.split("\n");
    if (!l[0].equals(HEAD) || !l[l.length - 1].equals("end")) return null;
    for (int i = 1; i < l.length - 1; i++) {
      String[] w = l[i].split(" ", 2);
      if (w.length < 2) return null;
      if (w[0].equals("part")) {
        String[] p = w[1].split(" ");
        if (p.length != 3 || !p[0].matches("[a-z0-9_]{1,40}") || !p[1].matches("\\d{1,15}") || !p[2].matches("[0-9a-f]{64}|-")) return null;
        s.parts.add(new Part(p[0], Long.parseLong(p[1]), p[2].equals("-") ? "" : p[2]));
      } else if (w[0].equals("blank")) {
        if (!w[1].matches("my_[a-z0-9_]{1,37}")) return null;
        s.blank.add(w[1]);
      } else {
        s.put(w[0], w[1]);
      }
    }
    return s.parts.isEmpty() ? null : s;
  }

  String fact(String k) {
    List<String> l = facts.get(k);
    return l == null ? "" : l.get(0);
  }

  List<String> all(String k) {
    return facts.getOrDefault(k, Collections.emptyList());
  }

  List<String> overlays(List<String> left) {
    List<String> homes = homes(places(), links());
    if (!oplus()) return RomMounts.asWritten(all("overlay"), homes);
    return RomMounts.todo(all("overlay"), all("init-overlay"), fact("region"), left, homes);
  }

  /**
   * 另外要挂的分区，「名字 挂在哪 must|may」。每一块盘都要有去处：main() 会把清单没提到的挂到根目录下同名的地方，没有那个目录就停机。
   * 所以记录里没有写、写得不合规矩的，都放到 /mnt/vendor 下面
   */
  List<String> places() {
    List<String> l = new ArrayList<>();
    for (Part p : parts) {
      if (!RomKnow.optional(p.name)) continue;
      String at = p.name + " /mnt/vendor/" + p.name + " may";
      for (String x : all("part-at")) if (x.startsWith(p.name + " ") && RomMounts.placed(x)) at = x;
      l.add(at);
    }
    return l;
  }

  private List<String> links() {
    List<String> l = new ArrayList<>(), at = homes(places(), Collections.emptyList());
    for (String x : all("link")) if (RomMounts.linked(x, at)) l.add(x);
    return l;
  }

  /** 这些分区的内容在哪几处看得到 */
  static List<String> homes(List<String> places, List<String> links) {
    List<String> l = new ArrayList<>();
    for (String x : places) l.add(x.split(" ")[1]);
    for (String x : links) l.add(x.split(" ")[1]);
    return l;
  }

  // ---- 给别处用的 ----

  /** 分区的名字，按挂盘的顺序。第一个是 system */
  public List<String> names() {
    List<String> l = new ArrayList<>();
    for (Part p : parts) l.add(p.name);
    return l;
  }

  /** 这个分区的镜像应该多大 */
  public long size(String name) {
    for (Part p : parts) if (p.name.equals(name)) return p.size;
    return -1;
  }

  public long bytes() {
    long n = 0;
    for (Part p : parts) n += p.size;
    return n;
  }

  // ---- 开机不用、只是留着的分区，见 RomStage.MORE ----

  /** 检查完：包里另外还有哪些。from 是解开它的那个，直接查的是 null */
  void spare(RomPackage p, RomStage from) {
    for (RomPackage.Part x : p.parts.values()) if (x.size > 0 && x.raw != null && size(x.name) < 0) spare.put(RomName.tidy(x.name), x.size);
    for (Map.Entry<String, List<Bag.Item>> e : p.loose.entrySet()) {
      long n = 0;
      for (Bag.Item i : e.getValue()) n += Math.max(0, i.size);
      spare.put(e.getKey(), n);
    }
    if (from == null) return;
    spare.putAll(from.kept);
    missed = from.missed();
    for (Map.Entry<String, String> e : from.lost.entrySet()) lost(e.getKey(), e.getValue());
  }

  /** 名字 → 大约多大 */
  public Map<String, Long> spare() {
    return Collections.unmodifiableMap(spare);
  }

  public long spareBytes() {
    long n = 0;
    for (long x : spare.values()) n += x;
    return n;
  }

  /** 手机放不下、检查时就没留的有多少字节。0 是都能留 */
  public long missed() {
    return missed;
  }

  void lost(String part, String why) {
    for (String x : all("lost")) if (x.startsWith(part + " ")) return;
    put("lost", part + " " + why);
  }

  /** 导入完记下留了哪些：名字 → 「大小 校验」 */
  void kept(String how, Map<String, String> l) {
    facts.remove("more");
    facts.remove("keep");
    put("more", how);
    for (Map.Entry<String, String> e : l.entrySet()) put("keep", e.getKey() + " " + e.getValue());
    List<String> bad = facts.remove("lost");  // 上一次没留成、这次成了的；自己选了不留的也不用说
    if (bad != null && !how.equals("lean")) for (String x : bad) if (!l.containsKey(x.split(" ")[0])) put("lost", x);
  }

  /** 导入时怎么留的：all、lean（只要开机用的）、short（放不下）；空的是 v188 以前导入的，没有留 */
  public String keeps() {
    return fact("more");
  }

  /** 留下了哪些 */
  public List<String> keptNames() {
    List<String> l = new ArrayList<>();
    for (String x : all("keep")) l.add(x.split(" ")[0]);
    return l;
  }

  /** 没留下的 → 原因 */
  public Map<String, String> lostParts() {
    Map<String, String> m = new TreeMap<>();
    for (String x : all("lost")) m.put(x.split(" ", 2)[0], x.substring(x.indexOf(' ') + 1));
    return m;
  }

  /** 给人看的名字，比如「CPH2649 · ColorOS / OxygenOS / realme UI 16.0.7」。没有括号：说明里从括号起是另一段 */
  public String title() {
    String s = (fact("model") + " · " + fact("name")).replaceAll("[（）()\\p{Cntrl}]", " ").replaceAll("^ · | · $", "").trim();
    return s.isEmpty() ? "厂商系统" : s.length() > 60 ? s.substring(0, 60).trim() : s;
  }

  public int sdk() {
    return fact("sdk").matches("\\d{1,4}") ? Integer.parseInt(fact("sdk")) : 0;
  }

  /**
   * 标准布局在手机上走到过哪，都是魅族 22 的 Flyme：v171 头一次卡在引导的指纹那页，后来进了桌面；v173 引导走得完，常驻的 starrynet
   * 因为没有蓝牙适配器一直崩；v174 进桌面、没再反复崩，触感会振（用户确认）。只有这一个机型、一个版本，还有不好用的地方，
   * 所以结论照旧不保证，也没写进 {@link RomKnow#BOOTED}（那张表按一加的布局说话）。
   */
  static final String SEEN = "在手机上只有魅族 22 的 Flyme（安卓 16）到过桌面，还有不好用的地方";

  /** 开机日志里写的一行，看日志时知道是什么包 */
  public String note() {
    List<String> left = new ArrayList<>(all("unmounted")), todo = overlays(left);
    return "厂商包 " + title() + "，API " + sdk() + "，" + parts.size() + " 个分区" + (places().isEmpty() ? oplus() ? "" : "，标准布局（" + SEEN + "）" : "，另外挂上 " + more() + "（这种布局没在手机上试过）") + (blank.isEmpty() ? "" : "，按空的算 " + String.join("、", blank))
        + "，检查结果 " + fact("result").toLowerCase(Locale.ROOT) + "（" + fact("fix") + "），包里的 VNDK " + fact("vndk")
        + (facts.containsKey("cannot") ? "，补不了的 " + fact("cannot") : "") + (facts.containsKey("special") ? "，有 my_product/special（我们写的属性可能被它盖掉）" : "")
        + (facts.containsKey("product-overlay") ? "，有 " + fact("product-overlay") + "（由它自己的 init 叠）" : "")
        + (facts.containsKey("init-overlay") ? "，它自己的 init 会叠 " + facts.get("init-overlay").size() + " 处" : "")
        + (todo.isEmpty() ? "" : "，照挂载表由 vinit 叠 " + todo.size() + " 处") + (left.isEmpty() ? "" : "，挂载表里没有照做的 " + RomFacts.some(left, 6))
        + (facts.containsKey("stop32") ? "，停掉 32 位的 " + RomFacts.some(facts.get("stop32"), 6) : "") + gapNote();
  }

  /** 谷歌的三个和 my_* 以外还挂了哪几个 */
  String more() {
    List<String> l = new ArrayList<>();
    for (String x : places()) l.add(x.split(" ")[0]);
    return RomFacts.some(l, 6);
  }

  private String gapNote() {
    List<String> did = new ArrayList<>(), not = new ArrayList<>();
    for (RomProps.Gap g : RomProps.gaps(all("prop-path"))) (g.to == null ? not : did).add(g.name + "=" + g.had);
    return (did.isEmpty() ? "" : "，指到没有的文件、改掉的属性 " + RomFacts.some(did, 6)) + (not.isEmpty() ? "" : "，指到没有的文件、没有改的属性 " + RomFacts.some(not, 6));
  }

  // ---- 每一处改动和来由 ----

  /** 从这个包里看出来的、要另外写的属性。和 {@link #PROPS} 重的不在里面。写日志、列改动清单时用 */
  public List<RomFix> found() {
    List<RomFix> l = new ArrayList<>();
    for (RomProps.Gap g : RomProps.gaps(all("prop-path"))) if (g.to != null && !g.fixed) l.add(g.fix());
    return l;
  }

  /** 开机时会改的每一处，带来由。和 {@link #plan(boolean, boolean)} 一一对得上 */
  public List<RomFix> fixes(boolean lean, boolean few) {
    return fixes(lean, few, Collections.emptySet());
  }

  /** skip 这里只认 {@link #NO_TRUTH}：那几条又算减负的 */
  public List<RomFix> fixes(boolean lean, boolean few, java.util.Set<String> skip) {
    return RomFixes.of(this, found(), lean, few, !skip.contains(NO_TRUTH));
  }

  /** 属性指到了没有的文件、又拿不准能不能改的：「名字=包里的值」。试开机看到有程序因为打不开这个文件崩了，可以试着清空，先问 {@link RomProps#mayTouch} */
  public List<String> propGaps() {
    List<String> l = new ArrayList<>();
    for (RomProps.Gap g : RomProps.gaps(all("prop-path"))) if (g.to == null) l.add(g.name + "=" + g.had);
    return l;
  }

  /**
   * 开机时给 vinit 的挂载清单（/rom/plan，格式见 android/vinit/rom.h）。
   *
   * <p>属性写进 my_company/build.prop：OPLUS 的 init 在 system、vendor、product 之后还要读一串 my_*，my_company 差不多最后，
   * 官方 OTA 包里又没有它。命令行里的 vm.prop.* 由 vinit 接在最后，比这里的还大。
   *
   * <p>标准布局另有一份，见 {@link #standard}。
   *
   * <p>挂载表里的叠加只写它自己的 init 不会做的（{@link RomMounts#todo}），排在 my_* 挂好以后、改别的东西以前，先后照表里的。
   *
   * <p>lean = 开发者选项「厂商系统减负」：{@link #LEAN_PROPS}、停掉 {@link #APPS_OFF}。关掉就没有这些，只留 {@link #TRUTH}：那几样是
   * 因为没有这个硬件，不是少干点活，减负开着关着都一样。
   */
  public String plan(boolean lean) {
    return plan(lean, false);
  }

  /** few = 开发者选项「厂商系统：同时收广播的应用减半」，和 lean 各管各的，见 {@link RomCalm#FEW} */
  public String plan(boolean lean, boolean few) {
    return plan(lean, few, Collections.emptySet());
  }

  /** 放进 skip 里：不带 {@link #COMPONENTS_OFF}、{@link #STANDARD_OFF}。只给开发者选项用，看「自己试」能不能自己找回来 */
  public static final String NO_STOPS = "component:*";

  /** 附加内核参数里写它：{@link #TRUTH} 又跟着减负走（v187 的样子），vinit 也不看是不是全黑（gpu_look_rc）。v188 的退路，只有这一个 */
  public static final String BASE_OFF_ARG = "vm.base=0";
  /** 放进 skip 里：{@link #BASE_OFF_ARG} 的前一半 */
  public static final String NO_TRUTH = "truth:*";

  /** skip = 用户关掉的 {@link RomFix#id}，只对 {@link RomFix#canTurnOff} 的有用；另外只认 {@link #NO_STOPS}、{@link #NO_TRUTH} */
  public String plan(boolean lean, boolean few, java.util.Set<String> skip) {
    if (!oplus()) return standard(lean, few, skip);
    StringBuilder b = new StringBuilder("vmrom 1\n");
    List<String> my = new ArrayList<>();
    for (Part p : parts) if (p.name.startsWith("my_")) {
      my.add(p.name);
      b.append("disk ").append(p.name).append(" /mnt/vendor/").append(p.name).append('\n');
    }
    for (String n : blank) {
      my.add(n);
      b.append("empty /mnt/vendor/").append(n).append('\n');
    }
    Collections.sort(my);
    for (String n : my) b.append("bind /mnt/vendor/").append(n).append(" /").append(n).append('\n');
    common(b);
    for (String p : PROPS) b.append("prop ").append(p).append('\n');
    for (String p : LEAN_PROPS) if (takes(p, lean, skip)) b.append("prop ").append(p).append('\n');
    for (RomFix x : found()) if (!skip.contains(x.id())) b.append("prop ").append(x.key).append('=').append(x.value).append('\n');
    b.append("file /mnt/vendor/my_company/etc/extension/com.vm.oplus-feature.xml ").append(features()).append('\n');
    for (String f : DISPLAY_OFF) b.append("feature-off ").append(DISPLAY_TABLE).append(' ').append(f).append('\n');
    b.append("haptics ").append(WAVES).append(' ').append(String.join(" ", HAPTICS)).append('\n');
    if (!skip.contains(NO_STOPS)) b.append("file /mnt/vendor/my_company/etc/sysconfig/com.vm.components.xml ").append(components(COMPONENTS_OFF)).append('\n');
    List<String> apps = new ArrayList<>();
    for (String a : APPS_OFF) if (takes(a, lean, skip)) apps.add(a);
    if (!apps.isEmpty()) b.append("file /mnt/vendor/my_company/etc/config/com.vm.apps.xml ").append(off(apps.toArray(new String[0]))).append('\n');
    b.append("file /mnt/vendor/my_company/etc/config/com.vm.net.xml ").append(off(new String[] {PORTAL_OVERLAY})).append('\n');
    // 默认壁纸是 60 帧的 10 位视频，这里只能用处理器解，进桌面就占几个核。厂商自己的规矩：有这个目录就用静态图（还是它自己的那张）
    b.append("file /mnt/vendor/my_company/decouping_wallpaper/default/vm 1\n");
    for (String f : BLANK_FILES) b.append("blank ").append(f).append('\n');
    for (String f : WAIT_BLANK) if (takes(f, lean, skip)) b.append("blank ").append(f).append('\n');
    List<String> group = new ArrayList<>(facts.getOrDefault("group", Collections.emptyList())),
        user = new ArrayList<>(facts.getOrDefault("passwd", Collections.emptyList()));
    for (String[] d : GROUPS) {
      if (named(group, d[0]) || named(user, d[0])) continue;
      group.add(d[0] + "::" + d[1] + ":");
      user.add(d[0] + "::" + d[1] + ":" + d[1] + "::/:/bin/sh");
    }
    for (String l : group) b.append("group ").append(l).append('\n');
    for (String l : user) b.append("passwd ").append(l).append('\n');
    RomCalm.plan(b, lean, few);
    return b.append("end\n").toString();
  }

  /** 减负那几张表里的一条这次写不写。先后不动：减负开着时，清单和 v187 一字不差 */
  private static boolean takes(String x, boolean lean, java.util.Set<String> skip) {
    return lean || TRUTH.contains(x) && !skip.contains(NO_TRUTH);
  }

  /** 两种布局都一样的：另外要挂的分区、叠加、停掉 32 位的服务、补 VNDK */
  private void common(StringBuilder b) {
    for (String l : places()) b.append("part ").append(l).append('\n');
    for (String l : links()) b.append("link ").append(l).append('\n');
    for (String l : overlays(new ArrayList<>())) b.append("overlay ").append(l).append('\n');
    for (String l : all("stop32")) if (RomMounts.script(l)) b.append("disable ").append(l).append('\n');
    if (facts.containsKey("need-vndk"))
      b.append("apex ").append(VNDK_DISK).append(" /system/apex/com.android.vndk.current.apex ").append(fact("apexdir").equals("/system/apex") ? "/system/apex" : "/system_ext/apex")
          .append(" com.android.vndk.v").append(RomKnow.VNDK).append(".apex\n");
    if (facts.containsKey("need-vendor-ndk")) b.append("vendor-ndk ").append(RomKnow.VNDK).append('\n');
  }

  /**
   * 标准布局的清单。三个分区由 vinit 照原版的办法挂，这里只写改动；第二行 layout standard 让 vinit 换一套做法（rom.h 的 rom_std）：
   *
   * <p>属性接在 /product/etc/build.prop 的一份拷贝后面，再绑回去。安卓 13 到 16 的 init（PropertyLoadBootDefaults）把各分区的 build.prop
   * 依次读进一张表再一起设，同名的后读的算，ro.* 也一样；product 是最后一个。厂商自己改过 init、在它后面还读别的，就可能盖过我们的，开机后 getprop 看得出来。
   *
   * <p>小文件只有组件名单一种（{@link #SYSCONFIG}，安卓自己的格式）。OPLUS 专用的一行也没有，vinit 也不做亮度补丁、性能库替身那几样。
   */
  private String standard(boolean lean, boolean few, java.util.Set<String> skip) {
    StringBuilder b = new StringBuilder("vmrom 1\nlayout standard\n");
    common(b);
    for (String p : standardProps()) b.append("prop ").append(p).append('\n');
    for (String p : STANDARD_LEAN) if (takes(p, lean, skip)) b.append("prop ").append(p).append('\n');
    for (RomFix x : found()) if (!skip.contains(x.id())) b.append("prop ").append(x.key).append('=').append(x.value).append('\n');
    for (String l : all("group")) b.append("group ").append(l).append('\n');
    for (String l : all("passwd")) b.append("passwd ").append(l).append('\n');
    if (!sysconfig().isEmpty() && !skip.contains(NO_STOPS)) b.append("file ").append(sysconfig()).append("/com.vm.components.xml ").append(components(STANDARD_OFF)).append('\n');
    RomCalm.plan(b, lean, few, sysconfig(), RomCalm.standard());
    return b.append("end\n").toString();
  }

  /** 组件名单放哪；没有地方放是空串 */
  String sysconfig() {
    return oplus() ? OPLUS_SYSCONFIG : java.util.Arrays.asList(SYSCONFIG).contains(fact("sysconfig")) ? fact("sysconfig") : "";
  }

  /**
   * 再带上自己试出来的改动（{@link RomAdapt}）：off = 不启动的组件「包名 类名」，props = 「名字=值」，接在最后，盖得过前面写的。
   * 两个都空就和上面的一字不差。skip 同上。名字不对的跳过；放不下（rom.h 的 ROM_LINES、ROM_BYTES）就都不带，不能让清单整份作废。
   */
  public String plan(boolean lean, boolean few, java.util.Set<String> skip, List<String> off, List<String> props) {
    return plan(lean, few, skip, off, props, new ArrayList<>());
  }

  /** 再带上要给用户放回去的整个包（{@link RomAdapt#backs}，rom.h 的 app-back，最多 8 个）。没有就和上面的一字不差 */
  public String plan(boolean lean, boolean few, java.util.Set<String> skip, List<String> off, List<String> props, List<String> back) {
    String base = plan(lean, few, skip);
    StringBuilder b = new StringBuilder(base.substring(0, base.length() - "end\n".length())), c = new StringBuilder();
    for (String p : props) if (p.matches("[A-Za-z0-9_.-]{1,80}=[ -~]{0,90}")) b.append("prop ").append(p).append('\n');
    for (String o : off)
      if (o.matches("[A-Za-z0-9_.]{1,150} [A-Za-z0-9_.$]{1,200}"))
        c.append("<component-override package=\"").append(o.replace(" ", "\"><component class=\"")).append("\" enabled=\"false\"/></component-override>");
    if (c.length() > 0 && !sysconfig().isEmpty()) b.append("file ").append(sysconfig()).append("/com.vm.adapt.xml <config>").append(c).append("</config>\n");
    int n = 0;
    for (String p : back) if (n < 8 && p.matches("[A-Za-z0-9_]{1,80}(\\.[A-Za-z0-9_]{1,80})+") && p.length() <= 150 && ++n > 0) b.append("app-back ").append(p).append('\n');
    String s = b.append("end\n").toString();
    return s.split("\n").length > 256 || s.length() > 64 << 10 ? base : s;
  }

  private static boolean named(List<String> l, String name) {
    for (String s : l) if (s.startsWith(name + ":")) return true;
    return false;
  }

  /** 要从原版安卓 14 的 system.img 里拿 VNDK */
  boolean needsVndk() {
    return facts.containsKey("need-vndk");
  }

  /** 系统里没有 hwservicemanager，开机时 vinit 自己看出来、自己补（rom.h 的 rom_hidl()），计划里不写 */
  boolean needsHidl() {
    return java.util.Arrays.asList(fact("fix").split(",")).contains("hwsm");
  }

  /** 要不要拿原版安卓 14 的 system.img 当一块盘 */
  public boolean needsBase() {
    return needsVndk() || needsHidl();
  }

  /** 权限表里用到、不能没有的两个组。编号和 OPLUS 的 vendor 一样 */
  private static final String[][] GROUPS = {{"vendor_launcher", "2988"}, {"vendor_saures", "2989"}};

  /**
   * 要关掉的功能：打开的话，系统服务的显示线程会去问画面合成，画面合成又一直等高通屏幕的颜色服务，我们没有这个服务，
   * 五分钟后看门狗就把整个系统重启。厂商后读的分区说了算，my_company 差不多最后（后面还有 my_engineering 和
   * my_product/special）。没有这些功能的包写了也没有影响；包里真有 my_company 时 vinit 放不进去，会在日志里说。
   */
  static final String[] FEATURES_OFF = {
      "oplus.software.display.color_space_support", "oplus.software.display.truecolor_eyes_protection_2.0_enable", "oplus.software.display.game_color_space_support",
      // 不要加 oplus.software.display.colormode_support：设置、SystemUI、护眼都看它。sharpness_switch 加了也没有用：它只藏掉设置里的开关，
      // 系统服务每次开机照样把清晰度打开。清晰度要在画面合成自己的表里关，见 DISPLAY_OFF
      // 手机之间用蓝牙直接通话。我们没有蓝牙，电话进程一建它就碰到空的蓝牙适配器，剩下半个对象
      "oplus.software.radio.networkless_support", "oplus.software.radio.networkless_sms_support",
      // 虚拟基带：com.oplus.subsys 里的 DmtpClient 每 3 秒找一次 IDmtpService，没有次数上限；它只看这个特性，为假就不建线程。那个包不能停，别人在等它
      "oplus.software.radio.virtualmodem_support"};

  /** 画面合成（surfaceflinger）开机时照这份表决定装哪些功能。rom.h 只认这一份（ROM_FEATURES），改了两边一起改 */
  static final String DISPLAY_TABLE = "/my_product/vendor/etc/multimedia_display_feature_config.xml";

  /**
   * 在那份表里关掉的。清晰度（Sharpness）：离开它名单上的应用（YouTube、抖音这些）的播放画面时，不管之前开没开成，都要去找高通屏幕的颜色服务
   * IDisplayColorFeature，用的是「一直等到有」的那种找法，所以从那一刻等到关机（v168 日志 18:22:24.860 起，每秒一回）。等的是厂商自己的
   * 四个后台线程之一，不挡合成，但排在同一个线程上的别的显示功能也跟着停。它调的是真机屏幕的硬件，这里关了没有损失。
   * 表里没有这一项的（PLR110 就没有）、本来就关着的，vinit 看了内容就不动。
   */
  static final String[] DISPLAY_OFF = {"Sharpness"};

  /** 厂商自己那些触感的波形表，系统和 vinit 都读它。rom.h 只认这一份（ROM_WAVES） */
  static final String WAVES = "/my_product/etc/vibrator/effect_waveform.xml";

  /**
   * 要登记的功能：有线性马达；经安卓的振动接口叫它；音量条、亮度条拖动时的触感（只有 SystemUI 看）。开关、选择器这些只看第一个，没登记就一下也不发（日志是
   * vibration absent for constant 307）；没有第二个，系统会去找厂商自己的接口。登记了，振动服务就要认厂商的波形编号，
   * 所以不写进 {@link #features}，另有一行 haptics：vinit 换上了 vmvib、读得懂这份表、系统自己也写着是这一种马达才登记，缺一样就和没有这一行一样。
   */
  static final String[] HAPTICS = {"oplus.software.vibrator_lmvibrator", "oplus.software.vibrator_qcom_lmvibrator", "oplus.hardware.vibrator_xlinear_type"};

  /**
   * 要停掉的组件：「包名 类名」。虚拟机里用不上，一起来就崩、过一会儿又被拉起来（EapConfigReceiver 在 v165 日志里崩过：空的蓝牙适配器）。包本身留着，别处还要用。
   * 电池调度（深度睡眠、省电）拿到空的蓝牙适配器不检查就用；息屏手势按「没有文件加密」去读解锁以后才能读的设置
   * （别为它设 ro.crypto.type=file，vold 也看这个属性）。
   */
  static final String[] COMPONENTS_OFF = {
      "com.oplus.battery com.oplus.battery.OplusBatteryService", "com.oplus.battery com.oplus.performance.EapConfigReceiver",
      "com.oplus.gesture com.oplus.gesture.server.ScreenOffGestureService"};

  /**
   * 标准布局的那一份，只收真机日志里崩过、又不用它的（同一份清单给各家用，没有这个包就不起作用）。
   * 都是没有蓝牙、碰到空的蓝牙适配器，服务一建就崩，从来没有起来过，所以不启动不会少什么。魅族的耳机和智能家居是控制中心的设备控制去连的；
   * launcherflow（看名字是连车机的）是桌面一起来就去连的。包留着。
   * v174 起标准布局有蓝牙适配器了，状态一直是关（vinit 的 rom_keeps_bt），在手机上 starrynet 不再反复崩；这三个一直没启动，还会不会崩不知道，照旧。
   */
  static final String[] STANDARD_OFF = {
      "com.meizu.earphone com.meizu.earphone.biz.devicecontrol.TWSControlService", "com.meizu.smarthome com.meizu.smarthome.AndroidDevicesService",
      "com.flyme.auto.launcherflow com.flyme.auto.launcherflow.LauncherFlowService"};

  private static String components(String[] off) {
    StringBuilder b = new StringBuilder("<config>");
    for (String c : off) {
      int at = c.indexOf(' ');
      b.append("<component-override package=\"").append(c, 0, at).append("\"><component class=\"").append(c, at + 1, c.length()).append("\" enabled=\"false\"/></component-override>");
    }
    return b.append("</config>").toString();
  }

  /**
   * 动画等级，厂商给低端机的最低一档：不做毛玻璃和复杂的图标、文件夹动画。3 不行，那一档仍然会去拉模糊服务，它在我们的图形上一起来就崩。
   * 桌面还要看一个设置才不去连模糊服务，见 VmEngine.MAKER_BLUR，两边要一起改。
   */
  static final String ANIM_LOW = "persist.sys.oplus.anim_level=4";

  /**
   * 照实说「没有这个硬件」的：不说的话，有东西一直找、干等或者崩。和减负没有关系，关着也写（v187 以前跟着减负，两份关了减负的真机日志里
   * 都看到了后果：电话进程 147 秒里找了 146 次 IRadioConfig，没有次数上限；minidumpreader 每次开机等 5 秒后空指针崩溃）。
   *
   * <p>只收「没有就是没有」的。persist.sys.ocenter.enable 不在这里：减负关着时 com.oplus.obrain 在跑，ocenter 是真的，只是起得晚
   * （同一份日志：等了 4 回以后 ocenter service found），说没有反而关掉了好的。
   *
   * <p>com.heytap.accessory（手机互联）要停：一拿到空的蓝牙适配器就崩。v185 那份 OxygenOS 日志里它没退出，但 v187 的 PLR110（减负关着）日志里
   * 到桌面后一直「起来、半秒后崩、又被别人拉起来」，两分钟里换了好几个进程，每次还带起 romupdate、ndsf、account。没有蓝牙它从来没好过，停了不少东西。
   */
  static final List<String> TRUTH = java.util.Arrays.asList("ro.radio.noril=true", "/system/lib64/lib_oplus_security.so", "/system_ext/bin/minidumpreader",
      "com.heytap.accessory");

  /** 减负时写的属性；在 {@link #TRUTH} 里的减负关着也写 */
  static final String[] LEAN_PROPS = {ANIM_LOW,
      // 我们没有基带（虚拟基带也不给厂商系统用）。不说的话电话进程每秒去找一次 IRadioConfig，没有次数上限；说了 RadioConfig、RIL 直接返回。
      // 别的地方也看它（扫过 16.0.10 的 system、system_ext）：SystemConfig 多读一个我们没有的 noRil 目录，厂商的 RILExt 和 SecureElement 少做几步；
      // 电话功能的声明不动。电话进程会不会因此崩，没有真机证据：看 com.android.phone、com.android.se 有没有新的崩溃，有就用 vm.prop.ro.radio.noril=false 对照
      "ro.radio.noril=true",
      // 诊断程序 oplus_gaia 要连的 ocenter 就在 com.oplus.obrain 里，停了那个包（APPS_OFF）它就一直等：每回 5 秒，最多 40 回。
      // 只有它看这个属性，关着就不去连
      "persist.sys.ocenter.enable=false",
      // 下面两条只省写日志（liblog 每写一行都先问这个级别），该抛的异常照抛，没有治好什么。
      // 「map unknown … to default color mode」一次开机五千多行，都是 I 级；找不到性能服务时每回带一段十几行的调用栈，一次开机两千多行。
      // 要看就关掉减负，或者在附加内核参数里写 vm.prop.log.tag.PerformanceManager=V
      "log.tag.CompositionEngine=W", "log.tag.PerformanceManager=S"};

  /**
   * 整个停掉的应用（厂商自己的停包名单：扫描时跳过，只对系统应用有效）。都是开机就常驻、虚拟机里没有东西给它们管的：
   * 前面九个是高通的（基带、IMS、卫星、定位、数据、感知），后面是厂商的（网络加速、日志和质量上报、游戏助手）。
   * 只停组件不行，它们多是 persistent，进程照样会被拉起来。停过的再放回来等于新装，它们自己的数据没了。
   * com.oplus.nas 注册着 oplusnetworkstack 等几个网络服务，停了它，系统服务、电话和另一个进程各 10 秒找一次，很轻。
   *
   * <p>最后两个是起来就崩的。com.heytap.accessory（手机互联）没有蓝牙适配器就空指针；拉它的是 exsystemservice，
   * 每次断开隔 0.5、2、8 秒……到 5 分钟再拉一次，包没了则只试 6 次就停，SystemUI 里连它的那段也先看包在不在。
   * workloadclassifier 按应用启动的广播干活，要用高通性能库的本地函数，那个库在这里不加载；没有别人绑它。
   *
   * <p>不能加：com.oplus.subsys（有人每秒来等它）、com.oplus.athena（桌面「全部清除」用它）、com.oplus.exsystemservice、com.oplus.romupdate、
   * com.android.phone、com.google.*。com.oplus.statistics.rom 停了反而更忙：每条统计都变成一次失败的 startService。
   * com.oplus.blur 留着：动画等级降下来以后没人连它，包没了的那条路没跑过。
   */
  static final String[] APPS_OFF = {
      "org.codeaurora.ims", "com.qualcomm.qti.telephonyservice", "com.qualcomm.qcrilmsgtunnel", "com.qti.qcc", "vendor.qti.frameworks.utils",
      "vendor.qti.data.ntnsatapp", "vendor.qti.imsdatachannel", "com.qti.dpmserviceapp", "com.qualcomm.location",
      "com.oplus.nhs", "com.oplus.nas", "com.oplus.obrain", "com.oplus.olc", "com.oplus.cosa",
      "com.heytap.accessory", "com.qualcomm.qti.workloadclassifier"};

  /**
   * 厂商给系统的网络程序（NetworkStack）加的一份资源包，里面没有代码，不是应用。它写死了一组联网检测地址，而资源里的地址比设置
   * {@code captive_portal_*_url} 优先（NetworkMonitor.getProbeUrlArrayConfig），所以我们挑好、写进设置的地址（{@code NetProbe}）没人看；
   * 地址多于一个时，连备用的那个也不会去试。PLR110 真机上那几个手机的网络一个都解析不了，虚拟机就一直以为没有互联网。
   *
   * <p>停掉它就回到安卓原来的办法：看设置。检测照样是虚拟机自己真的去连，HTTPS 照样验证书，手机没网时照样是没网。
   * 一起没了的还有：DHCP 不给 DNS 服务器时的两个默认的（我们的一定给）、DHCP 时报手机的名字、没插卡时按附近基站猜在哪个国家（没有基带）。
   * 国内版（NetworkStackOverlayCHN.apk）和国际版（NetworkStackOverlay.apk）包名一样。跟减负没有关系，所以另外写一份名单。
   */
  static final String PORTAL_OVERLAY = "com.google.android.networkstack.overlay";

  /** 停包名单。数小的优先，厂商写的 enable 小于等于它才盖得过；不写的话按分区算，my_company 是 8 */
  private static String off(String[] apps) {
    StringBuilder b = new StringBuilder("<app>");
    for (String a : apps) b.append("<disable pkg=\"").append(a).append("\" priority=\"1\"/>");
    return b.append("</app>").toString();
  }

  /**
   * 换成空的文件。criticallog 每次读到这份配置都去等高通 vendor 里的一个服务，等两回、每回 5 秒，系统服务的主线程同步等着它；
   * 读不出来它就直接返回。服务本身不能停，不然每个用它的都要自己等 5 秒。
   */
  static final String[] BLANK_FILES = {"/system_ext/etc/criticallog_config.xml"};

  /**
   * 也换成空的，跟减负没有关系（{@link #TRUTH}）。rom.h 的 rom_blankable() 逐个认，加一个两边都要改。
   * 前一个是系统服务第二次起来（start_count ≥ 2）才加载的，加载后主线程等加密引擎 5 秒；加载不了只打一行日志，别处没有人用它。
   * 后一个每次开机等一个没有的服务 5 秒，然后空指针崩溃；它读的分区我们也没有。只断掉等待，不补任何加密或认证的内容。
   */
  static final String[] WAIT_BLANK = {"/system/lib64/lib_oplus_security.so", "/system_ext/bin/minidumpreader"};

  private static String features() {
    StringBuilder b = new StringBuilder("<oplus-config>");
    for (String f : FEATURES_OFF) b.append("<unavailable-oplus-feature name=\"").append(f).append("\"/>");
    return b.append("</oplus-config>").toString();
  }

  /** 厂商系统在我们这里都要带的属性。init 开机时用 setprop 写的盖得过这里的（比如 dalvik.vm.heapsize，要走启动参数） */
  static final String[] PROPS = {
      // 厂商自己给虚拟机（Cuttlefish）留的开关：不去调高通的性能库，那个库在这里一调就崩。
      // 它会让画面密度改看 androidboot.lcd_density，所以那个参数要一起给，见 VmEngine.bootKernel；还会把认不出的组换成 system 组，所以上面的组不能少
      "ro.soc.model=vsoc_arm64",
      // 和我们的 vendor 一样：按出厂就是安卓 14 的机器对待
      "ro.product.first_api_level=34",
      "ro.mediaserver.64b.enable=true",
      // 厂商指到高通 vendor 里的一份相机录像配置，我们没有，zygote 一打开就退出。空着就按原版的办法自己找，找不到也有默认的
      "media.settings.xml=",
      // 系统应用反复崩时，安卓会先重启、再要求清空数据。我们要看的是第一次为什么崩
      "persist.sys.disable_rescue=true",
      // 厂商只管「第一次开机」不先编译应用（androidboot.skip_dex2oat），被当成系统升级的那次还是会编译一百来个，主线程等半分多钟
      "pm.dexopt.boot-after-ota=skip", "pm.dexopt.boot-after-mainline-update=skip",
      // 我们的 vendor 是模拟器的，带的是小内存手机的参数：系统服务每多用十几 MB 就回收一次，开机十秒里收了十几次，最长的一次 3 秒。
      // 换成安卓给 6 GB 手机的那组，heapmaxfree 取一半，自动内存只有四五 GB
      "dalvik.vm.heapstartsize=16m", "dalvik.vm.heapgrowthlimit=256m", "dalvik.vm.heaptargetutilization=0.5", "dalvik.vm.heapminfree=8m", "dalvik.vm.heapmaxfree=16m",
      // 「后备壁纸」不看 plan() 里放的那个目录，另外拉起一个视频壁纸的进程，什么也不画
      "ro.config.wallpaper_component=com.android.systemui/com.android.systemui.wallpapers.ImageWallpaper",
      // 厂商写在 odm 里，我们没有 odm。查不到时 SystemUI 按 true 算，把调试日志全打出来，多半在主线程上。
      // 要查 SystemUI 时在附加内核参数里写 vm.prop.persist.sys.assert.panic=true
      "persist.sys.assert.panic=false",
      // 按电源键时，输入线程要给一个诊断服务（IOplusProject）记一笔，我们没有它，每按一次等 5 秒，屏幕和触摸跟着停。
      // lib_inputflingerEx.so 开头先看厂商自己的这个开关，为真就返回，少的只有那笔记录。不是 saupwk_en，那个会打开统计。
      // 要看原来的样子：附加内核参数里写 vm.prop.persist.sys.saupwk_test=false
      "persist.sys.saupwk_test=true",
      // 让 kswapd 早点动手：不设的话空闲内存一直贴着最低线，回收大多落在应用自己的线程上，界面线程要内存时就停在那里。
      // /system/bin/extra_free_kbytes.sh 在这个数上面再加它自己的一份，4.6 GB 的虚拟机里 low 约 80 MB、high 约 150 MB
      "ro.kernel.watermark_scale_factor=100",
      // 不进谷歌的开机向导（没有网络走不完）；厂商自己的向导由启动参数跳过
      "ro.setupwizard.mode=DISABLED",
      // 厂商按名单让桌面、SystemUI 走 Vulkan；兼容图形没有 Vulkan，一用就崩。GPU 直通时不用改这几条：厂商的 libhwui（16.0.10 拆过）先看
      // debug.hwui.renderer，是 skiavk 就全走 Vulkan，不问名单；那一条由底座的 init.ranchu.rc 照启动参数写，晚于这里，盖得掉。画面合成两边都走 OpenGL
      "ro.oplus.display.enable_skiavk=false", "ro.hwui.use_vulkan=false", "debug.renderengine.backend=skiaglthreaded", "debug.sf.enable_hwc_vds=false",
      // 厂商给日志限了流，查问题时要全的
      "ro.logd.flowctrl.on=0", "persist.logd.flowctrl.on=0", "ro.logd.log.load.on=0", "persist.logd.log.load.on=0", "ro.logd.size=4M"};

  /**
   * 上面这些里只有 OPLUS 的系统认、或者照它的样子写的（属性名的开头），标准布局不带。ro.soc.model 是厂商自己留给虚拟机的开关，
   * 别家没有这个意思，写了只会让框架认错芯片；后备壁纸、调试日志、日志限流那几样也是照 OPLUS 的代码定的。
   */
  private static final String[] OPLUS_PROPS = {"ro.soc.model=", "ro.config.wallpaper_component=", "persist.sys.assert.panic=", "persist.sys.saupwk_test=",
      "ro.oplus.", "ro.logd.flowctrl.", "persist.logd.", "ro.logd.log."};

  /**
   * 标准布局的减负，两条都是安卓自己认的，来由见 {@link #LEAN_PROPS}；没有基带那条减负关着也写，见 {@link #TRUTH}。CompositionEngine 那句在 Flyme 上滑动时差不多每合成一帧写一行
   * （v174 真机日志：三分多钟一万一千多行），以前就是靠它数合成了几帧，现在看滑动记录里的 skip。「Enabling backpressure」是别的标签，照样有。
   */
  static final String[] STANDARD_LEAN = {"ro.radio.noril=true", "log.tag.CompositionEngine=W"};

  /** 标准布局要写的属性：{@link #PROPS} 里安卓自己的那些，再加几条 */
  static List<String> standardProps() {
    List<String> l = new ArrayList<>();
    for (String p : PROPS) {
      boolean theirs = false;
      for (String o : OPLUS_PROPS) theirs |= p.startsWith(o);
      if (!theirs) l.add(p);
    }
    // 厂商自己写死了走 Vulkan 的话，上面的 ro.hwui.use_vulkan 不算数：安卓先看这一条，没有才看那一条
    l.add("debug.hwui.renderer=skiagl");
    // 系统服务把相机、网页内核整个锁在内存里，内存再紧也丢不掉：Flyme 上锁着 110 MB（v174 真机日志的 Mlocked）。一加那边只有 1 MB，不用写。
    // 关掉以后它们照样在文件缓存里，只是不够时可以先丢。两个都是安卓自己的 PinnerService 认的；要退回在附加内核参数里写 vm.prop.同名=true、=-1
    l.add("pinner.pin_camera=false");
    l.add("pinner.pin_webview_size=0");
    return l;
  }
}
