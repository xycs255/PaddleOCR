package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.View
import java.io.File
import java.io.FileOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowNetworkCapabilities

/** 「下载系统」几页的截图（app/build/ui-shots，gsi- 开头），和开始下载前该说的话、下好以后去哪 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class GsiShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  private lateinit var root: View

  @org.junit.Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    GsiCatalog.inst = null
    AppState.dialog = null
    AppState.sheet = null
    AppState.reset()
    root = Robolectric.buildActivity(VmActivity::class.java).setup().get().window.decorView
    Importing.clear()
    Make.set(null)
    // 一个连上就不动的假网络：不会真的下东西
    engine.gsi.net = GsiDownloads.Net { _, _ -> FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(0) }
  }

  @After fun tearDown() {
    engine.gsi.pause()
    pump { !engine.gsi.active }
    engine.gsi.clearDone()
    VmStore.disk = VmStore.Disk()
    GsiCatalog.inst = null
  }

  private fun pump(ok: () -> Boolean) {
    for (i in 0 until 400) {
      if (ok()) return
      Thread.sleep(5)
      pass(0)
    }
    assertTrue("等不到", ok())
  }

  private fun wifi(on: Boolean) {
    val cm = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
    val nc = ShadowNetworkCapabilities.newInstance()
    if (on) shadowOf(nc).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, nc)
    assertEquals(on, onWifi())
  }

  private fun shot(name: String, h: Int = 2673) {
    AppState.refresh()
    for (i in 0 until 8) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(20)
      pass(200)
    }
    root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 1233, h)
    val bmp = Bitmap.createBitmap(1233, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots/gsi-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun go(name: String, vararg r: Route, h: Int = 2673) {
    AppState.reset(Route.DevGroup(DevPart.Boot))
    shot("0")  // 真的离开一次
    AppState.reset(*r)
    shot(name, h)
  }

  private fun entry(id: String) = GsiCatalog.get(RuntimeEnvironment.getApplication()).find(id)!!

  private val a17 get() = entry("google-CP4A.261205.010-aosp")
  private val a13 get() = entry("google-TQ3A.230805.001.A3-aosp")
  private val a14 get() = entry("google-UQ1A.231205.015-aosp")
  private val old get() = entry("emulator-30-r02")
  private val td get() = entry("trebledroid-16-ci-20250617-plain")

  /** 摆成「正在做 / 停着」的样子，不真的下 */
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

  private fun shots(pre: String) {
    wifi(true)
    AppState.reset(Route.Library, Route.DownloadSystem)
    shot("${pre}1-list", 6400)
    go("${pre}2-info-17", Route.Library, Route.DownloadSystem, Route.SystemInfo(a17.id), h = 3600)
    go("${pre}3-info-third", Route.Library, Route.DownloadSystem, Route.SystemInfo(td.id), h = 3300)
    go("${pre}15-info-image", Route.Library, Route.DownloadSystem, Route.SystemInfo(old.id), h = 3300)
    go("${pre}16-info-13", Route.Library, Route.DownloadSystem, Route.SystemInfo(a13.id), h = 3600)
    fake(a14, true, 380L shl 20)
    go("${pre}4-running", Route.Library, Route.DownloadSystem)
    go("${pre}5-info-running", Route.Library, Route.DownloadSystem, Route.SystemInfo(a14.id), h = 3300)
    go("${pre}6-library", Route.Library)
    go("${pre}7-new-vm", Route.NewSystem)
    go("${pre}8-import", Route.Library, Route.Import)
    fake(a14, true, 380L shl 20, note = "网络断了，12 秒后自动重试（第 2 次）")
    go("${pre}9-home")
    fake(a14, false, 0, error = "下载的文件和清单里的对不上（校验不一致），已经删掉，没有导入。请重新下载")
    go("${pre}10-failed", Route.Library, Route.DownloadSystem)
    fake(null, false)
    engine.gsi.doneEntry = a13
    engine.gsi.doneId = "g1"
    go("${pre}11-done", Route.Library, Route.DownloadSystem)
    engine.gsi.clearDone()
  }

  @Test fun light() = shots("")

  @Test @Config(qualifiers = "+night") fun dark() = shots("dark-")

  /** 开不了机的、没连 Wi-Fi 的：先说清楚，点了确认才开始 */
  @Test fun saysSoBeforeItStarts() {
    wifi(false)
    engine.gsi.agree(a13)
    startGsi(a13)
    val d = AppState.dialog!!
    assertTrue(d.title, d.title == "仍要下载？")
    assertTrue(d.message, d.message!!.contains("缺少开机所需的组件") && d.message!!.contains("建议使用 Android 13") && d.message!!.contains("移动数据"))
    assertFalse("没确认就开始了", engine.gsi.active)
    AppState.dialog = null
    d.onConfirm("")
    assertTrue(engine.gsi.active)
    engine.gsi.pause()
    pump { !engine.gsi.active }
    // 换一份：会删掉下到一半的那份，也要先问
    wifi(true)
    startGsi(td)
    assertTrue(AppState.dialog!!.message!!, AppState.dialog!!.message!!.contains("将被删除"))
    assertFalse(engine.gsi.active)
    AppState.dialog = null
  }

  /** 官方模拟器镜像：不提 Android 14 原版；同版本的 GSI 页上指到它 */
  @Test fun emulatorImagePages() {
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo(old.id))
    val t = labels()
    assertTrue(t, t.contains("Android 11") && t.contains("未测试"))
    assertFalse(t, t.contains("不支持开机") || t.contains("开机还需下载"))
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo(a13.id))
    labels().let { assertTrue(it, it.contains("不支持开机") && it.contains("官方 · " + VmStore.sizeText(GsiCatalog.get(store.ctx).instead(a13)!!.size))) }
    AppState.reset(Route.Library, Route.DownloadSystem)
    labels().let { assertTrue(it, it.contains("Android 官方版") && it.contains("历史版本") && it.contains("第三方原生系统")) }
  }

  @Test fun nothingToSayMeansNoDialog() {
    wifi(true)
    startGsi(a14)  // 没同意条款
    assertFalse(engine.gsi.active)
    engine.gsi.agree(a14)
    startGsi(a14)
    assertNull(AppState.dialog)
    assertTrue(engine.gsi.active)
    // 通知、重开 App 的说明都知道它在下
    val n = VmService.running(RuntimeEnvironment.getApplication())
    assertEquals("正在下载“Android 14 QPR1 GSI” 0%", n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
    assertFalse(relaunchBlocked())
    assertTrue(relaunchNote().isNotEmpty())
  }

  @Test fun newPhoneWithItKeepsWhatWasFilledIn() {
    val g = store.newGsiSlot()
    File(g.dir, "system.img").writeText("x")
    File(g.dir, "INFO").writeText("${a14.title()}（ext4，1964 MB，${a14.origin()}）")
    assertNotNull(engine.gsi.installed(a14))
    // 从新建页来的：回到那一页，填过的留着
    AppState.draft.reset(store)
    AppState.draft.name = "我的"
    AppState.draft.cpus = 3
    AppState.reset(Route.NewSystem, Route.DownloadSystem, Route.SystemInfo(a14.id))
    shot("13-installed", 3300)
    newVmWith(g.id())
    assertEquals(listOf(Route.Home, Route.NewSystem), AppState.stack.toList())
    assertEquals("我的", AppState.draft.name)
    assertEquals(3, AppState.draft.cpus)
    assertEquals(VmConfig.gsi(g.id()), AppState.draft.system)
    shot("14-new-vm-picked")
    // 从系统库来的：开一份新的
    AppState.reset(Route.Library, Route.DownloadSystem)
    newVmWith(g.id())
    assertEquals(Route.NewSystem, AppState.top)
    assertEquals(VmConfig.gsi(g.id()), AppState.draft.system)
    assertTrue(AppState.draft.name != "我的")
  }

  /** 页面上现在写着的字 */
  private fun labels(): String {
    shot("0", 3600)
    val r = StringBuilder()
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      for (e in n.config) (e.value as? List<*>)?.forEach { r.append(it).append('\n') }
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(root)
    return r.toString()
  }

  /** 页面画出「正在处理」以后导入才结束：引擎的字段不是 Compose 的状态，只靠 tick 也要重画，不能停在旧样子 */
  @Test fun importPageFollowsTheEngine() {
    Importing.clear()
    Importing.kind = com.xycs.vmbench.rom.RomLook.Kind.SYSTEM
    Importing.began = true
    AppState.reset(Route.Library, Route.Import)
    engine.sysWhat = "导入 y"
    engine.importingSys = true
    labels().let { assertTrue(it, it.contains("正在导入") && it.contains("取消")) }
    engine.sysDone = 40
    engine.sysAll = 100
    labels().let { assertTrue(it, it.contains("40%")) }
    engine.sysError = "x"
    engine.importingSys = false
    labels().let { assertTrue(it, it.contains("导入失败") && it.contains("更换文件") && !it.contains("40%") && !it.contains("正在导入")) }
    engine.sysError = null
    Importing.clear()
  }

  /** 编一个能下、能导入的小系统：a14 指到它 */
  private fun small(): Pair<GsiCatalog.Entry, ByteArray> {
    val img = ByteArray(600_000)
    java.util.Random(4).nextBytes(img)
    img[1080] = 0x53
    img[1081] = 0xef.toByte()
    val zip = java.io.ByteArrayOutputStream().also { o ->
      java.util.zip.ZipOutputStream(o).use { it.putNextEntry(java.util.zip.ZipEntry("system.img")); it.write(img) }
    }.toByteArray()
    val x = a14
    x.size = zip.size.toLong()
    x.unpacked = img.size.toLong()
    x.sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }
    return x to zip
  }

  private fun stock() {
    val d = File(engine.store.ctx.filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private fun toasts(block: (MutableList<String>) -> Unit) {
    val l = java.util.Collections.synchronizedList(ArrayList<String>())
    val h = AppState.host
    AppState.host = object : Host by h {
      override fun toast(msg: String) { l += msg }
    }
    try {
      block(l)
    } finally {
      AppState.host = h
    }
  }

  /** 点页面上的一个按钮 */
  private fun tap(s: String) {
    fun words(n: androidx.compose.ui.semantics.SemanticsNode): List<String> =
      (n.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.map { it.text }) + n.children.flatMap(::words)
    var hit: androidx.compose.ui.semantics.SemanticsNode? = null
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      if (n.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) && s in words(n)) hit = n
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    labels()
    views(root)
    hit!!.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!()
  }

  /** 从 A 的设置选的包还在认，又从 B 的设置点进来：导好了换的是 B，确认框写着 B；A 一动不动。从别处来的不给「换」 */
  @Test fun theSystemGoesToTheRightPhone() {
    val (_, zip) = small()
    stock()
    val x = store.create("甲机")
    val y = store.create("乙机")
    val uri = android.net.Uri.parse("content://x/gsi")
    shadowOf(RuntimeEnvironment.getApplication().contentResolver).registerInputStreamSupplier(uri) { java.io.ByteArrayInputStream(zip) }
    val h = AppState.host
    var picks = 0
    AppState.host = object : Host by h {
      override fun pickMany(mimes: Array<String>, cb: (List<android.net.Uri>) -> Unit) { picks++; cb(listOf(uri)) }
    }
    val real = engine.rom.files
    var gate = java.util.concurrent.CountDownLatch(1)
    engine.rom.files = object : RomScan.Files by real {
      override fun name(u: android.net.Uri, c: android.os.CancellationSignal): String { gate.await(); return "gsi.zip" }
    }
    fun from(c: VmConfig) {
      AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
      chooseSystem(c) {}
      AppState.dialog!!.let { d -> AppState.dialog = null; d.onPick(d.items!!.lastIndex) }
    }
    try {
      from(x)
      assertEquals(ImportStep.LOOK, Importing.step())
      from(y)
      assertEquals("正在认，只是去看它，不再选一次文件", 1, picks)
      assertEquals(Route.Import, AppState.top)
      gate.countDown()
      pump { Importing.gsiId != null }
      val id = VmConfig.gsi(Importing.gsiId!!)
      tap("更换为此系统")
      assertEquals(Route.VmSettings(y.id), AppState.top)
      val d = AppState.dialog!!
      assertEquals("更换“乙机”的系统？", d.title)
      AppState.dialog = null
      d.onConfirm("")
      pump { engine.job == null && y.system == id }
      assertEquals("甲机不该动", VmConfig.STOCK, x.system)

      // 反过来：先从系统页开始，又从甲的设置点进来，要有「更换为此系统」
      gate = java.util.concurrent.CountDownLatch(1)
      AppState.reset(Route.Library)
      importFile()
      from(x)
      gate.countDown()
      pump { Importing.gsiId != null }
      labels().let { assertTrue(it, it.contains("更换为此系统")) }
      // 从甲来的，可是人是从乙那边、从系统页看到结果的：不给换
      for (r in listOf(arrayOf(Route.Detail(y.id), Route.VmSettings(y.id), Route.Import), arrayOf(Route.Library, Route.Import))) {
        AppState.reset(*r)
        labels().let { assertTrue(it, !it.contains("更换为此系统") && it.contains("新建虚拟机")) }
      }
      // 在「从备份导入」里看到：只是回去选备份，不问甲换不换
      AppState.reset(Route.ImportBackup, Route.Import)
      tap("返回选择备份")
      assertEquals(Route.ImportBackup, AppState.top)
      assertNull(AppState.dialog)
      assertEquals(VmConfig.STOCK, x.system)
    } finally {
      gate.countDown()
      AppState.host = h
      engine.rom.files = real
      AppState.dialog = null
      Importing.clear()
    }
  }

  /** 从新建页选一个通用系统：认出来直接导入，点了「使用此系统新建」草稿才换，别的填过的都在；回去填表了的导好就选上。系统自己的那条路，不另外说检查 */
  @Test fun importFromTheNewPage() {
    val (_, zip) = small()
    stock()
    val uri = android.net.Uri.parse("content://x/gsi")
    shadowOf(RuntimeEnvironment.getApplication().contentResolver).registerInputStreamSupplier(uri) { java.io.ByteArrayInputStream(zip) }
    val h = AppState.host
    AppState.host = object : Host by h {
      override fun pickMany(mimes: Array<String>, cb: (List<android.net.Uri>) -> Unit) = cb(listOf(uri))
    }
    try {
      AppState.reset(Route.NewSystem)
      AppState.draft.reset(store)
      AppState.draft.name = "我的"
      AppState.draft.cpus = 3
      labels()
      importFile()
      assertEquals(Route.Import, AppState.top)
      pump { Importing.gsiId != null || engine.sysError != null }
      assertNull(engine.sysError)
      labels().let { assertTrue(it, it.contains("导入完成") && it.contains("使用此系统新建") && !it.contains("检查兼容性") && !it.contains("首次开机时")) }
      assertEquals("还没点「使用此系统新建」", VmConfig.STOCK, AppState.draft.system)
      tap("稍后使用")
      assertEquals(Route.NewSystem, AppState.top)
      assertEquals("选了稍后使用，草稿不换", VmConfig.STOCK, AppState.draft.system)
      importFile()
      AppState.back()  // 不等它，回去接着填
      pump { AppState.draft.system != VmConfig.STOCK || engine.sysError != null }
      assertTrue(store.gsis().any { VmConfig.gsi(it.id()) == AppState.draft.system })
      assertNull("已经选上了，系统页不用再提", Importing.unseen())
      AppState.draft.system = VmConfig.STOCK
      importFile()
      pump { Importing.gsiId != null }
      val again = Importing.gsiId!!
      tap("使用此系统新建")
      assertEquals(VmConfig.gsi(again), AppState.draft.system)
      assertEquals("我的", AppState.draft.name)
      assertEquals(3, AppState.draft.cpus)
      // 从系统页选的：不动别处填着的草稿，也不自己新建
      Importing.clear()
      AppState.reset(Route.Library)
      AppState.draft.reset(store)
      importFile()
      pump { Importing.gsiId != null }
      assertEquals(VmConfig.STOCK, AppState.draft.system)
      assertTrue(labels().contains("新建虚拟机"))
      assertTrue(store.list().isEmpty())
    } finally {
      AppState.host = h
      Importing.clear()
    }
  }

  /** zip 里两样都没有：不等导入，马上说没有 */
  @Test fun neitherKindSaysSo() {
    val zip = java.io.ByteArrayOutputStream().also { o ->
      java.util.zip.ZipOutputStream(o).use { it.putNextEntry(java.util.zip.ZipEntry("DCIM/1.jpg")); it.write(ByteArray(100)) }
    }.toByteArray()
    val f = File(RuntimeEnvironment.getApplication().cacheDir, "n.zip").apply { writeBytes(zip) }
    engine.rom.files = object : RomScan.Files {
      override fun seek(u: android.net.Uri, c: android.os.CancellationSignal) = java.io.FileInputStream(f)
      override fun stream(u: android.net.Uri, c: android.os.CancellationSignal) = null
      override fun name(u: android.net.Uri, c: android.os.CancellationSignal) = "相册.zip"
      override fun size(u: android.net.Uri, c: android.os.CancellationSignal) = 200L
      override fun avail() = 5000L
    }
    AppState.reset(Route.Library, Route.Import)
    Importing.start(android.net.Uri.parse("content://x/n"), null)
    pump { !Importing.looking }
    labels().let { assertTrue(it, it.contains("无法导入此文件") && it.contains("文件中没有系统镜像") && it.contains("更换文件") && it.contains("下载系统")) }
    assertFalse(engine.importingSys)
    shot("17-neither", 2673)
    Importing.clear()
  }

  /** 正在下载别的：认出来是通用系统也先不开始，写着原因；下载停了就能点 */
  @Test fun waitsForTheDownload() {
    val (_, zip) = small()
    val uri = android.net.Uri.parse("content://x/gsi")
    shadowOf(RuntimeEnvironment.getApplication().contentResolver).registerInputStreamSupplier(uri) { java.io.ByteArrayInputStream(zip) }
    fake(td, true, 100L shl 20)
    AppState.reset(Route.Library, Route.Import)
    Importing.start(uri, null)
    pump { !Importing.looking }
    labels().let { assertTrue(it, it.contains("暂时无法导入") && it.contains("正在下载 ${td.title()}") && it.contains("开始导入") && it.contains("暂不导入")) }
    assertFalse(engine.importingSys)
    shot("18-wait")
    fake(null, false)
    Importing.go()
    pump { Importing.gsiId != null }
    Importing.clear()
  }

  /** 「下载并新建」：下好自己建一台；没有别的开着就去开机，有就只建不开；暂停、App 重开都还算数，取消就不建了 */
  @Test fun downloadAndMake() {
    val (x, zip) = small()
    stock()
    wifi(true)
    engine.gsi.agree(x)
    engine.gsi.net = GsiDownloads.Net { _, from -> FakeImage(zip).apply { hangAfter = 0 }.open(from) }  // 停在下载里，看得清首页怎么写
    // 暂停了再接着下：还记着要建
    AppState.reset(Route.Library)
    startGsi(x, true)
    assertEquals(listOf<Route>(Route.Home), AppState.stack.toList())
    assertEquals(x.id, Make.id)
    labels().let { assertTrue(it, it.contains("安装后自动创建虚拟机并开机")) }
    shot("19-make-home")
    engine.gsi.pause()
    pump { !engine.gsi.active }
    labels()
    assertEquals(x.id, Make.id)
    Make.load()
    assertEquals("存下来了", x.id, Make.id)
    engine.gsi.net = GsiDownloads.Net { _, from -> FakeImage(zip).open(from) }
    toasts { said ->
      startGsi(x)
      pump { labels(); store.list().size == 1 && engine.job == null && said.isNotEmpty() }
      val c = store.list()[0]
      assertTrue(c.isGsi() && c.net && c.name == "虚拟机")
      assertNull(Make.id)
      assertNull(engine.gsi.doneId)
      assertTrue(said.toString(), said.any { it.contains("安装包中缺少内核") })  // 去开机了；测试里没有内核
      repeat(3) { labels() }
      assertEquals("只建一台", 1, store.list().size)
    }
  }

  @Test fun downloadAndMakeWhileAnotherRuns() {
    val (x, zip) = small()
    stock()
    wifi(true)
    engine.gsi.agree(x)
    val on = store.create("主力机")
    engine.current = on
    set("busy", true)
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo(x.id))
    labels().let { assertTrue(it, it.contains("“主力机”正在运行，安装后仅创建，不自动开机")) }
    shot("20-make-sheet-on")
    AppState.sheet = null
    engine.gsi.net = GsiDownloads.Net { _, from -> FakeImage(zip).open(from) }
    val n = AppState.draft.apply { reset(store); name = "填到一半的" }
    toasts { said ->
      startGsi(x, true)
      pump { labels(); store.list().size == 2 && engine.job == null && said.isNotEmpty() }
      assertTrue(said.toString(), said.any { it.contains("关闭“主力机”后可开机") })
    }
    assertEquals("填到一半的", n.name)
    set("busy", false)
    engine.current = null
  }

  /** 只下载、取消：都不建 */
  @Test fun onlyDownload() {
    val (x, _) = small()
    wifi(true)
    engine.gsi.agree(x)
    startGsi(x, false)
    assertNull(Make.id)
    engine.gsi.pause()
    pump { !engine.gsi.active }
    startGsi(x, true)
    assertEquals(x.id, Make.id)
    engine.gsi.cancel()
    pump { !engine.gsi.active && engine.gsi.entry == null }
    pump { labels(); Make.id == null }
    assertTrue(store.list().isEmpty())
  }

  /** 手动导入失败 → 下载一份 → 回到导入页：还能再选文件；下好的那份删掉以后，「已安装」的卡片也没了 */
  @Test fun downloadLeavesTheImportPageUsable() {
    val img = ByteArray(600_000)
    java.util.Random(4).nextBytes(img)
    img[1080] = 0x53
    img[1081] = 0xef.toByte()
    val zip = java.io.ByteArrayOutputStream().also { o ->
      java.util.zip.ZipOutputStream(o).use { it.putNextEntry(java.util.zip.ZipEntry("system.img")); it.write(img) }
    }.toByteArray()
    val x = a14
    x.size = zip.size.toLong()
    x.unpacked = img.size.toLong()
    x.sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }
    engine.gsi.net = GsiDownloads.Net { _, from -> FakeImage(zip).open(from) }
    val uri = android.net.Uri.parse("content://x/y")
    shadowOf(RuntimeEnvironment.getApplication().contentResolver).registerInputStreamSupplier(uri) { java.io.ByteArrayInputStream(ByteArray(9000) { 7 }) }
    val h = AppState.host
    AppState.host = object : Host by h {
      override fun pickMany(mimes: Array<String>, cb: (List<android.net.Uri>) -> Unit) = cb(listOf(uri))
    }
    try {
      Importing.clear()
      AppState.reset(Route.Library, Route.Import)
      assertTrue(labels().contains("选择文件"))
      importFile()
      pump { !Importing.looking && !engine.importingSys }
      labels().let { assertTrue("${engine.importingSys} ${engine.sysError}\n$it", it.contains("导入失败") || it.contains("无法导入此文件")) }
      engine.gsi.agree(x)
      assertNull(engine.gsi.start(x))
      pump { !engine.gsi.active }
      assertNull(engine.gsi.error)
      AppState.reset(Route.Library)
      labels()
      AppState.reset(Route.Library, Route.Import)
      val t = labels()
      assertTrue(t, t.contains("更换文件") && !t.contains("正在停止"))
    } finally {
      AppState.host = h
    }
    val id = engine.gsi.doneId!!
    AppState.reset(Route.Library, Route.DownloadSystem)
    assertTrue(labels().contains("知道了"))
    AppState.reset(Route.Library)
    confirmDeleteGsi(GsiEntry(id, "x", 0, 0)) {}
    AppState.dialog!!.onConfirm("")
    AppState.dialog = null
    pump { store.gsis().isEmpty() && engine.gsi.doneId == null }
    AppState.reset(Route.Library, Route.DownloadSystem)
    assertFalse(labels().contains("知道了"))
  }
}
