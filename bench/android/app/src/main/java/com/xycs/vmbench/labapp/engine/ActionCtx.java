package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import java.util.Set;

/** 处理器能看到的运行环境（LabBridge 实现，A 消费）。 */
public interface ActionCtx {
  Context app();

  /** 引擎的窄接口，不是引擎本体（可在测试里换假实现） */
  EngineFacade engine();

  boolean cancelled();

  /** 第一个取消原因（timeout / user / session_end ...）；没取消为 null */
  String cancelReason();

  /** SystemClock.elapsedRealtime() 基准：spec.timeoutS 减 5 s 余量 */
  long deadlineElapsedMs();

  /** LabFg.isForeground(app) —— 实时判断 */
  boolean foreground();

  /** HELLO 里的 LabSettings.headlessBoot（本机试跑恒为 true） */
  boolean headlessBootAllowed();

  /** LabSettings.textReturn（本机试跑恒为 true，用于预览） */
  boolean textReturnAllowed();

  boolean rampAllowed();

  boolean guestNetAllowed();

  /** 本会话档位（本机试跑 = 全部） */
  Set<String> tiers();

  /** 登记「会话结束/连接断开/服务销毁」时要做的清理（还原 pref、关 lab 起的虚拟机）。后登记的先执行。 */
  void onSessionEnd(Runnable r);

  /** 这个调用启动了虚拟机：会话结束时由 LabBridge 用 shutdown() 关掉它（用户手点开的不动）。 */
  void markVmStartedByLab();

  Waits waits();
}
