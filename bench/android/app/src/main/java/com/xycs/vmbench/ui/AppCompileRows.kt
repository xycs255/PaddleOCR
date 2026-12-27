package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.AppCompile.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 这台的设置 →「性能」里的「优化应用」：给没编过的应用补编译。做事的部分在 AppCompile，那边的状态变了会叫引擎的 changed()，这里跟着重取。

internal const val OPT_TITLE = "优化应用"
internal const val OPT_AUTO = "充电时自动优化"
internal const val OPT_LATER = "开机到桌面后再试"
private const val OPT_ABOUT = "把没编译过的应用编译好，它们启动时就不用每次从安装包里直接跑。会用一些存储，编的时候手机会发热。"
private const val OPT_AUTO_ABOUT = "手机在充电、没人用虚拟机时逐个编译，一碰屏幕就停。安卓 13 及以前只能手动。对所有虚拟手机生效。"

@Composable
internal fun AppCompilePart(c: VmConfig) {
  // 都在 ListGroup 外面读好，写在它里面会停在旧样子
  val v = rememberOff<AppCompile.View?>(null, c.id, AppState.tick) { AppCompile.view(engine, c) }
  val auto = AppCompile.isAuto(engine)
  val failed = v?.failed ?: emptyList()
  val p = LocalPal.current
  val edge = Modifier.padding(horizontal = Dim.Edge)
  var open by remember(c.id) { mutableStateOf(false) }
  Column {
    HwTitle(Ic.Apk, OPT_TITLE, null, small = true)
    Txt(OPT_ABOUT, Ty.Small, p.grey, edge)
    if (v != null) {
      // 编着的时候几秒换一个应用，读屏不跟着念
      val say = if (v.state == State.RUN) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite }
      if (v.line.isNotEmpty()) Txt(v.line, Ty.Body, p.ink, edge.padding(top = 8.dp).then(say))
      Reveal(v.total > 0 && v.state != State.DONE && v.state != State.STOPPED && v.state != State.OFF) {
        ProgressBar(if (v.total > 0) (v.done.toFloat() / v.total).coerceIn(0f, 1f) else 0f, modifier = edge.padding(top = 10.dp), desc = "优化进度")
      }
      Row(edge.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val half = Modifier.weight(1f)
        if (v.canPause) PillButton("暂停", { act { AppCompile.pause(engine, c) } }, half, PillKind.Secondary)
        else if (v.canResume) PillButton("继续", { act { AppCompile.resume(engine, c) } }, half, PillKind.Secondary)
        if (v.canCancel) PillButton("取消", { act { AppCompile.cancel(engine, c) } }, half, PillKind.Secondary)
        // 没开机时也留着，点了说为什么不行
        if (!v.canPause && !v.canResume && !v.canCancel) PillButton("开始优化", { act(OPT_LATER) { AppCompile.start(engine, c) } }, Modifier.fillMaxWidth(), PillKind.Secondary)
      }
    }
    ListGroup(Modifier.padding(top = 8.dp)) {
      if (failed.isNotEmpty()) {
        ListRow(
          "没编成的（${failed.size}）", modifier = Modifier.semantics { stateDescription = if (open) "已展开" else "已收起" },
          trailing = { AppIcon(if (open) Ic.Up else Ic.Down, null, p.grey, 20.dp) }, onClick = { open = !open },
        )
        Reveal(open) { Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) { for (s in failed) Txt(s, Ty.Small, p.grey, Modifier.padding(bottom = 8.dp)) } }
      }
      ToggleRow(OPT_AUTO, OPT_AUTO_ABOUT, auto, {
        AppCompile.setAuto(engine, it)
        AppState.refresh()
      }, divider = false)
    }
  }
}

/** 这几下要等引擎那边的锁（它可能正在存记录），不在界面线程上等；做完马上重取一遍。work 回答 false 就提示 no */
private fun act(no: String = "", work: () -> Any) {
  CoroutineScope(UiIo.dispatcher).launch {
    val r = work()
    withContext(Dispatchers.Main) {
      if (r == false) AppState.host.toast(no)
      AppState.refresh()
    }
  }
}
