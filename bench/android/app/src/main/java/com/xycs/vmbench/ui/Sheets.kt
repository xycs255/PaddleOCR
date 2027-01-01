package com.xycs.vmbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

// 从下面升起、能拖着关的面板。画面里的「工具」用 DragSheet；别的页面把要放的东西给 AppState.sheet，由根上的 SheetHost 画。

/** 拖过这么多（占面板高的几分之几）、或者甩得比这快（dp / 秒）就关，不然弹回去 */
private const val CLOSE_AT = 0.22f
private const val CLOSE_FLING = 800f

/**
 * 面板：遮罩（点一下关）+ 小横条 + 标题 + 关闭钮 + content（长了自己能滚）。
 * open 变成 false 后先收下去再真的没有；收完了叫一次 onGone。拖标题那一块、或者内容在最上面时往下拖，都能关。
 * immersive = 系统栏藏着的画面页里用，躲开手势区和刘海；scrimDesc 是遮罩读屏念的。onClose 里必须把 open 改成 false。
 * actions = 标题右边换成这几个按钮，不放关闭钮（点遮罩、往下拖、返回键照样能关）。
 * 不读 AppState.tick：要跟着变的内容自己包 LiveTick
 */
@Composable
fun DragSheet(
  open: Boolean, onClose: () -> Unit, title: String, closeDesc: String = stringResource(R.string.base_close), scrimDesc: String = stringResource(R.string.base_close_x, title), immersive: Boolean = false,
  maxWidth: Dp = 560.dp, onGone: () -> Unit = {}, actions: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit,
) {
  // 画面上的面板总是深的，里面的字和零件跟着用深色那一套
  if (immersive) CompositionLocalProvider(LocalPal provides palOf(true)) { SheetBody(open, onClose, title, closeDesc, scrimDesc, true, maxWidth, onGone, actions, content) }
  else SheetBody(open, onClose, title, closeDesc, scrimDesc, false, maxWidth, onGone, actions, content)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SheetBody(
  open: Boolean, onClose: () -> Unit, title: String, closeDesc: String, scrimDesc: String, immersive: Boolean, maxWidth: Dp, onGone: () -> Unit, actions: (@Composable () -> Unit)?, content: @Composable ColumnScope.() -> Unit,
) {
  val still = rememberReduceMotion()
  var on by remember { mutableStateOf(open) }
  if (open && !on) on = true
  val gone by rememberUpdatedState(onGone)
  if (!on) return
  if (!open && still) {
    LaunchedEffect(Unit) {
      on = false
      gone()
    }
    return
  }
  if (open) BackHandler(onBack = onClose)
  val p = LocalPal.current
  val scope = rememberCoroutineScope()
  val close by rememberUpdatedState(onClose)
  // 升起来多少：1 = 全在上面。只在画的时候读
  val up = remember { Animatable(if (still) 1f else 0f) }
  LaunchedEffect(open) {
    if (open) up.animateTo(1f, Motion.spec(Motion.SHEET_IN, still)) else {
      // 被手指那边的动画顶掉了也要收到底，不然面板停在半路、吃掉整屏的触摸
      while (up.value > 0f) try {
        up.animateTo(0f, Motion.spec(Motion.SHEET_OUT, still, Motion.Leave))
      } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()  // 又打开了，或者整块没了
      }
      on = false
      gone()
    }
  }
  var height by remember { mutableIntStateOf(1) }
  val fast = with(LocalDensity.current) { CLOSE_FLING.dp.toPx() }
  // 手指还按着就被别的原因关了（换页、另一根手指点了关闭）：开始收了，手指说了不算
  val live by rememberUpdatedState(open)
  val pull = { d: Float -> if (live) scope.launch { if (live) up.snapTo((up.value - d / height).coerceIn(0f, 1f)) } }
  val drop = { v: Float ->
    if (!live) Unit
    else if (v > fast || v > -fast && up.value < 1f - CLOSE_AT) close()
    else scope.launch { if (live) up.animateTo(1f, Motion.spec(Motion.GESTURE, still)) }
  }
  val nested = remember(still) {
    object : NestedScrollConnection {
      override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        // 已经拖下来一点了，又往上推：先把面板推回去
        if (!live || available.y >= 0 || up.value >= 1f || source != NestedScrollSource.UserInput) return Offset.Zero
        val take = maxOf(available.y, (up.value - 1f) * height)
        pull(take)
        return Offset(0f, take)
      }

      override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (!live || available.y <= 0 || source != NestedScrollSource.UserInput) return Offset.Zero
        pull(available.y)
        return Offset(0f, available.y)
      }

      override suspend fun onPreFling(available: Velocity): Velocity {
        if (!live || up.value >= 1f) return Velocity.Zero
        drop(available.y)
        return available
      }
    }
  }
  val noRipple = remember { MutableInteractionSource() }
  BoxWithConstraints(Modifier.fillMaxSize().then(if (open) Modifier else Gone)) {
    Box(
      Modifier.fillMaxSize().drawBehind { drawRect(p.scrim, alpha = up.value) }
        .clickable(noRipple, null, role = Role.Button, onClick = onClose).semantics { contentDescription = scrimDesc },
    )
    // 画面页的系统栏是藏起来的：用 IgnoringVisibility，面板最后一行才不会落在底部手势区里；横屏躲开刘海
    val inset = if (immersive) WindowInsets.navigationBarsIgnoringVisibility.union(WindowInsets.displayCutout).union(WindowInsets.systemGestures.only(WindowInsetsSides.Bottom))
    else WindowInsets.navigationBars.union(WindowInsets.displayCutout).union(WindowInsets.ime)
    Column(
      // 浮着的一块：离屏边 8，底下躲开手势条
      Modifier.align(Alignment.BottomCenter).windowInsetsPadding(inset.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).padding(8.dp)
        .widthIn(max = maxWidth).fillMaxWidth().heightIn(max = maxHeight * 0.92f)
        .onSizeChanged { height = it.height.coerceAtLeast(1) }
        .graphicsLayer { translationY = (1f - up.value) * (size.height + 80.dp.toPx()) }
        .clip(RoundedCornerShape(Dim.RSheet)).background(if (immersive) p.panel else p.sheet)
        .then(if (p.dark) Modifier.border(1.dp, p.rim, RoundedCornerShape(Dim.RSheet)) else Modifier)
        .pointerInput(Unit) { detectTapGestures { } }  // 面板上的空白处点一下不要穿到遮罩上
        .semantics { paneTitle = title },
    ) {
      Column(
        Modifier.fillMaxWidth().draggable(rememberDraggableState { pull(it) }, Orientation.Vertical, onDragStopped = { drop(it) })
          .padding(start = Dim.Edge, end = Dim.Edge, top = 10.dp),
      ) {
        Box(Modifier.align(Alignment.CenterHorizontally).size(40.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(p.grey.copy(alpha = 0.5f)))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
          Txt(title, Ty.Title, modifier = Modifier.weight(1f).padding(start = 4.dp).semantics { heading() })
          if (actions != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() } else RoundButton(Ic.Close, closeDesc, onClose, flat = true)
        }
      }
      Column(
        Modifier.weight(1f, fill = false).nestedScroll(nested).verticalScroll(key(title) { rememberScrollState() })  // 直接换成另一张面板时从头看
          .padding(start = Dim.Edge, end = Dim.Edge, bottom = Dim.Pad),
      ) {
        val me = this
        CompositionLocalProvider(LocalRowInset provides 0.dp) { me.content() }  // 左右已经留了
      }
    }
  }
}

/** 页面里要升起的面板：`AppState.sheet = SheetSpec("标题") { close -> … }`。里面的东西左右已经留了 16；行直接放，不用再包 [GlassGroup] */
class SheetSpec(val title: String, val content: @Composable ColumnScope.(close: () -> Unit) -> Unit)

/** 画 AppState.sheet；根上放一次，在页面上面、弹窗下面。换了页就收起来 */
@Composable
fun SheetHost() {
  val s = AppState.sheet
  var last by remember { mutableStateOf<SheetSpec?>(null) }
  if (s != null && last !== s) last = s
  val top = AppState.top
  val at = remember(s) { top }
  if (s != null && top != at) LaunchedEffect(s) { if (AppState.sheet === s) AppState.sheet = null }
  val cur = last ?: return
  val close = { AppState.sheet = null }
  DragSheet(s != null, close, cur.title, immersive = top is Route.Screen, onGone = { if (AppState.sheet == null) last = null }) { cur.content(this, close) }
}
