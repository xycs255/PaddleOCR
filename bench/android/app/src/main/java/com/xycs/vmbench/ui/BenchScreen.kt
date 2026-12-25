package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 机制测试（开发者选项 → 测试）：比较手机上原生的系统调用、缺页、进程切换，和虚拟机内核里同样操作的耗时。

@Composable
fun BenchScreen() {
  AppPage(
    header = {
      BackHeader("机制测试", trailing = {
        CircleIconButton(Ic.Copy, "复制测试结果", { AppState.host.copy(benchText()) })
        CircleIconButton(Ic.Share, "分享测试结果", { AppState.host.share(benchText(), "分享测试结果") })
      })
    },
  ) {
    item("intro") {
      Txt("比较手机上原生的系统调用、缺页、进程切换，和虚拟机内核里同样的操作要多久。各约 1 分钟，期间别操作。",
        Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 4.dp))
    }
    item("run") { Column(Modifier.fillMaxWidth()) { BenchRun() } }
    item("result") { BenchResult() }
  }
}

/** 现在的测试输出（复制 / 分享用）；输出不大，直接取 */
private fun benchText(): String = synchronized(engine.benchLog) { engine.benchLog.toString() }

/** 两个开始 + 停止；能不能点跟着引擎走（读 tick，只重画这一块） */
@Composable
private fun BenchRun() {
  AppState.tick
  val e = engine
  val busy = e.benchBusy
  val vmOn = e.running() || e.busy
  ListGroup {
    ListRow(
      "手机上", if (busy) "测着……" else "直接在手机上跑", value = if (busy) null else "开始", chevron = true, enabled = !busy,
      icon = Ic.Phone, onClick = { e.runBench(false) },
    )
    ListRow(
      "虚拟机内核里", if (vmOn) "先关掉正在运行的虚拟手机" else "起一个只有测试程序的小内核", value = if (vmOn) "先关机" else if (busy) null else "开始", chevron = true,
      enabled = !busy && !vmOn, icon = Ic.Chip, divider = busy, onClick = { e.runBench(true) },
    )
    if (busy) ListRow("停止", danger = true, divider = false, icon = Ic.Stop, onClick = { e.stopBench() })
  }
  if (busy) ProgressBar(null, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp), desc = "正在测")
}

@Composable
private fun BenchResult() {
  AppState.tick
  val log = benchText()
  if (log.isEmpty()) return
  Column {
    SectionLabel("结果")
    RawBox(log, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp))
  }
}
