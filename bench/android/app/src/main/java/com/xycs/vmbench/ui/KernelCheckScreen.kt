package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 内核能力：开一次很短的虚拟机，看内核缺哪些安卓 10–17 要用的东西。做事的部分在 KernelCheck。

@Composable
internal fun KernelCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(KernelCheck.TITLE, who = c.name) }) {
    item("run") { KernelRunCard(c) }
    item("result") { KernelResult(c) }
  }
}

@Composable
private fun KernelRunCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotCohostCheck(c) }
  RunCard(
    "看内核缺哪些安卓要用的东西",
    "开一次很短的虚拟机，把安卓 10–17 要用的内核能力逐项试一遍就关。不进安卓，不碰「${c.name}」的数据，也不改你的设置。",
    "开始测试", why,
    if (e.kernelCheckBusy) Running(if (e.jobAll > 0) "第 ${e.jobDone} 项，共 ${e.jobAll} 项" else "正在开测试内核", jobFrac(), "一般不到一分钟，最多等 3 分钟。", e.jobCancelable) else null,
  ) { e.kernelCheckRun(c) }
  LimitNote(!e.kernelCheckBusy)
}

@Composable
private fun KernelResult(c: VmConfig) {
  AppState.tick
  val e = engine
  val busy = e.kernelCheckBusy
  val r by produceState<KernelCheck.Report?>(null, c.id, busy) {
    value = if (busy) null else withContext(UiIo.dispatcher) { VmEngine.kernelCheckReport(c) }
  }
  if (busy) return
  val rep = r ?: return
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(rep.full() + "\n" + e.deviceLine()) }, pad = 0.dp) }
    val lines = rep.lines()
    ResultHead(lines.first(), rep.bad(), "${relTime(rep.time)}，App ${rep.app}，${rep.env}", rep.old)
    if (lines.size > 1) Txt(lines.drop(1).joinToString("\n"), Ty.Body, modifier = Modifier.padding(horizontal = Dim.Edge))
    if (rep.kernel.isNotEmpty()) RawBox(rep.kernel.joinToString("\n"), Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
    for (g in rep.groups()) {
      if (!g.off) {
        KernelMisses(g.title, g.list)
        continue
      }
      // 有意不做的：平时收着，免得看成缺了一堆
      var open by remember(rep) { mutableStateOf(false) }
      KernelMisses("${g.title}（${g.list.size} 项）", if (open) g.list else emptyList()) { LinkButton(if (open) "收起" else "展开", { open = !open }, pad = 0.dp) }
    }
    LinkButton("看完整日志", { AppState.go(Route.LogFile(c.id, VmEngine.kernelCheckLog(c).path)) }, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp), arrow = true, pad = 0.dp)
  }
}

@Composable
private fun KernelMisses(title: String, l: List<KernelCheck.Miss>, trailing: (@Composable () -> Unit)? = null) {
  SectionLabel(title, trailing = trailing)
  ListGroup { l.forEachIndexed { i, m -> ListRow(m.what, "${m.range()} · ${m.id}：${m.err}", divider = i < l.lastIndex) } }
}
