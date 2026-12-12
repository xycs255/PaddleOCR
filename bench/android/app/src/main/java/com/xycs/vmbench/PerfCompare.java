package com.xycs.vmbench;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * M0 两种模式对比（安全模式 seccomp / 同址模式 cohost=all）的纯文字逻辑，不依赖 Android（没有 org.json），
 * tools/PerfCompareTest.java 用编好的记录测它。保存记录由 VmEngine 管（只存 Rec.toText() 的文字）。
 * 每种模式只留一份记录（最近一次）；判定看 1.25 倍的噪声带（每次开机的数字本来就差 15-25%）。
 */
final class PerfCompare {
  /** 同址和安全模式差在这个倍数以内不算慢（run-to-run 噪声） */
  static final double NOISE = 1.25;
  static final long OLD_MS = 7L * 24 * 3600 * 1000;
  static final long PLAN_MS = 30L * 60 * 1000;
  static final int OK = 0, TARGET = 1, WORSE = 2, NONE = 3;

  /** 键（和 vmperf 一样）、短名、手机原生、安全模式旧参考（v63）、同址目标（单位 ns，见 cohost.md M0 表） */
  static final Object[][] ROWS = {
    {"syscall", "系统调用", 216.0, 52000.0, 1000.0},
    {"clock_gettime", "取时间", 57.0, 30000.0, 200.0},
    {"page_fault", "缺页", 1750.0, 10000.0, 5000.0},
    {"mmap_munmap", "映射内存", 2900.0, 120000.0, 10000.0},
    {"pipe_pingpong", "进程往返", 65000.0, 243000.0, 130000.0},
    {"fork_exit_wait", "创建进程", 300000.0, 5000000.0, 1000000.0},
    {"fork_exec_wait", "启动程序", 1000000.0, 18000000.0, 4000000.0},
  };

  private PerfCompare() {}

  /** 一次测速的记录 */
  static final class Rec {
    long at;
    String app = "", kernel = "", mode = "", cohostSelf = "na";
    int cpus, memMb, idle = -1, thermal = -1, settle = -1;
    boolean powerSave;
    final Map<String, Double> vm = new LinkedHashMap<>(), host = new LinkedHashMap<>();
    /** 键 → {syscalls 差, faults 差, 操作数}（PERF-CH 行） */
    final Map<String, double[]> ch = new LinkedHashMap<>();

    String toText() {
      StringBuilder sb = new StringBuilder();
      kv(sb, "at", Long.toString(at));
      kv(sb, "app", app);
      kv(sb, "kernel", kernel);
      kv(sb, "mode", mode);
      kv(sb, "self", cohostSelf);
      kv(sb, "cpus", Integer.toString(cpus));
      kv(sb, "mem", Integer.toString(memMb));
      kv(sb, "idle", Integer.toString(idle));
      kv(sb, "therm", Integer.toString(thermal));
      kv(sb, "psave", powerSave ? "1" : "0");
      kv(sb, "settle", Integer.toString(settle));
      for (Map.Entry<String, Double> e : vm.entrySet()) kv(sb, "vm." + e.getKey(), e.getValue().toString());
      for (Map.Entry<String, Double> e : host.entrySet()) kv(sb, "host." + e.getKey(), e.getValue().toString());
      for (Map.Entry<String, double[]> e : ch.entrySet())
        kv(sb, "ch." + e.getKey(), e.getValue()[0] + "," + e.getValue()[1] + "," + e.getValue()[2]);
      return sb.toString();
    }

