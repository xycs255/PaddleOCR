package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 性能探针（开发者选项 › 测试）：不开虚拟机，量几件决定内核下一步怎么改的事。做事的部分在 KPerfRun，对照门槛在 KPerf。

@Composable
internal fun KPerfScreen() {
  var state by rememberSaveable { mutableIntStateOf(0) }
  SubPage(stringResource(R.string.setting_dev_kperf)) {
    item("run") { LiveTick { KPerfRunCard(state) } }
    item("state") { LiveTick { KPerfState(state) { state = it } } }
    item("vm") { LiveTick { KPerfWatch() } }
    item("result") { LiveTick { KPerfResult() } }
  }
}

private val STATES = listOf(R.string.setting_kperf_state_0, R.string.setting_kperf_state_1, R.string.setting_kperf_state_2)

@Composable
private fun KPerfRunCard(state: Int) {
  val k = engine.kperf
  val why = rememberOff<String?>(null, AppState.tick) { k.cannot() }
  RunCard(
    stringResource(R.string.setting_kperf_sub), stringResource(R.string.setting_t_hold), why,
    if (k.busy) Running(engineNote(k.now)?.let { jobStep() + " · " + it } ?: jobStep(), jobFrac(), stringResource(R.string.setting_t_hold), engine.jobCancelable) else null,
  ) { k.start(false, state) }
}

@Composable
private fun KPerfState(state: Int, onState: (Int) -> Unit) {
  val k = engine.kperf
  if (k.busy) return
  val why = rememberOff<String?>(null, AppState.tick) { k.cannot() }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    GroupLabel(stringResource(R.string.setting_kperf_state))
    GlassGroup {
      STATES.forEachIndexed { i, s -> PickRow(stringResource(s), i == state, { onState(i) }) }
      GlassRow(stringResource(R.string.setting_kperf_cap), sub = stringResource(R.string.setting_kperf_cap_sub), enabled = why == null, onClick = { k.start(true, state) })
    }
    if (state > 0) NoteText(stringResource(R.string.setting_kperf_state_note))
  }
}

/** 虚拟机开着时才有：看它最忙的线程有没有被手机限频 */
@Composable
private fun KPerfWatch() {
  val k = engine.kperf
  if (!engine.booted() && !k.watching) return
  GlassGroup {
    GlassRow(stringResource(R.string.setting_kperf_watch), sub = stringResource(R.string.setting_kperf_watch_sub), arrow = false, end = {
      if (k.watching) SmallButton(stringResource(R.string.setting_t_stop), { k.stopWatch() }) else SmallButton(stringResource(R.string.setting_dev_start), { k.startWatch() })
    })
  }
}

private class KPerfData(val all: KPerf.Report?, val caps: List<KPerf.Report>, val vm: KPerf.Report?)

@Composable
private fun KPerfResult() {
  val k = engine.kperf
  val busy = k.busy
  val d by produceState<KPerfData?>(null, busy, k.seq) {
    value = if (busy) null else withContext(UiIo.dispatcher) { KPerfData(k.all(), k.caps(), k.vm()) }
  }
  if (busy) return
  val r = d ?: return
  if (r.all == null && r.caps.isEmpty() && r.vm == null) return
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val copy = rememberOff("", k.seq) { k.copyText() }
    ResultTitle(stringResource(R.string.setting_t_result), if (copy.isEmpty()) null else ({ copy }))
    if (r.caps.isNotEmpty()) GlassGroup {
      for (c in r.caps) c.items().firstOrNull { it.exp == "e5" }?.let { ResultRow(KPerf.MARK[it.state], stringResource(STATES[c.phone]), it.why) }
    }
    for (rep in listOfNotNull(r.all, r.vm)) {
      ResultCard(rep.summary(), testedText(rep.time, rep.app, rep.env()), rep.old)
      GlassGroup { for (x in rep.items()) ResultRow(KPerf.MARK[x.state], KPerf.name(x.exp), x.why) }
    }
    NoteText(stringResource(R.string.setting_kperf_note))
  }
}
