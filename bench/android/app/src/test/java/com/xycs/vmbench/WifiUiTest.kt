package com.xycs.vmbench

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.time.Duration

/** 设置页里的 Wi-Fi 一节：写的字对不对，改了当场变、也真存下了。中间不调 AppState.refresh() */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class WifiUiTest {
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    c = store.create("主力机").apply { bootSec = 96; net = true; save() }
    AppState.reset(Route.Home, Route.VmWifi(c.id))
    settle()
  }

  @After fun close() {
    AppState.dialog = null
    ctl.pause().stop().destroy()
    idle()
    VmGfx.setForTest(null, null)
  }

  private fun idle() = repeat(3) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
  }

  /** 在后台读的那几样要等一会儿 */
  private fun settle() = repeat(6) {
    Thread.sleep(50)
    idle()
    val root = a.window.decorView
    val h = 18000 - it % 2 * 10  // 换个高度才会重新量，新加的几行才在
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, h)
    idle()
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
    roots(a.window.decorView)
    return out
  }

  private fun words(n: SemanticsNode): List<String> = (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + n.children.flatMap(::words)
  private fun page() = nodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList() }.joinToString("\n")

  private fun tap(title: String) {
    val n = nodes().filter { it.config.contains(SemanticsActions.OnClick) && title in words(it) }.minByOrNull { words(it).size }
    assertNotNull("没有「$title」", n)
    n!!.config[SemanticsActions.OnClick].action!!()
    settle()
  }

  private fun pick(i: Int) {
    val d = AppState.dialog!!
    AppState.dialog = null
    d.onPick(i)
    settle()
  }

  private fun disk() = VmConfig.load(c.dir).wifi

  @Test fun itShowsAndChangesAtOnce() {
    var p = page()
    for (s in listOf("联网方式", c.wifi.ssid, "跟随本机", "模拟的网络，实际通过本机联网")) assertTrue("$s 不在：$p", p.contains(s))
    for (s in listOf("已加密", "更安全", c.wifi.pass)) assertFalse(s, p.contains(s))
    tap("显示")
    assertTrue(page().contains(c.wifi.pass))
    tap("按流量计费")
    pick(WifiSet.METERS.indexOf(WifiSet.NO))
    assertTrue(page().contains("不计费"))
    assertEquals(WifiSet.NO, disk().meter)
    tap("联网方式")
    assertEquals(listOf("Wi-Fi（默认）", "以太网"), AppState.dialog!!.items)
    pick(1)
    p = page()
    assertTrue(p, p.contains("以太网") && !p.contains("名称\n"))
    assertEquals(WifiSet.ETH, disk().mode)
  }

  @Test fun aBadNameIsAskedAgain() {
    val was = c.wifi.ssid
    tap("名称")
    val d = AppState.dialog!!
    AppState.dialog = null
    d.onConfirm(" x")
    assertTrue(AppState.dialog!!.message!!.contains("空格"))
    assertEquals(" x", AppState.dialog!!.input)
    AppState.dialog!!.onConfirm("我家 5G")
    AppState.dialog = null
    settle()
    assertTrue(page().contains("我家 5G"))
    assertEquals("我家 5G", disk().ssid)
    assertTrue("旧名字还要打码", was in disk().past)
  }

  @Test fun givingUpIsExplainedAndCanBeRetried() {
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionCode
    store.editWifi(c) { it.failed("虚拟机里没有连上它", ver, true) }
    AppState.refresh()
    settle()
    assertTrue(page(), page().contains("连接失败，已改用以太网"))
    tap("重新连接 Wi-Fi")
    assertFalse(page().contains("连接失败，已改用以太网"))
    assertEquals(0, disk().fails)
  }

  /** 开着时改：底部那条「重启后生效」写着，能撤销 */
  @Test fun changesWhileRunningWaitInTheBar() {
    val vm = VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }
    vm.set(engine, object : Process() {
      override fun getOutputStream() = java.io.ByteArrayOutputStream()
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    try {
      engine.current = c
      engine.stage = VmEngine.DONE
      VmGfx.setForTest(0, null)  // 渲染器是照现在选的起的：普通重启就行
      VmStore.sizeOf(c.res).let { VmGfx.startedWidth = it[0]; VmGfx.startedHeight = it[1] }
      store.wifi(c)
      engine.wifiAt = VmEngine.WifiAt(c.id, c.wifi.copy(), true, 0)
      AppState.refresh()
      settle()
      assertFalse(page().contains("撤销"))
      tap("联网方式")
      pick(1)
      page().let { for (s in listOf("重启后生效", "以太网", "撤销")) assertTrue("$s 不在：$it", it.contains(s)) }
      tap("撤销")
      page().let { assertTrue(it, !it.contains("撤销") && it.contains("名称\n")) }
      assertEquals(WifiSet.AUTO, disk().mode)
    } finally {
      vm.set(engine, null)
      engine.current = null
      engine.wifiAt = null
      VmGfx.startedWidth = 0
      VmGfx.startedHeight = 0
    }
  }

  @Test fun noNetworkNoSection() {
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    settle()
    tap("联网")
    assertTrue(page(), page().contains("Wi-Fi\n已关闭"))
    assertTrue("关了联网就进不去", nodes().none { SemanticsProperties.Disabled !in it.config && it.config.contains(SemanticsActions.OnClick) && words(it).firstOrNull() == "Wi-Fi" })
    assertNull(AppState.dialog)
    tap("联网")
    assertTrue(page(), page().contains("Wi-Fi\n" + c.wifi.ssid))
    tap("Wi-Fi")
    assertEquals(Route.VmWifi(c.id), AppState.top)
    assertTrue(page().contains("联网方式"))
  }

  @Test fun renewingAllNumbersRenewsTheName() {
    val was = c.wifi.ssid + c.wifi.bssid
    AppState.reset(Route.Home, Route.DeviceInfo(c.id))
    settle()
    tap("更换全部编号")
    val d = AppState.dialog!!
    AppState.dialog = null
    d.onConfirm("")
    settle()
    assertFalse(was == disk().ssid + disk().bssid)
  }
}
