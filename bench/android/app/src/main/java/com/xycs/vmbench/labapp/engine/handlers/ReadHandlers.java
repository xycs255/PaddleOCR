package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.engine.ActionCtx;
import com.xycs.vmbench.labapp.engine.ActionHandler;
import com.xycs.vmbench.labapp.engine.EngineFacade;
import com.xycs.vmbench.labapp.engine.Waits;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * T0（只读）动作的处理器：device.facts / engine.status / digest.collect / log.tail / frame.stats。
 * 都不改引擎状态；文字类（digest.collect / log.tail）在「文字回传」关着时连日志都不读。
 */
public final class ReadHandlers {
  private ReadHandlers() {}

  /** device.facts 的指标类型表（白名单：facade 多给的键一律丢掉） */
  static final String[] FACT_INT = {"sdk", "battery_pct", "temp_c10", "thermal", "ram_total_mb", "ram_avail_mb", "free_gb", "vm_count",
      "run_mode", "refresh_hz", "screen_w", "screen_h"};
  static final String[] FACT_BOOL = {"charging", "power_save", "interactive", "image_ready", "kernel_lib"};
  static final String[] FACT_STR = {"soc", "kernel", "phantom", "fp_hash"};

  /** 文件读取上限（日志文件取末尾这么多字节） */
  static final int FILE_TAIL_BYTES = 32 * 1024;

