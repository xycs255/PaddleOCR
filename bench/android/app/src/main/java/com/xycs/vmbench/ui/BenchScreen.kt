package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

// 机制测试（开发者选项 › 测试）：比较手机上原生的系统调用、缺页、进程切换，和虚拟机内核里同样操作的耗时。

@Composable
fun BenchScreen() {
  SubPage(stringResource(R.string.setting_dev_bench), stringResource(R.string.setting_dev_bench_sub)) {
    item("run") { LiveTick { BenchRun() } }
    item("result") { LiveTick { BenchResult() } }
  }
}

/** 现在的测试输出（复制 / 分享用）；输出不大，直接取 */
private fun benchText(): String = synchronized(engine.benchLog) { engine.benchLog.toString() }

/** 两个开始 + 停止；能不能点跟着引擎走 */
@Composable
private fun BenchRun() {
  val e = engine
  val busy = e.benchBusy
  val vmOn = e.running() || e.busy
  Column {
    GlassGroup {
      GlassRow(stringResource(R.string.setting_t_phone), sub = stringResource(if (busy) R.string.setting_dev_testing else R.string.setting_bench_min), enabled = !busy, onClick = { e.runBench(false) })
      GlassRow(
        stringResource(R.string.setting_bench_vm), sub = stringResource(if (vmOn) R.string.setting_dev_running_vm else if (busy) R.string.setting_dev_testing else R.string.setting_bench_min), enabled = !busy && !vmOn,
        onClick = { e.runBench(true) },
      )
      if (busy) GlassRow(stringResource(R.string.setting_t_stop), arrow = false, onClick = { e.stopBench() })
    }
    if (busy) ProgressBar(null, modifier = Modifier.padding(horizontal = 12.dp).padding(top = 12.dp), desc = stringResource(R.string.setting_dev_testing))
  }
}

@Composable
private fun BenchResult() {
  val log = benchText()
  if (log.isEmpty()) return
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { benchText() }, stringResource(R.string.setting_bench_share) to { benchText() })
    RawBox(log)
  }
}
