package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 自检：把各项功能真做一遍，列出通过 / 未通过和原因。做事的部分在 SelfCheck。

@Composable
internal fun SelfCheckScreen(c: VmConfig) {
  SubPage(stringResource(R.string.setting_check), who = c.name) {
    item("run") { LiveTick { CheckCard(c) } }
    item("result") { LiveTick { CheckResult(c) } }
  }
}

@Composable
private fun CheckCard(c: VmConfig) {
  val e = engine
  RunCard(
    stringResource(R.string.setting_check_sub, SelfCheck.COUNT), stringResource(R.string.setting_check_what), if (e.isRunning(c) && e.booted()) null else "先开机",
    if (e.checkBusy && e.current?.id == c.id) Running(engineText(e.checkLabel) ?: jobStep(), jobFrac(), stringResource(R.string.setting_check_hold), e.jobCancelable) else null,
  ) { e.selfCheckRun() }
}

@Composable
private fun CheckResult(c: VmConfig) {
  val busy = engine.checkBusy
  val r by produceState<SelfCheck.Report?>(null, c.id, busy) { value = withContext(UiIo.dispatcher) { VmEngine.selfCheckReport(c) } }
  val rep = r ?: return
  if (busy && engine.current?.id == c.id) return  // 正在重测：上次的先收起来，免得看混
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { rep.full() })
    ResultCard(rep.summary(), testedText(rep.time, rep.version))
    val items = listOf(SelfCheck.FAIL, SelfCheck.WARN, SelfCheck.SKIP, SelfCheck.OK).flatMap { st -> rep.items.filter { it.state == st } }
    GlassGroup(Modifier.padding(top = 8.dp)) { for (i in items) ResultRow(SelfCheck.MARK[i.state], i.name, i.detail, raw = i.more.trimEnd()) }
  }
}
