package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

// 同时只能开一台：想开另一台时，一步「关掉那台并开这台」。真正的活在 VmEngine.switchTo（那台正常关机，关好了再开这台）。

/** 挡着这台、正开着的另一台；没有就 null */
fun otherRunning(c: VmConfig): VmConfig? = engine.current?.takeIf { engine.running() && it.id != c.id }

/** 正等着别的那台关机，关好自动开这台 */
fun waitingToStart(c: VmConfig): Boolean = engine.startNext() == c.id

/** 另一台开着时，这台的开机按钮（这台的页面、没开起来、刚建好都用它）。other 是开着那台的名字；waiting = 已经点过了，在等它关 */
@Composable
fun SwitchHereButton(name: String, other: String, waiting: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) =
  MainButton(stringResource(R.string.phone_switch), onClick, modifier, busy = if (waiting) stringResource(R.string.phone_switching) else null, desc = if (waiting) null else stringResource(R.string.phone_switch_desc, other, name))

/** 关掉 other，关好了开 c（先确认） */
fun switchVmConfirm(other: VmConfig, c: VmConfig, onYes: () -> Unit = {}) {
  val reopen = engine.needsRelaunch(c) || engine.gfxModeStale()
  if (reopen && relaunchBlocked()) return
  AppState.confirm(
    Words.get(R.string.phone_switch_ask, other.name, c.name),
    listOfNotNull(Words.get(R.string.phone_switch_sub, other.name), if (reopen) Words.get(R.string.phone_switch_reopen) else null, if (reopen) relaunchNote().ifEmpty { null } else null).joinToString("\n"),
    Words.get(R.string.phone_switch_yes),
  ) {
    val why = engine.switchTo(c)
    if (why != null) AppState.host.toast(said(why))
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
  AppState.confirm(Words.get(R.string.phone_restart_x, c.name), powerNote(reopen, busy, waiting(c) != null), Words.get(if (reopen && busy == null) R.string.phone_restart_both else R.string.base_restart)) {
    if (!reopen || busy != null) engine.restart()
    else if (!relaunchBlocked()) engine.reopen(c)?.let { AppState.host.toast(said(it)) }
  }
}

/** 有这些活在做时不能重开 App，给人看的一句（「正在创建快照」）；正在下载不算，见 [relaunchNote] */
internal fun relaunchBusy(): String? = engine.job?.let { jobText(it) } ?: if (engine.importingSys) Words.get(R.string.phone_busy_import) else if (engine.rom.busy()) Words.get(R.string.phone_busy_rom) else null

/** 重开 App 会把正在导入的系统、正在做的检查打断、白做：拦下来 */
fun relaunchBlocked(): Boolean {
  val what = relaunchBusy() ?: return false
  AppState.host.toast(Words.get(R.string.phone_busy_reopen, what))
  return true
}

/** 正在下载时重开 App：下载会停，已下的留着 */
fun relaunchNote(): String = if (engine.downloading || engine.gsi.active) Words.get(R.string.phone_pause_dl) else ""
