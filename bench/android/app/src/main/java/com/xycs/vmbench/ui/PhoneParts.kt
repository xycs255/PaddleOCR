package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

// 虚拟机那几页（详情、开机中、开机失败、画面上的工具）一起用的零件：手机图旁边放字、一条提醒、圆形工具、三格统计。

/**
 * 手机图在左、字和按钮在右。字大、屏幕窄时图缩小；below = 右边放不下的按钮，这时挪到下面排成整行
 */
@Composable
internal fun PhoneBeside(width: Dp, center: Boolean, picture: @Composable (Dp) -> Unit, below: (@Composable () -> Unit)?, info: @Composable ColumnScope.() -> Unit) {
  val fs = LocalDensity.current.fontScale
  BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(top = 8.dp, bottom = 8.dp)) {
    val stack = bigText() || maxWidth < 300.dp
    val pw = (maxWidth - 22.dp - 180.dp * fs).coerceIn(minOf(88.dp, width), width)
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
      Row(horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = if (center) Alignment.CenterVertically else Alignment.Top) {
        picture(pw)
        Column(Modifier.weight(1f).then(if (center) Modifier else Modifier.heightIn(min = pw * PHONE_RATIO)), verticalArrangement = if (center || stack) Arrangement.Top else Arrangement.SpaceBetween) {
          if (center) info() else Column(Modifier.padding(top = 8.dp)) { info() }
          if (!stack && below != null) below()
        }
      }
      if (stack && below != null) below()
    }
  }
}

/** 一条提醒：图标 + 一句 +（灰字一句）+ 小按钮。第一个是主要的那个，写在右边 */
@Composable
internal fun Notice(title: String, sub: String? = null, icon: ImageVector = Ic.Info, modifier: Modifier = Modifier, actions: List<Pair<String, () -> Unit>> = emptyList()) {
  val p = LocalPal.current
  GlassCard(modifier, gap = 12.dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
      AppIcon(icon, null, p.ink, 22.dp)
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Row)
        if (sub != null) Txt(sub, Ty.Sub, p.grey)
      }
      if (actions.size == 1 && !bigText()) SmallButton(actions[0].first, actions[0].second)
    }
    if (actions.size > 1) Two(bigText(), { m -> SmallButton(actions[1].first, actions[1].second, m) }, { m -> SmallButton(actions[0].first, actions[0].second, m) })
    else if (actions.size == 1 && bigText()) SmallButton(actions[0].first, actions[0].second, Modifier.fillMaxWidth())
  }
}

/** 圆形工具：42 的圆 + 下面一行字，整格能点（高 74）。on = 正在用（录屏中）；again = 点不了 */
@Composable
internal fun ToolCell(icon: ImageVector, text: String, onClick: () -> Unit, modifier: Modifier = Modifier, on: Boolean = false, enabled: Boolean = true) {
  val p = LocalPal.current
  Column(
    modifier.heightIn(min = 74.dp).tap(onClick, enabled, ring = 18.dp).padding(horizontal = 2.dp, vertical = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
  ) {
    Box(Modifier.size(42.dp).clip(CircleShape).background(if (on) p.accent else p.track), contentAlignment = Alignment.Center) {
      AppIcon(icon, null, if (on) p.onAccent else if (enabled) p.ink else p.grey, 22.dp)
    }
    Txt(text, if (Words.zh()) Ty.Sub else TOOL_EN, if (enabled) p.ink else p.grey, align = TextAlign.Center)
  }
}

/** 英文长一截：小一号，一行五个时「Screenshot」不从中间断开 */
private val TOOL_EN = Ts(12, 16, FontWeight.Normal)

/** 工具排成格子；字大、窄的时候一行少放几个 */
@Composable
internal fun ToolGrid(cols: Int, cells: List<@Composable (Modifier) -> Unit>, modifier: Modifier = Modifier) = BoxWithConstraints(modifier.fillMaxWidth()) {
  val n = (maxWidth / (62.dp * LocalDensity.current.fontScale)).toInt().coerceIn(2, cols).let { fit -> if (fit >= cols) cols else if (cols == 4) 2 else if (cols > 5 && fit >= 5) 5 else minOf(fit, 3) }
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    for (row in cells.chunked(n)) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
      row.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
      repeat(n - row.size) { Spacer(Modifier.weight(1f)) }
    }
  }
}

/** 一格统计：名字、数字 + 小字单位、细条 */
internal class Stat(val name: String, val value: String, val unit: String?, val bar: Float?)

/** 几格统计并排；字大、窄的时候一格一行 */
@Composable
internal fun StatCells(cells: List<Stat>) = BoxWithConstraints(Modifier.fillMaxWidth()) {
  val p = LocalPal.current
  if (bigText() || maxWidth / cells.size < 88.dp) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    for (s in cells) Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(s.name, Ty.Sub, p.grey, Modifier.weight(1f))
        MonoUnit(s.value, s.unit?.let { " $it" }, 20, 12)
      }
      if (s.bar != null) ProgressBar(s.bar)
    }
  } else Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
    for (s in cells) Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
      Txt(s.name, Ty.Sub, p.grey)
      MonoUnit(s.value, s.unit?.let { " $it" }, 20, 12)
      if (s.bar != null) ProgressBar(s.bar, modifier = Modifier.padding(top = 8.dp))
    }
  }
}
