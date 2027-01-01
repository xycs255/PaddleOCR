package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.view.View
import com.xycs.vmbench.rom.RomLook
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomSamples
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.time.Duration
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 系统页、导入页、几张面板在 360 宽的窄手机上：浅色、深色、字号 1.6 倍。图在 app/build/ui-shots，nar- 开头 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h780dp-xhdpi")
class ImportNarrowTest {
  @get:org.junit.Rule val close = CloseScreens()
  private lateinit var root: View

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    GsiCatalog.inst = null
    AppState.dialog = null
    AppState.sheet = null
    AppState.reset()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    root = Robolectric.buildActivity(VmActivity::class.java).setup().get().window.decorView
    Importing.clear()
    Make.set(null)
    engine.gsi.net = GsiDownloads.Net { _, _ -> FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(0) }
    engine.rom.files = object : RomScan.Files {
      override fun seek(u: Uri, c: CancellationSignal) = null
      override fun stream(u: Uri, c: CancellationSignal): InputStream? = null
      override fun name(u: Uri, c: CancellationSignal) = NAME
      override fun size(u: Uri, c: CancellationSignal) = -1L
      override fun avail() = 5000L
    }
  }

  @After fun tearDown() {
    AppState.sheet = null
    AppState.dialog = null
    set(engine, "busy", false)
    engine.current = null
    engine.gsi.entry = null
    Importing.clear()
    Make.set(null)
    GsiCatalog.inst = null
    VmStore.disk = VmStore.Disk()
  }

  private fun set(o: Any, f: String, v: Any?) = o.javaClass.getDeclaredField(f).apply { isAccessible = true }.set(o, v)

  private fun shot(name: String, tall: Int) {
    val h = tall * 2
    AppState.refresh()
    fun lay(x: Int) {
      root.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(x, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, 720, x)
    }
    lay(h)
    repeat(5) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(15)
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    lay(h + 2)
    lay(h)
    // 列表里挪了位置的那几行，要再过一帧才到新地方
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    lay(h)
    val b = Bitmap.createBitmap(720, h, Bitmap.Config.ARGB_8888)
    val k = Canvas(b)
    root.draw(k)
    if (AppState.dialog != null) org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView.let { v ->
      v.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.AT_MOST))
      v.layout(0, 0, 720, v.measuredHeight)
      k.drawColor(0x800B0C0F.toInt())
      k.translate(0f, (h - v.height) / 2f)
      v.draw(k)
    }
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "nar-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun rom(r: RomReport) {
    Importing.clear()
    set(engine.rom, "report", r)
    set(engine.rom, "name", NAME)
    set(engine.rom, "uri", Uri.parse("content://x/1"))
  }

  private fun shots(tag: String, h: Int) {
    val x = GsiCatalog.get(RuntimeEnvironment.getApplication()).find("google-BP4A.251205.006-aosp")!!
    val g = StoreFixture.gsi(store, "${x.title()}（ext4，3276 MB，${x.origin()}）")
    store.create("主力机")
    AppState.reset(Route.Library)
    shot("$tag-1-system", h)
    AppState.sheet = SheetSpec("占位") { }
    AppState.reset(Route.Library, Route.DownloadSystem, Route.SystemInfo("google-BP1A.250405.005.C1-aosp"))
    shot("$tag-2-get", h)
    AppState.reset(Route.Library, Route.SystemHere(VmConfig.STOCK))
    shot("$tag-3-stock", h)
    AppState.sheet = null
    AppState.reset(Route.NewSystem)
    otherSystems()
    shot("$tag-4-other", h)
    AppState.sheet = null
    AppState.reset(Route.Library, Route.Import)
    shot("$tag-5-none", h)
    val ota = RomSamples.oplusOta()
    rom(RomSamples.oplusReport(ota))
    AppState.reset(Route.Library, Route.Import)
    shot("$tag-6-ready", h)
    AppState.reset(Route.Library)
    shot("$tag-7-system-wait", h)
    engine.current = store.list().first()
    set(engine, "busy", true)
    AppState.reset(Route.Library, Route.Import)
    shot("$tag-8-off-first", h)
    set(engine, "busy", false)
    engine.current = null
    set(engine.romImport, "doneFor", engine.rom.report)
    set(engine.romImport, "doneId", g.id())
    shot("$tag-9-done", h)
    set(engine.romImport, "doneId", null)
    rom(RomSamples.refused(RomSamples.report(RomReport.Result.RED), "现在只能导入 OTA 完整包（里面有 payload.bin）"))
    AppState.reset(Route.Library, Route.Import)
    shot("$tag-10-bad", h)
    Importing.clear()
    Importing.kind = RomLook.Kind.SYSTEM
    Importing.began = true
    Importing.name = NAME
    set(engine, "importingSys", true)
    engine.sysWhat = "解压 system.img"
    engine.sysDone = 40
    engine.sysAll = 100
    AppState.reset(Route.Library, Route.Import)
    shot("$tag-11-importing", h)
    set(engine, "importingSys", false)
    Importing.clear()
    engine.gsi.entry = x
    engine.gsi.done = 100L shl 20
    engine.gsi.total = x.size
    engine.gsi.error = DownloadRetry.PAUSED
    Make.set(x.id)
    AppState.reset()
    shot("$tag-12-make-home", h)
    // 换系统前写明是哪一台；取消下载原版时写明排着的那台也不建了
    Make.set(null)
    engine.gsi.entry = null
    switchSystemConfirm(store.create("名字很长很长的那一台备用工作机"), VmConfig.gsi(g.id()))
    shot("$tag-13-switch", h)
    AppState.dialog = null
    File(RuntimeEnvironment.getApplication().filesDir, "android14/READY").delete()
    AppState.draft.reset(store)
    AppState.draft.name = "工作机"
    engine.store.image.net = AndroidImage.Net { FakeImage(ByteArray(1000)).apply { hangAfter = 0 }.open(it) }
    Setup.begin(false)
    AppState.reset()
    engine.dlDone = 312L shl 20
    cancelImageConfirm()
    shot("$tag-14-cancel-image", h)
    AppState.dialog = null
    Setup.clearPending()
    engine.dlDone = 0
  }

  @Test fun light() = shots("light", 780)

  @Test @Config(qualifiers = "+night") fun dark() = shots("dark", 780)

  @Test @Config(fontScale = 1.6f) fun big() = shots("big", 1300)

  private companion object {
    const val NAME = "PJD110_16.0.7.201_full_ota_很长的文件名_202612.zip"
  }
}
