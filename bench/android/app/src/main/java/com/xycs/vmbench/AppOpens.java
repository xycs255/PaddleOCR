package com.xycs.vmbench;

import android.os.SystemClock;
import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 点开一个应用要多久。系统只记进程现起的（冷）、进程在但界面要新建的；从后台切回来、界面还在的，它不记，这里也就没有
 * （看过一份安卓 16 的 ActivityMetricsLogger：只把前两种写进事件日志）。应用里自己开一个新页面，它记得和后一种一模一样。
 * 内核的「cohost: launch」（补丁 0156）开机时就把 40 条用光，人点开的一条也没有；这里到了桌面以后再给它加几批，
 * 另外隔一阵读一次虚拟机的事件日志，拿到是哪个应用、进程是不是现起的、多少毫秒看到第一帧。只记，不改虚拟机里的任何东西。
 *
 * <p>上面一半是纯函数，{@link Digest} 是诊断摘要的「点开应用」一节；{@link Watch} 是引擎里到点去问的那一半。
 */
final class AppOpens {
  static final String PREF = "openLog", TITLE = "记下点开应用多久";
  /** last.log 里点开一次一行，前面这几个字 */
  static final String PREFIX = "点开应用：";
  /** 「自动脚本」的账里叫什么：别带 {@link #PREFIX}，摘要按那几个字认 */
  static final String BILL = "点开应用的账";
  /** 内核的一行，格式见补丁 0156 的 um_launch.c */
  static final String KERNEL = "cohost: launch ";

  private AppOpens() {}

  /** 点开一次 */
  static final class One {
    /** 虚拟机里的钟，时:分:秒 */
    String at = "";
    String pkg;
    /** 看到第一帧用了多少毫秒，从收到「打开」算起 */
    int ms;
    boolean cold;
    /** 冷的才有：起进程到它连上系统服务多少毫秒，-1 = 没看到；进程号，0 = 不知道 */
    int bind = -1, pid;

    String line() {
      return pkg + " cold=" + (cold ? 1 : 0) + " ms=" + ms + " bind=" + bind + " pid=" + pid + " at=" + at;
    }
  }

  private static final Pattern LINE = Pattern.compile("([\\w.]{1,200}) cold=([01]) ms=(\\d{1,7}) bind=(-1|\\d{1,7}) pid=(\\d{1,8}) at=([\\d:]{0,8})");

  static One read(String s) {
    Matcher m = LINE.matcher(s.trim());
    if (!m.matches()) return null;
    One o = new One();
    o.pkg = m.group(1);
    o.cold = m.group(2).equals("1");
    o.ms = Integer.parseInt(m.group(3));
    o.bind = Integer.parseInt(m.group(4));
    o.pid = Integer.parseInt(m.group(5));
    o.at = m.group(6);
    return o;
  }

  // ---- 事件日志 ----

  /** 12-28 03:42:46.633   742   784 I am_proc_start: [0,15425,10208,com.x,next-top-activity,{com.x/com.x.Main}]（安卓 16 的 QPR 后面还有一项） */
  private static final Pattern EVENT = Pattern.compile("(\\d\\d-\\d\\d (\\d\\d):(\\d\\d):(\\d\\d)\\.(\\d{3}))\\s+\\d+\\s+\\d+ I (am_proc_start|am_proc_bound|[aw]m_activity_launch_time): \\[(.*)\\]\\s*");
  private static final Pattern START = Pattern.compile("\\d+,(\\d{1,8}),\\d+,([^,]+),[a-z-]*activity,\\{([\\w.]+)/.*");
  private static final Pattern BOUND = Pattern.compile("\\d+,(\\d{1,8}),.*");
  private static final Pattern SHOWN = Pattern.compile("\\d+,\\d+,([\\w.]+)/[^,]*,(\\d{1,7})(?:,.*)?");
  private static final long DAY = 86_400_000L;
  /** 起进程可以比「打开」早这么多：系统会先把进程备着 */
  private static final int EARLY = 500;

