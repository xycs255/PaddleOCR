package com.xycs.vmbench

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 画面页右边缘的把手和按键条。把手：点一下展开按键条，按住往里拖，画面跟着手缩小，拖过三成松手就收起（样子在 PageMove.kt 的 Peek）。
// 按键条固定用深色，不跟浅色主题走。

private class ScreenKey(val icon: ImageVector, val desc: String, val code: Int)

private val KEYS = listOf(
  ScreenKey(Ic.NavBack, "返回", VmScreen.KEY_BACK),
  ScreenKey(Ic.Home, "主页", VmScreen.KEY_HOMEPAGE),
  ScreenKey(Ic.Recents, "多任务", VmScreen.KEY_APPSELECT),
)

/** 「从这里出去」看过了 */
internal const val RAIL_HINT_PREF = "railHint"

/** 拖了这么一点（三成的几分之几看 [HAND_CLOSE]）、又甩得比 [FLICK_MS] 快，也算收起 */
private const val FLICK = 0.06f
private const val FLICK_MS = 260L

/**
 * 平时是把手，点一下变成按键条，4 秒没动自己收回去。只在这个叶子里读 open，页面根不重组。
 */
@Composable
internal fun EdgeRail(c: VmConfig, open: MutableState<Boolean>, onExit: () -> Unit, onTools: () -> Unit, landscape: Boolean, modifier: Modifier) {
  val still = rememberReduceMotion()
  val out = remember { Animatable(0f) }  // 按键条出来了多少，只在画的时候读
  LaunchedEffect(open.value, still) { out.animateTo(if (open.value) 1f else 0f, Motion.spec(Motion.RAIL, still)) }
  val hidden by remember { derivedStateOf { out.value == 0f } }
  var hint by remember { mutableStateOf(!store.prefs().getBoolean(RAIL_HINT_PREF, false)) }
  val seen = {
    if (hint) {
      hint = false
      store.prefs().edit().putBoolean(RAIL_HINT_PREF, true).apply()
    }
  }
  if (!open.value && (still || hidden)) {
    // 竖屏时往上挪出 VmScreen 的右侧手势排除带（正中 ±100dp），这样画面中部从右边缘侧滑（客户机抽屉）不会被它截走
    Box(modifier.offset(y = if (landscape) 0.dp else (-150).dp), contentAlignment = Alignment.CenterEnd) {
      if (hint) RailHint(seen)
      Handle({
        seen()
        open.value = true
      }, seen, onExit)
    }
    return
  }
  Rail(c, open, onExit, onTools, modifier.graphicsLayer {
    alpha = out.value
    translationX = (1f - out.value) * 28.dp.toPx()
  })
}

/** 点击区 36×72，贴着可用区的右边缘，会吃掉画面右缘这一小块的触摸 */
@Composable
private fun Handle(onOpen: () -> Unit, onDrag: () -> Unit, onExit: () -> Unit) {
  val moves = LocalMoves.current
  val view = LocalView.current
  val still by rememberUpdatedState(rememberReduceMotion())
  val exit by rememberUpdatedState(onExit)
  val drag by rememberUpdatedState(onDrag)
  Box(
    Modifier.size(36.dp, 72.dp).tap(onOpen, true, Role.Button).pointerInput(moves) {
      var x = 0f
      var from = 0L
      val far = { (-x / (view.width * 0.7f).coerceAtLeast(1f)).coerceIn(0f, 1f) }
      detectHorizontalDragGestures(
        onDragStart = {
          x = 0f
          from = 0L
          drag()
          engine.slideTest.touched()  // 正在自动滑：手碰了屏幕，和点在画面上一样不算
          if (!still) moves?.handStart()
        },
        onDragEnd = { if (far() > HAND_CLOSE || far() > FLICK && android.os.SystemClock.uptimeMillis() - from < FLICK_MS) exit() else moves?.handBack() },
        onDragCancel = { moves?.handBack() },
      ) { e, d ->
        if (from == 0L) from = e.uptimeMillis
        x += d
        moves?.handTo(far())
      }
    }.semantics {
      contentDescription = "展开按键条"
      customActions = listOf(CustomAccessibilityAction("收起画面") {
        exit()
        true
      })
    },
    contentAlignment = Alignment.CenterEnd,
  ) {
    Box(Modifier.padding(end = 3.dp).size(5.dp, 48.dp).clip(RoundedCornerShape(3.dp)).background(
      if (ScreenRec.state == VmRecorder.IDLE) Color.White.copy(alpha = 0.55f) else ScreenPal.amber,  // 正在录屏
    ))
  }
}

