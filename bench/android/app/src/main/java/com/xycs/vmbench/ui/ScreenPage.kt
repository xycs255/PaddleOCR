package com.xycs.vmbench

import android.app.Activity
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.lang.ref.WeakReference
import java.util.Locale
import kotlinx.coroutines.delay

// 画面页（S09 竖屏 / S11 横屏）。性能：
// - 页面根和装 SurfaceView 的那一块不读 AppState.tick、也不读任何会变的状态；工具面板开关、边上小条开关都是 remember 的
//   MutableState，只在各自的叶子组合里读（读取的组合会单独重组，SurfaceView 那一块不重组）。
// - 会变的文字（状态行 / 横屏的时长胶囊）各是一个小叶子，LaunchedEffect 里每秒算一次字符串，变了才写状态。
// - 虚拟机关了回详情：RunningGuard 这个叶子读 tick，页面根不读。
// - 触摸和按键的路径一概没动（VmScreen 自己处理触摸）；画面上方不盖任何东西，只有「工具」面板打开时的遮罩，
//   和铺满兜底布局里右边缘那个小把手。

/** 画面页的底是纯黑（两个主题一样），上面的按键条、侧栏固定用深色配色 */
private val ScreenPal = Pal(true)

/**
 * 画面圆角裁剪的总开关：SurfaceView 在高版本系统上圆角裁剪由合成器做，个别机型可能不走硬件叠加层、更费电；
 * 觉得有影响把它改成 false 就变成直角。
 */
private const val CLIP_DISPLAY = true

/** 竖屏时显示画面以外要占的高度：上边距 14 + 间距 12 + 状态行 16 + 间距 12 + 按键条 58 + 下边距 18 */
private val ChromeV = 130.dp

