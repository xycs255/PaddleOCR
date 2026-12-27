package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** 首页的每一种样子、对话框、各种组件（v147 样稿 FHome、FHomeQuiet、FHomeIdle、FHomeSwitch）。图在 app/build/ui-shots/home-*.png、kit-*.png，和样稿一样 390×844 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w390dp-h844dp-xhdpi")
class HomeShotTest {
  @get:org.junit.Rule val vmDone = VmDone()
  @org.junit.Before fun compose() = freshCompose()

  private lateinit var a: VmActivity
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private val root: View get() = a.window.decorView

  private fun idle() = repeat(4) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  private fun open() {
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    // 「开机」要能点：有内核
    val lib = File(RuntimeEnvironment.getApplication().filesDir, "lib").apply { mkdirs() }
    RuntimeEnvironment.getApplication().applicationInfo.nativeLibraryDir = lib.path
    File(lib, "libumlandroid.so").createNewFile()
    AppState.reset()
  }

  private fun close() {
    AppState.dialog = null
    set("vm", null)
    engine.current = null
    engine.busy = false
    engine.level = 0
    ctl.pause().stop().destroy()
    idle()
    VmGfx.setForTest(null, null)
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private val process = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  private fun vm(name: String, last: Long): VmConfig = store.create(name).apply {
    lastRun = System.currentTimeMillis() - last * 60_000
    location = DevHub.FUZZY
    camera = CamHub.PICTURE
    save()
  }

  private fun run(c: VmConfig, stage: Int = VmEngine.DONE) {
    set("vm", process)
    engine.current = c
    engine.stage = stage
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.level = if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
    if (stage == VmEngine.DONE) PhoneStill.put(c.id + "@" + engine.startedAt, desktop())
  }

  /** 编的桌面 */
  private fun desktop() = Bitmap.createBitmap(360, 800, Bitmap.Config.ARGB_8888).apply {
    val k = Canvas(this)
    k.drawColor(0xFF1B5560.toInt())
    val p = android.graphics.Paint(1)
    for (i in 0 until 16) {
      p.color = intArrayOf(0xFF5B8DEF.toInt(), 0xFF3FBF8F.toInt(), 0xFFF2F2F2.toInt(), 0xFFE66D6D.toInt())[i % 4]
      k.drawRoundRect(30f + i % 4 * 80, 360f + i / 4 * 100, 85f + i % 4 * 80, 415f + i / 4 * 100, 14f, 14f, p)
    }
  }.asImageBitmap()

  private fun draw(name: String) {
    idle()
    val m = a.resources.configuration
    val w = m.screenWidthDp * 2
    val h = m.screenHeightDp * 2
    fun lay(v: View, hs: Int) {
      v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, hs))
      v.layout(0, 0, w, v.measuredHeight)
    }
    lay(root, View.MeasureSpec.EXACTLY)
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val k = Canvas(b)
    root.draw(k)
    if (AppState.dialog != null) {
      val v = ShadowDialog.getLatestDialog().window!!.decorView
      lay(v, View.MeasureSpec.AT_MOST)
      k.drawColor(0x800B0C0F.toInt())
      k.translate(0f, (h - v.height) / 2f)
      v.draw(k)
    }
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<androidx.compose.ui.semantics.SemanticsNode> {
    idle()
    // 页面是 LazyColumn，窗口外的行不画：按一张很高的纸排，全都读得到
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(5000, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, 5000)
    val out = ArrayList<androidx.compose.ui.semantics.SemanticsNode>()
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::roots)
    return out
  }

  private fun words(n: androidx.compose.ui.semantics.SemanticsNode): String =
    ((n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()) +
      (n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription) { null } ?: emptyList())).joinToString(" ")

  private fun page(): String {
    AppState.refresh()
    return nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")
  }

  private fun tap(text: String) {
    var n: androidx.compose.ui.semantics.SemanticsNode? = nodes().last { words(it) == text }
    while (n != null && !n.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick)) n = n.parent
    n!!.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!()
    idle()
  }

  private fun has(t: String, vararg w: String) = w.forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) }

  private fun states(tag: String) {
    open()
    val main = vm("主力机", 60)
    draw("home-$tag-one")
    val test = vm("测试机", 3000)
    // 都关着
    var t = page()
    draw("home-$tag-idle")
    has(t, "两台都关着，什么都没在读", "已关机", "开机", "开测试机", "Android 14 · 已关机", "改权限")
    // 开着、没在读
    run(main)
    t = page()
    Readings.setForTest(Reading())
    draw("home-$tag-quiet")
    has(t, "主力机开着，现在没在读你的位置", "运行中", "进入手机", "关机", "关掉主力机，换到测试机", "大概", "图片代替")
    assertFalse(t, t.contains("使用中"))
    // 在读
    Readings.setForTest(Reading(LocRead.Coarse))
    t = nodes().map(::words).joinToString("\n")
    draw("home-$tag-reading")
    has(t, "主力机正在读取你的大概位置", "定位 · 使用中")
    Readings.setForTest(Reading(LocRead.Fine, true))
    draw("home-$tag-reading2")
    Readings.setForTest(Reading(LocRead.Fine, true, true))
    draw("home-$tag-reading3")
    Readings.setForTest(Reading(LocRead.Coarse))
    tap("关掉主力机，换到测试机")
    has(AppState.dialog!!.title, "关掉主力机，开测试机？")
    draw("home-$tag-switch")
    AppState.dialog = null
    tap("重启或关机")
    assertEquals("主力机", AppState.sheet!!.title)
    draw("home-$tag-power")
    AppState.sheet = null
    Readings.setForTest(Reading())
    // 点进去
    tap("进入主力机")
    assertEquals(Route.Screen(main.id), AppState.top)
    AppState.reset()
    tap("改权限")
    assertEquals(Route.Privacy(main.id), AppState.top)
    AppState.reset()
    // 防截屏
    main.noCapture = true
    page()
    draw("home-$tag-locked")
    main.noCapture = false
    // 开机中
    run(main, 3)
    t = page()
    draw("home-$tag-booting")
    has(t, "主力机正在开机，现在什么都没在读", "开机中", "看进度")
    tap("停止开机")  // 按钮叫什么，问的就是什么
    has(AppState.dialog!!.title, "停止开机？")
    draw("home-$tag-stopboot")
    AppState.dialog = null
    // 正在关机
    run(main)
    set("shuttingDown", true)
    t = page()
    draw("home-$tag-stopping")
    has(t, "主力机正在关机", "正在关机…", "强制停止")
    assertTrue("最后一张还留着", PhoneStill.of(stillKey(main)) != null)
    PhoneStill.clear()
    draw("home-$tag-stopping-none")
    set("shuttingDown", false)
    // 没开起来
    run(main, 6)
    set("vm", null)
    engine.level = VmEngine.ERR
    t = page()
    draw("home-$tag-failed")
    has(t, "没开起来", "看原因")
    assertFalse(t, t.contains("开机失败"))
    engine.stage = VmEngine.DONE
    has(page(), "意外停止")
    draw("home-$tag-crashed")
    engine.level = 0
    engine.current = null
    // 名字很长、台数多
    main.name = "我的虚拟手机二号工作专用"
    vm("Pixel 9 Pro XL 测试", 9000)
    vm("第四台", 9000).apply { lastRun = 0; save() }
    t = page()
    draw("home-$tag-many")
    has(t, "4 台都关着，", "还没开过机")
    run(main)
    page()
    draw("home-$tag-long")
    close()
  }

  @Test fun light() = states("light")

  @Test @Config(qualifiers = "+night") fun dark() = states("dark")

  @Test @Config(fontScale = 1.5f) fun bigFont() = states("big")

  @Test @Config(qualifiers = "w340dp-h720dp-xhdpi") fun narrow() {
    open()
    val main = vm("主力机", 60)
    vm("测试机", 3000)
    run(main)
    page()
    Readings.setForTest(Reading(LocRead.Coarse))
    draw("home-narrow")
    close()
  }

  @Test fun notices() {
    open()
    // 一台都没有
    var t = page()
    draw("home-empty")
    has(t, "还没有虚拟手机", "新建虚拟手机")
    vm("主力机", 60)
    File(RuntimeEnvironment.getApplication().filesDir, "android14").deleteRecursively()
    t = page()
    draw("home-noimage")
    has(t, "还没下载系统镜像", "下载")
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 312L shl 20
    engine.dlTotal = AndroidImage.ZIP_SIZE
    t = page()
    draw("home-download")
    has(t, "Android 14 原版", "正在下载", "取消", "暂停")
    engine.downloading = false
    engine.dlDone = 0
    close()
  }

  @Test fun rendererTooOldToTell() {
    open()
    val c = vm("主力机", 60)
    run(c)
    VmGfx.setForTest(null, null)  // 渲染器库没起来 / 太旧
    has(page(), "暂时看不到它在读什么")
    run(c, 3)
    page().let { assertTrue(it, it.contains("主力机正在开机，暂时看不到它在读什么") && !it.contains("没在读")) }
    // 进程还没起来：肯定没在读
    set("vm", null)
    engine.busy = true
    has(page(), "主力机正在开机，现在什么都没在读")
    close()
  }

  /** 静态画面：刚接上是黑的先快取几次，真黑着就认了，不一直快下去 */
  @Test fun theStillPictureIsNotChased() {
    fun follow(key: String, sec: Long, grab: (Boolean) -> androidx.compose.ui.graphics.ImageBitmap?): List<Boolean> {
      val asked = ArrayList<Boolean>()
      val on = kotlinx.coroutines.MainScope()
      on.launch { PhoneStill.follow(key) { dark -> asked += dark; grab(dark) } }
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(sec))
      on.cancel()
      return asked
    }
    val pic = desktop()
    // 一直取不到（别的窗口占着）：3 次以后 20 秒一次
    assertEquals(listOf(false, false, true, true, true), follow("a", 50) { null })
    // 一直是黑的：第三次就要了，还是 20 秒一次
    assertEquals(4, follow("b", 30) { if (it) pic else null }.size)
    assertTrue(PhoneStill.of("b") != null)
    // 一开始就有：20 秒一次；后来黑了也照实画
    assertEquals(listOf(false, true, true), follow("c", 50) { pic })
  }

  /** 关机、换一台、打开防截屏以后，上一次的画面不留在内存里 */
  @Test fun theStillPictureIsDropped() {
    open()
    val c = vm("主力机", 60)
    run(c)
    val key = stillKey(c)
    page()
    assertTrue(PhoneStill.of(key) != null)
    AppState.go(Route.Privacy(c.id))  // 不在首页也一样
    c.noCapture = true
    assertEquals("", stillKey(c))
    AppState.refresh()
    assertNull(PhoneStill.of(key))
    c.noCapture = false
    run(c)
    AppState.refresh()
    assertTrue(PhoneStill.of(stillKey(c)) != null)
    val last = stillKey(c)
    set("vm", null)
    AppState.refresh()
    assertNull(PhoneStill.of(last))
    close()
  }

  /** 引擎一直在说话，内容没变：首页不重画（同一个模型） */
  @Test fun sameThingsSameModel() {
    open()
    val main = vm("主力机", 60)
    run(main)
    page()
    val m = homeModel(store.list(), HomeFacts.now, Readings.now)
    engine.cpuPct = 77
    engine.rssMb = 1234
    engine.post("随便一行日志")
    AppState.refresh()
    assertEquals(m, homeModel(store.list(), HomeFacts.now, Readings.now))
    close()
  }

  @Composable private fun Kit() {
    val p = LocalPal.current
    Column(Modifier.fillMaxSize().background(p.bg).verticalScroll(rememberScrollState())) {
      BackHeader("隐私权限", sub = "它能看到什么，你说了算", who = "主力机")
      Column(Modifier.padding(horizontal = Dim.Edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ReadingBar("正在读取你的大概位置", "10:21 开始", Ic.Location, "关掉定位" to {})
        ReadingBar("现在没在读你的位置", "问起定位，只会拿到你选的地方")
        OptionGroup(listOf(Option("关闭", "拿不到"), Option("指定位置", "你选的地方"), Option("大概", "知道哪一片"), Option("真实", "准确位置")), 2, {}, label = "定位")
        OptionGroup(listOf(Option("关闭", "拿不到，不能自动转屏"), Option("真实", "知道转动和晃动")), 0, {})
        SegTabs(listOf("跟随系统", "浅色", "深色"), 0, {})
      }
      SectionTitle("相机", icon = Ic.Camera)
      ListGroup {
        ListRow("隐私权限", "定位 大概 · 相机 图片代替", icon = Ic.Eye, chevron = true, onClick = {}, inUse = "定位使用中")
        ListRow("系统", value = "Android 17 原版", icon = Ic.Layers, chevron = true, onClick = {})
        ListRow("快照", value = "先关机", icon = Ic.History, chevron = true, onClick = {}, enabled = false)
        ToggleRow("剪贴板", checked = false, onChange = {}, leading = Ic.Copy, on = "共享", off = "不共享")
        ToggleRow("防截屏", "开着时截不到这个 App", true, {}, leading = Ic.NoCapture, divider = false)
      }
      Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Consequence("刷系统会清空应用和文件", "先拍快照，刷坏了能恢复回来。", danger = true)
        SegmentBar(6, 4, 4, failedAt = 4, desc = "停在第 5 步，共 6 步")
        ProgressBar(0.4f)
        Row {
          ToolButton(Ic.Grid, "装应用", {}, Modifier.weight(1f))
          ToolButton(Ic.StopRecord, "停止 01:24", {}, Modifier.weight(1f), active = true)
          ToolButton(Ic.Share, "传文件", {}, Modifier.weight(1f), on = true)
          ToolButton(Ic.Camera, "截图", {}, Modifier.weight(1f), enabled = false)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
          PillButton("关机并解锁", {}, Modifier.weight(1f), PillKind.Danger)
          PillButton("先导出备份", {}, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
          PillButton("重启", {}, Modifier.weight(1f), PillKind.Secondary)
          PillButton("关机", {}, Modifier.weight(1f), PillKind.Quit)
          PillButton("换到这台", {}, kind = PillKind.Outline)
        }
        PillButton("创建", {}, Modifier.fillMaxWidth(), enabled = false)
      }
    }
  }

  private fun kit(tag: String) {
    open()
    val dark = a.resources.configuration.uiMode and 0x30 == 0x20
    a.setContent { AppTheme(dark) { Kit() } }
    draw("kit-$tag")
    a.setContent {
      AppTheme(dark) {
        Column(Modifier.fillMaxSize().background(LocalPal.current.bg)) {
          PhoneBar()
          Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { for (f in PhoneFace.entries) PhonePicture(f, 60.dp + 1.dp, step = 3, still = desktop()) }
          Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { for (f in PhoneFace.entries) PhonePicture(f, 28.dp, step = 3, still = desktop()) }
          VmCard("测试机", "Android 14 · 已关机", PhoneFace.Off, {}, "换到这台", {}, modifier = Modifier.padding(horizontal = 20.dp))
          StepItem(StepState.Done, 1, "启动内核")
          StepItem(StepState.Current, 2, "启动安卓", "正在做")
          StepItem(StepState.Pending, 3, "打开你的数据", last = true)
          Callout("还没下载系统镜像，下载完才能开机", Tone.Neutral, Ic.Download, CalloutStyle.Box, action = "下载" to {})
          AppCard(Modifier.padding(top = 12.dp)) { Callout("只影响这台", Tone.Warn, Ic.Info) }
          ChoiceCard("KVM", "这台手机用不了", true, {}, modifier = Modifier.padding(top = 12.dp))
        }
      }
    }
    draw("kit-$tag-2")
    AppState.dialog = DialogSpec("恢复到“更新系统之前”？", "现在的应用和文件会被换掉。", "先存一份再恢复", extra = "直接恢复", extraDanger = true)
    a.setContent { AppTheme(dark) { DialogHost() } }
    draw("kit-$tag-dialog3")
    close()
  }

  @Test fun kitLight() = kit("light")

  @Test @Config(qualifiers = "+night") fun kitDark() = kit("dark")

  @Test @Config(fontScale = 1.5f) fun kitBig() = kit("big")

  @Test fun oldAccentsMapped() {
    val p = RuntimeEnvironment.getApplication().getSharedPreferences("acc", 0)
    fun was(i: Int) = AccentState.saved(p.edit().clear().putInt("accent", i).let { it.commit(); p })
    assertEquals(0, AccentState.saved(p.edit().clear().let { it.commit(); p }))
    assertEquals(listOf(0, 2, 0, 1), (0..3).map(::was))  // 琥珀现在专门表示「正在用」，选过它的回到紫
    p.edit().putInt("accentColor", 3).commit()
    assertEquals(3, AccentState.saved(p))
    assertNull(AppState.dialog)
  }
}
