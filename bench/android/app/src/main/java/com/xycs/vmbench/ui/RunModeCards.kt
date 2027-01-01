package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 运行模式（设置里的一块）：快速 / 安全。是全局设置（engine.runMode），所有虚拟机共用，重启后生效。图形是每台自己的，在 GpuPassUi.kt。

/** 运行模式的卡（c = 正开着的那台，没有是 null）+ 这次用的和选的不一样、没开成退回安全模式、子进程限制没停用时的提示 */
@Composable
internal fun RunModeCards(c: VmConfig?) {
  AppState.tick  // 叶子自己读 tick：选了别的模式 / 开机状态变了都重画这一块
  val mode = engine.runMode()
  val fast = stringResource(R.string.setting_mode_fast)
  val safe = stringResource(R.string.setting_mode_safe)
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    GlassCard(gap = 14.dp) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TileBox(Tile(Ic.Bolt, TileColor.Blue))
        Column(Modifier.weight(1f)) {
          Txt(stringResource(R.string.setting_mode), Ty.Row, modifier = Modifier.semantics { heading() })
          Txt(stringResource(if (mode == 1) R.string.setting_mode_sub else R.string.setting_mode_sub_safe), Ty.Sub, LocalPal.current.grey)
        }
      }
      Seg(listOf(fast, safe), if (mode == 1) 0 else 1, { setRunModeUi(if (it == 0) 1 else 0) }, label = stringResource(R.string.setting_mode))
      // 开着的这次和现在选的不一样
      if (engine.runModeStale())
        Txt(stringResource(R.string.setting_mode_now, if (engine.bootMode() == 1) fast else safe, if (mode == 1) fast else safe), Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = 4.dp))
    }
    if (engine.quickSay(null) != null) WarnCard(stringResource(R.string.setting_mode_fell), stringResource(R.string.setting_mode_fell_sub))
    if (c != null && engine.recoverySafe(c)) WarnCard(stringResource(R.string.setting_mode_recover, c.name), stringResource(R.string.setting_mode_recover_sub))
    LimitNote()
  }
}
