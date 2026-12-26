package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 各种文本文件的读法：属性、init 的 rc、fstab、VINTF、SELinux 的 CIL 和属性标签 */
final class RomText {
  private RomText() {}

  // ---- 属性 ----

  /**
   * 后面的盖掉前面的，ro. 开头的也一样（init 的 property_service.cpp：先把各个文件读进一张表，最后才一起设）。
   * 「名字 ?= 值」只在没有时才设。from 不是 null 时记下每个属性最后是哪个文件写的。
   */
  static void props(String s, Map<String, String> to, String file, Map<String, String> from) {
    for (String l : s.split("\n")) {
      l = l.trim();
      int i = l.indexOf('=');
      if (i <= 0 || i > LONG || l.charAt(0) == '#') continue;
      boolean weak = l.charAt(i - 1) == '?';
      String k = l.substring(0, weak ? i - 1 : i).trim();
      boolean has = to.containsKey(k);
      if (has ? weak : to.size() >= MAX) continue;
      to.put(k, cut(l.substring(i + 1).trim(), 1024));
      if (from != null) from.put(k, file);
    }
  }

  /** 名字最多留这么长。文件是别人给的，不剪短的话，一行就能有几 MB */
  private static final int LONG = 256;

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  // ---- init 的 rc ----

  static final class Service {
    String name = "", exe = "", file = "";
    boolean critical, disabled;
    /** reboot_on_failure 后面写的，没有是 null */
    String reboot;
    /** 写在不会用到的那份脚本里（init.zygote64_32.rc 之类），见 RomFacts.readRc */
    boolean unused;
    /** 写了 interface：有人来要这个接口时，init 会把它起来 */
    boolean onDemand;
  }

  /** 一段 on …，只记和起服务有关的命令。服务里的 onrestart 也写成一段，event 就是 onrestart */
  static final class Act {
    String event = "";
    /** 条件里的属性：{名字, 值} */
    final List<String[]> props = new ArrayList<>();
    /** {命令, 服务或属性的名字, 值}。命令只有 start（restart、enable、exec_start 也算它）和 setprop */
    final List<String[]> cmds = new ArrayList<>();
    boolean unused;
  }

  static final class Rc {
    final List<Service> services = new ArrayList<>();
    final List<Act> acts = new ArrayList<>();
    /** 碰过的 /proc、/sys 路径 → 在哪个 rc 里 */
    final Map<String, String> nodes = new LinkedHashMap<>();
    /** 会停下来等的那几种行 */
    final List<String> waits = new ArrayList<>();
    final List<String> insmods = new ArrayList<>();
    /** import 后面写的路径，可能带着 ${属性} */
    final Set<String> imports = new LinkedHashSet<>();
  }

  private static final int MAX = 20000;

  private static Act act(String[] w, int from, boolean unused, Rc to) {
    Act a = new Act();
    a.unused = unused;
    for (int i = from; i < w.length && a.props.size() < 20; i++) {
      String s = w[i].replace("\"", "");
      int eq = s.indexOf('=');
      if (s.startsWith("property:") && eq > 0) a.props.add(new String[] {cut(s.substring(9, eq), LONG), cut(s.substring(eq + 1), LONG)});
      else if (!s.equals("&&")) a.event = cut(s, LONG);
    }
    if (to.acts.size() < MAX) to.acts.add(a);
    return a;
  }

  private static void cmd(Act a, String[] w, int i) {
    if (a.cmds.size() >= 1000 || w.length < i + 2) return;
    String name = cut(w[i + 1], LONG);
    if (w[i].matches("(re)?start|enable|exec_start")) a.cmds.add(new String[] {"start", name, ""});
    else if (w[i].equals("setprop")) a.cmds.add(new String[] {"setprop", name, w.length < i + 3 ? "" : cut(w[i + 2].replace("\"", ""), LONG)});
  }

