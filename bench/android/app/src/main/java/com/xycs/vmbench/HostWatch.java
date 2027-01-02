package com.xycs.vmbench;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 虚拟机运行期间的「宿主状态」记录：App 前后台、亮灭屏、省电/Doze、发热，
 * 外加一个每秒一次的心跳线程，量「这个进程被晾了多久」。
 *
 * 为什么要有：有的开机日志里内核和 vmnet 整段沉默几十秒到几分钟，用户一回到 App 才继续。
 * 日志时间戳是单调时钟，休眠（suspend）不会在上面留下空档，所以空档是进程被冻结或被限速了，
 * 光看日志分不出是哪一种。这里把「当时手机在干什么」和「调度延迟」记下来，放进诊断摘要的「宿主状态」一段。
 *
 * 同时持有一个 PARTIAL_WAKE_LOCK：防止息屏后 CPU 休眠把整台虚拟机停住。
 * 记录只放内存，不写进 last.log（不然会填平日志里的空档，空档正是要找的东西）。例外是每分钟一行的 {@link PhoneMem}：
 * App 被杀以后内存里的都没了，只有它留得下来；做摘要时认得出来，不算进空档。
 *
 * 开机后第 20、40、60 秒和之后每分钟，还用 {@link HostProcs} 把虚拟机的全部宿主进程扫一遍：CPU 花在哪个进程、等核等了多久。
 * 扫描的结果每次都写进完整日志（{@link LogDigest#scanLog}；做摘要时认得出来，不算进空档），内存里只留一部分。
 */
final class HostWatch {
  private static final int MAX_LINES = 160;
  private static final Object LOCK = new Object();
  private static final ArrayList<String> lines = new ArrayList<>();
  /** 进程扫描（一次一条，里面有换行）：开机那几分钟的都留着，后面的只留最近几次。和 lines 分开放，免得互相挤掉 */
  private static final ArrayList<String> scans = new ArrayList<>();
  private static final int HEAD_SCANS = 10, TAIL_SCANS = 4;
  /** 一共扫了几次（scans 里中间的可能丢了） */
  private static int scanTotal;
  /** 「宿主状态」一段里给进程扫描的字数（开机慢的那次放在「开机慢在哪」里，这里就不放了） */
  private static final int SCAN_BUDGET = 1800;
  private static Session cur;

  private HostWatch() {}

  /** 往完整日志里写一行 */
  interface Sink {
    void line(String l);

    /** 把攒着的写到文件里：App 随时可能被杀，没写出去的就丢了 */
    default void flush() {}
  }

  /** 开始记录。t0 是虚拟机进程启动时的 System.nanoTime()，和日志里 [ 秒数 ] 同一个起点；log 收进程扫描 */
  static void start(Context ctx, long t0, int vmPid, Sink log) {
    stop();
    synchronized (LOCK) {
      lines.clear();
      scans.clear();
      scanTotal = 0;
      cur = new Session(ctx.getApplicationContext(), t0, vmPid, log);
      cur.begin();
    }
  }

  static void stop() {
    Session s;
    synchronized (LOCK) {
      s = cur;
      cur = null;
    }
    if (s != null) s.end();
  }

  /** 给诊断摘要用：整段文字，没有记录就返回 null。withScans = 带上进程扫描（「开机慢在哪」里已经有了就不用再放） */
  static String section(boolean withScans) {
    synchronized (LOCK) {
      if (lines.isEmpty()) return null;
      StringBuilder sb = new StringBuilder("==宿主状态==\n"
          + "（App 前后台、亮灭屏、省电模式、发热，外加每秒心跳：STALL 表示这个进程有那么久没被调度，"
          + "单调钟和开机钟都涨 = 进程被冻结/限速，只有开机钟涨 = 手机休眠过）\n");
      for (String l : lines) sb.append(l).append('\n');
      if (withScans && !scans.isEmpty()) {
        sb.append("进程扫描，共 ").append(scanTotal).append(" 次");
        if (scanTotal > scans.size()) sb.append("（中间的 ").append(scanTotal - scans.size()).append(" 次只在完整日志里）");
        sb.append(HostProcs.LEGEND).append('\n');
        for (String l : LogDigest.pick(scans, SCAN_BUDGET)) sb.append(l).append('\n');
      }
      return sb.toString();
    }
  }

  /** 现在的发热等级（PowerManager.getCurrentThermalStatus，0 = 正常，3 以上开始限速）；没有记录会话或读不到返回 "?" */
  static String thermalNow() {
    Session s;
    synchronized (LOCK) {
      s = cur;
    }
    try {
      if (s != null && s.pm != null && Build.VERSION.SDK_INT >= 29) return String.valueOf(s.pm.getCurrentThermalStatus());
    } catch (Exception ignored) {
    }
    return "?";
  }

  /** 进程扫描的副本，给「开机慢在哪」用 */
  static List<String> procScans() {
    synchronized (LOCK) {
      return new ArrayList<>(scans);
    }
  }

  /** 一共扫了几次：{@link #procScans} 里可能少了中间的 */
  static int scanTotal() {
    synchronized (LOCK) {
      return scanTotal;
    }
  }

  static void addScan(String l) {
    synchronized (LOCK) {
      scanTotal++;
      if (scans.size() >= HEAD_SCANS + TAIL_SCANS) scans.remove(HEAD_SCANS);
      scans.add(l);
    }
  }

  /** 这一次心跳要不要扫进程：第 20、40 秒各一次（错过了就晚点补一次，不连着扫两次），60 秒起跟着每分钟小结 */
  static boolean scanDue(double sec, double lastScan, boolean minute) {
    if (minute) return true;
    return (sec >= 20 && lastScan < 20) || (sec >= 40 && lastScan < 40);
  }

  /** 别处发生的、和手机有关的事，也记进「宿主状态」 */
  static void event(String what) {
    Session s;
    synchronized (LOCK) {
      s = cur;
    }
    if (s != null) s.ev(what);
  }

  private static void add(String l) {
    synchronized (LOCK) {
      if (lines.size() >= MAX_LINES) lines.remove(MAX_LINES / 4); // 开头几行（起始状态）留着，丢中间旧的
      lines.add(l);
    }
  }

  private static final class Session {
    final Context ctx;
    final long t0;
    final int vmPid;
    final Sink log;
    volatile boolean running = true;
    int started; // 可见的 Activity 数（> 0 = 前台）
    boolean fg;
    PowerManager pm;
    PowerManager.WakeLock wl;
    Thread beat;
    BroadcastReceiver rx;
    Application.ActivityLifecycleCallbacks cb;
    android.content.ComponentCallbacks2 trim;
    PhoneMem mem;
    /** 不是 onTrimMemory 的哪一级：不能当 80 记，那一级说的是我们自己快轮到了 */
    static final int LOW_MEMORY = -1;
    int lastTrim;
    long lastTrimAt;

    Session(Context ctx, long t0, int vmPid, Sink log) {
      this.log = log;
      this.ctx = ctx;
      this.t0 = t0;
      this.vmPid = vmPid;
    }

    String t() {
      return String.format(Locale.ROOT, "%6.1f", (System.nanoTime() - t0) / 1e9);
    }

    void ev(String what) {
      add("host " + t() + "  " + what);
    }

    /** 前后台换了：last.log 里也记一行，摘要靠它看出停住的那一下是不是手机暂停了我们（{@link KernelStalls}） */
    void front(boolean yes) {
      double at = (System.nanoTime() - t0) / 1e9;
      ev(yes ? "App 回到前台" : "App 退到后台");
      if (running) log.line(LogDigest.frontLog(at, yes));
    }

    /** 写一行手机内存（{@link PhoneMem}）；几个线程都会来 */
    synchronized void memLine(String why) {
      android.app.ActivityManager.RunningAppProcessInfo me = new android.app.ActivityManager.RunningAppProcessInfo();
      android.app.ActivityManager.getMyMemoryState(me);
      if (!running) return;
      log.line(PhoneMem.log((System.nanoTime() - t0) / 1e9, why + mem.line(me.importance)));
      log.flush();
    }

    /** 同一个级别 10 秒里只记一次：反复切前后台会一直来 */
    synchronized void onTrim(int level) {
      long now = System.nanoTime();
      if (level == lastTrim && now - lastTrimAt < 10_000_000_000L) return;
      lastTrim = level;
      lastTrimAt = now;
      memLine(level == LOW_MEMORY ? PhoneMem.LOW : PhoneMem.trim(level));
    }

    String state() {
      StringBuilder sb = new StringBuilder();
      try {
        android.app.ActivityManager.RunningAppProcessInfo info = new android.app.ActivityManager.RunningAppProcessInfo();
        android.app.ActivityManager.getMyMemoryState(info);
        sb.append(info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE ? "前台" : "后台")
            .append("（进程重要性 ").append(info.importance).append("，100=前台 125=前台服务 200=可见 300=服务 400=缓存）");
        sb.append(pm.isInteractive() ? "，亮屏" : "，息屏");
        sb.append(pm.isPowerSaveMode() ? "，省电模式" : "");
        sb.append(pm.isDeviceIdleMode() ? "，Doze" : "");
        if (Build.VERSION.SDK_INT >= 29) sb.append("，发热等级 ").append(pm.getCurrentThermalStatus());
        sb.append("，前台服务：").append(VmService.note);
        sb.append(wl != null && wl.isHeld() ? "，WakeLock 持有" : "，WakeLock 未持有");
      } catch (Exception e) {
        sb.append("（读状态失败 ").append(e).append("）");
      }
      return sb.toString();
    }

    void begin() {
      pm = ctx.getSystemService(PowerManager.class);
      try {
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vmbench:vm");
        wl.setReferenceCounted(false);
        wl.acquire(6 * 3600_000L); // 带超时：进程死了系统会自己放，这个是兜底
      } catch (Exception e) {
        wl = null;
        ev("WakeLock 拿不到：" + e);
      }
      ev("开始：" + state() + "，cgroup " + cgroup() + "，" + memLimit() + "；App " + cpus(0) + "；虚拟机 " + cpus(vmPid));
      try {
        cb = new Application.ActivityLifecycleCallbacks() {
          public void onActivityStarted(Activity a) {
            if (started++ == 0) {
              fg = true;
              front(true);
            }
          }

          public void onActivityStopped(Activity a) {
            if (--started <= 0) {
              started = 0;
              fg = false;
              front(false);
            }
          }

          public void onActivityCreated(Activity a, Bundle b) {}
          public void onActivityResumed(Activity a) {}
          public void onActivityPaused(Activity a) {}
          public void onActivitySaveInstanceState(Activity a, Bundle b) {}
          public void onActivityDestroyed(Activity a) {}
        };
        ((Application) ctx).registerActivityLifecycleCallbacks(cb);
      } catch (Exception e) {
        cb = null;
      }
      try {
        rx = new BroadcastReceiver() {
          @Override
          public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a == null) return;
            if (a.equals(Intent.ACTION_SCREEN_OFF)) ev("息屏");
            else if (a.equals(Intent.ACTION_SCREEN_ON)) ev("亮屏");
            else ev(a.substring(a.lastIndexOf('.') + 1) + "：" + state());
          }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        f.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        else ctx.registerReceiver(rx, f);
      } catch (Exception e) {
        rx = null;
      }
      mem = new PhoneMem(vmPid);
      trim = new android.content.ComponentCallbacks2() {
        @Override
        public void onTrimMemory(int level) {
          onTrim(level);
        }

        @Override
        public void onLowMemory() {
          onTrim(LOW_MEMORY);
        }

        @Override
        public void onConfigurationChanged(android.content.res.Configuration c) {}
      };
      ctx.registerComponentCallbacks(trim);
      beat = new Thread(this::loop, "host-watch");
      beat.setDaemon(true);
      beat.setPriority(Thread.MAX_PRIORITY);
      beat.start();
    }

    void loop() {
      final HostProcs procs = new HostProcs(vmPid, SystemClock::currentThreadTimeMillis);
      procs.scan((System.nanoTime() - t0) / 1e9);  // 起点；也让第一次正式扫描不用现加载类
      long lastMono = System.nanoTime();
      long lastBoot = SystemClock.elapsedRealtimeNanos();
      double maxLate = 0;
      long lastSummary = lastMono;
      double lastCpu = vmCpuSec();
      final long begin = lastMono;
      double lastScan = 0;
      memLine("");
      while (running) {
        try {
          Thread.sleep(1000);
        } catch (InterruptedException e) {
          return;
        }
        long mono = System.nanoTime();
        long boot = SystemClock.elapsedRealtimeNanos();
        double dMono = (mono - lastMono) / 1e9 - 1.0;
        double dBoot = (boot - lastBoot) / 1e9 - 1.0;
        lastMono = mono;
        lastBoot = boot;
        if (dMono > maxLate) maxLate = dMono;
        if (dMono > 1.5 || dBoot > 1.5) {
          ev(String.format(Locale.ROOT, "STALL：心跳晚了 %.1f 秒（开机钟晚了 %.1f 秒）；%s；虚拟机进程 %s；App %s；虚拟机 %s；cgroup %s",
              dMono, dBoot, state(), vmState(), cpus(0), cpus(vmPid), cgroup()));
        }
        boolean minute = (mono - lastSummary) / 1e9 >= 60;
        if (minute) {
          lastSummary = mono;
          double cpu = vmCpuSec();
          ev(String.format(Locale.ROOT, "每分钟小结：最大心跳延迟 %.2f 秒；虚拟机主进程这一分钟用了 %.1f 秒 CPU；App %s；虚拟机 %s；%s；%s",
              maxLate, cpu >= 0 && lastCpu >= 0 ? cpu - lastCpu : -1.0, cpus(0), cpus(vmPid), state(), memLimit()));
          lastCpu = cpu;
          maxLate = 0;
          memLine("");
        } else log.flush();
        // 写文件的时间不算进下一次心跳的延迟
        lastMono = System.nanoTime();
        lastBoot = SystemClock.elapsedRealtimeNanos();
        double sec = (mono - begin) / 1e9;
        if (scanDue(sec, lastScan, minute)) {
          lastScan = sec;
          long s0 = System.nanoTime(), b0 = SystemClock.elapsedRealtimeNanos();
          double at = (s0 - t0) / 1e9;
          String sc = procs.scan(at);
          if (!running) return;  // 扫的时候虚拟机停了：别记到下一次开机的账上
          addScan(String.format(Locale.ROOT, "host %6.1f  %s", at, sc));
          log.line(LogDigest.scanLog(at, sc));
          // 扫描自己的时间不算进下一次心跳的延迟；扫到一半被冻住的那种照样要报
          lastMono = System.nanoTime();
          lastBoot = SystemClock.elapsedRealtimeNanos();
          double sMono = (lastMono - s0) / 1e9, sBoot = (lastBoot - b0) / 1e9;
          if (sMono > 1.5 || sBoot > 1.5) {
            ev(String.format(Locale.ROOT, "STALL：扫进程的时候停了 %.1f 秒（开机钟 %.1f 秒）；%s；虚拟机进程 %s", sMono, sBoot, state(), vmState()));
          }
        }
      }
    }

    String vmState() {
      if (vmPid <= 0) return "?";
      try (BufferedReader r = new BufferedReader(new FileReader("/proc/" + vmPid + "/stat"))) {
        String s = r.readLine();
        int i = s == null ? -1 : s.lastIndexOf(')');
        return i > 0 && i + 2 < s.length() ? "状态 " + s.charAt(i + 2) : "?";
      } catch (Exception e) {
        return "读不到";
      }
    }

    /** /proc/<pid>/status 里的 Cpus_allowed_list 和 State：进程在后台被圈到小核时这里会变少 */
    String cpus(int pid) {
      String list = "?", st = "?";
      try (BufferedReader r = new BufferedReader(new FileReader("/proc/" + (pid > 0 ? String.valueOf(pid) : "self") + "/status"))) {
        String l;
        while ((l = r.readLine()) != null) {
          if (l.startsWith("Cpus_allowed_list:")) list = l.substring(18).trim();
          else if (l.startsWith("State:")) st = l.substring(6).trim();
        }
      } catch (Exception e) {
        return "读不到";
      }
      return "允许的核 " + list + "，" + st;
    }

    /** 虚拟机主进程累计用掉的 CPU 秒数（utime+stime），用来看每分钟它实际拿到多少 CPU */
    double vmCpuSec() {
      if (vmPid <= 0) return -1;
      try (BufferedReader r = new BufferedReader(new FileReader("/proc/" + vmPid + "/stat"))) {
        String s = r.readLine();
        int i = s == null ? -1 : s.lastIndexOf(')');
        if (i < 0) return -1;
        String[] f = s.substring(i + 2).split(" ");
        return (Long.parseLong(f[11]) + Long.parseLong(f[12])) / 100.0; // utime、stime（USER_HZ = 100）
      } catch (Exception e) {
        return -1;
      }
    }

    String cgroup() {
      try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/cgroup"))) {
        String l, last = "?";
        while ((l = r.readLine()) != null) {
          if (l.startsWith("0::")) return l.substring(3);
          last = l;
        }
        return last;
      } catch (Exception e) {
        return "读不到";
      }
    }

    /** 安卓 17 起手机给每个应用定的内存上限（前台、后台不一样）：过了 high 就被拖慢。只记下来，不照它做什么 */
    String memLimit() {
      String at = "/sys/fs/cgroup" + cgroup() + "/memory.";
      return "内存上限 " + mb(at + "high") + " / 换出 " + mb(at + "swap.max");
    }

    private String mb(String file) {
      try (BufferedReader r = new BufferedReader(new FileReader(file))) {
        String s = r.readLine().trim();
        return s.equals("max") ? "不限" : Long.parseLong(s) / 1048576 + " MB";
      } catch (Exception e) {
        return "读不到";
      }
    }

    void end() {
      running = false;
      if (beat != null) beat.interrupt();
      try {
        if (cb != null) ((Application) ctx).unregisterActivityLifecycleCallbacks(cb);
      } catch (Exception ignored) {
      }
      if (trim != null) ctx.unregisterComponentCallbacks(trim);
      try {
        if (rx != null) ctx.unregisterReceiver(rx);
      } catch (Exception ignored) {
      }
      try {
        if (wl != null && wl.isHeld()) wl.release();
      } catch (Exception ignored) {
      }
      ev("结束");
    }
  }

  static List<String> snapshot() {
    synchronized (LOCK) {
      return new ArrayList<>(lines);
    }
  }
}