  /**
   * 事件日志（-v threadtime）里点开了哪些。seen 是上几次已经认过的，这次认到的会加进去。
   * 一次打开由 wm_activity_launch_time 说（老系统是 am_ 开头）；这段时间里为了同一个应用的界面起过进程，就是冷的。没显示出来就走开的没有这一行，不算。
   */
  static List<One> parse(String log, Set<String> seen) {
    List<One> out = new ArrayList<>();
    List<long[]> starts = new ArrayList<>();  // {什么时候, 进程号, 连上用了多久}
    List<String> of = new ArrayList<>();
    for (String l : log.split("\n")) {
      Matcher m = EVENT.matcher(l);
      if (!m.matches()) continue;
      long t = ((Integer.parseInt(m.group(2)) * 60L + Integer.parseInt(m.group(3))) * 60 + Integer.parseInt(m.group(4))) * 1000 + Integer.parseInt(m.group(5));
      String kind = m.group(6), rest = m.group(7);
      if (kind.equals("am_proc_start")) {
        Matcher s = START.matcher(rest);
        if (!s.matches()) continue;
        starts.add(new long[] {t, Long.parseLong(s.group(1)), -1});
        of.add(s.group(3));
      } else if (kind.equals("am_proc_bound")) {
        Matcher b = BOUND.matcher(rest);
        if (!b.matches()) continue;
        long pid = Long.parseLong(b.group(1));
        for (int i = starts.size() - 1; i >= 0; i--) if (starts.get(i)[1] == pid) {
          if (starts.get(i)[2] < 0) starts.get(i)[2] = since(starts.get(i)[0], t);
          break;
        }
      } else {
        Matcher w = SHOWN.matcher(rest);
        if (!w.matches() || !seen.add(m.group(1) + rest)) continue;
        One o = new One();
        o.at = m.group(2) + ":" + m.group(3) + ":" + m.group(4);
        o.pkg = w.group(1);
        o.ms = Integer.parseInt(w.group(2));
        for (int i = starts.size() - 1; i >= 0 && !o.cold; i--) if (of.get(i).equals(o.pkg) && since(starts.get(i)[0], t) <= o.ms + EARLY) {
          o.cold = true;
          o.pid = (int) starts.get(i)[1];
          o.bind = (int) starts.get(i)[2];
        }
        out.add(o);
      }
    }
    return out;
  }

  /** 事件日志只写到日，过了半夜的也算得对 */
  private static long since(long a, long b) {
    return Math.floorMod(b - a, DAY);
  }

  // ---- 摘要 ----

  /** 诊断摘要的「点开应用」 */
  static final class Digest {
    /** 一共最多 12 行：说明一行、应用 10 行、没列的一行 */
    static final int SHOW = 10, MAX = 1800;
    private static final Pattern COST = Pattern.compile("cohost: launch \\d+ pid (\\d{1,8}) .*? waits \\d+/(\\d{1,8})ms;(?:.*; cpu (\\d{1,8})ms by )?.*");

    /** 同一个应用，中间没有开过别的，隔不到这么久又来一条、进程又不是现起的：当成应用里换了一页，不当成又打开一次 */
    static final int PAGE_SEC = 60;

    private static final class App {
      final List<Integer> cold = new ArrayList<>(), warm = new ArrayList<>(), page = new ArrayList<>();
      int bind = -1, pid;
    }

    private final Map<String, App> apps = new LinkedHashMap<>();
    /** 进程号 → {等核, 用了多少 CPU} 毫秒，内核记的头两秒 */
    private final Map<Integer, int[]> cost = new HashMap<>();

    /** 上一条是哪个应用、几点（秒），-1 = 不知道 */
    private String last;
    private int lastAt = -1;

    void newBoot() {
      last = null;
      apps.clear();
      cost.clear();
    }

    /** {@link #PREFIX} 后面的 */
    void add(String s) {
      One o = read(s);
      if (o == null) return;
      App a = apps.computeIfAbsent(o.pkg, k -> new App());
      int at = second(o.at);
      boolean page = o.pkg.equals(last) && at >= 0 && lastAt >= 0 && Math.floorMod(at - lastAt, 86_400) < PAGE_SEC;
      last = o.pkg;
      lastAt = at;
      (o.cold ? a.cold : page ? a.page : a.warm).add(o.ms);
      if (!o.cold) return;
      a.bind = o.bind;
      a.pid = o.pid;
    }

    private static int second(String at) {
      return at.matches("\\d\\d:\\d\\d:\\d\\d") ? Integer.parseInt(at.substring(0, 2)) * 3600 + Integer.parseInt(at.substring(3, 5)) * 60 + Integer.parseInt(at.substring(6)) : -1;
    }

