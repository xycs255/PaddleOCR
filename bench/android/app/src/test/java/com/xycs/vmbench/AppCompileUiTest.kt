package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.util.function.IntSupplier

/** 虚拟机设置 → 高级 →「应用优化」：一个开关，下面一行进度。每种状态写什么，点了当场变（中间不调 AppState.refresh()），搜得到。引擎那边的线程不起，状态直接摆。图是 app/build/ui-shots/opt-* */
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
    override fun run(script: String, ms: Long, want: IntSupplier) = throw java.io.IOException("用不到")
    override fun lag() = -1L
    override fun crowded(need: Int, running: Boolean): String? = null
    override fun pace() = AppCompile.Pace.FAST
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
    pass(150)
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
  private val autoName get() = Words.get(R.string.system_opt_auto)
  private fun auto() = nodes().first { it.config.contains(SemanticsProperties.ToggleableState) && autoName in words(it) }

  private fun f(o: Any, n: String) = AppCompile::class.java.getDeclaredField(n).apply { isAccessible = true }.get(o)
  private fun put(o: Any, n: String, v: Any?) = AppCompile::class.java.getDeclaredField(n).apply { isAccessible = true }.set(o, v)

  private fun live(): AppCompile = AppCompile(c.id, c.dir, FakeIo()).also { engine.apps = it }

  /** 摆成一种状态 */
  private fun AppCompile.at(s: AppCompile.State, w: AppCompile.Why = AppCompile.Why.NONE, done: Int = 0, total: Int = 0) {
    put(this, "state", s)
    put(this, "why", w)
    put(this, "line", "引擎自己的话不给人看")
    put(this, "done", done)
    put(this, "total", total)
  }

  private fun AppCompile.rec(k: String, f: String, vararg names: String) {
    val apps = (f(this, "book") as AppCompile.Book).apps
    for (n in names) apps[n] = AppCompile.Rec().apply { kind = k; ver = "1"; filter = f }
  }

  /** 这一段里除了标题、开关名，只有这一行 */
  private fun see(line: String?) {
    AppState.refresh()  // 引擎叫 changed() 时就是它
    idle()
    lay()
    assertEquals(listOfNotNull(autoName, line), words(auto()))
    assertTrue(texts().none { "引擎自己的话" in it })
  }

  @Test fun everyState() {
    page()
    assertTrue(texts().toString(), OPT_TITLE in texts())
    see("开机后可用")
    val x = live()
    see("等待中")
    x.at(AppCompile.State.LOOK)
    see("正在检查应用")
    for ((w, s) in mapOf(AppCompile.Why.USED to "空闲时继续", AppCompile.Why.BATTERY to "电量低于 30%", AppCompile.Why.HOT to "等待本机降温", AppCompile.Why.RAM to "本机内存不足",
      AppCompile.Why.AWAY to "后台已暂停", AppCompile.Why.VM_RAM to "虚拟机内存不足", AppCompile.Why.CHARGE to "等待充电", AppCompile.Why.SYSTEM to "等待中")) {
      x.at(AppCompile.State.WAIT, w, 3, 12)
      see("$s，剩余 9 个")
    }
    x.at(AppCompile.State.WAIT, AppCompile.Why.OLD)
    see("需要 Android 14 以上")
    x.at(AppCompile.State.RUN, done = 3, total = 12)
    see("正在优化 4 / 12")
    x.at(AppCompile.State.STOPPED, AppCompile.Why.TROUBLE, 6, 12)
    see("已停止，下次开机后继续")
    x.at(AppCompile.State.DONE, done = 12, total = 12)
    see("全部应用已优化")
    x.rec(AppCompile.Rec.FAIL, "", "com.a.one")
    see("优化完成，部分应用失败")
    x.rec(AppCompile.Rec.OK, "speed", "com.a.two", "com.a.three")
    x.rec(AppCompile.Rec.OK, "verify", "com.a.four")
    x.at(AppCompile.State.OFF, AppCompile.Why.VM)
    see("已优化 2 个应用")
    x.at(AppCompile.State.WAIT, AppCompile.Why.USED, 3, 12)
    AppCompile.setAuto(engine, false)
    see("已优化 2 个应用")
  }

  @Test @Config(qualifiers = "+en") fun everyStateInEnglish() {
    page()
    val x = live()
    for (w in AppCompile.Why.values()) for (s in AppCompile.State.values()) {
      x.at(s, w, 3, 12)
      AppState.refresh()
      idle()
      lay()
      val t = words(auto())
      assertTrue("$s $w $t", t.size == 2 && t.none { it.any { c -> c in '\u4e00'..'\u9fff' } })
    }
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

  /** 搜「应用优化」「编译」「启动慢」都有，点了那一段在眼前；字调大了也一样 */
  @Test fun searchLandsHere() {
    for (q in listOf(OPT_TITLE, "编译", "启动慢")) {
      jump(settingsIndex(c).find(q).first { it.at == VmAt.APPS })
      assertEquals(Route.VmAdvanced(c.id), AppState.top)
      for (w in listOf(OPT_TITLE, autoName))
        assertTrue("搜「$q」跳过去看不见「$w」", nodes().any { w in words(it) && it.children.isEmpty() && it.boundsInRoot.let { b -> b.height > 0 && b.top >= 0 && b.bottom < 1688 } })
    }
  }

  @Test @Config(fontScale = 1.6f) fun searchLandsHereBig() = searchLandsHere()

  private fun shots(tag: String) {
    val out = File("build/ui-shots").apply { mkdirs() }
    jump(settingsIndex(c).first { it.at == VmAt.APPS })
    Thread.sleep(Motion.FLASH_STILL + 300L)  // 闪的那一下过去，它等的是真的时钟
    fun shot(n: String) {
      AppState.refresh()
      idle()
      lay(1688)
      val b = Bitmap.createBitmap(780, 1688, Bitmap.Config.ARGB_8888)
      root.draw(Canvas(b))
      FileOutputStream(File(out, "opt-$tag-$n.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    shot("off")
    val x = live()
    x.at(AppCompile.State.WAIT, AppCompile.Why.USED, 3, 31)
    shot("wait")
    x.at(AppCompile.State.RUN, done = 11, total = 31)
    shot("run")
    x.at(AppCompile.State.DONE, done = 31, total = 31)
    shot("done")
  }

  @Test fun light() = shots("light")
  @Test @Config(qualifiers = "+night") fun dark() = shots("dark")
  @Test @Config(fontScale = 1.6f) fun big() = shots("big")
}
