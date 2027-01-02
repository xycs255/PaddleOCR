package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 同址逐项测试：一次点击，挨个开几次很短的虚拟机，每次只多开一项加速，看它对不对、快多少。
 *
 * <p>每一步都是单独起一个内核进程，不走正式开机那条路：不碰这台的磁盘（命令行里根本没有磁盘，vinit 也在挂分区之前就测完关机），
 * 不写 last.log，不动任何开关——这一步要用的参数只写在这一次的命令行里。所以 App 中途被杀，设置还是原来的。
 * 一步没过不影响后面的；每一步都记下没过的原因和前几行有问题的日志。
 *
 * <p>这里只有步骤、读日志、判定、表格和存盘，不依赖 Android；起进程、取消、存日志从 {@link Host} 进来，单测里换成假的。
 */
final class CohostCheck {
  static final int OK = 0, FAIL = 1, TIMEOUT = 2, SKIP = 3;
  static final String[] MARK = {"通过", "没过", "超时", "没测"};
  static final String TITLE = "同址逐项测试", FILE = "cohostcheck.txt";
  /** 摘要里这一节最多这么多字 */
  static final int BUDGET = 6000, MIN_BUDGET = 1200;
  static final int GOOD_EXIT = 42;
  static final String OLD = "这是旧版本的结果，请重测";
  private static final int LINE_MAX = 200, STAT_MAX = 400, MAX_BAD = 6, MAX_LAST = 5, MAX_NOTES = 4, MAX_STATS = 40, MAX_ITEMS = 60;
  /** 内核参数 reboot_exit：虚拟机里要求重启时的退出码（VmEngine 里同名的那个） */
  private static final int REBOOT_EXIT = 99;

  private static final String SPEED = "/cohost-speed", HELLO = "/cohost-hello";

  static final class Step {
    /** id 是存盘用的短名字；col 是表格的列名，null = 不进表格 */
    final String id, name, col, prog;
    /** 要进同址模式（安全模式对照不进） */
    final boolean cohost;
    /** 只为这一次开机加的内核参数（不含同址那三个） */
    final List<String> args;

    Step(String id, String name, String col, String prog, boolean cohost, List<String> args) {
      this.id = id;
      this.name = name;
      this.col = col;
      this.prog = prog;
      this.cohost = cohost;
      this.args = Collections.unmodifiableList(new ArrayList<>(args));
    }

    /** 接在公共参数后面的那一段 */
    List<String> cmdline() {
      List<String> l = new ArrayList<>();
      if (cohost) l.addAll(RunMode.COHOST_ARGS);
      l.addAll(args);
      l.add("vm.cohost_selftest=" + prog);
      l.add("vm.cohost_selftest_poweroff");
      return l;
    }
  }

  static final String BASE = "base", SAFE = "safe";
  static final List<Step> STEPS = steps();

  private static List<Step> steps() {
    List<String> none = Collections.emptyList();
    List<Step> l = new ArrayList<>();
    l.add(new Step(SAFE, "安全模式对照", "安全", SPEED, false, none));
    l.add(new Step("base-hello", "同址基础（功能）", null, HELLO, true, none));
    l.add(new Step(BASE, "同址基础（速度）", "基础", SPEED, true, none));
    Set<String> all = new LinkedHashSet<>();
    for (RunMode.Accel a : RunMode.ACCEL) {
      List<String> args = testArgs(a.args);
      all.addAll(args);
      l.add(new Step(a.pref, a.title, a.shortName, SPEED, true, args));
    }
    l.add(new Step("all", "全部一起（速度）", "全部", SPEED, true, new ArrayList<>(all)));
    // 不算速度的这一步换成核对的模式：每次都问手机内核「IPI 真的放开了吗」，记错几次程序最后会说（内核补丁 0130）
    List<String> checked = new ArrayList<>(all);
    Collections.replaceAll(checked, "um_soft_ipi=1", IPI_CHECKED);
    l.add(new Step("all-hello", "全部一起（功能）", null, HELLO, true, checked));
    return Collections.unmodifiableList(l);
  }

