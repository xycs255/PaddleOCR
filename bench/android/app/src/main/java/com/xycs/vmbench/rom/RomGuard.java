package com.xycs.vmbench.rom;

import com.xycs.vmbench.rom.RomAdapt.Act;
import com.xycs.vmbench.rom.RomTrial.Boot;
import com.xycs.vmbench.rom.RomTrial.Crash;
import com.xycs.vmbench.rom.RomTrial.Known;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 到桌面以后看着有没有东西反复崩、反复被拉起来。只有规矩，不碰虚拟机；怎么收日志、怎么停由 CrashWatch 做。
 *
 * <p>和 {@link RomTrial} 的分工：那边是刚建的、没有用户数据的一台，开几次机比着试；这边是用户正在用的那台，所以更严：
 * <ul>
 * <li>{@link #WINDOW_MS} 里同一个进程、同一句异常崩了 {@link #TIMES} 回才算。安卓重拉服务是隔 1、4、16、64 秒，四回大约二十秒就到；
 *     PLR110 上停用名单没带时，电池调度约 1.7 秒崩一回（v165 的日志），用户手动点开就崩的应用很难在五分钟里点够四回。
 * <li>只停一个服务或接收者（{@link RomTrial.Crash#cls} 不空的），整个应用、界面都不停；能停谁还是 {@link RomTrial#allowed} 说了算。
 * <li>没问到桌面、输入法是谁、哪些是用户自己装的，就只提示。
 * <li>停了以后变差（{@link #worse}）就放回去，以后不再自动停它。
 * </ul>
 *
 * <p>说不出是哪个组件的，平时只提示。只有一种例外，{@link #loopers}：常驻的系统程序一起来就崩、马上又被拉起来，停不下来。
 * 魅族 22 的 com.upuphone.starrynet 崩在自己的 Application 里，每秒三次多，两分钟 395 次（v173 的日志），整台都跟着卡。
 * 这时给当前用户停用整个包（{@link RomAdapt.Act#APP}），条件比停组件严得多，只在标准布局上做，一加的不做。
 */
public final class RomGuard {
  private RomGuard() {}

  public static final int TIMES = 4;
  public static final long WINDOW_MS = 5 * 60_000L;
  /** 提示的结尾是这一句：停过它、又放回了，用户已经知道，不用再通知 */
  public static final String KNOWN = "没有再停";
  /** 停整个包时 pm 不让 */
  public static final String REFUSED = "想停它没停成";
  /** 手机存不下记录，所以一条命令也没跑 */
  public static final String UNSAVED = "手机存不进去，没有停";
  /**
   * 只在这一版安卓上停整个包：pm uninstall -k 留得住数据目录，密钥不一定。安卓 14 的 services.jar 里，带不带 -k 都把这个包的 uid
   * 名下的密钥全清掉（clearPackageStateForUserLIF → clearKeystoreData），uid 1000 的包一停，设置、系统服务和别的 uid 1000 程序的密钥一起没了，放不回来。
   * 安卓 16 的（看的是一加的）带 -k 时在那以前就返回。15、17 的没看过，不算
   */
  public static final int APP_SDK = 36;
  /** 崩的是占着桌面位置的开机引导：App 不替用户跳过，告诉他在哪点 */
  static final String GUIDE = "它是开机引导，占着桌面的位置，所以卡在引导里。要进桌面，在" + RomTrial.SKIP_AT + "点一下";
  /** 一次开机最多停几样：比这还多，多半是整台有别的毛病 */
  public static final int MOST = 3;
  /** 停了以后看多久 */
  public static final long WATCH_MS = 2 * 60_000L;

  /**
   * 整个包的门槛：{@link #FAST_MS} 里同一句话崩了 {@link #FAST} 回，这次开机里也没有哪一回活过 {@link #SHORT_MS}。
   * v173 的日志里 starrynet 每回都不到半秒，头一回也是（引导走完以前系统根本不起它）
   */
  static final int FAST = 30;
  static final long FAST_MS = 60_000, SHORT_MS = 5_000;
  /** 停整个包以后，头这么久里它自己再崩不算没停住：pm 还没做完，正要起的也可能再崩一回 */
  static final long SETTLE_MS = 15_000;
  /** 每秒崩到这么多回，就在日志里记一笔，摘要的「滑动」一节要提醒 */
  static final double STORM = 2;
  static final long STORM_MS = 10_000;

  /** 系统服务记的一次崩溃，或者没有响应 */
  static final class Event {
    /** 虚拟机的钟，毫秒。只拿来比先后和隔多久，月份按 31 天算 */
    final long at;
    final String proc, what;
    /** 谁写的这一行（进程号）；用户；应用的标志（ApplicationInfo.flags）；崩的那一回活了多久，不知道是 -1 */
    String by = "", user = "";
    long flags, life = -1;

    Event(long at, String proc, String what) {
      this.at = at;
      this.proc = proc;
      this.what = what;
    }
  }

  /** 收到的那一小份日志里的事 */
  public static final class Log {
    final List<Event> events = new ArrayList<>();
    /** zygote 每起来一次是什么时候：第二次起是系统自己重来了 */
    final List<Long> starts = new ArrayList<>();
    /** 进程名 → 每一回活了多久 */
    final Map<String, Life> lives = new HashMap<>();
    /** 看到的最后一行是什么时候 */
    long last = -1;
    /** 等着下回再看一眼才停整个包的：包名 → 上回看时一共崩了几回 */
    final Map<String, Integer> wait = new HashMap<>();
    /** 这次开机里停好的整个包 → 什么时候（虚拟机的钟） */
    final Map<String, Long> off = new HashMap<>();

    /** 看到的最后一行是什么时候，还没有是 -1 */
    public long last() {
      return last;
    }

    public void off(String pkg, long at) {
      off.put(pkg, at);
    }

    public boolean waiting() {
      return !wait.isEmpty();
    }
  }

  private static final class Life {
    String pid = "", uid = "";
    /** 现在这一回什么时候起的，-1 = 没有在跑的 */
    long from = -1, longest;
    int crashes;
    /** 有一回说不清活了多久，又不是头一回（头一回可能在收日志以前就起来了） */
    boolean odd;

    void end(long at) {
      if (from >= 0) longest = Math.max(longest, at - from);
      from = -1;
    }
  }

  private static final Pattern LINE = Pattern.compile("(?:\\d{4}-)?(\\d\\d)-(\\d\\d) (\\d\\d):(\\d\\d):(\\d\\d)\\.(\\d{3}) +(\\d+) +\\d+ I (am_crash|am_anr|am_proc_start|boot_progress_start) *: ?(.*)");
  private static final Pattern CREATED = Pattern.compile(".*? +(\\d+) +\\d+ I Zygote *: System server process (\\d+) has been created.*"), ZYGOTE = Pattern.compile(".*? +(\\d+) +\\d+ I boot_progress_start *:.*");
  private static final Pattern DATE = Pattern.compile("(\\d\\d)-(\\d\\d) (\\d\\d):(\\d\\d):(\\d\\d)");
  private static final Pattern VICTIM = Pattern.compile("DeadObjectException|TimeoutException|DidNotStartInTimeException");
  private static final int EVENTS = 4000;

  private static long at(Matcher m) {
    long v = (Integer.parseInt(m.group(1)) * 31L + Integer.parseInt(m.group(2))) * 24 + Integer.parseInt(m.group(3));
    return ((v * 60 + Integer.parseInt(m.group(4))) * 60 + Integer.parseInt(m.group(5))) * 1000;
  }

  /** 虚拟机里 date '+%m-%d %H:%M:%S' 说的；看不懂是 -1 */
  public static long clock(String date) {
    Matcher m = DATE.matcher(date);
    return m.matches() ? at(m) : -1;
  }

  /** 收日志的一行，不认识的跳过。true = 又崩了一个 */
  public static boolean line(Log g, String l) {
    Matcher m = LINE.matcher(l);
    if (!m.matches()) return false;
    long t = at(m) + Integer.parseInt(m.group(6));
    g.last = t;
    String tag = m.group(8);
    if (tag.equals("boot_progress_start")) {
      if (!g.starts.contains(t)) g.starts.add(t);
      return false;
    }
    if (tag.equals("am_proc_start")) {  // [用户,进程号,uid,进程名,为什么起,为了谁]
      String[] f = m.group(9).replaceFirst("^\\[", "").split(",", 6);
      if (f.length < 5 || !f[3].matches("[\\w.:]{1,150}") || g.lives.size() >= 2000 && !g.lives.containsKey(f[3])) return false;
      Life x = g.lives.computeIfAbsent(f[3], k -> new Life());
      x.end(t);
      x.from = t;
      x.pid = f[1];
      x.uid = f[2];
      return false;
    }
    // am_crash: [进程号,用户,进程名,标志,异常,那句话,…]；am_anr: [用户,进程号,进程名,标志,原因]
    String[] f = m.group(9).replaceFirst("^\\[", "").split(",", 7);
    if (f.length < 5 || !f[2].matches("[\\w.:]{1,150}")) return false;
    boolean anr = tag.equals("am_anr");
    String what = anr ? "没有响应" : f[4] + (f.length > 5 ? "：" + f[5] : "");
    if (g.events.size() >= EVENTS) g.events.remove(0);
    Event e = new Event(t, f[2], what.replaceAll("0x[0-9a-fA-F]+|\\d+", "#"));
    e.by = m.group(7);
    if (!anr) {
      e.user = f[1];
      e.flags = f[3].matches("-?\\d{1,18}") ? Long.parseLong(f[3]) : 0;
      Life x = g.lives.computeIfAbsent(e.proc, k -> new Life());
      if (x.from >= 0 && x.pid.equals(f[0]) && t >= x.from) e.life = t - x.from;
      else x.odd |= x.crashes > 0;
      x.crashes++;
      x.end(t);
    }
    g.events.add(e);
    return !anr;
  }

  /** 它最近一次崩，系统记的是什么异常（数字换成 #）；没有是空串 */
  public static String last(Log g, String proc) {
    for (int i = g.events.size() - 1; i >= 0; i--) if (g.events.get(i).proc.equals(proc)) return g.events.get(i).what;
    return "";
  }

  /** 有没有哪个进程崩够了 {@link #TIMES} 回 */
  public static boolean looping(Log g) {
    Set<String> procs = new LinkedHashSet<>();
    for (Event e : g.events) procs.add(e.proc);
    for (String p : procs) if (loops(g, p) >= TIMES) return true;
    return false;
  }

  /** 反复崩的里面有没有名字像开机引导的：不是厂商系统时，有才去问虚拟机 */
  public static boolean guideLoops(Log g) {
    Set<String> procs = new LinkedHashSet<>();
    for (Event e : g.events) procs.add(e.proc);
    for (String p : procs) if (RomTrial.guideName(RomTrial.base(p)) && loops(g, p) >= TIMES) return true;
    return false;
  }

  /** 这个进程同一句话在 {@link #WINDOW_MS} 里最多崩了几回；没有响应的不算 */
  static int loops(Log g, String proc) {
    int most = 0;
    Map<String, List<Long>> by = new HashMap<>();
    for (Event e : g.events) {
      if (!e.proc.equals(proc) || e.what.equals("没有响应")) continue;
      List<Long> l = by.computeIfAbsent(e.what, k -> new ArrayList<>());
      l.removeIf(t -> e.at - t > WINDOW_MS || e.at < t);  // 钟往回拨过：从头数
      l.add(e.at);
      most = Math.max(most, l.size());
    }
    return most;
  }

  /** 这以后又崩了几回 */
  private static int since(Log g, String proc, long from) {
    int n = 0;
    for (Event e : g.events) if (e.proc.equals(proc) && e.at > from && !e.what.equals("没有响应")) n++;
    return n;
  }

  private static String times(int n) {
    return WINDOW_MS / 60_000 + " 分钟里崩了 " + n + " 回";
  }

  /** 现在该停的：组件 → 为什么 */
  public static Map<Act, String> due(Log g, Boot b, Known k, RomAdapt a) {
    Map<Act, String> l = new LinkedHashMap<>();
    if (!k.asked) return l;
    for (Crash c : b.crashes) {
      if (c.n < TIMES || no(c, k) != null) continue;
      Act x = Act.stop(c.pkg, c.cls);
      int n = loops(g, c.proc);
      if (n >= TIMES && a.free(x)) l.put(x, times(n) + "，每次都又被拉起来：" + c.say);
    }
    return l;
  }

  /** 日志里系统服务是哪个进程，看 zygote 自己说的（{@code head}）。说法不止一个，或者系统重来过，就当不知道（空串）：应用也能往那份日志里写 */
  static String server(List<String> head) {
    Set<String> z = new LinkedHashSet<>(), s = new LinkedHashSet<>();
    for (String l : head) {
      Matcher m = ZYGOTE.matcher(l);
      if (m.matches()) z.add(m.group(1));
    }
    for (String l : head) {
      Matcher m = CREATED.matcher(l);
      if (m.matches() && z.contains(m.group(1))) s.add(m.group(2));
    }
    return z.size() == 1 && s.size() == 1 ? s.iterator().next() : "";
  }

  /**
   * 该整个停掉的：一起来就崩、停不下来的常驻系统程序。每一条都要满足，少一条就还是只提示：
   * 标准布局的厂商系统（一加的不做），安卓版本是 {@link #APP_SDK}；日志从开机收起（中间丢过的，说不了它有没有好好跑过）；问到过桌面、输入法、哪些是用户装的；是系统自己带的、常驻的或者 uid 1000 的主进程；
   * 看不出是哪个组件，也没有碰过它；崩得够快、每回都活不长（{@link #FAST}）；不在 {@link RomTrial#whole} 挡着的里面；
   * 不是虚拟机的缺口、不是被别的程序连累的；隔一眼（十秒）再看，还在崩。
   */
  public static Map<Act, String> loopers(Log g, Boot b, Known k, RomAdapt a, Supplier<List<String>> head) {
    Map<Act, String> l = new LinkedHashMap<>();
    Map<String, Integer> was = new HashMap<>(g.wait);
    g.wait.clear();
    if (!k.asked || k.sdk != APP_SDK || !k.plan.startsWith("vmrom 1\nlayout standard\n") || g.starts.size() != 1) return l;
    String sys = server(head.get());
    if (sys.isEmpty()) return l;
    Set<String> procs = new LinkedHashSet<>();
    for (Event e : g.events) procs.add(e.proc);
    for (String p : procs) {
      String why = looper(g, b, k, a, p, sys);
      if (why == null) continue;
      int n = g.lives.get(p).crashes;
      Integer old = was.get(p);
      if (old == null) g.wait.put(p, n);
      else if (n > old) l.put(Act.app(p), why);
    }
    return l;
  }

  private static String looper(Log g, Boot b, Known k, RomAdapt a, String p, String sys) {
    Life x = g.lives.get(p);
    if (x == null || x.odd || x.longest > SHORT_MS || x.from >= 0 && g.last - x.from > SHORT_MS) return null;
    if (!RomTrial.whole(p, k.keep()) || k.own.contains(p) || RomTrial.core(p, k) || a.touched(p) || !a.free(Act.app(p))) return null;  // 带冒号的不是主进程，whole() 不认
    Crash best = null;
    for (Crash c : b.crashes) {
      if (!c.proc.equals(p)) continue;
      if (c.machine != null || c.system || !c.cls.isEmpty() || VICTIM.matcher(c.what + " " + c.say).find()) return null;
      if (best == null || c.n > best.n) best = c;
    }
    if (best == null) return null;
    Event last = null;
    for (Event e : g.events) if (e.proc.equals(p)) last = e;
    if (last == null || g.last - last.at > STORM_MS) return null;
    int n = 0;
    long most = 0;
    for (Event e : g.events) {
      if (!e.proc.equals(p) || last.at - e.at > FAST_MS || e.at > last.at) continue;
      // 头一回可能起在收日志以前；别的都要知道活了多久
      if (!e.what.equals(last.what) || !e.by.equals(sys) || !e.user.equals("0") || (e.flags & 1) == 0 || (e.flags & 8) == 0 && !x.uid.equals("1000")) return null;
      n++;
      most = Math.max(most, e.life);
    }
    return n < FAST ? null : "一分钟里崩了 " + n + " 回，每回起来不到 " + (most / 1000 + 1) + " 秒就崩，又马上被拉起来，停不下来：" + best.say;
  }

  /** 最近 {@link #STORM_MS} 里崩得最勤的，每秒到了 {@link #STORM} 回才有：「进程名 回数」，没有是 null */
  public static String storm(Log g) {
    Map<String, Integer> by = new LinkedHashMap<>();
    String top = null;
    for (Event e : g.events) {
      if (e.what.equals("没有响应") || e.at <= g.last - STORM_MS || e.at > g.last) continue;
      int n = by.merge(e.proc, 1, Integer::sum);
      if (top == null || n > by.get(top)) top = e.proc;
    }
    return top == null || by.get(top) * 1000.0 / STORM_MS < STORM ? null : top + " " + by.get(top);
  }

  public static long stormSec() {
    return STORM_MS / 1000;
  }

  /** 不能停它的原因，null = 可以停 */
  private static String no(Crash c, Known k) {
    if (c.machine != null) return "是虚拟机的缺口（" + c.machine + "），不是它的错";
    String pkg = RomTrial.base(c.proc);
    if (k.guide.contains(pkg)) return GUIDE;
    if (k.own.contains(pkg)) return "是你自己装的应用，没有动它";
    if (c.system || RomTrial.core(c.proc, k) || RomTrial.guarded(pkg, c.cls, k.keep())) return "系统离不开它，没有停";
    if (c.cls.isEmpty()) return "看不出是它的哪个组件，没有停";
    // 要找的程序死了、等超时了：该怪的是那一个，或者是虚拟机太慢，停它治不了
    if (VICTIM.matcher(c.what + " " + c.say).find()) return "是别的程序死了或者太慢，连累它的，没有停";
    Act a = Act.stop(c.pkg, c.cls);
    return !RomTrial.allowed(a) || RomTrial.guarded(c.pkg, c.cls, k.keep()) ? "系统离不开它，没有停" : RomTrial.already(k.plan, a) ? "已经停过，还在崩" : null;
  }

  /**
   * 反复崩、又没有停的：进程名 → 一句话。a 是 null = 不是厂商系统，App 只提示。
   * 等着停的（{@link #due}）不在里面，调之前先停
   */
  public static Map<String, String> hints(Log g, Boot b, Known k, RomAdapt a) {
    Map<String, String> l = new LinkedHashMap<>();
    Set<String> procs = new LinkedHashSet<>();
    for (Event e : g.events) procs.add(e.proc);
    for (String p : procs) {
      int n = loops(g, p);
      if (n < TIMES || g.wait.containsKey(p)) continue;
      RomAdapt.Item w = a == null ? null : a.find(Act.app(p));
      String still = null;
      if (w != null && w.state == RomAdapt.State.ON) {
        // 停好了，崩的那些回是停它以前的，不用说；别的照实说
        Long off = g.off.get(p);
        if (off == null && a.waits(w.act)) still = "想停它，还没停成，下次到桌面再试";
        else if (off != null && since(g, p, off + SETTLE_MS) >= TIMES) still = "停过它了，它还在崩";
        else continue;
      }
      String why = null;
      Crash best = null;
      for (Crash c : b.crashes) if (c.proc.equals(p) && (best == null || c.n > best.n)) best = c;
      if (k.guide.contains(RomTrial.base(p))) why = GUIDE;
      else if (a == null) why = "";
      else if (!k.asked) why = "没问到哪些是你自己装的，没有停";
      else if (best != null) why = no(best, k);
      else why = RomTrial.core(p, k) || RomTrial.guarded(RomTrial.base(p), "", k.keep()) ? "系统离不开它，没有停" : k.own.contains(RomTrial.base(p)) ? "是你自己装的应用，没有动它" : "看不出是它的哪个组件，没有停";
      if (why == null) {
        RomAdapt.Item i = a.find(Act.stop(best.pkg, best.cls));
        // 正停着的不用说；停过又放回的、用户要留着的，不再停
        if (i == null || i.state != RomAdapt.State.NO && i.state != RomAdapt.State.OFF) continue;
        why = i.state == RomAdapt.State.OFF ? "你放回去的，" + KNOWN : "停过它更糟，" + KNOWN;
      }
      if (w != null && w.state == RomAdapt.State.OFF) why = "你放回去的，" + KNOWN;
      else if (w != null && w.state == RomAdapt.State.NO)
        why = w.note.startsWith(REFUSED) ? REFUSED + "，它还在崩" : w.note.startsWith(UNSAVED) ? UNSAVED : w.note.startsWith(RomAdapt.NOT_NOW) ? "系统离不开它，没有停" : "停过它更糟，" + KNOWN;
      if (still != null) why = still;
      l.put(p, times(n) + (why.isEmpty() ? "" : "。" + why));
    }
    return l;
  }

  /**
   * 停了以后有没有变差，null = 没有。from = 什么时候停的；off = 停了谁（包名）；
   * next = 这次是停着它从头开的机：以前崩没崩过不知道，桌面、系统界面要崩两回才算
   */
  public static String worse(Log g, long from, Collection<String> off, Known k, boolean next) {
    return worse(g, from, off, new ArrayList<>(), k, next);
  }

  /** whole = 里面整个停掉的那几个包 */
  public static String worse(Log g, long from, Collection<String> off, Collection<String> whole, Known k, boolean next) {
    if (next ? g.starts.size() > 1 : g.starts.stream().anyMatch(t -> t > from)) return "整个系统又重来了一次";
    Set<String> old = new LinkedHashSet<>();
    Map<String, Integer> now = new LinkedHashMap<>();
    int same = 0;
    for (Event e : g.events) {
      String key = e.proc + "|" + e.what;
      boolean mine = off.contains(RomTrial.base(e.proc));
      if (e.at <= from || mine && !next && whole.contains(e.proc) && e.at <= g.off.getOrDefault(e.proc, from) + SETTLE_MS) old.add(key);
      else if (mine && old.contains(key)) same++;  // 停的那一下，正要起的那个可能再崩一回
      else if (!old.contains(key)) {
        int n = now.merge(key, 1, Integer::sum);
        if (RomTrial.core(e.proc, k) && n >= (next ? 2 : 1)) return e.proc + (e.what.equals("没有响应") ? " 没有响应" : " 崩了");
        if (!next && n >= 2) return e.proc + (e.what.equals("没有响应") ? " 老是没有响应" : " 开始反复崩");
      }
    }
    return same >= 2 ? "还是一样崩" : null;
  }
}
