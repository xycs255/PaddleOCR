package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

// 这台的「允许 adb 连接」（只开在手机本机的一个端口上，默认关）：开关、风险、怎么连。放在「上网」下面。

private const val ADDR = "127.0.0.1:${VmEngine.ADB_PORT}"

@Composable
fun AdbForwardRows(c: VmConfig, onChange: (Boolean) -> Unit) {
  val p = LocalPal.current
  ToggleRow(
    "允许 adb 连接（仅本机）",
    if (!c.net) "要先打开「上网」" else "让手机上的 adb 连进虚拟机。关机再开机后生效",
    c.adbForward && c.net,
    {
      if (!it) onChange(false)
      else AppState.confirm(
        "允许 adb 连接？",
        "原版系统的 adb 不用授权，还能拿到虚拟机的 root。打开后，手机上任何能联网的 App 都能连进这台虚拟机，看和改里面的东西。\n\n" +
          "只开在手机自己的 $ADDR 上，同一个 Wi-Fi 的别的设备连不进来。用完建议关掉。", "打开", danger = true,
      ) { onChange(true) }
    },
    enabled = c.net, leading = Ic.Plug, divider = false,
  )
  if (c.adbForward && c.net) Column(
    Modifier.fillMaxWidth().padding(start = 38.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    T("在手机的 Termux 里连（先 pkg install android-tools）：", 12, p.text2, lineHeight = 18)
    CopyLine("adb connect $ADDR")
    T("从电脑连：手机插上 USB，先敲下面这条，再敲上面那条：", 12, p.text2, lineHeight = 18)
    CopyLine("adb forward tcp:${VmEngine.ADB_PORT} tcp:${VmEngine.ADB_PORT}")
    T("手机上别的 App 也能连，用完关掉。导入的系统（GSI）里 adb 可能没开或要授权，不一定连得上。", 12, p.text3, lineHeight = 18)
  }
}

/** 一条命令，点一下复制 */
@Composable
private fun CopyLine(cmd: String) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.R16)).background(p.card2)
      .tap({ AppState.host.copy(cmd) }, true, Role.Button).heightIn(min = Dim.Touch).padding(horizontal = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    T(cmd, 13, p.text, mono = true, modifier = Modifier.weight(1f))
    Spacer(Modifier.width(8.dp))
    AppIcon(Ic.Copy, "复制", p.text2, 18.dp)
  }
}
