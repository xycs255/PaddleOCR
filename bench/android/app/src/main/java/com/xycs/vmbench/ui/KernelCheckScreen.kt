package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 内核能力：开一次很短的虚拟机，看内核缺哪些安卓 10–17 要用的东西。做事的部分在 KernelCheck。

@Composable
internal fun KernelCheckScreen(c: VmConfig) {
  SubPage(stringResource(R.string.setting_dev_kcheck), who = c.name) {
    item("run") { LiveTick { KernelRunCard(c) } }
    item("result") { LiveTick { KernelResult(c) } }
  }
}

@Composable
private fun KernelRunCard(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotCohostCheck(c) }
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    RunCard(null, stringResource(R.string.setting_kcheck_sub), why, if (e.kernelCheckBusy) Running(jobStep(), jobFrac(), null, e.jobCancelable) else null) { e.kernelCheckRun(c) }
    LimitNote(!e.kernelCheckBusy)
  }
}

@Composable
private fun KernelResult(c: VmConfig) {
  val e = engine
  val busy = e.kernelCheckBusy
  val r by produceState<KernelCheck.Report?>(null, c.id, busy) {
    value = if (busy) null else withContext(UiIo.dispatcher) { VmEngine.kernelCheckReport(c) }
  }
  if (busy) return
  val rep = r ?: return
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { rep.full() + "\n" + e.deviceLine() })
    val lines = rep.lines()
    ResultCard(lines.first(), testedText(rep.time, rep.app, rep.env), rep.old) { for (l in lines.drop(1).mapNotNull(::engineNote)) Txt(l, Ty.Value, LocalPal.current.grey) }
    if (rep.kernel.isNotEmpty()) RawBox(rep.kernel.joinToString("\n"))
    for (g in rep.groups()) {
      if (!g.off) {
        GroupLabel(Say.of(g.title))
        KernelMisses(g.list)
        continue
      }
      // 有意不做的：平时收着，免得看成缺了一堆
      var open by remember(rep) { mutableStateOf(false) }
      Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(stringResource(R.string.setting_t_group, Say.of(g.title), g.list.size), Ty.Label, LocalPal.current.grey, Modifier.weight(1f))
        TextButton(stringResource(if (open) R.string.setting_t_collapse else R.string.setting_t_expand), { open = !open })
      }
      if (open) KernelMisses(g.list)
    }
    GlassGroup { GlassRow(stringResource(R.string.setting_t_log), onClick = { AppState.go(Route.LogFile(c.id, VmEngine.kernelCheckLog(c).path)) }) }
  }
}

/** 「…，补丁 0144」：哪个补丁加的是我们自己看的，界面上不写 */
private val PATCH = Regex("，补丁 \\d+")

@Composable
private fun KernelMisses(l: List<KernelCheck.Miss>) {
  if (l.isNotEmpty()) GlassGroup { for (m in l) GlassRow(engineNote(PATCH.replace(m.what, "")) ?: m.id, sub = "${Say.of(m.range())} · ${m.id} · ${m.err}", arrow = false) }
}
