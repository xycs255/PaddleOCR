package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/** 「手机信息」这一页：入口、选机型、改一项、换编号、虚拟基带、厂商系统少几行；图在 app/build/ui-shots，device- 开头 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class DeviceInfoTest {
  @get:org.junit.Rule val close = CloseScreens()
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig

  @Before fun setUp() {
    freshCompose()
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    c = store.create("主力机")
    open(Route.DeviceInfo(c.id))
  }

  private fun open(r: Route) {
    AppState.reset()
    idle()
    AppState.reset(r)
    idle()
    tall()
    // 是不是厂商系统在后台读目录，读完才有下面几行
    for (i in 0 until 200) if (r is Route.DeviceInfo && !labels().contains("更换全部编号")) {
      Thread.sleep(20)
      idle()
      tall()
    }
  }

  private fun idle() {
    for (i in 0 until 4) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      pass(200)
    }
  }

  /** 屏幕拉长：列表只画看得见的那几行，这样整页都在 */
  private fun tall() {
    val root = a.window.decorView
    for (h in listOf(5590, 5600)) {  // 换个高度才会重新量，新加的几行才在
      root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, 1233, h)
      idle()
    }
  }

  private fun shot(name: String) {
    idle()
    val root = a.window.decorView
    tall()
    val bmp = Bitmap.createBitmap(1233, 5600, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    val out = File("build/ui-shots").apply { mkdirs() }
    FileOutputStream(File(out, "device-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<androidx.compose.ui.semantics.SemanticsNode> {
    val l = ArrayList<androidx.compose.ui.semantics.SemanticsNode>()
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      l += n
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(a.window.decorView)
    return l
  }

  private fun say(n: androidx.compose.ui.semantics.SemanticsNode) = n.config.mapNotNull { e -> (e.value as? List<*>)?.joinToString("\n") }.joinToString("\n")
  private fun labels() = nodes().joinToString("\n") { say(it) }

  /** 点写着这几个字的那一行（第 n 个） */
  private fun tap(text: String, n: Int = 0) {
    var x: androidx.compose.ui.semantics.SemanticsNode? = nodes().filter { say(it) == text }[n]
    val click = androidx.compose.ui.semantics.SemanticsActions.OnClick
    while (x != null && !x.config.contains(click)) x = x.parent
    x!!.config[click].action!!()
    idle()
  }

  private fun pick(item: String) {
    val d = AppState.dialog!!
    AppState.dialog = null
    d.onPick(d.items!!.indexOf(item))
    idle()
  }

  private fun type(text: String) {
    val d = AppState.dialog!!
    AppState.dialog = null
    d.onConfirm(text)
    idle()
  }

  private fun saved() = VmConfig.load(c.dir).ident

  @Test fun choosingAModelAndTypingYourOwn() {
    shot("1-new")
    labels().let { t -> for (w in listOf("跟随系统", "跟随型号", c.ident.get(Identity.Field.SERIAL), "虚拟基带", "不支持通话、短信和紧急呼叫", "更换后部分应用需要重新登录")) assertTrue(w + t, t.contains(w)) }
    val serial = c.ident.get(Identity.Field.SERIAL)
    tap("全部机型")
    pick("Redmi K70")
    assertEquals("23113RKC6C", saved().get(Identity.Field.MODEL))
    assertEquals("选机型不动编号", serial, saved().get(Identity.Field.SERIAL))
    shot("2-model")
    assertTrue(labels(), labels().contains("Redmi K70") && labels().contains("23113RKC6C"))
    tap("型号")
    type("小米手机")
    assertTrue("写错了带着原因再问，字还在", AppState.dialog!!.message!!.contains("格式不正确") && AppState.dialog!!.message!!.contains("推送") && AppState.dialog!!.input == "小米手机")
    type("MyPhone 1")
    assertNull(AppState.dialog)
    assertEquals("MyPhone 1", saved().get(Identity.Field.MODEL))
    assertTrue(labels().contains("自定义"))
    assertFalse(labels().contains("主板"))
    tap("其他参数")
    tall()
    assertEquals(Route.DeviceMore(c.id), AppState.top)
    shot("3-more")
    labels().let { t -> for (w in listOf("品牌", "制造商", "设备代号", "产品名", "主板", "市场名称", "处理器型号", "处理器厂商", "版本号", "基带版本", "引导程序版本")) assertTrue(w, t.contains(w)) }
    AppState.back()
    tall()
    tap("跟随系统")
    assertTrue(saved().follows())
  }

  @Test fun numbers() {
    val was = c.ident.copy()
    tap("更换", 0)
    assertNotEquals(was.get(Identity.Field.SERIAL), saved().get(Identity.Field.SERIAL))
    assertEquals(was.get(Identity.Field.MAC), saved().get(Identity.Field.MAC))
    assertFalse(saved().resetIds)
    tap("更换全部编号")
    assertTrue(AppState.dialog!!.message!!.contains("重新登录"))
    type("")
    assertNotEquals(was.get(Identity.Field.MAC), saved().get(Identity.Field.MAC))
    assertTrue(saved().resetIds)
    assertEquals("没开过基带就没有 IMEI", "", saved().get(Identity.Field.IMEI))
    tap("虚拟基带")
    assertTrue(saved().modem && saved().get(Identity.Field.IMEI).startsWith("00100100"))
    shot("4-modem")
    tap("IMEI")
    assertTrue(AppState.dialog!!.message!!.contains("请勿使用他人设备的 IMEI"))
    type("001001001234564")
    assertTrue(AppState.dialog!!.message!!.startsWith("最后一位应为 3"))
    type("")
    assertFalse("空着 = 不要了", saved().modem)
  }

  /** 老虚拟机：看一眼不会多出东西；改了型号，编号还是原来的 */
  @Test fun anOldOneKeepsItsNumbers() {
    c.ident = null
    c.save()
    open(Route.DeviceInfo(c.id))
    assertTrue(labels().contains(Identity.oldSerial(c.id)))
    assertNull(saved())
    tap("Pixel 8")
    assertEquals(Identity.oldSerial(c.id), saved().get(Identity.Field.SERIAL))
    assertEquals(Identity.OLD_MAC, saved().get(Identity.Field.MAC))
  }

  @Test fun theWaysIn() {
    c.ident.use(DeviceModels.find("s24"))
    for (r in listOf(Route.Detail(c.id))) {
      open(r)
      shot("5-" + r.javaClass.simpleName)
      assertTrue(labels(), labels().contains("Galaxy S24"))
      tap(if (r is Route.Detail) "设备信息" else "手机信息")
      assertEquals(Route.DeviceInfo(c.id), AppState.top)
    }
    AppState.draft.reset(store)
    open(Route.NewSystem)
    shot("6-draft")
    tap("机型")
    pick("OnePlus 12")
    assertEquals("op12", AppState.draft.model)
    AppState.draft.reset(store)
    assertEquals("", AppState.draft.model)
  }

  /** 厂商系统：品牌、代号、基带都没有，话说清楚 */
  @Test fun makerSystemsShowLess() {
    val g = store.newGsiSlot()
    for ((n, t) in listOf("system.img" to "x", "INFO" to "{}", "ROM" to "x")) File(g.dir, n).apply { parentFile!!.mkdirs() }.writeText(t)
    c.system = VmConfig.gsi(g.id())
    c.save()
    org.junit.Assume.assumeTrue(store.isMaker(c))
    open(Route.DeviceInfo(c.id))
    shot("7-maker")
    val t = labels()
    for (w in listOf("型号", "设备名", "序列号", "网卡地址")) assertTrue(w + t, t.contains(w))
    for (w in listOf("其他参数", "虚拟基带", "品牌")) assertFalse(w, t.lines().contains(w))
  }

  /** 谷歌给的编号只有问虚拟机才知道：没开着时说开机后可用，点了没反应 */
  @Test fun theGoogleIdNeedsARunningPhone() {
    assertTrue(labels(), labels().contains(Words.get(R.string.system_gsf)) && labels().contains("开机后可用"))
    var got = 0
    engine.gsfAsk(c) { id, err ->
      got++
      assertNull(id)
      assertEquals("开机后可用", err)
    }
    assertEquals(1, got)
  }
}
