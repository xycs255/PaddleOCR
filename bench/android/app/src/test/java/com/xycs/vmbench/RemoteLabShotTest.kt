@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import com.xycs.vmbench.labapp.LabControl
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo
import com.xycs.vmbench.labapp.engine.LabFg
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 假的 :lab 控制接口：状态和设置由测试设，调用记在 log 里。令牌和密钥全是编的金丝雀。 */
class FakeLabControl : LabControl {
  var info: SessionInfo = SessionInfo.off()
  var settings: LabSettings = LabSettings.defaults()
  var keyToReturn = "CANARY-KEY-0123456789abcdefghijklmnopqrstuvwxyzAB"
  val log = ArrayList<String>()
  val listeners = ArrayList<LabControl.Listener>()
  var connects = 0
  var disconnects = 0
  var watches = 0

  fun push(i: SessionInfo) {
    info = i
    for (l in ArrayList(listeners)) l.onState(i)
  }

  override fun connect(app: android.content.Context) { connects++ }
  override fun watch(app: android.content.Context) { watches++ }
  override fun disconnect() { disconnects++ }
  override fun addListener(l: LabControl.Listener) { listeners.add(l) }
  override fun removeListener(l: LabControl.Listener) { listeners.remove(l) }
  override fun state() = info
  override fun settings() = settings
  override fun saveSettings(s: LabSettings, cb: LabControl.Callback<Void>) {
    log.add("saveSettings")
    settings = s
    cb.done(null, null)
  }
  override fun preflight(cb: LabControl.Callback<LabControl.TestReport>) {
    log.add("preflight")
    cb.done(LabControl.TestReport(listOf(LabControl.Check("token", true, ""))), null)
  }
  override fun start(minutes: Int, tiers: MutableSet<String>, rampOk: Boolean, cb: LabControl.Callback<Void>) {
    log.add("start:$minutes:${tiers.sorted().joinToString(",")}:$rampOk")
    cb.done(null, null)
  }
  override fun stop() { log.add("stop") }
  override fun saveToken(token: String, cb: LabControl.Callback<String>) {
    log.add("saveToken:${token.length}")
    cb.done(token.takeLast(4), null)
  }
  override fun clearToken(cb: LabControl.Callback<Void>) { log.add("clearToken"); cb.done(null, null) }
  override fun generateKey(cb: LabControl.Callback<String>) { log.add("generateKey"); cb.done(keyToReturn, null) }
  override fun clearKey(cb: LabControl.Callback<Void>) { log.add("clearKey"); cb.done(null, null) }
  override fun resetAll(cb: LabControl.Callback<Void>) { log.add("resetAll"); cb.done(null, null) }
  override fun testConnection(cb: LabControl.Callback<LabControl.TestReport>) {
    log.add("testConnection")
    cb.done(LabControl.TestReport(listOf(LabControl.Check("repo_private", true, ""), LabControl.Check("token_scope", false, "too_wide"))), null)
  }
  override fun selfCheck(cb: LabControl.Callback<String>) { log.add("selfCheck"); cb.done("ok", null) }
  override fun history(n: Int, cb: LabControl.Callback<MutableList<LabControl.HistoryRow>>) {
    cb.done(arrayListOf(LabControl.HistoryRow(1_760_000_000L, "s-abc123", "device.facts", "done", "ok", 420, "sdk=34 soc=SM8550")), null)
  }
  override fun clearHistory(cb: LabControl.Callback<Void>) { log.add("clearHistory"); cb.done(null, null) }
}

class FakeLocal : LabLocalPort {
  val rows = ArrayList<LabLocalRow>()
  val submitted = ArrayList<String>()
  val cbs = ArrayList<() -> Unit>()
  override fun submit(action: String, params: Map<String, Any>): String {
    submitted.add(action)
    val id = "20260101T000000Z-%06x".format(submitted.size)
    rows.add(0, LabLocalRow(id, action, "done", "ok", "", mapOf("sdk" to 34, "soc" to "SM8550"), "G0 PASS gate=ok", "G0 PASS gate=ok", 0, emptySet(), false, 12, 1_760_000_000L))
    for (c in ArrayList(cbs)) c()
    return id
  }
  override fun cancel(id: String) {}
  override fun recent(): List<LabLocalRow> = ArrayList(rows)
  override fun listen(cb: () -> Unit): () -> Unit { cbs.add(cb); return { cbs.remove(cb) } }
}