/** 第一次进画面，说一次把手怎么用。滑动测试的时候不出来，免得挡着 */
@Composable
private fun RailHint(onOk: () -> Unit) {
  val testing by remember { derivedStateOf { AppState.tick; engine.slideTest.state() != SlideTest.IDLE } }
  if (testing) return
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.RGroup)
  Column(
    Modifier.padding(end = 44.dp).widthIn(max = if (bigText()) 260.dp else 214.dp).drawBehind {
      // 右边指着把手的小尖
      val w = 8.dp.toPx()
      drawPath(Path().apply {
        moveTo(size.width - 1f, size.height / 2 - w)
        lineTo(size.width + w, size.height / 2)
        lineTo(size.width - 1f, size.height / 2 + w)
        close()
      }, p.surface)
    }.clip(shape).background(p.surface).then(if (p.dark) Modifier.border(1.dp, p.line, shape) else Modifier)
      .pointerInput(Unit) { detectTapGestures { } }  // 点在字上不要落到画面里
      .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp),
  ) {
    Txt("从这里出去", Ty.Note)
    Txt("点一下出来按键条，按住往里拖直接收起。", Ty.Body)
    LinkButton("知道了", onOk, pad = 0.dp)
  }
}

/** 收起 / 返回 / 主页 / 多任务 / 上次用的工具 / 工具 —— 重启或关机。屏幕不够高时能滑 */
@Composable
private fun Rail(c: VmConfig, open: MutableState<Boolean>, onExit: () -> Unit, onTools: () -> Unit, modifier: Modifier) {
  val p = ScreenPal
  var poke by remember { mutableIntStateOf(0) }
  LaunchedEffect(poke) {
    delay(4000)
    open.value = false
  }
  val shape = RoundedCornerShape(26.dp)
  val hide = { open.value = false }
  Column(
    (if (open.value) modifier else modifier.then(Gone)).padding(end = 8.dp).clip(shape).background(p.surface.copy(alpha = 0.92f)).border(1.dp, p.line, shape)
      .verticalScroll(rememberScrollState()).padding(vertical = 6.dp, horizontal = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    CircleIconButton(Ic.Down, "收起", onExit, 44.dp, tint = p.ink)
    for (k in KEYS) {
      CircleIconButton(k.icon, k.desc, {
        poke++
        VmScreen.pressKey(k.code)
      }, 44.dp, tint = p.ink)
    }
    LastToolButton(hide)
    CircleIconButton(Ic.Grid, "工具", onTools, 44.dp, p.violetWash, p.violetText)
    Box(Modifier.padding(top = 7.dp, bottom = 3.dp).size(28.dp, 1.dp).background(p.edge))
    RailPower(c, hide)
  }
}

/** 上次在画面里用的那个工具：截图、录屏、输入文字；没用过就是截图 */
@Composable
private fun LastToolButton(hide: () -> Unit) {
  val p = ScreenPal
  val t = remember { ScreenTool.last() }
  val rec = t == ScreenTool.Record && ScreenRec.state != VmRecorder.IDLE
  CircleIconButton(if (rec) Ic.StopRecord else t.icon, if (rec) "停止录屏" else t.label, {
    hide()
    t.use()
  }, 44.dp, tint = if (rec) p.amber else p.ink)
}

@Composable
private fun RailPower(c: VmConfig, hide: () -> Unit) {
  AppState.tick
  CircleIconButton(Ic.Power, if (engine.shuttingDown) "强制停止" else "重启或关机", {
    hide()
    openPower(c)
  }, 44.dp, tint = ScreenPal.red)
}
