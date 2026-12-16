package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import android.os.SystemClock;
import com.xycs.vmbench.VmEngine;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 主进程里「一条白名单动作怎么跑」的唯一路径：远程命令（EngineCommandService）和本机试跑（LocalRun）都走这里。
 * 负责：动作表第二道校验、档位门、互斥组占用、前台门、处理器调用、异常不外泄、输出整形（文字门/限额）、会话结束清理。
 * 不负责：验签/会话/账本（那是 :lab 里核心的事）。这里不碰网络、不碰令牌。
 */
public final class LabBridge {
  /** 一次调用的来源：远程（来自 HELLO）还是本机试跑 */
  public static final class Origin {
    final Set<String> tiers;
    final boolean headless, textReturn, ramp, guestNet;
    final boolean local;

    Origin(Set<String> tiers, boolean headless, boolean textReturn, boolean ramp, boolean guestNet, boolean local) {
      this.tiers = Collections.unmodifiableSet(new HashSet<String>(tiers));
      this.headless = headless;
      this.textReturn = textReturn;
      this.ramp = ramp;
      this.guestNet = guestNet;
      this.local = local;
    }

    public static Origin remote(LabWire.Hello h) {
      return new Origin(h.tiers, h.headless, h.textReturn, h.ramp, h.guestNet, false);
    }

    /** 本机试跑：全档位、可无头、文字全回（用户就在手机上看）；ramp 只在用户确认过的那次调用里放行。 */
    public static Origin local(boolean ramp) {
      return new Origin(new HashSet<String>(ActionRegistry.TIERS), true, true, ramp, true, true);
    }

    public Set<String> tiers() {
      return tiers;
    }
  }

  private static LabBridge inst;

  public static synchronized LabBridge get(Context app) {
    if (inst == null) inst = new LabBridge(app.getApplicationContext());
    return inst;
  }

  private final Context app;
  private final Object facadeLock = new Object();
  private volatile EngineFacade facade;
  private volatile Map<String, ActionHandler> catalog;
  private final Map<String, AtomicReference<String>> owner = new ConcurrentHashMap<String, AtomicReference<String>>();
  private final List<Runnable> cleanups = new ArrayList<Runnable>();
  private volatile boolean startedByLab;

  LabBridge(Context app) {
    this.app = app;
    for (String g : ActionRegistry.MUTEX_GROUPS) owner.put(g, new AtomicReference<String>());
  }

  /** 测试用：不走 get() 单例，直接造一个带假目录和假引擎的桥。 */
  static LabBridge forTest(Context app, Map<String, ActionHandler> handlers, EngineFacade fake) {
    LabBridge b = new LabBridge(app);
    b.catalog = handlers;  // 不拷贝：测试可以在造桥之后再往表里加处理器
    b.facade = fake;
    return b;
  }

  /** 引擎窄接口；第一次需要时才造（造它会创建 VmEngine）。 */
  EngineFacade facade() {
    EngineFacade f = facade;
    if (f != null) return f;
    synchronized (facadeLock) {
      if (facade == null) facade = new RealEngineFacade(app);
      return facade;
    }
  }

  private Map<String, ActionHandler> catalog() {
    Map<String, ActionHandler> c = catalog;
    if (c != null) return c;
    synchronized (facadeLock) {
      if (catalog == null) catalog = HandlerCatalog.build();
      return catalog;
    }
  }

  /** 引擎快照；引擎还没被创建过（也没有注入的假引擎）时返回 null——查状态不该把引擎建出来。 */
  EngineFacade.Snap snapIfAvailable() {
    EngineFacade f = facade;
    if (f == null) {
      if (!VmEngine.exists()) return null;
      f = facade();
    }
    try {
      return f.snap();
    } catch (RuntimeException e) {
      return null;
    }
  }

  // ------------------------------------------------------------------ 互斥

  /**
   * 不是 lab 自己持有的「活动」才返回非 null（简短 ASCII 说明）。"vm"：测速/机制测试/导入/下载/开关机中……；
   * "gpu"：GPU 探路在跑或上次卡住。虚拟机开着本身不算活动（只是状态）。lab 自己正占着这个组时返回 null（那是它自己的活动）。
   */
  public String busyGroup(String group) {
    AtomicReference<String> o = owner.get(group);
    if (o == null || o.get() != null) return null;
    EngineFacade.Snap s = snapIfAvailable();
    if (s == null || !s.activityBusy(group)) return null;
    return describeBusy(s, group);
  }

