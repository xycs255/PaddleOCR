package com.xycs.vmbench;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内核能力：开一次很短的虚拟机，让 vinit 只跑 /kcheck（android/vinit/kcheck.c）就关机，看内核缺哪些安卓 10–17 要用的东西。
 *
 * <p>没有磁盘，不进安卓，正式开机不跑它。起进程、取消和 {@link CohostCheck} 用同一套。**那次的日志就是结果**：头上一行记是谁测的，
 * 末尾一行记怎么结束的，看结果时重新读一遍。所以 App 或手机中途没了，也知道停在哪一项。
 *
 * <p>「开机必需」是 kcheck 的表标的，有的只是照代码推的，所以话不说满：没缺也不保证能开机。有意不做的（off）不算缺，单独放在最后。
 */
final class KernelCheck {
  static final String TITLE = "内核能力", FILE = "kcheck.log";
  /**
   * um_bpf_trace=1：跟踪类的 bpf 和 perf_event_open（补丁 0122）平时开机关着，只在这里打开真跑一遍；vmbatt=1：虚拟电池（补丁 0125）也只在这里带上。JIT（补丁 0129）不在这里开：内核开机时就会自测，出了错后面什么都测不到；kcheck 在最后才打开它。um_cpu_policy（补丁 0143）平常只有厂商系统带；um_psi_any（系统进程也能登记内存压力触发器）平常谁都不带：
   * 它一开，厂商的后台清理就能用了，会不会多关应用还没有真机证据。这两样只在自测里带上，不带就测不到
   */
  static final CohostCheck.Step STEP = new CohostCheck.Step("kcheck", TITLE, null, "/kcheck", false, Arrays.asList("vm.kcheck=only", "um_bpf_trace=1", "vmbatt=1", "um_cpu_policy=4320000", "um_psi_any=1"));
  /** vinit 自己限 2 分钟；这里再加上内核起来的时间 */
  static final long LIMIT_MS = 180_000;
  /** 日志最多存这么多：内核刷屏时别把手机写满。{@link Keep} 挑的和结尾那行不算在里面 */
  static final int LOG_MAX = 1 << 20;
  static final int BUDGET = 1500;
  private static final int MAX_KERNEL = 6, LINE_MAX = 200;
  /** kcheck_table.h 里的名字：把跟踪程序挂上去真跑的那几项（在表的最后），和补空表的那项 */
  private static final String RUNS = "bpf.run.", EMPTY_MAP = "bpf.gpu_mem_map", JIT = "bpf.jit", CALLBACK = "bpf.callback";
  private static final String HEAD = "#kcheck\t1\t", TAIL = "#end\t";
  /** API 级别 29–37 的叫法 */
  private static final int API0 = 29;
  private static final String[] NAME = {"10", "11", "12", "12L", "13", "14", "15", "16", "17"};

  private static final Pattern BEGIN = Pattern.compile("^KC begin api=\\d+ rows=(\\d+)");
  /** 换行是分开写的，别的 CPU 上内核的话可能跟在名字后面 */
  private static final Pattern RUN = Pattern.compile("^KC run ([A-Za-z0-9_.-]+)(.*)$");
  private static final Pattern MISS = Pattern.compile("^KC miss (fatal|part|off) (\\S+) api=(\\d+)-(\\d+) (.*) \\| (.*)$");
  private static final Pattern OPEN = Pattern.compile("^KC (skip|stuck|crash) (fatal|part|off) (\\S+) api=(\\d+)-(\\d+) (.*) \\| (.*)$");
  /** v141 早先的日志没有 crash=，v142 起才有 off= */
  private static final Pattern DONE = Pattern.compile("^KC done .*fatal=(\\d+) part=(\\d+) skip=(\\d+) stuck=(\\d+)(?: crash=(\\d+))?(?: off=(\\d+))?");
  private static final Pattern EXIT = Pattern.compile("^vinit: kcheck (?:exit (-?\\d+)|signal (\\d+)|timeout|fork 失败)");

  private KernelCheck() {}

