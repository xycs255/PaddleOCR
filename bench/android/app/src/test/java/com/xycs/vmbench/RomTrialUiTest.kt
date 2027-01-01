package com.xycs.vmbench

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.xycs.vmbench.rom.RomAdapt
import com.xycs.vmbench.rom.RomTrial
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/** 自己试的界面，用假内核走一遍：问一次、试的时候、试完、没成的报告、每处的开关。图在 app/build/ui-shots，trial- 开头 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class RomTrialUiTest {
  @get:org.junit.Rule val close = CloseScreens()
  @get:org.junit.Rule val vmDone = VmDone()
  private lateinit var ctl: ActivityController<VmActivity>
  private lateinit var c: VmConfig
  private lateinit var lib: File
  private val root: View get() = ctl.get().window.decorView

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    AppState.dialog = null
    val app = RuntimeEnvironment.getApplication()
    lib = File(app.cacheDir, "trialui")
    VmStore.deleteTree(lib)
    assertTrue(lib.mkdirs())
    app.applicationInfo.nativeLibraryDir = lib.path
    VmGfx.setForTest(0, null)
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    val e = engine
    e.guest.startTimeoutMs = 50
    e.guest.pollMs = 5
    e.store.image.dir.mkdirs()
    for (p in AndroidImage.PARTS) StoreFixture.img(e.store.image.part(p), 1, false)
    StoreFixture.put(File(e.store.image.dir, "READY"), '1'.code.toByte())
    c = maker("一加")
  }

  @After fun tearDown() {
    engine.forceStop()
    until { !engine.busy && !engine.running() }
    AppState.dialog = null
    AppState.setTheme(0)
    VmGfx.setForTest(null, null)
    VmStore.disk = VmStore.Disk()
  }

  private fun maker(name: String): VmConfig {
    val g = StoreFixture.gsi(engine.store, "厂商包")
    // 有一条指到没有的文件、App 会改指到同类文件的属性
    StoreFixture.put(File(g.dir, "ROM"), *("vmrom-facts 1\npart system 1 " + "a".repeat(64) + "\nblank my_company\nmodel PKX110\nname ColorOS 16.0.7\nprop-path ro.demo.codecs=/vendor/etc/media_codecs_demo.xml\nend").toByteArray())
    return engine.store.create(name).apply {
      system = VmConfig.gsi(g.id())
      net = false
      root = VmConfig.ROOT_NONE
      save()
    }
  }

  // ---- 假内核 ----

  private fun l(s: Int, pid: Int, rest: String) = String.format("12-26 14:56:%02d.738  %4d  %4d %s\n", s, pid, pid, rest)

  private fun kernel(body: String) {
    val b = StringBuilder(l(1, 485, "I boot_progress_start: 5481") + l(1, 485, "D Zygote  : System server process 845 has been created"))
    for (i in 0..1) {
      val pid = 1297 + i
      b.append(l(2 + i, 845, "I am_proc_start: [0,$pid,1000,com.oplus.demo,service,{com.oplus.demo/com.oplus.demo.server.DemoService}]"))
        .append(l(2 + i, pid, "E AndroidRuntime: FATAL EXCEPTION: main")).append(l(2 + i, pid, "E AndroidRuntime: Process: com.oplus.demo, PID: $pid"))
        .append(l(2 + i, pid, "E AndroidRuntime: java.lang.RuntimeException: Unable to create service com.oplus.demo.server.DemoService: java.lang.IllegalStateException: bluetooth adapter is null"))
    }
    File(lib, "crash.txt").writeText(b.toString())
    File(lib, "fine.txt").writeText(b.lines().take(2).joinToString("\n") + "\n")
    val f = File(lib, "libumlandroid.so")
    f.writeText("#!/bin/sh\necho x >>$lib/boots\nn=$(wc -l <$lib/boots)\nfor a; do case \"\$a\" in initrd=*) cp \"\${a#initrd=}\" $lib/rd\$n;; esac; done\n" +
      "crash() { cp $lib/crash.txt ${engine.shareDir()}/romlog/boot.txt; }\nfine() { cp $lib/fine.txt ${engine.shareDir()}/romlog/boot.txt; }\necho \"init: starting service 'console'...\"; echo 'init second stage started'\n$body\n")
    assertTrue(f.setExecutable(true))
    File(lib, "boots").delete()
  }

  private val boots get() = File(lib, "boots").let { if (it.exists()) it.readLines().size else 0 }

  private fun initrd(n: Int) = File(lib, "rd$n").readText(Charsets.ISO_8859_1)

  private val desk = "echo sys.boot_completed=1; while read x; do case \"\$x\" in *'reboot -p'*) echo 'reboot: Power down'; exit 0;; *'su 0 reboot'*) exit 99;; esac; done"

  private fun until(ok: () -> Boolean) {
    var i = 0
    while (i++ < 4000 && !ok()) {
      Thread.sleep(5)
      shadowOf(Looper.getMainLooper()).idle()
    }
    assertTrue("${engine.stage} ${engine.status}", ok())
  }

  private fun pass(ms: Long) {
    for (t in 0 until ms step 5000) {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000))
      Thread.sleep(3)
    }
  }

  // ---- 页面 ----

  private fun lay(h: Int) {
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, h)
  }

  private fun idle(h: Int) {
    AppState.refresh()
    lay(h)
    repeat(4) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    lay(h + 2)
    lay(h)
  }

  private fun shot(name: String, tall: Int = 844) {
    idle(tall * 2)
    val b = Bitmap.createBitmap(780, tall * 2, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "trial-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun nodes(): List<SemanticsNode> {
    idle(9000)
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

  private fun words(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: ""

  private fun page(vararg r: Route): String {
    if (r.isNotEmpty()) AppState.reset(*r)
    return nodes().map(::words).filter { it.isNotEmpty() }.joinToString("\n")
  }

  private fun tap(text: String) {
    var n: SemanticsNode? = nodes().lastOrNull { words(it) == text } ?: throw AssertionError("没有「$text」：\n" + page())
    while (n != null && SemanticsActions.OnClick !in n.config) n = n.parent
    n!!.config[SemanticsActions.OnClick].action!!()
  }

  private fun has(t: String, vararg s: String) = s.forEach { assertTrue("没有「$it」：\n$t", it in t) }

  private fun not(t: String, vararg s: String) = s.forEach { assertFalse("不该有「$it」：\n$t", it in t) }

  private fun note(): Notification = VmService.running(RuntimeEnvironment.getApplication())

  private fun Notification.str(k: String) = extras.getCharSequence(k).toString()

  /** 问一次 → 第一次没成 → 停掉那个再开 → 到桌面、看满 → 说一句、列每处改动、拨开关。画面当场跟着变 */
  @Test fun fromTheQuestionToTheSwitches() {
    kernel("if [ \$n = 1 ]; then crash; while read x; do :; done; fi; fine; $desk")
    var t = page(Route.Detail(c.id))
    has(t, "App 自己改的地方\n开机前 74 处")
    tap("开机")
    val d = AppState.dialog!!
    assertEquals("要不要让它自己试？", d.title)
    assertTrue("不能反悔的写在最前面", d.message!!.startsWith("选「直接开机」，这台以后就不能再自动试了"))
    has(d.message!!, "大约 15 分钟", "会热", "屏幕要亮着", "不保证能到桌面")
    assertEquals(listOf("让它自己试", "先不开机", "直接开机"), listOf(d.confirm, d.cancel, d.extra))
    assertFalse("还没答应就不开", engine.busy)
    AppState.dialog = null
    tap("开机")
    assertNotNull("先不开机的，下次点开机再问", AppState.dialog)
    val yes = AppState.dialog!!.onConfirm
    AppState.dialog = null
    yes("")

    until { boots == 1 && engine.hasConsole() && engine.stage > 0 }
    assertEquals(Route.Detail(c.id), AppState.top)
    t = page()
    has(t, "正在自己试", "第 1 次，最多 3 次", "已用 0 分钟，一共大约 15 分钟", "这次\n先原样开一次", "屏幕要亮着", "停下", "看日志", "正在开机：第")
    not(t, "上次\n", "开好会通知你", "停止开机", "开好后进入画面")
    assertTrue("屏幕一直亮着", ctl.get().window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
    shot("1-first")
    val n = note()
    has(n.str(Notification.EXTRA_TITLE), "「一加」正在自己试")
    assertEquals("第 1 次，最多 3 次 · 已用 0 分钟", n.str(Notification.EXTRA_TEXT))
    assertEquals(listOf("停下"), n.actions.map { it.title.toString() })

    pass(250_000)  // 四分钟没动静：算没成
    until { boots == 2 && engine.booted() }
    t = page()
    has(t, "第 2 次，最多 3 次", "上次\n停在「", "这次\n先不启动「DemoService」（com.oplus.demo）", "到桌面了，正在看有没有东西反复崩")
    not(t, "进入手机")
    shot("2-second")
    AppState.setTheme(2)
    shot("2-dark")
    AppState.setTheme(0)
    // 从哪儿都进不了画面，小窗也不行
    shadowOf(ctl.get().packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE, true)
    t = page(Route.Detail(c.id), Route.Floating(c.id))
    has(t, "「一加」正在自己试，试完才能进画面")
    pipPending = true
    AppState.go(Route.Screen(c.id))
    page()
    assertEquals(Route.Detail(c.id), AppState.top)
    assertFalse(pipPending)
    AppState.reset()
    ctl.newIntent(android.content.Intent(ctl.get(), VmActivity::class.java).putExtra("open", "screen"))
    assertEquals("旧通知也进不去，到这台的页面看进度", Route.Detail(c.id), AppState.top)
    assertEquals("正在自己试，试完才能进画面", engine.slideTest.cannot())
    has(note().str(Notification.EXTRA_BIG_TEXT), "第 2 次", "上次：停在「", "这次：先不启动「DemoService」")
    t = page(Route.Home)
    has(t, "正在自动尝试", "查看进度")
    not(t, "打开")
    page(Route.Detail(c.id))
    pass(130_000)
    until { engine.trialLine(c)?.get(2) == "到桌面了，再看几分钟" }
    has(page(), "第 2 次，最多 3 次", "这次\n到桌面了，再看几分钟")
    pass(200_000)
    until { engine.trialOver(c) }

    assertEquals("先看结果，不自己跳进画面", Route.Detail(c.id), AppState.top)
    t = page()
    has(t, "能用了\n到桌面以后看了 5 分钟没有大问题", "改了 1 处，都可以单独关掉。", "看改了什么", "知道了", "进入手机", "App 自己改的地方\n1 处")
    shot("3-done")
    assertTrue(note().str(Notification.EXTRA_TITLE).endsWith("运行中"))
    tap("看改了什么")
    t = page()
    has(t, "试出来的", "不启动「DemoService」（com.oplus.demo）", "一起来就崩，这次 2 回", "bluetooth adapter is null", "暂时有效，只看到一次", "开关下次开机生效", "开机前就定好的", "把 ro.demo.codecs 指到 /vendor/etc/media_codecs.xml", "自己试的报告", "现在不能自动试：")
    shot("4-list", 1500)
    tap("不启动「DemoService」（com.oplus.demo）")
    has(page(), "你关掉了")
    tap("把 ro.demo.codecs 指到 /vendor/etc/media_codecs.xml")
    assertEquals(setOf("prop:ro.demo.codecs"), engine.romFixesOff(c))
    has(page(), "有同一类的 media_codecs.xml。\n你关掉了", "别的 73 处")
    AppState.back()
    has(page(), "没有试出要另外改的。", "App 自己改的地方\n开机前 73 处")
    tap("知道了")
    not(page(), "知道了", "看改了什么")

    engine.shutdown()
    until { !engine.busy && !engine.running() }
    kernel("exit 3")
    startVm(c)
    assertNull("问过了，不再问", AppState.dialog)
    until { boots == 1 && !engine.busy && !engine.running() }
    val rd = initrd(1)
    not(rd, "com.oplus.demo", "ro.demo.codecs=")
  }

  /** 怎么试都不行：没开起来那一页有一份短报告，能复制，说得清停在哪、试过什么；还能再来一轮 */
  @Test fun theReportWhenItFails() {
    kernel("crash; exit 3")
    startTrial(c)
    until { !engine.busy && !engine.running() && engine.trialOver(c) }
    val t = page(Route.Detail(c.id))
    has(t, "没开起来", "App 能改的都试过了", "自己试的报告", "复制", "再开一次", "看试的经过")
    val r = engine.trialView(c).report
    has(t, r)
    has(r, "PKX110 · ColorOS 16.0.7", "算数 2 次，一共开机 2 次", "第 1 次开机：停在「", "第 2 次开机：停在「", "不启动「DemoService」（com.oplus.demo）：撤掉了：停了以后还是一样", "结果：没开到桌面")
    has(t, "平常开一次机以后，就不能再自动试了")
    assertTrue("不到一屏：\n$r", r.lines().size <= 12 && r.length < 700)
    shot("5-failed", 1300)
    var copied = ""
    val old = AppState.host
    AppState.host = object : Host by old {
      override fun copy(text: String) {
        copied = text
      }
    }
    tap("复制")
    AppState.host = old
    assertEquals(r, copied)
    tap("App 自己改的地方")
    has(page(), "没开到桌面", "再试一轮", "试出来的")
    kernel("while read x; do :; done")
    tap("再试一轮")
    until { engine.trialOn(c) && engine.hasConsole() }
    has(page(), "第 1 次，最多 3 次")
    tap("停下")
    assertEquals("停下，不试了？", AppState.dialog!!.title)
    AppState.dialog!!.onConfirm("")
    AppState.dialog = null
    until { !engine.busy && !engine.running() }
    assertEquals(RomAdapt.Run.PAUSED, engine.trialView(c).state)
    has(page(Route.Detail(c.id)), "没有试完", "没有试出要另外改的。", "看试的经过", "平常开一次机以后，就不能再自动试了")
    shot("6-stopped")
  }

  /** 每次冒出一个新的：次数用完了还有没试的，不能说都试过了 */
  @Test fun ranOutOfTries() {
    kernel("sed \"s/Demo/Demo\$n/g\" $lib/crash.txt >${engine.shareDir()}/romlog/boot.txt; exit 3")
    startTrial(c)
    until { !engine.busy && !engine.running() && engine.trialOver(c) }
    assertEquals(3, boots)
    val t = page(Route.Detail(c.id))
    has(t, "次数用完了，没试全", "次数用完了，还有 1 处没试，在「App 自己改的地方」", "App 自己改的地方\n2 处，1 条建议")
    not(t, "都试过了")
    shot("8-ran-out", 1300)
  }

  /** 问的那个弹窗，窄屏、普通和最大的字：不能反悔的那句不用滚就看得到，按钮不折行 */
  private fun ask(name: String) {
    askTrial(c)
    val d = AppState.dialog!!
    AppState.dialog = null
    val focus = androidx.compose.ui.focus.FocusRequester()
    ctl.get().runOnUiThread {
      ctl.get().setContent {
        AppTheme(false) { androidx.compose.foundation.layout.Box { DialogCard(d, "", {}, focus) {} } }
      }
    }
    fun size() {
      root.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1440, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, 720, 1440)
    }
    repeat(4) {
      size()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    val b = Bitmap.createBitmap(720, 1440, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "trial-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  @Test @Config(qualifiers = "+w360dp-h720dp-xhdpi") fun askNarrow() = ask("0-ask-360")

  @Test @Config(qualifiers = "+w360dp-h720dp-xhdpi", fontScale = 1.6f) fun askNarrowBig() = ask("0-ask-360-big")

  /** 不用自己试：照平常开一次，以后不再问，/data 从这时起是用户的 */
  @Test fun saidNo() {
    kernel("exit 3")
    startVm(c)
    AppState.dialog!!.onExtra()
    until { boots == 1 && !engine.busy && !engine.running() }
    assertFalse(engine.trialOn(c) || engine.trialAsk(c))
    assertNotNull("开过就算用过，和弹窗里说的一样", engine.trialCannot(c))
    assertEquals(RomAdapt.Run.NONE, engine.trialView(c).state)
    assertFalse(page(Route.Detail(c.id)).contains("自己试的报告"))
  }

  /** 另一台开着：不能直接换过来开（那样就没法自己试了），先关那台，关好再问 */
  @Test fun anotherOneIsRunning() {
    val o = store.create("平常用的")
    kernel(desk)
    engine.start(o)
    until { engine.booted() }
    startVm(c)
    val d = AppState.dialog!!
    assertEquals("先关掉平常用的？", d.title)
    d.onConfirm("")
    AppState.dialog = null
    until { !engine.busy && !engine.running() }
    assertEquals("没有自己换过来", 1, boots)
    startVm(c)
    assertEquals("要不要让它自己试？", AppState.dialog!!.title)
  }

  /** 要重开 App 才能开的：答应过的重开以后接着试，不再问；没问过的先问 */
  @Test fun afterReopeningTheApp() {
    kernel("while read x; do :; done")
    startOnOpen(c)
    assertEquals("要不要让它自己试？", AppState.dialog!!.title)
    assertFalse(engine.busy)
    AppState.dialog = null
    store.prefs().edit().putString("trialNext", c.id).commit()
    startOnOpen(c)
    assertTrue(engine.trialOn(c))
    assertFalse(store.prefs().contains("trialNext"))
    until { engine.hasConsole() }
    engine.trialStop(c)
    until { !engine.busy && !engine.running() }
  }

  /** 反复崩、自动停的单独一段，写明为什么，一个一个能放回 */
  @Test fun stoppedWhileRunningIsListedApart() {
    kernel("while read x; do :; done")
    engine.adaptOf(c)!!.guard(com.xycs.vmbench.rom.RomAdapt.Act.stop("com.oplus.demo", "com.oplus.demo.server.LoopService"), "5 分钟里崩了 4 回，每次都又被拉起来：x")
    var t = page(Route.Detail(c.id), Route.Adapt(c.id))
    has(t, "反复崩，自动停的", "不启动「LoopService」（com.oplus.demo）", "5 分钟里崩了 4 回，每次都又被拉起来：x。", "自动停的，还没有停着它从头开过机", "开关下次开机生效")
    not(t, "试出来的")
    tap("不启动「LoopService」（com.oplus.demo）")
    has(page(), "你关掉了")
  }

  /** 字调大了也放得下；没试过的那台，页面上能自己点开始 */
  @Test @Config(fontScale = 1.6f) fun bigLetters() {
    kernel("while read x; do :; done")
    val t = page(Route.Detail(c.id), Route.Adapt(c.id))
    has(t, "还没有让 App 自己试过", "让它自己试", "别的 73 处")
    shot("7-big-list", 1200)
    tap("让它自己试")
    until { engine.trialOn(c) && engine.hasConsole() }
    shot("7-big", 1200)
    assertTrue(RomTrial.TOTAL_MS == 15 * 60_000L)  // 页面上写的「大约 15 分钟」
  }

  /** 导入页「用它新建」→ 创建并开机：照旧先问要不要自己试，不直接开；默认不上网、不装 Root */
  @Test fun importedThenBootStillAsks() {
    kernel(desk)
    val id = c.system.removePrefix(VmConfig.GSI_PREFIX)
    store.delete(c)
    AppState.reset(Route.Library, Route.Import)
    newVmWith(id)
    assertFalse(AppState.draft.net)
    assertEquals(VmConfig.ROOT_NONE, AppState.draft.root)
    Setup.beginNew()
    for (i in 0 until 200) if (AppState.dialog == null) { idle(1700); Thread.sleep(10) }
    assertNotNull("${AppState.stack.toList()} ${Setup.createError}", AppState.dialog)
    assertEquals("要不要让它自己试？", AppState.dialog!!.title)
    assertFalse(engine.busy || engine.running())
    val made = store.list().single()
    assertEquals(VmConfig.gsi(id), made.system)
    assertTrue(engine.trialAsk(made))
    Setup.vmId = null
  }
}
