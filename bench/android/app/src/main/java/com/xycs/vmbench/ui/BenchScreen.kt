package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

// 机制测试：比较手机上原生的系统调用、缺页、进程切换，和虚拟机内核里同样操作的耗时。
// 样稿没有这一页（实验室「开发者」里的「机制测试」进来），只换成新的组件和控制台的样子；runBench / stopBench / benchLog / benchBusy 的逻辑不变。

@Composable
fun BenchScreen() {
  AppPage(
    header = {
      BackHeader("机制测试", trailing = {
        CircleIconButton(Ic.Copy, "复制测试结果", { AppState.host.copy(benchText()) })
        Spacer(Modifier.width(8.dp))
        CircleIconButton(Ic.Share, "分享测试结果", { AppState.host.share(benchText(), "分享测试结果") })
      })
    },
  ) {
    item("intro") {
      Callout(
        "比较手机上原生的系统调用、缺页、进程切换，和虚拟机内核里同样的操作要多久。各约 1 分钟，期间别操作。",
        Tone.Accent, Ic.Info, CalloutStyle.NoteCard,
      )
    }
    item("run") { Box(Modifier.padding(top = 12.dp)) { BenchRunCard() } }
    item("result") { BenchResult() }
  }
}

/** 现在的测试输出（复制 / 分享用）；输出不大，直接取 */
private fun benchText(): String = synchronized(engine.benchLog) { engine.benchLog.toString() }

/** 两个开始 + 停止；按钮的可用状态跟着引擎走（读 tick，只重画这一块） */
@Composable
private fun BenchRunCard() {
  AppState.tick
  val e = engine
  val busy = e.benchBusy
  ListGroup {
    ListRow(
      "手机上", if (busy) "测着……" else "直接在手机上跑", value = "开始", chevron = true, enabled = !busy,
      leading = { IconTile(Ic.Phone, Tone.Neutral, 40.dp, 13.dp) },
      divider = true, dividerInset = 72.dp, minHeight = 64.dp,
      onClick = { e.runBench(false) },
    )
    ListRow(
      "虚拟机内核里", if (e.running() || e.busy) "先关掉正在运行的虚拟手机" else "起一个只有测试程序的小内核", value = "开始", chevron = true,
      enabled = !busy && !e.running() && !e.busy,
      leading = { IconTile(Ic.Chip, Tone.Neutral, 40.dp, 13.dp) },
      divider = busy, dividerInset = 72.dp, minHeight = 64.dp,
      onClick = { e.runBench(true) },
    )
    if (busy) {
      ListRow(
        "停止", danger = true, divider = false, minHeight = 56.dp,
        leading = { IconTile(Ic.Stop, Tone.Danger, 40.dp, 13.dp) },
        onClick = { e.stopBench() },
      )
    }
  }
  if (busy) Box(Modifier.padding(horizontal = Dim.TextGutter).padding(top = 12.dp)) { ProgressBar(null) }
}

/** 结果：等宽字的控制台框（太宽的行横向滑动） */
@Composable
private fun BenchResult() {
  AppState.tick
  val p = LocalPal.current
  val log = benchText()
  if (log.isEmpty()) return
  Column {
    SectionLabel("结果")
    val shape = RoundedCornerShape(Dim.R20)
    Box(
      Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().clip(shape).background(p.console).border(1.dp, p.consoleBorder, shape)
        .horizontalScroll(rememberScrollState()).padding(14.dp),
    ) {
      T(log, 11, p.consoleText, mono = true, lineHeight = 16)
    }
  }
}
