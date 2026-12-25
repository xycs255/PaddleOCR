package com.xycs.vmbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 画面工具面板（样稿 FTools）：从下面升起的面板，盖在画面上，点遮罩收起。画面页私有。
// 面板关着的时候什么都不组合；开着的时候，会变的只有几处（正在读取条、录屏的计时、测流畅度的进度、关机 / 强制停止）各自读自己的状态，
// 面板本身不读 tick，所以不会拖着面板整个重组。

/** 面板入口：state 为 false 时什么都不画。landscape = 手机现在是不是横着的（决定「横屏 / 竖屏」那格写什么、一行放几个） */
@Composable
internal fun ToolsSheetHost(c: VmConfig, state: MutableState<Boolean>, landscape: Boolean) {
  if (!state.value) return
  // 面板开着时，返回键先关面板（比页面根那个转发给虚拟机的先）
  BackHandler { state.value = false }
  ToolsSheet(c, landscape) { state.value = false }
}

private const val SMOOTH_WHAT = "约 2 分钟：静止、桌面、抽屉、Settings 各 10 秒，结果在诊断摘要。测的时候 App 会自己在画面上划动，请别碰。"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolsSheet(c: VmConfig, landscape: Boolean, close: () -> Unit) {
  val p = LocalPal.current
  // 升起 200 毫秒：只在画的时候读，不重组；系统关了动画就直接出现
  val still = rememberReduceMotion()
  val up = remember { Animatable(if (still) 1f else 0f) }
  LaunchedEffect(Unit) { up.animateTo(1f, tween(200)) }
  val noRipple = remember { MutableInteractionSource() }
  BoxWithConstraints(Modifier.fillMaxSize()) {
    // 遮罩：点一下收起
    Box(
      Modifier.fillMaxSize().drawBehind { drawRect(p.scrim, alpha = up.value) }
        .clickable(noRipple, null, role = Role.Button, onClick = close)
        .semantics { contentDescription = "收起工具，回到画面" },
    )
    Column(
      Modifier.align(Alignment.BottomCenter).widthIn(max = if (landscape) 680.dp else 560.dp).fillMaxWidth()
        .heightIn(max = maxHeight * 0.94f)
        .graphicsLayer { translationY = (1f - up.value) * size.height }
        .clip(RoundedCornerShape(topStart = Dim.RDialog, topEnd = Dim.RDialog)).background(p.bg)
        // 面板上的空白处点一下不要穿到遮罩上
        .pointerInput(Unit) { detectTapGestures { } }
        .semantics { paneTitle = "工具" }
        // 画面页的系统栏是藏起来的：用 IgnoringVisibility，面板最后一行才不会落在底部手势区里；横屏躲开刘海
        .windowInsetsPadding(
          WindowInsets.navigationBarsIgnoringVisibility.union(WindowInsets.displayCutout)
            .union(WindowInsets.systemGestures.only(WindowInsetsSides.Bottom))
            .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
        )
        .verticalScroll(rememberScrollState())
        .padding(start = Dim.Edge, end = Dim.Edge, top = 10.dp, bottom = Dim.Bottom),
    ) {
      // 小横条
      Box(Modifier.align(Alignment.CenterHorizontally).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(p.edge))
      Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt("工具", Ty.Title, modifier = Modifier.weight(1f).semantics { heading() })
        CircleIconButton(Ic.Close, "收起", close, modifier = Modifier.offset(x = 12.dp))
      }
      NowReading(c)
      Tools(c, landscape, close)
      Line()
      Keys()
      Line()
      More(c, close)
      EndButtons(c, close)
    }
  }
}

@Composable
private fun Line() = Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(LocalPal.current.line))

/** 正在读取条：真的在读手机的位置、相机、传感器时才有；点了那一项马上改成关闭。Readings.now 是引擎推来的状态，不用读 tick */
@Composable
private fun NowReading(c: VmConfig) {
  val r = Readings.now
  if (!r.any) return
  Column(Modifier.padding(top = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (r.loc != LocRead.None) ReadingBar("正在读取你的${if (r.loc == LocRead.Fine) "准确" else "大概"}位置", since(r.locSince), Ic.Location,
      "关掉定位" to { engine.setLocation(c, DevHub.OFF, c.lat, c.lng) })
    if (r.camera) ReadingBar("正在读取你的镜头", since(r.cameraSince), Ic.Camera, "关掉相机" to { engine.setCamera(c, CamHub.OFF) })
    if (r.sensors) ReadingBar("正在读取你的晃动", since(r.sensorsSince), Ic.Sensors, "关掉传感器" to { engine.setSensors(c, false) })
  }
}

private fun since(t: Long): String? = if (t > 0) clock(t) + " 开始" else null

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
      ListRow("刷新率", value = if (c.refresh == 0) "自动" else RefreshRate.name(c.refresh), icon = Ic.RefreshRate, chevron = true, onClick = { close(); chooseRefresh(c) {} })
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
