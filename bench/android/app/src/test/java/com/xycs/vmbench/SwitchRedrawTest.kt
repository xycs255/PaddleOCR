package com.xycs.vmbench

import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.io.File
import java.time.Duration

/**
 * 开关点了当场要变。真出过的毛病：开发者选项里点了没反应，退出去再进来才显示开着——设置当场就存好了，只是那一行没有重画
 * （参数没变的组件会被 Compose 跳过）。这里把每一页的开关挨个点两下，看的是界面上的状态，不是存下来的值。
 * 不能在中间调 AppState.refresh()，那样什么都会重画，查不出来。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class SwitchRedrawTest {
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig

  @Before fun open() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    a = ctl.get()
    val d = File(RuntimeEnvironment.getApplication().filesDir, "android14").apply { mkdirs() }
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    c = store.create("主力机").apply { bootSec = 96; net = true; save() }
  }

  @After fun close() {
    AppState.dialog = null
    ctl.pause().stop().destroy()
    idle()
    VmGfx.setForTest(null, null)
  }

  private fun idle() = repeat(3) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
  }

  /** 纸要够长，不然屏幕外的行没有。重画会把窗口排回手机的大小，所以每点一下都要再排；只排版，不会让哪一行重画 */
  private fun lay() {
    val root = a.window.decorView
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(18000, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, 18000)
    idle()
  }

  private fun show(vararg r: Route) {
    AppState.reset(*r)
    idle()
    lay()
    // 收着的一段先展开
    nodes().filter { it.config.getOrNull(SemanticsProperties.StateDescription) == "已收起" && it.config.contains(SemanticsActions.OnClick) }.forEach(::click0)
  }

  private fun more(s: DevSub) = listOf(Route.AppSettings, Route.Developer, Route.DevMore(s))
  private val DIRECT = "系统文件直接映射"
  private val names = listOf("关闭", "仅数据", "数据和程序")
  private fun dev(p: DevPart) = listOf(Route.AppSettings, Route.Developer, Route.DevGroup(p))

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
    roots(a.window.decorView)
    return out
  }

  private fun words(n: SemanticsNode): List<String> =
    (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + n.children.flatMap(::words)

  private fun switches() = nodes().filter { it.config.contains(SemanticsProperties.ToggleableState) }
  private fun name(n: SemanticsNode) = words(n).firstOrNull() ?: "?"
  private fun one(title: String) = switches().first { name(it) == title }
  private fun on(title: String) = one(title).config[SemanticsProperties.ToggleableState] == ToggleableState.On
  private fun usable(n: SemanticsNode) = !n.config.contains(SemanticsProperties.Disabled)

  private fun click(n: SemanticsNode) {
    n.config[SemanticsActions.OnClick].action!!()
    idle()
    AppState.dialog?.let { d ->  // 先问一句的：点确定
      AppState.dialog = null
      d.onConfirm("")
      idle()
    }
    lay()
  }

  /** 这一页能点的开关都点两下；返回没有当场变的 */
  private fun stuck(vararg r: Route): Pair<Int, List<String>> {
    show(*r)
    val names = switches().filter(::usable).map(::name)
    val bad = ArrayList<String>()
    for (n in names) for (i in 1..2) {
      if (switches().none { name(it) == n && usable(it) }) continue  // 别的开关让它变灰了
      val was = on(n)
      click(one(n))
      if (on(n) == was) bad += "${r.last()}「$n」第 $i 下"
    }
    return names.size to bad
  }

  @Test fun everySwitchMovesAtOnce() {
    val bad = ArrayList<String>()
    val pages = listOf(
      listOf<Route>(Route.AppSettings), listOf(Route.AppSettings, Route.MoreSettings),
      dev(DevPart.Boot), dev(DevPart.Accel), dev(DevPart.Memory), dev(DevPart.Graphics), dev(DevPart.Test), more(DevSub.Cache), more(DevSub.Buffers), more(DevSub.Maker), more(DevSub.Record),
      listOf(Route.Detail(c.id), Route.VmSettings(c.id)),
      listOf(Route.Detail(c.id), Route.Privacy(c.id)), listOf(Route.Detail(c.id), Route.Transfer(c.id)),
      listOf(Route.Detail(c.id), Route.DeviceInfo(c.id)), listOf(Route.NewSystem),
    )
    val count = HashMap<Route, Int>()
    for (p in pages) {
      val (n, b) = stuck(*p.toTypedArray())
      count[p.last()] = n
      println("${p.last()}：$n 个开关，${b.size} 次没变")
      bad += b
    }
    // 表里有几个（现在该显示的），页面上就有几个
    for ((r, l) in DEV.filter { it.part != null }.groupBy { it.route }) {
      val want = l.flatMap { it.rows }.filterIsInstance<DevToggle>().count { it.key != MemFlow.CACHE_PREF && it.key != MemFlow.TRIM_PREF }
      assertEquals("$r 的开关", want, count[r])
    }
    assertTrue("这台的设置的开关没找全", count[Route.VmSettings(c.id)]!! >= 5)
    assertEquals("点了没有当场变：\n" + bad.joinToString("\n"), 0, bad.size)
  }

  /** 选一项、填一项的行也一样 */
  @Test fun everyValueShowsAtOnce() {
    val bad = ArrayList<String>()
    fun row(title: String) = nodes().last { it.config.contains(SemanticsActions.OnClick) && name(it) == title }
    for ((r, l) in DEV.filter { it.part != null }.groupBy { it.route }) {
      show(Route.AppSettings, Route.Developer, r)
      for (e in l.flatMap { it.rows }) {
        if (e !is DevPick && (e !is DevText || e === BOOT_ARGS)) continue
        val t = e.title
        click0(row(t))
        val d = AppState.dialog!!
        AppState.dialog = null
        val want = if (e is DevPick) {
          val i = d.items!!.indices.first { it != d.selected }
          d.onPick(i)
          e.text(i)
        } else {
          d.onConfirm("nobin")
          "nobin"
        }
        idle()
        lay()
        if (words(row(t)).none { it == want }) bad += "「$t」还是 ${words(row(t))}，该有「$want」"
      }
    }
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }

  /** 「系统文件直接映射」：选了马上变，说明里现在怎样也跟着变；关掉、再打开都一样，不用退出去再进来 */
  @Test fun theMappedFilesRowMovesAtOnce() {
    show(*dev(DevPart.Memory).toTypedArray())
    fun row() = nodes().last { it.config.contains(SemanticsActions.OnClick) && name(it) == DIRECT }
    fun wait(want: String) {
      for (i in 0 until 200) {
        if (words(row()).any { want in it }) return
        Thread.sleep(10)
        idle(); lay()
      }
      throw AssertionError("该说「$want」，还是 ${words(row())}")
    }
    assertTrue(words(row()).toString(), words(row()).any { it == "关闭" } && words(row()).any { "1.5 GB" in it && "快速模式" in it })
    for (i in listOf(1, 2, 0, 1, 0)) {
      click0(row())
      val d = AppState.dialog!!
      AppState.dialog = null
      assertEquals(names, d.items)
      d.onPick(i)
      idle(); lay()
      assertTrue("点了「${names[i]}」，还是 ${words(row())}", words(row()).any { it == names[i] })
      assertEquals(i, engine.direct.mode())
      if (i > 0) wait("文件准备失败")  // 这里的系统镜像是空文件：没做成要写出来
    }
  }

  /** 关着、以前准备好的还留着：点「删除已准备的文件」，那一行和说明里的话当场就没了 */
  @Test fun deletingTheMappedFilesShowsAtOnce() {
    val f = File(store.image.dir, "direct.bin").apply { writeBytes(ByteArray(3 shl 20)) }
    show(*dev(DevPart.Memory).toTypedArray())
    fun row() = nodes().lastOrNull { it.config.contains(SemanticsActions.OnClick) && name(it) == "删除已准备的文件" }
    fun wait(there: Boolean) {
      for (i in 0 until 200) {
        if ((row() != null) == there) return
        Thread.sleep(10)
        idle(); lay()
      }
      throw AssertionError(if (there) "没有「删除」那一行" else "删掉了，那一行还在：${words(row()!!)}")
    }
    wait(true)
    click0(row()!!)
    for (i in 0 until 200) if (f.exists()) Thread.sleep(10)
    assertTrue(!f.exists())
    wait(false)
  }

  private fun click0(n: SemanticsNode) {
    n.config[SemanticsActions.OnClick].action!!()
    idle()
    lay()
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).let { it.isAccessible = true; it.set(engine, v) }

  private fun run(stage: Int?) {
    set("vm", if (stage == null) null else object : Process() {
      override fun getOutputStream() = null
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
    engine.current = if (stage == null) null else c
    engine.stage = stage ?: 0
    engine.startedAt = android.os.SystemClock.elapsedRealtime() - 48_000
    engine.kernelVersion = if (stage == null) null else "7.2.0-rc4-uml"
    engine.level = if (stage == null) 0 else if (stage == VmEngine.DONE) VmEngine.OK else VmEngine.WORK
  }

  /** 页面上的字和开关、按钮的样子。数字去掉：开了多久这类一直在走 */
  private fun look(): List<String> = nodes().mapNotNull { n ->
    val s = (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) +
      (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) +
      listOfNotNull(n.config.getOrNull(SemanticsProperties.ToggleableState)?.toString(), "灰".takeIf { n.config.contains(SemanticsProperties.Disabled) })
    s.joinToString("|").replace(Regex("[0-9]+"), "#").ifEmpty { null }
  }

  /** 停在一页上，状态变了，看到的要和退出去再进来一样 */
  @Test fun stayingShowsTheSameAsComingBack() {
    val id = c.id
    val pages = listOf(
      listOf<Route>(Route.Home), listOf(Route.Library), listOf(Route.Lab), listOf(Route.AppSettings), listOf(Route.AppSettings, Route.MoreSettings),
      listOf(Route.AppSettings, Route.Developer), dev(DevPart.Boot), dev(DevPart.Accel), dev(DevPart.Memory), dev(DevPart.Graphics), dev(DevPart.Test),
      listOf(Route.AppSettings, Route.Storage),
      listOf(Route.Detail(id)), listOf(Route.Detail(id), Route.VmSettings(id)), listOf(Route.Detail(id), Route.Trouble(id)),
      listOf(Route.Detail(id), Route.Privacy(id)), listOf(Route.Detail(id), Route.Transfer(id)), listOf(Route.Detail(id), Route.DeviceInfo(id)),
      listOf(Route.Detail(id), Route.Ksu(id)), listOf(Route.Detail(id), Route.Snapshots(id)), listOf(Route.Detail(id), Route.SelfCheck(id)),
      listOf(Route.Detail(id), Route.GpuCheck(id)), listOf(Route.Detail(id), Route.KernelCheck(id)), listOf(Route.Detail(id), Route.DiskCheck(id)),
      listOf(Route.Detail(id), Route.CohostCheck(id)), listOf(Route.Detail(id), Route.Floating(id)), listOf(Route.NewSystem),
      listOf(Route.Bench), listOf(Route.KPerf), listOf(Route.Import),
    )
    val p = store.prefs()
    val changes = listOf<Pair<String, () -> Unit>>(
      "开始开机" to { run(4) }, "开好了" to { run(VmEngine.DONE) }, "正在关机" to { set("shuttingDown", true) },
      "关了" to { set("shuttingDown", false); run(null) },
      "换成快速模式" to { engine.setRunMode(1 - engine.runMode()) },
      "改了设置" to {
        for (k in listOf("verboseBoot", "smoothBtn", "cohostTest", "forkTune")) p.edit().putBoolean(k, !p.getBoolean(k, false)).apply()
        c.adbForward = !c.adbForward; c.clipSync = !c.clipSync; c.noCapture = !c.noCapture; c.vibrate = !c.vibrate; c.autoEnter = !c.autoEnter
      },
      "正在测速" to { set("perfBusy", true) }, "测完" to { set("perfBusy", false) },
    )
    val bad = ArrayList<String>()
    for (r in pages) {
      show(*r.toTypedArray())
      for ((what, act) in changes) {
        act()
        AppState.refresh()
        idle(); lay()
        val stay = look()
        AppState.reset(Route.Help)
        idle()
        show(*r.toTypedArray())
        val back = look()
        if (stay.sorted() != back.sorted()) bad += "${r.last()} $what：停着 ${(stay - back.toSet()).take(4)}  重进 ${(back - stay.toSet()).take(4)}（${stay.size} / ${back.size} 行）"
      }
    }
    println(bad.joinToString("\n"))
    assertEquals(bad.joinToString("\n"), 0, bad.size)
  }
}
