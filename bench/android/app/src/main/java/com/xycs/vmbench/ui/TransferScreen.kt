package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// 文件与剪贴板：发到虚拟机、从虚拟机取回（GuestFilesScreen）、装应用、传输记录（TransferParts）、剪贴板同步（ClipboardCard）。
// 做事的部分在 Transfers。两边共用的文件夹没有做，页面上直说。

@Composable
fun TransferScreen(c: VmConfig) {
  AppPage(header = { BackHeader("文件与剪贴板", who = c.name) }) {
    item("send") { TransferRows(c) }
    item("run") { TransferRunning() }
    item("clip") { ClipboardCard(c) }
    item("recent") { Column(Modifier.fillMaxWidth()) { TransferRecords(c) } }
  }
}

/** 这台开好了才做；没开好就提示（按钮已经是灰的，这里再拦一次：可能刚关机，页面还没跟上） */
private fun whenLive(c: VmConfig, act: () -> Unit) {
  if (engine.isRunning(c) && engine.booted()) act() else AppState.host.toast("先把这台开机，等安卓启动完成")
}

/** 发过去、取回来、装应用；没开机时变灰，写「先开机」 */
@Composable
private fun TransferRows(c: VmConfig) {
  AppState.tick
  val live = engine.isRunning(c) && engine.booted()
  val off = if (live) null else "先开机"
  ListGroup {
    ListRow("发到虚拟机", "放进它的 Download", value = off, icon = Ic.Upload, chevron = true, enabled = live, onClick = { whenLive(c) { sendFileToVm() } })
    ListRow("从虚拟机取回", "存到手机的 Download", value = off, icon = Ic.Download, chevron = true, enabled = live, onClick = { whenLive(c) { AppState.go(Route.GuestFiles(c.id)) } })
    ListRow(
      "装应用", "可以多选，也认 .apks、.xapk、.apkm", value = off ?: if (engine.importing) "安装中" else null,
      icon = Ic.Apk, chevron = true, enabled = live, divider = false, onClick = { whenLive(c) { importApk() } },
    )
  }
  FootNote("两边没有共用的文件夹：发过去、取回来都是各存一份，之后改了一边，另一边不会跟着变。")
}
