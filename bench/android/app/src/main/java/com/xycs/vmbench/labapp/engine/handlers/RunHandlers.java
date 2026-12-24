package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.LabEngineAccess;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.engine.ActionCtx;
import com.xycs.vmbench.labapp.engine.ActionHandler;
import com.xycs.vmbench.labapp.engine.EngineFacade;
import com.xycs.vmbench.labapp.engine.ResultParsers;
import com.xycs.vmbench.labapp.engine.Waits;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * T1（运行测试）动作的处理器。引擎的入口一律按界面的调用方式调（start / shutdown / restart / perfRun / perfBoth / runBench /
 * m1Run / c0Run / sceneRun / netDiagnose / measureSmoothness / gpuProbeRun），每个动作：先逐条检查前置（不满足就 blocked:*，
 * 且一个引擎入口都不碰），再调入口，再按固定的完成条件轮询，每一步等待都有上限、都能被取消。
 * 引擎入口大多是「发了就不管」，所以「做完了没有」只能靠状态标志轮询；结果文字靠 listen() 捕获引擎弹出来的结果。
 */
public final class RunHandlers {
  private RunHandlers() {}

  /** 测速 7 项的键（PerfCompare.ROWS 的键，和 vmperf 一样） */
  static final String[] PERF_KEYS = {"syscall", "clock_gettime", "page_fault", "mmap_munmap", "pipe_pingpong", "fork_exit_wait", "fork_exec_wait"};

