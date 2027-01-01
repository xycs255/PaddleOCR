package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.material.GlassShadows

// 外壳：页面骨架、标题栏、底部导航。页面栈 → 当前这一页、换页的过渡在 PageMove.kt。
// 新页面用 [SubPage]（二级页：返回 + 大标题）和 [TabPage]（三个主页：左上角标题 + 圆按钮），里面直接放卡片、分组，左右的边和块之间的 12 已经有了。

/** 三个导航页的内容底下留多少：底栏浮在内容上面，内容能滚到它后面去。由 PageMove 量好给 [AppPage] */
val LocalNavInset = compositionLocalOf { 0.dp }

/** 光晕已经有人画了（页面栈里的页由 PageMove 统一画）；没有的时候 [AppPage] 自己画 */
internal val LocalAurora = compositionLocalOf { false }

private val NoBar: @Composable () -> Unit = {}

/** 横屏、平板：内容居中，左右各多空多少 */
@Composable
internal fun wideInset(): Dp = ((LocalConfiguration.current.screenWidthDp.dp - Dim.MaxWidth) / 2).coerceAtLeast(0.dp)

/**
 * 页面骨架：光晕、状态栏留白、固定的 header、可滚动的内容、可选的固定底栏。新页面不直接用它，用 [SubPage]、[TabPage]。
 * reserveNav = 三个导航页（底下是浮着的底栏）；imeSafe = 键盘弹出时整页上移（带输入框的底栏用）。
 * float = 浮在内容上面的底部滑出条（[SlideBar]），出现时内容底下自动多留出它的高度；jumps = 标题栏下面有分段跳转条（[JumpTabs]）时传进来。
 * 退回来时停在离开时的地方；AppState.jump 跳过来时滚到那一项（每一项都要有 key）。listState 只在页面自己要滚的时候才传。
 * side、gap = 内容左右的边和每一项之间的空；旧页面是 0，零件自己带着（待删）
 */
@Composable
fun AppPage(
  header: @Composable () -> Unit,
  bottomBar: @Composable () -> Unit = NoBar,
  listState: LazyListState? = null,
  reserveNav: Boolean = false,
  imeSafe: Boolean = false,
  float: (@Composable () -> Unit)? = null,
  jumps: JumpList? = null,
  side: Dp = 0.dp,
  gap: Dp = 0.dp,
  content: LazyListScope.() -> Unit,
) {
  val hasBar = bottomBar !== NoBar
  val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val state = listState ?: jumps?.state ?: rememberLazyListState()
  val list = remember(state) { PageList(state) }
  if (listState == null) KeepPlace(state)
  if (jumps != null) jumps.find = { indexOfKey(content, it) }
  JumpFollower(list) { indexOfKey(content, it) }
  var floatH by remember { mutableIntStateOf(0) }
  val page = remember { arrayOfNulls<LayoutCoordinates>(1) }
  val wide = wideInset()
  val sides = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
  Column(
    Modifier.fillMaxSize().then(if (LocalAurora.current) Modifier else Modifier.aurora()).onGloballyPositioned { page[0] = it }
      .windowInsetsPadding(sides).statusBarsPadding().then(if (imeSafe) Modifier.imePadding() else Modifier),
  ) {
    Box(Modifier.padding(horizontal = wide)) { header() }
    val fade = Modifier.fadeUnderBar(
      { page[0]?.size ?: IntSize.Zero },
      { val a = page[0]; val b = list.box; if (a?.isAttached == true && b?.isAttached == true) a.localPositionOf(b, Offset.Zero).let { it.y } else 0f },
      { state.canScrollBackward },
    )
    Box(Modifier.weight(1f).fillMaxWidth()) {
      CompositionLocalProvider(LocalPageList provides list, LocalEdge provides if (side > 0.dp) 0.dp else Dim.Edge, LocalRowInset provides 16.dp) {
        LazyColumn(
          Modifier.fillMaxSize().onGloballyPositioned { list.box = it }.then(fade), state = state,
          contentPadding = PaddingValues(start = wide + side, end = wide + side, bottom = when {
            reserveNav -> LocalNavInset.current
            hasBar -> 16.dp
            else -> 24.dp + navBottom
          } + with(LocalDensity.current) { floatH.toDp() }),
          verticalArrangement = Arrangement.spacedBy(gap),
        ) { content() }
      }
      if (float != null) Box(
        Modifier.align(Alignment.BottomCenter).padding(horizontal = wide).padding(bottom = if (reserveNav) (LocalNavInset.current - Dim.Bottom).coerceAtLeast(0.dp) else 0.dp)
          .then(if (reserveNav || hasBar) Modifier else Modifier.navigationBarsPadding()).onSizeChanged { floatH = it.height },
      ) { float() }
    }
    if (hasBar) Box(Modifier.fillMaxWidth().padding(horizontal = wide).navigationBarsPadding()) { bottomBar() }
  }
}