  /** 只有这个值会核对，1 不核对也不数：1 的「没有出错」什么都证明不了 */
  static final String IPI_CHECKED = "um_soft_ipi=2";
  private static final Pattern IPI_BAD = Pattern.compile("^soft_ipi mode \\d+ noted \\d+ bad (\\d{1,18})");

  /** 正式开机的参数换成测试用的：cohost_svc=1 只改只读文件系统上的程序，测试程序在内存盘里，要写 2 才会被改到 */
  private static List<String> testArgs(List<String> args) {
    List<String> l = new ArrayList<>();
    for (String a : args) l.add(a.equals("cohost_svc=1") ? "cohost_svc=2" : a);
    return l;
  }

  static Step step(String id) {
    for (Step s : STEPS) if (s.id.equals(id)) return s;
    return null;
  }

  // ---------------------------------------------------------------- 一步的结果

  static final class Result {
    final String id;
    int state = SKIP;
    /** 没过 / 没测的原因；通过时是一句话的小结 */
    String why = "";
    long ms;
    /** 前几行有问题的日志；没有就是最后几行 */
    List<String> lines = new ArrayList<>();
    /** 不算没过、但值得看一眼的 */
    List<String> notes = new ArrayList<>();
    /** 测速项 → 纳秒 */
    Map<String, Double> ns = new LinkedHashMap<>();
    /** SPEED-STAT 后面的原文 */
    List<String> stats = new ArrayList<>();

    Result(String id) {
      this.id = id;
    }

    String name() {
      Step s = step(id);
      return s != null ? s.name : id;
    }
  }

  // ---------------------------------------------------------------- 读一步的控制台

  private static final Pattern TIME = Pattern.compile("^(?:<\\d+>)?(?:\\[ *\\d+\\.\\d+\\] ?)?");
  private static final Pattern EXIT = Pattern.compile("vinit: selftest exit (-?\\d+)");
  private static final Pattern SIGNAL = Pattern.compile("vinit: selftest signal (\\d+)");
  private static final Pattern NOT_RUN = Pattern.compile("vinit: selftest (?:exec .* 失败|fork 失败|waitpid 失败)");
  private static final Pattern SPEED_LINE = Pattern.compile("^SPEED (\\S+) (-?[0-9.]+)(?:\\s|$)");
  private static final Pattern CHECKS = Pattern.compile("^cohost-speed: (\\d+) checks?, (\\d+) failed");
  private static final Pattern LOST = Pattern.compile("^cohost: lost pid \\d+.*");
  private static final Pattern DIED = Pattern.compile("^cohost: borrower .*\\bdied\\b.*");
  private static final Pattern STALL = Pattern.compile("^cohost: watchdog: cpu\\d+ stalled.*");
  private static final Pattern DUMP = Pattern.compile("^cohost: watchdog: (?:cpu\\d+ held|thread |\\d+ of ).*");
  private static final Pattern WRONG = Pattern.compile("^cohost-(?:speed|hello|android)\\b.*(?:WRONG|FAILED).*");
  private static final Pattern UNKNOWN = Pattern.compile("^Unknown kernel command line parameters \"(.*)\"");
  /** 测试程序说 /proc/cohost 里没有这几项的计数（svc lazy tmpl park soft_ipi anon_block host_huge） */
  private static final Pattern NO_COUNTER = Pattern.compile("^cohost-speed: env: /proc/cohost has no line for: (.*)");
  /** 计数的名字 → 打开它的参数 */
  private static final String[][] COUNTERS = {{"svc", "cohost_svc"}, {"lazy", "cohost_lazy"}, {"tlb_mmaps", "um_tlb_batch"}, {"tmpl", "cohost_tmpl"}, {"park", "cohost_park_us"}, {"soft_ipi", "um_soft_ipi"},
      {"anon_block", "um_anon_contig"}, {"host_huge", "um_host_huge"}};
  /** 同址模式每次开机都有的话，和加速说自己开了的那一句：比较「这一步多出来的」时不看 */
  private static final Pattern USUAL = Pattern.compile("^cohost: (?:policy|stall ms=|pid \\d+|host (?:limits|VMAs)|watchdog|heartbeat |profile\\b|cohost_watchdog|cohost=|power|halt|restart|.*in the kernel process|.*handed to the kernel"
      + "|cohost_svc=\\d+: hot libc svcs|stack pools: |maps: |wake-ups: cohost_park_us=|template process \\d+, made in).*");
  private static final Pattern HUNG = Pattern.compile("INFO: task .* blocked.* for more than \\d+ seconds");
  private static final Pattern RCU_STALL = Pattern.compile("^rcu: .*detected .*stall");

