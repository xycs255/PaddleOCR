package com.xycs.vmbench

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// 几个页面一起用的零件：颜色渐变、展开收起、底部滑出条、点了跳过去并闪一下、分段跳转条、下载卡。

// ---------------- 小动效 ----------------

/** 颜色变了 140 毫秒换过去；关了动画同一帧就换 */
@Composable
internal fun shade(c: Color): Color = if (rememberReduceMotion()) c else animateColorAsState(c, tween(Motion.COLOR, easing = LinearEasing), label = "shade").value

/** 展开 / 收起：open 为真时长出来，为假时收回去。关了动画直接有、直接没有 */
@Composable
fun Reveal(open: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
  if (rememberReduceMotion()) {
    if (open) Box(modifier) { content() }
    return
  }
  AnimatedVisibility(
    open, modifier, expandVertically(tween(Motion.EXPAND, easing = Motion.Ease), Alignment.Top) + fadeIn(tween(Motion.EXPAND)),
    shrinkVertically(tween(Motion.EXPAND, easing = Motion.Ease), Alignment.Top) + fadeOut(tween(Motion.EXPAND)), label = "reveal",
  ) { content() }
}

// ---------------- 底部滑出条 ----------------

/**
 * 底部滑出条：「改了 3 处，重启后生效 [重启]」「已删除「主力机」 撤销」。交给 AppPage 的 float，页面底下会自己多留出它的高度。
 * show 变成 false 时带着最后那句滑下去。undo 是右边的文字钮，action 是反色的按钮，都可以没有
 */
@Composable
fun SlideBar(
  show: Boolean, title: String, sub: String? = null, action: Pair<String, () -> Unit>? = null, undo: Pair<String, () -> Unit>? = null, enabled: Boolean = true, modifier: Modifier = Modifier,
) {
  val still = rememberReduceMotion()
  var on by remember { mutableStateOf(show) }
  if (show && !on) on = true
  val last = remember { arrayOfNulls<BarText>(1) }
  if (show) last[0] = BarText(title, sub, action, undo)
  val up = remember { Animatable(if (show) 1f else 0f) }
  LaunchedEffect(show, still) {
    up.animateTo(if (show) 1f else 0f, Motion.spec(Motion.BAR, still))
    if (!show) on = false
  }
  val b = last[0] ?: return
  if (!show && (still || !on)) return
  val p = LocalPal.current
  val stack = bigText()
  @Composable fun buttons(m: RowScope.() -> Modifier) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    b.undo?.let { (t, f) ->
      Box(m().heightIn(min = Dim.Touch).widthIn(min = 48.dp).tap(f).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) { Txt(t, Ty.Link, p.bg, maxLines = 1) }
    }
    b.action?.let { (t, f) ->
      Box(
        m().heightIn(min = Dim.Button).widthIn(min = 72.dp).tap(f, enabled, ring = Dim.Button / 2).clip(RoundedCornerShape(Dim.Button / 2))
          .background(if (enabled) p.bg else p.bg.copy(alpha = 0.5f)).padding(horizontal = 20.dp), contentAlignment = Alignment.Center,
      ) { Txt(t, Ty.Button, p.ink, maxLines = 1) }
    }
  }
  Column(
    modifier.padding(start = 12.dp, end = 12.dp, bottom = 16.dp).fillMaxWidth().graphicsLayer {
      val f = if (still) 1f else up.value
      translationY = (1f - f) * size.height * 1.3f
      alpha = f
    }.then(if (show) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Gone)
      .clip(RoundedCornerShape(24.dp)).background(p.ink).heightIn(min = 72.dp).padding(start = 20.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
    verticalArrangement = Arrangement.Center,
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(Modifier.weight(1f)) {
        Txt(b.title, Ty.Button, p.bg)
        if (b.sub != null) Txt(b.sub, Ty.Sub, p.bg.copy(alpha = 0.8f))
      }
      if (!stack && (b.undo != null || b.action != null)) buttons { Modifier }
    }
    if (stack && (b.undo != null || b.action != null)) Box(Modifier.padding(top = 10.dp, end = 8.dp)) { buttons { Modifier.weight(1f) } }
  }
}

