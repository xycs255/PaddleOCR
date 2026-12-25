package com.xycs.vmbench

import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 能放真画面的手机图（这台的页面、创建页）：样子就是 PhonePicture，开着、图形起来了就在里面放真画面。
 * 真画面：allowLive 并且 isRunning 且开机到图形阶段（stage ≥ 8），用 VmScreen（触摸只当点击用，不转给虚拟机）。
 * 同一时刻只有栈顶那一页在组合里，所以不会同时有两个 SurfaceView。首页不用它，用静态图（rememberStill）。
 * 截图（screenshot()）、测流畅度要屏幕上有真画面，靠的就是这台的页面上的这个。
 */
@Composable
fun PhoneThumb(
  c: VmConfig,
  width: Dp,
  phase: VmPhase,
  bootStep: Int = 0,
  allowLive: Boolean,
  desc: String,
  onClick: (() -> Unit)?,
) {
  val r = engine.screenSize(c)
  val click by rememberUpdatedState(onClick)
  val live = allowLive && (phase == VmPhase.Running || phase == VmPhase.Booting) && engine.isRunning(c) && engine.stage >= 8
  Box(Modifier.tap(onClick, ring = width / 6).semantics(mergeDescendants = true) { if (desc.isNotEmpty()) contentDescription = desc }) {
    PhonePicture(
      when {
        live || phase == VmPhase.Running -> PhoneFace.On
        phase == VmPhase.Booting || phase == VmPhase.ShuttingDown -> PhoneFace.Booting
        phase == VmPhase.Failed -> PhoneFace.Failed
        else -> PhoneFace.Off
      }, width, step = bootStep6(bootStep - 1),
      screen = if (!live) null else {
        {
          AndroidView(
            factory = { ctx ->
              VmScreen(ctx, r[0], r[1]).apply {
                liveScreen = java.lang.ref.WeakReference(this)
                setOnTouchListener { v, e ->
                  if (e.action == MotionEvent.ACTION_UP) v.performClick()
                  true
                }
                setOnClickListener { click?.invoke() }
              }
            },
            modifier = Modifier.fillMaxSize(),
          )
        }
      },
    )
  }
}
