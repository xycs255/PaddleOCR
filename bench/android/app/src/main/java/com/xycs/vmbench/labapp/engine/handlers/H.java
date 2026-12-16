package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.engine.ActionCtx;
import com.xycs.vmbench.labapp.engine.EngineFacade;
import com.xycs.vmbench.labapp.engine.ReasonCodes;
import com.xycs.vmbench.labapp.engine.Waits;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 处理器共用的小工具：结果的几种固定写法、指标构造器（键 / 值 / 个数都在这里卡死）、文字清洗。 */
final class H {
  private H() {}

  static final int MAX_TEXT = 24_000;
  private static final Pattern KEY_RE = Pattern.compile("[a-z][a-z0-9_]{0,31}");

  // ---------------------------------------------------------------- 结果

  static EngineLink.Result blocked(String code) {
    return EngineLink.Result.failed(code, "");
  }

  static EngineLink.Result blocked(String code, String detail) {
    return EngineLink.Result.failed(code, detail);
  }

  static EngineLink.Result failed(String code) {
    return EngineLink.Result.failed(code, "");
  }

  static EngineLink.Result failed(String code, String detail) {
    return EngineLink.Result.failed(code, detail);
  }

  static EngineLink.Result failed(String code, String detail, M metrics, String text) {
    return new EngineLink.Result("failed", code, detail, metrics == null ? null : metrics.map(), text);
  }

  static EngineLink.Result done(M metrics, String text) {
    return EngineLink.Result.done(metrics.map(), text);
  }

  static EngineLink.Result cancelled(ActionCtx ctx) {
    String why = ctx.cancelReason();
    return new EngineLink.Result("cancelled", code(why), "", null, null);
  }

  /** 把取消原因压成合规的结果码（只留 [a-z0-9_.:-]，≤32 字） */
  static String code(String s) {
    if (s == null) return "cancelled";
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < s.length() && sb.length() < 32; i++) {
      char c = s.charAt(i);
      sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == ':' || c == '-' ? c : '_');
    }
    return sb.length() == 0 ? "cancelled" : sb.toString();
  }

  /** 等待没满足时的统一收尾：取消 -> cancelled；内部期限 -> timeout_inner；这一步自己的最长等待 -> 给定的码 */
  static EngineLink.Result notMet(Waits.Outcome o, ActionCtx ctx, String timeoutCode) {
    if (o == Waits.Outcome.CANCELLED) return cancelled(ctx);
    if (o == Waits.Outcome.DEADLINE) return failed("timeout_inner");
    return failed(timeoutCode);
  }

  // ---------------------------------------------------------------- 引擎状态判断（和引擎自己的拒绝条件一致）

  /** 其它测试 / 安装在占着引擎（和 perfRun / sceneRun / measureSmoothness 的拒绝条件取并集） */
  static boolean engineBusy(EngineFacade.Snap s) {
    return s.perfBusy || s.ksuBusy || s.importing || s.importingSys || s.sceneBusy || s.smoothBusy || s.benchBusy || s.m1Busy
        || s.gpuBusy || s.job != null || s.shuttingDown;
  }

  /** "blocked:" + 引擎原因对应的短码；原因为 null 返回 null */
  static EngineLink.Result blockedBy(String why) {
    String c = ReasonCodes.blockedCode(why);
    return c == null ? null : blocked(c);
  }

  /** 用 serviceNote 归类前台服务的情况：ok / failed / off / unknown */
  static String fgs(String note) {
    if (note == null) return "unknown";
    if (note.contains("前台服务在运行")) return "ok";
    if (note.contains("失败")) return "failed";
    if (note.startsWith("设置里关了")) return "off";
    return "unknown";
  }

  /** 发热等级字符串 -> 数字；"?" 或读不到是 -1 */
  static int thermalInt(String s) {
    try {
      return Integer.parseInt(s == null ? "" : s.trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  static int clamp(long v) {
    return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : v < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) v;
  }

  // ---------------------------------------------------------------- 文字

  /** 可见 ASCII，其余变 ?；截到 max */
  static String ascii(String s, int max) {
    if (s == null) return "";
    StringBuilder b = new StringBuilder(Math.min(s.length(), max));
    for (int i = 0; i < s.length() && b.length() < max; i++) {
      char c = s.charAt(i);
      b.append(c >= 0x20 && c <= 0x7e ? c : '?');
    }
    return b.toString();
  }

  /**
   * 把一段文字整理成能放进 digest 的样子：去掉控制字符（保留换行和制表）、每行最多 maxLine 字、总长最多 max 字。
   * 中文保留；转义序列的 ESC 被去掉，剩下的可见字符是无害的数据。
   */
  static String cleanText(String s, int maxLine, int max) {
    if (s == null) return "";
    StringBuilder out = new StringBuilder(Math.min(s.length(), max));
    int col = 0;
    for (int i = 0; i < s.length() && out.length() < max; i++) {
      char c = s.charAt(i);
      if (c == '\n') {
        out.append('\n');
        col = 0;
      } else if (c == '\t') {
        out.append(' ');
        col++;
      } else if (c < 0x20 || c == 0x7f || (c >= 0x80 && c < 0xa0) || c == 0x2028 || c == 0x2029) {
        // 丢掉
      } else if (col < maxLine) {
        out.append(c);
        col++;
      }
    }
    return out.toString();
  }

  /** 最后 n 行（按换行切；末尾空行不算） */
  static String lastLines(List<String> lines, int n) {
    int from = Math.max(0, lines.size() - Math.max(0, n));
    StringBuilder sb = new StringBuilder();
    for (int i = from; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
    return sb.toString();
  }

  static int countLines(String s) {
    if (s == null || s.isEmpty()) return 0;
    int n = 0;
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
    return s.endsWith("\n") ? n : n + 1;
  }

  // ---------------------------------------------------------------- 指标构造器

  /** 指标：键 [a-z][a-z0-9_]{0,31}，值只有 int / boolean / 可见 ASCII ≤64，至多 24 项；违反直接抛（开发期测试会看到）。 */
  static final class M {
    private final Map<String, Object> m = new LinkedHashMap<String, Object>();

    private M put(String k, Object v) {
      if (!KEY_RE.matcher(k).matches()) throw new IllegalArgumentException("metric_key");
      if (m.size() >= LabProtocol.MAX_METRICS && !m.containsKey(k)) throw new IllegalStateException("metrics_cap");
      m.put(k, v);
      return this;
    }

    M i(String k, long v) {
      return put(k, Integer.valueOf(clamp(v)));
    }

    M b(String k, boolean v) {
      return put(k, Boolean.valueOf(v));
    }

    M s(String k, String v) {
      return put(k, ascii(v, LabProtocol.MAX_METRIC_STR));
    }

    Map<String, Object> map() {
      return m;
    }
  }
}
