package com.xycs.vmbench

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

// 画面页（S09 竖屏 / S11 横屏）：真沉浸全屏。
// - 系统栏（状态栏 + 导航栏 / 手势条）整个藏掉，从边上滑一下才临时露出；画面铺在整块屏幕上，包括刘海和手势条下面。
// - 画面是一个 VmScreen（SurfaceView），自己在 onMeasure 里按客户机的宽高比取最大尺寸（客户机尺寸 = 手机屏幕等比缩小时正好铺满，
//   不拉伸；预设分辨率在这台手机上会留黑边但也不失真）。触摸按这个视图归一化，所以映射是精确的。
// - 旋转手机不重建 Activity（manifest 的 configChanges），也不重建 SurfaceView：画面只有这一处。只是把手机横过来，虚拟机还是竖屏、
//   居中、两边黑；工具里点「横屏」才让虚拟机跟着转（RotationFollower），离开这一页自动转回竖屏，缩略图就一直是正的。
// - 缩成画中画小窗时只留画面（AppState.inPip）。
// - 画面页上唯一常驻的东西是右边缘一个半透明小把手（ScreenRail.kt），点开是按键条，往里拖就收起画面；虚拟机要相机、手机给不了时上面有
//   一句为什么（CamWhy），正在发文件、装应用、录屏时也有一句（BusyNote）；「工具」面板盖在画面上，里面的东西都放在安全区里。
// - 性能：页面根和装 SurfaceView 的那一块不读 AppState.tick、也不读任何会变的状态；工具面板开关、边上小条开关都是 remember 的
//   MutableState，只在各自的叶子组合里读。

