package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.engine.ActionCtx;
import com.xycs.vmbench.labapp.engine.ActionHandler;
import com.xycs.vmbench.labapp.engine.EngineFacade;
import com.xycs.vmbench.labapp.engine.ReasonCodes;
import com.xycs.vmbench.labapp.engine.ResultParsers;
import com.xycs.vmbench.labapp.engine.Waits;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * T2（重型）动作的处理器：gpu.g0b / gpu.g0c / gpu.qti。三条都会让 GPU 满载发热。
 * 公共前置：会话有 T2 档位（第三道档位门）、引擎没有挡住 GPU 探路。
 * GPU 探针取消不了：被取消 / 超时只是停止等待（返回 cancelled / 失败码），引擎那边跑完为止；
 * LabBridge 会把 gpu 互斥组保持到 gpuBusy 真的落下。
 */
public final class HeavyHandlers {
  private HeavyHandlers() {}

  public static Map<String, ActionHandler> all() {
    Map<String, ActionHandler> m = new LinkedHashMap<String, ActionHandler>();
    m.put("gpu.g0b", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return g0b(p, ctx);
      }
    });
    m.put("gpu.g0c", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return probe(ctx, 0);
      }
    });
    m.put("gpu.qti", new ActionHandler() {
      @Override
      public EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException {
        return probe(ctx, 1);
      }
    });
    return m;
  }

  /** T2 公共前置：档位、GPU 探路能不能开。过了返回 null。 */
  private static EngineLink.Result gate(ActionCtx ctx) {
    if (!ctx.tiers().contains("T2")) return H.blocked(LabProtocol.B_TIER);
    String gb = ctx.engine().snap().gpuBlocked;
    if (gb != null) return H.blocked(ReasonCodes.gpuBlockedCode(gb));
    return null;
  }

  // ---------------------------------------------------------------- gpu.g0b

  static EngineLink.Result g0b(Params p, ActionCtx ctx) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineLink.Result r = gate(ctx);
    if (r != null) return r;
    // 会弹全屏测试画面（GpuSurfActivity）：后台起不了。不去点亮屏幕，不用任何绕过前台限制的办法。
    if (!ctx.foreground()) return H.blocked(LabProtocol.B_FG);
    boolean ramp = p.getBool("ramp");
    if (ramp && !ctx.rampAllowed()) return H.blocked(LabProtocol.B_RAMP_OFF);
    boolean oldRamp = f.gpuRamp();
    long wall = w.wallMs();
    try {
      // 不论界面上的「同时跑内存斜坡」开没开，这次都按命令里的来；引擎在 gpuProbeRun 里同步锁存它
      f.setGpuRamp(ramp);
      f.gpuProbeRun(true);
      if (!f.snap().gpuBusy) return H.failed("engine_refused");
      Waits.Outcome o = w.until(ctx, 140_000, 500, new Waits.Cond() {
        @Override
        public boolean met() {
          return !f.snap().gpuBusy;
        }
      });
      if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "gpu_timeout");
    } finally {
      f.setGpuRamp(oldRamp);
    }
    // G0 行 + 原始 ioctl 追踪文件的开头一段（清成可见 ASCII）
    String extraText = null;
    boolean trace = false;
    File tr = f.newestLog("gpu-trace-", wall - 2000);
    if (tr != null) {
      trace = true;
      String raw = ReadHandlers.readTail(tr, 16 * 1024);
      extraText = "# trace\n" + H.cleanText(H.ascii(raw, 8000), 200, 8000);
    }
    return GpuCommon.finish(ctx, "gpu-probe-", wall, new H.M().b("ramp", ramp).b("trace", trace), extraText);
  }

  // ---------------------------------------------------------------- gpu.g0c（kind 0）/ gpu.qti（kind 1）

  static EngineLink.Result probe(ActionCtx ctx, int kind) throws InterruptedException {
    final EngineFacade f = ctx.engine();
    Waits w = ctx.waits();
    EngineLink.Result r = gate(ctx);
    if (r != null) return r;
    long wall = w.wallMs();
    if (kind == 0) f.gpuProbeRunC();
    else f.gpuProbeRunCQti();
    if (!f.snap().gpuBusy) return H.failed("engine_refused");
    Waits.Outcome o = w.until(ctx, 230_000, 500, new Waits.Cond() {
      @Override
      public boolean met() {
        return !f.snap().gpuBusy;
      }
    });
    if (o != Waits.Outcome.MET) return H.notMet(o, ctx, "gpu_timeout");
    if (kind == 0) return GpuCommon.finish(ctx, "gpu-g0c-", wall, new H.M(), null);
    EngineLink.Result fin = GpuCommon.finish(ctx, "gpu-g0cq-", wall, new H.M(), null);
    if (!"done".equals(fin.state)) return fin;
    // QTI 阶段真的跑了没有：看文本里有没有 qti.* 的检查行（跑不出数据时引擎保留旧结果、不并入）
    boolean ran = fin.digestText != null && ResultParsers.g0(fin.digestText).qtiRan;
    Map<String, Object> mm = new LinkedHashMap<String, Object>(fin.metrics);
    mm.put("qti_ran", Boolean.valueOf(ran));
    return EngineLink.Result.done(mm, fin.digestText);
  }
}
