package com.xycs.vmbench.labapp.engine;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把引擎各个测试交出来的文字（G0 探针行、诊断摘要里的 G2 一节、M1 / C0 的结果）解析成几个数字 / 短码。
 * 只认固定格式；认不出就给「没有」，永远不抛异常。输出里的字符串只有 [A-Za-z0-9_-] 的短码。
 * 格式来源：GpuVerdict（G0 PASS|FAIL|SKIP|INFO 行）、LogDigest.G2（"G2 自检 结论："）、引擎 m1Run / c0Run 的结果文本。
 * ResultParsersTest 用这些类的真实输出样本固定格式。
 */
public final class ResultParsers {
  private ResultParsers() {}

  private static final Pattern GATE = Pattern.compile("\\bgate=([A-Za-z0-9_-]{1,24})");
  private static final Pattern G2_COUNTS = Pattern.compile("通过 (\\d{1,6}) 失败 (\\d{1,6}) 跳过 (\\d{1,6})");
  private static final Pattern G2_CONCL = Pattern.compile("结论：(通过|失败|跳过|不完整)");
  private static final Pattern NS = Pattern.compile("^\\s*(\\d{1,12}) ns");
  private static final Pattern C0_GATE = Pattern.compile("C0 门槛：(\\d{1,3})/(\\d{1,3})");

  /** G0 探针行的汇总 */
  public static final class G0 {
    public final int pass, fail, skip;
    /** 判决行里的 gate=，没有是 "none" */
    public final String gate;
    /** 有 qti.* 的检查行（QTI 阶段真的跑了） */
    public final boolean qtiRan;

    G0(int pass, int fail, int skip, String gate, boolean qtiRan) {
      this.pass = pass;
      this.fail = fail;
      this.skip = skip;
      this.gate = gate;
      this.qtiRan = qtiRan;
    }
  }

  /** 数 "G0 PASS|FAIL|SKIP" 开头的行（同一个检查 id 重复出现只数一次，取最重的：FAIL > SKIP > PASS）；取第一条判决行的 gate= */
  public static G0 g0(String text) {
    int pass = 0, fail = 0, skip = 0;
    String gate = "none";
    boolean gateSet = false, qti = false;
    java.util.Map<String, String> byId = new java.util.LinkedHashMap<String, String>();
    if (text != null) {
      for (String l : text.split("\n", -1)) {
        if (!l.startsWith("G0 ")) continue;
        String[] t = l.split(" +", 4);
        if (t.length < 3) continue;
        String st = t[1], id = t[2];
        if (id.startsWith("qti.")) qti = true;
        if ("INFO".equals(st)) {
          if (!gateSet && id.contains("verdict")) {
            Matcher m = GATE.matcher(l);
            if (m.find()) {
              gate = m.group(1);
              gateSet = true;
            }
          }
          continue;
        }
        if (!"PASS".equals(st) && !"FAIL".equals(st) && !"SKIP".equals(st)) continue;
        String old = byId.get(id);
        if (old == null || rank(st) > rank(old)) byId.put(id, st);
      }
    }
    for (String st : byId.values()) {
      if ("PASS".equals(st)) pass++;
      else if ("FAIL".equals(st)) fail++;
      else skip++;
    }
    return new G0(pass, fail, skip, gate, qti);
  }

  private static int rank(String s) {
    return "FAIL".equals(s) ? 3 : "SKIP".equals(s) ? 2 : 1;
  }

  /** 只留 "G0 " 开头的行（探针文件里别的行是表头和机型），每行清成可见 ASCII、≤300 字；总长 ≤ max */
  public static String g0Lines(String text, int max) {
    StringBuilder out = new StringBuilder();
    if (text == null) return "";
    for (String l : text.split("\n", -1)) {
      if (!l.startsWith("G0 ")) continue;
      String s = asciiLine(l, 300);
      if (out.length() + s.length() + 1 > max) break;
      out.append(s).append('\n');
    }
    return out.toString();
  }

  /** G2 自检一节的汇总 */
  public static final class G2 {
    /** PASS / FAIL / SKIP / INCOMPLETE / NONE */
    public final String gate;
    public final int pass, fail, skip;
    /** 这一节里 "G2 " 开头的行（已清成可见 ASCII），没有是空串 */
    public final String lines;

    G2(String gate, int pass, int fail, int skip, String lines) {
      this.gate = gate;
      this.pass = pass;
      this.fail = fail;
      this.skip = skip;
      this.lines = lines;
    }
  }

