package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 开机选项、安全模式、adb、跟随手机这几处界面的截图（看布局用），图在 app/build/ui-shots/boot-*.png。数据是编的 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class BootOptsShotTest {
  @get:org.junit.Rule val vmDone = VmDone()
  @org.junit.Before fun compose() = freshCompose()

  private var ctl: ActivityController<VmActivity>? = null

  private fun open(): VmActivity {
    val c = Robolectric.buildActivity(VmActivity::class.java)
    ctl = c
    return c.setup().get()
  }

  /** 界面关干净、排着的帧跑完再走：Compose 的调度器是整个 JVM 共用的，留着没跑的帧，后面别的测试类就不再重组 */
  @After fun close() {
    AppState.dialog = null
    engine.current = null
    engine.stage = 0
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
    ctl?.pause()?.stop()?.destroy()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
  }

  private fun shot(a: VmActivity, name: String, h: Int = 1500, dialog: Boolean = false) {
    AppState.refresh()
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
      Thread.sleep(30)
    }
    val root: View = if (dialog) org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView else a.window.decorView
    val w = 411 * 2
    root.measure(View.MeasureSpec.makeMeasureSpec(411 * 3, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h * 3, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 411 * 3, h * 3)
    val bmp = Bitmap.createBitmap(w, h * 2, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp).apply { scale(2f / 3, 2f / 3) })
    val out = File("build/ui-shots").apply { mkdirs() }
    FileOutputStream(File(out, "boot-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** 安全模式的开关只在确认、并且真能开（或重启）时才写：不然会留到以后哪次开机，把模块全停了 */
  @Test fun safeModeIsOnlyAskedForWhenItWillBootNow() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java))
      k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    open()
    fun asked() = store.prefs().getBoolean(KsuSafeBoot.PREF, false)
    val c = store.create("a")
    AppState.dialog = null
    safeBootVm(c)  // 没下载系统，开不了
    assertNull(AppState.dialog)
    assertFalse(asked())

    val console = java.io.ByteArrayOutputStream()
    val vm = object : Process() {
      override fun getOutputStream() = console
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    }
    fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)
    set("vm", vm)
    set("console", console.writer())
    engine.current = c
    engine.stage = VmEngine.DONE
    safeBootVm(c)
    val d = AppState.dialog!!
    assertFalse(asked())  // 只是问了一句，还没答应
    set("vm", null)
    d.onConfirm("")  // 弹着框的时候虚拟机停了，又开不了
    assertFalse(asked())
    set("vm", vm)
    d.onConfirm("")
    assertTrue(asked())
    for (i in 0 until 100) if (console.size() == 0) Thread.sleep(10)
    assertEquals("su 0 reboot\n", console.toString())
    set("vm", null)
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java))
      k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    val a = open()
    val c = store.create("主力机").apply { adbForward = true; lastRun = System.currentTimeMillis() - 60_000; save() }
    // 能开机的样子（假内核文件）、装了 KernelSU 的 init_boot（App 自带的文件不在时就是「未安装」）
    val lib = File(store.ctx.cacheDir, "lib").apply { mkdirs() }
    File(lib, "libumlandroid.so").createNewFile()
    store.ctx.applicationInfo.nativeLibraryDir = lib.path
    if (BootLoader.canPatch(store.ctx, VmConfig.ROOT_OFFICIAL)) BootLoader.patchKsu(store.ctx, c.dir, VmConfig.ROOT_OFFICIAL)
    AppState.reset(Route.Detail(c.id), Route.DevGroup(DevPart.Boot))
    shot(a, "kernel")
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(a, "settings")
    chooseSelinux(c) {}
    shot(a, "selinux", 891, dialog = true)
    AppState.dialog = null
    AppState.reset(Route.AppSettings)
    shot(a, "app-settings", 1100)
    AppState.reset(Route.Detail(c.id), Route.Ksu(c.id))
    shot(a, "ksu", 1500)
    safeBootVm(c)
    shot(a, "confirm", 891, dialog = true)
    AppState.dialog = null
    engine.current = c
    engine.stage = 6
    engine.level = VmEngine.ERR
    engine.status = "开机失败：停在「zygote（Java 层）」"
    AppState.reset(Route.Detail(c.id))
    shot(a, "failed", 1100)
    // 自动恢复：都试过了停下的；换了方式才到桌面、关机以后还记着的
    val doc = BootDoctor(null)
    val on = java.util.EnumSet.of(BootDoctor.Remedy.SAFE)
    val v = BootVerdict().apply { line("init: critical process 'zygote' exited 4 times before boot completed", 9.0) }.end(99, 6, false)
    doc.next(v, false, true, on, "zygote（Java 层）")
    doc.next(v, false, true, on, "zygote（Java 层）")
    engine.setRunMode(1)
    val mem = File(c.dir, BootDoctor.Memory.FILE)
    engine.status = "开机失败：" + doc.next(v, false, true, on, "zygote（Java 层）").text
    BootDoctor.Memory(engine.recoveryKey(c), BootDoctor.Memory.FAILED, doc, "", null, System.currentTimeMillis()).save(mem)
    shot(a, "failed-tried", 1100)
    engine.current = null
    engine.level = VmEngine.IDLE
    BootDoctor.Memory(engine.recoveryKey(c), BootDoctor.Memory.WORKS, doc, "", null, System.currentTimeMillis()).save(mem)
    assertEquals("安全模式", engine.recoveryWay(c))
    shot(a, "other-way", 1100)
  }
}
