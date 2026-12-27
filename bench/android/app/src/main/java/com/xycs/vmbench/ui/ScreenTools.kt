package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

// 画面页的三件事：跟着虚拟机转屏、录屏、画中画小窗。界面只管发起和显示，真正做事的是 GuestRotation、VmRecorder 和 Host。

// ---------------- 横竖屏 ----------------

/** 虚拟机转成横屏 / 转回竖屏；手机这边等虚拟机转好了再转（见 [RotationFollower]） */
fun rotateVm(c: VmConfig, on: Boolean) {
  val host = AppState.host
  if (!VmGfx.canRotate()) {
    // 渲染器是老的，不会把画面转正：和以前一样只转手机，虚拟机还是竖屏、两边黑
    host.setLandscape(on)
    return
  }
  val why = engine.guestBusy()
  when {
    why != null -> host.toast(why)
    engine.checkBusy -> host.toast("正在自检，等它做完再转")
    engine.rotation.busy() -> host.toast("上一次转屏还没做完")
    ScreenRec.state == VmRecorder.STARTING -> host.toast("录屏正在开始，稍后再转")
    else -> {
      recorder().stop("要转屏")  // 录像的尺寸是开始时定的，转了就变形
      engine.rotation.set(c.id, on) { err ->
        android.os.Handler(android.os.Looper.getMainLooper()).post {
          if (err != null) host.toast((if (on) "没转成横屏：" else "没转回竖屏：") + err)
          AppState.refresh()
        }
      }
      host.toast(if (on) "正在让虚拟机转成横屏…" else "正在让虚拟机转回竖屏…")
    }
  }
}

/** 虚拟机转好了，手机和画面跟着转。读 tick 的只有这个叶子 */
@Composable
internal fun RotationFollower(view: () -> VmScreen?) {
  AppState.tick
  val land = engine.rotation.landscape()
  var turned by remember { mutableStateOf(false) }
  LaunchedEffect(land) {
    view()?.setLandscape(land)
    if (land) {
      turned = true
      AppState.host.setLandscape(true)
    } else if (turned) {
      AppState.host.setLandscape(false)
    }
  }
}

// ---------------- 录屏 ----------------

/** 录屏的状态给界面用（VmRecorder 的回调里改） */
object ScreenRec {
  var state by mutableIntStateOf(VmRecorder.IDLE)
    internal set
}

fun recorder(): VmRecorder = VmRecorder.get(store.ctx).also {
  it.setListener { st, msg ->
    ScreenRec.state = st
    if (msg != null) AppState.host.toast(msg)
  }
}

/** 没在录就开始，在录就停 */
fun toggleRecord() {
  val host = AppState.host
  when (ScreenRec.state) {
    VmRecorder.IDLE -> {
      val v = liveView()
      when {
        android.os.Build.VERSION.SDK_INT < 29 -> host.toast("安卓 10 以下录不了：没有往相册存的权限")
        !VmGfx.canRecord() -> host.toast("这个安装包里的图形渲染器太旧，不支持录屏")
        v == null -> host.toast("现在没有画面，录不了")
        engine.smoothBusy -> host.toast("正在测流畅度，等它结束")
        engine.checkBusy -> host.toast("正在自检，等它做完再录")
        engine.rotation.busy() -> host.toast("正在转屏，等转好再录")
        else -> recorder().start(v.shownWidth(), v.shownHeight())
      }
    }
    VmRecorder.RECORDING -> recorder().stop("")
  }
}

/** 录屏那一格写什么：录着的时候每秒走一次 */
@Composable
internal fun recordLabel(): String {
  val st = ScreenRec.state
  var sec by remember { mutableLongStateOf(recorder().seconds()) }
  LaunchedEffect(st) {
    while (st == VmRecorder.RECORDING) {
      sec = recorder().seconds()
      delay(500)
    }
  }
  return when (st) {
    VmRecorder.STARTING -> "正在开始"
    VmRecorder.RECORDING -> "停止 " + String.format(java.util.Locale.ROOT, "%02d:%02d", sec / 60, sec % 60)
    VmRecorder.STOPPING -> "正在保存"
    else -> "录屏"
  }
}

// ---------------- 小窗（画中画） ----------------

/** 从小窗说明页点的「进入小窗」：先到画面页，等画面出来再缩小 */
var pipPending = false

fun enterPipNow() {
  val host = AppState.host
  val why = host.pipBlocked()
  val v = liveView()
  when {
    why != null -> host.toast(why)
    v == null -> host.toast("现在没有画面，开不了小窗")
    // 等工具面板收完，缩小动画里就不带着它
    else -> v.postDelayed({
      if (!host.enterPip(v.shownWidth(), v.shownHeight())) host.toast("小窗没开成：到手机的应用设置里看看，给这个 App 打开「画中画」")
    }, Motion.SHEET_OUT + 60L)
  }
}
