package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 性能探针页的截图（app/build/ui-shots，kperf- 开头） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class KPerfShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private fun shot(root: View, name: String, h: Int = 2673) {
    AppState.refresh()
    for (i in 0 until 8) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(30)  // 结果在后台线程里读
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 1233, h)
    val bmp = Bitmap.createBitmap(1233, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots/kperf-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val root = a.window.decorView
    val lib = File(a.cacheDir, "kperfshot").apply { mkdirs() }
    File(lib, KPerf.LIB).writeText("")
    a.applicationInfo.nativeLibraryDir = lib.path
    a.applicationContext.applicationInfo.nativeLibraryDir = lib.path
    val logs = File(a.filesDir, "logs").apply { deleteRecursively(); mkdirs() }
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    val head = KPerfTest.HEAD.replace("0.1.160", ver).replace("1700000000000", "${System.currentTimeMillis()}")
    fun page() {
      AppState.reset(Route.Developer)
      shot(root, "0")
      AppState.reset(Route.Developer, Route.KPerf)
    }
    page()
    shot(root, "1-none")
    File(logs, "kperf-all.txt").writeText(KPerfTest.pre(head + KPerfTest.E7 + KPerfTest.E5 + KPerfTest.E9 + KPerfTest.HINT + KPerfTest.E4 + KPerfTest.E3 + KPerfTest.E2 + KPerfTest.E6 + KPerfTest.E8 + KPerfTest.END))
    File(logs, "kperf-cap1.txt").writeText(KPerfTest.pre(head.replace("state=0", "state=1") + KPerfTest.E5 + KPerfTest.E9 + KPerfTest.END))
    page()
    shot(root, "2-done", 6600)
    File(logs, "kperf-all.txt").writeText(KPerfTest.pre(head.replace("few=0", "few=1") + KPerfTest.E7 + "e5 begin limit_s=15\ne5 end=signal sig=11 ms=9\n" + KPerfTest.E4 + "e3 skip reason=budget\nrun_end why=cancel away=1\n"))
    page()
    shot(root, "3-half", 5400)
    engine.kperf.busy = true
    engine.kperf.now = KPerf.name("e4")
    engine.jobDone = 5
    engine.jobAll = 11
    shot(root, "4-running")
    fun keptOn() = a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    a.onChange()
    assertTrue(keptOn())
    engine.kperf.busy = false
    a.onChange()
    assertFalse(keptOn())
    logs.deleteRecursively()
  }
}
