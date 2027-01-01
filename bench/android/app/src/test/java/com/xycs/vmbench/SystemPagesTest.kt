package com.xycs.vmbench

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomSamples
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * 系统、下载、系统详情、导入、检查结果、虚拟机设置（备份与重置、高级、Wi-Fi）、设备信息（其他参数）、Root（手动安装）：
 * 每页画出来和样稿比（浅色、深色、英文、320 宽加 1.5 倍字、横屏），顺便查有没有被截掉的字、太小点不准的地方、英文页里的中文。
 * 图在 app/build/ui-shots/sys-*.png
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class SystemPagesTest {
  @get:org.junit.Rule val vmDone = VmDone()
  @get:org.junit.Rule val close = CloseScreens()
  private val app get() = RuntimeEnvironment.getApplication()
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView
  private val a17 = "google-CP4A.261205.010-aosp"
  private val a16 = "google-BP4A.251205.006-aosp"

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    GsiCatalog.inst = null
    AppState.dialog = null
    AppState.sheet = null
    VmGfx.setForTest(0, null)
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = when {
        f.path.contains("android14") && f.name == "system.img" -> 2150L shl 20
        f.path.contains("gsis") && f.name == "system.img" -> 2560L shl 20
        f.name == "userdata.img" -> 5400L shl 20
        else -> f.length()
      }
      override fun free(d: File) = 57L shl 30
    }
    shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30; availMem = 7L shl 30 })
    val blocks = ((57L shl 30) / 4096).toInt()
    ShadowStatFs.registerStats(app.filesDir, blocks, blocks, blocks)
    val d = File(app.filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    val lib = File(app.filesDir, "lib").apply { mkdirs() }
    app.applicationInfo.nativeLibraryDir = lib.path
    File(lib, "libumlandroid.so").createNewFile()
    org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(0, *listOf(60f, 90f, 120f).mapIndexed { i, hz ->
      android.view.Display.Mode::class.java.getDeclaredConstructor(Int::class.java, Int::class.java, Int::class.java, Float::class.java).apply { isAccessible = true }.newInstance(i + 1, 780, 1688, hz)
    }.toTypedArray())
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    Importing.clear()
    Make.set(null)
    Setup.clearPending()
    BackupUi.clear()
    engine.gsi.net = GsiDownloads.Net { _, _ -> FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(0) }
    store.image.net = AndroidImage.Net { FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(it) }
    val x = GsiCatalog.get(app).find(a17)!!
    val g = StoreFixture.gsi(store, "${x.title()}（ext4，2560 MB，${x.origin()}）")
    c = store.create(if (Words.zh()) "主力机" else "Main").apply { system = VmConfig.gsi(g.id()); cpus = 4; memMb = 4096; res = VmStore.RES_FOLLOW; save(); userdata().createNewFile() }
    store.create(if (Words.zh()) "测试机" else "Test").apply { userdata().createNewFile() }
  }

  @After fun tearDown() {
    AppState.dialog = null
    AppState.sheet = null
    set(engine, "vm", null)
    set(engine, "busy", false)
    set(engine, "importingSys", false)
    engine.current = null
    engine.level = 0
    engine.gsi.let { it.entry = null; it.active = false; it.clearDone() }
    engine.sysError = null
    Importing.clear()
    BackupUi.clear()
    VmGfx.startedWidth = 0
    VmGfx.startedHeight = 0
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
    ShadowStatFs.reset()
    GsiCatalog.inst = null
  }

  private fun set(o: Any, f: String, v: Any?) = o.javaClass.getDeclaredField(f).apply { isAccessible = true }.set(o, v)

  private fun boot() {
    set(engine, "vm", object : Process() {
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

  private fun lay(h: Int) {
    val w = a.resources.configuration.screenWidthDp * 2
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
  }

  private fun idle(h: Int) {
    AppState.refresh()
    lay(h)
    repeat(5) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(12)
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    lay(h + 2)
    lay(h)
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    lay(h)
  }

  private fun nodes(merged: Boolean = false): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(if (merged) v.semanticsOwner.rootSemanticsNode else v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    ShadowDialog.getLatestDialog()?.takeIf { it.isShowing && AppState.dialog != null }?.window?.decorView?.let(::roots)
    return out
  }

  private fun words(n: SemanticsNode) = (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())
  private fun page() = nodes().flatMap(::words).filter { it.isNotEmpty() }.joinToString("\n")

  /** 被截掉的字、点的地方不到 44dp、英文页里有中文 */
  private fun sound(name: String): List<String> {
    val bad = ArrayList<String>()
    for (n in nodes()) {
      val l = ArrayList<TextLayoutResult>()
      n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(l)
      for (t in l) if ((0 until t.lineCount).any { t.isLineEllipsized(it) || t.getLineRight(it) - t.getLineLeft(it) > t.size.width + 2 } || t.getLineBottom(t.lineCount - 1) > t.size.height + 12) bad += "$name 截掉了：${t.layoutInput.text}"
      if (!Words.zh()) words(n).filter { w -> w.any { it in '\u4e00'..'\u9fff' } }.forEach { bad += "$name 英文里有中文：$it" }
    }
    for (n in nodes(true)) if (n.config.contains(SemanticsActions.OnClick) && !n.config.contains(SemanticsProperties.Disabled)) {
      val s = n.touchBoundsInRoot
      if (n.boundsInRoot.height == 0f) continue  // 在纸外面
      if (s.width < 87f || s.height < 87f) bad += "$name 太小：${words(n)} ${s.width / 2}x${s.height / 2}"
      if (words(n).isEmpty() && n.config.getOrNull(SemanticsProperties.EditableText) == null) bad += "$name 没有说法：${n.boundsInRoot}"
    }
    return bad
  }

  private val bad = ArrayList<String>()
  private var tag = ""
  private var tall = 1f
  private var land = false

  private fun draw(name: String, h: Int = 844) {
    val px = if (land) a.resources.configuration.screenHeightDp * 2 else (h * tall).toInt() * 2
    idle(px)
    val b = Bitmap.createBitmap(root.width, px, Bitmap.Config.ARGB_8888)
    val k = Canvas(b)
    root.draw(k)
    if (AppState.dialog != null) {
      val v = ShadowDialog.getLatestDialog().window!!.decorView
      v.measure(View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.AT_MOST))
      v.layout(0, 0, root.width, v.measuredHeight)
      k.drawColor(0x800B0C0F.toInt())
      k.translate(0f, (px - v.height) / 2f)
      v.draw(k)
    }
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "sys-$tag-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bad += sound(name)
  }

  private fun fake(id: String?, active: Boolean, done: Long = 0, error: String? = null) = engine.gsi.let {
    val x = id?.let { i -> GsiCatalog.get(app).find(i)!! }
    it.entry = x
    it.active = active
    it.done = done
    it.total = x?.size ?: 0
    it.what = GsiDownloads.GET
    it.note = null
    it.error = error
    it.startedAt = android.os.SystemClock.elapsedRealtime() - 30_000
    it.startBytes = 0
  }

  private fun rom(r: RomReport?) {
    Importing.clear()
    set(engine.rom, "report", r)
    set(engine.rom, "name", "OnePlus12Oxygen_14.0.0.zip")
    set(engine.rom, "uri", android.net.Uri.parse("content://x/1"))
  }

  private fun all(t: String, scale: Float = 1f, across: Boolean = false) {
    tag = t
    tall = scale
    land = across
    fake(a16, true, 362L shl 20)
    AppState.reset(Route.Library)
    draw("lib", 958)
    fake(a16, false, 362L shl 20, error = "网络断了")
    AppState.reset(Route.Library)
    draw("lib-failed", 958)
    AppState.reset(Route.Library, Route.DownloadSystem)
    fake(a16, true, 362L shl 20)
    draw("down", 1216)
    fake(null, false)
    draw("down-idle", 1216)
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo("google-TQ3A.230805.001.A3-aosp"))
    draw("sys", 920)
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo(a16))
    draw("sys16", 920)
    AppState.reset(Route.Library, Route.SystemHere(store.gsis().first().id()))
    draw("here", 882)
    AppState.reset(Route.Library, Route.SystemHere(VmConfig.STOCK))
    draw("here-stock", 882)
    AppState.reset(Route.Library, Route.Import)
    draw("import")
    val ota = RomSamples.oplusOta()
    rom(RomSamples.oplusReport(ota))
    AppState.reset(Route.Library, Route.Import)
    draw("check", 1400)
    rom(RomSamples.refused(RomSamples.report(RomReport.Result.RED), "现在只能导入 OTA 完整包（里面有 payload.bin）"))
    AppState.reset(Route.Library, Route.Import)
    draw("check-bad", 1068)
    Importing.clear()
    Importing.kind = com.xycs.vmbench.rom.RomLook.Kind.SYSTEM
    Importing.began = true
    Importing.name = "lineage-21.0-arm64_bvN.zip"
    Importing.size = 1400L shl 20
    set(engine, "importingSys", true)
    engine.sysWhat = "解压 system.img"
    engine.sysDone = 40
    engine.sysAll = 100
    AppState.reset(Route.Library, Route.Import)
    draw("import-run")
    set(engine, "importingSys", false)
    Importing.gsiId = store.gsis().first().id()
    draw("import-done")
    Importing.clear()
    AppState.reset(Route.NewSystem, Route.ImportBackup)
    draw("backup-in")
    BackupUi.need = "lineage-21.0-20240101-UNOFFICIAL-arm64_bvN"
    draw("backup-need")
    BackupUi.clear()
    for ((n, r, h) in listOf(Triple("vm", Route.VmSettings(c.id), 1496), Triple("vm-backup", Route.VmBackup(c.id), 844), Triple("vm-more", Route.VmAdvanced(c.id), 1500), Triple("wifi", Route.VmWifi(c.id), 900),
      Triple("info", Route.DeviceInfo(c.id), 1000), Triple("info-more", Route.DeviceMore(c.id), 1200), Triple("root", Route.Ksu(c.id), 844), Triple("root-more", Route.KsuManual(c.id), 1100))) {
      AppState.reset(Route.Detail(c.id), r)
      draw(n, h)
    }
    // 换了型号、内存给大了
    c.ident.set(Identity.Field.MODEL, "23113RKC6C")
    c.memMb = 10240
    c.save()
    AppState.reset(Route.Detail(c.id), Route.DeviceInfo(c.id))
    draw("info-set", 1000)
    boot()
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    setNext(c, VmPending.CPUS, 6)
    draw("vm-on", 1496)
    AppState.reset(Route.Detail(c.id), Route.VmAdvanced(c.id))
    draw("vm-more-on", 1500)
    AppState.reset(Route.Detail(c.id), Route.Ksu(c.id))
    engine.ksuLoaded = true
    engine.ksuManager = "me.weishu.kernelsu"
    draw("root-on")
    assertEquals("", bad.joinToString("\n"))
  }

  @Test fun light() = all("light")

  @Test @Config(qualifiers = "+night") fun dark() = all("dark")

  @Test @Config(qualifiers = "+en") fun english() = all("en")

  @Test @Config(qualifiers = "+w320dp-h640dp-xhdpi", fontScale = 1.5f) fun narrowBig() = all("big", 2.1f)

  @Test @Config(qualifiers = "+en-w320dp-h640dp-xhdpi", fontScale = 1.5f) fun narrowBigEnglish() = all("big-en", 2.1f)

  @Test @Config(qualifiers = "+w844dp-h390dp-land-xhdpi") fun landscape() = all("land", across = true)
}
