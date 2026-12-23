package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// 文件与剪贴板（样稿 S22）：发到虚拟机、从虚拟机取回（GuestFilesScreen）、装 APK、传输记录（TransferParts）。
// 做事的部分在 Transfers。两边共用的文件夹没有做，页面上直说。

@Composable
fun TransferScreen(c: VmConfig) {
  AppPage(header = { BackHeader("文件与剪贴板") }) {
    item("tiles") { TransferTiles(c) }
    item("apk") { InstallRow(c) }
    item("run") { TransferRunning() }
    item("clip") { ClipboardCard() }
    item("share") {
      Callout(
        "两边没有共用的文件夹：发过去、取回来都是各存一份，之后改了一边，另一边不会跟着变。",
        Tone.Neutral, Ic.Info, CalloutStyle.NoteCard, highlight = "没有共用的文件夹", modifier = Modifier.padding(top = 12.dp),
      )
    }
    item("recent") { TransferRecords(c) }
  }
}

/** 这台开好了没（读 tick，只重画用到它的那一小块） */
@Composable
private fun liveNow(c: VmConfig): Boolean {
  AppState.tick
  return engine.isRunning(c) && engine.booted()
}

/** 这台没开好就提示，开好了才做 */
private fun whenLive(c: VmConfig, act: () -> Unit) {
  if (engine.isRunning(c) && engine.booted()) act() else AppState.host.toast("先把这台开机，等安卓启动完成")
}

/** 两个大块：发到虚拟机 / 从虚拟机取回 */
@Composable
private fun TransferTiles(c: VmConfig) {
  val p = LocalPal.current
  val live = liveNow(c)
  Row(Modifier.padding(start = Dim.Gutter, end = Dim.Gutter, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    BigTile(Ic.Upload, "发到虚拟机", if (live) "放进它的 Download" else "先开机", p.accent, p.onAccent, p.onAccent, if (p.dark) p.accentText else p.accent) {
      whenLive(c) { sendFileToVm() }
    }
    BigTile(Ic.Download, "从虚拟机取回", if (live) "存到手机的 Download" else "先开机", p.card, p.text, p.card2, p.text) {
      whenLive(c) { AppState.go(Route.GuestFiles(c.id)) }
    }
  }
}

@Composable
private fun RowScope.BigTile(icon: ImageVector, title: String, sub: String, bg: Color, fg: Color, iconBg: Color, iconFg: Color, onClick: () -> Unit) {
  Column(
    Modifier.weight(1f).height(140.dp).tap(onClick, true, Role.Button)
      .clip(RoundedCornerShape(Dim.R28)).background(bg).padding(18.dp),
  ) {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(iconBg), contentAlignment = Alignment.Center) {
      AppIcon(icon, null, iconFg, 24.dp)
    }
    Spacer(Modifier.weight(1f))
    T(title, 16, fg, FontWeight.Bold, maxLines = 1, lineHeight = 22)
    T(sub, 12, fg.copy(alpha = 0.8f), maxLines = 1, lineHeight = 16, modifier = Modifier.padding(top = 4.dp))
  }
}

@Composable
private fun InstallRow(c: VmConfig) {
  AppState.tick
  ListGroup(Modifier.padding(top = 12.dp)) {
    ListRow(
      "装 APK", sub = "可以多选，也认 .apks、.xapk、.apkm",
      value = if (engine.importing && engine.isRunning(c)) "安装中" else null,
      leading = { IconTile(Ic.Apk, Tone.Accent, 40.dp, 13.dp) }, chevron = true, divider = false, minHeight = 68.dp,
      onClick = { whenLive(c) { importApk() } },
    )
  }
}

/** 剪贴板同步：以后（开关不能动，没有「上次同步」） */
@Composable
private fun ClipboardCard() {
  val p = LocalPal.current
  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R28) {
    Row(Modifier.fillMaxWidth().alpha(0.75f).semantics { disabled() }, verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Clipboard, Tone.Neutral, 40.dp, 13.dp)
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          T("剪贴板同步", 16, p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 22, modifier = Modifier.weight(1f, fill = false))
          Spacer(Modifier.width(8.dp))
          Badge("以后")
        }
        T("两边复制的文字自动互通", 12, p.text2, lineHeight = 16)
      }
      Spacer(Modifier.width(12.dp))
      AppSwitch(false, null, enabled = false)
    }
  }
}
