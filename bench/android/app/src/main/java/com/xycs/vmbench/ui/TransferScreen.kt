package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 文件与剪贴板（样稿 S22，整页是「以后」）：只有「发到虚拟机」是真的（sendFileToVm，放进虚拟机的 Download）；
// 其余全是不能点的占位，没有示例文件、没有同步状态、没有路径和个数。

@Composable
fun TransferScreen(c: VmConfig) {
  AppPage(header = { BackHeader("文件与剪贴板", badge = "以后") }) {
    item("tiles") { TransferTiles() }
    item("clip") { ClipboardCard() }
    item("share") { SharedFolderCard() }
    item("recent-h") { SectionLabel("最近") }
    item("recent") {
      AppCard(radius = Dim.R28) {
        T("还没有传输记录", 14, LocalPal.current.text2, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center, lineHeight = 22)
        T("传输的文件会出现在这里", 12, LocalPal.current.text3, modifier = Modifier.fillMaxWidth().padding(top = 2.dp), align = TextAlign.Center)
      }
    }
  }
}

/** 两个大块：发到虚拟机（真的）/ 从虚拟机取回（以后） */
@Composable
private fun TransferTiles() {
  val p = LocalPal.current
  Row(Modifier.padding(start = Dim.Gutter, end = Dim.Gutter, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    // 发到虚拟机：虚拟机没开好时点一下只会提示，副标题改成「先开机」
    val booted = LiveBooted()
    Column(
      Modifier.weight(1f).height(140.dp).tap({ sendFileToVm() }, true, Role.Button, "发到虚拟机")
        .clip(RoundedCornerShape(Dim.R28)).background(p.accent).padding(18.dp),
    ) {
      Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(p.onAccent), contentAlignment = Alignment.Center) {
        AppIcon(Ic.Upload, null, if (p.dark) p.accentText else p.accent, 24.dp)
      }
      Spacer(Modifier.weight(1f))
      T("发到虚拟机", 16, p.onAccent, FontWeight.Bold, maxLines = 1, lineHeight = 22)
      T(if (booted) "→ /sdcard/Download" else "先开机", 11, p.onAccent, mono = true, maxLines = 1, lineHeight = 16, modifier = Modifier.padding(top = 4.dp))
    }
    // 从虚拟机取回：以后
    Column(
      Modifier.weight(1f).height(140.dp).alpha(0.6f).semantics { disabled() }
        .clip(RoundedCornerShape(Dim.R28)).background(p.card).padding(18.dp),
    ) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(p.card2), contentAlignment = Alignment.Center) {
          AppIcon(Ic.Download, null, p.text, 24.dp)
        }
        Spacer(Modifier.weight(1f))
        Badge("以后")
      }
      Spacer(Modifier.weight(1f))
      T("从虚拟机取回", 16, p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 22)
      T("存到手机的下载目录", 12, p.text2, maxLines = 1, lineHeight = 16, modifier = Modifier.padding(top = 4.dp))
    }
  }
}

/** 虚拟机开好了没（读 tick，只重画这一小块） */
@Composable
private fun LiveBooted(): Boolean {
  AppState.tick
  return engine.booted()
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

/** 共享文件夹：以后（没有路径、个数、「打开」按钮） */
@Composable
private fun SharedFolderCard() {
  val p = LocalPal.current
  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R28) {
    Row(Modifier.fillMaxWidth().alpha(0.75f).semantics { disabled() }, verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Folder, Tone.Warn, 40.dp, 13.dp)
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f)) {
        T("共享文件夹", 16, p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 22)
        T("两边看到的是同一个文件夹", 12, p.text2, lineHeight = 16)
      }
      Spacer(Modifier.width(12.dp))
      Badge("以后")
    }
  }
}
