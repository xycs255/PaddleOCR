package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 一键自检：把各项功能真做一遍，列出通过 / 没过和原因。做事的部分在 SelfCheck。

@Composable
internal fun SelfCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader("一键自检") }) {
    item("run") { CheckCard(c) }
    item("result") { CheckResult(c) }
  }
}

@Composable
private fun CheckCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val mine = e.checkBusy && e.current?.id == c.id
  val live = e.isRunning(c) && e.booted()
  AppCard(Modifier.padding(top = 4.dp), radius = Dim.R28, padding = PaddingValues(20.dp)) {
    if (mine) {
      T("正在测：" + (e.checkLabel?.ifEmpty { null } ?: "收尾"), 16, p.text, FontWeight.SemiBold)
      ProgressBar(if (e.jobAll > 0) (e.jobDone.toFloat() / e.jobAll).coerceIn(0f, 1f) else null, modifier = Modifier.padding(top = 12.dp), desc = "自检进度")
      T("先别碰虚拟机的画面，也别关机。中途会拉下通知栏、放一声「滴」、转一次横屏，都是正常的。", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
      PillButton("取消", { e.cancelJob() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = e.jobCancelable)
      return@AppCard
    }
    T("把功能挨个试一遍", 16, p.text, FontWeight.SemiBold)
    T(
      "传文件、剪贴板、声音、网络、横屏、按键和画面、安装服务，一共 ${SelfCheck.COUNT} 项，约 1 到 2 分钟（刚开完机会先等开机诊断做完）。用完会恢复原样，不留文件，也不动你的数据。",
      13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 6.dp),
    )
    PillButton(if (live) "开始自检" else "先开机，等安卓启动完成", { e.selfCheckRun() }, Modifier.fillMaxWidth().padding(top = 16.dp), icon = if (live) Ic.Play else null, enabled = live)
  }
}

@Composable
private fun CheckResult(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val busy = engine.checkBusy
  val r by produceState<SelfCheck.Report?>(null, c.id, busy) { value = withContext(Dispatchers.IO) { VmEngine.selfCheckReport(c) } }
  val rep = r ?: return
  if (busy && engine.current?.id == c.id) return  // 正在重测：上次的先收起来，免得看混
  SectionLabel("结果") { LinkButton("复制结果", { AppState.host.copy(rep.full()) }, size = 13) }
  AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
    T(rep.summary(), 15, if (rep.count(SelfCheck.FAIL) > 0) p.danger else p.text, FontWeight.SemiBold)
    T("${relTime(rep.time)}，App ${rep.version}", 12, p.text2, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
    for (st in intArrayOf(SelfCheck.FAIL, SelfCheck.WARN, SelfCheck.SKIP, SelfCheck.OK)) {
      for (i in rep.items) if (i.state == st) CheckRow(i)
    }
  }
  T("「诊断摘要」里也带着这一段。", 12, p.text3, modifier = Modifier.padding(start = Dim.TextGutter, top = 10.dp))
}

@Composable
private fun CheckRow(i: SelfCheck.Item) {
  val p = LocalPal.current
  val tone = when (i.state) {
    SelfCheck.OK -> p.success
    SelfCheck.WARN -> p.warn
    SelfCheck.FAIL -> p.danger
    else -> p.text3
  }
  Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    T(SelfCheck.MARK[i.state], 13, tone, FontWeight.SemiBold, maxLines = 1, lineHeight = 20, modifier = Modifier.width(32.dp))
    Column(Modifier.weight(1f)) {
      T(i.name, 14, p.text, FontWeight.Medium, lineHeight = 20)
      T(i.detail, 12, p.text2, lineHeight = 18)
      if (i.more.isNotEmpty()) T(i.more.trimEnd(), 10, p.text2, mono = true, lineHeight = 15, modifier = Modifier.padding(top = 6.dp))
    }
  }
}
