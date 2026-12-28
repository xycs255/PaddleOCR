package com.xycs.vmbench;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 虚拟机全部宿主进程的 CPU 账：谁在用、用了多少、等核等了多久。给 {@link HostWatch} 的心跳线程用，纯 Java。
 *
 * <p>为什么要有：同址模式下客户机的活几乎都不在「虚拟机主进程」里，而在一百来个借用进程里，光看主进程会以为手机很闲。
 *
 * <p>「用户 / 系统」是手机内核记的，不是「客户机程序 / 客户机内核」：客户机内核（UML）自己也跑在手机的用户态、在借用进程里，
 * 等客户机的锁空转、走客户机的页表都算「用户」。「系统」只是手机内核替它做的事（mmap、munmap、信号、缺页）。
 * 客户机程序和客户机内核各占多少，看内核采样（cohost: profile）里的 guest 和 bkern。
 *
 * <p>进程怎么认：借用进程由主进程里的 spawner 线程 clone 出来（arch/um/os-Linux/cohost.c），父进程就是主进程；用模板进程时带
 * CLONE_PARENT，父进程还是主进程；安全模式的 stub 也是主进程的孩子。所以顺着 ppid 找就全了。主进程死了内核会按
 * PR_SET_PDEATHSIG 杀掉它们，正常没有孤儿；真有的话父进程是 1，靠进程名和 uid 认，单独标出来。
 *
 * <p>借用进程不改线程名（都是 spawner 的名字），要和内核日志里的「runs co-hosted in host pid N」、心跳行的「cpu0 pid/tid」对，所以 pid、tid 都写出来。
 *
 * <p>读 /proc 的每一步都可能失败（SELinux、进程刚退出）：写「读不到」，不抛异常。只在一个线程里用。
 */
class HostProcs {
  static final String LEGEND = "（CPU 都是这一段时间里的秒数。用户 = 客户机程序 + 客户机内核，两者各多少看内核采样的 guest / bkern；系统 = 手机的内核。"
      + "等核 = 能跑但没轮到核，只算各进程的主线程，最忙的两个进程算全部线程。读盘缺页 = 要从存储或压缩交换读回来的，换出 = 现在被换走的内存，不含虚拟机自己的：那是共享内存，被手机压走了这里也看不到）";
  /** 第二忙的进程的线程那一行的开头 */
  static final String SECOND = "    第二忙的 ";
  static final int TOP_PROCS = 4, TOP_THREADS = 5, SECOND_THREADS = 3;
  private static final String NO = "读不到";
  /**
   * 时限按扫描线程自己用掉的 CPU 算：手机忙的时候它也常被挤下去，按墙上的时间算会正好在最要看的时候扫不完。目标 50 毫秒以内：
   * 到 WAIT_MS 就不再读各进程的等核（从最忙的读起），到 THREAD_MS 就不再读线程；光读进程就花掉这么多时，后两步各至少还有 MIN_MS；
   * 读进程超过 HARD_MS 就放弃这一次。墙上的时间最多 WALL_MS，比心跳报 STALL 的 1.5 秒短。
   */
  private static final int WAIT_MS = 25, THREAD_MS = 45, MIN_MS = 15, HARD_MS = 100, WALL_MS = 800;
  private static final int MAX_CORES = 16;

  // ---------------------------------------------------------------- 解析

  /** /proc/PID/stat 里要用的几项；时间的单位是滴答（USER_HZ = 100） */
  static final class Stat {
    int pid, ppid, threads;
    String comm;
    char state;
    long user, sys, childUser, childSys, start, majflt;
    /** 主线程等核的纳秒数，-1 = 读不到 */
    long wait = -1;
    boolean orphan;
  }

