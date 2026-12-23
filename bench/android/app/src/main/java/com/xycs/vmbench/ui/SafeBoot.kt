package com.xycs.vmbench

/**
 * 「用安全模式开一次」：开着的就重启，关着的就开机。先把后果说清楚——模块不是只停这一次，KernelSU 会给每个模块写停用标记。
 * 开关（KsuSafeBoot.PREF）由引擎在开机时取走、写回关；取消、开不了机时不能留着，所以确认之后、真要开机之前才写。
 */
fun safeBootVm(c: VmConfig) {
  if (!engine.isRunning(c)) engine.cannotStart(c)?.let {
    AppState.host.toast(it)
    return
  }
  val again = engine.isRunning(c)
  val relaunch = !again && (engine.needsRelaunch(c) || engine.gfxModeStale())
  if (relaunch && relaunchBlocked()) return
  AppState.confirm(
    if (again) "重启进 KernelSU 安全模式？" else "用 KernelSU 安全模式开机？",
    "开机时 App 替你连按三下音量下。进去以后所有模块都会停用，而且以后开机也停着，要用哪个得到管理器里重新打开。KernelSU 本身和 root 照常可用。" +
      if (relaunch) "\n\n这台的分辨率（或渲染方式）和刚才开过的不一样，会先重开 App，再自动开机。" + relaunchNote() else "",
    if (again) "重启" else "开机",
  ) {
    val running = engine.isRunning(c)  // 弹着框的时候可能已经开了或停了
    val why = if (running) null else engine.cannotStart(c)
    if (why != null) {
      AppState.host.toast(why)
      return@confirm
    }
    if (!running && (engine.needsRelaunch(c) || engine.gfxModeStale()) && relaunchBlocked()) return@confirm  // 要在写开关之前
    store.prefs().edit().putBoolean(KsuSafeBoot.PREF, true).commit()  // 重开 App 会马上结束进程，要等它写完
    when {
      running -> engine.restart()
      engine.needsRelaunch(c) || engine.gfxModeStale() -> AppState.host.relaunch(c.id)
      else -> startVm(c)
    }
    AppState.refresh()
  }
}
