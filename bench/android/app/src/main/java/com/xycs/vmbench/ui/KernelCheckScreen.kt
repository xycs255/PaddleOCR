package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 内核能力：开一次很短的虚拟机，看内核缺哪些安卓 10–17 要用的东西。做事的部分在 KernelCheck。

@Composable
internal fun KernelCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(KernelCheck.TITLE) }) {
    item("run") { KernelRunCard(c) }
    item("result") { KernelResult(c) }
  }
}

@Composable
private fun KernelRunCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  AppCard(Modifier.padding(top = 4.dp), radius = Dim.R28, padding = PaddingValues(20.dp)) {
    if (e.kernelCheckBusy) {
      T(if (e.jobAll > 0) "第 ${e.jobDone} 项，共 ${e.jobAll} 项" else "正在开测试内核", 16, p.text, FontWeight.SemiBold)
      ProgressBar(if (e.jobAll > 0) (e.jobDone.toFloat() / e.jobAll).coerceIn(0f, 1f) else null, modifier = Modifier.padding(top = 12.dp), desc = "测试进度")
      T("一般不到一分钟，最多等 3 分钟。", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
      PillButton("取消", { e.cancelJob() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = e.jobCancelable)
      return@AppCard
    }
    T("看内核缺哪些安卓要用的东西", 16, p.text, FontWeight.SemiBold)
    T(
      "开一次很短的虚拟机，把安卓 10–17 要用的内核能力逐项试一遍就关。不进安卓，不碰「${c.name}」的数据，也不改你的设置。",
      13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 6.dp),
    )
    val why = e.cannotCohostCheck(c)
    PillButton("开始测试", { e.kernelCheckRun(c) }, Modifier.fillMaxWidth().padding(top = 16.dp), icon = Ic.Play, enabled = why == null)
    if (why != null) T(why, 12, p.warn, lineHeight = 18, modifier = Modifier.padding(top = 10.dp))
  }
  if (!e.kernelCheckBusy && phantomLimitOff() == false)
    Callout("要先停用子进程限制", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = "去打开" to { AppState.host.openDevSettings() }, modifier = Modifier.padding(top = 10.dp))
}

@Composable
private fun KernelResult(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val busy = e.kernelCheckBusy
  val r by produceState<KernelCheck.Report?>(null, c.id, busy) {
    value = if (busy) null else withContext(Dispatchers.IO) { VmEngine.kernelCheckReport(c) }
  }
  if (busy) return
  val rep = r ?: return
  SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(rep.full() + "\n" + e.deviceLine()) }, size = 13) }
  AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
    rep.lines().forEachIndexed { i, l ->
      if (i == 0) T(l, 15, if (rep.bad()) p.danger else p.text, FontWeight.SemiBold, lineHeight = 22)
      else T(l, 13, p.text, lineHeight = 20, modifier = Modifier.padding(top = 4.dp))
    }
    T("${relTime(rep.time)}，App ${rep.app}，${rep.env}", 12, p.text2, modifier = Modifier.padding(top = 6.dp))
    if (rep.old) T(CohostCheck.OLD, 12, p.warn, modifier = Modifier.padding(top = 4.dp))
    if (rep.kernel.isNotEmpty()) T(rep.kernel.joinToString("\n"), 11, p.text3, mono = true, lineHeight = 15, modifier = Modifier.padding(top = 6.dp))
  }
  for (g in rep.groups()) {
    if (!g.off) {
      KernelMisses(g.title, g.list)
      continue
    }
    // 有意不做的：平时收着，免得看成缺了一堆
    var open by remember(rep) { mutableStateOf(false) }
    KernelMisses("${g.title}（${g.list.size} 项）", if (open) g.list else emptyList()) { LinkButton(if (open) "收起" else "展开", { open = !open }, size = 13) }
  }
  LinkButton("看完整日志", { AppState.go(Route.LogFile(c.id, VmEngine.kernelCheckLog(c).path)) }, modifier = Modifier.padding(horizontal = Dim.Gutter, vertical = 6.dp), size = 13)
}

@Composable
private fun KernelMisses(title: String, l: List<KernelCheck.Miss>, trailing: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  SectionLabel(title, trailing = trailing)
  if (l.isNotEmpty()) AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
    for (m in l) Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
      T(m.what, 14, p.text, lineHeight = 20)
      T("${m.range()} · ${m.id}：${m.err}", 12, p.text2, lineHeight = 18)
    }
  }
}
