package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 从头走到尾，全靠点界面：第一次打开 → 下载、建第一台、开机 → 画面 → 工具 → 改设置要重启 → 重启 → 关机 → 导入一个系统、用它新建 →
 * 没开起来 → 发日志 → 开发者选项 → 搜索跳转。虚拟机是个假程序（一段 sh）：说到桌面了，等着收「reboot」再退出。
 * 图在 app/build/ui-shots/walk-*.png：360 宽浅色、412 宽深色、360 宽字号 1.6 倍
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h780dp-xhdpi")
class JourneyWalkTest {
  @get:Rule val vmDone = VmDone()
  @get:Rule val close = CloseScreens()

  private lateinit var a: VmActivity
  private lateinit var lib: File
  private var picked: Uri? = null
  private var tag = ""
  private var n = 0
  private val app get() = RuntimeEnvironment.getApplication()
  private val root: View get() = a.window.decorView

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, null)
    ShadowStatFs.reset()
    ShadowStatFs.registerStats(app.filesDir, 5 shl 20, 5 shl 20, 5 shl 20)
    val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
    shadowOf(am).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30; availMem = 7L shl 30 })
    lib = File(app.cacheDir, "walklib").apply { VmStore.deleteTree(this); mkdirs() }
    app.applicationInfo.nativeLibraryDir = lib.path
    script("libvmnet.so", ": >\"\$1\"\nexec sleep 60")
    kernel(true)
    AppState.dialog = null
    AppState.sheet = null
    AccentState.load(0)
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()  // store、engine 是它换成新的
    Setup.vmId = null
    Setup.createError = null
    Setup.clearPending()
    Importing.clear()
  }

  /** 收干净：测试中途失败时也不留着开着的虚拟机、弹窗 */
  @After fun tearDown() {
    AppState.dialog = null
    AppState.sheet = null
    if (engine.running() || engine.busy) engine.forceStop()
    for (i in 0 until 500) if (engine.running() || engine.busy) {
      Thread.sleep(10)
      idle(1)
    }
    Importing.clear()
    VmGfx.setForTest(null, null)
  }

  private fun script(name: String, body: String) = File(lib, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

  /** good = 到桌面，收到 reboot 就退出（带 -p 是关机，不带是重启，和真的一样回 99）；不好的一上来就停 */
  private fun kernel(good: Boolean) = script(
    "libumlandroid.so",
    if (!good) "echo 'init second stage started'\nexit 1"
    else "echo \"\$*\" >>$lib/boots\necho 'init second stage started'\necho sys.boot_completed=1\n" +
      "while read -r l; do case \"\$l\" in *'reboot -p'*) exit 0;; *reboot*) echo \"init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)\"; exit 99;; esac; done\nexec sleep 60",
  )

  private fun boots() = File(lib, "boots").let { if (it.exists()) it.readLines() else emptyList() }

  // ---------------- 画、找、点 ----------------

  private fun idle(k: Int = 3) = repeat(k) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
  }

  private val wide get() = (a.resources.configuration.screenWidthDp * a.resources.displayMetrics.density).toInt()

  private fun lay(v: View, h: Int, mode: Int = View.MeasureSpec.EXACTLY) {
    v.measure(View.MeasureSpec.makeMeasureSpec(wide, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, mode))
    v.layout(0, 0, wide, v.measuredHeight)
  }

  private val screenH get() = (a.resources.configuration.screenHeightDp * a.resources.displayMetrics.density).toInt()

  /** 纸要够长，屏幕外的行才在；画面页照真的屏幕高 */
  private fun settle() {
    idle()
    val h = if (AppState.top is Route.Screen) screenH else 14000
    repeat(2) { lay(root, h - 10); idle(1); lay(root, h); idle(1) }
  }

  private fun until(what: String, ok: () -> Boolean) {
    for (i in 0 until 2500) {
      if (ok()) return settle()
      Thread.sleep(8)
      idle(1)
    }
    throw AssertionError("等不到「$what」：在 ${AppState.stack.toList()}，${engine.status}，${engine.dlError}，${Setup.createError}，${ShadowToast.getTextOfLatestToast()}\n${engine.exportLog().takeLast(3000)}")
  }

  private fun nodes(): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun walk(x: SemanticsNode) {
      out += x
      x.children.forEach(::walk)
    }
    fun roots(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roots(v.getChildAt(i))
    }
    roots(root)
    return out
  }

  private fun words(x: SemanticsNode): List<String> =
    (x.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (x.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) + x.children.flatMap(::words)

  private fun text() = nodes().flatMap { x ->
    (x.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (x.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())
  }.joinToString("\n")

  /** 窗口不真的画，新长出来的那块有时一次排不完：没有就再排几次，还没有才算没有 */
  private fun again(ok: () -> Boolean) {
    for (i in 0 until 10) if (!ok()) settle()
  }

  private fun has(vararg s: String) = again { text().let { t -> s.all { it in t } } }.let { text() }.let { t -> s.forEach { assertTrue("在 ${AppState.top}，没有「$it」：\n$t", it in t) } }
  private fun not(vararg s: String) = text().let { t -> s.forEach { assertFalse("在 ${AppState.top}，不该有「$it」：\n$t", it in t) } }

  private fun find(s: String) = nodes().lastOrNull { it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.Disabled) && s in words(it) }

  private fun tap(s: String) {
    again { find(s) != null }
    (find(s) ?: throw AssertionError("在 ${AppState.top}，没有能点的「$s」：\n" + text())).config[SemanticsActions.OnClick].action!!()
    settle()
  }

  /** 选项组里的一个 */
  private fun pick(label: String, s: String) {
    fun radios(x: SemanticsNode): List<SemanticsNode> = (if (x.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton) listOf(x) else emptyList()) + x.children.flatMap(::radios)
    fun group() = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true && radios(it).isNotEmpty() }
    again { group() != null }
    val g = group() ?: throw AssertionError("在 ${AppState.top}，没有「$label」这组：\n" + text())
    radios(g).first { words(it).first() == s }.config[SemanticsActions.OnClick].action!!()
    settle()
    assertEquals("「$label」点了没当场变", listOf(s), radios(group()!!).filter { it.config.getOrNull(SemanticsProperties.Selected) == true }.map { words(it).first() })
  }

  /** 往页面上那个输入框里打字（每页只有一个） */
  private fun type(s: String) {
    nodes().first { it.config.contains(SemanticsActions.SetText) }
      .config[SemanticsActions.SetText].action!!(AnnotatedString(s))
    settle()
  }

  /** 弹窗按「确定」那个，写着什么要对 */
  private fun yes(confirm: String) {
    val d = AppState.dialog ?: throw AssertionError("没有弹窗：\n" + text())
    assertEquals(confirm, d.confirm)
    AppState.dialog = null
    d.onConfirm(d.input ?: "")
    settle()
  }

  /** all = 整页有多高（dp），0 是一屏 */
  private fun shot(name: String, all: Int = 0) {
    if (tag.isEmpty()) return
    idle()
    val h = if (all > 0) (all * a.resources.displayMetrics.density).toInt() else screenH
    repeat(2) { lay(root, h - 2); idle(1); lay(root, h); idle(1) }
    val b = Bitmap.createBitmap(wide, h, Bitmap.Config.ARGB_8888)
    val k = Canvas(b)
    root.draw(k)
    idle(1)
    root.draw(k)  // 面板要先画一次才知道自己多高
    if (AppState.dialog != null) {
      val v = ShadowDialog.getLatestDialog().window!!.decorView
      lay(v, h, View.MeasureSpec.AT_MOST)
      k.drawColor(0x800B0C0F.toInt())
      k.translate(0f, (h - v.height) / 2f)
      v.draw(k)
    }
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "walk-$tag-${"%02d".format(++n)}-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    settle()
  }

  private fun zip(vararg f: String): ByteArray = ByteArrayOutputStream().also { o ->
    ZipOutputStream(o).use { z ->
      for (x in f) {
        z.putNextEntry(ZipEntry(x))
        // 像 ext4 就行：0x438 的地方是 0xEF53
        z.write(ByteArray(8192).also { it[1080] = 0x53; it[1081] = 0xef.toByte() })
      }
    }
  }.toByteArray()

  private fun file(name: String, body: ByteArray): Uri = Uri.parse("content://walk/$name").also { u ->
    shadowOf(app.contentResolver).registerInputStreamSupplier(u) { ByteArrayInputStream(body) }
  }

  // ---------------- 走 ----------------

  private fun walk() {
    AppState.host = object : Host by a {
      override fun pick(mimes: Array<String>, cb: (Uri) -> Unit) = cb(picked ?: throw AssertionError("没说选哪个文件"))
    }
    FakeImage(3).into(engine.store.image)
    settle()

    // 第一次打开
    until("欢迎页") { AppState.top == Route.Welcome && find("创建虚拟机") != null }
    has("欢迎使用灵卓", "停用子进程限制", "从备份导入", "自定义创建")
    shot("welcome")
    tap("创建虚拟机")
    until("下载好、建好、开到桌面") { engine.booted() && store.list().size == 1 }
    val c = store.list()[0]
    assertEquals("只开了一次", 1, boots().size)
    until("准备页自己走开") { AppState.top != Route.Preparing }
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000

    // 首页 → 这台 → 画面
    AppState.reset()
    settle()
    has("手机", "系统", "设置", "打开", c.name)
    not("实验室", "系统库")
    shot("home-on")
    tap(c.name)  // 名字那一块：去这台的页面
    assertEquals(Route.Detail(c.id), AppState.top)
    has("运行中", "设备信息", "快照", "故障排查")
    shot("detail")
    tap("打开")
    assertEquals(Route.Screen(c.id), AppState.top)
    has("点按展开，向内拖动退出全屏")
    shot("screen-hint")
    tap("知道了")
    not("点按展开，向内拖动退出全屏")

    // 工具
    tap("展开按键条")
    has("退出全屏", "主屏幕", "最近任务", "工具")
    shot("rail")
    tap("工具")
    has("快照", "输入文字", "截图", "录屏", "安装应用", "发送文件", "取回文件", "小窗", "刷新率", "共享剪贴板")
    shot("tools")
    tap("虚拟机设置")
    assertEquals(Route.VmSettings(c.id), AppState.top)

    // 开着改内存：滑出一条；别的页上也有；重启以后真的用上
    pick("内存", "2 GB")
    has("重启后生效", "内存 2 GB", "撤销")
    assertTrue("正在用的不能动", VmConfig.load(c.dir).memMb != 2048)
    shot("settings-pending")
    AppState.back()
    AppState.back()
    settle()
    assertEquals(Route.Detail(c.id), AppState.top)
    has("内存 2 GB")
    tap("重启")
    assertTrue(AppState.dialog!!.message!!, AppState.dialog!!.message!!.let { "未保存的内容将丢失" in it && "更改的设置将生效" in it })
    yes("重启")
    until("重启完") { boots().size == 2 && engine.booted() }
    assertEquals(2048, VmConfig.load(c.dir).memMb)
    assertTrue(boots()[1], "mem=2048M" in boots()[1])
    not("撤销")

    // 首页的圆按钮关机：小面板上写清了，点了就关
    AppState.reset()
    settle()
    tap("电源")
    has("未保存的内容将丢失")
    shot("power")
    tap("关机")
    until("关好") { !engine.running() && !engine.busy }
    has("开机")
    not("没开起来", "开机失败")

    // 导入一个系统，用它新建；没开起来
    tap("新建虚拟机")
    assertEquals(Route.NewSystem, AppState.top)
    tap("名称")
    AppState.dialog!!.let { d ->
      AppState.dialog = null
      d.onConfirm("工作")
    }
    settle()
    pick("处理器", "2 核")
    shot("new", if (tag == "big") 2400 else 1300)
    tap("其他系统")
    has("导入本机文件", "从备份导入")
    shot("other-systems")
    picked = file("photos.zip", zip("a.jpg", "b.jpg"))
    tap("导入本机文件")
    until("说清楚不能导入") { Importing.step() == ImportStep.BAD }
    assertEquals(Route.Import, AppState.top)
    has("复制错误信息", "更换文件")
    shot("import-bad")
    picked = file("gsi.zip", zip("system.img"))
    tap("更换文件")
    until("导入好") { Importing.step() == ImportStep.DONE }
    shot("import-done")
    tap("使用此系统新建")
    assertEquals(Route.NewSystem, AppState.top)
    has("工作")
    assertEquals("填过的还在", 2, AppState.draft.cpus)
    assertTrue("自动选上刚导入的", AppState.draft.system != VmConfig.STOCK)
    kernel(false)
    tap("创建并开机")
    until("没开起来") { store.list().any { it.name == "工作" } && !engine.busy && !engine.running() && engine.level == VmEngine.ERR }
    val w = store.list().first { it.name == "工作" }
    AppState.reset(Route.Detail(w.id))
    settle()
    has("开机失败", "分享日志", "查看日志", "重新开机")
    shot("failed", if (tag == "big") 2200 else 1100)

    // 发日志：点了马上变灰，做完弹出系统分享
    while (shadowOf(a).nextStartedActivity != null) { }
    tap("分享日志")
    val ask = AppState.dialog!!
    AppState.dialog = null
    ask.onConfirm("")
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    assertTrue(logBusy)
    until("整理完") { !logBusy }
    AppState.reset(Route.Detail(w.id), Route.Trouble(w.id))
    settle()
    has("分享日志", "日志", "自检")
    shot("trouble")
    tap("日志")
    has("复制摘要", "分享日志")
    shot("logs")

    // 开发者选项
    AppState.reset()
    settle()
    tap("设置")
    assertEquals(Route.AppSettings, AppState.top)
    has("运行模式", "更多设置", "开发者选项", "关于")
    shot("app-settings", if (tag == "big") 2400 else 1200)
    tap("开发者选项")
    has("均为默认设置", "内核与启动", "加速", "内存", "画面", "测试", "远程测试")
    tap("内核与启动")
    tap("详细开机日志")
    AppState.back()
    settle()
    has("已修改 1 项", "全部恢复", "详细开机日志")
    shot("dev")
    tap("恢复详细开机日志")
    has("均为默认设置", "撤销")
    AppState.back()
    settle()

    // 搜索跳转
    type("120hz")
    has("刷新率", "项结果")
    shot("search")
    tap("刷新率")
    assertTrue("${AppState.top}", AppState.top is Route.VmSettings)
    has("刷新率", "分辨率")
    seen("闪过就清掉") { AppState.jumpTo == null }
    shot("search-hit")
    AppState.back()
    settle()
    has("项结果", "锁定刷新率")  // 搜的词还在
    tap("清空")
    type("刷机包")
    tap("导入系统")
    assertEquals(Route.Import, AppState.top)
    AppState.back()
    settle()
    AppState.sysBack()  // 设置是底栏的一页，再退回首页
    settle()
    assertEquals(Route.Home, AppState.top)
    tap("系统")
    has("导入文件", "可下载")
    not("系统库")
    shot("library", if (tag == "big") 2400 else 1300)
    assertEquals(listOf<Route>(Route.Home, Route.Library), AppState.stack.toList())
  }

  @Test fun light() {
    tag = "light"
    walk()
  }

  @Test @Config(qualifiers = "+w412dp-h892dp-night-xhdpi") fun dark() {
    tag = "dark"
    walk()
  }

  @Test @Config(fontScale = 1.6f) fun big() {
    tag = "big"
    walk()
  }

  // ---------------- v167 的几样，在新界面里走一遍 ----------------

  /** 和上面那个一样，另外会答共享目录里来的命令（GuestShell）：只认「命令通道」和看 Wi-Fi 的那几条，别的都说没有 */
  private fun answering() {
    File(lib, "look").writeText("if=lo\nif=wlan0\non=1\nair=0\naddr.wlan0=192.168.127.2\ndev=wlan0\nup=1\ncaps=NOT_METERED&INTERNET&VALIDATED\n")
    val run = File(app.filesDir, "vmshare/.run").path
    script(
      "libumlandroid.so",
      "echo \"$*\" >>$lib/boots\necho 'init second stage started'\necho sys.boot_completed=1\n" +
        "while read -r l; do case \"\$l\" in\n" +
        "*'reboot -p'*) exit 0;;\n" +
        "*/.run/*) d=\${l##*/.run/}; d=$run/\${d%%/*}; [ -d \"\$d\" ] || continue; echo 1 >\"\$d/pid\"; s=\$(cat \"\$d/cmd\"); r=0\n" +
        "  case \"\$s\" in *'/sys/class/net/'*|*'addr show wlan0'*) cat $lib/look;; 'echo uid='*) printf 'uid=0\\nrel=14\\nboot=1\\n';; *) r=1;; esac >\"\$d/out\" 2>/dev/null\n" +
        "  echo \$r >\"\$d/rc.tmp\"; mv \"\$d/rc.tmp\" \"\$d/rc\";;\n" +
        "*reboot*) echo \"init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)\"; exit 99;; esac; done\nexec sleep 60",
    )
  }

  /** 写着这个名字的开关现在是开是关 */
  private fun on(s: String): Boolean {
    fun sw() = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch && s in words(it) }
    again { sw() != null }
    val n = sw() ?: throw AssertionError("在 ${AppState.stack.toList()}，没有开关「$s」：\n" + text())
    return n.config[SemanticsProperties.ToggleableState] == androidx.compose.ui.state.ToggleableState.On
  }

  /** 页面上的东西要等后台读完、排过版才有：一边排一边等 */
  private fun seen(what: String, ok: () -> Boolean) {
    for (i in 0 until 300) {
      if (ok()) return
      Thread.sleep(10)
      settle()
    }
    throw AssertionError("等不到「$what」：在 ${AppState.stack.toList()}\n" + text())
  }

  private fun choose(i: Int) {
    val d = AppState.dialog ?: throw AssertionError("没有弹窗：\n" + text())
    AppState.dialog = null
    d.onPick(i)
    settle()
  }

  /** 搜一个词，点一条，到了那一行 */
  private fun jumpBySearch(q: String, hit: String, row: String) {
    AppState.reset(Route.AppSettings)
    settle()
    if (find("清空") != null) tap("清空")
    type(q)
    tap(hit)
    seen("到「$row」那一行") { AppState.jumpTo == null && row in text().split("\n") }
  }

  /** 新建 → 改联网方式 → 开机 → 开着时改回来、重启 → 自检看 Wi-Fi → 两个新开关当场变 → 搜得到、跳得到 */
  private fun wifiWalk() {
    answering()
    AppState.host = object : Host by a {}
    FakeImage(3).into(engine.store.image)
    settle()
    until("欢迎页") { AppState.top == Route.Welcome && find("创建虚拟机") != null }
    tap("创建虚拟机")
    until("建好、开到桌面") { engine.booted() && store.list().size == 1 }
    val c = store.list()[0]
    assertTrue(boots()[0], ",wifi=1" in boots()[0])
    AppState.reset()
    settle()
    tap("电源")
    tap("关机")
    until("关好") { !engine.running() && !engine.busy }

    // 关着时换成以太网：没有「重启后生效」，开机真的没带
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    seen("Wi-Fi 那一行") { find("Wi-Fi") != null && c.wifi.ssid in text() }
    tap("Wi-Fi")
    assertEquals(Route.VmWifi(c.id), AppState.top)
    seen("Wi-Fi 那几行") { find("联网方式") != null }
    has("名称", c.wifi.ssid, "按流量计费")
    shot("net-off", if (tag.endsWith("big")) 5200 else 2700)
    tap("联网方式")
    choose(1)
    seen("换成以太网") { "按流量计费" !in text() }
    has("以太网")
    not("撤销")
    AppState.back()
    settle()
    has("以太网")
    AppState.back()
    settle()
    tap("开机")
    until("开到桌面") { boots().size == 2 && engine.booted() }
    assertFalse(boots()[1], "wifi=1" in boots()[1])

    // 开着时换回来：滑出一条，重启以后真的用上
    AppState.reset(Route.Detail(c.id), Route.VmWifi(c.id))
    seen("联网方式") { find("联网方式") != null }
    tap("联网方式")
    choose(0)
    seen("滑出一条") { "撤销" in text() }
    has("重启后生效", "按流量计费")
    shot("net-waiting", if (tag.endsWith("big")) 5200 else 2700)
    AppState.back()
    settle()
    has("重启后生效", "Wi-Fi", "撤销")
    tap("重启")
    yes("重启")
    until("重启完") { boots().size == 3 && engine.booted() }
    assertTrue(boots()[2], ",wifi=1" in boots()[2])
    seen("开好自己进画面") { AppState.top is Route.Screen }
    AppState.reset(Route.Detail(c.id))
    settle()
    not("撤销")

    // 自检里有 Wi-Fi 一项，说连着
    if (!tag.endsWith("big")) {
      tap("故障排查")
      tap("自检")
      assertEquals(Route.SelfCheck(c.id), AppState.top)
      tap("开始测试")
      until("自检做完") { VmEngine.selfCheckReport(c) != null && !engine.checkBusy }
      seen("结果画出来") { "Wi-Fi 连接" in text() }
      has("连着，地址 192.168.127.2，不按流量计费")
      shot("check", 2000)
    }

    // 两个新开关：点了当场变，也真存下了
    for ((t, k) in listOf("跟随实际刷新率" to GuestRefresh.ADOPT_PREF, "滑动时推迟诊断" to SlideWatch.WAIT_PREF)) {
      AppState.reset(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Graphics), Route.DevMore(if (k == SlideWatch.WAIT_PREF) DevSub.Record else DevSub.Maker))
      settle()
      assertTrue("「$t」默认是开的", on(t))
      tap(t)
      assertFalse("「$t」点了没当场变", on(t))
      assertEquals(false, if (k == SlideWatch.WAIT_PREF) store.prefs().getInt(k, SlideWatch.WAIT_SEC) > 0 else store.prefs().getBoolean(k, true))
    }
    AppState.back()
    settle()
    assertEquals(Route.DevGroup(DevPart.Graphics), AppState.top)
    shot("graphics", if (tag.endsWith("big")) 4200 else 2200)
    AppState.back()
    settle()
    has("已修改 2 项", "滑动时推迟诊断")
    shot("changed")
    tap("全部恢复")
    if (AppState.dialog != null) yes(AppState.dialog!!.confirm)
    has("均为默认设置")
    assertTrue(store.prefs().getBoolean(GuestRefresh.ADOPT_PREF, true) && store.prefs().getInt(SlideWatch.WAIT_PREF, SlideWatch.WAIT_SEC) == SlideWatch.WAIT_SEC)

    // 搜
    jumpBySearch("Wi-Fi", "Wi-Fi 名称", "名称")
    assertEquals(Route.VmWifi(c.id), AppState.top)
    jumpBySearch("SELinux", "SELinux", "SELinux")
    assertEquals(Route.VmAdvanced(c.id), AppState.top)
    jumpBySearch("刷新率", "刷新率", "刷新率")
    assertEquals(Route.VmSettings(c.id), AppState.top)
    jumpBySearch("刷新率", "跟随实际刷新率", "跟随实际刷新率")
    assertEquals(Route.DevMore(DevSub.Maker), AppState.top)
  }

  @Test fun wifiLight() {
    tag = "wifi-light"
    wifiWalk()
  }

  @Test @Config(qualifiers = "+w412dp-h892dp-night-xhdpi") fun wifiDark() {
    tag = "wifi-dark"
    wifiWalk()
  }

  @Test @Config(fontScale = 1.6f) fun wifiBig() {
    tag = "wifi-big"
    wifiWalk()
  }
}
