package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.labapp.engine.ActionCtx;
import com.xycs.vmbench.labapp.engine.EngineFacade;
import com.xycs.vmbench.labapp.engine.ResultParsers;
import java.io.File;

/** GPU 探针类动作的收尾：读这次新存的探针文件，数 G0 行、取判决，结构化的 G0 行当 digest。 */
final class GpuCommon {
  private GpuCommon() {}

  /** 探针文件存盘时本来就封顶 150 KB */
  private static final int MAX_FILE = 160 * 1024;

  /**
   * prefix 是探针文件名前缀（固定名单）；wallStart 之后（留 2 秒误差）存的最新一份才算这次的。
   * extra：调用方先放好的指标（如 ramp）；extraText：接在 G0 行后面的文字（已清洗），可为 null。
   */
  static EngineLink.Result finish(ActionCtx ctx, String prefix, long wallStart, H.M extra, String extraText) {
    EngineFacade f = ctx.engine();
    File file = f.newestLog(prefix, wallStart - 2000);
    if (file == null) return H.failed("probe_nolog");
    String raw = ReadHandlers.readTail(file, MAX_FILE);
    ResultParsers.G0 g = ResultParsers.g0(raw);
    H.M m = extra == null ? new H.M() : extra;
    m.i("g0_pass", g.pass).i("g0_fail", g.fail).i("g0_skip", g.skip).s("gate", g.gate);
    String text = ResultParsers.g0Lines(raw, H.MAX_TEXT);
    if (extraText != null && !extraText.isEmpty() && text.length() + extraText.length() + 2 <= H.MAX_TEXT) text = text + "\n" + extraText;
    return H.done(m, text);
  }
}