  /** 正式开机的看护（CohostGuard）也用：内核自己打的话都在行首，只多可能有的时间戳 */
  static String strip(String line) {
    Matcher m = TIME.matcher(line);
    return m.find() ? line.substring(m.end()) : line;
  }

  /** 这一行说明内核或同址进程出了大事；返回中文原因，不是返回 null */
  static String fatal(String l) {
    if (l.startsWith("Kernel panic")) return "内核停了（panic）";
    if (LOST.matcher(l).matches()) return "丢了一个同址进程（lost）";
    if (DIED.matcher(l).matches()) return "同址进程的宿主进程死了（borrower）";
    return null;
  }

  /** 内核自己报的卡住；没有返回 null */
  static String stuck(String l) {
    if (l.contains("BUG: soft lockup")) return "有 CPU 卡住太久（soft lockup）";
    // 内核自带的 cohost_test 跑一两分钟时 pid 1 一直等着它，不是卡住
    if (HUNG.matcher(l).find()) return l.contains("task swapper/0:1 ") ? null : "有进程卡住太久（hung task）";
    if (RCU_STALL.matcher(l).find()) return "有 CPU 卡住太久（RCU stall）";
    return null;
  }

  /** 逐行喂控制台，最后给出这一步的结果。读的线程喂、等的线程问，所以都同步。{@link KernelCheck} 换成自己的 */
  static class Judge {
    private final Step step;
    /** 基础那两步说过的话（数字抹掉）；加速的步骤多说的，就是加速自己的提示，比如退回旧路 */
    private final Set<String> baseline;
    private final Set<String> said = new HashSet<>();
    private final Result r;
    private final List<String> bad = new ArrayList<>(), last = new ArrayList<>();
    private Integer exit;
    private int signal = -1, checks = -1, failed = -1, wrong;
    private String fatal, stall, notRun, policy;
    private boolean closed, panicked, paused;
    /** 核对出来记错的次数；-1 = 没看到核对的结果 */
    private long ipiBad = -1;

    Judge(Step step, Set<String> baseline) {
      this.step = step;
      this.baseline = baseline;
      r = new Result(step.id);
    }

