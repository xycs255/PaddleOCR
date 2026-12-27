package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 电源按钮（首页的圆按钮、画面里的按键条和工具）打开的小面板：重启、关机。上面已经写了会丢什么，点了就做，不再问一遍。
// 别处的「重启」「关机」按钮照旧先问（restartVm、stopVm）。

/** 开好了的那台弹面板；正在自己试、正在关机、还没开完的，各自问各自的（停下 / 强制停止 / 停止开机） */
fun openPower(c: VmConfig) {
  if (engine.trialOn(c) || engine.shuttingDown || !engine.booted()) stopVm(c)
  else AppState.sheet = SheetSpec(c.name) { close -> PowerBody(c, close) }
}

@Composable
private fun PowerBody(c: VmConfig, close: () -> Unit) {
  AppState.tick
  val p = LocalPal.current
  if (!engine.isRunning(c)) return Txt("已经关机了。", Ty.Body, p.grey)
  if (engine.shuttingDown) return PillButton("强制停止", {
    close()
    stopVm(c)
  }, Modifier.fillMaxWidth(), PillKind.Quit, height = Dim.ButtonBig)
  val reopen = restartNeedsReopen(c)
  val busy = if (reopen) relaunchBusy() else null
  Txt(powerNote(reopen, busy, waiting(c) != null), Ty.Body, p.grey)
  val restart = @Composable { m: Modifier ->
    PillButton(if (reopen && busy == null) "关机并重开" else "重启", {
      close()
      restartNow(c)
    }, m, PillKind.Secondary, Ic.Refresh, height = Dim.ButtonBig)
  }
  val off = @Composable { m: Modifier ->
    PillButton("关机", {
      close()
      shutdownNow(c)
    }, m, PillKind.Quit, Ic.Power, height = Dim.ButtonBig)
  }
  val top = Modifier.padding(top = 16.dp)
  if (bigText()) Column(top, verticalArrangement = Arrangement.spacedBy(12.dp)) {
    restart(Modifier.fillMaxWidth())
    off(Modifier.fillMaxWidth())
  } else Row(top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    restart(Modifier.weight(1f))
    off(Modifier.weight(1f))
  }
}

/** 重启、关机前说的。reopen = 改过要重开 App 才生效的图形设置；busy = 正在做的活，这时不能重开；next = 有等着下次开机生效的设置 */
internal fun powerNote(reopen: Boolean, busy: String?, next: Boolean): String = "没保存的内容会丢。" + when {
  busy != null -> "改过的图形设置这次还不会生效：要重开 App，可是正在$busy。"
  reopen -> "改过的图形设置要重开 App 才生效：会先正常关机，App 自己重开一次，再自动开这台。" + relaunchNote()
  next -> "改过的设置这次一起生效。"
  else -> ""
}

/** 面板开着的时候状态可能变了：点的时候再看一眼 */
private fun gone(c: VmConfig): Boolean {
  if (!engine.isRunning(c)) return true
  if (engine.shuttingDown) stopVm(c) else return false  // 再关一次就是拔电源，要问
  return true
}

private fun shutdownNow(c: VmConfig) {
  if (gone(c)) return
  leaveScreen(c, false)
  engine.shutdown()
}

private fun restartNow(c: VmConfig) {
  if (gone(c)) return
  if (restartNeedsReopen(c) && relaunchBusy() == null) {
    leaveScreen(c, false)
    engine.reopen(c)?.let { AppState.host.toast(it) }
    return
  }
  if (leaveScreen(c, true)) AppState.autoEnterOnce = true  // 从画面里点的重启：开好了接着回画面
  engine.restart()
}

/**
 * 在画面里关机、重启：先收起画面，回到的那页看得到「正在关机」和「强制停止」。下面那页不是首页、也不是这台的页面（从滑动测试之类进来的），
 * 或者是重启要看进度，就到这台的页面。不在画面里返回 false
 */
private fun leaveScreen(c: VmConfig, toDetail: Boolean): Boolean {
  if (AppState.top != Route.Screen(c.id)) return false
  val under = AppState.stack.getOrNull(AppState.stack.lastIndex - 1)
  if (under == Route.Detail(c.id) || under == Route.Home && !toDetail) AppState.back() else AppState.reset(Route.Detail(c.id))
  return true
}
