package com.xycs.vmbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 画面工具面板（S10）：从下面升起的面板，盖在画面上，点遮罩收起。画面页私有。
// 面板关着的时候什么都不组合；开着的时候，会变的只有两处（测流畅度的进度、关机 / 强制停止）各自读 tick，
// 面板本身不读，所以不会拖着面板整个重组。

private fun vec(vararg paths: String): ImageVector =
  ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
    for (s in paths) {
      addPath(
        PathParser().parsePathString(s).toNodes(),
        fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
      )
    }
  }.build()

/** 音量 + / −：喇叭 + 加号 / 减号（样稿的图标） */
private val VolUp = vec("M3 9.5h3.5L11 6v12l-4.5-3.5H3z", "M15 12h6M18 9v6")
private val VolDown = vec("M3 9.5h3.5L11 6v12l-4.5-3.5H3z", "M15 12h6")
private val VolMute = vec("M3 9.5h3.5L11 6v12l-4.5-3.5H3z", "M15.5 9.5l5 5M20.5 9.5l-5 5")

/** 刷新率：屏幕里一条来回的波 */
private val RateIcon = vec("M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M7 12h2l2-4 2.5 8 2-4H17")

/** 面板入口：state 为 false 时什么都不画。landscape = 手机现在是不是横着的（决定「横屏 / 竖屏」那格写什么、格子几列） */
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
  val e = engine
  // 测流畅度：开发者选项里打开了才显示（原来的开关）
  val showSmooth = remember { store.prefs().getBoolean("smoothBtn", false) }
  val cols = if (landscape) 6 else 4
  val tileH = if (landscape) 84.dp else 96.dp
  // 虚拟机横着就是「竖屏」；老的渲染器转不了虚拟机，只转手机，看手机的方向
  val turned = if (VmGfx.canRotate()) e.rotation.landscape() else landscape
  val rotate = {
    close()
    rotateVm(c, !turned)
  }
  // 每一格：图标、字、点了做什么；onClick = null 的是「以后」，不能点
  // 静音只管手机放不放出来，立刻生效；这次开机没有声卡就不放这一格
  val muted = remember { mutableStateOf(VmSound.muted()) }
  val items = remember(landscape, showSmooth, turned, muted.value) {
    buildList {
      add(ToolItem(Ic.Keyboard, "输入文字") { close(); typeText() })
      add(ToolItem(Ic.ScanCamera, "截图") { close(); screenshot() })
      add(ToolItem(Ic.Record, "录屏", RECORD))
      add(ToolItem(Ic.Rotate, if (turned) "竖屏" else "横屏") { rotate() })
      add(ToolItem(RateIcon, "刷新率") { close(); chooseRefresh(c) {} })
      add(ToolItem(Ic.Window, "小窗") { close(); enterPipNow() })
      add(ToolItem(Ic.Power, "电源键") { VmScreen.pressKey(VmScreen.KEY_POWER) })
      add(ToolItem(VolUp, "音量 +") { VmScreen.pressKey(VmScreen.KEY_VOLUMEUP) })
      add(ToolItem(VolDown, "音量 −") { VmScreen.pressKey(VmScreen.KEY_VOLUMEDOWN) })
      if (VmSound.live()) add(ToolItem(if (muted.value) Ic.Speaker else VolMute, if (muted.value) "取消静音" else "静音") {
        muted.value = !muted.value
        VmSound.setMuted(muted.value)
      })
      add(ToolItem(Ic.Download, "装 APK") { close(); importApk() })
      add(ToolItem(Ic.Document, "传文件") { close(); AppState.go(Route.Transfer(c.id)) })
      add(ToolItem(Ic.Clipboard, "剪贴板") { close(); AppState.go(Route.Transfer(c.id)) })
      add(ToolItem(Ic.SnapshotArrow, "快照") { AppState.host.toast("快照要关机后才能拍：关机后在详情页点「快照」") })
      add(ToolItem(Ic.Pulse, "自检") { close(); AppState.go(Route.SelfCheck(c.id)) })
      if (showSmooth) add(ToolItem(Ic.Gauge, "测流畅度", SMOOTH))
    }
  }
  val noRipple = remember { MutableInteractionSource() }
  BoxWithConstraints(Modifier.fillMaxSize()) {
    // 遮罩：点一下收起
    Box(
      Modifier.fillMaxSize().background(p.scrim)
        .clickable(noRipple, null, role = Role.Button, onClick = close)
        .semantics { contentDescription = "关闭工具，回到画面" },
    )
    Column(
      Modifier.align(Alignment.BottomCenter).widthIn(max = if (landscape) 640.dp else 560.dp).fillMaxWidth()
        .heightIn(max = maxHeight * 0.94f)
        .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(p.card)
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
        .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 28.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      // 小横条
      Box(Modifier.align(Alignment.CenterHorizontally).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(p.border))
      // 标题行（样稿里的「长按可以放到控制条上」没有做固定到控制条，所以不放这句）
      Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        T("工具", 20, p.text, FontWeight.Bold, maxLines = 1, lineHeight = 28, modifier = Modifier.weight(1f))
        CircleIconButton(Ic.Close, "关闭", close, 44.dp, p.card2, p.text, iconSize = 20.dp)
      }
      // 工具格
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in items.chunked(cols)) {
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (t in row) {
              val m = Modifier.weight(1f)
              if (t.onClick === SMOOTH) SmoothTile(t, tileH, m, close)
              else if (t.onClick === RECORD) RecordTile(t, tileH, m, close)
              else ToolTile(t.icon, t.label, tileH, m, t.onClick)
            }
            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
          }
        }
      }
      ActionCard(c, close)
    }
  }
}