  static String describeBusy(EngineFacade.Snap s, String group) {
    if ("vm".equals(group)) {
      if (s.perfBusy) return "perf";
      if (s.benchBusy) return "bench";
      if (s.m1Busy) return "m1";
      if (s.sceneBusy) return "scene";
      if (s.smoothBusy) return "smooth";
      if (s.ksuBusy) return "ksu";
      if (s.importing || s.importingSys) return "import";
      if (s.downloading) return "download";
      if (s.job != null) return "job";
      if (s.booting) return "booting";
      if (s.shuttingDown) return "shutdown";
      return "busy";
    }
    if (s.gpuBusy) return "gpu_run";
    return "gpu_stuck";
  }

  /** 谁占着这个组（调用 id），没人占返回 null。给测试和状态用。 */
  String ownerOf(String group) {
    AtomicReference<String> o = owner.get(group);
    return o == null ? null : o.get();
  }

  // ------------------------------------------------------------------ 执行

  public EngineLink.Result run(String callId, ActionSpec spec, Params p, Origin origin, EngineLink.Cancel cancel) {
    if (spec == null || ActionRegistry.get(spec.name) != spec) return EngineLink.Result.failed("bad_action", "");
    if (LabProtocol.PROC_LOCAL.contains(spec.name)) return EngineLink.Result.failed("bad_action", "local_only");
    if (!origin.tiers.contains(spec.tier)) return EngineLink.Result.failed(LabProtocol.B_TIER, "");
    AtomicReference<String> slot = "none".equals(spec.mutex) ? null : owner.get(spec.mutex);
    if (slot != null && !slot.compareAndSet(null, callId)) return EngineLink.Result.failed(LabProtocol.B_BUSY, "group=" + spec.mutex);
    boolean keepGroup = false;
    try {
      if (spec.fg && !LabFg.isForeground(app)) return EngineLink.Result.failed(LabProtocol.B_FG, "");
      if (cancel != null && cancel.isCancelled()) return cancelled(cancel);
      ActionHandler h = catalog().get(spec.name);
      if (h == null) return EngineLink.Result.failed("no_handler", "");
      CtxImpl ctx = new CtxImpl(spec, origin, cancel);
      EngineLink.Result r;
      try {
        r = h.run(p, ctx);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return cancelled(cancel);
      } catch (Throwable e) {
        // 不外泄异常原文：只留类的简名
        return EngineLink.Result.failed("handler_error", simpleName(e));
      }
      if (r != null && r.metrics != null && isTrue(r.metrics.get("started_by_lab"))) markStartedByLab();  // 处理器没调 markVmStartedByLab 时的兜底
      // vm.stop 停成功了：之后用户手动开的那台不是 lab 起的，会话结束时不该被一起关掉
      if ("vm.stop".equals(spec.name) && r != null && "done".equals(r.state)) startedByLab = false;
      keepGroup = holdGpuGroupWhileBusy(spec, slot, callId);
      return shape(spec, p, origin, r);
    } finally {
      if (slot != null && !keepGroup) slot.compareAndSet(callId, null);
    }
  }

  private static boolean isTrue(Object o) {
    return Boolean.TRUE.equals(o) || Integer.valueOf(1).equals(o);
  }

  private static EngineLink.Result cancelled(EngineLink.Cancel c) {
    String why = c == null ? null : c.reason();
    return new EngineLink.Result("cancelled", sanitizeCode(why == null ? "cancelled" : why), "", null, null);
  }

