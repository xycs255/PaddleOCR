package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 自检：把各项功能真做一遍，列出通过 / 没过和原因。做事的部分在 SelfCheck。

@Composable
internal fun SelfCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader("自检", who = c.name) }) {
    item("run") { CheckCard(c) }
    item("result") { CheckResult(c) }
  }
}

@Composable
private fun CheckCard(c: VmConfig) {
  AppState.tick
  val e = engine
  RunCard(
    "把功能挨个试一遍",
    "传文件、剪贴板、声音、网络、Wi-Fi、横屏、按键和画面、安装服务，一共 ${SelfCheck.COUNT} 项，约 1 到 2 分钟（刚开完机会先等开机诊断做完）。用完会恢复原样，不留文件，也不动你的数据。",
    "开始自检", if (e.isRunning(c) && e.booted()) null else "先开机，等安卓启动完成",
    if (e.checkBusy && e.current?.id == c.id) Running(
      "正在测：" + (e.checkLabel?.ifEmpty { null } ?: "收尾"), jobFrac(),
      "先别碰虚拟机的画面，也别关机。中途会拉下通知栏、放一声「滴」、转一次横屏，都是正常的。", e.jobCancelable,
    ) else null,
  ) { e.selfCheckRun() }
}

@Composable
private fun CheckResult(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val busy = engine.checkBusy
  val r by produceState<SelfCheck.Report?>(null, c.id, busy) { value = withContext(UiIo.dispatcher) { VmEngine.selfCheckReport(c) } }
  val rep = r ?: return
  if (busy && engine.current?.id == c.id) return  // 正在重测：上次的先收起来，免得看混
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") { LinkButton("复制结果", { AppState.host.copy(rep.full()) }, pad = 0.dp) }
    ResultHead(rep.summary(), rep.count(SelfCheck.FAIL) > 0, "${relTime(rep.time)}，App ${rep.version}", false)
    val items = listOf(SelfCheck.FAIL, SelfCheck.WARN, SelfCheck.SKIP, SelfCheck.OK).flatMap { st -> rep.items.filter { it.state == st } }
    ListGroup {
      items.forEachIndexed { n, i ->
        val color = when (i.state) {
          SelfCheck.OK -> p.green
          SelfCheck.WARN -> p.ink
          SelfCheck.FAIL -> p.red
          else -> p.grey
        }
        ResultRow(SelfCheck.MARK[i.state], color, i.name, i.detail, raw = i.more.trimEnd(), divider = n < items.lastIndex)
      }
    }
    FootNote("「诊断摘要」里也带着这一段。")
  }
}
