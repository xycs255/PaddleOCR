package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** 正在做的后台活现在到哪一步了（比如「正在校验」，R.string 的编号）；做活的代码自己设、做完自己清 */
var jobNote by mutableStateOf<Int?>(null)

/**
 * 引擎正在做的后台活（engine.runJob）的进度卡：在做什么、百分比、取消。没有活时什么都不画，哪个页面都能直接放。
 * 拿不到总量（jobAll = 0）时进度条来回扫、不写百分比。
 */
@Composable
fun JobCard(modifier: Modifier = Modifier) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val what = e.job ?: return
  val all = e.jobAll
  val f = if (all > 0) (e.jobDone.toFloat() / all).coerceIn(0f, 1f) else null
  var canceling by remember(what) { mutableStateOf(false) }
  val name = jobText(what)
  GlassCard(modifier) {
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt(name, Ty.Row, modifier = Modifier.weight(1f))
      if (f != null) Txt("${(f * 100).toInt()}%", Ty.Value, p.grey, maxLines = 1)
    }
    ProgressBar(f, desc = stringResource(R.string.phone_job_desc, name))
    Row(Modifier.padding(top = 6.dp).heightIn(min = Dim.Touch), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt(if (canceling) stringResource(R.string.phone_job_cancel) else stringResource(jobNote ?: R.string.phone_job_note), Ty.Sub, p.grey, modifier = Modifier.weight(1f))
      if (e.jobCancelable && !canceling) SmallButton(stringResource(R.string.base_cancel), {
        canceling = true
        engine.cancelJob()
      })
    }
  }
}