    synchronized void line(String raw) {
      if (closed) return;
      String l = strip(raw.trim());
      if (l.isEmpty()) return;
      last.add(cut(l));
      if (last.size() > MAX_LAST) last.remove(0);
      Matcher m = SPEED_LINE.matcher(l);
      if (m.find()) {
        try {
          double v = Double.parseDouble(m.group(2));
          if (v > 0 && (r.ns.size() < MAX_ITEMS || r.ns.containsKey(m.group(1)))) r.ns.put(m.group(1), v);
        } catch (NumberFormatException ignored) {
        }
        return;
      }
      if (l.startsWith("SPEED-STAT")) {
        String st = l.substring(10).trim();
        if (r.stats.size() < MAX_STATS) r.stats.add(cut(st, STAT_MAX));
        m = IPI_BAD.matcher(st);
        if (m.find()) {
          ipiBad = Math.max(ipiBad, Long.parseLong(m.group(1)));
          if (ipiBad > 0) bad(st);
        }
        return;
      }
      m = CHECKS.matcher(l);
      if (m.find()) {
        checks = num(m.group(1));
        failed = num(m.group(2));
        return;
      }
      String f = fatal(l);
      if (f == null && (l.startsWith("BUG: ") || l.startsWith("Oops") || l.startsWith("Internal error: Oops"))) f = "内核出错（BUG / Oops）";
      if (f == null && l.startsWith("cohost: entry stack overflow")) f = "内核入口的栈被踩穿了";
      if (f != null) {
        // panic 前面往往先有一行更具体的（谁丢了、谁死了）：留最先的那个原因
        if (fatal == null) fatal = f;
        if (l.startsWith("Kernel panic")) panicked = true;
        bad(l);
        return;
      }
      String st = STALL.matcher(l).matches() ? "有 CPU 卡住不动了（看门狗）" : stuck(l);
      if (st != null) {
        if (stall == null) stall = st;
        bad(l);
        return;
      }
      if (DUMP.matcher(l).matches()) {
        bad(l);
        return;
      }
      if (WRONG.matcher(l).matches()) {
        wrong++;
        bad(l);
        return;
      }
      m = EXIT.matcher(l);
      if (m.find()) {
        if (exit == null) exit = num(m.group(1));
        return;
      }
      m = SIGNAL.matcher(l);
      if (m.find()) {
        if (signal < 0) signal = num(m.group(1));
        bad(l);
        return;
      }
      if (NOT_RUN.matcher(l).find()) {
        if (notRun == null) notRun = "测试程序 " + step.prog + " 没起来（这个 APK 里可能没有它）";
        bad(l);
        return;
      }
      if (l.startsWith("cohost: policy ")) {
        policy = l.substring(15);
        return;
      }
      m = UNKNOWN.matcher(l);
      if (m.find()) {
        // cohost= 这类老参数也可能列在里面（它们在更早的地方处理），只认这一步自己加的
        for (String a : m.group(1).split("\\s+")) if (step.args.contains(a)) note("内核不认识 " + RunMode.argKey(a) + "，这项等于没开");
        return;
      }
      m = NO_COUNTER.matcher(l);
      if (m.find()) {
        // 这一步要测的那项连计数都没有：多半是内核里没有它，「通过」只说明没坏，不说明起了作用
        List<String> no = Arrays.asList(m.group(1).trim().split("\\s+"));
        for (String[] c : COUNTERS) for (String a : step.args) if (no.contains(c[0]) && RunMode.argKey(a).equals(c[1])) note("内核没有 " + c[0] + " 的计数，" + c[1] + " 可能没起作用");
        return;
      }
      if (l.startsWith("cohost: watchdog: host paused")) {
        paused = true;
        note("手机把虚拟机晾了一会儿（" + l.substring(29).trim() + "），这一步的速度不准");
        return;
      }
      if (l.startsWith("WARNING: ") || l.contains(" to user space (")) {
        note(l);
        return;
      }
      if (l.startsWith("cohost: ") && !USUAL.matcher(l).matches()) {
        String k = l.replaceAll("0x[0-9a-f]+|\\d+", "#");
        if (said.add(k) && step.cohost && !step.args.isEmpty() && !baseline.contains(k)) note(l);
      }
    }

    private void bad(String l) {
      if (bad.size() < MAX_BAD) bad.add(cut(l));
    }

    private void note(String l) {
      String c = cut(l);
      if (r.notes.size() < MAX_NOTES && !r.notes.contains(c)) r.notes.add(c);
    }

    /** 测试程序有结果了（或者根本没起来）：接下来只等关机 */
    synchronized boolean finished() {
      return exit != null || signal >= 0 || notRun != null;
    }

    /** 内核已经停了：不会再有结果，不用等满 4 分钟 */
    synchronized boolean dead() {
      return panicked;
    }