  /** 看不懂返回 null。进程名里可以有空格和括号，所以从最后一个 ')' 往后数 */
  static Stat parseStat(String s) {
    if (s == null) return null;
    int a = s.indexOf('('), b = s.lastIndexOf(')');
    if (a < 1 || b < a || b + 2 >= s.length()) return null;
    try {
      String[] f = s.substring(b + 2).trim().split(" ");
      if (f.length < 20) return null;
      Stat r = new Stat();
      r.pid = Integer.parseInt(s.substring(0, a).trim());
      r.comm = s.substring(a + 1, b);
      r.state = f[0].charAt(0);
      r.ppid = Integer.parseInt(f[1]);
      r.majflt = Long.parseLong(f[9]);
      r.user = Long.parseLong(f[11]);
      r.sys = Long.parseLong(f[12]);
      r.childUser = Long.parseLong(f[13]);
      r.childSys = Long.parseLong(f[14]);
      r.threads = Integer.parseInt(f[17]);
      r.start = Long.parseLong(f[19]);
      return r;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** schedstat：{在核上的纳秒, 等核的纳秒}；看不懂，或者内核没记（全是 0）返回 null */
  static long[] parseSchedstat(String s) {
    if (s == null) return null;
    String[] f = s.trim().split("\\s+");
    if (f.length < 2) return null;
    try {
      long run = Long.parseLong(f[0]), wait = Long.parseLong(f[1]);
      return run <= 0 && wait <= 0 ? null : new long[] {run, wait};
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** /proc/PID/status 里「key:」那一行的值，没有返回 null */
  static String statusField(String status, String key) {
    if (status == null) return null;
    for (int at = 0; at >= 0 && at < status.length(); ) {
      int nl = status.indexOf('\n', at), end = nl < 0 ? status.length() : nl;
      if (status.startsWith(key + ":", at)) return status.substring(at + key.length() + 1, end).trim();
      at = nl < 0 ? -1 : nl + 1;
    }
    return null;
  }

  /** /proc/PID/cgroup 里和调度有关的：控制器 → 路径（cpuset、cpu、schedtune，v2 那一行叫 cgroup）；读不到返回 null */
  static Map<String, String> parseCgroup(String s) {
    if (s == null) return null;
    Map<String, String> m = new LinkedHashMap<>();
    for (String l : s.split("\n")) {
      String[] f = l.split(":", 3);
      if (f.length < 3) continue;
      if (f[1].isEmpty()) {
        m.put("cgroup", f[2]);
        continue;
      }
      for (String c : f[1].split(",")) if (c.equals("cpuset") || c.equals("cpu") || c.equals("schedtune")) m.put(c, f[2]);
    }
    return m;
  }

  /** p 和虚拟机进程不一样的那几项；一样或读不到返回空串 */
  static String cgroupDiff(Map<String, String> vm, Map<String, String> p) {
    if (vm == null || p == null) return "";
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, String> e : p.entrySet())
      if (!e.getValue().equals(vm.get(e.getKey()))) sb.append('，').append(e.getKey()).append(' ').append(cut(e.getValue(), 50));
    return sb.toString();
  }

  /** 虚拟机进程自己和它的后代。没有虚拟机进程返回空表 */
  static Map<Integer, Stat> tree(Collection<Stat> all, int vmPid) {
    Map<Integer, Stat> by = new HashMap<>(), out = new LinkedHashMap<>();
    for (Stat s : all) by.put(s.pid, s);
    if (!by.containsKey(vmPid)) return out;
    for (Stat s : all) {
      Stat p = s;
      // 一层层往上找；快照不是一瞬间拍的，ppid 可能成环，限制层数
      for (int hop = 0; p != null && hop < 32; hop++) {
        if (p.pid == vmPid) {
          out.put(s.pid, s);
          break;
        }
        p = by.get(p.ppid);
      }
    }
    return out;
  }

  // ---------------------------------------------------------------- 两次之间的差

  /** 一个线程累计的：在核上、等核（纳秒；等核 -1 = 读不到） */
  static final class Thr {
    final int tid;
    final long run, wait;
    String comm = "?";

    Thr(int tid, long run, long wait) {
      this.tid = tid;
      this.run = run;
      this.wait = wait;
    }
  }

  /** 一次扫描的结果 */
  static final class Sample {
    double at;
    Map<Integer, Stat> procs = new HashMap<>();
    /** 进程 → 它的线程，只有最忙的两个有（多记一个：下次换它最忙时，减得出这一段的数） */
    Map<Integer, Threads> threads = new HashMap<>();
  }

  /** 一个进程的线程；all = 全读到了（没有超时） */
  static final class Threads {
    boolean all;
    final Map<Integer, Thr> by = new HashMap<>();
  }

  /** 一个进程（或线程）在一段时间里的用量，秒；wait -1 = 读不到 */
  static final class Use {
    Stat p;
    double user, sys, wait = -1;
    long majflt;
    String cores = "?", cgroup = "", swap = "?";

    double cpu() {
      return user + sys;
    }
  }

  private static boolean same(Stat a, Stat b) {
    return a != null && b != null && a.pid == b.pid && a.start == b.start;
  }

  /** 每个进程这一段用了多少，多的在前。before 是 null 或里面没有这个进程（或 pid 换了人）时，从进程开始算 */
  static List<Use> diff(Sample before, Sample now) {
    List<Use> out = new ArrayList<>();
    for (Stat s : now.procs.values()) {
      Stat o = before == null ? null : before.procs.get(s.pid);
      if (!same(o, s)) o = null;
      Use u = new Use();
      u.p = s;
      u.user = Math.max(0, s.user - (o == null ? 0 : o.user)) / 100.0;
      u.sys = Math.max(0, s.sys - (o == null ? 0 : o.sys)) / 100.0;
      u.majflt = Math.max(0, s.majflt - (o == null ? 0 : o.majflt));
      if (s.wait >= 0 && (o == null || o.wait >= 0)) u.wait = Math.max(0, s.wait - (o == null ? 0 : o.wait)) / 1e9;
      out.add(u);
    }
    Collections.sort(out, (a, b) -> a.cpu() != b.cpu() ? Double.compare(b.cpu(), a.cpu()) : Integer.compare(a.p.pid, b.p.pid));
    return out;
  }

  /**
   * 这一段里退出了的进程用的 {用户, 系统, 个数}：虚拟机进程收尸后它们的全部用量进了它的 cutime / cstime，减掉上次已经算过的。
   * 个数只数得到上次还在的（两次之间起了又退的数不到，但它们的用量算在里面）。
   */
  static double[] exited(Sample before, Sample now, int vmPid) {
    Stat v = now.procs.get(vmPid);
    if (v == null) return new double[3];
    long u = v.childUser, s = v.childSys;
    int n = 0;
    if (before != null) {
      Stat o = before.procs.get(vmPid);
      if (same(o, v)) {
        u -= o.childUser;
        s -= o.childSys;
      }
      for (Stat p : before.procs.values()) {
        if (same(p, now.procs.get(p.pid))) continue;
        n++;
        if (p.orphan) continue;  // 不归虚拟机进程收尸
        u -= p.user;
        s -= p.sys;
      }
    }
    return new double[] {Math.max(0, u) / 100.0, Math.max(0, s) / 100.0, n};
  }

  /** 上次就有这个进程，也读了它的线程，才能和上次比 */
  static boolean comparable(Sample before, Sample now, int pid) {
    if (before == null || !same(before.procs.get(pid), now.procs.get(pid))) return false;
    Threads t = before.threads.get(pid);
    return t != null && !t.by.isEmpty();
  }

  /** 这个进程的线程累计的就是这一段的，或者减得出来：上次还没有这个进程，或者上次也读了它的线程 */
  static boolean exact(Sample before, Sample now, int pid) {
    return before == null || !same(before.procs.get(pid), now.procs.get(pid)) || comparable(before, now, pid);
  }

  /** 这个进程的线程这一段用了多少（{@link #exact} 不成立时是从进程起累计的），多的在前 */
  static List<Thr> threadDiff(Sample before, Sample now, int pid) {
    boolean cmp = comparable(before, now, pid);
    List<Thr> out = new ArrayList<>();
    Threads cur = now.threads.get(pid);
    if (cur == null) return out;
    for (Thr t : cur.by.values()) {
      Thr o = cmp ? before.threads.get(pid).by.get(t.tid) : null;
      if (cmp && o == null && !before.threads.get(pid).all) continue;  // 上次没读到它（超时了），不知道这一段用了多少
      if (o != null && t.run < o.run) o = null;  // tid 换了人
      Thr d = new Thr(t.tid, t.run - (o == null ? 0 : o.run), t.wait < 0 ? -1 : Math.max(0, t.wait - (o == null || o.wait < 0 ? 0 : o.wait)));
      d.comm = t.comm;
      out.add(d);
    }
    Collections.sort(out, (a, b) -> a.run != b.run ? Long.compare(b.run, a.run) : Integer.compare(a.tid, b.tid));
    return out;
  }

  // ---------------------------------------------------------------- 排版

  /** 核频（kHz，-1 = 读不到）排成一行：数一样的相邻核合在一起；max 是现在允许的上限，hw 是硬件的上限，被压低了才写出来 */
  static String freqs(long[] cur, long[] max, long[] hw) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < cur.length; ) {
      int j = i;
      while (j + 1 < cur.length && cur[j + 1] == cur[i] && max[j + 1] == max[i] && hw[j + 1] == hw[i]) j++;
      if (cur[i] >= 0 || max[i] >= 0 || hw[i] >= 0) {
        long top = max[i] >= 0 ? max[i] : hw[i];
        sb.append(sb.length() > 0 ? "，" : "").append(i == j ? "核" + i : "核" + i + "-" + j).append(' ')
            .append(mhz(cur[i])).append('/').append(mhz(top));
        if (max[i] >= 0 && hw[i] > max[i]) sb.append("（硬件 ").append(mhz(hw[i])).append("）");
      }
      i = j + 1;
    }
    return sb.length() == 0 ? NO : sb.toString();
  }

  private static String mhz(long khz) {
    return khz < 0 ? "?" : String.valueOf(khz / 1000);
  }

  private static String sec(double v) {
    return v < 0 ? NO : String.format(Locale.ROOT, "%.1f", v);
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max) + "…";
  }