/** 工具格的一项；onClick = null 是「以后」（灰着、不能点） */
private class ToolItem(val icon: ImageVector, val label: String, val onClick: (() -> Unit)?)

/** 测流畅度那一格的标记（不真的调用：SmoothTile 自己处理点击） */
private val SMOOTH: () -> Unit = {}
private val RECORD: () -> Unit = {}

/** 录屏那一格：录着的时候是「停止 + 时长」。只有画面、没有声音，开始时的提示里会说 */
@Composable
private fun RecordTile(t: ToolItem, h: Dp, modifier: Modifier, close: () -> Unit) {
  val on = ScreenRec.state != VmRecorder.IDLE
  ToolTile(t.icon, recordLabel(), h, modifier, { close(); toggleRecord() }, tone = if (on) LocalPal.current.danger else null)
}

@Composable
private fun ToolTile(icon: ImageVector, label: String, h: Dp, modifier: Modifier, onClick: (() -> Unit)?, tone: Color? = null) {
  val p = LocalPal.current
  val soon = onClick == null
  Box(
    modifier.height(h).tap(onClick, true, Role.Button).clip(RoundedCornerShape(20.dp)).background(p.card2)
      .then(if (soon) Modifier.semantics(mergeDescendants = true) { disabled(); contentDescription = "$label，以后再做" } else Modifier),
    contentAlignment = Alignment.Center,
  ) {
    val fg = tone ?: if (soon) p.text2 else p.text
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      AppIcon(icon, null, fg, 24.dp)
      T(label, 12, fg, maxLines = 1, lineHeight = 16, modifier = Modifier.padding(horizontal = 4.dp))
    }
    if (soon) Box(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp)) { Badge("以后", height = 16.dp) }
  }
}

/** 测流畅度：在测的时候这一格显示进度（引擎的 smoothLabel）；点了先说明要多久、会做什么 */
@Composable
private fun SmoothTile(t: ToolItem, h: Dp, modifier: Modifier, close: () -> Unit) {
  val p = LocalPal.current
  AppState.tick
  val busy = engine.smoothLabel
  ToolTile(
    t.icon, busy ?: t.label, h, modifier,
    {
      close()
      if (busy != null) engine.measureSmoothness()  // 已经在测：引擎会提示「正在测」
      else AppState.confirm("测流畅度", SMOOTH_WHAT, "开始测") { engine.measureSmoothness() }
    },
    tone = if (busy != null) p.accentText else null,
  )
}

/** 重启 / 关机（关机在已经开始关机时变成「强制停止」，和原来一样走 stopVm） */
@Composable
private fun ActionCard(c: VmConfig, close: () -> Unit) {
  val p = LocalPal.current
  AppState.tick
  val e = engine
  val stopping = e.shuttingDown
  Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(p.card2)) {
    ActionRow(Ic.Restart, "重启", "保留数据和装好的 App", false) {
      close()
      restartVm(c)
    }
    Box(Modifier.fillMaxWidth().padding(start = 66.dp).height(1.dp).background(p.border))
    ActionRow(Ic.Power, if (stopping) "强制停止" else "关机", if (stopping) "正在关机，点这里直接停掉" else "30 秒没关掉就强制停止", true) {
      close()
      stopVm(c)
    }
  }
}

@Composable
private fun ActionRow(icon: ImageVector, title: String, sub: String, danger: Boolean, onClick: () -> Unit) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().height(60.dp).tap(onClick, true, Role.Button).padding(horizontal = 16.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Box(
      Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(if (danger) p.dangerBg else p.track),
      contentAlignment = Alignment.Center,
    ) { AppIcon(icon, null, if (danger) p.danger else p.text, 20.dp) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
      T(title, 15, if (danger) p.danger else p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 20)
      T(sub, 12, p.text2, maxLines = 1, lineHeight = 16)
    }
  }
}