  /** 这一行说明内核出了事；返回中文原因，不是返回 null */
  private static String trouble(String l) {
    String f = CohostCheck.fatal(l);
    if (f == null) f = CohostCheck.stuck(l);
    return f == null && (l.startsWith("BUG: ") || l.startsWith("Oops") || l.startsWith("Internal error: ")) ? "内核出错（BUG / Oops）" : f;
  }

  /** 日志存到 {@link #LOG_MAX} 以后还要存哪几行：看结果时是重新读日志的，少了它们会和当时说的不一样，还会怪错那一项 */
  static final class Keep {
    private boolean trouble, runs, warned;

    boolean keep(String line) {
      if (line.contains("KC run " + RUNS)) runs = true;
      if (line.contains("KC ") || line.contains("vinit: kcheck") || line.contains("Kernel panic")) return true;
      // 出错只看第一句，后面的不存：刷屏的可能就是它。跟踪程序真跑时的第一句（警告也算）另外留，少了它就说成能用了
      String l = CohostCheck.strip(line.trim());
      boolean bug = trouble(l) != null, first = bug && !trouble || runs && !warned && (bug || l.startsWith("WARNING: "));
      if (first) warned |= runs;
      trouble |= bug;
      return first;
    }
  }

  /** 缺的，或者没法判断的一项 */
  static final class Miss {
    static final int FATAL = 0, WRONG = 1, DATA = 2, PART = 3, OFF = 4;
    /** off：有意不做的，不算缺 */
    final boolean fatal, off;
    final String id, err, what;
    final int from, to;

    Miss(String kind, String id, int from, int to, String err, String what) {
      this.fatal = kind.equals("fatal");
      this.off = kind.equals("off");
      this.id = id;
      this.from = from;
      this.to = to;
      this.err = err;
      this.what = what;
    }

    /** 只是照代码推的，没有这样开不了机的实例 */
    boolean guess() {
      return what.contains("推断");
    }

    /** 说是开机必需，可安卓 14 也要它，而安卓 14 在这个内核上能开机：多半是标错了，不能拿它说哪版开不了机 */
    boolean wrong() {
      return fatal && needs(34);
    }

    /** 能力有，内存里的内容却不对：比缺了还糟，用到它的系统会把 App 的数据弄坏 */
    boolean data() {
      return err.startsWith("DATA ");
    }

    /** 报了缺的分到哪一组 */
    int cls() {
      return fatal ? (wrong() ? WRONG : FATAL) : data() ? DATA : off ? OFF : PART;
    }

    boolean needs(int api) {
      return api >= from && api <= to;
    }

    String range() {
      return "安卓 " + name(from) + (to >= API0 + NAME.length ? " 起" : from == to ? "" : "–" + name(to));
    }

    private static String name(int api) {
      return api >= API0 && api < API0 + NAME.length ? NAME[api - API0] : "API " + api;
    }
  }

  static final class Group {
    final String title;
    final boolean fatal;
    /** 有意不做的那组：页面上收着 */
    final boolean off;
    final List<Miss> list = new ArrayList<>();

    Group(String title, boolean fatal, boolean off) {
      this.title = title;
      this.fatal = fatal;
      this.off = off;
    }
  }

  static final class Report {
    static final String ENDED = "ended", LATE = "late", STUCK = "stuck", CANCEL = "cancel", ERROR = "error";
    long time, ms;
    String app = "", env = "";
    /** 怎么结束的；null = 还在测，或者中途 App 没了 */
    String end;
    int code;
    String error = "";
    /** 现在有人在测；旧版本测的。都由引擎填 */
    boolean running, old;

    int rows, tried;
    /** 正在试（或者停在）哪一项 */
    String last;
    /** kcheck 打了最后那行 */
    boolean done;
    /** 跟踪类的 bpf 这次开着（内核认 um_bpf_trace） */
    boolean trace;
    /** 试过 JIT 那一项（成不成看结果） */
    private boolean jit;
    /** 开始真跑跟踪程序以后内核报过错或者警告 */
    private boolean noisy;
    /** 内核停了的原因、kcheck 自己怎么没的 */
    String fatal, died;
    boolean panicked, exited;
    final List<Miss> misses = new ArrayList<>();
    /** 没法判断的，试了两次都卡住的，两次都把自测的子进程弄崩了的 */
    final List<Miss> skips = new ArrayList<>(), stuck = new ArrayList<>(), crashed = new ArrayList<>();
    final List<String> kernel = new ArrayList<>();
    /** 最后那行说的缺、没法判断、卡住、崩溃各几项，和收到的对得上 */
    private boolean tally;

