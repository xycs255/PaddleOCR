package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.util.function.BooleanSupplier

/** 这台的设置 → 性能 →「优化应用」：每种状态画什么，点了当场变（中间不调 AppState.refresh()），搜得到。引擎那边的线程不起，状态直接摆。图是 app/build/ui-shots/opt-* */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class AppCompileUiTest {
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig

  /** 只回答「还开着」和开关；changed 不接，证明界面是自己重取的 */
  private class FakeIo : AppCompile.Io {
    var on = true
    override fun run(script: String, ms: Long, stop: BooleanSupplier) = throw java.io.IOException("用不到")
    override fun alive() = on
    override fun now() = 10_000_000L
    override fun wall() = 1_800_000_000_000L
    override fun nap(ms: Long) {}
    override fun wake() {}
    override fun desk() = 600_000L
    override fun quiet() = Long.MAX_VALUE
    override fun playing() = false
    override fun busy(): String? = null
    override fun phone() = AppCompile.Phone()
    override fun cpu() = 5
    override fun auto() = AppCompile.isAuto(engine)
    override fun note(s: String) {}
    override fun changed() {}
  }

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    c = store.create("主力机").apply { bootSec = 96; save() }
  }

  @After fun close() {
    engine.apps = null
    ctl.pause().stop().destroy()
    idle()
    VmGfx.setForTest(null, null)
  }

  private fun idle() = repeat(3) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
  }

  private val root get() = a.window.decorView

  /** 同样大小再排一次，Robolectric 会跳过，刚换的内容就没有位置：先排成高一点的 */
  private fun lay(h: Int = 18000) {
    for (x in listOf(h + 2, h)) {
      root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(x, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, 780, x)
      idle()
    }
  }

  /** 从 App 的设置跳到这一段，等它停下 */
  private fun jump(h: Hit) {
    AppState.reset(Route.AppSettings)
    idle()
    AppState.jump(h.route, h.at)
    idle()
    lay(1688)
    val t0 = System.nanoTime()
    while (AppState.jumpTo != null && System.nanoTime() - t0 < 5_000_000_000L) {
      Thread.sleep(20)
      lay(1688)
    }
    lay(1688)
  }

  private fun page() {
    AppState.reset(Route.Detail(c.id), Route.VmAdvanced(c.id))
    idle()
    lay()
  }

  private fun nodes(): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out
  }

  private fun words(n: SemanticsNode): List<String> = (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + n.children.flatMap(::words)
  private fun texts() = nodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList() }
  private fun buttons() = nodes().filter { it.config.contains(SemanticsActions.OnClick) }.map(::words).filter { it.size == 1 && it[0] in listOf("开始优化", "暂停", "取消", "继续") }.map { it[0] }
  private fun bar(): ProgressBarRangeInfo? =
    nodes().firstOrNull { OPT_TITLE in (it.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) }?.config?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
  private val autoName get() = Words.get(R.string.system_opt_auto)
  private val later get() = Words.get(R.string.system_opt_later)
  private fun auto() = nodes().first { it.config.contains(SemanticsProperties.ToggleableState) && autoName in words(it) }

  private fun tap(title: String) {
    val n = nodes().filter { it.config.contains(SemanticsActions.OnClick) && title in words(it) }.minByOrNull { words(it).size }
    assertNotNull("没有「$title」：${texts()}", n)
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
    lay()
  }

  private fun f(o: Any, n: String) = AppCompile::class.java.getDeclaredField(n).apply { isAccessible = true }.get(o)
  private fun put(o: Any, n: String, v: Any?) = AppCompile::class.java.getDeclaredField(n).apply { isAccessible = true }.set(o, v)

  private fun live(): AppCompile = AppCompile(c.id, c.dir, FakeIo()).also { engine.apps = it }

  /** 摆成一种状态 */
  private fun AppCompile.at(s: AppCompile.State, line: String, done: Int = 0, total: Int = 0, manual: Boolean = false, left: Int = 0) {
    put(this, "state", s)
    put(this, "line", line)
    put(this, "done", done)
    put(this, "total", total)
    put(this, "manual", manual)
    put(this, "paused", s == AppCompile.State.PAUSED)
    put(this, "looked", s != AppCompile.State.LOOK)
    put(this, "queue", ArrayList(List(left) { AppCompile.App().apply { name = "com.a.n$it" } }))
  }

  private fun AppCompile.bad(vararg s: Pair<String, String>) {
    val apps = (f(this, "book") as AppCompile.Book).apps
    for ((n, why) in s) apps[n] = AppCompile.Rec().apply { kind = AppCompile.Rec.FAIL; ver = "1"; filter = ""; this.why = why }
  }

  private fun see(line: String, bar: Float?, vararg want: String) {
    AppState.refresh()  // 引擎叫 changed() 时就是它
    idle()
    lay()
    val t = texts()
    assertTrue("没有「$line」：$t", line in t)
    assertEquals(line, want.toList(), buttons())
    assertEquals(line, bar, bar()?.current)
  }

  @Test fun everyState() {
    page()
    assertTrue(texts().toString(), OPT_TITLE in texts() && autoName in texts())
    see("开机后可用", null, "开始优化")
    val x = live()
    see("进入桌面 3 分钟后开始", null, "开始优化")
    x.at(AppCompile.State.OFF, "「充电时自动优化」关着")
    see("充电时自动优化已关闭", null, "开始优化")
    x.at(AppCompile.State.LOOK, "正在看哪些应用没编过")
    see("正在检查应用", null, "取消", "暂停")
    x.at(AppCompile.State.WAIT, "等手机充电", 0, 12, left = 12)
    see("等待充电", 0f, "开始优化")
    x.at(AppCompile.State.WAIT, "你在用虚拟机，停手几秒后接着编", 3, 12, true, 9)
    see("虚拟机使用中，稍后继续", 0.25f, "取消", "暂停")
    x.at(AppCompile.State.RUN, "正在编译 com.android.settings", 3, 12, true, 9)
    see("正在检查应用", 0.25f, "取消", "暂停")
    x.at(AppCompile.State.PAUSED, "已暂停", 6, 12, true, 6)
    see("已暂停", 0.5f, "取消", "继续")
    x.at(AppCompile.State.STOPPED, "你取消了，这次开机不再编", 6, 12)
    see("已取消", null, "开始优化")
    x.at(AppCompile.State.DONE, "应用都编好了", 12, 12)
    see("全部应用已优化", null, "开始优化")
    assertTrue(texts().none { it.startsWith("优化失败的") })
  }

  @Test fun buttonsMoveAtOnce() {
    val x = live()
    x.at(AppCompile.State.WAIT, "等手机充电", 0, 12, left = 12)
    page()
    tap("开始优化")
    assertEquals(listOf("取消", "暂停"), buttons())
    assertTrue(texts().toString(), "正在检查应用" in texts())
    // 编着的时候点：那句话也当场换，不留着「正在编译」
    x.at(AppCompile.State.RUN, "正在编译 com.a.n0", 3, 12, true, 9)
    put(x, "now", "com.a.n0")
    see("正在优化 com.a.n0", 0.25f, "取消", "暂停")
    tap("暂停")
    assertEquals(listOf("取消", "继续"), buttons())
    assertTrue(texts().toString(), "已暂停" in texts() && "3 / 12" in texts())
    tap("继续")
    assertEquals(listOf("取消", "暂停"), buttons())
    assertTrue(texts().toString(), "正在优化 com.a.n0" in texts())
    put(x, "now", null)
    tap("暂停")
    tap("继续")
    assertTrue(texts().toString(), "正在检查应用" in texts() || "等待中" in texts())
    // 安卓 13 停不下来，要说
    put(x, "now", "com.a.n0")
    put(x, "sdk", 33)
    tap("暂停")
    assertTrue(texts().toString(), "com.a.n0 完成后停止" in texts())
    tap("取消")
    assertTrue(texts().toString(), "com.a.n0 完成后停止" in texts())
    put(x, "now", null)
    x.at(AppCompile.State.WAIT, "等手机充电", 0, 12, true, 12)
    put(x, "stopped", false)
    see("等待充电", 0f, "取消", "暂停")
    tap("取消")
    assertEquals(listOf("开始优化"), buttons())
    assertTrue("已取消" in texts())
  }

  @Test fun theSwitchMovesAtOnceAndIsShared() {
    page()
    fun on() = auto().config[SemanticsProperties.ToggleableState] == ToggleableState.On
    assertTrue("默认开着", on())
    for (want in listOf(false, true)) {
      auto().config[SemanticsActions.OnClick].action!!()
      idle()
      lay()
      assertEquals(want, on())
      assertEquals(want, AppCompile.isAuto(engine))
    }
  }

  /** 没开机、开着的是另一台：点了说一声，别的不变 */
  @Test fun startingTooEarlySaysSo() {
    val said = java.util.Collections.synchronizedList(ArrayList<String>())
    val h = AppState.host
    AppState.host = object : Host by h {
      override fun toast(msg: String) { said += msg }
    }
    try {
      page()
      tap("开始优化")
      assertEquals(listOf(later), said.toList())
      engine.apps = AppCompile("另一台", c.dir, FakeIo())
      tap("开始优化")
      assertEquals(listOf(later, later), said.toList())
      assertEquals(listOf("开始优化"), buttons())
      live()
      tap("开始优化")
      assertEquals(2, said.size)
    } finally {
      AppState.host = h
    }
  }

  @Test fun failedOnesOpen() {
    val x = live()
    x.at(AppCompile.State.DONE, "编好了，有 2 个没编成，跳过了", 12, 12)
    x.bad("com.a.one" to "编完了，系统仍说没编过", "com.a.two" to "虚拟机内存不够，两次都编到一半停下")
    page()
    val one = "com.a.one：系统未采用结果"
    assertFalse(texts().any { one in it })
    tap("优化失败的应用")
    assertTrue(texts().toString(), texts().any { one in it && "com.a.two：虚拟机内存不足" in it })
    tap("优化失败的应用")
    assertFalse(texts().any { one in it })
  }

  /** 搜「优化应用」「编译」「启动慢」都有，点了那一段在眼前；字调大了也一样 */
  @Test fun searchLandsHere() {
    for (q in listOf(OPT_TITLE, "编译", "启动慢")) {
      jump(settingsIndex(c).find(q).first { it.title == OPT_TITLE })
      assertEquals(Route.VmAdvanced(c.id), AppState.top)
      for (w in listOf(OPT_TITLE, "开始优化"))
        assertTrue("搜「$q」跳过去看不见「$w」", nodes().any { w in words(it) && it.children.isEmpty() && it.boundsInRoot.let { b -> b.height > 0 && b.top >= 0 && b.bottom < 1688 } })
    }
  }

  @Test @Config(fontScale = 1.6f) fun searchLandsHereBig() = searchLandsHere()

  private fun shots(tag: String) {
    val out = File("build/ui-shots").apply { mkdirs() }
    jump(settingsIndex(c).first { it.title == OPT_TITLE })
    Thread.sleep(Motion.FLASH_STILL + 300L)  // 闪的那一下过去，它等的是真的时钟
    fun shot(n: String) {
      AppState.refresh()
      idle()
      lay(1688)
      if (n == "failed") nodes().first { it.config.contains(SemanticsActions.OnClick) && words(it).any { w -> w.startsWith("优化失败的") } }.config[SemanticsActions.OnClick].action!!()
      idle()
      lay(1688)
      val b = Bitmap.createBitmap(780, 1688, Bitmap.Config.ARGB_8888)
      root.draw(Canvas(b))
      FileOutputStream(File(out, "opt-$tag-$n.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    shot("off")
    val x = live()
    x.at(AppCompile.State.WAIT, "等手机充电", 0, 31, left = 31)
    shot("wait")
    x.at(AppCompile.State.RUN, "正在编译 com.heytap.quicksearchbox", 11, 31, true, 20)
    shot("run")
    x.at(AppCompile.State.PAUSED, "已暂停", 11, 31, true, 20)
    shot("paused")
    x.at(AppCompile.State.DONE, "编好了，有 2 个没编成，跳过了", 31, 31)
    x.bad("com.coloros.weather2" to "编完了，系统仍说没编过", "com.heytap.quicksearchbox" to "虚拟机内存不够，两次都编到一半停下")
    shot("failed")
  }

  @Test fun light() = shots("light")
  @Test @Config(qualifiers = "+night") fun dark() = shots("dark")
  @Test @Config(fontScale = 1.6f) fun big() = shots("big")
}
