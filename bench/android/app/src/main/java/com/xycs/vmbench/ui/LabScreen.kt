package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.withContext

// M0 基准（开发与测试 → 测试）：一键测速、测试结果（宿主 vs 虚拟机的倍数）、两种模式对比、测试记录。以前是底栏的「实验室」。
// 数字全部来自引擎存的测速记录（engine.perfRec，每种模式一份最近一次的）；没测过就是空状态，没有示例数据。

/** 一行结果：宿主 / 虚拟机的耗时（ns）、倍数 = 虚拟机 / 宿主、另一种模式的倍数 */
private class LabRow(val name: String, val host: Double, val vm: Double, val ratio: Double, val other: Double?)

/** 两种模式各一份最近的记录，外加别的同址设置那一份（partial，只用来认「上次测试」） */
private class LabData(val sec: PerfCompare.Rec?, val co: PerfCompare.Rec?, val partial: PerfCompare.Rec?, val host: PerfCompare.Rec? = null) {
  /** 最近一次测速的记录（三份里最新的那份） */
  val last: PerfCompare.Rec? = listOfNotNull(sec, co, partial).maxByOrNull { it.at }

  /** 最近一次测速的模式名 */
  val lastName: Int? get() = when {
    last == null -> null
    last === sec -> R.string.setting_mode_safe
    last === co -> R.string.setting_mode_fast
    else -> R.string.setting_lab_partial
  }
}


/** 列表里的显示名（照样稿的叫法；键见 PerfCompare.ROWS） */
private fun rowName(key: String, fallback: String): String = when (key) {
  "syscall" -> Words.get(R.string.setting_lab_syscall)
  "clock_gettime" -> Words.get(R.string.setting_lab_clock)
  "page_fault" -> Words.get(R.string.setting_lab_fault)
  "mmap_munmap" -> Words.get(R.string.setting_lab_mmap)
  "fork_exit_wait" -> Words.get(R.string.setting_lab_forkexit)
  "fork_exec_wait" -> Words.get(R.string.setting_lab_fork)
  "pipe_pingpong" -> Words.get(R.string.setting_lab_pipe)
  else -> fallback
}

/** 这一项在虚拟机里的耗时：安全模式取两种自旋策略里快的那个（和引擎的对比表一样），同址模式直接取 */
private fun vmNs(rec: PerfCompare.Rec, safe: Boolean, key: String): Double =
  if (safe) PerfCompare.secBest(rec, key) else (rec.vm[key] ?: -1.0)

private fun ratioOf(rec: PerfCompare.Rec?, safe: Boolean, key: String): Double? {
  if (rec == null) return null
  val h = rec.host[key] ?: return null
  val v = vmNs(rec, safe, key)
  return if (h > 0 && v > 0) v / h else null
}

private fun buildRows(rec: PerfCompare.Rec?, safe: Boolean, other: PerfCompare.Rec?): List<LabRow> {
  if (rec == null) return emptyList()
  val out = ArrayList<LabRow>()
  for (r in PerfCompare.ROWS) {
    val key = r[0] as String
    val h = rec.host[key] ?: continue
    val v = vmNs(rec, safe, key)
    if (!(h > 0) || !(v > 0)) continue
    out.add(LabRow(rowName(key, r[1] as String), h, v, v / h, ratioOf(other, !safe, key)))
  }
  return out
}

/** 倍数的写法：小于 10 留一位小数，大了取整 */
private fun fmtRatio(x: Double): String = "×" + if (x < 10) String.format(Locale.ROOT, "%.1f", x) else String.format(Locale.ROOT, "%.0f", x)

private fun unitOf(ns: Double): Int = when {
  ns < 1e3 -> 0
  ns < 1e6 -> 1
  ns < 1e9 -> 2
  else -> 3
}

private val UNITS = arrayOf("ns", "µs", "ms", "s")
private val UNIT_DIV = doubleArrayOf(1.0, 1e3, 1e6, 1e9)

private fun numIn(ns: Double, u: Int): String {
  val x = ns / UNIT_DIV[u]
  return String.format(Locale.ROOT, if (x >= 100) "%.0f" else if (x >= 10) "%.1f" else "%.2f", x)
}

