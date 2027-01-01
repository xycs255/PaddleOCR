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

/** 内存设得太大时设置页的提醒、「更多」里的归还开关：截图（app/build/ui-shots，mem- 开头）；看一眼不改用户设的数 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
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
    AppState.reset(Route.AppSettings, Route.MoreSettings)
    shot(root, "2-switch", 2400)
    assertTrue(texts(root), texts(root).contains(MemGive.TITLE))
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

  /** 上次内存不够被关：首页和概览里说一句；点了按钮才改，改完就没了 */
  @Test fun hintAfterAMemoryKill() {
    val root = open(15234, 5200)
    val c = store.create("主力机").apply { memMb = 9728; save() }
    val x = AppExit(AppExit.Kind.MEMORY, "", AppExit.Run(c.id, 1, 1, -1, false, "144"),
      AppExit.Raw().apply { at = System.currentTimeMillis() }, listOf(), false)
    store.prefs().edit().putString(MemHint.PREF + c.id, MemHint.of(x, 9728, 15234).toText()).commit()
    AppState.reset(Route.Home)
    shot(root, "6-hint-home", 2700)
    assertTrue(texts(root), texts(root).contains("改成自动（4.5 GB）") && texts(root).contains("知道了"))
    AppState.reset(Route.Detail(c.id))
    shot(root, "7-hint-detail", 2700)
    assertTrue(texts(root), texts(root).contains("手机内存不够，系统把 App 关了"))
    assertEquals(9728, VmConfig.load(c.dir).memMb)
    click(root, "改成自动（4.5 GB）")
    shot(root, "8-hint-done", 2700)
    assertEquals(0, VmConfig.load(c.dir).memMb)
    assertFalse(texts(root), texts(root).contains("知道了"))
    // 在设置里自己改的：记录也删掉，没回过首页就改回原来的数也不再提
    c.memMb = 9728
    c.save()
    store.prefs().edit().putString(MemHint.PREF + c.id, MemHint.of(x, 9728, 15234).toText()).commit()
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(root, "9-settings", 3600)
    click(root, "4.5 GB，推荐")  // 刷新率、显示大小也有「自动」
    assertEquals(0, VmConfig.load(c.dir).memMb)
    assertFalse(store.prefs().contains(MemHint.PREF + c.id))
  }

  private fun click(root: View, text: String) {
    var hit = false
    fun walk(n: SemanticsNode): Boolean {
      val here = n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true || n.children.map(::walk).any { it }
      val act = n.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.action
      if (here && act != null && !hit) {
        hit = true
        act()
        return false
      }
      return here
    }
    fun find(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (k in 0 until v.childCount) find(v.getChildAt(k))
    }
    find(root)
    assertTrue(hit)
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
