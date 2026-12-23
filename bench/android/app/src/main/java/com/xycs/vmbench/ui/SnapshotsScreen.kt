package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 这台的「快照」（S16）：拍、恢复、改名、导出、删除。每份都是完整的一份 /data + init_boot（不是只存改过的部分），
// 所以每份多大、手机还剩多少都写出来。拍和恢复要先关机。流程在 SnapshotActions.kt。

private class SnapRow(val s: SnapshotStore.Snap, val used: Long, val sysOk: Boolean)

private class SnapData(val rows: List<SnapRow>, val need: Long, val free: Long, val fs: Int)

/** 后台线程调 */
private fun loadSnaps(c: VmConfig) = SnapData(
  SnapshotStore.list(c).map { SnapRow(it, it.used(), store.findSystem(it.system, it.info) != null) },
  SnapshotStore.need(c.dir), store.freeBytes(), SparseFiles.ext4State(c.userdata()),
)

/** 这台有几份快照、一共多大（详情页、设置页的入口行用）；还没读完是 null */
@Composable
internal fun rememberSnapCount(c: VmConfig): State<Pair<Int, Long>?> =
  produceState<Pair<Int, Long>?>(null, c.id, snapRev) {
    value = withContext(Dispatchers.IO) { SnapshotStore.list(c).size to VmStore.usedBytes(SnapshotStore.dir(c)) }
  }

internal fun snapCountText(n: Pair<Int, Long>?): String? =
  if (n == null) null else if (n.first == 0) "还没有" else "${n.first} 份 · ${VmStore.sizeText(n.second)}"

@Composable
fun SnapshotsScreen(c: VmConfig) {
  val p = LocalPal.current
  AppPage(header = { BackHeader("快照") }) {
    item("sub") {
      T("${c.name} · 存下某一刻的样子，装坏了能回来", 13, p.text2, modifier = Modifier.padding(horizontal = Dim.TextGutter), maxLines = 2)
    }
    item("body") { SnapshotsBody(c) }
  }
}

@Composable
private fun SnapshotsBody(c: VmConfig) {
  AppState.tick  // 任务、开关机变了要跟着变（参数没变，不自己读会被跳过）
  val p = LocalPal.current
  val e = engine
  val running = e.isRunning(c)
  val data by produceState<SnapData?>(null, c.id, snapRev, e.job == null, running) { value = withContext(Dispatchers.IO) { loadSnaps(c) } }
  val d = data
  Column(Modifier.fillMaxWidth()) {
    if (SnapshotStore.pending(c) && e.job == null) {
      Callout(
        "上次恢复快照做到一半停了。数据都在，要接着做完才能开机。", Tone.Danger, Ic.Warn, CalloutStyle.Box,
        action = "接着做完" to { continueRestore(c) }, modifier = Modifier.padding(top = 14.dp),
      )
    }
    JobCard(Modifier.padding(top = 14.dp))
    // 拍快照
    AppCard(modifier = Modifier.padding(top = 14.dp), padding = PaddingValues(20.dp)) {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PillButton("拍个快照", { takeSnapshot(c) }, Modifier.fillMaxWidth(), icon = Ic.Camera, enabled = e.cannotModify(c) == null && d != null && d.fs >= 0)
        T(
          when {
            running -> "开着时不能拍，先关机"
            d == null -> "计算中…"
            d.fs < 0 -> "这台还没开过机，没有东西可以存"
            else -> "这次约占 ${VmStore.sizeText(d.need)} · 手机还剩 ${VmStore.sizeText(d.free)}"
          },
          12, p.text2, align = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
        )
      }
    }
    if (d != null && d.rows.isNotEmpty()) {
      SectionTitle("${d.rows.size} 份快照", hint = "一共 " + VmStore.sizeText(d.rows.sumOf { it.used }))
      ListGroup {
        d.rows.forEachIndexed { i, r ->
          ListRow(
            r.s.name, snapSub(r), value = VmStore.sizeText(r.used), chevron = true, minHeight = 64.dp,
            divider = i < d.rows.lastIndex, onClick = { snapMenu(c, r) },
          )
        }
      }
    }
    SnapHelp()
  }
}

private fun snapSub(r: SnapRow): String {
  val s = r.s
  if (s.broken != null) return "${fmtDateTime(s.created)} · 用不了：${s.broken}"
  return listOfNotNull(
    fmtDateTime(s.created), s.systemTitle.ifEmpty { null }, rootShort(s.root),
    if (!r.sysOk) "系统已删，重新导入才能恢复" else null,
    when (s.fs) { 1 -> "当时没正常关机"; 2 -> "/data 带着错误"; else -> null },
  ).joinToString(" · ")
}

private fun snapMenu(c: VmConfig, r: SnapRow) {
  val s = r.s
  val acts = if (s.broken != null) listOf("删除" to { deleteSnapshotConfirm(s) }) else listOf(
    "恢复到这里" to { restoreSnapshot(c, s) },
    "改名" to { renameSnapshot(s) },
    "导出成备份文件" to { exportBackup(c, s) },
    "删除" to { deleteSnapshotConfirm(s) },
  )
  AppState.choose(s.name, acts.map { it.first }, -1) { acts[it].second() }
}

@Composable
private fun SnapHelp() {
  val p = LocalPal.current
  AppCard(modifier = Modifier.padding(top = 12.dp), padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Database, Tone.Neutral, 36.dp, 12.dp)
      Spacer(Modifier.width(12.dp))
      T("什么时候用", 15, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f))
    }
    T(
      "刷模块、换系统、恢复出厂之前拍一份，装坏了就恢复回来。每份都是完整的一份数据，和这台现在的 /data 差不多大，用不着的记得删。\n" +
        "快照存在 App 里：卸载 App、删掉这台，快照也一起没了。要长期留着，用「导出成备份文件」存到手机上。",
      13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp),
    )
  }
}