  /** 从诊断摘要里取 "==G2 自检==" 一节，解析 "G2 自检 结论：…（通过 n 失败 n 跳过 n；…）" */
  public static G2 g2(String digest) {
    String sec = section(digest, "G2 自检");
    if (sec == null) return new G2("NONE", 0, 0, 0, "");
    String gate = "INCOMPLETE";
    int pass = 0, fail = 0, skip = 0;
    StringBuilder lines = new StringBuilder();
    for (String l : sec.split("\n", -1)) {
      if (!l.startsWith("G2 ")) continue;
      if (l.startsWith("G2 自检 结论：")) {
        Matcher c = G2_CONCL.matcher(l);
        if (c.find()) gate = "通过".equals(c.group(1)) ? "PASS" : "失败".equals(c.group(1)) ? "FAIL" : "跳过".equals(c.group(1)) ? "SKIP" : "INCOMPLETE";
        Matcher n = G2_COUNTS.matcher(l);
        if (n.find()) {
          pass = Integer.parseInt(n.group(1));
          fail = Integer.parseInt(n.group(2));
          skip = Integer.parseInt(n.group(3));
        }
        continue;
      }
      lines.append(asciiLine(l, 240)).append('\n');
    }
    return new G2(gate, pass, fail, skip, lines.toString());
  }

  /** 取诊断摘要里 "==标题==" 到下一个 "==…==" 标题行之间的内容；没有这一节返回 null */
  public static String section(String digest, String title) {
    if (digest == null) return null;
    String head = "==" + title + "==";
    StringBuilder out = null;
    for (String l : digest.split("\n", -1)) {
      String t = l.trim();
      if (out == null) {
        if (t.equals(head)) out = new StringBuilder();
        continue;
      }
      if (t.length() > 4 && t.startsWith("==") && t.endsWith("==")) break;
      out.append(l).append('\n');
    }
    return out == null ? null : out.toString();
  }

  /** M1 结果里的几个数字 */
  public static final class M1 {
    /** 同址入口往返 ns；没测到 -1 */
    public final int entryNs, nativeNs;
    /** "M1 门槛 1000 ns：通过" */
    public final boolean pass;

    M1(int entryNs, int nativeNs, boolean pass) {
      this.entryNs = entryNs;
      this.nativeNs = nativeNs;
      this.pass = pass;
    }
  }

  public static M1 m1(String text) {
    int entry = -1, nat = -1;
    boolean pass = false;
    if (text != null) {
      String[] ls = text.split("\n", -1);
      for (int i = 0; i < ls.length; i++) {
        String t = ls[i].trim();
        if (t.equals("同址入口（不进宿主内核）") && i + 1 < ls.length) entry = ns(ls[i + 1]);
        else if (t.equals("原生系统调用（手机本身）") && i + 1 < ls.length) nat = ns(ls[i + 1]);
        else if (t.startsWith("M1 门槛 1000 ns：通过")) pass = true;
      }
    }
    return new M1(entry, nat, pass);
  }

  private static int ns(String line) {
    Matcher m = NS.matcher(line);
    if (!m.find()) return -1;
    try {
      long v = Long.parseLong(m.group(1));
      return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** C0 结果末尾的 "C0 门槛：n/7"：{通过数, 总数}；没有返回 null */
  public static int[] c0(String text) {
    if (text == null) return null;
    Matcher m = C0_GATE.matcher(text);
    if (!m.find()) return null;
    return new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
  }

  /** 引擎的结果弹窗末尾会附一段「App 版本 …，Android …，机型」设备行：不要，只留测试本身 */
  public static String stripDeviceLine(String text) {
    if (text == null) return null;
    int i = text.lastIndexOf("\n\nApp 版本");
    return i >= 0 ? text.substring(0, i) : text;
  }

  /** 可见 ASCII（其余变 ?，控制字符变空格），截到 max 字，去尾空格 */
  static String asciiLine(String s, int max) {
    StringBuilder b = new StringBuilder(Math.min(s.length(), max));
    for (int i = 0; i < s.length() && b.length() < max; i++) {
      char c = s.charAt(i);
      if (c >= 0x20 && c <= 0x7e) b.append(c);
      else if (c < 0x20 || c == 0x7f) b.append(' ');
      else b.append('?');
    }
    int e = b.length();
    while (e > 0 && b.charAt(e - 1) == ' ') e--;
    return b.substring(0, e);
  }
}
