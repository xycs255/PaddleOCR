package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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

/** 设置、工具面板、日志、M0 基准、开发与测试、传输、说明（v147 样稿 FSettings、FTools，其余没有样稿）。图在 app/build/ui-shots/pages-*.png，宽 390，长页面整页画出来 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class PagesShotTest {
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    c = store.create("主力机").apply { location = DevHub.FUZZY; bootSec = 96; save() }
  }

  @After fun close() {
    Readings.setForTest(Reading())
    ScreenRec.state = VmRecorder.IDLE
    set("smoothLabel", null)
    set("shuttingDown", false)
    set("vm", null)
    set("console", null)
    engine.current = null
    engine.level = 0
    AppState.dialog = null
    store.prefs().edit().remove("smoothBtn").apply()
    ctl.pause().stop().destroy()
    idle()
    VmGfx.setForTest(null, null)
  }

  private fun set(f: String, v: Any?) {
    val k = VmEngine::class.java.declaredFields.firstOrNull { it.name == f } ?: return
    k.isAccessible = true
    k.set(engine, v)
  }

  private fun run(stage: Int = VmEngine.DONE) {
    set("vm", object : Process() {
      override fun getOutputStream() = null
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    engine.current = c
    engine.stage = stage
    engine.bootedAfter = 92
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.kernelVersion = "7.2.0-rc4-uml"
    engine.level = if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
    for (l in listOf("[   41.120] init: starting service 'apexd'...", "[   47.502] apexd: Activated 31 packages",
      "[   48.001] init: Service 'vold' exited with status 1", "\$ getprop sys.boot_completed")) engine.post(l)
  }

  private fun idle() = repeat(4) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  /** h = 0：先按很高的纸排一遍，画到最后一行有字的地方 */
  private fun shot(name: String, dp: Int = 0, refresh: Boolean = true) {
    if (refresh) AppState.refresh()  // 刷新会按引擎重算「正在读取」，自己填的就没了
    idle()
    val w = a.resources.configuration.screenWidthDp * 2
    fun lay(h: Int) {
      root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, w, h)
      idle()
    }
    val screen = a.resources.configuration.screenHeightDp * 2
    var h = if (dp > 0) dp * 2 else screen
    if (dp == 0) {
      lay(16000)
      // 底部导航、底栏贴着纸的最下面，不算；有它们的页面多留一截
      val ends = nodes().filter { n -> n.config.getOrNull(SemanticsProperties.Text) != null }.map { it.boundsInRoot.bottom }
      val end = ends.filter { it < 15400 }.max().toInt() + if (ends.any { it >= 15400 }) 240 else 48
      h = end.coerceIn(screen, 16000)
    }
    lay(h)
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "pages-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<SemanticsNode> {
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

  private fun words(n: SemanticsNode) = ((n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) +
    (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())).joinToString(" ")

  private fun text(): String = nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")
  private fun has(vararg w: String) = text().let { t -> w.forEach { assertTrue("少了「$it」：\n$t", t.contains(it)) } }

  private fun tap(text: String) {
    var n: SemanticsNode? = nodes().last { words(it) == text }
    while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
  }

  private fun go(name: String, vararg r: Route) {
    AppState.reset(*r)
    shot(name)
  }

  private fun pages(tag: String) {
    go("$tag-settings", Route.AppSettings)
    has("外观", "跟随手机", "主题色", "虚拟手机开着时", "屏幕常亮", "留在后台", "停用子进程限制", "开机好了通知我", "更多", "存储", "搜设置，比如「120Hz」", "运行方式", "快速模式", "安全模式", "开发与测试", "帮助和关于")
    shot("$tag-settings-screen", 844)
    tap("更多")
    assertEquals(Route.MoreSettings, AppState.top)
    shot("$tag-more")
    has("声音", "音量键给虚拟手机", "语言和时区跟随手机", "电量跟随手机", MemGive.TITLE, VmEngine.LEAN_TITLE)
    go("$tag-about", Route.AppSettings, Route.About)
    has("使用说明", "版本")
    go("$tag-help", Route.AppSettings, Route.About, Route.Help)
    has("用「Root」页或没开起来那一页里的「停用模块再开」")
    assertFalse("「安全模式」是运行方式的名字", text().contains("安全模式"))
    go("$tag-developer", Route.AppSettings, Route.Developer)
    for (p in DevPart.entries) go("$tag-dev-${p.name.lowercase()}", Route.AppSettings, Route.Developer, Route.DevGroup(p))
    go("$tag-lab", Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Test), Route.Lab)
    go("$tag-bench", Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Test), Route.Bench)
    go("$tag-transfer-off", Route.Detail(c.id), Route.Transfer(c.id))
    has("发送文件", "取回文件", "安装应用", "已关机", "共享剪贴板")
    run(4)
    go("$tag-logs-booting", Route.Detail(c.id), Route.Log(c.id))
    tap("全部")  // 停在哪个标签是记着的，上一遍停在「历史」
    set("console", java.io.OutputStreamWriter(java.io.ByteArrayOutputStream()))
    shot("$tag-logs-screen", 844)
    has("控制台", "logcat -d", "执行命令")
    set("console", null)
    tap("开机步骤")
    shot("$tag-logs-steps")
    File(c.logs().apply { mkdirs() }, "digest-20261225-093000.txt").writeText("==开机==\n编的摘要\n")
    tap("历史")
    shot("$tag-logs-history")
    go("$tag-logs-file", Route.Detail(c.id), Route.Log(c.id), Route.LogFile(c.id, File(c.logs(), "digest-20261225-093000.txt").path))
    run()
    c.clipSync = true
    TransferLog.of(c.dir).let { l ->
      l.add(TransferLog.SEND, "说明书.pdf", 3L shl 20)
      l.end(l.add(TransferLog.APK, "一个名字很长很长很长很长的应用安装包.apk", 48L shl 20), TransferLog.FAIL, "签名对不上")
    }
    go("$tag-transfer", Route.Detail(c.id), Route.Transfer(c.id))
    go("$tag-floating", Route.Detail(c.id), Route.Floating(c.id))
    go("$tag-trouble", Route.Detail(c.id), Route.Trouble(c.id))
    go("$tag-selfcheck", Route.Detail(c.id), Route.SelfCheck(c.id))
    AppState.reset(Route.Detail(c.id))
    tools(tag, false)
  }

  private fun tools(tag: String, land: Boolean) {
    val h = a.resources.configuration.screenHeightDp
    val on = mutableStateOf(true)
    if (tag == "big") store.prefs().edit().putBoolean("smoothBtn", true).apply()
    a.setContent { AppTheme(tag == "dark") { Box(Modifier.fillMaxSize().background(Color(0xFF1B5560))); ToolsSheetHost(c, on, land) } }
    shot("$tag-tools", h)
    has("输入文字", "截图", "录屏", "安装应用", "发送文件", "取回文件", "共享剪贴板", "小窗", "电源键", "音量 −", "音量 +", "刷新率", "自动", "快照", "虚拟机设置", "自检", "重启、关机")
    assertFalse(text(), text().contains("正在读取"))
    Readings.setForTest(Reading(LocRead.Coarse, true, true, 1766629260000, 1766629260000, 1766629260000))
    ScreenRec.state = VmRecorder.RECORDING
    shot("$tag-tools-busy", h, false)
    has("正在使用位置", "正在使用相机", "正在使用传感器", "关闭", "停止 0")
    // 点了马上改成关闭
    nodes().first { words(it).startsWith("关闭, 正在使用位置") }.config[SemanticsActions.OnClick].action!!()
    idle()
    assertEquals(DevHub.OFF, c.location)
    Readings.setForTest(Reading())
    ScreenRec.state = VmRecorder.IDLE
    tap("取回文件")
    assertFalse(on.value)
    assertEquals(Route.GuestFiles(c.id), AppState.top)
  }

  /** 各种测试页的结果、M0 基准有数据、远程测试 */
  private fun checks(tag: String) {
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    val now = System.currentTimeMillis()
    c.logs().mkdirs()
    // M0 基准：编的数字，两种模式各一份
    for ((slot, k) in listOf("seccomp" to 9.0, "cohost" to 1.4)) {
      val r = PerfCompare.Rec().apply { at = now; app = ver; mode = slot; cpus = 6 }
      PerfCompare.ROWS.forEachIndexed { i, x ->
        r.host[x[0] as String] = x[2] as Double
        r.vm[x[0] as String] = (x[2] as Double) * (k + i * 0.3)
      }
      store.prefs().edit().putString("perf.$slot", r.toText()).apply()
    }
    go("$tag-lab-result", Route.Lab)
    has("M0 基准", "综合倍数", "系统调用", "宿主耗时", "两种模式对比", "测试记录")
    tap("快速模式")
    shot("$tag-lab-result2")
    // 自检
    SelfCheck.Report(now, ver, listOf(
      SelfCheck.Item("shell", "命令通道", SelfCheck.OK, "root 身份，安卓 14，来回 0.4 秒"),
      SelfCheck.Item("sound", "声音", SelfCheck.FAIL, "虚拟机里放了，手机这边没收到（虚拟机的声音服务没用上这张声卡？）"),
      SelfCheck.Item("net", "网络", SelfCheck.SKIP, "这台没开网络"),
    )).save(File(c.logs(), SelfCheck.FILE))
    go("$tag-check-self", Route.Detail(c.id), Route.SelfCheck(c.id))
    has("没过 1 项")
    // 同址逐项
    CohostCheck.Report(now, ver, "6 核 4096 MB").apply {
      end = CohostCheck.Report.DONE
      results.forEachIndexed { i, x ->
        x.state = CohostCheck.OK
        x.why = "31 项检查都对"
        if (CohostCheck.STEPS[i].col != null) x.ns["getpid"] = 95.0 * (i + 1)
      }
      get("accelTmpl").run {
        state = CohostCheck.FAIL
        why = "同址进程的宿主进程死了（borrower）"
        lines = mutableListOf("Kernel panic - not syncing: cohost: borrower host pid 24011 is gone under a live task")
      }
    }.save(File(c.logs(), CohostCheck.FILE))
    go("$tag-check-cohost", Route.Developer, Route.CohostCheck(c.id))
    // 内核能力
    KernelCheck.Report(now, ver, "安全模式，6 核 4096 MB").let {
      it.end = KernelCheck.Report.ENDED
      VmEngine.kernelCheckLog(c).writeText(it.headLine() + "\nKC begin api=0 rows=2\nKC run sys.memfd_ashmem_size\n" +
        "KC miss fatal sys.memfd_ashmem_size api=36-99 ASHMEM_GET_SIZE errno=25 | libcutils 认不出 memfd，system_server 起不来\n" +
        "KC run sched.uclamp\nKC miss part sched.uclamp api=31-99 sched_setattr uclamp errno=95 | 按任务调频提示\n" +
        "KC done api=0 ok=0 fatal=1 part=1 skip=0 stuck=0 ms=1\nvinit: kcheck exit 0\n" + it.tailLine() + "\n")
    }
    go("$tag-check-kernel", Route.Developer, Route.KernelCheck(c.id))
    // 磁盘加密测速
    DiskCheck.Report(now, ver, "安全模式，6 核 1024 MB").let {
      it.end = KernelCheck.Report.ENDED
      VmEngine.diskCheckLog(c).writeText(it.headLine() + "\n" + DiskCheckTest.rows(12, 0.95, 1.16, 0.02) + DiskCheckTest.GOOD + DiskCheckTest.DONE +
        "DISK-FILE plain ok\nDISK-FILE merged ok\nDISK-FILE enc ok\n" + it.tailLine() + "\n")
    }
    go("$tag-check-disk", Route.Developer, Route.DiskCheck(c.id))
    go("$tag-check-gpu", Route.Developer, Route.GpuCheck(c.id))
    // 远程测试
    val fake = FakeLabControl()
    val local = FakeLocal()
    LabUi.install({ fake }, { local })
    fake.settings = com.xycs.vmbench.labapp.LabSettings.defaults().withRepo("someone", "vmlab-private")
    fun info(ph: com.xycs.vmbench.labapp.SessionInfo.Phase) = com.xycs.vmbench.labapp.SessionInfo.Builder().apply {
      phase = ph; tokenSet = true; keySet = true; tokenLast4 = "ab12"; kid = "k1"; notificationsOk = true; engineLinked = true
      durationMs = 1_800_000; remainingMs = 1_680_000; handled = 6; currentAction = "bench.m0"
    }.build()
    try {
      fake.info = info(com.xycs.vmbench.labapp.SessionInfo.Phase.OFF)
      local.submit("lab.ping", emptyMap())
      go("$tag-remote", Route.Developer, Route.RemoteLab)
      tap("开启远程测试")
      shot("$tag-remote-panel")
      fake.push(info(com.xycs.vmbench.labapp.SessionInfo.Phase.ON))
      shot("$tag-remote-on")
      AppState.reset(Route.Developer)
      idle()
      fake.info = info(com.xycs.vmbench.labapp.SessionInfo.Phase.OFF)
      go("$tag-remote-secrets", Route.Developer, Route.RemoteLab, Route.RemoteLabSecrets)
    } finally {
      LabUi.install(null, null)
      com.xycs.vmbench.labapp.engine.LabFg.keepScreenOn = false
    }
  }

  @Test fun lightChecks() = checks("light")
  @Test @Config(qualifiers = "+night") fun darkChecks() = checks("dark")
  @Test @Config(fontScale = 1.5f) fun bigChecks() = checks("big")
  @Test fun light() = pages("light")
  @Test @Config(qualifiers = "+night") fun dark() = pages("dark")
  @Test @Config(fontScale = 1.5f) fun big() = pages("big")
  @Test @Config(qualifiers = "+w844dp-h390dp-land-xhdpi") fun landscape() { run(); tools("land", true) }
}
