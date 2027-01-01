package com.xycs.vmbench

import android.app.Notification
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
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
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 下载 → 继续创建、只下载、取消去哪；重开 App；通知；音量键；长文字分享；主题色。顺手把改过的页面出图（build/ui-shots/j-*） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class JourneyTest {
  @get:org.junit.Rule val vmDone = VmDone()
  private val app = RuntimeEnvironment.getApplication()

  private fun reset() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    AndroidImage.pause = false
    VmService::class.java.getDeclaredField("up").apply { isAccessible = true }.set(null, false)
    VmService::class.java.getDeclaredField("starting").apply { isAccessible = true }.set(null, false)
    Setup.vmId = null
    Setup.createError = null
    AppState.dialog = null
    AccentState.load(0)
  }

  @Before fun setUp() {
    freshCompose()
    // 循环动画每画一帧都把假时钟往前推，idle 永远等不到头：当成用户关了系统动画
    android.provider.Settings.Global.putFloat(app.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
    ShadowStatFs.reset()
    ShadowStatFs.registerStats(app.filesDir, 5 shl 20, 5 shl 20, 5 shl 20)
    reset()
  }

  /** Compose 的帧调度器整个 JVM 共用一个：留着没跑的帧，消息队列一清它就以为还排着，后面的测试页面全不动 */
  @After fun drain() {
    set("vm", null)
    for (c in opened) c.destroy()
    idle()
  }

  private val opened = ArrayList<ActivityController<VmActivity>>()

  private fun idle(ms: Long = 600) {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 6))
    }
  }

  private fun until(what: String, ok: () -> Boolean) {
    for (i in 0 until 60) {
      if (ok()) return
      Thread.sleep(15)
      AppState.refresh()
      layout()
      idle(60)
    }
    assertTrue("$what；现在 ${AppState.stack.toList()}，下载 ${engine.downloading} ${engine.dlOkSeq} ${engine.dlWhat} ${store.image.downloaded()} ${engine.dlNote} job=${engine.job} 错误 ${engine.dlError}，创建错误 ${Setup.createError}", ok())
  }

  private lateinit var act: VmActivity

  private fun layout() = act.window.decorView.run {
    forceLayout()
    measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2673, View.MeasureSpec.EXACTLY))
    layout(0, 0, 1233, 2673)
  }

  private fun open(i: Intent = Intent(app, VmActivity::class.java)): ActivityController<VmActivity> =
    Robolectric.buildActivity(VmActivity::class.java, i).setup().also {
      act = it.get()
      opened += it
      layout()
      idle()
    }

  private fun shot(a: VmActivity, name: String) {
    // 同一页只改数据时，离屏画出来的还是上一帧：先切走再切回来
    val s = AppState.stack.toList()
    AppState.reset(if (s.last() == Route.DevGroup(DevPart.Boot)) Route.Library else Route.DevGroup(DevPart.Boot))
    idle()
    layout()
    AppState.stack.clear()
    AppState.stack.addAll(s)
    idle()
    layout()
    idle()
    layout()
    val v = a.window.decorView
    val bmp = Bitmap.createBitmap(1233, 2673, Bitmap.Config.ARGB_8888)
    v.draw(Canvas(bmp))
    val out = File("build/ui-shots").apply { mkdirs() }
    FileOutputStream(File(out, "j-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun fakeImage() {
    val d = File(app.filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private class FakeVm : Process() {
    var killed = false
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() { killed = true }
  }

  private fun running(c: VmConfig, booted: Boolean): FakeVm {
    val p = FakeVm()
    set("vm", p)
    engine.current = c
    engine.stage = if (booted) VmEngine.DONE else 4
    engine.level = if (booted) VmEngine.OK else VmEngine.WORK
    return p
  }

  private fun net() = FakeImage(3).also { it.into(engine.store.image) }

  // ---- 下载和创建 ----

  @Test fun downloadOnlyNeverCreates() {
    open()
    fakeImage()
    store.create("已有的")
    net()
    Setup.beginDownloadOnly()
    AppState.reset(Route.Home, Route.Preparing)
    until("重新下载完回首页") { !engine.downloading && engine.dlOkSeq == 1 && AppState.top != Route.Preparing }
    idle()
    assertEquals(listOf("已有的"), store.list().map { it.name })
  }

  @Test fun leavingThePageKeepsThePlanAcrossRestart() {
    val a = open().get()
    val n = net().apply { hangAfter = 65_536 }
    AppState.draft.reset(store)
    AppState.draft.name = "测试一号"
    AppState.draft.cpus = 3
    Setup.begin(true)
    until("开始下载") { store.image.downloaded() == 65_536L }
    AppState.reset()
    shot(a, "home-downloading")
    engine.pauseDownload()
    until("暂停") { !engine.downloading }
    // App 被杀，重新打开
    reset()
    val a2 = open().get()
    assertNotEquals(Route.Welcome)
    assertTrue(Setup.pending)
    assertEquals("测试一号", Setup.pendingName)
    assertFalse("不该一打开就自己用流量", engine.downloading)
    shot(a2, "home-paused")
    // 下好了，人不在准备页：不建，首页给「继续创建」
    n.hangAfter = -1
    n.into(store.image)
    engine.install()
    until("下好") { store.image.ready() && !engine.downloading }
    assertTrue(store.list().isEmpty())
    shot(a2, "home-resume")
    AppState.draft.reset(store)  // 中途点过「新建」
    Setup.resume()
    until("建好") { store.list().isNotEmpty() && !Setup.pending }
    assertEquals("测试一号", store.list()[0].name)
    assertEquals(3, store.list()[0].cpus)
    assertNull(store.prefs().getString("setupPlan", null))
  }

  /** 在后台被系统杀掉、从最近任务回来：onCreate 带着保存的状态，计划也要读回来 */
  @Test fun planSurvivesProcessDeathWithSavedState() {
    val c = open()
    AppState.draft.reset(store)
    AppState.draft.name = "测试一号"
    net().hangAfter = 1000
    Setup.begin(true)
    val b = android.os.Bundle()
    c.saveInstanceState(b)
    engine.pauseDownload()
    until("暂停") { !engine.downloading }
    reset()
    Setup.javaClass.getDeclaredField("plan${'$'}delegate").apply { isAccessible = true }.get(Setup)
      .let { @Suppress("UNCHECKED_CAST") (it as androidx.compose.runtime.MutableState<String?>).value = null }
    assertFalse(Setup.pending)
    opened += Robolectric.buildActivity(VmActivity::class.java).setup(b)
    assertTrue(Setup.pending)
    assertEquals("测试一号", Setup.pendingName)
    // 还排着一台时再新建：先问，不能悄悄换掉
    AppState.draft.name = "第二台"
    Setup.beginNew()
    AppState.dialog!!.let { assertTrue(it.title + it.message, (it.title + it.message).contains("测试一号") && it.title.contains("第二台")) }
    assertEquals("测试一号", Setup.pendingName)
  }

  /** 重开 App 会杀掉主进程：有活在做时，哪条路来的都要挡住 */
  @Test fun relaunchIsRefusedWhileSomethingIsBeingDone() {
    val c = open()
    engine.importingSys = true
    c.get().relaunch("vm1")
    idle(1200)
    assertNull(shadowOf(c.get()).nextStartedActivity)
    engine.importingSys = false
  }

  private fun assertNotEquals(r: Route) = assertTrue("停在 $r", AppState.top != r)

  @Test fun resumeRefusesWhenTheSourceIsGone() {
    open()
    fakeImage()
    val src = store.create("源")
    AppState.draft.reset(store)
    AppState.draft.name = "副本"
    AppState.draft.cloneFrom = src.id
    AppState.reset()
    Setup.begin(false)
    AppState.reset()  // 没等它开始就离开
    store.delete(src)
    assertTrue(Setup.pending)
    Setup.resume()
    assertFalse(Setup.pending)
    assertTrue(AppState.top != Route.Preparing)
    assertTrue(store.list().none { it.name == "副本" })
  }

  /** 用自带 vendor 的系统新建：不等 Android 14 原版，也不去下它 */
  @Test fun anImageWithItsOwnVendorNeedsNoDownload() {
    open()
    val g = store.newGsiSlot()
    for (n in listOf("system.img", "vendor.img")) File(g.dir, n).writeText("x")
    File(g.dir, "API").writeText("29")
    File(g.dir, "INFO").writeText("Android 10 模拟器镜像（ext4，1075 MB）")
    val n = net()
    AppState.draft.reset(store)
    AppState.draft.name = "老的"
    AppState.draft.system = VmConfig.gsi(g.id())
    Setup.begin(false)
    until("建好") { store.list().isNotEmpty() && !Setup.pending }
    assertEquals(VmConfig.gsi(g.id()), store.list()[0].system)
    assertTrue("没去下原版", n.asked.isEmpty() && !engine.downloading && !store.image.ready())
    assertNull(Setup.createError)
  }

  @Test fun oldErrorDoesNotBlockANewCreate() {
    open()
    net()
    engine.dlError = "网络断了"
    AppState.draft.reset(store)
    Setup.begin(true)
    until("自己开始下") { engine.dlOkSeq == 1 }
  }

  @Test fun startingAnotherVmOffersToSwitch() {
    open()
    fakeImage()
    val x = store.create("主力机")
    val y = store.create("名字特别长的那一台")
    assertNull(otherRunning(y))
    val p = running(x, true)
    assertEquals("主力机", otherRunning(y)!!.name)
    assertNull("它自己开着，不算挡着自己", otherRunning(x))
    assertFalse(waitingToStart(y))
    startVm(y)
    assertFalse("没确认就关了", p.killed || engine.shuttingDown)
    val d = AppState.dialog!!
    assertEquals("关闭主力机并开启名字特别长的那一台？", d.title)
    assertEquals("关机并开启", d.confirm)
    assertTrue(d.message, d.message!!.contains("未保存的内容将丢失"))
    engine.current = y
    assertEquals("名字特别长的那一台", otherRunning(x)!!.name)
  }

  // ---- 重开 App ----

  @Test fun relaunchGoesThroughTheTrampoline() {
    val c = open()
    fakeImage()
    val vm = store.create("a")
    val p = running(vm, true)
    c.get().relaunch(vm.id)
    idle()
    assertTrue(p.killed)
    assertNull("虚拟机还没停好就走了", shadowOf(c.get()).nextStartedActivity)
    assertFalse(store.prefs().contains("appRelaunch"))
    set("vm", null)
    idle(1200)
    val i = shadowOf(c.get()).nextStartedActivity
    assertEquals(RelaunchActivity::class.java.name, i.component!!.className)
    assertEquals(vm.id, i.getStringExtra("boot"))
    assertEquals(android.os.Process.myPid(), i.getIntExtra("pid", 0))
    assertTrue("没记下是自己重开的", store.prefs().getString("appRelaunch", "")!!.startsWith("${android.os.Process.myPid()} "))
  }

  /** 上次开着 GPU 直通时 App 没了：打开 App 不自动开那台，停在它的详情页；只拦一次 */
  @Test fun noAutoBootRightAfterThePassthroughAppDied() {
    open()
    fakeImage()
    val vm = store.create("a")
    store.setAutoBoot(vm, true)
    vm.gpuMode = GpuPass.TURNIP
    vm.save()
    store.prefs().edit().putString("gpuRunning", vm.id + " " + System.currentTimeMillis()).commit()
    reset()
    AppState.reset()
    open()
    assertEquals(Route.Detail(vm.id), AppState.top)
    assertFalse("自己开机了", engine.running() || engine.busy)
    assertNull(engine.current)
    assertFalse(engine.takeGpuHold(store.find(vm.id)!!))
  }

  @Test fun relaunchWaitsForForeground() {
    val c = open()
    val vm = store.create("a")
    c.pause()
    c.get().onNeedRelaunch(vm)
    idle(1200)
    assertNull(shadowOf(c.get()).nextStartedActivity)
    c.resume()
    idle(1200)
    assertEquals(vm.id, shadowOf(c.get()).nextStartedActivity.getStringExtra("boot"))
  }

  @Test fun trampolineRunsInItsOwnPrivateProcess() {
    val info = app.packageManager.getActivityInfo(android.content.ComponentName(app, RelaunchActivity::class.java), 0)
    assertEquals(app.packageName + ":relaunch", info.processName)
    assertFalse(info.exported)
  }

  @Test fun trampolineWaitsForLeftoversThenKillsThem() {
    val proc = File(app.cacheDir, "proc").apply { mkdirs() }
    fun fake(pid: Int, exe: String) = File(proc, "$pid").also {
      it.mkdirs()
      val target = File(app.cacheDir, "bin/$exe").apply { parentFile!!.mkdirs(); createNewFile() }
      java.nio.file.Files.createSymbolicLink(File(it, "exe").toPath(), target.toPath())
    }
    fake(100, "app_process64")
    fake(101, "libumlandroid.so")
    fake(102, "sh")
    val killed = ArrayList<Int>()
    assertEquals(listOf(101), RelaunchActivity.children(proc))
    val gone = RelaunchActivity.clean(proc, 100, { p ->
      killed += p
      File(proc, "$p").deleteRecursively()
    }, 2000, 200)
    assertTrue(gone)
    assertEquals(listOf(100, 101), killed)  // 先给它自己退的时间，再杀；别的进程不碰
    fake(103, "libvmnet.so")
    assertFalse(RelaunchActivity.clean(proc, 100, {}, 300, 100))  // 杀不掉也只等这么久
    assertTrue(RelaunchActivity.children(File(proc, "没有")).isEmpty())
  }

  @Test fun bootExtraIsUsedOnce() {
    reset()
    engine = VmEngine.get(app)
    val vm = store.create("a")
    val i = Intent(app, VmActivity::class.java).putExtra("boot", vm.id)
    val a = open(i).get()
    assertEquals(Route.Detail(vm.id), AppState.top)
    assertNull(a.intent.getStringExtra("boot"))
    AppState.reset()
    open(Intent(app, VmActivity::class.java).putExtra("boot", vm.id).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
    assertTrue(AppState.top != Route.Detail(vm.id))
  }

  // ---- 通知 ----

  private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()

  @Test fun runningNotificationHasEnterAndStop() {
    val c = open()
    val vm = store.create("主力")
    running(vm, false)
    var n = VmService.running(app)
    assertEquals("「主力」开机中", title(n))
    assertEquals(listOf("关机"), n.actions.map { it.title })
    running(vm, true)
    n = VmService.running(app)
    assertEquals(listOf("进入画面", "关机"), n.actions.map { it.title })
    val go = shadowOf(n.contentIntent).savedIntent
    assertEquals("screen", go.getStringExtra("open"))
    AppState.reset()
    c.newIntent(go)
    assertEquals(Route.Screen(vm.id), AppState.top)
    // 虚拟机关了以后再点旧通知：留在原来的页
    set("vm", null)
    AppState.reset(Route.Detail(vm.id))
    c.newIntent(Intent(app, VmActivity::class.java).putExtra("open", "screen"))
    assertEquals(Route.Detail(vm.id), AppState.top)
  }

  @Test fun stopActionDoesNotPullThePlugOnDoubleTap() {
    open()
    val vm = store.create("a")
    val p = running(vm, true)
    set("console", java.io.OutputStreamWriter(java.io.ByteArrayOutputStream()))
    val s = Robolectric.buildService(VmService::class.java).create().get()
    val i = Intent(app, VmService::class.java).setAction(VmService.ACTION_STOP)
    s.onStartCommand(i, 0, 1)
    assertTrue(engine.shuttingDown)
    s.onStartCommand(i, 0, 2)
    assertFalse(p.killed)
    val n = VmService.running(app)
    assertEquals("「a」正在关机", title(n))
    assertTrue(n.actions == null || n.actions.isEmpty())
  }

  @Test fun downloadNotificationShowsProgress() {
    open()
    engine.downloading = true
    engine.dlWhat = "下载"
    engine.dlDone = 30
    engine.dlTotal = 100
    assertEquals("正在下载系统 30%", title(VmService.running(app)))
    engine.dlWhat = "拆包"
    assertEquals("正在拆包系统镜像 30%", title(VmService.running(app)))
  }

  // ---- 音量键 ----

  @Test fun volumeKeysOnlyGoToTheVmWhereTheyMatter() {
    val a = open().get()
    val vm = store.create("a")
    running(vm, false)
    AppState.reset(Route.Detail(vm.id))
    assertTrue(volKeysToVm())
    running(vm, true)
    assertFalse(volKeysToVm())  // 开好了的详情页：手机自己的音量
    AppState.reset(Route.Detail(vm.id), Route.Screen(vm.id))
    assertTrue(volKeysToVm())
    val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
    val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)
    assertTrue(a.dispatchKeyEvent(down))
    AppState.reset()  // 按着的时候换了页：抬起还是要给虚拟机
    assertTrue(a.dispatchKeyEvent(up))
    val held = VmActivity::class.java.getDeclaredField("volDown").apply { isAccessible = true }.get(a) as Set<*>
    assertTrue(held.isEmpty())
    assertFalse(volKeysToVm())
    AppState.reset(Route.Screen(vm.id))
    store.prefs().edit().putBoolean("volKeys", false).commit()
    assertFalse(volKeysToVm())
  }

  // ---- 长文字 ----

  @Test fun hugeLogIsCopiedAsItsTail() {
    val a = open().get()
    val big = (0 until 60_000).joinToString("\n") { "第 $it 行" }
    a.copy(big)
    val t = app.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
    assertTrue(t.length < MAX_TEXT + 50)
    assertTrue(t.endsWith("第 59999 行"))
    assertTrue(t.lines()[1].startsWith("第 "))
    assertTrue(ShadowToast.getTextOfLatestToast().contains("最后一段"))
    a.copy("短")
    assertEquals("已复制", ShadowToast.getTextOfLatestToast())
  }

  @Test fun hugeLogIsNeverPutInTheShareIntent() {
    val a = open().get()
    a.share("x".repeat(MAX_TEXT + 1), "日志")
    Thread.sleep(200)
    idle()
    val i = shadowOf(a).nextStartedActivity
    if (i != null) assertNull(i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!.getStringExtra(Intent.EXTRA_TEXT))
    a.share("短", "日志")
    val j = shadowOf(a).nextStartedActivity
    assertEquals("短", j.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!.getStringExtra(Intent.EXTRA_TEXT))
  }

  // ---- 主题色 ----

  private fun contrast(a: Color, b: Color): Float {
    val x = a.luminance() + 0.05f
    val y = b.luminance() + 0.05f
    return maxOf(x, y) / minOf(x, y)
  }

  @Test fun everyAccentIsReadable() {
    for (i in ACCENTS.indices) for (dark in listOf(false, true)) {
      val p = Pal(dark, i)
      val n = "${ACCENTS[i].name}${if (dark) "深" else "浅"}"
      // 按钮上的白字（15–17，中等粗细）按样稿的颜色，最低的是蓝色 3.6：够大字和控件的 3，不到小字的 4.5
      assertTrue("$n 按钮", contrast(p.violet, p.onViolet) >= 3.5f)
      for ((w, bg) in listOf("底" to p.bg, "卡片" to p.surface, "二级卡片" to p.tonal, "淡底" to p.violetWash))
        assertTrue("$n 字在$w 上", contrast(p.violetText, bg.compositeOver(p.bg)) >= 4.5f)
    }
  }

  @Test fun accentIsRemembered() {
    open()
    AccentState.set(2)
    AccentState.load(0)
    open()
    assertEquals(2, AccentState.index)
    AccentState.load(99)  // 存坏了也不越界
    assertNotNull(palOf(true))
  }

  // ---- 出图 ----

  @Test fun shots() {
    val a = open().get()
    fakeImage()
    val e = engine
    val main = store.create("主力机").apply { memMb = 5120; lastRun = System.currentTimeMillis() - 3_600_000; save() }
    val other = store.create("测试机").apply { save() }
    AccentState.set(1)
    AppState.reset(Route.AppSettings)
    shot(a, "settings-mint")
    AccentState.set(0)
    // 重新下载：断网等重试
    e.downloading = true
    e.dlWhat = "下载"
    e.dlDone = 312L shl 20
    e.dlTotal = AndroidImage.ZIP_SIZE
    e.dlNote = "网络断了，12 秒后自动重试（第 2 次）"
    Setup.beginDownloadOnly()
    AppState.reset(Route.Home, Route.Preparing)
    shot(a, "redownload-retry")
    e.dlNote = null
    e.dlWhat = "拆包"
    shot(a, "redownload-unpack")
    AppState.reset(Route.Library)
    shot(a, "library-updating")
    e.downloading = false
    e.dlError = "已暂停"
    shot(a, "library-paused")
    AppState.reset()
    shot(a, "home-redownload-paused")
    e.dlDone = 0
    e.dlError = null
    // 另一台开着
    running(main, true)
    AppState.reset(Route.Detail(other.id))
    shot(a, "detail-other-running")
    AppState.reset(Route.Detail(main.id), Route.Ksu(main.id))
    shot(a, "root")
    AppState.reset(Route.Detail(main.id), Route.Trouble(main.id))
    shot(a, "trouble")
    AppState.reset(Route.AppSettings, Route.Help)
    shot(a, "help")
    set("vm", null)
    // 意外停止
    e.stage = VmEngine.DONE
    e.level = VmEngine.ERR
    e.status = "意外停止：被系统杀掉（137）"
    AppState.reset()
    shot(a, "home-crashed")
    AppState.reset(Route.Detail(main.id), Route.Log(main.id))
    shot(a, "logs-crashed")
    AppState.reset(Route.Detail(main.id), Route.VmSettings(main.id))
    shot(a, "vm-settings-mem")
    e.sysError = "手机空间不够"
    Importing.clear()
    Importing.kind = com.xycs.vmbench.rom.RomLook.Kind.SYSTEM
    Importing.began = true
    AppState.reset(Route.NewSystem, Route.Import)
    shot(a, "gsi-failed")
    e.importingSys = true
    e.sysWhat = "解压 system.img"
    e.sysDone = 40
    e.sysAll = 100
    shot(a, "gsi-running")
    e.importingSys = false
    Importing.clear()
  }
}
