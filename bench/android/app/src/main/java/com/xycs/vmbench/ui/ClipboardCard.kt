package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** 剪贴板同步（传输页里的一组）：开关记在这台的设置里，开着机时马上生效；下面是助手的真实状态 */
@Composable
internal fun ClipboardCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val on = c.clipSync
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("剪贴板")
    ListGroup {
      ToggleRow("剪贴板同步", "两边复制的文字自动互通，图片和文件不传。手机上复制的内容（包括密码）也会进虚拟机",
        on, { e.setClipSync(c, it) }, leading = Ic.Clipboard, divider = false, on = "共享", off = "不共享")
    }
    if (!on) return@Column
    val clip = e.clip
    val here = e.isRunning(c) && e.booted()
    if (here && clip.state == GuestClip.FAILED) {
      Callout("剪贴板助手没起来：${clip.why ?: "原因不明"}", Tone.Danger, Ic.Warn, CalloutStyle.Box, action = "重试" to { e.clip.start() }, modifier = Modifier.padding(top = 8.dp))
      return@Column
    }
    Txt(
      when {
        !here -> "虚拟机开好后自动连上。"
        clip.state == GuestClip.ON -> "已连通。手机只让前台的 App 读剪贴板：在手机上复制后，回到这个 App 才会传进虚拟机。"
        else -> "正在虚拟机里启动助手……" + (clip.why?.let { "（$it）" } ?: "")
      },
      Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp),
    )
    val note = clip.note
    if (here && note != null) Txt(
      "最近一次（" + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(clip.noteAt)) + "）：" + note,
      Ty.Small, if (clip.noteBad) p.ink else p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp),
    )
  }
}