    static Rec fromText(String s) {
      if (s == null || s.isEmpty()) return null;
      Rec r = new Rec();
      boolean any = false;
      for (String line : s.split("\n")) {
        int t = line.indexOf('\t');
        if (t <= 0) continue;
        String k = line.substring(0, t), v = line.substring(t + 1);
        try {
          if (k.equals("at")) { r.at = Long.parseLong(v); any = true; }
          else if (k.equals("app")) r.app = v;
          else if (k.equals("kernel")) r.kernel = v;
          else if (k.equals("mode")) r.mode = v;
          else if (k.equals("self")) r.cohostSelf = v;
          else if (k.equals("cpus")) r.cpus = Integer.parseInt(v);
          else if (k.equals("mem")) r.memMb = Integer.parseInt(v);
          else if (k.equals("idle")) r.idle = Integer.parseInt(v);
          else if (k.equals("therm")) r.thermal = Integer.parseInt(v);
          else if (k.equals("psave")) r.powerSave = v.equals("1");
          else if (k.equals("settle")) r.settle = Integer.parseInt(v);
          else if (k.startsWith("vm.")) r.vm.put(k.substring(3), Double.parseDouble(v));
          else if (k.startsWith("host.")) r.host.put(k.substring(5), Double.parseDouble(v));
          else if (k.startsWith("ch.")) {
            String[] f = v.split(",");
            r.ch.put(k.substring(3), new double[] {Double.parseDouble(f[0]), Double.parseDouble(f[1]), Double.parseDouble(f[2])});
          }
        } catch (RuntimeException ignored) {
          // 坏的一行跳过
        }
      }
      return any ? r : null;
    }

    private static void kv(StringBuilder sb, String k, String v) {
      sb.append(k).append('\t').append(v.replace('\n', ' ').replace('\t', ' ').trim()).append('\n');
    }
  }

  /**
   * 吃一行测速输出：PERF 名字 数值 单位，PERF-ENV kernel/ncpu/cohost，PERF-CH 名字 syscalls faults 操作数。
   * host = true 是手机上跑的那份（只要 PERF 行）。认不出的行不管。
   */
  static void parseLine(Rec r, String line, boolean host) {
    String l = line.trim();
    int i = l.indexOf("PERF-ENV ");
    if (i >= 0) {
      if (host) return;
      String[] f = l.substring(i + 9).trim().split("\\s+", 2);
      if (f.length < 2) return;
      if (f[0].equals("kernel")) r.kernel = f[1];
      else if (f[0].equals("ncpu")) { /* 核数用 App 里配的，这里不管 */ }
      else if (f[0].equals("cohost")) r.cohostSelf = f[1].trim();
      return;
    }
    i = l.indexOf("PERF-CH ");
    if (i >= 0) {
      if (host) return;
      String[] f = l.substring(i + 8).trim().split("\\s+");
      if (f.length < 4) return;
      try {
        r.ch.put(f[0], new double[] {Double.parseDouble(f[1]), Double.parseDouble(f[2]), Double.parseDouble(f[3])});
      } catch (NumberFormatException ignored) {
      }
      return;
    }
    i = l.indexOf("PERF ");
    if (i < 0) return;
    String[] f = l.substring(i + 5).trim().split("\\s+");
    if (f.length < 3) return;
    try {
      (host ? r.host : r.vm).put(f[0], Double.parseDouble(f[1]));
    } catch (NumberFormatException ignored) {
    }
  }

  /** 记录放哪个格子：seccomp / cohost（只有 cohost=all 才算同址模式）/ partial（别的 cohost=…，只列出来不比较） */
  static String slotOf(String mode) {
    if (mode == null || mode.equals("seccomp")) return "seccomp";
    return mode.equals("cohost=all") ? "cohost" : "partial";
  }

  static String modeName(String mode) {
    if (mode == null || mode.equals("seccomp")) return "安全模式";
    return mode.equals("cohost=all") ? "同址模式" : "自定义同址（" + mode + "）";
  }

  // ---- 判定 ----

  /** 一项的判定：同址比安全模式慢过噪声带 = WORSE；否则到了目标 = OK，没到 = TARGET；没数据 = NONE */
  static int mark(double secBest, double cohost, double target) {
    if (!(secBest > 0) || !(cohost > 0)) return NONE;
    if (cohost > NOISE * secBest) return WORSE;
    return cohost <= target ? OK : TARGET;
  }