private class BarText(val title: String, val sub: String?, val action: Pair<String, () -> Unit>?, val undo: Pair<String, () -> Unit>?)

// ---------------- 点了跳过去，闪一下那一行 ----------------

/** AppState.jump 要去的地方：哪一页、「LazyColumn 里那一项的 key」或「项 key/行名」 */
class JumpTo(val route: Route, val at: String) {
  internal val item get() = at.substringBefore('/')
}

/** AppPage 里的列表：在哪、怎么滚 */
internal class PageList(val state: LazyListState) {
  var box: LayoutCoordinates? = null
}

internal val LocalPageList = compositionLocalOf<PageList?> { null }

/**
 * 这一块是 at 那个地方：`AppState.jump(Route.X, at)` 跳过来时滚到眼前、底色闪一下。at 和 jump 里写的一模一样，
 * 前一半必须是它所在的 LazyColumn 项的 key，比如 "ask/location"
 */
@Composable
fun Modifier.flash(at: String): Modifier {
  val j = AppState.jumpTo
  val page = LocalPage.current
  val list = LocalPageList.current
  val still = rememberReduceMotion()
  val wash = LocalPal.current.violetWash
  val a = remember { Animatable(0f) }
  val box = remember { arrayOfNulls<LayoutCoordinates>(1) }
  val mine = j != null && j.at == at && (page == null || page.route == j.route && !page.leaving)
  val gap = with(LocalDensity.current) { 24.dp.toPx() }
  if (mine) LaunchedEffect(j) {
    // 先等它滚进来、排好；页面还在推进来时先不闪
    withTimeoutOrNull(1000) { while (box[0]?.isAttached != true || page?.moving == true) delay(16) }
    val me = box[0]?.takeIf { it.isAttached }
    val l = list?.box?.takeIf { it.isAttached }
    if (me != null && l != null) {
      val y = l.localPositionOf(me, Offset.Zero).y
      if (y < 0 || y > l.size.height * 0.5f) if (still) list.state.scrollBy(y - gap) else list.state.animateScrollBy(y - gap)
    }
    if (AppState.jumpTo === j) AppState.jumpTo = null
  }
  // 要闪的那个记下来以后，jumpTo 就清掉了；闪的过程不归它管
  var hit by remember { mutableStateOf<JumpTo?>(null) }
  if (mine && hit !== j) hit = j
  if (hit != null) LaunchedEffect(hit) {
    snapshotFlow { AppState.jumpTo !== hit }.first { it }
    a.snapTo(1f)
    if (still) delay(Motion.FLASH_STILL.toLong()) else {
      delay(Motion.FLASH * 6L / 10)
      a.animateTo(0f, tween(Motion.FLASH * 4 / 10, easing = LinearEasing))
    }
    a.snapTo(0f)
  }
  return onGloballyPositioned { box[0] = it }.drawBehind {
    val f = a.value
    if (f <= 0f) return@drawBehind
    // 和整页一样宽的一段往里收一点，一行的往外多出一点，和按下时一样
    val wide = size.width >= (list?.box?.takeIf { it.isAttached }?.size?.width ?: Int.MAX_VALUE)
    val out = if (wide) -Dim.ROption.toPx() else 8.dp.toPx()
    drawRoundRect(wash, Offset(-out, 0f), Size(size.width + 2 * out, size.height + if (wide) 8.dp.toPx() else 0f), CornerRadius(Dim.ROption.toPx()), alpha = f)
  }
}

/** 只数每一项的 key，不画 */
private class KeyScope : LazyListScope {
  val keys = ArrayList<Any?>()

  override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
    keys += key
  }

  override fun items(count: Int, key: ((index: Int) -> Any)?, contentType: (index: Int) -> Any?, itemContent: @Composable LazyItemScope.(index: Int) -> Unit) {
    for (i in 0 until count) keys += key?.invoke(i)
  }

  override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.(Int) -> Unit) {
    keys += key
  }
}

