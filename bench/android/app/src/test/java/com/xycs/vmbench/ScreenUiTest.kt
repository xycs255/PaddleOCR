package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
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
import java.io.IOException
import java.time.Duration

/** 画面页的工具：截图不闪退、存图失败不留空条目、小窗时只剩画面、工具面板和小窗说明页的样子（图在 app/build/ui-shots） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// instrumentedPackages 只为让 Robolectric 给这个类单独一个沙箱：别的出图测试不销毁界面，留下的界面会跟着这里的状态一起刷新而报错
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", instrumentedPackages = ["com.xycs.vmbench.sandbox.screen"])
class ScreenUiTest {
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig

  private val fakeProcess = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  private fun setVm(p: Process?) {
    val f = VmEngine::class.java.getDeclaredField("vm")
    f.isAccessible = true
    f.set(engine, p)
  }

  @Before fun setUp() {
    freshCompose()
    for (k in listOf(VmEngine::class.java, VmStore::class.java, VmRecorder::class.java))
      for (f in k.declaredFields)
        if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == k) {
          f.isAccessible = true
          f.set(null, null)
        }
    AppState.reset()
    AppState.inPip = false
    ScreenRec.state = VmRecorder.IDLE
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    c = store.create("主力机")
    setVm(fakeProcess)
    engine.current = c
    engine.stage = VmEngine.DONE
  }

  @After fun tearDown() {
    ctl.pause().stop().destroy()
    idle()
    setVm(null)
    AppState.inPip = false
    ScreenRec.state = VmRecorder.IDLE
  }

  private fun idle(ms: Long = 1200) {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 6))
    }
  }

  private val w = 1233
  private var h = 2673  // 411×891dp @3x；设置页很长，看它时放高

  private fun layout(): View {
    val root: View = a.window.decorView
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    return root
  }

  private fun shot(name: String) {
    val root = layout()
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    val out = File("build/ui-shots")
    out.mkdirs()
    FileOutputStream(File(out, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** 无障碍树里所有的说明和文字 */
  private fun labels(): List<String> {
    val r = mutableListOf<String>()
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      for (e in n.config) {
        val v = e.value
        if (v is List<*>) r += v.map { it.toString() } else if (v is String) r += v
      }
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(a.window.decorView)
    return r
  }

  private fun open(vararg r: Route) {
    AppState.reset(*r)
    settle()
  }

  /** 重组、布局都做完（懒加载列表要布局了才有内容） */
  private fun settle() {
    AppState.refresh()
    idle()
    layout()
    idle(300)
  }

  // ---- 刷新率 ----

  /** 画面在前台时窗口点名最高的那一档、虚拟机跟着手机走；改设置马上换；小窗、离开画面都还回去 */
  @Test fun refreshRateFollowsTheScreen() {
    VmGfx.setForTest(0, null)
    try {
      RefreshShadow.modes(60f, 90f, 120.00001f)
      val f = VmEngine::class.java.getDeclaredField("refreshVm").apply { isAccessible = true }
      f.set(engine, c.id)
      engine.refresh.boot(c.id, 0, RefreshRate.MAX, intArrayOf(60, 90, 120), RefreshRate.LIVE, 60)
      fun asked() = a.window.attributes.preferredDisplayModeId
      assertEquals(0, asked())
      open(Route.Detail(c.id), Route.Screen(c.id))
      assertEquals("自动：要最高的", 2, asked())
      var v = engine.refreshView(c)
      assertTrue(v.visible && v.want == 120 && v.granted == 60f)
      // 手机给到 120
      shadowOf(a.window.decorView.display).setRefreshRate(120.00001f)
      RefreshShadow.modes(60f, 90f, 120.00001f)  // 屏幕变了的通知
      idle()
      assertEquals(120.00001f, engine.refreshView(c).granted)
      engine.setRefresh(c, 90)
      settle()
      assertEquals(1, asked())
      assertEquals(90, VmConfig.load(c.dir).refresh)
      AppState.inPip = true
      settle()
      assertEquals(0, asked())
      assertFalse(engine.refreshView(c).visible)
      AppState.inPip = false
      settle()
      assertEquals(1, asked())
      ctl.pause()
      assertFalse(engine.refreshView(c).visible)
      ctl.resume()
      assertTrue(engine.refreshView(c).visible)
      // 工具面板里能改
      tapLabel("展开按键条")
      tapLabel("工具")
      shot("refresh-1-tools")
      assertTrue(labels().toString(), labels().contains("刷新率"))
      chooseRefresh(c) {}
      settle()
      val d = AppState.dialog!!
      assertEquals(listOf("自动（跟随手机）", "60 Hz", "90 Hz", "120 Hz"), d.items)
      assertEquals(2, d.selected)
      d.onPick(0)
      AppState.dialog = null
      assertEquals(0, c.refresh)
      // 离开画面：窗口的偏好还回去
      open(Route.Detail(c.id))
      assertEquals(0, asked())
      v = engine.refreshView(c)
      assertFalse(v.visible)
      GuestRefresh::class.java.getDeclaredField("booted").apply { isAccessible = true }.set(engine.refresh, true)
      h = 7200
      open(Route.VmSettings(c.id))
      assertTrue(labels().toString(), labels().contains("屏幕刷新率"))
      shot("refresh-3-settings")
      chooseRefresh(c) {}
      settle()
      // 弹窗是另一个窗口，单独画
      val dv = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
      dv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1500, View.MeasureSpec.EXACTLY))
      dv.layout(0, 0, w, 1500)
      val db = Bitmap.createBitmap(w, 1500, Bitmap.Config.ARGB_8888)
      dv.draw(Canvas(db))
      FileOutputStream(File("build/ui-shots/refresh-2-choose.png")).use { db.compress(Bitmap.CompressFormat.PNG, 100, it) }
      AppState.dialog = null
      engine.setRefresh(c, 120)
      setVm(null)
      engine.current = null
      open(Route.VmSettings(c.id))
      shot("refresh-4-settings-off")
      h = 2673
      setVm(fakeProcess)
      engine.current = c
    } finally {
      VmGfx.setForTest(null, null)
    }
  }

  // ---- 截图 ----

  @Test fun screenshotWithoutALivePictureOnlyTells() {
    for (v in listOf(null, View(a), VmScreen(a, 720, 1584, true))) {
      ShadowToast.reset()
      a.screenshot(v)
      idle()
      assertTrue(ShadowToast.getTextOfLatestToast(), ShadowToast.getTextOfLatestToast().contains("没有画面"))
    }
  }

  @Test fun viewThatLeftTheScreenIsNotUsed() {
    open(Route.Detail(c.id), Route.Screen(c.id))
    val old = liveScreen!!.get()!!
    assertTrue(old.isAttachedToWindow)
    open(Route.Help)
    assertFalse(old.isAttachedToWindow)
    assertNull(liveView())  // 弱引用还指着它，但不能拿去截
    a.screenshot(old)
    assertTrue(ShadowToast.getTextOfLatestToast().contains("没有画面"))
  }

  @Test fun detailThumbnailIsTheLivePicture() {
    open(Route.Detail(c.id))
    val v = liveScreen!!.get()!!
    assertTrue(v.isAttachedToWindow)
    val r = engine.screenSize(c)
    assertEquals(r[0], v.shownWidth())
    assertEquals(r[1], v.shownHeight())
  }

  /** 缩略图的 surface 换到全分辨率以后才截；一直没换好，1 秒后也会截，不会没有下文 */
  @Test fun thumbnailIsEnlargedBeforeCapture() {
    val v = VmScreen(a, 720, 1584)
    a.addContentView(v, android.view.ViewGroup.LayoutParams(100, 220))
    idle()
    var n = 0
    v.fullSize { n++ }
    assertEquals(0, n)
    v.surfaceChanged(v.holder, 1, 720, 1584)
    idle(120)
    assertEquals(1, n)
    idle(2400)
    assertEquals(1, n)
    v.fullSize { n++ }
    idle(2400)
    assertEquals(2, n)
  }

  private class Gallery : android.content.ContentProvider() {
    val rows = mutableMapOf<Long, android.content.ContentValues>()
    var write = "ok"
    var file: File? = null
    override fun onCreate() = true
    override fun query(u: android.net.Uri, p: Array<String>?, s: String?, sa: Array<String>?, o: String?) = null
    override fun getType(u: android.net.Uri) = null
    override fun insert(u: android.net.Uri, v: android.content.ContentValues?): android.net.Uri? {
      if (write == "refuse") return null
      val id = rows.size + 1L
      rows[id] = android.content.ContentValues(v)
      return android.content.ContentUris.withAppendedId(u, id)
    }
    override fun update(u: android.net.Uri, v: android.content.ContentValues?, s: String?, sa: Array<String>?): Int {
      if (write == "publish") throw IllegalStateException("满了")
      rows[android.content.ContentUris.parseId(u)]!!.putAll(v)
      return 1
    }
    override fun delete(u: android.net.Uri, s: String?, sa: Array<String>?) = if (rows.remove(android.content.ContentUris.parseId(u)) != null) 1 else 0
    override fun openFile(u: android.net.Uri, mode: String): android.os.ParcelFileDescriptor? {
      if (write == "open") throw java.io.FileNotFoundException("不让写")
      return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.parseMode("rwt"))
    }
  }

  private fun gallery() = Gallery().also {
    it.file = File(a.cacheDir, "pic")
    val i = android.content.pm.ProviderInfo().apply { authority = MediaStore.AUTHORITY; grantUriPermissions = true }
    it.attachInfo(a, i)
    org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, it)
  }

  private fun save(body: (java.io.OutputStream) -> Unit) =
    MediaOut.save(a.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "a.png", "image/png", "Pictures/虚拟安卓") { body(it) }

  @Test fun savedPictureIsPublishedAndFailuresLeaveNothing() {
    val g = gallery()
    save { o -> o.write("png".toByteArray()) }
    assertEquals("png", g.file!!.readText())
    val row = g.rows.values.single()
    assertEquals(0, row.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
    assertEquals("Pictures/虚拟安卓", row.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
    g.rows.clear()
    for (w in listOf("refuse", "open", "publish", "ok")) {
      g.write = w
      try {
        save { if (w == "ok") throw IOException("写到一半") }
        fail(w)
      } catch (e: IOException) {
      }
      assertEquals(w, 0, g.rows.size)
    }
  }

  // ---- 小窗 ----

  @Test fun onlyThePictureIsLeftInPip() {
    open(Route.Detail(c.id), Route.Screen(c.id))
    assertTrue(labels().toString(), labels().contains("展开按键条"))
    val v = liveScreen!!.get()
    a.onPictureInPictureModeChanged(true, a.resources.configuration)
    settle()
    assertFalse(labels().contains("展开按键条"))
    assertTrue(labels().contains("主力机的画面"))
    a.onPictureInPictureModeChanged(false, a.resources.configuration)
    settle()
    assertTrue(labels().contains("展开按键条"))
    assertEquals(v, liveScreen!!.get())  // 进出小窗画面不重建
  }

  @Test fun phoneWithoutPipIsTold() {
    val pm = shadowOf(a.packageManager)
    pm.setSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE, false)
    assertNotNull(a.pipBlocked())
    assertFalse(a.enterPip(720, 1584))
    pm.setSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE, true)
    assertNull(a.pipBlocked())
  }

  @Test fun manifestAllowsPipForTheMainPageOnly() {
    val pi = a.packageManager.getPackageInfo(a.packageName, android.content.pm.PackageManager.GET_ACTIVITIES)
    val flag = 0x400000  // ActivityInfo.FLAG_SUPPORTS_PICTURE_IN_PICTURE（隐藏常量）
    val on = pi.activities!!.filter { it.flags and flag != 0 }.map { it.name.substringAfterLast('.') }
    assertEquals(listOf("VmActivity"), on)
  }

  // ---- 横屏 ----

  @Test fun landscapeSwapsTheShapeOfTheView() {
    val v = VmScreen(a, 1080, 2376, true)
    fun size(w: Int, h: Int): Pair<Int, Int> {
      v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      return v.measuredWidth to v.measuredHeight
    }
    assertEquals(490 to 1080, size(2376, 1080))
    v.setLandscape(true)
    assertEquals(2376 to 1080, size(2376, 1080))
    assertEquals(2376, v.shownWidth())
    v.setLandscape(false)
    assertEquals(1080 to 2376, size(1080, 2376))
  }

  /** 库里没有新的 JNI 函数（或者根本没加载）：不崩，只转手机 */
  @Test fun oldRendererOnlyTurnsThePhone() {
    assertFalse(VmGfx.canRotate())
    assertFalse(VmGfx.canRecord())
    VmGfx.stopRecord()
    toggleRecord()
    assertTrue(ShadowToast.getTextOfLatestToast(), ShadowToast.getTextOfLatestToast().contains("不支持录屏"))
    assertEquals(VmRecorder.IDLE, ScreenRec.state)
    rotateVm(c, true)
    assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, a.requestedOrientation)
    assertFalse(engine.rotation.busy())
  }

  // ---- 样子 ----

  @Test fun shots() {
    shadowOf(a.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE, true)
    open(Route.Detail(c.id), Route.Floating(c.id))
    shot("50-pip-page")
    setVm(null)
    AppState.refresh()
    settle()
    shot("51-pip-page-off")
    setVm(fakeProcess)
    open(Route.Detail(c.id), Route.Screen(c.id))
    tapLabel("展开按键条")
    tapLabel("工具")
    shot("52-tools")
    ScreenRec.state = VmRecorder.STOPPING
    settle()
    shot("53-tools-recording")
    ScreenRec.state = VmRecorder.RECORDING
    settle()
    assertTrue(labels().toString(), labels().any { it.startsWith("停止 ") })
    shot("54-tools-recording")
    ScreenRec.state = VmRecorder.IDLE
    open(Route.Help)
    shot("55-help")
  }

  private fun tapLabel(s: String) {
    fun find(n: androidx.compose.ui.semantics.SemanticsNode): androidx.compose.ui.semantics.SemanticsNode? {
      val d = n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription) { null }
      if (d?.contains(s) == true && n.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick)) return n
      return n.children.firstNotNullOfOrNull(::find)
    }
    fun views(v: View): Boolean {
      if (v is androidx.compose.ui.node.RootForTest) {
        val n = find(v.semanticsOwner.rootSemanticsNode)
        if (n != null) {
          n.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!()
          return true
        }
      }
      return v is android.view.ViewGroup && (0 until v.childCount).any { views(v.getChildAt(it)) }
    }
    assertTrue(s, views(a.window.decorView))
    settle()
  }
}
