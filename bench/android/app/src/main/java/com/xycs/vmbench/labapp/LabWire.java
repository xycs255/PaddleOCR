package com.xycs.vmbench.labapp;

import android.os.Bundle;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.ParamSpec;
import com.xycs.vmbench.lab.Params;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Messenger 消息体（android.os.Bundle）的编解码，:lab 一侧的 MessengerEngineLink 与主进程的 EngineCommandService 共用。
 * 规矩：Bundle 里只有 int/boolean/String/String[]/long；解码一律严格校验，任何不合规都抛 ProtocolException；
 * ProtocolException 的消息只说「哪个键错了」，不带参数/结果的原文（防止把命令内容写进日志）。
 */
public final class LabWire {
  private LabWire() {}

  public static final class ProtocolException extends Exception {
    private static final long serialVersionUID = 1L;

    public ProtocolException(String what) {
      super(what);
    }
  }

  public static final class Hello {
    public int proto = LabProtocol.VERSION;
    public String session = "";
    public Set<String> tiers = Collections.emptySet();
    public boolean headless, textReturn, ramp, guestNet;
  }

  public static final class Call {
    public final String id;
    public final ActionSpec spec;
    public final Params params;

    public Call(String id, ActionSpec spec, Params params) {
      this.id = id;
      this.spec = spec;
      this.params = params;
    }
  }

  public static final class EngineState {
    public boolean fg, interactive, engineRunning, booted;
    /** null = 空闲；否则是占用者的简短 ASCII 说明 */
    public String uiBusyVm, uiBusyGpu;
    public long ts;
  }

