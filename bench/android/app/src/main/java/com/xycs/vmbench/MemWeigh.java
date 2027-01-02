package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 照手机自带清理的算法，量整个 App（主进程、虚拟机和它借用的每一个进程）一共占多少内存，给 {@link MemCap} 用。
 *
 * <p>手机怎么算（反编译同型号公开系统里的清理程序查实）：同一个应用的进程一个一个问 PSS，加起来。一个进程的 PSS 是
 * /proc/PID/smaps_rollup 里的 Pss + SwapPss，再加显卡驱动记在它名下的显存。所以这里读的是同一个文件、同一种加法。
 * v182 只算「虚拟机的内存 + App 自己 + 显存 370」，少算了直接映射的系统文件和借用进程，真机上推算 4900 就被关了。
 *
 * <p>贵不贵：内核要走遍每个进程的页表，一百多个进程估计零点几秒（没在手机上量过，用了多久写进日志）。所以不跟着 {@link MemFlow} 每 2 秒来一次，
 * 放在单独的低优先级线程里，隔 {@link #gap} 才一次；平时只看便宜的数：虚拟机要走了多少（一次 stat），别的按上一次量的算。
 */
class MemWeigh {
  /** 还没量到以前先这样算，宁可多算。显存：v182 真机直通 500，兼容图形没有单独的数；文件：直接映射的系统文件、各种库 */
  static final int GPU = 500, GPU_SOFT = 250, FILES = 350, APP_LEAST = 330;
  /** 开机头这么久应用一个接一个起来，量得密 */
  static final long EARLY_MS = 180_000, EARLY_GAP = 12_000, NEAR_GAP = 20_000, GAP = 60_000;
  /** 量一次用了多久，至少歇它的这么多倍 */
  static final int SHARE = 60;

  /** 量到的一次，MB */
  static final class Now {
    long anon, file, shmem, swap;
    /** 有几个进程、几个读不到、用了多少毫秒、那时虚拟机要走了多少、App 自己按便宜的办法算是多少、显卡驱动记在 App 名下的显存（不知道是 -1） */
    int procs, missed;
    long ms, held, app, gfx = -1;
    /** 显卡驱动记在虚拟机名下的显存，手机的驱动肯让看才有；不知道是 -1 */
    long kgsl = -1;

    /** 不是虚拟机内存的那些，不含显存。手机把虚拟机的内存压走时 shmem 会比 held 小，那一截随时回来，不减 */
    long rest() {
      return anon + file + swap + Math.max(0, shmem - held);
    }

    /** 量全了：读不到的进程不多，虚拟机的内存也看见了一大半（手机会压走一截）。不全的时候加出来的偏少，当真了会多给虚拟机，照样被关 */
    boolean whole() {
      return missed * 8 <= procs && shmem * 3 >= held;
    }

    /** 写进日志的一行，证实用：量一次要多久、几样各多少 */
    String line() {
      return String.format(Locale.ROOT, "%d 个进程%s，用了 %d 毫秒：匿名 %d 文件 %d 共享 %d（虚拟机要走 %d）换出 %d，App 显存 %s%s%s", procs, missed > 0 ? "（" + missed + " 个读不到）" : "", ms,
          anon, file, shmem, held, swap, gfx < 0 ? "?" : String.valueOf(gfx), kgsl < 0 ? "" : "，驱动记在虚拟机名下 " + kgsl, whole() ? "" : "；没量全，先不用");
    }
  }

  private final File proc, sys;

  MemWeigh(File proc, File sys) {
    this.proc = proc;
    this.sys = sys;
  }

  /** App 自己有多少显存，MB；要问系统服务，单元测试会换掉。不知道是 -1 */
  long graphics() {
    android.os.Debug.MemoryInfo m = new android.os.Debug.MemoryInfo();
    android.os.Debug.getMemoryInfo(m);
    String s = m.getMemoryStat("summary.graphics");
    return s == null ? -1 : Long.parseLong(s) / 1024;
  }

  long nano() {
    return System.nanoTime();
  }

  /** 量一次。held = 虚拟机现在要走了多少 */
  Now weigh(int vmPid, long held) {
    String[] l = proc.list();  // 别的应用的进程安卓不让看，列出来的都是自己的
    if (l == null) return null;
    long t = nano();
    Now n = new Now();
    long[] kb = new long[4];
    for (String s : l) {
      if (!s.matches("\\d{1,9}")) continue;
      int r = rollup(new File(proc, s + "/smaps_rollup"), kb);
      if (r > 0) n.procs++;
      else if (r < 0 && new File(proc, s).exists()) n.missed++;  // 刚退出的不算读不到
    }
    if (n.procs == 0) return null;
    n.anon = kb[0] >> 10;
    n.file = kb[1] >> 10;
    n.shmem = kb[2] >> 10;
    n.swap = kb[3] >> 10;
    n.held = Math.max(0, held);
    n.app = MemCap.app(proc);
    try {
      n.gfx = graphics();
    } catch (RuntimeException | LinkageError e) {
      n.gfx = -1;
    }
    n.kgsl = kgsl(vmPid);
    n.ms = (nano() - t) / 1_000_000;
    return n;
  }

  /** 把一个进程的加进去：匿名、文件、共享、换出去的，KB。1 = 读到了，0 = 没有内存（内核线程、僵尸），-1 = 读不到 */
  static int rollup(File f, long[] sum) {
    try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.US_ASCII), 2048)) {
      long pss = 0, anon = -1, file = 0, shmem = 0, swap = 0;
      boolean any = false;
      for (String s; (s = r.readLine()) != null; ) {
        int c = s.indexOf(':');
        if (c <= 0 || !s.endsWith("kB")) continue;
        any = true;
        switch (s.substring(0, c)) {
          case "Pss": pss = kb(s, c); break;
          case "Pss_Anon": anon = kb(s, c); break;
          case "Pss_File": file = kb(s, c); break;
          case "Pss_Shmem": shmem = kb(s, c); break;
          case "SwapPss": swap = kb(s, c); break;
          default:
        }
      }
      if (!any) return 0;
      if (anon < 0) shmem = pss;  // 老内核不分：都当共享的，多出虚拟机内存的那一截照样算
      sum[0] += Math.max(0, anon);
      sum[1] += file;
      sum[2] += shmem;
      sum[3] += swap;
      return 1;
    } catch (IOException | NumberFormatException e) {
      return -1;
    }
  }

  private static long kb(String s, int colon) {
    return Long.parseLong(s.substring(colon + 1, s.length() - 2).trim());
  }

  /** 高通驱动按进程记的账，手机就是从这里数的；多半不让应用看 */
  private long kgsl(int pid) {
    long sum = 0;
    for (String k : new String[] {"gpumem_mapped", "gpumem_unmapped", "imported_mem"}) {
      try (FileInputStream in = new FileInputStream(new File(sys, "class/kgsl/kgsl/proc/" + pid + "/" + k))) {
        byte[] b = new byte[32];
        int n = in.read(b);
        sum += Long.parseLong(new String(b, 0, Math.max(0, n), StandardCharsets.US_ASCII).trim());
      } catch (IOException | RuntimeException e) {
        return -1;
      }
    }
    return sum >> 20;
  }

  /** 量完 n 以后多久再量。t = 开机以来的毫秒，near = 离线不远 */
  static long gap(Now n, long t, boolean near) {
    return Math.max(t < EARLY_MS ? EARLY_GAP : near ? NEAR_GAP : GAP, n == null ? 0 : n.ms * SHARE);
  }

  /** 虚拟机内存以外的一共算多少 */
  static final class Rest {
    final long mb, app, gpu, files;
    /** 量过了，不是估的；几个进程 */
    final boolean sure;
    final int procs;

    Rest(long app, long gpu, long files, boolean sure, int procs) {
      this.app = app;
      this.gpu = gpu;
      this.files = files;
      this.sure = sure;
      this.procs = procs;
      mb = app + gpu + files;
    }

    /** 日志里的样子 */
    String text() {
      return "App " + app + " 显存 " + gpu + " 文件等 " + files + (sure ? "，" + procs + " 个进程" : "，估的");
    }
  }

  /** n = 上一次量的（null = 还没有），app = App 自己现在便宜的那个数，vmGpu = 虚拟机的内核说它要了多少显存（不知道是 -1），direct = 直通 */
  static Rest rest(Now n, long app, long vmGpu, boolean direct) {
    long a = Math.max(app, 0);
    if (n == null || !n.whole()) return new Rest(Math.max(a, APP_LEAST), direct ? Math.max(GPU, vmGpu) : GPU_SOFT, FILES, false, 0);
    long gpu = Math.max(n.gfx, 0);
    if (direct) gpu += n.kgsl >= 0 ? Math.max(n.kgsl, vmGpu) : vmGpu >= 0 ? vmGpu : GPU;
    else if (n.gfx <= 0) gpu = GPU_SOFT;
    // 量过以后 App 自己又多了的，马上算上；少了的等下一次量
    long then = Math.max(n.app, 0), grown = Math.max(0, a - then);
    return new Rest(Math.min(then, n.rest()) + grown, gpu, Math.max(0, n.rest() - then), true, n.procs);
  }

}
