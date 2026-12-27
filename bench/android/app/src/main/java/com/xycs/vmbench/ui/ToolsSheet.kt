package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

// 画面工具面板：从下面升起的面板，盖在画面上，点遮罩、往下拖收起。画面页私有。这台的事在最上面，常用的八个在最下面，手够得着。
// 面板关着的时候什么都不组合；开着的时候，会变的只有几处（正在读取条、录屏的计时、测流畅度的进度、刷新率、剪贴板、关机 / 强制停止）
// 各自读自己的状态，面板本身不读 tick，所以不会拖着面板整个重组。

/** 面板入口：关着的时候什么都不画。landscape = 手机现在是不是横着的（决定「横屏 / 竖屏」那格写什么、一行放几个） */
@Composable
internal fun ToolsSheetHost(c: VmConfig, state: MutableState<Boolean>, landscape: Boolean) {
  val close = { state.value = false }
  val wide = landscape && !bigText()  // 横着一行八个，字调得很大时还是四个
  // 放不下、要滑的时候（横着、字很大、屏幕矮）常用的先出来，不然一打开看不见
  val roomy = !landscape && !bigText() && LocalConfiguration.current.screenHeightDp >= 600
  // 面板开着时，返回键先关面板（比页面根那个转发给虚拟机的先）
  DragSheet(state.value, close, "工具", scrimDesc = "收起工具，回到画面", immersive = true, maxWidth = if (landscape) 680.dp else 560.dp) {
    ReadingBars(c, Modifier.padding(top = 4.dp, bottom = 8.dp))
    if (!roomy) {
      Daily(c, landscape, wide, close)
      Line()
    }
    if (wide) ToolLine {
      ThisVm(c, close)
      Keys()
    } else ToolLine { ThisVm(c, close) }
    RefreshPart(c)
    ClipPart(c)
    if (!wide) ToolLine { Keys() }
    SmoothPart(close)
    if (roomy) {
      Line()
      Daily(c, landscape, wide, close)
    }
  }
}

private const val SMOOTH_WHAT = "约 2 分钟：静止、桌面、抽屉、Settings 各 10 秒，结果在诊断摘要。测的时候 App 会自己在画面上划动，请别碰。"

@Composable
private fun Line() = Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(LocalPal.current.line))

/** 一行工具：左右各多出去 12，字和页边对得上 */
@Composable
private fun ToolLine(content: @Composable RowScope.() -> Unit) = Row(Modifier.fillMaxWidth().bleed(), content = content)

/** 比外面宽 24（左右各 12） */
private fun Modifier.bleed() = layout { m, c ->
  val out = 12.dp.roundToPx()
  val w = c.maxWidth + 2 * out
  val q = m.measure(c.copy(minWidth = w, maxWidth = w))
  layout(c.maxWidth, q.height) { q.place(-out, 0) }
}

/** 字调得很大时一格放不下五个字：在说得通的地方断开 */
@Composable
private fun fold(a: String, b: String) = if (bigText()) a + "\n" + b else a + b

// ---------------- 画面里直接用的三个：按键条上记着上次用的是哪个 ----------------

internal enum class ScreenTool(val icon: ImageVector, val label: String, private val act: () -> Unit) {
  Type(Ic.Keyboard, "输入文字", { typeText() }),
  Shot(Ic.ScanCamera, "截图", { screenshot() }),
  Record(Ic.Record, "录屏", { toggleRecord() });

  fun use() {
    store.prefs().edit().putString(PREF, name).apply()
    act()
  }

  companion object {
    private const val PREF = "lastTool"
    fun last(): ScreenTool = store.prefs().getString(PREF, null).let { n -> entries.firstOrNull { it.name == n } } ?: Shot
  }
}

// ---------------- 常用的八个 ----------------

@Composable
private fun Daily(c: VmConfig, landscape: Boolean, wide: Boolean, close: () -> Unit) {
  if (wide) ToolLine {
    NearTools(close)
    FarTools(c, landscape, close)
  } else {
    ToolLine { FarTools(c, landscape, close) }
    ToolLine { NearTools(close) }
  }
}

@Composable
private fun RowScope.FarTools(c: VmConfig, landscape: Boolean, close: () -> Unit) {
  val m = Modifier.weight(1f)
  // 虚拟机横着就是「竖屏」；老的渲染器转不了虚拟机，只转手机，看手机的方向
  val turned = if (VmGfx.canRotate()) engine.rotation.landscape() else landscape
  ToolButton(Ic.Rotate, if (turned) "竖屏" else "横屏", { close(); rotateVm(c, !turned) }, m)
  ToolButton(Ic.Window, "小窗", { close(); enterPipNow() }, m)
  ToolButton(Ic.Upload, "发文件", { close(); sendFileToVm() }, m)
  ToolButton(Ic.Document, "取回文件", { close(); AppState.go(Route.GuestFiles(c.id)) }, m)
}

@Composable
private fun RowScope.NearTools(close: () -> Unit) {
  val m = Modifier.weight(1f)
  for (t in ScreenTool.entries) if (t == ScreenTool.Record) RecordTool(m, close) else ToolButton(t.icon, t.label, { close(); t.use() }, m)
  ToolButton(Ic.Download, "装应用", { close(); importApk() }, m)
}

/** 录屏那一格：录着的时候图标在琥珀圆里，字是「停止 01:24」。只有画面、没有声音，开始时的提示里会说 */
@Composable
private fun RecordTool(modifier: Modifier, close: () -> Unit) {
  val on = ScreenRec.state == VmRecorder.RECORDING
  ToolButton(if (on) Ic.StopRecord else Ic.Record, recordLabel(), { close(); ScreenTool.Record.use() }, modifier, active = on)
}

