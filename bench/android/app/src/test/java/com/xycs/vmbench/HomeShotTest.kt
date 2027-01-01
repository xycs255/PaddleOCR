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

/** 首页的每一种样子、对话框、各种组件（样稿 NHome、NHomeDark、EHome）。图在 app/build/ui-shots/home-*.png、kit-*.png，和样稿一样 390×844 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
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
    vm("备用机", 9000).apply { lastRun = 0; save() }
    // 都关着：停在最近用过的那台
    var t = page()
    draw("home-$tag-idle")
    has(t, "主力机", "Android 14 · 已关机", "开机", "管理主力机", "切换到测试机")
    assertFalse("关着没有电源、没有统计", t.contains("电源") || t.contains("处理器"))
    // 开着、没在用
    run(main)
    engine.cpuPct = 18
    engine.rssMb = 3174
    main.memMb = 5120
    t = page()
    Readings.setForTest(Reading())
    for (i in 0 until 12) {  // 图要几个点才画得出来
      engine.cpuPct = intArrayOf(12, 18, 15, 31, 22, 40, 26, 19)[i % 8]
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
    }
    engine.cpuPct = 18
    page()
    Readings.setForTest(Reading())
    draw("home-$tag-quiet")
    has(t, "Android 14 · 运行中", "打开", "打开主力机", "电源", "处理器 18%", "内存 3.1 / 5 GB")
    assertFalse(t, t.contains("正在使用"))
    // 在用
    val since = System.currentTimeMillis() - 200_000
    Readings.setForTest(Reading(LocRead.Coarse, locSince = since))
    t = nodes().map(::words).joinToString("\n")
    draw("home-$tag-reading")
    has(t, "正在使用位置", "3 分钟")
    Readings.setForTest(Reading(LocRead.Fine, true, locSince = since, cameraSince = since))
    has(nodes().map(::words).joinToString("\n"), "正在使用位置和相机")
    Readings.setForTest(Reading(LocRead.Fine, true, true, since, since, since))
    draw("home-$tag-reading3")
    has(nodes().map(::words).joinToString("\n"), "正在使用位置、相机和传感器")
    tap("正在使用位置、相机和传感器")
    assertEquals("去隐私权限", Route.Privacy(main.id), AppState.top)
    AppState.reset()
    // 另一台：滑过去，点开机先问
    Readings.setForTest(Reading())
    tap("切换到测试机")
    t = page()
    draw("home-$tag-other")
    has(t, "测试机", "已关机", "管理测试机", "切换到主力机")
    tap("开机")
    has(AppState.dialog!!.title, "关闭主力机并开启测试机？")
    draw("home-$tag-switch")
    AppState.dialog = null
    tap("切换到主力机")
    tap("电源")
    assertEquals("主力机", AppState.sheet!!.title)
    draw("home-$tag-power")
    AppState.sheet = null
    idle()
    tap("更多")
    has(nodes().map(::words).joinToString("\n"), "虚拟机详情", "隐私权限", "虚拟机设置", "快照", "文件", "故障排查", "重命名")
    draw("home-$tag-more")
    AppState.sheet = null
    idle()
    // 点进去
    tap("打开主力机")
    assertEquals(Route.Screen(main.id), AppState.top)
    AppState.reset()
    tap("Android 14 · 运行中")
    assertEquals(Route.Detail(main.id), AppState.top)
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
    has(t, "正在开机", "查看进度")
    tap("停止开机")  // 按钮叫什么，问的就是什么
    has(AppState.dialog!!.title, "停止开机？")
    draw("home-$tag-stopboot")
    AppState.dialog = null
    // 正在关机
    run(main)
    set("shuttingDown", true)
    t = page()
    draw("home-$tag-stopping")
    has(t, "正在关机", "强制停止")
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
    has(t, "开机失败", "查看原因")
    engine.stage = VmEngine.DONE
    has(page(), "意外停止")
    engine.level = 0
    engine.current = null
    // 名字很长、没开过机
    main.name = "我的虚拟手机二号工作专用 Pixel 9 Pro XL"
    main.lastRun = 0
    test.lastRun = 0
    main.save()
    test.save()
    AppState.reset(Route.Library)
    idle()
    AppState.reset()
    has(page(), "未开过机")
    run(main)
    page()
    draw("home-$tag-long")
    close()
  }

  @Test fun light() = states("light")

  @Test @Config(qualifiers = "+night") fun dark() = states("dark")

  @Test @Config(fontScale = 1.5f) fun bigFont() = states("big")

  private fun one(name: String) {
    open()
    val main = vm("主力机", 60)
    vm("测试机", 3000)
    run(main)
    engine.cpuPct = 18
    engine.rssMb = 3174
    main.memMb = 5120
    page()
    val since = System.currentTimeMillis() - 3_900_000
    Readings.setForTest(Reading(LocRead.Coarse, true, true, since, since, since))
    draw(name)
    close()
  }

  @Test @Config(qualifiers = "+w320dp-h640dp-xhdpi") fun narrow() = one("home-narrow")

  @Test @Config(qualifiers = "+w320dp-h640dp-xhdpi", fontScale = 1.5f) fun narrowBig() = one("home-narrow-big")

  @Test @Config(qualifiers = "+w844dp-h390dp-land-xhdpi") fun landscape() = one("home-land")

  @Test @Config(qualifiers = "+en-w390dp-h844dp-xhdpi") fun english() {
    one("home-en")
    open()
    val t = page()
    has(t, "No virtual machines", "New VM", "Phones", "Systems", "Settings")
    close()
  }

  @Test fun notices() {
    open()
    // 一台都没有
    var t = page()
    draw("home-empty")
    has(t, "没有虚拟机", "新建虚拟机", "使用入门")
    vm("主力机", 60)
    File(RuntimeEnvironment.getApplication().filesDir, "android14").deleteRecursively()
    t = page()
    draw("home-noimage")
    has(t, "未下载系统镜像", "下载")
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 312L shl 20
    engine.dlTotal = AndroidImage.ZIP_SIZE
    t = page()
    draw("home-download")
    has(t, "Android 14 原版", "312 / 672 MB", "取消下载", "暂停下载")
    engine.downloading = false
    engine.dlDone = 0
    close()
  }

  /** 渲染器库没起来 / 太旧，问不到它在用什么：照实写，不能让人以为没在用 */
  @Test fun rendererTooOldToTell() {
    open()
    val c = vm("主力机", 60)
    run(c)
    VmGfx.setForTest(null, null)
    has(page(), "无法获知是否正在使用位置、相机和传感器")
    AppState.reset(Route.Privacy(c.id))
    has(page(), "无法获知是否正在使用位置、相机和传感器")
    VmGfx.setForTest(0, "")
    AppState.reset()
    assertFalse(page().contains("无法获知"))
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
    val m = homeModel(store.list(), HomeFacts.now)
    engine.cpuPct = 77
    engine.rssMb = 1234
    engine.post("随便一行日志")
    AppState.refresh()
    assertEquals(m, homeModel(store.list(), HomeFacts.now))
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
    assertEquals("没选过的是蓝", ACCENT_BLUE, AccentState.saved(p.edit().clear().let { it.commit(); p }))
    assertEquals(listOf(1, 2, 1, 1), (0..3).map(::was))  // 更早的紫、琥珀、蓝都是蓝，薄荷绿是青
    p.edit().putInt("accentColor", 3).commit()
    assertEquals(3, AccentState.saved(p))
    assertNull(AppState.dialog)
  }
}
