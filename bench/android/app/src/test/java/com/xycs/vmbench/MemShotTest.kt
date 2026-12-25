package com.xycs.vmbench

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 内存设得太大时设置页的提醒、开发者选项里的归还开关：截图（app/build/ui-shots，mem- 开头）；看一眼不改用户设的数 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class MemShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private fun shot(root: View, name: String, h: Int) {
    AppState.refresh()
    repeat(4) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 1233, h)
    val bmp = Bitmap.createBitmap(1233, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots/mem-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun open(total: Long, avail: Long): View {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val am = RuntimeEnvironment.getApplication().getSystemService(ActivityManager::class.java)
    shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = total shl 20; availMem = avail shl 20 })
    return Robolectric.buildActivity(VmActivity::class.java).setup().get().window.decorView
  }

  private fun texts(root: View): String {
    val b = StringBuilder()
    fun walk(n: SemanticsNode) {
      n.config.getOrNull(SemanticsProperties.Text)?.forEach { b.append(it.text).append('\n') }
      n.children.forEach(::walk)
    }
    fun find(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (k in 0 until v.childCount) find(v.getChildAt(k))
    }
    find(root)
    return b.toString()
  }

  @Test fun shots() {
    val root = open(15234, 5200)
    val c = store.create("主力机").apply { memMb = 9728; save() }
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(root, "1-too-big", 3600)
    assertEquals(9728, VmConfig.load(c.dir).memMb)
    AppState.reset(Route.AppSettings, Route.Developer)
    shot(root, "2-switch", 4200)
  }

  /** 另一台开着时，可用的内存少是因为它：不叫人去关别的 App */
  @Test fun anotherVmIsNotAnotherApp() {
    val root = open(15234, 3500)
    val a = store.create("开着的")
    val b = store.create("另一台").apply { memMb = 4096; save() }
    AppState.reset(Route.Detail(b.id), Route.VmSettings(b.id))
    shot(root, "3-none-runs", 3600)
    assertTrue(texts(root), texts(root).contains("先关掉一些别的 App"))
    engine.current = a
    val vm = VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }
    vm.set(engine, ProcessBuilder("sleep", "60").start())
    try {
      shot(root, "4-other-runs", 3600)
      assertTrue(texts(root), texts(root).contains("用到才真正占用"))
      assertFalse(texts(root), texts(root).contains("别的 App，或者"))
    } finally {
      (vm.get(engine) as Process).destroy()
      vm.set(engine, null)
      engine.current = null
    }
  }

  @Test fun smallPhone() {
    val root = open(3700, 1500)
    val c = store.create("主力机")
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(root, "5-small-phone", 3600)
    assertTrue(texts(root), texts(root).contains("这台手机内存偏小，开着虚拟手机时少开别的 App"))
    assertFalse(texts(root), texts(root).contains("建议"))
  }
}
