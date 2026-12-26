package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 和真机对比（开发者选项 → 测试）：同一套测试在手机和虚拟机里轮流做。做事的部分在 GapBench，次序在 GapRun，线在 GapScore；下面还有「帧账」。

@Composable
internal fun GapScreen() {
  var kind by rememberSaveable { mutableIntStateOf(0) }
  AppPage(header = { BackHeader(Gap.TITLE) }) {
    item("run") { LiveTick { GapRunCard(kind) } }
    item("kind") { LiveTick { GapKind(kind) { kind = it } } }
    item("result") { LiveTick { GapResult() } }
    item("ledger") { LiveTick { GapLedger() } }
  }
}

private val KINDS = listOf(false, true)

@Composable
private fun GapRunCard(kind: Int) {
  AppState.tick
  val e = engine
  val g = e.gap
  val all = KINDS[kind]
  val why = rememberOff<String?>(null, AppState.tick, kind) { g.cannot(all) }
  val base = rememberOff(false, AppState.tick, kind) { e.running() && g.base(all) != null }
  val name = rememberOff("", AppState.tick) { g.target()?.name ?: "" }
  RunCard(
    if (name.isEmpty()) "虚拟手机比真机慢多少" else "「$name」比真机慢多少",
    if (base) "它正开着，手机的数用 24 小时内量过的。想重新量手机，先把它关掉。" else "先趁虚拟机关着量手机，再自动开机，等它静下来，两边轮流量。测的时候别锁屏、别切走，也别充电。",
    "开始（${Gap.about(Gap.secs(all, base))}）", why,
    if (g.busy) Running(
      g.now, if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else null,
      (if (g.paused) "测试先停着，弄好了会自己接着量。" else if (g.left > 0) "量完还要${Gap.about(g.left)}，等虚拟机的时间另算。" else "") +
        "随时可以取消，已经量到的会留着。" + if (g.all) "测试界面自己开自己关时，按返回也是停。" else "",
      true,
    ) else null,
    onCancel = { g.stop() },
  ) { g.start(all) }
}

@Composable
private fun GapKind(kind: Int, onKind: (Int) -> Unit) {
  AppState.tick
  if (engine.gap.busy) return
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("量哪些")
    OptionGroup(
      listOf(
        Option("快速", "计算、内存、线程接力、起进程、文件、网络。不开别的界面"),
        Option("全套", "再加冷启动、开界面、滑动、画图、触摸。测试界面会自己开开关关；在虚拟机里要临时装一个小应用，做完就删"),
      ),
      kind, onKind, Modifier.padding(horizontal = Dim.Edge), label = "量哪些", vertical = true,
    )
  }
}

private class GapData(val last: Gap.Report, val whole: Gap.Report?, val copy: String)

@Composable
private fun GapResult() {
  AppState.tick
  val g = engine.gap
  val busy = g.busy
  val d by produceState<GapData?>(null, busy, g.seq) {
    value = if (busy) null else withContext(UiIo.dispatcher) { g.last()?.let { GapData(it, g.whole(), g.copyText()) } }
  }
  if (busy) return
  val r = d ?: return
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(r.copy) }, pad = 0.dp) }
    GapTable(r.last)
    r.whole?.let { GapTable(it) }
    FootNote("「线」是我们定的目标，不是真机的标准。「不稳」是样本太少或者几轮差得太多，这次不算数。「没判」是数不够，或者两边量的不是一回事。每一轮的原始数字在「复制」里，诊断摘要里也有这张表。")
  }
}

@Composable
private fun GapTable(rep: Gap.Report) {
  val p = LocalPal.current
  ResultHead(rep.score.summary(), false, "${relTime(rep.time)}，App ${rep.app}，${rep.env()}", rep.old)
  val l = rep.score.results()
  if (l.isNotEmpty()) ListGroup(Modifier.padding(bottom = 12.dp)) {
    l.forEachIndexed { i, x ->
      ResultRow(
        GapScore.MARK[x.mark], if (x.mark == GapScore.PASS) p.green else if (x.mark == GapScore.FAIL) p.ink else p.grey, x.line.name,
        "${GapScore.numbers(x)}；线 ${GapScore.lineText(x.line)}", listOfNotNull(x.why.ifEmpty { null }, x.line.note.ifEmpty { null }), divider = i < l.lastIndex,
      )
    }
  }
  val more = rep.notes + rep.score.errors().map { "出错：$it" } + listOfNotNull(rep.score.drift().ifEmpty { null })
  if (more.isNotEmpty()) FootNote(more.joinToString("\n"), Modifier.padding(bottom = 12.dp))
}

/** 帧账：每秒桌面、系统界面、合成器在干什么。只在手动点的时候记 */
@Composable
private fun GapLedger() {
  AppState.tick
  val e = engine
  val g = e.gap
  if (g.busy) return
  val why = rememberOff<String?>(null, AppState.tick) { g.cannotLedger() }
  val f by produceState<FrameLedger?>(null, g.ledgerBusy, g.seq) { value = withContext(UiIo.dispatcher) { g.ledger() } }
  Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
    SectionLabel(FrameLedger.TITLE) {
      f?.let { x -> LinkButton("复制", { AppState.host.copy(x.full()) }, pad = 0.dp) }
    }
    RunCard(
      "卡的那几秒，时间花在哪", "记一分钟桌面、系统界面和合成器的主线程：在跑、等核、等锁，还是在内核里。点了以后回到画面照常用。会让虚拟机慢一点点，不用时不记。",
      "记一分钟", why, if (g.ledgerBusy) Running("正在记", jobFrac(), "回到虚拟机画面，做会卡的那件事。", e.jobCancelable) else null,
    ) { g.startLedger() }
    f?.takeIf { !g.ledgerBusy }?.let { x ->
      Spacer(Modifier.height(20.dp))
      ResultHead("上次记的", false, x.head(), false)
      val l = x.rows()
      ListGroup(Modifier.padding(bottom = 12.dp)) { l.forEachIndexed { i, r -> ListRow(r.name, r.text, divider = i < l.lastIndex) } }
      FootNote("每一秒的明细在「复制」里，时刻能和系统日志里的掉帧记录对上。「内核里」包括缺页、等页表锁和内核自己的活，这里分不开。")
    }
  }
}