    /**
     * 收尾。end：{@link #ENDED} 进程自己结束（code 是退出码）/ {@link #LATE} 到时间还没结果，被停掉 /
     * {@link #STUCK} 有结果了但关不了机，被停掉。
     */
    synchronized Result result(int end, int code, long ms) {
      closed = true;
      r.ms = ms;
      String w = null;
      if (fatal != null) w = fatal;
      else if (stall != null) w = stall + (paused ? "；中途手机把虚拟机晾过，可能是误报，重测一次" : "");
      else if (notRun != null) w = notRun;
      else if (signal >= 0) w = "测试程序被信号 " + signal + " 结束了";
      else if (ipiBad > 0) w = "「关中断不问宿主」有 " + ipiBad + " 次以为信号是放开的，其实挡着（正式开机会偶尔卡死），先别开它";
      else if (exit != null && exit != GOOD_EXIT) w = exit == 127 ? "测试程序 " + step.prog + " 没起来（这个 APK 里可能没有它）" : "测试程序说有不对的（退出码 " + exit + failedText() + "）";
      else if (exit == null && end == ENDED) w = code == 137 || code == 9 ? "被手机系统杀掉了" : code == REBOOT_EXIT ? "没等到结果就重启了" : "没等到结果，虚拟机就停了（退出码 " + code + "）";
      if (end == LATE) {
        r.state = TIMEOUT;
        w = STEP_MS / 60_000 + " 分钟没测完" + (w != null ? "；" + w : "");
      } else if (w != null) {
        r.state = FAIL;
      } else if (step.cohost && (policy == null || !policy.startsWith("all"))) {
        r.state = FAIL;
        w = "没进同址模式" + (policy != null ? "（内核报的是 " + policy + "）" : "") + "，这一步不算数";
      } else if (step.prog.equals(SPEED) && (wrong > 0 || failed > 0)) {
        r.state = FAIL;
        w = "退出码是好的，但有不对的行" + failedText();
      } else if (end == STUCK) {
        r.state = FAIL;
        w = "测完了，但关不了机（" + OFF_MS / 1000 + " 秒没退出）";
      } else {
        r.state = OK;
        w = checks >= 0 ? checks + " 项检查都对" : "都对";
        w += String.format(Locale.ROOT, "，用了 %.0f 秒", ms / 1000.0);
        if (step.args.contains(IPI_CHECKED) && ipiBad < 0) note("没看到「关中断不问宿主」的核对结果，这一步不能说明它没问题");
        if (!bad.isEmpty()) note(bad.get(0));  // 程序自己说过关了，但打过 WRONG / FAILED 的字
      }
      r.why = w;
      if (r.state != OK) r.lines = new ArrayList<>(bad.isEmpty() ? last : bad);
      return r;
    }

    private String failedText() {
      return checks >= 0 ? "，" + checks + " 项里 " + failed + " 项不对" : "";
    }

    synchronized Set<String> said() {
      return new HashSet<>(said);
    }
  }

  static final int ENDED = 0, LATE = 1, STUCK = 2;

