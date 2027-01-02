package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileOutputStream

/**
 * 新建、这台的设置、「出问题了」：能选的都点一遍，点了当场变；开着改的底下滑出「重启后生效」、能撤销；
 * 去别的页再回来，滚到哪、展开着什么、填过什么都还在。看的是界面，不是存下来的值；点完不调 AppState.refresh()，那样什么都会重画。
 * 图在 app/build/ui-shots/setup-*.png：360dp 宽，浅色、深色、字号 1.6 倍
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h780dp-xhdpi")
class VmSetupUiTest {
  @get:Rule val vmDone = VmDone()
  @get:Rule val close = CloseScreens()

  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView
  private val app get() = RuntimeEnvironment.getApplication()

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, null)
    val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
    shadowOf(am).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30; availMem = 7L shl 30 })
    org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(0, *listOf(60f, 90f, 120f).mapIndexed { i, hz -> mode(i + 1, hz) }.toTypedArray())
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()  // store、engine 是它换成新的
    val d = File(app.filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    val lib = File(app.filesDir, "lib").apply { mkdirs() }
    app.applicationInfo.nativeLibraryDir = lib.path
    File(lib, "libumlandroid.so").createNewFile()
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = if (f.name == "userdata.img") 3_420L shl 20 else f.length()
      override fun free(d: File) = 57L shl 30
    }
    c = store.create("主力机").apply { cpus = 4; memMb = 6144; res = VmStore.RES_FOLLOW; save() }
    AppState.draft.reset(store)
  }

  @org.junit.After fun tearDown() {
    AppState.dialog = null
    set("vm", null)
    engine.shuttingDown = false
    engine.current = null
    engine.level = VmEngine.IDLE
    VmGfx.startedWidth = 0
    VmGfx.startedHeight = 0
    VmGfx.setForTest(null, null)
  }

  private fun mode(id: Int, hz: Float) = android.view.Display.Mode::class.java.getDeclaredConstructor(Int::class.java, Int::class.java, Int::class.java, Float::class.java)
    .apply { isAccessible = true }.newInstance(id, 720, 1560, hz)

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private fun idle(n: Int = 3) = repeat(n) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    pass(150)
  }

  private fun lay(v: View, h: Int, mode: Int = View.MeasureSpec.EXACTLY) {
    val w = a.resources.configuration.screenWidthDp * 2
    v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, mode))
    v.layout(0, 0, w, v.measuredHeight)
  }

  /**
   * 纸要够长，不然屏幕外的行没有。新长出来的那块要等下一次画才排版，这里窗口不真的画，尺寸一样又会跳过：换个尺寸再排一次
   */
  private fun tall(h: Int = 9000) = repeat(2) { lay(root, h - 10); idle(1); lay(root, h); idle(1) }

  private fun show(vararg r: Route) {
    AppState.reset(*r)
    idle()
    tall()
  }

  private fun boot() {
    set("vm", object : Process() {
      override fun getOutputStream() = java.io.ByteArrayOutputStream()
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    engine.current = c
    engine.stage = VmEngine.DONE
    engine.level = VmEngine.OK
    engine.startedAt = android.os.SystemClock.elapsedRealtime()
    VmStore.sizeOf(c.res).let { VmGfx.startedWidth = it[0]; VmGfx.startedHeight = it[1] }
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

  private fun words(n: SemanticsNode): List<String> =
    (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) + n.children.flatMap(::words)

  private fun text() = nodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList() }.joinToString("\n")
  private fun has(vararg s: String) = text().let { t -> s.forEach { assertTrue("没有「$it」：\n$t", it in t) } }
  private fun not(vararg s: String) = text().let { t -> s.forEach { assertFalse("不该有「$it」：\n$t", it in t) } }

  private fun usable(n: SemanticsNode) = !n.config.contains(SemanticsProperties.Disabled)

  private fun press(n: SemanticsNode) {
    n.config[SemanticsActions.OnClick].action!!()
    idle()
    tall()
  }

  /** 点写着 s 的那个（整句一样） */
  private fun tap(s: String) = press(nodes().lastOrNull { it.config.contains(SemanticsActions.OnClick) && s in words(it) } ?: throw AssertionError("没有能点的「$s」：\n" + text()))

  // ---- 选项组 ----
  private fun group(label: String) = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true && radios(it).isNotEmpty() } ?: throw AssertionError("没有「$label」这组：\n" + text())
  private fun radios(n: SemanticsNode): List<SemanticsNode> = (if (n.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton) listOf(n) else emptyList()) + n.children.flatMap(::radios)
  /** 「分辨率」「显示大小」在这台的设置里是一行，点了弹出来选；别的是一组 */
  private fun isRow(label: String) = AppState.top is Route.VmSettings && (label == "分辨率" || label == "显示大小")
  private fun row(label: String) = nodes().first { it.config.contains(SemanticsActions.OnClick) && words(it).firstOrNull() == label }

  private fun choices(label: String): List<String> = if (!isRow(label)) radios(group(label)).filter(::usable).map { words(it).first() }.filter { it != "自定义" }
  else if (label == "显示大小") VmStore.DPIS.filter { it > 0 }.map { "$it" } else (QUALITY.map { Words.get(it) } + listOf("720p", "1080p", "1080p 长屏"))

  private fun picked(label: String) = if (isRow(label)) words(row(label)).last() else radios(group(label)).filter { it.config.getOrNull(SemanticsProperties.Selected) == true }.map { words(it).first() }.singleOrNull()
  private fun pick(label: String, s: String) = if (!isRow(label)) press(radios(group(label)).first { words(it).first() == s })
  else {
    press(row(label))
    val d = AppState.dialog
    if (d == null) tap(s) else {
      AppState.dialog = null
      d.onPick(d.items!!.indexOf(s))
      idle(); tall()
    }
  }
  private fun on(s: String) = nodes().first { it.config.contains(SemanticsProperties.ToggleableState) && s in words(it) }.config[SemanticsProperties.ToggleableState] == ToggleableState.On

  private fun draw(name: String, all: Int = 0) {
    idle()
    val h = (if (all > 0) all else a.resources.configuration.screenHeightDp) * 2
    repeat(2) { lay(root, h); idle(1) }
    val b = Bitmap.createBitmap(root.width, h, Bitmap.Config.ARGB_8888)
    val k = Canvas(b)
    root.draw(k)
    if (AppState.dialog != null) {
      val v = ShadowDialog.getLatestDialog().window!!.decorView
      lay(v, h, View.MeasureSpec.AT_MOST)
      k.drawColor(0x800B0C0F.toInt())
      k.translate(0f, (h - v.height) / 2f)
      v.draw(k)
    }
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "setup-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    tall()
  }

  // ---------------- 这台的设置 ----------------

  /** 关着：改了直接存，没有滑出条，也没有「重启后生效」 */
  @Test fun offChangesAreSavedAtOnce() {
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    for ((l, s) in listOf("内存" to "2 GB", "处理器" to "2 核", "分辨率" to "720p", "显示大小" to "320")) {
      pick(l, s)
      assertEquals(s, picked(l))
    }
    VmConfig.load(c.dir).let { assertEquals(listOf(2048, 2, 0, 320), listOf(it.memMb, it.cpus, it.res, it.dpi)) }
    not("重启后生效", "撤销", "先关机")
    // 换回跟随本机：显示大小跟着回到自动
    pick("分辨率", "流畅")
    assertEquals("自动", picked("显示大小"))
    assertEquals("跟随本机 · 流畅", picked("分辨率"))
    assertEquals(0, VmConfig.load(c.dir).dpi)
  }

  /** 直通打开后才有「GPU 驱动」；换成本机驱动当场变，再点一次「GPU 直通」不会把它换掉；这部手机没有高通驱动，写明现在用的是 Turnip */
  @Test fun phoneDriverIsPickedUnderPassthrough() {
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    not("GPU 驱动", "本机驱动（试验）")
    pick("显卡", "GPU 直通")
    AppState.dialog!!.let { d -> AppState.dialog = null; d.onConfirm(""); idle(); tall() }
    assertEquals("Turnip", picked("GPU 驱动"))
    not("本机驱动不受支持")
    pick("GPU 驱动", "本机驱动（试验）")
    assertEquals("本机驱动（试验）", picked("GPU 驱动"))
    assertEquals(GpuPass.ADRENO, VmConfig.load(c.dir).gpuMode)
    has("无法使用时自动改用 Turnip")
    pick("显卡", "GPU 直通")
    assertNull(AppState.dialog)
    assertEquals("本机驱动（试验）", picked("GPU 驱动"))
    pick("GPU 驱动", "Turnip")
    assertEquals(GpuPass.TURNIP, VmConfig.load(c.dir).gpuMode)
    pick("显卡", "兼容图形")
    not("GPU 驱动")
  }

  /** 开着：每一个能选的都点一遍，点了当场变，正在用的不动；撤销以后全都回去 */
  @Test fun everyChoiceMovesAtOnceAndCanBeUndone() {
    boot()
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    not("重启后生效")
    val before = VmConfig.load(c.dir)
    val was = listOf("刷新率", "分辨率", "显示大小", "内存", "处理器", "显卡").associateWith { picked(it) }
    val bad = ArrayList<String>()
    var n = 0
    for (g in listOf("内存", "处理器", "显示大小", "分辨率", "显卡")) {
      for (s in choices(g)) {
        pick(g, s)
        AppState.dialog?.let { d ->  // GPU 直通要先问一句
          AppState.dialog = null
          d.onConfirm("")
          idle(); tall()
        }
        n++
        if (picked(g)?.removePrefix("跟随本机 · ") != s) bad += "「$g」点了「$s」，还是「${picked(g)}」"
      }
    }
    assertTrue("选项没找全：$n", n >= 19)
    assertEquals(bad.joinToString("\n"), 0, bad.size)
    for (s in listOf("联网", "打开灵卓时自动开机", "开机后打开画面", "允许 adb 连接")) {
      if (s == "允许 adb 连接") {
        tap("联网")  // 上面刚关掉，没有联网不能开
        show(Route.VmSettings(c.id), Route.VmAdvanced(c.id))
      }
      val x = on(s)
      tap(s)
      AppState.dialog?.let { d ->
        AppState.dialog = null
        d.onConfirm("")
        idle(); tall()
      }
      assertEquals("点了「$s」没当场变", !x, on(s))
    }
    // 正在用的那份没动
    VmConfig.load(c.dir).let { assertEquals(listOf(before.memMb, before.cpus, before.res, before.dpi, before.net, before.adbForward), listOf(it.memMb, it.cpus, it.res, it.dpi, it.net, it.adbForward)) }
    assertEquals(6144, c.memMb)
    has("重启灵卓后生效", "重启后生效", "撤销")
    tap("撤销")
    assertEquals("已撤销", ShadowToast.getTextOfLatestToast())
    not("撤销")
    show(Route.VmSettings(c.id))
    not("重启灵卓后生效", "撤销")
    assertEquals(was, was.keys.associateWith { picked(it) })
    assertTrue("联网回去了", on("联网"))
    assertTrue("这两样不用等重启，撤销不管它们", on("打开灵卓时自动开机"))
  }

  @Test fun theBarSaysWhatWaitsAndHow() {
    boot()
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    pick("处理器", "2 核")
    pick("内存", "自动")
    has("重启后生效", "内存 自动、处理器 2 核", "重启", "撤销")
    // 在别的页上也看得到，同一条
    for (r in listOf(Route.Detail(c.id), Route.Privacy(c.id), Route.DeviceInfo(c.id))) {
      show(r)
      has("内存 自动、处理器 2 核", "撤销")
    }
    show(Route.VmSettings(c.id))
    pick("分辨率", "1080p")
    has("重启灵卓后生效", "内存 自动、处理器 2 核、分辨率 1080p")
    tap("重启")
    assertEquals("重启", AppState.dialog!!.confirm)
    AppState.dialog = null
    // 有后台活在做：不能现在重开 App
    set("job", "拍快照")
    AppState.refresh(); idle(); tall()
    has("有任务正在进行，完成后可重启")
    set("job", null)
    pick("分辨率", Words.get(QUALITY[VmStore.followQuality(c.res)]))
    has("重启后生效")
    not("重启灵卓后生效")
    tap("重启")
    assertTrue(AppState.dialog!!.title, AppState.dialog!!.title.contains("重启"))
    AppState.dialog = null
    // 关了机就没有「等着」这回事
    set("vm", null)
    engine.current = null
    AppState.refresh(); idle(); tall()
    not("撤销")
    assertEquals("2 核", picked("处理器"))
  }

  /** 相机、传感器开着以后才打开、改了手机信息，也在同一条里；撤销改回去 */
  @Test fun cameraSensorsAndPhoneInfoWaitToo() {
    boot()
    show(Route.Detail(c.id), Route.Privacy(c.id))
    engine.setSensors(c, true)
    engine.setCamera(c, CamHub.PICTURE)
    AppState.refresh(); idle(); tall()
    has("相机、传感器", "撤销")
    tap("撤销")
    not("撤销")
    assertEquals(CamHub.OFF, c.camera)
    assertEquals(VmConfig(c.id, c.dir).sensors, c.sensors)
  }

  /** 开着时换一套编号（连 Wi-Fi 名字一起换）：不等引擎来消息，那一条当场就滑出来；撤销两样都换回去 */
  @Test fun renewingNumbersShowsTheBarAtOnce() {
    boot()
    set("bootIdVm", c.id)
    set("bootId", c.ident!!.copy())
    engine.wifiAt = VmEngine.WifiAt(c.id, store.wifi(c).copy(), true, 0)
    try {
      val (name, mac) = c.wifi.ssid to c.ident!!.get(Identity.Field.MAC)
      show(Route.Detail(c.id), Route.DeviceInfo(c.id))
      for (i in 0 until 200) if ("更换全部编号" !in text()) { Thread.sleep(10); idle(1); tall() }  // 厂商不厂商在后台读
      not("撤销")
      tap("更换全部编号")
      AppState.dialog!!.let { d -> AppState.dialog = null; d.onConfirm("") }
      for (i in 0 until 200) if ("撤销" !in text()) { Thread.sleep(10); idle(1); tall() }
      has("设备信息、Wi-Fi 名称", "重启后生效")
      assertTrue(c.wifi.ssid != name && c.ident!!.get(Identity.Field.MAC) != mac)
      tap("撤销")
      for (i in 0 until 200) if ("撤销" in text()) { Thread.sleep(10); idle(1); tall() }
      not("撤销")
      assertEquals(name + mac, c.wifi.ssid + c.ident!!.get(Identity.Field.MAC))
    } finally {
      engine.wifiAt = null
    }
  }

  /** 换系统和数据那几样开着时不能点，写着需先关闭；去别的页回来还在原处 */
  @Test fun groupsJumpsAndComingBack() {
    boot()
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    for (s in listOf("系统", "导出备份", "复制虚拟机", "恢复出厂设置", "删除虚拟机")) {
      if (s == "导出备份") show(Route.VmSettings(c.id), Route.VmBackup(c.id))
      val n = nodes().last { it.config.getOrNull(SemanticsProperties.Role) != Role.Tab && it.config.contains(SemanticsProperties.Disabled) && words(it).firstOrNull() == s }
      has("请先关闭虚拟机")
      assertTrue(words(n).toString(), n.config.contains(SemanticsProperties.Disabled))
    }
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    not("引擎与性能", "自检", "看日志")
    // 滚到最下面，进「高级」再回来还在下面
    fun screen() { lay(root, 1550); idle(1); lay(root, 1560); idle() }
    screen()
    fun seen(s: String) = nodes().any { it.config.contains(SemanticsActions.OnClick) && words(it).firstOrNull() == s && it.boundsInRoot.let { b -> b.height > 0 && b.bottom <= 1560 } }
    assertFalse("高级在屏幕下面", seen("高级"))
    nodes().first { it.config.contains(SemanticsActions.ScrollToIndex) }.config[SemanticsActions.ScrollToIndex].action!!(3)
    idle(); screen()
    assertTrue(seen("高级"))
    nodes().last { it.config.contains(SemanticsActions.OnClick) && words(it).firstOrNull() == "高级" }.config[SemanticsActions.OnClick].action!!()
    idle(); screen()
    assertEquals(Route.VmAdvanced(c.id), AppState.top)
    AppState.back()
    idle(); screen()
    assertEquals(Route.VmSettings(c.id), AppState.top)
    assertTrue(seen("高级"))
    // 运行模式在 App 的设置里，点了跳到那一段
    show(Route.VmSettings(c.id), Route.VmAdvanced(c.id))
    tap("运行模式")
    assertEquals(Route.AppSettings, AppState.top)
    has("运行模式", "快速模式", "安全模式")
  }

  // ---------------- 新建 ----------------

  @Test fun newPhoneFromTopToBottom() {
    show(Route.Home, Route.NewSystem)
    val d = AppState.draft
    has("Android 14", "其他系统", "屏幕", "跟随系统", "内存", "处理器", "名称", "复制已有虚拟机", "Root", "位置、相机、传感器默认关闭")
    not("运行方式", "快速模式", "SukiSU-Nova")
    // 每组都点一遍
    for (g in listOf("内存", "处理器")) for (s in radios(group(g)).filter(::usable).map { words(it).first() }) {
      pick(g, s)
      assertEquals(s, picked(g))
    }
    pick("内存", "2 GB")
    pick("处理器", "2 核")
    tap("屏幕")
    for (g in listOf("刷新率", "清晰度", "画面大小")) for (s in radios(group(g)).map { words(it).first() }) {
      pick(g, s)
      assertEquals(s, picked(g))
    }
    pick("刷新率", "60")
    assertEquals(60, d.refresh)
    has("创建后更改需重启灵卓")
    pick("显示大小", "400")
    AppState.sheet = null
    idle(); tall()
    tap("Root")
    has("KernelSU", "SukiSU-Nova")
    tap("不安装")
    val net = on("联网")
    tap("联网")
    assertEquals(!net, on("联网"))
    // 去别的页再回来：展开着的、填过的都还在
    d.name = "工作"
    tap("其他系统")
    has("导入本机文件")
    AppState.sheet = null
    idle(); tall()
    AppState.go(Route.DownloadSystem)
    idle(); tall()
    AppState.back()
    idle(); tall()
    assertEquals(listOf("2 GB", "2 核"), listOf("内存", "处理器").map(::picked))
    has("工作", "自定义", "不安装")
    tap("屏幕")
    assertEquals(listOf("60", "400"), listOf("刷新率", "显示大小").map(::picked))
    AppState.sheet = null
    idle(); tall()
    // 建出来的就是选的
    tap("创建并开机")
    val v = made()
    assertEquals(listOf(60, 2048, 2, 2, 400), listOf(v.refresh, v.memMb, v.cpus, v.res, v.dpi))
    assertEquals(!net, v.net)
  }

  private fun made(): VmConfig {
    for (i in 0 until 500) {
      store.list().firstOrNull { it.name == "工作" }?.let { return it }
      Thread.sleep(10)
      idle(1)
    }
    throw AssertionError("没建出来：${Setup.createError}")
  }

  /** 安卓 12L 及以下换不了刷新率：只有 60 Hz，不能点，下面写原因 */
  @Test fun oldSystemsOnlyHave60() {
    val s = StoreFixture.gsi(store, "Android 11 官方镜像")
    File(s.dir, "API").writeText("30")
    File(s.dir, "vendor.img").writeText("x")
    c.system = VmConfig.gsi(s.id())
    assertEquals(30, store.apiOf(c))
    show(Route.NewSystem)
    tap("屏幕")
    assertTrue(radios(group("刷新率")).size > 1)
    AppState.draft.use(c.system, store)
    idle(); tall()
    val l = radios(group("刷新率"))
    assertEquals(listOf("60"), l.map { words(it).first() })
    assertFalse(usable(l.single()))
    has("此系统仅支持 60 Hz")
    // 安卓 13：安全模式和以前一样固定 60，说清楚用快速模式才能选
    File(s.dir, "API").writeText("33")
    AppState.draft.use(VmConfig.STOCK, store)
    idle()
    AppState.draft.use(c.system, store)
    AppState.refresh()
    idle(); tall()
    assertFalse(usable(radios(group("刷新率")).single()))
    has("此系统在安全模式下仅支持 60 Hz")
    // 快速模式能选，开机时定
    store.prefs().edit().putInt("runMode", 1).commit()
    AppState.draft.use(VmConfig.STOCK, store)
    idle()
    AppState.draft.use(c.system, store)
    AppState.refresh()
    idle(); tall()
    assertTrue(radios(group("刷新率")).size > 1)
  }

  /** 选了复制哪一台，系统和硬件都收起来；开着的不能选 */
  @Test fun copyingFoldsTheRest() {
    boot()
    show(Route.NewSystem)
    nodes().last { words(it).firstOrNull() == "复制已有虚拟机" && it.config.contains(SemanticsProperties.Disabled) }.let { assertTrue("运行中" in words(it)) }
    set("vm", null)
    engine.current = null
    AppState.refresh(); idle(); tall()
    tap("复制已有虚拟机")
    tap("主力机")
    has("正在复制“主力机”", "主力机 副本", "复制并开机", "不复制")
    not("联网", "处理器\n", "机型", "其他系统", "KernelSU")
    draw("new-copy")
    tap("不复制")
    has("处理器", "机型", "其他系统")
    assertNull(AppState.draft.cloneFrom)
    assertEquals("虚拟机", AppState.draft.name)
  }

  // ---------------- 出问题了、日志、快照 ----------------

  @Test fun troublePageAndLogs() {
    show(Route.Detail(c.id))
    not("引擎与性能", "硬件")
    has("设备信息", "虚拟机设置", "故障排查")
    tap("故障排查")
    assertEquals(Route.Trouble(c.id), AppState.top)
    has("分享日志", "同时保存到 Download", "日志", "自检", "请先开机")
    tap("日志")
    assertEquals(Route.Log(c.id), AppState.top)
    has("复制摘要", "分享日志", "在 Download 保存一份")
    // 点了马上变灰，写着在做
    nodes().last { it.config.contains(SemanticsActions.OnClick) && "分享日志" in words(it) }.config[SemanticsActions.OnClick].action!!()
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    assertTrue(logBusy)
    idle(1)
    for (i in 0 until 500) if (logBusy) { Thread.sleep(10); idle(1) }
    assertFalse(logBusy)
  }

  /** 没开起来：发日志就在「再开一次」下面，按之前写清会怎样 */
  @Test fun failedPageSharesTheLogs() {
    engine.current = c
    engine.stage = 5
    engine.level = VmEngine.ERR
    engine.status = "开机失败：安卓开机要用的服务「zygote」反复退出（5 次），到不了桌面"
    show(Route.Detail(c.id))
    has("重新开机", "查看日志", "分享日志")
    val t = text()
    assertTrue(t.indexOf("重新开机") < t.indexOf("查看日志"))
    draw("failed", 1300)
  }

  @Test fun snapshotAsksToStartAgain() {
    val v = StoreFixture.vm(store, "有数据的", 1)
    c = v
    show(Route.Snapshots(v.id))
    takeSnapshot(v)
    assertNull("本来就关着：拍完也关着，不问", AppState.dialog!!.check)
    AppState.dialog = null
    boot()
    takeSnapshot(v)
    val d = AppState.dialog!!
    assertEquals("完成后自动开机", d.check!!.title)
    assertTrue("默认开", d.check!!.on)
    draw("snapshot")
  }

  /** 「拍完自动开机」真的会开；关掉它就停在关机 */
  @Test fun startsAgainAfterTheSnapshotOnlyIfAsked() {
    val lib = File(app.applicationInfo.nativeLibraryDir)
    fun script(n: String, body: String) = File(lib, n).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
    script("libvmnet.so", ": >\"$1\"\nexec sleep 60")
    script("libumlandroid.so", "echo x >>$lib/boots\necho sys.boot_completed=1\nexec sleep 60")
    c = StoreFixture.vm(store, "有数据的", 1)
    fun until(what: String, ok: () -> Boolean) {
      for (i in 0 until 1500) {
        if (ok()) return
        Thread.sleep(10)
        idle(1)
      }
      throw AssertionError("$what：${engine.status}\n${ShadowToast.getTextOfLatestToast()}\n${engine.exportLog()}")
    }
    for (again in listOf(false, true)) {
      boot()
      VmGfx.startedWidth = 0
      show(Route.Snapshots(c.id))
      takeSnapshot(c)
      val d = AppState.dialog!!
      AppState.dialog = null
      d.check!!.on = again
      d.onConfirm("开机 $again")
      idle()
      assertEquals("拍快照", AfterOff.what)
      set("vm", null)
      engine.shuttingDown = false
      engine.current = null
      until("拍好") { SnapshotStore.list(c).any { it.name == "开机 $again" } && engine.job == null }
      idle()
      if (again) {
        until("开起来") { File(lib, "boots").exists() && engine.isRunning(c) }
        assertEquals("留在快照那一页，不跳走", Route.Snapshots(c.id), AppState.top)
        engine.forceStop()
        until("停下") { !engine.running() && !engine.busy }
      } else {
        idle(5)
        assertFalse(engine.busy || engine.running() || File(lib, "boots").exists())
      }
    }
  }

  // ---------------- 图 ----------------

  private fun pages(tag: String, big: Boolean) {
    show(Route.NewSystem)
    draw("$tag-new")
    draw("$tag-new-all", if (big) 2600 else 1500)
    tap("屏幕")
    draw("$tag-new-open", if (big) 4200 else 2300)
    AppState.sheet = null
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    draw("$tag-set-off", if (big) 5000 else 2600)
    boot()
    show(Route.Detail(c.id), Route.VmSettings(c.id))
    pick("处理器", "2 核")
    pick("内存", "2 GB")
    draw("$tag-set-wait")
    pick("分辨率", "1080p")
    draw("$tag-set-reopen", if (big) 5000 else 2600)
    show(Route.Detail(c.id))
    draw("$tag-detail")
    draw("$tag-detail-all", if (big) 2600 else 1500)
    show(Route.Trouble(c.id))
    draw("$tag-trouble")
    show(Route.Log(c.id))
    draw("$tag-logs")
    show(Route.DeviceInfo(c.id))
    draw("$tag-info")
    show(Route.AppSettings)
    draw("$tag-app-settings", if (big) 2600 else 1400)
  }

  @Test fun shotsLight() = pages("light", false)

  @Test @Config(qualifiers = "+night") fun shotsDark() = pages("dark", false)

  @Test @Config(fontScale = 1.6f) fun shotsBig() = pages("big", true)
}