  /** 安全模式这项的基准：两种自旋策略里快的那个（p1 是更好的策略，才是诚实的对手） */
  static double secBest(Rec sec, String key) {
    double a = val(sec.vm, key), b = val(sec.vm, key + "_p1");
    if (a > 0 && b > 0) return Math.min(a, b);
    return a > 0 ? a : b > 0 ? b : -1;
  }

  private static double val(Map<String, Double> m, String k) {
    Double d = m.get(k);
    return d == null ? -1 : d;
  }

  /**
   * 两份记录能不能拿来判定：都要有；同址那份测速程序自检说自己不在同址里（PERF-ENV cohost 0）就不判
   * （静态的测速程序要是没走同址入口，量到的是安全模式的数字，判定会骗人）。
   */
  static boolean markable(Rec sec, Rec co) {
    return sec != null && co != null && !co.cohostSelf.equals("0");
  }

  static int[] counts(Rec sec, Rec co) {
    int[] n = new int[4];
    boolean ok = markable(sec, co);
    for (Object[] r : ROWS) {
      String key = (String) r[0];
      n[!ok ? NONE : mark(secBest(sec, key), val(co.vm, key), (Double) r[4])]++;
    }
    return n;
  }

  // ---- 文字 ----

  static String fmt(double ns) {
    if (!(ns > 0)) return "-";
    if (ns < 1000) return String.format(Locale.ROOT, "%.0fns", ns);
    if (ns < 1e6) return String.format(Locale.ROOT, "%.1fus", ns / 1e3);
    if (ns < 1e9) return String.format(Locale.ROOT, "%.1fms", ns / 1e6);
    return String.format(Locale.ROOT, "%.2fs", ns / 1e9);
  }

  private static int width(String s) {
    int w = 0;
    for (int i = 0; i < s.length(); i++) w += s.charAt(i) > 0x2e80 ? 2 : 1;
    return w;
  }

  private static String padR(String s, int w) {
    StringBuilder sb = new StringBuilder(s);
    for (int n = width(s); n < w; n++) sb.append(' ');
    return sb.toString();
  }

  private static String padL(String s, int w) {
    StringBuilder sb = new StringBuilder();
    for (int n = width(s); n < w; n++) sb.append(' ');
    return sb.append(s).toString();
  }