  private static int num(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** 存盘用制表符和换行分隔，日志行里的先换掉；太长的截断 */
  private static String cut(String s) {
    return cut(s, LINE_MAX);
  }

  private static String cut(String s, int max) {
    String t = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    return t.length() > max ? t.substring(0, max - 1) + "…" : t;
  }

  // ---------------------------------------------------------------- 整份结果

  static final class Report {
    static final String RUN = "run", DONE = "done", CANCEL = "cancel", KILLED = "killed";
    final long time;
    final String app, env;
    /** 测到哪了：RUN = 还在测（读出来时如果没人在测，就是 App 中途没了） */
    String end = RUN;
    int cur;
    /** 旧版本 App（旧内核）测的；不存盘，读出来时由引擎填 */
    boolean old;
    final List<Result> results = new ArrayList<>();

    Report(long time, String app, String env) {
      this.time = time;
      this.app = app;
      this.env = env;
      for (Step s : STEPS) results.add(new Result(s.id));
    }

    Result get(String id) {
      for (Result r : results) if (r.id.equals(id)) return r;
      return null;
    }

    int count(int state) {
      int n = 0;
      for (Result r : results) if (r.state == state) n++;
      return n;
    }

    /** 第 n 步开始过，有它自己的日志（App 中途没了的那一步也有） */
    boolean started(int n) {
      return n <= cur;
    }

    boolean allPassed() {
      return end.equals(DONE) && results.size() == STEPS.size() && count(OK) == results.size();
    }

    /** 存盘时还在测、现在却没人在测：App 中途没了 */
    Report settled(boolean running) {
      if (running || !end.equals(RUN)) return this;
      end = KILLED;
      if (cur >= 0 && cur < results.size() && results.get(cur).state == SKIP)
        results.get(cur).why = "测到这一步时 App 没了（被系统杀掉，或者手机重启了）";
      return this;
    }

    String summary() {
      StringBuilder b = new StringBuilder("通过 " + count(OK) + " 步");
      if (count(FAIL) > 0) b.append("，没过 ").append(count(FAIL)).append(" 步");
      if (count(TIMEOUT) > 0) b.append("，超时 ").append(count(TIMEOUT)).append(" 步");
      if (count(SKIP) > 0) b.append("，没测 ").append(count(SKIP)).append(" 步");
      if (end.equals(CANCEL)) b.append("（中途取消，没做完）");
      else if (end.equals(KILLED)) b.append("（中途 App 没了，没做完）");
      else if (end.equals(RUN)) b.append("（还在测）");
      return b.toString();
    }

    /** 每个测速项一行：各步的耗时，和「同址基础」比的倍数（×0.50 = 只要一半时间）。没有测速数据返回 null */
    String table() {
      return table(s -> s);
    }

    /** say = 表头换成界面的语言；报告里照原样 */
    String table(java.util.function.UnaryOperator<String> say) {
      List<Step> cols = new ArrayList<>();
      Set<String> items = new LinkedHashSet<>();
      for (Step s : STEPS) {
        Result r = get(s.id);
        if (s.col == null || r == null || r.ns.isEmpty()) continue;
        cols.add(s);
        items.addAll(r.ns.keySet());
      }
      if (cols.isEmpty()) return null;
      Result base = get(BASE);
      List<String[]> rows = new ArrayList<>();
      String[] head = new String[cols.size() + 1];
      head[0] = say.apply("项目");
      for (int i = 0; i < cols.size(); i++) head[i + 1] = say.apply(cols.get(i).col);
      rows.add(head);
      for (String it : items) {
        String[] row = new String[cols.size() + 1];
        row[0] = it;
        Double b = base != null ? base.ns.get(it) : null;
        for (int i = 0; i < cols.size(); i++) {
          Double v = get(cols.get(i).id).ns.get(it);
          row[i + 1] = v == null ? "-" : PerfCompare.fmt(v)
              + (b == null || cols.get(i).id.equals(BASE) ? "" : " " + String.format(Locale.ROOT, v / b < 10 ? "×%.2f" : "×%.0f", v / b));
        }
        rows.add(row);
      }
      int[] w = new int[head.length];
      for (String[] row : rows) for (int i = 0; i < w.length; i++) w[i] = Math.max(w[i], PerfCompare.width(row[i]));
      StringBuilder sb = new StringBuilder();
      for (String[] row : rows) {
        sb.append(PerfCompare.padR(row[0], w[0]));
        for (int i = 1; i < w.length; i++) sb.append("  ").append(PerfCompare.padL(row[i], w[i]));
        sb.append('\n');
      }
      return sb.toString();
    }

    /** 诊断摘要里的一节。先放结论和没过的原因，再放各项加速自己的计数（只有它能证明开关真起了作用），最后放表 */
    String section(int budget) {
      return text(Math.max(MIN_BUDGET, Math.min(BUDGET, budget)), false);
    }

    /** 「复制」的内容：不限字数，计数全带上 */
    String full() {
      return text(Integer.MAX_VALUE, true);
    }

    private String text(int budget, boolean all) {
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n");
      b.append(new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time)))
          .append("，App ").append(app).append(env.isEmpty() ? "" : "，" + env).append("：").append(summary()).append('\n');
      if (old) b.append(OLD).append('\n');
      int left = 0;
      for (int st : new int[] {FAIL, TIMEOUT, SKIP, OK}) {
        for (Result r : results) {
          if (r.state != st) continue;
          StringBuilder one = new StringBuilder(MARK[st] + " " + r.name() + (r.why.isEmpty() ? "" : "：" + r.why) + "\n");
          for (String l : r.lines) one.append("  | ").append(l).append('\n');
          for (String l : r.notes) one.append("  留意：").append(l).append('\n');
          left += put(b, one, budget);
        }
      }
      for (Result r : results) {
        StringBuilder one = new StringBuilder();
        for (String l : r.stats) if (all || own(r.id, l)) one.append("  ").append(l).append('\n');
        if (one.length() > 0) left += put(b, one.insert(0, "计数 " + r.name() + "\n"), budget);
      }
      String t = table();
      if (t != null) left += put(b, new StringBuilder("（耗时；× 是和「基础」比，小于 1 是更快）\n" + t), budget);
      if (left > 0) b.append("（字数不够，还有 ").append(left).append(" 行略）\n");
      return b.toString();
    }

