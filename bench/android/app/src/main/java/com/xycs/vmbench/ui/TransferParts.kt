package com.xycs.vmbench

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 文件与剪贴板页的下半部分：正在传的那一个（进度、取消）和传输记录。

/** 正在传 / 正在装的那一个；没有就什么都不画 */
@Composable
internal fun TransferRunning() {
  AppState.tick
  val n = Transfers.now ?: return
  val p = LocalPal.current
  val all = engine.jobAll
  val frac = if (all > 0) (engine.jobDone.toFloat() / all).coerceIn(0f, 1f) else null
  var asked by remember(n.id) { mutableStateOf(false) }
  val phase = if (asked) stringResource(R.string.phone_job_cancel) else transferText(n.phase) + (if (frac != null) " ${(frac * 100).toInt()}%" else "")
  GlassCard(gap = 12.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(Modifier.weight(1f)) {
        Txt(shortName(n.name), Ty.Row)
        Txt(if (n.total > 1) stringResource(R.string.phone_tr_of, n.index + 1, n.total, phase) else phase, Ty.Sub, p.grey)
      }
      SmallButton(stringResource(R.string.base_cancel), {
        asked = true
        engine.cancelJob()
      }, enabled = !asked && engine.jobCancelable)
    }
    ProgressBar(frac, desc = phase)
  }
}

@Composable
internal fun TransferRecords(c: VmConfig) {
  AppState.tick
  var cleared by remember { mutableStateOf(0) }  // 清空不经过引擎，自己触发重画
  val list = rememberOff<List<TransferLog.Item>?>(null, c.id, AppState.tick, cleared) { TransferLog.of(c.dir).list() } ?: return
  if (list.isEmpty()) return NoteText(stringResource(R.string.phone_tr_empty))
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    GroupLabel(stringResource(R.string.phone_tr_recent), Modifier.weight(1f))
    if (list.any { it.state != TransferLog.RUN }) TextButton(stringResource(R.string.phone_tr_clear), {
      AppState.confirm(Words.get(R.string.phone_tr_clear_ask), Words.get(R.string.phone_tr_clear_sub), Words.get(R.string.phone_tr_clear)) {
        TransferLog.of(c.dir).clear()
        cleared++
      }
    })
  }
  GlassGroup { list.forEach { RecordRow(it) } }
}

@Composable
private fun RecordRow(i: TransferLog.Item) {
  val (tile, what) = when (i.kind) {
    TransferLog.SEND -> Tile(Ic.SendOut, TileColor.Blue) to R.string.phone_tr_k_send
    TransferLog.FETCH -> Tile(Ic.Download, TileColor.Teal) to R.string.phone_tr_k_fetch
    else -> Tile(Ic.Install, TileColor.Green) to R.string.phone_tr_k_apk
  }
  val mark = when (i.state) {
    TransferLog.RUN -> if (Transfers.now?.id == i.id) R.string.phone_tr_run else R.string.phone_tr_queue
    TransferLog.FAIL -> R.string.phone_tr_fail
    TransferLog.CANCEL -> R.string.phone_tr_canceled
    TransferLog.BROKEN -> R.string.phone_tr_broken
    else -> null
  }
  val sub = listOfNotNull(stringResource(what), if (i.size >= 0) sizeWords(i.size) else null, clock(i.time)).joinToString(" · ")
  GlassRow(
    shortName(i.name), sub = if (i.state == TransferLog.FAIL) sub + "\n" + transferText(i.note) else sub, tile = tile, value = mark?.let { stringResource(it) },
    valueColor = if (i.state == TransferLog.FAIL) LocalPal.current.ink else null, onClick = { openRecord(i) },
  )
}

/** 点一条记录：取回来的可以打开、分享，其余的看完整名字和说明 */
private fun openRecord(i: TransferLog.Item) {
  val note = transferText(i.note)
  if (i.state != TransferLog.OK || i.uri.isEmpty()) {
    AppState.alert(i.name, note.ifEmpty { Words.get(if (i.state == TransferLog.RUN) R.string.phone_tr_run else R.string.phone_tr_not_done) })
    return
  }
  AppState.sheet = SheetSpec(shortName(i.name)) { close ->
    fun act(share: Boolean) {
      close()
      val uri = Uri.parse(i.uri)
      if (!stillThere(uri)) AppState.host.toast(Words.get(R.string.phone_tr_moved))
      else if (share) AppState.host.shareFile(uri, Words.get(R.string.phone_tr_share_file), i.mime)
      else view(uri, i.mime)
    }
    if (note.isNotEmpty()) Txt(note, Ty.Value, LocalPal.current.grey, Modifier.padding(start = 4.dp, bottom = 8.dp))
    GlassRow(stringResource(R.string.phone_tr_view), tile = Tile(Ic.ExternalLink, TileColor.Blue), onClick = { act(false) })
    GlassRow(stringResource(R.string.phone_tr_share), tile = Tile(Ic.Share, TileColor.Teal), onClick = { act(true) })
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
    AppState.host.toast(Words.get(R.string.phone_tr_no_app))
  }
}

/** 太长的名字掐掉中间：开头和扩展名都看得到 */
internal fun shortName(s: String): String = if (s.length <= 40) s else s.take(24).trimEnd() + "…" + s.takeLast(13).trimStart()

/** 不到 1 KB 的写字节数（sizeText 会写成 0 KB，看着像空的） */
internal fun sizeWords(n: Long): String = if (n < 1024) Words.get(R.string.phone_bytes, n.toInt()) else VmStore.sizeText(n)

/** 今天的写几点几分，早的带日期 */
internal fun clock(t: Long): String {
  val day = SimpleDateFormat("yyyyMMdd", Locale.ROOT)
  val same = day.format(Date(t)) == day.format(Date())
  return SimpleDateFormat(if (same) "HH:mm" else "MM-dd HH:mm", Locale.ROOT).format(Date(t))
}
