package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 自检页的截图（app/build/ui-shots，check- 开头）；结果进诊断摘要；没开机、别的活在做时不开始 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class SelfCheckShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private fun shot(root: View, name: String) {
    AppState.refresh()
    for (i in 0 until 8) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(30)  // 结果在后台线程里读
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2673, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 1233, 2673)
    val bmp = Bitmap.createBitmap(1233, 2673, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots/check-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun texts(v: View): String {
    val b = StringBuilder()
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      for (t in n.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }) b.append(t.text).append('\n')
      n.children.forEach(::walk)
    }
    fun find(x: View) {
      if (x is androidx.compose.ui.node.RootForTest) walk(x.semanticsOwner.unmergedRootSemanticsNode)
      if (x is android.view.ViewGroup) for (k in 0 until x.childCount) find(x.getChildAt(k))
    }
    find(v)
    return b.toString()
  }

  @Test fun shotsAndGates() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val c = store.create("主力机")
    val e = engine
    assertFalse(e.selfCheckRun())
    AppState.reset(Route.Detail(c.id), Route.SelfCheck(c.id))
    shot(a.window.decorView, "1-off")
    assertTrue("写着一共几项", texts(a.window.decorView).contains("${SelfCheck.COUNT} 项 · 1–2 分钟"))
    val items = listOf(
      SelfCheck.Item("shell", "命令通道", SelfCheck.OK, "root 身份，安卓 14，来回 0.4 秒"),
      SelfCheck.Item("system", "系统服务和时间", SelfCheck.WARN, "这次开机崩过 1 个原生进程：com.android.systemui（线程 RenderThread，SIGSEGV，开机第 22 秒）",
        Tombstones.parse("@@ 1000\n@ 1022\n" + TombstonesTest.text("com.android.systemui", "RenderThread", "21:02:58", 20, "tu_fence_finish").substringBefore("memory near") + "\n@@@ 1").details(6000)),
      SelfCheck.Item("files", "传文件", SelfCheck.OK, "1.0 MB 来回一致，发 1.2 秒，列目录加取回 1.6 秒"),
      SelfCheck.Item("sound", "声音", SelfCheck.FAIL, "虚拟机里放了，手机这边没收到（虚拟机的声音服务没用上这张声卡？）"),
      SelfCheck.Item("net", "网络", SelfCheck.SKIP, "这台没开网络"),
    )
    SelfCheck.Report(System.currentTimeMillis(), "127", items).save(File(c.logs(), SelfCheck.FILE))
    AppState.reset(Route.Detail(c.id))
    shot(a.window.decorView, "1-off-detail")
    AppState.reset(Route.Detail(c.id), Route.SelfCheck(c.id))
    shot(a.window.decorView, "2-result")
    val d = e.digestNow(c)
    assertTrue(d, d.contains("==一键自检==") && d.contains("没过 声音"))
    e.current = c
    val vm = object : Process() {
      override fun getOutputStream() = java.io.ByteArrayOutputStream()
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    }
    VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(e, vm)
    e.stage = VmEngine.DONE
    e.checkBusy = true
    e.checkLabel = "传文件"
    e.jobDone = 6
    e.jobAll = 12
    shot(a.window.decorView, "3-running")
    assertFalse("自检时不能测流畅度", e.run { measureSmoothness(); smoothBusy })
    e.checkBusy = false
    AppState.reset(Route.Detail(c.id))
    shot(a.window.decorView, "4-detail")
    VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(e, null)
    e.current = null
  }
}
