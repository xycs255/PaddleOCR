package com.xycs.vmbench.labapp;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 远程实验室 Android 侧的共享常量（纯 Java）：Messenger 消息号、Bundle 键、限额、通知号、引擎侧的 blocked 码。
 * :lab 进程、主进程、界面三方都读它；它不引用任何引擎类或 android 类。
 */
public final class LabProtocol {
  private LabProtocol() {}

  public static final int VERSION = 1;

  // ---- :lab(客户端) -> EngineCommandService ----
  public static final int C_HELLO = 1, C_CALL = 2, C_CANCEL = 3, C_SESSION_END = 4, C_PING = 5;
  // ---- EngineCommandService -> 客户端 ----
  public static final int S_STATE = 11, S_STARTED = 12, S_RESULT = 13, S_ERROR = 14, S_PONG = 15;
  // ---- UI(LabClient) -> LabService ----
  public static final int U_REGISTER = 21, U_UNREGISTER = 22, U_STOP = 23, U_SET_TOKEN = 24, U_CLEAR_TOKEN = 25,
      U_GEN_KEY = 26, U_CLEAR_KEY = 27, U_SET_SETTINGS = 28, U_TEST_CONN = 29, U_SELF_CHECK = 30,
      U_GET_STATE = 31, U_HISTORY = 32, U_CLEAR_HISTORY = 33, U_PREFLIGHT = 34, U_RESET_ALL = 35;
  // ---- LabService -> UI ----
  public static final int L_STATE = 41, L_REPLY = 42;  // L_REPLY 带 K_REQ（请求号）+ 各自的结果键

  // ---- Bundle 键（全部小写短名，值只有 int/boolean/String/String[]/long） ----
  public static final String K_PROTO = "proto", K_REQ = "req", K_CID = "cid", K_ACTION = "act",
      K_PKEYS = "pk", K_PTYPES = "pt", K_PVALS = "pv",  // 参数：三个等长数组，类型码 i/b/s
      K_STATE = "st", K_CODE = "cd", K_DETAIL = "dt",
      K_MKEYS = "mk", K_MTYPES = "mt", K_MVALS = "mv",  // metrics
      K_DIGEST = "dg", K_REASON = "rs", K_ERR = "er";
  /** HELLO 的键 */
  public static final String K_SESSION = "ss", K_TIERS = "ti", K_HEADLESS = "hl", K_TEXT = "tx", K_RAMP = "rp", K_GNET = "gn";
  /** S_STATE（引擎状态）的键 */
  public static final String K_FG = "fg", K_INTERACTIVE = "ia", K_ENGINE_RUNNING = "er2", K_BOOTED = "bt",
      K_UI_BUSY_VM = "bv", K_UI_BUSY_GPU = "bg", K_TS = "ts";
  /** SessionInfo 的键 */
  public static final String K_PHASE = "ph", K_SID = "sid", K_REMAIN = "rm", K_DURATION = "du", K_END = "en",
      K_CUR = "cu", K_QUEUED = "qd", K_HANDLED = "hd", K_BADCMDS = "bc", K_PENDW = "pw", K_LASTERR = "le",
      K_LINKED = "lk", K_TOKEN_SET = "ts2", K_KEY_SET = "ks", K_LAST4 = "l4", K_KID = "kid", K_NOTIF_OK = "no",
      K_RAMP_OK = "ro";

  // ---- 限额 ----
  /** 单条 Messenger 消息里所有字符串总长（Binder 事务缓冲 1 MB 要和别的共用） */
  public static final int MAX_BUNDLE_CHARS = 96_000;
  /** digest 文字上限；超出在 LabWire 里截断（只丢文字） */
  public static final int MAX_DIGEST_CHARS = 30_000;
  public static final long STATE_PUSH_MS = 2_000, STATE_STALE_MS = 6_000, CALL_NO_REPLY_GRACE_MS = 15_000;
  public static final int MAX_ENGINE_CALLS = 2;
  public static final int MAX_METRICS = 24;
  public static final int MAX_METRIC_STR = 64;

  // ---- Intent / 通知 ----
  public static final String ACTION_START = "com.xycs.vmbench.lab.START", ACTION_STOP = "com.xycs.vmbench.lab.STOP";
  public static final String EXTRA_MINUTES = "minutes", EXTRA_TIERS = "tiers", EXTRA_RAMP = "ramp";
  public static final String CH_SESSION = "lab-session", CH_ENDED = "lab-ended";
  public static final int NOTIF_SESSION = 71, NOTIF_ENDED = 72;

  /** 在 :lab 里就地处理、永远不发给主进程的动作 */
  public static final Set<String> PROC_LOCAL = set("lab.ping", "lab.selftest", "lab.off", "cancel", "history.list",
      "root.virt", "root.cpufreq", "root.thermal", "root.selinux", "root.sample");
  /** 文字回传开关管的动作：输出里有开机摘要 / 控制台 / 日志文字（另外 vm.boot 且 digest=true 也算，见 {@link #isTextGated}） */
  public static final Set<String> TEXT_GATED = set("digest.collect", "log.tail", "vm.netdiag", "vm.scene", "vm.check");

  /** 这条动作的输出文字是否受「文字回传」开关管（vm.boot 要看 digest 参数）。 */
  public static boolean isTextGated(String action, boolean digestParam) {
    return TEXT_GATED.contains(action) || ("vm.boot".equals(action) && digestParam);
  }

  /** 引擎侧代码（Result.code，核心要求 [a-z0-9_.:-]{1,32}） */
  public static final String B_FG = "blocked:needs_foreground", B_SCREEN = "blocked:needs_screen", B_ROOT = "blocked:no_root",
      B_ROOT_DENIED = "blocked:root_denied", B_HEADLESS = "blocked:headless", B_TIER = "blocked:tier_off",
      B_THERMAL = "blocked:thermal", B_NO_VM = "blocked:no_vm", B_NOT_BOOTED = "blocked:not_booted",
      B_VM_RUNNING = "blocked:vm_running", B_RELAUNCH = "blocked:needs_relaunch", B_NO_RENDERER = "blocked:no_renderer",
      B_GUEST_NET = "blocked:guest_net_on", B_RAMP_OFF = "blocked:ramp_off", B_PHANTOM = "blocked:phantom_limit",
      B_BUSY = "blocked:engine_busy", B_SMOOTH = "blocked:smooth_busy";

  private static Set<String> set(String... s) {
    return Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(s)));
  }
}
