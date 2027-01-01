package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 磁盘加密测速：开一次很短的虚拟机，比现在的盘、合并读写的盘、加密的盘，看加密会慢多少。做事的部分在 DiskCheck。

@Composable
internal fun DiskCheckScreen(c: VmConfig) {
  SubPage(stringResource(R.string.setting_dev_disk), who = c.name) {
    item("run") { LiveTick { DiskRunCard(c) } }
    item("result") { LiveTick { DiskResult(c) } }
  }
}

@Composable
private fun DiskRunCard(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotDiskCheck(c) }
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    RunCard(
      stringResource(R.string.setting_disk_sub), stringResource(R.string.setting_t_hold), why,
      if (e.diskCheckBusy) Running(jobStep(), jobFrac(), stringResource(R.string.setting_t_hold), e.jobCancelable) else null,
    ) { e.diskCheckRun(c) }
    LimitNote(!e.diskCheckBusy)
  }
}

@Composable
private fun DiskResult(c: VmConfig) {
  val e = engine
  val busy = e.diskCheckBusy
  val r by produceState<DiskCheck.Report?>(null, c.id, busy) {
    value = if (busy) null else withContext(UiIo.dispatcher) { VmEngine.diskCheckReport(c) }
  }
  if (busy) return
  val rep = r ?: return
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { rep.full() + "\n" + e.deviceLine() })
    val lines = rep.lines()
    ResultCard(lines.first(), testedText(rep.time, rep.app, rep.env), rep.old) { for (l in lines.drop(1).mapNotNull(::engineNote)) Txt(l, Ty.Value, LocalPal.current.grey) }
    if (rep.raw().isNotEmpty()) RawBox(rep.raw().joinToString("\n"))
    for ((phase, l) in rep.items().groupBy { it.phase }) {
      val n = l.first().rounds()
      GroupLabel(stringResource(if (phase == 0) R.string.setting_disk_warm else R.string.setting_disk_cold), right = pluralStringResource(R.plurals.setting_disk_rounds, n, n))
      GlassGroup { for (i in l) ResultRow(DiskCheck.MARK[i.state()], i.name, i.why() + "\n" + i.speeds()) }
    }
    GlassGroup { GlassRow(stringResource(R.string.setting_t_log), onClick = { AppState.go(Route.LogFile(c.id, VmEngine.diskCheckLog(c).path)) }) }
  }
}