/** 画面页的底是纯黑（两个主题一样），上面的按键条、侧栏固定用深色配色 */
internal val ScreenPal: Pal get() = palOf(true)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VmScreenRoute(c: VmConfig) {
  val ctx = LocalContext.current
  // 工具面板开着没有、边上的竖条展开没有：都只在叶子里读 .value
  val sheet = remember { mutableStateOf(false) }
  val rail = remember { mutableStateOf(false) }
  // 沉浸：藏掉手机的状态栏和导航栏（从边上滑出来），画着刘海和手势条下面
  DisposableEffect(Unit) {
    val act = ctx as Activity
    val w = act.window
    WindowCompat.setDecorFitsSystemWindows(w, false)
    // 刘海：横竖屏都画到刘海下面（enableEdgeToEdge 已经设过，这里保险；离开不还原，这就是 Activity 默认的）
    if (Build.VERSION.SDK_INT >= 28) {
      w.attributes = w.attributes.also {
        it.layoutInDisplayCutoutMode =
          if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
          else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      }
    }
    val ic = WindowCompat.getInsetsController(w, w.decorView)
    // 画面页底是纯黑：系统栏图标（时钟、电量、手势条）一律用浅色，不然亮色主题下的深色图标在黑底上看不见；离开时原样还回去
    val oldBehavior = ic.systemBarsBehavior
    val oldLightStatus = ic.isAppearanceLightStatusBars
    val oldLightNav = ic.isAppearanceLightNavigationBars
    ic.isAppearanceLightStatusBars = false
    ic.isAppearanceLightNavigationBars = false
    ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    ic.hide(WindowInsetsCompat.Type.systemBars())
    // 弹窗、输入法、下拉通知栏回来之后系统栏会露出来：窗口重新拿到焦点、回到前台时再藏一次
    val focus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { has -> if (has) ic.hide(WindowInsetsCompat.Type.systemBars()) }
    w.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focus)
    val lifecycle = (ctx as? LifecycleOwner)?.lifecycle
    val obs = LifecycleEventObserver { _, ev -> if (ev == Lifecycle.Event.ON_RESUME) ic.hide(WindowInsetsCompat.Type.systemBars()) }
    lifecycle?.addObserver(obs)
    onDispose {
      lifecycle?.removeObserver(obs)
      try {
        w.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
      } catch (_: Exception) {
      }
      // 离开画面就没有帧了：录屏先停并保存；虚拟机转回竖屏（本来就是竖的什么也不做）
      VmRecorder.stopActive("离开了画面")
      engine.rotation.set(c.id, false, null)
      engine.slideTest.cancel("离开了画面，这次不算")
      // 先还方向再还系统栏：方向变化和栏的 insets 变化别挤在同一帧
      AppState.host.setLandscape(null)
      ic.systemBarsBehavior = oldBehavior
      ic.isAppearanceLightStatusBars = oldLightStatus
      ic.isAppearanceLightNavigationBars = oldLightNav
      ic.show(WindowInsetsCompat.Type.systemBars())
    }
  }
  // 手机的返回 = 虚拟机的返回；退出画面用「收起」
  PageBack { VmScreen.pressKey(VmScreen.KEY_BACK) }
  // 虚拟机关了就回详情
  if (!engine.isRunning(c)) {
    LaunchedEffect(Unit) { AppState.backFrom(Route.Screen(c.id)) }
    return
  }
  RunningGuard(c)
  SnapshotFollower(c)
  RefreshFollower()
  RotationFollower { liveScreen?.get() }  // 这时 surface 可能还没建好，不能用 liveView
  LaunchedEffect(Unit) {
    if (pipPending) {
      pipPending = false
      delay(500)  // 等画面接上，不然缩小动画是黑的
      enterPipNow()
    }
  }
  val r = engine.screenSize(c)
  val exit = { AppState.backFrom(Route.Screen(c.id)) }
  val openTools = {
    rail.value = false
    sheet.value = true
  }
  // 手机现在是不是横着（只管工具面板的列数和把手的位置；分屏时看窗口的方向才对）
  val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
  // 系统栏藏起来时可见的 insets 是 0，所以要用 IgnoringVisibility：覆盖层放在「系统栏本来的位置」之内，加上刘海
  val safe = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
  val say = stringResource(R.string.phone_screen_of, c.name)
  Box(Modifier.fillMaxSize().background(Color.Black)) {
    // 整个屏幕都是画面：一个 VmScreen，不加尺寸，由它自己按比例取最大。旋转时这个 AndroidView 不重建
    Box(
      Modifier.fillMaxSize().semantics { contentDescription = say; role = Role.Image },
      contentAlignment = Alignment.Center,
    ) {
      AndroidView(factory = { VmScreen(it, r[0], r[1], true).also { v -> liveScreen = WeakReference(v) } })
      Handover(remember { LastFrame.of(c) }, r[1].toFloat() / r[0])
    }
    ScreenOverlays {
      EdgeRail(
        c, rail, exit, openTools, landscape,
        Modifier.align(Alignment.CenterEnd)
          // 竖屏下往里缩出右边的返回手势区，横屏避开刘海和手势条
          .windowInsetsPadding(safe.union(WindowInsets.systemGestures).only(WindowInsetsSides.End + WindowInsetsSides.Vertical)),
      )
      Column(
        Modifier.align(Alignment.TopCenter).windowInsetsPadding(safe).padding(horizontal = Dim.Edge, vertical = 12.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally,
      ) {
        CamWhy()
        BusyNote()
      }
      ToolsSheetHost(c, sheet, landscape)
      SlideTestBar(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(safe))
    }
  }
}

/**
 * 刷新率（docs/refresh-rate.md §2.5）：画面在前台时向手机要想要的那一档（窗口点名显示模式，画面的 surface 再说一次），
 * 手机实际给多少随时报给引擎，虚拟机跟着换。小窗、切出去、离开这一页都不再要，窗口原来的偏好还回去。
 */
@Composable
private fun RefreshFollower() {
  AppState.tick
  val act = LocalContext.current as Activity
  val f = remember { RefreshLink(act) }
  val want = engine.refresh.hint()
  val pip = AppState.inPip
  DisposableEffect(Unit) {
    f.start()
    onDispose { f.stop() }
  }
  LaunchedEffect(want, pip) { f.update(want, pip) }
}

