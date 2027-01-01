package com.xycs.vmbench;

import android.system.Os;
import android.system.StructStat;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 手机还剩多少内存、虚拟机要走了多少、这一段从手机的存储或压缩交换读回来几次，一行字：{@link HostWatch} 每分钟和系统提醒收内存时写进日志。
 *
 * <p>App 被杀的时候什么都来不及写，只有事先记下的能说明是不是内存不够。
 */
class PhoneMem {
  /**
   * 虚拟机的内存是主进程里的一个 memfd（内核补丁 0001），名字是这个。它的文件块数是虚拟机要走了多少，不是现在占着手机多少：
   * 手机把其中的页压进交换区时块数不减（mm/shmem.c 只加 swapped）。进程的 VmSwap 也不含共享内存，压走了多少哪里都看不到，
   * 能看的是它回头读了几次（{@link #majflt}）。
   */
  private static final String MEMFD = "uml-physmem";
  /** 线程的栈（内核补丁 0220，um_stackwin=1 才有）：也是虚拟机要走的，文件有 1 GB 大但多半是空的，只算有的那些块。它比上面那个先建好 */
  private static final String STACKS = "um-stacks";

  private final File proc;
  private final int vmPid;
  /** 找到过就不再找 */
  private String fd, stacks;
  /** 两行之间不到这么多毫秒就不数读盘缺页：系统提醒收内存的行会插进来，几秒里的次数看不出什么 */
  static final long FAULT_MS = 20_000;
  /** 上次数读盘缺页时主进程的样子、那是什么时候；null = 还没数过 */
  private HostProcs.Stat was;
  private long wasAt;

  PhoneMem(int vmPid) {
    this(new File("/proc"), vmPid);
  }

  PhoneMem(File proc, int vmPid) {
    this.proc = proc;
    this.vmPid = vmPid;
  }

  /** 这个文件要走了的字节（含被压走的）、一共多大；单元测试会换掉 */
  long[] sizes(String path) throws Exception {
    StructStat s = Os.stat(path);
    return new long[] {s.st_blocks * 512, s.st_size};
  }

  String link(String path) throws Exception {
    return Os.readlink(path);
  }

  /** 两个文件合起来：{要走了, 一共能要的}。栈占多少不定，「一共」里算现在有的 */
  private long[] both() throws Exception {
    long[] v = sizes(fd);
    if (stacks == null) return v;
    long s = sizes(stacks)[0];
    return new long[] {v[0] + s, v[1] + s};
  }

  /** {要走了, 一共}，字节；读不到是 null */
  private long[] vm() {
    if (vmPid <= 0) return null;
    String dir = proc + "/" + vmPid + "/fd";
    try {
      if (fd != null) return both();
    } catch (Exception | LinkageError e) {
      return null;  // 虚拟机停了
    }
    String[] l = new File(dir).list();
    if (l == null) return null;
    String ram = null, st = null;
    for (String n : l) {
      try {
        String to = link(dir + "/" + n);
        if (to.contains(MEMFD)) ram = dir + "/" + n;
        else if (to.contains(STACKS)) st = dir + "/" + n;
      } catch (Exception | LinkageError ignored) {
        // 刚关掉的，或者不让看
      }
    }
    if (ram == null) return null;
    fd = ram;
    stacks = st;
    try {
      return both();
    } catch (Exception | LinkageError e) {
      fd = null;  // 下次再找
      return null;
    }
  }

  /** 虚拟机要走了多少 MB，被手机压走的也算在里面；读不到是 -1 */
  long heldMb() {
    long[] v = vm();
    return v == null ? -1 : v[0] >> 20;
  }

