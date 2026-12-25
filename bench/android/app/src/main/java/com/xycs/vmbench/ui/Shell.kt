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
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 外壳：页面骨架、标题栏、底部导航、页面栈 → 当前这一页。
// 只组合栈顶那一页，页面切换没有过渡动画：虚拟机画面（SurfaceView）同一时刻只能有一个。

/** 四个导航页的内容底下留多少。底部导航不再浮在内容上面，所以只是一点空；AppPage(reserveNav = true) 自己用 */
val LocalNavInset = compositionLocalOf { 0.dp }

private val NoBar: @Composable () -> Unit = {}

/**
 * 页面骨架：背景色、状态栏留白、固定的 header、可滚动的内容、可选的固定底栏。
 * reserveNav = 四个导航页（下面是底部导航，手机导航条的空由它留）；imeSafe = 键盘弹出时整页上移（带输入框的底栏用）。
 */
@Composable
fun AppPage(
  header: @Composable () -> Unit,
  bottomBar: @Composable () -> Unit = NoBar,
  listState: LazyListState = rememberLazyListState(),
  reserveNav: Boolean = false,
  imeSafe: Boolean = false,
  content: LazyListScope.() -> Unit,
) {
  val p = LocalPal.current
  val hasBar = bottomBar !== NoBar
  val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  Column(
    Modifier.fillMaxSize().background(p.bg).statusBarsPadding().then(if (imeSafe) Modifier.imePadding() else Modifier),
  ) {
    header()
    LazyColumn(
      Modifier.weight(1f).fillMaxWidth(), state = listState,
      contentPadding = PaddingValues(bottom = when {
        reserveNav -> LocalNavInset.current
        hasBar -> 16.dp
        else -> 24.dp + navBottom
      }),
    ) { content() }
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
    if (onBack != null) CircleIconButton(Ic.ChevronLeft, "返回", onBack) else Spacer(Modifier.width(8.dp))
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
    CircleIconButton(Ic.ChevronLeft, "返回", onBack)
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

/** 四个导航页的标题栏（系统库、实验室、设置）：标题 20/600 + 右边的按钮，高 60。titleSize 不再用 */
@Composable
fun TopHeader(
  title: String,
  titleSize: Int = 20,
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
  NavItem(Route.Home, "设备", Ic.PhoneHome),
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

/** 页面栈栈顶那一页；四个导航页下面是底部导航。切页没有动画，也只组合这一页 */
@Composable
fun Pages() {
  val p = LocalPal.current
  val top = AppState.top
  val isTab = top in AppState.tabs
  GuardCapture()
  // 导航先量，剩下的给页面
  Layout({
    CompositionLocalProvider(LocalNavInset provides (if (isTab) Dim.Bottom else 0.dp)) {
      key(top) { RouteHost(top) }
    }
    if (isTab) BottomNav(top, Modifier.layoutId("nav"))
  }, Modifier.fillMaxSize().background(p.bg)) { ms, c ->
    val loose = c.copy(minWidth = 0, minHeight = 0)
    val nav = ms.firstOrNull { it.layoutId == "nav" }?.measure(loose)
    val rest = (c.maxHeight - (nav?.height ?: 0)).coerceAtLeast(0)
    val page = ms.filter { it.layoutId != "nav" }.map { it.measure(loose.copy(maxHeight = rest)) }
    layout(c.maxWidth, c.maxHeight) {
      page.forEach { it.place(0, 0) }
      nav?.place(0, rest)
    }
  }
}

/** 这台已经删了（比如在别的页删的）：回首页 */
@Composable
fun withVm(id: String, content: @Composable (VmConfig) -> Unit) {
  val c = store.find(id)
  if (c == null) {
    LaunchedEffect(id) { AppState.reset() }
    return
  }
  content(c)
}

/** 还没做的页：标题 + 一张「这一页正在做」的卡。tab = true 用于导航页（大标题、下面是底部导航） */
@Composable
fun PlaceholderScreen(title: String, tab: Boolean = false) {
  val p = LocalPal.current
  AppPage(
    header = { if (tab) TopHeader(title) else BackHeader(title) },
    reserveNav = tab,
  ) {
    item("ph") {
      AppCard(modifier = Modifier.padding(top = 8.dp)) {
        Txt("这一页正在做", Ty.Section)
        Txt("新样稿的「$title」还没接上，先用别的入口。", Ty.Small, p.grey, modifier = Modifier.padding(top = 6.dp))
      }
    }
  }
}
