package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 虚拟机这一块的九页（欢迎、新建、正在创建、正在开机、详情、快照、虚拟机文件、全屏工具、开机失败）和它们的子页，
 * 各种样子下都走一遍：浅色、深色、英文、窄屏大字、横屏。图在 app/build/ui-shots/pg-*.png，和样稿对着看。
 * 顺便查：能点的至少 44 高、没有字画到屏幕外面、英文里没有漏下的中文。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class PhonePagesTest {
  @get:Rule val vmDone = VmDone()
  @get:Rule val close = CloseScreens()

  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private lateinit var kit: GuestKit
  private val app get() = RuntimeEnvironment.getApplication()
  private var english = false

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).apply { isAccessible = true }.set(engine, v)

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(1, null)
    english = app.resources.configuration.locales[0].language == "en"
    // 开机时长、能不能开机都照真的来：时钟往前拨，放一个假的内核文件
    org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofHours(5))
    File(app.applicationInfo.nativeLibraryDir ?: "", "libumlandroid.so").let { if (!it.exists()) { val d = File(app.filesDir, "lib"); d.mkdirs(); File(d, "libumlandroid.so").writeText("x"); app.applicationInfo.nativeLibraryDir = d.path } }
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
  }

  @After fun tearDown() {
    AppState.dialog = null
    AppState.sheet = null
    Setup.clearPending()
    Setup.vmId = null
    ScreenRec.state = VmRecorder.IDLE
    Readings.setForTest(Reading())
    engine.dlTotal = 0
    engine.dlDone = 0
    engine.level = 0
    set("vm", null)
    engine.current = null
    if (::kit.isInitialized) kit.close()
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  private fun idle() {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      pass(200)
      Thread.sleep(25)  // 读文件在后台线程
    }
  }

  private fun nodes(): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(a.window.decorView)
    return out
  }

  private fun words(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
  private fun texts() = nodes().flatMap(::words)

  private fun tap(s: String) {
    val hit = nodes().firstOrNull { s in words(it) }
    val n = generateSequence(hit) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
    assertTrue("点不到「$s」：${texts()}", n != null)
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
  }

  /** high = 画多高（dp）；比屏幕高就把整页画出来 */
  private fun shot(name: String, high: Int = 0, then: () -> Unit = {}) {
    AppState.refresh()
    then()
    idle()
    val m = app.resources.displayMetrics
    val w = (app.resources.configuration.screenWidthDp * m.density).toInt()
    val h = (maxOf(high, app.resources.configuration.screenHeightDp) * m.density).toInt()
    val root = a.window.decorView
    repeat(2) {
      root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, w, h)
      idle()
    }
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "pg-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    check(name, w, h, m.density)
  }

  /** 在能滚动的里面、被它的边裁掉的不算 */
  private fun rolled(n: SemanticsNode): Boolean {
    val box = generateSequence(n.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) || it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) } ?: return false
    val b = n.boundsInRoot
    val o = box.boundsInRoot
    return b.top <= o.top + 1 || b.bottom >= o.bottom - 1 || b.left <= o.left + 1 || b.right >= o.right - 1
  }

  private fun check(name: String, w: Int, h: Int, d: Float) {
    for (n in nodes()) {
      val b = n.boundsInRoot
      if (b.width <= 0f || b.height <= 0f) continue
      val what = "$name：${words(n)}，${generateSequence(n) { it.children.firstOrNull() }.flatMap { words(it) }.firstOrNull()}，$b"
      if (n.config.contains(SemanticsActions.OnClick) && b.top > 1 && b.bottom < h - 1) {
        assertTrue("不够 44 高 $what", n.size.height >= 44 * d - 2)
        // 把手贴着屏幕边，只有 36 宽
        if ("按键条" !in what && "Show buttons" !in what) assertTrue("不够 44 宽 $what", n.size.width >= 44 * d - 2)
      }
      if (n.config.contains(SemanticsProperties.Text)) {
        assertTrue("字画到外面了 $what", b.left >= -1 && b.right <= w + 1)
        assertTrue("字被截断了 $what", b.height >= n.size.height - 2 && b.width >= n.size.width - 2 || rolled(n))
      }
      if (english) for (s in words(n)) assertTrue("漏了中文 $name：$s", s.replace("Download/灵卓", "").none { it in '\u4e00'..'\u9fff' })
    }
  }

  private fun vmName(zh: String, en: String) = if (english) en else zh
  private val guest get() = if (english) "Work" else "主力机"

  private fun go(vararg r: Route) {
    AppState.sheet = null
    AppState.dialog = null
    AppState.reset(*r)
    idle()
  }

  private fun running(stage: Int = VmEngine.DONE) {
    if (!::kit.isInitialized) kit = GuestKit(engine.shareDir())
    set("vm", kit.process())
    set("console", java.io.OutputStreamWriter(kit.vm.outputStream, "UTF-8"))
    engine.current = c
    engine.stage = stage
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 9_000
    engine.level = VmEngine.OK
  }

  /** 走一遍。t = 图名的前缀 */
  private fun walk(t: String) {
    val st = store
    StoreFixture.space(118L shl 30)
    go(Route.Welcome)
    shot("$t-hello", 1000)
    // 正在下载系统
    c = st.newDraft("x").also { st.delete(it) }
    Setup.begin(true)
    set("downloading", true)
    engine.dlTotal = AndroidImage.ZIP_SIZE
    engine.dlDone = AndroidImage.ZIP_SIZE / 3
    idle()
    shot("$t-make-1", 900)
    set("downloading", false)
    engine.dlError = null
    Setup.clearPending()
    // 详情：关着
    c = StoreFixture.vm(st, guest, 1)
    c.bootSec = 23
    c.lastRun = System.currentTimeMillis() - 7_200_000
    c.save()
    go(Route.Home, Route.Detail(c.id))
    shot("$t-detail-off", 1000)
    // Android 14 原版装好了
    st.image.dir.mkdirs()
    for (p in AndroidImage.PARTS) st.image.part(p).writeText("x")
    File(st.image.dir, "READY").writeText("x")
    // 快照
    VmStore.disk = object : VmStore.Disk() {
      override fun used(f: File) = when (f.name) {
        "userdata.img" -> 3_420L shl 20
        "init_boot.img" -> 31L shl 20
        else -> f.length()
      }
      override fun free(d: File) = 86L shl 30
    }
    go(Route.Home, Route.Detail(c.id), Route.Snapshots(c.id))
    shot("$t-snap-empty")
    for (s in listOf(vmName("刚装好", "Clean"), vmName("换系统之前", "Before update"), vmName("装模块之前", "Before modules"))) SnapshotStore.take(st, c, s, null)
    snapRev++
    shot("$t-snap", 900)
    // 开机中
    running(4)
    for (i in 0..4) engine.stageAt[i] = 0.9 * (i + 1)
    go(Route.Home, Route.Detail(c.id))
    shot("$t-boot", 1000)
    // 正在创建，走到首次开机
    Setup.begin(true)
    Setup.vmId = c.id
    Setup.started = true
    idle()
    shot("$t-make-3", 900)
    Setup.clearPending()
    // 开着
    running()
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 8_050_000
    go(Route.Home, Route.Detail(c.id))
    shot("$t-detail", 1000)
    go(Route.Home, Route.Detail(c.id), Route.Snapshots(c.id))
    shot("$t-snap-on", 900)
    go(Route.Home, Route.Detail(c.id), Route.Floating(c.id))
    shot("$t-pip")
    // 收发文件、虚拟机文件
    val log = TransferLog.of(c.dir)
    log.end(log.add(TransferLog.APK, "weather.apk", 60_000_000), TransferLog.OK, "装好了")
    log.end(log.add(TransferLog.APK, "old-game.apk", 40_000_000), TransferLog.FAIL, "这个 App 只有 armeabi-v7a 的版本，虚拟机只能装 arm64-v8a")
    log.edit(log.add(TransferLog.FETCH, "trip.mp4", 48_000_000)) { it.state = TransferLog.OK; it.uri = "content://x/1"; it.note = "在手机的 Download/灵卓 里" }
    go(Route.Home, Route.Detail(c.id), Route.Transfer(c.id))
    shot("$t-transfer", 1000)
    kit.guest("""cd '${kit.sd}/Download'; mkdir Backup; head -c 3500000 /dev/zero >IMG_20261223_101500.jpg; head -c 48000000 /dev/zero >trip.mp4; head -c 120000 /dev/zero >report.pdf; printf x >weather.apk""")
    go(Route.Home, Route.Detail(c.id), Route.Transfer(c.id), Route.GuestFiles(c.id))
    for (i in 0..4) idle()
    shot("$t-files")
    tap(if (app.resources.configuration.screenHeightDp < 700) vmName("选择 Backup", "Select Backup") else "trip.mp4")
    shot("$t-files-picked")
    // 全屏：按键条、工具
    store.prefs().edit().putBoolean(RAIL_HINT_PREF, true).apply()
    go(Route.Home, Route.Detail(c.id), Route.Screen(c.id))
    tap(vmName("展开按键条", "Show buttons"))
    shot("$t-rail")
    tap(vmName("工具", "Tools"))
    shot("$t-panel") { Readings.setForTest(Reading(loc = LocRead.Fine, locSince = System.currentTimeMillis() - 200_000)) }
    openPower(c)
    shot("$t-power")
    Readings.setForTest(Reading())
    // 开机失败
    set("vm", null)
    engine.stage = 4
    engine.level = VmEngine.ERR
    engine.status = "开机失败：系统的服务「zygote」反复退出"
    c.lastRun = System.currentTimeMillis() - 60_000
    c.save()
    File(c.dir, "logs").mkdirs()
    go(Route.Home, Route.Detail(c.id))
    shot("$t-fail", 1200)
    // 手机的密钥库清过：这台的密钥打不开
    File(c.dir, TeeKeys.FILE).writeText("{}")
    engine.status = "开机失败：" + TeeKeys.LOST
    try {
      go(Route.Home, Route.Detail(c.id))
      shot("$t-fail-keys", 1200)
      tap(Words.get(R.string.phone_fail_keys))
      assertTrue("先说清楚会清掉什么", AppState.dialog!!.danger && AppState.dialog!!.message == Words.get(R.string.phone_fail_keys_sub))
      AppState.dialog = null
    } finally {
      TeeKeys.forget(c.dir)
    }
    // 新建
    engine.level = 0
    engine.current = null
    StoreFixture.gsi(st, "Android 17 QPR1 arm64")
    StoreFixture.gsi(st, "Android 16 arm64")
    AppState.draft.reset(st)
    go(Route.Home, Route.NewSystem)
    shot("$t-new", 1300)
    AppState.draft.cloneFrom = c.id
    idle()
    shot("$t-new-copy", 900)
    AppState.draft.cloneFrom = null
    AppState.draft.cloneFrom = null
    idle()
    a.window.decorView.let { it.measure(View.MeasureSpec.makeMeasureSpec(it.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(5000, View.MeasureSpec.EXACTLY)); it.layout(0, 0, it.width, 5000) }  // 窄屏大字时在一屏以外
    idle()
    tap(vmName("屏幕", "Display"))
    shot("$t-new-screen")
    AppState.sheet = null
  }

  @Test fun light() = walk("light")

  @Test @Config(qualifiers = "+night") fun dark() = walk("dark")

  @Test @Config(qualifiers = "+en") fun englishPages() {
    walk("en")
    assertTrue(english)
  }

  @Test @Config(qualifiers = "+w320dp-h640dp", fontScale = 1.5f) fun narrowBig() = walk("big")

  @Test @Config(qualifiers = "+en-rUS-w320dp-h640dp", fontScale = 1.5f) fun englishNarrowBig() {
    walk("enbig")
    assertTrue(english)
  }

  @Test @Config(qualifiers = "+w844dp-h390dp-land") fun landscape() = walk("land")
}
