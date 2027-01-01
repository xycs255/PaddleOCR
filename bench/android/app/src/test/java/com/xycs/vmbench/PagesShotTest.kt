package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 工具面板、传输、悬浮窗（设置那一块在 SettingPagesTest）。图在 app/build/ui-shots/pages-*.png，宽 390，长页面整页画出来 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class PagesShotTest {
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    c = store.create("主力机").apply { location = DevHub.FUZZY; bootSec = 96; save() }
  }

  @After fun close() {
    Readings.setForTest(Reading())
    ScreenRec.state = VmRecorder.IDLE
    set("smoothLabel", null)
    set("shuttingDown", false)
    set("vm", null)
    set("console", null)
    engine.current = null
    engine.level = 0
    AppState.dialog = null
    store.prefs().edit().remove("smoothBtn").apply()
    ctl.pause().stop().destroy()
    idle()
    VmGfx.setForTest(null, null)
  }

  private fun set(f: String, v: Any?) {
    val k = VmEngine::class.java.declaredFields.firstOrNull { it.name == f } ?: return
    k.isAccessible = true
    k.set(engine, v)
  }

  private fun run(stage: Int = VmEngine.DONE) {
    set("vm", object : Process() {
      override fun getOutputStream() = null
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    engine.current = c
    engine.stage = stage
    engine.bootedAfter = 92
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.kernelVersion = "7.2.0-rc4-uml"
    engine.level = if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
    for (l in listOf("[   41.120] init: starting service 'apexd'...", "[   47.502] apexd: Activated 31 packages",
      "[   48.001] init: Service 'vold' exited with status 1", "\$ getprop sys.boot_completed")) engine.post(l)
  }

  private fun idle() = repeat(4) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  /** h = 0：先按很高的纸排一遍，画到最后一行有字的地方 */
  private fun shot(name: String, dp: Int = 0, refresh: Boolean = true) {
    if (refresh) AppState.refresh()  // 刷新会按引擎重算「正在读取」，自己填的就没了
    idle()
    val w = a.resources.configuration.screenWidthDp * 2
    fun lay(h: Int) {
      root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, w, h)
      idle()
    }
    val screen = a.resources.configuration.screenHeightDp * 2
    var h = if (dp > 0) dp * 2 else screen
    if (dp == 0) {
      lay(16000)
      // 底部导航、底栏贴着纸的最下面，不算；有它们的页面多留一截
      val ends = nodes().filter { n -> n.config.getOrNull(SemanticsProperties.Text) != null }.map { it.boundsInRoot.bottom }
      val end = ends.filter { it < 15400 }.max().toInt() + if (ends.any { it >= 15400 }) 240 else 48
      h = end.coerceIn(screen, 16000)
    }
    lay(h)
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "pages-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out
  }

  private fun words(n: SemanticsNode) = ((n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) +
    (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())).joinToString(" ")

  private fun text(): String = nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")
  private fun has(vararg w: String) = text().let { t -> w.forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) } }

  private fun tap(text: String) {
    var n: SemanticsNode? = nodes().last { words(it) == text }
    while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
  }

  private fun go(name: String, vararg r: Route) {
    AppState.reset(*r)
    shot(name)
  }

  private fun pages(tag: String) {
    go("$tag-transfer-off", Route.Detail(c.id), Route.Transfer(c.id))
    has("发送文件", "取回文件", "安装应用", "已关机", "共享剪贴板")
    run()
    c.clipSync = true
    TransferLog.of(c.dir).let { l ->
      l.add(TransferLog.SEND, "说明书.pdf", 3L shl 20)
      l.end(l.add(TransferLog.APK, "一个名字很长很长很长很长的应用安装包.apk", 48L shl 20), TransferLog.FAIL, "签名对不上")
    }
    go("$tag-transfer", Route.Detail(c.id), Route.Transfer(c.id))
    go("$tag-floating", Route.Detail(c.id), Route.Floating(c.id))
    AppState.reset(Route.Detail(c.id))
    tools(tag, false)
  }

  private fun tools(tag: String, land: Boolean) {
    val h = a.resources.configuration.screenHeightDp
    val on = mutableStateOf(true)
    if (tag == "big") store.prefs().edit().putBoolean("smoothBtn", true).apply()
    a.setContent { AppTheme(tag == "dark") { Box(Modifier.fillMaxSize().background(Color(0xFF1B5560))); ToolsSheetHost(c, on, land) } }
    shot("$tag-tools", h)
    has("输入文字", "截图", "录屏", "安装应用", "发送文件", "取回文件", "共享剪贴板", "小窗", "电源键", "音量 −", "音量 +", "刷新率", "自动", "快照", "虚拟机设置", "自检", "重启、关机")
    assertFalse(text(), text().contains("正在读取"))
    Readings.setForTest(Reading(LocRead.Coarse, true, true, 1766629260000, 1766629260000, 1766629260000))
    ScreenRec.state = VmRecorder.RECORDING
    shot("$tag-tools-busy", h, false)
    has("正在使用位置", "正在使用相机", "正在使用传感器", "关闭", "停止 0")
    // 点了马上改成关闭
    nodes().first { words(it).startsWith("关闭, 正在使用位置") }.config[SemanticsActions.OnClick].action!!()
    idle()
    assertEquals(DevHub.OFF, c.location)
    Readings.setForTest(Reading())
    ScreenRec.state = VmRecorder.IDLE
    tap("取回文件")
    assertFalse(on.value)
    assertEquals(Route.GuestFiles(c.id), AppState.top)
  }

  @Test fun light() = pages("light")
  @Test @Config(qualifiers = "+night") fun dark() = pages("dark")
  @Test @Config(fontScale = 1.5f) fun big() = pages("big")
  @Test @Config(qualifiers = "+w844dp-h390dp-land-xhdpi") fun landscape() { run(); tools("land", true) }
}
