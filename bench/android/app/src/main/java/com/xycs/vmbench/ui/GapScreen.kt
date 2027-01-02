package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 与本机对比（开发者选项 › 测试）：同一套测试在手机和虚拟机里轮流做。做事的部分在 GapBench，次序在 GapRun，线在 GapScore；下面还有「帧记录」。

@Composable
internal fun GapScreen() {
  var kind by rememberSaveable { mutableIntStateOf(0) }
  SubPage(stringResource(R.string.setting_dev_gap)) {
    item("kind") { LiveTick { GapKind(kind) { kind = it } } }
    item("run") { LiveTick { GapRunCard(kind) } }
    item("result") { LiveTick { GapResult() } }
    item("ledger") { LiveTick { GapLedger() } }
  }
}

private val KINDS = listOf(false, true)

private fun minutes(secs: Int) = maxOf(1, (secs + 30) / 60)

@Composable
private fun GapRunCard(kind: Int) {
  val e = engine
  val g = e.gap
  val all = KINDS[kind]
  val why = rememberOff<String?>(null, AppState.tick, kind) { g.cannot(all) }
  val base = rememberOff(false, AppState.tick, kind) { e.running() && g.base(all) != null }
  val name = rememberOff<String?>(null, AppState.tick) { g.target()?.name }
  val time = minutes(Gap.secs(all, base)).let { pluralStringResource(R.plurals.setting_gap_time, it, it) }
  RunCard(
    name ?: stringResource(R.string.setting_t_vm), stringResource(R.string.base_dot, time, stringResource(if (base) R.string.setting_gap_base else R.string.setting_gap_first)), why,
    if (g.busy) Running(
      if (g.paused) stringResource(R.string.setting_gap_paused) else engineNote(g.now) ?: stringResource(R.string.setting_dev_testing), if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else null,
      if (g.left > 0 && !g.paused) minutes(g.left).let { pluralStringResource(R.plurals.setting_gap_left, it, it) } else stringResource(R.string.setting_t_hold), true,
    ) else null,
    onCancel = { g.stop() },
  ) { g.start(all) }
}

@Composable
private fun GapKind(kind: Int, onKind: (Int) -> Unit) {
  if (engine.gap.busy) return
  GlassGroup {
    PickRow(stringResource(R.string.setting_gap_quick), kind == 0, { onKind(0) }, sub = stringResource(R.string.setting_gap_quick_sub))
    PickRow(stringResource(R.string.setting_gap_full), kind == 1, { onKind(1) }, sub = stringResource(R.string.setting_gap_full_sub))
  }
}

private class GapData(val last: Gap.Report, val whole: Gap.Report?, val copy: String)

@Composable
private fun GapResult() {
  val g = engine.gap
  val busy = g.busy
  val d by produceState<GapData?>(null, busy, g.seq) {
    value = if (busy) null else withContext(UiIo.dispatcher) { g.last()?.let { GapData(it, g.whole(), g.copyText()) } }
  }
  if (busy) return
  val r = d ?: return
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { r.copy })
    GapTable(r.last)
    r.whole?.let { GapTable(it) }
    NoteText(stringResource(R.string.setting_gap_note))
  }
}

private val UNIT = Regex("(\\d)(ms|us|ns|fps|Mops|MB/s)\\b")
private val TIME = mapOf("ms" to R.string.setting_gap_ms, "us" to R.string.setting_gap_us, "ns" to R.string.setting_gap_ns)

/** 报告里写「212ms」，界面上数字和单位分开：「212 毫秒」 */
internal fun gapUnits(s: String): String = UNIT.replace(s) { m ->
  val (n, u) = m.destructured
  TIME[u]?.let { Words.get(it, n) } ?: "$n $u"
}

@Composable
private fun GapTable(rep: Gap.Report) {
  ResultCard(rep.score.summary(), testedText(rep.time, rep.app, rep.env()), rep.old) {
    for (t in rep.notes + rep.score.errors() + listOfNotNull(rep.score.drift().ifEmpty { null })) engineNote(t)?.let { Txt(it, Ty.Small, LocalPal.current.grey) }
  }
  val l = rep.score.results()
  if (l.isNotEmpty()) GlassGroup {
    for (x in l) ResultRow(GapScore.MARK[x.mark], x.line.name, stringResource(R.string.setting_gap_line, gapUnits(Say.of(GapScore.numbers(x))), gapUnits(Say.of(GapScore.lineText(x.line)))), listOfNotNull(x.why.ifEmpty { null }, x.line.note.ifEmpty { null }))
  }
}

/** 帧记录：每秒桌面、系统界面、合成器在干什么。只在手动点的时候记 */
@Composable
private fun GapLedger() {
  val e = engine
  val g = e.gap
  if (g.busy) return
  val why = rememberOff<String?>(null, AppState.tick) { g.cannotLedger() }
  val f by produceState<FrameLedger?>(null, g.ledgerBusy, g.seq) { value = withContext(UiIo.dispatcher) { g.ledger() } }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    RunCard(
      stringResource(R.string.setting_gap_ledger), stringResource(R.string.setting_gap_ledger_sub), why,
      if (g.ledgerBusy) Running(stringResource(R.string.setting_dev_testing), jobFrac(), stringResource(R.string.setting_gap_ledger_hold), e.jobCancelable) else null, stringResource(R.string.setting_dev_start),
    ) { g.startLedger() }
    f?.takeIf { !g.ledgerBusy }?.let { x ->
      ResultTitle(stringResource(R.string.setting_gap_ledger_last), { x.full() })
      GlassGroup(Modifier.padding(bottom = 4.dp)) { for (r in x.rows()) GlassRow(Say.of(r.name), sub = Say.of(r.text), arrow = false) }
      NoteText(Say.of(x.head()))
    }
  }
}