  static void rc(String text, String file, boolean unused, Rc to) {
    Service cur = null;
    Act act = null;
    for (String l : text.replace("\\\r\n", " ").replace("\\\n", " ").split("\n")) {
      l = l.trim();
      if (l.isEmpty() || l.charAt(0) == '#') continue;
      String[] w = l.split("\\s+");
      if (w[0].equals("on") || w[0].equals("import")) {
        cur = null;
        act = w[0].equals("on") ? act(w, 1, unused, to) : null;
        if (w[0].equals("import") && w.length > 1 && w[1].length() <= LONG && to.imports.size() < MAX) to.imports.add(w[1]);
      } else if (w[0].equals("service")) {
        cur = new Service();
        cur.name = w.length > 1 ? cut(w[1], LONG) : "";
        cur.exe = w.length > 2 ? cut(w[2], LONG) : "";
        cur.file = file;
        cur.unused = unused;
        if (to.services.size() < MAX) to.services.add(cur);
      } else if (cur != null) {
        if (w[0].equals("critical")) cur.critical = true;
        else if (w[0].equals("disabled")) cur.disabled = true;
        else if (w[0].equals("interface")) cur.onDemand = true;
        else if (w[0].equals("onrestart") && w.length > 2 && w[1].matches("(re)?start")) cmd(act(new String[] {"onrestart"}, 0, unused, to), w, 1);
        else if (w[0].equals("reboot_on_failure")) cur.reboot = w.length > 1 ? cut(w[1], LONG) : "reboot";
      } else {
        if (act != null) cmd(act, w, 0);
        if ((w[0].equals("wait") || w[0].equals("wait_for_prop")) && to.waits.size() < MAX) to.waits.add(cut(l, LONG) + "  （" + file + "）");
        if (w[0].equals("insmod") && to.insmods.size() < MAX) to.insmods.add(cut(l, LONG));
      }
      for (int i = 1; i < w.length; i++) {
        if (w[i].length() > LONG) continue;
        String p = w[i].replace("\"", "");
        if ((p.startsWith("/proc/") || p.startsWith("/sys/")) && to.nodes.size() < MAX && !to.nodes.containsKey(p)) to.nodes.put(p, file);
      }
    }
  }

  // ---- fstab ----

  /** fstab 的一行：分区，或者叠加、绑定 */
  static final class Mount {
    /** 叠加的几层（先写的在上面）、绑定的来源；普通的分区就是设备 */
    final List<String> from = new ArrayList<>();
    String to = "";
    boolean overlay, bind;
    /** 写着 nofail：没有它也照样开机 */
    boolean optional;

    boolean layers() {
      return overlay || bind;
    }
  }

  /** fstab 最多几行。真的几十行 */
  private static final int MAX_FSTAB = 2000;

  /** all 收下每一行；mounts 是 overlay 和 bind 的行，写成「类型 来源 → 挂在哪」给人看；userdata 的加密选项另外放 */
  static void fstab(String text, List<Mount> all, Set<String> mounts, Map<String, String> data) throws RomException {
    for (String l : text.split("\n")) {
      l = l.trim();
      if (l.isEmpty() || l.charAt(0) == '#') continue;
      String[] w = l.split("\\s+");
      if (w.length < 4) continue;
      boolean ov = w[2].equals("overlay"), bind = ("," + w[3] + ",").contains(",bind,") || ("," + w[3] + ",").contains(",rbind,");
      // 不能悄悄不收：少收了会变成「没有要另外挂的」
      if (all.size() >= MAX_FSTAB) throw RomException.big("挂载表太长，后面的没有看");
      Mount one = new Mount();
      one.overlay = ov;
      one.bind = bind;
      one.to = w[1];
      one.optional = w.length > 4 && ("," + w[4] + ",").contains(",nofail,");
      String src = w[0];
      Matcher m = LOWER.matcher(w[3]);
      if (ov && m.find()) src = m.group(1);
      for (String s : ov ? src.split(":") : new String[] {src}) if (!s.isEmpty()) one.from.add(s);
      if (one.from.isEmpty()) one.from.add(w[0]);
      all.add(one);
      if (ov || bind) {
        mounts.add((ov ? "叠加 " : "绑定 ") + cut(src, LONG) + " → " + cut(w[1], LONG));
      }
      if (w[1].equals("/data")) {
        data.put("类型", cut(w[2], LONG));
        for (String o : (w[3] + (w.length > 4 ? "," + w[4] : "")).split(","))
          if (o.matches("(fileencryption|metadata_encryption|keydirectory|inlinecrypt|compress_algorithm|compress_extension|fsverity)(=.*)?"))
            data.put(o.contains("=") ? o.substring(0, o.indexOf('=')) : o, o.contains("=") ? cut(o.substring(o.indexOf('=') + 1), LONG) : "");
      }
    }
  }

