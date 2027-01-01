package com.xycs.vmbench

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomSamples
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.time.Duration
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 导入系统页里厂商刷机包的那些样子：每种状态画出来看（app/build/ui-shots，rom- 开头），再从入口点进去走一遍 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class RomCheckShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @get:org.junit.Rule val dir = org.junit.rules.TemporaryFolder()
  private lateinit var ctl: ActivityController<VmActivity>
  private val root: View get() = ctl.get().window.decorView
  private val s get() = engine.rom
  private val uri = Uri.parse("content://x/1")

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    AppState.dialog = null
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    s.files = Files()
    Importing.clear()
  }

  @After fun tearDown() {
    s.cancel()
    pump { !s.busy() }
    AppState.dialog = null
    AppState.setTheme(0)
    VmStore.disk = VmStore.Disk()
  }

  /** 名字、怎么打开；不给就是「不能随机读」 */
  private open class Files(val file: File? = null) : RomScan.Files {
    override fun seek(u: Uri, c: CancellationSignal): FileInputStream? = file?.let { FileInputStream(it) }
    override fun stream(u: Uri, c: CancellationSignal): InputStream? = file?.let { FileInputStream(it) }
    override fun name(u: Uri, c: CancellationSignal) = "OnePlus12Oxygen_14.0.0.zip"
    override fun size(u: Uri, c: CancellationSignal) = -1L
    override fun avail() = 5000L
  }

  private fun set(o: Any, f: String, v: Any?) = o.javaClass.getDeclaredField(f).apply { isAccessible = true }.set(o, v)

  private fun pump(ok: () -> Boolean) {
    val end = System.nanoTime() + 60_000_000_000L
    while (!ok()) {
      assertTrue("等太久", System.nanoTime() < end)
      Thread.sleep(5)
      shadowOf(Looper.getMainLooper()).idle()
    }
  }

  private fun lay(h: Int) {
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, h)
  }

  private fun idle(h: Int) {
    AppState.refresh()
    lay(h)
    repeat(4) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    lay(h + 2)  // 高度不变系统就不重新量，列表里新加的几行出不来
    lay(h)
  }

  private fun shot(name: String, tall: Int = 844) {
    idle(tall * 2)
    val b = Bitmap.createBitmap(780, tall * 2, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "rom-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<SemanticsNode> {
    idle(16000)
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

  private fun words(n: SemanticsNode) = n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.joinToString(" ") { it.text } ?: ""

  private fun page() = nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")

  private fun button(text: String): SemanticsNode {
    var n: SemanticsNode? = nodes().lastOrNull { words(it) == text } ?: throw AssertionError("没有「$text」：\n" + page())
    while (n != null && SemanticsActions.OnClick !in n.config) n = n.parent
    return n!!
  }

  /** 展开「查了什么」，再点「看细节」 */
  private fun report() {
    tap(nodes().map(::words).first { it.startsWith("查完了，") || it == "查了什么" })
  }

  private fun go() = nodes().map(::words).first { it.startsWith("导入，占 ") }

  private fun tap(text: String) {
    button(text).config[SemanticsActions.OnClick].action!!()
    idle(16000)
  }

  private fun show(r: RomReport?, err: String? = null, copy: Boolean = false) {
    Importing.clear()
    set(s, "report", r)
    set(s, "error", err)
    set(s, "canCopy", copy)
    set(s, "name", "OnePlus12Oxygen_14.0.0.zip")
    AppState.reset(Route.Library, Route.Import)
  }

  /** 没查成时能把原因复制出来；取消了、查成了就没有这个按钮 */
  @Test fun theReasonCanBeCopied() {
    var copied = ""
    val old = AppState.host
    AppState.host = object : Host by old {
      override fun copy(text: String) { copied = text }
    }
    try {
      show(null, "这是增量包，只装着和旧版本不同的地方")
      set(s, "errorText", "==ROM 检查==\n没查成：这是增量包")
      AppState.reset(Route.Library, Route.Import)
      shot("9-failed", 1000)
      page().let { assertTrue(it, it.contains("这个包不能导入") && it.contains("你的文件没有动过") && it.contains("换一个文件") && it.contains("去下载系统")) }
      tap("复制原因")
      assertEquals("==ROM 检查==\n没查成：这是增量包", copied)
      set(s, "errorText", null)
      AppState.reset(Route.Library, Route.Import)
      assertTrue(nodes().none { words(it) == "复制原因" })
    } finally {
      AppState.host = old
    }
  }

  private fun notices(t: String) = RomReport.NOTICES.forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) }

  @Test fun shots() {
    AppState.reset(Route.Library)
    shot("0-library", 1100)
    AppState.reset(Route.Library, Route.Import)
    shot("1-pick", 1000)
    show(null, "这个文件不能随机读。请先把它存到手机里再选", true)
    shot("2-pipe", 1100)
    notices(page())
    for (r in RomReport.Result.entries) {
      show(RomSamples.refused(RomSamples.report(r), if (r == RomReport.Result.YELLOW || r == RomReport.Result.GREEN) null else "补不了"))
      shot("3-" + r.name.lowercase(), 1100)
      page().let {
        notices(it)
        assertFalse("细节先收着：\n$it", it.contains("检查结果：") || it.contains("用不到的："))
        val can = r == RomReport.Result.YELLOW || r == RomReport.Result.GREEN
        assertEquals(it, can, it.contains("可以导入") && it.contains("导入，占 "))
        assertEquals(it, !can, it.contains("这个包不能导入") && it.contains("补不了。"))
        // 查完停在这里，不自己导入
        if (can) assertTrue(it, it.contains("等你点") && it.indexOf(RomReport.NOTICES.last()) < it.indexOf("导入，占 "))
      }
      assertFalse(engine.romImport.active)
      report()
      if (r == RomReport.Result.YELLOW) shot("3-yellow-open", 1900)
      tap("看细节")
      if (r != RomReport.Result.GREEN) shot("3-" + r.name.lowercase() + "-all", 4200)
      val t = page()
      notices(t)
      assertTrue(t, t.contains("收起细节"))
      assertTrue(t, t.contains(r.label))
      if (r == RomReport.Result.RED) assertTrue(t, t.contains("现在补不了：SELinux 版本映射"))
      if (r == RomReport.Result.YELLOW) assertTrue(t, t.contains("要处理：一崩就重启的程序、VNDK"))
      assertEquals(t, r == RomReport.Result.UNKNOWN, t.contains(RomReport.NOT_MISSING))
      assertEquals(t, r == RomReport.Result.UNKNOWN, t.contains("不认识的：odd"))
      assertFalse(t, t.contains("能不能开机\n") || t.contains("只差") || t.contains("都知道怎么补"))
    }
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), null))
    report()
    tap("框架里提到的厂商接口")
    tap("VNDK（给 vendor 用的库）")
    page().let { assertTrue(it, it.contains("com.android.vndk.v34") && it.contains("App 会自己处理") && it.contains("开机才知道") && !it.contains("处理不了")) }
    shot("4-open", 2600)
    tap("看细节")
    tap("一共 ${engine.rom.report!!.slot().fixes(engine.lean(), false).size} 处")
    page().let { assertTrue(it, it.contains("把 media.settings.xml 清空") && it.contains("这一系都要。相机录像的配置")) }
    shot("4-fixes", 12000)
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), null))
    AppState.setTheme(2)
    shot("5-dark", 1500)
    AppState.setTheme(0)
    RuntimeEnvironment.setFontScale(1.6f)
    AppState.reset(Route.Library)
    ctl.configurationChange(Configuration(ctl.get().resources.configuration))
    show(RomSamples.refused(RomSamples.report(RomReport.Result.RED), "现在只能导入 OTA 完整包（里面有 payload.bin）"))
    shot("6-bigfont", 1800)
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), null))
    shot("6-bigfont-ready", 1900)
  }

  /** 从系统页点进去、选文件、认出来、查完；页面开着的时候进度会动 */
  @Test fun pickRunAndCopy() {
    val f = File(dir.root, "a.zip").apply { writeBytes(RomSamples.ota()) }
    val gate = java.util.concurrent.Semaphore(0)
    s.files = object : Files(f) {
      override fun seek(u: Uri, c: CancellationSignal): FileInputStream? {
        gate.acquire()
        return super.seek(u, c)
      }
    }
    var copied = ""
    var mimes: Array<String>? = null
    val h = AppState.host
    AppState.host = object : Host by h {
      override fun pick(mimes_: Array<String>, cb: (Uri) -> Unit) {
        mimes = mimes_
        cb(uri)
      }
      override fun copy(text: String) { copied = text }
    }
    try {
      AppState.reset(Route.Library)
      tap("选一个文件")
      assertEquals(Route.Import, AppState.top)
      assertEquals("*/*", mimes!!.single())
      pump { Importing.name.isNotEmpty() }  // 文件名是在后台线程里问的
      page().let { t -> assertTrue(t, t.contains("正在认是哪种文件") && t.contains("OnePlus12Oxygen") && t.contains("取消") && !t.contains("选一个文件")) }
      shot("7-looking")
      gate.release()  // 认出来是刷机包：自己接着查
      pump { s.busy() }
      page().let { t ->
        assertTrue(t, t.contains("认出来了：厂商刷机包") && t.contains("检查缺不缺东西") && t.contains("正在打开文件") && t.contains("取消"))
        notices(t)
      }
      shot("7-opening")
      // 离开、转屏、切到后台、界面被系统重建：都接着查
      AppState.reset(Route.DevGroup(DevPart.Test))
      page().let { assertTrue(it, it.contains("正在测试…")) }
      AppState.reset(Route.Library)
      page().let { assertTrue(it, it.contains("正在检查刷机包…") && it.contains("去看看") && !it.contains("选一个文件")) }
      shot("7-library", 1100)
      ctl.configurationChange(Configuration(ctl.get().resources.configuration).apply { orientation = Configuration.ORIENTATION_LANDSCAPE })
      ctl.pause().stop()
      assertTrue(s.busy())
      gate.release()
      pump { !s.busy() }
      ctl.start().resume()
      AppState.reset(Route.Library)
      page().let { assertTrue(it, it.contains("刚才的没导入成") && it.contains("选一个文件")) }
      tap("刚才的没导入成")
      page().let { t ->
        assertTrue(t, t.contains("这个包不能导入") && t.contains("换一个文件"))
        notices(t)
      }
      AppState.reset(Route.Library)
      page().let { assertFalse(it, it.contains("刚才的没导入成")) }  // 看过了
      ctl.recreate()
      AppState.host = object : Host by ctl.get() {
        override fun copy(text: String) { copied = text }
      }
      AppState.reset(Route.Library, Route.Import)
      report()
      assertTrue(page().contains("App 会自己处理"))
      tap("复制检查报告")
      assertTrue(copied, copied.startsWith("==ROM 检查==") && copied.contains("PKX110") && !copied.contains("OnePlus12Oxygen"))
    } finally {
      gate.release(100)
      AppState.host = ctl.get()
    }
  }

  /** 不能随机读：先问，再复制；查着的时候画出进度，取消按得动 */
  @Test fun copyFirstAndCancel() {
    AppState.reset(Route.Library, Route.Import)
    var stop = false
    s.files = object : Files() {
      override fun size(u: Uri, c: CancellationSignal) = 6L shl 30
      override fun stream(u: Uri, c: CancellationSignal) = object : InputStream() {
        private var left = 40
        override fun read() = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int {
          if (left-- > 0) return len
          while (!s.stopping && !stop) Thread.sleep(2)
          return 1
        }
      }
    }
    assertEquals(null, s.start(uri))
    pump { !s.busy() }
    page().let { assertTrue(it, it.contains("先复制到手机里再查") && it.contains("查完就删")) }
    tap("复制并检查")
    pump { s.done > 32 shl 20 }
    page().let { assertTrue(it, it.contains("已复制") && it.contains("6.0 GB")) }
    shot("8-copying")
    tap("取消")
    stop = true
    pump { !s.busy() }
    page().let { assertTrue(it, it.contains("已取消") && it.contains("选一个文件") && !it.contains("复制并检查")) }
  }

  /** 能导入的：按一下，看得到进度，好了直接去新建；新建那台默认不上网、不装 Root，换回原版又是平常的默认 */
  @Test fun importAndMakeOne() {
    val ota = RomSamples.oplusOta()
    val f = File(dir.root, "b.zip").apply { writeBytes(ota) }
    val hold = java.util.concurrent.CountDownLatch(1)
    s.files = object : Files(f) {
      override fun seek(u: Uri, c: CancellationSignal): FileInputStream? {
        hold.await()
        return super.seek(u, c)
      }
    }
    show(RomSamples.oplusReport(ota))
    set(s, "uri", uri)
    page().let { assertTrue(it, it.contains("可以导入") && it.contains("解开后占") && it.contains("还没在这个机型上开成过，不保证能到桌面") && it.contains("先不导入") && it.contains("换一个文件")) }
    shot("11-import", 1100)
    tap(go())
    assertTrue(engine.romImport.active)
    page().let { assertTrue(it, it.contains("导入时开不了机") && it.contains("取消") && !it.contains("导入，占")) }
    engine.sysWhat = "解开 my_product"
    engine.sysDone = 31
    engine.sysAll = 100
    shot("12-importing", 1100)
    page().let { assertTrue(it, it.contains("31%") && it.contains("解开 my_product")) }
    AppState.reset(Route.Library)
    page().let { assertTrue(it, it.contains("正在导入系统 31%") && it.contains("去看看")) }
    tap("去看看")
    assertEquals(Route.Import, AppState.top)
    tap("取消")
    assertEquals("不导了？", AppState.dialog!!.title)
    AppState.dialog = null
    hold.countDown()
    pump { !engine.romImport.active }
    page().let { assertTrue(it, it.contains("导入好了") && it.contains("默认不上网") && it.contains("第一次开机前会问你一次")) }
    shot("13-imported", 1100)
    tap("用它新建虚拟手机")
    assertEquals(listOf(Route.Home, Route.Library, Route.NewSystem), AppState.stack.toList())  // 退回来是系统页，不是导入页
    val d = AppState.draft
    assertEquals(VmConfig.gsi(engine.romImport.doneId!!), d.system)
    assertFalse(d.net)
    assertEquals(VmConfig.ROOT_NONE, d.root)
    shot("14-new", 1300)
    d.use(VmConfig.STOCK, store)
    assertTrue(d.net)
    assertEquals(VmConfig.ROOT_OFFICIAL, d.root)
    AppState.reset(Route.Library)
    page().let { assertTrue(it, it.contains("厂商的")) }
    // 换系统换到它：和新建时一样，不上网、不装 Root
    val c = store.create("旧的")
    assertTrue(c.net && c.root == VmConfig.ROOT_OFFICIAL)
    switchSystemConfirm(c, VmConfig.gsi(engine.romImport.doneId!!))
    AppState.dialog!!.let { assertTrue(it.toString(), it.message!!.contains("先不让它上网、也不装 Root")) }
    AppState.dialog!!.onConfirm("")
    pump { engine.job == null && c.system != VmConfig.STOCK }
    assertFalse(c.net)
    assertEquals(VmConfig.ROOT_NONE, c.root)
    // 删了：导入页从头来
    val id = engine.romImport.doneId!!
    AppState.dialog = null
    confirmDeleteGsi(GsiEntry(id, "x", "", 0, 0, 0)) {}
    AppState.dialog!!.onConfirm("")
    pump { engine.romImport.doneId == null }
    AppState.reset(Route.Library, Route.Import)
    page().let { assertTrue(it, it.contains("选一个文件") && !it.contains("导入好了")) }
  }

  /** 标准布局的：能导入，写明在手机上走到过哪 */
  @Test fun importStandardLayout() {
    show(RomSamples.standardReport(RomSamples.standardOta()))
    set(s, "uri", uri)
    page().let { assertTrue(it, it.contains("可以导入") && it.contains("在手机上只有魅族 22 的 Flyme（安卓 16）到过桌面，还有不好用的地方，不保证能到桌面") && it.contains("先不导入") && !it.contains("只能导入一加")) }
    shot("17-standard", 1100)
  }

  /** 不能导入的说为什么，能把原因复制出来；没导入成的说原因，能再试 */
  @Test fun importRefusedAndFailed() {
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), "系统这边另有分区 mi_ext（像是小米的布局），怎么挂、怎么叠还没有做"))
    page().let { assertTrue(it, it.contains("这个包不能导入") && it.contains("系统这边另有分区 mi_ext（像是小米的布局），怎么挂、怎么叠还没有做。") && it.contains("复制原因") && !it.contains("导入，占")) }
    shot("16-refused", 1100)
    var copied = ""
    val old = AppState.host
    AppState.host = object : Host by old {
      override fun copy(text: String) { copied = text }
    }
    try {
      tap("复制原因")
    } finally {
      AppState.host = old
    }
    assertTrue(copied, copied.startsWith("==厂商包不能导入==\n原因：系统这边另有分区 mi_ext") && copied.contains("\n— 挂载表\n") && copied.contains("\nApp 版本 ") && !copied.contains("OnePlus12Oxygen"))
    val ota = RomSamples.oplusOta()
    s.files = Files(File(dir.root, "c.zip").apply { writeBytes(RomSamples.ota()) })
    show(RomSamples.oplusReport(ota))
    set(s, "uri", uri)
    tap(go())
    pump { !engine.romImport.active }
    page().let { assertTrue(it, it.contains("不是同一个") && it.contains("你的文件没有动过") && it.contains("再试一次")) }
    shot("15-import-failed", 1100)
    show(RomSamples.oplusReport(ota))  // 又查了一次：上次没导入成和它没关系
    page().let { assertTrue(it, !it.contains("没导入成") && it.contains("导入，占 ")) }
  }

  /** 虚拟机开着：能看结果，按钮是「关掉X」；正在关的时候按不动；关了就是「导入」 */
  @Test fun turnItOffFirst() {
    val ota = RomSamples.oplusOta()
    show(RomSamples.oplusReport(ota))
    set(s, "uri", uri)
    val c = store.create("主力机")
    engine.current = c
    set(engine, "busy", true)
    page().let { assertTrue(it, it.contains("导入要占满手机几分钟，先把主力机关掉。") && it.contains("关掉主力机") && !it.contains("导入，占 ")) }
    shot("17-turn-off", 1100)
    tap("关掉主力机")
    assertNotNull(AppState.dialog)
    AppState.dialog = null
    engine.shuttingDown = true
    page().let { assertTrue(it, it.contains("正在关机…")) }
    engine.shuttingDown = false
    set(engine, "busy", false)
    pump { page().contains("导入，占 ") }
    VmStore.disk = object : VmStore.Disk() {
      override fun free(d: File) = 0L
    }
    pump { SemanticsProperties.Disabled in button(go()).config }
    page().let { assertTrue(it, it.contains("空间")) }
    shot("18-no-space", 1100)
  }

  /** 虚拟机开着、手机内存不够：按钮是灰的，写着原因；App 重开以后上次的结果还在 */
  @Test fun whyNotAndLastResult() {
    set(engine, "busy", true)
    s.files = object : Files() {
      override fun avail() = 300L
    }
    AppState.reset(Route.Library, Route.Import)
    assertTrue(page().contains("虚拟机开着也能选、能查"))
    val f = File(dir.root, "d.zip").apply { writeBytes(RomSamples.ota()) }
    s.files = object : Files(f) {
      override fun avail() = 300L
    }
    Importing.start(uri, null)
    pump { !Importing.looking }
    pump { page().contains("只剩 300 MB") }
    assertTrue(SemanticsProperties.Disabled in button("开始检查").config)
    shot("9-vm-on", 1000)
    s.files = Files(f)
    pump { SemanticsProperties.Disabled !in button("开始检查").config }
    tap("开始检查")
    pump { !s.busy() }
    assertTrue(page().contains("这个包不能导入"))
    set(engine, "busy", false)
    Importing.clear()
    File(engine.store.ctx.filesDir, RomScan.FILE).writeText(s.copyText(RomSamples.report(RomReport.Result.YELLOW)))
    AppState.reset(Route.Library)
    page()
    AppState.reset(Route.Library, Route.Import)
    page().let { assertTrue(it, it.contains("上次查的结果") && !it.contains("==ROM 检查==")) }
    tap("上次查的结果")
    page().let { assertTrue(it, it.contains("==ROM 检查==") && it.contains("复制检查报告")) }
    shot("10-last", 1500)
    File(engine.store.ctx.filesDir, RomScan.FILE).writeText(RomScan.HALF)
    AppState.reset(Route.Library)
    page()
    AppState.reset(Route.Library, Route.Import)
    page().let { assertTrue(it, it.contains("上次查到一半")) }
    assertFalse(engine.working())
    assertNotNull(s.last())
  }
}
