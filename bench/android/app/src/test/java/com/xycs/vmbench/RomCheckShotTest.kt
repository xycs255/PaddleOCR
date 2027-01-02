package com.xycs.vmbench

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.CancellationSignal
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
      pass(0)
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
      pass(200)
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

  private fun go() = nodes().map(::words).first { it.startsWith("导入（占用 ") }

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
      page().let { assertTrue(it, it.contains("无法导入此文件") && it.contains("更换文件") && it.contains("下载系统")) }
      tap("复制错误信息")
      assertEquals("==ROM 检查==\n没查成：这是增量包", copied)
      set(s, "errorText", null)
      AppState.reset(Route.Library, Route.Import)
      assertTrue(nodes().none { words(it) == "复制错误信息" })
    } finally {
      AppState.host = old
    }
  }

  private fun notices(t: String) = listOf("请勿刷入真机", "可能损坏设备并清除数据").forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) }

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
        assertFalse("细节先收着：\n$it", it.contains("分区列表"))
        val can = r == RomReport.Result.YELLOW || r == RomReport.Result.GREEN
        assertEquals(it, can, it.contains("可以导入") && it.contains("导入（占用 "))
        assertEquals(it, !can, it.contains("无法导入此文件"))
        // 查完停在这里，不自己导入
        if (can) assertTrue(it, it.indexOf("可能损坏设备并清除数据") < it.indexOf("导入（占用 "))
      }
      assertFalse(engine.romImport.active)
      tap("全部检查项")
      if (r != RomReport.Result.GREEN) shot("3-" + r.name.lowercase() + "-all", 4200)
      val t = page()
      notices(t)
      assertTrue(t, t.contains("分区列表"))
      if (r == RomReport.Result.RED) assertTrue(t, t.contains("SELinux 版本映射") && t.contains("不支持"))
      if (r == RomReport.Result.YELLOW) assertTrue(t, t.contains("关键服务") && t.contains("VNDK 库列表") && t.contains("需处理"))
      if (r == RomReport.Result.UNKNOWN) assertTrue(t, t.contains("待确认"))
      tap("分区列表")
      assertEquals(r == RomReport.Result.UNKNOWN, page().let { it.contains("odd") && it.contains("未识别") })
    }
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), null))
    tap("全部检查项")
    tap("VNDK 版本")
    page().let { assertTrue(it, it.contains("com.android.vndk.v34") && it.contains("自动处理") && it.contains("开机后确认") && !it.contains("仅支持 64 位")) }
    shot("4-open", 2600)
    page().let { assertTrue(it, it.contains("${engine.rom.report!!.slot().fixes(engine.lean(), false).size} 个")) }
    tap("开机时的更改")
    page().let { assertTrue(it, it.contains("media.settings.xml") && it.contains("清空属性")) }
    shot("4-fixes", 12000)
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), null))
    AppState.setTheme(2)
    shot("5-dark", 1500)
    AppState.setTheme(0)
    RuntimeEnvironment.setFontScale(1.6f)
    AppState.reset(Route.Library)
    ctl.configurationChange(Configuration(ctl.get().resources.configuration))
    show(RomSamples.refused(RomSamples.report(RomReport.Result.RED), "这个系统不是 64 位的（arm64），请换成 arm64 的包"))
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
      override fun pickMany(mimes_: Array<String>, cb: (List<Uri>) -> Unit) {
        mimes = mimes_
        cb(listOf(uri))
      }
      override fun copy(text: String) { copied = text }
    }
    try {
      AppState.reset(Route.Library)
      tap("导入文件")
      assertEquals(Route.Import, AppState.top)
      assertEquals("*/*", mimes!!.single())
      pump { Importing.name.isNotEmpty() }  // 文件名是在后台线程里问的
      page().let { t -> assertTrue(t, t.contains("正在识别文件") && t.contains("OnePlus12Oxygen") && t.contains("取消") && !t.contains("选择文件")) }
      shot("7-looking")
      gate.release()  // 认出来是刷机包：自己接着查
      pump { s.busy() }
      page().let { t ->
        assertTrue(t, t.contains("厂商刷机包") && t.contains("检查兼容性") && t.contains("正在检查") && t.contains("取消"))
        notices(t)
      }
      shot("7-opening")
      // 离开、转屏、切到后台、界面被系统重建：都接着查
      AppState.reset(Route.DevGroup(DevPart.Test))
      page().let { assertTrue(it, it.contains("正在测试")) }
      AppState.reset(Route.Library)
      page().let { assertTrue(it, it.contains("正在检查") && !it.contains("刷机包、系统镜像")) }
      shot("7-library", 1100)
      ctl.configurationChange(Configuration(ctl.get().resources.configuration).apply { orientation = Configuration.ORIENTATION_LANDSCAPE })
      ctl.pause().stop()
      assertTrue(s.busy())
      gate.release()
      pump { !s.busy() }
      ctl.start().resume()
      AppState.reset(Route.Library)
      page().let { assertTrue(it, it.contains("无法导入")) }
      tap("无法导入")
      page().let { t ->
        assertTrue(t, t.contains("无法导入此文件") && t.contains("更换文件"))
        notices(t)
      }
      AppState.reset(Route.Library)
      page().let { assertFalse(it, it.contains("无法导入")) }  // 看过了
      ctl.recreate()
      AppState.host = object : Host by ctl.get() {
        override fun copy(text: String) { copied = text }
      }
      AppState.reset(Route.Library, Route.Import)
      assertTrue(page().contains("自动处理"))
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
    page().let { assertTrue(it, it.contains("请先复制到本机") && it.contains("未导入时自动删除副本")) }
    tap("复制并检查")
    pump { s.done > 32 shl 20 }
    page().let { assertTrue(it, it.contains("正在复制文件") && it.contains("6.0 GB")) }
    shot("8-copying")
    tap("取消")
    stop = true
    pump { !s.busy() }
    page().let { assertTrue(it, it.contains("已取消") && it.contains("选择文件") && !it.contains("复制并检查")) }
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
    page().let { assertTrue(it, it.contains("可以导入") && it.contains("该机型未经实测") && it.contains("更换文件")) }
    shot("11-import", 1100)
    tap(go())
    assertTrue(engine.romImport.active)
    page().let { assertTrue(it, it.contains("完成前无法开机") && it.contains("取消") && !it.contains("导入（占用")) }
    engine.sysWhat = "解开 my_product"
    engine.sysDone = 31
    engine.sysAll = 100
    shot("12-importing", 1100)
    page().let { assertTrue(it, it.contains("31%") && it.contains("正在导入")) }
    AppState.reset(Route.Library)
    page().let { assertTrue(it, it.contains("正在导入 31%")) }
    tap("正在导入 31%")
    assertEquals(Route.Import, AppState.top)
    tap("取消")
    assertEquals("停止导入？", AppState.dialog!!.title)
    AppState.dialog = null
    hold.countDown()
    pump { !engine.romImport.active }
    page().let { assertTrue(it, it.contains("导入完成") && it.contains("首次开机时可选择自动适配")) }
    shot("13-imported", 1100)
    tap("新建虚拟机")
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
    page().let { assertTrue(it, it.contains("未使用 · ")) }
    // 换系统换到它：和新建时一样，不上网、不装 Root
    val c = store.create("旧的")
    assertTrue(c.net && c.root == VmConfig.ROOT_OFFICIAL)
    switchSystemConfirm(c, VmConfig.gsi(engine.romImport.doneId!!))
    AppState.dialog!!.let { assertTrue(it.toString(), it.message!!.contains("厂商系统默认不联网、不安装 Root")) }
    AppState.dialog!!.onConfirm("")
    pump { engine.job == null && c.system != VmConfig.STOCK }
    assertFalse(c.net)
    assertEquals(VmConfig.ROOT_NONE, c.root)
    // 删了：导入页从头来
    val id = engine.romImport.doneId!!
    AppState.dialog = null
    confirmDeleteGsi(GsiEntry(id, "x", 0, 0)) {}
    AppState.dialog!!.onConfirm("")
    pump { engine.romImport.doneId == null }
    AppState.reset(Route.Library, Route.Import)
    page().let { assertTrue(it, it.contains("选择文件") && !it.contains("导入完成")) }
  }

  /** 标准布局的：能导入，写明这个机型实测过没有 */
  @Test fun importStandardLayout() {
    show(RomSamples.standardReport(RomSamples.standardOta()))
    set(s, "uri", uri)
    page().let { assertTrue(it, it.contains("可以导入") && it.contains("该机型未经实测")) }
    shot("17-standard", 1100)
  }

  /** 开机不用的分区也留下：默认开，关了占用变小；以前没留的，系统详情里提示重新导入 */
  @Test fun everyPartitionOrOnlyTheNeeded() {
    s.files = Files(File(dir.root, "b.zip").apply { writeBytes(RomSamples.flashZip()) })
    for (lean in listOf(false, true)) {
      Importing.clear()
      assertNull(s.start(uri))
      pump { !s.busy() }
      AppState.reset(Route.Library, Route.Import)
      page().let { assertTrue(it, it.contains("保留全部分区") && it.contains("vendor、odm、固件等占用")) }
      if (lean) {
        val all = go()
        tap("保留全部分区")
        page().let { assertTrue(it, it.contains("仅保留开机所需分区") && go() != all) }
        shot("20-lean", 1400)
      } else shot("20-all", 1400)
      tap(go())
      pump { !engine.romImport.active }
      assertNull(engine.romImport.error, engine.romImport.error)
      lastLib = null
      AppState.reset(Route.Library, Route.SystemHere(engine.romImport.doneId!!))
      page().let { assertTrue(it, it.contains("分区") && it.contains("重新导入可保留全部分区") == lean) }
      shot(if (lean) "21-here-lean" else "21-here", 1100)
    }
  }

  /** 有处理不了的也让导入，只在上面说可能开不了机；真的用不了的说清是什么包 */
  @Test fun importUntested() {
    show(RomSamples.refused(RomSamples.report(RomReport.Result.RED), null))
    set(s, "uri", uri)
    page().let { assertTrue(it, it.contains("可以导入") && it.contains("包含不支持的内容，可能无法开机") && !it.contains("该机型未经实测") && !it.contains("完整 OTA 包")) }
    shot("16-untested", 1100)
    for ((why, say) in listOf(
      "这个包是给 16 KB 内核做的，虚拟机挂不上，请换成 4 KB 的包" to "不支持 16 KB 内存页的系统",
      "这是 x86 处理器用的系统，请换成 arm64 的包" to "仅支持 64 位 ARM 系统",
      "这个系统不是 64 位的（arm64），请换成 arm64 的包" to "仅支持 64 位 ARM 系统",
      "这是安卓 9 或更早的系统，太旧了，请换成安卓 10 或更新的包" to "请使用 Android 10 或更高版本",
      "system 分区里没有安卓系统，请重新下载" to "文件中没有系统镜像",
      "分区 system 的镜像不完整，请重新下载" to "文件不完整",
      "这个包只带要更新的分区，缺 system_ext，请换成完整的包" to "不是完整包",
    )) {
      show(RomSamples.refused(RomSamples.report(RomReport.Result.RED), why))
      page().let { assertTrue(why + "\n" + it, it.contains("无法导入此文件") && it.contains(say) && !it.contains("可以导入")) }
    }
  }

  /** 不能导入的说为什么，能把原因复制出来；没导入成的说原因，能再试 */
  @Test fun importRefusedAndFailed() {
    show(RomSamples.refused(RomSamples.report(RomReport.Result.YELLOW), "分区 mi_ext 读不出来：不认识的压缩方式"))
    page().let { assertTrue(it, it.contains("无法导入此文件") && it.contains("无法读取关键分区") && it.contains("复制错误信息") && !it.contains("导入（占用")) }
    shot("16-refused", 1100)
    var copied = ""
    val old = AppState.host
    AppState.host = object : Host by old {
      override fun copy(text: String) { copied = text }
    }
    try {
      tap("复制错误信息")
    } finally {
      AppState.host = old
    }
    assertTrue(copied, copied.startsWith("==厂商包不能导入==\n原因：分区 mi_ext 读不出来") && copied.contains("\n— 挂载表\n") && copied.contains("\nApp 版本 ") && !copied.contains("OnePlus12Oxygen"))
    val ota = RomSamples.oplusOta()
    s.files = Files(File(dir.root, "c.zip").apply { writeBytes(RomSamples.ota()) })
    show(RomSamples.oplusReport(ota))
    set(s, "uri", uri)
    tap(go())
    pump { !engine.romImport.active }
    page().let { assertTrue(it, it.contains("请重新检查文件") && it.contains("重试")) }
    shot("15-import-failed", 1100)
    show(RomSamples.oplusReport(ota))  // 又查了一次：上次没导入成和它没关系
    page().let { assertTrue(it, !it.contains("请重新检查文件") && it.contains("导入（占用 ")) }
  }

  /** 虚拟机开着：能看结果，按钮是「关闭“X”」；正在关的时候按不动；关了就是「导入」 */
  @Test fun turnItOffFirst() {
    val ota = RomSamples.oplusOta()
    show(RomSamples.oplusReport(ota))
    set(s, "uri", uri)
    val c = store.create("主力机")
    engine.current = c
    set(engine, "busy", true)
    page().let { assertTrue(it, it.contains("请先关闭虚拟机") && it.contains("关闭“主力机”") && !it.contains("导入（占用 ")) }
    shot("17-turn-off", 1100)
    tap("关闭“主力机”")
    assertNotNull(AppState.dialog)
    AppState.dialog = null
    engine.shuttingDown = true
    page().let { assertTrue(it, it.contains("正在关机")) }
    engine.shuttingDown = false
    set(engine, "busy", false)
    pump { page().contains("导入（占用 ") }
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
    assertTrue(page().contains("虚拟机运行时速度较慢"))
    val f = File(dir.root, "d.zip").apply { writeBytes(RomSamples.ota()) }
    s.files = object : Files(f) {
      override fun avail() = 300L
    }
    Importing.start(uri, null)
    pump { !Importing.looking }
    pump { page().contains("本机可用内存仅 300 MB") }
    assertTrue(SemanticsProperties.Disabled in button("开始检查").config)
    shot("9-vm-on", 1000)
    s.files = Files(f)
    pump { SemanticsProperties.Disabled !in button("开始检查").config }
    tap("开始检查")
    pump { !s.busy() }
    assertTrue(page().contains("无法导入此文件"))
    set(engine, "busy", false)
    Importing.clear()
    File(engine.store.ctx.filesDir, RomScan.FILE).writeText(s.copyText(RomSamples.report(RomReport.Result.YELLOW)))
    AppState.reset(Route.Library)
    page()
    AppState.reset(Route.Library, Route.Import)
    page().let { assertTrue(it, it.contains("上次检查结果") && !it.contains("==ROM 检查==")) }
    tap("上次检查结果")
    page().let { assertTrue(it, it.contains("==ROM 检查==") && it.contains("复制检查报告")) }
    shot("10-last", 1500)
    File(engine.store.ctx.filesDir, RomScan.FILE).writeText(RomScan.HALF)
    AppState.reset(Route.Library)
    page()
    AppState.reset(Route.Library, Route.Import)
    page().let { assertTrue(it, it.contains("上次检查未完成")) }
    assertFalse(engine.working())
    assertNotNull(s.last())
  }
}
