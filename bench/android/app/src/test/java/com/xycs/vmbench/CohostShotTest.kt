package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 同址逐项测试页、开发与测试里的「加速」的截图（app/build/ui-shots，cohost- 开头）；「用这些加速正常开机」点了才改设置 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class CohostShotTest {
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
    FileOutputStream(File("build/ui-shots/cohost-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun report(a: android.app.Activity, bad: Boolean): CohostCheck.Report {
    val r = CohostCheck.Report(System.currentTimeMillis(), a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "", "6 核 4096 MB")
    r.end = CohostCheck.Report.DONE
    r.results.forEachIndexed { i, x ->
      x.state = CohostCheck.OK
      x.why = "31 项检查都对，用了 ${6 + i} 秒"
      if (CohostCheck.STEPS[i].col != null) {
        x.ns["getpid"] = if (i == 0) 2310.0 else if (i == 3 || i == 7) 95.0 else 1412.0
        x.ns["fork+exit"] = if (i == 0) 900_000.0 else 3_200_000.0 / (1 + i % 4)
        x.ns["pipe-pingpong"] = 21_000.0 - i * 1000
      }
    }
    if (bad) r.get("accelTmpl").run {
      state = CohostCheck.FAIL
      why = "同址进程的宿主进程死了（borrower）"
      lines = mutableListOf("cohost: borrower 24011 (pid 61 comm cohost-speed cpu 1) died: signal 11", "Kernel panic - not syncing: cohost: borrower host pid 24011 is gone under a live task")
    }
    if (bad) r.get("accelLazy").notes.add("手机把虚拟机晾了一会儿（12s），这一步的速度不准")
    return r
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val root = a.window.decorView
    val c = store.create("主力机")
    val e = engine
    AppState.reset(Route.Developer, Route.CohostCheck(c.id))
    shot(root, "1-off")
    val f = File(c.logs(), CohostCheck.FILE)
    report(a, true).save(f)
    AppState.reset(Route.Developer)
    shot(root, "0")  // 真的离开一次，回来才重新读结果
    AppState.reset(Route.Developer, Route.CohostCheck(c.id))
    shot(root, "2-bad", 4200)
    e.cohostSeq = 6
    e.cohostBusy = true
    e.cohostLabel = "第 6 步，共 12 步：模板进程"
    e.jobDone = 5
    e.jobAll = 9
    shot(root, "3-running")
    e.cohostBusy = false
    report(a, false).save(f)
    AppState.reset(Route.Developer)
    shot(root, "0")  // 真的离开一次，回来才重新读结果
    AppState.reset(Route.Developer, Route.CohostCheck(c.id))
    shot(root, "4-good", 4200)
    e.cohostSeq = 0
    e.cohostBusy = true
    shot(root, "6-preparing")  // 还没存过这一轮的：不显示上一轮的
    e.cohostBusy = false
    CohostCheck.Report(1, "127", "6 核 4096 MB").apply { end = CohostCheck.Report.DONE; cur = 8; results.forEach { it.state = CohostCheck.OK } }.save(f)
    AppState.reset(Route.Developer)
    shot(root, "0")
    AppState.reset(Route.Developer, Route.CohostCheck(c.id))
    shot(root, "7-old", 3600)
    report(a, false).save(f)
    assertEquals("看结果不改设置", 0, e.runMode())
    e.setAccel(true, listOf("accelSvc", "accelLazy"))
    store.prefs().edit().putString("cohostGuardNote", CohostGuard.Note(System.currentTimeMillis(), c.id,
      CohostGuard.accelText("主力机", "内核停了（panic）", listOf("系统调用直达"))).toText()).commit()
    AppState.reset(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Accel))
    shot(root, "5-developer", 3600)
    val d = e.digestNow(c)
    assertTrue(d, d.contains("==同址逐项测试==") && d.contains("==同址保护=="))
  }
}