    /** 从 {@link #KERNEL} 起的一行 */
    void kernel(String s) {
      Matcher m = COST.matcher(s);
      if (m.matches() && cost.size() < 1000) cost.put(Integer.parseInt(m.group(1)), new int[] {Integer.parseInt(m.group(2)), m.group(3) == null ? -1 : Integer.parseInt(m.group(3))});
    }

    private static int mid(List<Integer> l) {
      List<Integer> s = new ArrayList<>(l);
      Collections.sort(s);
      return s.get(s.size() / 2);
    }

    private static String times(String name, List<Integer> l) {
      int last = l.get(l.size() - 1);
      return name + " " + l.size() + " 次 " + last + (l.size() > 1 ? "（中位 " + mid(l) + "）" : "");
    }

    /** 冷启动过的在前，慢的在前 */
    List<String> lines() {
      List<String> l = new ArrayList<>();
      if (apps.isEmpty()) return l;
      List<Map.Entry<String, App>> es = new ArrayList<>(apps.entrySet());
      Collections.sort(es, (x, y) -> Integer.compare(rank(y.getValue()), rank(x.getValue())));
      l.add("从系统收到「打开」到画出第一帧的毫秒数，写的是最近一次。冷 = 进程是现起的，新建界面 = 进程在、界面要重新建，换页 = 隔不到一分钟在同一个应用里又开了一页，不算打开。从后台切回来的系统不记，这里没有。隔一阵才读一次，会漏");
      for (int i = 0; i < es.size() && i < SHOW; i++) {
        App a = es.get(i).getValue();
        StringBuilder b = new StringBuilder(LogDigest.cut(es.get(i).getKey(), 60)).append("：");
        if (!a.cold.isEmpty()) {
          b.append(times("冷", a.cold));
          if (a.bind >= 0) b.append("，起进程 ").append(a.bind);
          int[] c = cost.get(a.pid);
          if (c != null) b.append("，头两秒所有线程一共等核 ").append(c[0]).append(c[1] < 0 ? "" : "、用 CPU " + c[1]);
        }
        if (!a.warm.isEmpty()) b.append(a.cold.isEmpty() ? "" : "；").append(times("新建界面", a.warm));
        if (!a.page.isEmpty()) b.append(a.cold.isEmpty() && a.warm.isEmpty() ? "" : "；").append(times("换页", a.page));
        l.add(b.toString());
      }
      if (es.size() > SHOW) l.add("（还有 " + (es.size() - SHOW) + " 个应用没列）");
      return l;
    }

    private static int rank(App a) {
      if (!a.cold.isEmpty()) return a.cold.get(a.cold.size() - 1);
      return a.warm.isEmpty() ? a.page.get(a.page.size() - 1) - 20_000_000 : a.warm.get(a.warm.size() - 1) - 10_000_000;
    }
  }

  // ---- 到点去问 ----

  /**
   * 到了桌面、我们自己的诊断也做完以后，给内核加一批「cohost: launch」，再隔一阵读一次事件日志。手没碰过画面就不做，
   * 滑动、点击都停了 {@link #QUIET} 才做：读的时候虚拟机要干几十毫秒的活，不能算进卡顿里。
   */
  static final class Watch {
    static final long AFTER_MS = 20_000, TICK_MS = 5_000, QUIET = 5_000;
    /** 一次开机最多读这么多次事件日志，间隔越来越长（30 秒、60 秒……），一共管得到二十来分钟 */
    static final int ASKS = 10;
    private static final long GAP_MS = 30_000;
    /** 内核一批 40 条，再加四批为止 */
    static final int BATCH = 40, BATCHES = 4;
    static final String KNOB = "/sys/module/launch_stat/parameters/cohost_launches";
    /** 单测里换成假的 */
    static volatile String knob = KNOB;
    /** 上次读到哪，再往回看这么多：点开到一半时读的，下一次要能看到它的进程是什么时候起的 */
    private static final long BACK_MS = 15_000;

    private final VmEngine e;
    /** 第几次开机：以前排着的不算 */
    private int turn;
    private int asks, batches, got;
    /** 这一批是虚拟机开了多少秒时加的：开机时记的那些，内核过一分钟才打出来，不能算进来 */
    private double armed;
    private long askedAt, armedAt;
    private boolean kernel, busy;
    private String from;
    private final Set<String> seen = new HashSet<>();

    Watch(VmEngine e) {
      this.e = e;
    }