/** key 那一项排第几；没有是 -1 */
internal fun indexOfKey(content: LazyListScope.() -> Unit, key: String): Int = KeyScope().apply(content).keys.indexOf(key)

/** 跳到这一页来的：先把那一项滚进来（它可能还没画出来），剩下的归 [flash]。内容在后台读的，等它出来 */
@Composable
internal fun JumpFollower(list: PageList, find: (String) -> Int) {
  val j = AppState.jumpTo ?: return
  val page = LocalPage.current ?: return
  if (page.route != j.route || page.leaving) return
  LaunchedEffect(j) {
    val i = withTimeoutOrNull(3000) { snapshotFlow { list.state.layoutInfo.totalItemsCount }.first { find(j.item) in 0 until it } }
    val at = if (i == null) -1 else find(j.item)
    if (at >= 0 && list.state.layoutInfo.visibleItemsInfo.none { it.index == at }) list.state.scrollToItem(at)
    delay(2000)
    if (AppState.jumpTo === j) AppState.jumpTo = null  // 那一行现在没有（条件变了）：不留到以后突然闪
  }
}

/** 退回来时滚到离开时的地方。内容在后台读的那种页面，一开始没那么长，等它长出来再滚一次；手指一碰就不管了 */
@Composable
internal fun KeepPlace(state: LazyListState) {
  val want = remember(state) { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
  if (want.first == 0 && want.second == 0) return
  LaunchedEffect(state) {
    fun there() = state.firstVisibleItemIndex == want.first && state.firstVisibleItemScrollOffset == want.second
    withTimeoutOrNull(1500) {
      coroutineScope {
          val back = launch {
            snapshotFlow { state.layoutInfo.totalItemsCount to state.layoutInfo.visibleItemsInfo.sumOf { it.size } }.first { (n, _) ->
              if (n > want.first && !there() && AppState.jumpTo == null) state.requestScrollToItem(want.first, want.second)
              n > want.first && (there() || AppState.jumpTo != null)
            }
          }
          val touch = launch {
            state.interactionSource.interactions.first { it is DragInteraction.Start }
            back.cancel()
          }
          back.join()
          touch.cancel()
      }
    }
  }
}

// ---------------- 分段跳转条 ----------------

/** 分段跳转条和列表之间的线：`val jumps = rememberJumpList()`，AppPage 传 jumps = jumps，header 里放 JumpTabs(…, jumps) */
class JumpList internal constructor(internal val state: LazyListState) {
  internal var find: (String) -> Int = { -1 }

  /** 点了哪一段，正滚过去：先不跟着滚动换 */
  internal var going by mutableStateOf<String?>(null)
}

@Composable
fun rememberJumpList(): JumpList {
  val s = rememberLazyListState()
  return remember(s) { JumpList(s) }
}

/** 标题栏下面那条「屏幕 性能 系统 …」：点了滚到那一段，滚动时跟着变。items = 名字 to 那一段 LazyColumn 项的 key；每一段要自己是一项 */
@Composable
fun JumpTabs(items: List<Pair<String, String>>, jumps: JumpList, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val still = rememberReduceMotion()
  val scope = rememberCoroutineScope()
  val state = jumps.state
  val line = with(LocalDensity.current) { 40.dp.roundToPx() }
  val now by remember(items, state) {
    derivedStateOf {
      jumps.going?.let { g -> return@derivedStateOf items.indexOfFirst { it.second == g } }
      val seen = state.layoutInfo.visibleItemsInfo
      val first = state.firstVisibleItemIndex
      // 滚到底了：最后一段够不着顶上，看得见就算它
      if (!state.canScrollForward && state.canScrollBackward) {
        val last = seen.lastOrNull()?.index ?: first
        return@derivedStateOf items.indexOfLast { jumps.find(it.second) in 0..last }.coerceAtLeast(0)
      }
      val at = seen.lastOrNull { it.offset <= line }?.index ?: first
      items.indexOfLast { jumps.find(it.second) in 0..at }.coerceAtLeast(0)
    }
  }
  Row(
    modifier.fillMaxWidth().drawBehind { drawRect(p.line, Offset(0f, size.height - 1.dp.toPx()), Size(size.width, 1.dp.toPx())) }
      .horizontalScroll(rememberScrollState()).padding(start = Dim.Edge, end = Dim.Edge, top = 4.dp, bottom = 10.dp).selectableGroup(),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    items.forEachIndexed { i, (name, key) ->
      val on = i == now
      val src = remember { MutableInteractionSource() }
      val bring = remember { BringIntoViewRequester() }
      if (on) LaunchedEffect(Unit) { bring.bringIntoView() }
      Box(
        Modifier.bringIntoViewRequester(bring).feel(src, ring = 22.dp).heightIn(min = Dim.Touch).clip(RoundedCornerShape(22.dp)).background(shade(if (on) p.violetWash else p.violetWash.copy(alpha = 0f)))
          .selectable(on, src, null, true, Role.Tab) {
            val to = jumps.find(key)
            if (to >= 0) scope.launch {
              jumps.going = key
              try {
                if (still) state.scrollToItem(if (i == 0) 0 else to) else state.animateScrollToItem(if (i == 0) 0 else to)
                snapshotFlow { state.isScrollInProgress }.first { !it }
              } finally {
                if (jumps.going == key) jumps.going = null
              }
            }
          }.padding(horizontal = 14.dp), contentAlignment = Alignment.Center,
      ) { Txt(name, Ty.Link, shade(if (on) p.violetText else p.grey), maxLines = 1) }
    }
  }
}

// ---------------- 下载卡 ----------------

/** 下载卡上的一个按钮：字、读屏念的名字、点了做什么 */
class Act(val text: String, val desc: String, val onClick: () -> Unit)

/**
 * 正在下载的卡（导入、系统、首页都用它）：圆里的版本号 + 名字 + 下了多少，进度条，下面是等网络 / 出错的那句（bad = 红字），右下角是「取消」「暂停 / 继续」。
 * fraction = null 是不知道总量（来回扫）。各处自己凑这些字，会变的话包在 LiveTick 里
 */
@Composable
internal fun DownloadCard(
  version: String?, title: String, sub: String, fraction: Float?, note: String?, bad: Boolean, acts: List<Act>, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null,
) {
  val p = LocalPal.current
  val stack = bigText()
  AppCard(modifier, onClick = onClick) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      VersionDisc(version)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Note)
        Txt(sub, Ty.Sub, p.grey)
      }
    }
    Spacer(Modifier.height(12.dp))
    ProgressBar(fraction, desc = "${title}下载进度")
    if (note != null) Txt(note, Ty.Small, if (bad) p.red else p.grey, Modifier.padding(top = 10.dp))
    if (acts.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
      for (a in acts) PillButton(a.text, a.onClick, if (stack) Modifier.weight(1f) else Modifier, PillKind.Outline, desc = a.desc)
    }
  }
}

/** 下载卡那行小字：「正在下载 · 已下 362 / 863 MB」「暂停了 · …」「停住了 · …」 */
internal fun downloadLine(state: String, done: Long, total: Long): String = state + " · " + haveText(done, total)

/** 36 的灰圆里写安卓版本；说不准版本的放系统图标 */
@Composable
internal fun VersionDisc(version: String?) {
  val p = LocalPal.current
  // 圆都一样大，后面的名字才对得齐；字最多放大两成，「12L」再大就出圆了（名字里也写着版本）
  val d = LocalDensity.current
  Box(Modifier.size(36.dp).clip(CircleShape).background(p.tonal).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
    if (version == null) AppIcon(Ic.Layers, null, p.ink, Dim.IconDisc) else CompositionLocalProvider(LocalDensity provides Density(d.density, minOf(d.fontScale, 1.2f))) {
      Txt(version, Ts(15, 22, FontWeight.SemiBold), maxLines = 1)
    }
  }
}
