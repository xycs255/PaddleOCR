package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 这台的「出问题了」：把日志发给开发者、看日志、自检。没开起来的那一页用同一个发日志的按钮。

internal const val SHARE_NOTE = "诊断摘要和完整日志压成一个文件，会在手机的 Download 里存一份。里面可能写着虚拟手机里的应用名，发给谁由你在下一步选。"

@Composable
fun TroubleScreen(c: VmConfig) {
  AppPage(header = { BackHeader("出问题了", who = c.name) }) {
    item("share") { ShareLogs(c, PillKind.Primary, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp)) }
    item("rows") { TroubleRows(c) }
  }
}

@Composable
private fun TroubleRows(c: VmConfig) {
  AppState.tick
  val errs = errorBadge(c)
  val live = engine.isRunning(c) && engine.booted()
  ListGroup(Modifier.padding(top = 12.dp)) {
    ListRow("看日志", if (live) "开着时也能在里面敲命令" else null, value = if (errs > 0) "$errs 处出错" else null, icon = Ic.Terminal, chevron = true, onClick = { AppState.go(Route.Log(c.id)) })
    ListRow("自检", "功能挨个试一遍", value = if (live) null else "开机后可用", icon = Ic.Pulse, chevron = true, divider = false, onClick = { AppState.go(Route.SelfCheck(c.id)) })
  }
}

/** 按钮 + 按下去会怎样：里面有什么、存在哪、谁会收到 */
@Composable
internal fun ShareLogs(c: VmConfig, kind: PillKind, modifier: Modifier = Modifier) {
  Column(modifier) {
    PillButton("把日志发给开发者", { shareDigestFile(c) }, Modifier.fillMaxWidth(), kind, icon = Ic.Share, enabled = !logBusy, busy = if (logBusy) "正在整理…" else null)
    Txt(SHARE_NOTE, Ty.Small, LocalPal.current.grey, Modifier.padding(top = 8.dp))
  }
}

/** 没地方写那几句话的（日志页顶上的图标、提示里的「分享」）：先弹出来说一遍 */
internal fun askShareLogs(c: VmConfig) = AppState.confirm("把日志发给开发者？", SHARE_NOTE, "整理并分享") { shareDigestFile(c) }