  public static Map<String, ActionHandler> all() {
    Map<String, ActionHandler> m = new LinkedHashMap<String, ActionHandler>();
    m.put("vm.boot", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return vmBoot(p, ctx);
      }
    });
    m.put("vm.stop", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return vmStop(p, ctx);
      }
    });
    m.put("vm.restart", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return vmRestart(ctx);
      }
    });
    m.put("bench.m0", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return benchM0(p, ctx);
      }
    });
    m.put("bench.m0.both", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return benchM0Both(ctx);
      }
    });
    m.put("bench.mech", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return benchMech(p, ctx);
      }
    });
    m.put("cohost.m1", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return cohostProbe(ctx, false);
      }
    });
    m.put("cohost.c0", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return cohostProbe(ctx, true);
      }
    });
    m.put("gpu.g0a", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return gpuG0a(ctx);
      }
    });
    m.put("gpu.g2", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return gpuG2(p, ctx);
      }
    });
    m.put("vm.netdiag", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return netDiag(ctx);
      }
    });
    m.put("vm.scene", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return scene(ctx);
      }
    });
    m.put("vm.check", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return check(ctx);
      }
    });
    m.put("vm.smooth", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return smooth(p, ctx);
      }
    });
    return m;
  }

  // ================================================================ 开机（vm.boot 与 gpu.g2 共用的前置）

  /** 开机前检查之一：没有这台虚拟机 / 客户机要联网但没放行。过了返回 null；一个引擎入口都没碰。 */
  private static EngineLink.Result precheckA(ActionCtx ctx, EngineFacade.VmRef ref) {
    if (ref == null) return H.blocked(LabProtocol.B_NO_VM);
    if (ref.net && !ctx.guestNetAllowed()) return H.blocked(LabProtocol.B_GUEST_NET);
    return null;
  }

  /**
   * 开机前检查之二（顺序固定）：要重开 App / 无头 / 引擎在忙 / 同址要先关子进程限制。
   * needPhantom：这次开机要用同址模式（vm.boot mode=fast、gpu.g2）。
   */
  private static EngineLink.Result precheckB(ActionCtx ctx, EngineFacade.VmRef ref, boolean needPhantom) {
    EngineFacade f = ctx.engine();
    if (f.needsRelaunch(ref) || f.gfxModeStale()) return H.blocked(LabProtocol.B_RELAUNCH);
    // 无头开机还没在真机上验证过：设置里没打开「允许无头开机」时，不在前台（亮屏、App 在前）就拒绝
    if (!ctx.foreground() && !ctx.headlessBootAllowed()) return H.blocked(LabProtocol.B_HEADLESS);
    if (H.engineBusy(f.snap())) return H.blocked(LabProtocol.B_BUSY);
    if (needPhantom && Boolean.FALSE.equals(f.phantomLimitOff())) return H.blocked(LabProtocol.B_PHANTOM);
    return null;
  }

  /** start() 之后确认引擎真的接了：busy（开机中）或虚拟机进程已在 */
  private static boolean accepted(EngineFacade f) {
    EngineFacade.Snap s = f.snap();
    return s.booting || s.running;
  }

  // ================================================================ vm.boot

  static EngineLink.Result vmBoot(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    boolean fast = "fast".equals(p.getStr("mode"));
    boolean cohost = p.getBool("cohostTest");
    int waitSec = p.getInt("waitSec");
    boolean wantDigest = p.getBool("digest");

    EngineFacade.VmRef ref = f.findVm(p.getStr("vm"));
    EngineLink.Result r = precheckA(ctx, ref);
    if (r != null) return r;
    EngineFacade.Snap s0 = f.snap();
    if (s0.running && s0.booted && ref.id.equals(s0.currentVmId)) {
      return H.done(new H.M().b("already_running", true).b("started_by_lab", false).s("tag", s0.bootTag).i("stage", s0.stage).s("fgs", H.fgs(s0.serviceNote)), null);
    }
    r = precheckB(ctx, ref, fast);
    if (r != null) return r;

    // 改选项之前先写还原日志；日志里有没还原的（别的调用正在改）就不改
    if (!f.guardPrefs()) return H.blocked(LabProtocol.B_BUSY, "prefs_guard");
    ctx.onSessionEnd(new Runnable() {
      @Override
      public void run() {
        f.restorePrefs();
      }
    });
    int oldRun = f.runMode();
    boolean oldCohost = f.cohostTestPref();
    long t0 = w.now();
    try {
      f.setRunMode(fast ? 1 : 0);
      f.setCohostTestPref(cohost);
      String why = f.cannotStart(ref);  // 选项改完再问一次：同址模式的检查看运行模式
      if (why != null) return H.blockedBy(why);
      f.start(ref);
      if (!accepted(f)) return H.failed("start_refused");
      ctx.markVmStartedByLab();
      f.setRunMode(oldRun);  // 引擎在 start() 里已经把运行模式锁存进这次开机
      if (cohost) {
        // 同址测试的选项在开机线程里（start() 返回之后）才读：等内核命令行建完（到了第一阶段）再还原
        Waits.Outcome o = w.until(ctx, 90_000, 500, new Waits.Cond() {
          @Override
          public boolean met() {
            EngineFacade.Snap x = f.snap();
            return x.stage >= 1 || (!x.booting && !x.running);
          }
        });
        if (o == Waits.Outcome.CANCELLED || o == Waits.Outcome.DEADLINE) return H.notMet(o, ctx, "timeout_inner");
      }
      f.setCohostTestPref(oldCohost);
    } finally {
      f.restorePrefs();
    }

    Waits.Outcome o = w.until(ctx, waitSec * 1000L, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        EngineFacade.Snap x = f.snap();
        return x.booted || (!x.booting && !x.running);
      }
    });
    EngineFacade.Snap e = f.snap();
    int bootS = H.clamp((w.now() - t0) / 1000);
    if (o != Waits.Outcome.MET) {
      if (o == Waits.Outcome.TIMEOUT) {
        // 不强停虚拟机：它可能只是慢，会话结束时由桥关掉
        return H.failed("boot_timeout", "stage=" + e.stage, new H.M().i("boot_s", bootS).i("stage", e.stage).b("started_by_lab", true), null);
      }
      return H.notMet(o, ctx, "boot_timeout");
    }
    H.M m = new H.M().i("boot_s", bootS).s("tag", e.bootTag).i("stage", e.stage).s("fgs", H.fgs(e.serviceNote)).b("started_by_lab", true);
    if (!e.booted) {
      // 虚拟机退出了、没开到完成
      String text = null;
      if (ctx.textReturnAllowed()) {
        o = w.pause(ctx, 2500);  // 开机线程退出时才存失败摘要
        if (o == Waits.Outcome.CANCELLED) return H.cancelled(ctx);
        List<java.io.File> ds = f.bootDigests(ref);
        if (ds != null && !ds.isEmpty()) text = H.cleanText(ReadHandlers.readTail(ds.get(0), 6000), 300, 6000);
      }
      return H.failed("boot_failed", "stage=" + e.stage, m, text);
    }
    String text = null;
    if (wantDigest && ctx.textReturnAllowed()) {
      String d = f.digestNow(ref);
      text = H.cleanText(d, 400, H.MAX_TEXT);
    }
    return H.done(m, text);
  }

  // ================================================================ vm.stop

  static EngineLink.Result vmStop(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    boolean force = "force".equals(p.getStr("how"));
    EngineFacade.Snap s = f.snap();
    // booting：进程还没起来，或者两次开机之间。这时停也算数，不然它过一会儿自己又开了
    if (!s.running && !s.booting) return H.done(new H.M().b("was_running", false).i("stop_s", 0), null);
    long t0 = w.now();
    if (force) f.forceStop();
    else if (!s.shuttingDown) f.shutdown();  // 已经在关机时再调一次 shutdown 会变成强停：不重复
    Waits.Outcome o = w.until(ctx, force ? 20_000 : 60_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        EngineFacade.Snap x = f.snap();
        return !x.running && !x.booting;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "stop_timeout");
    return H.done(new H.M().b("was_running", true).i("stop_s", (w.now() - t0) / 1000), null);
  }

  // ================================================================ vm.restart

  static EngineLink.Result vmRestart(ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!s.running || !s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (H.engineBusy(s)) return H.blocked(LabProtocol.B_BUSY);
    long t0 = w.now();
    f.restart();
    // 先看到「不再是开完机的状态」（重启命令要先送进去），再等重新开完机
    Waits.Outcome o = w.until(ctx, 90_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return !f.snap().booted;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "restart_timeout");
    o = w.until(ctx, 300_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        EngineFacade.Snap x = f.snap();
        return x.booted || (!x.booting && !x.running);
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "restart_timeout");
    EngineFacade.Snap e = f.snap();
    if (!e.booted) return H.failed("boot_failed", "stage=" + e.stage);  // 没开成，也不会自动换方式再开
    return H.done(new H.M().i("restart_s", (w.now() - t0) / 1000).s("tag", e.bootTag).i("stage", e.stage), null);
  }

  // ================================================================ bench.m0

  static EngineLink.Result benchM0(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (H.engineBusy(s) || s.perfPlan) return H.blocked(LabProtocol.B_BUSY);
    int settleMax = p.getInt("settleMaxSec");
    int rem = f.perfWaitRemainingSec();
    if (rem > 0) {
      // 刚开完机，系统还在忙：测速会被拒。自己等，最多等 settleMaxSec 秒
      if (rem > settleMax) return H.failed("settle_timeout", "remaining=" + rem);
      Waits.Outcome o = w.until(ctx, settleMax * 1000L, 1000, new Waits.Cond() {
        @Override
        public boolean met() {
          return f.perfWaitRemainingSec() <= 0;
        }
      });
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "settle_timeout");
    }
    long wall = w.wallMs();
    if (!f.perfRun()) return H.failed("perf_refused");
    Waits.Outcome o = w.until(ctx, 240_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return !f.snap().perfBusy;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "perf_timeout");  // 取消不了引擎里的测速：只是不再等
    EngineFacade.Snap e = f.snap();
    String slot = LabEngineAccess.perfSlotOf(e.bootTag);
    Map<String, Long> r = f.perfMetrics(slot);
    if (!fresh(r, wall)) return H.failed("perf_nodata");
    H.M m = new H.M().s("mode", slot).i("cpus", val(r, "meta.cpus")).i("idle", val(r, "meta.idle")).i("settle", val(r, "meta.settle"));
    for (String k : PERF_KEYS) {
      Long v = r.get("vm." + k);
      if (v != null) m.i("vm_" + k + "_ns", v.longValue());
    }
    for (String k : PERF_KEYS) {
      Long v = r.get("host." + k);
      if (v != null) m.i("host_" + k + "_ns", v.longValue());
    }
    return H.done(m, compare(f));
  }

  /** 记录是这次测的（存档时间在开始之后，留 2 秒误差）；没记录是 false */
  private static boolean fresh(Map<String, Long> r, long wallStart) {
    if (r == null) return false;
    Long at = r.get("meta.at");
    return at != null && at.longValue() >= wallStart - 2000;
  }

  private static long val(Map<String, Long> r, String k) {
    Long v = r.get(k);
    return v == null ? -1 : v.longValue();
  }

  private static String compare(EngineFacade f) {
    String t = f.compareText();
    return t == null ? null : H.cleanText(t, 300, 8000);
  }

  // ================================================================ bench.m0.both

  static EngineLink.Result benchM0Both(ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (H.engineBusy(s) || s.perfPlan) return H.blocked(LabProtocol.B_BUSY);
    if (Boolean.FALSE.equals(f.phantomLimitOff())) return H.blocked(LabProtocol.B_PHANTOM);
    if (!"seccomp".equals(s.bootTag) && !"cohost=all".equals(s.bootTag)) return H.failed("mode_unsupported");
    if (f.perfWaitRemainingSec() > 0) {
      Waits.Outcome o = w.until(ctx, 70_000, 1000, new Waits.Cond() {
        @Override
        public boolean met() {
          return f.perfWaitRemainingSec() <= 0;
        }
      });
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "settle_timeout");
    }
    long wall = w.wallMs();
    f.perfBoth();  // 引擎自己保存 / 还原运行模式计划
    Waits.Outcome o = w.until(ctx, 15_000, 250, new Waits.Cond() {
      @Override
      public boolean met() {
        EngineFacade.Snap x = f.snap();
        return x.perfPlan || x.perfBusy;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "perf_refused");
    o = w.until(ctx, 600_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        EngineFacade.Snap x = f.snap();
        return !x.perfPlan && !x.perfBusy;
      }
    });
    // 取消 / 超时：不中断引擎的计划（它自己有 30 分钟作废并还原运行模式），只是不再等
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "perf_timeout");
    Map<String, Long> sec = f.perfMetrics("seccomp"), co = f.perfMetrics("cohost");
    boolean ok = fresh(sec, wall) && fresh(co, wall);
    H.M m = new H.M().b("ok", ok);
    for (String k : PERF_KEYS) {
      Long v = sec.get("vm." + k);
      if (v != null) m.i("s_" + k + "_ns", v.longValue());
    }
    for (String k : PERF_KEYS) {
      Long v = co.get("vm." + k);
      if (v != null) m.i("c_" + k + "_ns", v.longValue());
    }
    return H.done(m, compare(f));
  }

  // ================================================================ bench.mech

  static EngineLink.Result benchMech(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    boolean uml = "uml".equals(p.getStr("target"));
    EngineFacade.Snap s = f.snap();
    if (uml && s.running) return H.blocked(LabProtocol.B_VM_RUNNING);
    if (s.benchBusy || s.gpuBusy) return H.blocked(LabProtocol.B_BUSY);
    f.runBench(uml);
    if (!f.snap().benchBusy) return H.failed("engine_refused");
    Waits.Outcome o = w.until(ctx, 280_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return !f.snap().benchBusy;
      }
    });
    if (o != Waits.Outcome.MET) {
      f.stopBench();  // 这个测试是我们起的：取消 / 超时就停掉
      return H.notMet(o, ctx, "bench_timeout");
    }
    String text = H.cleanText(f.benchLogTail(8000), 300, 8000);
    return H.done(new H.M().i("lines", H.countLines(text)), text);
  }

  // ================================================================ cohost.m1 / cohost.c0

  static EngineLink.Result cohostProbe(ActionCtx ctx, final boolean c0) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (s.m1Busy || s.gpuBusy) return H.blocked(LabProtocol.B_BUSY);
    final String titlePrefix = c0 ? "同址模式 C0" : "同址内核 M1";
    final AtomicReference<String> got = new AtomicReference<String>();
    AutoCloseable sub = f.listen(new EngineFacade.Events() {
      @Override
      public void onToast(String msg) {}

      @Override
      public void onResult(String title, String text) {
        if (title != null && title.startsWith(titlePrefix) && text != null) got.compareAndSet(null, text);
      }

      @Override
      public void onBooted(String vmId) {}
    });
    try {
      if (c0) f.c0Run();
      else f.m1Run();
      Waits.Outcome o = w.until(ctx, 2000, 100, new Waits.Cond() {
        @Override
        public boolean met() {
          return f.snap().m1Busy || got.get() != null;
        }
      });
      if (o == Waits.Outcome.TIMEOUT) return H.failed("engine_refused");  // 没有测试程序 / 被别的占着：引擎只弹了提示
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "engine_refused");
      o = w.until(ctx, c0 ? 80_000 : 60_000, 500, new Waits.Cond() {
        @Override
        public boolean met() {
          return !f.snap().m1Busy;
        }
      });
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, c0 ? "c0_timeout" : "m1_timeout");
      // 结果弹窗比标志晚一个主线程周期：再等一会
      o = w.until(ctx, 3000, 100, new Waits.Cond() {
        @Override
        public boolean met() {
          return got.get() != null;
        }
      });
      if (o == Waits.Outcome.CANCELLED || o == Waits.Outcome.DEADLINE) return H.notMet(o, ctx, "timeout_inner");
    } finally {
      try {
        sub.close();
      } catch (Exception ignore) {
        // 注销失败不影响结果
      }
    }
    String raw = ResultParsers.stripDeviceLine(got.get());
    H.M m = new H.M().b("has_result", raw != null).i("len", raw == null ? 0 : raw.length());
    if (c0) {
      int[] g = ResultParsers.c0(raw);
      if (g != null) m.i("c0_pass", g[0]).i("c0_total", g[1]);
    } else {
      ResultParsers.M1 r = ResultParsers.m1(raw);
      if (r.entryNs >= 0) m.i("entry_ns", r.entryNs);
      if (r.nativeNs >= 0) m.i("native_ns", r.nativeNs);
      m.b("gate_pass", r.pass);
    }
    return H.done(m, raw == null ? null : H.cleanText(raw, 300, 8000));
  }

  // ================================================================ gpu.g0a

  static EngineLink.Result gpuG0a(ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    String gb = f.snap().gpuBlocked;
    if (gb != null) return H.failed(com.xycs.vmbench.labapp.engine.ReasonCodes.gpuBlockedCode(gb));
    long wall = w.wallMs();
    f.gpuProbeRun(false);
    if (!f.snap().gpuBusy) return H.failed("engine_refused");
    Waits.Outcome o = w.until(ctx, 110_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return !f.snap().gpuBusy;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "gpu_timeout");  // GPU 探路取消不了：只是不再等，桥保持组占用到它真的跑完
    return GpuCommon.finish(ctx, "gpu-probe-", wall, new H.M(), null);
  }

  // ================================================================ gpu.g2

  static EngineLink.Result gpuG2(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    int waitSec = p.getInt("waitSec");
    EngineFacade.VmRef ref = f.findVm("first");
    EngineLink.Result r = precheckA(ctx, ref);
    if (r != null) return r;
    r = precheckB(ctx, ref, true);
    if (r != null) return r;
    if (f.snap().running) return H.blocked(LabProtocol.B_VM_RUNNING);
    if (!f.guardPrefs()) return H.blocked(LabProtocol.B_BUSY, "prefs_guard");
    ctx.onSessionEnd(new Runnable() {
      @Override
      public void run() {
        f.restorePrefs();
      }
    });
    long t0 = w.now();
    try {
      f.setGpuSelftestPref(true);  // 引擎在开机线程里取走并清零
      String why = f.cannotStart(ref);
      if (why != null) return H.blockedBy(why);
      f.start(ref);
      if (!accepted(f)) return H.failed("start_refused");
      ctx.markVmStartedByLab();
      // 等引擎把这个选项取走（它写回 false）再还原；提前还原会把自检悄悄关掉
      Waits.Outcome o = w.until(ctx, 90_000, 250, new Waits.Cond() {
        @Override
        public boolean met() {
          EngineFacade.Snap x = f.snap();
          return !f.gpuSelftestPref() || (!x.booting && !x.running);
        }
      });
      if (o == Waits.Outcome.CANCELLED || o == Waits.Outcome.DEADLINE) return H.notMet(o, ctx, "timeout_inner");
    } finally {
      f.restorePrefs();
    }
    Waits.Outcome o = w.until(ctx, waitSec * 1000L, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        EngineFacade.Snap x = f.snap();
        return !x.booting && !x.running;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "g2_timeout");  // 虚拟机留着，会话结束时由桥关
    int waitS = H.clamp((w.now() - t0) / 1000);
    o = w.pause(ctx, 2500);  // 开机线程收尾（关日志文件）
    if (o == Waits.Outcome.CANCELLED || o == Waits.Outcome.DEADLINE) return H.notMet(o, ctx, "timeout_inner");
    ResultParsers.G2 g = ResultParsers.g2(f.digestNow(ref));
    H.M m = new H.M().i("g2_pass", g.pass).i("g2_fail", g.fail).i("wait_s", waitS).s("gate", g.gate);
    String text = null;
    if (ctx.textReturnAllowed()) text = g.lines.isEmpty() ? null : g.lines;
    else m.i("text_off", 1);
    return H.done(m, text);
  }

  // ================================================================ vm.netdiag

  static final String NET_START = "==网络诊断==", NET_END = "==网络诊断结束==";

  /** 控制台里真正的输出行（不是命令回显：回显那一行带 "echo "） */
  private static boolean isMarker(String line, String marker) {
    String t = line == null ? "" : line.trim();
    return t.endsWith(marker) && !t.contains("echo ");
  }

  private static int countMarkers(List<String> lines, String marker) {
    int n = 0;
    for (String l : lines) if (isMarker(l, marker)) n++;
    return n;
  }

  static EngineLink.Result netDiag(ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (s.sceneBusy || s.smoothBusy) return H.blocked(LabProtocol.B_BUSY);
    final int before = countMarkers(f.consoleLines(), NET_END);
    f.netDiagnose();
    Waits.Outcome o = w.until(ctx, 40_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return countMarkers(f.consoleLines(), NET_END) > before;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "netdiag_timeout");
    List<String> ls = f.consoleLines();
    int e = -1, st = -1;
    for (int i = ls.size() - 1; i >= 0; i--) {
      if (e < 0 && isMarker(ls.get(i), NET_END)) e = i;
      else if (e >= 0 && isMarker(ls.get(i), NET_START)) {
        st = i;
        break;
      }
    }
    StringBuilder sb = new StringBuilder();
    if (e >= 0) {
      int from = st >= 0 ? st + 1 : Math.max(0, e - 60);
      for (int i = from; i < e; i++) sb.append(ls.get(i)).append('\n');
    }
    String text = H.cleanText(sb.toString(), 300, 6000);
    H.M m = new H.M().b("done", e >= 0).i("lines", H.countLines(text));
    // 控制台文字属于「文字回传」：关着就只回数字（桥那边还有一道）
    return H.done(m, ctx.textReturnAllowed() ? text : null);
  }

  // ================================================================ vm.scene

  static EngineLink.Result scene(ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (H.engineBusy(s)) return H.blocked(LabProtocol.B_BUSY);
    if (!f.sceneRun()) return H.failed("scene_refused");
    Waits.Outcome o = w.until(ctx, 330_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return !f.snap().sceneBusy;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "scene_timeout");
    if (!ctx.textReturnAllowed()) return H.done(new H.M().i("chars", 0).i("text_off", 1), null);
    EngineFacade.Snap e = f.snap();
    EngineFacade.VmRef ref = e.currentVmId.isEmpty() ? null : f.findVm(e.currentVmId);
    String d = f.digestNow(ref);  // 「现场」在摘要最前面
    String text = H.cleanText(d.length() > 12_000 ? d.substring(0, 12_000) : d, 400, 12_000);
    return H.done(new H.M().i("chars", text.length()), text);
  }

  // ================================================================ vm.check

  /** 一键自检。计数和没过的短名字总是回；原因那些字要用户开了「允许回传日志文字」 */
  static EngineLink.Result check(ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (H.engineBusy(s)) return H.blocked(LabProtocol.B_BUSY);
    EngineFacade.VmRef ref = s.currentVmId.isEmpty() ? null : f.findVm(s.currentVmId);
    if (ref == null) return H.blocked(LabProtocol.B_NO_VM);
    Map<String, String> old = f.selfCheckResult(ref);
    if (!f.selfCheckRun()) return H.failed("check_refused");
    Waits.Cond idle = new Waits.Cond() {
      @Override
      public boolean met() {
        return f.snap().job == null;
      }
    };
    Waits.Outcome o = w.until(ctx, 400_000, 500, idle);
    if (o != Waits.Outcome.MET) {
      f.selfCheckCancel();
      // 等它收完尾：不然紧接着的下一条动作会碰上「忙」。取消时执行器只给 5 秒，超过会被当成引擎卡住
      w.settle(ctx, o == Waits.Outcome.CANCELLED ? 3000 : 10_000, 200, idle);
      if (o != Waits.Outcome.TIMEOUT) return H.notMet(o, ctx, "check_timeout");
    }
    String bad = o == Waits.Outcome.TIMEOUT ? "check_timeout" : "check_incomplete";
    Map<String, String> r = f.selfCheckResult(ref);
    if (r == null || old != null && r.get("time").equals(old.get("time"))) return H.failed(bad);  // 一项都没做成就取消了
    H.M m = new H.M();
    for (String k : new String[] {"ok", "warn", "fail", "skip"}) m.i(k, Long.parseLong(r.get(k)));
    m.s("bad", r.get("bad"));
    String text = null;
    if (ctx.textReturnAllowed()) text = H.cleanText(r.get("text"), 300, 4000);
    else m.i("text_off", 1);
    // 没做完（超时、手机上点了取消、关机）：测出来的几项也带回去
    if (o != Waits.Outcome.MET || r.get("partial") != null) return H.failed(bad, "", m, text);
    return H.done(m, text);
  }

  // ================================================================ vm.smooth

  static EngineLink.Result smooth(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineFacade.Snap s = f.snap();
    if (!ctx.foreground()) return H.blocked(LabProtocol.B_FG);
    if (!s.surface) return H.blocked(LabProtocol.B_SCREEN);  // 要在虚拟机画面开着时测
    if (!s.booted) return H.blocked(LabProtocol.B_NOT_BOOTED);
    if (H.engineBusy(s)) return H.blocked(LabProtocol.B_BUSY);
    boolean oldSwipe = f.autoSwipe();
    try {
      f.setAutoSwipe(p.getBool("autoSwipe"));
      f.measureSmoothness();
      Waits.Outcome o = w.until(ctx, 2000, 100, new Waits.Cond() {
        @Override
        public boolean met() {
          return f.snap().smoothBusy;
        }
      });
      if (o == Waits.Outcome.TIMEOUT) return H.failed("engine_refused");
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "engine_refused");
      o = w.until(ctx, 330_000, 500, new Waits.Cond() {
        @Override
        public boolean met() {
          return !f.snap().smoothBusy;
        }
      });
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "smooth_timeout");
    } finally {
      f.setAutoSwipe(oldSwipe);
    }
    Waits.Outcome settled = w.pause(ctx, 2000);  // 结果段在结束线程里收尾
    if (settled == Waits.Outcome.CANCELLED || settled == Waits.Outcome.DEADLINE) return H.notMet(settled, ctx, "timeout_inner");
    if (!ctx.textReturnAllowed()) return H.done(new H.M().b("ran", true).i("text_off", 1), null);
    EngineFacade.Snap e = f.snap();
    EngineFacade.VmRef ref = e.currentVmId.isEmpty() ? null : f.findVm(e.currentVmId);
    String sec = ResultParsers.section(f.digestNow(ref), "画面流畅度");
    String text = sec == null ? null : H.cleanText(sec, 300, 8000);
    return H.done(new H.M().b("ran", true).b("found", text != null && !text.isEmpty()), text);
  }
}
