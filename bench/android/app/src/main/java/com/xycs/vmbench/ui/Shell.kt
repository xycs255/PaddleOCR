package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 外壳：页面骨架、标题栏、底部导航。页面栈 → 当前这一页、换页的过渡在 PageMove.kt。

/** 四个导航页的内容底下留多少。底部导航不再浮在内容上面，所以只是一点空；AppPage(reserveNav = true) 自己用 */
val LocalNavInset = compositionLocalOf { 0.dp }

private val NoBar: @Composable () -> Unit = {}

/**
 * 页面骨架：背景色、状态栏留白、固定的 header、可滚动的内容、可选的固定底栏。
 * reserveNav = 四个导航页（下面是底部导航，手机导航条的空由它留）；imeSafe = 键盘弹出时整页上移（带输入框的底栏用）。
 * float = 浮在内容上面的底部滑出条（[SlideBar]），出现时内容底下自动多留出它的高度；jumps = 标题栏下面有分段跳转条（[JumpTabs]）时传进来。
 * 退回来时停在离开时的地方；AppState.jump 跳过来时滚到那一项（每一项都要有 key）。listState 只在页面自己要滚的时候才传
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
  content: LazyListScope.() -> Unit,
) {
  val p = LocalPal.current
  val hasBar = bottomBar !== NoBar
  val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val state = listState ?: jumps?.state ?: rememberLazyListState()
  val list = remember(state) { PageList(state) }
  if (listState == null) KeepPlace(state)
  if (jumps != null) jumps.find = { indexOfKey(content, it) }
  JumpFollower(list) { indexOfKey(content, it) }
  var floatH by remember { mutableIntStateOf(0) }
  Column(
    Modifier.fillMaxSize().background(p.bg).statusBarsPadding().then(if (imeSafe) Modifier.imePadding() else Modifier),
  ) {
    header()
    Box(Modifier.weight(1f).fillMaxWidth()) {
      CompositionLocalProvider(LocalPageList provides list) {
        LazyColumn(
          Modifier.fillMaxSize().onGloballyPositioned { list.box = it }, state = state,
          contentPadding = PaddingValues(bottom = when {
            reserveNav -> LocalNavInset.current
            hasBar -> 16.dp
            else -> 24.dp + navBottom
          } + with(LocalDensity.current) { floatH.toDp() }),
        ) { content() }
      }
      if (float != null) Box(Modifier.align(Alignment.BottomCenter).then(if (reserveNav || hasBar) Modifier else Modifier.navigationBarsPadding()).onSizeChanged { floatH = it.height }) { float() }
    }
    if (hasBar) Box(Modifier.fillMaxWidth().background(p.bg).then(if (reserveNav) Modifier else Modifier.navigationBarsPadding())) { bottomBar() }
  }
}

/**
 * 内页标题栏：返回 + 标题 20/600（+ 副标题 13）+ 右边。高 68。右边三选一：who = 手机名（灰字）；link = 文字链接（「从备份导入」）；trailing = 图标按钮。
 * onBack = null 没有返回键；badge 是标题后面的小标签
 */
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
    Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(start = 8.dp, end = if (who != null) 20.dp else 8.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (onBack != null) CircleIconButton(Ic.Back, "返回", onBack) else Spacer(Modifier.width(8.dp))
    Spacer(Modifier.width(4.dp))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(title, Ty.Title, modifier = Modifier.weight(1f, fill = false).semantics { heading() }, maxLines = 2)
        if (badge != null) {
          Spacer(Modifier.width(8.dp))
          Badge(badge)
        }
      }
      if (sub != null) Txt(sub, Ty.Sub, p.grey)
    }
    if (who != null) Txt(who, Ty.Value, p.grey, Modifier.padding(start = 12.dp).widthIn(max = 120.dp), maxLines = 1)
    if (link != null) LinkButton(link.first, link.second)
    trailing()
  }
}