    Report() {}

    Report(long time, String app, String env) {
      this.time = time;
      this.app = app;
      this.env = env;
    }

    void line(String raw) {
      String l = CohostCheck.strip(raw.trim());
      if (l.isEmpty()) return;
      if (l.startsWith("KC ")) {
        kc(l);
        return;
      }
      Matcher m = EXIT.matcher(l);
      if (m.find()) {
        exited = true;
        if ("127".equals(m.group(1))) died = "这个 APK 里的测试内核没带自测程序";
        else if (l.startsWith("vinit: kcheck fork")) died = "自测程序没能启动（" + cut(l.substring(14)) + "）";
        else if (!"0".equals(m.group(1)) && died == null) died = m.group(2) != null ? "自测程序被信号 " + m.group(2) + " 结束了" : l.contains("timeout") ? "自测程序 2 分钟没跑完" : "自测程序出错了（" + cut(l.substring(14)) + "）";
        return;
      }
      String f = trouble(l);
      if (l.startsWith("Kernel panic")) panicked = true;
      if (f != null && fatal == null) fatal = f;
      boolean says = f != null || l.startsWith("WARNING: ");
      if (says && last != null && last.startsWith(RUNS)) noisy = true;
      // 哪一项引出来的最要紧，跟在后面
      if (says && kernel.size() < MAX_KERNEL) kernel.add(cut(l) + (last != null && !done ? "（正在试 " + last + "）" : ""));
    }

    private void kc(String l) {
      Matcher m;
      if ((m = RUN.matcher(l)).matches()) {
        last = m.group(1);
        jit |= last.equals(JIT);
        tried++;
        line(m.group(2));
      } else if ((m = MISS.matcher(l)).matches()) {
        misses.add(new Miss(m.group(1), m.group(2), num(m.group(3)), num(m.group(4)), cut(m.group(5)), cut(m.group(6))));
      } else if ((m = OPEN.matcher(l)).matches()) {
        (m.group(1).equals("skip") ? skips : m.group(1).equals("stuck") ? stuck : crashed).add(new Miss(m.group(2), m.group(3), num(m.group(4)), num(m.group(5)), cut(m.group(6)), cut(m.group(7))));
      } else if ((m = BEGIN.matcher(l)).find()) {
        rows = num(m.group(1));
      } else if (l.startsWith("KC trace ")) {
        trace = l.startsWith("KC trace 1");
      } else if (l.startsWith("KC stop ")) {
        died = "自测程序开不了子进程，后面的没试（" + cut(l.substring(8)) + "）";
      } else if (l.startsWith("KC done ")) {
        done = true;
        int off = 0;
        for (Miss x : misses) if (x.off) off++;
        tally = (m = DONE.matcher(l)).find() && num(m.group(1)) == count(misses, true) && num(m.group(2)) == count(misses, false) - off
            && num(m.group(3)) == skips.size() && num(m.group(4)) == stuck.size()
            && (m.group(5) == null ? 0 : num(m.group(5))) == crashed.size() && (m.group(6) == null ? 0 : num(m.group(6))) == off;
      }
    }

    /** 每一项都试过了，结果也都收到了：中间的行可能被内核的话冲断，所以不只看有没有最后那行 */
    boolean complete() {
      return done && tally && rows > 0 && tried == rows;
    }

    static int count(List<Miss> l, boolean f) {
      int n = 0;
      for (Miss m : l) if (m.fatal == f) n++;
      return n;
    }

    /** 不知道缺不缺的：没试成、卡住、崩溃 */
    private int open(boolean f) {
      return count(skips, f) + count(stuck, f) + count(crashed, f);
    }

