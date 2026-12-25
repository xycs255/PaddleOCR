package com.xycs.vmbench;

import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GPU 直通开机的看护（android/docs/gpu-turnip.md §7）：没到桌面，或者图形服务在开完机之前崩了两次，就记下原因，这台下次开机自动用
 * 兼容图形，直到用户清掉。用户自己停的不算。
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
  private static final Pattern GFX = Pattern.compile("surfaceflinger|vendor\\.hwcomposer.*");

  private boolean done, retry;
  private int deaths;
  /** init 主动杀的（「服务名 pid」）：hwcomposer 崩一次，init 会连带重启 surfaceflinger，那不是又崩了一次 */
  private final HashSet<String> killed = new HashSet<>();
  private String why;

  private int fail(String w) {
    if (why != null) return NONE;
    why = w;
    return FAIL;
  }

  /** 控制台的一行。asked = 用户正在关机 / 重启 */
  synchronized int line(String raw, boolean asked) {
    if (done || asked || why != null) return NONE;
    if (raw.contains("VMGPU FAIL ")) {
      Matcher m = GUEST.matcher(CohostCheck.strip(raw));
      if (!m.find()) return NONE;
      retry = true;
      return fail(reason(m.group(1), m.group(2)));
    }
    if (raw.contains("Sending ")) {
      Matcher m = LogDigest.Loops.KILL.matcher(raw);
      if (m.find() && GFX.matcher(m.group(1)).matches()) killed.add(m.group(1) + " " + m.group(2));
      return NONE;
    }
    if (!raw.contains("Service '")) return NONE;
    Matcher m = LogDigest.Reboots.ENDED.matcher(raw);
    if (m.find() && GFX.matcher(m.group(1)).matches() && !killed.remove(m.group(1) + " " + m.group(2)) && ++deaths >= DEATHS)
      return fail("图形服务在开机途中连着退出了 " + DEATHS + " 次");
    return NONE;
  }

  synchronized void booted() {
    done = true;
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

  synchronized boolean failed() {
    return why != null;
  }

  synchronized String why() {
    return why;
  }

  /** 是虚拟机自己说走不通、关的机：App 马上用兼容图形再开一次。别的情况等用户自己开 */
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
      case "install": t = "驱动放不进系统"; break;
      default: t = "虚拟机里走不通";
    }
    String d = GpuPass.clean(detail);
    return t + "（" + GpuPass.clean(code) + (d.isEmpty() ? "" : " " + d) + "）";
  }

  static String failText(String vm, String why, boolean retry) {
    return "「" + vm + "」用 GPU 直通没成：" + why + "。" + (retry ? "这就换成兼容图形再开一次" : "下次开机用兼容图形")
        + "；想再试直通，到这台的设置里点「再试一次」";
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
