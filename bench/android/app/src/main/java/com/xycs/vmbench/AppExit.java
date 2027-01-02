package com.xycs.vmbench;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 开着虚拟机的那个 App 进程是怎么没的：虚拟机起来时记下自己的 pid（{@link Run}），下次打开 App 拿它去问系统（安卓 11 起有退出记录）。
 *
 * <p>为什么要有：App 没了虚拟机也跟着没了，日志停在半截，看不出是被划掉、内存不够还是崩溃；以前一律怪到 GPU 直通和同址加速头上。
 * 只说记录里有的：分不清的就写分不清，原始的值照抄在后面。
 *
 * <p>存在这台的 logs/app-exit.json，给诊断摘要用；下一次开机还留着（摘要里说明是上一次），再下一次才扔。
 */
final class AppExit {
  static final String TITLE = "App 退出", FILE = "app-exit.json", PREF = "appRun";
  /** 记录的时间和开机的时间都是手机的钟，中途可能校过时 */
  private static final long SLACK_MS = 60_000;
  static final int RECENT = 8, TRACE_LINES = 12;
  private static final int LINE = 200;

  enum Kind {
    /** 用户，或者用户按的清理：划掉、强行停止、改了权限 */
    USER,
    /** 手机自己清理后台、嫌它在后台用得多 */
    CLEANER,
    /** 装新版本 */
    UPDATE,
    MEMORY, CRASH, NATIVE, ANR, SELF, REBOOT, UNKNOWN;

    /** 是用户、手机的清理或者装新版本：和虚拟机怎么开的没有关系。还没开到桌面的看 {@link AppExit#innocentBoot} */
    boolean innocent() {
      return this == USER || this == CLEANER || this == UPDATE;
    }
  }

  // ---------------------------------------------------------------- 开着虚拟机的是谁

  /** 开着虚拟机的那个进程，存在设置里；虚拟机停了就删，所以打开 App 时还在 = 上次开着虚拟机时 App 没了 */
  static final class Run {
    final String vm;
    final int pid;
    /** 虚拟机起来的时刻（手机的钟） */
    final long start;
    /** 手机这是第几次开机；读不到是 -1 */
    final int boots;
    /** 已经点了关机或者强制停止，还没停完：这时候 App 没了不能说成「没关机」 */
    final boolean stopping;
    /** 那次开机的 App 版本：App 没了以后可能装了新的，看崩溃位置要用那时的包 */
    final String app;

    Run(String vm, int pid, long start, int boots, boolean stopping, String app) {
      this.vm = vm;
      this.pid = pid;
      this.start = start;
      this.boots = boots;
      this.stopping = stopping;
      this.app = app;
    }

    static Run now(Context c, String vm, boolean stopping) {
      return new Run(vm, android.os.Process.myPid(), System.currentTimeMillis(), boots(c), stopping, version(c));
    }

    Run stop() {
      return new Run(vm, pid, start, boots, true, app);
    }

    String toText() {
      return vm + " " + pid + " " + start + " " + boots + (stopping ? " stopping " : " running ") + app;
    }

    static Run parse(String s) {
      String[] p = s == null ? new String[0] : s.split(" ");
      try {
        return p.length != 6 ? null : new Run(p[0], Integer.parseInt(p[1]), Long.parseLong(p[2]), Integer.parseInt(p[3]), p[4].equals("stopping"), p[5]);
      } catch (NumberFormatException e) {
        return null;
      }
    }
  }

