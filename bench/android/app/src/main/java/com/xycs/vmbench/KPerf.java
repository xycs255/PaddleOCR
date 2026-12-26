package com.xycs.vmbench;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 性能探针：不开虚拟机，直接在 App 里量几件决定内核下一步怎么改的事（E2–E9）。量的部分在 bench/native/kperf.c，
 * 起进程、性能提示、存结果在 {@link KPerfRun}；这里只有读结果和对照门槛，不依赖 Android。
 *
 * <p>结果就是那次的输出，每行以 {@link #PRE} 开头：「实验名 键=值 …」。改键名时 kperf.c 要一起改。
 * 「过」的意思是「值得照计划去改」，不是手机好不好；量不出来的写「没测成」，不当成没过。
 */
final class KPerf {
  static final String TITLE = "性能探针", PRE = "kperf-probe: ", LIB = "libkperf.so";
  /** 手机现在是什么状态，由用户自己说（App 不改手机的设置） */
  static final String[] STATE = {"平时", "高性能模式", "加进了游戏列表"};
  /** 全测的次序；中间插着 App 自己做的「性能提示」（{@link KPerfHint}） */
  static final List<String> FIRST = Collections.unmodifiableList(Arrays.asList("e7", "e5", "e9")),
      REST = Collections.unmodifiableList(Arrays.asList("e4", "e3", "e7", "e2", "e6", "e8", "e7")),
      CAP = Collections.unmodifiableList(Arrays.asList("e5", "e9"));
  static final String HINT = "hint", VM = "e9vm";

  static final int NONE = 0, YES = 1, NO = 2;
  static final String[] MARK = {"没测成", "过", "没过"};

  private KPerf() {}

  static String name(String exp) {
    switch (exp) {
      case "e2": return "直接映射系统文件";
      case "e3": return "匿名内存换一种映射法";
      case "e4": return "在同一个核上换人";
      case "e5": return "满载时的核频";
      case "e6": return "很多进程映射同一块内存";
      case "e7": return "整块的 2 MB 内存";
      case "e8": return "最热的几条指令";
      case "e9": return "线程有没有被限频";
      case VM: return "虚拟机的线程有没有被限频";
      case HINT: return "性能提示";
      default: return exp;
    }
  }

  /** 一行输出 */
  static final class Line {
    final String exp, raw;
    final Map<String, String> kv = new LinkedHashMap<>();

    Line(String raw) {
      this.raw = raw;
      String[] f = raw.substring(PRE.length()).trim().split(" +");
      exp = f[0];
      for (int i = 1; i < f.length; i++) {
        int e = f[i].indexOf('=');
        if (e > 0) kv.put(f[i].substring(0, e), f[i].substring(e + 1));
        else kv.put(f[i], "");
      }
    }

    boolean has(String k) {
      return kv.containsKey(k);
    }

    String get(String k) {
      String v = kv.get(k);
      return v == null ? "" : v;
    }

    /** 数；没有、不是数是 NaN（和谁比都不成立）。末尾的 % 不算 */
    double num(String k) {
      String v = get(k);
      if (v.endsWith("%")) v = v.substring(0, v.length() - 1);
      try {
        return Double.parseDouble(v);
      } catch (NumberFormatException e) {
        return Double.NaN;
      }
    }

    long integer(String k, long none) {
      try {
        return Long.parseLong(get(k));
      } catch (NumberFormatException e) {
        return none;
      }
    }
  }

  /** 一项的结论 */
  static final class Item {
    final String exp;
    final int state;
    final String why;

    Item(String exp, int state, String why) {
      this.exp = exp;
      this.state = state;
      this.why = why;
    }

    String text() {
      return MARK[state] + " " + exp.toUpperCase(Locale.ROOT) + " " + name(exp) + "：" + why;
    }
  }

  static final class Report {
    final List<Line> lines = new ArrayList<>();
    String app = "";
    long time;
    /** {@link #STATE} 的下标 */
    int phone;
    /** 装过别的版本以后，这是旧的 */
    boolean old;

    static Report parse(String text) {
      Report r = new Report();
      for (String l : text.split("\n")) r.add(l);
      return r;
    }

    /** 没有这个文件、里面没有一行是我们的：null */
    static Report load(File f) {
      if (!f.isFile()) return null;
      try (FileInputStream in = new FileInputStream(f)) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        for (int n; o.size() < 128 << 10 && (n = in.read(b)) > 0; ) o.write(b, 0, n);
        Report r = parse(new String(o.toByteArray(), StandardCharsets.UTF_8));
        return r.lines.isEmpty() ? null : r;
      } catch (IOException e) {
        return null;
      }
    }

    void add(String raw) {
      if (!raw.startsWith(PRE) || raw.length() < PRE.length() + 2) return;
      Line l = new Line(raw);
      lines.add(l);
      if (!l.exp.equals("run")) return;
      app = l.get("app");
      time = l.integer("at", 0);
      phone = (int) Math.max(0, Math.min(STATE.length - 1, l.integer("state", 0)));
    }

    /** 这个实验里第一行：有 key 这个键，值是 want（null = 随便） */
    Line line(String exp, String key, String want) {
      for (Line l : lines) if (l.exp.equals(exp) && l.has(key) && (want == null || l.get(key).equals(want))) return l;
      return null;
    }

    private Line last(String exp, String key) {
      Line r = null;
      for (Line l : lines) if (l.exp.equals(exp) && l.has(key)) r = l;
      return r;
    }

    /** 至少有一个实验做完了：值得换掉上次的结果 */
    boolean useful() {
      for (Line l : lines) if (l.get("end").equals("ok")) return true;
      return last(VM, "secs") != null;
    }

    /** 从头做到了尾 */
    boolean whole() {
      Line e = last("run_end", "why");
      return e != null && e.get("why").equals("done");
    }

    /** 没有数的原因 */
    private String missing(String exp) {
      Line e = last(exp, "end"), s = last(exp, "skip"), x = null;
      for (Line l : lines) if (l.exp.equals(exp) && l.has("err") && !l.get("err").equals("0")) x = l;  // 很多行正常时也写 err=0
      if (e == null && s != null) return s.get("reason").equals("budget") ? "时间不够，没轮到它" : "跳过了（" + s.get("reason") + "）";
      if (s != null && s.get("reason").equals("space")) return "手机空间不够（要空出 1 GB）";
      if (x != null && x.get("err").equals("seccomp")) return "手机不让 App 用这个系统调用（" + x.get("nr") + " 号）";
      if (e == null) return last(exp, "begin") != null ? "做到一半停了" : "没做";
      switch (e.get("end")) {
        case "timeout": return "做得太久，到时间停了";
        case "signal": return "测的程序崩了（信号 " + e.get("sig") + "）";
        case "stopped": return "做到一半停了";
        case "nofork": return "手机不让再开进程";
        default: return x != null ? "出错（" + x.get("err") + (x.has("errno") ? " " + errno(x.integer("errno", 0)) : "") + "）" : "没有得到结果";
      }
    }

    private Item none(String exp) {
      return new Item(exp, NONE, missing(exp));
    }

    private boolean did(String exp) {
      for (Line l : lines) if (l.exp.equals(exp)) return true;
      return false;
    }

    List<Item> items() {
      List<Item> r = new ArrayList<>();
      if (did("e4")) r.add(e4());
      if (did("e3")) r.add(e3());
      if (did("e2")) r.add(e2());
      if (did("e5")) r.add(e5());
      if (did(HINT)) r.add(hint());
      if (did("e6")) r.add(e6());
      if (did("e7")) r.add(e7());
      if (did("e8")) r.add(e8());
      if (did("e9")) r.add(e9("e9"));
      if (did(VM)) r.add(e9(VM));
      return r;
    }

    // ---- 每一项的门槛：性能计划第 4 节 ----

    private Item e2() {
      Line m = line("e2", "map", null), x = line("e2", "exec", null), t = line("e2", "thr", "1"), c = line("e2", "cold", "normal");
      if (m == null) return none("e2");
      String cold = c == null ? "" : "；不在内存里时读一页，一百次里最慢的那次 " + us(c.num("p99_us"));
      if (m.integer("private_rx", 0) != 0) {
        return new Item("e2", NO, "手机不让把 App 的文件映射成能执行的（" + errno(m.integer("private_rx", 0)) + "）" + (t == null ? "" : "；只读的每页快 " + x(t.num("ratio"))) + cold);
      }
      if (x == null || !x.get("run").equals("ok")) return new Item("e2", NO, "映射得上，跳进去执行不行" + (x == null ? "" : "（" + x.get("run") + " " + x.get("sig") + "）") + cold);
      if (t == null) return none("e2");
      if (t.integer("bad", 0) != 0) return new Item("e2", NONE, "读出来的内容不对，这次不算");
      double r = t.num("ratio");
      return new Item("e2", r >= 3 ? YES : NO, "能映射成能执行的；每页 " + us(t.num("direct_ns") / 1e3) + "，现在的做法 " + us(t.num("scatter_ns") / 1e3) + "，快 " + x(r) + "（要 3 倍）" + cold);
    }

    private Line mode(String m) {
      return line("e3", "mode", m);
    }

    private static double least(Line a, Line b, String k) {
      double x = a == null ? Double.NaN : a.num(k), y = b == null ? Double.NaN : b.num(k);
      return Double.isNaN(x) ? y : Double.isNaN(y) ? x : Math.min(x, y);
    }

    /**
     * 窗口（userfaultfd）和稀疏帧整簇授权比，不和「一页一页映射」比：后者 v160 的连续流已经不是那样了，而整簇授权简单得多，
     * 窗口要快出 1.5 倍才值得。整簇授权和 v160 比多少只写出来，不判：它的好处在段数和回收，不在单价。
     */
    private Item e3() {
      Line g = mode("hole16"), uz = mode("uz16"), rg = mode("r35hole16"), ru = mode("r35uz"), old = mode("block32"), warm = mode("warm32"), an = mode("anon"), u = line("e3", "uffd", null);
      if (g == null || old == null || warm == null) return none("e3");
      double grant = least(g, mode("hole16p"), "ns1"), grant32 = least(mode("hole32"), mode("hole32p"), "ns1");
      StringBuilder b = new StringBuilder("；整簇授权一次 32 页，每页 " + us(grant32 / 1e3) + "，v160 现在 " + us(warm.num("ns1") / 1e3) + "（旧页重用）到 " + us(old.num("ns1") / 1e3) + "（现要）");
      if (an != null) b.append("，全交给手机 ").append(us(an.num("ns1") / 1e3));
      Line one = null, many = null;
      for (Line l : lines) {
        if (!l.exp.equals("e3") || !l.has("punch") || l.integer("err", 0) != 0) continue;
        if (one == null) one = l;
        many = l;
      }
      if (one != null) b.append("；还一页给手机 ").append(us(one.num("page_ns") / 1e3));
      if (many != one) b.append("，").append(many.get("procs")).append(" 个进程映着时 ").append(us(many.num("page_ns") / 1e3));
      if (uz == null) return new Item("e3", NO, "窗口的做法这台手机用不了" + (u == null ? "" : "（" + errno(u.integer("use_err", 0)) + "）") + "，用整簇授权" + b);
      Line ck = line("e3", "check", null);
      if (ck != null && (ck.integer("cont", 1) != 1 || ck.integer("dontneed_refault", 1) != 1 || ck.integer("hole_caught", 1) != 1)) {
        return new Item("e3", NO, "窗口的做法开得起来，但页的内容或者空洞对不上，用整簇授权" + b);
      }
      if (rg == null || ru == null) return none("e3");
      double f = grant / uz.num("ns1"), r = rg.num("ns1") / ru.num("ns1"), m4 = uz.num("mpps4"), m8 = uz.num("mpps8");
      boolean more = m8 >= m4 * 0.95, ok = Math.max(f, r) >= 1.5 && Math.min(f, r) >= 1 && more;
      return new Item("e3", ok ? YES : NO, "窗口比整簇授权：连续写快 " + x(f) + "，零散写快 " + x(r) + "（要有一样到 1.5 倍，另一样不能更慢）；8 个线程一共每秒 " + wan(m8) + "页，4 个线程 " + wan(m4)
          + (more ? "" : "，线程多了反而少") + (ok ? "" : "；先做整簇授权，窗口不做") + b);
    }

    private Line place(String p, String load) {
      for (Line l : lines) if (l.exp.equals("e4") && l.get("place").equals(p) && l.get("load").equals(load) && l.num("n") > 0) return l;
      return null;
    }

    /** 和现在的配置比要少一半，而且要比「只是不转」明显好（再少四分之一）：不然改一个参数就行，用不着绑核 */
    private Item e4() {
      Line now = place("now", "2"), sh = place("short", "2"), no = place("nospin", "2"), here = place("here", "2"), tab = place("table", "2"), n0 = place("now", "0"), h0 = place("here", "0");
      if (now == null || here == null || sh == null && no == null) return none("e4");
      if (here.integer("aff_err", 0) != 0) return new Item("e4", NO, "手机不让给别的进程设绑核（" + errno(here.integer("aff_err", 0)) + "）");
      if (!(here.num("sets") * 200 >= here.num("n"))) return new Item("e4", NONE, "就地换人几乎没有改过绑核（" + here.get("sets") + " 次），量到的不是它");
      double a = now.num("avg_us"), p = now.num("p99_us"), c = least(sh, no, "avg_us"), b = here.num("avg_us"), q = here.num("p99_us");
      String how = "就地绑核";
      if (tab != null && tab.integer("aff_err", 0) == 0 && tab.num("avg_us") < b && tab.num("p99_us") <= p) {
        how = "固定表绑核";
        b = tab.num("avg_us");
        q = tab.num("p99_us");
      }
      boolean half = b <= a / 2 && q <= p, own = b <= c * 0.75;
      return new Item("e4", half && own ? YES : NO, "有别的程序抢核时，交接一次平均：现在 " + us(a) + "，只是不转 " + us(c) + "，" + how + " " + us(b) + "（要比现在少一半，还要比只是不转再少四分之一）；一百次里最慢的 " + us(p) + " → " + us(q) + "（不能更慢）"
          + (!own && c <= a * 0.75 ? "；好处多半来自不转，先把 cohost_park_us 改成 0 试" : "") + (n0 == null || h0 == null ? "" : "；没人抢时现在 " + us(n0.num("avg_us")) + "，就地绑核 " + us(h0.num("avg_us"))));
    }

    private Item e5() {
      List<String> parts = new ArrayList<>();
      double best = -1;
      boolean known = false, read = false;
      for (Line l : lines) {
        if (!l.exp.equals("e5") || !l.has("cpus")) continue;
        read |= l.has("cap_med");
        double base = l.num("base"), share = base > 0 ? l.num("above") : l.num("full");
        known |= base > 0;
        if (share > best) best = share;
        parts.add(cap(l));
      }
      if (parts.isEmpty()) return none("e5");
      String all = join("；", parts);
      if (!read) return new Item("e5", NONE, "读不到核频上限；" + all);
      return new Item("e5", best >= 50 ? YES : NO, "「" + STATE[phone] + "」时，上限" + (known ? "高于平时那一档" : "接近硬件上限") + "的时间最多占 " + Math.round(Math.max(0, best)) + "%（要 50%）；" + all);
    }

    private static String cap(Line l) {
      return "核 " + l.get("cpus") + " " + (l.has("cap_med") ? "上限 " + l.get("cap_med") + (l.num("hw") > 0 ? "（硬件 " + l.get("hw") + "）" : "") + "，" : "") + "实际 " + l.get("real_first") + " → " + l.get("real_last") + " MHz";
    }

    /** 几种状态放一起比的那一行；没测成是 null */
    String capLine() {
      List<String> parts = new ArrayList<>();
      for (Line l : lines) if (l.exp.equals("e5") && l.has("cpus")) parts.add(cap(l));
      return parts.isEmpty() ? null : STATE[phone] + "：" + join("；", parts);
    }

    private Item hint() {
      Line s = line(HINT, "session", null);
      if (s == null) return none(HINT);
      if (!s.get("session").equals("ok")) return new Item(HINT, NO, "这台手机不给建性能提示会话（" + s.get("session") + "）");
      double best = -1;
      for (Line l : lines) if (l.exp.equals(HINT) && l.has("cpus") && l.num("raised") > best) best = l.num("raised");
      Line w = line(HINT, "work_ratio", null), o = line(HINT, "other_process", null);
      String more = (w == null ? "" : "；同样时间做的活是没有它时的 " + w.get("work_ratio") + " 倍")
          + (o == null ? "" : o.get("other_process").equals("ok") ? "；别的进程的线程也收" : "；别的进程的线程不收，虚拟机的线程用不上它");
      if (best < 0) return new Item(HINT, NONE, "读不到核频上限" + more);
      return new Item(HINT, best >= 50 ? YES : NO, "建了会话以后，核频上限变高的时间占 " + Math.round(best) + "%（要 50%）" + more);
    }

    private Item e6() {
      Line l = line("e6", "procs", "4");
      if (l == null) return none("e6");
      double m = l.num("mmap_ratio"), u = l.num("unmap_ratio"), c = l.num("clone_ratio"), w = Math.max(m, Math.max(u, c));
      return new Item("e6", w >= 1.5 ? YES : NO, "4 个进程用同一块内存，和各用各的比：映射慢 " + x(m) + "，卸掉慢 " + x(u) + "，新建进程慢 " + x(c) + "（任一样到 1.5 倍就值得分开）");
    }

    private Item e7() {
      List<String> parts = new ArrayList<>();
      long done = 0, tried = 0, err = 0;
      String up = "?";
      for (Line l : lines) {
        if (!l.exp.equals("e7")) continue;
        if (l.has("app_up_s")) up = l.get("app_up_s");
        if (!l.get("kind").equals("memfd") || !l.has("tried")) continue;
        done += l.integer("done", 0);
        tried += l.integer("tried", 0);
        if (l.integer("done", 0) == 0) err = l.integer("errno", 0);
        parts.add("App 开了 " + up + " 秒时 " + l.get("done") + "/" + l.get("tried"));
      }
      if (tried == 0) return none("e7");
      return new Item("e7", done > 0 ? YES : NO, "要到的块数：" + join("，", parts) + (done == 0 ? "（" + errno(err) + "）" : ""));
    }

    private Item e8() {
      Line p = line("e8", "old_ns", null);
      if (p == null) return none("e8");
      double in = p.num("old_ns") - p.num("inl_ns"), rel = p.num("inl_ns") - p.num("inl_rel_ns"), lse = p.num("inl_rel_ns") - p.num("inl_lse_ns");
      return new Item("e8", in >= 10 || rel >= 3 || lse >= 3 ? YES : NO, String.format(Locale.ROOT,
          "一对关中断加锁 %.0f 纳秒；内联省 %.1f（要 10）%s，换释放写省 %.1f（要 3）%s，换 LSE 省 %.1f（要 3）%s",
          p.num("old_ns"), in, tick(in >= 10), rel, tick(rel >= 3), p.num("inl_lse_ns") < 0 ? 0 : lse, tick(lse >= 3 && p.num("inl_lse_ns") >= 0)));
    }

    private Item e9(String exp) {
      Line l = last(exp, exp.equals(VM) ? "secs" : "samples");
      if (l == null) return none(exp);
      if (l.get("uclamp").equals("none")) return new Item(exp, NONE, "手机的内核没有这个功能");
      double low = l.num("below1024"), n = l.num(exp.equals(VM) ? "looked" : "samples");
      if (!(n > 0)) return new Item(exp, NONE, l.integer("err", 0) == 0 ? "没找到在忙的线程" : "一个线程都没读到（" + errno(l.integer("err", 0)) + "）");
      String at = exp.equals(VM) ? "看了 " + l.get("secs") + " 秒，" : "";
      return low > 0 ? new Item(exp, YES, at + "有：读了 " + l.get(exp.equals(VM) ? "looked" : "samples") + " 次，" + l.get("below1024") + " 次低于 1024，最低 " + l.get("util_max_min"))
          : new Item(exp, NO, at + "没看到单个线程被限。整组的限制和厂商自己的办法这里看不到");
    }

    /** 测的时候手机怎么样 */
    String env() {
      List<String> r = new ArrayList<>();
      Line h = line("run", "app", null), e = line("run_end", "why", null);
      r.add(h != null && h.get("kind").equals("vm") ? "虚拟机开着" : STATE[phone]);
      if (h != null) {
        if (h.integer("saver", 0) == 1) r.add("省电模式开着");
        if (h.integer("charging", 0) == 1) r.add("充着电");
        if (h.integer("few", 0) == 1) r.add("子进程限制没停用，换人只用 24 个进程测");
        long hot = Math.max(h.integer("thermal", 0), e == null ? 0 : e.integer("thermal", 0));
        if (hot > 0) r.add("手机发热（" + hot + " 级）");
      }
      if (e != null && e.integer("away", 0) == 1) r.add("中途离开过，核频和换人可能不准");
      if (!whole()) r.add(e == null ? "没跑完，App 中途没了" : e.get("why").equals("cancel") ? "中途停了" : "没跑完");
      return join("，", r);
    }

    String summary() {
      int[] n = new int[MARK.length];
      List<Item> l = items();
      for (Item i : l) n[i.state]++;
      return l.isEmpty() ? "没有得到结果" : "过 " + n[YES] + " 项，没过 " + n[NO] + " 项" + (n[NONE] > 0 ? "，没测成 " + n[NONE] + " 项" : "");
    }

    /** 开头那行和结论，不带原始数字 */
    String head() {
      StringBuilder b = new StringBuilder("App ").append(app).append("，").append(env()).append("；").append(summary()).append('\n');
      for (Item i : items()) b.append(i.text()).append('\n');
      return b.toString();
    }

    String full() {
      StringBuilder b = new StringBuilder(head());
      for (Line l : lines) b.append(l.raw).append('\n');
      return b.toString();
    }
  }

  /** 摘要里原始数字放不下时，先留哪个的 */
  private static final List<String> FIRST_KEPT = Arrays.asList("run", "env", "e4", "e3", "e2", "e5", HINT, VM, "e9", "e6", "e7", "e8", "run_end");

  /**
   * 诊断摘要里的一段：每份结果的结论，再放原始数字，一共不超过 max 个字。all 可以是 null；caps 是只测核频的几份、vm 是看虚拟机线程的那份。
   * 一份都没有是空串。
   */
  static String section(Report all, List<Report> caps, Report vm, int max) {
    StringBuilder b = new StringBuilder();
    List<Report> l = new ArrayList<>();
    if (all != null) l.add(all);
    l.addAll(caps);
    if (vm != null) l.add(vm);
    if (l.isEmpty()) return "";
    b.append("==").append(TITLE).append("==\n");
    for (Report r : l) b.append(r.head());
    int kept = 0, cut = 0;
    StringBuilder raw = new StringBuilder();
    for (String e : FIRST_KEPT) {
      for (Report r : l) {
        for (Line x : r.lines) {
          if (!x.exp.equals(e) || x.has("begin") || x.get("end").equals("ok")) continue;
          if (b.length() + raw.length() + x.raw.length() + 40 > max) cut++;
          else {
            raw.append(x.raw).append('\n');
            kept++;
          }
        }
      }
    }
    b.append(raw);
    if (cut > 0) b.append("（还有 ").append(cut).append(" 行原始数字，在").append(TITLE).append("那一页点「复制」）\n");
    return b.toString();
  }

  // ---- 小工具 ----

  static String join(String sep, List<String> l) {
    StringBuilder b = new StringBuilder();
    for (String s : l) b.append(b.length() == 0 ? "" : sep).append(s);
    return b.toString();
  }

  private static String tick(boolean ok) {
    return ok ? "，值得" : "";
  }

  private static String x(double v) {
    return Double.isNaN(v) ? "? 倍" : String.format(Locale.ROOT, v < 10 ? "%.1f 倍" : "%.0f 倍", v);
  }

  private static String us(double v) {
    return Double.isNaN(v) ? "?" : v >= 10_000 ? String.format(Locale.ROOT, "%.0f 毫秒", v / 1000) : String.format(Locale.ROOT, v < 10 ? "%.1f 微秒" : "%.0f 微秒", v);
  }

  /** 百万次每秒 → 万 */
  private static String wan(double mpps) {
    return Double.isNaN(mpps) ? "?" : String.format(Locale.ROOT, "%.0f 万", mpps * 100);
  }

  static String errno(long e) {
    return e == 1 ? "不许，EPERM" : e == 13 ? "不许，EACCES" : e == 12 ? "要不到内存，ENOMEM" : e == 22 ? "不支持，EINVAL" : e == 38 ? "没有这个调用，ENOSYS" : "错误号 " + e;
  }
}