@Composable
fun VmScreenRoute(c: VmConfig) {
  val ctx = LocalContext.current
  // 工具面板开着没有、铺满兜底布局里边上的竖条展开没有：都只在叶子里读 .value
  val sheet = remember { mutableStateOf(false) }
  val rail = remember { mutableStateOf(false) }
  // 沉浸：藏掉手机的状态栏和导航栏（从边上滑出来）
  DisposableEffect(Unit) {
    val w = (ctx as Activity).window
    val ic = WindowCompat.getInsetsController(w, w.decorView)
    ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    ic.hide(WindowInsetsCompat.Type.systemBars())
    onDispose {
      ic.show(WindowInsetsCompat.Type.systemBars())
      AppState.host.setLandscape(null)
    }
  }
  // 手机的返回 = 虚拟机的返回；退出画面用「收起」
  BackHandler { VmScreen.pressKey(VmScreen.KEY_BACK) }
  // 虚拟机关了就回详情
  if (!engine.isRunning(c)) {
    LaunchedEffect(Unit) { AppState.back() }
    return
  }
  RunningGuard(c)
  val r = engine.screenSize(c)
  val aspect = r[0].toFloat() / r[1]
  val exit = { AppState.back() }
  val openTools = {
    rail.value = false
    sheet.value = true
  }
  BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.displayCutout)) {
    val landscape = maxWidth > maxHeight
    // 竖屏、下面放得下状态行和按键条：画面缩进去一点，按样稿摆
    val portraitW = min(maxWidth - 34.dp, (maxHeight - ChromeV) * aspect)
    // 横屏：两边各留 16 边距 + 56 侧栏 + 16 间距；画面是竖屏比例，只把手机转过来，画面不转（两边黑边）
    val landW = min(maxWidth - 176.dp, (maxHeight - 24.dp) * aspect)
    when {
      !landscape && portraitW >= maxWidth * 0.7f -> {
        val fitH = portraitW / aspect
        Column(
          Modifier.fillMaxSize().padding(top = 14.dp, bottom = 18.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
          VmDisplay(c, r, portraitW, fitH, 18.dp)
          StatusLine(c)
          ControlPill(exit, openTools)
        }
      }
      // 横屏：左栏 收起 + 时长，右栏 按键 + 工具
      landscape && landW >= 120.dp -> {
        val fitH = landW / aspect
        Row(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
          Column(Modifier.width(56.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
            CircleIconButton(Ic.Down, "收起", exit, 56.dp, ScreenPal.card, ScreenPal.text2, iconSize = 22.dp)
            UptimeCapsule()
          }
          Spacer(Modifier.width(16.dp))
          Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { VmDisplay(c, r, landW, fitH, 14.dp) }
          Spacer(Modifier.width(16.dp))
          Column(Modifier.width(56.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
            KeyPill()
            ToolsRailButton(openTools)
          }
        }
      }
      // 放不下：画面铺满，右边缘一个小把手，点开竖着的一条（收起 / 三个键 / 工具），几秒后自己收回去
      else -> {
        val fitW = min(maxWidth, maxHeight * aspect)
        Box(Modifier.fillMaxSize()) {
          Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { VmDisplay(c, r, fitW, fitW / aspect, 0.dp) }
          EdgeRail(rail, exit, openTools, Modifier.align(Alignment.CenterEnd))
        }
      }
    }
    ToolsSheetHost(c, sheet, landscape)
  }
}

/** 虚拟机停了就回详情。读 tick 的只有这个叶子，页面根不读 */
@Composable
private fun RunningGuard(c: VmConfig) {
  AppState.tick
  if (!engine.isRunning(c)) LaunchedEffect(Unit) { AppState.back() }
}

/**
 * 虚拟机画面本体。AndroidView 的工厂、liveScreen、触摸都和原来一样；外面套一层 Box 只为了圆角裁剪和读屏描述。
 * 这个组合里没有任何会变的状态。
 */
@Composable
private fun VmDisplay(c: VmConfig, r: IntArray, w: Dp, h: Dp, radius: Dp) {
  Box(
    Modifier.size(w, h)
      .then(if (CLIP_DISPLAY && radius > 0.dp) Modifier.clip(RoundedCornerShape(radius)) else Modifier)
      .semantics { contentDescription = "${c.name}的画面"; role = Role.Image },
  ) {
    AndroidView(
      factory = { VmScreen(it, r[0], r[1]).also { v -> liveScreen = WeakReference(v) } },
      modifier = Modifier.fillMaxSize(),
    )
  }
}

// ---------------- 状态（每秒一次的叶子） ----------------

private fun uptimeSec(): Long = if (engine.startedAt > 0) (SystemClock.elapsedRealtime() - engine.startedAt) / 1000 else 0L

/** 01:12:03 */
private fun clock(sec: Long): String =
  String.format(Locale.ROOT, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)

/** 状态行：名字 · 时长 · CPU（引擎量到了才有） · 测流畅度的进度（在测才有）。没有帧率这一项：引擎量不到 */
private fun statusText(c: VmConfig): String {
  val e = engine
  val sb = StringBuilder(c.name).append(" · ")
  when {
    e.shuttingDown -> sb.append("正在关机")
    e.booted() -> sb.append(clock(uptimeSec()))
    else -> sb.append("启动中 ").append(e.stage + 1).append('/').append(VmEngine.STAGES.size)
  }
  val cpu = e.cpuPct
  if (cpu >= 0) sb.append(" · CPU ").append(cpu).append('%')
  val sm = e.smoothLabel
  if (sm != null) sb.append(" · 测流畅度：").append(sm)
  return sb.toString()
}

/** 画面下面那一行：绿点（启动中 / 关机中是琥珀点）+ 等宽小字。每秒算一次，字变了才写状态 */
@Composable
private fun StatusLine(c: VmConfig) {
  val p = ScreenPal
  var text by remember { mutableStateOf(statusText(c)) }
  var steady by remember { mutableStateOf(engine.booted() && !engine.shuttingDown) }
  LaunchedEffect(c.id) {
    while (true) {
      val s = statusText(c)
      if (s != text) text = s
      val ok = engine.booted() && !engine.shuttingDown
      if (ok != steady) steady = ok
      delay(1000)
    }
  }
  Row(Modifier.height(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Box(Modifier.size(6.dp).background(if (steady) p.success else p.warn, CircleShape))
    T(text, 11, p.text3, mono = true, maxLines = 1, lineHeight = 16)
  }
}

/** 横屏左栏的时长胶囊：绿点 + 等宽的 hh:mm 时长；没开好就写「启动中」；在测流畅度时下面多一行进度 */
@Composable
private fun UptimeCapsule() {
  val p = ScreenPal
  var label by remember { mutableStateOf("") }
  var desc by remember { mutableStateOf("") }
  var steady by remember { mutableStateOf(false) }
  var sm by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(Unit) {
    while (true) {
      val e = engine
      val ok = e.booted() && !e.shuttingDown
      val s = uptimeSec()
      val l = when {
        e.shuttingDown -> "关机中"
        !e.booted() -> "启动中"
        else -> String.format(Locale.ROOT, "%02d:%02d", s / 3600, s / 60 % 60)
      }
      val m = e.smoothLabel
      if (m != sm) sm = m
      val d = when {
        e.shuttingDown -> "正在关机"
        !e.booted() -> "启动中"
        else -> "运行中，已运行 ${s / 3600} 小时 ${s / 60 % 60} 分"
      } + (if (m != null) "，测流畅度：$m，请别碰画面" else "")
      if (l != label) label = l
      if (d != desc) desc = d
      if (ok != steady) steady = ok
      delay(1000)
    }
  }
  Column(
    Modifier.width(56.dp).clip(RoundedCornerShape(28.dp)).background(p.card).padding(vertical = 14.dp)
      .semantics(mergeDescendants = true) { contentDescription = desc; liveRegion = LiveRegionMode.Polite },
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Box(Modifier.size(13.dp).background(if (steady) p.successHalo else p.warnHalo, CircleShape), contentAlignment = Alignment.Center) {
      Box(Modifier.size(7.dp).background(if (steady) p.success else p.warn, CircleShape))
    }
    T(label, 12, p.text, FontWeight.Medium, mono = true, maxLines = 1, lineHeight = 16)
    val m = sm
    if (m != null) T(m, 10, p.accentText, mono = true, maxLines = 1, lineHeight = 14)
  }
}

// ---------------- 按键 ----------------

private class ScreenKey(val icon: ImageVector, val desc: String, val code: Int)

private val KEYS = listOf(
  ScreenKey(Ic.NavBack, "返回", VmScreen.KEY_BACK),
  ScreenKey(Ic.Home, "主页", VmScreen.KEY_HOMEPAGE),
  ScreenKey(Ic.Recents, "多任务", VmScreen.KEY_APPSELECT),
)

@Composable
private fun KeyButton(k: ScreenKey, tint: Color) {
  CircleIconButton(k.icon, k.desc, { VmScreen.pressKey(k.code) }, 44.dp, Color.Transparent, tint, iconSize = 20.dp)
}

/** 竖屏下面那条控制条：收起 | 返回 主页 多任务 | 工具 */
@Composable
private fun ControlPill(onExit: () -> Unit, onTools: () -> Unit) {
  val p = ScreenPal
  val shape = RoundedCornerShape(29.dp)
  Row(
    Modifier.height(58.dp).clip(shape).background(p.card).border(1.dp, p.border, shape).padding(horizontal = 7.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    CircleIconButton(Ic.Down, "收起", onExit, 44.dp, Color.Transparent, p.text, iconSize = 22.dp)
    Box(Modifier.width(1.dp).height(24.dp).background(p.border))
    for (k in KEYS) KeyButton(k, p.text)
    Box(Modifier.width(1.dp).height(24.dp).background(p.border))
    Row(
      Modifier.height(44.dp).tap(onTools, true, Role.Button).clip(RoundedCornerShape(22.dp)).background(p.accentSoft)
        .padding(start = 12.dp, end = 16.dp).semantics { contentDescription = "工具" },
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      AppIcon(Ic.Grid, null, p.accentText, 18.dp)
      T("工具", 14, p.accentText, FontWeight.SemiBold, maxLines = 1)
    }
  }
}

/** 横屏右栏上面的按键条：返回 / 主页 / 多任务，竖着排 */
@Composable
private fun KeyPill() {
  val p = ScreenPal
  Column(
    Modifier.width(56.dp).clip(RoundedCornerShape(28.dp)).background(p.card).padding(6.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    for (k in KEYS) KeyButton(k, p.text2)
  }
}

/** 横屏右栏下面的「工具」：56×64 */
@Composable
private fun ToolsRailButton(onTools: () -> Unit) {
  val p = ScreenPal
  Column(
    Modifier.size(56.dp, 64.dp).tap(onTools, true, Role.Button).clip(RoundedCornerShape(28.dp)).background(p.card)
      .semantics { contentDescription = "工具" },
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
  ) {
    AppIcon(Ic.Grid, null, p.accentText, 20.dp)
    T("工具", 11, p.accentText, FontWeight.SemiBold, maxLines = 1)
  }
}

/**
 * 铺满兜底布局的右边缘：平时一个小把手，点一下展开成竖条（收起 / 返回 / 主页 / 多任务 / 工具），4 秒没动自己收起。
 * 只在这个叶子里读 open，页面根不重组。
 */
@Composable
private fun EdgeRail(open: MutableState<Boolean>, onExit: () -> Unit, onTools: () -> Unit, modifier: Modifier) {
  val p = ScreenPal
  var poke by remember { mutableIntStateOf(0) }
  if (!open.value) {
    // 点击区 44×72：贴着右边缘。只在铺满兜底布局里出现（没有黑边可放），这一条会吃掉画面右缘 44dp 的触摸
    Box(
      modifier.size(44.dp, 72.dp).tap({ open.value = true }, true, Role.Button).semantics { contentDescription = "展开按键条" },
      contentAlignment = Alignment.CenterEnd,
    ) {
      Box(Modifier.padding(end = 3.dp).size(5.dp, 48.dp).clip(RoundedCornerShape(3.dp)).background(Color.White.copy(alpha = 0.45f)))
    }
    return
  }
  LaunchedEffect(poke) {
    delay(4000)
    open.value = false
  }
  Column(
    modifier.padding(end = 8.dp).clip(RoundedCornerShape(26.dp)).background(p.card.copy(alpha = 0.92f)).border(1.dp, p.border, RoundedCornerShape(26.dp))
      .padding(vertical = 6.dp, horizontal = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    CircleIconButton(Ic.Down, "收起", onExit, 44.dp, Color.Transparent, p.text, iconSize = 22.dp)
    for (k in KEYS) {
      CircleIconButton(k.icon, k.desc, {
        poke++
        VmScreen.pressKey(k.code)
      }, 44.dp, Color.Transparent, p.text2, iconSize = 20.dp)
    }
    CircleIconButton(Ic.Grid, "工具", onTools, 44.dp, p.accentSoft, p.accentText, iconSize = 20.dp)
  }
}
