package com.xycs.vmbench.rom;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 包里的挂载表，换成开机时能照着做的样子：my_* 挂在哪、哪些目录要叠到系统、system_ext、product 上。只抄表里写的，不猜。
 *
 * <p>一行做不到不等于整个包不能导入：芯片那边的、挂到别处的只是不挂，记在 {@link #left} 里，开机日志会说。
 * 只有少了它系统就不完整、又没有办法照做的，才写进 {@link #why}。
 */
final class RomMounts {
  /** 和 android/vinit/rom.h 的 ROM_LAYERS、rom_path() 一样 */
  private static final int LAYERS = 32, LONG = 200;
  private static final Pattern PATH = Pattern.compile("(/(?!\\.\\.?(/|$))[A-Za-z0-9_.@+-]+)+");
  private static final String MY = "/my_[A-Za-z0-9_.@+-]+(/.*)?", PART = "/(product|system_ext)(/.*)?|/system/.*|" + MY;

  /** 「到哪 来源:来源…」，先写的在上层，照表里的先后 */
  final List<String> over = new ArrayList<>();
  /** 「my_x 挂在哪」，直接挂的和绑定的都算 */
  final List<String> at = new ArrayList<>();
  /** 没有照做的，写给人看 */
  final List<String> left = new ArrayList<>();
  /** 做不到的第一处；null = 没有 */
  String why;

  RomMounts(List<RomText.Mount> table) {
    for (RomText.Mount m : table) {
      String to = RomRoots.clean(m.to), from = m.from.get(0), n = from.substring(from.lastIndexOf('/') + 1);
      if (to == null) {  // 交换分区写的是 none
        if (m.overlay) stop(m.to, "不是绝对路径");
        continue;
      }
      String top = to.split("/", 3).length < 2 ? "" : to.split("/", 3)[1];
      if (RomKnow.isVendorPart(top) || from.contains("/data/") && !m.overlay) continue;
      boolean my = RomPackage.bare(n).startsWith("my_") && !m.overlay;
      if (my && (to.equals("/" + RomPackage.bare(n)) || to.equals("/mnt/vendor/" + RomPackage.bare(n)))) add(at, RomPackage.bare(n) + " " + to);
      else if (to.equals("/") && m.overlay) stop(to, "要换掉整个根目录");
      else if (!m.layers() && !my) continue;  // 普通的分区
      else if (!RomKnow.isSystemPart(top)) {
        if (m.overlay || my) add(left, to);  // 挂到系统外面去的
      } else layers(to, m, my && !m.bind ? java.util.Collections.singletonList("/" + RomPackage.bare(n)) : m.from);
    }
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
      String in = s.startsWith("/mnt/vendor/my_") ? s.substring(11) : s;
      if (!in.matches(PART)) {  // 芯片那边的、/data 里的：我们没有
        if (m.overlay) add(left, to + " 里的 " + s);
        continue;
      }
      if (!good(s)) {
        stop(s, "路径太长，或者有特殊的字符");
        return;
      }
      if (!l.contains(s)) l.add(s);
    }
    if (l.size() > LAYERS) stop(to, "叠了 " + l.size() + " 层，最多 " + LAYERS + " 层");
    else if (l.size() == 1 && l.get(0).equals(to)) return;
    else if (!l.isEmpty()) add(over, to + " " + String.join(":", l));
  }

  /** /system/product、/system/system_ext 是指到根目录下那两个的链接 */
  private static String real(String p) {
    return p.matches("/system/(product|system_ext)(/.*)?") ? p.substring(7) : p;
  }

  private void stop(String at, String say) {
    if (why == null) why = RomReport.plain(at.length() > 100 ? at.substring(0, 100) + "…" : at) + "：" + say;
  }

  private static void add(List<String> l, String s) {
    if (l.size() < 1000 && !l.contains(s)) l.add(s);
  }

  private static boolean good(String p) {
    return p.length() <= LONG && PATH.matcher(p).matches();
  }

  /** 「脚本 服务」能不能写进 disable 那一行 */
  static boolean script(String line) {
    String[] w = line.split(" ", -1);
    return w.length == 2 && good(w[0]) && w[0].matches("/(system|system_ext|product|my_[A-Za-z0-9_]+)/etc/init/.+\\.rc") && w[1].matches("[A-Za-z0-9_.-]{1,100}");
  }

  /** ROM 文件里的一条，还能不能放进挂载清单。文件是导入时写的，规矩以后可能会变 */
  static boolean fits(String line) {
    String[] w = line.split(" ", -1);
    if (w.length != 2 || !good(w[0]) || !w[0].matches(PART) || (w[0] + "/").startsWith("/my_company/")) return false;
    String[] l = w[1].split(":", -1);
    if (l.length > LAYERS) return false;
    for (String s : l) if (!good(s) || !(s.startsWith("/mnt/vendor/my_") ? s.substring(11) : s).matches(PART)) return false;
    return true;
  }
}