/** 一个耗时带单位 */
private fun fmt(ns: Double) = unitOf(ns).let { numIn(ns, it) + " " + UNITS[it] }

@Composable
fun LabScreen() {
  var showHistory by remember { mutableStateOf(false) }
  // 两张卡共用一份记录：读 tick 的活放进 derivedStateOf，只有「在测 / 对比表」真变了才重画这一页
  val data = rememberLabData()
  SubPage(stringResource(R.string.setting_dev_m0), actions = { RoundButton(Ic.History, stringResource(R.string.setting_lab_history), { showHistory = !showHistory }) }) {
    item("speed") { SpeedCard(data) }
    if (showHistory) item("history") { HistoryCard { showHistory = false } }
    item("results") { ResultsCard(data) }
    item("cmp") { LiveTick { CompareRow() } }
  }
}

// ---------------- 测速 ----------------

@Composable
private fun SpeedCard(dataState: State<LabData?>) {
  val data = dataState.value
  GlassCard {
    LiveTick {
      val e = engine
      val busy = e.perfBusy
      val booted = e.booted()
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (busy) ProgressBar(null, desc = stringResource(R.string.setting_t_running))
        // 仅测本机不用开虚拟机：先量本机基线，之后的摘要里才有倍数
        Two(
          bigText(), { GlassButton(stringResource(R.string.setting_lab_phone), { e.perfHostRun() }, it, enabled = !busy) },
          { MainButton(stringResource(R.string.setting_t_start), { e.perfRun() }, it, enabled = booted && !busy, busy = if (busy) stringResource(R.string.setting_t_running) else null) },
        )
        val last = data?.last
        val host = data?.host?.takeIf { it.at > 0 }
        val line = listOfNotNull(
          if (booted) null else stringResource(R.string.setting_dev_not_running),
          // 记录还在后台读的时候什么都不说，别闪出「未测试」
          if (last != null) stringResource(R.string.setting_lab_last, whenText(last.at), stringResource(data.lastName!!)) else if (data != null && host == null) stringResource(R.string.setting_lab_never) else null,
          if (host != null) stringResource(R.string.setting_lab_base, whenText(host.at)) else null,
        )
        Txt(line.joinToString(" · ").ifEmpty { " " }, Ty.Small, LocalPal.current.grey)
      }
    }
  }
}

/**
 * 读两份测速记录（后台读；测速开始 / 结束、对比表更新时重读）。
 * 引擎测完先清「在测」再存记录最后更新对比表，所以 key 里带 perfTable。
 */
@Composable
private fun rememberLabData(): androidx.compose.runtime.State<LabData?> {
  val e = engine
  val key by remember { derivedStateOf { AppState.tick; e.perfBusy to e.perfTable } }
  return produceState<LabData?>(null, key) {
    value = withContext(UiIo.dispatcher) { LabData(e.perfRec("seccomp"), e.perfRec("cohost"), e.perfRec("partial"), e.perfRec("host")) }
  }
}

// ---------------- 测试结果 ----------------

@Composable
private fun ResultsCard(dataState: State<LabData?>) {
  val p = LocalPal.current
  val data = dataState.value
  var sel by remember { mutableIntStateOf(if (engine.runMode() == 1) 0 else 1) }  // 0 快速模式 / 1 安全模式（和设置里的顺序一样）
  val safe = sel == 1
  val rec = if (safe) data?.sec else data?.co
  val rows = remember(data, sel) { if (data == null) emptyList() else buildRows(rec, safe, if (safe) data.co else data.sec) }
  // 综合倍数 = 各项倍数的几何平均
  val overall = remember(rows) { if (rows.isEmpty()) null else Math.exp(rows.sumOf { Math.log(it.ratio) } / rows.size) }
  val names = listOf(stringResource(R.string.setting_mode_fast), stringResource(R.string.setting_mode_safe))
  GlassCard(gap = 14.dp) {
    val say = stringResource(R.string.setting_lab_overall_say, overall?.let { fmtRatio(it).removePrefix("×") } ?: "—")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Txt(stringResource(R.string.setting_lab_result), Ty.Card, modifier = Modifier.weight(1f))
      Column(Modifier.clearAndSetSemantics { contentDescription = say }, horizontalAlignment = Alignment.End) {
        Txt(stringResource(R.string.setting_lab_overall), Ty.Small, p.grey)
        Txt(if (overall != null) fmtRatio(overall) else "—", Ty.Name)
      }
    }
    Seg(names, sel, { sel = it })
    if (!safe && rec != null && rec.cohostSelf == "0") DotText(stringResource(R.string.setting_lab_self), p.grey)
    if (data != null && rows.isEmpty()) Txt(stringResource(R.string.setting_lab_none), Ty.Value, p.grey, Modifier.padding(vertical = 8.dp))
    if (rows.isNotEmpty()) {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DotText(stringResource(R.string.setting_lab_host), p.grey)
        DotText(stringResource(R.string.setting_lab_extra), p.accent)
      }
      for (r in rows) RatioRow(r, names[if (safe) 0 else 1])
    }
  }
}

