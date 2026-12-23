package com.xycs.vmbench;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 远程实验室（labapp）读引擎内部状态的唯一公开外观：引擎里一些类只在本包可见，labapp 在子包里碰不到，
 * 所以都经这里。全是薄包装，不加逻辑，不改任何引擎行为；labapp 单向依赖这里，这里不引用 labapp 的任何类。
 * 没有一个入口接受路径 / 命令 / 网址：日志文件只能按固定前缀名单取，取的是最新一份。
 */
public final class LabEngineAccess {
  private LabEngineAccess() {}

  /** 日志文件的固定前缀名单（files/logs/ 里 GPU 探针存的文件）；名单之外的前缀一律取不到 */
  private static final String[] LOG_PREFIXES = {"gpu-probe-", "gpu-trace-", "gpu-g0c-", "gpu-g0cq-"};
  /** 读文件上限：探针文件存盘时本来就封顶 150 KB，这里再收一道 */
  private static final long MAX_CRASH_BYTES = 64 * 1024;

  /** 现在的发热等级（PowerManager.getCurrentThermalStatus 的数字）；没有记录会话或读不到是 "?" */
  public static String thermalNow() {
    try {
      return HostWatch.thermalNow();
    } catch (Throwable t) {
      return "?";
    }
  }

  /** 前台服务（VmService）最近一次启动的结果说明 */
  public static String serviceNote() {
    try {
      String n = VmService.note;
      return n == null ? "" : n;
    } catch (Throwable t) {
      return "";
    }
  }

  /** 虚拟机画面窗口现在接着没有（VmScreen 的 SurfaceView 在屏幕上） */
  public static boolean hasScreenSurface() {
    try {
      return VmGfx.hasSurface();
    } catch (Throwable t) {
      return false;
    }
  }

  /** 渲染器在这个进程里起过（库加载成功、按某个尺寸起了） */
  public static boolean gfxLoaded() {
    try {
      return VmGfx.startedWidth != 0;
    } catch (Throwable t) {
      return false;
    }
  }

  /** 渲染器统计，取一次清零一次（调用方必须先确认没有在测流畅度）。 */
  public static String gfxStatsAndReset() {
    try {
      String s = VmGfx.stats();
      return s == null ? "" : s;
    } catch (Throwable t) {
      return "";
    }
  }

  /** 上次自检的结果，见 EngineFacade.selfCheckResult */
  public static java.util.Map<String, String> selfCheck(VmConfig c) {
    SelfCheck.Report r = VmEngine.selfCheckReport(c);
    if (r == null) return null;
    java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
    m.put("time", String.valueOf(r.time));
    m.put("ok", String.valueOf(r.count(SelfCheck.OK)));
    m.put("warn", String.valueOf(r.count(SelfCheck.WARN)));
    m.put("fail", String.valueOf(r.count(SelfCheck.FAIL)));
    m.put("skip", String.valueOf(r.count(SelfCheck.SKIP)));
    m.put("bad", r.ids(SelfCheck.FAIL));
    if (r.partial) m.put("partial", "1");
    m.put("text", r.section());
    return m;
  }

  /** 系统镜像已准备好（AndroidImage.ready 只在本包可见） */
  public static boolean imageReady(VmEngine e) {
    try {
      return e != null && e.store.image.ready();
    } catch (Throwable t) {
      return false;
    }
  }

  /**
   * 某个槽（seccomp / cohost / partial）最近一次测速记录的数字：键 "vm.&lt;项&gt;" / "host.&lt;项&gt;" -> 纳秒（四舍五入），
   * 另有 "meta.at"（存档的墙钟毫秒）、"meta.cpus"、"meta.idle"、"meta.settle"。没有记录返回空表。
   */
  public static Map<String, Long> perfMetrics(VmEngine e, String slot) {
    try {
      if (e == null || slot == null) return Collections.emptyMap();
      PerfCompare.Rec r = e.perfRec(slot);
      if (r == null) return Collections.emptyMap();
      Map<String, Long> m = new LinkedHashMap<String, Long>();
      for (Map.Entry<String, Double> x : r.vm.entrySet()) put(m, "vm." + x.getKey(), x.getValue());
      for (Map.Entry<String, Double> x : r.host.entrySet()) put(m, "host." + x.getKey(), x.getValue());
      m.put("meta.at", Long.valueOf(r.at));
      m.put("meta.cpus", Long.valueOf(r.cpus));
      m.put("meta.idle", Long.valueOf(r.idle));
      m.put("meta.settle", Long.valueOf(r.settle));
      return m;
    } catch (Throwable t) {
      return Collections.emptyMap();
    }
  }

  private static void put(Map<String, Long> m, String k, Double v) {
    if (v == null || v.isNaN() || v.isInfinite()) return;
    m.put(k, Long.valueOf(Math.round(v.doubleValue())));
  }

  /** 这次开机的内核命令行标签对应哪个记录槽 */
  public static String perfSlotOf(String bootTag) {
    return PerfCompare.slotOf(bootTag);
  }

  /** 闪退记录（files/crash.txt）的末尾 maxChars 个字符；没有返回空串 */
  public static String crashText(Context c, int maxChars) {
    try {
      File f = CrashLog.file(c);
      if (!f.isFile()) return "";
      String s = readTail(f, MAX_CRASH_BYTES);
      int max = Math.max(0, maxChars);
      return s.length() <= max ? s : s.substring(s.length() - max);
    } catch (Throwable t) {
      return "";
    }
  }

  /** 与 VmActivity.onCreate 同一个调用；幂等。让无头时的 Java 崩溃也进 crash.txt。 */
  public static void installCrashLog(Context c) {
    try {
      CrashLog.install(c);
    } catch (Throwable t) {
      // 装不上就算了：不该因此起不来
    }
  }

  /**
   * files/logs/ 里指定前缀（只认固定名单）的最新一份 .txt，且最后修改时间 >= sinceMs；没有返回 null。
   * 取名字（带时间戳）最大的一个；"gpu-g0c-" 不含 "gpu-g0c-trace-"。
   */
  public static File newestLog(Context c, String prefix, long sinceMs) {
    try {
      if (c == null || prefix == null || !Arrays.asList(LOG_PREFIXES).contains(prefix)) return null;
      File dir = new File(c.getFilesDir(), "logs");
      File[] fs = dir.listFiles();
      if (fs == null) return null;
      File best = null;
      for (File f : fs) {
        String n = f.getName();
        if (!f.isFile() || !n.startsWith(prefix) || !n.endsWith(".txt")) continue;
        if (n.startsWith(prefix + "trace-")) continue;
        if (f.lastModified() < sinceMs) continue;
        if (best == null || n.compareTo(best.getName()) > 0) best = f;
      }
      return best;
    } catch (Throwable t) {
      return null;
    }
  }

  /** 读文件末尾（至多 max 字节），按 UTF-8 容错解码 */
  private static String readTail(File f, long max) throws IOException {
    try (FileInputStream in = new FileInputStream(f)) {
      long len = f.length();
      long skip = Math.max(0, len - max);
      if (skip > 0 && in.skip(skip) < skip) return "";
      byte[] b = new byte[(int) Math.min(len, max)];
      int n = 0;
      while (n < b.length) {
        int k = in.read(b, n, b.length - n);
        if (k < 0) break;
        n += k;
      }
      return new String(b, 0, n, StandardCharsets.UTF_8);
    }
  }
}
