package com.xycs.vmbench


/**
 * 「停用 Root 模块后开机」：开着的就重启，关着的就开机。先把后果写清楚——模块不是只停这一次，KernelSU 会给每个模块写停用标记。
 * 开关（KsuSafeBoot.PREF）由引擎在开机时取走、写回关；取消、开不了机时不能留着，所以确认之后、真要开机之前才写。
 */
fun safeBootVm(c: VmConfig) {
  if (!engine.isRunning(c)) engine.cannotStart(c)?.let {
    AppState.host.toast(said(it))
    return
  }
  val again = engine.isRunning(c)
  val relaunch = restartNeedsReopen(c)
  if (relaunch && !again && relaunchBlocked()) return
  AppState.confirm(
    Words.get(R.string.phone_mods_ask),
    listOfNotNull(Words.get(R.string.phone_mods_sub), if (relaunch) Words.get(R.string.phone_switch_reopen) else null, if (relaunch) relaunchNote().ifEmpty { null } else null).joinToString("\n"),
    Words.get(if (again) R.string.phone_mods_restart else R.string.phone_mods_start),
  ) {
    val running = engine.isRunning(c)  // 弹着框的时候可能已经开了或停了
    val why = if (running) null else engine.cannotStart(c)
    if (why != null) {
      AppState.host.toast(said(why))
      return@confirm
    }
    if (!running && restartNeedsReopen(c) && relaunchBlocked()) return@confirm  // 要在写开关之前
    store.prefs().edit().putBoolean(KsuSafeBoot.PREF, true).commit()  // 重开 App 会马上结束进程，要等它写完
    when {
      running -> if (!restartNeedsReopen(c) || relaunchBlocked()) engine.restart() else engine.reopen(c)
      restartNeedsReopen(c) -> AppState.host.relaunch(c.id)
      else -> startVm(c)
    }
    AppState.refresh()
  }
}
