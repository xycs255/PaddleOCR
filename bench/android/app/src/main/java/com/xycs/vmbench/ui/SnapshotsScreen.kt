package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 这台的「快照」（S16，以后）：整页是占位。没有快照列表、没有大小、没有时间线，按钮是灰的，不装任何数据。

@Composable
fun SnapshotsScreen(c: VmConfig) {
  val p = LocalPal.current
  AppPage(header = { BackHeader("快照", badge = "以后") }) {
    item("sub") {
      T("${c.name} · 这个功能还没做", 13, p.text2, modifier = Modifier.padding(horizontal = Dim.TextGutter), maxLines = 1)
    }
    // 拍快照：按钮是灰的，点不动
    item("act") {
      AppCard(modifier = Modifier.padding(top = 14.dp), padding = PaddingValues(20.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          PillButton("拍个快照", {}, Modifier.fillMaxWidth(), icon = Ic.Camera, enabled = false)
          T("以后：关机状态下几秒完成", 12, p.text2, align = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
      }
    }
    // 说明：快照以后是什么、现在能怎么办
    item("what") {
      AppCard(modifier = Modifier.padding(top = 12.dp), padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          IconTile(Ic.Database, Tone.Success, 36.dp, 12.dp)
          Spacer(Modifier.width(12.dp))
          Column(Modifier.weight(1f)) {
            T("以后的快照只存改过的部分", 15, p.text, FontWeight.SemiBold)
            T("预计比每次整台复制省很多空间", 12, p.text2, lineHeight = 18, modifier = Modifier.padding(top = 2.dp))
          }
        }
        T(
          "以后可以在换系统、恢复出厂、刷模块之前拍一个，装坏了一键回到那个时候。现在还没有这个功能；想先留一份，可以用「设置」里的「复制一台」。",
          13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 14.dp),
        )
        LinkButton("去复制一台", { AppState.replaceTop(Route.VmSettings(c.id)) }, modifier = Modifier.padding(top = 4.dp))
      }
    }
  }
}