  private static final Pattern LOWER = Pattern.compile("lowerdir=([^,]*)");

  // ---- VINTF ----

  static final class Hal {
    String name = "", format = "";
    boolean optional;
  }

  static final class Vintf {
    /** 矩阵的 level 或 清单的 target-level，没写是空的 */
    String level = "";
    boolean matrix;
    final List<Hal> hals = new ArrayList<>();
    final List<String> ndk = new ArrayList<>();
  }

  /**
   * 只认要用的几个标签；不走系统的 XML 解析器，不会去展开实体。
   * 每个字最多看两三遍：用正则的话，一长串字母就能让它走几个小时。
   */
  static Vintf vintf(String s, Guard g) throws RomException {
    Vintf v = new Vintf();
    Hal hal = null;
    boolean ndk = false;
    s = dropComments(s);
    int seen = 0;
    for (int p = s.indexOf('<'); p >= 0; ) {
      if ((seen++ & 1023) == 0) g.tick();
      int e = p + 1;
      while (e < s.length() && s.charAt(e) != '<' && s.charAt(e) != '>') e++;
      if (e == s.length()) break;
      if (s.charAt(e) == '<') {  // 前一个没有收尾，不算标签
        p = e;
        continue;
      }
      boolean close = s.charAt(p + 1) == '/';
      int from = close ? p + 2 : p + 1, to = from, next = s.indexOf('<', e);
      while (to < e && word(s.charAt(to))) to++;
      if (next < 0) next = s.length();
      p = next == s.length() ? -1 : next;
      if (to - from > 32) continue;  // 要用的都很短
      String t = s.substring(from, to);
      if (t.equals("compatibility-matrix") || t.equals("manifest")) {
        if (!close) {
          v.matrix = t.equals("compatibility-matrix");
          String l = attr(s, to, e, v.matrix ? "level" : "target-level");
          if (l != null) v.level = l;
        }
      } else if (t.equals("hal")) {
        hal = null;
        if (!close && v.hals.size() < MAX) {
          v.hals.add(hal = new Hal());
          String f = attr(s, to, e, "format");
          hal.format = f == null ? "hidl" : f;
          hal.optional = "true".equals(attr(s, to, e, "optional"));
        }
      } else if (t.equals("name") && !close && hal != null && hal.name.isEmpty()) {
        hal.name = cut(s.substring(e + 1, Math.min(next, e + 1 + LONG)).trim(), LONG);
      } else if (t.equals("vendor-ndk")) {
        ndk = !close;
      } else if (t.equals("version") && !close && ndk && v.ndk.size() < 100) {
        v.ndk.add(cut(s.substring(e + 1, Math.min(next, e + 1 + LONG)).trim(), 32));
      }
    }
    return v;
  }

  private static boolean word(char c) {
    return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '-';
  }

  private static String dropComments(String s) {
    StringBuilder b = new StringBuilder();
    int p = 0;
    while (true) {
      int a = s.indexOf("<!--", p);
      if (a < 0) return b.append(s, p, s.length()).toString();
      b.append(s, p, a);
      int z = s.indexOf("-->", a + 4);
      if (z < 0) return b.toString();
      p = z + 3;
    }
  }

  /** 标签里 p 到 end 之间的一个属性，从头往后只走一遍 */
  private static String attr(String s, int p, int end, String name) {
    while (p < end) {
      while (p < end && !word(s.charAt(p))) p++;
      int a = p;
      while (p < end && word(s.charAt(p))) p++;
      int z = p;
      while (p < end && s.charAt(p) <= ' ') p++;
      if (p >= end || s.charAt(p) != '=') continue;
      p++;
      while (p < end && s.charAt(p) <= ' ') p++;
      if (p >= end) return null;
      char q = s.charAt(p);
      if (q != '"' && q != '\'') continue;
      int v = ++p;
      while (p < end && s.charAt(p) != q) p++;
      if (p >= end) return null;
      if (z - a == name.length() && s.startsWith(name, a)) return s.substring(v, Math.min(p, v + 32));
      p++;
    }
    return null;
  }

  // ---- SELinux ----

