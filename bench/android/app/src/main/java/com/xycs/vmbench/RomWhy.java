package com.xycs.vmbench;

import com.xycs.vmbench.rom.RomNeeds;
import com.xycs.vmbench.rom.RomTrial;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
 * 厂商系统的系统日志里，进程自己说了为什么退出的那几句。摘要里别的地方只看得到「zygote 退出了几次」，原因要翻几兆的日志；
 * 摘出来放在前面，只贴摘要也够查。只有纯逻辑，认 logcat -v threadtime 的行。
 *
 * <p>另一节是「在等什么」：按等了多少毫秒排（主线程的在前），不按次数，查一万次每次一毫秒的不值得看。
 * 整机的原因（建不出线程、系统服务死了、好几个应用同一句）合成一行，不算到应用和硬件头上。
 *
 * <p>最后一节「我们缺的」给我们自己看，好知道下次补什么：几样固定的失败（全列），和读不到、写不了的内核文件（按后果排，只列前几行）。
 *
 * <p>同一份日志还能变成给程序用的（{@link #look}）：谁、崩在哪个组件、几次、是不是整机的原因，给「自己试」（{@link RomTrial}）用。
 * 日志谁都能写，所以那边只认系统服务自己记过的进程，对不上的只报告。
 */
final class RomWhy {
  static final String TITLE = "==厂商系统：为什么退出==";
  static final String WAITS = "==厂商系统：在等什么==";
  static final String GAPS = "==厂商系统：我们缺的==";
  static final String SPIN = "==厂商系统：谁在空转==";
  static final int MAX = 4000, WAITS_MAX = 1800, GAPS_MAX = 1500, GAPS_ROWS = 12;
  /** 一条最多几行（第一行是什么事，后面是调用栈的头几帧） */
  private static final int LINES = 6;
  private static final int MAX_KINDS = 400;

  // 日志是虚拟机写的，什么都可能有：正则不能有会变成平方的写法，一行、一份、一条都有上限
  private static final Pattern LINE = Pattern.compile("(?:\\d{4}-)?\\d\\d-\\d\\d (\\d\\d:\\d\\d:\\d\\d)\\.(\\d+) +(\\d+) +(\\d+) ([VDIWEF]) ([^:]*): ?(.*)");
  private static final Pattern DIED = Pattern.compile("Fatal signal (\\d+ \\(\\w+\\)).* in tid (\\d+) \\(([^)]*)\\), pid \\d+ \\(([^)]*)\\).*");
  private static final Pattern WAIT = Pattern.compile("(?:Waiting for service '?|(Waited one second for ))([^' ]+)(.*)");
  private static final Pattern CAME = Pattern.compile(".* successful after waiting (\\d{1,9})ms.*"), NEVER = Pattern.compile("Service ([^' ]+) didn't start\\. .*");
  /** 事件日志：查一次服务花了多久 */
  private static final Pattern LOOKUP = Pattern.compile("\\[(\\d{1,9}),([^\\]]{1,200})\\]");
  /** 没有策略标签的服务，每查一次审计日志记一行 */
  private static final Pattern FIND = Pattern.compile(".*denied  ?\\{ find \\} for .{0,80}?name=([^ ]{1,200}) .*");
  /** 事件日志：起了哪个应用进程 */
  private static final Pattern START = Pattern.compile("\\[\\d+,(\\d{1,9}),\\d+,([\\w.:]{1,120}),.*");
  private static final Pattern PROCESS = Pattern.compile("Process: ([\\w.:]{1,120})");
  /** ART、libbase 给每一行都加的「文件:行号] 」 */
  private static final Pattern WHERE = Pattern.compile("[\\w./+-]{1,120}:\\d+\\] ?");
  /** 系统服务死了 = 整个安卓重来；一个应用死了排后面 */
  private static final int SYSTEM = 0, ABORT = 1, APP = 2;
  private static final int LINE_MAX = 4000, TEXT_MAX = 300;
  private static final long FILE_MAX = 8L << 20;

  private final class Item {
    /** 正在关机时出的事 */
    final boolean off = down;
    final int rank;
    final String who;
    final List<String> text = new ArrayList<>();
    int seq, n = 1, lastSeq;
    /** 第几次起来的系统服务里；系统服务记的这个进程：名字、组件的包（没记过是 null） */
    int run;
    String[] by;
    String first, last;
    /** 调用栈开始了：再来别的文字就是另一段 */
    boolean frames;

    Item(int seq, int rank, String at, String who, String text) {
      this.seq = this.lastSeq = seq;
      this.rank = rank;
      this.first = this.last = at;
      this.who = who;
      this.run = runs;
      add(text);
    }

    void add(String s) {
      text.add(LogDigest.cut(s, TEXT_MAX));
    }

    /** 是哪个线程的 FATAL EXCEPTION（安卓自己打的） */
    boolean java() {
      return who.equals("AndroidRuntime");
    }

    /** 看是不是同一件事：地址、编号每次都不一样 */
    String key() {
      return rank + String.join("\n", text).replaceAll("0x[0-9a-fA-F]+|\\d+", "#");
    }
  }

  private final Map<String, Item> items = new LinkedHashMap<>();
  private int seq;
  /** 正在往下收的几行：进程号/线程号/标签 → 那一条。早的在前 */
  private final Map<String, Item> open = new LinkedHashMap<>();
  /** 自己说过原因的进程，后面的「Fatal signal 6」就不用再说一遍 */
  private final Set<String> said = new HashSet<>();

  /** 一个服务一条：谁等的、一共多久 */
  private static final class Wait {
    final String name;
    /** 毫秒：等到了的、没等到的、查得慢的加在一起；最长的一回 */
    long ms, max, mainMs;
    int n, never, came, slow, finds;
    String first;
    /** 等完一秒内同一个线程就崩了 */
    boolean died;
    final Set<String> pids = new LinkedHashSet<>();

    Wait(String name) {
      this.name = name;
    }

    void add(String at, String pid, boolean main, long t) {
      if (first == null) first = at;
      n++;
      ms += t;
      if (main) mainMs += t;
      max = Math.max(max, t);
      if (pids.size() < 4) pids.add(pid);
    }
  }

  private final Map<String, Wait> waits = new LinkedHashMap<>();
  /** 正在等的：线程 → 从哪一毫秒起、等谁；刚等完的：线程 → 哪一毫秒、等的谁 */
  private final Map<String, Object[]> waiting = new LinkedHashMap<>(), waited = new LinkedHashMap<>();
  /** 进程号 → 名字，好知道等着的是不是系统服务、桌面 */
  private final Map<String, String> names = new LinkedHashMap<>();
  /** 正在关机：这之后死的都不算 */
  private boolean down;
  private int downDied;

  /** 每一次崩溃，没合并过的，给 {@link #look} */
  private final List<Item> raw = new ArrayList<>();
  /** 这一轮的 zygote 和系统服务的进程号；系统服务起过几次；它记的应用进程：进程号 → 名字、组件的包 */
  private String zygote = "", sys = "";
  private int runs;
  /** 以前几轮的系统服务。真的换过就死了，再也不会写日志；又说话了，就是换的那次是冒充的。这一轮里认过组件的崩溃留着，好收回 */
  private final Set<String> old = new HashSet<>();
  private final List<Item> trusted = new ArrayList<>();
  private final Map<String, String[]> started = new LinkedHashMap<>();
  private static final Pattern CREATED = Pattern.compile("System server process (\\d{1,9}) has been created");
  /** am_proc_start 里为了哪个组件起的 */
  private static final Pattern FOR = Pattern.compile("\\{([\\w.]{1,150})/[\\w.$]{1,200}\\}");
  /** 安卓自己说的「哪个组件没起来」：只认这两句 */
  private static final Pattern UNABLE = Pattern.compile("java\\.lang\\.RuntimeException: Unable to (?:create service|start receiver) ([\\w.$]{3,200}): (.*)");

  /** 系统自己起桌面的那一行：谁占着桌面的位置。引导走完、换成真桌面时会再有一行，后来的算 */
  private static final Pattern HOME = Pattern.compile("START u\\d+ \\{act=android\\.intent\\.action\\.MAIN cat=\\[[\\w., ]*android\\.intent\\.category\\.HOME\\b[^}]{0,200} cmp=([\\w.]{3,150})/.*");
  private static final Pattern ACTIVITY = Pattern.compile("Unable to start activity ComponentInfo\\{[\\w.]+/([\\w.$]{1,200})\\}");
  private String desk = "";
  /** 死一个整个安卓就要重来的程序；日志里看到它自己崩、或者 zygote 说系统服务没了（正在关机的不算） */
  private static final Pattern CORE = Pattern.compile("system_server|surfaceflinger|zygote\\w*|(?:hw)?servicemanager");
  private boolean coreDied;

  /** 占着桌面位置的开机引导，不是就是空串 */
  private String guide() {
    return RomTrial.guideName(desk) ? desk : "";
  }

  /** 我们缺的一样东西：几次、谁、看到它以后怎么样 */
  private static final class Gap {
    final String name;
    /** 是 {@link #FIXED} 里的：用户靠「那行没了」判断补丁有没有用，所以一定要列出来 */
    final boolean fixed;
    int n;
    /** 上一次在哪一毫秒；隔得不久的那些间隔加起来；有几个间隔超过 10 分钟（不算进平均，不然隔得越开写得越密） */
    long last, span;
    int far;
    /** 系统服务自己碰到过 */
    boolean died, system;
    final Set<String> pids = new LinkedHashSet<>();
    String tag = "";

    Gap(String name, boolean fixed) {
      this.name = name;
      this.fixed = fixed;
    }

    void add(long now) {
      if (n++ > 0) {
        long d = now - last;
        if (d < -NEAR_MS) d += 86_400_000;  // 跨了半夜；只早一点点的是几个线程的行没排好
        if (d > NEAR_MS) far++;
        else span += Math.max(0, d);
      }
      last = now;
    }

    String after() {
      if (died) return "一秒内那个线程就崩了";
      if (n < 10) return "只看到日志";
      int near = n - 1 - far;
      if (near == 0) return "每次都隔 10 分钟以上";
      String s = span < 1000L * near ? "平均不到 1 秒一次" : "平均 " + Math.round(span / 1000.0 / near) + " 秒一次";
      return far == 0 ? s : "分 " + (far + 1) + " 阵，隔 10 分钟以上，一阵里" + s;
    }
  }

  private final Map<String, Gap> gaps = new LinkedHashMap<>();
  /** 线程 → 哪一毫秒、碰到了什么。最近用过的在后面 */
  private final Map<String, Object[]> near = new LinkedHashMap<>(64, 0.75f, true);
  /** 只有写摘要时才数「我们缺的」；日志里有没有性能服务那个标签（减负时静音了） */
  private boolean count, perf;
  /** 只取字母、数字和这几个符号；前面要是空白、引号、括号这些，别的目录里的 /dev、/proc 不算 */
  private static final Pattern NODE = Pattern.compile("(?:^|[\\s'\"(\\[=:,<])(/(?:sys|proc|dev)/[A-Za-z0-9/._-]{1,200})");
  private static final String DENIED = "没权限 ";
  private static final String[][] HOW = {{"没有 ", "No such file", "ENOENT"}, {DENIED, "Permission denied", "EACCES"}, {"参数不认 ", "Invalid argument", "EINVAL"},
      {"没做 ", "Function not implemented", "ENOSYS"}, {"不支持 ", "Operation not supported", "EOPNOTSUPP"}};
  /** 几样固定写法的：标签或原文里有、还要有、叫什么。不受行数和种类的上限管，所以只放几样 */
  private static final String[][] FIXED = {
      {"/proc/pressure/", "errno=22", "内存压力触发器登记不了（um_psi_any）"},
      {"executeDisplayCommandSetBrightness", "failed", "调亮度（底座的画面合成不收）"},
      {"AudioEffect initCheck failed", "", "声音效果（找不到那个效果）"},
      {"ip link add ifb", "failed", "ifb 网卡（按应用限速）"},
      {"[theia_saupwk] prepare send key event", "", "按电源键要等 5 秒（去找没有的诊断服务）"},
      {"mNetworkStackService is null", "", "网络助手的服务（那个应用我们停了，一直有人找）"}};

  /** boot.txt.7 … boot.txt，早的在前；一个都没有是空串 */
  static String of(List<File> logs) {
    return read(logs, true).section();
  }

  /** 给程序用的那一份，见 {@link #look()} */
  static RomTrial.Boot look(List<File> logs) {
    return read(logs, false).look();
  }

  /** 同上，先看另外给的几行 */
  static RomTrial.Boot look(List<String> head, List<File> logs) {
    RomWhy w = new RomWhy();
    for (String l : head) w.line(l);
    return read(w, logs).look();
  }

  private final LogFlood flood = new LogFlood();
  /** 系统为了腾内存杀后台；自成一节 */
  private final LogDigest.Kills kills = new LogDigest.Kills();
  /** 应用回收内存时停了多久；也自成一节 */
  private final LogDigest.Gcs gcs = new LogDigest.Gcs();

  private static RomWhy read(List<File> logs, boolean count) {
    RomWhy w = new RomWhy();
    w.count = count;
    return read(w, logs);
  }

  private static RomWhy read(RomWhy w, List<File> logs) {
    for (File f : logs) {
      try (Reader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
        StringBuilder b = new StringBuilder();
        long n = 0;
        for (int c; n < FILE_MAX && (c = r.read()) >= 0; n++) {
          if (c == '\n') {
            w.line(b.toString());
            b.setLength(0);
          } else if (b.length() < LINE_MAX) b.append((char) c);
        }
        w.line(b.toString());
      } catch (IOException ignored) {  // 正开着时会轮换：读得到多少算多少
      }
    }
    return w;
  }

  void line(String l) {
    if (count) flood.add(l);
    Matcher m = LINE.matcher(l);
    if (!m.matches()) return;
    String at = m.group(1), pid = m.group(3), tid = m.group(4), tag = m.group(6).trim(), msg = m.group(7), key = pid + "/" + tid + "/" + tag;
    char level = m.group(5).charAt(0);
    long now = ms(at, m.group(2));
    if (count) {
      kills.add(now, tag, msg);
      gcs.add(tag, msg);
    }
    if (!sys.isEmpty() && !pid.equals(sys) && (old.contains(pid) || tag.equals("am_proc_start") && !started.containsKey(pid))) fooled();
    if (count && !down) lacks(now, pid, tid, tag, msg, key);
    if (level == 'F') {
      fatal(at, now, pid, tag, msg, key);
      return;
    }
    if (tag.equals("ServiceManagerCppClient") || tag.equals("HidlServiceManagement") || tag.equals("ServiceManager")) {
      wait(at, now, pid, tid, msg);
      return;
    }
    if (tag.equals("service_manager_slow")) {
      Matcher q = LOOKUP.matcher(msg);
      Wait w = q.matches() ? need(q.group(2)) : null;
      if (w != null) {
        w.slow++;
        w.add(at, pid, pid.equals(tid), Long.parseLong(q.group(1)));
      }
      return;
    }
    if (tag.equals("auditd")) {
      Matcher q = FIND.matcher(msg);
      Wait w = q.matches() ? need(q.group(1)) : null;
      if (w != null) w.finds++;
      return;
    }
    if (tag.equals("am_proc_start")) {
      Matcher q = START.matcher(msg);
      if (q.matches()) name(q.group(1), q.group(2));
      if (q.matches() && pid.equals(sys) && started.size() < 4000) {
        Matcher f = FOR.matcher(msg);
        started.put(q.group(1), new String[] {q.group(2), f.find() ? f.group(1) : ""});
      }
      return;
    }
    // 应用自己的进程号记着，冒充不了。它另外拉起的子进程没有记，能写出这两行：真的系统服务一说话就露馅（fooled）
    if (tag.equals("boot_progress_start") && !started.containsKey(pid)) zygote = pid;
    if (tag.equals("Zygote") && pid.equals(zygote)) {
      Matcher q = CREATED.matcher(msg);
      if (q.matches()) {
        if (!sys.isEmpty()) old.add(sys);
        sys = q.group(1);
        old.remove(sys);
        runs++;
        started.clear();
        trusted.clear();
      }
    }
    if (tag.equals("ActivityTaskManager") && (sys.isEmpty() || pid.equals(sys))) {
      Matcher q = HOME.matcher(msg);
      if (q.matches()) desk = q.group(1);
    }
    if (tag.equals("SystemServerTiming")) name(pid, "system_server");
    if (tag.equals("ShutdownThread")) down = true;
    else if (tag.equals("boot_progress_start")) down = false;  // 系统自己重启，日志接着写在同一处
    if (level != 'E' && level != 'W') return;
    String t = msg.trim();
    if (tag.equals("Zygote") && !down && t.startsWith("Exit zygote because system server")) coreDied = true;
    if (tag.equals("AndroidRuntime") && t.contains("FATAL EXCEPTION")) after(tid, now);
    int rank = tag.equals("AndroidRuntime") && t.contains("FATAL EXCEPTION") ? t.contains("SYSTEM PROCESS") ? SYSTEM : APP
        : tag.equals("System") && t.contains("Failure starting system services") || tag.equals("Zygote") && t.contains("died with")
        || tag.equals("SystemServer") && t.contains("BOOT FAILURE") ? SYSTEM
        // 浏览器内核、隔离进程起不来：fork 出来还没改名就崩，日志里像是 webview_zygote 自己死了
        : tag.equals("ZygoteServer") && (t.contains("Exception executing zygote command") || t.contains("Caught post-fork exception"))
        || tag.equals("ChildZygoteInit") && t.contains("Fatal exception") ? ABORT : -1;
    if (rank >= 0) {
      finish(key);
      Item i = new Item(seq++, rank, at, tag, t.replace("*", "").trim());
      i.by = started.get(pid);
      if (i.by != null) trusted.add(i);
      begin(key, i);
      return;
    }
    if (tag.equals("Watchdog") && t.contains("WATCHDOG KILLING") || t.contains("SF driver hang") || t.contains("for surfaceflinger hang")) {
      close(new Item(seq++, SYSTEM, at, tag, t.replace("*", "").trim()));
      return;
    }
    Item i = open.get(key);
    if (i != null && !java(i, t)) finish(key);
  }

  /** 跟踪点合成一种；别人起的名字（硬件的序列号、应用自己建的共享内存）不进摘要。/dev/socket 下面的是系统的名字，留着才知道缺哪个 */
  private static final Pattern TRACE = Pattern.compile("^(/sys/kernel/(?:debug/)?tracing/events/).+(/[^/]+)$"), OWNER = Pattern.compile("(/by-[a-z]+/|^/dev/shm/).*");

  /** 一行里说没有、写不了哪个内核文件：路径，抹掉长数字；没有、或者是进程自己没了就跟着没的那种，是 null */
  private static String node(String s) {
    Matcher m = NODE.matcher(s);
    if (!m.find() || s.lastIndexOf("/data/", m.start(1)) >= 0 || s.lastIndexOf("/storage/", m.start(1)) >= 0) return null;
    String p = m.group(1);
    while (p.endsWith(".") || p.endsWith("/") || p.endsWith("-")) p = p.substring(0, p.length() - 1);
    if (p.lastIndexOf('/') < 4 || p.matches("/proc/\\d+(?:/.*)?") || p.startsWith("/sys/fs/cgroup/") && p.contains("/pid_") || p.contains("NO_SUCH") || p.startsWith("/dev/block/by-name/")) return null;
    p = p.replaceAll("\\d{3,}", "N").replaceAll("(cpu|policy|event)\\d+", "$1N");
    p = TRACE.matcher(p).replaceFirst("$1…$2");  // 厂商的统计程序一次读几十个，占满整张单子
    p = OWNER.matcher(p).replaceFirst("$1…");
    return p.length() > 100 ? p.substring(0, 100) : p;
  }

  /**
   * 数「我们缺的」。只认 logcat 的行：init 写不进去的在内核日志里，不收，原版安卓也有一大堆，只是记一条。
   * 服务归「在等什么」那一节，这里不重复。
   */
  private void lacks(long now, String pid, String tid, String tag, String msg, String key) {
    if (tag.equals("PerformanceManager")) perf = true;
    String name = null;
    for (String[] f : FIXED) if (name == null && msg.contains(f[0]) && msg.contains(f[1])) name = f[2];
    boolean fixed = name != null;
    if (name == null && (msg.contains("/sys/") || msg.contains("/proc/") || msg.contains("/dev/")))
      for (String[] h : HOW) if (name == null && (msg.contains(h[1]) || msg.contains(h[2]))) {
        String p = node(msg);
        if (p == null) return;
        name = h[0] + p;
      }
    if (name == null) return;
    Gap g = gaps.get(name);
    if (g == null) {
      if (gaps.size() >= MAX_KINDS && !fixed) return;
      gaps.put(name, g = new Gap(name, fixed));
    }
    g.add(now);
    g.system |= pid.equals(sys) || "system_server".equals(names.get(pid));
    g.tag = tag;
    if (g.pids.size() < 16) g.pids.add(pid);
    if (tag.equals("AndroidRuntime") && open.containsKey(key)) g.died = true;  // 就写在崩溃的那句里
    near.put(tid, new Object[] {now, g});
    if (near.size() > 256) near.remove(near.keySet().iterator().next());
  }

  /**
   * 固定的几样先全列；然后崩了的在前，再按次数，所以反复的（10 次起）在只有日志的前面；没有是空串。waits = 上一节有没有。
   * 「没权限」的东西是有的，只是不许它碰：系统服务自己碰到的、跟着就崩的才一样样列，别的合成一句
   */
  private String gaps(boolean waits) {
    if (gaps.isEmpty()) return "";
    List<Gap> l = new ArrayList<>();
    int denied = 0;
    for (Gap g : gaps.values()) {
      if (g.name.startsWith(DENIED) && !g.system && !g.died) denied++;
      else l.add(g);
    }
    l.sort((x, y) -> x.fixed != y.fixed ? (x.fixed ? -1 : 1) : x.died != y.died ? (x.died ? -1 : 1) : y.n - x.n);
    StringBuilder b = new StringBuilder(GAPS).append('\n');
    int rows = 0, fixed = 0;
    for (Gap g : l) {
      Set<String> who = new LinkedHashSet<>();
      for (String p : g.pids) if (names.containsKey(p) && who.size() < 3) who.add(LogDigest.cut(names.get(p), 60));
      if (who.isEmpty() && !g.tag.isEmpty()) who.add("标签 " + LogDigest.cut(g.tag, 40));
      String s = say(g.name, 120) + "：" + g.n + " 次" + (who.isEmpty() ? "" : "，" + say(String.join("、", who), 200)) + "，" + g.after() + "\n";
      if (!g.fixed && (rows - fixed == GAPS_ROWS || b.length() + s.length() > GAPS_MAX - 160)) break;
      b.append(s);
      rows++;
      if (g.fixed) fixed++;
    }
    if (rows < l.size()) b.append("（还有 ").append(l.size() - rows).append(gaps.size() >= MAX_KINDS ? " 种以上" : " 种").append("没放）\n");
    if (denied > 0) b.append("没权限（多半是系统规则不许，不是缺）：").append(denied).append(" 种，不列。\n");
    if (waits) b.append("缺的服务见上一节。\n");
    boolean quiet = false;
    for (String s : this.waits.keySet()) quiet |= RomNeeds.brief(s).equals("IPerformance");
    if (quiet && !perf) b.append("性能服务的日志在减负时是静音的，这里看不到它报的错。\n");
    return b.toString();
  }

  /** 有两个进程都像系统服务：分不清哪个是真的。这一轮认过的都不算，到下次真的重来之前也不再认，只报告 */
  private void fooled() {
    for (Item i : trusted) i.by = null;
    trusted.clear();
    started.clear();
    old.add(sys);
    sys = zygote = "";
    runs--;
  }

  /** 隔得比这还久的，不算「接连」 */
  private static final long NEAR_MS = 600_000;

  /** 一天里的第几毫秒 */
  private static long ms(String at, String frac) {
    long v = 0;
    for (int i = 0; i < 3; i++) v = v * 10 + (i < frac.length() ? frac.charAt(i) - '0' : 0);
    return ((Integer.parseInt(at.substring(0, 2)) * 60 + Integer.parseInt(at.substring(3, 5))) * 60 + Integer.parseInt(at.substring(6))) * 1000L + v;
  }

  /** 从 a 到 b 过了多久；日志可能跨半夜，也可能中途对了时：长得不像话的算 0 */
  private static long gap(long a, long b) {
    long d = b - a;
    if (d < 0) d += 86_400_000;
    return d > NEAR_MS ? 0 : d;
  }

  private void name(String pid, String name) {
    if (names.size() < 2000) names.put(pid, name);
  }

  private Wait need(String name) {
    Wait w = waits.get(name);
    if (w == null && waits.size() < MAX_KINDS) waits.put(name, w = new Wait(name));
    return w;
  }

  private void wait(String at, long now, String pid, String tid, String msg) {
    Matcher m = NEVER.matcher(msg);
    boolean never = m.matches(), main = pid.equals(tid);
    Matcher w = WAIT.matcher(msg);
    if (!never && !w.matches()) return;
    String name = never ? m.group(1) : w.group(2);
    Wait x = need(name);
    if (x == null) return;
    String thread = pid + "/" + tid;
    if (never) {
      Object[] from = waiting.remove(thread);
      x.never++;
      x.add(at, pid, main, from != null && from[1].equals(name) ? gap((Long) from[0], now) : 0);
      done(thread, now, name);
      return;
    }
    if (w.group(1) != null) {  // 「Waited one second for」：一行就是一秒
      x.add(at, pid, main, 1000);
      return;
    }
    Matcher c = CAME.matcher(w.group(3));
    if (c.matches()) {
      waiting.remove(thread);
      x.came++;
      x.add(at, pid, main, Long.parseLong(c.group(1)));
      done(thread, now, name);
      return;
    }
    if (x.first == null) x.first = at;
    if (x.pids.size() < 4) x.pids.add(pid);
    waiting.put(thread, new Object[] {now, name});
    if (waiting.size() > 256) waiting.remove(waiting.keySet().iterator().next());
  }

  private void done(String thread, long now, String name) {
    waited.put(thread.substring(thread.indexOf('/') + 1), new Object[] {now, name});
    if (waited.size() > 256) waited.remove(waited.keySet().iterator().next());
  }

  /** 线程 tid 刚崩：是不是刚等完谁、刚碰到我们缺的什么 */
  private void after(String tid, long now) {
    Object[] g = near.remove(tid);
    if (g != null && gap((Long) g[0], now) <= 1000 && now >= (Long) g[0]) ((Gap) g[1]).died = true;
    Object[] w = waited.remove(tid);
    if (w != null && gap((Long) w[0], now) <= 1000 && now >= (Long) w[0]) need((String) w[1]).died = true;
  }

  /** 接在 Java 崩溃后面的一行。false = 已经是别的事了 */
  private static boolean java(Item i, String t) {
    boolean frame = t.startsWith("at "), cause = t.startsWith("Caused by: ");
    if (t.isEmpty() || t.startsWith("... ") || t.startsWith("****")) return true;
    if (i.text.size() == 1 && (t.startsWith("Process: ") || t.startsWith("PID: "))) {
      i.text.set(0, LogDigest.cut(i.text.get(0) + "，" + t, TEXT_MAX));
      return true;
    }
    if (!frame && !cause && i.text.size() > 1) return !i.frames;  // 异常信息有好几行时只留第一行，调用栈在它们后面
    if (cause) while (i.text.size() > LINES - 3) i.text.remove(i.text.size() - 1);  // 最里面那个原因比外面的几帧要紧
    i.frames |= frame;
    if (i.text.size() < LINES) i.add(t);
    return true;
  }

  private void fatal(String at, long now, String pid, String tag, String msg, String key) {
    if (tag.equals("DEBUG") || tag.startsWith("crash_dump") || msg.contains("runtime.cc:")) return;
    Matcher d = DIED.matcher(msg);
    if (!d.matches()) {
      // 一次中止可以打几十行（JNI 的带整段调用栈）：同一个线程接着说的算一条
      String t = WHERE.matcher(msg).replaceFirst("").trim();
      Item i = open.get(key);
      if (t.isEmpty()) return;
      if (i == null) begin(key, new Item(seq++, ABORT, at, tag, msg.trim()));
      else if (i.text.size() < LINES) i.add(t);
      if (said.size() > 256) said.clear();
      said.add(pid);
    } else {
      coreDied |= !down && CORE.matcher(d.group(4)).matches();
      after(d.group(2), now);
      if (!said.remove(pid) || !d.group(1).startsWith("6 ")) close(new Item(seq++, ABORT, at, d.group(4), "线程 " + d.group(3) + "，signal " + d.group(1)));
    }
  }

  private void begin(String key, Item i) {
    open.put(key, i);
    if (open.size() > 64) finish(open.keySet().iterator().next());
  }

  private void finish(String key) {
    Item i = open.remove(key);
    if (i != null) close(i);
  }

  private void close(Item i) {
    if (i.off && i.rank != SYSTEM) {
      downDied++;
      return;
    }
    if (!i.off && raw.size() < 2000) raw.add(i);
    Item old = items.get(i.key());
    if (old == null) {
      if (items.size() < MAX_KINDS) items.put(i.key(), i);
      return;
    }
    old.n++;
    if (i.seq < old.seq) {
      old.seq = i.seq;
      old.first = i.first;
    } else if (i.seq > old.lastSeq) {
      old.lastSeq = i.seq;
      old.last = i.first;
    }
  }

  /** 系统服务真的死了；只是一个服务没起来、zygote 自己说的那句不算 */
  private static boolean dead(Item i) {
    return i.rank == SYSTEM && !i.text.get(0).contains("BOOT FAILURE") && !i.who.equals("Zygote");
  }

  private static final Pattern THREAD = Pattern.compile("pthread_create \\((\\d{1,9}KB) stack\\) failed: ([A-Za-z ]{1,40})"), PINNED = Pattern.compile("/sys/fs/bpf/([A-Za-z0-9/._-]{1,200})");
  private static final String REFILL = "（内核给小缓存补货慢，补丁 0144）", CPUFREQ = "没有 cpufreq 目录（补丁 0143）";

  /**
   * 不怪应用的：整机的原因，能说出缺什么就带上名字；看不出来是 null。括号里的是细节，合并、比较时用 {@link #thing}。
   * 应用读不到一个内核文件就崩，还是算应用的（「自己试」要能停它），所以最后两样只认系统服务自己。
   */
  private static String machine(Item i) {
    for (String s : i.text) {
      if (s.contains("DeadSystemException") || s.contains("DeadSystemRuntimeException")) return "系统服务死了，跟着死的";
      if (s.contains("pthread_create") || s.contains("unable to create new native thread")) {
        Matcher m = THREAD.matcher(s);
        return "建不出线程" + (m.find() ? "（" + m.group(1) + " 栈，" + m.group(2).trim() + "）" : "");
      }
      if (s.contains("No space left on device") || s.contains("ENOSPC") || s.contains("SQLiteFullException")) return "磁盘满了";
      if (s.contains("uid permission chunk map")) return "BPF 写不进：uid_permission_chunk_map" + REFILL;
      if (s.contains("nativeWriteToMapEntry") && s.contains("ENOMEM")) return "BPF 写不进" + REFILL;  // 没说是哪张表，不猜
      if (s.contains("/sys/fs/bpf") || s.contains("BPF map")) {
        Matcher m = PINNED.matcher(s);
        String p = m.find() ? m.group(1).replaceAll("[/.-]+$", "") : "";
        return "BPF 写不进" + (p.isEmpty() ? "" : "：" + LogDigest.cut(p.substring(p.lastIndexOf('/') + 1), 100));
      }
      if (!dead(i)) continue;
      if (i.java() && (s.contains("getCpuClusters") || s.contains("NullPointerException") && s.contains("uifirst.TpdManager"))) return CPUFREQ;
      String p = s.contains("No such file") || s.contains("ENOENT") ? node(s) : null;
      if (p != null) return "没有 " + p;
    }
    return null;
  }

  /** 去掉括号里的细节（线程栈多大这些）：同一样东西每次都是同一个名字 */
  private static String thing(String machine) {
    int at = machine == null ? -1 : machine.indexOf('（');
    return at < 0 ? machine : machine.substring(0, at);
  }

  /** {@link #machine} 说的那样，写在系统服务的崩溃下面。磁盘满、跟着死的不是缺东西，别让人去内核里找 */
  private static String blame(String m) {
    for (String s : new String[] {"建不出线程", "BPF", "没有 "}) if (m.startsWith(s)) return "    （我们缺的：" + m + "）\n";
    return m.startsWith("磁盘满") ? "    （" + m + "，不是缺东西：先清出空间）\n" : "";
  }

  /** 出了这种事，到系统服务重来为止，别的崩溃都可能是它带出来的 */
  private static boolean spreads(String m) {
    for (String s : new String[] {"建不出线程", "磁盘满", "BPF", "没有 "}) if (m.startsWith(s)) return true;
    return false;
  }

  /** 给程序用的多认几句：对方的进程死了、发不了广播、网络服务写不进权限表、内存不够。给人看的那份不动 */
  private static String notItsFault(Item i) {
    String m = machine(i);
    if (m != null) return m;
    for (String s : i.text) {
      if (s.contains("DeadObjectException")) return "对方的进程死了";
      if (s.contains("Can't deliver broadcast")) return "系统忙不过来";
      if (s.contains("Failed to update uid permission")) return "BPF 写不进";
      if (s.contains("java.lang.OutOfMemoryError") || s.contains("ENOMEM")) return "内存不够";
    }
    return null;
  }

  /**
   * 同一份日志，给「自己试」用。只有 Java 的崩溃能说到组件：异常原文是安卓自己的那两句（{@link #UNABLE}）、进程是系统服务记过的那个、
   * 类又在它的包里，三样都对才写上；差一样就只有进程名，只报告。整机的原因出现以后，到系统服务重新起来为止，别的崩溃都可能是它带出来的，也不怪应用。
   */
  RomTrial.Boot look() {
    for (String k : new ArrayList<>(open.keySet())) finish(k);
    RomTrial.Boot b = new RomTrial.Boot();
    raw.sort((x, y) -> x.seq - y.seq);
    int hurt = -1, sysDead = 0;
    String why = null;
    for (Item i : raw) {
      boolean dead = dead(i);
      if (dead) sysDead++;
      if (dead && b.evidence.isEmpty()) b.evidence = say(String.join(" ", i.text.subList(0, Math.min(2, i.text.size()))), 200);
      String m = thing(notItsFault(i)), last = i.text.size() > 1 ? i.text.get(1) : i.text.get(0);
      if (m == null && hurt == i.run && i.rank != SYSTEM) m = why + "以后";
      if (i.rank != ABORT && m != null && spreads(m) && hurt != i.run) {
        hurt = i.run;
        why = m;
      }
      if (i.rank == ABORT) {
        b.aborts.add(i.who + "：" + LogDigest.cut(String.join(" ", i.text), TEXT_MAX));
        b.add(new RomTrial.Crash(i.who, "", "", flat(i.text.get(0)), say(i.text.get(0), 160), false, m));
        continue;
      }
      if (!i.java()) continue;
      Matcher p = PROCESS.matcher(i.text.get(0)), u = UNABLE.matcher(last);
      String proc = i.rank == SYSTEM ? "system_server" : p.find() ? p.group(1) : i.who, pkg = "", cls = "", what = last;
      if (u.matches()) {
        what = u.group(2);
        if (i.rank == APP && i.by != null && i.by[0].equals(proc))
          for (String x : new String[] {i.by[1], proc.contains(":") ? proc.substring(0, proc.indexOf(':')) : proc})
            if (cls.isEmpty() && !x.isEmpty() && u.group(1).startsWith(x + ".")) {
              pkg = x;
              cls = u.group(1);
            }
      }
      String text = what;
      for (String s : i.text) if (s.startsWith("Caused by: ")) what = s.substring(11);
      RomTrial.Crash c = new RomTrial.Crash(proc, pkg, cls, flat(what), say(text, 160), i.rank == SYSTEM, m);
      c.guide = i.rank == APP && !guide().isEmpty() && (proc + ":").startsWith(guide() + ":");
      b.add(c);
    }
    b.sysDied = Math.max(sysDead, runs - 1);
    b.runs = runs;
    b.zygote = !zygote.isEmpty();
    for (Wait w : waits.values()) if (w.n >= 2 && w.ms >= RomTrial.WAIT_MS && b.waits.size() < 50) b.waits.put(LogDigest.cut(w.name, 120), w.ms);
    b.fold();
    return b;
  }

  private static String flat(String s) {
    return s.replaceAll("0x[0-9a-fA-F]+|\\d+", "#");
  }

  /** 应用的崩溃里，整机原因的、同一句出现在三个以上应用的，合成一条。返回剩下各自的 */
  private List<Item> fold(List<Item> l, List<String> out) {
    Map<String, List<Item>> by = new LinkedHashMap<>();
    List<Item> rest = new ArrayList<>();
    for (Item i : l) {
      if (i.rank != APP) {
        rest.add(i);
        continue;
      }
      String why = machine(i), last = i.text.size() > 1 ? i.text.get(1) : "";
      for (String s : i.text) if (s.startsWith("Caused by: ")) last = s.substring(11);
      by.computeIfAbsent(why != null ? thing(why) : "\n" + last.replaceAll("0x[0-9a-fA-F]+|\\d+", "#"), k -> new ArrayList<>()).add(i);
    }
    for (Map.Entry<String, List<Item>> e : by.entrySet()) {
      Set<String> who = new LinkedHashSet<>();
      int n = 0;
      for (Item i : e.getValue()) {
        Matcher m = PROCESS.matcher(i.text.get(0));
        who.add(m.find() ? m.group(1) : i.who);
        n += i.n;
      }
      boolean known = !e.getKey().startsWith("\n");
      if (!known && (who.size() < 3 || e.getKey().length() < 2)) {
        rest.addAll(e.getValue());
        continue;
      }
      StringBuilder b = new StringBuilder(e.getValue().get(0).first).append(" 起 ").append(n).append(" 次 整机的原因，不是应用自己的错：").append(known ? machine(e.getValue().get(0)) : "好几个应用同一句").append("（");
      int k = 0;
      for (String w : who) if (k++ < 5) b.append(k == 1 ? "" : "、").append(w);
      out.add(b.append(who.size() > 5 ? " 等 " + who.size() + " 个" : "").append(known ? "）" : "）：" + say(e.getKey().substring(1), 200)).toString());
    }
    rest.sort((x, y) -> x.rank != y.rank ? x.rank - y.rank : x.seq - y.seq);
    return rest;
  }

  /** 日志里的原文：异常的那句可能带网址、邮箱、文件名，抹掉；调用栈原样 */
  private static String say(String s, int max) {
    return LogDigest.cut(s.startsWith("at ") || s.startsWith("#") ? s : Tombstones.mask(s), max);
  }

  private static String sec(long ms) {
    return ms < 1000 ? ms + " 毫秒" : String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0);
  }

  /** 等过的按总毫秒排，主线程的在前；查不到就走的折成一行；没见过的只列名字 */
  private String waits() {
    List<Wait> l = new ArrayList<>(), quiet = new ArrayList<>(), odd = new ArrayList<>();
    int late = 0;
    for (Wait w : waits.values()) {
      RomNeeds.Need need = RomNeeds.of(w.name);
      if (w.came > 0 && w.max >= 1000) late++;
      if (w.ms >= 300 || w.never > 0 || w.died || need == null && w.n > 0 && w.ms >= 100 || w.n == 0 && w.first != null) l.add(w);
      else if (need != null) quiet.add(w);
      else if (w.finds >= 3 && w.name.contains("/")) odd.add(w);  // 带「包名.接口/实例」的才是硬件接口
    }
    if (l.isEmpty() && quiet.isEmpty() && odd.isEmpty()) return "";
    l.sort((x, y) -> x.mainMs != y.mainMs ? Long.compare(y.mainMs, x.mainMs) : Long.compare(y.ms, x.ms));
    StringBuilder b = new StringBuilder(WAITS).append('\n');
    if (late >= 3) b.append("（整机都慢：").append(late).append(" 个本来就有的服务也晚到了一秒以上，下面的等待不能都算到缺硬件头上）\n");
    int left = 0;
    for (Wait w : l) {
      RomNeeds.Need need = RomNeeds.of(w.name);
      StringBuilder s = new StringBuilder();
      if (w.n == 0) s.append(w.first).append(" 起在等，日志里没有结果");
      else {
        s.append(w.mainMs > 0 ? "主线程等了 " + sec(w.mainMs) : "等了 " + sec(w.ms)).append(w.mainMs > 0 && w.ms - w.mainMs >= 300 ? "（连别的线程 " + sec(w.ms) + "）" : "");
        s.append("，").append(w.n).append(" 回，最长 ").append(sec(w.max)).append("，").append(w.first).append(" 起");
      }
      s.append("，pid ").append(who(w.pids)).append("：").append(LogDigest.cut(RomNeeds.brief(w.name), 100)).append(w.died ? "，等完就崩了" : "").append("。");
      // 等到了的就是有，不说没有
      if (need != null) s.append(w.came > 0 && w.never == 0 && need.tier != RomNeeds.Tier.ORDER ? "等到了，只是来得晚" : need.say);
      else s.append(w.never > 0 || w.n == 0 ? "表里没有，只记录" : w.came > 0 ? "等到了，只是来得晚" : w.slow == w.n ? "查一次花得久" : "表里没有，只记录");
      s.append('\n');
      if (left > 0 || b.length() + s.length() > WAITS_MAX - 500) left++;
      else b.append(s);
    }
    if (left > 0) b.append("（还有 ").append(left).append(" 个没放）\n");
    names(b, "查不到就走，不用管：", quiet);
    names(b, "没见过的，只记录：", odd);
    return b.toString();
  }

  private String who(Set<String> pids) {
    StringBuilder b = new StringBuilder();
    for (String p : pids) b.append(b.length() == 0 ? "" : "、").append(p).append(names.containsKey(p) ? "（" + names.get(p) + "）" : "");
    return b.toString();
  }

  private static void names(StringBuilder b, String head, List<Wait> l) {
    if (l.isEmpty()) return;
    l.sort((x, y) -> y.finds + y.n - x.finds - x.n);
    b.append(head);
    for (int i = 0; i < l.size() && i < 6; i++) b.append(i == 0 ? "" : "、").append(LogDigest.cut(RomNeeds.brief(l.get(i).name), 40)).append(' ').append(l.get(i).finds + l.get(i).n).append(" 次");
    b.append(l.size() > 6 ? " 等 " + l.size() + " 个\n" : "\n");
  }

  /**
   * 放在最前面、一眼看出是哪一种：开机引导卡住了，还是几个应用自己崩（系统没事）。整机原因带出来的不在里面，那个在下面另有一行。
   * 占着桌面位置的是谁，看系统自己起桌面的那一行；名字不像引导就不说是引导
   */
  private String gist(List<Item> rest) {
    Map<String, Integer> who = new LinkedHashMap<>();
    int stuck = 0;
    // 整个安卓重来过、那几个程序自己死过：先看下面，不提应用。只要有原生崩溃就不写「系统服务没有崩」，不一定分得清是谁
    boolean dead = coreDied || runs > 1, fine = true;
    String page = "", guide = guide();
    for (Item i : rest) {
      dead |= dead(i);
      fine &= i.rank != ABORT;
      if (i.rank != APP) continue;
      Matcher m = PROCESS.matcher(i.text.get(0));
      String p = m.find() ? m.group(1) : "";
      if (p.isEmpty()) continue;
      if (guide.isEmpty() || !(p + ":").startsWith(guide + ":")) {
        who.merge(p, i.n, Integer::sum);
        continue;
      }
      stuck += i.n;
      Matcher a = ACTIVITY.matcher(i.text.size() > 1 ? i.text.get(1) : "");
      if (a.find()) page = a.group(1).substring(a.group(1).lastIndexOf('.') + 1);
    }
    String ok = fine && !dead ? "。系统服务没有崩" : "";
    StringBuilder b = new StringBuilder();
    if (stuck > 1) b.append("【引导卡住】开机引导 ").append(guide).append(" 占着桌面的位置，").append(page.isEmpty() ? "自己崩了 " : "一到 " + LogDigest.cut(page, 80) + " 就崩，一共 ").append(stuck).append(" 次，所以到不了桌面")
        .append(ok).append("。开着时能在").append(SkipGuide.AT).append("跳过\n");
    if (who.isEmpty() || dead) return b.toString();  // 系统服务自己死过：它本来就排在最前面，应用的先不提
    List<Map.Entry<String, Integer>> l = new ArrayList<>(who.entrySet());
    l.sort((x, y) -> y.getValue() - x.getValue());
    b.append("【应用自己崩】").append(who.size()).append(" 个：");
    for (int i = 0; i < l.size() && i < 8; i++) b.append(i == 0 ? "" : "、").append(l.get(i).getKey()).append(' ').append(l.get(i).getValue()).append(" 次");
    return b.append(l.size() > 8 ? " 等" : "").append(ok).append('\n').toString();
  }

  String section() {
    for (String k : new ArrayList<>(open.keySet())) finish(k);
    StringBuilder b = new StringBuilder();
    List<Item> l = new ArrayList<>(items.values());
    l.sort((x, y) -> x.rank != y.rank ? x.rank - y.rank : x.seq - y.seq);
    List<String> all = new ArrayList<>();
    l = fold(l, all);
    b.append(gist(l));
    for (String s : all) b.append(s).append('\n');
    int left = 0;
    for (Item i : l) {
      StringBuilder s = new StringBuilder(i.first).append(i.n > 1 ? " 起 " + i.n + " 次（最后 " + i.last + "）" : "").append(' ');
      s.append(i.who).append("：").append(say(i.text.get(0), 300)).append('\n');
      boolean isolated = false;  // 空指针，而且就空在那个函数里：原生那半失败时栈里也有它，不能算
      for (int k = 1; k < i.text.size(); k++) {
        s.append("    ").append(say(i.text.get(k), k == 1 ? 300 : 160)).append('\n');
        isolated |= k > 1 && i.text.get(k).startsWith("at com.android.internal.os.Zygote.specializeAppProcess(") && i.text.get(k - 1).contains("java.lang.NullPointerException");
      }
      if (isolated) s.append("    （多半是隔离进程起不来，网页内核用不了：见 android/vinit/romsoc.c，看内核日志里的 rom soc）\n");
      String lack = i.rank == SYSTEM ? machine(i) : null;
      if (lack != null) s.append(blame(lack));
      if (left > 0 || b.length() + s.length() > MAX) left++;
      else b.append(s);
    }
    String w = waits();
    w += gaps(!w.isEmpty());
    List<String> spins = flood.spins(names);
    if (!spins.isEmpty()) w += SPIN + "\n" + String.join("\n", spins) + "\n";
    w += kills.section() + gcs.section();
    if (b.length() == 0) return w;
    return TITLE + "\n" + b + (left > 0 ? "（还有 " + left + " 种没放，在完整日志里）\n" : "") + (downDied > 0 ? "（关机以后又死了 " + downDied + " 个，不算）\n" : "") + w;
  }
}