/** 一项：名字 + 倍数、本机段 + 虚拟机多出的段、两边的耗时 + 另一种模式的倍数 */
@Composable
private fun RatioRow(r: LabRow, otherName: String) {
  val p = LocalPal.current
  Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Txt(r.name, Ty.Row, modifier = Modifier.weight(1f))
      Txt(fmtRatio(r.ratio), Ty.Row)
    }
    RatioBar(r.ratio)
    Txt(stringResource(R.string.setting_lab_pair, fmt(r.host), fmt(r.vm)) + if (r.other != null) " · $otherName ${fmtRatio(r.other)}" else "", Ty.Small, p.grey)
  }
}

/** 条：本机段占 25%，虚拟机多出来的 = (倍数 - 1) × 25%（最多占满） */
@Composable
private fun RatioBar(ratio: Double) {
  val p = LocalPal.current
  val frac = ((ratio - 1.0) * 0.25).coerceIn(0.0, 0.73).toFloat()
  val say = stringResource(R.string.setting_lab_bar, fmtRatio(ratio).removePrefix("×"))
  Canvas(Modifier.fillMaxWidth().height(6.dp).semantics { contentDescription = say }) {
    val r = CornerRadius(size.height / 2)
    drawRoundRect(p.track, size = size, cornerRadius = r)
    val gap = 2.dp.toPx()
    val hw = size.width * 0.25f
    drawRoundRect(p.grey, Offset.Zero, Size(hw, size.height), r)
    val ew = size.width * frac
    if (ew > 0f) drawRoundRect(p.accent, Offset(hw + gap, 0f), Size(maxOf(ew, size.height / 2), size.height), r)
  }
}

/** 快速、安全各测一遍（「测试」那一组也有） */
@Composable
private fun CompareRow() {
  val e = engine
  GlassGroup {
    GlassRow(
      stringResource(R.string.setting_dev_cmp), sub = stringResource(if (e.perfBusy) R.string.setting_t_running else if (!e.booted()) R.string.setting_dev_not_running else R.string.setting_dev_cmp_sub),
      enabled = e.booted() && !e.perfBusy, onClick = { confirmCompare() },
    )
  }
}

/** 测试记录：最近一次测速的完整表（含两种模式对比），等宽字；表很宽，可以横向滑 */
@Composable
private fun HistoryCard(onClose: () -> Unit) {
  val text by produceState<String?>(null) { value = withContext(UiIo.dispatcher) { engine.perfTable ?: engine.compareText() ?: "" } }
  val t = text
  GlassCard(gap = 12.dp) {
    Txt(stringResource(R.string.setting_lab_history), Ty.Card)
    if (t == null) Txt(stringResource(R.string.setting_log_loading), Ty.Value, LocalPal.current.grey)
    else if (t.isEmpty()) Txt(stringResource(R.string.setting_lab_no_table), Ty.Value, LocalPal.current.grey)
    else RawBox(t)
    Two(
      bigText(), { GlassButton(stringResource(R.string.base_close), onClose, it) },
      { GlassButton(stringResource(R.string.setting_t_copy), { t?.let { AppState.host.copy(it) } }, it, enabled = !t.isNullOrEmpty()) },
    )
  }
}
