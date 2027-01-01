package com.xycs.vmbench

import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import java.util.Locale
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
    why != null -> host.toast(said(why))
    engine.checkBusy || engine.rotation.busy() || ScreenRec.state == VmRecorder.STARTING -> host.toast(Words.get(R.string.phone_busy_later))
    else -> {
      recorder().stop("要转屏")  // 录像的尺寸是开始时定的，转了就变形
      engine.rotation.set(c.id, on) { err ->
        android.os.Handler(android.os.Looper.getMainLooper()).post {
          if (err != null) host.toast(Words.get(R.string.phone_rot_bad))
          AppState.refresh()
        }
      }
      host.toast(Words.get(if (on) R.string.phone_rot_land else R.string.phone_rot_port))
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
    if (msg != null) AppState.host.toast(recordSay(msg))
  }
}

/** 没在录就开始，在录就停 */
fun toggleRecord() {
  val host = AppState.host
  when (ScreenRec.state) {
    VmRecorder.IDLE -> {
      val v = liveView()
      when {
        android.os.Build.VERSION.SDK_INT < 29 -> host.toast(Words.get(R.string.phone_record_old))
        !VmGfx.canRecord() -> host.toast(Words.get(R.string.phone_record_gpu))
        v == null -> host.toast(Words.get(R.string.phone_no_picture))
        engine.smoothBusy || engine.checkBusy || engine.rotation.busy() -> host.toast(Words.get(R.string.phone_busy_later))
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
    VmRecorder.STARTING -> stringResource(R.string.phone_record_start)
    VmRecorder.RECORDING -> stringResource(R.string.phone_record_time, String.format(java.util.Locale.ROOT, "%02d:%02d", sec / 60, sec % 60))
    VmRecorder.STOPPING -> stringResource(R.string.phone_record_save)
    else -> stringResource(R.string.phone_record)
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
    why != null -> host.toast(said(why, R.string.phone_pip_none))
    v == null -> host.toast(Words.get(R.string.phone_no_picture))
    // 等工具面板收完，缩小动画里就不带着它
    else -> v.postDelayed({
      if (!host.enterPip(v.shownWidth(), v.shownHeight())) host.toast(Words.get(R.string.phone_pip_bad))
    }, Motion.SHEET_OUT + 60L)
  }
}
