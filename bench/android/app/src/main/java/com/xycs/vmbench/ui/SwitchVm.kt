package com.xycs.vmbench

// 同时只能开一台：想开另一台时，一步「关掉那台并开这台」。真正的活在 VmEngine.switchTo（那台正常关机，关好了再开这台）。

/** 挡着这台、正开着的另一台；没有就 null */
fun otherRunning(c: VmConfig): VmConfig? = engine.current?.takeIf { engine.running() && it.id != c.id }

/** 正等着别的那台关机，关好自动开这台 */
fun waitingToStart(c: VmConfig): Boolean = engine.startNext() == c.id

/** 开机按钮上的字：plain 是平时的（「开机」「再开一次」） */
fun startLabel(c: VmConfig, plain: String): String {
  val o = otherRunning(c) ?: return plain
  if (waitingToStart(c)) return "正在关「${shortName(o)}」…"
  return "关掉「${shortName(o)}」并开这台"
}

private fun shortName(c: VmConfig) = if (c.name.length > 8) c.name.take(7) + "…" else c.name

/** 开机按钮能不能点：另一台开着时也能点（点了走 switchVmConfirm） */
fun canPressStart(c: VmConfig): Boolean =
  if (otherRunning(c) != null) !waitingToStart(c) else engine.cannotStart(c) == null

/** 关掉 other，关好了开 c（先确认） */
fun switchVmConfirm(other: VmConfig, c: VmConfig, onYes: () -> Unit = {}) {
  val reopen = engine.needsRelaunch(c) || engine.gfxModeStale()
  if (reopen && relaunchBlocked()) return
  AppState.confirm(
    "关掉「${other.name}」，开「${c.name}」？",
    "同时只能开一台。「${other.name}」会正常关机（没保存的内容会丢），关好后自动开「${c.name}」。" +
      if (reopen) "两台的分辨率或渲染方式不一样，中间 App 会自己重开一次。" + relaunchNote() else "",
    "关掉并开机",
  ) {
    val why = engine.switchTo(c)
    if (why != null) AppState.host.toast(why)
    else {
      AppState.autoEnterOnce = null
      onYes()
    }
  }
}

/** 这台改过的图形设置（图形方式、分辨率、渲染方式）要重开 App 才生效：普通重启不换进程，改了也没用 */
fun restartNeedsReopen(c: VmConfig): Boolean = engine.needsRelaunch(c) || engine.gfxModeStale()

/** 重启这台（先确认）。改过要重开 App 才生效的东西，就关机、重开 App、再开机；有别的活在做、不能重开 App 时照普通的重启，说明白 */
fun restartVm(c: VmConfig) {
  val reopen = restartNeedsReopen(c)
  val busy = if (reopen) relaunchBusy() else null
  if (!reopen || busy != null) {
    AppState.confirm("重启「${c.name}」？", if (busy != null) "改过的图形设置这次还不会生效：要重开 App，可是正在$busy。" else null, "重启") { engine.restart() }
    return
  }
  AppState.confirm(
    "重启「${c.name}」？",
    "改过的图形设置（图形方式、分辨率或渲染方式）要重开 App 才生效。会先正常关机，App 自己重开一次，再自动开这台。" + relaunchNote(),
    "关机并重开",
  ) {
    if (!relaunchBlocked()) engine.reopen(c)?.let { AppState.host.toast(it) }
  }
}

private fun relaunchBusy(): String? = engine.job ?: if (engine.importingSys) "导入系统" else null

/** 重开 App 会把正在导入的系统打断、白做：拦下来 */
fun relaunchBlocked(): Boolean {
  val what = relaunchBusy() ?: return false
  AppState.host.toast("这一步要重开 App，正在$what，等它做完再来")
  return true
}

/** 正在下载时重开 App：下载会停，已下的留着 */
fun relaunchNote(): String =
  if (engine.downloading || engine.gsi.active) "正在下的系统镜像会停下，已下的部分留着，重开后在首页点「继续」。" else ""
