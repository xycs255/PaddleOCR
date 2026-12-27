package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 「虚拟安卓」各页的截图（浅色、深色），看布局用，不做断言。图在 app/build/ui-shots。数据都是编的。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class UiShotTest {
  @org.junit.Before fun compose() = freshCompose()

  private val out = File("build/ui-shots")

  private fun idle(ms: Long = 1200) {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 6))
    }
  }

  private fun set(o: Any, f: String, v: Any?) {
    val fl = o.javaClass.getDeclaredField(f)
    fl.isAccessible = true
    fl.set(o, v)
  }

  private fun shot(a: VmActivity, name: String) {
    AppState.refresh()
    idle()
    val root: View = a.window.decorView
    val w = 1233
    val h = 2673  // 411×891dp @3x
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    out.mkdirs()
    FileOutputStream(File(out, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun go(a: VmActivity, name: String, vararg r: Route) {
    AppState.reset(*r)
    shot(a, name)
  }

  private fun fakeImage() {
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14")
    d.mkdirs()
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, "$p").createNewFile()
  }

  private val fakeProcess = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  /** 单例在同一个 JVM 里跨测试留着：清掉，让它们用这次测试的 App 目录 */
  private fun resetSingletons() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java))
      for (f in k.declaredFields)
        if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == k) {
          f.isAccessible = true
          f.set(null, null)
        }
  }

  private fun all(prefix: String) {
    resetSingletons()
    // 第一次打开
    val c0 = Robolectric.buildActivity(VmActivity::class.java).setup()
    val a = c0.get()
    shot(a, "${prefix}01-welcome")
    // 下载中
    val e = engine
    e.downloading = true
    e.dlWhat = "下载"
    e.dlDone = 312L shl 20
    e.dlTotal = AndroidImage.ZIP_SIZE
    e.dlStartedAt = android.os.SystemClock.elapsedRealtime() - 60_000
    AppState.draft.name = "我的虚拟手机"
    Setup.welcome = true
    go(a, "${prefix}02-preparing", Route.Welcome, Route.Preparing)
    e.downloading = false
    e.dlDone = 0
    // 两台：一台开机中
    fakeImage()
    val main = store.create("主力机").apply { root = VmConfig.ROOT_OFFICIAL; cpus = 6; memMb = 5120; lastRun = System.currentTimeMillis() - 3_600_000; bootSec = 96; save() }
    val gsi = store.create("测试机").apply { root = VmConfig.ROOT_NONE; cpus = 4; res = 1; save() }
    set(e, "vm", fakeProcess)
    e.current = main
    e.stage = 5
    e.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    for (i in 1..5) e.stageAt[i] = i * 9.5
    e.status = "启动中：系统模块（APEX）已激活"
    e.level = VmEngine.WORK
    for (l in listOf("[   41.120] init: starting service 'apexd'...", "[   47.502] apexd: Activated 31 packages",
      "[   48.001] init: Service 'vold' exited with status 1", "\$ getprop sys.boot_completed")) e.post(l)
    go(a, "${prefix}03-home-booting")
    go(a, "${prefix}04-detail-booting", Route.Detail(main.id))
    // 开好了
    e.stage = VmEngine.DONE
    e.bootedAfter = 92
    e.cpuPct = 23
    e.rssMb = 3300
    e.ksuLoaded = true
    e.kernelVersion = "7.2.0-rc4-uml"
    e.level = VmEngine.OK
    go(a, "${prefix}05-home-running")
    go(a, "${prefix}06-detail-running", Route.Detail(main.id))
    // 画面页不出图：全屏窗口重新布局时 Robolectric 自己会空指针（没有 displayInfo）。它的浮层在 ScreenUiTest 里看
    go(a, "${prefix}08-ksu", Route.Detail(main.id), Route.Ksu(main.id))
    go(a, "${prefix}09-log", Route.Detail(main.id), Route.Log(main.id))
    go(a, "${prefix}10-detail-stopped", Route.Detail(gsi.id))
    go(a, "${prefix}11-vm-settings", Route.Detail(main.id), Route.VmSettings(main.id))
    AppState.draft.reset(store)
    for ((n, info) in listOf("lineage-21.0-arm64_bvN.img.xz" to "ext4，2410 MB", "system-td-arm64-ab-vanilla.img.xz" to "erofs，1630 MB")) {
      val g = store.newGsiSlot()
      File(g.dir, "system.img").writeText("x")
      File(g.dir, "INFO").writeText("$n（$info）")
    }
    gsi.system = VmConfig.gsi(store.gsis().first().id())
    gsi.save()
    go(a, "${prefix}12-new-system", Route.NewSystem)
    go(a, "${prefix}13-trouble", Route.Detail(main.id), Route.Trouble(main.id))
    go(a, "${prefix}14-app-settings", Route.AppSettings)
    go(a, "${prefix}15-storage", Route.AppSettings, Route.Storage)
    go(a, "${prefix}16-developer", Route.AppSettings, Route.Developer)
    go(a, "${prefix}17-help", Route.AppSettings, Route.Help)
    set(e, "vm", null)
    e.current = null
    c0.pause().stop().destroy()
    idle()
  }

  @Test fun light() = all("")

  @Test @Config(qualifiers = "+night") fun dark() = all("dark-")
}
