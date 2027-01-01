package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 开关总表（DevTable.kt）、「开发与测试」、设置里的搜索、三项底栏。图在 app/build/ui-shots/dev-*.png，宽 360 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h720dp-xhdpi")
class DevTableTest {
  @get:Rule val closeScreens = CloseScreens()
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val root: View get() = a.window.decorView

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    engine.autoSwipe = true
    engine.trace = false
    engine.gpuRamp = false
    c = store.create("主力机").apply { bootSec = 96; net = true; lastRun = 5; save() }
    idle()
  }

  @After fun close() {
    AppState.dialog = null
    engine.autoSwipe = true
    engine.trace = false
    engine.gpuRamp = false
    engine.current = null
    VmGfx.setForTest(null, null)
  }

  private fun idle(n: Int = 3) = repeat(n) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
  }

  /** 同样大小再排一次，Robolectric 会跳过，里面刚换的内容就没有位置：先排成高一点的 */
  private fun lay(h: Int = a.resources.configuration.screenHeightDp * 2) {
    val w = a.resources.configuration.screenWidthDp * 2
    for (x in listOf(h + 2, h)) {
      root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(x, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, w, x)
      idle(1)
    }
    idle()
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

  private fun tap(text: String, last: Boolean = false) {
    val all = nodes().filter { text in words(it) }
    assertTrue("没有「$text」：${texts()}", all.isNotEmpty())
    var n: SemanticsNode? = if (last) all.last() else all.first()
    while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
    n!!.config[SemanticsActions.OnClick].action!!()
    idle()
    lay()
  }

  private fun go(vararg r: Route) {
    AppState.reset(*r)
    idle()
    lay()
  }

  private fun type(s: String) {
    nodes().first { it.config.contains(SemanticsActions.SetText) }.config[SemanticsActions.SetText].action!!(AnnotatedString(s))
    idle()
    lay()
  }

  /** 从头画到最后一行字 */
  private fun shot(name: String, screen: Boolean = false) {
    val low = a.resources.configuration.screenHeightDp * 2
    var h = low
    if (!screen) {
      lay(16000)
      val ends = nodes().filter { it.config.getOrNull(SemanticsProperties.Text) != null }.map { it.boundsInRoot.bottom }
      h = (ends.filter { it < 15000 }.max().toInt() + if (ends.any { it >= 15000 }) 260 else 48).coerceIn(low, 16000)
    }
    lay(h)
    val b = Bitmap.createBitmap(a.resources.configuration.screenWidthDp * 2, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "dev-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  // ---- 表本身 ----

  /** 表里写的默认值，和引擎、画面读它时写的一样：对着源码查 */
  @Test fun defaultsMatchTheSource() {
    val src = File("src/main/java").walk().filter { it.extension == "java" || it.extension == "kt" }.filter { it.name != "DevTable.kt" }.map { it.readText() }.toList()
    val names = HashMap<String, MutableSet<String>>()  // 常量名 → 它的字
    for (t in src) for (m in Regex("""\b([A-Z_]+) = "([^"]+)"""").findAll(t)) names.getOrPut(m.groupValues[1]) { HashSet() } += m.groupValues[2]
    val reads = HashMap<String, MutableSet<String>>()  // 键 → 源码里写的默认值
    for (t in src) for (m in Regex("""getBoolean\(([\w."]+), ([\w.]+)\)""").findAll(t)) {
      val k = m.groupValues[1]
      // 光写 PREF 的是那个文件自己的
      val own = Regex("""\b${k.substringAfterLast('.')} = "([^"]+)"""").find(if ('.' in k) src.firstOrNull { Regex("""(?:class|object) ${k.substringBefore('.')}\b""").containsMatchIn(it) }.orEmpty() else t)?.groupValues?.get(1)
      val keys = if (k.startsWith('"')) listOf(k.trim('"')) else listOfNotNull(own ?: names[k.substringAfterLast('.')]?.singleOrNull())
      for (x in keys) reads.getOrPut(x) { HashSet() } += if (m.groupValues[2].endsWith("BATTERY_DEV_DEF")) GuestDefaults.BATTERY_DEV_DEF.toString() else m.groupValues[2]
    }
    var n = 0
    for (e in DEV.flatMap { it.rows }.filterIsInstance<DevToggle>()) {
      if (e.key in listOf("swipe", "atrace", "ramp")) continue  // 只在内存里，下面那条查
      if (e.key == SlideWatch.WAIT_PREF) {  // 存的是秒数，0 = 关
        assertTrue(src.any { "getInt(SlideWatch.WAIT_PREF, SlideWatch.WAIT_SEC)" in it })
        assertEquals(e.def, SlideWatch.WAIT_SEC > 0)
        continue
      }
      // 加速那几项引擎是一起读的（RunMode.accelOf 里 getBoolean(a.pref, false)）
      val got = (reads[e.key].orEmpty()).filter { it == "true" || it == "false" }.toSet()
      if (RunMode.ACCEL.any { it.pref == e.key }) assertFalse(e.key, e.def)
      else assertEquals("「${e.title}」（${e.key}）在源码里的默认值", setOf(e.def.toString()), got)
      n++
    }
    println("对过默认值的开关：$n 个")
    assertTrue("$n", n >= 30)
    val v = VmEngine::class.java
    val old = File("src/main/java/com/xycs/vmbench/VmEngine.java").readText()
    for ((k, f) in listOf("swipe" to "autoSwipe", "atrace" to "trace", "ramp" to "gpuRamp")) {
      assertNotNull(v.getField(f))
      val def = Regex("""public (?:volatile )?boolean $f(?: = (true|false))?[;,]""").find(old)!!.groupValues[1] == "true"
      assertEquals(k, def, DEV_SETTINGS.first { it.key == k }.def)
    }
  }

  @Test fun freshInstallHasNothingChanged() {
    assertEquals(emptyList<String>(), devChanged().map { it.title })
    val rows = DEV.flatMap { s -> s.rows.map { s.route.toString() + s.at(it) } }
    assertEquals("同一页里有重样的", rows.size, rows.toSet().size)
    assertEquals("有重样的开关", DEV_SETTINGS.size, DEV_SETTINGS.map { it.key }.toSet().size)
  }

  /** 旧的四页（开发者选项、内核、实验室、引擎与性能）一共有哪些：每一样现在都有地方 */
  @Test fun nothingFromTheOldPagesIsLost() {
    val at = DEV.flatMap { s -> s.rows.map { it.key to s } }.toMap()
    fun part(p: DevPart?, vararg k: String) = k.forEach { assertTrue("「$it」没了", it in at); assertEquals("「$it」的位置", p, at[it]!!.part) }
    // 开发者选项 → 开机参数
    part(DevPart.Boot, "args", "bpfSkip", RunMode.JIT_PREF, GuestDefaults.PREF_BATTERY_DEV)
    part(DevPart.Accel, "cohostTest", RunMode.SYNC_PREF, "forkTune", "forkPin", RunMode.TLB_BATCH_PREF)
    part(DevPart.Memory, RunMode.DIRECT_PREF, "direct-del")
    // → 厂商系统
    part(null, MemGive.PREF, VmEngine.LEAN_PREF, CrashWatch.PREF)
    part(DevPart.Accel, CommonTune.PREF, MakerBoost.PREF, MakerBoost.STOCK_PREF, VmEngine.QUEUES_PREF, "topShare")
    part(DevPart.Memory, MemFlow.CACHE_PREF, MemFlow.TRIM_PREF, MemAuto.PREF)
    part(DevPart.Graphics, GuestRefresh.PIN_PREF, GuestRefresh.ADOPT_PREF, GuestRefresh.HOLD_PREF, SlideWatch.WAIT_PREF, VmEngine.LATE_PREF, VmEngine.AUTO_PREF)
    part(DevPart.Boot, VmEngine.NO_STOPS_PREF)
    // → 同址加速
    part(DevPart.Accel, *RunMode.ACCEL.map { it.pref }.toTypedArray(), "each")
    // → 图形
    part(DevPart.Graphics, "gfxMode", "gpuDebug", VmScreen.TOUCH_NOW_PREF, VmScreen.TOUCH_AGE_PREF, PhoneVsync.PREF, SfTiming.PREF, VmGfx.ONE_GO_PREF, VmGfx.CTX_GUARD_PREF, CtxRelief.PREF, VmGfx.DIRECT_PREF, VmGfx.POST_ASYNC_PREF, SlideWatch.PREF, "swipe", "atrace", "pickFour", VmGfx.PRESENT_AT_PREF, "binFmtZero", "openLog")
    // → 测试
    part(DevPart.Test, "cmp", "net", "vib", "slide", "gap", "gpu", "kcheck", "disk", "rom", "m0", "bench", "kperf", "scene", "m1", "c0", "g0", "g0c", "qti", "g0b", "ramp")
    // 内核页：版本、KernelSU、内置参数、启动参数、安全模式、详细日志、SELinux
    part(DevPart.Boot, KsuSafeBoot.PREF, "verboseBoot", "selinux")
    go(Route.DevGroup(DevPart.Boot))
    lay(9000)
    texts().let { t -> for (w in listOf("KernelSU", "内置参数", "启动参数", "恢复默认", "panic=10", "debug", "nokaslr")) assertTrue(w, w in t) }
    // 实验室：测流畅度的开关；开始测试、只测手机、对比、记录
    part(DevPart.Graphics, "smoothBtn")
    go(Route.Lab)
    lay(9000)
    texts().let { t -> for (w in listOf("M0 基准", "两种模式对比", "测试记录")) assertTrue("$w：$t", w in t); assertTrue(t.toString(), t.any { "只测手机" in it }) }
    // 开发者选项 → 运行模式、实验室 → 快速模式：设置里的「运行方式」
    go(Route.AppSettings)
    lay(9000)
    texts().let { t -> for (w in listOf("运行方式", "快速模式", "安全模式")) assertTrue(w, w in t) }
    // 开发者选项 → 远程测试
    go(Route.Developer)
    lay(9000)
    assertTrue("远程测试" in texts())
  }

  /** 滑动测试页：比一比的四样都在，没开机点不动；上次比出来的在下面 */
  @Test fun slideCompareRows() {
    val r = SlideCompare(SlideCompare.SHARE, 1)
    for (neu in SlideCompare.ORDER) for (i in 0 until 7) r.all += SlideCompare.Swipe().apply { pos = i; this.neu = neu; want = 100.0; miss = (if (neu) 3.0 else 12.0) + i % 3; late = 1.0; late90 = 3.0 }
    r.rounds = 1
    store.prefs().edit().putString("slideVs", "${System.currentTimeMillis()}\n${r.text("App 1。甲")}").commit()
    go(Route.Developer, Route.SlideTest)
    lay(9000)
    val t = texts()
    for (x in SlideCompare.ITEMS) assertTrue(x.title, x.title in t)
    assertTrue("$t", "比出来的：应用优先用核" in t && t.any { it.startsWith("「4096」更顺：") } && t.any { "现在比不了：先开机" in it })
    assertTrue("$t", t.any { "默认的设置没有改" in it })
    shot("slide-compare")
  }

  // ---- 「改动过的」 ----

  /** 每一项都改一下：马上列在最上面、写着现在的值；改回去就没了，撤销又回来 */
  @Test fun changedOnesAreListedAndGoBack() {
    go(Route.AppSettings, Route.Developer)
    assertTrue("都是默认值，没有改动过的。" in texts())
    for (s in DEV_SETTINGS) {
      @Suppress("UNCHECKED_CAST")
      when (s) {
        is DevToggle -> s.set(!s.def)
        is DevPick -> s.set(1)
        is DevText -> s.set(if (s === BOOT_ARGS) "loglevel=7" else "nobin")
        else -> throw AssertionError(s.key)
      }
      idle()
      lay()
      if (s.key == RunMode.DIRECT_PREF) idle()
      assertEquals(s.title, listOf(s.key), devChanged().map { it.key })
      texts().let { t -> assertTrue("「${s.title}」没列出来：$t", "改动过的" in t && s.title in t && s.text() in t) }
      tap("把「${s.title}」改回默认")
      assertFalse("「${s.title}」没改回去", s.changed)
      assertTrue(s.title, "都是默认值，没有改动过的。" in texts())
    }
    tap("撤销")
    val last = DEV_SETTINGS.last()
    assertTrue("撤销没回来", last.changed && last.title in texts())
  }

  @Test fun allBackAtOnce() {
    store.prefs().edit().putBoolean("accelSvc", true).putBoolean("accelLazy", true).putBoolean(VmScreen.TOUCH_NOW_PREF, false).putString("extraArgs", "debug").commit()
    go(Route.AppSettings)
    lay(4000)
    assertTrue(texts().toString(), "改动过 4 项" in texts())
    tap("开发与测试")
    assertTrue("开了 2 项" in texts())
    shot("changed")
    tap("全部改回")
    assertEquals(0, devChanged().size)
    assertTrue(texts().toString(), "都改回默认了" in texts() && "开了 2 项" !in texts())
    tap("撤销")
    assertEquals(4, devChanged().size)
    // 改回去的参数，从启动参数那页出来不会又写回去
    go(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Boot))
    AppState.back()
    BOOT_ARGS.reset()
    idle(6)
    assertEquals("", engine.extraArgs())
  }

  /** 打开前要问的：不答应就还是关着 */
  @Test fun askingFirst() {
    for (s in DEV.flatMap { it.rows }.filterIsInstance<DevToggle>().filter { it.ask != null }) {
      s.turn(true)
      assertFalse(s.title, s.get())
      val d = AppState.dialog!!
      AppState.dialog = null
      d.onConfirm("")
      assertTrue(s.title, s.get())
      s.turn(false)
      assertNull(AppState.dialog)
      assertFalse(s.title, s.get())
    }
  }

  /** 新加速到第 4 档，内存那页多出两项，那句「会多出两项」就不说了；这时才搜得到它们 */
  @Test fun twoMoreInMemory() {
    val name = MemFlow.CACHE_TITLE.removePrefix("厂商系统：")
    go(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Memory))
    lay(6000)
    texts().let { t -> assertTrue(t.toString(), name !in t && t.any { "会多出两项" in it }) }
    assertTrue(settingsIndex(c).none { it.title == MemFlow.CACHE_TITLE })
    engine.boost.set(MakerBoost.FLOW)
    AppState.refresh()
    idle()
    lay(6000)
    texts().let { t -> assertTrue(t.toString(), name in t && t.none { "会多出两项" in it }) }
    assertTrue(settingsIndex(c).any { it.title == MemFlow.CACHE_TITLE })
  }

  // ---- 搜索 ----

  @Test fun searchFindsWhatPeopleType() {
    val all = settingsIndex(c)
    fun first(q: String, want: String) = assertEquals("搜「$q」", want, all.find(q).firstOrNull()?.title)
    fun has(q: String, vararg want: String) = all.find(q).map { it.title }.let { t -> for (w in want) assertTrue("搜「$q」该有「$w」：$t", w in t) }
    first("120Hz", "屏幕刷新率")
    first("分辨率", "画面大小和清晰度")
    first("震动", "震动")
    has("振动", "震动", "试震动")
    first("优化应用", OPT_TITLE)
    has("编译", OPT_TITLE)
    has("启动慢", OPT_TITLE)
    first("刷机包", "导入系统")
    has("开发者选项", "开发与测试")
    has("内存", "内存", MemGive.TITLE, DevPart.Memory.title)
    has("后台", "留在后台", "停用子进程限制", MemGive.TITLE)
    has("附加内核参数", "启动参数")
    has("归还内存", MemGive.TITLE)
    has("gsi 应急", "跳过 bpf 加载")
    has("实验室", "M0 基准")
    has("声音", "声音")
    has("机型", "手机信息")
    has("SELinux", "SELinux")
    has("wifi", "上网", "联网方式", "Wi-Fi 名字和密码", "按流量计费", "自检")
    has("以太网", "联网方式")
    has("清晰度", "画面大小和清晰度")
    has("实际的刷新率", GuestRefresh.ADOPT_TITLE)
    has("按应用降", GuestRefresh.HOLD_TITLE)
    has("推后诊断", "滑动时推后诊断")
    has("停用名单", VmEngine.NO_STOPS_TITLE)
    has("多给内存", MemAuto.TITLE)
    assertTrue("不是厂商系统，没有这一页", all.none { it.title == "App 自己改的地方" })
    assertEquals(listOf(Route.Adapt(c.id)), settingsIndex(c, true).find("停用名单").filter { it.title == "App 自己改的地方" }.map { it.route })
    c.net = false
    assertTrue("没开上网，那几行也没有", settingsIndex(c).none { it.at == VmAt.LINK || it.at == VmAt.SSID })
    c.net = true
    assertEquals(emptyList<Hit>(), all.find("洗衣机"))
    assertEquals(emptyList<Hit>(), all.find("  "))
    // 表里每一项都搜得到自己的名字
    for (e in DEV.flatMap { it.rows }.filter { it.words.isNotEmpty() && it.shown() }) assertTrue(e.title, all.find(e.title).any { it.title == e.title })
    // 一台都没有：没有「这台」的那些
    assertTrue(settingsIndex(null).none { it.where.contains("主力机") } && settingsIndex(null).isNotEmpty())
  }

  @Test fun searchOnThePage() {
    go(Route.AppSettings)
    type("120Hz")
    texts().let { t -> assertTrue(t.toString(), "找到 4 项" in t && "屏幕刷新率" in t && "主力机 › 设置" in t && "外观" !in t) }
    type("洗衣机")
    assertTrue("没找到。换个说法试试，比如「内存」「后台」。" in texts())
    type("自旋")
    tap("spawn 自旋")
    assertEquals(Route.DevGroup(DevPart.Accel), AppState.top)
    // 回来，搜的词还在；再按返回先清空
    AppState.back()
    idle()
    lay()
    assertTrue(texts().toString(), "找到 1 项" in texts())
    a.onBackPressedDispatcher.onBackPressed()
    idle()
    lay()
    assertEquals(Route.AppSettings, AppState.top)
    assertTrue("外观" in texts())
    // 就在这一页的：结果收起来，那一行露出来
    type("运行方式")
    tap("运行方式")
    waitSeen("快速模式")
  }

  /** 等它滚到眼前；跳转里有等的真时钟 */
  private fun waitSeen(title: String) {
    val h = a.resources.configuration.screenHeightDp * 2f
    fun seen() = nodes().any { title in words(it) && it.boundsInRoot.let { b -> b.height > 0 && b.top >= 0 && b.bottom <= h } }
    val t0 = System.nanoTime()
    while (AppState.jumpTo != null && System.nanoTime() - t0 < 5_000_000_000L) {
      Thread.sleep(20)
      lay()
    }
    lay()
    assertTrue("跳到了，看不见「$title」：${AppState.top} ${texts()}", seen())
  }

  /** 每一条搜索结果点了，那一行都在眼前；收着的一段自己展开 */
  @Test fun everyHitLandsOnItsRow() {
    val bad = ArrayList<String>()
    for (h in settingsIndex(c)) {
      if ('/' !in h.at || h.route == Route.VmSettings(c.id)) continue  // 这台的设置见下面那条
      go(Route.AppSettings)
      AppState.jump(h.route, h.at)
      idle()
      lay()
      val title = when (h.at) { RUN_AT -> "快速模式"; "look/look" -> "主题色"; "ask/sensors" -> "传感器"; else -> DEV.firstNotNullOfOrNull { s -> s.rows.firstOrNull { s.route == h.route && s.at(it) == h.at }?.let(s::name) } ?: VM_NEW[h.title] ?: h.title }
      runCatching { waitSeen(title) }.onFailure { bad += "${h.where}「${h.title}」→ ${h.at}" }
    }
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }

  /** 虚拟机设置那几页里的叫法和搜索结果的不一样的（搜索那边换成新名字以后删掉） */
  private val VM_NEW = mapOf(
    "屏幕刷新率" to "刷新率", "画面大小和清晰度" to "分辨率", "图形" to "显卡", "上网" to "联网", "Wi-Fi 名字和密码" to "名称", "打开 App 时自动开机" to "启动灵卓时自动开机", "开好后进入画面" to "开机后打开画面",
    "换系统" to "系统", "名字" to "名称", "用电脑 adb 连" to "允许 adb 连接", "复制一台" to "复制虚拟机", "恢复出厂" to "恢复出厂设置", "删除这台" to "删除虚拟机",
  )

  /** 这台的设置里的也一样，还真的闪了。Wi-Fi 那几行要等后台读完才有；用以太网时没有名字、计费这两行，闪「联网方式」 */
  @Test fun everyHitInVmSettingsFlashesItsRow() {
    val names = VM_NEW
    val bad = ArrayList<String>()
    val wash = palOf(false).accentWash.toArgb()
    fun washed(): Int {
      val b = Bitmap.createBitmap(a.resources.configuration.screenWidthDp * 2, a.resources.configuration.screenHeightDp * 2, Bitmap.Config.ARGB_8888)
      root.draw(Canvas(b))
      return (0 until b.height step 6).count { b.getPixel(52, it) == wash } * 6
    }
    for (eth in listOf(false, true)) {
      store.editWifi(c) { it.mode = if (eth) WifiSet.ETH else WifiSet.AUTO }
      for (h in settingsIndex(c)) {
        if ('/' !in h.at || h.route != Route.VmSettings(c.id) || eth && !h.at.startsWith("net/")) continue
        go(Route.AppSettings)
        AppState.jump(h.route, h.at)
        val title = if (eth && h.at in listOf(VmAt.SSID, VmAt.METER)) "联网方式" else names[h.title] ?: h.title
        runCatching {
          waitSeen(title)
          val n = washed()
          assertTrue("闪了 $n 像素高", n >= 48 && (n < 300 || !h.at.startsWith("net/")))
        }.onFailure { bad += "「${h.title}」→ ${h.at}${if (eth) "（以太网）" else ""}：${it.message!!.take(60)}" }
      }
    }
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }

  /** 这台的设置里各行的地方是那一页写的：那边改了，这里先红。那一页还是旧排法（没有「屏幕」一段）时先不查 */
  @Test fun placesInVmSettingsExist() {
    val t = listOf("VmSettingsScreen", "WifiRows").joinToString("") { File("src/main/java/com/xycs/vmbench/ui/$it.kt").readText() }
    org.junit.Assume.assumeTrue("item(\"screen\")" in t)
    val names = Regex("const val (\\w+) = \"([^\"]+)\"").findAll(File("src/main/java/com/xycs/vmbench/ui/SettingsSearch.kt").readText()).associate { it.groupValues[2] to it.groupValues[1] }
    for (h in settingsIndex(c)) if (h.route == Route.VmSettings(c.id)) assertTrue("「${h.title}」跳去的「${h.at}」不在 VmSettingsScreen.kt 里", "\"${h.at}\"" in t || names[h.at]?.let { "VmAt.$it" in t } == true)
  }

  // ---- 底栏、图 ----

  @Test fun threeTabs() {
    go()
    fun all(x: SemanticsNode): List<String> = words(x) + x.children.flatMap { all(it) }
    val nav = nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.Tab }.map { all(it).first() }
    assertEquals(listOf("手机", "系统", "设置"), nav)
    assertEquals(listOf(Route.Home, Route.Library, Route.AppSettings), AppState.tabs.toList())
    for ((n, r) in listOf("系统" to Route.Library, "设置" to Route.AppSettings, "手机" to Route.Home)) {
      tap(n, last = true)
      assertEquals(r, AppState.top)
    }
  }

  private fun shots(tag: String) {
    go(Route.AppSettings)
    shot("$tag-settings-screen", true)
    shot("$tag-settings")
    type("内存")
    shot("$tag-search")
    type("洗衣机")
    shot("$tag-search-none", true)
    go(Route.AppSettings, Route.MoreSettings)
    shot("$tag-more")
    go(Route.AppSettings, Route.Developer)
    shot("$tag-dev-none")
    store.prefs().edit().putBoolean("accelSvc", true).putString("extraArgs", "loglevel=7 cohost_spawn_spin=2000 vm.bpf_skip=1").putBoolean(GuestRefresh.PIN_PREF, false).putString(RunMode.JIT_PREF, RunMode.JIT_VALUES[1]).commit()
    AppState.refresh()
    shot("$tag-dev")
    for (p in DevPart.entries) {
      go(Route.AppSettings, Route.Developer, Route.DevGroup(p))
      shot("$tag-${p.name.lowercase()}-screen", true)
      lay(16000)
      nodes().filter { it.config.getOrNull(SemanticsProperties.StateDescription) == "已收起" }.forEach { it.config.getOrNull(SemanticsActions.OnClick)?.action!!() }
      idle()
      shot("$tag-${p.name.lowercase()}")
    }
    go(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Test), Route.Lab)
    shot("$tag-m0")
  }

  @Test fun light() = shots("light")
  @Test @Config(qualifiers = "+night") fun dark() = shots("dark")
  @Test @Config(fontScale = 1.6f) fun big() = shots("big")
}
