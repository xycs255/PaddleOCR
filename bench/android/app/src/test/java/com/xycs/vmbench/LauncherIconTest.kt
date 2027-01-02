package com.xycs.vmbench

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 桌面图标跟随主题色：什么时候换、换的先后、乱了能改正，别处打开 App 不受影响 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class LauncherIconTest {
  @get:Rule val close = CloseScreens()
  private val app get() = RuntimeEnvironment.getApplication()
  private val pm get() = app.packageManager
  private lateinit var ctl: ActivityController<VmActivity>

  @Before fun fresh() {
    freshCompose()
    StoreFixture.fresh()
    VmGfx.setForTest(0, "")
    ctl = Robolectric.buildActivity(VmActivity::class.java).setup()
  }

  @After fun done() {
    vm(false)
    engine.downloading = false
    AccentState.load(ACCENT_BLUE)
    VmGfx.setForTest(null, null)
  }

  private fun vm(on: Boolean) = VmEngine::class.java.getDeclaredField("vm").run {
    isAccessible = true
    set(engine, if (!on) null else object : Process() {
      override fun getOutputStream() = null
      override fun getInputStream() = null
      override fun getErrorStream() = null
      override fun waitFor() = 0
      override fun exitValue() = 0
      override fun destroy() {}
    })
  }

  /** 桌面看到的入口 */
  private fun entries() = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName), 0)
  private fun shown() = entries().map { it.activityInfo.name.substringAfterLast('.') }
  private fun force(entry: String, on: Boolean) = pm.setComponentEnabledSetting(
    ComponentName(app, app.packageName + "." + entry), if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP,
  )

  private fun leave() {
    ctl.pause().stop()
    pass(LauncherIcon.WAIT + 100)
  }

  private fun enter() {
    ctl.restart().start().resume()
    pass(100)
  }

  /** 清单：四个入口各是各的颜色、都打开 VmActivity，默认只有蓝的；VmActivity 自己不在桌面上，一直能打开 */
  @Test fun manifestHasOneEntryPerAccent() {
    assertEquals(listOf("IconBlue"), shown())
    val all = pm.getPackageInfo(app.packageName, PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS).activities!!.filter { it.targetActivity != null }
    assertEquals(ACCENTS.map { "com.xycs.vmbench." + it.entry }.toSet(), all.map { it.name }.toSet())
    for ((i, a) in ACCENTS.withIndex()) {
      val e = all.single { it.name.endsWith("." + a.entry) }
      assertEquals("com.xycs.vmbench.VmActivity", e.targetActivity)
      assertTrue(e.name, e.exported)
      assertEquals(e.name, i == ACCENT_BLUE, e.enabled)
      assertEquals(app.resources.getResourceEntryName(a.mark).removePrefix("ic_mark_"), app.resources.getResourceEntryName(e.icon).removePrefix("ic_launcher_"))
      assertEquals(e.name, "灵卓", e.loadLabel(pm).toString())
    }
    val main = pm.getActivityInfo(ComponentName(app, VmActivity::class.java), 0)
    assertTrue(main.enabled && main.exported)
  }

  /** 名字记在用户手机的系统里：改了名，选过颜色的人桌面上就没有图标了 */
  @Test fun entryNamesNeverChange() = assertEquals(listOf("IconPurple", "IconBlue", "IconTeal", "IconRose"), ACCENTS.map { it.entry })

  @Test fun changesAfterLeavingAndBackAgain() {
    AccentState.set(3)
    pass(5000)
    assertEquals("在前台不换", listOf("IconBlue"), shown())
    leave()
    assertEquals(listOf("IconRose"), shown())
    enter()
    AccentState.set(2)
    leave()
    assertEquals("第二次也换", listOf("IconTeal"), shown())
    enter()
    AccentState.set(ACCENT_BLUE)
    leave()
    assertEquals(listOf("IconBlue"), shown())
  }

  /** 走开马上回来（旋转、选文件）不换 */
  @Test fun aQuickTripDoesNotChangeIt() {
    AccentState.set(0)
    ctl.pause().stop()
    pass(LauncherIcon.WAIT / 2)
    enter()
    pass(LauncherIcon.WAIT * 2)
    assertEquals(listOf("IconBlue"), shown())
  }

  @Test fun turnedOffMeansBlue() {
    AccentState.set(3)
    leave()
    assertEquals(listOf("IconRose"), shown())
    enter()
    store.prefs().edit().putBoolean(LauncherIcon.PREF, false).commit()
    leave()
    assertEquals(listOf("IconBlue"), shown())
  }

  /** 安卓 9 及以前换一次桌面上就少一个图标，要自己打开才跟 */
  @Test fun oldAndroidDoesNotFollowUnlessAsked() {
    val p = store.prefs()
    assertEquals(listOf(false, false, true, true), listOf(24, 28, 29, 35).map { LauncherIcon.follows(p, it) })
    p.edit().putBoolean(LauncherIcon.PREF, true).commit()
    assertTrue(LauncherIcon.follows(p, 24))
  }

  /** 虚拟机开着、在下载时不换；在后台做完了，不用再打开 App 就换 */
  @Test fun waitsForTheVmAndDownloads() {
    AccentState.set(0)
    vm(true)
    leave()
    assertEquals("虚拟机开着", listOf("IconBlue"), shown())
    engine.downloading = true
    vm(false)
    engine.changed()
    pass(LauncherIcon.WAIT + 500)
    assertEquals("在下载", listOf("IconBlue"), shown())
    engine.downloading = false
    engine.changed()
    pass(LauncherIcon.WAIT + 500)
    assertEquals(listOf("IconPurple"), shown())
  }

  /** 两个开着（换到一半被杀）、一个不该开的开着（数据清了、换手机）、一个都没开：离开一次就对了 */
  @Test fun aWrongStateIsPutRight() {
    AccentState.set(2)
    force("IconTeal", true)
    assertEquals(2, shown().size)
    leave()
    assertEquals(listOf("IconTeal"), shown())
    enter()
    store.prefs().edit().clear().commit()
    leave()
    assertEquals("数据没了回到蓝的", listOf("IconBlue"), shown())
    enter()
    force("IconBlue", false)
    assertTrue(shown().isEmpty())
    leave()
    assertEquals(listOf("IconBlue"), shown())
  }

  /** 每一步停下来都至少有一个开着；新的没开成，旧的不关 */
  @Test fun atLeastOneIsAlwaysOn() {
    for (from in ACCENTS.indices) for (want in ACCENTS.indices) for (stop in 0..4) {
      val on = BooleanArray(ACCENTS.size) { it == from }
      var left = stop
      fun run() = LauncherIcon.match(want, { on[it] }) { i, v ->
        if (left-- == 0) throw IllegalStateException("被杀")
        on[i] = v
        assertTrue("$from → $want：${on.toList()}", on.any { it })
      }
      runCatching { run() }
      assertTrue(on.any { it })
      left = 99
      run()
      assertEquals(listOf(want), on.indices.filter { on[it] })
    }
    val on = BooleanArray(ACCENTS.size) { it == ACCENT_BLUE }
    LauncherIcon.match(3, { on[it] }) { i, v -> if (i != 3) on[i] = v }  // 系统没理开新的那一下
    assertEquals(listOf(ACCENT_BLUE), on.indices.filter { on[it] })
  }

  /** 换了颜色以后：通知、系统的「打开」都进得来，旧版留在桌面上的图标（指着 VmActivity）也点得开 */
  @Test fun everyWayInStillWorks() {
    AccentState.set(3)
    leave()
    assertEquals("com.xycs.vmbench.IconRose", pm.getLaunchIntentForPackage(app.packageName)!!.component!!.className)
    val old = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName(app, VmActivity::class.java))
    val n = shadowOf(VmService.running(app).contentIntent).savedIntent
    val lab = com.xycs.vmbench.labapp.proc.LabNotifier::class.java.getDeclaredMethod("openApp").run {
      isAccessible = true
      shadowOf(invoke(com.xycs.vmbench.labapp.proc.LabNotifier(app)) as android.app.PendingIntent).savedIntent
    }
    for (i in listOf(old, n, lab)) {
      assertEquals("com.xycs.vmbench.VmActivity", i.component!!.className)
      assertTrue(i.toString(), pm.getActivityInfo(i.component!!, 0).enabled)
    }
    // 别的代码不许去开桌面入口
    val src = java.io.File("src/main/java").walk().filter { it.extension in listOf("kt", "java") }.filter { "getPackageManager().getLaunchIntentForPackage(app" in it.readText() }.toList()
    assertFalse("$src", src.isNotEmpty())
  }

  /** 设置、关于、欢迎页换了颜色是什么样：app/build/ui-shots/icon-page-*.png */
  @Test fun pagesFollowTheAccent() {
    val colors = HashSet<Int>()
    for ((i, r) in listOf(0 to Route.AppSettings, 3 to Route.About, 2 to Route.About, 0 to Route.Welcome)) {
      AccentState.set(i)
      AppState.reset(r)
      pass(600)
      val v = ctl.get().window.decorView
      val (w, h) = 780 to 1688
      v.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY))
      v.layout(0, 0, w, h)
      pass(600)
      val b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
      v.draw(android.graphics.Canvas(b))
      java.io.File("build/ui-shots/icon-page-${r.javaClass.simpleName}-$i.png").run {
        parentFile!!.mkdirs()
        outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
      }
      val art = ctl.get().getDrawable(ACCENTS[i].mark)!!.let { d ->  // 重叠处正中间的颜色，页面上找得到
        val s = android.graphics.Bitmap.createBitmap(144, 144, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, 144, 144)
        d.draw(android.graphics.Canvas(s))
        s.getPixel(72, 84)
      }
      colors += art
      if (r != Route.AppSettings) assertTrue("$r 上没有这个颜色的图标", (0 until w).any { x -> (0 until h).any { y -> near(b.getPixel(x, y), art) } })
    }
    assertEquals(3, colors.size)
  }

  private fun near(a: Int, b: Int) = listOf(16, 8, 0).all { kotlin.math.abs((a shr it and 255) - (b shr it and 255)) <= 3 }
}
