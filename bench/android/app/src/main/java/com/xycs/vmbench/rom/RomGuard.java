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
 */
public final class RomGuard {
  private RomGuard() {}

  public static final int TIMES = 4;
  public static final long WINDOW_MS = 5 * 60_000L;
  /** 提示的结尾是这一句：停过它、又放回了，用户已经知道，不用再通知 */
  public static final String KNOWN = "没有再停";
  /** 崩的是占着桌面位置的开机引导：App 不替用户跳过，告诉他在哪点 */
  static final String GUIDE = "它是开机引导，占着桌面的位置，所以卡在引导里。要进桌面，在" + RomTrial.SKIP_AT + "点一下";
  /** 一次开机最多停几样：比这还多，多半是整台有别的毛病 */
  public static final int MOST = 3;
  /** 停了以后看多久 */
  public static final long WATCH_MS = 2 * 60_000L;

  /** 系统服务记的一次崩溃，或者没有响应 */
  static final class Event {
    /** 虚拟机的钟，毫秒。只拿来比先后和隔多久，月份按 31 天算 */
    final long at;
    final String proc, what;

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
  }

  private static final Pattern LINE = Pattern.compile("(?:\\d{4}-)?(\\d\\d)-(\\d\\d) (\\d\\d):(\\d\\d):(\\d\\d)\\.(\\d{3}) +\\d+ +\\d+ I (am_crash|am_anr|boot_progress_start) *: ?(.*)");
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
    if (m.group(7).equals("boot_progress_start")) {
      if (!g.starts.contains(t)) g.starts.add(t);
      return false;
    }
    // am_crash: [进程号,用户,进程名,标志,异常,那句话,…]；am_anr: [用户,进程号,进程名,标志,原因]
    String[] f = m.group(8).replaceFirst("^\\[", "").split(",", 7);
    if (f.length < 5 || !f[2].matches("[\\w.:]{1,150}")) return false;
    boolean anr = m.group(7).equals("am_anr");
    String what = anr ? "没有响应" : f[4] + (f.length > 5 ? "：" + f[5] : "");
    if (g.events.size() >= EVENTS) g.events.remove(0);
    g.events.add(new Event(t, f[2], what.replaceAll("0x[0-9a-fA-F]+|\\d+", "#")));
    return !anr;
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
      if (n < TIMES) continue;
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
      l.put(p, times(n) + (why.isEmpty() ? "" : "。" + why));
    }
    return l;
  }

  /**
   * 停了以后有没有变差，null = 没有。from = 什么时候停的；off = 停了谁（包名）；
   * next = 这次是停着它从头开的机：以前崩没崩过不知道，桌面、系统界面要崩两回才算
   */
  public static String worse(Log g, long from, Collection<String> off, Known k, boolean next) {
    if (next ? g.starts.size() > 1 : g.starts.stream().anyMatch(t -> t > from)) return "整个系统又重来了一次";
    Set<String> old = new LinkedHashSet<>();
    Map<String, Integer> now = new LinkedHashMap<>();
    int same = 0;
    for (Event e : g.events) {
      if (k.guide.contains(RomTrial.base(e.proc))) continue;  // 用户走到那一页才崩，和停了谁没关系
      String key = e.proc + "|" + e.what;
      boolean mine = off.contains(RomTrial.base(e.proc));
      if (e.at <= from) old.add(key);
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
