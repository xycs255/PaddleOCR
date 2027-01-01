package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

// 文件与剪贴板：发送文件、取回文件（GuestFilesScreen）、安装应用、传输记录（TransferParts）、共享剪贴板（ClipboardCard）。
// 做事的部分在 Transfers。两边共用的文件夹没有做，页面上写明是单独的副本。

@Composable
fun TransferScreen(c: VmConfig) {
  val busy by remember { derivedStateOf { AppState.tick; Transfers.now != null } }
  SubPage(stringResource(R.string.phone_files_clip), who = c.name) {
    item("send") { TransferRows(c) }
    if (busy) item("run") { TransferRunning() }
    item("clip") { ClipboardCard(c) }
    item("recent") { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dim.Gap)) { TransferRecords(c) } }
  }
}

/** 这台开好了才做；没开好就提示（按钮已经是灰的，这里再拦一次：可能刚关机，页面还没跟上） */
private fun whenLive(c: VmConfig, act: () -> Unit) {
  if (engine.isRunning(c) && engine.booted()) act() else AppState.host.toast(Words.get(R.string.phone_live_first))
}

/** 发送、取回、安装应用；没开机时变灰，写「已关机」 */
@Composable
private fun TransferRows(c: VmConfig) {
  AppState.tick
  val live = engine.isRunning(c) && engine.booted()
  val off = if (live) null else stringResource(if (engine.isRunning(c)) R.string.phone_booting else R.string.phone_off)
  val installing = if (live && engine.importing) stringResource(R.string.phone_installing) else off
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    GlassGroup {
      GlassRow(stringResource(R.string.phone_send), sub = stringResource(R.string.phone_send_sub), value = off, tile = Tile(Ic.SendOut, TileColor.Blue), enabled = live, onClick = { whenLive(c) { sendFileToVm() } })
      GlassRow(stringResource(R.string.phone_fetch), sub = stringResource(R.string.phone_fetch_sub), value = off, tile = Tile(Ic.Download, TileColor.Teal), enabled = live, onClick = { whenLive(c) { AppState.go(Route.GuestFiles(c.id)) } })
      GlassRow(stringResource(R.string.phone_install), sub = stringResource(R.string.phone_install_sub), value = installing, tile = Tile(Ic.Install, TileColor.Green), enabled = live, onClick = { whenLive(c) { importApk() } })
    }
    NoteText(stringResource(R.string.phone_copies_note))
  }
}