    /** 缺开机必需的那些版本，用「、」连起来；guess：只算推断的 / 只算有依据的 */
    private String versions(boolean guess) {
      List<String> l = new ArrayList<>();
      for (int a = API0; a < API0 + NAME.length; a++) {
        boolean sure = false, maybe = false;
        for (Miss m : misses) {
          if (!m.fatal || m.wrong() || !m.needs(a)) continue;
          if (m.guess()) maybe = true;
          else sure = true;
        }
        if (guess ? maybe && !sure : sure) l.add(NAME[a - API0]);
      }
      return l.isEmpty() ? null : "安卓 " + String.join("、", l);
    }

    /** 没测完的原因；测完了是 null */
    String why() {
      if (running || complete()) return null;
      if (CANCEL.equals(end)) return "中途取消了";
      if (ERROR.equals(end)) return "测试内核起不来：" + error;
      if (fatal != null) return fatal;
      if (died != null) return died;
      if (end == null) return "中途 App 没了";
      if (LATE.equals(end)) return LIMIT_MS / 60_000 + " 分钟没有结果，停掉了（多半是内核卡住了）";
      if (code == 137 || code == 9) return "测试内核被手机系统杀掉了";
      if (done) return "自测程序的输出不全（收到 " + tried + " 项" + (rows > 0 ? "，共 " + rows + " 项" : "") + "）";
      return exited ? "自测程序的输出不全" : "测试内核自己停了（退出码 " + code + "）";
    }

    /** 给人看的几句：先说没测完，再说内存内容不对的，再说哪些版本缺开机必需的，再说只少功能的。有意不做的不在这里说 */
    List<String> lines() {
      List<String> l = new ArrayList<>();
      if (running) {
        l.add("正在测" + where());
        return l;
      }
      String w = why();
      if (w != null) {
        l.add("没测完：" + w + where());
        if (tried == 0) return l;
      }
      String data = data();
      if (data != null) l.add("内存里的内容不对（" + data + "）：用到它的系统会把 App 的数据弄坏，请复制结果发给开发者");
      String sure = versions(false), maybe = versions(true);
      if (sure != null) l.add(sure + " 缺开机必需的内核能力，多半开不了机");
      if (maybe != null) l.add(maybe + " 缺的可能让它开不了机（照代码推断的，没有实例）");
      int wrong = 0, open = open(true), hung = count(stuck, true), crash = count(crashed, true);
      for (Miss m : misses) if (m.wrong()) wrong++;
      if (wrong > 0) l.add("说不准：有 " + wrong + " 项标成开机必需的报了缺，可安卓 14 也要它、又能在这个内核上开机，多半是标错了，请复制结果发给开发者");
      if (open > 0) l.add("有 " + open + " 项开机必需的没法判断" + (hung + crash == 0 ? "" : "（其中 " + (hung > 0 ? hung + " 项卡住了" : "") + (hung > 0 && crash > 0 ? "，" : "") + (crash > 0 ? crash + " 项把自测程序弄崩了" : "") + "）") + "，不知道缺不缺");
      if (sure == null && maybe == null && wrong + open == 0) l.add(w != null ? "试过的里面，没有缺开机必需的" : "没发现缺开机必需的（只查清单里的，不保证一定能开机）");
      int part = 0, rest = open(false);
      for (Miss m : misses) if (m.cls() == Miss.PART) part++;
      if (part > 0) l.add("另外缺 " + part + " 项，只少一部分功能（或者说不准）");
      if (rest > 0) l.add("还有 " + rest + " 项只影响一部分功能的没法判断");
      if (trace) l.add("跟踪类的 bpf 程序和性能分析（perf_event_open，simpleperf 要它）只在这次测试里打开，平时开机默认关着" + traced() + emptyMap());
      // 这两项好了就不在缺的里面，不说的话会以为平时也有
      if (jit && good(JIT + " ")) l.add("编译 bpf 程序" + (good(CALLBACK + " ") ? "、bpf 回调" : "") + "只在这次测试里打开，平时开机默认关着（开发者选项「" + RunMode.JIT_TITLE + "」）");
      if (w == null && fatal != null) l.add("测完了，但中途内核报过错：" + fatal);
      if (w == null && STUCK.equals(end)) l.add("测完了，但测试内核关不了机，已经强行停掉");
      return l;
    }

