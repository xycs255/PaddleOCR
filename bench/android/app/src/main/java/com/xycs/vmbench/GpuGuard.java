package com.xycs.vmbench;

import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GPU 直通开机的看护（android/docs/gpu-turnip.md §7）：没到桌面，或者图形服务在开完机之前崩了两次，就记下原因，这台下次开机自动用
 * 兼容图形，直到用户清掉。用户自己停的不算，厂商系统的直通还没到过桌面时例外（{@link #waited}）。
 *
 * <p>到了桌面以后还看着：图形服务、系统界面反复崩（{@link #LATE}），也记下原因，换兼容图形再开。
 *
 * <p>和 {@link CohostGuard} 一样只有纯逻辑，一次直通开机一个对象，最多记一次。兼容图形的开机没有这个对象，所以不会来回重启。
 */
final class GpuGuard {
  static final int NONE = 0;
  /** 记下原因，下次用兼容图形 */
  static final int FAIL = 1;

  /** 图形服务在开完机之前崩这么多次就算没成 */
  static final int DEATHS = 2;
  static final long SLOW_MS = CohostGuard.SLOW_MS;
  /** 用户自己停的不算没成；但开了这么久还没到桌面才停的，多半是看它卡住了，提一句（正常一两分钟内开完） */
  static final long HUNG_MS = 90_000;

  /** vinit 在挂分区之前发现走不通：打这一行然后关机（vinit.c 的 gpu_fail） */
  private static final Pattern GUEST = Pattern.compile("^vinit: VMGPU FAIL (\\S+) ?(.*)$");
  static final Pattern GFX = Pattern.compile("surfaceflinger|vendor\\.hwcomposer.*");
  /** init 说的致命信号：安卓 14 写数字，17 写名字 */
  private static final Pattern CRASH = Pattern.compile("4|5|6|7|8|11|31|SIG(?:ILL|TRAP|ABRT|BUS|FPE|SEGV|SYS)");
  /** 没了它们桌面就用不了的程序；用户自己装的应用崩了不怪直通 */
  private static final Pattern UI = Pattern.compile("system_server|com\\.android\\.systemui|[\\w.]*\\.launcher\\w*");

  /** 到桌面以后，{@link #LATE_MS} 里图形服务、系统界面崩这么多次，就不是碰巧：记下原因，换兼容图形再开 */
  static final int LATE = 3;
  static final long LATE_MS = 300_000;

  /** 记着这台的厂商系统带着直通到过桌面：vms/编号/ 里的文件，内容是哪个系统。没到过的，开不成先怪直通（{@link BootVerdict#gpuNew}） */
  static final String REACHED = "gpu-reached";

  /** 停在半路不动，App 自己重启它、好换成兼容图形 */
  volatile boolean gaveUp;
  /** 这次用的是手机自带的驱动：还要听包装驱动说什么；不行时换的是 Turnip，不是兼容图形。平常是 null */
  final GpuAdreno.Progress adreno;
  private boolean done, retry;
  /** 到了桌面以后手机自带的驱动有一次没成，只记下、没重启。画面多半还在，所以接着看：后来真丢了显卡、图形服务反复崩，还要替用户重启 */
  private boolean minor;
  private int deaths;
  private final java.util.ArrayDeque<Double> late = new java.util.ArrayDeque<>();
  /** init 主动杀的（「服务名 pid」）：hwcomposer 崩一次，init 会连带重启 surfaceflinger，那不是又崩了一次 */
  private final HashSet<String> killed = new HashSet<>();
  private String why;

  GpuGuard() {
    this(false);
  }

  GpuGuard(boolean adreno) {
    this.adreno = adreno ? new GpuAdreno.Progress() : null;
  }

  /** 手机自带的驱动已经接手、这时才坏的，图形服务自己换不回 Turnip：还没到桌面就不用再等了 */
  synchronized boolean dead() {
    return adreno != null && why != null && why.equals(adreno.dead());
  }

  private int fail(String w, boolean again) {
    if (why == null || minor) retry = again;
    return fail(w);
  }

  private int fail(String w) {
    if (why != null && !minor) return NONE;
    minor = false;
    why = w;
    return FAIL;
  }

  /** 控制台的一行。sec = 虚拟机开机第几秒，asked = 用户正在关机 / 重启 */
  synchronized int line(String raw, double sec, boolean asked) {
    String no = adreno == null ? null : adreno.line(raw, sec);  // 不行了也接着听：摘要里要写
    if (asked || why != null && !minor) return NONE;
    // 没加载成的：这次已经是 Turnip 在画，不用重启，下次直接用 Turnip 就行。用着用着出错的：到了桌面以后才替用户重启
    if (no != null) {
      int act = fail(no, done && adreno.lost());
      minor = done && !retry && adreno.dead() != null;
      return act;
    }
    if (!done && raw.contains("VMGPU FAIL ")) {
      Matcher m = GUEST.matcher(CohostCheck.strip(raw));
      if (!m.find()) return NONE;
      return fail(reason(m.group(1), m.group(2)), true);
    }
    if (raw.contains("Sending ")) {
      Matcher m = LogDigest.Loops.KILL.matcher(raw);
      if (m.find() && GFX.matcher(m.group(1)).matches()) killed.add(m.group(1) + " " + m.group(2));
      return NONE;
    }
    if (!raw.contains("Service '")) return NONE;
    Matcher m = LogDigest.Reboots.ENDED.matcher(raw);
    if (!m.find() || !GFX.matcher(m.group(1)).matches() || killed.remove(m.group(1) + " " + m.group(2))) return NONE;
    if (done) {  // 到了桌面，被谁停掉的（killall、软重启）不算，只数自己崩的
      if (m.group(4) == null || !CRASH.matcher(m.group(4)).matches()) return NONE;
      late.addLast(sec);
      while (sec - late.peekFirst() > LATE_MS / 1000.0) late.removeFirst();
      return late.size() < LATE ? NONE : fail("到了桌面以后，图形服务 " + m.group(1) + " 在 " + LATE_MS / 60_000 + " 分钟里自己退出了 " + late.size() + " 次", true);
    }
    if (++deaths >= DEATHS)
      return fail("图形服务在开机途中连着退出了 " + DEATHS + " 次");
    return NONE;
  }

  synchronized void booted() {
    done = true;
  }

  /** 到了桌面以后取到的崩溃记录。desk = 到桌面时虚拟机开机第几秒。系统界面的画图线程反复崩，图形服务自己不会退出，只有这里看得到 */
  synchronized int crashes(Tombstones.Found f, long desk) {
    if (!done || why != null && !minor || f == null) return NONE;
    java.util.List<Tombstones.Crash> l = new java.util.ArrayList<>(f.crashes);
    l.addAll(f.older);
    long newest = 0;
    int n = 0;
    String who = "";
    for (Tombstones.Crash c : l) {  // 新的在前
      if (c.at - f.boot < desk || !UI.matcher(c.process).matches() || !CrashBlame.graphics(c)) continue;
      if (n++ == 0) newest = c.at;
      else if (newest - c.at > LATE_MS / 1000) break;
      if (who.isEmpty()) who = c.process;
      if (n >= LATE) return fail("到了桌面以后，" + LogDigest.cut(who, 60) + " 这些系统界面的程序在 " + LATE_MS / 60_000 + " 分钟里有 " + n + " 次停在画图的库里", true);
    }
    return NONE;
  }

  synchronized int slow() {
    return done ? NONE : fail("开机超过 " + SLOW_MS / 60_000 + " 分钟还没开完");
  }

  /** 看得出是图形的东西在反复崩溃 */
  synchronized int loop(String cause) {
    return done ? NONE : fail(cause);
  }

  /** 进程结束了（或者虚拟机自己要求重启）。asked = 用户让它停 / 重启的 */
  synchronized int ended(boolean asked, String stage) {
    return done || asked ? NONE : fail("还没开完机虚拟机就停了，停在「" + stage + "」");
  }

  /** 开到桌面了 */
  synchronized boolean reached() {
    return done;
  }

  /** 用户等了很久、没到桌面，自己停的 */
  synchronized boolean hung(boolean asked, long ms) {
    return asked && !done && why == null && ms >= HUNG_MS;
  }

  /**
   * 厂商系统的直通头一次就卡住，用户等了很久自己停的：算没成。它是升级以后突然生效的，照「自己停的不算」下次还带着，就一直开不了机
   */
  synchronized int waited(long ms) {
    return done ? NONE : fail(waitedText(ms));
  }

  synchronized boolean failed() {
    return why != null;
  }

  synchronized String why() {
    return why;
  }

  /** 虚拟机自己说走不通、关的机，或者到了桌面以后反复崩：App 马上用兼容图形再开一次。别的情况看 {@link BootDoctor} */
  synchronized boolean retry() {
    return retry;
  }

  // ---- 给人看的话。会写进 last.log：不能出现摘要当成崩溃的字样 ----

  static final String TAG = "GPU 直通：";

  /** vinit 报的代码（见 vinit.c）→ 中文；代码和细节留在括号里，发给别人看时有用 */
  static String reason(String code, String detail) {
    String t;
    switch (code) {
      case "nodriver": t = "驱动没带进虚拟机"; break;
      case "nokgsl": t = "虚拟机的内核没有给出 GPU"; break;
      case "novmbuf": t = "虚拟机的内核没连上渲染器的画面缓冲"; break;
      case "open": t = "虚拟机里打不开手机的 GPU"; break;
      case "getprop": t = "手机的 GPU 驱动没有回答"; break;
      case "vmbuf": t = "渲染器没有回答画面缓冲的请求"; break;
      case "timeout": t = "试探 GPU 时一直没有结果"; break;
      case "probe": t = "试探 GPU 的程序中途退出了"; break;
      case "nohal": t = "这个系统里没有要换掉的 Vulkan 驱动"; break;
      case "noangle": t = "这个系统里没有把 OpenGL 翻成 Vulkan 的库（ANGLE）"; break;
      case "install": t = "驱动放不进系统"; break;
      case "alib": t = "手机的驱动没带全"; break;
      case "amapper": t = "这个系统管画面缓冲的办法太新，手机的驱动还接不上"; break;
      case "adir": t = "手机的驱动放不进系统"; break;
      default: t = "虚拟机里走不通";
    }
    String d = GpuPass.clean(detail);
    return t + "（" + GpuPass.clean(code) + (d.isEmpty() ? "" : " " + d) + "）";
  }

  static String failText(String vm, String why, boolean retry, boolean adreno) {
    return !adreno ? failText(vm, why, retry) : "「" + vm + "」用手机自带的 GPU 驱动没成：" + why + "。" + (retry ? "这就换回 Turnip 再开一次" : "下次开机用 Turnip") + "；想再试，到这台的设置里点「再试一次」";
  }

  static String failText(String vm, String why, boolean retry) {
    return "「" + vm + "」用 GPU 直通没成：" + why + "。" + (retry ? "这就换成兼容图形再开一次" : "下次开机用兼容图形")
        + "；想再试直通，到这台的设置里点「再试一次」";
  }

  static String waitedText(long ms) {
    return "头一次带直通，等了 " + ms / 1000 + " 秒没到桌面";
  }

  static String hungText(long ms, String stage) {
    return "上次用 GPU 直通开机，开了 " + ms / 1000 + " 秒还停在「" + stage + "」，被你停掉了。你自己停的不算没成，下次还会用直通";
  }

  static String leftText(boolean reboot) {
    return "上次开着 GPU 直通时，" + (reboot ? "手机重启过。不一定是直通引起的" : "App 没关机就没了。可能是手机清后台，也可能是直通引起的");
  }

  /** 有系统的退出记录：照着说。x 是 null、没有记录就和上面一样 */
  static String leftText(AppExit x, boolean reboot) {
    if (x == null || x.raw == null) return leftText(reboot);
    boolean crash = x.kind == AppExit.Kind.CRASH || x.kind == AppExit.Kind.NATIVE || x.kind == AppExit.Kind.ANR;
    return "上次开着 GPU 直通时，" + x.words + "。" + (crash ? "可能和直通有关" : "不一定是直通引起的");
  }

  /** 开了很久没到桌面，App 被用户或手机的清理关掉了：和 {@link #hungText} 一样只提一句 */
  static String closedText(long ms, String words) {
    return "上次用 GPU 直通开机，开了 " + ms / 1000 + " 秒还没到桌面，" + words + "。这不算没成，下次还会用直通";
  }

  static String killedText(AppExit x) {
    return x == null || x.raw == null ? killedText() : "还没开完机 App 就没了：" + x.words;
  }

  static String killedText() {
    return "还没开完机 App 就没了（被系统杀掉、手机重启了，或者被你划掉了）";
  }
}
