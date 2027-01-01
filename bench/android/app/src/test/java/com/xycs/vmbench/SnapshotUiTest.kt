package com.xycs.vmbench

import android.net.Uri
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** 快照、备份的界面流程（点了以后真的做没做、拦没拦） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class SnapshotUiTest {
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
    assertNull(engine.job)
    Thread.sleep(50)
    idle()
  }

  private fun fakeProcess() = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  private fun setVm(p: Process?) = VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(engine, p)

  @Test fun takeThenRestoreThroughTheDialogs() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    takeSnapshot(c)
    val ask = AppState.dialog!!
    assertEquals("拍", ask.confirm)
    AppState.dialog = null
    ask.onConfirm("  装模块之前 ")
    waitJob()
    val s = SnapshotStore.list(c).single()
    assertEquals("装模块之前", s.name)
    StoreFixture.img(c.userdata(), 2, false)
    // 主按钮：先留住现在的
    restoreSnapshot(c, s)
    assertEquals("先存一份再恢复", AppState.dialog!!.confirm)
    AppState.dialog!!.onConfirm("")
    waitJob()
    assertEquals(1, StoreFixture.mark(c.userdata()))
    assertEquals(2, SnapshotStore.list(c).size)
    // 丢掉现在的：红的那个，说清楚找不回来
    AppState.dialog = null
    restoreSnapshot(c, SnapshotStore.list(c)[0])
    assertNull("点之前什么也不做", engine.job)
    val sure = AppState.dialog!!
    assertTrue(sure.extraDanger && sure.message!!.contains("都找不回来"))
    sure.onExtra!!()
    waitJob()
    assertEquals(2, StoreFixture.mark(c.userdata()))
    assertEquals(2, SnapshotStore.list(c).size)
  }

  @Test fun runningVmIsLeftAlone() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    val s = SnapshotStore.take(st, c, "a", null)
    engine.current = c
    setVm(fakeProcess())
    exportBackup(c)
    deleteVmConfirm(c)
    assertNull(AppState.dialog)
    // 拍、恢复：先说清楚会关机，点确定之前不动它
    takeSnapshot(c)
    AppState.dialog!!.let { assertTrue(it.confirm == "关机并拍" && it.message!!.contains("会先正常关机")) }
    AppState.dialog = null
    restoreSnapshot(c, s)
    assertTrue(AppState.dialog!!.message!!.contains("会先正常关机"))
    AppState.dialog = null
    assertFalse(engine.shuttingDown)
    exportBackup(c, s)  // 快照可以在开着时导出
    assertNotNull(AppState.dialog)
    AppState.dialog = null
    setVm(null)
    engine.current = null
    // 弹窗开着的时候开了机：点确认时再拦一次
    restoreSnapshot(c, s)
    val d = AppState.dialog!!
    engine.current = c
    setVm(fakeProcess())
    d.onConfirm("")
    d.onExtra!!()
    assertNull(engine.job)
    assertNull("没说过会关机，不能自己去关", AfterOff.what)
    assertFalse(engine.shuttingDown)
    setVm(null)
    engine.current = null
    assertEquals(1, SnapshotStore.list(c).size)
  }

  /** 数据盘记着有错误：开着、关着都要先说；「没正常关机」只在关着时说 */
  @Test fun aDamagedDiskIsSaidEvenWhileRunning() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    fun asked(): String {
      takeSnapshot(c)
      return AppState.dialog!!.message!!.also { AppState.dialog = null }
    }
    fun state(at: Long, b: Int) = java.io.RandomAccessFile(c.userdata(), "rw").use { it.seek(1024 + at); it.write(b) }
    for (on in listOf(false, true)) {
      engine.current = if (on) c else null
      setVm(if (on) fakeProcess() else null)
      state(0x3a, 1)
      state(0x60, 0x46)
      assertEquals(!on, asked().contains("上次没有正常关机"))
      state(0x3a, 3)
      assertTrue(asked().contains("数据盘记录着有错误"))
    }
    setVm(null)
    engine.current = null
  }

  /** 开着时「关机并拍快照」：关好了才拍，关好以前只等着 */
  @Test fun takesAfterTheVmIsOff() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    engine.current = c
    setVm(fakeProcess())
    takeSnapshot(c)
    val d = AppState.dialog!!
    AppState.dialog = null
    d.onConfirm("开着拍的")
    idle(3000)
    assertEquals("拍快照", AfterOff.what)
    assertNull("还没关好", engine.job)
    assertTrue(SnapshotStore.list(c).isEmpty())
    setVm(null)
    engine.shuttingDown = false
    idle(3000)
    assertNull(AfterOff.what)
    waitJob()
    assertEquals("开着拍的", SnapshotStore.list(c).single().name)
    engine.current = null
  }

  /** 开着时改过画面大小，拍完要重开 App 才开得了：答应过自动开机了，直接重开，不弹窗等人点 */
  @Test fun reopensTheAppToBootAfterTheShot() {
    val app = RuntimeEnvironment.getApplication()
    val lib = File(app.cacheDir, "snaplib").apply { mkdirs() }
    File(lib, "libumlandroid.so").apply { writeText("#!/bin/sh\nexit 1\n"); setExecutable(true) }
    app.applicationInfo.nativeLibraryDir = lib.path
    val st = open()
    val d = File(app.filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    val c = StoreFixture.vm(st, "主力机", 1)
    assertNull(engine.cannotStart(c))
    val h = AppState.host
    val again = ArrayList<String?>()
    val said = ArrayList<String>()
    AppState.host = object : Host by h {
      override fun relaunch(bootId: String?) { again += bootId }
      override fun toast(msg: String) { said += msg }
    }
    val w = VmGfx::class.java.getDeclaredField("startedWidth").apply { isAccessible = true }
    val was = w.get(null)
    try {
      for (down in listOf(false, true)) {
        engine.current = c
        setVm(fakeProcess())
        takeSnapshot(c)
        w.set(null, 77)  // 这次启动渲染器时的宽，和这台现在的不一样
        assertTrue(engine.needsRelaunch(c))
        val ask = AppState.dialog!!
        assertTrue(ask.check!!.on)
        AppState.dialog = null
        ask.onConfirm("开着拍的")
        setVm(null)
        engine.shuttingDown = false
        engine.downloading = down
        idle(3000)
        waitJob()
        idle()
        if (!down) {
          assertEquals(listOf<String?>(c.id), again)
          assertNull("不该再等人点", AppState.dialog)
          assertTrue(said.toString(), said.any { "重开 App 后自动开机" in it })
        } else {  // 会打断下载的还是要问
          assertEquals(1, again.size)
          assertEquals("要重开 App", AppState.dialog!!.title)
          assertTrue(said.toString(), said.any { "开机要先重开 App" in it })
        }
      }
    } finally {
      engine.downloading = false
      w.set(null, was)
      AppState.dialog = null
      AppState.host = h
      setVm(null)
      engine.current = null
    }
  }

  @Test fun pendingRestoreBlocksEverythingButDelete() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    StoreFixture.put(File(c.dir, "restore.json"), *"""{"system":"stock","root":"none","files":["userdata.img"]}""".toByteArray())
    val why = engine.cannotStart(c)
    assertNotNull(why)
    factoryResetConfirm(c)
    takeSnapshot(c)
    assertNull(AppState.dialog)
    engine.ksuPatch(c, "nova", null)
    engine.ksuRestoreStock(c, null)
    assertNull("init_boot 也还没换完，不能改", engine.job)
    continueRestore(c)  // userdata.img 已经换好了：把剩下的做完
    waitJob()
    assertFalse(SnapshotStore.pending(c))
    assertEquals("none", c.root)
    factoryResetConfirm(c)
    assertNotNull(AppState.dialog)
  }

  @Test fun exportIsReadBackAndRemovedOnFailure() {
    val st = open()
    val c = StoreFixture.vm(st, "主力机", 1)
    val f = File(RuntimeEnvironment.getApplication().cacheDir, "a.vmbak.zip")
    val cr = RuntimeEnvironment.getApplication().contentResolver
    val uri = Uri.fromFile(f)
    val seen = ArrayList<String?>()
    assertTrue(exportTo(cr, uri, c, null) { _, _ -> if (seen.lastOrNull() != jobNote) seen.add(jobNote) })
    assertEquals("先写、再读回来检查", 2, seen.size)
    assertNull(jobNote)
    assertEquals(1, StoreFixture.mark(st.importBackup(f.inputStream(), null).userdata()))
    val bad = StoreFixture.why { exportTo(cr, Uri.parse("content://nobody/私密文件名"), c, null) { _, _ -> } }
    assertFalse("原因会进日志，不能带文件名", bad.contains("私密"))
    try {
      exportTo(cr, uri, c, null) { _, _ -> throw GuestShell.Cancelled() }
      org.junit.Assert.fail()
    } catch (e: GuestShell.Cancelled) {
    }
    assertNull(jobNote)
  }

  @Test fun storageSplit() {
    assertEquals(5L, metaBytes(100, 60, 35))
    assertEquals("几个数先后量的，差成负数当 0", 0L, metaBytes(90, 60, 35))
  }
}