    /** 内容不对的那几项的名字；没有是 null */
    private String data() {
      List<String> l = new ArrayList<>();
      for (Miss m : misses) if (m.data()) l.add(m.id);
      return l.isEmpty() ? null : String.join("、", l);
    }

    /** 名字以它开头的都试过，而且都好；后面带个空格就是只问这一项 */
    private boolean good(String id) {
      if (!complete()) return false;
      for (List<Miss> l : Arrays.asList(misses, skips, stuck, crashed)) for (Miss m : l) if ((m.id + " ").startsWith(id)) return false;
      return true;
    }

    /** 跟踪程序真跑了没有。内核那时报过错的，数得对也不能说能用 */
    private String traced() {
      if (!good(RUNS)) return "";
      if (noisy) return "。跟踪程序跑起来了，可内核报了错或者警告，先别当成能用";
      return fatal == null ? "。跟踪程序真跑过了，能用" : "";
    }

    /** 平时顶替跟踪程序的那张空表：试过是好的才说靠它 */
    private String emptyMap() {
      if (good(EMPTY_MAP)) return "。安卓 16 QPR2 起要的 GPU 内存统计，平时靠一张空的表顶替";
      for (Miss m : misses) if (m.id.equals(EMPTY_MAP)) return "。安卓 16 QPR2 起要靠一张空的表顶替，可这张表没补成";
      return "";
    }

    private String where() {
      // 自测程序自己跑完了，只是输出丢了几行：别怪最后那一项
      return last == null || done ? "" : "，停在 " + last + "（第 " + tried + " 项" + (rows > 0 ? "，共 " + rows + " 项" : "") + "）";
    }

    /** 弹提示和通知用的一句 */
    String summary() {
      return lines().get(0);
    }

    boolean bad() {
      return !running && (why() != null || count(misses, true) + open(true) > 0 || fatal != null || data() != null);
    }

    /** 「复制」的内容 */
    String full() {
      StringBuilder b = head();
      for (Group g : groups()) list(b, g);
      return b.toString();
    }

    /** 诊断摘要里的：只放几句话和开机必需的那些 */
    String section() {
      StringBuilder b = head();
      for (Group g : groups()) if (g.fatal) list(b, g);
      return b.length() <= BUDGET ? b.toString() : b.substring(0, BUDGET - 2) + "…\n";
    }

