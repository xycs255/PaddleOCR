package com.xycs.vmbench.labapp.engine;

/**
 * 引擎「开不了机」的中文原因 -> 给助手看的 ASCII 短码（Result.code 的后半段，前面加 "blocked:"）。
 * 引擎的原因是写给人看的中文，会带虚拟机的名字，不能原样发回去；这里只认固定的片段，认不出的一律 cannot_start。
 * ReasonCodesTest 读引擎源文件，每个片段都必须还在源文件里：引擎改了措辞，测试变红，提醒这里同步。
 */
public final class ReasonCodes {
  private ReasonCodes() {}

  /** {引擎原因里的固定片段, 短码}；顺序有意义（先匹配的先赢） */
  static final String[][] TABLE = {
    {"已经在运行", "already_running"},
    {"还开着，先关掉它", "other_vm_running"},
    {"正在启动", "booting"},
    {"GPU 探路在跑", "gpu_busy"},
    {"上次 GPU 探路卡住了", "gpu_busy"},
    {"没有安卓版内核", "no_kernel"},
    {"还没下载系统", "no_image"},
    {"导入系统已经删了", "gsi_missing"},
    {"同址模式（cohost=all）", "phantom_limit"},
    {"等它做完", "job_busy"},
  };

  /** 引擎说不能开机的原因 -> 短码；null（能开）-> null */
  public static String of(String why) {
    if (why == null) return null;
    for (String[] row : TABLE) if (why.contains(row[0])) return row[1];
    return "cannot_start";
  }

  /** 完整的 Result.code：blocked:短码 */
  public static String blockedCode(String why) {
    String c = of(why);
    return c == null ? null : "blocked:" + c;
  }

  /** Snap.gpuBlocked 一类的原因（GPU 探路不能开的原因）：要先停虚拟机 -> vm_running，其余 -> engine_busy */
  public static String gpuBlockedCode(String why) {
    if (why == null) return null;
    return why.contains("先停掉虚拟机") ? "blocked:vm_running" : "blocked:engine_busy";
  }
}