  private static String version(Context c) {
    try {
      return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName.replace(' ', '_');
    } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
      return "?";
    }
  }

  private static int boots(Context c) {
    return Settings.Global.getInt(c.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
  }

  // ---------------------------------------------------------------- App 自己重开

  /** 换图形方式、分辨率要重开 App：{@link RelaunchActivity} 会结束主进程，系统记下来的是信号 9。先记下「pid 时刻」，好认出来 */
  private static final String RELAUNCH = "appRelaunch";
  private static final int RELAUNCHES = 16;
  private static final long RELAUNCH_MS = 30_000;

  /** 马上要重开了。进程就要没了，所以用 commit */
  static void relaunching(SharedPreferences sp) {
    StringBuilder b = new StringBuilder(android.os.Process.myPid() + " " + System.currentTimeMillis());
    String[] old = sp.getString(RELAUNCH, "").split(";");
    for (int i = 0; i < old.length && i < RELAUNCHES - 1; i++) if (!old[i].isEmpty()) b.append(';').append(old[i]);
    sp.edit().putString(RELAUNCH, b.toString()).commit();
  }

  /** 这条记录是不是 App 自己重开留下的 */
  static boolean relaunched(SharedPreferences sp, Raw r) {
    if (r.reason != ApplicationExitInfo.REASON_SIGNALED || r.status != 9) return false;
    for (String s : sp.getString(RELAUNCH, "").split(";")) {
      String[] p = s.split(" ");
      if (p.length != 2 || num(p[0]) != r.pid) continue;
      long d = r.at - num(p[1]);
      if (d >= 0 && d < RELAUNCH_MS) return true;
    }
    return false;
  }

  // ---------------------------------------------------------------- 系统的一条记录

  /** 系统记下的原始的值 */
  static final class Raw {
    int pid, reason = -1, sub, status, importance;
    long at, pss, rss;
    String process = "", reasonName = "", subName = "", desc = "";

    /** 照抄，一行 */
    String text() {
      return "reason=" + reason + named(reasonName) + " subreason=" + sub + named(subName) + " status=" + status + " importance=" + importance
          + " pss=" + pss / 1024 + "MB rss=" + rss / 1024 + "MB pid=" + pid + " 说明=" + (desc.isEmpty() ? "（空）" : desc);
    }

    private static String named(String s) {
      return s.isEmpty() ? "" : "（" + s + "）";
    }
  }

  private static final Pattern REASON = Pattern.compile(" reason=\\d+ \\(([^)]*)\\)"), SUB = Pattern.compile(" subreason=(\\d+)(?: \\(([^)]*)\\))?");

  @android.annotation.TargetApi(30)
  private static Raw raw(ApplicationExitInfo i) {
    Raw r = new Raw();
    r.pid = i.getPid();
    r.reason = i.getReason();
    r.status = i.getStatus();
    r.importance = i.getImportance();
    r.at = i.getTimestamp();
    r.pss = i.getPss();
    r.rss = i.getRss();
    r.process = str(i.getProcessName());
    r.desc = tidy(str(i.getDescription()), 160);
    // 细分的原因没有公开的读法，但 toString 里有
    String all = String.valueOf(i);
    Matcher m = REASON.matcher(all);
    if (m.find()) r.reasonName = m.group(1);
    m = SUB.matcher(all);
    if (m.find()) {
      r.sub = (int) num(m.group(1));
      r.subName = m.group(2) == null || r.sub == 0 ? "" : m.group(2);
    }
    return r;
  }

  // ---------------------------------------------------------------- 说成一句话

  /** 细分原因的编号（ApplicationExitInfo 里隐藏的 SUBREASON_*，照 AOSP；名字以 toString 的为准，这里只用编号） */
  private static final int TOO_MANY_CACHED = 2, TOO_MANY_EMPTY = 3, TRIM_EMPTY = 4, LARGE_CACHED = 5, MEMORY_PRESSURE = 6, EXCESSIVE_CPU = 7,
      IMPERCEPTIBLE = 15, REMOVE_LRU = 16, IDLE_STANDBY = 18, FORCE_STOP = 21, REMOVE_TASK = 22, STOP_APP = 23, KILL_BACKGROUND = 24, PACKAGE_UPDATE = 25, OOM_KILL = 30;

  /** 一加自己的清理杀的：REASON_OTHER，细分 2040，说明是「[UNKNOWN] o-kill(40)」（2026-12-25 主力机，安卓 16）。括号里的数没有公开的说明 */
  private static final Pattern O_KILL = Pattern.compile("\\bo-kill\\((\\d+)\\)");

  /** o-kill 后面的数；不是它就是 null */
  static String okill(Raw r) {
    Matcher m = O_KILL.matcher(r.desc);
    return r.reason == ApplicationExitInfo.REASON_OTHER && m.find() ? m.group(1) : null;
  }

  static Kind kind(Raw r) {
    boolean update = r.sub == PACKAGE_UPDATE || r.desc.contains("installPackage") || r.desc.contains("update pkg");
    switch (r.reason) {
      case ApplicationExitInfo.REASON_EXIT_SELF: return Kind.SELF;
      case ApplicationExitInfo.REASON_LOW_MEMORY: return Kind.MEMORY;
      case ApplicationExitInfo.REASON_CRASH: return Kind.CRASH;
      case ApplicationExitInfo.REASON_CRASH_NATIVE: return Kind.NATIVE;
      case ApplicationExitInfo.REASON_ANR: return Kind.ANR;
      case ApplicationExitInfo.REASON_PERMISSION_CHANGE:
      case ApplicationExitInfo.REASON_USER_STOPPED:
      case 15:  // REASON_PACKAGE_STATE_CHANGE（安卓 14）：App 或它的一部分被停用
        return Kind.USER;
      case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
      case 14:  // REASON_FREEZER（安卓 14）：在后台被冻住时出的事
        return Kind.CLEANER;
      case 16: return Kind.UPDATE;  // REASON_PACKAGE_UPDATED（安卓 14）
      case ApplicationExitInfo.REASON_USER_REQUESTED: return update ? Kind.UPDATE : Kind.USER;
      case ApplicationExitInfo.REASON_OTHER:
        if (update) return Kind.UPDATE;
        if (okill(r) != null) return Kind.CLEANER;
        switch (r.sub) {
          case FORCE_STOP: case REMOVE_TASK: case STOP_APP: return Kind.USER;
          case MEMORY_PRESSURE: case OOM_KILL: return Kind.MEMORY;
          case TOO_MANY_CACHED: case TOO_MANY_EMPTY: case TRIM_EMPTY: case LARGE_CACHED: case EXCESSIVE_CPU: case IMPERCEPTIBLE: case REMOVE_LRU:
          case IDLE_STANDBY: case KILL_BACKGROUND: return Kind.CLEANER;
          default: return Kind.UNKNOWN;
        }
      default: return Kind.UNKNOWN;
    }
  }

  /**
   * 一句话。会写进提示和 last.log：不能出现摘要当成崩溃的字样，所以信号只写编号。
   * lmk = 这台手机会不会把「内存不够」单独标出来（不会的话只看得到信号 9）
   */
  static String words(Kind k, Raw r, boolean lmk) {
    switch (k) {
      case USER:
        if (r.reason == ApplicationExitInfo.REASON_PERMISSION_CHANGE) return "App 的权限被改了，系统因此把它关了";
        if (r.reason == ApplicationExitInfo.REASON_USER_STOPPED) return "手机切换或停用了用户，App 跟着被关了";
        if (r.reason == 15) return "App 在系统里被停用过，系统因此把它关了";
        if (r.sub == REMOVE_TASK || r.sub == 0 && r.desc.contains("remove task")) return "App 被从最近任务里划掉了（点「全部清除」也是这样）";
        // 不少手机划掉、一键清除时走的也是强行停止，别说成只有设置里点的那种
        if (r.sub == FORCE_STOP || r.sub == 0 && r.desc.startsWith("stop "))
          return "App 被强行停止了（从最近任务划掉、一键清除、在系统设置里点、手机自己清理，都可能记成这样，分不出是哪个）";
        return "App 被用户或手机的清理功能关掉了（记录里分不出是哪个）";
      case CLEANER:
        if (r.reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE || r.sub == EXCESSIVE_CPU) return "系统嫌 App 在后台用得太多，把它关了";
        if (r.sub == KILL_BACKGROUND) return "App 在后台被清理掉了（手机的清理功能，或者别的 App 要求的）";
        if (MemCap.tooBig(r)) return "手机自带的清理嫌 App 占的内存太多，把它关了（o-kill " + okill(r) + "）";
        if (okill(r) != null) return "手机自带的清理把 App 关了（记的是 o-kill " + okill(r) + "，这个数是什么意思没有公开的说明）";
        if (r.reason == 14) return "App 在后台被冻结，后来被系统关掉了";
        return "App 在后台被系统清理掉了";
      case UPDATE: return "App 装了新版本，原来的进程被系统关掉了";
      case MEMORY: return "手机内存不够，系统把 App 关了";
      case CRASH: return "App 自己出错闪退了";
      case NATIVE: return "App 的原生代码崩溃了" + (r.status > 0 ? "（信号 " + r.status + "）" : "");
      case ANR: return "App 太久没有反应，被关掉了";
      case SELF: return "App 自己退出了（退出码 " + r.status + "）";
      default:
        if (r.reason == ApplicationExitInfo.REASON_SIGNALED)
          return "App 被信号 " + r.status + " 直接结束了，记录里没写是谁做的" + (r.status == 9 && !lmk ? "（这台手机不单独标出内存不够，也可能是它）" : "");
        String d = cut(r.desc, 60);
        return "App 被系统关掉了，" + (d.isEmpty() || LogDigest.isCrash(d) ? "看不出原因" : "写的原因是「" + d + "」");
    }
  }

  /** 当时在不在前台 */
  private static String where(int importance) {
    return importance <= 0 ? "" : importance == 100 ? "当时在前台" : importance == 125 ? "当时在后台，前台服务还在"
        : importance < 300 ? "当时还看得见（重要性 " + importance + "）" : "当时在后台，系统没把它当成有前台服务（重要性 " + importance + "）";
  }

  // ---------------------------------------------------------------- 结果

  final Kind kind;
  final String words;
  final Run run;
  /** 没找到记录是 null */
  final Raw raw;
  /** 崩在哪儿的几行；没有是空的 */
  final List<String> trace;
  /** 已经是上一次开机的事了 */
  final boolean old;

  AppExit(Kind kind, String words, Run run, Raw raw, List<String> trace, boolean old) {
    this.kind = kind;
    this.words = words;
    this.run = run;
    this.raw = raw;
    this.trace = trace;
    this.old = old;
  }

  AppExit with(List<String> trace, boolean old) {
    return new AppExit(kind, words, run, raw, trace, old);
  }

  /**
   * 还没开到桌面就没了，能不能说和怎么开的没有关系。o-kill 没写原因，可能就是这样开吃光了内存：不能，下次照样换稳妥的开法。
   * 写明是占得太多的（{@link MemCap#tooBig}）不用换：下次自己少给内存，换掉加速反而更占
   */
  boolean innocentBoot() {
    return kind.innocent() && (!okill() || MemCap.tooBig(raw));
  }

  /** 手机厂商自己的清理关的（{@link #O_KILL}） */
  boolean okill() {
    return raw != null && okill(raw) != null;
  }

  /** 虚拟机起来以后多久没的，毫秒；不知道是 -1 */
  long ms() {
    return raw == null ? -1 : Math.max(0, raw.at - run.start);
  }

  /** 问系统。不抛异常：问不到就是「没有记录」 */
  static AppExit find(Context c, Run run) {
    String none = "系统没有留下 App 退出的记录";
    if (Build.VERSION.SDK_INT < 30) none = "这个安卓版本不提供 App 退出的记录";
    else {
      Raw best = null;
      try {
        for (Raw r : records(c, run.pid))
          if (r.pid == run.pid && r.process.equals(c.getPackageName()) && r.at >= run.start - SLACK_MS && (best == null || r.at < best.at)) best = r;
      } catch (RuntimeException e) {
        none = "读不到系统的退出记录（" + e.getClass().getSimpleName() + "）";
      }
      if (best != null) {
        Kind k = kind(best);
        return new AppExit(k, words(k, best, ActivityManager.isLowMemoryKillReportSupported()), run, best, new ArrayList<>(), false);
      }
    }
    if (rebooted(c, run)) return new AppExit(Kind.REBOOT, "手机在那之后重启过，" + none, run, null, new ArrayList<>(), false);
    return new AppExit(Kind.UNKNOWN, none, run, null, new ArrayList<>(), false);
  }

  /** 手机是在那之后才开的机。次数读不到再看时间 */
  private static boolean rebooted(Context c, Run run) {
    int n = boots(c);
    return n >= 0 && run.boots >= 0 ? n != run.boots : System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() > run.start;
  }

  /** pid 0 = 全部；新的在前 */
  @android.annotation.TargetApi(30)
  private static List<Raw> records(Context c, int pid) {
    List<Raw> out = new ArrayList<>();
    for (ApplicationExitInfo i : c.getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(null, pid, 0)) out.add(raw(i));
    return out;
  }

  /** 一加（ColorOS）把同一个 App 自己发的信号 9 写成 exit_self_进程号_用户号：换图形方式、分辨率时重开就是这样，没有我们自己记号的老版本也认得出来 */
  static boolean bySelf(Raw r, int uid) {
    return r.reason == ApplicationExitInfo.REASON_SIGNALED && r.status == 9 && r.desc.matches("exit_self_\\d+_" + uid);
  }

  /** 主进程最近几次是怎么没的，一次一行：不管开没开着虚拟机，也不管是哪个版本的 App（系统替每个 App 记着十几条）。App 自己重开的不列，免得把真出事的挤掉 */
  static List<String> recent(Context c, SharedPreferences sp) {
    List<String> out = new ArrayList<>();
    if (Build.VERSION.SDK_INT < 30) return out;
    try {
      boolean lmk = ActivityManager.isLowMemoryKillReportSupported();
      int own = 0;
      List<Raw> all = records(c, 0);
      for (Raw r : all) {
        if (!r.process.equals(c.getPackageName())) continue;
        if (relaunched(sp, r) || bySelf(r, android.os.Process.myUid())) {
          own++;
          continue;
        }
        if (out.size() == RECENT) continue;
        String w = words(kind(r), r, lmk);
        out.add(stamp(r.at) + " " + w + "；" + r.reason + "/" + r.sub + "/" + r.status + "，重要性 " + r.importance + (w.contains("「") && w.contains(cut(r.desc, 60)) || r.desc.isEmpty() ? "" : "，" + cut(r.desc, 70)));
      }
      // 系统只记十几条，辅助进程的也占位置：说清楚最早到哪儿，才知道要找的那次是不是已经被顶掉了
      if (!all.isEmpty()) {
        long first = Long.MAX_VALUE;
        for (Raw r : all) first = Math.min(first, r.at);
        out.add("（系统一共记着 " + all.size() + " 条，最早 " + stamp(first) + (own > 0 ? "；其中 " + own + " 条是 App 自己重开，没列" : "") + "）");
      }
    } catch (RuntimeException ignored) {
      // 只是多几行参考
    }
    return out;
  }

  // ---------------------------------------------------------------- 崩在哪儿

  /** 系统给了现场就取几行：原生崩溃是 protobuf 的墓碑（安卓 12 起），没反应的是文字。要读几百 KB，别在界面线程调 */
  static List<String> trace(Context c, AppExit x) {
    if (Build.VERSION.SDK_INT < 30 || x.raw == null || x.kind != Kind.NATIVE && x.kind != Kind.ANR) return new ArrayList<>();
    try {
      for (ApplicationExitInfo i : c.getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(null, x.raw.pid, 0)) {
        if (i.getPid() != x.raw.pid || i.getTimestamp() != x.raw.at) continue;
        try (InputStream in = i.getTraceInputStream()) {
          if (in == null) break;
          byte[] b = read(in, 8 << 20);
          return x.kind == Kind.ANR ? anr(new String(b, StandardCharsets.UTF_8)) : tombstone(b);
        }
      }
    } catch (IOException | RuntimeException | OutOfMemoryError e) {
      // 没有就算了，原因已经知道
    }
    return new ArrayList<>();
  }

  /** Java 闪退系统不给调用栈：用 App 自己记的（{@link CrashLog}，界面弹一次就删，所以要赶在前面看） */
  static List<String> javaTrace(File crash, Run run) {
    List<String> out = new ArrayList<>();
    if (!crash.isFile() || crash.lastModified() < run.start - SLACK_MS) return out;
    try (InputStream in = new java.io.FileInputStream(crash)) {
      String s = new String(read(in, 64 << 10), StandardCharsets.UTF_8);
      int at = s.indexOf("\n\n");
      for (String l : (at < 0 ? s : s.substring(at + 2)).split("\n")) if (!l.trim().isEmpty() && out.size() < TRACE_LINES) out.add(l.trim().startsWith("at ") ? code(l) : tidy(l, LINE));
    } catch (IOException e) {
      out.clear();
    }
    return out;
  }

  /** 主线程的调用栈 */
  static List<String> anr(String s) {
    List<String> out = new ArrayList<>();
    int at = s.indexOf("\"main\" ");
    if (at < 0) return out;
    for (String l : s.substring(at).split("\n")) {
      if (l.trim().isEmpty() || out.size() == TRACE_LINES) break;
      if (!l.startsWith("  | ")) out.add(code(l));  // 调度、栈地址那几行不要
    }
    return out;
  }

  /** 墓碑（debuggerd 的 tombstone.proto）里只取信号、中止说明、崩溃线程的前几帧；别的线程、寄存器、内存、日志都不要 */
  static List<String> tombstone(byte[] b) {
    List<String> out = new ArrayList<>();
    long tid = 0;
    String abort = "";
    List<Proto> threads = new ArrayList<>();
    Proto p = new Proto(b, 0, b.length);
    while (p.next()) {
      if (p.field == 6) tid = p.value;
      else if (p.field == 10 && p.sub != null) {
        Proto g = p.sub;
        String name = "?", code = "";
        long no = 0, addr = 0;
        boolean has = false;
        while (g.next()) {
          if (g.field == 1) no = g.value;
          else if (g.field == 2) name = g.text();
          else if (g.field == 4) code = g.text();
          else if (g.field == 8) has = g.value != 0;
          else if (g.field == 9) addr = g.value;
        }
        out.add(tidy("信号 " + no + " " + name + " " + code + (has ? "，地址 0x" + Long.toHexString(addr) : ""), LINE));
      } else if (p.field == 14) abort = p.text();
      else if (p.field == 16 && p.sub != null) threads.add(p.sub);
    }
    if (!abort.isEmpty()) out.add("中止说明：" + tidy(abort, LINE));
    for (Proto e : threads) {  // map<uint32, Thread>：1 是线程号，2 是线程
      long id = 0;
      Proto t = null;
      while (e.next()) {
        if (e.field == 1) id = e.value;
        else if (e.field == 2) t = e.sub;
      }
      if (id != tid || t == null) continue;
      String name = "?";
      List<String> fs = new ArrayList<>();
      while (t.next()) {
        if (t.field == 2) name = t.text();
        else if (t.field == 4 && t.sub != null && fs.size() < TRACE_LINES - 3) fs.add(frame(fs.size(), t.sub));
      }
      out.add("线程 " + tidy(name, 40));
      out.addAll(fs);
      break;
    }
    return out;
  }

  private static String frame(int n, Proto f) {
    long pc = 0, off = 0;
    String fn = "", file = "?";
    while (f.next()) {
      if (f.field == 1) pc = f.value;
      else if (f.field == 4) fn = f.text();
      else if (f.field == 5) off = f.value;
      else if (f.field == 6) file = f.text();
    }
    file = file.substring(file.lastIndexOf('/') + 1);  // 安装目录里有随机串，只留库名
    return cut(String.format(Locale.ROOT, "#%02d pc %x  %s", n, pc, file) + (fn.isEmpty() ? "" : "（" + fn + "+" + off + "）"), LINE);
  }

  /** 够用的 protobuf 读法：一个一个字段往下走；看不懂、被截断都当成到头了 */
  private static final class Proto {
    private final byte[] b;
    private final int end;
    private int at, from, to;
    private boolean bad;
    int field;
    long value;
    /** 带长度的字段（字符串、消息）；别的是 null */
    Proto sub;

    Proto(byte[] b, int at, int end) {
      this.b = b;
      this.at = at;
      this.end = end;
    }

    private long varint() {
      long v = 0;
      for (int s = 0; s < 64; s += 7) {
        if (at >= end) break;
        byte x = b[at++];
        v |= (long) (x & 0x7f) << s;
        if (x >= 0) return v;
      }
      bad = true;
      return 0;
    }

    boolean next() {
      if (bad || at >= end) return false;
      long tag = varint();
      field = (int) (tag >>> 3);
      value = 0;
      sub = null;
      switch ((int) tag & 7) {
        case 0: value = varint(); break;
        case 1: at += 8; break;
        case 5: at += 4; break;
        case 2:
          long n = varint();
          if (bad || n < 0 || n > end - at) return false;
          from = at;
          to = at += (int) n;
          sub = new Proto(b, from, to);
          break;
        default: return false;
      }
      return !bad && field > 0 && at <= end;
    }

    String text() {
      return sub == null ? "" : new String(b, from, to - from, StandardCharsets.UTF_8);
    }
  }

  private static byte[] read(InputStream in, int max) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[16384];
    int n;
    while (o.size() < max && (n = in.read(b, 0, Math.min(b.length, max - o.size()))) > 0) o.write(b, 0, n);
    return o.toByteArray();
  }

  // ---------------------------------------------------------------- 存、读、摘要

  void save(File f) throws IOException {
    try {
      JSONObject j = new JSONObject().put("kind", kind.name()).put("words", words).put("run", run.toText()).put("trace", new JSONArray(trace)).put("old", old);
      if (raw != null) {
        j.put("raw", new JSONObject().put("pid", raw.pid).put("reason", raw.reason).put("sub", raw.sub).put("status", raw.status).put("importance", raw.importance)
            .put("at", raw.at).put("pss", raw.pss).put("rss", raw.rss).put("process", raw.process).put("reasonName", raw.reasonName).put("subName", raw.subName).put("desc", raw.desc));
      }
      SparseFiles.writeAtomic(f, j.toString().getBytes(StandardCharsets.UTF_8));
    } catch (JSONException e) {
      throw new IOException(e);
    }
  }

  /** 没有、读不出来都是 null */
  static AppExit load(File f) {
    if (!f.isFile()) return null;
    try {
      JSONObject j = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
      Raw r = null;
      JSONObject o = j.optJSONObject("raw");
      if (o != null) {
        r = new Raw();
        r.pid = o.getInt("pid");
        r.reason = o.getInt("reason");
        r.sub = o.getInt("sub");
        r.status = o.getInt("status");
        r.importance = o.getInt("importance");
        r.at = o.getLong("at");
        r.pss = o.getLong("pss");
        r.rss = o.getLong("rss");
        r.process = o.getString("process");
        r.reasonName = o.getString("reasonName");
        r.subName = o.getString("subName");
        r.desc = o.getString("desc");
      }
      List<String> t = new ArrayList<>();
      JSONArray a = j.getJSONArray("trace");
      for (int i = 0; i < a.length(); i++) t.add(a.getString(i));
      Run run = Run.parse(j.getString("run"));
      return run == null ? null : new AppExit(Kind.valueOf(j.getString("kind")), j.getString("words"), run, r, t, j.getBoolean("old"));
    } catch (IOException | JSONException | RuntimeException e) {
      return null;
    }
  }

  /** 又开了一次机：这份成了「上一次」的；本来就是上一次的，扔掉 */
  static void age(File f) {
    AppExit x = load(f);
    if (x == null || x.old) f.delete();
    else try {
      x.with(x.trace, true).save(f);
    } catch (IOException e) {
      f.delete();  // 别让它冒充这一次的
    }
  }

  private String when() {
    return run.stopping ? "正在关机时 App 没了" : "没关机 App 就没了";
  }

  /** 给摘要第一行：App 没了，为什么 */
  String headline() {
    return when() + "，虚拟机跟着停了：" + words;
  }

  /** 摘要里的一节；x 是 null = 这台没有，只列系统记着的最近几次。都没有就是空串 */
  static String section(AppExit x, List<String> recent) {
    if (x == null && recent.isEmpty()) return "";
    StringBuilder b = new StringBuilder("==" + TITLE + "==\n");
    if (x != null) {
      b.append(x.old ? "上一次开机（不是这次）" : "这次开机").append(x.when()).append("：").append(x.words).append('\n');
      b.append("虚拟机 ").append(stamp(x.run.start)).append(" 起来（App ").append(x.run.app).append("）");
      if (x.raw != null) {
        String w = where(x.raw.importance);
        b.append("，App ").append(stamp(x.raw.at)).append(" 没的（开机第 ").append(x.ms() / 1000).append(" 秒）").append(w.isEmpty() ? "" : "，" + w);
        if (x.raw.rss > 0 || x.raw.pss > 0) b.append("；App 自己的内存 ").append(Math.max(x.raw.rss, x.raw.pss) / 1024).append(" MB（不算虚拟机）");
        b.append("\n原始记录：").append(x.raw.text());
      }
      b.append('\n');
      for (String l : x.trace) b.append("  ").append(l).append('\n');
    }
    if (!recent.isEmpty()) {
      b.append("系统记着的最近几次（只列主进程；数字是 原因/细分/状态）：\n");
      for (String l : recent) b.append("  ").append(l).append('\n');
    }
    return b.toString();
  }

  // ---------------------------------------------------------------- 小工具

  private static String stamp(long t) {
    return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(new Date(t));
  }

  private static String str(String s) {
    return s == null ? "" : s;
  }

  /** 去掉控制字符，抹掉网址、路径这些 */
  private static String tidy(String s, int max) {
    return cut(Tombstones.mask(s.replaceAll("\\p{Cntrl}", " ")).trim(), max);
  }

  /** 调用栈的一行：只去掉安装目录里的随机串 */
  private static String code(String s) {
    return cut(s.replaceAll("\\p{Cntrl}", " ").replaceAll("/data/app/~~[^/]*/", "/data/app/").trim(), LINE);
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max - 1) + "…";
  }

  private static long num(String s) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }
}
