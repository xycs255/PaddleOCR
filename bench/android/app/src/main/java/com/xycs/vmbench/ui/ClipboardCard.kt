package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** 共享剪贴板（文件与剪贴板页里的一组）：开关记在这台的设置里，开着机时马上生效；下面是助手的真实状态 */
@Composable
internal fun ClipboardCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val on = c.clipSync
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    GlassGroup { SwitchRow(stringResource(R.string.phone_clip), on, { e.setClipSync(c, it) }, sub = stringResource(R.string.phone_clip_sub), tile = Tile(Ic.Clipboard, TileColor.Indigo)) }
    if (!on) return@Column
    val clip = e.clip
    val here = e.isRunning(c) && e.booted()
    if (here && clip.state == GuestClip.FAILED) {
      Notice(stringResource(R.string.phone_clip_bad), null, Ic.Warn, actions = listOf(stringResource(R.string.phone_clip_retry) to { e.clip.start() }))
      return@Column
    }
    NoteText(stringResource(if (!here) R.string.phone_clip_wait else if (clip.state == GuestClip.ON) R.string.phone_clip_on else R.string.phone_clip_start))
    val note = clip.note
    if (here && note != null) NoteText(stringResource(R.string.phone_clip_last, clock(clip.noteAt), clipText(note)))
  }
}