/**
 * 二级页：返回键 + 中间的小字（who：哪台虚拟机）+ 右边的圆按钮（actions），下面是大标题和灰字副标题；大标题滚走以后中间换成标题。
 * 内容是 LazyListScope，每一项之间空 12、左右空 16，直接放 [GlassGroup]、[GlassCard]、[GroupLabel]。
 * bottom = 固定在底下的按钮（左右、上下的空已经有了）；float = 改了要重启的那一条（[SlideBar]）。head = false 不要大标题（页面自己画）
 */
@Composable
fun SubPage(
  title: String, sub: String? = null, who: String? = null, onBack: () -> Unit = { AppState.back() }, actions: (@Composable RowScope.() -> Unit)? = null,
  bottom: (@Composable ColumnScope.() -> Unit)? = null, float: (@Composable () -> Unit)? = null, jumps: JumpList? = null, listState: LazyListState? = null,
  imeSafe: Boolean = false, head: Boolean = true, content: LazyListScope.() -> Unit,
) {
  val state = listState ?: jumps?.state ?: rememberLazyListState()
  if (listState == null) KeepPlace(state)
  val past by remember(state) { derivedStateOf { state.firstVisibleItemIndex > 0 } }
  val bar: @Composable () -> Unit = {
    Column(Modifier.fillMaxWidth().padding(start = Dim.Edge, end = Dim.Edge, top = 10.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = bottom ?: {})
  }
  AppPage(
    { SubBar(if (past && head) title else who, onBack, actions) }, if (bottom == null) NoBar else bar, state, imeSafe = imeSafe, float = float, jumps = jumps, side = Dim.Edge, gap = Dim.Gap,
  ) {
    if (head) item(HEAD) { PageTitle(title, sub) }
    content()
  }
}

/** 大标题那一项的 key */
internal const val HEAD = "page-head"

/** 二级页的顶栏：高 60 */
@Composable
internal fun SubBar(mid: String?, onBack: () -> Unit, actions: (@Composable RowScope.() -> Unit)? = null) {
  Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = Dim.Edge), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    RoundButton(Ic.Back, stringResource(R.string.base_back), onBack)
    Txt(mid ?: "", Ty.Bar1, modifier = Modifier.weight(1f), maxLines = if (bigText()) 2 else 1, align = TextAlign.Center)
    if (actions == null) Spacer(Modifier.width(44.dp)) else actions()
  }
}

/** 大标题 30 + 灰字 14；[SubPage] 自己会放 */
@Composable
fun PageTitle(title: String, sub: String? = null) {
  Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 2.dp)) {
    Txt(title, Ty.H1, modifier = Modifier.semantics { heading() })
    if (sub != null) Txt(sub, Ty.Value, LocalPal.current.grey)
  }
}

/** 三个主页：左上角标题 24 + 右边的圆按钮；底下是浮着的底栏 */
@Composable
fun TabPage(title: String, actions: @Composable RowScope.() -> Unit = {}, float: (@Composable () -> Unit)? = null, listState: LazyListState? = null, content: LazyListScope.() -> Unit) =
  AppPage({ TabBar(title, actions) }, listState = listState, reserveNav = true, float = float, side = Dim.Edge, gap = Dim.Gap, content = content)

@Composable
internal fun TabBar(title: String, actions: @Composable RowScope.() -> Unit = {}) {
  Row(
    Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp).heightIn(min = 60.dp).padding(start = 24.dp, end = Dim.Edge), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Txt(title, Ty.Tab1, modifier = Modifier.weight(1f).semantics { heading() })
    actions()
  }
}

private val MARK = PathParser().parsePathString(
  "M46 24h16a10 10 0 0 1 10 10v40a10 10 0 0 1-10 10H46a10 10 0 0 1-10-10V34a10 10 0 0 1 10-10z" +
    "M54 40.5a7.5 7.5 0 0 0-4 13.8L47.6 68h12.8L58 54.3a7.5 7.5 0 0 0-4-13.8z",
).toPath().apply { fillType = PathFillType.EvenOdd }