  public static Map<String, ActionHandler> all() {
    Map<String, ActionHandler> m = new LinkedHashMap<String, ActionHandler>();
    m.put("device.facts", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) {
        return deviceFacts(ctx);
      }
    });
    m.put("engine.status", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) {
        return engineStatus(ctx);
      }
    });
    m.put("digest.collect", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) {
        return digestCollect(p, ctx);
      }
    });
    m.put("log.tail", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) {
        return logTail(p, ctx);
      }
    });
    m.put("frame.stats", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return frameStats(p, ctx);
      }
    });
    return m;
  }

  // ---------------------------------------------------------------- device.facts

  static EngineLink.Result deviceFacts(ActionCtx ctx) {
    Map<String, String> f = ctx.engine().deviceFacts();
    H.M m = new H.M();
    StringBuilder text = new StringBuilder();
    for (String k : FACT_INT) {
      Integer v = parseInt(f.get(k));
      if (v == null) continue;
      m.i(k, v.intValue());
      text.append(k).append('=').append(v).append('\n');
    }
    for (String k : FACT_BOOL) {
      Boolean v = parseBool(f.get(k));
      if (v == null) continue;
      m.b(k, v.booleanValue());
      text.append(k).append('=').append(v.booleanValue() ? 1 : 0).append('\n');
    }
    for (String k : FACT_STR) {
      String v = f.get(k);
      if (v == null || v.isEmpty()) continue;
      String a = H.ascii(v, LabProtocol.MAX_METRIC_STR);
      m.s(k, a);
      text.append(k).append('=').append(a).append('\n');
    }
    return H.done(m, text.toString());
  }

  private static Integer parseInt(String s) {
    if (s == null) return null;
    try {
      return Integer.valueOf(Integer.parseInt(s.trim()));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Boolean parseBool(String s) {
    if (s == null) return null;
    String t = s.trim();
    if (t.equals("true") || t.equals("1")) return Boolean.TRUE;
    if (t.equals("false") || t.equals("0")) return Boolean.FALSE;
    return null;
  }

  // ---------------------------------------------------------------- engine.status

  static EngineLink.Result engineStatus(ActionCtx ctx) {
    EngineFacade.Snap s = ctx.engine().snap();
    H.M m = new H.M()
        .b("running", s.running)
        .b("booted", s.booted)
        .b("booting", s.booting)
        .i("stage", s.stage)
        .i("level", s.level)
        .i("cpu_pct", s.cpuPct)
        .i("rss_mb", s.rssMb)
        .i("boot_mode", s.bootMode)
        .s("boot_tag", s.bootTag)
        .b("gpu_blocked", s.gpuBlocked != null)
        .b("perf_busy", s.perfBusy)
        .b("bench_busy", s.benchBusy)
        .b("m1_busy", s.m1Busy)
        .b("gpu_busy", s.gpuBusy)
        .b("scene_busy", s.sceneBusy)
        .b("smooth_busy", s.smoothBusy)
        .b("perf_plan", s.perfPlan)
        .i("thermal", H.thermalInt(s.thermal))
        .s("selinux", s.selinux)
        .s("fgs", H.fgs(s.serviceNote));
    // 没有文字：status 是中文，可能带虚拟机名字
    return H.done(m, null);
  }

  // ---------------------------------------------------------------- digest.collect

  static EngineLink.Result digestCollect(Params p, ActionCtx ctx) {
    String scope = p.getStr("scope");
    int max = p.getInt("maxChars");
    EngineFacade f = ctx.engine();
    EngineFacade.VmRef ref = null;
    if ("vm".equals(scope)) {
      String id = p.has("vm") && p.getStr("vm") != null ? p.getStr("vm") : "first";
      ref = f.findVm(id);
      if (ref == null) return H.blocked(LabProtocol.B_NO_VM);
    } else if ("current".equals(scope)) {
      String cur = f.snap().currentVmId;
      if (cur != null && !cur.isEmpty()) ref = f.findVm(cur);
    }
    if (!ctx.textReturnAllowed()) {
      // 文字回传关着：不读日志、不生成摘要
      return H.done(new H.M().i("chars", 0).b("cut", false).i("text_off", 1), null);
    }
    String d = f.digestNow(ref);
    if (d == null) d = "";
    boolean cut = d.length() > max;
    String text = H.cleanText(cut ? d.substring(0, max) : d, 400, max);
    return H.done(new H.M().i("chars", text.length()).b("cut", cut), text);
  }

  // ---------------------------------------------------------------- log.tail

  static EngineLink.Result logTail(Params p, ActionCtx ctx) {
    String source = p.getStr("source");
    int n = p.getInt("lines");
    EngineFacade f = ctx.engine();
    boolean fileSource = "boot_digest".equals(source) || "last_fail".equals(source);
    EngineFacade.VmRef ref = null;
    if (fileSource) {
      String cur = f.snap().currentVmId;
      ref = f.findVm(cur != null && !cur.isEmpty() ? cur : "first");
      if (ref == null) return H.blocked(LabProtocol.B_NO_VM);
    }
    if (!ctx.textReturnAllowed()) {
      return H.done(new H.M().i("lines", 0).i("chars", 0).b("found", false).i("text_off", 1), null);
    }
    List<String> lines;
    boolean found = true;
    if ("console".equals(source)) {
      lines = f.consoleLines();
    } else if ("errors".equals(source)) {
      lines = f.errorLines();
    } else if (fileSource) {
      List<File> fs = "boot_digest".equals(source) ? f.bootDigests(ref) : f.failedLogs(ref);
      if (fs == null || fs.isEmpty()) {
        lines = new ArrayList<String>();
        found = false;
      } else {
        lines = splitLines(readTail(fs.get(0), FILE_TAIL_BYTES));
      }
    } else {  // crash
      String c = f.crashText(FILE_TAIL_BYTES);
      lines = splitLines(c);
      found = !lines.isEmpty();
    }
    String text = H.cleanText(H.lastLines(lines, n), 400, H.MAX_TEXT);
    return H.done(new H.M().i("lines", H.countLines(text)).i("chars", text.length()).b("found", found), text);
  }

  private static List<String> splitLines(String s) {
    if (s == null || s.isEmpty()) return new ArrayList<String>();
    List<String> l = new ArrayList<String>(Arrays.asList(s.split("\n", -1)));
    while (!l.isEmpty() && l.get(l.size() - 1).isEmpty()) l.remove(l.size() - 1);
    return l;
  }

  /** 读文件末尾（至多 max 字节），按 UTF-8 容错解码；读不了返回空串 */
  static String readTail(File f, int max) {
    if (f == null) return "";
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
    } catch (IOException | RuntimeException e) {
      return "";
    }
  }

  // ---------------------------------------------------------------- frame.stats

  static EngineLink.Result frameStats(Params p, ActionCtx ctx) throws InterruptedException {
    int window = p.getInt("windowSec");
    EngineFacade f = ctx.engine();
    EngineFacade.Snap s = f.snap();
    if (!s.gfxLoaded) return H.blocked(LabProtocol.B_NO_RENDERER);
    // 统计是「取一次清零一次」：流畅度测量在用它的时候取走会破坏那次测量
    if (s.smoothBusy) return H.blocked(LabProtocol.B_SMOOTH);
    f.gfxStatsAndReset();  // 先清零，之后读到的就是这一个窗口里的
    Waits.Outcome o = ctx.waits().pause(ctx, window * 1000L);
    if (o != Waits.Outcome.TIMEOUT) return H.notMet(o, ctx, "timeout_inner");
    EngineFacade.Snap s2 = f.snap();
    if (s2.smoothBusy) return H.blocked(LabProtocol.B_SMOOTH);  // 窗口里开始测流畅度了：不取，免得破坏它
    String raw = f.gfxStatsAndReset();
    String text = H.cleanText(raw, 400, 4000);
    H.M m = new H.M().i("window_s", window).i("vsync_hz", f.guestVsyncHz()).i("cpu_pct", s2.cpuPct).i("rss_mb", s2.rssMb);
    return H.done(m, text);
  }
}