    /** 又开机了，或者停了 */
    synchronized void boot() {
      turn++;
      asks = batches = got = 0;
      armedAt = askedAt = 0;
      busy = false;
      from = null;
      seen.clear();
    }

    /** 到桌面了。late = 我们自己的诊断推后多少；co = 同址模式，内核那边才记得到 */
    synchronized void booted(long late, boolean co) {
      kernel = co;
      int t = turn;
      e.ui.postDelayed(() -> tick(t), late + AFTER_MS);
    }

    /** 内核日志的一行 */
    void line(String l) {
      if (!l.startsWith(KERNEL)) return;
      Matcher m = AT.matcher(l);
      if (!m.find()) return;
      synchronized (this) {
        if (batches > 0 && Double.parseDouble(m.group(1)) >= armed) got++;
      }
    }

    private static final Pattern AT = Pattern.compile(" at (\\d{1,9}\\.\\d{3})s: ");

    private void tick(int t) {
      long now = SystemClock.elapsedRealtime(), quiet = SlideWatch.quiet(now);
      boolean arm, ask;
      synchronized (this) {
        if (t != turn) return;
        boolean idle = !busy && quiet >= QUIET, touched = quiet != Long.MAX_VALUE;
        // 头一批不等人碰：等到那时，第一个点开的就已经漏了
        arm = idle && kernel && batches < BATCHES && (batches == 0 || got >= BATCH * batches && touched && now - quiet > armedAt);
        ask = idle && asks < ASKS && touched && now - quiet > askedAt && now - askedAt >= GAP_MS * asks;
        if ((arm || ask) && (e.memBusy() != null || e.slideTest.comparingNow())) arm = ask = false;  // 正在测试、装东西、来回比：过一会儿再说
        busy |= arm || ask;
        if (asks >= ASKS && (!kernel || batches >= BATCHES)) return;
      }
      if (arm || ask) {
        final boolean a = arm, b = ask;
        new Thread(() -> look(t, a, b), "app-opens").start();
      }
      e.ui.postDelayed(() -> tick(t), TICK_MS);
    }

    private static String events(String from) {
      return "date '+now=%m-%d %H:%M:%S'\nlogcat -b events -d -v threadtime " + (from == null ? "" : "-T '" + from + "' ")
          + "am_proc_start:I am_proc_bound:I wm_activity_launch_time:I am_activity_launch_time:I '*:S' 2>/dev/null | tail -n 2000\n";
    }

    private void look(int t, boolean arm, boolean ask) {
      String f, out = "";
      synchronized (this) {
        f = from;
      }
      try {
        out = e.auto(BILL, (arm ? "[ -w " + knob + " ] && read u x </proc/uptime && echo " + BATCH + " >" + knob + " && echo \"armed=$u $(cat " + knob + ")\"\n" : "") + (ask ? events(f) : "") + "exit 0", 20_000, true).outText();
      } catch (IOException x) {
        // 这次没问到，下次再问；内核那边只试一次
      }
      List<One> l = new ArrayList<>();
      String say = null;
      synchronized (this) {
        if (t != turn) return;
        busy = false;
        long now = SystemClock.elapsedRealtime();
        if (arm) {
          Matcher m = ARMED.matcher(out);
          armedAt = now;
          if (m.find()) {
            armed = batches == 0 ? Double.parseDouble(m.group(1)) : armed;
            batches++;
          } else {
            kernel = false;
            say = TITLE + "：内核那边加不了，「cohost: launch」只有开机时的那些";
          }
        }
        if (ask) {
          askedAt = now;
          asks++;
          l = parse(out, seen);
          Matcher m = NOW.matcher(out);
          if (m.find()) from = back(m.group(1));
        }
      }
      if (say != null) e.logOnly(say);
      for (One o : l) e.logOnly(PREFIX + o.line());
    }

    private static final Pattern ARMED = Pattern.compile("(?m)^armed=(\\d+(?:\\.\\d+)?) " + BATCH + "$"), NOW = Pattern.compile("(?m)^now=(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d)$");

    /** 往回 {@link #BACK_MS}，写成 logcat -T 认的样子 */
    static String back(String now) {
      SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT);
      f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));  // 只做加减，和真的时区无关，也没有夏令时那一小时
      try {
        return f.format(new Date(f.parse("2024-" + now + ".000").getTime() - BACK_MS)).substring(5);
      } catch (ParseException e) {
        return null;
      }
    }
  }
}
