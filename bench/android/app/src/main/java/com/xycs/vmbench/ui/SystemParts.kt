package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale

// 系统、下载、导入这几页共用的零件：下载卡、页面中间的大图标 + 名字、「更多」行。

/** 正在下载的一份：版本号 + 名字 + 下了多少，右边两个圆按钮，下面是进度条和要说的一句。fraction = null 是不知道总量 */
@Composable
internal fun FetchCard(
  version: String?, title: String, sub: String, fraction: Float?, modifier: Modifier = Modifier, note: String? = null, onClick: (() -> Unit)? = null,
  onPause: (() -> Unit)? = null, onGo: (() -> Unit)? = null, onCancel: (() -> Unit)? = null,
) {
  val p = LocalPal.current
  val buttons = @Composable {
    if (onPause != null) RoundButton(Ic.Pause, stringResource(R.string.system_pause_x, title), onPause, flat = true)
    if (onGo != null) RoundButton(Ic.Play, stringResource(R.string.system_go_x, title), onGo, flat = true)
    if (onCancel != null) RoundButton(Ic.Close, stringResource(R.string.system_cancel_x, title), onCancel, flat = true)
  }
  val below = bigText()
  GlassCard(modifier, gap = 12.dp, onClick = onClick) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      VersionTile(version)
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Row)
        Txt(sub, Ty.Sub, p.grey)
      }
      if (!below) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
    }
    ProgressBar(fraction, desc = stringResource(R.string.system_progress_x, title))
    if (note != null) Txt(note, Ty.Sub, p.grey)
    if (below && (onPause != null || onGo != null || onCancel != null)) Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
  }
}

/** 详情页、结果页上面：大图标 + 名字 + 一两行灰字 + 胶囊 */
@Composable
internal fun Hero(title: String, sub: String?, icon: @Composable () -> Unit, chip: (@Composable () -> Unit)? = null) {
  Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(top = 6.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    icon()
    Spacer(Modifier.height(14.dp))
    Txt(title, Ty.PhoneName, modifier = Modifier.semantics { heading() }, align = TextAlign.Center)
    if (!sub.isNullOrEmpty()) Txt(sub, Ty.Value, LocalPal.current.grey, Modifier.padding(top = 2.dp), align = TextAlign.Center)
    if (chip != null) Box(Modifier.padding(top = 10.dp)) { chip() }
  }
}

/** 88 的圆，里面一个图标：结果页用。green = 做成了 */
@Composable
internal fun BigDot(icon: ImageVector, green: Boolean) {
  val b = if (green) Brush.linearGradient(listOf(Color(0xFF4CC586), Color(0xFF128A4C))) else Brush.linearGradient(listOf(Color(0xFF9AA5BC), Color(0xFF65708A)))
  Box(Modifier.size(88.dp).clip(CircleShape).background(b), contentAlignment = Alignment.Center) { AppIcon(icon, null, Color.White, 46.dp) }
}

/** 点了就地展开的一行：右边是个数和上下箭头 */
@Composable
internal fun MoreRow(title: String, value: String?, open: Boolean, modifier: Modifier = Modifier, sub: String? = null, onClick: () -> Unit) = GlassRow(
  title, modifier, sub = sub, value = value, onClick = onClick, end = { AppIcon(if (open) Ic.Up else Ic.Down, stringResource(if (open) R.string.system_fold else R.string.system_unfold), LocalPal.current.grey, 16.dp) },
)

/** 「362 / 863 MB」 */
internal fun haveText(done: Long, total: Long): String {
  if (total <= 0) return VmStore.sizeText(done)
  val (a, u) = sizeParts(done)
  val (b, v) = sizeParts(total)
  return if (u == v) "$a / $b $u" else "$a $u / $b $v"
}

/** 「362 / 863 MB · 12.0 MB/s」：速度只算这次连上以后下的 */
internal fun fetchText(done: Long, total: Long, since: Long, from: Long): String {
  val secs = (android.os.SystemClock.elapsedRealtime() - since) / 1000.0
  val have = haveText(done, total)
  return if (since <= 0 || secs <= 1 || done <= from) have
  else Words.get(R.string.base_dot, have, String.format(Locale.ROOT, "%.1f MB/s", (done - from) / 1048576.0 / secs))
}

/** 引擎说的那一步（校验、拆包、导入）：「正在校验 40%」 */
internal fun fetchStep(what: String, done: Long, total: Long): String {
  val s = Words.get(if ("校验" in what) R.string.system_st_check else if ("拆" in what || "解" in what) R.string.system_st_unpack else if ("导入" in what) R.string.system_st_import else R.string.system_st_get)
  return if (total > 0) s + " " + done * 100 / total + "%" else s
}
