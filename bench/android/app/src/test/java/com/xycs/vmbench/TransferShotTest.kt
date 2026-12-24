package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import org.junit.Assert.assertEquals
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

/**
 * 传输页、取文件页的截图（build/ui-shots/transfer-*.png）。目录是 GuestKit 里真列出来的，记录是编的。
 * 看图要单独跑这一个类：和别的 Compose 测试在同一个进程里先后跑，界面不再重画，图全是第一页（UiShotTest 也这样）
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class TransferShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private fun idle() {
    for (i in 0 until 8) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
      Thread.sleep(60)  // 列目录在 IO 线程，脚本真跑
    }
  }

  private fun shot(a: VmActivity, name: String) {
    AppState.refresh()
    idle()
    val root: View = a.window.decorView
    val w = 1233
    val h = 2673
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    val out = File("build/ui-shots").apply { mkdirs() }
    FileOutputStream(File(out, "transfer-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun tap(a: VmActivity, x: Float, y: Float) {
    val t = android.os.SystemClock.uptimeMillis()
    for (act in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
      a.window.decorView.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t + 50, act, x * 3, y * 3, 0))
      idle()
    }
  }

  @Test fun light() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").run { isAccessible = true; set(null, null) }
    val app = RuntimeEnvironment.getApplication()
    val s = VmStore.get(app)
    val c = s.create("我的虚拟手机")
    val e = VmEngine.get(app)
    val kit = GuestKit(e.shareDir())
    fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).run { isAccessible = true; set(e, v) }
    try {
      kit.guest("""cd '${kit.sd}/Download'; mkdir 微信导出 KernelSU; head -c 3500000 /dev/zero >'IMG_20261223_101500.jpg'; head -c 48000000 /dev/zero >'会议录像.mp4'
        head -c 120000 /dev/zero >'这是一个名字特别长的文档用来看看列表里会不会把右边的圈挤出屏幕（最终版 3）.docx'; printf x >base.apk; ln -s base.apk 链接""")
      val l = TransferLog.of(c.dir)
      l.add(TransferLog.SEND, "上次没发完.zip", 5_000_000)
      TransferLog::class.java.getDeclaredField("OPEN").run { isAccessible = true; (get(null) as MutableMap<*, *>).clear() }
      val log = TransferLog.of(c.dir)  // 重开 App：进行中的变中断
      log.end(log.add(TransferLog.APK, "微信_8.0.50.apk 等 4 个文件", 260_000_000), TransferLog.OK, "装好了")
      log.end(log.add(TransferLog.APK, "old-game.apk", 40_000_000), TransferLog.FAIL, "这个 App 只有 armeabi-v7a 的版本，虚拟机只能装 arm64-v8a")
      log.edit(log.add(TransferLog.FETCH, "这是一个名字特别长的文档用来看看列表里会不会挤（最终版 3）.docx", 120_000)) { it.state = TransferLog.OK; it.uri = "content://x/1"; it.note = "在手机的 Download/虚拟安卓 里" }
      log.end(log.add(TransferLog.SEND, "照片.jpg", 3_000_000), TransferLog.CANCEL, "")
      e.current = c
      set("vm", kit.process())
      set("console", java.io.OutputStreamWriter(kit.vm.outputStream, "UTF-8"))
      e.stage = VmEngine.DONE
      e.startedAt = 1
      val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
      AppState.reset(Route.Detail(c.id), Route.Transfer(c.id))
      shot(a, "1-records")
      // 正在传
      val go = java.util.concurrent.CountDownLatch(1)
      val ids = log.addAll(TransferLog.SEND, arrayOf("会议录像.mp4", "合同.pdf"), longArrayOf(48_000_000, 90_000))
      Transfers::class.java.getDeclaredField("now").run { isAccessible = true; set(null, Transfers.Now(ids[0], TransferLog.SEND, "会议录像.mp4", 0, 2, "正在写进虚拟机")) }
      e.runJob("发文件", true, { e.jobStep(62, 100); go.await() }, null, null)
      shot(a, "2-running")
      go.countDown()
      while (e.job != null) Thread.sleep(5)
      Transfers::class.java.getDeclaredField("now").run { isAccessible = true; set(null, null) }
      AppState.go(Route.GuestFiles(c.id))
      shot(a, "3-files")
      tap(a, 375f, 250f)  // 第一行（文件夹）右边的圈
      tap(a, 200f, 370f)  // 第三行（文件）点整行
      shot(a, "4-picked")
      tap(a, 150f, 250f)  // 进文件夹
      shot(a, "5-empty")
      AppState.reset(Route.Detail(c.id))
      shot(a, "6-detail")
      set("vm", null)
      AppState.reset(Route.Detail(c.id), Route.Transfer(c.id))
      shot(a, "7-off")
      AppState.reset(Route.Detail(c.id), Route.GuestFiles(c.id))
      shot(a, "8-files-off")
      assertEquals(Route.GuestFiles(c.id), AppState.top)
    } finally {
      set("vm", null)
      e.current = null
      kit.close()
    }
  }
}