  /** 这些线程一共等核多久（秒）；没有线程、有的读不到是 -1 */
  private static double waitOf(List<Thr> threads) {
    if (threads == null || threads.isEmpty()) return -1;
    long w = 0;
    for (Thr t : threads) {
      if (t.wait < 0) return -1;
      w += t.wait;
    }
    return w / 1e9;
  }

  /**
   * 一段时间的几行字。threads 是最忙的一两个进程（uses 的头几个）的线程（已经排好、名字已填），空 = 读不到；
   * note 是「没扫完」之类的说明，可以是空串。
   */
  static String format(Sample before, Sample now, List<Use> uses, double[] exited, List<List<Thr>> threads, int vmPid, String vmCpuset, String freq, String note) {
    double from = before == null ? 0 : before.at, span = Math.max(0.1, now.at - from);
    double user = exited[0], sys = exited[1], wait = -1;
    int nThreads = 0, orphans = 0;
    for (int i = 0; i < uses.size(); i++) {
      Use u = uses.get(i);
      user += u.user;
      sys += u.sys;
      nThreads += u.p.threads;
      if (u.p.orphan) orphans++;
      double all = i < threads.size() && exact(before, now, u.p.pid) ? waitOf(threads.get(i)) : -1, w = all >= 0 ? all : u.wait;
      if (w >= 0) wait = Math.max(0, wait) + w;
    }
    StringBuilder sb = new StringBuilder(900);
    sb.append(String.format(Locale.ROOT, "全部进程 %.0f–%.0f 秒：%d 个，%d 个线程；CPU %.1f 秒（用户 %.1f，系统 %.1f），平均占 %.1f 个核；等核 %s 秒",
        from, now.at, uses.size(), nThreads, user + sys, user, sys, (user + sys) / span, sec(wait)));
    if (exited[2] > 0 || exited[0] + exited[1] >= 0.1) sb.append(String.format(Locale.ROOT, "；其中退出了的进程 %.1f 秒", exited[0] + exited[1]));
    if (orphans > 0) sb.append("；").append(orphans).append(" 个是孤儿（父进程是 1）");
    sb.append("；虚拟机进程的 cpuset ").append(vmCpuset).append(note);
    for (int i = 0; i < uses.size() && i < TOP_PROCS; i++) {
      Use u = uses.get(i);
      if (i > 0 && u.cpu() <= 0) break;
      double all = i < threads.size() ? waitOf(threads.get(i)) : -1;
      sb.append("\n    ").append(i + 1).append(") ").append(u.p.pid).append(u.p.pid == vmPid ? "（虚拟机主进程）" : u.p.orphan ? "（孤儿）" : "")
          .append(" 用户 ").append(sec(u.user)).append(" 系统 ").append(sec(u.sys)).append(" 等核 ").append(sec(all >= 0 ? all : u.wait))
          .append(all >= 0 && !exact(before, now, u.p.pid) ? "（从进程起）" : "").append("，").append(u.p.threads).append(" 线程，允许的核 ").append(u.cores).append(u.cgroup);
      if (i == 0) sb.append("，读盘缺页 ").append(u.majflt).append(" 次，换出 ").append(u.swap);
    }
    for (int k = 0; k < threads.size() && k < uses.size(); k++) {
      int pid = uses.get(k).p.pid;
      List<Thr> l = threads.get(k);
      sb.append('\n').append(k == 0 ? "    " : SECOND).append(pid).append(k == 0 ? " 最忙的线程" : " 的线程").append(exact(before, now, pid) ? "" : "（从进程起累计）").append("：");
      if (l.isEmpty()) sb.append(NO);
      for (int i = 0; i < l.size() && i < shown(k); i++) {
        Thr t = l.get(i);
        sb.append(i > 0 ? "；" : "").append(t.tid).append(' ').append(cut(t.comm, 16)).append(' ').append(sec(t.run / 1e9))
            .append(" 等核 ").append(sec(t.wait < 0 ? -1 : t.wait / 1e9));
      }
    }
    sb.append("\n    核频 MHz 此刻/上限：").append(freq);
    return sb.toString();
  }

