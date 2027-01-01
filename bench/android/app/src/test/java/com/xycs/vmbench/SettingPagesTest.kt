package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * 设置这一块的每一页：设置、更多设置、存储、开发者选项和子页、各种测试页、日志、故障排查、使用说明、关于、远程测试。
 * 中英文、深浅色、320 宽字 1.5 倍、横屏各画一遍，图在 app/build/ui-shots/set-*.png（长页面整页画出来）。
 * 每一页都量：字没被截断、没叠在一起，能点的不小于 44，没伸到屏幕外面；英文界面里没有中文（测试结果、引擎说的话、日志正文除外）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class SettingPagesTest {
  @get:Rule val close = CloseScreens()
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView
  private val bad = ArrayList<String>()
  private var tag = ""

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    c = store.create(if (Words.zh()) "主力机" else "Main").apply { location = DevHub.FUZZY; bootSec = 52; save() }
    File(c.dir, "userdata.img").writeBytes(ByteArray(300_000))
    store.create(if (Words.zh()) "测试机" else "Test").save()
  }

  @After fun done() {
    set("vm", null)
    set("console", null)
    engine.current = null
    engine.level = 0
    AppState.dialog = null
    LabUi.install(null, null)
    com.xycs.vmbench.labapp.engine.LabFg.keepScreenOn = false
    VmGfx.setForTest(null, null)
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).run {
    isAccessible = true
    set(engine, v)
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
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.bootedAfter = 52
    for (i in 1..stage.coerceAtMost(9)) engine.stageAt[i] = i * 4.6
    engine.kernelVersion = "7.2.0-rc4-uml"
    engine.level = if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
    for (l in listOf("[   41.120] init: starting service 'apexd'...", "[   47.502] apexd: Activated 31 packages",
      "[   48.001] init: Service 'vold' exited with status 1", "\$ getprop sys.boot_completed", "1")) engine.post(l)
  }

  private fun idle(n: Int = 4) = repeat(n) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    Thread.sleep(10)
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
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

  private fun words(n: SemanticsNode) = (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())
  private fun texts() = nodes().flatMap(::words)
  private fun has(vararg w: Int) = texts().let { t -> for (x in w) assertTrue("少了「${a.getString(x)}」：$t", a.getString(x) in t) }

  private fun tap(text: String) {
    var n: SemanticsNode? = nodes().lastOrNull { text in words(it) }
    assertTrue("没有「$text」：${texts()}", n != null)
    while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
  }

  private fun tap(id: Int) = tap(a.getString(id))

  private val wide get() = a.resources.configuration.screenWidthDp * 2
  private val high get() = a.resources.configuration.screenHeightDp * 2

  private fun lay(h: Int) {
    for (x in listOf(h + 2, h)) {
      root.measure(View.MeasureSpec.makeMeasureSpec(wide, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(x, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, wide, x)
      idle(2)
    }
  }

  private val han = Regex("[\\u4e00-\\u9fff]")

  /** report = 正文里本来就有中文（测试结果、日志） */
  private fun check(name: String, h: Int, report: Boolean) {
    class T(val s: String, val b: androidx.compose.ui.geometry.Rect)
    val seen = ArrayList<T>()
    for (n in nodes()) {
      val b = n.boundsInRoot
      if (b.width <= 0 || b.height <= 0) continue
      if (n.config.contains(SemanticsActions.OnClick) && !n.config.contains(SemanticsProperties.Disabled)) {
        // 被滚动的边切掉的不算
        if (n.size.width < 88 || n.size.height < 88) bad += "$tag-$name：「${n.children.flatMap(::words).ifEmpty { words(n) }}」只有 ${n.size}"
        if (b.left < -1 || b.right > wide + 1) bad += "$tag-$name：「${words(n)}」伸到外面 $b"
      }
      val t = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: continue
      if (t.isBlank()) continue
      val r = ArrayList<TextLayoutResult>()
      n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(r)
      r.firstOrNull()?.let { x -> if (x.didOverflowHeight || (0 until x.lineCount).any(x::isLineEllipsized)) bad += "$tag-$name：「$t」没显示全" }
      if (!Words.zh() && !report && han.containsMatchIn(t) && "灵卓" !in t && t !in setOf("简体中文", "跟随系统")) bad += "$tag-$name：英文界面里有「$t」"
      seen += T(t, b)
    }
    // 顶栏压着滚动内容是正常的，只在整页画出来时比
    if (h > high) for (i in seen.indices) for (j in i + 1 until seen.size) {
      val x = seen[i].b.intersect(seen[j].b)
      if (x.width > 2 && x.height > 4) bad += "$tag-$name：「${seen[i].s}」和「${seen[j].s}」叠在一起"
    }
  }

  private fun shot(name: String, screen: Boolean = false, report: Boolean = false, refresh: Boolean = true) {
    if (refresh) AppState.refresh()
    idle()
    var h = high
    if (!screen) {
      lay(16000)
      val ends = nodes().filter { it.config.getOrNull(SemanticsProperties.Text) != null }.map { it.boundsInRoot.bottom }
      h = (ends.filter { it < 15400 }.max().toInt() + if (ends.any { it >= 15400 }) 240 else 60).coerceIn(high + 2, 16000)
    }
    lay(h)
    val b = Bitmap.createBitmap(wide, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "set-$tag-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    check(name, h, report)
  }

  private fun go(name: String, vararg r: Route, screen: Boolean = false, report: Boolean = false) {
    AppState.reset(*r)
    shot(name, screen, report)
  }

  private fun type(s: String) {
    nodes().first { it.config.contains(SemanticsActions.SetText) }.config[SemanticsActions.SetText].action!!(AnnotatedString(s))
    idle()
  }

  private fun pages(t: String) {
    tag = t
    go("settings", Route.AppSettings)
    has(R.string.setting_mode_fast, R.string.setting_mode_safe, R.string.setting_storage, R.string.setting_dev, R.string.setting_about)
    shot("settings-screen", true)
    type(if (Words.zh()) "刷新率" else "refresh")
    shot("search")
    type("zzzz")
    shot("search-none", true)
    go("more", Route.AppSettings, Route.MoreSettings)
    go("storage", Route.AppSettings, Route.Storage)
    has(R.string.setting_st_used, R.string.setting_st_cache, R.string.setting_st_wipe)
    go("about", Route.AppSettings, Route.About, screen = true)
    shot("about-all")
    go("licenses", Route.AppSettings, Route.About, Route.Licenses)
    go("third", Route.AppSettings, Route.About, Route.ThirdParty)
    go("license-text", Route.AppSettings, Route.About, Route.LicenseText("mit.txt"), screen = true)
    go("help", Route.AppSettings, Route.About, Route.Help)
    go("dev", Route.AppSettings, Route.Developer)
    store.prefs().edit().putBoolean("accelSvc", true).putString("extraArgs", "loglevel=7 cohost_spawn_spin=2000").putBoolean(GuestRefresh.PIN_PREF, false).commit()
    go("dev-changed", Route.AppSettings, Route.Developer)
    for (p in DevPart.entries) go("dev-${p.name.lowercase()}", Route.AppSettings, Route.Developer, Route.DevGroup(p))
    for (s in DevSub.entries) go("devsub-${s.name.lowercase()}", Route.AppSettings, Route.Developer, Route.DevMore(s))
    store.prefs().edit().clear().commit()
    go("trouble-off", Route.Detail(c.id), Route.Trouble(c.id))
    tapLogBack()
    go("log-off", Route.Detail(c.id), Route.Log(c.id), screen = true)
    run(4)
    go("log-booting", Route.Detail(c.id), Route.Log(c.id), screen = true, report = true)
    run()
    set("console", java.io.OutputStreamWriter(java.io.ByteArrayOutputStream()))
    shot("log", true, report = true)
    has(R.string.setting_log_console, R.string.setting_log_follow, R.string.setting_log_share, R.string.setting_log_copy)
    tap(R.string.setting_log_steps)
    shot("log-steps")
    c.logs().mkdirs()
    File(c.logs(), "boot-20261225-093000.txt").writeText("==开机==\n编的摘要\n")
    tap(texts().first { it.startsWith(a.getString(R.string.setting_log_errors)) })
    shot("log-errors", true, report = true)
    tap(texts().first { it.startsWith(a.getString(R.string.setting_log_hist)) })
    shot("log-history")
    go("log-file", Route.Detail(c.id), Route.Log(c.id), Route.LogFile(c.id, File(c.logs(), "boot-20261225-093000.txt").path), screen = true, report = true)
    tapLogBack()
    go("trouble", Route.Detail(c.id), Route.Trouble(c.id))
    set("console", null)
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }

  /** 停在哪个标签是记着的：换回「全部」 */
  private fun tapLogBack() {
    AppState.reset(Route.Detail(c.id), Route.Log(c.id))
    idle()
    lay(high)
    tap(R.string.setting_log_all)
  }

  /** 各种测试页：没测过的、有结果的 */
  private fun tests(t: String) {
    tag = t
    val dev = arrayOf(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Test))
    run()
    for ((n, r) in listOf("check" to Route.SelfCheck(c.id), "each" to Route.CohostCheck(c.id), "kcheck" to Route.KernelCheck(c.id), "disk" to Route.DiskCheck(c.id), "kperf" to Route.KPerf,
      "gpu" to Route.GpuCheck(c.id), "bench" to Route.Bench, "gap" to Route.Gap, "slide" to Route.SlideTest, "m0" to Route.Lab)) go("$n-none", *dev, r)
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    val now = System.currentTimeMillis()
    c.logs().mkdirs()
    for ((slot, k) in listOf("seccomp" to 9.0, "cohost" to 1.4)) {
      val r = PerfCompare.Rec().apply { at = now; app = ver; mode = slot; cpus = 6 }
      PerfCompare.ROWS.forEachIndexed { i, x ->
        r.host[x[0] as String] = x[2] as Double
        r.vm[x[0] as String] = (x[2] as Double) * (k + i * 0.3)
      }
      store.prefs().edit().putString("perf.$slot", r.toText()).commit()
    }
    AppState.reset(Route.Home)  // 真的离开一次，回来才重新读
    idle()
    go("m0", *dev, Route.Lab)
    has(R.string.setting_lab_result, R.string.setting_lab_overall, R.string.setting_lab_syscall, R.string.setting_dev_cmp)
    tap(R.string.setting_mode_safe)
    tap(R.string.setting_lab_history)
    shot("m0-history", report = true)
    SelfCheck.Report(now, ver, listOf(
      SelfCheck.Item("shell", "命令通道", SelfCheck.OK, "root 身份，安卓 14，来回 0.4 秒"),
      SelfCheck.Item("sound", "声音", SelfCheck.FAIL, "虚拟机里放了，手机这边没收到（虚拟机的声音服务没用上这张声卡？）"),
      SelfCheck.Item("net", "网络", SelfCheck.SKIP, "这台没开网络"),
    )).save(File(c.logs(), SelfCheck.FILE))
    go("check", *dev, Route.SelfCheck(c.id), report = true)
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
    go("each", *dev, Route.CohostCheck(c.id), report = true)
    KernelCheck.Report(now, ver, "安全模式，6 核 4096 MB").let {
      it.end = KernelCheck.Report.ENDED
      VmEngine.kernelCheckLog(c).writeText(it.headLine() + "\nKC begin api=0 rows=2\nKC run sys.memfd_ashmem_size\n" +
        "KC miss fatal sys.memfd_ashmem_size api=36-99 ASHMEM_GET_SIZE errno=25 | libcutils 认不出 memfd，system_server 起不来\n" +
        "KC run sched.uclamp\nKC miss part sched.uclamp api=31-99 sched_setattr uclamp errno=95 | 按任务调频提示\n" +
        "KC done api=0 ok=0 fatal=1 part=1 skip=0 stuck=0 ms=1\nvinit: kcheck exit 0\n" + it.tailLine() + "\n")
    }
    go("kcheck", *dev, Route.KernelCheck(c.id), report = true)
    DiskCheck.Report(now, ver, "安全模式，6 核 1024 MB").let {
      it.end = KernelCheck.Report.ENDED
      VmEngine.diskCheckLog(c).writeText(it.headLine() + "\n" + DiskCheckTest.rows(12, 0.95, 1.16, 0.02) + DiskCheckTest.GOOD + DiskCheckTest.DONE +
        "DISK-FILE plain ok\nDISK-FILE merged ok\nDISK-FILE enc ok\n" + it.tailLine() + "\n")
    }
    go("disk", *dev, Route.DiskCheck(c.id), report = true)
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }

  private fun remote(t: String) {
    tag = t
    val fake = FakeLabControl()
    val local = FakeLocal()
    LabUi.install({ fake }, { local })
    fake.settings = LabSettings.defaults().withRepo("someone", "vmlab-private")
    fun info(ph: SessionInfo.Phase) = SessionInfo.Builder().apply {
      phase = ph; tokenSet = true; keySet = true; tokenLast4 = "ab12"; kid = "k1"; notificationsOk = true; engineLinked = true
      tiers = linkedSetOf("T0", "T1"); durationMs = 1_800_000; remainingMs = 1_680_000; handled = 6; currentAction = "bench.m0"
    }.build()
    fake.info = info(SessionInfo.Phase.OFF)
    local.submit("lab.ping", emptyMap())
    go("remote", Route.Developer, Route.RemoteLab, report = true)
    tap(R.string.setting_rl_open)
    shot("remote-panel", report = true)
    fake.push(info(SessionInfo.Phase.ON))
    shot("remote-on", report = true)
    go("remote-entry", Route.Developer)
    AppState.reset(Route.Developer)
    idle()
    fake.info = info(SessionInfo.Phase.OFF)
    go("remote-secrets", Route.Developer, Route.RemoteLab, Route.RemoteLabSecrets)
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }

  @Test fun light() = pages("light")
  @Test @Config(qualifiers = "+night") fun dark() = pages("dark")
  @Test @Config(qualifiers = "+en") fun english() = pages("en")
  @Test @Config(qualifiers = "+w320dp-h640dp", fontScale = 1.5f) fun narrow() = pages("narrow")
  @Test @Config(qualifiers = "+en-w320dp-h640dp", fontScale = 1.5f) fun narrowEnglish() = pages("en-narrow")
  @Test @Config(qualifiers = "+w844dp-h390dp-land") fun landscape() = pages("land")

  @Test fun lightTests() = tests("light")
  @Test @Config(qualifiers = "+en-night") fun darkEnglishTests() = tests("en-dark")
  @Test @Config(qualifiers = "+w320dp-h640dp", fontScale = 1.5f) fun narrowTests() = tests("narrow")
  @Test @Config(qualifiers = "+en-w320dp-h640dp", fontScale = 1.5f) fun narrowEnglishTests() = tests("en-narrow")

  @Test fun lightRemote() = remote("light")
  @Test @Config(qualifiers = "+en-night") fun darkEnglishRemote() = remote("en-dark")
  @Test @Config(qualifiers = "+w320dp-h640dp", fontScale = 1.5f) fun narrowRemote() = remote("narrow")

  /** 存储：占用都是真量的，英文、中文各有单位；清理前要关机 */
  @Test fun storageSaysWhatIsThere() {
    AppState.reset(Route.AppSettings, Route.Storage)
    lay(6000)
    texts().let { t -> assertTrue("$t", "主力机" in t && "测试机" in t && VmStore.sizeText(AndroidImage.ZIP_SIZE) in t) }
    run()
    AppState.refresh()
    idle()
    assertFalse(nodes().none { it.config.contains(SemanticsProperties.Disabled) })
    tap(R.string.setting_st_wipe)
    assertEquals("开着的时候不让删", null, AppState.dialog)
  }

  /** 使用说明：同时只开一个，再点一下收起 */
  @Test fun helpOpensOneAtATime() {
    AppState.reset(Route.AppSettings, Route.About, Route.Help)
    lay(9000)
    fun open() = nodes().count { it.config.getOrNull(SemanticsProperties.StateDescription) == "已展开" }
    assertEquals(1, open())
    tap(R.string.setting_h_sound)
    lay(9000)
    assertEquals(1, open())
    has(R.string.setting_h_sound_3)
    tap(R.string.setting_h_sound)
    lay(9000)
    assertEquals(0, open())
  }
}
