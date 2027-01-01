package com.xycs.vmbench

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 系统库、新建、正在创建、导入、下载、欢迎、存储（v147 样稿 FLibrary、FNew、FWelcome）。图在 app/build/ui-shots/lib-*.png，和样稿一样 390×844；字放大时看整页 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class LibraryShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  private val app get() = RuntimeEnvironment.getApplication()
  private lateinit var a: VmActivity
  private val root: View get() = a.window.decorView

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    GsiCatalog.inst = null
    AppState.dialog = null
    AppState.sheet = null
    Setup.vmId = null
    Setup.createError = null
    BackupUi.clear()
    // 大小按样稿编
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = when {
        f.path.contains("android14") && f.name == "system.img" -> 2662L shl 20
        f.path.contains("gsis") && f.name == "system.img" -> 3276L shl 20
        f.path.contains("snaps") && f.name == "userdata.img" -> 2100L shl 20
        f.name == "userdata.img" -> 5400L shl 20
        else -> f.length()
      }
      override fun free(d: File) = 57L shl 30
    }
    val am = app.getSystemService(ActivityManager::class.java)
    shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30; availMem = 7L shl 30 })
    val blocks = ((57L shl 30) / 4096).toInt()
    ShadowStatFs.registerStats(app.filesDir, blocks, blocks, blocks)
    wifi(true)
  }

  @After fun tearDown() {
    AppState.dialog = null
    engine.apply {
      downloading = false
      dlDone = 0
      dlError = null
      dlNote = null
      importingSys = false
      level = 0
      current = null
      busy = false
    }
    set("vm", null)
    set("job", null)
    fake(null, false)
    engine.gsi.clearDone()
    AppState.sheet = null
    Importing.clear()
    Make.set(null)
    Setup.clearPending()
    Setup.vmId = null
    Setup.createError = null
    BackupUi.clear()
    VmStore.disk = VmStore.Disk()
    ShadowStatFs.reset()
    GsiCatalog.inst = null
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private fun wifi(on: Boolean) {
    val cm = app.getSystemService(ConnectivityManager::class.java)
    val nc = ShadowNetworkCapabilities.newInstance()
    if (on) shadowOf(nc).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, nc)
  }

  private fun open(image: Boolean = true) {
    if (image) {
      val d = File(app.filesDir, "android14").apply { mkdirs() }
      for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    }
    // 不真的联网（原版镜像有几 GB，真下起来会写满磁盘）
    VmEngine.get(app).store.image.net = AndroidImage.Net { FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(it) }
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    Importing.clear()
    Make.set(null)
    engine.gsi.net = GsiDownloads.Net { _, _ -> FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(0) }
  }

  private fun entry(id: String) = GsiCatalog.get(app).find(id)!!
  private val a17 get() = entry("google-CP4A.261205.010-aosp")
  private val a16 get() = entry("google-BP4A.251205.006-aosp")

  private fun installed(x: GsiCatalog.Entry): SystemImport =
    StoreFixture.gsi(store, "${x.title()}（ext4，3276 MB，${x.origin()}）")

  private fun vm(name: String, sys: String = VmConfig.STOCK): VmConfig = store.create(name).apply {
    system = sys
    lastRun = System.currentTimeMillis() - 3_600_000
    save()
    userdata().createNewFile()
  }

  private val process = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  private fun run(c: VmConfig, stage: Int = VmEngine.DONE) {
    set("vm", process)
    engine.current = c
    engine.stage = stage
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.level = if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
  }

  private fun fake(x: GsiCatalog.Entry?, active: Boolean, done: Long = 0, what: String = GsiDownloads.GET, note: String? = null, error: String? = null) = engine.gsi.let {
    it.entry = x
    it.active = active
    it.done = done
    it.total = x?.size ?: 0
    it.what = what
    it.note = note
    it.error = error
    it.startedAt = android.os.SystemClock.elapsedRealtime() - 30_000
    it.startBytes = 0
  }

  private fun idle() = repeat(4) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  private fun lay(v: View, h: Int, mode: Int = View.MeasureSpec.EXACTLY) {
    v.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, mode))
    v.layout(0, 0, 780, v.measuredHeight)
  }

  private fun draw(name: String, tall: Int = 844) {
    val h = tall * 2
    AppState.refresh()
    lay(root, h)
    idle()
    lay(root, h)
    val b = Bitmap.createBitmap(780, h, Bitmap.Config.ARGB_8888)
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
    FileOutputStream(File("build/ui-shots", "lib-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<SemanticsNode> {
    AppState.refresh()
    lay(root, 9000)  // 按一张很高的纸排，窗口外的行也读得到
    idle()
    lay(root, 9000)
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
    ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::roots)
    return out
  }

  private fun words(n: SemanticsNode): String =
    ((n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()) +
      (n.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null } ?: emptyList())).joinToString(" ")

  private fun page() = nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")

  private fun button(text: String): SemanticsNode {
    val all = nodes()
    var n: SemanticsNode? = all.lastOrNull { words(it) == text } ?: throw AssertionError("没有「$text」：\n" + all.map(::words).filter { it.isNotEmpty() }.joinToString("\n"))
    while (n != null && SemanticsActions.OnClick !in n.config) n = n.parent
    return n!!
  }

  private fun off(text: String) = SemanticsProperties.Disabled in button(text).config

  private fun tap(text: String) {
    button(text).config[SemanticsActions.OnClick].action!!()
    idle()
  }

  /** 后台线程里读的：等它读完 */
  private fun until(what: String, ok: () -> Boolean) {
    for (i in 0 until 200) if (ok()) return else { Thread.sleep(10); idle() }
    throw AssertionError("等不到：$what\n" + page())
  }

  private fun has(t: String, vararg w: String) = w.forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) }
  private fun not(t: String, vararg w: String) = w.forEach { assertFalse("不该有「$it」：\n$t", t.contains(it)) }

  /** 停在出错上：那一步写「未完成」，而且和名字在一条线上（字号多大都是） */
  private fun stoppedAt(step: String) {
    val all = nodes()
    val mark = all.single { words(it) == "未完成" }.boundsInRoot.center.y
    assertEquals(all.first { words(it) == step }.boundsInRoot.center.y, mark, 3f)  // 差 1.5dp 以内看不出来：中文字体比 22 的行高高一点
  }

  /** 每一页、每一种样子都画一张。big = 字放大一半，画长一点看整页 */
  private fun shots(tag: String, big: Boolean = false) {
    val h = if (big) 1700 else 844
    open(image = false)
    // 欢迎
    AppState.reset(Route.Welcome)
    draw("$tag-welcome", if (big) 1500 else 844)
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 312L shl 20
    engine.dlTotal = AndroidImage.ZIP_SIZE
    engine.dlStartedAt = android.os.SystemClock.elapsedRealtime() - 60_000
    AppState.draft.reset(store)
    AppState.draft.name = "我的虚拟手机"
    Setup.begin(true)
    Setup.startedAt = android.os.SystemClock.elapsedRealtime() - 65_000
    draw("$tag-creating-download", h)
    engine.dlNote = "网络断了，12 秒后自动重试（第 2 次）"
    draw("$tag-creating-wait", h)
    engine.dlNote = null
    engine.downloading = false
    engine.dlError = "校验不对，下载的文件坏了"
    draw("$tag-creating-failed", h)
    stoppedAt("下载系统")
    AppState.reset(Route.Library)
    draw("$tag-library-empty", h)
    engine.dlDone = 0
    engine.dlError = null
    AppState.reset(Route.NewSystem)
    draw("$tag-new-noimage", h)
    Setup.clearPending()
    // 装好了几个
    open()
    val main = vm("主力机", VmConfig.gsi(installed(a17).id()))
    val test = vm("测试机")
    fake(a16, true, 362L shl 20)
    AppState.reset(Route.Library)
    draw("$tag-library", if (big) 1900 else 844)
    fake(a16, true, 362L shl 20, note = "网络断了，12 秒后自动重试（第 2 次）")
    draw("$tag-library-wait", h)
    fake(a16, false, 362L shl 20, error = "下载的文件和清单里的对不上（校验不一致），已经删掉，没有导入。请重新下载")
    draw("$tag-library-failed", h)
    AppState.reset(Route.Library, Route.DownloadSystem)
    fake(a16, true, 362L shl 20)
    draw("$tag-catalog", if (big) 3600 else 2700)
    // 名字都从一条线开始，旧版本的格子里有 12L
    assertTrue(nodes().any { words(it) == "12L" })
    nodes().filter { words(it).startsWith("Android 1") && it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == null }.drop(1).let { l ->  // 最前面是正在下载的卡片
      assertTrue(l.size > 3)
      assertEquals(l.joinToString("\n") { "${it.boundsInRoot} ${words(it)}" }, 1, l.map { it.boundsInRoot.left }.distinct().size)
    }
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo(a16.id))
    draw("$tag-info-running", if (big) 2400 else 1300)
    fake(null, false)
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo("google-TQ3A.230805.001.A3-aosp"))
    draw("$tag-info", if (big) 2700 else 1500)
    engine.gsi.doneEntry = a17
    engine.gsi.doneId = "g1"
    AppState.reset(Route.Library)
    draw("$tag-library-done", h)
    engine.gsi.clearDone()
    // 新建
    run(main)
    AppState.reset()
    newVm()
    draw("$tag-new", if (big) 1700 else 844)
    AppState.draft.cloneFrom = test.id
    AppState.draft.name = "测试机 副本"
    draw("$tag-new-clone", h)
    AppState.draft.reset(store)
    page()
    tap("屏幕")
    draw("$tag-new-screen", h)
    AppState.sheet = null
    // 正在创建：复制、第一次开机、开好、没开起来
    set("vm", null)
    AppState.draft.cloneFrom = test.id
    Setup.begin(false)
    Setup.vmId = ""
    Setup.copyDone = 900L shl 20
    Setup.copyAll = 5400L shl 20
    set("job", "复制「测试机」")
    draw("$tag-creating-copy", h)
    set("job", null)
    AppState.draft.cloneFrom = null
    Setup.vmId = main.id
    run(main, 3)
    draw("$tag-creating-boot", h)
    run(main)
    draw("$tag-creating-done", h)
    set("vm", null)
    engine.stage = 4
    engine.level = VmEngine.ERR
    engine.status = "开机失败：内核停了（退出码 1）"
    draw("$tag-creating-bootfail", h)
    stoppedAt("首次开机")
    engine.level = 0
    Setup.clearPending()
    // 导入
    engine.sysError = null
    AppState.reset(Route.Library, Route.Import)
    draw("$tag-import", h)
    engine.importingSys = true
    Importing.name = "通用系统_安卓16_很长的名字_arm64_bvN.zip"
    Importing.size = 1400L shl 20
    Importing.kind = com.xycs.vmbench.rom.RomLook.Kind.SYSTEM
    Importing.began = true
    engine.sysWhat = "解压 system.img"
    engine.sysDone = 40
    engine.sysAll = 100
    draw("$tag-import-running", h)
    AppState.reset(Route.Library)
    draw("$tag-library-importing", h)
    AppState.reset(Route.NewSystem)
    otherSystems()
    draw("$tag-other-importing", h)
    AppState.sheet = null
    engine.importingSys = false
    Importing.gsiId = store.gsis().first().id()
    AppState.reset(Route.NewSystem, Route.Import)
    draw("$tag-import-done", h)
    Importing.gsiId = null
    engine.sysError = "zip 里没有 system.img（里面有：a.txt、b.txt）"
    AppState.reset(Route.Library, Route.Import)
    draw("$tag-import-bad", h)
    engine.sysError = null
    Importing.clear()
    AppState.reset(Route.NewSystem)
    otherSystems()
    draw("$tag-other", h)
    AppState.sheet = null
    AppState.reset(Route.Library)
    draw("$tag-library-idle", if (big) 1900 else 1200)
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo(a16.id))
    draw("$tag-get", h)
    AppState.sheet = null
    AppState.reset(Route.NewSystem, Route.ImportBackup)
    draw("$tag-backup", h)
    BackupUi.need = "lineage-21.0-20240101-UNOFFICIAL-arm64_bvN"
    draw("$tag-backup-need", h)
    BackupUi.clear()
    // 只下载系统（重新下载）
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 312L shl 20
    engine.dlTotal = AndroidImage.ZIP_SIZE
    Setup.beginDownloadOnly()
    AppState.reset(Route.Library, Route.Preparing)
    draw("$tag-redownload", h)
    has(page(), "Android 14 系统", "下载系统", "取消下载")
    engine.downloading = false
    engine.dlDone = 0
    Setup.clearPending()
    // 存储：一台有快照、名字很长
    engine.current = null
    StoreFixture.img(main.userdata(), 7, false)
    StoreFixture.put(BootLoader.initBoot(main.dir), 7)
    SnapshotStore.take(store, main, "刚装好", null)
    main.name = "我的虚拟手机二号工作专用"
    AppState.reset(Route.AppSettings, Route.Storage)
    draw("$tag-storage", if (big) 2300 else 1500)
  }

  @Test fun light() = shots("light")

  @Test @Config(qualifiers = "+night") fun dark() = shots("dark")

  @Test @Config(fontScale = 1.5f) fun bigFont() = shots("big", true)

  @Test fun libraryListsWhatIsThere() {
    open()
    val g = installed(a17)
    vm("主力机", VmConfig.gsi(g.id()))
    fake(a16, true, 362L shl 20)
    AppState.reset(Route.Library)
    var t = page()
    has(t, "已安装", "占用空间", "5.8 GB", "Android 17 QPR2", "主力机 · 3.2 GB", "Android 14 原版", "未使用 · ", "Android 16 QPR2", "362 / 863 MB",
      "暂停下载 Android 16 QPR2", "取消下载 Android 16 QPR2", "可下载", "全部", "可开机", "未测试", "第三方 · ", "导入文件", "刷机包、系统镜像", "下载系统", "Android 10–17")
    not(t, "Bootloader", "要解锁", "Android 16 首个", "内核")
    // 装好的、正在下的不在「可下载」里再列一遍
    assertEquals(1, t.lines().count { it == "Android 17 QPR2" })
    assertEquals(1, t.lines().count { it == "Android 16 QPR2" })
    // 装好的点开：新建、看说明、删除
    tap("Android 17 QPR2")
    assertEquals(Route.SystemHere(g.id()), AppState.top)
    has(page(), "新建虚拟机", "构建号", "主力机", "1 台", "删除系统")
    tap("删除系统")
    has(AppState.dialog!!.message!!, "删除后主力机无法开机，数据保留")
    AppState.dialog = null
    fake(null, false)
    AppState.reset(Route.Library)
    page()
    tap("Android 14 原版")
    has(page(), "其他系统开机时需要此镜像", "新建虚拟机")
    tap("重新下载")
    has(AppState.dialog!!.title, "重新下载系统？")
    AppState.dialog = null
    fake(a16, true, 362L shl 20)
    AppState.reset(Route.Library)
    page()
    tap("取消下载 Android 16 QPR2")
    has(AppState.dialog!!.title, "取消下载？")
    AppState.dialog = null
    // 停着、出错
    fake(a16, false, 362L shl 20, error = DownloadRetry.PAUSED)
    has(page(), "已暂停", "继续下载 Android 16 QPR2")
    fake(a16, false, 0, error = "校验不一致")
    has(page(), "文件校验失败", "继续下载 Android 16 QPR2")
    fake(null, false)
    AppState.reset(Route.Library)
    tap("全部")
    assertEquals(Route.DownloadSystem, AppState.top)
    AppState.reset(Route.Library)
    tap("Android 15 QPR2")
    has(page(), "仅用于应用测试和兼容性验证", "禁止修改、反编译和转让", "按现状提供，不作保证", "查看原文", "构建号", "BP1A", "安全补丁", "下载并新建虚拟机", "仅下载", "请先同意许可条款")
    assertTrue(off("下载并新建虚拟机") && off("仅下载"))
    tap("同意条款")
    assertFalse(off("下载并新建虚拟机") || off("仅下载"))
    assertEquals(Route.SystemInfo("google-BP1A.250405.005.C1-aosp"), AppState.top)
  }

  /** 首页、系统页取消下载原版：有一台排着等它的，说清楚也不建了，真的不排了；不等它的不动 */
  @Test fun cancellingTheImageSaysWhatElseGoes() {
    open(false)
    for (r in listOf(null, Route.Library)) {
      AppState.draft.reset(store)
      AppState.draft.name = "工作机"
      Setup.begin(false)
      if (r == null) AppState.reset() else AppState.reset(r)
      engine.downloading = true
      engine.dlDone = 312L shl 20
      page()
      tap("取消下载 Android 14 原版")
      val d = AppState.dialog!!
      has(d.message!!, "“工作机”将不会创建")
      AppState.dialog = null
      assertTrue(Setup.pending)
      d.onConfirm("")
      assertFalse(Setup.pending)
    }
    engine.downloading = true
    page()
    tap("取消下载 Android 14 原版")
    assertFalse(AppState.dialog!!.message!!.contains("不会创建"))
    AppState.dialog = null
  }

  /** 面板里：没同意不能点；点「下载并新建」去首页，卡上写着下好会怎样；从新建来的只有「下载」 */
  @Test fun getPanel() {
    open()
    AppState.reset(Route.Library)
    page()
    tap("Android 15 QPR2")
    assertTrue(off("下载并新建虚拟机"))
    tap("同意条款")
    tap("下载并新建虚拟机")
    assertNull(AppState.sheet)
    assertEquals(listOf<Route>(Route.Home), AppState.stack.toList())
    has(page(), "Android 15 QPR2", "安装后自动创建虚拟机并开机")
    tap("取消下载 Android 15 QPR2")
    AppState.dialog!!.onConfirm("")
    AppState.dialog = null
    assertNull(Make.id)
    for (i in 0 until 400) if (engine.gsi.active || engine.gsi.entry != null) { Thread.sleep(5); idle() }
    assertNull(engine.gsi.entry)
    newVm()
    AppState.draft.name = "我的"
    page()
    tap("其他系统")
    page()
    tap("Android 15 QPR2")
    not(page(), "下载并新建虚拟机", "仅下载")
    tap("下载")
    assertNull(Make.id)
    assertTrue(Route.NewSystem in AppState.stack)
    assertEquals("我的", AppState.draft.name)
    engine.gsi.pause()
    for (i in 0 until 400) if (engine.gsi.active) { Thread.sleep(5); idle() }
  }

  /** 一个系统都没有：原版排在「可下载」第一个，点了先看说明 */
  @Test fun firstDownloadAsks() {
    open(image = false)
    wifi(false)
    AppState.reset(Route.Library)
    has(page(), "官方 · 672 MB")
    tap("Android 14 原版")
    has(page(), "672 MB", "正在使用移动数据", "可开机", "下载并新建虚拟机", "仅下载")
    assertFalse(engine.downloading)
    AppState.reset(Route.Library)
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 312L shl 20
    engine.dlTotal = AndroidImage.ZIP_SIZE
    has(page(), "暂停下载 Android 14 原版", "312 / 672 MB")
    engine.downloading = false
    engine.dlError = "手机剩余空间 1.0 GB，下载和拆包还要约 3.0 GB"
    has(page(), "存储空间不足，剩余 1.0 GB", "继续下载 Android 14 原版")
  }

  @Test fun newPhoneKeepsEveryChoice() {
    open()
    val g = installed(a17)
    val main = vm("主力机", VmConfig.gsi(g.id()))
    newVm()
    var t = page()
    has(t, "其他系统", "下载或导入", "处理器", "自动为 4 GB", "2 GB", "6 GB", "8 GB", "名称", "屏幕", "Root", "机型", "联网", "复制已有虚拟机",
      "位置、相机、传感器默认关闭", "创建并开机", "从备份导入")
    not(t, "Bootloader", "上锁")
    tap("Android 17 QPR2 GSI")
    assertEquals(VmConfig.gsi(g.id()), AppState.draft.system)
    tap("2 GB")
    assertEquals(2048, AppState.draft.memMb)
    tap("名称")
    AppState.dialog!!.onConfirm("  工作  ")
    AppState.dialog = null
    assertEquals("工作", AppState.draft.name)
    // 复制：开着的不行
    run(main)
    has(page(), "“主力机”正在运行，新虚拟机需在其关机后开机", "创建")
    not(page(), "创建并开机")
    tap("复制已有虚拟机")
    idle()
    has(page(), "请先将“主力机”关机再复制")
    assertTrue(SemanticsProperties.Disabled in nodes().first { it.config.contains(SemanticsProperties.Disabled) && it.children.any { x -> words(x) == "主力机" } }.config)
    AppState.sheet = null
    set("vm", null)
    page()
    tap("复制已有虚拟机")
    idle()
    tap("主力机")
    assertEquals(main.id, AppState.draft.cloneFrom)
    assertEquals("主力机 副本", AppState.draft.name)
    t = page()
    has(t, "正在复制“主力机”", "复制并开机")
    not(t, "处理器\n", "联网", "其他系统")
    // 不复制了：替他起的名字换回来
    tap("不复制")
    assertNull(AppState.draft.cloneFrom)
    assertEquals("虚拟手机", AppState.draft.name)
    // 屏幕、Root 各有一张面板。运行方式是共用的，不在这里
    not(page(), "快速模式", "运行方式")
    tap("屏幕")
    has(page(), "跟随本机", "显示大小", "清晰度", "刷新率")
    AppState.sheet = null
    page()
    tap("Root")
    has(page(), "KernelSU", "SukiSU-Nova", "不安装")
    tap("不安装")
    assertEquals(VmConfig.ROOT_NONE, AppState.draft.root)
    // 从这里去别的系统、导入：回来替他选上
    AppState.reset(Route.NewSystem)
    page()
    AppState.draft.cpus = 3
    tap("其他系统")
    has(page(), "导入本机文件", "可以下载", "全部可下载系统")
    Importing.kind = com.xycs.vmbench.rom.RomLook.Kind.SYSTEM
    Importing.began = true
    Importing.gsiId = "g9"
    AppState.go(Route.Import)
    page()
    tap("使用此系统新建")
    assertEquals(listOf(Route.Home, Route.NewSystem), AppState.stack.toList())
    assertEquals("gsi:g9", AppState.draft.system)
    assertEquals(3, AppState.draft.cpus)
    AppState.reset(Route.NewSystem)
    has(page(), "所选系统已删除")
    assertTrue(off("创建并开机"))
  }

  /** 空间不够：不能创建，写还差多少 */
  @Test fun noSpaceNoCreate() {
    open()
    vm("主力机")
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = f.length()
      override fun free(d: File) = 300L shl 20
    }
    newVm()
    until("算出还差多少") { "本机存储空间不足" in page() }
    assertTrue(off("创建并开机"))
    AppState.reset(Route.Welcome)
    until("算出还差多少") { "可用 300 MB，空间不足" in page() }
    assertTrue(off("创建虚拟机"))
  }

  @Test fun picksFollowThePhone() {
    assertEquals(listOf(2 to "省电", 4 to "推荐", 6 to "多开应用", 8 to "全部核心"), cpuPicks(8, 8, 4))
    assertEquals(listOf(2, 3, 4), cpuPicks(4, 4, 3).map { it.first })
    assertEquals(listOf(1 to "全部核心"), cpuPicks(1, 1, 1))
    assertEquals(listOf(0 to "4 GB，推荐", 2048 to "最省", 6144 to "手机会偏紧", 8192 to "容易被关掉"), memPicks(12288, 0))
    // 小手机：自动就是最小的，大的只到 3 GB（和滑块的头一样）
    assertEquals(listOf(0 to "2 GB，推荐", 3072 to "容易被关掉"), memPicks(3900, 0))
    // 滑块上拖出来的值也看得到
    assertEquals(listOf(0, 2048, 5120, 6144, 8192), memPicks(12288, 5120).map { it.first })
    assertEquals("362 / 863 MB", haveText(362L shl 20, 863L shl 20))
    assertEquals("380 MB / 1.1 GB", haveText(380L shl 20, 1126L shl 20))
    assertEquals("13", versionOf(null, "Android 13 模拟器镜像"))
    assertNull(versionOf(null, "lineage-21.0-arm64_bvN"))
  }

  @Test fun welcomeSaysWhatIsNeeded() {
    open(image = false)
    AppState.reset(Route.Welcome)
    var t = page()
    has(t, "欢迎使用灵卓", "需要约 4 GB", "可用 57.0 GB", "下载 672 MB", "Wi-Fi 已连接", "停用子进程限制", "从备份导入", "自定义创建", "创建虚拟机")
    not(t, "Bootloader", "厂商")
    wifi(false)
    has(page(), "未连接 Wi-Fi")
    tap("从备份导入")
    assertEquals(Route.ImportBackup, AppState.top)
    AppState.reset(Route.Welcome)
    page()
    tap("自定义创建")
    assertEquals(Route.NewSystem, AppState.top)
  }

  @Test fun creatingSaysWhereItIs() {
    open()
    val c = vm("主力机")
    AppState.draft.reset(store)
    Setup.begin(true)
    Setup.vmId = c.id
    run(c, 3)
    has(page(), "首次开机", "第 3 步，首次开机，进行中", "读取数据", "4 / 6", "查看开机详情", "开机完成通知")
    run(c)
    has(page(), "用时", "进入虚拟机")
    set("vm", null)
    engine.level = VmEngine.ERR
    engine.stage = 4
    engine.status = "开机失败：内核停了"
    has(page(), "开机失败", "内核已停止", "查看原因")
    engine.level = 0
    engine.current = null
    Setup.vmId = ""
    Setup.createError = "手机空间不够"
    has(page(), "创建失败", "本机存储空间不足", "重试")
  }

  @Test fun storageAddsUp() {
    open()
    val g = installed(a17)
    vm("主力机", VmConfig.gsi(g.id()))
    AppState.reset(Route.AppSettings, Route.Storage)
    val t = page()
    has(t, "用了 11.", "你的手机还剩 57.0 GB", "应用和文件 5.3 GB", "Android 17 QPR2 GSI", "重新下载 Android 14 原版", "清理缓存", "删除全部数据")
    tap("删除全部数据")
    has(AppState.dialog!!.title, "删除全部数据？")
  }
}