  private static String when(long at) {
    return at <= 0 ? "?" : new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(at));
  }

  private static String shortKernel(String k) {
    if (k == null || k.isEmpty()) return "?";
    String[] f = k.split("\\s+");
    return f.length > 1 && f[1].startsWith("#") ? f[0] + " " + f[1] : f[0];
  }

  /** 设置页那一行的副标题 */
  static String subtitle(Rec sec, Rec co) {
    return "安全模式 " + (sec == null ? "没测过" : when(sec.at)) + "，同址模式 " + (co == null ? "没测过" : when(co.at));
  }

  private static String modeLine(Rec r, boolean detail, long now) {
    StringBuilder sb = new StringBuilder(modeName(r.mode)).append("：").append(when(r.at)).append("，").append(r.cpus).append(" 核");
    if (r.memMb > 0) sb.append(" ").append(r.memMb).append("MB");
    sb.append("，测速程序").append(r.cohostSelf.equals("1") ? "在同址里" : r.cohostSelf.equals("0") ? "不在同址里" : "在不在同址里不知道");
    if (r.idle >= 0) sb.append("，开始时 CPU ").append(r.idle).append("%");
    if (r.settle >= 0) sb.append("，开机后 ").append(r.settle).append(" 秒");
    if (detail) {
      sb.append("，App ").append(r.app.isEmpty() ? "?" : r.app).append("，内核 ").append(shortKernel(r.kernel));
      if (r.thermal >= 0) sb.append("，发热状态 ").append(r.thermal);
      if (r.powerSave) sb.append("，省电模式开");
    }
    return sb.toString();
  }

  /** 对比文字：每种模式一行、7 项的表、判定汇总、警告。sec / co / part 可以为 null。 */
  static String render(Rec sec, Rec co, Rec part, boolean detail, long now) {
    StringBuilder sb = new StringBuilder("两种模式对比（越小越快）\n");
    if (sec == null && co == null && part == null) return sb.append("还没有记录。\n").toString();
    if (sec != null) sb.append(modeLine(sec, detail, now)).append('\n');
    if (co != null) sb.append(modeLine(co, detail, now)).append('\n');
    if (part != null) sb.append(modeLine(part, detail, now)).append("（只记下，不拿来对比）\n");
    Rec phoneRec = sec == null ? co : co == null ? sec : co.at >= sec.at ? co : sec;
    sb.append('\n').append(padR("项目", 10)).append(' ').append(padL("手机", 7)).append(' ').append(padL("安全", 7)).append(' ')
        .append(padL("同址", 7)).append(' ').append(padL("目标", 7)).append(" 判定\n");
    List<String> worse = new ArrayList<>();
    int[] cnt = counts(sec, co);
    for (Object[] r : ROWS) {
      String key = (String) r[0];
      double sv = sec == null ? -1 : secBest(sec, key), cv = co == null ? -1 : val(co.vm, key);
      double hv = phoneRec == null ? -1 : val(phoneRec.host, key);
      int m = !markable(sec, co) ? NONE : mark(sv, cv, (Double) r[4]);
      if (m == WORSE) worse.add((String) r[1]);
      String mt = m == OK ? "达标" : m == TARGET ? "没达标" : m == WORSE ? "比安全慢" : "-";
      sb.append(padR((String) r[1], 10)).append(' ').append(padL(fmt(hv), 7)).append(' ').append(padL(fmt(sv), 7)).append(' ')
          .append(padL(fmt(cv), 7)).append(' ').append(padL("<" + fmt((Double) r[4]), 7)).append(' ').append(mt).append('\n');
    }
    if (sec != null && co != null && !markable(sec, co)) {
      sb.append("\n不下判定：同址那次测速程序自检说自己不在同址里（PERF-ENV cohost 0），量到的多半是安全模式的数字。\n");
    } else if (sec != null && co != null) {
      int n = cnt[OK] + cnt[TARGET] + cnt[WORSE];
      sb.append("\n同址模式：达标 ").append(cnt[OK]).append('/').append(n).append("，不比安全模式慢 ").append(cnt[OK] + cnt[TARGET]).append('/').append(n);
      if (!worse.isEmpty()) sb.append("；比安全模式慢：").append(String.join("、", worse));
      sb.append("；没测：App 冷启动\n");
      sb.append("判定：达标 = 到了目标；没达标 = 没到目标但比安全模式快（不超过 1.25 倍）；比安全慢 = 超过安全模式的 1.25 倍\n");
    } else {
      sb.append("\n另一种模式还没测，两种都测完才有判定。\n");
    }
    if (detail && co != null && !co.ch.isEmpty()) {
      sb.append("\n同址入口计数（/proc/cohost 每次操作的系统调用数 / 缺页数，包含别的同址进程）：\n");
      for (Object[] r : ROWS) {
        double[] c = co.ch.get((String) r[0]);
        if (c == null || c[2] <= 0) continue;
        sb.append(String.format(Locale.ROOT, "  %s %.2f / %.3f（%d 次）\n", r[0], c[0] / c[2], c[1] / c[2], (long) c[2]));
      }
    }
    for (String w : warnings(sec, co, now)) sb.append("注意：").append(w).append('\n');
    return sb.toString();
  }

  static List<String> warnings(Rec sec, Rec co, long now) {
    List<String> w = new ArrayList<>();
    if (sec != null && co != null) {
      if (!sec.kernel.equals(co.kernel)) w.add("两次的内核不一样（安全 " + shortKernel(sec.kernel) + "，同址 " + shortKernel(co.kernel) + "），对比不可靠");
      if (!sec.app.equals(co.app)) w.add("两次的 App 版本不一样（安全 " + sec.app + "，同址 " + co.app + "）");
      if (sec.cpus != co.cpus) w.add("两次的核数不一样（安全 " + sec.cpus + "，同址 " + co.cpus + "）");
    }
    if (co != null) {
      if (co.cohostSelf.equals("0")) w.add("同址那次测速程序自己不在同址里（/proc/cohost 里没有它），数字多半是安全模式的，所以不下判定");
      else if (!co.cohostSelf.equals("1")) w.add("同址那次没读到 /proc/cohost，没法确认测速程序在同址里");
      double[] c = co.ch.get("syscall");
      if (c != null && c[2] > 0 && c[0] < 0.5 * c[2]) w.add("同址那次的系统调用一项里 /proc/cohost 的计数没涨（" + (long) c[0] + " / " + (long) c[2] + "），这个静态程序没走同址入口");
      int miss = 0;
      for (Object[] r : ROWS) if (!(val(co.vm, (String) r[0]) > 0)) miss++;
      if (miss > 0) w.add("同址那次有 " + miss + " 项没测到");
    }
    if (sec != null) {
      if (sec.cohostSelf.equals("1")) w.add("安全模式那次测速程序却在同址里");
      int miss = 0;
      for (Object[] r : ROWS) if (!(secBest(sec, (String) r[0]) > 0)) miss++;
      if (miss > 0) w.add("安全模式那次有 " + miss + " 项没测到");
    }
    Rec[] both = {sec, co};
    for (Rec r : both) {
      if (r == null) continue;
      String n = modeName(r.mode);
      if (r.idle > 15) w.add(n + "那次开始时虚拟机 CPU 占用 " + r.idle + "%，数字可能偏慢");
      if (r.thermal >= 2) w.add(n + "那次手机在发热降频（状态 " + r.thermal + "）");
      if (r.powerSave) w.add(n + "那次手机开着省电模式");
      if (r.at > 0 && now - r.at > OLD_MS) w.add(n + "那次是 " + (now - r.at) / 86400000L + " 天前的，可能不是现在这版");
    }
    return w;
  }

  /** 诊断摘要里的一段（放在「里程碑」前面）；没有任何记录返回 null */
  static String section(Rec sec, Rec co, Rec part, long now) {
    if (sec == null && co == null && part == null) return null;
    return "==M0 对比==\n" + render(sec, co, part, true, now);
  }

  // ---- 「两种模式对比」的计划（存在 prefs 里，进程被杀后下次启动按它把选项还原）----

  static final class Plan {
    int restore;  // 用户原来选的运行模式（测完还原成它）
    int next;  // 第二步要进的模式
    int step;  // 1 = 第一种模式测速中；2 = 已重启，等第二种模式开完机测
    long at;

    String toText() {
      return "restore=" + restore + ";next=" + next + ";step=" + step + ";at=" + at;
    }

    static Plan parse(String s) {
      if (s == null || s.isEmpty()) return null;
      Plan p = new Plan();
      try {
        for (String kv : s.split(";")) {
          String[] f = kv.split("=");
          if (f[0].equals("restore")) p.restore = Integer.parseInt(f[1]);
          else if (f[0].equals("next")) p.next = Integer.parseInt(f[1]);
          else if (f[0].equals("step")) p.step = Integer.parseInt(f[1]);
          else if (f[0].equals("at")) p.at = Long.parseLong(f[1]);
        }
      } catch (RuntimeException e) {
        return null;
      }
      if (p.restore < 0 || p.restore > 1 || p.next < 0 || p.next > 1) return null;
      return p.step == 1 || p.step == 2 ? p : null;
    }

    boolean expired(long now) {
      return now - at > PLAN_MS || now < at;
    }
  }
}