  static String sanitizeCode(String s) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < s.length() && sb.length() < 32; i++) {
      char c = s.charAt(i);
      sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == ':' || c == '-' ? c : '_');
    }
    return sb.length() == 0 ? "cancelled" : sb.toString();
  }

  static String simpleName(Throwable e) {
    String n = e.getClass().getSimpleName();
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < n.length() && sb.length() < 60; i++) {
      char c = n.charAt(i);
      sb.append((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' ? c : '_');
    }
    return sb.length() == 0 ? "error" : sb.toString();
  }

  /**
   * GPU 探针取消不了：处理器可能先返回（取消/超时）而引擎那边还在跑。这时组占用保持到 gpuBusy 真的落下，
   * 免得下一条命令撞上。返回 true = 释放交给后台线程了。
   */
  private boolean holdGpuGroupWhileBusy(final ActionSpec spec, final AtomicReference<String> slot, final String callId) {
    if (slot == null || !"gpu".equals(spec.mutex)) return false;
    EngineFacade.Snap s = snapIfAvailable();
    if (s == null || !s.gpuBusy) return false;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        long end = SystemClock.elapsedRealtime() + 4 * 60_000L;
        try {
          while (SystemClock.elapsedRealtime() < end) {
            Thread.sleep(500);
            EngineFacade.Snap n = snapIfAvailable();
            if (n == null || !n.gpuBusy) break;
          }
        } catch (InterruptedException ignore) {
          // 收到中断就放行
        } finally {
          slot.compareAndSet(callId, null);
        }
      }
    }, "lab-gpu-release");
    t.setDaemon(true);
    t.start();
    return true;
  }

  /** 输出整形：状态/码/metrics 合规；文字门；digest 截断。 */
  EngineLink.Result shape(ActionSpec spec, Params p, Origin origin, EngineLink.Result r) {
    if (r == null) return EngineLink.Result.failed("bad_result", "null");
    String state = r.state;
    if (!("done".equals(state) || "failed".equals(state) || "cancelled".equals(state))) state = "failed";
    Map<String, Object> m = r.metrics;
    String text = r.digestText;
    boolean gated = LabProtocol.isTextGated(spec.name, p.has("digest") && p.getBool("digest"));
    if (gated && !origin.textReturn) {
      text = null;
      Map<String, Object> mm = new LinkedHashMap<String, Object>(m);
      mm.put("text_off", Integer.valueOf(1));
      m = mm;
    }
    if (text != null && text.length() > LabProtocol.MAX_DIGEST_CHARS) text = text.substring(0, LabProtocol.MAX_DIGEST_CHARS);
    EngineLink.Result out = new EngineLink.Result(state, r.code, r.detail, m, text);
    String bad = LabWire.checkResultForBridge(out);
    if (bad != null) return EngineLink.Result.failed("bad_result", bad);
    return out;
  }

  // ------------------------------------------------------------------ 会话结束

  void registerCleanup(Runnable r) {
    synchronized (cleanups) {
      cleanups.add(r);
    }
  }

  void markStartedByLab() {
    startedByLab = true;
  }

  /**
   * 会话结束 / 连接断开 / 服务销毁：按登记的相反顺序跑清理（还原 pref 等，每个清理的异常互相隔离）；
   * 如果这次会话里有虚拟机是 lab 起的、引擎还在跑，就 shutdown()（用户手点开的不动）。
   */
  public void endSession(String reason) {
    List<Runnable> todo;
    synchronized (cleanups) {
      todo = new ArrayList<Runnable>(cleanups);
      cleanups.clear();
    }
    for (int i = todo.size() - 1; i >= 0; i--) {
      try {
        todo.get(i).run();
      } catch (RuntimeException ignore) {
        // 一个清理失败不该挡住别的
      }
    }
    boolean mine = startedByLab;
    startedByLab = false;
    if (mine) {
      try {
        EngineFacade.Snap s = snapIfAvailable();
        if (s != null && (s.running || s.booting)) facade().shutdown();
      } catch (RuntimeException ignore) {
        // 尽力
      }
    }
  }

  // ------------------------------------------------------------------ ActionCtx

  private final class CtxImpl implements ActionCtx {
    private final Origin origin;
    private final EngineLink.Cancel cancel;
    private final long deadline;
    private final Waits waits = new Waits();

    CtxImpl(ActionSpec spec, Origin origin, EngineLink.Cancel cancel) {
      this.origin = origin;
      this.cancel = cancel == null ? new EngineLink.Cancel() : cancel;
      this.deadline = SystemClock.elapsedRealtime() + spec.timeoutS * 1000L - 5000L;
    }

    @Override
    public Context app() {
      return app;
    }

    @Override
    public EngineFacade engine() {
      return facade();
    }

    @Override
    public boolean cancelled() {
      return cancel.isCancelled();
    }

    @Override
    public String cancelReason() {
      return cancel.reason();
    }

    @Override
    public long deadlineElapsedMs() {
      return deadline;
    }

    @Override
    public boolean foreground() {
      return LabFg.isForeground(app);
    }

    @Override
    public boolean headlessBootAllowed() {
      return origin.headless;
    }

    @Override
    public boolean textReturnAllowed() {
      return origin.textReturn;
    }

    @Override
    public boolean rampAllowed() {
      return origin.ramp;
    }

    @Override
    public boolean guestNetAllowed() {
      return origin.guestNet;
    }

    @Override
    public Set<String> tiers() {
      return origin.tiers;
    }

    @Override
    public void onSessionEnd(Runnable r) {
      registerCleanup(r);
    }

    @Override
    public void markVmStartedByLab() {
      markStartedByLab();
    }

    @Override
    public Waits waits() {
      return waits;
    }
  }
}