  /** 第 k 忙的进程列几个线程 */
  private static int shown(int k) {
    return k == 0 ? TOP_THREADS : SECOND_THREADS;
  }

  /** 「123 kB」→「0 MB」；看不懂原样，没有返回「读不到」 */
  private static String swapText(String kb) {
    if (kb == null) return NO;
    int n = number(kb.replace("kB", "").trim());
    return n < 0 ? cut(kb, 20) : n / 1024 + " MB";
  }

  // ---------------------------------------------------------------- 读

  private final File proc, cpu;
  private final int vmPid;
  private final Clock clock;
  private final byte[] buf = new byte[8192];
  private Sample last;
  private long cpu0, wall0;
  /** 上面几个时限各放宽这么多毫秒：单元测试用（电脑再忙结果也一样），和只读一两次、不怕慢一点的 {@link #lap} */
  long slackMs;

  /** 扫描线程自己用掉的 CPU 毫秒数（安卓上是 SystemClock.currentThreadTimeMillis；这个类不依赖安卓，由调用方给） */
  interface Clock {
    long cpuMs();
  }

  HostProcs(int vmPid, Clock clock) {
    this(new File("/proc"), new File("/sys/devices/system/cpu"), vmPid, clock);
  }

  HostProcs(File proc, File cpu, int vmPid, Clock clock) {
    this.proc = proc;
    this.cpu = cpu;
    this.vmPid = vmPid;
    this.clock = clock;
  }

