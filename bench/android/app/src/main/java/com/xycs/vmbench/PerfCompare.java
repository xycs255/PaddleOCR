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

  /**
   * v120 新增的项（M0 基准补全）：键、短名、单位（ns / count / ratio 越小越好，MB/s 越大越好）。
   * 不进 ROWS：PerfCompareTest、counts()、render 的「达标 n/7」都依赖那 7 行。_pNN 是批平均的百分位（见 vmperf.c），
   * 只挑 p99（摘要篇幅）；p50 / p95 / max 照样进记录（Rec.vm 是通用的键值）。
   */
  static final Object[][] EXTRA = {
    {"syscall_p99", "系统调用 P99", "ns"},
    {"getpid", "getpid", "ns"},
    {"getpid_p99", "getpid P99", "ns"},
    {"page_fault_sparse", "稀疏首触", "ns"},
    {"thread_create_join", "创建线程", "ns"},
    {"futex_pingpong", "futex 往返", "ns"},
    {"futex_pingpong_p99", "futex 往返 P99", "ns"},
    {"fork_exec_wait_p99", "启动程序 P99", "ns"},
    {"sleep_jitter_p50", "定时器迟到 P50", "ns"},
    {"sleep_jitter_p99", "定时器迟到 P99", "ns"},
    {"frame_miss", "迟到>4ms 帧数", "count"},
    {"frame_sigma", "帧间隔 σ", "ratio"},
    {"file_write_fsync", "写文件+落盘", "MB/s"},
    {"file_read_cached", "读文件（缓存）", "MB/s"},
    {"cpu_loop", "纯计算", "ns"},
    {"memcpy", "内存拷贝", "MB/s"},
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
    /**
     * v121：键（fork_exit_wait / fork_exec_wait）→ 这一项里同址 fork 的拆分（PERF-SPAWN 行，内核补丁 0075）：
     * {spawn 次数, child 次数, binit 次数, sync 次数, 然后 SP_NK 个「合计 ns, 最大 ns」}，顺序见 SP_KEYS。
     */
    final Map<String, double[]> spawn = new LinkedHashMap<>();
    /** v121：键 → {内核进程宿主 VMA 数, VmPTE kB, 持有页数, 宿主 mmap 差, 其中没访问权限的差, 批量映射次数差, 批量省掉的 mmap 差}（PERF-KPROC 行） */
    final Map<String, double[]> kproc = new LinkedHashMap<>();
    /** v121：PERF-ENV spawn_tune（cohost_spawn_spin / cpus 等的当前值和命中数）、PERF-ENV tlb_batch（um_tlb_batch） */
    String tune = "", tlbBatch = "";
    /**
     * v146：空着的那一段（PERF-IDLE）：ms 量了多久、guest_ms 客户机自己忙了多少、空闲核为什么醒（内核 0131）。
     * App 量的：host_ms 虚拟机全部进程用的手机 CPU，host_span 量了多久，app_ms、net_ms 是 App 自己和网络程序的；off_host_ms、off_host_span 是把
     * um_idle_poll_us 关掉的那一段（只有它本来开着才有）
     */
    final Map<String, Double> quiet = new LinkedHashMap<>();
    /** v146：「开关 项」→ {关着, 开着}，同一次开机里量的（PERF-AB） */
    final Map<String, double[]> ab = new LinkedHashMap<>();
    /** v146：系统设置几次冷启动的毫秒数（PERF-APP）；系统说不是冷启动的那次不收 */
    final List<Double> cold = new ArrayList<>();
    /** v146：同址加速从开机到测完的计数（PERF-CNT），原样 */
    final List<String> counters = new ArrayList<>();

    /** 同一种的可能有两段（关、开、开、关），加起来 */
    void addQuiet(String key, double v) {
      Double old = quiet.get(key);
      quiet.put(key, old == null ? v : old + v);
    }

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
      for (Map.Entry<String, double[]> e : spawn.entrySet()) kv(sb, "sp." + e.getKey(), join(e.getValue()));
      for (Map.Entry<String, double[]> e : kproc.entrySet()) kv(sb, "kp." + e.getKey(), join(e.getValue()));
      if (!tune.isEmpty()) kv(sb, "tune", tune);
      if (!tlbBatch.isEmpty()) kv(sb, "tlb", tlbBatch);
      for (Map.Entry<String, Double> e : quiet.entrySet()) kv(sb, "quiet." + e.getKey(), e.getValue().toString());
      for (Map.Entry<String, double[]> e : ab.entrySet()) kv(sb, "ab." + e.getKey(), join(e.getValue()));
      for (Double d : cold) kv(sb, "cold", d.toString());
      for (String c : counters) kv(sb, "cnt", c);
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
          } else if (k.startsWith("sp.")) r.spawn.put(k.substring(3), split(v));
          else if (k.startsWith("kp.")) r.kproc.put(k.substring(3), split(v));
          else if (k.equals("tune")) r.tune = v;
          else if (k.equals("tlb")) r.tlbBatch = v;
          else if (k.startsWith("quiet.")) r.quiet.put(k.substring(6), Double.parseDouble(v));
          else if (k.startsWith("ab.")) r.ab.put(k.substring(3), split(v));
          else if (k.equals("cold")) r.cold.add(Double.parseDouble(v));
          else if (k.equals("cnt")) r.counters.add(v);
        } catch (RuntimeException ignored) {
          // 坏的一行跳过
        }
      }
      return any ? r : null;
    }

    private static String join(double[] a) {
      StringBuilder b = new StringBuilder();
      for (int i = 0; i < a.length; i++) b.append(i == 0 ? "" : ",").append(a[i]);
      return b.toString();
    }

    private static double[] split(String v) {
      String[] f = v.split(",");
      double[] a = new double[f.length];
      for (int i = 0; i < f.length; i++) a[i] = Double.parseDouble(f[i]);
      return a;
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
      else if (f[0].equals("spawn_tune")) r.tune = f[1].trim();
      else if (f[0].equals("tlb_batch")) r.tlbBatch = f[1].trim();
      return;
    }
    i = l.indexOf("PERF-SPAWN ");
    if (i >= 0) {
      if (host) return;
      String[] f = l.substring(i + 11).trim().split("\\s+");
      if (f.length < 5) return;
      try {
        double[] a = new double[f.length - 1];
        for (int k = 1; k < f.length; k++) a[k - 1] = Double.parseDouble(f[k]);
        r.spawn.put(f[0], a);
      } catch (NumberFormatException ignored) {
      }
      return;
    }
    i = l.indexOf("PERF-KPROC ");
    if (i >= 0) {
      if (host) return;
      String[] f = l.substring(i + 11).trim().split("\\s+");
      if (f.length < 4) return;
      try {
        double[] a = new double[f.length - 1];
        for (int k = 1; k < f.length; k++) a[k - 1] = Double.parseDouble(f[k]);
        r.kproc.put(f[0], a);
      } catch (NumberFormatException ignored) {
      }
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
    if (parseMore(r, l, host)) return;
    i = l.indexOf("PERF ");
    if (i < 0) return;
    String[] f = l.substring(i + 5).trim().split("\\s+");
    if (f.length < 3) return;
    try {
      (host ? r.host : r.vm).put(f[0], Double.parseDouble(f[1]));
    } catch (NumberFormatException ignored) {
    }
  }

  /** v146 的四种行：PERF-IDLE 键 值…，PERF-AB 开关 项 关 开，PERF-APP（am start -W 的两个字段），PERF-CNT 原文。是其中一种就返回 true */
  private static boolean parseMore(Rec r, String l, boolean host) {
    String[] kinds = {"PERF-IDLE ", "PERF-AB ", "PERF-APP", "PERF-CNT "};
    for (int k = 0; k < kinds.length; k++) {
      int i = l.indexOf(kinds[k]);
      if (i < 0) continue;
      if (host) return true;
      String rest = l.substring(i + kinds[k].length()).trim();
      String[] f = rest.split("\\s+");
      try {
        if (k == 0) {
          for (int j = 0; j + 1 < f.length; j += 2) r.quiet.put(f[j], Double.parseDouble(f[j + 1]));
        } else if (k == 1 && f.length >= 4) {
          r.ab.put(f[0] + " " + f[1], new double[] {Double.parseDouble(f[2]), Double.parseDouble(f[3])});
        } else if (k == 2) {
          String state = "COLD";  // 安卓 10 以前没有 LaunchState
          double ms = -1;
          for (int j = 0; j + 1 < f.length; j++) {
            if (f[j].equals("LaunchState:")) state = f[j + 1];
            else if (f[j].equals("TotalTime:")) ms = Double.parseDouble(f[j + 1]);
          }
          if (ms > 0 && state.equals("COLD")) r.cold.add(ms);
        } else if (k == 3 && r.counters.size() < 12) {
          r.counters.add(rest);
        }
      } catch (NumberFormatException ignored) {
      }
      return true;
    }
    return false;
  }

  /** 折成每分钟多少秒；缺一样就是 -1 */
  private static double perMin(Map<String, Double> m, String ms, String span) {
    Double v = m.get(ms), s = m.get(span);
    return v == null || s == null || v < 0 || !(s > 0) ? -1 : v / s * 60;
  }

  private static String itemName(String key) {
    for (String[] it : allItems()) if (it[0].equals(key)) return it[1];
    return key;
  }

  /** 空着的时候、应用冷启动、加速开关的对照和计数：手机上没有能比的数，单独一段。都没测到返回 "" */
  static String moreBlock(Rec r) {
    if (r == null) return "";
    StringBuilder sb = new StringBuilder();
    double ms = val(r.quiet, "ms"), host = perMin(r.quiet, "host_ms", "host_span"), off = perMin(r.quiet, "off_host_ms", "off_host_span");
    if (ms > 0) {
      double min = 60000 / ms;
      sb.append("空着的时候（量了 ").append(Math.round(ms / 1000)).append(" 秒，折成每分钟）：");
      sb.append(host < 0 ? "虚拟机用掉的手机 CPU 没量到" : String.format(Locale.ROOT, "虚拟机用掉手机 CPU %.1f 秒", host));
      double app = perMin(r.quiet, "app_ms", "host_span"), net = perMin(r.quiet, "net_ms", "host_span");
      if (app >= 0) sb.append(String.format(Locale.ROOT, "，另外 App 自己（画面也在里面）%.1f 秒", app));
      if (net >= 0) sb.append(String.format(Locale.ROOT, "，网络程序 %.1f 秒", net));
      if (r.quiet.containsKey("guest_ms")) sb.append(String.format(Locale.ROOT, "，客户机自己算忙了 %.1f 秒", val(r.quiet, "guest_ms") * min / 1000));
      sb.append('\n');
      if (r.quiet.containsKey("timer")) {
        String[][] why = {{"timer", "定时器"}, {"kept", "为 RCU 留着滴答时醒的（最多能省这么多）"}, {"ipi", "别的核叫"}, {"io", "输入输出"}};
        double all = 0;
        for (String[] w : why) all += val(r.quiet, w[0]);
        sb.append(String.format(Locale.ROOT, "空闲核每分钟醒 %.0f 次：", all * min));
        for (int i = 0; i < why.length; i++) sb.append(i == 0 ? "" : "、").append(why[i][1]).append(String.format(Locale.ROOT, " %.0f", val(r.quiet, why[i][0]) * min));
        sb.append(String.format(Locale.ROOT, "；没睡下就有活 %.0f\n", val(r.quiet, "none") * min));
      }
    }
    // 「少睡多等」让往返变快，也让空闲核多转：两样要一起看，只给快的那一半会让人白费电
    if (host >= 0 && off >= 0) {
      sb.append(String.format(Locale.ROOT, "空闲核先等一会儿再睡（um_idle_poll_us）的代价，同一次开机里空着时每分钟的手机 CPU：关着 %.1f 秒，开着 %.1f 秒%s\n",
          off, host, off > 0 ? String.format(Locale.ROOT, "（×%.2f）", host / off) : ""));
    } else {
      for (String k : r.ab.keySet()) {
        if (!k.startsWith("um_idle_poll_us ")) continue;
        sb.append("空闲核先等一会儿再睡（um_idle_poll_us）空着时要多用多少 CPU，这次没比出来；只看下面的往返变快，不能说明值得开\n");
        break;
      }
    }
    if (!r.cold.isEmpty()) {
      sb.append("应用冷启动（系统设置，am start -W）：");
      for (int i = 0; i < r.cold.size(); i++) sb.append(i == 0 ? "" : " / ").append(Math.round(r.cold.get(i)));
      List<Double> s = new ArrayList<>(r.cold);
      java.util.Collections.sort(s);
      sb.append(" ms，中间的 ").append(Math.round(s.get(s.size() / 2))).append(" ms。手机自己的要用电脑 adb 跑同一条命令，App 没有这个权限\n");
    }
    if (!r.ab.isEmpty()) {
      sb.append("加速开关对照（同一次开机里，左边关着、右边开着，小于 ×1 是开着更快）：\n");
      for (Map.Entry<String, double[]> e : r.ab.entrySet()) {
        double[] v = e.getValue();
        String[] k = e.getKey().split(" ", 2);
        if (v.length < 2 || !(v[0] > 0) || !(v[1] > 0) || k.length < 2) continue;
        sb.append(padR(k[0] + " " + itemName(k[1]), 28)).append(' ').append(padL(fmt(v[0]), 8)).append(' ').append(padL(fmt(v[1]), 8))
            .append(String.format(Locale.ROOT, " ×%.2f\n", v[1] / v[0]));
      }
    }
    for (String c : r.counters) sb.append("加速计数 ").append(c).append('\n');
    return sb.toString();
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

  static int width(String s) {
    int w = 0;
    for (int i = 0; i < s.length(); i++) w += s.charAt(i) > 0x2e80 ? 2 : 1;
    return w;
  }

  static String padR(String s, int w) {
    StringBuilder sb = new StringBuilder(s);
    for (int n = width(s); n < w; n++) sb.append(' ');
    return sb.toString();
  }

  static String padL(String s, int w) {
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
      sb.append(co.cold.isEmpty() ? "；没测：App 冷启动\n" : "\n");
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
    if (detail && co != null) sb.append(spawnBlock(co));
    for (String w : warnings(sec, co, now)) sb.append("注意：").append(w).append('\n');
    return sb.toString();
  }

  // ---- v121：同址 fork 的拆分（摘要 ==M0 对比== 里；数据来自内核补丁 0075 的 /proc/umlstat spawn_ns 行）----

  /** PERF-SPAWN 里 9 段的顺序（和 vmperf.c 的 SP_KEYS 一致）：总等待、抢锁、叫醒 spawner、宿主 clone、ack 叫醒、clone 到子进程起跑、borrower 初始化、入口准备、首次同步 */
  static final String[] SP_NAMES = {"总等待", "抢锁", "叫醒 spawner", "宿主 clone", "ack 叫醒", "clone→起跑", "borrower 初始化", "入口准备", "首次同步"};

  /** ns → us 的文字：>= 100 取整，否则一位小数 */
  static String us(double ns) {
    double u = ns / 1000.0;
    return u >= 100 ? String.format(Locale.ROOT, "%.0f", u) : String.format(Locale.ROOT, "%.1f", u);
  }

  /** 第 k 段的每次平均 ns：总等待 / 抢锁 / 叫醒 / clone / ack 除以 spawn 次数，起跑除以 child 次数，初始化除以 binit 次数，准备 / 同步除以 sync 次数 */
  static double spAvg(double[] a, int k) {
    double n = k <= 4 ? a[0] : k == 5 ? a[1] : k == 6 ? a[2] : a[3];
    return n > 0 ? a[4 + 2 * k] / n : 0;
  }

  private static String spPart(double[] a, int k) {
    return SP_NAMES[k] + " " + us(spAvg(a, k)) + "（" + us(a[5 + 2 * k]) + "）";
  }

  /**
   * 每项（创建进程 / 启动程序）写：每次 spawn 平均各段多少 us（括号里是这一项里最大的一次）、起步链合计、最大的一块、
   * 内核进程的宿主 VMA 数和页表、宿主 mmap 次数。没有 PERF-SPAWN 数据（没读到 /proc/umlstat 的 spawn_ns，或这一项没有 spawn）返回 ""。
   */
  static String spawnBlock(Rec r) {
    if (r == null || r.spawn.isEmpty()) return "";
    StringBuilder sb = new StringBuilder("\n同址 fork 拆分（/proc/umlstat 的 spawn_ns）：\n")
        .append("每次 spawn 平均 us，括号里是 spawnmax 清零后整个客户机里最大的一次（含这期间别的进程的 spawn；vmperf 写不了清零命令时是开机以来的）；\n")
        .append("clone→起跑 包含宿主 clone 的时间，和它重叠，不相加；/proc/umlstat 的 spawn 计数是全客户机的，\"spawn/操作\"偏离 1 时平均和占比不可信\n");
    for (Map.Entry<String, double[]> e : r.spawn.entrySet()) {
      double[] a = e.getValue();
      if (a.length < 4 + 2 * SP_NAMES.length || !(a[0] > 0)) continue;
      String item = e.getKey();
      double opNs = val(r.vm, item);
      sb.append("  ").append(item).append("：").append((long) a[0]).append(" 次 spawn");
      if (opNs > 0) sb.append("，每次操作 ").append(us(opNs)).append(" us");
      // 一次操作 = 一次 spawn 才能把「每次 spawn 平均」当成「每次操作里的」：操作数来自同一项的 PERF-CH（vmperf 的 last_ops）
      double[] chOps = r.ch.get(item);
      double ops = chOps != null && chOps.length >= 3 ? chOps[2] : 0;
      double ratio = ops > 0 ? a[0] / ops : 0;
      boolean trust = ratio >= 0.9 && ratio <= 1.2;
      if (ops > 0) sb.append("，spawn/操作 = ").append(String.format(Locale.ROOT, "%.2f", ratio));
      else sb.append("，操作数未知（没有这一项的 PERF-CH）");
      sb.append('\n');
      if (ops > 0 && !trust) sb.append("    注意：spawn 数和操作数差得多（有别的进程在 spawn，或一次操作不止一个 spawn），下面的每次平均和占比不可信\n");
      sb.append("    请求侧：\n");
      for (int k = 1; k <= 4; k++) sb.append(k % 2 == 1 ? "      " : "").append(spPart(a, k)).append(k % 2 == 0 ? "\n" : "  ");
      sb.append("      总等待 ").append(us(spAvg(a, 0))).append('（').append(us(a[5])).append("）\n");
      sb.append("    新进程侧：\n");
      for (int k = 5; k < SP_NAMES.length; k++) sb.append(k % 2 == 1 ? "      " : "").append(spPart(a, k)).append(k % 2 == 0 || k == SP_NAMES.length - 1 ? "\n" : "  ");
      // 起步链 = 新进程开始跑客户代码之前：抢锁 + 叫醒 + 起跑 + 初始化 + 入口准备 + 首次同步（clone 在起跑里）
      double chain = 0, best = -1;
      int bk = 1;
      int[] chainParts = {1, 2, 5, 6, 7, 8};
      for (int k : chainParts) chain += spAvg(a, k);
      for (int k = 1; k < SP_NAMES.length; k++) {
        double v = k == 5 ? Math.max(0, spAvg(a, 5) - spAvg(a, 3)) : spAvg(a, k);  // 起跑里扣掉宿主 clone 重叠的那部分，免得重复计
        if (v > best) {
          best = v;
          bk = k;
        }
      }
      sb.append("    起步链（到新进程开始跑客户代码）约 ").append(us(chain)).append(" us");
      if (opNs > 0) sb.append(trust ? "，占每次操作的 " + String.format(Locale.ROOT, "%.0f%%", 100.0 * chain / opNs) : "，占比不可信（spawn/操作 不是 1）");
      sb.append("；最大的一块：").append(SP_NAMES[bk]).append(' ').append(us(best)).append(" us\n");
      double[] k = r.kproc.get(item);
      if (k != null && k.length >= 3) {
        sb.append("    内核进程宿主 VMA ").append(k[0] < 0 ? "?" : String.format(Locale.ROOT, "%.0f", k[0]))
            .append("，页表 ").append(k[1] < 0 ? "?" : String.format(Locale.ROOT, "%.0f kB", k[1]))
            .append("，持有页 ").append(String.format(Locale.ROOT, "%.0f", k[2]));
        if (k.length >= 7) {
          sb.append("；这项期间宿主 mmap ").append(String.format(Locale.ROOT, "%.0f", k[3])).append(" 次（其中没访问权限的 ")
              .append(String.format(Locale.ROOT, "%.0f", k[4])).append(" 次");
          if (k[5] > 0) sb.append("，批量映射 ").append(String.format(Locale.ROOT, "%.0f", k[5])).append(" 次（批量开着时上面的次数是调用数，不是页数）省了 ").append(String.format(Locale.ROOT, "%.0f", k[6])).append(" 次");
          sb.append("）");
        }
        sb.append('\n');
      }
    }
    if (!r.tune.isEmpty() || !r.tlbBatch.isEmpty())
      sb.append("  fork 实验开关：").append(r.tune.isEmpty() ? "" : "spawn_tune " + r.tune).append(r.tlbBatch.isEmpty() ? "" : "  um_tlb_batch=" + r.tlbBatch).append('\n');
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

  // ---- v120：M0 基准的「虚拟机 / 手机」倍数块（诊断摘要里用）----

  static final String RATIO_TITLE = "M0 基准（虚拟机相对手机，越接近 ×1 越好）";

  /** 一项（ROWS 或 EXTRA）：{键, 短名, 单位} */
  private static List<String[]> allItems() {
    List<String[]> l = new ArrayList<>();
    for (Object[] r : ROWS) l.add(new String[] {(String) r[0], (String) r[1], "ns"});
    for (Object[] r : EXTRA) l.add(new String[] {(String) r[0], (String) r[1], (String) r[2]});
    return l;
  }

  /** 按单位写数：ns 用 fmt（0 / 负数显示 "-"，它们不是有效的耗时），count 取整，ratio 保留 4 位 */
  static String fmtUnit(double v, String unit) {
    if (unit.equals("count")) return String.format(Locale.ROOT, "%.0f", v);
    if (unit.equals("ratio")) return String.format(Locale.ROOT, "%.4f", v);
    if (unit.equals("MB/s")) return String.format(Locale.ROOT, "%.0fMB/s", v);
    return fmt(v);
  }

  private static boolean timed(String unit) {
    return unit.equals("ns") || unit.equals("MB/s");
  }

  /** 这项的数算不算「测到了」：ns 和 MB/s 要 > 0（0 是没测到），count / ratio 有键就算（0 个迟到帧是好结果） */
  private static boolean has(Map<String, Double> m, String key, String unit) {
    Double d = m.get(key);
    if (d == null || d.isNaN() || d.isInfinite()) return false;
    return timed(unit) ? d > 0 : d >= 0;
  }

  /** 虚拟机一侧的数：ns 项安全模式取两种自旋策略里快的（secBest），同址模式直接用 vm 的；count / ratio 项直接用 vm 的（0 是有效值）。没有 -1 */
  private static double vmSide(Rec r, String key, String unit) {
    if (!unit.equals("ns")) return val(r.vm, key);
    return r.mode == null || r.mode.equals("seccomp") ? secBest(r, key) : val(r.vm, key);
  }

  private static boolean vmHas(Rec r, String key, String unit) {
    double v = vmSide(r, key, unit);
    if (Double.isNaN(v) || Double.isInfinite(v)) return false;
    return timed(unit) ? v > 0 : v >= 0;
  }

  /** 这份记录里手机和虚拟机都有数据的项数（ratioBlock 会列几行） */
  static int pairCount(Rec r) {
    if (r == null) return 0;
    int n = 0;
    for (String[] it : allItems()) if (has(r.host, it[0], it[2]) && vmHas(r, it[0], it[2])) n++;
    return n;
  }

  /**
   * 每项一行：{短名  手机  虚拟机  ×倍数}。倍数 = 虚拟机 / 手机（MB/s 越大越好，反过来除，所以大于 1 总是虚拟机慢）；count / ratio 项手机为 0 时不算倍数（手机列写 0，倍数写 ×-）。
   * 手机或虚拟机哪边没数据的项不列（旧记录只有 7 个键就只列那 7 行，不抛）。纯函数，不依赖 Android。
   */
  static String ratioBlock(Rec r) {
    return ratioBlock(r, null);
  }

  /** tag 非空时写进标题：「M0 基准（安全模式，虚拟机相对手机，…）」 */
  static String ratioBlock(Rec r, String tag) {
    String title = tag == null || tag.isEmpty() ? RATIO_TITLE : "M0 基准（" + tag + "，" + RATIO_TITLE.substring("M0 基准（".length());
    StringBuilder sb = new StringBuilder(title).append('\n');
    if (r == null) return sb.toString();
    for (String[] it : allItems()) {
      String key = it[0], unit = it[2];
      if (!(has(r.host, key, unit) && vmHas(r, key, unit))) continue;
      double h = r.host.get(key), v = vmSide(r, key, unit);
      String mult;
      if (h > 0) mult = String.format(Locale.ROOT, "×%.1f", unit.equals("MB/s") ? h / v : v / h);
      else mult = "×-";  // count / ratio 项手机是 0（手机列写着 0）：没法算倍数
      sb.append(padR(it[1], 15)).append(' ').append(padL(fmtUnit(h, unit), 8)).append(' ').append(padL(fmtUnit(v, unit), 8)).append(' ').append(mult).append('\n');
    }
    return sb.toString();
  }

  /** 只有手机一侧的基线（还没测虚拟机）：每项「短名  手机」 */
  static String hostBaselineBlock(Rec hostOnly) {
    StringBuilder sb = new StringBuilder("M0 基准（手机基线，还没测虚拟机）\n");
    if (hostOnly == null) return sb.toString();
    for (String[] it : allItems()) {
      if (!has(hostOnly.host, it[0], it[2])) continue;
      sb.append(padR(it[1], 15)).append(' ').append(padL(fmtUnit(hostOnly.host.get(it[0]), it[2]), 8)).append(" 手机\n");
    }
    return sb.toString();
  }

  /**
   * 摘要里的倍数块：安全模式 / 同址模式里有「手机和虚拟机都有数据」的各放一块（标出模式名）；都没有但有只测手机的基线（hostOnly）就放手机基线一块；
   * 什么都没有返回 null。
   */
  static String blockForDigest(Rec sec, Rec co, Rec hostOnly, long now) {
    StringBuilder sb = new StringBuilder();
    if (pairCount(sec) > 0) sb.append(ratioBlock(sec, modeName(sec.mode))).append(moreBlock(sec));
    if (pairCount(co) > 0) sb.append(ratioBlock(co, modeName(co.mode))).append(moreBlock(co));
    if (sb.length() == 0 && hostOnly != null && !hostOnly.host.isEmpty()) sb.append(hostBaselineBlock(hostOnly));
    return sb.length() == 0 ? null : sb.toString();
  }

  /** 诊断摘要里的一段（放在「里程碑」前面）；没有任何记录返回 null */
  static String section(Rec sec, Rec co, Rec part, long now) {
    return section(sec, co, part, null, now);
  }

  /** 同上，hostOnly = 「M0 基准（仅手机）」存的记录（不开虚拟机，只有 host 一侧） */
  static String section(Rec sec, Rec co, Rec part, Rec hostOnly, long now) {
    String blk = blockForDigest(sec, co, hostOnly, now);
    if (sec == null && co == null && part == null) return blk == null ? null : "==M0 对比==\n" + blk;
    return "==M0 对比==\n" + (blk == null ? "" : blk + "\n") + render(sec, co, part, true, now);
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
