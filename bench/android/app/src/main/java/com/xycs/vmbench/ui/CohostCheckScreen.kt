package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 逐项测试（同址加速）：每项加速单独开一次很短的虚拟机，列出通过 / 未通过的原因和耗时表。做事的部分在 CohostCheck。

@Composable
internal fun CohostCheckScreen(c: VmConfig) {
  SubPage(stringResource(R.string.setting_dev_each), who = c.name) {
    item("run") { LiveTick { CohostRunCard(c) } }
    item("result") { LiveTick { CohostResult(c) } }
  }
}

@Composable
private fun CohostRunCard(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotCohostCheck(c) }
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    RunCard(
      stringResource(R.string.setting_each_sub, CohostCheck.STEPS.size), stringResource(R.string.setting_dev_each_sub), why,
      if (e.cohostBusy) Running(engineNote(e.cohostLabel) ?: jobStep(), jobFrac(), stringResource(R.string.setting_each_hold), e.jobCancelable) else null,
    ) { e.cohostCheckRun(c) }
    LimitNote(!e.cohostBusy)
  }
}

@Composable
private fun CohostResult(c: VmConfig) {
  val e = engine
  // 测着的时候每存一次就跟着刷新；这一轮还没存过时盘上是上一轮的，不显示
  val seq = e.cohostSeq
  val prep = e.cohostBusy && seq == 0
  val r by produceState<CohostCheck.Report?>(null, c.id, e.cohostBusy, seq) {
    value = if (prep) null else withContext(UiIo.dispatcher) { VmEngine.cohostCheckReport(c) }
  }
  if (prep) return
  val rep = r ?: return
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { rep.full() + "\n" + e.deviceLine() })
    ResultCard(rep.summary(), testedText(rep.time, rep.app, rep.env), rep.old)
    GlassGroup {
      rep.results.forEachIndexed { n, i ->
        ResultRow(CohostCheck.MARK[i.state], i.name(), i.why, i.notes, i.lines.joinToString("\n"), if (rep.started(n)) ({ AppState.go(Route.LogFile(c.id, VmEngine.cohostCheckLog(c, n).path)) }) else null)
      }
    }
    rep.table(Say::of)?.let { t ->
      GroupLabel(stringResource(R.string.setting_each_time))
      RawBox(t.trimEnd())
      NoteText(stringResource(R.string.setting_each_times))
    }
    if (rep.allPassed() && !rep.old) AccelStart(c)
  }
}

/** 全过了：打开这些加速，用快速模式正常开机。运行模式不是快速的话会一起改，先说清楚 */
@Composable
private fun AccelStart(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>("", c.id, AppState.tick) { e.cannotStart(c) }
  GlassButton(stringResource(R.string.setting_each_use), {
    if (RunMode.policy(e.extraArgs().split(" ")).let { it != null && it != "all" }) AppState.host.toast(Words.get(R.string.setting_each_typed))
    else AppState.confirm(
      Words.get(R.string.setting_each_use_ask),
      listOfNotNull(
        Words.get(R.string.setting_each_use_body, RunMode.ACCEL.size, c.name), if (e.runMode() == 1) null else Words.get(R.string.setting_each_use_mode), Words.get(R.string.setting_dev_accel_note),
      ).joinToString("\n"),
      Words.get(R.string.setting_dev_start),
    ) {
      e.quickSettled()
      e.setRunMode(1)
      e.setAccel(true, RunMode.ACCEL.map { it.pref })
      e.clearGuard(c)
      startVm(c)
    }
  }, Modifier.fillMaxWidth().padding(top = 4.dp), enabled = why == null)
}
