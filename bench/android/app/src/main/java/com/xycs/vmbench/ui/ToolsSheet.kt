package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp

// 画面工具面板（样稿 FTools）：从下面升起的面板，盖在画面上，点遮罩收起。画面页私有。
// 面板关着的时候什么都不组合；开着的时候，会变的只有几处（正在读取条、录屏的计时、测流畅度的进度、关机 / 强制停止）各自读自己的状态，
// 面板本身不读 tick，所以不会拖着面板整个重组。

/** 面板入口：关着的时候什么都不画。landscape = 手机现在是不是横着的（决定「横屏 / 竖屏」那格写什么、一行放几个） */
@Composable
internal fun ToolsSheetHost(c: VmConfig, state: MutableState<Boolean>, landscape: Boolean) {
  val close = { state.value = false }
  // 面板开着时，返回键先关面板（比页面根那个转发给虚拟机的先）
  DragSheet(state.value, close, "工具", scrimDesc = "收起工具，回到画面", immersive = true, maxWidth = if (landscape) 680.dp else 560.dp) {
    ReadingBars(c, Modifier.padding(top = 4.dp, bottom = 8.dp))
    Tools(c, landscape, close)
    Line()
    Keys()
    Line()
    More(c, close)
    EndButtons(c, close)
  }
}

private const val SMOOTH_WHAT = "约 2 分钟：静止、桌面、抽屉、Settings 各 10 秒，结果在诊断摘要。测的时候 App 会自己在画面上划动，请别碰。"

@Composable
private fun Line() = Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(LocalPal.current.line))

private class Tool(val icon: ImageVector, val label: String, val onClick: () -> Unit)

/** 一格一个的工具：竖着一行四个，横着一行八个（字调得很大时还是四个） */
@Composable
private fun Tools(c: VmConfig, landscape: Boolean, close: () -> Unit) {
  // 虚拟机横着就是「竖屏」；老的渲染器转不了虚拟机，只转手机，看手机的方向
  val turned = if (VmGfx.canRotate()) engine.rotation.landscape() else landscape
  val items = remember(landscape, turned) {
    listOf(
      Tool(Ic.Keyboard, "输入文字") { close(); typeText() },
      Tool(Ic.ScanCamera, "截图") { close(); screenshot() },
      null,  // 录屏：字会变，单独画
      Tool(Ic.Rotate, if (turned) "竖屏" else "横屏") { close(); rotateVm(c, !turned) },
      Tool(Ic.Download, "装应用") { close(); importApk() },
      Tool(Ic.Document, "传文件") { close(); AppState.go(Route.Transfer(c.id)) },
      Tool(Ic.Clipboard, "剪贴板") { close(); AppState.go(Route.Transfer(c.id)) },
      Tool(Ic.Window, "小窗") { close(); enterPipNow() },
    )
  }
  for (row in items.chunked(if (landscape && !bigText()) 8 else 4)) ToolLine {
    for (t in row) if (t == null) RecordTool(Modifier.weight(1f), close) else ToolButton(t.icon, t.label, t.onClick, Modifier.weight(1f))
  }
}

/** 一行工具：左右各多出去 12，字和页边对得上 */
@Composable
private fun ToolLine(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) = Row(Modifier.fillMaxWidth().bleed(), content = content)

/** 比外面宽 24（左右各 12） */
private fun Modifier.bleed() = layout { m, c ->
  val out = 12.dp.roundToPx()
  val w = c.maxWidth + 2 * out
  val q = m.measure(c.copy(minWidth = w, maxWidth = w))
  layout(c.maxWidth, q.height) { q.place(-out, 0) }
}

/** 录屏那一格：录着的时候图标在琥珀圆里，字是「停止 01:24」。只有画面、没有声音，开始时的提示里会说 */
@Composable
private fun RecordTool(modifier: Modifier, close: () -> Unit) {
  val on = ScreenRec.state == VmRecorder.RECORDING
  ToolButton(if (on) Ic.StopRecord else Ic.Record, recordLabel(), { close(); toggleRecord() }, modifier, active = on)
}

/** 虚拟机的按键：按了面板不收 */
@Composable
private fun Keys() {
  // 静音只管手机放不放出来，立刻生效；这次开机没有声卡就不放这一格
  var muted by remember { mutableStateOf(VmSound.muted()) }
  ToolLine {
    val m = Modifier.weight(1f)
    ToolButton(Ic.Power, "电源键", { VmScreen.pressKey(VmScreen.KEY_POWER) }, m)
    ToolButton(Ic.VolumeDown, "音量 −", { VmScreen.pressKey(VmScreen.KEY_VOLUMEDOWN) }, m)
    ToolButton(Ic.VolumeUp, "音量 +", { VmScreen.pressKey(VmScreen.KEY_VOLUMEUP) }, m)
    if (VmSound.live()) ToolButton(Ic.Mute, if (muted) "取消静音" else "静音", {
      muted = !muted
      VmSound.setMuted(muted)
    }, m, on = muted) else Spacer(m)
  }
}

@Composable
private fun More(c: VmConfig, close: () -> Unit) {
  // 测流畅度：开发者选项里打开了才显示
  val smooth = remember { store.prefs().getBoolean("smoothBtn", false) }
  Column {
    CompositionLocalProvider(LocalRowInset provides 0.dp) {
      ListRow("刷新率", value = if (c.refresh == 0) "自动" else "${c.refresh} Hz", icon = Ic.RefreshRate, chevron = true, onClick = { close(); chooseRefresh(c) {} })
      ListRow("快照", value = "先关机", icon = Ic.History, chevron = true, enabled = false, onClick = {})
      ListRow("自检", value = "功能挨个试一遍", icon = Ic.Pulse, chevron = true, divider = smooth, onClick = { close(); AppState.go(Route.SelfCheck(c.id)) })
      if (smooth) SmoothRow(close)
    }
  }
}

/** 测流畅度：在测的时候写着进度（引擎的 smoothLabel）；点了先说明要多久、会做什么 */
@Composable
private fun SmoothRow(close: () -> Unit) {
  AppState.tick
  val busy = engine.smoothLabel
  ListRow("测流畅度", value = busy ?: "约 2 分钟", icon = Ic.Gauge, chevron = true, divider = false, onClick = {
    close()
    if (busy != null) engine.measureSmoothness()  // 已经在测：引擎会提示「正在测」
    else AppState.confirm("测流畅度", SMOOTH_WHAT, "开始测") { engine.measureSmoothness() }
  })
}

/** 重启 / 关机（已经在关机时变成「强制停止」，和别处一样走 stopVm） */
@Composable
private fun EndButtons(c: VmConfig, close: () -> Unit) {
  AppState.tick
  Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    PillButton("重启", { close(); restartVm(c) }, Modifier.weight(1f), PillKind.Secondary)
    PillButton(if (engine.shuttingDown) "强制停止" else "关机", { close(); stopVm(c) }, Modifier.weight(1f), PillKind.Quit)
  }
}
