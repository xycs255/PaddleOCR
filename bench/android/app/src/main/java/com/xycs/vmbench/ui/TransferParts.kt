package com.xycs.vmbench

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 传输页的下半部分：正在传的那一个（进度、取消）和传输记录。

/** 正在传 / 正在装的那一个；没有就什么都不画 */
@Composable
internal fun TransferRunning() {
  AppState.tick
  val n = Transfers.now ?: return
  val p = LocalPal.current
  val all = engine.jobAll
  val frac = if (all > 0) (engine.jobDone.toFloat() / all).coerceIn(0f, 1f) else null
  var asked by remember(n.id) { mutableStateOf(false) }
  AppCard(Modifier.padding(top = 12.dp), radius = Dim.R24, padding = androidx.compose.foundation.layout.PaddingValues(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 16.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
        T((if (n.total > 1) "第 ${n.index + 1}/${n.total} 个：" else "") + shortName(n.name), 15, p.text, FontWeight.SemiBold, maxLines = 2)
        T(if (asked) "正在取消…" else n.phase + (if (frac != null) " ${(frac * 100).toInt()}%" else ""), 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
      }
      LinkButton("取消", {
        asked = true
        engine.cancelJob()
      }, enabled = !asked && engine.jobCancelable)
    }
    ProgressBar(frac, modifier = Modifier.padding(top = 8.dp, end = 10.dp), desc = n.phase)
  }
}

@Composable
internal fun TransferRecords(c: VmConfig) {
  AppState.tick
  var cleared by remember { mutableStateOf(0) }  // 清空不经过引擎，自己触发重画
  val log = TransferLog.of(c.dir)
  val list = remember(AppState.tick, cleared) { log.list() }
  SectionLabel("最近") {
    if (list.any { it.state != TransferLog.RUN }) LinkButton("清空", {
      AppState.confirm("清空传输记录？", "只删记录，传过的文件都留着。", "清空") {
        log.clear()
        cleared++
      }
    }, size = 13)
  }
  if (list.isEmpty()) {
    AppCard(radius = Dim.R28) {
      T("还没有传输记录", 14, LocalPal.current.text2, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center, lineHeight = 22)
      T("传输的文件会出现在这里", 12, LocalPal.current.text3, modifier = Modifier.fillMaxWidth().padding(top = 2.dp), align = TextAlign.Center)
    }
    return
  }
  ListGroup { list.forEachIndexed { i, it -> RecordRow(it, i < list.lastIndex) } }
}

@Composable
private fun RecordRow(i: TransferLog.Item, divider: Boolean) {
  val (icon, what) = when (i.kind) {
    TransferLog.SEND -> Ic.Upload to "发到虚拟机"
    TransferLog.FETCH -> Ic.Download to "取回手机"
    else -> Ic.Apk to "装 APK"
  }
  val mark = when (i.state) {
    TransferLog.RUN -> (if (Transfers.now?.id == i.id) "进行中" else "排队") to Tone.Accent
    TransferLog.FAIL -> "失败" to Tone.Danger
    TransferLog.CANCEL -> "已取消" to Tone.Neutral
    TransferLog.BROKEN -> "中断" to Tone.Warn
    else -> null
  }
  val sub = what + (if (i.size >= 0) " · " + sizeWords(i.size) else "") + " · " + clock(i.time)
  ListRow(
    shortName(i.name), sub = if (i.state == TransferLog.FAIL) sub + "\n" + i.note else sub,
    leading = { IconTile(icon, if (i.state == TransferLog.OK) Tone.Success else Tone.Neutral, 36.dp, 12.dp) },
    trailing = if (mark == null) null else ({ Badge(mark.first, mark.second) }),
    divider = divider, dividerInset = 68.dp, minHeight = 64.dp, onClick = { openRecord(i) },
  )
}

/** 点一条记录：取回来的可以打开、分享，其余的看完整名字和说明 */
private fun openRecord(i: TransferLog.Item) {
  if (i.state != TransferLog.OK || i.uri.isEmpty()) {
    AppState.alert(i.name, if (i.note.isNotEmpty()) i.note else if (i.state == TransferLog.RUN) "还没做完" else "没做完就停下了")
    return
  }
  AppState.choose(i.name + "\n" + i.note, listOf("打开", "分享"), -1) { k ->
    val uri = Uri.parse(i.uri)
    if (!stillThere(uri)) AppState.host.toast("找不到它了：可能已经在手机上删掉或移走了")
    else if (k == 1) AppState.host.shareFile(uri, "分享文件", i.mime)
    else view(uri, i.mime)
  }
}

private fun stillThere(uri: Uri): Boolean = try {
  store.ctx.contentResolver.openAssetFileDescriptor(uri, "r").use { it != null }
} catch (e: Exception) {
  false
}

private fun view(uri: Uri, mime: String) {
  try {
    store.ctx.startActivity(
      Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
    )
  } catch (e: Exception) {  // 没有哪个 App 认这种文件（.tar 就常这样）
    AppState.host.toast("手机上没有能打开它的 App，可以用「分享」发给别的 App")
  }
}

/** 太长的名字掐掉中间：开头和扩展名都看得到 */
internal fun shortName(s: String): String = if (s.length <= 40) s else s.take(24).trimEnd() + "…" + s.takeLast(13).trimStart()

/** 不到 1 KB 的写字节数（sizeText 会写成 0 KB，看着像空的） */
internal fun sizeWords(n: Long): String = if (n < 1024) "$n 字节" else VmStore.sizeText(n)

/** 今天的写几点几分，早的带日期 */
internal fun clock(t: Long): String {
  val day = SimpleDateFormat("yyyyMMdd", Locale.ROOT)
  val same = day.format(Date(t)) == day.format(Date())
  return SimpleDateFormat(if (same) "HH:mm" else "MM-dd HH:mm", Locale.ROOT).format(Date(t))
}
