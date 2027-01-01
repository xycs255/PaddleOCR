package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * 快照、备份这几页的截图（app/build/ui-shots/snap-*.png），看布局用。看图时单独跑这个类：
 * 同一个 JVM 里前面开过别的 Compose 页面，后面的 Activity 就不再重组，图会停在第一页。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class SnapshotShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private lateinit var act: VmActivity

  private fun open(): VmStore {
    StoreFixture.fresh()
    act = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    AppState.dialog = null
    return store
  }

  private fun idle(ms: Long = 600) {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 6))
      Thread.sleep(20)  // 读列表在 IO 线程
    }
  }

  private fun waitJob() {
    var n = 0
    while (engine.job != null && n++ < 500) Thread.sleep(10)
    Thread.sleep(50)
    idle()
  }

  private fun shot(name: String, h: Int, vararg r: Route) {
    AppState.reset(*r)
    AppState.refresh()
    idle(1800)
    val root: View = act.window.decorView
    val w = 1233
    repeat(2) {  // 比屏幕高的部分量过一次才组合，它的数据再等一轮
      root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, w, h)
      idle()
    }
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    val out = File("build/ui-shots").apply { mkdirs() }
    FileOutputStream(File(out, "snap-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** 截图：空的、有几份、进行中、做到一半、设置、关机详情、存储、导入 */
  @Test fun shots() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    c.lastRun = System.currentTimeMillis() - 7_200_000
    c.save()
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = when (f.name) {
        "userdata.img" -> 3_420L shl 20
        "init_boot.img" -> 31L shl 20
        else -> f.length()
      }
      override fun free(d: File) = 57L shl 30
    }
    shot("1-empty", 2673, Route.Detail(c.id), Route.Snapshots(c.id))
    val g = StoreFixture.gsi(st, "lineage-21.0-20240101-UNOFFICIAL-arm64_bvN.img.xz（ext4，2410 MB）")
    SnapshotStore.take(st, c, "刚装好", null)
    c.system = VmConfig.gsi(g.id())
    StoreFixture.img(c.userdata(), 2, true)
    SnapshotStore.take(st, c, "换成 LineageOS 之后、装模块之前", null)
    g.delete()
    c.system = "stock"
    val x = SnapshotStore.take(st, c, "坏的", null)
    x.data().delete()
    snapRev++
    shot("2-list", 2673, Route.Detail(c.id), Route.Snapshots(c.id))
    SnapshotStore.list(c).first { it.name == "刚装好" }.let { restoreSnapshot(c, it) }
    assertEquals("恢复到“刚装好”？", AppState.dialog!!.title)
    AppState.dialog = null
    val go = CountDownLatch(1)
    engine.runJob("拍快照", true, {
      engine.jobStep(1_300L shl 20, 3_420L shl 20)
      go.await()
    }, null, null)
    Thread.sleep(50)
    shot("3-busy", 2673, Route.Detail(c.id), Route.Snapshots(c.id))
    go.countDown()
    waitJob()
    StoreFixture.put(File(c.dir, "restore.json"), '{'.code.toByte())
    shot("4-pending", 2673, Route.Detail(c.id), Route.Snapshots(c.id))
    File(c.dir, "restore.json").delete()
    shot("5-settings", 5600, Route.Detail(c.id), Route.VmSettings(c.id))
    shot("6-detail", 2673, Route.Detail(c.id))
    shot("7-storage", 2673, Route.AppSettings, Route.Storage)
    shot("8-import", 2673, Route.NewSystem, Route.ImportBackup)
    BackupUi.need = "lineage-21.0-20240101-UNOFFICIAL-arm64_bvN"
    shot("9-import-need", 2673, Route.NewSystem, Route.ImportBackup)
    AppState.draft.reset(store)
    shot("a-new", 5600, Route.NewSystem)
  }
}