/** 「这台的页面」标题栏：返回 + 右边的按钮（更多操作）。高 60，没有标题：名字写在手机图旁边 */
@Composable
fun PhoneBar(onBack: () -> Unit = { AppState.back() }, trailing: @Composable RowScope.() -> Unit = {}) {
  Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    CircleIconButton(Ic.Back, "返回", onBack)
    Spacer(Modifier.weight(1f))
    trailing()
  }
}

/** 首页标题栏：App 图标 28 + 名称 + 加号。高 60 */
@Composable
fun HomeBar(onNew: () -> Unit) {
  Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = Dim.Edge, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    AppMark(28.dp)
    Spacer(Modifier.width(10.dp))
    Txt("虚拟安卓", Ty.Section, modifier = Modifier.weight(1f).semantics { heading() })
    CircleIconButton(Ic.Plus, "新建虚拟手机", onNew)
  }
}

private val MARK = PathParser().parsePathString(
  "M46 24h16a10 10 0 0 1 10 10v40a10 10 0 0 1-10 10H46a10 10 0 0 1-10-10V34a10 10 0 0 1 10-10z" +
    "M54 40.5a7.5 7.5 0 0 0-4 13.8L47.6 68h12.8L58 54.3a7.5 7.5 0 0 0-4-13.8z",
).toPath().apply { fillType = PathFillType.EvenOdd }

/** App 图标（和桌面上的一样，不跟主题色）。只在首页和欢迎页出现 */
@Composable
fun AppMark(size: Dp) {
  Canvas(Modifier.size(size)) {
    drawRoundRect(Color(0xFF5B47E0), cornerRadius = CornerRadius(this.size.width * 0.283f))
    // 图标画布 108，显示中间的 72，图形缩到八成
    val k = this.size.width / 72f
    withTransform({
      scale(k, k, Offset.Zero)
      translate(10.8f - 18f, 10.8f - 18f)
      scale(0.8f, 0.8f, Offset.Zero)
    }) { drawPath(MARK, Color.White) }
  }
}

/** 四个导航页的标题栏（系统库、实验室、设置）：标题 20/600 + 右边的按钮，高 60 */
@Composable
fun TopHeader(
  title: String,
  trailing: @Composable RowScope.() -> Unit = {},
  leading: (@Composable () -> Unit)? = null,
) {
  Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = Dim.Edge, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    if (leading != null) {
      leading()
      Spacer(Modifier.width(10.dp))
    }
    Txt(title, Ty.Title, modifier = Modifier.weight(1f).semantics { heading() })
    trailing()
  }
}

private class NavItem(val route: Route, val label: String, val icon: ImageVector)

private val NAV_ITEMS = listOf(
  NavItem(Route.Home, "设备", Ic.Phone),
  NavItem(Route.Library, "系统库", Ic.Layers),
  NavItem(Route.Lab, "实验室", Ic.Flask),
  NavItem(Route.AppSettings, "设置", Ic.Gear),
)

/** 底部导航（设备 / 系统库 / 实验室 / 设置）：高 80，贴着底；当前项有 56×32 的淡紫底，字 600 */
@Composable
fun BottomNav(active: Route, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Row(
    modifier.fillMaxWidth().background(p.surface).drawBehind { drawRect(p.line, size = Size(size.width, 1.dp.toPx())) }
      .navigationBarsPadding().heightIn(min = 80.dp).padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp).selectableGroup(),
  ) {
    for (it in NAV_ITEMS) {
      val on = it.route == active
      val src = remember { MutableInteractionSource() }
      val fg = if (on) p.violetText else p.grey
      Column(
        Modifier.weight(1f).feel(src, ring = 16.dp).selectable(on, src, null, true, Role.Tab) { if (!on) AppState.selectTab(it.route) },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Box(Modifier.size(56.dp, 32.dp).clip(RoundedCornerShape(16.dp)).background(if (on) p.violetWash else Color.Transparent), contentAlignment = Alignment.Center) {
          AppIcon(it.icon, null, fg, Dim.IconRow)
        }
        Txt(it.label, if (on) Ts(12, 16, FontWeight.SemiBold) else Ty.Tab, fg, align = TextAlign.Center)
      }
    }
  }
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
