package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 剪贴板那张卡的几种状态、工具面板、「输入文字」弹窗的截图（图在 app/build/ui-shots，clip- 开头），看布局用 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class ClipShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private fun set(o: Any, f: String, v: Any?) {
    val fl = o.javaClass.getDeclaredField(f)
    fl.isAccessible = true
    fl.set(o, v)
  }

  private fun shot(root: View, name: String) {
    AppState.refresh()
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    val w = 1233
    val h = 2673
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    val out = File("build/ui-shots")
    out.mkdirs()
    FileOutputStream(File(out, "clip-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private val fakeProcess = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val c = store.create("主力机")
    val e = engine
    val v = a.window.decorView
    AppState.reset(Route.Transfer(c.id))
    shot(v, "1-off")
    e.setClipSync(c, true)
    shot(v, "2-on-not-running")
    set(e, "vm", fakeProcess)
    e.current = c
    e.stage = VmEngine.DONE
    set(e.clip, "state", GuestClip.ON)
    set(e.clip, "note", "手机 → 虚拟机，12 字")
    set(e.clip, "noteAt", System.currentTimeMillis())
    shot(v, "3-on")
    set(e.clip, "state", GuestClip.FAILED)
    set(e.clip, "why", "助手没有回应：Error: could not find class 'com.xycs.vmclip.Main'")
    shot(v, "4-failed")
    AppState.reset(Route.Detail(c.id))
    shot(v, "5-detail")
    typeText()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
    ShadowDialog.getLatestDialog()?.window?.decorView?.let { shot(it, "6-type") }
    AppState.dialog = null
    a.setContent { AppTheme(false) { ToolsSheetHost(c, mutableStateOf(true), false) } }
    shot(v, "7-tools")
    set(e, "vm", null)
    e.current = null
  }
}
