package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** GPU 直通：这台的设置里选图形、测试页、「测试」页的截图（app/build/ui-shots，gpu- 开头）；打开时要先确认 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class GpuShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  @org.junit.After fun done() = VmGfx.setForTest(null, null)

  private fun shot(root: View, name: String, h: Int = 4200) {
    AppState.refresh()
    for (i in 0 until 8) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Thread.sleep(30)  // 结果在后台线程里读
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    root.measure(View.MeasureSpec.makeMeasureSpec(1233, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, 1233, h)
    val bmp = Bitmap.createBitmap(1233, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots/gpu-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** 界面上的字。顺着语义树走，不能按编号去找节点：编号整个进程一直往上加，前面跑过别的界面测试时早就过了几千 */
  private fun texts(root: View): String {
    val b = StringBuilder()
    fun walk(n: SemanticsNode) {
      for (s in texts(n)) b.append(s).append('\n')
      n.children.forEach(::walk)
    }
    fun find(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (k in 0 until v.childCount) find(v.getChildAt(k))
    }
    find(root)
    return b.toString()
  }

  private fun texts(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
    n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

  private class FakeVm : Process() {
    override fun getOutputStream() = java.io.ByteArrayOutputStream()
    override fun getInputStream() = java.io.ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
    override fun waitFor() = 0
    override fun exitValue() = throw IllegalThreadStateException()
    override fun destroy() {}
  }

  private fun vm(p: Process?) = VmEngine::class.java.getDeclaredField("vm").apply { isAccessible = true }.set(engine, p)

  /** 点有这几个字的那一块：从里往外找第一层能点的 */
  private fun tapText(root: View, s: String) {
    fun find(n: SemanticsNode): SemanticsNode? {
      n.children.firstNotNullOfOrNull(::find)?.let { return it }
      return if (texts(n).any { it.contains(s) }) generateSequence(n) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) } else null
    }
    fun views(v: View): Boolean {
      if (v is androidx.compose.ui.node.RootForTest) find(v.semanticsOwner.unmergedRootSemanticsNode)?.let {
        it.config[SemanticsActions.OnClick].action!!()
        return true
      }
      return v is android.view.ViewGroup && (0 until v.childCount).any { views(v.getChildAt(it)) }
    }
    assertTrue("点不到「$s」", views(root))
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  }

  @Test fun shots() {
    val lib = File(RuntimeEnvironment.getApplication().cacheDir, "gpushot").apply { mkdirs() }
    for (n in listOf(GpuPass.DRIVER, GpuPass.HELLO)) File(lib, n).writeText("x")
    RuntimeEnvironment.getApplication().applicationInfo.nativeLibraryDir = lib.path
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val root = a.window.decorView
    val c = store.create("主力机")
    val e = engine
    e.setRunMode(0)
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(root, "1-off")
    assertFalse(c.gpuPass())

    // 打开：安全模式下要一起换成快速模式，确认框里写明；点了才改
    gpuPassOn(c)
    val d = AppState.dialog!!
    assertTrue(d.message!!, d.message!!.contains("可直接访问本机 GPU") && d.message!!.contains("对所有虚拟机生效"))
    assertEquals("启用并切换", d.confirm)
    assertFalse(c.gpuPass())
    shot(root, "2-confirm", 2673)
    d.onConfirm("")
    AppState.dialog = null
    assertTrue(c.gpuPass())
    assertEquals(1, e.runMode())
    shot(root, "3-on")
    AppState.reset(Route.Detail(c.id), Route.VmAdvanced(c.id))
    shot(root, "3b-more")
    assertTrue(texts(root), texts(root).contains("使用 Vulkan 绘制界面") && texts(root).contains("自动分块渲染"))

    // 上次没成：原因和「再试一次」
    store.prefs().edit().putString("gpuFail." + c.id, CohostGuard.Note(System.currentTimeMillis(), c.id, GpuGuard.reason("vmbuf", "errno=5")).toText()).commit()
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(root, "5-failed")
    val t = texts(root)
    assertTrue(t, t.contains("GPU 直通启动失败") && t.contains("重试"))
    e.gpuTryAgain(c)
    e.setRunMode(0)
    shot(root, "6-safe-mode")
    assertTrue(texts(root), texts(root).contains("GPU 直通需要快速模式"))
    e.setRunMode(1)
    // 启动参数写死了安全模式：不给「一起换」，说去哪改
    store.prefs().edit().putString("extraArgs", "cohost=off").commit()
    e.setGpuMode(c, GpuPass.STD)
    gpuPassOn(c)
    assertTrue(AppState.dialog!!.message!!, AppState.dialog!!.message!!.contains("启动参数"))
    assertFalse(c.gpuPass())
    AppState.dialog = null
    store.prefs().edit().remove("extraArgs").commit()

    // 测试页
    AppState.reset(Route.Developer, Route.GpuCheck(c.id))
    shot(root, "7-check")
    val r = GpuCheck.Report(System.currentTimeMillis(), a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "", "6 核 4096 MB")
    r.end = CohostCheck.Report.DONE
    r.cur = 1
    val phone = GpuCheck.Judge(GpuCheck.PHONE)
    for (l in listOf("GPU load PASS lib=libvulkan_vm.so", "GPU device PASS name=Turnip_Adreno_(TM)_830", "GPU triangle PASS crc=9a01", "GPU done pass=3 fail=0 skip=0")) phone.line(l)
    r.parts[0] = phone.result(CohostCheck.ENDED, 0, 2100)
    val vm = GpuCheck.Judge(GpuCheck.VM)
    for (l in listOf("cohost: policy all, x", "G2 begin PASS v=1", "G2 done pass=1 fail=0 skip=0", "GPU load PASS", "GPU cb.import FAIL vk=-1000072003", "GPU done pass=1 fail=1 skip=0", "vinit: kgslpt: opens=3", "vinit: gpu-selftest 完，关机")) vm.line(l)
    r.parts[1] = vm.result(CohostCheck.ENDED, 0, 9400)
    r.save(File(c.logs(), GpuCheck.FILE))
    AppState.reset(Route.Developer)
    shot(root, "0")  // 真的离开一次，回来才重新读结果
    AppState.reset(Route.Developer, Route.GpuCheck(c.id))
    shot(root, "8-result")
    assertTrue(texts(root), texts(root).contains("先别打开「${GpuPass.TITLE}」；点「复制」把结果发给开发者"))
    // 字形图三分钟：自己一张卡、自己的结果
    val g = GpuCheck.Report(System.currentTimeMillis(), r.app, r.vm, true)
    g.end = CohostCheck.Report.DONE
    g.cur = 1
    for (i in 0..1) {
      val j = GpuCheck.Judge(i, true)
      val tex = if (i == 0) "GPU tiles.texels PASS info=clean ok=4/4 ms=52000 beside=4000 junk=clean" else "GPU tiles.texels SKIP info=corrupt ok=3/4 ms=52000 junk=clean again=corrupt where=layer bad=layer fix=noubwc"
      for (l in listOf("cohost: policy all, x", "G2 begin PASS v=1", "G2 done pass=1 fail=0 skip=0", "GPU load PASS", tex, "GPU done pass=2 fail=0 skip=0", "vinit: gpu-selftest 完，关机")) j.line(l)
      g.parts[i] = j.result(CohostCheck.ENDED, 0, 61_000)
    }
    g.save(File(c.logs(), GpuCheck.GLYPH_FILE))
    AppState.reset(Route.Developer)
    shot(root, "0")
    AppState.reset(Route.Developer, Route.GpuCheck(c.id))
    shot(root, "8b-glyph")
    assertTrue("结论和那一步都要说", texts(root).split("画坏了：离屏层（分块）").size >= 3)
    assertTrue(texts(root), texts(root).contains("约 3 分钟") && texts(root).split("分块渲染\n").size >= 3 && texts(root).contains("虚拟机里画坏了：离屏层（分块），换成 noubwc 重跑没坏"))
    // v176 起的结果：改好了，下一步怎么试也写着
    for (i in 0..1) {
      val j = GpuCheck.Judge(i, true)
      for (l in listOf("cohost: policy all, x", "G2 begin PASS v=1", "G2 done pass=1 fail=0 skip=0", "GPU load PASS", "GPU tiles.plant PASS info=proven raw=300/300 fix=0/310",
        "GPU tiles.texels PASS info=clean ok=3/3 ms=83000 busy=9000 cause=cntl4 fix=cntl4 proof=planted other=none", "GPU done pass=2 fail=0 skip=0", "vinit: gpu-selftest 完，关机")) j.line(l)
      g.parts[i] = j.result(CohostCheck.ENDED, 0, 61_000)
    }
    g.save(File(c.logs(), GpuCheck.GLYPH_FILE))
    AppState.reset(Route.Developer)
    shot(root, "0")
    AppState.reset(Route.Developer, Route.GpuCheck(c.id))
    shot(root, "8c-glyph-ok")
    assertTrue(texts(root), texts(root).contains("改好了。手机上和虚拟机里都先故意留下了会画坏的值") && texts(root).contains("分块画」留在「自动」"))
    // 分块快不快：只有手机上那一步
    val s = GpuCheck.Report(System.currentTimeMillis(), r.app, "没开虚拟机", GpuCheck.SPEED)
    s.end = CohostCheck.Report.DONE
    val sj = GpuCheck.Judge(GpuCheck.PHONE, GpuCheck.SPEED)
    for (l in listOf("GPU speed.list.busy PASS say=fast gain=31 noise=4 gm=4.12/4.60 sys=5.99/6.40 frames=900/700 over=0/0 rounds=6", "GPU speed.shade.busy PASS say=same gain=1 noise=2 gm=7.00/7.20 sys=7.07/7.30 frames=500/500 over=0/0 rounds=6",
      "GPU speed.blur.busy PASS say=slow gain=-12 noise=3 gm=2.24/2.40 sys=2.00/2.10 frames=990/990 over=0/0 rounds=6",
      "GPU speed PASS info=ok list=fast:31 shade=same blur=slow:12 size=1440x3168 target=linear bins=3x5 pass=54/0 rounds=6 ms=61000", "GPU done pass=4 fail=0 skip=0")) sj.line(l)
    s.parts[0] = sj.result(CohostCheck.ENDED, 0, 62_000)
    s.save(File(c.logs(), GpuSpeed.FILE))
    File(c.logs(), GpuCheck.FILE).renameTo(File(c.logs(), "keep1"))
    File(c.logs(), GpuCheck.GLYPH_FILE).renameTo(File(c.logs(), "keep2"))
    AppState.reset(Route.Developer)
    shot(root, "0")
    AppState.reset(Route.Developer, Route.GpuCheck(c.id))
    shot(root, "8d-speed")
    assertTrue(texts(root), texts(root).contains("约 1 分钟") && texts(root).split("分块渲染速度\n").size >= 3 && texts(root).contains("分块画：列表快 31%，半透明叠层差不多，模糊慢 12%") && texts(root).contains("不看画得对不对"))
    File(c.logs(), "keep1").renameTo(File(c.logs(), GpuCheck.FILE))
    File(c.logs(), "keep2").renameTo(File(c.logs(), GpuCheck.GLYPH_FILE))
    // 测过没过：打开前的确认里先说；旧版本 App 测的、取消的不说
    val rep = VmEngine.gpuCheckReport(c)
    gpuPassOn(c, rep)
    assertTrue(AppState.dialog!!.message!!, AppState.dialog!!.message!!.startsWith("今天 ") && AppState.dialog!!.message!!.contains("的测试未通过"))
    rep.old = true
    gpuPassOn(c, rep)
    assertFalse(AppState.dialog!!.message!!, AppState.dialog!!.message!!.contains("的测试未通过"))
    AppState.dialog = null
    e.setGpuMode(c, GpuPass.STD)
    AppState.reset(Route.Detail(c.id), Route.VmSettings(c.id))
    shot(root, "11-tested-bad")
    // 真的点那张卡：结果要自己读出来
    tapText(root, "GPU 直通")
    assertTrue(AppState.dialog!!.message!!, AppState.dialog!!.message!!.contains("的测试未通过"))
    AppState.dialog = null

    // 兼容图形开着时打开：说清楚普通重启不行；上次的疑问，一点换回
    e.setGpuMode(c, GpuPass.TURNIP)
    VmGfx.setForTest(0, "")
    e.current = c
    vm(FakeVm())
    shot(root, "12-needs-reopen")
    assertTrue(texts(root), texts(root).contains("重启灵卓后启用 GPU 直通") && texts(root).contains("重启"))
    restartVm(c)
    assertEquals("关机并重开", AppState.dialog!!.confirm)
    e.importingSys = true
    restartVm(c)
    assertTrue(AppState.dialog!!.confirm == "重启" && AppState.dialog!!.message!!.contains("正在导入系统"))
    e.importingSys = false
    AppState.dialog = null
    vm(null)
    e.current = null
    VmGfx.setForTest(0, null)
    restartVm(c)
    assertTrue(AppState.dialog!!.confirm == "重启" && AppState.dialog!!.message == "未保存的内容将丢失")
    AppState.dialog = null
    store.prefs().edit().putString("gpuSoft." + c.id, CohostGuard.Note(System.currentTimeMillis(), c.id, GpuGuard.hungText(125_000, "启动动画")).toText()).commit()
    AppState.reset(Route.Detail(c.id))
    shot(root, "13-soft")
    assertTrue(texts(root), texts(root).contains("上次使用 GPU 直通时未正常结束"))
    tapText(root, "改用兼容图形")
    assertFalse(c.gpuPass() || e.gpuSoft(c) != null)
    AppState.reset(Route.Developer, Route.GpuCheck(c.id))
    e.gpuCheckBusy = true
    e.gpuCheckPart = 1
    e.gpuCheckSeq = 2
    shot(root, "9-running", 2673)
    e.gpuCheckBusy = false
    AppState.reset(Route.AppSettings, Route.Developer, Route.DevGroup(DevPart.Test))
    shot(root, "10-developer", 3600)
    val dev = texts(root)
    assertTrue(dev, dev.contains("GPU 测试") && !dev.contains("GPU 转发自检"))
  }
}
