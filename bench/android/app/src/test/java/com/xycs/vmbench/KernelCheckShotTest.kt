package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 内核能力页的截图（app/build/ui-shots，kcheck- 开头） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class KernelCheckShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  private fun shot(root: View, name: String, h: Int = 2673) {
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
    FileOutputStream(File("build/ui-shots/kcheck-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  @Test fun shots() {
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    val root = a.window.decorView
    val c = store.create("主力机")
    val ver = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    fun result(body: String, end: String?) {
      val r = KernelCheck.Report(System.currentTimeMillis(), ver, "安全模式，6 核 4096 MB")
      r.end = end
      VmEngine.kernelCheckLog(c).writeText(r.headLine() + "\n" + body + (if (end != null) r.tailLine() + "\n" else ""))
      AppState.reset(Route.Developer)
      shot(root, "0")  // 真的离开一次，回来才重新读结果
      AppState.reset(Route.Developer, Route.KernelCheck(c.id))
    }
    AppState.reset(Route.Developer, Route.KernelCheck(c.id))
    shot(root, "1-none")
    result("KC begin api=0 rows=4\nKC trace 1\nKC run a.ok\nKC run bpf.callback\nKC miss part bpf.callback api=37-99 errno=22 callbacks are not allowed | bpf 的回调，以后做（要 JIT）；现在让 17 不用它，补丁 0118\n" +
      "KC run fs.pstore\nKC miss off fs.pstore api=29-99 not registered | 留上次崩溃日志的地方：虚拟机里没有存它的硬件，App 自己留着日志\n" +
      "KC run sys.rseq\nKC miss off sys.rseq api=35-99 ENOSYS | bionic 能用就用的加速：安卓的官方内核也没开\n" +
      "KC done api=0 ok=1 fatal=0 part=1 skip=0 stuck=0 crash=0 off=2 ms=1\nvinit: kcheck exit 0\n", KernelCheck.Report.ENDED)
    shot(root, "6-off")
    val some = "KC begin api=0 rows=214\nKC run sys.memfd_ashmem_size\nKC miss fatal sys.memfd_ashmem_size api=36-99 ASHMEM_GET_SIZE errno=25 | libcutils 认不出 memfd，system_server 起不来\n" +
      "KC run sched.uclamp\nKC miss part sched.uclamp api=31-99 sched_setattr uclamp errno=95 | 按任务调频提示\n"
    result(some.replace("214", "2") + "KC done api=0 ok=0 fatal=1 part=1 skip=0 stuck=0 ms=1\nvinit: kcheck exit 0\n", KernelCheck.Report.ENDED)
    shot(root, "2-miss")
    result(some + "KC run bpf.sk_storage\nInternal error: Oops: 96000004\nKernel panic - not syncing: Fatal exception\n", KernelCheck.Report.ENDED)
    shot(root, "3-crash")
    result("KC begin api=0 rows=2\nKC run sys.memfd\nKC miss fatal sys.memfd api=29-99 F_SEAL_FUTURE_WRITE errno=22 | 共享内存\n" +
      "KC run net.bpf4\nKC stuck fatal net.bpf4 api=29-99 hung 3s | netd 挂着程序时 v4 的 TCP、UDP（推断）\nKC done api=0 ok=0 fatal=1 part=0 skip=0 stuck=1 ms=1\nvinit: kcheck exit 0\n", KernelCheck.Report.ENDED)
    shot(root, "5-unsure")
    engine.kernelCheckBusy = true
    engine.jobDone = 60
    engine.jobAll = 214
    shot(root, "4-running")
    engine.kernelCheckBusy = false
  }
}