    /** 这行计数说的是这一步打开的某一项 */
    private static boolean own(String id, String stat) {
      Step s = step(id);
      for (String[] c : COUNTERS) if (stat.startsWith(c[0] + " ")) return s != null && RunMode.hasKey(s.args, c[1]);
      return false;
    }

    /** 一行一行放，放不下就停；返回没放下几行 */
    private static int put(StringBuilder b, StringBuilder one, int budget) {
      String[] l = one.toString().split("\n");
      for (int i = 0; i < l.length; i++) {
        if (b.length() + l[i].length() + 1 > budget - 30) return l.length - i;
        b.append(l[i]).append('\n');
      }
      return 0;
    }

    String toText() {
      StringBuilder b = new StringBuilder("v1\t" + time + "\t" + cut(app) + "\t" + cut(env) + "\t" + end + "\t" + cur + "\n");
      for (Result r : results) {
        b.append("S\t").append(r.id).append('\t').append(r.state).append('\t').append(r.ms).append('\t').append(cut(r.why)).append('\n');
        for (String l : r.lines) b.append("L\t").append(cut(l)).append('\n');
        for (String l : r.notes) b.append("N\t").append(cut(l)).append('\n');
        for (Map.Entry<String, Double> e : r.ns.entrySet()) b.append("T\t").append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        for (String l : r.stats) b.append("K\t").append(cut(l, STAT_MAX)).append('\n');
      }
      return b.toString();
    }

    /** 读不懂返回 null；步骤表改过（升级了 App）时，没有的步骤算没测，多出来的不要 */
    static Report parse(String text) {
      try {
        String[] l = text.split("\n");
        String[] h = l[0].split("\t", -1);
        if (!h[0].equals("v1")) return null;
        Report rep = new Report(Long.parseLong(h[1]), h[2], h[3]);
        rep.end = h[4];
        rep.cur = Integer.parseInt(h[5]);
        Result r = null;
        List<String> ids = new ArrayList<>();
        for (int i = 1; i < l.length; i++) {
          String[] p = l[i].split("\t", -1);
          if (p[0].equals("S")) {
            ids.add(p[1]);
            r = rep.get(p[1]);
            if (r == null) continue;
            r.state = Integer.parseInt(p[2]);
            if (r.state < OK || r.state > SKIP) return null;
            r.ms = Long.parseLong(p[3]);
            r.why = p[4];
          } else if (r != null) {
            if (p[0].equals("L")) r.lines.add(p[1]);
            else if (p[0].equals("N")) r.notes.add(p[1]);
            else if (p[0].equals("T")) r.ns.put(p[1], Double.parseDouble(p[2]));
            else if (p[0].equals("K")) r.stats.add(p[1]);
          }
        }
        // 旧版本的步骤比现在少，cur 和日志文件的编号都是按旧的数的：对不上就不指给任何一步
        for (int i = 0; i < STEPS.size(); i++) if (i >= ids.size() || !STEPS.get(i).id.equals(ids.get(i))) rep.cur = -1;
        return rep;
      } catch (RuntimeException e) {
        return null;
      }
    }

    void save(File f) throws IOException {
      File t = new File(f.getPath() + ".tmp");
      try (FileOutputStream o = new FileOutputStream(t)) {
        o.write(toText().getBytes(StandardCharsets.UTF_8));
        o.getFD().sync();  // 手机可能在这一步里重启，要知道是哪一步
      }
      if (!t.renameTo(f)) throw new IOException("结果没存成");
    }