private class RefreshLink(private val act: Activity) : android.hardware.display.DisplayManager.DisplayListener, LifecycleEventObserver {
  private val dm = act.getSystemService(android.content.Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
  private val lifecycle = (act as? LifecycleOwner)?.lifecycle
  private var old = 0
  private var want = 0
  private var pip = false
  private var on = false

  /** 窗口在哪块屏上；还没挂上去就当是手机自己的 */
  private fun display() = act.window.decorView.display ?: PhoneScreen.main(act)

  fun start() {
    old = act.window.attributes.preferredDisplayModeId
    dm.registerDisplayListener(this, android.os.Handler(android.os.Looper.getMainLooper()))
    lifecycle?.addObserver(this)
  }

  fun stop() {
    on = false
    dm.unregisterDisplayListener(this)
    lifecycle?.removeObserver(this)
    PhoneScreen.ask(act.window, old)
    engine.phoneScreen(display(), false)
  }

  fun update(want: Int, pip: Boolean) {
    on = true
    this.want = want
    this.pip = pip
    liveScreen?.get()?.hintAgain(pip)
    report()
  }

  private fun report() {
    if (!on) return
    val d = display()
    val mode = if (pip) 0 else PhoneScreen.mode(d, want)
    PhoneScreen.ask(act.window, if (mode != 0) mode else old)
    engine.phoneScreen(d, !pip && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false)
  }

  override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) = report()

  /** 刷新率、分辨率变了都到这；窗口可能刚挪到别的屏幕上，所以不看是哪一块 */
  override fun onDisplayChanged(displayId: Int) = report()

  override fun onDisplayAdded(displayId: Int) {}

  override fun onDisplayRemoved(displayId: Int) = report()
}

/** 盖在画面上的东西：小窗里收不到触摸，全都不画 */
@Composable
private fun ScreenOverlays(content: @Composable () -> Unit) {
  if (!AppState.inPip) content()
}

/** 画面上面的一句话。点不到它，手指照样落在画面上。say = 出来时读屏念一遍；一直在变的进度不念 */
@Composable
private fun TopNote(text: String, say: Boolean = true) {
  val p = ScreenPal
  Txt(
    text, Ty.Small, p.ink,
    Modifier.clip(RoundedCornerShape(Dim.RCard)).background(p.panel).semantics { if (say) liveRegion = LiveRegionMode.Polite }
      .padding(horizontal = 16.dp, vertical = 10.dp),
  )
}

/** 虚拟机里正开着相机、手机给不了：说为什么 */
@Composable
private fun CamWhy() {
  val why by remember { derivedStateOf { AppState.tick; engine.cam.problem() } }
  TopNote(stringResource(camWhy(why ?: return)))
}

/** 正在发文件、取文件、装应用的进度；正在录屏。没有就不画 */
@Composable
private fun BusyNote() {
  val send by remember {
    derivedStateOf {
      AppState.tick
      Transfers.now?.let { n ->
        val all = engine.jobAll
        val what = if (n.kind == TransferLog.SEND) R.string.phone_busy_send else if (n.kind == TransferLog.FETCH) R.string.phone_busy_fetch else R.string.phone_busy_apk
        what to shortName(n.name) + (if (n.total > 1) " ${n.index + 1}/${n.total}" else "") + if (all > 0) " ${(engine.jobDone * 100 / all).coerceIn(0, 100)}%" else ""
      }
    }
  }
  send?.let { TopNote(stringResource(it.first, it.second), false) }
  if (ScreenRec.state == VmRecorder.RECORDING) TopNote(stringResource(R.string.phone_record_on))
}

/** 虚拟机停了就回详情。读 tick 的只有这个叶子，页面根不读 */
@Composable
private fun RunningGuard(c: VmConfig) {
  AppState.tick
  if (!engine.isRunning(c)) LaunchedEffect(Unit) { AppState.backFrom(Route.Screen(c.id)) }
}

/** 在画面里点了「关机并创建快照」：换到快照那页去看进度，不对着正在关的画面等 */
@Composable
private fun SnapshotFollower(c: VmConfig) {
  val now = AfterOff.what
  val before = remember { now }
  if (now != null && now != before) LaunchedEffect(Unit) {
    val at = Route.Snapshots(c.id)
    if (AppState.top == Route.Screen(c.id)) if (AppState.stack.getOrNull(AppState.stack.lastIndex - 1) == at) AppState.back() else AppState.replaceTop(at)
  }
}
