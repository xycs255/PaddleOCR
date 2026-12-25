package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 磁盘加密测速：开一次很短的虚拟机，比现在的盘、合并读写的盘、加密的盘，看加密会慢多少。做事的部分在 DiskCheck。

@Composable
internal fun DiskCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(DiskCheck.TITLE, who = c.name) }) {
    item("run") { DiskRunCard(c) }
    item("result") { DiskResult(c) }
  }
}

@Composable
private fun DiskRunCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotDiskCheck(c) }
  RunCard(
    "看磁盘加密以后会慢多少",
    "开一次很短的虚拟机，用三个临时的空磁盘比速度：现在的、合并读写的、加密的，再核对数据有没有错。慢不超过 10 % 才算能过。" +
      "不进安卓，不碰「${c.name}」的数据。要 770 MB 空地方，测完就删。测完以前别离开这一页，也别锁屏，别边充电边测。",
    "开始测试", why,
    if (e.diskCheckBusy) Running(if (e.jobDone > 0) "第 ${e.jobDone} 组，共 ${e.jobAll} 组" else "正在开测试内核", jobFrac(), "别离开这一页，也别锁屏。一般一分半左右，最多等 3 分钟。中间核对数据时，数字会停十几秒。", e.jobCancelable) else null,
  ) { e.diskCheckRun(c) }
  LimitNote(!e.diskCheckBusy)
}

@Composable
private fun DiskResult(c: VmConfig) {
  AppState.tick
  val e = engine
  val p = LocalPal.current
  val busy = e.diskCheckBusy
  val r by produceState<DiskCheck.Report?>(null, c.id, busy) {
    value = if (busy) null else withContext(UiIo.dispatcher) { VmEngine.diskCheckReport(c) }
  }
  if (busy) return
  val rep = r ?: return
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(rep.full() + "\n" + e.deviceLine()) }, pad = 0.dp) }
    val lines = rep.lines()
    ResultHead(lines.first(), rep.failed(), "${relTime(rep.time)}，App ${rep.app}，${rep.env}", rep.old)
    for (l in lines.drop(1)) Txt(l, Ty.Note, p.grey, Modifier.padding(horizontal = Dim.Edge, vertical = 2.dp))
    if (rep.raw().isNotEmpty()) RawBox(rep.raw().joinToString("\n"), Modifier.padding(horizontal = Dim.Edge, vertical = 8.dp))
    for ((phase, l) in rep.items().groupBy { it.phase }) {
      SectionLabel("${DiskCheck.PHASE_NAME[phase]}（${l.first().rounds()} 轮）")
      ListGroup {
        l.forEachIndexed { n, i ->
          val color = when (i.state()) {
            DiskCheck.OK -> p.green
            DiskCheck.FAIL -> p.red
            else -> p.grey
          }
          ResultRow(DiskCheck.MARK[i.state()], color, i.name, i.why() + "\n" + i.speeds(), divider = n < l.lastIndex)
        }
      }
    }
    LinkButton("看完整日志", { AppState.go(Route.LogFile(c.id, VmEngine.diskCheckLog(c).path)) }, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp), arrow = true, pad = 0.dp)
  }
}
