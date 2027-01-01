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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

// 虚拟机设置 → 高级 →「允许 adb 连接」（只开在本机的一个端口上，默认关）：开关、风险、怎么连。

private const val ADDR = "127.0.0.1:${VmEngine.ADB_PORT}"

@Composable
fun AdbForwardRows(net: Boolean, on: Boolean, tag: String? = null, onChange: (Boolean) -> Unit) {
  val p = LocalPal.current
  GlassGroup {
    SwitchRow(stringResource(R.string.system_adb), on && net, {
      if (!it) onChange(false)
      else AppState.confirm(Words.get(R.string.system_adb_ask), Words.get(R.string.system_adb_ask_sub, ADDR), Words.get(R.string.system_turn_on)) { onChange(true) }
    }, sub = stringResource(if (net) R.string.system_adb_sub else R.string.system_adb_net), enabled = net, tag = tag)
    if (on && net) Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(stringResource(R.string.system_adb_here), Ty.Small, p.grey)
      CopyLine("adb connect $ADDR")
      Txt(stringResource(R.string.system_adb_pc), Ty.Small, p.grey)
      CopyLine("adb forward tcp:${VmEngine.ADB_PORT} tcp:${VmEngine.ADB_PORT}")
    }
  }
}

/** 一条命令，点一下复制 */
@Composable
private fun CopyLine(cmd: String) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.RInner)).background(p.track)
      .tap({ AppState.host.copy(cmd) }, true, Role.Button).heightIn(min = Dim.Touch).padding(horizontal = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    CodeText(cmd, 13, p.ink, modifier = Modifier.weight(1f))
    Spacer(Modifier.width(8.dp))
    AppIcon(Ic.Copy, stringResource(R.string.system_copy), p.grey, 18.dp)
  }
}
