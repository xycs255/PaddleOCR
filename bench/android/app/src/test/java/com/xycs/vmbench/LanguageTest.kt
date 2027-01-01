package com.xycs.vmbench

import android.app.LocaleManager
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
import java.time.Duration

/** 设置里的语言：马上换，引擎和页面栈都不动；安卓 13 起交给系统，以下自己换。虚拟机的语言跟手机走，不跟 App 里选的走 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class LanguageTest {
  @get:org.junit.Rule val close = CloseScreens()
  private lateinit var ctl: org.robolectric.android.controller.ActivityController<VmActivity>
  private val app get() = RuntimeEnvironment.getApplication()

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
    AppState.reset(Route.AppSettings, Route.Language)
  }

  @After fun back() {
    store.prefs().edit().remove(Words.PREF).commit()
  }

  private fun idle() = repeat(4) {
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  private fun nodes(): List<SemanticsNode> {
    idle()
    val root = ctl.get().window.decorView
    root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1688, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 780, 1688)
    val out = ArrayList<SemanticsNode>()
    fun walk(n: SemanticsNode) {
      out += n
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(root)
    return out
  }

  private fun text(n: SemanticsNode) = n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }?.joinToString("") { it.text } ?: ""
  private fun page() = nodes().map(::text).filter { it.isNotEmpty() }

  private fun tap(s: String) {
    var n: SemanticsNode? = nodes().first { text(it) == s }
    while (!n!!.config.contains(SemanticsActions.OnClick)) n = n.parent
    n.config[SemanticsActions.OnClick].action!!()
    idle()
  }

  @Test fun theSystemKeepsIt() {
    assertEquals(listOf("语言", "跟随系统", "当前为简体中文", "简体中文", "English", "英语", "不影响虚拟机内的系统语言"), page().filter { it != "设置" }.take(7))
    tap("English")
    val m = app.getSystemService(LocaleManager::class.java)
    assertEquals("en", m.applicationLocales.toLanguageTags())
    assertEquals(Words.EN, Words.chosen(app))
    assertTrue("不另外存一份", !store.prefs().contains(Words.PREF))
    tap("跟随系统")
    assertTrue(m.applicationLocales.isEmpty)
  }

  @Test @Config(sdk = [29]) fun weKeepItOnOldPhones() {
    val e = engine
    assertEquals("灵卓", Words.get(R.string.base_app_name))
    assertEquals("zh", Words.phone(app).language)
    tap("English")
    idle()
    assertEquals(Words.EN, store.prefs().getString(Words.PREF, ""))
    ctl = ctl.recreate()
    assertSame("引擎不动", e, engine)
    assertEquals("还在这一页", Route.Language, AppState.top)
    val t = page()
    assertTrue(t.toString(), t.containsAll(listOf("Language", "System default", "Currently Simplified Chinese", "Simplified Chinese")))
    assertEquals("Numen", Words.get(R.string.base_app_name))
    assertEquals("Using location", Words.get(R.string.phone_using, Words.get(R.string.phone_use_loc)))
    assertEquals("虚拟机的语言照手机", "zh", Words.phone(app).language)
    tap("简体中文")
    ctl = ctl.recreate()
    assertEquals("灵卓", Words.get(R.string.base_app_name))
    assertTrue(page().contains("语言"))
  }
}
