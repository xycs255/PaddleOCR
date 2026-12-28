package com.xycs.vmbench;

import android.system.Os;
import android.system.StructStat;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 手机还剩多少内存、虚拟机占了多少，一行字：{@link HostWatch} 每分钟和系统提醒收内存时写进日志。
 *
 * <p>App 被杀的时候什么都来不及写，只有事先记下的能说明是不是内存不够。
 */
class PhoneMem {
  /** 虚拟机的内存是主进程里的一个 memfd（内核补丁 0001），名字是这个。它现在占着多少页就是虚拟机真的要走了多少 */
  private static final String MEMFD = "uml-physmem";

  private final File proc;
  private final int vmPid;
  /** 找到过就不再找 */
  private String fd;

  PhoneMem(int vmPid) {
    this(new File("/proc"), vmPid);
  }

  PhoneMem(File proc, int vmPid) {
    this.proc = proc;
    this.vmPid = vmPid;
  }

  /** 这个文件现在占着的字节、一共多大；单元测试会换掉 */
  long[] sizes(String path) throws Exception {
    StructStat s = Os.stat(path);
    return new long[] {s.st_blocks * 512, s.st_size};
  }

  String link(String path) throws Exception {
    return Os.readlink(path);
  }

  /** {占着, 一共}，字节；读不到是 null */
  private long[] vm() {
    if (vmPid <= 0) return null;
    String dir = proc + "/" + vmPid + "/fd";
    try {
      if (fd != null) return sizes(fd);
    } catch (Exception | LinkageError e) {
      return null;  // 虚拟机停了
    }
    String[] l = new File(dir).list();
    if (l == null) return null;
    for (String n : l) {
      try {
        if (!link(dir + "/" + n).contains(MEMFD)) continue;
        long[] v = sizes(dir + "/" + n);
        fd = dir + "/" + n;
        return v;
      } catch (Exception | LinkageError ignored) {
        // 刚关掉的，或者不让看
      }
    }
    return null;
  }

  /** 虚拟机现在占着多少 MB；读不到是 -1 */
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

  /** 进程从起来到现在读盘缺页几次（/proc/[pid]/stat 第 12 项）：内存被压走了、映射的文件要重读，都算。读不到是 -1 */
  static long majflt(File proc, int pid) {
    if (pid <= 0) return -1;
    try (FileInputStream in = new FileInputStream(new File(proc, pid + "/stat"))) {
      byte[] b = new byte[1024];
      int n = in.read(b);
      String s = n <= 0 ? "" : new String(b, 0, n, StandardCharsets.UTF_8);
      return Long.parseLong(s.substring(s.lastIndexOf(')') + 2).split(" ")[9]);  // 括号里是名字，可能有空格；后面从第 3 项起
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  private String read(String path) {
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

  /** importance 是 App 进程现在的重要性。不抛异常 */
  String line(int importance) {
    String m = read(proc + "/meminfo");
    StringBuilder b = new StringBuilder("可用 ").append(mb(m, "MemAvailable")).append(" MB / 共 ").append(mb(m, "MemTotal")).append(" MB，交换区剩 ")
        .append(mb(m, "SwapFree")).append(" / ").append(mb(m, "SwapTotal")).append(" MB；");
    long[] v = vm();
    if (v != null) b.append(String.format(Locale.ROOT, "虚拟机占 %d MB（给了 %d MB）", v[0] >> 20, v[1] >> 20));
    else b.append("虚拟机主进程占 ").append(mb(read(proc + "/" + vmPid + "/status"), "VmRSS")).append(" MB");
    return b.append("；App ").append(importance == 100 ? "在前台" : importance == 125 ? "在后台，有前台服务" : "重要性 " + importance).toString();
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