  /** 手机可用的 MB（MemAvailable）；读不到是 -1。只读一个文件，不经过系统服务 */
  static long availMb(File proc) {
    try (FileInputStream in = new FileInputStream(new File(proc, "meminfo"))) {
      byte[] b = new byte[256];  // 它在第三行
      int n = in.read(b);
      String v = n <= 0 ? null : HostProcs.statusField(new String(b, 0, n, StandardCharsets.US_ASCII), "MemAvailable");
      return v == null ? -1 : Long.parseLong(v.replace("kB", "").trim()) / 1024;
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  /**
   * 这个进程从起来到现在的读盘缺页（要从存储或压缩交换读回来的；/proc/PID/stat 第 12 项）；读不到是 -1。只读一个小文件。
   * 同址模式下客户机的活在借用进程里，它们自己的缺页不在主进程的数里：主进程的数是下限。
   */
  static long majflt(File proc, int pid) {
    HostProcs.Stat s = stat(proc, pid);
    return s == null ? -1 : s.majflt;
  }

  private static HostProcs.Stat stat(File proc, int pid) {
    return pid <= 0 ? null : HostProcs.parseStat(read(proc + "/" + pid + "/stat"));
  }

  private static String read(String path) {
    try (FileInputStream in = new FileInputStream(path)) {
      byte[] b = new byte[8192];
      int n = in.read(b);
      return n <= 0 ? null : new String(b, 0, n, StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private static String mb(String text, String key) {
    String v = HostProcs.statusField(text, key);
    try {
      return v == null ? "?" : String.valueOf(Long.parseLong(v.replace("kB", "").trim()) / 1024);
    } catch (NumberFormatException e) {
      return "?";
    }
  }

  /** 单调钟，毫秒；单元测试会换掉 */
  long now() {
    return System.nanoTime() / 1_000_000;
  }

  /** 从上次数到这次，虚拟机主进程多了几次读盘缺页。头一次、进程换了没得比，不写；{@link LogDigest.Mem} 认这一句 */
  private String faults() {
    HostProcs.Stat s = stat(proc, vmPid);
    if (s == null) return was == null ? "" : "；读盘缺页 读不到";
    long at = now(), ms = at - wasAt;
    boolean same = was != null && was.start == s.start;
    if (same && ms < FAULT_MS) return "";
    long n = same ? Math.max(0, s.majflt - was.majflt) : 0;
    was = s;
    wasAt = at;
    return same ? String.format(Locale.ROOT, "；%s%d 次（%d 秒，每秒 %d）", LogDigest.FAULTS, n, Math.round(ms / 1000.0), Math.round(n * 1000.0 / ms)) : "";
  }

  /** importance 是 App 进程现在的重要性。不抛异常 */
  String line(int importance) {
    String m = read(proc + "/meminfo");
    StringBuilder b = new StringBuilder("可用 ").append(mb(m, "MemAvailable")).append(" MB / 共 ").append(mb(m, "MemTotal")).append(" MB，交换区剩 ")
        .append(mb(m, "SwapFree")).append(" / ").append(mb(m, "SwapTotal")).append(" MB；");
    long[] v = vm();
    if (v != null) b.append(String.format(Locale.ROOT, "虚拟机要走了 %d MB（给了 %d MB，被手机压走的也算）", v[0] >> 20, v[1] >> 20));
    else b.append("虚拟机主进程占 ").append(mb(read(proc + "/" + vmPid + "/status"), "VmRSS")).append(" MB");
    return b.append(faults()).append("；App ").append(importance == 100 ? "在前台" : importance == 125 ? "在后台，有前台服务" : "重要性 " + importance).toString();
  }

  /** onLowMemory：手机发给所有应用的一句，不是 onTrimMemory 的哪个级别，也没说轮到谁 */
  static final String LOW = LogDigest.LOW + "，发给所有应用的，不是单说我们）；";

  /** onTrimMemory 的级别是什么意思（安卓 14 起只剩 20 和 40） */
  @SuppressWarnings("deprecation")
  static String trim(int level) {
    String t = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE ? "在后台、内存很紧，排在很前面"
        : level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ? "内存不够，在后台排到中间了"
        : level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ? "已经排进可以清理的后台"
        : level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ? LogDigest.HIDDEN
        : level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ? "内存非常紧"
        : level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ? "内存紧" : "内存有点紧";
    return LogDigest.TRIM + "收内存（" + level + "，" + t + "）；";
  }

  /** 写进日志的样子 */
  static String log(double at, String text) {
    return String.format(Locale.ROOT, "[%6.1f] %s%s", at, LogDigest.MEM, text);
  }
}