  private static final Pattern SESSION_RE = Pattern.compile("s-[0-9a-f]{6}");
  private static final Pattern CODE_RE = Pattern.compile("[a-z0-9_.:-]{1,32}");
  private static final Pattern METRIC_KEY_RE = Pattern.compile("[a-z][a-z0-9_]{0,31}");
  private static final Pattern BUSY_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,32}");
  private static final int MAX_DETAIL = 200;
  private static final int MAX_PARAM_STR = Params.MAX_STRING;

  // ---------------------------------------------------------------- HELLO

  public static Bundle hello(Hello h) {
    Bundle b = new Bundle();
    b.putInt(LabProtocol.K_PROTO, h.proto);
    b.putString(LabProtocol.K_SESSION, h.session);
    b.putStringArray(LabProtocol.K_TIERS, h.tiers.toArray(new String[0]));
    b.putBoolean(LabProtocol.K_HEADLESS, h.headless);
    b.putBoolean(LabProtocol.K_TEXT, h.textReturn);
    b.putBoolean(LabProtocol.K_RAMP, h.ramp);
    b.putBoolean(LabProtocol.K_GNET, h.guestNet);
    return b;
  }

  public static Hello hello(Bundle b) throws ProtocolException {
    if (b == null) throw new ProtocolException("hello:null");
    Hello h = new Hello();
    h.proto = b.getInt(LabProtocol.K_PROTO, -1);
    if (h.proto != LabProtocol.VERSION) throw new ProtocolException("hello:proto");
    String s = b.getString(LabProtocol.K_SESSION);
    if (s == null || !SESSION_RE.matcher(s).matches()) throw new ProtocolException("hello:session");
    h.session = s;
    String[] t = b.getStringArray(LabProtocol.K_TIERS);
    if (t == null || t.length > ActionRegistry.TIERS.size()) throw new ProtocolException("hello:tiers");
    Set<String> tiers = new LinkedHashSet<String>();
    for (String x : t) {
      if (x == null || !ActionRegistry.TIERS.contains(x)) throw new ProtocolException("hello:tiers");
      tiers.add(x);
    }
    tiers.add(ActionRegistry.T0);
    h.tiers = Collections.unmodifiableSet(tiers);
    h.headless = b.getBoolean(LabProtocol.K_HEADLESS, false);
    h.textReturn = b.getBoolean(LabProtocol.K_TEXT, false);
    h.ramp = b.getBoolean(LabProtocol.K_RAMP, false);
    h.guestNet = b.getBoolean(LabProtocol.K_GNET, false);
    return h;
  }

  // ---------------------------------------------------------------- CALL

  public static Bundle call(EngineLink.Request r) {
    Bundle b = new Bundle();
    b.putString(LabProtocol.K_CID, r.id);
    b.putString(LabProtocol.K_ACTION, r.action);
    Map<String, Object> m = r.params.asMap();
    String[] k = new String[m.size()], t = new String[m.size()], v = new String[m.size()];
    int i = 0;
    for (Map.Entry<String, Object> e : m.entrySet()) {
      k[i] = e.getKey();
      Object x = e.getValue();
      if (x instanceof Integer) {
        t[i] = "i";
        v[i] = String.valueOf(x);
      } else if (x instanceof Boolean) {
        t[i] = "b";
        v[i] = ((Boolean) x).booleanValue() ? "1" : "0";
      } else {
        t[i] = "s";
        v[i] = String.valueOf(x);
      }
      i++;
    }
    b.putStringArray(LabProtocol.K_PKEYS, k);
    b.putStringArray(LabProtocol.K_PTYPES, t);
    b.putStringArray(LabProtocol.K_PVALS, v);
    return b;
  }

  /** 在主进程再校验一遍（第二道）：动作必须在白名单里且不是 :lab 本地动作；参数逐项过 Params.validate。 */
  public static Call call(Bundle b) throws ProtocolException {
    if (b == null) throw new ProtocolException("call:null");
    String id = b.getString(LabProtocol.K_CID);
    if (id == null || !ActionRegistry.ID_RE.matcher(id).matches()) throw new ProtocolException("call:cid");
    String action = b.getString(LabProtocol.K_ACTION);
    if (action == null || !ActionRegistry.NAME_RE.matcher(action).matches()) throw new ProtocolException("call:act");
    ActionSpec spec = ActionRegistry.get(action);
    if (spec == null) throw new ProtocolException("call:unknown_action");
    if (LabProtocol.PROC_LOCAL.contains(action)) throw new ProtocolException("call:local_action");
    String[] k = b.getStringArray(LabProtocol.K_PKEYS), t = b.getStringArray(LabProtocol.K_PTYPES), v = b.getStringArray(LabProtocol.K_PVALS);
    if (k == null || t == null || v == null || k.length != t.length || k.length != v.length) throw new ProtocolException("call:params_shape");
    if (k.length > Params.MAX_KEYS) throw new ProtocolException("call:params_count");
    Map<String, Object> raw = new LinkedHashMap<String, Object>();
    for (int i = 0; i < k.length; i++) {
      if (k[i] == null || t[i] == null || v[i] == null) throw new ProtocolException("call:params_null");
      ParamSpec ps = spec.params.get(k[i]);
      if (ps == null) throw new ProtocolException("call:params_unknown");
      if (raw.containsKey(k[i])) throw new ProtocolException("call:params_dup");
      if (v[i].length() > MAX_PARAM_STR) throw new ProtocolException("call:params_len");
      if ("i".equals(t[i])) {
        try {
          raw.put(k[i], Integer.valueOf(Integer.parseInt(v[i])));
        } catch (NumberFormatException e) {
          throw new ProtocolException("call:params_int");
        }
      } else if ("b".equals(t[i])) {
        if (!"1".equals(v[i]) && !"0".equals(v[i])) throw new ProtocolException("call:params_bool");
        raw.put(k[i], Boolean.valueOf("1".equals(v[i])));
      } else if ("s".equals(t[i])) {
        raw.put(k[i], v[i]);
      } else {
        throw new ProtocolException("call:params_type");
      }
    }
    Params p;
    try {
      p = Params.validate(spec, raw);
    } catch (Params.Bad e) {
      throw new ProtocolException("call:" + e.detail);  // detail 只有「键名:原因」
    }
    return new Call(id, spec, p);
  }

  public static String callId(Bundle b) {
    String s = b == null ? null : b.getString(LabProtocol.K_CID);
    return s != null && ActionRegistry.ID_RE.matcher(s).matches() ? s : null;
  }

  // ---------------------------------------------------------------- RESULT

  private static boolean asciiPrintable(String s, int max) {
    if (s.length() > max) return false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c > 0x7e) return false;
    }
    return true;
  }

  /** 编码：digest 截到 MAX_DIGEST_CHARS；结果本身不合规（状态/码/metrics）时改成 failed bad_result，永不抛。 */
  public static Bundle result(String callId, EngineLink.Result r) {
    String err = checkResult(r);
    if (err != null) r = EngineLink.Result.failed("bad_result", err);
    Bundle b = new Bundle();
    b.putString(LabProtocol.K_CID, callId);
    b.putString(LabProtocol.K_STATE, r.state);
    b.putString(LabProtocol.K_CODE, r.code);
    String detail = r.detail.length() > MAX_DETAIL ? r.detail.substring(0, MAX_DETAIL) : r.detail;
    b.putString(LabProtocol.K_DETAIL, detail);
    int n = r.metrics.size();
    String[] k = new String[n], t = new String[n], v = new String[n];
    int i = 0;
    for (Map.Entry<String, Object> e : r.metrics.entrySet()) {
      k[i] = e.getKey();
      Object x = e.getValue();
      if (x instanceof Integer) {
        t[i] = "i";
        v[i] = String.valueOf(x);
      } else if (x instanceof Boolean) {
        t[i] = "b";
        v[i] = ((Boolean) x).booleanValue() ? "1" : "0";
      } else {
        t[i] = "s";
        v[i] = String.valueOf(x);
      }
      i++;
    }
    b.putStringArray(LabProtocol.K_MKEYS, k);
    b.putStringArray(LabProtocol.K_MTYPES, t);
    b.putStringArray(LabProtocol.K_MVALS, v);
    if (r.digestText != null) {
      String d = r.digestText;
      if (d.length() > LabProtocol.MAX_DIGEST_CHARS) d = d.substring(0, LabProtocol.MAX_DIGEST_CHARS);
      b.putString(LabProtocol.K_DIGEST, d);
    }
    return b;
  }

  /** LabBridge 在整形输出时复用的合规检查：null=合规，否则一个短的 ASCII 原因（不含原文）。 */
  public static String checkResultForBridge(EngineLink.Result r) {
    return checkResult(r);
  }

  /** 结果合规性：返回 null=合规，否则一个短的 ASCII 原因（不含原文）。 */
  static String checkResult(EngineLink.Result r) {
    if (r == null) return "null";
    if (!("done".equals(r.state) || "failed".equals(r.state) || "cancelled".equals(r.state))) return "state";
    if (r.code == null || !CODE_RE.matcher(r.code).matches()) return "code";
    if (r.metrics.size() > LabProtocol.MAX_METRICS) return "metrics_count";
    for (Map.Entry<String, Object> e : r.metrics.entrySet()) {
      if (e.getKey() == null || !METRIC_KEY_RE.matcher(e.getKey()).matches()) return "metric_key";
      Object x = e.getValue();
      if (x instanceof Integer || x instanceof Boolean) continue;
      if (x instanceof String && asciiPrintable((String) x, LabProtocol.MAX_METRIC_STR)) continue;
      return "metric_value";
    }
    return null;
  }

  public static EngineLink.Result result(Bundle b) throws ProtocolException {
    if (b == null) throw new ProtocolException("result:null");
    String state = b.getString(LabProtocol.K_STATE), code = b.getString(LabProtocol.K_CODE), detail = b.getString(LabProtocol.K_DETAIL);
    if (state == null || !("done".equals(state) || "failed".equals(state) || "cancelled".equals(state))) throw new ProtocolException("result:state");
    if (code == null || !CODE_RE.matcher(code).matches()) throw new ProtocolException("result:code");
    if (detail == null) detail = "";
    if (detail.length() > MAX_DETAIL) throw new ProtocolException("result:detail");
    String[] k = b.getStringArray(LabProtocol.K_MKEYS), t = b.getStringArray(LabProtocol.K_MTYPES), v = b.getStringArray(LabProtocol.K_MVALS);
    if (k == null) k = new String[0];
    if (t == null) t = new String[0];
    if (v == null) v = new String[0];
    if (k.length != t.length || k.length != v.length) throw new ProtocolException("result:metrics_shape");
    if (k.length > LabProtocol.MAX_METRICS) throw new ProtocolException("result:metrics_count");
    Map<String, Object> m = new LinkedHashMap<String, Object>();
    long chars = state.length() + code.length() + detail.length();
    for (int i = 0; i < k.length; i++) {
      if (k[i] == null || t[i] == null || v[i] == null) throw new ProtocolException("result:metric_null");
      if (!METRIC_KEY_RE.matcher(k[i]).matches()) throw new ProtocolException("result:metric_key");
      if (m.containsKey(k[i])) throw new ProtocolException("result:metric_dup");
      chars += k[i].length() + v[i].length();
      if ("i".equals(t[i])) {
        try {
          m.put(k[i], Integer.valueOf(Integer.parseInt(v[i])));
        } catch (NumberFormatException e) {
          throw new ProtocolException("result:metric_int");
        }
      } else if ("b".equals(t[i])) {
        if (!"1".equals(v[i]) && !"0".equals(v[i])) throw new ProtocolException("result:metric_bool");
        m.put(k[i], Boolean.valueOf("1".equals(v[i])));
      } else if ("s".equals(t[i])) {
        if (!asciiPrintable(v[i], LabProtocol.MAX_METRIC_STR)) throw new ProtocolException("result:metric_str");
        m.put(k[i], v[i]);
      } else {
        throw new ProtocolException("result:metric_type");
      }
    }
    String digest = b.getString(LabProtocol.K_DIGEST);
    if (digest != null) {
      if (digest.length() > LabProtocol.MAX_DIGEST_CHARS) throw new ProtocolException("result:digest_len");
      chars += digest.length();
    }
    if (chars > LabProtocol.MAX_BUNDLE_CHARS) throw new ProtocolException("result:too_big");
    return new EngineLink.Result(state, code, detail, m, digest);
  }

  // ---------------------------------------------------------------- 引擎状态

  public static Bundle state(EngineState s) {
    Bundle b = new Bundle();
    b.putBoolean(LabProtocol.K_FG, s.fg);
    b.putBoolean(LabProtocol.K_INTERACTIVE, s.interactive);
    b.putBoolean(LabProtocol.K_ENGINE_RUNNING, s.engineRunning);
    b.putBoolean(LabProtocol.K_BOOTED, s.booted);
    if (s.uiBusyVm != null) b.putString(LabProtocol.K_UI_BUSY_VM, s.uiBusyVm);
    if (s.uiBusyGpu != null) b.putString(LabProtocol.K_UI_BUSY_GPU, s.uiBusyGpu);
    b.putLong(LabProtocol.K_TS, s.ts);
    return b;
  }

  /** 宽松解码：坏值一律当「空闲/假」。占用说明只接受 ASCII 短串，否则换成 "busy"。 */
  public static EngineState state(Bundle b) {
    EngineState s = new EngineState();
    if (b == null) return s;
    s.fg = b.getBoolean(LabProtocol.K_FG, false);
    s.interactive = b.getBoolean(LabProtocol.K_INTERACTIVE, false);
    s.engineRunning = b.getBoolean(LabProtocol.K_ENGINE_RUNNING, false);
    s.booted = b.getBoolean(LabProtocol.K_BOOTED, false);
    s.uiBusyVm = busy(b.getString(LabProtocol.K_UI_BUSY_VM));
    s.uiBusyGpu = busy(b.getString(LabProtocol.K_UI_BUSY_GPU));
    s.ts = b.getLong(LabProtocol.K_TS, 0L);
    return s;
  }

  private static String busy(String s) {
    if (s == null) return null;
    return BUSY_RE.matcher(s).matches() ? s : "busy";
  }

  // ---------------------------------------------------------------- SessionInfo（:lab -> 界面）

  public static Bundle sessionInfo(SessionInfo s) {
    Bundle b = new Bundle();
    b.putString(LabProtocol.K_PHASE, s.phase.name());
    b.putString(LabProtocol.K_SID, s.sessionId);
    b.putStringArray(LabProtocol.K_TIERS, s.tiers.toArray(new String[0]));
    b.putBoolean(LabProtocol.K_RAMP_OK, s.rampOk);
    b.putLong(LabProtocol.K_REMAIN, s.remainingMs);
    b.putLong(LabProtocol.K_DURATION, s.durationMs);
    b.putString(LabProtocol.K_END, s.endReason);
    b.putString(LabProtocol.K_CUR, s.currentAction);
    b.putInt(LabProtocol.K_QUEUED, s.queued);
    b.putInt(LabProtocol.K_HANDLED, s.handled);
    b.putInt(LabProtocol.K_BADCMDS, s.badCmds);
    b.putInt(LabProtocol.K_PENDW, s.pendingWrites);
    b.putString(LabProtocol.K_LASTERR, s.lastError);
    b.putBoolean(LabProtocol.K_LINKED, s.engineLinked);
    b.putBoolean(LabProtocol.K_TOKEN_SET, s.tokenSet);
    b.putBoolean(LabProtocol.K_KEY_SET, s.keySet);
    b.putString(LabProtocol.K_LAST4, s.tokenLast4);
    b.putString(LabProtocol.K_KID, s.kid);
    b.putBoolean(LabProtocol.K_NOTIF_OK, s.notificationsOk);
    return b;
  }

  public static SessionInfo sessionInfo(Bundle b) {
    SessionInfo.Builder o = new SessionInfo.Builder();
    if (b == null) return o.build();
    try {
      o.phase = SessionInfo.Phase.valueOf(String.valueOf(b.getString(LabProtocol.K_PHASE, "OFF")));
    } catch (IllegalArgumentException e) {
      o.phase = SessionInfo.Phase.OFF;
    }
    o.sessionId = b.getString(LabProtocol.K_SID, "");
    String[] t = b.getStringArray(LabProtocol.K_TIERS);
    Set<String> tiers = new LinkedHashSet<String>();
    if (t != null) for (String x : t) if (x != null && ActionRegistry.TIERS.contains(x)) tiers.add(x);
    o.tiers = tiers;
    o.rampOk = b.getBoolean(LabProtocol.K_RAMP_OK, false);
    o.remainingMs = b.getLong(LabProtocol.K_REMAIN, 0L);
    o.durationMs = b.getLong(LabProtocol.K_DURATION, 0L);
    o.endReason = b.getString(LabProtocol.K_END, "");
    o.currentAction = b.getString(LabProtocol.K_CUR, "");
    o.queued = b.getInt(LabProtocol.K_QUEUED, 0);
    o.handled = b.getInt(LabProtocol.K_HANDLED, 0);
    o.badCmds = b.getInt(LabProtocol.K_BADCMDS, 0);
    o.pendingWrites = b.getInt(LabProtocol.K_PENDW, 0);
    o.lastError = b.getString(LabProtocol.K_LASTERR, "");
    o.engineLinked = b.getBoolean(LabProtocol.K_LINKED, false);
    o.tokenSet = b.getBoolean(LabProtocol.K_TOKEN_SET, false);
    o.keySet = b.getBoolean(LabProtocol.K_KEY_SET, false);
    o.tokenLast4 = b.getString(LabProtocol.K_LAST4, "");
    o.kid = b.getString(LabProtocol.K_KID, "");
    o.notificationsOk = b.getBoolean(LabProtocol.K_NOTIF_OK, false);
    return o.build();
  }

  /** 给测试用：一次编出 EngineLink.Request 再解回 Call 的往返。 */
  static List<String> keysOf(Bundle b) {
    return new ArrayList<String>(b.keySet());
  }
}