/** App 图标（和桌面上的一样，不跟主题色）。只在欢迎页、关于页、空的首页出现 */
@Composable
fun AppMark(size: Dp) {
  Canvas(Modifier.size(size)) {
    drawRoundRect(Brush.linearGradient(listOf(Color(0xFF5B9BFF), Color(0xFF2F6BF0)), Offset(size.toPx() * 0.25f, 0f), Offset(size.toPx() * 0.75f, size.toPx())), cornerRadius = CornerRadius(this.size.width * 0.283f))
    // 图标画布 108，显示中间的 72，图形缩到八成
    val k = this.size.width / 72f
    withTransform({
      scale(k, k, Offset.Zero)
      translate(10.8f - 18f, 10.8f - 18f)
      scale(0.8f, 0.8f, Offset.Zero)
    }) { drawPath(MARK, Color.White) }
  }
}

// ---------------- 待删：旧页面的标题栏 ----------------

/** 待删：旧二级页的标题栏，标题在中间。新页面用 [SubPage] */
@Composable
fun BackHeader(
  title: String,
  onBack: (() -> Unit)? = { AppState.back() },
  badge: String? = null,
  sub: String? = null,
  who: String? = null,
  link: Pair<String, () -> Unit>? = null,
  trailing: @Composable RowScope.() -> Unit = {},
) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = Dim.Edge, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    if (onBack != null) RoundButton(Ic.Back, stringResource(R.string.base_back), onBack)
    Column(Modifier.weight(1f).padding(start = 4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(title, Ty.Title, modifier = Modifier.weight(1f, fill = false).semantics { heading() }, maxLines = 2)
        if (badge != null) {
          Spacer(Modifier.width(8.dp))
          Badge(badge)
        }
      }
      if (sub != null) Txt(sub, Ty.Sub, p.grey)
    }
    if (who != null) Txt(who, Ty.Value, p.grey, Modifier.widthIn(max = 120.dp), maxLines = 1)
    if (link != null) LinkButton(link.first, link.second)
    trailing()
  }
}

/** 待删：旧的「这台的页面」标题栏：返回 + 右边的按钮，没有标题 */
@Composable
fun PhoneBar(onBack: () -> Unit = { AppState.back() }, trailing: @Composable RowScope.() -> Unit = {}) = SubBar(null, onBack, trailing)

/** 待删：旧的导航页标题栏。新页面用 [TabPage] */
@Composable
fun TopHeader(title: String, trailing: @Composable RowScope.() -> Unit = {}, leading: (@Composable () -> Unit)? = null) = TabBar(title) {
  leading?.invoke()
  trailing()
}

// ---------------- 底栏 ----------------

private class NavItem(val route: Route, val label: Int, val icon: ImageVector)

private val NAV_ITEMS = listOf(
  NavItem(Route.Home, R.string.base_tab_phone, Ic.TabPhone),
  NavItem(Route.Library, R.string.base_tab_system, Ic.TabSystem),
  NavItem(Route.AppSettings, R.string.base_tab_setting, Ic.TabSetting),
)

/** 底栏上次停在第几个：换过来的那一页从这里滑到自己 */
private object NavWas {
  var at = -1
}

/** 浮着的玻璃底栏（miuix 的）：手机 / 系统 / 设置。三个主页各带一个，位置一样，换页时选中的那块从上一个滑过来 */
@Composable
fun BottomNav(active: Route, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val still = rememberReduceMotion()
  val me = NAV_ITEMS.indexOfFirst { it.route == active }.coerceAtLeast(0)
  var at by remember { mutableIntStateOf(if (still || NavWas.at < 0) me else NavWas.at) }
  LaunchedEffect(me) {
    NavWas.at = me
    if (at != me) {
      repeat(2) { withFrameNanos { } }  // 先照旧位置排好，再滑
      at = me
    }
  }
  val big = bigText()
  GlassNavigationBar(
    NAV_ITEMS.map { GlassNavigationItem(icon = it.icon, label = stringResource(it.label)) }, at,
    { if (it != me) AppState.selectTab(NAV_ITEMS[it].route) },
    LocalBackdrop.current, modifier.padding(bottom = 18.dp), defaultWindowInsetsPadding = false,
    shadow = if (SOFT) null else GlassShadows.Float, stroke = if (SOFT) null else GlassNavigationBarDefaults.stroke(),
    height = 56.dp, capsuleMaxWidth = if (big) 320.dp else 262.dp, indicatorColor = p.track, selectedColor = p.accentText, unselectedColor = p.ink,
  )
}

/** 这台已经删了（比如在别的页删的）：回首页。正在离开的那一页不管 */
@Composable
fun withVm(id: String, content: @Composable (VmConfig) -> Unit) {
  val c = store.find(id)
  if (c == null) {
    val leaving = LocalPage.current?.leaving == true
    if (!leaving) LaunchedEffect(id) { AppState.reset() }
    return
  }
  content(c)
}