/** 远程测试页的截图和行为检查（Robolectric，离线）。图在 app/build/ui-shots/lab-*.png，看布局用；断言不看像素。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class RemoteLabShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  private val out = File("build/ui-shots")
  private val fake = FakeLabControl()
  private val local = FakeLocal()

  @Before fun setUp() {
    freshCompose()
    resetSingletons()
    AppState.dialog = null
    LabUi.install({ fake }, { local })
    LabUi.suPresent = { true }
    LabUi.hasRunningVm = { false }
    LabUi.sdkInt = 35
    LabFg.keepScreenOn = false
  }

  @After fun tearDown() {
    LabUi.install(null, null)
    LabUi.suPresent = { false }
    LabFg.keepScreenOn = false
  }

  private fun resetSingletons() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java))
      for (f in k.declaredFields)
        if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == k) {
          f.isAccessible = true
          f.set(null, null)
        }
  }

  private fun idle(ms: Long = 1200) {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 6))
    }
  }

  private fun activity(): VmActivity {
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    Setup.welcome = false  // 没有虚拟机时 App 一开就进欢迎流程；这里只看远程测试的页面
    return a
  }

  private fun go(a: VmActivity, vararg r: Route) {
    AppState.reset(*r)
    Setup.welcome = false
    AppState.refresh()
    idle(3000)
  }

  private fun shot(a: VmActivity, name: String) {
    AppState.refresh()
    idle()
    val root: View = a.window.decorView
    val w = 1233
    val h = 2673
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    out.mkdirs()
    FileOutputStream(File(out, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  // ---- 通过无障碍树读页面上的文字、点按钮（Compose 的语义树就是它） ----

  private fun composeRoot(root: View): androidx.compose.ui.node.RootForTest? {
    if (root is androidx.compose.ui.node.RootForTest) return root
    if (root is ViewGroup) for (i in 0 until root.childCount) composeRoot(root.getChildAt(i))?.let { return it }
    return null
  }

  private fun sem(a: VmActivity): List<androidx.compose.ui.semantics.SemanticsNode> =
    composeRoot(a.window.decorView)?.let { it.measureAndLayoutForTest(); it.semanticsOwner.getAllSemanticsNodes(true) } ?: emptyList()

  private fun textOf(n: androidx.compose.ui.semantics.SemanticsNode): String {
    val t = n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString("") { it.text } ?: ""
    val d = n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)?.joinToString("") ?: ""
    return t + d
  }

  private fun scrollDown(a: VmActivity, px: Float = 3000f) {
    for (n in sem(a)) {
      val sb = n.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) ?: continue
      sb.action?.invoke(0f, px)
      idle()
      return
    }
  }

  private fun texts(a: VmActivity): String = sem(a).joinToString("\n") { textOf(it) }

  /** 点一个按钮：找文字以 label 开头的节点，沿着它的父节点找第一个有点击动作的 */
  private fun click(a: VmActivity, label: String): Boolean {
    for (n in sem(a)) {
      if (!textOf(n).startsWith(label)) continue
      var cur: androidx.compose.ui.semantics.SemanticsNode? = n
      while (cur != null) {
        val act = cur.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        if (act != null) {
          act.action?.invoke()
          idle()
          return true
        }
        cur = cur.parent
      }
    }
    return false
  }

  private fun info(phase: SessionInfo.Phase, mod: SessionInfo.Builder.() -> Unit = {}): SessionInfo {
    val b = SessionInfo.Builder()
    b.phase = phase
    b.tokenSet = true; b.keySet = true; b.tokenLast4 = "ab12"; b.kid = "k1"; b.notificationsOk = true; b.engineLinked = true
    b.mod()
    return b.build()
  }

  private fun configured() {
    fake.settings = LabSettings.defaults().withRepo("someone", "vmlab-private")
    fake.push(info(SessionInfo.Phase.OFF))
  }

  private val FLAG = WindowManager.LayoutParams.FLAG_SECURE

  /** （「开发与测试」里的入口放在同一个测试里：Robolectric 里同一个 JVM 的第二个 Activity 偶尔拿不到全局状态的重组，单拎出来会读到旧页面） */
  @Test fun pagesRenderAndStayPrivate() {
    val a = activity()
    fake.info = SessionInfo.off()
    go(a, Route.AppSettings, Route.Developer)
    shot(a, "lab-10-developer-entry")
    val t = texts(a)
    assertTrue("「开发与测试」里有「远程测试」 tree=" + t.replace("\n", "|").take(300) + " top=" + AppState.top, t.contains("远程测试"))
    assertFalse("关着时没有「立即关闭远程测试」", t.contains("立即关闭远程测试"))
    fake.push(info(SessionInfo.Phase.ON) { durationMs = 60_000; remainingMs = 50_000 })
    idle()
    assertTrue("开着时多一行立即关闭", texts(a).contains("立即关闭远程测试"))
    assertTrue(click(a, "立即关闭远程测试"))
    assertTrue(fake.log.contains("stop"))
    fake.log.clear()
    // 未配置
    fake.info = SessionInfo.off()
    go(a, Route.AppSettings, Route.Developer, Route.RemoteLab)
    shot(a, "lab-01-unconfigured")
    // 已配置
    configured()
    go(a, Route.AppSettings, Route.Developer, Route.RemoteLab)
    shot(a, "lab-02-configured")
    assertTrue("远程测试页要带 FLAG_SECURE", a.window.attributes.flags and FLAG != 0)
    // 开启面板：T2、root 只读、内存斜坡默认全关
    assertTrue("点得到「开启远程测试」", click(a, "开启远程测试"))
    shot(a, "lab-03-start-panel")
    assertTrue(texts(a).contains("重型测试"))
    assertTrue(click(a, "开启"))
    assertEquals(listOf("preflight", "start:30:T0,T1:false"), fake.log.filter { it.startsWith("preflight") || it.startsWith("start") })
    // 开着
    fake.push(info(SessionInfo.Phase.ON) {
      tiers = linkedSetOf("T0", "T1"); durationMs = 30 * 60_000L; remainingMs = 28 * 60_000L; handled = 6; currentAction = "bench.m0"
    })
    shot(a, "lab-04-on")
    assertTrue("会话开着页面保持亮屏", LabFg.keepScreenOn)
    // 正在关闭
    fake.push(info(SessionInfo.Phase.ENDING) { durationMs = 30 * 60_000L; remainingMs = 20 * 60_000L })
    shot(a, "lab-05-ending")
    // 令牌失效
    fake.push(info(SessionInfo.Phase.OFF) { endReason = "token_invalid" })
    shot(a, "lab-06-token-invalid")
    assertTrue(texts(a).contains("令牌失效或被撤销"))
    assertFalse("会话关了就不再强制亮屏", LabFg.keepScreenOn)
    // 令牌与密钥页
    go(a, Route.AppSettings, Route.Developer, Route.RemoteLab, Route.RemoteLabSecrets)
    assertTrue(a.window.attributes.flags and FLAG != 0)
    shot(a, "lab-07-secrets")
    assertTrue(click(a, "重新生成密钥") || click(a, "生成密钥"))
    // 重新生成会先确认
    // 弹窗是另一个窗口，不在这棵语义树里：直接走它的确认回调
    val dlg = AppState.dialog
    assertNotNull("重新生成要先确认", dlg)
    assertTrue(dlg!!.danger)
    dlg.onConfirm("")
    idle()
    assertTrue("密钥只显示这一次", texts(a).contains(fake.keyToReturn))
    shot(a, "lab-08-secrets-key-shown")
    assertTrue(click(a, "我已复制，关闭"))
    assertFalse("关闭后组合树里找不到密钥", texts(a).contains(fake.keyToReturn))
    assertFalse(texts(a).contains("CANARY-KEY"))
    shot(a, "lab-09-secrets-key-closed")
    // 离开：标志还原
    go(a, Route.Home)
    assertFalse("离开后不再 FLAG_SECURE", a.window.attributes.flags and FLAG != 0)
  }

  @Test fun secureFlagSurvivesPageToPage() {
    val a = activity()
    configured()
    go(a, Route.AppSettings, Route.Developer, Route.RemoteLab)
    go(a, Route.AppSettings, Route.Developer, Route.RemoteLab, Route.RemoteLabSecrets)
    assertTrue(a.window.attributes.flags and FLAG != 0)
    AppState.back()
    idle()
    assertTrue(a.window.attributes.flags and FLAG != 0)
    go(a, Route.AppSettings, Route.Developer)
    assertFalse(a.window.attributes.flags and FLAG != 0)
  }

  @Test fun noRemoteLabWork_untilConnected() {
    // 新进程里还没有进过页面：控制接口没有被连过
    assertEquals(0, fake.connects)
    assertEquals(SessionInfo.Phase.OFF, fake.state().phase)
    assertFalse(LabFg.keepScreenOn)
  }

  @Test fun localRunPing() {
    val a = activity()
    configured()
    go(a, Route.AppSettings, Route.Developer, Route.RemoteLab)
    scrollDown(a)
    assertTrue(click(a, "ping"))
    assertEquals(listOf("lab.ping"), local.submitted)
    assertNotNull(local.rows.firstOrNull())
    shot(a, "lab-11-local-run")
    assertTrue(texts(a).contains("lab.ping"))
  }
}