  /**
   * 顺着读 CIL，只看最外层的句子：types 收下声明过的类型和属性；used 不是 null 时收下
   * typeattributeset 里引用到的名字。
   */
  static void cil(InputStream in, Set<String> types, Set<String> used, Guard g) throws IOException {
    byte[] buf = new byte[1 << 16];
    StringBuilder w = new StringBuilder();
    int depth = 0, word = 0, n;
    boolean comment = false, quote = false;
    String head = "";
    while ((n = in.read(buf, 0, buf.length)) > 0) {
      g.tick();
      for (int i = 0; i < n; i++) {
        char c = (char) (buf[i] & 0xff);
        if (comment) {
          comment = c != '\n';
          continue;
        }
        if (quote) {
          quote = c != '"';
          continue;
        }
        boolean end = c == '(' || c == ')' || c <= ' ' || c == ';' || c == '"';
        if (!end) {
          if (w.length() < 256) w.append(c);
          continue;
        }
        if (w.length() > 0) {
          String s = w.toString();
          w.setLength(0);
          if (depth == 1) {
            if (word == 0) head = s;
            else if (word == 1 && (head.equals("type") || head.equals("typeattribute") || head.equals("typealias"))) few(types, s);
          }
          if (used != null && head.equals("typeattributeset") && (depth == 1 && word == 1 || depth > 1)
              && !s.equals("and") && !s.equals("or") && !s.equals("not") && !s.equals("xor") && !s.equals("all")) few(used, s);
          word++;
        }
        if (c == '(') {
          if (++depth == 1) {
            word = 0;
            head = "";
          }
        } else if (c == ')') {
          depth = Math.max(0, depth - 1);
        } else if (c == ';') {
          comment = true;
        } else if (c == '"') {
          quote = true;
        }
      }
    }
  }

  /** 真的策略几千个。太多时不能悄悄不收：少收了会变成「没有声明」 */
  private static void few(Set<String> to, String s) throws RomException {
    if (to.size() >= 100000) throw RomException.big("策略里的类型太多，不检查");
    to.add(s);
  }

  /** property_contexts：属性名 → 类型 */
  static void contexts(String s, Map<String, String> to) {
    for (String l : s.split("\n")) {
      l = l.trim();
      if (l.isEmpty() || l.charAt(0) == '#') continue;
      String[] w = l.split("\\s+");
      if (w.length < 2 || w[0].length() > LONG || w[1].length() > LONG || to.size() > 100000) continue;
      String[] c = w[1].split(":");
      if (c.length >= 3) to.put(w[0], c[2]);
    }
  }

  // ---- 厂商接口的名字 ----

  /** vendor.xxx…IYyy（AIDL）、vendor.xxx@1.0::IYyy（HIDL） */
  private static final Pattern HAL =
      Pattern.compile("vendor\\.[a-z0-9_]+(\\.[A-Za-z0-9_]+)*(@\\d+\\.\\d+::|\\.)I[A-Z][A-Za-z0-9_]*");

  /**
   * 从二进制里挑出厂商接口的名字，去掉末尾的接口实例。to 最多放 5000 个。
   * AIDL 生成的 Java 里，名字的点写成 $（运行时才换回来），这里当成点。
   */
  static void hals(InputStream in, Collection<String> to, Guard g) throws IOException {
    byte[] buf = new byte[1 << 16];
    byte[] run = new byte[256];
    int len = 0, n;
    while ((n = in.read(buf, 0, buf.length)) > 0) {
      g.tick();
      for (int i = 0; i < n; i++) {
        byte c = buf[i];
        if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '.' || c == '$' || c == '_' || c == '@' || c == ':') {
          if (len < run.length) run[len] = c == '$' ? (byte) '.' : c;
          len++;
        } else {
          if (len >= 12 && len <= run.length) hal(run, len, to);
          len = 0;
        }
      }
    }
    if (len >= 12 && len <= run.length) hal(run, len, to);
  }

  private static void hal(byte[] run, int len, Collection<String> to) {
    // dex 的字符串前面有一个长度字节，可能正好也是字母
    int p = run[0] == 'v' && run[1] == 'e' ? 0 : 1;
    if (run[p] != 'v' || run[p + 1] != 'e' || run[p + 2] != 'n' || run[p + 3] != 'd' || run[p + 4] != 'o' || run[p + 5] != 'r' || run[p + 6] != '.') return;
    Matcher m = HAL.matcher(new String(run, p, len - p, StandardCharsets.ISO_8859_1));
    if (m.lookingAt() && to.size() < 5000) to.add(m.group());
  }
}
