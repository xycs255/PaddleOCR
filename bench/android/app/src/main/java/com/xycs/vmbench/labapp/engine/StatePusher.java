package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import android.os.SystemClock;
import com.xycs.vmbench.labapp.LabWire;

/**
 * 每 2 秒算一份引擎状态给 :lab 的缓存（EngineLink.foreground()/mutexBusy() 读缓存，不做同步 binder 调用）。
 * 只读标志：不碰锁、不调 digestNow；引擎还没被创建过时只填前台/亮屏。
 */
final class StatePusher {
  private final Context app;
  private final LabBridge bridge;

  StatePusher(Context app, LabBridge bridge) {
    this.app = app;
    this.bridge = bridge;
  }

  LabWire.EngineState compute() {
    LabWire.EngineState s = new LabWire.EngineState();
    s.fg = LabFg.processForeground(app);
    s.interactive = LabFg.isInteractive(app);
    EngineFacade.Snap n = bridge.snapIfAvailable();
    if (n != null) {
      s.engineRunning = n.running;
      s.booted = n.booted;
    }
    s.uiBusyVm = bridge.busyGroup("vm");
    s.uiBusyGpu = bridge.busyGroup("gpu");
    s.ts = SystemClock.elapsedRealtime();
    return s;
  }
}
