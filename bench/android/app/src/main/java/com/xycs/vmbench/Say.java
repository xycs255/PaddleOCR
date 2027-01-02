package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 引擎的话 → 给人看的话。引擎里一句话常常既写日志、存盘、拿来判断，又要显示：那些都留着中文原文不动，只在要显示的地方包一层
 * {@link #of}，按 {@link SayTable} 换成现在语言的资源（照系统设置写法的中文，或英文）。以前存下的中文记录也走这里，照样能显示。
 *
 * <p>整句对不上时按标点拆开，每一段都认得才拼起来；有一段不认得，那一句原样显示。所以这里永远有字可显示，引擎的判断也不受影响。
 * 只给引擎的话用，不要拿它包虚拟机的名字、路径这些用户自己的字。返回值不要存进字段和文件（换语言会停在旧的）。哪个线程都能调。
 */
public final class Say {
  private static final int KEEP = 400, LONG = 6000;

  private static final Map<String, String> made = Collections.synchronizedMap(new LinkedHashMap<String, String>(64, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, String> e) {
      return size() > KEEP;
    }
  });

  /** 测试用：收下对不上的句子。平时是 null */
  static volatile Set<String> missed;

  private Say() {}

  /** 引擎的一句或几句话，换成给人看的。null 还是 null；没有中文的原样返回 */
  public static String of(String zh) {
    if (zh == null || zh.length() > LONG || !han(zh) || !Words.ready()) return zh;
    boolean cn = Words.zh();
    String key = (cn ? "z" : "e") + zh;
    String s = made.get(key);
    if (s == null) {
      s = new Say1(cn).all(zh);
      if (!cn) s = s.replaceAll("(?<=[ -~])、(?=[ -~])", ", ");  // 空位里原样带过来的「16、17」
      made.put(key, s);
    }
    return s;
  }

  /** 先把对照表建好；后台线程调 */
  static void warm() {
    of("正在启动");
  }

  static boolean han(String s) {
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= '\u4e00' && s.charAt(i) <= '\u9fff') return true;
    return false;
  }

  /** 一条对照，和它的空位里各是什么 */
  private static final class Hit {
    final SayTable.Row row;
    final String[] in;

    Hit(SayTable.Row row, String[] in) {
      this.row = row;
      this.in = in;
    }
  }

  /** 按第一个字分好堆的对照；没有空位的单放 */
  private static final class Index {
    static final HashMap<String, SayTable.Row> WHOLE = new HashMap<>();
    static final HashMap<Character, ArrayList<SayTable.Row>> FIRST = new HashMap<>();
    static final ArrayList<SayTable.Row> OPEN = new ArrayList<>();

    static {
      for (SayTable.Row r : SayTable.ROWS) {
        if (r.kind.length == 0) {
          WHOLE.put(r.zh, r);
        } else if (r.text[0].isEmpty()) {
          OPEN.add(r);
        } else {
          ArrayList<SayTable.Row> l = FIRST.get(r.text[0].charAt(0));
          if (l == null) FIRST.put(r.text[0].charAt(0), l = new ArrayList<>());
          l.add(r);
        }
      }
    }
  }

  /** 空位里的字，按字面从左到右找；对不上返回 null */
  static String[] match(SayTable.Row r, String s) {
    int n = r.kind.length, end = s.length() - r.text[n].length();
    if (!s.startsWith(r.text[0]) || !s.endsWith(r.text[n])) return null;
    String[] in = new String[n];
    int at = r.text[0].length();
    for (int i = 0; i < n; i++) {
      int to = i == n - 1 ? end : s.indexOf(r.text[i + 1], at + 1);
      if (to <= at || to > end) return null;
      in[i] = s.substring(at, to);
      if (r.kind[i] == 'n' && !number(in[i])) return null;
      at = to + (i == n - 1 ? 0 : r.text[i + 1].length());
    }
    return in;
  }

  private static boolean number(String s) {
    for (int i = 0; i < s.length(); i++) if ("0123456789.,+-–−".indexOf(s.charAt(i)) < 0) return false;
    return true;
  }

  /** 换一次用一个：记着这一次拆出来的每一段换成了什么 */
  private static final class Say1 {
    private static final String NONE = new String("");
    /** 短到谁都对得上的（「先{s}」），空位里的话译不出来就不算 */
    private static final int SURE = 4;
    private static final int DEEP = 12;
    /** 拼到句子中间时首字母照样大写的 */
    private static final Set<String> PROPER = new HashSet<>(Arrays.asList("Android", "Wi-Fi", "Numen", "Fast", "Safe", "Google", "Download",
        "Gallery", "Settings", "Systems", "Snapshots", "Troubleshooting", "Meizu", "Battery", "Root", "Ethernet", "Vulkan"));
    private static final String CUTS = "，：、";

    final boolean cn;
    /** 拆过的段：键前面的 s / l 是哪一种拆法 */
    final HashMap<String, String> known = new HashMap<>();

    Say1(boolean cn) {
      this.cn = cn;
    }

    String all(String s) {
      String[] l = s.split("\n", -1);
      for (int i = 0; i < l.length; i++) l[i] = line(l[i]);
      return String.join("\n", l);
    }

    private String line(String s) {
      if (!han(s)) return s;
      int a = 0, z = s.length();
      while (a < z && s.charAt(a) <= ' ') a++;
      while (z > a && s.charAt(z - 1) <= ' ') z--;
      String core = s.substring(a, z), r = tr(core, false, 0);
      if (r == null) {  // 有一句不认得：别的句子照样译
        StringBuilder b = new StringBuilder();
        boolean any = false, was = false;
        for (String one : core.split("(?<=。)")) {
          String t = tr(one, false, 0);
          any |= t != null;
          if (t == null && missed != null) missed.add(one);
          b.append(b.length() == 0 || cn || t == null && !was ? "" : " ").append(t == null ? one : cn ? t + (one.endsWith("。") ? "。" : "") : finish(t) + (one.endsWith("。") && !ended(finish(t)) ? "." : ""));
          was = t != null;
        }
        r = any ? b.toString() : core;
      }
      return s.substring(0, a) + finish(r) + s.substring(z);
    }

    /** 一段话；有认不得的部分就是 null。strict 时每个空位里的话也都要认得，先这样试；不行再放宽，空位里认不得的照原样 */
    private String tr(String s, boolean strict, int deep) {
      while (s.endsWith("。")) s = s.substring(0, s.length() - 1);
      if (s.isEmpty()) return null;
      if (!han(s)) return s;
      String key = (strict ? "s" : "l") + s, was = known.get(key);
      if (was != null) return was == NONE ? null : was;
      if (deep > DEEP) return null;
      known.put(key, NONE);
      String r = strict ? whole(s, true, deep) : tr(s, true, deep);
      if (r == null) r = parts(s, strict, deep);
      if (r == null && !strict) r = whole(s, false, deep);
      if (r != null) known.put(key, r);
      return r;
    }

    /** 整段对上一条 */
    private String whole(String s, boolean strict, int deep) {
      SayTable.Row w = Index.WHOLE.get(s);
      if (w != null) return fill(w, new String[0]);
      ArrayList<Hit> l = new ArrayList<>();
      hits(Index.FIRST.get(s.charAt(0)), s, l);
      hits(Index.OPEN, s, l);
      Collections.sort(l, (a, b) -> b.row.weight - a.row.weight);
      for (Hit h : l) {
        String[] in = new String[h.in.length];
        boolean ok = true;
        for (int i = 0; ok && i < in.length; i++) {
          char k = h.row.kind[i];
          String t = k == 's' || k == 't' ? tr(h.in[i], strict, deep + 1) : h.in[i];
          if (t == null && k == 's' && (strict || h.row.weight < SURE)) ok = false;
          if (strict && k == ' ' && cut(h.in[i])) ok = false;  // 名字里没有逗号：多半是把后面的话也吞进来了，先试着拆
          in[i] = t == null ? h.in[i] : t;
        }
        if (ok) return fill(h.row, in);
      }
      return null;
    }

    private static void hits(List<SayTable.Row> from, String s, ArrayList<Hit> to) {
      if (from != null) for (SayTable.Row r : from) {
        String[] in = match(r, s);
        if (in != null) to.add(new Hit(r, in));
      }
    }

    private static boolean cut(String s) {
      return han(s) && (s.indexOf('，') >= 0 || s.indexOf('；') >= 0 || s.indexOf('。') >= 0);
    }

    /** 按标点拆成前后两段，前一段尽量长；「甲（乙）」也算两段。引号、括号里的标点不拆 */
    private String parts(String s, boolean strict, int deep) {
      String p = paren(s, strict, deep);
      if (p != null) return p;
      for (char cut : new char[] {'。', '；', 0}) {
        int in = 0;
        for (int i = s.length() - 1; i > 0; i--) {
          char c = s.charAt(i);
          if (c == '」' || c == '）') in++;
          else if (c == '「' || c == '（') in--;
          if (in != 0 || i == s.length() - 1 || (cut == 0 ? CUTS.indexOf(c) < 0 : c != cut)) continue;
          String a = one(s.substring(0, i), strict, deep);
          if (a == null) continue;
          String b = tr(s.substring(i + 1), strict, deep + 1);
          if (b != null) return join(a, c, b);
        }
      }
      return null;
    }

    private String one(String s, boolean strict, int deep) {
      if (!han(s)) return s.isEmpty() ? null : s;
      String r = whole(s, true, deep + 1);
      if (r == null) r = paren(s, strict, deep);
      return r != null || strict ? r : whole(s, false, deep + 1);
    }

    private String paren(String s, boolean strict, int deep) {
      if (!s.endsWith("）")) return null;
      int in = 0;
      for (int i = s.length() - 1; i > 0; i--) {
        if (s.charAt(i) == '）') in++;
        if (s.charAt(i) != '（' || --in > 0) continue;
        String a = tr(s.substring(0, i), strict, deep + 1), b = a == null ? null : tr(s.substring(i + 1, s.length() - 1), strict, deep + 1);
        return b == null ? null : cn ? a + "（" + b + "）" : bare(a) + " (" + low(bare(b)) + ")";
      }
      return null;
    }

    private String join(String a, char cut, String b) {
      if (cn) return a + cut + b;
      if (cut == '：') return bare(a) + ": " + b;
      if (cut == '。' || cut == '；' || more(a) || more(b)) return bare(a) + ". " + b;
      return bare(a) + ", " + low(b);
    }

    private String fill(SayTable.Row r, String[] in) {
      if (r.id == 0) return in[0];
      String t = Words.get(r.id);
      if (in.length == 0) return t;
      StringBuilder b = new StringBuilder();
      for (int i = 0; i < t.length(); i++) {
        char c = t.charAt(i);
        if (c != '%' || i + 1 >= t.length()) {
          b.append(c);
        } else if (t.charAt(i + 1) == '%') {
          b.append('%');
          i++;
        } else if (i + 3 < t.length() && t.charAt(i + 2) == '$') {
          String v = bare(in[t.charAt(i + 1) - '1']);
          boolean mid = !cn && r.kind[t.charAt(i + 1) - '1'] == 's' && inside(b);
          b.append(mid ? low(v) : v);
          i += 3;
        } else {
          b.append(c);
        }
      }
      return b.toString();
    }

    /** 接在字、逗号或者左括号后面：在句子中间 */
    private static boolean inside(StringBuilder b) {
      int n = b.length();
      return n > 0 && (b.charAt(n - 1) == '(' || n > 1 && b.charAt(n - 1) == ' ' && (b.charAt(n - 2) == ',' || Character.isLetter(b.charAt(n - 2))));
    }

    private static boolean ended(String s) {
      return !s.isEmpty() && ".…!?".indexOf(s.charAt(s.length() - 1)) >= 0;
    }

    /** 不带句末的句号 */
    private static String bare(String s) {
      return s.endsWith(".") && !s.endsWith("..") || s.endsWith("。") ? s.substring(0, s.length() - 1) : s;
    }

    /** 不止一句的英文 */
    private static boolean more(String s) {
      for (int i = s.indexOf(". "); i >= 0; i = s.indexOf(". ", i + 1)) if (i + 2 < s.length() && !Character.isLowerCase(s.charAt(i + 2))) return true;
      return false;
    }

    private static String low(String s) {
      if (s.length() < 2 || !Character.isUpperCase(s.charAt(0)) || !Character.isLowerCase(s.charAt(1)) && s.charAt(1) != ' ') return s;
      int e = 0;
      while (e < s.length() && (Character.isLetter(s.charAt(e)) || s.charAt(e) == '-')) e++;
      String w = s.substring(0, e);
      for (int i = 1; i < w.length(); i++) if (Character.isUpperCase(w.charAt(i))) return s;
      return PROPER.contains(w) ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    /** 收尾：一句话不带句号，几句话的英文每句都带；引号用弯的 */
    private String finish(String s) {
      s = s.replace('「', '“').replace('」', '”');
      if (cn) return s.endsWith("。") ? s.substring(0, s.length() - 1) : s;
      return !more(s) ? bare(s) : ended(s) || s.endsWith("。") ? s : s + ".";
    }
  }
}