    static Report load(File f) {
      try {
        if (!f.isFile() || f.length() > 256 << 10) return null;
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

  // ---------------------------------------------------------------- 一步一步跑

  /** 引擎那边 */
  interface Host {
    /** 用这一步的参数起内核进程，标准错误并进标准输出 */
    Process start(Step s) throws IOException;

    /** hard = false：先客气地停；true：直接杀 */
    void kill(Process p, boolean hard);

    /** 报进度，约每 200 毫秒一次；用户取消了就抛 {@link GuestShell.Cancelled} */
    void progress(int i, Step s) throws IOException;

    /** 每一步开始、结束都存一次：App 中途被杀，前面测到的还在 */
    void save(Report r);

    /** 控制台的一行，存进这一步自己的日志文件；读的线程调 */
    void line(int i, Step s, String line);

    /** 毫秒，只增不减 */
    long now();
  }

  /** 一步最多这么久；出了结果（或者内核停了）以后再等这么久就停掉它 */
  static final long STEP_MS = 4 * 60_000L, OFF_MS = 20_000L;

  private final Host h;
  // 测试里调小
  long stepMs = STEP_MS, offMs = OFF_MS, softMs = 3000, hardMs = 5000, tick = 200, gap = 500;

  CohostCheck(Host h) {
    this.h = h;
  }

  /** 跑完整套。取消时返回 end = CANCEL 的结果，不抛异常；一步出什么事都不影响下一步 */
  Report run(Report rep) {
    Set<String> baseline = new HashSet<>();
    for (int i = 0; i < STEPS.size(); i++) {
      Step s = STEPS.get(i);
      rep.cur = i;
      h.save(rep);
      Judge j = new Judge(s, baseline);
      try {
        try {
          h.progress(i, s);
        } catch (GuestShell.Cancelled e) {
          rep.cur = i - 1;  // 这一步还没开始，没有它的日志
          throw e;
        }
        rep.results.set(i, one(i, s, j));
        Thread.sleep(gap);
      } catch (GuestShell.Cancelled | InterruptedException e) {
        if (rep.results.get(i).state == SKIP) rep.results.get(i).why = "取消了";
        rep.end = Report.CANCEL;
        h.save(rep);
        return rep;
      } catch (IOException | RuntimeException e) {
        Result r = new Result(s.id);
        r.state = FAIL;
        r.why = "起不来：" + cut(String.valueOf(e.getMessage() != null ? e.getMessage() : e));
        rep.results.set(i, r);
      }
      if (s.cohost && s.args.isEmpty()) baseline.addAll(j.said());
    }
    rep.end = Report.DONE;
    h.save(rep);
    return rep;
  }

  Result one(int i, Step s, Judge j) throws IOException, InterruptedException {
    long t0 = h.now();
    Process p = h.start(s);
    Thread reader = new Thread(() -> {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          h.line(i, s, line);
          j.line(line);
        }
      } catch (IOException ignored) {
        // 进程被杀时管道会断
      }
    }, "cohostcheck-log");
    reader.setDaemon(true);
    reader.start();
    int end = ENDED;
    long offAt = -1;  // 从这时起只等它退出
    try {
      Integer code;
      while ((code = exitOf(p)) == null) {
        long now = h.now();
        if (offAt < 0 && (j.finished() || j.dead())) offAt = now;
        if (offAt >= 0 && now - offAt > offMs) {
          end = STUCK;
          break;
        }
        if (offAt < 0 && now - t0 > stepMs) {
          end = LATE;
          break;
        }
        h.progress(i, s);
        Thread.sleep(tick);
      }
      long ms = h.now() - t0;
      if (code == null) stop(p);
      // 正常退出时管道马上到头。被杀的那种可能还有借来的宿主进程握着管道，等两秒就算了：Judge 收了尾就不再理后来的行
      reader.join(2000);
      return j.result(end, code == null ? -1 : code, ms);
    } finally {
      if (exitOf(p) == null) stop(p);  // 取消，或者中途抛了别的：别把它留着
    }
  }

  /** 停掉并等它真的退出（下一步要用同样的内存和 CPU）；内核进程一死，借来的宿主进程由宿主跟着杀掉（PDEATHSIG） */
  private void stop(Process p) {
    boolean again = false;
    for (int k = 0; k < 2; k++) {
      if (exitOf(p) != null) break;
      h.kill(p, k == 1);
      long t = h.now();
      while (exitOf(p) == null && h.now() - t < (k == 0 ? softMs : hardMs)) {
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          again = true;
          break;
        }
      }
    }
    if (again) Thread.currentThread().interrupt();
  }

  static Integer exitOf(Process p) {
    try {
      return p.exitValue();
    } catch (IllegalThreadStateException running) {
      return null;
    }
  }
}
