package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 从欢迎页建第一台走到开机：问一次用不用快速模式。用的是假内核。图在 app/build/ui-shots，quick- 开头 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class QuickStartUiTest {
  @get:org.junit.Rule val close = CloseScreens()
  @get:org.junit.Rule val vmDone = VmDone()
  private lateinit var ctl: ActivityController<VmActivity>
  private lateinit var lib: File
  private val root: View get() = ctl.get().window.decorView

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    AppState.dialog = null
    val app = RuntimeEnvironment.getApplication()
    lib = File(app.cacheDir, "quickui")
    VmStore.deleteTree(lib)
    assertTrue(lib.mkdirs())
    app.applicationInfo.nativeLibraryDir = lib.path
    VmGfx.setForTest(0, null)
    HostFacts.setReaderForTest { "false" }
    QuickStart.armForTest = true
    QuickStart.socForTest = "SM8750"
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    val e = engine
    e.guest.startTimeoutMs = 50
    e.guest.pollMs = 5
    e.store.image.dir.mkdirs()
    for (p in AndroidImage.PARTS) StoreFixture.img(e.store.image.part(p), 1, false)
    StoreFixture.put(File(e.store.image.dir, "READY"), '1'.code.toByte())
    File(lib, "libumlandroid.so").apply {
      writeText("#!/bin/sh\necho \"\$*\" >>$lib/boots\necho 'init second stage started'\ncase \" \$* \" in *' cohost=all '*) [ -e $lib/bad ] && { echo 'Kernel panic - not syncing: z'; exit 134; };; esac\n" +
        "echo sys.boot_completed=1; while read x; do case \"\$x\" in *'reboot -p'*) exit 0;; *'su 0 reboot'*) exit 99;; esac; done\n")
      setExecutable(true)
    }
  }

  @After fun tearDown() {
    engine.forceStop()
    until { !engine.busy && !engine.running() }
    AppState.dialog = null
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
    HostFacts.setReaderForTest(null)
    QuickStart.armForTest = null
    QuickStart.socForTest = null
  }

  private val boots get() = File(lib, "boots").let { if (it.exists()) it.readLines() else emptyList() }

  private fun until(ok: () -> Boolean) {
    var i = 0
    while (i++ < 3000 && !ok()) {
      Thread.sleep(5)
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
    }
    assertTrue("${AppState.top} ${engine.stage} ${engine.status} ${AppState.dialog?.title}", ok())
  }

  private fun lay(h: Int) {
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, h)
  }

  private fun idle(h: Int) {
    AppState.refresh()
    repeat(4) {
      lay(h + it % 2)
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    lay(h)
  }

  private fun text(): String {
    idle(6000)
    val out = StringBuilder()
    fun walk(n: SemanticsNode) {
      n.config.getOrNull(SemanticsProperties.Text)?.forEach { out.append(it.text).append('\n') }
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out.toString()
  }

  /** 欢迎页点「创建」，等到问的那一下 */
  private fun create(): VmConfig {
    defaultDraft()
    assertEquals("真的是自动", 0, AppState.draft.memMb)
    Setup.begin(true)
    until { AppState.dialog != null }
    assertEquals(QuickStart.TITLE, AppState.dialog!!.title)
    assertTrue(boots.isEmpty())
    return engine.store.list().single()
  }

  private fun answer(yes: Boolean) {
    val d = AppState.dialog!!
    AppState.dialog = null
    if (yes) d.onConfirm("") else d.onCancel()
  }

  @Test fun yesThenItOpensFast() {
    val c = create()
    assertTrue(text(), "选好用哪种方式就开机" in text())
    answer(true)
    until { engine.booted() }
    assertTrue(boots.single(), " cohost=all " in boots.single() && " cohost_svc=1 " in boots.single())
    assertNull(AppState.dialog)
    assertNull(engine.quickSay(c))
    startVm(c)
    assertNull(AppState.dialog)
  }

  @Test fun yesThenItFailsAndTheSafeOneOpens() {
    assertTrue(File(lib, "bad").createNewFile())
    val c = create()
    answer(true)
    until { engine.booted() }
    assertEquals(2, boots.size)
    assertTrue(" cohost=all " in boots[0])
    assertFalse("cohost=" in boots[1].replace("cohost_watchdog=", ""))
    assertEquals(0, engine.runMode())
    until { AppState.top is Route.Screen }  // 到桌面自己进画面
    AppState.reset(Route.Detail(c.id))
    assertTrue(text(), "快速模式没开成（" in text())
    AppState.reset(Route.AppSettings)
    assertTrue(text(), "已经换回安全模式" in text())
    engine.quickSeen()
    AppState.reset(Route.Detail(c.id))
    assertFalse(text(), "快速模式没开成" in text())
  }

  /** 点「用安全模式」、点外面都一样：照安全模式开，以后不再问，第二台也不问 */
  @Test fun noThenItOpensSafeAndNeverAsksAgain() {
    val c = create()
    answer(false)
    until { engine.booted() }
    assertFalse("cohost=" in boots.single().replace("cohost_watchdog=", ""))
    assertFalse(engine.store.prefs().contains("runMode"))
    engine.forceStop()
    until { !engine.busy && !engine.running() }
    startVm(c)
    assertNull(AppState.dialog)
    until { engine.booted() }
    engine.forceStop()
    until { !engine.busy && !engine.running() }
    val b = engine.store.create("第二台")
    engine.quickMade(b)
    startVm(b)
    assertNull(AppState.dialog)
    until { engine.booted() }
  }

  /** 已经有虚拟机的老用户，新建一台也不问 */
  @Test fun anOldUserIsNotAsked() {
    engine.store.create("以前的")
    defaultDraft()
    Setup.begin(false)
    until { engine.booted() }
    assertNull(AppState.dialog)
    assertFalse("cohost=" in boots.single().replace("cohost_watchdog=", ""))
  }

  private fun ask(name: String, soc: String?) {
    QuickStart.socForTest = soc ?: ""
    askQuick(engine.store.create(name))
    val d = AppState.dialog!!
    AppState.dialog = null
    val focus = androidx.compose.ui.focus.FocusRequester()
    ctl.get().setContent { AppTheme(name.endsWith("dark")) { androidx.compose.foundation.layout.Box { DialogCard(d, "", {}, focus) {} } } }
    idle(1440)
    val t = text()
    assertEquals(t, soc == "SM8750", "推荐" in t)
    assertNotNull(d.onCancel)
    idle(1440)
    val b = Bitmap.createBitmap(780, 1440, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "quick-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  @Test fun theDialog() = ask("ask", "SM8750")

  @Test @Config(qualifiers = "+night") fun theDialogOnAnotherChip() = ask("ask-other-dark", null)

  @Test @Config(fontScale = 1.6f) fun theDialogWithBigText() = ask("ask-big", "SM8750")
}
