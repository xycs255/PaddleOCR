package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 虚拟机的「故障排查」（样稿 GTrouble）：把日志分享给开发者、看日志、自检。没开起来的那一页用同一个分享日志的按钮。

@Composable
fun TroubleScreen(c: VmConfig) {
  SubPage(stringResource(R.string.setting_trouble), who = c.name) {
    item("share") {
      GlassCard {
        CardHead(stringResource(R.string.setting_tr_send), stringResource(R.string.setting_tr_send_sub), Tile(Ic.Share, TileColor.Blue))
        Column(Modifier.padding(top = 12.dp, bottom = 14.dp).fillMaxWidth().clip(RoundedCornerShape(Dim.RInner)).background(LocalPal.current.track).padding(horizontal = 14.dp, vertical = 4.dp)) {
          Inside(Ic.Clipboard, stringResource(R.string.setting_tr_digest), stringResource(R.string.setting_tr_digest_sub))
          Inside(Ic.Document, stringResource(R.string.setting_tr_full), stringResource(R.string.setting_tr_full_sub))
        }
        MainButton(stringResource(R.string.setting_log_share), { shareDigestFile(c) }, Modifier.fillMaxWidth(), enabled = !logBusy, busy = if (logBusy) stringResource(R.string.setting_log_busy) else null)
        Txt(stringResource(R.string.setting_tr_also), Ty.Small, LocalPal.current.grey, Modifier.fillMaxWidth().padding(top = 10.dp), align = TextAlign.Center)
      }
    }
    item("rows") { LiveTick { TroubleRows(c) } }
  }
}

/** 里面有什么：一样一行 */
@Composable
private fun Inside(icon: ImageVector, name: String, what: String) {
  val p = LocalPal.current
  val stack = bigText()
  Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 4.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    AppIcon(icon, null, p.accentText, 20.dp)
    Column(Modifier.weight(1f)) {
      Txt(name, Ty.Body)
      if (stack) Txt(what, Ty.Small, p.grey)
    }
    if (!stack) Txt(what, Ty.Small, p.grey)
  }
}

@Composable
private fun TroubleRows(c: VmConfig) {
  val errs = errorBadge(c)
  val live = engine.isRunning(c) && engine.booted()
  GlassGroup {
    GlassRow(
      stringResource(R.string.setting_log), value = if (errs > 0) pluralStringResource(R.plurals.setting_tr_errors, errs, errs) else null, tile = Tile(Ic.Terminal, TileColor.Indigo),
      onClick = { AppState.go(Route.Log(c.id)) },
    )
    GlassRow(
      stringResource(R.string.setting_check), sub = stringResource(R.string.setting_tr_check_sub), value = stringResource(if (live) R.string.setting_tr_check_time else R.string.setting_dev_not_running),
      tile = Tile(Ic.Pulse, TileColor.Green), onClick = { AppState.go(Route.SelfCheck(c.id)) },
    )
  }
}

/** 按钮 + 存在哪、里面可能有什么（没开起来的那一页用） */
@Composable
internal fun ShareLogs(c: VmConfig, kind: PillKind, modifier: Modifier = Modifier) {
  Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val text = stringResource(R.string.setting_log_share)
    val busy = if (logBusy) stringResource(R.string.setting_log_busy) else null
    if (kind == PillKind.Primary) MainButton(text, { shareDigestFile(c) }, Modifier.fillMaxWidth(), busy = busy) else GlassButton(text, { shareDigestFile(c) }, Modifier.fillMaxWidth(), busy = busy)
    NoteText(stringResource(R.string.setting_log_note), center = true)
  }
}

/** 没地方写那句话的（日志页顶上的提示）：先弹出来说一遍 */
internal fun askShareLogs(c: VmConfig) = AppState.confirm(Words.get(R.string.setting_log_ask), Words.get(R.string.setting_log_note), Words.get(R.string.setting_t_share)) { shareDigestFile(c) }
