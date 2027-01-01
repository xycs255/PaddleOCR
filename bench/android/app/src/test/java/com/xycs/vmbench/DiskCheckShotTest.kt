package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 磁盘加密测速页的截图（app/build/ui-shots，disk- 开头） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class DiskCheckShotTest {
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
    FileOutputStream(File("build/ui-shots/disk-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val root = a.window.decorView
    val c = store.create("主力机")
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    fun result(body: String, end: String?, code: Int = 0) {
      val r = DiskCheck.Report(System.currentTimeMillis(), ver, "安全模式，6 核 1024 MB")
      r.end = end
      r.code = code
      VmEngine.diskCheckLog(c).writeText(r.headLine() + "\n" + body + (if (end != null) r.tailLine() + "\n" else ""))
      AppState.reset(Route.Developer)
      shot(root, "0")  // 真的离开一次，回来才重新读结果
      AppState.reset(Route.Developer, Route.DiskCheck(c.id))
    }
    val files = "DISK-FILE plain ok\nDISK-FILE merged ok\nDISK-FILE enc ok\n"
    val aes = "DISK-AES warm seq_read_128k 1000000000 330000000 1500000000\n"
    AppState.reset(Route.Developer, Route.DiskCheck(c.id))
    shot(root, "1-none")
    result(DiskCheckTest.rows(12, 0.8, 1.04, 0.05) + DiskCheckTest.GOOD + aes + DiskCheckTest.DONE + files, KernelCheck.Report.ENDED)
    shot(root, "2-pass", 5400)
    result(DiskCheckTest.rows(12, 0.99, 1.11, 0.03) + DiskCheckTest.GOOD + aes + DiskCheckTest.DONE + files, KernelCheck.Report.ENDED)
    shot(root, "3-mixed", 5400)
    result("ubd: no disk key, not starting: its check value is wrong\n", KernelCheck.Report.ENDED, 98)
    shot(root, "4-nokey")
    engine.diskCheckBusy = true
    engine.jobDone = 40
    engine.jobAll = 144
    shot(root, "5-running")
    // 测着的时候不灭屏，测完放开
    fun keptOn() = a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    a.onChange()
    org.junit.Assert.assertTrue(keptOn())
    engine.diskCheckBusy = false
    a.onChange()
    org.junit.Assert.assertFalse(keptOn())
    val cold = DiskCheckTest.rows(12, 1.02, 1.04, 0.02).lines().filter { !it.startsWith("DISK-R cold") }.joinToString("\n")
    result(cold + "DISK-ERR cold：手机没让清掉缓存\nDISK-AWAY\n" + DiskCheckTest.GOOD + aes + DiskCheckTest.DONE + files, KernelCheck.Report.ENDED)
    shot(root, "6-nocold", 3600)
    result(DiskCheckTest.rows(11, 1.0, 1.04, 0.02) + "DISK-ERR aio enc rand_write_4k_q16：Input/output error\n" + DiskCheckTest.GOOD + DiskCheckTest.DONE.replace("DONE ok", "DONE bad") + files, KernelCheck.Report.ENDED)
    shot(root, "7-ioerror", 3600)
  }
}
