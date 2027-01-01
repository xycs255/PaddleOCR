package com.xycs.vmbench

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.getOrNull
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
  if (!engine.isRunning(c)) return Txt(stringResource(R.string.phone_off), Ty.Body, p.grey)
  if (engine.shuttingDown) return GlassButton(stringResource(R.string.phone_force), {
    close()
    stopVm(c)
  }, Modifier.fillMaxWidth(), red = true)
  val reopen = restartNeedsReopen(c)
  val busy = if (reopen) relaunchBusy() else null
  Txt(powerNote(reopen, busy, waiting(c) != null), Ty.Value, p.grey, Modifier.padding(horizontal = 4.dp))
  Spacer(Modifier.height(16.dp))
  Two(bigText(), { m ->
    GlassButton(stringResource(if (reopen && busy == null) R.string.phone_restart_both else R.string.base_restart), {
      close()
      restartNow(c)
    }, m)
  }, { m ->
    GlassButton(stringResource(R.string.phone_turn_off), {
      close()
      shutdownNow(c)
    }, m)
  }, 12.dp)
}

/** 重启、关机前写的。reopen = 改过要重开 App 才生效的图形设置；busy = 正在做的活，这时不能重开；next = 有等着下次开机生效的设置 */
internal fun powerNote(reopen: Boolean, busy: String?, next: Boolean): String = when {
  busy != null -> Words.get(R.string.phone_restart_busy, busy)
  reopen -> listOf(Words.get(R.string.phone_restart_reopen), relaunchNote()).filter { it.isNotEmpty() }.joinToString("\n")
  next -> Words.get(R.string.phone_restart_apply)
  else -> Words.get(R.string.phone_unsaved)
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
    engine.reopen(c)?.let { AppState.host.toast(said(it)) }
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
