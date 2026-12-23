package com.xycs.vmbench

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** 正在做的后台活现在到哪一步了（比如「正在读回来检查」）；做活的代码自己设、做完自己清 */
var jobNote by mutableStateOf<String?>(null)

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
  AppCard(modifier = modifier) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      T("正在$what", 16, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f))
      if (f != null) {
        Spacer(Modifier.width(10.dp))
        T("${(f * 100).toInt()}%", 13, p.accentText, mono = true, maxLines = 1)
      }
    }
    Spacer(Modifier.height(12.dp))
    ProgressBar(f, desc = "${what}进度")
    Row(Modifier.heightIn(min = Dim.Touch), verticalAlignment = Alignment.CenterVertically) {
      T(if (canceling) "正在取消……" else jobNote ?: "可以切到别的 App；做完之前不能开机", 12, p.text2, lineHeight = 17, modifier = Modifier.weight(1f))
      if (e.jobCancelable && !canceling) {
        Spacer(Modifier.width(10.dp))
        ChipButton("取消", {
          canceling = true
          engine.cancelJob()
        })
      }
    }
  }
}
