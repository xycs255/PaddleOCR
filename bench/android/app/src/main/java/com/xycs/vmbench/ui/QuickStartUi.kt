package com.xycs.vmbench

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 「用快速模式开吗」：第一台建好、第一次开之前问一次。规矩在 QuickStart，设置和退回在引擎的 quick*。

/** 问一次。点了哪个都接着开；点外面、按返回也当成不用，以后不再问 */
internal fun askQuick(c: VmConfig) {
  AppState.dialog = DialogSpec(
    QuickStart.TITLE, QuickStart.text(QuickStart.soc()), QuickStart.YES, cancel = QuickStart.LATER,
    onConfirm = {
      engine.quickYes(c)
      startVm(c, openDetail = false)
    },
    onCancel = {
      engine.quickNo()
      startVm(c, openDetail = false)
    },
  )
}

/** 没开成、换回了安全模式：在那台的页面上说一句，看过就没了 */
@Composable
internal fun QuickBackCallout(c: VmConfig) {
  AppState.tick
  val t = engine.quickSay(c) ?: return
  Callout(
    t, Tone.Neutral, Ic.Info, CalloutStyle.Box,
    action = "知道了" to {
      engine.quickSeen()
      AppState.refresh()
    },
    modifier = Modifier.padding(top = 12.dp),
  )
}
