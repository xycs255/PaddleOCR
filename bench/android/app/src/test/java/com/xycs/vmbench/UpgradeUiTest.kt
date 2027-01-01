package com.xycs.vmbench

import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
import java.time.Duration

/** 从旧版更新上来：旧的 config.json、快照、下到一半的系统、没建完的那台、改过的开关，新界面里都还在 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w360dp-h780dp-xhdpi")
class UpgradeUiTest {
  @get:Rule val close = CloseScreens()
  private lateinit var a: VmActivity
  private val app get() = RuntimeEnvironment.getApplication()
  private val root: View get() = a.window.decorView

  @Before fun setUp() {
    freshCompose()
    StoreFixture.fresh()
    AppState.dialog = null
    AppState.sheet = null
    Setup.vmId = null
    Setup.createError = null
  }

  private fun settle() = repeat(3) {
    for (h in listOf(8990, 9000)) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
      root.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
      root.layout(0, 0, 720, h)
    }
  }

  private fun text(): String {
    val out = ArrayList<String>()
    fun walk(n: SemanticsNode) {
      n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.rootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(root)
    return out.joinToString("\n")
  }

  private fun page(r: Route, vararg s: String) {
    AppState.reset(r)
    settle()
    for (i in 0 until 200) if (!s.all { it in text() }) { Thread.sleep(10); settle() }
    text().let { t -> s.forEach { assertTrue("$r 里没有「$it」：\n$t", it in t) } }
  }

  @Test fun everythingFromTheOldVersionIsStillThere() {
    // 旧版写的那几份文件：没有 v167、v168 才有的字段
    val dir = File(StoreFixture.reopen().root, "vm1")
    StoreFixture.put(
      File(dir, "config.json"),
      *JSONObject().put("v", 1).put("name", "旧主力机").put("system", "stock").put("cpus", 6).put("memMb", 3072).put("res", 2).put("dpi", 320)
        .put("root", VmConfig.ROOT_NONE).put("net", true).put("clipSync", true).put("location", DevHub.FUZZY).put("created", 1_700_000_000_000L).toString().toByteArray(),
    )
    StoreFixture.img(File(dir, "userdata.img"), 1, false)
    val snap = File(dir, "snaps/s1")
    snap.mkdirs()
    StoreFixture.img(File(snap, "userdata.img"), 2, false)
    StoreFixture.put(
      File(snap, "meta.json"),
      *JSONObject().put("v", 1).put("name", "刷机前留的").put("created", 1_700_000_000_000L).put("system", "stock").put("systemTitle", "Android 14 原版")
        .put("info", "").put("root", VmConfig.ROOT_NONE).put("len", StoreFixture.LEN).put("crcData", -1).put("crcBoot", -1).put("fs", 1).toString().toByteArray(),
    )
    val x = GsiCatalog.get(app).entries.first()
    val half = File(app.filesDir, "gsi-download")
    StoreFixture.put(File(half, "archive"), *ByteArray(4096))
    StoreFixture.put(File(half, "JOB"), *JSONObject().put("id", x.id).put("sha256", x.sha256).toString().toByteArray())
    app.getSharedPreferences(VmStore.PREFS, 0).edit()
      .putString("setupPlan", JSONObject().put("name", "没建完的").put("system", "stock").put("cpus", 2).put("memMb", 2048).put("res", 1).toString())
      .putInt("accent", 1).putInt(SlideWatch.WAIT_PREF, 0).putBoolean(GuestRefresh.ADOPT_PREF, false).commit()
    StoreFixture.reopen()

    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val c = VmStore.get(app).list().single()
    page(Route.Home, "旧主力机")
    page(Route.Detail(c.id), "旧主力机", "快照", "位置 大致")
    page(Route.VmSettings(c.id), "本机 ", "6 核", "3 GB", "Wi-Fi")
    page(Route.VmWifi(c.id), "名称", "按流量计费")
    page(Route.VmAdvanced(c.id), "SELinux", "运行模式")
    assertEquals(listOf(6, 3072, 2, 320), listOf(c.cpus, c.memMb, c.res, c.dpi))
    assertTrue(c.clipSync && c.location == DevHub.FUZZY && !c.hasRoot())
    page(Route.Snapshots(c.id), "刷机前留的")
    // 下到一半的停着，要自己点继续，不偷偷用流量
    page(Route.Library, sysName(x.title()), "已暂停 · 4 KB")
    assertTrue(half.isDirectory && File(half, "archive").length() == 4096L)
    // 没建完的那台：接着做，草稿就是当时选的
    assertEquals("没建完的", Setup.pendingName)
    Setup.resume()
    assertEquals(listOf("没建完的", 2, 2048, 1, 0), AppState.draft.run { listOf(name, cpus, memMb, res, refresh) })
    Setup.clearPending()
    // 改过的开关，「改动过的」里看得到
    page(Route.Developer, "改动过的", "滑动时推后诊断", GuestRefresh.ADOPT_TITLE)
    // 主题色的旧写法也认
    assertEquals(2, AccentState.saved(VmStore.get(app).prefs()))
  }
}
