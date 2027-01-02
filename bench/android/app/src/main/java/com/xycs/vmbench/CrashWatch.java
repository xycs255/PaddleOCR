package com.xycs.vmbench;

import com.xycs.vmbench.rom.RomAdapt;
import com.xycs.vmbench.rom.RomGuard;
import com.xycs.vmbench.rom.RomTrial;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 到桌面以后看着反复崩的，一次开机一个。规矩在 {@link RomGuard}，这里管收日志、停、放回、告诉用户。
 *
 * <p>虚拟机里只多一个 logcat：只收系统服务记的事件和崩溃那两份（平时的日志不收，那才多），往共享目录写，最多两份 1 MB；没有事件时它睡着。
 * App 每 {@link #TICK_MS} 看一眼文件长没长，没有新的崩溃就什么也不做，不往虚拟机里敲命令。
 *
 * <p>停一个 = 先记进「App 自己改的地方」（以后每次开机的清单里不启动它），再 pm disable 让这次也停。pm 的记在 /data 里，
 * 下次到桌面时清回默认（{@link #clean}），所以关掉那一条以后不会还停着。
 * 停整个包（{@link RomGuard#loopers}）用的是 pm uninstall -k --user 0，见 {@link RomAdapt.Act#APP}。命令都从控制台走，
 * SELinux 严格时控制台在 vm_ctl 域里，和 pm disable 一样能做。
 */
final class CrashWatch {
  /** 引擎那边的；测试换成假的 */
  interface Io {
    GuestShell.Res run(String script) throws IOException;

    /** 手机开机后的毫秒数 */
    long now();

    /** 清单里已有什么；问虚拟机桌面、输入法是谁，哪些是用户自己装的（没问到 asked 是 false） */
    RomTrial.Known known();

    /** 系统日志里 zygote 说系统服务是哪个进程的那几行：没有它，认不出崩溃是不是真的 */
    List<String> head();

    /** false = 没存下 */
    boolean save(RomAdapt a);

    void note(String msg);

    /** 只进日志，不上界面 */
    default void log(String msg) {}

    /** 发通知 */
    void tell(String title, String text);

    /** 这个进程以前提示过没有；没有就记下 */
    boolean first(String proc);
  }

  static final String PREF = "crashStop", TITLE = "反复崩的自动停";
  static final String DIR = ".guard", FILE = "crash.txt";
  /** 到桌面以后多久开始收（开机时记下的也收得到）；多久看一眼 */
  static final long START_MS = 20_000, TICK_MS = 10_000;
  private static final int READ = 4 << 20, LINE = 4096;
  /** 有程序在很快地反复崩时，日志里记的那一行的开头，后面是「进程名 回数 秒数」。摘要的「滑动」一节认它；最多记这么多行 */
  static final String STORM = "反复崩着：";
  private static final int STORMS = 360;

  private final File dir;
  private final Io io;
  /** null = 不是厂商系统：只提示 */
  private final RomAdapt adapt;
  private final long begun;
  private final RomGuard.Log log = new RomGuard.Log();
  private RomTrial.Known known = new RomTrial.Known();
  private int asks;
  private long at, lines;
  private boolean dirty, cleaned;
  /** 正在看有没有变差的那几个；next = 它们是上次停的，这次停着它们从头开的机 */
  private List<RomAdapt.Item> watching = new ArrayList<>();
  private boolean next;
  private long from, until;
  private int stopped, storms;
  /** 进程名 → 它最近一次的 Java 报错：异常和每层原因，各带头几层调用栈。摘要只列 {@link #hints} 里有的 */
  private final Map<String, List<String>> errors = new LinkedHashMap<>();
  /** 正在收的那一段：哪个进程号的（报错的行可能和别的进程的交错）；进程名的那一行还没到是 null */
  private final Map<String, List<String>> open = new LinkedHashMap<>();
  private static final int ERRORS = 32, BLOCK = 24, EACH = 6;
  private static final Pattern ERROR = Pattern.compile("\\S+ +\\S+ +(\\d+) +\\d+ E AndroidRuntime *: (.*)"), OF = Pattern.compile("Process: ([\\w.:]{1,150}), PID: \\d+.*");
  /** 进程名 → 它是不是只带了 32 位的程序库；asked32 = 什么时候问的，过五分钟又崩了再问：用户可能照提示更新过了。命令没跑起来的不记 */
  private final Map<String, Boolean> only32 = new LinkedHashMap<>();
  private final Map<String, Long> asked32 = new LinkedHashMap<>();
  static final String ONLY32 = "它只带了 32 位的程序库，虚拟机只能跑 64 位的，所以打不开。要换成 64 位版：先在虚拟机的应用商店里更新它试试";
  private static final Pattern LIB = Pattern.compile("\\s*(\\d{1,18})\\s.*\\slib/(arm64-v8a|armeabi[\\w-]*)/[^/]+");
  /** 停整个包的命令没等到回音：可能没做，也可能做完了。下一眼起问虚拟机它还在不在；unsureAsks = 问过几回；sent = 发命令前日志到哪了 */
  private final List<RomAdapt.Item> unsure = new ArrayList<>();
  private static final int UNSURE = 6;
  private int unsureAsks;
  /** {@link #clean} 刚又停了一遍的整个包，等着记是什么时候 */
  private final List<String> again = new ArrayList<>();
  private long sent;
  /** 给摘要的 */
  private final List<String> did = new ArrayList<>();
  private final Map<String, String> hints = new LinkedHashMap<>();
  private volatile String line = "刚到桌面，还没开始看";

  /** fresh = 上次开着时自动停的、这次头一回停着它们从头开（{@link RomAdapt#fresh}，要在 {@link RomAdapt#booted} 之前拿） */
  CrashWatch(File share, Io io, RomAdapt adapt, List<RomAdapt.Item> fresh) {
    dir = new File(share, DIR);
    this.io = io;
    this.adapt = adapt;
    begun = io.now();
    if (!fresh.isEmpty()) {
      watching = new ArrayList<>(fresh);
      next = true;
      until = begun + RomGuard.WATCH_MS;
    }
  }

  /** 换成空的目录；不行就不看 */
  boolean begin() {
    end();
    return dir.mkdirs();
  }

  /** 虚拟机停了：里面有用户装了哪些应用，共享目录又是每台都看得到的，不留 */
  void end() {
    VmStore.deleteTree(dir);
  }

  /** 控制台上敲的那一行。logd 重启时 logcat 会退出，再接着；目录没了（App 换了一台）就不再收。同一次开机只起一个 */
  static String command() {
    String m = RomLog.MOUNT, d = m + "/" + DIR;
    return "su 0 sh -c '(mkdir -p " + m + "; grep -q \" " + m + " hostfs \" /proc/mounts || mount -t hostfs none " + m + "; "
        + "mkdir /dev/.crashwatch || exit; while [ -d " + d + " ]; do "
        + "logcat -b events,crash -v threadtime -f " + d + "/" + FILE + " -r 1024 -n 1 am_crash:I am_anr:I am_proc_start:I boot_progress_start:I AndroidRuntime:E \"*:S\"; "
        + "sleep 5; done) >/dev/null 2>&1 </dev/null &'";
  }

  /** 看一眼。会在虚拟机里跑命令，在后台线程调，别同时调两个 */
  synchronized void step() {
    try {
      look();
    } finally {
      line = text();
    }
  }

  private void look() {
    clean();
    read();
    if (log.last() >= 0) {
      for (String p : again) log.off(p, log.last());
      again.clear();
    }
    sure();
    worse();
    String s = dirty ? RomGuard.storm(log) : null;
    if (s != null && storms < STORMS) {
      storms++;
      io.log(STORM + s + " " + RomGuard.stormSec());
    }
    dirty |= log.waiting();  // 上一眼看着像要停整个包的，这一眼要有个说法
    if (!dirty) return;
    if (!known.asked && (adapt != null ? loops() : RomGuard.guideLoops(log))) {
      known = io.known();
      if (!known.asked && ++asks < 3) return;  // 刚开机时命令通道常占着：下回再问，先别急着说「没停」
    }
    dirty = false;
    RomTrial.Boot b = adapt == null || !loops() ? new RomTrial.Boot() : boot();
    if (adapt != null) {
      Map<RomAdapt.Act, String> due = new LinkedHashMap<>(RomGuard.due(log, b, known, adapt));
      due.putAll(RomGuard.loopers(log, b, known, adapt, io::head));
      stop(due);
    }
    List<String> say = new ArrayList<>();
    for (Map.Entry<String, String> e : RomGuard.hints(log, b, known, adapt).entrySet()) {
      if (unsure.stream().anyMatch(i -> i.act.name.equals(e.getKey()))) continue;  // 还没问清楚，先不说
      boolean no64 = no64(e.getKey());
      String v = e.getValue() + (no64 ? "。" + ONLY32 : "");
      hints.put(e.getKey(), v);
      // 以前只说过它崩、没说过为什么的，再说一次
      if (!e.getValue().endsWith(RomGuard.KNOWN) && io.first(e.getKey() + (no64 ? " 32" : ""))) say.add(e.getKey() + "：" + v);
    }
    if (say.isEmpty()) return;
    String text = String.join("\n", say.subList(0, Math.min(3, say.size()))) + (say.size() > 3 ? "\n一共 " + say.size() + " 个" : "") + (adapt == null ? "。App 没有动它" : "");
    io.note("反复崩：" + text.replace("\n", "；"));
    io.tell("」里有程序反复崩溃", text);
  }

  /**
   * 报错是找不到程序库的，看一眼它的安装包：程序库只有 32 位的，那就怎么开都打不开，和虚拟机的别处无关。
   * 安卓 14 谷歌版 GSI 自带的 Chrome 就是这样：arm64 目录里只有 0 字节的占位，真的都在 armeabi-v7a 里。
   */
  private boolean no64(String proc) {
    List<String> e = errors.get(proc);
    if (e == null || e.stream().noneMatch(s -> s.contains("UnsatisfiedLinkError"))) return false;
    Boolean b = only32.get(proc);
    if (b != null && io.now() - asked32.get(proc) < RomGuard.WINDOW_MS) return b;
    try {
      // 安卓 10 的 unzip 不认通配，所以全列出来再挑
      GuestShell.Res r = io.run("P=$(pm path --user 0 " + GuestShell.sq(proc.split(":")[0]) + ") || exit 1\n"
          + "echo \"$P\" | sed -n 's/^package://p' | while read -r f; do L=$(unzip -l \"$f\" </dev/null) || exit 1; echo \"$L\" | grep ' lib/' || :; done");
      boolean v = r.rc == 0 ? no64Libs(r.outText()) : b != null && b;
      only32.put(proc, v);
      asked32.put(proc, io.now());
      return v;
    } catch (IOException x) {
      return b != null && b;
    }
  }

  /** unzip -l 列出来的：有 32 位的程序库，没有一个不是空的 64 位的 */
  static boolean no64Libs(String list) {
    boolean arm32 = false;
    for (String l : list.split("\n")) {
      Matcher m = LIB.matcher(l);
      if (!m.matches() || Long.parseLong(m.group(1)) == 0) continue;
      if (m.group(2).equals("arm64-v8a")) return false;
      arm32 = true;
    }
    return arm32;
  }

  private boolean loops() {
    return RomGuard.looping(log);
  }

  // ---- 日志 ----

  /** 从上回读到的地方接着读。logcat 写满一份会改名成 .1、从头写新的：先把那份剩下的读完 */
  private void read() {
    File f = new File(dir, FILE);
    if (f.length() < at) {
      part(new File(dir, FILE + ".1"), at);
      at = 0;
    }
    long n = part(f, at);
    if (n >= 0) at = n;
  }

  /** 读到哪了；没有整行可读就停在原处 */
  private long part(File f, long from) {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      if (r.length() <= from) return from;
      r.seek(from);
      byte[] b = new byte[(int) Math.min(READ, r.length() - from)];
      r.readFully(b);
      int start = 0;
      for (int i = 0; i < b.length; i++) {
        if (b[i] != '\n') continue;
        String l = new String(b, start, Math.min(LINE, i - start), StandardCharsets.UTF_8);
        lines++;
        if (RomGuard.line(log, l)) dirty = true;
        error(l);
        start = i + 1;
      }
      return from + (start == 0 && b.length == READ ? b.length : start);
    } catch (IOException e) {
      return -1;
    }
  }

  /** 报错的那几行。应用自己写的那句话里可能有网址、文件名，抹掉 */
  private void error(String l) {
    Matcher m = ERROR.matcher(l);
    if (!m.matches()) return;
    String pid = m.group(1), t = m.group(2);
    if (t.startsWith("FATAL EXCEPTION")) {
      if (open.size() >= ERRORS) open.remove(open.keySet().iterator().next());
      open.put(pid, new ArrayList<>());
      return;
    }
    List<String> b = open.get(pid);
    if (b == null) return;
    Matcher p = OF.matcher(t);
    if (b.isEmpty() && p.matches()) {
      errors.remove(p.group(1));
      if (errors.size() >= ERRORS) errors.remove(errors.keySet().iterator().next());
      errors.put(p.group(1), b);
      return;
    }
    if (b.size() >= BLOCK) return;
    boolean at = t.startsWith("\tat ") || t.startsWith("\t... ");
    int n = 0;
    while (n < b.size() && b.get(b.size() - 1 - n).startsWith("  ")) n++;
    if (at && n >= EACH) return;
    b.add(at ? "  " + LogDigest.cut(t.trim(), 160) : LogDigest.cut(Tombstones.mask(t), 300));
  }

  /** 收到的从头看一遍，说得出是哪个组件的才有 pkg、cls */
  private RomTrial.Boot boot() {
    try {
      return RomWhy.look(io.head(), java.util.Arrays.asList(new File(dir, FILE + ".1"), new File(dir, FILE)));
    } catch (RuntimeException | OutOfMemoryError e) {  // 日志是虚拟机写的
      return new RomTrial.Boot();
    }
  }

  // ---- 停、放回 ----

  private void stop(Map<RomAdapt.Act, String> due) {
    List<RomAdapt.Item> l = new ArrayList<>();
    StringBuilder say = new StringBuilder();
    boolean any = false;
    for (Map.Entry<RomAdapt.Act, String> e : due.entrySet()) {
      if (stopped >= RomGuard.MOST) break;
      RomAdapt.Item i = adapt.guard(e.getKey(), e.getValue());
      if (!io.save(adapt)) {  // 记不下来就不停：不然它停着，哪里都看不到
        if (i.act.whole()) adapt.refused(i, RomGuard.UNSAVED);  // 一条命令也没跑，没有要放回的
        else adapt.back(i, RomGuard.UNSAVED);
        break;
      }
      stopped++;
      long t = -1;
      boolean whole = i.act.whole();
      try {
        GuestShell.Res r = io.run(whole
            ? "T=$(date '+%m-%d %H:%M:%S')\npm uninstall -k --user 0 " + name(i.act.name) + " | grep -q '^Success' || exit 1\necho \"T $T\""
            : "pm disable --user 0 " + name(i.act.name) + " | grep -q 'new state: disabled' || exit 1\necho \"T $(date '+%m-%d %H:%M:%S')\"");
        String o = r.outText();
        if (r.rc == 0 && o.startsWith("T ")) t = RomGuard.clock(o.substring(2).trim());
        if (whole && r.rc != 0) {  // 清单管不了整个包，没停成就是没停成，照实说
          adapt.refused(i, RomGuard.REFUSED + "（系统不让）");
          io.save(adapt);
          did.add(RomGuard.REFUSED + "：" + i.act.name);
          io.note("反复崩：" + i.act.name + " " + RomGuard.REFUSED + "（pm 返回 " + r.rc + "），它还在崩");
          continue;
        }
      } catch (IOException x) {
        io.note("反复崩：没能马上停（" + x.getMessage() + "）");
        if (whole) {
          if (unsure.isEmpty()) sent = log.last();
          unsure.add(i);
          unsureAsks = 0;
        }
      }
      if (t >= 0) {
        from = l.isEmpty() ? t : from;
        if (whole) log.off(i.act.name, t);
        l.add(i);
      }
      String what = i.act.pkg() + (whole ? " 整个程序（只对当前用户，它的数据留着）" + (t >= 0 ? "" : "（命令没等到回音，过一会儿再看停没停成）")
          : " 的 " + i.act.cls().substring(i.act.cls().lastIndexOf('.') + 1) + (t >= 0 ? "" : "（这次没停成，下次开机起不启动它）")) + "：" + i.why;
      any |= whole;
      did.add((whole ? "停用了 " : "停了 ") + what);
      say.append(say.length() == 0 ? "" : "\n").append(what);
    }
    if (say.length() == 0) return;
    if (!l.isEmpty()) {
      if (!next || io.now() >= until) watching.clear();
      watching.addAll(l);
      next = false;
      until = io.now() + RomGuard.WATCH_MS;
    }
    io.note("反复崩，自动停了：" + say.toString().replace("\n", "；"));
    io.tell(any ? l.isEmpty() ? "」正在停反复崩溃的程序" : "」停用了反复崩溃的程序" : "」停了反复崩溃的服务", say + "\n在「App 自己改的地方」里能放回去");
  }

  /** 没等到回音的那几个，问清楚。停好了就和平常一样看有没有变差；老是没停成，留到下次到桌面 */
  private void sure() {
    unsure.removeIf(i -> i.state != RomAdapt.State.ON);  // 用户自己放回去了
    if (unsure.isEmpty()) return;
    StringBuilder b = new StringBuilder("L=$(pm list packages --user 0) || exit 1\necho \"$L\" | grep -qx package:android || exit 1\n");
    for (int i = 0; i < unsure.size(); i++) b.append("echo \"$L\" | grep -qxF ").append(GuestShell.sq("package:" + unsure.get(i).act.name)).append(" || echo OFF").append(i).append('\n');
    List<RomAdapt.Item> l = new ArrayList<>();
    try {
      GuestShell.Res r = io.run(b + "true");
      List<String> o = java.util.Arrays.asList(r.outText().split("\\s+"));
      for (int i = 0; r.rc == 0 && i < unsure.size(); i++) if (o.contains("OFF" + i)) l.add(unsure.get(i));
    } catch (IOException ignored) {
      // 下一眼再问
    }
    if (!l.isEmpty()) {
      boolean on = !watching.isEmpty() && !next && io.now() < until;
      if (!on) watching.clear();
      from = on ? Math.min(from, sent) : sent;  // 做完的时候说不准：别的程序从发命令以前看起，它自己从现在看起
      next = false;
      until = io.now() + RomGuard.WATCH_MS;
      for (RomAdapt.Item i : l) {
        log.off(i.act.name, log.last());
        did.add("停好了 " + i.act.name);
        io.note("反复崩：" + i.act.name + " 停好了");
      }
      watching.addAll(l);
      unsure.removeAll(l);
    }
    if (++unsureAsks < UNSURE || unsure.isEmpty()) return;
    for (RomAdapt.Item i : unsure) {
      did.add("没停成 " + i.act.name + "，下次到桌面再停");
      io.note("反复崩：" + i.act.name + " 这次没停成，下次到桌面再停");
    }
    unsure.clear();
    dirty = true;  // 还在崩的话要说一声
  }

  private void worse() {
    if (watching.isEmpty()) return;
    watching.removeIf(i -> i.state != RomAdapt.State.ON);  // 用户自己放回去了
    Set<String> pkgs = new LinkedHashSet<>(), whole = new LinkedHashSet<>();
    for (RomAdapt.Item i : watching) {
      pkgs.add(i.act.pkg());
      if (i.act.whole()) whole.add(i.act.pkg());
    }
    String why = watching.isEmpty() ? null : RomGuard.worse(log, next ? -1 : from, pkgs, whole, known, next);
    if (why == null) {
      if (io.now() >= until) watching.clear();
      return;
    }
    List<RomAdapt.Item> l = watching;
    watching = new ArrayList<>();
    for (RomAdapt.Item i : l) adapt.back(i, "停了它以后，" + why);
    io.save(adapt);
    cleaned = false;
    clean();
    String text = String.join("、", pkgs) + "：停了以后，" + why + "。" + (next ? "下次开机照常启动它" : "已经放回去") + "，不会再自动停";
    did.add("放回 " + text);
    io.note("反复崩：放回 " + text);
    io.tell("」里自动停的放回去了", text);
  }

  /** 整个包的照它现在该停还是该放再做一遍（/data 可能换过，上次也可能没做成）。用 pm 停过的组件清回默认：这次开机的清单已经不启动它们了，或者用户、我们自己要放回去。没成的下次再来 */
  private void clean() {
    if (cleaned || adapt == null) return;
    cleaned = true;
    if (clean(adapt, io::run, again, s -> {
      did.add(s);
      io.note("反复崩：" + s);
    })) io.save(adapt);
  }

  interface Run {
    GuestShell.Res run(String script) throws IOException;
  }

  static boolean clean(RomAdapt a, Run io) {
    return clean(a, io, new ArrayList<>(), s -> {});
  }

  /** true = 有变化，要存盘。off = 往里放停好了的整个包；say = 有没停成的，照实说 */
  static boolean clean(RomAdapt a, Run io, List<String> off, java.util.function.Consumer<String> say) {
    List<String> l = a.live(), on = new ArrayList<>();
    if (l.isEmpty()) return false;
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < l.size(); i++) {
      String n = name(l.get(i));
      if (a.stopped(l.get(i))) on.add(l.get(i));
      if (l.get(i).indexOf(' ') >= 0) b.append("pm default-state --user 0 ").append(n).append(" | grep -q 'new state: default'");
      else if (on.contains(l.get(i))) b.append("pm uninstall -k --user 0 ").append(n).append(" | grep -Eq '^Success|not installed for'");
      else b.append("pm install-existing --user 0 ").append(n).append(" | grep -Eq 'installed for user|exist'");  // 包已经不在了：没有什么可放回的
      b.append(" && echo D").append(i).append('\n');
    }
    boolean any = false;
    try {
      GuestShell.Res r = io.run(b + "true");
      List<String> o = java.util.Arrays.asList(r.outText().split("\\s+"));
      for (int i = 0; i < l.size(); i++) {
        String n = l.get(i);
        boolean want = on.contains(n);
        if (n.indexOf(' ') < 0 && a.stopped(n) != want) continue;  // 命令跑着的时候用户拨了开关：刚才做的不是他现在要的，还记着
        if (o.contains("D" + i)) {
          a.cleaned(n);
          if (want) off.add(n);
        } else if (want && r.rc == 0) {  // 命令做完了，pm 不让：别再说它停着
          a.back(a.app(n), RomGuard.REFUSED + "（系统不让）");
          say.accept(n + " " + RomGuard.REFUSED + "（系统不让）");
        } else continue;
        any = true;
      }
    } catch (IOException ignored) {
      // 还记着，下次到桌面再清
    }
    return any;
  }

  /** 「包名 类名」→ 给 pm 用的。类名里有 $，要包起来 */
  private static String name(String n) {
    return GuestShell.sq(n.replace(' ', '/'));
  }

  // ---- 摘要 ----

  /** 一行：停了谁、放回谁、只提示的有谁。{@link #step} 可能正等着虚拟机，这里不等它 */
  String line() {
    return line;
  }

  private String text() {
    StringBuilder b = new StringBuilder("到桌面以后看着反复崩的（").append(RomGuard.TIMES).append(" 回起）：");
    if (did.isEmpty() && hints.isEmpty()) b.append(lines == 0 ? "没收到系统日志" : "没有");
    else {
      List<String> l = new ArrayList<>(did);
      for (Map.Entry<String, String> e : hints.entrySet()) l.add("没停 " + e.getKey() + "，" + e.getValue());
      b.append(String.join("；", l));
    }
    b = new StringBuilder(LogDigest.cut(b.toString(), 500));
    int n = 0;
    for (String p : hints.keySet()) {
      if (++n > 3) break;
      List<String> e = errors.get(p);
      String one = e == null || e.isEmpty() ? RomGuard.last(log, p) : String.join("\n", e);
      if (!one.isEmpty()) b.append('\n').append(p).append(" 最近一次的报错：\n").append(e == null || e.isEmpty() ? LogDigest.cut(Tombstones.mask(one), 300) : one);
    }
    return b.toString();
  }
}
