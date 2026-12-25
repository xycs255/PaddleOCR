package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 外壳：页面骨架、顶栏、底部浮动导航、页面栈 → 当前这一页。
// 只组合栈顶那一页，页面切换没有过渡动画：虚拟机画面（SurfaceView）同一时刻只能有一个。

/** 底部要给浮动导航留的高度（只有四个导航页有值：100dp + 手机导航栏）；AppPage(reserveNav = true) 自己用 */
val LocalNavInset = compositionLocalOf { 0.dp }

private val NoBar: @Composable () -> Unit = {}

/**
 * 页面骨架：背景色、状态栏留白、固定的 header、可滚动的内容、可选的固定底栏。
 * reserveNav = 这页有底部浮动导航（内容底部留 LocalNavInset）；imeSafe = 键盘弹出时整页上移（带输入框的底栏用）。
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

/** 二级页的顶栏：返回键 + 标题（可带徽章）+ 右边的按钮。onBack = null 没有返回键 */
@Composable
fun BackHeader(
  title: String,
  onBack: (() -> Unit)? = { AppState.back() },
  badge: String? = null,
  trailing: @Composable RowScope.() -> Unit = {},
) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().height(64.dp).padding(start = 8.dp, end = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (onBack != null) CircleIconButton(Ic.ChevronLeft, "返回", onBack, 44.dp, Color.Transparent, p.text, iconSize = 24.dp)
    else Spacer(Modifier.width(12.dp))
    Spacer(Modifier.width(4.dp))
    T(title, 20, p.text, FontWeight.Bold, maxLines = 1, ls = -0.2f, lineHeight = 28, modifier = Modifier.weight(1f, fill = badge == null))
    if (badge != null) {
      Spacer(Modifier.width(8.dp))
      Badge(badge)
      Spacer(Modifier.weight(1f))
    }
    trailing()
  }
}

/** 四个导航页的顶栏：大标题 + 右边的按钮（leading 放在标题前，比如应用图标） */
@Composable
fun TopHeader(
  title: String,
  titleSize: Int = 26,
  trailing: @Composable RowScope.() -> Unit = {},
  leading: (@Composable () -> Unit)? = null,
) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().height(70.dp).padding(start = 20.dp, end = 16.dp, top = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (leading != null) {
      leading()
      Spacer(Modifier.width(12.dp))
    }
    T(title, titleSize, p.text, FontWeight.Bold, maxLines = 1, ls = -0.4f, lineHeight = titleSize + 6, modifier = Modifier.weight(1f))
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

/** 底部浮动导航（设备 / 系统库 / 实验室 / 设置）：离边 16、离底 18，高 66 的胶囊；当前项用强调色字 */
@Composable
fun FloatingNav(active: Route, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(33.dp)
  Row(
    modifier.padding(horizontal = 16.dp).padding(bottom = 18.dp).navigationBarsPadding().fillMaxWidth().height(66.dp)
      .then(if (!p.dark) Modifier.shadow(12.dp, shape, false, Color(0x14121318), Color(0x1F121318)) else Modifier)
      .clip(shape).background(p.navBg).border(1.dp, p.border, shape).padding(horizontal = 6.dp).selectableGroup(),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    for (it in NAV_ITEMS) {
      val on = it.route == active
      val src = remember { MutableInteractionSource() }
      Column(
        Modifier.weight(1f).fillMaxHeight().selectable(on, src, null, true, Role.Tab) { if (!on) AppState.selectTab(it.route) },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
      ) {
        AppIcon(it.icon, null, if (on) p.accentText else p.text2, 22.dp)
        Spacer(Modifier.height(3.dp))
        T(it.label, 11, if (on) p.accentText else p.text2, if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, lineHeight = 14, align = TextAlign.Center)
      }
    }
  }
}

/** 页面栈栈顶那一页；导航页下面浮着导航条。切页没有动画，也只组合这一页 */
@Composable
fun Pages() {
  val p = LocalPal.current
  val top = AppState.top
  val isTab = top in AppState.tabs
  GuardCapture()
  val navInset: Dp = 100.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  Box(Modifier.fillMaxSize().background(p.bg)) {
    CompositionLocalProvider(LocalNavInset provides (if (isTab) navInset else 0.dp)) {
      key(top) { RouteHost(top) }
    }
    if (isTab) FloatingNav(top, Modifier.align(Alignment.BottomCenter))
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

/** 还没做的页：标题 + 一张「这一页正在做」的卡。tab = true 用于导航页（大标题、给浮动导航留位置） */
@Composable
fun PlaceholderScreen(title: String, tab: Boolean = false) {
  val p = LocalPal.current
  AppPage(
    header = { if (tab) TopHeader(title) else BackHeader(title) },
    reserveNav = tab,
  ) {
    item("ph") {
      AppCard(modifier = Modifier.padding(top = 8.dp)) {
        T("这一页正在做", 17, p.text, FontWeight.Bold)
        T("新样稿的「$title」还没接上，先用别的入口。", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 6.dp))
      }
    }
  }
}
