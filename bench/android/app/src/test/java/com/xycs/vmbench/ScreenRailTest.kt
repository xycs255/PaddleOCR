package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 画面里：把手拖着收起、按键条、工具面板每一格、重启关机的小面板。图在 app/build/ui-shots/rail-*.png */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h780dp-xhdpi")
class ScreenRailTest {
  @get:org.junit.Rule val vmDone = VmDone()
  @get:org.junit.Rule val closeScreens = CloseScreens()
  @org.junit.Before fun compose() {
    org.robolectric.shadows.ShadowChoreographer.setPaused(true)
    org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    freshCompose()
  }

  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView
  private val pages get() = PageMoves.forTest!!

  private fun open(scale: Float = 0f, vararg r: Route) {
    Settings.Global.putFloat(RuntimeEnvironment.getApplication().contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
    StoreFixture.fresh()
    VmGfx.setForTest(0, null)
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    c = store.create("主力机").apply { lastRun = System.currentTimeMillis() - 3_600_000; save() }
    set("vm", object : Process() {
      override fun getOutputStream() = null
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    engine.current = c
    engine.stage = VmEngine.DONE
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.level = VmEngine.OK
    val s = engine.screenSize(c)
    val b = Bitmap.createBitmap(s[0] / 2, s[1] / 2, Bitmap.Config.ARGB_8888)
    Canvas(b).run {
      drawColor(0xFF1B5560.toInt())
      drawCircle(b.width / 2f, b.height / 3f, b.width / 4f, android.graphics.Paint().apply { color = 0xFFF5CE92.toInt() })
    }
    PhoneStill.put(stillKey(c), b.asImageBitmap())
    if (r.isNotEmpty()) go(*r)
  }

  private fun go(vararg r: Route) {
    AppState.reset(*r)
    AppState.refresh()
    step(800)
    lay()
    step(100)
  }

  private fun screen() = arrayOf<Route>(Route.Screen(c.id))

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  @org.junit.After fun close() {
    AppState.dialog = null
    AppState.sheet = null
    AppState.autoEnterOnce = null
    ScreenRec.state = VmRecorder.IDLE
    set("vm", null)
    set("shuttingDown", false)
    engine.current = null
    engine.level = 0
    VmGfx.setForTest(null, null)
    AppState.reset()
  }

  private fun step(ms: Int) {
    var left = ms
    while (left > 0) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      val d = minOf(16, left)
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(d.toLong()))
      left -= d
    }
  }

  private fun lay() {
    val m = a.resources.configuration
    val w = m.screenWidthDp * 2
    val h = m.screenHeightDp * 2
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
  }

  private fun shot(name: String) {
    // 画两遍：面板要先画一次才知道自己多高
    for (i in 0..1) {
      if (root.isLayoutRequested || root.width != a.resources.configuration.screenWidthDp * 2) lay()
      val b = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
      root.draw(Canvas(b))
      if (i == 0) step(48) else {
        File("build/ui-shots").mkdirs()
        FileOutputStream(File("build/ui-shots", "rail-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
  }

  private fun nodes(): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.rootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out
  }

  private fun words(n: SemanticsNode) = (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())
  private fun all() = nodes().flatMap(::words)

  private fun has(vararg s: String) = s.forEach { x -> assertTrue("没有「$x」：${all()}", all().any { x in it }) }
  private fun not(vararg s: String) = s.forEach { x -> assertFalse("不该有「$x」：${all()}", all().any { x in it }) }

  private fun notExact(s: String) = assertFalse("不该有「$s」：${all()}", s in all())

  /** 点一下：名字完全一样的，包括选项、开关 */
  private fun tap(s: String) {
    val n = nodes().firstOrNull { it.config.contains(SemanticsActions.OnClick) && s in words(it) }
    assertNotNull("点不到「$s」：${all()}", n)
    n!!.config[SemanticsActions.OnClick].action!!()
    step(260)
    lay()
    step(60)
  }

  private fun surfaces(v: View = root): Int = (if (v is VmScreen) 1 else 0) + if (v is android.view.ViewGroup) (0 until v.childCount).sumOf { surfaces(v.getChildAt(it)) } else 0

  /** 把手的中间（像素） */
  private fun handle(): Pair<Float, Float> = nodes().first { "展开按键条" in words(it) }.boundsInWindow.center.let { it.x to it.y }

  private var t0 = 0L
  private fun touch(act: Int, x: Float, y: Float) {
    if (act == MotionEvent.ACTION_DOWN) t0 = android.os.SystemClock.uptimeMillis()
    val e = MotionEvent.obtain(t0, android.os.SystemClock.uptimeMillis(), act, x, y, 0)
    root.dispatchTouchEvent(e)
    e.recycle()
    step(16)
  }

  /** 按住把手往左拖 dx 像素，每 16 毫秒走 speed；不松手 */
  private fun pull(dx: Float, speed: Float = 8f): Pair<Float, Float> {
    val (x, y) = handle()
    touch(MotionEvent.ACTION_DOWN, x, y)
    var d = 0f
    while (d < dx) {
      d = minOf(dx, d + speed)
      touch(MotionEvent.ACTION_MOVE, x - d, y)
    }
    return x - d to y
  }

  // ---- 把手 ----

  @Test fun pullingTheHandleShrinksThePicture() {
    open(1f)
    go(*screen())
    var toVm = 0
    liveScreen!!.get()!!.setOnTouchListener { _, _ -> toVm++; true }
    assertEquals(1, surfaces())
    // 不够三成：弹回来
    var at = pull(100f)
    step(120)
    val k = pages.peek
    assertNotNull(k)
    assertTrue("静态图该取好了", k!!.on && k.img != null)
    assertTrue("${k.p}", k.p in 0.1f..0.3f)
    assertEquals("真画面还挂着，只有一个", 1, surfaces())
    shot("pull-1")
    touch(MotionEvent.ACTION_UP, at.first, at.second)
    step(80)
    assertTrue("该在弹回去", pages.peek != null && k.p < 0.3f)
    step(300)
    assertNull(pages.peek)
    assertEquals(Route.Screen(c.id), AppState.top)
    has("展开按键条")
    not("灵卓")
    // 拖过三成：收起，从现在的大小接着缩
    at = pull(260f)
    step(48)
    val p = pages.peek!!.p
    assertTrue("$p", p > 0.4f)
    shot("pull-2")
    // 图的外面露出来的是下面那页，不是真画面：右下角是浅色页面底色压暗，中间是静态图
    val b = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    val out = b.getPixel(root.width - 6, root.height - 200)
    assertTrue(Integer.toHexString(out), listOf(16, 8, 0).all { (out shr it and 0xFF) > 70 })
    touch(MotionEvent.ACTION_UP, at.first, at.second)
    assertEquals(Route.Home, AppState.top)
    val m = pages.move!!
    assertEquals(MoveKind.Zoom, m.kind)
    assertTrue("该从手指停的地方接着缩：${m.at.value}，手指 $p", m.at.value <= 1f - p + 0.01f && m.at.value > 0f)
    assertEquals("收起以后真画面就拿掉", 0, surfaces())
    step(500)
    assertNull(pages.move)
    has("打开")
    assertEquals("拖把手的触摸不能传给虚拟手机", 0, toVm)
  }

  /** 一下甩过去也收；往外拖、只碰一下都不收 */
  @Test fun flickAndTap() {
    open(1f)
    go(*screen())
    var at = pull(90f, 30f)
    touch(MotionEvent.ACTION_UP, at.first, at.second)
    step(500)
    assertEquals(Route.Home, AppState.top)
    go(*screen())
    val (x, y) = handle()
    touch(MotionEvent.ACTION_DOWN, x, y)
    for (i in 1..8) touch(MotionEvent.ACTION_MOVE, x + i * 6f, y)
    touch(MotionEvent.ACTION_UP, x + 48, y)
    step(500)
    assertEquals(Route.Screen(c.id), AppState.top)
    assertNull(pages.peek)
    // 系统把手势拿走了（取消）：拖得再远也不收
    at = pull(300f)
    touch(MotionEvent.ACTION_CANCEL, at.first, at.second)
    step(500)
    assertEquals(Route.Screen(c.id), AppState.top)
    assertNull(pages.peek)
    // 点一下是展开
    touch(MotionEvent.ACTION_DOWN, x, y)
    touch(MotionEvent.ACTION_UP, x, y)
    step(300)
    has("最近任务", "退出全屏")
  }

  /** 防截屏的那台：没有图，不缩，画面渐渐黑下去 */
  @Test fun lockedGoesDark() {
    open(1f)
    go(*screen())
    c.noCapture = true
    AppState.refresh()
    val at = pull(120f)
    step(48)
    val k = pages.peek!!
    assertTrue(k.on)
    assertNull(k.img)
    assertTrue("${k.at}", k.at in 0.3f..1f)
    shot("pull-locked")
    pull0(at, 260f)
    touch(MotionEvent.ACTION_UP, at.first - 260f, at.second)
    assertEquals(MoveKind.Black, pages.move!!.kind)
    step(400)
    assertEquals(Route.Home, AppState.top)
    c.noCapture = false
  }

  private fun pull0(from: Pair<Float, Float>, dx: Float) {
    var d = 0f
    while (d < dx) {
      d += 10f
      touch(MotionEvent.ACTION_MOVE, from.first - d, from.second)
    }
  }

  /** 关了动画：不跟手，拖够了松手直接收 */
  @Test fun reducedMotion() {
    open(0f)
    go(*screen())
    var at = pull(100f)
    step(120)  // 停一下再松手，不是甩
    assertNull(pages.peek)
    touch(MotionEvent.ACTION_UP, at.first, at.second)
    assertEquals(Route.Screen(c.id), AppState.top)
    at = pull(260f)
    assertNull(pages.peek)
    touch(MotionEvent.ACTION_UP, at.first, at.second)
    assertEquals(Route.Home, AppState.top)
    step(32)
    assertNull(pages.move)
  }

  /** 正在拖的时候虚拟机关了 */
  @Test fun vmStopsWhilePulling() {
    open(1f)
    go(*screen())
    val at = pull(150f)
    set("vm", null)
    AppState.refresh()
    step(600)
    assertEquals(Route.Home, AppState.top)
    touch(MotionEvent.ACTION_UP, at.first, at.second)
    step(300)
    assertNull(pages.peek)
    assertNull(pages.move)
    has("主力机")
  }

  // ---- 提示、按键条 ----

  @Test fun hintShowsOnce() {
    open(0f)
    go(*screen())
    has("按键条", "点按展开，向内拖动退出全屏")
    tap("知道了")
    notExact("按键条")
    go(Route.Detail(c.id))
    go(*screen())
    notExact("按键条")
    // 没点「知道了」、直接用了把手，也算看过
    store.prefs().edit().remove(RAIL_HINT_PREF).apply()
    go(Route.Home)
    go(*screen())
    has("点按展开，向内拖动退出全屏")
    tap("展开按键条")
    tap("退出全屏")
    assertEquals(Route.Home, AppState.top)
    go(*screen())
    notExact("按键条")
  }

  @Test fun railSlidesInAndRemembersTheTool() {
    open(1f)
    go(*screen())
    nodes().first { "展开按键条" in words(it) }.config[SemanticsActions.OnClick].action!!()
    step(48)
    shot("rail-in")
    step(300)
    has("退出全屏", "返回", "主屏幕", "最近任务", "工具")
    not("截图", "录屏")  // 还没用过哪个工具，就不放
    tap("主屏幕")
    has("最近任务")  // 按了键不收
    tap("工具")
    shot("tmp")
    tap("截图")
    not("最近任务")
    has("展开按键条")
    // 用过输入文字，下次按键条上就是它
    tools()
    tap("输入文字")
    assertEquals("输入文字", AppState.dialog!!.title)
    AppState.dialog = null
    tap("展开按键条")
    has("输入文字")
    not("截图")
    tap("输入文字")
    assertEquals("输入文字", AppState.dialog!!.title)
    AppState.dialog = null
    // 正在录屏：上次用的是录屏时，那一格变成「停止录屏」
    tools()
    tap("录屏")
    ScreenRec.state = VmRecorder.RECORDING
    tap("展开按键条")
    has("停止录屏", "正在录屏，仅录制画面")
    // 同时在发文件：上面多一条，写着第几个、多少了
    val now = Transfers::class.java.getDeclaredField("now").apply { isAccessible = true }
    now.set(Transfers, Transfers.Now(1, TransferLog.SEND, "旅行照片.zip", 0, 2, "正在拷贝"))
    engine.jobAll = 200
    engine.jobDone = 80
    AppState.refresh()
    step(100)
    has("正在发送 旅行照片.zip 1/2 40%")
    shot("rail-recording")
    now.set(Transfers, null)
    engine.jobAll = 0
    engine.jobDone = 0
    AppState.refresh()
    step(100)
    not("正在发送")
  }

  // ---- 工具 ----

  private fun tools() {
    if (AppState.top != Route.Screen(c.id)) go(Route.Detail(c.id), *screen())
    tap("展开按键条")
    tap("工具")
    shot("tmp")  // 画一次才排
    File("build/ui-shots/rail-tmp.png").delete()
    has("输入文字")
  }

  private fun toast() = ShadowToast.getTextOfLatestToast() ?: ""

  @Test fun everyToolDoesItsThing() {
    open(0f, Route.Detail("x"))
    go(Route.Detail(c.id), *screen())
    for ((what, to) in listOf("虚拟机设置" to Route.VmSettings(c.id), "自检" to Route.SelfCheck(c.id), "取回文件" to Route.GuestFiles(c.id))) {
      tools()
      tap(what)
      assertEquals(to, AppState.top)
      AppState.back()
      step(300)
      assertEquals("返回还在画面", Route.Screen(c.id), AppState.top)
      not("输入文字")  // 面板已经收了
    }
    tools()
    tap("小窗")
    step(400)
    assertTrue(toast(), toast().contains("小窗") || toast().contains("画中画") || toast().contains("画面"))
    tools()
    tap("截图")
    assertTrue(toast(), toast().contains("画面"))
    tools()
    tap("录屏")
    assertTrue(toast(), toast().contains("录"))
    // 正在关机：发文件、装应用说原因
    set("stopping", true)
    for (w in listOf("发送文件", "安装应用")) {
      ShadowToast.reset()
      tools()
      tap(w)
      assertEquals("虚拟机正在关机", toast())
    }
    set("stopping", false)
    // 老的渲染器：只转手机
    tools()
    tap("横屏")
    assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, a.requestedOrientation)
    // 按键按了面板不收
    tools()
    for (k in listOf("电源键", "音量 −", "音量 +")) {
      tap(k)
      has("输入文字")
    }
    tap("关闭工具")
    not("输入文字")
  }

  /** 刷新率、剪贴板当场就变，不用出去再进来 */
  @Test fun switchesChangeAtOnce() {
    open(0f)
    RefreshShadow.modes(60f, 90f, 120f)
    val f = VmEngine::class.java.getDeclaredField("refreshVm").apply { isAccessible = true }
    f.set(engine, c.id)
    engine.refresh.boot(c.id, 0, intArrayOf(60, 90, 120), RefreshRate.LIVE, 60)
    go(*screen())
    tools()
    fun on() = nodes().first { it.config.getOrNull(SemanticsProperties.Selected) == true }.let(::words)
    assertTrue(on().toString(), "自动" in on())
    tap("90")
    assertEquals(90, VmConfig.load(c.dir).refresh)
    assertTrue(on().toString(), "90" in on())
    tap("自动")
    assertTrue(on().toString(), "自动" in on())
    fun clip() = nodes().first { n -> n.config.contains(SemanticsProperties.ToggleableState) && words(n).any { "剪贴板" in it } }
    assertEquals(ToggleableState.Off, clip().config[SemanticsProperties.ToggleableState])
    clip().config[SemanticsActions.OnClick].action!!()
    step(200)
    assertEquals(ToggleableState.On, clip().config[SemanticsProperties.ToggleableState])
    assertTrue(VmConfig.load(c.dir).clipSync)
    clip().config[SemanticsActions.OnClick].action!!()
    step(200)
    assertEquals(ToggleableState.Off, clip().config[SemanticsProperties.ToggleableState])
    f.set(engine, null)
  }

  // ---- 重启、关机、快照 ----

  @Test fun powerFromTheScreen() {
    open(0f)
    go(*screen())
    tools()
    tap("重启、关机")
    has("主力机", "未保存的内容将丢失", "重启", "关机")
    assertNull("面板上写了，不再问", AppState.dialog)
    tap("关机")
    assertNull(AppState.dialog)
    assertEquals("先收起画面", Route.Home, AppState.top)
    assertTrue(engine.shuttingDown)
    AppState.refresh()
    step(200)
    has("正在关机", "强制停止")
    // 再点就是强制停止，要问
    tap("强制停止")
    assertEquals("强制停止？", AppState.dialog!!.title)
    AppState.dialog = null
    // 画面里也是
    go(*screen())
    tools()
    tap("强制停止")
    assertEquals("强制停止？", AppState.dialog!!.title)
  }

  /** 重启：到这台的页面看进度，开好了自己回画面 */
  @Test fun restartFromTheScreen() {
    open(0f)
    go(*screen())
    tools()
    tap("重启、关机")
    step(200)
    tap("重启")
    assertNull(AppState.dialog)
    assertEquals(Route.Detail(c.id), AppState.top)
    assertEquals(true, AppState.autoEnterOnce)
    a.onBooted(c)
    assertEquals(Route.Screen(c.id), AppState.top)
    // 从滑动测试进来的：关机后不回滑动测试
    go(Route.Developer, Route.SlideTest, *screen())
    tools()
    tap("重启、关机")
    tap("关机")
    assertEquals(Route.Detail(c.id), AppState.top)
  }

  /** 改过图形设置：写明 App 会重开；有活在做就只能普通重启，也写明 */
  @Test fun powerTellsAboutReopening() {
    open(0f, Route.Home)
    openPower(c)
    step(200)
    shot("power-home")
    AppState.sheet = null
    step(100)
    VmGfx::class.java.getDeclaredField("startedWidth").apply { isAccessible = true }.setInt(null, 111)
    try {
      assertTrue(restartNeedsReopen(c))
      openPower(c)
      step(200)
      has("应用将重新打开", "关机并重开", "关机")
      shot("power-reopen")
      engine.importingSys = true
      AppState.refresh()
      step(200)
      has("图形设置暂不生效：正在导入系统", "重启")
      not("关机并重开")
      engine.importingSys = false
      // 面板开着的时候自己关了机
      set("shuttingDown", true)
      AppState.refresh()
      step(200)
      has("强制停止")
      set("shuttingDown", false)
      set("vm", null)
      AppState.refresh()
      step(200)
      has("已关机")
    } finally {
      engine.importingSys = false
      VmGfx::class.java.getDeclaredField("startedWidth").apply { isAccessible = true }.setInt(null, 0)
    }
  }

  /** 首页的圆按钮：开着弹面板，开机中还是问「停止开机？」 */
  @Test fun powerFromHome() {
    open(0f, Route.Home)
    tap("电源")
    has("未保存的内容将丢失")
    tap("重启")
    assertEquals("不在画面里就留在原地", Route.Home, AppState.top)
    assertNull(AppState.autoEnterOnce)
    engine.stage = 3
    AppState.refresh()
    step(200)
    tap("停止开机")
    assertEquals("停止开机？", AppState.dialog!!.title)
  }

  /** 拍快照：先问，点了就到快照那页等着，关好了接着拍 */
  @Test fun snapshotFromTools() {
    open(0f)
    StoreFixture.img(c.userdata(), 2, false)
    go(Route.Detail(c.id), *screen())
    tools()
    tap("快照")
    assertEquals("关机并创建快照", AppState.dialog!!.title)
    val yes = AppState.dialog!!.onConfirm
    AppState.dialog = null
    yes("试一下")
    step(300)
    assertEquals(listOf(Route.Home, Route.Detail(c.id), Route.Snapshots(c.id)), AppState.stack.toList())
    assertTrue(engine.shuttingDown)
    set("vm", null)
    set("shuttingDown", false)
    AppState.refresh()
    for (i in 0 until 200) {
      step(100)
      Thread.sleep(5)
      if (AfterOff.what == null && SnapshotStore.list(c).isNotEmpty() && engine.job == null) break
    }
    assertEquals("试一下", SnapshotStore.list(c).single().name)
  }

  // ---- 样子 ----

  private fun look(tag: String) {
    open(0f)
    RefreshShadow.modes(60f, 90f, 120f)
    val f = VmEngine::class.java.getDeclaredField("refreshVm").apply { isAccessible = true }
    f.set(engine, c.id)
    engine.refresh.boot(c.id, 0, intArrayOf(60, 90, 120), RefreshRate.LIVE, 120)
    go(*screen())
    shot("$tag-hint")
    tap("展开按键条")
    shot("$tag-rail")
    tap("工具")
    shot("$tag-tools")
    has("快照", "刷新率", "共享剪贴板", "电源键", "取回文件", "安装应用")
    Readings.setForTest(Reading(LocRead.Coarse))
    step(100)
    shot("$tag-tools-reading")
    Readings.setForTest(Reading())
    tap("关闭工具")
    tools()
    tap("重启、关机")
    shot("$tag-power")
    AppState.sheet = null
    f.set(engine, null)
    // 只有 60 Hz 的系统
    engine.refresh.boot(c.id, 0, intArrayOf(60), RefreshRate.GUEST, 60)
    f.set(engine, c.id)
    step(200)
    tools()
    has("此系统仅支持 60 Hz")
    shot("$tag-tools-60")
    f.set(engine, null)
  }

  @Test fun light() = look("light")

  @Test @Config(qualifiers = "+night") fun dark() = look("dark")

  @Test @Config(fontScale = 1.6f) fun big() = look("big")

  @Test @Config(qualifiers = "+w780dp-h360dp-land-xhdpi") fun landscape() = look("land")
}
