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
 * <p>同一份日志还能变成给程序用的（{@link #look}）：谁、崩在哪个组件、几次、是不是整机的原因，给「自己试」（{@link RomTrial}）用。
 * 日志谁都能写，所以那边只认系统服务自己记过的进程，对不上的只报告。
 */
final class RomWhy {
  static final String TITLE = "==厂商系统：为什么退出==";
  static final String WAITS = "==厂商系统：在等什么==";
  static final int MAX = 4000, WAITS_MAX = 1800;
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

  /** boot.txt.7 … boot.txt，早的在前；一个都没有是空串 */
  static String of(List<File> logs) {
    return read(logs).section();
  }

  /** 给程序用的那一份，见 {@link #look()} */
  static RomTrial.Boot look(List<File> logs) {
    return read(logs).look();
  }

  private static RomWhy read(List<File> logs) {
    RomWhy w = new RomWhy();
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
    Matcher m = LINE.matcher(l);
    if (!m.matches()) return;
    String at = m.group(1), pid = m.group(3), tid = m.group(4), tag = m.group(6).trim(), msg = m.group(7), key = pid + "/" + tid + "/" + tag;
    char level = m.group(5).charAt(0);
    long now = ms(at, m.group(2));
    if (!sys.isEmpty() && !pid.equals(sys) && (old.contains(pid) || tag.equals("am_proc_start") && !started.containsKey(pid))) fooled();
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
    if (tag.equals("SystemServerTiming")) name(pid, "system_server");
    if (tag.equals("ShutdownThread")) down = true;
    else if (tag.equals("boot_progress_start")) down = false;  // 系统自己重启，日志接着写在同一处
    if (level != 'E' && level != 'W') return;
    String t = msg.trim();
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

  /** 有两个进程都像系统服务：分不清哪个是真的。这一轮认过的都不算，到下次真的重来之前也不再认，只报告 */
  private void fooled() {
    for (Item i : trusted) i.by = null;
    trusted.clear();
    started.clear();
    old.add(sys);
    sys = zygote = "";
    runs--;
  }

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
    return d > 600_000 ? 0 : d;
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

  /** 线程 tid 刚崩：是不是刚等完谁 */
  private void after(String tid, long now) {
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

  /** 不怪应用的：整机的原因；看不出来是 null */
  private static String machine(Item i) {
    for (String s : i.text) {
      if (s.contains("DeadSystemException") || s.contains("DeadSystemRuntimeException")) return "系统服务死了，跟着死的";
      if (s.contains("pthread_create") || s.contains("unable to create new native thread")) return "建不出线程";
      if (s.contains("No space left on device") || s.contains("ENOSPC") || s.contains("SQLiteFullException")) return "磁盘满了";
      if (s.contains("/sys/fs/bpf") || s.contains("BPF map")) return "BPF 写不进";
    }
    return null;
  }

  /** 给程序用的多认几句：对方的进程死了、发不了广播、网络服务写不进 uid 权限表、内存不够。给人看的那份不动 */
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
      boolean dead = i.rank == SYSTEM && !i.text.get(0).contains("BOOT FAILURE") && !i.who.equals("Zygote");  // 前者只是一个服务没起来
      if (dead) sysDead++;
      if (dead && b.evidence.isEmpty()) b.evidence = say(String.join(" ", i.text.subList(0, Math.min(2, i.text.size()))), 200);
      String m = notItsFault(i), last = i.text.size() > 1 ? i.text.get(1) : i.text.get(0);
      if (m == null && hurt == i.run && i.rank != SYSTEM) m = why + "以后";
      if (i.rank != ABORT && m != null && (m.startsWith("建不出线程") || m.startsWith("磁盘满") || m.startsWith("BPF")) && hurt != i.run) {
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
      b.add(new RomTrial.Crash(proc, pkg, cls, flat(what), say(text, 160), i.rank == SYSTEM, m));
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
      by.computeIfAbsent(why != null ? why : "\n" + last.replaceAll("0x[0-9a-fA-F]+|\\d+", "#"), k -> new ArrayList<>()).add(i);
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
      StringBuilder b = new StringBuilder(e.getValue().get(0).first).append(" 起 ").append(n).append(" 次 整机的原因，不是应用自己的错：").append(known ? e.getKey() : "好几个应用同一句").append("（");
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

  String section() {
    for (String k : new ArrayList<>(open.keySet())) finish(k);
    StringBuilder b = new StringBuilder();
    List<Item> l = new ArrayList<>(items.values());
    l.sort((x, y) -> x.rank != y.rank ? x.rank - y.rank : x.seq - y.seq);
    List<String> all = new ArrayList<>();
    l = fold(l, all);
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
      if (left > 0 || b.length() + s.length() > MAX) left++;
      else b.append(s);
    }
    String w = waits();
    if (b.length() == 0) return w;
    return TITLE + "\n" + b + (left > 0 ? "（还有 " + left + " 种没放，在完整日志里）\n" : "") + (downDied > 0 ? "（关机以后又死了 " + downDied + " 个，不算）\n" : "") + w;
  }
}
