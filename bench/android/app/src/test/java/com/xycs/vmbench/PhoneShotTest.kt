package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * 一台手机的几页（v147 样稿 FPhone、FPrivacy、FBooting、FFailed、FSnapshots，加上设置、Root）：每一种样子、对话框、按钮真的有用。
 * 图在 app/build/ui-shots/phone-*.png，和样稿一样 390×844；-all 是整页
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class PhoneShotTest {
  @get:org.junit.Rule val vmDone = VmDone()
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private lateinit var a: VmActivity
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private val root: View get() = a.window.decorView
  private val app get() = RuntimeEnvironment.getApplication()

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  private fun idle(n: Int = 4) = repeat(n) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  private fun open() {
    org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofHours(9))  // 手机开着有一阵了：能写「已开机 2 小时」
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(app.filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    val lib = File(app.filesDir, "lib").apply { mkdirs() }  // 「开机」要能点：有内核
    app.applicationInfo.nativeLibraryDir = lib.path
    File(lib, "libumlandroid.so").createNewFile()
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = when (f.name) {
        "userdata.img" -> 3_420L shl 20
        "init_boot.img" -> 31L shl 20
        else -> f.length()
      }
      override fun free(d: File) = 57L shl 30
    }
  }

  private var killed = 0
  private val process = object : Process() {
    override fun getOutputStream() = java.io.ByteArrayOutputStream()
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() { killed++ }
  }

  private fun run(c: VmConfig, stage: Int = VmEngine.DONE, sec: Long = 8_040) {
    set("vm", process)
    engine.current = c
    engine.stage = stage
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - sec * 1000
    engine.level = if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
  }

  private fun off() {
    set("vm", null)
    engine.current = null
    engine.level = VmEngine.IDLE
    engine.stage = 0
  }

  private fun lay(v: View, h: Int, mode: Int = View.MeasureSpec.EXACTLY) {
    val w = a.resources.configuration.screenWidthDp * 2
    v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, mode))
    v.layout(0, 0, w, v.measuredHeight)
  }

  /** all = 整页的高（dp） */
  private fun draw(name: String, all: Int = 0) {
    idle()
    val h = (if (all > 0) all else a.resources.configuration.screenHeightDp) * 2
    repeat(2) {
      lay(root, h)
      idle(1)
    }
    val b = Bitmap.createBitmap(root.width, h, Bitmap.Config.ARGB_8888)
    val k = Canvas(b)
    root.draw(k)
    if (AppState.dialog != null) {
      val v = ShadowDialog.getLatestDialog().window!!.decorView
      lay(v, h, View.MeasureSpec.AT_MOST)
      k.drawColor(0x800B0C0F.toInt())
      k.translate(0f, (h - v.height) / 2f)
      v.draw(k)
    }
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "phone-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<SemanticsNode> {
    AppState.refresh()
    idle()
    repeat(2) {  // 按一张很高的纸排，窗口外的行也读得到
      lay(root, 9000)
      idle(1)
    }
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out
  }

  private fun words(n: SemanticsNode): String =
    (n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()).joinToString(" ")

  private fun page() = nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")

  private fun tap(text: String) {
    var n: SemanticsNode? = nodes().lastOrNull { words(it) == text } ?: throw AssertionError("没有「$text」：\n" + page())
    while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
  }

  private fun has(t: String, vararg w: String) = w.forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) }

  private fun hasNot(t: String, vararg w: String) = w.forEach { assertFalse("不该有「$it」：\n$t", t.contains(it)) }

  private fun phone(root: Boolean = false): VmConfig = store.create("主力机").apply {
    lastRun = System.currentTimeMillis() - 3_600_000
    location = DevHub.FUZZY
    camera = CamHub.PICTURE
    bootSec = 92
    if (root) this.root = VmConfig.ROOT_OFFICIAL
    save()
  }

  private fun snaps(c: VmConfig, vararg names: String) {
    StoreFixture.img(c.userdata(), 1, false)
    StoreFixture.put(BootLoader.initBoot(c.dir), 1)
    for (n in names) SnapshotStore.take(store, c, n, null)
    snapRev++
  }

  private fun states(tag: String) {
    open()
    val c = phone()
    // ---- 这台的页面 ----
    AppState.reset(Route.Detail(c.id))
    var t = page()
    draw("$tag-off")
    has(t, "已关机", "开机", "上次开机", "隐私权限", "位置 大致 · 相机 图片 · 传感器 关闭", "系统", "快照", "还没有", "手机信息", "屏幕、性能、系统、连接、数据", "出问题了")
    hasNot(t, "Bootloader", "截图", "进入手机")
    run(c)
    engine.rssMb = 3277
    engine.cpuPct = 12
    engine.kernelVersion = "7.2.0-uml"
    engine.bootedAfter = 48
    t = page()
    Readings.setForTest(Reading(LocRead.Coarse, locSince = System.currentTimeMillis() - 180_000))
    draw("$tag-on")
    draw("$tag-on-all", 1300)
    has(t, "运行中", "已开机 2 小时 14 分", "进入手机", "重启", "关机", "装应用", "传文件", "截图", "全部", "处理器", "内存", "应用和数据", "Linux 7.2", "48 秒")
    tap("全部")
    draw("$tag-tools")
    assertEquals(listOf("装应用", "传文件、剪贴板", "截图", "输入文字", "日志和命令行", "自检", "小窗"), AppState.dialog!!.items)
    AppState.dialog = null

    // ---- 隐私权限 ----
    AppState.reset(Route.Privacy(c.id))
    t = page()
    has(t, "位置", "误差约 3 公里", "相机", "用测试画面代替拍摄画面", "传感器", "已关闭", "全部关闭", "使用记录")
    hasNot(t, "正在使用")
    Readings.setForTest(Reading(LocRead.Coarse, locSince = System.currentTimeMillis() - 180_000))
    draw("$tag-privacy")
    draw("$tag-privacy-all", 1200)
    Readings.setForTest(Reading(LocRead.Fine, true, true, 1, 1, 1))
    draw("$tag-privacy-three", 1200)
    c.lat = 30.24321
    c.lng = 120.15012
    c.location = DevHub.FIXED
    CamPicture.file(c.dir).outputStream().use { o ->
      Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF1B5560.toInt()) }.compress(Bitmap.CompressFormat.JPEG, 80, o)
    }
    c.camera = CamHub.OFF
    page()
    c.camera = CamHub.PICTURE
    t = page()
    draw("$tag-privacy-place")
    has(t, "自选地点", "30.24321, 120.15012", "更改", "用图片代替拍摄画面", "更换图片")

    // ---- 快照 ----
    off()
    AppState.reset(Route.Snapshots(c.id))
    t = page()
    draw("$tag-snap-empty")
    has(t, "还没有快照", "没有东西可以存", "什么时候拍")
    snaps(c, "刚建好", "装好常用应用", "更新系统之前")
    val half = File(c.dir, "restore.json").apply { writeText("{") }
    has(page(), "上次恢复快照做到一半停了", "接着做完", "先把上次的恢复做完")
    draw("$tag-snap-pending")
    half.delete()
    hasNot(page(), "接着做完")
    run(c)
    t = page()
    draw("$tag-snap")
    has(t, "3 份快照", "恢复会换掉现在的应用和文件。", "关机并恢复", "导出备份", "删除", "改名", "关机并拍快照", "这次约占 3.4 GB，你的手机还剩 57.0 GB")
    tap("关机并恢复")
    draw("$tag-snap-restore")
    AppState.dialog!!.let {
      has(it.title, "恢复到「更新系统之前」？")
      assertEquals("直接恢复", it.extra)
      assertTrue(it.extraDanger)
    }
    AppState.dialog = null
    tap("关机并拍快照")
    draw("$tag-snap-take")
    AppState.dialog = null
    AppState.reset(Route.Detail(c.id))
    has(page(), "3 份")

    // ---- 设置 ----
    AppState.reset(Route.VmSettings(c.id))
    t = page()
    has(t, "需先关闭虚拟机", "处理器", "内存", "屏幕", "显卡", "启动灵卓时自动开机", "刷新率", "分辨率", "联网", "Wi-Fi", "备份与重置", "高级")
    draw("$tag-set-on")
    AppState.reset(Route.VmSettings(c.id), Route.VmAdvanced(c.id))
    has(page(), "运行模式", "SELinux", "跳过开机引导", "允许 adb 连接", "应用优化")
    AppState.reset(Route.VmSettings(c.id), Route.VmBackup(c.id))
    has(page(), "导出备份", "复制虚拟机", "恢复出厂设置", "删除虚拟机", "需先关闭虚拟机")
    AppState.reset(Route.VmSettings(c.id))
    off()
    c.memMb = 4096
    page()
    draw("$tag-set")
    draw("$tag-set-all", if (tag == "big") 3200 else 2300)
    c.memMb = 0

    // ---- 开机中 ----
    run(c, 3, 48)
    engine.stageAt[2] = 1.4
    engine.stageAt[3] = 9.2
    AppState.reset(Route.Detail(c.id))
    t = page()
    draw("$tag-boot")
    has(t, "开机中", "正在打开你的数据", "第 4 步，共 6 步。", "正在做", "看日志", "停止开机", "已用 48 秒", "上次用了 92 秒", "7.8 秒", "开好后进入画面")
    tap("停止开机")
    has(AppState.dialog!!.title, "停止开机？")
    AppState.dialog = null
    off()

    // ---- 没开起来 ----
    c.root = VmConfig.ROOT_OFFICIAL
    engine.current = c
    engine.stage = 5
    engine.level = VmEngine.ERR
    engine.status = "开机失败：安卓开机要用的服务「zygote」反复退出（5 次），到不了桌面。没有可换的开机方式。请复制诊断摘要发给开发者"
    t = page()
    draw("$tag-failed")
    has(t, "没开起来", "开到一半停了，\n系统服务反复退出", "停在第 5 步，共 6 步：准备运行应用", "再开一次", "停用模块再开", "恢复快照", "3 份", "看日志", "把日志发给开发者", "到不了桌面")
    hasNot(t, "换个方式再开", "没有动", "Bootloader")
    tap("停用模块再开")
    draw("$tag-failed-modules")
    has(AppState.dialog!!.title, "停用所有模块再开？")
    AppState.dialog = null
    // 下次真的会换一样
    engine.setRunMode(1)
    val d = BootDoctor(null)
    d.off.add(BootDoctor.Remedy.SAFE)
    BootDoctor.Memory(engine.recoveryKey(c), BootDoctor.Memory.NEXT, d, "", null, System.currentTimeMillis()).save(File(c.dir, BootDoctor.Memory.FILE))
    engine.status = "意外停止：没看懂"
    t = page()
    draw("$tag-failed-way")
    draw("$tag-failed-way-all", 1500)
    has(t, "换个方式再开", "这次用安全模式再开，会慢一些，你的设置不会变。", "按原来的方式再试", "还不知道为什么")
    tap("按原来的方式再试")
    hasNot(page(), "换个方式再开")
    engine.setRunMode(0)
    off()
    c.root = VmConfig.ROOT_NONE

    // ---- Root ----
    c.lastRun = System.currentTimeMillis()
    AppState.reset(Route.Ksu(c.id))
    t = page()
    draw("$tag-root")
    has(t, "未安装", "init_boot", "原版", "版本", "安装 Root", "手动安装")
    AppState.reset(Route.Ksu(c.id), Route.KsuManual(c.id))
    has(page(), "导入 init_boot", "导出 init_boot", "安装管理器", "复制 init_boot 和 kernelsu.ko", "刷入已修补的镜像并重启", "开机后可用")
    AppState.reset(Route.Ksu(c.id))
    run(c)
    engine.ksuLoaded = true
    engine.ksuManager = VmEngine.KSU_FAMILIES[0][2].split(" ")[0]
    t = page()
    draw("$tag-root-on")
    draw("$tag-root-on-all", 1300)
    has(t, "已生效", "已安装", "打开管理器", "修补并重启", "移除 Root 并重启")
    engine.ksuLoaded = null
    engine.ksuManager = null
    off()
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  @Test fun light() = states("light")

  @Test @Config(qualifiers = "+night") fun dark() = states("dark")

  @Test @Config(fontScale = 1.5f) fun bigFont() = states("big")

  /** 另一台开着：换过来；名字很长、窄屏也放得下 */
  @Test @Config(qualifiers = "+w340dp-h720dp-xhdpi") fun narrowAndSwitching() {
    open()
    val c = phone()
    val o = store.create("我的虚拟手机二号工作专用")
    run(c)
    AppState.reset(Route.Detail(o.id))
    val t = page()
    draw("narrow-switch")
    has(t, "换到这台", "同时只能开一台，「主力机」现在开着", "还没开过机")
    tap("换到这台")
    has(AppState.dialog!!.title, "关掉主力机，开我的虚拟手机二号工作专用？")
    AppState.dialog = null
    AppState.reset(Route.Detail(c.id))
    page()
    draw("narrow-on")
    off()
    run(o, 5, 12)
    AppState.reset(Route.Detail(o.id))
    page()
    draw("narrow-boot")
    off()
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  /** 引擎一直在说话、内容没变：放真画面的那一层不重画（画面还是同一个 VmScreen，没被重新量过） */
  @Test fun theLivePictureStaysStill() {
    open()
    val c = phone()
    run(c)
    AppState.reset(Route.Detail(c.id))
    page()
    val v = liveScreen!!.get()!!
    assertTrue(v.isAttachedToWindow)
    var layouts = 0
    v.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layouts++ }
    repeat(5) {
      engine.cpuPct = 10 + it
      engine.rssMb = 1000L + it
      AppState.refresh()
      idle(1)
    }
    assertEquals(0, layouts)
    assertTrue(v === liveScreen!!.get() && v.isAttachedToWindow)
    off()
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  /** 权限的几种不顺：没地方先问、系统没允许留在原来的、只给了大概 */
  @Test fun privacyKeepsTheOldChoiceUntilItWorks() {
    open()
    val c = store.create("主力机")
    AppState.reset(Route.Privacy(c.id))
    hasNot(page(), "正在使用")
    tap("指定")
    assertEquals("地点", AppState.dialog!!.title)
    assertEquals("没选好以前不变", DevHub.OFF, c.location)
    AppState.dialog!!.onConfirm("30.24, 120.15")
    AppState.dialog = null
    assertEquals(DevHub.FIXED, c.location)
    has(page(), "更改")
    tap("开启")
    AppState.dialog = null
    assertEquals(DevHub.REAL, c.sensors)
    tap("大致")
    val r = shadowOf(a).lastRequestedPermission
    a.onRequestPermissionsResult(r.requestCode, r.requestedPermissions, IntArray(r.requestedPermissions.size) { -1 })
    idle()
    assertEquals("不允许就留在原来的", DevHub.FIXED, c.location)
    AppState.dialog = null
    has(page(), "前往设置")
    draw("privacy-refused")
    shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_COARSE_LOCATION)
    ctl.pause().resume()  // 去手机设置里打开，再回来
    hasNot(page(), "前往设置")
    tap("大致")
    assertEquals(DevHub.FUZZY, c.location)
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  /** 引擎一直在说话：权限页那三项、Root 的状态都不重算；真的变了才算 */
  @Test fun noiseChangesNothing() {
    open()
    val c = phone()
    run(c)
    val now = permNow(c)
    val key = ksuKey(c)
    engine.cpuPct = 55
    engine.rssMb = 2222
    engine.post("随便一行日志")
    AppState.refresh()
    assertEquals(now, permNow(c))
    assertEquals(key, ksuKey(c))
    c.location = DevHub.OFF
    assertFalse(now == permNow(c))
    val seen = hashSetOf(key)
    engine.ksuLoaded = true
    assertTrue(seen.add(ksuKey(c)))
    off()
    assertTrue(seen.add(ksuKey(c)))
    c.root = VmConfig.ROOT_NOVA
    assertTrue(seen.add(ksuKey(c)))
    set("job", "修补 init_boot")
    assertTrue(seen.add(ksuKey(c)))
    set("job", null)
    engine.ksuLoaded = null
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  @Test fun shortReasons() {
    assertEquals("还不知道为什么", failSay(null))
    assertEquals("系统服务反复退出", failSay("系统的服务「zygote」反复退出"))
    assertEquals("被你的手机关掉了", failSay("安卓开机要用的服务「x」反复退出（5 次），到不了桌面。后来虚拟机被手机系统关掉了"))
    assertEquals("虚拟机的内核停了", failSay("虚拟机的内核停了。这就再开一次：原样再开"))
    assertEquals("还不知道为什么", failSay("没到桌面就停了，日志里没看出原因"))
    assertEquals("刚开好", uptimeText(30))
    assertEquals("已开机 2 小时 14 分", uptimeText(8_050))
    assertEquals("已开机 1 天 1 小时", uptimeText(90_000))
    assertNull(inUseTag(Reading()))
    assertEquals("定位、传感器使用中", inUseTag(Reading(LocRead.Fine, sensors = true)))
  }
}
