package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// 小窗（S12，以后）：功能还没做。这一页只是把「以后会有什么」说清楚：一张说明卡 + 「以后」徽章，没有任何能点的控制、
// 也不画假的小窗（样稿里那个浮在桌面上的小窗是示意）。

@Composable
fun FloatingScreen(c: VmConfig) {
  val p = LocalPal.current
  AppPage(header = { BackHeader("小窗", badge = "以后") }) {
    item("floating") {
      AppCard(modifier = Modifier.padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          T("小窗：边用手机边开着虚拟机", 15, p.text, FontWeight.SemiBold, lineHeight = 20, modifier = Modifier.weight(1f, fill = false))
          Badge("以后", height = 18.dp)
        }
        T(
          "拖标题栏移动，拖右下角改大小；点展开回到全屏。关掉小窗不会关机，虚拟机继续在后台跑。",
          13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 6.dp),
        )
        T("现在还不能用。要看「${c.name}」的画面，请回到它的详情页点进画面。", 12, p.text3, lineHeight = 18, modifier = Modifier.padding(top = 10.dp))
      }
    }
  }
}
