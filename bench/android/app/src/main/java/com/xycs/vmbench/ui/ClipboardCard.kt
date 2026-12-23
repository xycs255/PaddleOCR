package com.xycs.vmbench

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** 剪贴板同步（传输页里的一张卡）：开关记在这台的设置里，开着机时马上生效；下面是助手的真实状态 */
@Composable
internal fun ClipboardCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val on = c.clipSync
  val src = remember { MutableInteractionSource() }
  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R28) {
    Row(
      Modifier.fillMaxWidth().toggleable(on, src, null, true, Role.Switch) { e.setClipSync(c, it) },
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconTile(Ic.Clipboard, if (on) Tone.Accent else Tone.Neutral, 40.dp, 13.dp)
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f)) {
        T("剪贴板同步", 16, p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 22)
        T("两边复制的文字自动互通，图片和文件不传", 12, p.text2, lineHeight = 17)
      }
      Spacer(Modifier.width(12.dp))
      AppSwitch(on, null)
    }
    T("手机上复制的内容（包括密码）也会进虚拟机。", 12, Tone.Warn.fg(p), lineHeight = 17, modifier = Modifier.padding(top = 12.dp))
    if (!on) return@AppCard
    val clip = e.clip
    val here = e.isRunning(c) && e.booted()
    if (here && clip.state == GuestClip.FAILED) {
      Callout("剪贴板助手没起来：${clip.why ?: "原因不明"}", Tone.Danger, Ic.Warn, action = "重试" to { e.clip.start() }, modifier = Modifier.padding(top = 10.dp))
      return@AppCard
    }
    T(
      when {
        !here -> "虚拟机开好后自动连上。"
        clip.state == GuestClip.ON -> "已连通。手机只让前台的 App 读剪贴板：在手机上复制后，回到这个 App 才会传进虚拟机。"
        else -> "正在虚拟机里启动助手……" + (clip.why?.let { "（$it）" } ?: "")
      },
      12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 6.dp),
    )
    val note = clip.note
    if (here && note != null) T(
      "最近一次（" + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(clip.noteAt)) + "）：" + note,
      12, if (clip.noteBad) Tone.Warn.fg(p) else p.text2, lineHeight = 17, modifier = Modifier.padding(top = 4.dp),
    )
  }
}
