package com.xycs.vmbench

import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 自动恢复换着方式开的时候，别的几页不能说「下次开机生效」，也不能劝人去重刷 init_boot */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class RecoveryUiTest {
  @org.junit.Before fun compose() = freshCompose()

  private lateinit var root: View

  /** 这一页上的字 */
  private fun page(vararg r: Route): String {
    AppState.reset(*r)
    AppState.refresh()
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(30)  // init_boot 在后台线程里读
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(9000, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 1233, 9000)
    val b = StringBuilder()
    fun walk(n: SemanticsNode) {
      for (s in n.config.getOrNull(SemanticsProperties.Text).orEmpty()) b.append(s.text).append('\n')
      n.children.forEach(::walk)
    }
    fun find(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (k in 0 until v.childCount) find(v.getChildAt(k))
    }
    find(root)
    return b.toString()
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private class FakeVm : Process() {
    override fun getOutputStream() = java.io.ByteArrayOutputStream()
    override fun getInputStream() = java.io.ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
    override fun waitFor() = 0
    override fun exitValue() = throw IllegalThreadStateException()
    override fun destroy() {}
  }

  /** 点有这几个字的按钮（说明文字也算）；按钮灰着就失败 */
  private fun tap(s: String) {
    fun hit(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(s) ||
      n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == s }
    fun find(n: SemanticsNode): SemanticsNode? = n.children.firstNotNullOfOrNull(::find)
      ?: if (hit(n)) generateSequence(n) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsProperties.Disabled) } else null
    fun views(v: View): SemanticsNode? = (v as? androidx.compose.ui.node.RootForTest)?.let { find(it.semanticsOwner.unmergedRootSemanticsNode) }
      ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { views(g.getChildAt(it)) } }
    val n = views(root)
    assertTrue("$s 点不了", n != null && !n.config.contains(SemanticsProperties.Disabled))
    n!!.config[SemanticsActions.OnClick].action!!()
  }

  /** 两次开机之间、进程还没起来：还是开机页，说清楚刚才怎么了，停止按钮能按 */
  @Test fun betweenTwoBoots() {
    StoreFixture.fresh()
    val ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    root = ctl.get().window.decorView
    val c = store.create("主力机")
    val e = engine
    e.current = c
    e.busy = true
    var t = page(Route.Detail(c.id))
    assertTrue(t, t.contains("开机中"))
    tap("停止开机")
    page(Route.Home)
    tap("停止开机")
    e.status = "开机失败：虚拟机的内核停了。这就再开一次：原样再开"
    val k = Class.forName("com.xycs.vmbench.VmEngine\$Retry").declaredConstructors[0].apply { isAccessible = true }
    set("retry", k.newInstance(c, null, 0, false, "", false, null))
    t = page(Route.Detail(c.id))
    assertTrue(t, t.contains("开机中") && t.contains(e.status))
    assertFalse(t, t.contains("再开一次\n"))
    // 换另一台的空档：开机页是那台的，关掉的这台不是
    val o = store.create("另一台")
    set("retry", k.newInstance(o, null, 0, false, "", true, null))
    assertTrue(page(Route.Detail(o.id)).contains("开机中"))
    assertFalse(page(Route.Detail(c.id)).contains("开机中"))
    t = page(Route.Home)
    assertTrue(t, t.contains("查看进度") && t.contains("另一台\nAndroid 14 · 正在开机"))
    e.shutdown()
    assertFalse(e.busy || e.retrying())
    e.current = null
    ctl.pause().stop().destroy()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
  }

  @Test fun otherPagesTellTheSameStory() {
    StoreFixture.fresh()
    val ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    root = ctl.get().window.decorView
    val c = store.create("主力机")
    c.root = VmConfig.ROOT_OFFICIAL
    c.save()
    val e = engine
    e.setRunMode(1)
    // 换到安全模式、再不带 KernelSU 才到桌面的一台，正开着
    val d = BootDoctor(null)
    d.off.addAll(listOf(BootDoctor.Remedy.SAFE, BootDoctor.Remedy.RAMDISK))
    BootDoctor.Memory(e.recoveryKey(c), BootDoctor.Memory.WORKS, d, "", null, 1).save(File(c.dir, BootDoctor.Memory.FILE))
    e.current = c
    e.stage = VmEngine.DONE
    e.ksuLoaded = false
    e.ksuManager = VmEngine.KSU_FAMILIES[0][2].split(" ")[0]
    set("vm", FakeVm())
    set("doctor", d)
    val pages = listOf<Array<Route>>(arrayOf(Route.AppSettings), arrayOf(Route.VmSettings(c.id)))
    for (r in pages) {
      val t = page(*r)
      assertTrue(t, t.contains(if (r[0] == Route.AppSettings) "暂时使用安全模式" else "先用安全模式"))
      assertFalse(t, t.contains("要等下次开机才生效") || t.contains("重启后切换为") || t.contains("现在跑的是") || t.contains(" · 下次开机生效"))
    }
    var t = page(Route.Ksu(c.id))
    assertTrue(t, t.contains("这次没带 KernelSU") && t.contains("按原来的方式再试") && t.contains("不用重刷"))
    assertFalse(t, t.contains("还没生效") || t.contains("未生效"))
    // 点了「按原来的方式再试」：等重启就行
    recoveryRetry(c).second()
    t = page(Route.Ksu(c.id))
    assertTrue(t, t.contains("下次开机按原来的方式带上"))
    assertFalse(t, t.contains("还没生效") || t.contains("按原来的方式再试"))
    t = page(Route.AppSettings)
    assertTrue(t, t.contains("当前为安全模式，重启后切换为快速模式"))
    // 真的没加载上的，和以前一样
    set("doctor", BootDoctor(null))
    t = page(Route.Ksu(c.id))
    assertTrue(t, t.contains("还没生效") && t.contains("用管理器修补并刷入"))
    set("vm", null)
    e.current = null
    ctl.pause().stop().destroy()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
  }

  /** 每台自己选 SELinux：设置里能改；严格没开成过，设置页和这台的页面都说原因，点一下再试 */
  @Test fun selinux() {
    StoreFixture.fresh()
    val ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    root = ctl.get().window.decorView
    val c = store.create("主力机")
    var t = page(Route.VmSettings(c.id))
    assertTrue(t, t.contains("SELinux\n") && t.contains("宽容\n") && t.contains("下次开机生效"))
    tap("SELinux")
    val d = AppState.dialog!!
    assertTrue(d.message!!, listOf("安卓自己的一道防线", "下次开机生效", "还没有在手机上试过", "不受限制").all { it in d.message!! })
    assertTrue(d.selected == 0)
    d.onPick(1)
    AppState.dialog = null
    assertTrue(VmConfig.load(c.dir).selinux == SelinuxMode.STRICT)
    assertTrue(page(Route.VmSettings(c.id)).contains("严格\n"))
    SelinuxMode.Record(engine.recoveryKey(c), "停在「挂载分区」", 1, false, 3, listOf("a → b：file { read } ×3")).save(File(c.dir, SelinuxMode.FILE))
    t = page(Route.VmSettings(c.id))
    assertTrue(t, t.contains("用严格没开成：停在「挂载分区」。现在用宽容开，想再试就重新选一次严格"))
    t = page(Route.Detail(c.id))
    assertTrue(t, t.contains("用严格没开成：停在「挂载分区」。先用宽容开，你选的没改"))
    tap("再试严格")
    assertFalse(File(c.dir, SelinuxMode.FILE).exists())
    assertFalse(page(Route.Detail(c.id)).contains("用严格没开成"))
    t = page(Route.DevGroup(DevPart.Boot))
    assertTrue(t, t.contains("在各虚拟机中设置"))
    ctl.pause().stop().destroy()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
  }
}
