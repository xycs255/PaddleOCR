package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 动效底子：换页、返回手势、手机图长过去、弹窗、面板、滑出条、跳过去闪一下。开着动画、自己推时钟；图在 app/build/ui-shots/motion-*.png */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h780dp-xhdpi")
class MotionTest {
  @get:org.junit.Rule val vmDone = VmDone()
  @get:org.junit.Rule val closeScreens = CloseScreens()
  @org.junit.Before fun compose() {
    // 不停下来的话，一有动画它就自己把时钟往前拨，一步就放完了
    org.robolectric.shadows.ShadowChoreographer.setPaused(true)
    org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    freshCompose()
  }

  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView
  private val pages get() = PageMoves.forTest!!

  private fun open(scale: Float = 1f) {
    Settings.Global.putFloat(RuntimeEnvironment.getApplication().contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    c = store.create("主力机").apply { lastRun = System.currentTimeMillis() - 3_600_000; save() }
    store.create("测试机")
    AppState.reset()
    AppState.refresh()
    AppState.sheet = null
    step(1200)
  }

  @org.junit.After fun close() {
    AppState.dialog = null
    AppState.sheet = null
    AppState.jumpTo = null
    VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(engine, null)
    engine.current = null
    engine.level = 0
    VmGfx.setForTest(null, null)
    AppState.reset()
  }

  /** 时钟往前走这么多毫秒，一帧一帧画 */
  private fun step(ms: Int) {
    var left = ms
    while (left > 0) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      val d = minOf(16, left)
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(d.toLong()))
      left -= d
    }
  }

  /** delay 走的是真的时钟（Compose 的调度器没有自己的计时），这种要真等 */
  private fun real(ms: Int) {
    for (i in 0 until ms / 50) {
      Thread.sleep(50)
      step(16)
    }
  }

  private fun shot(name: String): Bitmap {
    val m = a.resources.configuration
    val w = m.screenWidthDp * 2
    val h = m.screenHeightDp * 2
    if (root.width != w || root.height != h) {
      root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, w, h)
    }
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "motion-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return b
  }

  private fun nodes(merged: Boolean = false): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.run { if (merged) rootSemanticsNode else unmergedRootSemanticsNode })
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out
  }

  /** 读屏读得到的字 */
  private fun words() = nodes(true).flatMap { n ->
    (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())
  }.joinToString("\n")

  private fun surfaces(v: View = root): Int = (if (v is VmScreen) 1 else 0) + if (v is android.view.ViewGroup) (0 until v.childCount).sumOf { surfaces(v.getChildAt(it)) } else 0

  private fun run(stage: Int = VmEngine.DONE) {
    VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(engine, object : Process() {
      override fun getOutputStream() = null
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    engine.current = c
    engine.stage = stage
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.level = VmEngine.OK
    val r = engine.screenSize(c)
    val b = Bitmap.createBitmap(r[0] / 2, r[1] / 2, Bitmap.Config.ARGB_8888)
    Canvas(b).run {
      drawColor(0xFF1B5560.toInt())
      drawCircle(b.width / 2f, b.height / 3f, b.width / 4f, android.graphics.Paint().apply { color = 0xFFFFFFFF.toInt() })
    }
    PhoneStill.put(stillKey(c), b.asImageBitmap())
    AppState.refresh()
  }

  // ---- 换页 ----

  @Test fun pushAndPop() {
    open()
    step(64)
    AppState.go(Route.Privacy(c.id))
    step(100)
    val m = pages.move
    assertNotNull("该在动", m)
    assertEquals(MoveKind.Push, m!!.kind)
    assertEquals(2, pages.shown(m.front).size)
    assertTrue("${m.at.value}", m.at.value > 0f && m.at.value < 1f)
    shot("push")
    step(400)
    assertNull(pages.move)
    assertTrue(words().contains("隐私权限"))
    shot("push-end")
    AppState.back()
    step(64)
    assertEquals(MoveKind.Push, pages.move!!.kind)
    assertFalse(pages.move!!.forward)
    assertFalse("离开的那页读屏还读得到", words().contains("它能看到什么"))
    shot("pop")
    step(400)
    assertNull(pages.move)
  }

  /** 关了动画：同一帧就换，任何时候都只有一页 */
  @Test fun reducedMotionJumps() {
    open(0f)
    for (r in listOf(Route.Privacy(c.id), Route.Detail(c.id), Route.Developer)) {
      AppState.go(r)
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      step(16)
      assertNull(pages.move)
    }
    AppState.back()
    step(16)
    assertNull(pages.move)
    AppState.alert("一", "二")
    step(32)
    assertTrue(ShadowDialog.getLatestDialog().isShowing)
    AppState.dialog = null
    step(32)
    assertFalse("关了动画，弹窗该马上没", ShadowDialog.getLatestDialog().isShowing)
    AppState.sheet = SheetSpec("面板") { Txt("里面", Ty.Row) }
    step(32)
    assertTrue(words().contains("里面"))
    AppState.sheet = null
    step(32)
    assertFalse(words().contains("里面"))
  }

  /** 退回来，滚到哪还在哪；内容在后台读的也一样 */
  @Test fun scrollStaysAfterComingBack() {
    open(0f)
    AppState.reset(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Graphics))
    step(200)
    nodes().first { it.config.contains(SemanticsActions.ScrollBy) }.config[SemanticsActions.ScrollBy].action!!(0f, 600f)
    step(500)
    fun at() = nodes().first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }.config[SemanticsProperties.VerticalScrollAxisRange].value()
    val was = at()
    assertTrue("没滚动", was > 0f)
    AppState.go(Route.DevGroup(DevPart.Boot))
    step(300)
    assertTrue(at() == 0f)
    AppState.back()
    step(300)
    assertEquals(was, at(), 1f)
    // 切底栏再回来也在
    AppState.reset(Route.AppSettings)
    step(300)
    nodes().first { it.config.contains(SemanticsActions.ScrollBy) }.config[SemanticsActions.ScrollBy].action!!(0f, 400f)
    step(500)
    val set = at()
    assertTrue(set > 0f)
    AppState.selectTab(Route.Library)
    step(300)
    AppState.selectTab(Route.AppSettings)
    step(300)
    assertEquals(set, at(), 1f)
  }

  /** 还没走完就又点：不乱，最后停在对的那页 */
  @Test fun interruptions() {
    open()
    AppState.go(Route.Privacy(c.id))
    step(60)
    val v = pages.move!!.at.value
    AppState.back()
    step(16)
    val back = pages.move!!
    val w = back.at.value
    assertTrue("该从现在的地方退回去", !back.forward && back.front.route == Route.Privacy(c.id) && w >= v)
    step(48)
    assertTrue(back.at.value < w)
    AppState.go(Route.Developer)
    step(40)
    AppState.go(Route.DevGroup(DevPart.Boot))
    step(40)
    AppState.selectTab(Route.Library)
    step(40)
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    step(600)
    assertNull(pages.move)
    assertEquals(Route.VmSettings(c.id), pages.sync(AppState.stack.toList(), false).route)
    assertTrue(words().contains("设置"))
  }

  /** 还在取静态图（旧的那页原样放着）就反悔：直接留在原来那页，不再动一次 */
  @Test fun regretWhileHolding() {
    open()
    run()
    AppState.go(Route.Screen(c.id))
    step(16)
    pages.move!!.hold = true
    AppState.back()
    step(16)
    assertNull(pages.move)
    assertEquals(0, surfaces())
    step(600)
    assertEquals(Route.Home, AppState.top)
    assertTrue(words().contains("打开"))
  }

  /** 画面 → 工具 → 设置 → Root →「打开管理器」：退回原来那层画面，不越叠越多 */
  @Test fun theStackDoesNotGrow() {
    open()
    run()
    val s = Route.Screen(c.id)
    AppState.reset(Route.Detail(c.id), s)
    repeat(3) {
      AppState.go(Route.VmSettings(c.id))
      AppState.go(Route.Ksu(c.id))
      step(600)
      AppState.goBackTo(s)
      step(600)
      assertEquals(listOf(Route.Home, Route.Detail(c.id), s), AppState.stack.toList())
      assertEquals(1, surfaces())
    }
    AppState.reset(Route.Ksu(c.id))
    AppState.goBackTo(s)
    assertEquals(listOf(Route.Home, Route.Ksu(c.id), s), AppState.stack.toList())
  }

  /** 正在动的时候这台被删了 */
  @Test fun deletedOnTheWay() {
    open()
    AppState.go(Route.Detail(c.id))
    step(400)
    store.delete(c)
    AppState.reset()
    step(600)
    assertEquals(listOf<Route>(Route.Home), AppState.stack.toList())
    assertNull(pages.move)
  }

  // ---- 手机图长过去、放大进画面 ----

  @Test fun phoneFlies() {
    open()
    run()
    step(100)
    AppState.go(Route.Detail(c.id))
    step(48)
    assertEquals(MoveKind.Shared, pages.move!!.kind)
    step(48)
    shot("shared-1")
    step(100)
    shot("shared-2")
    step(500)
    assertNull(pages.move)
    assertEquals(1, surfaces())
    AppState.back()
    step(150)
    assertEquals(0, surfaces())
    shot("shared-back")
    step(600)
    assertNull(pages.move)
    assertTrue(pages.sync(AppState.stack.toList(), false).phones.values.none { it.flying })
    // 从小卡片进去
    val b = store.list().first { it.id != c.id }
    AppState.go(Route.Detail(b.id))
    step(110)
    assertEquals(MoveKind.Shared, pages.move!!.kind)
    shot("shared-card")
    step(600)
  }

  @Test fun zoomIntoTheScreen() {
    open()
    run()
    step(100)
    AppState.go(Route.Screen(c.id))
    step(48)
    assertEquals(MoveKind.Zoom, pages.move!!.kind)
    assertEquals("动的时候不挂真画面", 0, surfaces())
    step(32)
    shot("zoom-in")
    step(400)
    assertNull(pages.move)
    assertEquals(1, surfaces())
    AppState.back()
    for (i in 0 until 40) {
      step(16)
      assertTrue("同时有两个真画面", surfaces() <= 1)
      if (i == 12) shot("zoom-out")
    }
    assertNull(pages.move)
    assertEquals(0, surfaces())
    // 详情 ↔ 画面：两边都放真画面，任何时候最多一个
    AppState.go(Route.Detail(c.id))
    step(600)
    AppState.go(Route.Screen(c.id))
    for (i in 0 until 50) { step(16); assertTrue(surfaces() <= 1) }
    AppState.back()
    for (i in 0 until 50) { step(16); assertTrue(surfaces() <= 1) }
    assertEquals(1, surfaces())
    // 防截屏的那台：不用静态图，黑着淡
    c.noCapture = true
    AppState.refresh()
    AppState.go(Route.Screen(c.id))
    step(48)
    assertEquals(MoveKind.Black, pages.move!!.kind)
    assertNull(LastFrame.of(c))
    step(600)
    c.noCapture = false
  }

  /** 停在这台的页面上开机、开好：换了样子，内容照样在 */
  @Test fun bootingInPlace() {
    for (scale in listOf(0f, 1f)) {
      open(scale)
      AppState.go(Route.Detail(c.id))
      step(600)
      run(3)
      step(600)
      assertTrue(words(), words().contains("开机中") && words().contains("主力机"))
      run()
      step(600)
      assertTrue(words(), words().contains("进入手机"))
      close()
    }
  }

  // ---- 返回手势 ----

  private fun touch(p: Float, edge: Int = BackEventCompat.EDGE_LEFT) = BackEventCompat(0f, 400f, p, edge)

  @Test fun backGesture() {
    open()
    AppState.go(Route.Developer)
    step(600)
    val d = a.onBackPressedDispatcher
    d.dispatchOnBackStarted(touch(0f))
    step(32)
    d.dispatchOnBackProgressed(touch(0.6f))
    step(32)
    val k = pages.peek
    assertNotNull("跟着手露出下面那页", k)
    assertEquals(0.6f, k!!.p, 0.01f)
    assertEquals(Route.Home, k.back.route)
    assertEquals(Route.Developer, AppState.top)
    shot("gesture")
    // 反悔：弹回来
    d.dispatchOnBackCancelled()
    step(400)
    assertNull(pages.peek)
    assertEquals(Route.Developer, AppState.top)
    // 松手：推出去
    d.dispatchOnBackStarted(touch(0f))
    step(16)
    d.dispatchOnBackProgressed(touch(0.8f))
    step(16)
    d.onBackPressed()
    step(60)
    assertEquals(Route.Home, AppState.top)
    assertEquals(MoveKind.Slide, pages.move!!.kind)
    shot("gesture-go")
    step(400)
    assertNull(pages.move)
    assertNull(pages.peek)
    // 不滑、直接按返回键
    AppState.go(Route.Developer)
    step(600)
    d.onBackPressed()
    step(600)
    assertEquals(listOf<Route>(Route.Home), AppState.stack.toList())
  }

  /** 从画面页上叠着的设置里滑返回：露出来的是黑底和静态图，真画面停下来才挂；反悔时画面页一直没进来过 */
  @Test fun backGestureOverTheScreen() {
    open()
    run()
    AppState.go(Route.Screen(c.id))
    step(600)
    assertEquals(1, surfaces())
    AppState.go(Route.VmSettings(c.id))
    step(600)
    assertEquals(0, surfaces())
    val bars = androidx.core.view.WindowCompat.getInsetsController(a.window, root)
    val was = bars.systemBarsBehavior
    val d = a.onBackPressedDispatcher
    fun calm(ms: Int) {
      for (i in 0 until ms / 16) {
        step(16)
        if (pages.move == null && pages.peek == null) return
        assertEquals("真画面进来了", 0, surfaces())
        assertEquals("系统栏动了", was, bars.systemBarsBehavior)
      }
    }
    for (go in listOf(false, true)) {
      d.dispatchOnBackStarted(touch(0f))
      calm(32)
      d.dispatchOnBackProgressed(touch(0.9f))
      calm(64)
      assertNotNull(pages.peek)
      // 左上角露出来的那条：黑底，不是浅灰的页面底色
      shot("gesture-screen").let { assertTrue(Integer.toHexString(it.getPixel(4, 4)), it.getPixel(4, 4) and 0xffffff < 0x303030 || it.getPixel(4, 4) == 0xFF1B5560.toInt()) }
      if (!go) {
        d.dispatchOnBackCancelled()
        calm(600)
        assertNull(pages.peek)
        assertEquals(Route.VmSettings(c.id), AppState.top)
        assertEquals(0, surfaces())
      } else {
        d.onBackPressed()
        calm(100)
        assertEquals(MoveKind.Slide, pages.move!!.kind)
        shot("gesture-screen-go").let {
          assertEquals("中间是静态图", 0xFF1B5560.toInt(), it.getPixel(40, 1200))
        }
        calm(600)
        step(32)
      }
    }
    assertEquals(Route.Screen(c.id), AppState.top)
    assertNull(pages.move)
    assertEquals(1, surfaces())
  }

  /** 取一帧慢了：最多等 80 毫秒就走，不占着界面线程；来晚的那张留着给后面用，横着的不给手机图 */
  @Test fun aSlowFrameDoesNotHoldTheUi() {
    open()
    run()
    val r = engine.screenSize(c)
    fun pic(w: Int, h: Int) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFCC3311.toInt()) }
    val before = PhoneStill.of(stillKey(c))
    var where: Thread? = null
    val t0 = System.nanoTime()
    kotlinx.coroutines.runBlocking {
      LastFrame.take(c) { back ->
        where = Thread.currentThread()
        Thread.sleep(700)
        back(pic(r[0] / 2, r[1] / 2))
      }
    }
    assertTrue("等太久了", (System.nanoTime() - t0) / 1_000_000 < 500)
    assertTrue(before === PhoneStill.of(stillKey(c)))
    Thread.sleep(900)
    step(16)
    assertTrue(where != null && where !== Thread.currentThread())
    val late = PhoneStill.of(stillKey(c))
    assertTrue("来晚的也要留着", late != null && late !== before && LastFrame.of(c) === late)
    // 横着的一帧
    fun soon(b: Bitmap) {
      kotlinx.coroutines.runBlocking { LastFrame.take(c) { it(b) } }
      Thread.sleep(100)
      step(16)
    }
    soon(pic(r[1] / 2, r[0] / 2))
    assertTrue(PhoneStill.of(stillKey(c)) === late)
    // 等的时候关了机：不要了
    kotlinx.coroutines.runBlocking { LastFrame.take(c) { back -> Thread.sleep(200); back(pic(r[0] / 2, r[1] / 2)) } }
    VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(engine, null)
    AppState.refresh()
    Thread.sleep(300)
    step(16)
    assertNull(LastFrame.of(c))
  }

  /** 首页的小图：换页停下来才去取（真画面那时才让出来）；取不到的过 3 秒再来，不等 20 秒 */
  @Test fun theStillWaitsForTheMove() {
    open()
    run()
    val asked = java.util.Collections.synchronizedList(ArrayList<Boolean>())
    val real = PhoneStill.from
    PhoneStill.from = { _, _, _ -> asked += pages.move != null; null }
    try {
      AppState.go(Route.Screen(c.id))
      step(600)
      asked.clear()
      AppState.back()
      step(48)
      assertNotNull(pages.move)
      real(100)
      assertTrue("还在动就去取了", asked.isEmpty())
      step(600)
      real(200)
      assertEquals(listOf(false), asked.toList())
      real(3300)
      assertTrue("有旧图也该早点再取", asked.size >= 2)
    } finally {
      PhoneStill.from = real
    }
  }

  /** 正在创建页按系统返回：回首页，不回到填过的那张表 */
  @Test fun backFromCreating() {
    open(0f)
    AppState.go(Route.NewSystem)
    AppState.go(Route.Preparing)
    engine.dlError = DownloadRetry.PAUSED
    AppState.sysBack()
    engine.dlError = null
    assertEquals(listOf<Route>(Route.Home), AppState.stack.toList())
  }

  // ---- 弹窗、面板 ----

  @Test fun dialogFades() {
    open()
    var yes = 0
    AppState.confirm("关掉主力机？", "没保存的内容会丢。", "关机", danger = true) { yes++ }
    step(300)
    val w = ShadowDialog.getLatestDialog()
    assertTrue(w.isShowing)
    assertEquals(0.5f, w.window!!.attributes.dimAmount, 0.01f)
    AppState.dialog = null
    step(64)
    assertTrue("该还在淡", w.isShowing)
    assertEquals("压暗只设一次，不一帧一帧改窗口属性", 0.5f, w.window!!.attributes.dimAmount, 0.01f)
    assertTrue("淡的时候不接手指", w.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
    step(300)
    assertFalse(w.isShowing)
    // 淡到一半又弹新的：接着用同一个窗口
    AppState.alert("一", "")
    step(300)
    AppState.dialog = null
    step(48)
    AppState.alert("二", "")
    step(300)
    assertTrue(ShadowDialog.getLatestDialog().isShowing)
    assertEquals(0, ShadowDialog.getLatestDialog().window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    assertEquals(0, yes)
  }

  private fun drag(from: Float, to: Float, ms: Int) {
    val t0 = android.os.SystemClock.uptimeMillis()
    fun send(act: Int, y: Float) {
      val e = android.view.MotionEvent.obtain(t0, android.os.SystemClock.uptimeMillis(), act, 360f, y, 0)
      root.dispatchTouchEvent(e)
      e.recycle()
    }
    send(0, from)
    val n = ms / 16
    for (i in 1..n) {
      step(16)
      send(2, from + (to - from) * i / n)
    }
    step(16)
    send(1, to)
    step(16)
  }

  @Test fun sheetDragsShut() {
    open()
    fun up() {
      AppState.sheet = SheetSpec("选一张快照") { close ->
        ListRow("第一行", chevron = true, onClick = { close() })
        for (i in 2..5) ListRow("第 $i 行")
      }
      step(400)
    }
    up()
    shot("sheet")
    assertTrue(words().contains("第一行"))
    assertFalse("面板开着，下面的页面读屏还读得到", words().contains("新建虚拟机"))
    val top = nodes().first { it.config.getOrNull(SemanticsProperties.PaneTitle) == "选一张快照" }.boundsInWindow.top
    // 拖一点点、慢慢松手：弹回去
    drag(top + 60, top + 120, 600)
    step(400)
    assertNotNull(AppState.sheet)
    // 拖过两成多：关
    drag(top + 60, top + 400, 600)
    assertNull(AppState.sheet)
    assertTrue("该还在往下收", nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "第一行" } == true })
    step(400)
    assertFalse(words().contains("第一行"))
    // 返回键先关面板
    up()
    a.onBackPressedDispatcher.onBackPressed()
    assertNull(AppState.sheet)
    step(400)
    // 换页就收
    up()
    AppState.go(Route.Developer)
    step(600)
    assertNull(AppState.sheet)
  }

  /** 手指按着标题往下拖、还没松，面板被别的原因关了：照样收到底，不卡在屏幕上吃触摸 */
  @Test fun sheetClosedWhileDragged() {
    open()
    fun up(): Float {
      AppState.sheet = SheetSpec("选一张快照") { for (i in 1..5) ListRow("第 $i 行") }
      step(400)
      return nodes().first { it.config.getOrNull(SemanticsProperties.PaneTitle) == "选一张快照" }.boundsInWindow.top
    }
    // 拖着时关掉，松手、接着往回推都不算数
    for (more in listOf(0f, -40f, 60f)) {
      val top = up()
      val t0 = android.os.SystemClock.uptimeMillis()
      fun send(act: Int, y: Float) {
        val e = android.view.MotionEvent.obtain(t0, android.os.SystemClock.uptimeMillis(), act, 360f, y, 0)
        root.dispatchTouchEvent(e)
        e.recycle()
      }
      send(0, top + 60)
      for (i in 1..6) { step(16); send(2, top + 60 + i * 10) }
      AppState.sheet = null
      send(2, top + 122 + more)
      step(32)
      send(2, top + 124 + more)
      send(1, top + 124 + more)
      step(800)
      assertFalse("面板还在", nodes().any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "选一张快照" })
      assertTrue(words().contains("新建虚拟机"))
    }
    // 收到一半又打开：停在全开
    up()
    AppState.sheet = null
    step(48)
    up()
    assertNotNull(AppState.sheet)
    assertTrue(words().contains("第 1 行"))
  }

  // ---- 跳过去闪一下 ----

  @Test fun jumpAndFlash() {
    for (scale in listOf(0f, 1f)) {
      open(scale)
      AppState.jump(Route.Privacy(c.id), "ask/sensors")
      step(900)
      assertEquals(Route.Privacy(c.id), AppState.top)
      // 那一行里等的是真的时钟；最多 1.5 秒，比 2 秒的兜底短，才说明是它自己清的
      val t0 = System.nanoTime()
      while (AppState.jumpTo != null && System.nanoTime() - t0 < 1_500_000_000L) real(50)
      assertNull("闪了就该清掉", AppState.jumpTo)
      step(48)
      // (30, 1300) 在闪的那一块里，(4, 1300) 在它外面。背景是光晕，两处本来就不一样，只和闪完以后比
      val lit = shot("flash-$scale")
      real(2500)
      step(800)
      shot("flash-done-$scale").let {
        assertNotEquals("该有底色，闪完该淡没了", lit.getPixel(30, 1300), it.getPixel(30, 1300))
        assertEquals("外面不动", lit.getPixel(4, 1300), it.getPixel(4, 1300))
      }
      AppState.reset()
      step(600)
    }
    // 没有那一行：不留着
    AppState.jump(Route.Privacy(c.id), "没有/这行")
    real(5600)
    assertNull(AppState.jumpTo)
  }

  // ---- 公共零件的样子 ----

  private var tick by mutableIntStateOf(0)
  private var show by mutableStateOf(true)

  private fun kit(tag: String) {
    open(0f)
    // 我改过的页面在 360 宽下的样子：首页（正在下）、开机中、开着、工具面板、弹窗
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 312L shl 20
    engine.dlTotal = AndroidImage.ZIP_SIZE
    AppState.refresh()
    step(200)
    shot("home-$tag")
    engine.downloading = false
    engine.dlDone = 0
    run(3)
    AppState.go(Route.Detail(c.id))
    step(300)
    shot("booting-$tag")
    run()
    step(300)
    shot("detail-$tag")
    AppState.go(Route.Screen(c.id))
    step(300)
    fun press(what: String) {
      nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(what) == true && it.config.contains(SemanticsActions.OnClick) }.config[SemanticsActions.OnClick].action!!()
      step(200)
    }
    press("展开按键条")
    press("工具")
    shot("tools-$tag")  // 面板要知道有多高才排，电脑上画一次才量
    step(200)
    assertTrue(words(), words().contains("输入文字"))
    shot("tools-$tag")
    press("收起工具，回到画面")
    assertFalse(words().contains("输入文字"))
    AppState.reset()
    step(200)
    show = true
    a.setContent {
      AppTheme(a.resources.configuration.uiMode and 0x30 == 0x20) {
        val jumps = rememberJumpList()
        AppPage(
          header = {
            Column {
              BackHeader("设置", who = "主力机")
              JumpTabs(listOf("屏幕" to "a", "性能" to "b", "系统" to "c", "连接" to "d", "数据" to "e"), jumps)
            }
          },
          jumps = jumps,
          float = { SlideBar(show, "改了 3 处", "重启后生效", "重启" to { tick++ }, "撤销" to { tick += 10 }) },
        ) {
          item("a") {
            Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
              DownloadCard("15", "Android 15 GSI", downloadLine("正在下载", 380L shl 20, 1100L shl 20), 0.34f, null, false, listOf(Act("取消", "取消") {}, Act("暂停", "暂停") {}))
              DownloadCard("16", "Android 16 QPR2 GSI", downloadLine("停住了", 380L shl 20, 1100L shl 20), 0.34f, "没连上网，连上后点「继续」", true, listOf(Act("取消", "取消") {}, Act("继续", "继续") {}))
              OptionGroup(listOf(Option("自动"), Option("60"), Option("90"), Option("120")), 2, {})
            }
          }
          for ((k, t) in listOf("b" to "性能", "c" to "系统", "d" to "连接", "e" to "数据")) item(k) {
            Column(Modifier.flash("$k/x")) {
              SectionTitle(t)
              ListGroup { for (i in 1..4) ListRow("$t $i", "说明") }
            }
          }
        }
      }
    }
    step(300)
    shot("kit-$tag")
    fun row(t: String) = nodes().first { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == t } == true }
    fun tap(t: String) {
      var n: SemanticsNode? = row(t)
      while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
      n!!.config[SemanticsActions.OnClick].action!!()
      step(200)
    }
    fun on(t: String): Boolean {
      var n: SemanticsNode? = row(t)
      while (n != null && !n.config.contains(SemanticsProperties.Selected)) n = n.parent
      return n!!.config[SemanticsProperties.Selected]
    }
    assertTrue(on("屏幕"))
    tap("重启")
    tap("撤销")
    assertEquals(11, tick)
    tap("连接")
    assertTrue("点了「连接」该选中它", on("连接") && !on("屏幕"))
    assertTrue(words().contains("连接 1"))
    shot("kit-$tag-jump")
    tap("数据")
    assertTrue(on("数据"))
    tap("屏幕")
    assertTrue(on("屏幕"))
    show = false
    step(100)
    assertFalse(words().contains("改了 3 处"))
  }

  @Test fun kitLight() = kit("light")

  @Test @Config(qualifiers = "+night") fun kitDark() = kit("dark")

  @Test @Config(fontScale = 1.6f) fun kitBig() = kit("big")

  /** 字号 1.6 倍：首页的主按钮和电源按钮整个露在底栏上面 */
  @Test @Config(fontScale = 1.6f) fun bigHomeShowsItsButtons() {
    open(0f)
    run()
    step(200)
    shot("home-big-on")
    fun box(s: String) = nodes(true).first { n ->
      n.config.contains(SemanticsActions.OnClick) && ((n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())).contains(s)
    }.boundsInWindow
    val nav = box("系统").top
    assertTrue("${box("打开")} $nav", box("打开").bottom < nav && box("电源").bottom < nav)
    assertTrue(words().contains("更多"))
  }

  /** 开着动画：滑出条带着最后那句滑下去；选中框滑过去；圆环一格一格画 */
  @Test fun smallMotions() {
    open()
    var sel by mutableIntStateOf(0)
    var ring by mutableIntStateOf(1)
    var face by mutableStateOf(PhoneFace.Booting)
    var open by mutableStateOf(false)
    show = true
    a.setContent {
      AppTheme(false) {
        Box(Modifier.fillMaxSize().background(LocalPal.current.bg)) {
          Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OptionGroup(listOf(Option("自动"), Option("60"), Option("90"), Option("120")), sel, { sel = it })
            OptionGroup(listOf(Option("自动"), Option("60")), -1, { })
            PhonePicture(face, 160.dp, step = ring)
            Reveal(open) { Box(Modifier.height(80.dp)) { Txt("展开的", Ty.Row) } }
            ProgressBar(ring / 6f)
          }
          Box(Modifier.align(androidx.compose.ui.Alignment.BottomCenter)) { SlideBar(show, "已删除「主力机」", undo = "撤销" to {}) }
        }
      }
    }
    step(400)
    shot("small-0")
    sel = 3
    ring = 2
    open = true
    show = false
    step(64)
    assertTrue("该还在往下滑", words().contains("展开的"))
    shot("small-1")
    step(400)
    assertFalse(words().contains("已删除"))
    face = PhoneFace.Failed
    step(80)
    shot("small-2")
    step(400)
    open = false
    step(400)
    assertFalse(words().contains("展开的"))
    shot("small-3")
  }
}
