package com.xycs.vmbench.labapp.engine;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;

/** 一条白名单动作在主进程里的处理器（A 实现，LabBridge 调用）。 */
public interface ActionHandler {
  /**
   * 在池线程同步执行。不得抛异常（InterruptedException 除外）；结果必须是 done/failed/cancelled。
   * 等待期间至少每 500 ms 查一次 ctx.cancelled()；不得用 Thread.sleep 超过 1 s 一段。
   */
  EngineLink.Result run(Params p, ActionCtx ctx) throws InterruptedException;
}
