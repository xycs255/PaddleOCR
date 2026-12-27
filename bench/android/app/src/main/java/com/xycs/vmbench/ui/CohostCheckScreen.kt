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

// 同址逐项测试：每项加速单独开一次很短的虚拟机，列出通过 / 没过的原因和耗时表。做事的部分在 CohostCheck。

@Composable
internal fun CohostCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(CohostCheck.TITLE, who = c.name) }) {
    item("run") { CohostRunCard(c) }
    item("result") { CohostResult(c) }
  }
}

@Composable
private fun CohostRunCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotCohostCheck(c) }
  RunCard(
    "每项加速单独试一遍",
    "一共 ${CohostCheck.STEPS.size} 步，每步开一次很短的虚拟机，只跑一个测试程序就关：先测安全模式和同址模式作对照，再每次只开一项加速，最后全部一起。" +
      "不进安卓，不碰「${c.name}」的数据，也不改你的设置。",
    "开始测试", why,
    if (e.cohostBusy) Running(e.cohostLabel ?: "收尾", jobFrac(), "可以切到别的 App。每步最多等 4 分钟，没过也会接着测下一步。", e.jobCancelable) else null,
  ) { e.cohostCheckRun(c) }
  LimitNote(!e.cohostBusy)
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
    value = if (prep) null else withContext(UiIo.dispatcher) { VmEngine.cohostCheckReport(c) }
  }
  if (prep) return
  val rep = r ?: return
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(rep.full() + "\n" + e.deviceLine()) }, pad = 0.dp) }
    ResultHead(rep.summary(), rep.count(CohostCheck.FAIL) + rep.count(CohostCheck.TIMEOUT) > 0, "${relTime(rep.time)}，App ${rep.app}，${rep.env}", rep.old)
    ListGroup {
      rep.results.forEachIndexed { n, i ->
        val color = when (i.state) {
          CohostCheck.OK -> p.green
          CohostCheck.FAIL, CohostCheck.TIMEOUT -> p.red
          else -> p.grey
        }
        ResultRow(CohostCheck.MARK[i.state], color, i.name(), i.why, i.notes, i.lines.joinToString("\n"), n < rep.results.size - 1,
          if (rep.started(n)) ({ AppState.go(Route.LogFile(c.id, VmEngine.cohostCheckLog(c, n).path)) }) else null)
      }
    }
    rep.table()?.let { t ->
      SectionLabel("耗时")
      Txt("× 是和「基础」比，小于 1 是更快", Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 8.dp))
      RawBox(t.trimEnd(), Modifier.padding(horizontal = Dim.Edge))
    }
    if (rep.allPassed() && !rep.old) AccelStart(c)
    FootNote("点一步能看它的完整日志。「诊断摘要」里也带着这一段。")
  }
}

/** 全过了：一键打开这些加速，用同址模式正常开机。运行模式不是同址的话会一起改，先说清楚 */
@Composable
private fun AccelStart(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>("", c.id, AppState.tick) { e.cannotStart(c) }
  PillButton("用这些加速正常开机", {
    if (RunMode.policy(e.extraArgs().split(" ")).let { it != null && it != "all" }) {
      AppState.host.toast("启动参数里写了 cohost=，先把它去掉")
    } else AppState.confirm(
      "带着加速开机？",
      (if (e.runMode() == 1) "" else "运行模式会改成同址模式。") + "打开 ${RunMode.ACCEL.size} 项同址加速，然后开「${c.name}」。" +
        "测试程序都过了，但一起开着跑安卓只在一加 13（骁龙 8 Elite）上试过：出了问题会自动关掉加速，下次开机不带。", "开机",
    ) {
      e.quickSettled()
      e.setRunMode(1)
      e.setAccel(true, RunMode.ACCEL.map { it.pref })
      e.clearGuard(c)
      startVm(c)
    }
  }, Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp).fillMaxWidth(), PillKind.Secondary, enabled = why == null)
}