    private StringBuilder head() {
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n");
      b.append(new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time))).append("，App ").append(app).append(env.isEmpty() ? "" : "，" + env)
          .append(rows > 0 ? "，试了 " + tried + "/" + rows + " 项" : "").append('\n');
      if (old) b.append(CohostCheck.OLD).append('\n');
      for (String l : lines()) b.append(l).append('\n');
      for (String l : kernel) b.append("  | ").append(l).append('\n');
      return b;
    }

    /** 分组列出来，空的不要；页面和复制用同一份。有意不做的总在最后 */
    List<Group> groups() {
      List<Group> l = new ArrayList<>();
      group(l, "内存里的内容不对", true, misses, Miss.DATA);
      group(l, "缺的：开机必需", true, misses, Miss.FATAL);
      group(l, "报了缺，多半是标错了", true, misses, Miss.WRONG);
      group(l, "卡住的：开机必需", true, stuck, -1);
      group(l, "把自测程序弄崩了的：开机必需", true, crashed, -1);
      group(l, "没法判断的：开机必需", true, skips, -1);
      group(l, "缺的：只少一部分功能", false, misses, Miss.PART);
      group(l, "卡住的：只影响一部分功能", false, stuck, -1);
      group(l, "把自测程序弄崩了的：只影响一部分功能", false, crashed, -1);
      group(l, "没法判断的：只影响一部分功能", false, skips, -1);
      group(l, "有意不做的，不算缺", false, misses, Miss.OFF);
      return l;
    }

    /** cls 是 {@link Miss#cls}；-1 = 没判断出来的，只分是不是开机必需 */
    private static void group(List<Group> to, String title, boolean fatal, List<Miss> from, int cls) {
      Group g = new Group(title, fatal, cls == Miss.OFF);
      for (Miss m : from) if (cls < 0 ? m.fatal == fatal : m.cls() == cls) g.list.add(m);
      if (!g.list.isEmpty()) to.add(g);
    }

    private static void list(StringBuilder b, Group g) {
      b.append(g.title).append('\n');
      for (Miss m : g.list) b.append("  ").append(m.id).append("（").append(m.range()).append("）").append(m.what).append("：").append(m.err).append('\n');
    }

    // ---- 日志头尾两行 ----

    String headLine() {
      return HEAD + time + "\t" + cut(app) + "\t" + cut(env);
    }

    String tailLine() {
      return TAIL + end + "\t" + code + "\t" + ms + "\t" + cut(error);
    }

    /** 不是我们写的日志返回 null */
    static Report parse(String text) {
      String[] l = text.split("\n");
      if (!l[0].startsWith(HEAD)) return null;
      try {
        String[] h = l[0].split("\t", -1);
        Report r = new Report(Long.parseLong(h[2]), h[3], h[4]);
        for (int i = 1; i < l.length; i++) {
          if (i < l.length - 1 || !l[i].startsWith(TAIL)) {
            r.line(l[i]);
            continue;
          }
          String[] t = l[i].split("\t", -1);
          r.code = Integer.parseInt(t[2]);
          r.ms = Long.parseLong(t[3]);
          r.error = t[4];
          r.end = t[1];
        }
        return r;
      } catch (RuntimeException e) {
        return null;
      }
    }

    static Report load(File f) {
      try {
        if (!f.isFile() || f.length() > LOG_MAX * 4L) return null;
        byte[] raw = new byte[(int) f.length()];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
          r.readFully(raw);
        }
        return parse(new String(raw, StandardCharsets.UTF_8));
      } catch (IOException e) {
        return null;
      }
    }
  }

  /** 把控制台交给 {@link Report}；读的线程喂，等的线程问，所以都同步 */
  static final class Judge extends CohostCheck.Judge {
    private final Report r;
    private boolean closed;

    Judge(Report r) {
      super(STEP, Collections.emptySet());
      this.r = r;
    }

    @Override
    synchronized void line(String raw) {
      if (!closed) r.line(raw);
    }

    @Override
    synchronized boolean finished() {
      return r.exited;
    }

    @Override
    synchronized boolean dead() {
      return r.panicked;
    }

    @Override
    synchronized CohostCheck.Result result(int end, int code, long ms) {
      return end(end == CohostCheck.LATE ? Report.LATE : end == CohostCheck.STUCK ? Report.STUCK : Report.ENDED, code, ms, "");
    }

    private synchronized CohostCheck.Result end(String end, int code, long ms, String error) {
      closed = true;
      r.end = end;
      r.code = code;
      r.ms = ms;
      r.error = error;
      return null;
    }

    synchronized int tried() {
      return r.tried;
    }

    synchronized int rows() {
      return r.rows;
    }
  }

  /** 跑一次，结果写进 r，不抛异常。c 的时间限制测试里调小 */
  static Report run(CohostCheck c, Judge j) {
    try {
      c.one(0, STEP, j);
    } catch (GuestShell.Cancelled | InterruptedException e) {
      j.end(Report.CANCEL, 0, 0, "");
    } catch (IOException | RuntimeException e) {
      j.end(Report.ERROR, 0, 0, cut(String.valueOf(e.getMessage() != null ? e.getMessage() : e)));
    }
    return j.r;
  }

  static CohostCheck runner(CohostCheck.Host h) {
    CohostCheck c = new CohostCheck(h);
    c.stepMs = LIMIT_MS;
    return c;
  }

  private static int num(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static String cut(String s) {
    String t = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    return t.length() > LINE_MAX ? t.substring(0, LINE_MAX - 1) + "…" : t;
  }
}