  /** 这次扫描用掉的 CPU 毫秒数 */
  private long used() {
    return clock.cpuMs() - cpu0;
  }

  private long wall() {
    return (System.nanoTime() - wall0) / 1000000;
  }

  /** CPU 用到 limit 毫秒了，或者墙上的时间太长了 */
  private boolean over(long limit) {
    return used() > limit + slackMs || wall() > WALL_MS + slackMs;
  }

  private Stat stat(String pid) {
    return parseStat(read(proc + "/" + pid + "/stat"));
  }

  /** /proc、/sys 的小文件：一次 read 就是全部；读不到返回 null。单元测试会换掉它 */
  String read(String path) {
    try (FileInputStream in = new FileInputStream(path)) {
      int n = in.read(buf);
      return n <= 0 ? null : new String(buf, 0, n, StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private long readLong(String path) {
    String s = read(path);
    try {
      return s == null ? -1 : Long.parseLong(s.trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static int number(String s) {
    if (s.isEmpty() || s.length() > 9) return -1;
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return -1;
    return Integer.parseInt(s);
  }

  /** 扫一遍，返回从上次到现在的几行字；at 是虚拟机起来后的秒数。第一次从 0 秒算起（虚拟机进程是那时才有的）。不抛异常 */
  String scan(double at) {
    try {
      return scan0(at);
    } catch (RuntimeException | OutOfMemoryError e) {
      return "全部进程：" + NO + "（" + e + "）";
    }
  }

  /**
   * 从上一次 lap() 到这一次，虚拟机全部进程一共用了多少秒 CPU；中途退出的、起了又退的都算（{@link #exited}）。第一次、读不到、
   * 或者进程一直在退出对不上账，返回 -1：宁可没有，也不给一个错的数。
   *
   * <p>不能拿「现在活着的进程加起来」两次相减：安卓空着的时候也会收掉缓存的 App，它一辈子的用量会从第二次里整个消失，结果偏小甚至是负的
   * （v135 安静的一分钟里 16.8 秒有 5.6 秒是退出了的进程的）。不和 {@link #scan} 共用一个对象：两个都改「上一次」。
   */
  double lap() {
    try {
      cpu0 = clock.cpuMs();
      wall0 = System.nanoTime();
      Sample before = last, now = null;
      for (int i = 0; i < 3 && now == null; i++) now = snapshot();
      last = now;
      if (before == null || now == null || !same(before.procs.get(vmPid), now.procs.get(vmPid))) return -1;
      double[] gone = exited(before, now, vmPid);
      double sum = gone[0] + gone[1];
      for (Use u : diff(before, now)) sum += u.cpu();
      return sum;
    } catch (RuntimeException | OutOfMemoryError e) {
      last = null;
      return -1;
    }
  }

  /** 只读各进程的用量；读不全、对不上账返回 null */
  private Sample snapshot() {
    String[] names = vmPid > 0 ? proc.list() : null;
    Stat vm = names == null ? null : stat(String.valueOf(vmPid));
    if (vm == null) return null;
    List<Stat> all = new ArrayList<>();
    all.add(vm);
    for (String n : names) {
      int pid = number(n);
      Stat s = pid < 0 || pid == vmPid ? null : stat(n);
      if (s != null) all.add(s);
      if (over(HARD_MS)) return null;
    }
    Sample now = new Sample();
    now.procs = tree(all, vmPid);
    addOrphans(all, vm, now.procs);
    return settle(vm, now.procs) ? now : null;
  }

  /** 一个进程自己到现在用的 CPU 毫秒数（全部线程，退出了的线程也在内）；pid 0 = 就是我们自己，读不到是 -1 */
  static long cpuMs(int pid) {
    try (FileInputStream in = new FileInputStream("/proc/" + (pid == 0 ? "self" : pid) + "/stat")) {
      byte[] b = new byte[1024];
      int n = in.read(b);
      Stat s = n <= 0 ? null : parseStat(new String(b, 0, n, StandardCharsets.UTF_8));
      return s == null ? -1 : (s.user + s.sys) * 10;
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  private String scan0(double at) {
    cpu0 = clock.cpuMs();
    wall0 = System.nanoTime();
    String[] names = vmPid > 0 ? proc.list() : null;
    if (names == null) return "全部进程：" + NO + (vmPid > 0 ? "（列不出 /proc）" : "（不知道虚拟机进程的 pid）");
    Stat vm = stat(String.valueOf(vmPid));
    if (vm == null) return "全部进程：" + NO + "虚拟机进程（" + vmPid + "）";
    List<Stat> all = new ArrayList<>();
    all.add(vm);
    for (String n : names) {
      int pid = number(n);
      if (pid < 0 || pid == vmPid) continue;
      Stat s = stat(n);
      if (s != null) all.add(s);
      // 下一次还和更早的那次比，不拿半份当基准
      if (over(HARD_MS)) return "全部进程：读得太慢，这次没扫完（CPU " + used() + " ms，一共 " + wall() + " ms，" + all.size() + " 个）";
    }
    Sample now = new Sample();
    now.at = at;
    now.procs = tree(all, vmPid);
    addOrphans(all, vm, now.procs);
    String note = settle(vm, now.procs) ? "" : "；进程退出得多，来不及核对，这次和下次「退出了的进程」可能不准";
    List<Stat> busy = new ArrayList<>(now.procs.values());
    Collections.sort(busy, (a, b) -> Long.compare(b.user + b.sys, a.user + a.sys));
    long stop = Math.max(WAIT_MS, used() + MIN_MS);
    for (Stat s : busy) {
      if (over(stop)) {
        note = "；读得慢，有的进程没读等核";
        break;
      }
      long[] r = parseSchedstat(read(proc + "/" + s.pid + "/schedstat"));
      if (r != null) s.wait = r[1];
    }
    List<Use> uses = diff(last, now);
    Map<String, String> vmGroup = parseCgroup(read(proc + "/" + vmPid + "/cgroup"));
    for (int i = 0; i < uses.size() && i < TOP_PROCS; i++) {
      Use u = uses.get(i);
      String st = read(proc + "/" + u.p.pid + "/status"), c = statusField(st, "Cpus_allowed_list");
      u.cores = c == null ? NO : cut(c, 30);
      u.swap = swapText(statusField(st, "VmSwap"));
      u.cgroup = u.p.pid == vmPid ? "" : cgroupDiff(vmGroup, parseCgroup(read(proc + "/" + u.p.pid + "/cgroup")));
    }
    String freq = readFreqs();
    List<List<Thr>> threads = new ArrayList<>();
    for (int k = 0; k < 2 && k < uses.size(); k++) {
      if (k > 0 && uses.get(k).cpu() <= 0) break;
      int pid = uses.get(k).p.pid;
      Threads t = readThreads(pid);
      now.threads.put(pid, t);
      if (!t.all && !t.by.isEmpty()) note += "；" + pid + " 的线程没读完";
      List<Thr> l = threadDiff(last, now, pid);
      for (int i = 0; i < l.size() && i < shown(k); i++) {
        String c = read(proc + "/" + pid + "/task/" + l.get(i).tid + "/comm");
        if (c != null) l.get(i).comm = c.trim();
      }
      threads.add(l);
    }
    String set = vmGroup == null ? NO : vmGroup.get("cpuset");
    note += "；扫描用了 CPU " + used() + " ms，一共 " + wall() + " ms";
    String out = format(last, now, uses, exited(last, now, vmPid), threads, vmPid, set == null ? "没有这一项" : cut(set, 50), freq, note);
    last = now;
    return out;
  }

  /**
   * 各进程的 stat 不是同一瞬间读的：读的这一会儿里退出的进程，用量可能既在自己那份里、又进了虚拟机进程的 cutime，或者两边都没有，
   * {@link #exited} 就会差出它一辈子的用量。所以再读一次虚拟机进程：cutime / cstime 没变就没有人退出；变了就把已经没了的去掉，
   * 用新的 cutime。上次在、这次没读到的再试一次：有时只是读失败了。
   *
   * <p>和读进程共用 HARD_MS / WALL_MS：到了就不再核对，返回 false。核对了几遍还有人在退出也是 false。
   */
  private boolean settle(Stat vm, Map<Integer, Stat> procs) {
    if (last != null) {
      for (Stat p : last.procs.values()) {
        if (procs.containsKey(p.pid)) continue;
        if (over(HARD_MS)) return false;
        Stat s = stat(String.valueOf(p.pid));
        if (!same(p, s)) continue;
        s.orphan = p.orphan;
        procs.put(s.pid, s);
      }
    }
    for (int round = 0; ; round++) {
      Stat v = stat(String.valueOf(vmPid));
      if (!same(vm, v) || (v.childUser == vm.childUser && v.childSys == vm.childSys)) return true;
      if (round == 3 || over(HARD_MS)) return false;
      vm.childUser = v.childUser;
      vm.childSys = v.childSys;
      for (Iterator<Stat> it = procs.values().iterator(); it.hasNext(); ) {
        Stat p = it.next();
        if (over(HARD_MS)) return false;
        if (p != vm && !same(p, stat(String.valueOf(p.pid)))) it.remove();
      }
    }
  }

  /** 父进程是 1、名字和虚拟机的进程一样、uid 也一样的：主进程线程退出时留下的，或者上一台没死干净的 */
  private void addOrphans(List<Stat> all, Stat vm, Map<Integer, Stat> out) {
    HashSet<String> comms = new HashSet<>();
    for (Stat s : out.values()) comms.add(s.comm);
    String uid = null;
    for (Stat s : all) {
      if (s.ppid != 1 || out.containsKey(s.pid) || !comms.contains(s.comm)) continue;
      if (uid == null) uid = statusField(read(proc + "/" + vm.pid + "/status"), "Uid");
      if (uid == null || !uid.equals(statusField(read(proc + "/" + s.pid + "/status"), "Uid"))) continue;
      s.orphan = true;
      out.put(s.pid, s);
    }
  }

  /** 一个进程的线程：每个只读 schedstat 一个文件（名字挑出来以后再读）；没有 schedstat 就读 stat，那样没有等核 */
  private Threads readThreads(int pid) {
    Threads out = new Threads();
    String dir = proc + "/" + pid + "/task/";
    String[] tids = new File(dir).list();
    if (tids == null) return out;
    boolean sched = parseSchedstat(read(dir + pid + "/schedstat")) != null;
    long stop = Math.max(THREAD_MS, used() + MIN_MS);
    for (String n : tids) {
      int tid = number(n);
      if (tid < 0) continue;
      if (over(stop)) return out;
      if (sched) {
        long[] r = parseSchedstat(read(dir + n + "/schedstat"));
        if (r != null) out.by.put(tid, new Thr(tid, r[0], r[1]));
      } else {
        Stat s = parseStat(read(dir + n + "/stat"));
        if (s != null) out.by.put(tid, new Thr(tid, (s.user + s.sys) * 10_000_000L, -1));
      }
    }
    out.all = true;
    return out;
  }

  private String readFreqs() {
    int n = 0;
    while (n < MAX_CORES && new File(cpu, "cpu" + n).exists()) n++;
    long[] cur = new long[n], max = new long[n], hw = new long[n];
    for (int i = 0; i < n; i++) {
      String d = cpu + "/cpu" + i + "/cpufreq/";
      cur[i] = readLong(d + "scaling_cur_freq");
      max[i] = readLong(d + "scaling_max_freq");
      hw[i] = readLong(d + "cpuinfo_max_freq");
    }
    return freqs(cur, max, hw);
  }
}
