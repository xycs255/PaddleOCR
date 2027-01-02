package com.xycs.vmbench.rom;

import com.xycs.vmbench.rom.RomReport.Group;
import com.xycs.vmbench.rom.RomReport.Item;
import com.xycs.vmbench.rom.RomReport.Result;
import com.xycs.vmbench.rom.RomReport.State;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 规则表：一行一条，编号、分组、名称、要不要紧、怎么判断。
 * 要紧的（must）读不出来，就不下结论；不要紧的只写「不确定」。
 * 「现在补不了」（红）：我们给不了的，和要换一个还没有的底座才行的（{@link #NEED_BASE}，标题里会分开说）。
 * 「要处理」（黄）：在现在的底座上有办法试的，App 还没做，也不保证试了就行。
 * 标题配上「没问题」「要处理」这几个字要读得通。
 */
final class RomRules {
  /** 一条规则的结论 */
  static final class Say {
    final State state;
    final String text;
    final List<String> evidence = new ArrayList<>();
    /** 「不确定」是因为没读出来或者没给全，不是查过了没找到 */
    boolean unread;
    /** 找到了就是找到了：别处有没读到的也不影响 */
    boolean found;
    /** 说的是「没有」：有没读到的地方时不能这么说 */
    boolean absent;

    Say(State state, String text) {
      this.state = state;
      this.text = text;
    }

    Say with(Collection<String> l) {
      evidence.addAll(l);
      return this;
    }

    Say unread() {
      unread = true;
      return this;
    }

    Say found() {
      found = true;
      return this;
    }

    Say absent() {
      absent = true;
      return this;
    }

    Say with(String... l) {
      return with(Arrays.asList(l));
    }
  }

  interface Judge {
    /** null：这一条和这个包没关系 */
    Say judge(RomFacts f);
  }

  static final class Rule {
    final String id, title;
    final Group group;
    final boolean must;
    /** 靠哪几步读出来的（{@link RomFacts#trouble} 的键）；那一步没读成就是「不确定」 */
    final String[] from;
    final Judge judge;

    Rule(String id, Group group, String title, boolean must, String from, Judge judge) {
      this.id = id;
      this.group = group;
      this.title = title;
      this.must = must;
      this.from = from.isEmpty() ? new String[0] : from.split(" ");
      this.judge = judge;
    }
  }

  /** 换成安卓 16 的底座就不缺的 */
  private static final List<String> NEED_BASE = Arrays.asList("libui");

  static final Rule[] TABLE = {
      new Rule("pkg.android", Group.PACKAGE, "安卓版本", true, "props", RomRules::android),
      new Rule("pkg.parts", Group.PACKAGE, "分区", true, "", RomRules::parts),
      new Rule("pkg.odd", Group.PACKAGE, "没有用上的分区", false, "", RomRules::odd),
      new Rule("pkg.blank", Group.PACKAGE, "用空的代替的分区", false, "", RomRules::blank),
      new Rule("pkg.away", Group.PACKAGE, "包里不带的分区", false, "", RomRules::away),
      new Rule("pkg.block", Group.PACKAGE, "块大小", true, "", RomRules::block),
      new Rule("pkg.abi", Group.PACKAGE, "处理器", true, "props libs", RomRules::abi),
      new Rule("pkg.space", Group.PACKAGE, "空间", false, "", RomRules::space),
      new Rule("pkg.mem", Group.PACKAGE, "内存", false, "props", RomRules::memory),
      new Rule("pkg.disks", Group.PACKAGE, "盘的数量", false, "", RomRules::disks),
      new Rule("pkg.mounts", Group.PACKAGE, "叠加和绑定挂载", false, "fstab", RomRules::mounts),
      new Rule("pkg.unmounted", Group.PACKAGE, "挂载表里没有照做的", false, "", RomRules::unmounted),
      new Rule("pkg.sources", Group.PACKAGE, "叠加的来源", false, "", RomRules::sources),
      new Rule("pkg.vendor", Group.PACKAGE, "芯片那边的分区", false, "", RomRules::vendor),

      new Rule("sel.map", Group.BOOT, "SELinux 版本映射", true, "base", RomRules::selMap),
      new Rule("sel.refs", Group.BOOT, "SELinux 策略对得上", true, "selinux", RomRules::selRefs),
      new Rule("sel.props", Group.BOOT, "属性标签", true, "selinux contexts", RomRules::selProps),
      new Rule("init.critical", Group.BOOT, "一崩就重启的程序", false, "rc", RomRules::critical),
      new Rule("init.reboot", Group.BOOT, "失败就重启的程序", false, "rc", RomRules::reboot),
      new Rule("init.wait", Group.BOOT, "开机时要等的东西", false, "rc", RomRules::waits),
      new Rule("init.services", Group.BOOT, "厂商的后台程序", false, "rc", RomRules::services),
      new Rule("init.abi32", Group.BOOT, "32 位程序", false, "abi32", RomRules::abi32),
      new Rule("bpf", Group.BOOT, "自带的 BPF 程序", false, "bpf", RomRules::bpf),
      new Rule("data.crypt", Group.BOOT, "数据分区的选项", false, "fstab", RomRules::crypt),

      new Rule("vndk", Group.SCREEN, "VNDK（给 vendor 用的库）", true, "apex", RomRules::vndk),
      new Rule("vndk.list", Group.SCREEN, "VNDK 的声明", false, "vintf", RomRules::vndkList),
      new Rule("hwsm", Group.SCREEN, "hwservicemanager", true, "hwsm", RomRules::hwsm),
      new Rule("libui", Group.SCREEN, "显存接口", true, "libui", RomRules::libui),
      new Rule("sf.libs", Group.SCREEN, "画面合成要的库", true, "apex libs", RomRules::sfLibs),
      new Rule("core.libs", Group.SCREEN, "核心程序要的库", true, "apex libs", RomRules::coreLibs),
      new Rule("sf.hals", Group.SCREEN, "画面合成用到的厂商接口", false, "libs", RomRules::sfHals),

      new Rule("vintf.level", Group.MAKER, "接口矩阵的版本", false, "vintf", RomRules::level),
      new Rule("vintf.maker", Group.MAKER, "矩阵里的厂商接口", false, "vintf", RomRules::matrix),
      new Rule("hal.known", Group.MAKER, "出过问题的厂商接口", false, "jars", RomRules::knownHals),
      new Rule("hal.refs", Group.MAKER, "框架里提到的厂商接口", false, "jars", RomRules::refs),
      new Rule("gap.self", Group.MAKER, "我们缺、已经补上的", false, "", f -> gaps(f, RomKnow.Col.SELF)),
      new Rule("gap.boot", Group.MAKER, "我们缺、开机才知道的", false, "", f -> gaps(f, RomKnow.Col.BOOT)),
      new Rule("gap.none", Group.MAKER, "我们缺、补不了的", false, "", f -> gaps(f, RomKnow.Col.NONE)),

      new Rule("dev.props", Group.DEVICE, "机型和屏幕的属性", false, "props", RomRules::takesOver),
      new Rule("prop.path", Group.DEVICE, "属性指到的文件", false, "props", RomRules::propPath),
      new Rule("prop.place", Group.DEVICE, "放属性的地方", false, "", RomRules::propPlace),
      new Rule("prop.left", Group.DEVICE, "没有改的属性", false, "props", RomRules::propLeft),
      new Rule("dev.chip", Group.DEVICE, "原来的芯片", false, "props", RomRules::chip),
      new Rule("dev.nodes", Group.DEVICE, "厂商的内核文件", false, "rc", RomRules::nodes),
      new Rule("dev.modules", Group.DEVICE, "内核模块", false, "modules", RomRules::modules),
      new Rule("dev.known", Group.DEVICE, "别人移植时碰到过的", false, "props", RomRules::knownTrouble),
  };

  private RomRules() {}

  /** 要紧的：它不确定，就不下结论 */
  static boolean must(String id) {
    for (Rule r : TABLE) if (r.id.equals(id)) return r.must;
    return false;
  }

  static List<Item> run(RomFacts f, Rule[] table) {
    List<Item> l = new ArrayList<>();
    for (Rule r : table) {
      Say s = null;
      for (String k : r.from) {
        if (s == null && f.trouble.containsKey(k)) s = notRead(f, k);
      }
      if (s == null) s = r.judge.judge(f);
      if (s != null && (s.absent || s.state == State.HAVE && !s.found)) for (String k : r.from) {
        List<String> m = f.missed(k);
        if (m.isEmpty()) continue;
        s = say(State.UNSURE, RomReport.BLIND).with(m).unread();
        break;
      }
      if (s != null) l.add(new Item(r.id, r.group, r.title, s.state, s.text, s.evidence, s.unread));
    }
    return l;
  }

  static Result result(List<Item> items, Rule[] table) {
    boolean fix = false, unsure = false;
    for (Item i : items) {
      if (i.state == State.CANNOT) return Result.RED;
      fix |= i.state == State.FIX || RomSlot.told(i);  // 补不了的不能写成绿
      for (Rule r : table) unsure |= r.must && r.id.equals(i.id) && i.state == State.UNSURE;
    }
    return unsure ? Result.UNKNOWN : fix ? Result.YELLOW : Result.GREEN;
  }

  static String headline(Result r, List<Item> items) {
    int no = 0, base = 0, fix = 0, unsure = 0, told = 0;
    boolean unread = false;
    List<String> must = new ArrayList<>();
    for (Item i : items) {
      if (i.state == State.CANNOT) {
        no++;
        if (NEED_BASE.contains(i.id)) base++;
      }
      if (i.state == State.FIX) fix++;
      if (RomSlot.told(i)) told += Math.max(1, i.evidence.size());
      if (i.state != State.UNSURE) continue;
      unsure++;
      for (Rule x : TABLE) {
        if (!x.must || !x.id.equals(i.id)) continue;
        must.add(i.title);
        unread |= i.unread;
      }
    }
    // 不写「只差」「都知道怎么补」：补了也不保证能开。App 会不会补，由导入那边说（RomSlot.why）
    switch (r) {
      case GREEN:
        return "没查到明显缺的东西" + (unsure > 0 ? "，有 " + unsure + " 项不确定" : "") + "。"
            + "能不能开机要试了才知道";
      case YELLOW:
        return (told == 0 ? "" : "有 " + told + " 样东西我们补不了，很可能开不了机" + (fix == 0 ? "" : "。另外"))
            + (fix == 0 ? "" : "有 " + fix + " 处要处理，有办法试，处理了也不一定能开机");
      case RED:
        return no == base ? "现在的底座配不上这个系统，要等安卓 16 的底座" : "有 " + no + " 样东西补不了";
      default:
        return unread ? "关键的地方没读出来，不下结论" : "有要紧的东西没找到或者拿不准，不下结论：" + RomFacts.some(must, 6);
    }
  }

  // ---- 每条怎么判断 ----

  private static Say say(State s, String t) {
    return new Say(s, t);
  }

  private static Say notRead(RomFacts f, String step) {
    return say(State.UNSURE, "没读出来：" + f.trouble.get(step)).unread();
  }

  private static Say android(RomFacts f) {
    String e = "ro.build.version.sdk=" + f.sdk;
    if (f.sdk == 0) return say(State.UNSURE, "没找到安卓的版本号");
    if (f.ownBase) return say(State.HAVE, "是官方模拟器的整套镜像，用它自己的 vendor").with(e);
    if (f.sdk > RomKnow.SDK_MAX) return say(State.UNSURE, "比这个 App 见过的安卓都新").with(e);
    // 不能只看认不认得出是哪家：认不出的厂商一样要换底座
    if (f.sdk >= RomKnow.SDK_NEW_BASE && !f.google())
      return say(State.FIX, "不是谷歌自己的安卓 16 或更新的系统，更适合配安卓 16 的底座，App 还没有做；现在只能拿安卓 14 的底座试").with(e);
    // 太旧的：真正拦住它的是策略映射，由 sel.map 判
    return say(f.sdk < RomKnow.SDK_MIN ? State.INFO : State.HAVE,
        f.sdk < RomKnow.SDK_MIN ? "比我们的底座（安卓 14）旧" : "在我们的底座支持的范围里").with(e);
  }

  private static Say parts(RomFacts f) {
    List<String> bad = new ArrayList<>(), ok = new ArrayList<>();
    for (RomPackage.Part p : f.pkg.parts.values()) {
      if (f.side(p.name) && !RomKnow.optional(p.name) && p.why != null) bad.add(p.name + "：" + p.why);
      else if (f.used(p) || RomKnow.isSystemPart(p.name) && p.size == 0) ok.add(p.name + "（" + (p.kind.isEmpty() ? "空" : p.kind) + "，" + RomReport.size(p.size) + "）");
    }
    if (!bad.isEmpty()) return say(State.UNSURE, "有的分区读不了，里面的东西没查到").with(bad).unread();
    if (!f.lack.isEmpty() && f.pkg.partial) return say(State.UNSURE, "这个包只带要更新的分区。下面这几个手机会沿用原来的，包里没有，查不全").with(f.lack).unread();
    if (!f.lack.isEmpty()) return say(State.UNSURE, "这个 system 还要和别的分区一起用，那几个没有给，查不全。请选完整的包").with(f.lack).unread();
    String spare = f.spares.isEmpty() ? "" : "。包里没有 " + RomFacts.some(f.spares, 6) + "，没有也行，不用管";
    if (ok.size() == 1) return say(State.HAVE, (f.blank.isEmpty() ? "只有一个 system，和 GSI 一样" : "包里系统这一边只有一个 system") + spare).with(ok);
    return say(State.ADAPT, "不止 system 一个，另外几个开机时也要挂上" + spare).with(ok);
  }

  /** 装着文件、却不挂的：名字不认识又看不出放在哪的，还有认得名字却读不了的 */
  private static Say odd(RomFacts f) {
    List<String> e = new ArrayList<>(f.useless());
    for (String n : f.unknown) e.add(n + "（" + RomReport.size(f.pkg.parts.get(n).size) + "）：挂载表和系统里都没写它放在哪");
    return e.isEmpty() ? null : say(State.ADAPT, "这几个 App 不会挂，少了它们有没有影响要开机看").with(e);
  }

  private static Say blank(RomFacts f) {
    if (f.blank.isEmpty()) return null;
    if (!f.pkg.ota) return say(State.ADAPT, "你选的文件里没有这几个，这里先按空的算。完整的线刷包里可能有").with(f.blank);
    return say(State.ADAPT, "官方 OTA 包一般不带这几个，这里都按空的算。有的手机上它们只有空目录，"
        + "有的装着预装的应用，那些应用虚拟机里不会有").with(f.blank);
  }

  /** 不算没给全：完整的包里也没有它 */
  private static Say away(RomFacts f) {
    return f.away.isEmpty() ? null : say(State.UNSURE, "系统会用到，但 OTA 包里一般不带，里面有什么不知道").with(f.away).unread();
  }

  private static Say block(RomFacts f) {
    List<String> big = new ArrayList<>();
    for (RomPackage.Part p : f.pkg.parts.values())
      if (f.used(p) && p.fs != null && p.fs.blockSize() > 4096) big.add(p.name + "：" + p.fs.blockSize());
    return big.isEmpty() ? say(State.HAVE, "都是 4 KB，我们的内核能挂")
        : say(State.CANNOT, "是给 16 KB 内核做的，我们的内核是 4 KB 的，挂不上").with(big);
  }

  private static Say abi(RomFacts f) {
    String a = f.prop("ro.system.product.cpu.abilist");
    if (a.isEmpty()) a = f.prop("ro.product.cpu.abilist");
    if (a.isEmpty()) a = f.prop("ro.product.cpu.abi");
    if (!f.badAbi.isEmpty()) return say(State.CANNOT, "里面的程序不是 arm64 的").with(f.badAbi);
    if (a.isEmpty()) return say(State.UNSURE, "没写是给什么处理器的");
    return a.contains("arm64-v8a") ? say(State.HAVE, a.contains("armeabi") ? "arm64。只有 32 位的应用用不了" : "arm64").with(a) : say(State.CANNOT, "没有 arm64 版本").with(a);
  }

  private static Say space(RomFacts f) {
    return say(State.INFO, "要用的分区解开后一共 " + RomReport.size(bytes(f)) + (f.lack.isEmpty() && f.away.isEmpty() ? "" : "（没给的分区不算）") + "，应用和数据另算");
  }

  private static Say memory(RomFacts f) {
    return f.maker() == null ? null : say(State.INFO, "估计要给虚拟机 6 到 8 GB（没有量过），手机自己还要用一些");
  }

  static long bytes(RomFacts f) {
    long n = 0;
    for (RomPackage.Part p : f.pkg.parts.values()) if (f.used(p)) n += p.size;
    return n;
  }

  private static Say disks(RomFacts f) {
    int n = RomKnow.OUR_DISKS;
    for (RomPackage.Part p : f.pkg.parts.values()) if (f.used(p)) n++;
    if (!f.lack.isEmpty()) return say(State.UNSURE, "至少 " + n + " 块。有的分区没有给，算不准").with(f.lack).unread();
    if (!f.tableRead()) return say(State.UNSURE, "至少 " + n + " 块。还有没有别的要挂，没读到").unread();
    return n <= RomKnow.DISKS ? say(State.HAVE, "一共 " + n + " 块，没超过 " + RomKnow.DISKS + " 块" + (f.blank.isEmpty() ? "" : "。按空的算的那几个不占盘"))
        : say(State.ADAPT, "一共要 " + n + " 块，现在最多 " + RomKnow.DISKS + " 块，要放宽");
  }

  private static Say mounts(RomFacts f) {
    List<String> e = new ArrayList<>(f.mounts), own = new ArrayList<>();
    for (String o : f.overlays) e.add("叠加 " + o + " → /product");
    for (String l : f.layers().place) e.add("单独挂上：" + l.replaceAll(" (must|may)$", "").replace(" ", " → "));
    for (RomPackage.Part p : f.pkg.parts.values()) {
      if (!f.used(p) || p.name.matches("system|system_ext|product")) continue;
      boolean told = false;
      for (String m : e) told |= m.contains("/" + p.name + "/") || m.contains("/" + p.name + " ") || m.endsWith("/" + p.name);
      if (!told) own.add(p.name);
    }
    // my_* 总是单独挂上（RomSlot.plan），谁来叠看 RomMounts 的结果，和开机时做的是一回事
    List<String> my = new ArrayList<>(), rest = new ArrayList<>(), who = new ArrayList<>();
    for (RomPackage.Part p : f.pkg.parts.values()) if (p.name.startsWith("my_") && p.size > 0) my.add(p.name);
    for (String o : own) if (!o.startsWith("my_")) rest.add(o);
    int todo = layered(f, new ArrayList<>()).size();
    if (!f.initOverlays.isEmpty()) who.add("它自己的 init 叠 " + f.initOverlays.size() + " 处");
    if (todo > 0) who.add("App 照挂载表叠 " + todo + " 处");
    if (!my.isEmpty()) who.add("my_* 单独挂上");
    if (!e.isEmpty()) {
      if (!my.isEmpty()) e.add("单独挂上：" + String.join("、", my));
      for (String o : rest) e.add(o + "：没看到怎么叠");
      return say(State.ADAPT, (who.isEmpty() ? "开机时要照着再挂一遍" : String.join("，", who)) + (rest.isEmpty() ? "" : "。有的分区没看到怎么叠")
          + (f.fstabs.isEmpty() || !f.tableRead() ? "。挂载表没读全，可能还有别的" : "")).with(e);
    }
    // 单独一个 system（GSI）本来就没有挂载表
    if (!f.tableRead() || f.fstabs.isEmpty() && f.pkg.parts.size() > 1) return say(State.UNSURE, "没读到挂载表（fstab），不知道要不要另外挂").with(own).unread();
    for (String l : f.lack) if (!l.matches("system_ext|product")) own.add(l + "：没有给");
    if (!f.initOverlays.isEmpty() && rest.isEmpty() && f.lack.isEmpty()) {
      List<String> to = new ArrayList<>();
      for (String l : f.initOverlays) to.add("init 会叠 " + l.substring(0, l.indexOf(' ')));
      return say(State.ADAPT, String.join("，", who)).with(to);
    }
    // 没认出它的 init 会叠哪几处
    return own.isEmpty() ? say(State.HAVE, "没有要另外挂的") : say(State.UNSURE, "有厂商自己的分区，没看到要怎么叠到系统上").with(own);
  }

  /** 要由 App 叠的；挂不了的写进 left */
  private static List<String> layered(RomFacts f, List<String> left) {
    RomMounts m = f.layers();
    left.addAll(m.left);
    if (!f.oplus()) return RomMounts.asWritten(m.over, RomSlot.homes(m.place, m.link));
    return RomMounts.todo(m.over, f.initOverlays, f.props.getOrDefault("ro.oplus.pipeline.region", ""), left, RomSlot.homes(m.place, m.link));
  }

  private static Say unmounted(RomFacts f) {
    List<String> left = new ArrayList<>();
    if (!f.trouble.containsKey("fstab")) {
      layered(f, left);
      left.addAll(f.layers().cant);
    }
    if (!f.trouble.containsKey("fstab") && !f.oplus()) {
      left.addAll(f.layers().plain);
      left.addAll(f.layers().holes);
    }
    return left.isEmpty() ? null : say(State.UNSURE, "有 " + left.size() + " 处 App 不会挂（用的是我们没有的目录，或者挂到系统外面），少了它们有没有影响要开机看").with(left);
  }

  private static Say sources(RomFacts f) {
    List<String> l = f.from.missing();
    return l.isEmpty() ? null : say(State.UNSURE, "有 " + l.size() + " 处要叠到系统上的内容没读到，里面有什么不知道").with(l).unread();
  }

  /** 不用它们开机，但挂载表、原来的芯片是从里面读的 */
  private static Say vendor(RomFacts f) {
    List<String> bad = new ArrayList<>();
    for (RomPackage.Part p : f.pkg.parts.values()) if (RomKnow.isVendorPart(p.name) && p.why != null) bad.add(p.name + "：" + p.why);
    return bad.isEmpty() ? null : say(State.UNSURE, "有的读不了，里面的挂载表、芯片、内核模块没查到").with(bad).unread();
  }

  private static Say selMap(RomFacts f) {
    if (f.mapping != null) return say(State.HAVE, "有 " + f.sepolicy + " 的映射").with(f.mapping).found();
    if (f.trouble.containsKey("selinux")) return notRead(f, "selinux");
    if (!f.missed("selinux").isEmpty()) return say(State.UNSURE, "没找到 " + f.sepolicy + " 的映射，但有的来源没读到").with(f.missed("selinux")).unread();
    return say(State.CANNOT, "没有 " + f.sepolicy + " 的映射，和我们的安卓 14 vendor 拼不成一份策略，开机第一步就会停"
        + (f.sdk > 0 && f.sdk < RomKnow.SDK_MIN ? "。安卓 13 和更早的都这样" : ""))
        .with("/system/etc/selinux/mapping/" + f.sepolicy + ".cil");
  }

  private static Say selRefs(RomFacts f) {
    if (!f.platCil) return say(State.CANNOT, "没有策略的源文件，不能和我们的 vendor 重新拼").with("/system/etc/selinux/plat_sepolicy.cil").absent();
    if (f.mapping == null) return null;
    if (f.mapMissing.isEmpty()) return say(State.HAVE, "映射里提到的类型都有声明（没有真的编译过）");
    return say(State.FIX, "映射里提到了两边都没声明的类型，策略拼不起来，要去掉这几行").with(f.mapMissing).absent();
  }

  private static Say selProps(RomFacts f) {
    if (f.contexts == 0) return say(State.UNSURE, "没找到属性标签的文件");
    if (f.types.isEmpty()) return say(State.UNSURE, "没有策略，对不了");
    if (f.propMissing.isEmpty() && f.propTwice.isEmpty()) return say(State.HAVE, "用到的标签都有声明");
    List<String> e = new ArrayList<>();
    for (Map.Entry<String, String> x : f.propMissing.entrySet()) e.add(x.getKey() + "（" + x.getValue() + "）");
    for (String s : f.propTwice) e.add(s + " 和我们的 vendor 重复");
    Say s = say(State.FIX, "有的标签没人声明或者重复，init 会停下，要换成通用的标签").with(e);
    return f.propTwice.isEmpty() ? s.absent() : s;
  }

  private static Say critical(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (RomText.Service s : f.rc.services) if (s.critical && !s.unused && !RomKnow.SERVICES.contains(s.name)) e.add(s.name + "（" + s.file + "）");
    if (f.rcFiles == 0) return say(State.UNSURE, "没找到开机脚本");
    return e.isEmpty() ? say(State.HAVE, "都是安卓自带的") : say(State.FIX, "这几个厂商程序崩几次就会让整机重启，要关掉这个惩罚").with(e);
  }

  private static Say reboot(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (RomText.Service s : f.rc.services) if (s.reboot != null && !s.unused && !RomKnow.SERVICES.contains(s.name)) e.add(s.name + "：" + s.reboot + "（" + s.file + "）");
    if (f.rcFiles == 0) return say(State.UNSURE, "没找到开机脚本");
    return e.isEmpty() ? say(State.HAVE, "都是安卓自带的") : say(State.FIX, "这几个厂商程序一失败就重启，要把那一行去掉").with(e);
  }

  private static Say waits(RomFacts f) {
    // 两种不一样：wait_for_prop 等不到就一直等；wait 等一个文件，不写时间是 5 秒，到时间就往下走
    List<String> e = new ArrayList<>(), file = new ArrayList<>();
    double sec = 0;
    for (String w : f.rc.waits) {
      String[] p = w.split("\\s+");
      if (p.length < 2) continue;
      if (p[0].equals("wait")) {
        file.add(w);
        sec += p.length > 2 && p[2].matches("\\d{1,6}(\\.\\d{1,6})?") ? Double.parseDouble(p[2]) : 5;
      } else if (!RomKnow.WAITS.contains(p[1])) {
        e.add(w);
      }
    }
    if (!e.isEmpty()) return say(State.UNSURE, "等不到就会一直卡住，要开机才知道").with(e);
    return file.isEmpty() ? say(State.HAVE, "没有厂商加的")
        : say(State.INFO, "只有等文件的，等不到会往下走。全都等不到的话，加起来最多 " + (long) Math.ceil(sec) + " 秒").with(file);
  }

  private static Say services(RomFacts f) {
    java.util.Set<String> e = new java.util.LinkedHashSet<>();
    for (RomText.Service s : f.rc.services) if (!s.unused && !RomKnow.SERVICES.contains(s.name)) e.add(s.name);
    return e.isEmpty() ? say(State.HAVE, "没有")
        : say(State.ADAPT, e.size() + " 个。缺了原来的硬件，有的会反复崩溃，开机保险要能停掉它们").with(e);
  }

  private static Say abi32(RomFacts f) {
    if (!f.services32.isEmpty()) return say(State.FIX, "这几个后台程序是 32 位的，虚拟机只能跑 64 位的，它们起不来。导入以后开机时会停掉它们，少了它们管的那样功能").with(f.services32).with(f.later32);
    if (f.zygote32) return say(State.ADAPT, "它会起 32 位的应用进程，要关掉。只有 32 位的应用用不了").with(f.apps32);
    int idle = f.idle32.size(), later = f.later32.size();
    if (idle + later > 0)
      return say(State.INFO, "有 " + (idle + later) + " 个 32 位的后台程序，虚拟机跑不了。"
          + (later == 0 ? "照开机脚本看，不会去起它们"
              : (idle == 0 ? "" : "其中 ") + later + " 个开机脚本不直接起，但别的程序来要、或者改了某个属性时会起，起了也跑不了。导入以后会改成退出就不再重来，少了它们管的那样功能"))
          .with(f.later32).with(f.idle32).with(f.apps32);
    return f.apps32.isEmpty() ? say(State.HAVE, "没有非要 32 位的后台程序")
        : say(State.INFO, "没有非要 32 位的后台程序；这几个是给 32 位应用用的，那样的应用用不了").with(f.apps32);
  }

  private static Say bpf(RomFacts f) {
    if (f.bpf.isEmpty()) return say(State.HAVE, "只有安卓自带的");
    List<String> e = new ArrayList<>();
    for (Map.Entry<String, String> x : f.bpf.entrySet()) e.add(x.getKey() + (x.getValue().isEmpty() ? "" : "（" + x.getValue() + "，我们的内核不支持）"));
    return say(State.UNSURE, "有厂商加的，内核让不让装要开机才知道").with(e);
  }

  private static Say crypt(RomFacts f) {
    if (f.data.isEmpty()) return null;
    List<String> e = new ArrayList<>();
    for (Map.Entry<String, String> x : f.data.entrySet()) e.add(x.getKey() + (x.getValue().isEmpty() ? "" : "=" + x.getValue()));
    return say(State.ADAPT, "换成我们自己的 fstab，不用它的加密和压缩").with(e);
  }

  private static Say vndk(RomFacts f) {
    if (f.vndk.isEmpty()) return say(State.UNSURE, "没写 vendor 要哪一版");
    for (Map.Entry<String, String> x : f.apexes.entrySet())
      if (x.getValue().equals("com.android.vndk.v" + f.vndk)) return say(State.HAVE, "有第 " + f.vndk + " 版").with(x.getKey()).found();
    if (!f.badApex.isEmpty()) return say(State.UNSURE, "没找到第 " + f.vndk + " 版，但有的 APEX 读不出来").with(f.badApex).unread();
    return say(State.FIX, "没有第 " + f.vndk + " 版，我们的显存和声音程序起不来。可以从 Android 14 原版里拿").with("com.android.vndk.v" + f.vndk).absent();
  }

  private static Say vndkList(RomFacts f) {
    if (f.vndk.isEmpty()) return null;
    return f.ndk.contains(f.vndk) ? say(State.HAVE, "清单里写了第 " + f.vndk + " 版").found()
        : say(State.FIX, "清单里没写第 " + f.vndk + " 版，要补一行").with("vendor-ndk：" + (f.ndk.isEmpty() ? "没有" : RomFacts.some(f.ndk, 10))).absent();
  }

  private static Say hwsm(RomFacts f) {
    if (f.hwsm != null && f.hwsmRc) return say(State.HAVE, "有，开机脚本也有").with(f.hwsm).found();
    if (f.trouble.containsKey("rc")) return say(State.UNSURE, "开机脚本没读出来：" + f.trouble.get("rc")).unread();
    // 有程序的开机时不动它（rom.h 的 rom_hidl() 只看文件在不在），脚本也可能写在没看到的地方
    if (f.hwsm != null) return say(State.UNSURE, "有程序，没有找到开机脚本。我们的显存、声音和解码都要它").with(f.hwsm);
    return say(State.FIX, "没有这个程序，我们的显存、声音和解码都要它。开机时会从 Android 14 原版里拿一份补上").with("hwservicemanager").absent();
  }

  private static Say libui(RomFacts f) {
    if (f.libui3 == null) return say(State.UNSURE, "没找到 libui").with("/system/lib64/libui.so");
    Say s;
    if (!f.libui3) s = say(State.CANNOT, "它的 libui 不会用 gralloc 3，而我们的 vendor 只有 gralloc 3。现在的底座配不上，要等安卓 16 的底座，那个还没有做").absent();
    else if (f.ownBase || f.libuiPatch == 0) s = say(State.HAVE, "能用我们 vendor 的 gralloc 3");
    else if (f.libuiPatch > 0) s = say(State.HAVE, "默认跳过 gralloc 3，App 已有的补丁认得它（" + f.libuiPatch + " 处）");
    else s = say(State.FIX, "默认跳过 gralloc 3，App 的补丁不认得这一版，要改补丁").absent();
    return s.with("/system/lib64/libui.so");
  }

  private static Say libs(Map<String, String> missing, RomFacts f, String what) {
    if (missing.isEmpty()) return say(State.HAVE, what + "要的库都在系统这一边");
    List<String> e = new ArrayList<>();
    int vendor = 0;
    for (Map.Entry<String, String> x : missing.entrySet()) {
      boolean v = f.inVendor.contains(x.getKey());
      if (v) vendor++;
      e.add(x.getKey() + "（" + x.getValue() + " 要，" + (v ? "在包自己的 vendor 里" : "哪里都没找到") + "）");
    }
    // 都在它自己的 vendor 里：知道去哪拿，但拿来能不能用要试
    if (vendor == missing.size()) return say(State.FIX, "有 " + vendor + " 个库只在它自己的 vendor 里，要一起拿过来，能不能用还要试").with(e).absent();
    return say(State.UNSURE, "有的库没找到，不知道从哪来").with(e);
  }

  private static Say sfLibs(RomFacts f) {
    if (!f.sfRead) return say(State.UNSURE, "没找到画面合成程序，或者它不是 64 位的，要哪些库没有查").with(RomKnow.SURFACEFLINGER);
    return libs(f.sfMissing, f, "它");
  }

  private static Say coreLibs(RomFacts f) {
    if (f.coreRead.isEmpty()) return say(State.UNSURE, "没找到 64 位的核心程序").with(f.coreSkip);
    Say s = libs(f.coreMissing, f, f.coreRead.size() + " 个核心程序");
    if (f.coreSkip.isEmpty()) return s;
    // 跳过的要不要紧由 init.abi32 判，这里不能说它们没问题
    Say r = say(s.state == State.HAVE ? State.INFO : s.state, s.text + "。另外 " + f.coreSkip.size() + " 个不是 64 位的，要哪些库没有查").with(s.evidence).with(f.coreSkip);
    r.absent = s.absent || s.state == State.HAVE;  // 照样受没读到的来源影响
    return r;
  }

  private static Say sfHals(RomFacts f) {
    List<String> l = others(f.sfHals);
    return f.sfHals.isEmpty() ? say(State.HAVE, "没有提到厂商的接口") : l.isEmpty() ? say(State.INFO, TOLD)
        : say(State.UNSURE, "提到了我们没有的厂商接口，没有它们画面起不起得来，要开机才知道").with(l);
  }

  private static Say level(RomFacts f) {
    if (f.levels.isEmpty()) return say(State.UNSURE, "没找到接口矩阵");
    for (String l : f.levels) if (l.equals("" + RomKnow.VINTF)) return say(State.HAVE, "有第 " + l + " 级的").with(f.levels).found();
    if (f.ownBase) return say(State.UNSURE, "没有第 " + RomKnow.VINTF + " 级的").with(f.levels);
    return say(State.FIX, "没有第 " + RomKnow.VINTF + " 级的，和我们的 vendor 对不上，要补一份").with(f.levels).absent();
  }

  private static Say matrix(RomFacts f) {
    return f.matrixHals.isEmpty() ? say(State.HAVE, "没有厂商自己的")
        : say(State.ADAPT, f.matrixHals.size() + " 个，我们都没有。做法是不声明，多数会马上知道没有，有的还是会一直等").with(f.matrixHals);
  }

  private static Say knownHals(RomFacts f) {
    List<String> e = new ArrayList<>();
    List<String> all = new ArrayList<>(f.jarHals);
    all.addAll(f.sfHals);
    all.addAll(f.matrixHals);
    for (String[] k : RomKnow.BAD_HALS) for (String h : all) {
      if (!h.startsWith(k[0])) continue;
      e.add(k[0] + "：" + k[1]);
      break;
    }
    // 库和接口矩阵里也会提到
    boolean part = f.jarsCut || f.jars == 0 || f.trouble.containsKey("libs") || f.trouble.containsKey("vintf") || !f.missed("libs").isEmpty() || !f.missed("vintf").isEmpty();
    if (e.isEmpty() && part) return say(State.UNSURE, "没碰到，但没有全查到");
    return e.isEmpty() ? say(State.HAVE, "没碰到") : say(State.FIX, "别人移植时在这几个上卡过，要给它们做替身").with(e);
  }

  /** {@link RomKnow#GAPS} 里这个包用得到的，归这一栏的。没碰到就不说：有没有全查到，上面两条已经写了 */
  private static Say gaps(RomFacts f, RomKnow.Col col) {
    List<String> e = new ArrayList<>();
    for (RomKnow.Gap g : RomKnow.GAPS) if (g.col == col && g.in(f)) e.add(g.toString());
    if (e.isEmpty()) return null;
    if (col == RomKnow.Col.SELF) return say(State.ADAPT, "这些我们本来没有，现在开机时会处理。处理了也不一定能开机").with(e);
    return col == RomKnow.Col.BOOT ? say(State.UNSURE, "这些我们没有，也没有处理，有没有影响要开机才知道").with(e)
        : say(State.ADAPT, "这些我们补不了，没有它们很可能开不了机").with(e);
  }

  /** 去掉 {@link RomKnow#GAPS} 里单独说了的 */
  private static List<String> others(Collection<String> hals) {
    List<String> l = new ArrayList<>();
    for (String h : hals) if (!RomKnow.told(h)) l.add(h);
    return l;
  }

  private static final String TOLD = "提到的几个都单独写在「我们缺」的那几条里";

  private static Say refs(RomFacts f) {
    if (f.jars == 0) return say(State.UNSURE, "没读到框架的 jar");
    if (f.jarHals.isEmpty()) return f.jarsCut ? say(State.UNSURE, "没碰到，但没有全查到") : say(State.HAVE, "没有提到");
    List<String> both = new ArrayList<>(), rest = new ArrayList<>(), hals = others(f.jarHals);
    if (hals.isEmpty()) return f.jarsCut ? say(State.UNSURE, TOLD + "，但没有全查到") : say(State.INFO, TOLD);
    for (String h : hals) {
      boolean own = false;
      for (String v : f.vendorHals) own |= h.startsWith(v);
      (own ? both : rest).add(h);
    }
    int own = both.size();
    both.addAll(rest);
    return say(State.UNSURE, both.size() + " 个，我们都没有" + (own > 0 ? "，其中 " + own + " 个原来的 vendor 里有" : "")
        + (f.jarsCut ? "（没有全查到）" : "") + "。碰到没有的会不会崩，要开机才知道").with(both);
  }

  private static Say takesOver(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (String k : RomKnow.TAKES_OVER) if (f.wins(k) && !f.props.get(k).isEmpty()) e.add(k + "=" + f.props.get(k) + "（" + f.propFrom.get(k) + "）");
    return e.isEmpty() ? say(State.HAVE, "没有写死的") : say(State.ADAPT, "写的是原来那台手机的。屏幕密度开机时会换成虚拟机的，别的有没有影响要开机才知道").with(e);
  }

  /** 我们的底座里没有原来 vendor、odm 的文件，见 {@link RomProps} */
  private static Say propPath(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (RomProps.Gap g : RomProps.gaps(RomProps.scan(f))) if (g.to != null) e.add(g.toString());
    return e.isEmpty() ? say(State.HAVE, "没有指到缺了的文件、又该改的")
        : say(State.FIX, e.size() + " 个属性指到原来 vendor 里的文件，我们的没有，读它的程序可能会退出。开机时会改掉").with(e).found();
  }

  /** 标准布局的属性写进 product 的 build.prop，见 {@link RomSlot#plan} */
  private static Say propPlace(RomFacts f) {
    return f.oplus() || f.hasEtc() ? null : say(f.pkg.parts.containsKey("product") ? State.ADAPT : State.INFO, "product 里没有 etc 目录，要改的属性没有地方写").with("/product/etc");
  }

  private static Say propLeft(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (RomProps.Gap g : RomProps.gaps(RomProps.scan(f))) if (g.to == null) e.add(g.toString());
    return e.isEmpty() ? null : say(State.UNSURE, e.size() + " 个属性指到的文件我们没有，App 不改它们，有没有影响要开机才知道").with(e).found();
  }

  private static Say knownTrouble(RomFacts f) {
    String[] m = f.maker();
    if (m == null) return null;
    List<String> e = new ArrayList<>();
    for (String[] k : RomKnow.KNOWN_TROUBLE) if (k[0].equals(m[0]) && (k.length < 3 || from(m[1], Integer.parseInt(k[2])))) e.add(k[1]);
    return e.isEmpty() ? null : say(State.UNSURE, "公开的移植记录里写过这些，这个包里有没有，从文件上看不出来").with(e);
  }

  /** 版本（OS2.0、OS1.0.8.0）的第一个数不小于 min；看不出是几就不排除 */
  private static boolean from(String version, int min) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d{1,6}").matcher(version);
    return !m.find() || Integer.parseInt(m.group()) >= min;
  }

  private static Say chip(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (String k : new String[] {"ro.board.platform", "ro.soc.manufacturer", "ro.soc.model", "ro.hardware", "ro.product.first_api_level"}) {
      String v = f.prop(k);
      if (!v.isEmpty()) e.add(k + "=" + v);
    }
    return e.isEmpty() ? null : say(State.INFO, "框架里可能有只认这种芯片的代码，要开机才知道").with(e);
  }

  private static Say nodes(RomFacts f) {
    List<String> e = new ArrayList<>();
    for (Map.Entry<String, String> x : f.rc.nodes.entrySet()) if (!x.getKey().contains("$") && !RomKnow.NODES.contains(RomKnow.node(x.getKey()))) e.add(x.getKey());
    return e.isEmpty() ? say(State.HAVE, "开机脚本只碰安卓自带的") : say(State.INFO, "开机脚本会去写 " + e.size() + " 个原版安卓没有的内核文件，写不进去只是记一条日志").with(e);
  }

  private static Say modules(RomFacts f) {
    int n = f.modules;
    return n == 0 && f.rc.insmods.isEmpty() ? null : say(State.INFO, "包里带了 " + n + " 个内核模块，是给原来那台手机的，不会装");
  }
}
