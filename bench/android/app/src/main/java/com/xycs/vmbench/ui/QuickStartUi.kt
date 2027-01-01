package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.cancel

// 「用快速模式开吗」：第一台建好、第一次开之前问一次。规矩在 QuickStart，设置和退回在引擎的 quick*。

/** 问一次。点了哪个都接着开；点外面、按返回也当成不用，以后不再问 */
internal fun askQuick(c: VmConfig) {
  AppState.dialog = DialogSpec(
    Words.get(R.string.phone_quick_ask), Words.get(if (QuickStart.tested(QuickStart.soc())) R.string.phone_quick_sub else R.string.phone_quick_sub_new),
    Words.get(R.string.phone_quick_yes), cancel = Words.get(R.string.phone_quick_later),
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
  engine.quickSay(c) ?: return
  Notice(stringResource(R.string.phone_quick_back), stringResource(R.string.phone_quick_back_sub), Ic.Info, actions = listOf(stringResource(R.string.base_got_it) to {
    engine.quickSeen()
    AppState.refresh()
  }))
}
