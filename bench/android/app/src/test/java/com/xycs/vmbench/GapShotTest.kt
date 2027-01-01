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

/** 「和真机对比」页的截图（app/build/ui-shots，gap- 开头）。数是编的 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class GapShotTest {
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
    FileOutputStream(File("build/ui-shots/gap-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** 每一边每一轮的数：手机、虚拟机 */
  private val nums = listOf(
    Triple("cpu_one", "Mops", 308.0 to 304.0), Triple("cpu_all", "Mops", 2100.0 to 1850.0), Triple("mem_copy1", "MB/s", 41000.0 to 40200.0),
    Triple("launch_p50", "ms", 38.0 to 61.0), Triple("file_small", "us", 21.0 to 26.0), Triple("cold_p50", "ms", 210.0 to 395.0), Triple("touch_p50", "ms", 24.0 to 31.0),
    Triple("net_down", "MB/s", 3900.0 to 610.0),
  )

  private fun report(ver: String, all: Boolean, end: String) = buildString {
    append("gap: run v=1 app=$ver at=${System.currentTimeMillis()} kind=${if (all) "full" else "quick"} vm=vm1 sys=1\n")
    for (r in 0 until 3) for ((k, u, v) in nums) {
      if (!all && (k.startsWith("cold") || k.startsWith("touch"))) continue
      append("I $r GAP $k ${v.first * (1 + r * 0.01)} $u\n")
      if (end == "done" || r == 0) append("V $r GAP $k ${v.second * (if (k == "file_small" && r == 1) 1.9 else 1.0 + r * 0.01)} $u\n")
      if (r == 0) append("B $r GAP $k ${if (u == "ms" || u == "us") v.first * 1.12 else v.first * 0.9} $u\n")
    }
    if (all) for (r in 0 until 3) append("I $r GAP-HZ 120\nV $r GAP-HZ 60\nI $r GAP scroll_miss 0.2 pct 7 3500\nV $r GAP scroll_miss 0.9 pct 16 1780\n")
    append("gap: base_done reused=0\ngap: run_end why=$end\n")
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    val a = ctl.get()
    val root = a.window.decorView
    val lib = File(a.cacheDir, "gapshot").apply { mkdirs() }
    File(lib, Gap.LIB).writeText("")
    a.applicationInfo.nativeLibraryDir = lib.path
    a.applicationContext.applicationInfo.nativeLibraryDir = lib.path
    val logs = File(a.filesDir, "logs").apply { deleteRecursively(); mkdirs() }
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    fun page() {
      AppState.reset(Route.Developer)
      shot(root, "0")
      AppState.reset(Route.Developer, Route.Gap)
    }
    page()
    shot(root, "1-none")
    File(logs, "gap.txt").writeText(report(ver, true, "done"))
    File(logs, "frames.txt").writeText(FrameLedgerTest.TEXT.replace("app=160", "app=$ver"))
    page()
    shot(root, "2-done", 6000)
    File(logs, "gap-whole.txt").writeText(report(ver, true, "done").replace("at=17", "at=16"))
    File(logs, "gap.txt").writeText(report(ver, false, "cancel"))
    page()
    shot(root, "3-half", 7000)
    engine.gap.busy = true
    engine.gap.now = "虚拟机：一帧的线程接力"
    engine.gap.done = 13
    engine.gap.total = 24
    engine.gap.left = 100
    shot(root, "4-running")
    engine.gap.now = "点亮屏幕、解锁后接着量"
    engine.gap.paused = true
    shot(root, "5-paused")
    fun keptOn() = a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    a.onChange()
    assertTrue(keptOn())
    engine.gap.busy = false
    a.onChange()
    assertFalse(keptOn())
    // 通知、测完以后回到这一页
    AppState.reset(Route.Home)
    ctl.newIntent(android.content.Intent().putExtra(VmService.EXTRA_OPEN, VmService.OPEN_GAP))
    assertTrue(AppState.top == Route.Gap)
    logs.deleteRecursively()
  }
}
