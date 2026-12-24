package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 同址逐项测试：每项加速单独开一次很短的虚拟机，列出通过 / 没过的原因和耗时表。做事的部分在 CohostCheck。

@Composable
internal fun CohostCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(CohostCheck.TITLE) }) {
    item("run") { CohostRunCard(c) }
    item("result") { CohostResult(c) }
  }
}

@Composable
private fun CohostRunCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  AppCard(Modifier.padding(top = 4.dp), radius = Dim.R28, padding = PaddingValues(20.dp)) {
    if (e.cohostBusy) {
      T(e.cohostLabel ?: "收尾", 16, p.text, FontWeight.SemiBold)
      ProgressBar(if (e.jobAll > 0) (e.jobDone.toFloat() / e.jobAll).coerceIn(0f, 1f) else null, modifier = Modifier.padding(top = 12.dp), desc = "测试进度")
      T("可以切到别的 App。每步最多等 4 分钟，没过也会接着测下一步。", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
      PillButton("取消", { e.cancelJob() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = e.jobCancelable)
      return@AppCard
    }
    T("每项加速单独试一遍", 16, p.text, FontWeight.SemiBold)
    T(
      "一共 ${CohostCheck.STEPS.size} 步，每步开一次很短的虚拟机，只跑一个测试程序就关：先测安全模式和同址模式作对照，再每次只开一项加速，最后全部一起。" +
        "不进安卓，不碰「${c.name}」的数据，也不改你的设置。",
      13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 6.dp),
    )
    val why = e.cannotCohostCheck(c)
    PillButton("开始测试", { e.cohostCheckRun(c) }, Modifier.fillMaxWidth().padding(top = 16.dp), icon = Ic.Play, enabled = why == null)
    if (why != null) T(why, 12, p.warn, lineHeight = 18, modifier = Modifier.padding(top = 10.dp))
  }
  if (!e.cohostBusy && phantomLimitOff() == false)
    Callout("要先停用子进程限制", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = "去打开" to { AppState.host.openDevSettings() }, modifier = Modifier.padding(top = 10.dp))
}

@Composable
private fun CohostResult(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  // 测着的时候每存一次就跟着刷新；这一轮还没存过时盘上是上一轮的，不显示
  val seq = e.cohostSeq
  val prep = e.cohostBusy && seq == 0
  val r by produceState<CohostCheck.Report?>(null, c.id, e.cohostBusy, seq) {
    value = if (prep) null else withContext(Dispatchers.IO) { VmEngine.cohostCheckReport(c) }
  }
  if (prep) return
  val rep = r ?: return
  SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(rep.full() + "\n" + e.deviceLine()) }, size = 13) }
  AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
    val bad = rep.count(CohostCheck.FAIL) + rep.count(CohostCheck.TIMEOUT)
    T(rep.summary(), 15, if (bad > 0) p.danger else p.text, FontWeight.SemiBold)
    T("${relTime(rep.time)}，App ${rep.app}，${rep.env}", 12, p.text2, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
    if (rep.old) T(CohostCheck.OLD, 12, p.warn, modifier = Modifier.padding(bottom = 6.dp))
    rep.results.forEachIndexed { n, i -> CohostRow(c, n, i, rep.started(n)) }
  }
  rep.table()?.let { t ->
    SectionLabel("耗时", "× 是和「基础」比，小于 1 是更快")
    Box(Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.console).horizontalScroll(rememberScrollState()).padding(12.dp)) {
      T(t.trimEnd(), 11, p.consoleText, mono = true, lineHeight = 16)
    }
  }
  if (rep.allPassed() && !rep.old) AccelStart(c)
  T(
    "点一步能看它的完整日志。「诊断摘要」里也带着这一段。",
    12, p.text3, lineHeight = 18, modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 10.dp),
  )
}

/** 全过了：一键打开这些加速，用同址模式正常开机。运行模式不是同址的话会一起改，先说清楚 */
@Composable
private fun AccelStart(c: VmConfig) {
  val e = engine
  Column(Modifier.padding(horizontal = Dim.Gutter).padding(top = 16.dp)) {
    PillButton("用这些加速正常开机", {
      if (RunMode.policy(e.extraArgs().split(" ")).let { it != null && it != "all" }) {
        AppState.host.toast("附加内核参数里写了 cohost=，先把它去掉")
      } else AppState.confirm(
        "带着加速开机？",
        (if (e.runMode() == 1) "" else "运行模式会改成同址模式。") + "打开 ${RunMode.ACCEL.size} 项同址加速，然后开「${c.name}」。" +
          "测试程序都过了，但还没用它们开过安卓：出了问题会自动关掉加速，下次开机不带。", "开机",
      ) {
        e.setRunMode(1)
        e.setAccel(true, RunMode.ACCEL.map { it.pref })
        e.clearGuard(c)
        startVm(c)
      }
    }, Modifier.fillMaxWidth(), PillKind.Tint, Ic.Bolt, enabled = e.cannotStart(c) == null)
  }
}

@Composable
private fun CohostRow(c: VmConfig, n: Int, i: CohostCheck.Result, started: Boolean) {
  val p = LocalPal.current
  val tone = when (i.state) {
    CohostCheck.OK -> p.success
    CohostCheck.FAIL, CohostCheck.TIMEOUT -> p.danger
    else -> p.text3
  }
  val open = if (started) ({ AppState.go(Route.LogFile(c.id, VmEngine.cohostCheckLog(c, n).path)) }) else null
  Row(Modifier.fillMaxWidth().tap(open).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    T(CohostCheck.MARK[i.state], 13, tone, FontWeight.SemiBold, maxLines = 1, lineHeight = 20, modifier = Modifier.width(32.dp))
    Column(Modifier.weight(1f)) {
      T(i.name(), 14, p.text, FontWeight.Medium, lineHeight = 20)
      if (i.why.isNotEmpty()) T(i.why, 12, p.text2, lineHeight = 18)
      for (n in i.notes) T("留意：$n", 12, p.warn, lineHeight = 18)
      if (i.lines.isNotEmpty()) T(i.lines.joinToString("\n"), 11, p.text3, mono = true, lineHeight = 15, modifier = Modifier.padding(top = 4.dp))
    }
  }
}
