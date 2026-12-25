package com.xycs.vmbench

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

// 远程测试的页面开着时，或者开着的那台选了「防截屏和录屏」：窗口打上 FLAG_SECURE（截图、录屏、最近任务的缩略图都是黑的），离开页面就还原。
// 几处会同时要、前后交替进出，所以按次数记：最后一个离开才清掉标志。
// 工具里自己的截图、录屏直接读虚拟机的画面，不走手机的截屏，所以照常能用。

internal fun Context.findActivity(): Activity? {
  var c: Context? = this
  while (c is ContextWrapper) {
    if (c is Activity) return c
    c = c.baseContext
  }
  return null
}

private object SecureRefs {
  private val counts = HashMap<Activity, Int>()

  fun add(a: Activity) {
    val n = (counts[a] ?: 0) + 1
    counts[a] = n
    if (n == 1) a.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
  }

  fun remove(a: Activity) {
    val n = (counts[a] ?: 0) - 1
    if (n <= 0) {
      counts.remove(a)
      a.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    } else counts[a] = n
  }
}

@Composable
fun SecureWindow() {
  val act = LocalContext.current.findActivity()
  DisposableEffect(act) {
    if (act != null) SecureRefs.add(act)
    onDispose { if (act != null) SecureRefs.remove(act) }
  }
}

/** 开着的那台选了「防截屏和录屏」就一直挡着，不管在哪一页；关机或者关掉选项就放开 */
@Composable
fun GuardCapture() {
  AppState.tick
  if (engine.hideFromCapture()) SecureWindow()
}

/** 会话开着时页面保持亮屏：VmActivity.applyKeepOn 读 LabFg.keepScreenOn，离开页面后重算一次 */
@Composable
fun LabKeepScreenOn(on: Boolean) {
  val act = LocalContext.current.findActivity()
  DisposableEffect(act, on) {
    if (on) {
      com.xycs.vmbench.labapp.engine.LabFg.keepScreenOn = true
      (act as? VmActivity)?.applyKeepOn()
    }
    onDispose {
      com.xycs.vmbench.labapp.engine.LabFg.keepScreenOn = false
      (act as? VmActivity)?.applyKeepOn()
    }
  }
}
