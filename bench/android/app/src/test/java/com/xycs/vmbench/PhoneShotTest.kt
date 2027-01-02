package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
    pass(200)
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
    has(t, "已关机", "开机", "上次开机", "隐私权限", "位置 大致 · 相机 图片", "虚拟机设置", "快照", "无", "设备信息", "故障排查")
    hasNot(t, "Bootloader", "截图", "打开")
    run(c)
    engine.rssMb = 3277
    engine.cpuPct = 12
    engine.kernelVersion = "7.2.0-uml"
    engine.bootedAfter = 48
    t = page()
    Readings.setForTest(Reading(LocRead.Coarse, locSince = System.currentTimeMillis() - 180_000))
    draw("$tag-on")
    draw("$tag-on-all", 1300)
    has(t, "运行中", "已开机 2 小时 14 分钟", "打开", "重启", "关机", "安装应用", "截图", "输入文字", "小窗", "处理器", "内存", "存储", "文件与剪贴板")
    tap("存储")
    t = page()
    draw("$tag-usage")
    has(t, "应用和数据", "Linux 7.2", "48 秒")
    AppState.sheet = null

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
    has(t, "没有快照", "没有可保存的内容")
    snaps(c, "刚建好", "装好常用应用", "更新系统之前")
    val half = File(c.dir, "restore.json").apply { writeText("{") }
    has(page(), "快照恢复未完成", "继续恢复")
    draw("$tag-snap-pending")
    half.delete()
    hasNot(page(), "继续恢复")
    run(c)
    t = page()
    draw("$tag-snap")
    has(t, "3 份，共", "替换当前应用和文件", "关机并恢复", "导出", "删除", "重命名", "关机并创建快照", "预计占用 3.4 GB，本机可用 57.0 GB")
    tap("关机并恢复")
    draw("$tag-snap-restore")
    AppState.dialog!!.let {
      has(it.title, "恢复到“更新系统之前”？")
      assertEquals("直接恢复", it.extra)
      assertTrue(it.extraDanger)
    }
    AppState.dialog = null
    tap("关机并创建快照")
    draw("$tag-snap-take")
    AppState.dialog = null
    AppState.reset(Route.Detail(c.id))
    has(page(), "3 份")

    // ---- 设置 ----
    AppState.reset(Route.VmSettings(c.id))
    t = page()
    has(t, "请先关闭虚拟机", "处理器", "内存", "屏幕", "显卡", "打开灵卓时自动开机", "刷新率", "分辨率", "联网", "Wi-Fi", "备份与重置", "高级")
    draw("$tag-set-on")
    AppState.reset(Route.VmSettings(c.id), Route.VmAdvanced(c.id))
    has(page(), "运行模式", "SELinux", "跳过开机引导", "允许 adb 连接", "应用优化")
    AppState.reset(Route.VmSettings(c.id), Route.VmBackup(c.id))
    has(page(), "导出备份", "复制虚拟机", "恢复出厂设置", "删除虚拟机", "请先关闭虚拟机")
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
    has(t, "正在开机", "读取数据", "4/6", "进行中", "查看日志", "停止开机", "已用 48 秒 · 上次 1:32", "7.8 秒", "开机后打开画面")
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
    has(t, "开机失败", "系统服务反复退出", "停在第 5 步：准备应用", "重新开机", "停用 Root 模块后开机", "恢复快照", "3 份", "查看日志", "分享日志", "错误详情")
    hasNot(t, "更换方式", "用安全模式开机", "Bootloader")
    tap("停用 Root 模块后开机")
    draw("$tag-failed-modules")
    has(AppState.dialog!!.title, "停用全部模块？")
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
    has(t, "用安全模式开机", "按原方式重试", "原因不明")
    tap("按原方式重试")
    hasNot(page(), "用安全模式开机")
    // 这次是本机驱动没成：说清楚下次换成什么
    engine.setGpuMode(c, GpuPass.ADRENO)
    val own = "gpuFailAdreno." + c.id
    val was = c.lastRun
    store.prefs().edit().putString(own, CohostGuard.Note(System.currentTimeMillis(), c.id, "x").toText()).commit()
    c.lastRun = 1
    AppState.refresh()
    t = page()
    draw("$tag-failed-own", 1500)
    has(t, "使用本机驱动失败", "下次使用 Turnip")
    c.lastRun = System.currentTimeMillis() + 60_000
    AppState.refresh()
    hasNot(page(), "使用本机驱动失败")
    store.prefs().edit().remove(own).commit()
    engine.setGpuMode(c, GpuPass.STD)
    c.lastRun = was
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
    has(t, "切换到此虚拟机", "同时只能运行一台，“主力机”正在运行", "未开过机")
    tap("切换到此虚拟机")
    has(AppState.dialog!!.title, "切换到“我的虚拟手机二号工作专用”？")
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
    assertEquals("原因不明", failSay(null))
    assertEquals("系统服务反复退出", failSay("系统的服务「zygote」反复退出"))
    assertEquals("被本机系统关闭", failSay("安卓开机要用的服务「x」反复退出（5 次），到不了桌面。后来虚拟机被手机系统关掉了"))
    assertEquals("内核已停止", failSay("虚拟机的内核停了。这就再开一次：原样再开"))
    assertEquals("原因不明", failSay("没到桌面就停了，日志里没看出原因"))
    assertEquals("刚刚开机", uptimeText(30))
    assertEquals("已开机 2 小时 14 分钟", uptimeText(8_050))
    assertEquals("已开机 1 天 1 小时", uptimeText(90_000))
  }
}