// ---------------- 这台 ----------------

/** 拍快照（要先关机，点了会说）、设置、自检、重启和关机 */
@Composable
private fun RowScope.ThisVm(c: VmConfig, close: () -> Unit) {
  val m = Modifier.weight(1f)
  ToolButton(Ic.History, "拍快照", { close(); takeSnapshot(c) }, m)
  ToolButton(Ic.Gear, fold("这台的", "设置"), { close(); AppState.go(Route.VmSettings(c.id)) }, m)
  ToolButton(Ic.Pulse, "自检", { close(); AppState.go(Route.SelfCheck(c.id)) }, m)
  PowerTool(c, m, close)
}

@Composable
private fun PowerTool(c: VmConfig, modifier: Modifier, close: () -> Unit) {
  AppState.tick
  ToolButton(Ic.Power, if (engine.shuttingDown) fold("强制", "停止") else fold("重启、", "关机"), { close(); openPower(c) }, modifier, red = true)
}

/** 刷新率：当场选，马上换。换不了的系统只剩 60 Hz，写明为什么 */
@Composable
private fun RefreshPart(c: VmConfig) {
  val tick = AppState.tick
  val set = c.refresh
  val v = remember(c.id, set, tick) { engine.refreshView(c) }
  val fixed = v.how == RefreshRate.OLD || v.how == RefreshRate.GUEST || v.how == RefreshRate.FIXED
  val hz = if (fixed) listOf(0, RefreshRate.BASE) else listOf(0) + v.choices.toList() + (if (set != 0 && set !in v.choices) listOf(set) else emptyList())
  Row(Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
    AppIcon(Ic.RefreshRate, null, size = Dim.IconRow)
    Spacer(Modifier.width(Dim.IconGap))
    Txt("刷新率", Ty.Row, modifier = Modifier.weight(1f))
    if (!fixed) Txt(if (v.how == RefreshRate.REBOOT) "重启后生效" else "马上生效", Ty.Small, LocalPal.current.grey)
  }
  OptionGroup(hz.map { Option(if (it == 0) "自动" else "$it Hz") }, if (fixed) 1 else hz.indexOf(set), { i ->
    engine.setRefresh(c, hz[i])
    AppState.refresh()
  }, Modifier.padding(top = 8.dp), enabled = !fixed, label = "刷新率")
  if (refreshOdd(v)) Txt(RefreshRate.text(v), Ty.Small, LocalPal.current.grey, Modifier.padding(top = 8.dp))
}

/** 选的和实际的对不上、换不了：下面写一句。平常不写 */
private fun refreshOdd(v: RefreshRate.View): Boolean =
  v.how != RefreshRate.LIVE || v.problem != null || v.off() || v.visible && v.granted > 0 && v.want > RefreshRate.round(v.granted)

/** 剪贴板同步：当场的开关。助手没起来时写原因、能重试 */
@Composable
private fun ClipPart(c: VmConfig) {
  AppState.tick
  ToggleRow("剪贴板", "复制的文字两边互通，密码也会过去", c.clipSync, {
    engine.setClipSync(c, it)
    AppState.refresh()
  }, leading = Ic.Clipboard, divider = false, on = "共享", off = "不共享", modifier = Modifier.padding(top = 6.dp))
  if (c.clipSync && engine.booted() && engine.clip.state == GuestClip.FAILED) Callout(
    "剪贴板助手没起来：${engine.clip.why ?: "原因不明"}", Tone.Danger, Ic.Warn, action = "重试" to { engine.clip.start() },
    modifier = Modifier.padding(bottom = 4.dp),
  )
}

/** 虚拟机的按键：按了面板不收 */
@Composable
private fun RowScope.Keys() {
  // 静音只管手机放不放出来，立刻生效；这次开机没有声卡就不放这一格
  var muted by remember { mutableStateOf(VmSound.muted()) }
  val m = Modifier.weight(1f)
  ToolButton(Ic.Power, "电源键", { VmScreen.pressKey(VmScreen.KEY_POWER) }, m)
  ToolButton(Ic.VolumeDown, "音量 −", { VmScreen.pressKey(VmScreen.KEY_VOLUMEDOWN) }, m)
  ToolButton(Ic.VolumeUp, "音量 +", { VmScreen.pressKey(VmScreen.KEY_VOLUMEUP) }, m)
  if (VmSound.live()) ToolButton(Ic.Mute, if (muted) "取消静音" else "静音", {
    muted = !muted
    VmSound.setMuted(muted)
  }, m, on = muted) else Spacer(m)
}

/** 测流畅度：「开发与测试 → 图形」里打开了才显示。在测的时候写着进度（引擎的 smoothLabel）；点了先说明要多久、会做什么 */
@Composable
private fun SmoothPart(close: () -> Unit) {
  if (!remember { store.prefs().getBoolean("smoothBtn", false) }) return
  AppState.tick
  val busy = engine.smoothLabel
  Column {
    ListRow("测流畅度", value = busy ?: "约 2 分钟", icon = Ic.Gauge, chevron = true, divider = false, onClick = {
      close()
      if (busy != null) engine.measureSmoothness()  // 已经在测：引擎会提示「正在测」
      else AppState.confirm("测流畅度", SMOOTH_WHAT, "开始测") { engine.measureSmoothness() }
    })
  }
}
