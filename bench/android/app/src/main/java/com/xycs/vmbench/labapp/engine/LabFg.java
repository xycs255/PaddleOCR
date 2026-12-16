package com.xycs.vmbench.labapp.engine;

import android.app.ActivityManager;
import android.content.Context;
import android.os.PowerManager;

/**
 * 「App 在前台」的判断（fg 类动作的前提）。
 * 这是一道门而不是尽力而为：取不到、拿不准一律当「不在前台」（与 GpuProbeC.foregroundOk「取不到当前台」相反）。
 * Android 17 上 importance 的取值语义没有在真机上验证过，所以越界值也按 false 处理。
 */
public final class LabFg {
  private LabFg() {}

  /** U 的远程测试页设，VmActivity.applyKeepOn 读：会话开着时页面保持亮屏。 */
  public static volatile boolean keepScreenOn;

  /** 测试注入：非 null 时直接返回它。 */
  static volatile Boolean forTest;

  /** 本进程在前台（importance <= IMPORTANCE_FOREGROUND）且屏幕亮（isInteractive）。 */
  public static boolean isForeground(Context app) {
    Boolean t = forTest;
    if (t != null) return t.booleanValue();
    return processForeground(app) && isInteractive(app);
  }

  /** 只看进程重要性（不看亮屏）：importance <= IMPORTANCE_FOREGROUND；取不到 = false。 */
  public static boolean processForeground(Context app) {
    Boolean t = forTest;
    if (t != null) return t.booleanValue();
    try {
      ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
      ActivityManager.getMyMemoryState(info);
      return info.importance > 0 && info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    } catch (Throwable e) {
      return false;
    }
  }

  /** 屏幕亮着（取不到 = false）。 */
  public static boolean isInteractive(Context app) {
    Boolean t = forTest;
    if (t != null) return t.booleanValue();
    try {
      PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
      return pm != null && pm.isInteractive();
    } catch (Throwable e) {
      return false;
    }
  }
}
